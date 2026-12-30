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
import com.nitrous.tessellate.cborealis.model.SimpleValueType
import com.nitrous.tessellate.cborealis.model.Special
import com.nitrous.tessellate.cborealis.model.SpecialType
import com.nitrous.tessellate.cborealis.model.SinglePrecisionFloat
import com.nitrous.tessellate.cborealis.model.Tag
import com.nitrous.tessellate.cborealis.model.UnicodeString
import com.nitrous.tessellate.cborealis.model.UnsignedInteger
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Streaming callback interface for [CborDecoder.decode].
 */
fun interface DataItemListener {
    fun onDataItem(dataItem: DataItem)
}

/**
 * RFC 8949 CBOR decoder sharing one decoding engine over two [CborInput] backends:
 * - [BufferedStreamCborInput] for `InputStream` (eliminates per-byte `read()` overhead)
 * - [ByteArrayCborInput] for direct zero-copy `ByteArray` decoding
 *
 * Preserves full unsigned 64-bit & negative `-2^64..-1` integer domain, semantic tags,
 * indefinite-length items, configurable preallocation limits, max nesting depth, and
 * optional duplicate-key rejection (TDD-035.8 §3.1, §3.2).
 */
class CborDecoder private constructor(
    private val input: CborInput
) {
    var rejectDuplicateKeys: Boolean = false
    var maxAllocationBytes: Int = DEFAULT_MAX_ALLOCATION_BYTES
    var maxNestingDepth: Int = DEFAULT_MAX_NESTING_DEPTH
    var maxContainerItems: Int = DEFAULT_MAX_CONTAINER_ITEMS

    constructor(inputStream: InputStream) : this(BufferedStreamCborInput(inputStream))

    constructor(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) :
        this(ByteArrayCborInput(bytes, offset, offset + length))

    fun setRejectDuplicateKeys(reject: Boolean): CborDecoder = apply { rejectDuplicateKeys = reject }

    fun setMaxAllocationBytes(limit: Int): CborDecoder = apply {
        require(limit >= 0) { "maxAllocationBytes must be >= 0" }
        maxAllocationBytes = limit
    }

    fun setMaxNestingDepth(depth: Int): CborDecoder = apply {
        require(depth > 0) { "maxNestingDepth must be > 0" }
        maxNestingDepth = depth
    }

    @Throws(CborException::class)
    fun decode(): List<DataItem> {
        val result = ArrayList<DataItem>()
        decode { result.add(it) }
        return result
    }

    @Throws(CborException::class)
    fun decode(listener: DataItemListener) {
        try {
            while (true) {
                val item = decodeNextInternal(0) ?: break
                listener.onDataItem(item)
            }
        } catch (e: CborException) {
            throw e
        } catch (e: IOException) {
            throw CborException(e)
        }
    }

    @Throws(CborException::class)
    fun decodeNext(): DataItem? {
        return try {
            decodeNextInternal(0)
        } catch (e: CborException) {
            throw e
        } catch (e: IOException) {
            throw CborException(e)
        }
    }

    @Throws(IOException::class, CborException::class)
    private fun decodeNextInternal(depth: Int): DataItem? {
        if (depth > maxNestingDepth) {
            throw CborException("CBOR nesting depth exceeded limit ($maxNestingDepth)")
        }
        val initialByte = input.readByte()
        if (initialByte == -1) return null
        val majorType = MajorType.ofByte(initialByte)
        return when (majorType) {
            MajorType.UNSIGNED_INTEGER -> UnsignedInteger.fromRawUnsigned(readRawUnsignedArg(initialByte))
            MajorType.NEGATIVE_INTEGER -> NegativeInteger.fromRawUnsigned(readRawUnsignedArg(initialByte))
            MajorType.BYTE_STRING -> decodeByteString(initialByte)
            MajorType.UNICODE_STRING -> decodeUnicodeString(initialByte)
            MajorType.ARRAY -> decodeArray(initialByte, depth + 1)
            MajorType.MAP -> decodeMap(initialByte, depth + 1)
            MajorType.TAG -> {
                val tagValue = readRawUnsignedArg(initialByte)
                val taggedItem = decodeNextInternal(depth + 1)
                    ?: throw CborException("Unexpected EOF after CBOR tag $tagValue")
                taggedItem.setTag(tagValue)
                taggedItem
            }
            MajorType.SPECIAL -> decodeSpecial(initialByte)
            MajorType.INVALID -> throw CborException("Invalid CBOR major type for byte 0x${initialByte.toString(16)}")
        }
    }

    private fun readRawUnsignedArg(initialByte: Int): Long {
        val info = initialByte and 0x1F
        return when {
            info < 24 -> info.toLong()
            info == 24 -> input.readByte().also { if (it < 0) throw CborException("Unexpected EOF reading u8") }.toLong()
            info == 25 -> input.readU16().toLong()
            info == 26 -> input.readU32()
            info == 27 -> input.readU64()
            info == 31 -> INDEFINITE_LENGTH
            else -> throw CborException("Invalid CBOR additional info: $info")
        }
    }

    private fun checkAllocationSize(length: Long, label: String): Int {
        if (java.lang.Long.compareUnsigned(length, maxAllocationBytes.toLong()) > 0) {
            throw CborException("$label length ${java.lang.Long.toUnsignedString(length)} exceeds maxAllocationBytes ($maxAllocationBytes)")
        }
        return length.toInt()
    }

    private fun checkContainerCount(count: Long, label: String): Int {
        if (java.lang.Long.compareUnsigned(count, maxContainerItems.toLong()) > 0) {
            throw CborException("$label item count exceeds maxContainerItems ($maxContainerItems)")
        }
        return count.toInt()
    }

    private fun decodeByteString(initialByte: Int): ByteString {
        val rawLen = readRawUnsignedArg(initialByte)
        if (rawLen == INDEFINITE_LENGTH) {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.readByte()
                if (b < 0) throw CborException("Unexpected EOF in indefinite byte string")
                if (b == 0xFF) break
                if (MajorType.ofByte(b) != MajorType.BYTE_STRING) {
                    throw CborException("Expected byte string chunk, got ${MajorType.ofByte(b)}")
                }
                val chunkLenRaw = readRawUnsignedArg(b)
                if (chunkLenRaw == INDEFINITE_LENGTH) {
                    throw CborException("Nested indefinite byte string is forbidden")
                }
                val chunkLen = checkAllocationSize(chunkLenRaw, "ByteString chunk")
                if (out.size() + chunkLen > maxAllocationBytes) {
                    throw CborException("Indefinite ByteString exceeded maxAllocationBytes ($maxAllocationBytes)")
                }
                val chunk = ByteArray(chunkLen)
                input.readFully(chunk, 0, chunkLen)
                out.write(chunk)
            }
            return ByteString(out.toByteArray(), isChunked = true)
        }
        // Direct fill into sized destination (TDD-035.8 §3.2 #3)
        val len = checkAllocationSize(rawLen, "ByteString")
        val dest = ByteArray(len)
        input.readFully(dest, 0, len)
        return ByteString(dest, isChunked = false)
    }

    private fun decodeUnicodeString(initialByte: Int): UnicodeString {
        val rawLen = readRawUnsignedArg(initialByte)
        if (rawLen == INDEFINITE_LENGTH) {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.readByte()
                if (b < 0) throw CborException("Unexpected EOF in indefinite unicode string")
                if (b == 0xFF) break
                if (MajorType.ofByte(b) != MajorType.UNICODE_STRING) {
                    throw CborException("Expected unicode string chunk, got ${MajorType.ofByte(b)}")
                }
                val chunkLenRaw = readRawUnsignedArg(b)
                if (chunkLenRaw == INDEFINITE_LENGTH) {
                    throw CborException("Nested indefinite unicode string is forbidden")
                }
                val chunkLen = checkAllocationSize(chunkLenRaw, "UnicodeString chunk")
                if (out.size() + chunkLen > maxAllocationBytes) {
                    throw CborException("Indefinite UnicodeString exceeded maxAllocationBytes ($maxAllocationBytes)")
                }
                val chunk = ByteArray(chunkLen)
                input.readFully(chunk, 0, chunkLen)
                out.write(chunk)
            }
            return UnicodeString(String(out.toByteArray(), Charsets.UTF_8), isChunked = true)
        }
        val len = checkAllocationSize(rawLen, "UnicodeString")
        if (len == 0) return UnicodeString("", isChunked = false)
        val dest = ByteArray(len)
        input.readFully(dest, 0, len)
        return UnicodeString(String(dest, Charsets.UTF_8), isChunked = false)
    }

    private fun decodeArray(initialByte: Int, depth: Int): CborArray {
        val rawLen = readRawUnsignedArg(initialByte)
        if (rawLen == INDEFINITE_LENGTH) {
            val array = CborArray(isChunked = true)
            while (true) {
                val item = decodeNextInternal(depth) ?: throw CborException("Unexpected EOF in indefinite array")
                if (item === Special.BREAK) break
                if (array.dataItems.size >= maxContainerItems) {
                    throw CborException("Indefinite array exceeded maxContainerItems ($maxContainerItems)")
                }
                array.add(item)
            }
            return array
        }
        val count = checkContainerCount(rawLen, "Array")
        val array = CborArray(isChunked = false)
        for (i in 0 until count) {
            val item = decodeNextInternal(depth) ?: throw CborException("Unexpected EOF in array at index $i/$count")
            array.add(item)
        }
        return array
    }

    private fun decodeMap(initialByte: Int, depth: Int): CborMap {
        val rawLen = readRawUnsignedArg(initialByte)
        if (rawLen == INDEFINITE_LENGTH) {
            val map = CborMap(isChunked = true)
            while (true) {
                val key = decodeNextInternal(depth) ?: throw CborException("Unexpected EOF in indefinite map")
                if (key === Special.BREAK) break
                val value = decodeNextInternal(depth) ?: throw CborException("Unexpected EOF reading map value")
                if (rejectDuplicateKeys && map.containsKey(key)) {
                    throw CborException("Duplicate CBOR map key: $key")
                }
                if (map.size >= maxContainerItems) {
                    throw CborException("Indefinite map exceeded maxContainerItems ($maxContainerItems)")
                }
                map.put(key, value)
            }
            return map
        }
        val count = checkContainerCount(rawLen, "Map")
        val map = CborMap(isChunked = false)
        for (i in 0 until count) {
            val key = decodeNextInternal(depth) ?: throw CborException("Unexpected EOF reading map key $i/$count")
            val value = decodeNextInternal(depth) ?: throw CborException("Unexpected EOF reading map value $i/$count")
            if (rejectDuplicateKeys && map.containsKey(key)) {
                throw CborException("Duplicate CBOR map key: $key")
            }
            map.put(key, value)
        }
        return map
    }

    private fun decodeSpecial(initialByte: Int): Special {
        return when (SpecialType.ofByte(initialByte)) {
            SpecialType.BREAK -> Special.BREAK
            SpecialType.SIMPLE_VALUE -> when (SimpleValueType.ofByte(initialByte)) {
                SimpleValueType.FALSE -> SimpleValue.FALSE
                SimpleValueType.TRUE -> SimpleValue.TRUE
                SimpleValueType.NULL -> SimpleValue.NULL
                SimpleValueType.UNDEFINED -> SimpleValue.UNDEFINED
                else -> SimpleValue(initialByte and 0x1F)
            }
            SpecialType.SIMPLE_VALUE_NEXT_BYTE -> {
                val v = input.readByte()
                if (v < 0) throw CborException("Unexpected EOF reading simple value")
                SimpleValue(v)
            }
            SpecialType.IEEE_754_HALF_PRECISION_FLOAT -> {
                val bits = input.readU16()
                HalfPrecisionFloat(HalfPrecisionFloat.halfBitsToFloat(bits))
            }
            SpecialType.IEEE_754_SINGLE_PRECISION_FLOAT -> {
                val bits = input.readU32().toInt()
                SinglePrecisionFloat(java.lang.Float.intBitsToFloat(bits))
            }
            SpecialType.IEEE_754_DOUBLE_PRECISION_FLOAT -> {
                val bits = input.readU64()
                DoublePrecisionFloat(java.lang.Double.longBitsToDouble(bits))
            }
            SpecialType.UNALLOCATED -> throw CborException("Unallocated CBOR special type byte 0x${initialByte.toString(16)}")
        }
    }

    companion object {
        private const val INDEFINITE_LENGTH = -1L
        const val DEFAULT_MAX_ALLOCATION_BYTES = 16 * 1024 * 1024
        const val DEFAULT_MAX_NESTING_DEPTH = 128
        const val DEFAULT_MAX_CONTAINER_ITEMS = 1_000_000

        fun decodeSingle(bytes: ByteArray): DataItem {
            val decoder = CborDecoder(bytes)
            return decoder.decodeNext() ?: throw CborException("Empty CBOR input")
        }
    }
}
