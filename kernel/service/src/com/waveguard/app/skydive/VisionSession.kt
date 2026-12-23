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
import com.waveguard.app.CommandHistory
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
    private val execScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val commandQueue = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    private val agent = VisionAgent(settings)
    private val bgWeb = BackgroundWebAgent(owner)
    private val cachedApps by lazy { LocalAgent.listInstalledAppNames(owner) }
    @Volatile private var taskJob: Job? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var lastFrame: Bitmap? = null
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var ttsPending = false
    @Volatile private var closed = false
    @Volatile private var interrupted = false
    @Volatile private var micMuted = false
    @Volatile private var pauseVoiceLoop = false

    fun toggleMic(): Boolean {
        micMuted = !micMuted
        if (micMuted) {
            main.post { recognizer?.cancel(); recognizer?.destroy(); recognizer = null }
        }
        return micMuted
    }

    private fun speak(text: String) {
        if (closed || !ttsReady || text.isBlank()) return
        ttsPending = true
        main.post {
            ttsPending = false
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
                execScope.launch {
                    for (cmd in commandQueue) {
                        if (closed) break
                        val wasMusic = am?.isMusicActive == true
                        val job = launch {
                            try {
                                runLoop(cmd)
                            } catch (_: CancellationException) {
                            } catch (e: Exception) {
                                Log.w("WaveGuard", "Task error", e)
                            }
                        }
                        taskJob = job
                        job.join()
                        if (taskJob === job) taskJob = null
                        val lowerCmd = cmd.lowercase()
                        if (commandQueue.isEmpty && wasMusic && !lowerCmd.contains("pause") &&
                            !lowerCmd.contains("mute") && !lowerCmd.contains("stop") && am?.isMusicActive == false) {
                            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
                            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
                        }
                    }
                }
                while (!closed) {
                    if (micMuted || pauseVoiceLoop) {
                        delay(150)
                        continue
                    }
                    waitTtsFinish()
                    val wasMusicPlaying = am?.isMusicActive == true
                    if (!armed && wasMusicPlaying) {
                        if (!waitForSpeech(highThreshold = true)) break
                    }
                    if (micMuted || pauseVoiceLoop) continue
                    val candidates = listenForCandidates()
                    if (closed || pauseVoiceLoop) continue
                    if (candidates.isEmpty()) {
                        if (wasMusicPlaying && am?.isMusicActive == false && taskJob?.isActive != true) {
                            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
                            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
                            delay(1000)
                        }
                        delay(150)
                        continue
                    }
                    val cmd = candidates.firstNotNullOfOrNull { extractWakeCommand(it, armed) }
                    if (cmd == null) {
                        armed = false
                        if (wasMusicPlaying && am?.isMusicActive == false && taskJob?.isActive != true) {
                            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
                            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
                            delay(1000)
                        }
                        continue
                    }
                    if (cmd.isEmpty()) {
                        armed = true
                        dispatchSync("skydive_label", JSONObject().put("text", "Sallu listening..."), owner.generation)
                        speak("Yes?")
                        delay(400)
                        continue
                    }
                    armed = false
                    val lowerCmd = cmd.lowercase().trim()
                    if (lowerCmd in setOf("stop", "ruko", "cancel", "band karo", "bas", "thamo", "chup")) {
                        while (commandQueue.tryReceive().isSuccess) {}
                        agent.cancelActiveRequest()
                        taskJob?.cancel()
                        taskJob = null
                        dispatchSync("skydive_label", JSONObject().put("text", "Stopped"), owner.generation)
                        speak("Stopped")
                        continue
                    }
                    // Instant barge-in: cancel any active/stuck task so the new command runs immediately!
                    if (taskJob?.isActive == true) {
                        while (commandQueue.tryReceive().isSuccess) {}
                        agent.cancelActiveRequest()
                        taskJob?.cancel()
                        taskJob = null
                    }
                    dispatchSync("skydive_label", JSONObject().put("text", "Sallu: $cmd"), owner.generation)
                    commandQueue.trySend(cmd)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("WaveGuard", "Vision session failed", e)
                finish(e.message ?: "Vision session failed")
            }
        }
    }

    private suspend fun waitTtsFinish() {
        var waited = 0
        while (!closed && waited < 3000) {
            val speaking = CompletableDeferred<Boolean>()
            main.post { speaking.complete(tts?.isSpeaking == true) }
            if (!ttsPending && !speaking.await()) break
            delay(150)
            waited += 150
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
        val neededHits = if (highThreshold) 2 else 1
        var hits = 0
        val buf = ShortArray(800)
        try {
            rec.startRecording()
            while (!closed && !micMuted && !pauseVoiceLoop) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) {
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
        val wake = Regex("(?i)(?:^|\\s)(?:sallu|salu|salloo|saloo|shalu|shallo|सल्लू|सलू|सल्लु|शालू)(?=\\s|,|:|$)")
        if (!wake.containsMatchIn(heard)) return if (armed) heard.trim() else null
        return heard.replace(Regex("(?i)^.*?(?:^|\\s)(?:hey|ok|hi|hello|अरे|हे)?\\s*(?:sallu|salu|salloo|saloo|shalu|shallo|सल्लू|सलू|सल्लु|शालू)(?:\\s|,|:)*"), "").trim()
    }

    private suspend fun listenForCommand(): String? = listenForCandidates().firstOrNull()

    private suspend fun listenForCandidates(): List<String> {
        val result = CompletableDeferred<Pair<List<String>, Int>>()
        var lastPartial: String? = null
        val am = owner.getSystemService(AudioManager::class.java)
        var mutedSys = false
        var mutedNotif = false
        main.post {
            if (closed || !SpeechRecognizer.isRecognitionAvailable(owner)) {
                result.complete(emptyList<String>() to 0)
                return@post
            }
            runCatching {
                if (am != null && !am.isStreamMute(AudioManager.STREAM_SYSTEM)) {
                    am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_MUTE, 0)
                    mutedSys = true
                }
                if (am != null && !am.isStreamMute(AudioManager.STREAM_NOTIFICATION)) {
                    am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_MUTE, 0)
                    mutedNotif = true
                }
            }
            recognizer?.destroy()
            val sr = SpeechRecognizer.createSpeechRecognizer(owner).also { recognizer = it }
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {
                    val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!p.isNullOrBlank()) lastPartial = p
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onError(error: Int) {
                    val fallback = lastPartial?.let { listOf(it) }.orEmpty()
                    if (!result.isCompleted) result.complete(fallback to error)
                }
                override fun onResults(results: Bundle?) {
                    val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    if (!result.isCompleted) result.complete(list to 0)
                }
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
            sr.startListening(intent)
        }
        return try {
            val pair = withTimeoutOrNull(8_000) { result.await() }
            if (pair == null) {
                delay(250)
                lastPartial?.let { listOf(it) }.orEmpty()
            } else {
                if (pair.first.isEmpty() && (pair.second == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        pair.second == SpeechRecognizer.ERROR_AUDIO || pair.second == SpeechRecognizer.ERROR_CLIENT)) {
                    delay(500)
                }
                pair.first
            }
        } finally {
            main.post {
                recognizer?.destroy(); recognizer = null
                runCatching {
                    if (mutedSys) am?.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_UNMUTE, 0)
                    if (mutedNotif) am?.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0)
                }
            }
        }
    }

    private suspend fun runLoop(task: String) {
        val lowerTask = task.lowercase()
        if (lowerTask.contains("background me") || lowerTask.contains("background mein") || lowerTask.contains("in background")) {
            val urlMatch = Regex("\\b([a-z0-9-]+\\.(?:com|in|org|net|io|ai|co|gov|edu)(?:/[^\\s]*)?)\\b").find(lowerTask)
            val query = lowerTask.replace(Regex("\\b(?:background me|background mein|in background|kholo|open|search|karo|pe|par)\\b"), " ")
                .replace(Regex("\\s+"), " ").trim()
            val targetUrl = urlMatch?.groupValues?.get(1)
                ?: ("https://www.google.com/search?q=" + android.net.Uri.encode(query.ifEmpty { task }))
            if (settings.provider == VisionConfig.Provider.LOCAL) {
                val summary = bgWeb.openAndRead(targetUrl)
                CommandHistory.add(owner, task, summary)
                dispatchSync("skydive_label", JSONObject().put("text", summary), owner.generation)
                speak(summary)
                return
            }
            bgWeb.openUrl(targetUrl)
            for (bgStep in 1..10) {
                if (closed) break
                val dom = bgWeb.extractDom()
                val bgActions = runCatching { agent.nextBackgroundActions(task, dom) }.getOrNull() ?: break
                if (bgActions.length() == 0) break
                for (i in 0 until bgActions.length()) {
                    val a = bgActions.optJSONObject(i) ?: continue
                    when (a.optString("name")) {
                        "open_url" -> bgWeb.openUrl(a.optString("url"))
                        "js_type" -> bgWeb.actDom("js_type", a.optInt("idx"), a.optString("text"))
                        "js_click" -> bgWeb.actDom("js_click", a.optInt("idx"))
                        "wait" -> delay(a.optLong("ms", 800).coerceIn(50, 3000))
                        "done" -> {
                            val summary = a.optString("text").ifBlank { "Background task done" }
                            CommandHistory.add(owner, task, summary)
                            dispatchSync("skydive_label", JSONObject().put("text", summary), owner.generation)
                            speak(summary)
                            return
                        }
                    }
                }
                delay(400)
            }
            val fallback = bgWeb.openAndRead(targetUrl)
            CommandHistory.add(owner, task, fallback)
            dispatchSync("skydive_label", JSONObject().put("text", fallback), owner.generation)
            speak(fallback)
            return
        }
        LocalAgent.reset()
        agent.clearHistory()
        var step = 0
        var emptyCount = 0
        interrupted = false
        while (!closed && !interrupted && step < 120) {
            val bitmap = captureFrame()
            if (bitmap == null) {
                delay(250)
                continue
            }
            step++
            val w = bitmap.width
            val h = bitmap.height
            val epoch = owner.generation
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
                        val bounds = LocalAgent.screenBounds(owner)
                        SkydiveWindows.instance?.dumpUiTree(bounds.width(), bounds.height()).orEmpty()
                    }.getOrDefault("")
                    val apps = cachedApps
                    try {
                        agent.nextActions(task, bitmap, changed, uiTree, apps)
                    } catch (e: Exception) {
                        val err = e.message ?: "Vision failed"
                        CommandHistory.add(owner, task, err)
                        dispatchSync("skydive_label", JSONObject().put("text", err), epoch)
                        speak(err)
                        return
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
            if (actions.length() == 0) {
                if (++emptyCount >= 3) {
                    val msg = "Could not decide next step"
                    CommandHistory.add(owner, task, msg)
                    dispatchSync("skydive_label", JSONObject().put("text", msg), epoch)
                    speak(msg)
                    return
                }
                delay(400)
                continue
            }
            emptyCount = 0
            for (i in 0 until actions.length()) {
                if (closed) break
                val action = actions.optJSONObject(i) ?: parseShorthandAction(actions.optString(i)) ?: continue
                val name = action.optString("name")
                if (name == "read_screen") {
                    val summary = SkydiveWindows.instance?.dumpVisibleText().orEmpty().ifBlank { "Nothing readable on screen" }
                    CommandHistory.add(owner, task, summary)
                    dispatchSync("skydive_label", JSONObject().put("text", summary), epoch)
                    speak(summary)
                    delay(800)
                    return
                }
                if (name == "done") {
                    val summary = action.optString("text").ifBlank { "Done" }
                    CommandHistory.add(owner, task, summary)
                    dispatchSync("skydive_label", JSONObject().put("text", summary), epoch)
                    speak(summary)
                    return
                }
                if (name == "wait") {
                    delay(action.optLong("ms", 500).coerceIn(50, 2500))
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
                delay(when (name) {
                    "launch", "open_url" -> 850L
                    "click", "click_text" -> 450L
                    else -> 150L
                })
            }
            delay(100)
        }
    }

    private suspend fun askFinancialPermission(desc: String, epoch: Long): Boolean {
        pauseVoiceLoop = true
        main.post { recognizer?.cancel(); recognizer?.destroy(); recognizer = null }
        return try {
            val prompt = "Confirm: $desc? Say Yes or No"
            dispatchSync("skydive_label", JSONObject().put("text", prompt), epoch)
            speak(prompt)
            delay(400)
            waitTtsFinish()
            val reply = listenForCommand()?.lowercase().orEmpty()
            Regex("\\b(?:yes|yeah|yep|haan|ha|karo|confirm|ok|okay|pay|send)\\b").containsMatchIn(reply)
        } finally {
            pauseVoiceLoop = false
        }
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
            "cursor" -> dispatchSync("skydive_cursor", JSONObject().put("x", sx("x")).put("y", sy("y")), epoch)
            "ink" -> {
                val stroke = org.json.JSONArray()
                    .put(org.json.JSONArray().put(sx("x")).put(sy("y")))
                    .put(org.json.JSONArray().put(sx("x2")).put(sy("y2")))
                dispatchSync("skydive_ink", JSONObject().put("strokes", org.json.JSONArray().put(stroke)), epoch)
            }
            "click" -> dispatchSync("click", JSONObject().put("x", sx("x")).put("y", sy("y")).put("mouse_button", "left"), epoch)
            "click_text" -> {
                val bounds = LocalAgent.screenBounds(owner)
                val pos = LocalAgent.findNodeCenter(a.optString("text"), bounds.width(), bounds.height())
                if (pos != null) {
                    val px = (pos.first * (w - 1)) / 1000
                    val py = (pos.second * (h - 1)) / 1000
                    dispatchSync("click", JSONObject().put("x", px).put("y", py).put("mouse_button", "left"), epoch)
                } else false
            }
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
            "call" -> LocalAgent.placeCall(owner, a.optString("target"))
            "open_url" -> run {
                val raw = a.optString("url").trim()
                val full = if (raw.contains("://") || raw.startsWith("tel:") || raw.startsWith("mailto:")) raw else "https://$raw"
                LocalAgent.startActivitySafe(owner, Intent(Intent.ACTION_VIEW, android.net.Uri.parse(full)))
            }
            else -> false
        }
    }

    private suspend fun dispatchSync(method: String, params: JSONObject, epoch: Long): Boolean {
        val done = CompletableDeferred<Boolean>()
        params.put("input_window", epoch)
        params.put("direct", true)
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
        val image = ir.acquireLatestImage()
        if (image != null) {
            val fresh = image.use { img ->
                val plane = img.planes[0]
                val stride = plane.rowStride / plane.pixelStride
                val raw = Bitmap.createBitmap(stride, img.height, Bitmap.Config.ARGB_8888)
                raw.copyPixelsFromBuffer(plane.buffer)
                if (stride == img.width) raw
                else Bitmap.createBitmap(raw, 0, 0, img.width, img.height).also { raw.recycle() }
            }
            lastFrame?.recycle()
            lastFrame = fresh
        }
        return lastFrame?.let { if (!it.isRecycled) it.copy(Bitmap.Config.ARGB_8888, false) else null }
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
        commandQueue.close()
        taskJob?.cancel()
        execScope.cancel()
        bgWeb.close()
        main.post {
            recognizer?.destroy(); recognizer = null
            tts?.stop(); tts?.shutdown(); tts = null
        }
        scope.launch {
            display?.release()
            reader?.close()
            lastFrame?.recycle(); lastFrame = null
            projection?.stop()
            worker.close()
        }
    }
}
