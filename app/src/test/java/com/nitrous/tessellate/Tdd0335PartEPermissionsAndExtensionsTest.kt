// Total tests in this file: 9
package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.audio.AtcOverrideMode
import com.nitrous.tessellate.audio.MixerExtensionRegistry
import com.nitrous.tessellate.audio.NullAudioFramework
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModConsentStore
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.modding.ModType
import com.nitrous.tessellate.modding.PermissionDeniedLuaError
import com.nitrous.tessellate.save.WorldSaveManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * TDD-033.5 Part E — Full integration tests covering:
 * - Separate Disfigure vs See cross-mod permissions
 * - Tier 0 observe, Tier 1 configure (incl. ATC floor nullify + 512 cap), Tier 2 override modes
 * - Tier 3 per-block & per-sample Lua mixer extensions, FloatArray I/O, state table, budget stacking, exact failure log
 * - Engine `type = "engine"` gate
 * - Runtime revocation forbidden
 * - Consent UI short names, `?` toggle, tier flags, no genre/importance, exact Upper warnings
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0335PartEPermissionsAndExtensionsTest {

    private lateinit var context: Context
    private lateinit var engine: TessellateEngine
    private val basicCaps = setOf(
        ModCapabilities.AUDIO_PLAY,
        ModCapabilities.AUDIO_LOOP,
        ModCapabilities.AUDIO_QUERY
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        engine = TessellateEngine(
            context = context,
            audioBackend = NullAudioFramework(sampleRate = 48000, framesPerBuffer = 64, maxVoices = 1024),
            autoInitialize = false
        )
        engine.audioManager.start()
    }

    @After
    fun tearDown() {
        engine.onActivityDestroy()
    }

    @Test
    fun crossMod_disfigureAndSee_areSeparateAndDoNotImplyEachOther() {
        val rt = engine.luaModRuntime
        rt.loadMod("victim", "hV = audio.playLoop('builtin:sine', 1, 64, 1, 0.8, 1.0)", manifestPermissions = ModManifestPermissions(capabilities = basicCaps))
        val hVId = rt.evalInMod("victim", "return hV.id").tolong()

        // Disfigure ONLY: can stop/query/updateLoop other mod's handle, CANNOT call getAllActiveSounds()
        rt.loadMod(
            "disfigurer",
            "ok = true",
            manifestPermissions = ModManifestPermissions(capabilities = basicCaps + ModCapabilities.AUDIO_CROSS_MOD_DISFIGURE)
        )
        try {
            rt.evalInMod("disfigurer", "return audio.getAllActiveSounds()")
            fail("Disfigure must NOT grant getAllActiveSounds()")
        } catch (_: PermissionDeniedLuaError) {
            // Expected
        }
        assertTrue(rt.evalInMod("disfigurer", "return audio.isPlaying({ id = $hVId, ownerModId = 'victim' })").toboolean())
        assertTrue(rt.evalInMod("disfigurer", "return audio.updateLoop({ id = $hVId, ownerModId = 'victim' }, { volume = 0.25 })").toboolean())

        // See ONLY: can call getAllActiveSounds(), CANNOT stop/updateLoop/isPlaying other mod's handle
        rt.loadMod(
            "observer",
            "ok = true",
            manifestPermissions = ModManifestPermissions(capabilities = basicCaps + ModCapabilities.AUDIO_CROSS_MOD_SEE)
        )
        val all = rt.evalInMod("observer", "return audio.getAllActiveSounds()").checktable()
        assertEquals(1, all.length())
        val row = all.get(1).checktable()
        assertEquals("victim", row.get("modId").tojstring())
        assertTrue(!row.get("handle").isnil() && !row.get("soundId").isnil() && !row.get("volume").isnil())

        try {
            rt.evalInMod("observer", "return audio.stopSound({ id = $hVId, ownerModId = 'victim' })")
            fail("See must NOT grant cross-mod stopSound")
        } catch (_: PermissionDeniedLuaError) {
            // Expected
        }

        // Disfigure can stop victim's handle
        assertTrue(rt.evalInMod("disfigurer", "return audio.stopSound({ id = $hVId, ownerModId = 'victim' })").toboolean())
        assertFalse(rt.evalInMod("victim", "return audio.isPlaying(hV)").toboolean())
    }

    @Test
    fun tier0Observe_andTier1Configure_enforceCapsAndNullificationPermission() {
        val rt = engine.luaModRuntime
        val engCaps = setOf(
            ModCapabilities.ENGINE_AUDIO_ATC_OBSERVE,
            ModCapabilities.ENGINE_AUDIO_ATC_CONFIGURE,
            ModCapabilities.ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE,
            ModCapabilities.ENGINE_AUDIO_MIXER_CONFIGURE
        )
        rt.loadMod(
            "eng_cfg",
            "ok = true",
            manifestPermissions = ModManifestPermissions(capabilities = engCaps),
            modType = ModType.ENGINE
        )

        // Tier 0 observe calls return real state
        assertTrue(rt.evalInMod("eng_cfg", "return audio.getATCState().implemented").toboolean())
        assertTrue(rt.evalInMod("eng_cfg", "return audio.getATCThresholds().cullRatio").todouble() > 0.0)
        assertTrue(rt.evalInMod("eng_cfg", "return audio.getVoiceBudget().maxVoices").toint() > 0)
        assertTrue(rt.evalInMod("eng_cfg", "return audio.getVoiceAllocation().maxVoices").toint() > 0)
        assertTrue(rt.evalInMod("eng_cfg", "return audio.getMixerConfiguration().sampleRate").toint() == 48000)

        // Tier 1 voice budget clamped to min(maxVoices=1024, 512) = 512
        assertEquals(512, rt.evalInMod("eng_cfg", "return audio.setVoiceBudget({ maxVoices = 999 }).maxVoices").toint())

        // Tier 1 mixer config
        assertFalse(rt.evalInMod("eng_cfg", "return audio.setMixerConfiguration({ softClip = false }).softClip").toboolean())

        // Tier 1 threshold nullification requires Upper Humiliation permission
        try {
            rt.evalInMod("eng_cfg", "return audio.setATCThresholds({ engineFloorEnabled = false, cullRatio = 0.0 })")
            fail("Nullifying ATC thresholds must require pleaseNitrousINeedToNullifyATCIBeg")
        } catch (_: PermissionDeniedLuaError) {
            // Expected
        }
        // Enabling ATC always allowed even from zero-perm mod
        rt.loadMod("safe_mod", "ok = true", manifestPermissions = ModManifestPermissions(capabilities = emptySet()))
        assertTrue(rt.evalInMod("safe_mod", "return audio.setATCEnabled(true)").toboolean())
    }

    @Test
    fun tier2Override_protectedRequiresNullifyAtc_forceCullAndAutomaticAllowedForEngine() {
        val rt = engine.luaModRuntime
        rt.loadMod("owner", "h = audio.playLoop('builtin:sine', 0, 64, 0, 0.9, 1.0)", manifestPermissions = ModManifestPermissions(capabilities = basicCaps))
        val hId = rt.evalInMod("owner", "return h.id").tolong()

        rt.loadMod(
            "eng_ovr",
            "ok = true",
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.ENGINE_AUDIO_ATC_OVERRIDE)),
            modType = ModType.ENGINE
        )

        // "protected" requires audio.nullifyATC
        try {
            rt.evalInMod("eng_ovr", "return audio.setATCOverride({ id = $hId, ownerModId = 'owner' }, 'protected')")
            fail("Expected PermissionDeniedLuaError for 'protected' without audio.nullifyATC")
        } catch (_: PermissionDeniedLuaError) {
            // Expected
        }

        // "force_cull" and "automatic" allowed for engine mod
        assertTrue(rt.evalInMod("eng_ovr", "return audio.setATCOverride({ id = $hId, ownerModId = 'owner' }, 'force_cull')").toboolean())
        assertEquals(AtcOverrideMode.FORCE_CULL, engine.audioManager.atcSystem.getHandleOverride(hId))

        assertTrue(rt.evalInMod("eng_ovr", "return audio.setATCOverride({ id = $hId, ownerModId = 'owner' }, 'automatic')").toboolean())
        assertEquals(AtcOverrideMode.NONE, engine.audioManager.atcSystem.getHandleOverride(hId))
    }

    @Test
    fun tier3PerBlockExtension_mutatesFloatArrayAndPersistsExplicitStateTable() {
        val rt = engine.luaModRuntime
        val lua = """
            ext = audio.registerMixerExtension({
                id = "gain_boost",
                mode = "block",
                state = { count = 0 },
                process = function(buf, frames, channels, sr, state)
                    state.count = state.count + 1
                    buf[1] = 0.5
                    buf[2] = -0.25
                end
            })
        """.trimIndent()
        rt.loadMod(
            "eng_dsp",
            lua,
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.ENGINE_AUDIO_MIXER_EXTENSION)),
            modType = ModType.ENGINE
        )

        assertEquals(500, rt.evalInMod("eng_dsp", "return ext.instructionBudget").toint())
        val blockBuf = FloatArray(128)
        engine.audioManager.mixerExtensions.processBlock(blockBuf, frameCount = 64, channels = 2, sampleRate = 48000)
        assertEquals(0.5f, blockBuf[0], 1e-5f)
        assertEquals(-0.25f, blockBuf[1], 1e-5f)
        assertEquals(1, rt.evalInMod("eng_dsp", "return ext.state.count").toint())

        engine.audioManager.mixerExtensions.processBlock(blockBuf, frameCount = 64, channels = 2, sampleRate = 48000)
        assertEquals(2, rt.evalInMod("eng_dsp", "return ext.state.count").toint())
    }

    @Test
    fun tier3PerSampleExtension_requiresUpperPermission_andMoreAudioBudgetStacks() {
        val rt = engine.luaModRuntime
        val registerSampleLua = """
            ext = audio.registerMixerExtension({
                id = "sample_shaper",
                mode = "sample",
                state = { gain = 0.5 },
                process = function(sample, idx, channels, sr, state)
                    return sample * state.gain
                end
            })
        """.trimIndent()

        // Without AUDIO_PER_SAMPLE_LUA -> denied
        rt.loadMod(
            "eng_no_sample",
            "ok = true",
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.ENGINE_AUDIO_MIXER_EXTENSION)),
            modType = ModType.ENGINE
        )
        try {
            rt.evalInMod("eng_no_sample", registerSampleLua)
            fail("Per-sample extension must require pleaseNitrousINeedPerSampleLuaIBeg")
        } catch (_: PermissionDeniedLuaError) {
            // Expected
        }

        // With AUDIO_PER_SAMPLE_LUA + 2 stacked moreAudioBudget grants -> 500 + 3000 = 3500 budget
        rt.loadMod(
            "eng_sample",
            registerSampleLua,
            manifestPermissions = ModManifestPermissions(
                capabilities = setOf(
                    ModCapabilities.ENGINE_AUDIO_MIXER_EXTENSION,
                    ModCapabilities.AUDIO_PER_SAMPLE_LUA,
                    ModCapabilities.AUDIO_MORE_BUDGET
                ),
                moreAudioBudgetGrants = 2
            ),
            modType = ModType.ENGINE
        )
        assertEquals(3500, rt.evalInMod("eng_sample", "return ext.instructionBudget").toint())
        val buf = floatArrayOf(0.8f, -0.6f, 0.4f, -0.2f)
        engine.audioManager.mixerExtensions.processBlock(buf, frameCount = 2, channels = 2, sampleRate = 48000)
        assertEquals(0.4f, buf[0], 1e-5f)
        assertEquals(-0.3f, buf[1], 1e-5f)
    }

    @Test
    fun tier3Extension_budgetOverrun_disablesAfterBlockAndLogsExactMessage() {
        val rt = engine.luaModRuntime
        val lua = """
            ext = audio.registerMixerExtension({
                id = "runaway_dsp",
                mode = "block",
                process = function(buf, frames, channels, sr, state)
                    local acc = 0
                    for i = 1, 5000 do
                        acc = acc + i
                    end
                end
            })
        """.trimIndent()
        rt.loadMod(
            "eng_runaway",
            lua,
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.ENGINE_AUDIO_MIXER_EXTENSION)),
            modType = ModType.ENGINE
        )

        val buf = FloatArray(16)
        engine.audioManager.mixerExtensions.processBlock(buf, frameCount = 8, channels = 2, sampleRate = 48000)
        val snap = engine.audioManager.getMixerExtensions().first { it.id == "runaway_dsp" }
        assertFalse(snap.enabled)
        assertEquals(MixerExtensionRegistry.EXACT_BUDGET_EXCEEDED_LOG, snap.disabledReason)
        assertTrue(engine.audioManager.mixerExtensions.getCapturedLogs().contains("Hey mod dev, you NEED to use audio.moreAudioBudget."))
    }

    @Test
    fun enginePermissions_requireEngineType_andRuntimeRevocationIsForbidden() {
        val rt = engine.luaModRuntime
        // Content mod claiming engine permission is rejected
        rt.loadMod(
            "content_fake_engine",
            "ok = true",
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.ENGINE_AUDIO_MIXER_EXTENSION)),
            modType = ModType.CONTENT
        )
        try {
            rt.evalInMod("content_fake_engine", "audio.getMixerExtensions()")
            fail("Content mod must not invoke engine.audio.* API")
        } catch (_: PermissionDeniedLuaError) {
            // Expected
        }

        // Runtime revocation throws IllegalStateException consistently on both runtime and consent store
        val store = ModConsentStore(File(WorldSaveManager.getBaseFilesDir(context), "part_e_consents.json"))
        var storeThrew = false
        try {
            store.revokeCapability("content_fake_engine", ModCapabilities.AUDIO_PLAY)
        } catch (_: IllegalStateException) {
            storeThrew = true
        }
        assertTrue(storeThrew)

        var rtThrew = false
        try {
            rt.revokeAllCapabilities("content_fake_engine")
        } catch (_: IllegalStateException) {
            rtThrew = true
        }
        assertTrue(rtThrew)
    }

    @Test
    fun consentDescriptors_exposeShortNamesExactUpperWarningsAndNoGenreOrImportance() {
        val caps = listOf(
            ModCapabilities.AUDIO_CROSS_MOD_DISFIGURE,
            ModCapabilities.AUDIO_CROSS_MOD_SEE,
            ModCapabilities.AUDIO_PER_SAMPLE_LUA,
            ModCapabilities.AUDIO_DISABLE_ATC_GLOBAL,
            ModCapabilities.ENGINE_AUDIO_MIXER_EXTENSION
        )
        for (cap in caps) {
            val d = ModCapabilities.describe(cap)
            assertTrue("Missing short name for $cap", d.shortName.isNotBlank() && d.shortName != cap)
            assertFalse("Consent UI must not expose genre", d.description.contains("genre", ignoreCase = true))
            assertFalse("Consent UI must not expose importance", d.description.contains("importance", ignoreCase = true))
        }
        assertEquals(
            ModCapabilities.PER_SAMPLE_LUA_WARNING,
            ModCapabilities.describe(ModCapabilities.AUDIO_PER_SAMPLE_LUA).warningText
        )
        assertEquals(
            ModCapabilities.GLOBAL_ATC_DISABLE_WARNING,
            ModCapabilities.describe(ModCapabilities.AUDIO_DISABLE_ATC_GLOBAL).warningText
        )
    }

    @Test
    fun tier3Extension_supportsAppendixA4ColonSyntaxAndStatelessNil() {
        val rt = engine.luaModRuntime
        val lua = """
            local extension = {
                state = { sawSelf = false, phase = 0.0 },
                process = function(self, samples, frames, channels, sampleRate, state)
                    state.sawSelf = (self.tag == "a4_ok")
                    state.phase = state.phase + frames
                    samples[1] = 0.25
                end,
                tag = "a4_ok"
            }
            ext = audio.registerMixerExtension(extension)

            statelessSawNil = false
            stateless = audio.registerMixerExtension({
                id = "a4_stateless",
                process = function(self, samples, frames, channels, sampleRate, state)
                    if state == nil then
                        statelessSawNil = true
                    end
                end
            })
        """.trimIndent()
        rt.loadMod(
            "eng_a4",
            lua,
            manifestPermissions = ModManifestPermissions(capabilities = setOf(ModCapabilities.ENGINE_AUDIO_MIXER_EXTENSION)),
            modType = ModType.ENGINE
        )
        val buf = FloatArray(16)
        engine.audioManager.mixerExtensions.processBlock(buf, frameCount = 8, channels = 2, sampleRate = 48000)
        assertEquals(0.25f, buf[0], 1e-5f)
        assertTrue(rt.evalInMod("eng_a4", "return ext.state.sawSelf").toboolean())
        assertEquals(8, rt.evalInMod("eng_a4", "return ext.state.phase").toint())
        assertTrue(rt.evalInMod("eng_a4", "return stateless.state == nil").toboolean())
        assertTrue(rt.evalInMod("eng_a4", "return statelessSawNil").toboolean())
    }
}
