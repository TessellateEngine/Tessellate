package com.nitrous.tessellate.player.attribute

import org.luaj.vm2.LuaError

/**
 * Per-player instance of a single [Attribute] tracking its persisted [baseValue] and active modifiers.
 *
 * Implements TDD-031 C-4 (numerical safety on every intermediate + clamping) and
 * C-5 (atomic modifier expiry under large delta times).
 */
class AttributeInstance(
    val attribute: Attribute,
    initialBaseValue: Float = attribute.defaultValue
) {
    private val lock = Any()

    @Volatile
    private var baseValue: Float = initialBaseValue

    private val modifiers = LinkedHashMap<String, AttributeModifier>()

    init {
        require(initialBaseValue.isFinite()) {
            "Attribute '${attribute.canonicalKey}' initialBaseValue must be finite (got $initialBaseValue)"
        }
        baseValue = initialBaseValue.coerceIn(attribute.minValue, attribute.maxValue)
    }

    fun getBaseValue(): Float = synchronized(lock) { baseValue }

    fun setBaseValue(value: Float) {
        if (!value.isFinite()) {
            throw IllegalArgumentException(
                "Attribute '${attribute.canonicalKey}' base value must be finite (got $value)"
            )
        }
        synchronized(lock) {
            baseValue = value.coerceIn(attribute.minValue, attribute.maxValue)
        }
    }

    fun resetToDefault() {
        synchronized(lock) {
            baseValue = attribute.defaultValue
            modifiers.clear()
        }
    }

    fun addModifier(modifier: AttributeModifier) {
        if (!modifier.value.isFinite()) {
            throw IllegalArgumentException(
                "Attribute modifier '${modifier.id}' value must be finite (got ${modifier.value})"
            )
        }
        synchronized(lock) {
            modifiers[modifier.id] = modifier.copy()
        }
    }

    fun removeModifier(modifierId: String): Boolean {
        synchronized(lock) {
            return modifiers.remove(modifierId) != null
        }
    }

    fun clearModifiers() {
        synchronized(lock) {
            modifiers.clear()
        }
    }

    fun getModifiers(): List<AttributeModifier> {
        synchronized(lock) {
            return modifiers.values.map { it.copy() }
        }
    }

    /**
     * Decrements remaining time on all temporary modifiers by [deltaTime],
     * atomically removing all expired modifiers (`remainingSeconds <= 0f`).
     */
    fun tick(deltaTime: Float) {
        if (!deltaTime.isFinite() || deltaTime <= 0f) return
        synchronized(lock) {
            if (modifiers.isEmpty()) return
            val iterator = modifiers.entries.iterator()
            while (iterator.hasNext()) {
                val mod = iterator.next().value
                if (mod.isTemporary) {
                    mod.remainingSeconds -= deltaTime
                    if (!mod.remainingSeconds.isFinite() || mod.remainingSeconds <= 0f) {
                        iterator.remove()
                    }
                }
            }
        }
    }

    /**
     * Computes:
     * `final = (base + sum(ADD)) * (1 + sum(MULTIPLY_BASE)) * product(1 + MULTIPLY_TOTAL)`
     * validating `.isFinite()` on every intermediate before clamping to `[minValue, maxValue]`.
     */
    fun getValue(): Float {
        synchronized(lock) {
            var addSum = 0.0f
            var mulBaseSum = 0.0f
            var hasMulTotals = false
            for (mod in modifiers.values) {
                if (!mod.value.isFinite()) {
                    throw LuaError("Attribute calculation produced non-finite value.")
                }
                when (mod.operation) {
                    AttributeOperation.ADD -> {
                        addSum += mod.value
                        if (!addSum.isFinite()) {
                            throw LuaError("Attribute calculation produced non-finite value.")
                        }
                    }
                    AttributeOperation.MULTIPLY_BASE -> {
                        mulBaseSum += mod.value
                        if (!mulBaseSum.isFinite()) {
                            throw LuaError("Attribute calculation produced non-finite value.")
                        }
                    }
                    AttributeOperation.MULTIPLY_TOTAL -> {
                        hasMulTotals = true
                    }
                }
            }

            val basePlusAdd = baseValue + addSum
            if (!basePlusAdd.isFinite()) {
                throw LuaError("Attribute calculation produced non-finite value.")
            }

            val baseMultiplier = 1.0f + mulBaseSum
            if (!baseMultiplier.isFinite()) {
                throw LuaError("Attribute calculation produced non-finite value.")
            }

            var rawFinal = basePlusAdd * baseMultiplier
            if (!rawFinal.isFinite()) {
                throw LuaError("Attribute calculation produced non-finite value.")
            }

            if (hasMulTotals) {
                for (mod in modifiers.values) {
                    if (mod.operation == AttributeOperation.MULTIPLY_TOTAL) {
                        val factor = 1.0f + mod.value
                        if (!factor.isFinite()) {
                            throw LuaError("Attribute calculation produced non-finite value.")
                        }
                        rawFinal *= factor
                        if (!rawFinal.isFinite()) {
                            throw LuaError("Attribute calculation produced non-finite value.")
                        }
                    }
                }
            }

            val clamped = rawFinal.coerceIn(attribute.minValue, attribute.maxValue)
            if (!clamped.isFinite()) {
                throw LuaError("Attribute calculation produced non-finite value.")
            }
            return clamped
        }
    }
}
