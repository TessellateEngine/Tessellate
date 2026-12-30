package com.nitrous.tessellate.cborealis.model

import java.math.BigInteger
import java.util.Arrays

enum class MajorType(val value: Int) {
    INVALID(-1),
    UNSIGNED_INTEGER(0),
    NEGATIVE_INTEGER(1),
    BYTE_STRING(2),
    UNICODE_STRING(3),
    ARRAY(4),
    MAP(5),
    TAG(6),
    SPECIAL(7);

    companion object {
        fun ofByte(b: Int): MajorType = when ((b ushr 5) and 0x7) {
            0 -> UNSIGNED_INTEGER
            1 -> NEGATIVE_INTEGER
            2 -> BYTE_STRING
            3 -> UNICODE_STRING
            4 -> ARRAY
            5 -> MAP
            6 -> TAG
            7 -> SPECIAL
            else -> INVALID
        }
    }
}

sealed class DataItem(val majorType: MajorType) {
    var tag: Tag? = null

    fun setTag(value: Long) {
        tag = Tag(value)
    }

    fun hasTag(): Boolean = tag != null
}

/**
 * Shared base for CBOR integers covering the full 64-bit unsigned argument domain.
 *
 * Preserves [majorType] and raw unsigned 64-bit [rawArgument] (TDD-035.8 §3.1):
 * - For [UnsignedInteger]: logical value = `u` in `[0, 2^64 - 1]`.
 * - For [NegativeInteger]: logical value = `-1 - u` in `[-2^64, -1]`.
 *
 * Uses `Long` fast paths everywhere possible and converts lazily to [BigInteger] only
 * when the caller requests [value] and the logical value exceeds signed `Long` range.
 */
abstract class Number(majorType: MajorType, val rawArgument: Long) : DataItem(majorType) {
    private var cachedBigInt: BigInteger? = null

    val value: BigInteger
        get() = cachedBigInt ?: computeBigInteger().also { cachedBigInt = it }

    abstract fun computeBigInteger(): BigInteger

    fun fitsInSignedLong(): Boolean = when (majorType) {
        MajorType.UNSIGNED_INTEGER -> rawArgument >= 0L
        MajorType.NEGATIVE_INTEGER -> rawArgument >= 0L
        else -> false
    }

    /** Returns signed [Long] value or throws [ArithmeticException] if outside `[Long.MIN_VALUE, Long.MAX_VALUE]`. */
    fun toLongExact(): Long {
        if (!fitsInSignedLong()) {
            throw ArithmeticException("CBOR integer $this exceeds signed Long range")
        }
        return if (majorType == MajorType.UNSIGNED_INTEGER) rawArgument else -1L - rawArgument
    }

    /** Returns signed [Long] matching legacy `Number.getValue().longValue()` narrowing. */
    fun toLong(): Long = if (majorType == MajorType.UNSIGNED_INTEGER) rawArgument else -1L - rawArgument

    fun toUnsignedDecimalString(): String = java.lang.Long.toUnsignedString(rawArgument)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Number) return false
        return majorType == other.majorType && rawArgument == other.rawArgument && tag == other.tag
    }

    override fun hashCode(): Int {
        var result = majorType.hashCode()
        result = 31 * result + rawArgument.hashCode()
        result = 31 * result + (tag?.hashCode() ?: 0)
        return result
    }

    companion object {
        private val TWO_POW_64 = BigInteger.ONE.shiftLeft(64)

        fun unsignedRawToBigInteger(raw: Long): BigInteger {
            return if (raw >= 0L) BigInteger.valueOf(raw) else BigInteger.valueOf(raw).add(TWO_POW_64)
        }

        fun negativeRawToBigInteger(raw: Long): BigInteger {
            return if (raw >= 0L) {
                BigInteger.valueOf(-1L - raw)
            } else {
                BigInteger.ONE.negate().subtract(unsignedRawToBigInteger(raw))
            }
        }
    }
}

class UnsignedInteger private constructor(rawArgument: Long, precomputed: BigInteger?) :
    Number(MajorType.UNSIGNED_INTEGER, rawArgument) {

    constructor(value: Long) : this(
        rawArgument = if (value >= 0L) value else throw IllegalArgumentException("UnsignedInteger cannot be negative: $value"),
        precomputed = null
    )

    constructor(value: BigInteger) : this(
        rawArgument = value.also {
            require(it >= BigInteger.ZERO && it < BigInteger.ONE.shiftLeft(64)) {
                "UnsignedInteger out of RFC 8949 [0, 2^64-1] domain: $it"
            }
        }.toLong(),
        precomputed = value
    )

    override fun computeBigInteger(): BigInteger = unsignedRawToBigInteger(rawArgument)

    override fun toString(): String = java.lang.Long.toUnsignedString(rawArgument)

    companion object {
        fun fromRawUnsigned(rawArgument: Long): UnsignedInteger = UnsignedInteger(rawArgument, null)
    }
}

class NegativeInteger private constructor(rawArgument: Long, precomputed: BigInteger?) :
    Number(MajorType.NEGATIVE_INTEGER, rawArgument) {

    constructor(value: Long) : this(
        rawArgument = if (value < 0L) -1L - value else throw IllegalArgumentException("NegativeInteger must be < 0: $value"),
        precomputed = null
    )

    constructor(value: BigInteger) : this(
        rawArgument = value.also {
            require(it < BigInteger.ZERO && it >= BigInteger.ONE.shiftLeft(64).negate()) {
                "NegativeInteger out of RFC 8949 [-2^64, -1] domain: $it"
            }
        }.let { BigInteger.ONE.negate().subtract(it).toLong() },
        precomputed = value
    )

    override fun computeBigInteger(): BigInteger = negativeRawToBigInteger(rawArgument)

    override fun toString(): String = if (rawArgument >= 0L) {
        (-1L - rawArgument).toString()
    } else {
        computeBigInteger().toString()
    }

    companion object {
        fun fromRawUnsigned(rawArgument: Long): NegativeInteger = NegativeInteger(rawArgument, null)
    }
}

class ByteString(bytes: ByteArray?, var isChunked: Boolean = false) : DataItem(MajorType.BYTE_STRING) {
    val bytes: ByteArray? = bytes

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ByteString) return false
        return isChunked == other.isChunked && Arrays.equals(bytes, other.bytes) && tag == other.tag
    }

    override fun hashCode(): Int = 31 * Arrays.hashCode(bytes) + isChunked.hashCode()
    override fun toString(): String = "ByteString(len=${bytes?.size ?: -1}, chunked=$isChunked)"
}

class UnicodeString(val string: String?, var isChunked: Boolean = false) : DataItem(MajorType.UNICODE_STRING) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UnicodeString) return false
        return string == other.string && isChunked == other.isChunked && tag == other.tag
    }

    override fun hashCode(): Int = 31 * (string?.hashCode() ?: 0) + isChunked.hashCode()
    override fun toString(): String = string ?: "null"
}

class Array(var isChunked: Boolean = false) : DataItem(MajorType.ARRAY) {
    val dataItems: MutableList<DataItem> = ArrayList()

    fun add(item: DataItem): Array = apply { dataItems.add(item) }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Array) return false
        return isChunked == other.isChunked && dataItems == other.dataItems && tag == other.tag
    }

    override fun hashCode(): Int = 31 * dataItems.hashCode() + isChunked.hashCode()
    override fun toString(): String = dataItems.toString()
}

/**
 * CBOR map preserving insertion order (`LinkedHashMap` — avoids `LinkedList` node overhead,
 * TDD-035.8 §3.2 #8) with optional duplicate-key rejection on decode.
 */
class Map(var isChunked: Boolean = false) : DataItem(MajorType.MAP) {
    private val map = LinkedHashMap<DataItem, DataItem>()

    val keys: Collection<DataItem> get() = map.keys
    val values: Collection<DataItem> get() = map.values
    val size: Int get() = map.size

    fun put(key: DataItem, value: DataItem): Map = apply { map[key] = value }

    fun get(key: DataItem): DataItem? = map[key]

    fun remove(key: DataItem): DataItem? = map.remove(key)

    fun containsKey(key: DataItem): Boolean = map.containsKey(key)

    fun entries(): Set<kotlin.collections.Map.Entry<DataItem, DataItem>> = map.entries

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Map) return false
        return isChunked == other.isChunked && map == other.map && tag == other.tag
    }

    override fun hashCode(): Int = 31 * map.hashCode() + isChunked.hashCode()
    override fun toString(): String = map.toString()
}

class Tag(val value: Long) : DataItem(MajorType.TAG) {
    override fun equals(other: Any?): Boolean = other is Tag && value == other.value
    override fun hashCode(): Int = value.hashCode()
    override fun toString(): String = "Tag($value)"
}

enum class SpecialType {
    BREAK,
    SIMPLE_VALUE,
    SIMPLE_VALUE_NEXT_BYTE,
    IEEE_754_HALF_PRECISION_FLOAT,
    IEEE_754_SINGLE_PRECISION_FLOAT,
    IEEE_754_DOUBLE_PRECISION_FLOAT,
    UNALLOCATED;

    companion object {
        fun ofByte(b: Int): SpecialType = when (b and 0x1F) {
            24 -> SIMPLE_VALUE_NEXT_BYTE
            25 -> IEEE_754_HALF_PRECISION_FLOAT
            26 -> IEEE_754_SINGLE_PRECISION_FLOAT
            27 -> IEEE_754_DOUBLE_PRECISION_FLOAT
            31 -> BREAK
            in 28..30 -> UNALLOCATED
            else -> SIMPLE_VALUE
        }
    }
}

open class Special(val specialType: SpecialType) : DataItem(MajorType.SPECIAL) {
    companion object {
        val BREAK = Special(SpecialType.BREAK)
    }

    override fun equals(other: Any?): Boolean = other is Special && specialType == other.specialType && tag == other.tag
    override fun hashCode(): Int = specialType.hashCode()
}

enum class SimpleValueType(val value: Int) {
    FALSE(20),
    TRUE(21),
    NULL(22),
    UNDEFINED(23),
    RESERVED(0),
    UNALLOCATED(0);

    companion object {
        fun ofByte(b: Int): SimpleValueType = when (b and 0x1F) {
            20 -> FALSE
            21 -> TRUE
            22 -> NULL
            23 -> UNDEFINED
            in 24..31 -> RESERVED
            else -> UNALLOCATED
        }
    }
}

class SimpleValue : Special {
    val simpleValueType: SimpleValueType
    val value: Int

    constructor(type: SimpleValueType) : super(SpecialType.SIMPLE_VALUE) {
        simpleValueType = type
        value = type.value
    }

    constructor(rawValue: Int) : super(
        if (rawValue in 0..23) SpecialType.SIMPLE_VALUE else SpecialType.SIMPLE_VALUE_NEXT_BYTE
    ) {
        value = rawValue and 0xFF
        simpleValueType = SimpleValueType.ofByte(value)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SimpleValue) return false
        return value == other.value && tag == other.tag
    }

    override fun hashCode(): Int = 31 * value + (tag?.hashCode() ?: 0)
    override fun toString(): String = simpleValueType.name

    companion object {
        val FALSE = SimpleValue(SimpleValueType.FALSE)
        val TRUE = SimpleValue(SimpleValueType.TRUE)
        val NULL = SimpleValue(SimpleValueType.NULL)
        val UNDEFINED = SimpleValue(SimpleValueType.UNDEFINED)
    }
}

/**
 * IEEE-754 binary16 half-precision float with exact bit-level conversion (TDD-035.8 §3.2 #5).
 *
 * Explicit NaN Policy:
 * - On encode ([floatToHalfBits]): any NaN value is canonicalized to quiet NaN `0x7E00`.
 * - On decode ([halfBitsToFloat]): any NaN pattern (exponent=0x1F, mantissa!=0) decodes to `Float.NaN`.
 * - Non-NaN patterns (zeros, ±Inf, all 2,046 subnormals, all 61,440 normals) round-trip bit-identically!
 */
class HalfPrecisionFloat(val value: Float) : Special(SpecialType.IEEE_754_HALF_PRECISION_FLOAT) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HalfPrecisionFloat) return false
        return java.lang.Float.floatToRawIntBits(value) == java.lang.Float.floatToRawIntBits(other.value) ||
            (value.isNaN() && other.value.isNaN())
    }

    override fun hashCode(): Int = if (value.isNaN()) 0x7FC00000 else java.lang.Float.floatToRawIntBits(value)
    override fun toString(): String = value.toString()

    companion object {
        /** Canonical quiet NaN bit pattern in IEEE-754 binary16 (RFC 8949 §4.2.1). */
        const val CANONICAL_NAN_BITS: Int = 0x7E00

        /** Decodes a 16-bit IEEE-754 binary16 bit pattern (`0..65535`) to 32-bit `Float`. */
        fun halfBitsToFloat(bits: Int): Float {
            val h = bits and 0xFFFF
            val sign = (h ushr 15) shl 31
            val exp = (h ushr 10) and 0x1F
            val mant = h and 0x03FF
            return when (exp) {
                0 -> {
                    if (mant == 0) {
                        java.lang.Float.intBitsToFloat(sign) // +0.0f / -0.0f
                    } else {
                        // Subnormal: normalize mantissa
                        var m = mant
                        var e = -14
                        while ((m and 0x0400) == 0) {
                            m = m shl 1
                            e--
                        }
                        m = m and 0x03FF
                        val fExp = (e + 127) shl 23
                        val fMant = m shl 13
                        java.lang.Float.intBitsToFloat(sign or fExp or fMant)
                    }
                }
                0x1F -> {
                    if (mant == 0) {
                        java.lang.Float.intBitsToFloat(sign or 0x7F800000) // ±Infinity
                    } else {
                        Float.NaN // Explicit NaN policy: decode any binary16 NaN to Float.NaN
                    }
                }
                else -> {
                    val fExp = (exp - 15 + 127) shl 23
                    val fMant = mant shl 13
                    java.lang.Float.intBitsToFloat(sign or fExp or fMant)
                }
            }
        }

        /** Encodes a 32-bit `Float` to 16-bit IEEE-754 binary16 bits using round-to-nearest-even. */
        fun floatToHalfBits(value: Float): Int {
            if (value.isNaN()) return CANONICAL_NAN_BITS
            val fBits = java.lang.Float.floatToRawIntBits(value)
            val sign = (fBits ushr 16) and 0x8000
            val exp = ((fBits ushr 23) and 0xFF) - 127 + 15
            val mant = fBits and 0x007FFFFF

            if (exp >= 31) {
                // Overflow -> ±Infinity
                return sign or 0x7C00
            }
            if (exp <= 0) {
                if (exp < -10) return sign // Underflow -> ±0
                // Subnormal rounding to nearest-even
                val fullMant = mant or 0x00800000
                val shift = 14 - exp
                val shifted = fullMant ushr shift
                val rem = fullMant and ((1 shl shift) - 1)
                val halfway = 1 shl (shift - 1)
                val inc = if (rem > halfway || (rem == halfway && (shifted and 1) != 0)) 1 else 0
                return sign or (shifted + inc)
            }
            // Normal rounding to nearest-even
            val halfMant = mant ushr 13
            val rem = mant and 0x1FFF
            val inc = if (rem > 0x1000 || (rem == 0x1000 && (halfMant and 1) != 0)) 1 else 0
            var result = sign or (exp shl 10) or halfMant
            result += inc
            return result and 0xFFFF
        }

        /** Returns true if [value] can be represented in IEEE-754 binary16 without precision loss. */
        fun isExactHalf(value: Float): Boolean {
            if (value.isNaN()) return true
            val h = floatToHalfBits(value)
            val back = halfBitsToFloat(h)
            return java.lang.Float.floatToRawIntBits(value) == java.lang.Float.floatToRawIntBits(back)
        }
    }
}

class SinglePrecisionFloat(val value: Float) : Special(SpecialType.IEEE_754_SINGLE_PRECISION_FLOAT) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SinglePrecisionFloat) return false
        return java.lang.Float.floatToRawIntBits(value) == java.lang.Float.floatToRawIntBits(other.value) ||
            (value.isNaN() && other.value.isNaN())
    }

    override fun hashCode(): Int = if (value.isNaN()) 0x7FC00000 else java.lang.Float.floatToRawIntBits(value)
    override fun toString(): String = value.toString()
}

class DoublePrecisionFloat(val value: Double) : Special(SpecialType.IEEE_754_DOUBLE_PRECISION_FLOAT) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DoublePrecisionFloat) return false
        return java.lang.Double.doubleToRawLongBits(value) == java.lang.Double.doubleToRawLongBits(other.value) ||
            (value.isNaN() && other.value.isNaN())
    }

    override fun hashCode(): Int = if (value.isNaN()) 0x7FF80000.toInt() else java.lang.Double.doubleToRawLongBits(value).hashCode()
    override fun toString(): String = value.toString()
}
