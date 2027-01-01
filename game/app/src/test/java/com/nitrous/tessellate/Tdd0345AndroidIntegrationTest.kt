// Total tests in this file: 12
package com.nitrous.tessellate

import android.app.Application
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.Shader
import com.nitrous.tessellate.input.AndroidInputCapabilities
import com.nitrous.tessellate.math.Matrix4
import com.nitrous.tessellate.settings.ColorPickerConfig
import com.nitrous.tessellate.settings.ColorPickerSubtype
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.InputDeviceKind
import com.nitrous.tessellate.settings.ReferenceValueType
import com.nitrous.tessellate.settings.SettingCategory
import com.nitrous.tessellate.settings.SettingControlType
import com.nitrous.tessellate.settings.SettingDefinition
import com.nitrous.tessellate.settings.SelectorOption
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.settings.SettingsTabId
import com.nitrous.tessellate.settings.ui.SettingsToastCatalog
import com.nitrous.tessellate.ui.BitmapFontRenderer
import com.nitrous.tessellate.ui.SettingsInputRequest
import com.nitrous.tessellate.ui.SettingsThemeLoader
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0345AndroidIntegrationTest {

    private fun awaitJob(job: Job?, timeoutMs: Long = 5000L) {
        if (job == null) return
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        ShadowLooper.idleMainLooper()
    }

    private fun tap(engine: TessellateEngine, x: Float, y: Float, t0: Long = SystemClock.uptimeMillis()) {
        val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x, y, 0)
        assertTrue(engine.onTouchEvent(down))
        down.recycle()
        val up = MotionEvent.obtain(t0, t0 + 30, MotionEvent.ACTION_UP, x, y, 0)
        assertTrue(engine.onTouchEvent(up))
        up.recycle()
    }

    @Test
    fun charcoalThemeAssetLoadsCleanlyWithoutGreenTextures() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val theme = SettingsThemeLoader.load(ctx, bypassUserOverrides = true)
        assertEquals("charcoal", theme.name)
        assertTrue(theme.isCharcoalNeutral)
        assertFalse(theme.useGreenUiTextures)
    }

    @Test
    fun androidInputCapabilitiesReportsTouchPresentOnMobileAndReleasesCleanly() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val caps = AndroidInputCapabilities(ctx)
        try {
            val presence = caps.queryPresence()
            assertTrue(presence.touchPresent)
            assertTrue(caps.supportsEventRefresh)
            caps.setDeviceChangeListener { }
        } finally {
            caps.release()
        }
    }

    @Test
    fun settingsManagerPersistsDebugExperimentsForceFlagsAndRecoversInvalidKeybinds() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val mgr = SettingsManager(ctx)
        val saved = GameSettings(
            showDebugTab = true,
            enableExperiments = true,
            debugForceKeyboardSection = true,
            debugForceControllerSection = true,
            keybinds = mapOf(
                "jump" to "KEY_SPACE",
                "invalid_key" to "not valid!"
            )
        )
        assertTrue(mgr.repairAndSaveBlocking(saved))
        val loaded = mgr.loadSettingsBlocking()
        assertTrue(loaded.showDebugTab)
        assertTrue(loaded.enableExperiments)
        assertTrue(loaded.debugForceKeyboardSection)
        assertTrue(loaded.debugForceControllerSection)
        assertEquals("KEY_SPACE", loaded.keybinds["jump"])
        assertFalse(loaded.keybinds.containsKey("invalid_key"))
    }

    @Test
    fun miscellaneousTogglesEmitExactToastsAndGateDebugAndExperimentsTabs() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            engine.initializeStartup()
            awaitJob(engine.initialSettingsLoadJob)
            val ctrl = engine.uiRenderer.settingsScreen.settingsUiController

            assertTrue(engine.settingsRegistry.setValue("tessellate:misc_show_debug_tab", true).isValid)
            assertEquals(SettingsToastCatalog.DEBUG_ENABLED, ctrl.activeToast)
            assertTrue(ctrl.getVisibleTabs().any { it.tabId == SettingsTabId.DEBUG })

            assertTrue(engine.settingsRegistry.setValue("tessellate:misc_show_debug_tab", false).isValid)
            assertEquals(SettingsToastCatalog.DEBUG_DISABLED, ctrl.activeToast)
            assertFalse(ctrl.getVisibleTabs().any { it.tabId == SettingsTabId.DEBUG })

            assertTrue(engine.settingsRegistry.setValue("tessellate:misc_enable_experiments", true).isValid)
            assertEquals(SettingsToastCatalog.EXPERIMENTS_ENABLED, ctrl.activeToast)
            assertTrue(ctrl.selectTab(SettingsTabId.EXPERIMENTS))

            assertTrue(engine.settingsRegistry.setValue("tessellate:misc_enable_experiments", false).isValid)
            assertEquals(SettingsToastCatalog.EXPERIMENTS_DISABLED, ctrl.activeToast)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun engineApplySettingsSyncsPersistedTabGatingAndForceFlagsWithoutFiringToasts() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            val ctrl = engine.uiRenderer.settingsScreen.settingsUiController
            ctrl.clearToast()
            engine.applySettings(
                GameSettings(
                    showDebugTab = true,
                    enableExperiments = true,
                    debugForceMouseSection = true,
                    keybinds = mapOf("attack" to "MOUSE_LEFT")
                )
            )
            assertTrue(ctrl.showDebugTab)
            assertTrue(ctrl.enableExperiments)
            assertTrue(ctrl.debugForceMouseSection)
            assertEquals("MOUSE_LEFT", ctrl.getKeybindManager().getBinding("attack")?.identifier)
            assertNull(ctrl.activeToast)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun settingsScreenRendersPureCharcoalUiWithZeroGreenWidgetTextures() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            engine.initializeStartup()
            awaitJob(engine.initialSettingsLoadJob)
            engine.onSurfaceChanged(1920, 1080)
            engine.openSettingsFrom(AppState.MENU)

            val screen = engine.uiRenderer.settingsScreen
            val fontRenderer = BitmapFontRenderer(ctx)
            val dummyShader = Shader("", "", engine.backend)
            val ortho = Matrix4.create()
            Matrix4.ortho(ortho, 0f, 1920f, 1080f, 0f, -1f, 1f)

            var greenButtonDraws = 0
            var greenSliderDraws = 0
            var charcoalQuadDraws = 0
            var charcoalOutlineDraws = 0

            screen.render(
                shader = dummyShader,
                orthoMatrix = ortho,
                quadVaoId = 0,
                fontRenderer = fontRenderer,
                drawButtonFn = { _, _ -> greenButtonDraws++ },
                drawSliderTrackFn = { _, _ -> greenSliderDraws++ },
                drawSolidQuadFn = { _, _, _, _, _, _, _, _ -> charcoalQuadDraws++ },
                drawRectOutlineFn = { _, _, _, _, _, _, _, _, _ -> charcoalOutlineDraws++ }
            )

            assertEquals("Settings screen must NEVER draw green UI widget buttons", 0, greenButtonDraws)
            assertEquals("Settings screen must NEVER draw green slider tracks", 0, greenSliderDraws)
            assertTrue("Settings screen must draw pure Charcoal solid quads", charcoalQuadDraws > 0)
            assertTrue("Settings screen must draw pure Charcoal outlines", charcoalOutlineDraws > 0)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun tappingLockedExperimentsTabEmitsToastAndEnablingUnlocksLiveExperimentToggles() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            engine.initializeStartup()
            awaitJob(engine.initialSettingsLoadJob)
            engine.onSurfaceChanged(1920, 1080)
            engine.openSettingsFrom(AppState.MENU)

            val screen = engine.uiRenderer.settingsScreen
            val ctrl = screen.settingsUiController

            // Verify 9 visible tabs before Debug is toggled on (Quality + Audio in canonical order + full "Miscellaneous")
            val initialTabLabels = ctrl.getVisibleTabs().map { it.label }
            assertEquals(
                listOf("General", "Graphics", "Quality", "Accessibility", "Controls", "Culling", "Audio", "Miscellaneous", "Experiments"),
                initialTabLabels
            )
            val lockedExpBtn = screen.getInteractiveButtons().firstOrNull { it.actionKey == "tab:experiments" }
            assertNotNull("Experiments tab button must be visible on left rail", lockedExpBtn)

            // Tap locked Experiments tab via real MotionEvent
            tap(engine, lockedExpBtn!!.rect.centerX(), lockedExpBtn.rect.centerY())
            assertEquals(SettingsTabId.GENERAL, ctrl.activeTab)
            assertEquals(SettingsToastCatalog.EXPERIMENTS_LOCKED, ctrl.activeToast)

            // Enable Experiments -> unlocks Experiments tab -> navigate to Experiments -> toggle Parallel Chunk Meshing ON
            assertTrue(engine.settingsRegistry.setValue("tessellate:misc_enable_experiments", true).isValid)
            val unlockedExpBtn = screen.getInteractiveButtons().firstOrNull { it.actionKey == "tab:experiments" }
            assertNotNull(unlockedExpBtn)
            tap(engine, unlockedExpBtn!!.rect.centerX(), unlockedExpBtn.rect.centerY())
            assertEquals(SettingsTabId.EXPERIMENTS, ctrl.activeTab)

            val parallelRow = screen.getVisibleRows().firstOrNull { it.definition.id == "tessellate:exp_parallel_meshing" }
            assertNotNull("Experiments tab must display Parallel Chunk Meshing toggle", parallelRow)
            val toggleBtn = parallelRow!!.actionButton!!
            val before = engine.currentSettings.parallelChunkMeshing
            tap(engine, toggleBtn.rect.centerX(), toggleBtn.rect.centerY())
            assertEquals(!before, engine.currentSettings.parallelChunkMeshing)
            assertEquals(!before, engine.worldScene.worldRenderer.parallelMeshingEnabled)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun searchFiltersAcrossTabsAndBackOrEscapeClearsSearchBeforeLeavingSettings() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            engine.initializeStartup()
            awaitJob(engine.initialSettingsLoadJob)
            engine.onSurfaceChanged(1920, 1080)
            engine.openSettingsFrom(AppState.MENU)

            val screen = engine.uiRenderer.settingsScreen
            screen.setSearchQuery("occlusion")
            assertTrue(screen.settingsUiController.searchState.isActive)
            assertTrue(screen.getVisibleRows().any { it.definition.id == "tessellate:culling_occlusion" })

            // First Back/Escape clears search; second returns false so MainActivity exits Settings
            assertTrue(screen.handleBackOrEscape())
            assertFalse(screen.settingsUiController.searchState.isActive)
            assertFalse(screen.handleBackOrEscape())
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun dropdownOpensOutsideScrollAndCommitsSelectionViaTouch() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            engine.initializeStartup()
            awaitJob(engine.initialSettingsLoadJob)
            engine.onSurfaceChanged(1920, 1080)
            engine.openSettingsFrom(AppState.MENU)

            val screen = engine.uiRenderer.settingsScreen
            val accTabBtn = screen.getInteractiveButtons().first { it.actionKey == "tab:accessibility" }
            tap(engine, accTabBtn.rect.centerX(), accTabBtn.rect.centerY())

            val ddRow = screen.getVisibleRows().first { it.definition.id == "tessellate:acc_hud_frequency_hz" }
            tap(engine, ddRow.actionButton!!.rect.centerX(), ddRow.actionButton!!.rect.centerY())
            val ddState = screen.settingsUiController.dropdownState
            assertTrue("Dropdown popover must open", ddState.isOpen)

            val item60 = ddState.itemRects.first { it.first == "60" }.second
            tap(engine, item60.centerX.toFloat(), item60.centerY.toFloat())
            assertFalse("Dropdown popover must close after item selection", ddState.isOpen)
            assertEquals(60.0, (engine.settingsRegistry.getValue("tessellate:acc_hud_frequency_hz") as Number).toDouble(), 1e-4)
            assertEquals("60 Hz", engine.settingsRegistry.formatValueDisplay("tessellate:acc_hud_frequency_hz"))
            assertEquals(60, engine.uiFrequencyController.hudFrequencyHz)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun varianceColorPickerAndKeybindControlsEmitInputRequestsAndCommitCleanly() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            engine.initializeStartup()
            awaitJob(engine.initialSettingsLoadJob)
            engine.onSurfaceChanged(1920, 1080)
            engine.openSettingsFrom(AppState.MENU)

            val screen = engine.uiRenderer.settingsScreen
            val capturedRequests = mutableListOf<SettingsInputRequest>()
            screen.onInputRequest = { capturedRequests.add(it) }

            var varValue = "2.0..8.0"
            var colorValue = "#3B82F6"
            engine.settingsRegistry.references.registerProperty(
                id = "ref_var",
                valueType = ReferenceValueType.STRING,
                getter = { varValue },
                setter = { varValue = it?.toString().orEmpty() }
            )
            engine.settingsRegistry.references.registerProperty(
                id = "ref_col",
                valueType = ReferenceValueType.STRING,
                getter = { colorValue },
                setter = { colorValue = it?.toString().orEmpty() }
            )

            engine.settingsRegistry.registerCategory(
                SettingCategory(
                    id = "test:rso_controls",
                    label = "Custom Controls",
                    ownerModId = "testmod",
                    tabId = SettingsTabId.GENERAL,
                    order = 99
                )
            )
            assertTrue(
                engine.settingsRegistry.registerSetting(
                    SettingDefinition(
                        id = "test:variance_range",
                        label = "Particle Spread",
                        controlType = SettingControlType.VARIANCE,
                        referenceId = "ref_var",
                        defaultValue = "2.0..8.0",
                        categoryId = "test:rso_controls",
                        min = 0.0,
                        max = 20.0,
                        precision = 1,
                        ownerModId = "testmod"
                    )
                ).isValid
            )
            assertTrue(
                engine.settingsRegistry.registerSetting(
                    SettingDefinition(
                        id = "test:tint_color",
                        label = "Tint Color",
                        controlType = SettingControlType.COLOR_PICKER,
                        referenceId = "ref_col",
                        defaultValue = "#3B82F6",
                        categoryId = "test:rso_controls",
                        colorPickerConfig = ColorPickerConfig(subtype = ColorPickerSubtype.HSV_SQUARE),
                        ownerModId = "testmod"
                    )
                ).isValid
            )
            screen.refreshDynamicState()

            // Drag variance + test numeric text edit
            assertTrue(screen.handleDynamicActionKey("edit_var_min:test:variance_range"))
            val varReq = capturedRequests.last() as SettingsInputRequest.NumericValue
            assertTrue(screen.applyNumericTextCommit(varReq, "5.5"))
            assertEquals("5.5..8.0", engine.settingsRegistry.getValue("test:variance_range"))

            // Color picker request
            assertTrue(screen.handleDynamicActionKey("colorpicker:test:tint_color"))
            assertTrue(capturedRequests.last() is SettingsInputRequest.ColorPicker)

            // Keybind text commit with Android keycode "59" -> KEY_LEFT_SHIFT
            assertTrue(screen.applyKeybindTextCommit("tessellate:keybind_forward", "59", InputDeviceKind.KEYBOARD))
            assertEquals("KEY_LEFT_SHIFT", engine.settingsRegistry.getValue("tessellate:keybind_forward"))
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun controlsTabShowsHardwarePresentAndDebugForcedSectionsTruthfully() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            engine.initializeStartup()
            awaitJob(engine.initialSettingsLoadJob)
            engine.onSurfaceChanged(1920, 1080)
            engine.openSettingsFrom(AppState.MENU)

            val screen = engine.uiRenderer.settingsScreen
            val controlsTab = screen.getInteractiveButtons().first { it.actionKey == "tab:controls" }
            tap(engine, controlsTab.rect.centerX(), controlsTab.rect.centerY())
            assertEquals(SettingsTabId.CONTROLS, screen.settingsUiController.activeTab)

            // Force Keyboard section on cleanly even if Robolectric has no physical keyboard
            assertTrue(engine.settingsRegistry.setValue("tessellate:debug_force_keyboard_section", true).isValid)
            val snap = screen.settingsUiController.computeSnapshot(com.nitrous.tessellate.settings.ui.Dim2i(0, 0, 1200, 800))
            assertTrue(snap.groupHeaders.any { it.group.deviceKind == InputDeviceKind.TOUCH })
            val kbHeader = snap.groupHeaders.firstOrNull { it.group.deviceKind == InputDeviceKind.KEYBOARD }
            assertNotNull("Forced keyboard section header must appear when debug_force_keyboard_section is ON", kbHeader)
            if (!screen.settingsUiController.hardwarePresence.keyboardPresent) {
                assertEquals("no keyboard detected", kbHeader!!.group.hardwareNote)
            }
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun debugTabHasNoDuplicateSettingsFromExperimentsCullingOrAccessibility() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            engine.initializeStartup()
            awaitJob(engine.initialSettingsLoadJob)
            engine.onSurfaceChanged(1920, 1080)
            assertTrue(engine.settingsRegistry.setValue("tessellate:misc_show_debug_tab", true).isValid)
            assertTrue(engine.settingsRegistry.setValue("tessellate:misc_enable_experiments", true).isValid)
            engine.openSettingsFrom(AppState.MENU)

            val screen = engine.uiRenderer.settingsScreen
            val ctrl = screen.settingsUiController

            // Collect all registered vanilla setting definitions across all tabs + registry
            val allOptions = engine.settingsRegistry.getAllSettings()
            val referenceCounts = allOptions.groupingBy { it.referenceId }.eachCount()
            val duplicates = referenceCounts.filterValues { it > 1 }
            assertTrue("No setting referenceId should be duplicated in registry: $duplicates", duplicates.isEmpty())

            // Verify Debug tab contains only genuine Debug settings and zero Experiments/Culling/Accessibility duplicates
            val debugOptionIds = ctrl.resolveGroupsForTab(SettingsTabId.DEBUG).flatMap { it.options }.map { it.id }.toSet()
            val forbiddenInDebug = setOf(
                "tessellate:debug_native_memory_pooling",
                "tessellate:debug_parallel_meshing",
                "tessellate:debug_async_mesh_prebuild",
                "tessellate:debug_occlusion_depth_pre_pass",
                "tessellate:hud_frequency_hz",
                "tessellate:debug_occlusion_culling",
                "tessellate:debug_chunk_subdata_upload",
                "tessellate:debug_ui_frequency_decoupling",
                "tessellate:debug_text_layout_cache",
                "tessellate:debug_fastboot_prefetch"
            )
            assertTrue("Removed duplicates must not be in Debug: ${debugOptionIds.intersect(forbiddenInDebug)}", debugOptionIds.intersect(forbiddenInDebug).isEmpty())
            assertTrue(debugOptionIds.contains("tessellate:debug_hud"))
            assertTrue(debugOptionIds.contains("tessellate:debug_hitboxes"))
            assertTrue(debugOptionIds.contains("tessellate:debug_ram_usage"))
            assertTrue(debugOptionIds.contains("tessellate:debug_nanotime"))
        } finally {
            engine.onDestroy()
        }
    }
}
