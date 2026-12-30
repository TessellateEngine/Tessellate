package com.nitrous.tessellate.ui

import android.graphics.RectF
import android.os.SystemClock
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.Shader

private data class SaveQuitRenderSnapshot(
    val panelRect: RectF,
    val progressTrackRect: RectF,
    val retryButton: UiButton,
    val returnToWorldButton: UiButton,
    val activeButtons: List<UiButton>,
    val isSaving: Boolean,
    val worldName: String,
    val title: String,
    val statusMessage: String,
    val errorMessage: String?,
    val titleScale: Int,
    val bodyScale: Int,
    val buttonFontScale: Int,
    val titleCenterX: Float,
    val titleCenterY: Float
)

/**
 * Pixel-art OpenGL screen displayed during asynchronous Save & Quit (`AppState.SAVING_WORLD`).
 * Shows truthful indeterminate save progress while IO drains and exposes Retry / Return to World
 * controls if persistence fails without discarding the active world session.
 */
class SaveQuitScreen(
    private val engine: TessellateEngine
) {
    private val stateLock = Any()

    val retryButton = UiButton(
        id = MenuButtonId.SAVE_QUIT_RETRY,
        label = "Retry Save",
        enabled = false
    )

    val returnToWorldButton = UiButton(
        id = MenuButtonId.SAVE_QUIT_RETURN_TO_WORLD,
        label = "Return to World",
        enabled = false
    )

    private val panelRect = RectF()
    private val progressTrackRect = RectF()

    @Volatile
    private var isSaving: Boolean = false

    @Volatile
    private var worldName: String = ""

    @Volatile
    private var statusMessage: String = "Saving world & chunks..."

    @Volatile
    private var errorMessage: String? = null

    private var screenW: Float = 1920f
    private var screenH: Float = 1080f
    private var titleScale: Int = 4
    private var bodyScale: Int = 2
    private var buttonFontScale: Int = 2
    private var titleCenterX: Float = 960f
    private var titleCenterY: Float = 260f

    @Volatile
    private var renderSnapshot = buildSnapshotLocked()

    private fun buildSnapshotLocked(): SaveQuitRenderSnapshot {
        val retryCopy = retryButton.copyForSnapshot()
        val returnCopy = returnToWorldButton.copyForSnapshot()
        val active = if (!isSaving && errorMessage != null) {
            listOf(retryCopy, returnCopy)
        } else {
            emptyList()
        }
        return SaveQuitRenderSnapshot(
            panelRect = RectF(panelRect),
            progressTrackRect = RectF(progressTrackRect),
            retryButton = retryCopy,
            returnToWorldButton = returnCopy,
            activeButtons = active,
            isSaving = isSaving,
            worldName = worldName,
            title = if (errorMessage != null) "SAVE FAILED" else "SAVING WORLD",
            statusMessage = statusMessage,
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

    fun beginSaving(worldName: String) {
        synchronized(stateLock) {
            this.worldName = worldName.ifBlank { "World" }
            this.isSaving = true
            this.errorMessage = null
            this.statusMessage = "Saving world & chunks..."
            retryButton.enabled = false
            retryButton.isHovered = false
            returnToWorldButton.enabled = false
            returnToWorldButton.isHovered = false
            publishSnapshotLocked()
        }
    }

    fun showFailure(reason: String) {
        synchronized(stateLock) {
            this.isSaving = false
            val clean = reason.ifBlank { "Unable to write world save to storage." }
            this.errorMessage = clean
            this.statusMessage = clean
            retryButton.enabled = true
            retryButton.isHovered = false
            returnToWorldButton.enabled = true
            returnToWorldButton.isHovered = false
            publishSnapshotLocked()
        }
    }

    fun getCurrentStatusMessage(): String = renderSnapshot.statusMessage
    fun isFailureDisplayed(): Boolean = renderSnapshot.errorMessage != null

    fun getActiveButtons(): List<UiButton> = renderSnapshot.activeButtons

    fun onSurfaceChanged(width: Int, height: Int) {
        synchronized(stateLock) {
            screenW = width.toFloat().coerceAtLeast(1f)
            screenH = height.toFloat().coerceAtLeast(1f)

            titleScale = if (screenH >= 720f && screenW >= 1000f) 4 else 3
            bodyScale = 2
            buttonFontScale = if (screenH >= 760f && screenW >= 1100f) 3 else 2

            val panelW = (screenW * 0.64f).coerceIn(460f, 840f)
            val panelH = (screenH * 0.56f).coerceIn(280f, 440f)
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
            val btnGap = 18f
            val btnW = ((panelW - 64f - btnGap) * 0.5f).coerceAtLeast(180f)
            val btnTop = panelRect.bottom - btnH - 28f
            val btnStartLeft = (screenW - (btnW * 2f + btnGap)) * 0.5f
            retryButton.rect.set(btnStartLeft, btnTop, btnStartLeft + btnW, btnTop + btnH)
            returnToWorldButton.rect.set(
                retryButton.rect.right + btnGap,
                btnTop,
                retryButton.rect.right + btnGap + btnW,
                btnTop + btnH
            )

            publishSnapshotLocked()
        }
    }

    fun clearHoverStates() {
        synchronized(stateLock) {
            retryButton.isHovered = false
            returnToWorldButton.isHovered = false
            renderSnapshot.activeButtons.forEach { it.isHovered = false }
        }
    }

    fun handleButtonClick(id: MenuButtonId): Boolean {
        return when (id) {
            MenuButtonId.SAVE_QUIT_RETRY -> {
                if (renderSnapshot.errorMessage == null) return false
                engine.requestSaveAndQuitAsync()
                true
            }
            MenuButtonId.SAVE_QUIT_RETURN_TO_WORLD -> {
                if (renderSnapshot.errorMessage == null) return false
                engine.returnToWorldFromFailedSaveQuit()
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
        drawQuadFn(0f, 0f, screenW, screenH, 0.04f, 0.06f, 0.08f, 0.78f)
        drawPanelFn(snap.panelRect)

        val isFail = snap.errorMessage != null
        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = snap.title,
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

        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = snap.statusMessage,
            centerX = snap.titleCenterX,
            centerY = snap.progressTrackRect.top - 28f,
            scale = snap.bodyScale,
            r = if (isFail) 1.0f else 0.88f,
            g = if (isFail) 0.72f else 0.96f,
            b = if (isFail) 0.70f else 0.90f,
            a = 1f,
            shadow = true
        )

        if (snap.isSaving) {
            val bar = snap.progressTrackRect
            drawQuadFn(bar.left, bar.top, bar.width(), bar.height(), 0.08f, 0.10f, 0.14f, 0.95f)
            drawOutlineFn(bar.left, bar.top, bar.width(), bar.height(), 2f, 0.40f, 0.56f, 0.48f, 1f)

            // Indeterminate sliding pixel-art bar (no fabricated percentages)
            val innerW = (bar.width() - 8f).coerceAtLeast(24f)
            val segW = (innerW * 0.28f).coerceAtLeast(36f)
            val travel = (innerW - segW).coerceAtLeast(1f)
            val phase = ((SystemClock.uptimeMillis() % 1400L) / 1400f)
            val norm = if (phase <= 0.5f) phase * 2f else (1f - phase) * 2f
            val segX = bar.left + 4f + travel * norm
            drawQuadFn(segX, bar.top + 4f, segW, bar.height() - 8f, 0.34f, 0.86f, 0.52f, 1f)
        } else {
            for (button in snap.activeButtons) {
                drawButtonFn(button, snap.buttonFontScale)
            }
        }
    }
}
