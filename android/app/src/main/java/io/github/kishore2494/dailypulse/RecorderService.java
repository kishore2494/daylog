package io.github.kishore2494.dailypulse;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.annotation.SuppressLint;
import android.app.Service;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.system.Os;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.FileProvider;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The long-form voice recorder (build 123): the foreground service that keeps the microphone
 * recording with the screen off or Daylog closed, and the engine behind LongRecorderPlugin.
 *
 * WHY. 2026-11-21: "I need to journal a lot but can't type it." The web voice note
 * (MediaRecorder in the WebView) stops the moment the app leaves the screen and is capped at ten
 * minutes. A recording that runs for an hour, survives the screen turning off and can be paused
 * from the notification has to be native, in a foreground service of type "microphone".
 *
 * CONTAINER: ADTS AAC while recording, remuxed to .m4a on a clean stop.
 *   - While recording the file is <id>.aac (MediaRecorder OutputFormat.AAC_ADTS). Every ADTS frame
 *     carries its own header, so the file is playable up to the last frame written even if the
 *     process dies mid-recording: an OEM battery killer, "Stop" in Android's active-apps list, a
 *     crash, the phone powering off. An MPEG-4 (.m4a) file written by MediaRecorder is only
 *     playable once stop() has written its index (moov atom); a killed process leaves an
 *     unplayable file and loses the whole recording. For hour-long journals that risk is not
 *     acceptable.
 *   - On stop the AAC frames are copied, not re-encoded, into <id>.m4a (MediaExtractor ->
 *     MediaMuxer). .m4a has an exact duration and fast seeking (ADTS has no index: players estimate
 *     its length and seek by guessing), and it is the format every transcription service and chat
 *     app accepts. Copying is a few seconds per hour of audio, on the worker thread.
 *   - A recording cut short by a dead process is found on the next status()/list() call and
 *     finished the same way. If the copy ever fails, the .aac file is kept: it plays as is.
 *   Mono, AAC-LC, 44.1 kHz, 64 kbps: about 29 MB per hour, plenty for speech.
 *
 * THREADING. Every recorder operation runs on one worker thread ("DaylogRecorder"), so the
 * MediaRecorder and the state below are never touched by two threads at once. Plugin calls and
 * notification buttons queue work there and are answered from it; nothing blocks the main thread
 * or Capacitor's plugin thread (the copy at stop can take a few seconds on a long recording).
 *
 * STARTING (Android 14+ rules). RECORD_AUDIO is a while-in-use permission: a microphone
 * foreground service can only be started while Daylog is on screen. The web layer calls start()
 * from a tap in the app (the launcher shortcut and the widget's mic button open the app first),
 * so that always holds. The service is started with startService() and promotes itself with
 * startForeground(): if Daylog went to the background in between, startForeground() throws, the
 * start is rejected cleanly, and there is no "did not call startForeground in time" crash, which
 * startForegroundService() would risk. Pause/Resume/Stop from the notification are not new
 * starts: they act on the running service and work from the background or the lock screen.
 *
 * Swiping Daylog away from Recents does not stop a recording (the service outlives the activity;
 * onTaskRemoved only saves the state). Some OEM builds kill the whole process on a swipe anyway;
 * the ADTS file keeps everything up to that moment and the next launch finishes it.
 *
 * No wake lock of our own: the audio system holds one for an active recording and attributes it
 * to us, and Play's "excessive wake lock" vital counts app-held wake locks.
 */
public class RecorderService extends Service {

    private static final String TAG = "DaylogRecorder";

    static final String ACT_START = "io.github.kishore2494.dailypulse.REC_START";
    static final String ACT_PAUSE = "io.github.kishore2494.dailypulse.REC_PAUSE";
    static final String ACT_RESUME = "io.github.kishore2494.dailypulse.REC_RESUME";
    static final String ACT_STOP = "io.github.kishore2494.dailypulse.REC_STOP";
    // Android 14+ lets people swipe away a foreground service's notification. While the mic is on,
    // the controls (and the notice that it is on) must stay reachable, so a dismissed one comes back.
    static final String ACT_SHOW = "io.github.kishore2494.dailypulse.REC_SHOW";

    private static final String CH_ID = "dp_recorder";
    private static final int NOTIF_ID = 912;   // the activity timer uses 911

    static final String DIR = "recordings";
    static final String EXT_LIVE = ".aac";
    static final String EXT_DONE = ".m4a";
    private static final String EXT_PART = ".part";
    private static final String SHARE_DIR = "recshare";   // named copies for the share sheet (cache)

    private static final String PREFS = "dp_recorder";
    private static final String KEY_LIVE = "live";        // the recording in progress, for crash recovery

    static final int SAMPLE_RATE = 44100;
    static final int BIT_RATE = 64000;
    private static final long MIN_FREE_BYTES = 50L * 1024 * 1024;   // ~1.7 h of audio
    private static final long START_TIMEOUT_MS = 8000;
    // Native limits (the web's 3-hour cap does not run while Daylog is in the background).
    static final long CAP_MS = 3L * 60 * 60 * 1000;                     // recorded time, pauses excluded
    private static final long STOP_FREE_BYTES = 30L * 1024 * 1024;      // end the recording below this
    private static final long REMUX_MARGIN_BYTES = 8L * 1024 * 1024;    // room the .m4a copy needs beyond the source
    private static final long WATCH_MS = 60_000;                         // how often a recording is checked
    private static final long STALL_MS = 30_000;                         // recorded time with no new bytes = writer died
    private static final int ENDED_NOTIF_ID = 913;

    /** A plugin call waiting for an answer. Called on the worker thread. */
    interface Result {
        void ok(JSObject r);
        void err(String code, String msg);
    }

    /** Receives every state change (LongRecorderPlugin turns it into the recorderState event). */
    interface Listener {
        void onState(JSObject s);
    }

    static volatile Listener listener;

    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "DaylogRecorder"));
    private static final Handler main = new Handler(Looper.getMainLooper());

    private static volatile RecorderService svc;   // the running service, if any (main thread writes)

    // ---- Engine state: read and written ONLY on the worker thread. ----
    private static MediaRecorder rec;     // non-null while recording or paused
    private static String curId, curTitle;
    private static File curFile;
    private static boolean paused;
    private static long startedAt;        // wall clock, ms
    private static long accumMs;          // recorded time before the current segment
    private static long segStart;         // SystemClock.elapsedRealtime() when the current segment began
    private static Pending pending;       // a start waiting for the service to come up
    private static JSObject recovered;    // a cut-short recording finished by recovery; status() reports it once
    private static boolean swept;         // leftover files tidied once per process
    private static long watchLen, watchElapsed;   // file size and recorded time at the last watch()

    private static final class Pending {
        final String id, title;
        final Result cb;
        Pending(String id, String title, Result cb) { this.id = id; this.title = title; this.cb = cb; }
    }

    // =============================================================================================
    // Engine API (called by LongRecorderPlugin). Each queues its work on the worker thread.
    // =============================================================================================

    @SuppressLint("UsableSpace")   // a rough floor is enough: 50 MB is ~1.7 h of audio
    static void start(Context ctx, String id, String title, Result cb) {
        final Context app = ctx.getApplicationContext();
        worker.execute(() -> {
            recoverIfNeeded(app);
            if (rec != null || pending != null) { cb.err("busy", "A recording is already in progress"); return; }
            File dir = dir(app);
            if (dir == null) { cb.err("start_failed", "Could not create the recordings folder"); return; }
            if (fileFor(app, id) != null) { cb.err("exists", "A recording with this id already exists"); return; }
            if (dir.getUsableSpace() < MIN_FREE_BYTES) { cb.err("storage", "Not enough free space on the phone to record"); return; }
            final Pending p = new Pending(id, title, cb);
            pending = p;
            main.post(() -> {
                try {
                    app.startService(new Intent(app, RecorderService.class).setAction(ACT_START));
                } catch (Exception e) {
                    // IllegalStateException: Daylog is in the background, so Android refuses the start.
                    worker.execute(() -> failPending(app, p, "start_failed", "Open Daylog to start recording"));
                }
            });
            main.postDelayed(() -> worker.execute(() -> {
                if (pending == p) failPending(app, p, "start_failed", "The recorder did not start");
            }), START_TIMEOUT_MS);
        });
    }

    static void pause(Context ctx, Result cb) {
        final Context app = ctx.getApplicationContext();
        worker.execute(() -> pauseNow(app, cb));
    }

    static void resume(Context ctx, Result cb) {
        final Context app = ctx.getApplicationContext();
        worker.execute(() -> resumeNow(app, cb));
    }

    static void stop(Context ctx, String reason, Result cb) {
        final Context app = ctx.getApplicationContext();
        worker.execute(() -> {
            if (rec == null) {
                if (pending != null) {
                    failPending(app, pending, "cancelled", "Stopped before the recording started");
                    if (cb != null) cb.err("not_recording", "Nothing is being recorded");
                    return;
                }
                if (cb != null) cb.err("not_recording", "Nothing is being recorded");
                return;
            }
            finish(app, reason, cb);
        });
    }

    static void status(Context ctx, Result cb) {
        final Context app = ctx.getApplicationContext();
        worker.execute(() -> {
            recoverIfNeeded(app);
            JSObject o = stateObj();
            if (rec == null && recovered != null) {
                o.put("recovered", recovered);
                recovered = null;
            }
            cb.ok(o);
        });
    }

    static void list(Context ctx, Result cb) {
        final Context app = ctx.getApplicationContext();
        worker.execute(() -> {
            recoverIfNeeded(app);
            JSArray items = new JSArray();
            File dir = dir(app);
            File[] files = dir == null ? null : dir.listFiles();
            List<File> keep = new ArrayList<>();
            if (files != null) {
                for (File f : files) {
                    String n = f.getName();
                    if (f.isFile() && (n.endsWith(EXT_DONE) || n.endsWith(EXT_LIVE))) keep.add(f);
                }
            }
            Collections.sort(keep, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));   // newest first
            for (File f : keep) {
                JSObject it = item(f, -1);
                it.put("recording", rec != null && f.equals(curFile));
                items.put(it);
            }
            JSObject r = new JSObject();
            r.put("items", items);
            cb.ok(r);
        });
    }

    static void remove(Context ctx, String id, Result cb) {
        final Context app = ctx.getApplicationContext();
        worker.execute(() -> {
            if (rec != null && id.equals(curId)) { cb.err("busy", "Stop the recording before deleting it"); return; }
            if (pending != null && id.equals(pending.id)) { cb.err("busy", "That recording is starting"); return; }
            File dir = dir(app);
            boolean removed = false;
            if (dir != null) {
                for (String ext : new String[]{EXT_DONE, EXT_LIVE, EXT_DONE + EXT_PART}) {
                    File f = new File(dir, id + ext);
                    if (f.exists() && f.delete()) removed = true;
                }
            }
            clearShareCopies(app);
            JSObject r = new JSObject();
            r.put("removed", removed);
            cb.ok(r);
        });
    }

    /**
     * Opens the Android share sheet for one finished recording. With a title the file is offered
     * under that name ("Morning walk.m4a"), through a hard link (or, where that is refused, a copy)
     * in the cache; without one, under its id. `activity` starts the chooser so it opens over
     * Daylog's own task.
     */
    static void share(Context activity, String id, String title, Result cb) {
        final Context app = activity.getApplicationContext();
        worker.execute(() -> {
            recoverIfNeeded(app);
            if (rec != null && id.equals(curId)) { cb.err("busy", "Stop the recording before sharing it"); return; }
            File src = fileFor(app, id);
            if (src == null) { cb.err("not_found", "No recording with this id"); return; }
            String mime = mimeFor(src);
            String ext = src.getName().endsWith(EXT_DONE) ? EXT_DONE : EXT_LIVE;
            File out = src;
            String name = shareName(title);
            if (name != null) {
                try {
                    File dir = new File(app.getCacheDir(), SHARE_DIR);
                    clearShareCopies(app);
                    if (dir.isDirectory() || dir.mkdirs()) {
                        File named = new File(dir, name + ext);
                        try {
                            Os.link(src.getAbsolutePath(), named.getAbsolutePath());
                        } catch (Exception linkRefused) {
                            copy(src, named);
                        }
                        out = named;
                    }
                } catch (Exception e) {
                    out = src;   // share it under its id rather than not at all
                }
            }
            try {
                Uri uri = FileProvider.getUriForFile(app, app.getPackageName() + ".fileprovider", out);
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType(mime);
                send.putExtra(Intent.EXTRA_STREAM, uri);
                if (name != null) {
                    send.putExtra(Intent.EXTRA_TITLE, name);
                    send.putExtra(Intent.EXTRA_SUBJECT, name);
                }
                send.setClipData(ClipData.newRawUri(out.getName(), uri));
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Intent chooser = Intent.createChooser(send, "Share recording");
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                activity.startActivity(chooser);
                JSObject r = new JSObject();
                r.put("ok", true);
                cb.ok(r);
            } catch (Exception e) {
                cb.err("share_failed", "Could not open the share sheet: " + e.getMessage());
            }
        });
    }

    // =============================================================================================
    // Worker-thread internals.
    // =============================================================================================

    private static void failPending(Context app, Pending p, String code, String msg) {
        if (pending != p) return;
        pending = null;
        try { p.cb.err(code, msg); } catch (Exception ignored) {}
        if (rec == null) stopSvc(app);
    }

    /** Runs once the service is in the foreground: the microphone is opened here. */
    private static void beginRecording(Context app) {
        Pending p = pending;
        if (p == null) {          // timed out or cancelled while the service was coming up
            if (rec == null) stopSvc(app);
            return;
        }
        pending = null;
        File dir = dir(app);
        File f = dir == null ? null : new File(dir, p.id + EXT_LIVE);
        MediaRecorder r = null;
        try {
            if (f == null) throw new IOException("no recordings folder");
            r = newRecorder(app);
            r.setAudioSource(MediaRecorder.AudioSource.MIC);
            r.setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS);   // see the class comment
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            r.setAudioChannels(1);
            r.setAudioSamplingRate(SAMPLE_RATE);
            r.setAudioEncodingBitRate(BIT_RATE);
            r.setOutputFile(f.getAbsolutePath());
            final MediaRecorder mine = r;
            // The mic failed under us (another app took it over, the media server died): keep
            // what was recorded and end the recording, as a Stop would.
            r.setOnErrorListener((mr, what, extra) -> worker.execute(() -> {
                if (rec == mine) finish(app, "error", null);
            }));
            // We set no size or duration limit, but a platform that imposes one reports it here:
            // end cleanly instead of a counter that keeps running over a stopped writer.
            r.setOnInfoListener((mr, what, extra) -> {
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED
                        || what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                    String why = what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED ? "cap" : "storage";
                    worker.execute(() -> { if (rec == mine) finish(app, why, null); });
                }
            });
            r.prepare();
            r.start();
        } catch (Exception e) {
            Log.w(TAG, "start failed", e);
            if (r != null) { try { r.release(); } catch (Exception ignored) {} }
            if (f != null && f.exists() && !f.delete()) Log.w(TAG, "could not delete " + f);
            p.cb.err("start_failed", "The microphone could not be started (is another app using it?)");
            stopSvc(app);
            return;
        }
        rec = r;
        curId = p.id;
        curTitle = p.title;
        curFile = f;
        paused = false;
        startedAt = System.currentTimeMillis();
        accumMs = 0;
        segStart = SystemClock.elapsedRealtime();
        watchLen = 0;
        watchElapsed = 0;
        scheduleWatch(app, r, WATCH_MS);
        try {   // a "Recording stopped" notice from an earlier recording is out of date now
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(ENDED_NOTIF_ID);
        } catch (Exception ignored) {}
        saveLive(app);
        postNotif(app, false);
        JSObject res = new JSObject();
        res.put("id", curId);
        res.put("uri", uri(f));
        p.cb.ok(res);
        emit(stateObj());
    }

    private static void scheduleWatch(Context app, MediaRecorder mine, long delayMs) {
        main.postDelayed(() -> worker.execute(() -> watch(app, mine)), delayMs);
    }

    /**
     * Runs about once a minute while a recording exists (worker thread) and ends it, as a Stop
     * would, when:
     *   - "cap": 3 hours have been recorded (pauses excluded). The web has the same cap, but its
     *     timer does not run while Daylog is in the background.
     *   - "storage": less than 30 MB is free, so the phone never fills up.
     *   - "error": 30 s of recording added no bytes to the file. The ADTS writer stops silently on a
     *     write error (disk full, storage removed) without telling MediaRecorder's listeners, so
     *     the counter would otherwise keep running over a recording that has ended.
     */
    @SuppressLint("UsableSpace")
    private static void watch(Context app, MediaRecorder mine) {
        if (rec == null || rec != mine) return;   // that recording has ended
        if (!marker(app).setLastModified(System.currentTimeMillis())) Log.w(TAG, "marker");   // still here, also through a long pause
        long el = elapsedNow();
        if (el >= CAP_MS) { finish(app, "cap", null); return; }
        File d = curFile == null ? null : curFile.getParentFile();
        if (d != null && d.getUsableSpace() < STOP_FREE_BYTES) { finish(app, "storage", null); return; }
        long len = curFile == null ? 0 : curFile.length();
        if (!paused && el - watchElapsed >= STALL_MS && len <= watchLen) { finish(app, "error", null); return; }
        watchLen = len;
        watchElapsed = el;
        // While recording, wake up right at the cap rather than up to a minute after it.
        scheduleWatch(app, mine, paused ? WATCH_MS : Math.max(1000, Math.min(WATCH_MS, CAP_MS - el)));
    }

    private static void pauseNow(Context app, Result cb) {
        if (rec == null) { if (cb != null) cb.err("not_recording", "Nothing is being recorded"); return; }
        if (!paused) {
            try {
                rec.pause();
            } catch (Exception e) {
                if (cb != null) cb.err("failed", "Could not pause: " + e.getMessage());
                return;
            }
            accumMs += SystemClock.elapsedRealtime() - segStart;
            paused = true;
            saveLive(app);
            postNotif(app, false);
            emit(stateObj());
        }
        if (cb != null) cb.ok(stateObj());
    }

    private static void resumeNow(Context app, Result cb) {
        if (rec == null) { if (cb != null) cb.err("not_recording", "Nothing is being recorded"); return; }
        if (paused) {
            try {
                rec.resume();
            } catch (Exception e) {
                if (cb != null) cb.err("failed", "Could not resume: " + e.getMessage());
                return;
            }
            segStart = SystemClock.elapsedRealtime();
            paused = false;
            saveLive(app);
            postNotif(app, false);
            emit(stateObj());
        }
        if (cb != null) cb.ok(stateObj());
    }

    /** Ends the recording: closes the mic, makes the .m4a, stops the service, reports. */
    private static void finish(Context app, String reason, Result cb) {
        final String id = curId;
        final File f = curFile;
        final long elapsed = elapsedNow();
        MediaRecorder r = rec;
        rec = null;
        curId = null;
        curTitle = null;
        curFile = null;
        paused = false;
        postNotif(app, true);   // "Saving…" while the file is finished
        try { r.stop(); } catch (Exception e) { Log.w(TAG, "stop: " + e); }   // throws if nothing was captured
        try { r.release(); } catch (Exception ignored) {}
        JSObject out = finalizeFile(app, id, f, elapsed);
        clearLive(app);
        if (out != null) SpeechStore.recorded(app, id);   // build 136: into words, also with Daylog closed; before the service ends, so that it may start another
        stopSvc(app);
        if (!"user".equals(reason) && !"notification".equals(reason)) postEnded(app, reason, out != null);
        JSObject ev = new JSObject();
        ev.put("state", "idle");
        ev.put("id", id);
        ev.put("elapsedMs", elapsed);
        ev.put("reason", reason);
        if (out != null) {
            ev.put("uri", out.getString("uri"));
            ev.put("durationMs", out.optLong("durationMs"));
            ev.put("bytes", out.optLong("bytes"));
            ev.put("mime", out.getString("mime"));
        } else {
            ev.put("empty", true);
        }
        emit(ev);
        if (cb != null) {
            if (out != null) cb.ok(out);
            else cb.err("empty", "Nothing was recorded");
        }
    }

    /**
     * Turns <id>.aac into <id>.m4a (see the class comment). Returns the finished item
     * {id, uri, durationMs, bytes, mime}, or null when there is no audio at all (the empty file is
     * deleted). knownMs is the recorded time if we know it (0 after a crash).
     */
    @SuppressLint("UsableSpace")   // a rough check is enough: the copy is about the source's size
    private static JSObject finalizeFile(Context app, String id, File src, long knownMs) {
        if (src == null || !src.exists()) return null;
        if (src.length() == 0) {
            if (!src.delete()) Log.w(TAG, "could not delete empty " + src);
            return null;
        }
        File dir = src.getParentFile();
        File part = new File(dir, id + EXT_DONE + EXT_PART);
        File done = new File(dir, id + EXT_DONE);
        // The .m4a is about as big as the .aac. Without room for it the copy would fail half way
        // (or fill the phone): keep the .aac, which plays as it is.
        if (dir == null || dir.getUsableSpace() < src.length() + REMUX_MARGIN_BYTES) {
            Log.w(TAG, "not enough space to make the .m4a; keeping the .aac");
            return item(src, knownMs);
        }
        try {
            long[] r = remux(src, part);   // {durationMs, payloadBytes}
            // Only replace the source once the finished file demonstrably holds every audio byte.
            if (part.length() >= r[1] && part.renameTo(done)) {
                if (!src.delete()) Log.w(TAG, "could not delete " + src);
                return item(done, r[0] > 0 ? r[0] : knownMs);
            }
            Log.w(TAG, "the .m4a is short (" + part.length() + " < " + r[1] + "); keeping the .aac");
        } catch (Throwable t) {
            Log.w(TAG, "remux failed, keeping the .aac", t);
        }
        if (part.exists() && !part.delete()) Log.w(TAG, "could not delete " + part);
        return item(src, knownMs);   // the ADTS file plays as it is
    }

    /**
     * Copies the AAC frames of an ADTS file into an MPEG-4 container without re-encoding. Returns
     * {durationMs, payloadBytes}: the audio bytes copied, which the finished file must at least hold.
     * Throws if the result would not hold (nearly) everything the source holds, so a damaged source
     * is never replaced by a shorter copy.
     */
    private static long[] remux(File src, File dst) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        MediaMuxer mx = null;
        boolean started = false;
        try {
            ex.setDataSource(src.getAbsolutePath());
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat tf = ex.getTrackFormat(i);
                String mime = tf.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { track = i; fmt = tf; break; }
            }
            if (track < 0) throw new IOException("no audio track");
            ex.selectTrack(track);
            int rate = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : SAMPLE_RATE;
            int cap = fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE) ? fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) : 0;
            ByteBuffer buf = ByteBuffer.allocateDirect(Math.max(cap, 64 * 1024));
            mx = new MediaMuxer(dst.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int out = mx.addTrack(fmt);
            mx.start();
            started = true;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long frames = 0, payload = 0, lastUs = 0;
            while (true) {
                buf.clear();
                int n = ex.readSampleData(buf, 0);
                if (n < 0) break;
                long t = ex.getSampleTime();
                if (t < lastUs) t = lastUs;   // the muxer needs non-decreasing times
                info.set(0, n, t, MediaCodec.BUFFER_FLAG_KEY_FRAME);   // every AAC frame is a sync sample
                mx.writeSampleData(out, buf, info);
                lastUs = t;
                frames++;
                payload += n;
                if (!ex.advance()) break;
            }
            if (frames == 0) throw new IOException("no audio frames");
            // Each ADTS frame is its payload plus a 7-byte header (9 with CRC). If much of the
            // source was not read, the source is damaged: keep it rather than a shorter copy.
            // (Silent stretches make frames of ~10 bytes, so the header size must be exact.)
            if (payload + frames * adtsHeaderBytes(src) < src.length() * 97 / 100) throw new IOException("copy is short: " + payload + "/" + src.length());
            mx.stop();
            started = false;
            return new long[]{(lastUs + 1024L * 1000000L / Math.max(rate, 1)) / 1000L, payload};
        } finally {
            if (mx != null) {
                if (started) { try { mx.stop(); } catch (Exception ignored) {} }
                try { mx.release(); } catch (Exception ignored) {}
            }
            ex.release();
        }
    }

    /** 7, or 9 when the first ADTS header says a CRC follows (protection_absent bit clear). */
    private static int adtsHeaderBytes(File src) {
        try (InputStream in = new FileInputStream(src)) {
            int b0 = in.read(), b1 = in.read();
            if (b0 == 0xFF && b1 >= 0 && (b1 & 0xF0) == 0xF0) return (b1 & 0x01) == 1 ? 7 : 9;
        } catch (IOException ignored) {}
        return 7;
    }

    /**
     * Finishes a recording the process died in the middle of. Its record is still in
     * SharedPreferences (saveLive) while no MediaRecorder exists in this process. Also tidies a
     * finishing step cut short: a leftover .part is deleted, and an .aac whose .m4a exists (the
     * rename happened, the delete did not) goes.
     */
    @SuppressLint("ApplySharedPref")   // commit: worker thread, and recovery must not run twice
    private static void recoverIfNeeded(Context app) {
        if (rec != null || pending != null) return;
        File dir = dir(app);
        if (dir == null) return;
        SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = sp.getString(KEY_LIVE, null);
        if (!swept || raw != null) {
            swept = true;
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    String n = f.getName();
                    if (n.endsWith(EXT_PART)) {
                        if (!f.delete()) Log.w(TAG, "could not delete " + f);
                    } else if (n.endsWith(EXT_LIVE)) {
                        String base = n.substring(0, n.length() - EXT_LIVE.length());
                        if (new File(dir, base + EXT_DONE).exists() && !f.delete()) Log.w(TAG, "could not delete " + f);
                    }
                }
            }
        }
        if (raw == null) return;
        clearLive(app);
        try {
            JSONObject o = new JSONObject(raw);
            String id = o.optString("id", "");
            if (!validId(id)) return;
            File f = new File(dir, id + EXT_LIVE);
            JSObject out = finalizeFile(app, id, f, 0);
            if (out != null) {
                out.put("startedAt", o.optLong("startedAt", 0));
                if (o.has("title")) out.put("title", o.optString("title"));
                recovered = out;
                JSObject ev = new JSObject();
                ev.put("state", "idle");
                ev.put("id", id);
                ev.put("elapsedMs", out.optLong("durationMs"));
                ev.put("reason", "recovered");
                ev.put("uri", out.getString("uri"));
                ev.put("durationMs", out.optLong("durationMs"));
                ev.put("bytes", out.optLong("bytes"));
                ev.put("mime", out.getString("mime"));
                emit(ev);
            }
        } catch (Exception e) {
            Log.w(TAG, "recovery failed", e);
        }
    }

    private static JSObject stateObj() {
        JSObject o = new JSObject();
        if (rec == null) {
            o.put("state", "idle");
            return o;
        }
        o.put("state", paused ? "paused" : "recording");
        o.put("id", curId);
        o.put("uri", uri(curFile));
        o.put("elapsedMs", elapsedNow());
        o.put("startedAt", startedAt);
        if (curTitle != null) o.put("title", curTitle);
        return o;
    }

    /** Recorded time only: paused stretches are not counted. */
    private static long elapsedNow() {
        if (rec == null) return 0;
        return accumMs + (paused ? 0 : SystemClock.elapsedRealtime() - segStart);
    }

    @SuppressLint("ApplySharedPref")   // commit on purpose (worker thread): read back after a kill
    private static void saveLive(Context app) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", curId);
            if (curTitle != null) o.put("title", curTitle);
            o.put("startedAt", startedAt);
            o.put("paused", paused);
            // commit, not apply: this is what recovery reads after the process is killed.
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_LIVE, o.toString()).commit();
            File m = marker(app);   // for the other process, which cannot see these preferences
            if (!m.createNewFile() && !m.setLastModified(System.currentTimeMillis())) Log.w(TAG, "marker");
        } catch (Exception e) {
            Log.w(TAG, "saveLive", e);
        }
    }

    @SuppressLint("ApplySharedPref")   // commit: worker thread, must land before the service stops
    private static void clearLive(Context app) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_LIVE).commit();
        if (marker(app).exists() && !marker(app).delete()) Log.w(TAG, "marker");
    }

    /** There while a recording is running or paused. A paused one writes no sound, so its file alone looked finished to SpeechWork. */
    static File marker(Context c) { return new File(new File(c.getFilesDir(), DIR), "recording"); }

    private static void emit(JSObject o) {
        Listener l = listener;
        if (l != null) {
            try { l.onState(o); } catch (Exception ignored) {}
        }
    }

    // =============================================================================================
    // Files.
    // =============================================================================================

    /** Ids come from JS and name files: letters, digits, '-' and '_' only, so they cannot escape the folder. */
    static boolean validId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,80}");
    }

    static File dir(Context app) {
        File d = new File(app.getFilesDir(), DIR);
        if (!d.isDirectory() && !d.mkdirs()) return null;
        return d;
    }

    /** The finished file for an id (.m4a preferred), or the .aac if that is all there is. */
    private static File fileFor(Context app, String id) {
        File d = dir(app);
        if (d == null) return null;
        File m = new File(d, id + EXT_DONE);
        if (m.isFile()) return m;
        File a = new File(d, id + EXT_LIVE);
        return a.isFile() ? a : null;
    }

    private static JSObject item(File f, long durationMs) {
        String n = f.getName();
        JSObject o = new JSObject();
        o.put("id", n.substring(0, n.lastIndexOf('.')));
        o.put("uri", uri(f));
        o.put("bytes", f.length());
        o.put("modifiedAt", f.lastModified());
        o.put("mime", mimeFor(f));
        if (durationMs > 0) o.put("durationMs", durationMs);
        return o;
    }

    private static String uri(File f) {
        return f == null ? "" : Uri.fromFile(f).toString();
    }

    static String mimeFor(File f) {
        return f.getName().endsWith(EXT_DONE) ? "audio/mp4" : "audio/aac";
    }

    /** A title made safe as a file name, or null for none. */
    private static String shareName(String title) {
        if (title == null) return null;
        String n = title.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
        while (n.startsWith(".")) n = n.substring(1).trim();
        if (n.length() > 80) n = n.substring(0, 80).trim();
        return n.isEmpty() ? null : n;
    }

    private static void clearShareCopies(Context app) {
        File[] old = new File(app.getCacheDir(), SHARE_DIR).listFiles();
        if (old == null) return;
        for (File f : old) {
            if (f.isFile() && !f.delete()) Log.w(TAG, "could not delete " + f);
        }
    }

    private static void copy(File from, File to) throws IOException {
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            byte[] b = new byte[64 * 1024];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        }
    }

    @SuppressWarnings("deprecation")
    private static MediaRecorder newRecorder(Context app) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? new MediaRecorder(app) : new MediaRecorder();
    }

    // =============================================================================================
    // Notification.
    // =============================================================================================

    private static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(CH_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(CH_ID, c.getString(R.string.recorder_channel),
                NotificationManager.IMPORTANCE_LOW);   // LOW: ongoing, never buzzes
        ch.setDescription(c.getString(R.string.recorder_channel_desc));
        ch.setShowBadge(false);
        ch.enableVibration(false);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }

    private static PendingIntent svcAction(Context c, String act, int req) {
        Intent i = new Intent(c, RecorderService.class).setAction(act);
        return PendingIntent.getService(c, req, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent openApp(Context c) {
        Intent i = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(c, NOTIF_ID, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * The ongoing notification. Recording: a system-drawn counter (setUsesChronometer with "when" =
     * now - recorded time, so it ticks with Daylog's code asleep) and Pause + Stop. Paused: no
     * counter (it must not keep counting), the time so far in the text, Resume + Stop. Saving: the
     * moment between Stop and the finished file. It never shows the recording's title (it is on
     * the lock screen).
     */
    private static Notification build(Context c, int mode) {   // 0 starting, 1 recording, 2 paused, 3 saving
        ensureChannel(c);
        NotificationCompat.Builder b = new NotificationCompat.Builder(c, CH_ID)
                .setSmallIcon(R.drawable.ic_stat_mic)
                .setContentIntent(openApp(c))
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE);
        if (mode == 1) {
            b.setContentTitle(c.getString(R.string.recorder_notif_recording));
            b.setContentText(c.getString(R.string.recorder_notif_text));
            b.setWhen(System.currentTimeMillis() - elapsedNow());
            b.setShowWhen(true);
            b.setUsesChronometer(true);
            b.addAction(R.drawable.ic_stat_mic, c.getString(R.string.recorder_pause), svcAction(c, ACT_PAUSE, 9121));
            b.addAction(R.drawable.ic_stat_mic, c.getString(R.string.recorder_stop), svcAction(c, ACT_STOP, 9123));
            b.setDeleteIntent(svcAction(c, ACT_SHOW, 9124));
        } else if (mode == 2) {
            b.setContentTitle(c.getString(R.string.recorder_notif_paused));
            b.setContentText(c.getString(R.string.recorder_notif_paused_text, clock(elapsedNow())));
            b.setShowWhen(false);
            b.setUsesChronometer(false);
            b.addAction(R.drawable.ic_stat_mic, c.getString(R.string.recorder_resume), svcAction(c, ACT_RESUME, 9122));
            b.addAction(R.drawable.ic_stat_mic, c.getString(R.string.recorder_stop), svcAction(c, ACT_STOP, 9123));
            b.setDeleteIntent(svcAction(c, ACT_SHOW, 9124));
        } else {
            b.setContentTitle(c.getString(mode == 3 ? R.string.recorder_notif_saving : R.string.recorder_notif_starting));
            b.setShowWhen(false);
            b.setProgress(0, 0, true);
        }
        return b.build();
    }

    /** Worker thread: shows the current state (saving = true for the moment after Stop). */
    private static void postNotif(Context app, boolean saving) {
        int mode = saving ? 3 : rec == null ? 0 : paused ? 2 : 1;
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, build(app, mode));
        } catch (Exception e) {
            Log.w(TAG, "notify", e);
        }
    }

    /**
     * A recording that ended without the person asking (cap, storage, error, system) may end with
     * Daylog closed, so say so once: an ordinary notification, dismissable, that opens the app.
     */
    private static void postEnded(Context app, String reason, boolean saved) {
        try {
            ensureChannel(app);
            int why = "cap".equals(reason) ? R.string.recorder_ended_cap
                    : "storage".equals(reason) ? R.string.recorder_ended_storage
                    : R.string.recorder_ended_error;
            NotificationCompat.Builder b = new NotificationCompat.Builder(app, CH_ID)
                    .setSmallIcon(R.drawable.ic_stat_mic)
                    .setContentTitle(app.getString(R.string.recorder_ended_title))
                    .setContentText(app.getString(why) + (saved ? " " + app.getString(R.string.recorder_ended_saved) : ""))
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

    static String clock(long ms) {
        long s = Math.max(0, ms / 1000);
        long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        return h > 0 ? String.format(Locale.US, "%d:%02d:%02d", h, m, sec) : String.format(Locale.US, "%d:%02d", m, sec);
    }

    private static void stopSvc(Context app) {
        main.post(() -> {
            RecorderService s = svc;
            if (s != null) {
                try { ServiceCompat.stopForeground(s, ServiceCompat.STOP_FOREGROUND_REMOVE); } catch (Exception ignored) {}
                s.stopSelf();
            }
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        });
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
                ServiceCompat.startForeground(this, NOTIF_ID, build(app, 0),
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0);
            } catch (Exception e) {
                // Android 12+: Daylog left the screen between start() and here
                // (ForegroundServiceStartNotAllowedException); Android 14+: the mic permission is
                // missing (SecurityException). Started with startService, so stopping is safe.
                Log.w(TAG, "startForeground refused", e);
                worker.execute(() -> {
                    Pending p = pending;
                    if (p != null) failPending(app, p, "start_failed", "Android did not allow recording to start. Open Daylog and try again.");
                    else if (rec == null) stopSvc(app);
                });
                return START_NOT_STICKY;
            }
            worker.execute(() -> beginRecording(app));
        } else if (ACT_PAUSE.equals(a)) {
            worker.execute(() -> pauseNow(app, null));
        } else if (ACT_RESUME.equals(a)) {
            worker.execute(() -> resumeNow(app, null));
        } else if (ACT_STOP.equals(a)) {
            worker.execute(() -> { if (rec != null) finish(app, "notification", null); else if (pending == null) stopSvc(app); });
        } else if (ACT_SHOW.equals(a)) {
            worker.execute(() -> { if (rec != null) postNotif(app, false); });
        } else {
            worker.execute(() -> { if (rec == null && pending == null) stopSvc(app); });
        }
        // Not sticky: a microphone service cannot be restarted from the background on Android 14+,
        // and a recording cut short is finished by recoverIfNeeded on the next launch instead.
        return START_NOT_STICKY;
    }

    /** Daylog swiped away from Recents: keep recording (that is the point); just save the state. */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        final Context app = getApplicationContext();
        worker.execute(() -> { if (rec != null) saveLive(app); });
        super.onTaskRemoved(rootIntent);
    }

    /** Destroyed while recording (the system stopped us): finish the file as a Stop would. If the
     *  process dies before that completes, recovery finishes it on the next launch. */
    @Override
    public void onDestroy() {
        if (svc == this) svc = null;
        final Context app = getApplicationContext();
        worker.execute(() -> { if (rec != null) finish(app, "system", null); });
        super.onDestroy();
    }
}
