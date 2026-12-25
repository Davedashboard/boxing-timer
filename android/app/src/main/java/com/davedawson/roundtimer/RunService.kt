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
import android.location.LocationRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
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
        // GPS watchdog state, read by the page so it can speak a warning
        @Volatile var gpsLost = false
        @Volatile var powerSave = false
        @Volatile var locationOn = true
        @Volatile var lostCount = 0             // goes up each time a dropout starts
        @Volatile var waiting = false           // started, but holding the clock until GPS locks on
        @Volatile var waitSince = 0L
        const val LOCK_ACC = 25.0               // accuracy (m) good enough to start the clock

        const val USABLE_ACC = 35.0             // the page ignores anything rougher than this
        const val FUSED_ACC = 20.0              // stricter for stand-in fixes

        const val LOST_AFTER_MS = 20_000L       // no fix for this long mid-run = lost
        const val FIRST_FIX_GRACE_MS = 30_000L  // allowed at the start to get the first fix
        const val REPEAT_MS = 60_000L           // warn again every minute while still lost

        private const val CHANNEL = "run"
        private const val NOTE_ID = 42

        fun start(ctx: Context) {
            synchronized(points) { points.clear() }
            active = true; paused = false
            startedAt = System.currentTimeMillis(); pausedTotal = 0; pausedAt = 0; segment = 0
            lastFix = 0; lastAcc = -1.0
            gpsLost = false; powerSave = false; locationOn = true; lostCount = 0
            waiting = true; waitSince = startedAt
            val i = Intent(ctx, RunService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        /** Start the clock now without waiting for a good GPS lock. */
        fun goNow() {
            if (!active || !waiting) return
            waiting = false; startedAt = System.currentTimeMillis()
        }

        fun pause() {
            if (!active || paused || waiting) return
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
            o.put("gpsLost", gpsLost); o.put("powerSave", powerSave); o.put("locOn", locationOn); o.put("lostCount", lostCount)
            o.put("waiting", waiting); o.put("waitSince", waitSince)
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
    private val handler = Handler(Looper.getMainLooper())
    private var lastWarn = 0L
    private var lastGps = 0L   // when satellite GPS last gave a usable fix
    private var warnedSaver = false
    private var openIntent: PendingIntent? = null
    private val watchdog = object : Runnable {
        override fun run() { check(); handler.postDelayed(this, 5000) }
    }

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
        openIntent = open
        val note = buildNote("Run in progress", "Tracking your route — tap to open")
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
            // Satellite GPS measures the run. The fused provider (GPS + wifi + sensors) only covers for it when
            // GPS goes quiet, and must be asked for high accuracy or it settles for sparse wifi/cell positions.
            listen(LocationManager.GPS_PROVIDER)
            if (Build.VERSION.SDK_INT >= 31) listen(LocationManager.FUSED_PROVIDER)
        } catch (e: Exception) {
        }
        handler.removeCallbacks(watchdog)
        warnedSaver = false; lastWarn = 0
        handler.postDelayed(watchdog, 3000)
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun listen(provider: String) {
        try {
            if (!lm.allProviders.contains(provider)) return
            if (Build.VERSION.SDK_INT >= 31) {
                val req = LocationRequest.Builder(1000L)
                    .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                    .setMinUpdateIntervalMillis(500L)
                    .setMaxUpdateDelayMillis(0L)   // don't batch
                    .build()
                lm.requestLocationUpdates(provider, req, mainExecutor, this)
            } else lm.requestLocationUpdates(provider, 1000L, 0f, this, Looper.getMainLooper())
        } catch (e: Exception) {}
    }

    private fun buildNote(title: String, text: String): Notification =
        Notification.Builder(this, CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply { openIntent?.let { setContentIntent(it) } }
            .build()

    private fun setNote(title: String, text: String) {
        try { getSystemService(NotificationManager::class.java).notify(NOTE_ID, buildNote(title, text)) } catch (e: Exception) {}
    }

    /** Runs every 5 s: spots battery saver, location switched off, or no GPS fixes coming in. */
    private fun check() {
        if (!active) return
        val now = System.currentTimeMillis()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        powerSave = try { pm.isPowerSaveMode } catch (e: Exception) { false }
        locationOn = try { if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled else true } catch (e: Exception) { true }

        if (powerSave && !warnedSaver) { warnedSaver = true; alarm(2) }
        if (!powerSave) warnedSaver = false
        if (paused) return
        if (waiting) {
            if (!locationOn) { if (now - lastWarn > REPEAT_MS) { lastWarn = now; alarm(3) } ; setNote("⚠ Location is switched off", "Turn location on to start your run") }
            else setNote("Waiting for GPS…", if (powerSave) "Battery saver is on — turn it off" else "Your run starts when GPS locks on")
            return
        }

        val lost = if (lastFix == 0L) now - startedAt > FIRST_FIX_GRACE_MS
                   else now - lastFix > LOST_AFTER_MS
        val bad = lost || !locationOn
        if (bad && !gpsLost) {
            gpsLost = true; lostCount++; lastWarn = now; alarm(3)
        } else if (bad && now - lastWarn > REPEAT_MS) {
            lastWarn = now; alarm(3)
        } else if (!bad && gpsLost) {
            gpsLost = false; chirp()
        }
        when {
            !locationOn -> setNote("⚠ Location is switched off", "Your run isn't being tracked — turn location on")
            gpsLost -> setNote("⚠ GPS signal lost", if (powerSave) "Battery saver is on — turn it off to keep tracking" else "Not tracking — waiting for GPS")
            powerSave -> setNote("Run in progress", "Battery saver is on — GPS may stop with the screen off")
            else -> setNote("Run in progress", "Tracking your route — tap to open")
        }
    }

    /** Loud warning: [n] long beeps plus a strong buzz. Plays through headphones if connected. */
    private fun alarm(n: Int) {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
            for (k in 0 until n) handler.postDelayed({ try { tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 450) } catch (e: Exception) {} }, k * 650L)
            handler.postDelayed({ try { tg.release() } catch (e: Exception) {} }, n * 650L + 600)
        } catch (e: Exception) {}
        buzz(longArrayOf(0, 600, 250, 600, 250, 600))
    }

    /** Short happy double beep when GPS comes back. */
    private fun chirp() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            tg.startTone(ToneGenerator.TONE_PROP_ACK, 300)
            handler.postDelayed({ try { tg.release() } catch (e: Exception) {} }, 800)
        } catch (e: Exception) {}
        buzz(longArrayOf(0, 120, 100, 120))
    }

    private fun buzz(p: LongArray) {
        try {
            val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            v.vibrate(VibrationEffect.createWaveform(p, -1))
        } catch (e: Exception) {}
    }

    override fun onLocationChanged(loc: Location) {
        val now = System.currentTimeMillis()
        val acc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else -1.0
        if (loc.provider == LocationManager.GPS_PROVIDER) {
            if (acc in 0.0..USABLE_ACC) lastGps = now
        } else {
            // stand-in only: ignore while GPS is working, while it is still warming up, or if it's a rough guess
            val quietSince = maxOf(lastGps, if (waiting) waitSince + 15_000L else startedAt)
            if (now - quietSince < 5_000L || acc < 0 || acc > FUSED_ACC) return
        }
        lastFix = now
        lastAcc = acc
        if (!active) return
        if (waiting) {
            if (lastAcc < 0 || lastAcc > LOCK_ACC) return
            // locked on: start the clock from this fix
            waiting = false; startedAt = System.currentTimeMillis(); gpsLost = false
            chirp()
        }
        if (paused) return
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
        handler.removeCallbacksAndMessages(null)
        try { lm.removeUpdates(this) } catch (e: Exception) {}
        try { wake?.release() } catch (e: Exception) {}
        wake = null
        super.onDestroy()
    }
}
