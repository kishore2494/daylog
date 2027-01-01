package io.github.kishore2494.dailypulse

import android.content.Intent
import android.os.SystemClock
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionEvent
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** On a device or emulator with Play services and Health Connect (Android 14+). Run: gradlew connectedDebugAndroidTest */
@RunWith(AndroidJUnit4::class)
class Build135Test {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun grant(vararg p: String) = p.forEach {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(ctx.packageName, it)
    }

    @Before fun clean() { MoveReceiver.prefs(ctx).edit().clear().commit() }

    @Test fun playServicesTakeTheRequest_andTheReceiverWritesWhatTheySay() {
        grant("android.permission.ACTIVITY_RECOGNITION")
        assertTrue("allowed", MoveReceiver.allowed(ctx))
        assertTrue("Play services", MoveReceiver.supported(ctx))
        // a new emulator updates its Play services at once and drops connections while it does: the plugin tries again too
        var said: Throwable? = null
        for (n in 1..6) { try { Tasks.await(MoveReceiver.register(ctx), 30, TimeUnit.SECONDS); said = null; break } catch (t: Throwable) { said = t; Thread.sleep(10000) } }
        if (said != null) throw said

        val up = SystemClock.elapsedRealtimeNanos()
        fun ev(type: Int, enter: Boolean, minutesAgo: Long) = ActivityTransitionEvent(type,
            if (enter) ActivityTransition.ACTIVITY_TRANSITION_ENTER else ActivityTransition.ACTIVITY_TRANSITION_EXIT, up - minutesAgo * 60_000_000_000L)
        // the emulator may have been up for a few minutes only, so the walk is a short one
        val result = ActivityTransitionResult(listOf(ev(DetectedActivity.WALKING, true, 3), ev(DetectedActivity.WALKING, false, 1)))
        val i = Intent(ctx, MoveReceiver::class.java).setAction(MoveReceiver.ACTION)
        SafeParcelableSerializer.serializeToIntentExtra(result, i, "com.google.android.location.internal.EXTRA_ACTIVITY_TRANSITION_RESULT")

        MoveReceiver().onReceive(ctx, i)
        assertEquals("switched off: nothing is written", "", MoveReceiver.prefs(ctx).getString(MoveReceiver.KEY_EVENTS, ""))

        MoveReceiver.prefs(ctx).edit().putBoolean(MoveReceiver.KEY_ON, true).commit()
        ctx.sendBroadcast(i)
        var n = 0
        while (MoveReceiver.prefs(ctx).getString(MoveReceiver.KEY_EVENTS, "").isNullOrEmpty() && n++ < 50) Thread.sleep(200)
        val s = MoveCore.spans(MoveReceiver.prefs(ctx).getString(MoveReceiver.KEY_EVENTS, ""), 0, System.currentTimeMillis())
        assertEquals(1, s.size)
        assertEquals("walk", s[0].kind)
        assertEquals(120.0, (s[0].to - s[0].from) / 1000.0, 2.0)
        assertEquals(60.0, (System.currentTimeMillis() - s[0].to) / 1000.0, 20.0)
        Tasks.await(MoveReceiver.unregister(ctx), 30, TimeUnit.SECONDS)
    }

    @Test fun healthConnectNightAndWorkoutComeWithTheirTimes() {
        val H = "android.permission.health."
        grant(H + "READ_SLEEP", H + "WRITE_SLEEP", H + "READ_EXERCISE", H + "WRITE_EXERCISE")
        val zone = ZoneId.systemDefault()
        val d = LocalDate.now().minusDays(1)
        fun at(day: LocalDate, h: Int, m: Int) = day.atTime(h, m).atZone(zone).toInstant()
        val off = { t: java.time.Instant -> zone.rules.getOffset(t) }
        val a = at(d.minusDays(1), 22, 50); val b = at(d, 6, 35)
        val n1 = at(d, 14, 30); val n2 = at(d, 15, 10)
        val w1 = at(d, 17, 0); val w2 = at(d, 17, 45)
        runBlocking {
            val c = HealthConnectClient.getOrCreate(ctx)
            c.insertRecords(listOf(
                SleepSessionRecord(startTime = a, startZoneOffset = off(a), endTime = b, endZoneOffset = off(b), metadata = Metadata.manualEntry(),
                    stages = listOf(SleepSessionRecord.Stage(a, b, SleepSessionRecord.STAGE_TYPE_LIGHT))),
                SleepSessionRecord(startTime = n1, startZoneOffset = off(n1), endTime = n2, endZoneOffset = off(n2), metadata = Metadata.manualEntry()),
                ExerciseSessionRecord(startTime = w1, startZoneOffset = off(w1), endTime = w2, endZoneOffset = off(w2), metadata = Metadata.manualEntry(),
                    exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_YOGA)))
        }
        fun read(day: LocalDate): Map<String, Any?> {
            val l = CountDownLatch(1); var r: Map<String, Any?> = emptyMap()
            HealthReader.day(ctx, day.toString(), false) { r = it; l.countDown() }
            assertTrue(l.await(40, TimeUnit.SECONDS)); return r
        }
        val r = read(d)
        assertEquals(JSONArray("[[${a.toEpochMilli()},${b.toEpochMilli()}],[${n1.toEpochMilli()},${n2.toEpochMilli()}]]").toString(), r["sleepSessions"].toString())
        assertEquals(JSONArray("[[\"yoga\",${w1.toEpochMilli()},${w2.toEpochMilli()}]]").toString(), r["exerciseSessions"].toString())
        val before = read(d.minusDays(3))
        assertNull(before["sleepSessions"]); assertNull(before["exerciseSessions"])
    }
}
