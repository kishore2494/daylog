package io.github.kishore2494.dailypulse

import android.app.job.JobScheduler
import android.content.Context
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * "Write down what I say" with the real recognizer and the real English language file, on a device or emulator. The recording is
 * Kennedy's sentence of 1961 (public domain), put into the test's assets by the workflow "android build": once, and ten times with pauses.
 */
@RunWith(AndroidJUnit4::class)
class Build136Test {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context = ins.targetContext
    private val site = "https://kishore2494.github.io/daylog-models/"

    private fun fetch(u: String): ByteArray { for (n in 1..4) { try { return URL(u).openStream().use { it.readBytes() } } catch (e: java.io.IOException) { if (n == 4) throw e; Thread.sleep(3000L * n) } }; error("") }

    private fun file(name: String, o: JSONObject) {
        if (SpeechStore.key(ctx, name) != null) return
        val parts = o.getJSONArray("parts"); val z = java.io.ByteArrayOutputStream()
        for (i in 0 until parts.length()) z.write(fetch(site + o.getString("f") + "." + i))
        GZIPInputStream(z.toByteArray().inputStream()).use { a -> SpeechStore.model(ctx, name).outputStream().use { a.copyTo(it) } }
        SpeechStore.write(File(SpeechStore.dir(ctx, "m"), "$name.key"), "test")
    }

    private fun record(id: String, asset: String): File {
        val f = File(File(ctx.filesDir, RecorderService.DIR).apply { mkdirs() }, "$id.m4a")
        ins.context.assets.open(asset).use { a -> f.outputStream().use { a.copyTo(it) } }
        return f
    }

    private fun turnOn(code: String = "en") = SpeechStore.write(File(SpeechStore.dir(ctx, "."), "set.json"),
        JSONObject().put("on", true).put("langs", JSONArray("[[\"$code\",\"en-es-it-pt\"]]")).put("names", "Chennai").toString())

    private fun wait(id: String, sec: Int): JSONObject {
        val end = SystemClock.elapsedRealtime() + sec * 1000L
        while (SpeechStore.queued(ctx, id) && SystemClock.elapsedRealtime() < end) Thread.sleep(300)
        return SpeechStore.json(SpeechStore.words(ctx, id)) ?: error("nothing after $sec s; at " + SpeechStore.read(SpeechStore.at(ctx, id)))
    }

    private fun text(r: JSONObject): String {
        val s = StringBuilder(); val p = r.getJSONArray("pieces")
        for (i in 0 until p.length()) { val w = p.getJSONObject(i).getJSONArray("w"); for (k in 0 until w.length()) s.append(w.getJSONArray(k).getString(0)).append(' ') }
        return s.toString().lowercase().replace(Regex("[^a-z ]"), "")
    }

    @Before fun files() {
        SpeechStore.wipe(ctx)
        val j = JSONObject(String(fetch(site + "speech.json")))
        file("vad", j.getJSONObject("vad")); file("para", j.getJSONObject("para")); file("lid", j.getJSONObject("lid"))
        file("en-es-it-pt", j.getJSONObject("packs").getJSONObject("en-es-it-pt"))
    }

    @Test fun aRecordingBecomesWords_inTheProcessOfItsOwn() {
        assertTrue("the recognizer loads", SpeechEngine.ok())
        record("one", "jfk.m4a")
        SpeechStore.recorded(ctx, "one")
        assertNull("switched off: nothing happens", SpeechStore.next(ctx))
        turnOn()
        SpeechStore.recorded(ctx, "one")
        val r = wait("one", 120)
        println("WORDS one: x " + r.optDouble("x") + " · " + text(r))
        assertTrue(r.toString(), r.getBoolean("done"))
        assertTrue(text(r), text(r).contains("ask not what your country can do for you"))
        assertTrue(text(r), text(r).contains("what you can do for your country"))
        val pids = java.io.FileInputStream(ins.uiAutomation.executeShellCommand("ps -A -o NAME").fileDescriptor).use { String(it.readBytes()) }
        assertTrue("a process of its own", pids.contains(ctx.packageName + ":speech"))
    }

    @Test fun aLongOneGoesOnAsAJob_afterBeingKilledInTheMiddle() {
        val f = record("long", "long.m4a")
        turnOn()
        SpeechStore.recorded(ctx, "long")
        val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        assertNotNull("a job stands by", js.allPendingJobs.firstOrNull { it.id == 9701 })
        val end = SystemClock.elapsedRealtime() + 240_000
        while (SpeechStore.json(SpeechStore.words(ctx, "long")) == null && SystemClock.elapsedRealtime() < end) Thread.sleep(100)
        val before = SpeechStore.json(SpeechStore.words(ctx, "long"))!!
        android.os.Process.killProcess(speechPid())
        Thread.sleep(1500)
        assertTrue("it was in the middle", SpeechStore.queued(ctx, "long") && !before.optBoolean("done"))
        ins.uiAutomation.executeShellCommand("cmd jobscheduler run -f ${ctx.packageName} 9701").close()
        val r = wait("long", 300)
        println("WORDS long: x " + r.optDouble("x") + ", " + r.getJSONArray("pieces").length() + " pieces, " + before.getJSONArray("pieces").length() + " before the kill, " + f.length() + " bytes")
        assertTrue(r.toString(), r.getBoolean("done"))
        assertEquals("the first pieces were kept", before.getJSONArray("pieces").getJSONObject(0).toString(), r.getJSONArray("pieces").getJSONObject(0).toString())
        assertEquals("every sentence once: " + text(r), 10, Regex("ask not what your country can do").findAll(text(r)).count())
        var n = 0L; for (i in 0 until r.getJSONArray("pieces").length()) n += r.getJSONArray("pieces").getJSONObject(i).getLong("n")
        assertEquals("no sound lost or twice", r.getLong("n"), n)
    }

    @Test fun anotherLanguageInTheMiddle_beginsAgainInThatLanguage() {
        record("long", "long.m4a")
        turnOn("it")
        SpeechStore.recorded(ctx, "long")
        val end = SystemClock.elapsedRealtime() + 240_000
        while (SpeechStore.json(SpeechStore.words(ctx, "long")) == null && SystemClock.elapsedRealtime() < end) Thread.sleep(100)
        assertEquals("it", SpeechStore.json(SpeechStore.words(ctx, "long"))!!.getJSONArray("pieces").getJSONObject(0).getString("l"))
        assertTrue("it was in the middle", SpeechStore.queued(ctx, "long"))
        turnOn("en")
        val r = wait("long", 400); val p = r.getJSONArray("pieces")
        assertTrue(r.toString(), r.getBoolean("done"))
        for (i in 0 until p.length()) assertEquals("piece $i", "en", p.getJSONObject(i).getString("l"))
        assertEquals(text(r), 10, Regex("ask not what your country can do").findAll(text(r)).count())
    }

    private fun speechPid(): Int {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        return am.runningAppProcesses.first { it.processName.endsWith(":speech") }.pid
    }

    @Test fun twoLanguages_theRightOneIsPicked_andSwitchedOffNothingIsLeft() {
        record("two", "jfk.m4a")
        SpeechStore.write(File(SpeechStore.dir(ctx, "."), "set.json"), JSONObject().put("on", true).put("langs", JSONArray("[[\"it\",\"en-es-it-pt\"],[\"en\",\"en-es-it-pt\"]]")).put("names", "").toString())
        SpeechStore.recorded(ctx, "two")
        val r = wait("two", 180)
        assertEquals(r.toString(), "en", r.getJSONArray("pieces").getJSONObject(0).getString("l"))
        SpeechStore.wipe(ctx)
        assertEquals("nothing left", 0, listOf("m", "q", "w", "in").sumOf { SpeechStore.dir(ctx, it).listFiles()!!.size })
    }
}
