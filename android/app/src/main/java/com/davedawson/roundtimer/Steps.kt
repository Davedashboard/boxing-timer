package com.davedawson.roundtimer

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AppCompatActivity
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Period

/**
 * Daily step totals and workouts from Health Connect, which Samsung Health writes to once linked.
 * Read-only, and only while the app is open. [reply] gets a JSON object:
 * {"state":"ok|connect|update|none|error", "days":{"2026-12-30":8123,…},
 *  "workouts":[{"id","type","title","start","end","km","kcal"}],   (no "workouts" = not allowed to read them)
 *  "sent":ms, "samsung":true}   (when Samsung Health last passed on today's steps; whether the steps are its own)
 */
class Steps(private val activity: AppCompatActivity, private val reply: (String) -> Unit) {
    private val scope = MainScope()
    private val need = setOf(HealthPermission.getReadPermission(StepsRecord::class))
    private val exercise = HealthPermission.getReadPermission(ExerciseSessionRecord::class)
    private val distance = HealthPermission.getReadPermission(DistanceRecord::class)
    private val calories = HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class)
    private val samsung = setOf(DataOrigin("com.sec.android.app.shealth"))

    // Must be registered while the activity is being created
    private val ask: ActivityResultLauncher<Set<String>> =
        activity.registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { read() }

    private fun send(state: String, days: JSONObject? = null, workouts: JSONArray? = null, sent: Long = 0L, own: Boolean = false) =
        reply(JSONObject().put("state", state).apply {
            if (days != null) put("days", days)
            if (workouts != null) put("workouts", workouts)
            if (sent > 0) put("sent", sent)
            put("samsung", own)
        }.toString())

    /** The client, or null after telling the page why there isn't one. */
    private fun client(): HealthConnectClient? = when (HealthConnectClient.getSdkStatus(activity)) {
        HealthConnectClient.SDK_AVAILABLE -> HealthConnectClient.getOrCreate(activity)
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> { send("update"); null }
        else -> { send("none"); null }
    }

    fun connect() {
        try {
            if (client() != null) ask.launch(need + exercise + distance + calories)
        } catch (e: Exception) { send("error") }
    }

    fun read() {
        scope.launch {
            try {
                val hc = client() ?: return@launch
                val granted = hc.permissionController.getGrantedPermissions()
                if (!granted.containsAll(need)) { send("connect"); return@launch }
                // Health Connect only hands over the 30 days before access was given.
                // Aggregating (not adding up records) stops phone + watch steps being counted twice.
                val today = LocalDate.now()
                suspend fun daily(from: Set<DataOrigin>) = hc.aggregateGroupByPeriod(AggregateGroupByPeriodRequest(
                    metrics = setOf(StepsRecord.COUNT_TOTAL),
                    // To the end of today: Samsung Health can write one record for the whole day, and
                    // stopping at "now" would only count part of it.
                    timeRangeFilter = TimeRangeFilter.between(today.minusDays(28).atStartOfDay(), today.plusDays(1).atStartOfDay()),
                    timeRangeSlicer = Period.ofDays(1),
                    dataOriginFilter = from))
                    .mapNotNull { g -> g.result[StepsRecord.COUNT_TOTAL]?.let { g.startTime.toLocalDate().toString() to it } }
                // Samsung Health's own steps, so the numbers match it; other apps' only if it has sent none.
                val own = daily(samsung)
                val days = JSONObject()
                (own.ifEmpty { daily(emptySet()) }).forEach { (day, n) -> days.put(day, n) }
                val sent = try { lastSent(hc) } catch (e: CancellationException) { throw e } catch (e: Exception) { 0L }
                val workouts = if (exercise in granted) try { workouts(hc, granted) } catch (e: CancellationException) { throw e } catch (e: Exception) { null } else null
                send("ok", days, workouts, sent, own.isNotEmpty())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) { send("error") }
        }
    }

    /** When Samsung Health last passed on any of today's steps (ms), or 0. It does this in its own time. */
    private suspend fun lastSent(hc: HealthConnectClient): Long {
        val today = LocalDate.now()
        return hc.readRecords(ReadRecordsRequest(
            recordType = StepsRecord::class,
            timeRangeFilter = TimeRangeFilter.between(today.atStartOfDay(), today.plusDays(1).atStartOfDay()),
            dataOriginFilter = samsung,
            ascendingOrder = false)).records.maxOfOrNull { it.metadata.lastModifiedTime.toEpochMilli() } ?: 0L
    }

    /** Workouts recorded in Samsung Health over the last week (other apps' are ignored). */
    private suspend fun workouts(hc: HealthConnectClient, granted: Set<String>): JSONArray {
        val out = JSONArray()
        val sessions = hc.readRecords(ReadRecordsRequest(
            recordType = ExerciseSessionRecord::class,
            timeRangeFilter = TimeRangeFilter.between(LocalDate.now().minusDays(7).atStartOfDay(), LocalDateTime.now()),
            dataOriginFilter = samsung)).records
        for (s in sessions) {
            val o = JSONObject().put("id", s.metadata.id).put("type", typeName(s.exerciseType)).put("title", s.title ?: "")
                .put("start", s.startTime.toEpochMilli()).put("end", s.endTime.toEpochMilli())
            val metrics = buildSet {
                if (distance in granted) add(DistanceRecord.DISTANCE_TOTAL)
                if (calories in granted) add(TotalCaloriesBurnedRecord.ENERGY_TOTAL)
            }
            if (metrics.isNotEmpty()) {
                val r = hc.aggregate(AggregateRequest(metrics, TimeRangeFilter.between(s.startTime, s.endTime), samsung))
                r[DistanceRecord.DISTANCE_TOTAL]?.let { o.put("km", it.inKilometers) }
                r[TotalCaloriesBurnedRecord.ENERGY_TOTAL]?.let { o.put("kcal", it.inKilocalories) }
            }
            out.put(o)
        }
        return out
    }

    private fun typeName(t: Int) = when (t) {
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "Run"
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "Walk"
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "Hike"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING, ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> "Cycle"
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL, ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER -> "Swim"
        ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS -> "Martial arts"
        ExerciseSessionRecord.EXERCISE_TYPE_BOXING -> "Boxing"
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING, ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING -> "Weights"
        ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING -> "Circuit"
        ExerciseSessionRecord.EXERCISE_TYPE_STRETCHING -> "Stretching"
        ExerciseSessionRecord.EXERCISE_TYPE_YOGA -> "Yoga"
        else -> "Workout"
    }

    /** Health Connect's own settings, or its Play Store page where it isn't installed / needs updating. */
    fun openSettings() {
        val i = if (HealthConnectClient.getSdkStatus(activity) == HealthConnectClient.SDK_AVAILABLE)
            Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)
        else Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.apps.healthdata"))
        try { activity.startActivity(i) } catch (e: ActivityNotFoundException) { send("error") }
    }

    fun close() = scope.cancel()
}

/** Health Connect's "why does this app want this?" link: shows the privacy policy. */
class PrivacyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://davedashboard.github.io/boxing-timer/privacy.html")))
        } catch (e: ActivityNotFoundException) {}
        finish()
    }
}
