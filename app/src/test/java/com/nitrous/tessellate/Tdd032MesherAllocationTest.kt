package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.graphics.GlConstants
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.world.AtlasTileResolver
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkGeometryBuilder
import com.nitrous.tessellate.world.ChunkMesh
import com.nitrous.tessellate.world.ChunkMeshOutput
import com.nitrous.tessellate.world.NativeBufferPool
import com.nitrous.tessellate.world.ParallelChunkMesher
import com.nitrous.tessellate.world.TypedValue
import com.nitrous.tessellate.world.World
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.IdentityHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd032MesherAllocationTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context)
    }

    private class CapturingUploadBackend : GraphicsBackend {
        private var nextHandle = 10
        private var boundVbo = 0
        private var boundEbo = 0

        val uploadedVertexFloats = mutableMapOf<Int, FloatArray>()
        val uploadedIndexShorts = mutableMapOf<Int, ShortArray>()

        override fun initialize() {}
        override fun clear(r: Float, g: Float, b: Float, a: Float) {}
        override fun createVertexArray(): Int = nextHandle++
        override fun bindVertexArray(handle: Int) {}
        override fun deleteVertexArray(handle: Int) {}
        override fun createBuffer(): Int = nextHandle++

        override fun bindBuffer(target: Int, handle: Int) {
            if (target == GlConstants.GL_ARRAY_BUFFER) boundVbo = handle
            if (target == GlConstants.GL_ELEMENT_ARRAY_BUFFER) boundEbo = handle
        }

        override fun allocateBuffer(target: Int, sizeBytes: Int, usage: Int) {}

        override fun uploadBuffer(target: Int, data: Buffer, usage: Int) {
            when (target) {
                GlConstants.GL_ARRAY_BUFFER -> {
                    val out = when (data) {
                        is FloatBuffer -> {
                            val dup = data.duplicate()
                            FloatArray(dup.remaining()).also { dup.get(it) }
                        }
                        is ByteBuffer -> {
                            val dup = data.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
                            FloatArray(dup.remaining()).also { dup.get(it) }
                        }
                        else -> FloatArray(0)
                    }
                    uploadedVertexFloats[boundVbo] = out
                }
                GlConstants.GL_ELEMENT_ARRAY_BUFFER -> {
                    val out = when (data) {
                        is ShortBuffer -> {
                            val dup = data.duplicate()
                            ShortArray(dup.remaining()).also { dup.get(it) }
                        }
                        is ByteBuffer -> {
                            val dup = data.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
                            ShortArray(dup.remaining()).also { dup.get(it) }
                        }
                        else -> ShortArray(0)
                    }
                    uploadedIndexShorts[boundEbo] = out
                }
            }
        }

        override fun uploadBufferSubData(target: Int, offsetBytes: Int, data: Buffer) {}
        override fun deleteBuffer(handle: Int) {}
        override fun enableVertexAttribArray(index: Int) {}
        override fun vertexAttribPointer(index: Int, size: Int, type: Int, normalized: Boolean, stride: Int, offset: Int) {}
        override fun vertexAttribIPointer(index: Int, size: Int, type: Int, stride: Int, offset: Int) {}
        override fun vertexAttribDivisor(index: Int, divisor: Int) {}
        override fun drawArrays(mode: Int, first: Int, count: Int) {}
        override fun drawElements(mode: Int, count: Int, type: Int, offset: Int) {}
        override fun drawElementsInstanced(mode: Int, count: Int, type: Int, offset: Int, instanceCount: Int) {}
        override fun createProgram(vertexSource: String, fragmentSource: String): Int = nextHandle++
        override fun deleteProgram(program: Int) {}
        override fun useProgram(program: Int) {}
        override fun getUniformLocation(program: Int, name: String): Int = 1
        override fun setUniform1i(location: Int, value: Int) {}
        override fun setUniform1f(location: Int, value: Float) {}
        override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {}
        override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {}
        override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {}
        override fun setUniformMatrix4(location: Int, matrix: FloatArray) {}
        override fun createTexture(): Int = nextHandle++
        override fun deleteTexture(handle: Int) {}
        override fun activeTexture(textureUnit: Int) {}
        override fun bindTexture(target: Int, handle: Int) {}
        override fun setTextureParameteri(target: Int, pname: Int, param: Int) {}
        override fun uploadTexture2D(
            target: Int,
            level: Int,
            internalFormat: Int,
            width: Int,
            height: Int,
            border: Int,
            format: Int,
            type: Int,
            pixels: Buffer?
        ) {}
        override fun uploadTextureSubImage2D(
            target: Int,
            level: Int,
            xOffset: Int,
            yOffset: Int,
            width: Int,
            height: Int,
            format: Int,
            type: Int,
            pixels: Buffer
        ) {}
        override fun setDepthTest(enabled: Boolean) {}
        override fun setDepthFunc(func: Int) {}
        override fun setCullFace(enabled: Boolean) {}
        override fun setFrontFace(mode: Int) {}
        override fun setCullFaceMode(mode: Int) {}
        override fun setBlending(enabled: Boolean) {}
    }

    private fun deterministicTileResolver(): AtlasTileResolver {
        return AtlasTileResolver { texId -> (texId.hashCode() and 0x7F).coerceAtLeast(1) }
    }

    @Test
    fun `empty snapshotBlockData uses canonical emptyMap fast path and tracks updates accurately`() {
        val chunk = Chunk(0, 0, 0)
        assertSame(emptyMap<Int, Map<String, TypedValue>>(), chunk.snapshotBlockData())

        chunk.setBlock(1, 2, 3, BlockType.STONE)
        assertSame(emptyMap<Int, Map<String, TypedValue>>(), chunk.snapshotBlockData())

        chunk.setBlockData(1, 2, 3, "devpaint", TypedValue.BooleanValue(true))
        val snap = chunk.snapshotBlockData()
        assertEquals(1, snap.size)
        assertEquals(TypedValue.BooleanValue(true), snap[chunk.getBlockIndex(1, 2, 3)]?.get("devpaint"))

        // Replacing block clears metadata and restores empty fast path
        chunk.setBlock(1, 2, 3, BlockType.DIRT)
        assertSame(emptyMap<Int, Map<String, TypedValue>>(), chunk.snapshotBlockData())

        // Explicit restore & clear via fill
        chunk.restoreBlockData(mapOf(42 to mapOf("tag" to TypedValue.IntValue(7))))
        assertEquals(TypedValue.IntValue(7), chunk.snapshotBlockData()[42]?.get("tag"))
        chunk.fill(BlockType.STONE)
        assertSame(emptyMap<Int, Map<String, TypedValue>>(), chunk.snapshotBlockData())
    }

    @Test
    fun `valid count zero, trailing unused capacity, and exact capacity are honored without reading garbage`() {
        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        val chunk = world.getChunk(0, 0, 0)!!
        chunk.fill(BlockType.AIR)
        chunk.setBlock(4, 4, 4, BlockType.STONE)
        chunk.recalculateEmpty()

        val pipeline = TexturePipeline(context)
        val built = ChunkGeometryBuilder().buildChunkGeometry(world, chunk, pipeline)

        // 1 isolated cube (6 faces = 6 quads = 72 floats, 36 indices):
        // backing arrays retain initial capacity while valid length matches exact geometry counts.
        assertEquals(72, built.opaqueVertexFloatLength)
        assertEquals(36, built.opaqueIndexLength)
        assertTrue(built.opaqueVertices.size > built.opaqueVertexFloatLength)
        assertTrue(built.opaqueIndices.size > built.opaqueIndexLength)
        assertEquals(0, built.cutoutVertexFloatLength)
        assertEquals(0, built.cutoutIndexLength)
        assertSame(ChunkGeometryBuilder.EMPTY_FLOAT_ARRAY, built.cutoutVertices)
        assertSame(ChunkGeometryBuilder.EMPTY_SHORT_ARRAY, built.cutoutIndices)
        assertEquals(0, built.transparentVertexFloatLength)
        assertEquals(0, built.transparentIndexLength)

        // Inject sentinel values into unused trailing capacity and confirm GPU upload stops at valid length.
        val paddedVerts = FloatArray(built.opaqueVertexFloatLength + 24) { Float.fromBits(0x3F123456) }
        System.arraycopy(built.opaqueVertices, 0, paddedVerts, 0, built.opaqueVertexFloatLength)
        val paddedInds = ShortArray(built.opaqueIndexLength + 12) { 9999.toShort() }
        System.arraycopy(built.opaqueIndices, 0, paddedInds, 0, built.opaqueIndexLength)

        val paddedOutput = ChunkMeshOutput(
            chunk = chunk,
            opaqueVertices = paddedVerts,
            opaqueVertexFloatLength = built.opaqueVertexFloatLength,
            opaqueIndices = paddedInds,
            opaqueIndexLength = built.opaqueIndexLength,
            opaqueQuadCount = built.opaqueQuadCount,
            opaqueFacesCount = built.opaqueFacesCount,
            transparentVertices = ChunkGeometryBuilder.EMPTY_FLOAT_ARRAY,
            transparentVertexFloatLength = 0,
            transparentIndices = ChunkGeometryBuilder.EMPTY_SHORT_ARRAY,
            transparentIndexLength = 0,
            transparentQuadCount = 0,
            transparentFacesCount = 0,
            culledFacesCount = built.culledFacesCount
        )

        val backendPadded = CapturingUploadBackend()
        val meshPadded = ChunkMesh(chunk, backendPadded)
        meshPadded.applyMeshOutput(paddedOutput, pipeline)
        assertEquals(built.opaqueVertexFloatLength / 3, meshPadded.getGeneratedUvs(false).size)
        assertEquals(built.opaqueVertexFloatLength / 3, meshPadded.getGeneratedVertexColors(false).size)
        meshPadded.uploadCpuMeshToGpu(bufferPool = NativeBufferPool(capacity = 8, defaultBufferBytes = 4096))

        val uploadedVertsPadded = backendPadded.uploadedVertexFloats.values.single()
        val uploadedIndsPadded = backendPadded.uploadedIndexShorts.values.single()
        assertEquals(built.opaqueVertexFloatLength, uploadedVertsPadded.size)
        assertEquals(built.opaqueIndexLength, uploadedIndsPadded.size)

        // Exact-capacity arrays upload identically.
        val exactVerts = built.opaqueVertices.copyOf(built.opaqueVertexFloatLength)
        val exactInds = built.opaqueIndices.copyOf(built.opaqueIndexLength)
        val exactOutput = ChunkMeshOutput(
            chunk = chunk,
            opaqueVertices = exactVerts,
            opaqueVertexFloatLength = exactVerts.size,
            opaqueIndices = exactInds,
            opaqueIndexLength = exactInds.size,
            opaqueQuadCount = built.opaqueQuadCount,
            opaqueFacesCount = built.opaqueFacesCount,
            transparentVertices = ChunkGeometryBuilder.EMPTY_FLOAT_ARRAY,
            transparentVertexFloatLength = 0,
            transparentIndices = ChunkGeometryBuilder.EMPTY_SHORT_ARRAY,
            transparentIndexLength = 0,
            transparentQuadCount = 0,
            transparentFacesCount = 0,
            culledFacesCount = built.culledFacesCount
        )
        val backendExact = CapturingUploadBackend()
        val meshExact = ChunkMesh(chunk, backendExact)
        meshExact.applyMeshOutput(exactOutput, pipeline)
        meshExact.uploadCpuMeshToGpu(bufferPool = NativeBufferPool(capacity = 8, defaultBufferBytes = 4096))

        assertArrayEquals(
            exactVerts.map { it.toRawBits() }.toIntArray(),
            uploadedVertsPadded.map { it.toRawBits() }.toIntArray()
        )
        assertArrayEquals(exactInds, uploadedIndsPadded)
    }

    @Test
    fun `repeated and mixed block IDs including unknown byte IDs produce deterministic geometry`() {
        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        val chunk = world.getChunk(0, 0, 0)!!
        chunk.fill(BlockType.AIR)

        // Mixed opaque (stone, dirt, grass), cutout (leaves, torch), unknown ID (99 -> AIR), and devpaint
        for (x in 0..3) {
            chunk.setBlock(x, 1, 1, BlockType.STONE)
            chunk.setBlock(x, 2, 1, BlockType.STONE)
            chunk.setBlock(x, 1, 2, BlockType.DIRT)
            chunk.setBlock(x, 2, 2, BlockType.GRASS)
        }
        chunk.setBlock(6, 2, 6, BlockType.LEAVES)
        chunk.setBlock(8, 2, 8, BlockType.TORCH)
        chunk.setBlockData(0, 1, 1, "devpaint", TypedValue.BooleanValue(true))
        // Inject unknown byte ID 99 directly to verify fallback to AIR inside traversal cache
        chunk.blocks[chunk.getBlockIndex(10, 2, 10)] = 99.toByte()
        chunk.recalculateEmpty()

        val resolver = deterministicTileResolver()
        val builderA = ChunkGeometryBuilder()
        val first = builderA.buildChunkGeometry(world, chunk, resolver)
        val snapshotOpaqueVerts = first.opaqueVertices.copyOf(first.opaqueVertexFloatLength)
        val snapshotOpaqueInds = first.opaqueIndices.copyOf(first.opaqueIndexLength)
        val snapshotCutoutVerts = first.cutoutVertices.copyOf(first.cutoutVertexFloatLength)
        val snapshotCutoutInds = first.cutoutIndices.copyOf(first.cutoutIndexLength)

        // Second build using same builder instance (proves no stale cache & no array overwrite aliasing)
        val second = builderA.buildChunkGeometry(world, chunk, resolver)
        val third = ChunkGeometryBuilder().buildChunkGeometry(world, chunk, resolver)

        assertNotSame(first.opaqueVertices, second.opaqueVertices)
        assertNotSame(first.opaqueIndices, second.opaqueIndices)
        assertNotSame(first.cutoutVertices, second.cutoutVertices)
        assertNotSame(first.cutoutIndices, second.cutoutIndices)

        for (candidate in listOf(second, third)) {
            assertEquals(first.opaqueVertexFloatLength, candidate.opaqueVertexFloatLength)
            assertEquals(first.opaqueIndexLength, candidate.opaqueIndexLength)
            assertEquals(first.cutoutVertexFloatLength, candidate.cutoutVertexFloatLength)
            assertEquals(first.cutoutIndexLength, candidate.cutoutIndexLength)
            assertEquals(first.culledFacesCount, candidate.culledFacesCount)
            assertArrayEquals(
                snapshotOpaqueVerts.map { it.toRawBits() }.toIntArray(),
                candidate.opaqueVertices.copyOf(candidate.opaqueVertexFloatLength).map { it.toRawBits() }.toIntArray()
            )
            assertArrayEquals(snapshotOpaqueInds, candidate.opaqueIndices.copyOf(candidate.opaqueIndexLength))
            assertArrayEquals(
                snapshotCutoutVerts.map { it.toRawBits() }.toIntArray(),
                candidate.cutoutVertices.copyOf(candidate.cutoutVertexFloatLength).map { it.toRawBits() }.toIntArray()
            )
            assertArrayEquals(snapshotCutoutInds, candidate.cutoutIndices.copyOf(candidate.cutoutIndexLength))
        }
    }

    @Test
    fun `parallel meshing isolates backing buffers across sequential worker builds without aliasing`() {
        val world = World(chunksX = 12, chunksY = 1, chunksZ = 1)
        val chunks = (0 until 12).map { idx ->
            world.getChunk(idx, 0, 0)!!.apply {
                fill(BlockType.AIR)
                val type = when (idx % 3) {
                    0 -> BlockType.STONE
                    1 -> BlockType.GRASS
                    else -> BlockType.COBBLESTONE
                }
                setBlock(2, 2, 2, type)
                setBlock(4, 2, 4, BlockType.TORCH)
                recalculateEmpty()
                markDirty()
            }
        }

        val resolver = deterministicTileResolver()
        val baselineByPos = chunks.associate { c ->
            c.pos to ChunkGeometryBuilder().buildChunkGeometry(world, c, resolver)
        }

        val mesher = ParallelChunkMesher(workerThreadCount = 2, inFlightBudget = 24)
        try {
            val submitted = chunks.count { mesher.submitDirtyChunk(it, world, resolver, forceRebuild = true) }
            assertEquals(chunks.size, submitted)

            val collected = mutableListOf<ChunkMeshOutput>()
            val deadline = System.currentTimeMillis() + 5_000L
            while (collected.size < chunks.size && System.currentTimeMillis() < deadline) {
                val out = mesher.pollCompletedMesh()
                if (out != null) {
                    collected.add(out)
                } else {
                    Thread.sleep(5)
                }
            }
            assertEquals(chunks.size, collected.size)

            val seenOpaqueArrays = IdentityHashMap<FloatArray, Boolean>()
            for (out in collected) {
                assertTrue(
                    "Opaque vertex buffer must not be shared/aliased across ChunkMeshOutputs",
                    seenOpaqueArrays.put(out.opaqueVertices, true) == null
                )
                val ref = baselineByPos.getValue(out.chunk.pos)
                assertEquals(ref.opaqueVertexFloatLength, out.opaqueVertexFloatLength)
                assertEquals(ref.opaqueIndexLength, out.opaqueIndexLength)
                assertEquals(ref.cutoutVertexFloatLength, out.cutoutVertexFloatLength)
                assertEquals(ref.cutoutIndexLength, out.cutoutIndexLength)
                assertArrayEquals(
                    ref.opaqueVertices.copyOf(ref.opaqueVertexFloatLength).map { it.toRawBits() }.toIntArray(),
                    out.opaqueVertices.copyOf(out.opaqueVertexFloatLength).map { it.toRawBits() }.toIntArray()
                )
                assertArrayEquals(
                    ref.cutoutVertices.copyOf(ref.cutoutVertexFloatLength).map { it.toRawBits() }.toIntArray(),
                    out.cutoutVertices.copyOf(out.cutoutVertexFloatLength).map { it.toRawBits() }.toIntArray()
                )
            }
            assertFalse(collected.isEmpty())
        } finally {
            mesher.shutdown()
        }
    }
}
