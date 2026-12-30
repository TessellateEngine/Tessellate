package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.WorldFillCode
import com.nitrous.tessellate.api.WorldgenPassCode
import com.nitrous.tessellate.api.WorldgenWriterCode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.world.BlockRegistry
import com.nitrous.tessellate.worldgen.PassWriteFilters
import com.nitrous.tessellate.worldgen.WorldgenBulkWriter
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File

/**
 * Robolectric verification suite for TDD-035c Lua bridge (`worldgen.*` and `world.fill`),
 * pipeline resolution on `onWorldOpened`, and cleanup on `unloadMod`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd035cLuaWorldgenApiTest {

    private lateinit var context: Context
    private lateinit var modsDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        modsDir = File(WorldSaveManager.getBaseFilesDir(context), ModScanner.MODS_DIR_NAME)
        cleanup()
    }

    @After
    fun tearDown() {
        cleanup()
    }

    private fun cleanup() {
        SettingsManager.resolveSettingsFile(context).delete()
        modsDir.deleteRecursively()
    }

    private fun awaitJob(job: Job?, timeoutMs: Long = 5000L) {
        if (job == null) return
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Expected Job to complete within ${timeoutMs}ms", job.isCompleted)
    }

    @Test
    fun `lua worldgen pass API registers, lists, orders, reports conflicts, and cleans up on unload`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            val perms = ModManifestPermissions(
                capabilities = setOf(
                    ModCapabilities.WORLDGEN_PASS_REGISTER,
                    ModCapabilities.WORLDGEN_ORDER_DECLARE
                ),
                grantedScopes = setOf(
                    ModCapabilities.WORLDGEN_PASS_REGISTER,
                    ModCapabilities.WORLDGEN_ORDER_DECLARE
                )
            )
            val load = engine.luaModRuntime.loadMod(
                modId = "wg_mod",
                luaSource = """
                    local r1 = worldgen.registerPass('{"id":"alpha","stage":"terrain","verb":"create"}')
                    local r2 = worldgen.registerPass('{"id":"beta","stage":"terrain","verb":"modify","after":["wg_mod:alpha"]}')
                    local bad = worldgen.registerPass('{"id":"nope","stage":"terrain","verb":"intercept"}')
                    local list = worldgen.listPasses("terrain")
                    local ord = worldgen.getOrdering("wg_mod:beta")
                    local upd = worldgen.setOrdering("wg_mod:alpha", { before = {"wg_mod:beta"} })
                    local conflicts = worldgen.getCompatConflicts()

                    if not r1.ok or not r2.ok then error("expected ok registrations") end
                    if bad.code ~= ${WorldgenPassCode.INVALID_VERB.code} then error("expected INVALID_VERB got " .. tostring(bad.code)) end
                    if not list.ok or #list.data ~= 2 then error("expected 2 listed passes") end
                    if not ord.ok or ord.data.usesSlotFallback ~= false then error("expected ordering info") end
                    if not upd.ok then error("expected setOrdering ok") end
                    if not conflicts.ok or #conflicts.data ~= 0 then error("expected zero conflicts") end
                """.trimIndent(),
                manifestPermissions = perms
            )
            assertTrue("Expected Lua script to succeed: $load", load.success)

            // Resolve immutable pipeline once on world open
            engine.luaModRuntime.onWorldOpened("test_world_035c")
            val ordered = engine.worldScene.world.worldgenPipeline
                .getOrderedPasses(com.nitrous.tessellate.worldgen.WorldgenStage.TERRAIN)
                .map { it.fullId }
            assertEquals(listOf("wg_mod:alpha", "wg_mod:beta"), ordered)

            // Unloading mod removes its passes
            engine.luaModRuntime.unloadMod("wg_mod")
            val remaining = engine.luaModRuntime.worldgenPipeline.listPasses()
            assertTrue(remaining is com.nitrous.tessellate.api.QueryResult.Ok)
            assertTrue((remaining as com.nitrous.tessellate.api.QueryResult.Ok).value.isEmpty())
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `lua worldgen bulk writer returns bare int codes and respects create vs modify permissions`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            val world = engine.worldScene.world
            val chunk = world.getChunk(0, 0, 0) ?: error("Expected chunk (0,0,0) in world")
            val stone = BlockRegistry.get("tessellate:stone")!!
            val writer = WorldgenBulkWriter()
            writer.beginChunkPass(world, chunk, budgetLimit = 32, filters = PassWriteFilters())
            engine.luaModRuntime.activeWorldgenWriter = writer
            engine.luaModRuntime.activeWorldgenVerbIsModify = false

            val createOnlyPerms = ModManifestPermissions(
                capabilities = setOf(
                    ModCapabilities.WORLDGEN_READ,
                    ModCapabilities.WORLDGEN_WRITE_CREATE
                ),
                grantedScopes = setOf(
                    ModCapabilities.WORLDGEN_READ,
                    ModCapabilities.WORLDGEN_WRITE_CREATE
                )
            )
            val ok = engine.luaModRuntime.loadMod(
                modId = "writer_mod",
                luaSource = """
                    local c1 = worldgen.writeBlock(1, 1, 1, "tessellate:stone")
                    if type(c1) ~= "number" or c1 ~= 0 then error("expected bare 0 got " .. tostring(c1)) end
                    local c2 = worldgen.writeBlocks({2, 3}, {1, 1}, {1, 1}, {"tessellate:stone", "tessellate:stone"})
                    if c2 ~= 0 then error("expected writeBlocks 0 got " .. tostring(c2)) end
                    local c3 = worldgen.writeRegion(4, 1, 1, 5, 1, 1, "tessellate:dirt")
                    if c3 ~= 0 then error("expected writeRegion 0 got " .. tostring(c3)) end
                    local g = worldgen.getBlock(1, 1, 1)
                    if not g.ok or g.data.blockId ~= "tessellate:stone" then error("expected stone from getBlock") end
                    local bad = worldgen.writeBlock(99, 1, 1, "tessellate:stone")
                    if bad ~= ${WorldgenWriterCode.OUT_OF_BOUNDS.code} then error("expected OUT_OF_BOUNDS") end
                """.trimIndent(),
                manifestPermissions = createOnlyPerms
            )
            assertTrue("Expected writer Lua script ok: $ok", ok.success)
            assertEquals(stone.id, chunk.getBlockUnchecked(1, 1, 1).id)
            assertEquals(stone.id, chunk.getBlockUnchecked(2, 1, 1).id)
            assertEquals(stone.id, chunk.getBlockUnchecked(3, 1, 1).id)

            // Flipping to modify verb without worldgen.write.modify returns bare NO_PERMISSION (1)
            engine.luaModRuntime.activeWorldgenVerbIsModify = true
            val denied = engine.luaModRuntime.loadMod(
                modId = "writer_deny_mod",
                luaSource = """
                    local code = worldgen.writeBlock(0, 1, 1, "tessellate:stone")
                    if code ~= ${ApiResultCode.NO_PERMISSION.code} then error("expected NO_PERMISSION got " .. tostring(code)) end
                """.trimIndent(),
                manifestPermissions = createOnlyPerms
            )
            assertTrue("Expected NO_PERMISSION check ok: $denied", denied.success)
            writer.commitChunkPass()
        } finally {
            engine.luaModRuntime.activeWorldgenWriter = null
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `lua world fill enforces world_modify capability and atomic structure protection`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            val world = engine.worldScene.world
            val chunk = world.getChunk(0, 0, 0) ?: error("Expected chunk (0,0,0) in world")
            val air = BlockRegistry.get("tessellate:air")!!
            val stone = BlockRegistry.get("tessellate:stone")!!
            chunk.blocks[(1 shl 8) or (1 shl 4) or 1] = air.id
            chunk.setStructureBlock(1, 1, 1, true)
            chunk.blocks[0] = air.id
            world.resetFillWriteBudget()

            // Missing capability returns NO_PERMISSION code (no partial write)
            val noCap = engine.luaModRuntime.loadMod(
                modId = "fill_nocap",
                luaSource = """
                    local r = world.fill({x0=0,y0=0,z0=0,x1=1,y1=1,z1=1}, "tessellate:stone")
                    if r.code ~= ${ApiResultCode.NO_PERMISSION.code} then error("expected NO_PERMISSION") end
                """.trimIndent(),
                manifestPermissions = ModManifestPermissions()
            )
            assertTrue("Expected no-cap fill test ok: $noCap", noCap.success)

            val fillPerms = ModManifestPermissions(
                capabilities = setOf(ModCapabilities.WORLD_MODIFY),
                grantedScopes = setOf(ModCapabilities.WORLD_MODIFY)
            )
            val fillTest = engine.luaModRuntime.loadMod(
                modId = "fill_ok",
                luaSource = """
                    local r1 = world.fill({x0=0,y0=0,z0=0,x1=1,y1=1,z1=1}, "tessellate:stone", { shape = "box", replaceMode = "replace", force = false })
                    if r1.code ~= ${WorldFillCode.PROTECTED_REGION.code} then error("expected PROTECTED_REGION got " .. tostring(r1.code)) end
                    local r2 = world.fill({x0=0,y0=0,z0=0,x1=1,y1=1,z1=1}, "tessellate:stone", { shape = "box", replaceMode = "replace", force = true })
                    if not r2.ok then error("expected force fill ok got " .. tostring(r2.code)) end
                """.trimIndent(),
                manifestPermissions = fillPerms
            )
            assertTrue("Expected fill test ok: $fillTest", fillTest.success)
            assertEquals(stone.id, chunk.getBlockUnchecked(1, 1, 1).id)
            assertFalse("Force fill should clear structure protection flag", chunk.isStructureBlockUnchecked(1, 1, 1))
        } finally {
            engine.worldScene.destroySession()
        }
    }
}
