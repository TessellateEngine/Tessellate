// Total tests in this file: 3
package com.nitrous.tessellate.audio

import com.nitrous.tessellate.math.Vec3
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
