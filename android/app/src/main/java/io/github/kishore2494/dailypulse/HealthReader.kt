package io.github.kishore2494.dailypulse

import android.content.Context
import android.content.Intent
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.aggregate.AggregationResult
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyTemperatureRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.reflect.KClass

/**
 * Health Connect reader.
 *
 * EVERY Health Connect import in this project lives in this one file, and the Java side only
 * touches it behind a `Build.VERSION.SDK_INT >= 26` check. JVM class loading is lazy, so on
 * Android 7 (API 24-25) this class is never loaded and its missing dependencies can never
 * throw — which is why the app can keep minSdk 24 while the HC library demands 26.
 *
 * Read-only, and every metric is independently optional: whatever the user has not granted
 * simply comes back null, and the web layer already renders nulls as "no data".
 *
 * Build 127 ("band data"): a second, separate permission set for what a fitness band or ring
 * writes — resting heart rate, HRV (RMSSD), blood oxygen, breathing rate, skin temperature,
 * active calories and VO2 max. It is requested ONLY when the person turns on Band data in
 * Settings ▸ Auto-tracking (requestBandPermissions), never with the original six, so nobody
 * who updates gets a bigger permission sheet than before. Sleep stages need no new permission:
 * they are part of the SleepSessionRecord that READ_SLEEP already covers.
 *
 * Build 131: body temperature (BodyTemperatureRecord), for bands such as the Pebble Qore that
 * write it instead of skin temperature, and an estimated resting heart rate worked out from the
 * plain heart-rate readings (READ_HEART_RATE, one of the original six) on days when no band app
 * wrote a resting heart rate of its own. The estimate comes back as restingHeartRate with
 * restingHeartRateEst = true, so the web layer can label it. Also the other common things a
 * watch, band or smart scale writes: weight, body fat, blood pressure and floors climbed. Nothing
 * here is tied to one brand: every type is read from whichever app wrote it, and a type no
 * device writes simply stays empty.
 */
object HealthReader {

    /** The original read permissions (builds ≤ 126). Requested as a set; partial grants are fine. */
    private val PERMS: Set<String> = setOf(
        HealthPermission.getReadPermission(StepsRecord::class),
        HealthPermission.getReadPermission(DistanceRecord::class),
        HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class),
        HealthPermission.getReadPermission(SleepSessionRecord::class),
        HealthPermission.getReadPermission(ExerciseSessionRecord::class),
        HealthPermission.getReadPermission(HeartRateRecord::class),
    )

    /**
     * Build 127: what a band writes, key → record type. The keys are what the web layer sees in
     * bandPermissionState(). Skin temperature exists only where Health Connect supports it
     * (FEATURE_SKIN_TEMPERATURE: Android 15+, or a new enough Health Connect app); elsewhere it is
     * left out of the request and of the list, rather than asked for and silently ignored.
     */
    private val BAND: List<Pair<String, KClass<out Record>>> = listOf(
        "restingHeartRate" to RestingHeartRateRecord::class,
        "hrv" to HeartRateVariabilityRmssdRecord::class,
        "spo2" to OxygenSaturationRecord::class,
        "respiratoryRate" to RespiratoryRateRecord::class,
        "skinTemp" to SkinTemperatureRecord::class,
        "bodyTemp" to BodyTemperatureRecord::class,
        "activeCalories" to ActiveCaloriesBurnedRecord::class,
        "vo2Max" to Vo2MaxRecord::class,
        "weight" to WeightRecord::class,
        "bodyFat" to BodyFatRecord::class,
        "bloodPressure" to BloodPressureRecord::class,
        "floors" to FloorsClimbedRecord::class,
    )

    private fun perm(k: KClass<out Record>): String = HealthPermission.getReadPermission(k)

    /** null when Health Connect is unavailable (not installed / too old / unsupported). */
    private fun client(ctx: Context): HealthConnectClient? =
        try {
            if (HealthConnectClient.getSdkStatus(ctx) == HealthConnectClient.SDK_AVAILABLE)
                HealthConnectClient.getOrCreate(ctx) else null
        } catch (t: Throwable) { null }

    private fun skinTempSupported(c: HealthConnectClient?): Boolean =
        try {
            c != null && c.features.getFeatureStatus(HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE) ==
                HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
        } catch (t: Throwable) { false }

    /** The band types this phone's Health Connect can hand over. */
    private fun bandTypes(c: HealthConnectClient?): List<Pair<String, KClass<out Record>>> =
        BAND.filter { it.first != "skinTemp" || skinTempSupported(c) }

    @JvmStatic
    fun status(ctx: Context): Map<String, Any> {
        val sdk = try { HealthConnectClient.getSdkStatus(ctx) } catch (t: Throwable) { -1 }
        return mapOf(
            "available" to (sdk == HealthConnectClient.SDK_AVAILABLE),
            "needsUpdate" to (sdk == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED),
            "sdkStatus" to sdk
        )
    }

    /** Intent that opens Health Connect's own permission sheet for the original six. */
    @JvmStatic
    fun permissionIntent(ctx: Context): Intent =
        PermissionController.createRequestPermissionResultContract()
            .createIntent(ctx, PERMS)

    /** Build 127: the same sheet, for the band types only (Settings ▸ Auto-tracking ▸ Band data). */
    @JvmStatic
    fun bandPermissionIntent(ctx: Context): Intent =
        PermissionController.createRequestPermissionResultContract()
            .createIntent(ctx, bandTypes(client(ctx)).map { perm(it.second) }.toSet())

    /** Which of our permissions are already granted. */
    @JvmStatic
    fun grantedCount(ctx: Context, cb: (Int, Int) -> Unit) {
        val c = client(ctx) ?: return cb(0, PERMS.size)
        CoroutineScope(Dispatchers.IO).launch {
            val n = try { c.permissionController.getGrantedPermissions()
                .count { PERMS.contains(it) } } catch (t: Throwable) { 0 }
            cb(n, PERMS.size)
        }
    }

    /**
     * Build 127: which band types this phone offers ([supported]) and which the person allowed
     * ([granted]), by key. Plus whether sleep is allowed, because sleep stages ride on it.
     */
    @JvmStatic
    fun bandState(ctx: Context, cb: (List<String>, List<String>, Boolean) -> Unit) {
        val c = client(ctx) ?: return cb(emptyList(), emptyList(), false)
        CoroutineScope(Dispatchers.IO).launch {
            val types = bandTypes(c)
            val g = try { c.permissionController.getGrantedPermissions() } catch (t: Throwable) { emptySet() }
            cb(types.map { it.first }, types.filter { g.contains(perm(it.second)) }.map { it.first },
                g.contains(perm(SleepSessionRecord::class)))
        }
    }

    /**
     * Today's aggregates. Each metric is fetched independently so one missing permission
     * cannot wipe out the rest — the old single-try version would have returned nothing at all.
     * Values are handed back as a map of nullable numbers; absent = null, never 0, because
     * "no data" and "zero steps" mean very different things to the insight engine.
     */
    @JvmStatic
    fun today(ctx: Context, cb: (Map<String, Any?>) -> Unit) {
        val c = client(ctx)
        if (c == null) { cb(emptyMetrics()); return }

        CoroutineScope(Dispatchers.IO).launch {
            val start = LocalDate.now().atStartOfDay()
            val range = TimeRangeFilter.between(start, LocalDateTime.now())
            val out = HashMap<String, Any?>(emptyMetrics())

            suspend fun <T> one(key: String, block: suspend () -> T?) {
                try { block()?.let { out[key] = it } } catch (t: Throwable) { /* not granted */ }
            }

            one("steps") {
                agg(c, setOf(StepsRecord.COUNT_TOTAL), range)?.get(StepsRecord.COUNT_TOTAL)?.toInt()
            }
            one("distanceMeters") {
                agg(c, setOf(DistanceRecord.DISTANCE_TOTAL), range)
                    ?.get(DistanceRecord.DISTANCE_TOTAL)?.inMeters?.toInt()
            }
            one("caloriesKcal") {
                agg(c, setOf(TotalCaloriesBurnedRecord.ENERGY_TOTAL), range)
                    ?.get(TotalCaloriesBurnedRecord.ENERGY_TOTAL)?.inKilocalories?.toInt()
            }
            one("exerciseMinutes") {
                agg(c, setOf(ExerciseSessionRecord.EXERCISE_DURATION_TOTAL), range)
                    ?.get(ExerciseSessionRecord.EXERCISE_DURATION_TOTAL)?.toMinutes()?.toInt()
            }
            one("heartRateAvg") {
                agg(c, setOf(HeartRateRecord.BPM_AVG), range)?.get(HeartRateRecord.BPM_AVG)?.toInt()
            }
            // Sleep belongs to the night that ENDS today, not to today's calendar window —
            // reading midnight→now would miss the whole night. Look back 18h from now.
            one("sleepMinutes") {
                val night = TimeRangeFilter.between(
                    LocalDateTime.now().minusHours(18), LocalDateTime.now())
                agg(c, setOf(SleepSessionRecord.SLEEP_DURATION_TOTAL), night)
                    ?.get(SleepSessionRecord.SLEEP_DURATION_TOTAL)?.toMinutes()?.toInt()
            }
            cb(out)
        }
    }

    /**
     * One calendar day's aggregates, for any day (today runs to now). Daylog used to read only
     * "today so far" at the moment it synced, so a day last synced at 6 pm kept its 6 pm steps
     * and calories for ever. Finished days are now re-read in full.
     * Sleep belongs to the night that ENDS on [date]: 18:00 the evening before → 14:00.
     *
     * Build 127: sleep stages for that night whenever sleep is allowed, and — only when [band]
     * is true (the web passes its Band data switch) and the type is allowed — the band metrics.
     * Night-time readings (HRV, blood oxygen, breathing rate, skin temperature) come from the
     * same night window as sleep, falling back to the calendar day for a band that writes them
     * in the daytime. Resting heart rate, active calories and VO2 max use the calendar day.
     */
    @JvmStatic
    fun day(ctx: Context, date: String, band: Boolean, cb: (Map<String, Any?>) -> Unit) {
        val c = client(ctx)
        if (c == null) { cb(emptyMetrics()); return }
        CoroutineScope(Dispatchers.IO).launch {
            val d = try { LocalDate.parse(date) } catch (t: Throwable) { LocalDate.now() }
            val now = LocalDateTime.now()
            val start = d.atStartOfDay()
            var end = d.plusDays(1).atStartOfDay()
            if (end.isAfter(now)) end = now
            val out = HashMap<String, Any?>(emptyMetrics())
            if (!start.isBefore(end)) { cb(out); return@launch }
            val range = TimeRangeFilter.between(start, end)
            suspend fun <T> one(key: String, block: suspend () -> T?) {
                try { block()?.let { out[key] = it } } catch (t: Throwable) { /* not granted */ }
            }
            one("steps") { agg(c, setOf(StepsRecord.COUNT_TOTAL), range)?.get(StepsRecord.COUNT_TOTAL)?.toInt() }
            one("distanceMeters") { agg(c, setOf(DistanceRecord.DISTANCE_TOTAL), range)?.get(DistanceRecord.DISTANCE_TOTAL)?.inMeters?.toInt() }
            one("caloriesKcal") { agg(c, setOf(TotalCaloriesBurnedRecord.ENERGY_TOTAL), range)?.get(TotalCaloriesBurnedRecord.ENERGY_TOTAL)?.inKilocalories?.toInt() }
            one("exerciseMinutes") { agg(c, setOf(ExerciseSessionRecord.EXERCISE_DURATION_TOTAL), range)?.get(ExerciseSessionRecord.EXERCISE_DURATION_TOTAL)?.toMinutes()?.toInt() }
            one("heartRateAvg") { agg(c, setOf(HeartRateRecord.BPM_AVG), range)?.get(HeartRateRecord.BPM_AVG)?.toInt() }
            var nEnd = d.atTime(14, 0)
            if (nEnd.isAfter(now)) nEnd = now
            val nStart = d.minusDays(1).atTime(18, 0)
            val night = if (nStart.isBefore(nEnd)) TimeRangeFilter.between(nStart, nEnd) else null
            one("sleepMinutes") {
                if (night == null) null
                else agg(c, setOf(SleepSessionRecord.SLEEP_DURATION_TOTAL), night)
                    ?.get(SleepSessionRecord.SLEEP_DURATION_TOTAL)?.toMinutes()?.toInt()
            }

            // Which types are allowed, asked once: reading one that is not throws, and a sync
            // reads three days, so skipping them up front saves dozens of failing calls.
            val granted: Set<String> = try { c.permissionController.getGrantedPermissions() } catch (t: Throwable) { emptySet() }
            fun has(k: KClass<out Record>) = granted.contains(perm(k))

            // Build 135: when, not only how long, for the Time screen that fills itself in (auto.js)
            if (has(SleepSessionRecord::class)) one("sleepSessions") { sleepSpans(c, d, now) }
            if (has(ExerciseSessionRecord::class)) one("exerciseSessions") { workouts(c, range) }

            if (night != null && has(SleepSessionRecord::class)) {
                try {
                    val zone = ZoneId.systemDefault()
                    stageTotals(c, night, nStart.atZone(zone).toInstant(), nEnd.atZone(zone).toInstant())
                        ?.let { out.putAll(it) }
                } catch (t: Throwable) { /* no stages */ }
            }

            if (band) {
                if (has(RestingHeartRateRecord::class)) one("restingHeartRate") {
                    agg(c, setOf(RestingHeartRateRecord.BPM_AVG), range)?.get(RestingHeartRateRecord.BPM_AVG)?.toInt()
                }
                if (has(HeartRateVariabilityRmssdRecord::class)) one("hrvRmssdMs") {
                    avgOf(c, HeartRateVariabilityRmssdRecord::class, night, range) { it.heartRateVariabilityMillis }?.let { r1(it) }
                }
                if (has(OxygenSaturationRecord::class)) one("spo2Pct") {
                    avgOf(c, OxygenSaturationRecord::class, night, range) { it.percentage.value }?.let { r1(it) }
                }
                if (has(RespiratoryRateRecord::class)) one("respiratoryRate") {
                    avgOf(c, RespiratoryRateRecord::class, night, range) { it.rate }?.let { r1(it) }
                }
                if (has(SkinTemperatureRecord::class)) one("skinTempDeltaC") {
                    skinDelta(c, night, range)?.let { Math.round(it * 100) / 100.0 }
                }
                if (has(BodyTemperatureRecord::class)) one("bodyTempC") {
                    avgOf(c, BodyTemperatureRecord::class, night, range) { it.temperature.inCelsius }
                        ?.takeIf { it in 30.0..43.0 }?.let { Math.round(it * 100) / 100.0 }
                }
                // Smart scale / watch: the day's last weight and body fat, the day's average blood pressure.
                if (has(WeightRecord::class)) one("weightKg") {
                    readAll(c, WeightRecord::class, range).maxByOrNull { it.time }?.weight?.inKilograms
                        ?.takeIf { it in 2.0..400.0 }?.let { r1(it) }
                }
                if (has(BodyFatRecord::class)) one("bodyFatPct") {
                    readAll(c, BodyFatRecord::class, range).maxByOrNull { it.time }?.percentage?.value
                        ?.takeIf { it in 1.0..80.0 }?.let { r1(it) }
                }
                if (has(BloodPressureRecord::class)) {
                    try {
                        val bp = readAll(c, BloodPressureRecord::class, range)
                            .map { it.systolic.inMillimetersOfMercury to it.diastolic.inMillimetersOfMercury }
                            .filter { it.first in 60.0..260.0 && it.second in 30.0..160.0 }
                        if (bp.isNotEmpty()) {
                            out["bpSys"] = Math.round(bp.map { it.first }.average()).toInt()
                            out["bpDia"] = Math.round(bp.map { it.second }.average()).toInt()
                        }
                    } catch (t: Throwable) { /* not granted */ }
                }
                if (has(FloorsClimbedRecord::class)) one("floors") {
                    agg(c, setOf(FloorsClimbedRecord.FLOORS_CLIMBED_TOTAL), range)
                        ?.get(FloorsClimbedRecord.FLOORS_CLIMBED_TOTAL)?.let { Math.round(it).toInt() }
                }
                // No resting heart rate written by any app: estimate it from the heart-rate readings.
                if (out["restingHeartRate"] == null && has(HeartRateRecord::class)) {
                    try {
                        restingFromSamples(c, night, range)?.let {
                            out["restingHeartRate"] = it
                            out["restingHeartRateEst"] = true
                        }
                    } catch (t: Throwable) { /* no estimate */ }
                }
                if (has(ActiveCaloriesBurnedRecord::class)) one("activeCaloriesKcal") {
                    agg(c, setOf(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL), range)
                        ?.get(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL)?.inKilocalories?.toInt()
                }
                if (has(Vo2MaxRecord::class)) one("vo2Max") {
                    readAll(c, Vo2MaxRecord::class, range).maxByOrNull { it.time }
                        ?.vo2MillilitersPerMinuteKilogram?.let { r1(it) }
                }
            }
            cb(out)
        }
    }

    private fun r1(v: Double): Double = Math.round(v * 10) / 10.0

    /** Every record of [type] in [range], following page tokens (a night of 1-minute SpO2 is ~500). */
    private suspend fun <T : Record> readAll(c: HealthConnectClient, type: KClass<T>, range: TimeRangeFilter): List<T> {
        val out = ArrayList<T>()
        var token: String? = null
        var pages = 0
        do {
            val r = c.readRecords(ReadRecordsRequest(recordType = type, timeRangeFilter = range, pageToken = token))
            out.addAll(r.records)
            token = r.pageToken
            pages++
        } while (!token.isNullOrEmpty() && pages < 10)
        return out
    }

    /** Average of [value] over the night window, else over the calendar day; null when neither has any. */
    private suspend fun <T : Record> avgOf(
        c: HealthConnectClient, type: KClass<T>, night: TimeRangeFilter?, day: TimeRangeFilter, value: (T) -> Double
    ): Double? {
        for (r in listOfNotNull(night, day)) {
            val v = readAll(c, type, r).map(value).filter { it.isFinite() }
            if (v.isNotEmpty()) return v.average()
        }
        return null
    }

    /** Skin temperature: the average of every delta from the person's baseline that the band wrote, in °C. */
    private suspend fun skinDelta(c: HealthConnectClient, night: TimeRangeFilter?, day: TimeRangeFilter): Double? {
        for (r in listOfNotNull(night, day)) {
            val v = readAll(c, SkinTemperatureRecord::class, r).flatMap { rec -> rec.deltas.map { it.delta.inCelsius } }
                .filter { it.isFinite() }
            if (v.isNotEmpty()) return v.average()
        }
        return null
    }

    /**
     * Build 131: resting heart rate estimated from plain heart-rate samples. The samples of the night
     * window (else the calendar day) go into 10-minute bins; a bin needs 3+ samples. The estimate is
     * the mean of the 3 lowest bin averages, i.e. the calmest half hour, which for a band worn in bed
     * falls in sleep. Needs 6+ bins (an hour of readings); readings outside 30-200 bpm are dropped.
     */
    private suspend fun restingFromSamples(c: HealthConnectClient, night: TimeRangeFilter?, day: TimeRangeFilter): Int? {
        for (r in listOfNotNull(night, day)) {
            val bins = HashMap<Long, MutableList<Long>>()
            for (rec in readAll(c, HeartRateRecord::class, r)) for (s in rec.samples) {
                if (s.beatsPerMinute !in 30L..200L) continue
                bins.getOrPut(s.time.epochSecond / 600L) { ArrayList() }.add(s.beatsPerMinute)
            }
            val means = bins.values.filter { it.size >= 3 }.map { it.average() }.sorted()
            if (means.size >= 6) return Math.round(means.take(3).average()).toInt()
        }
        return null
    }

    /**
     * Sleep stages of the night, in minutes: deep, light, REM and awake (awake, awake in bed, out of
     * bed). Clipped to the night window. When two apps both wrote the night (the band's app and
     * Fit, say), only the source with the most staged sleep counts, so a night is never added up
     * twice. null when nothing was staged (a tracker that writes only "asleep").
     */
    private suspend fun stageTotals(c: HealthConnectClient, night: TimeRangeFilter, from: Instant, to: Instant): Map<String, Int>? {
        val byOrigin = HashMap<String, LongArray>()
        for (s in readAll(c, SleepSessionRecord::class, night)) {
            val acc = byOrigin.getOrPut(s.metadata.dataOrigin.packageName) { LongArray(4) }
            for (st in s.stages) {
                val a = if (st.startTime.isBefore(from)) from else st.startTime
                val b = if (st.endTime.isAfter(to)) to else st.endTime
                if (!b.isAfter(a)) continue
                val ms = Duration.between(a, b).toMillis()
                when (st.stage) {
                    SleepSessionRecord.STAGE_TYPE_DEEP -> acc[0] += ms
                    SleepSessionRecord.STAGE_TYPE_LIGHT -> acc[1] += ms
                    SleepSessionRecord.STAGE_TYPE_REM -> acc[2] += ms
                    SleepSessionRecord.STAGE_TYPE_AWAKE,
                    SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED,
                    SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> acc[3] += ms
                    else -> {}
                }
            }
        }
        val best = byOrigin.values.maxByOrNull { it[0] + it[1] + it[2] } ?: return null
        if (best[0] + best[1] + best[2] <= 0L) return null
        return mapOf(
            "sleepDeepMin" to (best[0] / 60000L).toInt(),
            "sleepLightMin" to (best[1] / 60000L).toInt(),
            "sleepRemMin" to (best[2] / 60000L).toInt(),
            "sleepAwakeMin" to (best[3] / 60000L).toInt(),
        )
    }

    /**
     * Build 135: the sleep that ended between 18:00 the evening before and 18:00 on [d] (so naps too),
     * as [[startMs, endMs], ...]. When two apps wrote the night, only one of them is told: the one with
     * sleep stages, else the one with the most sleep.
     */
    private suspend fun sleepSpans(c: HealthConnectClient, d: LocalDate, now: LocalDateTime): JSONArray? {
        val zone = ZoneId.systemDefault()
        val from = d.minusDays(1).atTime(18, 0)
        var to = d.atTime(18, 0)
        if (to.isAfter(now)) to = now
        if (!from.isBefore(to)) return null
        val a = from.atZone(zone).toInstant()
        val b = to.atZone(zone).toInstant()
        val best = readAll(c, SleepSessionRecord::class, TimeRangeFilter.between(from.minusHours(12), to))
            .filter { it.endTime.isAfter(a) && !it.endTime.isAfter(b) && it.endTime.isAfter(it.startTime) }
            .groupBy { it.metadata.dataOrigin.packageName }.values
            .maxWithOrNull(compareBy({ l -> if (l.any { it.stages.isNotEmpty() }) 1 else 0 }, { l -> l.sumOf { Duration.between(it.startTime, it.endTime).toMinutes() } }))
            ?: return null
        val out = JSONArray()
        best.sortedBy { it.startTime }.take(6).forEach { out.put(JSONArray().put(it.startTime.toEpochMilli()).put(it.endTime.toEpochMilli())) }
        return out
    }

    /** Build 135: the day's workouts as [[kind, startMs, endMs], ...]. */
    private suspend fun workouts(c: HealthConnectClient, day: TimeRangeFilter): JSONArray? {
        val l = readAll(c, ExerciseSessionRecord::class, day).filter { it.endTime.isAfter(it.startTime) }.sortedBy { it.startTime }
        if (l.isEmpty()) return null
        val out = JSONArray()
        l.take(12).forEach { out.put(JSONArray().put(WORKOUT[it.exerciseType] ?: "workout").put(it.startTime.toEpochMilli()).put(it.endTime.toEpochMilli())) }
        return out
    }

    private val WORKOUT: Map<Int, String> = mapOf(
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING to "walking",
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING to "hiking",
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING to "running",
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL to "running_treadmill",
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING to "biking",
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY to "exercise_bike",
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL to "swimming",
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER to "swimming",
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING to "strength_training",
        ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING to "weightlifting",
        ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING to "interval_training",
        ExerciseSessionRecord.EXERCISE_TYPE_YOGA to "yoga",
        ExerciseSessionRecord.EXERCISE_TYPE_PILATES to "pilates",
        ExerciseSessionRecord.EXERCISE_TYPE_DANCING to "dancing",
        ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL to "elliptical",
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE to "rowing_machine",
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING to "stairs",
        ExerciseSessionRecord.EXERCISE_TYPE_BADMINTON to "badminton",
        ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL to "basketball",
        ExerciseSessionRecord.EXERCISE_TYPE_CRICKET to "cricket",
        ExerciseSessionRecord.EXERCISE_TYPE_SOCCER to "football",
        ExerciseSessionRecord.EXERCISE_TYPE_TENNIS to "tennis",
        ExerciseSessionRecord.EXERCISE_TYPE_TABLE_TENNIS to "table_tennis",
        ExerciseSessionRecord.EXERCISE_TYPE_VOLLEYBALL to "volleyball",
    )

    private suspend fun agg(
        c: HealthConnectClient,
        metrics: Set<androidx.health.connect.client.aggregate.AggregateMetric<*>>,
        range: TimeRangeFilter
    ): AggregationResult? =
        try { c.aggregate(AggregateRequest(metrics = metrics, timeRangeFilter = range)) }
        catch (t: Throwable) { null }

    private fun emptyMetrics(): Map<String, Any?> = mapOf(
        "steps" to null, "distanceMeters" to null, "caloriesKcal" to null,
        "sleepMinutes" to null, "exerciseMinutes" to null, "heartRateAvg" to null
    )
}
