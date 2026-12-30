package com.nitrous.tessellate.cborealis

import com.nitrous.tessellate.cborealis.model.Array as CborArray
import com.nitrous.tessellate.cborealis.model.ByteString
import com.nitrous.tessellate.cborealis.model.DataItem
import com.nitrous.tessellate.cborealis.model.DoublePrecisionFloat
import com.nitrous.tessellate.cborealis.model.HalfPrecisionFloat
import com.nitrous.tessellate.cborealis.model.Map as CborMap
import com.nitrous.tessellate.cborealis.model.NegativeInteger
import com.nitrous.tessellate.cborealis.model.SimpleValue
import com.nitrous.tessellate.cborealis.model.SinglePrecisionFloat
import com.nitrous.tessellate.cborealis.model.Tag
import com.nitrous.tessellate.cborealis.model.UnicodeString
import com.nitrous.tessellate.cborealis.model.UnsignedInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger

/**
 * Comprehensive verification for CBORealis (TDD-035.8 §3, §7):
 * - ALL 65,536 IEEE-754 binary16 bit patterns + canonical NaN policy (`0x7E00`)
 * - Full RFC 8949 integer domain (`[0, 2^64-1]` and `[-2^64, -1]`)
 * - Canonical map encoding (length-first unsigned bytewise RFC 7049/legacy parity)
 * - Dual-backend parity (`ByteArrayCborInput` vs `BufferedStreamCborInput`)
 * - Duplicate-key rejection, `maxAllocationBytes`, `maxNestingDepth`
 * - Streaming callback API & encode/decode throughput benchmark
 */
class CborealisTest {

    private fun encodeToBytes(item: DataItem, canonical: Boolean = true): ByteArray {
        val baos = ByteArrayOutputStream()
        val enc = CborEncoder(baos)
        if (!canonical) enc.nonCanonical()
        enc.encode(item)
        return baos.toByteArray()
    }

    private fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun all65536HalfFloatBitPatternsRoundTripWithCanonicalNaNPolicy() {
        var nanCount = 0
        for (bits in 0..0xFFFF) {
            val f = HalfPrecisionFloat.halfBitsToFloat(bits)
            val exp = (bits ushr 10) and 0x1F
            val mant = bits and 0x03FF
            if (exp == 0x1F && mant != 0) {
                nanCount++
                assertTrue("Expected NaN for bits=0x${bits.toString(16)}", f.isNaN())
                assertEquals(
                    "NaN must canonicalize to 0x7E00",
                    HalfPrecisionFloat.CANONICAL_NAN_BITS,
                    HalfPrecisionFloat.floatToHalfBits(f)
                )
            } else {
                val reencoded = HalfPrecisionFloat.floatToHalfBits(f)
                assertEquals(
                    "Half-float mismatch at bits=0x${bits.toString(16)} (float=$f -> 0x${reencoded.toString(16)})",
                    bits,
                    reencoded
                )
            }
        }
        assertEquals(2046, nanCount)
    }

    @Test
    fun full64BitUnsignedAndNegativeIntegerDomainsRoundTrip() {
        val two64Minus1 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)
        val negTwo64 = BigInteger.ONE.shiftLeft(64).negate()

        val items = listOf(
            UnsignedInteger(0L),
            UnsignedInteger(23L),
            UnsignedInteger(24L),
            UnsignedInteger(Long.MAX_VALUE),
            UnsignedInteger(BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)),
            UnsignedInteger(two64Minus1),
            NegativeInteger(-1L),
            NegativeInteger(-24L),
            NegativeInteger(-25L),
            NegativeInteger(Long.MIN_VALUE),
            NegativeInteger(BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.ONE)),
            NegativeInteger(negTwo64)
        )

        for (item in items) {
            val bytes = encodeToBytes(item)
            val fromArray = CborDecoder(bytes).decode().single()
            val fromStream = CborDecoder(ByteArrayInputStream(bytes)).decode().single()
            assertEquals(item, fromArray)
            assertEquals(item, fromStream)
            assertEquals((item as com.nitrous.tessellate.cborealis.model.Number).value, (fromArray as com.nitrous.tessellate.cborealis.model.Number).value)
        }

        // Known RFC 8949 wire encodings
        assertEquals("1bffffffffffffffff", toHex(encodeToBytes(UnsignedInteger(two64Minus1))))
        assertEquals("3bffffffffffffffff", toHex(encodeToBytes(NegativeInteger(negTwo64))))
        assertEquals("3903e7", toHex(encodeToBytes(NegativeInteger(-1000L))))
    }

    @Test
    fun canonicalMapEncodingUsesLengthFirstUnsignedBytewiseOrder() {
        val map = CborMap().apply {
            put(UnicodeString("bb"), UnsignedInteger(1))
            put(UnicodeString("z"), UnsignedInteger(2))
            put(UnicodeString("a"), UnsignedInteger(3))
            put(UnicodeString("aa"), UnsignedInteger(4))
            put(UnsignedInteger(100), UnsignedInteger(5))
            put(UnsignedInteger(10), UnsignedInteger(6))
        }
        val encoded = encodeToBytes(map, canonical = true)
        // Re-encode with shuffled insertion order — output bytes MUST be identical
        val shuffled = CborMap().apply {
            put(UnsignedInteger(10), UnsignedInteger(6))
            put(UnicodeString("aa"), UnsignedInteger(4))
            put(UnicodeString("a"), UnsignedInteger(3))
            put(UnsignedInteger(100), UnsignedInteger(5))
            put(UnicodeString("z"), UnsignedInteger(2))
            put(UnicodeString("bb"), UnsignedInteger(1))
        }
        assertArrayEquals(encoded, encodeToBytes(shuffled, canonical = true))

        // Verify exact canonical order: 10 (1 byte 0a), 100 (2 bytes 1864), "a" (2 bytes 6161), "z" (2 bytes 617a), "aa" (3 bytes 626161), "bb" (3 bytes 626262)
        val expectedHex = "a6" + "0a06" + "186405" + "616103" + "617a02" + "62616104" + "62626201"
        assertEquals(expectedHex, toHex(encoded))
    }

    @Test
    fun dualBackendsMatchOnComplexNestedPayload() {
        val payload = CborMap().apply {
            put(UnicodeString("bytes"), ByteString(byteArrayOf(0, 1, 2, 127, -128, -1)))
            put(UnicodeString("unicode"), UnicodeString("Tessellate 🚀 αβγ"))
            put(UnicodeString("floats"), CborArray().apply {
                add(HalfPrecisionFloat(1.5f))
                add(SinglePrecisionFloat(3.14159f))
                add(DoublePrecisionFloat(Math.PI))
            })
            put(UnicodeString("specials"), CborArray().apply {
                add(SimpleValue.TRUE)
                add(SimpleValue.FALSE)
                add(SimpleValue.NULL)
                add(SimpleValue.UNDEFINED)
            })
            val tagged = UnicodeString("2026-12-30T00:00:00Z")
            tagged.tag = Tag(0)
            put(UnicodeString("ts"), tagged)
        }
        val bytes = encodeToBytes(payload)
        val fromArray = CborDecoder(bytes).decode().single()
        val fromStream = CborDecoder(ByteArrayInputStream(bytes)).decode().single()
        assertEquals(payload, fromArray)
        assertEquals(payload, fromStream)

        val streamed = mutableListOf<DataItem>()
        CborDecoder(bytes).decode { streamed.add(it) }
        assertEquals(1, streamed.size)
        assertEquals(payload, streamed[0])
    }

    @Test
    fun duplicateKeysAllocationLimitAndNestingDepthAreEnforced() {
        // Duplicate key: {1: 2, 1: 3}
        val dupMapBytes = byteArrayOf(0xA2.toByte(), 0x01, 0x02, 0x01, 0x03)
        // Allowed by default
        assertEquals(1, (CborDecoder(dupMapBytes).decode().single() as CborMap).size)
        // Rejected when enabled
        try {
            CborDecoder(dupMapBytes).setRejectDuplicateKeys(true).decode()
            fail("Expected CborException on duplicate key")
        } catch (_: CborException) {
            // expected
        }

        // maxAllocationBytes guard against forged massive byte-string header
        val hugeHeader = byteArrayOf(0x5A, 0x7F, 0x00, 0x00, 0x00)
        try {
            CborDecoder(hugeHeader).setMaxAllocationBytes(1024).decode()
            fail("Expected CborException on oversized allocation")
        } catch (_: CborException) {
            // expected
        }

        // maxNestingDepth guard
        var deep: DataItem = UnsignedInteger(1)
        repeat(100) {
            deep = CborArray().add(deep)
        }
        try {
            val enc = CborEncoder(ByteArrayOutputStream()).setMaxNestingDepth(32)
            enc.encode(deep)
            fail("Expected CborException on encode nesting overflow")
        } catch (_: CborException) {
            // expected
        }
        val deepBytes = ByteArray(100) { 0x81.toByte() } + byteArrayOf(0x01)
        try {
            CborDecoder(deepBytes).setMaxNestingDepth(32).decode()
            fail("Expected CborException on decode nesting overflow")
        } catch (_: CborException) {
            // expected
        }
    }

    @Test
    fun benchmarkEncodeAndDualBackendDecode() {
        val map = CborMap().apply {
            repeat(64) { i ->
                put(UnicodeString("key_$i"), CborArray().apply {
                    add(UnsignedInteger(i.toLong()))
                    add(UnicodeString("val_$i"))
                    add(DoublePrecisionFloat(i * 1.25))
                })
            }
        }
        val bytes = encodeToBytes(map)
        repeat(50) {
            encodeToBytes(map)
            CborDecoder(bytes).decode()
            CborDecoder(ByteArrayInputStream(bytes)).decode()
        }
        val iters = 200
        val t0 = System.nanoTime()
        repeat(iters) { encodeToBytes(map) }
        val encNs = (System.nanoTime() - t0) / iters

        val t1 = System.nanoTime()
        repeat(iters) { CborDecoder(bytes).decode() }
        val arrDecNs = (System.nanoTime() - t1) / iters

        val t2 = System.nanoTime()
        repeat(iters) { CborDecoder(ByteArrayInputStream(bytes)).decode() }
        val streamDecNs = (System.nanoTime() - t2) / iters

        println("CBOREALIS_BENCH bytes=${bytes.size} encodeNs=$encNs arrayDecodeNs=$arrDecNs streamDecodeNs=$streamDecNs")
    }
}
