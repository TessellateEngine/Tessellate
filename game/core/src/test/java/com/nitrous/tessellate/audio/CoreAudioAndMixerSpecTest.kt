package com.nitrous.tessellate.audio

import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.modding.CapabilityReach
import com.nitrous.tessellate.modding.ConsentTier
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.server.audio.ServerAudioCommand
import com.nitrous.tessellate.server.audio.ServerAudioFramework
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreAudioPipelineTest {

    @Test
    fun `AudioBufferQueue transfers primitive slot indices SPSC without overflow`() {
        val queue = AudioBufferQueue(4)
        assertTrue(queue.isEmpty())
        assertTrue(queue.offer(0))
        assertTrue(queue.offer(1))
        assertTrue(queue.offer(2))
        assertTrue(queue.offer(3))
        assertTrue(queue.isFull())
        assertFalse(queue.offer(4))

        assertEquals(0, queue.poll())
        assertEquals(1, queue.poll())
        assertEquals(2, queue.poll())
        assertEquals(3, queue.poll())
        assertEquals(AudioBufferQueue.EMPTY, queue.poll())
    }

    @Test
    fun `AudioDispatcher runs on Tessellate-Audio thread and AudioMixer mixes sine noise silence`() {
        val nullBackend = NullAudioFramework(sampleRate = 44100, framesPerBuffer = 256)
        val manager = AudioManager(nullBackend)
        manager.start()

        try {
            val threadName = manager.dispatcher.submitBlocking {
                Thread.currentThread().name
            }
            assertEquals("Tessellate-Audio", threadName)
            assertEquals(44100, manager.getSampleRate())

            // Drain prewarmed buffers cleanly back into freeQueue
            while (true) {
                val preIdx = manager.readyQueue.poll()
                if (preIdx == AudioBufferQueue.EMPTY) break
                manager.freeQueue.offer(preIdx)
            }

            // 1. Sine wave
            val sineHandle = manager.playSound("builtin://sine", ownerModId = "mod_a", volume = 0.8f)
            assertTrue(sineHandle.id > 0L)
            assertEquals("mod_a", sineHandle.ownerModId)
            val sineIdx = manager.readyQueue.poll()
            assertNotEquals(AudioBufferQueue.EMPTY, sineIdx)
            val sineSlot = manager.bufferPool.slot(sineIdx)
            assertTrue("Sine wave should produce non-zero PCM", sineSlot.data.any { it != 0f })
            manager.freeQueue.offer(sineIdx)
            manager.stopSound(sineHandle, "mod_a", allowCrossMod = false)

            // 2. Noise burst
            val noiseHandle = manager.playSound("builtin://noise", ownerModId = "mod_a", volume = 0.9f)
            val noiseIdx = manager.readyQueue.poll()
            assertNotEquals(AudioBufferQueue.EMPTY, noiseIdx)
            val noiseSlot = manager.bufferPool.slot(noiseIdx)
            assertTrue("Noise burst should produce non-zero PCM", noiseSlot.data.any { it != 0f })
            manager.freeQueue.offer(noiseIdx)
            manager.stopSound(noiseHandle, "mod_a", allowCrossMod = false)

            // 3. Silence
            val silenceHandle = manager.playSound("builtin://silence", ownerModId = "mod_a", volume = 1.0f)
            val silIdx = manager.readyQueue.poll()
            assertNotEquals(AudioBufferQueue.EMPTY, silIdx)
            val silSlot = manager.bufferPool.slot(silIdx)
            assertTrue("Silence clip should produce all zeros", silSlot.data.take(silSlot.frameCount * silSlot.activeChannels).all { it == 0f })
            manager.freeQueue.offer(silIdx)
            manager.stopSound(silenceHandle, "mod_a", allowCrossMod = false)
        } finally {
            manager.release()
        }
    }

    @Test
    fun `NullAudioFramework and ServerAudioFramework implement AudioBackend and record commands`() {
        val nullAudio: AudioBackend = NullAudioFramework()
        nullAudio.initialize()
        val h1 = nullAudio.playSound(SoundEvent("test:tone", "tone.wav", null, 1f, 1f, false, SoundCategory.SFX))
        nullAudio.setMasterVolume(0.4f)
        assertEquals(0.4f, nullAudio.getMasterVolume(), 0.001f)
        nullAudio.stopSound(h1)
        nullAudio.stopAll()
        nullAudio.release()
        assertEquals(1, (nullAudio as NullAudioFramework).initializeCount.get())
        assertEquals(1, nullAudio.playedEvents.size)
        assertEquals(1, nullAudio.stoppedHandles.size)
        assertEquals(1, nullAudio.stopAllCount.get())
        assertEquals(1, nullAudio.releaseCount.get())

        val forwarded = mutableListOf<ServerAudioCommand>()
        val serverAudio: AudioBackend = ServerAudioFramework { forwarded.add(it) }
        serverAudio.initialize()
        val sHandle = serverAudio.playSound(SoundEvent("test:boom", "boom.ogg", Vec3(1.0, 2.0, 3.0), 0.7f, 1.2f, false, SoundCategory.SFX))
        serverAudio.setMasterVolume(0.55f)
        assertEquals(0.55f, serverAudio.getMasterVolume(), 0.001f)
        serverAudio.stopSound(sHandle)
        serverAudio.stopAll()
        serverAudio.release()
        assertEquals(4, forwarded.size)
        assertNotNull(serverAudio.getAudioCapabilities())
    }
}


// Consolidated suite (TDD-035.9 §7)

/**
 * TDD-033.5 Part E — Core unit tests for Tier 3 mixer extensions, budget stacking,
 * ATC override modes (`automatic`, `protected`, `force_cull`), 512 voice cap,
 * and locked permission metadata / exact Upper warnings.
 */
class Tdd0335PartEMixerExtensionTest {

    @Test
    fun moreAudioBudgetStacking_adds1500PerGrant_andCapsAt10000() {
        assertEquals(500, MixerExtensionRegistry.computeInstructionBudget(0))
        assertEquals(2000, MixerExtensionRegistry.computeInstructionBudget(1))
        assertEquals(3500, MixerExtensionRegistry.computeInstructionBudget(2))
        assertEquals(5000, MixerExtensionRegistry.computeInstructionBudget(3))
        assertEquals(9500, MixerExtensionRegistry.computeInstructionBudget(6))
        assertEquals(10_000, MixerExtensionRegistry.computeInstructionBudget(7))
        assertEquals(10_000, MixerExtensionRegistry.computeInstructionBudget(25))
    }

    @Test
    fun mixerExtension_budgetExceeded_disablesAfterCurrentBlock_andLogsExactMessage() {
        val logged = mutableListOf<String>()
        val registry = MixerExtensionRegistry(logSink = { _, _, msg -> logged.add(msg) })
        var calls = 0

        val ext = registry.register(
            id = "ext_budget",
            ownerModId = "eng_mod",
            mode = MixerExtensionMode.PER_BLOCK,
            moreAudioBudgetGrants = 0,
            processor = object : MixerExtensionProcessor {
                override fun processBlock(
                    buffer: FloatArray,
                    frameCount: Int,
                    channels: Int,
                    sampleRate: Int,
                    mode: MixerExtensionMode,
                    instructionBudget: Int
                ) {
                    calls++
                    buffer[0] = 0.77f
                    throw MixerExtensionBudgetExceededException()
                }
            }
        )

        val buf = FloatArray(16)
        registry.processBlock(buf, frameCount = 8, channels = 2, sampleRate = 48000)
        assertEquals(1, calls)
        assertEquals(0.77f, buf[0], 1e-5f) // Finished current block before disabling
        assertFalse(ext.isEnabled())
        assertEquals(MixerExtensionRegistry.EXACT_BUDGET_EXCEEDED_LOG, ext.disabledReason)
        assertEquals(listOf("Hey mod dev, you NEED to use audio.moreAudioBudget."), logged)

        // Subsequent blocks skip the disabled extension
        registry.processBlock(buf, frameCount = 8, channels = 2, sampleRate = 48000)
        assertEquals(1, calls)
    }

    @Test
    fun mixerExtension_exceptionDisablesAfterCurrentBlock_withoutCrashingMixer() {
        val registry = MixerExtensionRegistry()
        var calls = 0
        val ext = registry.register(
            id = "ext_boom",
            ownerModId = "eng_mod",
            mode = MixerExtensionMode.PER_BLOCK,
            moreAudioBudgetGrants = 0,
            processor = object : MixerExtensionProcessor {
                override fun processBlock(
                    buffer: FloatArray,
                    frameCount: Int,
                    channels: Int,
                    sampleRate: Int,
                    mode: MixerExtensionMode,
                    instructionBudget: Int
                ) {
                    calls++
                    error("kaboom")
                }
            }
        )

        registry.processBlock(FloatArray(16), frameCount = 8, channels = 2, sampleRate = 48000)
        assertFalse(ext.isEnabled())
        assertTrue(ext.disabledReason!!.contains("kaboom"))
        registry.processBlock(FloatArray(16), frameCount = 8, channels = 2, sampleRate = 48000)
        assertEquals(1, calls)
    }

    @Test
    fun atcOverrideModes_supportAutomaticProtectedAndForceCull() {
        val atc = AtcSystem()
        val clip = WavSoundDecoder.generateSine(durationSeconds = 0.25, sampleRate = 48000)
        val voice = ActiveVoice(
            handle = SoundHandle(42L, "mod_a"),
            soundId = "test:tone",
            file = "builtin://sine",
            clip = clip,
            category = SoundCategory.SFX,
            maxDistance = 16.0f,
            isMusic = false,
            initialPosition = null,
            initialVolume = 1.0f,
            initialPitch = 1.0f,
            initialLooping = true
        ).apply { vEffective = 0.9f }

        // Force cull overrides high effective volume
        atc.setHandleOverride(42L, AtcOverrideMode.FORCE_CULL)
        assertTrue(atc.evaluateVoice(voice))
        assertTrue(voice.isCulledByAtc)

        // Automatic clears override and restores normal evaluation
        atc.setHandleOverride(42L, AtcOverrideMode.AUTOMATIC)
        assertEquals(AtcOverrideMode.NONE, atc.getHandleOverride(42L))
        assertFalse(atc.evaluateVoice(voice))

        // Protected exempts even quiet voice
        voice.vEffective = 0.001f
        atc.setHandleOverride(42L, AtcOverrideMode.PROTECTED)
        assertFalse(atc.evaluateVoice(voice))
        assertFalse(voice.isCulledByAtc)
    }

    @Test
    fun voiceBudget_clampsToMinOfHardwareMaxAnd512() {
        val vm = VoiceManager(initialHardwareMaxVoices = 1024)
        assertEquals(512, vm.setVoiceBudget(999).maxVoices)

        vm.updateHardwareMaxVoices(128)
        assertEquals(128, vm.setVoiceBudget(300).maxVoices)
    }

    @Test
    fun permissionMetadata_hasExactIdentifiersTiersShortNamesAndUpperWarnings() {
        assertEquals(
            "audio.pleaseNitrousIWantToDisfigureOtherModsSounds",
            ModCapabilities.AUDIO_CROSS_MOD_DISFIGURE
        )
        assertEquals(
            "audio.pleaseNitrousIWantToSeeOtherModsSounds",
            ModCapabilities.AUDIO_CROSS_MOD_SEE
        )
        assertEquals("audio.moreAudioBudget", ModCapabilities.AUDIO_MORE_BUDGET)
        assertEquals("audio.pleaseNitrousINeedPerSampleLuaIBeg", ModCapabilities.AUDIO_PER_SAMPLE_LUA)
        assertEquals("audio.pleaseNitrousINeedToNullifyATCIBeg", ModCapabilities.AUDIO_DISABLE_ATC_GLOBAL)

        val disfigure = ModCapabilities.describe(ModCapabilities.AUDIO_CROSS_MOD_DISFIGURE)
        val see = ModCapabilities.describe(ModCapabilities.AUDIO_CROSS_MOD_SEE)
        val perSample = ModCapabilities.describe(ModCapabilities.AUDIO_PER_SAMPLE_LUA)
        val globalAtc = ModCapabilities.describe(ModCapabilities.AUDIO_DISABLE_ATC_GLOBAL)
        val observe = ModCapabilities.describe(ModCapabilities.AUDIO_ATC_OBSERVE)

        assertTrue(disfigure.isLowerHumiliation && !disfigure.isUpperHumiliation)
        assertTrue(see.isLowerHumiliation && !see.isUpperHumiliation)
        assertTrue(perSample.isUpperHumiliation)
        assertTrue(globalAtc.isUpperHumiliation)
        assertFalse(observe.isEnginePermission)
        assertEquals(ConsentTier.NORMAL, observe.tier)
        assertEquals(CapabilityReach.SELF, observe.reach)

        assertEquals(ModCapabilities.PER_SAMPLE_LUA_WARNING, perSample.warningText)
        assertEquals(ModCapabilities.GLOBAL_ATC_DISABLE_WARNING, globalAtc.warningText)

        val expectedDisplayNames = mapOf(
            ModCapabilities.AUDIO_PLAY to "Play Sounds",
            ModCapabilities.AUDIO_LOOP to "Looping Audio",
            ModCapabilities.AUDIO_MUSIC to "Music Control",
            ModCapabilities.AUDIO_CONTROL to "Volume Control",
            ModCapabilities.AUDIO_QUERY to "Audio Information",
            ModCapabilities.AUDIO_REGISTER to "Sound Registration",
            ModCapabilities.AUDIO_NULLIFY_ATC to "ATC Protection",
            ModCapabilities.AUDIO_CROSS_MOD_DISFIGURE to "Cross-Mod Sound Control",
            ModCapabilities.AUDIO_CROSS_MOD_SEE to "Global Sound Visibility",
            ModCapabilities.AUDIO_MORE_BUDGET to "Extended Audio Budget",
            ModCapabilities.AUDIO_PER_SAMPLE_LUA to "Per-Sample Lua Processing",
            ModCapabilities.AUDIO_DISABLE_ATC_GLOBAL to "Global ATC Override",
            ModCapabilities.AUDIO_ATC_OBSERVE to "ATC Inspection",
            ModCapabilities.ENGINE_AUDIO_ATC_CONFIGURE to "ATC Configuration",
            ModCapabilities.ENGINE_AUDIO_ATC_OVERRIDE to "ATC Override",
            ModCapabilities.ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE to "Voice Budget Configuration",
            ModCapabilities.ENGINE_AUDIO_MIXER_CONFIGURE to "Mixer Configuration",
            ModCapabilities.ENGINE_AUDIO_MIXER_EXTENSION to "Mixer Extensions",
            ModCapabilities.ULTRA_PROTECTED_FILES to "Protected File Access Override"
        )
        for ((cap, expectedName) in expectedDisplayNames) {
            assertEquals("Appendix A6 display name mismatch for $cap", expectedName, ModCapabilities.describe(cap).shortName)
        }
    }
}
