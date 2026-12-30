package com.nitrous.tessellate.simd

import com.nitrous.tessellate.api.ApiCodeCatalog
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.api.SimdCode
import com.nitrous.tessellate.api.WorldgenWriterCode
import com.nitrous.tessellate.graphics.Frustum
import com.nitrous.tessellate.optimization.OptimizationBenchmarkEvaluator
import com.nitrous.tessellate.optimization.OptimizationVerdict
import com.nitrous.tessellate.registry.RegistryBootstrap
import com.nitrous.tessellate.settings.ModSettingsIdNormalizer
import com.nitrous.tessellate.world.BlockRegistry
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.worldgen.PassWriteFilters
import com.nitrous.tessellate.worldgen.WorldgenBulkWriter
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Pure-JVM verification suite for TDD-035d:
 * - QueryResult data-return contract & hot-path getBlock out-param
 * - Global failure-code uniqueness & non-overlapping reserved ranges
 * - Namespace ID normalization & 128-char cap
 * - Per-kernel compiledIn / deviceSupports gates & availability states
 * - Native vs scalar parity across all 4 active SIMD batch kernels
 * - Pooled direct-buffer ownership & leak-free release on native failure
 * - Everything-benchmark integration for SIMD paths
 */
class Tdd035dSimdAndClarificationsTest {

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
    fun `query result exposes typed success and failure contracts`() {
        val ok = QueryResult.success("payload")
        assertTrue(ok.isOk)
        assertTrue(ok.isSuccess)
        assertFalse(ok.isFailure)
        assertEquals("payload", ok.valueOrNull)
        assertEquals("payload", (ok as QueryResult.Ok).data)

        val err = QueryResult.failure(SimdCode.UNKNOWN_PATH, "nope")
        assertTrue(err.isErr)
        assertTrue(err.isFailure)
        assertFalse(err.isSuccess)
        assertNull(err.valueOrNull)
        assertEquals(SimdCode.UNKNOWN_PATH.code, err.errorCode)
        assertEquals("nope", err.errorDetail)
    }

    @Test
    fun `global failure code catalog has zero collisions and non-overlapping ranges`() {
        val seenCodes = HashMap<Int, String>()
        val domains = ApiCodeCatalog.ALL_DOMAINS
        for (i in domains.indices) {
            val d1 = domains[i]
            for (j in i + 1 until domains.size) {
                val d2 = domains[j]
                val overlaps = d1.reservedRange.first <= d2.reservedRange.last &&
                    d2.reservedRange.first <= d1.reservedRange.last
                assertFalse("Domain ranges overlap: ${d1.domainName} and ${d2.domainName}", overlaps)
            }
            for (entry in d1.entries) {
                assertTrue(
                    "Code ${entry.code} (${entry}) outside domain ${d1.domainName} range ${d1.reservedRange}",
                    entry.code in d1.reservedRange
                )
                val prev = seenCodes.put(entry.code, "${d1.domainName}.${(entry as Enum<*>).name}")
                assertNull("Duplicate failure code ${entry.code} between $prev and ${d1.domainName}.${entry.name}", prev)
            }
        }
        assertTrue(seenCodes.size >= 30)
    }

    @Test
    fun `namespace validation enforces lowercase charset separator and 128 char cap`() {
        assertEquals("my_mod:valid_id-1", ModSettingsIdNormalizer.normalizeFullId("My_Mod:Valid_Id-1"))
        assertNull(ModSettingsIdNormalizer.normalizeFullId("missing_colon"))
        assertNull(ModSettingsIdNormalizer.normalizeFullId("a:b:c"))
        val ok128 = "a:" + "x".repeat(126)
        assertEquals(128, ModSettingsIdNormalizer.normalizeFullId(ok128)?.length)
        val tooLong129 = "a:" + "x".repeat(127)
        assertNull(ModSettingsIdNormalizer.normalizeFullId(tooLong129))
    }

    @Test
    fun `hot path getBlock out-param populates reusable holder and returns bare int code`() {
        val world = World(1, 1, 1)
        val chunk = world.getChunk(0, 0, 0) ?: Chunk(0, 0, 0)
        val stone = BlockRegistry.get("tessellate:stone")!!
        chunk.blocks[(2 shl 8) or (3 shl 4) or 4] = stone.id
        chunk.setStructureBlock(4, 2, 3, true)

        val writer = WorldgenBulkWriter()
        writer.beginChunkPass(world, chunk, budgetLimit = 64, filters = PassWriteFilters())
        val out = WorldgenBulkWriter.BlockQueryOut()

        assertEquals(0, writer.getBlock(4L, 2L, 3L, out))
        assertEquals(4L, out.x)
        assertEquals(2L, out.y)
        assertEquals(3L, out.z)
        assertEquals("tessellate:stone", out.blockId)
        assertEquals(stone.id.toInt(), out.numericId.toInt())
        assertTrue(out.isStructure)
        assertTrue(out.isProtected)

        // Reuse same holder for out-of-bounds call
        assertEquals(WorldgenWriterCode.OUT_OF_BOUNDS.code, writer.getBlock(99L, 0L, 0L, out))
        assertEquals("", out.blockId)
        assertFalse(out.isStructure)
    }

    @Test
    fun `simd per-kernel capability gates distinguish NOT_COMPILED_IN and NOT_SUPPORTED`() {
        // No bridge -> compiledIn = false
        val qUncompiled = SimdDispatcher.getCapability(SimdPath.MESHING_VISIBILITY_MASKS)
        assertTrue(qUncompiled.isSuccess)
        val cap0 = (qUncompiled as QueryResult.Ok).data
        assertFalse(cap0.compiledIn)
        assertFalse(cap0.deviceSupports)
        assertEquals(SimdCode.NOT_COMPILED_IN.code, SimdDispatcher.enable(null).code)
        assertEquals(SimdCode.NOT_COMPILED_IN.code, SimdDispatcher.enable(SimdPath.AUDIO_BULK_PROCESSING).code)

        // Per-kernel bridge: meshing compiled + supported, skylight compiled + NOT supported, audio NOT compiled
        SimdDispatcher.nativeBridge = fakeBridge(
            compiled = setOf(SimdPath.MESHING_VISIBILITY_MASKS, SimdPath.DIRECT_SKYLIGHT_INIT),
            supported = setOf(SimdPath.MESHING_VISIBILITY_MASKS)
        )
        assertEquals(ApiResultCode.OK.code, SimdDispatcher.enable(null).code)
        // Master gate does NOT force per-path toggles on
        assertFalse(SimdDispatcher.isPathEnabled(SimdPath.MESHING_VISIBILITY_MASKS))
        assertFalse(SimdDispatcher.isPathActive(SimdPath.MESHING_VISIBILITY_MASKS))

        assertEquals(ApiResultCode.OK.code, SimdDispatcher.enable(SimdPath.MESHING_VISIBILITY_MASKS).code)
        assertTrue(SimdDispatcher.isPathActive(SimdPath.MESHING_VISIBILITY_MASKS))
        assertEquals(SimdCode.NOT_SUPPORTED.code, SimdDispatcher.enable(SimdPath.DIRECT_SKYLIGHT_INIT).code)
        assertEquals(SimdCode.NOT_COMPILED_IN.code, SimdDispatcher.enable(SimdPath.AUDIO_BULK_PROCESSING).code)
    }

    @Test
    fun `simd native dispatch matches scalar parity and never leaks pooled direct buffers on failure`() {
        val pool = SimdDispatcher.directBufferPool
        assertEquals("SIMD pool must allocate 0 bytes while disabled", 0L, pool.trackedDirectBytes)

        // Install bridge that mirrors scalar kernels through direct buffers
        SimdDispatcher.nativeBridge = fakeBridge(
            compiled = SimdPath.entries.toSet(),
            supported = SimdPath.entries.toSet()
        )
        assertTrue(SimdDispatcher.enable(null).isOk)
        val initialAvailable = pool.availableCount
        assertTrue(initialAvailable > 0)
        assertTrue(SimdDispatcher.enable(SimdPath.MESHING_VISIBILITY_MASKS).isOk)
        assertTrue(SimdDispatcher.enable(SimdPath.DIRECT_SKYLIGHT_INIT).isOk)
        assertTrue(SimdDispatcher.enable(SimdPath.AUDIO_BULK_PROCESSING).isOk)
        assertTrue(SimdDispatcher.enable(SimdPath.BATCHED_FRUSTUM_TESTS).isOk)

        // 1. Visibility masks parity
        val blocks = ByteArray(Chunk.VOLUME) { idx -> if (idx % 17 == 0) 1 else 0 }
        val opaqueLut = BooleanArray(256) { it == 1 }
        val scalarMask = ByteArray(Chunk.VOLUME)
        val nativeMask = ByteArray(Chunk.VOLUME)
        SimdDispatcher.buildChunkVisibilityMaskScalar(blocks, opaqueLut, scalarMask)
        assertTrue(SimdDispatcher.dispatchChunkVisibilityMask(blocks, opaqueLut, nativeMask))
        assertArrayEquals(scalarMask, nativeMask)
        assertEquals(initialAvailable, pool.availableCount)

        // 2. Direct skylight parity
        val scalarLight = ByteArray(Chunk.VOLUME)
        val nativeLight = ByteArray(Chunk.VOLUME)
        SimdDispatcher.computeDirectSkylightColumnsScalar(blocks, opaqueLut, scalarLight)
        assertTrue(SimdDispatcher.dispatchDirectSkylightColumns(blocks, opaqueLut, nativeLight))
        assertArrayEquals(scalarLight, nativeLight)
        assertEquals(initialAvailable, pool.availableCount)

        // 3. Audio soft-clip parity
        val scalarAudio = FloatArray(64) { i -> (i - 32) * 0.1f }
        val nativeAudio = scalarAudio.copyOf()
        SimdDispatcher.softClipAudioScalar(scalarAudio, scalarAudio.size)
        assertTrue(SimdDispatcher.dispatchSoftClipAudio(nativeAudio, nativeAudio.size))
        assertArrayEquals(scalarAudio, nativeAudio, 1e-6f)
        assertEquals(initialAvailable, pool.availableCount)

        // 4. Batched frustum parity
        val frustum = Frustum()
        val identity = FloatArray(16).apply { this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f }
        frustum.extractPlanes(identity)
        val minX = floatArrayOf(-0.5f, 5f, -0.2f, -2f, 0f, -0.1f)
        val minY = floatArrayOf(-0.5f, 0f, -0.2f, -2f, 5f, -0.1f)
        val minZ = floatArrayOf(-0.5f, 0f, -0.2f, -2f, 0f, 10f)
        val maxX = floatArrayOf(0.5f, 6f, 0.2f, 2f, 1f, 0.1f)
        val maxY = floatArrayOf(0.5f, 1f, 0.2f, 2f, 6f, 0.1f)
        val maxZ = floatArrayOf(0.5f, 1f, 0.2f, 2f, 1f, 12f)
        val outBatch = ByteArray(6)
        frustum.intersectsAabbBatch(minX, minY, minZ, maxX, maxY, maxZ, 6, outBatch)
        for (i in 0 until 6) {
            val expected: Byte = if (frustum.intersectsAabb(minX[i], minY[i], minZ[i], maxX[i], maxY[i], maxZ[i])) 1 else 0
            assertEquals("Frustum mismatch at index $i", expected, outBatch[i])
        }
        assertEquals(initialAvailable, pool.availableCount)

        // 5. Native failure path falls back cleanly to scalar and returns ALL buffers to pool
        SimdDispatcher.nativeBridge = fakeBridge(
            compiled = SimdPath.entries.toSet(),
            supported = SimdPath.entries.toSet(),
            failCalls = true
        )
        val fallbackAudio = FloatArray(32) { 2.5f }
        assertFalse(SimdDispatcher.dispatchSoftClipAudio(fallbackAudio, fallbackAudio.size))
        assertEquals(1.0f, fallbackAudio[0], 1e-6f)
        assertTrue(SimdDispatcher.nativeFailureCount >= 1L)
        assertEquals("Pool must not leak buffers after native exception", initialAvailable, pool.availableCount)
    }

    @Test
    fun `everything benchmark includes all SIMD paths and rejects parity mismatch`() {
        val allPaths = OptimizationBenchmarkEvaluator.listEverythingBenchmarkPaths()
        for (p in SimdPath.entries) {
            assertTrue("Missing simd.${p.wireId} in everything benchmark", allPaths.contains("simd.${p.wireId}"))
        }
        val badParity = OptimizationBenchmarkEvaluator.evaluateSimdPath(
            path = SimdPath.MESHING_VISIBILITY_MASKS,
            scalarMicros = 100.0,
            nativeMicros = 40.0,
            parityOk = false
        )
        assertEquals(OptimizationVerdict.REJECTED, badParity.verdict)

        val win = OptimizationBenchmarkEvaluator.evaluateSimdPath(
            path = SimdPath.AUDIO_BULK_PROCESSING,
            scalarMicros = 100.0,
            nativeMicros = 70.0,
            parityOk = true
        )
        assertEquals(OptimizationVerdict.ACCEPTED, win.verdict)
        assertNotNull(win.metricSummary)
    }

    private fun fakeBridge(
        compiled: Set<SimdPath>,
        supported: Set<SimdPath>,
        failCalls: Boolean = false
    ): SimdNativeBridge = object : SimdNativeBridge {
        override fun isCompiledIn(path: SimdPath): Boolean = compiled.contains(path)
        override fun deviceSupports(path: SimdPath): Boolean = supported.contains(path)

        override fun buildChunkVisibilityMask(
            blocksBuffer: ByteBuffer,
            opaqueLutBuffer: ByteBuffer,
            outMaskBuffer: ByteBuffer,
            voxelCount: Int
        ): Boolean {
            if (failCalls) throw RuntimeException("Simulated native failure")
            val blocks = ByteArray(voxelCount).also { blocksBuffer.position(0); it.let { arr -> blocksBuffer.get(arr) } }
            val lutBytes = ByteArray(256).also { opaqueLutBuffer.position(0); opaqueLutBuffer.get(it) }
            val lut = BooleanArray(256) { lutBytes[it].toInt() != 0 }
            val out = ByteArray(voxelCount)
            SimdDispatcher.buildChunkVisibilityMaskScalar(blocks, lut, out)
            outMaskBuffer.position(0)
            outMaskBuffer.put(out)
            return true
        }

        override fun computeDirectSkylightColumns(
            blocksBuffer: ByteBuffer,
            opaqueLutBuffer: ByteBuffer,
            outLightBuffer: ByteBuffer
        ): Boolean {
            if (failCalls) return false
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
            if (failCalls) throw RuntimeException("Simulated audio native failure")
            val fv = samplesBuffer.asFloatBuffer()
            val arr = FloatArray(sampleCount)
            fv.position(0)
            fv.get(arr)
            SimdDispatcher.softClipAudioScalar(arr, sampleCount)
            fv.position(0)
            fv.put(arr)
            return true
        }

        override fun testFrustumBatch(
            planesBuffer: ByteBuffer,
            minXBuffer: ByteBuffer,
            minYBuffer: ByteBuffer,
            minZBuffer: ByteBuffer,
            maxXBuffer: ByteBuffer,
            maxYBuffer: ByteBuffer,
            maxZBuffer: ByteBuffer,
            count: Int,
            outVisibleBuffer: ByteBuffer
        ): Boolean {
            if (failCalls) return false
            fun readFloats(b: ByteBuffer, n: Int): FloatArray =
                FloatArray(n).also { b.asFloatBuffer().apply { position(0); get(it) } }
            val out = ByteArray(count)
            SimdDispatcher.testFrustumBatchScalar(
                readFloats(planesBuffer, 24),
                readFloats(minXBuffer, count),
                readFloats(minYBuffer, count),
                readFloats(minZBuffer, count),
                readFloats(maxXBuffer, count),
                readFloats(maxYBuffer, count),
                readFloats(maxZBuffer, count),
                count,
                out
            )
            outVisibleBuffer.position(0)
            outVisibleBuffer.put(out)
            return true
        }
    }
}
