package com.nitrous.tessellate.server.audio

import com.nitrous.tessellate.audio.AudioBackend
import com.nitrous.tessellate.audio.AudioCapabilities
import com.nitrous.tessellate.audio.LatencyMode
import com.nitrous.tessellate.audio.SoundEvent
import com.nitrous.tessellate.audio.SoundHandle
import com.nitrous.tessellate.audio.SoundRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed class ServerAudioCommand {
    data class Play(val handle: SoundHandle, val event: SoundEvent) : ServerAudioCommand()
    data class Stop(val handle: SoundHandle) : ServerAudioCommand()
    data object StopAll : ServerAudioCommand()
    data class SetMasterVolume(val volume: Float) : ServerAudioCommand()
}

/**
 * Dedicated server audio backend (`:server` contract in `:core`).
 * Performs no actual audio playback on the server; emits audio commands to connected clients
 * via [commandSink] and records command history cleanly.
 */
class ServerAudioFramework(
    private val commandSink: ((ServerAudioCommand) -> Unit)? = null
) : AudioBackend {

    private val initialized = AtomicBoolean(false)
    private val nextId = AtomicLong(1L)

    @Volatile
    private var masterVolume: Float = 1.0f

    val dispatchedCommands = CopyOnWriteArrayList<ServerAudioCommand>()

    override fun initialize() {
        initialized.set(true)
    }

    override fun playSound(event: SoundEvent): SoundHandle {
        val handle = SoundHandle(nextId.getAndIncrement(), SERVER_OWNER_ID)
        val cmd = ServerAudioCommand.Play(handle, event)
        dispatchedCommands.add(cmd)
        commandSink?.invoke(cmd)
        return handle
    }

    override fun stopSound(handle: SoundHandle) {
        val cmd = ServerAudioCommand.Stop(handle)
        dispatchedCommands.add(cmd)
        commandSink?.invoke(cmd)
    }

    override fun stopAll() {
        val cmd = ServerAudioCommand.StopAll
        dispatchedCommands.add(cmd)
        commandSink?.invoke(cmd)
    }

    override fun setMasterVolume(volume: Float) {
        val clamped = volume.coerceIn(0.0f, 1.0f)
        masterVolume = clamped
        val cmd = ServerAudioCommand.SetMasterVolume(clamped)
        dispatchedCommands.add(cmd)
        commandSink?.invoke(cmd)
    }

    override fun getMasterVolume(): Float = masterVolume

    override fun getAudioCapabilities(): AudioCapabilities {
        return AudioCapabilities(
            backendName = "ServerAudio",
            apiLevel = 0,
            sampleRate = 48000,
            framesPerBuffer = 256,
            latencyMode = LatencyMode.HIGH_LATENCY,
            maxVoices = 64,
            supportedFormats = SoundRegistry.SUPPORTED_FORMATS
        )
    }

    override fun release() {
        initialized.set(false)
    }

    fun isInitialized(): Boolean = initialized.get()

    companion object {
        const val SERVER_OWNER_ID = "tessellate_server"
    }
}
