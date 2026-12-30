package com.nitrous.tessellate.karmi.codegen

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for `:karmi-codegen` pure-Kotlin adapter emitter (TDD-035.8 §2.2, §7).
 * Verifies zero KotlinPoet dependency, >32 parameter multi-mask support, internal visibility,
 * generics, nullable adapter `.nullSafe()`, `@Json(name=...)`, and `@Json(ignore=...)`.
 */
class KarmiCodegenTest {

    private fun strType(nullable: Boolean = false) = KarmiTypeSpec(
        kotlinType = if (nullable) "kotlin.String?" else "kotlin.String",
        rawKotlinType = "kotlin.String",
        javaClassExpr = "String::class.java",
        typeArgs = emptyList(),
        isNullable = nullable,
        isTypeParameter = false,
        typeParamIndex = -1
    )

    private fun intType(nullable: Boolean = false) = KarmiTypeSpec(
        kotlinType = if (nullable) "kotlin.Int?" else "kotlin.Int",
        rawKotlinType = "kotlin.Int",
        javaClassExpr = "Int::class.javaObjectType",
        typeArgs = emptyList(),
        isNullable = nullable,
        isTypeParameter = false,
        typeParamIndex = -1
    )

    @Test
    fun emitsStandardAdapterWithAliasesIgnoreAndNullableNullSafe() {
        val spec = KarmiAdapterSpec(
            packageName = "com.example.test",
            targetClassName = "ItemDto",
            adapterSimpleName = "ItemDtoJsonAdapter",
            typeParamNames = emptyList(),
            fields = listOf(
                KarmiFieldSpec(0, "id", "item_id", ignored = false, hasDefault = false, type = strType()),
                KarmiFieldSpec(1, "note", "note", ignored = false, hasDefault = true, type = strType(nullable = true)),
                KarmiFieldSpec(2, "cache", "cache", ignored = true, hasDefault = true, type = intType(nullable = true))
            )
        )
        val code = KarmiAdapterCodeEmitter.emit(spec)
        assertTrue(code.contains("public class ItemDtoJsonAdapter(moshi: Moshi) : JsonAdapter<ItemDto>()"))
        assertTrue(code.contains("""JsonReader.Options.of("item_id", "note")"""))
        assertTrue(code.contains("moshi.adapter<kotlin.String>(String::class.java).nullSafe()"))
        assertFalse(code.contains("\"cache\""))
        assertFalse(code.contains("kotlinpoet"))
        assertFalse(code.contains("com.squareup"))
    }

    @Test
    fun emitsMultipleMasksForClassesOver32FieldsAndAvoidsLongPromotion() {
        val fields = (0 until 40).map { i ->
            KarmiFieldSpec(i, "f$i", "f$i", ignored = false, hasDefault = true, type = intType())
        }
        val spec = KarmiAdapterSpec(
            packageName = "com.example.large",
            targetClassName = "BigConfig",
            adapterSimpleName = "BigConfigJsonAdapter",
            typeParamNames = emptyList(),
            fields = fields
        )
        val code = KarmiAdapterCodeEmitter.emit(spec)
        assertTrue(code.contains("var mask0: Int = -1"))
        assertTrue(code.contains("var mask1: Int = -1"))
        assertTrue(code.contains("mask0 == 0 && mask1 == 0"))
        // Bit 31 inverted must be Int.MAX_VALUE (2147483647), NOT -2147483648.inv()
        assertTrue(code.contains("mask0 = mask0 and (2147483647)"))
        assertFalse(code.contains("-2147483648.inv()"))
    }

    @Test
    fun emitsInternalVisibilityAndGenericTypeParams() {
        val tType = KarmiTypeSpec(
            kotlinType = "T",
            rawKotlinType = "Any",
            javaClassExpr = "types[0]",
            typeArgs = emptyList(),
            isNullable = false,
            isTypeParameter = true,
            typeParamIndex = 0
        )
        val spec = KarmiAdapterSpec(
            packageName = "com.example.gen",
            targetClassName = "Outer.Box",
            adapterSimpleName = "Outer_BoxJsonAdapter",
            typeParamNames = listOf("T"),
            fields = listOf(KarmiFieldSpec(0, "value", "value", ignored = false, hasDefault = false, type = tType)),
            isInternal = true
        )
        val code = KarmiAdapterCodeEmitter.emit(spec)
        assertTrue(code.contains("internal class Outer_BoxJsonAdapter<T>(moshi: Moshi, types: Array<Type>) : JsonAdapter<Outer.Box<T>>()"))
        assertTrue(code.contains("moshi.adapter<T>(types[0])"))
    }
}
