package com.nitrous.tessellate.player.attribute

import com.nitrous.tessellate.registry.Identifier
import java.util.concurrent.ConcurrentHashMap

/**
 * Owns all [AttributeInstance] entries for a [com.nitrous.tessellate.player.Player].
 */
class AttributeManager(
    initialAttributes: List<Attribute>? = null,
    deferRegistryLoad: Boolean = false
) {
    private val instances = ConcurrentHashMap<String, AttributeInstance>()
    private val explicitSetMode: Boolean = initialAttributes != null

    init {
        if (initialAttributes != null) {
            for (def in initialAttributes) {
                instances[def.normalizedKey] = AttributeInstance(def)
            }
        } else if (!deferRegistryLoad) {
            syncFromRegistry()
        }
    }

    fun syncFromRegistry() {
        if (explicitSetMode) return
        for (def in AttributeRegistry.getAllAttributes()) {
            instances.putIfAbsent(def.normalizedKey, AttributeInstance(def))
        }
    }

    private fun resolveInstance(key: String): AttributeInstance {
        val parsed = Identifier.parseOrNull(key)
            ?: throw IllegalArgumentException("Unknown attribute '$key'")
        instances[parsed.normalizedString]?.let { return it }

        if (!explicitSetMode) {
            val registered = AttributeRegistry.get(parsed)
            if (registered != null) {
                return instances.computeIfAbsent(registered.normalizedKey) { AttributeInstance(registered) }
            }
        }
        throw IllegalArgumentException("Unknown attribute '$key'")
    }

    fun hasAttribute(key: String): Boolean {
        val parsed = Identifier.parseOrNull(key) ?: return false
        if (instances.containsKey(parsed.normalizedString)) return true
        return !explicitSetMode && AttributeRegistry.contains(parsed.normalizedString)
    }

    fun getInstance(key: String): AttributeInstance = resolveInstance(key)

    fun getBaseValue(key: String): Float = resolveInstance(key).getBaseValue()

    fun setBaseValue(key: String, value: Float) {
        resolveInstance(key).setBaseValue(value)
    }

    fun getFinalValue(key: String): Float = resolveInstance(key).getValue()

    fun addModifier(key: String, modifier: AttributeModifier) {
        resolveInstance(key).addModifier(modifier)
    }

    fun removeModifier(key: String, modifierId: String): Boolean {
        return resolveInstance(key).removeModifier(modifierId)
    }

    fun getModifiers(key: String): List<AttributeModifier> {
        return resolveInstance(key).getModifiers()
    }

    fun tick(deltaTime: Float) {
        if (!deltaTime.isFinite() || deltaTime <= 0f) return
        for (instance in instances.values) {
            instance.tick(deltaTime)
        }
    }

    fun resetToDefaults() {
        if (!explicitSetMode && instances.isEmpty()) {
            syncFromRegistry()
        }
        for (instance in instances.values) {
            instance.resetToDefault()
        }
    }

    /**
     * Exports persisted base values only. Temporary (and active) modifiers are never persisted.
     */
    fun exportBaseValues(): Map<String, Float> {
        val out = LinkedHashMap<String, Float>()
        for (instance in instances.values.sortedBy { it.attribute.canonicalKey }) {
            out[instance.attribute.canonicalKey] = instance.getBaseValue()
        }
        return out
    }

    /**
     * Restores persisted base values and clears any leftover modifiers.
     */
    fun importBaseValues(savedBases: Map<String, Float>) {
        resetToDefaults()
        for ((key, value) in savedBases) {
            if (!value.isFinite()) continue
            val parsed = Identifier.parseOrNull(key) ?: continue
            val instance = instances[parsed.normalizedString]
                ?: if (!explicitSetMode) AttributeRegistry.get(parsed)?.let { def ->
                    instances.computeIfAbsent(def.normalizedKey) { AttributeInstance(def) }
                } else null
            instance?.setBaseValue(value)
        }
    }
}
