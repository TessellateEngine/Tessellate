package com.nitrous.tessellate.player.attribute

/**
 * Operation applied by an [AttributeModifier] in the final attribute formula:
 * `final = (base + sum(ADD)) * (1 + sum(MULTIPLY_BASE)) * product(1 + MULTIPLY_TOTAL)`
 */
enum class AttributeOperation {
    ADD,
    MULTIPLY_BASE,
    MULTIPLY_TOTAL;

    companion object {
        fun parse(raw: String): AttributeOperation {
            return when (raw.trim().uppercase()) {
                "ADD" -> ADD
                "MULTIPLY_BASE" -> MULTIPLY_BASE
                "MULTIPLY_TOTAL" -> MULTIPLY_TOTAL
                else -> throw IllegalArgumentException(
                    "Unknown attribute operation '$raw'. Expected ADD, MULTIPLY_BASE, or MULTIPLY_TOTAL."
                )
            }
        }

        fun fromWireName(raw: String): AttributeOperation? = runCatching { parse(raw) }.getOrNull()
    }
}

/**
 * Modifier applied to an [AttributeInstance].
 * Temporary modifiers specify [durationSeconds] and decrement [remainingSeconds] on each tick.
 */
data class AttributeModifier(
    val id: String,
    val value: Float,
    val operation: AttributeOperation,
    val durationSeconds: Float? = null,
    var remainingSeconds: Float = durationSeconds ?: Float.POSITIVE_INFINITY
) {
    val isTemporary: Boolean
        get() = durationSeconds != null

    init {
        require(id.isNotBlank()) { "Attribute modifier id must not be blank" }
        require(value.isFinite()) { "Attribute modifier '$id' value must be finite (got $value)" }
        if (durationSeconds != null) {
            require(durationSeconds.isFinite() && durationSeconds >= 0f) {
                "Attribute modifier '$id' durationSeconds must be finite and >= 0 (got $durationSeconds)"
            }
            require(remainingSeconds.isFinite()) {
                "Attribute modifier '$id' remainingSeconds must be finite (got $remainingSeconds)"
            }
        }
    }
}
