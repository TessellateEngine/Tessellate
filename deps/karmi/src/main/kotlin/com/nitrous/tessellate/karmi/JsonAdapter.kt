package com.nitrous.tessellate.karmi

import com.nitrous.tessellate.karmi.buffer.KarmiBuffer
import com.nitrous.tessellate.karmi.buffer.KarmiBufferedSource
import java.io.IOException
import java.lang.reflect.Type

/**
 * Converts Kotlin/Java objects to and from JSON via [JsonReader] / [JsonWriter].
 */
abstract class JsonAdapter<T> {
    @Throws(IOException::class)
    abstract fun fromJson(reader: JsonReader): T?

    @Throws(IOException::class)
    abstract fun toJson(writer: JsonWriter, value: T?)

    fun fromJson(string: String): T? {
        val reader = JsonReader.ofString(string)
        val result = fromJson(reader)
        if (!isLenient && reader.peek() != JsonReader.Token.END_DOCUMENT) {
            throw JsonDataException("JSON document was not fully consumed at ${reader.path}")
        }
        return result
    }

    fun fromJson(source: KarmiBufferedSource): T? {
        val reader = JsonReader.of(source)
        val result = fromJson(reader)
        if (!isLenient && reader.peek() != JsonReader.Token.END_DOCUMENT) {
            throw JsonDataException("JSON document was not fully consumed at ${reader.path}")
        }
        return result
    }

    fun fromJson(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): T? {
        val reader = JsonReader.of(bytes, offset, length)
        val result = fromJson(reader)
        if (!isLenient && reader.peek() != JsonReader.Token.END_DOCUMENT) {
            throw JsonDataException("JSON document was not fully consumed at ${reader.path}")
        }
        return result
    }

    fun toJson(value: T?): String {
        val buf = KarmiBuffer(256)
        val writer = JsonWriter.of(buf)
        toJson(writer, value)
        return buf.readUtf8()
    }

    open fun fromJsonValue(value: Any?): T? {
        val json = Moshi.Builder().build().adapter(Any::class.java).toJson(value)
        return fromJson(json)
    }

    open fun toJsonValue(value: T?): Any? {
        val json = toJson(value)
        return JsonReader.ofString(json).readJsonValue()
    }

    fun nullSafe(): JsonAdapter<T?> {
        val delegate = this
        return if (delegate is NullSafeJsonAdapter<*>) {
            @Suppress("UNCHECKED_CAST")
            delegate as JsonAdapter<T?>
        } else {
            NullSafeJsonAdapter(delegate)
        }
    }

    fun nonNull(): JsonAdapter<T> {
        val delegate = this
        return if (delegate is NonNullJsonAdapter<*>) {
            @Suppress("UNCHECKED_CAST")
            delegate as JsonAdapter<T>
        } else {
            NonNullJsonAdapter(delegate)
        }
    }

    fun lenient(): JsonAdapter<T> {
        val delegate = this
        return object : JsonAdapter<T>() {
            override val isLenient: Boolean = true
            override fun fromJson(reader: JsonReader): T? {
                val prev = reader.isLenient
                reader.isLenient = true
                return try { delegate.fromJson(reader) } finally { reader.isLenient = prev }
            }
            override fun toJson(writer: JsonWriter, value: T?) {
                val prev = writer.isLenient
                writer.isLenient = true
                try { delegate.toJson(writer, value) } finally { writer.isLenient = prev }
            }
        }
    }

    fun failOnUnknown(): JsonAdapter<T> {
        val delegate = this
        return object : JsonAdapter<T>() {
            override fun fromJson(reader: JsonReader): T? {
                val prev = reader.failOnUnknown
                reader.failOnUnknown = true
                return try { delegate.fromJson(reader) } finally { reader.failOnUnknown = prev }
            }
            override fun toJson(writer: JsonWriter, value: T?) = delegate.toJson(writer, value)
        }
    }

    fun indent(indent: String): JsonAdapter<T> {
        val delegate = this
        return object : JsonAdapter<T>() {
            override fun fromJson(reader: JsonReader): T? = delegate.fromJson(reader)
            override fun toJson(writer: JsonWriter, value: T?) {
                val prev = writer.indent
                writer.indent = indent
                try { delegate.toJson(writer, value) } finally { writer.indent = prev }
            }
        }
    }

    fun serializeNulls(): JsonAdapter<T> {
        val delegate = this
        return object : JsonAdapter<T>() {
            override fun fromJson(reader: JsonReader): T? = delegate.fromJson(reader)
            override fun toJson(writer: JsonWriter, value: T?) {
                val prev = writer.serializeNulls
                writer.serializeNulls = true
                try { delegate.toJson(writer, value) } finally { writer.serializeNulls = prev }
            }
        }
    }

    protected open val isLenient: Boolean get() = false

    fun interface Factory {
        fun create(type: Type, annotations: Set<Annotation>, moshi: Moshi): JsonAdapter<*>?
    }
}

internal class NullSafeJsonAdapter<T>(internal val delegate: JsonAdapter<T>) : JsonAdapter<T?>() {
    override fun fromJson(reader: JsonReader): T? {
        return if (reader.peek() == JsonReader.Token.NULL) reader.nextNull() else delegate.fromJson(reader)
    }

    override fun toJson(writer: JsonWriter, value: T?) {
        if (value == null) writer.nullValue() else delegate.toJson(writer, value)
    }
}

private class NonNullJsonAdapter<T>(private val delegate: JsonAdapter<T>) : JsonAdapter<T>() {
    override fun fromJson(reader: JsonReader): T? {
        if (reader.peek() == JsonReader.Token.NULL) {
            throw JsonDataException("Unexpected null at ${reader.path}")
        }
        return delegate.fromJson(reader)
    }

    override fun toJson(writer: JsonWriter, value: T?) {
        if (value == null) {
            throw JsonDataException("Unexpected null at ${writer.path}")
        }
        delegate.toJson(writer, value)
    }
}
