package com.nitrous.tessellate.audio

import com.nitrous.tessellate.math.Vec3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

enum class SoundCategory(val wireName: String) {
    MUSIC("music"),
    SFX("sfx"),
    VOICE("voice"),
    AMBIENT("ambient");

    companion object {
        fun fromWireName(raw: String?): SoundCategory? {
            if (raw.isNullOrBlank()) return null
            val clean = raw.trim().lowercase()
            return entries.firstOrNull { it.wireName == clean }
        }
    }
}

enum class LatencyMode {
    LOW_LATENCY,
    HIGH_LATENCY
}

data class SoundEvent(
    val id: String,
    val file: String,
    val position: Vec3?,          // null = 2D (no spatialization)
    val volume: Float,             // 0.0 to 1.0
    val pitch: Float,              // 0.5 to 2.0
    val looping: Boolean,
    val category: SoundCategory,   // MUSIC, SFX, VOICE, AMBIENT
    val genre: SoundGenre = SoundGenre.inferFromCategory(category),
    val importance: Float = VoiceTieringSystem.DEFAULT_IMPORTANCE,
    val sumMixable: Boolean = true
)

data class SoundHandle(val id: Long, val ownerModId: String) {
    companion object {
        val INVALID = SoundHandle(-1L, "")
    }
}

data class AudioCapabilities(
    val backendName: String,        // e.g. "AudioTrack", "AudioTrack (Low Latency)", "AAudio", "OpenSL ES", or "Unspecified"
    val apiLevel: Int,              // Runtime-detected backend API
    val sampleRate: Int,            // Negotiated stream sample rate
    val framesPerBuffer: Int,       // Actual buffer size
    val latencyMode: LatencyMode,   // LOW_LATENCY, HIGH_LATENCY
    val maxVoices: Int,             // Engine voice pool cap
    val supportedFormats: List<String>
)

data class SoundDefinition(
    val id: String,
    val file: String,
    val category: SoundCategory = SoundCategory.SFX,
    val looping: Boolean = false,
    val maxDistance: Float = 16.0f,
    val ownerModId: String? = null,
    val durationSeconds: Double = 0.0,
    val genre: SoundGenre = SoundGenre.inferFromCategory(category),
    val importance: Float = VoiceTieringSystem.DEFAULT_IMPORTANCE,
    val sumMixable: Boolean = true
)

/**
 * Decoded interleaved or mono PCM float samples in range [-1.0, 1.0].
 */
class AudioClipData(
    val samples: FloatArray,
    val sampleRate: Int,
    val channels: Int
) {
    val frameCount: Int = if (channels > 0) samples.size / channels else 0
    val durationSeconds: Double = if (sampleRate > 0) frameCount.toDouble() / sampleRate.toDouble() else 0.0
}

fun interface SoundDecoder {
    fun decode(filePathOrId: String, rawBytes: ByteArray?): AudioClipData?
}

data class VoiceSnapshot(
    val handle: SoundHandle,
    val soundId: String,
    val position: Vec3?,
    val volume: Float,
    val pitch: Float,
    val looping: Boolean,
    val category: SoundCategory,
    val vEffective: Float = volume,
    val distanceAttenuation: Float = 1.0f,
    val occlusionAttenuation: Float = 1.0f,
    val stereoPan: Float = 0.0f,
    val reverbZone: ReverbZone = ReverbZone.OPEN_SKY,
    val sampleRateTier: Int = 0,
    val sampleRateTierHz: Int = SampleRateTier.TIER_48K.sampleRateHz,
    val isCulledByAtc: Boolean = false,
    val atcOverrideMode: AtcOverrideMode = AtcOverrideMode.NONE,
    val boost: Float = 1.0f,
    val genre: SoundGenre = SoundGenre.inferFromCategory(category),
    val importance: Float = VoiceTieringSystem.DEFAULT_IMPORTANCE,
    val sumMixable: Boolean = true,
    val voiceTier: VoiceTier = VoiceTier.TIER_0,
    val priorityScore: Float = 0.0f,
    val weightW: Float = 1.0f,
    val isSumMixed: Boolean = false,
    val sumMixGroupId: Long = 0L,
    val isProtectedPriority: Boolean = false
)

data class MusicStateSnapshot(
    val isPlaying: Boolean,
    val soundId: String?,
    val handle: SoundHandle?,
    val volume: Float,
    val looping: Boolean,
    val crossfadeSeconds: Float,
    val ownerModId: String?
)

data class MixerConfiguration(
    val sampleRate: Int = 48000,
    val framesPerBuffer: Int = 256,
    val channels: Int = 2,
    val bufferCount: Int = 8,
    val softClip: Boolean = true,
    val atcImplemented: Boolean = true,
    val sumMixingImplemented: Boolean = true,
    val adaptiveSampleRateImplemented: Boolean = true
)

data class VoiceBudgetConfig(
    val maxVoices: Int = DEFAULT_MAX_VOICES,
    val hardwareMaxVoices: Int = DEFAULT_MAX_VOICES
) {
    companion object {
        const val DEFAULT_MAX_VOICES = 64
    }
}

data class VoiceAllocationSnapshot(
    val activeCount: Int,
    val maxVoices: Int,
    val byCategory: Map<SoundCategory, Int>,
    val byMod: Map<String, Int>
)

/**
 * Pure-JVM RIFF/WAVE PCM decoder plus deterministic synthetic test waveforms (`builtin://sine`,
 * `builtin://noise`, `builtin://silence`) for pipeline verification and fallback synthesis.
 */
object WavSoundDecoder : SoundDecoder {

    override fun decode(filePathOrId: String, rawBytes: ByteArray?): AudioClipData? {
        if (rawBytes != null && rawBytes.size >= 44 && isWaveHeader(rawBytes)) {
            decodeWaveBytes(rawBytes)?.let { return it }
        }
        val lower = filePathOrId.trim().lowercase()
        return when {
            lower.startsWith("builtin://sine") || lower.contains("sine") -> {
                generateSine(frequencyHz = 440.0, durationSeconds = 0.25, sampleRate = 48000)
            }
            lower.startsWith("builtin://noise") || lower.contains("noise") -> {
                generateNoise(durationSeconds = 0.25, sampleRate = 48000)
            }
            lower.startsWith("builtin://silence") || lower.contains("silence") -> {
                generateSilence(durationSeconds = 0.25, sampleRate = 48000)
            }
            else -> null
        }
    }

    fun generateSine(
        frequencyHz: Double = 440.0,
        durationSeconds: Double = 0.5,
        sampleRate: Int = 48000,
        amplitude: Float = 0.5f
    ): AudioClipData {
        val frames = (durationSeconds * sampleRate).toInt().coerceAtLeast(1)
        val samples = FloatArray(frames)
        val omega = 2.0 * PI * frequencyHz / sampleRate.toDouble()
        for (i in 0 until frames) {
            samples[i] = (sin(omega * i) * amplitude).toFloat()
        }
        return AudioClipData(samples = samples, sampleRate = sampleRate, channels = 1)
    }

    fun generateNoise(
        durationSeconds: Double = 0.5,
        sampleRate: Int = 48000,
        amplitude: Float = 0.35f,
        seed: Int = 1337
    ): AudioClipData {
        val frames = (durationSeconds * sampleRate).toInt().coerceAtLeast(1)
        val samples = FloatArray(frames)
        val rng = Random(seed)
        for (i in 0 until frames) {
            samples[i] = ((rng.nextFloat() * 2f) - 1f) * amplitude
        }
        return AudioClipData(samples = samples, sampleRate = sampleRate, channels = 1)
    }

    fun generateSilence(
        durationSeconds: Double = 0.5,
        sampleRate: Int = 48000
    ): AudioClipData {
        val frames = (durationSeconds * sampleRate).toInt().coerceAtLeast(1)
        return AudioClipData(samples = FloatArray(frames), sampleRate = sampleRate, channels = 1)
    }

    private fun isWaveHeader(bytes: ByteArray): Boolean {
        return bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'A'.code.toByte() &&
            bytes[10] == 'V'.code.toByte() &&
            bytes[11] == 'E'.code.toByte()
    }

    fun decodeWaveBytes(bytes: ByteArray): AudioClipData? {
        if (bytes.size < 44 || !isWaveHeader(bytes)) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var audioFormat = 1
        var channels = 1
        var sampleRate = 48000
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0

        while (pos + 8 <= bytes.size) {
            val id0 = bytes[pos].toInt().toChar()
            val id1 = bytes[pos + 1].toInt().toChar()
            val id2 = bytes[pos + 2].toInt().toChar()
            val id3 = bytes[pos + 3].toInt().toChar()
            val chunkId = "$id0$id1$id2$id3"
            val chunkSize = buf.getInt(pos + 4)
            pos += 8
            if (chunkSize < 0 || pos + chunkSize > bytes.size) break
            when (chunkId) {
                "fmt " -> {
                    if (chunkSize >= 16) {
                        audioFormat = buf.getShort(pos).toInt() and 0xFFFF
                        channels = (buf.getShort(pos + 2).toInt() and 0xFFFF).coerceAtLeast(1)
                        sampleRate = buf.getInt(pos + 4).coerceAtLeast(8000)
                        bitsPerSample = buf.getShort(pos + 14).toInt() and 0xFFFF
                    }
                }
                "data" -> {
                    dataOffset = pos
                    dataSize = chunkSize
                    break
                }
            }
            pos += chunkSize + (chunkSize and 1)
        }

        if (dataOffset < 0 || dataSize <= 0) return null
        return when {
            audioFormat == 1 && bitsPerSample == 16 -> {
                val sampleCount = dataSize / 2
                val out = FloatArray(sampleCount)
                for (i in 0 until sampleCount) {
                    val s = buf.getShort(dataOffset + i * 2)
                    out[i] = s / 32768.0f
                }
                AudioClipData(out, sampleRate, channels)
            }
            audioFormat == 1 && bitsPerSample == 8 -> {
                val out = FloatArray(dataSize)
                for (i in 0 until dataSize) {
                    val u = bytes[dataOffset + i].toInt() and 0xFF
                    out[i] = (u - 128) / 128.0f
                }
                AudioClipData(out, sampleRate, channels)
            }
            audioFormat == 3 && bitsPerSample == 32 -> {
                val sampleCount = dataSize / 4
                val out = FloatArray(sampleCount)
                for (i in 0 until sampleCount) {
                    out[i] = buf.getFloat(dataOffset + i * 4).coerceIn(-1f, 1f)
                }
                AudioClipData(out, sampleRate, channels)
            }
            else -> null
        }
    }
}
