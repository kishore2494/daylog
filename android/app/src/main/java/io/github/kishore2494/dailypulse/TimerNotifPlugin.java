package io.github.kishore2494.dailypulse;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.core.app.NotificationCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import org.json.JSONArray;
import org.json.JSONObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * DaylogTimer — the ongoing notification for the activity stopwatch.
 *
 * WHY THIS IS NATIVE. The old version went through @capacitor/local-notifications and put
 * "Running since 12:23" in the body — a STRING, baked in at schedule time. It never moved.
 * To show elapsed time it would have to be rescheduled every minute, which cannot work: the
 * WebView's JS is suspended the moment the app is backgrounded, which is exactly when the
 * user is looking at the notification.
 *
 * Android solves this natively with setUsesChronometer(true) + setWhen(startMillis): the
 * SYSTEM renders a live counter and keeps ticking with the app dead. Capacitor's plugin does
 * not expose it, so this does.
 *
 * The action buttons are real NotificationCompat actions here rather than Capacitor action
 * types, so they render as proper buttons with the app's own icon.
 *
 * Actions are recorded to SharedPreferences and applied by the web layer when it next runs.
 * That is the same practical behaviour as before (the JS listener also only ran while the app
 * was alive), except the notification now updates immediately so the user sees the state
 * change even if the app is not running.
 */
@CapacitorPlugin(name = "DaylogTimer")
public class TimerNotifPlugin extends Plugin {

    private static final String CH_ID = "dp_timer_ongoing";
    private static final int NOTIF_ID = 911;
    static final String PREFS = "dp_timer";
    static final String KEY_PENDING = "pendingAction";   // the last tap only (read by older web builds)
    static final String KEY_QUEUE = "actionQueue";       // every tap, with WHEN it happened
    static final String KEY_TITLE = "title";   // what is being timed, for the buttons

    public static final String ACT_PAUSE = "io.github.kishore2494.dailypulse.TIMER_PAUSE";
    public static final String ACT_RESUME = "io.github.kishore2494.dailypulse.TIMER_RESUME";
    public static final String ACT_STOP = "io.github.kishore2494.dailypulse.TIMER_STOP";

    private static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(CH_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(CH_ID, "Activity timer",
                NotificationManager.IMPORTANCE_LOW);          // LOW: ongoing, must never buzz
        ch.setDescription("Shows the activity you are currently timing.");
        ch.setShowBadge(false);
        ch.enableVibration(false);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }

    private static PendingIntent action(Context ctx, String act, int req) {
        Intent i = new Intent(ctx, TimerActionReceiver.class).setAction(act);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(ctx, req, i, flags);
    }

    /** Tapping the notification body opens the app, same as any other. */
    private static PendingIntent openApp(Context ctx) {
        Intent i = new Intent(ctx, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(ctx, 0, i, flags);
    }

    static void render(Context ctx, String title, long startMillis, boolean paused) {
        ensureChannel(ctx);
        NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CH_ID)
                .setSmallIcon(R.drawable.ic_stat_daylog)
                .setContentTitle(title)
                .setContentIntent(openApp(ctx))
                .setOngoing(true)                 // not swipe-dismissable while timing
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setShowWhen(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC);

        if (paused) {
            // A paused timer must NOT keep counting, so no chronometer — just the state.
            b.setContentText("Paused");
            b.setUsesChronometer(false);
            b.addAction(R.drawable.ic_stat_daylog, "Resume", action(ctx, ACT_RESUME, 2));
        } else {
            /* The whole point: the SYSTEM renders and ticks this counter, so it stays live
               with the app backgrounded or killed. setWhen is the start time, not now. */
            b.setWhen(startMillis);
            b.setUsesChronometer(true);
            b.setContentText("Timing");
            b.addAction(R.drawable.ic_stat_daylog, "Pause", action(ctx, ACT_PAUSE, 1));
        }
        b.addAction(R.drawable.ic_stat_daylog, "Stop", action(ctx, ACT_STOP, 3));

        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, b.build());
    }

    static void clear(Context ctx) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIF_ID);
    }

    @PluginMethod
    public void show(PluginCall call) {
        String title = call.getString("title", "Timing");
        boolean paused = Boolean.TRUE.equals(call.getBoolean("paused", false));
        // JS sends epoch millis. Guard against a missing/absurd value rather than rendering a
        // counter that starts in 1970.
        long start = 0L;
        try { start = call.getLong("startMillis", 0L); } catch (Exception e) {}
        if (start <= 0L || start > System.currentTimeMillis() + 60000L) start = System.currentTimeMillis();
        try {
            getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_TITLE, title).apply();
            render(getContext(), title, start, paused);
            JSObject r = new JSObject(); r.put("ok", true); call.resolve(r);
        } catch (Exception e) { call.reject("show failed: " + e.getMessage()); }
    }

    @PluginMethod
    public void hide(PluginCall call) {
        try { clear(getContext()); } catch (Exception e) {}
        JSObject r = new JSObject(); r.put("ok", true); call.resolve(r);
    }

    /** Returns and CLEARS the last action tapped while the web layer was not running. Kept for
     *  web builds before v253; it also clears the queue so the two never apply twice. */
    @PluginMethod
    public void consumeAction(PluginCall call) {
        JSObject r = new JSObject();
        synchronized (TimerNotifPlugin.class) { try {
            SharedPreferences p = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String a = p.getString(KEY_PENDING, null);
            p.edit().remove(KEY_PENDING).remove(KEY_QUEUE).apply();
            r.put("action", a == null ? "" : a);
        } catch (Exception e) { r.put("action", ""); } }
        call.resolve(r);
    }

    /**
     * Returns and CLEARS every action tapped while the web layer was not running, oldest first,
     * each with the time it was tapped: {actions: [{action, at}]}.
     *
     * WHY: one overwritten tag with no time meant a Stop tapped at 18:00 and seen when the app
     * opened at 22:00 counted the activity to 22:00, and Pause then Resume collapsed to just
     * Resume, so the paused hour was counted too.
     */
    @PluginMethod
    public void consumeActions(PluginCall call) {
        JSObject r = new JSObject();
        JSArray out = new JSArray();
        synchronized (TimerNotifPlugin.class) { try {   // the buttons write from another thread (enqueue)
            SharedPreferences p = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONArray q = new JSONArray(p.getString(KEY_QUEUE, "[]"));
            for (int i = 0; i < q.length(); i++) out.put(q.getJSONObject(i));
            p.edit().remove(KEY_QUEUE).remove(KEY_PENDING).apply();
        } catch (Exception e) {} }
        r.put("actions", out);
        call.resolve(r);
    }

    /** Appends one tap to the queue, capped so a stuck queue can never grow without bound. */
    static synchronized void enqueue(Context ctx, String tag, long at) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        JSONArray q;
        try { q = new JSONArray(p.getString(KEY_QUEUE, "[]")); } catch (Exception e) { q = new JSONArray(); }
        try {
            JSONObject o = new JSONObject(); o.put("action", tag); o.put("at", at);
            q.put(o);
            JSONArray keep = new JSONArray();
            for (int i = Math.max(0, q.length() - 20); i < q.length(); i++) keep.put(q.get(i));
            q = keep;
        } catch (Exception e) {}
        p.edit().putString(KEY_PENDING, tag).putString(KEY_QUEUE, q.toString()).apply();
    }

    /**
     * Receives the notification buttons. Updates the notification immediately so the user
     * sees the state change even with the app dead, and records the action for the web layer
     * to apply to dp.timelog when it next runs.
     */
    public static class TimerActionReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String a = intent == null ? null : intent.getAction();
            if (a == null) return;
            String tag = ACT_PAUSE.equals(a) ? "pause" : ACT_RESUME.equals(a) ? "resume"
                       : ACT_STOP.equals(a) ? "stop" : null;
            if (tag == null) return;
            try { enqueue(ctx, tag, System.currentTimeMillis()); } catch (Exception e) {}
            // Immediate visual feedback: stop clears it, pause/resume re-render in place.
            try {
                if ("stop".equals(tag)) clear(ctx);
                else render(ctx, ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TITLE, "Daylog"), System.currentTimeMillis(), "pause".equals(tag));
            } catch (Exception e) {}
        }
    }
}
