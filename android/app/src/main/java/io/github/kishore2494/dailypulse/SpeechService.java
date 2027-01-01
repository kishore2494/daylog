package io.github.kishore2494.dailypulse;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** The same work without waiting for a job, while Daylog is on screen or a recording has just ended. Android ends it soon after the app is left. */
public class SpeechService extends Service {
    @Override
    public int onStartCommand(Intent i, int flags, int startId) {
        SpeechWork.start(this, "app", this::stopSelf);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() { SpeechWork.leave("app"); super.onDestroy(); }

    @Override
    public IBinder onBind(Intent i) { return null; }
}
