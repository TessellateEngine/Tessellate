package com.nitrous.tessellate.karmi.simd

/**
 * Bounded byte-scanning acceleration interface for Karmi JSON lexing (TDD-035.8 §2.4).
 *
 * The scalar implementation ([ScalarKarmiByteScanner]) is authoritative.
 * Native backends (e.g., ARM64 NEON) accelerate scanning strictly within `[start, end)`
 * and must NEVER read past [end]. When disabled or unavailable, dispatch falls back to scalar.
 */
interface KarmiByteScanner {
    /** Index of the first non-whitespace byte in `[start, end)`, or [end] if all whitespace. */
    fun skipWhitespace(bytes: ByteArray, start: Int, end: Int): Int

    /** Index of the first `"`, `\`, or control byte (`< 0x20`) in `[start, end)`, or [end]. */
    fun findStringStop(bytes: ByteArray, start: Int, end: Int): Int

    /** Index of the first JSON structural character (`{}[]:,`) in `[start, end)`, or [end]. */
    fun findNextStructural(bytes: ByteArray, start: Int, end: Int): Int

    /** Index of the first non-ASCII-digit byte (`'0'..'9'`) in `[start, end)`, or [end]. */
    fun scanDigits(bytes: ByteArray, start: Int, end: Int): Int

    /**
     * Parses signed base-10 integer digits in `[start, end)` if it fits cleanly in `Long`
     * without overflow; returns `false` on overflow, empty slice, or invalid bytes.
     */
    fun parseLongFast(bytes: ByteArray, start: Int, end: Int, outResult: LongArray): Boolean
}

/**
 * Authoritative pure-Kotlin scalar byte scanner.
 */
object ScalarKarmiByteScanner : KarmiByteScanner {
    override fun skipWhitespace(bytes: ByteArray, start: Int, end: Int): Int {
        val safeEnd = minOf(end, bytes.size)
        var p = start.coerceAtLeast(0)
        while (p < safeEnd) {
            val c = bytes[p].toInt() and 0xFF
            if (c != ' '.code && c != '\n'.code && c != '\r'.code && c != '\t'.code) {
                return p
            }
            p++
        }
        return safeEnd
    }

    override fun findStringStop(bytes: ByteArray, start: Int, end: Int): Int {
        val safeEnd = minOf(end, bytes.size)
        var p = start.coerceAtLeast(0)
        while (p < safeEnd) {
            val c = bytes[p].toInt() and 0xFF
            if (c == '"'.code || c == '\\'.code || c < 0x20) {
                return p
            }
            p++
        }
        return safeEnd
    }

    override fun findNextStructural(bytes: ByteArray, start: Int, end: Int): Int {
        val safeEnd = minOf(end, bytes.size)
        var p = start.coerceAtLeast(0)
        while (p < safeEnd) {
            when (bytes[p].toInt() and 0xFF) {
                '{'.code, '}'.code, '['.code, ']'.code, ':'.code, ','.code -> return p
            }
            p++
        }
        return safeEnd
    }

    override fun scanDigits(bytes: ByteArray, start: Int, end: Int): Int {
        val safeEnd = minOf(end, bytes.size)
        var p = start.coerceAtLeast(0)
        while (p < safeEnd) {
            val d = (bytes[p].toInt() and 0xFF) - '0'.code
            if (d !in 0..9) return p
            p++
        }
        return safeEnd
    }

    override fun parseLongFast(bytes: ByteArray, start: Int, end: Int, outResult: LongArray): Boolean {
        val safeStart = start.coerceAtLeast(0)
        val safeEnd = minOf(end, bytes.size)
        if (safeStart >= safeEnd || outResult.isEmpty()) return false
        var p = safeStart
        val negative = bytes[p] == '-'.code.toByte()
        if (negative) {
            p++
            if (p >= safeEnd) return false
        }
        val minOverflowLimit = if (negative) Long.MIN_VALUE else -Long.MAX_VALUE
        val multMin = minOverflowLimit / 10L
        var result = 0L
        while (p < safeEnd) {
            val digit = (bytes[p].toInt() and 0xFF) - '0'.code
            if (digit !in 0..9) return false
            if (result < multMin) return false
            result *= 10L
            if (result < minOverflowLimit + digit) return false
            result -= digit
            p++
        }
        outResult[0] = if (negative) result else -result
        return true
    }
}

/**
 * Runtime dispatch bridge for Karmi byte scanning.
 * Native ARM64 NEON hook can be registered by `:app`; defaults to [ScalarKarmiByteScanner].
 */
object KarmiByteScannerDispatch {
    const val DEFAULT_MIN_NATIVE_BYTES = 64

    @Volatile
    var nativeEnabled: Boolean = false

    @Volatile
    var minNativeBytes: Int = DEFAULT_MIN_NATIVE_BYTES

    @Volatile
    var nativeScanner: KarmiByteScanner? = null

    @Volatile
    var nativeDispatchCount: Long = 0L
        private set

    @Volatile
    var scalarFallbackCount: Long = 0L
        private set

    fun resetStats() {
        nativeDispatchCount = 0L
        scalarFallbackCount = 0L
    }

    private fun choose(start: Int, end: Int): KarmiByteScanner {
        val native = nativeScanner
        if (nativeEnabled && native != null && (end - start) >= minNativeBytes) {
            nativeDispatchCount++
            return native
        }
        scalarFallbackCount++
        return ScalarKarmiByteScanner
    }

    fun skipWhitespace(bytes: ByteArray, start: Int, end: Int): Int =
        choose(start, end).skipWhitespace(bytes, start, end)

    fun findStringStop(bytes: ByteArray, start: Int, end: Int): Int =
        choose(start, end).findStringStop(bytes, start, end)

    fun findNextStructural(bytes: ByteArray, start: Int, end: Int): Int =
        choose(start, end).findNextStructural(bytes, start, end)

    fun scanDigits(bytes: ByteArray, start: Int, end: Int): Int =
        choose(start, end).scanDigits(bytes, start, end)

    fun parseLongFast(bytes: ByteArray, start: Int, end: Int, outResult: LongArray): Boolean =
        ScalarKarmiByteScanner.parseLongFast(bytes, start, end, outResult)
}
