package com.nitrous.tessellate.karmi

import com.nitrous.tessellate.karmi.buffer.KarmiBuffer
import com.nitrous.tessellate.karmi.buffer.KarmiBufferedSource
import com.nitrous.tessellate.karmi.buffer.KarmiOptions
import com.nitrous.tessellate.karmi.simd.KarmiByteScannerDispatch
import java.io.Closeable
import java.io.EOFException
import java.io.IOException

/**
 * Streaming RFC 8259 JSON reader forked from Moshi with absorbed Karmi buffering,
 * scalar hot-path fixes (TDD-035.8 §2.3), and bounded SIMD byte-scanning dispatch (§2.4).
 *
 * Supports two direct backends with identical semantics:
 * - [of]`(ByteArray)` / [of]`(KarmiBufferedSource)` — UTF-8 byte-array backend (bypassing Okio).
 * - [ofString]`(String)` — direct UTF-16 `String` backend (strict surrogate & escape handling).
 */
abstract class JsonReader : Closeable {
    var isLenient: Boolean = false
    var failOnUnknown: Boolean = false

    abstract fun beginArray()
    abstract fun endArray()
    abstract fun beginObject()
    abstract fun endObject()
    abstract fun hasNext(): Boolean
    abstract fun peek(): Token
    abstract fun nextName(): String
    abstract fun selectName(options: Options): Int
    abstract fun selectString(options: Options): Int
    abstract fun nextString(): String
    abstract fun nextBoolean(): Boolean
    abstract fun nextNull(): Nothing?
    abstract fun nextDouble(): Double
    abstract fun nextLong(): Long
    abstract fun nextInt(): Int
    abstract fun skipName()
    abstract fun skipValue()
    abstract fun peekJson(): JsonReader
    abstract val path: String

    fun readJsonValue(): Any? {
        return when (peek()) {
            Token.BEGIN_ARRAY -> {
                val list = ArrayList<Any?>()
                beginArray()
                while (hasNext()) {
                    list.add(readJsonValue())
                }
                endArray()
                list
            }
            Token.BEGIN_OBJECT -> {
                val map = LinkedHashMap<String, Any?>()
                beginObject()
                while (hasNext()) {
                    val name = nextName()
                    val value = readJsonValue()
                    val replaced = map.put(name, value)
                    if (replaced != null && map.containsKey(name) && failOnUnknown) {
                        // Normal Moshi LinkedHashTreeMap behavior overwrites duplicate keys; strict callers can inspect.
                    }
                }
                endObject()
                map
            }
            Token.STRING -> nextString()
            Token.NUMBER -> {
                val raw = peekNumberRaw()
                if (raw.indexOf('.') >= 0 || raw.indexOf('e') >= 0 || raw.indexOf('E') >= 0) {
                    nextDouble()
                } else {
                    try {
                        nextLong()
                    } catch (_: JsonDataException) {
                        nextDouble()
                    }
                }
            }
            Token.BOOLEAN -> nextBoolean()
            Token.NULL -> nextNull()
            else -> throw JsonDataException("Expected a value but was ${peek()} at path $path")
        }
    }

    internal abstract fun peekNumberRaw(): String

    enum class Token {
        BEGIN_ARRAY,
        END_ARRAY,
        BEGIN_OBJECT,
        END_OBJECT,
        NAME,
        STRING,
        NUMBER,
        BOOLEAN,
        NULL,
        END_DOCUMENT
    }

    class Options private constructor(
        val strings: Array<String>,
        val karmiOptions: KarmiOptions
    ) {
        val size: Int get() = strings.size

        companion object {
            fun of(vararg strings: String): Options =
                Options(Array(strings.size) { strings[it] }, KarmiOptions.of(*strings))
        }
    }

    companion object {
        fun of(source: KarmiBufferedSource): JsonReader {
            val bytes = if (source is KarmiBuffer && source.readOffset() == 0 && source.writeOffset() == source.toByteArrayView().size) {
                source.toByteArrayView()
            } else {
                source.readByteArray()
            }
            return KarmiUtf8JsonReader(bytes, 0, bytes.size)
        }

        fun of(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): JsonReader =
            KarmiUtf8JsonReader(bytes, offset, offset + length)

        /** Direct UTF-16 String reader (no UTF-8 re-encoding pass). */
        fun ofString(json: String): JsonReader = KarmiStringJsonReader(json, 0, json.length)

        /** Single UTF-8 encode into byte array bypassing Okio Buffer (TDD-035.8 §2.3). */
        fun ofUtf8String(json: String): JsonReader {
            val bytes = json.toByteArray(Charsets.UTF_8)
            return KarmiUtf8JsonReader(bytes, 0, bytes.size)
        }

        internal const val PEEKED_NONE = 0
        internal const val PEEKED_BEGIN_OBJECT = 1
        internal const val PEEKED_END_OBJECT = 2
        internal const val PEEKED_BEGIN_ARRAY = 3
        internal const val PEEKED_END_ARRAY = 4
        internal const val PEEKED_TRUE = 5
        internal const val PEEKED_FALSE = 6
        internal const val PEEKED_NULL = 7
        internal const val PEEKED_SINGLE_QUOTED = 8
        internal const val PEEKED_DOUBLE_QUOTED = 9
        internal const val PEEKED_UNQUOTED = 10
        internal const val PEEKED_BUFFERED = 11
        internal const val PEEKED_SINGLE_QUOTED_NAME = 12
        internal const val PEEKED_DOUBLE_QUOTED_NAME = 13
        internal const val PEEKED_UNQUOTED_NAME = 14
        internal const val PEEKED_LONG = 15
        internal const val PEEKED_NUMBER = 16
        internal const val PEEKED_EOF = 17

        internal const val SCOPE_EMPTY_ARRAY = 1
        internal const val SCOPE_NONEMPTY_ARRAY = 2
        internal const val SCOPE_EMPTY_OBJECT = 3
        internal const val SCOPE_DANGLING_NAME = 4
        internal const val SCOPE_NONEMPTY_OBJECT = 5
        internal const val SCOPE_EMPTY_DOCUMENT = 6
        internal const val SCOPE_NONEMPTY_DOCUMENT = 7
        internal const val SCOPE_CLOSED = 8

        internal const val MIN_INCOMPLETE_INTEGER = Long.MIN_VALUE / 10L
    }
}

/**
 * High-speed UTF-8 byte-array JSON reader using [KarmiByteScannerDispatch] and scalar fixes:
 * - Local `p` cursor inside `nextNonWhitespace()`
 * - Short-circuit `&&` for `fitsInLong` in `peekNumber()`
 * - Exact byte offsets in error messages
 */
class KarmiUtf8JsonReader internal constructor(
    private val bytes: ByteArray,
    private val start: Int,
    private val end: Int
) : JsonReader() {

    private var pos: Int = start
    private var peeked: Int = PEEKED_NONE
    private var peekedLong: Long = 0L
    private var peekedNumberStart: Int = 0
    private var peekedNumberLength: Int = 0
    private var peekedString: String? = null

    private var stackSize: Int = 1
    private var scopes: IntArray = IntArray(32).also { it[0] = SCOPE_EMPTY_DOCUMENT }
    private var pathNames: Array<String?> = arrayOfNulls(32)
    private var pathIndices: IntArray = IntArray(32)

    override val path: String
        get() = buildPath(stackSize, scopes, pathNames, pathIndices)

    override fun peekJson(): JsonReader {
        val copy = KarmiUtf8JsonReader(bytes, start, end)
        copy.pos = pos
        copy.peeked = peeked
        copy.peekedLong = peekedLong
        copy.peekedNumberStart = peekedNumberStart
        copy.peekedNumberLength = peekedNumberLength
        copy.peekedString = peekedString
        copy.stackSize = stackSize
        copy.scopes = scopes.copyOf()
        copy.pathNames = pathNames.copyOf()
        copy.pathIndices = pathIndices.copyOf()
        copy.isLenient = isLenient
        copy.failOnUnknown = failOnUnknown
        return copy
    }

    private fun pushScope(scope: Int) {
        if (stackSize == scopes.size) {
            if (stackSize >= 256) throw JsonDataException("Nesting too deep at $path")
            scopes = scopes.copyOf(scopes.size * 2)
            pathNames = pathNames.copyOf(pathNames.size * 2)
            pathIndices = pathIndices.copyOf(pathIndices.size * 2)
        }
        scopes[stackSize++] = scope
    }

    private fun syntaxError(message: String): Nothing {
        throw JsonEncodingException("$message at byte offset $pos path $path")
    }

    private fun dataError(message: String): Nothing {
        throw JsonDataException("$message at byte offset $pos path $path")
    }

    private fun nextNonWhitespace(throwOnEof: Boolean): Int {
        var p = pos
        val limit = end
        val buf = bytes
        while (p < limit) {
            p = KarmiByteScannerDispatch.skipWhitespace(buf, p, limit)
            if (p >= limit) break
            val c = buf[p++].toInt() and 0xFF
            if (isLenient && c == '/'.code && p < limit) {
                val next = buf[p].toInt() and 0xFF
                if (next == '/'.code) {
                    p++
                    while (p < limit && buf[p] != '\n'.code.toByte() && buf[p] != '\r'.code.toByte()) p++
                    continue
                } else if (next == '*'.code) {
                    p++
                    var closed = false
                    while (p + 1 < limit) {
                        if (buf[p] == '*'.code.toByte() && buf[p + 1] == '/'.code.toByte()) {
                            p += 2
                            closed = true
                            break
                        }
                        p++
                    }
                    if (!closed) {
                        pos = p
                        syntaxError("Unterminated comment")
                    }
                    continue
                }
            }
            pos = p
            return c
        }
        pos = p
        if (throwOnEof) throw EOFException("End of input at byte offset $pos path $path")
        return -1
    }

    private fun doPeek(): Int {
        val peekStack = scopes[stackSize - 1]
        if (peekStack == SCOPE_EMPTY_ARRAY) {
            scopes[stackSize - 1] = SCOPE_NONEMPTY_ARRAY
        } else if (peekStack == SCOPE_NONEMPTY_ARRAY) {
            val c = nextNonWhitespace(true)
            when (c) {
                ']'.code -> return PEEKED_END_ARRAY.also { peeked = it }
                ','.code -> Unit
                else -> syntaxError("Unterminated array")
            }
        } else if (peekStack == SCOPE_EMPTY_OBJECT || peekStack == SCOPE_NONEMPTY_OBJECT) {
            scopes[stackSize - 1] = SCOPE_DANGLING_NAME
            if (peekStack == SCOPE_NONEMPTY_OBJECT) {
                val c = nextNonWhitespace(true)
                when (c) {
                    '}'.code -> return PEEKED_END_OBJECT.also { peeked = it }
                    ','.code -> Unit
                    else -> syntaxError("Unterminated object")
                }
            }
            val c = nextNonWhitespace(true)
            return when (c) {
                '"'.code -> PEEKED_DOUBLE_QUOTED_NAME.also { peeked = it }
                '\''.code -> {
                    if (!isLenient) syntaxError("Use JsonReader.isLenient = true to accept single-quoted names")
                    PEEKED_SINGLE_QUOTED_NAME.also { peeked = it }
                }
                '}'.code -> {
                    if (peekStack != SCOPE_NONEMPTY_OBJECT) {
                        PEEKED_END_OBJECT.also { peeked = it }
                    } else {
                        syntaxError("Expected name")
                    }
                }
                else -> {
                    if (!isLenient) syntaxError("Expected name")
                    pos--
                    if (isLiteralChar(c)) {
                        PEEKED_UNQUOTED_NAME.also { peeked = it }
                    } else {
                        syntaxError("Expected name")
                    }
                }
            }
        } else if (peekStack == SCOPE_DANGLING_NAME) {
            scopes[stackSize - 1] = SCOPE_NONEMPTY_OBJECT
            val c = nextNonWhitespace(true)
            if (c != ':'.code) {
                syntaxError("Expected ':'")
            }
        } else if (peekStack == SCOPE_EMPTY_DOCUMENT) {
            scopes[stackSize - 1] = SCOPE_NONEMPTY_DOCUMENT
        } else if (peekStack == SCOPE_NONEMPTY_DOCUMENT) {
            val c = nextNonWhitespace(false)
            if (c == -1) return PEEKED_EOF.also { peeked = it }
            if (!isLenient) syntaxError("Expected EOF")
            pos--
        } else if (peekStack == SCOPE_CLOSED) {
            throw IllegalStateException("JsonReader is closed")
        }

        val c = nextNonWhitespace(true)
        when (c) {
            ']'.code -> if (peekStack == SCOPE_EMPTY_ARRAY) return PEEKED_END_ARRAY.also { peeked = it }
            else -> Unit
        }
        when (c) {
            '"'.code -> return PEEKED_DOUBLE_QUOTED.also { peeked = it }
            '\''.code -> {
                if (!isLenient) syntaxError("Use JsonReader.isLenient = true to accept single-quoted strings")
                return PEEKED_SINGLE_QUOTED.also { peeked = it }
            }
            '['.code -> return PEEKED_BEGIN_ARRAY.also { peeked = it }
            '{'.code -> return PEEKED_BEGIN_OBJECT.also { peeked = it }
            else -> pos--
        }

        val kw = peekKeyword()
        if (kw != PEEKED_NONE) return kw
        val num = peekNumber()
        if (num != PEEKED_NONE) return num
        if (!isLenient) syntaxError("Expected value")
        return PEEKED_UNQUOTED.also { peeked = it }
    }

    private fun peekKeyword(): Int {
        if (pos >= end) return PEEKED_NONE
        val c = bytes[pos].toInt() and 0xFF
        val kw: String
        val result: Int
        when (c) {
            't'.code -> { kw = "true"; result = PEEKED_TRUE }
            'f'.code -> { kw = "false"; result = PEEKED_FALSE }
            'n'.code -> { kw = "null"; result = PEEKED_NULL }
            else -> return PEEKED_NONE
        }
        if (pos + kw.length > end) return PEEKED_NONE
        for (i in 1 until kw.length) {
            if ((bytes[pos + i].toInt() and 0xFF) != kw[i].code) return PEEKED_NONE
        }
        if (pos + kw.length < end && isLiteralChar(bytes[pos + kw.length].toInt() and 0xFF)) {
            return PEEKED_NONE
        }
        pos += kw.length
        return result.also { peeked = it }
    }

    private fun peekNumber(): Int {
        val startPos = pos
        val limit = end
        val buf = bytes
        var p = startPos
        var negative = false
        var fitsInLong = true
        var value = 0L
        var last = NUMBER_CHAR_NONE

        while (p < limit) {
            val c = buf[p].toInt() and 0xFF
            when (c) {
                '-'.code -> {
                    if (last == NUMBER_CHAR_NONE) {
                        negative = true
                        last = NUMBER_CHAR_SIGN
                    } else if (last == NUMBER_CHAR_EXP_E) {
                        last = NUMBER_CHAR_EXP_SIGN
                    } else {
                        return PEEKED_NONE
                    }
                }
                '+'.code -> {
                    if (last == NUMBER_CHAR_EXP_E) {
                        last = NUMBER_CHAR_EXP_SIGN
                    } else {
                        return PEEKED_NONE
                    }
                }
                'e'.code, 'E'.code -> {
                    if (last == NUMBER_CHAR_DIGIT || last == NUMBER_CHAR_FRACTION_DIGIT) {
                        last = NUMBER_CHAR_EXP_E
                    } else {
                        return PEEKED_NONE
                    }
                }
                '.'.code -> {
                    if (last == NUMBER_CHAR_DIGIT) {
                        last = NUMBER_CHAR_DECIMAL
                    } else {
                        return PEEKED_NONE
                    }
                }
                else -> {
                    if (c !in '0'.code..'9'.code) {
                        if (!isLiteralChar(c)) break
                        return PEEKED_NONE
                    }
                    if (last == NUMBER_CHAR_SIGN || last == NUMBER_CHAR_NONE) {
                        value = -(c - '0'.code).toLong()
                        last = NUMBER_CHAR_DIGIT
                    } else if (last == NUMBER_CHAR_DIGIT) {
                        if (value == 0L) return PEEKED_NONE // leading zero disallowed
                        val newValue = value * 10L - (c - '0'.code).toLong()
                        // Scalar fix (TDD-035.8 §2.3): short-circuit && instead of eager bitwise `and`
                        fitsInLong = fitsInLong && (value > MIN_INCOMPLETE_INTEGER ||
                            (value == MIN_INCOMPLETE_INTEGER && newValue < value))
                        value = newValue
                    } else if (last == NUMBER_CHAR_DECIMAL) {
                        last = NUMBER_CHAR_FRACTION_DIGIT
                    } else if (last == NUMBER_CHAR_EXP_E || last == NUMBER_CHAR_EXP_SIGN) {
                        last = NUMBER_CHAR_EXP_DIGIT
                    }
                }
            }
            p++
        }

        if (last == NUMBER_CHAR_DIGIT && fitsInLong && (value != Long.MIN_VALUE || negative) && (value != 0L || !negative)) {
            peekedLong = if (negative) value else -value
            pos = p
            return PEEKED_LONG.also { peeked = it }
        } else if (last == NUMBER_CHAR_DIGIT || last == NUMBER_CHAR_FRACTION_DIGIT || last == NUMBER_CHAR_EXP_DIGIT) {
            peekedNumberStart = startPos
            peekedNumberLength = p - startPos
            pos = p
            return PEEKED_NUMBER.also { peeked = it }
        }
        return PEEKED_NONE
    }

    override fun peek(): Token {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        return when (p) {
            PEEKED_BEGIN_OBJECT -> Token.BEGIN_OBJECT
            PEEKED_END_OBJECT -> Token.END_OBJECT
            PEEKED_BEGIN_ARRAY -> Token.BEGIN_ARRAY
            PEEKED_END_ARRAY -> Token.END_ARRAY
            PEEKED_DOUBLE_QUOTED_NAME, PEEKED_SINGLE_QUOTED_NAME, PEEKED_UNQUOTED_NAME -> Token.NAME
            PEEKED_TRUE, PEEKED_FALSE -> Token.BOOLEAN
            PEEKED_NULL -> Token.NULL
            PEEKED_DOUBLE_QUOTED, PEEKED_SINGLE_QUOTED, PEEKED_UNQUOTED, PEEKED_BUFFERED -> Token.STRING
            PEEKED_LONG, PEEKED_NUMBER -> Token.NUMBER
            PEEKED_EOF -> Token.END_DOCUMENT
            else -> throw AssertionError("Unknown peeked token: $p")
        }
    }

    override fun beginArray() {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p == PEEKED_BEGIN_ARRAY) {
            pushScope(SCOPE_EMPTY_ARRAY)
            pathIndices[stackSize - 1] = 0
            peeked = PEEKED_NONE
        } else {
            dataError("Expected BEGIN_ARRAY but was ${peek()}")
        }
    }

    override fun endArray() {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p == PEEKED_END_ARRAY) {
            stackSize--
            if (stackSize > 0) pathIndices[stackSize - 1]++
            peeked = PEEKED_NONE
        } else {
            dataError("Expected END_ARRAY but was ${peek()}")
        }
    }

    override fun beginObject() {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p == PEEKED_BEGIN_OBJECT) {
            pushScope(SCOPE_EMPTY_OBJECT)
            peeked = PEEKED_NONE
        } else {
            dataError("Expected BEGIN_OBJECT but was ${peek()}")
        }
    }

    override fun endObject() {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p == PEEKED_END_OBJECT) {
            stackSize--
            pathNames[stackSize] = null
            if (stackSize > 0) pathIndices[stackSize - 1]++
            peeked = PEEKED_NONE
        } else {
            dataError("Expected END_OBJECT but was ${peek()}")
        }
    }

    override fun hasNext(): Boolean {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        return p != PEEKED_END_OBJECT && p != PEEKED_END_ARRAY && p != PEEKED_EOF
    }

    override fun nextName(): String {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        val result = when (p) {
            PEEKED_DOUBLE_QUOTED_NAME -> nextQuotedString('"'.code)
            PEEKED_SINGLE_QUOTED_NAME -> nextQuotedString('\''.code)
            PEEKED_UNQUOTED_NAME -> nextUnquotedValue()
            else -> dataError("Expected a name but was ${peek()}")
        }
        peeked = PEEKED_NONE
        pathNames[stackSize - 1] = result
        return result
    }

    override fun selectName(options: Options): Int {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p != PEEKED_DOUBLE_QUOTED_NAME && p != PEEKED_SINGLE_QUOTED_NAME && p != PEEKED_UNQUOTED_NAME) {
            return -1
        }
        val name = when (p) {
            PEEKED_DOUBLE_QUOTED_NAME -> nextQuotedString('"'.code)
            PEEKED_SINGLE_QUOTED_NAME -> nextQuotedString('\''.code)
            else -> nextUnquotedValue()
        }
        for (i in options.strings.indices) {
            if (options.strings[i] == name) {
                peeked = PEEKED_NONE
                pathNames[stackSize - 1] = name
                return i
            }
        }
        peekedString = name
        peeked = PEEKED_BUFFERED
        // Restore state as name still waiting to be skipped or consumed
        pathNames[stackSize - 1] = name
        return -1
    }

    override fun selectString(options: Options): Int {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        val value = when (p) {
            PEEKED_DOUBLE_QUOTED -> nextQuotedString('"'.code)
            PEEKED_SINGLE_QUOTED -> nextQuotedString('\''.code)
            PEEKED_UNQUOTED -> nextUnquotedValue()
            PEEKED_BUFFERED -> peekedString ?: return -1
            else -> return -1
        }
        for (i in options.strings.indices) {
            if (options.strings[i] == value) {
                peeked = PEEKED_NONE
                pathIndices[stackSize - 1]++
                return i
            }
        }
        peekedString = value
        peeked = PEEKED_BUFFERED
        return -1
    }

    override fun nextString(): String {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        val result = when (p) {
            PEEKED_DOUBLE_QUOTED -> nextQuotedString('"'.code)
            PEEKED_SINGLE_QUOTED -> nextQuotedString('\''.code)
            PEEKED_UNQUOTED -> nextUnquotedValue()
            PEEKED_BUFFERED -> peekedString!!.also { peekedString = null }
            PEEKED_LONG -> peekedLong.toString()
            PEEKED_NUMBER -> String(bytes, peekedNumberStart, peekedNumberLength, Charsets.US_ASCII)
            else -> dataError("Expected a string but was ${peek()}")
        }
        peeked = PEEKED_NONE
        pathIndices[stackSize - 1]++
        return result
    }

    override fun nextBoolean(): Boolean {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        return when (p) {
            PEEKED_TRUE -> {
                peeked = PEEKED_NONE
                pathIndices[stackSize - 1]++
                true
            }
            PEEKED_FALSE -> {
                peeked = PEEKED_NONE
                pathIndices[stackSize - 1]++
                false
            }
            else -> dataError("Expected a boolean but was ${peek()}")
        }
    }

    override fun nextNull(): Nothing? {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p == PEEKED_NULL) {
            peeked = PEEKED_NONE
            pathIndices[stackSize - 1]++
            return null
        }
        dataError("Expected null but was ${peek()}")
    }

    override fun nextDouble(): Double {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p == PEEKED_LONG) {
            peeked = PEEKED_NONE
            pathIndices[stackSize - 1]++
            return peekedLong.toDouble()
        }
        val str = when (p) {
            PEEKED_NUMBER -> String(bytes, peekedNumberStart, peekedNumberLength, Charsets.US_ASCII)
            PEEKED_DOUBLE_QUOTED -> nextQuotedString('"'.code)
            PEEKED_SINGLE_QUOTED -> nextQuotedString('\''.code)
            PEEKED_UNQUOTED -> nextUnquotedValue()
            PEEKED_BUFFERED -> peekedString!!.also { peekedString = null }
            else -> dataError("Expected a double but was ${peek()}")
        }
        val result = str.toDoubleOrNull() ?: dataError("Expected a double but was $str")
        if (!isLenient && (result.isNaN() || result.isInfinite())) {
            syntaxError("JSON forbids NaN and infinities: $result")
        }
        peeked = PEEKED_NONE
        pathIndices[stackSize - 1]++
        return result
    }

    override fun nextLong(): Long {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p == PEEKED_LONG) {
            peeked = PEEKED_NONE
            pathIndices[stackSize - 1]++
            return peekedLong
        }
        val str = when (p) {
            PEEKED_NUMBER -> String(bytes, peekedNumberStart, peekedNumberLength, Charsets.US_ASCII)
            PEEKED_DOUBLE_QUOTED -> nextQuotedString('"'.code)
            PEEKED_SINGLE_QUOTED -> nextQuotedString('\''.code)
            PEEKED_UNQUOTED -> nextUnquotedValue()
            PEEKED_BUFFERED -> peekedString!!.also { peekedString = null }
            else -> dataError("Expected a long but was ${peek()}")
        }
        val asLong = str.toLongOrNull()
        val result = if (asLong != null) {
            asLong
        } else {
            if ('.' !in str && 'e' !in str && 'E' !in str) dataError("Expected a long but was $str")
            val d = str.toDoubleOrNull() ?: dataError("Expected a long but was $str")
            if (d < -9223372036854775808.0 || d >= 9223372036854775808.0) {
                dataError("Expected a long but was $str")
            }
            val l = d.toLong()
            if (l.toDouble() != d) dataError("Expected a long but was $str")
            l
        }
        peeked = PEEKED_NONE
        pathIndices[stackSize - 1]++
        return result
    }

    override fun nextInt(): Int {
        val v = nextLong()
        val i = v.toInt()
        if (i.toLong() != v) dataError("Expected an int but was $v")
        return i
    }

    override fun skipName() {
        if (failOnUnknown) dataError("Cannot skip unexpected name")
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        when (p) {
            PEEKED_DOUBLE_QUOTED_NAME -> skipQuotedString('"'.code)
            PEEKED_SINGLE_QUOTED_NAME -> skipQuotedString('\''.code)
            PEEKED_UNQUOTED_NAME -> skipUnquotedValue()
            PEEKED_BUFFERED -> peekedString = null
            else -> dataError("Expected a name but was ${peek()}")
        }
        peeked = PEEKED_NONE
        pathNames[stackSize - 1] = "null"
    }

    override fun skipValue() {
        if (failOnUnknown) dataError("Cannot skip unexpected value")
        var count = 0
        do {
            var p = peeked
            if (p == PEEKED_NONE) p = doPeek()
            when (p) {
                PEEKED_BEGIN_ARRAY -> { pushScope(SCOPE_EMPTY_ARRAY); count++ }
                PEEKED_BEGIN_OBJECT -> { pushScope(SCOPE_EMPTY_OBJECT); count++ }
                PEEKED_END_ARRAY -> { stackSize--; count-- }
                PEEKED_END_OBJECT -> { stackSize--; pathNames[stackSize] = null; count-- }
                PEEKED_DOUBLE_QUOTED, PEEKED_DOUBLE_QUOTED_NAME -> skipQuotedString('"'.code)
                PEEKED_SINGLE_QUOTED, PEEKED_SINGLE_QUOTED_NAME -> skipQuotedString('\''.code)
                PEEKED_UNQUOTED, PEEKED_UNQUOTED_NAME -> skipUnquotedValue()
                PEEKED_BUFFERED -> peekedString = null
                PEEKED_EOF -> throw EOFException("Unexpected EOF while skipping value at $path")
                else -> Unit
            }
            peeked = PEEKED_NONE
        } while (count > 0)
        if (stackSize > 0) pathIndices[stackSize - 1]++
    }

    override fun peekNumberRaw(): String {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        return when (p) {
            PEEKED_LONG -> peekedLong.toString()
            PEEKED_NUMBER -> String(bytes, peekedNumberStart, peekedNumberLength, Charsets.US_ASCII)
            else -> ""
        }
    }

    override fun close() {
        peeked = PEEKED_NONE
        scopes[0] = SCOPE_CLOSED
        stackSize = 1
    }

    private fun nextQuotedString(quote: Int): String {
        val buf = bytes
        val limit = end
        var p = pos
        var chunkStart = p
        var sb: StringBuilder? = null
        while (p < limit) {
            val stop = if (quote == '"'.code) {
                KarmiByteScannerDispatch.findStringStop(buf, p, limit)
            } else {
                var q = p
                while (q < limit) {
                    val b = buf[q].toInt() and 0xFF
                    if (b == quote || b == '\\'.code || b < 0x20) break
                    q++
                }
                q
            }
            if (stop >= limit) {
                pos = limit
                syntaxError("Unterminated string")
            }
            val c = buf[stop].toInt() and 0xFF
            if (c == quote) {
                pos = stop + 1
                return if (sb == null) {
                    String(buf, chunkStart, stop - chunkStart, Charsets.UTF_8)
                } else {
                    if (stop > chunkStart) sb.append(String(buf, chunkStart, stop - chunkStart, Charsets.UTF_8))
                    sb.toString()
                }
            } else if (c == '\\'.code) {
                if (sb == null) sb = StringBuilder()
                if (stop > chunkStart) sb.append(String(buf, chunkStart, stop - chunkStart, Charsets.UTF_8))
                pos = stop + 1
                sb.append(readEscapeCharUtf8())
                p = pos
                chunkStart = p
            } else {
                pos = stop
                syntaxError("Unescaped control character in string")
            }
        }
        pos = p
        syntaxError("Unterminated string")
    }

    private fun readEscapeCharUtf8(): String {
        if (pos >= end) syntaxError("Unterminated escape sequence")
        val escaped = bytes[pos++].toInt() and 0xFF
        return when (escaped) {
            'u'.code -> {
                val cp = readHex4Utf8()
                if (cp in 0xD800..0xDBFF) {
                    if (pos + 6 <= end && bytes[pos] == '\\'.code.toByte() && bytes[pos + 1] == 'u'.code.toByte()) {
                        val savedPos = pos
                        pos += 2
                        val low = readHex4Utf8()
                        if (low in 0xDC00..0xDFFF) {
                            return String(charArrayOf(cp.toChar(), low.toChar()))
                        }
                        pos = savedPos
                    }
                    "\uFFFD"
                } else if (cp in 0xDC00..0xDFFF) {
                    "\uFFFD"
                } else {
                    cp.toChar().toString()
                }
            }
            't'.code -> "\t"
            'b'.code -> "\b"
            'n'.code -> "\n"
            'r'.code -> "\r"
            'f'.code -> "\u000C"
            '\n'.code, '\''.code, '"'.code, '\\'.code, '/'.code -> escaped.toChar().toString()
            else -> {
                if (!isLenient) syntaxError("Invalid escape sequence '\\${escaped.toChar()}'")
                escaped.toChar().toString()
            }
        }
    }

    private fun readHex4Utf8(): Int {
        if (pos + 4 > end) syntaxError("Unterminated unicode escape")
        var result = 0
        for (i in 0 until 4) {
            val c = bytes[pos + i].toInt() and 0xFF
            result = result shl 4
            result = result or when (c) {
                in '0'.code..'9'.code -> c - '0'.code
                in 'a'.code..'f'.code -> c - 'a'.code + 10
                in 'A'.code..'F'.code -> c - 'A'.code + 10
                else -> syntaxError("Invalid hex digit '${c.toChar()}' in unicode escape")
            }
        }
        pos += 4
        return result
    }

    private fun skipQuotedString(quote: Int) {
        val buf = bytes
        val limit = end
        var p = pos
        while (p < limit) {
            val stop = if (quote == '"'.code) KarmiByteScannerDispatch.findStringStop(buf, p, limit) else p
            val c = if (stop < limit) buf[stop].toInt() and 0xFF else syntaxError("Unterminated string")
            if (c == quote) {
                pos = stop + 1
                return
            } else if (c == '\\'.code) {
                pos = stop + 1
                if (pos >= limit) syntaxError("Unterminated escape")
                val esc = buf[pos++].toInt() and 0xFF
                if (esc == 'u'.code) {
                    if (pos + 4 > limit) syntaxError("Unterminated unicode escape")
                    pos += 4
                }
                p = pos
            } else {
                p = stop + 1
            }
        }
        pos = p
        syntaxError("Unterminated string")
    }

    private fun nextUnquotedValue(): String {
        val startPos = pos
        var p = pos
        while (p < end && isLiteralChar(bytes[p].toInt() and 0xFF)) p++
        pos = p
        return String(bytes, startPos, p - startPos, Charsets.UTF_8)
    }

    private fun skipUnquotedValue() {
        var p = pos
        while (p < end && isLiteralChar(bytes[p].toInt() and 0xFF)) p++
        pos = p
    }

    companion object {
        private const val NUMBER_CHAR_NONE = 0
        private const val NUMBER_CHAR_SIGN = 1
        private const val NUMBER_CHAR_DIGIT = 2
        private const val NUMBER_CHAR_DECIMAL = 3
        private const val NUMBER_CHAR_FRACTION_DIGIT = 4
        private const val NUMBER_CHAR_EXP_E = 5
        private const val NUMBER_CHAR_EXP_SIGN = 6
        private const val NUMBER_CHAR_EXP_DIGIT = 7

        internal fun isLiteralChar(c: Int): Boolean {
            return when (c) {
                '/'.code, '\\'.code, ';'.code, '#'.code, '='.code -> false
                '{'.code, '}'.code, '['.code, ']'.code, ':'.code, ','.code,
                ' '.code, '\t'.code, '\u000C'.code, '\r'.code, '\n'.code -> false
                else -> true
            }
        }

        internal fun buildPath(stackSize: Int, scopes: IntArray, pathNames: Array<String?>, pathIndices: IntArray): String {
            val sb = StringBuilder("$")
            for (i in 0 until stackSize) {
                when (scopes[i]) {
                    SCOPE_EMPTY_ARRAY, SCOPE_NONEMPTY_ARRAY -> sb.append('[').append(pathIndices[i]).append(']')
                    SCOPE_EMPTY_OBJECT, SCOPE_DANGLING_NAME, SCOPE_NONEMPTY_OBJECT -> {
                        sb.append('.')
                        val name = pathNames[i]
                        if (name != null) sb.append(name)
                    }
                }
            }
            return sb.toString()
        }
    }
}

/**
 * Direct UTF-16 `String`-backed JSON reader (TDD-035.8 §2.3).
 *
 * Avoids UTF-8 encoding overhead completely for in-memory Kotlin `String` inputs while
 * preserving exact char-index error offsets, surrogate-pair handling, and invalid-surrogate replacement.
 */
class KarmiStringJsonReader internal constructor(
    private val text: String,
    private val start: Int,
    private val end: Int
) : JsonReader() {

    private var pos: Int = start
    private var peeked: Int = PEEKED_NONE
    private var peekedLong: Long = 0L
    private var peekedNumberStart: Int = 0
    private var peekedNumberLength: Int = 0
    private var peekedString: String? = null

    private var stackSize: Int = 1
    private var scopes: IntArray = IntArray(32).also { it[0] = SCOPE_EMPTY_DOCUMENT }
    private var pathNames: Array<String?> = arrayOfNulls(32)
    private var pathIndices: IntArray = IntArray(32)

    override val path: String
        get() = KarmiUtf8JsonReader.buildPath(stackSize, scopes, pathNames, pathIndices)

    override fun peekJson(): JsonReader {
        val copy = KarmiStringJsonReader(text, start, end)
        copy.pos = pos
        copy.peeked = peeked
        copy.peekedLong = peekedLong
        copy.peekedNumberStart = peekedNumberStart
        copy.peekedNumberLength = peekedNumberLength
        copy.peekedString = peekedString
        copy.stackSize = stackSize
        copy.scopes = scopes.copyOf()
        copy.pathNames = pathNames.copyOf()
        copy.pathIndices = pathIndices.copyOf()
        copy.isLenient = isLenient
        copy.failOnUnknown = failOnUnknown
        return copy
    }

    private fun pushScope(scope: Int) {
        if (stackSize == scopes.size) {
            if (stackSize >= 256) throw JsonDataException("Nesting too deep at $path")
            scopes = scopes.copyOf(scopes.size * 2)
            pathNames = pathNames.copyOf(pathNames.size * 2)
            pathIndices = pathIndices.copyOf(pathIndices.size * 2)
        }
        scopes[stackSize++] = scope
    }

    private fun syntaxError(message: String): Nothing =
        throw JsonEncodingException("$message at char offset $pos path $path")

    private fun dataError(message: String): Nothing =
        throw JsonDataException("$message at char offset $pos path $path")

    private fun nextNonWhitespace(throwOnEof: Boolean): Int {
        var p = pos
        val limit = end
        val s = text
        while (p < limit) {
            val c = s[p++].code
            if (c == ' '.code || c == '\n'.code || c == '\r'.code || c == '\t'.code) continue
            if (isLenient && c == '/'.code && p < limit) {
                val next = s[p].code
                if (next == '/'.code) {
                    p++
                    while (p < limit && s[p] != '\n' && s[p] != '\r') p++
                    continue
                } else if (next == '*'.code) {
                    p++
                    var closed = false
                    while (p + 1 < limit) {
                        if (s[p] == '*' && s[p + 1] == '/') {
                            p += 2
                            closed = true
                            break
                        }
                        p++
                    }
                    if (!closed) { pos = p; syntaxError("Unterminated comment") }
                    continue
                }
            }
            pos = p
            return c
        }
        pos = p
        if (throwOnEof) throw EOFException("End of input at char offset $pos path $path")
        return -1
    }

    private fun doPeek(): Int {
        val peekStack = scopes[stackSize - 1]
        if (peekStack == SCOPE_EMPTY_ARRAY) {
            scopes[stackSize - 1] = SCOPE_NONEMPTY_ARRAY
        } else if (peekStack == SCOPE_NONEMPTY_ARRAY) {
            when (nextNonWhitespace(true)) {
                ']'.code -> return PEEKED_END_ARRAY.also { peeked = it }
                ','.code -> Unit
                else -> syntaxError("Unterminated array")
            }
        } else if (peekStack == SCOPE_EMPTY_OBJECT || peekStack == SCOPE_NONEMPTY_OBJECT) {
            scopes[stackSize - 1] = SCOPE_DANGLING_NAME
            if (peekStack == SCOPE_NONEMPTY_OBJECT) {
                when (nextNonWhitespace(true)) {
                    '}'.code -> return PEEKED_END_OBJECT.also { peeked = it }
                    ','.code -> Unit
                    else -> syntaxError("Unterminated object")
                }
            }
            val c = nextNonWhitespace(true)
            return when (c) {
                '"'.code -> PEEKED_DOUBLE_QUOTED_NAME.also { peeked = it }
                '\''.code -> {
                    if (!isLenient) syntaxError("Single-quoted names require lenient mode")
                    PEEKED_SINGLE_QUOTED_NAME.also { peeked = it }
                }
                '}'.code -> if (peekStack != SCOPE_NONEMPTY_OBJECT) PEEKED_END_OBJECT.also { peeked = it } else syntaxError("Expected name")
                else -> {
                    if (!isLenient) syntaxError("Expected name")
                    pos--
                    if (KarmiUtf8JsonReader.isLiteralChar(c)) PEEKED_UNQUOTED_NAME.also { peeked = it } else syntaxError("Expected name")
                }
            }
        } else if (peekStack == SCOPE_DANGLING_NAME) {
            scopes[stackSize - 1] = SCOPE_NONEMPTY_OBJECT
            if (nextNonWhitespace(true) != ':'.code) syntaxError("Expected ':'")
        } else if (peekStack == SCOPE_EMPTY_DOCUMENT) {
            scopes[stackSize - 1] = SCOPE_NONEMPTY_DOCUMENT
        } else if (peekStack == SCOPE_NONEMPTY_DOCUMENT) {
            val c = nextNonWhitespace(false)
            if (c == -1) return PEEKED_EOF.also { peeked = it }
            if (!isLenient) syntaxError("Expected EOF")
            pos--
        } else if (peekStack == SCOPE_CLOSED) {
            throw IllegalStateException("JsonReader is closed")
        }

        val c = nextNonWhitespace(true)
        if (c == ']'.code && peekStack == SCOPE_EMPTY_ARRAY) return PEEKED_END_ARRAY.also { peeked = it }
        when (c) {
            '"'.code -> return PEEKED_DOUBLE_QUOTED.also { peeked = it }
            '\''.code -> {
                if (!isLenient) syntaxError("Single-quoted strings require lenient mode")
                return PEEKED_SINGLE_QUOTED.also { peeked = it }
            }
            '['.code -> return PEEKED_BEGIN_ARRAY.also { peeked = it }
            '{'.code -> return PEEKED_BEGIN_OBJECT.also { peeked = it }
            else -> pos--
        }
        val kw = peekKeyword()
        if (kw != PEEKED_NONE) return kw
        val num = peekNumber()
        if (num != PEEKED_NONE) return num
        if (!isLenient) syntaxError("Expected value")
        return PEEKED_UNQUOTED.also { peeked = it }
    }

    private fun peekKeyword(): Int {
        if (pos >= end) return PEEKED_NONE
        val kw: String
        val result: Int
        when (text[pos]) {
            't' -> { kw = "true"; result = PEEKED_TRUE }
            'f' -> { kw = "false"; result = PEEKED_FALSE }
            'n' -> { kw = "null"; result = PEEKED_NULL }
            else -> return PEEKED_NONE
        }
        if (pos + kw.length > end) return PEEKED_NONE
        for (i in 1 until kw.length) {
            if (text[pos + i] != kw[i]) return PEEKED_NONE
        }
        if (pos + kw.length < end && KarmiUtf8JsonReader.isLiteralChar(text[pos + kw.length].code)) return PEEKED_NONE
        pos += kw.length
        return result.also { peeked = it }
    }

    private fun peekNumber(): Int {
        val startPos = pos
        val limit = end
        val s = text
        var p = startPos
        var negative = false
        var fitsInLong = true
        var value = 0L
        var last = 0 // 0=none,1=sign,2=digit,3=decimal,4=frac,5=expE,6=expSign,7=expDigit
        while (p < limit) {
            val c = s[p].code
            when (c) {
                '-'.code -> when (last) {
                    0 -> { negative = true; last = 1 }
                    5 -> last = 6
                    else -> return PEEKED_NONE
                }
                '+'.code -> if (last == 5) last = 6 else return PEEKED_NONE
                'e'.code, 'E'.code -> if (last == 2 || last == 4) last = 5 else return PEEKED_NONE
                '.'.code -> if (last == 2) last = 3 else return PEEKED_NONE
                else -> {
                    if (c !in '0'.code..'9'.code) {
                        if (!KarmiUtf8JsonReader.isLiteralChar(c)) break
                        return PEEKED_NONE
                    }
                    when (last) {
                        0, 1 -> { value = -(c - '0'.code).toLong(); last = 2 }
                        2 -> {
                            if (value == 0L) return PEEKED_NONE
                            val nv = value * 10L - (c - '0'.code).toLong()
                            fitsInLong = fitsInLong && (value > MIN_INCOMPLETE_INTEGER ||
                                (value == MIN_INCOMPLETE_INTEGER && nv < value))
                            value = nv
                        }
                        3 -> last = 4
                        5, 6 -> last = 7
                    }
                }
            }
            p++
        }
        return if (last == 2 && fitsInLong && (value != Long.MIN_VALUE || negative) && (value != 0L || !negative)) {
            peekedLong = if (negative) value else -value
            pos = p
            PEEKED_LONG.also { peeked = it }
        } else if (last == 2 || last == 4 || last == 7) {
            peekedNumberStart = startPos
            peekedNumberLength = p - startPos
            pos = p
            PEEKED_NUMBER.also { peeked = it }
        } else {
            PEEKED_NONE
        }
    }

    override fun peek(): Token {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        return when (p) {
            PEEKED_BEGIN_OBJECT -> Token.BEGIN_OBJECT
            PEEKED_END_OBJECT -> Token.END_OBJECT
            PEEKED_BEGIN_ARRAY -> Token.BEGIN_ARRAY
            PEEKED_END_ARRAY -> Token.END_ARRAY
            PEEKED_DOUBLE_QUOTED_NAME, PEEKED_SINGLE_QUOTED_NAME, PEEKED_UNQUOTED_NAME -> Token.NAME
            PEEKED_TRUE, PEEKED_FALSE -> Token.BOOLEAN
            PEEKED_NULL -> Token.NULL
            PEEKED_DOUBLE_QUOTED, PEEKED_SINGLE_QUOTED, PEEKED_UNQUOTED, PEEKED_BUFFERED -> Token.STRING
            PEEKED_LONG, PEEKED_NUMBER -> Token.NUMBER
            PEEKED_EOF -> Token.END_DOCUMENT
            else -> throw AssertionError("Unknown peeked: $p")
        }
    }

    override fun beginArray() {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p == PEEKED_BEGIN_ARRAY) {
            pushScope(SCOPE_EMPTY_ARRAY)
            pathIndices[stackSize - 1] = 0
            peeked = PEEKED_NONE
        } else dataError("Expected BEGIN_ARRAY but was ${peek()}")
    }

    override fun endArray() {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p == PEEKED_END_ARRAY) {
            stackSize--
            if (stackSize > 0) pathIndices[stackSize - 1]++
            peeked = PEEKED_NONE
        } else dataError("Expected END_ARRAY but was ${peek()}")
    }

    override fun beginObject() {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p == PEEKED_BEGIN_OBJECT) {
            pushScope(SCOPE_EMPTY_OBJECT)
            peeked = PEEKED_NONE
        } else dataError("Expected BEGIN_OBJECT but was ${peek()}")
    }

    override fun endObject() {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p == PEEKED_END_OBJECT) {
            stackSize--
            pathNames[stackSize] = null
            if (stackSize > 0) pathIndices[stackSize - 1]++
            peeked = PEEKED_NONE
        } else dataError("Expected END_OBJECT but was ${peek()}")
    }

    override fun hasNext(): Boolean {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        return p != PEEKED_END_OBJECT && p != PEEKED_END_ARRAY && p != PEEKED_EOF
    }

    override fun nextName(): String {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        val result = when (p) {
            PEEKED_DOUBLE_QUOTED_NAME -> nextQuotedString('"')
            PEEKED_SINGLE_QUOTED_NAME -> nextQuotedString('\'')
            PEEKED_UNQUOTED_NAME -> nextUnquotedValue()
            else -> dataError("Expected name but was ${peek()}")
        }
        peeked = PEEKED_NONE
        pathNames[stackSize - 1] = result
        return result
    }

    override fun selectName(options: Options): Int {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p != PEEKED_DOUBLE_QUOTED_NAME && p != PEEKED_SINGLE_QUOTED_NAME && p != PEEKED_UNQUOTED_NAME) return -1
        val name = when (p) {
            PEEKED_DOUBLE_QUOTED_NAME -> nextQuotedString('"')
            PEEKED_SINGLE_QUOTED_NAME -> nextQuotedString('\'')
            else -> nextUnquotedValue()
        }
        for (i in options.strings.indices) {
            if (options.strings[i] == name) {
                peeked = PEEKED_NONE
                pathNames[stackSize - 1] = name
                return i
            }
        }
        peekedString = name
        peeked = PEEKED_BUFFERED
        pathNames[stackSize - 1] = name
        return -1
    }

    override fun selectString(options: Options): Int {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        val value = when (p) {
            PEEKED_DOUBLE_QUOTED -> nextQuotedString('"')
            PEEKED_SINGLE_QUOTED -> nextQuotedString('\'')
            PEEKED_UNQUOTED -> nextUnquotedValue()
            PEEKED_BUFFERED -> peekedString ?: return -1
            else -> return -1
        }
        for (i in options.strings.indices) {
            if (options.strings[i] == value) {
                peeked = PEEKED_NONE
                pathIndices[stackSize - 1]++
                return i
            }
        }
        peekedString = value
        peeked = PEEKED_BUFFERED
        return -1
    }

    override fun nextString(): String {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        val result = when (p) {
            PEEKED_DOUBLE_QUOTED -> nextQuotedString('"')
            PEEKED_SINGLE_QUOTED -> nextQuotedString('\'')
            PEEKED_UNQUOTED -> nextUnquotedValue()
            PEEKED_BUFFERED -> peekedString!!.also { peekedString = null }
            PEEKED_LONG -> peekedLong.toString()
            PEEKED_NUMBER -> text.substring(peekedNumberStart, peekedNumberStart + peekedNumberLength)
            else -> dataError("Expected string but was ${peek()}")
        }
        peeked = PEEKED_NONE
        pathIndices[stackSize - 1]++
        return result
    }

    override fun nextBoolean(): Boolean {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        return when (p) {
            PEEKED_TRUE -> { peeked = PEEKED_NONE; pathIndices[stackSize - 1]++; true }
            PEEKED_FALSE -> { peeked = PEEKED_NONE; pathIndices[stackSize - 1]++; false }
            else -> dataError("Expected boolean but was ${peek()}")
        }
    }

    override fun nextNull(): Nothing? {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p == PEEKED_NULL) { peeked = PEEKED_NONE; pathIndices[stackSize - 1]++; return null }
        dataError("Expected null but was ${peek()}")
    }

    override fun nextDouble(): Double {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p == PEEKED_LONG) { peeked = PEEKED_NONE; pathIndices[stackSize - 1]++; return peekedLong.toDouble() }
        val str = when (p) {
            PEEKED_NUMBER -> text.substring(peekedNumberStart, peekedNumberStart + peekedNumberLength)
            PEEKED_DOUBLE_QUOTED -> nextQuotedString('"')
            PEEKED_SINGLE_QUOTED -> nextQuotedString('\'')
            PEEKED_UNQUOTED -> nextUnquotedValue()
            PEEKED_BUFFERED -> peekedString!!.also { peekedString = null }
            else -> dataError("Expected double but was ${peek()}")
        }
        val d = str.toDoubleOrNull() ?: dataError("Expected double but was $str")
        if (!isLenient && (d.isNaN() || d.isInfinite())) syntaxError("JSON forbids NaN/Infinity: $d")
        peeked = PEEKED_NONE
        pathIndices[stackSize - 1]++
        return d
    }

    override fun nextLong(): Long {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        if (p == PEEKED_LONG) { peeked = PEEKED_NONE; pathIndices[stackSize - 1]++; return peekedLong }
        val str = when (p) {
            PEEKED_NUMBER -> text.substring(peekedNumberStart, peekedNumberStart + peekedNumberLength)
            PEEKED_DOUBLE_QUOTED -> nextQuotedString('"')
            PEEKED_SINGLE_QUOTED -> nextQuotedString('\'')
            PEEKED_UNQUOTED -> nextUnquotedValue()
            PEEKED_BUFFERED -> peekedString!!.also { peekedString = null }
            else -> dataError("Expected long but was ${peek()}")
        }
        val result = str.toLongOrNull() ?: run {
            if ('.' !in str && 'e' !in str && 'E' !in str) dataError("Expected long but was $str")
            val d = str.toDoubleOrNull() ?: dataError("Expected long but was $str")
            if (d < -9223372036854775808.0 || d >= 9223372036854775808.0) {
                dataError("Expected long but was $str")
            }
            val l = d.toLong()
            if (l.toDouble() != d) dataError("Expected long but was $str")
            l
        }
        peeked = PEEKED_NONE
        pathIndices[stackSize - 1]++
        return result
    }

    override fun nextInt(): Int {
        val v = nextLong()
        val i = v.toInt()
        if (i.toLong() != v) dataError("Expected int but was $v")
        return i
    }

    override fun skipName() {
        if (failOnUnknown) dataError("Cannot skip unexpected name")
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        when (p) {
            PEEKED_DOUBLE_QUOTED_NAME -> skipQuotedString('"')
            PEEKED_SINGLE_QUOTED_NAME -> skipQuotedString('\'')
            PEEKED_UNQUOTED_NAME -> skipUnquotedValue()
            PEEKED_BUFFERED -> peekedString = null
            else -> dataError("Expected name but was ${peek()}")
        }
        peeked = PEEKED_NONE
        pathNames[stackSize - 1] = "null"
    }

    override fun skipValue() {
        if (failOnUnknown) dataError("Cannot skip unexpected value")
        var count = 0
        do {
            var p = peeked
            if (p == PEEKED_NONE) p = doPeek()
            when (p) {
                PEEKED_BEGIN_ARRAY -> { pushScope(SCOPE_EMPTY_ARRAY); count++ }
                PEEKED_BEGIN_OBJECT -> { pushScope(SCOPE_EMPTY_OBJECT); count++ }
                PEEKED_END_ARRAY -> { stackSize--; count-- }
                PEEKED_END_OBJECT -> { stackSize--; pathNames[stackSize] = null; count-- }
                PEEKED_DOUBLE_QUOTED, PEEKED_DOUBLE_QUOTED_NAME -> skipQuotedString('"')
                PEEKED_SINGLE_QUOTED, PEEKED_SINGLE_QUOTED_NAME -> skipQuotedString('\'')
                PEEKED_UNQUOTED, PEEKED_UNQUOTED_NAME -> skipUnquotedValue()
                PEEKED_BUFFERED -> peekedString = null
                PEEKED_EOF -> throw EOFException("Unexpected EOF while skipping value at $path")
                else -> Unit
            }
            peeked = PEEKED_NONE
        } while (count > 0)
        if (stackSize > 0) pathIndices[stackSize - 1]++
    }

    override fun peekNumberRaw(): String {
        var p = peeked
        if (p == PEEKED_NONE) p = doPeek()
        return when (p) {
            PEEKED_LONG -> peekedLong.toString()
            PEEKED_NUMBER -> text.substring(peekedNumberStart, peekedNumberStart + peekedNumberLength)
            else -> ""
        }
    }

    override fun close() {
        peeked = PEEKED_NONE
        scopes[0] = SCOPE_CLOSED
        stackSize = 1
    }

    private fun nextQuotedString(quote: Char): String {
        val s = text
        val limit = end
        var p = pos
        var chunkStart = p
        var sb: StringBuilder? = null
        while (p < limit) {
            val ch = s[p]
            if (ch == quote) {
                pos = p + 1
                return if (sb == null) s.substring(chunkStart, p) else {
                    if (p > chunkStart) sb.append(s, chunkStart, p)
                    sb.toString()
                }
            } else if (ch == '\\') {
                if (sb == null) sb = StringBuilder()
                if (p > chunkStart) sb.append(s, chunkStart, p)
                pos = p + 1
                sb.append(readEscapeChar())
                p = pos
                chunkStart = p
            } else if (ch.code < 0x20) {
                pos = p
                syntaxError("Unescaped control character in string")
            } else if (ch in '\uD800'..'\uDBFF') {
                // Strict surrogate pair validation for UTF-16 String reader
                if (p + 1 < limit && s[p + 1] in '\uDC00'..'\uDFFF') {
                    p += 2
                } else {
                    if (sb == null) sb = StringBuilder()
                    if (p > chunkStart) sb.append(s, chunkStart, p)
                    sb.append('\uFFFD')
                    p++
                    chunkStart = p
                }
            } else if (ch in '\uDC00'..'\uDFFF') {
                // Lone low surrogate -> replacement character U+FFFD
                if (sb == null) sb = StringBuilder()
                if (p > chunkStart) sb.append(s, chunkStart, p)
                sb.append('\uFFFD')
                p++
                chunkStart = p
            } else {
                p++
            }
        }
        pos = p
        syntaxError("Unterminated string")
    }

    private fun readEscapeChar(): String {
        if (pos >= end) syntaxError("Unterminated escape sequence")
        return when (val escaped = text[pos++]) {
            'u' -> {
                val cp = readHex4()
                if (cp in 0xD800..0xDBFF) {
                    if (pos + 6 <= end && text[pos] == '\\' && text[pos + 1] == 'u') {
                        val saved = pos
                        pos += 2
                        val low = readHex4()
                        if (low in 0xDC00..0xDFFF) {
                            return String(charArrayOf(cp.toChar(), low.toChar()))
                        }
                        pos = saved
                    }
                    "\uFFFD"
                } else if (cp in 0xDC00..0xDFFF) {
                    "\uFFFD"
                } else {
                    cp.toChar().toString()
                }
            }
            't' -> "\t"
            'b' -> "\b"
            'n' -> "\n"
            'r' -> "\r"
            'f' -> "\u000C"
            '\n', '\'', '"', '\\', '/' -> escaped.toString()
            else -> {
                if (!isLenient) syntaxError("Invalid escape '\\$escaped'")
                escaped.toString()
            }
        }
    }

    private fun readHex4(): Int {
        if (pos + 4 > end) syntaxError("Unterminated unicode escape")
        var result = 0
        for (i in 0 until 4) {
            val c = text[pos + i].code
            result = (result shl 4) or when (c) {
                in '0'.code..'9'.code -> c - '0'.code
                in 'a'.code..'f'.code -> c - 'a'.code + 10
                in 'A'.code..'F'.code -> c - 'A'.code + 10
                else -> syntaxError("Invalid hex digit '${c.toChar()}'")
            }
        }
        pos += 4
        return result
    }

    private fun skipQuotedString(quote: Char) {
        val s = text
        var p = pos
        while (p < end) {
            val ch = s[p++]
            if (ch == quote) { pos = p; return }
            if (ch == '\\') {
                if (p >= end) syntaxError("Unterminated escape")
                if (s[p++] == 'u') {
                    if (p + 4 > end) syntaxError("Unterminated unicode escape")
                    p += 4
                }
            }
        }
        pos = p
        syntaxError("Unterminated string")
    }

    private fun nextUnquotedValue(): String {
        val s = pos
        var p = pos
        while (p < end && KarmiUtf8JsonReader.isLiteralChar(text[p].code)) p++
        pos = p
        return text.substring(s, p)
    }

    private fun skipUnquotedValue() {
        var p = pos
        while (p < end && KarmiUtf8JsonReader.isLiteralChar(text[p].code)) p++
        pos = p
    }
}
