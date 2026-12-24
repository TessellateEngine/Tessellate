package com.nitrous.tessellate

import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.BenchmarkCode
import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.audio.AudioBenchmarkController
import com.nitrous.tessellate.audio.AudioManager
import com.nitrous.tessellate.audio.BenchmarkMeasurementContext
import com.nitrous.tessellate.audio.BenchmarkScope
import com.nitrous.tessellate.audio.ConservativeAudioDefaults
import com.nitrous.tessellate.audio.NullAudioFramework
import com.nitrous.tessellate.modding.CapabilityReach
import com.nitrous.tessellate.modding.ConsentTier
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.registry.RegistryBootstrap
import com.nitrous.tessellate.settings.ui.SettingsStrikeThroughManager
import com.nitrous.tessellate.settings.ui.StrikeTargetType
import com.nitrous.tessellate.world.FillCountOut
import com.nitrous.tessellate.world.FillRegion
import com.nitrous.tessellate.world.GameMode
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldFillService
import com.nitrous.tessellate.world.WorldSession
import com.nitrous.tessellate.world.WorldType
import com.nitrous.tessellate.worldgen.ActiveWorldgenContext
import com.nitrous.tessellate.worldgen.PassCompletePayload
import com.nitrous.tessellate.worldgen.RegionBounds
import com.nitrous.tessellate.worldgen.StageCompletePayload
import com.nitrous.tessellate.worldgen.StructureInfo
import com.nitrous.tessellate.worldgen.WorldgenPassSpec
import com.nitrous.tessellate.worldgen.WorldgenPipelineManager
import com.nitrous.tessellate.worldgen.WorldgenStage
import com.nitrous.tessellate.worldgen.WorldgenVerb
import com.nitrous.tessellate.worldgen.PassOrderingConstraint
import com.nitrous.tessellate.worldgen.PassWriteFilters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pure JVM unit tests for **TDD-035.3 — API Surface Completion & Gap Capabilities** core layer.
 */
class Tdd0353CoreTest {

    @Before
    fun setUp() {
        RegistryBootstrap.ensureInitialized()
    }

    @Test
    fun `all 16 TDD-035_3 capabilities are registered with correct Reach x Tier`() {
        val selfNormalCaps = listOf(
            ModCapabilities.SETTINGS_QUERY,
            ModCapabilities.SETTINGS_OWNER_READ,
            ModCapabilities.WORLDGEN_QUERY,
            ModCapabilities.WORLDGEN_CANCEL,
            ModCapabilities.WORLDGEN_HOOK_REGISTER,
            ModCapabilities.WORLD_SIMULATION_READ,
            ModCapabilities.MOD_SELF_READ,
            ModCapabilities.BENCHMARK_QUERY,
            ModCapabilities.BENCHMARK_CANCEL,
            ModCapabilities.GAME_CAPABILITIES_READ,
            ModCapabilities.LOGGING_LEVEL_READ,
            ModCapabilities.LOGGING_LEVEL_MODIFY,
            ModCapabilities.WORLD_EVENT_BLOCK_CHANGED,
            ModCapabilities.WORLD_EVENT_CHUNK,
            ModCapabilities.PLAYER_EVENT
        )
        assertEquals(15, selfNormalCaps.size)
        for (cap in selfNormalCaps) {
            assertTrue("Expected known capability: $cap", ModCapabilities.isKnownCapability(cap))
            assertEquals("Expected SELF reach for $cap", CapabilityReach.SELF, ModCapabilities.reachFor(cap))
            assertEquals("Expected NORMAL tier for $cap", ConsentTier.NORMAL, ModCapabilities.tierFor(cap))
            val desc = ModCapabilities.describe(cap)
            assertEquals(CapabilityReach.SELF, desc.reach)
            assertEquals(ConsentTier.NORMAL, desc.tier)
        }

        val allOtherCap = ModCapabilities.LOGGING_LEVEL_MODIFY_ALL
        assertTrue(ModCapabilities.isKnownCapability(allOtherCap))
        assertEquals(CapabilityReach.ALL_OTHER, ModCapabilities.reachFor(allOtherCap))
        assertEquals(ConsentTier.WARNING, ModCapabilities.tierFor(allOtherCap))
        val desc = ModCapabilities.describe(allOtherCap)
        assertEquals(CapabilityReach.ALL_OTHER, desc.reach)
        assertEquals(ConsentTier.WARNING, desc.tier)
    }

    @Test
    fun `SettingsStrikeThroughManager notifies listeners on apply and remove`() {
        val mgr = SettingsStrikeThroughManager()
        val events = mutableListOf<Triple<String, Boolean, String>>()
        mgr.addStrikeListener { targetType, targetId, struck, actorModId, _ ->
            events.add(Triple("${targetType.name}:$targetId", struck, actorModId))
        }

        val apply = mgr.applyStrike(
            actorModId = "alpha",
            stableIdentity = "id:alpha",
            targetType = StrikeTargetType.SETTING,
            targetId = "alpha:volume",
            targetOwnerModId = "alpha",
            reason = "locked",
            hasCapability = { it == ModCapabilities.SETTINGS_STRIKE_THROUGH }
        )
        assertTrue(apply.isOk)

        val remove = mgr.removeStrike("id:alpha", StrikeTargetType.SETTING, "alpha:volume")
        assertTrue(remove.isOk)

        assertEquals(
            listOf(
                Triple("SETTING:alpha:volume", true, "alpha"),
                Triple("SETTING:alpha:volume", false, "alpha")
            ),
            events
        )
    }

    @Test
    fun `WorldFillService writes actual changed block count into FillCountOut`() {
        val world = World(
            session = WorldSession(name = "Fill", gamemode = GameMode.CREATIVE, worldType = WorldType.FLAT, seed = 42L),
            deferTerrainGeneration = true
        )
        try {
            world.setBlock(0, 10, 0, com.nitrous.tessellate.world.BlockType.STONE)
            val region = FillRegion(0, 10, 0, 3, 10, 0) // 4 blocks total, 1 already stone
            val out = FillCountOut(value = -1)
            val res = WorldFillService.fill(
                world = world,
                region = region,
                blockId = "tessellate:stone",
                countOut = out
            )
            assertTrue(res.isOk)
            assertEquals(3, out.value)

            // Re-running identical fill changes 0 blocks
            val res2 = WorldFillService.fill(
                world = world,
                region = region,
                blockId = "tessellate:stone",
                countOut = out
            )
            assertTrue(res2.isOk)
            assertEquals(0, out.value)
        } finally {
            world.destroy()
        }
    }

    @Test
    fun `WorldgenPipelineManager supports TDD-035_3 queries, cancel, structures, regions, and callbacks`() {
        val mgr = WorldgenPipelineManager()
        val passEvents = mutableListOf<PassCompletePayload>()
        val stageEvents = mutableListOf<StageCompletePayload>()

        val spec = WorldgenPassSpec(
            fullId = "terra:ridges",
            localId = "ridges",
            ownerModId = "terra",
            stage = WorldgenStage.TERRAIN,
            verb = WorldgenVerb.CREATE,
            ordering = PassOrderingConstraint(before = listOf("terra:caves"), after = emptyList()),
            filters = PassWriteFilters()
        )
        assertTrue(mgr.registerPassSpec(spec).isOk)
        assertTrue(mgr.onPassComplete("terra:ridges") { passEvents.add(it) }.isOk)
        assertTrue(mgr.onStageComplete("terrain") { stageEvents.add(it) }.isOk)

        val ctx = ActiveWorldgenContext(
            seed = 987654321L,
            cx = 2,
            cz = -3,
            chunkSize = 16,
            bounds = RegionBounds(32, 0, -48, 47, 127, -33),
            currentPassId = "terra:ridges",
            currentStage = "terrain",
            budgetRemaining = 4096
        )
        mgr.setActivePassContext(ctx)
        assertEquals(987654321L, (mgr.getSeed() as QueryResult.Ok).value)
        assertEquals(2, (mgr.getChunkCoords() as QueryResult.Ok).value.cx)
        assertEquals(-3, (mgr.getChunkCoords() as QueryResult.Ok).value.cz)
        assertEquals(16, (mgr.getChunkSize() as QueryResult.Ok).value)
        assertEquals(47, (mgr.getChunkBounds() as QueryResult.Ok).value.maxX)
        assertEquals("terra:ridges", (mgr.getCurrentPass() as QueryResult.Ok).value)
        assertEquals("terrain", (mgr.getCurrentStage() as QueryResult.Ok).value)
        assertEquals(4096, (mgr.getBudgetRemaining() as QueryResult.Ok).value)
        assertTrue((mgr.getStageList() as QueryResult.Ok).value.contains("terrain"))
        assertEquals(listOf("terra:ridges"), (mgr.getPassesForStage("terrain") as QueryResult.Ok).value)
        mgr.clearActivePassContext()

        // Completion callbacks & write counts
        mgr.recordPassCompletion("terra:ridges", "terrain", 123, 4.5)
        mgr.recordStageCompletion("terrain", 1, 5.2)
        assertEquals(123, (mgr.getPassWriteCount("terra:ridges") as QueryResult.Ok).value)
        assertEquals(1, passEvents.size)
        assertEquals(123, passEvents[0].writes)
        assertEquals(1, stageEvents.size)

        // Ordering removal & cancellation
        assertEquals(
            ApiResultCode.NO_PERMISSION.code,
            mgr.cancelPass("terra", "ridges", hasCancelCap = { false }, hasCrossModCap = { false }).code
        )
        assertTrue(mgr.cancelPass("terra", "ridges", hasCancelCap = { true }, hasCrossModCap = { false }).isOk)
        assertTrue(mgr.isPassCancelled("terra:ridges"))
        assertTrue(mgr.removeOrdering("terra", "ridges", hasCrossModCap = { false }).isOk)
        val meta = (mgr.getPassMetadata("terra:ridges") as QueryResult.Ok).value
        assertTrue(meta.cancelled)
        assertTrue(meta.before.isEmpty())

        // Structures & generated regions
        val bounds = RegionBounds(10, 60, 10, 20, 75, 20)
        mgr.registerStructure(StructureInfo("vanilla:tower", "tower", bounds))
        assertTrue((mgr.isStructureBlock(15, 65, 15) as QueryResult.Ok).value)
        assertFalse((mgr.isStructureBlock(0, 65, 0) as QueryResult.Ok).value)
        assertNotNull((mgr.getStructureAt(15, 65, 15) as QueryResult.Ok).value)
        assertNull((mgr.getStructureAt(0, 65, 0) as QueryResult.Ok).value)
        assertEquals(bounds, (mgr.getStructureBounds("vanilla:tower") as QueryResult.Ok).value)

        mgr.recordGeneratedRegion(0, 0, 2, 1)
        assertTrue((mgr.isChunkGenerated(1, 1) as QueryResult.Ok).value)
        assertFalse((mgr.isChunkGenerated(9, 9) as QueryResult.Ok).value)
        assertEquals(1, (mgr.getGeneratedRegions() as QueryResult.Ok).value.size)
    }

    @Test
    fun `AudioBenchmarkController supports getLastResult, getStaleness, and cancelRunningResult`() {
        val am = AudioManager(NullAudioFramework()).also { it.start() }
        var currentContext = BenchmarkMeasurementContext(
            capturedAtEpochMs = 1_000L,
            deviceModel = "TestPhone",
            appVersion = "1.0.0",
            cpuFeatures = "neon"
        )
        try {
            val ctrl = AudioBenchmarkController(
                audioManager = am,
                workloadRunner = {
                    ConservativeAudioDefaults.asProposal(
                        advertisedMaxVoices = 64,
                        scope = BenchmarkScope.EVERYTHING,
                        context = currentContext
                    )
                },
                contextProvider = { currentContext }
            )

            // Before any run: unavailable result, stale=true with hasResult=false
            assertEquals(BenchmarkCode.UNAVAILABLE.code, ctrl.getLastResult().let { (it as QueryResult.Err).code })
            val beforeStale = (ctrl.getStaleness() as QueryResult.Ok).value
            assertTrue(beforeStale.isStale)
            assertFalse(beforeStale.hasResult)
            assertEquals(BenchmarkCode.UNAVAILABLE.code, ctrl.cancelRunningResult().code)

            ctrl.requestRecalibration(inWorld = false, scope = BenchmarkScope.EVERYTHING)
            assertTrue(ctrl.proceedWithConsent(runOnBackgroundThread = false).isOk)

            val last = (ctrl.getLastResult() as QueryResult.Ok).value
            assertEquals(BenchmarkScope.EVERYTHING, last.scope)

            val fresh = (ctrl.getStaleness() as QueryResult.Ok).value
            assertFalse(fresh.isStale)
            assertTrue(fresh.hasResult)

            currentContext = currentContext.copy(appVersion = "2.0.0")
            val staleNow = (ctrl.getStaleness() as QueryResult.Ok).value
            assertTrue(staleNow.isStale)
            assertTrue(staleNow.hasResult)
        } finally {
            am.release()
        }
    }
}
