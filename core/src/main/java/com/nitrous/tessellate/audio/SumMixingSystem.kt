package com.nitrous.tessellate.audio

import com.nitrous.tessellate.math.Vec3
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Player-configurable settings for sum-mixed voice aggregation (TDD-033.5 Part B3).
 */
data class SumMixConfig(
    /** Provisional near-each-other distance threshold in blocks (default 8.0). */
    val distanceThresholdBlocks: Float = DEFAULT_DISTANCE_THRESHOLD_BLOCKS,
    /** Minimum simultaneous voices required strictly (> 5 means at least 6). */
    val minSimultaneousVoicesExclusive: Int = DEFAULT_MIN_SIMULTANEOUS_EXCLUSIVE,
    /** Sanity ceiling to keep groups coherent and bounded. */
    val maxGroupSize: Int = DEFAULT_MAX_GROUP_SIZE,
    /** Dynamic centroid minimum distance (player setting, default 0 blocks). */
    val centroidMinDistanceBlocks: Float = DEFAULT_CENTROID_MIN_BLOCKS,
    /** Dynamic centroid maximum distance (player setting, default 60 blocks). */
    val centroidMaxDistanceBlocks: Float = DEFAULT_CENTROID_MAX_BLOCKS,
    /** Substantial stacked entity threshold that forces centroid approximation even inside min/max range. */
    val stackedEntityThreshold: Int = DEFAULT_STACKED_ENTITY_THRESHOLD
) {
    fun normalized(): SumMixConfig {
        val safeMin = centroidMinDistanceBlocks.coerceAtLeast(0.0f)
        val safeMax = centroidMaxDistanceBlocks.coerceAtLeast(safeMin)
        return copy(
            distanceThresholdBlocks = distanceThresholdBlocks.coerceAtLeast(0.5f),
            minSimultaneousVoicesExclusive = minSimultaneousVoicesExclusive.coerceAtLeast(1),
            maxGroupSize = maxGroupSize.coerceAtLeast(minSimultaneousVoicesExclusive + 1),
            centroidMinDistanceBlocks = safeMin,
            centroidMaxDistanceBlocks = safeMax,
            stackedEntityThreshold = stackedEntityThreshold.coerceAtLeast(minSimultaneousVoicesExclusive + 1)
        )
    }

    companion object {
        const val DEFAULT_DISTANCE_THRESHOLD_BLOCKS = 8.0f
        const val DEFAULT_MIN_SIMULTANEOUS_EXCLUSIVE = 5 // trigger is > 5 simultaneous
        const val DEFAULT_MAX_GROUP_SIZE = 64
        const val DEFAULT_CENTROID_MIN_BLOCKS = 0.0f
        const val DEFAULT_CENTROID_MAX_BLOCKS = 60.0f
        const val DEFAULT_STACKED_ENTITY_THRESHOLD = 12
    }
}

/**
 * Aggregated voice group produced by [SumMixingSystem].
 */
data class SumMixGroup(
    val groupId: Long,
    val representative: ActiveVoice,
    val members: List<ActiveVoice>,
    val centroid: Vec3,
    val listenerDistance: Float,
    val usesCentroidApproximation: Boolean,
    val combinedEffectiveVolume: Float
) {
    val memberCount: Int get() = members.size
}

/**
 * Result of partitioning active voices into individual voices vs sum-mixed groups.
 */
data class SumMixPlan(
    val individualVoices: List<ActiveVoice>,
    val sumMixedGroups: List<SumMixGroup>,
    val totalLogicalVoices: Int,
    val effectiveCallbackVoices: Int
)

private data class SpatialPartitionKey(
    val cellX: Int,
    val cellZ: Int,
    val soundId: String,
    val genre: SoundGenre
)

/**
 * Sum-mixed voice aggregation engine for TDD-033.5 Part B3.
 *
 * Trigger (THREE-PART — ALL MUST BE TRUE):
 * 1. Same spatial area (same occlusion cell / spatial partition).
 * 2. Near each other (distance threshold, provisional 8 blocks).
 * 3. More than 5 simultaneous AND "sane" (`sum_mixable == true`, matching sound/genre, bounded group size,
 *    actively playing and not ATC-culled).
 *
 * Dynamic centroid approximation:
 * - Below `centroidMinDistanceBlocks`: individual spatialization.
 * - Above `centroidMaxDistanceBlocks` OR substantial stacked entities (`>= stackedEntityThreshold`):
 *   collapsed group centroid approximation (1 effective callback voice for the group).
 * - Between min and max: individual spatialization unless stacked count meets the threshold.
 *
 * Limitation: aggregation reduces mixer/callback voice processing cost; it does not make millions of
 * logical sources free.
 */
class SumMixingSystem(
    initialConfig: SumMixConfig = SumMixConfig()
) {
    @Volatile
    var config: SumMixConfig = initialConfig.normalized()
        private set

    fun updateConfig(newConfig: SumMixConfig): SumMixConfig {
        val safe = newConfig.normalized()
        config = safe
        return safe
    }

    fun setCentroidRange(minBlocks: Float, maxBlocks: Float): SumMixConfig {
        return updateConfig(
            config.copy(
                centroidMinDistanceBlocks = minBlocks,
                centroidMaxDistanceBlocks = maxBlocks
            )
        )
    }

    fun setDistanceThreshold(blocks: Float): SumMixConfig {
        return updateConfig(config.copy(distanceThresholdBlocks = blocks))
    }

    /**
     * Partitions [voices] into individual voices and qualifying [SumMixGroup]s.
     * Updates each voice's [ActiveVoice.isSumMixed] and [ActiveVoice.sumMixGroupId] in place.
     */
    fun buildPlan(
        voices: List<ActiveVoice>,
        listenerPos: Vec3
    ): SumMixPlan {
        val cfg = config
        val individuals = ArrayList<ActiveVoice>(voices.size)
        val partitions = LinkedHashMap<SpatialPartitionKey, MutableList<ActiveVoice>>()

        // Reset prior grouping markers first
        for (i in 0 until voices.size) {
            val v = voices[i]
            v.isSumMixed = false
            v.sumMixGroupId = 0L
        }

        var logicalCount = 0
        for (i in 0 until voices.size) {
            val v = voices[i]
            if (!v.isPlaying || v.isCulledByAtc) continue
            logicalCount++

            val pos = v.position
            // Part 3 sanity & per-sound opt-out: must be positional, sum_mixable == true, non-UI
            if (pos == null || !v.sumMixable || v.genre == SoundGenre.UI) {
                individuals.add(v)
                continue
            }

            // Part 1: same spatial area (same occlusion cell / spatial partition)
            val key = SpatialPartitionKey(
                cellX = floor(pos.x).toInt(),
                cellZ = floor(pos.z).toInt(),
                soundId = v.soundId,
                genre = v.genre
            )
            partitions.getOrPut(key) { ArrayList() }.add(v)
        }

        val groups = ArrayList<SumMixGroup>()
        var nextGroupId = 1L
        var effectiveVoices = individuals.size

        for (bucket in partitions.values) {
            if (bucket.size <= cfg.minSimultaneousVoicesExclusive) {
                individuals.addAll(bucket)
                effectiveVoices += bucket.size
                continue
            }

            // Part 2: near each other (within distanceThresholdBlocks of anchor)
            val clusters = clusterByProximity(bucket, cfg.distanceThresholdBlocks, cfg.maxGroupSize)
            for (cluster in clusters) {
                if (cluster.size <= cfg.minSimultaneousVoicesExclusive) {
                    individuals.addAll(cluster)
                    effectiveVoices += cluster.size
                    continue
                }

                // Compute geometric centroid & RMS-like combined effective volume
                var sx = 0.0
                var sy = 0.0
                var sz = 0.0
                var sumEnergySq = 0.0
                var rep = cluster[0]
                for (m in cluster) {
                    val mp = m.position!!
                    sx += mp.x
                    sy += mp.y
                    sz += mp.z
                    val eff = m.vEffective.coerceIn(0.0f, 1.0f)
                    sumEnergySq += (eff * eff).toDouble()
                    if (m.priorityScore > rep.priorityScore) {
                        rep = m
                    }
                }
                val invN = 1.0 / cluster.size.toDouble()
                val centroid = Vec3(sx * invN, sy * invN, sz * invN)
                val dx = centroid.x - listenerPos.x
                val dy = centroid.y - listenerPos.y
                val dz = centroid.z - listenerPos.z
                val dist = sqrt(dx * dx + dy * dy + dz * dz).toFloat()

                // Dynamic centroid rule:
                // - dist < min: individual spatialization
                // - dist > max OR substantial stacked entities: centroid approximation
                // - between min and max: individual spatialization unless stacked count meets threshold
                val useCentroid = when {
                    dist < cfg.centroidMinDistanceBlocks -> false
                    dist >= cfg.centroidMaxDistanceBlocks -> true
                    cluster.size >= cfg.stackedEntityThreshold -> true
                    else -> false
                }

                val gid = nextGroupId++
                for (m in cluster) {
                    m.isSumMixed = useCentroid
                    m.sumMixGroupId = if (useCentroid) gid else 0L
                }

                val combinedEff = min(1.0, sqrt(sumEnergySq)).toFloat()
                if (useCentroid) {
                    groups.add(
                        SumMixGroup(
                            groupId = gid,
                            representative = rep,
                            members = cluster,
                            centroid = centroid,
                            listenerDistance = dist,
                            usesCentroidApproximation = true,
                            combinedEffectiveVolume = combinedEff
                        )
                    )
                    effectiveVoices += 1
                } else {
                    // Track metadata on the plan but preserve individual spatialization
                    groups.add(
                        SumMixGroup(
                            groupId = gid,
                            representative = rep,
                            members = cluster,
                            centroid = centroid,
                            listenerDistance = dist,
                            usesCentroidApproximation = false,
                            combinedEffectiveVolume = combinedEff
                        )
                    )
                    individuals.addAll(cluster)
                    effectiveVoices += cluster.size
                }
            }
        }

        return SumMixPlan(
            individualVoices = individuals,
            sumMixedGroups = groups,
            totalLogicalVoices = logicalCount,
            effectiveCallbackVoices = effectiveVoices
        )
    }

    private fun clusterByProximity(
        voices: List<ActiveVoice>,
        threshold: Float,
        maxGroupSize: Int
    ): List<List<ActiveVoice>> {
        val thresholdSq = (threshold * threshold).toDouble()
        val visited = BooleanArray(voices.size)
        val clusters = ArrayList<List<ActiveVoice>>()

        for (i in voices.indices) {
            if (visited[i]) continue
            val anchorPos = voices[i].position ?: continue
            val cluster = ArrayList<ActiveVoice>()
            visited[i] = true
            cluster.add(voices[i])

            for (j in i + 1 until voices.size) {
                if (visited[j] || cluster.size >= maxGroupSize) continue
                val otherPos = voices[j].position ?: continue
                val dx = otherPos.x - anchorPos.x
                val dy = otherPos.y - anchorPos.y
                val dz = otherPos.z - anchorPos.z
                val dSq = dx * dx + dy * dy + dz * dz
                if (dSq <= thresholdSq) {
                    visited[j] = true
                    cluster.add(voices[j])
                }
            }
            clusters.add(cluster)
        }
        return clusters
    }
}
