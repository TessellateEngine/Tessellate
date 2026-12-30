// Total tests in this file: 16
package com.nitrous.tessellate.settings

import com.nitrous.tessellate.input.ControllerBinding
import com.nitrous.tessellate.input.InputBindingParser
import com.nitrous.tessellate.input.InputDevicePresence
import com.nitrous.tessellate.input.KeyboardBinding
import com.nitrous.tessellate.input.KeybindManager
import com.nitrous.tessellate.input.MouseBinding
import com.nitrous.tessellate.input.ServerInputCapabilities
import com.nitrous.tessellate.input.StubInputCapabilities
import com.nitrous.tessellate.input.TouchBinding
import com.nitrous.tessellate.settings.ui.ColorPickerMath
import com.nitrous.tessellate.settings.ui.Dim2i
import com.nitrous.tessellate.settings.ui.DropdownPopoverState
import com.nitrous.tessellate.settings.ui.GradientStop
import com.nitrous.tessellate.settings.ui.GradientVarianceState
import com.nitrous.tessellate.settings.ui.HsvColor
import com.nitrous.tessellate.settings.ui.RgbaColor
import com.nitrous.tessellate.settings.ui.SectionScrollState
import com.nitrous.tessellate.settings.ui.SettingRecoveryEntry
import com.nitrous.tessellate.settings.ui.SettingsFocusScope
import com.nitrous.tessellate.settings.ui.SettingsLayoutCalculator
import com.nitrous.tessellate.settings.ui.SettingsLayoutMetrics
import com.nitrous.tessellate.settings.ui.SettingsOptionGroup
import com.nitrous.tessellate.settings.ui.SettingsTheme
import com.nitrous.tessellate.settings.ui.SettingsThemeParser
import com.nitrous.tessellate.settings.ui.SettingsToastCatalog
import com.nitrous.tessellate.settings.ui.SettingsUiController
import com.nitrous.tessellate.settings.ui.SliderControlState
import com.nitrous.tessellate.settings.ui.VarianceControlState
import com.nitrous.tessellate.settings.ui.recoverNumericSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Tdd0345CoreSettingsUiTest {

    private fun makeDef(
        id: String,
        label: String = id,
        type: SettingControlType = SettingControlType.TOGGLE,
        ownerModId: String? = null,
        policy: DuplicateBindingPolicy = DuplicateBindingPolicy.ALLOW_WITH_WARNING
    ) = SettingDefinition(
        id = id,
        label = label,
        controlType = type,
        referenceId = "ref:$id",
        categoryId = "cat",
        ownerModId = ownerModId,
        duplicateBindingPolicy = policy
    )

    @Test
    fun `layout partition uses 35 percent rail and collapses below responsive floor`() {
        val metrics = SettingsLayoutMetrics(tabRailPercent = 35, tabRailMinWidth = 160, pageFrameMinWidth = 280, frameMinHeight = 320)
        val wide = SettingsLayoutCalculator.computePartition(Dim2i(0, 0, 1000, 600), metrics)
        assertFalse(wide.isRailCollapsed)
        assertEquals(350, wide.railRect.width)
        assertFalse(wide.isBelowFrameMinHeight)

        // Landscape narrow phone: below 160 + 280 = 440 -> collapse rail to selector
        val narrow = SettingsLayoutCalculator.computePartition(Dim2i(0, 0, 400, 300), metrics)
        assertTrue(narrow.isRailCollapsed)
        assertEquals(0, narrow.railRect.width)
        assertTrue(narrow.collapsedRailSelectorRect.height >= metrics.enforcedMinTouchTarget)
        assertTrue(narrow.isBelowFrameMinHeight)
    }

    @Test
    fun `touch targets separate visual height from 48dp minimum without neighbor overlap`() {
        val metrics = SettingsLayoutMetrics(
            optionRowHeight = 30,
            controlInteractionBounds = 48,
            optionRowSpacing = 8,
            isMobileTouch = true
        )
        val (v1, t1) = SettingsLayoutCalculator.computeRowBounds(10, 0, 300, metrics)
        val (_, t2) = SettingsLayoutCalculator.computeRowBounds(10, metrics.effectiveRowStride, 300, metrics)
        assertEquals(30, v1.height)
        assertEquals(48, t1.height)
        assertTrue("Adjacent touch targets must never overlap", t1.bottom <= t2.y)
        assertTrue(metrics.enforcedOverlayTouchTarget >= 48)

        val desktopMetrics = metrics.copy(controlInteractionBounds = 40, isMobileTouch = false)
        assertEquals(44, desktopMetrics.enforcedMinTouchTarget)
    }

    @Test
    fun `scroll state clamps offsets, hides scrollbar when fitting, sizes thumb, and focus-scrolls`() {
        val scroll = SectionScrollState()
        scroll.updateBounds(contentHeight = 200, viewportHeight = 400)
        assertFalse(scroll.isScrollbarVisible)
        assertEquals(0, scroll.setOffset(99))
        assertEquals(0, scroll.thumbHeight(16))

        scroll.updateBounds(contentHeight = 1000, viewportHeight = 200)
        assertTrue(scroll.isScrollbarVisible)
        assertEquals(800, scroll.maxOffset)
        assertEquals(800, scroll.setOffset(5000))
        assertEquals(0, scroll.setOffset(-50))
        assertEquals(40, scroll.thumbHeight(16))

        scroll.ensureVisible(itemTop = 500, itemBottom = 560)
        assertEquals(360, scroll.offset)
        scroll.ensureVisible(itemTop = 100, itemBottom = 150)
        assertEquals(100, scroll.offset)
    }

    @Test
    fun `tab order matches locked 10 tabs including Quality with Audio and full Miscellaneous label and gating`() {
        val ctrl = SettingsUiController(ServerInputCapabilities)
        assertTrue("Expected >= 10 tabs including Quality and Debug", SettingsTabId.entries.size >= 10)
        val initial = ctrl.getVisibleTabs()
        assertEquals(
            listOf("General", "Graphics", "Quality", "Accessibility", "Controls", "Culling", "Audio", "Miscellaneous", "Experiments"),
            initial.map { it.label }
        )
        val expLocked = initial.first { it.tabId == SettingsTabId.EXPERIMENTS }
        assertTrue(expLocked.isLocked)
        assertTrue(expLocked.isStrikethrough)
        assertTrue(expLocked.isFocusable)

        // Hidden Debug tab cannot be selected
        assertFalse(ctrl.selectTab(SettingsTabId.DEBUG))

        // Locked Experiments tab shows exact toast
        assertFalse(ctrl.selectTab(SettingsTabId.EXPERIMENTS))
        assertEquals("Enable Experiments", ctrl.activeToast?.title)
        assertEquals("In Miscellaneous, be warned features in there may be unstable", ctrl.activeToast?.body)

        // Toggle Debug tab on/off with exact toasts
        ctrl.setShowDebugTab(true)
        assertEquals(SettingsToastCatalog.DEBUG_ENABLED, ctrl.activeToast)
        assertEquals(SettingsTabId.DEBUG, ctrl.getVisibleTabs().last().tabId)
        assertTrue(ctrl.selectTab(SettingsTabId.DEBUG))

        ctrl.setShowDebugTab(false)
        assertEquals(SettingsToastCatalog.DEBUG_DISABLED, ctrl.activeToast)
        assertEquals(SettingsTabId.GENERAL, ctrl.activeTab)

        // Toggle Experiments on/off with exact toasts
        ctrl.setEnableExperiments(true)
        assertEquals(SettingsToastCatalog.EXPERIMENTS_ENABLED, ctrl.activeToast)
        assertTrue(ctrl.selectTab(SettingsTabId.EXPERIMENTS))

        ctrl.setEnableExperiments(false)
        assertEquals(SettingsToastCatalog.EXPERIMENTS_DISABLED, ctrl.activeToast)
    }

    @Test
    fun `controls tab refreshes hardware on open, keeps disconnected section with truthful note, and supports debug force-enable`() {
        val stub = StubInputCapabilities(InputDevicePresence(touchPresent = true, keyboardPresent = true))
        val ctrl = SettingsUiController(stub)
        ctrl.registerGroup(SettingsOptionGroup("touch_grp", SettingsTabId.CONTROLS, "Touch", listOf(makeDef("t1")), deviceKind = InputDeviceKind.TOUCH))
        ctrl.registerGroup(SettingsOptionGroup("kb_grp", SettingsTabId.CONTROLS, "Keyboard", listOf(makeDef("k1")), deviceKind = InputDeviceKind.KEYBOARD))
        ctrl.registerGroup(SettingsOptionGroup("pad_grp", SettingsTabId.CONTROLS, "Controller", listOf(makeDef("p1")), deviceKind = InputDeviceKind.CONTROLLER))

        val beforeCount = stub.queryCount
        assertTrue(ctrl.selectTab(SettingsTabId.CONTROLS))
        assertTrue(stub.queryCount > beforeCount)
        assertEquals(listOf("touch_grp", "kb_grp"), ctrl.resolveGroupsForTab(SettingsTabId.CONTROLS).map { it.id })

        // Disconnect keyboard while Controls tab is open -> remains visible with truthful note
        stub.updatePresence(InputDevicePresence(touchPresent = true, keyboardPresent = false))
        val afterDisconnect = ctrl.resolveGroupsForTab(SettingsTabId.CONTROLS)
        val kbGroup = afterDisconnect.first { it.id == "kb_grp" }
        assertEquals("no keyboard detected", kbGroup.hardwareNote)

        // Debug force-enable shows controller section with truthful note without faking hardware state
        ctrl.setDebugForceSections(controller = true)
        val forced = ctrl.resolveGroupsForTab(SettingsTabId.CONTROLS).first { it.id == "pad_grp" }
        assertEquals("no controller detected", forced.hardwareNote)
        assertFalse(ctrl.hardwarePresence.controllerPresent)
    }

    @Test
    fun `server input capabilities report all false`() {
        val p = ServerInputCapabilities.queryPresence()
        assertFalse(p.touchPresent)
        assertFalse(p.keyboardPresent)
        assertFalse(p.mousePresent)
        assertFalse(p.controllerPresent)
    }

    @Test
    fun `search filters across tabs flatly, shows no results row, and clears cleanly`() {
        val ctrl = SettingsUiController(ServerInputCapabilities)
        ctrl.registerGroup(SettingsOptionGroup("g1", SettingsTabId.GENERAL, "Display", listOf(makeDef("fov", "Field of View"))))
        ctrl.registerGroup(SettingsOptionGroup("g2", SettingsTabId.GRAPHICS, "Quality", listOf(makeDef("shadow_fov", "Shadow Range"))))

        ctrl.searchState.setQuery("FOV")
        val found = ctrl.computeSnapshot(Dim2i(0, 0, 1000, 600))
        assertTrue(found.isSearchMode)
        assertFalse(found.showNoResultsRow)
        assertEquals(2, found.rows.size)
        assertEquals("General / Display", found.rows[0].groupLabel)

        ctrl.searchState.setQuery("zzzz_no_match")
        val empty = ctrl.computeSnapshot(Dim2i(0, 0, 1000, 600))
        assertTrue(empty.showNoResultsRow)
        assertTrue(empty.rows.isEmpty())

        assertTrue(ctrl.handleEscape())
        assertFalse(ctrl.searchState.isActive)
    }

    @Test
    fun `collapsible group skips rows and advances offsetY correctly`() {
        val ctrl = SettingsUiController(ServerInputCapabilities)
        ctrl.registerGroup(SettingsOptionGroup("g1", SettingsTabId.GENERAL, "Grp1", listOf(makeDef("a"), makeDef("b"))))
        ctrl.registerGroup(SettingsOptionGroup("g2", SettingsTabId.GENERAL, "Grp2", listOf(makeDef("c"))))

        val expanded = ctrl.computeSnapshot(Dim2i(0, 0, 1000, 600))
        assertEquals(3, expanded.rows.size)

        ctrl.toggleGroupCollapsed("g1")
        val collapsed = ctrl.computeSnapshot(Dim2i(0, 0, 1000, 600))
        assertEquals(listOf("c"), collapsed.rows.map { it.definition.id })
        assertTrue(collapsed.rows[0].touchBounds.y < expanded.rows[2].touchBounds.y)
    }

    @Test
    fun `dropdown popover dismisses on outside click and escape and commits on item tap`() {
        val dropdown = DropdownPopoverState()
        val frame = Dim2i(0, 0, 800, 600)
        dropdown.open("mode", Dim2i(100, 100, 200, 48), listOf("low", "high"), 48, frame)
        assertTrue(dropdown.isOpen)

        // Outside click dismisses without selection
        val (handledOutside, selectedOutside) = dropdown.handlePointerDown(5, 5)
        assertTrue(handledOutside)
        assertNull(selectedOutside)
        assertFalse(dropdown.isOpen)

        // Escape dismisses
        dropdown.open("mode", Dim2i(100, 100, 200, 48), listOf("low", "high"), 48, frame)
        assertTrue(dropdown.handleEscape())
        assertFalse(dropdown.isOpen)

        // Item tap commits and dismisses
        dropdown.open("mode", Dim2i(100, 100, 200, 48), listOf("low", "high"), 48, frame)
        val target = dropdown.itemRects[1].second
        val (handledTap, selectedTap) = dropdown.handlePointerDown(target.centerX, target.centerY)
        assertTrue(handledTap)
        assertEquals("high", selectedTap)
        assertFalse(dropdown.isOpen)
    }

    @Test
    fun `slider snaps, clamps, rejects invalid text, formats precision, and commits on end`() {
        val commits = mutableListOf<Double>()
        val slider = SliderControlState(min = 0.0, max = 10.0, step = 0.5, precision = 1, initialValue = 2.0) {
            commits.add(it)
        }
        slider.beginDrag(0.32f) // raw 3.2 -> snapped 3.0
        assertEquals(3.0, slider.previewValue, 1e-6)
        assertTrue(commits.isEmpty()) // commit-on-end by default
        assertEquals(3.0, slider.endDrag(), 1e-6)
        assertEquals(listOf(3.0), commits)

        assertFalse(slider.commitTextInput("not_a_number"))
        assertEquals(3.0, slider.value, 1e-6)
        assertTrue(slider.commitTextInput("99.0"))
        assertEquals(10.0, slider.value, 1e-6)
        assertEquals("10.0", slider.formatValue())
    }

    @Test
    fun `variance handles stop at opposite handle and clamp text entry`() {
        val variance = VarianceControlState(min = 0.0, max = 100.0, step = 5.0, initialMin = 20.0, initialMax = 60.0)
        variance.dragMinToFraction(0.9f) // stops at max handle (60.0)
        assertEquals(60.0, variance.previewMin, 1e-6)
        variance.commitDrag()
        assertEquals(60.0, variance.minValue, 1e-6)

        assertTrue(variance.commitMaxText("10")) // clamps to minValue (60.0)
        assertEquals(60.0, variance.maxValue, 1e-6)
        assertTrue(variance.commitMinText("-50"))
        assertEquals(0.0, variance.minValue, 1e-6)
    }

    @Test
    fun `input binding parser normalizes text entries and keybind manager enforces duplicate policy`() {
        assertEquals(KeyboardBinding("KEY_A"), InputBindingParser.parseTextEntry("a"))
        assertEquals(KeyboardBinding("KEY_LEFT_SHIFT"), InputBindingParser.parseTextEntry("59"))
        assertEquals(ControllerBinding("PAD_L2"), InputBindingParser.parseTextEntry("L2", InputDeviceKind.CONTROLLER))
        assertEquals(ControllerBinding("PAD_DPAD_UP"), InputBindingParser.parseTextEntry("↑", InputDeviceKind.CONTROLLER))
        assertEquals(MouseBinding("MOUSE_LEFT"), InputBindingParser.parseTextEntry("left", InputDeviceKind.MOUSE))
        assertEquals(TouchBinding("TOUCH_JUMP"), InputBindingParser.parseTextEntry("jump", InputDeviceKind.TOUCH))

        val km = KeybindManager()
        assertTrue(km.setBinding("move_fwd", KeyboardBinding("KEY_W")).accepted)
        val dup = km.setBinding("sprint_fwd", KeyboardBinding("KEY_W"))
        assertTrue(dup.accepted)
        assertNotNull(dup.warning)
        assertTrue(km.getDuplicateWarnings().containsKey("move_fwd"))

        // Unique opt-in rejects conflict without silently unbinding existing setting
        km.registerPolicy("unique_action", DuplicateBindingPolicy.UNIQUE)
        val rejected = km.setBinding("unique_action", KeyboardBinding("KEY_W"))
        assertFalse(rejected.accepted)
        assertEquals(KeyboardBinding("KEY_W"), km.getBinding("move_fwd"))

        // Invalid persisted identifier recovers to null with warning
        val warnings = km.loadPersisted(mapOf("bad_bind" to "not valid!"))
        assertEquals(1, warnings.size)
        assertNull(km.getBinding("bad_bind"))
    }

    @Test
    fun `color picker math maps triangle, square, circle, gradient stops, alpha, and hex accurately`() {
        // Triangle vertices map to Red (0°), Green (120°), Blue (240°)
        val (rVert, gVert, bVert) = ColorPickerMath.triangleVerticesNormalized()
        assertEquals(0f, ColorPickerMath.triangleCoordToHsv(rVert.first, rVert.second).h, 0.5f)
        assertEquals(120f, ColorPickerMath.triangleCoordToHsv(gVert.first, gVert.second).h, 0.5f)
        assertEquals(240f, ColorPickerMath.triangleCoordToHsv(bVert.first, bVert.second).h, 0.5f)

        // Square coordinate round-trip
        val sqHsv = HsvColor(210f, 0.6f, 0.8f, 0.5f)
        val (sx, sy) = ColorPickerMath.hsvToSquareCoord(sqHsv)
        val sqBack = ColorPickerMath.squareCoordToHsv(sx, sy, 210f, 0.5f)
        assertEquals(sqHsv.s, sqBack.s, 1e-4f)
        assertEquals(sqHsv.v, sqBack.v, 1e-4f)
        assertEquals(0.5f, sqBack.a, 1e-4f)

        // Circle coordinate round-trip
        val (cx, cy) = ColorPickerMath.hsvToCircleCoord(HsvColor(90f, 0.7f, 1f))
        val cBack = ColorPickerMath.circleCoordToHsv(cx, cy, valueSlider = 0.9f, alpha = 0.4f)
        assertEquals(90f, cBack.h, 0.5f)
        assertEquals(0.7f, cBack.s, 1e-3f)
        assertEquals(0.9f, cBack.v, 1e-3f)
        assertEquals(0.4f, cBack.a, 1e-3f)

        // Hex + alpha round-to-nearest conversion
        val parsed = RgbaColor.fromHex("#80FF8000", hasAlpha = true)!!
        assertEquals("#80FF8000", parsed.toHexString(includeAlpha = true))
        val backRgb = ColorPickerMath.hsvToRgb(ColorPickerMath.rgbToHsv(parsed))
        assertEquals(parsed.r8(), backRgb.r8())
        assertEquals(parsed.g8(), backRgb.g8())
        assertEquals(parsed.b8(), backRgb.b8())
        assertEquals(parsed.a8(), backRgb.a8())

        // Gradient variance constraints + sRGB midpoint
        val g = GradientVarianceState(
            minStop = GradientStop(RgbaColor(0f, 0f, 0f), 0.2f),
            maxStop = GradientStop(RgbaColor(1f, 1f, 1f), 0.8f)
        )
        assertEquals(0.8f, g.withMinPosition(0.95f).minStop.position, 1e-5f)
        assertEquals(0.5f, g.sampleSrgb(0.5f).r, 1e-4f)
    }

    @Test
    fun `mod-only text field gate and invalid recovery rules behave per spec`() {
        assertFalse(makeDef("builtin_txt", type = SettingControlType.TEXT_FIELD, ownerModId = null).isTextFieldAllowed)
        assertTrue(makeDef("mod_txt", type = SettingControlType.TEXT_FIELD, ownerModId = "cool_mod").isTextFieldAllowed)

        val (fallbackSubtype, didFallback) = ColorPickerSubtype.fromWireNameOrFallback("nonexistent_shape")
        assertEquals(ColorPickerSubtype.HEX, fallbackSubtype)
        assertTrue(didFallback)

        val log = mutableListOf<SettingRecoveryEntry>()
        val recovered = recoverNumericSetting("fov", "broken", 30.0, 110.0, 60.0, log)
        assertEquals(60.0, recovered, 1e-6)
        assertEquals(1, log.size)
    }

    @Test
    fun `keyboard focus scopes keep rail and page separate and expose accessibility semantics`() {
        val ctrl = SettingsUiController(ServerInputCapabilities)
        ctrl.registerGroup(SettingsOptionGroup("g1", SettingsTabId.GENERAL, "Main", listOf(makeDef("opt1", "Option One"))))
        val frame = Dim2i(0, 0, 1000, 600)
        val snap = ctrl.computeSnapshot(frame)

        // Hidden Debug tab is not in accessibility focusables; locked Experiments tab IS focusable
        assertFalse(snap.accessibilityNodes.any { it.id == "tab:debug" })
        assertTrue(snap.accessibilityNodes.any { it.id == "tab:experiments" })

        assertEquals(SettingsFocusScope.TAB_RAIL, ctrl.focusController.activeScope)
        ctrl.focusController.switchScope(
            SettingsFocusScope.PAGE_FRAME,
            snap.tabs.map { "tab:${it.tabId.wireId}" },
            snap.rows.map { it.definition.id }
        )
        assertEquals("opt1", ctrl.focusController.activeFocusedId)
        assertEquals("Option One", snap.accessibilityNodes.first { it.id == "opt1" }.label)
    }

    @Test
    fun `charcoal theme is neutral, excludes green textures, and parses independently of layout`() {
        val defaultTheme = SettingsTheme.CHARCOAL_DEFAULT
        assertTrue(defaultTheme.isCharcoalNeutral)
        assertFalse(defaultTheme.useGreenUiTextures)

        val custom = SettingsThemeParser.parseJson("""{"name":"slate","colors":{"accent":"#FFAA5533"}}""")!!
        assertEquals("slate", custom.name)
        assertEquals("#AA5533", custom.accent.toHex(includeAlpha = false))
        assertFalse(custom.useGreenUiTextures)
    }
}
