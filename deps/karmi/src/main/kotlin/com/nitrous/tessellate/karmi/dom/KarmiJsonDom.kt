package com.nitrous.tessellate.karmi.dom

import com.nitrous.tessellate.karmi.JsonDataException
import com.nitrous.tessellate.karmi.JsonEncodingException
import com.nitrous.tessellate.karmi.JsonReader
import com.nitrous.tessellate.karmi.JsonWriter
import java.io.IOException

/**
 * Exception thrown by Karmi DOM helpers (replaces `org.json.JSONException`).
 */
class KarmiJsonException(message: String? = null, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Sentinel representing an explicit JSON `null` in DOM objects/arrays.
 */
object KarmiJsonNull {
    override fun equals(other: Any?): Boolean = other === this || other == null
    override fun hashCode(): Int = 0
    override fun toString(): String = "null"
}

/**
 * Lightweight insertion-ordered JSON object backed directly by Karmi's streaming
 * [JsonReader] / [JsonWriter] (replaces `org.json.JSONObject`).
 */
class KarmiJsonObject {
    private val map = LinkedHashMap<String, Any?>()

    constructor()

    constructor(json: String) {
        try {
            val reader = JsonReader.ofString(json).apply { isLenient = true }
            if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                throw KarmiJsonException("Expected JSON object, got ${reader.peek()} at ${reader.path}")
            }
            readIntoObject(reader, this)
        } catch (e: KarmiJsonException) {
            throw e
        } catch (e: Exception) {
            throw KarmiJsonException(e.message ?: "Invalid JSON object", e)
        }
    }

    internal constructor(entries: LinkedHashMap<String, Any?>) {
        map.putAll(entries)
    }

    fun length(): Int = map.size

    fun has(key: String): Boolean = map.containsKey(key)

    fun isNull(key: String): Boolean {
        val v = map[key]
        return v == null || v === KarmiJsonNull
    }

    fun keys(): Iterator<String> = map.keys.iterator()

    fun keySet(): Set<String> = map.keys

    fun opt(key: String): Any? = map[key]

    fun get(key: String): Any =
        map[key]?.takeIf { it !== KarmiJsonNull } ?: throw KarmiJsonException("No value for $key")

    fun optString(key: String, fallback: String = ""): String {
        val v = map[key] ?: return fallback
        if (v === KarmiJsonNull) return fallback
        return v.toString()
    }

    fun getString(key: String): String {
        val v = map[key] ?: throw KarmiJsonException("No value for $key")
        if (v === KarmiJsonNull) throw KarmiJsonException("Null value for $key")
        return v.toString()
    }

    fun optBoolean(key: String, fallback: Boolean = false): Boolean {
        val v = map[key] ?: return fallback
        return when (v) {
            is Boolean -> v
            is String -> when {
                v.equals("true", ignoreCase = true) -> true
                v.equals("false", ignoreCase = true) -> false
                else -> fallback
            }
            else -> fallback
        }
    }

    fun getBoolean(key: String): Boolean {
        val v = map[key] ?: throw KarmiJsonException("No value for $key")
        return when (v) {
            is Boolean -> v
            is String -> when {
                v.equals("true", ignoreCase = true) -> true
                v.equals("false", ignoreCase = true) -> false
                else -> throw KarmiJsonException("Value $v for $key cannot be converted to Boolean")
            }
            else -> throw KarmiJsonException("Value $v for $key cannot be converted to Boolean")
        }
    }

    fun optInt(key: String, fallback: Int = 0): Int {
        val v = map[key] ?: return fallback
        return when (v) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: v.toDoubleOrNull()?.toInt() ?: fallback
            else -> fallback
        }
    }

    fun getInt(key: String): Int {
        val v = map[key] ?: throw KarmiJsonException("No value for $key")
        return when (v) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: throw KarmiJsonException("Value $v for $key is not Int")
            else -> throw KarmiJsonException("Value $v for $key is not Int")
        }
    }

    fun optLong(key: String, fallback: Long = 0L): Long {
        val v = map[key] ?: return fallback
        return when (v) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: v.toDoubleOrNull()?.toLong() ?: fallback
            else -> fallback
        }
    }

    fun getLong(key: String): Long {
        val v = map[key] ?: throw KarmiJsonException("No value for $key")
        return when (v) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: throw KarmiJsonException("Value $v for $key is not Long")
            else -> throw KarmiJsonException("Value $v for $key is not Long")
        }
    }

    fun optDouble(key: String, fallback: Double = Double.NaN): Double {
        val v = map[key] ?: return fallback
        return when (v) {
            is Number -> v.toDouble()
            is String -> v.toDoubleOrNull() ?: fallback
            else -> fallback
        }
    }

    fun getDouble(key: String): Double {
        val v = map[key] ?: throw KarmiJsonException("No value for $key")
        return when (v) {
            is Number -> v.toDouble()
            is String -> v.toDoubleOrNull() ?: throw KarmiJsonException("Value $v for $key is not Double")
            else -> throw KarmiJsonException("Value $v for $key is not Double")
        }
    }

    fun optJSONObject(key: String): KarmiJsonObject? = map[key] as? KarmiJsonObject

    fun getJSONObject(key: String): KarmiJsonObject =
        map[key] as? KarmiJsonObject ?: throw KarmiJsonException("No JSONObject for $key")

    fun optJSONArray(key: String): KarmiJsonArray? = map[key] as? KarmiJsonArray

    fun getJSONArray(key: String): KarmiJsonArray =
        map[key] as? KarmiJsonArray ?: throw KarmiJsonException("No JSONArray for $key")

    fun put(key: String, value: Any?): KarmiJsonObject = apply {
        map[key] = normalizeDomValue(value)
    }

    fun put(key: String, value: Boolean): KarmiJsonObject = apply { map[key] = value }
    fun put(key: String, value: Int): KarmiJsonObject = apply { map[key] = value.toLong() }
    fun put(key: String, value: Long): KarmiJsonObject = apply { map[key] = value }
    fun put(key: String, value: Double): KarmiJsonObject = apply { map[key] = value }

    fun remove(key: String): Any? = map.remove(key)

    fun toMap(): Map<String, Any?> = LinkedHashMap(map)

    override fun toString(): String = toString(0)

    fun toString(indentFactor: Int): String {
        val indent = if (indentFactor > 0) " ".repeat(indentFactor) else ""
        return JsonWriter.toJsonString(indent = indent, serializeNulls = true) { w ->
            writeDomValue(w, this)
        }
    }

    override fun equals(other: Any?): Boolean = other is KarmiJsonObject && map == other.map
    override fun hashCode(): Int = map.hashCode()

    companion object {
        val NULL: Any = KarmiJsonNull
    }
}

/**
 * Lightweight JSON array backed directly by Karmi's streaming [JsonReader] / [JsonWriter]
 * (replaces `org.json.JSONArray`).
 */
class KarmiJsonArray {
    private val list = ArrayList<Any?>()

    constructor()

    constructor(json: String) {
        try {
            val reader = JsonReader.ofString(json).apply { isLenient = true }
            if (reader.peek() != JsonReader.Token.BEGIN_ARRAY) {
                throw KarmiJsonException("Expected JSON array, got ${reader.peek()} at ${reader.path}")
            }
            readIntoArray(reader, this)
        } catch (e: KarmiJsonException) {
            throw e
        } catch (e: Exception) {
            throw KarmiJsonException(e.message ?: "Invalid JSON array", e)
        }
    }

    constructor(collection: Collection<*>) {
        for (item in collection) list.add(normalizeDomValue(item))
    }

    fun length(): Int = list.size

    fun isNull(index: Int): Boolean {
        if (index !in list.indices) return true
        val v = list[index]
        return v == null || v === KarmiJsonNull
    }

    fun opt(index: Int): Any? = if (index in list.indices) list[index] else null

    fun get(index: Int): Any = opt(index)?.takeIf { it !== KarmiJsonNull }
        ?: throw KarmiJsonException("No value at index $index")

    fun optString(index: Int, fallback: String = ""): String {
        val v = opt(index) ?: return fallback
        if (v === KarmiJsonNull) return fallback
        return v.toString()
    }

    fun getString(index: Int): String {
        val v = opt(index) ?: throw KarmiJsonException("No value at index $index")
        if (v === KarmiJsonNull) throw KarmiJsonException("Null value at index $index")
        return v.toString()
    }

    fun optBoolean(index: Int, fallback: Boolean = false): Boolean = when (val v = opt(index)) {
        is Boolean -> v
        is String -> v.equals("true", ignoreCase = true)
        else -> fallback
    }

    fun optInt(index: Int, fallback: Int = 0): Int = when (val v = opt(index)) {
        is Number -> v.toInt()
        is String -> v.toIntOrNull() ?: fallback
        else -> fallback
    }

    fun getInt(index: Int): Int = when (val v = opt(index)) {
        is Number -> v.toInt()
        is String -> v.toIntOrNull() ?: throw KarmiJsonException("Not Int at index $index")
        else -> throw KarmiJsonException("Not Int at index $index")
    }

    fun optLong(index: Int, fallback: Long = 0L): Long = when (val v = opt(index)) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: fallback
        else -> fallback
    }

    fun optDouble(index: Int, fallback: Double = Double.NaN): Double = when (val v = opt(index)) {
        is Number -> v.toDouble()
        is String -> v.toDoubleOrNull() ?: fallback
        else -> fallback
    }

    fun optJSONObject(index: Int): KarmiJsonObject? = opt(index) as? KarmiJsonObject

    fun getJSONObject(index: Int): KarmiJsonObject =
        opt(index) as? KarmiJsonObject ?: throw KarmiJsonException("No JSONObject at index $index")

    fun optJSONArray(index: Int): KarmiJsonArray? = opt(index) as? KarmiJsonArray

    fun getJSONArray(index: Int): KarmiJsonArray =
        opt(index) as? KarmiJsonArray ?: throw KarmiJsonException("No JSONArray at index $index")

    fun put(value: Any?): KarmiJsonArray = apply { list.add(normalizeDomValue(value)) }
    fun put(value: Boolean): KarmiJsonArray = apply { list.add(value) }
    fun put(value: Int): KarmiJsonArray = apply { list.add(value.toLong()) }
    fun put(value: Long): KarmiJsonArray = apply { list.add(value) }
    fun put(value: Double): KarmiJsonArray = apply { list.add(value) }

    override fun toString(): String = toString(0)

    fun toString(indentFactor: Int): String {
        val indent = if (indentFactor > 0) " ".repeat(indentFactor) else ""
        return JsonWriter.toJsonString(indent = indent, serializeNulls = true) { w ->
            writeDomValue(w, this)
        }
    }

    override fun equals(other: Any?): Boolean = other is KarmiJsonArray && list == other.list
    override fun hashCode(): Int = list.hashCode()
}

/**
 * Lightweight tokener replacing `org.json.JSONTokener`.
 */
class KarmiJsonTokener(private val json: String) {
    private val reader = JsonReader.ofString(json).apply { isLenient = true }

    fun nextValue(): Any? {
        return try {
            readDomValue(reader)
        } catch (e: JsonDataException) {
            throw KarmiJsonException(e.message, e)
        } catch (e: JsonEncodingException) {
            throw KarmiJsonException(e.message, e)
        } catch (e: IOException) {
            throw KarmiJsonException(e.message, e)
        }
    }

    /**
     * Returns `'\u0000'` when at EOF (after whitespace), or the next non-whitespace token marker
     * when trailing content remains — matching `org.json.JSONTokener.nextClean()` for EOF checks.
     */
    fun nextClean(): Char {
        return try {
            when (reader.peek()) {
                JsonReader.Token.END_DOCUMENT -> '\u0000'
                JsonReader.Token.BEGIN_OBJECT -> '{'
                JsonReader.Token.END_OBJECT -> '}'
                JsonReader.Token.BEGIN_ARRAY -> '['
                JsonReader.Token.END_ARRAY -> ']'
                JsonReader.Token.STRING -> '"'
                JsonReader.Token.NUMBER -> '0'
                JsonReader.Token.BOOLEAN -> 't'
                JsonReader.Token.NULL -> 'n'
                JsonReader.Token.NAME -> '"'
            }
        } catch (_: Exception) {
            '?'
        }
    }
}

private fun readIntoObject(reader: JsonReader, target: KarmiJsonObject) {
    reader.beginObject()
    while (reader.hasNext()) {
        val key = reader.nextName()
        target.put(key, readDomValue(reader))
    }
    reader.endObject()
}

private fun readIntoArray(reader: JsonReader, target: KarmiJsonArray) {
    reader.beginArray()
    while (reader.hasNext()) {
        target.put(readDomValue(reader))
    }
    reader.endArray()
}

private fun readDomValue(reader: JsonReader): Any? {
    return when (reader.peek()) {
        JsonReader.Token.BEGIN_OBJECT -> KarmiJsonObject().also { readIntoObject(reader, it) }
        JsonReader.Token.BEGIN_ARRAY -> KarmiJsonArray().also { readIntoArray(reader, it) }
        JsonReader.Token.STRING -> reader.nextString()
        JsonReader.Token.BOOLEAN -> reader.nextBoolean()
        JsonReader.Token.NULL -> { reader.nextNull(); KarmiJsonNull }
        JsonReader.Token.NUMBER -> {
            val raw = reader.peekNumberRaw()
            if (raw.indexOf('.') >= 0 || raw.indexOf('e') >= 0 || raw.indexOf('E') >= 0) {
                reader.nextDouble()
            } else {
                try { reader.nextLong() } catch (_: JsonDataException) { reader.nextDouble() }
            }
        }
        else -> throw KarmiJsonException("Unexpected token ${reader.peek()} at ${reader.path}")
    }
}

private fun normalizeDomValue(value: Any?): Any? {
    return when (value) {
        null -> KarmiJsonNull
        is KarmiJsonNull, is KarmiJsonObject, is KarmiJsonArray, is String, is Boolean, is Number -> value
        is Map<*, *> -> {
            val obj = KarmiJsonObject()
            for ((k, v) in value) {
                if (k != null) obj.put(k.toString(), normalizeDomValue(v))
            }
            obj
        }
        is Collection<*> -> {
            val arr = KarmiJsonArray()
            for (item in value) arr.put(normalizeDomValue(item))
            arr
        }
        is Array<*> -> {
            val arr = KarmiJsonArray()
            for (item in value) arr.put(normalizeDomValue(item))
            arr
        }
        else -> value.toString()
    }
}

private fun writeDomValue(writer: JsonWriter, value: Any?) {
    when (value) {
        null, is KarmiJsonNull -> writer.nullValue()
        is KarmiJsonObject -> {
            writer.beginObject()
            for (k in value.keySet()) {
                writer.name(k)
                writeDomValue(writer, value.opt(k))
            }
            writer.endObject()
        }
        is KarmiJsonArray -> {
            writer.beginArray()
            for (i in 0 until value.length()) {
                writeDomValue(writer, value.opt(i))
            }
            writer.endArray()
        }
        is Boolean -> writer.value(value)
        is Int -> writer.value(value.toLong())
        is Long -> writer.value(value)
        is Short -> writer.value(value.toLong())
        is Byte -> writer.value(value.toLong())
        is Number -> writer.value(value)
        else -> writer.value(value.toString())
    }
}
