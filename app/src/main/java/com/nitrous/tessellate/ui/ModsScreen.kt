package com.nitrous.tessellate.ui

import android.content.Context
import android.graphics.RectF
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.Shader
import com.nitrous.tessellate.modding.ConsentTier
import com.nitrous.tessellate.modding.LoadedMod
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModRegistry

/**
 * Single item row in the consent modal displaying capability name, tier, and warning.
 */
data class ModConsentItemSnapshot(
    val capability: String,
    val tier: ConsentTier,
    val description: String,
    val warningText: String?,
    val modReason: String? = null,
    val shortName: String = capability,
    val isLowerHumiliation: Boolean = false,
    val isUpperHumiliation: Boolean = false,
    val isEnginePermission: Boolean = false,
    val isExpanded: Boolean = false,
    val helpButton: UiButton? = null
)

/**
 * Immutable modal snapshot for TDD-031 / TDD-032.5 permission consent prompt.
 */
data class ModConsentModalSnapshot(
    val modId: String,
    val modName: String,
    val modalRect: RectF,
    val items: List<ModConsentItemSnapshot>,
    val allowButton: UiButton,
    val denyButton: UiButton,
    val hasUltraTier: Boolean = false,
    val hasEngineTier: Boolean = false,
    val isMandatoryEnginePrompt: Boolean = false
)

/**
 * Immutable snapshot of a single mod row in the Left Panel of [ModsScreen].
 */
data class ModListItemSnapshot(
    val mod: LoadedMod,
    val rowButton: UiButton,
    val iconRect: RectF,
    val isSelected: Boolean,
    val isDisabled: Boolean,
    val isError: Boolean,
    val alpha: Float,
    val isIconDesaturated: Boolean,
    val hasErrorBadge: Boolean
)

/**
 * Immutable snapshot of the Right Panel details for the currently selected mod.
 */
data class ModDetailsSnapshot(
    val mod: LoadedMod,
    val titleText: String,
    val subtitleText: String,
    val authorText: String,
    val statusText: String,
    val isError: Boolean,
    val missingDependencyLines: List<String>,
    val descriptionLines: List<String>,
    val toggleButton: UiButton,
    val configButton: UiButton?,
    val linkButtons: List<Pair<String, UiButton>>
)

/**
 * Immutable render snapshot for [ModsScreen], atomically swapped for GL-thread rendering.
 */
data class ModsRenderSnapshot(
    val titleCenterX: Float,
    val titleCenterY: Float,
    val titleScale: Int,
    val buttonFontScale: Int,
    val leftPanelRect: RectF,
    val rightPanelRect: RectF,
    val searchBarRect: RectF,
    val searchQuery: String,
    val isSearchFocused: Boolean,
    val searchCursorIndex: Int,
    val rows: List<ModListItemSnapshot>,
    val totalFilteredCount: Int,
    val scrollUpButton: UiButton?,
    val scrollDownButton: UiButton?,
    val details: ModDetailsSnapshot?,
    val restartBannerText: String?,
    val statusBannerText: String?,
    val backButton: UiButton,
    val openModsFolderButton: UiButton,
    val shareLogsButton: UiButton,
    val interactiveButtons: List<UiButton>,
    val consentModal: ModConsentModalSnapshot? = null
)

/**
 * Forge-inspired Mod Menu UI (TDD-028B):
 * - Split screen with Left Panel (real-time Search Bar + scrollable mod list)
 *   and Right Panel (mod details, missing dependency diagnostics, Config button, clickable links)
 * - Bottom bar with Back, Open Mods Folder, and Share Logs.
 */
class ModsScreen(
    private val context: Context,
    private val engine: TessellateEngine
) {
    private val layoutLock = Any()

    val backButton = UiButton(MenuButtonId.MODS_BACK, "Back", enabled = true)
    val openModsFolderButton = UiButton(MenuButtonId.MODS_OPEN_FOLDER, "Open Mods Folder", enabled = true)
    val shareLogsButton = UiButton(MenuButtonId.MODS_SHARE_LOGS, "Share Logs", enabled = true)

    private val scrollUpButton = UiButton(MenuButtonId.MODS_DYNAMIC, "^", actionKey = "scroll_up")
    private val scrollDownButton = UiButton(MenuButtonId.MODS_DYNAMIC, "v", actionKey = "scroll_down")
    private val searchFocusButton = UiButton(MenuButtonId.MODS_DYNAMIC, "", actionKey = "focus_search")

    val searchBarRect = RectF()
    val leftPanelRect = RectF()
    val rightPanelRect = RectF()

    @Volatile
    var useNativeTextInputs: Boolean = false

    @Volatile
    var searchQuery: String = ""
        private set

    @Volatile
    var isSearchFocused: Boolean = false

    @Volatile
    var searchCursorIndex: Int = 0

    @Volatile
    var selectedModId: String? = null
        private set

    private val expandedConsentCapabilities = LinkedHashSet<String>()

    @Volatile
    var statusBannerText: String? = null
        private set

    @Volatile
    var activeConsentModId: String? = null
        private set

    private var surfaceWidth: Int = 1920
    private var surfaceHeight: Int = 1080
    private var scrollOffsetRows: Int = 0
    private var maxVisibleRows: Int = 5

    @Volatile
    var currentSnapshot = ModsRenderSnapshot(
        titleCenterX = 960f,
        titleCenterY = 48f,
        titleScale = 3,
        buttonFontScale = 2,
        leftPanelRect = RectF(),
        rightPanelRect = RectF(),
        searchBarRect = RectF(),
        searchQuery = "",
        isSearchFocused = false,
        searchCursorIndex = 0,
        rows = emptyList(),
        totalFilteredCount = 0,
        scrollUpButton = null,
        scrollDownButton = null,
        details = null,
        restartBannerText = null,
        statusBannerText = null,
        backButton = backButton.copyForSnapshot(),
        openModsFolderButton = openModsFolderButton.copyForSnapshot(),
        shareLogsButton = shareLogsButton.copyForSnapshot(),
        interactiveButtons = emptyList()
    )
        private set

    fun getInteractiveButtons(): List<UiButton> = currentSnapshot.interactiveButtons

    fun onOpened() {
        synchronized(layoutLock) {
            statusBannerText = null
            isSearchFocused = false
            scrollOffsetRows = 0
            val pending = engine.modRegistry.getPendingEngineConsentMod()
                ?: engine.modRegistry.getAllMods().firstOrNull { it.pendingConsent }
            activeConsentModId = pending?.manifest?.id
            rebuildLayoutLocked()
        }
    }

    fun openConsentModal(modId: String) {
        synchronized(layoutLock) {
            activeConsentModId = modId
            rebuildLayoutLocked()
        }
    }

    /**
     * Handles Back / Escape navigation in [ModsScreen].
     * Returns `true` if consumed. Mandatory Engine-tier consent prompts (TDD-035.2 §2.1)
     * cannot be dismissed with Back/Escape — the user must explicitly Allow or Deny.
     */
    fun handleBackOrEscape(): Boolean {
        synchronized(layoutLock) {
            val activeId = activeConsentModId ?: return false
            val activeMod = engine.modRegistry.getMod(activeId)
            if (activeMod?.pendingEngineConsent == true) {
                return true
            }
            activeConsentModId = null
            expandedConsentCapabilities.clear()
            rebuildLayoutLocked()
            return true
        }
    }

    fun refreshMods() {
        synchronized(layoutLock) {
            rebuildLayoutLocked()
        }
    }

    fun setSearchQuery(query: String, cursorPos: Int = query.length) {
        synchronized(layoutLock) {
            if (searchQuery != query) {
                searchQuery = query
                scrollOffsetRows = 0
            }
            searchCursorIndex = cursorPos.coerceIn(0, query.length)
            rebuildLayoutLocked()
        }
    }

    fun selectMod(modId: String) {
        synchronized(layoutLock) {
            selectedModId = modId
            statusBannerText = null
            rebuildLayoutLocked()
        }
    }

    fun onSurfaceChanged(width: Int, height: Int) {
        synchronized(layoutLock) {
            surfaceWidth = width.coerceAtLeast(1)
            surfaceHeight = height.coerceAtLeast(1)
            rebuildLayoutLocked()
        }
    }

    fun clearHoverStates() {
        synchronized(layoutLock) {
            currentSnapshot.interactiveButtons.forEach { it.isHovered = false }
            backButton.isHovered = false
            openModsFolderButton.isHovered = false
            shareLogsButton.isHovered = false
            scrollUpButton.isHovered = false
            scrollDownButton.isHovered = false
            searchFocusButton.isHovered = false
        }
    }

    private fun rebuildLayoutLocked() {
        val w = surfaceWidth.toFloat().coerceAtLeast(1f)
        val h = surfaceHeight.toFloat().coerceAtLeast(1f)

        val titleScale = if (h >= 780f && w >= 1200f) 4 else 3
        val buttonFontScale = 2
        val titleCenterX = w * 0.5f
        val titleCenterY = (h * 0.068f).coerceAtLeast(32f)

        val marginX = (w * 0.035f).coerceIn(24f, 64f)
        val panelGap = (w * 0.02f).coerceIn(16f, 32f)
        val footerHeight = (h * 0.085f).coerceIn(48f, 60f)
        val footerBottom = h - 18f
        val footerTop = footerBottom - footerHeight

        val restartBanner = engine.modRegistry.restartBannerMessage
        val activeStatus = statusBannerText?.takeIf { it.isNotBlank() }
        val hasBanner = restartBanner != null || activeStatus != null
        val bannerSpace = if (hasBanner) 38f else 0f

        val bodyTop = (titleCenterY + 34f).coerceAtLeast(64f)
        val bodyBottom = (footerTop - bannerSpace - 14f).coerceAtLeast(bodyTop + 160f)

        val totalBodyWidth = (w - marginX * 2f).coerceAtLeast(480f)
        val leftWidth = (totalBodyWidth * 0.40f).coerceAtLeast(240f)
        leftPanelRect.set(marginX, bodyTop, marginX + leftWidth, bodyBottom)
        rightPanelRect.set(leftPanelRect.right + panelGap, bodyTop, w - marginX, bodyBottom)

        // Left Panel: Search bar + scrollable mod list
        val pad = 12f
        val searchHeight = 48f
        searchBarRect.set(
            leftPanelRect.left + pad,
            leftPanelRect.top + pad,
            leftPanelRect.right - pad,
            leftPanelRect.top + pad + searchHeight
        )
        searchFocusButton.rect.set(searchBarRect)

        val allMods = engine.modRegistry.mods
        val q = searchQuery.trim()
        val filteredMods = if (q.isEmpty()) {
            allMods
        } else {
            allMods.filter { mod ->
                mod.manifest.name.contains(q, ignoreCase = true) ||
                    mod.manifest.author.contains(q, ignoreCase = true)
            }
        }

        if (filteredMods.isEmpty()) {
            selectedModId = null
        } else if (selectedModId == null || filteredMods.none { it.manifest.id == selectedModId }) {
            selectedModId = filteredMods.first().manifest.id
        }

        val listTop = searchBarRect.bottom + 10f
        val listBottom = leftPanelRect.bottom - pad
        val rowHeight = 64f
        val rowGap = 8f
        val stride = rowHeight + rowGap
        val availListH = (listBottom - listTop).coerceAtLeast(rowHeight)
        maxVisibleRows = ((availListH + rowGap) / stride).toInt().coerceIn(1, 10)

        val maxScroll = (filteredMods.size - maxVisibleRows).coerceAtLeast(0)
        scrollOffsetRows = scrollOffsetRows.coerceIn(0, maxScroll)

        val hasScrollbar = filteredMods.size > maxVisibleRows
        val scrollColW = if (hasScrollbar) 52f else 0f
        val rowRight = (leftPanelRect.right - pad - if (hasScrollbar) scrollColW + 6f else 0f)
            .coerceAtLeast(leftPanelRect.left + pad + 140f)

        val visibleMods = filteredMods.drop(scrollOffsetRows).take(maxVisibleRows)
        val rowSnapshots = mutableListOf<ModListItemSnapshot>()
        val interactive = mutableListOf<UiButton>()

        if (!useNativeTextInputs) {
            interactive.add(searchFocusButton.copyForSnapshot().apply { isHovered = false })
        }

        for ((idx, mod) in visibleMods.withIndex()) {
            val rTop = listTop + idx * stride
            val rBottom = rTop + rowHeight
            val isDisabled = !mod.isEnabled || mod.status == com.nitrous.tessellate.modding.ModStatus.DISABLED
            val isError = mod.status.isErrorStatus()
            val isSelected = (mod.manifest.id == selectedModId)
            val rowBtn = UiButton(
                id = MenuButtonId.MODS_DYNAMIC,
                label = mod.manifest.name,
                enabled = true,
                isSelected = isSelected,
                actionKey = "select:${mod.manifest.id}"
            ).apply {
                rect.set(leftPanelRect.left + pad, rTop, rowRight, rBottom)
            }
            val iconDim = (rowHeight - 12f).coerceIn(32f, 52f)
            val iconRect = RectF(
                rowBtn.rect.left + 8f,
                rowBtn.rect.centerY() - iconDim * 0.5f,
                rowBtn.rect.left + 8f + iconDim,
                rowBtn.rect.centerY() + iconDim * 0.5f
            )
            rowSnapshots.add(
                ModListItemSnapshot(
                    mod = mod,
                    rowButton = rowBtn,
                    iconRect = iconRect,
                    isSelected = isSelected,
                    isDisabled = isDisabled,
                    isError = isError,
                    alpha = if (isDisabled) 0.5f else 1.0f,
                    isIconDesaturated = isDisabled,
                    hasErrorBadge = isError
                )
            )
            interactive.add(rowBtn)
        }

        var scrollUpSnap: UiButton? = null
        var scrollDownSnap: UiButton? = null
        if (hasScrollbar) {
            val scrollLeft = rowRight + 6f
            val scrollSize = 48f
            scrollUpButton.enabled = scrollOffsetRows > 0
            scrollUpButton.rect.set(scrollLeft, listTop, scrollLeft + scrollSize, listTop + scrollSize)
            scrollDownButton.enabled = scrollOffsetRows < maxScroll
            scrollDownButton.rect.set(scrollLeft, listBottom - scrollSize, scrollLeft + scrollSize, listBottom)
            scrollUpSnap = scrollUpButton.copyForSnapshot().apply { isHovered = false }
            scrollDownSnap = scrollDownButton.copyForSnapshot().apply { isHovered = false }
            interactive.add(scrollUpSnap)
            interactive.add(scrollDownSnap)
        } else {
            scrollUpButton.rect.setEmpty()
            scrollDownButton.rect.setEmpty()
        }

        // Right Panel: Details for selected mod
        val selectedMod = filteredMods.firstOrNull { it.manifest.id == selectedModId }
        val detailsSnapshot = selectedMod?.let { mod ->
            buildDetailsSnapshotLocked(mod, rightPanelRect, buttonFontScale, interactive)
        }

        // Bottom Bar: Back, Open Mods Folder, Share Logs (>=48dp height)
        val btnGap = 16f
        val barWidth = (w - marginX * 2f).coerceAtLeast(480f)
        val backW = (barWidth * 0.22f).coerceIn(150f, 240f)
        val folderW = (barWidth * 0.36f).coerceIn(240f, 380f)
        val logsW = (barWidth * 0.28f).coerceIn(190f, 300f)
        val totalBarW = backW + folderW + logsW + btnGap * 2f
        val startX = (w - totalBarW) * 0.5f

        backButton.rect.set(startX, footerTop, startX + backW, footerBottom)
        openModsFolderButton.rect.set(backButton.rect.right + btnGap, footerTop, backButton.rect.right + btnGap + folderW, footerBottom)
        shareLogsButton.rect.set(openModsFolderButton.rect.right + btnGap, footerTop, openModsFolderButton.rect.right + btnGap + logsW, footerBottom)

        val backSnap = backButton.copyForSnapshot().apply { isHovered = false }
        val folderSnap = openModsFolderButton.copyForSnapshot().apply { isHovered = false }
        val logsSnap = shareLogsButton.copyForSnapshot().apply { isHovered = false }
        interactive.add(backSnap)
        interactive.add(folderSnap)
        interactive.add(logsSnap)

        val modalSnapshot = activeConsentModId?.let { cId ->
            val cMod = engine.modRegistry.getMod(cId)
            if (cMod != null && (cMod.manifest.permissions.capabilities.isNotEmpty() || cMod.manifest.permissions.targetedGrants.isNotEmpty())) {
                val modalW = (w * 0.78f).coerceIn(500f, 1080f)
                val modalH = (h * 0.84f).coerceIn(400f, 820f)
                val modalL = (w - modalW) * 0.5f
                val modalT = (h - modalH) * 0.5f
                val modalRect = RectF(modalL, modalT, modalL + modalW, modalT + modalH)

                val modalContentLeft = modalRect.left + 24f
                val modalContentW = (modalRect.width() - 48f).coerceAtLeast(160f)
                var rowPreviewY = modalRect.top + 52f
                val plainItems = cMod.manifest.permissions.capabilities.sorted().map { cap ->
                    val desc = ModCapabilities.describe(cap)
                    val isExpanded = expandedConsentCapabilities.contains(cap)
                    val helpBtn = UiButton(
                        id = MenuButtonId.MODS_DYNAMIC,
                        label = "?",
                        enabled = true,
                        actionKey = "consent_toggle_help:$cap"
                    ).apply {
                        rect.set(
                            modalContentLeft + modalContentW - 48f,
                            rowPreviewY,
                            modalContentLeft + modalContentW,
                            rowPreviewY + 48f
                        )
                    }
                    rowPreviewY += if (isExpanded) 86f else 54f
                    ModConsentItemSnapshot(
                        capability = cap,
                        tier = desc.tier,
                        description = desc.description,
                        warningText = desc.warningText,
                        modReason = cMod.manifest.permissions.reasonFor(cap),
                        shortName = desc.shortName,
                        isLowerHumiliation = desc.isLowerHumiliation,
                        isUpperHumiliation = desc.isUpperHumiliation,
                        isEnginePermission = desc.isEnginePermission,
                        isExpanded = isExpanded,
                        helpButton = helpBtn
                    )
                }
                val grantItems = cMod.manifest.permissions.targetedGrants.map { g ->
                    val cap = g.normalizedCapability
                    val desc = ModCapabilities.describe(cap)
                    val target = g.normalizedTargetModId ?: "unknown"
                    val key = "$cap@$target"
                    val isExpanded = expandedConsentCapabilities.contains(key)
                    val helpBtn = UiButton(
                        id = MenuButtonId.MODS_DYNAMIC,
                        label = "?",
                        enabled = true,
                        actionKey = "consent_toggle_help:$key"
                    ).apply {
                        rect.set(
                            modalContentLeft + modalContentW - 48f,
                            rowPreviewY,
                            modalContentLeft + modalContentW,
                            rowPreviewY + 48f
                        )
                    }
                    rowPreviewY += if (isExpanded) 86f else 54f
                    ModConsentItemSnapshot(
                        capability = key,
                        tier = desc.tier,
                        description = "${desc.description} Target mod: $target.",
                        warningText = desc.warningText,
                        modReason = cMod.manifest.permissions.reasonFor(cap),
                        shortName = "${desc.shortName} -> $target",
                        isLowerHumiliation = desc.isLowerHumiliation,
                        isUpperHumiliation = desc.isUpperHumiliation,
                        isEnginePermission = desc.isEnginePermission,
                        isExpanded = isExpanded,
                        helpButton = helpBtn
                    )
                }
                val items = plainItems + grantItems
                val hasUltraTier = items.any { it.tier == ConsentTier.ULTRA }
                val hasUpperTier = items.any { it.isUpperHumiliation }
                val hasEngineTier = items.any { it.tier == ConsentTier.ENGINE || it.isEnginePermission }
                val isMandatoryEnginePrompt = cMod.pendingEngineConsent

                val btnW = 180f
                val btnH = 50f
                val btnY = modalRect.bottom - pad - btnH
                val allowBtn = UiButton(
                    id = MenuButtonId.MODS_DYNAMIC,
                    label = if (hasUpperTier) "[ GRANT ]" else "Allow",
                    enabled = true,
                    actionKey = "consent_allow:${cMod.manifest.id}"
                ).apply {
                    rect.set(modalRect.centerX() - btnW - 12f, btnY, modalRect.centerX() - 12f, btnY + btnH)
                }
                val denyBtn = UiButton(
                    id = MenuButtonId.MODS_DYNAMIC,
                    label = if (hasUpperTier) "[ DENY ]" else "Deny",
                    enabled = true,
                    actionKey = "consent_deny:${cMod.manifest.id}"
                ).apply {
                    rect.set(modalRect.centerX() + 12f, btnY, modalRect.centerX() + btnW + 12f, btnY + btnH)
                }

                ModConsentModalSnapshot(
                    modId = cMod.manifest.id,
                    modName = cMod.manifest.name,
                    modalRect = modalRect,
                    items = items,
                    allowButton = allowBtn,
                    denyButton = denyBtn,
                    hasUltraTier = hasUltraTier,
                    hasEngineTier = hasEngineTier,
                    isMandatoryEnginePrompt = isMandatoryEnginePrompt
                )
            } else {
                null
            }
        }

        val effectiveInteractive = if (modalSnapshot != null) {
            buildList {
                add(modalSnapshot.allowButton)
                add(modalSnapshot.denyButton)
                for (item in modalSnapshot.items) {
                    item.helpButton?.let { add(it) }
                }
            }
        } else {
            interactive.toList()
        }

        currentSnapshot = ModsRenderSnapshot(
            titleCenterX = titleCenterX,
            titleCenterY = titleCenterY,
            titleScale = titleScale,
            buttonFontScale = buttonFontScale,
            leftPanelRect = RectF(leftPanelRect),
            rightPanelRect = RectF(rightPanelRect),
            searchBarRect = RectF(searchBarRect),
            searchQuery = searchQuery,
            isSearchFocused = isSearchFocused,
            searchCursorIndex = searchCursorIndex,
            rows = rowSnapshots,
            totalFilteredCount = filteredMods.size,
            scrollUpButton = scrollUpSnap,
            scrollDownButton = scrollDownSnap,
            details = detailsSnapshot,
            restartBannerText = restartBanner,
            statusBannerText = activeStatus,
            backButton = backSnap,
            openModsFolderButton = folderSnap,
            shareLogsButton = logsSnap,
            interactiveButtons = effectiveInteractive,
            consentModal = modalSnapshot
        )
    }

    private fun buildDetailsSnapshotLocked(
        mod: LoadedMod,
        panel: RectF,
        fontScale: Int,
        interactive: MutableList<UiButton>
    ): ModDetailsSnapshot {
        val pad = 18f
        val innerLeft = panel.left + pad
        val innerRight = panel.right - pad
        val innerWidth = (innerRight - innerLeft).coerceAtLeast(180f)

        val btnH = 48f
        val btnGap = 12f
        val actionTop = panel.top + pad
        val toggleW = (innerWidth * 0.38f).coerceIn(160f, 230f)
        val configW = (innerWidth * 0.30f).coerceIn(130f, 190f)

        val toggleBtn = UiButton(
            id = MenuButtonId.MODS_DYNAMIC,
            label = if (mod.isEnabled) "Enabled: ON" else "Enabled: OFF",
            enabled = true,
            actionKey = "toggle:${mod.manifest.id}"
        ).apply {
            rect.set(innerRight - toggleW, actionTop, innerRight, actionTop + btnH)
        }
        interactive.add(toggleBtn)

        var configBtn: UiButton? = null
        if (mod.hasConfigJson) {
            val cfgRight = toggleBtn.rect.left - btnGap
            configBtn = UiButton(
                id = MenuButtonId.MODS_DYNAMIC,
                label = "Config",
                enabled = true,
                actionKey = "config:${mod.manifest.id}"
            ).apply {
                rect.set((cfgRight - configW).coerceAtLeast(innerLeft), actionTop, cfgRight, actionTop + btnH)
            }
            interactive.add(configBtn)
        }

        val isError = mod.status.isErrorStatus()
        val missingLines = mutableListOf<String>()
        if (isError) {
            if (mod.missingDependencies.isNotEmpty()) {
                missingLines.add("Missing dependencies:")
                val allMods = engine.modRegistry.mods.associateBy { it.manifest.id }
                for (depId in mod.missingDependencies) {
                    val depName = allMods[depId]?.manifest?.name
                    val label = if (depName != null && depName != depId) {
                        "- $depName ($depId) [Disabled]"
                    } else {
                        "- $depId [Missing]"
                    }
                    missingLines.add(label)
                }
            }
            mod.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                if (!missingLines.contains(err)) {
                    missingLines.add(err)
                }
            }
        }

        val fontRenderer = engine.uiRenderer.bitmapFontRenderer
        val rawDesc = mod.manifest.description.ifBlank { "No description provided." }
        val wrappedDesc = wrapText(rawDesc, innerWidth - 8f, fontScale, fontRenderer).take(5)

        // Clickable link buttons at the bottom of the right panel
        val linkButtons = mutableListOf<Pair<String, UiButton>>()
        val linkEntries = mod.manifest.links.entries.toList().take(3)
        if (linkEntries.isNotEmpty()) {
            val linkBtnH = 48f
            val linkGap = 8f
            val totalLinksH = linkEntries.size * linkBtnH + (linkEntries.size - 1) * linkGap
            val firstLinkTop = (panel.bottom - pad - totalLinksH).coerceAtLeast(panel.top + 160f)
            for ((idx, entry) in linkEntries.withIndex()) {
                val top = firstLinkTop + idx * (linkBtnH + linkGap)
                if (top + linkBtnH > panel.bottom - 6f) break
                val labelText = "${entry.key.replaceFirstChar { it.uppercase() }}: ${entry.value}"
                val truncated = truncateToWidth(labelText, innerWidth - 28f, fontScale, fontRenderer)
                val linkBtn = UiButton(
                    id = MenuButtonId.MODS_DYNAMIC,
                    label = truncated,
                    enabled = true,
                    actionKey = "link:${entry.value}"
                ).apply {
                    rect.set(innerLeft, top, innerRight, top + linkBtnH)
                }
                linkButtons.add(entry.value to linkBtn)
                interactive.add(linkBtn)
            }
        }

        val statusLabel = when (mod.status) {
            com.nitrous.tessellate.modding.ModStatus.LOADED -> if (mod.isEnabled) "Active" else "Pending Disable (Restart)"
            com.nitrous.tessellate.modding.ModStatus.DISABLED -> "Disabled"
            com.nitrous.tessellate.modding.ModStatus.ERROR_MISSING_DEPENDENCY -> "Missing Dependency"
            com.nitrous.tessellate.modding.ModStatus.ERROR_CYCLIC_DEPENDENCY -> "Cyclic Dependency"
            com.nitrous.tessellate.modding.ModStatus.ERROR_INVALID_MANIFEST -> "Invalid Manifest"
            com.nitrous.tessellate.modding.ModStatus.ERROR_DUPLICATE_ID -> "Duplicate ID"
            com.nitrous.tessellate.modding.ModStatus.ERROR_LOAD_FAILED -> "Load Failed"
        }

        return ModDetailsSnapshot(
            mod = mod,
            titleText = mod.manifest.name,
            subtitleText = "v${mod.manifest.version}  [${mod.format.name}]",
            authorText = "Author: ${mod.manifest.author}",
            statusText = "Status: $statusLabel",
            isError = isError,
            missingDependencyLines = missingLines,
            descriptionLines = wrappedDesc,
            toggleButton = toggleBtn,
            configButton = configBtn,
            linkButtons = linkButtons
        )
    }

    fun handleButtonClick(button: UiButton): Boolean {
        return when (button.id) {
            MenuButtonId.MODS_BACK,
            MenuButtonId.MODS_OPEN_FOLDER,
            MenuButtonId.MODS_SHARE_LOGS -> handleButtonClick(button.id)
            MenuButtonId.MODS_DYNAMIC -> {
                val key = button.actionKey ?: return false
                handleDynamicAction(key)
            }
            else -> false
        }
    }

    fun handleButtonClick(id: MenuButtonId): Boolean {
        return when (id) {
            MenuButtonId.MODS_BACK -> {
                val blockedByEngine = synchronized(layoutLock) {
                    val activeId = activeConsentModId
                    activeId != null && engine.modRegistry.getMod(activeId)?.pendingEngineConsent == true
                }
                if (blockedByEngine) return true
                synchronized(layoutLock) {
                    isSearchFocused = false
                    statusBannerText = null
                }
                engine.setAppState(AppState.MENU)
                true
            }
            MenuButtonId.MODS_OPEN_FOLDER -> {
                val res = engine.openModsFolder()
                synchronized(layoutLock) {
                    statusBannerText = res.message
                    rebuildLayoutLocked()
                }
                true
            }
            MenuButtonId.MODS_SHARE_LOGS -> {
                val res = engine.shareLogs()
                synchronized(layoutLock) {
                    statusBannerText = res.message
                    rebuildLayoutLocked()
                }
                true
            }
            else -> false
        }
    }

    private fun handleDynamicAction(key: String): Boolean {
        return when {
            key == "focus_search" -> {
                synchronized(layoutLock) {
                    isSearchFocused = true
                    rebuildLayoutLocked()
                }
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
            key.startsWith("consent_toggle_help:") -> {
                val cap = key.removePrefix("consent_toggle_help:")
                synchronized(layoutLock) {
                    if (!expandedConsentCapabilities.add(cap)) {
                        expandedConsentCapabilities.remove(cap)
                    }
                    rebuildLayoutLocked()
                }
                true
            }
            key.startsWith("consent_allow:") -> {
                val id = key.removePrefix("consent_allow:")
                engine.modRegistry.grantConsent(id)
                synchronized(layoutLock) {
                    activeConsentModId = null
                    expandedConsentCapabilities.clear()
                    statusBannerText = "Allowed permissions for $id"
                    rebuildLayoutLocked()
                }
                true
            }
            key.startsWith("consent_deny:") -> {
                val id = key.removePrefix("consent_deny:")
                engine.modRegistry.denyConsent(id)
                synchronized(layoutLock) {
                    activeConsentModId = null
                    expandedConsentCapabilities.clear()
                    statusBannerText = "Denied permissions for $id"
                    rebuildLayoutLocked()
                }
                true
            }
            key.startsWith("select:") -> {
                val id = key.removePrefix("select:")
                selectMod(id)
                val m = engine.modRegistry.getMod(id)
                if (m?.pendingConsent == true) {
                    synchronized(layoutLock) {
                        activeConsentModId = id
                        rebuildLayoutLocked()
                    }
                }
                true
            }
            key.startsWith("toggle:") -> {
                val id = key.removePrefix("toggle:")
                val current = engine.modRegistry.getMod(id) ?: return false
                val nextEnabled = !current.isEnabled
                if (nextEnabled &&
                    (current.manifest.permissions.capabilities.isNotEmpty() || current.manifest.permissions.targetedGrants.isNotEmpty()) &&
                    engine.modRegistry.consentStore.requiresConsent(
                        id,
                        current.manifest.permissions.capabilities,
                        current.manifest.permissions.targetedGrants
                    )
                ) {
                    synchronized(layoutLock) {
                        activeConsentModId = id
                        rebuildLayoutLocked()
                    }
                    return true
                }
                engine.toggleMod(id, nextEnabled)
                synchronized(layoutLock) {
                    statusBannerText = if (engine.modRegistry.restartRequired) {
                        ModRegistry.RESTART_REQUIRED_BANNER
                    } else {
                        "Updated ${current.manifest.name}"
                    }
                    rebuildLayoutLocked()
                }
                true
            }
            key.startsWith("config:") -> {
                val id = key.removePrefix("config:")
                val mod = engine.modRegistry.getMod(id) ?: return false
                if (!mod.hasConfigJson) return false
                engine.openModConfigScreen(mod)
                true
            }
            key.startsWith("link:") -> {
                val url = key.removePrefix("link:")
                val res = engine.openModExternalLink(url)
                synchronized(layoutLock) {
                    statusBannerText = res.message
                    rebuildLayoutLocked()
                }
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
        drawOutlineFn: (Float, Float, Float, Float, Float, Float, Float, Float, Float) -> Unit,
        drawInputBoxFn: (RectF, String, String, Boolean, Int) -> Unit,
        drawModIconFn: (String, ByteArray?, RectF, Boolean, Float) -> Unit
    ) {
        val snap = currentSnapshot
        val bScale = snap.buttonFontScale

        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = "MODS",
            centerX = snap.titleCenterX,
            centerY = snap.titleCenterY,
            scale = snap.titleScale,
            r = 0.96f, g = 0.98f, b = 0.96f, a = 1f,
            shadow = true
        )

        drawPanelFn(snap.leftPanelRect)
        drawPanelFn(snap.rightPanelRect)

        // Left Panel: Search Bar + Mod List
        drawInputBoxFn(
            snap.searchBarRect,
            snap.searchQuery,
            "Search mods...",
            snap.isSearchFocused,
            snap.searchCursorIndex
        )

        if (snap.rows.isEmpty()) {
            val emptyText = if (snap.searchQuery.isBlank()) "No mods found." else "No matching mods."
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = emptyText,
                centerX = snap.leftPanelRect.centerX(),
                centerY = (snap.searchBarRect.bottom + snap.leftPanelRect.bottom) * 0.5f,
                scale = bScale,
                r = 0.68f, g = 0.72f, b = 0.70f, a = 1f,
                shadow = true
            )
        } else {
            for (row in snap.rows) {
                val rect = row.rowButton.rect
                val alpha = row.alpha
                val bgR: Float
                val bgG: Float
                val bgB: Float
                val borderR: Float
                val borderG: Float
                val borderB: Float

                when {
                    row.isError -> {
                        bgR = 0.44f; bgG = 0.08f; bgB = 0.09f
                        borderR = 1.0f; borderG = 0.30f; borderB = 0.30f
                    }
                    row.isDisabled -> {
                        bgR = 0.14f; bgG = 0.15f; bgB = 0.17f
                        borderR = 0.38f; borderG = 0.40f; borderB = 0.42f
                    }
                    row.isSelected -> {
                        bgR = 0.14f; bgG = 0.28f; bgB = 0.19f
                        borderR = 0.52f; borderG = 0.94f; borderB = 0.60f
                    }
                    row.rowButton.isHovered -> {
                        bgR = 0.12f; bgG = 0.22f; bgB = 0.16f
                        borderR = 0.42f; borderG = 0.76f; borderB = 0.48f
                    }
                    else -> {
                        bgR = 0.09f; bgG = 0.13f; bgB = 0.14f
                        borderR = 0.24f; borderG = 0.36f; borderB = 0.30f
                    }
                }

                drawQuadFn(rect.left, rect.top, rect.width(), rect.height(), bgR, bgG, bgB, alpha * 0.92f)
                drawOutlineFn(
                    rect.left, rect.top, rect.width(), rect.height(),
                    if (row.isSelected) 3f else 2f,
                    borderR, borderG, borderB, alpha
                )

                // Mod Icon (desaturated & alpha 0.5 when disabled)
                drawModIconFn(
                    row.mod.manifest.id,
                    row.mod.iconBytes,
                    row.iconRect,
                    row.isIconDesaturated,
                    alpha
                )

                val textLeft = row.iconRect.right + 10f
                val badgeReserve = if (row.hasErrorBadge) 36f else 10f
                val maxTextW = (rect.right - textLeft - badgeReserve).coerceAtLeast(40f)
                val nameStr = truncateToWidth(row.mod.manifest.name, maxTextW, bScale, fontRenderer)
                val verStr = truncateToWidth("v${row.mod.manifest.version}", maxTextW, bScale, fontRenderer)

                val lineH = fontRenderer.measureHeight(bScale)
                val textColor = if (row.isDisabled) 0.72f else 1.0f
                fontRenderer.drawText(
                    shader = shader,
                    orthoMatrix = orthoMatrix,
                    quadVaoId = quadVaoId,
                    text = nameStr,
                    x = textLeft,
                    y = rect.top + 10f,
                    scale = bScale,
                    r = textColor, g = textColor, b = textColor, a = alpha,
                    shadow = true
                )
                fontRenderer.drawText(
                    shader = shader,
                    orthoMatrix = orthoMatrix,
                    quadVaoId = quadVaoId,
                    text = verStr,
                    x = textLeft,
                    y = rect.bottom - lineH - 10f,
                    scale = bScale,
                    r = 0.72f, g = 0.80f, b = 0.76f, a = alpha,
                    shadow = true
                )

                if (row.hasErrorBadge) {
                    val badgeSize = 26f
                    val badgeX = rect.right - badgeSize - 8f
                    val badgeY = rect.centerY() - badgeSize * 0.5f
                    drawQuadFn(badgeX, badgeY, badgeSize, badgeSize, 0.88f, 0.14f, 0.14f, 1f)
                    drawOutlineFn(badgeX, badgeY, badgeSize, badgeSize, 2f, 1f, 0.75f, 0.75f, 1f)
                    fontRenderer.drawTextCentered(
                        shader = shader,
                        orthoMatrix = orthoMatrix,
                        quadVaoId = quadVaoId,
                        text = "!",
                        centerX = badgeX + badgeSize * 0.5f,
                        centerY = badgeY + badgeSize * 0.5f,
                        scale = bScale,
                        r = 1f, g = 1f, b = 1f, a = 1f,
                        shadow = true
                    )
                }
            }
        }

        snap.scrollUpButton?.let { if (!it.rect.isEmpty) drawButtonFn(it, bScale) }
        snap.scrollDownButton?.let { if (!it.rect.isEmpty) drawButtonFn(it, bScale) }

        // Right Panel: Details
        val details = snap.details
        if (details == null) {
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = "Select a mod to view details",
                centerX = snap.rightPanelRect.centerX(),
                centerY = snap.rightPanelRect.centerY(),
                scale = bScale,
                r = 0.70f, g = 0.75f, b = 0.73f, a = 1f,
                shadow = true
            )
        } else {
            val rp = snap.rightPanelRect
            val pad = 18f
            val innerLeft = rp.left + pad
            val headerLimitW = ((details.configButton?.rect?.left ?: details.toggleButton.rect.left) - innerLeft - 12f)
                .coerceAtLeast(80f)

            drawButtonFn(details.toggleButton, bScale)
            details.configButton?.let { drawButtonFn(it, bScale) }

            var cursorY = rp.top + pad
            val lineH = fontRenderer.measureHeight(bScale)
            val titleText = truncateToWidth(details.titleText, headerLimitW, bScale, fontRenderer)
            fontRenderer.drawText(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = titleText,
                x = innerLeft,
                y = cursorY,
                scale = bScale,
                r = 1f, g = 1f, b = 1f, a = 1f,
                shadow = true
            )
            cursorY += lineH + 8f

            fontRenderer.drawText(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = truncateToWidth(details.subtitleText, headerLimitW, bScale, fontRenderer),
                x = innerLeft,
                y = cursorY,
                scale = bScale,
                r = 0.72f, g = 0.88f, b = 0.78f, a = 1f,
                shadow = true
            )
            cursorY += lineH + 10f

            val fullInnerW = (rp.right - pad - innerLeft).coerceAtLeast(100f)
            fontRenderer.drawText(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = truncateToWidth(details.authorText, fullInnerW, bScale, fontRenderer),
                x = innerLeft,
                y = cursorY,
                scale = bScale,
                r = 0.88f, g = 0.92f, b = 0.90f, a = 1f,
                shadow = true
            )
            cursorY += lineH + 8f

            fontRenderer.drawText(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = truncateToWidth(details.statusText, fullInnerW, bScale, fontRenderer),
                x = innerLeft,
                y = cursorY,
                scale = bScale,
                r = if (details.isError) 1.0f else 0.62f,
                g = if (details.isError) 0.42f else 0.92f,
                b = if (details.isError) 0.42f else 0.68f,
                a = 1f,
                shadow = true
            )
            cursorY += lineH + 12f

            val contentBottomLimit = details.linkButtons.firstOrNull()?.second?.rect?.top?.minus(10f)
                ?: (rp.bottom - pad)

            if (details.isError && details.missingDependencyLines.isNotEmpty()) {
                val boxTop = cursorY
                val errLineStep = lineH + 6f
                val boxH = (details.missingDependencyLines.size * errLineStep + 14f)
                    .coerceAtMost((contentBottomLimit - boxTop).coerceAtLeast(36f))
                drawQuadFn(innerLeft, boxTop, fullInnerW, boxH, 0.34f, 0.06f, 0.07f, 0.92f)
                drawOutlineFn(innerLeft, boxTop, fullInnerW, boxH, 2f, 1.0f, 0.30f, 0.30f, 0.95f)
                var errY = boxTop + 7f
                for (errLine in details.missingDependencyLines) {
                    if (errY + lineH > boxTop + boxH) break
                    fontRenderer.drawText(
                        shader = shader,
                        orthoMatrix = orthoMatrix,
                        quadVaoId = quadVaoId,
                        text = truncateToWidth(errLine, fullInnerW - 14f, bScale, fontRenderer),
                        x = innerLeft + 8f,
                        y = errY,
                        scale = bScale,
                        r = 1.0f, g = 0.78f, b = 0.78f, a = 1f,
                        shadow = true
                    )
                    errY += errLineStep
                }
                cursorY = boxTop + boxH + 10f
            }

            for (line in details.descriptionLines) {
                if (cursorY + lineH > contentBottomLimit) break
                fontRenderer.drawText(
                    shader = shader,
                    orthoMatrix = orthoMatrix,
                    quadVaoId = quadVaoId,
                    text = line,
                    x = innerLeft,
                    y = cursorY,
                    scale = bScale,
                    r = 0.88f, g = 0.90f, b = 0.89f, a = 1f,
                    shadow = true
                )
                cursorY += lineH + 6f
            }

            for ((_, linkBtn) in details.linkButtons) {
                drawButtonFn(linkBtn, bScale)
            }
        }

        // Restart Required or Status Banner above Bottom Bar
        val bannerText = when {
            snap.restartBannerText != null && snap.statusBannerText != null &&
                snap.statusBannerText != snap.restartBannerText -> "${snap.restartBannerText} | ${snap.statusBannerText}"
            snap.restartBannerText != null -> snap.restartBannerText
            else -> snap.statusBannerText
        }
        if (!bannerText.isNullOrBlank()) {
            val isRestart = snap.restartBannerText != null
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = truncateToWidth(bannerText, snap.leftPanelRect.width() + snap.rightPanelRect.width(), bScale, fontRenderer),
                centerX = snap.titleCenterX,
                centerY = snap.backButton.rect.top - 18f,
                scale = bScale,
                r = if (isRestart) 1.0f else 0.58f,
                g = if (isRestart) 0.84f else 0.94f,
                b = if (isRestart) 0.34f else 0.68f,
                a = 1f,
                shadow = true
            )
        }

        // Bottom Bar
        drawButtonFn(snap.backButton, bScale)
        drawButtonFn(snap.openModsFolderButton, bScale)
        drawButtonFn(snap.shareLogsButton, bScale)

        // Consent Modal overlay if active
        val modal = snap.consentModal
        if (modal != null) {
            // 1. Semi-transparent dark background dimming
            drawQuadFn(0f, 0f, surfaceWidth.toFloat(), surfaceHeight.toFloat(), 0f, 0f, 0f, 0.80f)

            // 2. Draw modal panel (prominent red frame when Ultra-tier permission is present)
            drawPanelFn(modal.modalRect)
            if (modal.hasUltraTier) {
                drawOutlineFn(modal.modalRect.left, modal.modalRect.top, modal.modalRect.width(), modal.modalRect.height(), 4f, 1.0f, 0.16f, 0.16f, 1f)
            } else {
                drawOutlineFn(modal.modalRect.left, modal.modalRect.top, modal.modalRect.width(), modal.modalRect.height(), 2f, 0.45f, 0.50f, 0.48f, 1f)
            }

            // 3. Header title with full mod identity (name + ID)
            val identityLabel = "${modal.modName} (${modal.modId})"
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = "PERMISSION CONSENT: ${truncateToWidth(identityLabel, modal.modalRect.width() - 48f, bScale, fontRenderer)}",
                centerX = modal.modalRect.centerX(),
                centerY = modal.modalRect.top + 26f,
                scale = bScale,
                r = if (modal.hasUltraTier) 1.0f else 0.98f,
                g = if (modal.hasUltraTier) 0.42f else 0.98f,
                b = if (modal.hasUltraTier) 0.42f else 0.98f,
                a = 1f,
                shadow = true
            )

            var itemY = modal.modalRect.top + 52f
            val contentLeft = modal.modalRect.left + 24f
            val contentMaxW = (modal.modalRect.width() - 48f).coerceAtLeast(160f)
            val contentBottomLimit = modal.allowButton.rect.top - 10f
            val idLineH = fontRenderer.measureHeight(1)

            // 3b. Prominent Red Demon King (Ultra) tier Warning Banner
            if (modal.hasUltraTier) {
                val ultraWarnText = "RED WARNING [DEMON KING / ULTRA TIER]: Protected mod-security files (Permissions.json, manifest.yml, granted.json, consent.json) become accessible!"
                val warnLines = wrapText(ultraWarnText, contentMaxW - 20f, 1, fontRenderer)
                val warnBoxH = (warnLines.size * (idLineH + 3f) + 12f).coerceAtLeast(30f)
                drawQuadFn(contentLeft, itemY, contentMaxW, warnBoxH, 0.52f, 0.05f, 0.06f, 0.96f)
                drawOutlineFn(contentLeft, itemY, contentMaxW, warnBoxH, 2f, 1.0f, 0.20f, 0.20f, 1f)
                var warnY = itemY + 6f
                for (wLine in warnLines) {
                    fontRenderer.drawText(
                        shader = shader,
                        orthoMatrix = orthoMatrix,
                        quadVaoId = quadVaoId,
                        text = wLine,
                        x = contentLeft + 10f,
                        y = warnY,
                        scale = 1,
                        r = 1.0f, g = 0.85f, b = 0.85f, a = 1f,
                        shadow = true
                    )
                    warnY += idLineH + 3f
                }
                itemY += warnBoxH + 10f
            }

            // 4. Capability rows (TDD-033.5 Part E3):
            // - Short readable name by default; "?" reveals full identifier + short description
            // - Lower vs Upper Humiliation distinct colors; Upper gets dark-red shimmer accent
            // - Engine permissions get yellow/black diagonal stripes (slanted left, moving right slowly)
            // - Genre and importance are NEVER shown in consent UI
            val animPhaseSec = (System.nanoTime() / 1_000_000_000.0)
            val upperShimmer = (0.5 + 0.5 * kotlin.math.sin(animPhaseSec * 3.8)).toFloat()
            val stripeOffset = ((animPhaseSec * 18.0) % 24.0).toFloat()

            for (item in modal.items) {
                if (itemY + 48f > contentBottomLimit) break
                val rowLeft = contentLeft
                val rowW = contentMaxW
                val headerH = 48f

                val (r, g, b) = when {
                    item.tier == ConsentTier.ULTRA -> Triple(1.0f, 0.16f, 0.16f)
                    item.isUpperHumiliation -> Triple(0.82f + 0.18f * upperShimmer, 0.10f + 0.12f * upperShimmer, 0.12f + 0.08f * upperShimmer)
                    item.isLowerHumiliation -> Triple(1.0f, 0.58f, 0.22f)
                    item.isEnginePermission -> Triple(1.0f, 0.88f, 0.18f)
                    item.tier == ConsentTier.WARNING -> Triple(1.0f, 0.88f, 0.25f)
                    else -> Triple(0.85f, 0.90f, 0.86f)
                }

                // Background accents per tier
                when {
                    item.isUpperHumiliation -> {
                        // Dark-red shimmering accent
                        drawQuadFn(rowLeft, itemY, rowW, headerH, 0.28f + 0.16f * upperShimmer, 0.03f, 0.04f, 0.92f)
                        drawOutlineFn(rowLeft, itemY, rowW, headerH, 2f, r, g, b, 1f)
                    }
                    item.isEnginePermission -> {
                        // Slow yellow/black diagonal stripes slanted left while moving right
                        drawQuadFn(rowLeft, itemY, rowW, headerH, 0.06f, 0.06f, 0.06f, 0.94f)
                        val stripePeriod = 24f
                        val bandW = 10f
                        var sx = rowLeft - stripePeriod + stripeOffset
                        while (sx < rowLeft + rowW) {
                            val clampedX = sx.coerceAtLeast(rowLeft)
                            val clampedRight = (sx + bandW).coerceAtMost(rowLeft + rowW)
                            if (clampedRight > clampedX) {
                                // Stepped left-slanted stripe bar (moving right with stripeOffset)
                                val topW = (clampedRight - clampedX)
                                drawQuadFn(clampedX, itemY, topW, headerH * 0.34f, 0.92f, 0.78f, 0.08f, 0.55f)
                                val midX = (clampedX + 4f).coerceAtMost(rowLeft + rowW)
                                val midW = (clampedRight + 4f).coerceAtMost(rowLeft + rowW) - midX
                                if (midW > 0f) drawQuadFn(midX, itemY + headerH * 0.33f, midW, headerH * 0.34f, 0.92f, 0.78f, 0.08f, 0.55f)
                                val botX = (clampedX + 8f).coerceAtMost(rowLeft + rowW)
                                val botW = (clampedRight + 8f).coerceAtMost(rowLeft + rowW) - botX
                                if (botW > 0f) drawQuadFn(botX, itemY + headerH * 0.66f, botW, headerH * 0.34f, 0.92f, 0.78f, 0.08f, 0.55f)
                            }
                            sx += stripePeriod
                        }
                        drawOutlineFn(rowLeft, itemY, rowW, headerH, 2f, 0.96f, 0.82f, 0.14f, 1f)
                    }
                    item.isLowerHumiliation -> {
                        drawQuadFn(rowLeft, itemY, rowW, headerH, 0.24f, 0.12f, 0.04f, 0.82f)
                        drawOutlineFn(rowLeft, itemY, rowW, headerH, 1f, 0.95f, 0.55f, 0.22f, 0.95f)
                    }
                }

                val tierPrefix = when {
                    item.tier == ConsentTier.ULTRA -> "[DEMON KING] "
                    item.isUpperHumiliation -> "[UPPER] "
                    item.isLowerHumiliation -> "[LOWER] "
                    item.isEnginePermission -> "[ENGINE] "
                    item.tier == ConsentTier.WARNING -> "[WARNING] "
                    else -> "[NORMAL] "
                }

                // Short readable name by default
                val headerText = "$tierPrefix${item.shortName}"
                fontRenderer.drawText(
                    shader = shader,
                    orthoMatrix = orthoMatrix,
                    quadVaoId = quadVaoId,
                    text = truncateToWidth(headerText, rowW - 60f, 1, fontRenderer),
                    x = rowLeft + 8f,
                    y = itemY + (headerH - idLineH) * 0.5f,
                    scale = 1,
                    r = r, g = g, b = b, a = 1f,
                    shadow = true
                )

                // "?" toggle button (48x48 minimum touch target)
                item.helpButton?.let { hBtn ->
                    hBtn.rect.set(rowLeft + rowW - 48f, itemY, rowLeft + rowW, itemY + 48f)
                    drawButtonFn(hBtn, 1)
                }
                itemY += headerH + 4f

                // Expanded details when "?" tapped (full identifier + short description)
                if (item.isExpanded) {
                    val idLines = wrapIdentifierOrText("ID: ${item.capability}", contentMaxW - 16f, 1, fontRenderer)
                    for (cLine in idLines) {
                        if (itemY + idLineH > contentBottomLimit) break
                        fontRenderer.drawText(
                            shader = shader,
                            orthoMatrix = orthoMatrix,
                            quadVaoId = quadVaoId,
                            text = cLine,
                            x = contentLeft + 10f,
                            y = itemY,
                            scale = 1,
                            r = r, g = g, b = b, a = 1f,
                            shadow = true
                        )
                        itemY += idLineH + 2f
                    }
                    for (dLine in wrapText(item.description, contentMaxW - 16f, 1, fontRenderer)) {
                        if (itemY + idLineH > contentBottomLimit) break
                        fontRenderer.drawText(
                            shader = shader,
                            orthoMatrix = orthoMatrix,
                            quadVaoId = quadVaoId,
                            text = dLine,
                            x = contentLeft + 10f,
                            y = itemY,
                            scale = 1,
                            r = 0.86f, g = 0.90f, b = 0.94f, a = 1f,
                            shadow = true
                        )
                        itemY += idLineH + 2f
                    }
                }

                // Exact warnings for Upper Humiliation / Ultra / Engine always remain visible
                if (!item.warningText.isNullOrBlank() &&
                    (item.isUpperHumiliation || item.tier == ConsentTier.ULTRA || item.tier == ConsentTier.ENGINE || item.isEnginePermission || item.isExpanded)
                ) {
                    for (wLine in wrapText(item.warningText, contentMaxW - 16f, 1, fontRenderer)) {
                        if (itemY + idLineH > contentBottomLimit) break
                        fontRenderer.drawText(
                            shader = shader,
                            orthoMatrix = orthoMatrix,
                            quadVaoId = quadVaoId,
                            text = wLine,
                            x = contentLeft + 10f,
                            y = itemY,
                            scale = 1,
                            r = r, g = (g * 0.95f).coerceAtLeast(0.45f), b = (b * 0.95f).coerceAtLeast(0.45f), a = 1f,
                            shadow = true
                        )
                        itemY += idLineH + 2f
                    }
                }

                // Mod-provided reason (optional, clearly marked untrusted)
                if (!item.modReason.isNullOrBlank()) {
                    val reasonLabel = "Mod reason (untrusted): ${item.modReason}"
                    for (rLine in wrapText(reasonLabel, contentMaxW - 16f, 1, fontRenderer)) {
                        if (itemY + idLineH > contentBottomLimit) break
                        fontRenderer.drawText(
                            shader = shader,
                            orthoMatrix = orthoMatrix,
                            quadVaoId = quadVaoId,
                            text = rLine,
                            x = contentLeft + 10f,
                            y = itemY,
                            scale = 1,
                            r = 0.72f, g = 0.86f, b = 0.96f, a = 1f,
                            shadow = true
                        )
                        itemY += idLineH + 2f
                    }
                }
                itemY += 6f
            }

            // 5. Draw Allow and Deny buttons
            drawButtonFn(modal.allowButton, bScale)
            drawButtonFn(modal.denyButton, bScale)
        }
    }

    private fun wrapIdentifierOrText(
        text: String,
        maxWidthPx: Float,
        scale: Int,
        fontRenderer: BitmapFontRenderer
    ): List<String> {
        val wordWrapped = wrapText(text, maxWidthPx, scale, fontRenderer)
        val out = mutableListOf<String>()
        for (line in wordWrapped) {
            if (fontRenderer.measureWidth(line, scale) <= maxWidthPx) {
                out.add(line)
            } else {
                val chunk = StringBuilder()
                for (ch in line) {
                    val next = chunk.toString() + ch
                    if (fontRenderer.measureWidth(next, scale) > maxWidthPx && chunk.isNotEmpty()) {
                        out.add(chunk.toString())
                        chunk.setLength(0)
                    }
                    chunk.append(ch)
                }
                if (chunk.isNotEmpty()) {
                    out.add(chunk.toString())
                }
            }
        }
        return out
    }

    private fun wrapText(
        text: String,
        maxWidthPx: Float,
        scale: Int,
        fontRenderer: BitmapFontRenderer
    ): List<String> {
        val out = mutableListOf<String>()
        for (paragraph in text.lines()) {
            val words = paragraph.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.isEmpty()) continue
            val current = StringBuilder()
            for (word in words) {
                val candidate = if (current.isEmpty()) word else "$current $word"
                if (fontRenderer.measureWidth(candidate, scale) <= maxWidthPx || current.isEmpty()) {
                    current.setLength(0)
                    current.append(candidate)
                } else {
                    out.add(current.toString())
                    current.setLength(0)
                    current.append(word)
                }
            }
            if (current.isNotEmpty()) {
                out.add(current.toString())
            }
        }
        return out
    }

    private fun truncateToWidth(
        text: String,
        maxWidthPx: Float,
        scale: Int,
        fontRenderer: BitmapFontRenderer
    ): String {
        if (fontRenderer.measureWidth(text, scale) <= maxWidthPx) return text
        val ellipsis = "..."
        val ellipsisW = fontRenderer.measureWidth(ellipsis, scale)
        var end = text.length
        while (end > 0 && fontRenderer.measureWidth(text.substring(0, end), scale) + ellipsisW > maxWidthPx) {
            end--
        }
        return if (end <= 0) ellipsis else text.substring(0, end) + ellipsis
    }
}
