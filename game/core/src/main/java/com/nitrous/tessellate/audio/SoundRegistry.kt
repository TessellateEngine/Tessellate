package com.nitrous.tessellate.audio

import com.nitrous.tessellate.karmi.JsonAdapter
import com.nitrous.tessellate.karmi.JsonDataException
import com.nitrous.tessellate.karmi.Moshi
import com.nitrous.tessellate.karmi.Types
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Audio-owned registration registry for sound definitions and decoded PCM clips.
 * Deliberately separate from `tessellate.registerContent` (Part 4.6).
 */
class SoundRegistry(
    private val decoder: SoundDecoder = WavSoundDecoder,
    private val rawAssetLoader: ((String) -> ByteArray?)? = null
) {
    private val definitions = ConcurrentHashMap<String, SoundDefinition>()
    private val clips = ConcurrentHashMap<String, AudioClipData>()
    private val moshi = Moshi.Builder().build()
    private val mapType = Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
    private val mapAdapter: JsonAdapter<Map<String, Any?>> = moshi.adapter(mapType)

    fun registerBuiltIn(
        definition: SoundDefinition,
        clip: AudioClipData? = null
    ) {
        val key = normalizeId(definition.id)
        val resolvedClip = clip ?: decodeClip(definition.file, definition.id)
        val finalDef = if (definition.durationSeconds <= 0.0 && resolvedClip != null) {
            definition.copy(id = key, durationSeconds = resolvedClip.durationSeconds)
        } else {
            definition.copy(id = key)
        }
        definitions[key] = finalDef
        if (resolvedClip != null) {
            clips[key] = resolvedClip
        }
    }

    fun registerSoundJson(jsonString: String, callingModId: String): SoundDefinition {
        if (jsonString.isBlank()) {
            throw IllegalArgumentException("Sound registration JSON must not be blank.")
        }
        if (jsonString.toByteArray(Charsets.UTF_8).size > MAX_SOUND_JSON_BYTES) {
            throw IllegalArgumentException("Sound registration JSON exceeds maximum size.")
        }
        val parsed = try {
            mapAdapter.fromJson(jsonString)
        } catch (e: JsonDataException) {
            throw IllegalArgumentException("Invalid sound registration JSON: ${e.message}", e)
        } catch (e: IOException) {
            throw IllegalArgumentException("Invalid sound registration JSON: ${e.message}", e)
        } ?: throw IllegalArgumentException("Sound registration JSON parsed to null.")

        val rawId = (parsed["id"] as? String)?.trim().orEmpty()
        if (rawId.isEmpty()) {
            throw IllegalArgumentException("Sound registration requires non-empty 'id'.")
        }
        val canonicalId = normalizeId(rawId)
        val existing = definitions[canonicalId]
        if (existing != null && existing.ownerModId != null && existing.ownerModId != callingModId) {
            throw SecurityException("Cannot overwrite sound '$canonicalId' owned by '${existing.ownerModId}'.")
        }

        val rawFile = (parsed["file"] as? String)?.trim().orEmpty()
        if (rawFile.isEmpty()) {
            throw IllegalArgumentException("Sound registration '$canonicalId' requires non-empty 'file'.")
        }
        if (rawFile.contains("..") || rawFile.startsWith("/") || rawFile.startsWith("\\")) {
            throw IllegalArgumentException("Invalid sound file path '$rawFile'.")
        }

        val category = if (parsed.containsKey("category")) {
            val catRaw = parsed["category"] as? String
                ?: throw IllegalArgumentException("Invalid 'category' in sound registration '$canonicalId'.")
            SoundCategory.fromWireName(catRaw)
                ?: throw IllegalArgumentException("Unsupported audio category '$catRaw'. Expected music, sfx, voice, or ambient.")
        } else {
            SoundCategory.SFX
        }

        val looping = when (val loopVal = parsed["looping"]) {
            null -> false
            is Boolean -> loopVal
            else -> throw IllegalArgumentException("Invalid 'looping' boolean in sound registration '$canonicalId'.")
        }

        val maxDistance = when (val mdVal = parsed["max_distance"]) {
            null -> 16.0f
            is Number -> {
                val f = mdVal.toFloat()
                if (!f.isFinite() || f <= 0.0f) {
                    throw IllegalArgumentException("'max_distance' must be finite and > 0.")
                }
                f
            }
            else -> throw IllegalArgumentException("Invalid 'max_distance' in sound registration '$canonicalId'.")
        }

        val explicitDuration = when (val durVal = parsed["duration"]) {
            null -> null
            is Number -> {
                val d = durVal.toDouble()
                if (!d.isFinite() || d < 0.0) {
                    throw IllegalArgumentException("'duration' must be finite and >= 0.")
                }
                d
            }
            else -> throw IllegalArgumentException("Invalid 'duration' in sound registration '$canonicalId'.")
        }

        val genre = if (parsed.containsKey("genre")) {
            val gRaw = parsed["genre"] as? String
                ?: throw IllegalArgumentException("Invalid 'genre' in sound registration '$canonicalId'.")
            SoundGenre.fromWireName(gRaw)
                ?: throw IllegalArgumentException("Unsupported audio genre '$gRaw'.")
        } else {
            SoundGenre.inferFromCategory(category)
        }

        val importance = when (val impVal = parsed["importance"]) {
            null -> VoiceTieringSystem.DEFAULT_IMPORTANCE
            is Number -> {
                val f = impVal.toFloat()
                if (!f.isFinite()) {
                    throw IllegalArgumentException("'importance' must be finite.")
                }
                f.coerceIn(VoiceTieringSystem.MIN_IMPORTANCE, VoiceTieringSystem.MAX_IMPORTANCE)
            }
            else -> throw IllegalArgumentException("Invalid 'importance' in sound registration '$canonicalId'.")
        }

        val sumMixable = when (val smVal = parsed["sum_mixable"]) {
            null -> true
            is Boolean -> smVal
            else -> throw IllegalArgumentException("Invalid 'sum_mixable' boolean in sound registration '$canonicalId'.")
        }

        val decoded = decodeClip(rawFile, canonicalId)
        val duration = explicitDuration ?: decoded?.durationSeconds ?: 0.0
        val def = SoundDefinition(
            id = canonicalId,
            file = rawFile,
            category = category,
            looping = looping,
            maxDistance = maxDistance,
            ownerModId = callingModId,
            durationSeconds = duration,
            genre = genre,
            importance = importance,
            sumMixable = sumMixable
        )
        definitions[canonicalId] = def
        if (decoded != null) {
            clips[canonicalId] = decoded
        }
        return def
    }

    fun unregisterSound(id: String, callingModId: String): Boolean {
        val key = normalizeId(id)
        val existing = definitions[key] ?: return false
        if (existing.ownerModId != null && existing.ownerModId != callingModId) {
            throw SecurityException("Permission Denied: sound '$key' belongs to '${existing.ownerModId}'.")
        }
        definitions.remove(key)
        clips.remove(key)
        return true
    }

    fun getDefinition(id: String): SoundDefinition? = definitions[normalizeId(id)]

    fun getOrDecodeClip(id: String, fileFallback: String? = null): AudioClipData {
        val key = normalizeId(id)
        clips[key]?.let { return it }
        val def = definitions[key]
        val fileRef = def?.file ?: fileFallback ?: key
        val decoded = decodeClip(fileRef, key)
            ?: WavSoundDecoder.generateSine(frequencyHz = 440.0, durationSeconds = 0.25, sampleRate = 48000)
        clips[key] = decoded
        return decoded
    }

    fun getDurationSeconds(id: String): Double {
        val key = normalizeId(id)
        return definitions[key]?.durationSeconds ?: clips[key]?.durationSeconds ?: 0.0
    }

    fun getRegisteredSoundIds(): List<String> = definitions.keys.sorted()

    fun unregisterByMod(modId: String): Int {
        var removed = 0
        val iter = definitions.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (e.value.ownerModId == modId) {
                clips.remove(e.key)
                iter.remove()
                removed++
            }
        }
        return removed
    }

    fun clear() {
        definitions.clear()
        clips.clear()
    }

    private fun decodeClip(filePath: String, idHint: String): AudioClipData? {
        val bytes = try {
            rawAssetLoader?.invoke(filePath)
        } catch (_: Throwable) {
            null
        }
        return decoder.decode(filePath, bytes) ?: decoder.decode(idHint, bytes)
    }

    private fun normalizeId(id: String): String = id.trim().lowercase()

    companion object {
        const val MAX_SOUND_JSON_BYTES = 64 * 1024
        val SUPPORTED_FORMATS = listOf("OGG", "WAV")
    }
}
