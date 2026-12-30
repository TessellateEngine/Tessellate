package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.simd.SimdDispatcher
import com.nitrous.tessellate.simd.SimdNativeBridge
import com.nitrous.tessellate.simd.SimdPath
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
import java.nio.ByteBuffer

/**
 * Robolectric verification suite for TDD-035.4 Android/Lua/UI integration:
 * - Both `simd.getCapability()` and `game.getCapabilities().simd` expose `{ compiledIn, deviceSupports, deferred, available }`
 * - Deferred kernel reports `deferred=true, available=false` even when compiledIn+deviceSupports are true
 * - Experiments UI shows distinct "SIMD Deferred" toast for deferred kernels
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0354AndroidIntegrationTest {

    private lateinit var context: Context
    private lateinit var modsDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        modsDir = File(WorldSaveManager.getBaseFilesDir(context), "mods")
        SimdDispatcher.resetStateForTest()
        SettingsManager.resolveSettingsFile(context).delete()
    }

    @After
    fun tearDown() {
        SimdDispatcher.resetStateForTest()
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
    fun `lua capability APIs and experiments UI distinguish deferred SIMD kernels`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            SimdDispatcher.nativeBridge = object : SimdNativeBridge {
                override fun isCompiledIn(path: SimdPath): Boolean = true
                override fun deviceSupports(path: SimdPath): Boolean = true
                override fun buildChunkVisibilityMask(b: ByteBuffer, l: ByteBuffer, o: ByteBuffer, n: Int): Boolean = false
                override fun computeDirectSkylightColumns(b: ByteBuffer, l: ByteBuffer, o: ByteBuffer): Boolean = false
                override fun softClipAudioBuffer(s: ByteBuffer, n: Int): Boolean = false
                override fun testFrustumBatch(
                    p: ByteBuffer, minX: ByteBuffer, minY: ByteBuffer, minZ: ByteBuffer,
                    maxX: ByteBuffer, maxY: ByteBuffer, maxZ: ByteBuffer, count: Int, out: ByteBuffer
                ): Boolean = false
            }

            val res = engine.luaModRuntime.loadMod(
                modId = "simd_audit_mod",
                luaSource = """
                    local c = simd.getCapability("batched_terrain_noise")
                    if not c.ok then error("expected ok") end
                    if c.data.compiledIn ~= true or c.data.deviceSupports ~= true then error("expected compiled/supported true") end
                    if c.data.deferred ~= true then error("expected deferred=true") end
                    if c.data.available ~= false then error("expected available=false for deferred kernel") end

                    local gc = game.getCapabilities()
                    if not gc.ok then error("game.getCapabilities failed") end
                    local gnoise = gc.data.simd["batched_terrain_noise"]
                    if not gnoise or gnoise.deferred ~= true or gnoise.available ~= false then
                        error("game.getCapabilities must expose deferred=true and available=false")
                    end
                    local gmesh = gc.data.simd["meshing_visibility_masks"]
                    if not gmesh or gmesh.deferred ~= false or gmesh.available ~= true then
                        error("game.getCapabilities must expose deferred=false and available=true for active kernel")
                    end
                """.trimIndent(),
                manifestPermissions = ModManifestPermissions(
                    capabilities = setOf(ModCapabilities.GAME_CAPABILITIES_READ),
                    grantedScopes = setOf(ModCapabilities.GAME_CAPABILITIES_READ)
                )
            )
            assertTrue("Expected Lua capability check ok: $res", res.success)

            val toast = engine.uiRenderer.settingsScreen.resolveSimdLockReason(SimdPath.BATCHED_TERRAIN_NOISE.settingId)
            assertEquals("SIMD Deferred", toast?.title)
            assertFalse(SimdDispatcher.isPathEnabled(SimdPath.BATCHED_TERRAIN_NOISE))
        } finally {
            engine.worldScene.destroySession()
        }
    }
}
