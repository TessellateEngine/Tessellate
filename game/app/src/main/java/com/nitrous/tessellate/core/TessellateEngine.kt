package com.nitrous.tessellate.core

import android.content.Context
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.nitrous.tessellate.audio.AudioBackend
import com.nitrous.tessellate.audio.AudioManager
import com.nitrous.tessellate.audio.OboeAudioFramework
import com.nitrous.tessellate.audio.SoundDecoder
import com.nitrous.tessellate.audio.SoundRegistry
import com.nitrous.tessellate.audio.WavSoundDecoder
import com.nitrous.tessellate.command.CommandConsole
import com.nitrous.tessellate.command.CommandResult
import com.nitrous.tessellate.graphics.Camera3D
import com.nitrous.tessellate.graphics.GlesGraphicsBackend
import com.nitrous.tessellate.graphics.PanoramaCapture
import com.nitrous.tessellate.graphics.PanoramaCaptureResult
import com.nitrous.tessellate.input.TouchInputController
import com.nitrous.tessellate.logging.MemoryProfiler
import com.nitrous.tessellate.logging.TessellateLogcatReader
import com.nitrous.tessellate.modding.LoadedMod
import com.nitrous.tessellate.modding.LuaModRuntime
import com.nitrous.tessellate.modding.ModRegistry
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.save.AsyncWorldLoader
import com.nitrous.tessellate.save.PreparedWorldLoadResult
import com.nitrous.tessellate.save.TrfMigrationRequiredException
import com.nitrous.tessellate.save.WorldLoadTarget
import com.nitrous.tessellate.save.WorldSaveData
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.scene.VoxelScene
import com.nitrous.tessellate.scene.WorldScene
import com.nitrous.tessellate.settings.CacheClearResult
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.ReferenceActionResult
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.settings.SettingsRegistry
import com.nitrous.tessellate.settings.SystemSettingsActions
import com.nitrous.tessellate.settings.VanillaSettingsRegistrar
import com.nitrous.tessellate.telemetry.AndroidMemorySampler
import com.nitrous.tessellate.telemetry.BenchmarkTelemetryProvider
import com.nitrous.tessellate.telemetry.BenchmarkTelemetrySnapshot
import com.nitrous.tessellate.telemetry.CborCacheOutcome
import com.nitrous.tessellate.telemetry.RefreshChronos
import com.nitrous.tessellate.telemetry.StageStatus
import com.nitrous.tessellate.telemetry.StartupLifecycleStage
import com.nitrous.tessellate.telemetry.StartupLifecycleTracker
import com.nitrous.tessellate.texture.TextureConstants
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.ui.LoadingModEntry
import com.nitrous.tessellate.ui.LoadingScreenSnapshot
import com.nitrous.tessellate.ui.MenuButtonId
import com.nitrous.tessellate.ui.StartupLoadingOverlayController
import com.nitrous.tessellate.ui.TexturedUiRenderer
import com.nitrous.tessellate.ui.WorldLoadStage
import com.nitrous.tessellate.watchdog.SafeModeConfig
import com.nitrous.tessellate.watchdog.StartupFailureCategory
import com.nitrous.tessellate.watchdog.StartupStage
import com.nitrous.tessellate.world.ChunkMesh
import com.nitrous.tessellate.world.CloudForecastAssetLoader
import com.nitrous.tessellate.world.WorldSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Scene execution mode for Tessellate.
 */
enum class SceneMode {
    WORLD,      // First-person voxel world gameplay
    SHOWCASE    // Diagnostic orbit showcase for block and texture inspection
}

/**
 * Reasons a lifecycle-driven world save was requested.
 */
enum class LifecycleSaveReason {
    PAUSE_CHECKPOINT,
    USER_PAUSE_OVERLAY,
    AUTOSAVE,
    SHUTDOWN_FINAL
}

/**
 * Primary engine runtime for Tessellate.
 * Coordinates OpenGL ES 3.0 graphics loop, first-person player physics,
 * multitouch input controller, data-driven settings & modding, and in-game custom textured UI.
 */
class TessellateEngine(
    private val context: Context,
    override val backend: GlesGraphicsBackend = GlesGraphicsBackend(),
    private val autoInitialize: Boolean = true,
    val audioBackend: AudioBackend = OboeAudioFramework(context)
) : IGraphicsRuntime, GLSurfaceView.Renderer, BenchmarkTelemetryProvider {

    val appContext: Context
        get() = context

    override val texturePipeline = TexturePipeline(context)
    override val camera = Camera3D()

    val settingsManager = SettingsManager(context)
    val settingsRegistry = SettingsRegistry()

    @Volatile
    var currentSettings: GameSettings = GameSettings()
        private set

    @Volatile
    var activeSafeModeConfig: SafeModeConfig = SafeModeConfig()
        private set

    @Volatile
    private var contentInitialized: Boolean = false

    @Volatile
    private var modsInitialized: Boolean = false

    @Volatile
    private var hasGlSurfaceCreationBeenAttempted: Boolean = false

    @Volatile
    var isStartupInitialized: Boolean = false
        private set

    @Volatile
    var rendererInitialized: Boolean = false
        private set

    @Volatile
    var isEngineDestroyed: Boolean = false
        private set

    @Volatile
    private var nonGlResourcesReleased: Boolean = false

    private var glResourcesReleased: Boolean = false

    @Volatile
    var unsupportedGlesDetected: Boolean = false
        private set

    fun notifyUnsupportedGles(details: String) {
        if (!unsupportedGlesDetected) {
            unsupportedGlesDetected = true
            onUnsupportedGlesVersion?.invoke(details)
        }
    }

    @Volatile
    var startupStage: StartupStage = StartupStage.ENGINE_CONSTRUCTED
        private set

    @Volatile
    var startupFailureStage: StartupStage? = null
        private set

    @Volatile
    var startupFailureCategory: StartupFailureCategory? = null
        private set

    // Defer eager world terrain gen when autoInitialize=false so watchdog installs before registry bootstrap
    val worldScene = WorldScene(backend, deferWorldInit = !autoInitialize)
    val showcaseScene = VoxelScene(backend)
    val touchController = TouchInputController()

    @Volatile
    var currentAppState: AppState = AppState.MENU
        private set

    @Volatile
    var isPaused: Boolean = false
        private set

    @Volatile
    var settingsReturnState: AppState = AppState.MENU
        private set

    @Volatile
    var currentSceneMode: SceneMode = SceneMode.WORLD
        private set

    private val modeLock = Any()
    private val settingsLock = Any()
    private val startupLock = Any()
    private val lifecycleSaveLock = Any()

    @Volatile
    private var checkpointSavedSinceLastActivity: Boolean = false

    @Volatile
    private var shutdownSaveDispatched: Boolean = false

    @Volatile
    var lastLifecycleSaveJob: Job? = null
        private set

    @Volatile
    var lifecycleSaveDispatchCount: Int = 0
        private set

    @Volatile
    internal var testRegistryInitHook: (() -> Unit)? = null

    @Volatile
    internal var testRendererInitHook: (() -> Unit)? = null

    @Volatile
    internal var worldLoadIoDispatcher: CoroutineDispatcher = Dispatchers.IO

    @Volatile
    internal var worldLoadCpuDispatcher: CoroutineDispatcher = Dispatchers.Default

    @Volatile
    internal var testWorldLoadWorkerHook: ((WorldLoadStage) -> Unit)? = null

    @Volatile
    internal var testGlUploadHook: ((Int) -> Unit)? = null

    private val asyncTransitionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val saveQuitLock = Any()
    private val activeSaveQuitSeq = AtomicLong(0L)
    @Volatile
    var isSaveQuitInProgress: Boolean = false
        private set
    @Volatile
    private var activeSaveQuitDeferred: CompletableDeferred<Boolean>? = null
    private val pendingSaveQuitCompletion = AtomicReference<Pair<Long, Result<Boolean>>?>(null)

    private val worldLoadLock = Any()
    private val worldLoadGen = AtomicLong(0L)
    @Volatile
    private var activeWorldLoadJob: Job? = null
    private val pendingPreparedWorldLoad = AtomicReference<PreparedWorldLoadResult?>(null)
    private val pendingWorldLoadError = AtomicReference<Pair<Long, String>?>(null)
    private val pendingTrfMigrationDialog = AtomicReference<Pair<String, String>?>(null)
    @Volatile
    var lastTrfMigrationDialog: Pair<String, String>? = null
        private set

    var onAppStateChanged: ((AppState) -> Unit)? = null
    var onPauseStateChanged: ((Boolean) -> Unit)? = null
    var onSurfaceLayoutChanged: ((Int, Int) -> Unit)? = null
    var onFirstFrameRendered: (() -> Unit)? = null
    var onStartupFailure: ((Throwable) -> Unit)? = null
    var onStartupStageChanged: ((StartupStage, Throwable?) -> Unit)? = null
    var onSafeModeChanged: ((SafeModeConfig) -> Unit)? = null
    var onUnsupportedGlesVersion: ((String) -> Unit)? = null
    var onTrfMigrationRequired: ((title: String, message: String) -> Unit)? = null
    var quitHandler: () -> Unit = { Log.w(TAG, "quitHandler invoked before Activity attached") }
    var appFolderIntentLauncher: ((Intent) -> Boolean)? = null
    var modsFolderIntentLauncher: ((Intent) -> Boolean)? = null
    var shareLogsIntentLauncher: ((Intent) -> Boolean)? = null
    var shareMemoryProfileIntentLauncher: ((Intent) -> Boolean)? = null
    var panoramaShareIntentLauncher: ((Intent) -> Boolean)? = null
    var onPanoramaStatusChanged: ((String, Boolean) -> Unit)? = null
    var modLinkLauncher: ((Intent) -> Boolean)? = null
    var onModConfigInputFocusChanged: ((String?) -> Unit)? = null

    val logcatReader = TessellateLogcatReader()
    val modAlertManager = com.nitrous.tessellate.modding.ModAlertManager()
    val memoryProfiler = MemoryProfiler()
    val startupLifecycleTracker = StartupLifecycleTracker()
    val androidMemorySampler = AndroidMemorySampler(
        trackedDirectBytesProvider = { worldScene.worldRenderer.nativeBufferPool.trackedDirectBytes }
    )
    val refreshChronos = RefreshChronos()
    // TDD-034b: benchmark-gated optimization controllers (ALL disabled by default)
    val occlusionCuller = com.nitrous.tessellate.optimization.ConservativeOcclusionCuller(enabled = false)
    val uiFrequencyController = com.nitrous.tessellate.optimization.UiFrequencyController(enabled = false)
    val debugHudLineRegistry = com.nitrous.tessellate.ui.DebugHudLineRegistry()
    val sharedItemTextureCache = com.nitrous.tessellate.texture.SharedItemTextureCache()
    val fastBootPrefetcher = com.nitrous.tessellate.optimization.AndroidFastBootAdapter.createPrefetcher(context, enabled = false)
    val textLayoutCache = com.nitrous.tessellate.optimization.TextLayoutCache(enabled = false)

    fun resetFastBootCatalog(): Boolean {
        return fastBootPrefetcher.catalogStore.reset()
    }

    private fun startFastBootPrefetchIfEnabled() {
        if (!fastBootPrefetcher.enabled || fastBootPrefetcher.isRunning || fastBootPrefetcher.isCancelled) return
        val existing = fastBootPrefetcher.catalogStore.loadCatalog()
        val catalog = if (existing.isNotEmpty()) {
            existing
        } else {
            val defaultCatalog = DEFAULT_FASTBOOT_CLASSES.filter {
                com.nitrous.tessellate.optimization.FastBootPrefetcher.isSafeToPrefetch(it)
            }
            fastBootPrefetcher.catalogStore.saveCatalog(defaultCatalog)
            defaultCatalog
        }
        if (catalog.isNotEmpty()) {
            fastBootPrefetcher.startPrefetchAsync(catalog, javaClass.classLoader ?: ClassLoader.getSystemClassLoader())
        }
    }
    val panoramaCapture = PanoramaCapture(
        context = context,
        backend = backend,
        rendererInfoProvider = {
            mapOf(
                "apiVersion" to backend.apiVersion,
                "vendor" to backend.vendorInfo,
                "renderer" to backend.rendererInfo
            )
        }
    )
    val audioSoundRegistry = SoundRegistry(
        decoder = SoundDecoder { path, bytes -> WavSoundDecoder.decode(path, bytes) },
        rawAssetLoader = { path ->
            try {
                context.assets.open(path).use { it.readBytes() }
            } catch (_: Throwable) {
                null
            }
        }
    )
    val audioManager: AudioManager = AudioManager(
        backend = audioBackend,
        soundRegistry = audioSoundRegistry
    )

    @Volatile
    var isAudioBenchmarkPaused: Boolean = false
        private set

    private val audioPrefs by lazy {
        context.getSharedPreferences(AUDIO_PREFS_NAME, Context.MODE_PRIVATE)
    }

    val slidingToastManager: com.nitrous.tessellate.ui.SlidingToastManager by lazy {
        com.nitrous.tessellate.ui.SlidingToastManager()
    }

    /**
     * Collects current device/engine/thermal context for benchmark validity & export (TDD-035e §2.4 & §3).
     * Missing or unavailable fields remain `null` and serialize explicitly as `"unavailable"`.
     */
    fun buildBenchmarkMeasurementContext(): com.nitrous.tessellate.audio.BenchmarkMeasurementContext {
        val model = android.os.Build.MODEL?.takeIf { it.isNotBlank() }
        val abis = android.os.Build.SUPPORTED_ABIS?.joinToString(",")?.takeIf { it.isNotBlank() }
        val appVer = try {
            com.nitrous.tessellate.BuildConfig.VERSION_NAME.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
        val thermal = try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val pm = context.getSystemService(android.os.PowerManager::class.java)
                when (pm?.currentThermalStatus) {
                    android.os.PowerManager.THERMAL_STATUS_NONE -> "NONE"
                    android.os.PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
                    android.os.PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
                    android.os.PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
                    android.os.PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
                    android.os.PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
                    android.os.PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
                    else -> null
                }
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
        val flags = linkedMapOf(
            "native_simd" to com.nitrous.tessellate.BuildConfig.HAS_NATIVE_SIMD,
            "native_oboe" to com.nitrous.tessellate.BuildConfig.HAS_NATIVE_OBOE
        )
        return com.nitrous.tessellate.audio.BenchmarkMeasurementContext(
            deviceModel = model,
            cpuFeatures = abis,
            compiledInFlags = flags,
            appVersion = appVer,
            engineVersion = "tessellate-035e",
            tickRateHz = 20,
            thermalState = thermal
        )
    }

    val audioBenchmarkController: com.nitrous.tessellate.audio.AudioBenchmarkController by lazy {
        val alreadyOffered = audioPrefs.getBoolean(KEY_FIRST_LAUNCH_BENCHMARK_OFFERED, false)
        com.nitrous.tessellate.audio.AudioBenchmarkController(
            audioManager = audioManager,
            onPauseGameplayChanged = { shouldPause ->
                isAudioBenchmarkPaused = shouldPause
                if (currentAppState == AppState.PLAYING) {
                    setPaused(shouldPause)
                }
            },
            onFirstLaunchOfferPersisted = {
                audioPrefs.edit().putBoolean(KEY_FIRST_LAUNCH_BENCHMARK_OFFERED, true).apply()
            },
            initialFirstLaunchOffered = alreadyOffered,
            contextProvider = { buildBenchmarkMeasurementContext() }
        )
    }

    fun isInActiveWorld(): Boolean {
        return (!worldScene.world.isDestroyed && worldScene.currentSession != null) ||
            currentAppState == AppState.PLAYING
    }

    /**
     * Requests a manual benchmark recalibration using the unified everything-benchmark controller.
     * Strictly throws [IllegalStateException] while inside an active world.
     */
    fun requestBenchmarkRecalibration(scope: com.nitrous.tessellate.audio.BenchmarkScope = com.nitrous.tessellate.audio.BenchmarkScope.EVERYTHING) {
        audioBenchmarkController.requestRecalibration(inWorld = isInActiveWorld(), scope = scope)
    }

    /**
     * Audio-tab trigger delegating into the single unified benchmark controller (TDD-035e §2.5-2.6).
     */
    fun requestAudioBenchmarkRecalibration() {
        requestBenchmarkRecalibration(com.nitrous.tessellate.audio.BenchmarkScope.AUDIO_ONLY)
    }

    val uiRenderer: TexturedUiRenderer

    private var _luaModRuntime: LuaModRuntime? = null
    val luaModRuntime: LuaModRuntime
        get() = _luaModRuntime ?: error("LuaModRuntime is not initialized yet")

    fun luaModRuntimeOrNull(): LuaModRuntime? = _luaModRuntime

    val modRegistry: ModRegistry

    private val initialSettingsDeferred = CompletableDeferred<Unit>()
    val initialSettingsLoadJob: Job
        get() = initialSettingsDeferred

    init {
        com.nitrous.tessellate.optimization.SoaBenchmarkRunner.defaultGcCountProvider =
            com.nitrous.tessellate.telemetry.AndroidGcCountProvider
        AndroidRegistryBootstrap.registerDefaultAssetSource(context)
        worldScene.worldRenderer.shaderSourceLoader = { assetPath ->
            try {
                context.assets.open(assetPath).bufferedReader().use { it.readText() }
            } catch (_: Throwable) {
                null
            }
        }
        VanillaSettingsRegistrar.registerAll(this, settingsRegistry)
        _luaModRuntime = LuaModRuntime(this, settingsRegistry)
        worldScene.worldRenderer.occlusionCuller = occlusionCuller
        worldScene.onTickListener = { dt ->
            checkpointSavedSinceLastActivity = false
            uiFrequencyController.recordWorldTick()
            audioManager.onGameTick()
            luaModRuntimeOrNull()?.dispatchTick(dt)
        }
        worldScene.onBlockBrokenListener = { x, y, z, id ->
            checkpointSavedSinceLastActivity = false
            audioManager.onBlockChanged(x.toInt(), y.toInt(), z.toInt())
            luaModRuntimeOrNull()?.dispatchBlockBroken(x, y, z, id)
        }
        worldScene.onPlayerInteractListener = { x, y, z, face, item ->
            checkpointSavedSinceLastActivity = false
            luaModRuntimeOrNull()?.dispatchPlayerInteract(x, y, z, face, item) ?: true
        }
        worldScene.onSaveWorldListener = {
            luaModRuntimeOrNull()?.saveAllScratchpads()
        }
        worldScene.onWorldOpenedListener = { worldId ->
            attachSpatialAudioWorldBindings()
            audioManager.onWorldGeometryChanged()
            luaModRuntimeOrNull()?.onWorldOpened(worldId)
        }
        worldScene.onWorldClosedListener = {
            audioManager.onWorldGeometryChanged()
            luaModRuntimeOrNull()?.onWorldClosed()
        }
        attachSpatialAudioWorldBindings()
        modRegistry = ModRegistry(context, _luaModRuntime)
        uiRenderer = TexturedUiRenderer(context, this, backend, autoLoadDiskResources = autoInitialize)
        uiRenderer.bitmapFontRenderer.textLayoutCache = textLayoutCache
        com.nitrous.tessellate.settings.QualitySettingsRegistrar.syncDistantViewSectionStrike(this)
        modRegistry.onRestartStateChanged = {
            uiRenderer.settingsScreen.refreshDynamicState()
            uiRenderer.modsScreen.refreshMods()
        }

        settingsRegistry.onPersistSetting = { def, sanitizedValue ->
            if (def.isModSetting) {
                synchronized(settingsLock) {
                    val updatedMap = currentSettings.modValues.toMutableMap()
                    val updatedOwners = currentSettings.modValueOwners.toMutableMap()
                    val ownerStableId = def.ownerModId?.let { _luaModRuntime?.getStableIdentity(it) }
                    if (sanitizedValue != null) {
                        updatedMap[def.id] = sanitizedValue.toString()
                        if (!ownerStableId.isNullOrBlank()) {
                            updatedOwners[def.id] = ownerStableId
                        }
                    }
                    val updated = currentSettings.copy(
                        modValues = updatedMap,
                        modValueOwners = updatedOwners
                    )
                    currentSettings = updated
                    settingsManager.saveSettings(updated)
                }
            }
        }
        settingsRegistry.onResetDefaults = {
            synchronized(settingsLock) {
                val defaults = GameSettings(
                    modValues = currentSettings.modValues,
                    modValueOwners = currentSettings.modValueOwners
                )
                applySettings(defaults)
                settingsManager.saveSettings(defaults)
            }
        }
        settingsRegistry.addChangeListener {
            uiRenderer.settingsScreen.refreshDynamicState()
        }

        if (autoInitialize) {
            initializeStartup().exceptionOrNull()?.let { throw it }
        }
    }

    private fun updateStartupStage(stage: StartupStage, error: Throwable? = null) {
        startupStage = stage
        onStartupStageChanged?.invoke(stage, error)
    }

    /**
     * Runs failure-prone content/mod/settings startup under an explicit recoverable boundary.
     * Idempotent once initialized cleanly for the current [safeModeConfig].
     */
    fun initializeStartup(safeModeConfig: SafeModeConfig = activeSafeModeConfig): Result<Unit> {
        synchronized(startupLock) {
            if (isEngineDestroyed) {
                val err = IllegalStateException("Engine is already destroyed")
                return Result.failure(err)
            }
            if (isStartupInitialized && safeModeConfig == activeSafeModeConfig) {
                return Result.success(Unit)
            }
            activeSafeModeConfig = safeModeConfig
            startupFailure = null
            startupFailureStage = null
            startupFailureCategory = null

            // Stage 0: settings-debug load FIRST (debug/experiment flags can affect loading screen),
            // followed immediately by settings-normal load (TDD-034a).
            var currentStage = StartupStage.SETTINGS_LOADING
            var currentCategory = StartupFailureCategory.SETTINGS_INTEGRITY
            var activeLifecycleStage = StartupLifecycleStage.SETTINGS_DEBUG_LOAD
            try {
                // Step 1: settings-debug load (loaded FIRST)
                activeLifecycleStage = StartupLifecycleStage.SETTINGS_DEBUG_LOAD
                startupLifecycleTracker.beginStage(StartupLifecycleStage.SETTINGS_DEBUG_LOAD)
                val initialOutcome = settingsManager.loadSettingsWithOutcomeBlocking()
                val debugSnapshot = initialOutcome.settings
                logcatReader.bufferCapacity = debugSnapshot.logcatBufferSize
                logcatReader.verboseLoggingEnabled = debugSnapshot.enableVerboseLogging
                worldScene.profiler.enabled =
                    debugSnapshot.enableNanoTimeProfiler && !(safeModeConfig.enabled && safeModeConfig.disableNanoTimeProfiler)
                startupLifecycleTracker.endStage(
                    StartupLifecycleStage.SETTINGS_DEBUG_LOAD,
                    StageStatus.OK,
                    detail = "source=${initialOutcome.source.name}"
                )

                // Step 2: settings-normal load
                activeLifecycleStage = StartupLifecycleStage.SETTINGS_NORMAL_LOAD
                startupLifecycleTracker.beginStage(StartupLifecycleStage.SETTINGS_NORMAL_LOAD)
                updateStartupStage(StartupStage.SETTINGS_LOADING)
                applySettings(debugSnapshot)
                for ((modSettingId, rawVal) in debugSnapshot.modValues) {
                    val def = settingsRegistry.getSetting(modSettingId)
                    if (def?.isModSetting == true) {
                        val ownerId = def.ownerModId?.let { _luaModRuntime?.getStableIdentity(it) }
                        val savedOwner = debugSnapshot.modValueOwners[modSettingId]
                        if (!ownerId.isNullOrBlank() && savedOwner == ownerId) {
                            settingsRegistry.setValue(modSettingId, rawVal, persist = false)
                        }
                    }
                }
                startupLifecycleTracker.endStage(
                    StartupLifecycleStage.SETTINGS_NORMAL_LOAD,
                    StageStatus.OK,
                    detail = "source=${initialOutcome.source.name}"
                )
                initialSettingsDeferred.complete(Unit)

                // Step 3: Registry bootstrap + CBOR cache outcome
                currentStage = StartupStage.REGISTRY_INITIALIZING
                currentCategory = StartupFailureCategory.REGISTRY_OR_CONTENT
                updateStartupStage(StartupStage.REGISTRY_INITIALIZING)
                activeLifecycleStage = StartupLifecycleStage.REGISTRY_BOOTSTRAP
                startupLifecycleTracker.beginStage(StartupLifecycleStage.REGISTRY_BOOTSTRAP)
                startupLifecycleTracker.beginStage(StartupLifecycleStage.CBOR_CACHE)
                testRegistryInitHook?.invoke()
                AndroidRegistryBootstrap.initialize(context)
                val cacheOutcome = when (com.nitrous.tessellate.registry.RegistryBootstrap.lastCborCacheOutcome) {
                    "HIT" -> CborCacheOutcome.HIT
                    "REBUILD" -> CborCacheOutcome.REBUILD
                    "MISS" -> CborCacheOutcome.MISS
                    else -> CborCacheOutcome.NONE
                }
                startupLifecycleTracker.recordCborCacheOutcome(cacheOutcome, cacheOutcome.label)
                startupLifecycleTracker.endStage(
                    StartupLifecycleStage.CBOR_CACHE,
                    StageStatus.OK,
                    detail = cacheOutcome.label
                )
                startupLifecycleTracker.endStage(
                    StartupLifecycleStage.REGISTRY_BOOTSTRAP,
                    StageStatus.OK,
                    detail = "jsonParsed=${com.nitrous.tessellate.registry.RegistryBootstrap.lastJsonFilesParsedCount}"
                )

                // Step 4: World code init (hot world code init with chunk-batch progress heartbeat)
                activeLifecycleStage = StartupLifecycleStage.WORLD_CODE_INIT
                startupLifecycleTracker.beginStage(StartupLifecycleStage.WORLD_CODE_INIT, totalWorkUnits = 9)
                worldScene.ensureInitialWorldInitialized { completed, total ->
                    startupLifecycleTracker.updateStageProgress(
                        StartupLifecycleStage.WORLD_CODE_INIT,
                        completed,
                        total
                    )
                }
                contentInitialized = true
                startupLifecycleTracker.endStage(StartupLifecycleStage.WORLD_CODE_INIT, StageStatus.OK)

                // Step 5: Audio framework init (native Oboe with AudioTrack fallback)
                currentStage = StartupStage.MODS_INITIALIZING
                currentCategory = StartupFailureCategory.REGISTRY_OR_CONTENT
                updateStartupStage(StartupStage.MODS_INITIALIZING)
                logcatReader.start()
                memoryProfiler.sampleNow()
                androidMemorySampler.sampleNow()
                activeLifecycleStage = StartupLifecycleStage.AUDIO_FRAMEWORK_INIT
                startupLifecycleTracker.beginStage(StartupLifecycleStage.AUDIO_FRAMEWORK_INIT)
                val audioOk = runCatching { audioManager.start() }
                    .onFailure { Log.w(TAG, "AudioManager start failed; continuing silently", it) }
                    .isSuccess
                startupLifecycleTracker.endStage(
                    StartupLifecycleStage.AUDIO_FRAMEWORK_INIT,
                    if (audioOk) StageStatus.OK else StageStatus.FAILED,
                    error = if (audioOk) null else "AudioManager start failed"
                )

                // Step 6: LuaKT runtime init & mod loader scan + manifest + permission resolution
                if (!safeModeConfig.enabled || !safeModeConfig.skipModsOnBoot) {
                    activeLifecycleStage = StartupLifecycleStage.LUAKT_RUNTIME_INIT
                    startupLifecycleTracker.beginStage(StartupLifecycleStage.LUAKT_RUNTIME_INIT)
                    val luaReady = (_luaModRuntime != null)
                    startupLifecycleTracker.endStage(
                        StartupLifecycleStage.LUAKT_RUNTIME_INIT,
                        if (luaReady) StageStatus.OK else StageStatus.FAILED
                    )

                    activeLifecycleStage = StartupLifecycleStage.MOD_LOADER_SCAN
                    startupLifecycleTracker.beginStage(StartupLifecycleStage.MOD_LOADER_SCAN)
                    val loadedMods = modRegistry.initializeAndLoadAll()
                    modsInitialized = true
                    startupLifecycleTracker.updateStageProgress(
                        StartupLifecycleStage.MOD_LOADER_SCAN,
                        loadedMods.size,
                        loadedMods.size
                    )
                    startupLifecycleTracker.endStage(
                        StartupLifecycleStage.MOD_LOADER_SCAN,
                        StageStatus.OK,
                        detail = "mods=${loadedMods.size}"
                    )
                } else {
                    startupLifecycleTracker.skipStage(StartupLifecycleStage.LUAKT_RUNTIME_INIT, "safe mode")
                    startupLifecycleTracker.skipStage(StartupLifecycleStage.MOD_LOADER_SCAN, "safe mode")
                }

                uiRenderer.worldSelectScreen.refreshWorlds()
                uiRenderer.reloadUiLayout(
                    bypassUserOverrides = safeModeConfig.enabled && safeModeConfig.bypassUserUiOverrides
                )
                uiRenderer.settingsScreen.rebuildLayout()

                // Launch FastBoot background class prefetch ONLY when explicitly enabled
                startFastBootPrefetchIfEnabled()

                isStartupInitialized = true
                onSafeModeChanged?.invoke(safeModeConfig)
                return Result.success(Unit)
            } catch (t: Throwable) {
                startupLifecycleTracker.failStage(activeLifecycleStage, t)
                cleanupPartialInitialization(currentStage, currentCategory, t)
                return Result.failure(t)
            }
        }
    }

    /**
     * Re-applies current settings with updated ephemeral [SafeModeConfig] overrides
     * without overwriting user preferences on disk.
     */
    fun applySafeModeConfig(config: SafeModeConfig) {
        activeSafeModeConfig = config
        if (!config.enabled && isStartupInitialized && !modsInitialized) {
            modRegistry.initializeAndLoadAll()
            modsInitialized = true
        }
        applySettings(currentSettings)
        uiRenderer.reloadUiLayout(
            bypassUserOverrides = config.enabled && config.bypassUserUiOverrides
        )
        uiRenderer.settingsScreen.refreshDynamicState()
        onSafeModeChanged?.invoke(config)
    }

    /**
     * Exits Safe Mode back into normal runtime configuration without modifying user settings on disk.
     */
    fun restartNormallyFromSafeMode(): Result<Unit> {
        val normalConfig = SafeModeConfig(enabled = false)
        return if (!isStartupInitialized) {
            initializeStartup(normalConfig)
        } else {
            try {
                applySafeModeConfig(normalConfig)
                Result.success(Unit)
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
    }

    /**
     * Safely cleans up any partially initialized subsystems after a startup failure.
     * Idempotent and null-safe regardless of how far initialization progressed.
     */
    fun cleanupPartialInitialization(
        failedStage: StartupStage = startupFailureStage ?: startupStage,
        category: StartupFailureCategory = startupFailureCategory ?: StartupFailureCategory.UNKNOWN,
        error: Throwable? = startupFailure
    ) {
        synchronized(startupLock) {
            isStartupInitialized = false
            rendererInitialized = false
            hasRenderedFirstFrame = false
            startupFailure = error
            startupFailureStage = failedStage
            startupFailureCategory = category
            cleanupPartialGlResourcesLocked()
            if (failedStage == StartupStage.REGISTRY_INITIALIZING || failedStage == StartupStage.MODS_INITIALIZING) {
                contentInitialized = false
                try {
                    com.nitrous.tessellate.registry.RegistryBootstrap.resetAfterFailedInitialization()
                } catch (_: Throwable) {
                    // Best-effort cleanup
                }
            }
            initialSettingsDeferred.complete(Unit)
            updateStartupStage(StartupStage.FAILED, error)
        }
    }

    private fun cleanupPartialGlResourcesLocked() {
        try {
            panoramaCapture.releaseOnGlThread()
        } catch (_: Throwable) {
        }
        try {
            worldScene.invalidateGlResources()
            showcaseScene.invalidateGlResources()
            uiRenderer.invalidateGlResources()
            texturePipeline.invalidateGlResources()
        } catch (_: Throwable) {
        }
        glSurfaceInitialized = false
    }

    fun toggleMod(id: String, enabled: Boolean): Boolean {
        return modRegistry.toggleMod(id, enabled)
    }

    fun applySettings(settings: GameSettings) {
        val sanitized = synchronized(settingsLock) {
            val clean = settingsManager.sanitize(settings)
            currentSettings = clean
            clean
        }
        val safeMode = activeSafeModeConfig

        synchronized(camera) {
            camera.fovDegrees = sanitized.fov
            camera.viewBobbingEnabled = sanitized.viewBobbing
            val guarded = com.nitrous.tessellate.settings.NearFarRatioGuard.guard(
                candidateNear = sanitized.nearClipDistance,
                candidateFar = sanitized.farClipDistance,
                renderDistanceChunks = sanitized.renderDistance
            )
            camera.nearPlane = guarded.near
            val farMode = com.nitrous.tessellate.world.FarplaneMode.fromWire(sanitized.farplaneMode)
            camera.farPlane = com.nitrous.tessellate.world.DistantViewDistances.computeFarPlane(
                mode = farMode,
                staticFarPlane = guarded.far,
                renderDistanceChunks = sanitized.renderDistance,
                distantViewEnabled = sanitized.distantViewEnabled,
                distantViewDistanceChunks = sanitized.distantViewDistanceChunks
            )
            camera.updateProjection()
        }

        touchController.lookSensitivityX = sanitized.sensitivity
        touchController.lookSensitivityY = sanitized.sensitivity
        touchController.invertYAxis = sanitized.invertYAxis
        touchController.uiScale = sanitized.uiScale
        touchController.recomputeControlBounds()

        val keepDebugTabVisible = sanitized.showDebugTab ||
            uiRenderer.settingsScreen.activeScreenTarget == com.nitrous.tessellate.settings.SettingScreenTarget.DEBUG_OPTIONS
        uiRenderer.settingsScreen.settingsUiController.apply {
            setShowDebugTab(keepDebugTabVisible, emitToastNotification = false)
            setEnableExperiments(sanitized.enableExperiments, emitToastNotification = false)
            setDebugForceSections(
                keyboard = sanitized.debugForceKeyboardSection,
                mouse = sanitized.debugForceMouseSection,
                controller = sanitized.debugForceControllerSection
            )
            getKeybindManager().clearBindings()
            getKeybindManager().loadPersisted(sanitized.keybinds)
        }

        // TDD-035d: install native SIMD bridge (honestly reports compiledIn=false when NDK absent)
        if (com.nitrous.tessellate.simd.SimdDispatcher.nativeBridge == null) {
            com.nitrous.tessellate.simd.SimdDispatcher.nativeBridge = com.nitrous.tessellate.simd.NativeSimdBridge
        }
        com.nitrous.tessellate.simd.SimdDispatcher.masterEnabled =
            sanitized.enableSimd && com.nitrous.tessellate.simd.SimdDispatcher.isAnyKernelSupported()
        com.nitrous.tessellate.simd.SimdDispatcher.setPathEnabled(
            com.nitrous.tessellate.simd.SimdPath.MESHING_VISIBILITY_MASKS,
            sanitized.simdMeshingVisibilityMasks
        )
        com.nitrous.tessellate.simd.SimdDispatcher.setPathEnabled(
            com.nitrous.tessellate.simd.SimdPath.DIRECT_SKYLIGHT_INIT,
            sanitized.simdDirectSkylightInit
        )
        com.nitrous.tessellate.simd.SimdDispatcher.setPathEnabled(
            com.nitrous.tessellate.simd.SimdPath.AUDIO_BULK_PROCESSING,
            sanitized.simdAudioBulkProcessing
        )
        com.nitrous.tessellate.simd.SimdDispatcher.setPathEnabled(
            com.nitrous.tessellate.simd.SimdPath.BATCHED_FRUSTUM_TESTS,
            sanitized.simdBatchedFrustumTests
        )
        com.nitrous.tessellate.simd.SimdDispatcher.setPathEnabled(
            com.nitrous.tessellate.simd.SimdPath.BATCHED_TERRAIN_NOISE,
            sanitized.simdBatchedTerrainNoise
        )
        // TDD-035.8 §2.4: register bounded ARM64 NEON Karmi JSON byte-scanner (falls back to scalar)
        if (com.nitrous.tessellate.karmi.simd.KarmiByteScannerDispatch.nativeScanner == null) {
            com.nitrous.tessellate.karmi.simd.KarmiByteScannerDispatch.nativeScanner =
                com.nitrous.tessellate.simd.NativeSimdBridge.karmiByteScanner
        }
        com.nitrous.tessellate.karmi.simd.KarmiByteScannerDispatch.nativeEnabled =
            sanitized.enableSimd && com.nitrous.tessellate.simd.NativeSimdBridge.isKarmiScannerAvailable()

        synchronized(modeLock) {
            worldScene.player.autoJump = sanitized.autoJump
            worldScene.configuredRenderDistance = sanitized.renderDistance
            worldScene.asyncMeshPrebuildEnabled =
                sanitized.asyncMeshPrebuild && !(safeMode.enabled && safeMode.disableAsyncMeshPrebuild)
            worldScene.worldRenderer.showHitboxes = sanitized.showHitboxes
            worldScene.worldRenderer.nativeBufferPool.reconfigureLimits(
                newCapacity = sanitized.nativePoolCapacity,
                newBufferBytes = sanitized.nativeBufferSizeKb * 1024
            )
            worldScene.worldRenderer.useNativeMemoryPooling = sanitized.useNativeMemoryPooling
            worldScene.worldRenderer.subDataUploadEnabled = sanitized.enableChunkSubDataUpload
            worldScene.worldRenderer.parallelMeshingEnabled =
                sanitized.parallelChunkMeshing && !(safeMode.enabled && safeMode.disableParallelMeshing)
            occlusionCuller.enabled = sanitized.enableOcclusionCulling
            occlusionCuller.mode = if (sanitized.occlusionDepthPrePass) {
                com.nitrous.tessellate.optimization.OcclusionMode.DEPTH_PRE_PASS
            } else {
                com.nitrous.tessellate.optimization.OcclusionMode.HIERARCHY_FROM_EXISTING_DEPTH
            }
            uiFrequencyController.enabled = sanitized.enableUiFrequencyDecoupling
            uiFrequencyController.hudFrequencyHz = sanitized.hudFrequencyHz
            uiFrequencyController.uiFrequencyHz = sanitized.uiFrequencyHz
            uiFrequencyController.guiFrequencyHz = sanitized.guiFrequencyHz
            slidingToastManager.defaultDurationMs = sanitized.toastDisplayDurationMs.toLong()

            // TDD-035.5b §2: wire bounded mesher, lighting, simulation, native pool, and audio controls
            worldScene.worldRenderer.parallelMesher.workerThreadCount = sanitized.meshingWorkerThreads
            worldScene.worldRenderer.parallelMesher.inFlightBudget = sanitized.meshingInFlightLimit
            worldScene.world.lightEngine.maxBudgetNs = sanitized.lightingProcessingBudgetUs.toLong() * 1_000L
            worldScene.world.lightEngine.modeController.calibrateThresholdMicros(sanitized.lightingFallbackThresholdUs.toLong())
            worldScene.world.lightEngine.modeController.mode = when (sanitized.forceLightingPath) {
                "eager" -> com.nitrous.tessellate.world.LightingMode.EAGER_WORLDGEN
                "lazyprop" -> com.nitrous.tessellate.world.LightingMode.FORCE_LAZYPROP
                else -> com.nitrous.tessellate.world.LightingMode.NORMAL
            }
            worldScene.world.tickScheduler.maxCatchupTicks = sanitized.simulationCatchUpLimit
            worldScene.world.tickScheduler.overBudgetThresholdMicros = sanitized.simulationTimeBudgetMs.toLong() * 1_000L

            fastBootPrefetcher.enabled = sanitized.enableFastBootPrefetch
            if (sanitized.enableFastBootPrefetch && isStartupInitialized) {
                startFastBootPrefetchIfEnabled()
            }
            textLayoutCache.enabled = sanitized.enableTextLayoutCache
            worldScene.profiler.enabled =
                sanitized.enableNanoTimeProfiler && !(safeMode.enabled && safeMode.disableNanoTimeProfiler)
            texturePipeline.mipmappingEnabled =
                sanitized.mipmapping && !(safeMode.enabled && safeMode.disableMipmapping)
            texturePipeline.anisotropicFilteringEnabled =
                sanitized.anisotropicFiltering && !(safeMode.enabled && safeMode.disableAnisotropicFiltering)
            texturePipeline.minificationFilter =
                com.nitrous.tessellate.world.MinificationFilterMode.fromWire(sanitized.minificationFilter)
            texturePipeline.magnificationFilter =
                com.nitrous.tessellate.world.MagnificationFilterMode.fromWire(sanitized.magnificationFilter)
            texturePipeline.lodBias = sanitized.lodBias
            texturePipeline.mipCap = sanitized.mipCap
            // TDD-035.7b §3: queue anisotropic level WITHOUT applying mid-screen; committed when leaving Settings.
            texturePipeline.setRequestedAnisotropicLevel(sanitized.anisotropicLevel)
            texturePipeline.allowAstcTextures = !(safeMode.enabled && safeMode.disableAstcTextures)

            if (!worldScene.world.isDestroyed && worldScene.world.isInfinite &&
                worldScene.world.renderDistance != sanitized.renderDistance
            ) {
                worldScene.world.updateRenderDistance(
                    newDistance = sanitized.renderDistance,
                    playerX = worldScene.player.posX,
                    playerZ = worldScene.player.posZ,
                    meshPrebuilder = if (
                        sanitized.asyncMeshPrebuild &&
                        !(safeMode.enabled && safeMode.disableAsyncMeshPrebuild)
                    ) texturePipeline else null
                )
            }

            uiRenderer.showCoordinates = sanitized.showCoordinates
            uiRenderer.showDebugHud = sanitized.showDebugHud
            uiRenderer.showRamUsage = sanitized.showRamUsage

            val verboseChanged = logcatReader.verboseLoggingEnabled != sanitized.enableVerboseLogging
            logcatReader.bufferCapacity = sanitized.logcatBufferSize
            logcatReader.verboseLoggingEnabled = sanitized.enableVerboseLogging
            if (verboseChanged && sanitized.enableVerboseLogging) {
                Log.v(TAG, "Verbose logging enabled (buffer=${sanitized.logcatBufferSize})")
            }

            val prevScale = uiRenderer.uiScale
            uiRenderer.uiScale = sanitized.uiScale
            if (prevScale != uiRenderer.uiScale) {
                uiRenderer.invalidateHud()
            }
            uiRenderer.settingsScreen.refreshDynamicState()
            audioManager.setMasterVolume(sanitized.soundVolume)
            val attenModel = com.nitrous.tessellate.audio.AttenuationModel.fromWireName(sanitized.spatialAttenuationModel)
                ?: com.nitrous.tessellate.audio.AttenuationModel.INVERSE_SQUARE
            val prevAtten = audioManager.spatialAudioSystem.attenuationConfig
            audioManager.spatialAudioSystem.attenuationConfig = prevAtten.copy(
                model = attenModel,
                referenceDistance = sanitized.spatialReferenceDistance,
                rolloffFactor = sanitized.spatialDistanceRolloff
            )
            audioManager.setAdaptiveRatePerformanceMode(sanitized.voiceQualityAdaptationEnabled)

            // TDD-035.6 / TDD-035.7b: fog, Distant View 3-layer stack, leaves quality, smooth lighting, AO, Layer 2 light, LOD bias, and LOD Rot
            val nextSmoothConfig = com.nitrous.tessellate.world.SmoothLightingConfig(
                enabled = sanitized.smoothLightingEnabled,
                profile = com.nitrous.tessellate.world.SmoothLightingProfile.fromWire(sanitized.smoothLightingProfile),
                interpolation = sanitized.smoothLightingInterpolation,
                blockShapeEvaluation = com.nitrous.tessellate.world.BlockShapeEvalMode.fromWire(sanitized.smoothLightingBlockShapeEval),
                bitwiseOptimization = sanitized.smoothLightingBitwiseOpt,
                bitwiseSimd = sanitized.smoothLightingBitwiseSimd && sanitized.enableSimd
            )
            val nextLeaves = com.nitrous.tessellate.world.LeavesQualityMode.fromWire(sanitized.leavesQualityMode)
            val nextAo = sanitized.ambientOcclusionEnabled
            val nextL2Light = com.nitrous.tessellate.world.Layer2LightSource.fromWire(sanitized.layer2LightSource)
            var meshConfigChanged = false
            worldScene.worldRenderer.apply {
                if (leavesQualityMode != nextLeaves ||
                    smoothLightingConfig != nextSmoothConfig ||
                    ambientOcclusionEnabled != nextAo
                ) {
                    meshConfigChanged = true
                }
                distanceFogEnabled = sanitized.distanceFogEnabled
                distantViewEnabled = sanitized.distantViewEnabled
                distantViewDistanceChunks = sanitized.distantViewDistanceChunks
                layer2DistanceChunks = sanitized.layer2DistanceChunks
                layer3DistanceChunks = sanitized.layer3DistanceChunks
                farplaneMode = com.nitrous.tessellate.world.FarplaneMode.fromWire(sanitized.farplaneMode)
                layer2EntitiesEnabled = sanitized.layer2EntitiesEnabled
                layer3EntityPolicy = com.nitrous.tessellate.world.Layer3EntityPolicy.fromWire(sanitized.layer3EntityPolicy)
                layer3Style = com.nitrous.tessellate.world.Layer3Style.fromWire(sanitized.layer3Style)
                leavesQualityMode = nextLeaves
                smoothLightingConfig = nextSmoothConfig
                ambientOcclusionEnabled = nextAo
                layer2LightSource = nextL2Light
                lodBias = sanitized.lodBias
                lodRotEnabled = sanitized.lodRotEnabled
                val memProfile = com.nitrous.tessellate.world.LodMemoryProfile.fromWire(sanitized.lodMemoryProfile)
                lodRegenerationQueue.maxQueueSize = memProfile.maxQueuedRegens
                lodRegenerationQueue.pauseOnFastMovement = sanitized.lodPauseOnFastMovement
                distantLodRenderer.layer3Style = layer3Style
                distantLodRenderer.layer3TextureSampling = sanitized.layer3TextureSampling
                distantLodRenderer.lodCellSize = sanitized.lodCellSize
                distantLodRenderer.lodMaxCellSize = sanitized.lodMaxCellSize
                distantLodRenderer.lodMergeAxis = com.nitrous.tessellate.world.LodMergeAxis.fromWire(sanitized.lodMergeAxis)
                distantLodRenderer.lodCaveCulling = sanitized.lodCaveCulling
                distantLodRenderer.lodBackfaceCulling = sanitized.lodBackfaceCulling
                distantLodRenderer.lodFadeEnabled = sanitized.lodFadeEnabled
                distantLodRenderer.lodUpdateRateHz = sanitized.lodUpdateRateHz
                distantLodRenderer.lodMemoryProfile = memProfile
                distantLodRenderer.lodRotEnabled = sanitized.lodRotEnabled
                if (meshConfigChanged) {
                    markAllChunksDirty()
                }
            }
            com.nitrous.tessellate.settings.QualitySettingsRegistrar.syncDistantViewSectionStrike(this)
            com.nitrous.tessellate.settings.QualitySettingsRegistrar.syncBitwiseSimdStrike(this)
        }
    }

    /**
     * Collects all 19 owned-state Debug tab diagnostics (TDD-035.5b §4) with zero live traversals.
     */
    fun collectDebugDiagnosticsSnapshot(): com.nitrous.tessellate.telemetry.DebugDiagnosticsSnapshot {
        val world = worldScene.world
        val renderer = worldScene.worldRenderer
        val voiceBudget = audioManager.getVoiceBudget()
        val lastAlloc = audioManager.voiceTieringSystem.lastAllocationReport
        val spatial = audioManager.spatialAudioSystem
        val atten = spatial.attenuationConfig
        return com.nitrous.tessellate.telemetry.DebugDiagnosticsSnapshot(
            lighting = world.lightEngine.diagnosticsSnapshot(),
            mesher = renderer.parallelMesher.diagnosticsSnapshot(),
            nativePool = renderer.nativeBufferPool.diagnosticsSnapshot(),
            world = world.diagnosticsSnapshot(),
            simulation = world.tickScheduler.diagnosticsSnapshot(),
            audio = com.nitrous.tessellate.telemetry.AudioDiagnosticsSnapshot(
                activeVoiceCount = audioManager.voiceManager.activeVoiceCount(),
                voiceBudget = voiceBudget.maxVoices,
                hardwareMaxVoices = voiceBudget.hardwareMaxVoices,
                atcEnabled = audioManager.atcSystem.isEnabled(),
                atcCulledCount = lastAlloc.culledCount,
                atcProtectedCount = lastAlloc.protectedCount,
                spatialCacheEntries = spatial.getCachedReverbChunkCount(),
                spatialTickRecomputes = spatial.tickRecomputeCount,
                spatialCacheDirty = spatial.spatialCacheDirty,
                attenuationModel = atten.model,
                referenceDistance = atten.referenceDistance,
                rolloffFactor = atten.rolloffFactor
            ),
            uiFrequency = uiFrequencyController.diagnosticsSnapshot(),
            graphicsDevice = com.nitrous.tessellate.telemetry.GraphicsDeviceSnapshot(
                rendererName = backend.rendererInfo,
                vendorName = backend.vendorInfo,
                glVersion = backend.apiVersion,
                maxTextureSize = 0
            ),
            watchdog = com.nitrous.tessellate.telemetry.WatchdogDiagnosticsSnapshot(
                status = startupStage.name,
                lastHeartbeatMs = SystemClock.elapsedRealtime(),
                stallWarnings = 0L
            ),
            fastBoot = com.nitrous.tessellate.telemetry.FastBootDiagnosticsSnapshot(
                enabled = fastBootPrefetcher.enabled,
                prefetchedClasses = fastBootPrefetcher.loadedCount,
                cacheHits = fastBootPrefetcher.skippedCount.toLong(),
                totalElapsedMs = 0L
            )
        )
    }

    fun updateAndPersistSettings(transform: (GameSettings) -> GameSettings): GameSettings {
        val updated = synchronized(settingsLock) {
            val candidate = settingsManager.sanitize(transform(currentSettings))
            if (candidate == currentSettings) {
                return currentSettings
            }
            applySettings(candidate)
            settingsManager.saveSettings(candidate)
            candidate
        }
        return updated
    }

    fun openAppFolder(): ReferenceActionResult {
        return SystemSettingsActions.openAppFolder(context, appFolderIntentLauncher)
    }

    fun openModsFolder(): ReferenceActionResult {
        return SystemSettingsActions.openModsFolder(context, modsFolderIntentLauncher)
    }

    fun shareLogs(): ReferenceActionResult {
        return SystemSettingsActions.shareLogs(
            context = context,
            logcatReader = logcatReader,
            customLauncher = shareLogsIntentLauncher,
            extraSectionProvider = { buildShareLogsTelemetrySection() }
        )
    }

    /**
     * Formats TDD-034a startup lifecycle timings, 3-way memory snapshot, and Refresh Chronos
     * state for inclusion in the existing Share Logs output (TDD-028C).
     */
    fun buildShareLogsTelemetrySection(): String {
        val mem = androidMemorySampler.snapshot()
        return buildString {
            append(startupLifecycleTracker.formatForLogs())
            append("=== Memory Telemetry (TDD-034a) ===\n")
            append("  - ").append(mem.formatSummaryLine()).append('\n')
            append(refreshChronos.formatForLogs())
        }
    }

    /**
     * Read-only snapshot hook for 034b benchmarks (TDD-034a). Contains no benchmark logic.
     */
    override fun captureBenchmarkSnapshot(): BenchmarkTelemetrySnapshot {
        val mem = androidMemorySampler.snapshot()
        val ui = refreshChronos.snapshot()
        val chunkCount = if (contentInitialized && !worldScene.world.isDestroyed) {
            worldScene.world.getAllChunks().size
        } else {
            null
        }
        val meshCount = worldScene.worldRenderer.loadedMeshCount
        val fpsValue = if (hasRenderedFirstFrame) uiRenderer.currentFps else null
        return BenchmarkTelemetrySnapshot(
            startupStages = startupLifecycleTracker.snapshotRecords(),
            cborCacheOutcome = startupLifecycleTracker.cborCacheOutcome,
            memory = mem,
            uiPresentation = ui,
            gameFps = fpsValue,
            drawCallCount = null,
            chunkCount = chunkCount,
            meshCount = meshCount
        )
    }

    /**
     * Builds the read-only snapshot rendered by the renderer-independent loading screen (TDD-034a).
     */
    fun buildLoadingScreenSnapshot(): LoadingScreenSnapshot {
        androidMemorySampler.sampleIfDue()
        val tracker = startupLifecycleTracker
        val activeStage = tracker.activeStage ?: tracker.failedStage
        val stageProgress = if (activeStage != null) {
            tracker.progressOf(activeStage)
        } else {
            tracker.overallProgress()
        }
        val overallProgress = tracker.overallProgress()
        val modEntries = modRegistry.mods.map { loaded ->
            val label = when (loaded.status) {
                com.nitrous.tessellate.modding.ModStatus.LOADED -> "Loaded"
                com.nitrous.tessellate.modding.ModStatus.DISABLED -> "Disabled"
                else -> "Failed"
            }
            LoadingModEntry(
                id = loaded.manifest.id,
                name = loaded.manifest.name.ifBlank { loaded.manifest.id },
                statusLabel = label
            )
        }
        val regStatus = StartupLoadingOverlayController.formatStageStatusLabel(
            tracker.statusOf(StartupLifecycleStage.REGISTRY_BOOTSTRAP)
        )
        val worldGenStatus = StartupLoadingOverlayController.formatStageStatusLabel(
            tracker.statusOf(StartupLifecycleStage.WORLD_CODE_INIT)
        )
        val atlasStatus = StartupLoadingOverlayController.formatStageStatusLabel(
            tracker.statusOf(StartupLifecycleStage.TEXTURE_ATLAS_BUILD)
        )
        val rendererStatus = StartupLoadingOverlayController.formatStageStatusLabel(
            tracker.statusOf(StartupLifecycleStage.RENDERER_INIT)
        )
        val luaKtStatus = StartupLoadingOverlayController.formatStageStatusLabel(
            tracker.statusOf(StartupLifecycleStage.LUAKT_RUNTIME_INIT)
        )
        val audioStatus = StartupLoadingOverlayController.formatStageStatusLabel(
            tracker.statusOf(StartupLifecycleStage.AUDIO_FRAMEWORK_INIT)
        )
        val failStage = tracker.failedStage
        val failureMsg = startupFailure?.let { it.message ?: it::class.java.simpleName }
            ?: failStage?.let { tracker.errorOf(it) }

        return LoadingScreenSnapshot(
            activeStageName = StartupLoadingOverlayController.stageTitle(activeStage),
            stageProgress = stageProgress,
            overallProgress = overallProgress,
            luaKtStatus = luaKtStatus,
            audioFrameworkStatus = audioStatus,
            mods = modEntries,
            blockRegistryStatus = regStatus,
            itemRegistryStatus = regStatus,
            entitySystemStatus = worldGenStatus,
            worldGeneratorStatus = worldGenStatus,
            textureAtlasStatus = atlasStatus,
            rendererStatus = rendererStatus,
            memory = androidMemorySampler.snapshot(),
            uiPresentation = refreshChronos.snapshot(),
            // Game FPS is explicitly N/A during loading (separate from Refresh Chronos)
            gameFps = if (hasRenderedFirstFrame) uiRenderer.currentFps else null,
            failureMessage = failureMsg
        )
    }

    fun shareMemoryProfile(): ReferenceActionResult {
        return SystemSettingsActions.shareMemoryProfile(context, memoryProfiler, shareMemoryProfileIntentLauncher)
    }

    fun openModExternalLink(url: String): ReferenceActionResult {
        return SystemSettingsActions.openExternalLink(context, url, modLinkLauncher)
    }

    fun clearCache(): CacheClearResult {
        return SystemSettingsActions.clearCache(context, worldScene.worldRenderer, texturePipeline)
    }

    fun resetAllSettingsToDefaults() {
        synchronized(settingsLock) {
            val defaults = GameSettings(
                modValues = currentSettings.modValues,
                modValueOwners = currentSettings.modValueOwners
            )
            applySettings(defaults)
            settingsManager.saveSettings(defaults)
        }
        uiRenderer.settingsScreen.rebuildLayout()
    }

    fun requestPanoramaCapture(
        resolution: Int = PanoramaCapture.RES_1080,
        autoShare: Boolean = true,
        onComplete: ((Result<PanoramaCaptureResult>) -> Unit)? = null
    ): ReferenceActionResult {
        if (resolution !in PanoramaCapture.SUPPORTED_RESOLUTIONS) {
            return ReferenceActionResult(false, "Unsupported panorama resolution $resolution. Use 1080 or 2048.")
        }
        val queued = panoramaCapture.requestCapture(
            resolution = resolution,
            camera = camera,
            rendererScene = {
                when (currentSceneMode) {
                    SceneMode.WORLD -> worldScene.renderScene(this, includeFirstPersonHand = false)
                    SceneMode.SHOWCASE -> showcaseScene.render(this)
                }
            },
            onProgress = { status ->
                onPanoramaStatusChanged?.invoke(status, false)
            },
            onComplete = { result ->
                result.onSuccess { capture ->
                    onPanoramaStatusChanged?.invoke("Panorama ZIP ready (${capture.zipFile.name})", false)
                    if (autoShare) {
                        val shareAction = {
                            val shareRes = SystemSettingsActions.sharePanoramaZip(
                                context = context,
                                zipFile = capture.zipFile,
                                customLauncher = panoramaShareIntentLauncher
                            )
                            onPanoramaStatusChanged?.invoke(shareRes.message, !shareRes.success)
                        }
                        if (Looper.myLooper() == Looper.getMainLooper()) {
                            shareAction()
                        } else {
                            Handler(Looper.getMainLooper()).post { shareAction() }
                        }
                    }
                }.onFailure { err ->
                    onPanoramaStatusChanged?.invoke("Panorama capture failed: ${err.message ?: "error"}", true)
                }
                onComplete?.invoke(result)
            }
        )
        return if (queued) {
            ReferenceActionResult(true, "Capturing ${resolution}x${resolution} 6-face panorama...")
        } else {
            ReferenceActionResult(false, "Unable to start panorama capture (already running or invalid).")
        }
    }

    /**
     * Parses and executes a slash command string against the active world scene.
     */
    fun executeCommand(rawInput: String): CommandResult {
        val res = CommandConsole.execute(
            rawInput = rawInput,
            worldScene = worldScene,
            camera = camera,
            onRequestPanorama = { resolution ->
                val actionRes = requestPanoramaCapture(resolution)
                CommandResult(actionRes.success, actionRes.message)
            }
        )
        settingsRegistry.notifyListeners()
        uiRenderer.settingsScreen.refreshDynamicState()
        return res
    }

    // Frame timing & FPS calculation
    private var lastFrameTimeNs: Long = 0
    private var frameCount: Int = 0
    private var fpsTimerNs: Long = 0

    @Volatile
    var currentFrameIndex: Long = 0L
        private set

    @Volatile
    var hasRenderedFirstFrame: Boolean = false
        private set

    @Volatile
    private var glSurfaceInitialized: Boolean = false

    @Volatile
    var startupFailure: Throwable? = null
        private set

    // Touch interaction state for showcase mode
    private var lastTouchX: Float = 0f
    private var lastTouchY: Float = 0f
    private var isDraggingCamera: Boolean = false

    private val scaleGestureDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (currentSceneMode == SceneMode.SHOWCASE) {
                val scaleFactor = detector.scaleFactor
                val deltaDistance = (1.0f - scaleFactor) * 6.0f
                camera.zoom(deltaDistance)
                return true
            }
            return false
        }
    })

    fun snapshotModeAndHotbarSlots(): Pair<SceneMode, List<android.graphics.RectF>> = synchronized(modeLock) {
        Pair(currentSceneMode, uiRenderer.getHotbarSlotRects())
    }

    fun setAppState(newState: AppState) {
        var pauseChanged = false
        var leftInventory = false
        var leftSettings = false
        synchronized(modeLock) {
            if (currentAppState == newState) return
            if (newState == AppState.DEBUG_OPTIONS && !currentSettings.showDebugTab) {
                return
            }
            if (currentAppState == AppState.INVENTORY && newState != AppState.INVENTORY) {
                leftInventory = true
            }
            val wasInSettings = currentAppState == AppState.SETTINGS || currentAppState == AppState.DEBUG_OPTIONS
            val goingToSettings = newState == AppState.SETTINGS || newState == AppState.DEBUG_OPTIONS
            if (wasInSettings && !goingToSettings) {
                leftSettings = true
            }
            currentAppState = newState
            if (newState != AppState.PLAYING &&
                newState != AppState.INVENTORY &&
                newState != AppState.SETTINGS &&
                newState != AppState.DEBUG_OPTIONS &&
                isPaused
            ) {
                isPaused = false
                pauseChanged = true
            }
            touchController.resetAllInputs()
            uiFrequencyController.markGuiTransition()
            uiRenderer.onAppStateChanged(newState)
            if (newState == AppState.PLAYING) {
                lastFrameTimeNs = 0L
            }
        }
        if (leftSettings) {
            // TDD-035.7b §3: Anisotropic level applies ONLY after leaving Settings.
            texturePipeline.commitDeferredAnisotropy()
        }
        if (leftInventory) {
            uiRenderer.inventoryScreen.returnAllItemsAndReset()
        }
        if (pauseChanged) {
            onPauseStateChanged?.invoke(false)
        }
        onAppStateChanged?.invoke(newState)
        Log.i(TAG, "Switched AppState to: $newState")
    }

    fun openInventory() {
        synchronized(modeLock) {
            if (currentAppState != AppState.PLAYING || isPaused || currentSceneMode != SceneMode.WORLD) {
                return
            }
            currentAppState = AppState.INVENTORY
            touchController.resetAllInputs()
            uiFrequencyController.markGuiTransition()
            uiRenderer.onAppStateChanged(AppState.INVENTORY)
        }
        onAppStateChanged?.invoke(AppState.INVENTORY)
        Log.i(TAG, "Opened Inventory -> AppState.INVENTORY")
    }

    fun closeInventory() {
        var closed = false
        synchronized(modeLock) {
            if (currentAppState != AppState.INVENTORY) return
            currentAppState = AppState.PLAYING
            lastFrameTimeNs = 0L
            touchController.resetAllInputs()
            uiFrequencyController.markGuiTransition()
            uiRenderer.onAppStateChanged(AppState.PLAYING)
            closed = true
        }
        if (closed) {
            uiRenderer.inventoryScreen.returnAllItemsAndReset()
            onAppStateChanged?.invoke(AppState.PLAYING)
            Log.i(TAG, "Closed Inventory -> AppState.PLAYING")
        }
    }

    fun setPaused(paused: Boolean) {
        var shouldSave = false
        synchronized(modeLock) {
            if (currentAppState != AppState.PLAYING || isPaused == paused) return
            isPaused = paused
            shouldSave = paused
            touchController.resetAllInputs()
            uiFrequencyController.markGuiTransition()
            uiRenderer.onPauseStateChanged(paused)
            if (!paused) {
                lastFrameTimeNs = 0L
            }
        }
        if (shouldSave) {
            worldScene.saveCurrentWorld(blocking = false)
        }
        onPauseStateChanged?.invoke(paused)
        Log.i(TAG, "Set paused state to: $paused")
    }

    fun openSettingsFrom(fromState: AppState) {
        synchronized(modeLock) {
            settingsReturnState = fromState
        }
        setAppState(AppState.SETTINGS)
    }

    fun navigateBackFromSettings() {
        val stateNow = synchronized(modeLock) { currentAppState }
        if (stateNow == AppState.DEBUG_OPTIONS) {
            setAppState(AppState.SETTINGS)
            return
        }
        val target = synchronized(modeLock) { settingsReturnState }
        setAppState(target)
    }

    fun openCreateWorldScreen() {
        uiRenderer.createWorldScreen.resetDefaults()
        setAppState(AppState.CREATE_WORLD)
    }

    fun openModsScreen() {
        uiRenderer.modsScreen.onOpened()
        setAppState(AppState.MODS)
    }

    fun openModConfigScreen(mod: LoadedMod) {
        uiRenderer.modConfigScreen.openForMod(mod)
        setAppState(AppState.MOD_CONFIG)
    }

    fun navigateBackFromModConfig() {
        uiRenderer.modsScreen.refreshMods()
        setAppState(AppState.MODS)
    }

    /**
     * Initializes a new [World] from [session], provisions its save folder in `files/saves/`,
     * starts chunk streaming, and transitions to [AppState.PLAYING].
     */
    fun startWorldSession(session: WorldSession) {
        val worldDir = WorldSaveManager.resolveNewWorldFolder(context, session.name)
        val saveManager = WorldSaveManager(worldDir)
        synchronized(modeLock) {
            isPaused = false
            currentSceneMode = SceneMode.WORLD
            worldScene.startSession(session, camera, texturePipeline, saveManager)
            touchController.resetAllInputs()
            uiRenderer.onSceneModeChanged(SceneMode.WORLD)
            currentAppState = AppState.PLAYING
            uiFrequencyController.markGuiTransition()
            uiRenderer.onAppStateChanged(AppState.PLAYING)
            lastFrameTimeNs = 0L
        }
        onPauseStateChanged?.invoke(false)
        onAppStateChanged?.invoke(AppState.PLAYING)
        Log.i(TAG, "Started world session: ${session.name} (dir=${worldDir.name}, mode=${session.gamemode}, type=${session.worldType}, seed=${session.seed})")
    }

    /**
     * Loads a persisted world from `files/saves/<folderName>/` and transitions to [AppState.PLAYING].
     */
    fun loadSavedWorld(saveData: WorldSaveData) {
        val worldDir = WorldSaveManager.resolveExistingWorldFolder(
            context = context,
            folderName = saveData.folderName.ifBlank { saveData.worldName }
        )
        val saveManager = WorldSaveManager(worldDir)
        try {
            saveManager.assertNotPreTrfSave()
        } catch (migration: TrfMigrationRequiredException) {
            val dialog = migration.dialogTitle to migration.dialogMessage
            lastTrfMigrationDialog = dialog
            onTrfMigrationRequired?.invoke(dialog.first, dialog.second)
            throw migration
        }
        synchronized(modeLock) {
            isPaused = false
            currentSceneMode = SceneMode.WORLD
            worldScene.loadSavedWorld(saveData, saveManager, camera, texturePipeline)
            touchController.resetAllInputs()
            uiRenderer.onSceneModeChanged(SceneMode.WORLD)
            currentAppState = AppState.PLAYING
            uiFrequencyController.markGuiTransition()
            uiRenderer.onAppStateChanged(AppState.PLAYING)
            lastFrameTimeNs = 0L
        }
        onPauseStateChanged?.invoke(false)
        onAppStateChanged?.invoke(AppState.PLAYING)
        Log.i(TAG, "Loaded saved world: ${saveData.worldName} (dir=${worldDir.name})")
    }

    /**
     * Saves the active [World] session synchronously, frees chunk/entity memory, and returns to [AppState.WORLD_SELECT].
     */
    fun saveAndQuitToWorldSelect() {
        synchronized(modeLock) {
            isPaused = false
            worldScene.saveCurrentWorld(blocking = true)
            worldScene.destroySession()
            touchController.resetAllInputs()
            currentAppState = AppState.WORLD_SELECT
            uiFrequencyController.markGuiTransition()
            uiRenderer.onAppStateChanged(AppState.WORLD_SELECT)
        }
        onPauseStateChanged?.invoke(false)
        onAppStateChanged?.invoke(AppState.WORLD_SELECT)
        Log.i(TAG, "Saved & quit world session -> WORLD_SELECT")
    }

    /**
     * Initiates asynchronous Save & Quit from the Pause overlay without blocking the main or GL thread.
     * Transitions immediately to [AppState.SAVING_WORLD], keeps [worldScene] intact until disk IO succeeds,
     * and exposes Retry / Return to World controls on failure.
     */
    fun requestSaveAndQuitAsync(): CompletableDeferred<Boolean> {
        val deferred: CompletableDeferred<Boolean>
        val seq: Long
        synchronized(saveQuitLock) {
            if (isEngineDestroyed) {
                return CompletableDeferred(false)
            }
            val existing = activeSaveQuitDeferred
            if (isSaveQuitInProgress && existing != null) {
                return existing
            }
            seq = activeSaveQuitSeq.incrementAndGet()
            deferred = CompletableDeferred()
            activeSaveQuitDeferred = deferred
            isSaveQuitInProgress = true
            pendingSaveQuitCompletion.set(null)
        }

        val worldName: String
        val saveDeferred: CompletableDeferred<Boolean>?
        synchronized(modeLock) {
            worldName = worldScene.currentSession?.name ?: "World"
            isPaused = false
            touchController.resetAllInputs()
            uiRenderer.saveQuitScreen.beginSaving(worldName)
            currentAppState = AppState.SAVING_WORLD
            uiRenderer.onAppStateChanged(AppState.SAVING_WORLD)
            saveDeferred = worldScene.saveCurrentWorldAsync()
        }
        onPauseStateChanged?.invoke(false)
        onAppStateChanged?.invoke(AppState.SAVING_WORLD)

        if (saveDeferred == null) {
            val outcome = if (worldScene.currentSession == null) {
                Result.success(true)
            } else {
                Result.failure(IllegalStateException("Save storage is unavailable."))
            }
            pendingSaveQuitCompletion.set(seq to outcome)
            Handler(Looper.getMainLooper()).post { processPendingSaveQuitCompletion() }
            if (!rendererInitialized) {
                processPendingSaveQuitCompletion()
            }
            return deferred
        }

        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        saveDeferred.invokeOnCompletion { throwable ->
            val ok = if (throwable != null || saveDeferred.isCancelled) {
                false
            } else {
                try {
                    saveDeferred.getCompleted()
                } catch (_: Throwable) {
                    false
                }
            }
            val result = if (ok) {
                Result.success(true)
            } else {
                val rawErr = throwable?.message ?: worldScene.saveManager?.saveOperationStatus?.errorMessage
                Result.failure(RuntimeException(sanitizeConciseError(rawErr, "Unable to write world save to storage.")))
            }
            pendingSaveQuitCompletion.set(seq to result)
            Handler(Looper.getMainLooper()).post { processPendingSaveQuitCompletion() }
        }
        return deferred
    }

    private fun processPendingSaveQuitCompletion() {
        val pending = pendingSaveQuitCompletion.getAndSet(null) ?: return
        val seq = pending.first
        val result = pending.second
        val deferredToComplete: CompletableDeferred<Boolean>?
        synchronized(saveQuitLock) {
            if (seq != activeSaveQuitSeq.get()) {
                return
            }
            isSaveQuitInProgress = false
            deferredToComplete = activeSaveQuitDeferred
        }

        if (result.isSuccess) {
            synchronized(modeLock) {
                if (!isEngineDestroyed) {
                    worldScene.destroySession()
                    touchController.resetAllInputs()
                    currentAppState = AppState.WORLD_SELECT
                    uiRenderer.onAppStateChanged(AppState.WORLD_SELECT)
                }
            }
            if (!isEngineDestroyed) {
                onPauseStateChanged?.invoke(false)
                onAppStateChanged?.invoke(AppState.WORLD_SELECT)
            }
            deferredToComplete?.complete(true)
            Log.i(TAG, "Async Save & Quit completed -> WORLD_SELECT")
        } else {
            val errMsg = sanitizeConciseError(
                result.exceptionOrNull()?.message,
                "Unable to write world save to storage."
            )
            synchronized(modeLock) {
                if (!isEngineDestroyed) {
                    touchController.resetAllInputs()
                    uiRenderer.saveQuitScreen.showFailure(errMsg)
                }
            }
            deferredToComplete?.complete(false)
            Log.w(TAG, "Async Save & Quit failed cleanly without losing session: $errMsg")
        }
    }

    fun returnToWorldFromFailedSaveQuit() {
        if (isSaveQuitInProgress || isEngineDestroyed) return
        var restored = false
        synchronized(modeLock) {
            if (currentAppState != AppState.SAVING_WORLD || worldScene.currentSession == null) {
                return
            }
            isPaused = true
            touchController.resetAllInputs()
            currentAppState = AppState.PLAYING
            uiRenderer.onAppStateChanged(AppState.PLAYING)
            uiRenderer.onPauseStateChanged(true)
            restored = true
        }
        if (restored) {
            onAppStateChanged?.invoke(AppState.PLAYING)
            onPauseStateChanged?.invoke(true)
        }
    }

    /**
     * Starts staged off-thread creation of a new [WorldSession] from UI actions.
     */
    fun requestCreateWorldAsync(session: WorldSession): Long {
        return requestLoadTargetAsync(WorldLoadTarget.NewWorld(session))
    }

    /**
     * Starts staged off-thread validation, chunk reading, and CPU preparation for [saveData] from UI actions.
     */
    fun requestLoadSavedWorldAsync(saveData: WorldSaveData): Long {
        return requestLoadTargetAsync(WorldLoadTarget.ExistingWorld(saveData))
    }

    private fun requestLoadTargetAsync(target: WorldLoadTarget): Long {
        val gen: Long
        synchronized(worldLoadLock) {
            if (isEngineDestroyed) return -1L
            activeWorldLoadJob?.cancel()
            activeWorldLoadJob = null
            pendingPreparedWorldLoad.getAndSet(null)?.world?.destroy()
            pendingWorldLoadError.set(null)
            gen = worldLoadGen.incrementAndGet()
            uiRenderer.worldLoadingScreen.beginLoading(target.displayName)
        }

        val stateChanged: Boolean
        synchronized(modeLock) {
            isPaused = false
            touchController.resetAllInputs()
            stateChanged = (currentAppState != AppState.LOADING_WORLD)
            currentAppState = AppState.LOADING_WORLD
            uiRenderer.onAppStateChanged(AppState.LOADING_WORLD)
        }
        if (stateChanged) {
            onAppStateChanged?.invoke(AppState.LOADING_WORLD)
        }

        val loader = AsyncWorldLoader(
            context = context,
            graphicsBackend = backend,
            texturePipeline = texturePipeline,
            ioDispatcher = worldLoadIoDispatcher,
            cpuDispatcher = worldLoadCpuDispatcher
        ).apply {
            testWorkerBoundaryHook = testWorldLoadWorkerHook
        }

        val job = asyncTransitionScope.launch {
            try {
                val prepared = loader.prepareWorldLoad(
                    generationId = gen,
                    target = target,
                    renderDistance = currentSettings.renderDistance.coerceIn(1, 16),
                    onStageProgress = { stage, completed, total ->
                        if (worldLoadGen.get() == gen && !isEngineDestroyed) {
                            uiRenderer.worldLoadingScreen.updateProgress(stage, completed, total)
                        }
                    }
                )
                if (worldLoadGen.get() != gen || isEngineDestroyed) {
                    prepared.world.destroy()
                    return@launch
                }
                val displaced = pendingPreparedWorldLoad.getAndSet(prepared)
                displaced?.world?.destroy()

                if (!rendererInitialized) {
                    Handler(Looper.getMainLooper()).post {
                        if (!rendererInitialized) {
                            stepPendingAsyncTransitions(isGlThread = false)
                        }
                    }
                }
            } catch (_: CancellationException) {
                // Cancelled cleanly by user or superseded by a newer world selection
            } catch (migration: TrfMigrationRequiredException) {
                if (worldLoadGen.get() == gen && !isEngineDestroyed) {
                    val dialog = migration.dialogTitle to migration.dialogMessage
                    lastTrfMigrationDialog = dialog
                    pendingTrfMigrationDialog.set(dialog)
                    Handler(Looper.getMainLooper()).post {
                        processPendingTrfMigrationDialog()
                    }
                }
            } catch (t: Throwable) {
                if (worldLoadGen.get() == gen && !isEngineDestroyed) {
                    val msg = sanitizeConciseError(t.message, "Unable to load world.")
                    pendingWorldLoadError.set(gen to msg)
                    Handler(Looper.getMainLooper()).post {
                        processPendingWorldLoadFailure()
                    }
                }
            }
        }

        synchronized(worldLoadLock) {
            if (worldLoadGen.get() == gen && !isEngineDestroyed) {
                activeWorldLoadJob = job
            } else {
                job.cancel()
            }
        }
        return gen
    }

    fun cancelWorldLoading() {
        synchronized(worldLoadLock) {
            worldLoadGen.incrementAndGet()
            activeWorldLoadJob?.cancel()
            activeWorldLoadJob = null
            pendingPreparedWorldLoad.getAndSet(null)?.world?.destroy()
            pendingWorldLoadError.set(null)
        }
        if (!isEngineDestroyed) {
            setAppState(AppState.WORLD_SELECT)
        }
    }

    fun dismissFailedWorldLoad() {
        synchronized(worldLoadLock) {
            worldLoadGen.incrementAndGet()
            pendingPreparedWorldLoad.getAndSet(null)?.world?.destroy()
            pendingWorldLoadError.set(null)
        }
        if (!isEngineDestroyed) {
            setAppState(AppState.WORLD_SELECT)
        }
    }

    private fun processPendingTrfMigrationDialog() {
        val pending = pendingTrfMigrationDialog.getAndSet(null) ?: return
        if (isEngineDestroyed) return
        setAppState(AppState.WORLD_SELECT)
        onTrfMigrationRequired?.invoke(pending.first, pending.second)
    }

    private fun processPendingWorldLoadFailure() {
        val pending = pendingWorldLoadError.getAndSet(null) ?: return
        if (pending.first != worldLoadGen.get() || isEngineDestroyed) return
        uiRenderer.worldLoadingScreen.showFailure(pending.second)
    }

    internal fun stepPendingAsyncTransitions(isGlThread: Boolean) {
        processPendingSaveQuitCompletion()
        processPendingTrfMigrationDialog()
        processPendingWorldLoadFailure()

        val prepared = pendingPreparedWorldLoad.getAndSet(null) ?: return
        if (prepared.generationId != worldLoadGen.get() || isEngineDestroyed) {
            prepared.world.destroy()
            return
        }

        val uploadedMeshes = ArrayList<ChunkMesh>(prepared.preparedMeshes.size)
        try {
            if (isGlThread) {
                uiRenderer.worldLoadingScreen.updateProgress(
                    WorldLoadStage.UPLOADING_BUFFERS,
                    0,
                    prepared.preparedMeshes.size
                )
                for ((idx, item) in prepared.preparedMeshes.withIndex()) {
                    if (prepared.generationId != worldLoadGen.get() || isEngineDestroyed) {
                        throw CancellationException("World load cancelled before GL upload completed")
                    }
                    testGlUploadHook?.invoke(idx)
                    item.mesh.uploadCpuMeshToGpu(
                        bufferPool = worldScene.worldRenderer.nativeBufferPool,
                        currentFrameIndex = currentFrameIndex
                    )
                    uploadedMeshes.add(item.mesh)
                    uiRenderer.worldLoadingScreen.updateProgress(
                        WorldLoadStage.UPLOADING_BUFFERS,
                        idx + 1,
                        prepared.preparedMeshes.size
                    )
                }
                if (prepared.generationId != worldLoadGen.get() || isEngineDestroyed) {
                    throw CancellationException("World load cancelled before commit")
                }
            }

            synchronized(modeLock) {
                if (prepared.generationId != worldLoadGen.get() || isEngineDestroyed) {
                    throw CancellationException("World load cancelled during commit")
                }
                isPaused = false
                currentSceneMode = SceneMode.WORLD
                worldScene.attachPreparedWorld(prepared, camera, texturePipeline)
                touchController.resetAllInputs()
                uiRenderer.onSceneModeChanged(SceneMode.WORLD)
                currentAppState = AppState.PLAYING
                uiRenderer.onAppStateChanged(AppState.PLAYING)
                lastFrameTimeNs = 0L
            }
            onPauseStateChanged?.invoke(false)
            onAppStateChanged?.invoke(AppState.PLAYING)
            Log.i(TAG, "Staged world load committed -> PLAYING (${prepared.session.name})")
        } catch (_: CancellationException) {
            for (mesh in uploadedMeshes) {
                mesh.release()
            }
            prepared.world.destroy()
        } catch (t: Throwable) {
            for (mesh in uploadedMeshes) {
                mesh.release()
            }
            prepared.world.destroy()
            if (prepared.generationId == worldLoadGen.get() && !isEngineDestroyed) {
                val msg = sanitizeConciseError(t.message, "Failed uploading world buffers.")
                uiRenderer.worldLoadingScreen.showFailure(msg)
            }
            Log.e(TAG, "Stage 4 GL upload failed cleanly; rolled back staged load", t)
        }
    }

    private fun sanitizeConciseError(raw: String?, fallback: String): String {
        val line = raw?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        if (line.isBlank()) return fallback
        return if (line.length > 96) line.take(93) + "..." else line
    }

    fun handleMenuButtonAction(buttonId: MenuButtonId) {
        when (buttonId) {
            MenuButtonId.SINGLEPLAYER -> setAppState(AppState.WORLD_SELECT)
            MenuButtonId.MULTIPLAYER -> Unit // Disabled: intentionally does nothing
            MenuButtonId.SETTINGS -> openSettingsFrom(AppState.MENU)
            MenuButtonId.QUIT -> quitHandler.invoke()
            MenuButtonId.SETTINGS_FOV_MINUS,
            MenuButtonId.SETTINGS_FOV_PLUS,
            MenuButtonId.SETTINGS_BACK -> uiRenderer.settingsScreen.handleButtonClick(buttonId)
            MenuButtonId.SETTINGS_DYNAMIC -> Unit
            MenuButtonId.WORLD_SELECT_ENTRY_0,
            MenuButtonId.WORLD_SELECT_ENTRY_1,
            MenuButtonId.WORLD_SELECT_ENTRY_2,
            MenuButtonId.WORLD_SELECT_ENTRY_3,
            MenuButtonId.WORLD_SELECT_ENTRY_4,
            MenuButtonId.WORLD_SELECT_PLAY,
            MenuButtonId.WORLD_SELECT_CREATE_NEW,
            MenuButtonId.WORLD_SELECT_DELETE,
            MenuButtonId.WORLD_SELECT_BACK -> uiRenderer.worldSelectScreen.handleButtonClick(buttonId)
            MenuButtonId.CREATE_WORLD_GAMEMODE,
            MenuButtonId.CREATE_WORLD_TYPE,
            MenuButtonId.CREATE_WORLD_CREATE,
            MenuButtonId.CREATE_WORLD_CANCEL -> uiRenderer.createWorldScreen.handleButtonClick(buttonId)
            MenuButtonId.LOADING_CANCEL,
            MenuButtonId.LOADING_BACK -> uiRenderer.worldLoadingScreen.handleButtonClick(buttonId)
            MenuButtonId.PAUSE_RESUME,
            MenuButtonId.PAUSE_SETTINGS,
            MenuButtonId.PAUSE_SAVE_AND_QUIT -> uiRenderer.pauseScreen.handleButtonClick(buttonId)
            MenuButtonId.SAVE_QUIT_RETRY,
            MenuButtonId.SAVE_QUIT_RETURN_TO_WORLD -> uiRenderer.saveQuitScreen.handleButtonClick(buttonId)
            MenuButtonId.MODS -> openModsScreen()
            MenuButtonId.MODS_BACK,
            MenuButtonId.MODS_OPEN_FOLDER,
            MenuButtonId.MODS_SHARE_LOGS -> uiRenderer.modsScreen.handleButtonClick(buttonId)
            MenuButtonId.MODS_DYNAMIC -> Unit
            MenuButtonId.MOD_CONFIG_BACK,
            MenuButtonId.MOD_CONFIG_SAVE -> uiRenderer.modConfigScreen.handleButtonClick(buttonId)
            MenuButtonId.MOD_CONFIG_DYNAMIC -> Unit
        }
    }

    fun switchSceneMode(newMode: SceneMode) {
        synchronized(modeLock) {
            uiRenderer.onSceneModeChanged(newMode)
            when (newMode) {
                SceneMode.WORLD -> {
                    val p = worldScene.player
                    camera.setFirstPersonView(p.posX, p.eyeY, p.posZ, p.pitch, p.yaw)
                }
                SceneMode.SHOWCASE -> {
                    camera.minDistance = 1.2f
                    camera.maxDistance = 25f
                    camera.setTarget(0.0, 0.0, 0.0, dist = 4.2f, p = 28f, y = 45f)
                }
            }
            currentSceneMode = newMode
            touchController.resetAllInputs()
        }
        Log.i(TAG, "Switched Scene Mode to: $newMode")
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        Log.i(TAG, "onSurfaceCreated: Initializing Tessellate Graphics Runtime")
        if (isEngineDestroyed) return
        hasGlSurfaceCreationBeenAttempted = true
        if (!isStartupInitialized) {
            if (autoInitialize) {
                val res = initializeStartup(activeSafeModeConfig)
                if (res.isFailure) {
                    val err = res.exceptionOrNull()!!
                    onStartupFailure?.invoke(err)
                    return
                }
            } else {
                Log.w(TAG, "onSurfaceCreated skipped: deferred startup has not succeeded yet")
                return
            }
        }
        var glLifecycleStage = StartupLifecycleStage.RENDERER_INIT
        try {
            updateStartupStage(StartupStage.RENDERER_INITIALIZING)
            startupLifecycleTracker.beginStage(StartupLifecycleStage.RENDERER_INIT)
            testRendererInitHook?.invoke()
            val isContextRecreation = glSurfaceInitialized
            glSurfaceInitialized = true
            if (isContextRecreation) {
                Log.i(TAG, "onSurfaceCreated: Context recreation detected; invalidating stale GL handles")
                texturePipeline.invalidateGlResources()
                worldScene.invalidateGlResources()
                showcaseScene.invalidateGlResources()
                uiRenderer.invalidateGlResources()
            }
            backend.initialize()
            val isRobolectric = android.os.Build.FINGERPRINT?.equals("robolectric", ignoreCase = true) == true
            if (gl != null && !isRobolectric && !backend.isGles31OrHigher) {
                val detected = "Detected: ${backend.apiVersion} (${backend.rendererInfo})"
                Log.e(TAG, "Unsupported OpenGL ES version (< 3.1): $detected")
                startupLifecycleTracker.endStage(StartupLifecycleStage.RENDERER_INIT, StageStatus.FAILED, error = detected)
                notifyUnsupportedGles(detected)
                return
            }

            // Initialize texture pipeline on the active GL thread (atlas built once below after asset load)
            texturePipeline.initGl(buildAtlasNow = false)

            // Load prototype/controller textures and build static texture atlas (countable!)
            glLifecycleStage = StartupLifecycleStage.TEXTURE_ATLAS_BUILD
            val totalTextures = TextureConstants.ALL_ASSET_IDS.size
            startupLifecycleTracker.beginStage(StartupLifecycleStage.TEXTURE_ATLAS_BUILD, totalWorkUnits = totalTextures)
            for ((idx, id) in TextureConstants.ALL_ASSET_IDS.withIndex()) {
                val path = TextureConstants.getAssetPath(id)
                val success = texturePipeline.loadTexture(id, path)
                if (!success) {
                    Log.w(TAG, "Failed initial load for asset: $path")
                }
                startupLifecycleTracker.updateStageProgress(
                    StartupLifecycleStage.TEXTURE_ATLAS_BUILD,
                    idx + 1,
                    totalTextures
                )
            }

            // Build 64x64 texture atlas for world chunk single-draw-call rendering
            texturePipeline.buildAtlas()
            startupLifecycleTracker.endStage(StartupLifecycleStage.TEXTURE_ATLAS_BUILD, StageStatus.OK)

            glLifecycleStage = StartupLifecycleStage.RENDERER_INIT
            // Load bundled 512x512 cloud forecast map (1 texel = 16x16 world blocks) before GL upload
            CloudForecastAssetLoader.loadInto(
                context.assets,
                worldScene.worldRenderer.cloudSystem.cloudMap
            )

            // Initialize World Scene with Player controller
            startupLifecycleTracker.recordProgress(StartupLifecycleStage.RENDERER_INIT)
            startupLifecycleTracker.markBackgroundWorkActive(true)
            try {
                worldScene.init(this)
            } finally {
                startupLifecycleTracker.markBackgroundWorkActive(false)
            }

            // Initialize Preserved Diagnostic Showcase Scene
            startupLifecycleTracker.recordProgress(StartupLifecycleStage.RENDERER_INIT)
            showcaseScene.init(this)

            // Initialize 2D UI & HUD buffers & shaders on the active GL thread
            startupLifecycleTracker.recordProgress(StartupLifecycleStage.RENDERER_INIT)
            uiRenderer.initGl()

            // Default to First-Person World Mode
            switchSceneMode(SceneMode.WORLD)

            // Reset timer
            lastFrameTimeNs = SystemClock.elapsedRealtimeNanos()
            fpsTimerNs = lastFrameTimeNs
            frameCount = 0
            rendererInitialized = true
            startupLifecycleTracker.endStage(StartupLifecycleStage.RENDERER_INIT, StageStatus.OK)
        } catch (t: Throwable) {
            startupLifecycleTracker.failStage(glLifecycleStage, t)
            if (glLifecycleStage != StartupLifecycleStage.RENDERER_INIT &&
                startupLifecycleTracker.statusOf(StartupLifecycleStage.RENDERER_INIT) == StageStatus.RUNNING
            ) {
                startupLifecycleTracker.failStage(StartupLifecycleStage.RENDERER_INIT, t)
            }
            cleanupPartialInitialization(
                failedStage = StartupStage.RENDERER_INITIALIZING,
                category = StartupFailureCategory.GL_RENDERER_INIT,
                error = t
            )
            Log.e(TAG, "Startup initialization failed on GL thread", t)
            val failureListener = onStartupFailure
            if (failureListener != null) {
                failureListener.invoke(t)
            } else {
                Log.e(TAG, "No onStartupFailure listener attached; suppressing GL-thread crash", t)
            }
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        Log.i(TAG, "onSurfaceChanged: ${width}x${height} (Landscape)")
        backend.setViewport(0, 0, width, height)

        val aspect = if (height > 0) width.toFloat() / height.toFloat() else 16f / 9f
        camera.updateProjection(aspect)
        touchController.onSurfaceChanged(width, height)
        uiRenderer.onSurfaceChanged(width, height)
        onSurfaceLayoutChanged?.invoke(width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (isEngineDestroyed) return
        if (isStartupInitialized && !rendererInitialized && startupFailure == null && hasGlSurfaceCreationBeenAttempted) {
            onSurfaceCreated(gl, null)
        }
        if (unsupportedGlesDetected || !isStartupInitialized || !rendererInitialized || startupFailure != null) {
            return
        }
        val frameStartNs = SystemClock.elapsedRealtimeNanos()
        val currentNs = frameStartNs
        if (lastFrameTimeNs == 0L) lastFrameTimeNs = currentNs
        val deltaSec = ((currentNs - lastFrameTimeNs) / 1_000_000_000.0).toFloat().coerceIn(0.001f, 0.05f)
        lastFrameTimeNs = currentNs
        if (uiFrequencyController.enabled) {
            uiFrequencyController.advanceUiClock(deltaSec * 1000.0)
        }

        // FPS Calculation (kept strictly separate from Refresh Chronos presentation intervals)
        frameCount++
        if (currentNs - fpsTimerNs >= 1_000_000_000L) {
            uiRenderer.currentFps = frameCount
            uiRenderer.currentFrameTimeMs = 1000f / frameCount.coerceAtLeast(1)
            refreshChronos.gameFps = frameCount
            frameCount = 0
            fpsTimerNs = currentNs
        }
        memoryProfiler.sampleIfDue()
        androidMemorySampler.sampleIfDue()

        val hadFirstFrame = hasRenderedFirstFrame
        try {
            stepPendingAsyncTransitions(isGlThread = true)
            synchronized(modeLock) {
                val activeFrameIndex = ++currentFrameIndex
                worldScene.renderFrameIndex = activeFrameIndex
                worldScene.worldRenderer.nativeBufferPool.floodGcTick(activeFrameIndex)

                // Flush any UI-thread texture filter mode toggles or deferred GPU cleanup requests safely on the GL thread
                texturePipeline.applyPendingFilterMode()
                if (gl != null) {
                    worldScene.worldRenderer.processPendingGpuFlushIfSafe(texturePipeline, isGlThread = true)
                }
                if (panoramaCapture.isCaptureInProgress) {
                    panoramaCapture.stepGlCapture(camera)
                }

                val frameAppState = currentAppState
                val frameMode = currentSceneMode
                val framePaused = isPaused

                when {
                    frameAppState == AppState.INVENTORY -> {
                        // Pause 3D world physics/ticking while rendering the frozen 3D world behind the inventory overlay
                        backend.clear(0.45f, 0.65f, 1.0f, 1.0f)
                        when (frameMode) {
                            SceneMode.WORLD -> worldScene.render(this)
                            SceneMode.SHOWCASE -> showcaseScene.render(this)
                        }
                        uiRenderer.renderUi(this, frameMode, AppState.INVENTORY, isPaused = false)
                    }
                    frameAppState != AppState.PLAYING -> {
                        // Pause 3D world physics/ticking and render 2D UI over a solid background color
                        backend.clear(0.09f, 0.11f, 0.14f, 1.0f)
                        uiRenderer.renderUi(this, frameMode, frameAppState, isPaused = false)
                    }
                    else -> {
                        // Clear framebuffer to sky blue before rendering 3D world geometry
                        backend.clear(0.45f, 0.65f, 1.0f, 1.0f)

                        // Update and Render Active 3D Scene (pause updates when Pause Menu is open)
                        when (frameMode) {
                            SceneMode.WORLD -> {
                                if (!framePaused) {
                                    worldScene.updatePlayer(deltaSec, touchController, camera)
                                    worldScene.update(deltaSec)
                                }
                                audioManager.updateListenerTransform(
                                    position = com.nitrous.tessellate.math.Vec3(camera.eyeX, camera.eyeY, camera.eyeZ),
                                    forward = com.nitrous.tessellate.math.Vec3(
                                        camera.forwardX.toDouble(),
                                        camera.forwardY.toDouble(),
                                        camera.forwardZ.toDouble()
                                    )
                                )
                                worldScene.render(this)
                            }
                            SceneMode.SHOWCASE -> {
                                if (!framePaused) {
                                    showcaseScene.update(deltaSec)
                                }
                                showcaseScene.render(this)
                            }
                        }

                        // Render In-Game Textured UI, Multitouch D-Pad, and HUD (or Pause Menu overlay)
                        uiRenderer.renderUi(this, frameMode, frameAppState, isPaused = framePaused)
                    }
                }
            }
            if (!hadFirstFrame) {
                hasRenderedFirstFrame = true
                startupLifecycleTracker.beginStage(StartupLifecycleStage.FIRST_FRAME_PRESENTED, detail = "main-menu frame")
                startupLifecycleTracker.endStage(StartupLifecycleStage.FIRST_FRAME_PRESENTED, StageStatus.OK, detail = "main-menu frame")
                startupLifecycleTracker.beginStage(StartupLifecycleStage.READY)
                startupLifecycleTracker.endStage(StartupLifecycleStage.READY, StageStatus.OK)
                updateStartupStage(StartupStage.FIRST_FRAME_PRODUCED)
                updateStartupStage(StartupStage.READY)
                onFirstFrameRendered?.invoke()
            }
            applyFrameRateCap(gl, frameStartNs)
        } catch (t: Throwable) {
            if (!hadFirstFrame) {
                cleanupPartialInitialization(
                    failedStage = StartupStage.FIRST_FRAME_PRODUCED,
                    category = StartupFailureCategory.GL_RENDERER_INIT,
                    error = t
                )
                Log.e(TAG, "First frame render failed on GL thread", t)
                val failureListener = onStartupFailure
                if (failureListener != null) {
                    failureListener.invoke(t)
                    return
                }
            } else {
                Log.e(TAG, "Post-first-frame GL error caught; skipping frame to avoid crash", t)
            }
        }
    }

    private fun applyFrameRateCap(gl: GL10?, frameStartNs: Long) {
        if (gl == null) return
        val maxFps = currentSettings.maxFps
        if (maxFps <= 0) return
        val targetFrameNs = 1_000_000_000L / maxFps
        val elapsedNs = SystemClock.elapsedRealtimeNanos() - frameStartNs
        val remainingMs = (targetFrameNs - elapsedNs) / 1_000_000L
        if (remainingMs in 1L..50L) {
            try {
                Thread.sleep(remainingMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun onTouchEvent(event: MotionEvent): Boolean {
        val (state, paused, menuButtons) = synchronized(modeLock) {
            val s = currentAppState
            val p = isPaused
            val btns = if (s != AppState.PLAYING || p) uiRenderer.getActiveMenuButtons(s, p) else emptyList()
            Triple(s, p, btns)
        }

        if (state == AppState.INVENTORY) {
            return uiRenderer.onInventoryTouchEvent(event)
        }
        if (state == AppState.SETTINGS || state == AppState.DEBUG_OPTIONS) {
            return uiRenderer.settingsScreen.handleTouchEvent(event)
        }

        // Route menu screens & pause overlay directly through TouchInputController
        if (state != AppState.PLAYING || paused) {
            return touchController.handleTouchEvent(
                event = event,
                player = worldScene.player,
                isWorldMode = false,
                worldScene = null,
                appState = state,
                menuButtons = menuButtons,
                onButtonClick = { buttonId -> handleMenuButtonAction(buttonId) },
                onMenuSliderTouch = { x, y, action ->
                    if (state == AppState.MOD_CONFIG) {
                        uiRenderer.handleModConfigSliderTouch(x, y, action)
                    } else {
                        uiRenderer.handleSettingsSliderTouch(x, y, action)
                    }
                },
                isPausedOverlay = paused,
                onUiButtonClick = { button ->
                    when (state) {
                        AppState.MODS -> uiRenderer.modsScreen.handleButtonClick(button)
                        AppState.MOD_CONFIG -> uiRenderer.modConfigScreen.handleButtonClick(button)
                        else -> uiRenderer.settingsScreen.handleButtonClick(button)
                    }
                }
            )
        }

        // In Showcase mode: pinch zoom and orbit dragging
        if (currentSceneMode == SceneMode.SHOWCASE) {
            scaleGestureDetector.onTouchEvent(event)
            if (scaleGestureDetector.isInProgress) {
                isDraggingCamera = false
                return true
            }

            if (uiRenderer.onTouchEvent(event, this)) {
                isDraggingCamera = false
                return true
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchX = event.x
                    lastTouchY = event.y
                    isDraggingCamera = true
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isDraggingCamera && event.pointerCount == 1) {
                        val dx = event.x - lastTouchX
                        val dy = event.y - lastTouchY
                        lastTouchX = event.x
                        lastTouchY = event.y

                        camera.orbit(-dy * 0.35f, dx * 0.35f)
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDraggingCamera = false
                }
            }
            return false
        }

        // In World mode: First-Person Multitouch Player Controls & HUD
        // 1. Check HUD buttons and hotbars
        if (uiRenderer.onTouchEvent(event, this)) {
            return true
        }

        // 2. Multitouch D-pad movement, direct camera look, and touchscreen mining/placement
        return touchController.handleTouchEvent(
            event = event,
            player = worldScene.player,
            isWorldMode = true,
            worldScene = worldScene,
            appState = AppState.PLAYING
        )
    }

    override fun onSurfaceCreated() {
        onSurfaceCreated(null, null)
    }

    override fun onSurfaceChanged(width: Int, height: Int) {
        onSurfaceChanged(null, width, height)
    }

    override fun onDrawFrame() {
        onDrawFrame(null)
    }

    fun requestLifecycleSave(reason: LifecycleSaveReason): Job? {
        if (isEngineDestroyed || worldScene.currentSession == null) return null
        if (isSaveQuitInProgress) {
            return activeSaveQuitDeferred
        }
        return synchronized(lifecycleSaveLock) {
            when (reason) {
                LifecycleSaveReason.PAUSE_CHECKPOINT -> {
                    if (checkpointSavedSinceLastActivity) return@synchronized lastLifecycleSaveJob
                    checkpointSavedSinceLastActivity = true
                }
                LifecycleSaveReason.SHUTDOWN_FINAL -> {
                    if (checkpointSavedSinceLastActivity || shutdownSaveDispatched) {
                        return@synchronized lastLifecycleSaveJob
                    }
                    shutdownSaveDispatched = true
                }
                LifecycleSaveReason.USER_PAUSE_OVERLAY,
                LifecycleSaveReason.AUTOSAVE -> Unit
            }
            val job = worldScene.saveCurrentWorld(blocking = false)
            if (job != null) {
                lifecycleSaveDispatchCount++
                lastLifecycleSaveJob = job
            }
            job
        }
    }

    fun requestGracefulQuit() {
        Log.i(TAG, "TessellateEngine: requestGracefulQuit")
        onPause()
        luaModRuntimeOrNull()?.saveAllScratchpads()
        quitHandler.invoke()
    }

    override fun onPause() {
        Log.i(TAG, "TessellateEngine: onPause")
        synchronized(modeLock) {
            touchController.resetAllInputs()
            if (currentAppState == AppState.PLAYING || currentAppState == AppState.INVENTORY) {
                requestLifecycleSave(LifecycleSaveReason.PAUSE_CHECKPOINT)
            }
        }
    }

    override fun onResume() {
        Log.i(TAG, "TessellateEngine: onResume")
        touchController.resetAllInputs()
        synchronized(lifecycleSaveLock) {
            checkpointSavedSinceLastActivity = false
        }
    }

    /**
     * Called by [MainActivity.onDestroy] on the main thread.
     * Must NEVER perform blocking disk IO on the Android main thread or duplicate a pause checkpoint.
     * In-flight writes remain owned by [WorldSaveManager]'s coroutine scope.
     */
    fun onActivityDestroy() {
        Log.i(TAG, "TessellateEngine: onActivityDestroy (non-blocking lifecycle handoff)")
        synchronized(modeLock) {
            touchController.resetAllInputs()
            if (currentAppState == AppState.INVENTORY) {
                uiRenderer.inventoryScreen.returnAllItemsAndReset()
            }
            if (worldScene.currentSession != null) {
                requestLifecycleSave(LifecycleSaveReason.SHUTDOWN_FINAL)
            } else {
                luaModRuntimeOrNull()?.saveAllScratchpads()
            }
        }
    }

    /**
     * Releases all non-GL engine resources immediately on Activity destroy so background threads,
     * pools, and listeners cannot leak even if GLThread exits while paused without draining queueEvent.
     */
    fun releaseNonGlResourcesOnShutdown() {
        synchronized(worldLoadLock) {
            worldLoadGen.incrementAndGet()
            activeWorldLoadJob?.cancel()
            activeWorldLoadJob = null
            pendingPreparedWorldLoad.getAndSet(null)?.world?.destroy()
            pendingWorldLoadError.set(null)
        }
        asyncTransitionScope.cancel()
        synchronized(modeLock) {
            if (nonGlResourcesReleased) return
            nonGlResourcesReleased = true
            touchController.resetAllInputs()
            if (currentAppState == AppState.INVENTORY) {
                uiRenderer.inventoryScreen.returnAllItemsAndReset()
            }
            if (worldScene.currentSession != null) {
                // Single lifecycle owner: non-blocking final save only if pause/activity-destroy didn't already dispatch one
                requestLifecycleSave(LifecycleSaveReason.SHUTDOWN_FINAL)
            } else {
                luaModRuntimeOrNull()?.saveAllScratchpads()
            }
            isEngineDestroyed = true
            isStartupInitialized = false
            rendererInitialized = false
            initialSettingsDeferred.complete(Unit)
            fastBootPrefetcher.cancelForShutdown()
            uiRenderer.settingsScreen.release()
            worldScene.worldRenderer.parallelMesher.shutdown()
            worldScene.worldRenderer.nativeBufferPool.release()
            worldScene.world.shutdownStreaming()
            audioManager.release()
            logcatReader.stop()
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "TessellateEngine: onDestroy - Releasing resources")
        releaseNonGlResourcesOnShutdown()
        synchronized(modeLock) {
            if (glResourcesReleased) return
            glResourcesReleased = true
            worldScene.release()
            panoramaCapture.releaseOnGlThread()
            showcaseScene.release()
            uiRenderer.release()
            texturePipeline.release()
            backend.release()
            glSurfaceInitialized = false
        }
    }

    private fun attachSpatialAudioWorldBindings() {
        val world = worldScene.world
        world.onBlockChangedListener = { wx, wy, wz, oldBlock, newBlock ->
            audioManager.onBlockChanged(wx.toInt(), wy.toInt(), wz.toInt())
            luaModRuntime.dispatchBlockChanged(
                wx, wy, wz,
                oldBlock.identifier.toCanonicalString(),
                newBlock.identifier.toCanonicalString()
            )
        }
        world.onChunkLoadedListener = { cx, cz ->
            luaModRuntime.dispatchChunkLoaded(cx, cz)
        }
        world.onChunkGeneratedListener = { cx, cz ->
            luaModRuntime.dispatchChunkGenerated(cx, cz)
        }
        world.onChunkUnloadedListener = { cx, cz ->
            luaModRuntime.dispatchChunkUnloaded(cx, cz)
        }
        audioManager.occlusionSystem.blockShapeResolver = com.nitrous.tessellate.audio.BlockShapeResolver { wx, wy, wz ->
            val block = world.getBlock(wx, wy, wz)
            when {
                block.isAir || block.isCrossModel || !block.isSolid -> com.nitrous.tessellate.audio.BlockShapeDescriptor.AIR
                block.model.contains("stair", ignoreCase = true) -> com.nitrous.tessellate.audio.BlockShapeDescriptor.STAIRS
                block.model.contains("slab", ignoreCase = true) -> com.nitrous.tessellate.audio.BlockShapeDescriptor.SLAB
                block.isOpaque -> com.nitrous.tessellate.audio.BlockShapeDescriptor.FULL
                else -> com.nitrous.tessellate.audio.BlockShapeDescriptor(
                    kind = com.nitrous.tessellate.audio.BlockShapeKind.CUSTOM,
                    baseOcclusion = if (block.isTransparent) 0.25f else 0.75f
                )
            }
        }
        audioManager.spatialAudioSystem.reverbGeometryProbe = com.nitrous.tessellate.audio.ReverbGeometryProbe { cx, cy, cz ->
            val baseX = cx * 16 + 8
            val baseY = (cy * 16 + 8).coerceIn(world.minY, world.maxPlaceableY)
            val baseZ = cz * 16 + 8
            var roofHits = 0
            var roofSamples = 0
            for (dz in -4..4 step 4) {
                for (dx in -4..4 step 4) {
                    roofSamples++
                    for (dy in 1..10) {
                        val b = world.getBlock(baseX + dx, baseY + dy, baseZ + dz)
                        if (b.isOpaque) {
                            roofHits++
                            break
                        }
                    }
                }
            }
            var wallHits = 0
            val wallOffsets = arrayOf(intArrayOf(4, 0), intArrayOf(-4, 0), intArrayOf(0, 4), intArrayOf(0, -4))
            for (off in wallOffsets) {
                if (world.getBlock(baseX + off[0], baseY, baseZ + off[1]).isOpaque ||
                    world.getBlock(baseX + off[0], baseY + 1, baseZ + off[1]).isOpaque
                ) {
                    wallHits++
                }
            }
            val roofCoverage = roofHits.toFloat() / roofSamples.coerceAtLeast(1).toFloat()
            val wallCoverage = wallHits.toFloat() / wallOffsets.size.toFloat()
            val skyExposure = (1.0f - roofCoverage).coerceIn(0.0f, 1.0f)
            val isNaturalTerrain = world.getBlock(baseX, (baseY + 2).coerceAtMost(world.maxPlaceableY), baseZ).identifier.path.contains("stone")
            com.nitrous.tessellate.audio.ReverbGeometrySample(
                roofCoverage = roofCoverage,
                wallCoverage = wallCoverage,
                skyExposure = skyExposure,
                isNaturalTerrain = isNaturalTerrain
            )
        }
    }

    companion object {
        private const val TAG = "Tessellate.Engine"
        val DEFAULT_FASTBOOT_CLASSES: List<String> = listOf(
            "com.nitrous.tessellate.world.Chunk",
            "com.nitrous.tessellate.world.ChunkGeometryBuilder",
            "com.nitrous.tessellate.world.BlockRegistry",
            "com.nitrous.tessellate.world.LightEngine",
            "com.nitrous.tessellate.item.ItemRegistry",
            "com.nitrous.tessellate.item.RecipeRegistry",
            "com.nitrous.tessellate.math.Matrix4",
            "com.nitrous.tessellate.math.AABB",
            "com.nitrous.tessellate.graphics.Frustum",
            "com.nitrous.tessellate.worldgen.PerlinNoise",
            "com.nitrous.tessellate.settings.ui.SettingsLayoutModel",
            "com.nitrous.tessellate.settings.ui.SettingsControlState",
            "com.nitrous.tessellate.settings.ui.ColorPickerMath"
        )
        const val AUDIO_PREFS_NAME = "tessellate_audio_prefs"
        const val KEY_FIRST_LAUNCH_BENCHMARK_OFFERED = "mn_benchmark_first_launch_offered"
    }
}
