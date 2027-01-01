package io.github.kishore2494.dailypulse;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import androidx.activity.result.ActivityResult;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * FullScreenAlarm — schedules alarm intents that pop a loud, full-screen AlarmActivity
 * over the lock screen even when the app is closed.
 *
 * ANDROID 12+ / 14+ REALITY (this is what broke a tester's alarm in v108):
 * We declare SCHEDULE_EXACT_ALARM, which on Android 14+ (API 34) is DENIED BY DEFAULT —
 * the user has to toggle "Alarms & reminders" in App info. Calling setAlarmClock()
 * without it throws SecurityException. The old code did that inside one try/catch around
 * the WHOLE loop, so the first failure aborted every remaining alarm, and because
 * cancelAllInternal() had already run it also wiped any previously working ones. The JS
 * caller discarded the result, so the user saw no error at all — they just never got an
 * alarm.
 *
 * Now: we check canScheduleExactAlarms() and fall back to setAndAllowWhileIdle(),
 * which still fires (within ~10 min) instead of not firing at all. Each alarm is wrapped
 * individually so one failure can't take out the batch, and schedule() reports the real
 * state back to JS so the app can ask the user to grant the permission.
 *
 * We deliberately do NOT use USE_EXACT_ALARM (which is auto-granted): Play restricts it to
 * apps whose core function is an alarm clock or calendar, and a habit tracker claiming that
 * is a policy risk.
 */
@CapacitorPlugin(name = "FullScreenAlarm")
public class FullScreenAlarmPlugin extends Plugin {

    private static final int MAX_IDS = 400;               // cancellation sweep range
    static final String PREFS = "dp_alarms";              // survives reboot; see BootReceiver
    static final String KEY_ALARMS = "pending";
    static final String KEY_SNOOZED = "snoozed";          // a snooze waiting to ring again: it has to survive a restart too
    static final String KEY_ZONE = "zone";                 // build 135: the time zone the list was planned in
    static final String KEY_SOUND = "alarmSoundUri";      // chosen alarm tone (empty = system default)
    static final String KEY_SOUND_NAME = "alarmSoundName";
    static final String KEY_VIBRATE = "alarmVibrate";

    @PluginMethod
    public void schedule(PluginCall call) {
        Context ctx = getContext();
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        cancelAllInternal(ctx, am);
        int ok = 0, exactCount = 0, failed = 0;
        boolean exactAllowed = canScheduleExact(am);
        JSONArray alarms;
        try {
            alarms = call.getArray("alarms");
            if (alarms == null) alarms = new JSONArray();
        } catch (Exception e) { alarms = new JSONArray(); }

        for (int i = 0; i < alarms.length(); i++) {
            try {
                JSONObject a = alarms.getJSONObject(i);
                int id = a.getInt("id");
                long at = a.getLong("at");
                if (at <= System.currentTimeMillis() + 1000) continue;
                if (scheduleOne(ctx, am, id, at,
                        a.optString("title", "Daylog"), a.optString("body", "Reminder"),
                        exactAllowed)) {
                    ok++;
                    if (exactAllowed) exactCount++;
                } else failed++;
            } catch (Exception e) { failed++; }   // one bad alarm must not kill the rest
        }
        // Persist so BootReceiver can restore everything after a restart — alarms do not
        // survive reboot on their own, and the list lives in the WebView's localStorage
        // which a boot receiver cannot read.
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            sp.edit().putString(KEY_ALARMS, alarms.toString()).putString(KEY_ZONE, java.util.TimeZone.getDefault().getID()).apply();
        } catch (Exception ignored) {}
        mirror(ctx, KEY_ALARMS, alarms);

        JSObject ret = new JSObject();
        ret.put("scheduled", ok);
        ret.put("exact", exactCount);
        ret.put("failed", failed);
        ret.put("exactAllowed", exactAllowed);
        ret.put("fullScreenAllowed", canUseFullScreen(ctx));
        call.resolve(ret);
    }

    /**
     * A phone with a PIN that restarts at night (an update of Android) keeps the app's own storage locked until the
     * PIN is typed, and the morning's alarm was missed. So the times, and only the times, are kept in the part that is
     * readable before that. What the reminder says stays locked: until then it rings as "Daylog".
     */
    static void mirror(Context ctx, String key, JSONArray alarms) {
        try {
            JSONArray t = new JSONArray();
            for (int i = 0; i < alarms.length(); i++) {
                JSONObject a = alarms.getJSONObject(i);
                t.put(new JSONObject().put("id", a.getInt("id")).put("at", a.getLong("at")));
            }
            early(ctx).edit().putString(key, t.toString()).apply();
        } catch (Exception ignored) {}
    }
    static SharedPreferences early(Context ctx) {
        return ctx.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static void keepSnooze(Context ctx, int id, long at, String title, String body) {
        try {
            JSONArray was = new JSONArray(prefs(ctx).getString(KEY_SNOOZED, "[]")), now = new JSONArray();
            for (int i = 0; i < was.length(); i++) {
                JSONObject a = was.getJSONObject(i);
                if (a.getInt("id") != id && a.getLong("at") > System.currentTimeMillis()) now.put(a);
            }
            now.put(new JSONObject().put("id", id).put("at", at).put("title", title).put("body", body));
            prefs(ctx).edit().putString(KEY_SNOOZED, now.toString()).apply();
            mirror(ctx, KEY_SNOOZED, now);
        } catch (Exception ignored) {}
    }

    /** One alarm. Exact when we're allowed to; otherwise an inexact window that still fires. */
    static boolean scheduleOne(Context ctx, AlarmManager am, int id, long at,
                               String title, String body, boolean exactAllowed) {
        PendingIntent pi = buildPendingIntent(ctx, id, title, body);
        try {
            if (exactAllowed) {
                am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, pi), pi);
            } else {
                // setAndAllowWhileIdle, NOT setWindow.
                //
                // setWindow() does not pierce Doze: a tester on Android 16 set an alarm,
                // turned the screen off, and nothing happened — the alarm was held until he
                // woke the device, at which point it fired immediately. That is the classic
                // signature of an inexact alarm being deferred by idle maintenance.
                // setAndAllowWhileIdle() is still inexact (the OS rate-limits it to roughly
                // once every 9 minutes per app) but it DOES fire while the device is dozing,
                // which is the whole point of a reminder. No permission required.
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            }
            return true;
        } catch (SecurityException se) {
            // Permission was revoked between the check and the call — degrade, don't die.
            try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi); return true; }
            catch (Exception e2) { return false; }
        } catch (Exception e) { return false; }
    }

    static boolean canScheduleExact(AlarmManager am) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true;   // pre-Android 12: always
        try { return am.canScheduleExactAlarms(); } catch (Exception e) { return false; }
    }

    static boolean canUseFullScreen(Context ctx) {
        if (Build.VERSION.SDK_INT < 34) return true;   // pre-Android 14: granted by manifest
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm != null && nm.canUseFullScreenIntent();
        } catch (Exception e) { return false; }
    }

    /** What the app needs to know to tell the user why an alarm might be late or quiet. */
    @PluginMethod
    public void status(PluginCall call) {
        Context ctx = getContext();
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        JSObject ret = new JSObject();
        ret.put("exactAllowed", canScheduleExact(am));
        ret.put("canRequestExact", Build.VERSION.SDK_INT >= Build.VERSION_CODES.S);
        ret.put("fullScreenAllowed", canUseFullScreen(ctx));
        ret.put("notificationsEnabled", nm == null || nm.areNotificationsEnabled());
        ret.put("sdk", Build.VERSION.SDK_INT);
        ret.put("manufacturer", Build.MANUFACTURER);
        call.resolve(ret);
    }

    /** Opens the system "Alarms & reminders" screen for this app. */
    @PluginMethod
    public void openExactAlarmSettings(PluginCall call) {
        try {
            Context ctx = getContext();
            Intent i;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                i = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.parse("package:" + ctx.getPackageName()));
            } else {
                i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + ctx.getPackageName()));
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            call.resolve();
        } catch (Exception e) { call.reject(e.getMessage()); }
    }

    /** Opens this app's notification settings (for the full-screen / notification toggles). */
    @PluginMethod
    public void openNotificationSettings(PluginCall call) {
        try {
            Context ctx = getContext();
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, ctx.getPackageName());
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            call.resolve();
        } catch (Exception e) { call.reject(e.getMessage()); }
    }


    /** Opens Android 14+'s "Full screen notifications" page for this app. The Fix button used to
     *  open the ordinary notification settings, where this switch does not exist, so the
     *  "Full-screen alarms are off" warning never went away. Older Android: app details page. */
    @PluginMethod
    public void openFullScreenSettings(PluginCall call) {
        Context ctx = getContext();
        try {
            Intent i;
            if (Build.VERSION.SDK_INT >= 34) {
                i = new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                        Uri.parse("package:" + ctx.getPackageName()));
            } else {
                i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + ctx.getPackageName()));
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            call.resolve();
        } catch (Exception e) {
            try {   // some OEM builds drop the special-access page: fall back to the app's details
                Intent d = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.getPackageName()));
                d.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(d);
                call.resolve();
            } catch (Exception e2) { call.reject(e2.getMessage()); }
        }
    }

    /* ---------- Alarm sound ----------
       The tone lives in SharedPreferences so BOTH the alarm screen and the fallback
       notification channel can read it without going through the WebView. Deliberately
       uses Android's own ringtone picker rather than bundling audio: the user gets every
       alarm tone already on their phone plus their own files, at zero app-size cost and
       with no licensing questions. */
    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
    /** The tone to play: the user's choice, else the system default alarm. */
    static Uri soundUri(Context ctx) {
        try {
            String s = prefs(ctx).getString(KEY_SOUND, "");
            if (s != null && s.length() > 0) return Uri.parse(s);
        } catch (Exception ignored) {}
        Uri d = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
        return d != null ? d : RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
    }
    static boolean vibrateOn(Context ctx) {
        try { return prefs(ctx).getBoolean(KEY_VIBRATE, true); } catch (Exception e) { return true; }
    }
    /** A channel's sound is frozen at creation, so the id has to change with the tone. */
    static String audibleChannelId(Context ctx) {
        Uri u = soundUri(ctx);
        String key = (u == null ? "default" : u.toString()) + (vibrateOn(ctx) ? "-v" : "-s");
        return "dp_alarm_audible_" + Integer.toHexString(key.hashCode());
    }

    @PluginMethod
    public void getAlarmSound(PluginCall call) {
        Context ctx = getContext();
        SharedPreferences sp = prefs(ctx);
        String uri = sp.getString(KEY_SOUND, "");
        String name = sp.getString(KEY_SOUND_NAME, "");
        if (uri == null || uri.isEmpty()) {
            name = "Phone default alarm";
            try {
                Ringtone r = RingtoneManager.getRingtone(ctx, soundUri(ctx));
                if (r != null) { String t = r.getTitle(ctx); if (t != null && !t.isEmpty()) name = t + " (phone default)"; }
            } catch (Exception ignored) {}
        }
        JSObject ret = new JSObject();
        ret.put("uri", uri == null ? "" : uri);
        ret.put("name", name);
        ret.put("isDefault", uri == null || uri.isEmpty());
        ret.put("vibrate", vibrateOn(ctx));
        call.resolve(ret);
    }

    /** Set (or clear, with an empty uri) the tone directly — lets the web layer reset it. */
    @PluginMethod
    public void setAlarmSound(PluginCall call) {
        Context ctx = getContext();
        String uri = call.getString("uri", "");
        String name = call.getString("name", "");
        Boolean vib = call.getBoolean("vibrate", null);
        SharedPreferences.Editor e = prefs(ctx).edit();
        e.putString(KEY_SOUND, uri == null ? "" : uri);
        e.putString(KEY_SOUND_NAME, name == null ? "" : name);
        if (vib != null) e.putBoolean(KEY_VIBRATE, vib);
        e.apply();
        getAlarmSound(call);
    }

    /** Opens Android's ringtone picker on the alarm stream. */
    @PluginMethod
    public void pickAlarmSound(PluginCall call) {
        try {
            Intent i = new Intent(RingtoneManager.ACTION_RINGTONE_PICKER);
            i.putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALARM);
            i.putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Choose your Daylog alarm");
            i.putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true);
            i.putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false);
            Uri cur = soundUri(getContext());
            i.putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, cur);
            startActivityForResult(call, i, "ringtonePicked");
        } catch (Exception e) { call.reject(e.getMessage()); }
    }

    @ActivityCallback
    private void ringtonePicked(PluginCall call, ActivityResult result) {
        if (call == null) return;
        try {
            Intent data = result.getData();
            if (result.getResultCode() != Activity.RESULT_OK || data == null) { getAlarmSound(call); return; }
            Uri picked = data.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI);
            Context ctx = getContext();
            String name = "";
            if (picked != null) {
                try { Ringtone r = RingtoneManager.getRingtone(ctx, picked); if (r != null) name = r.getTitle(ctx); }
                catch (Exception ignored) {}
            }
            prefs(ctx).edit()
                .putString(KEY_SOUND, picked == null ? "" : picked.toString())
                .putString(KEY_SOUND_NAME, name == null ? "" : name)
                .apply();
            getAlarmSound(call);
        } catch (Exception e) { call.reject(e.getMessage()); }
    }

    /** Play the tone for a few seconds so the choice can be heard before committing. */
    private static MediaPlayer preview;
    @PluginMethod
    public void previewAlarmSound(PluginCall call) {
        stopPreviewInternal();
        try {
            Context ctx = getContext();
            String u = call.getString("uri", "");
            Uri uri = (u != null && !u.isEmpty()) ? Uri.parse(u) : soundUri(ctx);
            preview = new MediaPlayer();
            preview.setDataSource(ctx, uri);
            preview.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            preview.setLooping(false);
            preview.prepare();
            preview.start();
            call.resolve();
        } catch (Exception e) { call.reject(e.getMessage()); }
    }
    @PluginMethod
    public void stopPreview(PluginCall call) { stopPreviewInternal(); call.resolve(); }
    private static void stopPreviewInternal() {
        try { if (preview != null) { preview.stop(); preview.release(); preview = null; } } catch (Exception ignored) {}
    }

    @PluginMethod
    public void cancelAll(PluginCall call) {
        Context ctx = getContext();
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        cancelAllInternal(ctx, am);
        cancelRange(ctx, am, 20001, 20000 + MAX_IDS);   // the snoozed ones as well
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_ALARMS).remove(KEY_SNOOZED).apply();
        } catch (Exception ignored) {}
        mirror(ctx, KEY_ALARMS, new JSONArray());
        mirror(ctx, KEY_SNOOZED, new JSONArray());
        call.resolve();
    }

    static PendingIntent buildPendingIntent(Context ctx, int id, String title, String body) {
        Intent intent = new Intent(ctx, AlarmReceiver.class);
        intent.setAction("io.github.kishore2494.dailypulse.ALARM." + id);
        intent.putExtra("id", id);
        intent.putExtra("title", title);
        intent.putExtra("body", body);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(ctx, id, intent, flags);
    }

    private void cancelAllInternal(Context ctx, AlarmManager am) { cancelRange(ctx, am, 1, MAX_IDS); }

    private static void cancelRange(Context ctx, AlarmManager am, int first, int last) {
        for (int id = first; id <= last; id++) {
            Intent intent = new Intent(ctx, AlarmReceiver.class);
            intent.setAction("io.github.kishore2494.dailypulse.ALARM." + id);
            int flags = PendingIntent.FLAG_NO_CREATE;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(ctx, id, intent, flags);
            if (pi != null) { am.cancel(pi); pi.cancel(); }
        }
    }
}
