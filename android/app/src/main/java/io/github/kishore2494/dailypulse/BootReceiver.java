package io.github.kishore2494.dailypulse;

import android.app.AlarmManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.TimeZone;

/**
 * Alarms do NOT survive a reboot — Android drops every pending AlarmManager entry.
 * Before this receiver existed, a tester who restarted their phone silently lost every
 * reminder until they next opened the app. The alarm list lives in the WebView's
 * localStorage, which a broadcast receiver cannot read, so FullScreenAlarmPlugin mirrors
 * it into SharedPreferences on every schedule() and we replay it here.
 *
 * Build 135: also when exact alarms are allowed (the ones already waiting become exact), and when the
 * time zone changes: a 07:00 reminder rings at 07:00 of the place the person is in now.
 */
public class BootReceiver extends BroadcastReceiver {
    static final String EXACT = "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED";

    /** The same clock time in another zone: what was 07:00 in `a` is 07:00 in `b`. */
    static long moved(long at, TimeZone a, TimeZone b) {
        long wall = at + a.getOffset(at), t = wall - b.getOffset(at);
        return wall - b.getOffset(t);
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) return;
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                && !Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_TIMEZONE_CHANGED.equals(action)
                && !Intent.ACTION_TIME_CHANGED.equals(action)
                && !EXACT.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)) return;

        // Before the first unlock: only the times are readable (FullScreenAlarmPlugin.mirror). The rest follows with BOOT_COMPLETED.
        if (Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)) {
            for (String k : new String[] { FullScreenAlarmPlugin.KEY_ALARMS, FullScreenAlarmPlugin.KEY_SNOOZED })
                try { replay(ctx, new JSONArray(FullScreenAlarmPlugin.early(ctx).getString(k, "[]"))); } catch (Exception ignored) {}
            return;
        }
        // Another "today": the widget works out its midnight again. The alarms follow a changed clock by themselves.
        if (Intent.ACTION_TIMEZONE_CHANGED.equals(action) || Intent.ACTION_TIME_CHANGED.equals(action)) try { DaylogWidgetProvider.refreshAll(ctx); } catch (Exception ignored) {}
        if (Intent.ACTION_TIME_CHANGED.equals(action)) return;

        // Build 135: noticing travel has to be asked for again too. First, because no alarms means an early return below.
        boolean started = Intent.ACTION_BOOT_COMPLETED.equals(action) || "android.intent.action.QUICKBOOT_POWERON".equals(action);
        if (started || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) Edition.again(ctx, started);

        try { replay(ctx, new JSONArray(ctx.getSharedPreferences(FullScreenAlarmPlugin.PREFS, Context.MODE_PRIVATE).getString(FullScreenAlarmPlugin.KEY_SNOOZED, "[]"))); } catch (Exception ignored) {}

        try {
            SharedPreferences sp = ctx.getSharedPreferences(
                    FullScreenAlarmPlugin.PREFS, Context.MODE_PRIVATE);
            String raw = sp.getString(FullScreenAlarmPlugin.KEY_ALARMS, null);
            if (raw == null || raw.length() < 3) return;

            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;

            JSONArray arr = new JSONArray(raw);
            long now = System.currentTimeMillis();
            TimeZone here = TimeZone.getDefault();
            String zone = sp.getString(FullScreenAlarmPlugin.KEY_ZONE, null);
            boolean move = Intent.ACTION_TIMEZONE_CHANGED.equals(action) && zone != null && !zone.equals(here.getID());
            for (int i = 0; i < arr.length(); i++) {
                try {
                    JSONObject a = arr.getJSONObject(i);
                    long at = a.getLong("at");
                    if (move) {
                        if (at > now) am.cancel(FullScreenAlarmPlugin.buildPendingIntent(ctx, a.getInt("id"), "", ""));   // its new time may be over already
                        at = moved(at, TimeZone.getTimeZone(zone), here);
                        a.put("at", at);
                    }
                } catch (Exception ignored) {}
            }
            replay(ctx, arr);
            FullScreenAlarmPlugin.mirror(ctx, FullScreenAlarmPlugin.KEY_ALARMS, arr);   // always: after an update of Daylog that copy is still empty
            if (move) sp.edit().putString(FullScreenAlarmPlugin.KEY_ALARMS, arr.toString()).putString(FullScreenAlarmPlugin.KEY_ZONE, here.getID()).apply();
        } catch (Exception ignored) {}
    }

    /** Asks Android again for every alarm in the list that is still to come. */
    private static void replay(Context ctx, JSONArray arr) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        boolean exact = FullScreenAlarmPlugin.canScheduleExact(am);
        for (int i = 0; i < arr.length(); i++) {
            try {
                JSONObject a = arr.getJSONObject(i);
                if (a.getLong("at") <= System.currentTimeMillis() + 1000) continue;   // passed while the phone was off
                FullScreenAlarmPlugin.scheduleOne(ctx, am, a.getInt("id"), a.getLong("at"), a.optString("title", "Daylog"), a.optString("body", "Reminder"), exact);
            } catch (Exception ignored) {}
        }
    }
}
