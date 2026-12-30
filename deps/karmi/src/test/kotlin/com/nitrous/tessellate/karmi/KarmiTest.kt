package com.nitrous.tessellate.karmi

import com.nitrous.tessellate.karmi.buffer.KarmiBuffer
import com.nitrous.tessellate.karmi.dom.KarmiJsonArray
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject
import com.nitrous.tessellate.karmi.dom.KarmiJsonTokener
import com.nitrous.tessellate.karmi.simd.KarmiByteScanner
import com.nitrous.tessellate.karmi.simd.KarmiByteScannerDispatch
import com.nitrous.tessellate.karmi.simd.ScalarKarmiByteScanner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Comprehensive verification for Karmi (TDD-035.8 §2, §7):
 * - UTF-16 String reader vs UTF-8 byte reader parity
 * - Surrogates, escapes, consecutive quotes/backslashes, unaligned slices
 * - `peekNumber()` long overflow / `&&` short-circuit bounds
 * - Allocation-free direct integer writes (`writeDecimalLong`)
 * - `LinkedHashMap` insertion order preservation
 * - DOM (`KarmiJsonObject`, `KarmiJsonArray`, `KarmiJsonTokener.nextClean()`)
 * - Bounded SIMD scanner dispatch & scalar fallback
 * - Reflection adapter parity + throughput benchmark
 */
class KarmiTest {

    data class SampleItem(
        val id: String,
        val count: Int = 7,
        val note: String? = null,
        @param:Json(name = "is_active") val active: Boolean = true
    )

    @After
    fun tearDown() {
        KarmiByteScannerDispatch.nativeEnabled = false
        KarmiByteScannerDispatch.nativeScanner = null
        KarmiByteScannerDispatch.minNativeBytes = KarmiByteScannerDispatch.DEFAULT_MIN_NATIVE_BYTES
        KarmiByteScannerDispatch.resetStats()
    }

    @Test
    fun utf16AndUtf8ReadersMatchOnComplexInputs() {
        val samples = listOf(
            """{"a":"hello","b":123,"c":true,"d":null,"e":[1,2,3]}""",
            """{"emoji":"🚀🎮🔥","escaped":"line1\nline2\t\"quoted\"\\slash\\","u":"\u0041\u03A9\uD83D\uDE80"}""",
            """{"empty":"","quotes":"\"\"\"","backslashes":"\\\\\\","nested":{"x":-0,"y":9223372036854775807,"z":-9223372036854775808}}""",
            """   {  "order_z" : 1 , "order_a" : 2 , "order_m" : 3  }   """,
            """[]""",
            """{}"""
        )
        for (json in samples) {
            val fromStr = JsonReader.ofString(json).readJsonValue()
            val utf8 = json.toByteArray(Charsets.UTF_8)
            val fromBytes = JsonReader.of(utf8).readJsonValue()
            assertEquals("Mismatch for JSON: $json", fromStr, fromBytes)

            // Verify unaligned byte-array slice parity
            val padPrefix = "###".toByteArray(Charsets.UTF_8)
            val padSuffix = "%%%".toByteArray(Charsets.UTF_8)
            val padded = padPrefix + utf8 + padSuffix
            val fromSlice = JsonReader.of(padded, padPrefix.size, utf8.size).readJsonValue()
            assertEquals("Slice mismatch for JSON: $json", fromStr, fromSlice)
        }
    }

    @Test
    fun linkedHashMapInsertionOrderIsPreserved() {
        val json = """{"zeta":1,"alpha":2,"mid":3,"beta":4,"gamma":5}"""
        val mapStr = JsonReader.ofString(json).readJsonValue() as Map<*, *>
        val mapUtf8 = JsonReader.of(json.toByteArray(Charsets.UTF_8)).readJsonValue() as Map<*, *>
        val expected = listOf("zeta", "alpha", "mid", "beta", "gamma")
        assertTrue(mapStr is LinkedHashMap<*, *>)
        assertTrue(mapUtf8 is LinkedHashMap<*, *>)
        assertEquals(expected, mapStr.keys.toList())
        assertEquals(expected, mapUtf8.keys.toList())
    }

    @Test
    fun peekNumberLongBoundsAndOverflow() {
        assertEquals(Long.MAX_VALUE, JsonReader.ofString(Long.MAX_VALUE.toString()).nextLong())
        assertEquals(Long.MIN_VALUE, JsonReader.ofString(Long.MIN_VALUE.toString()).nextLong())
        assertEquals(0L, JsonReader.ofString("0").nextLong())
        assertEquals(0L, JsonReader.ofString("-0").nextLong())

        val utf8Max = Long.MAX_VALUE.toString().toByteArray(Charsets.UTF_8)
        val utf8Min = Long.MIN_VALUE.toString().toByteArray(Charsets.UTF_8)
        assertEquals(Long.MAX_VALUE, JsonReader.of(utf8Max).nextLong())
        assertEquals(Long.MIN_VALUE, JsonReader.of(utf8Min).nextLong())

        val overflowPos = "9223372036854775808"
        val overflowNeg = "-9223372036854775809"
        for (reader in listOf(
            JsonReader.ofString(overflowPos),
            JsonReader.of(overflowPos.toByteArray(Charsets.UTF_8)),
            JsonReader.ofString(overflowNeg),
            JsonReader.of(overflowNeg.toByteArray(Charsets.UTF_8))
        )) {
            try {
                reader.nextLong()
                fail("Expected JsonDataException on Long overflow")
            } catch (_: JsonDataException) {
                // expected
            }
        }
    }

    @Test
    fun directIntegerWritesMatchStandardFormatting() {
        val values = longArrayOf(0L, 1L, -1L, 9L, -9L, 42L, -42L, 123456789L, Int.MAX_VALUE.toLong(), Int.MIN_VALUE.toLong(), Long.MAX_VALUE, Long.MIN_VALUE)
        for (v in values) {
            val buf = KarmiBuffer(32)
            buf.writeDecimalLong(v)
            assertEquals(v.toString(), buf.readUtf8())
        }
    }

    @Test
    fun emptyAndMalformedInputsFailCleanly() {
        for (bad in listOf("", "   ", "{", "[1,2", """{"a":}""")) {
            try {
                JsonReader.ofString(bad).readJsonValue()
                fail("Expected failure for malformed input: '$bad'")
            } catch (_: Exception) {
                // expected
            }
        }
        try {
            JsonReader.of(ByteArray(0)).readJsonValue()
            fail("Expected failure for empty byte array")
        } catch (_: Exception) {
            // expected
        }
    }

    @Test
    fun domAndTokenerNextCleanWork() {
        val obj = KarmiJsonObject("""{"name":"tessellate","count":42,"arr":[1,true,"hi"]}""")
        assertEquals("tessellate", obj.getString("name"))
        assertEquals(42, obj.getInt("count"))
        val arr = obj.getJSONArray("arr")
        assertEquals(3, arr.length())
        assertEquals(1, arr.getInt(0))
        assertTrue(arr.optBoolean(1))
        assertEquals("hi", arr.getString(2))

        val cleanTok = KarmiJsonTokener("""{"ok":true}   """)
        assertTrue(cleanTok.nextValue() is KarmiJsonObject)
        assertEquals('\u0000', cleanTok.nextClean())

        val dirtyTok = KarmiJsonTokener("""{"ok":true} junk""")
        assertTrue(dirtyTok.nextValue() is KarmiJsonObject)
        assertTrue(dirtyTok.nextClean() != '\u0000')
    }

    @Test
    fun scannerRespectsBoundariesAndDispatchesSafely() {
        val data = "   \t\nhello \"world\\next\" {a:1,b:[2]} 12345x".toByteArray(Charsets.UTF_8)
        assertEquals(5, ScalarKarmiByteScanner.skipWhitespace(data, 0, data.size))
        assertEquals(3, ScalarKarmiByteScanner.skipWhitespace(data, 0, 3)) // bounded!
        assertEquals(11, ScalarKarmiByteScanner.findStringStop(data, 5, data.size))
        assertEquals(17, ScalarKarmiByteScanner.findStringStop(data, 12, data.size))
        assertEquals(24, ScalarKarmiByteScanner.findNextStructural(data, 0, data.size))
        assertEquals(data.size - 1, ScalarKarmiByteScanner.scanDigits(data, data.size - 6, data.size))

        val out = LongArray(1)
        assertTrue(ScalarKarmiByteScanner.parseLongFast("9223372036854775807".toByteArray(), 0, 19, out))
        assertEquals(Long.MAX_VALUE, out[0])
        assertTrue(ScalarKarmiByteScanner.parseLongFast("-9223372036854775808".toByteArray(), 0, 20, out))
        assertEquals(Long.MIN_VALUE, out[0])
        assertFalse(ScalarKarmiByteScanner.parseLongFast("9223372036854775808".toByteArray(), 0, 19, out))

        // Dispatch: disabled -> scalar only
        var nativeHits = 0
        val spy = object : KarmiByteScanner by ScalarKarmiByteScanner {
            override fun skipWhitespace(bytes: ByteArray, start: Int, end: Int): Int {
                nativeHits++
                return ScalarKarmiByteScanner.skipWhitespace(bytes, start, end)
            }
        }
        KarmiByteScannerDispatch.resetStats()
        KarmiByteScannerDispatch.nativeScanner = spy
        KarmiByteScannerDispatch.nativeEnabled = false
        KarmiByteScannerDispatch.skipWhitespace(ByteArray(128) { ' '.code.toByte() }, 0, 128)
        assertEquals(0, nativeHits)
        assertEquals(0L, KarmiByteScannerDispatch.nativeDispatchCount)
        assertTrue(KarmiByteScannerDispatch.scalarFallbackCount > 0L)

        // Dispatch: enabled + >= minNativeBytes -> native
        KarmiByteScannerDispatch.nativeEnabled = true
        KarmiByteScannerDispatch.minNativeBytes = 64
        KarmiByteScannerDispatch.skipWhitespace(ByteArray(128) { ' '.code.toByte() }, 0, 128)
        assertEquals(1, nativeHits)
        assertEquals(1L, KarmiByteScannerDispatch.nativeDispatchCount)

        // Dispatch: enabled + < minNativeBytes -> scalar
        KarmiByteScannerDispatch.skipWhitespace(ByteArray(16) { ' '.code.toByte() }, 0, 16)
        assertEquals(1, nativeHits)
    }

    @Test
    fun reflectionAdapterRoundTripsDefaultsAndAliases() {
        val moshi = Moshi.Builder().build()
        val adapter = moshi.adapter(SampleItem::class.java)
        val parsed = adapter.fromJson("""{"id":"dirt","is_active":false}""")
        assertNotNull(parsed)
        assertEquals("dirt", parsed!!.id)
        assertEquals(7, parsed.count)
        assertNull(parsed.note)
        assertFalse(parsed.active)

        val encoded = adapter.toJson(parsed)
        assertEquals(parsed, adapter.fromJson(encoded))
    }

    @Test
    fun benchmarkScalarScannerVsFullParser() {
        val payload = buildString {
            append("""{"entries":[""")
            repeat(64) { idx ->
                if (idx > 0) append(',')
                append("""{"id":"block_$idx","x":$idx,"y":${idx * 2},"ok":true}""")
            }
            append("]}")
        }
        val bytes = payload.toByteArray(Charsets.UTF_8)
        // Warmup
        repeat(50) {
            JsonReader.ofString(payload).readJsonValue()
            JsonReader.of(bytes).readJsonValue()
        }
        val iters = 300
        val t0 = System.nanoTime()
        repeat(iters) {
            JsonReader.ofString(payload).readJsonValue()
        }
        val strNs = (System.nanoTime() - t0) / iters

        val t1 = System.nanoTime()
        repeat(iters) {
            JsonReader.of(bytes).readJsonValue()
        }
        val utf8Ns = (System.nanoTime() - t1) / iters

        val t2 = System.nanoTime()
        var sum = 0
        repeat(iters) {
            sum += ScalarKarmiByteScanner.findStringStop(bytes, 0, bytes.size)
        }
        val scanNs = (System.nanoTime() - t2) / iters
        assertTrue(sum >= 0)
        println("KARMI_BENCH payloadBytes=${bytes.size} strReaderNs=$strNs utf8ReaderNs=$utf8Ns scannerNs=$scanNs")
    }
}
