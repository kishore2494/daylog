package io.github.kishore2494.dailypulse;

import android.util.Base64;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;

/**
 * speech.js and the Android recognizer (build 136). The web app stays in charge: it fetches and checks the language files, keeps the
 * queue and writes the journal. This side only turns a recording into words, also with Daylog closed. Nothing is sent anywhere.
 *
 *   status()                        -> { engine, api, files: { name: key } }      engine false = this phone cannot, the web way stays
 *   file({ name, key, i, n, data }) -> { here }     a language file (gzip) in n parts, part i as base64; unpacked after the last one
 *   set({ on, langs, names })       -> {}           off: the files, the queue and unread words are deleted
 *   add({ id, i?, n?, data? })      -> {}           write this one down now; data = the sound of a voice note, in parts
 *   take({ id })                    -> { state: 'done' | 'err' | 'wait' | 'none', at?, x?, pieces?, err? }
 *   drop({ id })                    -> {}           the text is in the journal, or the recording is gone
 */
@CapacitorPlugin(name = "Speech")
public class SpeechPlugin extends Plugin {

    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "DaylogSpeechFiles"));

    private interface Job { void run() throws IOException, JSONException; }

    private void on(PluginCall call, Job j) {
        worker.execute(() -> {
            try { j.run(); } catch (Exception e) { call.reject(String.valueOf(e.getMessage()), "failed"); }
        });
    }

    private static String id(PluginCall call, String key) throws IOException {
        String s = call.getString(key);
        if (!SpeechStore.name(s)) throw new IOException("invalid " + key);
        return s;
    }

    @PluginMethod
    public void status(PluginCall call) {
        on(call, () -> {
            JSObject files = new JSObject();
            File[] a = SpeechStore.dir(getContext(), "m").listFiles((d, n) -> n.endsWith(".key"));
            if (a != null) for (File f : a) {
                String n = f.getName().substring(0, f.getName().length() - 4), k = SpeechStore.key(getContext(), n);
                if (k != null) files.put(n, k);
            }
            call.resolve(new JSObject().put("engine", SpeechEngine.ok()).put("api", SpeechEngine.API).put("files", files));
        });
    }

    /** Part i of n into t; true when it was the last one. */
    private static boolean part(PluginCall call, File t) throws IOException {
        int i = call.getInt("i", 0), n = call.getInt("n", 1);
        String d = call.getString("data");
        if (d == null || i < 0 || i >= n) throw new IOException("invalid part");
        try (FileOutputStream o = new FileOutputStream(t, i > 0)) { o.write(Base64.decode(d, Base64.DEFAULT)); }
        return i == n - 1;
    }

    @PluginMethod
    public void file(PluginCall call) {
        on(call, () -> {
            String name = id(call, "name"), key = call.getString("key");
            File m = SpeechStore.model(getContext(), name), z = new File(m.getPath() + ".gz"), t = new File(m.getPath() + ".new"), k = new File(SpeechStore.dir(getContext(), "m"), name + ".key");
            boolean here = part(call, z);
            if (here) {
                if (key == null || key.isEmpty()) throw new IOException("invalid key");
                try (InputStream in = new GZIPInputStream(new FileInputStream(z), 65536); OutputStream o = new FileOutputStream(t)) {
                    byte[] b = new byte[65536];
                    for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
                } catch (IOException e) {
                    t.delete();
                    throw e;
                } finally {
                    z.delete();
                }
                k.delete();   // from here to the last line the file counts as not here
                if (!t.renameTo(m) || !SpeechStore.write(k, key)) throw new IOException("no room for the language file");
            }
            call.resolve(new JSObject().put("here", here));
        });
    }

    @PluginMethod
    public void set(PluginCall call) {
        on(call, () -> {
            if (!Boolean.TRUE.equals(call.getBoolean("on", false))) {
                SpeechStore.wipe(getContext());
                call.resolve();
                return;
            }
            JSONArray l = call.getArray("langs");
            if (l == null || l.length() == 0) throw new IOException("invalid langs");
            Set<String> keep = new HashSet<>();
            keep.add("vad"); keep.add("para");
            if (l.length() > 1) keep.add("lid");
            for (int i = 0; i < l.length(); i++) keep.add(l.getJSONArray(i).getString(1));
            JSONObject s = new JSONObject().put("on", true).put("langs", l).put("names", call.getString("names", ""));
            if (!SpeechStore.write(new File(SpeechStore.dir(getContext(), "."), "set.json"), s.toString())) throw new IOException("no room");
            File[] a = SpeechStore.dir(getContext(), "m").listFiles();   // the file of a language that is no longer chosen
            if (a != null) for (File f : a) if (!keep.contains(f.getName().replaceAll("\\..*$", ""))) f.delete();
            if (SpeechStore.next(getContext()) != null && SpeechStore.ready(getContext(), s)) SpeechStore.go(getContext());
            call.resolve();
        });
    }

    @PluginMethod
    public void add(PluginCall call) {
        on(call, () -> {
            String id = id(call, "id");
            if (call.getString("data") != null) {
                File v = new File(SpeechStore.dir(getContext(), "in"), id), t = new File(v.getPath() + "~");
                if (!part(call, t)) { call.resolve(); return; }
                if (!t.renameTo(v)) throw new IOException("no room");
            }
            JSONObject w = SpeechStore.json(SpeechStore.words(getContext(), id));
            if (w != null && w.has("err")) SpeechStore.words(getContext(), id).delete();   // asked again: tried again
            if (w == null || !w.optBoolean("done")) SpeechStore.queue(getContext(), id);
            SpeechStore.go(getContext());
            call.resolve();
        });
    }

    @PluginMethod
    public void take(PluginCall call) {
        on(call, () -> {
            String id = id(call, "id"), at = SpeechStore.read(SpeechStore.at(getContext(), id));
            boolean waits = SpeechStore.queued(getContext(), id);
            JSONObject w = waits ? null : SpeechStore.json(SpeechStore.words(getContext(), id));
            JSObject r = new JSObject();
            if (waits) r.put("state", "wait").put("at", at == null ? 0 : Double.parseDouble(at));
            else if (w == null) r.put("state", "none");
            else if (w.has("err")) r.put("state", "err").put("err", w.getString("err"));
            else if (w.optBoolean("done")) r.put("state", "done").put("x", w.optDouble("x", 0)).put("pieces", w.getJSONArray("pieces"));
            else r.put("state", "none");
            call.resolve(r);
        });
    }

    @PluginMethod
    public void drop(PluginCall call) {
        on(call, () -> { SpeechStore.drop(getContext(), id(call, "id")); call.resolve(); });
    }
}
