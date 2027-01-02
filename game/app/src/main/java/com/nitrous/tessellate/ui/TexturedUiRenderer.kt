package com.nitrous.tessellate.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.IGraphicsRuntime
import com.nitrous.tessellate.core.SceneMode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.BitmapTextureHelper
import com.nitrous.tessellate.graphics.GlConstants
import com.nitrous.tessellate.graphics.GlesGraphicsBackend
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.graphics.Shader
import com.nitrous.tessellate.math.Matrix4
import com.nitrous.tessellate.item.Inventory
import com.nitrous.tessellate.item.ItemRegistry
import com.nitrous.tessellate.item.ItemType
import com.nitrous.tessellate.texture.HslColorUtil
import com.nitrous.tessellate.texture.TextureConstants
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.ui.model.ButtonUiLayout
import com.nitrous.tessellate.ui.model.UiLayoutConfig
import com.nitrous.tessellate.ui.model.UiUvRect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/**
 * Custom textured UI, Main Menu, Settings, & HUD renderer for Tessellate.
 * Operates purely within OpenGL ES 3.0 using [BitmapFontRenderer] and `UI_gui_widgets.png`
 * 9-slice widget bars.
 */
class TexturedUiRenderer(
    private val context: Context,
    private val engine: TessellateEngine,
    private val graphicsBackend: GraphicsBackend = GlesGraphicsBackend(),
    autoLoadDiskResources: Boolean = true
) {

    private var uiShader: Shader? = null
    private var quadVaoId: Int = 0
    private var quadVboId: Int = 0

    private val orthoMatrix = Matrix4.create()
    private val modelMatrix = Matrix4.create()
    private val mvpMatrix = Matrix4.create()

    private var screenWidth: Int = 1920
    private var screenHeight: Int = 1080

    // Data-driven UI UV layout
    var uiLayout: UiLayoutConfig = if (autoLoadDiskResources) {
        UiLayoutLoader.load(context)
    } else {
        UiLayoutConfig()
    }
        private set

    // Data-driven crisp bitmap font renderer (loads textures/UI_font.json + UI_font_ascii.png)
    val bitmapFontRenderer = BitmapFontRenderer(
        context = context,
        graphicsBackend = graphicsBackend,
        autoLoadFromDisk = autoLoadDiskResources
    )
    val uiBatchRenderer = UiBatchRenderer(graphicsBackend)

    // Settings screen UI & persistence wiring
    val settingsScreen = SettingsScreen(engine)

    // World Select, Create World, Loading, Pause, Save & Quit, Inventory, Mods & Mod Config screens
    val worldSelectScreen = WorldSelectScreen(context, engine, autoRefresh = autoLoadDiskResources)
    val createWorldScreen = CreateWorldScreen(engine)
    val worldLoadingScreen = WorldLoadingScreen(engine)
    val pauseScreen = PauseScreen(engine)
    val saveQuitScreen = SaveQuitScreen(engine)
    val inventoryScreen = InventoryScreen(engine)
    val modsScreen = ModsScreen(context, engine)
    val modConfigScreen = ModConfigScreen(context, engine)

    private val modIconTextureHandles = HashMap<String, Int>()
    private val modIconFailedIds = HashSet<String>()

    private data class MainMenuSnapshot(
        val buttons: List<UiButton>,
        val titleCenterX: Float,
        val titleCenterY: Float,
        val titleScale: Int,
        val buttonFontScale: Int,
        val versionRightX: Float,
        val versionBottomY: Float,
        val versionScale: Int
    )

    private val mainMenuLayoutLock = Any()

    // Main Menu title & vertical button stack
    val singleplayerButton = UiButton(MenuButtonId.SINGLEPLAYER, "Singleplayer", enabled = true)
    val multiplayerButton = UiButton(MenuButtonId.MULTIPLAYER, "Multiplayer", enabled = false)
    val settingsButton = UiButton(MenuButtonId.SETTINGS, "Settings", enabled = true)
    val quitButton = UiButton(MenuButtonId.QUIT, "Quit", enabled = true)
    val modsButton = UiButton(MenuButtonId.MODS, "Mods", enabled = true)

    val mainMenuButtons: List<UiButton> = listOf(
        singleplayerButton,
        multiplayerButton,
        settingsButton,
        quitButton
    )

    @Volatile
    var menuTitleCenterX: Float = 960f
        private set
    @Volatile
    var menuTitleCenterY: Float = 130f
        private set
    @Volatile
    var menuTitleScale: Int = 4
        private set
    @Volatile
    var menuButtonFontScale: Int = 2
        private set
    val menuVersionLabel: String = "v${com.nitrous.tessellate.BuildConfig.VERSION_NAME}"
    @Volatile
    var menuVersionRightX: Float = 1892f
        private set
    @Volatile
    var menuVersionBottomY: Float = 1052f
        private set
    @Volatile
    var menuVersionScale: Int = 2
        private set

    @Volatile
    private var mainMenuSnapshot = MainMenuSnapshot(
        buttons = (mainMenuButtons + modsButton).map { it.copyForSnapshot() },
        titleCenterX = menuTitleCenterX,
        titleCenterY = menuTitleCenterY,
        titleScale = menuTitleScale,
        buttonFontScale = menuButtonFontScale,
        versionRightX = menuVersionRightX,
        versionBottomY = menuVersionBottomY,
        versionScale = menuVersionScale
    )

    // Dynamic HUD canvas & GL texture (compact landscape size)
    private var hudBitmap: Bitmap? = null
    private var hudCanvas: Canvas? = null
    private var hudPixelBuffer: ByteBuffer? = null
    private var hudTextureHandle: Int = 0
    private var hudTextureAllocated: Boolean = false
    private val hudWidth: Int = 960
    private val hudHeight: Int = 256
    private val hudUpdateIntervalMs: Long = HUD_REFRESH_INTERVAL_MS

    // TDD-035.5b §5: F3 HUD line composition buffers & number-format cache (zero tick alloc churn)
    val numberFormatCache = NumberFormatCache()
    private val hudLeftBase = ArrayList<HudLine>(12)
    private val hudRightBase = ArrayList<HudLine>(12)
    private val hudLeftComposed = ArrayList<HudLine>(32)
    private val hudRightComposed = ArrayList<HudLine>(32)
    private class HudInteractiveTarget(val rect: RectF, val onInteract: () -> Unit)
    private val hudInteractiveTargets = ArrayList<HudInteractiveTarget>(4)
    private var hudDrawRect = RectF()
    @Volatile
    private var hudTickDirty: Boolean = true
    @Volatile
    private var hudFrameDirty: Boolean = true

    @Volatile
    private var telemetryDirty: Boolean = true
    @Volatile
    private var hudBitmapDirty: Boolean = true

    private var lastTelemetryUpdateMs: Long = 0L
    private var hudTickCounter: Int = 0

    @Volatile
    var hudTelemetryUpdateCount: Int = 0
        private set
    @Volatile
    var cachedCoordText: String = "XYZ: 0.0, 0.0, 0.0"
        private set
    @Volatile
    var cachedRamText: String = "RAM: 0/0 MB | Native: 0 MB"
        private set
    @Volatile
    var cachedProfilerText: String = ""
        private set
    @Volatile
    var cachedDebugPosText: String = "Pos: 0.0, 0.0, 0.0 | STAND | AIRBORNE"
        private set
    @Volatile
    var cachedDebugFpsText: String = "FPS: 60 (16.6 ms) | Slot: 1/9"
        private set
    @Volatile
    var cachedDebugTargetText: String = "Target: None (Crosshair to aim)"
        private set
    @Volatile
    var cachedDebugHandText: String = "Hand: Air"
        private set
    @Volatile
    var lastHudSkippedBecauseHidden: Long = 0L
        private set

    // Pre-allocated scratch buffers/caches to keep UI render loops allocation-free
    private val telemetrySb = StringBuilder(128)
    private val nineSliceXs = FloatArray(4)
    private val nineSliceYs = FloatArray(4)
    private val nineSliceUs = FloatArray(4)
    private val nineSliceVs = FloatArray(4)
    private val stackCountStrings = Array(65) { it.toString() }

    // Primitive-keyed F3 HUD line caches (zero string allocations when values are unchanged)
    private var lastTmTpsText: String = ""
    private var lastTmTotalTicks: Long = -1L
    private var lastTmMesherQueued: Int = -1
    private var lastTmMesherInFlight: Int = -1
    private var cachedTmCompoundText: String = "TPS: 20.0  T:0 M:0/0"

    private var lastChLoaded: Int = -1
    private var lastChEntities: Int = -1
    private var lastChLightQueue: Int = -1
    private var lastChLightPath: String = ""
    private var cachedChEntitiesText: String = "Ch:0 E:0 L:0 EAGER"

    private var lastAudioVoices: Int = -1
    private var lastAudioBudget: Int = -1
    private var lastAudioAtc: Boolean = false
    private var cachedAudioSummaryText: String = "V:0/64 ATC:on"

    private var lastUiHz: Int = -1
    private var lastGuiHz: Int = -1
    private var cachedUiGuiHzText: String = "UI:60 GUI:60"

    private var lastPoolInFlight: Int = -1
    private var lastPoolCap: Int = -1
    private var lastPoolFallback: Long = -1L
    private var cachedNativePoolText: String = "Pool:0/50 FB:0"

    internal var hudStringCacheHits: Long = 0L
        private set
    internal var hudStringCacheMisses: Long = 0L
        private set

    // Telemetry & HUD visibility flags
    @Volatile
    var currentFps: Int = 60
    @Volatile
    var currentFrameTimeMs: Float = 16.6f
    @Volatile
    var showCoordinates: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                invalidateHud()
            }
        }
    @Volatile
    var showRamUsage: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidateHud()
            }
        }
    @Volatile
    var showDebugHud: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                invalidateHud()
            }
        }
    @Volatile
    var uiScale: Float = 1.0f
        set(value) {
            val clamped = value.coerceIn(0.75f, 1.25f)
            if (field != clamped) {
                field = clamped
                computeLayout(engine.currentSceneMode)
                invalidateHud()
            }
        }

    private data class HotbarLayoutSnapshot(
        val bounds: RectF = RectF(),
        val slots: List<RectF> = emptyList(),
        val scale: Float = 3.5f
    )

    // Hotbar layout & slots (bottom center) - published atomically per SceneMode
    val hotbarBoundsRect = RectF()
    @Volatile
    private var hotbarSlotRects: List<RectF> = emptyList()
    @Volatile
    private var currentHotbarScale: Float = 3.5f
    @Volatile
    private var worldHotbarSnapshot = HotbarLayoutSnapshot()
    @Volatile
    private var showcaseHotbarSnapshot = HotbarLayoutSnapshot()

    fun getHotbarSlotRects(): List<RectF> = hotbarSlotRects

    private val showcaseTextureIds = listOf(
        TextureConstants.PROTO_GRASS,
        TextureConstants.PROTO_GRASS_SIDE,
        TextureConstants.PROTO_DIRT,
        TextureConstants.PROTO_STONE,
        TextureConstants.PROTO_DEBUG_BUG,
        "proto_invalid_diagnostic_test"
    )
    @Volatile
    private var selectedShowcaseIndex: Int = 0

    // Minimal in-game top-right utility buttons (no obsolete debug/orbit/teleport buttons)
    private val btnMenuRect = RectF()
    private val btnRegenRect = RectF()
    private var activeMenuHudPointerId: Int? = null
    private var activeRegenHudPointerId: Int? = null
    private var isMenuHudHovered: Boolean = false
    private var isRegenHudHovered: Boolean = false

    // Jump button hit area (bottom right in landscape, matching D-pad size and bottom margin)
    val jumpButtonRect = RectF()

    // Invisible 10th-slot touch hitbox immediately to the right of the 9 hotbar slots
    val inventoryHotspotRect = RectF()
    private var activeInventoryHotspotPointerId: Int? = null

    // Track active pointer IDs pressing the jump button or hotbar so camera drag is never triggered
    private val activeJumpPointers: MutableSet<Int> = java.util.Collections.synchronizedSet(mutableSetOf())
    private val activeHotbarPointers: MutableSet<Int> = java.util.Collections.synchronizedSet(mutableSetOf())

    // Paints for diagnostic HUD
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 22f
        typeface = Typeface.MONOSPACE
        setShadowLayer(3f, 1f, 1f, Color.BLACK)
    }

    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(240, 200, 80) // Gold
        textSize = 26f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setShadowLayer(3f, 1f, 1f, Color.BLACK)
    }

    private val bgPaint = Paint().apply {
        color = Color.argb(195, 14, 18, 26)
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint().apply {
        color = Color.argb(210, 70, 130, 240)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    init {
        computeLayout(engine.currentSceneMode)
    }

    @Volatile
    private var guiReplayInvalidationPending: Boolean = false

    fun reloadUiLayout(bypassUserOverrides: Boolean = false) {
        uiLayout = UiLayoutLoader.load(context, bypassUserOverrides = bypassUserOverrides)
        bitmapFontRenderer.bypassUserOverrides = bypassUserOverrides
        bitmapFontRenderer.reloadFont()
        guiReplayInvalidationPending = true
    }

    fun initGl() {
        release()
        val bypassOverrides = engine.activeSafeModeConfig.enabled && engine.activeSafeModeConfig.bypassUserUiOverrides
        uiLayout = UiLayoutLoader.load(context, bypassUserOverrides = bypassOverrides)
        bitmapFontRenderer.bypassUserOverrides = bypassOverrides

        val vao = graphicsBackend.createVertexArray()
        val vbo = graphicsBackend.createBuffer()
        if (vao == 0 || vbo == 0) {
            android.util.Log.e("Tessellate.Ui", "Quad VAO/VBO creation failed (vao=$vao, vbo=$vbo)")
            if (vao != 0) graphicsBackend.deleteVertexArray(vao)
            if (vbo != 0) graphicsBackend.deleteBuffer(vbo)
            quadVaoId = 0
            quadVboId = 0
            return
        }
        quadVaoId = vao
        quadVboId = vbo

        // Unit quad: [0, 1] x [0, 1]
        val quadVertices = floatArrayOf(
            0f, 0f, 0f, 0f,
            1f, 0f, 1f, 0f,
            1f, 1f, 1f, 1f,
            0f, 0f, 0f, 0f,
            1f, 1f, 1f, 1f,
            0f, 1f, 0f, 1f
        )

        val buffer: FloatBuffer = ByteBuffer.allocateDirect(quadVertices.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(quadVertices)
                position(0)
            }

        graphicsBackend.bindVertexArray(quadVaoId)
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, quadVboId)
        graphicsBackend.uploadBuffer(GlConstants.GL_ARRAY_BUFFER, buffer, GlConstants.GL_STATIC_DRAW)

        graphicsBackend.enableVertexAttribArray(0)
        graphicsBackend.vertexAttribPointer(0, 2, GlConstants.GL_FLOAT, false, 4 * 4, 0)

        graphicsBackend.enableVertexAttribArray(1)
        graphicsBackend.vertexAttribPointer(1, 2, GlConstants.GL_FLOAT, false, 4 * 4, 2 * 4)

        graphicsBackend.bindVertexArray(0)
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, 0)

        val vertexSource = """
            #version 310 es
            layout (location = 0) in vec2 aPosition;
            layout (location = 1) in vec2 aTexCoord;

            uniform mat4 uMVPMatrix;
            uniform vec4 uUvRect;
            out vec2 vTexCoord;

            void main() {
                vTexCoord = mix(uUvRect.xy, uUvRect.zw, aTexCoord);
                gl_Position = uMVPMatrix * vec4(aPosition, 0.0, 1.0);
            }
        """.trimIndent()

        val fragmentSource = """
            #version 310 es
            precision mediump float;

            in vec2 vTexCoord;

            uniform sampler2D uTexture;
            uniform vec4 uColor;
            uniform int uUseTexture;
            uniform int uWhiteOverlay;
            uniform vec3 uHslShift;

            out vec4 fragColor;

            ${HslColorUtil.GLSL_HSL_FUNCTIONS}

            void main() {
                if (uUseTexture == 1) {
                    vec4 texColor = texture(uTexture, vTexCoord);
                    if (uWhiteOverlay == 1) {
                        // Render texture alpha mask as white overlay with preserved transparency
                        fragColor = vec4(uColor.rgb, texColor.a * uColor.a);
                    } else {
                        vec3 shiftedRgb = tessApplyHslShift(texColor.rgb, uHslShift);
                        fragColor = vec4(shiftedRgb, texColor.a) * uColor;
                    }
                } else {
                    fragColor = uColor;
                }
            }
        """.trimIndent()

        uiShader = Shader(vertexSource, fragmentSource, graphicsBackend).apply {
            compile()
        }

        initHudTexture()
        bitmapFontRenderer.initGl()
        uiBatchRenderer.initGl()
        bitmapFontRenderer.activeBatcher = uiBatchRenderer
    }

    internal fun initHudTexture() {
        hudTextureHandle = graphicsBackend.createTexture()

        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, hudTextureHandle)
        graphicsBackend.setTextureParameteri(
            GlConstants.GL_TEXTURE_2D,
            GlConstants.GL_TEXTURE_MIN_FILTER,
            GlConstants.GL_NEAREST
        )
        graphicsBackend.setTextureParameteri(
            GlConstants.GL_TEXTURE_2D,
            GlConstants.GL_TEXTURE_MAG_FILTER,
            GlConstants.GL_NEAREST
        )
        graphicsBackend.setTextureParameteri(
            GlConstants.GL_TEXTURE_2D,
            GlConstants.GL_TEXTURE_WRAP_S,
            GlConstants.GL_CLAMP_TO_EDGE
        )
        graphicsBackend.setTextureParameteri(
            GlConstants.GL_TEXTURE_2D,
            GlConstants.GL_TEXTURE_WRAP_T,
            GlConstants.GL_CLAMP_TO_EDGE
        )

        if (hudBitmap == null || hudBitmap?.isRecycled == true) {
            if (hudWidth > 0 && hudHeight > 0) {
                try {
                    val created = Bitmap.createBitmap(hudWidth, hudHeight, Bitmap.Config.ARGB_8888)
                    hudBitmap = created
                    hudCanvas = Canvas(created)
                } catch (oom: OutOfMemoryError) {
                    android.util.Log.e("Tessellate.TexturedUi", "OOM allocating HUD bitmap (${hudWidth}x$hudHeight)", oom)
                    hudBitmap = null
                    hudCanvas = null
                }
            }
        }
        hudTextureAllocated = false
        refreshThrottledHudTelemetry(force = true, sceneMode = engine.currentSceneMode)
        hudBitmapDirty = false
        updateHudBitmap(engine.currentSceneMode)
        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, 0)
    }

    fun invalidateHud() {
        telemetryDirty = true
        hudTickDirty = true
        hudFrameDirty = true
        hudBitmapDirty = true
    }

    /**
     * Updates cached HUD telemetry strings (coordinates, RAM usage, FPS, profiler summary, target, hand)
     * at most once every [HUD_REFRESH_TICKS] ticks (10 ticks) or [HUD_REFRESH_INTERVAL_MS] (0.5s)
     * to prevent per-frame String formatting allocations.
     */
    fun refreshThrottledHudTelemetry(
        force: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        sceneMode: SceneMode = engine.currentSceneMode
    ): Boolean {
        val uiCtrl = engine.uiFrequencyController
        val shouldUpdate = if (uiCtrl.enabled) {
            val stateToken = if (telemetryDirty || force) hudTelemetryUpdateCount + 1 else 0
            val scheduled = uiCtrl.shouldRebuild(
                slotKey = "hud_telemetry",
                elementClass = com.nitrous.tessellate.optimization.UiElementClass.SLOW_CHANGING,
                stateToken = stateToken,
                nowMs = nowMs
            )
            scheduled || force || hudTelemetryUpdateCount == 0
        } else {
            hudTickCounter++
            val elapsedMs = nowMs - lastTelemetryUpdateMs
            force ||
                telemetryDirty ||
                hudTelemetryUpdateCount == 0 ||
                hudTickCounter >= HUD_REFRESH_TICKS ||
                elapsedMs >= hudUpdateIntervalMs
        }

        if (!shouldUpdate) {
            return false
        }

        hudTickCounter = 0
        lastTelemetryUpdateMs = nowMs
        telemetryDirty = false
        hudTelemetryUpdateCount++

        val sb = telemetrySb
        val p = engine.worldScene.player

        if (showCoordinates && sceneMode == SceneMode.WORLD) {
            cachedCoordText = numberFormatCache.updatePosition(p.posX, p.posY, p.posZ)
        }

        if (showRamUsage) {
            engine.memoryProfiler.sampleIfDue(nowMs = nowMs)
            sb.setLength(0)
            engine.memoryProfiler.appendHudRamText(sb)
            cachedRamText = sb.toString()
        }

        if (engine.worldScene.profiler.enabled && sceneMode == SceneMode.WORLD) {
            sb.setLength(0)
            engine.worldScene.profiler.appendCompactHudSummary(sb)
            cachedProfilerText = sb.toString()
        }

        if (showDebugHud || force) {
            if (sceneMode == SceneMode.WORLD) {
                if (showCoordinates) {
                    val posLine = numberFormatCache.updatePosition(p.posX, p.posY, p.posZ)
                    sb.setLength(0)
                    sb.append(posLine)
                    sb.append(" | ")
                    sb.append(if (p.isCrouching) "CROUCH" else "STAND")
                    sb.append(" | ")
                    sb.append(if (p.isGrounded) "GROUNDED" else "AIRBORNE")
                    cachedDebugPosText = sb.toString()
                }

                val fpsLine = numberFormatCache.updateFps(currentFps, currentFrameTimeMs)
                sb.setLength(0)
                sb.append(fpsLine).append(" | Slot: ").append(p.inventory.selectedSlot + 1).append("/9")
                cachedDebugFpsText = sb.toString()

                val hit = engine.worldScene.currentTargetHit
                cachedDebugTargetText = if (hit != null) {
                    sb.setLength(0)
                    sb.append("Target: [")
                        .append(hit.blockPos.x).append(", ")
                        .append(hit.blockPos.y).append(", ")
                        .append(hit.blockPos.z).append("] on ")
                        .append(hit.face)
                    sb.toString()
                } else {
                    "Target: None (Crosshair to aim)"
                }

                val selStack = p.inventory.getSelectedStack()
                sb.setLength(0)
                sb.append("Hand: ")
                if (selStack != null) {
                    sb.append(ItemRegistry.get(selStack.itemId)?.displayName ?: selStack.itemId)
                    sb.append(" x").append(selStack.count)
                } else {
                    sb.append(engine.worldScene.selectedItem.displayName)
                }
                if (engine.worldScene.isMining) {
                    sb.append(" [MINING ").append((engine.worldScene.miningProgress * 100).toInt()).append("%]")
                }
                cachedDebugHandText = sb.toString()
            } else {
                sb.setLength(0)
                sb.append("FPS: ").append(currentFps).append(" | Mode: ").append(engine.showcaseScene.renderMode)
                cachedDebugFpsText = sb.toString()
            }
            hudBitmapDirty = true
        }

        return true
    }

    private fun appendFixed1(sb: StringBuilder, value: Double) {
        val safe = if (value.isFinite()) value else 0.0
        val scaled = kotlin.math.round(safe * 10.0).toLong()
        if (scaled < 0L) sb.append('-')
        val absScaled = kotlin.math.abs(scaled)
        sb.append(absScaled / 10L).append('.').append((absScaled % 10L).toInt())
    }

    fun onSurfaceChanged(width: Int, height: Int) {
        screenWidth = width.coerceAtLeast(1)
        screenHeight = height.coerceAtLeast(1)

        Matrix4.ortho(orthoMatrix, 0f, screenWidth.toFloat(), screenHeight.toFloat(), 0f, -1f, 1f)
        computeLayout(engine.currentSceneMode)
        invalidateHud()
    }

    fun onSceneModeChanged(newMode: SceneMode) {
        clearInGamePointers()
        computeLayout(newMode)
        invalidateHud()
    }

    fun onAppStateChanged(newState: AppState) {
        clearInGamePointers()
        synchronized(mainMenuLayoutLock) {
            mainMenuButtons.forEach { it.isHovered = false }
            modsButton.isHovered = false
            mainMenuSnapshot.buttons.forEach { it.isHovered = false }
        }
        settingsScreen.clearHoverStates()
        worldSelectScreen.clearHoverStates()
        createWorldScreen.clearHoverStates()
        worldLoadingScreen.clearHoverStates()
        pauseScreen.clearHoverStates()
        saveQuitScreen.clearHoverStates()
        modsScreen.clearHoverStates()
        modConfigScreen.clearHoverStates()
        if (newState == AppState.WORLD_SELECT) {
            worldSelectScreen.refreshWorlds()
        }
        if (newState == AppState.SETTINGS) {
            settingsScreen.setScreenTarget(com.nitrous.tessellate.settings.SettingScreenTarget.SETTINGS)
        } else if (newState == AppState.DEBUG_OPTIONS) {
            settingsScreen.setScreenTarget(com.nitrous.tessellate.settings.SettingScreenTarget.DEBUG_OPTIONS)
        }
        if (newState == AppState.MODS) {
            modsScreen.refreshMods()
        }
        if (newState == AppState.INVENTORY) {
            inventoryScreen.onOpened()
        }
        if (newState == AppState.PLAYING) {
            invalidateHud()
        }
    }

    fun onPauseStateChanged(paused: Boolean) {
        clearInGamePointers()
        pauseScreen.clearHoverStates()
        if (!paused) {
            invalidateHud()
        }
    }

    private fun clearInGamePointers() {
        activeJumpPointers.clear()
        activeHotbarPointers.clear()
        activeInventoryHotspotPointerId = null
        activeMenuHudPointerId = null
        activeRegenHudPointerId = null
        isMenuHudHovered = false
        isRegenHudHovered = false
    }

    fun getActiveMenuButtons(
        appState: AppState = engine.currentAppState,
        isPaused: Boolean = engine.isPaused
    ): List<UiButton> {
        return when (appState) {
            AppState.MENU -> mainMenuSnapshot.buttons
            AppState.WORLD_SELECT -> worldSelectScreen.buttons
            AppState.CREATE_WORLD -> createWorldScreen.getActiveButtons()
            AppState.LOADING_WORLD -> worldLoadingScreen.getActiveButtons()
            AppState.SAVING_WORLD -> saveQuitScreen.getActiveButtons()
            AppState.SETTINGS, AppState.DEBUG_OPTIONS -> settingsScreen.getInteractiveButtons()
            AppState.MODS -> modsScreen.getInteractiveButtons()
            AppState.MOD_CONFIG -> modConfigScreen.getInteractiveButtons()
            AppState.PLAYING -> if (isPaused) pauseScreen.getActiveButtons() else emptyList()
            AppState.INVENTORY -> emptyList()
        }
    }

    fun handleSettingsSliderTouch(x: Float, y: Float, actionMasked: Int): Boolean {
        return settingsScreen.handleSliderTouch(x, y, actionMasked)
    }

    fun handleModConfigSliderTouch(x: Float, y: Float, actionMasked: Int): Boolean {
        return modConfigScreen.handleSliderTouch(x, y, actionMasked)
    }

    private fun computeLayout(sceneMode: SceneMode = engine.currentSceneMode) {
        computeMainMenuLayout()
        settingsScreen.onSurfaceChanged(screenWidth, screenHeight)
        worldSelectScreen.onSurfaceChanged(screenWidth, screenHeight)
        createWorldScreen.onSurfaceChanged(screenWidth, screenHeight)
        worldLoadingScreen.onSurfaceChanged(screenWidth, screenHeight)
        pauseScreen.onSurfaceChanged(screenWidth, screenHeight)
        saveQuitScreen.onSurfaceChanged(screenWidth, screenHeight)
        modsScreen.onSurfaceChanged(screenWidth, screenHeight)
        modConfigScreen.onSurfaceChanged(screenWidth, screenHeight)

        val isWorld = sceneMode == SceneMode.WORLD
        val worldSlots = buildWorldHotbarSnapshot()
        val showcaseSlots = buildShowcaseHotbarSnapshot()
        worldHotbarSnapshot = worldSlots
        showcaseHotbarSnapshot = showcaseSlots

        val active = if (isWorld) worldSlots else showcaseSlots
        currentHotbarScale = active.scale
        hotbarBoundsRect.set(active.bounds)
        hotbarSlotRects = active.slots

        // Minimal top-right buttons in PLAYING mode scaled cleanly with UI Scale (>= 48px touch floor)
        val scaleFactor = uiScale.coerceIn(0.75f, 1.25f)
        val btnHeight = (52f * scaleFactor).coerceAtLeast(48f)
        val btnWidth = (112f * scaleFactor).coerceAtLeast(88f)
        val gap = 12f * scaleFactor
        val topMargin = 16f
        val rightMargin = 20f

        var curRight = screenWidth - rightMargin
        btnMenuRect.set(curRight - btnWidth, topMargin, curRight, topMargin + btnHeight)
        curRight -= (btnWidth + gap)

        if (isWorld) {
            btnRegenRect.set(curRight - btnWidth, topMargin, curRight, topMargin + btnHeight)
        } else {
            btnRegenRect.setEmpty()
        }

        // Jump Button: positioned at bottom-right corner, scaled to match on-screen size of D-pad elements
        val dpadSize = ((screenHeight * 0.48f).coerceIn(180f, 270f)) * scaleFactor
        val jumpSize = dpadSize * 0.56f
        val jumpMargin = 36f
        val bottom = screenHeight - 24f
        val top = bottom - jumpSize
        val right = screenWidth - jumpMargin
        val left = right - jumpSize
        jumpButtonRect.set(left, top, right, bottom)

        // Invisible 10th hotbar slot hitbox placed immediately to the right of slot 8 (no visuals rendered)
        if (isWorld && worldSlots.slots.size >= Inventory.HOTBAR_SIZE) {
            val slot8 = worldSlots.slots[Inventory.HOTBAR_SIZE - 1]
            val slotWidth = slot8.width()
            val hotspotLeft = slot8.right
            val hotspotRight = minOf(hotspotLeft + slotWidth, jumpButtonRect.left - 2f)
            if (hotspotRight > hotspotLeft + 8f) {
                inventoryHotspotRect.set(hotspotLeft, slot8.top, hotspotRight, slot8.bottom)
            } else {
                inventoryHotspotRect.setEmpty()
            }
        } else {
            inventoryHotspotRect.setEmpty()
        }

        inventoryScreen.onSurfaceChanged(
            width = screenWidth,
            height = screenHeight,
            invLayout = uiLayout.inventory,
            hudHotbarBounds = worldSlots.bounds,
            hudHotbarSlots = worldSlots.slots,
            hudHotbarScale = worldSlots.scale,
            hudInventoryHotspotRect = inventoryHotspotRect
        )
    }

    private fun computeMainMenuLayout() {
        synchronized(mainMenuLayoutLock) {
            val w = screenWidth.toFloat()
            val h = screenHeight.toFloat()

            // Title "TESSELATE" at top center with integer scale 3x or 4x
            menuTitleScale = if (h >= 720f && w >= 1000f) 4 else 3
            menuTitleCenterX = w * 0.5f
            menuTitleCenterY = (h * 0.14f).coerceAtLeast(48f)

            val titleH = bitmapFontRenderer.measureHeight(menuTitleScale)
            val titleBottom = menuTitleCenterY + titleH * 0.5f

            val btnH = (h * 0.095f).coerceIn(52f, 76f)
            val btnW = (w * 0.34f).coerceIn(300f, 540f)
            val gap = (h * 0.026f).coerceIn(12f, 24f)

            // Integer font scaling (2x or 3x)
            menuButtonFontScale = if (btnW >= 420f && btnH >= 64f) 3 else 2

            val stackCount = mainMenuButtons.size
            val totalStackH = stackCount * btnH + (stackCount - 1) * gap
            val availableTop = titleBottom + 24f
            val centeredStartY = (h - totalStackH) * 0.56f
            val startY = centeredStartY.coerceIn(availableTop, (h - totalStackH - 16f).coerceAtLeast(availableTop))
            val left = (w - btnW) * 0.5f

            for (i in mainMenuButtons.indices) {
                val top = startY + i * (btnH + gap)
                mainMenuButtons[i].rect.set(left, top, left + btnW, top + btnH)
            }
            val modsW = (w * 0.16f).coerceIn(156f, 220f).coerceAtMost((left - 44f).coerceAtLeast(140f))
            val modsLeft = 28f
            val modsTop = (h - btnH - 28f).coerceAtLeast(availableTop)
            modsButton.rect.set(modsLeft, modsTop, modsLeft + modsW, modsTop + btnH)

            menuVersionScale = 2
            menuVersionRightX = (w - 28f).coerceAtLeast(16f)
            menuVersionBottomY = (h - 28f).coerceAtLeast(availableTop)

            mainMenuSnapshot = MainMenuSnapshot(
                buttons = (mainMenuButtons + modsButton).map { it.copyForSnapshot() },
                titleCenterX = menuTitleCenterX,
                titleCenterY = menuTitleCenterY,
                titleScale = menuTitleScale,
                buttonFontScale = menuButtonFontScale,
                versionRightX = menuVersionRightX,
                versionBottomY = menuVersionBottomY,
                versionScale = menuVersionScale
            )
        }
    }

    private fun buildWorldHotbarSnapshot(): HotbarLayoutSnapshot {
        val scaleFactor = uiScale.coerceIn(0.75f, 1.25f)
        val dpadSize = ((screenHeight * 0.48f).coerceIn(180f, 270f)) * scaleFactor
        val jumpSize = dpadSize * 0.56f
        val jumpMargin = 36f
        val reservedLeft = 36f + dpadSize + 20f
        val reservedRight = jumpMargin + jumpSize + 20f
        val availableCenterWidth = (screenWidth - reservedLeft - reservedRight).coerceAtLeast(182f * 1.2f)
        val hotbarScale = minOf(
            ((screenHeight / 250f) * scaleFactor).coerceIn(1.2f, 4.5f),
            availableCenterWidth / 182f
        )

        val hotbarW = 182f * hotbarScale
        val hotbarH = 22f * hotbarScale
        val bottomMargin = (7f * hotbarScale + 10f).coerceAtLeast(20f)
        val maxHotbarLeft = (screenWidth - reservedRight - hotbarW).coerceAtLeast(reservedLeft)
        val hotbarLeft = ((screenWidth - hotbarW) / 2f).coerceIn(reservedLeft, maxHotbarLeft)
        val hotbarTop = screenHeight - hotbarH - bottomMargin
        val bounds = RectF(hotbarLeft, hotbarTop, hotbarLeft + hotbarW, hotbarTop + hotbarH)

        val slots = ArrayList<RectF>(Inventory.HOTBAR_SIZE)
        for (i in 0 until Inventory.HOTBAR_SIZE) {
            val left = hotbarLeft + (1f + i * 20f) * hotbarScale
            val top = hotbarTop + 1f * hotbarScale
            val slotDim = 20f * hotbarScale
            slots.add(RectF(left, top, left + slotDim, top + slotDim))
        }
        return HotbarLayoutSnapshot(bounds = bounds, slots = slots, scale = hotbarScale)
    }

    private fun buildShowcaseHotbarSnapshot(): HotbarLayoutSnapshot {
        val slotCount = showcaseTextureIds.size
        val slotSize = 64f
        val spacing = 10f
        val totalWidth = slotCount * slotSize + (slotCount - 1) * spacing
        val startX = (screenWidth - totalWidth) / 2f
        val startY = screenHeight - slotSize - 20f
        val bounds = RectF(startX, startY, startX + totalWidth, startY + slotSize)

        val slots = ArrayList<RectF>(slotCount)
        for (i in 0 until slotCount) {
            val left = startX + i * (slotSize + spacing)
            slots.add(RectF(left, startY, left + slotSize, startY + slotSize))
        }
        return HotbarLayoutSnapshot(bounds = bounds, slots = slots, scale = 3.5f)
    }

    fun renderUi(
        runtime: IGraphicsRuntime,
        sceneMode: SceneMode = engine.currentSceneMode,
        appState: AppState = engine.currentAppState,
        isPaused: Boolean = engine.isPaused
    ) {
        val shader = uiShader ?: return
        if (shader.programId == 0) return
        val pipeline = runtime.texturePipeline

        runtime.backend.setDepthTest(false)
        runtime.backend.setCullFace(false)
        runtime.backend.setBlending(true)

        if (guiReplayInvalidationPending) {
            guiReplayInvalidationPending = false
            uiBatchRenderer.invalidateGuiReplay()
            lastGuiAppState = null
        }
        if (bitmapFontRenderer.consumePendingGlReload() ||
            (bitmapFontRenderer.fontTextureHandle == 0 && !bitmapFontRenderer.hasGlReloadFailed)
        ) {
            bitmapFontRenderer.initGl()
            uiBatchRenderer.invalidateGuiReplay()
            lastGuiAppState = null
        }

        uiBatchRenderer.begin(orthoMatrix)
        shader.bind()

        val uiCtrl = engine.uiFrequencyController
        val nowDrawMs = android.os.SystemClock.elapsedRealtime()
        when (appState) {
            AppState.MENU -> renderGuiWithReplay(uiCtrl, nowDrawMs, appState, isPaused) {
                renderMainMenu(shader, pipeline)
            }
            AppState.WORLD_SELECT -> renderGuiWithReplay(uiCtrl, nowDrawMs, appState, isPaused) {
                renderWorldSelectMenu(shader, pipeline)
            }
            AppState.CREATE_WORLD -> renderGuiWithReplay(uiCtrl, nowDrawMs, appState, isPaused) {
                renderCreateWorldMenu(shader, pipeline)
            }
            AppState.LOADING_WORLD -> renderGuiWithReplay(uiCtrl, nowDrawMs, appState, isPaused) {
                renderWorldLoadingMenu(shader, pipeline)
            }
            AppState.SAVING_WORLD -> renderGuiWithReplay(uiCtrl, nowDrawMs, appState, isPaused) {
                renderSaveQuitMenu(shader, pipeline)
            }
            AppState.SETTINGS, AppState.DEBUG_OPTIONS -> renderGuiWithReplay(uiCtrl, nowDrawMs, appState, isPaused) {
                renderSettingsMenu(shader, pipeline)
            }
            AppState.MODS -> renderGuiWithReplay(uiCtrl, nowDrawMs, appState, isPaused) {
                renderModsMenu(shader, pipeline)
            }
            AppState.MOD_CONFIG -> renderGuiWithReplay(uiCtrl, nowDrawMs, appState, isPaused) {
                renderModConfigMenu(shader, pipeline)
            }
            AppState.INVENTORY -> renderGuiWithReplay(uiCtrl, nowDrawMs, appState, isPaused) {
                renderInventoryOverlay(shader, pipeline)
            }
            AppState.PLAYING -> {
                if (isPaused) {
                    renderGuiWithReplay(uiCtrl, nowDrawMs, appState, isPaused = true) {
                        renderPauseMenu(shader, pipeline)
                    }
                } else {
                    lastGuiAppState = null
                    uiBatchRenderer.invalidateGuiReplay()
                    renderInGameHud(shader, pipeline, sceneMode)
                }
            }
        }

        renderModAlertToasts(shader)

        uiBatchRenderer.endFrame()
        shader.unbind()
        graphicsBackend.bindVertexArray(0)
    }

    private var lastGuiAppState: AppState? = null
    private var lastGuiPaused: Boolean = false
    private var lastGuiScreenWidth: Int = 0
    private var lastGuiScreenHeight: Int = 0

    private inline fun renderGuiWithReplay(
        uiCtrl: com.nitrous.tessellate.optimization.UiFrequencyController,
        nowDrawMs: Long,
        appState: AppState,
        isPaused: Boolean,
        drawFn: () -> Unit
    ) {
        val stateChanged = lastGuiAppState != appState ||
            lastGuiPaused != isPaused ||
            lastGuiScreenWidth != screenWidth ||
            lastGuiScreenHeight != screenHeight
        if (stateChanged) {
            uiBatchRenderer.invalidateGuiReplay()
            uiCtrl.markGuiTransition()
        }
        val shouldRebuild = !uiCtrl.enabled ||
            !uiBatchRenderer.isGlInitialized ||
            !uiBatchRenderer.hasGuiReplay ||
            uiCtrl.shouldDrawGui(nowDrawMs)
        if (shouldRebuild) {
            val captureReplay = uiCtrl.enabled && uiBatchRenderer.isGlInitialized
            if (captureReplay) {
                uiBatchRenderer.beginGuiCapture()
            }
            drawFn()
            if (captureReplay) {
                uiBatchRenderer.endGuiCapture()
            }
            uiCtrl.confirmGuiBuilt()
            lastGuiAppState = appState
            lastGuiPaused = isPaused
            lastGuiScreenWidth = screenWidth
            lastGuiScreenHeight = screenHeight
        } else {
            if (!uiBatchRenderer.replayGuiFrame(orthoMatrix)) {
                drawFn()
                uiCtrl.confirmGuiBuilt()
            }
        }
    }

    private fun renderMainMenu(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline) {
        val snap = mainMenuSnapshot
        // Title: "TESSELATE" at top center using integer scale (3x or 4x)
        bitmapFontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = "TESSELATE",
            centerX = snap.titleCenterX,
            centerY = snap.titleCenterY,
            scale = snap.titleScale,
            r = 0.96f,
            g = 0.98f,
            b = 0.96f,
            a = 1f,
            shadow = true
        )

        // Centered vertical stack of UI_gui_widgets.png buttons
        for (button in snap.buttons) {
            drawWidgetButton(shader, pipeline, button, snap.buttonFontScale)
        }

        // Bottom-right version label (read verbatim from BuildConfig.VERSION_NAME; never parsed)
        bitmapFontRenderer.drawTextRightAligned(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = menuVersionLabel,
            rightX = snap.versionRightX,
            bottomY = snap.versionBottomY,
            scale = snap.versionScale,
            r = 0.88f,
            g = 0.90f,
            b = 0.92f,
            a = 0.95f,
            shadow = true
        )

        val restartBanner = engine.modRegistry.restartBannerMessage
        if (!restartBanner.isNullOrBlank()) {
            val bannerY = ((snap.buttons.firstOrNull()?.rect?.top ?: (snap.titleCenterY + 60f)) - 26f)
                .coerceAtLeast(snap.titleCenterY + 24f)
            val pillW = (bitmapFontRenderer.measureWidth(restartBanner, 2) + 28f).coerceAtLeast(220f)
            drawQuad(
                shader = shader,
                x = snap.titleCenterX - pillW * 0.5f,
                y = bannerY - 16f,
                width = pillW,
                height = 32f,
                r = 0.14f,
                g = 0.11f,
                b = 0.05f,
                a = 0.88f
            )
            drawOutline(
                shader = shader,
                x = snap.titleCenterX - pillW * 0.5f,
                y = bannerY - 16f,
                width = pillW,
                height = 32f,
                borderThickness = 2f,
                r = 1.0f,
                g = 0.78f,
                b = 0.28f,
                a = 0.95f
            )
            bitmapFontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = restartBanner,
                centerX = snap.titleCenterX,
                centerY = bannerY,
                scale = 2,
                r = 1.0f,
                g = 0.84f,
                b = 0.36f,
                a = 1f,
                shadow = true
            )
        }
    }

    private fun renderSettingsMenu(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline) {
        settingsScreen.render(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            fontRenderer = bitmapFontRenderer,
            drawButtonFn = { button, fontScale ->
                drawWidgetButton(shader, pipeline, button, fontScale)
            },
            drawSliderTrackFn = { rect, fraction ->
                drawSettingsSliderBar(shader, pipeline, rect, fraction)
            },
            drawSolidQuadFn = { x, y, w, h, r, g, b, a ->
                drawQuad(shader, x, y, w, h, r, g, b, a)
            },
            drawRectOutlineFn = { x, y, w, h, thickness, r, g, b, a ->
                drawOutline(shader, x, y, w, h, thickness, r, g, b, a)
            }
        )
    }

    private fun renderWorldSelectMenu(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline) {
        worldSelectScreen.render(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            fontRenderer = bitmapFontRenderer,
            drawButtonFn = { button, fontScale ->
                drawWidgetButton(shader, pipeline, button, fontScale)
            },
            drawPanelFn = { panelRect ->
                drawMenuPanel(shader, panelRect)
            }
        )
    }

    private fun renderCreateWorldMenu(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline) {
        createWorldScreen.render(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            fontRenderer = bitmapFontRenderer,
            drawButtonFn = { button, fontScale ->
                drawWidgetButton(shader, pipeline, button, fontScale)
            },
            drawInputBoxFn = { rect, text, placeholder, isFocused, cursorPos ->
                drawTextInputBox(
                    shader = shader,
                    rect = rect,
                    text = text,
                    placeholder = placeholder,
                    isFocused = isFocused,
                    cursorPos = cursorPos,
                    fontScale = createWorldScreen.buttonFontScale
                )
            }
        )
    }

    private fun renderModsMenu(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline) {
        modsScreen.render(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            fontRenderer = bitmapFontRenderer,
            drawButtonFn = { button, fontScale ->
                drawWidgetButton(shader, pipeline, button, fontScale)
            },
            drawPanelFn = { panelRect ->
                drawMenuPanel(shader, panelRect)
            },
            drawQuadFn = { x, y, w, h, r, g, b, a ->
                drawQuad(shader, x, y, w, h, r, g, b, a)
            },
            drawOutlineFn = { x, y, w, h, thickness, r, g, b, a ->
                drawOutline(shader, x, y, w, h, thickness, r, g, b, a)
            },
            drawInputBoxFn = { rect, text, placeholder, isFocused, cursorPos ->
                drawTextInputBox(
                    shader = shader,
                    rect = rect,
                    text = text,
                    placeholder = placeholder,
                    isFocused = isFocused,
                    cursorPos = cursorPos,
                    fontScale = 2
                )
            },
            drawModIconFn = { modId, iconBytes, rect, desaturated, alpha ->
                drawModIcon(shader, modId, iconBytes, rect, desaturated, alpha)
            }
        )
    }

    private fun renderModConfigMenu(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline) {
        modConfigScreen.render(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            fontRenderer = bitmapFontRenderer,
            drawButtonFn = { button, fontScale ->
                drawWidgetButton(shader, pipeline, button, fontScale)
            },
            drawPanelFn = { panelRect ->
                drawMenuPanel(shader, panelRect)
            },
            drawSliderTrackFn = { rect, fraction ->
                drawSettingsSliderBar(shader, pipeline, rect, fraction)
            },
            drawInputBoxFn = { rect, text, placeholder, isFocused, cursorPos ->
                drawTextInputBox(
                    shader = shader,
                    rect = rect,
                    text = text,
                    placeholder = placeholder,
                    isFocused = isFocused,
                    cursorPos = cursorPos,
                    fontScale = 2
                )
            }
        )
    }

    private fun drawModIcon(
        shader: Shader,
        modId: String,
        iconBytes: ByteArray?,
        rect: RectF,
        desaturated: Boolean,
        alpha: Float
    ) {
        val handle = resolveModIconTextureHandle(modId, iconBytes)
        if (handle != 0) {
            drawTexturedSubQuad(
                shader = shader,
                textureHandle = handle,
                x = rect.left,
                y = rect.top,
                width = rect.width(),
                height = rect.height(),
                u1 = 0f, v1 = 0f, u2 = 1f, v2 = 1f,
                r = 1f, g = 1f, b = 1f, a = alpha,
                whiteOverlay = false,
                forceNearest = true,
                hslShiftH = 0f,
                hslShiftS = if (desaturated) -100f else 0f,
                hslShiftL = 0f
            )
        } else {
            val bg = if (desaturated) 0.22f else 0.16f
            drawQuad(shader, rect.left, rect.top, rect.width(), rect.height(), bg, if (desaturated) 0.22f else 0.26f, if (desaturated) 0.23f else 0.20f, alpha)
            drawOutline(shader, rect.left, rect.top, rect.width(), rect.height(), 1.5f, 0.45f, if (desaturated) 0.45f else 0.70f, if (desaturated) 0.45f else 0.52f, alpha)
            val letter = modId.firstOrNull()?.uppercase() ?: "M"
            bitmapFontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = letter,
                centerX = rect.centerX(),
                centerY = rect.centerY(),
                scale = 2,
                r = if (desaturated) 0.65f else 0.85f,
                g = if (desaturated) 0.65f else 0.98f,
                b = if (desaturated) 0.65f else 0.88f,
                a = alpha,
                shadow = true
            )
        }
    }

    private fun resolveModIconTextureHandle(modId: String, iconBytes: ByteArray?): Int {
        if (iconBytes == null || iconBytes.isEmpty()) return 0
        modIconTextureHandles[modId]?.let { return it }
        if (modIconFailedIds.contains(modId)) return 0

        val opts = android.graphics.BitmapFactory.Options().apply {
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = try {
            android.graphics.BitmapFactory.decodeByteArray(iconBytes, 0, iconBytes.size, opts)
        } catch (_: Throwable) {
            null
        }
        if (bmp == null) {
            modIconFailedIds.add(modId)
            return 0
        }

        val handle = graphicsBackend.createTexture()
        if (handle == 0) {
            bmp.recycle()
            return 0
        }
        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, handle)
        graphicsBackend.setTextureParameteri(
            GlConstants.GL_TEXTURE_2D,
            GlConstants.GL_TEXTURE_MIN_FILTER,
            GlConstants.GL_NEAREST
        )
        graphicsBackend.setTextureParameteri(
            GlConstants.GL_TEXTURE_2D,
            GlConstants.GL_TEXTURE_MAG_FILTER,
            GlConstants.GL_NEAREST
        )
        graphicsBackend.setTextureParameteri(
            GlConstants.GL_TEXTURE_2D,
            GlConstants.GL_TEXTURE_WRAP_S,
            GlConstants.GL_CLAMP_TO_EDGE
        )
        graphicsBackend.setTextureParameteri(
            GlConstants.GL_TEXTURE_2D,
            GlConstants.GL_TEXTURE_WRAP_T,
            GlConstants.GL_CLAMP_TO_EDGE
        )
        BitmapTextureHelper.uploadBitmap2D(graphicsBackend, bmp)
        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, 0)
        bmp.recycle()

        modIconTextureHandles[modId] = handle
        return handle
    }

    private fun renderPauseMenu(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline) {
        drawQuad(shader, 0f, 0f, screenWidth.toFloat(), screenHeight.toFloat(), 0.04f, 0.06f, 0.08f, 0.68f)
        pauseScreen.render(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            fontRenderer = bitmapFontRenderer,
            drawButtonFn = { button, fontScale ->
                drawWidgetButton(shader, pipeline, button, fontScale)
            }
        )
    }

    private fun renderWorldLoadingMenu(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline) {
        worldLoadingScreen.render(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            fontRenderer = bitmapFontRenderer,
            drawButtonFn = { button, fontScale ->
                drawWidgetButton(shader, pipeline, button, fontScale)
            },
            drawPanelFn = { panelRect ->
                drawMenuPanel(shader, panelRect)
            },
            drawQuadFn = { x, y, w, h, r, g, b, a ->
                drawQuad(shader, x, y, w, h, r, g, b, a)
            },
            drawOutlineFn = { x, y, w, h, thickness, r, g, b, a ->
                drawOutline(shader, x, y, w, h, thickness, r, g, b, a)
            }
        )
    }

    private fun renderSaveQuitMenu(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline) {
        saveQuitScreen.render(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            fontRenderer = bitmapFontRenderer,
            drawButtonFn = { button, fontScale ->
                drawWidgetButton(shader, pipeline, button, fontScale)
            },
            drawPanelFn = { panelRect ->
                drawMenuPanel(shader, panelRect)
            },
            drawQuadFn = { x, y, w, h, r, g, b, a ->
                drawQuad(shader, x, y, w, h, r, g, b, a)
            },
            drawOutlineFn = { x, y, w, h, thickness, r, g, b, a ->
                drawOutline(shader, x, y, w, h, thickness, r, g, b, a)
            }
        )
    }

    private fun renderInventoryOverlay(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline) {
        val invHandle = pipeline.getTextureHandle(TextureConstants.UI_GUI_INVENTORY)
        inventoryScreen.render(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            fontRenderer = bitmapFontRenderer,
            invTexHandle = invHandle,
            invLayout = uiLayout.inventory,
            resolveItemTexHandleFn = { itemId ->
                val texId = resolveItemTextureId(itemId)
                engine.sharedItemTextureCache.getOrResolve(texId) { id -> pipeline.getTextureHandle(id) }
            },
            drawQuadFn = { x, y, w, h, r, g, b, a ->
                drawQuad(shader, x, y, w, h, r, g, b, a)
            },
            drawOutlineFn = { x, y, w, h, thickness, r, g, b, a ->
                drawOutline(shader, x, y, w, h, thickness, r, g, b, a)
            },
            drawTexturedSubQuadFn = { texHandle, x, y, w, h, u1, v1, u2, v2, r, g, b, a ->
                drawTexturedSubQuad(
                    shader = shader,
                    textureHandle = texHandle,
                    x = x, y = y, width = w, height = h,
                    u1 = u1, v1 = v1, u2 = u2, v2 = v2,
                    r = r, g = g, b = b, a = a,
                    whiteOverlay = false,
                    forceNearest = true
                )
            },
            drawItemIconFn = { itemId, x, y, w, h ->
                drawItemIcon(shader, pipeline, itemId, x, y, w, h)
            }
        )
    }

    private fun drawMenuPanel(shader: Shader, rect: RectF) {
        if (rect.isEmpty) return
        drawQuad(shader, rect.left, rect.top, rect.width(), rect.height(), 0.05f, 0.07f, 0.08f, 0.88f)
        drawOutline(shader, rect.left, rect.top, rect.width(), rect.height(), 3f, 0.25f, 0.42f, 0.30f, 0.95f)
    }

    private fun drawTextInputBox(
        shader: Shader,
        rect: RectF,
        text: String,
        placeholder: String,
        isFocused: Boolean,
        cursorPos: Int,
        fontScale: Int
    ) {
        if (rect.isEmpty) return
        val safeScale = fontScale.coerceAtLeast(1)
        drawQuad(shader, rect.left, rect.top, rect.width(), rect.height(), 0.05f, 0.07f, 0.09f, 0.96f)

        val br: Float
        val bg: Float
        val bb: Float
        if (isFocused) {
            br = 0.48f; bg = 0.90f; bb = 0.56f
        } else {
            br = 0.36f; bg = 0.50f; bb = 0.41f
        }
        drawOutline(shader, rect.left, rect.top, rect.width(), rect.height(), 3f, br, bg, bb, 1f)

        val paddingX = 16f
        val maxTextW = (rect.width() - paddingX * 2f).coerceAtLeast(16f)
        val textH = bitmapFontRenderer.measureHeight(safeScale)
        val textY = rect.centerY() - textH * 0.5f
        val showBlinkCaret = isFocused && ((SystemClock.uptimeMillis() % 1000L) < 500L)
        val caretWidth = safeScale.toFloat().coerceAtLeast(2f)
        val caretHeight = textH + safeScale * 2f

        if (text.isEmpty()) {
            if (placeholder.isNotEmpty()) {
                bitmapFontRenderer.drawText(
                    shader = shader,
                    orthoMatrix = orthoMatrix,
                    quadVaoId = quadVaoId,
                    text = placeholder,
                    x = rect.left + paddingX,
                    y = textY,
                    scale = safeScale,
                    r = 0.55f, g = 0.62f, b = 0.58f, a = 1f,
                    shadow = true
                )
            }
            if (showBlinkCaret) {
                drawQuad(
                    shader = shader,
                    x = rect.left + paddingX,
                    y = rect.centerY() - caretHeight * 0.5f,
                    width = caretWidth,
                    height = caretHeight,
                    r = 0.85f, g = 1.0f, b = 0.88f, a = 1f
                )
            }
            return
        }

        val clampedCursor = cursorPos.coerceIn(0, text.length)
        var startIdx = 0
        while (startIdx < clampedCursor &&
            bitmapFontRenderer.measureWidth(text.substring(startIdx, clampedCursor), safeScale) > maxTextW - caretWidth - 4f
        ) {
            startIdx++
        }

        var endIdx = text.length
        while (endIdx > startIdx &&
            bitmapFontRenderer.measureWidth(text.substring(startIdx, endIdx), safeScale) > maxTextW
        ) {
            endIdx--
        }

        val visibleText = text.substring(startIdx, endIdx)
        if (visibleText.isNotEmpty()) {
            bitmapFontRenderer.drawText(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = visibleText,
                x = rect.left + paddingX,
                y = textY,
                scale = safeScale,
                r = 1f, g = 1f, b = 1f, a = 1f,
                shadow = true
            )
        }

        if (showBlinkCaret) {
            val safeBeforeEnd = clampedCursor.coerceIn(startIdx, endIdx)
            val beforeCursor = text.substring(startIdx, safeBeforeEnd)
            val caretOffset = if (beforeCursor.isEmpty()) {
                0f
            } else {
                bitmapFontRenderer.measureWidth(beforeCursor, safeScale) + safeScale.toFloat()
            }
            drawQuad(
                shader = shader,
                x = rect.left + paddingX + caretOffset,
                y = rect.centerY() - caretHeight * 0.5f,
                width = caretWidth,
                height = caretHeight,
                r = 0.85f, g = 1.0f, b = 0.88f, a = 1f
            )
        }
    }

    private fun renderInGameHud(
        shader: Shader,
        pipeline: com.nitrous.tessellate.core.ITexturePipeline,
        sceneMode: SceneMode
    ) {
        // 1. Crosshair in center
        drawCrosshair(shader, sceneMode)

        // 2. Multitouch directional D-pad and jump button
        if (sceneMode == SceneMode.WORLD) {
            drawDpad(shader, pipeline)
            drawJumpButton(shader, pipeline)
        }

        // 3. Hotbar Slots (Bottom Center)
        drawHotbar(shader, pipeline, sceneMode)

        // 4. Minimal Top-Right Utility Buttons (Menu & Regen)
        drawInGameButtons(shader, pipeline, sceneMode)

        // 5. F3-style Diagnostic HUD / Coordinates / RAM / NanoTime overlay (Top Left)
        // TDD-035.5b §5 & §8: hidden = zero work; UI redraw gated by uiFrequencyController
        val anyHudOverlayVisible = showDebugHud ||
            (showCoordinates && sceneMode == SceneMode.WORLD) ||
            showRamUsage ||
            (engine.worldScene.profiler.enabled && sceneMode == SceneMode.WORLD)
        if (!anyHudOverlayVisible) {
            lastHudSkippedBecauseHidden++
            return
        }
        val shouldRefreshUiNow = !engine.uiFrequencyController.enabled ||
            hudBitmapDirty ||
            engine.uiFrequencyController.shouldDrawUi(android.os.SystemClock.elapsedRealtime())
        if (shouldRefreshUiNow) {
            refreshThrottledHudTelemetry(sceneMode = sceneMode)
        }
        if (showDebugHud) {
            drawDiagnosticHud(shader, sceneMode)
        } else {
            var nextOverlayY = 16f
            if (showCoordinates && sceneMode == SceneMode.WORLD) {
                val coordText = cachedCoordText
                val boxW = (bitmapFontRenderer.measureWidth(coordText, 2) + 18f).coerceAtLeast(290f)
                drawQuad(shader, 16f, nextOverlayY, boxW, 36f, 0.05f, 0.07f, 0.10f, 0.72f)
                bitmapFontRenderer.drawText(
                    shader = shader,
                    orthoMatrix = orthoMatrix,
                    quadVaoId = quadVaoId,
                    text = coordText,
                    x = 24f,
                    y = nextOverlayY + 10f,
                    scale = 2,
                    r = 0.95f, g = 0.98f, b = 0.96f, a = 1f,
                    shadow = true
                )
                nextOverlayY += 42f
            }
            if (showRamUsage) {
                val ramText = cachedRamText
                val boxW = (bitmapFontRenderer.measureWidth(ramText, 2) + 18f).coerceAtLeast(220f)
                drawQuad(shader, 16f, nextOverlayY, boxW, 34f, 0.05f, 0.08f, 0.12f, 0.76f)
                bitmapFontRenderer.drawText(
                    shader = shader,
                    orthoMatrix = orthoMatrix,
                    quadVaoId = quadVaoId,
                    text = ramText,
                    x = 24f,
                    y = nextOverlayY + 9f,
                    scale = 2,
                    r = 0.52f, g = 0.96f, b = 0.82f, a = 1f,
                    shadow = true
                )
                nextOverlayY += 40f
            }
            if (engine.worldScene.profiler.enabled && sceneMode == SceneMode.WORLD) {
                val nanoText = cachedProfilerText
                val boxW = (bitmapFontRenderer.measureWidth(nanoText, 2) + 18f).coerceAtLeast(300f)
                drawQuad(shader, 16f, nextOverlayY, boxW, 34f, 0.05f, 0.08f, 0.12f, 0.78f)
                bitmapFontRenderer.drawText(
                    shader = shader,
                    orthoMatrix = orthoMatrix,
                    quadVaoId = quadVaoId,
                    text = nanoText,
                    x = 24f,
                    y = nextOverlayY + 9f,
                    scale = 2,
                    r = 0.48f, g = 0.92f, b = 1.0f, a = 1f,
                    shadow = true
                )
            }
        }
    }

    private fun renderModAlertToasts(shader: Shader) {
        val activeAlerts = engine.modAlertManager.getActiveAlerts()
        if (activeAlerts.isEmpty()) return

        val screenW = screenWidth.toFloat().coerceAtLeast(1f)
        val scale = 2
        val lineH = bitmapFontRenderer.measureHeight(scale)
        var toastY = 18f
        val maxBoxW = (screenW * 0.56f).coerceIn(280f, 760f)

        for (alert in activeAlerts.take(5)) {
            val label = "[${alert.modName}] ${alert.message}"
            val textW = bitmapFontRenderer.measureWidth(label, scale)
            val boxW = (textW + 28f).coerceAtMost(maxBoxW).coerceAtLeast(240f)
            val boxH = (lineH + 16f).coerceAtLeast(34f)
            val boxX = (screenW - boxW) * 0.5f

            drawQuad(shader, boxX, toastY, boxW, boxH, 0.08f, 0.12f, 0.16f, 0.88f)
            drawOutline(shader, boxX, toastY, boxW, boxH, 2f, 0.42f, 0.86f, 0.96f, 0.95f)
            bitmapFontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = trimToastTextToWidth(label, boxW - 20f, scale),
                centerX = boxX + boxW * 0.5f,
                centerY = toastY + boxH * 0.5f,
                scale = scale,
                r = 0.95f, g = 0.98f, b = 1.0f, a = 1f,
                shadow = true
            )
            toastY += boxH + 8f
        }
    }

    private fun trimToastTextToWidth(text: String, maxWidthPx: Float, scale: Int): String {
        if (bitmapFontRenderer.measureWidth(text, scale) <= maxWidthPx) return text
        val suffix = "..."
        val suffixW = bitmapFontRenderer.measureWidth(suffix, scale)
        var end = text.length
        while (end > 0 && bitmapFontRenderer.measureWidth(text.substring(0, end), scale) + suffixW > maxWidthPx) {
            end--
        }
        return if (end <= 0) suffix else text.substring(0, end) + suffix
    }

    private fun drawWidgetButton(
        shader: Shader,
        pipeline: com.nitrous.tessellate.core.ITexturePipeline,
        button: UiButton,
        fontScale: Int
    ) {
        if (button.rect.isEmpty) return
        val widgetsHandle = pipeline.getTextureHandle(TextureConstants.UI_GUI_WIDGETS)
        val btnLayout = uiLayout.buttons
        val uv = when (button.visualState) {
            UiButtonState.DISABLED -> btnLayout.disabled
            UiButtonState.HOVERED -> btnLayout.hovered
            UiButtonState.NORMAL -> btnLayout.normal
        }

        if (widgetsHandle != 0) {
            val borderPx = (button.rect.height() * 0.14f).coerceIn(4f, 10f)
            drawNineSliceTexturedQuad(
                shader = shader,
                textureHandle = widgetsHandle,
                rect = button.rect,
                uv = uv,
                sliceU = btnLayout.sliceU,
                sliceV = btnLayout.sliceV,
                borderPx = borderPx
            )
        } else {
            val r: Float
            val g: Float
            val b: Float
            when (button.visualState) {
                UiButtonState.DISABLED -> { r = 0.06f; g = 0.10f; b = 0.07f }
                UiButtonState.HOVERED -> { r = 0.18f; g = 0.42f; b = 0.24f }
                UiButtonState.NORMAL -> { r = 0.13f; g = 0.28f; b = 0.17f }
            }
            drawQuad(shader, button.rect.left, button.rect.top, button.rect.width(), button.rect.height(), r, g, b, 0.96f)
            drawOutline(shader, button.rect.left, button.rect.top, button.rect.width(), button.rect.height(), 2f, 0.4f, 0.7f, 0.45f, 1f)
        }

        if (button.isSelected && button.enabled) {
            drawOutline(shader, button.rect.left, button.rect.top, button.rect.width(), button.rect.height(), 3f, 0.52f, 0.92f, 0.58f, 1f)
        }

        val tr: Float
        val tg: Float
        val tb: Float
        when (button.visualState) {
            UiButtonState.DISABLED -> { tr = 0.55f; tg = 0.58f; tb = 0.55f }
            UiButtonState.HOVERED -> { tr = 0.95f; tg = 1.0f; tb = 0.90f }
            UiButtonState.NORMAL -> { tr = 1.0f; tg = 1.0f; tb = 1.0f }
        }

        bitmapFontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = button.label,
            centerX = button.rect.centerX(),
            centerY = button.rect.centerY(),
            scale = fontScale.coerceAtLeast(1),
            r = tr,
            g = tg,
            b = tb,
            a = 1f,
            shadow = true
        )
    }

    private fun drawSettingsSliderBar(
        shader: Shader,
        pipeline: com.nitrous.tessellate.core.ITexturePipeline,
        rect: RectF,
        fraction: Float
    ) {
        if (rect.isEmpty) return
        val widgetsHandle = pipeline.getTextureHandle(TextureConstants.UI_GUI_WIDGETS)
        val btnLayout = uiLayout.buttons

        if (widgetsHandle != 0) {
            val borderPx = (rect.height() * 0.14f).coerceIn(4f, 10f)
            drawNineSliceTexturedQuad(
                shader = shader,
                textureHandle = widgetsHandle,
                rect = rect,
                uv = btnLayout.disabled,
                sliceU = btnLayout.sliceU,
                sliceV = btnLayout.sliceV,
                borderPx = borderPx
            )
        } else {
            drawQuad(shader, rect.left, rect.top, rect.width(), rect.height(), 0.08f, 0.12f, 0.10f, 0.95f)
        }

        // Visual slider fill indicator inside track
        val innerPad = 6f
        val maxFillW = (rect.width() - innerPad * 2f).coerceAtLeast(0f)
        val fillW = maxFillW * fraction.coerceIn(0f, 1f)
        if (fillW > 0f) {
            drawQuad(
                shader = shader,
                x = rect.left + innerPad,
                y = rect.top + innerPad,
                width = fillW,
                height = (rect.height() - innerPad * 2f).coerceAtLeast(4f),
                r = 0.24f, g = 0.56f, b = 0.34f, a = 0.72f
            )
        }
    }

    private fun drawInGameButtons(
        shader: Shader,
        pipeline: com.nitrous.tessellate.core.ITexturePipeline,
        sceneMode: SceneMode
    ) {
        val widgetsHandle = pipeline.getTextureHandle(TextureConstants.UI_GUI_WIDGETS)
        val btnLayout = uiLayout.buttons

        if (sceneMode == SceneMode.WORLD && !btnRegenRect.isEmpty) {
            val regenUv = if (isRegenHudHovered) btnLayout.hovered else btnLayout.normal
            drawSmallBarButton(shader, widgetsHandle, btnRegenRect, regenUv, btnLayout, "REGEN")
        }
        if (!btnMenuRect.isEmpty) {
            val menuUv = if (isMenuHudHovered) btnLayout.hovered else btnLayout.normal
            drawSmallBarButton(shader, widgetsHandle, btnMenuRect, menuUv, btnLayout, "MENU")
        }
    }

    private fun drawSmallBarButton(
        shader: Shader,
        widgetsHandle: Int,
        rect: RectF,
        uv: UiUvRect,
        btnLayout: ButtonUiLayout,
        label: String
    ) {
        if (widgetsHandle != 0) {
            drawNineSliceTexturedQuad(
                shader = shader,
                textureHandle = widgetsHandle,
                rect = rect,
                uv = uv,
                sliceU = btnLayout.sliceU,
                sliceV = btnLayout.sliceV,
                borderPx = 6f
            )
        } else {
            drawQuad(shader, rect.left, rect.top, rect.width(), rect.height(), 0.15f, 0.28f, 0.18f, 0.9f)
        }
        bitmapFontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = label,
            centerX = rect.centerX(),
            centerY = rect.centerY(),
            scale = 2,
            r = 1f, g = 1f, b = 1f, a = 1f,
            shadow = true
        )
    }

    private fun drawDpad(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline) {
        val rect = engine.touchController.dpadRect
        val tc = engine.touchController

        // 1. D-pad Base: Permanent black control silhouettes
        val baseHandle = pipeline.getTextureHandle(TextureConstants.PROTO_BASE_CONTR)
        drawTexturedQuad(
            shader = shader,
            textureHandle = baseHandle,
            x = rect.left,
            y = rect.top,
            width = rect.width(),
            height = rect.height(),
            r = 0.05f, g = 0.05f, b = 0.08f, a = 0.85f,
            whiteOverlay = false
        )

        if (tc.isUpPressed) {
            drawTexturedQuad(
                shader, pipeline.getTextureHandle(TextureConstants.PROTO_CONTR_UP),
                rect.left, rect.top, rect.width(), rect.height(), 1f, 1f, 1f, 1f, whiteOverlay = true
            )
        }
        if (tc.isDownPressed) {
            drawTexturedQuad(
                shader, pipeline.getTextureHandle(TextureConstants.PROTO_CONTR_DOWN),
                rect.left, rect.top, rect.width(), rect.height(), 1f, 1f, 1f, 1f, whiteOverlay = true
            )
        }
        if (tc.isLeftPressed) {
            drawTexturedQuad(
                shader, pipeline.getTextureHandle(TextureConstants.PROTO_CONTR_LEFT),
                rect.left, rect.top, rect.width(), rect.height(), 1f, 1f, 1f, 1f, whiteOverlay = true
            )
        }
        if (tc.isRightPressed) {
            drawTexturedQuad(
                shader, pipeline.getTextureHandle(TextureConstants.PROTO_CONTR_RIGHT),
                rect.left, rect.top, rect.width(), rect.height(), 1f, 1f, 1f, 1f, whiteOverlay = true
            )
        }
        if (tc.isCrouchPressed || engine.worldScene.player.isCrouching) {
            drawTexturedQuad(
                shader, pipeline.getTextureHandle(TextureConstants.PROTO_CONTR_CROUCH),
                rect.left, rect.top, rect.width(), rect.height(), 1f, 1f, 1f, 1f, whiteOverlay = true
            )
        }
    }

    private fun drawJumpButton(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline) {
        if (jumpButtonRect.isEmpty) return
        val jumpHandle = pipeline.getTextureHandle(TextureConstants.PROTO_CONTR_JUMP)
        val pressed = activeJumpPointers.isNotEmpty()
        val tint = if (pressed) 0.72f else 1f
        val alpha = if (pressed) 0.98f else 0.85f
        drawTexturedQuad(
            shader = shader,
            textureHandle = jumpHandle,
            x = jumpButtonRect.left,
            y = jumpButtonRect.top,
            width = jumpButtonRect.width(),
            height = jumpButtonRect.height(),
            r = tint, g = tint, b = tint, a = alpha,
            whiteOverlay = false
        )
    }

    private fun drawCrosshair(shader: Shader, sceneMode: SceneMode) {
        val cx = screenWidth / 2f
        val cy = screenHeight / 2f
        val size = 16f
        val thickness = 3f

        val hasTarget = sceneMode == SceneMode.WORLD && engine.worldScene.currentTargetHit != null
        val r = if (hasTarget) 0.2f else 1.0f
        val g = 1.0f
        val b = if (hasTarget) 0.4f else 1.0f

        drawQuad(shader, cx - size, cy - thickness / 2f, size * 2f, thickness, r, g, b, 0.85f)
        drawQuad(shader, cx - thickness / 2f, cy - size, thickness, size * 2f, r, g, b, 0.85f)
        drawQuad(shader, cx - 2f, cy - 2f, 4f, 4f, 1f, 0.85f, 0.2f, 0.95f)

        if (sceneMode == SceneMode.WORLD && engine.worldScene.isMining) {
            val progress = engine.worldScene.miningProgress.coerceIn(0f, 1f)
            val barW = 56f
            val barH = 7f
            val barX = cx - barW / 2f
            val barY = cy + size + 8f

            drawQuad(shader, barX, barY, barW, barH, 0.08f, 0.1f, 0.15f, 0.85f)
            drawOutline(shader, barX, barY, barW, barH, 1.5f, 0.8f, 0.85f, 0.95f, 0.9f)
            val fillW = barW * progress
            if (fillW > 0f) {
                drawQuad(shader, barX, barY, fillW, barH, 1.0f, 0.72f, 0.18f, 0.95f)
            }
        }
    }

    private fun drawHotbar(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline, sceneMode: SceneMode) {
        if (sceneMode == SceneMode.WORLD) {
            drawWorldHotbar(shader, pipeline)
        } else {
            drawShowcaseHotbar(shader, pipeline)
        }
    }

    private fun drawWorldHotbar(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline) {
        val snapshot = worldHotbarSnapshot
        val slots = snapshot.slots
        val bounds = snapshot.bounds
        val scale = snapshot.scale
        if (bounds.isEmpty || slots.isEmpty()) return

        val widgetsHandle = pipeline.getTextureHandle(TextureConstants.UI_GUI_WIDGETS)
        val hotbarLayout = uiLayout.hotbar

        // 1. 9-slice scaled hotbar background from UI_gui_widgets.png using data-driven UVs
        if (widgetsHandle != 0) {
            drawNineSliceTexturedQuad(
                shader = shader,
                textureHandle = widgetsHandle,
                rect = bounds,
                uv = hotbarLayout.background,
                sliceU = hotbarLayout.sliceU,
                sliceV = hotbarLayout.sliceV,
                borderPx = 3f * scale
            )
        } else {
            drawQuad(
                shader, bounds.left, bounds.top,
                bounds.width(), bounds.height(),
                0.08f, 0.16f, 0.10f, 0.85f
            )
        }

        // 2. Item icons and bottom-right integer-scaled BitmapFontRenderer stack counts
        val inventory = engine.worldScene.player.inventory
        val iconInset = 2f * scale
        val digitScale = (scale * 0.55f).roundToInt().coerceAtLeast(2)

        for (i in 0 until minOf(slots.size, inventory.size)) {
            val stack = inventory.getSlot(i) ?: continue
            if (stack.count <= 0) continue

            val slotRect = slots[i]
            drawItemIcon(
                shader = shader,
                pipeline = pipeline,
                itemId = stack.itemId,
                x = slotRect.left + iconInset,
                y = slotRect.top + iconInset,
                width = (slotRect.width() - iconInset * 2f).coerceAtLeast(1f),
                height = (slotRect.height() - iconInset * 2f).coerceAtLeast(1f)
            )

            if (stack.count > 1) {
                val countStr = if (stack.count in stackCountStrings.indices) {
                    stackCountStrings[stack.count]
                } else {
                    stack.count.toString()
                }
                bitmapFontRenderer.drawTextRightAligned(
                    shader = shader,
                    orthoMatrix = orthoMatrix,
                    quadVaoId = quadVaoId,
                    text = countStr,
                    rightX = slotRect.right - 2f * scale,
                    bottomY = slotRect.bottom - 1.5f * scale,
                    scale = digitScale,
                    r = 1f, g = 1f, b = 1f, a = 1f,
                    shadow = true
                )
            }
        }

        // 3. Green selection highlight over active hotbar slot
        val selSlot = inventory.selectedSlot
        if (selSlot in slots.indices) {
            val selRect = slots[selSlot]
            val selExpand = 2f * scale
            if (widgetsHandle != 0) {
                val selUv = hotbarLayout.selection
                drawTexturedSubQuad(
                    shader = shader,
                    textureHandle = widgetsHandle,
                    x = selRect.left - selExpand,
                    y = selRect.top - selExpand,
                    width = selRect.width() + selExpand * 2f,
                    height = selRect.height() + selExpand * 2f,
                    u1 = selUv.u1, v1 = selUv.v1, u2 = selUv.u2, v2 = selUv.v2,
                    r = 1f, g = 1f, b = 1f, a = 1f,
                    whiteOverlay = false,
                    forceNearest = true
                )
            } else {
                drawOutline(
                    shader, selRect.left, selRect.top, selRect.width(), selRect.height(),
                    3.5f, 0.35f, 0.9f, 0.3f, 0.95f
                )
            }
        }
    }

    private fun drawShowcaseHotbar(shader: Shader, pipeline: com.nitrous.tessellate.core.ITexturePipeline) {
        val slots = showcaseHotbarSnapshot.slots
        val count = minOf(slots.size, showcaseTextureIds.size)
        for (i in 0 until count) {
            val rect = slots[i]
            val isSelected = (i == selectedShowcaseIndex)
            val textureId = showcaseTextureIds[i]

            val bgAlpha = if (isSelected) 0.9f else 0.55f
            drawQuad(shader, rect.left, rect.top, rect.width(), rect.height(), 0.12f, 0.15f, 0.22f, bgAlpha)

            val borderWidth = if (isSelected) 3.5f else 1.5f
            val r = if (isSelected) 1f else 0.35f
            val g = if (isSelected) 0.84f else 0.45f
            val b = if (isSelected) 0.1f else 0.65f
            drawOutline(shader, rect.left, rect.top, rect.width(), rect.height(), borderWidth, r, g, b, 0.95f)

            val padding = 8f
            val texHandle = pipeline.getTextureHandle(textureId)
            drawTexturedQuad(
                shader = shader,
                textureHandle = texHandle,
                x = rect.left + padding,
                y = rect.top + padding,
                width = rect.width() - padding * 2,
                height = rect.height() - padding * 2,
                r = 1f, g = 1f, b = 1f, a = 1f,
                whiteOverlay = false
            )
        }
    }

    data class ItemIconLayer(
        val textureId: String,
        val hslShiftH: Float = 0f,
        val hslShiftS: Float = 0f,
        val hslShiftL: Float = 0f
    )

    internal fun resolveItemTextureId(itemId: String): String {
        val item = ItemRegistry.get(itemId)
        if (item != null && item.itemType == ItemType.TOOL) {
            val baseTex = item.textures?.base
            return if (!baseTex.isNullOrEmpty()) baseTex else TextureConstants.TOOL_STICK
        }
        val block = item?.associatedBlock
        return if (block != null && block.topTexture.isNotEmpty()) {
            block.topTexture
        } else {
            TextureConstants.PROTO_DEBUG_BUG
        }
    }

    internal fun resolveItemIconLayers(itemId: String): List<ItemIconLayer> {
        val item = ItemRegistry.get(itemId)
        if (item != null && item.itemType == ItemType.TOOL) {
            val baseTex = item.textures?.base?.takeIf { it.isNotEmpty() } ?: TextureConstants.TOOL_STICK
            val headTex = item.textures?.head?.takeIf { it.isNotEmpty() } ?: TextureConstants.TOOL_PICKAXE_HEAD
            val mat = item.material
            val h = mat?.hueShift?.toFloat() ?: 0f
            val s = mat?.saturationShift?.toFloat() ?: 0f
            val l = mat?.lightnessShift?.toFloat() ?: 0f
            return listOf(
                ItemIconLayer(textureId = baseTex, hslShiftH = 0f, hslShiftS = 0f, hslShiftL = 0f),
                ItemIconLayer(textureId = headTex, hslShiftH = h, hslShiftS = s, hslShiftL = l)
            )
        }
        return listOf(ItemIconLayer(textureId = resolveItemTextureId(itemId)))
    }

    internal fun emitItemIconToBatcher(
        batcher: UiBatchRenderer,
        resolveHandle: (String) -> Int,
        itemId: String,
        x: Float,
        y: Float,
        width: Float,
        height: Float
    ) {
        val item = ItemRegistry.get(itemId)
        if (item != null && item.itemType == ItemType.TOOL) {
            val baseTex = item.textures?.base?.takeIf { it.isNotEmpty() } ?: TextureConstants.TOOL_STICK
            val headTex = item.textures?.head?.takeIf { it.isNotEmpty() } ?: TextureConstants.TOOL_PICKAXE_HEAD
            val mat = item.material
            val h = mat?.hueShift?.toFloat() ?: 0f
            val s = mat?.saturationShift?.toFloat() ?: 0f
            val l = mat?.lightnessShift?.toFloat() ?: 0f

            batcher.pushTexturedQuad(
                textureHandle = resolveHandle(baseTex),
                x = x, y = y, width = width, height = height,
                u1 = 0f, v1 = 0f, u2 = 1f, v2 = 1f,
                r = 1f, g = 1f, b = 1f, a = 1f,
                whiteOverlay = false, forceNearest = true,
                hslShiftX = 0f, hslShiftY = 0f, hslShiftZ = 0f
            )
            batcher.pushTexturedQuad(
                textureHandle = resolveHandle(headTex),
                x = x, y = y, width = width, height = height,
                u1 = 0f, v1 = 0f, u2 = 1f, v2 = 1f,
                r = 1f, g = 1f, b = 1f, a = 1f,
                whiteOverlay = false, forceNearest = true,
                hslShiftX = h, hslShiftY = s, hslShiftZ = l
            )
        } else {
            val block = item?.associatedBlock
            val texId = if (block != null && block.topTexture.isNotEmpty()) {
                block.topTexture
            } else {
                TextureConstants.PROTO_DEBUG_BUG
            }
            batcher.pushTexturedQuad(
                textureHandle = resolveHandle(texId),
                x = x, y = y, width = width, height = height,
                u1 = 0f, v1 = 0f, u2 = 1f, v2 = 1f,
                r = 1f, g = 1f, b = 1f, a = 1f,
                whiteOverlay = false, forceNearest = true,
                hslShiftX = 0f, hslShiftY = 0f, hslShiftZ = 0f
            )
        }
    }

    private fun drawItemIcon(
        shader: Shader,
        pipeline: com.nitrous.tessellate.core.ITexturePipeline,
        itemId: String,
        x: Float,
        y: Float,
        width: Float,
        height: Float
    ) {
        val item = ItemRegistry.get(itemId)
        if (item != null && item.itemType == ItemType.TOOL) {
            val baseTex = item.textures?.base?.takeIf { it.isNotEmpty() } ?: TextureConstants.TOOL_STICK
            val headTex = item.textures?.head?.takeIf { it.isNotEmpty() } ?: TextureConstants.TOOL_PICKAXE_HEAD
            val mat = item.material
            val h = mat?.hueShift?.toFloat() ?: 0f
            val s = mat?.saturationShift?.toFloat() ?: 0f
            val l = mat?.lightnessShift?.toFloat() ?: 0f

            drawTexturedSubQuad(
                shader = shader,
                textureHandle = engine.sharedItemTextureCache.getOrResolve(baseTex) { id -> pipeline.getTextureHandle(id) },
                x = x, y = y, width = width, height = height,
                u1 = 0f, v1 = 0f, u2 = 1f, v2 = 1f,
                r = 1f, g = 1f, b = 1f, a = 1f,
                whiteOverlay = false, forceNearest = true,
                hslShiftH = 0f, hslShiftS = 0f, hslShiftL = 0f
            )
            drawTexturedSubQuad(
                shader = shader,
                textureHandle = engine.sharedItemTextureCache.getOrResolve(headTex) { id -> pipeline.getTextureHandle(id) },
                x = x, y = y, width = width, height = height,
                u1 = 0f, v1 = 0f, u2 = 1f, v2 = 1f,
                r = 1f, g = 1f, b = 1f, a = 1f,
                whiteOverlay = false, forceNearest = true,
                hslShiftH = h, hslShiftS = s, hslShiftL = l
            )
        } else {
            val block = item?.associatedBlock
            val texId = if (block != null && block.topTexture.isNotEmpty()) {
                block.topTexture
            } else {
                TextureConstants.PROTO_DEBUG_BUG
            }
            drawTexturedSubQuad(
                shader = shader,
                textureHandle = engine.sharedItemTextureCache.getOrResolve(texId) { id -> pipeline.getTextureHandle(id) },
                x = x, y = y, width = width, height = height,
                u1 = 0f, v1 = 0f, u2 = 1f, v2 = 1f,
                r = 1f, g = 1f, b = 1f, a = 1f,
                whiteOverlay = false, forceNearest = true,
                hslShiftH = 0f, hslShiftS = 0f, hslShiftL = 0f
            )
        }
    }

    /**
     * Renders a 9-slice scaled quad from [textureHandle] preserving crisp unstretched corners
     * and tiled/stretched edges + center using UV coordinates from [uiLayout].
     */
    private fun drawNineSliceTexturedQuad(
        shader: Shader,
        textureHandle: Int,
        rect: RectF,
        uv: UiUvRect,
        sliceU: Float,
        sliceV: Float,
        borderPx: Float
    ) {
        if (rect.width() <= 0f || rect.height() <= 0f) return
        val bx = borderPx.coerceAtMost(rect.width() * 0.45f)
        val by = borderPx.coerceAtMost(rect.height() * 0.45f)
        val su = sliceU.coerceAtMost((uv.u2 - uv.u1) * 0.45f)
        val sv = sliceV.coerceAtMost((uv.v2 - uv.v1) * 0.45f)

        val xs = nineSliceXs
        xs[0] = rect.left; xs[1] = rect.left + bx; xs[2] = rect.right - bx; xs[3] = rect.right
        val ys = nineSliceYs
        ys[0] = rect.top; ys[1] = rect.top + by; ys[2] = rect.bottom - by; ys[3] = rect.bottom
        val us = nineSliceUs
        us[0] = uv.u1; us[1] = uv.u1 + su; us[2] = uv.u2 - su; us[3] = uv.u2
        val vs = nineSliceVs
        vs[0] = uv.v1; vs[1] = uv.v1 + sv; vs[2] = uv.v2 - sv; vs[3] = uv.v2

        for (row in 0 until 3) {
            val h = ys[row + 1] - ys[row]
            if (h <= 0f) continue
            for (col in 0 until 3) {
                val w = xs[col + 1] - xs[col]
                if (w <= 0f) continue
                drawTexturedSubQuad(
                    shader = shader,
                    textureHandle = textureHandle,
                    x = xs[col],
                    y = ys[row],
                    width = w,
                    height = h,
                    u1 = us[col],
                    v1 = vs[row],
                    u2 = us[col + 1],
                    v2 = vs[row + 1],
                    r = 1f, g = 1f, b = 1f, a = 1f,
                    whiteOverlay = false,
                    forceNearest = true
                )
            }
        }
    }

    private fun drawDiagnosticHud(shader: Shader, sceneMode: SceneMode) {
        if (hudBitmapDirty) {
            hudBitmapDirty = false
            updateHudBitmap(sceneMode)
        }

        if (hudTextureHandle != 0) {
            val scaleFactor = uiScale.coerceIn(0.75f, 1.25f)
            val rightLimit = when {
                !btnRegenRect.isEmpty -> btnRegenRect.left - 16f
                !btnMenuRect.isEmpty -> btnMenuRect.left - 16f
                else -> screenWidth - 16f
            }
            val maxDrawW = (rightLimit - 16f).coerceAtLeast(220f)
            val desiredW = hudWidth.toFloat() * scaleFactor
            val drawW = minOf(desiredW, maxDrawW)
            val drawH = hudHeight.toFloat() * (drawW / hudWidth.toFloat())
            hudDrawRect.set(16f, 16f, 16f + drawW, 16f + drawH)
            drawTexturedQuad(
                shader = shader,
                textureHandle = hudTextureHandle,
                x = 16f,
                y = 16f,
                width = drawW,
                height = drawH,
                r = 1f, g = 1f, b = 1f, a = 1f,
                whiteOverlay = false
            )
        }
    }

    /**
     * Strict pass-through touch handler for the F3 Debug HUD (TDD-035.9 §6).
     * Returns `true` ONLY when a line explicitly declares `isInteractive = true` with an action
     * and the touch falls inside that line's rendered bounds. All other HUD areas pass straight
     * through to the world/camera/controls underneath.
     */
    fun handleDebugHudTouch(x: Float, y: Float): Boolean {
        if (!showDebugHud || hudInteractiveTargets.isEmpty()) return false
        for (i in 0 until hudInteractiveTargets.size) {
            val target = hudInteractiveTargets[i]
            if (target.rect.contains(x, y)) {
                target.onInteract.invoke()
                return true
            }
        }
        return false
    }

    /**
     * MUST only be called from the active GLThread (inside [initHudTexture] or [drawDiagnosticHud]).
     */
    internal fun updateHudBitmap(sceneMode: SceneMode) {
        val bmp = hudBitmap ?: return
        if (bmp.isRecycled) return
        val canvas = hudCanvas ?: return
        if (hudTextureHandle == 0) return

        // TDD-035.5b §5: F3-style line-oriented two-column HUD — NO rounded box!
        canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        hudTickDirty = false
        hudFrameDirty = false

        hudLeftBase.clear()
        hudRightBase.clear()

        if (sceneMode == SceneMode.WORLD) {
            val p = engine.worldScene.player
            val world = engine.worldScene.world
            val diag = engine.collectDebugDiagnosticsSnapshot()
            val session = engine.worldScene.currentSession
            val header = if (session != null) {
                "TESSELLATE ${session.gamemode.displayName}/${session.worldType.displayName}"
            } else {
                "TESSELLATE"
            }
            hudLeftBase.add(HudLine("header", header, HudColumn.LEFT, colorArgb = HudLine.LABEL_COLOR, isPixelLabel = true))
            hudLeftBase.add(
                HudLine(
                    id = "fps",
                    text = cachedDebugFpsText,
                    column = HudColumn.LEFT,
                    colorArgb = HudLine.colorForFps(currentFps),
                    cadence = HudRefreshCadence.FRAME_UI_HZ
                )
            )
            // F3 field key:
            //   TPS = simulation ticks/sec (target 20)
            //   T   = totalSimulationTicks executed since world start/reset
            //   M   = mesher queuedCount / inFlightCount (dirty jobs waiting / jobs active or awaiting GL upload)
            val tpsText = numberFormatCache.updateTps(diag.simulation.currentTps)
            val totalTicks = diag.simulation.totalSimulationTicks
            val mesherQueued = diag.mesher.queuedCount
            val mesherInFlight = diag.mesher.inFlightCount
            if (tpsText != lastTmTpsText || totalTicks != lastTmTotalTicks ||
                mesherQueued != lastTmMesherQueued || mesherInFlight != lastTmMesherInFlight
            ) {
                lastTmTpsText = tpsText
                lastTmTotalTicks = totalTicks
                lastTmMesherQueued = mesherQueued
                lastTmMesherInFlight = mesherInFlight
                telemetrySb.setLength(0)
                telemetrySb.append(tpsText).append("  T:").append(totalTicks)
                    .append(" M:").append(mesherQueued).append('/').append(mesherInFlight)
                cachedTmCompoundText = telemetrySb.toString()
                hudStringCacheMisses++
            } else {
                hudStringCacheHits++
            }
            hudLeftBase.add(HudLine(id = "tm_compound", text = cachedTmCompoundText, column = HudColumn.LEFT))
            if (showCoordinates) {
                hudLeftBase.add(HudLine("xyz", cachedDebugPosText, HudColumn.LEFT))
                hudLeftBase.add(
                    HudLine(
                        id = "facing",
                        text = numberFormatCache.updateFacing(p.yaw, p.pitch),
                        column = HudColumn.LEFT
                    )
                )
            }
            hudLeftBase.add(HudLine("hand", cachedDebugHandText, HudColumn.LEFT, colorArgb = 0xFF64F0A0.toInt()))
            if (showRamUsage) {
                hudLeftBase.add(HudLine("ram", cachedRamText, HudColumn.LEFT, colorArgb = 0xFF82F5D2.toInt()))
            }
            if (engine.worldScene.profiler.enabled) {
                hudLeftBase.add(HudLine("profiler", cachedProfilerText, HudColumn.LEFT, colorArgb = 0xFF78E1FF.toInt()))
            }

            // Right column: target, chunks, entities, lighting, audio, UI/GUI Hz
            val hit = engine.worldScene.currentTargetHit
            hudRightBase.add(
                HudLine(
                    id = "target",
                    text = cachedDebugTargetText,
                    column = HudColumn.RIGHT,
                    colorArgb = if (hit != null) 0xFFFFDC50.toInt() else 0xFFA0AABE.toInt()
                )
            )
            // F3 field key:
            //   Ch = loaded 16x16x16 chunk cubes in memory across all 40 vertical layers (cy -8..31), incl. empty air
            //   E  = active non-removed entities in loaded chunks
            //   L  = pending Lazyprop voxel light propagation nodes in LightEngine queue
            //   activePath = EAGER (<=1.5ms/tick) or LAZYPROP (fallback after 3 consecutive ticks >1.5ms)
            val chCount = diag.world.loadedChunkCount
            val eCount = diag.world.activeEntityCount
            val lCount = diag.lighting.queueSize
            val lPath = diag.lighting.activePath.name
            if (chCount != lastChLoaded || eCount != lastChEntities || lCount != lastChLightQueue || lPath != lastChLightPath) {
                lastChLoaded = chCount
                lastChEntities = eCount
                lastChLightQueue = lCount
                lastChLightPath = lPath
                telemetrySb.setLength(0)
                telemetrySb.append("Ch:").append(chCount)
                    .append(" E:").append(eCount)
                    .append(" L:").append(lCount)
                    .append(' ').append(lPath)
                cachedChEntitiesText = telemetrySb.toString()
                hudStringCacheMisses++
            } else {
                hudStringCacheHits++
            }
            hudRightBase.add(HudLine(id = "chunks_entities", text = cachedChEntitiesText, column = HudColumn.RIGHT))
            // V = active audio voices / configured budget; ATC = audibility culling (on/off)
            val voices = diag.audio.activeVoiceCount
            val voiceBudget = diag.audio.voiceBudget
            val atc = diag.audio.atcEnabled
            if (voices != lastAudioVoices || voiceBudget != lastAudioBudget || atc != lastAudioAtc) {
                lastAudioVoices = voices
                lastAudioBudget = voiceBudget
                lastAudioAtc = atc
                telemetrySb.setLength(0)
                telemetrySb.append("V:").append(voices).append('/').append(voiceBudget)
                    .append(" ATC:").append(if (atc) "on" else "off")
                cachedAudioSummaryText = telemetrySb.toString()
                hudStringCacheMisses++
            } else {
                hudStringCacheHits++
            }
            hudRightBase.add(HudLine(id = "audio_summary", text = cachedAudioSummaryText, column = HudColumn.RIGHT))
            // UI / GUI = decoupled HUD and menu/screen refresh rate caps in Hz (max = uncapped)
            val uiHz = diag.uiFrequency.uiTargetHz
            val guiHz = diag.uiFrequency.guiTargetHz
            if (uiHz != lastUiHz || guiHz != lastGuiHz) {
                lastUiHz = uiHz
                lastGuiHz = guiHz
                telemetrySb.setLength(0)
                telemetrySb.append("UI:")
                if (uiHz == 0) telemetrySb.append("max") else telemetrySb.append(uiHz)
                telemetrySb.append(" GUI:")
                if (guiHz == 0) telemetrySb.append("max") else telemetrySb.append(guiHz)
                cachedUiGuiHzText = telemetrySb.toString()
                hudStringCacheMisses++
            } else {
                hudStringCacheHits++
            }
            hudRightBase.add(
                HudLine(
                    id = "ui_gui_hz",
                    text = cachedUiGuiHzText,
                    column = HudColumn.RIGHT,
                    colorArgb = HudLine.LABEL_COLOR,
                    cadence = HudRefreshCadence.FRAME_UI_HZ,
                    isPixelLabel = true
                )
            )
            if (showRamUsage) {
                // Pool = NativeBufferPool inFlight/capacity; FB = JVM heap fallback allocation count
                val poolInFlight = diag.nativePool.inFlightCount
                val poolCap = diag.nativePool.capacity
                val poolFb = diag.nativePool.fallbackCount
                if (poolInFlight != lastPoolInFlight || poolCap != lastPoolCap || poolFb != lastPoolFallback) {
                    lastPoolInFlight = poolInFlight
                    lastPoolCap = poolCap
                    lastPoolFallback = poolFb
                    telemetrySb.setLength(0)
                    telemetrySb.append("Pool:").append(poolInFlight).append('/').append(poolCap)
                        .append(" FB:").append(poolFb)
                    cachedNativePoolText = telemetrySb.toString()
                    hudStringCacheMisses++
                } else {
                    hudStringCacheHits++
                }
                hudRightBase.add(
                    HudLine(
                        id = "native_pool",
                        text = cachedNativePoolText,
                        column = HudColumn.RIGHT,
                        colorArgb = 0xFF82F5D2.toInt()
                    )
                )
            }
            if (!world.isDestroyed) {
                // Owned-state read only — zero traversal
            }
        } else {
            hudLeftBase.add(HudLine("header", "TESSELLATE SHOWCASE", HudColumn.LEFT, colorArgb = HudLine.LABEL_COLOR, isPixelLabel = true))
            hudLeftBase.add(
                HudLine(
                    id = "fps",
                    text = cachedDebugFpsText,
                    column = HudColumn.LEFT,
                    colorArgb = HudLine.colorForFps(currentFps),
                    cadence = HudRefreshCadence.FRAME_UI_HZ
                )
            )
            if (showRamUsage) {
                hudLeftBase.add(HudLine("ram", cachedRamText, HudColumn.LEFT, colorArgb = 0xFF82F5D2.toInt()))
            }
        }

        engine.debugHudLineRegistry.composeColumn(HudColumn.LEFT, hudLeftBase, hudLeftComposed)
        engine.debugHudLineRegistry.composeColumn(HudColumn.RIGHT, hudRightBase, hudRightComposed)

        hudInteractiveTargets.clear()
        val scaleFactor = uiScale.coerceIn(0.75f, 1.25f)
        val rightLimit = when {
            !btnRegenRect.isEmpty -> btnRegenRect.left - 16f
            !btnMenuRect.isEmpty -> btnMenuRect.left - 16f
            else -> screenWidth - 16f
        }
        val maxDrawW = (rightLimit - 16f).coerceAtLeast(220f)
        val drawW = minOf(hudWidth.toFloat() * scaleFactor, maxDrawW)
        val sx = if (hudWidth > 0) drawW / hudWidth.toFloat() else 1f
        val sy = sx

        val lineSpacing = 24f
        var leftY = 24f
        for (i in 0 until hudLeftComposed.size) {
            val line = hudLeftComposed[i]
            val paint = if (line.isPixelLabel) titlePaint else textPaint
            val prevSize = paint.textSize
            if (line.isPixelLabel) paint.textSize = 20f
            paint.color = line.colorArgb
            canvas.drawText(line.text, 8f, leftY, paint)
            val action = line.onInteract
            if (line.isInteractive && action != null) {
                val w = paint.measureText(line.text)
                hudInteractiveTargets.add(
                    HudInteractiveTarget(
                        RectF(
                            16f + 8f * sx,
                            16f + (leftY - 18f) * sy,
                            16f + (8f + w) * sx,
                            16f + (leftY + 6f) * sy
                        ),
                        action
                    )
                )
            }
            if (line.isPixelLabel) paint.textSize = prevSize
            leftY += lineSpacing
            if (leftY > hudHeight - 6f) break
        }

        var rightY = 24f
        for (i in 0 until hudRightComposed.size) {
            val line = hudRightComposed[i]
            val paint = if (line.isPixelLabel) titlePaint else textPaint
            val prevSize = paint.textSize
            if (line.isPixelLabel) paint.textSize = 20f
            paint.color = line.colorArgb
            val w = paint.measureText(line.text)
            val drawX = (hudWidth - 8f - w).coerceAtLeast(8f)
            canvas.drawText(line.text, drawX, rightY, paint)
            val action = line.onInteract
            if (line.isInteractive && action != null) {
                hudInteractiveTargets.add(
                    HudInteractiveTarget(
                        RectF(
                            16f + drawX * sx,
                            16f + (rightY - 18f) * sy,
                            16f + (drawX + w) * sx,
                            16f + (rightY + 6f) * sy
                        ),
                        action
                    )
                )
            }
            if (line.isPixelLabel) paint.textSize = prevSize
            rightY += lineSpacing
            if (rightY > hudHeight - 6f) break
        }

        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, hudTextureHandle)
        if (!hudTextureAllocated) {
            hudPixelBuffer = BitmapTextureHelper.uploadBitmap2D(graphicsBackend, bmp, hudPixelBuffer)
            hudTextureAllocated = true
        } else {
            hudPixelBuffer = BitmapTextureHelper.uploadBitmapSubImage2D(
                backend = graphicsBackend,
                bitmap = bmp,
                xOffset = 0,
                yOffset = 0,
                reuseBuffer = hudPixelBuffer
            )
        }
        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, 0)
    }

    private fun drawQuad(
        shader: Shader,
        x: Float, y: Float, width: Float, height: Float,
        r: Float, g: Float, b: Float, a: Float
    ) {
        if (uiBatchRenderer.isGlInitialized) {
            uiBatchRenderer.pushSolidQuad(x, y, width, height, r, g, b, a)
            return
        }
        if (quadVaoId == 0) return
        Matrix4.setIdentity(modelMatrix)
        Matrix4.translate(modelMatrix, x, y, 0f)
        Matrix4.scale(modelMatrix, width, height, 1f)
        Matrix4.multiply(mvpMatrix, orthoMatrix, modelMatrix)

        shader.setUniformMatrix4fv("uMVPMatrix", mvpMatrix)
        shader.setUniform4f("uUvRect", 0f, 0f, 1f, 1f)
        shader.setUniform4f("uColor", r, g, b, a)
        shader.setUniform1i("uUseTexture", 0)
        shader.setUniform1i("uWhiteOverlay", 0)
        shader.setUniform3f("uHslShift", 0f, 0f, 0f)

        graphicsBackend.bindVertexArray(quadVaoId)
        graphicsBackend.drawArrays(GlConstants.GL_TRIANGLES, 0, 6)
    }

    private fun drawOutline(
        shader: Shader,
        x: Float, y: Float, width: Float, height: Float,
        borderThickness: Float,
        r: Float, g: Float, b: Float, a: Float
    ) {
        drawQuad(shader, x, y, width, borderThickness, r, g, b, a)
        drawQuad(shader, x, y + height - borderThickness, width, borderThickness, r, g, b, a)
        drawQuad(shader, x, y, borderThickness, height, r, g, b, a)
        drawQuad(shader, x + width - borderThickness, y, borderThickness, height, r, g, b, a)
    }

    private fun drawTexturedQuad(
        shader: Shader,
        textureHandle: Int,
        x: Float, y: Float, width: Float, height: Float,
        r: Float, g: Float, b: Float, a: Float,
        whiteOverlay: Boolean
    ) {
        drawTexturedSubQuad(
            shader = shader,
            textureHandle = textureHandle,
            x = x, y = y, width = width, height = height,
            u1 = 0f, v1 = 0f, u2 = 1f, v2 = 1f,
            r = r, g = g, b = b, a = a,
            whiteOverlay = whiteOverlay,
            forceNearest = true
        )
    }

    private fun drawTexturedSubQuad(
        shader: Shader,
        textureHandle: Int,
        x: Float, y: Float, width: Float, height: Float,
        u1: Float, v1: Float, u2: Float, v2: Float,
        r: Float, g: Float, b: Float, a: Float,
        whiteOverlay: Boolean,
        forceNearest: Boolean = true,
        hslShiftH: Float = 0f,
        hslShiftS: Float = 0f,
        hslShiftL: Float = 0f
    ) {
        if (textureHandle == 0) return
        if (uiBatchRenderer.isGlInitialized) {
            uiBatchRenderer.pushTexturedQuad(
                textureHandle = textureHandle,
                x = x, y = y, width = width, height = height,
                u1 = u1, v1 = v1, u2 = u2, v2 = v2,
                r = r, g = g, b = b, a = a,
                whiteOverlay = whiteOverlay,
                forceNearest = forceNearest,
                hslShiftX = hslShiftH,
                hslShiftY = hslShiftS,
                hslShiftZ = hslShiftL
            )
            return
        }
        if (quadVaoId == 0) return
        Matrix4.setIdentity(modelMatrix)
        Matrix4.translate(modelMatrix, x, y, 0f)
        Matrix4.scale(modelMatrix, width, height, 1f)
        Matrix4.multiply(mvpMatrix, orthoMatrix, modelMatrix)

        shader.setUniformMatrix4fv("uMVPMatrix", mvpMatrix)
        shader.setUniform4f("uUvRect", u1, v1, u2, v2)
        shader.setUniform4f("uColor", r, g, b, a)
        shader.setUniform1i("uUseTexture", 1)
        shader.setUniform1i("uWhiteOverlay", if (whiteOverlay) 1 else 0)
        shader.setUniform3f("uHslShift", hslShiftH, hslShiftS, hslShiftL)

        graphicsBackend.activeTexture(GlConstants.GL_TEXTURE0)
        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, textureHandle)
        if (forceNearest) {
            graphicsBackend.setTextureParameteri(
                GlConstants.GL_TEXTURE_2D,
                GlConstants.GL_TEXTURE_MIN_FILTER,
                GlConstants.GL_NEAREST
            )
            graphicsBackend.setTextureParameteri(
                GlConstants.GL_TEXTURE_2D,
                GlConstants.GL_TEXTURE_MAG_FILTER,
                GlConstants.GL_NEAREST
            )
        }
        shader.setUniform1i("uTexture", 0)

        graphicsBackend.bindVertexArray(quadVaoId)
        graphicsBackend.drawArrays(GlConstants.GL_TRIANGLES, 0, 6)
    }

    fun onInventoryTouchEvent(event: MotionEvent): Boolean {
        if (engine.currentAppState != AppState.INVENTORY) return false
        return inventoryScreen.onTouchEvent(event)
    }

    /**
     * Handles touch events for in-game HUD buttons, jump button, invisible inventory hotspot,
     * and hotbar slots (only when PLAYING). Returns true if consumed.
     */
    fun onTouchEvent(event: MotionEvent, runtime: IGraphicsRuntime): Boolean {
        if (engine.currentAppState != AppState.PLAYING) return false
        if (event.pointerCount <= 0) return false
        val action = event.actionMasked
        val idx = event.actionIndex
        if (idx !in 0 until event.pointerCount) return false
        val pointerId = event.getPointerId(idx)

        when (action) {
            MotionEvent.ACTION_MOVE -> {
                var consumed = false
                for (i in 0 until event.pointerCount) {
                    val pId = event.getPointerId(i)
                    when (pId) {
                        activeInventoryHotspotPointerId -> consumed = true
                        activeMenuHudPointerId -> {
                            isMenuHudHovered = btnMenuRect.contains(event.getX(i), event.getY(i))
                            consumed = true
                        }
                        activeRegenHudPointerId -> {
                            isRegenHudHovered = btnRegenRect.contains(event.getX(i), event.getY(i))
                            consumed = true
                        }
                    }
                }
                if (consumed) return true
                if (event.pointerCount == 1) {
                    val pId = event.getPointerId(0)
                    if (activeJumpPointers.contains(pId) || activeHotbarPointers.contains(pId)) {
                        return true
                    }
                }
                return false
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                if (pointerId == activeInventoryHotspotPointerId) {
                    val x = event.getX(idx)
                    val y = event.getY(idx)
                    activeInventoryHotspotPointerId = null
                    val releaseSlop = 16f
                    val withinSlop = !inventoryHotspotRect.isEmpty &&
                        x >= inventoryHotspotRect.left - releaseSlop &&
                        x <= inventoryHotspotRect.right + releaseSlop &&
                        y >= inventoryHotspotRect.top - releaseSlop &&
                        y <= inventoryHotspotRect.bottom + releaseSlop
                    if (withinSlop) {
                        engine.openInventory()
                    }
                    return true
                }
                if (pointerId == activeMenuHudPointerId) {
                    val x = event.getX(idx)
                    val y = event.getY(idx)
                    activeMenuHudPointerId = null
                    isMenuHudHovered = false
                    if (!btnMenuRect.isEmpty && btnMenuRect.contains(x, y)) {
                        engine.setPaused(true)
                    }
                    return true
                }
                if (pointerId == activeRegenHudPointerId) {
                    val x = event.getX(idx)
                    val y = event.getY(idx)
                    activeRegenHudPointerId = null
                    isRegenHudHovered = false
                    if (!btnRegenRect.isEmpty && btnRegenRect.contains(x, y)) {
                        engine.worldScene.requestRegenerateWorld()
                        invalidateHud()
                    }
                    return true
                }
                val consumedJump = activeJumpPointers.remove(pointerId)
                if (consumedJump) {
                    engine.touchController.setJumpPointerActive(pointerId, false)
                }
                val consumedHotbar = activeHotbarPointers.remove(pointerId)
                return consumedJump || consumedHotbar
            }
            MotionEvent.ACTION_CANCEL -> {
                val hadActive = activeJumpPointers.isNotEmpty() ||
                    activeHotbarPointers.isNotEmpty() ||
                    activeInventoryHotspotPointerId != null ||
                    activeMenuHudPointerId != null ||
                    activeRegenHudPointerId != null
                for (pid in activeJumpPointers) {
                    engine.touchController.setJumpPointerActive(pid, false)
                }
                clearInGamePointers()
                return hadActive
            }
        }

        if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_POINTER_DOWN) {
            return false
        }

        val x = event.getX(idx)
        val y = event.getY(idx)
        val isWorld = engine.currentSceneMode == SceneMode.WORLD

        // 0. Check jump button hitbox BEFORE camera drag or gameplay interaction
        if (isWorld && !jumpButtonRect.isEmpty && jumpButtonRect.contains(x, y)) {
            activeJumpPointers.add(pointerId)
            engine.touchController.setJumpPointerActive(pointerId, true)
            engine.worldScene.player.jump()
            return true
        }

        // 1. Check hotbar slot selection (visible 9 slots)
        val slots = hotbarSlotRects
        for (i in slots.indices) {
            if (slots[i].contains(x, y)) {
                activeHotbarPointers.add(pointerId)
                if (isWorld) {
                    engine.worldScene.selectHotbarSlot(i)
                } else if (i in showcaseTextureIds.indices) {
                    selectedShowcaseIndex = i
                    engine.showcaseScene.activeInspectedTextureId = showcaseTextureIds[i]
                }
                invalidateHud()
                return true
            }
        }

        // 1.5. Invisible 10th-slot hitbox (immediately to the right of slot 8 in WORLD mode)
        if (isWorld && !inventoryHotspotRect.isEmpty && inventoryHotspotRect.contains(x, y)) {
            activeInventoryHotspotPointerId = pointerId
            return true
        }

        // 2. Top-right MENU button (returns to Main Menu)
        if (!btnMenuRect.isEmpty && btnMenuRect.contains(x, y)) {
            activeMenuHudPointerId = pointerId
            isMenuHudHovered = true
            return true
        }

        // 3. Top-right REGEN button (World regeneration)
        if (isWorld && !btnRegenRect.isEmpty && btnRegenRect.contains(x, y)) {
            activeRegenHudPointerId = pointerId
            isRegenHudHovered = true
            return true
        }

        // 4. F3 Debug HUD lines are strictly pass-through unless explicitly interactive (TDD-035.9 §6)
        if (handleDebugHudTouch(x, y)) {
            return true
        }

        return false
    }

    fun invalidateGlResources() {
        uiShader?.invalidate()
        uiShader = null

        bitmapFontRenderer.activeBatcher = null
        uiBatchRenderer.invalidateGlResources()
        bitmapFontRenderer.invalidateGlResources()

        quadVaoId = 0
        quadVboId = 0
        hudTextureHandle = 0
        hudTextureAllocated = false
        lastGuiAppState = null
        guiReplayInvalidationPending = false
        modIconTextureHandles.clear()
        modIconFailedIds.clear()
    }

    fun release() {
        uiShader?.release()
        uiShader = null

        bitmapFontRenderer.activeBatcher = null
        uiBatchRenderer.release()
        bitmapFontRenderer.release()
        lastGuiAppState = null

        if (quadVaoId != 0) {
            graphicsBackend.deleteVertexArray(quadVaoId)
            quadVaoId = 0
        }

        if (quadVboId != 0) {
            graphicsBackend.deleteBuffer(quadVboId)
            quadVboId = 0
        }

        if (hudTextureHandle != 0) {
            graphicsBackend.deleteTexture(hudTextureHandle)
            hudTextureHandle = 0
            hudTextureAllocated = false
        }

        if (modIconTextureHandles.isNotEmpty()) {
            for (handle in modIconTextureHandles.values) {
                graphicsBackend.deleteTexture(handle)
            }
            modIconTextureHandles.clear()
        }
        modIconFailedIds.clear()

        hudPixelBuffer = null
        hudCanvas = null
        hudBitmap?.let { if (!it.isRecycled) it.recycle() }
        hudBitmap = null
    }

    companion object {
        const val HUD_REFRESH_TICKS = 10
        const val HUD_REFRESH_INTERVAL_MS = 500L
        private const val BYTES_PER_MIB = 1024L * 1024L
    }
}
