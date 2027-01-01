package io.github.kishore2494.dailypulse;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * What the app and the process ":speech" share, as plain files in files/speech (never in a backup, see full_backup_content.xml):
 *   set.json       { on, langs: [[code, pack]…], names } as speech.js sent it
 *   m/NAME.bin     a language file, unpacked; m/NAME.key says which version it is
 *   q/ID           a recording that waits; the file holds how often it was tried without getting further
 *   in/ID          the sound of a voice note, which the web app keeps where native code cannot read
 *   w/ID.json      the words so far: { sig, n, x, done?, err?, pieces: [{ n, l, w: [[text, from, to, join]…] }] }; w/ID.at: how far, 0 to 1
 * Two processes write here, never the same file: so SharedPreferences, which only see their own process, are not used.
 */
final class SpeechStore {
    private SpeechStore() {}

    private static final String TAG = "DaylogSpeech";
    private static final int JOB = 9701;

    static File dir(Context c, String sub) {
        File d = new File(new File(c.getFilesDir(), "speech"), sub);
        if (!d.isDirectory() && !d.mkdirs() && !d.isDirectory()) Log.w(TAG, "no folder " + sub);
        return d;
    }

    static boolean name(String s) { return s != null && s.matches("[A-Za-z0-9_-]{1,80}"); }

    static String read(File f) {
        try (InputStream in = new FileInputStream(f)) {
            return new String(all(in), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    static byte[] all(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[65536];
        for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
        return o.toByteArray();
    }

    /** Whole or not at all: a reader never sees half a file. */
    static boolean write(File f, String s) {
        File t = new File(f.getPath() + "~" + android.os.Process.myPid());
        try (FileOutputStream o = new FileOutputStream(t)) {
            o.write(s.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            t.delete();
            return false;
        }
        return t.renameTo(f);
    }

    static JSONObject json(File f) {
        String s = read(f);
        try { return s == null ? null : new JSONObject(s); } catch (JSONException e) { return null; }
    }

    static JSONObject set(Context c) { return json(new File(dir(c, "."), "set.json")); }

    static File model(Context c, String name) { return new File(dir(c, "m"), name + ".bin"); }

    static String key(Context c, String name) { return model(c, name).isFile() ? read(new File(dir(c, "m"), name + ".key")) : null; }

    /** Switched on, and every file the chosen languages need is here. */
    static boolean ready(Context c, JSONObject set) {
        JSONArray l = set == null || !set.optBoolean("on") ? null : set.optJSONArray("langs");
        if (l == null || l.length() == 0 || key(c, "vad") == null || (l.length() > 1 && key(c, "lid") == null)) return false;
        for (int i = 0; i < l.length(); i++) {
            JSONArray x = l.optJSONArray(i);
            if (x == null || !name(x.optString(1)) || key(c, x.optString(1)) == null) return false;
        }
        return true;
    }

    // ---- the queue ----

    static boolean queued(Context c, String id) { return new File(dir(c, "q"), id).isFile(); }

    static void queue(Context c, String id) { if (!queued(c, id)) write(new File(dir(c, "q"), id), "0"); }

    static int tries(Context c, String id) {
        try { return Integer.parseInt(String.valueOf(read(new File(dir(c, "q"), id)))); } catch (NumberFormatException e) { return 0; }
    }

    /** Only while it is still waited for: a recording deleted in the meantime does not come back into the queue. */
    static void tries(Context c, String id, int n) { if (queued(c, id)) write(new File(dir(c, "q"), id), String.valueOf(n)); }

    static void unqueue(Context c, String id) { new File(dir(c, "q"), id).delete(); }

    /** The next one, newest first, as in the app; null = nothing waits. */
    static String next(Context c) {
        File[] a = dir(c, "q").listFiles((d, n) -> name(n));
        if (a == null || a.length == 0) return null;
        long[] t = new long[a.length];
        int best = 0;
        for (int i = 0; i < a.length; i++) { t[i] = added(c, a[i].getName()); if (t[i] > t[best]) best = i; }
        return a[best].getName();
    }

    private static long added(Context c, String id) { File f = sound(c, id); return f == null ? 0 : f.lastModified(); }

    /** The sound of a recording or a voice note; null = not here (any more). */
    static File sound(Context c, String id) {
        File v = new File(dir(c, "in"), id);
        if (v.isFile()) return v;
        File d = new File(c.getFilesDir(), RecorderService.DIR), m = new File(d, id + RecorderService.EXT_DONE);
        if (m.isFile()) return m;
        File a = new File(d, id + RecorderService.EXT_LIVE);
        return a.isFile() ? a : null;
    }

    static File words(Context c, String id) { return new File(dir(c, "w"), id + ".json"); }

    static File at(Context c, String id) { return new File(dir(c, "w"), id + ".at"); }

    /** The app has the text, or the recording was deleted. */
    static void drop(Context c, String id) {
        unqueue(c, id);
        words(c, id).delete();
        at(c, id).delete();
        new File(dir(c, "in"), id).delete();
    }

    static void wipe(Context c) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js != null) js.cancel(JOB);
        new File(dir(c, "."), "set.json").delete();
        for (String s : Arrays.asList("q", "in", "w", "m")) {
            File[] a = dir(c, s).listFiles();
            if (a != null) for (File f : a) f.delete();
        }
    }

    // ---- getting it done ----

    /** A recording has ended (RecorderService), also with the app closed: write it down when that is switched on. */
    static void recorded(Context c, String id) {
        try {
            if (!ready(c, set(c))) return;
            queue(c, id);
            go(c);
        } catch (RuntimeException e) {
            Log.w(TAG, "not queued", e);   // the recording itself matters more
        }
    }

    /** Now if Android allows it (Daylog is on screen, or a recording has just ended), and in any case as a job, which comes back after a restart. */
    static void go(Context c) {
        try { c.startService(new Intent(c, SpeechService.class)); } catch (RuntimeException ignored) { /* in the background: the job does it */ }
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        for (JobInfo j : js.getAllPendingJobs()) if (j.getId() == JOB) return;   // asking again would stop one that is running
        JobInfo.Builder b = new JobInfo.Builder(JOB, new ComponentName(c, SpeechJob.class)).setPersisted(true).setBackoffCriteria(5 * 60_000L, JobInfo.BACKOFF_POLICY_LINEAR);
        if (Build.VERSION.SDK_INT >= 26) b.setRequiresBatteryNotLow(true); else b.setMinimumLatency(1000);
        js.schedule(b.build());
    }
}
