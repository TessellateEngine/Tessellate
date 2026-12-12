package com.nitrous.tessellate.item

import com.nitrous.tessellate.registry.ContentRegistry
import com.nitrous.tessellate.registry.IContentRegistry
import com.nitrous.tessellate.registry.Identifier
import com.nitrous.tessellate.registry.Namespaces
import com.nitrous.tessellate.registry.RegistryBootstrap
import com.nitrous.tessellate.registry.RegistryException

/**
 * Centralized data-driven registry for [ToolMaterial] tiers loaded from JSON definitions
 * under `assets/content/materials/` via [RegistryBootstrap].
 */
object ToolMaterialRegistry {

    private val registry: ContentRegistry<ToolMaterial> = ContentRegistry(
        registryId = Identifier.of(Namespaces.TESSELLATE, "materials")
    )

    val isFrozen: Boolean
        get() = registry.isFrozen

    // --- Dynamic compatibility accessors resolved from JSON-loaded materials ---
    val WOOD: ToolMaterial get() = getRequired("Tessellate:wood")
    val STONE: ToolMaterial get() = getRequired("Tessellate:stone")
    val COPPER: ToolMaterial get() = getRequired("Tessellate:copper")
    val IRON: ToolMaterial get() = getRequired("Tessellate:iron")
    val GOLD: ToolMaterial get() = getRequired("Tessellate:gold")
    val DIAMOND: ToolMaterial get() = getRequired("Tessellate:diamond")
    val TUNGSTEN: ToolMaterial get() = getRequired("Tessellate:tungsten")

    internal fun clearForBootstrap() {
        registry.clearForBootstrap()
    }

    internal fun freeze() {
        registry.freeze()
    }

    /**
     * Registers a [ToolMaterial] prior to startup registry freeze.
     */
    fun register(material: ToolMaterial): ToolMaterial {
        return registry.register(material.identifier, material)
    }

    /**
     * Retrieves a material by its namespaced [Identifier] (case-insensitive).
     */
    fun get(identifier: Identifier): ToolMaterial? {
        RegistryBootstrap.ensureInitialized()
        return registry.get(identifier)
    }

    /**
     * Retrieves a material by its raw string identifier (case-insensitive).
     */
    fun get(rawIdentifier: String): ToolMaterial? {
        RegistryBootstrap.ensureInitialized()
        return registry.get(rawIdentifier)
    }

    fun contains(identifier: Identifier): Boolean {
        RegistryBootstrap.ensureInitialized()
        return registry.contains(identifier)
    }

    fun contains(rawIdentifier: String): Boolean {
        RegistryBootstrap.ensureInitialized()
        return registry.contains(rawIdentifier)
    }

    fun getAllMaterials(): List<ToolMaterial> {
        RegistryBootstrap.ensureInitialized()
        return registry.getRegisteredEntries().values.toList()
    }

    val size: Int
        get() {
            RegistryBootstrap.ensureInitialized()
            return registry.size
        }

    val internalRegistry: IContentRegistry<ToolMaterial>
        get() {
            RegistryBootstrap.ensureInitialized()
            return registry
        }

    private fun getRequired(rawIdentifier: String): ToolMaterial {
        RegistryBootstrap.ensureInitialized()
        return registry.get(rawIdentifier)
            ?: throw RegistryException("Required tool material '$rawIdentifier' is missing from ToolMaterialRegistry")
    }
}
