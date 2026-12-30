package com.nitrous.tessellate.save

import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkPos
import com.nitrous.tessellate.world.TypedValue
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.io.SyncFailedException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Container-level coordinates for `.tmcf` files.
 * Each `.tmcf` covers `16³` `.trf` regions = `256³` chunks = **4096 blocks per axis**
 * (`16,777,216` chunks capacity). Sparse Y slots cost zero payload bytes.
 */
data class TmcfPos(val x: Long, val z: Long) {
    companion object {
        fun fromChunkPos(pos: ChunkPos): TmcfPos = TmcfPos(
            x = pos.x shr TmcfFormat.CONTAINER_CHUNK_SHIFT,
            z = pos.z shr TmcfFormat.CONTAINER_CHUNK_SHIFT
        )

        fun fromRegionPos(rp: RegionPos): TmcfPos = TmcfPos(
            x = rp.x shr TmcfFormat.REGIONS_PER_AXIS_SHIFT,
            z = rp.z shr TmcfFormat.REGIONS_PER_AXIS_SHIFT
        )
    }
}

sealed class TmcfReadOutcome {
    data object Missing : TmcfReadOutcome()
    data class Valid(
        val blocks: ByteArray,
        val blockData: Map<Int, Map<String, TypedValue>> = emptyMap(),
        val lodData: ByteArray? = null,
        val recoveredFromBackup: Boolean = false
    ) : TmcfReadOutcome()
    data class Corrupt(val reason: String, val pedroId: Int = -1) : TmcfReadOutcome()
}

data class TmcfWriteEntry(
    val pos: ChunkPos,
    val blocks: ByteArray?,
    val blockData: Map<Int, Map<String, TypedValue>> = emptyMap(),
    val lodData: ByteArray? = null
)

/**
 * TDD-035.6 §4 — Binary constants and addressing math for `.tmcf` containers.
 *
 * Hierarchy: **`.tmcf` (file) → Pedro (`2×2×w` `.trf` sector) → `.trf` (`16³` chunks) → chunk record**.
 *
 * - **Coverage:** `16³` `.trf` = `256³` chunks = `4096` blocks/axis (`16,777,216` chunks).
 * - **Pedro:** `2×2×2` `.trf` (8 `.trf`, `8×8×8 = 512` Pedros per `.tmcf`).
 * - **Pedro Table:** exactly **4 KB** (`512 × 8 B`).
 * - **TRF Addressing Table:** exactly **32 KB** (`4096 × 8 B`).
 * - **Chunk Offset Overhead:** `8 B/chunk` = **32 KB** per `.trf` (`4096 × 8 B`).
 * - **Dedup Masters:** stored at `.tmcf` container level (NOT inside Pedros), refcounted & swept.
 * - **NO per-record checksums:** corruption detection uses structural validation (index bounds,
 *   length sanity) + decompression failure. Silent payload alteration is NOT detected.
 * - **NO whole-file LZ4:** per-record Osmium compression only so random access works directly.
 */
object TmcfFormat {
    const val MAGIC: Int = 0x544D4346 // "TMCF"
    const val VERSION: Int = 1
    const val FILE_EXTENSION: String = ".tmcf"
    const val BACKUP_SUFFIX: String = ".bak"
    const val TEMP_SUFFIX: String = ".tmp"

    const val REGIONS_PER_AXIS: Int = 16
    const val REGIONS_PER_AXIS_SHIFT: Int = 4
    const val REGIONS_PER_AXIS_MASK: Int = 15
    const val TRFS_PER_CONTAINER: Int = REGIONS_PER_AXIS * REGIONS_PER_AXIS * REGIONS_PER_AXIS // 4096

    const val CHUNKS_PER_AXIS: Int = REGIONS_PER_AXIS * TessellateRegionFormat.REGION_DIM // 256
    const val CONTAINER_CHUNK_SHIFT: Int = 8 // 2^8 = 256 chunks = 4096 blocks
    const val BLOCKS_PER_AXIS: Int = CHUNKS_PER_AXIS * Chunk.SIZE // 4096
    const val CHUNK_CAPACITY: Long = 256L * 256L * 256L // 16,777,216 chunks

    // Pedro = 2×2×w .trf (default w = 2 => 8 .trf per Pedro, 512 Pedros per .tmcf)
    const val PEDRO_DIM_X: Int = 2
    const val PEDRO_DIM_Z: Int = 2
    const val PEDRO_DIM_Y: Int = 2 // w = 2
    const val TRFS_PER_PEDRO: Int = PEDRO_DIM_X * PEDRO_DIM_Y * PEDRO_DIM_Z // 8
    const val PEDROS_PER_AXIS: Int = REGIONS_PER_AXIS / 2 // 8
    const val PEDROS_PER_CONTAINER: Int = PEDROS_PER_AXIS * PEDROS_PER_AXIS * PEDROS_PER_AXIS // 512

    // Fixed table sizes (exact overhead budget per TDD-035.6 §4)
    const val HEADER_BYTES: Int = 32
    const val PEDRO_TABLE_BYTES: Int = PEDROS_PER_CONTAINER * 8 // 4,096 B (4 KB)
    const val TRF_TABLE_BYTES: Int = TRFS_PER_CONTAINER * 8 // 32,768 B (32 KB)
    const val CHUNK_TABLE_BYTES: Int = TessellateRegionFormat.CHUNKS_PER_REGION * 8 // 32,768 B (32 KB)

    const val PEDRO_TABLE_OFFSET: Long = HEADER_BYTES.toLong()
    const val TRF_TABLE_OFFSET: Long = PEDRO_TABLE_OFFSET + PEDRO_TABLE_BYTES.toLong()
    const val MASTER_TABLE_OFFSET_FIELD_POS: Int = 16
    const val DATA_END_OFFSET_FIELD_POS: Int = 24
    const val DATA_START_OFFSET: Long = TRF_TABLE_OFFSET + TRF_TABLE_BYTES.toLong()

    const val PEDRO_FLAG_CORRUPT: Int = 1
    const val MAX_PEDRO_BYTES: Int = 256 * 1024 * 1024
    const val MAX_RECORD_BYTES: Int = 2 * 1024 * 1024
    const val MAX_MASTER_BYTES: Int = 64 * 1024

    // Chunk record section bitmask
    const val FLAG_MASTER_REF: Int = 1 shl 0
    const val FLAG_HAS_BLOCK_DATA: Int = 1 shl 1
    const val FLAG_HAS_LOD_DATA: Int = 1 shl 2

    fun distantHorizonsCoverageWidthBlocks(gridSizePerSide: Int = 3): Int =
        gridSizePerSide * BLOCKS_PER_AXIS // 3×3 (9 .tmcf) = 12,288 blocks across!

    fun localRegionCoord(rCoord: Long): Int = (rCoord.toInt() and REGIONS_PER_AXIS_MASK)

    fun trfSlotId(rp: RegionPos): Int {
        val lx = localRegionCoord(rp.x)
        val ly = localRegionCoord(rp.y)
        val lz = localRegionCoord(rp.z)
        return (ly * REGIONS_PER_AXIS + lz) * REGIONS_PER_AXIS + lx
    }

    fun pedroIdForRegion(rp: RegionPos): Int {
        val px = localRegionCoord(rp.x) / PEDRO_DIM_X
        val py = localRegionCoord(rp.y) / PEDRO_DIM_Y
        val pz = localRegionCoord(rp.z) / PEDRO_DIM_Z
        return (py * PEDROS_PER_AXIS + pz) * PEDROS_PER_AXIS + px
    }

    fun pedroIdForChunk(pos: ChunkPos): Int = pedroIdForRegion(RegionPos.fromChunkPos(pos))

    fun localChunkIndexInTrf(pos: ChunkPos): Int {
        val lx = TessellateRegionFormat.localCoord(pos.x)
        val ly = TessellateRegionFormat.localCoord(pos.y)
        val lz = TessellateRegionFormat.localCoord(pos.z)
        return (ly * 16 + lz) * 16 + lx
    }

    fun encodeFilename(tmcfPos: TmcfPos): String =
        "c_${ChunkFilenameCodec.encodeBase36(tmcfPos.x)}_${ChunkFilenameCodec.encodeBase36(tmcfPos.z)}$FILE_EXTENSION"

    internal fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = "0123456789abcdef"
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    internal fun sha256Bytes(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)
}

/**
 * Container-level dedup master entry stored directly at `.tmcf` level (never inside a Pedro).
 */
data class TmcfMasterEntry(
    val hashHex: String,
    val hashBytes: ByteArray,
    val compressedBlocks: ByteArray,
    var refCount: Int
)

/**
 * Thread-safe reader/writer for `.tmcf` multi-container world files.
 *
 * Filesystem sees `.tmcf` files only (plus container-level `.tmcf.bak`); Pedros, `.trf` regions,
 * chunk records, sparse block data, sparse LOD sections, and refcounted dedup masters all live inside.
 */
class TmcfContainerStore(val saveDir: File) {
    private val locks = ConcurrentHashMap<TmcfPos, Any>()

    /** Optional test hook invoked at atomic write boundaries (e.g. `BEFORE_FINAL_RENAME`). */
    @Volatile
    var testWriteStageHook: ((stage: String, targetFile: File, tmpFile: File) -> Unit)? = null

    private fun lockFor(pos: TmcfPos): Any = locks.computeIfAbsent(pos) { Any() }

    fun fileFor(pos: TmcfPos): File = File(saveDir, TmcfFormat.encodeFilename(pos))
    fun backupFileFor(pos: TmcfPos): File = File(saveDir, "${TmcfFormat.encodeFilename(pos)}${TmcfFormat.BACKUP_SUFFIX}")

    fun listContainerFiles(): List<File> =
        saveDir.listFiles { f -> f.isFile && f.name.endsWith(TmcfFormat.FILE_EXTENSION) }?.toList().orEmpty()

    /**
     * In-memory representation of a `.tmcf` container state loaded for read/mutation.
     */
    private class ContainerState(
        val pedroOffsets: LongArray = LongArray(TmcfFormat.PEDROS_PER_CONTAINER),
        val pedroLengths: IntArray = IntArray(TmcfFormat.PEDROS_PER_CONTAINER),
        val trfOffsets: IntArray = IntArray(TmcfFormat.TRFS_PER_CONTAINER),
        val trfLengths: IntArray = IntArray(TmcfFormat.TRFS_PER_CONTAINER),
        val masters: LinkedHashMap<String, TmcfMasterEntry> = LinkedHashMap(),
        val pedroBlobs: HashMap<Int, ByteArray> = HashMap()
    )

    private class DecodedChunkPayload(
        val flags: Int,
        val payloadBytes: ByteArray, // Osmium bytes OR 32-byte SHA-256 master hash
        val sparseBlockData: ByteArray,
        val lodData: ByteArray
    )

    fun writeChunk(
        pos: ChunkPos,
        blocks: ByteArray?,
        blockData: Map<Int, Map<String, TypedValue>> = emptyMap(),
        lodData: ByteArray? = null
    ): Boolean = writeChunks(listOf(TmcfWriteEntry(pos, blocks, blockData, lodData)))

    fun writeChunks(entries: List<TmcfWriteEntry>): Boolean {
        if (entries.isEmpty()) return true
        val grouped = LinkedHashMap<TmcfPos, MutableList<TmcfWriteEntry>>()
        for (e in entries) {
            grouped.getOrPut(TmcfPos.fromChunkPos(e.pos)) { ArrayList() }.add(e)
        }
        var ok = true
        for ((tmcfPos, batch) in grouped) {
            if (!applyBatch(tmcfPos, batch)) ok = false
        }
        return ok
    }

    fun readChunk(pos: ChunkPos): TmcfReadOutcome {
        val tmcfPos = TmcfPos.fromChunkPos(pos)
        return synchronized(lockFor(tmcfPos)) {
            val primary = fileFor(tmcfPos)
            val backup = backupFileFor(tmcfPos)
            if (!primary.exists() && !backup.exists()) return@synchronized TmcfReadOutcome.Missing

            if (primary.exists()) {
                val outcome = readFromSingleFile(primary, pos, recovered = false)
                if (outcome !is TmcfReadOutcome.Corrupt) return@synchronized outcome
                if (backup.exists()) {
                    val bakOutcome = readFromSingleFile(backup, pos, recovered = true)
                    if (bakOutcome is TmcfReadOutcome.Valid || bakOutcome is TmcfReadOutcome.Missing) {
                        return@synchronized bakOutcome
                    }
                }
                return@synchronized outcome
            }
            if (backup.exists()) {
                return@synchronized readFromSingleFile(backup, pos, recovered = true)
            }
            TmcfReadOutcome.Missing
        }
    }

    /**
     * Deletes an entire Pedro sector (2×2×2 `.trf` regions), decrementing container-level
     * dedup master refcounts and sweeping orphaned masters (`refCount == 0`).
     */
    fun deletePedro(tmcfPos: TmcfPos, pedroId: Int): Boolean = synchronized(lockFor(tmcfPos)) {
        if (pedroId !in 0 until TmcfFormat.PEDROS_PER_CONTAINER) return@synchronized false
        val primary = fileFor(tmcfPos)
        if (!primary.exists()) return@synchronized false
        val state = loadContainerState(primary) ?: return@synchronized false
        val blob = state.pedroBlobs.remove(pedroId)
        if (blob != null) {
            decrementMastersInPedroBlob(blob, state.masters)
        }
        state.pedroOffsets[pedroId] = 0L
        state.pedroLengths[pedroId] = 0
        for (slot in 0 until TmcfFormat.TRFS_PER_CONTAINER) {
            if (pedroIdForTrfSlot(slot) == pedroId) {
                state.trfOffsets[slot] = 0
                state.trfLengths[slot] = 0
            }
        }
        sweepZeroRefMasters(state.masters)
        persistContainerAtomically(tmcfPos, state)
    }

    /**
     * Returns current dedup master refcount table snapshot for diagnostics and tests.
     */
    fun masterRefCounts(tmcfPos: TmcfPos): Map<String, Int> = synchronized(lockFor(tmcfPos)) {
        val primary = fileFor(tmcfPos)
        if (!primary.exists()) return@synchronized emptyMap()
        val state = loadContainerState(primary) ?: return@synchronized emptyMap()
        state.masters.mapValues { it.value.refCount }
    }

    /**
     * Counts allocated Pedro sectors in [tmcfPos] (sparse Y means empty slots cost 0).
     */
    fun countAllocatedPedros(tmcfPos: TmcfPos): Int = synchronized(lockFor(tmcfPos)) {
        val primary = fileFor(tmcfPos)
        if (!primary.exists()) return@synchronized 0
        val state = loadContainerState(primary) ?: return@synchronized 0
        state.pedroBlobs.size
    }

    /**
     * Directly writes raw bytes at a Pedro's payload offset to simulate localized Pedro corruption in tests.
     */
    fun readPedroBounds(tmcfPos: TmcfPos, pedroId: Int): Pair<Long, Int>? = synchronized(lockFor(tmcfPos)) {
        val primary = fileFor(tmcfPos)
        if (!primary.exists() || pedroId !in 0 until TmcfFormat.PEDROS_PER_CONTAINER) return@synchronized null
        val state = loadContainerState(primary) ?: return@synchronized null
        val off = state.pedroOffsets[pedroId]
        val len = state.pedroLengths[pedroId]
        if (off == 0L || len <= 0) null else (off to len)
    }

    private fun applyBatch(tmcfPos: TmcfPos, batch: List<TmcfWriteEntry>): Boolean = synchronized(lockFor(tmcfPos)) {
        if (!saveDir.exists() && !saveDir.mkdirs()) return@synchronized false
        val primary = fileFor(tmcfPos)
        val backup = backupFileFor(tmcfPos)
        val state = (if (primary.exists()) loadContainerState(primary) else null)
            ?: (if (backup.exists()) loadContainerState(backup) else null)
            ?: ContainerState()

        // Group updates by pedroId -> trfSlotId -> localChunkIndex
        val byPedro = HashMap<Int, HashMap<Int, HashMap<Int, TmcfWriteEntry>>>()
        for (entry in batch) {
            val rp = RegionPos.fromChunkPos(entry.pos)
            val pedroId = TmcfFormat.pedroIdForRegion(rp)
            val trfSlot = TmcfFormat.trfSlotId(rp)
            val chunkIdx = TmcfFormat.localChunkIndexInTrf(entry.pos)
            byPedro.getOrPut(pedroId) { HashMap() }
                .getOrPut(trfSlot) { HashMap() }[chunkIdx] = entry
        }

        for ((pedroId, trfUpdates) in byPedro) {
            val existingBlob = state.pedroBlobs[pedroId]
            val trfRecords: HashMap<Int, HashMap<Int, DecodedChunkPayload>> = if (existingBlob != null) {
                decodePedroBlob(existingBlob) ?: HashMap()
            } else {
                HashMap()
            }

            for ((trfSlot, chunkUpdates) in trfUpdates) {
                val chunkMap = trfRecords.getOrPut(trfSlot) { HashMap() }
                for ((chunkIdx, entry) in chunkUpdates) {
                    // Decrement previous master ref if replacing/deleting
                    val prev = chunkMap.remove(chunkIdx)
                    if (prev != null && (prev.flags and TmcfFormat.FLAG_MASTER_REF) != 0 && prev.payloadBytes.size == 32) {
                        val prevHex = bytesToHex(prev.payloadBytes)
                        state.masters[prevHex]?.let { it.refCount = (it.refCount - 1).coerceAtLeast(0) }
                    }
                    val blocks = entry.blocks ?: continue
                    val osmium = OsmiumCodec.encode(blocks)
                    // Container-level dedup: store SHA-256 master pointer when blocks exist
                    val hashBytes = TmcfFormat.sha256Bytes(blocks)
                    val hashHex = bytesToHex(hashBytes)
                    val master = state.masters[hashHex]
                    if (master != null) {
                        master.refCount++
                    } else {
                        state.masters[hashHex] = TmcfMasterEntry(hashHex, hashBytes, osmium, refCount = 1)
                    }
                    val sparseData = TessellateRegionFormat.encodeSparseBlockData(entry.blockData)
                    val lodBytes = entry.lodData ?: ByteArray(0)
                    var flags = TmcfFormat.FLAG_MASTER_REF
                    if (sparseData.isNotEmpty()) flags = flags or TmcfFormat.FLAG_HAS_BLOCK_DATA
                    if (lodBytes.isNotEmpty()) flags = flags or TmcfFormat.FLAG_HAS_LOD_DATA
                    chunkMap[chunkIdx] = DecodedChunkPayload(flags, hashBytes, sparseData, lodBytes)
                }
                if (chunkMap.isEmpty()) {
                    trfRecords.remove(trfSlot)
                }
            }

            if (trfRecords.isEmpty()) {
                state.pedroBlobs.remove(pedroId)
                state.pedroOffsets[pedroId] = 0L
                state.pedroLengths[pedroId] = 0
            } else {
                state.pedroBlobs[pedroId] = encodePedroBlob(trfRecords)
            }
        }

        sweepZeroRefMasters(state.masters)
        persistContainerAtomically(tmcfPos, state)
    }

    private fun readFromSingleFile(file: File, pos: ChunkPos, recovered: Boolean): TmcfReadOutcome {
        val rp = RegionPos.fromChunkPos(pos)
        val pedroId = TmcfFormat.pedroIdForRegion(rp)
        val trfSlot = TmcfFormat.trfSlotId(rp)
        val chunkIdx = TmcfFormat.localChunkIndexInTrf(pos)

        val fileLen = file.length()
        if (fileLen < TmcfFormat.DATA_START_OFFSET) {
            return TmcfReadOutcome.Corrupt("Container header truncated in ${file.name}", pedroId)
        }

        return try {
            RandomAccessFile(file, "r").use { raf ->
                val header = ByteArray(TmcfFormat.HEADER_BYTES)
                raf.readFully(header)
                val hb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
                val magic = hb.int
                val version = hb.short.toInt() and 0xFFFF
                hb.short // flags/reserved
                val pedroCount = hb.int
                hb.int // reserved
                val masterTableOffset = hb.long
                val dataEndOffset = hb.long
                if (magic != TmcfFormat.MAGIC || version != TmcfFormat.VERSION ||
                    pedroCount != TmcfFormat.PEDROS_PER_CONTAINER ||
                    masterTableOffset < TmcfFormat.DATA_START_OFFSET ||
                    dataEndOffset > fileLen || dataEndOffset < masterTableOffset
                ) {
                    return@use TmcfReadOutcome.Corrupt("Structural header validation failed in ${file.name}", pedroId)
                }

                // Read Pedro table entry (8 bytes per Pedro)
                raf.seek(TmcfFormat.PEDRO_TABLE_OFFSET + pedroId * 8L)
                val pOff = raf.readInt().toLong() and 0xFFFF_FFFFL
                val pLen = raf.readInt()
                if (pOff == 0L || pLen == 0) return@use TmcfReadOutcome.Missing
                if (pOff < TmcfFormat.DATA_START_OFFSET || pLen <= 0 ||
                    pLen > TmcfFormat.MAX_PEDRO_BYTES || pOff + pLen.toLong() > masterTableOffset
                ) {
                    return@use TmcfReadOutcome.Corrupt("Pedro $pedroId bounds invalid in ${file.name}", pedroId)
                }

                val pedroBytes = ByteArray(pLen)
                raf.seek(pOff)
                raf.readFully(pedroBytes)
                val trfRecords = decodePedroBlob(pedroBytes)
                    ?: return@use TmcfReadOutcome.Corrupt("Pedro $pedroId structural decode failed", pedroId)
                val chunkPayload = trfRecords[trfSlot]?.get(chunkIdx) ?: return@use TmcfReadOutcome.Missing

                val osmiumBytes: ByteArray = if ((chunkPayload.flags and TmcfFormat.FLAG_MASTER_REF) != 0) {
                    if (chunkPayload.payloadBytes.size != 32) {
                        return@use TmcfReadOutcome.Corrupt("Invalid master pointer in Pedro $pedroId", pedroId)
                    }
                    val masterHashHex = bytesToHex(chunkPayload.payloadBytes)
                    val masters = readMasterTable(raf, masterTableOffset, dataEndOffset)
                        ?: return@use TmcfReadOutcome.Corrupt("Container master table corrupt in ${file.name}", pedroId)
                    masters[masterHashHex]?.compressedBlocks
                        ?: return@use TmcfReadOutcome.Corrupt("Missing dedup master $masterHashHex", pedroId)
                } else {
                    chunkPayload.payloadBytes
                }

                val decodedBlocks = OsmiumCodec.decode(osmiumBytes)
                    ?: return@use TmcfReadOutcome.Corrupt("Osmium decompression failed in Pedro $pedroId", pedroId)
                if (decodedBlocks.size != Chunk.VOLUME) {
                    return@use TmcfReadOutcome.Corrupt("Unexpected block array size in Pedro $pedroId", pedroId)
                }
                val blockData = if (chunkPayload.sparseBlockData.isNotEmpty()) {
                    TessellateRegionFormat.decodeSparseBlockData(
                        chunkPayload.sparseBlockData, 0, chunkPayload.sparseBlockData.size
                    ) ?: return@use TmcfReadOutcome.Corrupt("Corrupt sparse block data in Pedro $pedroId", pedroId)
                } else {
                    emptyMap()
                }
                val lodBytes = chunkPayload.lodData.takeIf { it.isNotEmpty() }
                TmcfReadOutcome.Valid(decodedBlocks, blockData, lodBytes, recoveredFromBackup = recovered)
            }
        } catch (e: Exception) {
            TmcfReadOutcome.Corrupt("I/O or decode failure in Pedro $pedroId: ${e.message}", pedroId)
        }
    }

    private fun loadContainerState(file: File): ContainerState? {
        return try {
            val fileLen = file.length()
            if (fileLen < TmcfFormat.DATA_START_OFFSET) return null
            RandomAccessFile(file, "r").use { raf ->
                val header = ByteArray(TmcfFormat.HEADER_BYTES)
                raf.readFully(header)
                val hb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
                val magic = hb.int
                val version = hb.short.toInt() and 0xFFFF
                hb.short
                val pedroCount = hb.int
                hb.int
                val masterTableOffset = hb.long
                val dataEndOffset = hb.long
                if (magic != TmcfFormat.MAGIC || version != TmcfFormat.VERSION ||
                    pedroCount != TmcfFormat.PEDROS_PER_CONTAINER ||
                    masterTableOffset < TmcfFormat.DATA_START_OFFSET ||
                    dataEndOffset > fileLen || dataEndOffset < masterTableOffset
                ) return null

                val state = ContainerState()
                val pTable = ByteArray(TmcfFormat.PEDRO_TABLE_BYTES)
                raf.seek(TmcfFormat.PEDRO_TABLE_OFFSET)
                raf.readFully(pTable)
                val pbb = ByteBuffer.wrap(pTable).order(ByteOrder.BIG_ENDIAN)
                for (i in 0 until TmcfFormat.PEDROS_PER_CONTAINER) {
                    state.pedroOffsets[i] = pbb.int.toLong() and 0xFFFF_FFFFL
                    state.pedroLengths[i] = pbb.int
                }

                val tTable = ByteArray(TmcfFormat.TRF_TABLE_BYTES)
                raf.seek(TmcfFormat.TRF_TABLE_OFFSET)
                raf.readFully(tTable)
                val tbb = ByteBuffer.wrap(tTable).order(ByteOrder.BIG_ENDIAN)
                for (i in 0 until TmcfFormat.TRFS_PER_CONTAINER) {
                    state.trfOffsets[i] = tbb.int
                    state.trfLengths[i] = tbb.int
                }

                var isolatedAnyPedro = false
                for (pId in 0 until TmcfFormat.PEDROS_PER_CONTAINER) {
                    val off = state.pedroOffsets[pId]
                    val len = state.pedroLengths[pId]
                    if (off == 0L || len <= 0) continue
                    if (off >= TmcfFormat.DATA_START_OFFSET && len <= TmcfFormat.MAX_PEDRO_BYTES && off + len <= masterTableOffset) {
                        val blob = ByteArray(len)
                        raf.seek(off)
                        raf.readFully(blob)
                        if (decodePedroBlob(blob) != null) {
                            state.pedroBlobs[pId] = blob
                        } else {
                            // Isolate corrupt Pedro while preserving rest of container!
                            state.pedroOffsets[pId] = 0L
                            state.pedroLengths[pId] = 0
                            isolatedAnyPedro = true
                        }
                    } else {
                        state.pedroOffsets[pId] = 0L
                        state.pedroLengths[pId] = 0
                        isolatedAnyPedro = true
                    }
                }

                val loadedMasters = readMasterTable(raf, masterTableOffset, dataEndOffset) ?: return null
                state.masters.putAll(loadedMasters)
                if (isolatedAnyPedro) {
                    // Recompute master refcounts from surviving valid Pedro blobs so an isolated
                    // corrupt Pedro cannot skew refcounts or keep orphaned masters alive.
                    for (entry in state.masters.values) {
                        entry.refCount = 0
                    }
                    for (blob in state.pedroBlobs.values) {
                        val trfs = decodePedroBlob(blob) ?: continue
                        for (chunks in trfs.values) {
                            for (rec in chunks.values) {
                                if ((rec.flags and TmcfFormat.FLAG_MASTER_REF) != 0 && rec.payloadBytes.size == 32) {
                                    val hex = bytesToHex(rec.payloadBytes)
                                    state.masters[hex]?.let { it.refCount += 1 }
                                }
                            }
                        }
                    }
                    sweepZeroRefMasters(state.masters)
                }
                state
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun persistContainerAtomically(tmcfPos: TmcfPos, state: ContainerState): Boolean {
        val primary = fileFor(tmcfPos)
        val backup = backupFileFor(tmcfPos)
        val tmp = File(saveDir, "${primary.name}${TmcfFormat.TEMP_SUFFIX}")

        if (state.pedroBlobs.isEmpty() && state.masters.isEmpty()) {
            if (tmp.exists()) tmp.delete()
            if (primary.exists()) primary.delete()
            if (backup.exists()) backup.delete()
            return true
        }

        var succeeded = false
        try {
            val newPedroOffsets = LongArray(TmcfFormat.PEDROS_PER_CONTAINER)
            val newPedroLengths = IntArray(TmcfFormat.PEDROS_PER_CONTAINER)
            val masterBytes = encodeMasterTable(state.masters)

            RandomAccessFile(tmp, "rw").use { raf ->
                raf.setLength(0L)
                raf.seek(TmcfFormat.DATA_START_OFFSET)
                var cursor = TmcfFormat.DATA_START_OFFSET
                for (pId in 0 until TmcfFormat.PEDROS_PER_CONTAINER) {
                    val blob = state.pedroBlobs[pId] ?: continue
                    raf.write(blob)
                    newPedroOffsets[pId] = cursor
                    newPedroLengths[pId] = blob.size
                    cursor += blob.size.toLong()
                }
                val masterTableOffset = cursor
                raf.write(masterBytes)
                val dataEndOffset = masterTableOffset + masterBytes.size.toLong()

                // Write Pedro table (4 KB)
                val pBuf = ByteArray(TmcfFormat.PEDRO_TABLE_BYTES)
                val pbb = ByteBuffer.wrap(pBuf).order(ByteOrder.BIG_ENDIAN)
                for (i in 0 until TmcfFormat.PEDROS_PER_CONTAINER) {
                    pbb.putInt(newPedroOffsets[i].toInt())
                    pbb.putInt(newPedroLengths[i])
                }
                // Write TRF addressing table (32 KB)
                val tBuf = ByteArray(TmcfFormat.TRF_TABLE_BYTES)
                val tbb = ByteBuffer.wrap(tBuf).order(ByteOrder.BIG_ENDIAN)
                for (i in 0 until TmcfFormat.TRFS_PER_CONTAINER) {
                    tbb.putInt(state.trfOffsets[i])
                    tbb.putInt(state.trfLengths[i])
                }
                // Write header (32 B)
                val hBuf = ByteArray(TmcfFormat.HEADER_BYTES)
                val hbb = ByteBuffer.wrap(hBuf).order(ByteOrder.BIG_ENDIAN)
                hbb.putInt(TmcfFormat.MAGIC)
                hbb.putShort(TmcfFormat.VERSION.toShort())
                hbb.putShort(0) // flags
                hbb.putInt(TmcfFormat.PEDROS_PER_CONTAINER)
                hbb.putInt(0) // reserved
                hbb.putLong(masterTableOffset)
                hbb.putLong(dataEndOffset)

                raf.seek(0L)
                raf.write(hBuf)
                raf.write(pBuf)
                raf.write(tBuf)
                try {
                    raf.channel.force(true)
                } catch (_: SyncFailedException) {
                }
            }

            testWriteStageHook?.invoke("BEFORE_FINAL_RENAME", primary, tmp)

            // Rotate container-level .bak before replacing primary
            if (primary.exists() && primary.isFile) {
                val bakTmp = File(saveDir, "${backup.name}${TmcfFormat.TEMP_SUFFIX}")
                FileOutputStream(bakTmp).use { fos ->
                    primary.inputStream().use { ins -> ins.copyTo(fos) }
                    fos.flush()
                    try { fos.fd.sync() } catch (_: SyncFailedException) {}
                }
                renameReplacing(bakTmp, backup)
            }

            if (!renameReplacing(tmp, primary)) {
                throw IOException("Failed atomic rename ${tmp.name} -> ${primary.name}")
            }
            succeeded = true
            return true
        } catch (_: Exception) {
            return false
        } finally {
            if (!succeeded && tmp.exists()) tmp.delete()
        }
    }

    private fun encodePedroBlob(trfs: Map<Int, Map<Int, DecodedChunkPayload>>): ByteArray {
        val out = java.io.ByteArrayOutputStream(1024)
        val dos = java.io.DataOutputStream(out)
        dos.writeInt(PEDRO_MAGIC)
        dos.writeShort(trfs.size and 0xFFFF)
        for ((trfSlot, chunks) in trfs) {
            dos.writeShort(trfSlot and 0xFFFF)
            dos.writeShort(chunks.size and 0xFFFF)
            for ((chunkIdx, rec) in chunks) {
                dos.writeShort(chunkIdx and 0xFFFF)
                dos.writeByte(rec.flags and 0xFF)
                dos.writeInt(rec.payloadBytes.size)
                dos.write(rec.payloadBytes)
                if ((rec.flags and TmcfFormat.FLAG_HAS_BLOCK_DATA) != 0) {
                    dos.writeInt(rec.sparseBlockData.size)
                    dos.write(rec.sparseBlockData)
                }
                if ((rec.flags and TmcfFormat.FLAG_HAS_LOD_DATA) != 0) {
                    dos.writeInt(rec.lodData.size)
                    dos.write(rec.lodData)
                }
            }
        }
        dos.flush()
        return out.toByteArray()
    }

    private fun decodePedroBlob(bytes: ByteArray): HashMap<Int, HashMap<Int, DecodedChunkPayload>>? {
        if (bytes.size < 6) return null
        return try {
            val dis = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes))
            if (dis.readInt() != PEDRO_MAGIC) return null
            val trfCount = dis.readUnsignedShort()
            if (trfCount > TmcfFormat.TRFS_PER_PEDRO) return null
            val out = HashMap<Int, HashMap<Int, DecodedChunkPayload>>(trfCount)
            for (t in 0 until trfCount) {
                val trfSlot = dis.readUnsignedShort()
                if (trfSlot >= TmcfFormat.TRFS_PER_CONTAINER) return null
                val chunkCount = dis.readUnsignedShort()
                if (chunkCount > TessellateRegionFormat.CHUNKS_PER_REGION) return null
                val chunkMap = HashMap<Int, DecodedChunkPayload>(chunkCount)
                for (c in 0 until chunkCount) {
                    val chunkIdx = dis.readUnsignedShort()
                    if (chunkIdx >= TessellateRegionFormat.CHUNKS_PER_REGION) return null
                    val flags = dis.readUnsignedByte()
                    val payloadLen = dis.readInt()
                    if (payloadLen <= 0 || payloadLen > TmcfFormat.MAX_RECORD_BYTES || payloadLen > dis.available()) {
                        return null
                    }
                    val payload = ByteArray(payloadLen)
                    dis.readFully(payload)
                    val sparseData = if ((flags and TmcfFormat.FLAG_HAS_BLOCK_DATA) != 0) {
                        val sLen = dis.readInt()
                        if (sLen < 0 || sLen > TmcfFormat.MAX_RECORD_BYTES || sLen > dis.available()) return null
                        ByteArray(sLen).also { dis.readFully(it) }
                    } else ByteArray(0)
                    val lodData = if ((flags and TmcfFormat.FLAG_HAS_LOD_DATA) != 0) {
                        val lLen = dis.readInt()
                        if (lLen < 0 || lLen > TmcfFormat.MAX_RECORD_BYTES || lLen > dis.available()) return null
                        ByteArray(lLen).also { dis.readFully(it) }
                    } else ByteArray(0)
                    chunkMap[chunkIdx] = DecodedChunkPayload(flags, payload, sparseData, lodData)
                }
                out[trfSlot] = chunkMap
            }
            if (dis.available() != 0) return null
            out
        } catch (_: Exception) {
            null
        }
    }

    private fun encodeMasterTable(masters: Map<String, TmcfMasterEntry>): ByteArray {
        val out = java.io.ByteArrayOutputStream(64 + masters.size * 64)
        val dos = java.io.DataOutputStream(out)
        dos.writeInt(MASTER_TABLE_MAGIC)
        dos.writeInt(masters.size)
        for (entry in masters.values) {
            dos.write(entry.hashBytes, 0, 32)
            dos.writeInt(entry.refCount)
            dos.writeInt(entry.compressedBlocks.size)
            dos.write(entry.compressedBlocks)
        }
        dos.flush()
        return out.toByteArray()
    }

    private fun readMasterTable(
        raf: RandomAccessFile,
        offset: Long,
        dataEnd: Long
    ): LinkedHashMap<String, TmcfMasterEntry>? {
        val len = dataEnd - offset
        if (len < 8 || len > 128L * 1024L * 1024L) return null
        return try {
            val buf = ByteArray(len.toInt())
            raf.seek(offset)
            raf.readFully(buf)
            val dis = java.io.DataInputStream(java.io.ByteArrayInputStream(buf))
            if (dis.readInt() != MASTER_TABLE_MAGIC) return null
            val count = dis.readInt()
            if (count < 0 || count > 2_000_000) return null
            val map = LinkedHashMap<String, TmcfMasterEntry>(count)
            for (i in 0 until count) {
                val hash = ByteArray(32)
                dis.readFully(hash)
                val refCount = dis.readInt()
                val blobLen = dis.readInt()
                if (blobLen < 0 || blobLen > TmcfFormat.MAX_MASTER_BYTES || blobLen > dis.available()) return null
                val blob = ByteArray(blobLen)
                dis.readFully(blob)
                val hex = bytesToHex(hash)
                map[hex] = TmcfMasterEntry(hex, hash, blob, refCount)
            }
            if (dis.available() != 0) return null
            map
        } catch (_: Exception) {
            null
        }
    }

    private fun decrementMastersInPedroBlob(blob: ByteArray, masters: MutableMap<String, TmcfMasterEntry>) {
        val trfs = decodePedroBlob(blob) ?: return
        for (chunks in trfs.values) {
            for (rec in chunks.values) {
                if ((rec.flags and TmcfFormat.FLAG_MASTER_REF) != 0 && rec.payloadBytes.size == 32) {
                    val hex = bytesToHex(rec.payloadBytes)
                    masters[hex]?.let { it.refCount = (it.refCount - 1).coerceAtLeast(0) }
                }
            }
        }
    }

    private fun sweepZeroRefMasters(masters: MutableMap<String, TmcfMasterEntry>) {
        val it = masters.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.refCount <= 0) {
                it.remove()
            }
        }
    }

    private fun pedroIdForTrfSlot(trfSlot: Int): Int {
        val lx = trfSlot and 15
        val lz = (trfSlot shr 4) and 15
        val ly = (trfSlot shr 8) and 15
        val px = lx / TmcfFormat.PEDRO_DIM_X
        val pz = lz / TmcfFormat.PEDRO_DIM_Z
        val py = ly / TmcfFormat.PEDRO_DIM_Y
        return (py * TmcfFormat.PEDROS_PER_AXIS + pz) * TmcfFormat.PEDROS_PER_AXIS + px
    }

    private fun renameReplacing(source: File, target: File): Boolean {
        if (source.renameTo(target)) return true
        if (target.exists()) {
            val swap = File(target.parentFile, "${target.name}.swap")
            if (swap.exists()) swap.delete()
            if (target.renameTo(swap)) {
                if (source.renameTo(target)) {
                    swap.delete()
                    return true
                }
                swap.renameTo(target)
            }
        }
        return false
    }

    companion object {
        private const val PEDRO_MAGIC: Int = 0x50454452 // "PEDR"
        private const val MASTER_TABLE_MAGIC: Int = 0x4D535452 // "MSTR"

        private fun bytesToHex(bytes: ByteArray): String {
            val digits = "0123456789abcdef"
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = digits[v ushr 4]
                out[i * 2 + 1] = digits[v and 0x0F]
            }
            return String(out)
        }
    }
}
