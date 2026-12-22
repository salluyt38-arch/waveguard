package com.waveguard.app

import android.Manifest
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.DecelerateInterpolator
import android.widget.*
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import com.waveguard.app.art.*
import com.waveguard.app.skydive.SkydiveForeground
import com.waveguard.app.skydive.SkydiveWindows
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import java.net.UnknownHostException

class MainActivity : ComponentActivity() {
    // Only the state-checked loopback request can authenticate the user.
    private val authTab = AuthTabIntent.registerActivityResultLauncher(this) { result ->
        if (result.resultCode == AuthTabIntent.RESULT_CANCELED) cancelCallback?.invoke()
    }
    private enum class Page { WELCOME, SIGN_IN, ACCESS, HOME }
    private val login by lazy { ChatLogin(applicationContext) }
    private val vision by lazy { VisionConfig(applicationContext) }
    private val accountReady get() = vision.configured || login.signedIn
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val live get() = SkydiveForeground.active != null
    private val connected get() = SkydiveWindows.instance != null
    private val controls by lazy { ComponentName(this, SkydiveWindows::class.java) }
    // A service can still be enabled while Android is rebinding it after an update.
    private val controlsEnabled get() = connected || isServiceEnabled(contentResolver, controls)
    private val controlsWait = ControlsWait()
    private val main = Handler(Looper.getMainLooper())
    private val reconnectTimeout = Runnable { refresh() }
    private val back: Any? = if (Build.VERSION.SDK_INT >= 33) OnBackInvokedCallback { goBack() } else null
    private lateinit var container: ScrollView
    private lateinit var pages: FrameLayout
    private val current get() = pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page
    private var unwrapped = false
    private var awaitingLogin = false
    private enum class AccessStep { INTRO, GUIDE, RETRY }
    private var accessStep = AccessStep.INTRO
    private var accessDenied = false
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(520)) / 2).coerceAtLeast(0)
                v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                insets
            }
        }
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        setContentView(container)
        unwrapped = state?.getBoolean("unwrapped") == true
        awaitingLogin = state?.getBoolean("awaitingLogin") ?: signing
        accessStep = state?.getString("accessStep")?.let(AccessStep::valueOf) ?: AccessStep.INTRO
        pendingStart = state?.getBoolean("pendingStart") == true
        controlsWait.deadline = state?.getLong("controlsDeadline") ?: 0L
        accessDenied = state?.getBoolean("accessDenied") == true
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)
        val saved = state?.getString("page")?.let(Page::valueOf)
        show(when {
            live -> Page.HOME
            saved != null -> saved
            !setup.getBoolean("welcomed", false) -> Page.WELCOME
            !accountReady -> Page.SIGN_IN
            !setup.getBoolean("finished", false) -> Page.ACCESS
            else -> Page.HOME
        })
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("unwrapped", (current as? WelcomeView)?.unwrapped ?: unwrapped)
        out.putBoolean("awaitingLogin", awaitingLogin)
        out.putString("accessStep", accessStep.name)
        out.putBoolean("accessDenied", accessDenied)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart)
        out.putLong("controlsDeadline", controlsWait.deadline)
    }

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        val intro = (current as? WelcomeView)?.takeIf {
            next == Page.SIGN_IN && it.width > 0 && ValueAnimator.areAnimatorsEnabled()
        }
        if (intro == null) pages.removeAllViews()
        val screen = when (next) {
            Page.WELCOME -> WelcomeView(this, unwrapped) {
                unwrapped = true
                setup.edit().putBoolean("welcomed", true).apply()
                show(Page.SIGN_IN)
            }
            Page.SIGN_IN -> SetupView(this, false, ::goBack, {
                if (accountReady) show(if (setup.getBoolean("finished", false)) Page.HOME else Page.ACCESS)
                else configureVision()
            }) {}
            Page.ACCESS -> SetupView(this, true, ::goBack, ::enableAccess, ::skip)
            Page.HOME -> HomeView(this, {
                if (live) SkydiveForeground.active?.end() else startVoice()
            }, ::options) { configureVision() }
        }
        pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
        if (intro != null) {
            // Cover the greeting in place. Joy stays at his final pose until the new page passes.
            intro.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            screen.setBackgroundColor(Color.BLACK)
            screen.translationX = intro.width.toFloat()
            screen.animate().translationX(0f).setDuration(300).setInterpolator(DecelerateInterpolator())
                .withEndAction { pages.removeView(intro) }.start()
        }
        container.scrollTo(0, 0)
        if (Build.VERSION.SDK_INT >= 33 && back is OnBackInvokedCallback) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
            if (next == Page.SIGN_IN || next == Page.ACCESS)
                onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        }
        refresh()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (Build.VERSION.SDK_INT < 33 && (page == Page.SIGN_IN || page == Page.ACCESS)) goBack()
        else super.onBackPressed()
    }

    private fun goBack() {
        when (page) {
            Page.SIGN_IN -> { unwrapped = true; show(Page.WELCOME) }
            Page.ACCESS -> {
                if (accessStep != AccessStep.INTRO && controlsEnabled) return finishSetup()
                when (accessStep) {
                    AccessStep.RETRY -> showAccessGuide()
                    AccessStep.GUIDE -> {
                        accessStep = AccessStep.INTRO
                        show(Page.ACCESS, rebuild = true)
                    }
                    AccessStep.INTRO -> if (pendingStart) skip() else show(Page.SIGN_IN)
                }
            }
            else -> Unit
        }
    }

    private fun refresh() {
        if (page == Page.HOME && denialPending && !live) {
            denialPending = false
            accessDenied = true
            widgetStart = false
            pendingStart = false
            controlsWait.deadline = 0L
            awaitingLogin = false
            signInError = null
            offerWidget = false
        }
        if (page == Page.SIGN_IN && awaitingLogin && login.signedIn) {
            awaitingLogin = false
            return show(Page.ACCESS)
        }
        if ((page == Page.ACCESS || page == Page.HOME) && !accountReady && !live) {
            pendingStart = false
            controlsWait.deadline = 0L
            return show(Page.SIGN_IN)
        }
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) return finishSetup()
        when (val view = current) {
            is SetupView -> if (page == Page.SIGN_IN) {
                val title = "Powered by Sallu Jasim"
                if (finishingLogin) view.show(title, getString(R.string.sharing_notice), "Finishing sign-in…", busy = true)
                else if (signing) view.show(title, "Finish sign-in in your browser, then return here.",
                    if (browserUrl == null) "Opening sign-in…" else "Continue sign-in", busy = browserUrl == null)
                else view.show(title,
                    signInError ?: getString(R.string.sharing_notice),
                    if (accountReady) "Continue" else "Set up AI API Key")
            } else {
                val title = "I can use any app you ask me to"
                val controls = getString(R.string.controls_name)
                if (controlsEnabled) view.show(title, "You can turn off $controls in Accessibility at any time.", "Continue")
                else if (accessStep != AccessStep.INTRO)
                    view.showAccessHelp(accessStep == AccessStep.RETRY, ::openAppInfo, ::showAccessGuide)
                else view.show(title, getString(R.string.enable_controls, controls),
                    "Enable app access", canSkip = true)
            }
            is HomeView -> {
                if (accessDenied && !live) {
                    if (!awaitingLogin || signing || signInError != null) {
                        return view.showAccessDenied(signing, finishingLogin, browserUrl != null, signInError, ::signIn)
                    }
                    awaitingLogin = false
                    accessDenied = false
                }
                if (controlsWait.deadline != 0L && visible.value === this) {
                    main.removeCallbacks(reconnectTimeout)
                    when (controlsWait.advance(SystemClock.uptimeMillis(), connected, controlsEnabled)) {
                        ControlsWait.Result.ENABLE -> return show(Page.ACCESS)
                        ControlsWait.Result.WAIT -> main.postAtTime(reconnectTimeout, controlsWait.deadline)
                        ControlsWait.Result.READY -> requestVoicePermissions()
                        ControlsWait.Result.TIMEOUT -> {
                            pendingStart = false
                            message = getString(R.string.controls_timeout)
                        }
                        ControlsWait.Result.IDLE -> Unit
                    }
                }
                if (!widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                val status = if (controlsWait.deadline != 0L) getString(R.string.controls_wait) else message
                view.show(live, pendingStart, status, if (offerWidget) ::addWidget else null)
            }
        }
    }

    private fun browse(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
        }
    }

    private fun openSignIn(uri: Uri): Boolean {
        val browser = CustomTabsClient.getPackageName(this, null)
        if (browser != null && CustomTabsClient.isAuthTabSupported(this, browser)) {
            val tab = AuthTabIntent.Builder().build()
            tab.intent.setPackage(browser)
            try {
                tab.launch(authTab, uri, ChatLogin.RETURN_SCHEME)
                return true
            } catch (_: ActivityNotFoundException) {
                // The browser may have changed since the capability check.
            }
        }
        startActivity(Intent(Intent.ACTION_VIEW, uri))
        return false
    }

    private fun showHistory() {
        val items = CommandHistory.list(this)
        val body = if (items.isEmpty()) "No commands yet." else items.joinToString("\n\n")
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle("Command History")
            .setMessage(body)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton("Clear") { _, _ -> CommandHistory.clear(this) }
            .show()
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun openBackgroundBrowser() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val urlBar = EditText(this).apply {
            hint = "https://mail.google.com or https://instagram.com"
            setText("https://google.com")
            setSingleLine()
        }
        val wv = android.webkit.WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            android.webkit.CookieManager.getInstance().setAcceptCookie(true)
            webViewClient = android.webkit.WebViewClient()
            loadUrl("https://google.com")
        }
        val go = Button(this).apply {
            text = "Open URL"
            setOnClickListener {
                val raw = urlBar.text.toString().trim()
                if (raw.isNotEmpty()) wv.loadUrl(if (raw.startsWith("http")) raw else "https://$raw")
            }
        }
        box.addView(urlBar)
        box.addView(go)
        box.addView(wv, LinearLayout.LayoutParams(MATCH_PARENT, (420 * resources.displayMetrics.density).toInt()))
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle("Background Browser Login")
            .setView(box)
            .setPositiveButton("Done") { _, _ -> wv.destroy() }
            .setOnDismissListener { wv.destroy() }
            .show()
    }

    private fun showOfflineModelDialog() {
        val ready = com.waveguard.app.skydive.LocalModelManager.isDownloaded(this)
        val mb = com.waveguard.app.skydive.LocalModelManager.downloadedSizeMb(this)
        val msg = if (ready) "Downloaded: ${com.waveguard.app.skydive.LocalModelManager.MODEL_NAME} ($mb MB ready in app storage)."
        else "Download ${com.waveguard.app.skydive.LocalModelManager.MODEL_NAME} into app storage for offline LOCAL mode."
        dialog?.dismiss()
        val builder = AlertDialog.Builder(this)
            .setTitle("Offline AI Model")
            .setMessage(msg)
            .setNegativeButton("Close", null)
        if (ready) {
            builder.setNeutralButton("Delete") { _, _ ->
                com.waveguard.app.skydive.LocalModelManager.deleteModel(this)
                Toast.makeText(this, "Offline model deleted", Toast.LENGTH_SHORT).show()
            }
        } else {
            builder.setPositiveButton("Download (~398 MB)") { _, _ ->
                val status = TextView(this).apply {
                    text = "Starting download..."
                    setPadding(48, 32, 48, 32)
                }
                val prog = AlertDialog.Builder(this).setTitle("Downloading Offline Model")
                    .setView(status).setCancelable(false).show()
                loginScope.launch {
                    val res = com.waveguard.app.skydive.LocalModelManager.downloadModel(applicationContext) { pct, done, total ->
                        runOnUiThread {
                            status.text = "Downloading: $pct% (${done / (1024 * 1024)} / ${total / (1024 * 1024)} MB)"
                        }
                    }
                    runOnUiThread {
                        prog.dismiss()
                        Toast.makeText(this@MainActivity,
                            if (res.isSuccess) "Offline model downloaded!" else "Download failed: ${res.exceptionOrNull()?.message}",
                            Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        dialog = builder.show()
    }

    @android.annotation.SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        val pm = getSystemService(android.os.PowerManager::class.java)
        if (pm?.isIgnoringBatteryOptimizations(packageName) == true) {
            Toast.makeText(this, "WaveGuard is already exempt for 24x7 background use.", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")))
        }.onFailure {
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun configureVision() {
        val current = vision.load()
        val pad = dp(20)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(12), pad, 0)
        }
        val providers = VisionConfig.Provider.entries
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                providers.map { it.label })
            val idx = providers.indexOf(current?.provider ?: VisionConfig.Provider.LOCAL)
            setSelection(idx.coerceAtLeast(0))
        }
        val keyInput = EditText(this).apply {
            hint = "Paste API Key (Gemini / Grok / DeepSeek / OpenAI / Claude...)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(current?.apiKey.orEmpty())
        }
        val modelInput = EditText(this).apply {
            hint = "Model (optional — auto-detected)"
            setText(if (current?.provider == VisionConfig.Provider.AUTO) "" else current?.model.orEmpty())
        }
        val urlInput = EditText(this).apply {
            hint = "Base URL (optional — auto-detected)"
            setText(if (current?.provider == VisionConfig.Provider.AUTO) "" else current?.baseUrl.orEmpty())
        }
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            private var first = true
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (first) { first = false; return }
                val p = providers[pos]
                modelInput.setText(p.defaultModel)
                urlInput.setText(p.defaultUrl)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        layout.addView(spinner)
        layout.addView(keyInput)
        layout.addView(modelInput)
        layout.addView(urlInput)
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle("WaveGuard AI Provider")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                val p = providers[spinner.selectedItemPosition]
                val key = keyInput.text.toString().trim()
                if (key.isEmpty() && p != VisionConfig.Provider.LOCAL) {
                    Toast.makeText(this, "API Key required (or choose Free Built-in)", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                vision.save(p, key, urlInput.text.toString(), modelInput.text.toString())
                val detected = if (p == VisionConfig.Provider.AUTO) VisionConfig.detectProvider(key) else p
                Toast.makeText(this, "Saved: ${detected.label}", Toast.LENGTH_SHORT).show()
                accessDenied = false
                if (page == Page.SIGN_IN) show(if (setup.getBoolean("finished", false)) Page.HOME else Page.ACCESS)
                else refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun signIn() {
        val switching = page == Page.HOME && accessDenied
        if (!switching && login.signedIn) return show(Page.ACCESS)
        awaitingLogin = true
        if (signing) {
            try {
                browserUrl?.let { openSignIn(it) }
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
            }
            return
        }
        signing = true
        signInError = null
        refresh()
        val auth = login
        val app = applicationContext
        val service = Intent(app, SignInService::class.java)
        fun finishCallback() {
            if (cancelCallback == null) return
            cancelCallback = null
            browserUrl = null
            app.stopService(service)
        }
        loginScope.launch {
            val failure = runCatching {
                auth.login(switching = switching, openBrowser = { uri, cancel ->
                    withContext(Dispatchers.Main) {
                        val activity = awaitActivity()
                        activity.startForegroundService(service)
                        cancelCallback = cancel
                        browserUrl = uri
                        activity.openSignIn(uri)
                    }
                }, awaitReturn = {
                    withContext(Dispatchers.Main) {
                        finishCallback()
                        finishingLogin = true
                        visible.value?.refresh()
                        awaitActivity()
                        Unit
                    }
                })
            }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                finishCallback()
                signing = false
                finishingLogin = false
                signInError = when (failure) {
                    null -> null
                    is ActivityNotFoundException -> "A web browser is required."
                    is ChatLogin.Denied -> "Sign-in didn’t complete. Try again."
                    is UnknownHostException -> "Couldn’t reach OpenAI. Check your connection and try again."
                    is TimeoutCancellationException, is java.net.SocketTimeoutException -> "Sign-in timed out. Try again."
                    is ChatLogin.ExchangeFailed -> "OpenAI couldn’t complete sign-in (HTTP ${failure.status}). Try again."
                    else -> "Sign-in didn’t finish. Check your browser and try again."
                }
                if (failure != null) android.util.Log.w("WaveGuard", "Sign-in failed: " + failure.javaClass.simpleName)
                visible.value?.refresh()
            }
        }
    }

    private fun showAccessGuide() {
        accessStep = AccessStep.GUIDE
        refresh()
    }

    private fun openAppInfo() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            accessStep = AccessStep.RETRY
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Touch and hold WaveGuard, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return finishSetup()
        try {
            // Stock Settings scrolls to and highlights this preference. Other Settings apps can ignore it.
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .putExtra(":settings:fragment_args_key", controls.flattenToString()))
            accessStep = AccessStep.GUIDE
            Toast.makeText(this, getString(R.string.controls_hint, getString(R.string.controls_name)),
                Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun skip() {
        pendingStart = false
        finishSetup()
    }

    private fun finishSetup() {
        accessStep = AccessStep.INTRO
        setup.edit().putBoolean("finished", true).apply()
        val resumeStart = pendingStart
        pendingStart = false
        show(Page.HOME)
        if (resumeStart) startVoice()
    }

    private fun addWidget() {
        offerWidget = false
        refresh()
        if (!StartWidget.requestPin(this, setup)) {
            dialog = AlertDialog.Builder(this).setTitle(R.string.add_widget).setMessage(R.string.manual_widget)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun addTile() {
        val manager = getSystemService(StatusBarManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun options(anchor: View) {
        if (live || pendingStart || signing || popup != null) return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.InstantPopupMenu)
        options.menu.add(R.string.add_widget).setOnMenuItemClickListener {
            addWidget()
            true
        }
        options.menu.add(R.string.add_tile).setOnMenuItemClickListener {
            addTile()
            true
        }
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            options.menu.add(R.string.replay_setup).setOnMenuItemClickListener {
                unwrapped = false
                show(Page.WELCOME)
                true
            }
        }
        options.menu.add("AI Provider (API Key)").setOnMenuItemClickListener {
            configureVision()
            true
        }
        options.menu.add("Command History").setOnMenuItemClickListener {
            showHistory()
            true
        }
        options.menu.add("Background Browser (Login)").setOnMenuItemClickListener {
            openBackgroundBrowser()
            true
        }
        options.menu.add("Offline AI Model (~398 MB)").setOnMenuItemClickListener {
            showOfflineModelDialog()
            true
        }
        options.menu.add("Keep 24x7 Active (Battery)").setOnMenuItemClickListener {
            requestBatteryExemption()
            true
        }
        options.menu.add(R.string.sign_out).setOnMenuItemClickListener {
            accessDenied = false
            awaitingLogin = false
            login.signOut()
            vision.clear()
            setup.edit().remove("finished").apply()
            message = ""
            show(Page.SIGN_IN)
            true
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private fun startVoice() {
        if (page != Page.HOME || accessDenied || live || pendingStart) return
        offerWidget = false
        message = ""
        if (!accountReady) return show(Page.SIGN_IN)
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun requestVoicePermissions() {
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            needed.add(Manifest.permission.RECORD_AUDIO)
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED)
            needed.add(Manifest.permission.READ_CONTACTS)
        if (checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED)
            needed.add(Manifest.permission.CALL_PHONE)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        if (needed.isNotEmpty()) requestPermissions(needed.toTypedArray(), MICROPHONE)
        else share()
    }

    private fun share() {
        val manager = getSystemService(MediaProjectionManager::class.java)!!
        val prompt = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(prompt, SCREEN)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code != MICROPHONE || !pendingStart) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) share()
        else {
            pendingStart = false
            message = "Allow microphone access to start a voice session."
            refresh()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != SCREEN || !pendingStart) return
        pendingStart = false
        if (result == RESULT_OK && data != null && accountReady && !live) {
            if (!connected) message = getString(R.string.controls_timeout)
            else startForegroundService(Intent(this, SkydiveForeground::class.java)
                .putExtra("projection", data).putExtra("task", ""))
        }
        refresh()
    }

    // Only the private widget alias may request Start. Recents and ordinary launches just open the UI.
    private fun isWidgetStart(source: Intent) = source.component?.className == "$packageName.WidgetStart" &&
        source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetStart = isWidgetStart(intent)
    }

    override fun onResume() {
        super.onResume()
        visible.value = this
        refresh()
        if (widgetStart) {
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                startVoice()
            }
        }
    }

    override fun onPause() {
        main.removeCallbacks(reconnectTimeout)
        popup?.dismiss()
        offerWidget = false
        visible.compareAndSet(this, null)
        super.onPause()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    companion object {
        internal fun isServiceEnabled(resolver: ContentResolver, service: ComponentName): Boolean {
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        private const val MICROPHONE = 1
        private const val SCREEN = 2
        private val visible = MutableStateFlow<MainActivity?>(null)
        private val loginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("ChatGPT sign-in"))
        private const val RETURN_TIMEOUT_MS = 180_000L
        private suspend fun awaitActivity() = withTimeout(RETURN_TIMEOUT_MS) { visible.filterNotNull().first() }

        private var finishingLogin = false
        private var signing = false
        private var browserUrl: Uri? = null
        private var cancelCallback: (() -> Unit)? = null
        private var signInError: String? = null
        private var message = ""
        private var denialPending = false

        internal fun skydiveDenied() {
            denialPending = true
            update("")
        }

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }
    }
}
