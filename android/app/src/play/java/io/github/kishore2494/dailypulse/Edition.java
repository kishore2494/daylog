package io.github.kishore2494.dailypulse;

import android.content.Context;

import com.getcapacitor.BridgeActivity;

/** The edition for Google Play: the four plugins that need Google's own libraries. The one for F-Droid is in src/foss. */
final class Edition {
    private Edition() {}

    static void register(BridgeActivity a) {
        a.registerPlugin(BillingPlugin.class);
        a.registerPlugin(InAppReviewPlugin.class);
        a.registerPlugin(DriveAuthPlugin.class);   // build 134: the Google pass for Google Drive sync
        a.registerPlugin(MovePlugin.class);        // build 135: travel that is noticed by itself
    }

    /** After a restart or an update: noticing travel has to be asked for again. */
    static void again(Context c, boolean off) { MoveReceiver.again(c, off); }
}
