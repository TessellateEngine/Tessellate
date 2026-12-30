package com.nitrous.tessellate.karmi

import com.nitrous.tessellate.karmi.buffer.KarmiBuffer
import com.nitrous.tessellate.karmi.buffer.KarmiBufferedSink
import java.io.Closeable
import java.io.Flushable

/**
 * Streaming RFC 8259 JSON writer writing directly into a [KarmiBufferedSink] with
 * zero-allocation integer formatting (`writeDecimalLong`).
 */
class JsonWriter private constructor(private val sink: KarmiBufferedSink) : Closeable, Flushable {
    var indent: String = ""
    var isLenient: Boolean = false
    var serializeNulls: Boolean = false

    private var stackSize: Int = 1
    private var scopes: IntArray = IntArray(32).also { it[0] = JsonReader.SCOPE_EMPTY_DOCUMENT }
    private var pathNames: Array<String?> = arrayOfNulls(32)
    private var pathIndices: IntArray = IntArray(32)
    private var deferredName: String? = null

    val path: String
        get() = KarmiUtf8JsonReader.buildPath(stackSize, scopes, pathNames, pathIndices)

    private fun pushScope(scope: Int) {
        if (stackSize == scopes.size) {
            if (stackSize >= 256) throw JsonDataException("Nesting too deep at $path")
            scopes = scopes.copyOf(scopes.size * 2)
            pathNames = pathNames.copyOf(pathNames.size * 2)
            pathIndices = pathIndices.copyOf(pathIndices.size * 2)
        }
        scopes[stackSize++] = scope
    }

    fun beginArray(): JsonWriter {
        writeDeferredName()
        return openScope(JsonReader.SCOPE_EMPTY_ARRAY, '['.code)
    }

    fun endArray(): JsonWriter = closeScope(JsonReader.SCOPE_EMPTY_ARRAY, JsonReader.SCOPE_NONEMPTY_ARRAY, ']'.code)

    fun beginObject(): JsonWriter {
        writeDeferredName()
        return openScope(JsonReader.SCOPE_EMPTY_OBJECT, '{'.code)
    }

    fun endObject(): JsonWriter {
        if (deferredName != null) throw IllegalStateException("Dangling name: $deferredName")
        return closeScope(JsonReader.SCOPE_EMPTY_OBJECT, JsonReader.SCOPE_NONEMPTY_OBJECT, '}'.code)
    }

    fun name(name: String): JsonWriter {
        check(stackSize != 0) { "JsonWriter is closed" }
        val top = scopes[stackSize - 1]
        check(top == JsonReader.SCOPE_EMPTY_OBJECT || top == JsonReader.SCOPE_NONEMPTY_OBJECT) {
            "Nesting problem at $path"
        }
        check(deferredName == null) { "Dangling name: $deferredName" }
        deferredName = name
        pathNames[stackSize - 1] = name
        return this
    }

    fun value(value: String?): JsonWriter {
        if (value == null) return nullValue()
        writeDeferredName()
        beforeValue()
        writeQuotedString(value)
        pathIndices[stackSize - 1]++
        return this
    }

    fun value(value: Boolean): JsonWriter {
        writeDeferredName()
        beforeValue()
        sink.writeUtf8(if (value) "true" else "false")
        pathIndices[stackSize - 1]++
        return this
    }

    fun value(value: Boolean?): JsonWriter = if (value == null) nullValue() else value(value == true)

    fun value(value: Double): JsonWriter {
        if (!isLenient && (value.isNaN() || value.isInfinite())) {
            throw IllegalArgumentException("Numeric values must be finite, but was $value")
        }
        writeDeferredName()
        beforeValue()
        sink.writeUtf8(value.toString())
        pathIndices[stackSize - 1]++
        return this
    }

    fun value(value: Long): JsonWriter {
        writeDeferredName()
        beforeValue()
        // Allocation-free direct write (TDD-035.8 §2.3)
        sink.writeDecimalLong(value)
        pathIndices[stackSize - 1]++
        return this
    }

    fun value(value: Number?): JsonWriter {
        if (value == null) return nullValue()
        return when (value) {
            is Byte, is Short, is Int, is Long -> value(value.toLong())
            else -> {
                val str = value.toString()
                if (!isLenient && (str == "-Infinity" || str == "Infinity" || str == "NaN")) {
                    throw IllegalArgumentException("Numeric values must be finite, but was $value")
                }
                writeDeferredName()
                beforeValue()
                sink.writeUtf8(str)
                pathIndices[stackSize - 1]++
                this
            }
        }
    }

    fun nullValue(): JsonWriter {
        if (deferredName != null) {
            if (serializeNulls) {
                writeDeferredName()
            } else {
                deferredName = null
                return this
            }
        }
        beforeValue()
        sink.writeUtf8("null")
        pathIndices[stackSize - 1]++
        return this
    }

    private fun writeDeferredName() {
        val name = deferredName ?: return
        val top = scopes[stackSize - 1]
        if (top == JsonReader.SCOPE_NONEMPTY_OBJECT) {
            sink.writeByte(','.code)
        }
        newline()
        scopes[stackSize - 1] = JsonReader.SCOPE_DANGLING_NAME
        writeQuotedString(name)
        deferredName = null
    }

    private fun openScope(empty: Int, openBracket: Int): JsonWriter {
        beforeValue()
        pushScope(empty)
        pathIndices[stackSize - 1] = 0
        sink.writeByte(openBracket)
        return this
    }

    private fun closeScope(empty: Int, nonempty: Int, closeBracket: Int): JsonWriter {
        val context = scopes[stackSize - 1]
        check(context == nonempty || context == empty) { "Nesting problem at $path" }
        stackSize--
        pathNames[stackSize] = null
        if (context == nonempty) newline()
        sink.writeByte(closeBracket)
        if (stackSize > 0) pathIndices[stackSize - 1]++
        return this
    }

    private fun beforeValue() {
        when (scopes[stackSize - 1]) {
            JsonReader.SCOPE_NONEMPTY_DOCUMENT -> {
                check(isLenient) { "JSON must have only one top-level value." }
                scopes[stackSize - 1] = JsonReader.SCOPE_NONEMPTY_DOCUMENT
            }
            JsonReader.SCOPE_EMPTY_DOCUMENT -> scopes[stackSize - 1] = JsonReader.SCOPE_NONEMPTY_DOCUMENT
            JsonReader.SCOPE_EMPTY_ARRAY -> {
                scopes[stackSize - 1] = JsonReader.SCOPE_NONEMPTY_ARRAY
                newline()
            }
            JsonReader.SCOPE_NONEMPTY_ARRAY -> {
                sink.writeByte(','.code)
                newline()
            }
            JsonReader.SCOPE_DANGLING_NAME -> {
                sink.writeByte(':'.code)
                if (indent.isNotEmpty()) sink.writeByte(' '.code)
                scopes[stackSize - 1] = JsonReader.SCOPE_NONEMPTY_OBJECT
            }
            else -> throw IllegalStateException("Nesting problem at $path")
        }
    }

    private fun newline() {
        if (indent.isEmpty()) return
        sink.writeByte('\n'.code)
        for (i in 1 until stackSize) {
            sink.writeUtf8(indent)
        }
    }

    private fun writeQuotedString(value: String) {
        sink.writeByte('"'.code)
        var last = 0
        val length = value.length
        for (i in 0 until length) {
            val c = value[i]
            val replacement = when (c) {
                '"' -> "\\\""
                '\\' -> "\\\\"
                '\t' -> "\\t"
                '\b' -> "\\b"
                '\n' -> "\\n"
                '\r' -> "\\r"
                '\u000C' -> "\\f"
                '\u2028' -> "\\u2028"
                '\u2029' -> "\\u2029"
                else -> if (c.code < 0x20) {
                    val hex = "0123456789abcdef"
                    "\\u00${hex[(c.code ushr 4) and 0xF]}${hex[c.code and 0xF]}"
                } else {
                    null
                }
            }
            if (replacement != null) {
                if (last < i) sink.writeUtf8(value, last, i)
                sink.writeUtf8(replacement)
                last = i + 1
            }
        }
        if (last < length) sink.writeUtf8(value, last, length)
        sink.writeByte('"'.code)
    }

    override fun flush() {
        sink.flush()
    }

    override fun close() {
        sink.close()
        stackSize = 0
    }

    companion object {
        fun of(sink: KarmiBufferedSink): JsonWriter = JsonWriter(sink)

        fun toJsonString(indent: String = "", serializeNulls: Boolean = false, block: (JsonWriter) -> Unit): String {
            val buf = KarmiBuffer(256)
            val writer = JsonWriter(buf).apply {
                this.indent = indent
                this.serializeNulls = serializeNulls
            }
            block(writer)
            return buf.readUtf8()
        }
    }
}
