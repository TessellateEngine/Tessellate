package com.nitrous.tessellate.worldgen

import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.api.WorldFillCode
import com.nitrous.tessellate.api.WorldgenPassCode
import com.nitrous.tessellate.api.WorldgenWriterCode
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.registry.RegistryBootstrap
import com.nitrous.tessellate.registry.WorldGenPassDefinitionJson
import com.nitrous.tessellate.world.ActiveLightPath
import com.nitrous.tessellate.world.BlockRegistry
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.LightingMode
import com.nitrous.tessellate.world.LightingModeController
import com.nitrous.tessellate.world.TickScheduler
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldFillService
import com.nitrous.tessellate.world.FillRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Pure-JVM verification suite for TDD-035c:
 * - Worldgen capability tiers & session-only consent
 * - Atomic Lasagna pass registration, ID normalization, ordering resolution & per-stage failure isolation
 * - Unified JSON & Lua/Kotlin pass model
 * - Bulk writer budgets, filters, structure protection, rollback atomicity, and structoid visibility gating
 * - Atomic runtime world.fill (box/sphere, replace modes, force override, pre-validation)
 * - LightingModeController asymmetric rolling-window hysteresis & eager visibility gate
 * - TickScheduler gradual lag throttling & honest real-time cooldown semantics
 */
class Tdd035cWorldgenLightingTickTest {

    companion object {
        @JvmStatic
        @BeforeClass
        fun initBlocks() {
            RegistryBootstrap.initialize(
                forceReinitialize = true,
                extraBlockJsons = listOf(
                    """{"id":"tessellate:bedrock","hardness":-1.0,"is_opaque":true,"is_solid":true}"""
                )
            )
        }
    }

    private fun testWorld(chunksX: Int = 2, chunksY: Int = 2, chunksZ: Int = 2): World {
        val world = World(chunksX, chunksY, chunksZ)
        for (cy in 0 until chunksY) {
            for (cz in 0 until chunksZ) {
                for (cx in 0 until chunksX) {
                    if (world.getChunk(cx, cy, cz) == null) {
                        val c = Chunk(cx, cy, cz)
                        c.recalculateEmpty()
                        world.setBlock(cx * 16, cy * 16, cz * 16, BlockRegistry.get("tessellate:air")!!)
                    }
                }
            }
        }
        return world
    }

    @Test
    fun `worldgen capabilities are mapped to correct tiers and session-only flag`() {
        val normalCaps = listOf(
            ModCapabilities.WORLDGEN_PASS_REGISTER,
            ModCapabilities.WORLDGEN_READ,
            ModCapabilities.WORLDGEN_WRITE_CREATE,
            ModCapabilities.WORLDGEN_WRITE_MODIFY,
            ModCapabilities.WORLDGEN_ORDER_DECLARE,
            ModCapabilities.WORLDGEN_BUDGET_EXTENDED,
            ModCapabilities.WORLDGEN_STRUCTOID_BUDGET_EXTENDED
        )
        for (cap in normalCaps) {
            assertTrue("Expected $cap in NORMAL_CAPABILITIES", ModCapabilities.NORMAL_CAPABILITIES.contains(cap))
            assertFalse("Expected $cap not session-only", ModCapabilities.requiresSessionOnlyConsent(listOf(cap)))
        }

        assertTrue(ModCapabilities.LOWER_HUMILIATION_CAPABILITIES.contains(ModCapabilities.WORLDGEN_BUDGET_MAX))
        assertTrue(ModCapabilities.LOWER_HUMILIATION_CAPABILITIES.contains(ModCapabilities.WORLDGEN_STRUCTOID_BUDGET_MAX))
        assertTrue(ModCapabilities.UPPER_HUMILIATION_CAPABILITIES.contains(ModCapabilities.WORLDGEN_PASS_CROSS_MOD))
        assertTrue(ModCapabilities.requiresSessionOnlyConsent(listOf(ModCapabilities.WORLDGEN_PASS_CROSS_MOD)))
    }

    @Test
    fun `pass registration rejects intercept verb and enforces ID length and ownership`() {
        val mgr = WorldgenPipelineManager()

        val intercept = mgr.registerPassFromJson(
            callerModId = "my_mod",
            passJson = """{"id":"bad_pass","stage":"terrain","verb":"intercept"}""",
            hasPassRegisterCap = { true },
            hasOrderDeclareCap = { true }
        )
        assertEquals(WorldgenPassCode.INVALID_VERB.code, intercept.code)

        val badStage = mgr.registerPassFromJson(
            callerModId = "my_mod",
            passJson = """{"id":"bad_stage","stage":"biomes","verb":"modify"}""",
            hasPassRegisterCap = { true },
            hasOrderDeclareCap = { true }
        )
        assertEquals(WorldgenPassCode.INVALID_STAGE.code, badStage.code)

        val wrongOwner = mgr.registerPassFromJson(
            callerModId = "mod_a",
            passJson = """{"id":"mod_b:hijack","stage":"terrain","verb":"modify"}""",
            hasPassRegisterCap = { true },
            hasOrderDeclareCap = { true }
        )
        assertEquals(WorldgenPassCode.OWNER_MISMATCH.code, wrongOwner.code)

        val tooLongLocal = "p".repeat(125)
        val tooLong = mgr.registerPassFromJson(
            callerModId = "mod_a",
            passJson = """{"id":"$tooLongLocal","stage":"terrain","verb":"create"}""",
            hasPassRegisterCap = { true },
            hasOrderDeclareCap = { true }
        )
        assertEquals(WorldgenPassCode.INVALID_PASS_ID.code, tooLong.code)

        val noCap = mgr.registerPassFromJson(
            callerModId = "mod_a",
            passJson = """{"id":"ok_pass","stage":"terrain","verb":"create"}""",
            hasPassRegisterCap = { false },
            hasOrderDeclareCap = { true }
        )
        assertEquals(ApiResultCode.NO_PERMISSION.code, noCap.code)

        val ok = mgr.registerPassFromJson(
            callerModId = "Mod_A",
            passJson = """{"id":"Ore_Pass","stage":"features","verb":"create"}""",
            hasPassRegisterCap = { true },
            hasOrderDeclareCap = { false }
        )
        assertTrue(ok.isOk)

        // Cross-mod removal requires WORLDGEN_PASS_CROSS_MOD
        val crossDenied = mgr.removePass("mod_b", "mod_a:ore_pass", hasCrossModCap = { false })
        assertEquals(WorldgenPassCode.OWNER_MISMATCH.code, crossDenied.code)

        val crossAllowed = mgr.removePass("mod_b", "mod_a:ore_pass", hasCrossModCap = { true })
        assertTrue(crossAllowed.isOk)
    }

    @Test
    fun `ordering resolves before-after with slot fallback and isolates conflict and cycle to affected stage only`() {
        val mgr = WorldgenPipelineManager()

        // TERRAIN: pass_b registered first, pass_a declares before pass_b -> [pass_a, pass_b]
        assertTrue(
            mgr.registerPassFromJson(
                "alpha",
                """{"id":"pass_b","stage":"terrain","verb":"modify"}""",
                { true },
                { true }
            ).isOk
        )
        assertTrue(
            mgr.registerPassFromJson(
                "alpha",
                """{"id":"pass_a","stage":"terrain","verb":"create","before":["alpha:pass_b"]}""",
                { true },
                { true }
            ).isOk
        )
        // pass_c has no constraints -> deterministic registration slot fallback after existing roots
        assertTrue(
            mgr.registerPassFromJson(
                "alpha",
                """{"id":"pass_c","stage":"terrain","verb":"modify"}""",
                { true },
                { true }
            ).isOk
        )

        // FEATURES: direct conflict A <-> B (opposing edges)
        assertTrue(
            mgr.registerPassFromJson(
                "beta",
                """{"id":"x","stage":"features","verb":"modify","before":["beta:y"]}""",
                { true },
                { true }
            ).isOk
        )
        assertTrue(
            mgr.registerPassFromJson(
                "beta",
                """{"id":"y","stage":"features","verb":"modify","before":["beta:x"]}""",
                { true },
                { true }
            ).isOk
        )

        // STRUCTURES: 3-node cycle
        assertTrue(
            mgr.registerPassFromJson(
                "gamma",
                """{"id":"c1","stage":"structures","verb":"modify","after":["gamma:c3"]}""",
                { true },
                { true }
            ).isOk
        )
        assertTrue(
            mgr.registerPassFromJson(
                "gamma",
                """{"id":"c2","stage":"structures","verb":"modify","after":["gamma:c1"]}""",
                { true },
                { true }
            ).isOk
        )
        assertTrue(
            mgr.registerPassFromJson(
                "gamma",
                """{"id":"c3","stage":"structures","verb":"modify","after":["gamma:c2"]}""",
                { true },
                { true }
            ).isOk
        )

        val resolved = mgr.resolveImmutablePipeline()

        // TERRAIN unaffected and respects before ordering
        assertFalse(resolved.isStageFailed(WorldgenStage.TERRAIN))
        val terrainOrder = resolved.getOrderedPasses(WorldgenStage.TERRAIN).map { it.fullId }
        assertTrue(terrainOrder.indexOf("alpha:pass_a") < terrainOrder.indexOf("alpha:pass_b"))
        assertEquals(3, terrainOrder.size)

        // FEATURES fails with ORDERING_CONFLICT
        assertTrue(resolved.isStageFailed(WorldgenStage.FEATURES))
        assertEquals(WorldgenPassCode.ORDERING_CONFLICT, resolved.getStage(WorldgenStage.FEATURES).conflict?.code)
        assertTrue(resolved.getOrderedPasses(WorldgenStage.FEATURES).isEmpty())

        // STRUCTURES fails with ORDERING_CYCLE
        assertTrue(resolved.isStageFailed(WorldgenStage.STRUCTURES))
        assertEquals(WorldgenPassCode.ORDERING_CYCLE, resolved.getStage(WorldgenStage.STRUCTURES).conflict?.code)

        // getCompatConflicts returns both conflicts
        val conflicts = mgr.getCompatConflicts()
        assertTrue(conflicts is QueryResult.Ok)
        assertEquals(2, (conflicts as QueryResult.Ok).value.size)

        // STRUCTOIDS clean & unaffected
        assertFalse(resolved.isStageFailed(WorldgenStage.STRUCTOIDS))
    }

    @Test
    fun `json and data-driven front doors produce identical unified WorldgenPassSpec`() {
        val mgr = WorldgenPipelineManager()
        val jsonRes = mgr.registerPassFromJson(
            callerModId = "oremod",
            passJson = """{"id":"vein","stage":"terrain","verb":"modify","onlyBlocks":["tessellate:stone"],"forceStructures":false}""",
            hasPassRegisterCap = { true },
            hasOrderDeclareCap = { true }
        )
        assertTrue(jsonRes.isOk)

        val fromJsonDef = mgr.fromDataDrivenDefinition(
            def = WorldGenPassDefinitionJson(
                id = "oremod:vein",
                replaceBlockId = "tessellate:stone"
            ),
            stage = WorldgenStage.TERRAIN,
            verb = WorldgenVerb.MODIFY
        )
        assertNotNull(fromJsonDef)
        val listed = (mgr.listPasses(WorldgenStage.TERRAIN) as QueryResult.Ok).value.single()
        assertEquals(fromJsonDef!!.fullId, listed.id)
        assertEquals(fromJsonDef.ownerModId, listed.ownerModId)
        assertEquals(fromJsonDef.stage, listed.stage)
        assertEquals(fromJsonDef.verb, listed.verb)
        assertEquals(fromJsonDef.filters.onlyBlocks, listed.onlyBlocks)
        assertEquals(fromJsonDef.filters.forceStructures, listed.forceStructures)
    }

    @Test
    fun `bulk writer enforces budgets, skips without charging budget, respects filters and protection, and rolls back atomically`() {
        val world = testWorld(1, 1, 1)
        val chunk = world.getChunk(0, 0, 0)!!
        val stone = BlockRegistry.get("tessellate:stone")!!
        val dirt = BlockRegistry.get("tessellate:dirt")!!
        val sand = BlockRegistry.get("tessellate:sand")!!

        // Verify tier budget constants match TDD-035c
        assertEquals(4096, WorldgenBulkWriter.resolveBudgetLimit(isStructoid = false, hasExtended = false, hasMax = false))
        assertEquals(32767, WorldgenBulkWriter.resolveBudgetLimit(isStructoid = false, hasExtended = true, hasMax = false))
        assertEquals(65536, WorldgenBulkWriter.resolveBudgetLimit(isStructoid = false, hasExtended = false, hasMax = true))
        assertEquals(16384, WorldgenBulkWriter.resolveBudgetLimit(isStructoid = true, hasExtended = false, hasMax = false))
        assertEquals(65536, WorldgenBulkWriter.resolveBudgetLimit(isStructoid = true, hasExtended = true, hasMax = false))
        assertEquals(131072, WorldgenBulkWriter.resolveBudgetLimit(isStructoid = true, hasExtended = false, hasMax = true))

        // Seed chunk with stone at (0,0,0), dirt at (1,0,0), and structure stone at (2,0,0)
        chunk.blocks[0] = stone.id
        chunk.blocks[1] = dirt.id
        chunk.blocks[2] = stone.id
        chunk.setStructureBlock(2, 0, 0, true)

        val writer = WorldgenBulkWriter()
        writer.beginChunkPass(
            world = world,
            chunk = chunk,
            budgetLimit = 1,
            filters = PassWriteFilters(onlyBlocks = setOf("tessellate:stone"), forceStructures = false)
        )
        assertFalse("Chunk must stay hidden during pass", chunk.isGenerationCompleteAndVisible)

        // Skipped writes must NOT consume budget
        assertEquals(WorldgenWriterCode.OUT_OF_BOUNDS.code, writer.writeBlock(99L, 0L, 0L, sand.id.toShort()))
        assertEquals(WorldgenWriterCode.INVALID_BLOCK.code, writer.writeBlock(0L, 0L, 0L, (-5).toShort()))
        assertEquals(WorldgenWriterCode.EXCLUDED_BLOCK.code, writer.writeBlock(1L, 0L, 0L, sand.id.toShort()))
        assertEquals(WorldgenWriterCode.PROTECTED_BLOCK.code, writer.writeBlock(2L, 0L, 0L, sand.id.toShort()))
        assertEquals(0, writer.committedWrites)

        // First valid write commits and consumes the single budget unit
        assertEquals(WorldgenBulkWriter.CODE_OK, writer.writeBlock(0L, 0L, 0L, sand.id.toShort()))
        assertEquals(1, writer.committedWrites)
        assertEquals(sand.id, chunk.blocks[0])

        // Next valid write hits BUDGET_EXCEEDED
        chunk.blocks[3] = stone.id
        assertEquals(WorldgenWriterCode.BUDGET_EXCEEDED.code, writer.writeBlock(3L, 0L, 0L, sand.id.toShort()))

        // Rollback atomically restores block 0 back to stone
        writer.rollbackPass()
        assertEquals(stone.id, chunk.blocks[0])
        assertEquals(0, writer.committedWrites)
        assertTrue(chunk.isStructureBlockUnchecked(2, 0, 0))

        // Primitive writeBlocks batch + commit
        writer.beginChunkPass(
            world = world,
            chunk = chunk,
            budgetLimit = 10,
            filters = PassWriteFilters(exceptBlocks = setOf("tessellate:dirt"), forceStructures = true)
        )
        val batchCode = writer.writeBlocks(
            xs = intArrayOf(0, 1, 2),
            ys = intArrayOf(0, 0, 0),
            zs = intArrayOf(0, 0, 0),
            blockIds = shortArrayOf(sand.id.toShort(), sand.id.toShort(), sand.id.toShort())
        )
        // (1,0,0) was dirt -> excluded, (0,0,0) & (2,0,0) written
        assertEquals(WorldgenWriterCode.EXCLUDED_BLOCK.code, batchCode)
        assertEquals(sand.id, chunk.blocks[0])
        assertEquals(dirt.id, chunk.blocks[1])
        assertEquals(sand.id, chunk.blocks[2])
        assertEquals(2, writer.committedWrites)
        writer.commitChunkPass()
    }

    @Test
    fun `structoid pass keeps multichunk region hidden until atomic commit`() {
        val world = testWorld(2, 1, 1)
        val c0 = world.getChunk(0, 0, 0)!!
        val c1 = world.getChunk(1, 0, 0)!!
        val stone = BlockRegistry.get("tessellate:stone")!!

        val writer = WorldgenBulkWriter()
        writer.beginStructoidPass(
            world = world,
            minChunkX = 0,
            maxChunkX = 1,
            minChunkY = 0,
            maxChunkY = 0,
            minChunkZ = 0,
            maxChunkZ = 0,
            budgetLimit = WorldgenBulkWriter.BASELINE_STRUCTOID_BUDGET,
            filters = PassWriteFilters(),
            regionChunks = listOf(c0, c1)
        )
        assertFalse(c0.isGenerationCompleteAndVisible)
        assertFalse(c1.isGenerationCompleteAndVisible)

        assertEquals(WorldgenBulkWriter.CODE_OK, writer.writeBlock(15L, 4L, 4L, stone.id.toShort()))
        assertEquals(WorldgenBulkWriter.CODE_OK, writer.writeBlock(16L, 4L, 4L, stone.id.toShort()))
        assertFalse(c0.isGenerationCompleteAndVisible)
        assertFalse(c1.isGenerationCompleteAndVisible)

        writer.commitStructoidPass()
        assertTrue(c0.isGenerationCompleteAndVisible)
        assertTrue(c1.isGenerationCompleteAndVisible)
        assertEquals(stone.id, c0.getBlockUnchecked(15, 4, 4).id)
        assertEquals(stone.id, c1.getBlockUnchecked(0, 4, 4).id)
    }

    @Test
    fun `world fill validates atomically before writing and handles shapes, replace modes, and force override`() {
        val world = testWorld(2, 2, 2)
        val chunk = world.getChunk(0, 0, 0)!!
        val air = BlockRegistry.get("tessellate:air")!!
        val stone = BlockRegistry.get("tessellate:stone")!!
        val dirt = BlockRegistry.get("tessellate:dirt")!!
        val bedrock = BlockRegistry.get("tessellate:bedrock")!!

        // Clear small test region
        val clear = WorldFillService.fill(world, FillRegion(0, 0, 0, 4, 4, 4), "tessellate:air", force = true)
        assertTrue(clear.isOk)

        // Validation failures return proper WorldFillCode
        assertEquals(
            WorldFillCode.INVALID_BLOCK.code,
            WorldFillService.fill(world, FillRegion(0, 0, 0, 1, 1, 1), "tessellate:nonexistent").code
        )
        assertEquals(
            WorldFillCode.INVALID_SHAPE.code,
            WorldFillService.fill(world, FillRegion(0, 0, 0, 1, 1, 1), "tessellate:stone", shapeRaw = "pyramid").code
        )
        assertEquals(
            WorldFillCode.INVALID_REPLACE.code,
            WorldFillService.fill(world, FillRegion(0, 0, 0, 1, 1, 1), "tessellate:stone", replaceModeRaw = "nuke").code
        )
        assertEquals(
            WorldFillCode.TOO_LARGE.code,
            WorldFillService.fill(world, FillRegion(0, 0, 0, 100, 30, 100), "tessellate:stone").code
        )
        assertEquals(
            WorldFillCode.OUT_OF_BOUNDS.code,
            WorldFillService.fill(world, FillRegion(0, -1, 0, 1, 2, 1), "tessellate:stone").code
        )

        // Protected block rejects ENTIRE fill with zero partial writes when force = false
        world.resetFillWriteBudget()
        chunk.blocks[(2 shl 8) or (2 shl 4) or 2] = bedrock.id
        val rejected = WorldFillService.fill(world, FillRegion(0, 0, 0, 3, 3, 3), "tessellate:stone", force = false)
        assertEquals(WorldFillCode.PROTECTED_REGION.code, rejected.code)
        assertEquals("No block should be modified on atomic rejection", air.id, chunk.getBlockUnchecked(0, 0, 0).id)

        // Budget exceeded rejects atomically before any write
        world.fillWriteBudgetLimit = 4
        world.resetFillWriteBudget()
        val overBudget = WorldFillService.fill(world, FillRegion(0, 0, 0, 2, 2, 2), "tessellate:stone", force = true)
        assertEquals(WorldFillCode.BUDGET_EXCEEDED.code, overBudget.code)
        assertEquals(air.id, chunk.getBlockUnchecked(0, 0, 0).id)

        // Force overrides protected block
        world.fillWriteBudgetLimit = WorldFillService.DEFAULT_TICK_WRITE_BUDGET
        world.resetFillWriteBudget()
        val forced = WorldFillService.fill(world, FillRegion(0, 0, 0, 2, 2, 2), "tessellate:stone", force = true)
        assertTrue(forced.isOk)
        assertEquals(stone.id, chunk.getBlockUnchecked(2, 2, 2).id)

        // replaceOnly replaces only matching blocks
        val onlyAir = WorldFillService.fill(
            world,
            FillRegion(0, 0, 0, 3, 3, 3),
            "tessellate:dirt",
            replaceModeRaw = "replaceOnly",
            replaceFilter = "tessellate:air"
        )
        assertTrue(onlyAir.isOk)
        assertEquals(stone.id, chunk.getBlockUnchecked(0, 0, 0).id)
        assertEquals(dirt.id, chunk.getBlockUnchecked(3, 3, 3).id)

        // sphere shape skips outer box corners
        val sphereRegion = FillRegion(0, 0, 0, 4, 4, 4)
        assertTrue(WorldFillService.fill(world, sphereRegion, "tessellate:air", force = true).isOk)
        assertTrue(WorldFillService.fill(world, sphereRegion, "tessellate:stone", shapeRaw = "sphere").isOk)
        assertEquals(stone.id, chunk.getBlockUnchecked(2, 2, 2).id)
        assertEquals(air.id, chunk.getBlockUnchecked(0, 0, 0).id)
    }

    @Test
    fun `lighting mode controller uses asymmetric hysteresis and honors calibration and force mode`() {
        val ctrl = LightingModeController(
            mode = LightingMode.NORMAL,
            thresholdMicros = 1000L,
            enterFallbackTicks = 3,
            exitFallbackTicks = 10
        )
        assertEquals(ActiveLightPath.EAGER, ctrl.activePath)

        // Single spike does NOT flip
        assertEquals(ActiveLightPath.EAGER, ctrl.recordTickCostMicros(5000L))
        assertEquals(ActiveLightPath.EAGER, ctrl.recordTickCostMicros(500L))

        // 3 consecutive over-threshold ticks flip EAGER -> LAZYPROP
        ctrl.recordTickCostMicros(2000L)
        ctrl.recordTickCostMicros(2000L)
        assertEquals(ActiveLightPath.LAZYPROP, ctrl.recordTickCostMicros(2000L))

        // 9 under-threshold ticks do NOT recover yet
        repeat(9) {
            assertEquals(ActiveLightPath.LAZYPROP, ctrl.recordTickCostMicros(200L))
        }
        // 10th consecutive under-threshold tick recovers LAZYPROP -> EAGER
        assertEquals(ActiveLightPath.EAGER, ctrl.recordTickCostMicros(200L))

        // Device calibration hook updates threshold
        ctrl.calibrateThresholdMicros(5000L)
        assertTrue(ctrl.isDeviceCalibrated)
        assertEquals(5000L, ctrl.thresholdMicros)

        // FORCE_LAZYPROP always picks Lazyprop
        ctrl.mode = LightingMode.FORCE_LAZYPROP
        assertEquals(ActiveLightPath.LAZYPROP, ctrl.recordTickCostMicros(10L))

        // Eager worldgen lighting releases chunk visibility gate after completion
        val world = testWorld(1, 1, 1)
        val chunk = world.getChunk(0, 0, 0)!!
        chunk.isGenerationCompleteAndVisible = false
        world.lightEngine.runEagerWorldgenLighting(chunk, world)
        assertTrue(chunk.isGenerationCompleteAndVisible)
        assertFalse(chunk.needsLightUpdate)
    }

    @Test
    fun `tick scheduler throttles gradually to 10 TPS floor and reports honest real-time cooldown duration`() {
        val scheduler = TickScheduler(
            targetTps = 20,
            minTps = 10,
            stepTps = 2,
            overBudgetThresholdMicros = 35_000L,
            enterThrottleTicks = 3,
            exitThrottleTicks = 10
        )
        assertEquals(20, scheduler.currentTps)
        assertEquals(1.0, scheduler.realSecondsForTicks(20), 1e-6)

        // Single spike does not throttle
        scheduler.recordTickCostMicros(60_000L)
        scheduler.recordTickCostMicros(10_000L)
        assertEquals(20, scheduler.currentTps)

        // Sustained overload steps gradually down to 10 TPS floor (never below 10)
        repeat(30) {
            scheduler.recordTickCostMicros(60_000L)
        }
        assertEquals(10, scheduler.currentTps)
        assertTrue(scheduler.isThrottled)
        // 20-tick cooldown at 10 TPS honestly takes 2.0 real seconds
        assertEquals(2.0, scheduler.realSecondsForTicks(20), 1e-6)

        // At 10 TPS, 0.2s real time runs exactly 2 simulation ticks
        assertEquals(2, scheduler.consumeTicks(0.20f))

        // Recovery takes sustained under-budget ticks (10 ticks per +2 TPS step)
        repeat(9) { scheduler.recordTickCostMicros(5_000L) }
        assertEquals(10, scheduler.currentTps)
        scheduler.recordTickCostMicros(5_000L)
        assertEquals(12, scheduler.currentTps)
    }
}
