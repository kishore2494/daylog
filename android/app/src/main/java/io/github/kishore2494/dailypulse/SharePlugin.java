package io.github.kishore2494.dailypulse;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;

import androidx.core.content.FileProvider;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * DaylogShare — hands a generated share card to the Android share sheet.
 *
 * WHY THIS EXISTS AT ALL: Android WebView implements NO Web Share API. Not Level 2
 * (files), not even Level 1 (text). So `navigator.share` and `navigator.canShare` are
 * both undefined inside our own shell, and the web code's share branch — which works on
 * every other platform — is dead code here. Without this plugin the user's only option is
 * long-pressing an <img>, which a Capacitor WebView also swallows.
 *
 * We deliberately do NOT depend on @capacitor/share. The whole job is ~40 lines against a
 * FileProvider we already declare in the manifest, and adding an npm plugin for it would
 * mean another dependency to keep in step with the Capacitor major version.
 *
 * PRIVACY: only the PNG bytes the web layer already rendered cross this boundary. No entry
 * data, no journal text, no metadata. The file goes to the app's own cache directory and is
 * exposed through FileProvider with a one-shot read grant scoped to the receiving app —
 * never to world-readable external storage.
 */
@CapacitorPlugin(name = "DaylogShare")
public class SharePlugin extends Plugin {

    /** Cache subdirectory. Kept separate so cleanup can never touch anything else. */
    private static final String DIR = "shared";

    @PluginMethod
    public void shareImage(PluginCall call) {
        String b64 = call.getString("base64");
        String name = call.getString("filename", "daylog.png");
        if (b64 == null || b64.length() == 0) {
            call.reject("no image data");
            return;
        }
        // A filename reaches us from JS, so it must never be able to escape the directory.
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.length() == 0 || name.equals(".") || name.equals("..")) name = "daylog.png";

        try {
            byte[] png = Base64.decode(b64, Base64.DEFAULT);

            File dir = new File(getContext().getCacheDir(), DIR);
            if (!dir.exists() && !dir.mkdirs()) {
                call.reject("could not create cache dir");
                return;
            }
            // Previous cards are dropped on each share so the cache cannot grow without
            // bound — a 1080x1920 PNG is close to a megabyte.
            File[] old = dir.listFiles();
            if (old != null) for (File f : old) { if (f.isFile()) f.delete(); }

            File out = new File(dir, name);
            FileOutputStream fos = new FileOutputStream(out);
            try { fos.write(png); } finally { fos.close(); }

            Uri uri = FileProvider.getUriForFile(
                    getContext(), getContext().getPackageName() + ".fileprovider", out);

            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("image/png");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

            Intent chooser = Intent.createChooser(send, null);
            // The chooser is started from the plugin, not an Activity context we own, so it
            // needs its own task. Without this it silently fails on some OEM builds.
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getContext().startActivity(chooser);

            JSObject ret = new JSObject();
            ret.put("ok", true);
            call.resolve(ret);
        } catch (IllegalArgumentException iae) {
            // FileProvider throws this when the path is not covered by file_paths.xml.
            call.reject("file provider path not configured: " + iae.getMessage());
        } catch (Exception e) {
            call.reject("share failed: " + e.getMessage());
        }
    }

    /** shareFile — any binary file the web layer made (v270: the month film as a video).
     *  Same cache directory and FileProvider grant as shareImage; only the type differs, and
     *  it is limited to media types so a page can never hand the share sheet something else. */
    @PluginMethod
    public void shareFile(PluginCall call) {
        String b64 = call.getString("base64");
        String mime = call.getString("mime", "application/octet-stream");
        String name = call.getString("filename", "daylog.bin");
        if (b64 == null || b64.length() == 0) { call.reject("no file data"); return; }
        if (mime == null || !mime.matches("^(video|audio|image)/[A-Za-z0-9.+-]{1,40}$")) { call.reject("unsupported type"); return; }
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.length() == 0 || name.equals(".") || name.equals("..")) name = "daylog.bin";
        try {
            byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
            File dir = new File(getContext().getCacheDir(), DIR);
            if (!dir.exists() && !dir.mkdirs()) { call.reject("could not create cache dir"); return; }
            File[] old = dir.listFiles();
            if (old != null) for (File f : old) { if (f.isFile()) f.delete(); }
            File out = new File(dir, name);
            FileOutputStream fos = new FileOutputStream(out);
            try { fos.write(bytes); } finally { fos.close(); }
            Uri uri = FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", out);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(mime);
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(send, null);
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getContext().startActivity(chooser);
            JSObject ret = new JSObject();
            ret.put("ok", true);
            call.resolve(ret);
        } catch (IllegalArgumentException iae) {
            call.reject("file provider path not configured: " + iae.getMessage());
        } catch (Exception e) {
            call.reject("share failed: " + e.getMessage());
        }
    }

    /** Lets the web layer confirm the native path exists before offering a Share button. */
    @PluginMethod
    public void canShareImage(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("ok", true);
        call.resolve(ret);
    }

    /**
     * saveTextFile — write a real file the user can find and pick again later.
     *
     * WHY: exporting a backup inside this shell could only ever offer "copy to clipboard".
     * The web ladder in saveFile() tries navigator.share (absent in WebView), then an <a
     * download> (a Capacitor WebView has no DownloadListener, so it silently does nothing),
     * and lands on a textarea. A backup you have to paste out of a textarea is not a backup —
     * and it cannot be handed back to the app's own file-picker import.
     *
     * MediaStore.Downloads (API 29+) needs no permission and puts the file where every file
     * picker looks. Below 29 there is no unpermissioned path, so this reports failure and the
     * web layer falls back to shareTextFile.
     */
    @PluginMethod
    public void saveTextFile(PluginCall call) {
        String text = call.getString("text", "");
        String name = safeName(call.getString("filename", "daylog.json"), "daylog.json");
        String mime = call.getString("mime", "application/json");
        JSObject r = new JSObject();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            r.put("saved", false); r.put("reason", "needs Android 10 or newer");
            call.resolve(r); return;
        }
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
            cv.put(MediaStore.Downloads.MIME_TYPE, mime);
            cv.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri coll = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            Uri item = getContext().getContentResolver().insert(coll, cv);
            if (item == null) { r.put("saved", false); r.put("reason", "could not create the file"); call.resolve(r); return; }
            OutputStream os = getContext().getContentResolver().openOutputStream(item);
            if (os == null) { r.put("saved", false); r.put("reason", "could not open the file"); call.resolve(r); return; }
            os.write(text.getBytes(StandardCharsets.UTF_8));
            os.flush(); os.close();
            cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0);
            getContext().getContentResolver().update(item, cv, null, null);
            r.put("saved", true); r.put("name", name); r.put("where", "Downloads");
            call.resolve(r);
        } catch (Exception e) {
            r.put("saved", false); r.put("reason", String.valueOf(e.getMessage()));
            call.resolve(r);
        }
    }

    /*
     * Did the user actually pick an app? The share sheet's startActivity returns at once, so this
     * used to resolve "shared" the moment the sheet OPENED, and a backup dismissed with Back was
     * recorded as "last backup: today". Android tells us a target was chosen through the
     * chooser's IntentSender (ShareChosenReceiver). If we are resumed without that, the sheet was
     * dismissed. The call stays open until one of the two happens.
     */
    static final String ACTION_CHOSEN = "io.github.kishore2494.dailypulse.SHARE_CHOSEN";
    private static SharePlugin live;          // the instance waiting on a chooser, if any
    private PluginCall pendingShare;
    private String chosenPkg;

    /** Called by ShareChosenReceiver when the user picks an app in the share sheet. */
    static void onChosen(String pkg) {
        SharePlugin p = live;
        if (p != null) p.chosenPkg = pkg == null ? "" : pkg;
    }

    @Override
    protected void handleOnResume() {
        super.handleOnResume();
        if (pendingShare == null) return;
        // The chosen-broadcast is sent as the user taps a target, long before we resume — but give
        // a slow device a moment rather than calling a real save a cancel.
        new Handler(Looper.getMainLooper()).postDelayed(this::settleShare, 600);
    }

    private void settleShare() {
        PluginCall c = pendingShare;
        if (c == null) return;
        pendingShare = null; live = null;
        JSObject r = new JSObject();
        r.put("ok", true);
        r.put("chosen", chosenPkg != null);
        if (chosenPkg != null) r.put("target", chosenPkg);
        chosenPkg = null;
        c.resolve(r);
    }

    /** shareTextFile — the same share sheet as a card, but for a real text file.
     *  Resolves {ok, chosen, target?} once the user picked an app or closed the sheet. */
    @PluginMethod
    public void shareTextFile(PluginCall call) {
        String text = call.getString("text", "");
        String name = safeName(call.getString("filename", "daylog.json"), "daylog.json");
        String mime = call.getString("mime", "application/json");
        try {
            File dir = new File(getContext().getCacheDir(), DIR);
            if (!dir.exists() && !dir.mkdirs()) { call.reject("could not create the cache directory"); return; }
            File f = new File(dir, name);
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(text.getBytes(StandardCharsets.UTF_8));
            fos.flush(); fos.close();
            Uri uri = FileProvider.getUriForFile(getContext(),
                    getContext().getPackageName() + ".fileprovider", f);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(mime);
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_TITLE, name);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            // The system fills EXTRA_CHOSEN_COMPONENT into this intent, so it must be mutable; it is
            // pinned to our own package, which Android 14 requires of a mutable PendingIntent.
            Intent cb = new Intent(ACTION_CHOSEN).setPackage(getContext().getPackageName());
            int pf = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) pf |= PendingIntent.FLAG_MUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(getContext(), 41, cb, pf);
            Intent chooser = Intent.createChooser(send, "Save or send " + name, pi.getIntentSender());
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (pendingShare != null) settleShare();   // a previous sheet never came back: close it out
            chosenPkg = null; live = this; pendingShare = call;
            getContext().startActivity(chooser);
        } catch (Exception e) { pendingShare = null; live = null; call.reject("share failed: " + e.getMessage()); }
    }

    /** Receives the share sheet's "an app was picked" callback. Not exported: only our own
     *  PendingIntent targets it. */
    public static class ShareChosenReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            ComponentName cn = intent == null ? null : intent.getParcelableExtra(Intent.EXTRA_CHOSEN_COMPONENT);
            onChosen(cn == null ? "" : cn.getPackageName());
        }
    }

    /** A filename from JS must never be able to escape the directory it is written into. */
    private static String safeName(String raw, String fallback) {
        String n = raw == null ? "" : raw.replaceAll("[/\\\\]", "_").trim();
        if (n.length() == 0 || n.equals(".") || n.equals("..")) return fallback;
        return n;
    }
}
