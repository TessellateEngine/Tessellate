package com.nitrous.tessellate.audio

import com.nitrous.tessellate.math.Vec3
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Configurable distance attenuation models for [SpatialAudioSystem].
 * Default is [INVERSE_SQUARE] per TDD-033.5 Part A1.
 */
enum class AttenuationModel(val wireName: String) {
    INVERSE_SQUARE("inverse_square"),
    LINEAR("linear"),
    EXPONENTIAL("exponential");

    companion object {
        fun fromWireName(raw: String?): AttenuationModel? {
            if (raw.isNullOrBlank()) return null
            val clean = raw.trim().lowercase()
            return entries.firstOrNull { it.wireName == clean }
        }
    }
}

data class AttenuationConfig(
    val model: AttenuationModel = AttenuationModel.INVERSE_SQUARE,
    val referenceDistance: Float = 1.0f,
    val rolloffFactor: Float = 1.0f,
    val defaultMaxDistance: Float = 32.0f
)

/**
 * Chunk-cached acoustic reverb zone derived from surrounding geometry.
 */
enum class ReverbZone(val wireName: String) {
    OPEN_SKY("open_sky"),
    INDOOR_ROOM("indoor_room"),
    ENCLOSED_CAVE("enclosed_cave")
}

/**
 * Benchmark-tunable criteria for classifying chunks into [ReverbZone]s.
 */
data class ReverbZoneCriteria(
    val enclosedRoofThreshold: Float = 0.75f,
    val caveWallThreshold: Float = 0.75f,
    val indoorWallThreshold: Float = 0.50f,
    val caveSkyLightThreshold: Float = 0.25f
)

/**
 * Geometry probe used to classify a chunk's acoustic [ReverbZone].
 */
data class ReverbGeometrySample(
    val roofCoverage: Float,       // 0.0 (open sky) to 1.0 (fully roofed)
    val wallCoverage: Float,       // 0.0 (no surrounding walls) to 1.0 (fully walled)
    val skyExposure: Float,        // 0.0 (deep underground/dark) to 1.0 (direct sky access)
    val isNaturalTerrain: Boolean  // true for cave/stone surround, false for constructed room walls
)

fun interface ReverbGeometryProbe {
    fun sampleChunkGeometry(chunkX: Int, chunkY: Int, chunkZ: Int): ReverbGeometrySample
}

/**
 * Listener camera transform snapshot used for spatial perception calculations.
 */
data class SpatialListenerState(
    val position: Vec3 = Vec3(0.0, 0.0, 0.0),
    val forward: Vec3 = Vec3(0.0, 0.0, -1.0),
    val right: Vec3 = Vec3(1.0, 0.0, 0.0),
    val up: Vec3 = Vec3(0.0, 1.0, 0.0)
) {
    companion object {
        fun fromPositionAndForward(position: Vec3, forward: Vec3, worldUp: Vec3 = Vec3(0.0, 1.0, 0.0)): SpatialListenerState {
            val f = forward.normalized().let {
                if (it.length() < 1e-6) Vec3(0.0, 0.0, -1.0) else it
            }
            val u = worldUp.normalized().let {
                if (it.length() < 1e-6) Vec3(0.0, 1.0, 0.0) else it
            }
            // right = forward x up (right-handed camera basis)
            val rx = f.y * u.z - f.z * u.y
            val ry = f.z * u.x - f.x * u.z
            val rz = f.x * u.y - f.y * u.x
            val r = Vec3(rx, ry, rz).normalized().let {
                if (it.length() < 1e-6) Vec3(1.0, 0.0, 0.0) else it
            }
            return SpatialListenerState(
                position = position.copyVector(),
                forward = f,
                right = r,
                up = u
            )
        }
    }
}

/**
 * Spatial perception output for a voice.
 *
 * Strictly separates three distinct values (TDD-033.5 Part A1):
 * - [vOriginal]: sound's original volume in `[0.0, 1.0]`
 * - [vEffective]: attenuated audible volume (`vOriginal * distanceAttenuation * occlusionAttenuation`)
 * - [sampleRateTier]: current processing quality tier (Part C; never conflated with volumes)
 */
data class SpatialEvaluation(
    val distance: Float,
    val dirX: Float,
    val dirY: Float,
    val dirZ: Float,
    val pan: Float,
    val distanceAttenuation: Float,
    val occlusionAttenuation: Float,
    val vOriginal: Float,
    val vEffective: Float,
    val reverbZone: ReverbZone,
    val sampleRateTier: Int
)

private data class ReverbChunkKey(val cx: Int, val cy: Int, val cz: Int)

/**
 * Core spatial perception layer for TDD-033.5 Part A1.
 *
 * Handles configurable distance attenuation (inverse-square default), stereo panning via dot product
 * with the listener camera right vector, chunk-cached reverb zone classification, and tickwise
 * listener-relative cache recomputation.
 */
class SpatialAudioSystem(
    val occlusionSystem: OcclusionSystem = OcclusionSystem(),
    @Volatile var attenuationConfig: AttenuationConfig = AttenuationConfig(),
    @Volatile var reverbCriteria: ReverbZoneCriteria = ReverbZoneCriteria(),
    @Volatile var reverbGeometryProbe: ReverbGeometryProbe? = null
) {
    private val reverbCache = ConcurrentHashMap<ReverbChunkKey, ReverbZone>()
    private val cachedReverbChunkCounter = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    var listenerState: SpatialListenerState = SpatialListenerState()
        private set

    @Volatile
    var spatialCacheDirty: Boolean = true
        private set

    @Volatile
    var tickRecomputeCount: Long = 0L
        private set

    fun updateListener(state: SpatialListenerState) {
        val prev = listenerState
        val moved = prev.position.x != state.position.x ||
            prev.position.y != state.position.y ||
            prev.position.z != state.position.z
        val rotated = prev.right.x != state.right.x ||
            prev.right.y != state.right.y ||
            prev.right.z != state.right.z ||
            prev.forward.x != state.forward.x ||
            prev.forward.y != state.forward.y ||
            prev.forward.z != state.forward.z

        listenerState = SpatialListenerState(
            position = state.position.copyVector(),
            forward = state.forward.normalized(),
            right = state.right.normalized(),
            up = state.up.normalized()
        )
        if (moved || rotated) {
            spatialCacheDirty = true
        }
        if (moved) {
            occlusionSystem.onListenerMoved(state.position)
        }
    }

    /**
     * Computes distance attenuation multiplier `A_distance ∈ [0.0, 1.0]`.
     * Defaults to inverse-square falloff (`ref^2 / (ref^2 + rolloff * (d - ref)^2)` for `d > ref`).
     */
    fun computeDistanceAttenuation(
        distance: Float,
        maxDistance: Float = attenuationConfig.defaultMaxDistance
    ): Float {
        if (!distance.isFinite() || distance <= 0.0f) return 1.0f
        val cfg = attenuationConfig
        val ref = cfg.referenceDistance.coerceAtLeast(0.05f)
        val rolloff = cfg.rolloffFactor.coerceAtLeast(0.0f)
        val safeMax = max(maxDistance, ref + 0.01f)

        return when (cfg.model) {
            AttenuationModel.INVERSE_SQUARE -> {
                if (distance <= ref) {
                    1.0f
                } else {
                    val delta = distance - ref
                    val denom = ref * ref + rolloff * delta * delta
                    ((ref * ref) / denom).coerceIn(0.0f, 1.0f)
                }
            }
            AttenuationModel.LINEAR -> {
                if (distance <= ref) {
                    1.0f
                } else if (distance >= safeMax) {
                    0.0f
                } else {
                    (1.0f - rolloff * ((distance - ref) / (safeMax - ref))).coerceIn(0.0f, 1.0f)
                }
            }
            AttenuationModel.EXPONENTIAL -> {
                if (distance <= ref) {
                    1.0f
                } else {
                    exp(-rolloff * ((distance - ref) / ref)).coerceIn(0.0f, 1.0f)
                }
            }
        }
    }

    /**
     * Computes stereo pan in `[-1.0, +1.0]` using dot product between normalized listener-to-source
     * direction vector and the listener camera's right vector.
     */
    fun computeStereoPan(
        listenerPos: Vec3,
        listenerRight: Vec3,
        sourcePos: Vec3?
    ): Float {
        if (sourcePos == null) return 0.0f
        val dx = sourcePos.x - listenerPos.x
        val dy = sourcePos.y - listenerPos.y
        val dz = sourcePos.z - listenerPos.z
        val dist = sqrt(dx * dx + dy * dy + dz * dz)
        if (dist < 1e-6) return 0.0f

        val rx = listenerRight.x
        val ry = listenerRight.y
        val rz = listenerRight.z
        val rLen = sqrt(rx * rx + ry * ry + rz * rz)
        if (rLen < 1e-6) return 0.0f

        val dot = (dx * rx + dy * ry + dz * rz) / (dist * rLen)
        return dot.toFloat().coerceIn(-1.0f, 1.0f)
    }

    /**
     * Returns cached [ReverbZone] for chunk `(chunkX, chunkY, chunkZ)` or classifies it via
     * [reverbGeometryProbe] / [overrideProbe] using [reverbCriteria].
     */
    fun getOrComputeReverbZone(
        chunkX: Int,
        chunkY: Int,
        chunkZ: Int,
        overrideProbe: ReverbGeometryProbe? = null
    ): ReverbZone {
        val key = ReverbChunkKey(chunkX, chunkY, chunkZ)
        reverbCache[key]?.let { return it }
        val probe = overrideProbe ?: reverbGeometryProbe ?: return ReverbZone.OPEN_SKY
        val sample = probe.sampleChunkGeometry(chunkX, chunkY, chunkZ)
        val classified = classifyReverbZone(sample, reverbCriteria)
        if (reverbCache.put(key, classified) == null) {
            cachedReverbChunkCounter.incrementAndGet()
        }
        return classified
    }

    fun getReverbZoneForWorldPos(worldPos: Vec3): ReverbZone {
        val cx = floor(worldPos.x / 16.0).toInt()
        val cy = floor(worldPos.y / 16.0).toInt()
        val cz = floor(worldPos.z / 16.0).toInt()
        return getOrComputeReverbZone(cx, cy, cz)
    }

    fun invalidateReverbChunk(chunkX: Int, chunkY: Int, chunkZ: Int) {
        if (reverbCache.remove(ReverbChunkKey(chunkX, chunkY, chunkZ)) != null) {
            cachedReverbChunkCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    fun invalidateAllReverbZones() {
        reverbCache.clear()
        cachedReverbChunkCounter.set(0)
    }

    fun getCachedReverbChunkCount(): Int = cachedReverbChunkCounter.get()

    fun onBlockChanged(wx: Int, wy: Int, wz: Int) {
        occlusionSystem.onBlockChanged(wx, wy, wz)
        invalidateReverbChunk(wx shr 4, wy shr 4, wz shr 4)
        spatialCacheDirty = true
    }

    fun onChunkChanged(chunkX: Int, chunkZ: Int) {
        occlusionSystem.onChunkChanged(chunkX, chunkZ)
        reverbCache.keys.removeIf { it.cx == chunkX && it.cz == chunkZ }
        spatialCacheDirty = true
    }

    fun onWorldGeometryChanged() {
        occlusionSystem.onWorldGeometryChanged()
        invalidateAllReverbZones()
        spatialCacheDirty = true
    }

    /**
     * Evaluates listener-relative perception for a single sound source without conflating
     * `V_original`, `V_effective`, and `sampleRateTier`.
     */
    fun evaluateSource(
        sourcePos: Vec3?,
        vOriginal: Float,
        maxDistance: Float,
        sampleRateTier: Int = 0
    ): SpatialEvaluation {
        val safeOriginal = vOriginal.coerceIn(0.0f, 1.0f)
        val listener = listenerState
        val listenerZone = getReverbZoneForWorldPos(listener.position)

        if (sourcePos == null) {
            return SpatialEvaluation(
                distance = 0.0f,
                dirX = 0.0f,
                dirY = 0.0f,
                dirZ = 0.0f,
                pan = 0.0f,
                distanceAttenuation = 1.0f,
                occlusionAttenuation = 1.0f,
                vOriginal = safeOriginal,
                vEffective = safeOriginal,
                reverbZone = listenerZone,
                sampleRateTier = sampleRateTier
            )
        }

        val dx = sourcePos.x - listener.position.x
        val dy = sourcePos.y - listener.position.y
        val dz = sourcePos.z - listener.position.z
        val distD = sqrt(dx * dx + dy * dy + dz * dz)
        val dist = distD.toFloat()
        val (nx, ny, nz) = if (distD > 1e-6) {
            Triple((dx / distD).toFloat(), (dy / distD).toFloat(), (dz / distD).toFloat())
        } else {
            Triple(0.0f, 0.0f, 0.0f)
        }

        val pan = computeStereoPan(listener.position, listener.right, sourcePos)
        val distAtten = computeDistanceAttenuation(dist, maxDistance)
        val occAtten = occlusionSystem.computeOcclusionAttenuation(listener.position, sourcePos)
        val vEffective = AtcSystem.computeEffectiveVolume(safeOriginal, distAtten, occAtten)

        return SpatialEvaluation(
            distance = dist,
            dirX = nx,
            dirY = ny,
            dirZ = nz,
            pan = pan,
            distanceAttenuation = distAtten,
            occlusionAttenuation = occAtten,
            vOriginal = safeOriginal,
            vEffective = vEffective,
            reverbZone = listenerZone,
            sampleRateTier = sampleRateTier
        )
    }

    /**
     * Tickwise recompute of listener-relative spatial perception for all active voices.
     * Also advances [OcclusionSystem.onTick].
     */
    fun recomputeTickwise(voices: List<ActiveVoice>, atcSystem: AtcSystem? = null) {
        val listener = listenerState
        occlusionSystem.onTick(listener.position)
        val listenerZone = getReverbZoneForWorldPos(listener.position)

        for (i in 0 until voices.size) {
            val v = voices[i]
            if (!v.isPlaying) continue
            val eval = evaluateSource(
                sourcePos = v.position,
                vOriginal = v.volume,
                maxDistance = v.maxDistance,
                sampleRateTier = v.sampleRateTier
            )
            v.distanceAttenuation = eval.distanceAttenuation
            v.occlusionAttenuation = eval.occlusionAttenuation
            v.vEffective = eval.vEffective
            v.stereoPan = eval.pan
            v.reverbZone = listenerZone
            atcSystem?.evaluateVoice(v)
        }
        spatialCacheDirty = false
        tickRecomputeCount++
    }

    companion object {
        fun classifyReverbZone(
            sample: ReverbGeometrySample,
            criteria: ReverbZoneCriteria = ReverbZoneCriteria()
        ): ReverbZone {
            val roof = sample.roofCoverage.coerceIn(0.0f, 1.0f)
            val wall = sample.wallCoverage.coerceIn(0.0f, 1.0f)
            val sky = sample.skyExposure.coerceIn(0.0f, 1.0f)

            return when {
                roof >= criteria.enclosedRoofThreshold &&
                    wall >= criteria.caveWallThreshold &&
                    (sample.isNaturalTerrain || sky <= criteria.caveSkyLightThreshold) -> {
                    ReverbZone.ENCLOSED_CAVE
                }
                roof >= criteria.enclosedRoofThreshold &&
                    wall >= criteria.indoorWallThreshold -> {
                    ReverbZone.INDOOR_ROOM
                }
                else -> ReverbZone.OPEN_SKY
            }
        }
    }
}
