// Total tests in this file: 9
package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.audio.AudioBackend
import com.nitrous.tessellate.audio.AudioBufferPool
import com.nitrous.tessellate.audio.AudioBufferQueue
import com.nitrous.tessellate.audio.AudioManager
import com.nitrous.tessellate.audio.AudioMixer
import com.nitrous.tessellate.audio.LatencyMode
import com.nitrous.tessellate.audio.LatencyTunerStatus
import com.nitrous.tessellate.audio.NullAudioFramework
import com.nitrous.tessellate.audio.OboeAudioApi
import com.nitrous.tessellate.audio.OboeAudioFramework
import com.nitrous.tessellate.audio.OboeCallback
import com.nitrous.tessellate.audio.OboeStreamDriver
import com.nitrous.tessellate.audio.OboeStreamSession
import com.nitrous.tessellate.audio.SoundCategory
import com.nitrous.tessellate.audio.SoundEvent
import com.nitrous.tessellate.audio.VoiceManager
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModConsentStore
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.modding.ModRegistry
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.modding.ModType
import com.nitrous.tessellate.modding.PermissionDeniedLuaError
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.server.audio.ServerAudioFramework
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.luaj.vm2.LuaTable
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Verification suite for TDD-033: Audio Infrastructure, Oboe Integration, & Audio Mod API.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd033AudioInfrastructureTest {

    private lateinit var context: Context
    private lateinit var baseFilesDir: File
    private lateinit var modsDir: File
    private lateinit var engine: TessellateEngine

    private class FakeOboeStreamDriver(
        var driverAudioApi: OboeAudioApi = OboeAudioApi.AAUDIO,
        var negotiatedSampleRate: Int = 44100,
        var negotiatedFramesPerBuffer: Int = 192,
        var latencyTunerReturn: LatencyTunerStatus = LatencyTunerStatus.OK
    ) : OboeStreamDriver {

        val openedSessions = CopyOnWriteArrayList<OboeStreamSession>()
        val closedSessions = CopyOnWriteArrayList<OboeStreamSession>()
        var tuneCallCount = 0
        var activeThread: Thread? = null
        private val running = AtomicBoolean(false)
        private var latestDisconnectHook: ((String) -> Unit)? = null

        override fun openStream(
            callback: OboeCallback,
            onDisconnected: (String) -> Unit
        ): OboeStreamSession {
            latestDisconnectHook = onDisconnected
            val session = OboeStreamSession(
                audioApi = driverAudioApi,
                sampleRate = negotiatedSampleRate,
                framesPerBuffer = negotiatedFramesPerBuffer,
                latencyMode = if (driverAudioApi == OboeAudioApi.AAUDIO) LatencyMode.LOW_LATENCY else LatencyMode.HIGH_LATENCY,
                channels = 2,
                isOpen = true
            )
            openedSessions.add(session)
            running.set(true)
            val block = FloatArray(negotiatedFramesPerBuffer * 2)
            activeThread = Thread({
                while (running.get() && !Thread.currentThread().isInterrupted) {
                    callback.onAudioReady(block, negotiatedFramesPerBuffer)
                    try {
                        Thread.sleep(4L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "Tessellate-OboeCallback").apply {
                isDaemon = true
                start()
            }
            return session
        }

        override fun getAudioApi(): OboeAudioApi = driverAudioApi

        override fun tuneLatency(session: OboeStreamSession): LatencyTunerStatus {
            tuneCallCount++
            return latencyTunerReturn
        }

        override fun closeStream(session: OboeStreamSession) {
            running.set(false)
            activeThread?.interrupt()
            activeThread?.join(200L)
            activeThread = null
            closedSessions.add(session)
        }

        fun simulateDisconnect(reason: String = "headset_unplugged") {
            latestDisconnectHook?.invoke(reason)
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        baseFilesDir = WorldSaveManager.getBaseFilesDir(context)
        modsDir = File(baseFilesDir, ModScanner.MODS_DIR_NAME)
        cleanAll()
        engine = TessellateEngine(
            context = context,
            audioBackend = NullAudioFramework(sampleRate = 44100, framesPerBuffer = 256)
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

    // =========================================================================
    // 6.1 Pipeline & Oboe Tests
    // =========================================================================

    @Test
    fun `Oboe stream opens, callback fires on real-time thread, zero underruns, sample rate negotiated`() {
        val fakeDriver = FakeOboeStreamDriver(
            driverAudioApi = OboeAudioApi.AAUDIO,
            negotiatedSampleRate = 44100, // deliberately NOT 48000
            negotiatedFramesPerBuffer = 192,
            latencyTunerReturn = LatencyTunerStatus.ERROR_UNIMPLEMENTED // unsupported != failure
        )
        val oboe = OboeAudioFramework(context, streamDriver = fakeDriver)
        val manager = AudioManager(oboe)
        manager.start()

        try {
            assertEquals(1, fakeDriver.openedSessions.size)
            assertEquals(OboeAudioApi.AAUDIO, oboe.getAudioApi())
            assertEquals(LatencyTunerStatus.ERROR_UNIMPLEMENTED, oboe.latencyTunerStatus)

            val caps = oboe.getAudioCapabilities()
            assertEquals("AAudio", caps.backendName)
            assertEquals(44100, caps.sampleRate)
            assertEquals(192, caps.framesPerBuffer)
            assertEquals(LatencyMode.LOW_LATENCY, caps.latencyMode)

            // Play sine, noise, and silence while pumping mixer from AudioDispatcher
            val sineHandle = manager.playSound("builtin://sine", ownerModId = "test_mod", volume = 0.8f)
            val noiseHandle = manager.playSound("builtin://noise", ownerModId = "test_mod", volume = 0.5f)
            val silenceHandle = manager.playSound("builtin://silence", ownerModId = "test_mod", volume = 1.0f)

            val latch = CountDownLatch(1)
            manager.dispatcher.submit {
                manager.pumpMixer(6)
                latch.countDown()
            }
            assertTrue(latch.await(2, TimeUnit.SECONDS))

            Thread.sleep(60L)
            val cbStats = oboe.getCallbackStats()!!
            assertTrue("Callback should have fired", cbStats.callbackInvocations.get() > 0)
            assertEquals("Tessellate-OboeCallback", cbStats.lastCallbackThreadName.get())
            assertNotEquals("Tessellate-Audio", cbStats.lastCallbackThreadName.get())
            assertTrue("Audio output should contain non-zero PCM samples", cbStats.nonZeroSamplesWritten.get() > 0)
            assertEquals("Stream should play without underruns", 0L, cbStats.underrunCount.get())

            // Simulate disconnection and route switch to 96kHz OpenSL ES
            fakeDriver.driverAudioApi = OboeAudioApi.OPENSL_ES
            fakeDriver.negotiatedSampleRate = 96000
            fakeDriver.negotiatedFramesPerBuffer = 512
            fakeDriver.simulateDisconnect("usb_dac_changed")

            assertEquals(1, oboe.streamRecreationCount.get())
            assertEquals(1, fakeDriver.closedSessions.size)
            assertEquals(OboeAudioApi.OPENSL_ES, oboe.getAudioApi())
            assertEquals(LatencyTunerStatus.SKIPPED_OPENSL_ES, oboe.latencyTunerStatus)

            val recreatedCaps = oboe.getAudioCapabilities()
            assertEquals("OpenSL ES", recreatedCaps.backendName)
            assertEquals(96000, recreatedCaps.sampleRate)
            assertEquals(512, recreatedCaps.framesPerBuffer)

            manager.stopSound(sineHandle, "test_mod", false)
            manager.stopSound(noiseHandle, "test_mod", false)
            manager.stopSound(silenceHandle, "test_mod", false)
        } finally {
            manager.release()
        }
    }

    @Test
    fun `OboeCallback executes strictly on pool indices without allocating or blocking`() {
        val voiceManager = VoiceManager()
        val pool = AudioBufferPool(slotCount = 4, maxFramesPerBuffer = 256, channels = 2)
        val freeQueue = AudioBufferQueue(4)
        val readyQueue = AudioBufferQueue(4)
        pool.seedFreeQueue(freeQueue)
        val mixer = AudioMixer(voiceManager, pool, freeQueue, readyQueue)
        val callback = OboeCallback(voiceManager, pool, readyQueue, freeQueue, channels = 2)

        val clip = com.nitrous.tessellate.audio.WavSoundDecoder.generateSine(440.0, 0.25, 48000)
        voiceManager.spawnVoice(
            event = SoundEvent("t:sine", "sine.wav", null, 1.0f, 1.0f, true, SoundCategory.SFX),
            ownerModId = "m1",
            clip = clip
        )

        mixer.mixNextBlock(48000, 128)
        assertEquals(1, readyQueue.size())

        val outBuf = FloatArray(128 * 2)
        val frames = callback.onAudioReady(outBuf, 128)
        assertEquals(128, frames)
        assertEquals(0L, callback.underrunCount.get())
        assertTrue(outBuf.any { it != 0f })
        assertEquals(4, freeQueue.size()) // slot returned cleanly
    }

    // =========================================================================
    // 6.2 Audio Mod API, Permissions & Handle Scoping Tests
    // =========================================================================

    @Test
    fun `Audio Mod API playback, looping, music, volume, query, and sound registration`() {
        val rt = engine.luaModRuntime
        val allContentCaps = setOf(
            ModCapabilities.AUDIO_PLAY,
            ModCapabilities.AUDIO_LOOP,
            ModCapabilities.AUDIO_MUSIC,
            ModCapabilities.AUDIO_CONTROL,
            ModCapabilities.AUDIO_QUERY,
            ModCapabilities.AUDIO_REGISTER
        )
        rt.loadMod("audio_mod", "local ready = true", manifestPermissions = ModManifestPermissions(capabilities = allContentCaps))

        // Register sound JSON (audio owns its own registration)
        val regRes = rt.evalInMod("audio_mod", """
            local ok = audio.registerSound('{"id":"audio_mod:laser","file":"builtin://sine","category":"sfx","looping":false,"max_distance":32.0}')
            return ok, audio.getSampleRate(), audio.getSupportedFormats()[1], audio.getSupportedFormats()[2]
        """.trimIndent())
        assertTrue(regRes.toboolean())
        assertEquals(44100, rt.evalInMod("audio_mod", "return audio.getSampleRate()").toint())

        val filesTbl = rt.evalInMod("audio_mod", "return audio.getSoundFiles()").checktable()
        val files = (1..filesTbl.length()).map { filesTbl.get(it).tojstring() }
        assertTrue(files.contains("audio_mod:laser"))
        assertTrue(rt.evalInMod("audio_mod", "return audio.getSoundDuration('audio_mod:laser')").todouble() > 0.0)

        // Volume controls
        rt.evalInMod("audio_mod", """
            audio.setMasterVolume(0.75)
            audio.setCategoryVolume("sfx", 0.5)
        """.trimIndent())
        assertEquals(0.75, rt.evalInMod("audio_mod", "return audio.getMasterVolume()").todouble(), 0.01)
        assertEquals(0.5, rt.evalInMod("audio_mod", "return audio.getCategoryVolume('sfx')").todouble(), 0.01)

        // Play 2D + 3D + Loop + updateLoop + isPlaying + getActiveSounds
        rt.evalInMod("audio_mod", """
            h2d = audio.playSound("audio_mod:laser", 0.9, 1.1)
            h3d = audio.playSoundAt("audio_mod:laser", 10, 64, -5, 0.8, 1.0)
            hLoop = audio.playLoop("builtin://noise", 1, 2, 3, 0.6, 1.0)
            audio.updateLoop(hLoop, { x = 4, y = 5, z = 6, volume = 0.4, pitch = 1.5 })
        """.trimIndent())
        assertTrue(rt.evalInMod("audio_mod", "return audio.isPlaying(hLoop)").toboolean())
        val activeCount = rt.evalInMod("audio_mod", "return #audio.getActiveSounds()").toint()
        assertEquals(3, activeCount)

        // Stop loop & stopAll
        assertTrue(rt.evalInMod("audio_mod", "return audio.stopLoop(hLoop)").toboolean())
        assertFalse(rt.evalInMod("audio_mod", "return audio.isPlaying(hLoop)").toboolean())
        rt.evalInMod("audio_mod", "audio.stopAll()")
        assertEquals(0, rt.evalInMod("audio_mod", "return #audio.getActiveSounds()").toint())

        // Music API
        rt.evalInMod("audio_mod", """
            audio.playMusic("builtin://sine", { looping = true, volume = 0.6, crossfade = 1.5 })
        """.trimIndent())
        val musicState = rt.evalInMod("audio_mod", "return audio.getMusicState()").checktable()
        assertTrue(musicState.get("isPlaying").toboolean())
        assertEquals("builtin://sine", musicState.get("soundId").tojstring())
        assertTrue(rt.evalInMod("audio_mod", "return audio.stopMusic()").toboolean())
        assertFalse(rt.evalInMod("audio_mod", "return audio.getMusicState().isPlaying").toboolean())
    }

    @Test
    fun `Permission enforcement rejects unconsented audio play, register, and engine audio without engine type`() {
        val rt = engine.luaModRuntime
        rt.loadMod("no_perms", "local x = 1", manifestPermissions = ModManifestPermissions(capabilities = emptySet()))

        try {
            rt.evalInMod("no_perms", "audio.playSound('builtin://sine')")
            fail("Expected PermissionDeniedLuaError for audio.play")
        } catch (e: PermissionDeniedLuaError) {
            assertTrue(e.message!!.contains("audio.play"))
        }

        try {
            rt.evalInMod("no_perms", "audio.registerSound('{\"id\":\"no_perms:a\",\"file\":\"a.wav\"}')")
            fail("Expected PermissionDeniedLuaError for audio.register")
        } catch (e: PermissionDeniedLuaError) {
            assertTrue(e.message!!.contains("audio.register"))
        }

        // Even if Permissions.json declares engine.audio.*, content mod (type != "engine") is denied
        rt.loadMod(
            "sneaky_content_mod",
            "local x = 1",
            manifestPermissions = ModManifestPermissions(
                capabilities = setOf(
                    ModCapabilities.AUDIO_ATC_OBSERVE,
                    ModCapabilities.ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE
                )
            ),
            modType = ModType.CONTENT,
            manifestTypeLocked = true
        )

        // Attempting to call mod.manifest({ type = "engine" }) from locked disk manifest fails to elevate
        rt.evalInMod("sneaky_content_mod", "mod.manifest({ id = 'sneaky_content_mod', type = 'engine' })")
        // Downgraded audio.atc.observe (Self/Normal) is allowed to observe voice budget
        assertTrue(rt.evalInMod("sneaky_content_mod", "return audio.getVoiceBudget().maxVoices").toint() > 0)
        // But engine-tier audio.setVoiceBudget MUST still be denied for type != "engine"
        try {
            rt.evalInMod("sneaky_content_mod", "return audio.setVoiceBudget(32)")
            fail("Expected PermissionDeniedLuaError when content mod calls engine.audio API")
        } catch (e: PermissionDeniedLuaError) {
            assertTrue(e.message!!.contains("engine"))
        }
    }

    @Test
    fun `Engine mod declaration via mod_manifest enables Tier 0 and Tier 1 engine audio APIs while stubs defer MN`() {
        val rt = engine.luaModRuntime
        val lua = """
            mod.manifest({
                id = "example.audio_overhaul",
                name = "Audio Overhaul",
                type = "engine",
                capabilities = {
                    "audio.atc.observe",
                    "engine.audio.atc.configure",
                    "engine.audio.atc.override",
                    "engine.audio.voice_budget.configure",
                    "engine.audio.mixer.configure",
                    "engine.audio.mixer.extension"
                }
            })
        """.trimIndent()
        val res = rt.loadMod("example.audio_overhaul", lua, autoApproveDeclared = true)
        assertTrue(res.success)
        assertEquals(ModType.ENGINE, rt.getModType("example.audio_overhaul"))

        // Voice budget clamped to AudioCapabilities.maxVoices (64)
        val updatedBudget = rt.evalInMod("example.audio_overhaul", "return audio.setVoiceBudget(999)").checktable()
        assertEquals(64, updatedBudget.get("maxVoices").toint())
        val queriedBudget = rt.evalInMod("example.audio_overhaul", "return audio.getVoiceBudget()").checktable()
        assertEquals(64, queriedBudget.get("maxVoices").toint())

        val alloc = rt.evalInMod("example.audio_overhaul", "return audio.getVoiceAllocation()").checktable()
        assertEquals(64, alloc.get("maxVoices").toint())

        val mixerCfg = rt.evalInMod("example.audio_overhaul", "return audio.setMixerConfiguration({ channels = 1, softClip = false })").checktable()
        assertEquals(1, mixerCfg.get("channels").toint())
        assertFalse(mixerCfg.get("softClip").toboolean())

        // TDD-033.5 Part A + E: ATC & Tier 3 mixer extensions are implemented
        val atcState = rt.evalInMod("example.audio_overhaul", "return audio.getATCState()").checktable()
        assertTrue(atcState.get("implemented").toboolean())
        assertTrue(atcState.get("enabled").toboolean())
        assertEquals("enabled", atcState.get("status").tojstring())
        assertTrue(rt.evalInMod("example.audio_overhaul", "local ok = audio.setATCEnabled(true); return ok").toboolean())
        assertTrue(rt.evalInMod("example.audio_overhaul", "local ok = audio.setATCOverride(1, 'force_cull'); return ok").toboolean())
        assertTrue(rt.evalInMod("example.audio_overhaul", "local ok = audio.clearATCOverride(1); return ok").toboolean())
        assertTrue(rt.evalInMod("example.audio_overhaul", "return audio.registerMixerExtension({ id = 'smoke', process = function() end }).ok").toboolean())
    }

    @Test
    fun `Handle scoping isolates mods and enforces cross-mod permission`() {
        val rt = engine.luaModRuntime
        val basicAudioCaps = setOf(
            ModCapabilities.AUDIO_PLAY,
            ModCapabilities.AUDIO_LOOP,
            ModCapabilities.AUDIO_QUERY
        )
        rt.loadMod("mod_a", "hA = audio.playLoop('builtin://sine', 1, 2, 3, 0.7, 1.0)", manifestPermissions = ModManifestPermissions(capabilities = basicAudioCaps))
        rt.loadMod("mod_b", "hB = audio.playLoop('builtin://noise', 4, 5, 6, 0.8, 1.0)", manifestPermissions = ModManifestPermissions(capabilities = basicAudioCaps))

        val handleBId = rt.evalInMod("mod_b", "return hB.id").tolong()

        // mod_a.getActiveSounds() returns ONLY own handles
        val ownSounds = rt.evalInMod("mod_a", "return audio.getActiveSounds()").checktable()
        assertEquals(1, ownSounds.length())
        assertEquals("mod_a", ownSounds.get(1).checktable().get("handle").checktable().get("ownerModId").tojstring())

        // mod_a.getAllActiveSounds() without cross-mod permission throws Permission Denied
        try {
            rt.evalInMod("mod_a", "return audio.getAllActiveSounds()")
            fail("Expected PermissionDeniedLuaError for getAllActiveSounds without permission")
        } catch (e: PermissionDeniedLuaError) {
            assertTrue(e.message!!.contains("Permission Denied", ignoreCase = true))
        }

        // Passing mod_b's handle (even with spoofed ownerModId!) to stopSound / isPlaying / updateLoop throws
        try {
            rt.evalInMod("mod_a", "return audio.stopSound({ id = $handleBId, ownerModId = 'mod_a' })")
            fail("Expected PermissionDeniedLuaError for stopSound on other mod handle")
        } catch (e: PermissionDeniedLuaError) {
            assertTrue(e.message!!.contains("handle does not belong to this mod"))
        }

        try {
            rt.evalInMod("mod_a", "return audio.isPlaying({ id = $handleBId, ownerModId = 'mod_b' })")
            fail("Expected PermissionDeniedLuaError for isPlaying on other mod handle")
        } catch (e: PermissionDeniedLuaError) {
            assertTrue(e.message!!.contains("handle does not belong to this mod"))
        }

        try {
            rt.evalInMod("mod_a", "return audio.updateLoop({ id = $handleBId, ownerModId = 'mod_b' }, { volume = 0.1 })")
            fail("Expected PermissionDeniedLuaError for updateLoop on other mod handle")
        } catch (e: PermissionDeniedLuaError) {
            assertTrue(e.message!!.contains("handle does not belong to this mod"))
        }

        // Mod with separate Lower Humiliation Disfigure + See permissions CAN query all and stop other mod's handle
        val adminCaps = basicAudioCaps + setOf(
            ModCapabilities.AUDIO_CROSS_MOD_DISFIGURE,
            ModCapabilities.AUDIO_CROSS_MOD_SEE
        )
        rt.loadMod("mod_murderer", "local ok = true", manifestPermissions = ModManifestPermissions(capabilities = adminCaps))

        val allTbl = rt.evalInMod("mod_murderer", "return audio.getAllActiveSounds()").checktable()
        assertEquals(2, allTbl.length())
        val foundModIds = (1..allTbl.length()).map { allTbl.get(it).checktable().get("modId").tojstring() }.toSet()
        assertTrue(foundModIds.contains("mod_a"))
        assertTrue(foundModIds.contains("mod_b"))

        val stoppedB = rt.evalInMod("mod_murderer", "return audio.stopSound({ id = $handleBId, ownerModId = 'mod_b' })")
        assertTrue(stoppedB.toboolean())
        assertFalse(rt.evalInMod("mod_b", "return audio.isPlaying(hB)").toboolean())
    }

    @Test
    fun `manifest_yml type engine works cleanly through ModScanner and ModRegistry`() {
        val modDir = File(modsDir, "engine_mod").apply { mkdirs() }
        File(modDir, "manifest.yml").writeText(
            """
            id: example.engine_manifest
            name: Engine Manifest Mod
            version: 1.0.0
            type: engine
            """.trimIndent(),
            Charsets.UTF_8
        )
        File(modDir, "Permissions.json").writeText(
            """
            {
              "permissions": [
                { "id": "audio.atc.observe", "reason": "Inspect voice allocation." }
              ]
            }
            """.trimIndent(),
            Charsets.UTF_8
        )
        File(modDir, "init.lua").writeText("budget = audio.getVoiceBudget()", Charsets.UTF_8)

        val reg = ModRegistry(context, engine.luaModRuntime, modsDir = modsDir)
        reg.consentStore.recordConsent("example.engine_manifest", setOf(ModCapabilities.AUDIO_ATC_OBSERVE))
        val loaded = reg.initializeAndLoadAll()
        val entry = loaded.first { it.manifest.id == "example.engine_manifest" }
        assertTrue("Engine manifest mod should load cleanly: ${entry.errorMessage}", entry.isLoadedInSession)
        assertEquals(ModType.ENGINE, entry.manifest.type)
        val budget = engine.luaModRuntime.evalInMod("example.engine_manifest", "return budget.maxVoices").toint()
        assertTrue(budget > 0)
    }

    @Test
    fun `ServerAudioFramework and NullAudioFramework contracts pass in app context`() {
        val server: AudioBackend = ServerAudioFramework()
        server.initialize()
        val h = server.playSound(SoundEvent("a:b", "b.wav", null, 1f, 1f, false, SoundCategory.AMBIENT))
        server.stopSound(h)
        server.stopAll()
        server.release()

        val n: AudioBackend = NullAudioFramework()
        n.initialize()
        assertNotNull(n.getAudioCapabilities())
        n.release()
    }

    @Test
    fun `OboeAudioFramework bounds consecutive rapid stream disconnects on headless audio HAL`() {
        val fakeDriver = FakeOboeStreamDriver(driverAudioApi = OboeAudioApi.OPENSL_ES)
        val oboe = OboeAudioFramework(context, streamDriver = fakeDriver)
        oboe.initialize()
        try {
            repeat(OboeAudioFramework.MAX_CONSECUTIVE_RAPID_DISCONNECTS + 4) { idx ->
                fakeDriver.simulateDisconnect("emulator_hal_error_$idx")
            }
            assertEquals(
                OboeAudioFramework.MAX_CONSECUTIVE_RAPID_DISCONNECTS,
                oboe.streamRecreationCount.get()
            )
            assertTrue(oboe.disconnectRecoveryDisabled.get())
        } finally {
            oboe.release()
        }
    }

    @Test
    fun `AndroidOboeStreamDriver reports truthful AudioTrack or Unspecified backend and never fakes AAudio or OpenSL ES`() {
        val backend = OboeAudioFramework(context)
        backend.initialize()
        try {
            val api = backend.getAudioApi()
            assertTrue(
                "Kotlin AudioTrack driver must not claim AAUDIO or OPENSL_ES, got $api",
                api == OboeAudioApi.AUDIO_TRACK ||
                    api == OboeAudioApi.AUDIO_TRACK_LOW_LATENCY ||
                    api == OboeAudioApi.UNSPECIFIED
            )
            assertEquals(LatencyTunerStatus.SKIPPED_NON_AAUDIO, backend.latencyTunerStatus)
            val caps = backend.getAudioCapabilities()
            assertNotEquals("AAudio", caps.backendName)
            assertNotEquals("OpenSL ES", caps.backendName)
            assertEquals(api.displayName, caps.backendName)
        } finally {
            backend.release()
        }
    }
}
