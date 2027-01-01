package io.github.kishore2494.dailypulse;

import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Process;
import android.provider.Settings;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import androidx.activity.result.ActivityResult;

import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import android.content.pm.ResolveInfo;
import android.content.pm.PackageManager;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.util.Base64;
import com.getcapacitor.JSArray;
import java.io.ByteArrayOutputStream;

/**
 * HealthConnect bridge. Two independent sources:
 *
 *  1. SCREEN TIME via UsageStatsManager — event-paired foreground time (the accurate
 *     method, not the coarse per-package totals). Needs the special "Usage access" grant.
 *  2. STEPS / DISTANCE / CALORIES / SLEEP / EXERCISE / HEART RATE via Health Connect,
 *     read through HealthReader.kt.
 *
 * HC requires API 26 while this app is minSdk 24, so every call into HealthReader is
 * guarded by SDK_INT >= 26. Class loading is lazy, so on Android 7 HealthReader is never
 * loaded and its absent dependencies cannot throw. Any metric the user has not granted
 * comes back null rather than 0 — "no data" and "zero" are different facts.
 *
 * Screen time needs the special "Usage access" grant: requestPermissions()
 * reports the current state and opens the system settings page when missing.
 *
 * Build 126: screenTimeApps({date}) (each app's time, opens and hours, unlocks, first and last
 * use) and appIcons({pkgs}) for the Screen time page. The counting itself is ScreenTimeCore,
 * shared with screenTimeForDay so the two always agree. App names and icons need the apps to be
 * visible to Daylog on Android 11+: the manifest's <queries> names the launcher intent (no
 * QUERY_ALL_PACKAGES).
 *
 * Build 127: band data. requestBandPermissions() opens Health Connect's sheet for resting heart
 * rate, HRV, blood oxygen, breathing rate, skin temperature (where supported), active calories and
 * VO2 max — only when the person turns on Band data in Settings ▸ Auto-tracking; the original six
 * are still asked for on their own by requestHealthPermissions(). bandPermissionState() says which
 * band types this phone offers and which are allowed; openHealthSettings() opens Health Connect's
 * page for Daylog (after a second "Don't allow", Android stops showing the sheet). day({date, band})
 * also returns the night's sleep stages (READ_SLEEP covers them) and, when band is true, the band
 * metrics.
 */
@CapacitorPlugin(name = "HealthConnect")
public class HealthConnectPlugin extends Plugin {

    private static boolean hcSupported() { return Build.VERSION.SDK_INT >= 26; }

    @PluginMethod
    public void isAvailable(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("available", true);
        ret.put("screenTime", true);
        boolean hc = false, needsUpdate = false;
        if (hcSupported()) {
            try {
                java.util.Map<String, Object> st = HealthReader.status(getContext());
                hc = Boolean.TRUE.equals(st.get("available"));
                needsUpdate = Boolean.TRUE.equals(st.get("needsUpdate"));
            } catch (Throwable ignored) {}
        }
        ret.put("healthConnect", hc);
        ret.put("healthConnectNeedsUpdate", needsUpdate);
        call.resolve(ret);
    }

    /** Opens Health Connect's own permission sheet (separate from Usage access). */
    @PluginMethod
    public void requestHealthPermissions(PluginCall call) {
        if (!hcSupported()) { call.reject("health-connect-needs-android-8"); return; }
        try {
            startActivityForResult(call, HealthReader.permissionIntent(getContext()), "hcPermsResult");
        } catch (Throwable t) { call.reject("health-connect-unavailable"); }
    }

    @ActivityCallback
    private void hcPermsResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (!hcSupported()) { call.resolve(new JSObject().put("granted", 0).put("of", 6)); return; }
        try {
            HealthReader.grantedCount(getContext(), (granted, of) -> {
                JSObject r = new JSObject();
                r.put("granted", granted);
                r.put("of", of);
                call.resolve(r);
                return null;
            });
        } catch (Throwable t) { call.resolve(new JSObject().put("granted", 0).put("of", 6)); }
    }

    /** How many of our Health Connect reads the user has allowed. */
    @PluginMethod
    public void healthPermissionState(PluginCall call) {
        if (!hcSupported()) { call.resolve(new JSObject().put("granted", 0).put("of", 6).put("supported", false)); return; }
        try {
            HealthReader.grantedCount(getContext(), (granted, of) -> {
                JSObject r = new JSObject();
                r.put("granted", granted); r.put("of", of); r.put("supported", true);
                call.resolve(r);
                return null;
            });
        } catch (Throwable t) { call.resolve(new JSObject().put("granted", 0).put("of", 6).put("supported", true)); }
    }

    /* ---------- Build 127: band data ---------- */

    /** Opens Health Connect's sheet for the band types only. Resolves with bandPermissionState's shape. */
    @PluginMethod
    public void requestBandPermissions(PluginCall call) {
        if (!hcSupported()) { call.reject("health-connect-needs-android-8"); return; }
        try {
            startActivityForResult(call, HealthReader.bandPermissionIntent(getContext()), "hcBandPermsResult");
        } catch (Throwable t) { call.reject("health-connect-unavailable"); }
    }

    @ActivityCallback
    private void hcBandPermsResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        resolveBandState(call);
    }

    /** { supported: true|false, types: [keys this phone offers], granted: [keys allowed], sleep: bool } */
    @PluginMethod
    public void bandPermissionState(PluginCall call) { resolveBandState(call); }

    private void resolveBandState(PluginCall call) {
        if (!hcSupported()) { call.resolve(bandNone(false)); return; }
        try {
            HealthReader.bandState(getContext(), (types, granted, sleep) -> {
                JSArray t = new JSArray(), g = new JSArray();
                for (String k : types) t.put(k);
                for (String k : granted) g.put(k);
                JSObject r = new JSObject();
                r.put("supported", true); r.put("types", t); r.put("granted", g); r.put("sleep", Boolean.TRUE.equals(sleep));
                call.resolve(r);
                return null;
            });
        } catch (Throwable t) { call.resolve(bandNone(true)); }
    }

    private static JSObject bandNone(boolean supported) {
        JSObject r = new JSObject();
        r.put("supported", supported); r.put("types", new JSArray()); r.put("granted", new JSArray()); r.put("sleep", false);
        return r;
    }

    /**
     * Health Connect's own page for Daylog, where each type can be switched on or off. Needed
     * because Android stops showing the permission sheet after a second "Don't allow".
     * Android 14+: MANAGE_HEALTH_PERMISSIONS for this package; older: the Health Connect app's settings.
     */
    @PluginMethod
    public void openHealthSettings(PluginCall call) {
        String[] actions = Build.VERSION.SDK_INT >= 34
            ? new String[] { "android.health.connect.action.MANAGE_HEALTH_PERMISSIONS", "androidx.health.ACTION_HEALTH_CONNECT_SETTINGS" }
            : new String[] { "androidx.health.ACTION_HEALTH_CONNECT_SETTINGS" };
        for (String a : actions) {
            try {
                Intent i = new Intent(a);
                if (a.startsWith("android.health.connect")) i.putExtra(Intent.EXTRA_PACKAGE_NAME, getContext().getPackageName());
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(i);
                JSObject r = new JSObject(); r.put("opened", a);
                call.resolve(r);
                return;
            } catch (Throwable ignored) {}
        }
        call.reject("cannot-open-health-connect");
    }

    @Override
    @PluginMethod
    public void requestPermissions(PluginCall call) {
        boolean granted = hasUsageAccess();
        if (!granted) {
            try { // send the user straight to the Usage access screen — one switch to flip
                Intent i = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(i);
            } catch (Exception ignored) {}
        }
        JSObject ret = new JSObject();
        ret.put("granted", granted);
        call.resolve(ret);
    }

    private static final String[] METRICS = {
        "steps", "distanceMeters", "caloriesKcal", "sleepMinutes", "exerciseMinutes", "heartRateAvg",
        // build 127: sleep stages (no new permission) and band data (only with day({band: true}))
        "sleepDeepMin", "sleepLightMin", "sleepRemMin", "sleepAwakeMin",
        "restingHeartRate", "hrvRmssdMs", "spo2Pct", "respiratoryRate", "skinTempDeltaC",
        "activeCaloriesKcal", "vo2Max",
        // build 131: body temperature (Pebble Qore and other bands that write it instead of skin temperature)
        "bodyTempC", "restingHeartRateEst", "weightKg", "bodyFatPct", "bpSys", "bpDia", "floors",
        // build 135: when the sleep and the workouts were (lists of [start, end] and [kind, start, end])
        "sleepSessions", "exerciseSessions"
    };

    /** Today's Health Connect metrics. Anything not granted or unavailable stays null. */
    @PluginMethod
    public void today(PluginCall call) {
        if (!hcSupported()) { call.resolve(nulls()); return; }
        try {
            HealthReader.today(getContext(), (map) -> {
                JSObject ret = new JSObject();
                for (String k : METRICS) {
                    Object v = map.get(k);
                    ret.put(k, v == null ? JSObject.NULL : v);
                }
                call.resolve(ret);
                return null;
            });
        } catch (Throwable t) { call.resolve(nulls()); }
    }

    /** One calendar day's Health Connect metrics: { date: "YYYY-MM-DD" }. */
    @PluginMethod
    public void day(PluginCall call) {
        if (!hcSupported()) { call.resolve(nulls()); return; }
        String date = call.getString("date", "");
        boolean band = Boolean.TRUE.equals(call.getBoolean("band", false));
        try {
            HealthReader.day(getContext(), date, band, (map) -> {
                JSObject ret = new JSObject();
                for (String k : METRICS) { Object v = map.get(k); ret.put(k, v == null ? JSObject.NULL : v); }
                call.resolve(ret);
                return null;
            });
        } catch (Throwable t) { call.resolve(nulls()); }
    }

    /**
     * Screen time for one calendar day, plus the longest overnight stretch the phone sat
     * unused (a sleep estimate for people with no sleep tracker writing to Health Connect).
     * { date: "YYYY-MM-DD" } → { screenTimeMinutes, idleSleepMinutes, idleSleepStart, idleSleepEnd }
     *
     * Why the old count ran low against the phone's own Digital Wellbeing figure:
     *  - foreground time was paired per PACKAGE, so an app with two screens (a feed, then a
     *    player) overwrote its own start time and lost the gap;
     *  - an app already open at midnight lost everything until its first pause;
     *  - it was read only at sync time, so a finished day kept a partial total.
     * Pairing is now per activity class, events are read from 6 h before midnight and clipped
     * to the day, and the home screen and system UI are left out, as Wellbeing does.
     * Build 126: the pairing moved, unchanged, into ScreenTimeCore, which screenTimeApps shares.
     */
    @PluginMethod
    public void screenTimeForDay(PluginCall call) {
        if (!hasUsageAccess()) { call.reject("usage-access-not-granted"); return; }
        try {
            long now = System.currentTimeMillis();
            long dayStart = dayStartOf(call.getString("date", ""));
            long dayEnd = Math.min(nextMidnight(dayStart), now);
            if (dayEnd <= dayStart) { JSObject z = new JSObject(); z.put("screenTimeMinutes", 0); call.resolve(z); return; }
            ScreenTimeCore c = readDay(dayStart, dayEnd, dayEnd, now);

            JSObject ret = new JSObject();
            ret.put("screenTimeMinutes", (int) (c.totalMs / 60000));
            // only a believable night counts as sleep: 3 h or more
            if (c.bestGap >= 3L * 3600000L) {
                ret.put("idleSleepMinutes", (int) (c.bestGap / 60000));
                ret.put("idleSleepStart", c.bestFrom);
                ret.put("idleSleepEnd", c.bestTo);
            }
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("screen-time-failed: " + e.getMessage());
        }
    }

    /**
     * Build 126: which apps were used on one calendar day, for how long, how often, and when.
     * { date: "YYYY-MM-DD" } →
     * { date, totalMs, screenTimeMinutes, hours: [24 × ms], unlocks, unlockSource ("keyguard" | "screen"),
     *   screenOns, firstUseMin, lastUseMin, spans: [from, to, …] minutes of the day (build 135),
     *   apps: [{ pkg, label, cat, ms, opens, hours: [24 × ms] }] }  (most time first)
     *  - the same pairing as screenTimeForDay (ScreenTimeCore), so the apps' ms add up to totalMs,
     *    and totalMs / 60000 is screenTimeForDay's minutes;
     *  - hours: local clock hours; a stretch that crosses an hour is split at the boundary;
     *  - unlocks: the lock screen going away (KEYGUARD_HIDDEN, Android 9+), or the screen turning on
     *    when the phone sent none (no lock screen set, Android 8);
     *  - firstUseMin: minutes after midnight of the first use from 04:00 on (else the first of the
     *    day); lastUseMin: the last use, read on to 04:00 the next morning, so it can pass 1440;
     *    -1 = no use;
     *  - label: the app's name (null when Android does not show the app to Daylog, e.g. it was
     *    uninstalled since); cat: ApplicationInfo.category (Android 8+) as game, audio, video, image,
     *    social, news, maps, productivity, accessibility or undefined (null before Android 8).
     * Android keeps these events for about a week, so older days come back empty.
     */
    @PluginMethod
    public void screenTimeApps(PluginCall call) {
        if (!hasUsageAccess()) { call.reject("usage-access-not-granted"); return; }
        try {
            long now = System.currentTimeMillis();
            String date = call.getString("date", "");
            long dayStart = dayStartOf(date);
            long dayEnd = Math.min(nextMidnight(dayStart), now);
            JSObject ret = new JSObject();
            ret.put("date", date);
            if (dayEnd <= dayStart) {
                ret.put("totalMs", 0); ret.put("screenTimeMinutes", 0); ret.put("hours", longs(new long[24]));
                ret.put("unlocks", 0); ret.put("unlockSource", "screen"); ret.put("screenOns", 0);
                ret.put("firstUseMin", -1); ret.put("lastUseMin", -1); ret.put("apps", new JSArray());
                call.resolve(ret); return;
            }
            long tailEnd = Math.min(nextMidnight(dayStart) + 4L * 3600000L, now);   // 04:00 the next morning, for the night's last use
            ScreenTimeCore c = readDay(dayStart, dayEnd, tailEnd, now);
            PackageManager pm = getContext().getPackageManager();
            JSArray apps = new JSArray();
            for (ScreenTimeCore.App a : c.apps()) {
                JSObject o = new JSObject();
                o.put("pkg", a.pkg);
                String label = null, cat = null;
                try {
                    ApplicationInfo ai = pm.getApplicationInfo(a.pkg, 0);
                    CharSequence l = pm.getApplicationLabel(ai);
                    if (l != null) label = l.toString();
                    if (Build.VERSION.SDK_INT >= 26) cat = catName(ai.category);
                } catch (Exception ignored) {}   // not installed any more, or not visible to Daylog
                o.put("label", label == null ? JSObject.NULL : label);
                o.put("cat", cat == null ? JSObject.NULL : cat);
                o.put("ms", a.ms);
                o.put("opens", a.opens);
                o.put("hours", longs(a.hours));
                apps.put(o);
            }
            ret.put("totalMs", c.totalMs);
            ret.put("screenTimeMinutes", (int) (c.totalMs / 60000));
            ret.put("hours", longs(c.hours));
            ret.put("unlocks", c.unlocks());
            ret.put("unlockSource", c.unlockSource());
            ret.put("screenOns", c.screenOns);
            ret.put("firstUseMin", c.firstUseMin());
            ret.put("lastUseMin", c.lastUseMin());
            JSArray spans = new JSArray();   // build 135: when, not only how long (auto.js)
            for (int v : c.stretches()) spans.put(v);
            ret.put("spans", spans);
            ret.put("apps", apps);
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("screen-time-failed: " + e.getMessage());
        }
    }

    /**
     * Build 126: app icons for the Screen time page. { pkgs: [..], size?: 48 } →
     * { icons: { pkg: "data:image/webp;base64,…" } }. An app Android does not show to Daylog, or one
     * that is gone, is simply missing from the answer (the page draws a letter instead). At most 80
     * a call; size 24–96 px, default 48.
     */
    @PluginMethod
    public void appIcons(PluginCall call) {
        JSObject icons = new JSObject();
        try {
            JSArray pkgs = call.getArray("pkgs");
            int size = Math.max(24, Math.min(96, call.getInt("size", 48)));
            PackageManager pm = getContext().getPackageManager();
            int n = pkgs == null ? 0 : Math.min(80, pkgs.length());
            for (int i = 0; i < n; i++) {
                String pkg = pkgs.optString(i, null);
                if (pkg == null || pkg.isEmpty() || icons.has(pkg)) continue;
                try {
                    Drawable d = pm.getApplicationIcon(pkg);
                    Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                    Canvas cv = new Canvas(bmp);
                    d.setBounds(0, 0, size, size);
                    d.draw(cv);
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    @SuppressWarnings("deprecation")
                    Bitmap.CompressFormat f = Build.VERSION.SDK_INT >= 30 ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP;
                    bmp.compress(f, 82, out);
                    bmp.recycle();
                    icons.put(pkg, "data:image/webp;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP));
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        JSObject ret = new JSObject();
        ret.put("icons", icons);
        call.resolve(ret);
    }

    /** Local midnight of "YYYY-MM-DD" (today when the date is missing or malformed). */
    private static long dayStartOf(String date) {
        Calendar cal = Calendar.getInstance();
        if (date != null && date.matches("\\d{4}-\\d{2}-\\d{2}")) {
            cal.set(Integer.parseInt(date.substring(0, 4)), Integer.parseInt(date.substring(5, 7)) - 1, Integer.parseInt(date.substring(8, 10)));
        }
        cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0); cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    /** The real end of the day: 23 or 25 hours later on the two days the clock changes (build 135). */
    private static long nextMidnight(long dayStart) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(dayStart);
        cal.add(Calendar.DAY_OF_MONTH, 1);
        return cal.getTimeInMillis();
    }

    /** Local h:00 for h = 1..23 of the day starting at dayStart (a clock change moves some). */
    private static long[] localHours(long dayStart) {
        long[] l = new long[24];
        Calendar cal = Calendar.getInstance();
        for (int h = 1; h < 24; h++) {
            cal.setTimeInMillis(dayStart);
            cal.set(Calendar.HOUR_OF_DAY, h);
            l[h] = cal.getTimeInMillis();
        }
        return l;
    }

    /** Home screens and the system UI: never screen time (as Digital Wellbeing counts it). */
    private Set<String> skipPackages() {
        Set<String> skip = new HashSet<>();
        skip.add(ScreenTimeCore.SYSTEM_UI);
        try {
            Intent home = new Intent(Intent.ACTION_MAIN); home.addCategory(Intent.CATEGORY_HOME);
            for (ResolveInfo ri : getContext().getPackageManager().queryIntentActivities(home, PackageManager.MATCH_DEFAULT_ONLY))
                if (ri.activityInfo != null) skip.add(ri.activityInfo.packageName);
        } catch (Exception ignored) {}
        return skip;
    }

    /** The day's events through ScreenTimeCore: read from 6 h before midnight (apps already open) to tailEnd. */
    private ScreenTimeCore readDay(long dayStart, long dayEnd, long tailEnd, long now) {
        ScreenTimeCore c = new ScreenTimeCore(dayStart, dayEnd, tailEnd, ScreenTimeCore.hourBounds(dayStart, localHours(dayStart), nextMidnight(dayStart)), now, skipPackages());
        UsageStatsManager usm = (UsageStatsManager) getContext().getSystemService(Context.USAGE_STATS_SERVICE);
        UsageEvents events = usm.queryEvents(dayStart - 6L * 3600000L, c.tailEnd);
        UsageEvents.Event ev = new UsageEvents.Event();
        while (events.hasNextEvent()) {
            events.getNextEvent(ev);
            c.feed(ev.getEventType(), ev.getTimeStamp(), ev.getPackageName(), ev.getClassName());
        }
        c.finish();
        return c;
    }

    private static JSArray longs(long[] a) {
        JSArray r = new JSArray();
        for (long v : a) r.put(v);
        return r;
    }

    /** ApplicationInfo.category as a word (the numbers are public API constants). */
    private static String catName(int c) {
        switch (c) {
            case 0: return "game";
            case 1: return "audio";
            case 2: return "video";
            case 3: return "image";
            case 4: return "social";
            case 5: return "news";
            case 6: return "maps";
            case 7: return "productivity";
            case 8: return "accessibility";
            default: return "undefined";
        }
    }

    private static JSObject nulls() {
        JSObject ret = new JSObject();
        for (String k : METRICS) ret.put(k, JSObject.NULL);
        return ret;
    }

    @PluginMethod
    public void screenTimeToday(PluginCall call) {
        if (!hasUsageAccess()) { call.reject("usage-access-not-granted"); return; }
        try {
            Calendar cal = Calendar.getInstance();
            cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0);
            long start = cal.getTimeInMillis();
            long now = System.currentTimeMillis();

            UsageStatsManager usm = (UsageStatsManager) getContext().getSystemService(Context.USAGE_STATS_SERVICE);
            UsageEvents events = usm.queryEvents(start, now);
            // Pair RESUMED→PAUSED per package; unpaired RESUMED at the end counts to `now`.
            Map<String, Long> resumedAt = new HashMap<>();
            long totalMs = 0;
            UsageEvents.Event ev = new UsageEvents.Event();
            while (events.hasNextEvent()) {
                events.getNextEvent(ev);
                int t = ev.getEventType();
                String pkg = ev.getPackageName();
                if (t == UsageEvents.Event.ACTIVITY_RESUMED) {
                    resumedAt.put(pkg, ev.getTimeStamp());
                } else if (t == UsageEvents.Event.ACTIVITY_PAUSED || t == UsageEvents.Event.ACTIVITY_STOPPED) {
                    Long r = resumedAt.remove(pkg);
                    if (r != null && ev.getTimeStamp() > r) totalMs += ev.getTimeStamp() - r;
                }
            }
            for (Long r : resumedAt.values()) if (r != null && now > r) totalMs += now - r;   // still on screen

            JSObject ret = new JSObject();
            ret.put("screenTimeMinutes", (int) (totalMs / 60000));
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("screen-time-failed: " + e.getMessage());
        }
    }

    @PluginMethod
    public void openUsageAccess(PluginCall call) {
        try {
            Intent i = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) { call.reject("cannot-open-settings"); }
    }

    private boolean hasUsageAccess() {
        try {
            AppOpsManager appOps = (AppOpsManager) getContext().getSystemService(Context.APP_OPS_SERVICE);
            int mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(), getContext().getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) { return false; }
    }
}
