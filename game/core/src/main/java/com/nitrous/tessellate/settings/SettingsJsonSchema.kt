package com.nitrous.tessellate.settings

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Gradient styles supported by Settings Islands (TDD-035.7a §3).
 */
enum class IslandGradientStyle(val wireName: String) {
    LINEAR("linear"),
    RADIAL("radial"),
    VERTICAL("vertical"),
    DIAGONAL("diagonal");

    companion object {
        fun fromWireName(raw: String?): IslandGradientStyle {
            val clean = raw?.trim()?.lowercase() ?: return LINEAR
            return entries.firstOrNull { it.wireName == clean } ?: LINEAR
        }
    }
}

/**
 * Verbose Settings-as-JSON island schema (TDD-035.7a §3).
 *
 * When [color2] is non-empty, the island renders a gradient using [gradientStyle].
 * When [animated] is true, the gradient slowly animates at a fixed engine speed.
 * [tabOrder] is optional; when omitted/empty, tabs follow read order.
 */
data class SettingsIslandModel(
    val id: String,
    val name: String,
    val icon: String = "",
    val color: String = "#40E0D0",
    val color2: String = "",
    val gradientStyle: IslandGradientStyle = IslandGradientStyle.LINEAR,
    val animated: Boolean = false,
    val tabOrder: List<String> = emptyList(),
    val ownerModId: String = "tessellate"
) {
    val hasGradient: Boolean
        get() = color2.isNotBlank()
}

data class SettingOptionModel(
    val value: String,
    val label: String
)

/**
 * Single setting entry inside a Settings-as-JSON section.
 * Accepts all canonical 035.7a control types:
 * `toggle`, `slider`, `cycling`, `dropdown`, `textField`, `variance`, `keybind`, `colorPicker`,
 * plus action `button` for existing vanilla utility triggers.
 */
data class SettingEntryModel(
    val id: String,
    val name: String,
    val type: String,
    val defaultValue: Any?,
    val description: String = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
    val performanceImpact: SettingImpact = SettingImpact.Variable,
    val memoryImpact: SettingImpact = SettingImpact.Variable,
    val thermalImpact: SettingImpact = SettingImpact.Variable,
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
    val options: List<SettingOptionModel> = emptyList(),
    val subtype: String? = null,
    val extra: Map<String, Any?> = emptyMap()
) {
    val normalizedControlType: SettingControlType?
        get() = SettingControlType.fromWireName(
            when (type.trim().lowercase()) {
                "textfield", "text_field" -> "text_field"
                "colorpicker", "color_picker" -> "color_picker"
                else -> type
            }
        )
}

data class SettingSectionModel(
    val id: String,
    val name: String,
    val settings: List<SettingEntryModel> = emptyList()
)

data class SettingTabModel(
    val id: String,
    val name: String,
    val islandId: String = "tessellate",
    val sections: List<SettingSectionModel> = emptyList()
)

/**
 * Stringified impact codec for Settings-as-JSON (TDD-035.7a §3).
 *
 * Parses:
 * - `"varies"` / `"variable"` -> [SettingImpact.Variable]
 * - `"min,max"` -> [SettingImpact.Range](min, max)
 * - `"n"` (single number) -> [SettingImpact.Range](n, n)
 * - `{ "min": x, "max": y }` map -> [SettingImpact.Range](x, y)
 * - numeric literal -> [SettingImpact.Range](n, n)
 */
object SettingImpactJsonCodec {

    fun parse(raw: Any?): SettingImpact? {
        return when (raw) {
            null -> null
            is SettingImpact -> raw
            is String -> parseString(raw)
            is Number -> {
                val d = raw.toDouble()
                if (!d.isFinite() || d % 1.0 != 0.0) return null
                val i = d.toInt()
                if (i !in ImpactLadder.MIN_INDEX..ImpactLadder.MAX_INDEX) return null
                SettingImpact.Range(i, i)
            }
            is Map<*, *> -> {
                val minRaw = raw["min"] ?: raw["minLabel"]
                val maxRaw = raw["max"] ?: raw["maxLabel"]
                if (minRaw is String && (minRaw.equals("varies", true) || minRaw.equals("variable", true))) {
                    return SettingImpact.Variable
                }
                val lo = (minRaw as? Number)?.toDouble() ?: (minRaw as? String)?.trim()?.toDoubleOrNull() ?: return null
                val hi = (maxRaw as? Number)?.toDouble() ?: (maxRaw as? String)?.trim()?.toDoubleOrNull() ?: lo
                if (!lo.isFinite() || !hi.isFinite() || lo % 1.0 != 0.0 || hi % 1.0 != 0.0) return null
                val loI = lo.toInt()
                val hiI = hi.toInt()
                if (loI !in ImpactLadder.MIN_INDEX..ImpactLadder.MAX_INDEX || hiI !in ImpactLadder.MIN_INDEX..ImpactLadder.MAX_INDEX) return null
                SettingImpact.Range(loI, hiI)
            }
            else -> null
        }
    }

    fun parseString(raw: String): SettingImpact? {
        val clean = raw.trim()
        if (clean.isEmpty()) return null
        if (clean.equals("varies", ignoreCase = true) || clean.equals("variable", ignoreCase = true)) {
            return SettingImpact.Variable
        }
        val commaIdx = clean.indexOf(',')
        if (commaIdx >= 0) {
            val loStr = clean.substring(0, commaIdx).trim()
            val hiStr = clean.substring(commaIdx + 1).trim()
            val lo = loStr.toIntOrNull() ?: return null
            val hi = hiStr.toIntOrNull() ?: return null
            if (lo !in ImpactLadder.MIN_INDEX..ImpactLadder.MAX_INDEX || hi !in ImpactLadder.MIN_INDEX..ImpactLadder.MAX_INDEX) return null
            return SettingImpact.Range(lo, hi)
        }
        val single = clean.toIntOrNull() ?: return null
        if (single !in ImpactLadder.MIN_INDEX..ImpactLadder.MAX_INDEX) return null
        return SettingImpact.Range(single, single)
    }

    fun format(impact: SettingImpact): String = when (impact) {
        is SettingImpact.Variable -> "varies"
        is SettingImpact.Range -> if (impact.safeMin == impact.safeMax) {
            impact.safeMin.toString()
        } else {
            "${impact.safeMin},${impact.safeMax}"
        }
    }

    fun validateControlType(rawType: String): Boolean {
        return when (rawType.trim().lowercase()) {
            "toggle", "slider", "cycling", "dropdown",
            "textfield", "text_field", "variance", "keybind",
            "colorpicker", "color_picker", "button" -> true
            else -> false
        }
    }
}

/**
 * Pure-JVM registry for Settings-as-JSON islands and tabs (TDD-035.7a §2.8 & §3).
 * Tracks registration order so omitting [SettingsIslandModel.tabOrder] preserves read order.
 */
class SettingsIslandRegistry {
    private val lock = Any()
    private val islands = LinkedHashMap<String, SettingsIslandModel>()
    private val tabsByIsland = LinkedHashMap<String, LinkedHashMap<String, SettingTabModel>>()
    private val changeListeners = CopyOnWriteArrayList<(islandId: String, eventKind: String) -> Unit>()
    private val listenerCount = AtomicInteger(0)

    fun registerIsland(island: SettingsIslandModel): SettingsIslandModel {
        val normId = normalizeKey(island.id.ifBlank { island.ownerModId })
        val stored = island.copy(
            id = normId,
            ownerModId = normalizeKey(island.ownerModId.ifBlank { normId }),
            color = island.color.trim().ifEmpty { "#40E0D0" },
            color2 = island.color2.trim(),
            tabOrder = island.tabOrder.map { normalizeKey(it) }.filter { it.isNotEmpty() }
        )
        synchronized(lock) {
            islands[normId] = stored
            tabsByIsland.getOrPut(normId) { LinkedHashMap() }
        }
        notifyChanged(normId, "island_registered")
        return stored
    }

    fun registerTab(tab: SettingTabModel): SettingTabModel {
        val normIsland = normalizeKey(tab.islandId.ifBlank { "tessellate" })
        val normTabId = normalizeKey(tab.id)
        val stored = tab.copy(id = normTabId, islandId = normIsland)
        synchronized(lock) {
            val map = tabsByIsland.getOrPut(normIsland) { LinkedHashMap() }
            map[normTabId] = stored
        }
        notifyChanged(normIsland, "tab_registered")
        return stored
    }

    fun getIsland(idOrModId: String): SettingsIslandModel? {
        val norm = normalizeKey(idOrModId)
        return synchronized(lock) { islands[norm] }
    }

    fun getAllIslands(): List<SettingsIslandModel> = synchronized(lock) {
        islands.values.toList()
    }

    /**
     * Returns tabs for [idOrModId] ordered by [SettingsIslandModel.tabOrder] if provided,
     * otherwise strictly in registration (read) order. Any tabs not listed in `tabOrder`
     * are appended after the explicitly ordered tabs in read order.
     */
    fun getTabsForIsland(idOrModId: String): List<SettingTabModel> {
        val norm = normalizeKey(idOrModId)
        return synchronized(lock) {
            val tabMap = tabsByIsland[norm] ?: return@synchronized emptyList()
            val island = islands[norm]
            val explicitOrder = island?.tabOrder.orEmpty()
            if (explicitOrder.isEmpty()) {
                return@synchronized tabMap.values.toList()
            }
            val result = ArrayList<SettingTabModel>(tabMap.size)
            val seen = HashSet<String>(tabMap.size)
            for (tid in explicitOrder) {
                val tab = tabMap[tid]
                if (tab != null && seen.add(tid)) {
                    result.add(tab)
                }
            }
            for ((tid, tab) in tabMap) {
                if (seen.add(tid)) {
                    result.add(tab)
                }
            }
            result
        }
    }

    fun getTab(islandId: String, tabId: String): SettingTabModel? {
        val normIsland = normalizeKey(islandId)
        val normTab = normalizeKey(tabId)
        return synchronized(lock) { tabsByIsland[normIsland]?.get(normTab) }
    }

    fun findTabGlobally(tabId: String): SettingTabModel? {
        val normTab = normalizeKey(tabId)
        return synchronized(lock) {
            tabsByIsland["tessellate"]?.get(normTab)
                ?: tabsByIsland.values.firstNotNullOfOrNull { it[normTab] }
        }
    }

    fun addChangeListener(listener: (islandId: String, eventKind: String) -> Unit): Boolean {
        if (listenerCount.get() >= MAX_LISTENERS) return false
        changeListeners.add(listener)
        listenerCount.incrementAndGet()
        return true
    }

    fun clear() {
        synchronized(lock) {
            islands.clear()
            tabsByIsland.clear()
        }
    }

    fun unregisterMod(modId: String) {
        val norm = normalizeKey(modId)
        if (norm == "tessellate") return
        val removed = synchronized(lock) {
            val hadIsland = islands.remove(norm) != null
            val hadTabs = tabsByIsland.remove(norm) != null
            hadIsland || hadTabs
        }
        if (removed) {
            notifyChanged(norm, "island_removed")
        }
    }

    private fun notifyChanged(islandId: String, kind: String) {
        if (listenerCount.get() == 0) return
        for (l in changeListeners) {
            try {
                l(islandId, kind)
            } catch (_: Throwable) {
                // Keep registry mutations isolated from listener errors
            }
        }
    }

    private fun normalizeKey(raw: String): String = raw.trim().lowercase()

    companion object {
        const val MAX_LISTENERS = 64
    }
}
