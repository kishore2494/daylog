package io.github.kishore2494.dailypulse;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The sound the recognizer gets (build 136): right pitch, nothing folded down from above 8 kHz, and the same from any starting point. */
public class SpeechSoundTest {

    private static float[] tone(double hz, int rate, double sec) {
        float[] x = new float[(int) (rate * sec)];
        for (int i = 0; i < x.length; i++) x[i] = (float) (0.5 * Math.sin(2 * Math.PI * hz * i / rate));
        return x;
    }

    private static float[] run(float[] x, int rate, int step, int first, long from) {
        SpeechSound.Resampler r = new SpeechSound.Resampler(rate, from);
        SpeechSound.Floats o = new SpeechSound.Floats();
        for (int i = first; i < x.length; i += step) {
            int n = Math.min(step, x.length - i);
            float[] p = new float[n];
            System.arraycopy(x, i, p, 0, n);
            r.feed(p, n, i);
            r.take(o, false);
        }
        r.take(o, true);
        float[] y = new float[o.n];
        System.arraycopy(o.a, o.at, y, 0, o.n);
        return y;
    }

    @Test public void aToneKeepsItsPitchAndLoudness_fromEveryRate() {
        for (int rate : new int[] { 44100, 48000, 22050, 16000, 8000 }) {
            float[] y = run(tone(1000, rate, 2), rate, 1024, 0, 0);
            assertEquals("length at " + rate, 32000, y.length, 1);
            double worst = 0;
            for (int i = 400; i < y.length - 400; i++) worst = Math.max(worst, Math.abs(y[i] - 0.5 * Math.sin(2 * Math.PI * 1000 * i / 16000)));
            assertTrue(rate + ": off by " + worst, worst < 0.01);
        }
    }

    @Test public void whatIsTooHighIsTakenOut_notFoldedDown() {
        float[] y = run(tone(11000, 44100, 1), 44100, 1024, 0, 0);
        double loud = 0;
        for (int i = 400; i < y.length - 400; i++) loud = Math.max(loud, Math.abs(y[i]));
        assertTrue("left over: " + loud, loud < 0.005);
    }

    @Test public void goingOnInTheMiddleGivesTheSameSound() {
        float[] x = tone(700, 44100, 40), all = run(x, 44100, 1024, 0, 0);
        int frame = 1024 * 400;                        // where a frame begins, a little before the place wanted
        long from = (long) (frame + 9000) * 160 / 441;
        float[] y = run(x, 44100, 1000, frame, from);
        assertEquals(all.length - from, y.length, 1);
        for (int i = 0; i < y.length; i += 7) assertEquals("at " + i, all[(int) from + i], y[i], 1e-4);
    }

    @Test public void aPieceEndsWhereItIsQuiet() {
        float[] x = new float[16000 * 60];
        for (int i = 0; i < x.length; i++) x[i] = i > 16000 * 38 && i < 16000 * 39 ? 0 : 0.3f;
        int cut = SpeechSound.quiet(x, 0, 16000 * 45, 15);
        assertTrue("cut at " + cut / 16000.0, cut > 16000 * 38 && cut < 16000 * 39);
    }

    @Test public void theBufferKeepsItsOrder() {
        SpeechSound.Floats f = new SpeechSound.Floats();
        int in = 0, out = 0;
        for (int round = 0; round < 40; round++) {
            for (int i = 0; i < 90000; i++) f.add(in++ % 100000);
            for (int i = 0; i < 80000; i += 1000) assertEquals((out + i) % 100000, f.a[f.at + i], 0);
            f.drop(80000);
            out += 80000;
        }
        assertEquals(in - out, f.n);
    }
}
