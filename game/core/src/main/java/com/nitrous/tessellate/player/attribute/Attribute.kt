package com.nitrous.tessellate.player.attribute

import com.nitrous.tessellate.registry.Identifier

/**
 * Immutable definition of a numeric gameplay attribute loaded from `content/attributes/`.
 */
data class Attribute(
    val key: String,
    val defaultValue: Float,
    val minValue: Float,
    val maxValue: Float
) {
    val identifier: Identifier = Identifier.parse(key)
    val canonicalKey: String = identifier.toCanonicalString()
    val normalizedKey: String = identifier.normalizedString

    init {
        require(key.isNotBlank()) { "Attribute key must not be blank" }
        require(defaultValue.isFinite()) { "Attribute '$key' defaultValue must be finite (got $defaultValue)" }
        require(minValue.isFinite()) { "Attribute '$key' minValue must be finite (got $minValue)" }
        require(maxValue.isFinite()) { "Attribute '$key' maxValue must be finite (got $maxValue)" }
        require(minValue <= maxValue) { "Attribute '$key' minValue ($minValue) > maxValue ($maxValue)" }
        require(defaultValue in minValue..maxValue) {
            "Attribute '$key' defaultValue ($defaultValue) outside [$minValue, $maxValue]"
        }
    }
}
