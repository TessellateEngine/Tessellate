package com.nitrous.tessellate.simd

import com.nitrous.tessellate.BuildConfig
import java.nio.ByteBuffer

/**
 * Android JNI implementation of [SimdNativeBridge] (TDD-035d §3.2–§3.4).
 *
 * Honestly reports `compiledIn = false` on builds compiled without NDK/CMake
 * (`BuildConfig.HAS_NATIVE_SIMD == false`) or whenever `libtessellate_simd.so` cannot load.
 */
object NativeSimdBridge : SimdNativeBridge {

    private val libraryLoaded: Boolean = try {
        if (BuildConfig.HAS_NATIVE_SIMD) {
            System.loadLibrary("tessellate_simd")
            true
        } else {
            false
        }
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    override fun isCompiledIn(path: SimdPath): Boolean {
        if (!libraryLoaded) return false
        return try {
            nativeIsCompiledIn(path.ordinal)
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    override fun deviceSupports(path: SimdPath): Boolean {
        if (!libraryLoaded) return false
        return try {
            nativeDeviceSupports(path.ordinal)
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    override fun buildChunkVisibilityMask(
        blocksBuffer: ByteBuffer,
        opaqueLutBuffer: ByteBuffer,
        outMaskBuffer: ByteBuffer,
        voxelCount: Int
    ): Boolean {
        if (!libraryLoaded) return false
        return nativeBuildChunkVisibilityMask(blocksBuffer, opaqueLutBuffer, outMaskBuffer, voxelCount)
    }

    override fun computeDirectSkylightColumns(
        blocksBuffer: ByteBuffer,
        opaqueLutBuffer: ByteBuffer,
        outLightBuffer: ByteBuffer
    ): Boolean {
        if (!libraryLoaded) return false
        return nativeComputeDirectSkylightColumns(blocksBuffer, opaqueLutBuffer, outLightBuffer)
    }

    override fun softClipAudioBuffer(
        samplesBuffer: ByteBuffer,
        sampleCount: Int
    ): Boolean {
        if (!libraryLoaded) return false
        return nativeSoftClipAudioBuffer(samplesBuffer, sampleCount)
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
        if (!libraryLoaded) return false
        return nativeTestFrustumBatch(
            planesBuffer, minXBuffer, minYBuffer, minZBuffer,
            maxXBuffer, maxYBuffer, maxZBuffer, count, outVisibleBuffer
        )
    }

    @JvmStatic
    private external fun nativeIsCompiledIn(pathOrdinal: Int): Boolean

    @JvmStatic
    private external fun nativeDeviceSupports(pathOrdinal: Int): Boolean

    @JvmStatic
    private external fun nativeBuildChunkVisibilityMask(
        blocksBuf: ByteBuffer,
        lutBuf: ByteBuffer,
        outMaskBuf: ByteBuffer,
        voxelCount: Int
    ): Boolean

    @JvmStatic
    private external fun nativeComputeDirectSkylightColumns(
        blocksBuf: ByteBuffer,
        lutBuf: ByteBuffer,
        outLightBuf: ByteBuffer
    ): Boolean

    @JvmStatic
    private external fun nativeSoftClipAudioBuffer(
        samplesBuf: ByteBuffer,
        sampleCount: Int
    ): Boolean

    @JvmStatic
    private external fun nativeTestFrustumBatch(
        planesBuf: ByteBuffer,
        minXBuf: ByteBuffer,
        minYBuf: ByteBuffer,
        minZBuf: ByteBuffer,
        maxXBuf: ByteBuffer,
        maxYBuf: ByteBuffer,
        maxZBuf: ByteBuffer,
        count: Int,
        outVisibleBuf: ByteBuffer
    ): Boolean

    fun isKarmiScannerAvailable(): Boolean {
        if (!libraryLoaded) return false
        return try {
            nativeKarmiScannerAvailable()
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    val karmiByteScanner: com.nitrous.tessellate.karmi.simd.KarmiByteScanner =
        object : com.nitrous.tessellate.karmi.simd.KarmiByteScanner {
            override fun skipWhitespace(bytes: ByteArray, start: Int, end: Int): Int {
                if (!libraryLoaded) return com.nitrous.tessellate.karmi.simd.ScalarKarmiByteScanner.skipWhitespace(bytes, start, end)
                val res = nativeKarmiSkipWhitespace(bytes, start, end)
                return if (res >= 0) res else com.nitrous.tessellate.karmi.simd.ScalarKarmiByteScanner.skipWhitespace(bytes, start, end)
            }

            override fun findStringStop(bytes: ByteArray, start: Int, end: Int): Int {
                if (!libraryLoaded) return com.nitrous.tessellate.karmi.simd.ScalarKarmiByteScanner.findStringStop(bytes, start, end)
                val res = nativeKarmiFindStringStop(bytes, start, end)
                return if (res >= 0) res else com.nitrous.tessellate.karmi.simd.ScalarKarmiByteScanner.findStringStop(bytes, start, end)
            }

            override fun findNextStructural(bytes: ByteArray, start: Int, end: Int): Int {
                if (!libraryLoaded) return com.nitrous.tessellate.karmi.simd.ScalarKarmiByteScanner.findNextStructural(bytes, start, end)
                val res = nativeKarmiFindNextStructural(bytes, start, end)
                return if (res >= 0) res else com.nitrous.tessellate.karmi.simd.ScalarKarmiByteScanner.findNextStructural(bytes, start, end)
            }

            override fun scanDigits(bytes: ByteArray, start: Int, end: Int): Int {
                if (!libraryLoaded) return com.nitrous.tessellate.karmi.simd.ScalarKarmiByteScanner.scanDigits(bytes, start, end)
                val res = nativeKarmiScanDigits(bytes, start, end)
                return if (res >= 0) res else com.nitrous.tessellate.karmi.simd.ScalarKarmiByteScanner.scanDigits(bytes, start, end)
            }

            override fun parseLongFast(bytes: ByteArray, start: Int, end: Int, outResult: LongArray): Boolean =
                com.nitrous.tessellate.karmi.simd.ScalarKarmiByteScanner.parseLongFast(bytes, start, end, outResult)
        }

    @JvmStatic
    private external fun nativeKarmiScannerAvailable(): Boolean

    @JvmStatic
    private external fun nativeKarmiSkipWhitespace(bytes: ByteArray, start: Int, end: Int): Int

    @JvmStatic
    private external fun nativeKarmiFindStringStop(bytes: ByteArray, start: Int, end: Int): Int

    @JvmStatic
    private external fun nativeKarmiFindNextStructural(bytes: ByteArray, start: Int, end: Int): Int

    @JvmStatic
    private external fun nativeKarmiScanDigits(bytes: ByteArray, start: Int, end: Int): Int
}
