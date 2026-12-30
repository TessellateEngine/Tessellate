// Total tests in this file: 11
package com.nitrous.tessellate.optimization

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FastBootNoInitProbe {
    companion object {
        init {
            Tdd034bOptimizationTest.probeStaticInitRan = true
        }
    }
}

class Tdd034bOptimizationTest {

    @Test
    fun occlusionDefaultsAreGatedOffAndConservativeMode() {
        val culler = ConservativeOcclusionCuller()
        assertFalse(culler.enabled)
        assertEquals(OcclusionMode.HIERARCHY_FROM_EXISTING_DEPTH, culler.mode)
        assertEquals(OcclusionBackend.HI_Z, culler.backend)
    }

    @Test
    fun occlusionCullsHiddenBehindWallPreservesVisibleAndTransparent() {
        val pyramid = HiZDepthPyramid(baseWidth = 8, baseHeight = 8)
        // Wall across left half at depth 0.3; right half open at depth 1.0
        val depth = FloatArray(64) { idx ->
            val x = idx % 8
            if (x < 4) 0.3f else 1.0f
        }
        pyramid.buildFromDepthBuffer(depth)

        val culler = ConservativeOcclusionCuller(enabled = true)
        val hiddenBehindWall = ScreenSpaceBounds(minX = 0, minY = 0, maxX = 3, maxY = 3, nearestDepth = 0.7f)
        val visibleInFront = ScreenSpaceBounds(minX = 0, minY = 0, maxX = 3, maxY = 3, nearestDepth = 0.2f)
        val straddlingEdge = ScreenSpaceBounds(minX = 2, minY = 0, maxX = 5, maxY = 3, nearestDepth = 0.7f)

        assertTrue(culler.shouldCullChunk(pyramid, hiddenBehindWall, isTransparentOrCutoutPass = false))
        assertFalse(culler.shouldCullChunk(pyramid, visibleInFront, isTransparentOrCutoutPass = false))
        // Straddling open edge -> conservative (must NOT cull)
        assertFalse(culler.shouldCullChunk(pyramid, straddlingEdge, isTransparentOrCutoutPass = false))
        // Transparent/cutout pass preserves ordering (must NOT cull)
        assertFalse(culler.shouldCullChunk(pyramid, hiddenBehindWall, isTransparentOrCutoutPass = true))

        // Face-level occlusion
        assertTrue(culler.shouldCullFace(faceNearestDepth = 0.8f, occluderFarthestDepth = 0.3f))
        assertFalse(culler.shouldCullFace(faceNearestDepth = 0.2f, occluderFarthestDepth = 0.3f))

        // Fallback to conservative depth
        culler.fallbackToConservativeDepth("popping detected in test scene")
        assertEquals(OcclusionBackend.CONSERVATIVE_DEPTH_FALLBACK, culler.backend)
        assertNotNull(culler.fallbackReason)
        assertTrue(culler.shouldCullChunk(pyramid, hiddenBehindWall))
        assertFalse(culler.shouldCullChunk(pyramid, ScreenSpaceBounds(0, 0, 3, 3, 0.305f)))
    }

    @Test
    fun uiFrequencyDecouplesUiTicksAndRebuildsOnStateChange() {
        val controller = UiFrequencyController(enabled = true, hudFrequencyHz = 20)
        // World ticks at 100 Hz while UI ticks at 20 Hz over 1000 ms
        repeat(100) { controller.recordWorldTick() }
        val fired = controller.advanceUiClock(1000.0)
        assertEquals(100L, controller.worldTickCount)
        assertEquals(20, fired)
        assertEquals(20L, controller.uiTickCount)

        // Static UI caches when stateToken unchanged, rebuilds on ANY state change
        assertTrue(controller.shouldRebuild("label_score", UiElementClass.STATIC, stateToken = 1, nowMs = 0L))
        assertFalse(controller.shouldRebuild("label_score", UiElementClass.STATIC, stateToken = 1, nowMs = 16L))
        assertTrue(controller.shouldRebuild("label_score", UiElementClass.STATIC, stateToken = 2, nowMs = 32L))

        // Dynamic UI ALWAYS rebuilds every frame
        assertTrue(controller.shouldRebuild("crosshair_anim", UiElementClass.DYNAMIC, stateToken = 1, nowMs = 0L))
        assertTrue(controller.shouldRebuild("crosshair_anim", UiElementClass.DYNAMIC, stateToken = 1, nowMs = 1L))

        // Slow-changing rebuilds after decoupled interval (50ms at 20 Hz)
        assertTrue(controller.shouldRebuild("hud_coords", UiElementClass.SLOW_CHANGING, stateToken = "0,0", nowMs = 0L))
        assertFalse(controller.shouldRebuild("hud_coords", UiElementClass.SLOW_CHANGING, stateToken = "0,0", nowMs = 20L))
        assertTrue(controller.shouldRebuild("hud_coords", UiElementClass.SLOW_CHANGING, stateToken = "0,0", nowMs = 50L))
    }

    @Test
    fun fastBootLoadsClassWithoutRunningStaticInitializer() {
        probeStaticInitRan = false
        val prefetcher = FastBootPrefetcher(
            adapter = DefaultJvmFastBootAdapter(),
            enabled = true
        )
        val count = prefetcher.runPrefetch(listOf(FastBootNoInitProbe::class.java.name))
        assertEquals(1, count)
        assertFalse("Static initializer MUST NOT execute during FastBoot prefetch", probeStaticInitRan)
    }

    @Test
    fun fastBootRespectsPressurePolicyShutdownAndSafetyFilter() {
        val loadedNames = mutableListOf<String>()
        val prefetcher = FastBootPrefetcher(
            adapter = FastBootAdapter { name, _ ->
                loadedNames.add(name)
                true
            },
            enabled = true
        )

        // Unsafe Activity / GL / audio classes skipped
        val count = prefetcher.runPrefetch(
            listOf(
                "com.example.MainActivity",
                "com.example.GlesRenderer",
                "com.example.OboeBackend",
                "com.example.SafeMath"
            )
        )
        assertEquals(1, count)
        assertEquals(3, prefetcher.skippedCount)
        assertEquals(listOf("com.example.SafeMath"), loadedNames)

        // Memory pressure pauses prefetch
        loadedNames.clear()
        prefetcher.pressureState = PrefetchPressureState.MEMORY_PRESSURE
        assertEquals(0, prefetcher.runPrefetch(listOf("com.example.SafeA", "com.example.SafeB")))
        assertTrue(loadedNames.isEmpty())

        // Shutdown cancels immediately
        prefetcher.cancelForShutdown()
        assertTrue(prefetcher.isCancelled)
        assertEquals(0, prefetcher.runPrefetch(listOf("com.example.SafeC")))
    }

    @Test
    fun fastBootCatalogPersistsReusesAndResetsForRebenchmark() {
        val tmpDir = Files.createTempDirectory("fastboot_test").toFile()
        try {
            val file = File(tmpDir, "catalog.txt")
            val store = FastBootCatalogStore(file)
            assertTrue(store.loadCatalog().isEmpty())
            assertTrue(store.needsRebenchmarkNextLaunch)

            assertTrue(store.saveCatalog(listOf("com.example.A", "com.example.B", "com.example.A")))
            assertFalse(store.needsRebenchmarkNextLaunch)

            val reloaded = FastBootCatalogStore(file).loadCatalog()
            assertEquals(listOf("com.example.A", "com.example.B"), reloaded)

            assertTrue(store.reset())
            assertTrue(store.needsRebenchmarkNextLaunch)
            assertFalse(file.exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun textLayoutCacheReusesStaticLayoutsAndInvalidatesOnFontScaleAtlas() {
        val cache = TextLayoutCache(enabled = true)
        var buildCalls = 0
        val builder: (String) -> CachedTextLayout = { s ->
            buildCalls++
            CachedTextLayout(
                text = s,
                totalWidth = s.length * 6f,
                glyphs = s.mapIndexed { idx, ch -> PositionedGlyph(ch.code, idx * 6f, 0f, 6f) }
            )
        }

        val first = cache.getOrLayout("Hello", layoutBuilder = builder)
        val second = cache.getOrLayout("Hello", layoutBuilder = builder)
        assertEquals(first, second)
        assertEquals(1, buildCalls)
        assertEquals(1L, cache.hits)

        cache.invalidateOnFontChange()
        cache.getOrLayout("Hello", layoutBuilder = builder)
        assertEquals(2, buildCalls)

        cache.invalidateOnScaleChange()
        cache.getOrLayout("Hello", layoutBuilder = builder)
        assertEquals(3, buildCalls)

        cache.invalidateOnAtlasChange()
        cache.getOrLayout("Hello", layoutBuilder = builder)
        assertEquals(4, buildCalls)
    }

    @Test
    fun textLayoutCachePromotesDynamicTextAfterFiveSecondsStability() {
        var nowMs = 1_000L
        val cache = TextLayoutCache(enabled = true, dynamicStabilityMs = 5_000L, clockMs = { nowMs })
        var buildCalls = 0
        val builder: (String) -> CachedTextLayout = { s ->
            buildCalls++
            CachedTextLayout(s, s.length * 6f, emptyList())
        }

        // First seen at t=1s (not cached)
        cache.getOrLayout("X: 10", isDynamic = true, dynamicSlotId = "coords", layoutBuilder = builder)
        assertEquals(0, cache.size)
        // Still changing at t=3s (not cached)
        nowMs = 3_000L
        cache.getOrLayout("X: 11", isDynamic = true, dynamicSlotId = "coords", layoutBuilder = builder)
        assertEquals(0, cache.size)
        // Still same "X: 11" at t=7s (4s elapsed < 5s -> not cached yet)
        nowMs = 7_000L
        cache.getOrLayout("X: 11", isDynamic = true, dynamicSlotId = "coords", layoutBuilder = builder)
        assertEquals(0, cache.size)
        // Stable for 5s at t=8s -> promoted & cached!
        nowMs = 8_000L
        cache.getOrLayout("X: 11", isDynamic = true, dynamicSlotId = "coords", layoutBuilder = builder)
        assertEquals(1, cache.size)
        assertEquals(1L, cache.dynamicPromotedCount)
        val callsBeforeHit = buildCalls
        cache.getOrLayout("X: 11", isDynamic = true, dynamicSlotId = "coords", layoutBuilder = builder)
        assertEquals(callsBeforeHit, buildCalls)
        assertEquals(1L, cache.hits)
    }

    @Test
    fun textLayoutCacheEnforcesDefault512LruCap() {
        val cache = TextLayoutCache(enabled = true)
        assertEquals(512, cache.maxEntries)
        for (i in 0 until 600) {
            cache.getOrLayout("str_$i") { s -> CachedTextLayout(s, 10f, emptyList()) }
        }
        assertEquals(512, cache.size)
        assertEquals(88L, cache.evictions)
    }

    @Test
    fun chunkBufferUploadTrackerUsesSubDataWhenFittingAndGrowsDynamically() {
        val tracker = ChunkBufferUploadTracker(subDataEnabled = true, growthFactor = 1.5f, minCapacityBytes = 1000)

        // Initial upload allocates with dynamic growth: max(800, 1000 * 1.5) = 1500
        val first = tracker.decideUpload(800)
        assertEquals(BufferUploadMethod.BUFFER_DATA_ALLOC, first.method)
        assertEquals(1500, first.newCapacityBytes)

        // Smaller rebuild reuses buffer via glBufferSubData
        val smaller = tracker.decideUpload(600)
        assertEquals(BufferUploadMethod.BUFFER_SUB_DATA, smaller.method)
        assertEquals(1500, smaller.newCapacityBytes)

        // Equal capacity rebuild still uses glBufferSubData
        val equal = tracker.decideUpload(1500)
        assertEquals(BufferUploadMethod.BUFFER_SUB_DATA, equal.method)

        // Larger rebuild reallocates with dynamic growth: max(1800, 1500 * 1.5) = 2250
        val larger = tracker.decideUpload(1800)
        assertEquals(BufferUploadMethod.BUFFER_DATA_ALLOC, larger.method)
        assertEquals(2250, larger.newCapacityBytes)
    }

    @Test
    fun globalStateSortingInvestigationRejectsBreaksAndTinyGains() {
        val broken = OptimizationBenchmarkEvaluator.evaluateGlobalStateSorting(
            baselineFrameTimeMs = 16.0,
            sortedFrameTimeMs = 12.0,
            shaderOrOrderBreaks = 1
        )
        assertEquals(OptimizationVerdict.REJECTED, broken.verdict)

        val noWin = OptimizationBenchmarkEvaluator.evaluateGlobalStateSorting(
            baselineFrameTimeMs = 16.0,
            sortedFrameTimeMs = 15.9,
            shaderOrOrderBreaks = 0
        )
        assertEquals(OptimizationVerdict.REJECTED, noWin.verdict)

        val clearWin = OptimizationBenchmarkEvaluator.evaluateGlobalStateSorting(
            baselineFrameTimeMs = 16.0,
            sortedFrameTimeMs = 14.5,
            shaderOrOrderBreaks = 0
        )
        assertEquals(OptimizationVerdict.ACCEPTED, clearWin.verdict)
    }

    companion object {
        @Volatile
        var probeStaticInitRan: Boolean = false
    }
}
