package com.davedawson.roundtimer

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.audiofx.LoudnessEnhancer
import android.os.Handler
import android.os.Looper
import android.speech.tts.UtteranceProgressListener
import java.io.File
import kotlin.math.log10
import kotlin.math.roundToInt
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewAssetLoader
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var web: WebView

    private val steps = Steps(this) { json ->
        main.post { if (!isDestroyed) web.evaluateJavascript("window.__steps && window.__steps($json)", null) }
    }

    private val ownSteps = OwnSteps(this, { json ->
        main.post { if (!isDestroyed) web.evaluateJavascript("window.__runSteps && window.__runSteps($json)", null) }
    }) { json ->
        main.post { if (!isDestroyed) web.evaluateJavascript("window.__ownSteps && window.__ownSteps($json)", null) }
    }

    private val sheetAuth = SheetAuth(this) { json ->
        main.post { if (!isDestroyed) web.evaluateJavascript("window.__sheetTok && window.__sheetTok($json)", null) }
    }

    /** True while a timer or run is going: keep the page running as if on screen. */
    private fun busy() = TimerService.active || RunService.active

    /**
     * A WebView that carries on as "visible" while a timer/run is going, so the page's
     * timers and sounds aren't paused or throttled when the app goes to the background.
     */
    private inner class BgWebView(ctx: Context) : WebView(ctx) {
        override fun onWindowVisibilityChanged(visibility: Int) {
            if (visibility != View.VISIBLE && busy()) super.onWindowVisibilityChanged(View.VISIBLE)
            else super.onWindowVisibilityChanged(visibility)
        }
    }

    // Heartbeat: while in the background, tick the page's timer from native code
    // (browser timers get slowed down in the background; this keeps bells & voice on time)
    private var inBackground = false
    private val heartbeat = object : Runnable {
        override fun run() {
            if (!inBackground || !busy()) return
            web.evaluateJavascript("window.__nativeTick&&window.__nativeTick()", null)
            main.postDelayed(this, 250)
        }
    }
    private fun startHeartbeat() { main.removeCallbacks(heartbeat); if (inBackground && busy()) main.post(heartbeat) }

    override fun onStop() {
        super.onStop()
        inBackground = true
        startHeartbeat()
    }

    /** Screen back on, or app reopened: fetch the latest steps. */
    override fun onResume() {
        super.onResume()
        web.evaluateJavascript("window.__resume && window.__resume()", null)
    }

    override fun onStart() {
        super.onStart()
        inBackground = false
        main.removeCallbacks(heartbeat)
    }

    private var askedNotes = false
    private fun askNotificationsOnce() {
        if (askedNotes || Build.VERSION.SDK_INT < 33) return
        askedNotes = true
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 8)
    }
    private val RUN_PERMS = 7

    /** Samsung battery saving pauses GPS with the screen off - ask once to be left alone during runs. */
    @SuppressLint("BatteryLife")
    private fun askBatteryExemptOnce() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) return
            val prefs = getSharedPreferences("app", Context.MODE_PRIVATE)
            if (prefs.getBoolean("askedBattery", false)) return
            prefs.edit().putBoolean("askedBattery", true).apply()
            startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                android.net.Uri.parse("package:$packageName")))
        } catch (e: Exception) {}
    }

    private fun hasLocation() = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Ask for location (and notifications on Android 13+), then start the run if allowed. */
    private fun startRunWithPermission() {
        if (hasLocation()) { RunService.start(this); startHeartbeat(); return }
        val perms = arrayListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        requestPermissions(perms.toTypedArray(), RUN_PERMS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != RUN_PERMS) return
        val ok = hasLocation()
        if (ok) { RunService.start(this); startHeartbeat(); askBatteryExemptOnce() }
        web.evaluateJavascript("window.__runPerm && window.__runPerm($ok)", null)
    }
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    // ---- audio focus: lets the timer lower ("duck") or pause Spotify etc. while it talks / rings ----
    private val main = Handler(Looper.getMainLooper())
    private val audio by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var focus: AudioFocusRequest? = null
    private var focusMode = ""
    private val releaseFocus = Runnable { abandonFocus() }
    private val speechAttrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    /** Take focus now; if holdMs > 0, give it back after that long (extended by later calls). */
    private fun grabFocus(mode: String, holdMs: Long) {
        if (mode == "off") return
        main.removeCallbacks(releaseFocus)
        if (focus == null || focusMode != mode) {
            abandonFocus()
            val gain = if (mode == "pause") AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                       else AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            val req = AudioFocusRequest.Builder(gain)
                .setAudioAttributes(speechAttrs)
                .setOnAudioFocusChangeListener { }
                .build()
            audio.requestAudioFocus(req)
            focus = req
            focusMode = mode
        }
        if (holdMs > 0) main.postDelayed(releaseFocus, holdMs)
    }

    private fun abandonFocus() {
        main.removeCallbacks(releaseFocus)
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        focusMode = ""
    }

    // ---- boosted voice: TTS is rendered to a file and played with a LoudnessEnhancer ----
    private var player: MediaPlayer? = null
    private var booster: LoudnessEnhancer? = null
    private var uttSeq = 0
    private val pending = HashMap<String, Pair<Int, String>>() // utterance id -> (volume %, music mode)

    private fun stopVoice() {
        try { booster?.release() } catch (e: Exception) {}
        try { player?.release() } catch (e: Exception) {}
        booster = null
        player = null
    }

    private fun playVoiceFile(file: File, volPct: Int, mode: String) {
        stopVoice()
        try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(speechAttrs)
            mp.setDataSource(file.path)
            mp.prepare()
            if (volPct < 100) {
                val v = volPct / 100f
                mp.setVolume(v, v)
            } else if (volPct > 100) {
                // +6 dB at 200%, about +9.5 dB at 300%
                val mB = (2000 * log10(volPct / 100.0)).roundToInt()
                booster = LoudnessEnhancer(mp.audioSessionId).apply { setTargetGain(mB); enabled = true }
            }
            mp.setOnCompletionListener {
                stopVoice()
                file.delete()
                main.removeCallbacks(releaseFocus)
                main.postDelayed(releaseFocus, 400)
            }
            player = mp
            grabFocus(mode, 0)
            mp.start()
            main.postDelayed(releaseFocus, (mp.duration.coerceAtLeast(0) + 3000).toLong()) // safety net
        } catch (e: Exception) {
            stopVoice()
            file.delete()
            abandonFocus()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep the screen on while the app is open, and let the volume keys control media volume
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        volumeControlStream = AudioManager.STREAM_MUSIC
        tts = TextToSpeech(this, this)

        // Serve the bundled timer from a proper https origin so localStorage works
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web = BgWebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.settings.userAgentString = web.settings.userAgentString + " RoundTimerApp"
        web.addJavascriptInterface(Bridge(), "AndroidApp")

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.url.host == "appassets.androidplatform.net") return false
                // YouTube how-to links etc. open in the YouTube app / browser
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                } catch (e: ActivityNotFoundException) {
                }
                return true
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(window.__back ? window.__back() : false)") { result ->
                    if (result != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })

        if (savedInstanceState != null) {
            web.restoreState(savedInstanceState)
        } else {
            val hash = openPage(intent)?.let { "#$it" } ?: ""
            web.loadUrl("https://appassets.androidplatform.net/assets/www/index.html$hash")
        }
    }

    /** The page a tapped reminder wants to open, if any. */
    private fun openPage(i: Intent) = i.getStringExtra("open")?.takeIf { it in setOf("weight", "flex", "setup") }

    /** Reminder tapped while the app is already open. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openPage(intent)?.let { web.evaluateJavascript("window.__open && window.__open('$it')", null) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val r = tts?.setLanguage(Locale.UK)
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(Locale.ENGLISH)
            }
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String) {}
                override fun onDone(id: String) {
                    val f = File(cacheDir, "$id.wav")
                    val job = synchronized(pending) { pending.remove(id) }
                    if (job == null) { f.delete(); return }
                    main.post { playVoiceFile(f, job.first, job.second) }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(id: String) {
                    synchronized(pending) { pending.remove(id) }
                    main.post { abandonFocus() }
                }
            })
            ttsReady = true
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(heartbeat)
        steps.close()
        if (TimerService.active) TimerService.stop(this)
        stopVoice()
        abandonFocus()
        tts?.shutdown()
        web.destroy()
        super.onDestroy()
    }

    private fun vibrator(): Vibrator =
        if (Build.VERSION.SDK_INT >= 31) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            legacyVibrator()
        }

    @Suppress("DEPRECATION")
    private fun legacyVibrator(): Vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator

    /** Called from the web page as window.AndroidApp.* */
    inner class Bridge {
        @JavascriptInterface
        fun speak(text: String, volPct: Int, mode: String) {
            if (!ttsReady) return
            val vol = volPct.coerceIn(10, 300)
            main.post {
                // start lowering the music straight away so it has faded by the time the voice starts
                grabFocus(mode, 4000)
                val id = "say${++uttSeq}"
                synchronized(pending) { pending.clear(); pending[id] = vol to mode }
                val f = File(cacheDir, "$id.wav")
                val r = tts?.synthesizeToFile(text, Bundle(), f, id)
                if (r != TextToSpeech.SUCCESS) {
                    // fallback: speak directly (no boost above 100%)
                    synchronized(pending) { pending.remove(id) }
                    val b = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, (vol / 100f).coerceAtMost(1f)) }
                    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, b, "direct")
                }
            }
        }

        /** Lower / pause other apps' music for the next ms milliseconds (bells, clapper, beeps). */
        @JavascriptInterface
        fun duck(ms: Int, mode: String) {
            main.post { if (player == null) grabFocus(mode, ms.toLong().coerceIn(200, 10000)) }
        }

        /** Open the Android share sheet with some text (workout export → Claude, notes, email…). */
        @JavascriptInterface
        fun share(title: String, text: String) {
            main.post {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, title)
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                try {
                    startActivity(Intent.createChooser(send, title))
                } catch (e: ActivityNotFoundException) {
                }
            }
        }

        // ---- keep running in the background ----
        /** Timer/workout started: keep the app alive and ticking with the app in the background. */
        @JavascriptInterface
        fun bgStart() {
            main.post { askNotificationsOnce(); TimerService.start(this@MainActivity); startHeartbeat() }
        }
        @JavascriptInterface
        fun bgStop() {
            main.post { TimerService.stop(this@MainActivity) }
        }

        // ---- weigh-in reminder ----
        @JavascriptInterface
        fun weighReminder(mode: String, day: Int, n: Int, time: String, last: String) {
            main.post { WeighReminder.set(applicationContext, mode, day, n, time, last) }
        }
        @JavascriptInterface
        fun askNotifications() { main.post { askNotificationsOnce() } }

        // ---- flexibility & workout reminders ----
        @JavascriptInterface
        fun reminders(json: String) { main.post { RoutineReminder.set(applicationContext, json) } }
        @JavascriptInterface
        fun testReminder() { main.post { RoutineReminder.test(applicationContext) } }
        @JavascriptInterface
        fun notificationsOn(): Boolean =
            getSystemService(NotificationManager::class.java).areNotificationsEnabled()

        // ---- steps (Samsung Health, via Health Connect) ---- answers arrive at window.__steps
        @JavascriptInterface fun stepsRead() { main.post { steps.read() } }
        @JavascriptInterface fun stepsConnect() { main.post { steps.connect() } }
        // ---- the app's own step count ---- answers arrive at window.__ownSteps
        @JavascriptInterface fun ownStepsRead() { main.post { ownSteps.read() } }
        @JavascriptInterface fun ownStepsRuns(json: String) { main.post { ownSteps.runs(json) } }
        @JavascriptInterface fun ownStepsConnect() { main.post { ownSteps.connect() } }
        @JavascriptInterface fun stepsSettings() { main.post { steps.openSettings() } }

        // ---- Google Sheets ---- answers arrive at window.__sheetTok
        @JavascriptInterface fun sheetToken(show: Boolean) { main.post { sheetAuth.token(show) } }

        // ---- run tracking ----
        /** Returns "started", or "asking" while the location permission prompt is up. */
        @JavascriptInterface
        fun runStart(): String {
            if (hasLocation()) { main.post { RunService.start(this@MainActivity); startHeartbeat(); askBatteryExemptOnce() }; return "started" }
            main.post { startRunWithPermission() }
            return "asking"
        }
        @JavascriptInterface fun runPause() { RunService.pause() }
        @JavascriptInterface fun runGoNow() { RunService.goNow() }
        @JavascriptInterface fun runResume() { RunService.resume() }
        @JavascriptInterface fun runStop() { main.post { RunService.stop(this@MainActivity) } }
        @JavascriptInterface fun runState(from: Int): String = RunService.state(from)

        @JavascriptInterface
        fun vibrate(pattern: String) {
            val p = pattern.split(",").mapNotNull { it.trim().toLongOrNull() }
            if (p.isEmpty()) return
            val effect = if (p.size == 1) {
                VibrationEffect.createOneShot(p[0], VibrationEffect.DEFAULT_AMPLITUDE)
            } else {
                VibrationEffect.createWaveform((listOf(0L) + p).toLongArray(), -1)
            }
            try {
                vibrator().vibrate(effect)
            } catch (e: Exception) {
            }
        }
    }
}
