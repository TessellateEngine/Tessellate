package com.nitrous.tessellate.karmi

/**
 * Customizes how a property or enum constant is encoded/decoded as JSON.
 */
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class Json(
    val name: String = UNSET_NAME,
    val ignore: Boolean = false
) {
    companion object {
        const val UNSET_NAME = "\u0000"
    }
}

/**
 * Marks a type for Karmi JSON adapter code generation (`:karmi-codegen`).
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS)
@MustBeDocumented
annotation class JsonClass(
    val generateAdapter: Boolean,
    val generator: String = ""
)

/**
 * Marks an annotation as a JSON qualifier distinguishing adapters for the same raw type.
 */
@Target(AnnotationTarget.ANNOTATION_CLASS)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class JsonQualifier

/**
 * Thrown when JSON data cannot be converted to the requested Kotlin/Java type.
 */
class JsonDataException(message: String? = null, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Thrown when malformed JSON syntax is encountered while reading or writing.
 */
class JsonEncodingException(message: String? = null, cause: Throwable? = null) : RuntimeException(message, cause)
