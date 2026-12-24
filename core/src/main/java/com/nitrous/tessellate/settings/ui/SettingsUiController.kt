package com.nitrous.tessellate.settings.ui

import com.nitrous.tessellate.input.InputBindingParser
import com.nitrous.tessellate.input.InputCapabilities
import com.nitrous.tessellate.input.InputDevicePresence
import com.nitrous.tessellate.input.KeybindManager
import com.nitrous.tessellate.input.KeybindUpdateResult
import com.nitrous.tessellate.input.ServerInputCapabilities
import com.nitrous.tessellate.settings.InputDeviceKind
import com.nitrous.tessellate.settings.SettingControlType
import com.nitrous.tessellate.settings.SettingDefinition
import com.nitrous.tessellate.settings.SettingsTabId

/**
 * Tab entry in the RSO-style left rail.
 */
data class SettingsTabEntry(
    val tabId: SettingsTabId,
    val label: String,
    val isLocked: Boolean = false,
    val isStrikethrough: Boolean = false,
    val isSelected: Boolean = false,
    val isFocusable: Boolean = true,
    val bounds: Dim2i = Dim2i(0, 0, 0, 0),
    val strikeAnnouncement: String = ""
)

/**
 * Option group model inside a tab page (collapsible; skips offsetY when collapsed).
 */
data class SettingsOptionGroup(
    val id: String,
    val tabId: SettingsTabId,
    val label: String,
    val options: List<SettingDefinition>,
    val isCollapsible: Boolean = true,
    val deviceKind: InputDeviceKind? = null,
    val hardwareNote: String? = null
)

/**
 * Laid-out option row separating visual rect from interaction touch target rect.
 */
data class LaidOutOptionRow(
    val definition: SettingDefinition,
    val groupLabel: String,
    val tabLabel: String,
    val visualBounds: Dim2i,
    val touchBounds: Dim2i,
    val overlayTouchBounds: Dim2i,
    val isInViewport: Boolean,
    val isFocused: Boolean,
    val isStruck: Boolean = false,
    val strikeAnnouncement: String = ""
)

data class LaidOutGroupHeader(
    val group: SettingsOptionGroup,
    val bounds: Dim2i,
    val touchBounds: Dim2i,
    val isCollapsed: Boolean,
    val isInViewport: Boolean
)

/**
 * Complete layout snapshot produced by [SettingsUiController] for any renderer (GLES 3.2, desktop, tests).
 */
data class SettingsUiSnapshot(
    val partition: SettingsFramePartition,
    val tabs: List<SettingsTabEntry>,
    val activeTab: SettingsTabId,
    val isSearchMode: Boolean,
    val searchQuery: String,
    val showNoResultsRow: Boolean,
    val groups: List<SettingsOptionGroup>,
    val rows: List<LaidOutOptionRow>,
    val collapsedGroupIds: Set<String>,
    val railScrollOffset: Int,
    val railScrollbarVisible: Boolean,
    val railThumbHeight: Int,
    val railThumbTop: Int,
    val pageScrollOffset: Int,
    val pageScrollbarVisible: Boolean,
    val pageThumbHeight: Int,
    val pageThumbTop: Int,
    val hardwarePresence: InputDevicePresence,
    val activeToast: SettingsToast?,
    val accessibilityNodes: List<AccessibilityControlNode>,
    val groupHeaders: List<LaidOutGroupHeader> = emptyList()
)

/**
 * Platform-independent RSO-style Settings UI controller implementing TDD-034.5 + TDD-034.5.1.
 */
class SettingsUiController(
    private val inputCapabilities: InputCapabilities = ServerInputCapabilities,
    var theme: SettingsTheme = SettingsTheme.CHARCOAL_DEFAULT,
    var metrics: SettingsLayoutMetrics = SettingsLayoutMetrics(),
    private val keybindManager: KeybindManager = KeybindManager()
) {
    private val stateLock = Any()

    @Volatile
    var showDebugTab: Boolean = false
        private set
    @Volatile
    var enableExperiments: Boolean = false
        private set

    @Volatile
    var debugForceKeyboardSection: Boolean = false
        private set
    @Volatile
    var debugForceMouseSection: Boolean = false
        private set
    @Volatile
    var debugForceControllerSection: Boolean = false
        private set

    @Volatile
    var activeTab: SettingsTabId = SettingsTabId.GENERAL
        private set

    @Volatile
    var hardwarePresence: InputDevicePresence = InputDevicePresence.NONE
        private set

    @Volatile
    var activeToast: SettingsToast? = null
        private set

    val railScroll = SectionScrollState()
    val pageScroll = SectionScrollState()
    val searchState = SettingsSearchState()
    val dropdownState = DropdownPopoverState()
    val focusController = SettingsFocusController()
    val strikeThroughManager = SettingsStrikeThroughManager()

    private val collapsedGroups = LinkedHashSet<String>()
    private val collapsedTabGroups = LinkedHashSet<String>()
    private val groupsByTab = LinkedHashMap<SettingsTabId, MutableList<SettingsOptionGroup>>()
    private val recoveryLog = mutableListOf<SettingRecoveryEntry>()
    private val detachedWhileOpen = LinkedHashSet<InputDeviceKind>()
    private val toastListenerList = mutableListOf<(SettingsToast) -> Unit>()

    init {
        hardwarePresence = inputCapabilities.queryPresence()
        inputCapabilities.setDeviceChangeListener { updated ->
            handleDevicePresenceUpdate(updated)
        }
    }

    fun addToastListener(listener: (SettingsToast) -> Unit) {
        synchronized(stateLock) {
            toastListenerList.add(listener)
        }
    }

    fun release() {
        inputCapabilities.release()
    }

    fun clearGroups() {
        synchronized(stateLock) {
            groupsByTab.clear()
        }
    }

    fun registerGroup(group: SettingsOptionGroup) {
        synchronized(stateLock) {
            val list = groupsByTab.getOrPut(group.tabId) { mutableListOf() }
            list.removeAll { it.id == group.id }
            list.add(group)
            for (def in group.options) {
                if (def.controlType == SettingControlType.KEYBIND) {
                    keybindManager.registerPolicy(def.id, def.duplicateBindingPolicy)
                }
            }
        }
    }

    fun getRecoveryEntries(): List<SettingRecoveryEntry> = synchronized(stateLock) { recoveryLog.toList() }

    fun getKeybindManager(): KeybindManager = keybindManager

    fun clearToast(expected: SettingsToast? = null) {
        synchronized(stateLock) {
            if (expected == null || activeToast === expected) {
                activeToast = null
            }
        }
    }

    fun showToast(toast: SettingsToast) {
        emitToast(toast)
    }

    private fun emitToast(toast: SettingsToast) {
        val listeners = synchronized(stateLock) {
            activeToast = toast
            toastListenerList.toList()
        }
        for (listener in listeners) {
            listener(toast)
        }
    }

    fun setShowDebugTab(enabled: Boolean, emitToastNotification: Boolean = true) {
        synchronized(stateLock) {
            showDebugTab = enabled
            if (!enabled && activeTab == SettingsTabId.DEBUG) {
                activeTab = SettingsTabId.GENERAL
            }
        }
        if (emitToastNotification) {
            emitToast(SettingsToastCatalog.forDebugToggle(enabled))
        }
    }

    fun setEnableExperiments(enabled: Boolean, emitToastNotification: Boolean = true) {
        synchronized(stateLock) {
            enableExperiments = enabled
        }
        if (emitToastNotification) {
            emitToast(SettingsToastCatalog.forExperimentsToggle(enabled))
        }
    }

    fun setDebugForceSections(
        keyboard: Boolean? = null,
        mouse: Boolean? = null,
        controller: Boolean? = null
    ) {
        synchronized(stateLock) {
            if (keyboard != null) debugForceKeyboardSection = keyboard
            if (mouse != null) debugForceMouseSection = mouse
            if (controller != null) debugForceControllerSection = controller
        }
    }

    /** Returns visible tabs in locked TDD-034.5 §1.1 order. */
    fun getVisibleTabs(): List<SettingsTabEntry> = synchronized(stateLock) {
        getVisibleTabsLocked()
    }

    private fun getVisibleTabsLocked(): List<SettingsTabEntry> {
        val result = mutableListOf<SettingsTabEntry>()
        for (tab in SettingsTabId.entries.sortedBy { it.order }) {
            val strike = strikeThroughManager.getEffectiveStrike(tabId = tab.wireId)
            when (tab) {
                SettingsTabId.DEBUG -> if (showDebugTab) {
                    result.add(
                        SettingsTabEntry(
                            tabId = tab,
                            label = tab.displayName,
                            isLocked = strike.isStruck,
                            isStrikethrough = strike.isStruck,
                            isSelected = activeTab == tab,
                            isFocusable = true,
                            strikeAnnouncement = strike.toAccessibilityAnnouncement()
                        )
                    )
                }
                SettingsTabId.EXPERIMENTS -> {
                    val locked = !enableExperiments || strike.isStruck
                    result.add(
                        SettingsTabEntry(
                            tabId = tab,
                            label = tab.displayName,
                            isLocked = locked,
                            isStrikethrough = locked,
                            isSelected = activeTab == tab,
                            // Greyed Experiments / struck tab remains focusable so activation triggers locked toast.
                            isFocusable = true,
                            strikeAnnouncement = strike.toAccessibilityAnnouncement()
                        )
                    )
                }
                else -> result.add(
                    SettingsTabEntry(
                        tabId = tab,
                        label = tab.displayName,
                        isLocked = strike.isStruck,
                        isStrikethrough = strike.isStruck,
                        isSelected = activeTab == tab,
                        isFocusable = true,
                        strikeAnnouncement = strike.toAccessibilityAnnouncement()
                    )
                )
            }
        }
        return result
    }

    /**
     * Selects a tab by ID. Returns `false` if blocked (e.g., locked Experiments tab shows toast,
     * struck tab shows strike-through toast, hidden Debug tab is ignored).
     */
    fun selectTab(tabId: SettingsTabId): Boolean {
        var emitToastPayload: SettingsToast? = null
        var shouldRefreshHardware = false
        val selected = synchronized(stateLock) {
            if (tabId == SettingsTabId.DEBUG && !showDebugTab) {
                return@synchronized false
            }
            val strike = strikeThroughManager.getEffectiveStrike(tabId = tabId.wireId)
            if (strike.isStruck) {
                emitToastPayload = strike.toToast(tabId.displayName)
                return@synchronized false
            }
            if (tabId == SettingsTabId.EXPERIMENTS && !enableExperiments) {
                emitToastPayload = SettingsToastCatalog.EXPERIMENTS_LOCKED
                return@synchronized false
            }
            dropdownState.dismiss()
            if (activeTab != tabId) {
                activeTab = tabId
                pageScroll.setOffset(0)
                detachedWhileOpen.clear()
            }
            shouldRefreshHardware = (tabId == SettingsTabId.CONTROLS)
            true
        }
        emitToastPayload?.let {
            emitToast(it)
            return false
        }
        if (shouldRefreshHardware) {
            refreshHardwarePresence()
        }
        return selected
    }

    /** Explicit manual or tab-open hardware re-query (TDD-034.5.1 §4). */
    fun refreshHardwarePresence(): InputDevicePresence {
        val next = inputCapabilities.queryPresence()
        handleDevicePresenceUpdate(next)
        return next
    }

    private fun handleDevicePresenceUpdate(updated: InputDevicePresence) {
        synchronized(stateLock) {
            val prev = hardwarePresence
            hardwarePresence = updated
            if (activeTab == SettingsTabId.CONTROLS) {
                for (kind in listOf(InputDeviceKind.KEYBOARD, InputDeviceKind.MOUSE, InputDeviceKind.CONTROLLER)) {
                    if (prev.isPresent(kind) && !updated.isPresent(kind)) {
                        // Keep visible with truthful note rather than silently disappearing under the user's cursor.
                        detachedWhileOpen.add(kind)
                    } else if (updated.isPresent(kind)) {
                        detachedWhileOpen.remove(kind)
                    }
                }
            }
        }
    }

    fun isGroupCollapsed(groupId: String): Boolean = synchronized(stateLock) { groupId in collapsedGroups }

    fun toggleGroupCollapsed(groupId: String) {
        synchronized(stateLock) {
            if (!collapsedGroups.add(groupId)) {
                collapsedGroups.remove(groupId)
            }
        }
    }

    fun toggleTabGroupCollapsed(tabGroupId: String) {
        synchronized(stateLock) {
            if (!collapsedTabGroups.add(tabGroupId)) {
                collapsedTabGroups.remove(tabGroupId)
            }
        }
    }

    fun bindKeyFromText(
        settingId: String,
        rawText: String?,
        expectedDevice: InputDeviceKind? = null
    ): KeybindUpdateResult {
        val parsed = InputBindingParser.parseTextEntry(rawText, expectedDevice)
        return if (parsed == null && !rawText.isNullOrBlank()) {
            KeybindUpdateResult(
                accepted = false,
                binding = keybindManager.getBinding(settingId),
                rejectedReason = "Unrecognized binding identifier '$rawText'."
            )
        } else {
            keybindManager.setBinding(settingId, parsed)
        }
    }

    fun handleEscape(): Boolean {
        if (dropdownState.handleEscape()) return true
        if (searchState.isActive) {
            searchState.clear()
            return true
        }
        return false
    }

    fun moveFocus(direction: Int, frame: Dim2i): String? {
        val snap = computeSnapshot(frame)
        val railIds = snap.tabs.filter { it.isFocusable }.map { "tab:${it.tabId.wireId}" }
        val pageIds = snap.rows.map { it.definition.id }
        val target = focusController.moveFocus(direction, railIds, pageIds)
        if (target != null) {
            if (focusController.activeScope == SettingsFocusScope.TAB_RAIL) {
                val entry = snap.tabs.firstOrNull { "tab:${it.tabId.wireId}" == target }
                if (entry != null) {
                    val top = entry.bounds.y - snap.partition.railRect.y + railScroll.offset
                    railScroll.ensureVisible(top, top + entry.bounds.height)
                }
            } else {
                val row = snap.rows.firstOrNull { it.definition.id == target }
                if (row != null) {
                    val top = row.touchBounds.y - snap.partition.pageRect.y + pageScroll.offset
                    pageScroll.ensureVisible(top, top + row.touchBounds.height)
                }
            }
        }
        return target
    }

    fun activateFocused(frame: Dim2i): Boolean {
        val activeId = focusController.activeFocusedId ?: return false
        if (focusController.activeScope == SettingsFocusScope.TAB_RAIL && activeId.startsWith("tab:")) {
            val wire = activeId.removePrefix("tab:")
            val tabId = SettingsTabId.fromWireId(wire) ?: return false
            return selectTab(tabId)
        }
        return activeId.isNotEmpty() && frame.width > 0
    }

    /** Returns active groups for a tab, enforcing dynamic Controls hardware sections & truthful notes. */
    fun resolveGroupsForTab(tabId: SettingsTabId): List<SettingsOptionGroup> = synchronized(stateLock) {
        resolveGroupsForTabLocked(tabId)
    }

    private fun resolveGroupsForTabLocked(tabId: SettingsTabId): List<SettingsOptionGroup> {
        val raw = groupsByTab[tabId]?.toList().orEmpty()
        if (tabId != SettingsTabId.CONTROLS) return raw

        val out = mutableListOf<SettingsOptionGroup>()
        for (group in raw) {
            val kind = group.deviceKind
            if (kind == null) {
                out.add(group)
                continue
            }
            val present = hardwarePresence.isPresent(kind)
            val forced = when (kind) {
                InputDeviceKind.TOUCH -> true // Always present on mobile
                InputDeviceKind.KEYBOARD -> debugForceKeyboardSection
                InputDeviceKind.MOUSE -> debugForceMouseSection
                InputDeviceKind.CONTROLLER -> debugForceControllerSection
            }
            val keptOpenAfterDisconnect = kind in detachedWhileOpen
            if (present || forced || keptOpenAfterDisconnect) {
                val note = if (!present) {
                    "no ${kind.displayName.lowercase()} detected"
                } else {
                    null
                }
                out.add(group.copy(hardwareNote = note))
            }
        }
        return out
    }

    /** Computes full integer-geometry layout snapshot for the given frame bounds. */
    fun computeSnapshot(frame: Dim2i): SettingsUiSnapshot = synchronized(stateLock) {
        val partition = SettingsLayoutCalculator.computePartition(frame, metrics)
        val rawTabs = getVisibleTabsLocked()

        // Rail vertical layout with TAB_HEADER_HEIGHT, TAB_HEIGHT, TAB_HEADER_PADDING
        var railCursorY = metrics.tabHeaderHeight + metrics.tabHeaderPadding
        val laidOutTabs = mutableListOf<SettingsTabEntry>()
        for (entry in rawTabs) {
            val tabBounds = Dim2i(
                x = partition.railRect.x,
                y = partition.railRect.y + railCursorY - railScroll.offset,
                width = (partition.railRect.width - metrics.scrollbarWidth).coerceAtLeast(0),
                height = metrics.tabHeight
            )
            laidOutTabs.add(entry.copy(bounds = tabBounds))
            railCursorY += metrics.tabHeight + metrics.optionGroupPadding
        }
        railScroll.updateBounds(contentHeight = railCursorY, viewportHeight = partition.railRect.height)

        val isSearchMode = searchState.isActive
        val activeGroups = if (isSearchMode) {
            buildSearchResultGroupsLocked()
        } else {
            resolveGroupsForTabLocked(activeTab)
        }

        // Page vertical layout with independent scroll offset and collapsible group skipping
        val pageInnerW = (partition.pageRect.width - metrics.scrollbarWidth).coerceAtLeast(0)
        var pageCursorY = 0
        val laidOutRows = mutableListOf<LaidOutOptionRow>()
        val laidOutHeaders = mutableListOf<LaidOutGroupHeader>()
        val stride = metrics.effectiveRowStride
        val overlayTouch = metrics.enforcedOverlayTouchTarget

        for (group in activeGroups) {
            val hasHeader = !isSearchMode || group.label.isNotBlank()
            if (hasHeader) {
                val headerVisualTop = partition.pageRect.y + pageCursorY + metrics.optionGroupLabelTopOffset - pageScroll.offset
                val headerH = metrics.optionGroupLabelHeight
                val touchH = maxOf(headerH, metrics.enforcedMinTouchTarget)
                val headerBounds = Dim2i(partition.pageRect.x, headerVisualTop, pageInnerW, headerH)
                val headerTouch = Dim2i(
                    x = partition.pageRect.x,
                    y = headerVisualTop - (touchH - headerH) / 2,
                    width = pageInnerW,
                    height = touchH
                )
                val headerInView = headerBounds.bottom > partition.pageRect.y && headerBounds.y < partition.pageRect.bottom
                laidOutHeaders.add(
                    LaidOutGroupHeader(
                        group = group,
                        bounds = headerBounds,
                        touchBounds = headerTouch,
                        isCollapsed = !isSearchMode && group.id in collapsedGroups,
                        isInViewport = headerInView
                    )
                )
                pageCursorY += metrics.optionGroupLabelTopOffset + metrics.optionGroupLabelHeight
            }

            if (!isSearchMode && group.id in collapsedGroups) {
                pageCursorY += metrics.optionGroupPadding
                continue
            }

            for (def in group.options) {
                val (visual, touch) = SettingsLayoutCalculator.computeRowBounds(
                    x = partition.pageRect.x,
                    slotTopY = partition.pageRect.y + pageCursorY - pageScroll.offset,
                    width = pageInnerW,
                    metrics = metrics
                )
                val overlaySize = overlayTouch.coerceAtMost(touch.height)
                val overlayBounds = Dim2i(
                    x = (touch.right - overlaySize).coerceAtLeast(touch.x),
                    y = touch.y,
                    width = overlaySize,
                    height = overlaySize
                )
                val inViewport = touch.bottom > partition.pageRect.y && touch.y < partition.pageRect.bottom
                val isFocused = focusController.activeScope == SettingsFocusScope.PAGE_FRAME &&
                    focusController.focusedPageId == def.id
                val rowStrike = strikeThroughManager.getEffectiveStrike(
                    tabId = group.tabId.wireId,
                    sectionId = group.id,
                    settingId = def.id
                )
                laidOutRows.add(
                    LaidOutOptionRow(
                        definition = def,
                        groupLabel = group.label,
                        tabLabel = group.tabId.displayName,
                        visualBounds = visual,
                        touchBounds = touch,
                        overlayTouchBounds = overlayBounds,
                        isInViewport = inViewport,
                        isFocused = isFocused,
                        isStruck = rowStrike.isStruck,
                        strikeAnnouncement = rowStrike.toAccessibilityAnnouncement()
                    )
                )
                pageCursorY += stride
            }
            pageCursorY += metrics.optionGroupPadding
        }

        pageScroll.updateBounds(contentHeight = pageCursorY, viewportHeight = partition.pageRect.height)

        val railIds = laidOutTabs.filter { it.isFocusable }.map { "tab:${it.tabId.wireId}" }
        val pageIds = laidOutRows.map { it.definition.id }
        focusController.reconcile(railIds, pageIds)

        val a11yNodes = mutableListOf<AccessibilityControlNode>()
        for (tab in laidOutTabs) {
            if (!tab.isFocusable) continue
            a11yNodes.add(
                AccessibilityControlNode(
                    id = "tab:${tab.tabId.wireId}",
                    label = tab.label,
                    valueText = when {
                        tab.strikeAnnouncement.isNotEmpty() -> tab.strikeAnnouncement
                        tab.isLocked -> "Locked"
                        tab.isSelected -> "Selected"
                        else -> ""
                    },
                    controlType = null,
                    focusScope = SettingsFocusScope.TAB_RAIL,
                    bounds = tab.bounds,
                    enabled = true,
                    isFocused = focusController.activeScope == SettingsFocusScope.TAB_RAIL &&
                        focusController.focusedRailId == "tab:${tab.tabId.wireId}"
                )
            )
        }
        for (row in laidOutRows) {
            a11yNodes.add(
                AccessibilityControlNode(
                    id = row.definition.id,
                    label = row.definition.label,
                    valueText = if (row.strikeAnnouncement.isNotEmpty()) {
                        row.strikeAnnouncement
                    } else {
                        row.definition.defaultValue?.toString().orEmpty()
                    },
                    controlType = row.definition.controlType,
                    focusScope = SettingsFocusScope.PAGE_FRAME,
                    bounds = row.touchBounds,
                    enabled = true,
                    isFocused = row.isFocused
                )
            )
        }

        val noResults = isSearchMode && laidOutRows.isEmpty()

        return SettingsUiSnapshot(
            partition = partition,
            tabs = laidOutTabs,
            activeTab = activeTab,
            isSearchMode = isSearchMode,
            searchQuery = searchState.query,
            showNoResultsRow = noResults,
            groups = activeGroups,
            rows = laidOutRows,
            collapsedGroupIds = collapsedGroups.toSet(),
            railScrollOffset = railScroll.offset,
            railScrollbarVisible = railScroll.isScrollbarVisible,
            railThumbHeight = railScroll.thumbHeight(metrics.minScrollbarThumbHeight),
            railThumbTop = railScroll.thumbPosition(partition.railRect.height, metrics.minScrollbarThumbHeight),
            pageScrollOffset = pageScroll.offset,
            pageScrollbarVisible = pageScroll.isScrollbarVisible,
            pageThumbHeight = pageScroll.thumbHeight(metrics.minScrollbarThumbHeight),
            pageThumbTop = pageScroll.thumbPosition(partition.pageRect.height, metrics.minScrollbarThumbHeight),
            hardwarePresence = hardwarePresence,
            activeToast = activeToast,
            accessibilityNodes = a11yNodes,
            groupHeaders = laidOutHeaders
        )
    }

    private fun buildSearchResultGroupsLocked(): List<SettingsOptionGroup> {
        val grouped = mutableListOf<SettingsOptionGroup>()
        for (tab in SettingsTabId.entries.sortedBy { it.order }) {
            if (tab == SettingsTabId.DEBUG && !showDebugTab) continue
            for (group in resolveGroupsForTabLocked(tab)) {
                val matched = group.options.filter { def ->
                    searchState.matches(def.label, def.id, group.label)
                }
                if (matched.isNotEmpty()) {
                    grouped.add(
                        group.copy(
                            label = "${tab.displayName} / ${group.label}",
                            options = matched
                        )
                    )
                }
            }
        }
        return grouped
    }
}
