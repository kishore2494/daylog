package io.github.kishore2494.dailypulse;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import androidx.core.app.NotificationCompat;

/**
 * Fires at the scheduled moment. Posts a high-priority notification carrying a
 * full-screen intent to AlarmActivity — Android launches it over the lock
 * screen. Also tries a direct start for when the screen is already on.
 */
public class AlarmReceiver extends BroadcastReceiver {

    static final String CHANNEL_ID = "dp_fullscreen_alarm";      // AlarmActivity owns the sound
    static final String CHANNEL_LEFT = "dp_alarm_left";          // an alarm one walked away from: readable, no sound, no banner
    static final String CHANNEL_LOUD = "dp_alarm_audible";        // fallback: the notification IS the alarm

    @Override
    public void onReceive(Context ctx, Intent intent) {
        int id = intent.getIntExtra("id", 1);
        String title = intent.getStringExtra("title");
        String body = intent.getStringExtra("body");
        if (title == null) title = "Daylog";
        if (body == null) body = "Reminder";

        Intent full = new Intent(ctx, AlarmActivity.class);
        full.putExtra("id", id);
        full.putExtra("title", title);
        full.putExtra("body", body);
        full.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK
                | Intent.FLAG_ACTIVITY_NO_USER_ACTION);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent fpi = PendingIntent.getActivity(ctx, 10000 + id, full, flags);

        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        // ALWAYS use the audible channel.
        //
        // The previous version picked the silent channel whenever canUseFullScreenIntent()
        // returned true, on the assumption that AlarmActivity would open and own the sound.
        // A tester on Android 16 proved that wrong: the alarm fired, the activity was BLOCKED
        // from launching over the lock screen, and because the notification was silent the
        // phone did absolutely nothing until he unlocked it — at which point the alarm screen
        // finally appeared. Having the permission is not the same as being allowed to launch:
        // OEM keyguard policy and background-activity-start restrictions can still refuse.
        //
        // So the notification is now the guaranteed delivery path and always makes noise.
        // AlarmActivity cancels it the moment it does manage to open, so there is no overlap.
        boolean fsi = FullScreenAlarmPlugin.canUseFullScreen(ctx);
        // A NotificationChannel's sound cannot be changed after creation, so the audible
        // channel's id is derived from the chosen tone + vibrate setting. Changing the sound
        // therefore creates a new channel; the old ones are deleted so Settings stays clean.
        String channel = FullScreenAlarmPlugin.audibleChannelId(ctx);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel quiet = new NotificationChannel(CHANNEL_ID, "Full-screen alarms",
                    NotificationManager.IMPORTANCE_HIGH);
            quiet.setDescription("Loud alarm that opens over the lock screen");
            quiet.setSound(null, null);   // AlarmActivity owns the sound
            quiet.enableVibration(false);
            nm.createNotificationChannel(quiet);

            // prune channels for tones the user has moved away from
            android.os.UserManager um = (android.os.UserManager) ctx.getSystemService(Context.USER_SERVICE);
            if (um == null || um.isUserUnlocked()) try {   // before the first unlock nobody knows yet which tone was chosen
                for (NotificationChannel c : nm.getNotificationChannels()) {
                    String cid = c.getId();
                    if (cid != null && cid.startsWith("dp_alarm_audible") && !cid.equals(channel)) {
                        nm.deleteNotificationChannel(cid);
                    }
                }
            } catch (Exception ignored) {}

            boolean vib = FullScreenAlarmPlugin.vibrateOn(ctx);
            NotificationChannel loud = new NotificationChannel(channel, "Alarms (sound)",
                    NotificationManager.IMPORTANCE_HIGH);
            loud.setDescription("Reminder alarms, when the app cannot open a full-screen alarm");
            loud.setSound(FullScreenAlarmPlugin.soundUri(ctx),
                    new AudioAttributes.Builder()
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .setUsage(AudioAttributes.USAGE_ALARM).build());
            loud.enableVibration(vib);
            if (vib) loud.setVibrationPattern(new long[]{0, 500, 300, 500, 300, 500});
            nm.createNotificationChannel(loud);
        }

        NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, channel)
                /* NOT getApplicationInfo().icon. From API 21 Android masks the small icon
                   to its alpha channel and tints it, so the launcher icon (a white pulse on a
                   blue gradient) came out as a solid tinted square. ic_stat_daylog is the
                   pulse line alone on transparent, which is what the mask needs. */
                .setSmallIcon(R.drawable.ic_stat_daylog)
                .setContentTitle(title)
                .setContentText(body)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setAutoCancel(true)
                .setOngoing(fsi)          /* only sticky when AlarmActivity will clear it */
                .setFullScreenIntent(fpi, true);
        nm.cancel(id);   // one that was never answered may still be there, and Android opens the full screen only for a new one
        nm.notify(id, b.build());

        try { ctx.startActivity(full); } catch (Exception ignored) {}
    }
}
