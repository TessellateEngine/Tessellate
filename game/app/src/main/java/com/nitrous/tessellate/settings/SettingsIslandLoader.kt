package com.nitrous.tessellate.settings

import android.content.Context
import android.util.Log
import com.nitrous.tessellate.karmi.dom.KarmiJsonArray as JSONArray
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject as JSONObject
import java.io.File

/**
 * Loads, parses, and serializes **Settings-as-JSON** islands and tabs (TDD-035.7a §3).
 *
 * - Vanilla files live in `assets/content/settings/`:
 *   `settings_island.json` + the 10 tab JSONs.
 * - Mod islands live in `<modDir>/jsons/settings/` with the exact same schema.
 * - Accepts stringified impacts (`"varies"`, `"min,max"`, `"n"`) AND `{ "min": x, "max": y }`.
 */
object SettingsIslandLoader {
    private const val TAG = "Tessellate.SettingsJson"
    const val VANILLA_ASSET_DIR = "content/settings"
    const val ISLAND_FILE_NAME = "settings_island.json"

    fun loadVanillaInto(context: Context, registry: SettingsIslandRegistry) {
        val am = context.assets
        val files = try {
            am.list(VANILLA_ASSET_DIR)?.toList().orEmpty().sorted()
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to list $VANILLA_ASSET_DIR: ${t.message}")
            return
        }
        val islandJson = files.firstOrNull { it == ISLAND_FILE_NAME }?.let { name ->
            runCatching { am.open("$VANILLA_ASSET_DIR/$name").bufferedReader().use { it.readText() } }.getOrNull()
        }
        if (islandJson != null) {
            parseIslandJson(islandJson, defaultId = "tessellate", ownerModId = "tessellate")
                ?.let { registry.registerIsland(it) }
        }
        for (fileName in files) {
            if (!fileName.endsWith(".json") || fileName == ISLAND_FILE_NAME) continue
            val text = runCatching {
                am.open("$VANILLA_ASSET_DIR/$fileName").bufferedReader().use { it.readText() }
            }.getOrNull() ?: continue
            parseTabJson(text, defaultIslandId = "tessellate")
                ?.let { registry.registerTab(it) }
        }
    }

    fun loadModIslandInto(modId: String, modDir: File, registry: SettingsIslandRegistry): Boolean {
        val settingsDir = File(modDir, "jsons/settings")
        if (!settingsDir.isDirectory) return false
        val files = settingsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.sortedBy { it.name }
            .orEmpty()
        if (files.isEmpty()) return false

        val islandFile = files.firstOrNull { it.name == ISLAND_FILE_NAME }
        val islandModel = if (islandFile != null) {
            runCatching { parseIslandJson(islandFile.readText(), defaultId = modId, ownerModId = modId) }.getOrNull()
        } else {
            SettingsIslandModel(id = modId, name = modId, ownerModId = modId)
        } ?: return false
        registry.registerIsland(islandModel)

        for (file in files) {
            if (file.name == ISLAND_FILE_NAME) continue
            val tab = runCatching { parseTabJson(file.readText(), defaultIslandId = islandModel.id) }.getOrNull()
            if (tab != null) {
                registry.registerTab(tab)
            }
        }
        return true
    }

    fun parseIslandJson(
        jsonString: String,
        defaultId: String = "tessellate",
        ownerModId: String = defaultId
    ): SettingsIslandModel? {
        val obj = runCatching { JSONObject(jsonString) }.getOrNull() ?: return null
        val id = obj.optString("id", defaultId).trim().ifEmpty { defaultId }
        val name = obj.optString("name", id).trim().ifEmpty { id }
        val icon = obj.optString("icon", "").trim()
        val color = obj.optString("color", "#40E0D0").trim().ifEmpty { "#40E0D0" }
        val color2 = obj.optString("color2", "").trim()
        val gradientStyle = IslandGradientStyle.fromWireName(obj.optString("gradientStyle", "linear"))
        val animated = obj.optBoolean("animated", false)
        val tabOrder = ArrayList<String>()
        val arr = obj.optJSONArray("tabOrder")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val tid = arr.optString(i, "").trim().lowercase()
                if (tid.isNotEmpty()) tabOrder.add(tid)
            }
        }
        return SettingsIslandModel(
            id = id,
            name = name,
            icon = icon,
            color = color,
            color2 = color2,
            gradientStyle = gradientStyle,
            animated = animated,
            tabOrder = tabOrder,
            ownerModId = ownerModId
        )
    }

    fun parseTabJson(
        jsonString: String,
        defaultIslandId: String = "tessellate"
    ): SettingTabModel? {
        val obj = runCatching { JSONObject(jsonString) }.getOrNull() ?: return null
        val id = obj.optString("id", "").trim()
        if (id.isEmpty()) return null
        val name = obj.optString("name", id).trim().ifEmpty { id }
        val islandId = obj.optString("island", defaultIslandId).trim().ifEmpty { defaultIslandId }
        val sections = ArrayList<SettingSectionModel>()
        val secArr = obj.optJSONArray("sections")
        if (secArr != null) {
            for (i in 0 until secArr.length()) {
                val secObj = secArr.optJSONObject(i) ?: continue
                parseSectionObject(secObj)?.let { sections.add(it) }
            }
        }
        return SettingTabModel(
            id = id,
            name = name,
            islandId = islandId,
            sections = sections
        )
    }

    private fun parseSectionObject(obj: JSONObject): SettingSectionModel? {
        val id = obj.optString("id", "").trim()
        if (id.isEmpty()) return null
        val name = obj.optString("name", id).trim().ifEmpty { id }
        val settings = ArrayList<SettingEntryModel>()
        val arr = obj.optJSONArray("settings")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val sObj = arr.optJSONObject(i) ?: continue
                parseSettingObject(sObj)?.let { settings.add(it) }
            }
        }
        return SettingSectionModel(id = id, name = name, settings = settings)
    }

    private fun parseSettingObject(obj: JSONObject): SettingEntryModel? {
        val id = obj.optString("id", "").trim()
        val type = obj.optString("type", "").trim()
        if (id.isEmpty() || type.isEmpty() || !SettingImpactJsonCodec.validateControlType(type)) return null
        val name = obj.optString("name", id).trim().ifEmpty { id }
        val desc = obj.optString("description", ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER)
        val defaultVal = if (obj.has("default") && !obj.isNull("default")) obj.get("default") else null
        val perf = parseImpactField(obj, "performanceImpact") ?: SettingImpact.Variable
        val mem = parseImpactField(obj, "memoryImpact") ?: SettingImpact.Variable
        val therm = parseImpactField(obj, "thermalImpact") ?: SettingImpact.Variable
        val min = if (obj.has("min") && !obj.isNull("min")) obj.optDouble("min").takeIf { it.isFinite() } else null
        val max = if (obj.has("max") && !obj.isNull("max")) obj.optDouble("max").takeIf { it.isFinite() } else null
        val step = if (obj.has("step") && !obj.isNull("step")) obj.optDouble("step").takeIf { it.isFinite() } else null
        val subtype = if (obj.has("subtype") && !obj.isNull("subtype")) obj.optString("subtype") else null

        val options = ArrayList<SettingOptionModel>()
        val optArr = obj.optJSONArray("options")
        if (optArr != null) {
            for (i in 0 until optArr.length()) {
                val rawOpt = optArr.opt(i)
                when (rawOpt) {
                    is JSONObject -> {
                        val v = rawOpt.optString("value", "").trim()
                        val l = rawOpt.optString("label", v).trim()
                        if (v.isNotEmpty()) options.add(SettingOptionModel(v, l))
                    }
                    is String -> options.add(SettingOptionModel(rawOpt, rawOpt))
                }
            }
        }

        val knownKeys = setOf(
            "id", "name", "type", "default", "description",
            "performanceImpact", "memoryImpact", "thermalImpact",
            "min", "max", "step", "options", "subtype"
        )
        val extra = LinkedHashMap<String, Any?>()
        val it = obj.keys()
        while (it.hasNext()) {
            val k = it.next()
            if (k !in knownKeys) {
                extra[k] = obj.opt(k)
            }
        }

        return SettingEntryModel(
            id = id,
            name = name,
            type = type,
            defaultValue = defaultVal,
            description = desc,
            performanceImpact = perf,
            memoryImpact = mem,
            thermalImpact = therm,
            min = min,
            max = max,
            step = step,
            options = options,
            subtype = subtype,
            extra = extra
        )
    }

    private fun parseImpactField(obj: JSONObject, key: String): SettingImpact? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return when (val raw = obj.get(key)) {
            is JSONObject -> {
                val map = HashMap<String, Any?>()
                val keys = raw.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k] = raw.opt(k)
                }
                SettingImpactJsonCodec.parse(map)
            }
            else -> SettingImpactJsonCodec.parse(raw)
        }
    }

    fun islandToJson(island: SettingsIslandModel): JSONObject = JSONObject().apply {
        put("id", island.id)
        put("name", island.name)
        put("icon", island.icon)
        put("color", island.color)
        put("color2", island.color2)
        put("gradientStyle", island.gradientStyle.wireName)
        put("animated", island.animated)
        if (island.tabOrder.isNotEmpty()) {
            val arr = JSONArray()
            island.tabOrder.forEach { arr.put(it) }
            put("tabOrder", arr)
        }
    }

    fun tabToJson(tab: SettingTabModel): JSONObject = JSONObject().apply {
        put("id", tab.id)
        put("name", tab.name)
        put("island", tab.islandId)
        val secArr = JSONArray()
        for (sec in tab.sections) {
            val secObj = JSONObject().apply {
                put("id", sec.id)
                put("name", sec.name)
                val setArr = JSONArray()
                for (s in sec.settings) {
                    val sObj = JSONObject().apply {
                        put("id", s.id)
                        put("name", s.name)
                        put("type", s.type)
                        if (s.defaultValue != null) put("default", s.defaultValue)
                        put("description", s.description)
                        put("performanceImpact", SettingImpactJsonCodec.format(s.performanceImpact))
                        put("memoryImpact", SettingImpactJsonCodec.format(s.memoryImpact))
                        put("thermalImpact", SettingImpactJsonCodec.format(s.thermalImpact))
                        s.min?.let { put("min", it) }
                        s.max?.let { put("max", it) }
                        s.step?.let { put("step", it) }
                        s.subtype?.let { put("subtype", it) }
                        if (s.options.isNotEmpty()) {
                            val opts = JSONArray()
                            for (o in s.options) {
                                opts.put(JSONObject().apply {
                                    put("value", o.value)
                                    put("label", o.label)
                                })
                            }
                            put("options", opts)
                        }
                    }
                    setArr.put(sObj)
                }
                put("settings", setArr)
            }
            secArr.put(secObj)
        }
        put("sections", secArr)
    }
}
