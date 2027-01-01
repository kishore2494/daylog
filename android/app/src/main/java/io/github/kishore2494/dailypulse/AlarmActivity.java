package io.github.kishore2494.dailypulse;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.app.NotificationCompat;

/**
 * The loud full-screen alarm. Shows over the lock screen, turns the screen on,
 * loops the alarm tone at ALARM volume, vibrates, and offers Dismiss / Snooze.
 */
public class AlarmActivity extends Activity {

    static final long RING_MS = 10 * 60_000L;   // as long as the phone's own clock rings when nobody comes

    private MediaPlayer player;
    private AudioTrack own;   // the beep, when no tone could be opened
    private Vibrator vibrator;
    private final Handler hand = new Handler(Looper.getMainLooper());
    private final Runnable giveUp = this::leave;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        // Over the lock, without asking to open it: after a restart that question put the PIN pad over the Dismiss button while the alarm rang on.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        final int id = getIntent().getIntExtra("id", 1);
        final String title = getIntent().getStringExtra("title");
        final String body = getIntent().getStringExtra("body");

        float d = getResources().getDisplayMetrics().density;
        int pad = (int) (26 * d);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(0xFF0B0F1A);
        root.setPadding(pad, pad, pad, pad);

        TextView bell = new TextView(this);
        bell.setText("⏰");
        bell.setTextSize(76);
        bell.setGravity(Gravity.CENTER);

        TextView tv = new TextView(this);
        tv.setText(title != null ? title : "Daylog");
        tv.setTextSize(27);
        tv.setTextColor(Color.WHITE);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, pad, 0, (int) (6 * d));

        TextView sub = new TextView(this);
        sub.setText(body != null ? body : "");
        sub.setTextSize(15);
        sub.setTextColor(0xFF93A0B8);
        sub.setGravity(Gravity.CENTER);

        Button dismiss = new Button(this);
        dismiss.setText("Dismiss");
        dismiss.setAllCaps(false);
        dismiss.setTextColor(Color.WHITE);
        dismiss.setBackgroundColor(0xFF6D8CFF);

        Button snooze = new Button(this);
        snooze.setText("Snooze 5 min");
        snooze.setAllCaps(false);
        snooze.setTextColor(0xFFFFFFFF);
        // A flat dark fill can vanish against the dark panel depending on the platform's
        // button tinting, so give it an explicit outline as well.
        android.graphics.drawable.GradientDrawable sBg = new android.graphics.drawable.GradientDrawable();
        sBg.setColor(0xFF24304A);
        sBg.setStroke((int) (1.5f * d), 0xFF6D8CFF);
        sBg.setCornerRadius(12 * d);
        snooze.setBackground(sBg);

        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                (int) (260 * d), ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.topMargin = (int) (16 * d);

        root.addView(bell);
        root.addView(tv);
        root.addView(sub);
        root.addView(dismiss, bp);
        root.addView(snooze, bp);
        setContentView(root);

        // The notification is the guaranteed-noise path (see AlarmReceiver). Now that this
        // activity has actually made it on screen it owns the sound, so silence the
        // notification immediately rather than letting the two overlap.
        clearNotif(id);
        startAlarm();

        dismiss.setOnClickListener(v -> { stopAlarm(); clearNotif(id); finish(); });
        snooze.setOnClickListener(v -> {
            stopAlarm();
            clearNotif(id);
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            long at = System.currentTimeMillis() + 5 * 60 * 1000;
            // Route through scheduleOne so snoozing respects the exact-alarm permission and
            // falls back the same way. Calling setAlarmClock() directly here would throw a
            // SecurityException on Android 14+ and silently lose the snooze.
            // Build 135: an id of its own. Planning (when Daylog is opened, or after a sync) first clears ids 1 to 400,
            // and used to clear a snooze that was still waiting with them.
            int sid = id >= 20000 ? id : 20000 + id;
            FullScreenAlarmPlugin.scheduleOne(this, am, sid, at, title, body,
                    FullScreenAlarmPlugin.canScheduleExact(am));
            FullScreenAlarmPlugin.keepSnooze(this, sid, at, title, body);
            finish();
        });
        hand.postDelayed(giveUp, RING_MS);
    }

    /** Home or Recents: seen, and walked away from. This screen is in no list of open apps, so if it went on ringing nothing could stop it. */
    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        leave();
    }

    /** Quiet from here on, but the reminder stays readable as an ordinary notification. */
    private void leave() {
        if (isFinishing()) return;
        stopAlarm();
        int id = getIntent().getIntExtra("id", 1);
        try {
            Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 30000 + id, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) nm.createNotificationChannel(new NotificationChannel(AlarmReceiver.CHANNEL_LEFT, "Alarms you left", NotificationManager.IMPORTANCE_LOW));
            // a number of its own: with the alarm's, the next alarm would only change this one, and Android opens no screen for a change
            if (nm != null) nm.notify(40000 + id, new NotificationCompat.Builder(this, AlarmReceiver.CHANNEL_LEFT)
                    .setSmallIcon(R.drawable.ic_stat_daylog).setContentTitle(getIntent().getStringExtra("title")).setContentText(getIntent().getStringExtra("body"))
                    .setPriority(NotificationCompat.PRIORITY_LOW).setCategory(NotificationCompat.CATEGORY_REMINDER).setAutoCancel(true).setContentIntent(pi).build());
        } catch (Exception ignored) {}
        finish();
    }

    private void startAlarm() {
        // The tone picked in Customize ▸ Alarm sound, else the phone's alarm, else its ringtone. A tone can be gone (deleted, on a card that was
        // taken out, not found yet after a restart), and an alarm must not be silent for that: the last one is a beep that needs no file.
        AudioAttributes how = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
        Uri[] tones = { FullScreenAlarmPlugin.soundUri(this), RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) };
        for (Uri uri : tones) if (uri != null && play(uri, how)) break;
        if (player == null) beep(how);

        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        if (vibrator != null && vibrator.hasVibrator() && FullScreenAlarmPlugin.vibrateOn(this)) {
            long[] pattern = {0, 600, 500};
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
            } else {
                vibrator.vibrate(pattern, 0);
            }
        }
    }

    private boolean play(Uri uri, AudioAttributes how) {
        MediaPlayer m = new MediaPlayer();
        try {
            m.setDataSource(this, uri);
            m.setAudioAttributes(how);
            m.setLooping(true);
            m.prepare();
            m.setOnErrorListener((x, what, extra) -> { if (player == x) { player = null; x.release(); beep(how); } return true; });
            m.start();
            player = m;
            return true;
        } catch (Exception e) { m.release(); return false; }
    }

    /** One second of sound, over and over: three short beeps and a pause. */
    private void beep(AudioAttributes how) {
        if (own != null || isFinishing()) return;
        try {
            int rate = 22050;
            short[] s = new short[rate];
            for (int i = 0; i < rate; i++) {
                double t = i / (double) rate, in = t % 0.2;
                if (t < 0.6 && in < 0.12) s[i] = (short) (23000 * Math.min(1, Math.min(in, 0.12 - in) / 0.005) * Math.sin(2 * Math.PI * 1046 * t));
            }
            AudioTrack a = new AudioTrack(how, new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(), rate * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE);
            a.write(s, 0, rate);
            a.setLoopPoints(0, rate, -1);
            a.play();
            own = a;
        } catch (Exception ignored) {}
    }

    private void stopAlarm() {
        try { if (own != null) { own.stop(); own.release(); own = null; } } catch (Exception ignored) {}
        try { if (player != null) { player.stop(); player.release(); player = null; } } catch (Exception ignored) {}
        if (vibrator != null) vibrator.cancel();
    }

    private void clearNotif(int id) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(id);
    }

    @Override
    protected void onDestroy() {
        hand.removeCallbacks(giveUp);
        super.onDestroy();
        stopAlarm();
    }
}
