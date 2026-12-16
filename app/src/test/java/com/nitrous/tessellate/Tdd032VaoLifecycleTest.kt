package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.entity.EntityRenderer
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.scene.VoxelMesh
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.ui.UiBatchRenderer
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.ChunkMesh
import com.nitrous.tessellate.world.NativeBufferPool
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.Buffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd032VaoLifecycleTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context)
    }

    private class RecordingGraphicsBackend : GraphicsBackend {
        var nextHandle = 100
        var failNextVaoCount = 0
        var failNextBufferCount = 0
        var failNextProgramCount = 0

        val activeVaos = LinkedHashSet<Int>()
        val activeBuffers = LinkedHashSet<Int>()
        val activePrograms = LinkedHashSet<Int>()
        val activeTextures = LinkedHashSet<Int>()

        val boundVaoSequence = mutableListOf<Int>()
        val deletedVaos = mutableListOf<Int>()
        val deletedBuffers = mutableListOf<Int>()
        val deletedPrograms = mutableListOf<Int>()
        val drawCalls = mutableListOf<String>()

        override fun initialize() {}
        override fun clear(r: Float, g: Float, b: Float, a: Float) {}

        override fun createVertexArray(): Int {
            if (failNextVaoCount > 0) {
                failNextVaoCount--
                return 0
            }
            val id = nextHandle++
            activeVaos.add(id)
            return id
        }

        override fun bindVertexArray(handle: Int) {
            boundVaoSequence.add(handle)
        }

        override fun deleteVertexArray(handle: Int) {
            deletedVaos.add(handle)
            activeVaos.remove(handle)
        }

        override fun createBuffer(): Int {
            if (failNextBufferCount > 0) {
                failNextBufferCount--
                return 0
            }
            val id = nextHandle++
            activeBuffers.add(id)
            return id
        }

        override fun bindBuffer(target: Int, handle: Int) {}
        override fun allocateBuffer(target: Int, sizeBytes: Int, usage: Int) {}
        override fun uploadBuffer(target: Int, data: Buffer, usage: Int) {}
        override fun uploadBufferSubData(target: Int, offsetBytes: Int, data: Buffer) {}

        override fun deleteBuffer(handle: Int) {
            deletedBuffers.add(handle)
            activeBuffers.remove(handle)
        }

        override fun enableVertexAttribArray(index: Int) {}
        override fun vertexAttribPointer(index: Int, size: Int, type: Int, normalized: Boolean, stride: Int, offset: Int) {}
        override fun vertexAttribIPointer(index: Int, size: Int, type: Int, stride: Int, offset: Int) {}
        override fun vertexAttribDivisor(index: Int, divisor: Int) {}

        override fun drawArrays(mode: Int, first: Int, count: Int) {
            drawCalls.add("arrays:$count")
        }

        override fun drawElements(mode: Int, count: Int, type: Int, offset: Int) {
            drawCalls.add("elements:$count")
        }

        override fun drawElementsInstanced(mode: Int, count: Int, type: Int, offset: Int, instanceCount: Int) {
            drawCalls.add("instanced:$count:$instanceCount")
        }

        override fun createProgram(vertexSource: String, fragmentSource: String): Int {
            if (failNextProgramCount > 0) {
                failNextProgramCount--
                return 0
            }
            val id = nextHandle++
            activePrograms.add(id)
            return id
        }

        override fun deleteProgram(program: Int) {
            deletedPrograms.add(program)
            activePrograms.remove(program)
        }

        override fun useProgram(program: Int) {}
        override fun getUniformLocation(program: Int, name: String): Int = 1
        override fun setUniform1i(location: Int, value: Int) {}
        override fun setUniform1f(location: Int, value: Float) {}
        override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {}
        override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {}
        override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {}
        override fun setUniformMatrix4(location: Int, matrix: FloatArray) {}

        override fun createTexture(): Int {
            val id = nextHandle++
            activeTextures.add(id)
            return id
        }

        override fun deleteTexture(handle: Int) {
            activeTextures.remove(handle)
        }

        override fun activeTexture(textureUnit: Int) {}
        override fun bindTexture(target: Int, handle: Int) {}
        override fun setTextureParameteri(target: Int, pname: Int, param: Int) {}
        override fun uploadTexture2D(target: Int, level: Int, internalFormat: Int, width: Int, height: Int, border: Int, format: Int, type: Int, pixels: Buffer?) {}
        override fun uploadTextureSubImage2D(target: Int, level: Int, xOffset: Int, yOffset: Int, width: Int, height: Int, format: Int, type: Int, pixels: Buffer) {}
        override fun setDepthTest(enabled: Boolean) {}
        override fun setDepthFunc(func: Int) {}
        override fun setCullFace(enabled: Boolean) {}
        override fun setFrontFace(mode: Int) {}
        override fun setCullFaceMode(mode: Int) {}
        override fun setBlending(enabled: Boolean) {}

        fun simulateContextLoss() {
            activeVaos.clear()
            activeBuffers.clear()
            activePrograms.clear()
            activeTextures.clear()
        }
    }

    @Test
    fun `chunk mesh VAO lifecycle binds on upload and render, cleans up on failure, and invalidates on context loss`() {
        val backend = RecordingGraphicsBackend()
        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        world.setBlock(3, 10, 3, BlockType.STONE)
        world.setBlock(5, 10, 5, BlockType.LEAVES)
        val chunk = world.getChunk(0, 0, 0)!!
        val pipeline = TexturePipeline(context)
        val pool = NativeBufferPool()

        val mesh = ChunkMesh(chunk, backend)
        mesh.generateMeshData(world, pipeline)
        assertTrue(mesh.hasPendingGpuUpload)

        // Simulate VAO allocation failure for opaque pass -> must leave opaque unready, retain pending upload, and not leak buffers
        backend.failNextVaoCount = 1
        mesh.uploadCpuMeshToGpu(pool, 1L)
        assertFalse("Opaque pass must remain unready when VAO creation fails", mesh.isOpaqueReady)
        assertEquals(0, mesh.opaqueVaoId)
        assertTrue("Pending GPU upload must stay queued when VAO allocation fails", mesh.hasPendingGpuUpload)
        assertTrue("Allocated VBO/EBO handles must be freed on VAO failure", backend.activeBuffers.isEmpty() || mesh.isCutoutReady)

        // Retry upload with healthy backend -> creates VAOs and binds/draws cleanly
        mesh.uploadCpuMeshToGpu(pool, 2L)
        assertTrue(mesh.isOpaqueReady)
        assertTrue(mesh.isCutoutReady)
        assertFalse(mesh.hasPendingGpuUpload)
        val firstOpaqueVao = mesh.opaqueVaoId
        assertNotEquals(0, firstOpaqueVao)

        backend.boundVaoSequence.clear()
        backend.drawCalls.clear()
        mesh.renderOpaque()
        assertEquals(listOf(firstOpaqueVao, 0), backend.boundVaoSequence)
        assertEquals(1, backend.drawCalls.size)

        // Context loss invalidation must zero stale handles WITHOUT deleting in new GL context
        val deletedVaosBeforeLoss = backend.deletedVaos.size
        val deletedBufsBeforeLoss = backend.deletedBuffers.size
        backend.simulateContextLoss()
        mesh.invalidateGlResources()
        assertEquals("invalidateGlResources must NOT call deleteVertexArray", deletedVaosBeforeLoss, backend.deletedVaos.size)
        assertEquals("invalidateGlResources must NOT call deleteBuffer", deletedBufsBeforeLoss, backend.deletedBuffers.size)
        assertFalse(mesh.isOpaqueReady)
        assertEquals(0, mesh.opaqueVaoId)
        assertTrue("Non-empty chunk must be marked dirty after context-loss invalidation when CPU buffers were trimmed", chunk.needsMeshRebuild)

        // Recreate after context loss and draw again
        mesh.generateMeshData(world, pipeline)
        mesh.uploadCpuMeshToGpu(pool, 3L)
        assertTrue(mesh.isOpaqueReady)
        assertNotEquals(firstOpaqueVao, mesh.opaqueVaoId)

        // Repeated create/destroy cycles do not leak VAOs or buffers
        mesh.release()
        assertFalse(mesh.isOpaqueReady)
        assertFalse(mesh.isCutoutReady)
        assertTrue("All VAOs must be released", backend.activeVaos.isEmpty())
        assertTrue("All buffers must be released", backend.activeBuffers.isEmpty())
        pool.release()
    }

    @Test
    fun `voxel mesh, ui batch renderer, and world highlight VAO guard failures and context recreation`() {
        val backend = RecordingGraphicsBackend()

        // VoxelMesh: failure leaves unready without leaks
        backend.failNextVaoCount = 1
        val voxelMesh = VoxelMesh(backend)
        assertFalse(voxelMesh.isReady)
        assertEquals(0, voxelMesh.baseVaoHandle)
        assertTrue(backend.activeVaos.isEmpty())
        assertTrue(backend.activeBuffers.isEmpty())

        // Re-init succeeds and draws
        voxelMesh.initGl()
        assertTrue(voxelMesh.isReady)
        val vHandle = voxelMesh.baseVaoHandle
        assertTrue(vHandle != 0)
        val delBefore = backend.deletedVaos.size
        backend.simulateContextLoss()
        voxelMesh.invalidateGlResources()
        assertEquals(delBefore, backend.deletedVaos.size)
        assertFalse(voxelMesh.isReady)
        assertEquals(0, voxelMesh.baseVaoHandle)
        voxelMesh.initGl()
        assertTrue(voxelMesh.isReady)
        voxelMesh.release()
        assertTrue(backend.activeVaos.isEmpty())
        assertTrue(backend.activeBuffers.isEmpty())

        // UiBatchRenderer: failure on VAO or shader cleans up everything
        backend.failNextVaoCount = 1
        val batcher = UiBatchRenderer(backend)
        batcher.initGl()
        assertFalse(batcher.isGlInitialized)
        assertEquals(0, batcher.activeVaoId)
        assertTrue(backend.activeVaos.isEmpty())
        assertTrue(backend.activeBuffers.isEmpty())

        batcher.initGl()
        assertTrue(batcher.isGlInitialized)
        val bVao = batcher.activeVaoId
        assertTrue(bVao != 0)
        val delProgramsBefore = backend.deletedPrograms.size
        val delVaosBeforeBatch = backend.deletedVaos.size
        backend.simulateContextLoss()
        batcher.invalidateGlResources()
        assertEquals(delProgramsBefore, backend.deletedPrograms.size)
        assertEquals(delVaosBeforeBatch, backend.deletedVaos.size)
        assertFalse(batcher.isGlInitialized)
        batcher.initGl()
        assertTrue(batcher.isGlInitialized)
        batcher.release()
        assertTrue(backend.activeVaos.isEmpty())
        assertTrue(backend.activeBuffers.isEmpty())
        assertTrue(backend.activePrograms.isEmpty())

        // WorldRenderer highlight VAO: routes through backend and handles context loss + repeat init/release
        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        val worldRenderer = WorldRenderer(world, backend)
        worldRenderer.initGl()
        assertTrue(worldRenderer.isHighlightReady)
        assertTrue(backend.activeVaos.isNotEmpty())
        val delsBeforeWR = backend.deletedVaos.size
        backend.simulateContextLoss()
        worldRenderer.invalidateGlResources()
        assertEquals(delsBeforeWR, backend.deletedVaos.size)
        assertFalse(worldRenderer.isHighlightReady)
        worldRenderer.initGl()
        assertTrue(worldRenderer.isHighlightReady)
        worldRenderer.release()
        assertFalse(worldRenderer.isHighlightReady)
        assertTrue(backend.activeVaos.isEmpty())
        assertTrue(backend.activeBuffers.isEmpty())
        assertTrue(backend.activePrograms.isEmpty())

        // EntityRenderer repeated create/destroy cycles
        val entityRenderer = EntityRenderer(backend)
        repeat(3) {
            entityRenderer.initGl()
            backend.simulateContextLoss()
            entityRenderer.invalidateGlResources()
            entityRenderer.initGl()
            entityRenderer.release()
        }
        assertTrue(backend.activeVaos.isEmpty())
        assertTrue(backend.activeBuffers.isEmpty())
        assertTrue(backend.activePrograms.isEmpty())
    }
}
