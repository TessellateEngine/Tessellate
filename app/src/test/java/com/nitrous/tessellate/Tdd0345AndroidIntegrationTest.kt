// Total tests in this file: 5
package com.nitrous.tessellate

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.input.AndroidInputCapabilities
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.settings.SettingsTabId
import com.nitrous.tessellate.settings.ui.SettingsToastCatalog
import com.nitrous.tessellate.ui.SettingsThemeLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0345AndroidIntegrationTest {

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
            assertEquals(null, ctrl.activeToast)
        } finally {
            engine.onDestroy()
        }
    }
}
