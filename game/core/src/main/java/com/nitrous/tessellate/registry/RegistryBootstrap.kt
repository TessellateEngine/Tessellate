package com.nitrous.tessellate.registry

import com.nitrous.tessellate.item.BlockItem
import com.nitrous.tessellate.item.CraftingRecipe
import com.nitrous.tessellate.item.Item
import com.nitrous.tessellate.item.ItemRegistry
import com.nitrous.tessellate.item.ItemType
import com.nitrous.tessellate.item.RecipeIngredient
import com.nitrous.tessellate.item.RecipeRegistry
import com.nitrous.tessellate.item.ToolMaterial
import com.nitrous.tessellate.item.ToolMaterialRegistry
import com.nitrous.tessellate.item.ToolTextures
import com.nitrous.tessellate.player.attribute.Attribute
import com.nitrous.tessellate.player.attribute.AttributeRegistry
import com.nitrous.tessellate.world.BlockRegistry
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.worldgen.DataDrivenWorldGenPass
import com.nitrous.tessellate.worldgen.StructoidDefinition
import com.nitrous.tessellate.worldgen.WorldGenRegistry
import com.nitrous.tessellate.karmi.Moshi
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * Executes the deterministic 5-step data-driven startup pipeline for Tessellate:
 * 1. Initialize registries
 * 2. Load JSON content definitions from `assets/content/` (attributes, materials, blocks, items, recipes, commands, worldgen passes, structoids)
 * 3. Resolve relationships & register vanilla + mod worldgen passes
 * 4. Freeze registries
 * 5. Ready for World initialization
 */
object RegistryBootstrap {

    private enum class State {
        UNINITIALIZED,
        INITIALIZING,
        INITIALIZED
    }

    private const val ASSETS_ATTRIBUTES_DIR = "content/attributes"
    private const val ASSETS_MATERIALS_DIR = "content/materials"
    private const val ASSETS_BLOCKS_DIR = "content/blocks"
    private const val ASSETS_ITEMS_DIR = "content/items"
    private const val ASSETS_RECIPES_DIR = "content/recipes"
    private const val ASSETS_COMMANDS_DIR = "content/commands"
    private const val ASSETS_WORLDGEN_PASSES_DIR = "content/worldgen/passes"
    private const val ASSETS_STRUCTOIDS_DIR = "content/worldgen/structoids"

    private val bootstrapLock = Any()

    @Volatile
    private var state: State = State.UNINITIALIZED

    @Volatile
    private var lastLoadedModSignature: String = ""

    private val moshi: Moshi = Moshi.Builder().build()

    private val attributeAdapter = moshi.adapter(AttributeDefinitionJson::class.java)
    private val materialAdapter = moshi.adapter(ToolMaterialDefinitionJson::class.java)
    private val blockAdapter = moshi.adapter(BlockDefinitionJson::class.java)
    private val itemAdapter = moshi.adapter(ItemDefinitionJson::class.java)
    private val recipeAdapter = moshi.adapter(RecipeDefinitionJson::class.java)
    private val commandAdapter = moshi.adapter(CommandDefinitionJson::class.java)
    private val worldGenPassAdapter = moshi.adapter(WorldGenPassDefinitionJson::class.java)
    private val structoidAdapter = moshi.adapter(StructoidDefinitionJson::class.java)

    @Volatile
    var lastQuarantinedDynamicFiles: List<String> = emptyList()
        private set

    val isInitialized: Boolean
        get() = state == State.INITIALIZED

    @Volatile
    private var defaultAssetSource: ContentAssetSource? = null

    @Volatile
    private var commandDelegate: CommandBootstrapDelegate? = null

    @Volatile
    private var cborCacheDelegate: RegistryCborCacheDelegate? = null

    @Volatile
    var lastBootUsedCborCache: Boolean = false
        private set

    @Volatile
    var lastJsonFilesParsedCount: Int = 0
        private set

    @Volatile
    var lastSourceHash: String = ""
        private set

    @Volatile
    var cborCacheHits: Int = 0
        private set

    @Volatile
    var cborCacheMisses: Int = 0
        private set

    @Volatile
    var lastCborCacheOutcome: String = "NONE"
        private set

    @Volatile
    private var lastActiveSnapshot: RegistryCacheSnapshot? = null

    fun setDefaultAssetSource(assetSource: ContentAssetSource?) {
        defaultAssetSource = assetSource
    }

    fun setCommandDelegate(delegate: CommandBootstrapDelegate?) {
        commandDelegate = delegate
    }

    fun setCborCacheDelegate(delegate: RegistryCborCacheDelegate?) {
        cborCacheDelegate = delegate
    }

    fun freezeCommandDelegate() {
        commandDelegate?.freeze()
    }

    /**
     * Ensures the bootstrap pipeline has run once cleanly.
     * Safe for standalone unit tests or code accessing registries before `TessellateEngine`.
     */
    fun ensureInitialized(assetSource: ContentAssetSource? = defaultAssetSource) {
        if (state != State.UNINITIALIZED) return
        synchronized(bootstrapLock) {
            if (state == State.UNINITIALIZED) {
                initializeInternal(
                    assetSource = assetSource ?: defaultAssetSource,
                    modContentDirs = emptyList(),
                    extraAttributeJsons = emptyList(),
                    extraMaterialJsons = emptyList(),
                    extraBlockJsons = emptyList(),
                    extraItemJsons = emptyList(),
                    extraRecipeJsons = emptyList(),
                    extraCommandJsons = emptyList(),
                    extraWorldGenPassJsons = emptyList(),
                    extraStructoidJsons = emptyList(),
                    preFreezeHook = null,
                    bypassCacheRead = false
                )
            }
        }
    }

    /**
     * Executes the complete startup registration pipeline:
     * 1. Initialize registries
     * 2. Load JSON content definitions (base assets + optional mod directories / extra JSONs)
     * 3. Resolve relationships & wire vanilla + mod recipes + worldgen passes + commands
     * 4. Run optional pre-freeze hook & freeze registries
     */
    fun initialize(
        assetSource: ContentAssetSource? = defaultAssetSource,
        modContentDirs: List<File> = emptyList(),
        extraAttributeJsons: List<String> = emptyList(),
        extraMaterialJsons: List<String> = emptyList(),
        extraBlockJsons: List<String> = emptyList(),
        extraItemJsons: List<String> = emptyList(),
        extraRecipeJsons: List<String> = emptyList(),
        extraCommandJsons: List<String> = emptyList(),
        extraWorldGenPassJsons: List<String> = emptyList(),
        extraStructoidJsons: List<String> = emptyList(),
        forceReinitialize: Boolean = false,
        preFreezeHook: (() -> Unit)? = null
    ) {
        synchronized(bootstrapLock) {
            val effectiveSource = assetSource ?: defaultAssetSource
            if (assetSource != null) {
                defaultAssetSource = assetSource
            }
            val contextModSignature = computeModSignature(effectiveSource)
            val modsChanged = effectiveSource != null && contextModSignature != lastLoadedModSignature
            val cacheMissing = cborCacheDelegate != null && (effectiveSource?.getCborCacheFile()?.isFile == false)
            if (state == State.INITIALIZED && !forceReinitialize && !modsChanged && !cacheMissing &&
                modContentDirs.isEmpty() && extraAttributeJsons.isEmpty() &&
                extraMaterialJsons.isEmpty() && extraBlockJsons.isEmpty() &&
                extraItemJsons.isEmpty() && extraRecipeJsons.isEmpty() &&
                extraCommandJsons.isEmpty() && extraWorldGenPassJsons.isEmpty() &&
                extraStructoidJsons.isEmpty() && preFreezeHook == null
            ) {
                return
            }
            initializeInternal(
                assetSource = effectiveSource,
                modContentDirs = modContentDirs,
                extraAttributeJsons = extraAttributeJsons,
                extraMaterialJsons = extraMaterialJsons,
                extraBlockJsons = extraBlockJsons,
                extraItemJsons = extraItemJsons,
                extraRecipeJsons = extraRecipeJsons,
                extraCommandJsons = extraCommandJsons,
                extraWorldGenPassJsons = extraWorldGenPassJsons,
                extraStructoidJsons = extraStructoidJsons,
                preFreezeHook = preFreezeHook,
                bypassCacheRead = false
            )
        }
    }

    /**
     * Clears any existing `data.cbor` cache, parses all JSON content files cleanly, rebuilds and
     * freezes all registries, and writes a fresh atomic `data.cbor` cache.
     */
    fun reloadCborCache(
        assetSource: ContentAssetSource? = defaultAssetSource,
        modContentDirs: List<File> = emptyList()
    ): CborReloadResult {
        synchronized(bootstrapLock) {
            val effectiveSource = assetSource ?: defaultAssetSource
            if (assetSource != null) {
                defaultAssetSource = assetSource
            }
            val cacheFile = effectiveSource?.getCborCacheFile()
                ?: return CborReloadResult(
                    success = false,
                    parsedJsonCount = 0,
                    cacheFilePath = null,
                    sourceHash = null,
                    message = "CBOR cache path unavailable (no asset source configured)"
                )
            val delegate = cborCacheDelegate
                ?: return CborReloadResult(
                    success = false,
                    parsedJsonCount = 0,
                    cacheFilePath = cacheFile.absolutePath,
                    sourceHash = null,
                    message = "CBOR cache encoder unavailable"
                )

            val wasInitialized = (state == State.INITIALIZED)
            val tempFile = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
            if (tempFile.exists()) {
                tempFile.delete()
            }

            return try {
                initializeInternal(
                    assetSource = effectiveSource,
                    modContentDirs = modContentDirs,
                    extraAttributeJsons = emptyList(),
                    extraMaterialJsons = emptyList(),
                    extraBlockJsons = emptyList(),
                    extraItemJsons = emptyList(),
                    extraRecipeJsons = emptyList(),
                    extraCommandJsons = emptyList(),
                    extraWorldGenPassJsons = emptyList(),
                    extraStructoidJsons = emptyList(),
                    preFreezeHook = null,
                    bypassCacheRead = true,
                    preserveExistingOnFailure = wasInitialized
                )
                if (!cacheFile.isFile || cacheFile.length() == 0L) {
                    CborReloadResult(
                        success = false,
                        parsedJsonCount = lastJsonFilesParsedCount,
                        cacheFilePath = cacheFile.absolutePath,
                        sourceHash = lastSourceHash,
                        message = "JSON reloaded (${lastJsonFilesParsedCount} files), but failed to write ${cacheFile.name}"
                    )
                } else {
                    CborReloadResult(
                        success = true,
                        parsedJsonCount = lastJsonFilesParsedCount,
                        cacheFilePath = cacheFile.absolutePath,
                        sourceHash = lastSourceHash,
                        message = "Rebuilt CBOR cache (${lastJsonFilesParsedCount} JSON files -> ${cacheFile.name})"
                    )
                }
            } catch (t: Throwable) {
                CborReloadResult(
                    success = false,
                    parsedJsonCount = 0,
                    cacheFilePath = cacheFile.absolutePath,
                    sourceHash = null,
                    message = "CBOR cache reload failed: ${t.message ?: t::class.java.simpleName}"
                )
            }
        }
    }

    private fun computeModSignature(assetSource: ContentAssetSource?): String {
        val userModDir = assetSource?.getUserModContentDir() ?: return ""
        if (!userModDir.isDirectory) return ""
        val subDirs = listOf(
            "A" to File(userModDir, "attributes"),
            "M" to File(userModDir, "materials"),
            "B" to File(userModDir, "blocks"),
            "I" to File(userModDir, "items"),
            "R" to File(userModDir, "recipes"),
            "C" to File(userModDir, "commands"),
            "P" to File(userModDir, "worldgen/passes"),
            "S" to File(userModDir, "worldgen/structoids"),
            "D" to File(userModDir, DynamicContentLoader.DYNAMIC_CONTENT_DIR_NAME)
        )
        val digest = MessageDigest.getInstance("SHA-256")
        var anyFile = false
        for ((prefix, dir) in subDirs) {
            val files = dir.listFiles { f ->
                f.isFile && f.name.endsWith(".json", ignoreCase = true)
            }?.sortedBy { it.name }.orEmpty()
            for (f in files) {
                anyFile = true
                digest.update(prefix.toByteArray(Charsets.UTF_8))
                digest.update(0)
                digest.update(f.name.toByteArray(Charsets.UTF_8))
                digest.update(0)
                digest.update(f.readBytes())
                digest.update(0)
            }
        }
        if (!anyFile) return ""
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun initializeInternal(
        assetSource: ContentAssetSource?,
        modContentDirs: List<File>,
        extraAttributeJsons: List<String>,
        extraMaterialJsons: List<String>,
        extraBlockJsons: List<String>,
        extraItemJsons: List<String>,
        extraRecipeJsons: List<String>,
        extraCommandJsons: List<String>,
        extraWorldGenPassJsons: List<String>,
        extraStructoidJsons: List<String>,
        preFreezeHook: (() -> Unit)?,
        bypassCacheRead: Boolean,
        preserveExistingOnFailure: Boolean = false
    ) {
        val previousSnapshot = if (preserveExistingOnFailure) lastActiveSnapshot else null
        var clearedActiveRegistries = false
        try {
            // Collect mod directories (user mod content dir if present + caller-supplied dirs)
            val effectiveModDirs = buildList {
                val userModDir = assetSource?.getUserModContentDir()
                if (userModDir != null && userModDir.isDirectory) {
                    add(userModDir)
                }
                addAll(modContentDirs)
            }

            // Gather raw JSON sources (strings only; no JSON parsing yet)
            val attributeSources = collectJsonSources(assetSource, ASSETS_ATTRIBUTES_DIR, effectiveModDirs, "attributes", extraAttributeJsons)
            val materialSources = collectJsonSources(assetSource, ASSETS_MATERIALS_DIR, effectiveModDirs, "materials", extraMaterialJsons)
            val blockSources = collectJsonSources(assetSource, ASSETS_BLOCKS_DIR, effectiveModDirs, "blocks", extraBlockJsons)
            val itemSources = collectJsonSources(assetSource, ASSETS_ITEMS_DIR, effectiveModDirs, "items", extraItemJsons)
            val recipeSources = collectJsonSources(assetSource, ASSETS_RECIPES_DIR, effectiveModDirs, "recipes", extraRecipeJsons)
            val commandSources = collectJsonSources(assetSource, ASSETS_COMMANDS_DIR, effectiveModDirs, "commands", extraCommandJsons)
            val passSources = collectJsonSources(
                assetSource = assetSource,
                assetSubDir = ASSETS_WORLDGEN_PASSES_DIR,
                modContentDirs = effectiveModDirs,
                modSubFolder = "worldgen/passes",
                extraJsons = extraWorldGenPassJsons
            )
            val structoidSources = collectJsonSources(
                assetSource = assetSource,
                assetSubDir = ASSETS_STRUCTOIDS_DIR,
                modContentDirs = effectiveModDirs,
                modSubFolder = "worldgen/structoids",
                extraJsons = extraStructoidJsons
            )
            val dynamicRawSources = DynamicContentLoader.listDynamicJsonFiles(assetSource)
                .map { f -> f.path to f.readText(Charsets.UTF_8) }

            val candidateSourceHash = computeSourceSha256(
                attributeSources = attributeSources,
                materialSources = materialSources,
                blockSources = blockSources,
                itemSources = itemSources,
                recipeSources = recipeSources,
                commandSources = commandSources,
                passSources = passSources,
                structoidSources = structoidSources,
                dynamicSources = dynamicRawSources
            )

            val isCacheEligible = preFreezeHook == null &&
                extraAttributeJsons.isEmpty() &&
                extraMaterialJsons.isEmpty() &&
                extraBlockJsons.isEmpty() &&
                extraItemJsons.isEmpty() &&
                extraRecipeJsons.isEmpty() &&
                extraCommandJsons.isEmpty() &&
                extraWorldGenPassJsons.isEmpty() &&
                extraStructoidJsons.isEmpty()

            val cacheFile = if (isCacheEligible) assetSource?.getCborCacheFile() else null
            val cacheDelegate = cborCacheDelegate

            // Try fast-path CBOR cache load if valid & SHA-256 matches
            if (!bypassCacheRead && cacheFile != null && cacheDelegate != null && cacheFile.isFile) {
                val cachedSnapshot = cacheDelegate.readCache(cacheFile)
                if (cachedSnapshot != null &&
                    cachedSnapshot.version == RegistryCacheSnapshot.CURRENT_VERSION &&
                    cachedSnapshot.sourceHash == candidateSourceHash &&
                    tryRestoreFromCborSnapshot(cachedSnapshot)
                ) {
                    lastQuarantinedDynamicFiles = emptyList()
                    lastBootUsedCborCache = true
                    lastJsonFilesParsedCount = 0
                    lastSourceHash = candidateSourceHash
                    cborCacheHits++
                    lastCborCacheOutcome = "HIT"
                    lastLoadedModSignature = computeModSignature(assetSource)
                    lastActiveSnapshot = cachedSnapshot
                    state = State.INITIALIZED
                    return
                }
            }

            // 1. Parse and validate all JSON content BEFORE mutating active registries
            var parsedCount = 0
            val baseAttributeDefs = attributeSources.map { (name, json) ->
                parsedCount++
                parseJson(name, json, attributeAdapter, "attribute definition")
            }
            val baseMaterialDefs = materialSources.map { (name, json) ->
                parsedCount++
                parseJson(name, json, materialAdapter, "tool material definition")
            }
            if (blockSources.isEmpty()) {
                throw ContentLoadException("No block JSON definitions found under $ASSETS_BLOCKS_DIR")
            }
            val baseBlockDefs = blockSources.map { (name, json) ->
                parsedCount++
                parseJson(name, json, blockAdapter, "block definition")
            }
            if (itemSources.isEmpty()) {
                throw ContentLoadException("No item JSON definitions found under $ASSETS_ITEMS_DIR")
            }
            val baseItemDefs = itemSources.map { (name, json) ->
                parsedCount++
                parseJson(name, json, itemAdapter, "item definition")
            }
            val baseRecipeDefs = recipeSources.map { (name, json) ->
                parsedCount++
                parseJson(name, json, recipeAdapter, "recipe definition")
            }
            val baseCommandDefs = commandSources.map { (name, json) ->
                parsedCount++
                parseJson(name, json, commandAdapter, "command definition")
            }
            val basePassDefs = passSources.map { (name, json) ->
                parsedCount++
                parseJson(name, json, worldGenPassAdapter, "worldgen pass definition")
            }
            val baseStructoidDefs = structoidSources.map { (name, json) ->
                parsedCount++
                parseJson(name, json, structoidAdapter, "structoid definition")
            }

            // Load and validate Lua-registered dynamic content (C-7: duplicates/corrupt quarantined to .corrupt)
            val dynamicResult = DynamicContentLoader.loadAndValidate(
                assetSource = assetSource,
                existingAttributeIds = baseAttributeDefs.mapNotNull { Identifier.parseOrNull(it.resolveId())?.normalizedString }.toSet(),
                existingMaterialIds = baseMaterialDefs.mapNotNull { Identifier.parseOrNull(it.id)?.normalizedString }.toSet(),
                existingBlockIds = baseBlockDefs.mapNotNull { Identifier.parseOrNull(it.id)?.normalizedString }.toSet(),
                existingItemIds = baseItemDefs.mapNotNull { Identifier.parseOrNull(it.id)?.normalizedString }.toSet(),
                existingRecipeIds = baseRecipeDefs.mapNotNull { Identifier.parseOrNull(it.id)?.normalizedString }.toSet(),
                existingCommandNames = baseCommandDefs.map { it.name.trim().lowercase(Locale.ROOT) }.toSet(),
                existingPassIds = basePassDefs.mapNotNull { Identifier.parseOrNull(it.id)?.normalizedString }.toSet(),
                existingStructoidIds = baseStructoidDefs.mapNotNull { Identifier.parseOrNull(it.id)?.normalizedString }.toSet()
            )
            lastQuarantinedDynamicFiles = dynamicResult.quarantinedFiles
            parsedCount += dynamicResult.validSources.size

            val attributeDefs = baseAttributeDefs + dynamicResult.attributes
            val materialDefs = baseMaterialDefs + dynamicResult.materials
            val blockDefs = baseBlockDefs + dynamicResult.blocks
            val itemDefs = baseItemDefs + dynamicResult.items
            val recipeDefs = baseRecipeDefs + dynamicResult.recipes
            val commandDefs = baseCommandDefs + dynamicResult.commands
            val passDefs = basePassDefs + dynamicResult.worldGenPasses
            val structoidDefs = baseStructoidDefs + dynamicResult.structoids

            val effectiveSourceHash = computeSourceSha256(
                attributeSources = attributeSources,
                materialSources = materialSources,
                blockSources = blockSources,
                itemSources = itemSources,
                recipeSources = recipeSources,
                commandSources = commandSources,
                passSources = passSources,
                structoidSources = structoidSources,
                dynamicSources = dynamicResult.validSources
            )

            validateAttributeDefinitions(attributeDefs)
            val orderedBlocks = orderBlockDefinitions(blockDefs)
            validateContentRelationships(materialDefs, orderedBlocks, itemDefs, recipeDefs, structoidDefs)

            // 2. Clear and populate registries now that inputs & links are validated
            state = State.INITIALIZING
            clearedActiveRegistries = true
            clearRegistriesForBootstrap()

            val cachedAttributes = ArrayList<CachedAttributeEntry>(attributeDefs.size)
            for (def in attributeDefs) {
                cachedAttributes.add(registerAttributeDefinition(def))
            }

            val cachedMaterials = ArrayList<CachedToolMaterialEntry>(materialDefs.size)
            for (def in materialDefs) {
                cachedMaterials.add(registerMaterialDefinition(def))
            }

            val cachedBlocks = ArrayList<CachedBlockEntry>(orderedBlocks.size)
            for (def in orderedBlocks) {
                cachedBlocks.add(registerBlockDefinition(def))
            }

            // 3. Resolve relationships (link tools -> ToolMaterial, items -> registered BlockType, recipes -> registered Items)
            val cachedItems = ArrayList<CachedItemEntry>(itemDefs.size)
            for (def in itemDefs) {
                cachedItems.add(registerItemDefinition(def))
            }
            val cachedRecipes = ArrayList<CachedRecipeEntry>(recipeDefs.size)
            for (def in recipeDefs) {
                cachedRecipes.add(registerRecipeDefinition(def))
            }

            // Register vanilla + mod worldgen passes, structoids, and commands before freezing
            WorldGenRegistry.registerVanillaDefaults()
            for (def in passDefs) {
                WorldGenRegistry.register(DataDrivenWorldGenPass(def))
            }
            for (def in structoidDefs) {
                WorldGenRegistry.registerStructoid(
                    StructoidDefinition(
                        id = def.id,
                        originChunkX = def.originChunkX,
                        originChunkY = def.originChunkY,
                        originChunkZ = def.originChunkZ,
                        sizeChunks = def.sizeChunks,
                        noiseThreshold = def.noiseThreshold,
                        noiseFrequency = def.noiseFrequency,
                        carveAll = def.carveAll
                    )
                )
            }
            val cmdDelegate = commandDelegate
            if (cmdDelegate != null) {
                for (def in commandDefs) {
                    cmdDelegate.registerDefinition(def)
                }
            }

            // Allow optional programmatic mod injection prior to freezing
            preFreezeHook?.invoke()

            // 4. Freeze all registries
            freezeAllRegistries()

            val activeSnapshot = RegistryCacheSnapshot(
                version = RegistryCacheSnapshot.CURRENT_VERSION,
                sourceHash = effectiveSourceHash,
                attributes = cachedAttributes,
                materials = cachedMaterials,
                blocks = cachedBlocks,
                items = cachedItems,
                recipes = cachedRecipes,
                commands = commandDefs,
                worldGenPasses = passDefs,
                structoids = structoidDefs
            )
            lastActiveSnapshot = activeSnapshot

            // 5. Persist atomic CBOR cache for future boots
            if (cacheFile != null && cacheDelegate != null) {
                cacheDelegate.writeCacheAtomic(cacheFile, activeSnapshot)
            }

            lastBootUsedCborCache = false
            lastJsonFilesParsedCount = parsedCount
            lastSourceHash = effectiveSourceHash
            cborCacheMisses++
            lastCborCacheOutcome = if (bypassCacheRead) "REBUILD" else "MISS"
            lastLoadedModSignature = computeModSignature(assetSource)
            state = State.INITIALIZED
        } catch (t: Throwable) {
            if (clearedActiveRegistries) {
                if (preserveExistingOnFailure && previousSnapshot != null && tryRestoreFromCborSnapshot(previousSnapshot)) {
                    lastActiveSnapshot = previousSnapshot
                    state = State.INITIALIZED
                } else {
                    clearRegistriesForBootstrap()
                    lastActiveSnapshot = null
                    state = State.UNINITIALIZED
                }
            } else if (!preserveExistingOnFailure) {
                state = State.UNINITIALIZED
            }
            throw t
        }
    }

    /**
     * Resets any half-populated registry entries when an initialization attempt fails or is aborted.
     * Already-initialized frozen registries are left untouched unless [force] is true.
     */
    fun resetAfterFailedInitialization(force: Boolean = false) {
        synchronized(bootstrapLock) {
            if (force || state != State.INITIALIZED) {
                clearRegistriesForBootstrap()
                lastActiveSnapshot = null
                state = State.UNINITIALIZED
            }
        }
    }

    private fun validateAttributeDefinitions(defs: List<AttributeDefinitionJson>) {
        for (def in defs) {
            val idStr = def.resolveId()
            val id = Identifier.parse(idStr)
            val defVal = def.resolveDefault()
                ?: throw ContentLoadException("Attribute '${id.toCanonicalString()}' must specify default value")
            val minVal = def.resolveMin()
                ?: throw ContentLoadException("Attribute '${id.toCanonicalString()}' must specify min value")
            val maxVal = def.resolveMax()
                ?: throw ContentLoadException("Attribute '${id.toCanonicalString()}' must specify max value")
            if (!defVal.isFinite() || !minVal.isFinite() || !maxVal.isFinite()) {
                throw ContentLoadException("Attribute '${id.toCanonicalString()}' values must be finite")
            }
            if (minVal > maxVal || defVal !in minVal..maxVal) {
                throw ContentLoadException(
                    "Attribute '${id.toCanonicalString()}' default ($defVal) outside [$minVal, $maxVal]"
                )
            }
        }
    }

    private fun registerAttributeDefinition(def: AttributeDefinitionJson): CachedAttributeEntry {
        val id = Identifier.parse(def.resolveId())
        val defaultVal = def.resolveDefault()!!
        val minVal = def.resolveMin()!!
        val maxVal = def.resolveMax()!!
        val attr = Attribute(
            key = id.toCanonicalString(),
            defaultValue = defaultVal,
            minValue = minVal,
            maxValue = maxVal
        )
        AttributeRegistry.register(attr)
        return CachedAttributeEntry(
            id = attr.canonicalKey,
            defaultValue = attr.defaultValue,
            minValue = attr.minValue,
            maxValue = attr.maxValue
        )
    }

    private fun validateContentRelationships(
        materialDefs: List<ToolMaterialDefinitionJson>,
        blockDefs: List<BlockDefinitionJson>,
        itemDefs: List<ItemDefinitionJson>,
        recipeDefs: List<RecipeDefinitionJson>,
        structoidDefs: List<StructoidDefinitionJson>
    ) {
        val materialIds = HashSet<String>(materialDefs.size)
        for (def in materialDefs) {
            val id = Identifier.parse(def.id)
            if (def.hslShift.size != 3) {
                throw ContentLoadException("Material '${def.id}' hsl_shift must contain 3 integer values [H, S, L]")
            }
            if (!def.miningPower.isFinite() || def.miningPower < 0f) {
                throw ContentLoadException("Material '${def.id}' mining_power must be finite and >= 0")
            }
            if (!def.miningSpeed.isFinite() || def.miningSpeed <= 0f) {
                throw ContentLoadException("Material '${def.id}' mining_speed must be finite and > 0")
            }
            if (def.durability <= 0) {
                throw ContentLoadException("Material '${def.id}' durability must be > 0")
            }
            materialIds.add(id.normalizedString)
        }
        val blockIds = HashSet<String>(blockDefs.size)
        for (def in blockDefs) {
            blockIds.add(Identifier.parse(def.id).normalizedString)
        }
        val itemIds = HashSet<String>(itemDefs.size)
        for (def in itemDefs) {
            val id = Identifier.parse(def.id)
            val resolvedBlockId = def.blockId?.takeIf { it.isNotBlank() }
            if (resolvedBlockId != null) {
                val normalizedBlock = Identifier.parse(resolvedBlockId).normalizedString
                if (!blockIds.contains(normalizedBlock)) {
                    throw ContentLoadException("Item '${def.id}' references unknown block '$resolvedBlockId'")
                }
            }
            val resolvedItemType = parseItemType(def.itemType, resolvedBlockId != null)
            val rawMaterial = def.material?.takeIf { it.isNotBlank() }
            if (resolvedItemType == ItemType.TOOL && rawMaterial == null) {
                throw ContentLoadException("Tool item '${def.id}' must reference a valid material")
            }
            if (rawMaterial != null) {
                val parsedMaterial = Identifier.parseOrNull(rawMaterial)
                    ?: throw ContentLoadException("Item '${def.id}' has invalid material identifier '$rawMaterial'")
                if (!materialIds.contains(parsedMaterial.normalizedString)) {
                    throw ContentLoadException("Item '${def.id}' references unknown material '$rawMaterial'")
                }
            }
            itemIds.add(id.normalizedString)
        }
        for (def in recipeDefs) {
            Identifier.parse(def.id)
            if (def.ingredients.isEmpty()) {
                throw ContentLoadException("Recipe '${def.id}' must declare at least one ingredient")
            }
            for (ing in def.ingredients) {
                val normalizedIng = Identifier.parse(ing.item).normalizedString
                if (!itemIds.contains(normalizedIng)) {
                    throw ContentLoadException("Recipe '${def.id}' references unknown ingredient item '${ing.item}'")
                }
            }
            val normalizedResult = Identifier.parse(def.result.item).normalizedString
            if (!itemIds.contains(normalizedResult)) {
                throw ContentLoadException("Recipe '${def.id}' references unknown result item '${def.result.item}'")
            }
        }
        for (def in structoidDefs) {
            com.nitrous.tessellate.worldgen.StructoidSizeChunks.parse(def.sizeChunks)
        }
    }

    private fun clearRegistriesForBootstrap() {
        AttributeRegistry.clearForBootstrap()
        ToolMaterialRegistry.clearForBootstrap()
        BlockRegistry.clearForBootstrap()
        ItemRegistry.clearForBootstrap()
        RecipeRegistry.clearForBootstrap()
        WorldGenRegistry.clearForBootstrap()
        commandDelegate?.clearForBootstrap()
    }

    private fun freezeAllRegistries() {
        AttributeRegistry.freeze()
        ToolMaterialRegistry.freeze()
        BlockRegistry.freeze()
        ItemRegistry.freeze()
        RecipeRegistry.freeze()
        WorldGenRegistry.freeze()
        commandDelegate?.freeze()
    }

    private fun tryRestoreFromCborSnapshot(snapshot: RegistryCacheSnapshot): Boolean {
        if (snapshot.materials.isEmpty() || snapshot.blocks.isEmpty() || snapshot.items.isEmpty()) return false
        return try {
            clearRegistriesForBootstrap()

            for (attr in snapshot.attributes) {
                AttributeRegistry.register(
                    Attribute(
                        key = attr.id,
                        defaultValue = attr.defaultValue,
                        minValue = attr.minValue,
                        maxValue = attr.maxValue
                    )
                )
            }

            for (mat in snapshot.materials) {
                val identifier = Identifier.parse(mat.id)
                ToolMaterialRegistry.register(
                    ToolMaterial(
                        identifier = identifier,
                        hslShift = mat.hslShift.toList(),
                        miningPower = mat.miningPower,
                        miningSpeed = mat.miningSpeed,
                        durability = mat.durability
                    )
                )
            }

            for (block in snapshot.blocks) {
                BlockRegistry.registerDynamic(
                    identifier = Identifier.parse(block.id),
                    isOpaque = block.isOpaque,
                    topTexture = block.topTexture,
                    sideTexture = block.sideTexture,
                    bottomTexture = block.bottomTexture,
                    hardness = block.hardness,
                    requiredPower = block.requiredPower,
                    isTransparent = block.isTransparent,
                    isSolid = block.isSolid,
                    isSimple = block.isSimple,
                    model = block.model,
                    lightEmission = block.lightEmission.coerceIn(0, 16).toByte()
                )
            }

            for (itemEntry in snapshot.items) {
                val identifier = Identifier.parse(itemEntry.id)
                val resolvedBlock = itemEntry.blockId?.takeIf { it.isNotBlank() }?.let { rawId ->
                    BlockRegistry.get(rawId)
                        ?: throw ContentLoadException("Cached item '${itemEntry.id}' references missing block '$rawId'")
                }
                val resolvedType = parseItemType(itemEntry.itemType, resolvedBlock != null)
                val resolvedMaterial = itemEntry.materialId?.takeIf { it.isNotBlank() }?.let { rawMatId ->
                    ToolMaterialRegistry.get(rawMatId)
                        ?: throw ContentLoadException("Cached item '${itemEntry.id}' references missing material '$rawMatId'")
                }
                if (resolvedType == ItemType.TOOL && resolvedMaterial == null) {
                    throw ContentLoadException("Cached tool item '${itemEntry.id}' is missing material")
                }
                val resolvedTextures = if (itemEntry.textureBase != null || itemEntry.textureHead != null) {
                    ToolTextures(
                        base = itemEntry.textureBase.orEmpty(),
                        head = itemEntry.textureHead.orEmpty()
                    )
                } else {
                    null
                }
                val item = if (resolvedBlock != null && resolvedType == ItemType.BLOCK) {
                    BlockItem(
                        identifier = identifier,
                        displayName = itemEntry.displayName,
                        block = resolvedBlock,
                        maxStackSize = itemEntry.maxStackSize.coerceAtLeast(1)
                    )
                } else {
                    Item(
                        identifier = identifier,
                        displayName = itemEntry.displayName,
                        maxStackSize = itemEntry.maxStackSize.coerceAtLeast(1),
                        associatedBlock = resolvedBlock,
                        itemType = resolvedType,
                        toolType = itemEntry.toolType,
                        material = resolvedMaterial,
                        textures = resolvedTextures
                    )
                }
                ItemRegistry.register(item)
            }

            for (recipeEntry in snapshot.recipes) {
                RecipeRegistry.register(
                    CraftingRecipe(
                        identifier = Identifier.parse(recipeEntry.id),
                        ingredients = recipeEntry.ingredients.map { ing ->
                            RecipeIngredient(
                                itemId = ing.itemId,
                                normalizedItemId = ing.normalizedItemId,
                                count = ing.count.coerceAtLeast(1)
                            )
                        },
                        resultItemId = recipeEntry.resultItemId,
                        resultCount = recipeEntry.resultCount.coerceAtLeast(1)
                    )
                )
            }

            WorldGenRegistry.registerVanillaDefaults()
            for (passDef in snapshot.worldGenPasses) {
                WorldGenRegistry.register(DataDrivenWorldGenPass(passDef))
            }
            for (structDef in snapshot.structoids) {
                WorldGenRegistry.registerStructoid(
                    StructoidDefinition(
                        id = structDef.id,
                        originChunkX = structDef.originChunkX,
                        originChunkY = structDef.originChunkY,
                        originChunkZ = structDef.originChunkZ,
                        sizeChunks = structDef.sizeChunks,
                        noiseThreshold = structDef.noiseThreshold,
                        noiseFrequency = structDef.noiseFrequency,
                        carveAll = structDef.carveAll
                    )
                )
            }

            val cmdDelegate = commandDelegate
            if (cmdDelegate != null) {
                for (cmdDef in snapshot.commands) {
                    cmdDelegate.registerDefinition(cmdDef)
                }
            }

            freezeAllRegistries()
            lastActiveSnapshot = snapshot
            true
        } catch (_: Throwable) {
            clearRegistriesForBootstrap()
            false
        }
    }

    private fun computeSourceSha256(
        attributeSources: List<Pair<String, String>>,
        materialSources: List<Pair<String, String>>,
        blockSources: List<Pair<String, String>>,
        itemSources: List<Pair<String, String>>,
        recipeSources: List<Pair<String, String>>,
        commandSources: List<Pair<String, String>>,
        passSources: List<Pair<String, String>>,
        structoidSources: List<Pair<String, String>>,
        dynamicSources: List<Pair<String, String>>
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun feedSection(tag: String, entries: List<Pair<String, String>>) {
            digest.update(tag.toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(entries.size.toString().toByteArray(Charsets.UTF_8))
            digest.update(0)
            for ((name, content) in entries) {
                digest.update(name.toByteArray(Charsets.UTF_8))
                digest.update(0)
                val bytes = content.toByteArray(Charsets.UTF_8)
                digest.update(bytes.size.toString().toByteArray(Charsets.UTF_8))
                digest.update(0)
                digest.update(bytes)
                digest.update(0)
            }
        }
        feedSection("attributes", attributeSources)
        feedSection("materials", materialSources)
        feedSection("blocks", blockSources)
        feedSection("items", itemSources)
        feedSection("recipes", recipeSources)
        feedSection("commands", commandSources)
        feedSection("passes", passSources)
        feedSection("structoids", structoidSources)
        feedSection("dynamic", dynamicSources)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun loadBlockDefinitions(
        assetSource: ContentAssetSource?,
        modContentDirs: List<File>,
        extraBlockJsons: List<String>
    ): List<BlockDefinitionJson> {
        val sources = collectJsonSources(assetSource, ASSETS_BLOCKS_DIR, modContentDirs, "blocks", extraBlockJsons)
        if (sources.isEmpty()) {
            throw ContentLoadException("No block JSON definitions found under $ASSETS_BLOCKS_DIR")
        }
        return sources.map { (name, json) ->
            parseJson(name, json, blockAdapter, "block definition")
        }
    }

    private fun loadItemDefinitions(
        assetSource: ContentAssetSource?,
        modContentDirs: List<File>,
        extraItemJsons: List<String>
    ): List<ItemDefinitionJson> {
        val sources = collectJsonSources(assetSource, ASSETS_ITEMS_DIR, modContentDirs, "items", extraItemJsons)
        if (sources.isEmpty()) {
            throw ContentLoadException("No item JSON definitions found under $ASSETS_ITEMS_DIR")
        }
        return sources.map { (name, json) ->
            parseJson(name, json, itemAdapter, "item definition")
        }
    }

    private fun loadRecipeDefinitions(
        assetSource: ContentAssetSource?,
        modContentDirs: List<File>,
        extraRecipeJsons: List<String>
    ): List<RecipeDefinitionJson> {
        val sources = collectJsonSources(assetSource, ASSETS_RECIPES_DIR, modContentDirs, "recipes", extraRecipeJsons)
        return sources.map { (name, json) ->
            parseJson(name, json, recipeAdapter, "recipe definition")
        }
    }

    private fun loadCommandDefinitions(
        assetSource: ContentAssetSource?,
        modContentDirs: List<File>,
        extraCommandJsons: List<String>
    ): List<CommandDefinitionJson> {
        val sources = collectJsonSources(assetSource, ASSETS_COMMANDS_DIR, modContentDirs, "commands", extraCommandJsons)
        return sources.map { (name, json) ->
            parseJson(name, json, commandAdapter, "command definition")
        }
    }

    private fun loadWorldGenPassDefinitions(
        assetSource: ContentAssetSource?,
        modContentDirs: List<File>,
        extraWorldGenPassJsons: List<String>
    ): List<WorldGenPassDefinitionJson> {
        val sources = collectJsonSources(
            assetSource = assetSource,
            assetSubDir = ASSETS_WORLDGEN_PASSES_DIR,
            modContentDirs = modContentDirs,
            modSubFolder = "worldgen/passes",
            extraJsons = extraWorldGenPassJsons
        )
        return sources.map { (name, json) ->
            parseJson(name, json, worldGenPassAdapter, "worldgen pass definition")
        }
    }

    private fun loadStructoidDefinitions(
        assetSource: ContentAssetSource?,
        modContentDirs: List<File>,
        extraStructoidJsons: List<String>
    ): List<StructoidDefinitionJson> {
        val sources = collectJsonSources(
            assetSource = assetSource,
            assetSubDir = ASSETS_STRUCTOIDS_DIR,
            modContentDirs = modContentDirs,
            modSubFolder = "worldgen/structoids",
            extraJsons = extraStructoidJsons
        )
        return sources.map { (name, json) ->
            parseJson(name, json, structoidAdapter, "structoid definition")
        }
    }

    private fun <T> parseJson(
        name: String,
        json: String,
        adapter: com.nitrous.tessellate.karmi.JsonAdapter<T>,
        label: String
    ): T {
        return try {
            adapter.fromJson(json)
                ?: throw ContentLoadException("$label JSON '$name' parsed to null")
        } catch (e: ContentLoadException) {
            throw e
        } catch (e: Exception) {
            throw ContentLoadException("Failed to parse $label JSON '$name'", e)
        }
    }

    private fun orderBlockDefinitions(defs: List<BlockDefinitionJson>): List<BlockDefinitionJson> {
        val airList = mutableListOf<BlockDefinitionJson>()
        val otherList = mutableListOf<BlockDefinitionJson>()
        for (def in defs) {
            val id = Identifier.parse(def.id)
            if (id.normalizedString == BlockType.AIR_IDENTIFIER_NORMALIZED) {
                airList.add(def)
            } else {
                otherList.add(def)
            }
        }
        return airList + otherList
    }

    private fun registerMaterialDefinition(def: ToolMaterialDefinitionJson): CachedToolMaterialEntry {
        val identifier = Identifier.parse(def.id)
        if (def.hslShift.size != 3) {
            throw ContentLoadException("Material '${def.id}' hsl_shift must contain 3 integer values [H, S, L]")
        }
        val hslList = def.hslShift.toList()
        val material = ToolMaterial(
            identifier = identifier,
            hslShift = hslList,
            miningPower = def.miningPower,
            miningSpeed = def.miningSpeed,
            durability = def.durability
        )
        ToolMaterialRegistry.register(material)
        return CachedToolMaterialEntry(
            id = identifier.toCanonicalString(),
            hslShift = hslList,
            miningPower = def.miningPower,
            miningSpeed = def.miningSpeed,
            durability = def.durability
        )
    }

    private fun registerBlockDefinition(def: BlockDefinitionJson): CachedBlockEntry {
        val identifier = Identifier.parse(def.id)
        val isOpaque = def.resolveOpaque()
        val isSimple = def.resolveSimple()
        val top = def.textures.resolveTop()
        val side = def.textures.resolveSide()
        val bottom = def.textures.resolveBottom()
        val model = def.resolveModel()
        val light = def.resolveLightEmission()
        BlockRegistry.registerDynamic(
            identifier = identifier,
            isOpaque = isOpaque,
            topTexture = top,
            sideTexture = side,
            bottomTexture = bottom,
            hardness = def.hardness,
            requiredPower = def.requiredPower,
            isTransparent = def.isTransparent,
            isSolid = def.isSolid,
            isSimple = isSimple,
            model = model,
            lightEmission = light
        )
        return CachedBlockEntry(
            id = identifier.toCanonicalString(),
            hardness = def.hardness,
            requiredPower = def.requiredPower,
            isOpaque = isOpaque,
            isTransparent = def.isTransparent,
            isSolid = def.isSolid,
            isSimple = isSimple,
            model = model,
            lightEmission = light.toInt(),
            topTexture = top,
            sideTexture = side,
            bottomTexture = bottom
        )
    }

    private fun registerItemDefinition(def: ItemDefinitionJson): CachedItemEntry {
        val identifier = Identifier.parse(def.id)
        val displayName = def.displayName?.takeIf { it.isNotBlank() }
            ?: identifier.path.split('_').joinToString(" ") { part ->
                part.replaceFirstChar { ch ->
                    if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
                }
            }

        val resolvedBlock: BlockType? = def.blockId?.takeIf { it.isNotBlank() }?.let { rawBlockId ->
            BlockRegistry.get(rawBlockId)
                ?: throw ContentLoadException(
                    "Item '${def.id}' references unknown block '$rawBlockId'"
                )
        }

        val resolvedType: ItemType = parseItemType(def.itemType, resolvedBlock != null)
        val defaultStack = if (resolvedType == ItemType.TOOL) 1 else 64
        val maxStack = (def.maxStackSize ?: defaultStack).coerceAtLeast(1)

        val resolvedMaterial: ToolMaterial? = def.material?.takeIf { it.isNotBlank() }?.let { rawMaterialId ->
            ToolMaterialRegistry.get(rawMaterialId)
                ?: throw ContentLoadException(
                    "Item '${def.id}' references unknown material '$rawMaterialId'"
                )
        }
        if (resolvedType == ItemType.TOOL && resolvedMaterial == null) {
            throw ContentLoadException("Tool item '${def.id}' must reference a valid material")
        }

        val resolvedToolType = def.toolType?.takeIf { it.isNotBlank() }
        val resolvedTextures = def.textures?.let { tex ->
            ToolTextures(
                base = tex.base.orEmpty(),
                head = tex.head.orEmpty()
            )
        }

        val item: Item = if (resolvedBlock != null && resolvedType == ItemType.BLOCK) {
            BlockItem(
                identifier = identifier,
                displayName = displayName,
                block = resolvedBlock,
                maxStackSize = maxStack
            )
        } else {
            Item(
                identifier = identifier,
                displayName = displayName,
                maxStackSize = maxStack,
                associatedBlock = resolvedBlock,
                itemType = resolvedType,
                toolType = resolvedToolType,
                material = resolvedMaterial,
                textures = resolvedTextures
            )
        }

        ItemRegistry.register(item)
        return CachedItemEntry(
            id = identifier.toCanonicalString(),
            displayName = displayName,
            maxStackSize = maxStack,
            itemType = resolvedType.name,
            blockId = resolvedBlock?.identifier?.toCanonicalString(),
            toolType = resolvedToolType,
            materialId = resolvedMaterial?.identifier?.toCanonicalString(),
            textureBase = resolvedTextures?.base,
            textureHead = resolvedTextures?.head
        )
    }

    private fun registerRecipeDefinition(def: RecipeDefinitionJson): CachedRecipeEntry {
        val identifier = Identifier.parse(def.id)
        if (def.ingredients.isEmpty()) {
            throw ContentLoadException("Recipe '${def.id}' must declare at least one ingredient")
        }
        val resolvedIngredients = def.ingredients.map { ing ->
            val registered = ItemRegistry.internalRegistry.get(ing.item)
                ?: throw ContentLoadException("Recipe '${def.id}' references unknown ingredient item '${ing.item}'")
            val count = ing.count.coerceAtLeast(1)
            RecipeIngredient(
                itemId = registered.identifier.toCanonicalString(),
                normalizedItemId = registered.identifier.normalizedString,
                count = count
            )
        }
        val resultItem = ItemRegistry.internalRegistry.get(def.result.item)
            ?: throw ContentLoadException("Recipe '${def.id}' references unknown result item '${def.result.item}'")
        val resultCount = def.result.count.coerceAtLeast(1)
        val resultItemId = resultItem.identifier.toCanonicalString()

        RecipeRegistry.register(
            CraftingRecipe(
                identifier = identifier,
                ingredients = resolvedIngredients,
                resultItemId = resultItemId,
                resultCount = resultCount
            )
        )
        return CachedRecipeEntry(
            id = identifier.toCanonicalString(),
            ingredients = resolvedIngredients.map { ing ->
                CachedRecipeIngredientEntry(
                    itemId = ing.itemId,
                    normalizedItemId = ing.normalizedItemId,
                    count = ing.count
                )
            },
            resultItemId = resultItemId,
            resultCount = resultCount
        )
    }

    private fun parseItemType(raw: String?, hasBlock: Boolean): ItemType {
        if (raw.isNullOrBlank()) {
            return if (hasBlock) ItemType.BLOCK else ItemType.STANDARD
        }
        return when (raw.trim().uppercase(Locale.ROOT)) {
            "BLOCK" -> ItemType.BLOCK
            "TOOL" -> ItemType.TOOL
            "MATERIAL" -> ItemType.MATERIAL
            "DEBUG" -> ItemType.DEBUG
            "STANDARD" -> ItemType.STANDARD
            else -> throw ContentLoadException("Unknown item_type '$raw'")
        }
    }

    private fun collectJsonSources(
        assetSource: ContentAssetSource?,
        assetSubDir: String,
        modContentDirs: List<File>,
        modSubFolder: String,
        extraJsons: List<String>
    ): List<Pair<String, String>> {
        val collected = mutableListOf<Pair<String, String>>()

        // 1. Base assets (platform ContentAssetSource or local JVM fallback)
        var loadedFromAssets = false
        if (assetSource != null) {
            val entries = assetSource.listJsonAssets(assetSubDir)
            if (entries.isNotEmpty()) {
                loadedFromAssets = true
                collected.addAll(entries)
            }
        }

        if (!loadedFromAssets) {
            val jvmDir = findLocalAssetsSubDir(assetSubDir)
            if (jvmDir != null && jvmDir.isDirectory) {
                val files = jvmDir.listFiles { file ->
                    file.isFile && file.name.endsWith(".json", ignoreCase = true)
                }?.sortedBy { it.name }.orEmpty()
                for (file in files) {
                    collected.add(file.path to file.readText(Charsets.UTF_8))
                }
            }
        }

        // 2. Mod filesystem directories (loaded in order after base assets)
        for (modDir in modContentDirs) {
            val targetDir = File(modDir, modSubFolder)
            if (targetDir.isDirectory) {
                val modFiles = targetDir.listFiles { file ->
                    file.isFile && file.name.endsWith(".json", ignoreCase = true)
                }?.sortedBy { it.name }.orEmpty()
                for (file in modFiles) {
                    collected.add(file.path to file.readText(Charsets.UTF_8))
                }
            }
        }

        // 3. Direct in-memory mod JSON strings (loaded after files)
        val safeLabel = modSubFolder.replace('/', '_')
        extraJsons.forEachIndexed { index, rawJson ->
            collected.add("inline_mod_${safeLabel}_$index.json" to rawJson)
        }

        return collected
    }

    private fun findLocalAssetsSubDir(assetSubDir: String): File? {
        val candidates = listOf(
            File("game/app/src/main/assets/$assetSubDir"),
            File("src/main/assets/$assetSubDir"),
            File("../app/src/main/assets/$assetSubDir")
        )
        return candidates.firstOrNull { it.isDirectory }
    }
}
