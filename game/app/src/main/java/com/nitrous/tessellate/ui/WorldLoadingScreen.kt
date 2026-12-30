package com.nitrous.tessellate.ui

import android.graphics.RectF
import android.os.SystemClock
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.Shader

enum class WorldLoadStage(val label: String) {
    VALIDATING_METADATA("Validating world data..."),
    LOADING_CHUNKS("Reading saved chunks..."),
    PREPARING_SPAWN_TERRAIN("Preparing spawn terrain..."),
    UPLOADING_BUFFERS("Uploading world buffers..."),
    FAILED("World load failed")
}

private data class WorldLoadingRenderSnapshot(
    val panelRect: RectF,
    val progressTrackRect: RectF,
    val cancelButton: UiButton,
    val backButton: UiButton,
    val activeButtons: List<UiButton>,
    val worldName: String,
    val stage: WorldLoadStage,
    val stageLabel: String,
    val completedUnits: Int,
    val totalUnits: Int,
    val errorMessage: String?,
    val titleScale: Int,
    val bodyScale: Int,
    val buttonFontScale: Int,
    val titleCenterX: Float,
    val titleCenterY: Float
)

/**
 * Pixel-art OpenGL World Loading screen (`AppState.LOADING_WORLD`).
 * Displays truthful stage labels, factual chunk-based progress when known (or indeterminate bar
 * when total work cannot yet be measured), cancellation while loading, and clean recovery on failure.
 */
class WorldLoadingScreen(
    private val engine: TessellateEngine
) {
    private val stateLock = Any()

    val cancelButton = UiButton(
        id = MenuButtonId.LOADING_CANCEL,
        label = "Cancel",
        enabled = true
    )

    val backButton = UiButton(
        id = MenuButtonId.LOADING_BACK,
        label = "Back to Worlds",
        enabled = false
    )

    private val panelRect = RectF()
    private val progressTrackRect = RectF()

    @Volatile
    private var worldName: String = ""

    @Volatile
    private var stage: WorldLoadStage = WorldLoadStage.VALIDATING_METADATA

    @Volatile
    private var completedUnits: Int = 0

    @Volatile
    private var totalUnits: Int = 0

    @Volatile
    private var errorMessage: String? = null

    private var screenW: Float = 1920f
    private var screenH: Float = 1080f
    private var titleScale: Int = 4
    private var bodyScale: Int = 2
    private var buttonFontScale: Int = 2
    private var titleCenterX: Float = 960f
    private var titleCenterY: Float = 250f

    @Volatile
    private var renderSnapshot = buildSnapshotLocked()

    private fun buildSnapshotLocked(): WorldLoadingRenderSnapshot {
        val cancelCopy = cancelButton.copyForSnapshot()
        val backCopy = backButton.copyForSnapshot()
        val active = if (errorMessage != null) listOf(backCopy) else listOf(cancelCopy)
        val label = errorMessage ?: stage.label
        return WorldLoadingRenderSnapshot(
            panelRect = RectF(panelRect),
            progressTrackRect = RectF(progressTrackRect),
            cancelButton = cancelCopy,
            backButton = backCopy,
            activeButtons = active,
            worldName = worldName,
            stage = stage,
            stageLabel = label,
            completedUnits = completedUnits,
            totalUnits = totalUnits,
            errorMessage = errorMessage,
            titleScale = titleScale,
            bodyScale = bodyScale,
            buttonFontScale = buttonFontScale,
            titleCenterX = titleCenterX,
            titleCenterY = titleCenterY
        )
    }

    private fun publishSnapshotLocked() {
        renderSnapshot = buildSnapshotLocked()
    }

    fun beginLoading(worldName: String) {
        synchronized(stateLock) {
            this.worldName = worldName.ifBlank { "World" }
            this.stage = WorldLoadStage.VALIDATING_METADATA
            this.completedUnits = 0
            this.totalUnits = 0
            this.errorMessage = null
            cancelButton.enabled = true
            cancelButton.isHovered = false
            backButton.enabled = false
            backButton.isHovered = false
            publishSnapshotLocked()
        }
    }

    fun updateProgress(stage: WorldLoadStage, completedUnits: Int = 0, totalUnits: Int = 0) {
        synchronized(stateLock) {
            if (this.errorMessage != null && stage != WorldLoadStage.FAILED) {
                return
            }
            this.stage = stage
            this.completedUnits = completedUnits.coerceAtLeast(0)
            this.totalUnits = totalUnits.coerceAtLeast(0)
            publishSnapshotLocked()
        }
    }

    fun showFailure(reason: String) {
        synchronized(stateLock) {
            this.stage = WorldLoadStage.FAILED
            this.errorMessage = reason.ifBlank { "Failed to load world." }
            this.completedUnits = 0
            this.totalUnits = 0
            cancelButton.enabled = false
            cancelButton.isHovered = false
            backButton.enabled = true
            backButton.isHovered = false
            publishSnapshotLocked()
        }
    }

    fun getCurrentStage(): WorldLoadStage = renderSnapshot.stage
    fun getErrorMessage(): String? = renderSnapshot.errorMessage
    fun getActiveButtons(): List<UiButton> = renderSnapshot.activeButtons

    fun onSurfaceChanged(width: Int, height: Int) {
        synchronized(stateLock) {
            screenW = width.toFloat().coerceAtLeast(1f)
            screenH = height.toFloat().coerceAtLeast(1f)

            titleScale = if (screenH >= 720f && screenW >= 1000f) 4 else 3
            bodyScale = 2
            buttonFontScale = if (screenH >= 760f && screenW >= 1100f) 3 else 2

            val panelW = (screenW * 0.66f).coerceIn(460f, 860f)
            val panelH = (screenH * 0.58f).coerceIn(290f, 450f)
            val panelLeft = (screenW - panelW) * 0.5f
            val panelTop = (screenH - panelH) * 0.5f
            panelRect.set(panelLeft, panelTop, panelLeft + panelW, panelTop + panelH)

            titleCenterX = screenW * 0.5f
            titleCenterY = panelTop + panelH * 0.20f

            val barW = (panelW * 0.78f).coerceAtLeast(240f)
            val barH = 26f
            val barLeft = (screenW - barW) * 0.5f
            val barTop = panelTop + panelH * 0.56f
            progressTrackRect.set(barLeft, barTop, barLeft + barW, barTop + barH)

            val btnH = (screenH * 0.095f).coerceIn(52f, 68f)
            val btnW = (panelW * 0.44f).coerceIn(200f, 340f)
            val btnTop = panelRect.bottom - btnH - 28f
            val btnLeft = (screenW - btnW) * 0.5f
            cancelButton.rect.set(btnLeft, btnTop, btnLeft + btnW, btnTop + btnH)
            backButton.rect.set(btnLeft, btnTop, btnLeft + btnW, btnTop + btnH)

            publishSnapshotLocked()
        }
    }

    fun clearHoverStates() {
        synchronized(stateLock) {
            cancelButton.isHovered = false
            backButton.isHovered = false
            renderSnapshot.activeButtons.forEach { it.isHovered = false }
        }
    }

    fun handleButtonClick(id: MenuButtonId): Boolean {
        return when (id) {
            MenuButtonId.LOADING_CANCEL -> {
                if (renderSnapshot.errorMessage != null) return false
                engine.cancelWorldLoading()
                true
            }
            MenuButtonId.LOADING_BACK -> {
                if (renderSnapshot.errorMessage == null) return false
                engine.dismissFailedWorldLoad()
                true
            }
            else -> false
        }
    }

    fun render(
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer,
        drawButtonFn: (UiButton, Int) -> Unit,
        drawPanelFn: (RectF) -> Unit,
        drawQuadFn: (Float, Float, Float, Float, Float, Float, Float, Float) -> Unit,
        drawOutlineFn: (Float, Float, Float, Float, Float, Float, Float, Float, Float) -> Unit
    ) {
        val snap = renderSnapshot
        val isFail = snap.errorMessage != null
        drawPanelFn(snap.panelRect)

        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = if (isFail) "WORLD LOAD FAILED" else "LOADING WORLD",
            centerX = snap.titleCenterX,
            centerY = snap.titleCenterY,
            scale = snap.titleScale,
            r = if (isFail) 1.0f else 0.96f,
            g = if (isFail) 0.48f else 0.98f,
            b = if (isFail) 0.45f else 0.96f,
            a = 1f,
            shadow = true
        )

        if (snap.worldName.isNotBlank()) {
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = snap.worldName,
                centerX = snap.titleCenterX,
                centerY = snap.titleCenterY + fontRenderer.measureHeight(snap.titleScale) * 0.95f,
                scale = snap.bodyScale,
                r = 0.80f,
                g = 0.88f,
                b = 0.82f,
                a = 1f,
                shadow = true
            )
        }

        val stageText = if (!isFail && snap.totalUnits > 0) {
            "${snap.stageLabel} (${snap.completedUnits}/${snap.totalUnits} chunks)"
        } else {
            snap.stageLabel
        }
        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = stageText,
            centerX = snap.titleCenterX,
            centerY = snap.progressTrackRect.top - 28f,
            scale = snap.bodyScale,
            r = if (isFail) 1.0f else 0.88f,
            g = if (isFail) 0.72f else 0.96f,
            b = if (isFail) 0.70f else 0.90f,
            a = 1f,
            shadow = true
        )

        if (!isFail) {
            val bar = snap.progressTrackRect
            drawQuadFn(bar.left, bar.top, bar.width(), bar.height(), 0.08f, 0.10f, 0.14f, 0.95f)
            drawOutlineFn(bar.left, bar.top, bar.width(), bar.height(), 2f, 0.40f, 0.56f, 0.48f, 1f)

            val innerW = (bar.width() - 8f).coerceAtLeast(24f)
            if (snap.totalUnits > 0) {
                val fraction = (snap.completedUnits.toFloat() / snap.totalUnits.toFloat()).coerceIn(0f, 1f)
                val fillW = innerW * fraction
                if (fillW > 1f) {
                    drawQuadFn(bar.left + 4f, bar.top + 4f, fillW, bar.height() - 8f, 0.34f, 0.86f, 0.52f, 1f)
                }
            } else {
                // Indeterminate indicator when total work count is not yet measured
                val segW = (innerW * 0.28f).coerceAtLeast(36f)
                val travel = (innerW - segW).coerceAtLeast(1f)
                val phase = ((SystemClock.uptimeMillis() % 1400L) / 1400f)
                val norm = if (phase <= 0.5f) phase * 2f else (1f - phase) * 2f
                val segX = bar.left + 4f + travel * norm
                drawQuadFn(segX, bar.top + 4f, segW, bar.height() - 8f, 0.34f, 0.86f, 0.52f, 1f)
            }
        }

        for (button in snap.activeButtons) {
            drawButtonFn(button, snap.buttonFontScale)
        }
    }
}
