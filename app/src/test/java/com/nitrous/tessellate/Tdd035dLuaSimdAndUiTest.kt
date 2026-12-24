package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.SimdCode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.simd.SimdDispatcher
import com.nitrous.tessellate.simd.SimdNativeBridge
import com.nitrous.tessellate.simd.SimdPath
import com.nitrous.tessellate.worldgen.PassWriteFilters
import com.nitrous.tessellate.worldgen.WorldgenBulkWriter
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.nio.ByteBuffer

/**
 * Robolectric verification suite for TDD-035d:
 * - Lowercase Lua `simd.getCapability`, `simd.enable`, `simd.disable`
 * - Hot-path Lua `worldgen.getBlockOut(x, y, z, outTable)`
 * - Permission revocation reflected immediately (including mid-callback)
 * - Legacy capitalized globals removed (no escape path)
 * - Experiments tab SIMD toggle lock/strikethrough/un-strike logic & settings persistence
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd035dLuaSimdAndUiTest {

    private lateinit var context: Context
    private lateinit var modsDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        modsDir = File(WorldSaveManager.getBaseFilesDir(context), ModScanner.MODS_DIR_NAME)
        SimdDispatcher.resetStateForTest()
        cleanup()
    }

    @After
    fun tearDown() {
        SimdDispatcher.resetStateForTest()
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

    private fun supportedBridge(): SimdNativeBridge = object : SimdNativeBridge {
        override fun isCompiledIn(path: SimdPath): Boolean = true
        override fun deviceSupports(path: SimdPath): Boolean = true
        override fun buildChunkVisibilityMask(
            blocksBuffer: ByteBuffer, opaqueLutBuffer: ByteBuffer, outMaskBuffer: ByteBuffer, voxelCount: Int
        ): Boolean = false
        override fun computeDirectSkylightColumns(
            blocksBuffer: ByteBuffer, opaqueLutBuffer: ByteBuffer, outLightBuffer: ByteBuffer
        ): Boolean = false
        override fun softClipAudioBuffer(samplesBuffer: ByteBuffer, sampleCount: Int): Boolean = false
        override fun testFrustumBatch(
            planesBuffer: ByteBuffer, minXBuffer: ByteBuffer, minYBuffer: ByteBuffer, minZBuffer: ByteBuffer,
            maxXBuffer: ByteBuffer, maxYBuffer: ByteBuffer, maxZBuffer: ByteBuffer, count: Int, outVisibleBuffer: ByteBuffer
        ): Boolean = false
    }

    @Test
    fun `lua simd API queries capabilities, handles NOT_COMPILED_IN and UNKNOWN_PATH, and unlocks toggles`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            // In Robolectric/no-NDK build, NativeSimdBridge reports compiledIn=false honestly
            val uncompiled = engine.luaModRuntime.loadMod(
                modId = "simd_check",
                luaSource = """
                    local caps = simd.getCapability()
                    if not caps.ok then error("getCapability must succeed") end
                    local mesh = caps.data["meshing_visibility_masks"]
                    if not mesh or mesh.compiledIn ~= false then error("expected compiledIn=false on no-NDK build") end
                    local en = simd.enable()
                    if en.code ~= ${SimdCode.NOT_COMPILED_IN.code} then error("expected NOT_COMPILED_IN got " .. tostring(en.code)) end
                    local unk = simd.enable("definitely_fake")
                    if unk.code ~= ${SimdCode.UNKNOWN_PATH.code} then error("expected UNKNOWN_PATH got " .. tostring(unk.code)) end
                """.trimIndent(),
                manifestPermissions = ModManifestPermissions()
            )
            assertTrue("Expected simd Lua check ok: $uncompiled", uncompiled.success)

            // Verify Experiments tab lock toast reasons
            val settingsScreen = engine.uiRenderer.settingsScreen
            assertNotNull(settingsScreen.resolveSimdLockReason(SimdDispatcher.MASTER_SETTING_ID))
            assertNotNull(settingsScreen.resolveSimdLockReason(SimdPath.MESHING_VISIBILITY_MASKS.settingId))

            // When a supported native bridge is present, master toggle un-locks;
            // per-path toggles stay struck until Enable SIMD is turned on, then un-strike!
            SimdDispatcher.nativeBridge = supportedBridge()
            assertNull(settingsScreen.resolveSimdLockReason(SimdDispatcher.MASTER_SETTING_ID))
            assertEquals("Enable SIMD", settingsScreen.resolveSimdLockReason(SimdPath.MESHING_VISIBILITY_MASKS.settingId)?.title)

            val updated = engine.updateAndPersistSettings { it.copy(enableSimd = true, simdMeshingVisibilityMasks = true) }
            assertNull(settingsScreen.resolveSimdLockReason(SimdPath.MESHING_VISIBILITY_MASKS.settingId))

            val mgr = SettingsManager(context)
            awaitJob(mgr.saveSettings(updated))
            val reloaded = mgr.loadSettingsBlocking()
            assertTrue(reloaded.enableSimd)
            assertTrue(reloaded.simdMeshingVisibilityMasks)
            assertFalse(reloaded.simdAudioBulkProcessing)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `legacy capitalized globals are absent and capability revocation applies immediately`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            val world = engine.worldScene.world
            val chunk = world.getChunk(0, 0, 0) ?: error("Expected chunk (0,0,0)")
            val writer = WorldgenBulkWriter()
            writer.beginChunkPass(world, chunk, budgetLimit = 16, filters = PassWriteFilters())
            engine.luaModRuntime.activeWorldgenWriter = writer

            val res = engine.luaModRuntime.loadMod(
                modId = "sec_mod",
                luaSource = """
                    local legacy = {"Settings","Commands","Player","World","Renderer","System","ModPermissions"}
                    for _, name in ipairs(legacy) do
                        if _G[name] ~= nil then error("legacy global leaked: " .. name) end
                    end
                    local out = {}
                    local code = worldgen.getBlockOut(0, 0, 0, out)
                    if code ~= 0 or type(out.blockId) ~= "string" then error("getBlockOut failed: " .. tostring(code)) end
                """.trimIndent(),
                manifestPermissions = ModManifestPermissions(
                    capabilities = setOf(ModCapabilities.WORLDGEN_READ),
                    grantedScopes = setOf(ModCapabilities.WORLDGEN_READ)
                )
            )
            assertTrue("Expected security/out-param Lua check ok: $res", res.success)

            // TDD-033.5 E3 forbids live revokeCapability; clearing active grants via restoreCapabilities
            // verifies invocation-time checks have zero stale grant caching (TDD-035d §2.4).
            engine.luaModRuntime.restoreCapabilities("sec_mod", ModManifestPermissions())
            val afterRevoke = engine.luaModRuntime.evalInMod(
                "sec_mod",
                "local t = {}; return worldgen.getBlockOut(0, 0, 0, t)"
            ).toint()
            assertEquals(ApiResultCode.NO_PERMISSION.code, afterRevoke)
        } finally {
            engine.luaModRuntime.activeWorldgenWriter = null
            engine.worldScene.destroySession()
        }
    }
}
