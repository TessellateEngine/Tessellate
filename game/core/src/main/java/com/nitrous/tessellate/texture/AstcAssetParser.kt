package com.nitrous.tessellate.texture

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Standard 16-byte `.astc` container parser and validator (Khronos / ARM `astcenc` format).
 *
 * Header layout (little-endian):
 * - Bytes `0..3`: Magic (`0x13, 0xAB, 0xA1, 0x5C`)
 * - Bytes `4..6`: `blockDimX`, `blockDimY`, `blockDimZ`
 * - Bytes `7..9`: `xSize` (24-bit unsigned)
 * - Bytes `10..12`: `ySize` (24-bit unsigned)
 * - Bytes `13..15`: `zSize` (24-bit unsigned)
 */
data class ParsedAstcTexture(
    val width: Int,
    val height: Int,
    val depth: Int,
    val blockWidth: Int,
    val blockHeight: Int,
    val blockDepth: Int,
    val glInternalFormat: Int,
    val payloadBytes: ByteArray
) {
    fun toDirectPayloadBuffer(): ByteBuffer {
        return ByteBuffer.allocateDirect(payloadBytes.size)
            .order(ByteOrder.nativeOrder())
            .apply {
                put(payloadBytes)
                position(0)
            }
    }
}

sealed class AstcParseResult {
    data class Success(val texture: ParsedAstcTexture) : AstcParseResult()
    data class Invalid(val reason: String) : AstcParseResult()
}

object AstcAssetParser {
    const val HEADER_SIZE_BYTES = 16
    const val BYTES_PER_BLOCK = 16

    const val EXT_KHR_ASTC_LDR = "GL_KHR_texture_compression_astc_ldr"
    const val ASTC_MAGIC_0: Byte = 0x13
    const val ASTC_MAGIC_1: Byte = 0xAB.toByte()
    const val ASTC_MAGIC_2: Byte = 0xA1.toByte()
    const val ASTC_MAGIC_3: Byte = 0x5C

    private val BLOCK_DIM_TO_GL_RGBA_FORMAT: Map<Pair<Int, Int>, Int> = mapOf(
        (4 to 4) to 0x93B0,
        (5 to 4) to 0x93B1,
        (5 to 5) to 0x93B2,
        (6 to 5) to 0x93B3,
        (6 to 6) to 0x93B4,
        (8 to 5) to 0x93B5,
        (8 to 6) to 0x93B6,
        (8 to 8) to 0x93B7,
        (10 to 5) to 0x93B8,
        (10 to 6) to 0x93B9,
        (10 to 8) to 0x93BA,
        (10 to 10) to 0x93BB,
        (12 to 10) to 0x93BC,
        (12 to 12) to 0x93BD
    )

    fun isAstcLdrSupported(extensionsString: String?): Boolean {
        if (extensionsString.isNullOrBlank()) return false
        return extensionsString.contains(EXT_KHR_ASTC_LDR, ignoreCase = true)
    }

    fun resolveGlInternalFormat(blockWidth: Int, blockHeight: Int): Int? {
        return BLOCK_DIM_TO_GL_RGBA_FORMAT[blockWidth to blockHeight]
    }

    fun parse(rawBytes: ByteArray): AstcParseResult {
        if (rawBytes.size < HEADER_SIZE_BYTES) {
            return AstcParseResult.Invalid("File smaller than 16-byte ASTC header (${rawBytes.size} bytes)")
        }
        if (rawBytes[0] != ASTC_MAGIC_0 ||
            rawBytes[1] != ASTC_MAGIC_1 ||
            rawBytes[2] != ASTC_MAGIC_2 ||
            rawBytes[3] != ASTC_MAGIC_3
        ) {
            return AstcParseResult.Invalid("Invalid ASTC magic bytes")
        }

        val blockW = rawBytes[4].toInt() and 0xFF
        val blockH = rawBytes[5].toInt() and 0xFF
        val blockD = rawBytes[6].toInt() and 0xFF
        if (blockD != 1) {
            return AstcParseResult.Invalid("Unsupported 3D ASTC block depth $blockD")
        }

        val glFormat = resolveGlInternalFormat(blockW, blockH)
            ?: return AstcParseResult.Invalid("Unsupported ASTC block footprint ${blockW}x${blockH}")

        val width = readUint24(rawBytes, 7)
        val height = readUint24(rawBytes, 10)
        val depth = readUint24(rawBytes, 13)
        if (width <= 0 || height <= 0 || depth != 1) {
            return AstcParseResult.Invalid("Invalid ASTC texture dimensions ${width}x${height}x${depth}")
        }

        val blocksX = ((width + blockW - 1).toLong()) / blockW.toLong()
        val blocksY = ((height + blockH - 1).toLong()) / blockH.toLong()
        val expectedPayloadLong = blocksX * blocksY * BYTES_PER_BLOCK.toLong()
        if (expectedPayloadLong <= 0L || expectedPayloadLong > Int.MAX_VALUE.toLong()) {
            return AstcParseResult.Invalid("ASTC payload size overflow ($expectedPayloadLong bytes)")
        }
        val expectedPayloadBytes = expectedPayloadLong.toInt()
        val actualPayloadBytes = rawBytes.size - HEADER_SIZE_BYTES
        if (actualPayloadBytes != expectedPayloadBytes) {
            return AstcParseResult.Invalid(
                "ASTC payload size mismatch: expected $expectedPayloadBytes bytes for ${width}x${height}@${blockW}x${blockH}, got $actualPayloadBytes"
            )
        }

        val payload = rawBytes.copyOfRange(HEADER_SIZE_BYTES, rawBytes.size)
        return AstcParseResult.Success(
            ParsedAstcTexture(
                width = width,
                height = height,
                depth = depth,
                blockWidth = blockW,
                blockHeight = blockH,
                blockDepth = blockD,
                glInternalFormat = glFormat,
                payloadBytes = payload
            )
        )
    }

    private fun readUint24(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16)
    }
}
