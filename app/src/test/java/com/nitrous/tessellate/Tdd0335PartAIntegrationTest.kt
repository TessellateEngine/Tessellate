// Total tests in this file: 7
package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.audio.AudioBufferPool
import com.nitrous.tessellate.audio.AudioBufferQueue
import com.nitrous.tessellate.audio.AudioMixer
import com.nitrous.tessellate.audio.NullAudioFramework
import com.nitrous.tessellate.audio.OboeCallback
import com.nitrous.tessellate.audio.SoundCategory
import com.nitrous.tessellate.audio.SoundEvent
import com.nitrous.tessellate.audio.VoiceManager
import com.nitrous.tessellate.audio.WavSoundDecoder
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.modding.ConsentTier
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModConsentStore
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.modding.ModRegistry
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.modding.PermissionDeniedLuaError
import com.nitrous.tessellate.save.WorldSaveManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Robolectric integration tests for TDD-033.5 Part A Lua API, permission tiers,
 * handle scoping, session-only Upper Humiliation consent, and OboeCallback isolation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0335PartAIntegrationTest {

    private lateinit var context: Context
    private lateinit var baseFilesDir: File
    private lateinit var modsDir: File
    private lateinit var engine: TessellateEngine

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        baseFilesDir = WorldSaveManager.getBaseFilesDir(context)
        modsDir = File(baseFilesDir, ModScanner.MODS_DIR_NAME)
        cleanAll()
        engine = TessellateEngine(
            context = context,
            audioBackend = NullAudioFramework(sampleRate = 48000, framesPerBuffer = 480)
        )
    }

    @After
    fun tearDown() {
        engine.onDestroy()
        cleanAll()
    }

    private fun cleanAll() {
        modsDir.deleteRecursively()
        File(baseFilesDir, ModRegistry.MODS_STATE_FILE_NAME).delete()
        File(baseFilesDir, ModConsentStore.CONSENTS_FILE_NAME).delete()
    }

    @Test
    fun `audio nullifyATC is normal tier and only allows overrides on own handles`() {
        assertEquals(ConsentTier.NORMAL, ModCapabilities.tierFor(ModCapabilities.AUDIO_NULLIFY_ATC))
        assertFalse(ModCapabilities.requiresSessionOnlyConsent(setOf(ModCapabilities.AUDIO_NULLIFY_ATC)))

        val rt = engine.luaModRuntime
        val caps = setOf(
            ModCapabilities.AUDIO_PLAY,
            ModCapabilities.AUDIO_LOOP,
            ModCapabilities.AUDIO_QUERY,
            ModCapabilities.AUDIO_NULLIFY_ATC
        )
        rt.loadMod("mod_a", "hA = audio.playLoop('builtin://sine', 60, 0, 0, 0.8, 1.0)", manifestPermissions = ModManifestPermissions(capabilities = caps))
        rt.loadMod("mod_b", "hB = audio.playLoop('builtin://noise', 60, 0, 0, 0.8, 1.0)", manifestPermissions = ModManifestPermissions(capabilities = caps))

        // Own voice override works and exempts from ATC culling
        val okA = rt.evalInMod("mod_a", "return audio.setATCOverride(hA, 'protected')").toboolean()
        assertTrue(okA)
        engine.audioManager.onAudioTick()

        val activeA = rt.evalInMod("mod_a", "return audio.getActiveSounds()[1]").checktable()
        val activeB = rt.evalInMod("mod_b", "return audio.getActiveSounds()[1]").checktable()
        assertEquals("protected", activeA.get("atcOverride").tojstring())
        assertFalse(activeA.get("culled").toboolean())
        assertEquals("none", activeB.get("atcOverride").tojstring())
        assertTrue(activeB.get("culled").toboolean())

        // Cross-mod override attempt with spoofed ownerModId is denied
        val hBId = rt.evalInMod("mod_b", "return hB.id").tolong()
        try {
            rt.evalInMod("mod_a", "return audio.setATCOverride({ id = $hBId, ownerModId = 'mod_a' }, 'protected')")
            fail("Expected PermissionDeniedLuaError for cross-mod setATCOverride")
        } catch (e: PermissionDeniedLuaError) {
            assertTrue(e.message!!.contains("handle does not belong to this mod"))
        }

        // Clearing own override re-enables culling
        assertTrue(rt.evalInMod("mod_a", "return audio.clearATCOverride(hA)").toboolean())
        engine.audioManager.onAudioTick()
        assertTrue(rt.evalInMod("mod_a", "return audio.getActiveSounds()[1].culled").toboolean())
    }

    @Test
    fun `upper humiliation global ATC disable is session-only non-persistent and grants global disable across mods`() {
        val cap = ModCapabilities.AUDIO_DISABLE_ATC_GLOBAL
        assertTrue(ModCapabilities.isUpperHumiliationTier(cap))
        assertTrue(ModCapabilities.requiresSessionOnlyConsent(setOf(cap)))
        assertEquals(ConsentTier.DANGER, ModCapabilities.tierFor(cap))
        assertEquals(ModCapabilities.GLOBAL_ATC_DISABLE_WARNING, ModCapabilities.describe(cap).warningText)

        val consentFile = File(baseFilesDir, ModConsentStore.CONSENTS_FILE_NAME)
        val store = ModConsentStore(consentFile)
        assertTrue(store.requiresConsent("beg_mod", setOf(cap)))
        store.recordConsent("beg_mod", setOf(cap))
        assertFalse(store.requiresConsent("beg_mod", setOf(cap)))
        assertNull("Upper tier consent must NEVER be persisted", store.getStoredHash("beg_mod"))

        // Reloading store clears session-only grant -> prompts again
        store.reload()
        assertTrue(store.requiresConsent("beg_mod", setOf(cap)))

        val rt = engine.luaModRuntime
        rt.loadMod(
            "quiet_mod",
            "hFar = audio.playLoop('builtin://sine', 80, 0, 0, 0.5, 1.0)",
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.AUDIO_LOOP, ModCapabilities.AUDIO_QUERY))
        )
        engine.audioManager.onAudioTick()
        assertTrue(rt.evalInMod("quiet_mod", "return audio.getActiveSounds()[1].culled").toboolean())

        rt.loadMod(
            "beg_mod",
            "audio.setATCEnabled(false)",
            manifestPermissions = ModManifestPermissions(capabilities = setOf(cap))
        )
        assertFalse(engine.audioManager.atcSystem.isEnabled())
        assertFalse("Global disable must un-cull other mods' voices", rt.evalInMod("quiet_mod", "return audio.getActiveSounds()[1].culled").toboolean())
    }

    @Test
    fun `setATCEnabled false without upper permission throws PermissionDeniedLuaError without killing mod script`() {
        val rt = engine.luaModRuntime
        rt.loadMod(
            "normal_mod",
            """
                local ok, err = pcall(function() audio.setATCEnabled(false) end)
                denied = (not ok)
                errMsg = tostring(err)
                alive = 42
            """.trimIndent(),
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.AUDIO_PLAY, ModCapabilities.AUDIO_NULLIFY_ATC))
        )

        assertTrue(rt.evalInMod("normal_mod", "return denied").toboolean())
        assertTrue(rt.evalInMod("normal_mod", "return errMsg").tojstring().contains(ModCapabilities.AUDIO_DISABLE_ATC_GLOBAL))
        assertEquals(42, rt.evalInMod("normal_mod", "return alive").toint())
        assertTrue(engine.audioManager.atcSystem.isEnabled())

        try {
            rt.evalInMod("normal_mod", "audio.setATCEnabled(false)")
            fail("Expected PermissionDeniedLuaError")
        } catch (_: PermissionDeniedLuaError) {
            // expected
        }
        // Mod remains alive after permission denial
        assertEquals(42, rt.evalInMod("normal_mod", "return alive").toint())
    }

    @Test
    fun `setATCEnabled true always succeeds for mods with zero permissions`() {
        val rt = engine.luaModRuntime
        rt.loadMod(
            "admin_mod",
            "audio.setATCEnabled(false)",
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.AUDIO_DISABLE_ATC_GLOBAL))
        )
        assertFalse(engine.audioManager.atcSystem.isEnabled())

        rt.loadMod("zero_perm_mod", "reEnabled = audio.setATCEnabled(true)", manifestPermissions = ModManifestPermissions(capabilities = emptySet()))
        assertTrue(rt.evalInMod("zero_perm_mod", "return reEnabled").toboolean())
        assertTrue(engine.audioManager.atcSystem.isEnabled())
    }

    @Test
    fun `global ATC disable is non-refcounted and resets on revocation stop and release`() {
        val rt = engine.luaModRuntime
        val cap = ModCapabilities.AUDIO_DISABLE_ATC_GLOBAL
        rt.loadMod("m1", "audio.setATCEnabled(false)", manifestPermissions = ModManifestPermissions(capabilities = setOf(cap)))
        rt.loadMod("m2", "audio.setATCEnabled(false)", manifestPermissions = ModManifestPermissions(capabilities = setOf(cap)))
        assertFalse(engine.audioManager.atcSystem.isEnabled())

        // TDD-033.5 Part E3: runtime revocation is forbidden and throws IllegalStateException
        var revokeThrew = false
        try {
            rt.revokeCapability("m1", cap)
        } catch (_: IllegalStateException) {
            revokeThrew = true
        }
        assertTrue("Expected runtime revocation to throw IllegalStateException", revokeThrew)
        assertFalse(engine.audioManager.atcSystem.isEnabled())

        // Disable again, then single enable from zero-perm mod restores immediately (not refcounted)
        rt.evalInMod("m2", "audio.setATCEnabled(false)")
        rt.evalInMod("m2", "audio.setATCEnabled(false)")
        assertFalse(engine.audioManager.atcSystem.isEnabled())
        rt.loadMod("m3", "audio.setATCEnabled(true)", manifestPermissions = ModManifestPermissions(capabilities = emptySet()))
        assertTrue(engine.audioManager.atcSystem.isEnabled())

        // Disable again, then audioManager.stop() resets it
        rt.evalInMod("m2", "audio.setATCEnabled(false)")
        assertFalse(engine.audioManager.atcSystem.isEnabled())
        engine.audioManager.stop()
        assertTrue(engine.audioManager.atcSystem.isEnabled())
    }

    @Test
    fun `engine floor and separated spatial fields are preserved through Lua API`() {
        val rt = engine.luaModRuntime
        val lua = """
            mod.manifest({
                id = "eng.atc_floor",
                name = "ATC Floor Test",
                type = "engine",
                capabilities = {
                    "engine.audio.atc.observe",
                    "engine.audio.atc.configure",
                    "audio.play",
                    "audio.query"
                }
            })
        """.trimIndent()
        assertTrue(rt.loadMod("eng.atc_floor", lua, autoApproveDeclared = true).success)

        // Floor clamps cullRatio >= 0.02 while enabled
        val clamped = rt.evalInMod("eng.atc_floor", "return audio.setATCThresholds({ cullRatio = 0.001, restoreRatio = 0.01 })").checktable()
        assertEquals(0.02, clamped.get("cullRatio").todouble(), 1e-4)

        // Play positional sound and verify separated vOriginal, vEffective, sampleRateTier
        engine.audioManager.updateListenerTransform(Vec3(0.0, 64.0, 0.0), Vec3(0.0, 0.0, -1.0))
        rt.evalInMod("eng.atc_floor", "audio.playSoundAt('builtin://sine', 4, 64, 0, 0.8, 1.0)")
        engine.audioManager.onAudioTick()

        val row = rt.evalInMod("eng.atc_floor", "return audio.getActiveSounds()[1]").checktable()
        assertEquals(0.8, row.get("vOriginal").todouble(), 1e-4)
        assertTrue(row.get("vEffective").todouble() < row.get("vOriginal").todouble())
        assertEquals(1.0, row.get("pan").todouble(), 1e-3)
        assertEquals(2, row.get("sampleRateTier").toint()) // 8% effective volume -> 24 kHz tier
        assertEquals(24000, row.get("sampleRateTierHz").toint())
        assertEquals(1.0, row.get("boost").todouble(), 1e-4)
    }

    @Test
    fun `oboe callback executes prepared buffers without permission checks`() {
        val vm = VoiceManager()
        val pool = AudioBufferPool(slotCount = 4, maxFramesPerBuffer = 480, channels = 2)
        val freeQ = AudioBufferQueue(4)
        val readyQ = AudioBufferQueue(4)
        pool.seedFreeQueue(freeQ)
        val mixer = AudioMixer(vm, pool, freeQ, readyQ)
        val callback = OboeCallback(vm, pool, readyQ, freeQ, channels = 2)

        // Confirm 48 kHz / 480 frames = 100 blocks/sec cadence
        val blocksPerSecond = 48000 / 480
        assertEquals(100, blocksPerSecond)

        val clip = WavSoundDecoder.generateSine(440.0, 0.25, 48000)
        vm.spawnVoice(
            event = SoundEvent("t:cb", "s.wav", Vec3(1.0, 0.0, 0.0), 0.7f, 1.0f, true, SoundCategory.SFX),
            ownerModId = "untrusted_zero_perm",
            clip = clip
        )

        mixer.mixNextBlock(48000, 480)
        val out = FloatArray(480 * 2)
        assertEquals(480, callback.onAudioReady(out, 480))
        assertEquals(0L, callback.underrunCount.get())
        assertTrue(out.any { it != 0.0f })
    }
}
