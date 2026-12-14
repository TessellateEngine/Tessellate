package com.nitrous.tessellate.player.attribute

import com.nitrous.tessellate.registry.ContentRegistry
import com.nitrous.tessellate.registry.Identifier
import com.nitrous.tessellate.registry.Namespaces
import com.nitrous.tessellate.registry.RegistryBootstrap
import com.nitrous.tessellate.registry.RegistryException

/**
 * Centralized data-driven registry for [Attribute] definitions loaded from JSON
 * under `assets/content/attributes/` via [RegistryBootstrap].
 */
object AttributeRegistry {

    const val MINING_SPEED = "Tessellate:mining_speed"
    const val MINING_POWER = "Tessellate:mining_power"
    const val WALK_SPEED = "Tessellate:walk_speed"
    const val JUMP_POWER = "Tessellate:jump_power"
    const val REACH_DISTANCE = "Tessellate:reach_distance"
    const val HEALTH = "Tessellate:health"
    const val ARMOR = "Tessellate:armor"

    private val registry: ContentRegistry<Attribute> = ContentRegistry(
        registryId = Identifier.of(Namespaces.TESSELLATE, "attributes")
    )

    val isFrozen: Boolean
        get() = registry.isFrozen

    internal fun clearForBootstrap() {
        registry.clearForBootstrap()
    }

    internal fun freeze() {
        registry.freeze()
    }

    /**
     * Registers an [Attribute] definition prior to startup registry freeze.
     */
    fun register(attribute: Attribute): Attribute {
        return registry.register(attribute.identifier, attribute)
    }

    fun get(identifier: Identifier): Attribute? {
        RegistryBootstrap.ensureInitialized()
        return registry.get(identifier)
    }

    fun get(rawIdentifier: String): Attribute? {
        RegistryBootstrap.ensureInitialized()
        return registry.get(rawIdentifier)
    }

    fun getRequired(rawIdentifier: String): Attribute {
        return get(rawIdentifier)
            ?: throw RegistryException("Unknown attribute '$rawIdentifier'")
    }

    fun contains(rawIdentifier: String): Boolean {
        RegistryBootstrap.ensureInitialized()
        return registry.contains(rawIdentifier)
    }

    fun getAllAttributes(): List<Attribute> {
        RegistryBootstrap.ensureInitialized()
        return registry.getRegisteredEntries().values.toList()
    }

    val size: Int
        get() {
            RegistryBootstrap.ensureInitialized()
            return registry.size
        }

    val internalRegistry: ContentRegistry<Attribute>
        get() {
            RegistryBootstrap.ensureInitialized()
            return registry
        }
}
