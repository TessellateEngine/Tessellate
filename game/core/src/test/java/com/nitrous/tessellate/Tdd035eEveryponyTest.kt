// Total tests in this file: 11
package com.nitrous.tessellate

import com.nitrous.tessellate.api.ApiCodeCatalog
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.BenchmarkCode
import com.nitrous.tessellate.api.HotPathResultHolder
import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.audio.AudioBenchmarkController
import com.nitrous.tessellate.audio.AudioManager
import com.nitrous.tessellate.audio.BenchmarkEligibility
import com.nitrous.tessellate.audio.BenchmarkMeasurementContext
import com.nitrous.tessellate.audio.BenchmarkPathCatalog
import com.nitrous.tessellate.audio.BenchmarkScope
import com.nitrous.tessellate.audio.BenchmarkWorkload
import com.nitrous.tessellate.audio.NullAudioFramework
import com.nitrous.tessellate.input.ServerInputCapabilities
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.optimization.OptimizationBenchmarkEvaluator
import com.nitrous.tessellate.settings.ModSettingsIdNormalizer
import com.nitrous.tessellate.settings.SettingControlType
import com.nitrous.tessellate.settings.SettingDefinition
import com.nitrous.tessellate.settings.SettingsTabId
import com.nitrous.tessellate.settings.ui.Dim2i
import com.nitrous.tessellate.settings.ui.SettingsLayoutCalculator
import com.nitrous.tessellate.settings.ui.SettingsLayoutMetrics
import com.nitrous.tessellate.settings.ui.SettingsOptionGroup
import com.nitrous.tessellate.settings.ui.SettingsStrikeThroughManager
import com.nitrous.tessellate.settings.ui.SettingsUiController
import com.nitrous.tessellate.settings.ui.StrikeTargetScope
import com.nitrous.tessellate.settings.ui.StrikeTargetType
import com.nitrous.tessellate.ui.SlidingToastManager
import com.nitrous.tessellate.ui.ToastKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class Tdd035eEveryponyTest {

    @Test
    fun `everything benchmark catalog covers eligible perf paths and marks non-eligible settings explicitly`() {
        val eligibleIds = BenchmarkPathCatalog.ELIGIBLE_PATHS.map { it.id }.toSet()
        assertTrue(eligibleIds.any { it.startsWith("audio.") })
        assertTrue(eligibleIds.any { it.startsWith("simd.") })
        assertTrue("lighting.mode_threshold" in eligibleIds)
        assertTrue("tick.rate_throttling" in eligibleIds)
        assertTrue("renderer.render_distance" in eligibleIds)
        assertTrue("renderer.occlusion_culling" in eligibleIds)

        // Keybinds, color pickers, accessibility toggles, and zero-cost preferences are NOT benchmarkable
        val nonBench = BenchmarkPathCatalog.NON_BENCHMARKABLE_PATHS.associateBy { it.id }
        assertEquals(BenchmarkEligibility.NOT_BENCHMARKABLE, nonBench["settings.keybinds"]?.eligibility)
        assertEquals(BenchmarkEligibility.NOT_BENCHMARKABLE, nonBench["settings.color_pickers"]?.eligibility)
        assertEquals(BenchmarkEligibility.NOT_BENCHMARKABLE, nonBench["settings.accessibility_toggles"]?.eligibility)
        assertEquals(BenchmarkEligibility.NOT_BENCHMARKABLE, nonBench["settings.preference_toggles"]?.eligibility)

        // OptimizationBenchmarkEvaluator delegates cleanly to the unified catalog
        assertEquals(eligibleIds.toList(), OptimizationBenchmarkEvaluator.listEverythingBenchmarkPaths())
    }

    @Test
    fun `measurement context marks missing fields unavailable, detects staleness, and formats export block`() {
        val empty = BenchmarkMeasurementContext()
        val exportMissing = empty.toExportBlock(isStale = false)
        assertTrue(exportMissing.contains("deviceModel: unavailable"))
        assertTrue(exportMissing.contains("cpuFeatures: unavailable"))
        assertTrue(exportMissing.contains("thermalState: unavailable"))
        assertTrue(exportMissing.contains("compiledIn: unavailable"))
        assertFalse(empty.isStaleComparedTo(BenchmarkMeasurementContext()))

        val baseline = BenchmarkMeasurementContext(
            deviceModel = "Pixel 9",
            cpuFeatures = "arm64-v8a",
            compiledInFlags = mapOf("native_simd" to true),
            appVersion = "1.0.0",
            engineVersion = "tessellate-035e",
            tickRateHz = 20,
            thermalState = "NONE"
        )
        assertFalse(baseline.isStaleComparedTo(baseline.copy()))
        assertTrue(baseline.isStaleComparedTo(baseline.copy(thermalState = "SEVERE")))
        assertTrue(baseline.isStaleComparedTo(baseline.copy(appVersion = "1.0.1")))
        assertTrue(baseline.toExportBlock(isStale = true).contains("status: STALE"))
    }

    @Test
    fun `benchmark controller handles start validation, failure, cancellation, finally cleanup, and retry cleanly`() {
        val am = AudioManager(NullAudioFramework()).also { it.start() }
        val pauseEvents = mutableListOf<Boolean>()
        try {
            val failingController = AudioBenchmarkController(
                audioManager = am,
                workloadRunner = { throw IllegalStateException("Synthetic calibration failure") },
                onPauseGameplayChanged = { pauseEvents.add(it) }
            )

            // Calling proceed without consent returns CONSENT_REQUIRED operation result
            val noConsent = failingController.proceedWithConsent(runOnBackgroundThread = false)
            assertEquals(BenchmarkCode.CONSENT_REQUIRED.code, noConsent.code)

            // Empty stages returns NO_PATHS
            failingController.requestRecalibration(inWorld = false, scope = BenchmarkScope.EVERYTHING)
            val noPaths = failingController.proceedWithConsent(
                workload = BenchmarkWorkload(voiceStages = emptyList()),
                runOnBackgroundThread = false
            )
            assertEquals(BenchmarkCode.NO_PATHS.code, noPaths.code)

            // Failure transitions cleanly to UiState.Failed(FAILED) and unpauses in finally
            val started = failingController.proceedWithConsent(runOnBackgroundThread = false)
            assertTrue(started.isOk)
            val failedState = failingController.uiState as? AudioBenchmarkController.UiState.Failed
            assertNotNull(failedState)
            assertEquals(BenchmarkCode.FAILED, failedState!!.code)
            assertEquals(listOf(true, false), pauseEvents)

            // Retry returns cleanly to AwaitingConsent with the same scope
            failingController.retryAfterFailure()
            assertTrue(failingController.uiState is AudioBenchmarkController.UiState.AwaitingConsent)

            // Cancellation from background run produces BenchmarkCode.CANCELLED and never applies incomplete proposals
            val enteredRunner = CountDownLatch(1)
            val allowContinue = CountDownLatch(1)
            val cancelController = AudioBenchmarkController(
                audioManager = am,
                workloadRunner = {
                    enteredRunner.countDown()
                    allowContinue.await(2, TimeUnit.SECONDS)
                    throw AssertionError("unreachable")
                }
            )
            cancelController.requestRecalibration(inWorld = false, scope = BenchmarkScope.AUDIO_ONLY)
            assertTrue(cancelController.proceedWithConsent(runOnBackgroundThread = true).isOk)
            assertTrue(enteredRunner.await(2, TimeUnit.SECONDS))

            // Second concurrent start returns ALREADY_RUNNING
            val secondStart = cancelController.proceedWithConsent(runOnBackgroundThread = true)
            assertEquals(BenchmarkCode.ALREADY_RUNNING.code, secondStart.code)

            cancelController.cancelRunning()
            allowContinue.countDown()
            val deadline = System.currentTimeMillis() + 3000L
            while (cancelController.uiState !is AudioBenchmarkController.UiState.Failed &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(10)
            }
            val cancelledState = cancelController.uiState as? AudioBenchmarkController.UiState.Failed
            assertNotNull(cancelledState)
            assertEquals(BenchmarkCode.CANCELLED, cancelledState!!.code)
        } finally {
            am.release()
        }
    }

    @Test
    fun `canonical SettingsTabId puts Quality between Graphics and Accessibility and Audio between Culling and Miscellaneous`() {
        assertEquals(
            listOf("General", "Graphics", "Quality", "Accessibility", "Controls", "Culling", "Audio", "Miscellaneous", "Experiments", "Debug"),
            SettingsTabId.entries.sortedBy { it.order }.map { it.displayName }
        )
    }

    @Test
    fun `strike through enforces disjoint scopes, parent inheritance, orphan rules, and a11y text`() {
        val mgr = SettingsStrikeThroughManager()

        // Disjoint capability check: OTHER_MOD / VANILLA capability NEVER grants OWN_ISLAND strike
        val denyOwn = mgr.applyStrike(
            actorModId = "alpha_mod",
            stableIdentity = "alpha_mod:1",
            targetType = StrikeTargetType.SETTING,
            targetId = "alpha_mod:speed",
            targetOwnerModId = "alpha_mod",
            reason = "broken",
            hasCapability = { it == ModCapabilities.SETTINGS_STRIKE_THROUGH_VANILLA || it == ModCapabilities.SETTINGS_STRIKE_THROUGH_OTHER_MODS }
        )
        assertEquals(ApiResultCode.NO_PERMISSION.code, denyOwn.code)

        // Exact OWN_ISLAND capability succeeds
        val okOwn = mgr.applyStrike(
            actorModId = "alpha_mod",
            stableIdentity = "alpha_mod:1",
            targetType = StrikeTargetType.SETTING,
            targetId = "alpha_mod:speed",
            targetOwnerModId = "alpha_mod",
            reason = "broken",
            hasCapability = { it == ModCapabilities.SETTINGS_STRIKE_THROUGH }
        )
        assertTrue(okOwn.isOk)

        // OTHER_MOD requires strictly settings.strikeThroughOtherMods
        assertEquals(StrikeTargetScope.OTHER_MOD, mgr.resolveScope("alpha_mod", "beta_mod"))
        assertEquals(
            ApiResultCode.NO_PERMISSION.code,
            mgr.applyStrike("alpha_mod", "alpha_mod:1", StrikeTargetType.SECTION, "beta_mod:sec", "beta_mod", hasCapability = {
                it == ModCapabilities.SETTINGS_STRIKE_THROUGH_VANILLA
            }).code
        )
        assertTrue(
            mgr.applyStrike("alpha_mod", "alpha_mod:1", StrikeTargetType.SECTION, "beta_mod:sec", "beta_mod", reason = "conflict", hasCapability = {
                it == ModCapabilities.SETTINGS_STRIKE_THROUGH_OTHER_MODS
            }).isOk
        )

        // VANILLA requires strictly settings.strikeThroughVanilla
        assertTrue(
            mgr.applyStrike("alpha_mod", "alpha_mod:1", StrikeTargetType.TAB, SettingsTabId.AUDIO.wireId, null, reason = "overridden by mod", hasCapability = {
                it == ModCapabilities.SETTINGS_STRIKE_THROUGH_VANILLA
            }).isOk
        )

        // Parent -> child inheritance from TAB to SECTION and SETTING
        val inheritedRow = mgr.getEffectiveStrike(
            tabId = SettingsTabId.AUDIO.wireId,
            sectionId = "audio",
            settingId = "tessellate:sound_volume"
        )
        assertTrue(inheritedRow.isStruck)
        assertEquals(StrikeTargetType.TAB, inheritedRow.inheritedFrom)
        assertEquals("alpha_mod", inheritedRow.struckByModId)
        assertEquals("unavailable, struck through by alpha_mod (overridden by mod)", inheritedRow.toAccessibilityAnnouncement())

        // Orphan rule: mod unload deactivates strikes without deleting; reload reactivates only with held capability
        mgr.deactivateForIdentity("alpha_mod:1")
        assertFalse(mgr.getEffectiveStrike(tabId = SettingsTabId.AUDIO.wireId, settingId = "tessellate:sound_volume").isStruck)

        // Reload holding only OWN_ISLAND capability reactivates alpha_mod:speed, keeps VANILLA/OTHER_MOD inactive
        mgr.reactivateForIdentity("alpha_mod:1") { it == ModCapabilities.SETTINGS_STRIKE_THROUGH }
        assertTrue(mgr.getDirectStrike(StrikeTargetType.SETTING, "alpha_mod:speed").isStruck)
        assertFalse(mgr.getDirectStrike(StrikeTargetType.TAB, SettingsTabId.AUDIO.wireId).isStruck)

        // Owner mismatch blocks unstrike by another mod
        assertFalse(mgr.removeStrike("other_mod:9", StrikeTargetType.SETTING, "alpha_mod:speed").isOk)
        assertTrue(mgr.removeStrike("alpha_mod:1", StrikeTargetType.SETTING, "alpha_mod:speed").isOk)
    }

    @Test
    fun `settings controller propagates strike state and blocks struck tab selection with toast`() {
        val ctrl = SettingsUiController(ServerInputCapabilities)
        val def = SettingDefinition(
            id = "tessellate:sound_volume",
            label = "Master Volume",
            controlType = SettingControlType.SLIDER,
            referenceId = "Audio.masterVolume",
            categoryId = "audio"
        )
        ctrl.registerGroup(SettingsOptionGroup("audio", SettingsTabId.AUDIO, "Audio", listOf(def)))
        ctrl.strikeThroughManager.applyStrike(
            actorModId = "sound_mod",
            stableIdentity = "sound_mod:1",
            targetType = StrikeTargetType.TAB,
            targetId = SettingsTabId.AUDIO.wireId,
            targetOwnerModId = null,
            reason = "replaced by sound_mod mixer",
            hasCapability = { true }
        )

        // Blocked tab emits explanatory toast instead of opening
        assertFalse(ctrl.selectTab(SettingsTabId.AUDIO))
        assertEquals("Unavailable", ctrl.activeToast?.title)
        assertTrue(ctrl.activeToast?.body?.contains("sound_mod") == true)

        // Accessibility node still includes struck tab and announces why unavailable
        val snap = ctrl.computeSnapshot(Dim2i(0, 0, 1000, 600))
        val audioTab = snap.tabs.first { it.tabId == SettingsTabId.AUDIO }
        assertTrue(audioTab.isStrikethrough)
        assertTrue(audioTab.strikeAnnouncement.contains("unavailable, struck through by sound_mod"))
        val a11yTab = snap.accessibilityNodes.first { it.id == "tab:audio" }
        assertTrue(a11yTab.valueText.contains("unavailable, struck through by sound_mod"))
    }

    @Test
    fun `sliding toast queue bounds capacity via drop-oldest, supports swipe backlog clear and tap advance, and survives settings close`() {
        var now = 1000L
        val announced = mutableListOf<String>()
        val mgr = SlidingToastManager(
            maxQueueSize = 3,
            clockMs = { now },
            onAnnounce = { announced.add(it) }
        )

        // Enqueue 5 items from background workers into capacity-3 queue -> drops oldest 2
        val threads = (1..5).map { idx ->
            Thread {
                mgr.enqueue("Title $idx", "Body $idx", ToastKind.INFO, durationMs = 1000L)
            }.also { it.start() }
        }
        threads.forEach { it.join() }
        assertEquals(3, mgr.pendingCount)
        assertEquals(2L, mgr.droppedCount)

        // Main thread drains first toast & announces it
        val first = mgr.drainAndTick(now)
        assertNotNull(first)
        assertEquals(2, mgr.pendingCount)
        assertEquals(1, announced.size)

        // Tap-dismiss advances to next without clearing backlog
        val second = mgr.tapDismiss(now)
        assertNotNull(second)
        assertEquals(1, mgr.pendingCount)
        assertEquals(2, announced.size)

        // Auto-timeout expires active and drains last item
        now += 1500L
        val third = mgr.drainAndTick(now)
        assertNotNull(third)
        assertEquals(0, mgr.pendingCount)

        // Expire toast 5 first, then queue 3 more, promote 1 -> swipe right dismisses active AND clears entire backlog
        now += 2000L
        mgr.enqueue("A", "a", ToastKind.WARNING)
        mgr.enqueue("B", "b", ToastKind.ACHIEVEMENT)
        mgr.enqueue("C", "c", ToastKind.RECIPE_UNLOCK)
        assertNotNull(mgr.drainAndTick(now))
        assertEquals(2, mgr.pendingCount)
        val cleared = mgr.swipeRightDismissAndClearBacklog()
        assertEquals(2, cleared)
        assertNull(mgr.activeToast)
        assertEquals(0, mgr.pendingCount)

        // Pause / recreate clears active & pending
        mgr.enqueue("Persisted?", "Clears on pause")
        mgr.drainAndTick(now)
        mgr.onAppPauseOrRecreate()
        assertNull(mgr.activeToast)
        assertEquals(0, mgr.pendingCount)
    }

    @Test
    fun `wider settings menu metrics preserve strict 48dp touch hitboxes without neighbor overlap`() {
        val metrics = SettingsLayoutMetrics()
        assertTrue(metrics.frameMinWidth >= 520)
        assertTrue(metrics.frameMaxWidth >= 1000)
        assertTrue(metrics.optionRowHeight >= 32)
        assertTrue(metrics.checkboxVisualSize >= 18)
        assertTrue(metrics.labelFontScale > 1.0f)
        assertEquals(48, metrics.enforcedMinTouchTarget)

        val (v0, t0) = SettingsLayoutCalculator.computeRowBounds(0, 0, 600, metrics)
        val (_, t1) = SettingsLayoutCalculator.computeRowBounds(0, metrics.effectiveRowStride, 600, metrics)
        assertEquals(48, t0.height)
        assertTrue(v0.height < t0.height)
        assertTrue("Row touch targets must never overlap", t0.bottom <= t1.y)

        // Responsive collapse gracefully triggers when frame width < railMin + pageMin
        val narrow = SettingsLayoutCalculator.computePartition(Dim2i(0, 0, 420, 360), metrics)
        assertTrue(narrow.isRailCollapsed)
        assertTrue(narrow.collapsedRailSelectorRect.height >= 48)
    }

    @Test
    fun `cross cutting 035a-035d contracts maintain global code uniqueness, hot-path consume safety, QueryResult parity, and id validation`() {
        // 1. Global uniqueness of all ApiCodeCatalog codes across every domain enum (035e §9 / 035a §2.2)
        val allCodes = ApiCodeCatalog.ALL_CODES.map { it.code }
        assertEquals("Every ApiCodedResult code must be globally unique", allCodes.size, allCodes.toSet().size)
        for (domain in ApiCodeCatalog.ALL_DOMAINS) {
            for (entry in domain.entries) {
                assertTrue(
                    "Code ${entry.code} escaped domain ${domain.domainName} range ${domain.reservedRange}",
                    entry.code in domain.reservedRange
                )
            }
        }

        // 2. Coroutine boundary rule for HotPathResultHolder: consume captures primitive Int and resets holder
        val holder = HotPathResultHolder.threadLocal()
        holder.set(BenchmarkCode.ALREADY_RUNNING)
        val capturedCode = holder.consume()
        assertEquals(BenchmarkCode.ALREADY_RUNNING.code, capturedCode)
        assertTrue("consume() must reset thread-local holder before leaving sync frame", holder.isOk)

        // 3. QueryResult typed success/failure contract
        val ok: QueryResult<Int> = QueryResult.success(42)
        val err: QueryResult<Int> = QueryResult.failure(ApiResultCode.INVALID_ARGUMENT, "bad arg")
        assertTrue(ok.isSuccess)
        assertEquals(42, ok.valueOrNull)
        assertTrue(err.isFailure)
        assertEquals(ApiResultCode.INVALID_ARGUMENT.code, err.errorCode)

        // 4. Lowercase namespace normalization validation (035b / 035d)
        assertEquals("cool_mod:speed_boost", ModSettingsIdNormalizer.buildNamespacedId("Cool_Mod", "Speed_Boost"))
        assertEquals("cool_mod:speed-boost_1", ModSettingsIdNormalizer.normalizeFullId("cool_mod:speed-boost_1"))
        assertNull(ModSettingsIdNormalizer.normalizeFullId("cool_mod:bad:colon"))
        assertNull(ModSettingsIdNormalizer.normalizeSegment("bad!char"))
    }
}
