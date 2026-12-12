package com.nitrous.tessellate.item

import com.nitrous.tessellate.registry.Identifier

/**
 * Data-driven tool tier/material configuration loaded from `assets/content/materials/`.
 *
 * Defines tint shift (`hsl_shift`), harvesting tier (`mining_power`), speed multiplier (`mining_speed`),
 * and base item durability (`durability`).
 */
data class ToolMaterial(
    val identifier: Identifier,
    val hslShift: List<Int>,
    val miningPower: Float,
    val miningSpeed: Float,
    val durability: Int
) {
    /** Canonical serialized string representation (e.g. "Tessellate:copper"). */
    val stringId: String
        get() = identifier.toCanonicalString()

    val hueShift: Int
        get() = hslShift.getOrElse(0) { 0 }

    val saturationShift: Int
        get() = hslShift.getOrElse(1) { 0 }

    val lightnessShift: Int
        get() = hslShift.getOrElse(2) { 0 }
}
