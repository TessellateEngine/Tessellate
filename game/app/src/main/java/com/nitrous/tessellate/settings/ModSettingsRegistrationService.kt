package com.nitrous.tessellate.settings

import android.util.Log
import com.nitrous.tessellate.api.ApiResult
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.SettingsCode
import com.nitrous.tessellate.karmi.dom.KarmiJsonArray as JSONArray
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject as JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Metadata for a mod's registered settings island (TDD-035b §2.1).
 */
data class ModSettingsIsland(
    val islandId: String,
    val ownerModId: String,
    val label: String,
    val tabLabels: MutableMap<String, String> = LinkedHashMap()
)

/**
 * Metadata for a registered mod settings section (`tab -> section -> setting`).
 */
data class RegisteredModSection(
    val fullSectionId: String,
    val localSectionId: String,
    val ownerModId: String,
    val label: String,
    val order: Int,
    val vanillaTab: SettingsTabId?,
    val islandId: String?,
    val islandTabName: String?
)

private data class ValidatedModSettingSpec(
    val fullSettingId: String,
    val localSettingId: String,
    val definition: SettingDefinition,
    val referenceId: String,
    val referenceValueType: ReferenceValueType,
    val initialValue: Any?
)

/**
 * Atomic, capability-gated, namespace-isolated mod settings registration service (TDD-035b §2).
 *
 * Guarantees:
 * - Unit is **section** (`tab -> section -> setting`).
 * - Ownership strictly stamped from runtime `callerModId`; JSON `"owner"` ignored & logged on mismatch.
 * - Full IDs normalized once (lowercase, `[a-z0-9_-]`, `:` separator, `<= 128` chars full ID).
 * - Closed 034.5 control set enforced (toggle, slider, cycling, dropdown, text_field, variance, keybind, color_picker).
 * - `registerSection` is strictly atomic: any malformed attached setting rejects the entire section.
 * - Persisted values are bound to the mod's stable identity (never inherited by unrelated replacements).
 */
class ModSettingsRegistrationService(
    private val settingsRegistry: SettingsRegistry,
    private val persistedValuesProvider: () -> Pair<Map<String, String>, Map<String, String>>
) {
    private val lock = Any()
    private val islands = LinkedHashMap<String, ModSettingsIsland>()
    private val sections = LinkedHashMap<String, RegisteredModSection>()
    private val backingValues = ConcurrentHashMap<String, Any?>()
    private val settingsByMod = LinkedHashMap<String, MutableList<String>>()
    private val sectionsByMod = LinkedHashMap<String, MutableList<String>>()

    fun getIsland(islandId: String): ModSettingsIsland? {
        val norm = ModSettingsIdNormalizer.normalizeSegment(islandId) ?: return null
        return synchronized(lock) { islands[norm] }
    }

    fun getAllIslands(): List<ModSettingsIsland> = synchronized(lock) { islands.values.toList() }

    fun getSection(fullOrLocalId: String, ownerModId: String? = null): RegisteredModSection? {
        val key = if (fullOrLocalId.contains(ModSettingsIdNormalizer.SEPARATOR)) {
            ModSettingsIdNormalizer.normalizeFullId(fullOrLocalId)
        } else if (ownerModId != null) {
            ModSettingsIdNormalizer.buildNamespacedId(ownerModId, fullOrLocalId)
        } else {
            null
        } ?: return null
        return synchronized(lock) { sections[key] }
    }

    fun getSectionsForMod(modId: String): List<RegisteredModSection> {
        val norm = ModSettingsIdNormalizer.normalizeSegment(modId) ?: return emptyList()
        return synchronized(lock) {
            sectionsByMod[norm]?.mapNotNull { sections[it] }.orEmpty()
        }
    }

    fun getSettingIdsForMod(modId: String): List<String> {
        val norm = ModSettingsIdNormalizer.normalizeSegment(modId) ?: return emptyList()
        return synchronized(lock) { settingsByMod[norm]?.toList().orEmpty() }
    }

    fun unregisterMod(modId: String) {
        val norm = ModSettingsIdNormalizer.normalizeSegment(modId) ?: return
        synchronized(lock) {
            val secIds = sectionsByMod.remove(norm).orEmpty()
            for (s in secIds) {
                sections.remove(s)
            }
            val setIds = settingsByMod.remove(norm).orEmpty()
            for (s in setIds) {
                backingValues.remove(s)
            }
            islands.remove(norm)
        }
    }

    fun registerSection(
        callerModId: String,
        callerStableIdentity: String,
        sectionJson: String,
        hasOwnCap: () -> Boolean,
        hasVanillaCap: () -> Boolean
    ): ApiResult {
        val normModId = ModSettingsIdNormalizer.normalizeSegment(callerModId)
            ?: return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Invalid caller mod ID '$callerModId'.")

        val obj = try {
            JSONObject(sectionJson)
        } catch (t: Throwable) {
            return ApiResult.of(SettingsCode.INVALID_SECTION, "Malformed section JSON: ${t.message}")
        }

        logIfSpoofedOwner(obj, normModId, "section")

        val rawTab = obj.optString("tab", "").trim()
        val rawIsland = obj.optString("island", "").trim()
        val rawIslandTab = obj.optString("islandTab", obj.optString("island_tab", "")).trim()
        val rawIslandLabel = obj.optString("islandLabel", obj.optString("island_label", normModId)).trim()

        val vanillaTab: SettingsTabId?
        val targetIslandId: String?

        if (rawTab.isNotEmpty() && rawIsland.isEmpty()) {
            vanillaTab = SettingsTabId.fromWireId(rawTab)
                ?: return ApiResult.of(SettingsCode.INVALID_TAB, "Unknown vanilla tab '$rawTab'.")
            targetIslandId = null
            if (!hasVanillaCap()) {
                return ApiResult.of(
                    ApiResultCode.NO_PERMISSION,
                    "Capability 'settings.register.vanilla' required to register section in tab '${vanillaTab.wireId}'."
                )
            }
        } else if (rawIsland.isNotEmpty()) {
            val normIsland = ModSettingsIdNormalizer.normalizeSegment(rawIsland)
                ?: return ApiResult.of(SettingsCode.INVALID_SECTION, "Invalid island ID '$rawIsland'.")
            synchronized(lock) {
                val existingIsland = islands[normIsland]
                if (existingIsland != null && existingIsland.ownerModId != normModId) {
                    return ApiResult.of(
                        SettingsCode.OWNER_MISMATCH,
                        "Mod '$normModId' cannot register section into island '$normIsland' owned by '${existingIsland.ownerModId}'."
                    )
                }
            }
            if (normIsland != normModId) {
                return ApiResult.of(
                    SettingsCode.OWNER_MISMATCH,
                    "Mod '$normModId' cannot register section into non-owned island '$normIsland'."
                )
            }
            if (!hasOwnCap()) {
                return ApiResult.of(
                    ApiResultCode.NO_PERMISSION,
                    "Capability 'settings.register.own' required to register section in own mod island."
                )
            }
            vanillaTab = null
            targetIslandId = normIsland
        } else {
            if (!hasOwnCap()) {
                return ApiResult.of(
                    ApiResultCode.NO_PERMISSION,
                    "Capability 'settings.register.own' required to register section in own mod island."
                )
            }
            vanillaTab = null
            targetIslandId = normModId
        }

        val rawLocalSectionId = obj.optString("id", "").trim()
        val fullSectionId = ModSettingsIdNormalizer.buildNamespacedId(normModId, rawLocalSectionId)
            ?: return ApiResult.of(
                SettingsCode.INVALID_SECTION,
                "Invalid section ID '$rawLocalSectionId' for mod '$normModId' (must match [a-z0-9_-], no ':', full ID <= 128 chars)."
            )
        val normLocalSectionId = fullSectionId.substringAfter(ModSettingsIdNormalizer.SEPARATOR)

        val label = obj.optString("name", obj.optString("label", "")).trim()
        if (label.isEmpty()) {
            return ApiResult.of(SettingsCode.INVALID_SECTION, "Section '$fullSectionId' requires a non-blank 'name' or 'label'.")
        }
        val order = if (obj.has("order") && !obj.isNull("order")) {
            val rawOrder = obj.opt("order")
            if (rawOrder !is Number || !rawOrder.toDouble().isFinite()) {
                return ApiResult.of(SettingsCode.INVALID_SECTION, "Section '$fullSectionId' field 'order' must be a finite number.")
            }
            rawOrder.toInt()
        } else {
            200
        }

        val targetScreen = if (vanillaTab == SettingsTabId.DEBUG) {
            SettingScreenTarget.DEBUG_OPTIONS
        } else {
            SettingScreenTarget.SETTINGS
        }

        // Parse & validate ALL attached settings before committing anything (strict atomicity)
        val validatedSettings = mutableListOf<ValidatedModSettingSpec>()
        if (obj.has("settings") && !obj.isNull("settings")) {
            val settingsArr = obj.opt("settings") as? JSONArray
                ?: return ApiResult.of(SettingsCode.INVALID_SETTING, "Section '$fullSectionId' field 'settings' must be a JSON array.")

            val batchSettingIds = HashSet<String>()
            for (i in 0 until settingsArr.length()) {
                val item = settingsArr.opt(i) as? JSONObject
                    ?: return ApiResult.of(SettingsCode.INVALID_SETTING, "Setting at index $i in '$fullSectionId' is not a JSON object.")

                val specOrErr = validateSettingObject(
                    normModId = normModId,
                    fullSectionId = fullSectionId,
                    targetScreen = targetScreen,
                    settingObj = item,
                    batchIds = batchSettingIds
                )
                if (specOrErr.error != null) {
                    return specOrErr.error
                }
                val spec = specOrErr.spec!!
                batchSettingIds.add(spec.fullSettingId)
                validatedSettings.add(spec)
            }
        }

        val (savedValues, savedOwners) = persistedValuesProvider()

        // Atomic commit inside lock after full validation succeeds
        synchronized(lock) {
            if (sections.containsKey(fullSectionId) || settingsRegistry.getCategory(fullSectionId) != null) {
                Log.w(TAG, "Duplicate section ID '$fullSectionId' rejected for mod '$normModId'.")
                return ApiResult.of(SettingsCode.DUPLICATE_ID, "Duplicate section ID '$fullSectionId'.")
            }
            for (spec in validatedSettings) {
                if (settingsRegistry.getSetting(spec.fullSettingId) != null) {
                    Log.w(TAG, "Duplicate setting ID '${spec.fullSettingId}' rejected for mod '$normModId'.")
                    return ApiResult.of(SettingsCode.DUPLICATE_ID, "Duplicate setting ID '${spec.fullSettingId}'.")
                }
            }

            if (targetIslandId != null) {
                val island = islands.getOrPut(targetIslandId) {
                    ModSettingsIsland(
                        islandId = targetIslandId,
                        ownerModId = normModId,
                        label = rawIslandLabel.ifBlank { normModId }
                    )
                }
                if (rawIslandTab.isNotEmpty()) {
                    val tabKey = rawIslandTab.lowercase()
                    island.tabLabels.putIfAbsent(tabKey, rawIslandTab)
                }
            }

            val category = SettingCategory(
                id = fullSectionId,
                label = label,
                ownerModId = normModId,
                screen = targetScreen,
                order = order,
                tabId = vanillaTab,
                collapsible = true
            )
            val catRes = settingsRegistry.registerCategory(category, callerModId = normModId)
            if (!catRes.isValid) {
                return ApiResult.of(SettingsCode.INVALID_SECTION, catRes.errorMessage ?: "Failed committing section '$fullSectionId'.")
            }

            val regSection = RegisteredModSection(
                fullSectionId = fullSectionId,
                localSectionId = normLocalSectionId,
                ownerModId = normModId,
                label = label,
                order = order,
                vanillaTab = vanillaTab,
                islandId = targetIslandId,
                islandTabName = rawIslandTab.takeIf { it.isNotEmpty() }
            )
            sections[fullSectionId] = regSection
            sectionsByMod.getOrPut(normModId) { mutableListOf() }.add(fullSectionId)

            val modSettingList = settingsByMod.getOrPut(normModId) { mutableListOf() }
            for (spec in validatedSettings) {
                commitValidatedSettingLocked(spec, normModId, callerStableIdentity, savedValues, savedOwners, modSettingList)
            }
        }

        return ApiResult.OK
    }

    fun registerSetting(
        callerModId: String,
        callerStableIdentity: String,
        settingJson: String,
        hasOwnCap: () -> Boolean,
        hasVanillaCap: () -> Boolean
    ): ApiResult {
        val normModId = ModSettingsIdNormalizer.normalizeSegment(callerModId)
            ?: return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Invalid caller mod ID '$callerModId'.")

        val obj = try {
            JSONObject(settingJson)
        } catch (t: Throwable) {
            return ApiResult.of(SettingsCode.INVALID_SETTING, "Malformed setting JSON: ${t.message}")
        }

        logIfSpoofedOwner(obj, normModId, "setting")

        val rawSection = obj.optString("section", "").trim()
        if (rawSection.isEmpty()) {
            return ApiResult.of(SettingsCode.INVALID_SECTION, "Setting requires a non-blank 'section' ID.")
        }

        val resolvedSectionId = if (rawSection.contains(ModSettingsIdNormalizer.SEPARATOR)) {
            ModSettingsIdNormalizer.normalizeFullId(rawSection)
                ?: return ApiResult.of(SettingsCode.INVALID_SECTION, "Invalid section ID '$rawSection'.")
        } else {
            ModSettingsIdNormalizer.buildNamespacedId(normModId, rawSection)
                ?: return ApiResult.of(SettingsCode.INVALID_SECTION, "Invalid local section ID '$rawSection'.")
        }

        val section: RegisteredModSection = synchronized(lock) {
            sections[resolvedSectionId]
        } ?: return ApiResult.of(SettingsCode.SECTION_NOT_FOUND, "Section '$resolvedSectionId' not found.")

        if (section.ownerModId != normModId) {
            return ApiResult.of(
                SettingsCode.OWNER_MISMATCH,
                "Mod '$normModId' cannot register setting into section '$resolvedSectionId' owned by '${section.ownerModId}'."
            )
        }

        if (section.vanillaTab != null) {
            if (!hasVanillaCap()) {
                return ApiResult.of(
                    ApiResultCode.NO_PERMISSION,
                    "Capability 'settings.register.vanilla' required for section '$resolvedSectionId'."
                )
            }
        } else {
            if (!hasOwnCap()) {
                return ApiResult.of(
                    ApiResultCode.NO_PERMISSION,
                    "Capability 'settings.register.own' required for section '$resolvedSectionId'."
                )
            }
        }

        val targetScreen = if (section.vanillaTab == SettingsTabId.DEBUG) {
            SettingScreenTarget.DEBUG_OPTIONS
        } else {
            SettingScreenTarget.SETTINGS
        }

        val specOrErr = validateSettingObject(
            normModId = normModId,
            fullSectionId = section.fullSectionId,
            targetScreen = targetScreen,
            settingObj = obj,
            batchIds = emptySet()
        )
        if (specOrErr.error != null) {
            return specOrErr.error
        }
        val spec = specOrErr.spec!!
        val (savedValues, savedOwners) = persistedValuesProvider()

        synchronized(lock) {
            if (settingsRegistry.getSetting(spec.fullSettingId) != null) {
                Log.w(TAG, "Duplicate setting ID '${spec.fullSettingId}' rejected for mod '$normModId'.")
                return ApiResult.of(SettingsCode.DUPLICATE_ID, "Duplicate setting ID '${spec.fullSettingId}'.")
            }
            val modSettingList = settingsByMod.getOrPut(normModId) { mutableListOf() }
            commitValidatedSettingLocked(spec, normModId, callerStableIdentity, savedValues, savedOwners, modSettingList)
        }

        return ApiResult.OK
    }

    private fun commitValidatedSettingLocked(
        spec: ValidatedModSettingSpec,
        normModId: String,
        callerStableIdentity: String,
        savedValues: Map<String, String>,
        savedOwners: Map<String, String>,
        modSettingList: MutableList<String>
    ) {
        backingValues[spec.fullSettingId] = spec.initialValue
        settingsRegistry.references.registerProperty(
            id = spec.referenceId,
            valueType = spec.referenceValueType,
            ownerModId = normModId,
            getter = { backingValues[spec.fullSettingId] ?: spec.initialValue },
            setter = { newVal -> backingValues[spec.fullSettingId] = newVal }
        )
        settingsRegistry.registerSetting(spec.definition, callerModId = normModId)
        modSettingList.add(spec.fullSettingId)

        // Restore persisted value ONLY if bound to the exact same stable mod identity (TDD-035b §2.9)
        val persistedRaw = savedValues[spec.fullSettingId]
        val persistedOwner = savedOwners[spec.fullSettingId]
        if (persistedRaw != null && !persistedOwner.isNullOrBlank() && persistedOwner == callerStableIdentity) {
            settingsRegistry.setValue(spec.fullSettingId, persistedRaw, persist = false)
        } else if (persistedRaw != null && persistedOwner != callerStableIdentity) {
            Log.i(
                TAG,
                "Skipped restoring persisted value for '${spec.fullSettingId}': owner identity mismatch (will not inherit)."
            )
        }
    }

    private data class SpecResult(val spec: ValidatedModSettingSpec? = null, val error: ApiResult? = null)

    private fun validateSettingObject(
        normModId: String,
        fullSectionId: String,
        targetScreen: SettingScreenTarget,
        settingObj: JSONObject,
        batchIds: Set<String>
    ): SpecResult {
        logIfSpoofedOwner(settingObj, normModId, "setting")

        val rawLocalId = settingObj.optString("id", "").trim()
        val fullSettingId = ModSettingsIdNormalizer.buildNamespacedId(normModId, rawLocalId)
            ?: return SpecResult(
                error = ApiResult.of(
                    SettingsCode.INVALID_SETTING,
                    "Invalid setting ID '$rawLocalId' for mod '$normModId' (must match [a-z0-9_-], no ':', full ID <= 128 chars)."
                )
            )
        val normLocalId = fullSettingId.substringAfter(ModSettingsIdNormalizer.SEPARATOR)

        if (batchIds.contains(fullSettingId) || settingsRegistry.getSetting(fullSettingId) != null) {
            Log.w(TAG, "Duplicate setting ID '$fullSettingId' rejected for mod '$normModId'.")
            return SpecResult(error = ApiResult.of(SettingsCode.DUPLICATE_ID, "Duplicate setting ID '$fullSettingId'."))
        }

        val label = settingObj.optString("name", settingObj.optString("label", "")).trim()
        if (label.isEmpty()) {
            return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Setting '$fullSettingId' requires a non-blank label."))
        }

        val rawType = settingObj.optString("type", settingObj.optString("controlType", "")).trim()
        val controlType = ModSettingsIdNormalizer.parseAllowedModControlType(rawType)
            ?: return SpecResult(
                error = ApiResult.of(
                    SettingsCode.INVALID_SETTING,
                    "Unsupported or disallowed control type '$rawType' for '$fullSettingId'."
                )
            )

        val description = if (settingObj.has("description") && !settingObj.isNull("description")) {
            settingObj.optString("description").takeIf { it.isNotBlank() }
        } else null

        val order = if (settingObj.has("order") && !settingObj.isNull("order")) {
            val rawOrder = settingObj.opt("order")
            if (rawOrder !is Number || !rawOrder.toDouble().isFinite()) {
                return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Setting '$fullSettingId' field 'order' must be finite."))
            }
            rawOrder.toInt()
        } else 100

        var minVal: Double? = null
        var maxVal: Double? = null
        var stepVal: Double? = null
        var precision = 1
        val optionsList = mutableListOf<SelectorOption>()
        var colorConfig: ColorPickerConfig? = null
        var keybindDevice: InputDeviceKind? = null
        val refValueType: ReferenceValueType
        val defaultValue: Any?

        when (controlType) {
            SettingControlType.TOGGLE -> {
                refValueType = ReferenceValueType.BOOLEAN
                if (settingObj.has("default") && !settingObj.isNull("default")) {
                    val d = settingObj.opt("default")
                    if (d !is Boolean) {
                        return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Toggle '$fullSettingId' default must be boolean."))
                    }
                    defaultValue = d
                } else {
                    defaultValue = false
                }
            }

            SettingControlType.SLIDER -> {
                refValueType = ReferenceValueType.NUMBER
                minVal = readFiniteDouble(settingObj, "min")
                    ?: return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Slider '$fullSettingId' requires finite 'min'."))
                maxVal = readFiniteDouble(settingObj, "max")
                    ?: return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Slider '$fullSettingId' requires finite 'max'."))
                if (minVal > maxVal) {
                    return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Slider '$fullSettingId' requires min <= max."))
                }
                if (settingObj.has("step") && !settingObj.isNull("step")) {
                    stepVal = readFiniteDouble(settingObj, "step")
                    if (stepVal == null || stepVal <= 0.0) {
                        return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Slider '$fullSettingId' step must be > 0."))
                    }
                }
                if (settingObj.has("precision") && !settingObj.isNull("precision")) {
                    val p = settingObj.opt("precision")
                    if (p !is Number) {
                        return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Slider '$fullSettingId' precision must be integer."))
                    }
                    precision = p.toInt().coerceIn(0, 4)
                }
                defaultValue = if (settingObj.has("default") && !settingObj.isNull("default")) {
                    val d = readFiniteDouble(settingObj, "default")
                        ?: return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Slider '$fullSettingId' default must be finite number."))
                    if (d < minVal || d > maxVal) {
                        return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Slider '$fullSettingId' default out of [$minVal, $maxVal]."))
                    }
                    d
                } else {
                    minVal
                }
            }

            SettingControlType.VARIANCE -> {
                refValueType = ReferenceValueType.STRING
                minVal = readFiniteDouble(settingObj, "min")
                    ?: return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Variance '$fullSettingId' requires finite 'min'."))
                maxVal = readFiniteDouble(settingObj, "max")
                    ?: return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Variance '$fullSettingId' requires finite 'max'."))
                if (minVal > maxVal) {
                    return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Variance '$fullSettingId' requires min <= max."))
                }
                if (settingObj.has("step") && !settingObj.isNull("step")) {
                    stepVal = readFiniteDouble(settingObj, "step")
                    if (stepVal == null || stepVal <= 0.0) {
                        return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Variance '$fullSettingId' step must be > 0."))
                    }
                }
                defaultValue = if (settingObj.has("default") && !settingObj.isNull("default")) {
                    settingObj.opt("default")?.toString()?.takeIf { it.isNotBlank() } ?: "$minVal..$maxVal"
                } else {
                    "$minVal..$maxVal"
                }
            }

            SettingControlType.CYCLING,
            SettingControlType.DROPDOWN -> {
                refValueType = ReferenceValueType.STRING
                val arr = settingObj.opt("options") as? JSONArray
                    ?: return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Setting '$fullSettingId' requires non-empty 'options' array."))
                if (arr.length() == 0) {
                    return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Setting '$fullSettingId' options array cannot be empty."))
                }
                for (i in 0 until arr.length()) {
                    val opt = arr.opt(i)
                    when (opt) {
                        is String -> {
                            val v = opt.trim()
                            if (v.isEmpty()) {
                                return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Blank option in '$fullSettingId'."))
                            }
                            optionsList.add(SelectorOption(v, v))
                        }
                        is JSONObject -> {
                            val v = opt.optString("value", "").trim()
                            if (v.isEmpty()) {
                                return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Blank option value in '$fullSettingId'."))
                            }
                            val l = opt.optString("label", v).ifBlank { v }
                            optionsList.add(SelectorOption(v, l))
                        }
                        else -> {
                            return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Invalid option entry in '$fullSettingId'."))
                        }
                    }
                }
                val validValues = optionsList.map { it.value }.toSet()
                defaultValue = if (settingObj.has("default") && !settingObj.isNull("default")) {
                    val d = settingObj.opt("default")?.toString()?.trim().orEmpty()
                    if (!validValues.contains(d)) {
                        return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Default '$d' is not in options for '$fullSettingId'."))
                    }
                    d
                } else {
                    optionsList.first().value
                }
            }

            SettingControlType.TEXT_FIELD -> {
                refValueType = ReferenceValueType.STRING
                defaultValue = if (settingObj.has("default") && !settingObj.isNull("default")) {
                    settingObj.opt("default")?.toString().orEmpty()
                } else ""
            }

            SettingControlType.KEYBIND -> {
                refValueType = ReferenceValueType.STRING
                val devRaw = settingObj.optString("device", "").trim().lowercase()
                if (devRaw.isNotEmpty()) {
                    keybindDevice = InputDeviceKind.entries.firstOrNull { it.wireName == devRaw }
                        ?: return SpecResult(error = ApiResult.of(SettingsCode.INVALID_SETTING, "Unknown keybind device '$devRaw' for '$fullSettingId'."))
                }
                defaultValue = if (settingObj.has("default") && !settingObj.isNull("default")) {
                    settingObj.opt("default")?.toString().orEmpty()
                } else ""
            }

            SettingControlType.COLOR_PICKER -> {
                refValueType = ReferenceValueType.STRING
                val (subtype, _) = ColorPickerSubtype.fromWireNameOrFallback(
                    settingObj.optString("subtype", "").takeIf { it.isNotBlank() }
                )
                colorConfig = ColorPickerConfig(
                    subtype = subtype,
                    hasAlpha = settingObj.optBoolean("hasAlpha", false)
                )
                defaultValue = if (settingObj.has("default") && !settingObj.isNull("default")) {
                    settingObj.opt("default")?.toString()?.trim().orEmpty().ifBlank { "#FFFFFFFF" }
                } else "#FFFFFFFF"
            }

            SettingControlType.SELECTOR,
            SettingControlType.BUTTON -> {
                return SpecResult(
                    error = ApiResult.of(
                        SettingsCode.INVALID_SETTING,
                        "Control type '${controlType.wireName}' is not allowed in mod settings."
                    )
                )
            }
        }

        val refId = "$normModId:setting.$normLocalId"
        val def = SettingDefinition(
            id = fullSettingId,
            label = label,
            description = description,
            controlType = controlType,
            referenceId = refId,
            defaultValue = defaultValue,
            categoryId = fullSectionId,
            min = minVal,
            max = maxVal,
            step = stepVal,
            options = optionsList,
            persist = settingObj.optBoolean("persist", true),
            ownerModId = normModId,
            screen = targetScreen,
            order = order,
            precision = precision,
            colorPickerConfig = colorConfig,
            keybindDevice = keybindDevice
        )
        return SpecResult(
            spec = ValidatedModSettingSpec(
                fullSettingId = fullSettingId,
                localSettingId = normLocalId,
                definition = def,
                referenceId = refId,
                referenceValueType = refValueType,
                initialValue = defaultValue
            )
        )
    }

    private fun readFiniteDouble(obj: JSONObject, key: String): Double? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = obj.opt(key)
        if (v !is Number) return null
        return v.toDouble().takeIf { it.isFinite() }
    }

    private fun logIfSpoofedOwner(obj: JSONObject, actualModId: String, kind: String) {
        if (obj.has("owner") && !obj.isNull("owner")) {
            val rawOwner = obj.optString("owner", "").trim()
            if (rawOwner.isNotEmpty() && !rawOwner.equals(actualModId, ignoreCase = true)) {
                Log.w(
                    TAG,
                    "Ignoring spoofed JSON owner '$rawOwner' on $kind registration by mod '$actualModId'; runtime owner wins."
                )
            }
        }
    }

    companion object {
        private const val TAG = "ModSettingsReg"
    }
}
