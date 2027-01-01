package io.github.kishore2494.dailypulse;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.Uri;
import android.provider.Settings;

import androidx.core.content.ContextCompat;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.lang.ref.WeakReference;

/**
 * DaylogTrip: the web app's side of GPS trip recording (build 125). The recording itself lives in
 * TripService (a foreground service of type "location"), so it keeps going with the screen off,
 * Daylog in the background or the activity gone; this class checks permissions, forwards calls
 * and passes the service's state changes on as events. Every method resolves or rejects with
 * call.reject(message, code).
 *
 *   permission()            -> {location: granted|prompt|prompt-with-rationale|denied, precise, gps}
 *   requestPermission()     -> the same, after Android's dialog (precise or approximate on Android 12+)
 *   start({kind})           -> {id, kind, startedAt}       codes: permission, precise, gps_off, busy, storage, start_failed
 *   stop()                  -> {id, kind, startedAt, endedAt, total, distance, reason}   code: not_running
 *   status()                -> {running, id?, kind?, startedAt?, total?, distance?, gps, lastFixAt?,
 *                               pending: [{id, kind, startedAt, endedAt, total, distance, reason}]}
 *   points({id, from, limit}) -> {id, from, points: [[t, lat, lon, acc|null, alt|null, spd|null], ...]}
 *                                codes: invalid, not_found
 *   discard({id})           -> {removed}                    code: busy (the trip still recording)
 *   openSettings() / openLocationSettings() -> {}
 *   event tripState         -> {running, id, kind?, startedAt?, reason?, gps?} on start, stop and GPS on/off
 *
 * kind: walk | run | cycle | scooter | drive. reason: user (stop() here), notification (its Stop
 * button), cap (12 hours), system (Android stopped the service), error (the file could not be
 * written), killed (the process died; found at the next status()).
 *
 * Privacy: fixes are written only to the app's private files (<filesDir>/trips), never to shared
 * storage, and are deleted once the web app has saved the trip (discard). No network is used:
 * GPS_PROVIDER only, no Google Play services, no map tiles.
 */
@CapacitorPlugin(
    name = "DaylogTrip",
    permissions = {
        @Permission(alias = "location", strings = { Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION })
    }
)
public class TripPlugin extends Plugin {

    private static WeakReference<TripPlugin> live = new WeakReference<>(null);

    // One listener for the process: it forwards to whichever plugin instance (activity) is current.
    private static final TripService.Listener FORWARD = s -> {
        TripPlugin p = live.get();
        if (p != null) p.notifyListeners("tripState", s);
    };

    @Override
    public void load() {
        live = new WeakReference<>(this);
        TripService.listener = FORWARD;
    }

    private boolean granted(String perm) {
        return ContextCompat.checkSelfPermission(getContext(), perm) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean gpsOn(Context c) {
        try {
            LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            return lm != null && lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
        } catch (Exception e) {
            return false;
        }
    }

    /* Capacitor's alias state is "granted" only when BOTH are; approximate-only (Android 12+) is
       reported here as granted + precise:false, so the web side can ask for precise by name. */
    private JSObject permObj() {
        boolean fine = granted(Manifest.permission.ACCESS_FINE_LOCATION), coarse = granted(Manifest.permission.ACCESS_COARSE_LOCATION);
        String loc;
        if (fine || coarse) loc = "granted";
        else {
            PermissionState s = getPermissionState("location");
            loc = s == null ? "prompt" : s.toString();
        }
        JSObject o = new JSObject();
        o.put("location", loc);
        o.put("precise", fine);
        o.put("gps", gpsOn(getContext()));
        return o;
    }

    @PluginMethod
    public void permission(PluginCall call) {
        call.resolve(permObj());
    }

    @PluginMethod
    public void requestPermission(PluginCall call) {
        if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) { call.resolve(permObj()); return; }
        requestPermissionForAlias("location", call, "permDone");
    }

    @PermissionCallback
    private void permDone(PluginCall call) {
        call.resolve(permObj());
    }

    @PluginMethod
    public void start(PluginCall call) {
        boolean fine = granted(Manifest.permission.ACCESS_FINE_LOCATION), coarse = granted(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (!fine && !coarse) { call.reject("Location permission is not granted", "permission"); return; }
        if (!fine) { call.reject("A route needs precise location", "precise"); return; }
        if (!gpsOn(getContext())) { call.reject("Location is turned off", "gps_off"); return; }
        TripService.start(getContext(), TripService.kindOf(call.getString("kind")), answer(call));
    }

    @PluginMethod
    public void stop(PluginCall call) {
        TripService.stop(getContext(), "user", answer(call));
    }

    @PluginMethod
    public void status(PluginCall call) {
        TripService.status(getContext(), answer(call));
    }

    @PluginMethod
    public void points(PluginCall call) {
        String id = call.getString("id");
        if (!TripService.validId(id)) { call.reject("invalid id", "invalid"); return; }
        Integer from = call.getInt("from", 0), limit = call.getInt("limit", 1000);
        TripService.points(getContext(), id, from == null ? 0 : Math.max(0, from), limit == null ? 1000 : Math.max(1, Math.min(5000, limit)), answer(call));
    }

    @PluginMethod
    public void discard(PluginCall call) {
        String id = call.getString("id");
        if (!TripService.validId(id)) { call.reject("invalid id", "invalid"); return; }
        TripService.discard(getContext(), id, answer(call));
    }

    @PluginMethod
    public void openSettings(PluginCall call) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getContext().getPackageName(), null));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("Could not open settings", "failed");
        }
    }

    @PluginMethod
    public void openLocationSettings(PluginCall call) {
        try {
            Intent i = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("Could not open location settings", "failed");
        }
    }

    private static TripService.Result answer(PluginCall call) {
        return new TripService.Result() {
            @Override
            public void ok(JSObject r) { call.resolve(r); }

            @Override
            public void err(String code, String msg) { call.reject(msg, code); }
        };
    }
}
