package io.github.kishore2494.dailypulse;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.util.SizeF;
import android.view.View;
import android.widget.RemoteViews;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The "Today" home-screen widget (build 121). What it shows comes from WidgetBridgePlugin's
 * stored summary; tapping a face opens the app with that mood queued (see WidgetBridgePlugin).
 *
 * Three layouts, picked by size:
 *   - full (3x2 and up): sunrise mark, today's state, streak chip, a hint line, the faces.
 *   - compact (4x1, wide enough): a two-line state column beside the faces.
 *   - narrow (3x1): the faces alone; today's mood is the highlighted one.
 * Android 12+ gets all three in one RemoteViews and switches between them itself; older
 * versions pick from the size the launcher reports in onAppWidgetOptionsChanged.
 * Build 123 adds a mic button to all three (top right in full, after the faces otherwise): it opens
 * the app with {action:'record'} queued, and the web app starts a voice recording.
 *
 * The summary is only as fresh as the last time the app ran, so a day change is handled here:
 * a summary from yesterday still has a valid streak (today may be unlogged without breaking
 * it) but nothing else, and anything older shows a fresh day. An inexact alarm just after
 * midnight redraws the widget so it never says "Feeling good" about yesterday.
 *
 * Privacy: the widget sits on the home screen where anyone can see it. It shows a mood word,
 * a streak and task counts, never journal text, names or anything else typed in the app.
 */
public class DaylogWidgetProvider extends AppWidgetProvider {

    static final String ACT_TICK = "io.github.kishore2494.dailypulse.WIDGET_TICK";

    // The Log's mood grid columns (MM_COLS in app.js) and the app's moodFace() buckets.
    static final int[] FACE_MOOD = {1, 3, 5, 7, 9};
    static final String[] FACES = {"😣", "😕", "😐", "🙂", "😄"};
    static final String[] WORDS = {"rough", "low", "okay", "good", "great"};
    private static final int[] FACE_IDS = {R.id.w_f1, R.id.w_f2, R.id.w_f3, R.id.w_f4, R.id.w_f5};

    @Override
    public void onUpdate(Context ctx, AppWidgetManager m, int[] ids) {
        for (int id : ids) render(ctx, m, id);
        scheduleTick(ctx);
    }

    @Override
    public void onAppWidgetOptionsChanged(Context ctx, AppWidgetManager m, int id, Bundle newOptions) {
        render(ctx, m, id);   // resized: older Androids need the layout picked again
    }

    @Override
    public void onEnabled(Context ctx) { scheduleTick(ctx); }

    @Override
    public void onDisabled(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(tickIntent(ctx));
        } catch (Exception ignored) {}
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        super.onReceive(ctx, intent);
        if (intent != null && ACT_TICK.equals(intent.getAction())) refreshAll(ctx);
    }

    static int[] ids(Context ctx) {
        try {
            return AppWidgetManager.getInstance(ctx).getAppWidgetIds(new ComponentName(ctx, DaylogWidgetProvider.class));
        } catch (Exception e) { return new int[0]; }
    }

    /** Redraws every placed widget; returns how many there are. */
    static int refreshAll(Context ctx) {
        int[] ids = ids(ctx);
        if (ids.length == 0) return 0;
        AppWidgetManager m = AppWidgetManager.getInstance(ctx);
        for (int id : ids) {
            try { render(ctx, m, id); } catch (Exception ignored) {}
        }
        scheduleTick(ctx);
        return ids.length;
    }

    /** What to show right now, from the stored summary and today's date. */
    static final class State {
        int streak;          // 0 = none to show
        int mood;            // 1-10, 0 = not set today
        boolean logged;      // anything logged today by hand
        int done, planned;   // today's tasks; planned 0 = hide
    }

    static State state(Context ctx) {
        State s = new State();
        try {
            String raw = ctx.getSharedPreferences(WidgetBridgePlugin.PREFS, Context.MODE_PRIVATE)
                    .getString(WidgetBridgePlugin.KEY_DATA, null);
            if (raw == null) return s;
            JSONObject o = new JSONObject(raw);
            // Web versions before the widget shipped send no day: the push time says which day it was.
            String day = o.optString("day", "");
            if (day.isEmpty() && o.optLong("updated", 0) > 0) day = ymd(new Date(o.optLong("updated")));
            int mood = o.optInt("mood", 0);
            boolean logged = o.has("logged") ? o.optBoolean("logged", false) : mood > 0;
            int streak = Math.max(0, o.optInt("streak", 0));
            Calendar c = Calendar.getInstance();
            String today = ymd(c.getTime());
            c.add(Calendar.DAY_OF_YEAR, -1);
            String yesterday = ymd(c.getTime());
            if (today.equals(day)) {
                s.streak = streak;
                s.mood = (mood >= 1 && mood <= 10) ? mood : 0;
                s.logged = logged || s.mood > 0;
                s.done = Math.max(0, o.optInt("tasksDone", 0));
                s.planned = Math.max(s.done, o.optInt("tasksPlanned", 0));
            } else if (yesterday.equals(day)) {
                // The app counts the streak through an unlogged today. If yesterday was logged it
                // still stands; if not, it ended yesterday.
                s.streak = logged ? streak : 0;
            }
        } catch (Exception ignored) {}
        return s;
    }

    static String ymd(Date d) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(d);
    }

    static int faceIndex(int mood) {
        // moodFace(): <=2 😣, <=4 😕, <=6 😐, <=8 🙂, else 😄
        return mood <= 2 ? 0 : mood <= 4 ? 1 : mood <= 6 ? 2 : mood <= 8 ? 3 : 4;
    }

    static void render(Context ctx, AppWidgetManager m, int id) {
        State s = state(ctx);
        RemoteViews rv;
        if (Build.VERSION.SDK_INT >= 31) {
            Map<SizeF, RemoteViews> sized = new HashMap<>();
            sized.put(new SizeF(110f, 40f), build(ctx, s, R.layout.widget_narrow));
            sized.put(new SizeF(270f, 40f), build(ctx, s, R.layout.widget_compact));
            sized.put(new SizeF(180f, 100f), build(ctx, s, R.layout.widget_full));
            rv = new RemoteViews(sized);
        } else {
            Bundle o = m.getAppWidgetOptions(id);
            int w = o == null ? 0 : o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0);
            int h = o == null ? 0 : o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0);
            int layout = (h > 0 && h < 100) ? ((w > 0 && w < 270) ? R.layout.widget_narrow : R.layout.widget_compact)
                                           : R.layout.widget_full;
            rv = build(ctx, s, layout);
        }
        m.updateAppWidget(id, rv);
    }

    /** One layout filled in. Only ids that exist in that layout are touched: a missing view
     *  makes the launcher show "Problem loading widget". */
    static RemoteViews build(Context ctx, State s, int layout) {
        RemoteViews v = new RemoteViews(ctx.getPackageName(), layout);
        v.setOnClickPendingIntent(android.R.id.background, tap(ctx, 0, WidgetBridgePlugin.ACT_OPEN, 0));
        int sel = s.mood > 0 ? faceIndex(s.mood) : -1;
        for (int i = 0; i < FACE_IDS.length; i++) {
            v.setTextViewText(FACE_IDS[i], FACES[i]);
            v.setInt(FACE_IDS[i], "setBackgroundResource", i == sel ? R.drawable.widget_face_on : R.drawable.widget_face);
            v.setOnClickPendingIntent(FACE_IDS[i], tap(ctx, i + 1, WidgetBridgePlugin.ACT_MOOD, FACE_MOOD[i]));
            v.setContentDescription(FACE_IDS[i], "Log today's mood: " + WORDS[i] + (i == sel ? ", today's mood" : ""));
        }
        // Every layout has the mic (build 123). Request code 6: the faces use 1-5, the card 0.
        v.setOnClickPendingIntent(R.id.w_mic, tap(ctx, 6, WidgetBridgePlugin.ACT_RECORD, 0));
        v.setContentDescription(R.id.w_mic, ctx.getString(R.string.widget_record));
        String word = sel >= 0 ? WORDS[sel] : null;
        if (layout == R.layout.widget_full) {
            v.setTextViewText(R.id.w_title, word != null ? "Feeling " + word : s.logged ? "Logged today" : "Not logged yet");
            StringBuilder sub = new StringBuilder(word != null ? "Tap a face to change it" : s.logged ? "Add how you feel" : "Tap how you feel");
            if (s.planned > 0) sub.append(" · ").append(s.done).append('/').append(s.planned).append(" tasks done");
            v.setTextViewText(R.id.w_sub, sub.toString());
            if (s.streak > 0) {
                v.setViewVisibility(R.id.w_streak, View.VISIBLE);
                v.setTextViewText(R.id.w_streak, "🔥 " + s.streak);
                v.setContentDescription(R.id.w_streak, s.streak + "-day streak");
            } else {
                v.setViewVisibility(R.id.w_streak, View.GONE);
            }
        } else if (layout == R.layout.widget_compact) {
            // 84dp of text: "Feeling great" would not fit; the highlighted face says which mood.
            v.setTextViewText(R.id.w_title, s.logged ? "Logged ✓" : "Not logged");
            v.setTextViewText(R.id.w_sub, s.streak > 0 ? "🔥 " + s.streak + (s.streak == 1 ? " day" : " days") : "Tap a face");
        }
        return v;
    }

    /** Opens MainActivity with the tap; each face is its own PendingIntent (own request code). */
    static PendingIntent tap(Context ctx, int req, String action, int mood) {
        Intent i = new Intent(ctx, MainActivity.class)
                .setAction(action)
                .putExtra(WidgetBridgePlugin.EXTRA_MOOD, mood)
                .putExtra(WidgetBridgePlugin.EXTRA_TOKEN, WidgetBridgePlugin.token(ctx))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(ctx, 9100 + req, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent tickIntent(Context ctx) {
        Intent i = new Intent(ctx, DaylogWidgetProvider.class).setAction(ACT_TICK);
        return PendingIntent.getBroadcast(ctx, 9199, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Redraw just after the next local midnight. Inexact and non-waking (RTC): it runs when the
     *  phone is next awake after midnight, which is the first time anyone could look. No exact-alarm
     *  permission involved. updatePeriodMillis (3 h) is the backstop after a reboot. */
    static void scheduleTick(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Calendar c = Calendar.getInstance();
            c.add(Calendar.DAY_OF_YEAR, 1);
            c.set(Calendar.HOUR_OF_DAY, 0);
            c.set(Calendar.MINUTE, 0);
            c.set(Calendar.SECOND, 20);
            c.set(Calendar.MILLISECOND, 0);
            am.set(AlarmManager.RTC, c.getTimeInMillis(), tickIntent(ctx));
        } catch (Exception ignored) {}
    }
}
