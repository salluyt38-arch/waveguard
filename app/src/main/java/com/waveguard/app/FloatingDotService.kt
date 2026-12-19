package com.waveguard.app

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import android.widget.Toast
import com.waveguard.app.skydive.LocalAgent
import com.waveguard.app.skydive.SkydiveWindows
import org.json.JSONArray
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 24/7 floating dot.
 *
 * - Tap the dot: mic ON/OFF. ON = listens and runs voice commands. OFF = does nothing.
 * - Drag the dot: buttery-smooth move (raw touch tracking, no layout passes), fling +
 *   animated snap to the nearest screen edge on release.
 * - Long-press: open WaveGuard.
 *
 * Runs as a foreground service so Android keeps it alive; the dot itself is an overlay
 * window (needs "display over other apps" permission, asked from the app menu).
 */
class FloatingDotService : Service() {
    companion object {
        @Volatile var running = false
            private set

        fun start(context: Context) {
            PowerPrefs.setDotEnabled(context, true)
            context.startForegroundService(Intent(context, FloatingDotService::class.java))
        }

        fun stop(context: Context) {
            PowerPrefs.setDotEnabled(context, false)
            context.stopService(Intent(context, FloatingDotService::class.java))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private var dot: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var destroyed = false
    @Volatile private var busy = false
    private var snapAnimator: ValueAnimator? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WindowManager::class.java)
        running = true
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = if (PowerPrefs.hindi(this)) Locale("hi", "IN") else Locale.getDefault()
                ttsReady = true
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        if (dot == null) showDot()
        refreshDot()
        if (PowerPrefs.micOn(this)) main.post { listenLoop() }
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        running = false
        snapAnimator?.cancel()
        stopListening()
        dot?.let { runCatching { windowManager.removeView(it) } }
        dot = null
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun startAsForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("dot", "WaveGuard Dot", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val mic = PowerPrefs.micOn(this)
        val note = Notification.Builder(this, "dot")
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle("WaveGuard Dot")
            .setContentText(if (mic) "Mic ON — boliye, command chalega" else "Mic OFF — dot tap karke ON karo")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 34)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        runCatching { startForeground(7, note, type) }
            .onFailure { runCatching { startForeground(7, note) } }
    }

    // ---------------------------------------------------------------- dot view

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private fun showDot() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Dot ke liye 'Display over other apps' permission do — WaveGuard menu se",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val size = dp(56)
        val view = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 24f
            setTextColor(Color.WHITE)
            elevation = dp(8).toFloat()
        }
        val metrics = resources.displayMetrics
        val savedX = PowerPrefs.dotX(this)
        val savedY = PowerPrefs.dotY(this)
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (savedX >= 0) savedX else metrics.widthPixels - size - dp(12)
            y = if (savedY >= 0) savedY else metrics.heightPixels / 3
        }
        params = lp
        dot = view
        attachTouch(view, lp)
        runCatching { windowManager.addView(view, lp) }
            .onFailure { Log.w("WaveGuard", "Dot overlay failed", it); dot = null }
    }

    private fun refreshDot() {
        val view = dot ?: return
        val mic = PowerPrefs.micOn(this)
        view.text = if (mic) "🎤" else "🔇"
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (mic) Color.parseColor("#1E88E5") else Color.parseColor("#616161"))
            setStroke(dp(2), Color.WHITE)
        }
        view.contentDescription = if (mic) "WaveGuard mic on" else "WaveGuard mic off"
        startAsForeground()
    }

    /**
     * Smooth drag: follow the finger 1:1 with raw coordinates and updateViewLayout only
     * (no measure/layout of other views), distinguish tap vs drag by touch slop, then
     * fling + snap to the nearest edge with a decelerating animation.
     */
    private fun attachTouch(view: View, lp: WindowManager.LayoutParams) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var downAt = 0L
        var tracker: VelocityTracker? = null

        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    dragging = false
                    downAt = event.eventTime
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    v.animate().scaleX(1.12f).scaleY(1.12f).setDuration(90).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(event)
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        lp.x = startX + dx.roundToInt()
                        lp.y = startY + dy.roundToInt()
                        runCatching { windowManager.updateViewLayout(v, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    tracker?.addMovement(event)
                    tracker?.computeCurrentVelocity(1000)
                    val vx = tracker?.xVelocity ?: 0f
                    val vy = tracker?.yVelocity ?: 0f
                    tracker?.recycle()
                    tracker = null
                    if (!dragging && event.actionMasked == MotionEvent.ACTION_UP) {
                        if (event.eventTime - downAt > 550) openApp() else toggleMic()
                    } else if (dragging) {
                        snapToEdge(v, lp, vx, vy)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun snapToEdge(view: View, lp: WindowManager.LayoutParams, vx: Float, vy: Float) {
        val metrics = resources.displayMetrics
        val size = lp.width
        val margin = dp(10)
        val leftX = margin
        val rightX = metrics.widthPixels - size - margin
        // Fling direction wins; otherwise nearest edge.
        val targetX = when {
            vx > 900 -> rightX
            vx < -900 -> leftX
            lp.x + size / 2 < metrics.widthPixels / 2 -> leftX
            else -> rightX
        }
        val minY = dp(40)
        val maxY = metrics.heightPixels - size - dp(40)
        val targetY = (lp.y + (vy * 0.12f).roundToInt()).coerceIn(minY, maxY)
        val fromX = lp.x
        val fromY = lp.y
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                lp.x = (fromX + (targetX - fromX) * t).roundToInt()
                lp.y = (fromY + (targetY - fromY) * t).roundToInt()
                runCatching { windowManager.updateViewLayout(view, lp) }
            }
            start()
        }
        PowerPrefs.setDotPosition(this, targetX, targetY)
    }

    private fun openApp() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
    }

    private fun toggleMic() {
        val next = !PowerPrefs.micOn(this)
        PowerPrefs.setMicOn(this, next)
        refreshDot()
        vibrate()
        if (next) {
            speak("Mic on")
            listenLoop()
        } else {
            stopListening()
            speak("Mic off")
        }
    }

    private fun vibrate() {
        runCatching {
            getSystemService(Vibrator::class.java)?.vibrate(
                VibrationEffect.createOneShot(35, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        }
    }

    private fun speak(text: String) {
        if (!ttsReady || text.isBlank()) return
        main.post { if (!destroyed && ttsReady) tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "dot") }
    }

    // ---------------------------------------------------------------- listening

    private fun stopListening() {
        main.post {
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
    }

    /**
     * Listen loop: while mic is ON, recognise one command, run it, listen again.
     * Voice-clean DSP gates the start (only open the recogniser when cleaned audio
     * actually contains speech) so background noise does not trigger commands.
     */
    private fun listenLoop() {
        if (destroyed || !PowerPrefs.micOn(this) || busy) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Mic permission do pehle WaveGuard app me", Toast.LENGTH_LONG).show()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech recognition is phone par available nahi hai", Toast.LENGTH_LONG).show()
            return
        }
        Thread {
            if (PowerPrefs.voiceClean(this)) waitForCleanSpeech()
            main.post { if (!destroyed && PowerPrefs.micOn(this) && !busy) recogniseOnce() }
        }.apply { isDaemon = true; name = "WaveGuard-DotGate"; start() }
    }

    @Suppress("MissingPermission")
    private fun waitForCleanSpeech() {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)
        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf
            )
        }.getOrNull() ?: return
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return
        }
        val cleaner = VoiceClean(sampleRate)
        val buf = ShortArray(1600)
        var hits = 0
        try {
            rec.startRecording()
            val deadline = System.currentTimeMillis() + 20_000
            while (!destroyed && PowerPrefs.micOn(this) && System.currentTimeMillis() < deadline) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) {
                    val cleanedRms = cleaner.process(buf, n)
                    if (cleanedRms > 900f) {
                        if (++hits >= 2) return
                    } else hits = 0
                }
            }
        } catch (_: Exception) {
            // Fall through to recogniser anyway.
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
    }

    private fun recogniseOnce() {
        stopListening()
        val sr = SpeechRecognizer.createSpeechRecognizer(this).also { recognizer = it }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onError(error: Int) {
                if (!destroyed && PowerPrefs.micOn(this@FloatingDotService) && !busy) {
                    main.postDelayed({ listenLoop() }, 600)
                }
            }
            override fun onResults(results: Bundle?) {
                val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty()
                handleHeard(heard)
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            if (PowerPrefs.hindi(this@FloatingDotService)) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
            }
            // Offline basic commands: prefer on-device recognition when available.
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        runCatching { sr.startListening(intent) }
            .onFailure { main.postDelayed({ listenLoop() }, 1000) }
    }

    private fun handleHeard(heardRaw: String) {
        if (destroyed || !PowerPrefs.micOn(this)) return
        var heard = heardRaw.trim()
        if (heard.isEmpty()) {
            main.postDelayed({ listenLoop() }, 400)
            return
        }
        if (PowerPrefs.wakeWord(this)) {
            val wake = Regex("(?i)\\b(?:hey|ok|hi|hello)?\\s*(?:wave\\s?guard|sallu|salu)\\b[,:\\s]*")
            val match = wake.find(heard)
            if (match == null) {
                main.postDelayed({ listenLoop() }, 300)
                return
            }
            heard = heard.removeRange(match.range).trim()
            if (heard.isEmpty()) {
                speak("Yes?")
                main.postDelayed({ listenLoop() }, 700)
                return
            }
        }
        busy = true
        PowerPrefs.addHistory(this, heard)
        Thread {
            try {
                executeCommand(heard)
            } catch (e: Exception) {
                Log.w("WaveGuard", "Dot command failed", e)
            } finally {
                busy = false
                main.postDelayed({ listenLoop() }, 500)
            }
        }.apply { isDaemon = true; name = "WaveGuard-DotCmd"; start() }
    }

    /** Run one spoken command through the existing local engine, then perform its actions. */
    private fun executeCommand(command: String) {
        val metrics = resources.displayMetrics
        LocalAgent.reset()
        val actions: JSONArray = LocalAgent.nextActions(
            this, command, metrics.widthPixels, metrics.heightPixels
        )
        var spoke = false
        for (i in 0 until actions.length()) {
            val action = actions.optJSONObject(i) ?: continue
            when (action.optString("name")) {
                "done" -> {
                    val text = action.optString("text")
                    if (text.isNotBlank()) {
                        speak(text)
                        spoke = true
                    }
                }
                "wait" -> Thread.sleep(action.optLong("ms", 500).coerceIn(50, 3000))
                "key" -> globalKey(action.optString("key"))
                "click" -> tapAt(
                    action.optInt("x", 500) * metrics.widthPixels / 1000,
                    action.optInt("y", 500) * metrics.heightPixels / 1000
                )
                "scroll" -> swipe(
                    metrics.widthPixels / 2,
                    metrics.heightPixels / 2,
                    metrics.widthPixels / 2 - action.optInt("dx", 0) * metrics.widthPixels / 1000,
                    metrics.heightPixels / 2 - action.optInt("dy", 400) * metrics.heightPixels / 1000
                )
                "drag" -> swipe(
                    action.optInt("x", 500) * metrics.widthPixels / 1000,
                    action.optInt("y", 500) * metrics.heightPixels / 1000,
                    action.optInt("x2", 500) * metrics.widthPixels / 1000,
                    action.optInt("y2", 500) * metrics.heightPixels / 1000
                )
                "type" -> typeText(action.optString("text"))
            }
        }
        if (!spoke) speak("Ho gaya")
    }

    private fun globalKey(key: String) {
        val ax = SkydiveWindows.instance ?: return
        val action = when (key.lowercase()) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "screenshot" -> AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT
            "lock" -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            else -> return
        }
        main.post { runCatching { ax.performGlobalAction(action) } }
    }

    private fun tapAt(x: Int, y: Int) {
        val ax = SkydiveWindows.instance ?: return
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        main.post { runCatching { ax.dispatchGesture(gesture, null, null) } }
    }

    private fun swipe(x1: Int, y1: Int, x2: Int, y2: Int) {
        val ax = SkydiveWindows.instance ?: return
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 280))
            .build()
        main.post { runCatching { ax.dispatchGesture(gesture, null, null) } }
    }

    private fun typeText(text: String) {
        val ax = SkydiveWindows.instance ?: return
        main.post {
            runCatching {
                val root = ax.rootInActiveWindow ?: return@runCatching
                val field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return@runCatching
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text
                    )
                }
                field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
        }
    }
}
