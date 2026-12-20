// Total tests in this file: 7
package com.nitrous.tessellate

import android.app.Application
import android.graphics.Typeface
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.telemetry.AndroidMemorySampler
import com.nitrous.tessellate.telemetry.MemoryTelemetrySnapshot
import com.nitrous.tessellate.telemetry.RefreshChronos
import com.nitrous.tessellate.telemetry.RenderLoopState
import com.nitrous.tessellate.telemetry.StageStatus
import com.nitrous.tessellate.telemetry.StartupLifecycleStage
import com.nitrous.tessellate.telemetry.StartupProgressDisplay
import com.nitrous.tessellate.telemetry.UiPresentationSnapshot
import com.nitrous.tessellate.ui.LoadingModEntry
import com.nitrous.tessellate.ui.LoadingScreenSnapshot
import com.nitrous.tessellate.ui.StartupLoadingOverlayController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd034aLoadingAndIntegrationTest {

    private fun baseMemorySnapshot(): MemoryTelemetrySnapshot = MemoryTelemetrySnapshot(
        onHeapBytes = 12L * 1024 * 1024,
        offHeapBytes = 4L * 1024 * 1024,
        appRamPssBytes = 28L * 1024 * 1024,
        appRamRssBytes = 42L * 1024 * 1024,
        deltaOnHeapBytes = 0L,
        deltaOffHeapBytes = 0L,
        deltaAppRamPssBytes = 0L,
        deltaAppRamRssBytes = 0L,
        sampleTimestampMs = 1000L,
        sampleCount = 1L,
        isAndroidPlatform = true
    )

    private fun baseUiSnapshot(): UiPresentationSnapshot = UiPresentationSnapshot(
        p50FrameTimeMs = 16.6,
        p95FrameTimeMs = 18.2,
        refreshRateHz = 60.0f,
        lastPresentedMsAgo = 16L,
        presentationConfirmed = false,
        statusLabel = UiPresentationSnapshot.STATUS_INFERRED,
        renderLoopState = RenderLoopState.ACTIVE,
        sampleCount = 12
    )

    @Test
    fun loadingScreenRendersExactTitleSubtitleAndSurvivesRendererFailure() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val root = FrameLayout(ctx)
        val snap = LoadingScreenSnapshot(
            activeStageName = "renderer init",
            stageProgress = StartupProgressDisplay.fromCounts(0, 0),
            overallProgress = StartupProgressDisplay.fromCounts(7, 14),
            luaKtStatus = "Loaded",
            audioFrameworkStatus = "Loaded",
            mods = listOf(LoadingModEntry("demo", "Demo Mod", "Loaded")),
            blockRegistryStatus = "Loaded",
            itemRegistryStatus = "Loaded",
            entitySystemStatus = "Loaded",
            worldGeneratorStatus = "Loaded",
            textureAtlasStatus = "Pending",
            rendererStatus = "Failed",
            memory = baseMemorySnapshot(),
            uiPresentation = baseUiSnapshot(),
            gameFps = null,
            failureMessage = "EGL init failed"
        )

        val controller = StartupLoadingOverlayController(
            context = ctx,
            rootContainer = root,
            pixelTypeface = Typeface.MONOSPACE,
            pixelBoldTypeface = Typeface.MONOSPACE,
            snapshotProvider = { snap }
        )
        controller.show()

        assertEquals("TESSELLATE", controller.titleText.text.toString())
        assertEquals("INITIALIZING", controller.subtitleText.text.toString())
        assertTrue(controller.isVisible)
        assertTrue(controller.failureBannerText.text.toString().contains("EGL init failed"))
        assertTrue(controller.vanillaSystemsText.text.toString().contains("Renderer: Failed"))
        assertTrue(controller.modsText.text.toString().contains("LuaKT: Loaded"))
        assertTrue(controller.modsText.text.toString().contains("Audio framework: Loaded"))
        assertTrue(controller.memoryText.text.toString().contains("PSS 28.0 MB"))
        assertTrue(controller.memoryText.text.toString().contains("RSS 42.0 MB"))
        assertTrue(controller.refreshChronosText.text.toString().contains("presentation inferred"))
        assertEquals("Game FPS: N/A", controller.gameFpsText.text.toString())
        assertEquals("working\u2026", controller.progressText.text.toString())
        controller.dispose()
    }

    @Test
    fun loadingScreenShowsRatioProgressWhenCountable() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val root = FrameLayout(ctx)
        val snap = LoadingScreenSnapshot(
            activeStageName = "texture atlas build",
            stageProgress = StartupProgressDisplay.fromCounts(25, 50),
            overallProgress = StartupProgressDisplay.fromCounts(7, 14),
            luaKtStatus = "Loaded",
            audioFrameworkStatus = "Loaded",
            mods = emptyList(),
            blockRegistryStatus = "Loaded",
            itemRegistryStatus = "Loaded",
            entitySystemStatus = "Loaded",
            worldGeneratorStatus = "Loaded",
            textureAtlasStatus = "Loading",
            rendererStatus = "Loading",
            memory = baseMemorySnapshot(),
            uiPresentation = baseUiSnapshot(),
            gameFps = null
        )

        val controller = StartupLoadingOverlayController(
            context = ctx,
            rootContainer = root,
            pixelTypeface = Typeface.MONOSPACE,
            pixelBoldTypeface = Typeface.MONOSPACE,
            snapshotProvider = { snap }
        )
        controller.refreshNow()

        assertEquals("25/50 (50%)", controller.progressText.text.toString())
        assertFalse(controller.progressBar.isIndeterminate)
        assertEquals(25, controller.progressBar.progress)
        assertEquals(50, controller.progressBar.max)
        controller.dispose()
    }

    @Test
    fun androidMemorySamplerReadsPssRssAndOffHeapSeparately() {
        var nowMs = 2000L
        val sampler = AndroidMemorySampler(
            trackedDirectBytesProvider = { 512_000L },
            clockMs = { nowMs },
            pssReaderOverride = { 10L * 1024 * 1024 },
            rssReaderOverride = { 20L * 1024 * 1024 },
            nativeHeapReaderOverride = { 256_000L }
        )

        sampler.sampleNow()
        val snap = sampler.snapshot()
        assertTrue(snap.isAndroidPlatform)
        assertEquals(768_000L, snap.offHeapBytes)
        assertEquals(10L * 1024 * 1024, snap.appRamPssBytes)
        assertEquals(20L * 1024 * 1024, snap.appRamRssBytes)
        assertTrue(snap.onHeapBytes >= 0L)
    }

    @Test
    fun refreshChronosReportsInferredAndSeparatesGameFps() {
        var nowNanos = 1_000_000_000L
        var nowMs = 1000L
        val chronos = RefreshChronos(
            stallThresholdMs = 500L,
            clockNanos = { nowNanos },
            clockMs = { nowMs }
        )

        val initial = chronos.snapshot()
        assertEquals(RenderLoopState.NOT_STARTED, initial.renderLoopState)
        assertEquals(UiPresentationSnapshot.STATUS_INFERRED, initial.statusLabel)
        assertNull(chronos.gameFps)

        chronos.recordFrameTimestamp(nowNanos, confirmedByPlatform = false)
        repeat(10) {
            nowNanos += 16_666_667L
            nowMs += 17L
            chronos.recordFrameTimestamp(nowNanos, confirmedByPlatform = false)
        }
        chronos.gameFps = 30

        val active = chronos.snapshot()
        assertEquals(RenderLoopState.ACTIVE, active.renderLoopState)
        assertFalse(active.presentationConfirmed)
        assertEquals(UiPresentationSnapshot.STATUS_INFERRED, active.statusLabel)
        assertTrue(active.p50FrameTimeMs in 15.0..18.0)
        assertEquals(30, chronos.gameFps)

        nowMs += 1000L
        assertEquals(RenderLoopState.STALLED, chronos.renderLoopState(nowMs))
    }

    @Test
    fun engineRecordsSettingsDebugBeforeNormalAndExposesBenchmarkSnapshot() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            val result = engine.initializeStartup()
            assertTrue("Startup failed: ${result.exceptionOrNull()}", result.isSuccess)

            val records = engine.startupLifecycleTracker.snapshotRecords()
            val debugRec = records.first { it.stage == StartupLifecycleStage.SETTINGS_DEBUG_LOAD }
            val normalRec = records.first { it.stage == StartupLifecycleStage.SETTINGS_NORMAL_LOAD }
            assertEquals(StageStatus.OK, debugRec.status)
            assertEquals(StageStatus.OK, normalRec.status)
            assertTrue(debugRec.endNanos <= normalRec.startNanos)

            val snap = engine.captureBenchmarkSnapshot()
            assertEquals(14, snap.startupStages.size)
            assertNotNull(snap.memory)
            assertNotNull(snap.uiPresentation)
            assertNull(snap.gameFps)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun luaGetStartupTimingsRequiresStartupReadPermission() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            engine.initializeStartup()
            val rt = engine.luaModRuntime

            val denied = rt.loadMod(
                modId = "unauth_startup_mod",
                luaSource = """
                    local ok, err = pcall(function() return tessellate.getStartupTimings() end)
                    if not ok then
                        error("DENIED:" .. tostring(err))
                    end
                """.trimIndent(),
                autoApproveDeclared = false,
                manifestPermissions = ModManifestPermissions(
                    capabilities = emptySet(),
                    grantedScopes = emptySet()
                )
            )
            assertTrue(denied.errors.any { it.contains("tessellate.startup.read") || it.contains("DENIED") })

            val granted = rt.loadMod(
                modId = "auth_startup_mod",
                luaSource = """
                    local t = tessellate.getStartupTimings()
                    assert(type(t) == "table", "expected table")
                    assert(type(t.stages) == "table", "expected stages array")
                    assert(#t.stages == 14, "expected 14 stages")
                """.trimIndent(),
                autoApproveDeclared = true,
                manifestPermissions = ModManifestPermissions(
                    capabilities = setOf(ModCapabilities.TESS_STARTUP_READ),
                    grantedScopes = setOf(ModCapabilities.TESS_STARTUP_READ)
                )
            )
            assertTrue("Expected zero Lua errors, got: ${granted.errors}", granted.errors.isEmpty())
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun shareLogsIncludesStartupTimingsMemoryAndRefreshChronos() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            engine.initializeStartup()
            engine.shareLogsIntentLauncher = { true }
            val result = engine.shareLogs()
            assertTrue("Share Logs failed: ${result.message}", result.success)

            val logFile = File(ctx.filesDir, "logs/tessellate_logs.txt")
            val altLogFile = com.nitrous.tessellate.logging.TessellateLogcatReader.resolveExportLogFile(ctx)
            val target = if (altLogFile.exists()) altLogFile else logFile
            assertTrue("Expected exported log file at ${target.absolutePath}", target.exists())
            val content = target.readText()
            assertTrue(content.contains("Startup Lifecycle Timings (TDD-034a)"))
            assertTrue(content.contains("settings-debug load: OK"))
            assertTrue(content.contains("settings-normal load: OK"))
            assertTrue(content.contains("Memory Telemetry (TDD-034a)"))
            assertTrue(content.contains("PSS"))
            assertTrue(content.contains("RSS"))
            assertTrue(content.contains("Refresh Chronos (TDD-034a)"))
            assertTrue(content.contains("presentation inferred"))
        } finally {
            engine.onDestroy()
        }
    }
}
