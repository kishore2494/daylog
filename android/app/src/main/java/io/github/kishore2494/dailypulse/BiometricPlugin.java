package io.github.kishore2494.dailypulse;

import android.app.Activity;
import android.os.Build;
import android.os.SystemClock;
import android.view.WindowManager;

import androidx.annotation.NonNull;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.FragmentActivity;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * DaylogBiometric: fingerprint or face unlock for the App lock. Build 124 (fingerprint), build 126
 * (face too, 2026-12-08).
 *
 * The App lock itself (the PIN, the recovery code, when to ask) lives in the web app (app.js,
 * "App lock"). This class only answers two questions: can this phone check a fingerprint or a
 * face, and did the person just pass one. A pass makes the web app take the lock screen down;
 * anything else leaves the PIN keypad, which is always there behind the prompt. The PIN is never
 * replaced: the prompt's own button is "Use PIN", and the phone's screen-lock PIN/pattern is
 * NOT accepted (no DEVICE_CREDENTIAL), because that would let the phone's code open Daylog.
 *
 * Strength: BIOMETRIC_STRONG | BIOMETRIC_WEAK, i.e. any Class 2 or Class 3 biometric the phone
 * has enrolled. Most Android face unlock is Class 2 (a camera); fingerprint sensors are Class 3.
 * Android picks which one the prompt uses (on a phone with both, either works). Build 124 took
 * Class 3 only when the phone had it, so a phone with a fingerprint AND face unlock never offered
 * the face. The lock is a privacy screen, not encryption (no CryptoObject), and Class 2 is what
 * the phone already accepts for its own lock screen. isAvailable and authenticate ask Android
 * about the same ALLOWED set, so the switch never shows for something the prompt then refuses.
 *
 * No method ever rejects: every outcome resolves, {ok:false, reason} included, so the web side
 * never throws and the lock screen can never be left waiting on a promise.
 *   isAvailable()                   -> {available, enrolled, strong, reason}
 *   shield({on})                    -> {}  (the App lock is on: no picture of the diary in Android's recent apps)
 *   authenticate({title, subtitle}) -> {ok:true} | {ok:false, reason, ms?}  (ms: how long the prompt was up)
 * reason: canceled, use-pin, timeout, lockout, lockout-permanent, none-enrolled, no-hardware,
 *         unavailable, security-update, unsupported, not-ready, busy, error.
 * The USE_BIOMETRIC permission comes from androidx.biometric's own manifest (merged).
 */
@CapacitorPlugin(name = "DaylogBiometric")
public class BiometricPlugin extends Plugin {

    private static final int STRONG = BiometricManager.Authenticators.BIOMETRIC_STRONG;
    private static final int WEAK = BiometricManager.Authenticators.BIOMETRIC_WEAK;
    /* Build 126: fingerprint OR face. One set, asked in isAvailable AND used by the prompt. */
    private static final int ALLOWED = STRONG | WEAK;
    /* A prompt that has not answered for this long is treated as lost (one that never showed),
       so a new call replaces it instead of being refused as busy forever. */
    private static final long STALE_MS = 30000;

    private PluginCall pending;          // the open prompt's call, or null
    private AtomicBoolean pendingDone;   // …and whether it has been answered
    private long pendingAt;

    @PluginMethod
    public void isAvailable(PluginCall call) {
        JSObject r = new JSObject();
        try {
            BiometricManager bm = BiometricManager.from(getContext());
            int st = bm.canAuthenticate(ALLOWED);
            int s = bm.canAuthenticate(STRONG);
            boolean ok = st == BiometricManager.BIOMETRIC_SUCCESS;
            int code = ok ? BiometricManager.BIOMETRIC_SUCCESS : notEnrolled(st, s) ? BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED : st;
            r.put("available", ok || code == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED);
            r.put("enrolled", ok);
            r.put("strong", s == BiometricManager.BIOMETRIC_SUCCESS);   // a Class 3 biometric is enrolled (information only)
            r.put("reason", ok ? "" : reasonOf(code));
        } catch (Exception e) {
            r.put("available", false);
            r.put("enrolled", false);
            r.put("strong", false);
            r.put("reason", "error");
        }
        call.resolve(r);
    }

    @PluginMethod
    public void authenticate(PluginCall call) {
        final String title = call.getString("title", "Unlock Daylog");
        final String subtitle = call.getString("subtitle", "");
        final AtomicBoolean done = new AtomicBoolean(false);
        synchronized (this) {
            if (pending != null && !pendingDone.get()) {
                if (SystemClock.elapsedRealtime() - pendingAt < STALE_MS) { answer(call, done, false, "busy", -1); return; }
                answer(pending, pendingDone, false, "canceled", -1);
            }
            pending = call; pendingDone = done; pendingAt = SystemClock.elapsedRealtime();
        }
        final Activity a = getActivity();
        if (a == null) { answer(call, done, false, "not-ready", -1); return; }
        a.runOnUiThread(() -> show(a, call, done, title, subtitle));
    }

    private void show(Activity a, PluginCall call, AtomicBoolean done, String title, String subtitle) {
        try {
            if (!(a instanceof FragmentActivity) || a.isFinishing() || a.isDestroyed()) { answer(call, done, false, "not-ready", -1); return; }
            FragmentActivity fa = (FragmentActivity) a;
            // After onSaveInstanceState androidx logs an error and shows nothing, with no callback.
            if (fa.getSupportFragmentManager().isStateSaved()) { answer(call, done, false, "not-ready", -1); return; }
            BiometricManager bm = BiometricManager.from(fa);
            int st = bm.canAuthenticate(ALLOWED);
            if (st != BiometricManager.BIOMETRIC_SUCCESS) {
                int s = bm.canAuthenticate(STRONG);
                answer(call, done, false, reasonOf(notEnrolled(st, s) ? BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED : st), -1);
                return;
            }
            BiometricPrompt.PromptInfo.Builder b = new BiometricPrompt.PromptInfo.Builder()
                .setTitle(title == null || title.isEmpty() ? "Unlock Daylog" : title)
                .setNegativeButtonText("Use PIN")
                .setAllowedAuthenticators(ALLOWED)
                .setConfirmationRequired(false);
            if (subtitle != null && !subtitle.isEmpty()) b.setSubtitle(subtitle);
            final long[] shownAt = { 0 };
            BiometricPrompt prompt = new BiometricPrompt(fa, ContextCompat.getMainExecutor(fa),
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
                        answer(call, done, true, null, -1);
                    }
                    /* `ms`: how long the prompt was up. The web side retries an automatic prompt once
                       when it closed faster than a person can react: Android evicts the prompt when
                       another window (a permission ask) comes up over Daylog right after launch.
                       Measured here because the page's own clock is late while it is still loading. */
                    @Override
                    public void onAuthenticationError(int code, @NonNull CharSequence msg) {
                        answer(call, done, false, reasonOf(code), SystemClock.elapsedRealtime() - shownAt[0]);
                    }
                    // onAuthenticationFailed (a finger it does not know): the prompt stays open and says so.
                });
            shownAt[0] = SystemClock.elapsedRealtime();
            prompt.authenticate(b.build());
        } catch (Exception e) {
            answer(call, done, false, "error", -1);
        }
    }

    @Override
    protected void handleOnDestroy() {
        synchronized (this) { if (pending != null) answer(pending, pendingDone, false, "canceled", -1); }
        super.handleOnDestroy();
    }

    private static boolean notEnrolled(int s, int w) {
        return s == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED || w == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED;
    }

    /* BiometricManager statuses and BiometricPrompt errors share their numbers. */
    private static String reasonOf(int code) {
        switch (code) {
            case BiometricPrompt.ERROR_CANCELED:
            case BiometricPrompt.ERROR_USER_CANCELED: return "canceled";
            case BiometricPrompt.ERROR_NEGATIVE_BUTTON: return "use-pin";
            case BiometricPrompt.ERROR_TIMEOUT: return "timeout";
            case BiometricPrompt.ERROR_LOCKOUT: return "lockout";
            case BiometricPrompt.ERROR_LOCKOUT_PERMANENT: return "lockout-permanent";
            case BiometricPrompt.ERROR_NO_BIOMETRICS: return "none-enrolled";
            case BiometricPrompt.ERROR_HW_NOT_PRESENT: return "no-hardware";
            case BiometricPrompt.ERROR_HW_UNAVAILABLE: return "unavailable";
            case BiometricPrompt.ERROR_SECURITY_UPDATE_REQUIRED: return "security-update";
            case BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED: return "unsupported";
            default: return "error";
        }
    }

    /* With the App lock on, the list of recent apps shows no picture of the diary. Kept here as well, so that it holds from the
       first moment of the next start, before the pages have loaded. Android 13 can leave the picture out by itself; before
       that the window is marked secure only while it is being left, so the person can still take screenshots. */
    private static final String PREFS = "daylog_lock", HIDE = "hide_in_recents";

    @PluginMethod
    public void shield(PluginCall call) {
        final Activity a = getActivity();
        if (a != null) {
            a.getSharedPreferences(PREFS, 0).edit().putBoolean(HIDE, Boolean.TRUE.equals(call.getBoolean("on", false))).apply();
            a.runOnUiThread(() -> shield(a, false));
        }
        call.resolve();
    }

    static void shield(Activity a, boolean leaving) {
        try {
            boolean on = a.getSharedPreferences(PREFS, 0).getBoolean(HIDE, false);
            if (Build.VERSION.SDK_INT >= 33) a.setRecentsScreenshotEnabled(!on);
            else if (on && leaving) a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            else a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        } catch (Exception ignored) {}
    }

    /* Each call is answered exactly once, whatever path gets there first. */
    private void answer(PluginCall call, AtomicBoolean done, boolean ok, String reason, long ms) {
        if (call == null || done == null || !done.compareAndSet(false, true)) return;
        synchronized (this) { if (pending == call) { pending = null; pendingDone = null; } }
        JSObject r = new JSObject();
        r.put("ok", ok);
        if (!ok) r.put("reason", reason == null ? "error" : reason);
        if (!ok && ms >= 0) r.put("ms", ms);
        call.resolve(r);
    }
}
