package io.github.kishore2494.dailypulse;

import android.Manifest;
import android.content.pm.PackageManager;

import androidx.core.content.ContextCompat;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.lang.ref.WeakReference;

/**
 * LongRecorder: the web app's side of the long-form voice recorder (build 123). The recording
 * itself lives in RecorderService (a foreground service), so it keeps going with the screen off,
 * Daylog in the background or the activity gone; this class only forwards calls and events.
 * The contract is RECORDER-SPEC.md ("Native plugin"); every method resolves or rejects with
 * call.reject(message, code).
 *
 *   start({id, title?})  -> {id, uri}            codes: invalid, permission, busy, exists, storage, start_failed
 *   pause() / resume()   -> {state, id, elapsedMs, ...}   code: not_recording
 *   stop()               -> {id, uri, durationMs, bytes, mime}   codes: not_recording, empty
 *   status()             -> {state, id?, uri?, elapsedMs?, startedAt?, title?, recovered?}
 *   list()               -> {items: [{id, uri, bytes, modifiedAt, mime, recording}]}  newest first
 *   remove({id})         -> {removed}             code: busy
 *   share({id, title?})  -> {ok}                  codes: not_found, busy, share_failed
 *   event recorderState  -> {state, id, elapsedMs, ...} on every change, from the app or the notification
 *
 * Privacy: recordings stay in the app's private files (<filesDir>/recordings), never in shared
 * storage, and leave the phone only when the person shares one through the share sheet.
 */
@CapacitorPlugin(name = "LongRecorder")
public class LongRecorderPlugin extends Plugin {

    private static WeakReference<LongRecorderPlugin> live = new WeakReference<>(null);

    // One listener for the process: it forwards to whichever plugin instance (activity) is current.
    private static final RecorderService.Listener FORWARD = s -> {
        LongRecorderPlugin p = live.get();
        if (p != null) p.notifyListeners("recorderState", s);
    };

    @Override
    public void load() {
        live = new WeakReference<>(this);
        RecorderService.listener = FORWARD;
    }

    @PluginMethod
    public void start(PluginCall call) {
        String id = call.getString("id");
        if (!RecorderService.validId(id)) {
            call.reject("id must be 1-80 letters, digits, '-' or '_'", "invalid");
            return;
        }
        if (ContextCompat.checkSelfPermission(getContext(), Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            call.reject("Microphone permission is not granted", "permission");
            return;
        }
        String title = call.getString("title");
        if (title != null && title.length() > 200) title = title.substring(0, 200);
        RecorderService.start(getContext(), id, title, answer(call));
    }

    @PluginMethod
    public void pause(PluginCall call) {
        RecorderService.pause(getContext(), answer(call));
    }

    @PluginMethod
    public void resume(PluginCall call) {
        RecorderService.resume(getContext(), answer(call));
    }

    @PluginMethod
    public void stop(PluginCall call) {
        RecorderService.stop(getContext(), "user", answer(call));
    }

    @PluginMethod
    public void status(PluginCall call) {
        RecorderService.status(getContext(), answer(call));
    }

    @PluginMethod
    public void list(PluginCall call) {
        RecorderService.list(getContext(), answer(call));
    }

    @PluginMethod
    public void remove(PluginCall call) {
        String id = call.getString("id");
        if (!RecorderService.validId(id)) {
            call.reject("invalid id", "invalid");
            return;
        }
        RecorderService.remove(getContext(), id, answer(call));
    }

    @PluginMethod
    public void share(PluginCall call) {
        String id = call.getString("id");
        if (!RecorderService.validId(id)) {
            call.reject("invalid id", "invalid");
            return;
        }
        RecorderService.share(getContext(), id, call.getString("title"), answer(call));
    }

    private static RecorderService.Result answer(PluginCall call) {
        return new RecorderService.Result() {
            @Override
            public void ok(JSObject r) { call.resolve(r); }

            @Override
            public void err(String code, String msg) { call.reject(msg, code); }
        };
    }
}
