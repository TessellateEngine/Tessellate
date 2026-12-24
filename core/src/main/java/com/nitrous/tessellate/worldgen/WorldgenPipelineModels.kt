package com.nitrous.tessellate.worldgen

import com.nitrous.tessellate.api.WorldgenPassCode
import com.nitrous.tessellate.registry.WorldGenPassDefinitionJson
import com.nitrous.tessellate.settings.ModSettingsIdNormalizer
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.World

/**
 * Atomic Lasagna generation stages (TDD-035c §2.1).
 * A pass belongs to exactly one stage; cross-stage passes are disallowed.
 */
enum class WorldgenStage(val wireName: String) {
    TERRAIN("terrain"),
    FEATURES("features"),
    STRUCTURES("structures"),
    STRUCTOIDS("structoids");

    companion object {
        fun fromWireName(raw: String?): WorldgenStage? {
            if (raw.isNullOrBlank()) return null
            val norm = raw.trim().lowercase()
            return entries.firstOrNull { it.wireName == norm }
        }
    }
}

/**
 * Allowed worldgen pass verbs (TDD-035c §2.2).
 * Explicitly excludes `intercept` — addon interception belongs to TDD-035f hooks.
 */
enum class WorldgenVerb(val wireName: String) {
    CREATE("create"),
    MODIFY("modify");

    companion object {
        fun fromWireName(raw: String?): WorldgenVerb? {
            if (raw.isNullOrBlank()) return null
            val norm = raw.trim().lowercase()
            return entries.firstOrNull { it.wireName == norm }
        }
    }
}

/**
 * Relative ordering constraint (`before` / `after`) declared against named passes.
 * Arbitrary fixed priority numbers are intentionally unsupported.
 */
data class PassOrderingConstraint(
    val before: List<String> = emptyList(),
    val after: List<String> = emptyList()
) {
    val hasConstraints: Boolean
        get() = before.isNotEmpty() || after.isNotEmpty()
}

/**
 * Pass-level write filters (declaration fields, not permissions).
 */
data class PassWriteFilters(
    val onlyBlocks: Set<String> = emptySet(),
    val exceptBlocks: Set<String> = emptySet(),
    val forceStructures: Boolean = false
)

/**
 * Unified pass model shared identically by BOTH JSON and Lua registration front doors (TDD-035c §2.8).
 */
data class WorldgenPassSpec(
    val fullId: String,
    val localId: String,
    val ownerModId: String,
    val stage: WorldgenStage,
    val verb: WorldgenVerb,
    val ordering: PassOrderingConstraint = PassOrderingConstraint(),
    val filters: PassWriteFilters = PassWriteFilters(),
    val registrationOrder: Long = 0L,
    val dataDrivenDefinition: WorldGenPassDefinitionJson? = null,
    val executor: ((writer: WorldgenBulkWriter, chunk: Chunk, world: World, columnContext: WorldGenColumnContext?) -> Unit)? = null
)

/**
 * Typed metadata returned by `worldgen.listPasses(stage?)`.
 */
data class PassInfo(
    val id: String,
    val ownerModId: String,
    val stage: WorldgenStage,
    val verb: WorldgenVerb,
    val before: List<String>,
    val after: List<String>,
    val onlyBlocks: Set<String>,
    val exceptBlocks: Set<String>,
    val forceStructures: Boolean
)

/**
 * Typed metadata returned by `worldgen.getOrdering(passId)`.
 */
data class OrderingInfo(
    val passId: String,
    val stage: WorldgenStage,
    val before: List<String>,
    val after: List<String>,
    val usesSlotFallback: Boolean
)

/**
 * Typed compat conflict record returned by `worldgen.getCompatConflicts(stage?)`.
 */
data class ConflictInfo(
    val stage: WorldgenStage,
    val code: WorldgenPassCode,
    val passIds: List<String>,
    val detail: String
)

/**
 * Typed block info returned by `worldgen.getBlock(x, y, z)`.
 */
data class BlockInfo(
    val x: Long,
    val y: Long,
    val z: Long,
    val blockId: String,
    val numericId: Short,
    val isStructure: Boolean,
    val isProtected: Boolean
)

/**
 * Immutable resolved execution plan for a single [WorldgenStage].
 * If [conflict] is non-null, this stage failed to build and [passes] is empty;
 * unrelated stages in [ResolvedWorldgenPipeline] remain unaffected.
 */
data class ResolvedStagePipeline(
    val stage: WorldgenStage,
    val passes: List<WorldgenPassSpec>,
    val conflict: ConflictInfo? = null
) {
    val failed: Boolean
        get() = conflict != null
}

/**
 * Immutable worldgen pipeline resolved once per world creation (TDD-035c §2.4).
 * Per-chunk generation walks these pre-resolved arrays and NEVER rebuilds the ordering graph.
 */
class ResolvedWorldgenPipeline(
    val stages: Map<WorldgenStage, ResolvedStagePipeline>
) {
    fun getStage(stage: WorldgenStage): ResolvedStagePipeline =
        stages[stage] ?: ResolvedStagePipeline(stage, emptyList(), null)

    fun isStageFailed(stage: WorldgenStage): Boolean = getStage(stage).failed

    fun getConflicts(stage: WorldgenStage? = null): List<ConflictInfo> {
        return if (stage != null) {
            listOfNotNull(stages[stage]?.conflict)
        } else {
            WorldgenStage.entries.mapNotNull { stages[it]?.conflict }
        }
    }

    fun getOrderedPasses(stage: WorldgenStage): List<WorldgenPassSpec> = getStage(stage).passes

    companion object {
        val EMPTY: ResolvedWorldgenPipeline = ResolvedWorldgenPipeline(
            WorldgenStage.entries.associateWith { ResolvedStagePipeline(it, emptyList(), null) }
        )

        /**
         * Canonicalizes a pass ID (`mod_id:pass_name`) using TDD-035b §2.5 rules.
         */
        fun normalizePassId(raw: String?): String? = ModSettingsIdNormalizer.normalizeFullId(raw)
    }
}
