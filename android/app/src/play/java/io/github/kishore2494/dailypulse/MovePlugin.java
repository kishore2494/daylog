package io.github.kishore2494.dailypulse;

import android.Manifest;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * DaylogMove: the web app's side of noticed travel (build 135). MoveReceiver does the noticing, MoveCore
 * turns it into stretches of time.
 *
 *   state()          -> {on, allowed, supported}
 *   enable()         -> {on, allowed, supported}   asks Android's "Physical activity" question when it has to (Android 10+)
 *   disable()        -> {on: false}       also forgets what was noticed
 *   spans({from})    -> {spans: [[kind, startMs, endMs], …]}   kind: walk | run | cycle | vehicle; the last ten days
 *
 * Never a location: activity recognition works with the phone's motion sensors.
 */
@CapacitorPlugin(name = "DaylogMove", permissions = { @Permission(alias = "activity", strings = { Manifest.permission.ACTIVITY_RECOGNITION }) })
public class MovePlugin extends Plugin {

    @Override
    public void load() { MoveReceiver.again(getContext(), false); }

    private JSObject answer(boolean on) {
        JSObject o = new JSObject();
        o.put("on", on);
        o.put("allowed", MoveReceiver.allowed(getContext()));
        o.put("supported", MoveReceiver.supported(getContext()));
        return o;
    }

    @PluginMethod
    public void state(PluginCall call) { call.resolve(answer(MoveReceiver.isOn(getContext()) && MoveReceiver.allowed(getContext()))); }

    @PluginMethod
    public void enable(PluginCall call) {
        if (!MoveReceiver.supported(getContext())) { call.resolve(answer(false)); return; }
        if (Build.VERSION.SDK_INT >= 29 && !MoveReceiver.allowed(getContext())) { requestPermissionForAlias("activity", call, "asked"); return; }
        begin(call);
    }

    @PermissionCallback
    private void asked(PluginCall call) {
        if (MoveReceiver.allowed(getContext())) begin(call); else call.resolve(answer(false));
    }

    private void begin(PluginCall call) {
        Context c = getContext();
        AtomicBoolean done = new AtomicBoolean(false);
        try {
            MoveReceiver.prefs(c).edit().putBoolean(MoveReceiver.KEY_ON, true).commit();   // before asking: the first event can come at once
            attempt(c, 1, ok -> { if (done.compareAndSet(false, true)) finish(call, ok); });
            // Play services have been seen not to answer at all (gotchas: clearToken); a tap must not hang on that
            new Handler(Looper.getMainLooper()).postDelayed(() -> { if (done.compareAndSet(false, true)) finish(call, false); }, 15000);
        } catch (Throwable t) { if (done.compareAndSet(false, true)) finish(call, false); }
    }

    private interface Told { void say(boolean ok); }

    /** Play services drop a connection while they update themselves ("20: service disconnection"): three tries, two seconds apart. */
    private void attempt(Context c, int n, Told told) {
        MoveReceiver.register(c).addOnCompleteListener(t -> {
            if (t.isSuccessful() || n >= 3) told.say(t.isSuccessful());
            else new Handler(Looper.getMainLooper()).postDelayed(() -> { try { attempt(c, n + 1, told); } catch (Throwable e) { told.say(false); } }, 2000);
        });
    }

    private void finish(PluginCall call, boolean ok) {
        if (!ok) MoveReceiver.prefs(getContext()).edit().putBoolean(MoveReceiver.KEY_ON, false).commit();
        call.resolve(answer(ok));
    }

    @PluginMethod
    public void disable(PluginCall call) {
        try { MoveReceiver.unregister(getContext()); } catch (Throwable ignored) {}
        MoveReceiver.prefs(getContext()).edit().clear().commit();
        call.resolve(answer(false));
    }

    @PluginMethod
    public void spans(PluginCall call) {
        JSArray l = new JSArray();
        try {
            Long from = call.getLong("from", 0L);
            for (MoveCore.Span s : MoveCore.spans(MoveReceiver.prefs(getContext()).getString(MoveReceiver.KEY_EVENTS, ""), from == null ? 0L : from, System.currentTimeMillis())) {
                JSArray v = new JSArray(); v.put(s.kind); v.put(s.from); v.put(s.to); l.put(v);
            }
        } catch (Throwable ignored) {}
        JSObject o = new JSObject();
        o.put("spans", l);
        call.resolve(o);
    }
}
