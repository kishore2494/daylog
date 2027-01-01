package io.github.kishore2494.dailypulse;

import android.os.SystemClock;
import android.app.AlarmManager;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * GPS trip recording (build 125): the foreground service that keeps reading the phone's GPS with
 * the screen off or Daylog closed, and the engine behind TripPlugin ("DaylogTrip").
 *
 * WHY. 2026-12-08: record walks, runs and rides with the phone's GPS, "route shape only"
 * (drawn on the phone, no map tiles, nothing leaves the phone). The web app's watchPosition stops
 * when the WebView is hidden; a trip has to keep going in the pocket, so it is native, in a
 * foreground service of type "location".
 *
 * WHAT IS WRITTEN. Every fix Android delivers is appended, as it arrives, to
 * <filesDir>/trips/<id>.csv ("t,lat,lon,acc,alt,spd", empty = unknown), with a small
 * <id>.json beside it (id, kind, startedAt, endedAt, reason, total, distance). A WebView or app
 * death loses nothing: the web app reads the rows (points), saves the trip in its own store, and
 * only then asks for the files to be deleted (discard). A trip whose process died mid-way has
 * endedAt 0 and no running service; the next status() closes it ("killed", ended at its last fix)
 * and lists it as pending, so the web app saves it at the next launch. The files are excluded from
 * Android's cloud backup and device transfer (res/xml/data_extraction_rules.xml).
 *
 * GPS. LocationManager.GPS_PROVIDER only: no Google Play services, no network location, nothing
 * new to depend on. One fix a second and no distance threshold: a threshold stops fixes while
 * standing still, and then "standing still" and "no signal" look the same. Standing-still drift
 * is the web app's to filter (tripFilterStep in app.js); the distance in the notification uses
 * the same rule (accept()).
 *
 * STARTING (Android 14+ rules). Location is a while-in-use permission: a location foreground
 * service can only be started while Daylog is on screen, and needs no ACCESS_BACKGROUND_LOCATION
 * when it is. start() is only called from a tap on Start in the app. Like RecorderService, the
 * service is started with startService() and promotes itself with startForeground(): if Daylog
 * left the screen in between, startForeground() throws, the start is rejected cleanly, and there
 * is no "did not call startForeground in time" crash. Stop in the notification acts on the running
 * service and works from the lock screen.
 *
 * STOPPING. Stop in the app or the notification; after 12 hours by itself (CAP_MS), with a
 * notice; if the file cannot be written. Swiping Daylog away from Recents does not stop it.
 *
 * THREADING. Everything (location callbacks, file writes, plugin calls) runs on one HandlerThread
 * ("DaylogTrip"), so the state below and the files are never touched by two threads at once.
 */
public class TripService extends Service {

    private static final String TAG = "DaylogTrip";

    static final String ACT_START = "io.github.kishore2494.dailypulse.TRIP_START";
    static final String ACT_CAP = "io.github.kishore2494.dailypulse.TRIP_CAP";
    static final String ACT_STOP = "io.github.kishore2494.dailypulse.TRIP_STOP";
    // Android 14+ lets people swipe away a foreground service's notification. While a trip is being
    // recorded the Stop button (and the notice that location is in use) must stay, so it comes back.
    static final String ACT_SHOW = "io.github.kishore2494.dailypulse.TRIP_SHOW";

    private static final String CH_ID = "dp_trip";
    private static final int NOTIF_ID = 914;          // 911 timer, 912 recorder, 913 recorder ended
    private static final int ENDED_NOTIF_ID = 915;

    static final String DIR = "trips";
    static final long CAP_MS = 12L * 60 * 60 * 1000;
    private static final long MIN_TIME_MS = 1000;
    private static final float MIN_DIST_M = 0f;
    private static final long MIN_FREE_BYTES = 5L * 1024 * 1024;   // 12 h of fixes is ~3 MB
    private static final long START_TIMEOUT_MS = 8000;
    private static final long NOTIF_EVERY_MS = 5000;
    private static final String[] KINDS = { "walk", "run", "cycle", "scooter", "drive" };
    // m/s a fix may imply before it is a bad jump (the same numbers as TRIP_KINDS in app.js)
    private static final double[] CAPS = { 12, 12, 30, 45, 75 };

    /** A plugin call waiting for an answer. Called on the worker thread. */
    interface Result {
        void ok(JSObject r);
        void err(String code, String msg);
    }

    /** Receives every state change (TripPlugin turns it into the tripState event). */
    interface Listener {
        void onState(JSObject s);
    }

    static volatile Listener listener;

    private static final HandlerThread thread = new HandlerThread("DaylogTrip");
    private static final Handler worker;
    private static final Handler main = new Handler(Looper.getMainLooper());
    static {
        thread.start();
        worker = new Handler(thread.getLooper());
    }

    private static volatile TripService svc;   // the running service, if any (main thread writes)

    // ---- Engine state: read and written ONLY on the worker thread. ----
    private static String curId, curKind;
    private static long startedAt;
    private static long startedUp;   // the same moment on the clock nobody can turn back (elapsedRealtime), for the 12 hours
    private static FileOutputStream out;
    private static int total, sinceSync;
    private static double dist;
    private static boolean gpsOn = true;
    private static long lastFixAt, lastNotifAt;
    private static double notifDist = -1;
    private static Pending pending;
    private static GpsListener gps;
    // the jitter filter's state (accept)
    private static boolean hasLast;
    private static double lLat, lLon, lAcc, cap;
    private static long lT;
    private static int rej;
    private static boolean still = true, cand;   // standing still / a step waiting for its second sighting
    // where the last points() read stopped, so the next one does not re-read the file
    private static String rdId;
    private static int rdRow;
    private static long rdOff;

    private static final class Pending {
        final String id, kind;
        final Result cb;
        Pending(String id, String kind, Result cb) { this.id = id; this.kind = kind; this.cb = cb; }
    }

    static String kindOf(String k) {
        for (String x : KINDS) if (x.equals(k)) return x;
        return "walk";
    }

    static boolean validId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,40}");
    }

    // =============================================================================================
    // Engine API (called by TripPlugin). Each queues its work on the worker thread.
    // =============================================================================================

    @SuppressLint("UsableSpace")
    static void start(Context ctx, String kind, Result cb) {
        final Context app = ctx.getApplicationContext();
        worker.post(() -> {
            closeKilled(app);
            if (curId != null || pending != null) { cb.err("busy", "A trip is already being recorded"); return; }
            File dir = dir(app);
            if (dir == null) { cb.err("start_failed", "Could not create the trips folder"); return; }
            if (dir.getUsableSpace() < MIN_FREE_BYTES) { cb.err("storage", "Not enough free space on the phone"); return; }
            String id = "t" + Long.toString(System.currentTimeMillis(), 36);
            while (new File(dir, id + ".json").exists()) id = id + "x";
            final Pending p = new Pending(id, kind, cb);
            pending = p;
            main.post(() -> {
                try {
                    app.startService(new Intent(app, TripService.class).setAction(ACT_START));
                } catch (Exception e) {
                    // IllegalStateException: Daylog is in the background, so Android refuses the start.
                    worker.post(() -> failPending(app, p, "start_failed", "Open Daylog to start a trip"));
                }
            });
            worker.postDelayed(() -> { if (pending == p) failPending(app, p, "start_failed", "The trip did not start"); }, START_TIMEOUT_MS);
        });
    }

    static void stop(Context ctx, String reason, Result cb) {
        final Context app = ctx.getApplicationContext();
        worker.post(() -> {
            if (curId == null) {
                if (pending != null) failPending(app, pending, "cancelled", "Stopped before the trip started");
                if (cb != null) cb.err("not_running", "No trip is being recorded");
                return;
            }
            finish(app, reason, cb);
        });
    }

    static void status(Context ctx, Result cb) {
        final Context app = ctx.getApplicationContext();
        worker.post(() -> {
            closeKilled(app);
            JSObject o = stateObj(app);
            JSArray pend = new JSArray();
            for (JSONObject m : metas(app)) {
                if (m.optLong("endedAt", 0) > 0) pend.put(m);
            }
            o.put("pending", pend);
            cb.ok(o);
        });
    }

    static void points(Context ctx, String id, int from, int limit, Result cb) {
        final Context app = ctx.getApplicationContext();
        worker.post(() -> {
            File dir = dir(app);
            File f = dir == null ? null : new File(dir, id + ".csv");
            if (f == null || !f.isFile()) { cb.err("not_found", "No trip with this id"); return; }
            if (id.equals(curId) && out != null) { try { out.flush(); } catch (IOException ignored) {} }
            JSONArray rows = new JSONArray();
            long off = 0, okOff = 0;
            int row = 0;
            try (FileInputStream fis = new FileInputStream(f)) {
                if (id.equals(rdId) && from == rdRow && rdOff <= f.length()) {
                    fis.getChannel().position(rdOff);
                    off = okOff = rdOff;
                    row = from;
                }
                InputStream in = new BufferedInputStream(fis, 65536);
                StringBuilder sb = new StringBuilder(80);
                int c;
                while ((c = in.read()) != -1) {
                    off++;
                    if (c != '\n') { sb.append((char) c); continue; }
                    if (row >= from) {
                        JSONArray r = parseRow(sb);
                        if (r != null) rows.put(r);
                    }
                    row++;
                    okOff = off;
                    sb.setLength(0);
                    if (rows.length() >= limit) break;
                }
                // A last line without its '\n' is a fix still being written: not returned, not counted.
            } catch (IOException e) {
                cb.err("not_found", "Could not read the trip: " + e.getMessage());
                return;
            }
            rdId = id; rdRow = Math.max(row, from); rdOff = okOff;
            if (row < from) { rdId = null; }   // asked past the end: start over next time
            JSObject r = new JSObject();
            r.put("id", id);
            r.put("from", from);
            r.put("points", rows);
            cb.ok(r);
        });
    }

    static void discard(Context ctx, String id, Result cb) {
        final Context app = ctx.getApplicationContext();
        worker.post(() -> {
            if (id.equals(curId) || (pending != null && id.equals(pending.id))) { cb.err("busy", "That trip is still being recorded"); return; }
            File dir = dir(app);
            boolean removed = false;
            if (dir != null) {
                for (String ext : new String[]{".csv", ".json", ".json.tmp"}) {
                    File f = new File(dir, id + ext);
                    if (f.exists() && f.delete()) removed = true;
                }
            }
            if (id.equals(rdId)) rdId = null;
            JSObject r = new JSObject();
            r.put("removed", removed);
            cb.ok(r);
        });
    }

    // =============================================================================================
    // Worker-thread internals.
    // =============================================================================================

    private static void failPending(Context app, Pending p, String code, String msg) {
        if (pending != p) return;
        pending = null;
        try { p.cb.err(code, msg); } catch (Exception ignored) {}
        if (curId == null) stopSvc(app);
    }

    /** Runs once the service is in the foreground: GPS is asked for here. */
    @SuppressLint("MissingPermission")   // checked by TripPlugin.start; a SecurityException is caught
    private static void begin(Context app) {
        Pending p = pending;
        if (p == null) { if (curId == null) stopSvc(app); return; }   // timed out or cancelled meanwhile
        pending = null;
        LocationManager lm = (LocationManager) app.getSystemService(Context.LOCATION_SERVICE);
        File dir = dir(app);
        if (lm == null || dir == null) { p.cb.err("start_failed", "Location is not available on this phone"); stopSvc(app); return; }
        if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) { p.cb.err("gps_off", "Location is turned off"); stopSvc(app); return; }
        try {
            out = new FileOutputStream(new File(dir, p.id + ".csv"), true);
        } catch (IOException e) {
            p.cb.err("start_failed", "Could not create the trip file");
            stopSvc(app);
            return;
        }
        curId = p.id;
        curKind = p.kind;
        startedAt = System.currentTimeMillis();
        startedUp = SystemClock.elapsedRealtime();
        total = 0; sinceSync = 0; dist = 0; gpsOn = true; lastFixAt = 0; lastNotifAt = 0; notifDist = -1;
        hasLast = false; rej = 0; cap = CAPS[Arrays.asList(KINDS).indexOf(curKind)];
        writeMeta(app, curId, curKind, startedAt, 0, "", 0, 0);
        gps = new GpsListener(app);
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, MIN_TIME_MS, MIN_DIST_M, gps, thread.getLooper());
        } catch (Exception e) {   // SecurityException: the permission went away between the check and here
            Log.w(TAG, "requestLocationUpdates", e);
            gps = null;
            closeOut();
            deleteFiles(app, curId);
            curId = null;
            p.cb.err("permission", "Location permission is not granted");
            stopSvc(app);
            return;
        }
        // An alarm, because a phone in a drawer without a fix sleeps, and a Handler's time stands still while it does.
        capAlarm(app, true);
        try {   // a "trip stopped" notice from an earlier trip is out of date now
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(ENDED_NOTIF_ID);
        } catch (Exception ignored) {}
        postNotif(app);
        JSObject r = new JSObject();
        r.put("id", curId);
        r.put("kind", curKind);
        r.put("startedAt", startedAt);
        p.cb.ok(r);
        emit(stateObj(app));
    }

    private static void capAlarm(Context app, boolean on) {
        try {
            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            PendingIntent pi = svcAction(app, ACT_CAP, 9143);
            if (am == null) return;
            if (on) am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, startedUp + CAP_MS, pi); else am.cancel(pi);
        } catch (Exception e) { Log.w(TAG, "capAlarm", e); }
    }

    /** One fix from GPS: written at once, then counted for the notification's distance. */
    private static void onFix(Context app, Location l) {
        if (curId == null || out == null || l == null) return;
        long now = System.currentTimeMillis();
        long t = l.getTime();
        if (t <= 0 || Math.abs(t - now) > 30_000) t = now;   // a receiver clock that is off: trust ours
        double lat = l.getLatitude(), lon = l.getLongitude();
        double acc = l.hasAccuracy() ? l.getAccuracy() : -1, alt = l.hasAltitude() ? l.getAltitude() : Double.NaN, spd = l.hasSpeed() ? l.getSpeed() : -1;
        StringBuilder sb = new StringBuilder(80);
        sb.append(t).append(',').append(lat).append(',').append(lon).append(',');
        if (acc >= 0) sb.append(Math.round(acc * 10) / 10.0);
        sb.append(',');
        if (!Double.isNaN(alt) && !Double.isInfinite(alt)) sb.append(Math.round(alt * 10) / 10.0);
        sb.append(',');
        if (spd >= 0) sb.append(Math.round(spd * 100) / 100.0);
        sb.append('\n');
        try {
            out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
            total++;
            if (++sinceSync >= 30) { out.getFD().sync(); sinceSync = 0; }   // to the disk itself every ~30 s
        } catch (IOException e) {
            Log.w(TAG, "write", e);
            finish(app, "error", null);
            return;
        }
        lastFixAt = now;
        if (!gpsOn) { gpsOn = true; emit(stateObj(app)); }
        accept(t, lat, lon, acc, spd);
        if (SystemClock.elapsedRealtime() - startedUp >= CAP_MS) { finish(app, "cap", null); return; }
        if (now - lastNotifAt >= NOTIF_EVERY_MS && (notifDist < 0 || Math.abs(dist - notifDist) >= 10)) postNotif(app);
    }

    /* The same rule as tripFilterStep in app.js, for the distance in the notification: fixes worse
       than ±30 m are dropped. Build 133: a trip starts standing still (and is still again after
       20 s with no step); then nothing counts until two fixes in a row are 25 m (or 1.5 × accuracy)
       from where you stood, because indoor fixes wander 20–30 m. Moving, a step must beat the
       fixes' own accuracy, and one less than twice that must be seen twice in a row. */
    private static void accept(long t, double lat, double lon, double acc, double spd) {
        double a = acc < 0 ? 10 : acc;
        if (a > 30 || (lat == 0 && lon == 0)) return;
        if (!hasLast) { hasLast = true; still = true; cand = false; lLat = lat; lLon = lon; lAcc = a; lT = t; return; }
        if (t <= lT) return;
        double d = hav(lLat, lLon, lat, lon), dt = (t - lT) / 1000.0;
        if (!still && t - lT >= 20000) still = true;
        if (still) {
            double zone = Math.max(25, 1.5 * Math.max(a, lAcc));
            if (d < zone) { cand = false; return; }
            if (!cand) { cand = true; return; }
        } else {
            double need = Math.max(3, Math.min(20, Math.max(a, lAcc)));
            boolean spdOk = spd >= 0 && a <= 15;
            if (spdOk && spd >= 1) need = 3;
            else if (spdOk && spd < 0.3) need *= 2;
            if (d < need) { cand = false; return; }
            if (d < 2 * need && !cand) { cand = true; return; }
        }
        if (d / dt > cap && ++rej <= 5) return;
        rej = 0; cand = false; still = false;
        dist += d;
        lLat = lat; lLon = lon; lAcc = a; lT = t;
    }

    static double hav(double lat1, double lon1, double lat2, double lon2) {
        double r = Math.PI / 180, dLat = (lat2 - lat1) * r, dLon = (lon2 - lon1) * r;
        double s = Math.sin(dLat / 2) * Math.sin(dLat / 2) + Math.cos(lat1 * r) * Math.cos(lat2 * r) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * 6371008.8 * Math.asin(Math.min(1, Math.sqrt(s)));
    }

    private static void setGps(Context app, boolean on) {
        if (curId == null || gpsOn == on) return;
        gpsOn = on;
        postNotif(app);
        emit(stateObj(app));
    }

    /** Ends the trip: GPS off, the file closed, its record finished, the service stopped. */
    private static void finish(Context app, String reason, Result cb) {
        String id = curId;
        if (id == null) { if (cb != null) cb.err("not_running", "No trip is being recorded"); return; }
        try {
            LocationManager lm = (LocationManager) app.getSystemService(Context.LOCATION_SERVICE);
            if (lm != null && gps != null) lm.removeUpdates(gps);
        } catch (Exception ignored) {}
        gps = null;
        capAlarm(app, false);
        closeOut();
        long ended = System.currentTimeMillis();
        String kind = curKind;
        long started = startedAt;
        int n = total;
        double d = dist;
        writeMeta(app, id, kind, started, ended, reason, n, d);
        curId = null; curKind = null;
        stopSvc(app);
        if (!"user".equals(reason) && !"notification".equals(reason)) postEnded(app, reason);
        JSObject r = new JSObject();
        r.put("id", id);
        r.put("kind", kind);
        r.put("startedAt", started);
        r.put("endedAt", ended);
        r.put("total", n);
        r.put("distance", Math.round(d));
        r.put("reason", reason);
        if (cb != null) cb.ok(r);
        JSObject s = new JSObject();
        s.put("running", false);
        s.put("id", id);
        s.put("reason", reason);
        emit(s);
    }

    private static void closeOut() {
        if (out == null) return;
        try { out.flush(); out.getFD().sync(); } catch (IOException ignored) {}
        try { out.close(); } catch (IOException ignored) {}
        out = null;
    }

    /** Trips whose process died while recording: closed now, ended at their last fix. */
    private static void closeKilled(Context app) {
        for (JSONObject m : metas(app)) {
            String id = m.optString("id", "");
            if (m.optLong("endedAt", 0) > 0 || id.equals(curId) || (pending != null && id.equals(pending.id))) continue;
            long start = m.optLong("startedAt", 0);
            File dir = dir(app);
            File csv = dir == null ? null : new File(dir, id + ".csv");
            long[] last = lastRow(csv);
            long ended = Math.max(start, last[0] > 0 ? last[0] : (csv != null && csv.exists() ? csv.lastModified() : start));
            writeMeta(app, id, m.optString("kind", "walk"), start, ended, "killed", (int) last[1], m.optDouble("distance", 0));
        }
    }

    /** {time of the last complete row, number of complete rows} of a trip file. */
    private static long[] lastRow(File f) {
        long[] r = { 0, 0 };
        if (f == null || !f.isFile()) return r;
        try (InputStream in = new BufferedInputStream(new FileInputStream(f), 65536)) {
            StringBuilder sb = new StringBuilder(80);
            int c;
            while ((c = in.read()) != -1) {
                if (c != '\n') { sb.append((char) c); continue; }
                int k = sb.indexOf(",");
                if (k > 0) { try { r[0] = Long.parseLong(sb.substring(0, k)); r[1]++; } catch (NumberFormatException ignored) {} }
                sb.setLength(0);
            }
        } catch (IOException ignored) {}
        return r;
    }

    private static JSONArray parseRow(StringBuilder sb) {
        String[] f = sb.toString().split(",", -1);
        if (f.length < 3) return null;
        try {
            JSONArray a = new JSONArray();
            a.put(Long.parseLong(f[0]));
            a.put(Double.parseDouble(f[1]));
            a.put(Double.parseDouble(f[2]));
            for (int i = 3; i < 6; i++) {
                String v = i < f.length ? f[i] : "";
                if (v.isEmpty()) a.put(JSONObject.NULL);
                else {
                    double x = Double.parseDouble(v);
                    if (Double.isNaN(x) || Double.isInfinite(x)) a.put(JSONObject.NULL); else a.put(x);
                }
            }
            return a;
        } catch (Exception e) {
            return null;   // a torn line from a crash mid-write
        }
    }

    private static JSObject stateObj(Context app) {
        JSObject o = new JSObject();
        boolean running = curId != null;
        o.put("running", running);
        if (running) {
            o.put("id", curId);
            o.put("kind", curKind);
            o.put("startedAt", startedAt);
            o.put("total", total);
            o.put("distance", Math.round(dist));
            o.put("gps", gpsOn);
            if (lastFixAt > 0) o.put("lastFixAt", lastFixAt);
        } else {
            o.put("gps", TripPlugin.gpsOn(app));
        }
        return o;
    }

    private static void emit(JSObject s) {
        Listener l = listener;
        if (l != null) { try { l.onState(s); } catch (Exception ignored) {} }
    }

    // ---- files ----

    private static File dir(Context app) {
        File d = new File(app.getFilesDir(), DIR);
        return d.isDirectory() || d.mkdirs() ? d : null;
    }

    private static List<JSONObject> metas(Context app) {
        List<JSONObject> l = new ArrayList<>();
        File dir = dir(app);
        File[] fs = dir == null ? null : dir.listFiles();
        if (fs == null) return l;
        Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
        for (File f : fs) {
            String n = f.getName();
            if (!n.endsWith(".json")) continue;
            try (InputStream in = new FileInputStream(f)) {
                byte[] b = new byte[(int) Math.min(f.length(), 8192)];
                int k = 0, r;
                while (k < b.length && (r = in.read(b, k, b.length - k)) > 0) k += r;
                JSONObject m = new JSONObject(new String(b, 0, k, StandardCharsets.UTF_8));
                if (validId(m.optString("id", null)) && n.equals(m.optString("id") + ".json")) l.add(m);
            } catch (Exception e) {
                Log.w(TAG, "unreadable " + n, e);
            }
        }
        return l;
    }

    /** Written whole to a .tmp file and renamed over the old one, so a crash never leaves half of it. */
    private static void writeMeta(Context app, String id, String kind, long started, long ended, String reason, int n, double d) {
        File dir = dir(app);
        if (dir == null) return;
        try {
            JSONObject m = new JSONObject();
            m.put("id", id);
            m.put("kind", kind);
            m.put("startedAt", started);
            m.put("endedAt", ended);
            m.put("reason", reason);
            m.put("total", n);
            m.put("distance", Math.round(d));
            File tmp = new File(dir, id + ".json.tmp");
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                o.write(m.toString().getBytes(StandardCharsets.UTF_8));
                o.getFD().sync();
            }
            if (!tmp.renameTo(new File(dir, id + ".json"))) Log.w(TAG, "rename failed for " + id);
        } catch (Exception e) {
            Log.w(TAG, "meta " + id, e);
        }
    }

    private static void deleteFiles(Context app, String id) {
        File dir = dir(app);
        if (dir == null || id == null) return;
        for (String ext : new String[]{".csv", ".json", ".json.tmp"}) {
            File f = new File(dir, id + ext);
            if (f.exists() && !f.delete()) Log.w(TAG, "could not delete " + f);
        }
    }

    // =============================================================================================
    // Notification.
    // =============================================================================================

    private static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(CH_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(CH_ID, c.getString(R.string.trip_channel), NotificationManager.IMPORTANCE_LOW);
        ch.setDescription(c.getString(R.string.trip_channel_desc));
        ch.setShowBadge(false);
        ch.enableVibration(false);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }

    private static PendingIntent svcAction(Context c, String act, int req) {
        Intent i = new Intent(c, TripService.class).setAction(act);
        return PendingIntent.getService(c, req, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent openApp(Context c) {
        Intent i = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(c, NOTIF_ID, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static String kindWord(Context c, String kind) {
        switch (kind == null ? "" : kind) {
            case "run": return c.getString(R.string.trip_kind_run);
            case "cycle": return c.getString(R.string.trip_kind_cycle);
            case "scooter": return c.getString(R.string.trip_kind_scooter);
            case "drive": return c.getString(R.string.trip_kind_drive);
            default: return c.getString(R.string.trip_kind_walk);
        }
    }

    static String distText(double m) {
        return m < 1000 ? Math.round(m) + " m" : String.format(Locale.getDefault(), "%.2f km", m / 1000);
    }

    /**
     * The ongoing notification: what is being recorded, a system-drawn elapsed-time counter
     * (setUsesChronometer from startedAt, so it ticks with Daylog's code asleep), the distance so far
     * or the GPS state, and Stop. Mode 0 is the moment before GPS starts.
     */
    private static Notification build(Context c, boolean recording) {
        ensureChannel(c);
        NotificationCompat.Builder b = new NotificationCompat.Builder(c, CH_ID)
                .setSmallIcon(R.drawable.ic_stat_trip)
                .setContentIntent(openApp(c))
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE);
        if (recording && curId != null) {
            b.setContentTitle(c.getString(R.string.trip_notif_title, kindWord(c, curKind)));
            b.setContentText(!gpsOn ? c.getString(R.string.trip_notif_gps_off)
                    : lastFixAt == 0 ? c.getString(R.string.trip_notif_waiting)
                    : distText(dist));
            b.setWhen(startedAt);
            b.setShowWhen(true);
            b.setUsesChronometer(true);
            b.addAction(R.drawable.ic_stat_trip, c.getString(R.string.trip_stop), svcAction(c, ACT_STOP, 9141));
            b.setDeleteIntent(svcAction(c, ACT_SHOW, 9142));
        } else {
            b.setContentTitle(c.getString(R.string.trip_notif_starting));
            b.setShowWhen(false);
            b.setProgress(0, 0, true);
        }
        return b.build();
    }

    private static void postNotif(Context app) {
        lastNotifAt = System.currentTimeMillis();
        notifDist = dist;
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, build(app, true));
        } catch (Exception e) {
            Log.w(TAG, "notify", e);
        }
    }

    /** A trip that ended without the person asking (12 hours, Android, a write error): said once. */
    private static void postEnded(Context app, String reason) {
        try {
            ensureChannel(app);
            int why = "cap".equals(reason) ? R.string.trip_ended_cap : R.string.trip_ended_other;
            NotificationCompat.Builder b = new NotificationCompat.Builder(app, CH_ID)
                    .setSmallIcon(R.drawable.ic_stat_trip)
                    .setContentTitle(app.getString(R.string.trip_ended_title))
                    .setContentText(app.getString(why))
                    .setContentIntent(openApp(app))
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC);
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(ENDED_NOTIF_ID, b.build());
        } catch (Exception e) {
            Log.w(TAG, "ended notice", e);
        }
    }

    private static void stopSvc(Context app) {
        main.post(() -> {
            TripService s = svc;
            if (s != null) {
                try { ServiceCompat.stopForeground(s, ServiceCompat.STOP_FOREGROUND_REMOVE); } catch (Exception ignored) {}
                s.stopSelf();
            }
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        });
    }

    /* All four methods, not only onLocationChanged: before Android 11 they are abstract in the
       platform's interface, and a missing one is an AbstractMethodError when Android calls it. */
    private static final class GpsListener implements LocationListener {
        private final Context app;
        GpsListener(Context app) { this.app = app; }
        @Override public void onLocationChanged(Location l) { if (gps == this) onFix(app, l); }
        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
        @Override public void onProviderEnabled(String provider) { if (gps == this && LocationManager.GPS_PROVIDER.equals(provider)) setGps(app, true); }
        @Override public void onProviderDisabled(String provider) { if (gps == this && LocationManager.GPS_PROVIDER.equals(provider)) setGps(app, false); }
    }

    // =============================================================================================
    // Service lifecycle (main thread).
    // =============================================================================================

    @Override
    public void onCreate() {
        super.onCreate();
        svc = this;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        final Context app = getApplicationContext();
        String a = intent == null ? null : intent.getAction();
        if (ACT_START.equals(a)) {
            try {
                ServiceCompat.startForeground(this, NOTIF_ID, build(app, false),
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION : 0);
            } catch (Exception e) {
                // Android 12+: Daylog left the screen between start() and here
                // (ForegroundServiceStartNotAllowedException); Android 14+: the location permission is
                // missing (SecurityException). Started with startService, so stopping is safe.
                Log.w(TAG, "startForeground refused", e);
                worker.post(() -> {
                    Pending p = pending;
                    if (p != null) failPending(app, p, "start_failed", "Android did not allow the trip to start. Open Daylog and try again.");
                    else if (curId == null) stopSvc(app);
                });
                return START_NOT_STICKY;
            }
            worker.post(() -> begin(app));
        } else if (ACT_STOP.equals(a)) {
            worker.post(() -> { if (curId != null) finish(app, "notification", null); else if (pending == null) stopSvc(app); });
        } else if (ACT_CAP.equals(a)) {
            worker.post(() -> { if (curId == null) { if (pending == null) stopSvc(app); } else if (SystemClock.elapsedRealtime() - startedUp >= CAP_MS) finish(app, "cap", null); });
        } else if (ACT_SHOW.equals(a)) {
            worker.post(() -> { if (curId != null) postNotif(app); });
        } else {
            worker.post(() -> { if (curId == null && pending == null) stopSvc(app); });
        }
        // Not sticky: a location service cannot be restarted from the background without background
        // location, and a trip cut short is closed by closeKilled and saved at the next launch instead.
        return START_NOT_STICKY;
    }

    /** Daylog swiped away from Recents: keep recording (that is the point). */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        worker.post(() -> { if (out != null) { try { out.flush(); out.getFD().sync(); } catch (IOException ignored) {} } });
        super.onTaskRemoved(rootIntent);
    }

    /** Destroyed while recording (the system stopped us): close the trip as a Stop would. */
    @Override
    public void onDestroy() {
        if (svc == this) svc = null;
        final Context app = getApplicationContext();
        worker.post(() -> { if (curId != null) finish(app, "system", null); });
        super.onDestroy();
    }
}
