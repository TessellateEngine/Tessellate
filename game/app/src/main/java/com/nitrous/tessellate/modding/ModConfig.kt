package com.nitrous.tessellate.modding

import android.content.Context
import android.util.Log
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.karmi.dom.KarmiJsonArray as JSONArray
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject as JSONObject
import java.io.File
import java.util.Locale

enum class ModConfigValueType {
    BOOLEAN,
    INT,
    FLOAT,
    STRING
}

/**
 * Single configurable entry parsed from a mod's `config.json`.
 */
data class ModConfigEntry(
    val key: String,
    val label: String,
    val type: ModConfigValueType,
    val value: Any,
    val defaultValue: Any,
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
    val description: String? = null
) {
    val hasRange: Boolean
        get() = (type == ModConfigValueType.INT || type == ModConfigValueType.FLOAT) &&
            min != null && max != null && max > min

    fun formatValue(): String {
        return when (type) {
            ModConfigValueType.BOOLEAN -> if ((value as? Boolean) == true) "ON" else "OFF"
            ModConfigValueType.INT -> ((value as? Number)?.toInt() ?: value.toString().toIntOrNull() ?: 0).toString()
            ModConfigValueType.FLOAT -> {
                val d = (value as? Number)?.toDouble() ?: value.toString().toDoubleOrNull() ?: 0.0
                if (kotlin.math.abs(d - d.toLong().toDouble()) < 1e-4) {
                    String.format(Locale.US, "%.1f", d)
                } else {
                    String.format(Locale.US, "%.2f", d).trimEnd('0').trimEnd('.')
                }
            }
            ModConfigValueType.STRING -> value.toString()
        }
    }
}

/**
 * Parses and persists mod `config.json` files cleanly.
 *
 * - Supports flat key-value JSON (`{"enabled": true, "speed": 1.5, "title": "hi"}`)
 *   AND structured schema objects (`{"speed": {"type": "float", "value": 1.5, "min": 0.5, "max": 5.0}}`
 *   or `{"entries": [...]}`).
 * - Folder mods write directly back to `<modDir>/config.json` (preserving schema metadata when present).
 * - `.zip` and `.tmod` archive mods NEVER extract or mutate the archive; overrides persist to
 *   `files/mods_config/<modId>.json` and overlay archive defaults on load.
 */
object ModConfigStore {

    private const val TAG = "ModConfigStore"
    const val MODS_CONFIG_DIR_NAME = "mods_config"

    fun resolveArchiveOverrideFile(context: Context, modId: String): File {
        val safeId = modId.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "mod" }
        val dir = File(WorldSaveManager.getBaseFilesDir(context), MODS_CONFIG_DIR_NAME)
        return File(dir, "$safeId.json")
    }

    fun parseConfigEntries(jsonText: String?): List<ModConfigEntry> {
        if (jsonText.isNullOrBlank()) return emptyList()
        return try {
            val root = JSONObject(jsonText.trim())
            val result = mutableListOf<ModConfigEntry>()

            val entriesArray = root.optJSONArray("entries")
            if (entriesArray != null) {
                for (i in 0 until entriesArray.length()) {
                    val obj = entriesArray.optJSONObject(i) ?: continue
                    val key = obj.optString("key").trim()
                    if (key.isEmpty()) continue
                    parseStructuredEntry(key, obj)?.let { result.add(it) }
                }
                return result
            }

            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val raw = root.opt(key) ?: continue
                if (raw == JSONObject.NULL) continue
                when (raw) {
                    is JSONObject -> parseStructuredEntry(key, raw)?.let { result.add(it) }
                    is JSONArray -> {
                        result.add(
                            ModConfigEntry(
                                key = key,
                                label = prettifyKey(key),
                                type = ModConfigValueType.STRING,
                                value = raw.toString(),
                                defaultValue = raw.toString()
                            )
                        )
                    }
                    is Boolean -> {
                        result.add(
                            ModConfigEntry(
                                key = key,
                                label = prettifyKey(key),
                                type = ModConfigValueType.BOOLEAN,
                                value = raw,
                                defaultValue = raw
                            )
                        )
                    }
                    is Int, is Long -> {
                        val intVal = (raw as Number).toInt()
                        result.add(
                            ModConfigEntry(
                                key = key,
                                label = prettifyKey(key),
                                type = ModConfigValueType.INT,
                                value = intVal,
                                defaultValue = intVal
                            )
                        )
                    }
                    is Float, is Double -> {
                        val dblVal = (raw as Number).toDouble()
                        result.add(
                            ModConfigEntry(
                                key = key,
                                label = prettifyKey(key),
                                type = ModConfigValueType.FLOAT,
                                value = dblVal,
                                defaultValue = dblVal
                            )
                        )
                    }
                    else -> {
                        val strVal = raw.toString()
                        result.add(
                            ModConfigEntry(
                                key = key,
                                label = prettifyKey(key),
                                type = ModConfigValueType.STRING,
                                value = strVal,
                                defaultValue = strVal
                            )
                        )
                    }
                }
            }
            result
        } catch (t: Throwable) {
            Log.w(TAG, "Failed parsing config.json", t)
            emptyList()
        }
    }

    fun loadMergedConfig(context: Context, mod: LoadedMod): List<ModConfigEntry> {
        val baseEntries = parseConfigEntries(mod.configJsonText)
        if (baseEntries.isEmpty()) return emptyList()

        val overrideJson: String? = when (mod.format) {
            ModPackageFormat.FOLDER -> {
                val f = File(mod.sourceFile, ModScanner.CONFIG_JSON_NAME)
                if (f.isFile) f.readText(Charsets.UTF_8) else null
            }
            ModPackageFormat.ZIP, ModPackageFormat.TMOD -> {
                val f = resolveArchiveOverrideFile(context, mod.manifest.id)
                if (f.isFile) f.readText(Charsets.UTF_8) else null
            }
        }
        if (overrideJson.isNullOrBlank()) return baseEntries

        return try {
            val overrideObj = JSONObject(overrideJson.trim())
            baseEntries.map { entry ->
                if (!overrideObj.has(entry.key)) {
                    entry
                } else {
                    val rawVal = overrideObj.opt(entry.key)
                    val actualRaw = if (rawVal is JSONObject && rawVal.has("value")) {
                        rawVal.opt("value")
                    } else {
                        rawVal
                    }
                    val coerced = coerceValue(entry, actualRaw)
                    entry.copy(value = coerced)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed loading config override for ${mod.manifest.id}", t)
            baseEntries
        }
    }

    fun saveConfig(context: Context, mod: LoadedMod, entries: List<ModConfigEntry>): Boolean {
        return try {
            val targetFile = when (mod.format) {
                ModPackageFormat.FOLDER -> File(mod.sourceFile, ModScanner.CONFIG_JSON_NAME)
                ModPackageFormat.ZIP, ModPackageFormat.TMOD -> resolveArchiveOverrideFile(context, mod.manifest.id)
            }
            targetFile.parentFile?.mkdirs()

            val existingRaw = mod.configJsonText?.trim()
            val outObj = if (mod.format == ModPackageFormat.FOLDER && !existingRaw.isNullOrEmpty()) {
                try {
                    val root = JSONObject(existingRaw)
                    val entriesArr = root.optJSONArray("entries")
                    if (entriesArr != null) {
                        val byKey = entries.associateBy { it.key }
                        for (i in 0 until entriesArr.length()) {
                            val item = entriesArr.optJSONObject(i) ?: continue
                            val k = item.optString("key")
                            byKey[k]?.let { updated -> item.put("value", updated.value) }
                        }
                        root
                    } else {
                        for (entry in entries) {
                            val existing = root.opt(entry.key)
                            if (existing is JSONObject) {
                                existing.put("value", entry.value)
                            } else {
                                root.put(entry.key, entry.value)
                            }
                        }
                        root
                    }
                } catch (_: Throwable) {
                    buildFlatJson(entries)
                }
            } else {
                buildFlatJson(entries)
            }

            val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
            tmp.writeText(outObj.toString(2), Charsets.UTF_8)
            if (targetFile.exists() && !targetFile.delete()) {
                Log.w(TAG, "Could not replace old config file ${targetFile.name}")
            }
            if (!tmp.renameTo(targetFile)) {
                targetFile.writeText(outObj.toString(2), Charsets.UTF_8)
                tmp.delete()
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed saving config for ${mod.manifest.id}", t)
            false
        }
    }

    private fun buildFlatJson(entries: List<ModConfigEntry>): JSONObject {
        val obj = JSONObject()
        for (entry in entries) {
            obj.put(entry.key, entry.value)
        }
        return obj
    }

    private fun parseStructuredEntry(key: String, obj: JSONObject): ModConfigEntry? {
        val label = obj.optString("label").takeIf { it.isNotBlank() } ?: prettifyKey(key)
        val desc = obj.optString("description").takeIf { it.isNotBlank() }
        val min = if (obj.has("min") && !obj.isNull("min")) obj.optDouble("min") else null
        val max = if (obj.has("max") && !obj.isNull("max")) obj.optDouble("max") else null
        val step = if (obj.has("step") && !obj.isNull("step")) obj.optDouble("step") else null

        val rawValue = when {
            obj.has("value") && !obj.isNull("value") -> obj.opt("value")
            obj.has("default") && !obj.isNull("default") -> obj.opt("default")
            else -> null
        }
        val rawDefault = if (obj.has("default") && !obj.isNull("default")) obj.opt("default") else rawValue

        val explicitType = obj.optString("type").trim().lowercase()
        val type = when (explicitType) {
            "bool", "boolean", "toggle" -> ModConfigValueType.BOOLEAN
            "int", "integer" -> ModConfigValueType.INT
            "float", "double", "number", "slider" -> ModConfigValueType.FLOAT
            "string", "text" -> ModConfigValueType.STRING
            else -> inferType(rawValue ?: rawDefault, min != null || max != null)
        }

        val defaultTyped: Any = when (type) {
            ModConfigValueType.BOOLEAN -> (rawDefault as? Boolean) ?: rawDefault?.toString()?.toBooleanStrictOrNull() ?: false
            ModConfigValueType.INT -> (rawDefault as? Number)?.toInt() ?: rawDefault?.toString()?.toIntOrNull() ?: (min?.toInt() ?: 0)
            ModConfigValueType.FLOAT -> (rawDefault as? Number)?.toDouble() ?: rawDefault?.toString()?.toDoubleOrNull() ?: (min ?: 0.0)
            ModConfigValueType.STRING -> rawDefault?.toString().orEmpty()
        }

        val valTyped: Any = when (type) {
            ModConfigValueType.BOOLEAN -> (rawValue as? Boolean) ?: rawValue?.toString()?.toBooleanStrictOrNull() ?: (defaultTyped as Boolean)
            ModConfigValueType.INT -> {
                val n = (rawValue as? Number)?.toInt() ?: rawValue?.toString()?.toIntOrNull() ?: (defaultTyped as Int)
                if (min != null && max != null && max > min) n.coerceIn(min.toInt(), max.toInt()) else n
            }
            ModConfigValueType.FLOAT -> {
                val d = (rawValue as? Number)?.toDouble() ?: rawValue?.toString()?.toDoubleOrNull() ?: (defaultTyped as Double)
                if (min != null && max != null && max > min) d.coerceIn(min, max) else d
            }
            ModConfigValueType.STRING -> rawValue?.toString() ?: (defaultTyped as String)
        }

        return ModConfigEntry(
            key = key,
            label = label,
            type = type,
            value = valTyped,
            defaultValue = defaultTyped,
            min = min?.takeIf { it.isFinite() },
            max = max?.takeIf { it.isFinite() },
            step = step?.takeIf { it.isFinite() && it > 0.0 },
            description = desc
        )
    }

    private fun inferType(value: Any?, hasBounds: Boolean): ModConfigValueType {
        return when (value) {
            is Boolean -> ModConfigValueType.BOOLEAN
            is Int, is Long -> ModConfigValueType.INT
            is Float, is Double -> ModConfigValueType.FLOAT
            else -> if (hasBounds) ModConfigValueType.FLOAT else ModConfigValueType.STRING
        }
    }

    fun coerceValue(entry: ModConfigEntry, raw: Any?): Any {
        return when (entry.type) {
            ModConfigValueType.BOOLEAN -> (raw as? Boolean) ?: raw?.toString()?.trim()?.lowercase()?.let {
                when (it) {
                    "true", "1", "on", "yes" -> true
                    "false", "0", "off", "no" -> false
                    else -> null
                }
            } ?: (entry.value as? Boolean ?: false)
            ModConfigValueType.INT -> {
                val parsed = (raw as? Number)?.toInt() ?: raw?.toString()?.trim()?.toIntOrNull() ?: (entry.value as? Int ?: 0)
                if (entry.hasRange) parsed.coerceIn(entry.min!!.toInt(), entry.max!!.toInt()) else parsed
            }
            ModConfigValueType.FLOAT -> {
                val parsed = (raw as? Number)?.toDouble() ?: raw?.toString()?.trim()?.toDoubleOrNull() ?: (entry.value as? Double ?: 0.0)
                if (!parsed.isFinite()) return entry.value
                if (entry.hasRange) parsed.coerceIn(entry.min!!, entry.max!!) else parsed
            }
            ModConfigValueType.STRING -> raw?.toString() ?: ""
        }
    }

    private fun prettifyKey(key: String): String {
        return key.split('_', '-', '.')
            .filter { it.isNotBlank() }
            .joinToString(" ") { part ->
                part.replaceFirstChar { ch ->
                    if (ch.isLowerCase()) ch.titlecase(Locale.US) else ch.toString()
                }
            }
            .ifBlank { key }
    }
}
