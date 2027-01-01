package io.github.kishore2494.dailypulse;

import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.webkit.WebSettings;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    // True only while onCreate rebuilds an activity the system had destroyed: its intent is the
    // ORIGINAL launch intent, whose widget tap (if any) was already queued the first time.
    private boolean restoring = false;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(FullScreenAlarmPlugin.class);
        registerPlugin(HealthConnectPlugin.class);
        registerPlugin(SharePlugin.class);
        registerPlugin(TimerNotifPlugin.class);
        registerPlugin(WidgetBridgePlugin.class);
        registerPlugin(LongRecorderPlugin.class);   // build 123: long-form voice recorder
        registerPlugin(BiometricPlugin.class);      // build 124: fingerprint unlock for the App lock
        registerPlugin(TripPlugin.class);           // build 125: GPS trips (TripService)
        registerPlugin(SpeechPlugin.class);         // build 136: recordings into words, also with Daylog closed
        Edition.register(this);                     // what only one of the two editions has (src/foss, src/play)
        restoring = savedInstanceState != null;
        super.onCreate(savedInstanceState);
        restoring = false;
        // The web app fully themes itself (light/navy/black). Disable WebView
        // force-dark so OEM system dark mode (MIUI etc.) can't auto-invert it.
        try {
            if (Build.VERSION.SDK_INT >= 29 && Build.VERSION.SDK_INT <= 32) {
                WebSettings ws = this.bridge.getWebView().getSettings();
                ws.setForceDark(WebSettings.FORCE_DARK_OFF);
            }
        } catch (Exception ignored) {}
        // Build 132: no white flash on opening. The WebView is white until the page paints, so it
        // gets the opening screen's navy; the web app's own logo screen then appears on the same colour.
        try {
            this.bridge.getWebView().setBackgroundColor(0xFF0B1226);
            getWindow().getDecorView().setBackgroundColor(0xFF0B1226);
        } catch (Exception ignored) {}
    }

    /* The App lock: no picture of the diary in the list of recent apps (BiometricPlugin.shield). */
    @Override
    public void onResume() {
        super.onResume();
        BiometricPlugin.shield(this, false);
    }

    @Override
    public void onPause() {
        BiometricPlugin.shield(this, true);
        super.onPause();
    }

    /* Every intent passes through here, the launch intent too: BridgeActivity.load() calls
       onNewIntent(getIntent()) from inside super.onCreate. A home-screen widget tap is queued
       for the web layer (WidgetBridgePlugin.takeIntent), which applies it when it runs. */
    @Override
    protected void onNewIntent(Intent intent) {
        if (!restoring) {
            try { WidgetBridgePlugin.takeIntent(this, intent); } catch (Exception ignored) {}
        }
        super.onNewIntent(intent);
    }
}
