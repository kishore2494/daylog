package io.github.kishore2494.dailypulse;

import android.Manifest;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;

import androidx.core.content.ContextCompat;

import com.google.android.gms.common.ConnectionResult;
import com.google.android.gms.common.GoogleApiAvailability;
import com.google.android.gms.location.ActivityRecognition;
import com.google.android.gms.location.ActivityTransition;
import com.google.android.gms.location.ActivityTransitionEvent;
import com.google.android.gms.location.ActivityTransitionRequest;
import com.google.android.gms.location.ActivityTransitionResult;
import com.google.android.gms.tasks.Task;

import java.util.ArrayList;
import java.util.List;

/**
 * Noticed travel (build 135): Android's activity recognition tells this receiver when the person starts
 * or stops walking, running, cycling or riding in a vehicle, also while Daylog is closed. It writes the
 * moment into Daylog's own private storage and nothing else: no notification, no network, no location.
 *
 * On only after a tap in the app and Android's own "Physical activity" question (MovePlugin). Android
 * forgets the registration when the phone restarts or Play services are updated, so it is made again
 * by BootReceiver and whenever Daylog opens.
 */
public class MoveReceiver extends BroadcastReceiver {
    static final String ACTION = "io.github.kishore2494.dailypulse.MOVE", PREFS = "daylog_move", KEY_ON = "on", KEY_EVENTS = "ev";
    private static final int[] TYPES = { MoveCore.VEHICLE, MoveCore.BICYCLE, MoveCore.WALKING, MoveCore.RUNNING, MoveCore.STILL };

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    static boolean isOn(Context c) { return prefs(c).getBoolean(KEY_ON, false); }

    static boolean allowed(Context c) {
        return Build.VERSION.SDK_INT < 29
            || ContextCompat.checkSelfPermission(c, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean supported(Context c) {
        try { return GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(c) == ConnectionResult.SUCCESS; } catch (Throwable t) { return false; }
    }

    private static PendingIntent pending(Context c) {
        // Play services put the result into the intent, so it has to be mutable; it is explicit and only for this class.
        int f = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
        return PendingIntent.getBroadcast(c, 135, new Intent(c, MoveReceiver.class).setAction(ACTION), f);
    }

    /** Asks Android to tell us; the same request again only replaces the old one. */
    @SuppressWarnings("MissingPermission")   // callers look at allowed() first
    static Task<Void> register(Context c) {
        List<ActivityTransition> l = new ArrayList<>();
        for (int t : TYPES) for (int e : new int[] { ActivityTransition.ACTIVITY_TRANSITION_ENTER, ActivityTransition.ACTIVITY_TRANSITION_EXIT })
            l.add(new ActivityTransition.Builder().setActivityType(t).setActivityTransition(e).build());
        return ActivityRecognition.getClient(c).requestActivityTransitionUpdates(new ActivityTransitionRequest(l), pending(c));
    }

    @SuppressWarnings("MissingPermission")
    static Task<Void> unregister(Context c) { return ActivityRecognition.getClient(c).removeActivityTransitionUpdates(pending(c)); }

    /** After a restart, an update of Daylog, or when Daylog opens. `off`: the phone was off, so what went on before is over. */
    static void again(Context c, boolean off) {
        try {
            if (!isOn(c)) return;
            if (off) write(c, MoveCore.BREAK, true, System.currentTimeMillis());
            if (allowed(c)) register(c);
        } catch (Throwable ignored) {}
    }

    static synchronized void write(Context c, int type, boolean enter, long at) {
        SharedPreferences p = prefs(c);
        p.edit().putString(KEY_EVENTS, MoveCore.add(p.getString(KEY_EVENTS, ""), type, enter, at, System.currentTimeMillis())).commit();
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        try {
            if (intent == null || !ACTION.equals(intent.getAction()) || !isOn(ctx) || !ActivityTransitionResult.hasResult(intent)) return;
            ActivityTransitionResult r = ActivityTransitionResult.extractResult(intent);
            if (r == null) return;
            long now = System.currentTimeMillis(), up = SystemClock.elapsedRealtimeNanos();
            for (ActivityTransitionEvent e : r.getTransitionEvents()) {
                long at = now - Math.max(0L, (up - e.getElapsedRealTimeNanos()) / 1000000L);
                write(ctx, e.getActivityType(), e.getTransitionType() == ActivityTransition.ACTIVITY_TRANSITION_ENTER, at);
            }
        } catch (Throwable ignored) {}
    }
}
