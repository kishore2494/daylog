package io.github.kishore2494.dailypulse;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;
import java.util.Random;

public class MoveCoreTest {
    static final long D0 = 1798588800000L, M = 60000L, H = 60 * M, NOW = D0 + 20 * H;

    static String day(long now, long... v) {   // type, enter, minute of the day, …
        String s = "";
        for (int i = 0; i < v.length; i += 3) s = MoveCore.add(s, (int) v[i], v[i + 1] == 1, D0 + v[i + 2] * M, now);
        return s;
    }

    static String told(List<MoveCore.Span> l) {
        StringBuilder b = new StringBuilder();
        for (MoveCore.Span s : l) b.append(s.kind).append(' ').append((s.from - D0) / M).append('-').append((s.to - D0) / M).append("; ");
        return b.toString().trim();
    }

    @Test public void walkBusWalk() {
        String s = day(NOW, 7, 1, 540, 7, 0, 550, 0, 1, 552, 0, 0, 590, 7, 1, 590, 3, 1, 600);
        assertEquals("walk 540-550; vehicle 552-590; walk 590-600;", told(MoveCore.spans(s, D0, NOW)));
    }

    @Test public void lostEndIsClosedByTheNextThing_andAnEndlessOneIsNotTold() {
        assertEquals("walk 540-560; run 560-580;", told(MoveCore.spans(day(NOW, 7, 1, 540, 8, 1, 560, 8, 0, 580), D0, NOW)));
        assertEquals("", told(MoveCore.spans(day(NOW, 7, 1, 300), D0, NOW)));                      // walking for 15 hours: no
        assertEquals("walk 1190-1200;", told(MoveCore.spans(day(NOW, 7, 1, 1190), D0, NOW)));      // still walking
        assertEquals("", told(MoveCore.spans(day(NOW, 0, 1, 540, -1, 1, 600), D0, NOW)));   // the phone was off until 600: when the ride ended is not known
    }

    @Test public void toldTwice_tooShort_andStrayEnds() {
        assertEquals("cycle 540-570;", told(MoveCore.spans(day(NOW, 1, 1, 540, 1, 1, 555, 1, 0, 570, 1, 0, 571, 7, 0, 580), D0, NOW)));
        String s = MoveCore.add(MoveCore.add("", 7, true, D0, NOW), 7, false, D0 + 30000L, NOW);
        assertEquals("", told(MoveCore.spans(s, D0, NOW)));
    }

    @Test public void lateAndRepeatedEvents_oldOnesGo_brokenTextIsSkipped() {
        String s = day(NOW, 0, 0, 590, 0, 1, 552, 0, 1, 552);                                       // the end arrived first
        assertEquals(2, MoveCore.parse(s).size());
        assertEquals("vehicle 552-590;", told(MoveCore.spans(s, D0, NOW)));
        assertEquals("", MoveCore.add("7,1," + (NOW - 11 * 24 * H), 7, true, NOW - 12 * 24 * H, NOW));
        assertEquals("vehicle 552-590;", told(MoveCore.spans("x;;1,2;a,b,c;" + s, D0, NOW)));
        assertEquals("", told(MoveCore.spans(null, D0, NOW)));
        assertEquals("", told(MoveCore.spans(s, D0 + 560 * M, NOW)));                              // began before what was asked for
    }

    @Test public void randomDays_neverTwoThingsAtOnce() {
        int[] types = { 0, 1, 3, 7, 8, -1 };
        for (int seed = 1; seed <= 500; seed++) {
            Random r = new Random(seed);
            String s = "";
            for (int i = 0; i < 120; i++) s = MoveCore.add(s, types[r.nextInt(types.length)], r.nextInt(3) > 0, D0 + (long) (r.nextDouble() * 20 * H), NOW);
            long last = 0;
            for (MoveCore.Span x : MoveCore.spans(s, D0, NOW)) {
                assertTrue("seed " + seed, x.from >= last && x.to > x.from && x.to <= NOW);
                last = x.to;
            }
        }
    }

    @Test public void theListStaysShort() {
        String s = "";
        for (int i = 0; i < 2600; i++) s = MoveCore.add(s, i % 2 == 0 ? 7 : 3, true, NOW - (2600 - i) * 2 * M, NOW);
        assertTrue(MoveCore.parse(s).size() <= MoveCore.MAX_EVENTS);
    }
}
