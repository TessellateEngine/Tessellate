package com.nitrous.tessellate

import com.nitrous.tessellate.entity.ItemDropEntity
import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.player.Player
import com.nitrous.tessellate.save.OsmiumCodec
import com.nitrous.tessellate.save.RegionPos
import com.nitrous.tessellate.save.TessellateRegionFormat
import com.nitrous.tessellate.save.TrfChunkWriteEntry
import com.nitrous.tessellate.save.TrfMigrationDetector
import com.nitrous.tessellate.save.TrfMigrationRequiredException
import com.nitrous.tessellate.save.TrfReadOutcome
import com.nitrous.tessellate.save.TrfRegionStore
import com.nitrous.tessellate.world.BlockRegistry
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkPos
import com.nitrous.tessellate.world.GameMode
import com.nitrous.tessellate.world.TypedValue
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldSession
import com.nitrous.tessellate.world.WorldType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class Tdd0355aTrfAndBuildHeightTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    companion object {
        @JvmStatic
        @BeforeClass
        fun initBlocks() {
            // Touch BlockRegistry so static defaults register automatically
            BlockRegistry.STONE
        }
    }

    private fun makeChunkBytes(seed: Int, layered: Boolean = true): ByteArray {
        val blocks = ByteArray(Chunk.VOLUME)
        val stoneId = BlockType.STONE.id
        val dirtId = BlockType.DIRT.id
        val airId = BlockType.AIR.id
        if (layered) {
            // Realistic terrain-like chunk: solid bottom, mixed strata, air top
            for (y in 0 until Chunk.SIZE) {
                for (z in 0 until Chunk.SIZE) {
                    for (x in 0 until Chunk.SIZE) {
                        val idx = (y shl 8) or (z shl 4) or x
                        blocks[idx] = when {
                            y < 6 -> stoneId
                            y < 10 -> if ((x + z + y + seed) and 3 == 0) dirtId else stoneId
                            y == 10 && ((x * 7 + z * 13 + seed) and 1 == 0) -> dirtId
                            else -> airId
                        }
                    }
                }
            }
        } else {
            val fill = if (seed % 2 == 0) stoneId else dirtId
            blocks.fill(fill)
            blocks[abs(seed) % Chunk.VOLUME] = airId
        }
        return blocks
    }

    @Test
    fun `region create read update delete cleans up primary and backup when empty`() {
        val regionsDir = tempFolder.newFolder("regions_crud")
        val store = TrfRegionStore(regionsDir)
        val pos = ChunkPos(3L, -5L, 7L)
        val rp = RegionPos.fromChunkPos(pos)
        assertEquals(RegionPos(0L, -1L, 0L), rp)

        val blocksV1 = makeChunkBytes(1)
        assertTrue(store.writeChunk(pos, blocksV1))
        assertTrue(store.hasRegionFile(rp))

        val r1 = store.readChunk(pos)
        assertTrue(r1 is TrfReadOutcome.Valid)
        assertArrayEquals(blocksV1, (r1 as TrfReadOutcome.Valid).record.blocks)
        assertTrue(r1.record.blockData.isEmpty())
        assertFalse(r1.recoveredFromBackup)

        // Update creates .bak
        val blocksV2 = makeChunkBytes(2)
        assertTrue(store.writeChunk(pos, blocksV2))
        assertTrue(store.backupFileFor(rp).exists())
        val r2 = store.readChunk(pos) as TrfReadOutcome.Valid
        assertArrayEquals(blocksV2, r2.record.blocks)

        // Delete last chunk removes primary, backup, and temp (no resurrection from .bak!)
        assertTrue(store.deleteChunk(pos))
        assertFalse(store.regionFileFor(rp).exists())
        assertFalse(store.backupFileFor(rp).exists())
        assertTrue(store.readChunk(pos) is TrfReadOutcome.Missing)
    }

    @Test
    fun `header and index layout match explicit big-endian 8-byte aligned v1 spec`() {
        val regionsDir = tempFolder.newFolder("regions_header")
        val store = TrfRegionStore(regionsDir, defaultSectorDim = TessellateRegionFormat.SECTOR_DIM_2)
        val pos = ChunkPos(-17L, -8L, 16L)
        val rp = RegionPos.fromChunkPos(pos)
        assertEquals(RegionPos(-2L, -1L, 1L), rp)

        assertTrue(store.writeChunk(pos, makeChunkBytes(42)))
        val file = store.regionFileFor(rp)
        val raw = file.readBytes()
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)

        assertEquals(TessellateRegionFormat.MAGIC, bb.int)
        assertEquals(TessellateRegionFormat.VERSION, bb.short.toInt() and 0xFFFF)
        assertEquals(TessellateRegionFormat.SECTOR_DIM_2, bb.get().toInt() and 0xFF)
        assertEquals(0, bb.get().toInt() and 0xFF)
        assertEquals(512, bb.int)
        val indexOffset = bb.long
        assertEquals(32L, indexOffset)
        assertEquals(0L, indexOffset and 7L)
        val dataEndOffset = bb.long
        assertEquals(file.length(), dataEndOffset)
        val storedCrc = bb.int
        val indexBytes = raw.copyOfRange(32, 32 + 512 * 16)
        assertEquals(TessellateRegionFormat.computeHeaderAndIndexCrc(raw, indexBytes), storedCrc)
    }

    @Test
    fun `sector metadata round trips across positive and negative coordinates`() {
        val regionsDir = tempFolder.newFolder("regions_neg_pos")
        val store = TrfRegionStore(regionsDir)
        val positions = listOf(
            ChunkPos(-16L, -8L, -16L),
            ChunkPos(-1L, -1L, -1L),
            ChunkPos(0L, 0L, 0L),
            ChunkPos(15L, 15L, 15L),
            ChunkPos(0L, 31L, 0L),
            ChunkPos(-33L, -8L, 48L)
        )
        val expected = HashMap<ChunkPos, ByteArray>()
        val entries = positions.mapIndexed { idx, p ->
            val b = makeChunkBytes(idx + 10)
            expected[p] = b
            TrfChunkWriteEntry(p, b)
        }
        assertTrue(store.writeChunks(entries))
        for ((p, b) in expected) {
            val out = store.readChunk(p)
            assertTrue("Missing chunk $p", out is TrfReadOutcome.Valid)
            assertArrayEquals(b, (out as TrfReadOutcome.Valid).record.blocks)
        }
    }

    @Test
    fun `sparse block data folded only when non-empty and adds zero bytes otherwise`() {
        val regionsDir = tempFolder.newFolder("regions_sparse")
        val store = TrfRegionStore(regionsDir)
        val posPlain = ChunkPos(0L, 0L, 0L)
        val posWithData = ChunkPos(0L, 0L, 1L) // same 2x2x2 sector
        val blocks = makeChunkBytes(7)
        val expectedOsmiumLen = OsmiumCodec.encode(blocks).size

        // Plain chunk: pure Osmium payload only, HAS_BLOCK_DATA_FLAG == 0
        assertTrue(store.writeChunk(posPlain, blocks, emptyMap()))
        val file = store.regionFileFor(RegionPos.fromChunkPos(posPlain))
        val header = store.readRegionHeader(RegionPos.fromChunkPos(posPlain))!!
        val sId = TessellateRegionFormat.sectorIdForChunk(posPlain, header.sectorDim)
        val slotPlain = TessellateRegionFormat.slotIndexForChunk(posPlain, header.sectorDim)
        val sectorHeaderBytes = TessellateRegionFormat.sectorHeaderSizeBytes(header.sectorDim)

        RandomAccessFile(file, "r").use { raf ->
            raf.seek(header.sectorOffsets[sId] + slotPlain * 8L)
            val relOff = raf.readInt()
            val flagsAndLen = raf.readInt()
            assertEquals(0, flagsAndLen and TessellateRegionFormat.HAS_BLOCK_DATA_FLAG)
            assertEquals(expectedOsmiumLen, flagsAndLen and TessellateRegionFormat.LENGTH_MASK)
            assertEquals(sectorHeaderBytes, relOff)
        }

        // Write second chunk with sparse block data
        val blockData: Map<Int, Map<String, TypedValue>> = mapOf(
            12 to mapOf(
                "powered" to TypedValue.BooleanValue(true),
                "label" to TypedValue.StringValue("hi bestie"),
                "count" to TypedValue.IntValue(42)
            )
        )
        assertTrue(store.writeChunk(posWithData, blocks, blockData))

        val plainRead = store.readChunk(posPlain) as TrfReadOutcome.Valid
        assertTrue(plainRead.record.blockData.isEmpty())
        val dataRead = store.readChunk(posWithData) as TrfReadOutcome.Valid
        assertArrayEquals(blocks, dataRead.record.blocks)
        assertEquals(blockData, dataRead.record.blockData)

        val h2 = store.readRegionHeader(RegionPos.fromChunkPos(posWithData))!!
        val slotData = TessellateRegionFormat.slotIndexForChunk(posWithData, h2.sectorDim)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(h2.sectorOffsets[sId] + slotData * 8L)
            raf.readInt()
            val flagsAndLen = raf.readInt()
            assertTrue((flagsAndLen and TessellateRegionFormat.HAS_BLOCK_DATA_FLAG) != 0)
            assertTrue((flagsAndLen and TessellateRegionFormat.LENGTH_MASK) > expectedOsmiumLen + 4)
        }
    }

    @Test
    fun `atomic write stages execute in order and rotate bak`() {
        val regionsDir = tempFolder.newFolder("regions_atomic")
        val store = TrfRegionStore(regionsDir)
        val pos = ChunkPos(1L, 2L, 3L)
        val rp = RegionPos.fromChunkPos(pos)
        val stages = mutableListOf<String>()

        store.testWriteStageHook = { stage, _, _ -> stages.add(stage) }
        assertTrue(store.writeChunk(pos, makeChunkBytes(1)))
        assertEquals(
            listOf("BEFORE_RECORDS_SYNC", "BEFORE_INDEX_SYNC", "BEFORE_FINAL_RENAME"),
            stages
        )
        assertFalse(store.backupFileFor(rp).exists())

        stages.clear()
        assertTrue(store.writeChunk(pos, makeChunkBytes(2)))
        assertEquals(
            listOf("BEFORE_RECORDS_SYNC", "BEFORE_INDEX_SYNC", "BEFORE_BACKUP_ROTATE", "BEFORE_FINAL_RENAME"),
            stages
        )
        assertTrue(store.backupFileFor(rp).exists())
        store.testWriteStageHook = null
    }

    @Test
    fun `empty slots have zero allocation`() {
        val regionsDir = tempFolder.newFolder("regions_empty_slots")
        val store = TrfRegionStore(regionsDir, defaultSectorDim = TessellateRegionFormat.SECTOR_DIM_2)
        val rp = RegionPos(0L, 0L, 0L)

        // Write 100 chunks spread across 100 distinct 2x2x2 sectors out of 512
        val entries = ArrayList<TrfChunkWriteEntry>(100)
        var written = 0
        for (y in 0 until 16 step 2) {
            for (z in 0 until 16 step 2) {
                for (x in 0 until 16 step 2) {
                    if (written >= 100) break
                    entries.add(TrfChunkWriteEntry(ChunkPos(x.toLong(), y.toLong(), z.toLong()), makeChunkBytes(written)))
                    written++
                }
                if (written >= 100) break
            }
            if (written >= 100) break
        }
        assertTrue(store.writeChunks(entries))
        assertEquals(100, store.countOccupiedChunks(rp))
        assertEquals(100, store.countAllocatedSectors(rp))

        val header = store.readRegionHeader(rp)!!
        var zeroOffsetSectors = 0
        for (i in 0 until header.sectorCount) {
            if (header.sectorOffsets[i] == 0L) {
                assertEquals(0, header.sectorLengths[i])
                zeroOffsetSectors++
            }
        }
        assertEquals(512 - 100, zeroOffsetSectors)
    }

    @Test
    fun `build height 40 chunk layers span ry -1 0 1 with zero partial chunks`() {
        assertEquals(-128, World.WORLD_MIN_Y)
        assertEquals(512, World.WORLD_MAX_Y_EXCLUSIVE)
        assertEquals(511, World.WORLD_MAX_PLACEABLE_Y)
        assertEquals(640, World.WORLD_HEIGHT_BLOCKS)
        assertEquals(-8, World.WORLD_MIN_CHUNK_Y)
        assertEquals(31, World.WORLD_MAX_CHUNK_Y)
        assertEquals(40, World.WORLD_CHUNK_LAYERS)
        assertEquals(-129.0, World.VOID_DAMAGE_Y, 0.0)
        assertEquals(-131.0, World.VOID_TELEPORT_Y, 0.0)
        assertEquals(0, World.WORLD_HEIGHT_BLOCKS % Chunk.SIZE)

        // Verify exact 40-layer mapping across 3 vertical regions (-1, 0, 1)
        val regionLayers = HashMap<Long, MutableSet<Int>>()
        for (cy in World.WORLD_MIN_CHUNK_Y..World.WORLD_MAX_CHUNK_Y) {
            val pos = ChunkPos(0L, cy.toLong(), 0L)
            val rp = RegionPos.fromChunkPos(pos)
            regionLayers.getOrPut(rp.y) { mutableSetOf() }.add(TessellateRegionFormat.localCoord(pos.y))
        }
        assertEquals(setOf(-1L, 0L, 1L), regionLayers.keys)
        assertEquals((8..15).toSet(), regionLayers[-1L])
        assertEquals((0..15).toSet(), regionLayers[0L])
        assertEquals((0..15).toSet(), regionLayers[1L])

        // Store the 40 layers in a real TrfRegionStore and verify ry=-1 ly=0..7 remain empty/unallocated
        val regionsDir = tempFolder.newFolder("regions_40_layers")
        val store = TrfRegionStore(regionsDir)
        val entries = (World.WORLD_MIN_CHUNK_Y..World.WORLD_MAX_CHUNK_Y).map { cy ->
            TrfChunkWriteEntry(ChunkPos(0L, cy.toLong(), 0L), makeChunkBytes(cy + 100))
        }
        assertTrue(store.writeChunks(entries))
        assertEquals(40, store.countOccupiedChunks(RegionPos(0L, -1L, 0L)) +
            store.countOccupiedChunks(RegionPos(0L, 0L, 0L)) +
            store.countOccupiedChunks(RegionPos(0L, 1L, 0L)))
        assertEquals(8, store.countOccupiedChunks(RegionPos(0L, -1L, 0L)))
        assertEquals(16, store.countOccupiedChunks(RegionPos(0L, 0L, 0L)))
        assertEquals(16, store.countOccupiedChunks(RegionPos(0L, 1L, 0L)))
        // Empty bottom half of ry=-1 stays unallocated
        assertTrue(store.readChunk(ChunkPos(0L, -9L, 0L)) is TrfReadOutcome.Missing)

        // Verify world placement below Y0 up to 511 and rejection outside -128..511
        val world = World(
            session = WorldSession(
                name = "Tall",
                gamemode = GameMode.SURVIVAL,
                worldType = WorldType.FLAT,
                seed = 1234L
            ),
            deferTerrainGeneration = true
        )
        try {
            assertEquals(-128, world.minY)
            assertEquals(511, world.maxPlaceableY)
            assertEquals(512, world.maxYExclusive)
            assertEquals(40, world.chunksY)

            // Ensure chunks exist at -8, -1, 0, 31
            world.insertPreparedSpawnChunk(Chunk(0L, -8L, 0L))
            world.insertPreparedSpawnChunk(Chunk(0L, -1L, 0L))
            world.insertPreparedSpawnChunk(Chunk(0L, 0L, 0L))
            world.insertPreparedSpawnChunk(Chunk(0L, 31L, 0L))

            assertTrue(world.setBlock(0L, -128L, 0L, BlockType.STONE))
            assertTrue(world.setBlock(0L, -1L, 0L, BlockType.DIRT))
            assertTrue(world.setBlock(0L, 0L, 0L, BlockType.GRASS))
            assertTrue(world.setBlock(0L, 511L, 0L, BlockType.STONE))
            assertEquals(BlockType.STONE, world.getBlock(0L, -128L, 0L))
            assertEquals(BlockType.DIRT, world.getBlock(0L, -1L, 0L))
            assertEquals(BlockType.GRASS, world.getBlock(0L, 0L, 0L))
            assertEquals(BlockType.STONE, world.getBlock(0L, 511L, 0L))

            assertFalse(world.setBlock(0L, -129L, 0L, BlockType.STONE))
            assertFalse(world.setBlock(0L, 512L, 0L, BlockType.STONE))

            // Void damage starts at -129.0, teleport triggers at -131.0
            val player = Player(posX = 0.5, posY = -128.5, posZ = 0.5)
            player.isFlying = true
            var voidDmgCalls = 0
            player.onVoidDamage = { voidDmgCalls++ }
            player.update(0.05f, world, 0f, 0f, crouchInput = false, jumpInput = false)
            assertFalse(player.isInVoidDamageZone)
            assertEquals(0, voidDmgCalls)

            player.posY = -129.0
            player.update(0.05f, world, 0f, 0f, crouchInput = false, jumpInput = false)
            assertTrue(player.isInVoidDamageZone)
            assertEquals(1, voidDmgCalls)

            player.posX = 0.5
            player.posZ = 0.5
            player.posY = -131.0
            player.update(0.05f, world, 0f, 0f, crouchInput = false, jumpInput = false)
            assertTrue("Expected teleport back above surface, got ${player.posY}", player.posY > 0.0)
            assertFalse(player.isInVoidDamageZone)

            // ItemDropEntity stays alive at -120 and despawns below -131
            val itemSafe = ItemDropEntity(position = Vec3(0.5, -120.0, 0.5))
            itemSafe.tick(world, 0.016f)
            assertFalse(itemSafe.isRemoved)

            val itemVoid = ItemDropEntity(position = Vec3(0.5, -131.5, 0.5))
            itemVoid.tick(world, 0.016f)
            assertTrue(itemVoid.isRemoved)
        } finally {
            world.destroy()
        }
    }

    @Test
    fun `large region 4096 chunks full round trip`() {
        val regionsDir = tempFolder.newFolder("regions_4096")
        val store = TrfRegionStore(regionsDir)
        val rp = RegionPos(0L, 0L, 0L)
        val entries = ArrayList<TrfChunkWriteEntry>(TessellateRegionFormat.CHUNKS_PER_REGION)
        val sampleExpected = HashMap<ChunkPos, ByteArray>()

        for (cy in 0 until 16) {
            for (cz in 0 until 16) {
                for (cx in 0 until 16) {
                    val pos = ChunkPos(cx.toLong(), cy.toLong(), cz.toLong())
                    val idx = (cy shl 8) or (cz shl 4) or cx
                    val blocks = makeChunkBytes(idx)
                    entries.add(TrfChunkWriteEntry(pos, blocks))
                    if (idx % 128 == 0 || idx == 4095) {
                        sampleExpected[pos] = blocks
                    }
                }
            }
        }
        assertEquals(4096, entries.size)
        assertTrue(store.writeChunks(entries))
        assertEquals(4096, store.countOccupiedChunks(rp))
        assertEquals(TessellateRegionFormat.sectorCount(store.defaultSectorDim), store.countAllocatedSectors(rp))

        for ((pos, expected) in sampleExpected) {
            val out = store.readChunk(pos)
            assertTrue("Missing chunk $pos", out is TrfReadOutcome.Valid)
            assertArrayEquals(expected, (out as TrfReadOutcome.Valid).record.blocks)
        }
    }

    @Test
    fun `corruption falls back to bak for both sector-localized and header corruption`() {
        val regionsDir = tempFolder.newFolder("regions_corrupt")
        val store = TrfRegionStore(regionsDir, defaultSectorDim = TessellateRegionFormat.SECTOR_DIM_2)
        val posA = ChunkPos(0L, 0L, 0L) // sector 0
        val posB = ChunkPos(4L, 0L, 0L) // distinct sector
        val rp = RegionPos(0L, 0L, 0L)

        val blocksA = makeChunkBytes(1)
        val blocksB = makeChunkBytes(2)
        assertTrue(store.writeChunks(listOf(TrfChunkWriteEntry(posA, blocksA), TrfChunkWriteEntry(posB, blocksB))))
        // Second write creates valid .bak containing blocksA & blocksB
        val blocksA2 = makeChunkBytes(3)
        assertTrue(store.writeChunk(posA, blocksA2))

        val primary = store.regionFileFor(rp)
        val header = store.readRegionHeader(rp)!!
        val sIdA = TessellateRegionFormat.sectorIdForChunk(posA, header.sectorDim)
        val offA = header.sectorOffsets[sIdA]

        // 1. Flip a byte inside sector A ONLY: sector B remains intact (non-backup!), sector A recovers from .bak
        RandomAccessFile(primary, "rw").use { raf ->
            raf.seek(offA + 20L)
            val b = raf.readUnsignedByte()
            raf.seek(offA + 20L)
            raf.writeByte(b xor 0xFF)
        }
        val readB = store.readChunk(posB) as TrfReadOutcome.Valid
        assertFalse("Sibling sector B should NOT need backup fallback", readB.recoveredFromBackup)
        assertArrayEquals(blocksB, readB.record.blocks)

        val readA = store.readChunk(posA) as TrfReadOutcome.Valid
        assertTrue("Corrupted sector A should recover from .bak", readA.recoveredFromBackup)
        assertArrayEquals(blocksA, readA.record.blocks)

        // 2. Corrupt primary header magic -> full .bak fallback + quarantine
        RandomAccessFile(primary, "rw").use { raf ->
            raf.seek(0L)
            raf.writeInt(0xDEADBEEF.toInt())
        }
        val readAfterHeaderCorrupt = store.readChunk(posA, quarantineOnPrimaryHeaderCorrupt = true) as TrfReadOutcome.Valid
        assertTrue(readAfterHeaderCorrupt.recoveredFromBackup)
        assertArrayEquals(blocksA, readAfterHeaderCorrupt.record.blocks)
        assertTrue(File(regionsDir, "${primary.name}${TessellateRegionFormat.CORRUPT_SUFFIX}").exists())
        assertFalse(primary.exists())
    }

    @Test
    fun `pre-trf save detection reports exact dialog text without TDD numbers and leaves files untouched`() {
        val worldDir = tempFolder.newFolder("legacy_world")
        val chunksDir = File(worldDir, "chunks").apply { mkdirs() }
        val mastersDir = File(chunksDir, "masters").apply { mkdirs() }
        val legacyBin = File(chunksDir, "c_0_0_0.bin").apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5)) }
        val legacyData = File(chunksDir, "c_0_0_0.data").apply { writeText("{\"0\":{}}") }
        val legacyMaster = File(mastersDir, "m_0_0_0.bin").apply { writeBytes(byteArrayOf(9, 8, 7)) }

        val origBinBytes = legacyBin.readBytes()
        val origDataBytes = legacyData.readBytes()
        val origMasterBytes = legacyMaster.readBytes()

        assertTrue(TrfMigrationDetector.isPreTrfSaveDirectory(worldDir))

        val ex = TrfMigrationRequiredException()
        assertEquals("Trf migration", ex.dialogTitle)
        assertEquals(
            "lmao bro why are you playing basically unplayable game rn, go make a new world or get me to somehow migrate it",
            ex.dialogMessage
        )
        assertFalse(ex.dialogTitle.contains("TDD", ignoreCase = true))
        assertFalse(ex.dialogMessage.contains("TDD", ignoreCase = true))
        assertFalse(ex.dialogMessage.contains("035", ignoreCase = true))

        // Verify zero mutations
        assertArrayEquals(origBinBytes, legacyBin.readBytes())
        assertArrayEquals(origDataBytes, legacyData.readBytes())
        assertArrayEquals(origMasterBytes, legacyMaster.readBytes())
        assertFalse(File(worldDir, "regions").exists())

        // Aux/temp files alone should NOT falsely trigger legacy detection
        val cleanWorld = tempFolder.newFolder("clean_world")
        val cleanChunks = File(cleanWorld, "chunks").apply { mkdirs() }
        File(cleanChunks, "c_0_0_0.bin.bak").writeBytes(byteArrayOf(1))
        File(cleanChunks, "c_0_0_0.bin.tmp").writeBytes(byteArrayOf(2))
        assertFalse(TrfMigrationDetector.isPreTrfSaveDirectory(cleanWorld))
    }

    @Test
    fun `benchmark sector size 2x2x2 vs 4x4x4`() {
        val scenarios = listOf(
            "sparse_100" to 100,
            "partialY_1024" to 1024,
            "full_4096" to 4096
        )
        val report = StringBuilder()
        report.appendLine("=== TRF SECTOR BENCHMARK (2^3 vs 4^3) ===")

        for ((label, count) in scenarios) {
            for (sectorDim in listOf(TessellateRegionFormat.SECTOR_DIM_2, TessellateRegionFormat.SECTOR_DIM_4)) {
                val dir = tempFolder.newFolder("bench_${label}_${sectorDim}")
                val store = TrfRegionStore(dir, defaultSectorDim = sectorDim)
                val entries = ArrayList<TrfChunkWriteEntry>(count)
                val samplePos = ArrayList<ChunkPos>(count)

                when (label) {
                    "sparse_100" -> {
                        var added = 0
                        for (y in 0 until 16 step 2) {
                            for (z in 0 until 16 step 2) {
                                for (x in 0 until 16 step 2) {
                                    if (added >= count) break
                                    val p = ChunkPos(x.toLong(), y.toLong(), z.toLong())
                                    entries.add(TrfChunkWriteEntry(p, makeChunkBytes(added)))
                                    samplePos.add(p)
                                    added++
                                }
                                if (added >= count) break
                            }
                            if (added >= count) break
                        }
                    }
                    "partialY_1024" -> {
                        var added = 0
                        for (y in 0 until 4) {
                            for (z in 0 until 16) {
                                for (x in 0 until 16) {
                                    val p = ChunkPos(x.toLong(), y.toLong(), z.toLong())
                                    entries.add(TrfChunkWriteEntry(p, makeChunkBytes(added)))
                                    samplePos.add(p)
                                    added++
                                }
                            }
                        }
                    }
                    else -> {
                        var added = 0
                        for (y in 0 until 16) {
                            for (z in 0 until 16) {
                                for (x in 0 until 16) {
                                    val p = ChunkPos(x.toLong(), y.toLong(), z.toLong())
                                    entries.add(TrfChunkWriteEntry(p, makeChunkBytes(added)))
                                    samplePos.add(p)
                                    added++
                                }
                            }
                        }
                    }
                }

                val tWriteStart = System.nanoTime()
                assertTrue(store.writeChunks(entries))
                val bulkWriteMs = (System.nanoTime() - tWriteStart) / 1_000_000.0

                val rp = RegionPos(0L, 0L, 0L)
                val fileBytes = store.regionFileFor(rp).length()
                val header = store.readRegionHeader(rp)!!
                val indexBytes = TessellateRegionFormat.indexTableSizeBytes(sectorDim)
                val allocatedSectors = header.countAllocatedSectors()
                val totalSectors = TessellateRegionFormat.sectorCount(sectorDim)
                val sectorHeaderOverhead = allocatedSectors * TessellateRegionFormat.sectorHeaderSizeBytes(sectorDim)
                val blastRadiusChunks = TessellateRegionFormat.chunksPerSector(sectorDim)

                // Random access read (deterministic stride)
                val readCount = minOf(64, samplePos.size)
                val tReadStart = System.nanoTime()
                for (i in 0 until readCount) {
                    val idx = (i * 37) % samplePos.size
                    val r = store.readChunk(samplePos[idx])
                    assertTrue(r is TrfReadOutcome.Valid)
                }
                val readUsPerChunk = (System.nanoTime() - tReadStart) / 1000.0 / readCount

                // Single-chunk rewrite latency (measures write amplification per sector)
                val rewriteCount = 8
                val tRewriteStart = System.nanoTime()
                for (i in 0 until rewriteCount) {
                    val idx = (i * 19) % samplePos.size
                    assertTrue(store.writeChunk(samplePos[idx], makeChunkBytes(9000 + i)))
                }
                val rewriteMsPerChunk = (System.nanoTime() - tRewriteStart) / 1_000_000.0 / rewriteCount

                report.appendLine(
                    "scenario=$label sector=${sectorDim}^3 fileBytes=$fileBytes indexBytes=$indexBytes " +
                        "sectors=$allocatedSectors/$totalSectors sectorHdrOverhead=${sectorHeaderOverhead}B " +
                        "bulkWriteMs=${"%.2f".format(bulkWriteMs)} readUs=${"%.1f".format(readUsPerChunk)} " +
                        "singleRewriteMs=${"%.2f".format(rewriteMsPerChunk)} blastRadius=${blastRadiusChunks}ch"
                )
            }
        }
        println(report.toString())
        assertTrue(report.contains("scenario=full_4096"))
    }
}
