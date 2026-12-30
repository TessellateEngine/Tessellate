package com.nitrous.tessellate.karmi

import com.nitrous.tessellate.karmi.kotlin.reflect.KotlinJsonAdapterFactory
import java.lang.reflect.Constructor
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates JSON adapter lookup across user factories, built-in standard adapters,
 * KSP-generated `<Type>JsonAdapter` classes (preferred), and [KotlinJsonAdapterFactory] fallback.
 *
 * Forked from `square/moshi` and repackaged under `com.nitrous.tessellate.karmi.*`.
 */
class Moshi private constructor(builder: Builder) {
    private val factories: List<JsonAdapter.Factory> = buildList {
        addAll(builder.factories)
        add(BuiltInAdaptersFactory)
        add(GeneratedAdapterFactory)
        addAll(builder.lastFactories)
        // Always include reflection fallback as the last resort (NOT default; generated adapters run first).
        if (builder.lastFactories.none { it is KotlinJsonAdapterFactory }) {
            add(KotlinJsonAdapterFactory())
        }
    }

    private val adapterCache = ConcurrentHashMap<CacheKey, JsonAdapter<*>>()

    fun <T> adapter(type: Class<T>): JsonAdapter<T> = adapter(type as Type)

    @Suppress("UNCHECKED_CAST")
    fun <T> adapter(type: Type): JsonAdapter<T> = adapter(type, emptySet())

    @Suppress("UNCHECKED_CAST")
    fun <T> adapter(type: Type, annotations: Set<Annotation>): JsonAdapter<T> {
        val canonical = canonicalize(type)
        val key = CacheKey(canonical, annotations)
        adapterCache[key]?.let { return it as JsonAdapter<T> }

        // Allow recursive self-referencing adapters via deferred lookup if needed.
        for (factory in factories) {
            val created = factory.create(canonical, annotations, this)
            if (created != null) {
                adapterCache.putIfAbsent(key, created)
                return created as JsonAdapter<T>
            }
        }
        throw IllegalArgumentException("No Karmi JsonAdapter found for type $canonical with annotations $annotations")
    }

    fun newBuilder(): Builder {
        val b = Builder()
        val end = factories.indexOfFirst { it === BuiltInAdaptersFactory }.coerceAtLeast(0)
        for (i in 0 until end) b.add(factories[i])
        return b
    }

    class Builder {
        internal val factories = ArrayList<JsonAdapter.Factory>()
        internal val lastFactories = ArrayList<JsonAdapter.Factory>()

        fun add(factory: JsonAdapter.Factory): Builder = apply {
            factories.add(factory)
        }

        fun addLast(factory: JsonAdapter.Factory): Builder = apply {
            lastFactories.add(factory)
        }

        fun <T> add(type: Type, adapter: JsonAdapter<T>): Builder = add { requested, annotations, _ ->
            if (annotations.isEmpty() && canonicalize(requested) == canonicalize(type)) adapter else null
        }

        fun build(): Moshi = Moshi(this)
    }

    private data class CacheKey(val type: Type, val annotations: Set<Annotation>)

    companion object {
        private fun canonicalize(type: Type): Type {
            return when (type) {
                Boolean::class.javaPrimitiveType -> Boolean::class.javaObjectType
                Byte::class.javaPrimitiveType -> Byte::class.javaObjectType
                Short::class.javaPrimitiveType -> Short::class.javaObjectType
                Int::class.javaPrimitiveType -> Int::class.javaObjectType
                Long::class.javaPrimitiveType -> Long::class.javaObjectType
                Float::class.javaPrimitiveType -> Float::class.javaObjectType
                Double::class.javaPrimitiveType -> Double::class.javaObjectType
                Char::class.javaPrimitiveType -> Char::class.javaObjectType
                else -> type
            }
        }
    }
}

/**
 * Looks up KSP-generated `<ClassName>JsonAdapter` classes emitted by `:karmi-codegen`.
 * Prefers generated adapters over reflection fallback for zero-reflection hot paths.
 */
internal object GeneratedAdapterFactory : JsonAdapter.Factory {
    override fun create(type: Type, annotations: Set<Annotation>, moshi: Moshi): JsonAdapter<*>? {
        if (annotations.isNotEmpty()) return null
        val rawClass = Types.getRawType(type)
        val jsonClass = rawClass.getAnnotation(JsonClass::class.java) ?: return null
        if (!jsonClass.generateAdapter) return null
        val adapterName = "${rawClass.name.replace('$', '_')}JsonAdapter"
        val adapterClass = try {
            Class.forName(adapterName, true, rawClass.classLoader)
        } catch (_: ClassNotFoundException) {
            return null
        }
        val ctor = findGeneratedConstructor(adapterClass, type) ?: return null
        val instance = when (ctor.parameterCount) {
            1 -> ctor.newInstance(moshi)
            2 -> ctor.newInstance(moshi, if (type is ParameterizedType) type.actualTypeArguments else emptyArray<Type>())
            else -> return null
        }
        return (instance as JsonAdapter<*>).nullSafe()
    }

    private fun findGeneratedConstructor(adapterClass: Class<*>, type: Type): Constructor<*>? {
        if (type is ParameterizedType) {
            try {
                return adapterClass.getDeclaredConstructor(Moshi::class.java, Array<Type>::class.java)
            } catch (_: NoSuchMethodException) {
            }
        }
        return try {
            adapterClass.getDeclaredConstructor(Moshi::class.java)
        } catch (_: NoSuchMethodException) {
            null
        }
    }
}

/**
 * Standard built-in adapters for primitives, strings, enums, collections, maps, and untyped JSON values.
 */
internal object BuiltInAdaptersFactory : JsonAdapter.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun create(type: Type, annotations: Set<Annotation>, moshi: Moshi): JsonAdapter<*>? {
        if (annotations.isNotEmpty()) return null
        val raw = Types.getRawType(type)
        return when {
            raw == Boolean::class.javaObjectType || raw == Boolean::class.javaPrimitiveType -> BooleanAdapter.nullSafe()
            raw == Byte::class.javaObjectType || raw == Byte::class.javaPrimitiveType -> ByteAdapter.nullSafe()
            raw == Short::class.javaObjectType || raw == Short::class.javaPrimitiveType -> ShortAdapter.nullSafe()
            raw == Int::class.javaObjectType || raw == Int::class.javaPrimitiveType -> IntAdapter.nullSafe()
            raw == Long::class.javaObjectType || raw == Long::class.javaPrimitiveType -> LongAdapter.nullSafe()
            raw == Float::class.javaObjectType || raw == Float::class.javaPrimitiveType -> FloatAdapter.nullSafe()
            raw == Double::class.javaObjectType || raw == Double::class.javaPrimitiveType -> DoubleAdapter.nullSafe()
            raw == Char::class.javaObjectType || raw == Char::class.javaPrimitiveType -> CharAdapter.nullSafe()
            raw == String::class.java -> StringAdapter.nullSafe()
            raw == Any::class.java -> ObjectJsonAdapter(moshi).nullSafe()
            raw.isEnum -> EnumJsonAdapter(raw as Class<out Enum<*>>).nullSafe()
            raw == List::class.java || raw == Collection::class.java -> {
                val elemType = Types.collectionElementType(type, raw)
                ListJsonAdapter(moshi.adapter<Any?>(elemType)).nullSafe()
            }
            raw == Set::class.java -> {
                val elemType = Types.collectionElementType(type, raw)
                SetJsonAdapter(moshi.adapter<Any?>(elemType)).nullSafe()
            }
            Map::class.java.isAssignableFrom(raw) -> {
                val (kType, vType) = Types.mapKeyAndValueTypes(type, raw)
                MapJsonAdapter(moshi.adapter<Any?>(kType), moshi.adapter<Any?>(vType)).nullSafe()
            }
            else -> null
        }
    }

    private val BooleanAdapter = object : JsonAdapter<Boolean>() {
        override fun fromJson(reader: JsonReader): Boolean = reader.nextBoolean()
        override fun toJson(writer: JsonWriter, value: Boolean?) { writer.value(value) }
    }
    private val ByteAdapter = object : JsonAdapter<Byte>() {
        override fun fromJson(reader: JsonReader): Byte = reader.nextInt().toByte()
        override fun toJson(writer: JsonWriter, value: Byte?) {
            if (value == null) writer.nullValue() else writer.value(value.toLong())
        }
    }
    private val ShortAdapter = object : JsonAdapter<Short>() {
        override fun fromJson(reader: JsonReader): Short = reader.nextInt().toShort()
        override fun toJson(writer: JsonWriter, value: Short?) {
            if (value == null) writer.nullValue() else writer.value(value.toLong())
        }
    }
    private val IntAdapter = object : JsonAdapter<Int>() {
        override fun fromJson(reader: JsonReader): Int = reader.nextInt()
        override fun toJson(writer: JsonWriter, value: Int?) {
            if (value == null) writer.nullValue() else writer.value(value.toLong())
        }
    }
    private val LongAdapter = object : JsonAdapter<Long>() {
        override fun fromJson(reader: JsonReader): Long = reader.nextLong()
        override fun toJson(writer: JsonWriter, value: Long?) {
            if (value == null) writer.nullValue() else writer.value(value)
        }
    }
    private val FloatAdapter = object : JsonAdapter<Float>() {
        override fun fromJson(reader: JsonReader): Float = reader.nextDouble().toFloat()
        override fun toJson(writer: JsonWriter, value: Float?) {
            if (value == null) writer.nullValue() else writer.value(value)
        }
    }
    private val DoubleAdapter = object : JsonAdapter<Double>() {
        override fun fromJson(reader: JsonReader): Double = reader.nextDouble()
        override fun toJson(writer: JsonWriter, value: Double?) {
            if (value == null) writer.nullValue() else writer.value(value)
        }
    }
    private val CharAdapter = object : JsonAdapter<Char>() {
        override fun fromJson(reader: JsonReader): Char {
            val s = reader.nextString()
            if (s.length != 1) throw JsonDataException("Expected single char string, got '$s' at ${reader.path}")
            return s[0]
        }
        override fun toJson(writer: JsonWriter, value: Char?) {
            if (value == null) writer.nullValue() else writer.value(value.toString())
        }
    }
    private val StringAdapter = object : JsonAdapter<String>() {
        override fun fromJson(reader: JsonReader): String = reader.nextString()
        override fun toJson(writer: JsonWriter, value: String?) { writer.value(value) }
    }

    private class EnumJsonAdapter(private val enumClass: Class<out Enum<*>>) : JsonAdapter<Enum<*>>() {
        private val nameMap = LinkedHashMap<String, Enum<*>>()
        private val constantNames = LinkedHashMap<Enum<*>, String>()

        init {
            for (constant in enumClass.enumConstants!!) {
                val field = enumClass.getField(constant.name)
                val jsonName = field.getAnnotation(Json::class.java)?.name
                    ?.takeIf { it != Json.UNSET_NAME } ?: constant.name
                nameMap[jsonName] = constant
                constantNames[constant] = jsonName
            }
        }

        override fun fromJson(reader: JsonReader): Enum<*> {
            val name = reader.nextString()
            return nameMap[name]
                ?: throw JsonDataException("Expected one of ${nameMap.keys} but was '$name' at ${reader.path}")
        }

        override fun toJson(writer: JsonWriter, value: Enum<*>?) {
            if (value == null) writer.nullValue() else writer.value(constantNames[value] ?: value.name)
        }
    }

    private class ListJsonAdapter(private val elementAdapter: JsonAdapter<Any?>) : JsonAdapter<List<Any?>>() {
        override fun fromJson(reader: JsonReader): List<Any?> {
            val result = ArrayList<Any?>()
            reader.beginArray()
            while (reader.hasNext()) result.add(elementAdapter.fromJson(reader))
            reader.endArray()
            return result
        }

        override fun toJson(writer: JsonWriter, value: List<Any?>?) {
            if (value == null) { writer.nullValue(); return }
            writer.beginArray()
            for (i in value.indices) elementAdapter.toJson(writer, value[i])
            writer.endArray()
        }
    }

    private class SetJsonAdapter(private val elementAdapter: JsonAdapter<Any?>) : JsonAdapter<Set<Any?>>() {
        override fun fromJson(reader: JsonReader): Set<Any?> {
            val result = LinkedHashSet<Any?>()
            reader.beginArray()
            while (reader.hasNext()) result.add(elementAdapter.fromJson(reader))
            reader.endArray()
            return result
        }

        override fun toJson(writer: JsonWriter, value: Set<Any?>?) {
            if (value == null) { writer.nullValue(); return }
            writer.beginArray()
            for (item in value) elementAdapter.toJson(writer, item)
            writer.endArray()
        }
    }

    private class MapJsonAdapter(
        private val keyAdapter: JsonAdapter<Any?>,
        private val valueAdapter: JsonAdapter<Any?>
    ) : JsonAdapter<Map<Any?, Any?>>() {
        override fun fromJson(reader: JsonReader): Map<Any?, Any?> {
            // Preserves insertion order (LinkedHashMap) per §2.3 behavioral check!
            val result = LinkedHashMap<Any?, Any?>()
            reader.beginObject()
            while (reader.hasNext()) {
                val rawName = reader.nextName()
                val key: Any? = if (keyAdapter === StringAdapter ||
                    (keyAdapter is NullSafeJsonAdapter<*> && keyAdapter.delegate === StringAdapter)
                ) {
                    rawName
                } else {
                    keyAdapter.fromJsonValue(rawName)
                }
                result[key] = valueAdapter.fromJson(reader)
            }
            reader.endObject()
            return result
        }

        override fun toJson(writer: JsonWriter, value: Map<Any?, Any?>?) {
            if (value == null) { writer.nullValue(); return }
            writer.beginObject()
            for ((k, v) in value) {
                if (k == null) throw JsonDataException("Map key is null at ${writer.path}")
                writer.name(k.toString())
                valueAdapter.toJson(writer, v)
            }
            writer.endObject()
        }
    }

    private class ObjectJsonAdapter(private val moshi: Moshi) : JsonAdapter<Any>() {
        override fun fromJson(reader: JsonReader): Any? = reader.readJsonValue()

        @Suppress("UNCHECKED_CAST")
        override fun toJson(writer: JsonWriter, value: Any?) {
            if (value == null) { writer.nullValue(); return }
            when (value) {
                is String -> writer.value(value)
                is Boolean -> writer.value(value)
                is Int -> writer.value(value.toLong())
                is Long -> writer.value(value)
                is Short -> writer.value(value.toLong())
                is Byte -> writer.value(value.toLong())
                is Float -> writer.value(value)
                is Double -> writer.value(value)
                is Number -> writer.value(value)
                is Map<*, *> -> {
                    writer.beginObject()
                    for ((k, v) in value) {
                        writer.name(k.toString())
                        toJson(writer, v)
                    }
                    writer.endObject()
                }
                is Iterable<*> -> {
                    writer.beginArray()
                    for (item in value) toJson(writer, item)
                    writer.endArray()
                }
                else -> {
                    val adapter = moshi.adapter(value.javaClass) as JsonAdapter<Any?>
                    adapter.toJson(writer, value)
                }
            }
        }
    }
}
