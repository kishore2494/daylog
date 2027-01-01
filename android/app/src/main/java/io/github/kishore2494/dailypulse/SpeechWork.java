package io.github.kishore2494.dailypulse;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Process;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Works through the waiting recordings, one at a time, on one thread of the process ":speech" (build 136): a crash or a lack of memory
 * here cannot take Daylog with it. After every piece (about 45 seconds of work) the words are on disk, so being stopped costs little.
 * It writes only files; speech.js puts the words into the journal the next time Daylog is open.
 * Like the web app it waits while somebody records, and below 20% battery without a charger.
 */
final class SpeechWork {
    private SpeechWork() {}

    private static final String TAG = "DaylogSpeech";
    private static final int STEP = 5 * SpeechSound.RATE;   // sound handed over at a time: how quickly it can stop
    private static final int TRIES = 5;   // a phone that closes apps quickly also ends the work, without any fault of the recording
    private static final Map<String, Runnable> who = new LinkedHashMap<>();
    private static boolean running;
    private static volatile boolean stop;

    /** The caller hears `done` when nothing is left to do, or it has to wait. */
    static synchronized void start(Context c, String name, Runnable done) {
        who.put(name, done);
        stop = false;
        if (running) return;
        running = true;
        final Context app = c.getApplicationContext();
        new Thread(() -> loop(app), "DaylogSpeech").start();
    }

    /** Android wants the job to end. */
    static synchronized void stop(String name) { who.remove(name); if (who.isEmpty()) stop = true; }

    /** This caller is gone, the work may go on as long as the process lives. */
    static synchronized void leave(String name) { who.remove(name); }

    private static void loop(Context c) {
        Process.setThreadPriority(5);   // behind everything on screen, but not on the tiny share of a background thread
        Models m = new Models(c);
        for (;;) {
            boolean waits = true;
            try { waits = drain(c, m); } catch (Throwable t) { Log.w(TAG, "stopped", t); }
            Runnable[] all;
            synchronized (SpeechWork.class) {
                if (!stop && !waits && SpeechStore.next(c) != null) continue;   // something was added in this very moment
                running = false;
                all = who.values().toArray(new Runnable[0]);
                who.clear();
            }
            m.close();
            for (Runnable r : all) r.run();
            return;
        }
    }

    /** true = it has to wait (battery, a recording in progress, stopped, a file that failed once), false = everything is done. */
    private static boolean drain(Context c, Models m) {
        for (String id; (id = SpeechStore.next(c)) != null; ) {
            JSONObject set = SpeechStore.set(c);
            if (stop || !SpeechStore.ready(c, set) || holds(c)) return true;
            int tries = SpeechStore.tries(c, id) + 1;
            if (tries > TRIES) { failed(c, id, "stopped " + TRIES + " times at the same place"); continue; }
            SpeechStore.tries(c, id, tries);   // written before the work, so that a crash counts too
            try {
                if (one(c, id, set, m)) { SpeechStore.unqueue(c, id); SpeechStore.at(c, id).delete(); }
                else {
                    SpeechStore.tries(c, id, 0);
                    if (stop || holds(c)) return true;   // else it was deleted, or the languages were changed: look again
                }
            } catch (Throwable t) {
                Log.w(TAG, "could not write down " + id, t);
                m.close();
                if (tries < 2) return true;
                failed(c, id, String.valueOf(t.getMessage()));
            }
        }
        return false;
    }

    private static void failed(Context c, String id, String why) {
        try { SpeechStore.write(SpeechStore.words(c, id), new JSONObject().put("err", why).toString()); } catch (JSONException ignored) { }
        SpeechStore.unqueue(c, id);
        SpeechStore.at(c, id).delete();
    }

    static boolean holds(Context c) {
        Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b != null) {
            int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), of = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) == 0 && level >= 0 && level * 5 < of) return true;
        }
        long rec = RecorderService.marker(c).lastModified();   // 0 without one; touched every minute, so an old one was left behind by a process that was killed
        if (rec > 0 && Math.abs(System.currentTimeMillis() - rec) < 5 * 60_000L) return true;
        // the recorder lives in the other process: its file grows while it records, and it belongs to nobody a minute later
        File[] a = new File(c.getFilesDir(), RecorderService.DIR).listFiles();
        if (a != null) for (File f : a) if (f.getName().endsWith(RecorderService.EXT_LIVE) && Math.abs(System.currentTimeMillis() - f.lastModified()) < 15_000) return true;
        return false;
    }

    /** The languages are still the ones this was started with; if not, `sig` makes it begin again with the new ones. */
    private static boolean same(Context c, JSONArray langs) {
        JSONObject s = SpeechStore.set(c);
        return s != null && langs.toString().equals(String.valueOf(s.optJSONArray("langs")));
    }

    /** One recording; true = done, false = it has to stop here and goes on later. */
    private static boolean one(Context c, String id, JSONObject set, Models m) throws IOException, JSONException {
        File f = SpeechStore.sound(c, id), out = SpeechStore.words(c, id);
        if (f == null) throw new IOException("the recording is not there");
        JSONArray langs = set.getJSONArray("langs");
        String sig = langs + "|" + f.length();
        JSONObject r = SpeechStore.json(out);
        if (r != null && r.optBoolean("done") && sig.equals(r.optString("sig"))) return true;
        if (r == null || !sig.equals(r.optString("sig")) || r.has("err")) r = new JSONObject().put("sig", sig).put("n", 0L).put("pieces", new JSONArray());
        long from = r.getLong("n");
        double x = r.optDouble("x", 0);
        SpeechSound.Floats pcm = new SpeechSound.Floats();
        try (SpeechSound s = new SpeechSound(f, from)) {
            double total = Math.max(1, s.seconds);
            boolean more = true;
            while (more || pcm.n > 0) {
                int len = (int) Math.round(Math.min(300, Math.max(20, (x > 0 ? x : 1) * 45)));
                while (more && pcm.n <= len * 12 * SpeechSound.RATE / 10) {
                    more = s.more(pcm);
                    if (stop) return false;
                }
                int n = pcm.n <= len * 12 * SpeechSound.RATE / 10 ? pcm.n : SpeechSound.quiet(pcm.a, pcm.at, len * SpeechSound.RATE, Math.min(20, len / 3));
                if (n == 0) break;
                if (holds(c)) return false;
                long t0 = System.nanoTime();
                JSONObject p = m.hear(c, id, set, pcm, n, from / (double) SpeechSound.RATE, total);
                if (p == null) return false;
                double sec = n / (double) SpeechSound.RATE, now = sec / Math.max(.05, (System.nanoTime() - t0) / 1e9);
                if (sec > 4) x = Math.round((x > 0 ? x * .6 + now * .4 : now) * 10) / 10.0;
                r.getJSONArray("pieces").put(p);
                from += n;
                pcm.drop(n);
                r.put("n", from).put("x", Math.max(.1, x));
                if (!SpeechStore.queued(c, id) || !same(c, langs)) return false;
                if (!SpeechStore.write(out, r.toString())) throw new IOException("no room for the words");
                SpeechStore.tries(c, id, 0);
            }
        }
        r.put("done", true);
        if (!SpeechStore.write(out, r.toString())) throw new IOException("no room for the words");
        return true;
    }

    /** The recognizer, loaded when the first piece needs it and given back when the work ends. */
    private static final class Models {
        private final Map<String, Long> packs = new HashMap<>();
        private long lid;
        private int threads;

        Models(Context c) { }

        private static byte[] b(String s) { return s.getBytes(StandardCharsets.UTF_8); }

        private long pack(Context c, String name) throws IOException {
            Long h = packs.get(name);
            if (h != null) return h;
            if (!SpeechEngine.ok()) throw new IOException("no recognizer for this phone");
            if (threads == 0) threads = Math.max(1, Math.min(4, SpeechEngine.bigCores()));
            h = SpeechEngine.load(b(SpeechStore.model(c, name).getPath()), b(SpeechStore.model(c, "vad").getPath()),
                    SpeechStore.key(c, "para") == null ? null : b(SpeechStore.model(c, "para").getPath()), threads);
            packs.put(name, h);
            return h;
        }

        /** Two languages chosen: which of them is this? Asked of the half minute with the most sound in it. */
        private JSONArray which(Context c, JSONArray langs, SpeechSound.Floats x, int n) throws IOException, JSONException {
            if (langs.length() < 2 || !SpeechEngine.ok()) return langs.getJSONArray(0);
            if (lid == 0) {
                try (FileInputStream a = new FileInputStream(SpeechStore.model(c, "lid")); FileInputStream v = new FileInputStream(SpeechStore.model(c, "vad"))) {
                    lid = SpeechEngine.lidLoad(SpeechStore.all(a), SpeechStore.all(v));
                }
            }
            int half = 30 * SpeechSound.RATE, at = 0;
            double best = -1;
            for (int i = 0; i < n; i += half) {
                double s = 0;
                for (int j = i; j < Math.min(i + half, n); j += 16) s += Math.abs(x.a[x.at + j]);
                if (s > best) { best = s; at = i; }
            }
            StringBuilder codes = new StringBuilder();
            for (int i = 0; i < langs.length(); i++) codes.append(i > 0 ? "," : "").append(langs.getJSONArray(i).getString(0));
            byte[] got = SpeechEngine.lidPick(lid, x.a, x.at + at, Math.min(half, n - at), b(codes.toString()));
            if (got != null) {
                String g = new String(got, StandardCharsets.UTF_8);
                for (int i = 0; i < langs.length(); i++) if (langs.getJSONArray(i).getString(0).equalsIgnoreCase(g)) return langs.getJSONArray(i);
            }
            return langs.getJSONArray(0);
        }

        /** → { n, l, w }; null = it has to stop. */
        JSONObject hear(Context c, String id, JSONObject set, SpeechSound.Floats x, int n, double at, double total) throws IOException, JSONException {
            JSONArray l = which(c, set.getJSONArray("langs"), x, n), words = new JSONArray();
            long f = SpeechEngine.open(pack(c, l.getString(1)), b(l.getString(0)), b(set.optString("names")));
            try {
                for (int i = 0; i < n; i += STEP) {
                    if (stop || !SpeechStore.queued(c, id)) return null;
                    int k = Math.min(STEP, n - i);
                    SpeechEngine.push(f, x.a, x.at + i, k);
                    take(f, words);
                    SpeechStore.write(SpeechStore.at(c, id), String.valueOf(Math.min(.99, (at + (i + k) / (double) SpeechSound.RATE) / total)));
                }
                SpeechEngine.finish(f);
                take(f, words);
            } finally {
                SpeechEngine.close(f);
            }
            return new JSONObject().put("n", n).put("l", l.getString(0)).put("w", words);
        }

        private static void take(long f, JSONArray to) throws JSONException {
            for (byte[] b; (b = SpeechEngine.next(f)) != null; ) {
                JSONArray a = new JSONArray(new String(b, StandardCharsets.UTF_8));
                for (int i = 0; i < a.length(); i++) {
                    JSONObject w = a.getJSONObject(i);
                    to.put(new JSONArray().put(w.getString("text")).put(w.getDouble("start")).put(w.getDouble("end")).put(w.optBoolean("join") ? 1 : 0));
                }
            }
        }

        void close() {
            for (long h : packs.values()) SpeechEngine.unload(h);
            packs.clear();
            if (lid != 0) SpeechEngine.lidUnload(lid);
            lid = 0;
        }
    }
}
