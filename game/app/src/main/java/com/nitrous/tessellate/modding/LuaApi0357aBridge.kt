package com.nitrous.tessellate.modding

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.nitrous.tessellate.api.ApiResult
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.SettingsCode
import com.nitrous.tessellate.audio.AudioManager
import com.nitrous.tessellate.command.CommandRegistry
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.item.ItemRegistry
import com.nitrous.tessellate.item.RecipeRegistry
import com.nitrous.tessellate.player.attribute.AttributeRegistry
import com.nitrous.tessellate.registry.ContentDescriptor
import com.nitrous.tessellate.registry.ContentIdentity
import com.nitrous.tessellate.registry.ContentType
import com.nitrous.tessellate.registry.Identifier
import com.nitrous.tessellate.settings.IslandGradientStyle
import com.nitrous.tessellate.settings.SettingsIslandLoader
import com.nitrous.tessellate.settings.SettingsIslandModel
import com.nitrous.tessellate.settings.SettingsIslandRegistry
import com.nitrous.tessellate.settings.SettingsTabId
import com.nitrous.tessellate.world.BlockRegistry
import com.nitrous.tessellate.world.DistantViewDistances
import com.nitrous.tessellate.world.DistantViewLayer
import com.nitrous.tessellate.worldgen.WorldgenPipelineManager
import com.nitrous.tessellate.karmi.dom.KarmiJsonArray as JSONArray
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject as JSONObject
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.Varargs
import org.luaj.vm2.lib.OneArgFunction
import org.luaj.vm2.lib.TwoArgFunction
import org.luaj.vm2.lib.VarArgFunction
import org.luaj.vm2.lib.ZeroArgFunction
import java.io.File
import kotlin.math.sqrt

/**
 * Modular Lua API bridge for **TDD-035.7a — Mod API Gaps & Settings-as-JSON**.
 *
 * Implements:
 * - §2.1 `content.get`, `content.getInfo`, `content.list`, `content.onContentRegistered`
 * - §2.2 `player.getAttributeInfo`, `player.onAttributeChanged`
 * - §2.3 `world.getDistanceTier`, `world.getDimension` (`{id, buildMin, buildMax}`), `world.onChunkGenerated`, `world.onLodUpdated`
 * - §2.4 `game.getDiagnostics` (034a memory + ALL thermal sources + device)
 * - §2.5 `mod.getInfo`, `mod.onConsentChanged`
 * - §2.6 `worldgen.getChunkRevision`, `worldgen.invalidateLod`, `worldgen.onLodInvalidated`
 * - §2.7 `addon.info.get(targetModId)`
 * - §2.8 `settings.registerIsland`, `settings.registerTab`, `settings.getIsland`, `settings.onIslandChanged`
 * - §2.9 `audio.getVoiceTier`, `audio.onVoiceTierChanged`, `audio.onAtcCull`
 * - §2.10 `engine.getDiagnostics` (Engine tier + engine mod type)
 * - §2.11 `files.list`, `files.delete` (`files.io` + `ModFilesystemAuthorizer`)
 */
object LuaApi0357aBridge {

    // =========================================================================
    // §2.1 Content API
    // =========================================================================

    fun buildContentTable(
        modId: String,
        engine: TessellateEngine,
        worldgenPipeline: WorldgenPipelineManager,
        settingsIslandRegistry: SettingsIslandRegistry,
        eventDispatcher: ModEventDispatcher,
        hasCapability: (String) -> Boolean,
        toLuaValue: (Any?) -> LuaValue
    ): LuaTable {
        val table = LuaTable()

        table.set("get", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.CONTENT_READ)) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.CONTENT_READ}' required.")
                }
                if (!arg1.isstring() || !arg2.isstring()) {
                    return queryError(ApiResultCode.INVALID_ARGUMENT.code, "content.get expects (id, type).")
                }
                val id = arg1.tojstring().trim()
                val type = ContentType.fromWireName(arg2.tojstring())
                    ?: return queryError(ApiResultCode.INVALID_ARGUMENT.code, "Unknown content type '${arg2.tojstring()}'.")
                val found = resolveContentIdentity(id, type, engine, worldgenPipeline, settingsIslandRegistry)
                    ?: return queryOk(LuaValue.NIL)
                return queryOk(identityToLua(found))
            }
        })

        table.set("getInfo", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.CONTENT_READ)) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.CONTENT_READ}' required.")
                }
                if (!arg1.isstring() || !arg2.isstring()) {
                    return queryError(ApiResultCode.INVALID_ARGUMENT.code, "content.getInfo expects (id, type).")
                }
                val id = arg1.tojstring().trim()
                val type = ContentType.fromWireName(arg2.tojstring())
                    ?: return queryError(ApiResultCode.INVALID_ARGUMENT.code, "Unknown content type '${arg2.tojstring()}'.")
                val desc = resolveContentDescriptor(id, type, engine, worldgenPipeline, settingsIslandRegistry)
                    ?: return queryOk(LuaValue.NIL)
                return queryOk(descriptorToLua(desc, toLuaValue))
            }
        })

        table.set("list", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                if (!hasCapability(ModCapabilities.CONTENT_READ)) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.CONTENT_READ}' required.")
                }
                val typeFilter = if (args.narg() >= 1 && !args.arg1().isnil()) {
                    ContentType.fromWireName(args.arg1().tojstring())
                        ?: return queryError(ApiResultCode.INVALID_ARGUMENT.code, "Unknown content type '${args.arg1().tojstring()}'.")
                } else {
                    null
                }
                val items = listContent(typeFilter, engine, worldgenPipeline, settingsIslandRegistry)
                val arr = LuaTable()
                for ((i, item) in items.withIndex()) {
                    arr.set(i + 1, identityToLua(item))
                }
                return queryOk(arr)
            }
        })

        table.set("onContentRegistered", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.CONTENT_EVENT)) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.CONTENT_EVENT}' required."))
                }
                if (!arg.isfunction()) {
                    return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "content.onContentRegistered expects a function."))
                }
                val ok = eventDispatcher.registerContentRegistered(modId, arg.checkfunction())
                return apiResult(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })

        return table
    }

    fun resolveContentIdentity(
        id: String,
        type: ContentType,
        engine: TessellateEngine,
        worldgenPipeline: WorldgenPipelineManager,
        settingsIslandRegistry: SettingsIslandRegistry
    ): ContentIdentity? = resolveContentDescriptor(id, type, engine, worldgenPipeline, settingsIslandRegistry)?.identity

    fun resolveContentDescriptor(
        id: String,
        type: ContentType,
        engine: TessellateEngine,
        worldgenPipeline: WorldgenPipelineManager,
        settingsIslandRegistry: SettingsIslandRegistry
    ): ContentDescriptor? {
        val norm = id.trim().lowercase()
        if (norm.isEmpty()) return null
        val parsedId = Identifier.parseOrNull(id)

        return when (type) {
            ContentType.BLOCK -> {
                val b = (parsedId?.let { BlockRegistry.get(it) }) ?: BlockRegistry.getAllBlocks().firstOrNull {
                    it.identifier.normalizedString == norm || it.identifier.path.equals(norm, true)
                } ?: return null
                ContentDescriptor(
                    id = b.identifier.path,
                    type = ContentType.BLOCK,
                    namespacedId = b.identifier.toCanonicalString(),
                    fields = mapOf(
                        "hardness" to b.hardness.toDouble(),
                        "miningPower" to b.requiredPower.toDouble(),
                        "stackSize" to 64,
                        "texture" to b.topTexture,
                        "properties" to mapOf(
                            "isOpaque" to b.isOpaque,
                            "isTransparent" to b.isTransparent,
                            "isSolid" to b.isSolid,
                            "isCrossModel" to b.isCrossModel,
                            "model" to b.model,
                            "lightEmission" to b.lightEmission.toInt(),
                            "sideTexture" to b.sideTexture,
                            "bottomTexture" to b.bottomTexture
                        )
                    )
                )
            }
            ContentType.ITEM -> {
                val it = (parsedId?.let { ItemRegistry.get(it) }) ?: ItemRegistry.getAllItems().firstOrNull {
                    it.identifier.normalizedString == norm || it.identifier.path.equals(norm, true)
                } ?: return null
                val tex = it.textures?.head ?: it.associatedBlock?.topTexture ?: it.identifier.path
                ContentDescriptor(
                    id = it.identifier.path,
                    type = ContentType.ITEM,
                    namespacedId = it.identifier.toCanonicalString(),
                    fields = mapOf(
                        "maxStack" to it.maxStackSize,
                        "texture" to tex,
                        "properties" to mapOf(
                            "displayName" to it.displayName,
                            "itemType" to it.itemType.name.lowercase(),
                            "isPlaceable" to it.isPlaceable,
                            "isTool" to it.isTool,
                            "toolType" to it.toolType
                        )
                    )
                )
            }
            ContentType.RECIPE -> {
                val r = (parsedId?.let { RecipeRegistry.get(it) }) ?: RecipeRegistry.getAllRecipes().firstOrNull {
                    it.identifier.normalizedString == norm || it.identifier.path.equals(norm, true)
                } ?: return null
                ContentDescriptor(
                    id = r.identifier.path,
                    type = ContentType.RECIPE,
                    namespacedId = r.identifier.toCanonicalString(),
                    fields = mapOf(
                        "inputs" to r.ingredients.map {
                            mapOf("item" to it.itemId, "count" to it.count)
                        },
                        "outputs" to listOf(
                            mapOf("item" to r.resultItemId, "count" to r.resultCount)
                        )
                    )
                )
            }
            ContentType.ENTITY -> {
                val known = listOf("item_drop", "player")
                val match = known.firstOrNull { it == norm || "tessellate:$it" == norm } ?: return null
                ContentDescriptor(
                    id = match,
                    type = ContentType.ENTITY,
                    namespacedId = "tessellate:$match",
                    fields = mapOf("kind" to match)
                )
            }
            ContentType.SOUND -> {
                val sr = engine.audioManager.soundRegistry
                val s = sr.getDefinition(norm) ?: return null
                ContentDescriptor(
                    id = s.id.substringAfter(':', s.id),
                    type = ContentType.SOUND,
                    namespacedId = s.id,
                    fields = mapOf(
                        "file" to s.file,
                        "category" to s.category.wireName,
                        "looping" to s.looping,
                        "maxDistance" to s.maxDistance.toDouble(),
                        "durationSeconds" to s.durationSeconds,
                        "ownerModId" to (s.ownerModId ?: "tessellate")
                    )
                )
            }
            ContentType.ATTRIBUTE -> {
                val a = (parsedId?.let { AttributeRegistry.get(it) }) ?: AttributeRegistry.getAllAttributes().firstOrNull {
                    it.normalizedKey == norm || it.identifier.path.equals(norm, true)
                } ?: return null
                ContentDescriptor(
                    id = a.identifier.path,
                    type = ContentType.ATTRIBUTE,
                    namespacedId = a.canonicalKey,
                    fields = mapOf(
                        "default" to a.defaultValue.toDouble(),
                        "min" to a.minValue.toDouble(),
                        "max" to a.maxValue.toDouble()
                    )
                )
            }
            ContentType.COMMAND -> {
                val cmd = CommandRegistry.getAllCommands().firstOrNull {
                    it.name.equals(norm, true) || "tessellate:${it.name}".equals(norm, true)
                } ?: return null
                ContentDescriptor(
                    id = cmd.name,
                    type = ContentType.COMMAND,
                    namespacedId = "tessellate:${cmd.name}",
                    fields = mapOf(
                        "name" to cmd.name,
                        "usage" to cmd.usage,
                        "description" to cmd.description
                    )
                )
            }
            ContentType.STRUCTURE -> {
                val st = worldgenPipeline.getStructureById(norm) ?: return null
                ContentDescriptor(
                    id = st.structureId.substringAfter(':', st.structureId),
                    type = ContentType.STRUCTURE,
                    namespacedId = st.structureId,
                    fields = mapOf(
                        "type" to st.type,
                        "bounds" to mapOf(
                            "minX" to st.bounds.minX,
                            "minY" to st.bounds.minY,
                            "minZ" to st.bounds.minZ,
                            "maxX" to st.bounds.maxX,
                            "maxY" to st.bounds.maxY,
                            "maxZ" to st.bounds.maxZ
                        )
                    )
                )
            }
            ContentType.WORLDGEN_PASS -> {
                val res = worldgenPipeline.listPasses()
                val passes = (res as? com.nitrous.tessellate.api.QueryResult.Ok)?.value.orEmpty()
                val p = passes.firstOrNull {
                    it.id.equals(norm, true) || it.id.substringAfter(':').equals(norm, true)
                } ?: return null
                ContentDescriptor(
                    id = p.id.substringAfter(':', p.id),
                    type = ContentType.WORLDGEN_PASS,
                    namespacedId = p.id,
                    fields = mapOf(
                        "ownerModId" to p.ownerModId,
                        "stage" to p.stage.wireName,
                        "verb" to p.verb.wireName,
                        "forceStructures" to p.forceStructures
                    )
                )
            }
            ContentType.SETTINGS_TAB -> {
                val jsonTab = settingsIslandRegistry.findTabGlobally(norm)
                if (jsonTab != null) {
                    return ContentDescriptor(
                        id = jsonTab.id,
                        type = ContentType.SETTINGS_TAB,
                        namespacedId = "${jsonTab.islandId}:${jsonTab.id}",
                        fields = mapOf(
                            "name" to jsonTab.name,
                            "island" to jsonTab.islandId,
                            "sectionCount" to jsonTab.sections.size
                        )
                    )
                }
                val tab = SettingsTabId.fromWireId(norm.substringAfter(':', norm)) ?: return null
                ContentDescriptor(
                    id = tab.wireId,
                    type = ContentType.SETTINGS_TAB,
                    namespacedId = "tessellate:${tab.wireId}",
                    fields = mapOf(
                        "name" to tab.displayName,
                        "island" to "tessellate",
                        "order" to tab.order
                    )
                )
            }
        }
    }

    fun listContent(
        filter: ContentType?,
        engine: TessellateEngine,
        worldgenPipeline: WorldgenPipelineManager,
        settingsIslandRegistry: SettingsIslandRegistry
    ): List<ContentIdentity> {
        val out = ArrayList<ContentIdentity>()
        val types = if (filter != null) listOf(filter) else ContentType.entries
        for (t in types) {
            when (t) {
                ContentType.BLOCK -> BlockRegistry.getAllBlocks().forEach {
                    out.add(ContentIdentity(it.identifier.path, t, it.identifier.toCanonicalString()))
                }
                ContentType.ITEM -> ItemRegistry.getAllItems().forEach {
                    out.add(ContentIdentity(it.identifier.path, t, it.identifier.toCanonicalString()))
                }
                ContentType.RECIPE -> RecipeRegistry.getAllRecipes().forEach {
                    out.add(ContentIdentity(it.identifier.path, t, it.identifier.toCanonicalString()))
                }
                ContentType.ENTITY -> {
                    out.add(ContentIdentity("item_drop", t, "tessellate:item_drop"))
                    out.add(ContentIdentity("player", t, "tessellate:player"))
                }
                ContentType.SOUND -> engine.audioManager.soundRegistry.getRegisteredSoundIds().forEach { sid ->
                    out.add(ContentIdentity(sid.substringAfter(':', sid), t, sid))
                }
                ContentType.ATTRIBUTE -> AttributeRegistry.getAllAttributes().forEach {
                    out.add(ContentIdentity(it.identifier.path, t, it.canonicalKey))
                }
                ContentType.COMMAND -> CommandRegistry.getAllCommands().forEach {
                    out.add(ContentIdentity(it.name, t, "tessellate:${it.name}"))
                }
                ContentType.STRUCTURE -> worldgenPipeline.getAllStructures().forEach {
                    out.add(ContentIdentity(it.structureId.substringAfter(':', it.structureId), t, it.structureId))
                }
                ContentType.WORLDGEN_PASS -> {
                    val passes = (worldgenPipeline.listPasses() as? com.nitrous.tessellate.api.QueryResult.Ok)?.value.orEmpty()
                    passes.forEach {
                        out.add(ContentIdentity(it.id.substringAfter(':', it.id), t, it.id))
                    }
                }
                ContentType.SETTINGS_TAB -> {
                    val seen = HashSet<String>()
                    for (island in settingsIslandRegistry.getAllIslands()) {
                        for (tab in settingsIslandRegistry.getTabsForIsland(island.id)) {
                            val key = "${island.id}:${tab.id}"
                            if (seen.add(key)) {
                                out.add(ContentIdentity(tab.id, t, key))
                            }
                        }
                    }
                    for (tab in SettingsTabId.entries) {
                        val key = "tessellate:${tab.wireId}"
                        if (seen.add(key)) {
                            out.add(ContentIdentity(tab.wireId, t, key))
                        }
                    }
                }
            }
        }
        return out
    }

    // =========================================================================
    // §2.2 Player Attribute Info & Events
    // =========================================================================

    fun attachPlayerAttributeApi(
        table: LuaTable,
        modId: String,
        engine: TessellateEngine,
        eventDispatcher: ModEventDispatcher,
        hasCapability: (String) -> Boolean
    ) {
        table.set("getAttributeInfo", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.PLAYER_ATTRIBUTE_READ)) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.PLAYER_ATTRIBUTE_READ}' required.")
                }
                if (!arg.isstring()) {
                    return queryError(ApiResultCode.INVALID_ARGUMENT.code, "player.getAttributeInfo expects a key string.")
                }
                val key = arg.tojstring().trim()
                val attrs = engine.worldScene.player.attributes
                if (!attrs.hasAttribute(key)) {
                    return queryError(ApiResultCode.INVALID_ARGUMENT.code, "Attribute '$key' not found.")
                }
                val info = attrs.getAttributeInfo(key)
                val modsTbl = LuaTable()
                for ((i, m) in info.modifiers.withIndex()) {
                    modsTbl.set(i + 1, LuaTable().apply {
                        set("id", LuaValue.valueOf(m.id))
                        set("operation", LuaValue.valueOf(m.operation.name.lowercase()))
                        set("value", LuaValue.valueOf(m.value.toDouble()))
                        set("remainingSeconds", m.remainingSeconds?.let { LuaValue.valueOf(it.toDouble()) } ?: LuaValue.NIL)
                    })
                }
                return queryOk(LuaTable().apply {
                    set("key", LuaValue.valueOf(info.key))
                    set("base", LuaValue.valueOf(info.base.toDouble()))
                    set("final", LuaValue.valueOf(info.finalValue.toDouble()))
                    set("modifiers", modsTbl)
                    set("min", LuaValue.valueOf(info.min.toDouble()))
                    set("max", LuaValue.valueOf(info.max.toDouble()))
                })
            }
        })

        table.set("onAttributeChanged", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.PLAYER_EVENT)) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.PLAYER_EVENT}' required."))
                }
                if (!arg1.isstring() || !arg2.isfunction()) {
                    return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "player.onAttributeChanged expects (key, callback)."))
                }
                val ok = eventDispatcher.registerAttributeChanged(modId, arg1.tojstring(), arg2.checkfunction())
                return apiResult(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })
    }

    // =========================================================================
    // §2.3 World Gaps (getDistanceTier, getDimension object, onChunkGenerated, onLodUpdated)
    // =========================================================================

    fun attachWorldGapsApi(
        table: LuaTable,
        modId: String,
        engine: TessellateEngine,
        eventDispatcher: ModEventDispatcher,
        hasCapability: (String) -> Boolean
    ) {
        table.set("getDistanceTier", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                if (!hasCapability(ModCapabilities.WORLD_SIMULATION_READ)) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.WORLD_SIMULATION_READ}' required.")
                }
                if (args.narg() < 3 || !args.arg(1).isnumber() || !args.arg(2).isnumber() || !args.arg(3).isnumber()) {
                    return queryError(ApiResultCode.INVALID_ARGUMENT.code, "world.getDistanceTier expects (x, y, z).")
                }
                val x = args.arg(1).todouble()
                val y = args.arg(2).todouble()
                val z = args.arg(3).todouble()
                val s = engine.currentSettings
                val p = engine.worldScene.player
                val value = computeDistanceTierValue(
                    x = x,
                    y = y,
                    z = z,
                    playerX = p.posX,
                    playerY = p.posY,
                    playerZ = p.posZ,
                    renderDistanceChunks = s.renderDistance,
                    layer2DistanceChunks = s.layer2DistanceChunks,
                    layer3DistanceChunks = s.layer3DistanceChunks,
                    distantViewDistanceChunks = s.distantViewDistanceChunks,
                    lodRotEnabled = s.lodRotEnabled,
                    distantViewEnabled = s.distantViewEnabled,
                    returnFormat = s.distanceTierReturnFormat
                )
                return when (value) {
                    is Int -> queryOk(LuaValue.valueOf(value))
                    is String -> queryOk(LuaValue.valueOf(value))
                    else -> queryOk(LuaValue.valueOf(value.toString()))
                }
            }
        })

        // TDD-035.7a §2.3: { id, buildMin, buildMax }
        table.set("getDimension", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                if (!hasCapability(ModCapabilities.WORLD_SIMULATION_READ)) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.WORLD_SIMULATION_READ}' required.")
                }
                val w = engine.worldScene.world
                return queryOk(LuaTable().apply {
                    set("id", LuaValue.valueOf(w.dimensionId))
                    set("buildMin", LuaValue.valueOf(w.minY))
                    set("buildMax", LuaValue.valueOf(w.maxPlaceableY))
                })
            }
        })

        table.set("onChunkGenerated", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.WORLD_EVENT_CHUNK)) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.WORLD_EVENT_CHUNK}' required."))
                }
                if (!arg.isfunction()) {
                    return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "world.onChunkGenerated expects a function."))
                }
                val ok = eventDispatcher.registerChunkGenerated(modId, arg.checkfunction())
                return apiResult(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })

        table.set("onLodUpdated", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.WORLD_EVENT_CHUNK)) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.WORLD_EVENT_CHUNK}' required."))
                }
                if (!arg.isfunction()) {
                    return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "world.onLodUpdated expects a function."))
                }
                val ok = eventDispatcher.registerLodUpdated(modId, arg.checkfunction())
                return apiResult(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })
    }

    fun computeDistanceTierValue(
        x: Double,
        y: Double,
        z: Double,
        playerX: Double,
        playerY: Double,
        playerZ: Double,
        renderDistanceChunks: Int,
        layer2DistanceChunks: Int,
        layer3DistanceChunks: Int,
        distantViewDistanceChunks: Int,
        lodRotEnabled: Boolean,
        distantViewEnabled: Boolean,
        returnFormat: String
    ): Any {
        val useEnum = returnFormat.trim().equals("enum", ignoreCase = true)
        if (!distantViewEnabled) {
            return if (useEnum) "Disabled" else -1
        }
        val dx = x - playerX
        val dy = y - playerY
        val dz = z - playerZ
        val distBlocks = sqrt(dx * dx + dy * dy + dz * dz).toFloat()
        val thresholds = DistantViewDistances.effectiveLayerThresholdsBlocks(
            renderDistanceChunks = renderDistanceChunks,
            layer2DistanceChunks = layer2DistanceChunks,
            layer3DistanceChunks = layer3DistanceChunks,
            distantViewDistanceChunks = distantViewDistanceChunks,
            lodRotEnabled = lodRotEnabled
        )
        val layer = DistantViewDistances.classifyLayer(distBlocks, thresholds, distantViewEnabled = true)
        return if (useEnum) {
            when (layer) {
                DistantViewLayer.LAYER_1_FULL -> "Layer1"
                DistantViewLayer.LAYER_2_STRIPPED -> "Layer2"
                DistantViewLayer.LAYER_3_LOD -> "Layer3"
                DistantViewLayer.BEYOND -> "Beyond"
            }
        } else {
            when (layer) {
                DistantViewLayer.LAYER_1_FULL -> 1
                DistantViewLayer.LAYER_2_STRIPPED -> 2
                DistantViewLayer.LAYER_3_LOD -> 3
                DistantViewLayer.BEYOND -> 0
            }
        }
    }

    // =========================================================================
    // §2.4 Game Diagnostics (memory + ALL thermal sources + device)
    // =========================================================================

    fun attachGameDiagnosticsApi(
        table: LuaTable,
        engine: TessellateEngine,
        hasCapability: (String) -> Boolean
    ) {
        table.set("getDiagnostics", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                if (!hasCapability(ModCapabilities.GAME_DIAGNOSTICS_READ)) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.GAME_DIAGNOSTICS_READ}' required.")
                }
                val snap = engine.androidMemorySampler.snapshot()
                val memTbl = LuaTable().apply {
                    set("onHeap", LuaValue.valueOf(snap.onHeapBytes.toDouble()))
                    set("offHeap", LuaValue.valueOf(snap.offHeapBytes.toDouble()))
                    set("pss", LuaValue.valueOf(snap.appRamPssBytes.toDouble()))
                    set("rss", LuaValue.valueOf(snap.appRamRssBytes.toDouble()))
                }
                val thermalArr = LuaTable()
                val thermalSources = collectAllThermalSources(engine.appContext)
                for ((i, entry) in thermalSources.withIndex()) {
                    thermalArr.set(i + 1, LuaTable().apply {
                        set("source", LuaValue.valueOf(entry.first))
                        set("status", LuaValue.valueOf(entry.second))
                    })
                }
                val devTbl = LuaTable().apply {
                    set("model", LuaValue.valueOf("${Build.MANUFACTURER} ${Build.MODEL}".trim()))
                    set("gpu", LuaValue.valueOf(engine.backend.rendererInfo.ifBlank { "unknown" }))
                    set("cpuFeatures", LuaValue.valueOf(Build.SUPPORTED_ABIS.joinToString(",")))
                }
                return queryOk(LuaTable().apply {
                    set("memory", memTbl)
                    set("thermal", thermalArr)
                    set("device", devTbl)
                })
            }
        })
    }

    fun collectAllThermalSources(context: Context): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        // 1. Battery thermal status (temperature in tenths of °C)
        try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (intent != null && intent.hasExtra(BatteryManager.EXTRA_TEMPERATURE)) {
                val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
                val tempC = tempTenths / 10.0
                val status = when {
                    tempC >= 45.0 -> "severe"
                    tempC >= 40.0 -> "moderate"
                    tempC >= 36.0 -> "light"
                    else -> "nominal (${tempC}C)"
                }
                out.add("battery" to status)
            } else {
                out.add("battery" to "unavailable")
            }
        } catch (_: Throwable) {
            out.add("battery" to "unavailable")
        }
        // 2. Android PowerManager thermal status (API 29+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                val status = when (pm?.currentThermalStatus) {
                    PowerManager.THERMAL_STATUS_NONE -> "none"
                    PowerManager.THERMAL_STATUS_LIGHT -> "light"
                    PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
                    PowerManager.THERMAL_STATUS_SEVERE -> "severe"
                    PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
                    PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
                    PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
                    else -> "unknown"
                }
                out.add("power_manager" to status)
            } catch (_: Throwable) {
                out.add("power_manager" to "unavailable")
            }
        }
        // 3. Linux thermal zones (/sys/class/thermal/thermal_zone*) when readable
        try {
            val thermalRoot = File("/sys/class/thermal")
            if (thermalRoot.isDirectory) {
                val zones = thermalRoot.listFiles { f -> f.name.startsWith("thermal_zone") }
                    ?.sortedBy { it.name }
                    .orEmpty()
                for (zone in zones.take(12)) {
                    val type = runCatching { File(zone, "type").readText().trim() }.getOrNull().orEmpty()
                    val tempRaw = runCatching { File(zone, "temp").readText().trim().toDoubleOrNull() }.getOrNull()
                    if (type.isNotEmpty() && tempRaw != null) {
                        val tempC = if (tempRaw > 200.0) tempRaw / 1000.0 else tempRaw
                        out.add("zone:$type" to "${"%.1f".format(tempC)}C")
                    }
                }
            }
        } catch (_: Throwable) {
            // Best effort — Android SELinux often hides thermal_zone sysfs nodes
        }
        return out
    }

    // =========================================================================
    // §2.5 Mod getInfo & onConsentChanged
    // =========================================================================

    fun attachModGapsApi(
        table: LuaTable,
        modId: String,
        versionProvider: () -> String,
        effectiveCapabilitiesProvider: () -> Set<String>,
        eventDispatcher: ModEventDispatcher,
        hasCapability: (String) -> Boolean
    ) {
        table.set("getInfo", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                if (!hasCapability(ModCapabilities.MOD_SELF_READ)) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.MOD_SELF_READ}' required.")
                }
                val capsArr = LuaTable()
                val caps = effectiveCapabilitiesProvider().sorted()
                for ((i, cap) in caps.withIndex()) {
                    capsArr.set(i + 1, LuaTable().apply {
                        set("capability", LuaValue.valueOf(cap))
                        set("reach", LuaValue.valueOf(ModCapabilities.reachFor(cap).name.lowercase()))
                        set("tier", LuaValue.valueOf(ModCapabilities.tierFor(cap).name.lowercase()))
                    })
                }
                return queryOk(LuaTable().apply {
                    set("id", LuaValue.valueOf(modId))
                    set("version", LuaValue.valueOf(versionProvider()))
                    set("identity", LuaValue.valueOf(modId)) // TDD-035.7a §2.5: identity = mod ID
                    set("capabilities", capsArr)
                })
            }
        })

        table.set("onConsentChanged", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.MOD_SELF_READ)) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.MOD_SELF_READ}' required."))
                }
                if (!arg.isfunction()) {
                    return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "mod.onConsentChanged expects a function."))
                }
                val ok = eventDispatcher.registerConsentChanged(modId, arg.checkfunction())
                return apiResult(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })
    }

    // =========================================================================
    // §2.6 Worldgen Gaps (getChunkRevision, invalidateLod, onLodInvalidated)
    // =========================================================================

    fun attachWorldgenGapsApi(
        table: LuaTable,
        modId: String,
        engine: TessellateEngine,
        eventDispatcher: ModEventDispatcher,
        hasCapability: (String) -> Boolean
    ) {
        table.set("getChunkRevision", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.WORLDGEN_QUERY)) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.WORLDGEN_QUERY}' required.")
                }
                if (!arg1.isnumber() || !arg2.isnumber()) {
                    return queryError(ApiResultCode.INVALID_ARGUMENT.code, "worldgen.getChunkRevision expects (x, z).")
                }
                val cx = arg1.toint()
                val cz = arg2.toint()
                val queueRev = engine.worldScene.worldRenderer.lodRegenerationQueue.getLatestRevision(cx, cz)
                val worldChunk = engine.worldScene.world.getChunk(cx.toLong(), 0L, cz.toLong())
                val rev = maxOf(queueRev, worldChunk?.meshDirtyEpoch ?: 0L)
                return queryOk(LuaValue.valueOf(rev.toDouble()))
            }
        })

        table.set("invalidateLod", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.WORLDGEN_LOD_INVALIDATE)) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.WORLDGEN_LOD_INVALIDATE}' required."))
                }
                if (!arg1.isnumber() || !arg2.isnumber()) {
                    return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "worldgen.invalidateLod expects (x, z)."))
                }
                val cx = arg1.toint()
                val cz = arg2.toint()
                engine.worldScene.worldRenderer.lodRegenerationQueue.invalidateColumn(cx, cz)
                return apiResult(ApiResult.OK)
            }
        })

        table.set("onLodInvalidated", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.WORLDGEN_EVENT)) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.WORLDGEN_EVENT}' required."))
                }
                if (!arg.isfunction()) {
                    return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "worldgen.onLodInvalidated expects a function."))
                }
                val ok = eventDispatcher.registerLodInvalidated(modId, arg.checkfunction())
                return apiResult(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })
    }

    // =========================================================================
    // §2.7 Addon info.get(targetModId)
    // =========================================================================

    fun attachAddonInfoApi(
        addonTable: LuaTable,
        modId: String,
        addonManager: AddonManager
    ) {
        val infoTable = LuaTable()
        infoTable.set("get", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!arg.isstring()) {
                    return queryError(ApiResultCode.INVALID_ARGUMENT.code, "addon.info.get expects targetModId string.")
                }
                val targetModId = arg.tojstring().trim()
                return when (val r = addonManager.getAddonInfo(modId, targetModId)) {
                    is com.nitrous.tessellate.api.QueryResult.Err -> queryError(r.code, r.detail)
                    is com.nitrous.tessellate.api.QueryResult.Ok -> {
                        val hooksArr = LuaTable()
                        for ((i, h) in r.value.hooks.withIndex()) {
                            hooksArr.set(i + 1, LuaTable().apply {
                                set("namespace", LuaValue.valueOf(h.namespace))
                                set("hookName", LuaValue.valueOf(h.hookName))
                            })
                        }
                        val addonsArr = LuaTable()
                        for ((i, a) in r.value.addons.withIndex()) {
                            val capsArr = LuaTable()
                            for ((j, c) in a.capabilities.withIndex()) capsArr.set(j + 1, LuaValue.valueOf(c))
                            addonsArr.set(i + 1, LuaTable().apply {
                                set("modId", LuaValue.valueOf(a.modId))
                                set("active", LuaValue.valueOf(a.active))
                                set("capabilities", capsArr)
                            })
                        }
                        queryOk(LuaTable().apply {
                            set("targetModId", LuaValue.valueOf(r.value.targetModId))
                            set("hooks", hooksArr)
                            set("addons", addonsArr)
                        })
                    }
                }
            }
        })
        addonTable.set("info", infoTable)
    }

    // =========================================================================
    // §2.8 Settings Island API (Lua table & JSON string share identical schema)
    // =========================================================================

    fun attachSettingsIslandApi(
        table: LuaTable,
        modId: String,
        registry: SettingsIslandRegistry,
        eventDispatcher: ModEventDispatcher,
        hasCapability: (String) -> Boolean
    ) {
        table.set("registerIsland", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.SETTINGS_ISLAND_REGISTER)) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.SETTINGS_ISLAND_REGISTER}' required."))
                }
                val jsonStr = when {
                    arg.istable() -> luaValueToJson(arg).toString()
                    arg.isstring() -> arg.tojstring()
                    else -> return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "settings.registerIsland expects a table or JSON string."))
                }
                val model = SettingsIslandLoader.parseIslandJson(jsonStr, defaultId = modId, ownerModId = modId)
                    ?: return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Invalid settings island schema."))
                registry.registerIsland(model.copy(ownerModId = modId))
                return apiResult(ApiResult.OK)
            }
        })

        table.set("registerTab", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.SETTINGS_ISLAND_REGISTER)) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.SETTINGS_ISLAND_REGISTER}' required."))
                }
                val jsonStr = when {
                    arg.istable() -> luaValueToJson(arg).toString()
                    arg.isstring() -> arg.tojstring()
                    else -> return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "settings.registerTab expects a table or JSON string."))
                }
                val tab = SettingsIslandLoader.parseTabJson(jsonStr, defaultIslandId = modId)
                    ?: return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Invalid settings tab schema."))
                val targetIsland = registry.getIsland(tab.islandId)
                if (targetIsland != null && !targetIsland.ownerModId.equals(modId, ignoreCase = true)) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, "Mod '$modId' cannot register tab in island '${tab.islandId}' owned by '${targetIsland.ownerModId}'."))
                }
                registry.registerTab(tab)
                return apiResult(ApiResult.OK)
            }
        })

        table.set("getIsland", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.SETTINGS_ISLAND_READ)) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.SETTINGS_ISLAND_READ}' required.")
                }
                val targetId = if (arg.isnil()) modId else arg.checkjstring().trim()
                val island = registry.getIsland(targetId)
                    ?: return queryError(SettingsCode.ISLAND_NOT_FOUND.code, "Settings island '$targetId' not found.")
                val tabsArr = LuaTable()
                for ((i, t) in registry.getTabsForIsland(island.id).withIndex()) {
                    tabsArr.set(i + 1, LuaTable().apply {
                        set("id", LuaValue.valueOf(t.id))
                        set("name", LuaValue.valueOf(t.name))
                        set("sectionCount", LuaValue.valueOf(t.sections.size))
                    })
                }
                val orderArr = LuaTable()
                for ((i, tid) in island.tabOrder.withIndex()) orderArr.set(i + 1, LuaValue.valueOf(tid))
                return queryOk(LuaTable().apply {
                    set("id", LuaValue.valueOf(island.id))
                    set("name", LuaValue.valueOf(island.name))
                    set("icon", LuaValue.valueOf(island.icon))
                    set("color", LuaValue.valueOf(island.color))
                    set("color2", LuaValue.valueOf(island.color2))
                    set("gradientStyle", LuaValue.valueOf(island.gradientStyle.wireName))
                    set("animated", LuaValue.valueOf(island.animated))
                    set("tabOrder", orderArr)
                    set("tabs", tabsArr)
                })
            }
        })

        table.set("onIslandChanged", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.SETTINGS_ISLAND_READ)) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.SETTINGS_ISLAND_READ}' required."))
                }
                if (!arg.isfunction()) {
                    return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "settings.onIslandChanged expects a function."))
                }
                val ok = eventDispatcher.registerIslandChanged(modId, arg.checkfunction())
                return apiResult(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })
    }

    // =========================================================================
    // §2.9 Audio Gaps (getVoiceTier, onVoiceTierChanged, onAtcCull)
    // =========================================================================

    fun attachAudioGapsApi(
        table: LuaTable,
        modId: String,
        audioManager: AudioManager,
        eventDispatcher: ModEventDispatcher,
        hasCapability: (String) -> Boolean
    ) {
        table.set("getVoiceTier", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                if (!hasCapability(ModCapabilities.AUDIO_QUERY)) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.AUDIO_QUERY}' required.")
                }
                return queryOk(LuaValue.valueOf(audioManager.voiceTieringSystem.activeTier.ordinal))
            }
        })

        table.set("onVoiceTierChanged", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.AUDIO_EVENT)) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.AUDIO_EVENT}' required."))
                }
                if (!arg.isfunction()) {
                    return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "audio.onVoiceTierChanged expects a function."))
                }
                val ok = eventDispatcher.registerVoiceTierChanged(modId, arg.checkfunction())
                return apiResult(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })

        table.set("onAtcCull", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.AUDIO_EVENT)) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.AUDIO_EVENT}' required."))
                }
                if (!arg.isfunction()) {
                    return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "audio.onAtcCull expects a function."))
                }
                val ok = eventDispatcher.registerAtcCull(modId, arg.checkfunction())
                return apiResult(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })
    }

    // =========================================================================
    // §2.10 Engine Diagnostics (Engine tier + engine mod type)
    // =========================================================================

    fun buildEngineTable(
        modId: String,
        engine: TessellateEngine,
        modTypeProvider: () -> ModType,
        hasCapability: (String) -> Boolean
    ): LuaTable {
        val table = LuaTable()
        table.set("getDiagnostics", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                if (modTypeProvider() != ModType.ENGINE) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, "Engine mod type required for engine.getDiagnostics.")
                }
                if (!hasCapability(ModCapabilities.ENGINE_DIAGNOSTICS_READ)) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.ENGINE_DIAGNOSTICS_READ}' required.")
                }
                val w = engine.worldScene.world
                val snap = engine.androidMemorySampler.snapshot()
                val lodQueue = engine.worldScene.worldRenderer.lodRegenerationQueue
                return queryOk(LuaTable().apply {
                    set("tickCost", LuaTable().apply {
                        set("currentTps", LuaValue.valueOf(w.tickScheduler.currentTps))
                        set("targetTps", LuaValue.valueOf(w.tickScheduler.targetTps))
                        set("lastChunkGenMs", LuaValue.valueOf(w.lastChunkGenMs.toDouble()))
                        set("isThrottled", LuaValue.valueOf(w.tickScheduler.isThrottled))
                    })
                    set("subsystemMemory", LuaTable().apply {
                        set("onHeapBytes", LuaValue.valueOf(snap.onHeapBytes.toDouble()))
                        set("offHeapBytes", LuaValue.valueOf(snap.offHeapBytes.toDouble()))
                        set("pssBytes", LuaValue.valueOf(snap.appRamPssBytes.toDouble()))
                        set("rssBytes", LuaValue.valueOf(snap.appRamRssBytes.toDouble()))
                        set("lodCachedChunks", LuaValue.valueOf(lodQueue.cachedCount()))
                        set("lodPendingChunks", LuaValue.valueOf(lodQueue.pendingCount()))
                    })
                })
            }
        })
        return table
    }

    // =========================================================================
    // §2.11 Files Gaps (`files.list`, `files.delete`)
    // =========================================================================

    fun buildFilesTable(
        modId: String,
        authorizer: ModFilesystemAuthorizer,
        hasCapability: (String) -> Boolean
    ): LuaTable {
        val table = LuaTable()

        table.set("list", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.FILES_IO)) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.FILES_IO}' required.")
                }
                val dirPath = if (arg.isnil()) "" else arg.checkjstring()
                val auth = authorizer.authorize(
                    modId = modId,
                    operation = ModFsOperation.READ,
                    rawPath = dirPath,
                    hasCapability = hasCapability
                )
                if (!auth.allowed) {
                    return queryError(ApiResultCode.NO_PERMISSION.code, auth.denialReason ?: "Permission Denied.")
                }
                val dir = auth.resolvedRealPath.toFile()
                if (!dir.exists() || !dir.isDirectory) {
                    return queryError(ApiResultCode.INVALID_ARGUMENT.code, "Directory '$dirPath' not found.")
                }
                val arr = LuaTable()
                val entries = dir.listFiles()?.sortedBy { it.name }.orEmpty()
                for ((i, f) in entries.withIndex()) {
                    arr.set(i + 1, f.name.let { LuaValue.valueOf(it) })
                }
                return queryOk(arr)
            }
        })

        table.set("delete", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.FILES_IO)) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.FILES_IO}' required."))
                }
                if (!arg.isstring()) {
                    return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "files.delete expects a path string."))
                }
                val path = arg.tojstring()
                val auth = authorizer.authorize(
                    modId = modId,
                    operation = ModFsOperation.DELETE,
                    rawPath = path,
                    hasCapability = hasCapability
                )
                if (!auth.allowed) {
                    return apiResult(ApiResult.of(ApiResultCode.NO_PERMISSION, auth.denialReason ?: "Permission Denied."))
                }
                val target = auth.resolvedRealPath.toFile()
                if (!target.exists()) {
                    return apiResult(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "File '$path' not found."))
                }
                return if (target.delete()) {
                    apiResult(ApiResult.OK)
                } else {
                    apiResult(ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Failed to delete '$path'."))
                }
            }
        })

        return table
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun identityToLua(identity: ContentIdentity): LuaTable = LuaTable().apply {
        set("id", LuaValue.valueOf(identity.id))
        set("type", LuaValue.valueOf(identity.type.wireName))
        set("namespacedId", LuaValue.valueOf(identity.namespacedId))
    }

    private fun descriptorToLua(desc: ContentDescriptor, toLuaValue: (Any?) -> LuaValue): LuaTable = LuaTable().apply {
        set("id", LuaValue.valueOf(desc.id))
        set("type", LuaValue.valueOf(desc.type.wireName))
        set("namespacedId", LuaValue.valueOf(desc.namespacedId))
        for ((k, v) in desc.fields) {
            set(k, toLuaValue(v))
        }
    }

    private fun luaValueToJson(value: LuaValue): Any {
        return when {
            value.isboolean() -> value.toboolean()
            value.isint() -> value.toint()
            value.isnumber() -> value.todouble()
            value.isstring() -> value.tojstring()
            value.istable() -> {
                val tbl = value.checktable()
                val keys = tbl.keys()
                val isArray = keys.isNotEmpty() && keys.all { it.isint() } && tbl.length() == keys.size
                if (isArray) {
                    val arr = JSONArray()
                    for (i in 1..tbl.length()) {
                        arr.put(luaValueToJson(tbl.get(i)))
                    }
                    arr
                } else {
                    val obj = JSONObject()
                    for (k in keys) {
                        obj.put(k.tojstring(), luaValueToJson(tbl.get(k)))
                    }
                    obj
                }
            }
            else -> JSONObject.NULL
        }
    }

    private fun apiResult(result: ApiResult): LuaTable = LuaTable().apply {
        set("code", LuaValue.valueOf(result.code))
        set("ok", LuaValue.valueOf(result.isOk))
        if (result.detail != null) set("detail", LuaValue.valueOf(result.detail))
    }

    private fun queryOk(data: LuaValue): LuaTable = LuaTable().apply {
        set("ok", LuaValue.TRUE)
        set("code", LuaValue.valueOf(ApiResultCode.OK.code))
        set("data", data)
    }

    private fun queryError(code: Int, detail: String?): LuaTable = LuaTable().apply {
        set("ok", LuaValue.FALSE)
        set("code", LuaValue.valueOf(code))
        if (detail != null) set("detail", LuaValue.valueOf(detail))
    }
}
