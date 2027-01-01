package io.github.kishore2494.dailypulse;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/**
 * A recording as sound the recognizer can read: 16 kHz, one channel, opened a little at a time, so three hours need no more memory
 * than a minute. It can start anywhere (from), which is how work goes on after Android stopped it.
 */
final class SpeechSound implements Closeable {

    static final int RATE = 16000;

    /** Samples that grow at the end and are taken from the front. */
    static final class Floats {
        float[] a = new float[RATE * 30];
        int at, n;

        void add(float x) {
            if (at + n == a.length) {
                float[] b = n * 2 > a.length ? new float[a.length * 2] : a;
                System.arraycopy(a, at, b, 0, n);
                a = b;
                at = 0;
            }
            a[at + n++] = x;
        }

        void drop(int k) { at += k; n -= k; }
    }

    /** Any rate to 16 kHz with a windowed sinc. Positions are counted from the beginning of the recording, so it can start in the middle. */
    static final class Resampler {
        private final int up, down, half;
        private final float[][] tab;
        private float[] in = new float[16384];
        private int len;
        private long base = -1, out;

        Resampler(int rate, long firstOut) {
            int g = gcd(RATE, rate);
            up = RATE / g;
            down = rate / g;
            double c = Math.min(1, (double) RATE / rate) * 0.94;
            half = (int) Math.ceil(16 / c);
            tab = new float[up][2 * half];
            for (int p = 0; p < up; p++) {
                double sum = 0;
                for (int k = 0; k < 2 * half; k++) {
                    double d = k - half + 1 - (double) p / up, x = Math.PI * c * d, w = Math.cos(Math.PI * d / (2 * half + 1));
                    double h = (Math.abs(x) < 1e-9 ? 1 : Math.sin(x) / x) * w * w;
                    tab[p][k] = (float) h;
                    sum += h;
                }
                for (int k = 0; k < 2 * half; k++) tab[p][k] /= (float) sum;
            }
            out = firstOut;
        }

        private static int gcd(int a, int b) { return b == 0 ? a : gcd(b, a % b); }

        /** n samples; at = where the first one stands in the recording (only looked at the first time). */
        void feed(float[] x, int n, long at) {
            if (base < 0) base = at;
            if (len + n > in.length) {
                float[] b = new float[Math.max(in.length * 2, len + n)];
                System.arraycopy(in, 0, b, 0, len);
                in = b;
            }
            System.arraycopy(x, 0, in, len, n);
            len += n;
        }

        void take(Floats to, boolean end) {
            if (base < 0) return;
            for (;;) {
                long pos = out * down, i = pos / up;
                if (end ? i >= base + len : i + half >= base + len) break;
                float[] h = tab[(int) (pos % up)];
                float s = 0;
                int j = (int) (i - half + 1 - base);
                for (int k = 0; k < h.length; k++, j++) if (j >= 0 && j < len) s += h[k] * in[j];
                to.add(s);
                out++;
            }
            int old = (int) Math.min(len, Math.max(0, out * down / up - half - base));
            if (old > 0) {
                System.arraycopy(in, old, in, 0, len - old);
                len -= old;
                base += old;
            }
        }
    }

    /** The quietest moment in the last `back` seconds before `end`, so that no word is cut in two. The same rule as in speech-audio.js. */
    static int quiet(float[] x, int at, int end, int back) {
        final int w = 4800, h = 1600;
        double best = Double.MAX_VALUE;
        int cut = end;
        for (int i = Math.max(0, end - back * RATE); i + w <= end; i += h) {
            double s = 0;
            for (int j = i; j < i + w; j += 4) s += Math.abs(x[at + j]);
            if (s < best) { best = s; cut = i + w / 2; }
        }
        return cut;
    }

    // ---------------------------------------------------------------------------------------------

    private final MediaExtractor ex = new MediaExtractor();
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final FileInputStream file;
    private MediaCodec codec;
    private Resampler rs;
    private final long from;
    private int rate, channels;
    private boolean inEnd, outEnd;
    private float[] mono = new float[4096];
    private long moved = System.nanoTime();
    /** Length in seconds as the file says it, or 0. */
    final double seconds;

    SpeechSound(File f, long from) throws IOException {
        this.from = from;
        file = new FileInputStream(f);
        try {
            ex.setDataSource(file.getFD());
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount() && fmt == null; i++) {
                MediaFormat t = ex.getTrackFormat(i);
                String m = t.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) { ex.selectTrack(i); fmt = t; }
            }
            if (fmt == null) throw new IOException("no sound in the file");
            seconds = fmt.containsKey(MediaFormat.KEY_DURATION) ? fmt.getLong(MediaFormat.KEY_DURATION) / 1e6 : 0;
            rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            long want = from * 1_000_000L / RATE;
            if (from > 0 && !f.getName().endsWith(RecorderService.EXT_LIVE)) {   // .aac has no index: its places are guesses, so it is read from the start
                ex.seekTo(Math.max(0, want - 150_000), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                long at = ex.getSampleTime();
                if (at < 0 || at > want - 20_000) ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
            }
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            codec.configure(fmt, null, null, 0);
            codec.start();
        } catch (IOException | RuntimeException e) {
            close();
            throw e instanceof IOException ? (IOException) e : new IOException("this file cannot be opened", e);
        }
    }

    /** Opens a little more and adds it to `to`; false when the recording is at its end. */
    boolean more(Floats to) throws IOException {
        if (outEnd) return false;
        try {
            if (!inEnd) {
                int i = codec.dequeueInputBuffer(5000);
                if (i >= 0) {
                    ByteBuffer b = codec.getInputBuffer(i);
                    int n = b == null ? -1 : ex.readSampleData(b, 0);
                    if (n < 0) {
                        codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inEnd = true;
                    } else {
                        codec.queueInputBuffer(i, 0, n, ex.getSampleTime(), 0);
                        ex.advance();
                    }
                    moved = System.nanoTime();
                }
            }
            int o = codec.dequeueOutputBuffer(info, 5000);
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat f = codec.getOutputFormat();
                if (rs == null) { rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT); }
            } else if (o >= 0) {
                ByteBuffer b = codec.getOutputBuffer(o);
                if (b != null && info.size > 0) {
                    b.position(info.offset).limit(info.offset + info.size);
                    ShortBuffer s = b.order(ByteOrder.nativeOrder()).asShortBuffer();
                    int n = s.remaining() / channels;
                    if (mono.length < n) mono = new float[n];
                    for (int i = 0; i < n; i++) {
                        int v = 0;
                        for (int c = 0; c < channels; c++) v += s.get();
                        mono[i] = v / (32768f * channels);
                    }
                    if (rs == null) rs = new Resampler(rate, from);
                    rs.feed(mono, n, Math.round(info.presentationTimeUs * (double) rate / 1e6));
                    rs.take(to, false);
                }
                codec.releaseOutputBuffer(o, false);
                moved = System.nanoTime();
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    if (rs != null) rs.take(to, true);
                    outEnd = true;
                    return false;
                }
            }
            if (System.nanoTime() - moved > 15_000_000_000L) throw new IOException("the phone's decoder stopped");
            return true;
        } catch (RuntimeException e) {   // MediaCodec.CodecException, IllegalStateException
            throw new IOException("the phone could not read this file", e);
        }
    }

    @Override
    public void close() {
        if (codec != null) { try { codec.release(); } catch (RuntimeException ignored) { } codec = null; }
        ex.release();
        try { file.close(); } catch (IOException ignored) { }
    }
}
