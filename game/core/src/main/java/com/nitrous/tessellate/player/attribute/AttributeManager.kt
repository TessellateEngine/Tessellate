package com.nitrous.tessellate.player.attribute

import com.nitrous.tessellate.registry.Identifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Full attribute descriptor returned by `player.getAttributeInfo(key)` (TDD-035.7a §2.2).
 */
data class AttributeInfo(
    val key: String,
    val base: Float,
    val finalValue: Float,
    val modifiers: List<AttributeModifier>,
    val min: Float,
    val max: Float
)

/**
 * Owns all [AttributeInstance] entries for a [com.nitrous.tessellate.player.Player].
 */
class AttributeManager(
    initialAttributes: List<Attribute>? = null,
    deferRegistryLoad: Boolean = false
) {
    private val instances = ConcurrentHashMap<String, AttributeInstance>()
    private val explicitSetMode: Boolean = initialAttributes != null
    private val changeListeners = CopyOnWriteArrayList<(key: String, oldFinal: Float, newFinal: Float) -> Unit>()
    private val changeListenerCount = AtomicInteger(0)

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
        val inst = resolveInstance(key)
        val oldVal = inst.getValue()
        inst.setBaseValue(value)
        val newVal = inst.getValue()
        if (oldVal != newVal) {
            notifyChanged(inst.attribute.canonicalKey, oldVal, newVal)
        }
    }

    fun getFinalValue(key: String): Float = resolveInstance(key).getValue()

    fun getAttributeInfo(key: String): AttributeInfo {
        val inst = resolveInstance(key)
        return AttributeInfo(
            key = inst.attribute.canonicalKey,
            base = inst.getBaseValue(),
            finalValue = inst.getValue(),
            modifiers = inst.getModifiers(),
            min = inst.attribute.minValue,
            max = inst.attribute.maxValue
        )
    }

    fun addChangeListener(listener: (key: String, oldFinal: Float, newFinal: Float) -> Unit): Boolean {
        if (changeListenerCount.get() >= MAX_CHANGE_LISTENERS) return false
        changeListeners.add(listener)
        changeListenerCount.incrementAndGet()
        return true
    }

    fun removeChangeListener(listener: (key: String, oldFinal: Float, newFinal: Float) -> Unit) {
        if (changeListeners.remove(listener)) {
            changeListenerCount.decrementAndGet()
        }
    }

    private fun notifyChanged(key: String, oldFinal: Float, newFinal: Float) {
        if (changeListenerCount.get() == 0) return
        for (l in changeListeners) {
            try {
                l(key, oldFinal, newFinal)
            } catch (_: Throwable) {
            }
        }
    }

    fun addModifier(key: String, modifier: AttributeModifier) {
        val inst = resolveInstance(key)
        val oldVal = inst.getValue()
        inst.addModifier(modifier)
        val newVal = inst.getValue()
        if (oldVal != newVal) {
            notifyChanged(inst.attribute.canonicalKey, oldVal, newVal)
        }
    }

    fun removeModifier(key: String, modifierId: String): Boolean {
        val inst = resolveInstance(key)
        val oldVal = inst.getValue()
        val removed = inst.removeModifier(modifierId)
        if (removed) {
            val newVal = inst.getValue()
            if (oldVal != newVal) {
                notifyChanged(inst.attribute.canonicalKey, oldVal, newVal)
            }
        }
        return removed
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

    companion object {
        const val MAX_CHANGE_LISTENERS = 64
    }
}
