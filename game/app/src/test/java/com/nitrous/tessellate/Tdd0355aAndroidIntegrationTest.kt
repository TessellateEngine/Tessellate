package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.save.AsyncWorldLoader
import com.nitrous.tessellate.save.TrfMigrationDetector
import com.nitrous.tessellate.save.TrfMigrationRequiredException
import com.nitrous.tessellate.save.TmcfReadOutcome
import com.nitrous.tessellate.save.WorldLoadTarget
import com.nitrous.tessellate.save.WorldSaveData
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.world.BlockRegistry
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkPos
import com.nitrous.tessellate.world.GameMode
import com.nitrous.tessellate.world.TypedValue
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldSession
import com.nitrous.tessellate.world.WorldType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0355aAndroidIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        BlockRegistry.STONE
    }

    private fun createNoOpBackend(): GraphicsBackend = object : GraphicsBackend {
        private var nextId = 1
        override fun initialize() {}
        override fun clear(r: Float, g: Float, b: Float, a: Float) {}
        override fun createVertexArray(): Int = nextId++
        override fun bindVertexArray(handle: Int) {}
        override fun deleteVertexArray(handle: Int) {}
        override fun createBuffer(): Int = nextId++
        override fun bindBuffer(target: Int, handle: Int) {}
        override fun allocateBuffer(target: Int, sizeBytes: Int, usage: Int) {}
        override fun uploadBuffer(target: Int, data: java.nio.Buffer, usage: Int) {}
        override fun uploadBufferSubData(target: Int, offsetBytes: Int, data: java.nio.Buffer) {}
        override fun deleteBuffer(handle: Int) {}
        override fun enableVertexAttribArray(index: Int) {}
        override fun vertexAttribPointer(index: Int, size: Int, type: Int, normalized: Boolean, stride: Int, offset: Int) {}
        override fun vertexAttribIPointer(index: Int, size: Int, type: Int, stride: Int, offset: Int) {}
        override fun vertexAttribDivisor(index: Int, divisor: Int) {}
        override fun drawArrays(mode: Int, first: Int, count: Int) {}
        override fun drawElements(mode: Int, count: Int, type: Int, offset: Int) {}
        override fun drawElementsInstanced(mode: Int, count: Int, type: Int, offset: Int, instanceCount: Int) {}
        override fun createProgram(vertexSource: String, fragmentSource: String): Int = nextId++
        override fun deleteProgram(program: Int) {}
        override fun useProgram(program: Int) {}
        override fun getUniformLocation(program: Int, name: String): Int = 0
        override fun setUniform1i(location: Int, value: Int) {}
        override fun setUniform1f(location: Int, value: Float) {}
        override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {}
        override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {}
        override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {}
        override fun setUniformMatrix4(location: Int, matrix: FloatArray) {}
        override fun createTexture(): Int = nextId++
        override fun deleteTexture(handle: Int) {}
        override fun activeTexture(textureUnit: Int) {}
        override fun bindTexture(target: Int, handle: Int) {}
        override fun setTextureParameteri(target: Int, pname: Int, param: Int) {}
        override fun uploadTexture2D(target: Int, level: Int, internalFormat: Int, width: Int, height: Int, border: Int, format: Int, type: Int, pixels: java.nio.Buffer?) {}
        override fun uploadTextureSubImage2D(target: Int, level: Int, xOffset: Int, yOffset: Int, width: Int, height: Int, format: Int, type: Int, pixels: java.nio.Buffer) {}
        override fun setDepthTest(enabled: Boolean) {}
        override fun setDepthFunc(func: Int) {}
        override fun setCullFace(enabled: Boolean) {}
        override fun setFrontFace(mode: Int) {}
        override fun setCullFaceMode(mode: Int) {}
        override fun setBlending(enabled: Boolean) {}
    }

    @Test
    fun `WorldSaveManager writes chunks and sparse block data into regions trf with zero sidecar files`() {
        val worldDir = tempFolder.newFolder("trf_world")
        val saveManager = WorldSaveManager(worldDir, ioDispatcher = Dispatchers.Unconfined)
        val posNeg = ChunkPos(0L, -8L, 0L)
        val posHigh = ChunkPos(0L, 31L, 0L)

        val chunkNeg = Chunk(posNeg.x, posNeg.y, posNeg.z)
        for (i in 0 until 256) chunkNeg.blocks[i] = BlockType.STONE.id
        chunkNeg.setBlockData(3, 0, 0, "owner", TypedValue.StringValue("pony"))
        chunkNeg.recalculateEmpty()

        val chunkHigh = Chunk(posHigh.x, posHigh.y, posHigh.z)
        for (i in 0 until 256) chunkHigh.blocks[i] = BlockType.STONE.id
        chunkHigh.recalculateEmpty()

        val expectedBlocks = chunkNeg.blocks.copyOf()
        val expectedBlockData = chunkNeg.snapshotBlockData()

        saveManager.saveChunkAndEntitiesAsync(chunkNeg, emptyList())
        saveManager.saveChunkAndEntitiesAsync(chunkHigh, emptyList())
        saveManager.flushBlocking()

        // Verify .trf files exist in regions/, and NO chunks/ or .data sidecars were created
        assertTrue(File(worldDir, "regions").exists())
        assertFalse(File(worldDir, "chunks").exists())
        assertTrue(saveManager.regionFileFor(posNeg).exists())
        assertTrue(saveManager.regionFileFor(posHigh).exists())

        val readNeg = saveManager.readChunkRecordNonDestructive(posNeg) as TmcfReadOutcome.Valid
        assertArrayEquals(expectedBlocks, readNeg.blocks)
        assertEquals(expectedBlockData, readNeg.blockData)

        val readHigh = saveManager.readChunkRecordNonDestructive(posHigh) as TmcfReadOutcome.Valid
        assertArrayEquals(expectedBlocks, readHigh.blocks)
        assertTrue(readHigh.blockData.isEmpty())
    }

    @Test
    fun `AsyncWorldLoader refuses pre-trf save with exact dialog text and leaves files untouched`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val savesRoot = WorldSaveManager.getSavesRootDir(context)
        val legacyDir = File(savesRoot, "legacy_test_world_0355a")
        legacyDir.deleteRecursively()
        val chunksDir = File(legacyDir, "chunks").apply { mkdirs() }
        val legacyBin = File(chunksDir, "c_0_0_0.bin").apply { writeBytes(byteArrayOf(4, 3, 2, 1)) }
        val legacyData = File(chunksDir, "c_0_0_0.data").apply { writeText("{}") }
        val origBin = legacyBin.readBytes()
        val origData = legacyData.readBytes()

        try {
            val loader = AsyncWorldLoader(
                context = context,
                graphicsBackend = createNoOpBackend(),
                texturePipeline = TexturePipeline(context),
                ioDispatcher = Dispatchers.Unconfined,
                cpuDispatcher = Dispatchers.Unconfined
            )
            val saveData = WorldSaveData(
                worldName = "LegacyWorld",
                seed = 42L,
                gamemode = GameMode.SURVIVAL,
                worldType = WorldType.FLAT,
                playerX = 0.5,
                playerY = 10.0,
                playerZ = 0.5,
                playerYaw = 0f,
                playerPitch = 0f,
                selectedSlot = 0,
                hotbar = emptyList(),
                folderName = legacyDir.name
            )
            var caught: TrfMigrationRequiredException? = null
            try {
                loader.prepareWorldLoad(
                    generationId = 1L,
                    target = WorldLoadTarget.ExistingWorld(saveData),
                    renderDistance = 2,
                    onStageProgress = { _, _, _ -> }
                )
            } catch (e: TrfMigrationRequiredException) {
                caught = e
            }

            assertTrue("Expected TrfMigrationRequiredException", caught != null)
            assertEquals(TrfMigrationDetector.DIALOG_TITLE, caught!!.dialogTitle)
            assertEquals(TrfMigrationDetector.DIALOG_MESSAGE, caught.dialogMessage)
            assertFalse(caught.dialogMessage.contains("TDD", ignoreCase = true))

            // Old files MUST be completely untouched
            assertArrayEquals(origBin, legacyBin.readBytes())
            assertArrayEquals(origData, legacyData.readBytes())
            assertFalse(File(legacyDir, "regions").exists())
        } finally {
            legacyDir.deleteRecursively()
        }
    }

    @Test
    fun `AsyncWorldLoader creates new world with 40 chunk layers spanning -8 to 31`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val loader = AsyncWorldLoader(
            context = context,
            graphicsBackend = createNoOpBackend(),
            texturePipeline = TexturePipeline(context),
            ioDispatcher = Dispatchers.Unconfined,
            cpuDispatcher = Dispatchers.Unconfined
        )
        val result = loader.prepareWorldLoad(
            generationId = 2L,
            target = WorldLoadTarget.NewWorld(
                WorldSession(
                    name = "Flat40",
                    gamemode = GameMode.SURVIVAL,
                    worldType = WorldType.FLAT,
                    seed = 7L
                )
            ),
            renderDistance = 2,
            onStageProgress = { _, _, _ -> }
        )
        try {
            assertEquals(World.WORLD_CHUNK_LAYERS, result.world.chunksY)
            assertEquals(World.WORLD_MIN_CHUNK_Y, result.world.minChunkY)
            assertEquals(World.WORLD_MAX_CHUNK_Y, result.world.maxChunkY)
            assertEquals(World.WORLD_MIN_Y, result.world.minY)
            assertEquals(World.WORLD_MAX_PLACEABLE_Y, result.world.maxPlaceableY)
            assertEquals(World.WORLD_MAX_Y_EXCLUSIVE, result.world.maxYExclusive)
            assertTrue(result.world.getChunk(1L, -8L, 1L) != null)
            assertTrue(result.world.getChunk(1L, 31L, 1L) != null)
        } finally {
            result.world.destroy()
            result.saveManager.flushBlocking()
            result.worldDir.deleteRecursively()
        }
    }
}
