package com.nitrous.tessellate.cborealis

import com.nitrous.tessellate.cborealis.model.Array as CborArray
import com.nitrous.tessellate.cborealis.model.ByteString
import com.nitrous.tessellate.cborealis.model.DataItem
import com.nitrous.tessellate.cborealis.model.DoublePrecisionFloat
import com.nitrous.tessellate.cborealis.model.HalfPrecisionFloat
import com.nitrous.tessellate.cborealis.model.MajorType
import com.nitrous.tessellate.cborealis.model.Map as CborMap
import com.nitrous.tessellate.cborealis.model.NegativeInteger
import com.nitrous.tessellate.cborealis.model.SimpleValue
import com.nitrous.tessellate.cborealis.model.SinglePrecisionFloat
import com.nitrous.tessellate.cborealis.model.Special
import com.nitrous.tessellate.cborealis.model.SpecialType
import com.nitrous.tessellate.cborealis.model.Tag
import com.nitrous.tessellate.cborealis.model.UnicodeString
import com.nitrous.tessellate.cborealis.model.UnsignedInteger
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Arrays

/**
 * High-performance RFC 8949 CBOR encoder (forked from `c-rack/cbor-java`).
 *
 * Improvements over upstream (TDD-035.8 §3.2):
 * - Deterministic canonical map encoding (encode keys to scratch storage, sort by encoded-key
 *   length then unsigned bytewise order, then encode key+value pairs in sorted order).
 * - Reusable UTF-8 serialization scratch buffer (length known before header).
 * - Full 64-bit unsigned/negative integer fast paths via raw `Long` (`Long.compareUnsigned`).
 * - Configurable max nesting depth guard (`maxNestingDepth`).
 */
class CborEncoder(
    private val outputStream: OutputStream
) {
    private var doCanonical: Boolean = true
    var maxNestingDepth: Int = DEFAULT_MAX_NESTING_DEPTH

    private val utf8Scratch = ReusableByteBuffer(256)

    fun nonCanonical(): CborEncoder = apply { doCanonical = false }

    fun canonical(): CborEncoder = apply { doCanonical = true }

    fun setMaxNestingDepth(depth: Int): CborEncoder = apply {
        require(depth > 0) { "maxNestingDepth must be > 0" }
        maxNestingDepth = depth
    }

    @Throws(CborException::class)
    fun encode(dataItem: DataItem?) {
        try {
            val target = dataItem ?: SimpleValue.NULL
            encodeItem(outputStream, target, 0)
        } catch (e: IOException) {
            throw CborException(e)
        }
    }

    @Throws(CborException::class)
    fun encode(dataItems: List<DataItem>) {
        for (item in dataItems) encode(item)
    }

    @Throws(IOException::class, CborException::class)
    private fun encodeItem(out: OutputStream, item: DataItem, depth: Int) {
        if (depth > maxNestingDepth) {
            throw CborException("CBOR encoding nesting depth exceeded limit ($maxNestingDepth)")
        }
        item.tag?.let { tag ->
            writeTypeAndRawArg(out, MajorType.TAG, tag.value)
        }
        when (item) {
            is UnsignedInteger -> writeTypeAndRawArg(out, MajorType.UNSIGNED_INTEGER, item.rawArgument)
            is NegativeInteger -> writeTypeAndRawArg(out, MajorType.NEGATIVE_INTEGER, item.rawArgument)
            is ByteString -> encodeByteString(out, item)
            is UnicodeString -> encodeUnicodeString(out, item)
            is CborArray -> encodeArray(out, item, depth + 1)
            is CborMap -> encodeMap(out, item, depth + 1)
            is Tag -> writeTypeAndRawArg(out, MajorType.TAG, item.value)
            is HalfPrecisionFloat -> encodeHalfFloat(out, item)
            is SinglePrecisionFloat -> encodeSingleFloat(out, item)
            is DoublePrecisionFloat -> encodeDoubleFloat(out, item)
            is SimpleValue -> encodeSimpleValue(out, item)
            is Special -> if (item.specialType == SpecialType.BREAK) out.write(0xFF)
            else -> throw CborException("Unsupported CBOR DataItem: ${item::class.java.simpleName}")
        }
    }

    private fun encodeByteString(out: OutputStream, item: ByteString) {
        val bytes = item.bytes
        if (bytes == null) {
            encodeSimpleValue(out, SimpleValue.NULL)
            return
        }
        if (item.isChunked) {
            out.write((MajorType.BYTE_STRING.value shl 5) or 31)
            if (bytes.isNotEmpty()) {
                writeTypeAndRawArg(out, MajorType.BYTE_STRING, bytes.size.toLong())
                out.write(bytes)
            }
            out.write(0xFF)
        } else {
            writeTypeAndRawArg(out, MajorType.BYTE_STRING, bytes.size.toLong())
            out.write(bytes)
        }
    }

    private fun encodeUnicodeString(out: OutputStream, item: UnicodeString) {
        val str = item.string
        if (str == null) {
            encodeSimpleValue(out, SimpleValue.NULL)
            return
        }
        // Reusable UTF-8 serialization scratch buffer (TDD-035.8 §3.2 #6)
        val byteLen = utf8Scratch.writeUtf8(str)
        if (item.isChunked) {
            out.write((MajorType.UNICODE_STRING.value shl 5) or 31)
            if (byteLen > 0) {
                writeTypeAndRawArg(out, MajorType.UNICODE_STRING, byteLen.toLong())
                out.write(utf8Scratch.data, 0, byteLen)
            }
            out.write(0xFF)
        } else {
            writeTypeAndRawArg(out, MajorType.UNICODE_STRING, byteLen.toLong())
            out.write(utf8Scratch.data, 0, byteLen)
        }
    }

    private fun encodeArray(out: OutputStream, array: CborArray, depth: Int) {
        val items = array.dataItems
        if (array.isChunked) {
            out.write((MajorType.ARRAY.value shl 5) or 31)
            for (i in items.indices) encodeItem(out, items[i], depth)
            out.write(0xFF)
        } else {
            writeTypeAndRawArg(out, MajorType.ARRAY, items.size.toLong())
            for (i in items.indices) encodeItem(out, items[i], depth)
        }
    }

    private fun encodeMap(out: OutputStream, map: CborMap, depth: Int) {
        val entries = map.entries()
        if (map.isChunked) {
            out.write((MajorType.MAP.value shl 5) or 31)
            for ((k, v) in entries) {
                encodeItem(out, k, depth)
                encodeItem(out, v, depth)
            }
            out.write(0xFF)
            return
        }
        writeTypeAndRawArg(out, MajorType.MAP, entries.size.toLong())
        if (!doCanonical || entries.size <= 1) {
            for ((k, v) in entries) {
                encodeItem(out, k, depth)
                encodeItem(out, v, depth)
            }
            return
        }
        // RFC 8949 §4.2.1 canonical map encoding (TDD-035.8 §3.2 #1):
        // 1. Encode each key into scratch storage & keep lightweight value ref.
        // 2. Sort by encoded-key byte length ascending, then unsigned bytewise order.
        // 3. Emit encoded key bytes + encode value directly to output stream in sorted order!
        val scratchOut = ByteArrayOutputStream(entries.size * 16)
        val refs = ArrayList<EncodedKeyRef>(entries.size)
        for ((k, v) in entries) {
            val start = scratchOut.size()
            encodeItem(scratchOut, k, depth)
            val len = scratchOut.size() - start
            refs.add(EncodedKeyRef(start, len, v))
        }
        val keyBytes = scratchOut.toByteArray()
        refs.sortWith { a, b ->
            // Canonical order: length first, then unsigned bytewise (matches cbor-java + RFC 8949 core/legacy length-first)
            if (a.length != b.length) return@sortWith a.length - b.length
            for (i in 0 until a.length) {
                val ba = keyBytes[a.offset + i].toInt() and 0xFF
                val bb = keyBytes[b.offset + i].toInt() and 0xFF
                if (ba != bb) return@sortWith ba - bb
            }
            0
        }
        for (i in refs.indices) {
            val ref = refs[i]
            out.write(keyBytes, ref.offset, ref.length)
            encodeItem(out, ref.value, depth)
        }
    }

    private fun encodeSimpleValue(out: OutputStream, item: SimpleValue) {
        val v = item.value and 0xFF
        if (v < 24) {
            out.write((MajorType.SPECIAL.value shl 5) or v)
        } else {
            out.write((MajorType.SPECIAL.value shl 5) or 24)
            out.write(v)
        }
    }

    private fun encodeHalfFloat(out: OutputStream, item: HalfPrecisionFloat) {
        val bits = HalfPrecisionFloat.floatToHalfBits(item.value)
        out.write((MajorType.SPECIAL.value shl 5) or 25)
        out.write((bits ushr 8) and 0xFF)
        out.write(bits and 0xFF)
    }

    private fun encodeSingleFloat(out: OutputStream, item: SinglePrecisionFloat) {
        val bits = java.lang.Float.floatToRawIntBits(item.value)
        out.write((MajorType.SPECIAL.value shl 5) or 26)
        out.write((bits ushr 24) and 0xFF)
        out.write((bits ushr 16) and 0xFF)
        out.write((bits ushr 8) and 0xFF)
        out.write(bits and 0xFF)
    }

    private fun encodeDoubleFloat(out: OutputStream, item: DoublePrecisionFloat) {
        val bits = java.lang.Double.doubleToRawLongBits(item.value)
        out.write((MajorType.SPECIAL.value shl 5) or 27)
        out.write(((bits ushr 56) and 0xFFL).toInt())
        out.write(((bits ushr 48) and 0xFFL).toInt())
        out.write(((bits ushr 40) and 0xFFL).toInt())
        out.write(((bits ushr 32) and 0xFFL).toInt())
        out.write(((bits ushr 24) and 0xFFL).toInt())
        out.write(((bits ushr 16) and 0xFFL).toInt())
        out.write(((bits ushr 8) and 0xFFL).toInt())
        out.write((bits and 0xFFL).toInt())
    }

    /**
     * Writes CBOR major type + shortest encoding for unsigned 64-bit [rawUnsignedArg]
     * using `Long.compareUnsigned` (TDD-035.8 §3.2 #4 — zero BigInteger allocation!).
     */
    private fun writeTypeAndRawArg(out: OutputStream, majorType: MajorType, rawUnsignedArg: Long) {
        val mt = majorType.value shl 5
        when {
            java.lang.Long.compareUnsigned(rawUnsignedArg, 23L) <= 0 -> {
                out.write(mt or rawUnsignedArg.toInt())
            }
            java.lang.Long.compareUnsigned(rawUnsignedArg, 0xFFL) <= 0 -> {
                out.write(mt or 24)
                out.write(rawUnsignedArg.toInt() and 0xFF)
            }
            java.lang.Long.compareUnsigned(rawUnsignedArg, 0xFFFFL) <= 0 -> {
                out.write(mt or 25)
                out.write((rawUnsignedArg ushr 8).toInt() and 0xFF)
                out.write(rawUnsignedArg.toInt() and 0xFF)
            }
            java.lang.Long.compareUnsigned(rawUnsignedArg, 0xFFFFFFFFL) <= 0 -> {
                out.write(mt or 26)
                out.write((rawUnsignedArg ushr 24).toInt() and 0xFF)
                out.write((rawUnsignedArg ushr 16).toInt() and 0xFF)
                out.write((rawUnsignedArg ushr 8).toInt() and 0xFF)
                out.write(rawUnsignedArg.toInt() and 0xFF)
            }
            else -> {
                out.write(mt or 27)
                out.write((rawUnsignedArg ushr 56).toInt() and 0xFF)
                out.write((rawUnsignedArg ushr 48).toInt() and 0xFF)
                out.write((rawUnsignedArg ushr 40).toInt() and 0xFF)
                out.write((rawUnsignedArg ushr 32).toInt() and 0xFF)
                out.write((rawUnsignedArg ushr 24).toInt() and 0xFF)
                out.write((rawUnsignedArg ushr 16).toInt() and 0xFF)
                out.write((rawUnsignedArg ushr 8).toInt() and 0xFF)
                out.write(rawUnsignedArg.toInt() and 0xFF)
            }
        }
    }

    private class EncodedKeyRef(val offset: Int, val length: Int, val value: DataItem)

    /** Reusable UTF-8 encoder scratch buffer (avoids per-string `String.toByteArray` allocations). */
    private class ReusableByteBuffer(initialCapacity: Int) {
        var data = ByteArray(initialCapacity)
            private set

        private fun ensure(needed: Int) {
            if (needed <= data.size) return
            data = Arrays.copyOf(data, maxOf(data.size * 2, needed))
        }

        fun writeUtf8(str: String): Int {
            val len = str.length
            ensure(len * 3)
            val out = data
            var wp = 0
            var i = 0
            while (i < len) {
                val c = str[i].code
                when {
                    c < 0x80 -> { out[wp++] = c.toByte(); i++ }
                    c < 0x800 -> {
                        out[wp++] = (0xC0 or (c shr 6)).toByte()
                        out[wp++] = (0x80 or (c and 0x3F)).toByte()
                        i++
                    }
                    c in 0xD800..0xDBFF && i + 1 < len && str[i + 1].code in 0xDC00..0xDFFF -> {
                        val cp = 0x10000 + ((c - 0xD800) shl 10) + (str[i + 1].code - 0xDC00)
                        out[wp++] = (0xF0 or (cp shr 18)).toByte()
                        out[wp++] = (0x80 or ((cp shr 12) and 0x3F)).toByte()
                        out[wp++] = (0x80 or ((cp shr 6) and 0x3F)).toByte()
                        out[wp++] = (0x80 or (cp and 0x3F)).toByte()
                        i += 2
                    }
                    c in 0xD800..0xDFFF -> { out[wp++] = '?'.code.toByte(); i++ }
                    else -> {
                        out[wp++] = (0xE0 or (c shr 12)).toByte()
                        out[wp++] = (0x80 or ((c shr 6) and 0x3F)).toByte()
                        out[wp++] = (0x80 or (c and 0x3F)).toByte()
                        i++
                    }
                }
            }
            return wp
        }
    }

    companion object {
        const val DEFAULT_MAX_NESTING_DEPTH = 128

        fun encodeToBytes(item: DataItem, canonical: Boolean = true): ByteArray {
            val out = ByteArrayOutputStream(256)
            val encoder = CborEncoder(out)
            if (!canonical) encoder.nonCanonical()
            encoder.encode(item)
            return out.toByteArray()
        }
    }
}
