package com.nitrous.tessellate

import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.api.SimdCode
import com.nitrous.tessellate.graphics.Frustum
import com.nitrous.tessellate.registry.RegistryBootstrap
import com.nitrous.tessellate.simd.SimdDispatcher
import com.nitrous.tessellate.simd.SimdKernelFeatureTable
import com.nitrous.tessellate.simd.SimdNativeBridge
import com.nitrous.tessellate.simd.SimdPath
import com.nitrous.tessellate.world.AtlasTileResolver
import com.nitrous.tessellate.world.BlockRegistry
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkGeometryBuilder
import com.nitrous.tessellate.world.LightEngine
import com.nitrous.tessellate.world.World
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Pure-JVM verification suite for TDD-035.4:
 * - Visibility mask wired into ChunkGeometryBuilder (reads mask bits; zero allocation/dispatch when SIMD off)
 * - SimdKernelCapability.isAvailable respects isDeferred; dispatcher blocks deferred execution
 * - Per-path capability table & synthetic absent-CPU-feature test
 * - Branchless unity-gain cubic soft-clip curve (not a hard clamp)
 * - Waste audit fixes (lazy direct buffer pool, cached BlockRegistry.opaqueLut, conditional LightEngine wiring, fallback counting)
 */
class Tdd0354SimdAndWasteAuditTest {

    companion object {
        @JvmStatic
        @BeforeClass
        fun initRegistry() {
            RegistryBootstrap.initialize(forceReinitialize = true)
        }
    }

    @Before
    fun setUp() {
        SimdDispatcher.resetStateForTest()
    }

    @After
    fun tearDown() {
        SimdDispatcher.resetStateForTest()
    }

    @Test
    fun `visibility mask is lazily allocated, unused when SIMD off, and produces identical mesh when on`() {
        val world = World(1, 1, 1)
        val chunk = world.getChunk(0, 0, 0) ?: Chunk(0, 0, 0)
        val stone = BlockRegistry.STONE.id
        val glass = BlockRegistry.GLASS.id
        val torch = BlockRegistry.TORCH.id
        for (y in 0..5) {
            for (z in 2..10) {
                for (x in 2..10) {
                    chunk.blocks[(y shl 8) or (z shl 4) or x] = stone
                }
            }
        }
        chunk.blocks[(6 shl 8) or (5 shl 4) or 5] = glass
        chunk.blocks[(6 shl 8) or (5 shl 4) or 6] = glass
        chunk.blocks[(6 shl 8) or (6 shl 4) or 5] = torch
        chunk.recalculateEmpty()

        val resolver = AtlasTileResolver { 1 }

        // 1. SIMD off: zero mask allocation, zero dispatch, zero false fallback count
        val scalarBuilder = ChunkGeometryBuilder()
        val scalarMesh = scalarBuilder.buildChunkGeometry(world, chunk, resolver)
        assertFalse("Mask buffer must not allocate when SIMD is off", scalarBuilder.hasAllocatedVisibilityMask)
        assertEquals(0L, SimdDispatcher.nativeDispatchCount)
        assertEquals(0L, SimdDispatcher.scalarFallbackCount)
        assertEquals(0L, SimdDispatcher.directBufferPool.trackedDirectBytes)

        // 2. SIMD on: mask allocated, dispatched, and mesh output matches scalar identically
        SimdDispatcher.nativeBridge = parityBridge()
        assertTrue(SimdDispatcher.enable(null).isOk)
        assertTrue(SimdDispatcher.enable(SimdPath.MESHING_VISIBILITY_MASKS).isOk)

        val simdBuilder = ChunkGeometryBuilder()
        val simdMesh = simdBuilder.buildChunkGeometry(world, chunk, resolver)
        assertTrue("Mask buffer should allocate once SIMD meshing is active", simdBuilder.hasAllocatedVisibilityMask)
        assertEquals(1L, SimdDispatcher.nativeDispatchCount)
        assertEquals(scalarMesh.opaqueFacesCount, simdMesh.opaqueFacesCount)
        assertEquals(scalarMesh.cutoutFacesCount, simdMesh.cutoutFacesCount)
        assertEquals(scalarMesh.transparentFacesCount, simdMesh.transparentFacesCount)
        assertEquals(scalarMesh.culledFacesCount, simdMesh.culledFacesCount)
        assertEquals(scalarMesh.opaqueVertexFloatLength, simdMesh.opaqueVertexFloatLength)
        assertEquals(scalarMesh.opaqueIndexLength, simdMesh.opaqueIndexLength)
        assertEquals(scalarMesh.cutoutVertexFloatLength, simdMesh.cutoutVertexFloatLength)
        assertEquals(scalarMesh.transparentVertexFloatLength, simdMesh.transparentVertexFloatLength)
    }

    @Test
    fun `chunk geometry builder actively consumes visibility mask bits for culling`() {
        val world = World(1, 1, 1)
        val chunk = world.getChunk(0, 0, 0) ?: Chunk(0, 0, 0)
        // Single isolated opaque stone block at (5, 5, 5)
        chunk.blocks[(5 shl 8) or (5 shl 4) or 5] = BlockRegistry.STONE.id
        chunk.recalculateEmpty()

        // Custom bridge returns a mask marking (5,5,5) as opaque with ZERO exposed faces
        SimdDispatcher.nativeBridge = object : SimdNativeBridge {
            override fun isCompiledIn(path: SimdPath): Boolean = path == SimdPath.MESHING_VISIBILITY_MASKS
            override fun deviceSupports(path: SimdPath): Boolean = path == SimdPath.MESHING_VISIBILITY_MASKS
            override fun buildChunkVisibilityMask(
                blocksBuffer: ByteBuffer, opaqueLutBuffer: ByteBuffer, outMaskBuffer: ByteBuffer, voxelCount: Int
            ): Boolean {
                val out = ByteArray(voxelCount)
                out[(5 shl 8) or (5 shl 4) or 5] =
                    (SimdDispatcher.MASK_NON_AIR or SimdDispatcher.MASK_OPAQUE).toByte()
                outMaskBuffer.position(0)
                outMaskBuffer.put(out)
                return true
            }
            override fun computeDirectSkylightColumns(b: ByteBuffer, l: ByteBuffer, o: ByteBuffer): Boolean = false
            override fun softClipAudioBuffer(s: ByteBuffer, n: Int): Boolean = false
            override fun testFrustumBatch(
                p: ByteBuffer, minX: ByteBuffer, minY: ByteBuffer, minZ: ByteBuffer,
                maxX: ByteBuffer, maxY: ByteBuffer, maxZ: ByteBuffer, count: Int, out: ByteBuffer
            ): Boolean = false
        }
        assertTrue(SimdDispatcher.enable(null).isOk)
        assertTrue(SimdDispatcher.enable(SimdPath.MESHING_VISIBILITY_MASKS).isOk)

        val mesh = ChunkGeometryBuilder().buildChunkGeometry(world, chunk, tileResolver = { 1 })
        // Because all 6 interior face exposure bits were cleared in the mask, the mesher must emit 0 faces and cull 6!
        assertEquals(0, mesh.opaqueFacesCount)
        assertEquals(6, mesh.culledFacesCount)
    }

    @Test
    fun `isAvailable respects deferred flag and dispatcher blocks deferred execution`() {
        SimdDispatcher.nativeBridge = parityBridge() // reports compiledIn=true & deviceSupports=true for all paths
        val cap = (SimdDispatcher.getCapability(SimdPath.BATCHED_TERRAIN_NOISE) as QueryResult.Ok).value
        assertTrue(cap.compiledIn)
        assertTrue(cap.deviceSupports)
        assertTrue(cap.deferred)
        assertFalse("Deferred kernel must report isAvailable = false", cap.isAvailable)
        assertNotNull(cap.unavailableReason())
        assertTrue(cap.unavailableReason()!!.contains("deferred", ignoreCase = true))

        val enableRes = SimdDispatcher.enable(SimdPath.BATCHED_TERRAIN_NOISE)
        assertEquals(SimdCode.BENCHMARK_REQUIRED.code, enableRes.code)
        assertFalse(SimdDispatcher.isPathEnabled(SimdPath.BATCHED_TERRAIN_NOISE))
        assertFalse(SimdDispatcher.isPathActive(SimdPath.BATCHED_TERRAIN_NOISE))

        // setPathEnabled must also refuse deferred paths
        SimdDispatcher.setPathEnabled(SimdPath.BATCHED_TERRAIN_NOISE, true)
        assertFalse(SimdDispatcher.isPathEnabled(SimdPath.BATCHED_TERRAIN_NOISE))

        // Only deferred kernel supported -> master isAnyKernelSupported must return false
        SimdDispatcher.nativeBridge = parityBridge(onlyPaths = setOf(SimdPath.BATCHED_TERRAIN_NOISE))
        assertFalse(SimdDispatcher.isAnyKernelCompiledIn())
        assertFalse(SimdDispatcher.isAnyKernelSupported())
    }

    @Test
    fun `per-path capability table validates ordinals and absent CPU features`() {
        val defaultTable = SimdKernelFeatureTable.DEFAULT_AARCH64_TABLE
        val baselineNeon = SimdKernelFeatureTable.CPU_FEAT_NEON

        assertFalse(SimdKernelFeatureTable.isCompiledIn(defaultTable, -1))
        assertFalse(SimdKernelFeatureTable.isCompiledIn(defaultTable, 99))
        assertFalse(SimdKernelFeatureTable.deviceSupports(defaultTable, -1, baselineNeon))
        assertFalse(SimdKernelFeatureTable.deviceSupports(defaultTable, 99, baselineNeon))

        // Active kernels compiled + supported on baseline NEON; deferred kernel not compiled in
        assertTrue(SimdKernelFeatureTable.isCompiledIn(defaultTable, SimdPath.MESHING_VISIBILITY_MASKS.ordinal))
        assertTrue(SimdKernelFeatureTable.deviceSupports(defaultTable, SimdPath.MESHING_VISIBILITY_MASKS.ordinal, baselineNeon))
        assertFalse(SimdKernelFeatureTable.isCompiledIn(defaultTable, SimdPath.BATCHED_TERRAIN_NOISE.ordinal))
        assertFalse(SimdKernelFeatureTable.deviceSupports(defaultTable, SimdPath.BATCHED_TERRAIN_NOISE.ordinal, baselineNeon))

        // Synthetic kernel requiring FP16 + DOTPROD reports deviceSupports = false on baseline NEON
        val syntheticTable = arrayOf(
            SimdKernelFeatureTable.Entry(
                compiledIn = true,
                deferred = false,
                requiredFeatures = SimdKernelFeatureTable.CPU_FEAT_NEON or SimdKernelFeatureTable.CPU_FEAT_DOTPROD
            )
        )
        assertTrue(SimdKernelFeatureTable.isCompiledIn(syntheticTable, 0))
        assertFalse("Baseline NEON must fail DOTPROD requirement", SimdKernelFeatureTable.deviceSupports(syntheticTable, 0, baselineNeon))
        assertTrue(
            "CPU with NEON+DOTPROD must satisfy requirement",
            SimdKernelFeatureTable.deviceSupports(
                syntheticTable,
                0,
                SimdKernelFeatureTable.CPU_FEAT_NEON or SimdKernelFeatureTable.CPU_FEAT_DOTPROD
            )
        )
    }

    @Test
    fun `cubic soft-clip smoothly saturates instead of hard clamping`() {
        val samples = floatArrayOf(-2.5f, -1.5f, -1.0f, -0.1f, 0.0f, 0.1f, 1.0f, 1.5f, 2.5f)
        SimdDispatcher.softClipAudioScalar(samples, samples.size)

        assertEquals(-1.0f, samples[0], 1e-6f)
        assertEquals(-1.0f, samples[1], 1e-6f)
        // At +-1.0f, hard clamp would return +-1.0f; unity-gain cubic yields +-23/27 (~0.85185f)
        assertEquals(-23.0f / 27.0f, samples[2], 1e-5f)
        assertTrue("Quiet negative signal should stay near unity", samples[3] < -0.099f && samples[3] > -0.101f)
        assertEquals(0.0f, samples[4], 1e-6f)
        assertTrue("Quiet positive signal should stay near unity", samples[5] > 0.099f && samples[5] < 0.101f)
        assertEquals(23.0f / 27.0f, samples[6], 1e-5f)
        assertEquals(1.0f, samples[7], 1e-6f)
        assertEquals(1.0f, samples[8], 1e-6f)

        // Monotonically non-decreasing across input range
        for (i in 1 until samples.size) {
            assertTrue("Soft-clip curve must be monotonic", samples[i] >= samples[i - 1])
        }
    }

    @Test
    fun `waste audit checks cached opaqueLut, skylight SIMD wiring parity, and frustum pool headroom`() {
        // Cached opaqueLut returns same instance without reallocation
        val lut1 = BlockRegistry.opaqueLut
        val lut2 = BlockRegistry.opaqueLut
        assertSame(lut1, lut2)
        assertTrue(lut1[BlockRegistry.STONE.id.toInt() and 0xFF])
        assertFalse(lut1[BlockRegistry.AIR.id.toInt() and 0xFF])
        assertFalse(lut1[BlockRegistry.GLASS.id.toInt() and 0xFF])

        // LightEngine SIMD direct skylight init parity with scalar reference
        val worldScalar = World(1, 1, 1)
        val chunkScalar = worldScalar.getChunk(0, 0, 0)!!
        val worldSimd = World(1, 1, 1)
        val chunkSimd = worldSimd.getChunk(0, 0, 0)!!
        val stone = BlockRegistry.STONE.id
        val torch = BlockRegistry.TORCH.id
        for (z in 0 until Chunk.SIZE) {
            for (x in 0 until Chunk.SIZE) {
                chunkScalar.blocks[(10 shl 8) or (z shl 4) or x] = stone
                chunkSimd.blocks[(10 shl 8) or (z shl 4) or x] = stone
            }
        }
        chunkScalar.blocks[(5 shl 8) or (5 shl 4) or 5] = torch
        chunkSimd.blocks[(5 shl 8) or (5 shl 4) or 5] = torch
        chunkScalar.recalculateEmpty()
        chunkSimd.recalculateEmpty()

        LightEngine().initializeChunkLighting(chunkScalar, worldScalar)
        assertEquals(0L, SimdDispatcher.nativeDispatchCount)

        SimdDispatcher.nativeBridge = parityBridge()
        assertTrue(SimdDispatcher.enable(null).isOk)
        assertTrue(SimdDispatcher.enable(SimdPath.DIRECT_SKYLIGHT_INIT).isOk)
        LightEngine().initializeChunkLighting(chunkSimd, worldSimd)
        assertEquals(1L, SimdDispatcher.nativeDispatchCount)
        assertArrayEquals(chunkScalar.lightIntended, chunkSimd.lightIntended)

        // Frustum batch pool headroom (capacity 10 > 8 borrowed buffers)
        assertTrue(SimdDispatcher.enable(SimdPath.BATCHED_FRUSTUM_TESTS).isOk)
        val frustum = Frustum()
        val id = FloatArray(16).apply { this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f }
        frustum.extractPlanes(id)
        val outVis = ByteArray(4)
        frustum.intersectsAabbBatch(
            floatArrayOf(-0.5f, 5f, -0.2f, 0f),
            floatArrayOf(-0.5f, 0f, -0.2f, 0f),
            floatArrayOf(-0.5f, 0f, -0.2f, 0f),
            floatArrayOf(0.5f, 6f, 0.2f, 0.1f),
            floatArrayOf(0.5f, 1f, 0.2f, 0.1f),
            floatArrayOf(0.5f, 1f, 0.2f, 0.1f),
            4,
            outVis
        )
        assertEquals(10, SimdDispatcher.directBufferPool.availableCount)
    }

    private fun parityBridge(onlyPaths: Set<SimdPath>? = null): SimdNativeBridge = object : SimdNativeBridge {
        override fun isCompiledIn(path: SimdPath): Boolean = onlyPaths?.contains(path) ?: true
        override fun deviceSupports(path: SimdPath): Boolean = onlyPaths?.contains(path) ?: true

        override fun buildChunkVisibilityMask(
            blocksBuffer: ByteBuffer, opaqueLutBuffer: ByteBuffer, outMaskBuffer: ByteBuffer, voxelCount: Int
        ): Boolean {
            val blocks = ByteArray(voxelCount).also { blocksBuffer.position(0); blocksBuffer.get(it) }
            val lutBytes = ByteArray(256).also { opaqueLutBuffer.position(0); opaqueLutBuffer.get(it) }
            val lut = BooleanArray(256) { lutBytes[it].toInt() != 0 }
            val out = ByteArray(voxelCount)
            SimdDispatcher.buildChunkVisibilityMaskScalar(blocks, lut, out)
            outMaskBuffer.position(0)
            outMaskBuffer.put(out)
            return true
        }

        override fun computeDirectSkylightColumns(
            blocksBuffer: ByteBuffer, opaqueLutBuffer: ByteBuffer, outLightBuffer: ByteBuffer
        ): Boolean {
            val blocks = ByteArray(Chunk.VOLUME).also { blocksBuffer.position(0); blocksBuffer.get(it) }
            val lutBytes = ByteArray(256).also { opaqueLutBuffer.position(0); opaqueLutBuffer.get(it) }
            val lut = BooleanArray(256) { lutBytes[it].toInt() != 0 }
            val out = ByteArray(Chunk.VOLUME)
            SimdDispatcher.computeDirectSkylightColumnsScalar(blocks, lut, out)
            outLightBuffer.position(0)
            outLightBuffer.put(out)
            return true
        }

        override fun softClipAudioBuffer(samplesBuffer: ByteBuffer, sampleCount: Int): Boolean {
            val fv = samplesBuffer.asFloatBuffer()
            val arr = FloatArray(sampleCount)
            fv.position(0); fv.get(arr)
            SimdDispatcher.softClipAudioScalar(arr, sampleCount)
            fv.position(0); fv.put(arr)
            return true
        }

        override fun testFrustumBatch(
            planesBuffer: ByteBuffer, minXBuffer: ByteBuffer, minYBuffer: ByteBuffer, minZBuffer: ByteBuffer,
            maxXBuffer: ByteBuffer, maxYBuffer: ByteBuffer, maxZBuffer: ByteBuffer, count: Int, outVisibleBuffer: ByteBuffer
        ): Boolean {
            fun read(b: ByteBuffer, n: Int) = FloatArray(n).also { b.asFloatBuffer().apply { position(0); get(it) } }
            val out = ByteArray(count)
            SimdDispatcher.testFrustumBatchScalar(
                read(planesBuffer, 24), read(minXBuffer, count), read(minYBuffer, count), read(minZBuffer, count),
                read(maxXBuffer, count), read(maxYBuffer, count), read(maxZBuffer, count), count, out
            )
            outVisibleBuffer.position(0)
            outVisibleBuffer.put(out)
            return true
        }
    }
}
