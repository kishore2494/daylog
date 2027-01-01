package io.github.kishore2494.dailypulse;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * The launcher shortcut "Record" (long-press the Daylog icon; res/xml/shortcuts.xml), build 123.
 * Queues {action:'record'} for the web layer exactly as a widget tap is queued, then brings
 * Daylog up; the web app opens the Recordings screen and starts recording.
 *
 * WHY A TRAMPOLINE. Android launches a static shortcut's intent with FLAG_ACTIVITY_NEW_TASK |
 * FLAG_ACTIVITY_CLEAR_TASK. Aimed at MainActivity that would destroy the running app and reload
 * the whole WebView; the shortcuts guide recommends this pattern instead. This activity has its
 * own task affinity, so the clear only empties its own (new) task, and it then starts MainActivity
 * normally: a running Daylog comes forward as it was.
 *
 * WHY NO TOKEN. Widget taps carry a per-install secret because MainActivity is exported. This
 * activity is NOT exported: the launcher starts a shortcut on behalf of the app that published it,
 * and no other app can reach it, so anything arriving here came from our own shortcut.
 */
public class RecordShortcutActivity extends Activity {

    static final String ACT_SHORTCUT_RECORD = "io.github.kishore2494.dailypulse.SHORTCUT_RECORD";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent in = getIntent();
        boolean replay = in != null && (in.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
        if (savedInstanceState == null && !replay && in != null && ACT_SHORTCUT_RECORD.equals(in.getAction())) {
            try { WidgetBridgePlugin.queueTap(this, "record"); } catch (Exception ignored) {}
        }
        try {
            startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception ignored) {}
        finish();   // Theme.NoDisplay: must finish before onResume
    }
}
