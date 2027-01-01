package io.github.kishore2494.dailypulse;

import android.app.Activity;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.security.SecureRandom;

/**
 * WidgetBridge: the web app's side of the home-screen widget (DaylogWidgetProvider). Build 121.
 *
 * WHY. Play data 2026-11-21: daily users were about 16% of monthly users. The widget puts today
 * on the home screen, and one tap on a mood face opens the app with that mood saved. The open
 * is the point (it is a daily visit); the saved mood is what makes the tap worth doing.
 *
 * An Android widget is RemoteViews drawn by the launcher. It cannot run the web app's code, so
 * the two halves talk through SharedPreferences, the same way the timer notification does:
 *   - update(): the web app pushes a small summary of today (streak, mood, logged, tasks) after
 *     every save, on every open and when the app is left. Only those fields are kept: no
 *     journal text, nothing private, ever reaches the widget.
 *   - A face tapped on the widget launches MainActivity, which hands the intent to
 *     takeIntent(); that queues {action:'mood', mood, at}. consumeActions() returns and clears
 *     the queue, and the web layer writes the mood into that day's entry through its normal
 *     Log save path. The web layer, not this class, decides whether a tap still applies (a mood
 *     set after the tap is never overwritten by it).
 *
 * MainActivity is exported (it is the launcher activity), so any app could send it an intent
 * with our action. Every widget PendingIntent carries a random per-install token kept in our
 * private SharedPreferences; an intent without it records nothing.
 */
@CapacitorPlugin(name = "WidgetBridge")
public class WidgetBridgePlugin extends Plugin {

    static final String PREFS = "dp_widget";
    static final String KEY_DATA = "data";       // the last summary update() stored
    static final String KEY_QUEUE = "queue";     // taps waiting for the web layer
    static final String KEY_TOKEN = "token";

    static final String ACT_MOOD = "io.github.kishore2494.dailypulse.WIDGET_MOOD";
    static final String ACT_OPEN = "io.github.kishore2494.dailypulse.WIDGET_OPEN";
    // Build 123: the widget's mic button. Queues {action:'record', at}; the web app opens the
    // Recordings screen and starts recording (LongRecorderPlugin). The launcher shortcut "Record"
    // queues the same item through queueTap (RecordShortcutActivity).
    static final String ACT_RECORD = "io.github.kishore2494.dailypulse.WIDGET_RECORD";
    private static final String ACT_TAKEN = "io.github.kishore2494.dailypulse.WIDGET_TAKEN";
    static final String EXTRA_MOOD = "dp_widget_mood";
    static final String EXTRA_TOKEN = "dp_widget_token";

    private static WeakReference<WidgetBridgePlugin> live = new WeakReference<>(null);

    @Override
    public void load() {
        live = new WeakReference<>(this);
    }

    /**
     * Stores today's summary and redraws every placed widget. Unknown keys are dropped: only
     * what the widget shows is kept.
     * In: {streak, mood, logged, day: 'YYYY-MM-DD', tasksDone, tasksPlanned, updated, ...}
     */
    @PluginMethod
    public void update(PluginCall call) {
        try {
            JSObject in = call.getData();
            JSONObject keep = new JSONObject();
            keep.put("streak", Math.max(0, num(in.opt("streak"))));
            int mood = num(in.opt("mood"));
            if (mood >= 1 && mood <= 10) keep.put("mood", mood);
            if (in.has("logged")) keep.put("logged", Boolean.TRUE.equals(in.opt("logged")));
            String day = in.optString("day", "");
            if (day.matches("\\d{4}-\\d{2}-\\d{2}")) keep.put("day", day);
            keep.put("tasksDone", Math.max(0, num(in.opt("tasksDone"))));
            keep.put("tasksPlanned", Math.max(0, num(in.opt("tasksPlanned"))));
            Object up = in.opt("updated");
            keep.put("updated", up instanceof Number ? ((Number) up).longValue() : System.currentTimeMillis());
            Context ctx = getContext();
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_DATA, keep.toString()).apply();
            int n = DaylogWidgetProvider.refreshAll(ctx);
            JSObject r = new JSObject();
            r.put("ok", true);
            r.put("widgets", n);
            call.resolve(r);
        } catch (Exception e) {
            call.reject("update failed: " + e.getMessage());
        }
    }

    /** Returns and CLEARS every widget tap not yet applied, oldest first: {actions: [{action, mood?, at}]}. */
    @PluginMethod
    public void consumeActions(PluginCall call) {
        JSObject r = new JSObject();
        JSArray out = new JSArray();
        synchronized (WidgetBridgePlugin.class) {
            try {
                SharedPreferences p = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                JSONArray q = new JSONArray(p.getString(KEY_QUEUE, "[]"));
                for (int i = 0; i < q.length(); i++) out.put(q.getJSONObject(i));
                p.edit().remove(KEY_QUEUE).commit();
            } catch (Exception e) {}
        }
        r.put("actions", out);
        call.resolve(r);
    }

    /** How many Daylog widgets are on the home screen, and whether the launcher can add one for us. */
    @PluginMethod
    public void status(PluginCall call) {
        JSObject r = new JSObject();
        r.put("widgets", DaylogWidgetProvider.ids(getContext()).length);
        r.put("pinSupported", pinSupported(getContext()));
        call.resolve(r);
    }

    /**
     * Asks the launcher to add the widget (Android 8+, on launchers that support it). The
     * launcher shows its own confirmation; nothing is added unless the person agrees there.
     * The web app does not call this yet: it is here so an "Add to home screen" button can ship
     * later as a web-only change, without another Play build.
     */
    @PluginMethod
    public void requestPin(PluginCall call) {
        JSObject r = new JSObject();
        boolean ok = false;
        try {
            if (pinSupported(getContext())) {
                AppWidgetManager m = AppWidgetManager.getInstance(getContext());
                ok = m.requestPinAppWidget(new ComponentName(getContext(), DaylogWidgetProvider.class), null, null);
            }
        } catch (Exception e) {}
        r.put("ok", ok);
        call.resolve(r);
    }

    private static boolean pinSupported(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false;
        try { return AppWidgetManager.getInstance(ctx).isRequestPinAppWidgetSupported(); } catch (Exception e) { return false; }
    }

    private static int num(Object o) {
        return o instanceof Number ? (int) Math.round(((Number) o).doubleValue()) : 0;
    }

    /** The per-install secret every widget PendingIntent carries (see the class comment). */
    static synchronized String token(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String t = p.getString(KEY_TOKEN, null);
        if (t == null || t.length() < 16) {
            byte[] b = new byte[16];
            new SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x));
            t = sb.toString();
            p.edit().putString(KEY_TOKEN, t).commit();
        }
        return t;
    }

    /**
     * Called by MainActivity for every intent it receives, the launch intent included
     * (BridgeActivity.load passes it through onNewIntent). Queues a widget tap with the time
     * it arrived, which is the tap time. The intent is then marked taken, so the same object
     * handed over again records nothing.
     */
    static void takeIntent(Activity a, Intent intent) {
        if (intent == null) return;
        String act = intent.getAction();
        if (!ACT_MOOD.equals(act) && !ACT_OPEN.equals(act) && !ACT_RECORD.equals(act)) return;
        String tok = intent.getStringExtra(EXTRA_TOKEN);
        int mood = intent.getIntExtra(EXTRA_MOOD, 0);
        // Recents re-delivers the ORIGINAL launch intent; that tap was recorded the first time.
        boolean replay = (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
        intent.setAction(ACT_TAKEN);
        intent.removeExtra(EXTRA_MOOD);
        intent.removeExtra(EXTRA_TOKEN);
        if (replay || tok == null || !tok.equals(token(a))) return;
        if (ACT_MOOD.equals(act) && (mood < 1 || mood > 10)) return;
        enqueue(a, ACT_MOOD.equals(act) ? "mood" : ACT_RECORD.equals(act) ? "record" : "open", mood, System.currentTimeMillis());
        notifyTap();
    }

    /** Queues one non-mood action (build 123: "record", from the launcher shortcut) and tells a
     *  running web layer, exactly as a widget tap does. */
    static void queueTap(Context ctx, String action) {
        enqueue(ctx, action, 0, System.currentTimeMillis());
        notifyTap();
    }

    private static void notifyTap() {
        WidgetBridgePlugin p = live.get();
        if (p != null) {
            try { p.notifyListeners("widgetTap", new JSObject()); } catch (Exception ignored) {}
        }
    }

    /** Appends one tap, keeping the newest 20 so a queue nobody drains cannot grow without bound. */
    static void enqueue(Context ctx, String action, int mood, long at) {
        synchronized (WidgetBridgePlugin.class) {
            SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONArray q;
            try { q = new JSONArray(p.getString(KEY_QUEUE, "[]")); } catch (Exception e) { q = new JSONArray(); }
            try {
                JSONObject o = new JSONObject();
                o.put("action", action);
                if ("mood".equals(action)) o.put("mood", mood);
                o.put("at", at);
                q.put(o);
                JSONArray keep = new JSONArray();
                for (int i = Math.max(0, q.length() - 20); i < q.length(); i++) keep.put(q.get(i));
                q = keep;
            } catch (Exception e) {}
            p.edit().putString(KEY_QUEUE, q.toString()).commit();
        }
    }
}
