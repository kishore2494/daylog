package io.github.kishore2494.dailypulse;

import android.accounts.Account;
import android.app.Activity;
import android.os.Handler;
import android.os.Looper;

import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.ClearTokenRequest;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.CommonStatusCodes;
import com.google.android.gms.common.api.Scope;

import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * DriveAuth: the Google pass for "Google Drive sync". Build 134.
 *
 * Google does not allow its sign-in page inside a WebView, so the Play app asks Google Play services
 * instead. This class only fetches the pass (an access token). Every request to Drive is made by the
 * web app (drive.js), straight from the phone to Google: there is no Daylog server.
 *
 * One permission, never more: drive.file, i.e. only the files Daylog itself made.
 *
 *   token({interactive, account?}) -> {token, expiresIn}
 *       interactive false: never shows anything. Google answers silently once the person has allowed it.
 *       interactive true:  may show Google's account list and consent screen. `account` (an email) skips
 *                          the list; without it the person always chooses, also when an account was used before.
 *   clear({token})  -> {}   forgets a pass that Google's servers refused, so the next token() is a fresh one.
 *                          Always answers: an old Play services (seen on 23.18) never replies to this, so after
 *                          CLEAR_WAIT the call is let go. It also keeps retrying such a call inside, every 5 s, so
 *                          after one silence it is not asked again until the app restarts.
 *
 * expiresIn is deliberately short. Play services hands out a pass from its own cache and does not say
 * how old it is (AuthorizationResult has no expiry), so the web side asks again every few minutes. That
 * is a local call, and Play services renews the pass by itself when it runs out.
 *
 * token() rejects with one of these codes, which drive.js turns into words:
 *   closed    the person closed Google's screen
 *   denied    Google's screen finished, but without the Drive permission
 *   tap       silent call, and Google needs the person (first time, or permission taken back)
 *   offline   no connection
 *   account   the account asked for is not on this phone any more
 *   setup     Google does not know this build (no Android client for its package name + certificate)
 *   noplay    no usable Google Play services
 *   signin    anything else; the message has Google's own code and text
 * The pass itself is never written to a log.
 */
@CapacitorPlugin(name = "DriveAuth")
public class DriveAuthPlugin extends Plugin {

    private static final String DRIVE_FILE = "https://www.googleapis.com/auth/drive.file";
    private static final int EXPIRES_IN = 300;   // seconds; see the class comment
    private static final long CLEAR_WAIT = 4000;
    private static volatile boolean clearDeaf = false;

    private ActivityResultLauncher<IntentSenderRequest> screen;
    private PluginCall waiting;   // the call whose Google screen is open. Main thread only.

    @Override
    public void load() {
        screen = bridge.registerForActivityResult(new ActivityResultContracts.StartIntentSenderForResult(), this::onScreenClosed);
    }

    @PluginMethod
    public void token(PluginCall call) {
        final boolean interactive = Boolean.TRUE.equals(call.getBoolean("interactive", false));
        final String email = call.getString("account", "");
        final Activity activity = getActivity();
        if (activity == null || activity.isFinishing()) { call.reject("no activity", interactive ? "signin" : "tap"); return; }
        try {
            AuthorizationRequest.Builder b = AuthorizationRequest.builder()
                .setRequestedScopes(Collections.singletonList(new Scope(DRIVE_FILE)));
            if (email != null && !email.isEmpty()) b.setAccount(new Account(email, "com.google"));
            else if (interactive) b.setPrompt(AuthorizationRequest.Prompt.SELECT_ACCOUNT);
            Identity.getAuthorizationClient(activity).authorize(b.build())
                .addOnSuccessListener(r -> {
                    if (!r.hasResolution()) { answer(call, r); return; }
                    if (!interactive) { call.reject("Google needs the person", "tap"); return; }
                    if (activity.isFinishing() || activity.isDestroyed() || r.getPendingIntent() == null) { call.reject("no screen", "signin"); return; }
                    // A call still waiting here lost its screen (nothing can be tapped behind one): let it go.
                    if (waiting != null) waiting.reject("replaced", "closed");
                    waiting = call;
                    try {
                        screen.launch(new IntentSenderRequest.Builder(r.getPendingIntent().getIntentSender()).build());
                    } catch (Exception e) {
                        waiting = null;
                        refuse(call, e);
                    }
                })
                .addOnFailureListener(e -> {
                    // "Cancelled" before any screen was up is not the person: for a named account Play services means
                    // that it is not on this phone ("16: Cannot find a matching credential", seen on a real one).
                    if (e instanceof ApiException && ((ApiException) e).getStatusCode() == CommonStatusCodes.CANCELED)
                        call.reject(String.valueOf(e.getMessage()), email != null && !email.isEmpty() ? "account" : interactive ? "signin" : "tap");
                    else refuse(call, e);
                });
        } catch (Exception e) {
            refuse(call, e);
        }
    }

    private void onScreenClosed(ActivityResult result) {
        final PluginCall call = waiting;
        waiting = null;
        if (call == null) return;   // the app was restarted behind Google's screen: the person taps again
        if (result.getData() == null) { call.reject("closed", "closed"); return; }
        try {
            answer(call, Identity.getAuthorizationClient(getActivity()).getAuthorizationResultFromIntent(result.getData()));
        } catch (Exception e) {
            refuse(call, e);
        }
    }

    @PluginMethod
    public void clear(PluginCall call) {
        final String token = call.getString("token", "");
        final Activity activity = getActivity();
        if (token == null || token.isEmpty() || activity == null || clearDeaf) { call.resolve(); return; }
        try {
            // Answered either way: a pass that could not be forgotten only means one more refused request.
            final AtomicBoolean done = new AtomicBoolean();
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (done.compareAndSet(false, true)) { clearDeaf = true; call.resolve(); }
            }, CLEAR_WAIT);
            Identity.getAuthorizationClient(activity).clearToken(ClearTokenRequest.builder().setToken(token).build())
                .addOnCompleteListener(t -> { clearDeaf = false; if (done.compareAndSet(false, true)) call.resolve(); });
        } catch (Exception e) {
            call.resolve();
        }
    }

    private static void answer(PluginCall call, AuthorizationResult r) {
        final String token = r.getAccessToken();
        if (token == null || token.isEmpty()) { call.reject("no pass in the answer", "signin"); return; }
        // The person can untick the permission on Google's screen and still finish it.
        if (r.getGrantedScopes() == null || !r.getGrantedScopes().contains(DRIVE_FILE)) { call.reject("no Drive permission", "denied"); return; }
        JSObject o = new JSObject();
        o.put("token", token);
        o.put("expiresIn", EXPIRES_IN);
        call.resolve(o);
    }

    private static void refuse(PluginCall call, Exception e) {
        String code = "signin";
        final String text = String.valueOf(e.getMessage());
        if (e instanceof ApiException) {
            switch (((ApiException) e).getStatusCode()) {
                case CommonStatusCodes.CANCELED: code = "closed"; break;
                case CommonStatusCodes.NETWORK_ERROR:
                case CommonStatusCodes.TIMEOUT: code = "offline"; break;
                case CommonStatusCodes.INVALID_ACCOUNT: code = "account"; break;
                case CommonStatusCodes.SIGN_IN_REQUIRED:
                case CommonStatusCodes.RESOLUTION_REQUIRED: code = "tap"; break;
                case CommonStatusCodes.DEVELOPER_ERROR: code = "setup"; break;
                case CommonStatusCodes.API_NOT_CONNECTED: code = "noplay"; break;
                default: break;
            }
        }
        // Seen from Google with other status codes too, always with this text.
        if (text.contains("Developer console") || text.contains("UNREGISTERED_ON_API_CONSOLE")) code = "setup";
        call.reject(text, code);
    }
}
