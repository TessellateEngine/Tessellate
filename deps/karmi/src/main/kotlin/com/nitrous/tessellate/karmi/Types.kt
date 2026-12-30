package com.nitrous.tessellate.karmi

import java.lang.reflect.GenericArrayType
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType
import java.util.Arrays

/**
 * Type factory utilities replacing upstream Moshi Types.
 */
object Types {
    @JvmStatic
    fun newParameterizedType(rawType: Type, vararg typeArguments: Type): ParameterizedType =
        KarmiParameterizedType(null, rawType, arrayOf(*typeArguments))

    @JvmStatic
    fun newParameterizedTypeWithOwner(ownerType: Type?, rawType: Type, vararg typeArguments: Type): ParameterizedType =
        KarmiParameterizedType(ownerType, rawType, arrayOf(*typeArguments))

    @JvmStatic
    fun getRawType(type: Type?): Class<*> {
        return when (type) {
            is Class<*> -> type
            is ParameterizedType -> type.rawType as Class<*>
            is GenericArrayType -> {
                val component = getRawType(type.genericComponentType)
                java.lang.reflect.Array.newInstance(component, 0).javaClass
            }
            is TypeVariable<*> -> Any::class.java
            is WildcardType -> getRawType(type.upperBounds[0])
            else -> throw IllegalArgumentException("Expected Class, ParameterizedType, or GenericArrayType, got $type")
        }
    }

    internal fun collectionElementType(context: Type, rawType: Class<*>): Type {
        return if (context is ParameterizedType && context.actualTypeArguments.isNotEmpty()) {
            val arg = context.actualTypeArguments[0]
            if (arg is WildcardType) arg.upperBounds[0] else arg
        } else {
            Any::class.java
        }
    }

    internal fun mapKeyAndValueTypes(context: Type, rawType: Class<*>): Pair<Type, Type> {
        return if (context is ParameterizedType && context.actualTypeArguments.size >= 2) {
            val k = context.actualTypeArguments[0].let { if (it is WildcardType) it.upperBounds[0] else it }
            val v = context.actualTypeArguments[1].let { if (it is WildcardType) it.upperBounds[0] else it }
            k to v
        } else {
            String::class.java to Any::class.java
        }
    }

    private class KarmiParameterizedType(
        private val ownerType: Type?,
        private val rawType: Type,
        private val typeArguments: Array<Type>
    ) : ParameterizedType {
        override fun getActualTypeArguments(): Array<Type> = typeArguments.copyOf()
        override fun getRawType(): Type = rawType
        override fun getOwnerType(): Type? = ownerType

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ParameterizedType) return false
            return ownerType == other.ownerType &&
                rawType == other.rawType &&
                Arrays.equals(typeArguments, other.actualTypeArguments)
        }

        override fun hashCode(): Int =
            Arrays.hashCode(typeArguments) xor rawType.hashCode() xor (ownerType?.hashCode() ?: 0)

        override fun toString(): String {
            val rawName = if (rawType is Class<*>) rawType.name else rawType.toString()
            return if (typeArguments.isEmpty()) rawName else {
                "$rawName<${typeArguments.joinToString(", ") { if (it is Class<*>) it.name else it.toString() }}>"
            }
        }
    }
}
