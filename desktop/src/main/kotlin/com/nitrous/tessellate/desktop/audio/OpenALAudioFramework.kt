package com.nitrous.tessellate.desktop.audio

import com.nitrous.tessellate.audio.AudioBackend
import com.nitrous.tessellate.audio.AudioCapabilities
import com.nitrous.tessellate.audio.SoundEvent
import com.nitrous.tessellate.audio.SoundHandle

/**
 * Desktop JVM stub for [AudioBackend] (TDD-033 Part 3.1).
 * Mirrors [com.nitrous.tessellate.desktop.graphics.DesktopGraphicsBackend] until desktop OpenAL
 * playback is implemented.
 */
class OpenALAudioFramework : AudioBackend {
    override fun initialize() {
        throw NotImplementedError("OpenALAudioFramework.initialize is not implemented")
    }

    override fun playSound(event: SoundEvent): SoundHandle {
        throw NotImplementedError("OpenALAudioFramework.playSound is not implemented")
    }

    override fun stopSound(handle: SoundHandle) {
        throw NotImplementedError("OpenALAudioFramework.stopSound is not implemented")
    }

    override fun stopAll() {
        throw NotImplementedError("OpenALAudioFramework.stopAll is not implemented")
    }

    override fun setMasterVolume(volume: Float) {
        throw NotImplementedError("OpenALAudioFramework.setMasterVolume is not implemented")
    }

    override fun getMasterVolume(): Float {
        throw NotImplementedError("OpenALAudioFramework.getMasterVolume is not implemented")
    }

    override fun getAudioCapabilities(): AudioCapabilities {
        throw NotImplementedError("OpenALAudioFramework.getAudioCapabilities is not implemented")
    }

    override fun release() {
        throw NotImplementedError("OpenALAudioFramework.release is not implemented")
    }
}
