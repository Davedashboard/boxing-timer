package com.davedawson.roundtimer

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Foreground service that records GPS points for a run, so tracking keeps going
 * with the screen off or the app in the background. The web page polls state()
 * through the JS bridge.
 */
class RunService : Service(), LocationListener {

    companion object {
        // Run state lives here so the activity / web page can read it at any time
        val points = ArrayList<DoubleArray>()   // lat, lng, epochMs, accuracy, segment
        @Volatile var active = false
        @Volatile var paused = false
        @Volatile var startedAt = 0L            // epoch ms
        @Volatile var pausedTotal = 0L          // ms spent paused (finished pauses)
        @Volatile var pausedAt = 0L             // epoch ms when current pause began, 0 if running
        @Volatile var segment = 0
        @Volatile var lastFix = 0L
        @Volatile var lastAcc = -1.0

        private const val CHANNEL = "run"
        private const val NOTE_ID = 42

        fun start(ctx: Context) {
            synchronized(points) { points.clear() }
            active = true; paused = false
            startedAt = System.currentTimeMillis(); pausedTotal = 0; pausedAt = 0; segment = 0
            lastFix = 0; lastAcc = -1.0
            val i = Intent(ctx, RunService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun pause() {
            if (!active || paused) return
            paused = true; pausedAt = System.currentTimeMillis()
        }

        fun resume() {
            if (!active || !paused) return
            pausedTotal += System.currentTimeMillis() - pausedAt
            pausedAt = 0; paused = false; segment++
        }

        fun stop(ctx: Context) {
            if (paused) resume()
            active = false
            ctx.stopService(Intent(ctx, RunService::class.java))
        }

        /** JSON for the page: timing plus any points from index `from` onwards. */
        fun state(from: Int): String {
            val o = JSONObject()
            o.put("active", active); o.put("paused", paused)
            o.put("startedAt", startedAt); o.put("pausedTotal", pausedTotal); o.put("pausedAt", pausedAt)
            o.put("lastFix", lastFix); o.put("acc", lastAcc)
            val arr = JSONArray()
            synchronized(points) {
                o.put("count", points.size)
                for (k in from.coerceAtLeast(0) until points.size) {
                    val p = points[k]
                    arr.put(JSONArray().put(p[0]).put(p[1]).put(p[2].toLong()).put(p[3]).put(p[4].toInt()))
                }
            }
            o.put("pts", arr)
            return o.toString()
        }
    }

    private var wake: PowerManager.WakeLock? = null

    private val lm by lazy { getSystemService(Context.LOCATION_SERVICE) as LocationManager }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Run tracking", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val note: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("Run in progress")
            .setContentText("Tracking your route — tap to open")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTE_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTE_ID, note)
        }
        if (!active) { stopSelf(); return START_NOT_STICKY }   // restarted after the app was killed: nothing to track
        if (wake == null) {
            // keep the CPU awake between GPS fixes so split announcements come on time
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RoundTimer:run")
                .apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
        }
        try {
            lm.removeUpdates(this)
            // Fused (GPS + wifi/cell assist) holds a fix better between buildings; fall back to raw GPS
            val provider = if (Build.VERSION.SDK_INT >= 31 && lm.hasProvider(LocationManager.FUSED_PROVIDER))
                LocationManager.FUSED_PROVIDER else LocationManager.GPS_PROVIDER
            lm.requestLocationUpdates(provider, 1000L, 0f, this, Looper.getMainLooper())
        } catch (e: Exception) {
        }
        return START_STICKY
    }

    override fun onLocationChanged(loc: Location) {
        lastFix = System.currentTimeMillis()
        lastAcc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else -1.0
        if (!active || paused) return
        // With the screen off, phones often hold fixes back and hand them over in a batch.
        // Keep those (they are real points on the route) - only skip cached fixes from before the run,
        // and anything not newer than the last point we stored.
        if (loc.time < startedAt - 2000) return
        synchronized(points) {
            if (points.isNotEmpty() && loc.time <= points[points.size - 1][2].toLong()) return
            points.add(doubleArrayOf(loc.latitude, loc.longitude, loc.time.toDouble(), lastAcc, segment.toDouble()))
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    override fun onDestroy() {
        try { lm.removeUpdates(this) } catch (e: Exception) {}
        try { wake?.release() } catch (e: Exception) {}
        wake = null
        super.onDestroy()
    }
}
