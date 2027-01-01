package com.nitrous.tessellate.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager as AndroidAudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class OboeAudioApi(val displayName: String, val apiCode: Int) {
    UNSPECIFIED("Unspecified", 0),
    OPENSL_ES("OpenSL ES", 2),
    AAUDIO("AAudio", 1),
    AUDIO_TRACK("AudioTrack", 3),
    AUDIO_TRACK_LOW_LATENCY("AudioTrack (Low Latency)", 4)
}

enum class LatencyTunerStatus {
    OK,
    ERROR_UNIMPLEMENTED,
    SKIPPED_OPENSL_ES,
    SKIPPED_NON_AAUDIO
}

/**
 * Real-time audio callback consumed on [OboeAudioFramework]'s dedicated `Tessellate-OboeCallback` thread.
 *
 * Strictly obeys TDD-033 Section 2.2 real-time restrictions:
 * - No allocations or deallocations
 * - No file or network I/O
 * - No blocking mutexes
 * - No coroutine suspension
 * - No sleeping
 * - No logging
 * - No expensive world queries
 * - No unbounded operations
 * - No per-sample JNI calls
 */
class OboeCallback(
    private val voiceManager: VoiceManager,
    private val bufferPool: AudioBufferPool,
    private val readyQueue: AudioBufferQueue,
    private val freeQueue: AudioBufferQueue,
    private val channels: Int
) {
    val callbackInvocations = AtomicLong(0L)
    val underrunCount = AtomicLong(0L)
    val emptyPollCount = AtomicLong(0L)
    val framesWritten = AtomicLong(0L)
    val nonZeroSamplesWritten = AtomicLong(0L)
    val lastCallbackThreadName = AtomicReference<String>("")

    fun onAudioReady(outputBuffer: FloatArray, numFrames: Int): Int {
        callbackInvocations.incrementAndGet()
        lastCallbackThreadName.lazySet(Thread.currentThread().name)

        val slotIdx = readyQueue.poll()
        val totalSamples = (numFrames * channels).coerceAtMost(outputBuffer.size)
        if (slotIdx == AudioBufferQueue.EMPTY) {
            emptyPollCount.incrementAndGet()
            if (voiceManager.activeVoiceCount() > 0) {
                underrunCount.incrementAndGet()
            }
            for (i in 0 until totalSamples) {
                outputBuffer[i] = 0f
            }
            return numFrames
        }

        val slot = bufferPool.slot(slotIdx)
        val src = slot.data
        val copySamples = totalSamples.coerceAtMost(src.size)
        var nonZero = 0L
        for (i in 0 until copySamples) {
            val s = src[i]
            outputBuffer[i] = s
            if (s != 0f) nonZero++
        }
        for (i in copySamples until totalSamples) {
            outputBuffer[i] = 0f
        }
        nonZeroSamplesWritten.addAndGet(nonZero)
        framesWritten.addAndGet(numFrames.toLong())

        // Return preallocated slot index cleanly to AudioMixer
        freeQueue.offer(slotIdx)
        return numFrames
    }
}

data class OboeStreamSession(
    val audioApi: OboeAudioApi,
    val sampleRate: Int,
    val framesPerBuffer: Int,
    val latencyMode: LatencyMode,
    val channels: Int = 2,
    val isOpen: Boolean = true
)

/**
 * Pluggable stream driver encapsulating Oboe / AAudio / OpenSL ES / AudioTrack stream execution
 * so production Android devices run real low-latency streams while Robolectric/JVM tests can exercise
 * real stream negotiation, disconnection/recreation, and LatencyTuner edge cases deterministically.
 */
interface OboeStreamDriver {
    fun openStream(
        callback: OboeCallback,
        onDisconnected: (String) -> Unit
    ): OboeStreamSession

    fun getAudioApi(): OboeAudioApi
    fun tuneLatency(session: OboeStreamSession): LatencyTunerStatus
    fun closeStream(session: OboeStreamSession)
}

/**
 * Fallback Android stream driver backed by Kotlin `AudioTrack` (`MODE_STREAM`, requesting
 * `PERFORMANCE_MODE_LOW_LATENCY` when supported) with `AudioDeviceCallback` disconnection
 * detection and a dedicated `Tessellate-OboeCallback` consumer thread.
 *
 * Used automatically when native C++ Oboe (`libtessellate_oboe.so`) is not built (no NDK/CMake),
 * under Robolectric, or if opening a native Oboe stream fails. Truthfully reports `AudioTrack`,
 * `AudioTrack (Low Latency)`, or `Unspecified` rather than claiming `AAudio` or `OpenSL ES`.
 */
class AndroidOboeStreamDriver(
    private val context: Context
) : OboeStreamDriver {

    @Volatile
    private var detectedApi: OboeAudioApi = OboeAudioApi.UNSPECIFIED

    @Volatile
    private var activeThread: Thread? = null

    private val running = AtomicBoolean(false)

    @Volatile
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var deviceCallback: AudioDeviceCallback? = null

    override fun openStream(
        callback: OboeCallback,
        onDisconnected: (String) -> Unit
    ): OboeStreamSession {
        val androidAudio = context.getSystemService(Context.AUDIO_SERVICE) as? AndroidAudioManager
        val queriedRate = androidAudio
            ?.getProperty(AndroidAudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull()
            ?.takeIf { it in 8000..192000 }
            ?: queryDefaultSampleRate()

        val queriedFrames = androidAudio
            ?.getProperty(AndroidAudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull()
            ?.takeIf { it in 32..4096 }
            ?: 256

        val channels = 2
        val defaultBytes = queriedFrames * channels * 4 * 2
        val minBytes = try {
            AudioTrack.getMinBufferSize(
                queriedRate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_FLOAT
            )
        } catch (_: Throwable) {
            AudioTrack.ERROR_BAD_VALUE
        }.let { raw ->
            if (raw > 0) raw.coerceAtLeast(defaultBytes) else defaultBytes
        }

        var track: AudioTrack? = try {
            createLowLatencyAudioTrack(queriedRate, minBytes)?.also { candidate ->
                if (candidate.state != AudioTrack.STATE_INITIALIZED) {
                    candidate.runCatching { release() }
                }
            }?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }
        } catch (_: Throwable) {
            null
        }
        if (track != null) {
            val started = try {
                track.play()
                true
            } catch (_: Throwable) {
                false
            }
            if (!started) {
                track.runCatching { release() }
                track = null
            }
        }
        audioTrack = track

        val api = detectRuntimeAudioApi(track)
        detectedApi = api
        val latencyMode = if (api == OboeAudioApi.AAUDIO || api == OboeAudioApi.AUDIO_TRACK_LOW_LATENCY) {
            LatencyMode.LOW_LATENCY
        } else {
            LatencyMode.HIGH_LATENCY
        }

        val session = OboeStreamSession(
            audioApi = api,
            sampleRate = queriedRate,
            framesPerBuffer = queriedFrames,
            latencyMode = latencyMode,
            channels = channels,
            isOpen = true
        )

        if (androidAudio != null && track != null) {
            registerDisconnectListener(androidAudio, onDisconnected)
        }

        // Preallocated transfer block owned by callback thread (zero allocations in loop)
        val blockBuffer = FloatArray(queriedFrames * channels)
        running.set(true)

        val thread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Throwable) {
                // Ignored outside Android bionic runtime (e.g. JVM/Robolectric)
            }
            val isRobolectric = Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
            val sleepMs = if (isRobolectric) {
                20L
            } else {
                ((queriedFrames * 1000L) / queriedRate.coerceAtLeast(8000)).coerceIn(2L, 20L)
            }
            var fastWrites = 0
            var hadSuccessfulWrite = false
            var consecutiveWriteErrors = 0
            while (running.get() && !Thread.currentThread().isInterrupted) {
                callback.onAudioReady(blockBuffer, queriedFrames)
                val activeTrack = audioTrack
                if (activeTrack != null) {
                    try {
                        val t0 = System.nanoTime()
                        val written = activeTrack.write(blockBuffer, 0, blockBuffer.size, AudioTrack.WRITE_BLOCKING)
                        if (written < 0) {
                            activeTrack.runCatching {
                                pause()
                                flush()
                                release()
                            }
                            if (audioTrack === activeTrack) {
                                audioTrack = null
                            }
                            consecutiveWriteErrors++
                            if (hadSuccessfulWrite || consecutiveWriteErrors >= MAX_CONSECUTIVE_WRITE_ERRORS) {
                                onDisconnected("AudioTrack write error: $written (errors=$consecutiveWriteErrors)")
                                break
                            }
                            Thread.sleep(sleepMs)
                            continue
                        }
                        consecutiveWriteErrors = 0
                        hadSuccessfulWrite = true
                        val elapsedNs = System.nanoTime() - t0
                        if (isRobolectric || elapsedNs < 200_000L) {
                            fastWrites++
                            if (isRobolectric || fastWrites >= 8) {
                                Thread.sleep(sleepMs)
                            }
                        } else {
                            fastWrites = 0
                        }
                    } catch (_: InterruptedException) {
                        break
                    } catch (_: Throwable) {
                        try {
                            Thread.sleep(sleepMs)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                } else {
                    try {
                        Thread.sleep(sleepMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, CALLBACK_THREAD_NAME).apply {
            isDaemon = true
            start()
        }
        activeThread = thread
        return session
    }

    override fun getAudioApi(): OboeAudioApi = detectedApi

    override fun tuneLatency(session: OboeStreamSession): LatencyTunerStatus {
        return when (session.audioApi) {
            OboeAudioApi.OPENSL_ES -> LatencyTunerStatus.SKIPPED_OPENSL_ES
            // Native Oboe LatencyTuner is not linked; AudioTrack streams do not run it.
            OboeAudioApi.AAUDIO -> {
                val track = audioTrack ?: return LatencyTunerStatus.ERROR_UNIMPLEMENTED
                try {
                    val method = track.javaClass.getMethod("setBufferSizeInFrames", Int::class.javaPrimitiveType)
                    val result = method.invoke(track, session.framesPerBuffer * 2) as? Int ?: -1
                    if (result >= 0) LatencyTunerStatus.OK else LatencyTunerStatus.ERROR_UNIMPLEMENTED
                } catch (_: Throwable) {
                    LatencyTunerStatus.ERROR_UNIMPLEMENTED
                }
            }
            OboeAudioApi.AUDIO_TRACK,
            OboeAudioApi.AUDIO_TRACK_LOW_LATENCY,
            OboeAudioApi.UNSPECIFIED -> LatencyTunerStatus.SKIPPED_NON_AAUDIO
        }
    }

    override fun closeStream(session: OboeStreamSession) {
        running.set(false)
        val androidAudio = context.getSystemService(Context.AUDIO_SERVICE) as? AndroidAudioManager
        deviceCallback?.let { cb ->
            androidAudio?.unregisterAudioDeviceCallback(cb)
        }
        deviceCallback = null

        val thread = activeThread
        activeThread = null
        if (thread != null) {
            thread.interrupt()
            if (thread !== Thread.currentThread()) {
                thread.join(250L)
            }
        }

        val track = audioTrack
        audioTrack = null
        track?.runCatching {
            pause()
            flush()
            release()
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

    private fun queryDefaultSampleRate(): Int {
        return try {
            AudioTrack.getNativeOutputSampleRate(AndroidAudioManager.STREAM_MUSIC)
                .takeIf { it in 8000..192000 } ?: 44100
        } catch (_: Throwable) {
            44100
        }
    }

    private fun createLowLatencyAudioTrack(sampleRate: Int, bufferBytes: Int): AudioTrack {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        val builder = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)

        // Probe low-latency builder method without branching on Build.VERSION.SDK_INT
        try {
            val setPerf = builder.javaClass.getMethod("setPerformanceMode", Int::class.javaPrimitiveType)
            setPerf.invoke(builder, AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        } catch (_: Throwable) {
            // Unavailable on older runtime implementations; falls back to standard AudioTrack mode
        }
        return builder.build()
    }

    private fun detectRuntimeAudioApi(track: AudioTrack?): OboeAudioApi {
        if (track == null) {
            return OboeAudioApi.UNSPECIFIED
        }
        try {
            val getPerf = track.javaClass.getMethod("getPerformanceMode")
            val perfMode = getPerf.invoke(track) as? Int
            if (perfMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) {
                return OboeAudioApi.AUDIO_TRACK_LOW_LATENCY
            }
        } catch (_: Throwable) {
            // Method unavailable on runtime AudioTrack implementation
        }
        return OboeAudioApi.AUDIO_TRACK
    }

    companion object {
        const val CALLBACK_THREAD_NAME = "Tessellate-OboeCallback"
        const val MAX_CONSECUTIVE_WRITE_ERRORS = 32
    }
}

/**
 * Android real-time mixed [AudioBackend] implementation (`:app`).
 *
 * Owns the output stream lifecycle, stream recreation on disconnection/route change, truthful
 * runtime API reporting via [getAudioApi], AAudio-only `LatencyTuner` gating, negotiated
 * sample-rate reporting (no 48kHz assumption), and the separate [OboeCallback] consumer loop.
 *
 * By default this uses [NativeOboeStreamDriver] (real native C++ Google Oboe linked via Prefab
 * when `BuildConfig.HAS_NATIVE_OBOE` is true), falling back cleanly to [AndroidOboeStreamDriver]
 * (`AudioTrack`) when NDK/CMake was unavailable at build time or if opening the native stream fails.
 * Every backend truthfully reports its real runtime API via [getAudioApi].
 */
class OboeAudioFramework(
    private val context: Context,
    private val streamDriver: OboeStreamDriver = createDefaultStreamDriver(context),
    private val maxHardwareVoices: Int = VoiceBudgetConfig.DEFAULT_MAX_VOICES
) : MixableAudioBackend {

    private var voiceManager: VoiceManager = VoiceManager(maxHardwareVoices)
    private var bufferPool: AudioBufferPool = AudioBufferPool()
    private var freeQueue: AudioBufferQueue = AudioBufferQueue(bufferPool.slotCount).also {
        bufferPool.seedFreeQueue(it)
    }
    private var readyQueue: AudioBufferQueue = AudioBufferQueue(bufferPool.slotCount)
    private var mixer: AudioMixer = AudioMixer(voiceManager, bufferPool, freeQueue, readyQueue)
    private var externalPipelineAttached = false

    private var standaloneDispatcher: AudioDispatcher? = null
    private val standaloneMixerRunning = AtomicBoolean(false)

    @Volatile
    private var masterVolume: Float = 1.0f

    @Volatile
    private var currentSession: OboeStreamSession? = null

    @Volatile
    private var activeCallback: OboeCallback? = null

    @Volatile
    var latencyTunerStatus: LatencyTunerStatus = LatencyTunerStatus.SKIPPED_NON_AAUDIO
        private set

    val streamRecreationCount = AtomicInteger(0)
    val disconnectRecoveryDisabled = AtomicBoolean(false)
    private var consecutiveRapidDisconnects = 0
    private var lastStreamOpenMs = 0L
    private val initialized = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val lifecycleLock = Any()

    override fun attachPipeline(
        voiceManager: VoiceManager,
        bufferPool: AudioBufferPool,
        readyQueue: AudioBufferQueue,
        freeQueue: AudioBufferQueue,
        mixer: AudioMixer
    ) {
        synchronized(lifecycleLock) {
            this.voiceManager = voiceManager
            this.bufferPool = bufferPool
            this.readyQueue = readyQueue
            this.freeQueue = freeQueue
            this.mixer = mixer
            this.externalPipelineAttached = true
        }
    }

    override fun initialize() {
        synchronized(lifecycleLock) {
            if (released.get() || initialized.get()) return
            disconnectRecoveryDisabled.set(false)
            consecutiveRapidDisconnects = 0
            openNewStreamLocked()
            initialized.set(true)
            startProducerLoopIfStandaloneLocked()
        }
    }

    fun getAudioApi(): OboeAudioApi {
        return currentSession?.audioApi ?: streamDriver.getAudioApi()
    }

    fun onStreamDisconnected(reason: String = "disconnected") {
        synchronized(lifecycleLock) {
            if (!initialized.get() || released.get() || disconnectRecoveryDisabled.get()) return
            val nowMs = System.nanoTime() / 1_000_000L
            consecutiveRapidDisconnects = if ((nowMs - lastStreamOpenMs) <= RAPID_DISCONNECT_WINDOW_MS) {
                consecutiveRapidDisconnects + 1
            } else {
                1
            }
            if (consecutiveRapidDisconnects > MAX_CONSECUTIVE_RAPID_DISCONNECTS) {
                Log.w(TAG, "Audio stream (${getAudioApi().displayName}) disconnected $consecutiveRapidDisconnects times rapidly ($reason); disabling stream recreation")
                disconnectRecoveryDisabled.set(true)
                currentSession?.let { old -> streamDriver.closeStream(old) }
                currentSession = null
                return
            }
            Log.w(TAG, "Audio stream (${getAudioApi().displayName}) disconnected ($reason); recreating stream...")
            currentSession?.let { old ->
                streamDriver.closeStream(old)
            }
            openNewStreamLocked()
            streamRecreationCount.incrementAndGet()
        }
    }

    fun pumpStandaloneMixBlocks(count: Int = 1): Int {
        val session = currentSession ?: return 0
        var produced = 0
        for (i in 0 until count) {
            if (mixer.mixNextBlock(session.sampleRate, session.framesPerBuffer) != AudioBufferQueue.EMPTY) {
                produced++
            }
        }
        return produced
    }

    fun getCallbackStats(): OboeCallback? = activeCallback

    override fun playSound(event: SoundEvent): SoundHandle {
        if (!externalPipelineAttached) {
            val clip = WavSoundDecoder.decode(event.file, null)
                ?: WavSoundDecoder.decode(event.id, null)
                ?: WavSoundDecoder.generateSine(
                    frequencyHz = 440.0,
                    durationSeconds = 0.25,
                    sampleRate = currentSession?.sampleRate ?: 48000
                )
            val handle = voiceManager.spawnVoice(
                event = event,
                ownerModId = "tessellate",
                clip = clip,
                isMusic = (event.category == SoundCategory.MUSIC)
            )
            currentSession?.let { s ->
                mixer.mixNextBlock(s.sampleRate, s.framesPerBuffer)
            }
            return handle
        }
        return voiceManager.allocateHandle("tessellate")
    }

    override fun stopSound(handle: SoundHandle) {
        if (!externalPipelineAttached) {
            voiceManager.stopSound(handle.id)
        }
    }

    override fun stopAll() {
        if (!externalPipelineAttached) {
            voiceManager.stopAll()
        }
    }

    override fun setMasterVolume(volume: Float) {
        val clamped = volume.coerceIn(0.0f, 1.0f)
        masterVolume = clamped
        mixer.masterVolume = clamped
    }

    override fun getMasterVolume(): Float = masterVolume

    override fun getAudioCapabilities(): AudioCapabilities {
        val session = currentSession
        val api = getAudioApi()
        return AudioCapabilities(
            backendName = api.displayName,
            apiLevel = api.apiCode,
            sampleRate = session?.sampleRate ?: 44100,
            framesPerBuffer = session?.framesPerBuffer ?: 256,
            latencyMode = session?.latencyMode ?: LatencyMode.HIGH_LATENCY,
            maxVoices = maxHardwareVoices,
            supportedFormats = SoundRegistry.SUPPORTED_FORMATS
        )
    }

    override fun release() {
        synchronized(lifecycleLock) {
            if (released.getAndSet(true)) return
            initialized.set(false)
            standaloneMixerRunning.set(false)
            standaloneDispatcher?.shutdown()
            standaloneDispatcher = null
            currentSession?.let { streamDriver.closeStream(it) }
            currentSession = null
            activeCallback = null
        }
    }

    private fun openNewStreamLocked() {
        val channels = bufferPool.channels
        val callback = OboeCallback(
            voiceManager = voiceManager,
            bufferPool = bufferPool,
            readyQueue = readyQueue,
            freeQueue = freeQueue,
            channels = channels
        )
        activeCallback = callback

        lastStreamOpenMs = System.nanoTime() / 1_000_000L
        val session = streamDriver.openStream(callback) { reason ->
            onStreamDisconnected(reason)
        }
        currentSession = session
        mixer.updateConfiguration(
            sampleRate = session.sampleRate,
            framesPerBuffer = session.framesPerBuffer,
            channels = session.channels
        )

        // LatencyTuner runs ONLY on real AAudio streams; report truthful skipped status otherwise.
        latencyTunerStatus = when (session.audioApi) {
            OboeAudioApi.AAUDIO -> streamDriver.tuneLatency(session)
            OboeAudioApi.OPENSL_ES -> LatencyTunerStatus.SKIPPED_OPENSL_ES
            OboeAudioApi.AUDIO_TRACK,
            OboeAudioApi.AUDIO_TRACK_LOW_LATENCY,
            OboeAudioApi.UNSPECIFIED -> LatencyTunerStatus.SKIPPED_NON_AAUDIO
        }

        // Pre-fill half the pool so the callback starts cleanly without initial underruns
        val prefillCount = (bufferPool.slotCount / 2).coerceAtLeast(1)
        for (i in 0 until prefillCount) {
            mixer.mixNextBlock(session.sampleRate, session.framesPerBuffer)
        }
    }

    private fun startProducerLoopIfStandaloneLocked() {
        if (externalPipelineAttached) return
        val disp = standaloneDispatcher ?: AudioDispatcher().also { standaloneDispatcher = it }
        standaloneMixerRunning.set(true)
        disp.submit {
            while (standaloneMixerRunning.get() && !released.get()) {
                val session = currentSession
                if (session != null && !freeQueue.isEmpty()) {
                    var mixed = 0
                    while (!freeQueue.isEmpty() && mixed < bufferPool.slotCount) {
                        val idx = mixer.mixNextBlock(session.sampleRate, session.framesPerBuffer)
                        if (idx == AudioBufferQueue.EMPTY) break
                        mixed++
                    }
                }
                try {
                    Thread.sleep(2L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    companion object {
        private const val TAG = "Tessellate.Oboe"
        private const val RAPID_DISCONNECT_WINDOW_MS = 1000L
        const val MAX_CONSECUTIVE_RAPID_DISCONNECTS = 3

        fun createDefaultStreamDriver(context: Context): OboeStreamDriver {
            return if (NativeOboeBridge.isAvailable()) {
                NativeOboeStreamDriver(context)
            } else {
                AndroidOboeStreamDriver(context)
            }
        }
    }
}
