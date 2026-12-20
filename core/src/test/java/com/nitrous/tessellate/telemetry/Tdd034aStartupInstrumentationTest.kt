// Total tests in this file: 10
package com.nitrous.tessellate.telemetry

import com.nitrous.tessellate.modding.ConsentTier
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.world.NativeBufferPool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Tdd034aStartupInstrumentationTest {

    @Test
    fun allFourteenStagesRecordStartEndAndOrderWithSettingsDebugFirst() {
        var fakeNanos = 1_000_000L
        val tracker = StartupLifecycleTracker(clockNanos = { fakeNanos })

        val stages = StartupLifecycleStage.entries
        assertEquals(14, stages.size)
        assertEquals("settings-debug load", stages[2].displayName)
        assertEquals("settings-normal load", stages[3].displayName)

        for (stage in stages) {
            tracker.beginStage(stage)
            fakeNanos += 2_000_000L
            tracker.endStage(stage, StageStatus.OK)
        }

        assertTrue(tracker.isStartupComplete)
        val records = tracker.snapshotRecords()
        assertEquals(14, records.size)
        for (r in records) {
            assertEquals(StageStatus.OK, r.status)
            assertTrue(r.startNanos > 0L)
            assertTrue(r.endNanos > r.startNanos)
            assertEquals(2_000_000L, r.elapsedNanos)
        }

        val debugRec = records.first { it.stage == StartupLifecycleStage.SETTINGS_DEBUG_LOAD }
        val normalRec = records.first { it.stage == StartupLifecycleStage.SETTINGS_NORMAL_LOAD }
        assertTrue(debugRec.endNanos <= normalRec.startNanos)
    }

    @Test
    fun deliberatelyFailingStageIsAttributedWithError() {
        var fakeNanos = 10_000_000L
        val tracker = StartupLifecycleTracker(clockNanos = { fakeNanos })

        tracker.beginStage(StartupLifecycleStage.RENDERER_INIT)
        fakeNanos += 5_000_000L
        tracker.failStage(StartupLifecycleStage.RENDERER_INIT, IllegalStateException("EGL context lost"))

        assertEquals(StartupLifecycleStage.RENDERER_INIT, tracker.failedStage)
        assertEquals(StageStatus.FAILED, tracker.statusOf(StartupLifecycleStage.RENDERER_INIT))
        assertEquals("EGL context lost", tracker.errorOf(StartupLifecycleStage.RENDERER_INIT))
        assertEquals(5_000_000L, tracker.elapsedNanosOf(StartupLifecycleStage.RENDERER_INIT))
        assertFalse(tracker.isStartupComplete)
    }

    @Test
    fun progressFormatsCountableAsRatioAndNonCountableAsWorking() {
        val countable = StartupProgressDisplay.fromCounts(256, 512)
        assertTrue(countable.isCountable)
        assertEquals("256/512", countable.text)
        assertEquals(50, countable.secondaryPercent)

        val nonCountable = StartupProgressDisplay.fromCounts(0, 0)
        assertFalse(nonCountable.isCountable)
        assertEquals("working\u2026", nonCountable.text)
        assertNull(nonCountable.secondaryPercent)
    }

    @Test
    fun memoryTelemetryReportsThreeSeparateValuesNeverSummed() {
        var nowMs = 1000L
        var heap = 10L * 1024 * 1024
        var offHeap = 6L * 1024 * 1024
        var pss = 24L * 1024 * 1024
        var rss = 40L * 1024 * 1024

        val sampler = MemoryTelemetrySampler(
            sampleIntervalMs = 500L,
            isAndroidPlatform = true,
            clockMs = { nowMs },
            reader = MemorySampleReader { out ->
                out.onHeapBytes = heap
                out.offHeapBytes = offHeap
                out.appRamPssBytes = pss
                out.appRamRssBytes = rss
            }
        )

        sampler.sampleNow()
        val snap = sampler.snapshot()
        assertEquals(heap, snap.onHeapBytes)
        assertEquals(offHeap, snap.offHeapBytes)
        assertEquals(pss, snap.appRamPssBytes)
        assertEquals(rss, snap.appRamRssBytes)

        val summary = snap.formatSummaryLine()
        assertTrue(summary.contains("on-heap 10.0 MB"))
        assertTrue(summary.contains("off-heap 6.0 MB"))
        assertTrue(summary.contains("PSS 24.0 MB"))
        assertTrue(summary.contains("RSS 40.0 MB"))
        // Must never print summed 10+6+24=40 or 10+6+40=56 as a single total
        assertFalse(summary.contains("total", ignoreCase = true))
        assertFalse(summary.contains("56.0 MB"))
    }

    @Test
    fun memoryTelemetryEnforcesHalfSecondDeltaedCadence() {
        var nowMs = 1000L
        var heap = 1000L
        var readCalls = 0
        val sampler = MemoryTelemetrySampler(
            sampleIntervalMs = 500L,
            isAndroidPlatform = true,
            clockMs = { nowMs },
            reader = MemorySampleReader { out ->
                readCalls++
                out.onHeapBytes = heap
                out.offHeapBytes = 200L
                out.appRamPssBytes = 3000L
                out.appRamRssBytes = 4000L
            }
        )

        assertTrue(sampler.sampleIfDue())
        assertEquals(1, readCalls)

        nowMs += 499L
        heap = 1500L
        assertFalse(sampler.sampleIfDue())
        assertEquals(1, readCalls)
        assertEquals(1000L, sampler.currentOnHeapBytes())

        nowMs += 1L
        assertTrue(sampler.sampleIfDue())
        assertEquals(2, readCalls)
        val snap = sampler.snapshot()
        assertEquals(1500L, snap.onHeapBytes)
        assertEquals(500L, snap.deltaOnHeapBytes)
    }

    @Test
    fun postStartupQueriesDoNotResampleOrThrowWhenCalledRepeatedly() {
        var nowMs = 5000L
        var reads = 0
        val tracker = StartupLifecycleTracker(clockNanos = { nowMs * 1_000_000L })
        tracker.beginStage(StartupLifecycleStage.READY)
        tracker.endStage(StartupLifecycleStage.READY, StageStatus.OK)

        val sampler = MemoryTelemetrySampler(
            sampleIntervalMs = 500L,
            clockMs = { nowMs },
            reader = MemorySampleReader { out ->
                reads++
                out.onHeapBytes = 1024L
                out.offHeapBytes = 512L
                out.appRamPssBytes = 2048L
                out.appRamRssBytes = 4096L
            }
        )
        sampler.sampleNow()
        assertEquals(1, reads)

        // Simulate 1000 frame ticks inside the same 500ms interval (zero re-reads)
        repeat(1000) {
            assertFalse(sampler.sampleIfDue())
            assertEquals(StageStatus.OK, tracker.statusOf(StartupLifecycleStage.READY))
            assertTrue(tracker.isStartupComplete)
        }
        assertEquals(1, reads)
    }

    @Test
    fun cborCacheOutcomeFormatsIntoShareLogsReport() {
        val tracker = StartupLifecycleTracker(clockNanos = { 100_000L })
        tracker.beginStage(StartupLifecycleStage.CBOR_CACHE)
        tracker.recordCborCacheOutcome(CborCacheOutcome.REBUILD, "rebuild")
        tracker.endStage(StartupLifecycleStage.CBOR_CACHE, StageStatus.OK)

        val formatted = tracker.formatForLogs()
        assertTrue(formatted.contains("CBOR cache: rebuild"))
        assertTrue(formatted.contains("Startup Lifecycle Timings (TDD-034a)"))
    }

    @Test
    fun nativeBufferPoolTracksDirectBytesAndClearsOnRelease() {
        val pool = NativeBufferPool(capacity = 4, defaultBufferBytes = 4096)
        assertEquals(0L, pool.trackedDirectBytes)
        pool.initializePool()
        assertEquals(16_384L, pool.trackedDirectBytes)
        pool.release()
        assertEquals(0L, pool.trackedDirectBytes)
    }

    @Test
    fun startupReadCapabilityIsNormalTier() {
        assertEquals("tessellate.startup.read", ModCapabilities.TESS_STARTUP_READ)
        assertTrue(ModCapabilities.NORMAL_CAPABILITIES.contains(ModCapabilities.TESS_STARTUP_READ))
        assertEquals(ConsentTier.NORMAL, ModCapabilities.tierFor(ModCapabilities.TESS_STARTUP_READ))
        val desc = ModCapabilities.describe(ModCapabilities.TESS_STARTUP_READ)
        assertEquals(ConsentTier.NORMAL, desc.tier)
        assertNotNull(desc.description)
    }

    @Test
    fun benchmarkSnapshotReturnsStableReadOnlyData() {
        val tracker = StartupLifecycleTracker(clockNanos = { 10_000L })
        tracker.beginStage(StartupLifecycleStage.SHELL_CREATED)
        tracker.endStage(StartupLifecycleStage.SHELL_CREATED, StageStatus.OK)
        val mem = MemoryTelemetrySnapshot(
            onHeapBytes = 100L,
            offHeapBytes = 200L,
            appRamPssBytes = 300L,
            appRamRssBytes = 400L,
            deltaOnHeapBytes = 0L,
            deltaOffHeapBytes = 0L,
            deltaAppRamPssBytes = 0L,
            deltaAppRamRssBytes = 0L,
            sampleTimestampMs = 1L,
            sampleCount = 1L,
            isAndroidPlatform = true
        )
        val ui = UiPresentationSnapshot(
            p50FrameTimeMs = 16.6,
            p95FrameTimeMs = 18.0,
            refreshRateHz = 60f,
            lastPresentedMsAgo = 16L,
            presentationConfirmed = false,
            statusLabel = UiPresentationSnapshot.STATUS_INFERRED,
            renderLoopState = RenderLoopState.ACTIVE,
            sampleCount = 10
        )
        val provider = BenchmarkTelemetryProvider {
            BenchmarkTelemetrySnapshot(
                startupStages = tracker.snapshotRecords(),
                cborCacheOutcome = tracker.cborCacheOutcome,
                memory = mem,
                uiPresentation = ui,
                gameFps = null,
                drawCallCount = null,
                chunkCount = 12,
                meshCount = 10
            )
        }
        val snap = provider.captureBenchmarkSnapshot()
        assertEquals(14, snap.startupStages.size)
        assertEquals(300L, snap.memory.appRamPssBytes)
        assertEquals(400L, snap.memory.appRamRssBytes)
        assertEquals(UiPresentationSnapshot.STATUS_INFERRED, snap.uiPresentation.statusLabel)
        assertNull(snap.gameFps)
        assertEquals(12, snap.chunkCount)
        assertEquals(10, snap.meshCount)
    }
}
