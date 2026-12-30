package com.nitrous.tessellate.worldgen

import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.api.WorldgenWriterCode
import com.nitrous.tessellate.world.BlockRegistry
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.World
import java.util.logging.Logger

/**
 * Generation-scoped, bounded, allocation-free-in-pass-loop bulk writer (TDD-035c §2.6).
 *
 * - Operates directly on in-progress chunk storage with NO per-block neighbor notifications.
 * - Defers lighting updates until the pass completes.
 * - Pre-allocated primitive rollback journal guarantees pass-level atomicity on failure.
 * - Budget counts ONLY committed writes; skipped writes (`EXCLUDED_BLOCK`, `PROTECTED_BLOCK`,
 *   `OUT_OF_BOUNDS`, `INVALID_BLOCK`) do NOT consume budget.
 * - Hot-path write methods return bare integer codes (never allocating `ApiResult`).
 */
class WorldgenBulkWriter(
    initialJournalCapacity: Int = BASELINE_CHUNK_BUDGET
) {
    private var world: World? = null
    private var targetChunk: Chunk? = null
    private var isStructoidMode: Boolean = false
    private var markWritesAsStructure: Boolean = false
    private var forceStructures: Boolean = false

    // Region bounds in world coordinates (inclusive min, exclusive max)
    private var minWx: Long = 0L
    private var maxWx: Long = 0L
    private var minWy: Long = 0L
    private var maxWy: Long = 0L
    private var minWz: Long = 0L
    private var maxWz: Long = 0L

    // O(1) block-filter lookup tables (indexed by unsigned byte ID 0..255)
    private var hasOnlyFilter: Boolean = false
    private val onlyFilterIds = BooleanArray(256)
    private val exceptFilterIds = BooleanArray(256)

    // Pass-scoped budget & counters
    var writeBudgetLimit: Int = BASELINE_CHUNK_BUDGET
        private set
    var committedWrites: Int = 0
        private set
    var skippedProtectedCount: Int = 0
        private set
    var skippedExcludedCount: Int = 0
        private set
    var skippedOutOfBoundsCount: Int = 0
        private set
    var invalidBlockCount: Int = 0
        private set

    // Pre-allocated primitive rollback journal (zero per-write object allocations)
    private var journalChunkRef = arrayOfNulls<Chunk>(initialJournalCapacity)
    private var journalLocalIdx = IntArray(initialJournalCapacity)
    private var journalPrevBlockId = ByteArray(initialJournalCapacity)
    private var journalPrevStructureFlag = BooleanArray(initialJournalCapacity)
    private var journalSize: Int = 0

    // Staged multichunk list for atomic structoid commits (visibility-gated until commit)
    private val stagedStructoidChunks = ArrayList<Chunk>(16)

    // Reusable short->BlockType lookup table indexed by short id (0..255)
    private val blockByByteId = arrayOfNulls<BlockType>(256)

    // Reusable diagnostic flag to avoid log spam in tight pass loops
    private var loggedProtectedThisPass: Boolean = false
    private var loggedInvalidThisPass: Boolean = false
    private var loggedBudgetExceededThisPass: Boolean = false

    /**
     * Begins a single-chunk generation pass and resets budget counters + rollback journal.
     */
    fun beginChunkPass(
        world: World,
        chunk: Chunk,
        budgetLimit: Int,
        filters: PassWriteFilters,
        markAsStructure: Boolean = false
    ) {
        this.world = world
        this.targetChunk = chunk
        this.isStructoidMode = false
        this.markWritesAsStructure = markAsStructure
        this.forceStructures = filters.forceStructures
        this.writeBudgetLimit = budgetLimit.coerceAtLeast(0)

        this.minWx = chunk.chunkX * Chunk.SIZE
        this.maxWx = minWx + Chunk.SIZE
        this.minWy = chunk.chunkY * Chunk.SIZE
        this.maxWy = minWy + Chunk.SIZE
        this.minWz = chunk.chunkZ * Chunk.SIZE
        this.maxWz = minWz + Chunk.SIZE

        resetCountersAndFilters(filters)
        refreshBlockCache()
        chunk.isGenerationCompleteAndVisible = false
    }

    /**
     * Begins a multichunk structoid pass spanning `[minChunkX..maxChunkX] x [minChunkY..maxChunkY] x [minChunkZ..maxChunkZ]`.
     * Covered chunks stay hidden (`isGenerationCompleteAndVisible = false`) until [commitStructoidPass] completes.
     */
    fun beginStructoidPass(
        world: World,
        minChunkX: Long,
        maxChunkX: Long,
        minChunkY: Long,
        maxChunkY: Long,
        minChunkZ: Long,
        maxChunkZ: Long,
        budgetLimit: Int,
        filters: PassWriteFilters,
        regionChunks: List<Chunk>
    ) {
        this.world = world
        this.targetChunk = null
        this.isStructoidMode = true
        this.markWritesAsStructure = false
        this.forceStructures = filters.forceStructures
        this.writeBudgetLimit = budgetLimit.coerceAtLeast(0)

        this.minWx = minChunkX * Chunk.SIZE
        this.maxWx = (maxChunkX + 1L) * Chunk.SIZE
        this.minWy = (minChunkY * Chunk.SIZE).coerceAtLeast(world.minY.toLong())
        this.maxWy = ((maxChunkY + 1L) * Chunk.SIZE).coerceAtMost(world.maxYExclusive.toLong())
        this.minWz = minChunkZ * Chunk.SIZE
        this.maxWz = (maxChunkZ + 1L) * Chunk.SIZE

        stagedStructoidChunks.clear()
        for (i in 0 until regionChunks.size) {
            val c = regionChunks[i]
            c.isGenerationCompleteAndVisible = false
            stagedStructoidChunks.add(c)
        }

        resetCountersAndFilters(filters)
        refreshBlockCache()
    }

    private fun resetCountersAndFilters(filters: PassWriteFilters) {
        committedWrites = 0
        skippedProtectedCount = 0
        skippedExcludedCount = 0
        skippedOutOfBoundsCount = 0
        invalidBlockCount = 0
        journalSize = 0
        loggedProtectedThisPass = false
        loggedInvalidThisPass = false
        loggedBudgetExceededThisPass = false

        onlyFilterIds.fill(false)
        exceptFilterIds.fill(false)
        hasOnlyFilter = filters.onlyBlocks.isNotEmpty()
        if (hasOnlyFilter) {
            for (id in filters.onlyBlocks) {
                val bt = BlockRegistry.get(id) ?: continue
                onlyFilterIds[bt.id.toInt() and 0xFF] = true
            }
        }
        if (filters.exceptBlocks.isNotEmpty()) {
            for (id in filters.exceptBlocks) {
                val bt = BlockRegistry.get(id) ?: continue
                exceptFilterIds[bt.id.toInt() and 0xFF] = true
            }
        }
    }

    private fun refreshBlockCache() {
        val all = BlockRegistry.getAllBlocks()
        for (i in 0 until all.size) {
            val bt = all[i]
            blockByByteId[bt.id.toInt() and 0xFF] = bt
        }
    }

    /**
     * Resolves a canonical block ID string to its compact numeric registry short ID (`-1` if invalid).
     * Callers using [writeBlocks] resolve each unique string once per batch.
     */
    fun resolveBlockShortId(blockId: String?): Short {
        if (blockId.isNullOrBlank()) return -1
        val bt = BlockRegistry.get(blockId.trim()) ?: return -1
        return (bt.id.toInt() and 0xFF).toShort()
    }

    /**
     * Hot-path single block write returning a bare integer code (`0` = OK, or `WorldgenWriterCode` 300–399).
     * Never allocates an `ApiResult`.
     */
    fun writeBlock(wx: Long, wy: Long, wz: Long, blockId: Short): Int {
        if (blockId !in 0..255) {
            return recordInvalidBlock()
        }
        val targetBlock = blockByByteId[blockId.toInt()] ?: return recordInvalidBlock()

        if (wx < minWx || wx >= maxWx || wy < minWy || wy >= maxWy || wz < minWz || wz >= maxWz) {
            skippedOutOfBoundsCount++
            return WorldgenWriterCode.OUT_OF_BOUNDS.code
        }

        val chunk = resolveChunkForWrite(wx, wy, wz)
        if (chunk == null) {
            skippedOutOfBoundsCount++
            return WorldgenWriterCode.OUT_OF_BOUNDS.code
        }

        val lx = (wx and 15L).toInt()
        val ly = (wy and 15L).toInt()
        val lz = (wz and 15L).toInt()
        val localIdx = (ly shl 8) or (lz shl 4) or lx

        val existingByteId = chunk.blocks[localIdx]
        val existingIdx = existingByteId.toInt() and 0xFF
        val existingBlock = blockByByteId[existingIdx] ?: BlockType.fromId(existingByteId)

        if (!forceStructures && chunk.isStructureBlockUnchecked(lx, ly, lz)) {
            skippedProtectedCount++
            if (!loggedProtectedThisPass) {
                loggedProtectedThisPass = true
                LOGGER.fine("Worldgen write skipped: PROTECTED_BLOCK at ($wx, $wy, $wz).")
            }
            return WorldgenWriterCode.PROTECTED_BLOCK.code
        }

        if (hasOnlyFilter && !onlyFilterIds[existingIdx]) {
            skippedExcludedCount++
            return WorldgenWriterCode.EXCLUDED_BLOCK.code
        }
        if (exceptFilterIds[existingIdx]) {
            skippedExcludedCount++
            return WorldgenWriterCode.EXCLUDED_BLOCK.code
        }

        if (committedWrites >= writeBudgetLimit) {
            if (!loggedBudgetExceededThisPass) {
                loggedBudgetExceededThisPass = true
                LOGGER.warning("Worldgen pass exceeded write budget ($writeBudgetLimit).")
            }
            return WorldgenWriterCode.BUDGET_EXCEEDED.code
        }

        // Record rollback entry BEFORE mutating chunk raw buffer
        ensureJournalCapacity(journalSize + 1)
        journalChunkRef[journalSize] = chunk
        journalLocalIdx[journalSize] = localIdx
        journalPrevBlockId[journalSize] = existingByteId
        journalPrevStructureFlag[journalSize] = chunk.isStructureBlockUnchecked(lx, ly, lz)
        journalSize++

        // Direct raw write: NO per-block neighbor notifications, lighting deferred to pass completion
        chunk.blocks[localIdx] = targetBlock.id
        if (markWritesAsStructure) {
            chunk.setStructureBlock(lx, ly, lz, true)
        }
        if (!targetBlock.isAir) {
            chunk.markNonEmpty()
        }
        chunk.saveEpoch++
        chunk.needsSave = true
        committedWrites++
        return CODE_OK
    }

    fun writeBlock(wx: Int, wy: Int, wz: Int, blockId: Short): Int =
        writeBlock(wx.toLong(), wy.toLong(), wz.toLong(), blockId)

    /**
     * Convenience helper accepting a string block ID on non-batched Lua calls; still returns bare `Int`.
     */
    fun writeBlockByName(wx: Long, wy: Long, wz: Long, blockId: String): Int =
        writeBlock(wx, wy, wz, resolveBlockShortId(blockId))

    /**
     * Pure-primitive batch write (`IntArray` coords + `ShortArray` pre-resolved block IDs).
     * Returns `CODE_OK` (0) or stops with `WorldgenWriterCode.BUDGET_EXCEEDED` on overflow.
     */
    fun writeBlocks(xs: IntArray, ys: IntArray, zs: IntArray, blockIds: ShortArray): Int {
        val count = xs.size
        if (ys.size != count || zs.size != count || blockIds.size != count) {
            return WorldgenWriterCode.INVALID_BLOCK.code
        }
        var lastError = CODE_OK
        for (i in 0 until count) {
            val code = writeBlock(xs[i].toLong(), ys[i].toLong(), zs[i].toLong(), blockIds[i])
            if (code == WorldgenWriterCode.BUDGET_EXCEEDED.code) {
                return code
            }
            if (code != CODE_OK) {
                lastError = code
            }
        }
        return lastError
    }

    /**
     * Fills an axis-aligned box region through the bulk writer with filtering & budget enforcement.
     */
    fun writeRegion(
        x0: Long,
        y0: Long,
        z0: Long,
        x1: Long,
        y1: Long,
        z1: Long,
        blockId: Short
    ): Int {
        if (blockId !in 0..255 || blockByByteId[blockId.toInt()] == null) {
            return recordInvalidBlock()
        }
        val minX = minOf(x0, x1)
        val maxX = maxOf(x0, x1)
        val minY = minOf(y0, y1)
        val maxY = maxOf(y0, y1)
        val minZ = minOf(z0, z1)
        val maxZ = maxOf(z0, z1)

        var lastCode = CODE_OK
        for (y in minY..maxY) {
            for (z in minZ..maxZ) {
                for (x in minX..maxX) {
                    val code = writeBlock(x, y, z, blockId)
                    if (code == WorldgenWriterCode.BUDGET_EXCEEDED.code) {
                        return code
                    }
                    if (code != CODE_OK) {
                        lastCode = code
                    }
                }
            }
        }
        return lastCode
    }

    /**
     * Cold-path query reading a block from the in-progress generation chunk/region.
     */
    fun getBlock(wx: Long, wy: Long, wz: Long): QueryResult<BlockInfo> {
        if (wx < minWx || wx >= maxWx || wy < minWy || wy >= maxWy || wz < minWz || wz >= maxWz) {
            return QueryResult.err(WorldgenWriterCode.OUT_OF_BOUNDS, "Coordinate ($wx, $wy, $wz) outside generation region.")
        }
        val chunk = resolveChunkForWrite(wx, wy, wz)
            ?: return QueryResult.err(WorldgenWriterCode.OUT_OF_BOUNDS, "Chunk missing for ($wx, $wy, $wz).")
        val lx = (wx and 15L).toInt()
        val ly = (wy and 15L).toInt()
        val lz = (wz and 15L).toInt()
        val rawId = chunk.getBlockIdUnchecked(lx, ly, lz)
        val shortId = (rawId.toInt() and 0xFF).toShort()
        val bt = blockByByteId[shortId.toInt()] ?: BlockType.fromId(rawId)
        val isStruct = chunk.isStructureBlockUnchecked(lx, ly, lz)
        val isProt = chunk.isProtectedBlockUnchecked(lx, ly, lz, bt)
        return QueryResult.ok(
            BlockInfo(
                x = wx,
                y = wy,
                z = wz,
                blockId = bt.identifier.normalizedString,
                numericId = shortId,
                isStructure = isStruct,
                isProtected = isProt
            )
        )
    }

    /**
     * Hot-path out-parameter block query returning a bare integer code (`0` = OK,
     * `WorldgenWriterCode.OUT_OF_BOUNDS` = 301). Never allocates [QueryResult] or [BlockInfo].
     *
     * Coroutine-boundary contract (TDD-035d §2.3): [out] belongs to the executing thread and
     * MUST be consumed before yielding or transferring execution.
     */
    fun getBlock(wx: Long, wy: Long, wz: Long, out: BlockQueryOut): Int {
        if (wx < minWx || wx >= maxWx || wy < minWy || wy >= maxWy || wz < minWz || wz >= maxWz) {
            out.clear()
            return WorldgenWriterCode.OUT_OF_BOUNDS.code
        }
        val chunk = resolveChunkForWrite(wx, wy, wz)
        if (chunk == null) {
            out.clear()
            return WorldgenWriterCode.OUT_OF_BOUNDS.code
        }
        val lx = (wx and 15L).toInt()
        val ly = (wy and 15L).toInt()
        val lz = (wz and 15L).toInt()
        val rawId = chunk.getBlockIdUnchecked(lx, ly, lz)
        val shortId = (rawId.toInt() and 0xFF).toShort()
        val bt = blockByByteId[shortId.toInt()] ?: BlockType.fromId(rawId)
        out.x = wx
        out.y = wy
        out.z = wz
        out.numericId = shortId
        out.blockId = bt.identifier.normalizedString
        out.isStructure = chunk.isStructureBlockUnchecked(lx, ly, lz)
        out.isProtected = chunk.isProtectedBlockUnchecked(lx, ly, lz, bt)
        return CODE_OK
    }

    /**
     * Reusable pre-allocated holder populated by hot-path `getBlock(x, y, z, out)` (TDD-035d §2.2).
     */
    class BlockQueryOut {
        var x: Long = 0L
        var y: Long = 0L
        var z: Long = 0L
        var numericId: Short = 0
        var blockId: String = ""
        var isStructure: Boolean = false
        var isProtected: Boolean = false

        fun clear() {
            x = 0L
            y = 0L
            z = 0L
            numericId = 0
            blockId = ""
            isStructure = false
            isProtected = false
        }
    }

    /**
     * Atomically discards EVERY write made by the current pass, restoring original block IDs
     * and structure flags so subsequent passes run cleanly on the post-discard state.
     */
    fun rollbackPass() {
        for (i in journalSize - 1 downTo 0) {
            val chunk = journalChunkRef[i] ?: continue
            val localIdx = journalLocalIdx[i]
            chunk.blocks[localIdx] = journalPrevBlockId[i]
            val lx = localIdx and 15
            val lz = (localIdx shr 4) and 15
            val ly = (localIdx shr 8) and 15
            chunk.setStructureBlock(lx, ly, lz, journalPrevStructureFlag[i])
            journalChunkRef[i] = null
        }
        journalSize = 0
        committedWrites = 0
    }

    /**
     * Commits a single-chunk pass: clears rollback journal, updates chunk emptiness metadata,
     * and defers lighting rebuild without per-block neighbor spam.
     */
    fun commitChunkPass() {
        val c = targetChunk
        if (c != null && journalSize > 0) {
            c.recalculateEmpty()
            c.markDirty()
            c.markLightDirty()
        }
        clearJournalRefs()
    }

    /**
     * Commits a multichunk structoid pass atomically: recalculates metadata, marks lighting dirty,
     * and releases visibility gating across all covered chunks together.
     */
    fun commitStructoidPass() {
        for (i in 0 until stagedStructoidChunks.size) {
            val c = stagedStructoidChunks[i]
            c.recalculateEmpty()
            c.markDirty()
            c.markLightDirty()
            c.isGenerationCompleteAndVisible = true
        }
        stagedStructoidChunks.clear()
        clearJournalRefs()
    }

    private fun clearJournalRefs() {
        for (i in 0 until journalSize) {
            journalChunkRef[i] = null
        }
        journalSize = 0
    }

    private fun resolveChunkForWrite(wx: Long, wy: Long, wz: Long): Chunk? {
        if (!isStructoidMode) {
            val c = targetChunk ?: return null
            val cx = wx shr 4
            val cy = wy shr 4
            val cz = wz shr 4
            return if (c.chunkX == cx && c.chunkY == cy && c.chunkZ == cz) c else null
        }
        val cx = wx shr 4
        val cy = wy shr 4
        val cz = wz shr 4
        for (i in 0 until stagedStructoidChunks.size) {
            val c = stagedStructoidChunks[i]
            if (c.chunkX == cx && c.chunkY == cy && c.chunkZ == cz) {
                return c
            }
        }
        return world?.getChunk(cx, cy, cz)
    }

    private fun ensureJournalCapacity(needed: Int) {
        if (needed <= journalChunkRef.size) return
        val nextCap = maxOf(needed, journalChunkRef.size * 2).coerceAtMost(MAX_STRUCTOID_BUDGET)
        val safeCap = maxOf(needed, nextCap)
        journalChunkRef = journalChunkRef.copyOf(safeCap)
        journalLocalIdx = journalLocalIdx.copyOf(safeCap)
        journalPrevBlockId = journalPrevBlockId.copyOf(safeCap)
        journalPrevStructureFlag = journalPrevStructureFlag.copyOf(safeCap)
    }

    private fun recordInvalidBlock(): Int {
        invalidBlockCount++
        if (!loggedInvalidThisPass) {
            loggedInvalidThisPass = true
            LOGGER.warning("Worldgen write rejected: INVALID_BLOCK.")
        }
        return WorldgenWriterCode.INVALID_BLOCK.code
    }

    companion object {
        private val LOGGER = Logger.getLogger("WorldgenBulkWriter")

        const val CODE_OK: Int = 0

        // Standard chunk pass budgets (TDD-035c §2.6)
        const val BASELINE_CHUNK_BUDGET: Int = 4096
        const val EXTENDED_CHUNK_BUDGET: Int = 32767
        const val MAX_CHUNK_BUDGET: Int = 65536 // 2^16

        // Structoid multichunk pass budgets (TDD-035c §2.6)
        const val BASELINE_STRUCTOID_BUDGET: Int = 16384
        const val EXTENDED_STRUCTOID_BUDGET: Int = 65536
        const val MAX_STRUCTOID_BUDGET: Int = 131072 // 2^17

        fun resolveBudgetLimit(
            isStructoid: Boolean,
            hasExtended: Boolean,
            hasMax: Boolean
        ): Int = if (isStructoid) {
            when {
                hasMax -> MAX_STRUCTOID_BUDGET
                hasExtended -> EXTENDED_STRUCTOID_BUDGET
                else -> BASELINE_STRUCTOID_BUDGET
            }
        } else {
            when {
                hasMax -> MAX_CHUNK_BUDGET
                hasExtended -> EXTENDED_CHUNK_BUDGET
                else -> BASELINE_CHUNK_BUDGET
            }
        }
    }
}
