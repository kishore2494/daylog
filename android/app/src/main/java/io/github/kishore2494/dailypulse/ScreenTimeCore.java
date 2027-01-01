package io.github.kishore2494.dailypulse;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The screen-time count for one calendar day, in plain Java (no Android classes), so the JVM unit
 * tests in app/src/test run the real code (build 126, 2026-12-08).
 *
 * HealthConnectPlugin reads the day's UsageEvents and feeds them here one by one. Both
 * screenTimeForDay (the day total, since build 120) and screenTimeApps (per app, build 126) use this
 * same pairing, so the apps' minutes always add up to the day total the rest of the app shows.
 *
 * The pairing (unchanged from build 120's screenTimeForDay):
 *  - foreground time is paired per ACTIVITY (package + class), RESUMED → PAUSED or STOPPED, so an
 *    app with two screens does not overwrite its own start time;
 *  - events are read from 6 h before midnight and every stretch is clipped to the day, so an app
 *    already open at midnight counts from 00:00;
 *  - the screen turning off ends every open stretch (some phones never send the PAUSED);
 *  - the home screen and the system UI are left out, as Digital Wellbeing does;
 *  - a stretch still open when the events end counts to the end of the day (or now, today).
 *
 * Added for build 126: each app's time and opens, the time in each local hour (a stretch that crosses
 * an hour is split at the boundary), unlocks, and the first and last use.
 */
final class ScreenTimeCore {
    // UsageEvents.Event type numbers (public API constants, stable since they were added).
    static final int RESUMED = 1, PAUSED = 2, SCREEN_ON = 15, SCREEN_OFF = 16, KEYGUARD_HIDDEN = 18, STOPPED = 23;
    static final String SYSTEM_UI = "com.android.systemui";
    /** An app changing its own screen (pause one activity, resume the next) is the same visit, not a new open. */
    static final long SAME_VISIT_MS = 2000L;

    static final class App {
        final String pkg;
        long ms;
        int opens;
        final long[] hours = new long[24];
        App(String pkg) { this.pkg = pkg; }
    }

    final long dayStart, dayEnd, tailEnd, nightFrom, nightTo;
    /** bounds[h] .. bounds[h + 1] is local hour h; bounds[0] = midnight, bounds[24] = midnight + 24 h. */
    final long[] bounds;
    final Set<String> skip;

    private final Map<String, Long> resumedAt = new HashMap<>();   // "pkg/class" → when it came to the front
    private final Map<String, Long> lastEndAt = new HashMap<>();   // pkg → when its last open activity closed
    private final Map<String, App> apps = new HashMap<>();
    final long[] hours = new long[24];
    long totalMs = 0;
    int keyguardHidden = 0, screenOns = 0;
    private long firstAny = -1, firstUse = -1, lastUse = -1;
    private String lastFront = null;
    private final List<long[]> onScreen = new ArrayList<>();   // build 135: every stretch of any app, clipped to the day
    // the longest stretch the screen stayed off overnight (the idle-sleep estimate)
    private long offAt = -1;
    long bestGap = 0, bestFrom = 0, bestTo = 0;

    /**
     * @param dayStart local midnight of the day
     * @param dayEnd   end of the counted day: midnight + 24 h, or now when the day is today
     * @param tailEnd  events after dayEnd are still read up to here, for the last use of the night
     *                 (screenTimeApps: 04:00 the next morning, or now); dayEnd when not wanted
     * @param bounds   25 hour boundaries (see {@link #hourBounds}); null = plain 1 h steps
     * @param now      the current time, for the idle-sleep window
     * @param skip     packages that are never screen time (home screens, system UI)
     */
    ScreenTimeCore(long dayStart, long dayEnd, long tailEnd, long[] bounds, long now, Set<String> skip) {
        this.dayStart = dayStart;
        this.dayEnd = dayEnd;
        this.tailEnd = Math.max(dayEnd, tailEnd);
        this.nightFrom = dayStart - 6L * 3600000L;                      // 18:00 the evening before
        this.nightTo = Math.min(dayStart + 14L * 3600000L, now);        // → 14:00
        this.bounds = bounds != null && bounds.length == 25 ? bounds : hourBounds(dayStart, null);
        this.skip = skip;
    }

    /**
     * Hour boundaries for the day. `local[h]` (h = 1..23) is the epoch time of local h:00, which the
     * caller works out with a Calendar so a day with a clock change gets its real hours; null = plain
     * hours. Every boundary is kept inside the day and in order, so the 24 buckets always add up to
     * exactly the day's total.
     */
    static long[] hourBounds(long dayStart, long[] local) { return hourBounds(dayStart, local, dayStart + 24L * 3600000L); }

    /** `end`: the next local midnight, 23 or 25 hours on when the clock changes. */
    static long[] hourBounds(long dayStart, long[] local, long end) {
        long[] b = new long[25];
        b[0] = dayStart;
        b[24] = end;
        for (int h = 1; h < 24; h++) {
            long v = local != null && local.length > h && local[h] > 0 ? local[h] : dayStart + h * 3600000L;
            b[h] = Math.max(b[h - 1], Math.min(v, b[24]));
        }
        return b;
    }

    private App app(String pkg) {
        App a = apps.get(pkg);
        if (a == null) { a = new App(pkg); apps.put(pkg, a); }
        return a;
    }

    private boolean hasOpen(String pkg) {
        String pre = pkg + "/";
        for (String k : resumedAt.keySet()) if (k.startsWith(pre)) return true;
        return false;
    }

    private static String pkgOf(String key) {
        int i = key.indexOf('/');
        return i < 0 ? key : key.substring(0, i);
    }

    /** One stretch of an app on screen, from `a` to `b`: clipped to the day, split into hours. */
    private void span(String pkg, long a, long b) {
        // the last use of the night may fall after midnight (up to tailEnd)
        long lb = Math.min(b, tailEnd);
        if (lb > Math.max(a, dayStart) && lb > lastUse) lastUse = lb;
        a = Math.max(a, dayStart);
        b = Math.min(b, dayEnd);
        if (b <= a) return;
        onScreen.add(new long[] { a, b });
        App ap = app(pkg);
        totalMs += b - a;
        ap.ms += b - a;
        for (int h = 0; h < 24; h++) {
            long x = Math.max(a, bounds[h]), y = Math.min(b, bounds[h + 1]);
            if (y > x) { hours[h] += y - x; ap.hours[h] += y - x; }
        }
        if (firstAny < 0 || a < firstAny) firstAny = a;
        long d4 = bounds[4];                                   // the morning's first use counts from 04:00
        if (b > d4) { long c = Math.max(a, d4); if (firstUse < 0 || c < firstUse) firstUse = c; }
    }

    /** One UsageEvents event, in time order. `cls` may be null. */
    void feed(int type, long ts, String pkg, String cls) {
        if (type == SCREEN_OFF) {
            if (offAt < 0) offAt = ts;
            // screen off ends every open stretch: an app left in front while the phone sleeps is
            // not screen time, and some phones never send it a PAUSED
            for (Map.Entry<String, Long> e : resumedAt.entrySet()) span(pkgOf(e.getKey()), e.getValue(), ts);
            resumedAt.clear();
            lastFront = null;
            return;
        }
        if (type == SCREEN_ON) {
            if (ts >= dayStart && ts < dayEnd) screenOns++;
            if (offAt >= 0) {
                long a = Math.max(offAt, nightFrom), b = Math.min(ts, nightTo);
                if (b - a > bestGap) { bestGap = b - a; bestFrom = a; bestTo = b; }
            }
            offAt = -1;
            return;
        }
        if (type == KEYGUARD_HIDDEN) {
            if (ts >= dayStart && ts < dayEnd) keyguardHidden++;
            return;
        }
        if (pkg == null) return;
        if (skip != null && skip.contains(pkg)) {
            // the home screen between two apps makes the second one a new open
            if (type == RESUMED && !SYSTEM_UI.equals(pkg)) lastFront = pkg;
            return;
        }
        String key = pkg + "/" + cls;
        if (type == RESUMED) {
            if (!resumedAt.containsKey(key)) {
                boolean open = hasOpen(pkg);
                Long end = lastEndAt.get(pkg);
                boolean sameVisit = pkg.equals(lastFront) && end != null && ts - end <= SAME_VISIT_MS;
                if (!open && !sameVisit && ts >= dayStart && ts < dayEnd) app(pkg).opens++;
                resumedAt.put(key, ts);
            }
            lastFront = pkg;
        } else if (type == PAUSED || type == STOPPED) {
            Long r = resumedAt.remove(key);
            if (r != null) {
                span(pkg, r, ts);
                if (!hasOpen(pkg)) lastEndAt.put(pkg, ts);
            }
        }
    }

    /** Call once after the last event. */
    void finish() {
        for (Map.Entry<String, Long> e : resumedAt.entrySet()) {
            long r = e.getValue();
            if (tailEnd > Math.max(r, dayStart) && tailEnd > lastUse) lastUse = tailEnd;   // still on screen
            long a = Math.max(r, dayStart);
            if (dayEnd > a) span(pkgOf(e.getKey()), a, dayEnd);
        }
        resumedAt.clear();
        if (offAt >= 0) {
            long a = Math.max(offAt, nightFrom), b = nightTo;
            if (b - a > bestGap) { bestGap = b - a; bestFrom = a; bestTo = b; }
        }
    }

    /** Apps with any time or any open, most time first. */
    List<App> apps() {
        List<App> l = new ArrayList<>();
        for (App a : apps.values()) if (a.ms > 0 || a.opens > 0) l.add(a);
        Collections.sort(l, (x, y) -> x.ms != y.ms ? Long.compare(y.ms, x.ms) : Integer.compare(y.opens, x.opens));
        return l;
    }

    /**
     * Build 135: when the phone was in use, whichever app it was: [from, to, from, to, …] in minutes after
     * midnight. Looks less than a minute apart are one; so many that it would be more than 200 stretches
     * are joined with a wider gap. Less than half a minute is left out. The minutes are the clock's (13:30 is
     * always 810), also on a day the clock changes.
     */
    int[] stretches() {
        List<long[]> l = new ArrayList<>(onScreen), m = l;
        Collections.sort(l, (x, y) -> Long.compare(x[0], y[0]));
        for (long gap = 60000L; ; gap *= 2) {
            m = new ArrayList<>();
            for (long[] v : l) {
                long[] p = m.isEmpty() ? null : m.get(m.size() - 1);
                if (p != null && v[0] - p[1] <= gap) p[1] = Math.max(p[1], v[1]); else m.add(v.clone());
            }
            if (m.size() <= 200) break;
        }
        int[] out = new int[m.size() * 2];
        int n = 0;
        for (long[] v : m) {
            int a = clockMin(v[0]), b = clockMin(v[1]);
            if (b > a) { out[n++] = a; out[n++] = b; }
        }
        return java.util.Arrays.copyOf(out, n);
    }

    /** What the clock showed at `t`, in minutes after midnight. */
    private int clockMin(long t) {
        int h = 23;
        while (h > 0 && bounds[h] > t) h--;
        return h * 60 + (int) Math.min(60, Math.round((t - bounds[h]) / 60000.0));
    }

    /** Unlocks: the lock screen going away (Android 9+). A phone with no lock screen sends none: screen-ons then. */
    int unlocks() { return keyguardHidden > 0 ? keyguardHidden : screenOns; }
    String unlockSource() { return keyguardHidden > 0 ? "keyguard" : "screen"; }

    /** Minutes after midnight of the first use from 04:00 on (else the first use of the day); -1 = none. */
    int firstUseMin() {
        long f = firstUse >= 0 ? firstUse : firstAny;
        return f < 0 ? -1 : (int) ((f - dayStart) / 60000L);
    }

    /** Minutes after midnight of the last use, which can pass 1440 (00:30 the next morning = 1470); -1 = none. */
    int lastUseMin() { return lastUse < 0 ? -1 : (int) ((lastUse - dayStart) / 60000L); }
}
