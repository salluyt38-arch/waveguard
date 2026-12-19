package com.waveguard.app.skydive

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.KeyEvent
import com.waveguard.app.VisionConfig
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

/** Vision-API driven Android session (MediaProjection JPEG + SpeechRecognizer + VisionAgent). */
internal class VisionSession(
    private val owner: SkydiveForeground,
    private val initialTask: String,
    private val permission: Intent,
    private var size: Pair<Int, Int>,
    private val settings: VisionConfig.Settings,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "WaveGuard-Vision") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    private val agent = VisionAgent(settings)
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var closed = false
    @Volatile private var interrupted = false

    private fun speak(text: String) {
        if (closed || !ttsReady || text.isBlank()) return
        main.post {
            if (!closed && ttsReady) tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "wg")
        }
    }

    fun start() {
        main.post {
            tts = TextToSpeech(owner) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale.getDefault()
                    ttsReady = true
                }
            }
        }
        scope.launch {
            try {
                val manager = owner.getSystemService(MediaProjectionManager::class.java)!!
                val mp = manager.getMediaProjection(Activity.RESULT_OK, permission)
                    ?: error("Screen capture denied")
                projection = mp
                mp.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() { finish(null) }
                }, main)
                createVirtualDisplay(mp, size.first, size.second)
                val voice = initialTask.isEmpty()
                main.post { if (!closed) owner.connected(voice) }
                delay(450)
                if (!voice) {
                    runLoop(initialTask)
                    finish(null)
                    return@launch
                }
                var armed = false
                val am = owner.getSystemService(AudioManager::class.java)
                while (!closed) {
                    val wasMusicPlaying = am?.isMusicActive == true
                    if (!armed && wasMusicPlaying) {
                        if (!waitForSpeech(highThreshold = true)) break
                    }
                    val heard = listenForCommand()
                    if (closed) break
                    if (heard.isNullOrBlank()) {
                        if (wasMusicPlaying && am?.isMusicActive == false) {
                            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
                            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
                            delay(1500)
                        }
                        delay(200)
                        continue
                    }
                    val cmd = extractWakeCommand(heard, armed)
                    if (cmd == null) {
                        armed = false
                        if (wasMusicPlaying && am?.isMusicActive == false) {
                            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
                            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
                            delay(1500)
                        }
                        continue
                    }
                    if (cmd.isEmpty()) {
                        armed = true
                        val epoch = owner.generation
                        if (epoch >= 0) dispatchSync("skydive_label", JSONObject().put("text", "Sallu listening..."), epoch)
                        speak("Yes?")
                        delay(500)
                        continue
                    }
                    armed = false
                    com.waveguard.app.PowerPrefs.addHistory(owner, cmd)
                    val epoch = owner.generation
                    if (epoch >= 0) dispatchSync("skydive_label", JSONObject().put("text", "Sallu: $cmd"), epoch)
                    runLoop(cmd)
                    val lowerCmd = cmd.lowercase()
                    if (wasMusicPlaying && !lowerCmd.contains("pause") && !lowerCmd.contains("mute") &&
                        !lowerCmd.contains("stop") && am?.isMusicActive == false) {
                        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
                        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("WaveGuard", "Vision session failed", e)
                finish(e.message ?: "Vision session failed")
            }
        }
    }

    @Suppress("MissingPermission")
    private suspend fun waitForSpeech(highThreshold: Boolean = false): Boolean {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(3200)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf)
        } catch (_: Exception) {
            return true
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return true
        }
        val threshold = if (highThreshold) 7000 else 1800
        val neededHits = if (highThreshold) 3 else 1
        var hits = 0
        val buf = ShortArray(1600)
        // Voice-clean DSP (Power features): clean the buffer before measuring speech,
        // so fan/traffic noise does not count as a command.
        val cleaner = if (com.waveguard.app.PowerPrefs.voiceClean(owner))
            com.waveguard.app.VoiceClean(sampleRate) else null
        try {
            rec.startRecording()
            while (!closed) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) {
                    cleaner?.process(buf, n)
                    var peak = 0
                    for (i in 0 until n) {
                        val v = kotlin.math.abs(buf[i].toInt())
                        if (v > peak) peak = v
                    }
                    if (peak > threshold) {
                        if (++hits >= neededHits) return true
                    } else {
                        hits = 0
                    }
                }
                delay(40)
            }
            return false
        } catch (_: Exception) {
            return true
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
    }

    private fun extractWakeCommand(heard: String, armed: Boolean): String? {
        // Old wake words kept; "Hey WaveGuard" added (Power features).
        val wake = Regex("(?i)\\b(?:wave\\s?guard|sallu|salu|salloo)\\b")
        if (!wake.containsMatchIn(heard)) return if (armed) heard.trim() else null
        return heard.replace(Regex("(?i).*?\\b(?:hey|ok|hi|hello)?\\s*(?:wave\\s?guard|sallu|salu|salloo)\\b[,:\\s]*"), "").trim()
    }

    private suspend fun listenForCommand(): String? {
        val result = CompletableDeferred<String?>()
        main.post {
            if (closed || !SpeechRecognizer.isRecognitionAvailable(owner)) {
                result.complete(null)
                return@post
            }
            recognizer?.destroy()
            val sr = SpeechRecognizer.createSpeechRecognizer(owner).also { recognizer = it }
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onError(error: Int) { if (!result.isCompleted) result.complete(null) }
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!result.isCompleted) result.complete(text)
                }
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                // Hindi voice commands (Power features); falls back automatically if unavailable.
                if (com.waveguard.app.PowerPrefs.hindi(owner)) {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                }
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
            sr.startListening(intent)
        }
        return try {
            withTimeoutOrNull(15_000) { result.await() }
        } finally {
            main.post { recognizer?.destroy(); recognizer = null }
        }
    }

    private suspend fun runLoop(task: String) {
        LocalAgent.reset()
        var step = 0
        while (!closed && step < 120) {
            step++
            interrupted = false
            val bitmap = captureFrame()
            if (bitmap == null) {
                delay(250)
                continue
            }
            val w = bitmap.width
            val h = bitmap.height
            val epoch = owner.generation
            if (epoch < 0) {
                bitmap.recycle()
                delay(250)
                continue
            }
            main.post { if (!closed) owner.frame(epoch, System.currentTimeMillis(), w, h) }
            val actions = if (settings.provider == VisionConfig.Provider.LOCAL) {
                bitmap.recycle()
                LocalAgent.nextActions(owner, task, w, h)
            } else {
                val instant = if (step == 1) LocalAgent.tryInstant(owner, task, w, h) else null
                if (instant != null) {
                    bitmap.recycle()
                    instant
                } else {
                    val changed = agent.screenChanged(bitmap)
                    val uiTree = runCatching {
                        val bounds = owner.resources.displayMetrics
                        SkydiveWindows.instance?.dumpUiTree(bounds.widthPixels, bounds.heightPixels).orEmpty()
                    }.getOrDefault("")
                    val apps = LocalAgent.listInstalledAppNames(owner)
                    try {
                        agent.nextActions(task, bitmap, changed, uiTree, apps)
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
            if (closed || interrupted) continue
            for (i in 0 until actions.length()) {
                if (closed || interrupted) break
                val action = actions.optJSONObject(i) ?: parseShorthandAction(actions.optString(i)) ?: continue
                val name = action.optString("name")
                if (name == "done") {
                    val summary = action.optString("text").ifBlank { "Done" }
                    dispatchSync("skydive_label", JSONObject().put("text", summary), epoch)
                    speak(summary)
                    delay(800)
                    return
                }
                if (name == "wait") {
                    delay(action.optLong("ms", 800).coerceIn(50, 3000))
                    continue
                }
                val confirmMsg = action.optString("confirm").trim()
                if (confirmMsg.isNotEmpty() && !askFinancialPermission(confirmMsg, epoch)) {
                    dispatchSync("skydive_label", JSONObject().put("text", "Cancelled"), epoch)
                    speak("Cancelled")
                    return
                }
                val ok = executeAction(name, action, w, h, epoch)
                agent.recordAction("$name -> ${if (ok) "ok" else "blocked"}")
                delay(if (name == "click") 700 else 350)
            }
            delay(300)
        }
    }

    private suspend fun askFinancialPermission(desc: String, epoch: Long): Boolean {
        val prompt = "Confirm: $desc? Say Yes or No"
        dispatchSync("skydive_label", JSONObject().put("text", prompt), epoch)
        speak(prompt)
        delay(1800)
        val reply = listenForCommand()?.lowercase().orEmpty()
        return Regex("\\b(?:yes|yeah|yep|haan|ha|karo|confirm|ok|okay|pay|send)\\b").containsMatchIn(reply)
    }

    private fun parseShorthandAction(raw: String): JSONObject? {
        val m = Regex("^([a-zA-Z]+)\\{(.+)\\}$").find(raw.trim()) ?: return null
        val name = m.groupValues[1]
        val arg = m.groupValues[2].trim()
        return when (name) {
            "key" -> JSONObject().put("name", "key").put("key", arg)
            "type" -> JSONObject().put("name", "type").put("text", arg)
            "done" -> JSONObject().put("name", "done").put("text", arg)
            "wait" -> JSONObject().put("name", "wait").put("ms", arg.toLongOrNull() ?: 800L)
            else -> null
        }
    }

    private suspend fun executeAction(name: String, a: JSONObject, w: Int, h: Int, epoch: Long): Boolean {
        fun sx(key: String) = (a.optInt(key, 500).coerceIn(0, 1000) * (w - 1)) / 1000
        fun sy(key: String) = (a.optInt(key, 500).coerceIn(0, 1000) * (h - 1)) / 1000
        return when (name) {
            "click" -> dispatchSync("click", JSONObject().put("x", sx("x")).put("y", sy("y")).put("mouse_button", "left"), epoch)
            "rightClick" -> dispatchSync("click", JSONObject().put("x", sx("x")).put("y", sy("y")).put("mouse_button", "right"), epoch)
            "doubleClick" -> {
                val p = JSONObject().put("x", sx("x")).put("y", sy("y")).put("mouse_button", "left")
                dispatchSync("click", p, epoch) && run { delay(60); dispatchSync("click", p, epoch) }
            }
            "drag" -> dispatchSync("drag", JSONObject()
                .put("from_x", sx("x")).put("from_y", sy("y"))
                .put("to_x", sx("x2")).put("to_y", sy("y2")), epoch)
            "scroll" -> {
                val cx = sx("x")
                val cy = sy("y")
                val dx = (a.optInt("dx", 0) * w / 1000).coerceIn(-(w / 2), w / 2)
                val dy = (a.optInt("dy", 400) * h / 1000).coerceIn(-(h / 2), h / 2)
                dispatchSync("drag", JSONObject()
                    .put("from_x", cx).put("from_y", cy)
                    .put("to_x", (cx - dx).coerceIn(0, w - 1))
                    .put("to_y", (cy - dy).coerceIn(0, h - 1)), epoch)
            }
            "type" -> dispatchSync("type_text", JSONObject().put("text", a.optString("text")), epoch)
            "key" -> dispatchSync("press_key", JSONObject().put("key", a.optString("key")), epoch)
            "launch" -> LocalAgent.launchApp(owner, a.optString("app"))
            "open_url" -> runCatching {
                val raw = a.optString("url").trim()
                val full = if (raw.startsWith("http")) raw else "https://$raw"
                owner.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(full))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
            else -> false
        }
    }

    private suspend fun dispatchSync(method: String, params: JSONObject, epoch: Long): Boolean {
        val done = CompletableDeferred<Boolean>()
        params.put("input_window", epoch)
        main.post {
            if (closed) done.complete(false)
            else owner.dispatch(method, params) { ok -> done.complete(ok) }
        }
        return withTimeoutOrNull(5_000) { done.await() } ?: false
    }

    private fun createVirtualDisplay(mp: MediaProjection, w: Int, h: Int) {
        display?.release()
        reader?.close()
        val ir = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = ir
        display = mp.createVirtualDisplay(
            "WaveGuard", w, h, owner.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, ir.surface, null, main
        )
    }

    private fun captureFrame(): Bitmap? {
        val ir = reader ?: return null
        val image = ir.acquireLatestImage() ?: return null
        return image.use { img ->
            val plane = img.planes[0]
            val stride = plane.rowStride / plane.pixelStride
            val raw = Bitmap.createBitmap(stride, img.height, Bitmap.Config.ARGB_8888)
            raw.copyPixelsFromBuffer(plane.buffer)
            if (stride == img.width) raw
            else Bitmap.createBitmap(raw, 0, 0, img.width, img.height).also { raw.recycle() }
        }
    }

    fun resize(next: Pair<Int, Int>) {
        scope.launch {
            if (closed || next == size) return@launch
            size = next
            projection?.let { createVirtualDisplay(it, next.first, next.second) }
        }
    }

    fun interrupt() {
        interrupted = true
    }

    private fun finish(reason: String?) {
        main.post { if (!closed) owner.end(reason) }
    }

    override fun close() {
        closed = true
        main.post {
            recognizer?.destroy(); recognizer = null
            tts?.stop(); tts?.shutdown(); tts = null
        }
        scope.launch {
            display?.release()
            reader?.close()
            projection?.stop()
            worker.close()
        }
    }
}
