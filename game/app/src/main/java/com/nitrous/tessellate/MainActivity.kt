package com.nitrous.tessellate

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.content.res.ResourcesCompat
import com.nitrous.tessellate.audio.AudioBenchmarkController
import com.nitrous.tessellate.audio.AudioBenchmarkOverlayController
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.graphics.TessellateSurfaceView
import com.nitrous.tessellate.telemetry.StageStatus
import com.nitrous.tessellate.telemetry.StartupLifecycleStage
import com.nitrous.tessellate.ui.CreateWorldField
import com.nitrous.tessellate.ui.SettingsInputDialogs
import com.nitrous.tessellate.ui.SlidingToastOverlayController
import com.nitrous.tessellate.ui.StartupLoadingOverlayController
import com.nitrous.tessellate.ui.ToastKind
import com.nitrous.tessellate.watchdog.RecoveryAction
import com.nitrous.tessellate.watchdog.RecoveryActionResult
import com.nitrous.tessellate.watchdog.StartupStage
import com.nitrous.tessellate.watchdog.StartupWatchdog
import com.nitrous.tessellate.watchdog.WatchdogIssue
import com.nitrous.tessellate.watchdog.WatchdogOverlayController

/**
 * Application entry point hosting the OpenGL ES 3.0 rendering surface, Android lifecycle hooks,
 * collapsible developer command console overlay, and text input bridges for Create World.
 */
class MainActivity : ComponentActivity() {

    var surfaceView: TessellateSurfaceView? = null
        private set

    lateinit var consoleToggleButton: Button
        private set
    lateinit var consoleOverlayContainer: LinearLayout
        private set
    lateinit var consoleInputEditText: EditText
        private set
    lateinit var consoleRunButton: Button
        private set
    lateinit var consoleCloseButton: Button
        private set
    lateinit var consoleStatusText: TextView
        private set

    lateinit var createWorldNameEditText: EditText
        private set
    lateinit var createWorldSeedEditText: EditText
        private set
    lateinit var modsSearchEditText: EditText
        private set
    lateinit var modConfigEditText: EditText
        private set
    lateinit var settingsSearchEditText: EditText
        private set

    lateinit var loadingOverlay: StartupLoadingOverlayController
        private set
    lateinit var watchdogOverlay: WatchdogOverlayController
        private set
    lateinit var audioBenchmarkOverlay: AudioBenchmarkOverlayController
        private set
    lateinit var slidingToastOverlay: SlidingToastOverlayController
        private set
    lateinit var startupWatchdog: StartupWatchdog
        private set

    private var isSyncingCreateWorldInputs: Boolean = false
    private var isSyncingModsSearchInput: Boolean = false
    private var isSyncingModConfigInput: Boolean = false
    private var isSyncingSettingsSearchInput: Boolean = false
    private var lastObservedState: AppState? = null
    private var unsupportedGlesDialogShown: Boolean = false
    private var fatalErrorScreenShown: Boolean = false
    private var previousUncaughtHandler: Thread.UncaughtExceptionHandler? = null
    private var installedUncaughtHandler: Thread.UncaughtExceptionHandler? = null
    private lateinit var backPressedCallback: OnBackPressedCallback
    private val startupOrderLog = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** Read-only snapshot of startup ordering milestones (TDD-035.9 §4). */
    val startupOrderingEvents: List<String>
        get() = startupOrderLog.toList()

    @Volatile
    var isHeavyStartupRunning: Boolean = false
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        installCrashScreenHandler()

        // Pre-flight GLES 3.1+ gate: zero OpenGL/EGL created when device clearly lacks 3.1+
        val preflightDetails = detectUnsupportedSystemGles()
        if (preflightDetails != null) {
            showUnsupportedGlesDialog(preflightDetails)
            return
        }

        try {
            initializeMainActivityContent()
        } catch (t: Throwable) {
            android.util.Log.e("Tessellate.MainActivity", "Fatal crash during onCreate", t)
            showDiagnosticErrorScreen(
                title = "Startup Crash (onCreate)",
                message = buildCrashReportText("MainActivity.onCreate", t)
            )
        }
    }

    private fun initializeMainActivityContent() {
        // Lock gameplay to landscape orientation for dual-thumb touch controls
        try {
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } catch (_: RuntimeException) {
            // Some virtual/multi-window cloud displays restrict forced orientation changes
        }

        // Keep screen on during rendering & configure window
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val rootContainer = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 1-2. Install recovery overlay + surface view with DEFERRED engine init so watchdog exists first
        val glView = TessellateSurfaceView(this, autoInitializeEngine = false).also { view ->
            view.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        surfaceView = glView
        rootContainer.addView(glView)

        buildCommandConsoleOverlay(rootContainer)
        buildCreateWorldInputsOverlay(rootContainer, glView)
        buildModsInputsOverlay(rootContainer, glView)
        buildSettingsInputsOverlay(rootContainer, glView)
        // Renderer-independent loading screen (TDD-034a): mounted above glView, below watchdogOverlay
        loadingOverlay = StartupLoadingOverlayController(
            context = this,
            rootContainer = rootContainer,
            pixelTypeface = resolvePixelTypeface(),
            pixelBoldTypeface = resolvePixelTypeface(Typeface.BOLD),
            snapshotProvider = { glView.engine.buildLoadingScreenSnapshot() }
        )
        watchdogOverlay = WatchdogOverlayController(
            context = this,
            rootContainer = rootContainer,
            pixelTypeface = resolvePixelTypeface(),
            pixelBoldTypeface = resolvePixelTypeface(Typeface.BOLD),
            onReplaceClicked = { issue -> handleWatchdogReplace(issue) },
            onCloseClicked = { closeAppFromWatchdog() },
            onActionClicked = { issue, action -> handleWatchdogAction(issue, action) },
            diagnosticsProvider = { startupWatchdog.generateDiagnosticsReport() },
            onRestartNormalClicked = { handleRestartNormallyFromSafeMode() }
        )
        audioBenchmarkOverlay = AudioBenchmarkOverlayController(
            context = this,
            rootContainer = rootContainer,
            pixelTypeface = resolvePixelTypeface(),
            pixelBoldTypeface = resolvePixelTypeface(Typeface.BOLD),
            monoTypeface = resolveMonoTypeface(),
            onProceedClicked = { glView.engine.audioBenchmarkController.proceedWithConsent() },
            onDeclineClicked = { glView.engine.audioBenchmarkController.declineConsent() },
            onToggleRawNumbers = { glView.engine.audioBenchmarkController.toggleRawNumbers() },
            onToggleChange = { key, accepted -> glView.engine.audioBenchmarkController.setChangeAccepted(key, accepted) },
            onApplyClicked = { glView.engine.audioBenchmarkController.acceptProposalAndApply() },
            onDismissResultsClicked = { glView.engine.audioBenchmarkController.dismissProposal() },
            onCancelClicked = { glView.engine.audioBenchmarkController.cancelRunning() },
            onRetryClicked = { glView.engine.audioBenchmarkController.retryAfterFailure() },
            onExportContextClicked = { block -> copyBenchmarkContextToClipboard(block) }
        )
        slidingToastOverlay = SlidingToastOverlayController(
            context = this,
            rootContainer = rootContainer,
            toastManager = glView.engine.slidingToastManager,
            pixelBoldTypeface = resolvePixelTypeface(Typeface.BOLD),
            monoTypeface = resolveMonoTypeface()
        )
        glView.engine.uiRenderer.settingsScreen.onSlidingToastEnqueued = {
            slidingToastOverlay.notifyEnqueued()
        }
        glView.engine.luaModRuntime.onSlidingToastEnqueued = {
            slidingToastOverlay.notifyEnqueued()
        }
        setContentView(rootContainer)

        // Start Refresh Chronos UI presentation monitor independently of GL renderer
        glView.engine.refreshChronos.displayRefreshRateHz = resolveDisplayRefreshRateHz()
        glView.engine.refreshChronos.startOnCurrentThread()

        // 3. Activate StartupWatchdog BEFORE failure-prone content/registry/renderer init runs
        val lifecycleTracker = glView.engine.startupLifecycleTracker
        lifecycleTracker.beginStage(StartupLifecycleStage.SHELL_CREATED)
        lifecycleTracker.endStage(StartupLifecycleStage.SHELL_CREATED, StageStatus.OK)
        lifecycleTracker.beginStage(StartupLifecycleStage.WATCHDOG_INSTALLED)
        startupWatchdog = StartupWatchdog(
            context = this,
            engine = glView.engine,
            onIssueDetected = { issue -> showWatchdogIssue(issue) }
        )
        lifecycleTracker.endStage(StartupLifecycleStage.WATCHDOG_INSTALLED, StageStatus.OK)
        startupWatchdog.recordStage(StartupStage.SHELL_CREATED)
        startupWatchdog.recordStage(StartupStage.WATCHDOG_ACTIVE)
        startupWatchdog.recordStage(StartupStage.ENGINE_CONSTRUCTED)
        loadingOverlay.show()
        startupOrderLog.add("loading_screen_first")

        rootContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val w = right - left
            val h = bottom - top
            val oldW = oldRight - oldLeft
            val oldH = oldBottom - oldTop
            if (w > 0 && h > 0 && (w != oldW || h != oldH)) {
                when (glView.engine.currentAppState) {
                    AppState.CREATE_WORLD -> positionCreateWorldInputs()
                    AppState.MODS -> positionModsSearchInput()
                    AppState.MOD_CONFIG -> positionModConfigInput()
                    AppState.SETTINGS, AppState.DEBUG_OPTIONS -> positionSettingsSearchInput()
                    else -> Unit
                }
            }
        }

        glView.engine.onAppStateChanged = { state ->
            runOnUiThread {
                updateUiOverlaysForState(state, glView.engine.isPaused)
            }
        }
        glView.engine.onPauseStateChanged = { paused ->
            runOnUiThread {
                updateUiOverlaysForState(glView.engine.currentAppState, paused)
            }
        }
        glView.engine.onSurfaceLayoutChanged = { _, _ ->
            runOnUiThread {
                when (glView.engine.currentAppState) {
                    AppState.CREATE_WORLD -> positionCreateWorldInputs()
                    AppState.MODS -> positionModsSearchInput()
                    AppState.MOD_CONFIG -> positionModConfigInput()
                    AppState.SETTINGS, AppState.DEBUG_OPTIONS -> positionSettingsSearchInput()
                    else -> Unit
                }
            }
        }
        glView.engine.onModConfigInputFocusChanged = { focusedKey ->
            runOnUiThread {
                syncFocusedModConfigInput(focusedKey)
            }
        }
        glView.engine.onStartupStageChanged = { stage, err ->
            startupWatchdog.recordStage(stage, err)
        }
        glView.engine.onSafeModeChanged = { config ->
            runOnUiThread {
                watchdogOverlay.updateSafeModeBanner(config)
            }
        }
        glView.engine.onTrfMigrationRequired = { title, message ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    android.app.AlertDialog.Builder(this)
                        .setTitle(title)
                        .setMessage(message)
                        .setPositiveButton("OK", null)
                        .setCancelable(true)
                        .show()
                }
            }
        }
        glView.engine.audioBenchmarkController.onStateChanged = { benchState ->
            runOnUiThread {
                audioBenchmarkOverlay.render(benchState)
                refreshBackCallbackEnabled()
            }
        }
        glView.engine.onFirstFrameRendered = {
            runOnUiThread {
                if (glView.engine.startupFailure == null) {
                    loadingOverlay.hide()
                }
                startupWatchdog.notifyFirstFrameRendered()
                if (!watchdogOverlay.isVisible && glView.engine.currentAppState == AppState.MENU) {
                    glView.engine.audioBenchmarkController.maybeOfferFirstLaunch(
                        inWorld = glView.engine.isInActiveWorld()
                    )
                }
            }
        }
        glView.engine.onStartupFailure = { error ->
            runOnUiThread {
                // Keep renderer-independent loading overlay alive showing failure attribution
                loadingOverlay.refreshNow()
                startupWatchdog.notifyStartupFailure(error)
            }
        }
        glView.engine.onUnsupportedGlesVersion = { details ->
            runOnUiThread {
                showUnsupportedGlesDialog(details)
            }
        }
        glView.engine.quitHandler = {
            runOnUiThread {
                closeAppFromWatchdog()
            }
        }
        backPressedCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                handleBackNavigation(this)
            }
        }
        onBackPressedDispatcher.addCallback(this, backPressedCallback)
        updateUiOverlaysForState(glView.engine.currentAppState, glView.engine.isPaused)
        watchdogOverlay.updateSafeModeBanner(glView.engine.activeSafeModeConfig)

        // 4. Start watchdog checks immediately (over the visible loading screen), then defer heavy
        //    engine startup behind the first rendered loading-screen frame (TDD-035.9 §4).
        startupWatchdog.start()
        startupOrderLog.add("watchdog_started")
        if (!watchdogOverlay.isVisible) {
            val isRobolectric = android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
            rootContainer.post {
                if (isFinishing || isDestroyed || watchdogOverlay.isVisible) return@post
                if (isRobolectric) {
                    runHeavyStartupStage()
                } else {
                    Thread({
                        runHeavyStartupStage()
                    }, "Tessellate-StartupWorker").apply {
                        isDaemon = true
                        start()
                    }
                }
            }
        }
    }

    private fun runHeavyStartupStage() {
        isHeavyStartupRunning = true
        startupOrderLog.add("heavy_init_started")
        try {
            startupWatchdog.runProtectedEngineStartup()
            startupOrderLog.add("heavy_init_finished")
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    loadingOverlay.refreshNow()
                }
            }
        } catch (t: Throwable) {
            startupOrderLog.add("heavy_init_failed")
            android.util.Log.e("Tessellate.MainActivity", "Heavy startup failed behind loading screen", t)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    loadingOverlay.refreshNow()
                    startupWatchdog.notifyStartupFailure(t)
                }
            }
        } finally {
            isHeavyStartupRunning = false
        }
    }

    private fun showWatchdogIssue(issue: WatchdogIssue) {
        if (isFinishing || isDestroyed) return
        watchdogOverlay.show(issue)
        refreshBackCallbackEnabled()
    }

    private fun handleWatchdogReplace(issue: WatchdogIssue) {
        handleWatchdogAction(issue, RecoveryAction.REPLACE_WITH_REPAIRED)
    }

    @Volatile
    private var isRecoveryWorkerRunning: Boolean = false

    @Volatile
    internal var forceAsyncRecoveryForTest: Boolean = false

    private fun runRecoveryTask(taskName: String, work: () -> Unit) {
        if (isRecoveryWorkerRunning) {
            android.util.Log.w(
                "Tessellate.MainActivity",
                "Ignoring duplicate recovery action '$taskName': recovery worker already active"
            )
            return
        }
        val isRobolectric = android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
        val shouldRunAsync = !isRobolectric || forceAsyncRecoveryForTest || isHeavyStartupRunning
        if (!shouldRunAsync) {
            isRecoveryWorkerRunning = true
            try {
                work()
            } finally {
                isRecoveryWorkerRunning = false
            }
            return
        }
        isRecoveryWorkerRunning = true
        Thread({
            try {
                work()
            } catch (t: Throwable) {
                android.util.Log.e("Tessellate.MainActivity", "Recovery task '$taskName' failed", t)
            } finally {
                isRecoveryWorkerRunning = false
            }
        }, "Tessellate-RecoveryWorker-$taskName").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleWatchdogAction(issue: WatchdogIssue, action: RecoveryAction) {
        when (action) {
            RecoveryAction.CLOSE_APP -> {
                closeAppFromWatchdog()
                return
            }
            RecoveryAction.OPEN_DIAGNOSTICS -> {
                watchdogOverlay.showDiagnostics(startupWatchdog.generateDiagnosticsReport())
                refreshBackCallbackEnabled()
                return
            }
            RecoveryAction.WAIT -> {
                startupWatchdog.executeAction(issue, RecoveryAction.WAIT)
                watchdogOverlay.hide()
                refreshBackCallbackEnabled()
                return
            }
            else -> Unit
        }

        runRecoveryTask(action.name) {
            val result = startupWatchdog.executeAction(issue, action)
            when (result) {
                is RecoveryActionResult.ShowIssue -> {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            watchdogOverlay.show(result.nextIssue)
                            refreshBackCallbackEnabled()
                        }
                    }
                }
                RecoveryActionResult.DismissedWaiting -> {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            watchdogOverlay.hide()
                            refreshBackCallbackEnabled()
                        }
                    }
                }
                RecoveryActionResult.Recovered -> {
                    val engine = surfaceView?.engine
                    if (engine != null && !engine.isStartupInitialized) {
                        startupWatchdog.runProtectedEngineStartup(engine.activeSafeModeConfig)
                    }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            watchdogOverlay.hide()
                            engine?.activeSafeModeConfig?.let { watchdogOverlay.updateSafeModeBanner(it) }
                            surfaceView?.requestRender()
                            refreshBackCallbackEnabled()
                        }
                    }
                }
            }
        }
    }

    private fun handleRestartNormallyFromSafeMode() {
        runRecoveryTask("RESTART_NORMAL") {
            val ok = startupWatchdog.restartNormally()
            if (ok) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        surfaceView?.engine?.activeSafeModeConfig?.let { watchdogOverlay.updateSafeModeBanner(it) }
                        surfaceView?.requestRender()
                        refreshBackCallbackEnabled()
                    }
                }
            }
        }
    }

    private fun closeAppFromWatchdog() {
        if (::startupWatchdog.isInitialized) {
            startupWatchdog.notifyShuttingDown()
            startupWatchdog.dispose()
        }
        if (::watchdogOverlay.isInitialized) {
            watchdogOverlay.hide()
        }
        finishAndRemoveTask()
        finishAffinity()
    }

    private fun detectUnsupportedSystemGles(): String? {
        if (Build.FINGERPRINT?.equals("robolectric", ignoreCase = true) == true) return null
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return null
        val reqVersion = am.deviceConfigurationInfo?.reqGlEsVersion ?: return null
        // 0 means unspecified; 0x00030001 == OpenGL ES 3.1
        if (reqVersion == 0 || reqVersion >= 0x00030001) return null
        val major = (reqVersion shr 16) and 0xFFFF
        val minor = reqVersion and 0xFFFF
        return "Detected system OpenGL ES: $major.$minor (reqGlEsVersion=0x${Integer.toHexString(reqVersion)})"
    }

    private fun installCrashScreenHandler() {
        if (installedUncaughtHandler != null) return
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        previousUncaughtHandler = prev
        val handler = Thread.UncaughtExceptionHandler { thread, throwable ->
            android.util.Log.e("Tessellate.Crash", "Uncaught exception on thread ${thread.name}", throwable)
            if (thread !== android.os.Looper.getMainLooper().thread && !isFinishing && !isDestroyed) {
                val report = buildCrashReportText("Thread: ${thread.name}", throwable)
                runOnUiThread {
                    if (surfaceView?.engine?.unsupportedGlesDetected == true && !unsupportedGlesDialogShown) {
                        showUnsupportedGlesDialog(report)
                    } else if (!unsupportedGlesDialogShown) {
                        showDiagnosticErrorScreen(
                            title = "Fatal Crash (${thread.name})",
                            message = report
                        )
                    }
                }
                return@UncaughtExceptionHandler
            }
            prev?.uncaughtException(thread, throwable)
        }
        installedUncaughtHandler = handler
        Thread.setDefaultUncaughtExceptionHandler(handler)
    }

    private fun buildCrashReportText(source: String, throwable: Throwable): String {
        val reqGles = try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val req = am?.deviceConfigurationInfo?.reqGlEsVersion ?: 0
            "0x${Integer.toHexString(req)} (${(req shr 16) and 0xFFFF}.${req and 0xFFFF})"
        } catch (_: Throwable) {
            "unknown"
        }
        val trace = android.util.Log.getStackTraceString(throwable).take(2200)
        return "Source: $source\n" +
            "Device: ${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT})\n" +
            "ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}\n" +
            "reqGlEsVersion: $reqGles\n\n" +
            trace
    }

    private fun showUnsupportedGlesDialog(details: String) {
        if (unsupportedGlesDialogShown || isFinishing || isDestroyed) return
        unsupportedGlesDialogShown = true
        if (::loadingOverlay.isInitialized) {
            loadingOverlay.hide()
        }
        if (::startupWatchdog.isInitialized) {
            startupWatchdog.dispose()
        }
        surfaceView?.handlePause()

        val message = "How the FUCK are you using the app bro, YOU CANT HAVE A NORMAL ANDROID IN OUR VERSION RANGE " +
            "THAT DOESNT HAVE 3.1 OR 3.2 BRO, WHAT ARE YOU USING\n\n" +
            "PLEASE USE A DIFFERENT BETTER DEVICE, OR GET A BETTER FRANKENSTEIN DEVICE EMULATION.\n\n" +
            details

        // Always render a pure zero-GL fallback view underneath so even if AlertDialog fails
        // to attach a window token (e.g. during onCreate on virtual displays), the user still sees it.
        showPureAndroidErrorView("OpenGL ES Critical Error", message)

        try {
            android.app.AlertDialog.Builder(this)
                .setTitle("OpenGL ES Critical Error")
                .setMessage(message)
                .setCancelable(false)
                .setPositiveButton("OK") { _, _ ->
                    closeAppFromWatchdog()
                }
                .create()
                .apply {
                    setCanceledOnTouchOutside(false)
                    show()
                }
        } catch (t: RuntimeException) {
            android.util.Log.w("Tessellate.MainActivity", "AlertDialog failed; relying on fallback View", t)
        }
    }

    private fun showDiagnosticErrorScreen(title: String, message: String) {
        if (fatalErrorScreenShown || isFinishing || isDestroyed) return
        fatalErrorScreenShown = true
        if (::loadingOverlay.isInitialized) {
            loadingOverlay.hide()
        }
        if (::startupWatchdog.isInitialized) {
            startupWatchdog.dispose()
        }
        surfaceView?.handlePause()
        showPureAndroidErrorView(title, message)
    }

    private fun showPureAndroidErrorView(title: String, message: String) {
        try {
            val pad = (20 * resources.displayMetrics.density).toInt().coerceAtLeast(16)
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.rgb(18, 12, 16))
                setPadding(pad, pad, pad, pad)
            }
            val titleView = TextView(this).apply {
                text = title
                setTextColor(Color.rgb(255, 110, 110))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, 0, 0, pad / 2)
            }
            val scroll = android.widget.ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            }
            val bodyView = TextView(this).apply {
                text = message
                setTextColor(Color.rgb(240, 240, 245))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
            }
            scroll.addView(bodyView)
            val okButton = Button(this).apply {
                text = "OK"
                minHeight = (48 * resources.displayMetrics.density).toInt().coerceAtLeast(48)
                setOnClickListener { closeAppFromWatchdog() }
            }
            root.addView(titleView)
            root.addView(scroll)
            root.addView(
                okButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = pad / 2 }
            )
            setContentView(root)
        } catch (t: Throwable) {
            android.util.Log.e("Tessellate.MainActivity", "Failed showing pure Android error view", t)
        }
    }

    private fun updateUiOverlaysForState(state: AppState, isPaused: Boolean) {
        if (state == AppState.PLAYING && !isPaused) {
            if (consoleOverlayContainer.visibility != View.VISIBLE) {
                consoleToggleButton.visibility = View.VISIBLE
            }
        } else {
            if (consoleOverlayContainer.visibility == View.VISIBLE) {
                closeCommandConsole()
            }
            consoleToggleButton.visibility = View.GONE
        }

        val engine = surfaceView?.engine
        if (state == AppState.CREATE_WORLD && engine != null) {
            val createScreen = engine.uiRenderer.createWorldScreen
            if (lastObservedState != AppState.CREATE_WORLD) {
                isSyncingCreateWorldInputs = true
                createWorldNameEditText.setText(createScreen.worldName)
                createWorldNameEditText.setSelection(createWorldNameEditText.text?.length ?: 0)
                createWorldSeedEditText.setText(createScreen.seedText)
                createWorldSeedEditText.setSelection(createWorldSeedEditText.text?.length ?: 0)
                isSyncingCreateWorldInputs = false
            }
            positionCreateWorldInputs()
            createWorldNameEditText.visibility = View.VISIBLE
            createWorldSeedEditText.visibility = View.VISIBLE
        } else {
            if (createWorldNameEditText.visibility == View.VISIBLE || createWorldSeedEditText.visibility == View.VISIBLE) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(createWorldNameEditText.windowToken, 0)
                imm?.hideSoftInputFromWindow(createWorldSeedEditText.windowToken, 0)
                createWorldNameEditText.clearFocus()
                createWorldSeedEditText.clearFocus()
                engine?.uiRenderer?.createWorldScreen?.focusedField = CreateWorldField.NONE
                enableImmersiveMode()
            }
            createWorldNameEditText.visibility = View.GONE
            createWorldSeedEditText.visibility = View.GONE
        }

        if (state == AppState.MODS && engine != null) {
            val modsScreen = engine.uiRenderer.modsScreen
            if (lastObservedState != AppState.MODS) {
                isSyncingModsSearchInput = true
                modsSearchEditText.setText(modsScreen.searchQuery)
                modsSearchEditText.setSelection(modsSearchEditText.text?.length ?: 0)
                isSyncingModsSearchInput = false
            }
            positionModsSearchInput()
            modsSearchEditText.visibility = View.VISIBLE
        } else {
            if (modsSearchEditText.visibility == View.VISIBLE) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(modsSearchEditText.windowToken, 0)
                modsSearchEditText.clearFocus()
                engine?.uiRenderer?.modsScreen?.isSearchFocused = false
                enableImmersiveMode()
            }
            modsSearchEditText.visibility = View.GONE
        }

        if (state == AppState.MOD_CONFIG && engine != null) {
            syncFocusedModConfigInput(engine.uiRenderer.modConfigScreen.activeInputKey)
        } else {
            if (modConfigEditText.visibility == View.VISIBLE) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(modConfigEditText.windowToken, 0)
                modConfigEditText.clearFocus()
                engine?.uiRenderer?.modConfigScreen?.clearFocusedInput()
                enableImmersiveMode()
            }
            modConfigEditText.visibility = View.GONE
        }

        if ((state == AppState.SETTINGS || state == AppState.DEBUG_OPTIONS) && engine != null) {
            val settingsScreen = engine.uiRenderer.settingsScreen
            if (lastObservedState != AppState.SETTINGS && lastObservedState != AppState.DEBUG_OPTIONS) {
                isSyncingSettingsSearchInput = true
                settingsSearchEditText.setText(settingsScreen.searchQuery)
                settingsSearchEditText.setSelection(settingsSearchEditText.text?.length ?: 0)
                isSyncingSettingsSearchInput = false
            }
            positionSettingsSearchInput()
            settingsSearchEditText.visibility = View.VISIBLE
        } else {
            if (settingsSearchEditText.visibility == View.VISIBLE) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(settingsSearchEditText.windowToken, 0)
                settingsSearchEditText.clearFocus()
                engine?.uiRenderer?.settingsScreen?.isSearchFocused = false
                enableImmersiveMode()
            }
            settingsSearchEditText.visibility = View.GONE
        }

        lastObservedState = state
        refreshBackCallbackEnabled()
    }

    private fun resolvePixelTypeface(style: Int = Typeface.NORMAL): Typeface {
        val base = try {
            ResourcesCompat.getFont(this, R.font.silkscreen)
        } catch (_: Exception) {
            null
        } ?: Typeface.MONOSPACE
        return if (style == Typeface.NORMAL) base else Typeface.create(base, style)
    }

    private fun resolveMonoTypeface(style: Int = Typeface.NORMAL): Typeface {
        val base = try {
            ResourcesCompat.getFont(this, R.font.jetbrains_mono)
        } catch (_: Exception) {
            null
        } ?: Typeface.MONOSPACE
        return if (style == Typeface.NORMAL) base else Typeface.create(base, style)
    }

    private fun copyBenchmarkContextToClipboard(exportBlock: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("Tessellate Benchmark Context", exportBlock))
        surfaceView?.engine?.slidingToastManager?.enqueue(
            title = "Context Exported",
            body = "Benchmark measurement context copied to clipboard.",
            kind = ToastKind.INFO
        )
        if (::slidingToastOverlay.isInitialized) {
            slidingToastOverlay.notifyEnqueued()
        }
    }

    private fun buildCreateWorldInputsOverlay(rootContainer: FrameLayout, glView: TessellateSurfaceView) {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        val createScreen = glView.engine.uiRenderer.createWorldScreen
        createScreen.useNativeTextInputs = true
        val pixelTypeface = resolvePixelTypeface()

        fun styleTransparentInputBridge(
            editText: EditText,
            hintRes: Int,
            tagValue: String,
            field: CreateWorldField
        ) {
            editText.apply {
                hint = getString(hintRes)
                contentDescription = getString(hintRes)
                tag = tagValue
                visibility = View.GONE
                // Transparent visual surface: OpenGL BitmapFontRenderer draws crisp app-font glyphs & caret underneath
                background = null
                setTextColor(Color.TRANSPARENT)
                setHintTextColor(Color.TRANSPARENT)
                highlightColor = Color.TRANSPARENT
                isCursorVisible = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = pixelTypeface
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                imeOptions = EditorInfo.IME_ACTION_DONE
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                minHeight = dp(48)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) {
                        createScreen.focusedField = field
                        createScreen.cursorIndex = selectionStart.coerceAtLeast(0)
                    } else if (createScreen.focusedField == field) {
                        createScreen.focusedField = CreateWorldField.NONE
                    }
                }
                setOnClickListener {
                    createScreen.focusedField = field
                    createScreen.cursorIndex = selectionStart.coerceAtLeast(0)
                }
                setOnEditorActionListener { v, actionId, event ->
                    val isEnter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                    if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_NEXT || isEnter) {
                        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                        imm?.hideSoftInputFromWindow(v.windowToken, 0)
                        v.clearFocus()
                        createScreen.focusedField = CreateWorldField.NONE
                        enableImmersiveMode()
                        true
                    } else {
                        false
                    }
                }
            }
        }

        createWorldNameEditText = BridgeEditText(this).apply {
            onSelectionMoved = { pos ->
                if (!isSyncingCreateWorldInputs && createScreen.focusedField == CreateWorldField.WORLD_NAME) {
                    createScreen.cursorIndex = pos
                }
            }
        }
        styleTransparentInputBridge(
            createWorldNameEditText,
            R.string.create_world_name_hint,
            "create_world_name_input",
            CreateWorldField.WORLD_NAME
        )
        createWorldNameEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!isSyncingCreateWorldInputs) {
                    createScreen.worldName = s?.toString().orEmpty()
                    createScreen.cursorIndex = createWorldNameEditText.selectionStart.coerceAtLeast(0)
                }
            }
        })

        createWorldSeedEditText = BridgeEditText(this).apply {
            onSelectionMoved = { pos ->
                if (!isSyncingCreateWorldInputs && createScreen.focusedField == CreateWorldField.SEED) {
                    createScreen.cursorIndex = pos
                }
            }
        }
        styleTransparentInputBridge(
            createWorldSeedEditText,
            R.string.create_world_seed_hint,
            "create_world_seed_input",
            CreateWorldField.SEED
        )
        createWorldSeedEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!isSyncingCreateWorldInputs) {
                    createScreen.seedText = s?.toString().orEmpty()
                    createScreen.cursorIndex = createWorldSeedEditText.selectionStart.coerceAtLeast(0)
                }
            }
        })

        rootContainer.addView(
            createWorldNameEditText,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        )
        rootContainer.addView(
            createWorldSeedEditText,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        )
    }

    private fun positionCreateWorldInputs() {
        val engine = surfaceView?.engine ?: return
        val createScreen = engine.uiRenderer.createWorldScreen
        val nameRect = createScreen.worldNameRect
        val seedRect = createScreen.seedRect

        if (!nameRect.isEmpty) {
            createWorldNameEditText.layoutParams = FrameLayout.LayoutParams(
                nameRect.width().toInt().coerceAtLeast(120),
                nameRect.height().toInt().coerceAtLeast(48)
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = nameRect.left.toInt()
                topMargin = nameRect.top.toInt()
            }
        }
        if (!seedRect.isEmpty) {
            createWorldSeedEditText.layoutParams = FrameLayout.LayoutParams(
                seedRect.width().toInt().coerceAtLeast(120),
                seedRect.height().toInt().coerceAtLeast(48)
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = seedRect.left.toInt()
                topMargin = seedRect.top.toInt()
            }
        }
    }

    private fun buildModsInputsOverlay(rootContainer: FrameLayout, glView: TessellateSurfaceView) {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()
        val pixelTypeface = resolvePixelTypeface()
        val modsScreen = glView.engine.uiRenderer.modsScreen
        val modConfigScreen = glView.engine.uiRenderer.modConfigScreen
        modsScreen.useNativeTextInputs = true
        modConfigScreen.useNativeTextInputs = true

        fun styleTransparentBridge(editText: EditText, hintRes: Int, tagValue: String) {
            editText.apply {
                hint = getString(hintRes)
                contentDescription = getString(hintRes)
                tag = tagValue
                visibility = View.GONE
                background = null
                setTextColor(Color.TRANSPARENT)
                setHintTextColor(Color.TRANSPARENT)
                highlightColor = Color.TRANSPARENT
                isCursorVisible = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = pixelTypeface
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                imeOptions = EditorInfo.IME_ACTION_DONE
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                minHeight = dp(48)
                setPadding(dp(12), dp(6), dp(12), dp(6))
            }
        }

        modsSearchEditText = BridgeEditText(this).apply {
            onSelectionMoved = { pos ->
                if (!isSyncingModsSearchInput && modsScreen.isSearchFocused) {
                    modsScreen.setSearchQuery(modsScreen.searchQuery, pos)
                }
            }
        }
        styleTransparentBridge(modsSearchEditText, R.string.mods_search_hint, "mods_search_input")
        modsSearchEditText.setOnFocusChangeListener { _, hasFocus ->
            modsScreen.isSearchFocused = hasFocus
            modsScreen.refreshMods()
        }
        modsSearchEditText.setOnClickListener {
            modsScreen.isSearchFocused = true
            modsScreen.setSearchQuery(modsScreen.searchQuery, modsSearchEditText.selectionStart.coerceAtLeast(0))
        }
        modsSearchEditText.setOnEditorActionListener { v, actionId, event ->
            val isEnter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_DONE || isEnter) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
                v.clearFocus()
                modsScreen.isSearchFocused = false
                modsScreen.refreshMods()
                enableImmersiveMode()
                true
            } else {
                false
            }
        }
        modsSearchEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!isSyncingModsSearchInput) {
                    modsScreen.setSearchQuery(
                        s?.toString().orEmpty(),
                        modsSearchEditText.selectionStart.coerceAtLeast(0)
                    )
                }
            }
        })

        modConfigEditText = BridgeEditText(this).apply {
            onSelectionMoved = { pos ->
                val activeKey = modConfigScreen.activeInputKey
                if (!isSyncingModConfigInput && activeKey != null) {
                    modConfigScreen.activeCursorIndex = pos
                }
            }
        }
        styleTransparentBridge(modConfigEditText, R.string.mod_config_input_hint, "mod_config_input")
        modConfigEditText.setOnEditorActionListener { v, actionId, event ->
            val isEnter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_DONE || isEnter) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
                v.clearFocus()
                modConfigScreen.clearFocusedInput()
                enableImmersiveMode()
                true
            } else {
                false
            }
        }
        modConfigEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val key = modConfigScreen.activeInputKey
                if (!isSyncingModConfigInput && key != null) {
                    modConfigScreen.setTextFieldValue(
                        key = key,
                        newText = s?.toString().orEmpty(),
                        cursorPos = modConfigEditText.selectionStart.coerceAtLeast(0)
                    )
                }
            }
        })

        rootContainer.addView(
            modsSearchEditText,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        )
        rootContainer.addView(
            modConfigEditText,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        )
    }

    private fun positionModsSearchInput() {
        val engine = surfaceView?.engine ?: return
        val rect = engine.uiRenderer.modsScreen.searchBarRect
        if (!rect.isEmpty) {
            modsSearchEditText.layoutParams = FrameLayout.LayoutParams(
                rect.width().toInt().coerceAtLeast(120),
                rect.height().toInt().coerceAtLeast(48)
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = rect.left.toInt()
                topMargin = rect.top.toInt()
            }
        }
    }

    private fun positionModConfigInput() {
        val engine = surfaceView?.engine ?: return
        val rect = engine.uiRenderer.modConfigScreen.currentSnapshot.activeInputRect
        if (!rect.isEmpty) {
            modConfigEditText.layoutParams = FrameLayout.LayoutParams(
                rect.width().toInt().coerceAtLeast(120),
                rect.height().toInt().coerceAtLeast(48)
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = rect.left.toInt()
                topMargin = rect.top.toInt()
            }
        }
    }

    private fun syncFocusedModConfigInput(focusedKey: String?) {
        val engine = surfaceView?.engine ?: return
        if (engine.currentAppState != AppState.MOD_CONFIG || focusedKey == null) {
            if (modConfigEditText.visibility == View.VISIBLE) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(modConfigEditText.windowToken, 0)
                modConfigEditText.clearFocus()
                modConfigEditText.visibility = View.GONE
                enableImmersiveMode()
            }
            return
        }
        val snap = engine.uiRenderer.modConfigScreen.currentSnapshot
        isSyncingModConfigInput = true
        modConfigEditText.inputType = if (snap.activeInputIsNumeric) {
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        modConfigEditText.setText(snap.activeInputText)
        modConfigEditText.setSelection(modConfigEditText.text?.length ?: 0)
        isSyncingModConfigInput = false
        positionModConfigInput()
        modConfigEditText.visibility = View.VISIBLE
        modConfigEditText.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(modConfigEditText, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun buildSettingsInputsOverlay(rootContainer: FrameLayout, glView: TessellateSurfaceView) {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()
        val pixelTypeface = resolvePixelTypeface()
        val settingsScreen = glView.engine.uiRenderer.settingsScreen

        settingsSearchEditText = BridgeEditText(this).apply {
            hint = getString(R.string.settings_search_hint)
            contentDescription = getString(R.string.settings_search_hint)
            tag = "settings_search_input"
            visibility = View.GONE
            background = null
            setTextColor(Color.TRANSPARENT)
            setHintTextColor(Color.TRANSPARENT)
            highlightColor = Color.TRANSPARENT
            isCursorVisible = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = pixelTypeface
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            minHeight = 0
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        settingsSearchEditText.setOnFocusChangeListener { _, hasFocus ->
            settingsScreen.isSearchFocused = hasFocus
            settingsScreen.rebuildLayout()
        }
        settingsSearchEditText.setOnClickListener {
            settingsScreen.isSearchFocused = true
            settingsScreen.rebuildLayout()
        }
        settingsSearchEditText.setOnEditorActionListener { v, actionId, event ->
            val isEnter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_SEARCH || isEnter) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
                v.clearFocus()
                settingsScreen.isSearchFocused = false
                settingsScreen.rebuildLayout()
                enableImmersiveMode()
                true
            } else {
                false
            }
        }
        settingsSearchEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!isSyncingSettingsSearchInput) {
                    settingsScreen.setSearchQuery(s?.toString().orEmpty())
                }
            }
        })

        settingsScreen.onSearchQueryChanged = { synced ->
            runOnUiThread {
                if (settingsSearchEditText.text?.toString().orEmpty() != synced) {
                    isSyncingSettingsSearchInput = true
                    settingsSearchEditText.setText(synced)
                    settingsSearchEditText.setSelection(synced.length)
                    isSyncingSettingsSearchInput = false
                }
                positionSettingsSearchInput()
            }
        }
        settingsScreen.onSearchBarRectChanged = {
            runOnUiThread { positionSettingsSearchInput() }
        }
        settingsScreen.onSearchFocusRequested = {
            runOnUiThread {
                if (settingsSearchEditText.visibility == View.VISIBLE) {
                    positionSettingsSearchInput()
                    settingsSearchEditText.requestFocus()
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(settingsSearchEditText, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
        settingsScreen.onInputRequest = { req ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    SettingsInputDialogs.show(
                        context = this@MainActivity,
                        engine = glView.engine,
                        request = req,
                        theme = settingsScreen.settingsTheme,
                        onDismissed = { enableImmersiveMode() }
                    )
                }
            }
        }

        rootContainer.addView(
            settingsSearchEditText,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        )
    }

    private fun positionSettingsSearchInput() {
        val engine = surfaceView?.engine ?: return
        val rect = engine.uiRenderer.settingsScreen.searchBarRect
        if (!rect.isEmpty) {
            settingsSearchEditText.layoutParams = FrameLayout.LayoutParams(
                rect.width().toInt().coerceAtLeast(1),
                rect.height().toInt().coerceAtLeast(1)
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = rect.left.toInt()
                topMargin = rect.top.toInt()
            }
        }
    }

    private fun buildCommandConsoleOverlay(rootContainer: FrameLayout) {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        val pixelTypeface = resolvePixelTypeface()
        val pixelBoldTypeface = resolvePixelTypeface(Typeface.BOLD)

        // 1. Compact semi-transparent debug toggle button at top-center
        consoleToggleButton = Button(this).apply {
            text = getString(R.string.console_toggle_label)
            contentDescription = getString(R.string.console_toggle_cd)
            tag = "console_toggle_button"
            setTextColor(Color.rgb(120, 230, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = pixelBoldTypeface
            minWidth = dp(48)
            minHeight = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(180, 14, 18, 28))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(dp(1), Color.argb(200, 70, 180, 240))
            }
            setOnClickListener { openCommandConsole() }
        }

        val toggleParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            topMargin = dp(8)
        }
        rootContainer.addView(consoleToggleButton, toggleParams)

        // 2. Semi-transparent top developer command console bar (initially hidden)
        consoleOverlayContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            tag = "console_overlay"
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.argb(210, 12, 16, 24))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(dp(1), Color.argb(220, 90, 165, 250))
            }
        }

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        consoleInputEditText = EditText(this).apply {
            hint = getString(R.string.console_input_hint)
            tag = "console_input"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.argb(150, 180, 195, 220))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = pixelTypeface
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE
            minHeight = dp(48)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.argb(170, 24, 30, 44))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
            }
            setOnEditorActionListener { _, actionId, event ->
                val isEnter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_SEND || isEnter) {
                    submitConsoleCommand()
                    true
                } else {
                    false
                }
            }
        }

        val inputParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        }
        inputRow.addView(consoleInputEditText, inputParams)

        consoleRunButton = Button(this).apply {
            text = getString(R.string.console_run_label)
            tag = "console_run_button"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = pixelBoldTypeface
            minWidth = dp(56)
            minHeight = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(215, 42, 132, 92))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
            }
            setOnClickListener { submitConsoleCommand() }
        }
        val runParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = dp(6)
        }
        inputRow.addView(consoleRunButton, runParams)

        consoleCloseButton = Button(this).apply {
            text = "X"
            contentDescription = getString(R.string.console_close_cd)
            tag = "console_close_button"
            setTextColor(Color.rgb(255, 190, 190))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = pixelBoldTypeface
            minWidth = dp(48)
            minHeight = dp(48)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(190, 120, 40, 48))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
            }
            setOnClickListener { closeCommandConsole() }
        }
        inputRow.addView(consoleCloseButton)

        consoleOverlayContainer.addView(
            inputRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        consoleStatusText = TextView(this).apply {
            tag = "console_status"
            setTextColor(Color.rgb(160, 220, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = pixelTypeface
            visibility = View.GONE
            setPadding(dp(4), dp(4), dp(4), 0)
        }
        consoleOverlayContainer.addView(consoleStatusText)

        val overlayWidth = dp(460).coerceAtLeast(320)
        val overlayParams = FrameLayout.LayoutParams(
            overlayWidth,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            topMargin = dp(8)
        }
        rootContainer.addView(consoleOverlayContainer, overlayParams)
    }

    fun openCommandConsole() {
        consoleToggleButton.visibility = View.GONE
        consoleOverlayContainer.visibility = View.VISIBLE
        refreshBackCallbackEnabled()
        consoleInputEditText.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(consoleInputEditText, InputMethodManager.SHOW_IMPLICIT)
    }

    fun closeCommandConsole() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(consoleInputEditText.windowToken, 0)
        consoleOverlayContainer.visibility = View.GONE
        consoleToggleButton.visibility = View.VISIBLE
        refreshBackCallbackEnabled()
        enableImmersiveMode()
    }

    fun submitConsoleCommand(): Boolean {
        val raw = consoleInputEditText.text?.toString().orEmpty()
        val engine = surfaceView?.engine ?: return false
        val result = engine.executeCommand(raw)

        consoleStatusText.visibility = View.VISIBLE
        consoleStatusText.text = result.message
        consoleStatusText.setTextColor(
            if (result.success) Color.rgb(110, 240, 165) else Color.rgb(255, 130, 130)
        )
        if (result.success) {
            consoleInputEditText.setText("")
        }
        return result.success
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enableImmersiveMode()
        }
    }

    private fun refreshBackCallbackEnabled() {
        if (!::backPressedCallback.isInitialized) return
        val engine = surfaceView?.engine
        val watchdogOpen = ::watchdogOverlay.isInitialized && watchdogOverlay.isVisible
        val benchmarkOpen = ::audioBenchmarkOverlay.isInitialized && audioBenchmarkOverlay.isVisible
        val consoleOpen = ::consoleOverlayContainer.isInitialized && consoleOverlayContainer.visibility == View.VISIBLE
        backPressedCallback.isEnabled = watchdogOpen || benchmarkOpen || consoleOpen || (engine != null && engine.currentAppState != AppState.MENU)
    }

    private fun handleBackNavigation(callback: OnBackPressedCallback) {
        if (::watchdogOverlay.isInitialized && watchdogOverlay.isVisible) {
            if (watchdogOverlay.diagnosticsPanel.visibility == View.VISIBLE) {
                watchdogOverlay.closeDiagnosticsPanel()
                refreshBackCallbackEnabled()
                return
            }
            closeAppFromWatchdog()
            return
        }
        if (::audioBenchmarkOverlay.isInitialized && audioBenchmarkOverlay.isVisible) {
            val engine = surfaceView?.engine
            when (audioBenchmarkOverlay.currentState) {
                is AudioBenchmarkController.UiState.AwaitingConsent -> engine?.audioBenchmarkController?.declineConsent()
                is AudioBenchmarkController.UiState.ReviewingResults -> engine?.audioBenchmarkController?.dismissProposal()
                is AudioBenchmarkController.UiState.Failed -> engine?.audioBenchmarkController?.dismissProposal()
                is AudioBenchmarkController.UiState.Running -> Unit // Wait or press Cancel button
                is AudioBenchmarkController.UiState.Idle -> Unit
            }
            refreshBackCallbackEnabled()
            return
        }
        val engine = surfaceView?.engine
        if (consoleOverlayContainer.visibility == View.VISIBLE) {
            closeCommandConsole()
            return
        }
        if (engine != null) {
            when (engine.currentAppState) {
                AppState.SETTINGS, AppState.DEBUG_OPTIONS -> {
                    if (engine.uiRenderer.settingsScreen.handleBackOrEscape()) {
                        refreshBackCallbackEnabled()
                        return
                    }
                    engine.navigateBackFromSettings()
                    return
                }
                AppState.MOD_CONFIG -> {
                    engine.navigateBackFromModConfig()
                    return
                }
                AppState.MODS -> {
                    if (engine.uiRenderer.modsScreen.handleBackOrEscape()) {
                        refreshBackCallbackEnabled()
                        return
                    }
                    engine.setAppState(AppState.MENU)
                    return
                }
                AppState.CREATE_WORLD -> {
                    engine.setAppState(AppState.WORLD_SELECT)
                    return
                }
                AppState.LOADING_WORLD -> {
                    if (engine.uiRenderer.worldLoadingScreen.getErrorMessage() != null) {
                        engine.dismissFailedWorldLoad()
                    } else {
                        engine.cancelWorldLoading()
                    }
                    return
                }
                AppState.SAVING_WORLD -> {
                    if (!engine.isSaveQuitInProgress && engine.uiRenderer.saveQuitScreen.isFailureDisplayed()) {
                        engine.returnToWorldFromFailedSaveQuit()
                    }
                    return
                }
                AppState.WORLD_SELECT -> {
                    engine.setAppState(AppState.MENU)
                    return
                }
                AppState.PLAYING -> {
                    engine.setPaused(!engine.isPaused)
                    return
                }
                AppState.INVENTORY -> {
                    engine.closeInventory()
                    return
                }
                AppState.MENU -> Unit
            }
        }
        callback.isEnabled = false
        onBackPressedDispatcher.onBackPressed()
        refreshBackCallbackEnabled()
    }

    private fun enableImmersiveMode() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.let { controller ->
                    controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                )
            }
        } catch (_: RuntimeException) {
            // Ignore immersive mode failures on unattached or virtual cloud displays
        }
    }

    override fun onResume() {
        super.onResume()
        surfaceView?.handleResume()
        surfaceView?.engine?.refreshChronos?.let { chronos ->
            chronos.displayRefreshRateHz = resolveDisplayRefreshRateHz()
            chronos.startOnCurrentThread()
        }
        if (::loadingOverlay.isInitialized && loadingOverlay.isVisible) {
            loadingOverlay.startTickerIfNeeded()
        }
        if (::startupWatchdog.isInitialized) {
            startupWatchdog.onActivityResumed()
        }
    }

    override fun onPause() {
        if (::slidingToastOverlay.isInitialized) {
            slidingToastOverlay.onAppPauseOrRecreate()
        }
        if (::startupWatchdog.isInitialized) {
            startupWatchdog.onActivityPaused()
        }
        surfaceView?.engine?.refreshChronos?.stop()
        surfaceView?.handlePause()
        super.onPause()
    }

    override fun onDestroy() {
        if (::slidingToastOverlay.isInitialized) {
            slidingToastOverlay.onAppPauseOrRecreate()
        }
        if (::loadingOverlay.isInitialized) {
            loadingOverlay.dispose()
        }
        surfaceView?.engine?.refreshChronos?.stop()
        if (::startupWatchdog.isInitialized) {
            startupWatchdog.notifyShuttingDown()
            startupWatchdog.dispose()
        }
        // Single lifecycle owner: non-blocking shutdown handoff; never block main thread on disk IO.
        surfaceView?.engine?.onActivityDestroy()
        surfaceView?.handleDestroy()
        surfaceView = null
        if (installedUncaughtHandler != null && Thread.getDefaultUncaughtExceptionHandler() === installedUncaughtHandler) {
            Thread.setDefaultUncaughtExceptionHandler(previousUncaughtHandler)
        }
        installedUncaughtHandler = null
        previousUncaughtHandler = null
        super.onDestroy()
    }

    private fun resolveDisplayRefreshRateHz(): Float {
        val candidate = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display?.refreshRate
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay?.refreshRate
            }
        } catch (_: UnsupportedOperationException) {
            null
        } catch (_: RuntimeException) {
            null
        } ?: try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
            dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate
        } catch (_: RuntimeException) {
            null
        }
        return candidate?.takeIf { it.isFinite() && it > 0f } ?: 60f
    }

    private class BridgeEditText(context: Context) : EditText(context) {
        var onSelectionMoved: ((Int) -> Unit)? = null

        override fun onSelectionChanged(selStart: Int, selEnd: Int) {
            super.onSelectionChanged(selStart, selEnd)
            onSelectionMoved?.invoke(selStart.coerceAtLeast(0))
        }
    }
}
