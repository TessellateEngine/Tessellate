package com.nitrous.tessellate.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager as AndroidAudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import com.nitrous.tessellate.BuildConfig
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JNI bridge to the real native C++ Google Oboe library (`libtessellate_oboe.so` linked against
 * `com.google.oboe:oboe` via Prefab).
 *
 * Returns `false` cleanly on JVM/Robolectric tests or builds compiled without NDK/CMake so callers
 * can fall back to [AndroidOboeStreamDriver] (`AudioTrack`) while reporting the real active backend.
 */
object NativeOboeBridge {
    private const val TAG = "Tessellate.NativeOboe"
    private const val LIB_NAME = "tessellate_oboe"

    @Volatile
    private var loadAttempted: Boolean = false

    @Volatile
    private var loaded: Boolean = false

    fun isAvailable(): Boolean {
        if (!BuildConfig.HAS_NATIVE_OBOE) return false
        if (Build.FINGERPRINT?.equals("robolectric", ignoreCase = true) == true) return false
        if (loadAttempted) return loaded
        synchronized(this) {
            if (loadAttempted) return loaded
            loadAttempted = true
            loaded = try {
                System.loadLibrary(LIB_NAME)
                true
            } catch (t: UnsatisfiedLinkError) {
                Log.w(TAG, "Native Oboe library unavailable; falling back to AudioTrack", t)
                false
            } catch (t: SecurityException) {
                Log.w(TAG, "SecurityException loading native Oboe; falling back to AudioTrack", t)
                false
            }
            return loaded
        }
    }

    external fun nativeOpen(sampleRate: Int, framesPerBuffer: Int, channels: Int): Boolean
    external fun nativeClose()
    external fun nativeGetAudioApi(): Int
    external fun nativeGetSampleRate(): Int
    external fun nativeGetFramesPerBurst(): Int
    external fun nativeGetChannelCount(): Int
    external fun nativeGetPerformanceMode(): Int
    external fun nativeTuneLatency(): Int
    external fun nativeWritePcm(samples: FloatArray, numFrames: Int): Int
    external fun nativeGetFreeFrames(): Int
    external fun nativeGetCallbackCount(): Long
    external fun nativeGetUnderrunCount(): Long
    external fun nativeIsDisconnected(): Boolean
    external fun nativeGetLastErrorText(): String
}

/**
 * [OboeStreamDriver] backed by real native C++ Google Oboe (`AAudio` or `OpenSL ES` as actually
 * chosen by `oboe::AudioStream`). Falls back cleanly to [AndroidOboeStreamDriver] (`AudioTrack`)
 * if the native library cannot load or fails to open a stream on the current device/emulator.
 */
class NativeOboeStreamDriver(
    private val context: Context,
    private val fallbackDriver: AndroidOboeStreamDriver = AndroidOboeStreamDriver(context)
) : OboeStreamDriver {

    @Volatile
    private var activeApi: OboeAudioApi = OboeAudioApi.UNSPECIFIED

    @Volatile
    private var usingNativeStream: Boolean = false

    @Volatile
    private var usingFallbackStream: Boolean = false

    @Volatile
    private var pumpThread: Thread? = null

    @Volatile
    private var deviceCallback: AudioDeviceCallback? = null

    private val running = AtomicBoolean(false)

    override fun openStream(
        callback: OboeCallback,
        onDisconnected: (String) -> Unit
    ): OboeStreamSession {
        val lingeringThread = pumpThread
        if (lingeringThread != null && lingeringThread.isAlive) {
            running.set(false)
            lingeringThread.interrupt()
            try {
                if (lingeringThread !== Thread.currentThread()) {
                    lingeringThread.join(250L)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (lingeringThread.isAlive) {
                Log.w(TAG, "Previous native Oboe pump thread is still exiting; falling back to AudioTrack")
                usingNativeStream = false
                usingFallbackStream = true
                val fallbackSession = fallbackDriver.openStream(callback, onDisconnected)
                activeApi = fallbackSession.audioApi
                return fallbackSession
            }
            pumpThread = null
        }

        if (!NativeOboeBridge.isAvailable()) {
            usingNativeStream = false
            usingFallbackStream = true
            val fallbackSession = fallbackDriver.openStream(callback, onDisconnected)
            activeApi = fallbackSession.audioApi
            return fallbackSession
        }

        val androidAudio = context.getSystemService(Context.AUDIO_SERVICE) as? AndroidAudioManager
        val requestedRate = androidAudio
            ?.getProperty(AndroidAudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull()
            ?.takeIf { it in 8000..192000 }
            ?: 48000
        val requestedBurst = androidAudio
            ?.getProperty(AndroidAudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull()
            ?.takeIf { it in 32..4096 }
            ?: 256

        val opened = try {
            NativeOboeBridge.nativeOpen(requestedRate, requestedBurst, DEFAULT_CHANNELS)
        } catch (t: Throwable) {
            Log.w(TAG, "Native Oboe open threw; falling back to AudioTrack", t)
            false
        }

        if (!opened) {
            val err = try {
                NativeOboeBridge.nativeGetLastErrorText()
            } catch (_: Throwable) {
                "unknown"
            }
            Log.w(TAG, "Native Oboe failed to open ($err); falling back to AudioTrack")
            usingNativeStream = false
            usingFallbackStream = true
            val fallbackSession = fallbackDriver.openStream(callback, onDisconnected)
            activeApi = fallbackSession.audioApi
            return fallbackSession
        }

        val apiCode = NativeOboeBridge.nativeGetAudioApi()
        val api = when (apiCode) {
            1 -> OboeAudioApi.AAUDIO
            2 -> OboeAudioApi.OPENSL_ES
            else -> OboeAudioApi.UNSPECIFIED
        }
        val negotiatedRate = NativeOboeBridge.nativeGetSampleRate().coerceAtLeast(8000)
        val negotiatedBurst = NativeOboeBridge.nativeGetFramesPerBurst().coerceAtLeast(32)
        val negotiatedChannels = NativeOboeBridge.nativeGetChannelCount().coerceIn(1, 2)
        val perfMode = NativeOboeBridge.nativeGetPerformanceMode()
        val latencyMode = if (perfMode == OBOE_PERFORMANCE_MODE_LOW_LATENCY) {
            LatencyMode.LOW_LATENCY
        } else {
            LatencyMode.HIGH_LATENCY
        }

        usingNativeStream = true
        usingFallbackStream = false
        activeApi = api

        if (androidAudio != null) {
            registerDisconnectListener(androidAudio, onDisconnected)
        }

        // Preallocated transfer block for the Kotlin -> C++ lock-free ring buffer pump thread
        val transferBuffer = FloatArray(negotiatedBurst * negotiatedChannels)
        running.set(true)

        val thread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Throwable) {
                // Non-fatal outside privileged audio scheduling
            }
            val burstSleepMs = ((negotiatedBurst * 1000L) / negotiatedRate.coerceAtLeast(8000))
                .coerceIn(1L, 8L)
            while (running.get() && !Thread.currentThread().isInterrupted) {
                if (NativeOboeBridge.nativeIsDisconnected()) {
                    running.set(false)
                    onDisconnected("Oboe stream error after close")
                    break
                }
                val freeFrames = NativeOboeBridge.nativeGetFreeFrames()
                if (freeFrames >= negotiatedBurst) {
                    val producedFrames = callback.onAudioReady(transferBuffer, negotiatedBurst)
                    if (producedFrames > 0) {
                        NativeOboeBridge.nativeWritePcm(transferBuffer, producedFrames)
                    }
                } else {
                    try {
                        Thread.sleep(burstSleepMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, AndroidOboeStreamDriver.CALLBACK_THREAD_NAME).apply {
            isDaemon = true
            start()
        }
        pumpThread = thread

        Log.i(
            TAG,
            "Active REAL native Oboe stream: ${api.displayName} @ ${negotiatedRate}Hz, burst=$negotiatedBurst, ch=$negotiatedChannels"
        )

        return OboeStreamSession(
            audioApi = api,
            sampleRate = negotiatedRate,
            framesPerBuffer = negotiatedBurst,
            latencyMode = latencyMode,
            channels = negotiatedChannels,
            isOpen = true
        )
    }

    override fun getAudioApi(): OboeAudioApi = activeApi

    override fun tuneLatency(session: OboeStreamSession): LatencyTunerStatus {
        if (usingFallbackStream) {
            return fallbackDriver.tuneLatency(session)
        }
        if (!usingNativeStream) {
            return LatencyTunerStatus.SKIPPED_NON_AAUDIO
        }
        return when (NativeOboeBridge.nativeTuneLatency()) {
            0 -> LatencyTunerStatus.OK
            2 -> LatencyTunerStatus.SKIPPED_OPENSL_ES
            3 -> LatencyTunerStatus.SKIPPED_NON_AAUDIO
            else -> LatencyTunerStatus.ERROR_UNIMPLEMENTED
        }
    }

    override fun closeStream(session: OboeStreamSession) {
        if (usingFallbackStream) {
            usingFallbackStream = false
            fallbackDriver.closeStream(session)
            return
        }
        running.set(false)
        val androidAudio = context.getSystemService(Context.AUDIO_SERVICE) as? AndroidAudioManager
        deviceCallback?.let { cb ->
            androidAudio?.unregisterAudioDeviceCallback(cb)
        }
        deviceCallback = null

        val thread = pumpThread
        if (thread != null) {
            thread.interrupt()
            if (thread !== Thread.currentThread()) {
                try {
                    thread.join(500L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            if (!thread.isAlive) {
                pumpThread = null
            } else {
                Log.w(TAG, "Native Oboe pump thread did not exit within 500ms during close")
            }
        }
        if (usingNativeStream) {
            usingNativeStream = false
            try {
                NativeOboeBridge.nativeClose()
            } catch (t: Throwable) {
                Log.w(TAG, "Error closing native Oboe stream", t)
            }
        }
    }

    private fun registerDisconnectListener(
        androidAudio: AndroidAudioManager,
        onDisconnected: (String) -> Unit
    ) {
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (!removedDevices.isNullOrEmpty() && running.get()) {
                    onDisconnected("Audio output device removed")
                }
            }
        }
        deviceCallback = cb
        try {
            val mainLooper = Looper.getMainLooper()
            val handler = if (mainLooper != null) Handler(mainLooper) else null
            androidAudio.registerAudioDeviceCallback(cb, handler)
        } catch (_: Throwable) {
            deviceCallback = null
        }
    }

    companion object {
        private const val TAG = "Tessellate.NativeOboe"
        private const val DEFAULT_CHANNELS = 2
        // Matches oboe::PerformanceMode::LowLatency == 12
        private const val OBOE_PERFORMANCE_MODE_LOW_LATENCY = 12
    }
}
