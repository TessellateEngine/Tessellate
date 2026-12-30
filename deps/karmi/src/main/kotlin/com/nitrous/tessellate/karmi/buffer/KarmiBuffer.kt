package com.nitrous.tessellate.karmi.buffer

import java.io.Closeable
import java.io.EOFException
import java.io.Flushable
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.util.Arrays

/**
 * Immutable byte sequence replacing Okio's `ByteString`.
 */
class KarmiByteString internal constructor(internal val data: ByteArray) : Comparable<KarmiByteString> {
    val size: Int get() = data.size

    operator fun get(index: Int): Byte = data[index]

    fun toByteArray(): ByteArray = data.copyOf()

    fun utf8(): String = String(data, Charsets.UTF_8)

    fun startsWith(prefix: KarmiByteString): Boolean {
        if (prefix.data.size > data.size) return false
        for (i in prefix.data.indices) {
            if (data[i] != prefix.data[i]) return false
        }
        return true
    }

    override fun compareTo(other: KarmiByteString): Int {
        val min = minOf(data.size, other.data.size)
        for (i in 0 until min) {
            val a = data[i].toInt() and 0xFF
            val b = other.data[i].toInt() and 0xFF
            if (a != b) return a - b
        }
        return data.size - other.data.size
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is KarmiByteString && Arrays.equals(data, other.data))

    override fun hashCode(): Int = Arrays.hashCode(data)

    override fun toString(): String = "KarmiByteString(size=${data.size})"

    companion object {
        val EMPTY = KarmiByteString(ByteArray(0))

        fun encodeUtf8(s: String): KarmiByteString = KarmiByteString(s.toByteArray(Charsets.UTF_8))

        fun of(vararg bytes: Byte): KarmiByteString = KarmiByteString(bytes.copyOf())

        fun of(bytes: ByteArray, offset: Int = 0, byteCount: Int = bytes.size - offset): KarmiByteString =
            KarmiByteString(bytes.copyOfRange(offset, offset + byteCount))
    }
}

/**
 * Pre-encoded string/byte lookup table replacing Okio's `Options`.
 */
class KarmiOptions private constructor(
    internal val byteStrings: Array<KarmiByteString>,
    internal val strings: Array<String>
) {
    val size: Int get() = strings.size

    operator fun get(index: Int): KarmiByteString = byteStrings[index]

    fun stringAt(index: Int): String = strings[index]

    companion object {
        fun of(vararg strings: String): KarmiOptions {
            val bytes = Array(strings.size) { KarmiByteString.encodeUtf8(strings[it]) }
            val copies = Array(strings.size) { strings[it] }
            return KarmiOptions(bytes, copies)
        }
    }
}

/**
 * Minimal buffered byte source replacing Okio's `BufferedSource`.
 */
interface KarmiBufferedSource : Closeable {
    fun readByte(): Byte
    fun exhausted(): Boolean
    fun readUtf8(): String
    fun readUtf8(byteCount: Long): String
    fun readByteArray(): ByteArray
    fun readByteArray(byteCount: Long): ByteArray
    fun select(options: KarmiOptions): Int
    fun skip(byteCount: Long)
    fun peekByte(): Byte
    fun peekByteAt(offset: Int): Int
    fun remainingBytes(): Int
}

/**
 * Minimal buffered byte sink replacing Okio's `BufferedSink`.
 */
interface KarmiBufferedSink : Closeable, Flushable {
    fun writeByte(b: Int): KarmiBufferedSink
    fun write(source: ByteArray, offset: Int = 0, byteCount: Int = source.size - offset): KarmiBufferedSink
    fun writeUtf8(string: String, beginIndex: Int = 0, endIndex: Int = string.length): KarmiBufferedSink
    fun writeUtf8CodePoint(codePoint: Int): KarmiBufferedSink
    fun writeDecimalLong(value: Long): KarmiBufferedSink
    fun writeIntAscii(value: Int): KarmiBufferedSink
}

/**
 * Fast, resizable, single-array byte buffer replacing Okio's `Buffer`.
 *
 * Includes direct allocation-free integer-to-buffer writes (TDD-035.8 §2.3) so writing
 * `Long`/`Int` never allocates a temporary `String` via `Long.toString()`.
 */
class KarmiBuffer(initialCapacity: Int = 256) : KarmiBufferedSource, KarmiBufferedSink {
    internal var data: ByteArray = ByteArray(maxOf(16, initialCapacity))
    internal var readPos: Int = 0
    internal var writePos: Int = 0

    val size: Long get() = (writePos - readPos).toLong()

    override fun remainingBytes(): Int = writePos - readPos

    fun clear() {
        readPos = 0
        writePos = 0
    }

    fun ensureWritable(additional: Int) {
        val needed = writePos + additional
        if (needed <= data.size) return
        if (readPos > 0 && (writePos - readPos) + additional <= data.size) {
            val len = writePos - readPos
            System.arraycopy(data, readPos, data, 0, len)
            readPos = 0
            writePos = len
            return
        }
        val newCap = maxOf(data.size * 2, (writePos - readPos) + additional, 32)
        val grown = ByteArray(newCap)
        val len = writePos - readPos
        if (len > 0) System.arraycopy(data, readPos, grown, 0, len)
        data = grown
        readPos = 0
        writePos = len
    }

    override fun exhausted(): Boolean = readPos >= writePos

    override fun readByte(): Byte {
        if (readPos >= writePos) throw EOFException("Unexpected end of KarmiBuffer")
        return data[readPos++]
    }

    override fun peekByte(): Byte {
        if (readPos >= writePos) throw EOFException("Unexpected end of KarmiBuffer")
        return data[readPos]
    }

    override fun peekByteAt(offset: Int): Int {
        val idx = readPos + offset
        return if (idx in readPos until writePos) data[idx].toInt() and 0xFF else -1
    }

    override fun skip(byteCount: Long) {
        val toSkip = byteCount.coerceAtLeast(0L)
        if (toSkip > (writePos - readPos).toLong()) {
            throw EOFException("Cannot skip $toSkip bytes; only ${writePos - readPos} available")
        }
        readPos += toSkip.toInt()
    }

    override fun readByteArray(): ByteArray {
        val out = data.copyOfRange(readPos, writePos)
        readPos = writePos
        return out
    }

    override fun readByteArray(byteCount: Long): ByteArray {
        val n = byteCount.toInt()
        if (byteCount < 0L || n > writePos - readPos) throw EOFException("Requested $byteCount bytes; ${writePos - readPos} available")
        val out = data.copyOfRange(readPos, readPos + n)
        readPos += n
        return out
    }

    override fun readUtf8(): String {
        val s = String(data, readPos, writePos - readPos, Charsets.UTF_8)
        readPos = writePos
        return s
    }

    override fun readUtf8(byteCount: Long): String {
        val n = byteCount.toInt()
        if (byteCount < 0L || n > writePos - readPos) throw EOFException("Requested $byteCount bytes; ${writePos - readPos} available")
        val s = String(data, readPos, n, Charsets.UTF_8)
        readPos += n
        return s
    }

    override fun select(options: KarmiOptions): Int {
        val available = writePos - readPos
        val arr = data
        val base = readPos
        for (i in 0 until options.byteStrings.size) {
            val candidate = options.byteStrings[i].data
            if (candidate.size <= available) {
                var matched = true
                for (j in candidate.indices) {
                    if (arr[base + j] != candidate[j]) {
                        matched = false
                        break
                    }
                }
                if (matched) {
                    readPos += candidate.size
                    return i
                }
            }
        }
        return -1
    }

    override fun writeByte(b: Int): KarmiBuffer {
        ensureWritable(1)
        data[writePos++] = b.toByte()
        return this
    }

    override fun write(source: ByteArray, offset: Int, byteCount: Int): KarmiBuffer {
        if (byteCount <= 0) return this
        ensureWritable(byteCount)
        System.arraycopy(source, offset, data, writePos, byteCount)
        writePos += byteCount
        return this
    }

    override fun writeUtf8(string: String, beginIndex: Int, endIndex: Int): KarmiBuffer {
        if (beginIndex >= endIndex) return this
        // Fast single-pass UTF-8 encoder writing directly into our byte array (no intermediate String/ByteArray).
        ensureWritable((endIndex - beginIndex) * 3)
        val out = data
        var wp = writePos
        var i = beginIndex
        while (i < endIndex) {
            val c = string[i].code
            when {
                c < 0x80 -> {
                    out[wp++] = c.toByte()
                    i++
                }
                c < 0x800 -> {
                    out[wp++] = (0xC0 or (c shr 6)).toByte()
                    out[wp++] = (0x80 or (c and 0x3F)).toByte()
                    i++
                }
                c in 0xD800..0xDBFF && i + 1 < endIndex -> {
                    val low = string[i + 1].code
                    if (low in 0xDC00..0xDFFF) {
                        val cp = 0x10000 + ((c - 0xD800) shl 10) + (low - 0xDC00)
                        out[wp++] = (0xF0 or (cp shr 18)).toByte()
                        out[wp++] = (0x80 or ((cp shr 12) and 0x3F)).toByte()
                        out[wp++] = (0x80 or ((cp shr 6) and 0x3F)).toByte()
                        out[wp++] = (0x80 or (cp and 0x3F)).toByte()
                        i += 2
                    } else {
                        out[wp++] = '?'.code.toByte()
                        i++
                    }
                }
                c in 0xD800..0xDFFF -> {
                    out[wp++] = '?'.code.toByte()
                    i++
                }
                else -> {
                    out[wp++] = (0xE0 or (c shr 12)).toByte()
                    out[wp++] = (0x80 or ((c shr 6) and 0x3F)).toByte()
                    out[wp++] = (0x80 or (c and 0x3F)).toByte()
                    i++
                }
            }
        }
        writePos = wp
        return this
    }

    override fun writeUtf8CodePoint(codePoint: Int): KarmiBuffer {
        when {
            codePoint < 0x80 -> writeByte(codePoint)
            codePoint < 0x800 -> {
                ensureWritable(2)
                data[writePos++] = (0xC0 or (codePoint shr 6)).toByte()
                data[writePos++] = (0x80 or (codePoint and 0x3F)).toByte()
            }
            codePoint in 0xD800..0xDFFF -> writeByte('?'.code)
            codePoint < 0x10000 -> {
                ensureWritable(3)
                data[writePos++] = (0xE0 or (codePoint shr 12)).toByte()
                data[writePos++] = (0x80 or ((codePoint shr 6) and 0x3F)).toByte()
                data[writePos++] = (0x80 or (codePoint and 0x3F)).toByte()
            }
            codePoint <= 0x10FFFF -> {
                ensureWritable(4)
                data[writePos++] = (0xF0 or (codePoint shr 18)).toByte()
                data[writePos++] = (0x80 or ((codePoint shr 12) and 0x3F)).toByte()
                data[writePos++] = (0x80 or ((codePoint shr 6) and 0x3F)).toByte()
                data[writePos++] = (0x80 or (codePoint and 0x3F)).toByte()
            }
            else -> writeByte('?'.code)
        }
        return this
    }

    /**
     * Writes [value] as decimal ASCII directly into [data] with zero temporary allocations
     * (replaces `Long.toString()` heap churn — TDD-035.8 §2.3).
     */
    override fun writeDecimalLong(value: Long): KarmiBuffer {
        if (value == 0L) {
            return writeByte('0'.code)
        }
        if (value == Long.MIN_VALUE) {
            ensureWritable(MIN_LONG_BYTES.size)
            System.arraycopy(MIN_LONG_BYTES, 0, data, writePos, MIN_LONG_BYTES.size)
            writePos += MIN_LONG_BYTES.size
            return this
        }
        var v = value
        val negative = v < 0L
        if (negative) v = -v
        val digits = decimalLength(v)
        val total = if (negative) digits + 1 else digits
        ensureWritable(total)
        val out = data
        var end = writePos + total
        val start = writePos
        writePos = end
        while (v >= 100L) {
            val q = v / 100L
            val r = (v - q * 100L).toInt() shl 1
            out[--end] = DIGIT_PAIRS[r + 1]
            out[--end] = DIGIT_PAIRS[r]
            v = q
        }
        if (v >= 10L) {
            val r = v.toInt() shl 1
            out[--end] = DIGIT_PAIRS[r + 1]
            out[--end] = DIGIT_PAIRS[r]
        } else {
            out[--end] = ('0'.code + v.toInt()).toByte()
        }
        if (negative) {
            out[start] = '-'.code.toByte()
        }
        return this
    }

    override fun writeIntAscii(value: Int): KarmiBuffer = writeDecimalLong(value.toLong())

    fun writeTo(out: OutputStream) {
        if (writePos > readPos) {
            out.write(data, readPos, writePos - readPos)
            readPos = writePos
        }
    }

    fun readString(charset: Charset): String {
        val s = String(data, readPos, writePos - readPos, charset)
        readPos = writePos
        return s
    }

    fun toByteArrayView(): ByteArray = data

    fun readOffset(): Int = readPos

    fun writeOffset(): Int = writePos

    fun snapshotUtf8(): String = String(data, readPos, writePos - readPos, Charsets.UTF_8)

    override fun flush() {}

    override fun close() {}

    companion object {
        private val MIN_LONG_BYTES = "-9223372036854775808".toByteArray(Charsets.US_ASCII)
        private val DIGIT_PAIRS = ByteArray(200) { idx ->
            val tens = idx / 20
            val ones = (idx / 2) % 10
            if ((idx and 1) == 0) ('0'.code + tens).toByte() else ('0'.code + ones).toByte()
        }

        internal fun decimalLength(positiveValue: Long): Int {
            var p = 10L
            for (i in 1 until 19) {
                if (positiveValue < p) return i
                p *= 10L
            }
            return 19
        }

        fun wrap(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): KarmiBuffer {
            val buf = KarmiBuffer(0)
            buf.data = bytes
            buf.readPos = offset
            buf.writePos = offset + length
            return buf
        }

        fun fromStream(input: InputStream, initialCapacity: Int = 4096): KarmiBuffer {
            val buf = KarmiBuffer(initialCapacity)
            val tmp = ByteArray(minOf(8192, maxOf(256, initialCapacity)))
            while (true) {
                val n = input.read(tmp)
                if (n < 0) break
                buf.write(tmp, 0, n)
            }
            return buf
        }
    }
}
