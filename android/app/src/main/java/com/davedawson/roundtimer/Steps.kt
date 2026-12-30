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
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Period

/**
 * Daily step totals from Health Connect, which Samsung Health writes to once linked.
 * Read-only, and only while the app is open. [reply] gets a JSON object:
 * {"state":"ok|connect|update|none|error", "days":{"2026-12-30":8123,…}}
 */
class Steps(private val activity: AppCompatActivity, private val reply: (String) -> Unit) {
    private val scope = MainScope()
    private val need = setOf(HealthPermission.getReadPermission(StepsRecord::class))

    // Must be registered while the activity is being created
    private val ask: ActivityResultLauncher<Set<String>> =
        activity.registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { read() }

    private fun send(state: String, days: JSONObject? = null) =
        reply(JSONObject().put("state", state).apply { if (days != null) put("days", days) }.toString())

    /** The client, or null after telling the page why there isn't one. */
    private fun client(): HealthConnectClient? = when (HealthConnectClient.getSdkStatus(activity)) {
        HealthConnectClient.SDK_AVAILABLE -> HealthConnectClient.getOrCreate(activity)
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> { send("update"); null }
        else -> { send("none"); null }
    }

    fun connect() {
        try {
            if (client() != null) ask.launch(need)
        } catch (e: Exception) { send("error") }
    }

    fun read() {
        scope.launch {
            try {
                val hc = client() ?: return@launch
                if (!hc.permissionController.getGrantedPermissions().containsAll(need)) { send("connect"); return@launch }
                // Health Connect only hands over the 30 days before access was given.
                // Aggregating (not adding up records) stops phone + watch steps being counted twice.
                val today = LocalDate.now()
                val groups = hc.aggregateGroupByPeriod(AggregateGroupByPeriodRequest(
                    metrics = setOf(StepsRecord.COUNT_TOTAL),
                    timeRangeFilter = TimeRangeFilter.between(today.minusDays(28).atStartOfDay(), LocalDateTime.now()),
                    timeRangeSlicer = Period.ofDays(1)))
                val days = JSONObject()
                groups.forEach { g -> g.result[StepsRecord.COUNT_TOTAL]?.let { days.put(g.startTime.toLocalDate().toString(), it) } }
                send("ok", days)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) { send("error") }
        }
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
