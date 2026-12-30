package com.nitrous.tessellate.registry

import com.nitrous.tessellate.karmi.JsonAdapter
import com.nitrous.tessellate.karmi.Moshi
import com.nitrous.tessellate.karmi.Types
import java.io.File
import java.util.Locale

/**
 * Result of scanning and validating `luadynamiccontent` JSON files at bootstrap (C-7).
 */
data class DynamicContentLoadResult(
    val attributes: List<AttributeDefinitionJson> = emptyList(),
    val materials: List<ToolMaterialDefinitionJson> = emptyList(),
    val blocks: List<BlockDefinitionJson> = emptyList(),
    val items: List<ItemDefinitionJson> = emptyList(),
    val recipes: List<RecipeDefinitionJson> = emptyList(),
    val commands: List<CommandDefinitionJson> = emptyList(),
    val worldGenPasses: List<WorldGenPassDefinitionJson> = emptyList(),
    val structoids: List<StructoidDefinitionJson> = emptyList(),
    val validSources: List<Pair<String, String>> = emptyList(),
    val quarantinedFiles: List<String> = emptyList()
)

/**
 * Loads, schema-validates, ownership-checks, and deduplicates Lua-registered content JSON files
 * from `filesDir/content/luadynamiccontent/`.
 *
 * Per TDD-031 C-7, any file introducing a duplicate ID, violating `<modId>_<hash>.json` namespace
 * ownership, or failing schema validation is quarantined (renamed to `.corrupt`) and logged rather
 * than crashing startup.
 */
object DynamicContentLoader {

    const val DYNAMIC_CONTENT_DIR_NAME = "luadynamiccontent"
    private val MOD_HASH_FILENAME_REGEX = Regex("^(.+)_([0-9a-fA-F]{6,64})\\.json$", RegexOption.IGNORE_CASE)

    private val moshi: Moshi = Moshi.Builder().build()
    private val mapType = Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
    private val mapAdapter: JsonAdapter<Map<String, Any?>> = moshi.adapter(mapType)

    private val attributeAdapter = moshi.adapter(AttributeDefinitionJson::class.java)
    private val materialAdapter = moshi.adapter(ToolMaterialDefinitionJson::class.java)
    private val blockAdapter = moshi.adapter(BlockDefinitionJson::class.java)
    private val itemAdapter = moshi.adapter(ItemDefinitionJson::class.java)
    private val recipeAdapter = moshi.adapter(RecipeDefinitionJson::class.java)
    private val commandAdapter = moshi.adapter(CommandDefinitionJson::class.java)
    private val passAdapter = moshi.adapter(WorldGenPassDefinitionJson::class.java)
    private val structoidAdapter = moshi.adapter(StructoidDefinitionJson::class.java)

    enum class ContentKind {
        ATTRIBUTE,
        MATERIAL,
        BLOCK,
        ITEM,
        RECIPE,
        COMMAND,
        WORLDGEN_PASS,
        STRUCTOID
    }

    fun getDynamicContentDir(assetSource: ContentAssetSource?): File? {
        val userModDir = assetSource?.getUserModContentDir() ?: return null
        return File(userModDir, DYNAMIC_CONTENT_DIR_NAME)
    }

    fun listDynamicJsonFiles(assetSource: ContentAssetSource?): List<File> {
        val dir = getDynamicContentDir(assetSource) ?: return emptyList()
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f ->
            f.isFile && f.name.endsWith(".json", ignoreCase = true)
        }?.sortedBy { it.name }.orEmpty()
    }

    fun detectContentKind(rawMap: Map<String, Any?>): ContentKind? {
        val explicitType = (rawMap["type"] as? String)?.trim()?.lowercase(Locale.ROOT)
        if (!explicitType.isNullOrEmpty()) {
            return when (explicitType) {
                "attribute", "attributes" -> ContentKind.ATTRIBUTE
                "material", "materials", "tool_material" -> ContentKind.MATERIAL
                "block", "blocks" -> ContentKind.BLOCK
                "item", "items" -> ContentKind.ITEM
                "recipe", "recipes" -> ContentKind.RECIPE
                "command", "commands" -> ContentKind.COMMAND
                "worldgen_pass", "worldgen/pass", "pass", "passes" -> ContentKind.WORLDGEN_PASS
                "structoid", "structoids" -> ContentKind.STRUCTOID
                else -> null
            }
        }

        return when {
            rawMap.containsKey("hsl_shift") -> ContentKind.MATERIAL
            rawMap.containsKey("ingredients") && rawMap.containsKey("result") -> ContentKind.RECIPE
            rawMap.containsKey("size_chunks") -> ContentKind.STRUCTOID
            rawMap.containsKey("operation") -> ContentKind.WORLDGEN_PASS
            rawMap.containsKey("min") || rawMap.containsKey("max") ||
                rawMap.containsKey("min_value") || rawMap.containsKey("max_value") -> ContentKind.ATTRIBUTE
            rawMap.containsKey("item_type") || rawMap.containsKey("block_id") ||
                rawMap.containsKey("tool_type") || rawMap.containsKey("max_stack_size") -> ContentKind.ITEM
            rawMap.containsKey("textures") || rawMap.containsKey("hardness") ||
                rawMap.containsKey("required_power") || rawMap.containsKey("is_opaque") -> ContentKind.BLOCK
            rawMap.containsKey("name") && !rawMap.containsKey("id") && !rawMap.containsKey("key") -> ContentKind.COMMAND
            else -> null
        }
    }

    fun extractExpectedModId(fileName: String): String? {
        val match = MOD_HASH_FILENAME_REGEX.matchEntire(fileName) ?: return null
        return match.groupValues[1].takeIf { it.isNotBlank() }
    }

    fun validateSingleJsonObject(
        rawJson: String,
        expectedNamespace: String? = null
    ): Pair<ContentKind, Identifier?> {
        val rawMap = try {
            mapAdapter.fromJson(rawJson)
        } catch (e: Exception) {
            throw ContentLoadException("Invalid JSON object: ${e.message}", e)
        } ?: throw ContentLoadException("JSON payload parsed to null")

        val kind = detectContentKind(rawMap)
            ?: throw ContentLoadException("Unable to determine dynamic content type (specify 'type' field)")

        val identifier: Identifier? = when (kind) {
            ContentKind.ATTRIBUTE -> {
                val def = attributeAdapter.fromJson(rawJson)
                    ?: throw ContentLoadException("Attribute definition parsed to null")
                val id = Identifier.parse(def.resolveId())
                val defVal = def.resolveDefault()
                    ?: throw ContentLoadException("Attribute '${id}' must define 'default'")
                val minVal = def.resolveMin()
                    ?: throw ContentLoadException("Attribute '${id}' must define 'min'")
                val maxVal = def.resolveMax()
                    ?: throw ContentLoadException("Attribute '${id}' must define 'max'")
                if (!defVal.isFinite() || !minVal.isFinite() || !maxVal.isFinite()) {
                    throw ContentLoadException("Attribute '${id}' numeric bounds/default must be finite")
                }
                if (minVal > maxVal || defVal !in minVal..maxVal) {
                    throw ContentLoadException("Attribute '${id}' default ($defVal) must fall within [$minVal, $maxVal]")
                }
                id
            }
            ContentKind.MATERIAL -> {
                val def = materialAdapter.fromJson(rawJson)
                    ?: throw ContentLoadException("Material definition parsed to null")
                val id = Identifier.parse(def.id)
                if (def.hslShift.size != 3) {
                    throw ContentLoadException("Material '${def.id}' hsl_shift must contain 3 integers")
                }
                if (!def.miningPower.isFinite() || def.miningPower < 0f || !def.miningSpeed.isFinite() || def.miningSpeed <= 0f || def.durability <= 0) {
                    throw ContentLoadException("Material '${def.id}' has invalid stats")
                }
                id
            }
            ContentKind.BLOCK -> {
                val def = blockAdapter.fromJson(rawJson)
                    ?: throw ContentLoadException("Block definition parsed to null")
                Identifier.parse(def.id)
            }
            ContentKind.ITEM -> {
                val def = itemAdapter.fromJson(rawJson)
                    ?: throw ContentLoadException("Item definition parsed to null")
                Identifier.parse(def.id)
            }
            ContentKind.RECIPE -> {
                val def = recipeAdapter.fromJson(rawJson)
                    ?: throw ContentLoadException("Recipe definition parsed to null")
                val id = Identifier.parse(def.id)
                if (def.ingredients.isEmpty()) {
                    throw ContentLoadException("Recipe '${def.id}' must declare at least one ingredient")
                }
                id
            }
            ContentKind.COMMAND -> {
                val def = commandAdapter.fromJson(rawJson)
                    ?: throw ContentLoadException("Command definition parsed to null")
                if (def.name.isBlank()) {
                    throw ContentLoadException("Command name must not be blank")
                }
                null
            }
            ContentKind.WORLDGEN_PASS -> {
                val def = passAdapter.fromJson(rawJson)
                    ?: throw ContentLoadException("Worldgen pass definition parsed to null")
                Identifier.parse(def.id)
            }
            ContentKind.STRUCTOID -> {
                val def = structoidAdapter.fromJson(rawJson)
                    ?: throw ContentLoadException("Structoid definition parsed to null")
                Identifier.parse(def.id)
            }
        }

        if (expectedNamespace != null && identifier != null) {
            if (!identifier.normalizedNamespace.equals(expectedNamespace.trim(), ignoreCase = true)) {
                throw ContentLoadException(
                    "Namespace ownership violation: mod '$expectedNamespace' cannot register '${identifier.toCanonicalString()}'"
                )
            }
        }

        return kind to identifier
    }

    fun loadAndValidate(
        assetSource: ContentAssetSource?,
        existingAttributeIds: Set<String>,
        existingMaterialIds: Set<String>,
        existingBlockIds: Set<String>,
        existingItemIds: Set<String>,
        existingRecipeIds: Set<String>,
        existingCommandNames: Set<String>,
        existingPassIds: Set<String>,
        existingStructoidIds: Set<String>
    ): DynamicContentLoadResult {
        val files = listDynamicJsonFiles(assetSource)
        if (files.isEmpty()) return DynamicContentLoadResult()

        val seenAttr = HashSet(existingAttributeIds)
        val seenMat = HashSet(existingMaterialIds)
        val seenBlock = HashSet(existingBlockIds)
        val seenItem = HashSet(existingItemIds)
        val seenRecipe = HashSet(existingRecipeIds)
        val seenCmd = HashSet(existingCommandNames)
        val seenPass = HashSet(existingPassIds)
        val seenStructoid = HashSet(existingStructoidIds)

        val attrs = mutableListOf<AttributeDefinitionJson>()
        val mats = mutableListOf<ToolMaterialDefinitionJson>()
        val blocks = mutableListOf<BlockDefinitionJson>()
        val items = mutableListOf<ItemDefinitionJson>()
        val recipes = mutableListOf<RecipeDefinitionJson>()
        val cmds = mutableListOf<CommandDefinitionJson>()
        val passes = mutableListOf<WorldGenPassDefinitionJson>()
        val structoids = mutableListOf<StructoidDefinitionJson>()
        val validSources = mutableListOf<Pair<String, String>>()
        val quarantined = mutableListOf<String>()

        for (file in files) {
            val rawJson = try {
                file.readText(Charsets.UTF_8)
            } catch (e: Exception) {
                quarantineFile(file, "Failed to read file: ${e.message}", quarantined)
                continue
            }

            try {
                val expectedModNs = extractExpectedModId(file.name)
                val (kind, parsedId) = validateSingleJsonObject(rawJson, expectedNamespace = expectedModNs)
                when (kind) {
                    ContentKind.ATTRIBUTE -> {
                        val norm = parsedId!!.normalizedString
                        if (!seenAttr.add(norm)) {
                            quarantineFile(file, "Duplicate attribute ID '${parsedId.toCanonicalString()}'", quarantined)
                            continue
                        }
                        attrs.add(attributeAdapter.fromJson(rawJson)!!)
                    }
                    ContentKind.MATERIAL -> {
                        val norm = parsedId!!.normalizedString
                        if (!seenMat.add(norm)) {
                            quarantineFile(file, "Duplicate material ID '${parsedId.toCanonicalString()}'", quarantined)
                            continue
                        }
                        mats.add(materialAdapter.fromJson(rawJson)!!)
                    }
                    ContentKind.BLOCK -> {
                        val norm = parsedId!!.normalizedString
                        if (!seenBlock.add(norm)) {
                            quarantineFile(file, "Duplicate block ID '${parsedId.toCanonicalString()}'", quarantined)
                            continue
                        }
                        blocks.add(blockAdapter.fromJson(rawJson)!!)
                    }
                    ContentKind.ITEM -> {
                        val norm = parsedId!!.normalizedString
                        if (!seenItem.add(norm)) {
                            quarantineFile(file, "Duplicate item ID '${parsedId.toCanonicalString()}'", quarantined)
                            continue
                        }
                        items.add(itemAdapter.fromJson(rawJson)!!)
                    }
                    ContentKind.RECIPE -> {
                        val norm = parsedId!!.normalizedString
                        if (!seenRecipe.add(norm)) {
                            quarantineFile(file, "Duplicate recipe ID '${parsedId.toCanonicalString()}'", quarantined)
                            continue
                        }
                        recipes.add(recipeAdapter.fromJson(rawJson)!!)
                    }
                    ContentKind.COMMAND -> {
                        val def = commandAdapter.fromJson(rawJson)!!
                        val norm = def.name.trim().lowercase(Locale.ROOT)
                        if (!seenCmd.add(norm)) {
                            quarantineFile(file, "Duplicate command '${def.name}'", quarantined)
                            continue
                        }
                        cmds.add(def)
                    }
                    ContentKind.WORLDGEN_PASS -> {
                        val norm = parsedId!!.normalizedString
                        if (!seenPass.add(norm)) {
                            quarantineFile(file, "Duplicate worldgen pass ID '${parsedId.toCanonicalString()}'", quarantined)
                            continue
                        }
                        passes.add(passAdapter.fromJson(rawJson)!!)
                    }
                    ContentKind.STRUCTOID -> {
                        val norm = parsedId!!.normalizedString
                        if (!seenStructoid.add(norm)) {
                            quarantineFile(file, "Duplicate structoid ID '${parsedId.toCanonicalString()}'", quarantined)
                            continue
                        }
                        structoids.add(structoidAdapter.fromJson(rawJson)!!)
                    }
                }
                validSources.add(file.path to rawJson)
            } catch (e: Exception) {
                quarantineFile(file, e.message ?: e::class.java.simpleName, quarantined)
            }
        }

        return DynamicContentLoadResult(
            attributes = attrs,
            materials = mats,
            blocks = blocks,
            items = items,
            recipes = recipes,
            commands = cmds,
            worldGenPasses = passes,
            structoids = structoids,
            validSources = validSources,
            quarantinedFiles = quarantined
        )
    }

    private fun quarantineFile(file: File, reason: String, quarantinedOut: MutableList<String>) {
        System.err.println("[RegistryBootstrap] Quarantining dynamic content '${file.name}': $reason")
        val target = File(file.parentFile, "${file.name}.corrupt")
        if (target.exists()) {
            target.delete()
        }
        val renamed = file.renameTo(target)
        if (!renamed && file.exists()) {
            try {
                target.writeBytes(file.readBytes())
                file.delete()
            } catch (e: Exception) {
                System.err.println("[RegistryBootstrap] Failed to quarantine '${file.name}': ${e.message}")
            }
        }
        quarantinedOut.add(target.absolutePath)
    }
}
