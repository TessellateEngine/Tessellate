package com.nitrous.tessellate.karmi.codegen

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSTypeArgument
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.KSTypeReference
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Variance
import com.google.devtools.ksp.validate

private const val JSON_CLASS_ANNOTATION = "com.nitrous.tessellate.karmi.JsonClass"
private const val JSON_ANNOTATION = "com.nitrous.tessellate.karmi.Json"
private const val UNSET_NAME = "\u0000"

/**
 * KSP [SymbolProcessorProvider] for Karmi `@JsonClass(generateAdapter = true)` adapters.
 * Generates pure Kotlin `JsonAdapter` subclasses directly via [CodeGenerator] with zero
 * runtime KotlinPoet or external codegen library dependency.
 */
class KarmiJsonClassSymbolProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor {
        return KarmiJsonClassSymbolProcessor(
            codeGenerator = environment.codeGenerator,
            logger = environment.logger
        )
    }
}

class KarmiJsonClassSymbolProcessor(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger
) : SymbolProcessor {

    override fun process(resolver: Resolver): List<KSAnnotated> {
        val symbols = resolver.getSymbolsWithAnnotation(JSON_CLASS_ANNOTATION)
        val deferred = ArrayList<KSAnnotated>()

        for (symbol in symbols) {
            if (!symbol.validate()) {
                deferred.add(symbol)
                continue
            }
            val classDecl = symbol as? KSClassDeclaration ?: continue
            val jsonClassAnn = classDecl.annotations.firstOrNull {
                it.annotationType.resolve().declaration.qualifiedName?.asString() == JSON_CLASS_ANNOTATION
            } ?: continue
            val generateAdapter = jsonClassAnn.arguments
                .firstOrNull { it.name?.asString() == "generateAdapter" }?.value as? Boolean ?: false
            if (!generateAdapter) continue

            val validationError = validateTarget(classDecl)
            if (validationError != null) {
                logger.error(validationError, classDecl)
                continue
            }

            val spec = buildAdapterSpec(classDecl)
            val sourceCode = KarmiAdapterCodeEmitter.emit(spec)
            val containingFile: KSFile? = classDecl.containingFile
            val deps = if (containingFile != null) {
                Dependencies(aggregating = false, containingFile)
            } else {
                Dependencies(aggregating = false)
            }
            codeGenerator.createNewFile(
                dependencies = deps,
                packageName = spec.packageName,
                fileName = spec.adapterSimpleName
            ).bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(sourceCode)
            }
        }
        return deferred
    }

    internal fun validateTarget(classDecl: KSClassDeclaration): String? {
        if (classDecl.classKind != ClassKind.CLASS) {
            return "@JsonClass(generateAdapter = true) can only be applied to a class, not ${classDecl.classKind}: ${classDecl.simpleName.asString()}"
        }
        if (Modifier.ABSTRACT in classDecl.modifiers || Modifier.SEALED in classDecl.modifiers) {
            return "@JsonClass(generateAdapter = true) cannot be applied to abstract/sealed class: ${classDecl.simpleName.asString()}"
        }
        if (Modifier.INNER in classDecl.modifiers) {
            return "@JsonClass(generateAdapter = true) cannot be applied to inner class: ${classDecl.simpleName.asString()}"
        }
        if (classDecl.primaryConstructor == null) {
            return "@JsonClass(generateAdapter = true) requires a primary constructor on ${classDecl.simpleName.asString()}"
        }
        val visibility = classDecl.modifiers
        if (Modifier.PRIVATE in visibility) {
            return "@JsonClass(generateAdapter = true) cannot be applied to private class: ${classDecl.simpleName.asString()}"
        }
        return null
    }

    private fun buildAdapterSpec(classDecl: KSClassDeclaration): KarmiAdapterSpec {
        val packageName = classDecl.packageName.asString()
        val classChain = generateSequence<KSDeclaration>(classDecl) { it.parentDeclaration }
            .filterIsInstance<KSClassDeclaration>()
            .map { it.simpleName.asString() }
            .toList()
            .asReversed()
        val targetSimpleQualified = classChain.joinToString(".")
        val adapterSimpleName = "${classChain.joinToString("_")}JsonAdapter"
        val typeParams = classDecl.typeParameters.map { it.name.asString() }
        val ctor = classDecl.primaryConstructor!!
        val propByName = classDecl.getAllProperties().associateBy { it.simpleName.asString() }

        val fields = ctor.parameters.mapIndexed { index, param ->
            val propName = param.name?.asString() ?: "arg$index"
            val prop = propByName[propName]
            val jsonAnn = param.annotations.firstOrNull {
                it.annotationType.resolve().declaration.qualifiedName?.asString() == JSON_ANNOTATION
            } ?: prop?.annotations?.firstOrNull {
                it.annotationType.resolve().declaration.qualifiedName?.asString() == JSON_ANNOTATION
            }
            val customName = jsonAnn?.arguments?.firstOrNull { it.name?.asString() == "name" }?.value as? String
            val ignored = jsonAnn?.arguments?.firstOrNull { it.name?.asString() == "ignore" }?.value as? Boolean ?: false
            val jsonName = customName?.takeIf { it != UNSET_NAME } ?: propName
            val typeSpec = describeType(param.type, typeParams)
            KarmiFieldSpec(
                index = index,
                propertyName = propName,
                jsonName = jsonName,
                ignored = ignored,
                hasDefault = param.hasDefault,
                type = typeSpec
            )
        }

        val isInternal = generateSequence<KSDeclaration>(classDecl) { it.parentDeclaration }
            .filterIsInstance<KSClassDeclaration>()
            .any { Modifier.INTERNAL in it.modifiers }

        return KarmiAdapterSpec(
            packageName = packageName,
            targetClassName = targetSimpleQualified,
            adapterSimpleName = adapterSimpleName,
            typeParamNames = typeParams,
            fields = fields,
            isInternal = isInternal
        )
    }

    private fun describeType(typeRef: KSTypeReference, classTypeParams: List<String>): KarmiTypeSpec {
        val ksType = typeRef.resolve()
        val nullable = ksType.isMarkedNullable
        val decl = ksType.declaration
        if (decl is KSTypeParameter) {
            val idx = classTypeParams.indexOf(decl.name.asString())
            val paramName = decl.name.asString()
            return KarmiTypeSpec(
                kotlinType = if (nullable) "$paramName?" else paramName,
                rawKotlinType = "Any",
                javaClassExpr = if (idx >= 0) "types[$idx]" else "Any::class.java",
                typeArgs = emptyList(),
                isNullable = nullable,
                isTypeParameter = true,
                typeParamIndex = idx
            )
        }
        val fqName = decl.qualifiedName?.asString() ?: "kotlin.Any"
        val args = ksType.arguments.map { arg -> describeTypeArg(arg, classTypeParams) }
        val nonNullKotlin = if (args.isEmpty()) fqName else "$fqName<${args.joinToString(", ") { it.kotlinType }}>"
        val rawClassExpr = javaClassExpression(fqName)
        return KarmiTypeSpec(
            kotlinType = if (nullable) "$nonNullKotlin?" else nonNullKotlin,
            rawKotlinType = fqName,
            javaClassExpr = rawClassExpr,
            typeArgs = args,
            isNullable = nullable,
            isTypeParameter = false,
            typeParamIndex = -1
        )
    }

    private fun describeTypeArg(arg: KSTypeArgument, classTypeParams: List<String>): KarmiTypeSpec {
        val typeRef = arg.type ?: return KarmiTypeSpec(
            kotlinType = "*",
            rawKotlinType = "kotlin.Any",
            javaClassExpr = "Any::class.java",
            typeArgs = emptyList(),
            isNullable = true,
            isTypeParameter = false,
            typeParamIndex = -1
        )
        val base = describeType(typeRef, classTypeParams)
        return if (arg.variance == Variance.COVARIANT && !base.isTypeParameter) base else base
    }

    private fun javaClassExpression(fqName: String): String = when (fqName) {
        "kotlin.Boolean" -> "Boolean::class.javaObjectType"
        "kotlin.Byte" -> "Byte::class.javaObjectType"
        "kotlin.Short" -> "Short::class.javaObjectType"
        "kotlin.Int" -> "Int::class.javaObjectType"
        "kotlin.Long" -> "Long::class.javaObjectType"
        "kotlin.Float" -> "Float::class.javaObjectType"
        "kotlin.Double" -> "Double::class.javaObjectType"
        "kotlin.Char" -> "Char::class.javaObjectType"
        "kotlin.String" -> "String::class.java"
        "kotlin.Any" -> "Any::class.java"
        "kotlin.collections.List", "kotlin.collections.MutableList" -> "List::class.java"
        "kotlin.collections.Set", "kotlin.collections.MutableSet" -> "Set::class.java"
        "kotlin.collections.Map", "kotlin.collections.MutableMap" -> "Map::class.java"
        "kotlin.collections.Collection", "kotlin.collections.MutableCollection" -> "Collection::class.java"
        else -> "$fqName::class.java"
    }
}

data class KarmiAdapterSpec(
    val packageName: String,
    val targetClassName: String,
    val adapterSimpleName: String,
    val typeParamNames: List<String>,
    val fields: List<KarmiFieldSpec>,
    val isInternal: Boolean = false
)

data class KarmiFieldSpec(
    val index: Int,
    val propertyName: String,
    val jsonName: String,
    val ignored: Boolean,
    val hasDefault: Boolean,
    val type: KarmiTypeSpec
)

data class KarmiTypeSpec(
    val kotlinType: String,
    val rawKotlinType: String,
    val javaClassExpr: String,
    val typeArgs: List<KarmiTypeSpec>,
    val isNullable: Boolean,
    val isTypeParameter: Boolean,
    val typeParamIndex: Int
)

/**
 * Emits clean, readable, zero-reflection Kotlin `JsonAdapter` source code.
 * Uses Kotlin's synthetic default constructor via cached `Constructor` ONLY when at least
 * one parameter with a default value was omitted from the JSON input.
 */
object KarmiAdapterCodeEmitter {
    fun emit(spec: KarmiAdapterSpec): String {
        val sb = StringBuilder(2048)
        if (spec.packageName.isNotEmpty()) {
            sb.appendLine("package ${spec.packageName}")
            sb.appendLine()
        }
        sb.appendLine("import com.nitrous.tessellate.karmi.JsonAdapter")
        sb.appendLine("import com.nitrous.tessellate.karmi.JsonDataException")
        sb.appendLine("import com.nitrous.tessellate.karmi.JsonReader")
        sb.appendLine("import com.nitrous.tessellate.karmi.JsonWriter")
        sb.appendLine("import com.nitrous.tessellate.karmi.Moshi")
        sb.appendLine("import com.nitrous.tessellate.karmi.Types")
        sb.appendLine("import java.lang.reflect.Constructor")
        sb.appendLine("import java.lang.reflect.Type")
        sb.appendLine()

        val hasTypeParams = spec.typeParamNames.isNotEmpty()
        val genericDecl = if (hasTypeParams) "<${spec.typeParamNames.joinToString(", ")}>" else ""
        val targetTypeRef = if (hasTypeParams) "${spec.targetClassName}$genericDecl" else spec.targetClassName
        val ctorParams = if (hasTypeParams) "moshi: Moshi, types: Array<Type>" else "moshi: Moshi"

        val visibility = if (spec.isInternal) "internal" else "public"
        sb.appendLine("/** Code generated by :karmi-codegen. Do not edit manually. */")
        sb.appendLine("@Suppress(\"UNCHECKED_CAST\", \"REDUNDANT_NULLABLE\", \"RemoveRedundantQualifierName\")")
        sb.appendLine("$visibility class ${spec.adapterSimpleName}$genericDecl($ctorParams) : JsonAdapter<$targetTypeRef>() {")

        val activeFields = spec.fields.filter { !it.ignored }
        val optionsLiteral = activeFields.joinToString(", ") { "\"${escapeKotlin(it.jsonName)}\"" }
        sb.appendLine("    private val options: JsonReader.Options = JsonReader.Options.of($optionsLiteral)")

        // Deduplicate field adapters by adapter expression so repeated String/Int/Boolean fields share one adapter.
        val adapterFieldByExpr = LinkedHashMap<String, String>()
        val fieldAdapterVar = HashMap<Int, String>()
        for (field in activeFields) {
            val typeExpr = emitJavaTypeExpr(field.type)
            val cacheKey = "$typeExpr|null=${field.type.isNullable}"
            val existing = adapterFieldByExpr[cacheKey]
            if (existing != null) {
                fieldAdapterVar[field.index] = existing
            } else {
                val varName = "adapter_${adapterFieldByExpr.size}"
                adapterFieldByExpr[cacheKey] = varName
                fieldAdapterVar[field.index] = varName
                val baseKotlin = field.type.kotlinType.removeSuffix("?")
                val initExpr = if (field.type.isNullable) {
                    "moshi.adapter<$baseKotlin>($typeExpr).nullSafe()"
                } else {
                    "moshi.adapter<$baseKotlin>($typeExpr)"
                }
                sb.appendLine("    private val $varName: JsonAdapter<${field.type.kotlinType}> = $initExpr")
            }
        }

        val maskCount = if (spec.fields.isEmpty()) 0 else ((spec.fields.size - 1) / 32) + 1
        val anyHasDefault = spec.fields.any { it.hasDefault || it.ignored }
        if (anyHasDefault) {
            sb.appendLine("    @Volatile")
            sb.appendLine("    private var constructorRef: Constructor<$targetTypeRef>? = null")
        }

        sb.appendLine()
        sb.appendLine("    override fun fromJson(reader: JsonReader): $targetTypeRef {")
        for (f in spec.fields) {
            val initVal = "null"
            val varType = if (f.type.kotlinType.endsWith("?")) f.type.kotlinType else "${f.type.kotlinType}?"
            sb.appendLine("        var f_${f.index}: $varType = $initVal")
            if (f.type.isNullable && !f.hasDefault) {
                sb.appendLine("        var s_${f.index}: Boolean = false")
            }
        }
        if (anyHasDefault) {
            for (m in 0 until maskCount) {
                sb.appendLine("        var mask$m: Int = -1")
            }
        }
        sb.appendLine("        reader.beginObject()")
        sb.appendLine("        while (reader.hasNext()) {")
        sb.appendLine("            when (reader.selectName(options)) {")
        activeFields.forEachIndexed { optIdx, f ->
            val adapterVar = fieldAdapterVar[f.index]!!
            val maskIdx = f.index / 32
            val maskBit = 1 shl (f.index % 32)
            val maskClear = maskBit.inv()
            sb.appendLine("                $optIdx -> {")
            sb.appendLine("                    if (reader.peek() == JsonReader.Token.NULL) {")
            if (f.type.isNullable) {
                sb.appendLine("                        f_${f.index} = reader.nextNull()")
                if (!f.hasDefault) sb.appendLine("                        s_${f.index} = true")
                if (anyHasDefault) sb.appendLine("                        mask$maskIdx = mask$maskIdx and ($maskClear)")
            } else if (f.hasDefault) {
                sb.appendLine("                        reader.nextNull()")
            } else {
                sb.appendLine("                        throw JsonDataException(\"Non-null value '${escapeKotlin(f.jsonName)}' was null at \${reader.path}\")")
            }
            sb.appendLine("                    } else {")
            sb.appendLine("                        f_${f.index} = $adapterVar.fromJson(reader)")
            if (!f.type.isNullable && !f.hasDefault) {
                sb.appendLine("                            ?: throw JsonDataException(\"Non-null value '${escapeKotlin(f.jsonName)}' was null at \${reader.path}\")")
            }
            if (f.type.isNullable && !f.hasDefault) {
                sb.appendLine("                        s_${f.index} = true")
            }
            if (anyHasDefault) sb.appendLine("                        mask$maskIdx = mask$maskIdx and ($maskClear)")
            sb.appendLine("                    }")
            sb.appendLine("                }")
        }
        sb.appendLine("                -1 -> {")
        sb.appendLine("                    reader.skipName()")
        sb.appendLine("                    reader.skipValue()")
        sb.appendLine("                }")
        sb.appendLine("            }")
        sb.appendLine("        }")
        sb.appendLine("        reader.endObject()")

        // Check required non-default fields
        for (f in spec.fields) {
            if (!f.hasDefault && !f.ignored) {
                if (!f.type.isNullable) {
                    sb.appendLine("        if (f_${f.index} == null) throw JsonDataException(\"Required value '${escapeKotlin(f.jsonName)}' missing at \${reader.path}\")")
                } else {
                    sb.appendLine("        if (!s_${f.index}) throw JsonDataException(\"Required value '${escapeKotlin(f.jsonName)}' missing at \${reader.path}\")")
                }
            }
        }

        if (!anyHasDefault) {
            val args = spec.fields.joinToString(", ") { f ->
                if (f.type.isNullable) "f_${f.index}" else "f_${f.index}!!"
            }
            sb.appendLine("        return ${spec.targetClassName}($args)")
        } else {
            val allProvidedCond = (0 until maskCount).joinToString(" && ") { "mask$it == 0" }
            val directArgs = spec.fields.joinToString(", ") { f ->
                if (f.type.isNullable) "f_${f.index}" else "f_${f.index}!!"
            }
            sb.appendLine("        if ($allProvidedCond) {")
            sb.appendLine("            return ${spec.targetClassName}($directArgs)")
            sb.appendLine("        }")
            val ctorArgTypes = buildList {
                spec.fields.forEach { add(jvmConstructorParamType(it.type)) }
                repeat(maskCount) { add("Int::class.javaPrimitiveType") }
                add("Class.forName(\"kotlin.jvm.internal.DefaultConstructorMarker\")")
            }.joinToString(", ")
            sb.appendLine("        val localCtor = constructorRef ?: ${spec.targetClassName}::class.java.getDeclaredConstructor($ctorArgTypes).also {")
            sb.appendLine("            it.isAccessible = true")
            sb.appendLine("            constructorRef = it")
            sb.appendLine("        }")
            val invokeArgs = buildList {
                spec.fields.forEach { f -> add("f_${f.index} ?: ${jvmFallbackLiteral(f.type)}") }
                repeat(maskCount) { add("mask$it") }
                add("null")
            }.joinToString(", ")
            sb.appendLine("        return localCtor.newInstance($invokeArgs)")
        }
        sb.appendLine("    }")
        sb.appendLine()

        sb.appendLine("    override fun toJson(writer: JsonWriter, value: $targetTypeRef?) {")
        sb.appendLine("        if (value == null) {")
        sb.appendLine("            writer.nullValue()")
        sb.appendLine("            return")
        sb.appendLine("        }")
        sb.appendLine("        writer.beginObject()")
        for (f in activeFields) {
            val adapterVar = fieldAdapterVar[f.index]!!
            sb.appendLine("        writer.name(\"${escapeKotlin(f.jsonName)}\")")
            sb.appendLine("        $adapterVar.toJson(writer, value.${f.propertyName})")
        }
        sb.appendLine("        writer.endObject()")
        sb.appendLine("    }")
        sb.appendLine("}")
        return sb.toString()
    }

    private fun emitJavaTypeExpr(type: KarmiTypeSpec): String {
        if (type.isTypeParameter) return type.javaClassExpr
        if (type.typeArgs.isEmpty()) return type.javaClassExpr
        val args = type.typeArgs.joinToString(", ") { arg ->
            if (arg.kotlinType == "*") "Any::class.java" else emitJavaTypeExpr(arg)
        }
        return "Types.newParameterizedType(${type.javaClassExpr}, $args)"
    }

    private fun jvmConstructorParamType(type: KarmiTypeSpec): String {
        if (type.isNullable || type.isTypeParameter) return if (type.isTypeParameter) "Any::class.java" else type.javaClassExpr
        return when (type.rawKotlinType) {
            "kotlin.Boolean" -> "Boolean::class.javaPrimitiveType"
            "kotlin.Byte" -> "Byte::class.javaPrimitiveType"
            "kotlin.Short" -> "Short::class.javaPrimitiveType"
            "kotlin.Int" -> "Int::class.javaPrimitiveType"
            "kotlin.Long" -> "Long::class.javaPrimitiveType"
            "kotlin.Float" -> "Float::class.javaPrimitiveType"
            "kotlin.Double" -> "Double::class.javaPrimitiveType"
            "kotlin.Char" -> "Char::class.javaPrimitiveType"
            else -> type.javaClassExpr
        }
    }

    private fun jvmFallbackLiteral(type: KarmiTypeSpec): String {
        if (type.isNullable) return "null"
        return when (type.rawKotlinType) {
            "kotlin.Boolean" -> "false"
            "kotlin.Byte" -> "0.toByte()"
            "kotlin.Short" -> "0.toShort()"
            "kotlin.Int" -> "0"
            "kotlin.Long" -> "0L"
            "kotlin.Float" -> "0f"
            "kotlin.Double" -> "0.0"
            "kotlin.Char" -> "'\\u0000'"
            else -> "null"
        }
    }

    private fun escapeKotlin(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
}
