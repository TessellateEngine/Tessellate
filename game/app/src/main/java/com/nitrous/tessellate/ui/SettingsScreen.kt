package com.nitrous.tessellate.ui

import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.Shader
import com.nitrous.tessellate.input.AndroidInputCapabilities
import com.nitrous.tessellate.input.InputBindingParser
import com.nitrous.tessellate.modding.ModRegistry
import com.nitrous.tessellate.settings.ColorPickerConfig
import com.nitrous.tessellate.settings.ReferenceActionResult
import com.nitrous.tessellate.settings.QualitySettingsRegistrar
import com.nitrous.tessellate.settings.SettingCategory
import com.nitrous.tessellate.settings.SettingControlType
import com.nitrous.tessellate.settings.SettingDefinition
import com.nitrous.tessellate.settings.SettingScreenTarget
import com.nitrous.tessellate.settings.SettingsTabId
import com.nitrous.tessellate.settings.VanillaSettingsRegistrar
import com.nitrous.tessellate.settings.ui.Dim2i
import com.nitrous.tessellate.settings.ui.DropdownSnapshot
import com.nitrous.tessellate.settings.ui.LaidOutGroupHeader
import com.nitrous.tessellate.settings.ui.SettingsLayoutCalculator
import com.nitrous.tessellate.settings.ui.SettingsLayoutMetrics
import com.nitrous.tessellate.settings.ui.SettingsOptionGroup
import com.nitrous.tessellate.settings.ui.SettingsTheme
import com.nitrous.tessellate.settings.ui.SettingsToast
import com.nitrous.tessellate.settings.ui.SettingsUiController
import com.nitrous.tessellate.settings.ui.SettingsUiSnapshot
import com.nitrous.tessellate.settings.ui.SliderControlState
import com.nitrous.tessellate.settings.ui.ThemeColor
import com.nitrous.tessellate.settings.ui.VarianceControlState
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Platform input dialog requests emitted by [SettingsScreen] for keyboard entry on sliders,
 * variance ranges, mod text fields, keybinds, and color pickers (TDD-034.5 §2).
 */
sealed class SettingsInputRequest {
    abstract val settingId: String
    abstract val label: String

    data class NumericValue(
        override val settingId: String,
        override val label: String,
        val currentText: String,
        val min: Double,
        val max: Double,
        val step: Double?,
        val precision: Int,
        val varianceBound: VarianceBound? = null
    ) : SettingsInputRequest()

    data class TextValue(
        override val settingId: String,
        override val label: String,
        val currentText: String
    ) : SettingsInputRequest()

    data class KeybindCapture(
        override val settingId: String,
        override val label: String,
        val currentBinding: String,
        val deviceKind: com.nitrous.tessellate.settings.InputDeviceKind?,
        val hardwarePresent: Boolean
    ) : SettingsInputRequest()

    data class ColorPicker(
        override val settingId: String,
        override val label: String,
        val currentValue: String,
        val config: ColorPickerConfig
    ) : SettingsInputRequest()

    enum class VarianceBound { MIN, MAX }
}

/**
 * Snapshot of the active hover/focus panel showing description and engine-owned
 * qualitative three-axis impact labels (TDD-035.5b §3).
 */
data class SettingHoverPanelSnapshot(
    val settingId: String,
    val title: String,
    val description: String,
    val perfLabel: String,
    val memLabel: String,
    val thermalLabel: String,
    val isQualitativeEstimate: Boolean = true
)

private data class SettingRowSnapshot(
    val definition: SettingDefinition,
    val rowRect: RectF,
    val visualBounds: Dim2i,
    val isFocused: Boolean,
    val isInViewport: Boolean,
    val minusButton: UiButton? = null,
    val valueEditButton: UiButton? = null,
    val plusButton: UiButton? = null,
    val actionButton: UiButton? = null,
    val secondaryActionButton: UiButton? = null,
    val sliderTrackRect: RectF = RectF(),
    val sliderFraction: Float = 0f,
    val varianceMaxFraction: Float = 1f,
    val sliderDisplayText: String = "",
    val toggleState: Boolean = false,
    val colorSwatchHex: String? = null,
    val isLocked: Boolean = false,
    val isStrikethrough: Boolean = false,
    val duplicateWarning: String? = null
)

private data class SettingsRenderSnapshot(
    val activeScreenTarget: SettingScreenTarget,
    val headerTitle: String,
    val titleCenterX: Float,
    val titleCenterY: Float,
    val titleScale: Int,
    val buttonFontScale: Int,
    val frameBounds: Dim2i,
    val uiSnapshot: SettingsUiSnapshot,
    val searchBarRect: Dim2i,
    val searchClearRect: Dim2i,
    val categoryTabButtons: List<Pair<SettingCategory, UiButton>>,
    val tabEntriesWithButtons: List<Pair<com.nitrous.tessellate.settings.ui.SettingsTabEntry, UiButton>>,
    val groupHeaders: List<LaidOutGroupHeader>,
    val rows: List<SettingRowSnapshot>,
    val tabPopoverRect: Dim2i,
    val tabPopoverItems: List<Pair<com.nitrous.tessellate.settings.ui.SettingsTabEntry, Dim2i>>,
    val confirmMessage: String?,
    val confirmAcceptButton: UiButton?,
    val confirmCancelButton: UiButton?,
    val statusBannerText: String?,
    val restartBannerText: String? = null,
    val applyButton: UiButton,
    val undoButton: UiButton,
    val backButton: UiButton,
    val interactiveButtons: List<UiButton>,
    val dropdownSnapshot: DropdownSnapshot = DropdownSnapshot()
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
 * RSO-style Charcoal Settings & Debug Options screen wired directly to [SettingsUiController]
 * and [SettingsTheme] (TDD-034.5 + TDD-034.5.1).
 *
 * Never uses green UI_GUI_WIDGETS textures.
 */
class SettingsScreen(
    private val engine: TessellateEngine
) {
    // Compatibility handles aligned dynamically with "tessellate:fov"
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
        label = "Close",
        enabled = true
    )

    val applyButton = UiButton(
        id = MenuButtonId.SETTINGS_DYNAMIC,
        label = "Apply",
        actionKey = "settings_apply",
        enabled = true
    )

    val undoButton = UiButton(
        id = MenuButtonId.SETTINGS_DYNAMIC,
        label = "Undo",
        actionKey = "settings_undo",
        enabled = true
    )

    val fovSliderRect = RectF()

    @Volatile
    var searchBarRect = RectF()
        private set

    @Volatile
    var isSearchFocused: Boolean = false

    val searchQuery: String
        get() = settingsUiController.searchState.query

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

    @Volatile
    var onInputRequest: ((SettingsInputRequest) -> Unit)? = null

    @Volatile
    var onSearchQueryChanged: ((String) -> Unit)? = null

    @Volatile
    var onSearchFocusRequested: (() -> Unit)? = null

    @Volatile
    var onSearchBarRectChanged: (() -> Unit)? = null

    @Volatile
    var onSlidingToastEnqueued: (() -> Unit)? = null

    private val layoutLock = Any()

    private var surfaceWidth: Int = 1920
    private var surfaceHeight: Int = 1080
    private var isCollapsedTabMenuOpen: Boolean = false
    private var pendingTabScrollToCategoryId: String? = null
    private var lastNotifiedSearchRect: RectF = RectF()

    private val toastLock = Any()
    private var shownToastRef: SettingsToast? = null
    private var toastShownAtMs: Long = 0L

    // Touch & scroll tracking
    private var activePointerId: Int? = null
    private var activeSliderSettingId: String? = null
    private var activeVarianceHandle: SettingsInputRequest.VarianceBound? = null
    private var activeScrollTarget: ScrollTarget = ScrollTarget.NONE
    private var touchStartX: Float = 0f
    private var touchStartY: Float = 0f
    private var lastTouchY: Float = 0f
    private var isScrollingDrag: Boolean = false
    private var pressedButton: UiButton? = null

    private enum class ScrollTarget { NONE, RAIL, PAGE }

    @Volatile
    private var categoryTabButtons: List<Pair<SettingCategory, UiButton>> = emptyList()
    @Volatile
    private var rowItems: List<SettingRowUi> = emptyList()
    @Volatile
    private var interactiveButtons: List<UiButton> = emptyList()

    private val confirmAcceptButton = UiButton(MenuButtonId.SETTINGS_DYNAMIC, "Confirm", actionKey = "confirm_accept")
    private val confirmCancelButton = UiButton(MenuButtonId.SETTINGS_DYNAMIC, "Cancel", actionKey = "confirm_cancel")
    private var undoBaselineSettings: com.nitrous.tessellate.settings.GameSettings? = null

    @Volatile
    var titleCenterX: Float = 960f
        private set
    @Volatile
    var titleCenterY: Float = 44f
        private set
    @Volatile
    var titleScale: Int = 3
        private set
    @Volatile
    var buttonFontScale: Int = 2
        private set

    @Volatile
    private var renderSnapshot: SettingsRenderSnapshot

    init {
        settingsUiController.addToastListener { toast ->
            synchronized(toastLock) {
                shownToastRef = toast
                toastShownAtMs = nowUptimeMs()
            }
            engine.slidingToastManager.enqueueSettingsToast(toast)
            onSlidingToastEnqueued?.invoke()
            rebuildLayout()
        }

        val initialFrame = Dim2i(24, 72, 1872, 920)
        val initialUiSnap = settingsUiController.computeSnapshot(initialFrame)
        renderSnapshot = SettingsRenderSnapshot(
            activeScreenTarget = SettingScreenTarget.SETTINGS,
            headerTitle = "SETTINGS",
            titleCenterX = titleCenterX,
            titleCenterY = titleCenterY,
            titleScale = titleScale,
            buttonFontScale = buttonFontScale,
            frameBounds = initialFrame,
            uiSnapshot = initialUiSnap,
            searchBarRect = initialUiSnap.partition.searchBarRect,
            searchClearRect = Dim2i(0, 0, 0, 0),
            categoryTabButtons = emptyList(),
            tabEntriesWithButtons = emptyList(),
            groupHeaders = emptyList(),
            rows = emptyList(),
            tabPopoverRect = Dim2i(0, 0, 0, 0),
            tabPopoverItems = emptyList(),
            confirmMessage = null,
            confirmAcceptButton = null,
            confirmCancelButton = null,
            statusBannerText = null,
            applyButton = applyButton.copyForSnapshot(),
            undoButton = undoButton.copyForSnapshot(),
            backButton = backButton.copyForSnapshot(),
            interactiveButtons = listOf(applyButton.copyForSnapshot(), undoButton.copyForSnapshot(), backButton.copyForSnapshot())
        )
    }

    fun release() {
        settingsUiController.release()
    }

    private fun nowUptimeMs(): Long = try {
        SystemClock.uptimeMillis()
    } catch (_: Throwable) {
        System.currentTimeMillis()
    }

    fun setScreenTarget(target: SettingScreenTarget) {
        synchronized(layoutLock) {
            if (undoBaselineSettings == null) {
                undoBaselineSettings = engine.currentSettings.copy()
            }
            if (activeScreenTarget != target) {
                activeScreenTarget = target
                activeCategoryId = null
                pendingConfirmationSetting = null
                statusBannerText = null
                activeSliderSettingId = null
                activeVarianceHandle = null
                isCollapsedTabMenuOpen = false
                settingsUiController.dropdownState.dismiss()
                if (target == SettingScreenTarget.DEBUG_OPTIONS) {
                    settingsUiController.setShowDebugTab(true, emitToastNotification = false)
                    settingsUiController.selectTab(SettingsTabId.DEBUG)
                } else {
                    settingsUiController.setShowDebugTab(engine.currentSettings.showDebugTab, emitToastNotification = false)
                    if (settingsUiController.activeTab == SettingsTabId.DEBUG && !engine.currentSettings.showDebugTab) {
                        settingsUiController.selectTab(SettingsTabId.GENERAL)
                    }
                    if (settingsUiController.activeTab == SettingsTabId.EXPERIMENTS && !engine.currentSettings.enableExperiments) {
                        settingsUiController.selectTab(SettingsTabId.GENERAL)
                    }
                }
            } else {
                pendingConfirmationSetting = null
                activeSliderSettingId = null
                activeVarianceHandle = null
                isCollapsedTabMenuOpen = false
                if (target == SettingScreenTarget.SETTINGS && settingsUiController.activeTab == SettingsTabId.CONTROLS) {
                    settingsUiController.refreshHardwarePresence()
                }
            }
            rebuildLayoutLocked()
        }
    }

    fun selectCategory(categoryId: String) {
        val searchCleared: Boolean
        synchronized(layoutLock) {
            activeCategoryId = categoryId
            pendingConfirmationSetting = null
            activeSliderSettingId = null
            activeVarianceHandle = null
            isCollapsedTabMenuOpen = false
            settingsUiController.dropdownState.dismiss()
            searchCleared = settingsUiController.searchState.isActive
            settingsUiController.searchState.clear()

            val cat = engine.settingsRegistry.getCategory(categoryId)
            val targetTab = resolveTabForCategory(cat)
            if (cat?.screen == SettingScreenTarget.DEBUG_OPTIONS) {
                activeScreenTarget = SettingScreenTarget.DEBUG_OPTIONS
                settingsUiController.setShowDebugTab(true, emitToastNotification = false)
                settingsUiController.selectTab(SettingsTabId.DEBUG)
            } else if (targetTab != null) {
                if (targetTab == SettingsTabId.EXPERIMENTS && !settingsUiController.enableExperiments) {
                    settingsUiController.setEnableExperiments(true, emitToastNotification = false)
                }
                if (targetTab == SettingsTabId.DEBUG && !settingsUiController.showDebugTab) {
                    settingsUiController.setShowDebugTab(true, emitToastNotification = false)
                }
                settingsUiController.selectTab(targetTab)
            }
            if (settingsUiController.isGroupCollapsed(categoryId)) {
                settingsUiController.toggleGroupCollapsed(categoryId)
            }
            pendingTabScrollToCategoryId = categoryId
            rebuildLayoutLocked()
        }
        if (searchCleared) {
            onSearchQueryChanged?.invoke("")
        }
    }

    fun setSearchQuery(newQuery: String) {
        var changed = false
        synchronized(layoutLock) {
            if (settingsUiController.searchState.query != newQuery) {
                settingsUiController.searchState.setQuery(newQuery)
                settingsUiController.pageScroll.setOffset(0)
                settingsUiController.dropdownState.dismiss()
                isCollapsedTabMenuOpen = false
                rebuildLayoutLocked()
                changed = true
            }
        }
        if (changed) {
            onSearchQueryChanged?.invoke(newQuery)
        }
    }

    fun handleBackOrEscape(): Boolean {
        var clearedSearch = false
        val handled = synchronized(layoutLock) {
            if (isCollapsedTabMenuOpen) {
                isCollapsedTabMenuOpen = false
                rebuildLayoutLocked()
                return@synchronized true
            }
            val wasSearchActive = settingsUiController.searchState.isActive
            if (settingsUiController.handleEscape()) {
                clearedSearch = wasSearchActive && !settingsUiController.searchState.isActive
                rebuildLayoutLocked()
                return@synchronized true
            }
            if (pendingConfirmationSetting != null) {
                pendingConfirmationSetting = null
                rebuildLayoutLocked()
                return@synchronized true
            }
            false
        }
        if (clearedSearch) {
            onSearchQueryChanged?.invoke("")
        }
        return handled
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

    private fun resolveTabForCategory(category: SettingCategory?): SettingsTabId? {
        if (category == null) return null
        if (category.tabId != null) return category.tabId
        return when (category.id) {
            VanillaSettingsRegistrar.CAT_GENERAL -> SettingsTabId.GENERAL
            VanillaSettingsRegistrar.CAT_VIDEO -> SettingsTabId.GRAPHICS
            QualitySettingsRegistrar.CAT_QUALITY_LEAVES,
            QualitySettingsRegistrar.CAT_QUALITY_DISTANT_VIEW_BASIC,
            QualitySettingsRegistrar.CAT_QUALITY_DISTANT_VIEW_ADVANCED,
            QualitySettingsRegistrar.CAT_QUALITY_OTHER,
            QualitySettingsRegistrar.CAT_QUALITY_LOD_ROT -> SettingsTabId.QUALITY
            VanillaSettingsRegistrar.CAT_ACCESSIBILITY -> SettingsTabId.ACCESSIBILITY
            VanillaSettingsRegistrar.CAT_CONTROLS,
            VanillaSettingsRegistrar.CAT_CONTROLS_KEYBOARD,
            VanillaSettingsRegistrar.CAT_CONTROLS_MOUSE,
            VanillaSettingsRegistrar.CAT_CONTROLS_CONTROLLER -> SettingsTabId.CONTROLS
            VanillaSettingsRegistrar.CAT_CULLING -> SettingsTabId.CULLING
            VanillaSettingsRegistrar.CAT_AUDIO -> SettingsTabId.AUDIO
            VanillaSettingsRegistrar.CAT_EXPERIMENTS -> SettingsTabId.EXPERIMENTS
            VanillaSettingsRegistrar.CAT_DEBUG_RENDERING,
            VanillaSettingsRegistrar.CAT_PLAYER_CHEATS,
            VanillaSettingsRegistrar.CAT_DEBUG_ACTIONS,
            VanillaSettingsRegistrar.CAT_DEBUG_LOGGING -> SettingsTabId.DEBUG
            else -> if (category.screen == SettingScreenTarget.DEBUG_OPTIONS) {
                SettingsTabId.DEBUG
            } else {
                SettingsTabId.MISCELLANEOUS
            }
        }
    }

    private fun syncControllerGroupsFromRegistryLocked() {
        val registry = engine.settingsRegistry
        settingsUiController.clearGroups()

        val allCategories = (registry.getCategories(SettingScreenTarget.SETTINGS, includeEmpty = false) +
            registry.getCategories(SettingScreenTarget.DEBUG_OPTIONS, includeEmpty = false))
            .distinctBy { it.id }

        for (cat in allCategories) {
            val tabId = resolveTabForCategory(cat) ?: SettingsTabId.MISCELLANEOUS
            val visibleDefs = registry.getSettingsForCategory(cat.id, visibleOnly = true)
            if (visibleDefs.isEmpty()) continue
            settingsUiController.registerGroup(
                SettingsOptionGroup(
                    id = cat.id,
                    tabId = tabId,
                    label = cat.label,
                    options = visibleDefs,
                    isCollapsible = cat.collapsible,
                    deviceKind = cat.deviceKind
                )
            )
        }
    }

    internal fun computeResponsiveMetricsLocked(frameW: Int, frameH: Int): SettingsLayoutMetrics {
        // TDD-035e §8: wider landscape frame, taller readable visual rows/checkboxes while strictly
        // preserving >=48dp touch hitboxes (TouchTargetDp).
        val maxRailPx = minOf(
            CharcoalSettingsRenderer.DESKTOP_RAIL_MAX_WIDTH,
            (frameW * CharcoalSettingsRenderer.RAIL_MAX_RATIO_PERCENT) / 100
        ).coerceAtLeast(180)
        val railPercent = ((maxRailPx * 100) / frameW.coerceAtLeast(1)).coerceIn(1, CharcoalSettingsRenderer.RAIL_MAX_RATIO_PERCENT)
        return SettingsLayoutMetrics(
            tabRailPercent = railPercent,
            tabRailMinWidth = 180,
            pageFrameMinWidth = 340,
            frameMinWidth = 520,
            frameMaxWidth = CharcoalSettingsRenderer.CONTENT_MAX_WIDTH,
            frameMinHeight = 320,
            frameMaxHeight = 720,
            tabHeaderHeight = CharcoalSettingsRenderer.TAB_HEADER_HEIGHT,
            tabHeight = CharcoalSettingsRenderer.TOUCH_TARGET_DP,
            tabHeaderPadding = CharcoalSettingsRenderer.GROUP_PADDING,
            optionGroupLabelHeight = CharcoalSettingsRenderer.TAB_HEADER_HEIGHT,
            optionGroupLabelTopOffset = 4,
            optionGroupPadding = CharcoalSettingsRenderer.GROUP_PADDING,
            optionRowHeight = CharcoalSettingsRenderer.VISUAL_ROW_HEIGHT,
            controlInteractionBounds = CharcoalSettingsRenderer.TOUCH_TARGET_DP,
            optionRowSpacing = 8,
            overlayMinTouchSize = CharcoalSettingsRenderer.TOUCH_TARGET_DP,
            searchBarHeight = CharcoalSettingsRenderer.TOUCH_TARGET_DP,
            scrollbarWidth = 6,
            minScrollbarThumbHeight = 18,
            framePadding = 12,
            checkboxVisualSize = CharcoalSettingsRenderer.VISUAL_CHECKBOX_SIZE,
            labelFontScale = if (frameW >= 880) 1.5f else 1.25f,
            isMobileTouch = true
        )
    }

    private fun rebuildLayoutLocked() {
        val w = surfaceWidth.toFloat().coerceAtLeast(1f)
        val h = surfaceHeight.toFloat().coerceAtLeast(1f)

        val currentTarget = activeScreenTarget
        val headerTitle = if (currentTarget == SettingScreenTarget.DEBUG_OPTIONS) {
            "Debug Options"
        } else {
            ""
        }

        // RSO silhouette: wider landscape-proportioned frame, crisp search bar above, Apply/Undo/Close below
        val contentMaxW = CharcoalSettingsRenderer.CONTENT_MAX_WIDTH
        val outerPadX = (w * 0.02f).roundToInt().coerceIn(8, 24)
        val minFrameW = minOf(surfaceWidth, 520)
        val frameW = (surfaceWidth - outerPadX * 2).coerceIn(minFrameW, contentMaxW)
        val frameX = ((surfaceWidth - frameW) / 2).coerceAtLeast(0)

        titleScale = 2
        buttonFontScale = if (frameW >= 880) 2 else 1

        titleCenterX = (frameX + frameW / 2).toFloat()
        titleCenterY = 20f

        val pendingConfirm = pendingConfirmationSetting
        val restartBanner = engine.modRegistry.restartBannerMessage
        val rawStatus = statusBannerText?.takeIf { it.isNotBlank() }
        val banner = when {
            rawStatus != null && restartBanner != null -> "$rawStatus | $restartBanner"
            rawStatus != null -> rawStatus
            else -> restartBanner
        }

        val extraBannerSpace = when {
            pendingConfirm != null -> 76f
            !banner.isNullOrBlank() -> 26f
            else -> 0f
        }

        val footerHeight = 48f
        val footerTop = h - footerHeight - 10f
        val actionBtnW = (frameW * 0.16f).coerceIn(96f, 140f)
        val actionGap = 8f
        val closeRight = (frameX + frameW).toFloat()
        backButton.rect.set(closeRight - actionBtnW, footerTop, closeRight, footerTop + footerHeight)
        val undoRight = backButton.rect.left - actionGap
        undoButton.rect.set(undoRight - actionBtnW, footerTop, undoRight, footerTop + footerHeight)
        val applyRight = undoButton.rect.left - actionGap
        applyButton.rect.set(applyRight - actionBtnW, footerTop, applyRight, footerTop + footerHeight)

        val applyBtnSnapshot = applyButton.copyForSnapshot().apply { isHovered = false }
        val undoBtnSnapshot = undoButton.copyForSnapshot().apply { isHovered = false }
        val backBtnSnapshot = backButton.copyForSnapshot().apply { isHovered = false }

        val frameTop = if (currentTarget == SettingScreenTarget.DEBUG_OPTIONS) 34 else 12
        val frameBottom = (footerTop - extraBannerSpace - 8f).roundToInt().coerceAtLeast(frameTop + 160)
        val frameBounds = Dim2i(
            x = frameX,
            y = frameTop,
            width = frameW,
            height = (frameBottom - frameTop).coerceAtLeast(160)
        )

        syncControllerGroupsFromRegistryLocked()
        settingsUiController.metrics = computeResponsiveMetricsLocked(frameBounds.width, frameBounds.height)

        if (currentTarget == SettingScreenTarget.DEBUG_OPTIONS && settingsUiController.activeTab != SettingsTabId.DEBUG) {
            settingsUiController.setShowDebugTab(true, emitToastNotification = false)
            settingsUiController.selectTab(SettingsTabId.DEBUG)
        }

        // Handle pending scroll-to-category before taking final snapshot
        val targetCatId = pendingTabScrollToCategoryId
        pendingTabScrollToCategoryId = null
        var uiSnap = settingsUiController.computeSnapshot(frameBounds)
        if (targetCatId != null && !uiSnap.isSearchMode) {
            val hdr = uiSnap.groupHeaders.firstOrNull { it.group.id == targetCatId }
            if (hdr != null) {
                val relTop = hdr.bounds.y - uiSnap.partition.pageRect.y + uiSnap.pageScrollOffset
                settingsUiController.pageScroll.setOffset(relTop.coerceAtLeast(0))
                uiSnap = settingsUiController.computeSnapshot(frameBounds)
            }
        }

        val registry = engine.settingsRegistry
        val compatCategories = (registry.getCategories(SettingScreenTarget.SETTINGS, includeEmpty = false) +
            registry.getCategories(SettingScreenTarget.DEBUG_OPTIONS, includeEmpty = false))
            .distinctBy { it.id }
        val publishedTabs = compatCategories.map { cat ->
            val btn = UiButton(
                id = MenuButtonId.SETTINGS_DYNAMIC,
                label = cat.label,
                enabled = true,
                isSelected = (cat.id == activeCategoryId || resolveTabForCategory(cat) == uiSnap.activeTab),
                actionKey = "cat:${cat.id}"
            )
            cat to btn
        }

        val newInteractive = mutableListOf<UiButton>()

        // Search bar + clear button
        val searchRect = uiSnap.partition.searchBarRect
        val searchClearRect = if (uiSnap.isSearchMode) {
            val clearSize = 48.coerceAtMost(searchRect.height)
            Dim2i(searchRect.right - clearSize - 2, searchRect.y + (searchRect.height - clearSize) / 2, clearSize, clearSize)
        } else {
            Dim2i(0, 0, 0, 0)
        }
        val activeSearchTouchW = (searchRect.width - if (searchClearRect.isEmpty) 0 else searchClearRect.width + 4).coerceAtLeast(1)
        val newSearchRect = RectF(
            searchRect.x.toFloat(),
            searchRect.y.toFloat(),
            (searchRect.x + activeSearchTouchW).toFloat(),
            searchRect.bottom.toFloat()
        )
        searchBarRect = newSearchRect
        if (newSearchRect != lastNotifiedSearchRect) {
            lastNotifiedSearchRect = RectF(newSearchRect)
            onSearchBarRectChanged?.invoke()
        }
        if (!searchClearRect.isEmpty) {
            newInteractive.add(
                UiButton(
                    id = MenuButtonId.SETTINGS_DYNAMIC,
                    label = "X",
                    actionKey = "search_clear"
                ).apply {
                    rect.set(
                        searchClearRect.x.toFloat(),
                        searchClearRect.y.toFloat(),
                        searchClearRect.right.toFloat(),
                        searchClearRect.bottom.toFloat()
                    )
                }
            )
        } else {
            newInteractive.add(
                UiButton(
                    id = MenuButtonId.SETTINGS_DYNAMIC,
                    label = "",
                    actionKey = "search_focus"
                ).apply {
                    rect.set(searchBarRect)
                }
            )
        }

        // Left rail tabs (or collapsed selector button)
        val tabEntryButtons = mutableListOf<Pair<com.nitrous.tessellate.settings.ui.SettingsTabEntry, UiButton>>()
        if (!uiSnap.partition.isRailCollapsed) {
            val railRect = uiSnap.partition.railRect
            for (tab in uiSnap.tabs) {
                val btn = UiButton(
                    id = MenuButtonId.SETTINGS_DYNAMIC,
                    label = tab.label,
                    enabled = true,
                    isSelected = tab.isSelected,
                    actionKey = "tab:${tab.tabId.wireId}"
                ).apply {
                    val clippedTop = maxOf(tab.bounds.y, railRect.y)
                    val clippedBottom = minOf(tab.bounds.bottom, railRect.bottom)
                    if (clippedBottom > clippedTop) {
                        rect.set(tab.bounds.x.toFloat(), clippedTop.toFloat(), tab.bounds.right.toFloat(), clippedBottom.toFloat())
                    }
                }
                tabEntryButtons.add(tab to btn)
                if (!btn.rect.isEmpty) {
                    newInteractive.add(btn)
                }
            }
        } else {
            val selRect = uiSnap.partition.collapsedRailSelectorRect
            newInteractive.add(
                UiButton(
                    id = MenuButtonId.SETTINGS_DYNAMIC,
                    label = "Tab: ${uiSnap.activeTab.displayName} v",
                    actionKey = "toggle_tab_popover"
                ).apply {
                    rect.set(selRect.x.toFloat(), selRect.y.toFloat(), selRect.right.toFloat(), selRect.bottom.toFloat())
                }
            )
        }

        // Collapsed tab picker popover items
        var tabPopoverRect = Dim2i(0, 0, 0, 0)
        val tabPopoverItems = mutableListOf<Pair<com.nitrous.tessellate.settings.ui.SettingsTabEntry, Dim2i>>()
        if (isCollapsedTabMenuOpen && uiSnap.partition.isRailCollapsed) {
            val itemH = 48
            val visTabs = uiSnap.tabs
            tabPopoverRect = SettingsLayoutCalculator.computePopoverRect(
                anchor = uiSnap.partition.collapsedRailSelectorRect,
                itemCount = visTabs.size,
                itemHeight = itemH,
                frameBounds = frameBounds
            )
            for ((idx, tab) in visTabs.withIndex()) {
                val ir = Dim2i(tabPopoverRect.x, tabPopoverRect.y + idx * itemH, tabPopoverRect.width, itemH)
                tabPopoverItems.add(tab to ir)
            }
        }

        // Group header buttons (for collapsible headers inside viewport)
        val pageRect = uiSnap.partition.pageRect
        if (!uiSnap.isSearchMode) {
            for (hdr in uiSnap.groupHeaders) {
                if (!hdr.isInViewport || !hdr.group.isCollapsible) continue
                val clippedTop = maxOf(hdr.touchBounds.y, pageRect.y)
                val clippedBottom = minOf(hdr.touchBounds.bottom, pageRect.bottom)
                if (clippedBottom > clippedTop) {
                    newInteractive.add(
                        UiButton(
                            id = MenuButtonId.SETTINGS_DYNAMIC,
                            label = hdr.group.label,
                            actionKey = "group:${hdr.group.id}"
                        ).apply {
                            rect.set(hdr.touchBounds.x.toFloat(), clippedTop.toFloat(), hdr.touchBounds.right.toFloat(), clippedBottom.toFloat())
                        }
                    )
                }
            }
        }

        // Rows
        val newRows = mutableListOf<SettingRowUi>()
        val newRowSnapshots = mutableListOf<SettingRowSnapshot>()
        var hasVisibleFovRow = false
        val keybindManager = settingsUiController.getKeybindManager()
        val dupWarnings = keybindManager.getDuplicateWarnings()

        for (laidRow in uiSnap.rows) {
            val def = laidRow.definition
            val tb = laidRow.touchBounds
            val vb = laidRow.visualBounds
            val rowRectF = RectF(tb.x.toFloat(), tb.y.toFloat(), tb.right.toFloat(), tb.bottom.toFloat())

            val rowInInteractiveView = tb.bottom > pageRect.y && tb.y < pageRect.bottom
            val clipTop = maxOf(tb.y, pageRect.y).toFloat()
            val clipBottom = minOf(tb.bottom, pageRect.bottom).toFloat()

            fun clampButtonToPage(btn: UiButton, fullLeft: Float, fullRight: Float) {
                if (rowInInteractiveView && clipBottom > clipTop) {
                    btn.rect.set(fullLeft, clipTop, fullRight, clipBottom)
                } else {
                    btn.rect.setEmpty()
                }
            }

            val controlAreaWidth = (tb.width * 0.48f).coerceIn(220f, 520f)
            val controlLeft = (tb.right - controlAreaWidth - 8f).coerceAtLeast(tb.x + 120f)
            val controlRight = (tb.right - 8f)
            val simdLocked = resolveSimdLockReason(def.id) != null
            val rowStruck = laidRow.isStruck || simdLocked

            when (def.controlType) {
                SettingControlType.SLIDER -> {
                    val isFov = (def.id == "tessellate:fov")
                    if (isFov) hasVisibleFovRow = true

                    val stepSize = 48f
                    val gap = 6f
                    val valueBoxW = 64f
                    val trackWidth = (controlRight - controlLeft - stepSize * 2f - valueBoxW - gap * 3f).coerceAtLeast(64f)

                    val minusSnap = UiButton(
                        id = if (isFov) MenuButtonId.SETTINGS_FOV_MINUS else MenuButtonId.SETTINGS_DYNAMIC,
                        label = "-",
                        actionKey = "slider_minus:${def.id}"
                    )
                    clampButtonToPage(minusSnap, controlLeft, controlLeft + stepSize)
                    if (isFov) {
                        fovMinusButton.rect.set(minusSnap.rect)
                        fovMinusButton.actionKey = minusSnap.actionKey
                    }

                    val trackLeft = controlLeft + stepSize + gap
                    val trackSnapRect = RectF(trackLeft, vb.y.toFloat(), trackLeft + trackWidth, vb.bottom.toFloat())
                    if (isFov) {
                        fovSliderRect.set(trackSnapRect)
                    }

                    val valueLeft = trackSnapRect.right + gap
                    val min = def.min ?: 0.0
                    val max = def.max ?: 100.0
                    val current = (registry.getValue(def.id) as? Number)?.toDouble() ?: (def.defaultValue as? Number)?.toDouble() ?: min
                    val fraction = ((current - min) / (max - min).coerceAtLeast(1e-5)).toFloat().coerceIn(0f, 1f)
                    val formatted = registry.formatValueDisplay(def.id)

                    val editSnap = UiButton(
                        id = MenuButtonId.SETTINGS_DYNAMIC,
                        label = formatted,
                        actionKey = "edit_num:${def.id}"
                    )
                    clampButtonToPage(editSnap, valueLeft, valueLeft + valueBoxW)

                    val plusLeft = valueLeft + valueBoxW + gap
                    val plusSnap = UiButton(
                        id = if (isFov) MenuButtonId.SETTINGS_FOV_PLUS else MenuButtonId.SETTINGS_DYNAMIC,
                        label = "+",
                        actionKey = "slider_plus:${def.id}"
                    )
                    clampButtonToPage(plusSnap, plusLeft, (plusLeft + stepSize).coerceAtMost(controlRight))
                    if (isFov) {
                        fovPlusButton.rect.set(plusSnap.rect)
                        fovPlusButton.actionKey = plusSnap.actionKey
                    }

                    if (!minusSnap.rect.isEmpty) newInteractive.add(minusSnap)
                    if (!editSnap.rect.isEmpty) newInteractive.add(editSnap)
                    if (!plusSnap.rect.isEmpty) newInteractive.add(plusSnap)

                    newRows.add(
                        SettingRowUi(
                            definition = def,
                            minusButton = minusSnap,
                            plusButton = plusSnap,
                            sliderTrackRect = RectF(trackSnapRect),
                            rowRect = RectF(rowRectF)
                        )
                    )
                    newRowSnapshots.add(
                        SettingRowSnapshot(
                            definition = def,
                            rowRect = rowRectF,
                            visualBounds = vb,
                            isFocused = laidRow.isFocused,
                            isInViewport = laidRow.isInViewport,
                            minusButton = minusSnap,
                            valueEditButton = editSnap,
                            plusButton = plusSnap,
                            sliderTrackRect = trackSnapRect,
                            sliderFraction = fraction,
                            sliderDisplayText = if (isFov) "FOV: $formatted" else formatted,
                            isLocked = rowStruck,
                            isStrikethrough = rowStruck
                        )
                    )
                }

                SettingControlType.VARIANCE -> {
                    val min = def.min ?: 0.0
                    val max = def.max ?: 100.0
                    val (curMin, curMax) = parseVariancePair(registry.getValue(def.id)?.toString(), min, max)
                    val span = (max - min).coerceAtLeast(1e-5)
                    val minF = ((curMin - min) / span).toFloat().coerceIn(0f, 1f)
                    val maxF = ((curMax - min) / span).toFloat().coerceIn(minF, 1f)

                    val editW = 62f
                    val gap = 6f
                    val trackW = (controlRight - controlLeft - editW * 2f - gap * 2f).coerceAtLeast(60f)
                    val minBtn = UiButton(MenuButtonId.SETTINGS_DYNAMIC, formatNum(curMin, def.precision), actionKey = "edit_var_min:${def.id}")
                    clampButtonToPage(minBtn, controlLeft, controlLeft + editW)
                    val trackRect = RectF(controlLeft + editW + gap, vb.y.toFloat(), controlLeft + editW + gap + trackW, vb.bottom.toFloat())
                    val maxBtn = UiButton(MenuButtonId.SETTINGS_DYNAMIC, formatNum(curMax, def.precision), actionKey = "edit_var_max:${def.id}")
                    clampButtonToPage(maxBtn, trackRect.right + gap, controlRight)

                    if (!minBtn.rect.isEmpty) newInteractive.add(minBtn)
                    if (!maxBtn.rect.isEmpty) newInteractive.add(maxBtn)

                    newRows.add(SettingRowUi(definition = def, actionButton = minBtn, sliderTrackRect = trackRect, rowRect = rowRectF))
                    newRowSnapshots.add(
                        SettingRowSnapshot(
                            definition = def,
                            rowRect = rowRectF,
                            visualBounds = vb,
                            isFocused = laidRow.isFocused,
                            isInViewport = laidRow.isInViewport,
                            valueEditButton = minBtn,
                            secondaryActionButton = maxBtn,
                            sliderTrackRect = trackRect,
                            sliderFraction = minF,
                            varianceMaxFraction = maxF,
                            sliderDisplayText = "${formatNum(curMin, def.precision)}..${formatNum(curMax, def.precision)}",
                            isLocked = rowStruck,
                            isStrikethrough = rowStruck
                        )
                    )
                }

                SettingControlType.TOGGLE -> {
                    val isOn = registry.getValue(def.id) as? Boolean ?: false
                    val btn = UiButton(
                        id = MenuButtonId.SETTINGS_DYNAMIC,
                        label = if (isOn) "ON" else "OFF",
                        actionKey = "control:${def.id}"
                    )
                    val toggleW = 112f.coerceAtMost(controlAreaWidth)
                    clampButtonToPage(btn, controlRight - toggleW, controlRight)
                    if (!btn.rect.isEmpty) newInteractive.add(btn)

                    newRows.add(SettingRowUi(definition = def, actionButton = btn, rowRect = rowRectF))
                    newRowSnapshots.add(
                        SettingRowSnapshot(
                            definition = def,
                            rowRect = rowRectF,
                            visualBounds = vb,
                            isFocused = laidRow.isFocused,
                            isInViewport = laidRow.isInViewport,
                            actionButton = btn,
                            toggleState = isOn,
                            isLocked = rowStruck,
                            isStrikethrough = rowStruck
                        )
                    )
                }

                SettingControlType.SELECTOR,
                SettingControlType.CYCLING -> {
                    val valueText = registry.formatValueDisplay(def.id)
                    val btn = UiButton(
                        id = MenuButtonId.SETTINGS_DYNAMIC,
                        label = valueText,
                        actionKey = "control:${def.id}"
                    )
                    clampButtonToPage(btn, controlLeft, controlRight)
                    if (!btn.rect.isEmpty) newInteractive.add(btn)

                    newRows.add(SettingRowUi(definition = def, actionButton = btn, rowRect = rowRectF))
                    newRowSnapshots.add(
                        SettingRowSnapshot(
                            definition = def,
                            rowRect = rowRectF,
                            visualBounds = vb,
                            isFocused = laidRow.isFocused,
                            isInViewport = laidRow.isInViewport,
                            actionButton = btn,
                            isLocked = rowStruck,
                            isStrikethrough = rowStruck
                        )
                    )
                }

                SettingControlType.DROPDOWN -> {
                    val valueText = registry.formatValueDisplay(def.id)
                    val btn = UiButton(
                        id = MenuButtonId.SETTINGS_DYNAMIC,
                        label = "$valueText v",
                        actionKey = "dropdown:${def.id}"
                    )
                    clampButtonToPage(btn, controlLeft, controlRight)
                    if (!btn.rect.isEmpty) newInteractive.add(btn)

                    newRows.add(SettingRowUi(definition = def, actionButton = btn, rowRect = rowRectF))
                    newRowSnapshots.add(
                        SettingRowSnapshot(
                            definition = def,
                            rowRect = rowRectF,
                            visualBounds = vb,
                            isFocused = laidRow.isFocused,
                            isInViewport = laidRow.isInViewport,
                            actionButton = btn,
                            isLocked = rowStruck,
                            isStrikethrough = rowStruck
                        )
                    )
                }

                SettingControlType.BUTTON -> {
                    val btn = UiButton(
                        id = MenuButtonId.SETTINGS_DYNAMIC,
                        label = def.label,
                        actionKey = "control:${def.id}"
                    )
                    val btnW = (tb.width * 0.68f).coerceIn(200f, tb.width - 24f)
                    val btnLeft = tb.centerX - btnW * 0.5f
                    clampButtonToPage(btn, btnLeft, btnLeft + btnW)
                    if (!btn.rect.isEmpty) newInteractive.add(btn)

                    newRows.add(SettingRowUi(definition = def, actionButton = btn, rowRect = rowRectF))
                    newRowSnapshots.add(
                        SettingRowSnapshot(
                            definition = def,
                            rowRect = rowRectF,
                            visualBounds = vb,
                            isFocused = laidRow.isFocused,
                            isInViewport = laidRow.isInViewport,
                            actionButton = btn,
                            isLocked = rowStruck,
                            isStrikethrough = rowStruck
                        )
                    )
                }

                SettingControlType.KEYBIND -> {
                    val valueText = registry.formatValueDisplay(def.id).ifBlank { "Unbound" }
                    val devicePresent = def.keybindDevice?.let { settingsUiController.hardwarePresence.isPresent(it) } ?: true
                    val label = if (!devicePresent) "$valueText (no hw)" else valueText
                    val btn = UiButton(
                        id = MenuButtonId.SETTINGS_DYNAMIC,
                        label = label,
                        actionKey = "keybind:${def.id}"
                    )
                    clampButtonToPage(btn, controlLeft, controlRight)
                    if (!btn.rect.isEmpty) newInteractive.add(btn)

                    newRows.add(SettingRowUi(definition = def, actionButton = btn, rowRect = rowRectF))
                    val dupList = dupWarnings[def.id]
                        ?: if (def.referenceId.startsWith("Keybind.")) dupWarnings[def.referenceId.removePrefix("Keybind.")] else null
                    newRowSnapshots.add(
                        SettingRowSnapshot(
                            definition = def,
                            rowRect = rowRectF,
                            visualBounds = vb,
                            isFocused = laidRow.isFocused,
                            isInViewport = laidRow.isInViewport,
                            actionButton = btn,
                            isLocked = rowStruck,
                            isStrikethrough = rowStruck,
                            duplicateWarning = dupList?.takeIf { it.isNotEmpty() }?.let { "Shared: ${it.joinToString()}" }
                        )
                    )
                }

                SettingControlType.TEXT_FIELD -> {
                    val allowed = def.isTextFieldAllowed
                    val valueText = if (allowed) {
                        registry.getValue(def.id)?.toString().orEmpty().ifBlank { "Tap to edit" }
                    } else {
                        "Mod-only"
                    }
                    val btn = UiButton(
                        id = MenuButtonId.SETTINGS_DYNAMIC,
                        label = valueText,
                        enabled = allowed,
                        actionKey = "textfield:${def.id}"
                    )
                    clampButtonToPage(btn, controlLeft, controlRight)
                    if (!btn.rect.isEmpty) newInteractive.add(btn)

                    newRows.add(SettingRowUi(definition = def, actionButton = btn, rowRect = rowRectF))
                    newRowSnapshots.add(
                        SettingRowSnapshot(
                            definition = def,
                            rowRect = rowRectF,
                            visualBounds = vb,
                            isFocused = laidRow.isFocused,
                            isInViewport = laidRow.isInViewport,
                            actionButton = btn,
                            isLocked = rowStruck,
                            isStrikethrough = rowStruck
                        )
                    )
                }

                SettingControlType.COLOR_PICKER -> {
                    val rawColor = registry.getValue(def.id)?.toString().orEmpty().ifBlank { "#FFFFFFFF" }
                    val btn = UiButton(
                        id = MenuButtonId.SETTINGS_DYNAMIC,
                        label = rawColor.take(11),
                        actionKey = "colorpicker:${def.id}"
                    )
                    clampButtonToPage(btn, controlLeft, controlRight)
                    if (!btn.rect.isEmpty) newInteractive.add(btn)

                    newRows.add(SettingRowUi(definition = def, actionButton = btn, rowRect = rowRectF))
                    newRowSnapshots.add(
                        SettingRowSnapshot(
                            definition = def,
                            rowRect = rowRectF,
                            visualBounds = vb,
                            isFocused = laidRow.isFocused,
                            isInViewport = laidRow.isInViewport,
                            actionButton = btn,
                            isLocked = rowStruck,
                            isStrikethrough = rowStruck,
                            colorSwatchHex = rawColor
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

        // Optional confirmation dialog
        var confirmMessage: String? = null
        var confirmAcceptSnap: UiButton? = null
        var confirmCancelSnap: UiButton? = null

        if (pendingConfirm != null) {
            val bannerTop = footerTop - 60f
            val btnW = 140f
            val btnH = 48f
            confirmAcceptButton.rect.set(titleCenterX - btnW - 8f, bannerTop, titleCenterX - 8f, bannerTop + btnH)
            confirmCancelButton.rect.set(titleCenterX + 8f, bannerTop, titleCenterX + btnW + 8f, bannerTop + btnH)
            confirmMessage = pendingConfirm.confirmationMessage ?: "Confirm ${pendingConfirm.label}?"
            confirmAcceptSnap = confirmAcceptButton.copyForSnapshot().apply { isHovered = false }
            confirmCancelSnap = confirmCancelButton.copyForSnapshot().apply { isHovered = false }
            newInteractive.add(confirmAcceptSnap)
            newInteractive.add(confirmCancelSnap)
        }

        newInteractive.add(applyBtnSnapshot)
        newInteractive.add(undoBtnSnapshot)
        newInteractive.add(backBtnSnapshot)

        val publishedInteractive = newInteractive.toList()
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
            frameBounds = frameBounds,
            uiSnapshot = uiSnap,
            searchBarRect = searchRect,
            searchClearRect = searchClearRect,
            categoryTabButtons = publishedTabs,
            tabEntriesWithButtons = tabEntryButtons,
            groupHeaders = uiSnap.groupHeaders,
            rows = newRowSnapshots,
            tabPopoverRect = tabPopoverRect,
            tabPopoverItems = tabPopoverItems,
            confirmMessage = confirmMessage,
            confirmAcceptButton = confirmAcceptSnap,
            confirmCancelButton = confirmCancelSnap,
            statusBannerText = banner,
            restartBannerText = restartBanner,
            applyButton = applyBtnSnapshot,
            undoButton = undoBtnSnapshot,
            backButton = backBtnSnapshot,
            interactiveButtons = publishedInteractive,
            dropdownSnapshot = settingsUiController.dropdownState.snapshot()
        )
    }

    fun clearHoverStates() {
        synchronized(layoutLock) {
            renderSnapshot.interactiveButtons.forEach { it.isHovered = false }
            applyButton.isHovered = false
            undoButton.isHovered = false
            backButton.isHovered = false
            fovMinusButton.isHovered = false
            fovPlusButton.isHovered = false
            confirmAcceptButton.isHovered = false
            confirmCancelButton.isHovered = false
            activePointerId = null
            activeSliderSettingId = null
            activeVarianceHandle = null
            activeScrollTarget = ScrollTarget.NONE
            isScrollingDrag = false
            pressedButton = null
        }
    }

    /**
     * Full RSO touch controller handling:
     * - active dropdown & collapsed tab popovers (item select / outside click dismiss)
     * - horizontal slider & dual-handle variance dragging
     * - vertical drag scrolling on independent left rail and right page
     * - tap-on-release activation for tabs, group headers, toggles, dropdowns, keybinds, color pickers, search bar, Back
     */
    fun handleTouchEvent(event: MotionEvent): Boolean {
        if (event.pointerCount <= 0) return false
        val action = event.actionMasked
        val actionIndex = event.actionIndex

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (actionIndex !in 0 until event.pointerCount) return false
                val pointerId = event.getPointerId(actionIndex)
                val x = event.getX(actionIndex)
                val y = event.getY(actionIndex)
                val snap = renderSnapshot

                // 1. Collapsed tab picker popover consumes first if open
                if (!snap.tabPopoverRect.isEmpty) {
                    val xi = x.toInt()
                    val yi = y.toInt()
                    val hitTab = snap.tabPopoverItems.firstOrNull { it.second.contains(xi, yi) }
                    var searchCleared = false
                    synchronized(layoutLock) {
                        isCollapsedTabMenuOpen = false
                        if (hitTab != null) {
                            searchCleared = settingsUiController.searchState.isActive
                            settingsUiController.searchState.clear()
                            settingsUiController.selectTab(hitTab.first.tabId)
                        }
                        rebuildLayoutLocked()
                    }
                    if (searchCleared) {
                        onSearchQueryChanged?.invoke("")
                    }
                    return true
                }

                // 2. Active setting dropdown popover consumes first if open
                var dropdownConsumed = false
                var dropdownSelection: Pair<String, String>? = null
                synchronized(layoutLock) {
                    val dd = settingsUiController.dropdownState
                    if (dd.isOpen) {
                        val openSettingId = dd.openSettingId
                        val (handled, selectedVal) = dd.handlePointerDown(x.toInt(), y.toInt())
                        if (handled) {
                            dropdownConsumed = true
                            if (openSettingId != null && selectedVal != null) {
                                dropdownSelection = openSettingId to selectedVal
                            }
                            rebuildLayoutLocked()
                        }
                    }
                }
                if (dropdownConsumed) {
                    dropdownSelection?.let { (id, v) ->
                        engine.settingsRegistry.setValue(id, v, persist = true)
                        rebuildLayout()
                    }
                    return true
                }

                if (activePointerId != null) return true
                activePointerId = pointerId
                touchStartX = x
                touchStartY = y
                lastTouchY = y
                isScrollingDrag = false
                activeSliderSettingId = null
                activeVarianceHandle = null
                pressedButton = null

                // Check horizontal slider / variance track hit inside viewport
                val pageRect = snap.uiSnapshot.partition.pageRect
                if (pageRect.contains(x.toInt(), y.toInt())) {
                    val sliderRow = snap.rows.firstOrNull { row ->
                        row.isInViewport &&
                            (row.definition.controlType == SettingControlType.SLIDER || row.definition.controlType == SettingControlType.VARIANCE) &&
                            !row.sliderTrackRect.isEmpty &&
                            row.sliderTrackRect.contains(x, y)
                    }
                    if (sliderRow != null) {
                        if (checkStrikeThroughAndNotify(sliderRow.definition.id)) {
                            activePointerId = null
                            return true
                        }
                        activeSliderSettingId = sliderRow.definition.id
                        if (sliderRow.definition.controlType == SettingControlType.VARIANCE) {
                            val midFrac = (sliderRow.sliderFraction + sliderRow.varianceMaxFraction) * 0.5f
                            val tapFrac = ((x - sliderRow.sliderTrackRect.left) / sliderRow.sliderTrackRect.width().coerceAtLeast(1f)).coerceIn(0f, 1f)
                            activeVarianceHandle = if (tapFrac <= midFrac) {
                                SettingsInputRequest.VarianceBound.MIN
                            } else {
                                SettingsInputRequest.VarianceBound.MAX
                            }
                            applyVarianceDragValue(sliderRow.definition, sliderRow.sliderTrackRect, x, activeVarianceHandle!!)
                        } else {
                            applySliderDragValue(sliderRow.definition, sliderRow.sliderTrackRect, x)
                        }
                        return true
                    }
                }

                activeScrollTarget = when {
                    !snap.uiSnapshot.partition.isRailCollapsed && snap.uiSnapshot.partition.railRect.contains(x.toInt(), y.toInt()) -> ScrollTarget.RAIL
                    pageRect.contains(x.toInt(), y.toInt()) -> ScrollTarget.PAGE
                    else -> ScrollTarget.NONE
                }

                val hitBtn = snap.interactiveButtons.firstOrNull { it.enabled && it.rect.contains(x, y) }
                if (hitBtn != null) {
                    hitBtn.updateHovered(true)
                    pressedButton = hitBtn
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val pid = activePointerId ?: return false
                val idx = event.findPointerIndex(pid)
                if (idx !in 0 until event.pointerCount) return true
                val x = event.getX(idx)
                val y = event.getY(idx)

                val sliderId = activeSliderSettingId
                if (sliderId != null) {
                    val activeRow = renderSnapshot.rows.firstOrNull { it.definition.id == sliderId }
                    if (activeRow != null) {
                        val varBound = activeVarianceHandle
                        if (varBound != null) {
                            applyVarianceDragValue(activeRow.definition, activeRow.sliderTrackRect, x, varBound)
                        } else {
                            applySliderDragValue(activeRow.definition, activeRow.sliderTrackRect, x)
                        }
                    }
                    return true
                }

                if (!isScrollingDrag && activeScrollTarget != ScrollTarget.NONE && abs(y - touchStartY) > 14f) {
                    isScrollingDrag = true
                    pressedButton?.updateHovered(false)
                    pressedButton = null
                }

                if (isScrollingDrag) {
                    val dy = (lastTouchY - y).roundToInt()
                    lastTouchY = y
                    if (dy != 0) {
                        synchronized(layoutLock) {
                            when (activeScrollTarget) {
                                ScrollTarget.RAIL -> settingsUiController.railScroll.scrollBy(dy)
                                ScrollTarget.PAGE -> settingsUiController.pageScroll.scrollBy(dy)
                                ScrollTarget.NONE -> Unit
                            }
                            rebuildLayoutLocked()
                        }
                    }
                    return true
                }

                val pressed = pressedButton
                if (pressed != null) {
                    pressed.updateHovered(pressed.enabled && pressed.rect.contains(x, y))
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val pointerId = event.getPointerId(actionIndex)
                if (pointerId != activePointerId) return true
                val x = event.getX(actionIndex)
                val y = event.getY(actionIndex)

                val wasScrolling = isScrollingDrag
                val wasSlider = activeSliderSettingId != null
                val pressed = pressedButton
                pressed?.updateHovered(false)

                activePointerId = null
                activeSliderSettingId = null
                activeVarianceHandle = null
                activeScrollTarget = ScrollTarget.NONE
                isScrollingDrag = false
                pressedButton = null

                if (wasSlider || wasScrolling) {
                    return true
                }
                if (pressed != null && pressed.enabled && pressed.rect.contains(x, y)) {
                    handleButtonClick(pressed)
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                clearHoverStates()
                return true
            }
        }
        return false
    }

    fun handleButtonClick(button: UiButton): Boolean {
        if (button.id == MenuButtonId.SETTINGS_BACK) {
            synchronized(layoutLock) {
                pendingConfirmationSetting = null
                activeSliderSettingId = null
                activeVarianceHandle = null
                isCollapsedTabMenuOpen = false
                settingsUiController.dropdownState.dismiss()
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
                    activeSliderSettingId = null
                    activeVarianceHandle = null
                    isCollapsedTabMenuOpen = false
                    settingsUiController.dropdownState.dismiss()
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
            key.startsWith("tab:") -> {
                val tabId = SettingsTabId.fromWireId(key.removePrefix("tab:")) ?: return false
                var searchCleared = false
                synchronized(layoutLock) {
                    searchCleared = settingsUiController.searchState.isActive
                    settingsUiController.searchState.clear()
                    isCollapsedTabMenuOpen = false
                    settingsUiController.selectTab(tabId)
                    rebuildLayoutLocked()
                }
                if (searchCleared) {
                    onSearchQueryChanged?.invoke("")
                }
                true
            }
            key == "toggle_tab_popover" -> {
                synchronized(layoutLock) {
                    isCollapsedTabMenuOpen = !isCollapsedTabMenuOpen
                    settingsUiController.dropdownState.dismiss()
                    rebuildLayoutLocked()
                }
                true
            }
            key == "search_clear" -> {
                setSearchQuery("")
                true
            }
            key == "search_focus" -> {
                isSearchFocused = true
                rebuildLayout()
                onSearchFocusRequested?.invoke()
                true
            }
            key.startsWith("group:") -> {
                val groupId = key.removePrefix("group:")
                synchronized(layoutLock) {
                    settingsUiController.toggleGroupCollapsed(groupId)
                    rebuildLayoutLocked()
                }
                true
            }
            key.startsWith("cat:") -> {
                selectCategory(key.removePrefix("cat:"))
                true
            }
            key == "scroll_up" -> {
                synchronized(layoutLock) {
                    settingsUiController.pageScroll.scrollBy(-64)
                    rebuildLayoutLocked()
                }
                true
            }
            key == "scroll_down" -> {
                synchronized(layoutLock) {
                    settingsUiController.pageScroll.scrollBy(64)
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
            key == "settings_apply" -> {
                synchronized(layoutLock) {
                    undoBaselineSettings = engine.currentSettings.copy()
                    engine.settingsManager.saveSettings(engine.currentSettings)
                    statusBannerText = "Settings applied."
                    rebuildLayoutLocked()
                }
                true
            }
            key == "settings_undo" -> {
                val baseline = synchronized(layoutLock) { undoBaselineSettings }
                if (baseline != null) {
                    engine.applySettings(baseline)
                    engine.settingsManager.saveSettings(baseline)
                    synchronized(layoutLock) {
                        statusBannerText = "Reverted changes."
                        rebuildLayoutLocked()
                    }
                }
                true
            }
            key.startsWith("slider_minus:") -> {
                val settingId = key.removePrefix("slider_minus:")
                if (!checkStrikeThroughAndNotify(settingId)) {
                    stepSlider(settingId, -1)
                }
                true
            }
            key.startsWith("slider_plus:") -> {
                val settingId = key.removePrefix("slider_plus:")
                if (!checkStrikeThroughAndNotify(settingId)) {
                    stepSlider(settingId, +1)
                }
                true
            }
            key.startsWith("edit_num:") -> {
                val settingId = key.removePrefix("edit_num:")
                val def = registry.getSetting(settingId) ?: return false
                if (checkStrikeThroughAndNotify(settingId)) return true
                val min = def.min ?: 0.0
                val max = def.max ?: 100.0
                val cur = (registry.getValue(settingId) as? Number)?.toDouble() ?: (def.defaultValue as? Number)?.toDouble() ?: min
                val sliderState = SliderControlState(min = min, max = max, step = def.step, precision = def.precision, initialValue = cur)
                onInputRequest?.invoke(
                    SettingsInputRequest.NumericValue(
                        settingId = def.id,
                        label = def.label,
                        currentText = sliderState.formatValue(cur),
                        min = min,
                        max = max,
                        step = def.step,
                        precision = def.precision
                    )
                )
                true
            }
            key.startsWith("edit_var_min:") || key.startsWith("edit_var_max:") -> {
                val isMin = key.startsWith("edit_var_min:")
                val settingId = key.removePrefix(if (isMin) "edit_var_min:" else "edit_var_max:")
                val def = registry.getSetting(settingId) ?: return false
                if (checkStrikeThroughAndNotify(settingId)) return true
                val min = def.min ?: 0.0
                val max = def.max ?: 100.0
                val (curMin, curMax) = parseVariancePair(registry.getValue(settingId)?.toString(), min, max)
                onInputRequest?.invoke(
                    SettingsInputRequest.NumericValue(
                        settingId = def.id,
                        label = "${def.label} (${if (isMin) "Min" else "Max"})",
                        currentText = formatNum(if (isMin) curMin else curMax, def.precision),
                        min = min,
                        max = max,
                        step = def.step,
                        precision = def.precision,
                        varianceBound = if (isMin) SettingsInputRequest.VarianceBound.MIN else SettingsInputRequest.VarianceBound.MAX
                    )
                )
                true
            }
            key.startsWith("dropdown:") -> {
                val settingId = key.removePrefix("dropdown:")
                val def = registry.getSetting(settingId) ?: return false
                if (checkStrikeThroughAndNotify(settingId)) return true
                synchronized(layoutLock) {
                    val rowSnap = renderSnapshot.rows.firstOrNull { it.definition.id == settingId } ?: return false
                    val anchorRect = rowSnap.actionButton?.rect ?: rowSnap.rowRect
                    val dd = settingsUiController.dropdownState
                    if (dd.openSettingId == settingId) {
                        dd.dismiss()
                    } else {
                        dd.open(
                            settingId = settingId,
                            anchor = Dim2i(
                                anchorRect.left.toInt(),
                                anchorRect.top.toInt(),
                                anchorRect.width().toInt().coerceAtLeast(120),
                                anchorRect.height().toInt().coerceAtLeast(48)
                            ),
                            optionValues = def.options.map { it.value },
                            itemHeight = 48,
                            frameBounds = renderSnapshot.frameBounds
                        )
                    }
                    rebuildLayoutLocked()
                }
                true
            }
            key.startsWith("keybind:") -> {
                val settingId = key.removePrefix("keybind:")
                val def = registry.getSetting(settingId) ?: return false
                if (checkStrikeThroughAndNotify(settingId)) return true
                val hwPresent = def.keybindDevice?.let { settingsUiController.hardwarePresence.isPresent(it) } ?: true
                onInputRequest?.invoke(
                    SettingsInputRequest.KeybindCapture(
                        settingId = def.id,
                        label = def.label,
                        currentBinding = registry.getValue(def.id)?.toString().orEmpty(),
                        deviceKind = def.keybindDevice,
                        hardwarePresent = hwPresent
                    )
                )
                true
            }
            key.startsWith("textfield:") -> {
                val settingId = key.removePrefix("textfield:")
                val def = registry.getSetting(settingId) ?: return false
                if (checkStrikeThroughAndNotify(settingId)) return true
                if (!def.isTextFieldAllowed) return false
                onInputRequest?.invoke(
                    SettingsInputRequest.TextValue(
                        settingId = def.id,
                        label = def.label,
                        currentText = registry.getValue(def.id)?.toString().orEmpty()
                    )
                )
                true
            }
            key.startsWith("colorpicker:") -> {
                val settingId = key.removePrefix("colorpicker:")
                val def = registry.getSetting(settingId) ?: return false
                if (checkStrikeThroughAndNotify(settingId)) return true
                onInputRequest?.invoke(
                    SettingsInputRequest.ColorPicker(
                        settingId = def.id,
                        label = def.label,
                        currentValue = registry.getValue(def.id)?.toString().orEmpty().ifBlank { "#FFFFFFFF" },
                        config = def.colorPickerConfig ?: ColorPickerConfig()
                    )
                )
                true
            }
            key.startsWith("control:") -> {
                val settingId = key.removePrefix("control:")
                val def = registry.getSetting(settingId) ?: return false
                if (checkStrikeThroughAndNotify(settingId)) return true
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
                    SettingControlType.BUTTON -> triggerButtonSetting(def)
                    SettingControlType.DROPDOWN -> handleDynamicActionKey("dropdown:$settingId")
                    SettingControlType.KEYBIND -> handleDynamicActionKey("keybind:$settingId")
                    SettingControlType.TEXT_FIELD -> handleDynamicActionKey("textfield:$settingId")
                    SettingControlType.COLOR_PICKER -> handleDynamicActionKey("colorpicker:$settingId")
                    SettingControlType.SLIDER -> handleDynamicActionKey("edit_num:$settingId")
                    SettingControlType.VARIANCE -> handleDynamicActionKey("edit_var_min:$settingId")
                }
                true
            }
            else -> false
        }
    }

    fun applyNumericTextCommit(req: SettingsInputRequest.NumericValue, rawText: String): Boolean {
        val registry = engine.settingsRegistry
        val def = registry.getSetting(req.settingId) ?: return false
        if (req.varianceBound != null) {
            val (curMin, curMax) = parseVariancePair(registry.getValue(def.id)?.toString(), req.min, req.max)
            val vs = VarianceControlState(req.min, req.max, req.step, req.precision, curMin, curMax)
            val ok = if (req.varianceBound == SettingsInputRequest.VarianceBound.MIN) {
                vs.commitMinText(rawText)
            } else {
                vs.commitMaxText(rawText)
            }
            if (!ok) {
                synchronized(layoutLock) {
                    statusBannerText = vs.lastError ?: "Invalid range value"
                    rebuildLayoutLocked()
                }
                return false
            }
            registry.setValue(def.id, "${formatNum(vs.minValue, def.precision)}..${formatNum(vs.maxValue, def.precision)}", persist = true)
            synchronized(layoutLock) {
                statusBannerText = null
                rebuildLayoutLocked()
            }
            return true
        }

        val current = (registry.getValue(def.id) as? Number)?.toDouble() ?: req.min
        val ss = SliderControlState(req.min, req.max, req.step, req.precision, initialValue = current)
        if (!ss.commitTextInput(rawText)) {
            synchronized(layoutLock) {
                statusBannerText = ss.lastError ?: "Invalid number"
                rebuildLayoutLocked()
            }
            return false
        }
        registry.setValue(def.id, ss.value, persist = true)
        synchronized(layoutLock) {
            statusBannerText = null
            rebuildLayoutLocked()
        }
        return true
    }

    fun applyKeybindTextCommit(settingId: String, rawText: String?, deviceKind: com.nitrous.tessellate.settings.InputDeviceKind?): Boolean {
        val registry = engine.settingsRegistry
        val km = settingsUiController.getKeybindManager()
        if (rawText.isNullOrBlank() || rawText.equals("UNBOUND", ignoreCase = true) || rawText.equals("NONE", ignoreCase = true)) {
            km.setBinding(settingId, null)
            registry.setValue(settingId, "", persist = true)
            synchronized(layoutLock) {
                statusBannerText = "Cleared binding"
                rebuildLayoutLocked()
            }
            return true
        }
        val parsed = InputBindingParser.parseTextEntry(rawText, deviceKind)
            ?: InputBindingParser.parseTextEntry(rawText, null)
        if (parsed == null) {
            synchronized(layoutLock) {
                statusBannerText = "Unrecognized binding '$rawText'"
                rebuildLayoutLocked()
            }
            return false
        }
        val res = km.setBinding(settingId, parsed)
        if (!res.accepted) {
            synchronized(layoutLock) {
                statusBannerText = res.rejectedReason ?: "Binding rejected"
                rebuildLayoutLocked()
            }
            return false
        }
        registry.setValue(settingId, parsed.toStorageString(), persist = true)
        synchronized(layoutLock) {
            statusBannerText = res.warning
            rebuildLayoutLocked()
        }
        return true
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

    /**
     * Resolves the explanatory toast if a TDD-035d SIMD toggle is currently locked/strikethrough,
     * or returns `null` when it is interactive.
     */
    fun resolveSimdLockReason(settingId: String): com.nitrous.tessellate.settings.ui.SettingsToast? {
        if (settingId == com.nitrous.tessellate.simd.SimdDispatcher.MASTER_SETTING_ID) {
            val anyCompiled = com.nitrous.tessellate.simd.SimdDispatcher.isAnyKernelCompiledIn()
            val anySupported = com.nitrous.tessellate.simd.SimdDispatcher.isAnyKernelSupported()
            if (!anyCompiled) {
                return com.nitrous.tessellate.settings.ui.SettingsToastCatalog.simdUnavailable(
                    compiledIn = false,
                    deviceSupports = false,
                    cpuRequirement = "arm64-neon"
                )
            }
            if (!anySupported) {
                return com.nitrous.tessellate.settings.ui.SettingsToastCatalog.simdUnavailable(
                    compiledIn = true,
                    deviceSupports = false,
                    cpuRequirement = "arm64-neon"
                )
            }
            return null
        }
        val simdPath = com.nitrous.tessellate.simd.SimdPath.entries.firstOrNull { it.settingId == settingId }
            ?: return null
        val cap = (com.nitrous.tessellate.simd.SimdDispatcher.getCapability(simdPath) as com.nitrous.tessellate.api.QueryResult.Ok).value
        if (cap.deferred) {
            return com.nitrous.tessellate.settings.ui.SettingsToastCatalog.simdDeferred(cap.path.displayName)
        }
        if (!cap.compiledIn || !cap.deviceSupports) {
            return com.nitrous.tessellate.settings.ui.SettingsToastCatalog.simdUnavailable(
                compiledIn = cap.compiledIn,
                deviceSupports = cap.deviceSupports,
                cpuRequirement = cap.cpuRequirement
            )
        }
        if (!engine.currentSettings.enableSimd) {
            return com.nitrous.tessellate.settings.ui.SettingsToastCatalog.SIMD_MASTER_OFF
        }
        return null
    }

    /**
     * Checks both mod-authored strike-through rules (with parent tab/section inheritance) and
     * TDD-035d SIMD hardware locks. Emits the explanatory toast and returns `true` when blocked.
     */
    private fun checkStrikeThroughAndNotify(settingId: String): Boolean {
        val lockToast = resolveSimdLockReason(settingId)
        if (lockToast != null) {
            settingsUiController.showToast(lockToast)
            synchronized(layoutLock) {
                statusBannerText = if (onSlidingToastEnqueued == null) {
                    "${lockToast.title}: ${lockToast.body}"
                } else {
                    null
                }
                rebuildLayoutLocked()
            }
            return true
        }
        val def = engine.settingsRegistry.getSetting(settingId) ?: return false
        val cat = engine.settingsRegistry.getCategory(def.categoryId)
        val tabId = resolveTabForCategory(cat)?.wireId
        val strike = settingsUiController.strikeThroughManager.getEffectiveStrike(
            tabId = tabId,
            sectionId = def.categoryId,
            settingId = def.id
        )
        if (!strike.isStruck) return false
        val toast = strike.toToast(def.label)
        settingsUiController.showToast(toast)
        synchronized(layoutLock) {
            statusBannerText = if (onSlidingToastEnqueued == null) {
                "${toast.title}: ${toast.body}"
            } else {
                null
            }
            rebuildLayoutLocked()
        }
        return true
    }

    private fun stepSlider(settingId: String, direction: Int) {
        val def = engine.settingsRegistry.getSetting(settingId) ?: return
        val min = def.min ?: 0.0
        val max = def.max ?: 100.0
        val step = (def.step ?: ((max - min) / 10.0)).coerceAtLeast(0.01)
        val current = (engine.settingsRegistry.getValue(settingId) as? Number)?.toDouble() ?: (def.defaultValue as? Number)?.toDouble() ?: min
        val stepIdx = ((current - min) / step).roundToInt() + direction
        val raw = (min + stepIdx * step).coerceIn(min, max)
        val scale = maxOf(def.precision, 6)
        val next = BigDecimal.valueOf(raw)
            .setScale(scale, RoundingMode.HALF_UP)
            .stripTrailingZeros()
            .toDouble()
            .coerceIn(min, max)
        engine.settingsRegistry.setValue(settingId, next, persist = true)
        rebuildLayout()
    }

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
                        it.isInViewport &&
                            (it.definition.controlType == SettingControlType.SLIDER || it.definition.controlType == SettingControlType.VARIANCE) &&
                            !it.sliderTrackRect.isEmpty &&
                            it.sliderTrackRect.contains(x, y)
                    } ?: return@synchronized null
                    if (checkStrikeThroughAndNotify(hitRow.definition.id)) {
                        return@synchronized null
                    }
                    activeSliderSettingId = hitRow.definition.id
                    if (hitRow.definition.controlType == SettingControlType.VARIANCE) {
                        val mid = (hitRow.sliderFraction + hitRow.varianceMaxFraction) * 0.5f
                        val frac = ((x - hitRow.sliderTrackRect.left) / hitRow.sliderTrackRect.width().coerceAtLeast(1f)).coerceIn(0f, 1f)
                        activeVarianceHandle = if (frac <= mid) SettingsInputRequest.VarianceBound.MIN else SettingsInputRequest.VarianceBound.MAX
                    } else {
                        activeVarianceHandle = null
                    }
                    Triple(hitRow.definition, RectF(hitRow.sliderTrackRect), activeVarianceHandle)
                } ?: return false
                if (target.third != null) {
                    applyVarianceDragValue(target.first, target.second, x, target.third!!)
                } else {
                    applySliderDragValue(target.first, target.second, x)
                }
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val target = synchronized(layoutLock) {
                    val activeId = activeSliderSettingId ?: return@synchronized null
                    val activeRow = renderSnapshot.rows.firstOrNull { it.definition.id == activeId } ?: return@synchronized null
                    Triple(activeRow.definition, RectF(activeRow.sliderTrackRect), activeVarianceHandle)
                } ?: return false
                if (target.third != null) {
                    applyVarianceDragValue(target.first, target.second, x, target.third!!)
                } else {
                    applySliderDragValue(target.first, target.second, x)
                }
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                synchronized(layoutLock) {
                    val wasDragging = activeSliderSettingId != null
                    activeSliderSettingId = null
                    activeVarianceHandle = null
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
        val ss = SliderControlState(min = min, max = max, step = def.step, precision = def.precision, continuousChange = true, initialValue = min)
        ss.beginDrag(fraction)
        engine.settingsRegistry.setValue(def.id, ss.endDrag(), persist = true)
        rebuildLayout()
    }

    private fun applyVarianceDragValue(def: SettingDefinition, rect: RectF, x: Float, bound: SettingsInputRequest.VarianceBound) {
        if (rect.width() <= 0f) return
        val fraction = ((x - rect.left) / rect.width()).coerceIn(0f, 1f)
        val min = def.min ?: 0.0
        val max = def.max ?: 100.0
        val (curMin, curMax) = parseVariancePair(engine.settingsRegistry.getValue(def.id)?.toString(), min, max)
        val vs = VarianceControlState(min, max, def.step, def.precision, curMin, curMax)
        if (bound == SettingsInputRequest.VarianceBound.MIN) {
            vs.dragMinToFraction(fraction)
        } else {
            vs.dragMaxToFraction(fraction)
        }
        val (nextMin, nextMax) = vs.commitDrag()
        engine.settingsRegistry.setValue(def.id, "${formatNum(nextMin, def.precision)}..${formatNum(nextMax, def.precision)}", persist = true)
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
        // Expire toast automatically after durationMs (identity-checked so a brand new toast is never cleared early)
        val currentToast = settingsUiController.activeToast
        if (currentToast != null) {
            val expired = synchronized(toastLock) {
                currentToast === shownToastRef && toastShownAtMs > 0L && (nowUptimeMs() - toastShownAtMs) >= currentToast.durationMs
            }
            if (expired) {
                settingsUiController.clearToast(currentToast)
            }
        }

        val snap = renderSnapshot
        val uiSnap = snap.uiSnapshot
        val bFontScale = snap.buttonFontScale
        val charcoal = if (drawSolidQuadFn != null && drawRectOutlineFn != null) {
            CharcoalSettingsRenderer(drawSolidQuadFn, drawRectOutlineFn)
        } else {
            null
        }

        // Pure Charcoal backdrop (zero green UI textures)
        charcoal?.renderBackdrop(
            snapshot = uiSnap,
            theme = settingsTheme,
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            fontRenderer = fontRenderer
        )

        // Optional compact header only on Debug Options (RSO has no oversized SETTINGS title)
        if (snap.headerTitle.isNotEmpty()) {
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = snap.headerTitle,
                centerX = snap.titleCenterX,
                centerY = snap.titleCenterY,
                scale = 1,
                r = settingsTheme.textSecondary.r,
                g = settingsTheme.textSecondary.g,
                b = settingsTheme.textSecondary.b,
                a = settingsTheme.textSecondary.a
            )
        }

        // Compact Search Bar above frame
        charcoal?.renderSearchBar(
            rect = snap.searchBarRect,
            clearRect = snap.searchClearRect,
            query = uiSnap.searchQuery,
            isFocused = isSearchFocused,
            theme = settingsTheme,
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            fontRenderer = fontRenderer
        )

        // Left Rail Tab entries (19px visual height inside 48dp touch bounds; hover != focus!)
        val railRect = uiSnap.partition.railRect
        if (!uiSnap.partition.isRailCollapsed && charcoal != null) {
            for ((entry, tabBtn) in snap.tabEntriesWithButtons) {
                if (entry.bounds.bottom <= railRect.y || entry.bounds.y >= railRect.bottom) continue
                val clippedY = maxOf(entry.bounds.y, railRect.y + 2)
                val clippedH = (minOf(entry.bounds.bottom, railRect.bottom - 2) - clippedY).coerceAtLeast(0)
                val visualTabRect = CharcoalSettingsRenderer.centerVisualVertically(
                    Dim2i(entry.bounds.x + 2, clippedY, (entry.bounds.width - 4).coerceAtLeast(1), clippedH),
                    CharcoalSettingsRenderer.VISUAL_TAB_HEIGHT
                )
                charcoal.renderTabEntry(
                    label = entry.label,
                    rect = visualTabRect,
                    isSelected = entry.isSelected,
                    isLocked = entry.isLocked,
                    isStrikethrough = entry.isStrikethrough,
                    isHovered = tabBtn.isHovered,
                    isFocused = false,
                    theme = settingsTheme,
                    shader = shader,
                    orthoMatrix = orthoMatrix,
                    quadVaoId = quadVaoId,
                    fontRenderer = fontRenderer
                )
            }
        }

        // Page Group Headers & Option Rows
        val pageRect = uiSnap.partition.pageRect
        if (charcoal != null) {
            for (hdr in snap.groupHeaders) {
                charcoal.renderGroupHeader(
                    header = hdr,
                    viewport = pageRect,
                    theme = settingsTheme,
                    shader = shader,
                    orthoMatrix = orthoMatrix,
                    quadVaoId = quadVaoId,
                    fontRenderer = fontRenderer
                )
            }
        }

        if (uiSnap.showNoResultsRow) {
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = "No matching settings",
                centerX = pageRect.centerX.toFloat(),
                centerY = pageRect.centerY.toFloat(),
                scale = bFontScale,
                r = settingsTheme.textSecondary.r,
                g = settingsTheme.textSecondary.g,
                b = settingsTheme.textSecondary.b,
                a = 1f
            )
        }

        for (row in snap.rows) {
            if (!row.isInViewport) continue
            val vb = row.visualBounds
            if (vb.bottom <= pageRect.y || vb.y >= pageRect.bottom) continue
            val def = row.definition

            if (charcoal != null) {
                charcoal.renderRowContainer(
                    rowRect = Dim2i(vb.x + 6, vb.y, (vb.width - 12).coerceAtLeast(1), vb.height),
                    isFocused = row.isFocused,
                    theme = settingsTheme
                )
            }

            if (def.controlType != SettingControlType.BUTTON) {
                val maxLabelW = (row.rowRect.width() * 0.44f).coerceAtLeast(80f)
                val labelText = CharcoalSettingsRenderer.clipTextToWidth(fontRenderer, def.label, maxLabelW, bFontScale)
                val labelX = vb.x + 16f
                val labelY = vb.centerY - fontRenderer.measureHeight(bFontScale) * 0.5f
                val labelColor = if (row.isLocked) settingsTheme.textDisabled else settingsTheme.textPrimary
                fontRenderer.drawText(
                    shader = shader,
                    orthoMatrix = orthoMatrix,
                    quadVaoId = quadVaoId,
                    text = labelText,
                    x = labelX,
                    y = labelY,
                    scale = bFontScale,
                    r = labelColor.r,
                    g = labelColor.g,
                    b = labelColor.b,
                    a = labelColor.a
                )
                if (row.isStrikethrough && charcoal != null) {
                    val strikeW = fontRenderer.measureWidth(labelText, bFontScale).toInt().coerceAtLeast(16)
                    charcoal.drawFill(Dim2i(labelX.toInt(), vb.centerY, strikeW, 1), settingsTheme.textDisabled)
                }
            }

            if (charcoal == null) {
                // Headless test fallback when solid-quad callbacks aren't supplied
                row.minusButton?.let { drawButtonFn(it, bFontScale) }
                if (!row.sliderTrackRect.isEmpty) drawSliderTrackFn(row.sliderTrackRect, row.sliderFraction)
                row.plusButton?.let { drawButtonFn(it, bFontScale) }
                row.actionButton?.let { drawButtonFn(it, bFontScale) }
                continue
            }

            when (def.controlType) {
                SettingControlType.SLIDER -> {
                    row.minusButton?.let { btn ->
                        charcoal.renderSubtleGlyphButton(
                            rect = rectToDim(btn.rect),
                            glyph = btn.label,
                            isHovered = btn.isHovered,
                            isFocused = false,
                            theme = settingsTheme,
                            shader = shader,
                            orthoMatrix = orthoMatrix,
                            quadVaoId = quadVaoId,
                            fontRenderer = fontRenderer
                        )
                    }
                    charcoal.renderSliderTrack(
                        rect = rectToDim(row.sliderTrackRect),
                        fraction = row.sliderFraction,
                        displayText = "",
                        theme = settingsTheme,
                        shader = shader,
                        orthoMatrix = orthoMatrix,
                        quadVaoId = quadVaoId,
                        fontRenderer = fontRenderer,
                        fontScale = 1
                    )
                    row.valueEditButton?.let { btn ->
                        charcoal.renderSubtleGlyphButton(
                            rect = rectToDim(btn.rect),
                            glyph = btn.label,
                            isHovered = btn.isHovered,
                            isFocused = false,
                            theme = settingsTheme,
                            shader = shader,
                            orthoMatrix = orthoMatrix,
                            quadVaoId = quadVaoId,
                            fontRenderer = fontRenderer
                        )
                    }
                    row.plusButton?.let { btn ->
                        charcoal.renderSubtleGlyphButton(
                            rect = rectToDim(btn.rect),
                            glyph = btn.label,
                            isHovered = btn.isHovered,
                            isFocused = false,
                            theme = settingsTheme,
                            shader = shader,
                            orthoMatrix = orthoMatrix,
                            quadVaoId = quadVaoId,
                            fontRenderer = fontRenderer
                        )
                    }
                }

                SettingControlType.VARIANCE -> {
                    row.valueEditButton?.let { btn ->
                        charcoal.renderCharcoalButton(
                            rect = rectToDim(btn.rect),
                            label = btn.label,
                            isHovered = btn.isHovered,
                            theme = settingsTheme,
                            shader = shader,
                            orthoMatrix = orthoMatrix,
                            quadVaoId = quadVaoId,
                            fontRenderer = fontRenderer,
                            fontScale = 1
                        )
                    }
                    charcoal.renderVarianceTrack(
                        rect = rectToDim(row.sliderTrackRect),
                        minFraction = row.sliderFraction,
                        maxFraction = row.varianceMaxFraction,
                        displayText = row.sliderDisplayText,
                        theme = settingsTheme,
                        shader = shader,
                        orthoMatrix = orthoMatrix,
                        quadVaoId = quadVaoId,
                        fontRenderer = fontRenderer,
                        fontScale = 1
                    )
                    row.secondaryActionButton?.let { btn ->
                        charcoal.renderCharcoalButton(
                            rect = rectToDim(btn.rect),
                            label = btn.label,
                            isHovered = btn.isHovered,
                            theme = settingsTheme,
                            shader = shader,
                            orthoMatrix = orthoMatrix,
                            quadVaoId = quadVaoId,
                            fontRenderer = fontRenderer,
                            fontScale = 1
                        )
                    }
                }

                SettingControlType.TOGGLE -> {
                    row.actionButton?.let { btn ->
                        charcoal.renderToggleControl(
                            rect = rectToDim(btn.rect),
                            enabled = row.toggleState,
                            isHovered = btn.isHovered,
                            isLocked = row.isLocked,
                            theme = settingsTheme,
                            shader = shader,
                            orthoMatrix = orthoMatrix,
                            quadVaoId = quadVaoId,
                            fontRenderer = fontRenderer,
                            fontScale = bFontScale
                        )
                    }
                }

                SettingControlType.COLOR_PICKER -> {
                    row.actionButton?.let { btn ->
                        val rDim = rectToDim(btn.rect)
                        charcoal.renderCharcoalButton(
                            rect = rDim,
                            label = btn.label,
                            isHovered = btn.isHovered,
                            theme = settingsTheme,
                            shader = shader,
                            orthoMatrix = orthoMatrix,
                            quadVaoId = quadVaoId,
                            fontRenderer = fontRenderer,
                            fontScale = (bFontScale - 1).coerceAtLeast(1)
                        )
                        val swatchColor = ThemeColor.fromHex(row.colorSwatchHex, settingsTheme.accent)
                        val sq = (rDim.height - 10).coerceIn(14, 34)
                        charcoal.drawFill((rDim.x + 6).toFloat(), (rDim.centerY - sq / 2).toFloat(), sq.toFloat(), sq.toFloat(), swatchColor)
                        charcoal.drawBorder((rDim.x + 6).toFloat(), (rDim.centerY - sq / 2).toFloat(), sq.toFloat(), sq.toFloat(), settingsTheme.border, 1.5f)
                    }
                }

                SettingControlType.KEYBIND -> {
                    row.actionButton?.let { btn ->
                        charcoal.renderCharcoalButton(
                            rect = rectToDim(btn.rect),
                            label = btn.label,
                            isHovered = btn.isHovered,
                            borderColor = if (row.duplicateWarning != null) settingsTheme.warning else null,
                            theme = settingsTheme,
                            shader = shader,
                            orthoMatrix = orthoMatrix,
                            quadVaoId = quadVaoId,
                            fontRenderer = fontRenderer,
                            fontScale = (bFontScale - 1).coerceAtLeast(1)
                        )
                    }
                }

                SettingControlType.SELECTOR,
                SettingControlType.CYCLING,
                SettingControlType.DROPDOWN,
                SettingControlType.TEXT_FIELD,
                SettingControlType.BUTTON -> {
                    row.actionButton?.let { btn ->
                        charcoal.renderCharcoalButton(
                            rect = rectToDim(btn.rect),
                            label = btn.label,
                            isHovered = btn.isHovered,
                            isEnabled = btn.enabled,
                            theme = settingsTheme,
                            shader = shader,
                            orthoMatrix = orthoMatrix,
                            quadVaoId = quadVaoId,
                            fontRenderer = fontRenderer,
                            fontScale = bFontScale
                        )
                    }
                }
            }
        }

        // Scrollbars
        charcoal?.renderScrollbars(uiSnap, settingsTheme)

        // Popovers (Dropdown or Collapsed Tab Selector) drawn ABOVE scrollable rows
        val dd = snap.dropdownSnapshot
        if (charcoal != null && dd.isOpen) {
            val openDef = dd.openSettingId?.let { engine.settingsRegistry.getSetting(it) }
            val formattedCurrent = dd.openSettingId?.let { engine.settingsRegistry.formatValueDisplay(it) }
            val items = dd.itemRects.map { (rawVal, itemDim) ->
                val lbl = openDef?.options?.firstOrNull { it.value == rawVal }?.label ?: rawVal
                lbl to itemDim
            }
            charcoal.renderPopover(
                popoverRect = dd.popoverRect,
                items = items,
                selectedValue = formattedCurrent,
                theme = settingsTheme,
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                fontRenderer = fontRenderer,
                fontScale = bFontScale
            )
        } else if (charcoal != null && !snap.tabPopoverRect.isEmpty) {
            val items = snap.tabPopoverItems.map { (entry, itemDim) ->
                val lbl = if (entry.isLocked) "${entry.label} (Locked)" else entry.label
                lbl to itemDim
            }
            charcoal.renderPopover(
                popoverRect = snap.tabPopoverRect,
                items = items,
                selectedValue = uiSnap.activeTab.displayName,
                theme = settingsTheme,
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                fontRenderer = fontRenderer,
                fontScale = bFontScale
            )
        }

        // Confirmation dialog / Status banner
        val confirmMsg = snap.confirmMessage
        val confirmAccept = snap.confirmAcceptButton
        val confirmCancel = snap.confirmCancelButton
        val banner = snap.statusBannerText

        if (confirmMsg != null && confirmAccept != null && confirmCancel != null) {
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = confirmMsg,
                centerX = snap.titleCenterX,
                centerY = confirmAccept.rect.top - 12f,
                scale = 1,
                r = settingsTheme.warning.r,
                g = settingsTheme.warning.g,
                b = settingsTheme.warning.b,
                a = 1f
            )
            if (charcoal != null) {
                charcoal.renderCharcoalButton(CharcoalSettingsRenderer.centerVisualVertically(rectToDim(confirmAccept.rect), 24), confirmAccept.label, accentFill = true, theme = settingsTheme, shader = shader, orthoMatrix = orthoMatrix, quadVaoId = quadVaoId, fontRenderer = fontRenderer, fontScale = 1)
                charcoal.renderCharcoalButton(CharcoalSettingsRenderer.centerVisualVertically(rectToDim(confirmCancel.rect), 24), confirmCancel.label, drawPermanentBorder = true, theme = settingsTheme, shader = shader, orthoMatrix = orthoMatrix, quadVaoId = quadVaoId, fontRenderer = fontRenderer, fontScale = 1)
            } else {
                drawButtonFn(confirmAccept, bFontScale)
                drawButtonFn(confirmCancel, bFontScale)
            }
        } else if (!banner.isNullOrBlank()) {
            val isRestartNotice = snap.restartBannerText != null && banner.contains(ModRegistry.RESTART_REQUIRED_BANNER)
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = banner.take(72),
                centerX = snap.titleCenterX,
                centerY = snap.backButton.rect.top - 12f,
                scale = 1,
                r = if (isRestartNotice) settingsTheme.warning.r else settingsTheme.accent.r,
                g = if (isRestartNotice) settingsTheme.warning.g else settingsTheme.accent.g,
                b = if (isRestartNotice) settingsTheme.warning.b else settingsTheme.accent.b,
                a = 1f
            )
        }

        // RSO bottom bar: Apply / Undo / Close (24px compact visual buttons inside 48dp hitboxes)
        if (charcoal != null) {
            charcoal.renderCharcoalButton(
                rect = CharcoalSettingsRenderer.centerVisualVertically(rectToDim(snap.applyButton.rect), 24),
                label = snap.applyButton.label,
                isHovered = snap.applyButton.isHovered,
                accentFill = true,
                theme = settingsTheme,
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                fontRenderer = fontRenderer,
                fontScale = 1
            )
            charcoal.renderCharcoalButton(
                rect = CharcoalSettingsRenderer.centerVisualVertically(rectToDim(snap.undoButton.rect), 24),
                label = snap.undoButton.label,
                isHovered = snap.undoButton.isHovered,
                theme = settingsTheme,
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                fontRenderer = fontRenderer,
                fontScale = 1
            )
            charcoal.renderCharcoalButton(
                rect = CharcoalSettingsRenderer.centerVisualVertically(rectToDim(snap.backButton.rect), 24),
                label = snap.backButton.label,
                isHovered = snap.backButton.isHovered,
                theme = settingsTheme,
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                fontRenderer = fontRenderer,
                fontScale = 1
            )
        } else {
            drawButtonFn(snap.applyButton, bFontScale)
            drawButtonFn(snap.undoButton, bFontScale)
            drawButtonFn(snap.backButton, bFontScale)
        }

        // TDD-035.5b §3: description + 3-axis qualitative impact hover panel
        val hoverSnap = if (charcoal != null && !dd.isOpen && snap.tabPopoverRect.isEmpty) {
            getHoverPanelSnapshot()
        } else {
            null
        }
        if (charcoal != null && hoverSnap != null) {
            charcoal.renderImpactHoverPanel(
                title = hoverSnap.title,
                description = hoverSnap.description,
                perfLabel = hoverSnap.perfLabel,
                memLabel = hoverSnap.memLabel,
                thermalLabel = hoverSnap.thermalLabel,
                frame = snap.frameBounds,
                theme = settingsTheme,
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                fontRenderer = fontRenderer
            )
        }

        // Fallback inline toast only when root SlidingToastOverlayController is not attached
        val activeToast = settingsUiController.activeToast
        if (charcoal != null && activeToast != null && onSlidingToastEnqueued == null) {
            charcoal.renderToast(
                toast = activeToast,
                frame = snap.frameBounds,
                theme = settingsTheme,
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                fontRenderer = fontRenderer
            )
        }
    }

    /**
     * Resolves the hover/focus panel snapshot for the currently hovered or focused setting row,
     * using strictly the engine-owned 0–15 [com.nitrous.tessellate.settings.ImpactLadder].
     */
    fun getHoverPanelSnapshot(explicitSettingId: String? = null): SettingHoverPanelSnapshot? {
        val snap = renderSnapshot
        val row = if (explicitSettingId != null) {
            snap.rows.firstOrNull { it.definition.id == explicitSettingId }
        } else {
            snap.rows.firstOrNull {
                it.isInViewport && (
                    it.isFocused ||
                        it.actionButton?.isHovered == true ||
                        it.minusButton?.isHovered == true ||
                        it.plusButton?.isHovered == true ||
                        it.valueEditButton?.isHovered == true ||
                        it.secondaryActionButton?.isHovered == true
                    )
            }
        } ?: return null
        val def = row.definition
        val currentVal = engine.settingsRegistry.getValue(def.id) ?: def.defaultValue
        val perf = def.performanceImpact.resolve(currentVal, def.min, def.max)
        val mem = def.memoryImpact.resolve(currentVal, def.min, def.max)
        val therm = def.thermalImpact.resolve(currentVal, def.min, def.max)
        return SettingHoverPanelSnapshot(
            settingId = def.id,
            title = def.label,
            description = def.effectiveDescription(),
            perfLabel = perf.label,
            memLabel = mem.label,
            thermalLabel = therm.label
        )
    }

    private fun rectToDim(r: RectF): Dim2i = Dim2i(
        x = r.left.roundToInt(),
        y = r.top.roundToInt(),
        width = r.width().roundToInt().coerceAtLeast(0),
        height = r.height().roundToInt().coerceAtLeast(0)
    )

    private fun parseVariancePair(raw: String?, min: Double, max: Double): Pair<Double, Double> {
        if (raw.isNullOrBlank()) return min to max
        val trimmed = raw.trim()
        val parts = when {
            ".." in trimmed -> trimmed.split("..").mapNotNull { it.trim().toDoubleOrNull() }
            "," in trimmed -> trimmed.split(",").mapNotNull { it.trim().toDoubleOrNull() }
            Regex("\\s+-\\s+").containsMatchIn(trimmed) -> trimmed.split(Regex("\\s+-\\s+")).mapNotNull { it.trim().toDoubleOrNull() }
            else -> Regex("[-+]?\\d+(?:\\.\\d+)?(?:[eE][-+]?\\d+)?")
                .findAll(trimmed)
                .mapNotNull { it.value.toDoubleOrNull() }
                .toList()
        }
        return if (parts.size >= 2) {
            val lo = parts[0].coerceIn(min, max)
            val hi = parts[1].coerceIn(lo, max)
            lo to hi
        } else {
            min to max
        }
    }

    private fun formatNum(value: Double, precision: Int): String {
        val p = precision.coerceIn(0, 4)
        return if (p == 0) value.roundToInt().toString() else "%.${p}f".format(value)
    }

    companion object {
        const val MIN_FOV = 30f
        const val MAX_FOV = 110f
        const val FOV_STEP = 5f
    }
}
