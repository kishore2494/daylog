package io.github.kishore2494.dailypulse;

import android.app.Activity;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.google.android.play.core.review.ReviewInfo;
import com.google.android.play.core.review.ReviewManager;
import com.google.android.play.core.review.ReviewManagerFactory;

/**
 * InAppReview: Google Play's in-app rating sheet (Play In-App Review API). Build 122.
 *
 * The web app decides WHEN to ask (maybeAskReview in app.js: a good, hand-logged day, at most
 * twice ever). This class only shows Google's own sheet. There is no custom "Do you like
 * Daylog?" step anywhere: Play policy forbids review gating, and the sheet is the prompt.
 *
 * Google never tells the app whether the sheet was shown or a review was left (it also enforces
 * its own quota and may silently show nothing), so a finished flow resolves {ok:true} either
 * way. Any failure resolves {ok:false, error}; this method never rejects, so JS never throws.
 */
@CapacitorPlugin(name = "InAppReview")
public class InAppReviewPlugin extends Plugin {

    // One flow at a time: a second call while the sheet is pending just reports busy.
    private volatile boolean busy = false;

    @PluginMethod
    public void request(PluginCall call) {
        if (busy) { fail(call, "busy"); return; }
        final Activity activity = getActivity();
        if (activity == null || activity.isFinishing()) { fail(call, "no activity"); return; }
        busy = true;
        try {
            final ReviewManager manager = ReviewManagerFactory.create(activity.getApplicationContext());
            manager.requestReviewFlow().addOnCompleteListener(req -> {
                try {
                    if (!req.isSuccessful()) {
                        Exception e = req.getException();
                        done(call, false, "request failed: " + (e != null ? e.getMessage() : "unknown"));
                        return;
                    }
                    ReviewInfo info = req.getResult();
                    if (activity.isFinishing() || activity.isDestroyed()) {
                        done(call, false, "activity gone");
                        return;
                    }
                    manager.launchReviewFlow(activity, info).addOnCompleteListener(flow -> {
                        if (flow.isSuccessful()) {
                            done(call, true, null);
                        } else {
                            Exception e = flow.getException();
                            done(call, false, "launch failed: " + (e != null ? e.getMessage() : "unknown"));
                        }
                    });
                } catch (Exception e) {
                    done(call, false, "launch failed: " + e.getMessage());
                }
            });
        } catch (Exception e) {
            done(call, false, "unavailable: " + e.getMessage());
        }
    }

    private void done(PluginCall call, boolean ok, String error) {
        busy = false;
        if (ok) {
            JSObject r = new JSObject();
            r.put("ok", true);
            call.resolve(r);
        } else {
            fail(call, error);
        }
    }

    private static void fail(PluginCall call, String error) {
        JSObject r = new JSObject();
        r.put("ok", false);
        r.put("error", error == null ? "unknown" : error);
        call.resolve(r);
    }
}
