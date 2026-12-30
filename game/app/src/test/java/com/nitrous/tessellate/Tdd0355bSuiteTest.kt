package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.audio.NullAudioFramework
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.modding.LuaToastAndAddonApi
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.optimization.UiFrequencyController
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.ImpactLadder
import com.nitrous.tessellate.settings.NearFarRatioGuard
import com.nitrous.tessellate.settings.SettingImpact
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.settings.VanillaSettingsRegistrar
import com.nitrous.tessellate.texture.AtlasDomain
import com.nitrous.tessellate.texture.AtlasLayoutManager
import com.nitrous.tessellate.texture.SharedItemTextureCache
import com.nitrous.tessellate.texture.StaticSlotBatchCache
import com.nitrous.tessellate.ui.DebugHudLineProvider
import com.nitrous.tessellate.ui.DebugHudLineRegistry
import com.nitrous.tessellate.ui.HudColumn
import com.nitrous.tessellate.ui.HudLine
import com.nitrous.tessellate.ui.HudLinePlacement
import com.nitrous.tessellate.ui.NumberFormatCache
import com.nitrous.tessellate.ui.SlidingToastManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0355bSuiteTest {

    @Test
    fun `impact ladder contains exact 16 engine-owned labels and exact placeholder`() {
        val expected = listOf(
            "Indistinguishable",
            "Negligible",
            "Barely Noticeable",
            "Minor",
            "Noticeable",
            "Moderate",
            "Measurable",
            "Significant",
            "Substantial",
            "Heavy",
            "Severe",
            "Absurd",
            "Excessive",
            "Calamitous",
            "Why",
            "Why The HELL"
        )
        assertEquals(16, ImpactLadder.LABELS.size)
        assertEquals(expected, ImpactLadder.LABELS)
        assertEquals("Option Changes thing lmao TBD", ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER)
        assertEquals("Indistinguishable", ImpactLadder.labelFor(-99))
        assertEquals("Why The HELL", ImpactLadder.labelFor(99))
    }

    @Test
    fun `impact interpolation rounds clamps handles variable and rejects custom label strings`() {
        val range = SettingImpact.Range(minLabel = 2, maxLabel = 10)
        assertEquals(2, range.resolve(value = 0, min = 0.0, max = 10.0).labelIndex)
        assertEquals(6, range.resolve(value = 5, min = 0.0, max = 10.0).labelIndex)
        assertEquals(10, range.resolve(value = 10, min = 0.0, max = 10.0).labelIndex)
        assertEquals(10, range.resolve(value = 50, min = 0.0, max = 10.0).labelIndex)
        assertEquals(2, range.resolve(value = -5, min = 0.0, max = 10.0).labelIndex)

        val rounded = SettingImpact.Range(0, 1).resolve(value = 0.6, min = 0.0, max = 1.0)
        assertEquals(1, rounded.labelIndex)
        assertEquals("Negligible", rounded.label)

        val variable = SettingImpact.Variable.resolve(value = 42, min = 0.0, max = 100.0)
        assertTrue(variable.isVariable)
        assertEquals(-1, variable.labelIndex)
        assertEquals(ImpactLadder.VARIABLE_LABEL, variable.label)

        assertEquals(SettingImpact.Variable, ImpactLadder.parseRangeOrVariable("variable", null))
        assertEquals(SettingImpact.Range(1, 7), ImpactLadder.parseRangeOrVariable(1, 7))
        assertNull(ImpactLadder.parseRangeOrVariable("Super Heavy Custom", "Max"))
        assertNull(ImpactLadder.parseRangeOrVariable(0, 16))
        assertNull(ImpactLadder.parseRangeOrVariable(-1, 5))
    }

    @Test
    fun `settings sanitize clamps bounds and near far ratio guard prevents extreme ratios`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val manager = SettingsManager(ctx)
        val defaults = GameSettings()

        val dirty = defaults.copy(
            nativePoolCapacity = 999,
            nativeBufferSizeKb = 777,
            meshingWorkerThreads = 999,
            toastDisplayDurationMs = 999_999,
            uiFrequencyHz = 144,
            guiFrequencyHz = 13
        )
        val sanitized = manager.sanitize(dirty)

        assertEquals(GameSettings.NATIVE_POOL_CAPACITY_RANGE.last, sanitized.nativePoolCapacity)
        assertEquals(defaults.nativeBufferSizeKb, sanitized.nativeBufferSizeKb)
        assertEquals(GameSettings.MESHING_WORKER_RANGE.last, sanitized.meshingWorkerThreads)
        assertEquals(GameSettings.TOAST_DURATION_MS_RANGE.last, sanitized.toastDisplayDurationMs)
        assertEquals(defaults.uiFrequencyHz, sanitized.uiFrequencyHz)
        assertEquals(defaults.guiFrequencyHz, sanitized.guiFrequencyHz)

        val guardedExtreme = NearFarRatioGuard.guard(
            candidateNear = 0.0001f,
            candidateFar = 99_999f,
            renderDistanceChunks = 16
        )
        assertTrue(guardedExtreme.wasAdjusted)
        assertTrue(guardedExtreme.near in NearFarRatioGuard.MIN_NEAR..NearFarRatioGuard.MAX_NEAR)
        assertTrue(guardedExtreme.far in NearFarRatioGuard.MIN_FAR..NearFarRatioGuard.MAX_FAR)
        assertTrue(guardedExtreme.ratio <= NearFarRatioGuard.MAX_FAR_NEAR_RATIO)
    }

    @Test
    fun `voice quality adaptation is registered under debug advanced and not audio`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(ctx, autoInitialize = false, audioBackend = NullAudioFramework())
        val vqa = engine.settingsRegistry.getSetting("tessellate:voice_quality_adaptation")
        assertNotNull(vqa)
        assertEquals(VanillaSettingsRegistrar.CAT_DEBUG_ADVANCED, vqa?.categoryId)
        assertTrue(vqa?.categoryId != VanillaSettingsRegistrar.CAT_AUDIO)
    }

    @Test
    fun `debug hud registry enforces bounds placement and lua capability gating`() {
        val registry = DebugHudLineRegistry(
            maxProviders = 2,
            maxLinesPerProvider = 2,
            maxTotalLines = 5,
            maxLineLength = 12
        )
        assertTrue(
            registry.registerProvider(
                DebugHudLineProvider(
                    providerId = "p1",
                    ownerModId = "mod_a",
                    column = HudColumn.LEFT,
                    placement = HudLinePlacement.BEFORE,
                    anchorLineId = "fps",
                    linesSupplier = { listOf("0123456789ABCDEF", "second", "dropped_third") }
                )
            )
        )
        assertTrue(
            registry.registerProvider(
                DebugHudLineProvider(
                    providerId = "p2",
                    ownerModId = "mod_b",
                    column = HudColumn.LEFT,
                    placement = HudLinePlacement.AFTER,
                    anchorLineId = "fps",
                    linesSupplier = { listOf("after_1", "after_2") }
                )
            )
        )
        assertFalse(
            registry.registerProvider(
                DebugHudLineProvider(
                    providerId = "p3",
                    ownerModId = "mod_c",
                    column = HudColumn.LEFT,
                    linesSupplier = { listOf("overflow") }
                )
            )
        )

        val base = listOf(
            HudLine(id = "hdr", text = "Tessellate", column = HudColumn.LEFT),
            HudLine(id = "fps", text = "FPS: 60", column = HudColumn.LEFT)
        )
        val out = ArrayList<HudLine>()
        registry.composeColumn(HudColumn.LEFT, base, out)

        assertTrue(out.size <= 5)
        assertEquals("hdr", out[0].id)
        assertEquals("mod_a:p1:0", out[1].id)
        assertEquals(12, out[1].text.length)
        assertEquals("mod_a:p1:1", out[2].id)
        assertEquals("fps", out[3].id)
        assertEquals("mod_b:p2:0", out[4].id)

        // Capability gating for ui.debugHud
        val luaRegistry = DebugHudLineRegistry()
        val toastMgr = SlidingToastManager(maxQueueSize = 4)
        var granted = false
        val uiTable = LuaToastAndAddonApi.buildUiTable(
            modId = "testmod",
            toastManager = toastMgr,
            hasCapability = { cap -> granted && cap == ModCapabilities.UI_DEBUG_HUD },
            debugHudRegistry = luaRegistry
        )
        val debugHud = uiTable.get("debugHud").checktable()

        val denied = debugHud.get("addLine").invoke(
            LuaValue.varargsOf(
                arrayOf(
                    LuaValue.valueOf("m1"),
                    LuaValue.valueOf("left"),
                    LuaValue.valueOf("hello")
                )
            )
        ).arg1()
        assertEquals(ApiResultCode.NO_PERMISSION.code, denied.get("code").toint())
        assertEquals(0, luaRegistry.providerCount)

        granted = true
        val linesTbl = LuaTable().apply {
            set(1, LuaValue.valueOf("lineA"))
            set(2, LuaValue.valueOf("lineB"))
        }
        val allowed = debugHud.get("addLine").invoke(
            LuaValue.varargsOf(
                arrayOf(
                    LuaValue.valueOf("m1"),
                    LuaValue.valueOf("left"),
                    linesTbl,
                    LuaValue.valueOf("after")
                )
            )
        ).arg1()
        assertEquals(ApiResultCode.OK.code, allowed.get("code").toint())
        assertEquals(1, luaRegistry.providerCount)

        val removed = debugHud.get("removeLine").call(LuaValue.valueOf("m1"))
        assertEquals(ApiResultCode.OK.code, removed.get("code").toint())
        assertEquals(0, luaRegistry.providerCount)
    }

    @Test
    fun `number format cache hits on unchanged values truncates quadrillions and colors fps`() {
        val cache = NumberFormatCache()
        val firstPos = cache.updatePosition(4_000_000_000_000_000.0, 64.0, -12.5)
        assertTrue(firstPos.contains("4.00Q"))
        val rebuildsAfterFirst = cache.formatRebuilds
        val hitsBefore = cache.cacheHits

        val secondPos = cache.updatePosition(4_000_000_000_000_000.0, 64.0, -12.5)
        assertEquals(firstPos, secondPos)
        assertEquals(rebuildsAfterFirst, cache.formatRebuilds)
        assertEquals(hitsBefore + 1L, cache.cacheHits)

        assertEquals(HudLine.FPS_GOOD_COLOR, HudLine.colorForFps(60))
        assertEquals(HudLine.FPS_GOOD_COLOR, HudLine.colorForFps(55))
        assertEquals(HudLine.FPS_WARN_COLOR, HudLine.colorForFps(45))
        assertEquals(HudLine.FPS_WARN_COLOR, HudLine.colorForFps(30))
        assertEquals(HudLine.FPS_BAD_COLOR, HudLine.colorForFps(29))
    }

    @Test
    fun `ui and gui frequency controller throttles independently supports unlimited and forces transitions`() {
        val ctrl = UiFrequencyController()
        ctrl.uiFrequencyHz = 20 // 50 ms
        ctrl.guiFrequencyHz = 0 // Unlimited

        assertTrue(ctrl.shouldDrawUi(1000L))
        assertFalse(ctrl.shouldDrawUi(1020L))
        assertTrue(ctrl.shouldDrawUi(1050L))

        // Unlimited always returns true without stalling
        assertTrue(ctrl.shouldDrawGui(1000L))
        assertTrue(ctrl.shouldDrawGui(1001L))
        assertTrue(ctrl.shouldDrawGui(1002L))

        // Throttle GUI to 20 Hz, then verify transition bypasses throttle (no stale frame)
        ctrl.guiFrequencyHz = 20
        assertTrue(ctrl.shouldDrawGui(2000L))
        assertFalse(ctrl.shouldDrawGui(2010L))
        ctrl.markGuiTransition()
        assertTrue(ctrl.guiRebuildPending)
        assertTrue(ctrl.shouldDrawGui(2010L))
        ctrl.confirmGuiBuilt()
        assertFalse(ctrl.guiRebuildPending)
    }

    @Test
    fun `atlas layout achieves 5_33x reduction excludes animated textures and caches slots and icons`() {
        val cmp = AtlasLayoutManager.memoryComparison()
        assertEquals(12L * 1024L * 1024L, cmp.threeAtlasBytes)
        assertEquals(64L * 1024L * 1024L, cmp.single4096AtlasBytes)
        assertEquals(5.3333, cmp.reductionFactor, 0.01)

        assertNull(AtlasLayoutManager.classifyDomain("water_still", isAnimated = true))
        assertEquals(AtlasDomain.BLOCKS_ITEMS_STATIC, AtlasLayoutManager.classifyDomain("stone", isAnimated = false))
        assertEquals(AtlasDomain.UI_HUD, AtlasLayoutManager.classifyDomain("ui_hotbar", isAnimated = false))
        assertEquals(AtlasDomain.GUI_MENUS, AtlasLayoutManager.classifyDomain("inventory_panel", isAnimated = false))

        val slotCache = StaticSlotBatchCache()
        assertTrue(slotCache.shouldRebuild(123L))
        assertFalse(slotCache.shouldRebuild(123L))
        assertTrue(slotCache.shouldRebuild(456L))
        assertEquals(2L, slotCache.rebuilds)
        assertEquals(1L, slotCache.cacheHits)

        val itemCache = SharedItemTextureCache()
        var resolveCalls = 0
        val handle1 = itemCache.getOrResolve("stone") { resolveCalls++; 77 }
        val handle2 = itemCache.getOrResolve("stone") { resolveCalls++; 88 }
        assertEquals(77, handle1)
        assertEquals(77, handle2)
        assertEquals(1, resolveCalls)
        assertEquals(1L, itemCache.lookupMisses)
        assertEquals(1L, itemCache.lookupHits)
    }

    @Test
    fun `engine collectDebugDiagnosticsSnapshot reads owned state safely`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(ctx, autoInitialize = false, audioBackend = NullAudioFramework())
        val snap = engine.collectDebugDiagnosticsSnapshot()

        val world = engine.worldScene.world
        val renderer = engine.worldScene.worldRenderer
        assertEquals(world.getLoadedChunkCount(), snap.world.loadedChunkCount)
        assertEquals(world.activeEntityCount, snap.world.activeEntityCount)
        assertEquals(engine.uiFrequencyController.uiFrequencyHz, snap.uiFrequency.uiTargetHz)
        assertEquals(engine.uiFrequencyController.guiFrequencyHz, snap.uiFrequency.guiTargetHz)
        assertEquals(renderer.nativeBufferPool.capacity, snap.nativePool.capacity)
        assertEquals(renderer.parallelMesher.workerThreadCount, snap.mesher.workerThreads)
        assertEquals(engine.audioManager.spatialAudioSystem.attenuationConfig.model, snap.audio.attenuationModel)
        assertEquals(world.tickScheduler.maxCatchupTicks, snap.simulation.catchUpLimit)
    }
}
