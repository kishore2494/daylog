package io.github.kishore2494.dailypulse;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Noticed travel, in plain Java (no Android classes), so the JVM unit tests run the real code
 * (build 135, 2026-12-30). MoveReceiver writes down what Android's activity recognition says
 * ("started walking", "left a vehicle"); this class keeps that list short and turns it into
 * stretches of time for the web app's Time screen (auto.js).
 *
 * The list is one string: "type,enter,time;type,enter,time;…" with the types below and 1 for
 * "started", 0 for "stopped". Nothing about the place is in it, because Android never says it here.
 */
final class MoveCore {
    // DetectedActivity's numbers (public constants), plus our own for "the phone was off".
    static final int VEHICLE = 0, BICYCLE = 1, STILL = 3, WALKING = 7, RUNNING = 8, BREAK = -1;
    static final long KEEP_MS = 10L * 86400000L;
    static final int MAX_EVENTS = 2000;

    private MoveCore() {}

    static final class Span {
        final String kind; final long from, to;
        Span(String kind, long from, long to) { this.kind = kind; this.from = from; this.to = to; }
    }

    static String kindOf(int type) {
        switch (type) {
            case VEHICLE: return "vehicle";
            case BICYCLE: return "cycle";
            case WALKING: return "walk";
            case RUNNING: return "run";
            default: return null;
        }
    }

    /** Longer than this without a word that it ended: the end was lost, so the stretch is not told at all. */
    static long longest(int type) {
        return (type == VEHICLE ? 14L : type == BICYCLE ? 8L : type == WALKING ? 5L : 4L) * 3600000L;
    }

    static List<long[]> parse(String s) {
        List<long[]> l = new ArrayList<>();
        if (s == null) return l;
        for (String p : s.split(";")) {
            String[] v = p.split(",");
            if (v.length != 3) continue;
            try { l.add(new long[] { Long.parseLong(v[0]), Long.parseLong(v[1]), Long.parseLong(v[2]) }); } catch (NumberFormatException ignored) {}
        }
        return l;
    }

    /** The list with one more event, without what is older than ten days, the same event only once. */
    static String add(String s, int type, boolean enter, long at, long now) {
        List<long[]> l = parse(s);
        boolean there = false;
        for (long[] e : l) if (e[0] == type && e[1] == (enter ? 1 : 0) && Math.abs(e[2] - at) < 1000L) there = true;
        if (!there) l.add(new long[] { type, enter ? 1 : 0, at });
        sort(l);
        StringBuilder b = new StringBuilder();
        for (int i = Math.max(0, l.size() - MAX_EVENTS); i < l.size(); i++) {
            long[] e = l.get(i);
            if (e[2] < now - KEEP_MS || e[2] > now + 60000L) continue;
            if (b.length() > 0) b.append(';');
            b.append(e[0]).append(',').append(e[1]).append(',').append(e[2]);
        }
        return b.toString();
    }

    /** By time; of two events at one moment, "stopped" comes before "started". */
    private static void sort(List<long[]> l) {
        Collections.sort(l, (x, y) -> x[2] != y[2] ? Long.compare(x[2], y[2]) : Long.compare(x[1], y[1]));
    }

    /**
     * Stretches that began at or after `from`. A person does one thing at a time: starting the next one,
     * standing still or the phone being switched off ends the one before. One that still goes on ends at `now`.
     */
    static List<Span> spans(String s, long from, long now) {
        List<long[]> l = parse(s);
        sort(l);
        List<Span> out = new ArrayList<>();
        int type = BREAK; long start = -1;
        for (long[] e : l) {
            int t = (int) e[0]; boolean enter = e[1] == 1; long at = e[2];
            if (at > now) break;
            if (enter && t == type && start >= 0) continue;                       // told twice: it only goes on
            if (!enter && t != type) continue;                                    // the end of something that is over already
            if (start >= 0 && t != BREAK) close(out, type, start, at, from);       // BREAK, the phone was off: when it ended is not known
            start = -1;
            if (enter && kindOf(t) != null) { type = t; start = at; }
        }
        if (start >= 0) close(out, type, start, now, from);
        return out;
    }

    private static void close(List<Span> out, int type, long a, long b, long from) {
        String k = kindOf(type);
        if (k == null || a < from || b - a < 60000L || b - a > longest(type)) return;
        out.add(new Span(k, a, b));
    }
}
