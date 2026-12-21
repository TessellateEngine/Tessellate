package com.nitrous.tessellate.ui

import android.graphics.RectF
import android.view.MotionEvent
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.Shader
import com.nitrous.tessellate.input.AndroidInputCapabilities
import com.nitrous.tessellate.modding.ModRegistry
import com.nitrous.tessellate.settings.ReferenceActionResult
import com.nitrous.tessellate.settings.SettingCategory
import com.nitrous.tessellate.settings.SettingControlType
import com.nitrous.tessellate.settings.SettingDefinition
import com.nitrous.tessellate.settings.SettingScreenTarget
import com.nitrous.tessellate.settings.SettingsTabId
import com.nitrous.tessellate.settings.ui.Dim2i
import com.nitrous.tessellate.settings.ui.SettingsTheme
import com.nitrous.tessellate.settings.ui.SettingsUiController
import kotlin.math.roundToInt

private data class SettingRowSnapshot(
    val definition: SettingDefinition,
    val rowRect: RectF,
    val minusButton: UiButton? = null,
    val plusButton: UiButton? = null,
    val actionButton: UiButton? = null,
    val sliderTrackRect: RectF = RectF(),
    val sliderFraction: Float = 0f,
    val sliderDisplayText: String = ""
)

private data class SettingsRenderSnapshot(
    val activeScreenTarget: SettingScreenTarget,
    val headerTitle: String,
    val titleCenterX: Float,
    val titleCenterY: Float,
    val titleScale: Int,
    val buttonFontScale: Int,
    val categoryTabButtons: List<Pair<SettingCategory, UiButton>>,
    val rows: List<SettingRowSnapshot>,
    val scrollUpButton: UiButton?,
    val scrollDownButton: UiButton?,
    val confirmMessage: String?,
    val confirmAcceptButton: UiButton?,
    val confirmCancelButton: UiButton?,
    val permSummary: String?,
    val permApproveButton: UiButton?,
    val permDenyButton: UiButton?,
    val statusBannerText: String?,
    val restartBannerText: String? = null,
    val backButton: UiButton,
    val interactiveButtons: List<UiButton>
)

/**
 * UI representation of a single data-driven row built from a [SettingDefinition].
 */
class SettingRowUi(
    val definition: SettingDefinition,
    val minusButton: UiButton? = null,
    val plusButton: UiButton? = null,
    val actionButton: UiButton? = null,
    val sliderTrackRect: RectF = RectF(),
    val rowRect: RectF = RectF()
)

/**
 * Data-driven Settings & Debug Options UI screen.
 * Generates tabs, toggles, sliders, selectors, buttons, inline confirmations, and mod permission
 * prompts purely from [TessellateEngine.settingsRegistry] without hardcoded setting logic.
 */
class SettingsScreen(
    private val engine: TessellateEngine
) {
    // Compatibility handles aligned dynamically with the "tessellate:fov" data-driven row
    val fovMinusButton = UiButton(
        id = MenuButtonId.SETTINGS_FOV_MINUS,
        label = "-",
        enabled = true
    )

    val fovPlusButton = UiButton(
        id = MenuButtonId.SETTINGS_FOV_PLUS,
        label = "+",
        enabled = true
    )

    val backButton = UiButton(
        id = MenuButtonId.SETTINGS_BACK,
        label = "Back",
        enabled = true
    )

    val fovSliderRect = RectF()

    @Volatile
    var activeScreenTarget: SettingScreenTarget = SettingScreenTarget.SETTINGS
        private set

    @Volatile
    var activeCategoryId: String? = null
        private set

    @Volatile
    var pendingConfirmationSetting: SettingDefinition? = null
        private set

    @Volatile
    var statusBannerText: String? = null
        private set

    val settingsTheme: SettingsTheme = SettingsThemeLoader.load(engine.appContext)

    val settingsUiController = SettingsUiController(
        inputCapabilities = AndroidInputCapabilities(engine.appContext),
        theme = settingsTheme
    )

    fun release() {
        settingsUiController.release()
    }

    private val layoutLock = Any()

    private var surfaceWidth: Int = 1920
    private var surfaceHeight: Int = 1080
    private var scrollOffsetRows: Int = 0
    private var maxVisibleRows: Int = 4

    @Volatile
    private var categoryTabButtons: List<Pair<SettingCategory, UiButton>> = emptyList()
    @Volatile
    private var rowItems: List<SettingRowUi> = emptyList()
    @Volatile
    private var interactiveButtons: List<UiButton> = emptyList()

    private val confirmAcceptButton = UiButton(MenuButtonId.SETTINGS_DYNAMIC, "Confirm", actionKey = "confirm_accept")
    private val confirmCancelButton = UiButton(MenuButtonId.SETTINGS_DYNAMIC, "Cancel", actionKey = "confirm_cancel")
    private val permApproveButton = UiButton(MenuButtonId.SETTINGS_DYNAMIC, "Allow Mod", actionKey = "perm_approve")
    private val permDenyButton = UiButton(MenuButtonId.SETTINGS_DYNAMIC, "Deny Mod", actionKey = "perm_deny")
    private val scrollUpButton = UiButton(MenuButtonId.SETTINGS_DYNAMIC, "^", actionKey = "scroll_up")
    private val scrollDownButton = UiButton(MenuButtonId.SETTINGS_DYNAMIC, "v", actionKey = "scroll_down")

    private var draggingSliderSettingId: String? = null

    @Volatile
    var titleCenterX: Float = 960f
        private set
    @Volatile
    var titleCenterY: Float = 84f
        private set
    @Volatile
    var titleScale: Int = 3
        private set
    @Volatile
    var buttonFontScale: Int = 2
        private set

    @Volatile
    private var renderSnapshot = SettingsRenderSnapshot(
        activeScreenTarget = SettingScreenTarget.SETTINGS,
        headerTitle = "SETTINGS",
        titleCenterX = titleCenterX,
        titleCenterY = titleCenterY,
        titleScale = titleScale,
        buttonFontScale = buttonFontScale,
        categoryTabButtons = emptyList(),
        rows = emptyList(),
        scrollUpButton = null,
        scrollDownButton = null,
        confirmMessage = null,
        confirmAcceptButton = null,
        confirmCancelButton = null,
        permSummary = null,
        permApproveButton = null,
        permDenyButton = null,
        statusBannerText = null,
        backButton = backButton.copyForSnapshot(),
        interactiveButtons = listOf(backButton.copyForSnapshot())
    )

    fun setScreenTarget(target: SettingScreenTarget) {
        synchronized(layoutLock) {
            if (activeScreenTarget != target) {
                activeScreenTarget = target
                activeCategoryId = null
                scrollOffsetRows = 0
                pendingConfirmationSetting = null
                statusBannerText = null
                draggingSliderSettingId = null
            } else {
                pendingConfirmationSetting = null
                draggingSliderSettingId = null
            }
            rebuildLayoutLocked()
        }
    }

    fun selectCategory(categoryId: String) {
        synchronized(layoutLock) {
            activeCategoryId = categoryId
            scrollOffsetRows = 0
            pendingConfirmationSetting = null
            draggingSliderSettingId = null
            rebuildLayoutLocked()
        }
    }

    fun refreshDynamicState() {
        rebuildLayout()
    }

    fun getInteractiveButtons(): List<UiButton> = renderSnapshot.interactiveButtons

    fun getVisibleRows(): List<SettingRowUi> = rowItems

    fun getCategoryTabs(): List<SettingCategory> = categoryTabButtons.map { it.first }

    val currentStatusBannerText: String?
        get() = renderSnapshot.statusBannerText

    val currentRestartBannerText: String?
        get() = renderSnapshot.restartBannerText

    fun onSurfaceChanged(width: Int, height: Int) {
        synchronized(layoutLock) {
            surfaceWidth = width.coerceAtLeast(1)
            surfaceHeight = height.coerceAtLeast(1)
            rebuildLayoutLocked()
        }
    }

    fun rebuildLayout() {
        synchronized(layoutLock) {
            rebuildLayoutLocked()
        }
    }

    private fun rebuildLayoutLocked() {
        val w = surfaceWidth.toFloat().coerceAtLeast(1f)
        val h = surfaceHeight.toFloat().coerceAtLeast(1f)

        val currentTarget = activeScreenTarget
        val headerTitle = if (currentTarget == SettingScreenTarget.DEBUG_OPTIONS) {
            "DEBUG OPTIONS"
        } else {
            "SETTINGS"
        }

        titleScale = if (h >= 800f && w >= 1200f) 4 else 3
        buttonFontScale = 2

        titleCenterX = w * 0.5f
        titleCenterY = (h * 0.08f).coerceAtLeast(36f)

        val registry = engine.settingsRegistry
        val categories = registry.getCategories(currentTarget, includeEmpty = false)

        if (categories.isNotEmpty() && categories.none { it.id == activeCategoryId }) {
            activeCategoryId = categories.first().id
            scrollOffsetRows = 0
        } else if (categories.isEmpty()) {
            activeCategoryId = null
        }

        // Build category tabs row into fresh snapshot lists (never mutate rendered lists in-place!)
        val newTabButtons = mutableListOf<Pair<SettingCategory, UiButton>>()
        val tabTop = (titleCenterY + 34f).coerceAtLeast(66f)
        val tabHeight = (h * 0.075f).coerceIn(48f, 56f)
        val tabGap = 10f
        if (categories.isNotEmpty()) {
            val maxTabsWidth = (w * 0.84f).coerceAtLeast(320f)
            val tabWidth = ((maxTabsWidth - (categories.size - 1) * tabGap) / categories.size)
                .coerceIn(110f, 240f)
            val totalTabW = categories.size * tabWidth + (categories.size - 1) * tabGap
            var curX = (w - totalTabW) * 0.5f
            for (cat in categories) {
                val btn = UiButton(
                    id = MenuButtonId.SETTINGS_DYNAMIC,
                    label = cat.label,
                    enabled = true,
                    isSelected = (cat.id == activeCategoryId),
                    actionKey = "cat:${cat.id}"
                )
                btn.rect.set(curX, tabTop, curX + tabWidth, tabTop + tabHeight)
                newTabButtons.add(cat to btn)
                curX += tabWidth + tabGap
            }
        }

        // Bottom bar: Back button + optional scroll arrows
        val footerHeight = (h * 0.085f).coerceIn(48f, 62f)
        val footerTop = h - footerHeight - 18f
        val backWidth = (w * 0.24f).coerceIn(200f, 340f)
        backButton.rect.set((w - backWidth) * 0.5f, footerTop, (w + backWidth) * 0.5f, footerTop + footerHeight)
        val backBtnSnapshot = backButton.copyForSnapshot().apply { isHovered = false }

        // Content area bounds
        val pendingConfirm = pendingConfirmationSetting
        val pendingPerm = if (currentTarget == SettingScreenTarget.SETTINGS) {
            engine.luaModRuntimeOrNull()?.permissionManager?.getPendingApprovalRecords()?.firstOrNull()
        } else null
        val restartBanner = engine.modRegistry.restartBannerMessage
        val rawStatus = statusBannerText?.takeIf { it.isNotBlank() }
        val banner = when {
            rawStatus != null && restartBanner != null -> "$rawStatus | $restartBanner"
            rawStatus != null -> rawStatus
            else -> restartBanner
        }

        val extraBannerSpace = when {
            pendingConfirm != null -> 88f
            pendingPerm != null -> 96f
            banner != null -> 38f
            else -> 0f
        }

        val listTop = tabTop + tabHeight + 18f
        val listBottom = (footerTop - extraBannerSpace - 12f).coerceAtLeast(listTop + 60f)
        val availableHeight = listBottom - listTop

        val rowHeight = (h * 0.09f).coerceIn(48f, 64f)
        val rowGap = 12f
        val stride = rowHeight + rowGap
        maxVisibleRows = ((availableHeight + rowGap) / stride).toInt().coerceIn(1, 7)

        val defs = activeCategoryId?.let { registry.getSettingsForCategory(it, visibleOnly = true) }.orEmpty()
        val maxScroll = (defs.size - maxVisibleRows).coerceAtLeast(0)
        scrollOffsetRows = scrollOffsetRows.coerceIn(0, maxScroll)

        val visibleDefs = defs.drop(scrollOffsetRows).take(maxVisibleRows)

        val contentWidth = (w * 0.72f).coerceIn(460f, 900f)
        val contentLeft = (w - contentWidth) * 0.5f

        val newRows = mutableListOf<SettingRowUi>()
        val newRowSnapshots = mutableListOf<SettingRowSnapshot>()
        val newInteractive = mutableListOf<UiButton>()
        var hasVisibleFovRow = false

        for ((index, def) in visibleDefs.withIndex()) {
            val rTop = listTop + index * stride
            val rBottom = rTop + rowHeight
            val rowRect = RectF(contentLeft, rTop, contentLeft + contentWidth, rBottom)

            val controlAreaWidth = (contentWidth * 0.48f).coerceIn(220f, 440f)
            val controlLeft = rowRect.right - controlAreaWidth

            when (def.controlType) {
                SettingControlType.SLIDER -> {
                    val stepSize = rowHeight.coerceAtLeast(48f)
                    val gap = 8f
                    val trackWidth = (controlAreaWidth - stepSize * 2f - gap * 2f).coerceAtLeast(96f)
                    val isFov = (def.id == "tessellate:fov")
                    if (isFov) hasVisibleFovRow = true

                    val minusSnap = UiButton(
                        id = if (isFov) MenuButtonId.SETTINGS_FOV_MINUS else MenuButtonId.SETTINGS_DYNAMIC,
                        label = "-",
                        actionKey = "slider_minus:${def.id}"
                    ).apply {
                        rect.set(controlLeft, rTop, controlLeft + stepSize, rBottom)
                    }
                    if (isFov) {
                        fovMinusButton.rect.set(minusSnap.rect)
                        fovMinusButton.actionKey = minusSnap.actionKey
                    }

                    val trackLeft = controlLeft + stepSize + gap
                    val trackSnapRect = RectF(trackLeft, rTop, trackLeft + trackWidth, rBottom)
                    if (isFov) {
                        fovSliderRect.set(trackSnapRect)
                    }

                    val plusLeft = trackSnapRect.right + gap
                    val plusSnap = UiButton(
                        id = if (isFov) MenuButtonId.SETTINGS_FOV_PLUS else MenuButtonId.SETTINGS_DYNAMIC,
                        label = "+",
                        actionKey = "slider_plus:${def.id}"
                    ).apply {
                        rect.set(plusLeft, rTop, plusLeft + stepSize, rBottom)
                    }
                    if (isFov) {
                        fovPlusButton.rect.set(plusSnap.rect)
                        fovPlusButton.actionKey = plusSnap.actionKey
                    }

                    val min = def.min ?: 0.0
                    val max = def.max ?: 100.0
                    val current = (registry.getValue(def.id) as? Number)?.toDouble() ?: min
                    val fraction = ((current - min) / (max - min).coerceAtLeast(1e-5)).toFloat().coerceIn(0f, 1f)
                    val formatted = registry.formatValueDisplay(def.id)
                    val sliderText = if (isFov) "FOV: $formatted" else formatted

                    newInteractive.add(minusSnap)
                    newInteractive.add(plusSnap)
                    newRows.add(
                        SettingRowUi(
                            definition = def,
                            minusButton = minusSnap,
                            plusButton = plusSnap,
                            sliderTrackRect = RectF(trackSnapRect),
                            rowRect = RectF(rowRect)
                        )
                    )
                    newRowSnapshots.add(
                        SettingRowSnapshot(
                            definition = def,
                            rowRect = RectF(rowRect),
                            minusButton = minusSnap,
                            plusButton = plusSnap,
                            sliderTrackRect = trackSnapRect,
                            sliderFraction = fraction,
                            sliderDisplayText = sliderText
                        )
                    )
                }

                SettingControlType.TOGGLE,
                SettingControlType.SELECTOR -> {
                    val valueText = registry.formatValueDisplay(def.id)
                    val btn = UiButton(
                        id = MenuButtonId.SETTINGS_DYNAMIC,
                        label = valueText,
                        actionKey = "control:${def.id}"
                    ).apply {
                        rect.set(controlLeft, rTop, rowRect.right, rBottom)
                    }
                    newInteractive.add(btn)
                    newRows.add(SettingRowUi(definition = def, actionButton = btn, rowRect = RectF(rowRect)))
                    newRowSnapshots.add(
                        SettingRowSnapshot(
                            definition = def,
                            rowRect = RectF(rowRect),
                            actionButton = btn
                        )
                    )
                }

                SettingControlType.BUTTON -> {
                    val btnWidth = (contentWidth * 0.56f).coerceAtLeast(240f)
                    val btnLeft = rowRect.centerX() - btnWidth * 0.5f
                    val btn = UiButton(
                        id = MenuButtonId.SETTINGS_DYNAMIC,
                        label = def.label,
                        actionKey = "control:${def.id}"
                    ).apply {
                        rect.set(btnLeft, rTop, btnLeft + btnWidth, rBottom)
                    }
                    newInteractive.add(btn)
                    newRows.add(SettingRowUi(definition = def, actionButton = btn, rowRect = RectF(rowRect)))
                    newRowSnapshots.add(
                        SettingRowSnapshot(
                            definition = def,
                            rowRect = RectF(rowRect),
                            actionButton = btn
                        )
                    )
                }

                SettingControlType.CYCLING,
                SettingControlType.DROPDOWN,
                SettingControlType.TEXT_FIELD,
                SettingControlType.VARIANCE,
                SettingControlType.KEYBIND,
                SettingControlType.COLOR_PICKER -> {
                    val valueText = registry.formatValueDisplay(def.id).ifBlank { def.controlType.wireName }
                    val btn = UiButton(
                        id = MenuButtonId.SETTINGS_DYNAMIC,
                        label = valueText,
                        actionKey = "control:${def.id}"
                    ).apply {
                        rect.set(controlLeft, rTop, rowRect.right, rBottom)
                    }
                    newInteractive.add(btn)
                    newRows.add(SettingRowUi(definition = def, actionButton = btn, rowRect = RectF(rowRect)))
                    newRowSnapshots.add(
                        SettingRowSnapshot(
                            definition = def,
                            rowRect = RectF(rowRect),
                            actionButton = btn
                        )
                    )
                }
            }
        }

        if (!hasVisibleFovRow) {
            fovMinusButton.rect.setEmpty()
            fovPlusButton.rect.setEmpty()
            fovSliderRect.setEmpty()
        }

        // Add tabs & footer & scroll buttons (isolated snapshot instances for GLThread!)
        for ((_, tabBtn) in newTabButtons) {
            newInteractive.add(tabBtn)
        }
        var scrollUpSnap: UiButton? = null
        var scrollDownSnap: UiButton? = null
        if (defs.size > maxVisibleRows) {
            val scrollSize = 48f
            val scrollLeft = (contentLeft + contentWidth + 14f).coerceAtMost(w - scrollSize - 10f)
            scrollUpButton.enabled = scrollOffsetRows > 0
            scrollUpButton.rect.set(scrollLeft, listTop, scrollLeft + scrollSize, listTop + scrollSize)
            scrollDownButton.enabled = scrollOffsetRows < maxScroll
            scrollDownButton.rect.set(scrollLeft, listBottom - scrollSize, scrollLeft + scrollSize, listBottom)
            scrollUpSnap = scrollUpButton.copyForSnapshot().apply { isHovered = false }
            scrollDownSnap = scrollDownButton.copyForSnapshot().apply { isHovered = false }
            newInteractive.add(scrollUpSnap)
            newInteractive.add(scrollDownSnap)
        } else {
            scrollUpButton.rect.setEmpty()
            scrollDownButton.rect.setEmpty()
        }

        // Optional confirmation or permission prompt buttons (isolated snapshot instances!)
        var confirmMessage: String? = null
        var confirmAcceptSnap: UiButton? = null
        var confirmCancelSnap: UiButton? = null
        var permSummary: String? = null
        var permApproveSnap: UiButton? = null
        var permDenySnap: UiButton? = null

        if (pendingConfirm != null) {
            val bannerTop = footerTop - 68f
            val btnW = 160f
            val btnH = 48f
            confirmAcceptButton.rect.set(w * 0.5f - btnW - 12f, bannerTop, w * 0.5f - 12f, bannerTop + btnH)
            confirmCancelButton.rect.set(w * 0.5f + 12f, bannerTop, w * 0.5f + btnW + 12f, bannerTop + btnH)
            confirmMessage = pendingConfirm.confirmationMessage ?: "Confirm ${pendingConfirm.label}?"
            confirmAcceptSnap = confirmAcceptButton.copyForSnapshot().apply { isHovered = false }
            confirmCancelSnap = confirmCancelButton.copyForSnapshot().apply { isHovered = false }
            newInteractive.add(confirmAcceptSnap)
            newInteractive.add(confirmCancelSnap)
        } else if (pendingPerm != null) {
            val bannerTop = footerTop - 64f
            val btnW = 160f
            val btnH = 48f
            permApproveButton.rect.set(w * 0.5f - btnW - 12f, bannerTop, w * 0.5f - 12f, bannerTop + btnH)
            permDenyButton.rect.set(w * 0.5f + 12f, bannerTop, w * 0.5f + btnW + 12f, bannerTop + btnH)
            permSummary = pendingPerm.userPromptSummary.take(64)
            permApproveSnap = permApproveButton.copyForSnapshot().apply { isHovered = false }
            permDenySnap = permDenyButton.copyForSnapshot().apply { isHovered = false }
            newInteractive.add(permApproveSnap)
            newInteractive.add(permDenySnap)
        }

        newInteractive.add(backBtnSnapshot)

        val publishedInteractive = newInteractive.toList()
        val publishedTabs = newTabButtons.toList()

        // Atomically publish immutable snapshots for GLThread rendering & UI touch hit testing
        categoryTabButtons = publishedTabs
        rowItems = newRows.toList()
        interactiveButtons = publishedInteractive
        renderSnapshot = SettingsRenderSnapshot(
            activeScreenTarget = currentTarget,
            headerTitle = headerTitle,
            titleCenterX = titleCenterX,
            titleCenterY = titleCenterY,
            titleScale = titleScale,
            buttonFontScale = buttonFontScale,
            categoryTabButtons = publishedTabs,
            rows = newRowSnapshots.toList(),
            scrollUpButton = scrollUpSnap,
            scrollDownButton = scrollDownSnap,
            confirmMessage = confirmMessage,
            confirmAcceptButton = confirmAcceptSnap,
            confirmCancelButton = confirmCancelSnap,
            permSummary = permSummary,
            permApproveButton = permApproveSnap,
            permDenyButton = permDenySnap,
            statusBannerText = banner,
            restartBannerText = restartBanner,
            backButton = backBtnSnapshot,
            interactiveButtons = publishedInteractive
        )
    }

    fun clearHoverStates() {
        synchronized(layoutLock) {
            renderSnapshot.interactiveButtons.forEach { it.isHovered = false }
            backButton.isHovered = false
            fovMinusButton.isHovered = false
            fovPlusButton.isHovered = false
            confirmAcceptButton.isHovered = false
            confirmCancelButton.isHovered = false
            permApproveButton.isHovered = false
            permDenyButton.isHovered = false
            scrollUpButton.isHovered = false
            scrollDownButton.isHovered = false
            draggingSliderSettingId = null
        }
    }

    fun handleButtonClick(button: UiButton): Boolean {
        if (button.id == MenuButtonId.SETTINGS_BACK) {
            synchronized(layoutLock) {
                pendingConfirmationSetting = null
                draggingSliderSettingId = null
                rebuildLayoutLocked()
            }
            engine.navigateBackFromSettings()
            return true
        }
        val key = button.actionKey
        if (key != null) {
            return handleDynamicActionKey(key)
        }
        return when (button.id) {
            MenuButtonId.SETTINGS_FOV_MINUS -> handleDynamicActionKey("slider_minus:tessellate:fov")
            MenuButtonId.SETTINGS_FOV_PLUS -> handleDynamicActionKey("slider_plus:tessellate:fov")
            else -> false
        }
    }

    fun handleButtonClick(id: MenuButtonId): Boolean {
        return when (id) {
            MenuButtonId.SETTINGS_FOV_MINUS -> handleDynamicActionKey("slider_minus:tessellate:fov")
            MenuButtonId.SETTINGS_FOV_PLUS -> handleDynamicActionKey("slider_plus:tessellate:fov")
            MenuButtonId.SETTINGS_BACK -> {
                synchronized(layoutLock) {
                    pendingConfirmationSetting = null
                    draggingSliderSettingId = null
                    rebuildLayoutLocked()
                }
                engine.navigateBackFromSettings()
                true
            }
            else -> false
        }
    }

    fun handleDynamicActionKey(key: String): Boolean {
        val registry = engine.settingsRegistry
        return when {
            key.startsWith("cat:") -> {
                selectCategory(key.removePrefix("cat:"))
                true
            }
            key == "scroll_up" -> {
                synchronized(layoutLock) {
                    scrollOffsetRows = (scrollOffsetRows - 1).coerceAtLeast(0)
                    rebuildLayoutLocked()
                }
                true
            }
            key == "scroll_down" -> {
                synchronized(layoutLock) {
                    scrollOffsetRows++
                    rebuildLayoutLocked()
                }
                true
            }
            key == "confirm_accept" -> {
                confirmPendingAction()
                true
            }
            key == "confirm_cancel" -> {
                cancelPendingAction()
                true
            }
            key == "perm_approve" -> {
                val pm = engine.luaModRuntimeOrNull()?.permissionManager
                val pending = pm?.getPendingApprovalRecords()?.firstOrNull()
                if (pending != null) {
                    pm.approveModPermissions(pending.modId)
                    synchronized(layoutLock) {
                        statusBannerText = "Approved permissions for ${pending.displayName}"
                        rebuildLayoutLocked()
                    }
                }
                true
            }
            key == "perm_deny" -> {
                val pm = engine.luaModRuntimeOrNull()?.permissionManager
                val pending = pm?.getPendingApprovalRecords()?.firstOrNull()
                if (pending != null) {
                    pm.denyModPermissions(pending.modId)
                    synchronized(layoutLock) {
                        statusBannerText = "Denied permissions for ${pending.displayName}"
                        rebuildLayoutLocked()
                    }
                }
                true
            }
            key.startsWith("slider_minus:") -> {
                val settingId = key.removePrefix("slider_minus:")
                stepSlider(settingId, -1)
                true
            }
            key.startsWith("slider_plus:") -> {
                val settingId = key.removePrefix("slider_plus:")
                stepSlider(settingId, +1)
                true
            }
            key.startsWith("control:") -> {
                val settingId = key.removePrefix("control:")
                val def = registry.getSetting(settingId) ?: return false
                when (def.controlType) {
                    SettingControlType.TOGGLE -> {
                        registry.toggleValue(settingId)
                        synchronized(layoutLock) {
                            statusBannerText = null
                            rebuildLayoutLocked()
                        }
                    }
                    SettingControlType.SELECTOR,
                    SettingControlType.CYCLING -> {
                        registry.cycleSelector(settingId, 1)
                        synchronized(layoutLock) {
                            statusBannerText = null
                            rebuildLayoutLocked()
                        }
                    }
                    SettingControlType.BUTTON -> {
                        triggerButtonSetting(def)
                    }
                    SettingControlType.SLIDER,
                    SettingControlType.DROPDOWN,
                    SettingControlType.TEXT_FIELD,
                    SettingControlType.VARIANCE,
                    SettingControlType.KEYBIND,
                    SettingControlType.COLOR_PICKER -> Unit
                }
                true
            }
            else -> false
        }
    }

    fun triggerButtonSetting(def: SettingDefinition): ReferenceActionResult? {
        if (def.requiresConfirmation) {
            synchronized(layoutLock) {
                pendingConfirmationSetting = def
                statusBannerText = def.confirmationMessage ?: "Confirm ${def.label}?"
                rebuildLayoutLocked()
            }
            return null
        }
        val res = engine.settingsRegistry.invokeAction(def.id)
        synchronized(layoutLock) {
            statusBannerText = res.message.takeIf { it.isNotBlank() }
            rebuildLayoutLocked()
        }
        return res
    }

    fun confirmPendingAction(): ReferenceActionResult? {
        val def = synchronized(layoutLock) {
            val pending = pendingConfirmationSetting ?: return null
            pendingConfirmationSetting = null
            pending
        }
        val res = engine.settingsRegistry.invokeAction(def.id)
        synchronized(layoutLock) {
            statusBannerText = res.message.takeIf { it.isNotBlank() }
            rebuildLayoutLocked()
        }
        return res
    }

    fun cancelPendingAction() {
        synchronized(layoutLock) {
            pendingConfirmationSetting = null
            statusBannerText = "Cancelled."
            rebuildLayoutLocked()
        }
    }

    private fun stepSlider(settingId: String, direction: Int) {
        val def = engine.settingsRegistry.getSetting(settingId) ?: return
        val min = def.min ?: 0.0
        val max = def.max ?: 100.0
        val step = def.step ?: ((max - min) / 10.0).coerceAtLeast(0.01)
        val current = (engine.settingsRegistry.getValue(settingId) as? Number)?.toDouble() ?: (def.defaultValue as? Number)?.toDouble() ?: min
        val next = (current + direction * step).coerceIn(min, max)
        engine.settingsRegistry.setValue(settingId, next, persist = true)
        rebuildLayout()
    }

    // Backwards-compatible helpers matching earlier callers
    fun adjustFovBy(delta: Float) {
        setFov(engine.currentSettings.fov + delta)
    }

    fun setFov(targetFov: Float) {
        engine.settingsRegistry.setValue("tessellate:fov", targetFov.toDouble(), persist = true)
        rebuildLayout()
    }

    fun handleSliderTouch(x: Float, y: Float, actionMasked: Int): Boolean {
        return when (actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val target = synchronized(layoutLock) {
                    val hitRow = renderSnapshot.rows.firstOrNull {
                        it.definition.controlType == SettingControlType.SLIDER &&
                            !it.sliderTrackRect.isEmpty &&
                            it.sliderTrackRect.contains(x, y)
                    } ?: return@synchronized null
                    draggingSliderSettingId = hitRow.definition.id
                    hitRow.definition to RectF(hitRow.sliderTrackRect)
                } ?: return false
                applySliderDragValue(target.first, target.second, x)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val target = synchronized(layoutLock) {
                    val activeId = draggingSliderSettingId ?: return@synchronized null
                    val activeRow = renderSnapshot.rows.firstOrNull { it.definition.id == activeId }
                        ?: return@synchronized null
                    activeRow.definition to RectF(activeRow.sliderTrackRect)
                } ?: return false
                applySliderDragValue(target.first, target.second, x)
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                synchronized(layoutLock) {
                    val wasDragging = draggingSliderSettingId != null
                    draggingSliderSettingId = null
                    wasDragging
                }
            }
            else -> false
        }
    }

    private fun applySliderDragValue(def: SettingDefinition, rect: RectF, x: Float) {
        if (rect.width() <= 0f) return
        val fraction = ((x - rect.left) / rect.width()).coerceIn(0f, 1f)
        val min = def.min ?: 0.0
        val max = def.max ?: 100.0
        val rawValue = min + fraction * (max - min)
        engine.settingsRegistry.setValue(def.id, rawValue, persist = true)
        rebuildLayout()
    }

    fun render(
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer,
        drawButtonFn: (UiButton, Int) -> Unit,
        drawSliderTrackFn: (RectF, Float) -> Unit,
        drawSolidQuadFn: ((Float, Float, Float, Float, Float, Float, Float, Float) -> Unit)? = null,
        drawRectOutlineFn: ((Float, Float, Float, Float, Float, Float, Float, Float, Float) -> Unit)? = null
    ) {
        val snap = renderSnapshot
        val tCenterX = snap.titleCenterX
        val tCenterY = snap.titleCenterY
        val bFontScale = snap.buttonFontScale

        val frameBounds = Dim2i(0, 0, surfaceWidth.coerceAtLeast(1), surfaceHeight.coerceAtLeast(1))
        val charcoalRenderer = if (drawSolidQuadFn != null && drawRectOutlineFn != null) {
            CharcoalSettingsRenderer(drawSolidQuadFn, drawRectOutlineFn)
        } else {
            null
        }
        val uiSnap = if (charcoalRenderer != null) {
            settingsUiController.computeSnapshot(frameBounds)
        } else {
            null
        }
        if (charcoalRenderer != null && uiSnap != null) {
            charcoalRenderer.renderBackdrop(
                snapshot = uiSnap,
                theme = settingsTheme,
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                fontRenderer = fontRenderer
            )
        }

        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = snap.headerTitle,
            centerX = tCenterX,
            centerY = tCenterY,
            scale = snap.titleScale,
            r = settingsTheme.textPrimary.r,
            g = settingsTheme.textPrimary.g,
            b = settingsTheme.textPrimary.b,
            a = settingsTheme.textPrimary.a
        )

        // Category tabs
        for ((_, tabBtn) in snap.categoryTabButtons) {
            drawButtonFn(tabBtn, bFontScale)
        }

        // Data-driven setting rows
        for (row in snap.rows) {
            val def = row.definition
            when (def.controlType) {
                SettingControlType.SLIDER -> {
                    val labelX = row.rowRect.left + 8f
                    val labelY = row.rowRect.centerY() - fontRenderer.measureHeight(bFontScale) * 0.5f
                    fontRenderer.drawText(
                        shader = shader,
                        orthoMatrix = orthoMatrix,
                        quadVaoId = quadVaoId,
                        text = def.label,
                        x = labelX,
                        y = labelY,
                        scale = bFontScale,
                        r = 0.94f, g = 0.96f, b = 0.95f, a = 1f,
                        shadow = true
                    )

                    row.minusButton?.let { drawButtonFn(it, bFontScale) }
                    drawSliderTrackFn(row.sliderTrackRect, row.sliderFraction)
                    fontRenderer.drawTextCentered(
                        shader = shader,
                        orthoMatrix = orthoMatrix,
                        quadVaoId = quadVaoId,
                        text = row.sliderDisplayText,
                        centerX = row.sliderTrackRect.centerX(),
                        centerY = row.sliderTrackRect.centerY(),
                        scale = bFontScale,
                        r = 1f, g = 1f, b = 1f, a = 1f
                    )
                    row.plusButton?.let { drawButtonFn(it, bFontScale) }
                }

                SettingControlType.TOGGLE,
                SettingControlType.SELECTOR -> {
                    val labelX = row.rowRect.left + 8f
                    val labelY = row.rowRect.centerY() - fontRenderer.measureHeight(bFontScale) * 0.5f
                    fontRenderer.drawText(
                        shader = shader,
                        orthoMatrix = orthoMatrix,
                        quadVaoId = quadVaoId,
                        text = def.label,
                        x = labelX,
                        y = labelY,
                        scale = bFontScale,
                        r = 0.94f, g = 0.96f, b = 0.95f, a = 1f,
                        shadow = true
                    )
                    row.actionButton?.let { drawButtonFn(it, bFontScale) }
                }

                SettingControlType.BUTTON -> {
                    row.actionButton?.let { drawButtonFn(it, bFontScale) }
                }

                SettingControlType.CYCLING,
                SettingControlType.DROPDOWN,
                SettingControlType.TEXT_FIELD,
                SettingControlType.VARIANCE,
                SettingControlType.KEYBIND,
                SettingControlType.COLOR_PICKER -> {
                    val labelX = row.rowRect.left + 8f
                    val labelY = row.rowRect.centerY() - fontRenderer.measureHeight(bFontScale) * 0.5f
                    fontRenderer.drawText(
                        shader = shader,
                        orthoMatrix = orthoMatrix,
                        quadVaoId = quadVaoId,
                        text = def.label,
                        x = labelX,
                        y = labelY,
                        scale = bFontScale,
                        r = settingsTheme.textPrimary.r,
                        g = settingsTheme.textPrimary.g,
                        b = settingsTheme.textPrimary.b,
                        a = settingsTheme.textPrimary.a,
                        shadow = true
                    )
                    row.actionButton?.let { drawButtonFn(it, bFontScale) }
                }
            }
        }

        // Scroll buttons if overflowing
        snap.scrollUpButton?.let { upBtn ->
            if (!upBtn.rect.isEmpty) {
                drawButtonFn(upBtn, bFontScale)
            }
        }
        snap.scrollDownButton?.let { downBtn ->
            if (!downBtn.rect.isEmpty) {
                drawButtonFn(downBtn, bFontScale)
            }
        }

        // Confirmation dialog or Mod Permission Prompt or Status banner
        val confirmMsg = snap.confirmMessage
        val confirmAccept = snap.confirmAcceptButton
        val confirmCancel = snap.confirmCancelButton
        val permSummary = snap.permSummary
        val permApprove = snap.permApproveButton
        val permDeny = snap.permDenyButton
        val banner = snap.statusBannerText

        if (confirmMsg != null && confirmAccept != null && confirmCancel != null) {
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = confirmMsg,
                centerX = tCenterX,
                centerY = confirmAccept.rect.top - 18f,
                scale = 2,
                r = 1.0f, g = 0.78f, b = 0.35f, a = 1f
            )
            drawButtonFn(confirmAccept, bFontScale)
            drawButtonFn(confirmCancel, bFontScale)
        } else if (permSummary != null && permApprove != null && permDeny != null) {
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = permSummary,
                centerX = tCenterX,
                centerY = permApprove.rect.top - 18f,
                scale = 2,
                r = 0.98f, g = 0.88f, b = 0.45f, a = 1f
            )
            drawButtonFn(permApprove, bFontScale)
            drawButtonFn(permDeny, bFontScale)
        } else if (!banner.isNullOrBlank()) {
            val isRestartNotice = snap.restartBannerText != null && banner.contains(ModRegistry.RESTART_REQUIRED_BANNER)
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = banner.take(56),
                centerX = tCenterX,
                centerY = snap.backButton.rect.top - 20f,
                scale = 2,
                r = if (isRestartNotice) 1.0f else 0.58f,
                g = if (isRestartNotice) 0.82f else 0.94f,
                b = if (isRestartNotice) 0.34f else 0.68f,
                a = 1f
            )
        }

        drawButtonFn(snap.backButton, bFontScale)

        val toast = settingsUiController.activeToast
        if (charcoalRenderer != null && toast != null) {
            charcoalRenderer.renderToast(
                toast = toast,
                frame = frameBounds,
                theme = settingsTheme,
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                fontRenderer = fontRenderer
            )
        }
    }

    companion object {
        const val MIN_FOV = 30f
        const val MAX_FOV = 110f
        const val FOV_STEP = 5f
    }
}
