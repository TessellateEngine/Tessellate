package com.nitrous.tessellate.karmi.kotlin.reflect

import com.nitrous.tessellate.karmi.Json
import com.nitrous.tessellate.karmi.JsonAdapter
import com.nitrous.tessellate.karmi.JsonDataException
import com.nitrous.tessellate.karmi.JsonReader
import com.nitrous.tessellate.karmi.JsonWriter
import com.nitrous.tessellate.karmi.Moshi
import com.nitrous.tessellate.karmi.Types
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import kotlin.reflect.KClass
import kotlin.reflect.KParameter
import kotlin.reflect.KProperty1
import kotlin.reflect.KType
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.isAccessible
import kotlin.reflect.jvm.javaType

/**
 * Reflection fallback adapter factory for Kotlin classes (forked from `moshi-kotlin`).
 * Generated adapters from `:karmi-codegen` always run FIRST; this factory handles
 * un-generated classes, tests, and reflection-vs-codegen parity verification.
 */
class KotlinJsonAdapterFactory : JsonAdapter.Factory {
    override fun create(type: Type, annotations: Set<Annotation>, moshi: Moshi): JsonAdapter<*>? {
        if (annotations.isNotEmpty()) return null
        val rawClass = Types.getRawType(type)
        if (rawClass.isInterface || rawClass.isEnum || rawClass.isPrimitive || rawClass.isArray) return null
        if (rawClass.name.startsWith("java.") || rawClass.name.startsWith("kotlin.") || rawClass.name.startsWith("javax.")) return null
        if (rawClass.getAnnotation(Metadata::class.java) == null) return null

        val kClass: KClass<Any> = @Suppress("UNCHECKED_CAST") (rawClass.kotlin as KClass<Any>)
        val constructor = kClass.primaryConstructor ?: return null
        constructor.isAccessible = true

        val typeArgsMap = buildTypeVarMap(rawClass, type)
        val propByName = LinkedHashMap<String, KProperty1<Any, *>>()
        for (prop in kClass.memberProperties) {
            prop.isAccessible = true
            propByName[prop.name] = prop
        }

        val bindings = ArrayList<Binding>()
        val bindingByJsonName = LinkedHashMap<String, Binding>()
        for (param in constructor.parameters) {
            val paramName = param.name ?: continue
            val prop = propByName[paramName] ?: continue
            val jsonAnn = param.annotations.filterIsInstance<Json>().firstOrNull()
                ?: prop.annotations.filterIsInstance<Json>().firstOrNull()
            val ignored = jsonAnn?.ignore == true
            val jsonName = jsonAnn?.name?.takeIf { it != Json.UNSET_NAME } ?: paramName
            val resolvedType = resolveType(param.type, typeArgsMap)
            val adapter = @Suppress("UNCHECKED_CAST") (moshi.adapter<Any?>(resolvedType) as JsonAdapter<Any?>)
            val binding = Binding(
                param = param,
                property = prop,
                jsonName = jsonName,
                ignored = ignored,
                nullable = param.type.isMarkedNullable,
                optional = param.isOptional,
                adapter = adapter
            )
            bindings.add(binding)
            if (!ignored) {
                bindingByJsonName[jsonName] = binding
            }
        }

        return KotlinJsonAdapter(constructor, bindings, bindingByJsonName).nullSafe()
    }

    private fun buildTypeVarMap(rawClass: Class<*>, type: Type): Map<String, Type> {
        if (type !is ParameterizedType) return emptyMap()
        val params = rawClass.typeParameters
        val args = type.actualTypeArguments
        val map = LinkedHashMap<String, Type>(params.size)
        for (i in params.indices) {
            if (i < args.size) map[params[i].name] = args[i]
        }
        return map
    }

    private fun resolveType(kType: KType, typeVarMap: Map<String, Type>): Type {
        val jType = kType.javaType
        return if (jType is TypeVariable<*>) {
            typeVarMap[jType.name] ?: Any::class.java
        } else {
            jType
        }
    }

    private class Binding(
        val param: KParameter,
        val property: KProperty1<Any, *>,
        val jsonName: String,
        val ignored: Boolean,
        val nullable: Boolean,
        val optional: Boolean,
        val adapter: JsonAdapter<Any?>
    )

    private class KotlinJsonAdapter(
        private val constructor: kotlin.reflect.KFunction<Any>,
        private val bindings: List<Binding>,
        private val byJsonName: Map<String, Binding>
    ) : JsonAdapter<Any>() {
        override fun fromJson(reader: JsonReader): Any {
            val values = LinkedHashMap<KParameter, Any?>()
            val present = HashSet<KParameter>()

            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                val binding = byJsonName[name]
                if (binding == null) {
                    if (reader.failOnUnknown) {
                        throw JsonDataException("Unknown property '$name' at ${reader.path}")
                    }
                    reader.skipValue()
                    continue
                }
                val parsed = if (reader.peek() == JsonReader.Token.NULL) {
                    if (!binding.nullable && !binding.optional) {
                        throw JsonDataException("Non-null value '${binding.jsonName}' was null at ${reader.path}")
                    }
                    reader.nextNull()
                } else {
                    binding.adapter.fromJson(reader)
                }
                // If field is non-null with a default and JSON explicitly sends null, keep default (matches codegen parity)
                if (parsed == null && !binding.nullable && binding.optional) {
                    continue
                }
                values[binding.param] = parsed
                present.add(binding.param)
            }
            reader.endObject()

            for (binding in bindings) {
                if (binding.param !in present) {
                    if (binding.optional) {
                        continue
                    }
                    if (binding.nullable) {
                        values[binding.param] = null
                    } else {
                        throw JsonDataException("Required value '${binding.jsonName}' missing at ${reader.path}")
                    }
                }
            }
            return constructor.callBy(values)
        }

        override fun toJson(writer: JsonWriter, value: Any?) {
            if (value == null) {
                writer.nullValue()
                return
            }
            writer.beginObject()
            for (binding in bindings) {
                if (binding.ignored) continue
                writer.name(binding.jsonName)
                binding.adapter.toJson(writer, binding.property.get(value))
            }
            writer.endObject()
        }
    }
}
