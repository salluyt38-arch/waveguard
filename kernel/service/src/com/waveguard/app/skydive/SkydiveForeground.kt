package com.waveguard.app.skydive

import android.accessibilityservice.AccessibilityService
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.*
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import com.waveguard.app.MainActivity
import com.waveguard.app.R
import com.waveguard.app.StartWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

class SkydiveForeground : android.app.Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
    }
    private val main = Handler(Looper.getMainLooper())
    private val timing by lazy { JSONObject(assets.open("skydive/timing.json").bufferedReader()
        .use { it.readText() }) }
    private val transport get() = timing.getJSONObject("transport")
    val handshake get() = transport.getInt("skydiveHandshakeMs")
    private val deadline = Runnable { end("Connection timed out") }
    private val start = SystemClock.elapsedRealtime()
    private lateinit var ax: SkydiveWindows
    private lateinit var screen: Rect
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var peer: SkydivePeer? = null
    private var vision: VisionSession? = null
    private var target: SkydiveWindows.Target? = null
    private var serial = 0L
    private var w = 0
    private var h = 0
    private var count = 0
    // Use the encoder clock. Main-thread delivery can batch several callbacks.
    private var secondStart = 0L
    private var inSecond = 0
    private var peak = 0
    @Volatile var generation = -1L
        private set
    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (vision == null) end("Screen locked")
        }
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { end(); stopSelf(); return START_NOT_STICKY }
        if (active != null) return START_NOT_STICKY
        val projection = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra("projection", Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra("projection")
        }
        val task = intent?.getStringExtra("task")
        val access = SkydiveWindows.instance
        if (access == null || task == null || projection == null) { stopSelf(); return START_NOT_STICKY }
        ax = access
        ax.dismissEndAlert()
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, "session").setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active)).setContentText("Tap to stop sharing and control")
            .setContentIntent(stop).setOngoing(true).build()
        val audio = if (task.isEmpty()) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or audio)
        current.value = this
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF))
        }
        try {
            screen = LocalAgent.screenBounds(ax)
            val visionSettings = com.waveguard.app.VisionConfig(this).load()
            controls = SkydiveOverlays(ax, timing.getJSONObject("overlay").getLong("announcementMs"),
                if (visionSettings != null && task.isEmpty()) ({ vision?.toggleMic() == true }) else null)
            gesture = SkydiveGesture(ax, screen, controls!!, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            check(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            if (visionSettings != null) {
                vision = VisionSession(this, task, projection, captureSize(), visionSettings).also { it.start() }
                main.postDelayed(deadline, handshake.toLong())
            } else {
                peer = SkydivePeer(this, task, projection, captureSize()).also { it.start() }
                main.postDelayed(deadline, handshake.toLong())
                main.postDelayed({ end(getString(R.string.pill_timeout), timedOut = true) },
                    transport.getLong("skydiveCallMs"))
            }
        } catch (_: Exception) { end("Could not start screen sharing. Check app control and try again.") }
        return START_NOT_STICKY
    }

    fun connected(voice: Boolean) {
        if (active !== this) return
        main.removeCallbacks(deadline)
        controls?.connected(voice)
        MainActivity.update(getString(if (voice) R.string.listening else R.string.working))
        observe()
        Log.i("WaveGuard", "Connected in ${SystemClock.elapsedRealtime()-start} ms")
    }

    private fun captureSize() = SkydiveVideo.captureSize(screen.width(), screen.height())

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this) return
        val bounds = LocalAgent.screenBounds(ax)
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        if (!resized && target == next) return
        if (resized) {
            // The gesture mapper shares this Rect. Invalidate old coordinates even
            // when the same app and focused view survive rotation.
            screen.set(bounds)
            w = 0
            h = 0
            peer?.resize(captureSize())
            vision?.resize(captureSize())
        }
        controls?.targetChanged(next != null)
        target = next
        interruptInput()
    }

    fun interruptInput() {
        generation = if (target == null) -1L else ++serial
        gesture?.cancel()
        peer?.interrupt()
        vision?.interrupt()
    }

    fun frame(epoch: Long, stamp: Long, width: Int, height: Int): Boolean {
        if (active !== this || epoch != generation || epoch < 0) return false
        // The encoder can still have a picture from the previous orientation queued.
        if ((width > height) != (screen.width() > screen.height())) return false
        if (w != 0 && (w != width || h != height)) {
            end("Video resolution changed")
            return false
        }
        w = width
        h = height
        if (stamp - secondStart >= 1000) {
            secondStart = stamp
            inSecond = 0
        }
        peak = maxOf(peak, ++inSecond)
        if (++count == 1) Log.i("WaveGuard", "First picture ${w}x$h in ${SystemClock.elapsedRealtime()-start} ms")
        return true
    }

    fun dispatch(method: String, p: JSONObject, done: (Boolean) -> Unit) {
        if (active !== this) return done(false)
        if (method == "drag" && p.optString("phase") == "cancel") {
            gesture?.cancel(p.optLong("gesture_id", -1))
            return done(true)
        }
        val direct = p.optBoolean("direct", false)
        observe()
        val window = target
        if (!direct) {
            if (window == null || p.optLong("input_window", -1) != generation || w == 0) return done(false)
        }
        val cw = if (w > 0) w else captureSize().first
        val ch = if (h > 0) h else captureSize().second
        // Shortcuts and typing can start an action without moving the pointer.
        if (method == "press_key" || method == "type_text") controls?.dismissGreeting()
        try {
            when (method) {
                "skydive_label" -> done(controls?.announce(p.getString("text")) == true)
                "skydive_ink" -> done(controls?.draw(p, cw, ch) == true)
                "type_text" -> {
                    val txt = p.getString("text")
                    val ok = (window != null && SkydiveEditor.apply(ax, window, p, txt)) ||
                        (direct && typeDirect(txt))
                    done(ok)
                }
                "press_key" -> done(when (p.getString("key").lowercase()) {
                    "back","esc","escape","browser_back","browserback","alt+left" ->
                        ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    "home" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                    "recents" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                    "notifications" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                    "screenshot" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)
                    "lock" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
                    "enter","return" -> {
                        val handled = window != null && SkydiveEditor.apply(ax, window, p, null)
                        if (handled) true else performEnterDirect()
                    }
                    "spotlight" -> {
                        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                        val pkg = home?.activityInfo?.packageName ?: return done(false)
                        ax.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    }
                    else -> window != null && SkydiveEditor.apply(ax, window, p, null)
                })
                else -> gesture!!.apply(method, p, cw, ch, done)
            }
        } catch (_: Exception) { done(false) }
    }

    private fun typeDirect(text: String): Boolean {
        val ime = ax.inputMethod
        val info = ime?.currentInputEditorInfo
        if (ime != null && ime.currentInputStarted && (info == null || !SkydiveEditor.sensitive(info.inputType))) {
            val conn = ime.currentInputConnection
            if (conn != null) {
                conn.commitText(text, 1, null)
                return true
            }
        }
        val node = ax.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findEditableNode(ax.rootInActiveWindow)
            ?: return false
        if (!node.isEditable || node.isPassword || SkydiveEditor.sensitive(node.inputType)) return false
        if (!node.isFocused) node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS)
        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val combined = if (existing.isEmpty()) text else "$existing$text"
        val args = Bundle().apply {
            putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, combined)
        }
        return node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findEditableNode(root: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? {
        if (root == null) return null
        val q = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        q.add(root)
        var checked = 0
        while (q.isNotEmpty() && checked < 80) {
            checked++
            val n = q.removeFirst()
            if (n.isVisibleToUser && n.isEditable && !n.isPassword) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let(q::addLast)
        }
        return null
    }

    private fun performEnterDirect(): Boolean {
        val ime = ax.inputMethod ?: return false
        val info = ime.currentInputEditorInfo ?: return false
        val action = info.imeOptions and android.view.inputmethod.EditorInfo.IME_MASK_ACTION
        val targetAction = if (action != android.view.inputmethod.EditorInfo.IME_ACTION_NONE &&
            action != android.view.inputmethod.EditorInfo.IME_ACTION_UNSPECIFIED) action
        else android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        return ime.currentInputConnection?.let { it.performEditorAction(targetAction); true } ?: false
    }

    fun end(reason: String? = null, timedOut: Boolean = false, accessDenied: Boolean = false) {
        if (active !== this) return
        current.value = null
        ax.clearBinding()
        generation = -1
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        unregisterReceiver(locked)
        peer?.close()
        vision?.close()
        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (e: RuntimeException) {
            Log.w("WaveGuard", "Could not show timeout message", e)
            false
        }
        if (!pillShown) controls?.close()
        StartWidget.refresh(this)
        if (reason == null && count > 0) StartWidget.sessionCompleted(this)
        if (accessDenied) {
            MainActivity.skydiveDenied()
            // We sent the user home for startup. Don't interrupt another app
            // if they moved on while waiting for the server.
            runCatching {
                val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                val launcher = packageManager.resolveActivity(home, 0)?.activityInfo?.packageName
                if (launcher != null && ax.target()?.app == launcher) {
                    ax.startActivity(Intent(ax, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }.onFailure { Log.w("WaveGuard", "Could not return to WaveGuard") }
        } else MainActivity.update(reason.orEmpty())
        val message = reason ?: "Session ended"
        if (reason != null && !pillShown && !accessDenied) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        Log.i("WaveGuard", "$message · $count usable frames · peak $peak in one second")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() { end(); super.onDestroy() }
}
