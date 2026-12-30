package com.nitrous.tessellate.save

import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkPos
import com.nitrous.tessellate.world.TypedValue
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.io.SyncFailedException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger
import java.util.zip.CRC32

/**
 * Region-aligned 64-bit integer coordinates (each region covers 16x16x16 = 4096 chunks).
 */
data class RegionPos(
    val x: Long,
    val y: Long,
    val z: Long
) {
    companion object {
        fun fromChunkPos(pos: ChunkPos): RegionPos = RegionPos(
            x = pos.x shr TessellateRegionFormat.REGION_SHIFT,
            y = pos.y shr TessellateRegionFormat.REGION_SHIFT,
            z = pos.z shr TessellateRegionFormat.REGION_SHIFT
        )
    }
}

/**
 * Decoded payload for a single chunk stored inside a `.trf` region file.
 */
data class TrfChunkRecord(
    val blocks: ByteArray,
    val blockData: Map<Int, Map<String, TypedValue>> = emptyMap(),
    val lodData: ByteArray? = null
)

/**
 * Mutation entry for batched `.trf` region writes.
 * Setting [blocks] to `null` (and empty [blockData]) deletes/clears the slot.
 */
data class TrfChunkWriteEntry(
    val pos: ChunkPos,
    val blocks: ByteArray?,
    val blockData: Map<Int, Map<String, TypedValue>> = emptyMap(),
    val lodData: ByteArray? = null
)

/**
 * Result of reading a chunk slot from a `.trf` region file.
 */
sealed class TrfReadOutcome {
    data object Missing : TrfReadOutcome()
    data class Valid(val record: TrfChunkRecord, val recoveredFromBackup: Boolean = false) : TrfReadOutcome()
    data class Corrupt(val reason: String, val sectorId: Int = -1) : TrfReadOutcome()
}

/**
 * Binary layout constants and coordinate math for Tessellate Region File (`.trf`) v1.
 *
 * All multi-byte integers are **Big-Endian** (`ByteOrder.BIG_ENDIAN`).
 *
 * ## File Layout (8-byte aligned header & sector index)
 * - **Header (32 bytes, offset `0..31`):**
 *   - `0..3`   (`uint32`): Magic `0x54524631` (`"TRF1"`)
 *   - `4..5`   (`uint16`): Format version (`1`)
 *   - `6`      (`uint8`) : `sectorDim` (`2` for 2x2x2=8 chunks/sector, `4` for 4x4x4=64 chunks/sector)
 *   - `7`      (`uint8`) : `flags` (`0` in v1)
 *   - `8..11`  (`uint32`): `sectorCount` (`(16 / sectorDim)^3`: `512` for 2^3, `64` for 4^3)
 *   - `12..19` (`uint64`): `indexOffset` (`32L`, 8-byte aligned)
 *   - `20..27` (`uint64`): `dataEndOffset` (total valid file length in bytes)
 *   - `28..31` (`uint32`): `headerAndIndexCrc32` (CRC-32 over header `[0..28)` + full sector index table)
 *
 * - **Sector Index Table (`sectorCount * 16` bytes at `indexOffset`):**
 *   Each 16-byte entry:
 *   - `0..7`   (`uint64`): `sectorOffset` (`0L` = unallocated / empty sector)
 *   - `8..11`  (`uint32`): `sectorByteLength` (`0` = unallocated / empty sector)
 *   - `12..15` (`uint32`): `sectorCrc32` (CRC-32 over entire sector block bytes)
 *
 * - **Sector Block (variable-length, allocated only if at least one chunk in the sector is non-empty):**
 *   - **Sector Header (`chunksPerSector * 8` bytes: `64B` for 2^3, `512B` for 4^3):**
 *     Each 8-byte slot entry:
 *     - `0..3` (`uint32`): `relOffset` (byte offset relative to start of this sector block; `0` = empty slot)
 *     - `4..7` (`uint32`): `flagsAndLength` (`bit 31` = `HAS_BLOCK_DATA_FLAG`, bits `0..30` = record byte length)
 *   - **Chunk Records (contiguous variable-length payload bytes, NO per-record self-describing metadata):**
 *     - When `HAS_BLOCK_DATA_FLAG == 0`: pure Osmium-compressed block bytes (`OsmiumCodec.encode(blocks)`).
 *     - When `HAS_BLOCK_DATA_FLAG == 1`: `[blockLen: uint32 BE][osmiumBlockBytes][sparseBlockDataBytes]`.
 */
object TessellateRegionFormat {
    const val MAGIC: Int = 0x54524631 // "TRF1"
    const val VERSION: Int = 1
    const val REGION_DIM: Int = 16
    const val REGION_SHIFT: Int = 4
    const val REGION_MASK: Int = 15
    const val CHUNKS_PER_REGION: Int = REGION_DIM * REGION_DIM * REGION_DIM // 4096

    const val SECTOR_DIM_2: Int = 2 // 2x2x2 = 8 chunks/sector, 512 sectors/region
    const val SECTOR_DIM_4: Int = 4 // 4x4x4 = 64 chunks/sector, 64 sectors/region

    /**
     * Default sector size selected by benchmark (`4^3` = 64 chunks/sector, 64 sectors/region):
     * 8x smaller index (1024B vs 8192B), smaller files across sparse/partialY/full occupancy,
     * 1.4x-2.5x faster random reads, and 2.2x-2.7x faster single-chunk rewrites than `2^3`.
     * Trade-off: 64-chunk vs 8-chunk blast radius, mitigated by per-sector CRC-32 + `.bak`.
     */
    const val DEFAULT_SECTOR_DIM: Int = SECTOR_DIM_4

    const val HEADER_SIZE_BYTES: Int = 32
    const val INDEX_ENTRY_BYTES: Int = 16
    const val SLOT_ENTRY_BYTES: Int = 8
    const val INDEX_OFFSET_V1: Long = HEADER_SIZE_BYTES.toLong() // 32L (8-byte aligned)

    const val HAS_BLOCK_DATA_FLAG: Int = 1 shl 31
    const val HAS_LOD_DATA_FLAG: Int = 1 shl 30
    const val LENGTH_MASK: Int = 0x3FFF_FFFF

    const val FILE_PREFIX: String = "r_"
    const val FILE_EXTENSION: String = ".trf"
    const val BACKUP_SUFFIX: String = ".bak"
    const val TEMP_SUFFIX: String = ".tmp"
    const val CORRUPT_SUFFIX: String = ".corrupt"
    const val REGIONS_DIR_NAME: String = "regions"

    // Upper bounds to guard against OOM on corrupt/crafted files
    const val MAX_RECORD_BYTES: Int = 2 * 1024 * 1024 // 2 MiB per chunk record
    const val MAX_SECTOR_BYTES: Int = 64 * 1024 * 1024 // 64 MiB per sector
    private const val MAX_BLOCK_DATA_KEY_BYTES: Int = 1024
    private const val MAX_BLOCK_DATA_STR_BYTES: Int = 65536
    private const val MAX_PROPS_PER_BLOCK: Int = 255

    private const val TYPE_BOOLEAN: Int = 1
    private const val TYPE_STRING: Int = 2
    private const val TYPE_INT: Int = 3

    fun isValidSectorDim(sectorDim: Int): Boolean =
        sectorDim == SECTOR_DIM_2 || sectorDim == SECTOR_DIM_4

    fun sectorsPerAxis(sectorDim: Int): Int = REGION_DIM / sectorDim

    fun sectorCount(sectorDim: Int): Int {
        val axis = sectorsPerAxis(sectorDim)
        return axis * axis * axis
    }

    fun chunksPerSector(sectorDim: Int): Int = sectorDim * sectorDim * sectorDim

    fun indexTableSizeBytes(sectorDim: Int): Int = sectorCount(sectorDim) * INDEX_ENTRY_BYTES

    fun sectorHeaderSizeBytes(sectorDim: Int): Int = chunksPerSector(sectorDim) * SLOT_ENTRY_BYTES

    fun localCoord(chunkCoord: Long): Int = (chunkCoord and REGION_MASK.toLong()).toInt()

    fun sectorIdForLocal(lx: Int, ly: Int, lz: Int, sectorDim: Int): Int {
        val axis = sectorsPerAxis(sectorDim)
        val sx = lx / sectorDim
        val sy = ly / sectorDim
        val sz = lz / sectorDim
        return (sy * axis + sz) * axis + sx
    }

    fun slotIndexForLocal(lx: Int, ly: Int, lz: Int, sectorDim: Int): Int {
        val clx = lx % sectorDim
        val cly = ly % sectorDim
        val clz = lz % sectorDim
        return (cly * sectorDim + clz) * sectorDim + clx
    }

    fun sectorIdForChunk(pos: ChunkPos, sectorDim: Int): Int =
        sectorIdForLocal(localCoord(pos.x), localCoord(pos.y), localCoord(pos.z), sectorDim)

    fun slotIndexForChunk(pos: ChunkPos, sectorDim: Int): Int =
        slotIndexForLocal(localCoord(pos.x), localCoord(pos.y), localCoord(pos.z), sectorDim)

    fun encodeRegionFilename(regionPos: RegionPos): String {
        return "$FILE_PREFIX${ChunkFilenameCodec.encodeBase36(regionPos.x)}_" +
            "${ChunkFilenameCodec.encodeBase36(regionPos.y)}_" +
            "${ChunkFilenameCodec.encodeBase36(regionPos.z)}$FILE_EXTENSION"
    }

    /**
     * Serializes sparse per-chunk custom block data into a compact binary section.
     * Returns an empty array if [blockData] contains no non-empty property maps.
     */
    fun encodeSparseBlockData(blockData: Map<Int, Map<String, TypedValue>>): ByteArray {
        if (blockData.isEmpty()) return EMPTY_BYTES
        val validEntries = ArrayList<Map.Entry<Int, Map<String, TypedValue>>>(blockData.size)
        for (entry in blockData.entries) {
            if (entry.key in 0 until Chunk.VOLUME && entry.value.isNotEmpty()) {
                validEntries.add(entry)
            }
        }
        if (validEntries.isEmpty()) return EMPTY_BYTES

        val baos = ByteArrayOutputStream(64 * validEntries.size)
        val dos = DataOutputStream(baos)
        dos.writeShort(validEntries.size and 0xFFFF)
        for (entry in validEntries) {
            val props = entry.value
            val propCount = props.size.coerceAtMost(MAX_PROPS_PER_BLOCK)
            dos.writeShort(entry.key and 0xFFFF)
            dos.writeByte(propCount)
            var written = 0
            for ((k, v) in props) {
                if (written >= propCount) break
                val keyBytes = k.toByteArray(Charsets.UTF_8)
                require(keyBytes.size <= MAX_BLOCK_DATA_KEY_BYTES) {
                    "Block data key exceeds max length ($MAX_BLOCK_DATA_KEY_BYTES bytes): $k"
                }
                dos.writeShort(keyBytes.size)
                dos.write(keyBytes)
                when (v) {
                    is TypedValue.BooleanValue -> {
                        dos.writeByte(TYPE_BOOLEAN)
                        dos.writeByte(if (v.value) 1 else 0)
                    }
                    is TypedValue.StringValue -> {
                        val valBytes = v.value.toByteArray(Charsets.UTF_8)
                        require(valBytes.size <= MAX_BLOCK_DATA_STR_BYTES) {
                            "Block data string exceeds max length ($MAX_BLOCK_DATA_STR_BYTES bytes)"
                        }
                        dos.writeByte(TYPE_STRING)
                        dos.writeInt(valBytes.size)
                        dos.write(valBytes)
                    }
                    is TypedValue.IntValue -> {
                        dos.writeByte(TYPE_INT)
                        dos.writeInt(v.value)
                    }
                }
                written++
            }
        }
        dos.flush()
        return baos.toByteArray()
    }

    /**
     * Decodes a compact binary sparse block-data section produced by [encodeSparseBlockData].
     * Returns `null` if truncated, malformed, or out-of-bounds.
     */
    fun decodeSparseBlockData(bytes: ByteArray, offset: Int, length: Int): Map<Int, Map<String, TypedValue>>? {
        if (length <= 0) return emptyMap()
        if (offset < 0 || offset + length > bytes.size || length < 2) return null
        return try {
            val dis = DataInputStream(java.io.ByteArrayInputStream(bytes, offset, length))
            val entryCount = dis.readUnsignedShort()
            if (entryCount > Chunk.VOLUME) return null
            val result = HashMap<Int, Map<String, TypedValue>>(entryCount)
            for (i in 0 until entryCount) {
                val voxelIdx = dis.readUnsignedShort()
                if (voxelIdx >= Chunk.VOLUME) return null
                val propCount = dis.readUnsignedByte()
                val props = HashMap<String, TypedValue>(propCount)
                for (p in 0 until propCount) {
                    val keyLen = dis.readUnsignedShort()
                    if (keyLen > MAX_BLOCK_DATA_KEY_BYTES) return null
                    val keyBytes = ByteArray(keyLen)
                    dis.readFully(keyBytes)
                    val key = String(keyBytes, Charsets.UTF_8)
                    val value = when (dis.readUnsignedByte()) {
                        TYPE_BOOLEAN -> TypedValue.BooleanValue(dis.readUnsignedByte() != 0)
                        TYPE_STRING -> {
                            val strLen = dis.readInt()
                            if (strLen < 0 || strLen > MAX_BLOCK_DATA_STR_BYTES || strLen > dis.available()) {
                                return null
                            }
                            val strBytes = ByteArray(strLen)
                            dis.readFully(strBytes)
                            TypedValue.StringValue(String(strBytes, Charsets.UTF_8))
                        }
                        TYPE_INT -> TypedValue.IntValue(dis.readInt())
                        else -> return null
                    }
                    props[key] = value
                }
                if (props.isNotEmpty()) {
                    result[voxelIdx] = props
                }
            }
            if (dis.available() != 0) return null
            result
        } catch (_: Exception) {
            null
        }
    }

    internal fun computeCrc32(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        val crc = CRC32()
        crc.update(bytes, offset, length)
        return crc.value.toInt()
    }

    internal fun computeHeaderAndIndexCrc(headerNoCrc: ByteArray, indexBytes: ByteArray): Int {
        val crc = CRC32()
        crc.update(headerNoCrc, 0, 28)
        crc.update(indexBytes, 0, indexBytes.size)
        return crc.value.toInt()
    }

    val EMPTY_BYTES = ByteArray(0)
}

/**
 * Thread-safe manager for reading, writing, deleting, and recovering `.trf` region files
 * inside [regionsDir].
 */
class TrfRegionStore(
    val regionsDir: File,
    val defaultSectorDim: Int = TessellateRegionFormat.DEFAULT_SECTOR_DIM
) {
    init {
        require(TessellateRegionFormat.isValidSectorDim(defaultSectorDim)) {
            "Unsupported .trf sectorDim: $defaultSectorDim (expected 2 or 4)"
        }
    }

    private val regionLocks = ConcurrentHashMap<RegionPos, Any>()

    /**
     * Optional test hook invoked at atomic write boundaries during `.trf` flush.
     */
    @Volatile
    var testWriteStageHook: ((stage: String, targetFile: File, tmpFile: File) -> Unit)? = null

    private fun lockFor(regionPos: RegionPos): Any = regionLocks.computeIfAbsent(regionPos) { Any() }

    fun regionFileFor(regionPos: RegionPos): File =
        File(regionsDir, TessellateRegionFormat.encodeRegionFilename(regionPos))

    fun backupFileFor(regionPos: RegionPos): File =
        File(regionsDir, "${TessellateRegionFormat.encodeRegionFilename(regionPos)}${TessellateRegionFormat.BACKUP_SUFFIX}")

    fun hasRegionFile(regionPos: RegionPos): Boolean {
        val f = regionFileFor(regionPos)
        return f.exists() && f.isFile
    }

    fun deleteRegion(regionPos: RegionPos): Boolean = synchronized(lockFor(regionPos)) {
        val primary = regionFileFor(regionPos)
        val backup = backupFileFor(regionPos)
        val tmp = File(regionsDir, "${primary.name}${TessellateRegionFormat.TEMP_SUFFIX}")
        var deletedAny = false
        if (primary.exists() && primary.delete()) deletedAny = true
        if (backup.exists() && backup.delete()) deletedAny = true
        if (tmp.exists() && tmp.delete()) deletedAny = true
        deletedAny
    }

    /**
     * Reads a single chunk record from its `.trf` region file.
     * Falls back to `.trf.bak` if the primary header/index or requested sector fails validation.
     * When [quarantineOnPrimaryHeaderCorrupt] is true and primary header/index is corrupt,
     * renames the corrupt primary file to `.corrupt` (only when a valid backup exists or explicitly requested).
     */
    fun readChunk(
        pos: ChunkPos,
        quarantineOnPrimaryHeaderCorrupt: Boolean = false
    ): TrfReadOutcome {
        val regionPos = RegionPos.fromChunkPos(pos)
        return synchronized(lockFor(regionPos)) {
            val primary = regionFileFor(regionPos)
            val backup = backupFileFor(regionPos)
            if (!primary.exists() && !backup.exists()) {
                return@synchronized TrfReadOutcome.Missing
            }

            if (primary.exists() && primary.isFile) {
                val primaryHeader = readAndValidateHeader(primary)
                if (primaryHeader != null) {
                    val primaryOutcome = readSlotFromValidatedFile(primary, primaryHeader, pos, fromBackup = false)
                    if (primaryOutcome !is TrfReadOutcome.Corrupt) {
                        return@synchronized primaryOutcome
                    }
                    // Sector-localized corruption: try reading JUST that sector from .bak
                    if (backup.exists() && backup.isFile) {
                        val backupHeader = readAndValidateHeader(backup)
                        if (backupHeader != null) {
                            val backupOutcome = readSlotFromValidatedFile(backup, backupHeader, pos, fromBackup = true)
                            if (backupOutcome is TrfReadOutcome.Valid || backupOutcome is TrfReadOutcome.Missing) {
                                LOGGER.warning(
                                    "Sector ${primaryOutcome.sectorId} corrupt in ${primary.name}; recovered chunk $pos from ${backup.name}"
                                )
                                return@synchronized backupOutcome
                            }
                        }
                    }
                    return@synchronized primaryOutcome
                }

                // Primary header/index is corrupt -> try full .bak fallback
                LOGGER.warning("Primary region header/index corrupt in ${primary.name}; checking ${backup.name}")
                if (backup.exists() && backup.isFile) {
                    val backupHeader = readAndValidateHeader(backup)
                    if (backupHeader != null) {
                        if (quarantineOnPrimaryHeaderCorrupt) {
                            quarantineFile(primary)
                        }
                        return@synchronized readSlotFromValidatedFile(backup, backupHeader, pos, fromBackup = true)
                    }
                }
                return@synchronized TrfReadOutcome.Corrupt("Primary header/index corrupt in ${primary.name}")
            }

            // Primary missing, try .bak
            if (backup.exists() && backup.isFile) {
                val backupHeader = readAndValidateHeader(backup)
                    ?: return@synchronized TrfReadOutcome.Corrupt("Backup header/index corrupt in ${backup.name}")
                return@synchronized readSlotFromValidatedFile(backup, backupHeader, pos, fromBackup = true)
            }
            TrfReadOutcome.Missing
        }
    }

    /**
     * Convenience wrapper to write or delete a single chunk slot inside its `.trf` region file.
     */
    fun writeChunk(
        pos: ChunkPos,
        blocks: ByteArray?,
        blockData: Map<Int, Map<String, TypedValue>> = emptyMap(),
        lodData: ByteArray? = null
    ): Boolean = writeChunks(listOf(TrfChunkWriteEntry(pos, blocks, blockData, lodData)))

    /**
     * Deletes a single chunk slot (sets slot offset/length to 0; drops empty sectors and deletes
     * the region file entirely if all 4096 slots become empty).
     */
    fun deleteChunk(pos: ChunkPos): Boolean = writeChunk(pos, blocks = null, blockData = emptyMap())

    /**
     * Batches writes/deletes across one or more regions, performing at most one atomic rewrite
     * (`write records -> force -> write index -> force -> rotate .bak -> rename`) per region.
     */
    fun writeChunks(entries: List<TrfChunkWriteEntry>): Boolean {
        if (entries.isEmpty()) return true
        val grouped = LinkedHashMap<RegionPos, MutableList<TrfChunkWriteEntry>>()
        for (entry in entries) {
            val rp = RegionPos.fromChunkPos(entry.pos)
            grouped.getOrPut(rp) { ArrayList() }.add(entry)
        }
        var allOk = true
        for ((regionPos, regionEntries) in grouped) {
            if (!applyRegionBatch(regionPos, regionEntries)) {
                allOk = false
            }
        }
        return allOk
    }

    /**
     * Reads raw header/index metadata for diagnostics, tests, and benchmarks.
     */
    fun readRegionHeader(regionPos: RegionPos): ParsedHeader? = synchronized(lockFor(regionPos)) {
        val file = regionFileFor(regionPos)
        if (!file.exists() || !file.isFile) return@synchronized null
        readAndValidateHeader(file)
    }

    /**
     * Counts non-empty allocated sectors in the region file (returns 0 if missing/corrupt).
     */
    fun countAllocatedSectors(regionPos: RegionPos): Int {
        val header = readRegionHeader(regionPos) ?: return 0
        return header.countAllocatedSectors()
    }

    /**
     * Counts total occupied chunk slots across all intact sectors (for tests & benchmarks).
     */
    fun countOccupiedChunks(regionPos: RegionPos): Int = synchronized(lockFor(regionPos)) {
        val file = regionFileFor(regionPos)
        if (!file.exists() || !file.isFile) return@synchronized 0
        val header = readAndValidateHeader(file) ?: return@synchronized 0
        var total = 0
        val chunksPerSector = TessellateRegionFormat.chunksPerSector(header.sectorDim)
        val slotHeaderBytes = TessellateRegionFormat.sectorHeaderSizeBytes(header.sectorDim)
        RandomAccessFile(file, "r").use { raf ->
            val buf = ByteArray(slotHeaderBytes)
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN)
            for (s in 0 until header.sectorCount) {
                if (header.sectorOffsets[s] == 0L || header.sectorLengths[s] < slotHeaderBytes) continue
                raf.seek(header.sectorOffsets[s])
                raf.readFully(buf)
                bb.clear()
                for (slot in 0 until chunksPerSector) {
                    val relOff = bb.int
                    val flagsAndLen = bb.int
                    val len = flagsAndLen and TessellateRegionFormat.LENGTH_MASK
                    if (relOff != 0 && len > 0) total++
                }
            }
        }
        total
    }

    private fun applyRegionBatch(regionPos: RegionPos, batch: List<TrfChunkWriteEntry>): Boolean =
        synchronized(lockFor(regionPos)) {
            if (!regionsDir.exists() && !regionsDir.mkdirs()) {
                return@synchronized false
            }

            val primary = regionFileFor(regionPos)
            val backup = backupFileFor(regionPos)

            // Determine source file for intact existing sectors (prefer primary; fall back to .bak)
            var sourceFile: File? = null
            var sourceHeader: ParsedHeader? = null
            if (primary.exists() && primary.isFile) {
                val h = readAndValidateHeader(primary)
                if (h != null) {
                    sourceFile = primary
                    sourceHeader = h
                } else if (backup.exists() && backup.isFile) {
                    val bh = readAndValidateHeader(backup)
                    if (bh != null) {
                        sourceFile = backup
                        sourceHeader = bh
                    }
                }
            } else if (backup.exists() && backup.isFile) {
                val bh = readAndValidateHeader(backup)
                if (bh != null) {
                    sourceFile = backup
                    sourceHeader = bh
                }
            }

            val sectorDim = sourceHeader?.sectorDim ?: defaultSectorDim
            val sectorCount = TessellateRegionFormat.sectorCount(sectorDim)
            val chunksPerSector = TessellateRegionFormat.chunksPerSector(sectorDim)
            val sectorHeaderBytes = TessellateRegionFormat.sectorHeaderSizeBytes(sectorDim)

            // Group updates by sectorId (last write for same pos wins)
            val updatesBySector = HashMap<Int, HashMap<Int, TrfChunkWriteEntry>>()
            for (entry in batch) {
                val sId = TessellateRegionFormat.sectorIdForChunk(entry.pos, sectorDim)
                val slot = TessellateRegionFormat.slotIndexForChunk(entry.pos, sectorDim)
                updatesBySector.getOrPut(sId) { HashMap() }[slot] = entry
            }

            // Build new sector byte arrays only for modified sectors; copy intact unmodified sectors verbatim
            val newSectorOffsets = LongArray(sectorCount)
            val newSectorLengths = IntArray(sectorCount)
            val newSectorCrcs = IntArray(sectorCount)

            val tmpFile = File(regionsDir, "${primary.name}${TessellateRegionFormat.TEMP_SUFFIX}")
            val indexBytesLen = TessellateRegionFormat.indexTableSizeBytes(sectorDim)
            val recordsStartOffset = TessellateRegionFormat.INDEX_OFFSET_V1 + indexBytesLen.toLong()
            var allocatedSectorCount = 0

            val sourceRaf = sourceFile?.let { RandomAccessFile(it, "r") }
            val backupRaf = if (sourceFile != backup && backup.exists() && backup.isFile) {
                val bh = readAndValidateHeader(backup)
                if (bh != null && bh.sectorDim == sectorDim) Pair(RandomAccessFile(backup, "r"), bh) else null
            } else {
                null
            }

            var writeSucceeded = false
            try {
                var currentOffset = recordsStartOffset
                var rafOut: RandomAccessFile? = null
                try {
                    for (sId in 0 until sectorCount) {
                        val sectorUpdates = updatesBySector[sId]
                        val sectorBytes: ByteArray? = if (sectorUpdates == null) {
                            // Unmodified sector: carry forward verbatim from source if allocated
                            val sh = sourceHeader
                            val srcOff = sh?.sectorOffsets?.get(sId) ?: 0L
                            val srcLen = sh?.sectorLengths?.get(sId) ?: 0
                            if (sh != null && srcOff != 0L && srcLen >= sectorHeaderBytes && sourceRaf != null) {
                                val copied = readRawSector(sourceRaf, srcOff, srcLen, sh.sectorCrcs[sId])
                                copied ?: readFallbackSector(backupRaf, sId, sectorHeaderBytes)
                            } else {
                                null
                            }
                        } else {
                            rebuildSectorBytes(
                                sectorDim = sectorDim,
                                chunksPerSector = chunksPerSector,
                                sectorHeaderBytes = sectorHeaderBytes,
                                sId = sId,
                                sourceHeader = sourceHeader,
                                sourceRaf = sourceRaf,
                                backupRaf = backupRaf,
                                updates = sectorUpdates
                            )
                        }

                        if (sectorBytes == null) {
                            // Empty sector -> zero offset, zero allocation
                            continue
                        }

                        if (rafOut == null) {
                            rafOut = RandomAccessFile(tmpFile, "rw")
                            rafOut.setLength(0L)
                            rafOut.seek(recordsStartOffset)
                        }

                        rafOut.write(sectorBytes)
                        newSectorOffsets[sId] = currentOffset
                        newSectorLengths[sId] = sectorBytes.size
                        newSectorCrcs[sId] = TessellateRegionFormat.computeCrc32(sectorBytes)
                        currentOffset += sectorBytes.size.toLong()
                        allocatedSectorCount++
                    }

                    if (allocatedSectorCount == 0 || rafOut == null) {
                        // Entire region is empty: remove primary, backup, & temp so deleted chunks cannot resurrect
                        rafOut?.close()
                        if (tmpFile.exists()) tmpFile.delete()
                        if (primary.exists()) primary.delete()
                        if (backup.exists()) backup.delete()
                        return@synchronized true
                    }

                    val dataEndOffset = currentOffset
                    val channel: FileChannel = rafOut.channel

                    // Step 1: Sync all written sector records BEFORE writing header/index
                    testWriteStageHook?.invoke("BEFORE_RECORDS_SYNC", primary, tmpFile)
                    forceChannelSafe(channel)

                    // Step 2: Build and write index table + header (with CRC-32) at offset 0
                    val indexBytes = ByteArray(indexBytesLen)
                    val indexBb = ByteBuffer.wrap(indexBytes).order(ByteOrder.BIG_ENDIAN)
                    for (sId in 0 until sectorCount) {
                        indexBb.putLong(newSectorOffsets[sId])
                        indexBb.putInt(newSectorLengths[sId])
                        indexBb.putInt(newSectorCrcs[sId])
                    }

                    val headerBytes = ByteArray(TessellateRegionFormat.HEADER_SIZE_BYTES)
                    val headerBb = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN)
                    headerBb.putInt(TessellateRegionFormat.MAGIC)
                    headerBb.putShort(TessellateRegionFormat.VERSION.toShort())
                    headerBb.put(sectorDim.toByte())
                    headerBb.put(0.toByte()) // flags = 0 in v1
                    headerBb.putInt(sectorCount)
                    headerBb.putLong(TessellateRegionFormat.INDEX_OFFSET_V1)
                    headerBb.putLong(dataEndOffset)
                    val combinedCrc = TessellateRegionFormat.computeHeaderAndIndexCrc(headerBytes, indexBytes)
                    headerBb.putInt(combinedCrc)

                    rafOut.seek(0L)
                    rafOut.write(headerBytes)
                    rafOut.write(indexBytes)

                    // Step 3: Sync header & index BEFORE rotating .bak / renaming
                    testWriteStageHook?.invoke("BEFORE_INDEX_SYNC", primary, tmpFile)
                    forceChannelSafe(channel)
                    rafOut.close()
                    rafOut = null

                    // Step 4: Rotate previous valid primary to region-level .bak
                    if (primary.exists() && primary.isFile && readAndValidateHeader(primary) != null) {
                        testWriteStageHook?.invoke("BEFORE_BACKUP_ROTATE", primary, tmpFile)
                        writeBackupAtomically(primary, backup)
                    }

                    // Step 5: Atomic rename .trf.tmp -> .trf
                    testWriteStageHook?.invoke("BEFORE_FINAL_RENAME", primary, tmpFile)
                    if (!renameReplacing(tmpFile, primary)) {
                        throw IOException("Failed to rename ${tmpFile.name} to ${primary.name}")
                    }
                    writeSucceeded = true
                    true
                } finally {
                    rafOut?.close()
                }
            } catch (e: Exception) {
                LOGGER.log(Level.SEVERE, "Failed writing .trf region ${primary.name}", e)
                false
            } finally {
                sourceRaf?.close()
                backupRaf?.first?.close()
                if (!writeSucceeded && tmpFile.exists()) {
                    tmpFile.delete()
                }
            }
        }

    private fun rebuildSectorBytes(
        sectorDim: Int,
        chunksPerSector: Int,
        sectorHeaderBytes: Int,
        sId: Int,
        sourceHeader: ParsedHeader?,
        sourceRaf: RandomAccessFile?,
        backupRaf: Pair<RandomAccessFile, ParsedHeader>?,
        updates: Map<Int, TrfChunkWriteEntry>
    ): ByteArray? {
        // Load existing raw slot payloads from intact sector (or backup sector)
        val slotPayloads = arrayOfNulls<ByteArray>(chunksPerSector)
        val slotFlags = IntArray(chunksPerSector)

        val existingSectorBytes: ByteArray? = if (sourceHeader != null && sourceRaf != null) {
            val off = sourceHeader.sectorOffsets[sId]
            val len = sourceHeader.sectorLengths[sId]
            if (off != 0L && len >= sectorHeaderBytes) {
                readRawSector(sourceRaf, off, len, sourceHeader.sectorCrcs[sId])
                    ?: readFallbackSector(backupRaf, sId, sectorHeaderBytes)
            } else {
                null
            }
        } else {
            null
        }

        if (existingSectorBytes != null && existingSectorBytes.size >= sectorHeaderBytes) {
            val bb = ByteBuffer.wrap(existingSectorBytes).order(ByteOrder.BIG_ENDIAN)
            for (slot in 0 until chunksPerSector) {
                val relOff = bb.int
                val flagsAndLen = bb.int
                val flags = flagsAndLen and (TessellateRegionFormat.HAS_BLOCK_DATA_FLAG or TessellateRegionFormat.HAS_LOD_DATA_FLAG)
                val recLen = flagsAndLen and TessellateRegionFormat.LENGTH_MASK
                if (relOff >= sectorHeaderBytes &&
                    recLen > 0 &&
                    relOff + recLen <= existingSectorBytes.size &&
                    recLen <= TessellateRegionFormat.MAX_RECORD_BYTES
                ) {
                    slotPayloads[slot] = existingSectorBytes.copyOfRange(relOff, relOff + recLen)
                    slotFlags[slot] = flags
                }
            }
        }

        // Apply mutations for updated slots
        for ((slot, entry) in updates) {
            val blocks = entry.blocks
            if (blocks == null) {
                slotPayloads[slot] = null
                slotFlags[slot] = 0
            } else {
                val osmiumBytes = OsmiumCodec.encode(blocks)
                val sparseDataBytes = TessellateRegionFormat.encodeSparseBlockData(entry.blockData)
                val lodBytes = entry.lodData ?: TessellateRegionFormat.EMPTY_BYTES
                val hasData = sparseDataBytes.isNotEmpty()
                val hasLod = lodBytes.isNotEmpty()
                var flags = 0
                if (hasData) flags = flags or TessellateRegionFormat.HAS_BLOCK_DATA_FLAG
                if (hasLod) flags = flags or TessellateRegionFormat.HAS_LOD_DATA_FLAG
                if (!hasData && !hasLod) {
                    // Pure Osmium payload only — zero extra bytes!
                    slotPayloads[slot] = osmiumBytes
                    slotFlags[slot] = 0
                } else {
                    val headerLen = 4 + (if (hasLod) 4 else 0)
                    val combined = ByteArray(headerLen + osmiumBytes.size + sparseDataBytes.size + lodBytes.size)
                    val cbb = ByteBuffer.wrap(combined).order(ByteOrder.BIG_ENDIAN)
                    cbb.putInt(osmiumBytes.size)
                    if (hasLod) cbb.putInt(sparseDataBytes.size)
                    System.arraycopy(osmiumBytes, 0, combined, headerLen, osmiumBytes.size)
                    if (hasData) {
                        System.arraycopy(sparseDataBytes, 0, combined, headerLen + osmiumBytes.size, sparseDataBytes.size)
                    }
                    if (hasLod) {
                        System.arraycopy(lodBytes, 0, combined, headerLen + osmiumBytes.size + sparseDataBytes.size, lodBytes.size)
                    }
                    slotPayloads[slot] = combined
                    slotFlags[slot] = flags
                }
            }
        }

        // Compute total sector size; return null if every slot in this sector is empty
        var totalPayloadBytes = 0
        var occupied = 0
        for (slot in 0 until chunksPerSector) {
            val p = slotPayloads[slot]
            if (p != null) {
                totalPayloadBytes += p.size
                occupied++
            }
        }
        if (occupied == 0) return null

        val out = ByteArray(sectorHeaderBytes + totalPayloadBytes)
        val headerBb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        var cursor = sectorHeaderBytes
        for (slot in 0 until chunksPerSector) {
            val p = slotPayloads[slot]
            if (p == null) {
                headerBb.putInt(0)
                headerBb.putInt(0)
            } else {
                val flagsAndLen = (p.size and TessellateRegionFormat.LENGTH_MASK) or slotFlags[slot]
                headerBb.putInt(cursor)
                headerBb.putInt(flagsAndLen)
                System.arraycopy(p, 0, out, cursor, p.size)
                cursor += p.size
            }
        }
        return out
    }

    private fun readSlotFromValidatedFile(
        file: File,
        header: ParsedHeader,
        pos: ChunkPos,
        fromBackup: Boolean
    ): TrfReadOutcome {
        val sectorDim = header.sectorDim
        val sId = TessellateRegionFormat.sectorIdForChunk(pos, sectorDim)
        val slot = TessellateRegionFormat.slotIndexForChunk(pos, sectorDim)
        val sectorOffset = header.sectorOffsets[sId]
        val sectorLen = header.sectorLengths[sId]
        if (sectorOffset == 0L || sectorLen == 0) {
            return TrfReadOutcome.Missing
        }
        val sectorHeaderBytes = TessellateRegionFormat.sectorHeaderSizeBytes(sectorDim)
        val indexEnd = TessellateRegionFormat.INDEX_OFFSET_V1 +
            TessellateRegionFormat.indexTableSizeBytes(sectorDim).toLong()
        if (sectorOffset < indexEnd ||
            sectorLen < sectorHeaderBytes ||
            sectorLen > TessellateRegionFormat.MAX_SECTOR_BYTES ||
            sectorOffset + sectorLen.toLong() > header.dataEndOffset
        ) {
            return TrfReadOutcome.Corrupt("Sector $sId bounds invalid in ${file.name}", sectorId = sId)
        }

        val sectorBytes = try {
            RandomAccessFile(file, "r").use { raf ->
                readRawSector(raf, sectorOffset, sectorLen, header.sectorCrcs[sId])
            }
        } catch (e: Exception) {
            return TrfReadOutcome.Corrupt("Failed reading sector $sId in ${file.name}: ${e.message}", sectorId = sId)
        } ?: return TrfReadOutcome.Corrupt("Sector $sId CRC-32 mismatch in ${file.name}", sectorId = sId)

        val slotHeaderPos = slot * TessellateRegionFormat.SLOT_ENTRY_BYTES
        val bb = ByteBuffer.wrap(sectorBytes, slotHeaderPos, TessellateRegionFormat.SLOT_ENTRY_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
        val relOff = bb.int
        val flagsAndLen = bb.int
        val hasBlockData = (flagsAndLen and TessellateRegionFormat.HAS_BLOCK_DATA_FLAG) != 0
        val hasLodData = (flagsAndLen and TessellateRegionFormat.HAS_LOD_DATA_FLAG) != 0
        val recordLen = flagsAndLen and TessellateRegionFormat.LENGTH_MASK
        if (relOff == 0 && recordLen == 0) {
            return TrfReadOutcome.Missing
        }
        if (relOff < sectorHeaderBytes ||
            recordLen <= 0 ||
            recordLen > TessellateRegionFormat.MAX_RECORD_BYTES ||
            relOff.toLong() + recordLen.toLong() > sectorBytes.size.toLong()
        ) {
            return TrfReadOutcome.Corrupt("Slot $slot bounds invalid in sector $sId of ${file.name}", sectorId = sId)
        }

        val osmiumBytes: ByteArray
        val blockData: Map<Int, Map<String, TypedValue>>
        val lodBytes: ByteArray?
        if (!hasBlockData && !hasLodData) {
            osmiumBytes = sectorBytes.copyOfRange(relOff, relOff + recordLen)
            blockData = emptyMap()
            lodBytes = null
        } else {
            val headerLen = 4 + (if (hasLodData) 4 else 0)
            if (recordLen < headerLen) {
                return TrfReadOutcome.Corrupt("Truncated section header in sector $sId", sectorId = sId)
            }
            val rbb = ByteBuffer.wrap(sectorBytes, relOff, headerLen).order(ByteOrder.BIG_ENDIAN)
            val blockLen = rbb.int
            val dataLen = if (hasLodData) rbb.int else (recordLen - headerLen - blockLen)
            if (blockLen <= 0 || dataLen < 0 || headerLen.toLong() + blockLen.toLong() + dataLen.toLong() > recordLen.toLong()) {
                return TrfReadOutcome.Corrupt("Invalid section payload lengths in sector $sId", sectorId = sId)
            }
            val osmiumOff = relOff + headerLen
            osmiumBytes = sectorBytes.copyOfRange(osmiumOff, osmiumOff + blockLen)
            val dataOffset = osmiumOff + blockLen
            blockData = if (hasBlockData && dataLen > 0) {
                TessellateRegionFormat.decodeSparseBlockData(sectorBytes, dataOffset, dataLen)
                    ?: return TrfReadOutcome.Corrupt("Corrupt sparse block data in sector $sId", sectorId = sId)
            } else {
                emptyMap()
            }
            val lodOffset = dataOffset + dataLen
            val lodLen = recordLen - (headerLen + blockLen + dataLen)
            lodBytes = if (hasLodData && lodLen > 0) {
                sectorBytes.copyOfRange(lodOffset, lodOffset + lodLen)
            } else {
                null
            }
        }

        val decodedBlocks = OsmiumCodec.decode(osmiumBytes)
            ?: return TrfReadOutcome.Corrupt("Osmium decompression failed in sector $sId", sectorId = sId)
        if (decodedBlocks.size != Chunk.VOLUME) {
            return TrfReadOutcome.Corrupt("Unexpected chunk volume ${decodedBlocks.size} in sector $sId", sectorId = sId)
        }
        return TrfReadOutcome.Valid(TrfChunkRecord(decodedBlocks, blockData, lodBytes), recoveredFromBackup = fromBackup)
    }

    private fun readRawSector(raf: RandomAccessFile, offset: Long, length: Int, expectedCrc: Int): ByteArray? {
        if (length <= 0 || length > TessellateRegionFormat.MAX_SECTOR_BYTES) return null
        val buf = ByteArray(length)
        raf.seek(offset)
        raf.readFully(buf)
        val actualCrc = TessellateRegionFormat.computeCrc32(buf)
        return if (actualCrc == expectedCrc) buf else null
    }

    private fun readFallbackSector(
        backupRaf: Pair<RandomAccessFile, ParsedHeader>?,
        sId: Int,
        sectorHeaderBytes: Int
    ): ByteArray? {
        val (raf, bh) = backupRaf ?: return null
        if (sId !in 0 until bh.sectorCount) return null
        val off = bh.sectorOffsets[sId]
        val len = bh.sectorLengths[sId]
        if (off == 0L || len < sectorHeaderBytes) return null
        return try {
            readRawSector(raf, off, len, bh.sectorCrcs[sId])
        } catch (_: Exception) {
            null
        }
    }

    data class ParsedHeader(
        val version: Int,
        val sectorDim: Int,
        val flags: Int,
        val sectorCount: Int,
        val indexOffset: Long,
        val dataEndOffset: Long,
        val headerAndIndexCrc32: Int,
        val sectorOffsets: LongArray,
        val sectorLengths: IntArray,
        val sectorCrcs: IntArray
    ) {
        fun countAllocatedSectors(): Int {
            var count = 0
            for (i in 0 until sectorCount) {
                if (sectorOffsets[i] != 0L && sectorLengths[i] > 0) count++
            }
            return count
        }
    }

    private fun readAndValidateHeader(file: File): ParsedHeader? {
        return try {
            val fileLen = file.length()
            if (fileLen < TessellateRegionFormat.HEADER_SIZE_BYTES.toLong()) return null
            RandomAccessFile(file, "r").use { raf ->
                val headerBytes = ByteArray(TessellateRegionFormat.HEADER_SIZE_BYTES)
                raf.readFully(headerBytes)
                val hb = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN)
                val magic = hb.int
                if (magic != TessellateRegionFormat.MAGIC) return null
                val version = hb.short.toInt() and 0xFFFF
                if (version != TessellateRegionFormat.VERSION) return null
                val sectorDim = hb.get().toInt() and 0xFF
                if (!TessellateRegionFormat.isValidSectorDim(sectorDim)) return null
                val flags = hb.get().toInt() and 0xFF
                if (flags != 0) return null
                val expectedSectorCount = TessellateRegionFormat.sectorCount(sectorDim)
                val sectorCount = hb.int
                if (sectorCount != expectedSectorCount) return null
                val indexOffset = hb.long
                if (indexOffset < TessellateRegionFormat.HEADER_SIZE_BYTES.toLong() || (indexOffset and 7L) != 0L) {
                    return null
                }
                val dataEndOffset = hb.long
                val storedCrc = hb.int
                val indexLen = expectedSectorCount * TessellateRegionFormat.INDEX_ENTRY_BYTES
                val indexEnd = indexOffset + indexLen.toLong()
                if (dataEndOffset < indexEnd || dataEndOffset > fileLen) return null

                val indexBytes = ByteArray(indexLen)
                raf.seek(indexOffset)
                raf.readFully(indexBytes)
                val actualCrc = TessellateRegionFormat.computeHeaderAndIndexCrc(headerBytes, indexBytes)
                if (actualCrc != storedCrc) return null

                val offsets = LongArray(sectorCount)
                val lengths = IntArray(sectorCount)
                val crcs = IntArray(sectorCount)
                val ib = ByteBuffer.wrap(indexBytes).order(ByteOrder.BIG_ENDIAN)
                for (i in 0 until sectorCount) {
                    offsets[i] = ib.long
                    lengths[i] = ib.int
                    crcs[i] = ib.int
                }
                ParsedHeader(
                    version = version,
                    sectorDim = sectorDim,
                    flags = flags,
                    sectorCount = sectorCount,
                    indexOffset = indexOffset,
                    dataEndOffset = dataEndOffset,
                    headerAndIndexCrc32 = storedCrc,
                    sectorOffsets = offsets,
                    sectorLengths = lengths,
                    sectorCrcs = crcs
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun writeBackupAtomically(primary: File, backup: File) {
        val bakTmp = File(regionsDir, "${backup.name}${TessellateRegionFormat.TEMP_SUFFIX}")
        try {
            FileOutputStream(bakTmp).use { fos ->
                primary.inputStream().use { ins -> ins.copyTo(fos) }
                fos.flush()
                try {
                    fos.fd.sync()
                } catch (_: SyncFailedException) {
                    // Best-effort sync on virtual/test filesystems
                }
            }
            renameReplacing(bakTmp, backup)
        } catch (e: Exception) {
            LOGGER.log(Level.WARNING, "Failed rotating backup ${backup.name}", e)
            if (bakTmp.exists()) bakTmp.delete()
        }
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

    private fun quarantineFile(file: File) {
        try {
            val corrupt = File(file.parentFile, "${file.name}${TessellateRegionFormat.CORRUPT_SUFFIX}")
            if (corrupt.exists()) corrupt.delete()
            if (!file.renameTo(corrupt)) {
                file.copyTo(corrupt, overwrite = true)
                file.delete()
            }
        } catch (e: Exception) {
            LOGGER.log(Level.WARNING, "Failed quarantining corrupt region ${file.name}", e)
        }
    }

    private fun forceChannelSafe(channel: FileChannel) {
        try {
            channel.force(true)
        } catch (_: SyncFailedException) {
            // Best-effort on virtual/test filesystems
        }
    }

    companion object {
        private val LOGGER: Logger = Logger.getLogger(TrfRegionStore::class.java.name)
    }
}
