package com.nitrous.tessellate

import com.nitrous.tessellate.registry.RegistryBootstrap
import com.nitrous.tessellate.simd.SimdDispatcher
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.system.measureNanoTime

/**
 * Per-kernel JVM microbenchmarks & parity checks for TDD-035.4.
 *
 * Note: Executes on the host JVM (no ARM64 Android device attached), so native NEON speedup
 * must be measured on real ARM64 hardware. These tests measure:
 *  - Visibility-mask-driven meshing parity & pure mask-consumption cost (precomputed mask vs scalar loop)
 *  - Direct skylight column initialization parity & overhead of the two-pass Kotlin path vs single-pass scalar
 *  - Audio cubic soft-clip throughput (512-float stereo block)
 *  - Single-allocation reuse of BlockRegistry.opaqueLut across full registry re-bootstrap
 */
class Tdd0354PerKernelBenchmarkTest {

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
    fun `opaqueLut stays a single allocation across registry re-bootstrap`() {
        val before = BlockRegistry.opaqueLut
        val verBefore = BlockRegistry.opaqueLutVersion
        RegistryBootstrap.initialize(forceReinitialize = true)
        val after = BlockRegistry.opaqueLut
        assertSame("BlockRegistry.opaqueLut must reuse the single preallocated BooleanArray", before, after)
        assertTrue("opaqueLutVersion must advance after re-bootstrap", BlockRegistry.opaqueLutVersion > verBefore)
        assertTrue(after[BlockRegistry.STONE.id.toInt() and 0xFF])
    }

    @Test
    fun `benchmark meshing visibility mask consumption, direct skylight, and cubic soft-clip`() {
        val stone = BlockRegistry.STONE.id
        val glass = BlockRegistry.GLASS.id
        val torch = BlockRegistry.TORCH.id

        // Dense 14x14x14 opaque core + transparent/cross rim to stress interior face culling
        val world = World(1, 1, 1)
        val chunk = world.getChunk(0, 0, 0)!!
        for (y in 1..14) {
            for (z in 1..14) {
                for (x in 1..14) {
                    chunk.blocks[(y shl 8) or (z shl 4) or x] = stone
                }
            }
        }
        chunk.blocks[(15 shl 8) or (5 shl 4) or 5] = glass
        chunk.blocks[(15 shl 8) or (5 shl 4) or 6] = glass
        chunk.blocks[(15 shl 8) or (6 shl 4) or 5] = torch
        chunk.recalculateEmpty()

        val resolver = AtlasTileResolver { 1 }
        val scalarBuilder = ChunkGeometryBuilder()
        val maskBuilder = ChunkGeometryBuilder()

        // 1. Precomputed visibility mask (models native NEON prepass completing near-zero relative to meshing)
        val precomputedMask = ByteArray(Chunk.VOLUME)
        SimdDispatcher.buildChunkVisibilityMaskScalar(chunk.blocks, BlockRegistry.opaqueLut, precomputedMask)

        // Parity bridge using the precomputed mask (isolates consumer speedup on JVM)
        val precomputedBridge = object : SimdNativeBridge {
            override fun isCompiledIn(path: SimdPath): Boolean = true
            override fun deviceSupports(path: SimdPath): Boolean = true
            override fun buildChunkVisibilityMask(
                blocksBuffer: ByteBuffer, opaqueLutBuffer: ByteBuffer, outMaskBuffer: ByteBuffer, voxelCount: Int
            ): Boolean {
                outMaskBuffer.position(0)
                outMaskBuffer.put(precomputedMask, 0, voxelCount)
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
            override fun softClipAudioBuffer(samplesBuffer: ByteBuffer, sampleCount: Int): Boolean = false
            override fun testFrustumBatch(
                planesBuffer: ByteBuffer, minXBuffer: ByteBuffer, minYBuffer: ByteBuffer, minZBuffer: ByteBuffer,
                maxXBuffer: ByteBuffer, maxYBuffer: ByteBuffer, maxZBuffer: ByteBuffer, count: Int, outVisibleBuffer: ByteBuffer
            ): Boolean = false
        }

        // Verify parity first
        val scalarMesh = scalarBuilder.buildChunkGeometry(world, chunk, resolver)
        SimdDispatcher.nativeBridge = precomputedBridge
        assertTrue(SimdDispatcher.enable(null).isOk)
        assertTrue(SimdDispatcher.enable(SimdPath.MESHING_VISIBILITY_MASKS).isOk)
        val maskMesh = maskBuilder.buildChunkGeometry(world, chunk, resolver)
        assertEquals(scalarMesh.opaqueFacesCount, maskMesh.opaqueFacesCount)
        assertEquals(scalarMesh.culledFacesCount, maskMesh.culledFacesCount)
        assertEquals(scalarMesh.opaqueVertexFloatLength, maskMesh.opaqueVertexFloatLength)
        assertEquals(scalarMesh.cutoutFacesCount, maskMesh.cutoutFacesCount)
        assertEquals(scalarMesh.transparentFacesCount, maskMesh.transparentFacesCount)

        // Warmup (both paths warmed up before timing)
        repeat(150) {
            SimdDispatcher.disable(SimdPath.MESHING_VISIBILITY_MASKS)
            scalarBuilder.buildChunkGeometry(world, chunk, resolver)
            SimdDispatcher.enable(SimdPath.MESHING_VISIBILITY_MASKS)
            maskBuilder.buildChunkGeometry(world, chunk, resolver)
        }

        val rounds = 5
        val perRound = 80
        val iters = rounds * perRound
        var scalarMeshNs = 0L
        var maskMeshNs = 0L
        repeat(rounds) { r ->
            if (r % 2 == 0) {
                SimdDispatcher.disable(SimdPath.MESHING_VISIBILITY_MASKS)
                scalarMeshNs += measureNanoTime {
                    repeat(perRound) { scalarBuilder.buildChunkGeometry(world, chunk, resolver) }
                }
                SimdDispatcher.enable(SimdPath.MESHING_VISIBILITY_MASKS)
                maskMeshNs += measureNanoTime {
                    repeat(perRound) { maskBuilder.buildChunkGeometry(world, chunk, resolver) }
                }
            } else {
                SimdDispatcher.enable(SimdPath.MESHING_VISIBILITY_MASKS)
                maskMeshNs += measureNanoTime {
                    repeat(perRound) { maskBuilder.buildChunkGeometry(world, chunk, resolver) }
                }
                SimdDispatcher.disable(SimdPath.MESHING_VISIBILITY_MASKS)
                scalarMeshNs += measureNanoTime {
                    repeat(perRound) { scalarBuilder.buildChunkGeometry(world, chunk, resolver) }
                }
            }
        }
        // Pure scalar visibility mask prepass cost alone
        val maskOnlyBuf = ByteArray(Chunk.VOLUME)
        repeat(200) { SimdDispatcher.buildChunkVisibilityMaskScalar(chunk.blocks, BlockRegistry.opaqueLut, maskOnlyBuf) }
        val scalarMaskPrepassNs = measureNanoTime {
            repeat(iters) { SimdDispatcher.buildChunkVisibilityMaskScalar(chunk.blocks, BlockRegistry.opaqueLut, maskOnlyBuf) }
        }

        // 2. Direct skylight benchmark (scalar single-pass vs bridge-dispatched path)
        val lightEngine = LightEngine()
        val chunkLightScalar = world.getChunk(0, 0, 0)!!
        val worldSimd = World(1, 1, 1)
        val chunkLightSimd = worldSimd.getChunk(0, 0, 0)!!
        System.arraycopy(chunk.blocks, 0, chunkLightSimd.blocks, 0, Chunk.VOLUME)
        chunkLightSimd.recalculateEmpty()

        SimdDispatcher.disable(SimdPath.DIRECT_SKYLIGHT_INIT)
        lightEngine.initializeChunkLighting(chunkLightScalar, world)
        SimdDispatcher.enable(SimdPath.DIRECT_SKYLIGHT_INIT)
        lightEngine.initializeChunkLighting(chunkLightSimd, worldSimd)
        assertArrayEquals(chunkLightScalar.lightIntended, chunkLightSimd.lightIntended)

        val lightIters = 150
        SimdDispatcher.disable(SimdPath.DIRECT_SKYLIGHT_INIT)
        repeat(30) { lightEngine.initializeChunkLighting(chunkLightScalar, world) }
        val scalarLightNs = measureNanoTime {
            repeat(lightIters) { lightEngine.initializeChunkLighting(chunkLightScalar, world) }
        }
        SimdDispatcher.enable(SimdPath.DIRECT_SKYLIGHT_INIT)
        repeat(30) { lightEngine.initializeChunkLighting(chunkLightSimd, worldSimd) }
        val bridgeLightNs = measureNanoTime {
            repeat(lightIters) { lightEngine.initializeChunkLighting(chunkLightSimd, worldSimd) }
        }

        // 3. Cubic soft-clip scalar baseline (512-float stereo block = 256 frames)
        val audioBuf = FloatArray(512) { idx -> ((idx % 64) - 32) * 0.08f }
        val audioScratch = FloatArray(512)
        val audioIters = 2000
        repeat(200) {
            System.arraycopy(audioBuf, 0, audioScratch, 0, 512)
            SimdDispatcher.softClipAudioScalar(audioScratch, 512)
        }
        val audioNs = measureNanoTime {
            repeat(audioIters) {
                System.arraycopy(audioBuf, 0, audioScratch, 0, 512)
                SimdDispatcher.softClipAudioScalar(audioScratch, 512)
            }
        }

        val scalarMeshUs = scalarMeshNs / (iters * 1000.0)
        val maskMeshUs = maskMeshNs / (iters * 1000.0)
        val prepassOnlyUs = scalarMaskPrepassNs / (iters * 1000.0)
        val scalarLightUs = scalarLightNs / (lightIters * 1000.0)
        val bridgeLightUs = bridgeLightNs / (lightIters * 1000.0)
        val audioUs = audioNs / (audioIters * 1000.0)

        println(
            """
            |=== TDD-035.4 Per-Kernel JVM Benchmark Report ===
            |Meshing scalar (no mask):                  ${"%.2f".format(scalarMeshUs)} us/chunk
            |Meshing w/ precomputed mask bridge:        ${"%.2f".format(maskMeshUs)} us/chunk
            |Scalar visibility-mask prepass alone:      ${"%.2f".format(prepassOnlyUs)} us/chunk
            |Skylight init scalar (single-pass):        ${"%.2f".format(scalarLightUs)} us/chunk
            |Skylight init w/ scalar-mirror bridge:     ${"%.2f".format(bridgeLightUs)} us/chunk
            |Audio cubic soft-clip scalar (512 floats): ${"%.2f".format(audioUs)} us/block
            """.trimMargin()
        )
    }
}
