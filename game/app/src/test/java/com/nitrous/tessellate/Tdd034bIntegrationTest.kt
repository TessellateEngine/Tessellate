// Total tests in this file: 4
package com.nitrous.tessellate

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.optimization.OcclusionMode
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd034bIntegrationTest {

    @Test
    fun allTdd034bOptimizationFlagsDefaultOffUntilBenchmarked() {
        val defaults = GameSettings()
        assertFalse(defaults.enableOcclusionCulling)
        assertFalse(defaults.occlusionDepthPrePass)
        assertFalse(defaults.enableUiFrequencyDecoupling)
        assertFalse(defaults.enableFastBootPrefetch)
        assertFalse(defaults.enableTextLayoutCache)
        assertFalse(defaults.enableChunkSubDataUpload)
        assertEquals(20, defaults.hudFrequencyHz)

        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            assertFalse(engine.occlusionCuller.enabled)
            assertEquals(OcclusionMode.HIERARCHY_FROM_EXISTING_DEPTH, engine.occlusionCuller.mode)
            assertFalse(engine.uiFrequencyController.enabled)
            assertFalse(engine.fastBootPrefetcher.enabled)
            assertFalse(engine.textLayoutCache.enabled)
            assertFalse(engine.worldScene.worldRenderer.subDataUploadEnabled)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun settingsManagerPersistsAndSanitizesHudFrequencyAndOcclusionMode() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val mgr = SettingsManager(ctx)
        val saved = GameSettings(
            occlusionDepthPrePass = true,
            hudFrequencyHz = 30
        )
        assertTrue(mgr.repairAndSaveBlocking(saved))
        val loaded = mgr.loadSettingsBlocking()
        assertTrue(loaded.occlusionDepthPrePass)
        assertEquals(30, loaded.hudFrequencyHz)

        val invalidSanitized = mgr.sanitize(GameSettings(hudFrequencyHz = 999))
        assertEquals(20, invalidSanitized.hudFrequencyHz)
    }

    @Test
    fun debugResetFastBootCatalogClearsPersistedFileAndMarksRebenchmark() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            engine.initializeStartup()
            assertTrue(engine.fastBootPrefetcher.catalogStore.saveCatalog(listOf("java.lang.String")))
            assertTrue(engine.fastBootPrefetcher.catalogStore.catalogFile!!.exists())

            val result = engine.settingsRegistry.invokeAction("tessellate:debug_reset_fastboot_catalog")
            assertTrue(result.success)
            assertFalse(engine.fastBootPrefetcher.catalogStore.catalogFile!!.exists())
            assertTrue(engine.fastBootPrefetcher.catalogStore.needsRebenchmarkNextLaunch)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun engineAppliesAndPropagatesSubDataAndModeTogglesCleanly() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            engine.applySettings(
                GameSettings(
                    occlusionDepthPrePass = true,
                    hudFrequencyHz = 15,
                    enableChunkSubDataUpload = true
                )
            )
            assertEquals(OcclusionMode.DEPTH_PRE_PASS, engine.occlusionCuller.mode)
            assertEquals(15, engine.uiFrequencyController.hudFrequencyHz)
            assertTrue(engine.worldScene.worldRenderer.subDataUploadEnabled)
        } finally {
            engine.onDestroy()
        }
    }
}
