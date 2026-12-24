package com.nitrous.tessellate.simd

import com.nitrous.tessellate.api.ApiResult
import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.api.SimdCode
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.NativeBufferPool
import java.nio.ByteBuffer
import java.util.logging.Logger

/**
 * SIMD kernel paths in TDD-035d §3.3 implementation priority order.
 *
 * Explicitly NOT vectorized: BFS light propagation, entity physics, DDA raycasting, greedy merge.
 */
enum class SimdPath(
    val wireId: String,
    val displayName: String,
    val description: String,
    val cpuRequirement: String,
    val settingId: String,
    val referenceId: String,
    val isDeferred: Boolean = false
) {
    MESHING_VISIBILITY_MASKS(
        wireId = "meshing_visibility_masks",
        displayName = "SIMD: Meshing Visibility Masks",
        description = "Batch NEON chunk classification prepass (greedy merge stays scalar)",
        cpuRequirement = "arm64-neon",
        settingId = "tessellate:exp_simd_meshing_masks",
        referenceId = "Simd.meshingVisibilityMasks"
    ),
    DIRECT_SKYLIGHT_INIT(
        wireId = "direct_skylight_init",
        displayName = "SIMD: Direct Skylight Init",
        description = "Per-column NEON direct skylight initialization (BFS stays scalar)",
        cpuRequirement = "arm64-neon",
        settingId = "tessellate:exp_simd_direct_skylight",
        referenceId = "Simd.directSkylightInit"
    ),
    AUDIO_BULK_PROCESSING(
        wireId = "audio_bulk_processing",
        displayName = "SIMD: Audio Bulk Processing",
        description = "NEON bulk soft-clip and gain pass (voice loop stays scalar)",
        cpuRequirement = "arm64-neon",
        settingId = "tessellate:exp_simd_audio_bulk",
        referenceId = "Simd.audioBulkProcessing"
    ),
    BATCHED_FRUSTUM_TESTS(
        wireId = "batched_frustum_tests",
        displayName = "SIMD: Batched Frustum Tests",
        description = "NEON SoA AABB frustum culling batch pass",
        cpuRequirement = "arm64-neon",
        settingId = "tessellate:exp_simd_frustum_batch",
        referenceId = "Simd.batchedFrustumTests"
    ),
    BATCHED_TERRAIN_NOISE(
        wireId = "batched_terrain_noise",
        displayName = "SIMD: Batched Terrain Noise",
        description = "Deferred until meshing and lighting SIMD paths are benchmarked",
        cpuRequirement = "arm64-neon",
        settingId = "tessellate:exp_simd_terrain_noise",
        referenceId = "Simd.batchedTerrainNoise",
        isDeferred = true
    );

    companion object {
        fun fromWireId(raw: String?): SimdPath? {
            if (raw.isNullOrBlank()) return null
            val norm = raw.trim().lowercase()
            return entries.firstOrNull { it.wireId == norm || it.name.equals(norm, ignoreCase = true) }
        }
    }
}

/**
 * Per-kernel capability record returned by `simd.getCapability()` (TDD-035d §3.2).
 *
 * Availability is reported as a successful [QueryResult], never as a failure.
 */
data class SimdKernelCapability(
    val path: SimdPath,
    val compiledIn: Boolean,
    val deviceSupports: Boolean,
    val cpuRequirement: String = path.cpuRequirement,
    val reason: String? = null
) {
    val isAvailable: Boolean
        get() = compiledIn && deviceSupports

    fun unavailableReason(): String? = when {
        !compiledIn -> reason ?: "Native SIMD kernel is not compiled into this build."
        !deviceSupports -> reason ?: "CPU does not support required feature '$cpuRequirement'."
        else -> null
    }
}

/**
 * JNI bridge contract decoupling `:core` from Android native libraries.
 *
 * Native implementations MUST batch across meaningful chunks/buffers (never tiny rows)
 * and return `false` cleanly on failure so [SimdDispatcher] falls back to scalar Kotlin.
 */
interface SimdNativeBridge {
    fun isCompiledIn(path: SimdPath): Boolean
    fun deviceSupports(path: SimdPath): Boolean

    fun buildChunkVisibilityMask(
        blocksBuffer: ByteBuffer,
        opaqueLutBuffer: ByteBuffer,
        outMaskBuffer: ByteBuffer,
        voxelCount: Int
    ): Boolean

    fun computeDirectSkylightColumns(
        blocksBuffer: ByteBuffer,
        opaqueLutBuffer: ByteBuffer,
        outLightBuffer: ByteBuffer
    ): Boolean

    fun softClipAudioBuffer(
        samplesBuffer: ByteBuffer,
        sampleCount: Int
    ): Boolean

    fun testFrustumBatch(
        planesBuffer: ByteBuffer,
        minXBuffer: ByteBuffer,
        minYBuffer: ByteBuffer,
        minZBuffer: ByteBuffer,
        maxXBuffer: ByteBuffer,
        maxYBuffer: ByteBuffer,
        maxZBuffer: ByteBuffer,
        count: Int,
        outVisibleBuffer: ByteBuffer
    ): Boolean
}

/**
 * Central SIMD dispatch layer (TDD-035d §3.4).
 *
 * Rules:
 * - Scalar Kotlin kernels remain the correctness reference.
 * - Dispatch to native NEON only when `masterEnabled && perPathEnabled && compiledIn && deviceSupports`.
 * - Pooled direct buffers are borrowed from [directBufferPool] and ALWAYS returned in `finally`
 *   (no leaks, even if a native call throws or returns `false`).
 * - Never mandatory for world loading or rendering.
 */
object SimdDispatcher {
    private val LOGGER = Logger.getLogger("Tessellate.Simd")

    const val MASTER_SETTING_ID: String = "tessellate:exp_enable_simd"
    const val MASTER_REFERENCE_ID: String = "Simd.enableSimd"

    // Visibility mask bits emitted per voxel in Chunk.blocks (16x16x16 = 4096 bytes)
    const val MASK_NON_AIR: Int = 1 shl 0
    const val MASK_OPAQUE: Int = 1 shl 1
    const val MASK_EXPOSED_X_NEG: Int = 1 shl 2
    const val MASK_EXPOSED_X_POS: Int = 1 shl 3
    const val MASK_EXPOSED_Y_NEG: Int = 1 shl 4
    const val MASK_EXPOSED_Y_POS: Int = 1 shl 5
    const val MASK_EXPOSED_Z_NEG: Int = 1 shl 6
    const val MASK_EXPOSED_Z_POS: Int = 1 shl 7

    @Volatile
    var nativeBridge: SimdNativeBridge? = null

    @Volatile
    var directBufferPool: NativeBufferPool = NativeBufferPool(
        capacity = 8,
        defaultBufferBytes = 32_768
    ).apply { setEnabled(true) }

    @Volatile
    var masterEnabled: Boolean = false

    private val perPathEnabled = BooleanArray(SimdPath.entries.size)

    @Volatile
    var nativeDispatchCount: Long = 0L
        private set

    @Volatile
    var scalarFallbackCount: Long = 0L
        private set

    @Volatile
    var nativeFailureCount: Long = 0L
        private set

    @Volatile
    private var loggedFailureThisSession: Boolean = false

    fun resetStateForTest() {
        nativeBridge = null
        masterEnabled = false
        perPathEnabled.fill(false)
        nativeDispatchCount = 0L
        scalarFallbackCount = 0L
        nativeFailureCount = 0L
        loggedFailureThisSession = false
        directBufferPool = NativeBufferPool(
            capacity = 8,
            defaultBufferBytes = 32_768
        ).apply { setEnabled(true) }
    }

    fun isPathEnabled(path: SimdPath): Boolean = perPathEnabled[path.ordinal]

    fun setPathEnabled(path: SimdPath, enabled: Boolean) {
        perPathEnabled[path.ordinal] = enabled
    }

    fun isPathActive(path: SimdPath): Boolean {
        if (!masterEnabled || !perPathEnabled[path.ordinal] || path.isDeferred) return false
        val bridge = nativeBridge ?: return false
        return bridge.isCompiledIn(path) && bridge.deviceSupports(path)
    }

    fun isAnyKernelCompiledIn(): Boolean {
        val bridge = nativeBridge ?: return false
        return SimdPath.entries.any { bridge.isCompiledIn(it) }
    }

    fun isAnyKernelSupported(): Boolean {
        val bridge = nativeBridge ?: return false
        return SimdPath.entries.any { bridge.isCompiledIn(it) && bridge.deviceSupports(it) }
    }

    fun getCapability(path: SimdPath): QueryResult<SimdKernelCapability> {
        val bridge = nativeBridge
        val compiledIn = bridge?.isCompiledIn(path) ?: false
        val deviceSupports = if (compiledIn) bridge!!.deviceSupports(path) else false
        val reason = when {
            !compiledIn -> "Native SIMD kernel '${path.wireId}' is not compiled into this build."
            !deviceSupports -> "CPU does not support '${path.cpuRequirement}' for '${path.wireId}'."
            path.isDeferred -> "Kernel '${path.wireId}' is deferred pending meshing & lighting benchmarks."
            else -> null
        }
        return QueryResult.ok(
            SimdKernelCapability(
                path = path,
                compiledIn = compiledIn,
                deviceSupports = deviceSupports,
                cpuRequirement = path.cpuRequirement,
                reason = reason
            )
        )
    }

    fun getAllCapabilities(): QueryResult<List<SimdKernelCapability>> {
        val list = SimdPath.entries.map { path ->
            (getCapability(path) as QueryResult.Ok).value
        }
        return QueryResult.ok(list)
    }

    /**
     * Enables the master SIMD gate or a specific [SimdPath].
     * Returns availability-state codes ([SimdCode.NOT_COMPILED_IN], [SimdCode.NOT_SUPPORTED])
     * when native execution is unavailable.
     */
    fun enable(path: SimdPath? = null): ApiResult {
        if (path == null) {
            if (!isAnyKernelCompiledIn()) {
                masterEnabled = false
                return ApiResult.of(SimdCode.NOT_COMPILED_IN, "No native SIMD kernels are compiled into this build.")
            }
            if (!isAnyKernelSupported()) {
                masterEnabled = false
                return ApiResult.of(SimdCode.NOT_SUPPORTED, "This CPU does not support the compiled SIMD kernels.")
            }
            masterEnabled = true
            return ApiResult.OK
        }
        val cap = (getCapability(path) as QueryResult.Ok).value
        if (!cap.compiledIn) {
            perPathEnabled[path.ordinal] = false
            return ApiResult.of(SimdCode.NOT_COMPILED_IN, cap.unavailableReason())
        }
        if (!cap.deviceSupports) {
            perPathEnabled[path.ordinal] = false
            return ApiResult.of(SimdCode.NOT_SUPPORTED, cap.unavailableReason())
        }
        perPathEnabled[path.ordinal] = true
        return ApiResult.OK
    }

    fun disable(path: SimdPath? = null): ApiResult {
        if (path == null) {
            masterEnabled = false
        } else {
            perPathEnabled[path.ordinal] = false
        }
        return ApiResult.OK
    }

    // --- 1. Chunk Visibility Mask Prepass (batch boundary = entire 4096-voxel chunk) ---

    fun dispatchChunkVisibilityMask(
        blocks: ByteArray,
        opaqueLut: BooleanArray,
        outMask: ByteArray
    ): Boolean {
        val count = minOf(blocks.size, outMask.size)
        if (count == Chunk.VOLUME && isPathActive(SimdPath.MESHING_VISIBILITY_MASKS)) {
            val bridge = nativeBridge
            val pool = directBufferPool
            if (bridge != null) {
                var blocksBuf: ByteBuffer? = null
                var lutBuf: ByteBuffer? = null
                var outBuf: ByteBuffer? = null
                try {
                    blocksBuf = pool.borrowBuffer(count)
                    lutBuf = pool.borrowBuffer(256)
                    outBuf = pool.borrowBuffer(count)
                    if (blocksBuf != null && lutBuf != null && outBuf != null) {
                        blocksBuf.clear()
                        blocksBuf.put(blocks, 0, count)
                        blocksBuf.flip()

                        lutBuf.clear()
                        for (i in 0 until 256) {
                            lutBuf.put(if (i < opaqueLut.size && opaqueLut[i]) 1 else 0)
                        }
                        lutBuf.flip()

                        outBuf.clear()
                        outBuf.limit(count)
                        if (bridge.buildChunkVisibilityMask(blocksBuf, lutBuf, outBuf, count)) {
                            outBuf.position(0)
                            outBuf.get(outMask, 0, count)
                            nativeDispatchCount++
                            return true
                        }
                        recordNativeFailure("buildChunkVisibilityMask returned false")
                    }
                } catch (t: Throwable) {
                    recordNativeFailure("buildChunkVisibilityMask threw: ${t.message}")
                } finally {
                    blocksBuf?.let { pool.releaseBuffer(it) }
                    lutBuf?.let { pool.releaseBuffer(it) }
                    outBuf?.let { pool.releaseBuffer(it) }
                }
            }
        }
        buildChunkVisibilityMaskScalar(blocks, opaqueLut, outMask)
        scalarFallbackCount++
        return false
    }

    /** Scalar reference kernel: 1-byte per-voxel visibility & neighbor-exposure mask for a 16^3 chunk. */
    fun buildChunkVisibilityMaskScalar(
        blocks: ByteArray,
        opaqueLut: BooleanArray,
        outMask: ByteArray
    ) {
        val size = Chunk.SIZE
        val volume = minOf(blocks.size, outMask.size, Chunk.VOLUME)
        for (idx in 0 until volume) {
            val id = blocks[idx].toInt() and 0xFF
            if (id == 0) {
                outMask[idx] = 0
                continue
            }
            var mask = MASK_NON_AIR
            if (id < opaqueLut.size && opaqueLut[id]) {
                mask = mask or MASK_OPAQUE
            }
            val lx = idx and 15
            val lz = (idx shr 4) and 15
            val ly = (idx shr 8) and 15

            if (lx == 0 || !isOpaqueAt(blocks, opaqueLut, idx - 1)) mask = mask or MASK_EXPOSED_X_NEG
            if (lx == size - 1 || !isOpaqueAt(blocks, opaqueLut, idx + 1)) mask = mask or MASK_EXPOSED_X_POS
            if (ly == 0 || !isOpaqueAt(blocks, opaqueLut, idx - 256)) mask = mask or MASK_EXPOSED_Y_NEG
            if (ly == size - 1 || !isOpaqueAt(blocks, opaqueLut, idx + 256)) mask = mask or MASK_EXPOSED_Y_POS
            if (lz == 0 || !isOpaqueAt(blocks, opaqueLut, idx - 16)) mask = mask or MASK_EXPOSED_Z_NEG
            if (lz == size - 1 || !isOpaqueAt(blocks, opaqueLut, idx + 16)) mask = mask or MASK_EXPOSED_Z_POS
            outMask[idx] = mask.toByte()
        }
    }

    private fun isOpaqueAt(blocks: ByteArray, opaqueLut: BooleanArray, idx: Int): Boolean {
        val id = blocks[idx].toInt() and 0xFF
        return id < opaqueLut.size && opaqueLut[id]
    }

    // --- 2. Direct Skylight Column Initialization (BFS propagation stays scalar) ---

    fun dispatchDirectSkylightColumns(
        blocks: ByteArray,
        opaqueLut: BooleanArray,
        outLight: ByteArray
    ): Boolean {
        if (blocks.size >= Chunk.VOLUME && outLight.size >= Chunk.VOLUME && isPathActive(SimdPath.DIRECT_SKYLIGHT_INIT)) {
            val bridge = nativeBridge
            val pool = directBufferPool
            if (bridge != null) {
                var blocksBuf: ByteBuffer? = null
                var lutBuf: ByteBuffer? = null
                var outBuf: ByteBuffer? = null
                try {
                    blocksBuf = pool.borrowBuffer(Chunk.VOLUME)
                    lutBuf = pool.borrowBuffer(256)
                    outBuf = pool.borrowBuffer(Chunk.VOLUME)
                    if (blocksBuf != null && lutBuf != null && outBuf != null) {
                        blocksBuf.clear()
                        blocksBuf.put(blocks, 0, Chunk.VOLUME)
                        blocksBuf.flip()

                        lutBuf.clear()
                        for (i in 0 until 256) {
                            lutBuf.put(if (i < opaqueLut.size && opaqueLut[i]) 1 else 0)
                        }
                        lutBuf.flip()

                        outBuf.clear()
                        outBuf.limit(Chunk.VOLUME)
                        if (bridge.computeDirectSkylightColumns(blocksBuf, lutBuf, outBuf)) {
                            outBuf.position(0)
                            outBuf.get(outLight, 0, Chunk.VOLUME)
                            nativeDispatchCount++
                            return true
                        }
                        recordNativeFailure("computeDirectSkylightColumns returned false")
                    }
                } catch (t: Throwable) {
                    recordNativeFailure("computeDirectSkylightColumns threw: ${t.message}")
                } finally {
                    blocksBuf?.let { pool.releaseBuffer(it) }
                    lutBuf?.let { pool.releaseBuffer(it) }
                    outBuf?.let { pool.releaseBuffer(it) }
                }
            }
        }
        computeDirectSkylightColumnsScalar(blocks, opaqueLut, outLight)
        scalarFallbackCount++
        return false
    }

    /** Scalar reference kernel: top-down direct skylight (+16 lit, -16 occluded) per column. */
    fun computeDirectSkylightColumnsScalar(
        blocks: ByteArray,
        opaqueLut: BooleanArray,
        outLight: ByteArray
    ) {
        val lit = 16.toByte()
        val dark = (-16).toByte()
        for (z in 0 until Chunk.SIZE) {
            val zOff = z shl 4
            for (x in 0 until Chunk.SIZE) {
                var blocked = false
                for (y in Chunk.SIZE - 1 downTo 0) {
                    val idx = (y shl 8) or zOff or x
                    if (!blocked && isOpaqueAt(blocks, opaqueLut, idx)) {
                        blocked = true
                    }
                    outLight[idx] = if (blocked) dark else lit
                }
            }
        }
    }

    // --- 3. Audio Bulk Soft-Clip (voice-mixing loop stays scalar) ---

    fun dispatchSoftClipAudio(samples: FloatArray, sampleCount: Int): Boolean {
        val count = sampleCount.coerceIn(0, samples.size)
        if (count >= 16 && isPathActive(SimdPath.AUDIO_BULK_PROCESSING)) {
            val bridge = nativeBridge
            val pool = directBufferPool
            if (bridge != null) {
                var buf: ByteBuffer? = null
                try {
                    buf = pool.borrowBuffer(count * 4)
                    if (buf != null) {
                        val fv = buf.asFloatBuffer()
                        fv.clear()
                        fv.put(samples, 0, count)
                        fv.flip()
                        if (bridge.softClipAudioBuffer(buf, count)) {
                            fv.position(0)
                            fv.get(samples, 0, count)
                            nativeDispatchCount++
                            return true
                        }
                        recordNativeFailure("softClipAudioBuffer returned false")
                    }
                } catch (t: Throwable) {
                    recordNativeFailure("softClipAudioBuffer threw: ${t.message}")
                } finally {
                    buf?.let { pool.releaseBuffer(it) }
                }
            }
        }
        softClipAudioScalar(samples, count)
        scalarFallbackCount++
        return false
    }

    /** Scalar reference kernel: clamps interleaved PCM samples to `[-1.0f, 1.0f]`. */
    fun softClipAudioScalar(samples: FloatArray, sampleCount: Int) {
        val count = sampleCount.coerceIn(0, samples.size)
        for (i in 0 until count) {
            val s = samples[i]
            if (s > 1.0f) samples[i] = 1.0f else if (s < -1.0f) samples[i] = -1.0f
        }
    }

    // --- 4. Batched SoA Frustum AABB Tests ---

    fun dispatchFrustumBatch(
        planes: FloatArray,
        minX: FloatArray,
        minY: FloatArray,
        minZ: FloatArray,
        maxX: FloatArray,
        maxY: FloatArray,
        maxZ: FloatArray,
        count: Int,
        outVisible: ByteArray
    ): Boolean {
        if (count >= 4 && planes.size >= 24 && isPathActive(SimdPath.BATCHED_FRUSTUM_TESTS)) {
            val bridge = nativeBridge
            val pool = directBufferPool
            if (bridge != null) {
                var planesBuf: ByteBuffer? = null
                var minXBuf: ByteBuffer? = null
                var minYBuf: ByteBuffer? = null
                var minZBuf: ByteBuffer? = null
                var maxXBuf: ByteBuffer? = null
                var maxYBuf: ByteBuffer? = null
                var maxZBuf: ByteBuffer? = null
                var outBuf: ByteBuffer? = null
                try {
                    val fBytes = count * 4
                    planesBuf = pool.borrowBuffer(24 * 4)
                    minXBuf = pool.borrowBuffer(fBytes)
                    minYBuf = pool.borrowBuffer(fBytes)
                    minZBuf = pool.borrowBuffer(fBytes)
                    maxXBuf = pool.borrowBuffer(fBytes)
                    maxYBuf = pool.borrowBuffer(fBytes)
                    maxZBuf = pool.borrowBuffer(fBytes)
                    outBuf = pool.borrowBuffer(count)
                    if (planesBuf != null && minXBuf != null && minYBuf != null && minZBuf != null &&
                        maxXBuf != null && maxYBuf != null && maxZBuf != null && outBuf != null
                    ) {
                        stageFloats(planesBuf, planes, 24)
                        stageFloats(minXBuf, minX, count)
                        stageFloats(minYBuf, minY, count)
                        stageFloats(minZBuf, minZ, count)
                        stageFloats(maxXBuf, maxX, count)
                        stageFloats(maxYBuf, maxY, count)
                        stageFloats(maxZBuf, maxZ, count)
                        outBuf.clear()
                        outBuf.limit(count)
                        if (bridge.testFrustumBatch(
                                planesBuf, minXBuf, minYBuf, minZBuf,
                                maxXBuf, maxYBuf, maxZBuf, count, outBuf
                            )
                        ) {
                            outBuf.position(0)
                            outBuf.get(outVisible, 0, count)
                            nativeDispatchCount++
                            return true
                        }
                        recordNativeFailure("testFrustumBatch returned false")
                    }
                } catch (t: Throwable) {
                    recordNativeFailure("testFrustumBatch threw: ${t.message}")
                } finally {
                    planesBuf?.let { pool.releaseBuffer(it) }
                    minXBuf?.let { pool.releaseBuffer(it) }
                    minYBuf?.let { pool.releaseBuffer(it) }
                    minZBuf?.let { pool.releaseBuffer(it) }
                    maxXBuf?.let { pool.releaseBuffer(it) }
                    maxYBuf?.let { pool.releaseBuffer(it) }
                    maxZBuf?.let { pool.releaseBuffer(it) }
                    outBuf?.let { pool.releaseBuffer(it) }
                }
            }
        }
        testFrustumBatchScalar(planes, minX, minY, minZ, maxX, maxY, maxZ, count, outVisible)
        scalarFallbackCount++
        return false
    }

    /** Scalar reference kernel matching `Frustum.intersectsAabb` Gribb-Hartmann p-vertex math. */
    fun testFrustumBatchScalar(
        planes: FloatArray,
        minX: FloatArray,
        minY: FloatArray,
        minZ: FloatArray,
        maxX: FloatArray,
        maxY: FloatArray,
        maxZ: FloatArray,
        count: Int,
        outVisible: ByteArray
    ) {
        for (i in 0 until count) {
            val loX = minX[i]
            val loY = minY[i]
            val loZ = minZ[i]
            val hiX = maxX[i]
            val hiY = maxY[i]
            val hiZ = maxZ[i]
            var visible = 1.toByte()
            var offset = 0
            while (offset < 24) {
                val a = planes[offset]
                val b = planes[offset + 1]
                val c = planes[offset + 2]
                val d = planes[offset + 3]
                val px = if (a >= 0f) hiX else loX
                val py = if (b >= 0f) hiY else loY
                val pz = if (c >= 0f) hiZ else loZ
                if (a * px + b * py + c * pz + d < 0f) {
                    visible = 0.toByte()
                    break
                }
                offset += 4
            }
            outVisible[i] = visible
        }
    }

    private fun stageFloats(buf: ByteBuffer, src: FloatArray, count: Int) {
        val fv = buf.asFloatBuffer()
        fv.clear()
        fv.put(src, 0, count)
        fv.flip()
    }

    private fun recordNativeFailure(message: String) {
        nativeFailureCount++
        if (!loggedFailureThisSession) {
            loggedFailureThisSession = true
            LOGGER.warning("SIMD native dispatch failed; falling back to scalar Kotlin: $message")
        }
    }
}
