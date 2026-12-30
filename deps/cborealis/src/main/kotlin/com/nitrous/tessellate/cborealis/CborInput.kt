package com.nitrous.tessellate.cborealis

import java.io.IOException
import java.io.InputStream

open class CborException : Exception {
    constructor(message: String) : super(message)
    constructor(cause: Throwable) : super(cause)
    constructor(message: String, cause: Throwable) : super(message, cause)
}

/**
 * Shared byte input abstraction for [CborDecoder] with two backends (TDD-035.8 §3.2 #2):
 * - [ByteArrayCborInput]: direct zero-copy index over an in-memory `ByteArray`.
 * - [BufferedStreamCborInput]: chunk-buffered wrapper over an `InputStream` (no per-byte `read()`).
 */
interface CborInput {
    /** Reads next unsigned byte (`0..255`), or `-1` on EOF. */
    @Throws(IOException::class)
    fun readByte(): Int

    /** Reads exact [length] bytes into [dest] starting at [offset]. Throws [CborException] on EOF. */
    @Throws(IOException::class, CborException::class)
    fun readFully(dest: ByteArray, offset: Int, length: Int)

    /** Reads a big-endian 16-bit unsigned integer. */
    @Throws(IOException::class, CborException::class)
    fun readU16(): Int

    /** Reads a big-endian 32-bit unsigned integer as `Long`. */
    @Throws(IOException::class, CborException::class)
    fun readU32(): Long

    /** Reads a big-endian 64-bit integer (unsigned CBOR argument). */
    @Throws(IOException::class, CborException::class)
    fun readU64(): Long
}

class ByteArrayCborInput(
    private val data: ByteArray,
    private var pos: Int = 0,
    private val end: Int = data.size
) : CborInput {
    override fun readByte(): Int = if (pos < end) data[pos++].toInt() and 0xFF else -1

    override fun readFully(dest: ByteArray, offset: Int, length: Int) {
        if (length == 0) return
        if (length < 0 || pos + length > end) {
            throw CborException("Unexpected EOF: requested $length bytes, only ${end - pos} remaining")
        }
        System.arraycopy(data, pos, dest, offset, length)
        pos += length
    }

    override fun readU16(): Int {
        if (pos + 2 > end) throw CborException("Unexpected EOF reading u16")
        val v = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
        pos += 2
        return v
    }

    override fun readU32(): Long {
        if (pos + 4 > end) throw CborException("Unexpected EOF reading u32")
        val v = ((data[pos].toLong() and 0xFFL) shl 24) or
            ((data[pos + 1].toLong() and 0xFFL) shl 16) or
            ((data[pos + 2].toLong() and 0xFFL) shl 8) or
            (data[pos + 3].toLong() and 0xFFL)
        pos += 4
        return v
    }

    override fun readU64(): Long {
        if (pos + 8 > end) throw CborException("Unexpected EOF reading u64")
        val v = ((data[pos].toLong() and 0xFFL) shl 56) or
            ((data[pos + 1].toLong() and 0xFFL) shl 48) or
            ((data[pos + 2].toLong() and 0xFFL) shl 40) or
            ((data[pos + 3].toLong() and 0xFFL) shl 32) or
            ((data[pos + 4].toLong() and 0xFFL) shl 24) or
            ((data[pos + 5].toLong() and 0xFFL) shl 16) or
            ((data[pos + 6].toLong() and 0xFFL) shl 8) or
            (data[pos + 7].toLong() and 0xFFL)
        pos += 8
        return v
    }

    fun position(): Int = pos
}

class BufferedStreamCborInput(
    private val stream: InputStream,
    bufferSize: Int = 8192
) : CborInput {
    private val buffer = ByteArray(maxOf(64, bufferSize))
    private var pos = 0
    private var limit = 0

    private fun refill(): Boolean {
        if (pos < limit) return true
        pos = 0
        limit = stream.read(buffer, 0, buffer.size)
        return limit > 0
    }

    override fun readByte(): Int {
        if (!refill()) return -1
        return buffer[pos++].toInt() and 0xFF
    }

    override fun readFully(dest: ByteArray, offset: Int, length: Int) {
        if (length == 0) return
        if (length < 0) throw CborException("Negative length: $length")
        var remaining = length
        var outOff = offset
        while (remaining > 0) {
            val avail = limit - pos
            if (avail > 0) {
                val copy = minOf(avail, remaining)
                System.arraycopy(buffer, pos, dest, outOff, copy)
                pos += copy
                outOff += copy
                remaining -= copy
            } else if (remaining >= buffer.size) {
                // Direct fill straight into sized destination (TDD-035.8 §3.2 #3)
                val n = stream.read(dest, outOff, remaining)
                if (n <= 0) throw CborException("Unexpected EOF: missing $remaining bytes")
                outOff += n
                remaining -= n
            } else {
                if (!refill()) throw CborException("Unexpected EOF: missing $remaining bytes")
            }
        }
    }

    override fun readU16(): Int {
        if (limit - pos >= 2) {
            val v = ((buffer[pos].toInt() and 0xFF) shl 8) or (buffer[pos + 1].toInt() and 0xFF)
            pos += 2
            return v
        }
        val b0 = readByte()
        val b1 = readByte()
        if (b0 < 0 || b1 < 0) throw CborException("Unexpected EOF reading u16")
        return (b0 shl 8) or b1
    }

    override fun readU32(): Long {
        if (limit - pos >= 4) {
            val v = ((buffer[pos].toLong() and 0xFFL) shl 24) or
                ((buffer[pos + 1].toLong() and 0xFFL) shl 16) or
                ((buffer[pos + 2].toLong() and 0xFFL) shl 8) or
                (buffer[pos + 3].toLong() and 0xFFL)
            pos += 4
            return v
        }
        val b0 = readByte(); val b1 = readByte(); val b2 = readByte(); val b3 = readByte()
        if ((b0 or b1 or b2 or b3) < 0) throw CborException("Unexpected EOF reading u32")
        return ((b0.toLong() and 0xFFL) shl 24) or
            ((b1.toLong() and 0xFFL) shl 16) or
            ((b2.toLong() and 0xFFL) shl 8) or
            (b3.toLong() and 0xFFL)
    }

    override fun readU64(): Long {
        val hi = readU32()
        val lo = readU32()
        return (hi shl 32) or lo
    }
}
