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
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Foreground service that records GPS points for a run, works out the distance and
 * speaks the pace announcements, so all of it keeps going with the screen off.
 * The web page polls state() through the JS bridge just to draw things.
 */
class RunService : Service(), LocationListener, TextToSpeech.OnInitListener {

    companion object {
        val points = ArrayList<DoubleArray>()   // lat, lng, epochMs, accuracy, segment
        val splits = ArrayList<Long>()          // seconds for each whole km / mile
        @Volatile var active = false
        @Volatile var paused = false
        @Volatile var startedAt = 0L
        @Volatile var pausedTotal = 0L
        @Volatile var pausedAt = 0L
        @Volatile var segment = 0
        @Volatile var lastFix = 0L
        @Volatile var lastAcc = -1.0
        @Volatile var dist = 0.0                // metres

        // announcement settings (set from the page)
        @Volatile var everyM = 0.0
        @Volatile var everyS = 0L
        @Volatile var sayDist = true
        @Volatile var sayTime = true
        @Volatile var sayPace = true
        @Volatile var saySplit = true
        @Volatile var miles = false
        @Volatile var voice = true
        @Volatile var volPct = 100
        @Volatile var music = "duck"

        private val lastBySeg = HashMap<Int, DoubleArray>()
        @Volatile private var nextAnnM = 0.0
        @Volatile private var nextAnnS = 0L
        @Volatile private var lastAnnDist = 0.0
        @Volatile private var lastAnnSecs = 0L
        @Volatile private var lastSplitSecs = 0L

        private const val CHANNEL = "run"
        private const val NOTE_ID = 42

        fun unitM() = if (miles) 1609.344 else 1000.0

        fun configure(json: String) {
            try {
                val o = JSONObject(json)
                everyM = o.optDouble("everyM", 0.0)
                everyS = o.optLong("everyS", 0)
                sayDist = o.optBoolean("sayDist", true)
                sayTime = o.optBoolean("sayTime", true)
                sayPace = o.optBoolean("sayPace", true)
                saySplit = o.optBoolean("saySplit", true)
                miles = o.optBoolean("miles", false)
                voice = o.optBoolean("voice", true)
                volPct = o.optInt("vol", 100)
                music = o.optString("music", "duck")
                resetNext()
            } catch (e: Exception) {
            }
        }

        private fun resetNext() {
            nextAnnM = if (everyM > 0) (Math.floor(dist / everyM) + 1) * everyM else 0.0
            val el = elapsedSecs()
            nextAnnS = if (everyS > 0) (el / everyS + 1) * everyS else 0
        }

        fun elapsedSecs(): Long {
            if (startedAt == 0L) return 0
            val end = if (paused) pausedAt else System.currentTimeMillis()
            return ((end - startedAt - pausedTotal) / 1000).coerceAtLeast(0)
        }

        fun start(ctx: Context) {
            synchronized(points) { points.clear(); splits.clear(); lastBySeg.clear() }
            active = true; paused = false
            startedAt = System.currentTimeMillis(); pausedTotal = 0; pausedAt = 0; segment = 0
            lastFix = 0; lastAcc = -1.0; dist = 0.0
            lastAnnDist = 0.0; lastAnnSecs = 0; lastSplitSecs = 0
            resetNext()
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

        fun state(from: Int): String {
            val o = JSONObject()
            o.put("active", active); o.put("paused", paused)
            o.put("startedAt", startedAt); o.put("pausedTotal", pausedTotal); o.put("pausedAt", pausedAt)
            o.put("lastFix", lastFix); o.put("acc", lastAcc); o.put("dist", dist)
            val arr = JSONArray()
            val sp = JSONArray()
            synchronized(points) {
                o.put("count", points.size)
                for (k in from.coerceAtLeast(0) until points.size) {
                    val p = points[k]
                    arr.put(JSONArray().put(p[0]).put(p[1]).put(p[2].toLong()).put(p[3]).put(p[4].toInt()))
                }
                splits.forEach { sp.put(it) }
            }
            o.put("pts", arr); o.put("splits", sp)
            return o.toString()
        }

        private fun paceWords(secs: Long): String {
            val m = secs / 60; val s = secs % 60
            val mm = if (m == 1L) "1 minute" else "$m minutes"
            return if (m == 0L) "$s seconds" else if (s == 0L) mm else "$mm $s"
        }

        private fun durationWords(secs: Long): String {
            val h = secs / 3600; val m = (secs % 3600) / 60; val s = secs % 60
            val parts = ArrayList<String>()
            if (h > 0) parts.add(if (h == 1L) "1 hour" else "$h hours")
            if (m > 0) parts.add(if (m == 1L) "1 minute" else "$m minutes")
            if (h == 0L) parts.add(if (s == 1L) "1 second" else "$s seconds")
            return parts.joinToString(" ")
        }

        fun announcement(): String {
            val el = elapsedSecs()
            val u = unitM()
            val unitWord = if (miles) "mile" else "kilometre"
            val d = dist / u
            val out = ArrayList<String>()
            if (sayDist) out.add("Distance " + String.format(Locale.UK, "%.2f", d) + " ${unitWord}s")
            if (sayTime) out.add("Time " + durationWords(el))
            if (sayPace && d > 0.01) out.add("Average pace " + paceWords((el / d).roundToInt().toLong()) + " per $unitWord")
            if (saySplit) {
                val dd = (dist - lastAnnDist) / u
                val ds = el - lastAnnSecs
                if (dd > 0.005 && ds > 0) out.add("Split pace " + paceWords((ds / dd).roundToInt().toLong()) + " per $unitWord")
            }
            lastAnnDist = dist; lastAnnSecs = el
            return if (out.isEmpty()) "" else out.joinToString(". ") + "."
        }
    }

    private val lm by lazy { getSystemService(Context.LOCATION_SERVICE) as LocationManager }
    private val audio by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var focus: AudioFocusRequest? = null
    private val attrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    // checks time-based announcements once a second
    private val ticker = object : Runnable {
        override fun run() {
            if (active && !paused && everyS > 0 && elapsedSecs() >= nextAnnS) {
                nextAnnS = (elapsedSecs() / everyS + 1) * everyS
                speak(announcement())
            }
            main.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val r = tts?.setLanguage(Locale.UK)
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) tts?.setLanguage(Locale.ENGLISH)
        tts?.setAudioAttributes(attrs)
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) { main.postDelayed({ dropFocus() }, 300) }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) { main.post { dropFocus() } }
        })
        ttsReady = true
    }

    private fun speak(text: String) {
        if (!voice || !ttsReady || text.isBlank()) return
        main.post {
            if (music != "off" && focus == null) {
                val gain = if (music == "pause") AudioManager.AUDIOFOCUS_GAIN_TRANSIENT else AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                val req = AudioFocusRequest.Builder(gain).setAudioAttributes(attrs).setOnAudioFocusChangeListener { }.build()
                audio.requestAudioFocus(req)
                focus = req
            }
            val b = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, (volPct / 100f).coerceIn(0.1f, 1f)) }
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, b, "run" + SystemClock.uptimeMillis())
        }
    }

    private fun dropFocus() {
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
    }

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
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
        try {
            lm.removeUpdates(this)
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
        } catch (e: Exception) {
        }
        main.removeCallbacks(ticker)
        main.postDelayed(ticker, 1000)
        return START_STICKY
    }

    override fun onLocationChanged(loc: Location) {
        lastFix = System.currentTimeMillis()
        lastAcc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else -1.0
        if (!active || paused) return
        val ageMs = (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000
        if (ageMs > 10_000) return
        val p = doubleArrayOf(loc.latitude, loc.longitude, loc.time.toDouble(), lastAcc, segment.toDouble())
        synchronized(points) { points.add(p) }
        // distance: accurate fixes only, ignore jitter under 3 m and jumps faster than 12 m/s
        if (lastAcc > 35) return
        val prev = lastBySeg[segment]
        if (prev == null) { lastBySeg[segment] = p; return }
        val res = FloatArray(1)
        Location.distanceBetween(prev[0], prev[1], p[0], p[1], res)
        val d = res[0].toDouble()
        val dt = ((p[2] - prev[2]) / 1000.0).coerceAtLeast(1.0)
        if (d < 3 || d / dt > 12) return
        dist += d
        lastBySeg[segment] = p

        val el = elapsedSecs()
        if ((dist / unitM()).toInt() > splits.size) {
            synchronized(points) { splits.add(el - lastSplitSecs) }
            lastSplitSecs = el
        }
        if (everyM > 0 && dist >= nextAnnM) {
            nextAnnM = (Math.floor(dist / everyM) + 1) * everyM
            speak(announcement())
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    override fun onDestroy() {
        main.removeCallbacks(ticker)
        try { lm.removeUpdates(this) } catch (e: Exception) {}
        dropFocus()
        tts?.shutdown()
        super.onDestroy()
    }
}
