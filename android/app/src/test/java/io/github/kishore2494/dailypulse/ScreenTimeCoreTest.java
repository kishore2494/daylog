package io.github.kishore2494.dailypulse;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * ScreenTimeCore on the JVM (build 126). Run: ./gradlew :app:testDebugUnitTest
 * Times are minutes after the day's midnight; D0 is an arbitrary midnight in epoch ms.
 */
public class ScreenTimeCoreTest {
    static final long D0 = 1765152000000L;   // any midnight will do: the core only does arithmetic
    static final long M = 60000L, H = 3600000L;
    static final Set<String> SKIP = new HashSet<>(Arrays.asList("com.android.systemui", "com.home"));

    static long t(double minutes) { return D0 + Math.round(minutes * M); }

    static ScreenTimeCore core(long dayEnd, long tailEnd) {
        return new ScreenTimeCore(D0, dayEnd, tailEnd, null, D0 + 48 * H, SKIP);
    }
    static ScreenTimeCore fullDay() { return core(D0 + 24 * H, D0 + 24 * H); }

    static void use(ScreenTimeCore c, String pkg, String cls, double from, double to) {
        c.feed(ScreenTimeCore.RESUMED, t(from), pkg, cls);
        c.feed(ScreenTimeCore.PAUSED, t(to), pkg, cls);
    }

    static ScreenTimeCore.App app(ScreenTimeCore c, String pkg) {
        for (ScreenTimeCore.App a : c.apps()) if (a.pkg.equals(pkg)) return a;
        return null;
    }

    static long sum(long[] a) { long s = 0; for (long v : a) s += v; return s; }

    @Test public void oneStretchCountsAndOpensOnce() {
        ScreenTimeCore c = fullDay();
        use(c, "com.a", "Main", 600, 630);
        c.finish();
        assertEquals(30 * M, c.totalMs);
        assertEquals(30 * M, c.hours[10]);
        assertEquals(1, app(c, "com.a").opens);
        assertEquals(600, c.firstUseMin());
        assertEquals(630, c.lastUseMin());
    }

    @Test public void aStretchAcrossAnHourIsSplitAtTheBoundary() {
        ScreenTimeCore c = fullDay();
        use(c, "com.a", "Main", 10 * 60 + 50, 11 * 60 + 20);
        c.finish();
        assertEquals(10 * M, c.hours[10]);
        assertEquals(20 * M, c.hours[11]);
        assertEquals(10 * M, app(c, "com.a").hours[10]);
        assertEquals(20 * M, app(c, "com.a").hours[11]);
        assertEquals(30 * M, c.totalMs);
    }

    @Test public void anAppOpenAtMidnightCountsFromMidnightButWasOpenedYesterday() {
        ScreenTimeCore c = fullDay();
        use(c, "com.a", "Main", -30, 20);
        c.finish();
        assertEquals(20 * M, c.totalMs);
        assertEquals(20 * M, c.hours[0]);
        assertEquals(0, app(c, "com.a").opens);
    }

    @Test public void screenOffEndsEveryOpenStretch() {
        ScreenTimeCore c = fullDay();
        c.feed(ScreenTimeCore.RESUMED, t(720), "com.a", "Main");
        c.feed(ScreenTimeCore.SCREEN_OFF, t(730), "android", null);
        c.feed(ScreenTimeCore.PAUSED, t(800), "com.a", "Main");   // a late PAUSED adds nothing
        c.finish();
        assertEquals(10 * M, c.totalMs);
    }

    @Test public void anAppChangingItsOwnScreenIsOneOpen() {
        ScreenTimeCore c = fullDay();
        c.feed(ScreenTimeCore.RESUMED, t(540), "com.a", "Feed");
        c.feed(ScreenTimeCore.PAUSED, t(545), "com.a", "Feed");
        c.feed(ScreenTimeCore.RESUMED, t(545) + 300, "com.a", "Player");
        c.feed(ScreenTimeCore.STOPPED, t(545) + 400, "com.a", "Feed");
        c.feed(ScreenTimeCore.PAUSED, t(550), "com.a", "Player");
        c.finish();
        assertEquals(1, app(c, "com.a").opens);
        assertEquals(10 * M - 300, app(c, "com.a").ms);
    }

    @Test public void goingHomeAndBackIsTwoOpens_andHomeIsNotScreenTime() {
        ScreenTimeCore c = fullDay();
        use(c, "com.a", "Main", 540, 545);
        c.feed(ScreenTimeCore.RESUMED, t(545) + 200, "com.home", "Launcher");
        c.feed(ScreenTimeCore.PAUSED, t(545) + 900, "com.home", "Launcher");
        use(c, "com.a", "Main", 545 + 1000.0 / M, 550);
        use(c, "com.android.systemui", "Recents", 551, 552);
        c.finish();
        assertEquals(2, app(c, "com.a").opens);
        assertEquals(null, app(c, "com.home"));
        assertEquals(null, app(c, "com.android.systemui"));
    }

    @Test public void comingBackLaterIsANewOpen() {
        ScreenTimeCore c = fullDay();
        use(c, "com.a", "Main", 540, 545);
        use(c, "com.a", "Main", 546, 547);   // a minute later, nothing in between: a new visit
        c.feed(ScreenTimeCore.SCREEN_OFF, t(548), "android", null);
        c.feed(ScreenTimeCore.SCREEN_ON, t(548) + 500, "android", null);
        use(c, "com.a", "Main", 548 + 600.0 / M, 549);   // after the screen was off: new
        c.finish();
        assertEquals(3, app(c, "com.a").opens);
    }

    @Test public void unlocksAreKeyguardHiddenElseScreenOns() {
        ScreenTimeCore c = fullDay();
        for (int i = 0; i < 5; i++) c.feed(ScreenTimeCore.SCREEN_ON, t(100 + i * 60), "android", null);
        c.finish();
        assertEquals(5, c.unlocks());
        assertEquals("screen", c.unlockSource());
        ScreenTimeCore k = fullDay();
        for (int i = 0; i < 5; i++) k.feed(ScreenTimeCore.SCREEN_ON, t(100 + i * 60), "android", null);
        for (int i = 0; i < 3; i++) k.feed(ScreenTimeCore.KEYGUARD_HIDDEN, t(101 + i * 60), "android", null);
        k.feed(ScreenTimeCore.KEYGUARD_HIDDEN, t(-10), "android", null);   // yesterday's: not counted
        k.finish();
        assertEquals(3, k.unlocks());
        assertEquals("keyguard", k.unlockSource());
    }

    @Test public void firstUseIsTheMorningsAndLastUseReadsOnPastMidnight() {
        ScreenTimeCore c = core(D0 + 24 * H, D0 + 28 * H);
        use(c, "com.a", "Main", 60, 70);           // 01:00, still last night
        use(c, "com.a", "Main", 450, 460);         // 07:30, the morning
        use(c, "com.b", "Main", 23 * 60 + 50, 24 * 60 + 30);   // 23:50 → 00:30
        use(c, "com.b", "Main", 29 * 60, 29 * 60 + 5);         // 05:00 next day: past the tail, ignored
        c.finish();
        assertEquals(450, c.firstUseMin());
        assertEquals(24 * 60 + 30, c.lastUseMin());
        assertEquals(30 * M, c.totalMs);   // only the day's own minutes count
        ScreenTimeCore n = fullDay();
        use(n, "com.a", "Main", 60, 70);
        n.finish();
        assertEquals(60, n.firstUseMin());   // no use after 04:00: the first of the day
        ScreenTimeCore e = fullDay();
        e.finish();
        assertEquals(-1, e.firstUseMin());
        assertEquals(-1, e.lastUseMin());
    }

    @Test public void todayCountsAnAppStillOnScreenToNow() {
        ScreenTimeCore c = core(D0 + 15 * H + 30 * M, D0 + 15 * H + 30 * M);
        c.feed(ScreenTimeCore.RESUMED, t(900), "com.a", "Main");
        c.finish();
        assertEquals(30 * M, c.totalMs);
        assertEquals(930, c.lastUseMin());
    }

    @Test public void idleSleepIsTheLongestNightGap() {
        ScreenTimeCore c = fullDay();
        c.feed(ScreenTimeCore.SCREEN_OFF, t(-60), "android", null);   // 23:00 the evening before
        c.feed(ScreenTimeCore.SCREEN_ON, t(420), "android", null);    // 07:00
        c.finish();
        assertEquals(8 * H, c.bestGap);
    }

    @Test public void aClockChangeDayStillAddsUp() {
        long[] local = new long[24];
        for (int h = 1; h < 24; h++) local[h] = D0 + h * H;
        local[2] = D0 + 3 * H;   // 02:00 does not exist (clocks jump to 03:00)
        long[] b = ScreenTimeCore.hourBounds(D0, local);
        ScreenTimeCore c = new ScreenTimeCore(D0, D0 + 24 * H, D0 + 24 * H, b, D0 + 48 * H, SKIP);
        use(c, "com.a", "Main", 90, 200);
        c.finish();
        assertEquals(0, c.hours[2]);
        assertEquals(c.totalMs, sum(c.hours));
    }

    /* The old screenTimeForDay loop (build 120–125), kept here as the reference: the refactor must not
       change any day's total. */
    static long oldTotal(List<long[]> evs, String[] pkgs, String[] cls, long dayStart, long dayEnd) {
        Map<String, Long> resumedAt = new HashMap<>();
        long totalMs = 0;
        for (long[] e : evs) {
            int t = (int) e[0]; long ts = e[1];
            if (t == 16) {
                for (Long r : resumedAt.values()) { long a = Math.max(r, dayStart), b = Math.min(ts, dayEnd); if (b > a) totalMs += b - a; }
                resumedAt.clear();
                continue;
            }
            if (t == 15) continue;
            String pkg = e[2] < 0 ? null : pkgs[(int) e[2]];
            if (pkg == null || SKIP.contains(pkg)) continue;
            String key = pkg + "/" + cls[(int) e[3]];
            if (t == 1) { if (!resumedAt.containsKey(key)) resumedAt.put(key, ts); }
            else if (t == 2 || t == 23) {
                Long r = resumedAt.remove(key);
                if (r != null) { long a = Math.max(r, dayStart), b = Math.min(ts, dayEnd); if (b > a) totalMs += b - a; }
            }
        }
        for (Long r : resumedAt.values()) { long a = Math.max(r, dayStart); if (dayEnd > a) totalMs += dayEnd - a; }
        return totalMs;
    }

    @Test public void randomDays_sameTotalAsBefore_andAppsAndHoursAddUp() {
        String[] pkgs = { "com.a", "com.b", "com.c", "com.home", "com.android.systemui", "com.d" };
        String[] cls = { "One", "Two" };
        int[] types = { 1, 1, 1, 2, 2, 23, 15, 16, 18 };
        for (int seed = 1; seed <= 300; seed++) {
            Random rnd = new Random(seed);
            List<long[]> evs = new ArrayList<>();
            long ts = D0 - 6 * H + rnd.nextInt(3600000);
            while (ts < D0 + 26 * H) {
                ts += 1 + rnd.nextInt(rnd.nextInt(10) == 0 ? 7200000 : 600000);
                int type = types[rnd.nextInt(types.length)];
                long p = type >= 15 ? -1 : rnd.nextInt(pkgs.length);
                evs.add(new long[] { type, ts, p, rnd.nextInt(cls.length) });
            }
            long dayEnd = seed % 3 == 0 ? D0 + 13 * H + rnd.nextInt(3600000) : D0 + 24 * H;   // every third day is "today"
            long old = oldTotal(cutAt(evs, dayEnd), pkgs, cls, D0, dayEnd);
            for (long tail : new long[] { dayEnd, Math.max(dayEnd, D0 + 28 * H) }) {
                ScreenTimeCore c = core(dayEnd, tail);
                for (long[] e : cutAt(evs, c.tailEnd)) c.feed((int) e[0], e[1], e[2] < 0 ? "android" : pkgs[(int) e[2]], cls[(int) e[3]]);
                c.finish();
                assertEquals("seed " + seed + " tail " + (tail - D0) / H + "h: same day total as build 125", old, c.totalMs);
                assertEquals("seed " + seed + ": hours add up", c.totalMs, sum(c.hours));
                long apps = 0, appHours = 0;
                for (ScreenTimeCore.App a : c.apps()) { apps += a.ms; appHours += sum(a.hours); assertTrue(a.opens >= 0); }
                assertEquals("seed " + seed + ": apps add up", c.totalMs, apps);
                assertEquals("seed " + seed + ": app hours add up", c.totalMs, appHours);
                assertTrue(c.totalMs <= dayEnd - D0 || c.apps().size() > 1);   // only overlapping activities can pass the clock
            }
        }
    }

    @Test public void clockChange_realMidnight_andTheClocksMinutes() {
        long m = 60000L;
        for (int off : new int[] { -1, 1 }) {                                                             // 23 hours in spring, 25 in autumn; the change is at 02:00
            long end = D0 + (24 + off) * H;
            long[] local = new long[24];
            for (int h = 1; h < 24; h++) local[h] = D0 + (h <= 2 ? h : h + off) * H;
            ScreenTimeCore c = new ScreenTimeCore(D0, end, end, ScreenTimeCore.hourBounds(D0, local, end), D0 + 40 * H, new java.util.HashSet<>());
            c.feed(1, D0 + (13 + off) * H + 30 * m, "com.a", "One"); c.feed(2, D0 + (14 + off) * H, "com.a", "One");         // 13:30 to 14:00 on the clock
            c.feed(1, end - 30 * m, "com.a", "One"); c.feed(2, end + 30 * m, "com.a", "One");                                // over midnight
            c.finish();
            assertEquals("the day ends at the real midnight", 60 * m, c.totalMs);
            assertEquals(30 * m, c.hours[13]);
            assertEquals(30 * m, c.hours[23]);
            org.junit.Assert.assertArrayEquals(new int[] { 810, 840, 1410, 1440 }, c.stretches());
        }
    }

    @Test public void stretches_joinShortGaps_andStayInOrder() {
        ScreenTimeCore c = core(D0 + 24 * H, D0 + 24 * H);
        long m = 60000L;
        c.feed(1, D0 + 600 * m, "com.a", "One"); c.feed(2, D0 + 610 * m, "com.a", "One");
        c.feed(1, D0 + 610 * m + 30000L, "com.b", "One"); c.feed(2, D0 + 620 * m, "com.b", "One");       // half a minute between two apps
        c.feed(1, D0 + 640 * m, "com.a", "One"); c.feed(2, D0 + 640 * m + 10000L, "com.a", "One");       // a glance
        c.feed(1, D0 + 700 * m, "com.a", "One"); c.feed(2, D0 + 705 * m, "com.a", "One");
        c.finish();
        org.junit.Assert.assertArrayEquals(new int[] { 600, 620, 700, 705 }, c.stretches());
        ScreenTimeCore many = core(D0 + 24 * H, D0 + 24 * H);
        for (int i = 0; i < 480; i++) { many.feed(1, D0 + i * 3 * m, "com.a", "One"); many.feed(2, D0 + i * 3 * m + 40000L, "com.a", "One"); }
        many.finish();
        int[] s = many.stretches();
        assertTrue(s.length <= 400 && s.length > 0);
        for (int i = 1; i < s.length; i++) assertTrue(s[i] >= s[i - 1]);
    }

    static List<long[]> cutAt(List<long[]> evs, long end) {
        List<long[]> l = new ArrayList<>();
        for (long[] e : evs) if (e[1] < end) l.add(e);
        return l;
    }
}
