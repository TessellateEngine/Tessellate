package com.nitrous.tessellate.worldgen

import com.nitrous.tessellate.api.ApiResult
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.api.WorldgenPassCode
import com.nitrous.tessellate.registry.WorldGenPassDefinitionJson
import com.nitrous.tessellate.settings.ModSettingsIdNormalizer
import com.nitrous.tessellate.karmi.Moshi
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class ChunkCoords(val cx: Int, val cz: Int)

data class RegionBounds(
    val minX: Int,
    val minY: Int,
    val minZ: Int,
    val maxX: Int,
    val maxY: Int,
    val maxZ: Int
)

data class PassMetadata(
    val id: String,
    val ownerModId: String,
    val stage: String,
    val verb: String,
    val before: List<String>,
    val after: List<String>,
    val cancelled: Boolean,
    val writeCount: Int,
    val forceStructures: Boolean
)

data class StructureInfo(
    val structureId: String,
    val type: String,
    val bounds: RegionBounds
)

data class RegionInfo(
    val minCx: Int,
    val minCz: Int,
    val maxCx: Int,
    val maxCz: Int
)

data class PassCompletePayload(
    val passId: String,
    val stage: String,
    val writes: Int,
    val durationMs: Double
)

data class StageCompletePayload(
    val stage: String,
    val passesCompleted: Int,
    val durationMs: Double
)

data class ActiveWorldgenContext(
    val seed: Long,
    val cx: Int,
    val cz: Int,
    val chunkSize: Int,
    val bounds: RegionBounds,
    val currentPassId: String,
    val currentStage: String,
    val budgetRemaining: Int
)

/**
 * Atomic Lasagna pass registration, ordering graph resolution, and compat conflict manager
 * (TDD-035c §2.1–§2.8).
 *
 * - Passes are registered during mod initialization (`registerPass`).
 * - Both JSON and Lua front doors build the exact same [WorldgenPassSpec] object.
 * - Ordering graph resolves **once** per world creation into an immutable [ResolvedWorldgenPipeline].
 * - Ordering conflicts/cycles fail **only the affected stage**; unrelated stages still generate.
 */
class WorldgenPipelineManager {

    private val lock = Any()
    private val passes = LinkedHashMap<String, WorldgenPassSpec>()
    private var nextRegistrationOrder: Long = 1L

    @Volatile
    private var lastConflictsByStage: Map<WorldgenStage, ConflictInfo> = emptyMap()

    // TDD-035.3 runtime worldgen introspection, cancellation, structures, and lifecycle hooks
    private val cancelledPasses = ConcurrentHashMap.newKeySet<String>()
    private val passWriteCounts = ConcurrentHashMap<String, Int>()
    private val generatedChunks = ConcurrentHashMap.newKeySet<Long>()
    private val structuresById = ConcurrentHashMap<String, StructureInfo>()
    private val passCompleteCallbacks = ConcurrentHashMap<String, CopyOnWriteArrayList<(PassCompletePayload) -> Unit>>()
    private val stageCompleteCallbacks = ConcurrentHashMap<String, CopyOnWriteArrayList<(StageCompletePayload) -> Unit>>()
    private val activeContextTL = ThreadLocal<ActiveWorldgenContext?>()
    @Volatile
    private var lastKnownSeed: Long? = null
    @Volatile
    private var lastKnownChunkSize: Int = 16
    @Volatile
    private var lastKnownStageOrder: List<String> = WorldgenStage.entries.map { it.wireName }
    @Volatile
    private var generatedMinCx: Int = Int.MAX_VALUE
    @Volatile
    private var generatedMaxCx: Int = Int.MIN_VALUE
    @Volatile
    private var generatedMinCz: Int = Int.MAX_VALUE
    @Volatile
    private var generatedMaxCz: Int = Int.MIN_VALUE

    private val mapAdapter = Moshi.Builder().build().adapter(Map::class.java)

    fun clear() {
        synchronized(lock) {
            passes.clear()
            nextRegistrationOrder = 1L
            lastConflictsByStage = emptyMap()
        }
        cancelledPasses.clear()
        passWriteCounts.clear()
        generatedChunks.clear()
        structuresById.clear()
        passCompleteCallbacks.clear()
        stageCompleteCallbacks.clear()
        activeContextTL.remove()
        lastKnownSeed = null
        generatedMinCx = Int.MAX_VALUE
        generatedMaxCx = Int.MIN_VALUE
        generatedMinCz = Int.MAX_VALUE
        generatedMaxCz = Int.MIN_VALUE
    }

    fun unregisterMod(modId: String) {
        val normMod = ModSettingsIdNormalizer.normalizeSegment(modId) ?: return
        synchronized(lock) {
            val iter = passes.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().value.ownerModId == normMod) {
                    iter.remove()
                }
            }
        }
    }

    /**
     * Parses a JSON pass definition into the unified [WorldgenPassSpec] model and registers it.
     */
    fun registerPassFromJson(
        callerModId: String,
        passJson: String,
        hasPassRegisterCap: () -> Boolean,
        hasOrderDeclareCap: () -> Boolean,
        executor: ((writer: WorldgenBulkWriter, chunk: com.nitrous.tessellate.world.Chunk, world: com.nitrous.tessellate.world.World, columnContext: WorldGenColumnContext?) -> Unit)? = null
    ): ApiResult {
        val parsed = try {
            @Suppress("UNCHECKED_CAST")
            mapAdapter.fromJson(passJson) as? Map<String, Any?>
        } catch (t: Throwable) {
            return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Malformed pass JSON: ${t.message}")
        } ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Pass JSON must be an object.")

        return registerPassFromMap(
            callerModId = callerModId,
            raw = parsed,
            hasPassRegisterCap = hasPassRegisterCap,
            hasOrderDeclareCap = hasOrderDeclareCap,
            executor = executor
        )
    }

    /**
     * Converts a data-driven [WorldGenPassDefinitionJson] into the exact same [WorldgenPassSpec]
     * used by Lua dynamic pass registration (TDD-035c §2.8).
     */
    fun fromDataDrivenDefinition(
        def: WorldGenPassDefinitionJson,
        stage: WorldgenStage = WorldgenStage.TERRAIN,
        verb: WorldgenVerb = WorldgenVerb.MODIFY,
        before: List<String> = emptyList(),
        after: List<String> = emptyList(),
        forceStructures: Boolean = false
    ): WorldgenPassSpec? {
        val normFull = ModSettingsIdNormalizer.normalizeFullId(def.id) ?: return null
        val owner = normFull.substringBefore(ModSettingsIdNormalizer.SEPARATOR)
        val local = normFull.substringAfter(ModSettingsIdNormalizer.SEPARATOR)
        val onlySet = def.replaceBlockId?.takeIf { it.isNotBlank() }?.let { setOf(it.trim().lowercase()) } ?: emptySet()
        return WorldgenPassSpec(
            fullId = normFull,
            localId = local,
            ownerModId = owner,
            stage = stage,
            verb = verb,
            ordering = PassOrderingConstraint(
                before = before.mapNotNull { normalizePassRef(owner, it) },
                after = after.mapNotNull { normalizePassRef(owner, it) }
            ),
            filters = PassWriteFilters(
                onlyBlocks = onlySet,
                exceptBlocks = emptySet(),
                forceStructures = forceStructures
            ),
            dataDrivenDefinition = def
        )
    }

    fun registerPassFromMap(
        callerModId: String,
        raw: Map<String, Any?>,
        hasPassRegisterCap: () -> Boolean,
        hasOrderDeclareCap: () -> Boolean,
        executor: ((writer: WorldgenBulkWriter, chunk: com.nitrous.tessellate.world.Chunk, world: com.nitrous.tessellate.world.World, columnContext: WorldGenColumnContext?) -> Unit)? = null
    ): ApiResult {
        if (!hasPassRegisterCap()) {
            return ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability 'worldgen.pass.register' required.")
        }
        val normOwner = ModSettingsIdNormalizer.normalizeSegment(callerModId)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid caller mod ID '$callerModId'.")

        val rawLocalId = raw["id"]?.toString()?.trim().orEmpty()
        val fullId = if (rawLocalId.contains(ModSettingsIdNormalizer.SEPARATOR)) {
            val normalized = ModSettingsIdNormalizer.normalizeFullId(rawLocalId)
                ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid pass ID '$rawLocalId'.")
            val idOwner = normalized.substringBefore(ModSettingsIdNormalizer.SEPARATOR)
            if (idOwner != normOwner) {
                return ApiResult.of(
                    WorldgenPassCode.OWNER_MISMATCH,
                    "Mod '$normOwner' cannot register pass under namespace '$idOwner'."
                )
            }
            normalized
        } else {
            ModSettingsIdNormalizer.buildNamespacedId(normOwner, rawLocalId)
                ?: return ApiResult.of(
                    WorldgenPassCode.INVALID_PASS_ID,
                    "Invalid pass ID '$rawLocalId' for mod '$normOwner'."
                )
        }
        val localId = fullId.substringAfter(ModSettingsIdNormalizer.SEPARATOR)

        val rawStage = raw["stage"]?.toString()
        val stage = WorldgenStage.fromWireName(rawStage)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_STAGE, "Unknown worldgen stage '$rawStage'.")

        val rawVerb = raw["verb"]?.toString()
        val verb = WorldgenVerb.fromWireName(rawVerb)
            ?: return ApiResult.of(
                WorldgenPassCode.INVALID_VERB,
                "Invalid worldgen verb '$rawVerb' (allowed: create, modify; intercept is disallowed)."
            )

        val beforeList = readStringList(raw["before"], normOwner)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid pass reference in 'before'.")
        val afterList = readStringList(raw["after"], normOwner)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid pass reference in 'after'.")

        if ((beforeList.isNotEmpty() || afterList.isNotEmpty()) && !hasOrderDeclareCap()) {
            return ApiResult.of(
                ApiResultCode.NO_PERMISSION,
                "Capability 'worldgen.order.declare' required to declare before/after ordering."
            )
        }

        val onlyBlocks = readRawStringList(raw["onlyBlocks"] ?: raw["only_blocks"])
            .map { it.lowercase() }.toSet()
        val exceptBlocks = readRawStringList(raw["exceptBlocks"] ?: raw["except_blocks"])
            .map { it.lowercase() }.toSet()
        val forceStructures = (raw["forceStructures"] ?: raw["force_structures"]) as? Boolean ?: false

        val spec = WorldgenPassSpec(
            fullId = fullId,
            localId = localId,
            ownerModId = normOwner,
            stage = stage,
            verb = verb,
            ordering = PassOrderingConstraint(before = beforeList, after = afterList),
            filters = PassWriteFilters(
                onlyBlocks = onlyBlocks,
                exceptBlocks = exceptBlocks,
                forceStructures = forceStructures
            ),
            executor = executor
        )
        return registerPassSpec(spec, hasPassRegisterCap = { true }, hasOrderDeclareCap = { true })
    }

    /**
     * Registers a pre-built [WorldgenPassSpec] directly (used by tests & Kotlin front doors).
     */
    fun registerPassSpec(
        spec: WorldgenPassSpec,
        hasPassRegisterCap: () -> Boolean = { true },
        hasOrderDeclareCap: () -> Boolean = { true }
    ): ApiResult {
        if (!hasPassRegisterCap()) {
            return ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability 'worldgen.pass.register' required.")
        }
        val normFull = ModSettingsIdNormalizer.normalizeFullId(spec.fullId)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid pass ID '${spec.fullId}'.")
        val normOwner = ModSettingsIdNormalizer.normalizeSegment(spec.ownerModId)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid owner mod ID '${spec.ownerModId}'.")
        if (normFull.substringBefore(ModSettingsIdNormalizer.SEPARATOR) != normOwner) {
            return ApiResult.of(WorldgenPassCode.OWNER_MISMATCH, "Pass ID '$normFull' does not match owner '$normOwner'.")
        }
        if (spec.ordering.hasConstraints && !hasOrderDeclareCap()) {
            return ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability 'worldgen.order.declare' required.")
        }

        val normBefore = spec.ordering.before.mapNotNull { normalizePassRef(normOwner, it) }
        val normAfter = spec.ordering.after.mapNotNull { normalizePassRef(normOwner, it) }
        if (normBefore.size != spec.ordering.before.size || normAfter.size != spec.ordering.after.size) {
            return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid pass reference in ordering constraints.")
        }

        // Self-ordering contradiction caught immediately at registration
        if (normBefore.contains(normFull) || normAfter.contains(normFull)) {
            return ApiResult.of(WorldgenPassCode.ORDERING_CYCLE, "Pass '$normFull' cannot order itself.")
        }

        synchronized(lock) {
            if (passes.containsKey(normFull)) {
                return ApiResult.of(WorldgenPassCode.DUPLICATE_PASS_ID, "Duplicate pass ID '$normFull'.")
            }
            val canonical = spec.copy(
                fullId = normFull,
                localId = normFull.substringAfter(ModSettingsIdNormalizer.SEPARATOR),
                ownerModId = normOwner,
                ordering = PassOrderingConstraint(before = normBefore, after = normAfter),
                registrationOrder = nextRegistrationOrder++
            )
            passes[normFull] = canonical
        }
        return ApiResult.OK
    }

    fun removePass(
        callerModId: String,
        passId: String,
        hasCrossModCap: () -> Boolean
    ): ApiResult {
        val normOwner = ModSettingsIdNormalizer.normalizeSegment(callerModId)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid caller mod ID '$callerModId'.")
        val normPassId = normalizePassRef(normOwner, passId)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid pass ID '$passId'.")

        synchronized(lock) {
            val existing = passes[normPassId]
                ?: return ApiResult.of(WorldgenPassCode.PASS_NOT_FOUND, "Pass '$normPassId' not found.")
            if (existing.ownerModId != normOwner && !hasCrossModCap()) {
                return ApiResult.of(
                    WorldgenPassCode.OWNER_MISMATCH,
                    "Mod '$normOwner' cannot remove pass '$normPassId' owned by '${existing.ownerModId}'."
                )
            }
            passes.remove(normPassId)
        }
        return ApiResult.OK
    }

    fun setOrdering(
        callerModId: String,
        passId: String,
        before: List<String>,
        after: List<String>,
        hasOrderDeclareCap: () -> Boolean,
        hasCrossModCap: () -> Boolean
    ): ApiResult {
        if (!hasOrderDeclareCap()) {
            return ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability 'worldgen.order.declare' required.")
        }
        val normOwner = ModSettingsIdNormalizer.normalizeSegment(callerModId)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid caller mod ID '$callerModId'.")
        val normPassId = normalizePassRef(normOwner, passId)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid pass ID '$passId'.")

        val normBefore = before.mapNotNull { normalizePassRef(normOwner, it) }
        val normAfter = after.mapNotNull { normalizePassRef(normOwner, it) }
        if (normBefore.size != before.size || normAfter.size != after.size) {
            return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid pass reference in ordering.")
        }
        if (normBefore.contains(normPassId) || normAfter.contains(normPassId)) {
            return ApiResult.of(WorldgenPassCode.ORDERING_CYCLE, "Pass '$normPassId' cannot order itself.")
        }
        val directOverlap = normBefore.intersect(normAfter.toSet())
        if (directOverlap.isNotEmpty()) {
            return ApiResult.of(
                WorldgenPassCode.ORDERING_CONFLICT,
                "Pass '$normPassId' declares both before and after for $directOverlap."
            )
        }

        synchronized(lock) {
            val existing = passes[normPassId]
                ?: return ApiResult.of(WorldgenPassCode.PASS_NOT_FOUND, "Pass '$normPassId' not found.")
            if (existing.ownerModId != normOwner && !hasCrossModCap()) {
                return ApiResult.of(
                    WorldgenPassCode.OWNER_MISMATCH,
                    "Mod '$normOwner' cannot reorder pass '$normPassId' owned by '${existing.ownerModId}'."
                )
            }
            passes[normPassId] = existing.copy(
                ordering = PassOrderingConstraint(before = normBefore, after = normAfter)
            )
        }
        return ApiResult.OK
    }

    fun getOrdering(passId: String, callerModId: String? = null): QueryResult<OrderingInfo> {
        val normPassId = if (passId.contains(ModSettingsIdNormalizer.SEPARATOR) || callerModId == null) {
            ModSettingsIdNormalizer.normalizeFullId(passId)
        } else {
            normalizePassRef(callerModId, passId)
        } ?: return QueryResult.err(WorldgenPassCode.INVALID_PASS_ID, "Invalid pass ID '$passId'.")

        val spec = synchronized(lock) { passes[normPassId] }
            ?: return QueryResult.err(WorldgenPassCode.PASS_NOT_FOUND, "Pass '$normPassId' not found.")
        return QueryResult.ok(
            OrderingInfo(
                passId = spec.fullId,
                stage = spec.stage,
                before = spec.ordering.before,
                after = spec.ordering.after,
                usesSlotFallback = !spec.ordering.hasConstraints
            )
        )
    }

    fun listPasses(stage: WorldgenStage? = null): QueryResult<List<PassInfo>> {
        val list = synchronized(lock) {
            passes.values
                .asSequence()
                .filter { stage == null || it.stage == stage }
                .sortedWith(compareBy<WorldgenPassSpec> { it.stage.ordinal }.thenBy { it.registrationOrder })
                .map {
                    PassInfo(
                        id = it.fullId,
                        ownerModId = it.ownerModId,
                        stage = it.stage,
                        verb = it.verb,
                        before = it.ordering.before,
                        after = it.ordering.after,
                        onlyBlocks = it.filters.onlyBlocks,
                        exceptBlocks = it.filters.exceptBlocks,
                        forceStructures = it.filters.forceStructures
                    )
                }
                .toList()
        }
        return QueryResult.ok(list)
    }

    fun getCompatConflicts(stage: WorldgenStage? = null): QueryResult<List<ConflictInfo>> {
        val current = lastConflictsByStage
        val out = if (stage != null) {
            listOfNotNull(current[stage])
        } else {
            WorldgenStage.entries.mapNotNull { current[it] }
        }
        return QueryResult.ok(out)
    }

    fun getAllStructures(): List<StructureInfo> {
        return structuresById.values.sortedBy { it.structureId }
    }

    fun getStructureById(id: String): StructureInfo? {
        return structuresById[id.trim().lowercase()]
    }

    // --- TDD-035.3 §3 Worldgen Queries, Cancellation, Structures, and Lifecycle Hooks ---

    fun setActivePassContext(ctx: ActiveWorldgenContext) {
        lastKnownSeed = ctx.seed
        lastKnownChunkSize = ctx.chunkSize
        activeContextTL.set(ctx)
    }

    fun clearActivePassContext() {
        activeContextTL.remove()
    }

    fun setDefaultSeed(seed: Long) {
        lastKnownSeed = seed
    }

    fun getSeed(): QueryResult<Long> {
        val s = activeContextTL.get()?.seed ?: lastKnownSeed
            ?: return QueryResult.err(WorldgenPassCode.INVALID_STAGE, "No active worldgen seed available.")
        return QueryResult.ok(s)
    }

    fun getChunkCoords(): QueryResult<ChunkCoords> {
        val ctx = activeContextTL.get()
            ?: return QueryResult.err(WorldgenPassCode.INVALID_STAGE, "No active worldgen pass context.")
        return QueryResult.ok(ChunkCoords(ctx.cx, ctx.cz))
    }

    fun getChunkSize(): QueryResult<Int> {
        return QueryResult.ok(activeContextTL.get()?.chunkSize ?: lastKnownChunkSize)
    }

    fun getChunkBounds(): QueryResult<RegionBounds> {
        val ctx = activeContextTL.get()
            ?: return QueryResult.err(WorldgenPassCode.INVALID_STAGE, "No active worldgen pass context.")
        return QueryResult.ok(ctx.bounds)
    }

    fun getCurrentPass(): QueryResult<String> {
        val ctx = activeContextTL.get()
            ?: return QueryResult.err(WorldgenPassCode.INVALID_STAGE, "No active worldgen pass context.")
        return QueryResult.ok(ctx.currentPassId)
    }

    fun getCurrentStage(): QueryResult<String> {
        val ctx = activeContextTL.get()
            ?: return QueryResult.err(WorldgenPassCode.INVALID_STAGE, "No active worldgen pass context.")
        return QueryResult.ok(ctx.currentStage)
    }

    fun getStageList(): QueryResult<List<String>> {
        return QueryResult.ok(WorldgenStage.entries.map { it.wireName })
    }

    fun getStageOrder(): QueryResult<List<String>> {
        return QueryResult.ok(lastKnownStageOrder)
    }

    fun getBudgetRemaining(): QueryResult<Int> {
        val ctx = activeContextTL.get()
            ?: return QueryResult.err(WorldgenPassCode.INVALID_STAGE, "No active worldgen pass context.")
        return QueryResult.ok(ctx.budgetRemaining)
    }

    fun recordPassWriteCount(passId: String, writes: Int) {
        val norm = ModSettingsIdNormalizer.normalizeFullId(passId) ?: passId.trim().lowercase()
        passWriteCounts[norm] = writes.coerceAtLeast(0)
    }

    fun getPassWriteCount(passId: String, callerModId: String? = null): QueryResult<Int> {
        val norm = resolvePassId(passId, callerModId)
            ?: return QueryResult.err(WorldgenPassCode.INVALID_PASS_ID, "Invalid pass ID '$passId'.")
        return QueryResult.ok(passWriteCounts[norm] ?: 0)
    }

    fun getPassMetadata(passId: String, callerModId: String? = null): QueryResult<PassMetadata> {
        val norm = resolvePassId(passId, callerModId)
            ?: return QueryResult.err(WorldgenPassCode.INVALID_PASS_ID, "Invalid pass ID '$passId'.")
        val spec = synchronized(lock) { passes[norm] }
            ?: return QueryResult.err(WorldgenPassCode.PASS_NOT_FOUND, "Pass '$norm' not found.")
        return QueryResult.ok(
            PassMetadata(
                id = spec.fullId,
                ownerModId = spec.ownerModId,
                stage = spec.stage.wireName,
                verb = spec.verb.wireName,
                before = spec.ordering.before,
                after = spec.ordering.after,
                cancelled = cancelledPasses.contains(spec.fullId),
                writeCount = passWriteCounts[spec.fullId] ?: 0,
                forceStructures = spec.filters.forceStructures
            )
        )
    }

    fun getPassesForStage(stageWire: String): QueryResult<List<String>> {
        val stage = WorldgenStage.fromWireName(stageWire)
            ?: return QueryResult.err(WorldgenPassCode.INVALID_STAGE, "Unknown worldgen stage '$stageWire'.")
        val ids = synchronized(lock) {
            passes.values
                .asSequence()
                .filter { it.stage == stage }
                .sortedBy { it.registrationOrder }
                .map { it.fullId }
                .toList()
        }
        return QueryResult.ok(ids)
    }

    fun removeOrdering(
        callerModId: String,
        passId: String,
        hasCrossModCap: () -> Boolean
    ): ApiResult {
        val normOwner = ModSettingsIdNormalizer.normalizeSegment(callerModId)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid caller mod ID '$callerModId'.")
        val normPassId = normalizePassRef(normOwner, passId)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid pass ID '$passId'.")
        synchronized(lock) {
            val existing = passes[normPassId]
                ?: return ApiResult.of(WorldgenPassCode.PASS_NOT_FOUND, "Pass '$normPassId' not found.")
            if (existing.ownerModId != normOwner && !hasCrossModCap()) {
                return ApiResult.of(
                    WorldgenPassCode.OWNER_MISMATCH,
                    "Mod '$normOwner' cannot remove ordering on pass '$normPassId' owned by '${existing.ownerModId}'."
                )
            }
            passes[normPassId] = existing.copy(
                ordering = PassOrderingConstraint(before = emptyList(), after = emptyList())
            )
        }
        return ApiResult.OK
    }

    fun cancelPass(
        callerModId: String,
        passId: String,
        hasCancelCap: () -> Boolean,
        hasCrossModCap: () -> Boolean
    ): ApiResult {
        if (!hasCancelCap()) {
            return ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability 'worldgen.cancel' required.")
        }
        val normOwner = ModSettingsIdNormalizer.normalizeSegment(callerModId)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid caller mod ID '$callerModId'.")
        val normPassId = normalizePassRef(normOwner, passId)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid pass ID '$passId'.")
        val existing = synchronized(lock) { passes[normPassId] }
            ?: return ApiResult.of(WorldgenPassCode.PASS_NOT_FOUND, "Pass '$normPassId' not found.")
        if (existing.ownerModId != normOwner && !hasCrossModCap()) {
            return ApiResult.of(
                WorldgenPassCode.OWNER_MISMATCH,
                "Mod '$normOwner' cannot cancel pass '$normPassId' owned by '${existing.ownerModId}'."
            )
        }
        cancelledPasses.add(normPassId)
        return ApiResult.OK
    }

    fun isPassCancelled(passId: String): Boolean {
        val norm = ModSettingsIdNormalizer.normalizeFullId(passId) ?: passId.trim().lowercase()
        return cancelledPasses.contains(norm)
    }

    fun resetCancelled(passId: String? = null) {
        if (passId == null) {
            cancelledPasses.clear()
        } else {
            val norm = ModSettingsIdNormalizer.normalizeFullId(passId) ?: passId.trim().lowercase()
            cancelledPasses.remove(norm)
        }
    }

    fun registerStructure(info: StructureInfo) {
        structuresById[info.structureId.trim().lowercase()] = info.copy(
            structureId = info.structureId.trim().lowercase()
        )
    }

    fun getStructureAt(x: Int, y: Int, z: Int): QueryResult<StructureInfo?> {
        val hit = structuresById.values.firstOrNull { info ->
            val b = info.bounds
            x in b.minX..b.maxX && y in b.minY..b.maxY && z in b.minZ..b.maxZ
        }
        return QueryResult.ok(hit)
    }

    fun getStructureBounds(structureId: String): QueryResult<RegionBounds> {
        val clean = structureId.trim().lowercase()
        val info = structuresById[clean]
            ?: return QueryResult.err(WorldgenPassCode.PASS_NOT_FOUND, "Structure '$structureId' not found.")
        return QueryResult.ok(info.bounds)
    }

    fun isStructureBlock(x: Int, y: Int, z: Int): QueryResult<Boolean> {
        val hit = structuresById.values.any { info ->
            val b = info.bounds
            x in b.minX..b.maxX && y in b.minY..b.maxY && z in b.minZ..b.maxZ
        }
        return QueryResult.ok(hit)
    }

    private fun packChunkColumnKey(cx: Int, cz: Int): Long =
        (cx.toLong() shl 32) or (cz.toLong() and 0xFFFFFFFFL)

    fun markChunkGenerated(cx: Int, cz: Int) {
        generatedChunks.add(packChunkColumnKey(cx, cz))
        synchronized(lock) {
            if (cx < generatedMinCx) generatedMinCx = cx
            if (cx > generatedMaxCx) generatedMaxCx = cx
            if (cz < generatedMinCz) generatedMinCz = cz
            if (cz > generatedMaxCz) generatedMaxCz = cz
        }
    }

    fun recordGeneratedRegion(minCx: Int, minCz: Int, maxCx: Int, maxCz: Int) {
        val loX = minOf(minCx, maxCx)
        val hiX = maxOf(minCx, maxCx)
        val loZ = minOf(minCz, maxCz)
        val hiZ = maxOf(minCz, maxCz)
        for (cx in loX..hiX) {
            for (cz in loZ..hiZ) {
                markChunkGenerated(cx, cz)
            }
        }
    }

    fun isChunkGenerated(cx: Int, cz: Int): QueryResult<Boolean> {
        return QueryResult.ok(generatedChunks.contains(packChunkColumnKey(cx, cz)))
    }

    fun getGeneratedRegions(): QueryResult<List<RegionInfo>> {
        val list = synchronized(lock) {
            if (generatedChunks.isEmpty()) {
                emptyList()
            } else {
                listOf(RegionInfo(generatedMinCx, generatedMinCz, generatedMaxCx, generatedMaxCz))
            }
        }
        return QueryResult.ok(list)
    }

    fun onPassComplete(
        passId: String,
        callerModId: String? = null,
        callback: (PassCompletePayload) -> Unit
    ): ApiResult {
        val norm = resolvePassId(passId, callerModId)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_PASS_ID, "Invalid pass ID '$passId'.")
        passCompleteCallbacks.getOrPut(norm) { CopyOnWriteArrayList() }.add(callback)
        return ApiResult.OK
    }

    fun recordPassCompletion(passId: String, stage: String, writes: Int, durationMs: Double) {
        val norm = ModSettingsIdNormalizer.normalizeFullId(passId) ?: passId.trim().lowercase()
        passWriteCounts[norm] = writes.coerceAtLeast(0)
        val callbacks = passCompleteCallbacks[norm] ?: return
        if (callbacks.isEmpty()) return
        val payload = PassCompletePayload(norm, stage, writes.coerceAtLeast(0), durationMs.coerceAtLeast(0.0))
        for (cb in callbacks) {
            try {
                cb(payload)
            } catch (_: Throwable) {
                // Keep worldgen pipeline isolated from subscriber errors
            }
        }
    }

    fun onStageComplete(stageWire: String, callback: (StageCompletePayload) -> Unit): ApiResult {
        val stage = WorldgenStage.fromWireName(stageWire)
            ?: return ApiResult.of(WorldgenPassCode.INVALID_STAGE, "Unknown worldgen stage '$stageWire'.")
        stageCompleteCallbacks.getOrPut(stage.wireName) { CopyOnWriteArrayList() }.add(callback)
        return ApiResult.OK
    }

    fun recordStageCompletion(stageWire: String, passesCompleted: Int, durationMs: Double) {
        val key = stageWire.trim().lowercase()
        val callbacks = stageCompleteCallbacks[key] ?: return
        if (callbacks.isEmpty()) return
        val payload = StageCompletePayload(key, passesCompleted.coerceAtLeast(0), durationMs.coerceAtLeast(0.0))
        for (cb in callbacks) {
            try {
                cb(payload)
            } catch (_: Throwable) {
                // Keep worldgen pipeline isolated from subscriber errors
            }
        }
    }

    private fun resolvePassId(passId: String, callerModId: String?): String? {
        return if (passId.contains(ModSettingsIdNormalizer.SEPARATOR) || callerModId == null) {
            ModSettingsIdNormalizer.normalizeFullId(passId)
        } else {
            normalizePassRef(callerModId, passId)
        }
    }

    /**
     * Resolves all registered passes once into an immutable [ResolvedWorldgenPipeline].
     * Each stage resolves independently so an ordering conflict/cycle fails only that stage.
     */
    fun resolveImmutablePipeline(): ResolvedWorldgenPipeline {
        val snapshot = synchronized(lock) { passes.values.toList() }
        val resolvedStages = LinkedHashMap<WorldgenStage, ResolvedStagePipeline>(WorldgenStage.entries.size)
        val conflicts = LinkedHashMap<WorldgenStage, ConflictInfo>()

        for (stage in WorldgenStage.entries) {
            val stagePasses = snapshot.filter { it.stage == stage }
            val resolved = resolveStage(stage, stagePasses)
            resolvedStages[stage] = resolved
            resolved.conflict?.let { conflicts[stage] = it }
        }

        lastConflictsByStage = conflicts
        return ResolvedWorldgenPipeline(resolvedStages)
    }

    private fun resolveStage(stage: WorldgenStage, stagePasses: List<WorldgenPassSpec>): ResolvedStagePipeline {
        if (stagePasses.isEmpty()) {
            return ResolvedStagePipeline(stage, emptyList(), null)
        }
        val byId = stagePasses.associateBy { it.fullId }
        val adj = HashMap<String, MutableSet<String>>(stagePasses.size)
        val inDegree = HashMap<String, Int>(stagePasses.size)
        for (p in stagePasses) {
            adj[p.fullId] = LinkedHashSet()
            inDegree[p.fullId] = 0
        }

        fun addEdge(from: String, to: String) {
            if (adj[from]!!.add(to)) {
                inDegree[to] = (inDegree[to] ?: 0) + 1
            }
        }

        for (p in stagePasses) {
            for (target in p.ordering.before) {
                if (byId.containsKey(target)) {
                    if (target == p.fullId) {
                        return failedStage(stage, WorldgenPassCode.ORDERING_CONFLICT, listOf(p.fullId), "Pass '${p.fullId}' ordered before itself.")
                    }
                    addEdge(p.fullId, target)
                }
            }
            for (target in p.ordering.after) {
                if (byId.containsKey(target)) {
                    if (target == p.fullId) {
                        return failedStage(stage, WorldgenPassCode.ORDERING_CONFLICT, listOf(p.fullId), "Pass '${p.fullId}' ordered after itself.")
                    }
                    addEdge(target, p.fullId)
                }
            }
        }

        // Detect direct opposing constraints (A->B and B->A) as ORDERING_CONFLICT
        for ((from, tos) in adj) {
            for (to in tos) {
                if (adj[to]?.contains(from) == true) {
                    val pair = listOf(from, to).sorted()
                    return failedStage(
                        stage = stage,
                        code = WorldgenPassCode.ORDERING_CONFLICT,
                        passIds = pair,
                        detail = "Conflicting ordering between '${pair[0]}' and '${pair[1]}' in stage '${stage.wireName}'."
                    )
                }
            }
        }

        // Kahn's topological sort with deterministic registrationOrder slot fallback
        val pq = PriorityQueue<WorldgenPassSpec>(compareBy<WorldgenPassSpec> { it.registrationOrder }.thenBy { it.fullId })
        for (p in stagePasses) {
            if ((inDegree[p.fullId] ?: 0) == 0) {
                pq.add(p)
            }
        }

        val ordered = ArrayList<WorldgenPassSpec>(stagePasses.size)
        while (pq.isNotEmpty()) {
            val current = pq.poll()!!
            ordered.add(current)
            for (nextId in adj[current.fullId].orEmpty()) {
                val nextDeg = (inDegree[nextId] ?: 1) - 1
                inDegree[nextId] = nextDeg
                if (nextDeg == 0) {
                    pq.add(byId[nextId]!!)
                }
            }
        }

        if (ordered.size < stagePasses.size) {
            val remainingIds = stagePasses.filter { (inDegree[it.fullId] ?: 0) > 0 }.map { it.fullId }.sorted()
            return failedStage(
                stage = stage,
                code = WorldgenPassCode.ORDERING_CYCLE,
                passIds = remainingIds,
                detail = "Ordering cycle detected in stage '${stage.wireName}' involving $remainingIds."
            )
        }

        return ResolvedStagePipeline(stage, ordered, null)
    }

    private fun failedStage(
        stage: WorldgenStage,
        code: WorldgenPassCode,
        passIds: List<String>,
        detail: String
    ): ResolvedStagePipeline {
        return ResolvedStagePipeline(
            stage = stage,
            passes = emptyList(),
            conflict = ConflictInfo(stage = stage, code = code, passIds = passIds, detail = detail)
        )
    }

    private fun normalizePassRef(ownerModId: String, rawRef: String): String? {
        val trimmed = rawRef.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.contains(ModSettingsIdNormalizer.SEPARATOR)) {
            ModSettingsIdNormalizer.normalizeFullId(trimmed)
        } else {
            ModSettingsIdNormalizer.buildNamespacedId(ownerModId, trimmed)
        }
    }

    private fun readStringList(value: Any?, ownerModId: String): List<String>? {
        if (value == null) return emptyList()
        if (value !is List<*>) return null
        val out = ArrayList<String>(value.size)
        for (item in value) {
            val s = item?.toString() ?: return null
            val norm = normalizePassRef(ownerModId, s) ?: return null
            out.add(norm)
        }
        return out
    }

    private fun readRawStringList(value: Any?): List<String> {
        if (value !is List<*>) return emptyList()
        return value.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
    }
}
