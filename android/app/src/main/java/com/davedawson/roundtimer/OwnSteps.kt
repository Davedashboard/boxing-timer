package com.davedawson.roundtimer

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.fitness.FitnessLocal
import com.google.android.gms.fitness.LocalRecordingClient
import com.google.android.gms.fitness.data.LocalDataType
import com.google.android.gms.fitness.data.LocalField
import com.google.android.gms.fitness.request.LocalDataReadRequest
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Fight Fit's own step count, straight from the phone's step counter. Google Play services does the
 * counting in the background (Recording API), so nothing of ours has to keep running. It holds
 * 10 days; the page keeps the daily totals for good. [reply] gets
 * {"state":"ok|ask|denied|update|error", "days":{"2026-12-30":812,…}}
 */
class OwnSteps(private val activity: AppCompatActivity, private val runReply: (String) -> Unit, private val reply: (String) -> Unit) {
    // Lazy: this object is made before the activity has a context, and asking then crashes the app at launch
    private val prefs by lazy { activity.getSharedPreferences("ownsteps", Context.MODE_PRIVATE) }

    // Must be registered while the activity is being created
    private val ask: ActivityResultLauncher<String> =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) read() else send("denied") }

    private fun send(state: String, days: JSONObject? = null) =
        reply(JSONObject().put("state", state).apply { if (days != null) put("days", days) }.toString())

    private fun allowed() = Build.VERSION.SDK_INT < 29 ||
        activity.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

    fun connect() {
        if (allowed()) read()
        else if (Build.VERSION.SDK_INT >= 29) ask.launch(Manifest.permission.ACTIVITY_RECOGNITION)
    }

    fun read() {
        try {
            if (!allowed()) { send("ask"); return }
            val play = GoogleApiAvailability.getInstance()
                .isGooglePlayServicesAvailable(activity, LocalRecordingClient.LOCAL_RECORDING_CLIENT_MIN_VERSION_CODE)
            if (play != ConnectionResult.SUCCESS) { send("update"); return }
            val client = FitnessLocal.getLocalRecordingClient(activity)
            // Subscribe once: renewing it can drop what's been counted so far
            if (prefs.getBoolean("on", false)) fetch(client) else subscribe(client)
        } catch (e: Exception) { send("error") }
    }

    /** Steps counted during each run: takes [[id,startMs,endMs],…], [runReply] gets {"id":steps} for each. */
    fun runs(json: String) {
        try {
            if (!allowed() || !prefs.getBoolean("on", false)) return
            val client = FitnessLocal.getLocalRecordingClient(activity)
            val list = JSONArray(json)
            for (i in 0 until list.length()) {
                val run = list.getJSONArray(i)
                val id = run.getLong(0).toString()
                val from = run.getLong(1) / 1000
                val to = minOf(run.getLong(2) / 1000, Instant.now().epochSecond)
                if (to <= from) continue
                val request = LocalDataReadRequest.Builder()
                    .aggregate(LocalDataType.TYPE_STEP_COUNT_DELTA)
                    .bucketByTime(1, TimeUnit.MINUTES)
                    .setTimeRange(from, to, TimeUnit.SECONDS)
                    .build()
                client.readData(request).addOnSuccessListener { response ->
                    try {
                        val n = response.buckets.flatMap { it.dataSets }.flatMap { it.dataPoints }
                            .sumOf { it.getValue(LocalField.FIELD_STEPS).asInt() }
                        runReply(JSONObject().put(id, n).toString())
                    } catch (e: Exception) {} // the page has its own estimate
                }
            }
        } catch (e: Exception) {}
    }

    private fun subscribe(client: LocalRecordingClient) {
        client.subscribe(LocalDataType.TYPE_STEP_COUNT_DELTA)
            .addOnSuccessListener { prefs.edit().putBoolean("on", true).putLong("since", System.currentTimeMillis()).apply(); fetch(client) }
            .addOnFailureListener { send("error") }
    }

    private fun fetch(client: LocalRecordingClient) {
        val zone = ZoneId.systemDefault()
        // Hourly buckets added up per day, so days are right when the clocks change
        val request = LocalDataReadRequest.Builder()
            .aggregate(LocalDataType.TYPE_STEP_COUNT_DELTA)
            .bucketByTime(1, TimeUnit.HOURS)
            .setTimeRange(LocalDate.now().minusDays(9).atStartOfDay(zone).toEpochSecond(), Instant.now().epochSecond, TimeUnit.SECONDS)
            .build()
        client.readData(request).addOnSuccessListener { response ->
            try {
                val sums = sortedMapOf<String, Int>()
                for (b in response.buckets) {
                    val day = Instant.ofEpochMilli(b.getStartTime(TimeUnit.MILLISECONDS)).atZone(zone).toLocalDate().toString()
                    for (p in b.dataSets.flatMap { it.dataPoints }) sums[day] = (sums[day] ?: 0) + p.getValue(LocalField.FIELD_STEPS).asInt()
                }
                // Nothing at all two days after switching on: it has lapsed, so switch it on again next time
                if (sums.values.sum() == 0 && System.currentTimeMillis() - prefs.getLong("since", 0) > 2 * 86_400_000L)
                    prefs.edit().putBoolean("on", false).apply()
                send("ok", JSONObject().apply { sums.forEach { (day, n) -> put(day, n) } })
            } catch (e: Exception) { send("error") }
        }.addOnFailureListener { prefs.edit().putBoolean("on", false).apply(); send("error") }
    }
}
