package com.nitrous.tessellate.modding

import android.os.Build
import com.nitrous.tessellate.api.ApiResult
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.BenchmarkCode
import com.nitrous.tessellate.api.ModQueryCode
import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.api.SettingsCode
import com.nitrous.tessellate.audio.AudioBenchmarkController
import com.nitrous.tessellate.audio.AudioManager
import com.nitrous.tessellate.audio.BenchmarkScope
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.settings.ModSettingsRegistrationService
import com.nitrous.tessellate.settings.SettingCategory
import com.nitrous.tessellate.settings.SettingDefinition
import com.nitrous.tessellate.settings.SettingsRegistry
import com.nitrous.tessellate.settings.SettingsTabId
import com.nitrous.tessellate.settings.ui.EffectiveStrikeState
import com.nitrous.tessellate.settings.ui.SettingsStrikeThroughManager
import com.nitrous.tessellate.settings.ui.StrikeTargetType
import com.nitrous.tessellate.simd.SimdDispatcher
import com.nitrous.tessellate.simd.SimdPath
import com.nitrous.tessellate.world.LightingMode
import com.nitrous.tessellate.worldgen.WorldgenPipelineManager
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject as JSONObject
import org.luaj.vm2.LuaFunction
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.Varargs
import org.luaj.vm2.lib.OneArgFunction
import org.luaj.vm2.lib.TwoArgFunction
import org.luaj.vm2.lib.VarArgFunction
import org.luaj.vm2.lib.ZeroArgFunction

/**
 * Modular Lua API bridge for **TDD-035.3 — API Surface Completion & Gap Capabilities**.
 *
 * Attaches:
 * - §2 Settings introspection, mutation, and events
 * - §3 Worldgen queries, cancellation, ordering removal, and completion callbacks
 * - §4 World runtime queries
 * - §5 Mod lifecycle callbacks and self-identity/capability/dependent queries
 * - §6 Benchmark read, staleness, cancel, and trigger
 * - §7 Game capabilities and logging level controls
 * - §8 Opt-in world and player event subscriptions
 */
object LuaApiCompletionBridge {

    fun attachSettingsApi(
        table: LuaTable,
        modId: String,
        settingsRegistry: SettingsRegistry,
        modSettingsRegistration: ModSettingsRegistrationService,
        strikeThroughManager: SettingsStrikeThroughManager,
        eventDispatcher: ModEventDispatcher,
        stableIdentityProvider: () -> String,
        hasCapability: (String) -> Boolean,
        toLuaValue: (Any?) -> LuaValue
    ) {
        fun requireQuery(): LuaTable? {
            if (!hasCapability(ModCapabilities.SETTINGS_QUERY)) {
                return queryErrorToLua(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.SETTINGS_QUERY}' required.")
            }
            return null
        }

        fun tabList(): List<LuaTable> {
            return SettingsTabId.entries.sortedBy { it.order }.map { tab ->
                LuaTable().apply {
                    set("id", LuaValue.valueOf(tab.wireId))
                    set("label", LuaValue.valueOf(tab.displayName))
                    set("order", LuaValue.valueOf(tab.order))
                }
            }
        }

        fun sectionToLua(cat: SettingCategory): LuaTable = LuaTable().apply {
            set("id", LuaValue.valueOf(cat.id))
            set("label", LuaValue.valueOf(cat.label))
            set("tabId", LuaValue.valueOf(cat.tabId?.wireId ?: cat.screen.name.lowercase()))
            set("ownerModId", LuaValue.valueOf(cat.ownerModId ?: SettingsStrikeThroughManager.VANILLA_OWNER))
            set("order", LuaValue.valueOf(cat.order))
        }

        fun settingInfoToLua(def: SettingDefinition): LuaTable = LuaTable().apply {
            val cat = settingsRegistry.getCategory(def.categoryId)
            set("id", LuaValue.valueOf(def.id))
            set("label", LuaValue.valueOf(def.label))
            set("sectionId", LuaValue.valueOf(def.categoryId))
            set("tabId", LuaValue.valueOf(cat?.tabId?.wireId ?: def.screen.name.lowercase()))
            set("controlType", LuaValue.valueOf(def.controlType.wireName))
            set("ownerModId", LuaValue.valueOf(def.ownerModId ?: SettingsStrikeThroughManager.VANILLA_OWNER))
            set("enabled", LuaValue.valueOf(settingsRegistry.isEnabled(def.id)))
            set("defaultValue", toLuaValue(def.defaultValue))
        }

        fun settingDefToLua(def: SettingDefinition): LuaTable = settingInfoToLua(def).apply {
            val desc = def.description
            set("description", if (desc != null) LuaValue.valueOf(desc) else LuaValue.NIL)
            set("referenceId", LuaValue.valueOf(def.referenceId))
            set("persist", LuaValue.valueOf(def.persist))
            set("order", LuaValue.valueOf(def.order))
            def.min?.let { set("min", LuaValue.valueOf(it)) }
            def.max?.let { set("max", LuaValue.valueOf(it)) }
            def.step?.let { set("step", LuaValue.valueOf(it)) }
            val opts = LuaTable()
            for ((i, opt) in def.options.withIndex()) {
                opts.set(i + 1, LuaTable().apply {
                    set("value", LuaValue.valueOf(opt.value))
                    set("label", LuaValue.valueOf(opt.label))
                })
            }
            set("options", opts)
        }

        fun strikeToLua(state: EffectiveStrikeState): LuaTable = LuaTable().apply {
            set("isStruck", LuaValue.valueOf(state.isStruck))
            val by = state.struckByModId
            val reason = state.reason
            val inherited = state.inheritedFrom
            set("struckByModId", if (by != null) LuaValue.valueOf(by) else LuaValue.NIL)
            set("reason", if (reason != null) LuaValue.valueOf(reason) else LuaValue.NIL)
            set("inheritedFrom", if (inherited != null) LuaValue.valueOf(inherited.name.lowercase()) else LuaValue.NIL)
        }

        fun resolveOwner(id: String): String? {
            settingsRegistry.getSetting(id)?.let { return it.ownerModId ?: SettingsStrikeThroughManager.VANILLA_OWNER }
            settingsRegistry.getCategory(id)?.let { return it.ownerModId ?: SettingsStrikeThroughManager.VANILLA_OWNER }
            modSettingsRegistration.getSection(id)?.let { return it.ownerModId }
            if (SettingsTabId.fromWireId(id) != null) return SettingsStrikeThroughManager.VANILLA_OWNER
            return null
        }

        fun resolveDirectStrike(id: String): EffectiveStrikeState? {
            val tabHit = strikeThroughManager.getDirectStrike(StrikeTargetType.TAB, id)
            if (tabHit.isStruck) return tabHit
            val secHit = strikeThroughManager.getDirectStrike(StrikeTargetType.SECTION, id)
            if (secHit.isStruck) return secHit
            val setHit = strikeThroughManager.getDirectStrike(StrikeTargetType.SETTING, id)
            if (setHit.isStruck) return setHit
            if (resolveOwner(id) == null) return null
            return EffectiveStrikeState.NONE
        }

        fun resolveEffectiveStrike(id: String): EffectiveStrikeState? {
            val setting = settingsRegistry.getSetting(id)
            if (setting != null) {
                val cat = settingsRegistry.getCategory(setting.categoryId)
                return strikeThroughManager.getEffectiveStrike(
                    tabId = cat?.tabId?.wireId,
                    sectionId = setting.categoryId,
                    settingId = setting.id
                )
            }
            val cat = settingsRegistry.getCategory(id)
            if (cat != null) {
                return strikeThroughManager.getEffectiveStrike(
                    tabId = cat.tabId?.wireId,
                    sectionId = cat.id,
                    settingId = null
                )
            }
            if (SettingsTabId.fromWireId(id) != null) {
                return strikeThroughManager.getEffectiveStrike(tabId = id)
            }
            return resolveDirectStrike(id)
        }

        table.set("getTabList", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireQuery()?.let { return it }
                val arr = LuaTable()
                for ((i, t) in tabList().withIndex()) arr.set(i + 1, t)
                return queryOkToLua(arr)
            }
        })

        table.set("getTabOrder", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireQuery()?.let { return it }
                return queryOkToLua(stringListToLua(SettingsTabId.entries.sortedBy { it.order }.map { it.wireId }))
            }
        })

        table.set("getSections", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "settings.getSections expects a tabId string.")
                }
                val tabId = arg.tojstring().trim().lowercase()
                val matches = settingsRegistry.getAllCategories().filter { cat ->
                    cat.tabId?.wireId == tabId || cat.id.equals(tabId, ignoreCase = true)
                }
                val arr = LuaTable()
                for ((i, cat) in matches.withIndex()) arr.set(i + 1, sectionToLua(cat))
                return queryOkToLua(arr)
            }
        })

        table.set("getSection", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "settings.getSection expects a sectionId string.")
                }
                val id = arg.tojstring().trim()
                val cat = settingsRegistry.getCategory(id)
                    ?: return queryErrorToLua(SettingsCode.SETTING_NOT_FOUND.code, "Section '$id' not found.")
                return queryOkToLua(sectionToLua(cat))
            }
        })

        table.set("getSettings", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "settings.getSettings expects a sectionId string.")
                }
                val sectionId = arg.tojstring().trim()
                val defs = settingsRegistry.getSettingsForCategory(sectionId, visibleOnly = false)
                val arr = LuaTable()
                for ((i, def) in defs.withIndex()) arr.set(i + 1, settingInfoToLua(def))
                return queryOkToLua(arr)
            }
        })

        table.set("getSetting", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "settings.getSetting expects a settingId string.")
                }
                val id = arg.tojstring().trim()
                val def = settingsRegistry.getSetting(id)
                    ?: return queryErrorToLua(SettingsCode.SETTING_NOT_FOUND.code, "Setting '$id' not found.")
                return queryOkToLua(settingInfoToLua(def))
            }
        })

        table.set("getDefinition", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "settings.getDefinition expects a settingId string.")
                }
                val id = arg.tojstring().trim()
                val def = settingsRegistry.getSetting(id)
                    ?: return queryErrorToLua(SettingsCode.SETTING_NOT_FOUND.code, "Setting '$id' not found.")
                return queryOkToLua(settingDefToLua(def))
            }
        })

        table.set("getStrikeState", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "settings.getStrikeState expects an id string.")
                }
                val id = arg.tojstring().trim()
                val state = resolveDirectStrike(id)
                    ?: return queryErrorToLua(SettingsCode.SETTING_NOT_FOUND.code, "Settings node '$id' not found.")
                return queryOkToLua(strikeToLua(state))
            }
        })

        table.set("getEffectiveState", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "settings.getEffectiveState expects an id string.")
                }
                val id = arg.tojstring().trim()
                val state = resolveEffectiveStrike(id)
                    ?: return queryErrorToLua(SettingsCode.SETTING_NOT_FOUND.code, "Settings node '$id' not found.")
                return queryOkToLua(strikeToLua(state))
            }
        })

        table.set("getEffectiveValue", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "settings.getEffectiveValue expects a settingId string.")
                }
                val id = arg.tojstring().trim()
                val def = settingsRegistry.getSetting(id)
                    ?: return queryErrorToLua(SettingsCode.SETTING_NOT_FOUND.code, "Setting '$id' not found.")
                val strike = resolveEffectiveStrike(id) ?: EffectiveStrikeState.NONE
                val enabled = settingsRegistry.isEnabled(id)
                val value = if (strike.isStruck || !enabled) def.defaultValue else settingsRegistry.getValue(id)
                return queryOkToLua(toLuaValue(value))
            }
        })

        table.set("getOwner", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.SETTINGS_OWNER_READ)) {
                    return queryErrorToLua(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.SETTINGS_OWNER_READ}' required.")
                }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "settings.getOwner expects an id string.")
                }
                val id = arg.tojstring().trim()
                val owner = resolveOwner(id)
                    ?: return queryErrorToLua(SettingsCode.SETTING_NOT_FOUND.code, "Settings node '$id' not found.")
                return queryOkToLua(LuaValue.valueOf(owner))
            }
        })

        table.set("getModSettings", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "settings.getModSettings expects a modId string.")
                }
                val targetModId = arg.tojstring().trim()
                val arr = LuaTable()
                val matches = settingsRegistry.getAllSettings().filter {
                    it.ownerModId.equals(targetModId, ignoreCase = true)
                }
                for ((i, def) in matches.withIndex()) arr.set(i + 1, settingInfoToLua(def))
                return queryOkToLua(arr)
            }
        })

        table.set("isRegistered", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "settings.isRegistered expects an id string.")
                }
                val id = arg.tojstring().trim()
                val exists = settingsRegistry.getSetting(id) != null ||
                    settingsRegistry.getCategory(id) != null ||
                    modSettingsRegistration.getSection(id) != null
                return queryOkToLua(LuaValue.valueOf(exists))
            }
        })

        table.set("setOwnDefinition", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.SETTINGS_REGISTER_OWN)) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.SETTINGS_REGISTER_OWN}' required."))
                }
                if (!arg1.isstring()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "settings.setOwnDefinition expects (settingId, definition)."))
                }
                val settingId = arg1.tojstring().trim()
                val existing = settingsRegistry.getSetting(settingId)
                if (existing != null && !existing.ownerModId.equals(modId, ignoreCase = true)) {
                    return apiResultToLua(ApiResult.of(SettingsCode.OWNER_MISMATCH, "Mod '$modId' does not own setting '$settingId'."))
                }
                val jsonObj = when {
                    arg2.isstring() -> try {
                        JSONObject(arg2.tojstring())
                    } catch (t: Throwable) {
                        return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Malformed definition JSON: ${t.message}"))
                    }
                    arg2.istable() -> luaTableToJsonObject(arg2.checktable())
                    else -> return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Definition must be a JSON string or Lua table."))
                }
                if (!jsonObj.has("id")) jsonObj.put("id", settingId)
                val res = modSettingsRegistration.registerSetting(
                    callerModId = modId,
                    callerStableIdentity = stableIdentityProvider(),
                    settingJson = jsonObj.toString(),
                    hasOwnCap = { hasCapability(ModCapabilities.SETTINGS_REGISTER_OWN) },
                    hasVanillaCap = { hasCapability(ModCapabilities.SETTINGS_REGISTER_VANILLA) }
                )
                return apiResultToLua(res)
            }
        })

        table.set("setEnabled", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                if (!arg1.isstring() || !arg2.isboolean()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "settings.setEnabled expects (settingId, boolean)."))
                }
                val settingId = arg1.tojstring().trim()
                val def = settingsRegistry.getSetting(settingId)
                    ?: return apiResultToLua(ApiResult.of(SettingsCode.SETTING_NOT_FOUND, "Setting '$settingId' not found."))
                if (!def.ownerModId.equals(modId, ignoreCase = true)) {
                    return apiResultToLua(ApiResult.of(SettingsCode.OWNER_MISMATCH, "Mod '$modId' can only enable/disable its own settings."))
                }
                val ok = settingsRegistry.setEnabled(settingId, arg2.toboolean())
                return apiResultToLua(
                    if (ok) ApiResult.OK else ApiResult.of(SettingsCode.SETTING_NOT_FOUND, "Setting '$settingId' not found.")
                )
            }
        })

        table.set("onChange", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!arg.isfunction()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "settings.onChange expects a function."))
                }
                val ok = eventDispatcher.registerSettingsChange(modId, arg.checkfunction())
                return apiResultToLua(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })

        table.set("onStrike", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!arg.isfunction()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "settings.onStrike expects a function."))
                }
                val ok = eventDispatcher.registerSettingsStrike(modId, arg.checkfunction())
                return apiResultToLua(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })

        table.set("onUnstrike", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!arg.isfunction()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "settings.onUnstrike expects a function."))
                }
                val ok = eventDispatcher.registerSettingsUnstrike(modId, arg.checkfunction())
                return apiResultToLua(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })

        table.set("onRegister", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!arg.isfunction()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "settings.onRegister expects a function."))
                }
                val ok = eventDispatcher.registerSettingsRegister(modId, arg.checkfunction())
                return apiResultToLua(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })
    }

    fun attachWorldgenCompletionApi(
        table: LuaTable,
        modId: String,
        pipelineManager: WorldgenPipelineManager,
        hasCapability: (String) -> Boolean,
        invokeCallback: (LuaFunction, Array<LuaValue>) -> Unit
    ) {
        fun requireQuery(): LuaTable? {
            if (!hasCapability(ModCapabilities.WORLDGEN_QUERY)) {
                return queryErrorToLua(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.WORLDGEN_QUERY}' required.")
            }
            return null
        }

        fun boundsToLua(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): LuaTable =
            LuaTable().apply {
                set("minX", LuaValue.valueOf(minX))
                set("minY", LuaValue.valueOf(minY))
                set("minZ", LuaValue.valueOf(minZ))
                set("maxX", LuaValue.valueOf(maxX))
                set("maxY", LuaValue.valueOf(maxY))
                set("maxZ", LuaValue.valueOf(maxZ))
            }

        table.set("getSeed", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireQuery()?.let { return it }
                return when (val r = pipelineManager.getSeed()) {
                    is QueryResult.Ok -> queryOkToLua(LuaValue.valueOf(r.value.toDouble()))
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("getChunkCoords", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireQuery()?.let { return it }
                return when (val r = pipelineManager.getChunkCoords()) {
                    is QueryResult.Ok -> queryOkToLua(LuaTable().apply {
                        set("cx", LuaValue.valueOf(r.value.cx))
                        set("cz", LuaValue.valueOf(r.value.cz))
                    })
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("getChunkSize", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireQuery()?.let { return it }
                return when (val r = pipelineManager.getChunkSize()) {
                    is QueryResult.Ok -> queryOkToLua(LuaValue.valueOf(r.value))
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("getChunkBounds", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireQuery()?.let { return it }
                return when (val r = pipelineManager.getChunkBounds()) {
                    is QueryResult.Ok -> {
                        val b = r.value
                        queryOkToLua(boundsToLua(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ))
                    }
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("getCurrentPass", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireQuery()?.let { return it }
                return when (val r = pipelineManager.getCurrentPass()) {
                    is QueryResult.Ok -> queryOkToLua(LuaValue.valueOf(r.value))
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("getCurrentStage", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireQuery()?.let { return it }
                return when (val r = pipelineManager.getCurrentStage()) {
                    is QueryResult.Ok -> queryOkToLua(LuaValue.valueOf(r.value))
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("getStageList", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireQuery()?.let { return it }
                return when (val r = pipelineManager.getStageList()) {
                    is QueryResult.Ok -> queryOkToLua(stringListToLua(r.value))
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("getStageOrder", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireQuery()?.let { return it }
                return when (val r = pipelineManager.getStageOrder()) {
                    is QueryResult.Ok -> queryOkToLua(stringListToLua(r.value))
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("getBudgetRemaining", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireQuery()?.let { return it }
                return when (val r = pipelineManager.getBudgetRemaining()) {
                    is QueryResult.Ok -> queryOkToLua(LuaValue.valueOf(r.value))
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("getPassWriteCount", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "worldgen.getPassWriteCount expects a passId string.")
                }
                return when (val r = pipelineManager.getPassWriteCount(arg.tojstring(), callerModId = modId)) {
                    is QueryResult.Ok -> queryOkToLua(LuaValue.valueOf(r.value))
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("getPassMetadata", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "worldgen.getPassMetadata expects a passId string.")
                }
                return when (val r = pipelineManager.getPassMetadata(arg.tojstring(), callerModId = modId)) {
                    is QueryResult.Ok -> {
                        val m = r.value
                        queryOkToLua(LuaTable().apply {
                            set("id", LuaValue.valueOf(m.id))
                            set("ownerModId", LuaValue.valueOf(m.ownerModId))
                            set("stage", LuaValue.valueOf(m.stage))
                            set("verb", LuaValue.valueOf(m.verb))
                            set("before", stringListToLua(m.before))
                            set("after", stringListToLua(m.after))
                            set("cancelled", LuaValue.valueOf(m.cancelled))
                            set("writeCount", LuaValue.valueOf(m.writeCount))
                            set("forceStructures", LuaValue.valueOf(m.forceStructures))
                        })
                    }
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("getPassesForStage", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "worldgen.getPassesForStage expects a stage string.")
                }
                return when (val r = pipelineManager.getPassesForStage(arg.tojstring())) {
                    is QueryResult.Ok -> queryOkToLua(stringListToLua(r.value))
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("getStructureAt", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireQuery()?.let { return it }
                if (args.narg() < 3) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "worldgen.getStructureAt expects (x, y, z).")
                }
                return when (val r = pipelineManager.getStructureAt(args.checkint(1), args.checkint(2), args.checkint(3))) {
                    is QueryResult.Ok -> {
                        val s = r.value
                        if (s == null) {
                            queryOkToLua(LuaValue.NIL)
                        } else {
                            queryOkToLua(LuaTable().apply {
                                set("id", LuaValue.valueOf(s.structureId))
                                set("type", LuaValue.valueOf(s.type))
                                set("bounds", boundsToLua(s.bounds.minX, s.bounds.minY, s.bounds.minZ, s.bounds.maxX, s.bounds.maxY, s.bounds.maxZ))
                            })
                        }
                    }
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("getStructureBounds", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "worldgen.getStructureBounds expects a structureId string.")
                }
                return when (val r = pipelineManager.getStructureBounds(arg.tojstring())) {
                    is QueryResult.Ok -> {
                        val b = r.value
                        queryOkToLua(boundsToLua(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ))
                    }
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("isStructureBlock", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireQuery()?.let { return it }
                if (args.narg() < 3) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "worldgen.isStructureBlock expects (x, y, z).")
                }
                return when (val r = pipelineManager.isStructureBlock(args.checkint(1), args.checkint(2), args.checkint(3))) {
                    is QueryResult.Ok -> queryOkToLua(LuaValue.valueOf(r.value))
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("isChunkGenerated", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                requireQuery()?.let { return it }
                if (!arg1.isnumber() || !arg2.isnumber()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "worldgen.isChunkGenerated expects (cx, cz).")
                }
                return when (val r = pipelineManager.isChunkGenerated(arg1.toint(), arg2.toint())) {
                    is QueryResult.Ok -> queryOkToLua(LuaValue.valueOf(r.value))
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("getGeneratedRegions", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireQuery()?.let { return it }
                return when (val r = pipelineManager.getGeneratedRegions()) {
                    is QueryResult.Ok -> {
                        val arr = LuaTable()
                        for ((i, reg) in r.value.withIndex()) {
                            arr.set(i + 1, LuaTable().apply {
                                set("minCx", LuaValue.valueOf(reg.minCx))
                                set("minCz", LuaValue.valueOf(reg.minCz))
                                set("maxCx", LuaValue.valueOf(reg.maxCx))
                                set("maxCz", LuaValue.valueOf(reg.maxCz))
                            })
                        }
                        queryOkToLua(arr)
                    }
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                }
            }
        })

        table.set("removeOrdering", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!arg.isstring()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "worldgen.removeOrdering expects a passId string."))
                }
                val res = pipelineManager.removeOrdering(
                    callerModId = modId,
                    passId = arg.tojstring(),
                    hasCrossModCap = { hasCapability(ModCapabilities.WORLDGEN_PASS_CROSS_MOD) }
                )
                return apiResultToLua(res)
            }
        })

        table.set("cancelPass", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!arg.isstring()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "worldgen.cancelPass expects a passId string."))
                }
                val res = pipelineManager.cancelPass(
                    callerModId = modId,
                    passId = arg.tojstring(),
                    hasCancelCap = { hasCapability(ModCapabilities.WORLDGEN_CANCEL) },
                    hasCrossModCap = { hasCapability(ModCapabilities.WORLDGEN_PASS_CROSS_MOD) }
                )
                return apiResultToLua(res)
            }
        })

        table.set("onPassComplete", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.WORLDGEN_HOOK_REGISTER)) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.WORLDGEN_HOOK_REGISTER}' required."))
                }
                if (!arg1.isstring() || !arg2.isfunction()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "worldgen.onPassComplete expects (passId, callback)."))
                }
                val fn = arg2.checkfunction()
                val res = pipelineManager.onPassComplete(arg1.tojstring(), callerModId = modId) { payload ->
                    val tbl = LuaTable().apply {
                        set("passId", LuaValue.valueOf(payload.passId))
                        set("stage", LuaValue.valueOf(payload.stage))
                        set("writes", LuaValue.valueOf(payload.writes))
                        set("durationMs", LuaValue.valueOf(payload.durationMs))
                    }
                    invokeCallback(fn, arrayOf(tbl))
                }
                return apiResultToLua(res)
            }
        })

        table.set("onStageComplete", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.WORLDGEN_HOOK_REGISTER)) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.WORLDGEN_HOOK_REGISTER}' required."))
                }
                if (!arg1.isstring() || !arg2.isfunction()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "worldgen.onStageComplete expects (stage, callback)."))
                }
                val fn = arg2.checkfunction()
                val res = pipelineManager.onStageComplete(arg1.tojstring()) { payload ->
                    val tbl = LuaTable().apply {
                        set("stage", LuaValue.valueOf(payload.stage))
                        set("passesCompleted", LuaValue.valueOf(payload.passesCompleted))
                        set("durationMs", LuaValue.valueOf(payload.durationMs))
                    }
                    invokeCallback(fn, arrayOf(tbl))
                }
                return apiResultToLua(res)
            }
        })
    }

    fun attachWorldRuntimeAndEventsApi(
        table: LuaTable,
        modId: String,
        engine: TessellateEngine,
        eventDispatcher: ModEventDispatcher,
        hasCapability: (String) -> Boolean
    ) {
        fun requireSimRead(): LuaTable? {
            if (!hasCapability(ModCapabilities.WORLD_SIMULATION_READ)) {
                return queryErrorToLua(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.WORLD_SIMULATION_READ}' required.")
            }
            return null
        }

        table.set("getTickRate", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireSimRead()?.let { return it }
                return queryOkToLua(LuaValue.valueOf(engine.worldScene.world.tickScheduler.targetTps))
            }
        })

        table.set("getCurrentTPS", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireSimRead()?.let { return it }
                return queryOkToLua(LuaValue.valueOf(engine.worldScene.world.tickScheduler.currentTps))
            }
        })

        table.set("getLightingMode", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireSimRead()?.let { return it }
                val modeStr = when (engine.worldScene.world.lightEngine.modeController.mode) {
                    LightingMode.NORMAL -> "normal"
                    LightingMode.EAGER_WORLDGEN -> "eager"
                    LightingMode.FORCE_LAZYPROP -> "force_lazy"
                }
                return queryOkToLua(LuaValue.valueOf(modeStr))
            }
        })

        table.set("getSimulationState", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireSimRead()?.let { return it }
                val scheduler = engine.worldScene.world.tickScheduler
                val stateLabel = when {
                    engine.isPaused -> "paused"
                    scheduler.isThrottled -> "throttled"
                    else -> "running"
                }
                return queryOkToLua(LuaTable().apply {
                    set("state", LuaValue.valueOf(stateLabel))
                    set("currentTPS", LuaValue.valueOf(scheduler.currentTps))
                    set("targetTPS", LuaValue.valueOf(scheduler.targetTps))
                })
            }
        })

        table.set("isChunkLoaded", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                requireSimRead()?.let { return it }
                if (!arg1.isnumber() || !arg2.isnumber()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "world.isChunkLoaded expects (cx, cz).")
                }
                val loaded = engine.worldScene.world.isChunkColumnLoaded(arg1.tolong(), arg2.tolong())
                return queryOkToLua(LuaValue.valueOf(loaded))
            }
        })

        table.set("getDimension", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireSimRead()?.let { return it }
                return queryOkToLua(LuaValue.valueOf(engine.worldScene.world.dimensionId))
            }
        })

        table.set("onBlockChanged", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.WORLD_EVENT_BLOCK_CHANGED)) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.WORLD_EVENT_BLOCK_CHANGED}' required."))
                }
                if (!arg1.istable() || !arg2.isfunction()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "world.onBlockChanged expects ({ chunkRadius|blockRadius }, callback)."))
                }
                val opts = arg1.checktable()
                val rawBlockRadius = opts.get("blockRadius")
                val rawChunkRadius = opts.get("chunkRadius")
                val blockRadius = if (rawBlockRadius.isnumber()) rawBlockRadius.toint() else null
                val chunkRadius = if (rawChunkRadius.isnumber()) rawChunkRadius.toint() else null
                if ((blockRadius == null && chunkRadius == null) ||
                    (blockRadius != null && blockRadius < 0) ||
                    (chunkRadius != null && chunkRadius < 0)
                ) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "world.onBlockChanged requires non-negative chunkRadius or blockRadius."))
                }
                val ok = eventDispatcher.registerBlockChanged(
                    ModEventDispatcher.BlockChangedSubscription(
                        modId = modId,
                        callback = arg2.checkfunction(),
                        blockRadius = blockRadius,
                        chunkRadius = chunkRadius,
                        originProvider = {
                            val p = engine.worldScene.player
                            Triple(p.posX, p.posY, p.posZ)
                        }
                    )
                )
                return apiResultToLua(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })

        table.set("onChunkLoaded", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.WORLD_EVENT_CHUNK)) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.WORLD_EVENT_CHUNK}' required."))
                }
                if (!arg.isfunction()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "world.onChunkLoaded expects a function."))
                }
                val ok = eventDispatcher.registerChunkLoaded(modId, arg.checkfunction())
                return apiResultToLua(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })

        table.set("onChunkUnloaded", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.WORLD_EVENT_CHUNK)) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.WORLD_EVENT_CHUNK}' required."))
                }
                if (!arg.isfunction()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "world.onChunkUnloaded expects a function."))
                }
                val ok = eventDispatcher.registerChunkUnloaded(modId, arg.checkfunction())
                return apiResultToLua(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })
    }

    fun attachPlayerEventsApi(
        table: LuaTable,
        modId: String,
        eventDispatcher: ModEventDispatcher,
        hasCapability: (String) -> Boolean
    ) {
        table.set("onMove", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.PLAYER_EVENT)) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.PLAYER_EVENT}' required."))
                }
                if (!arg.isfunction()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "player.onMove expects a function."))
                }
                val ok = eventDispatcher.registerPlayerMove(modId, arg.checkfunction())
                return apiResultToLua(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached."))
            }
        })

        table.set("onDamage", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.PLAYER_EVENT)) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.PLAYER_EVENT}' required."))
                }
                if (!arg.isfunction()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "player.onDamage expects a function."))
                }
                val ok = eventDispatcher.registerPlayerDamage(modId, arg.checkfunction())
                return apiResultToLua(
                    if (ok) ApiResult.of(ApiResultCode.OK, "Stubbed until Survival Core.")
                    else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Subscriber limit reached.")
                )
            }
        })
    }

    fun attachTessellateLifecycleApi(
        table: LuaTable,
        modId: String,
        eventDispatcher: ModEventDispatcher
    ) {
        table.set("onUnload", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!arg.isfunction()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "tessellate.onUnload expects a function."))
                }
                val ok = eventDispatcher.registerOnUnload(modId, arg.checkfunction())
                return apiResultToLua(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Lifecycle limit reached."))
            }
        })

        table.set("onReload", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!arg.isfunction()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "tessellate.onReload expects a function."))
                }
                val ok = eventDispatcher.registerOnReload(modId, arg.checkfunction())
                return apiResultToLua(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Lifecycle limit reached."))
            }
        })

        table.set("onResolve", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!arg.isfunction()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "tessellate.onResolve expects a function."))
                }
                val ok = eventDispatcher.registerOnResolve(modId, arg.checkfunction())
                return apiResultToLua(if (ok) ApiResult.OK else ApiResult.of(ApiResultCode.INTERNAL_ERROR, "Lifecycle limit reached."))
            }
        })
    }

    fun attachModIdentityApi(
        table: LuaTable,
        modId: String,
        displayNameProvider: () -> String,
        stableIdentityProvider: () -> String,
        modTypeProvider: () -> ModType,
        declaredCapabilitiesProvider: () -> Set<String>,
        effectiveCapabilitiesProvider: () -> Set<String>,
        dependentsProvider: () -> List<String>,
        isEnabledProvider: (String) -> Boolean?,
        hasCapability: (String) -> Boolean
    ) {
        fun requireSelfRead(): LuaTable? {
            if (!hasCapability(ModCapabilities.MOD_SELF_READ)) {
                return queryErrorToLua(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.MOD_SELF_READ}' required.")
            }
            return null
        }

        table.set("getOwnIdentity", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireSelfRead()?.let { return it }
                return queryOkToLua(LuaTable().apply {
                    set("modId", LuaValue.valueOf(modId))
                    set("stableIdentity", LuaValue.valueOf(stableIdentityProvider()))
                    set("displayName", LuaValue.valueOf(displayNameProvider()))
                    set("modType", LuaValue.valueOf(modTypeProvider().name.lowercase()))
                })
            }
        })

        table.set("getNativeCapabilities", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireSelfRead()?.let { return it }
                return queryOkToLua(stringListToLua(declaredCapabilitiesProvider().sorted()))
            }
        })

        table.set("getCapabilities", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireSelfRead()?.let { return it }
                return queryOkToLua(stringListToLua(effectiveCapabilitiesProvider().sorted()))
            }
        })

        table.set("getDependents", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireSelfRead()?.let { return it }
                return queryOkToLua(stringListToLua(dependentsProvider().sorted()))
            }
        })

        table.set("isEnabled", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireSelfRead()?.let { return it }
                if (!arg.isstring()) {
                    return queryErrorToLua(ApiResultCode.INVALID_ARGUMENT.code, "mod.isEnabled expects a modId string.")
                }
                val targetId = arg.tojstring().trim()
                val enabled = isEnabledProvider(targetId)
                    ?: return queryErrorToLua(ModQueryCode.INVALID_MOD_ID.code, "Mod '$targetId' not found.")
                return queryOkToLua(LuaValue.valueOf(enabled))
            }
        })
    }

    fun buildBenchmarkTable(
        controller: AudioBenchmarkController,
        inWorldProvider: () -> Boolean,
        hasCapability: (String) -> Boolean
    ): LuaTable {
        val table = LuaTable()

        table.set("getLastResult", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                if (!hasCapability(ModCapabilities.BENCHMARK_QUERY)) {
                    return queryErrorToLua(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.BENCHMARK_QUERY}' required.")
                }
                return when (val r = controller.getLastResult()) {
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                    is QueryResult.Ok -> {
                        val p = r.value
                        val changesArr = LuaTable()
                        for ((i, c) in p.changes.withIndex()) {
                            changesArr.set(i + 1, LuaTable().apply {
                                set("key", LuaValue.valueOf(c.key.name.lowercase()))
                                set("label", LuaValue.valueOf(c.label))
                                set("currentValue", LuaValue.valueOf(c.currentDisplayValue))
                                set("proposedValue", LuaValue.valueOf(c.recommendedDisplayValue))
                                set("rawValue", LuaValue.valueOf(c.rawValue))
                                set("accepted", LuaValue.valueOf(c.accepted))
                            })
                        }
                        queryOkToLua(LuaTable().apply {
                            set("scope", LuaValue.valueOf(p.scope.name.lowercase()))
                            set("capturedAtEpochMs", LuaValue.valueOf(p.context.capturedAtEpochMs.toDouble()))
                            set("changes", changesArr)
                        })
                    }
                }
            }
        })

        table.set("getStaleness", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                if (!hasCapability(ModCapabilities.BENCHMARK_QUERY)) {
                    return queryErrorToLua(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.BENCHMARK_QUERY}' required.")
                }
                return when (val r = controller.getStaleness()) {
                    is QueryResult.Err -> queryErrorToLua(r.code, r.detail)
                    is QueryResult.Ok -> queryOkToLua(LuaTable().apply {
                        set("isStale", LuaValue.valueOf(r.value.isStale))
                        set("hasResult", LuaValue.valueOf(r.value.hasResult))
                        r.value.reason?.let { set("reason", LuaValue.valueOf(it)) }
                    })
                }
            }
        })

        table.set("cancel", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                if (!hasCapability(ModCapabilities.BENCHMARK_CANCEL)) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.BENCHMARK_CANCEL}' required."))
                }
                return apiResultToLua(controller.cancelRunningResult())
            }
        })

        table.set("trigger", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                if (!hasCapability(ModCapabilities.BENCHMARK_CANCEL)) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.BENCHMARK_CANCEL}' required."))
                }
                val scopeRaw = if (args.narg() >= 1 && !args.arg1().isnil()) args.arg1().tojstring().trim().lowercase() else "everything"
                val scope = when (scopeRaw) {
                    "everything", "all" -> BenchmarkScope.EVERYTHING
                    "audio", "audio_only" -> BenchmarkScope.AUDIO_ONLY
                    else -> return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Unknown benchmark scope '$scopeRaw'."))
                }
                return try {
                    controller.requestRecalibration(inWorld = inWorldProvider(), scope = scope)
                    apiResultToLua(ApiResult.OK)
                } catch (t: IllegalStateException) {
                    apiResultToLua(ApiResult.of(BenchmarkCode.UNAVAILABLE, t.message ?: "Benchmark unavailable while in world."))
                }
            }
        })

        return table
    }

    fun attachGameCapabilitiesApi(
        table: LuaTable,
        audioManager: AudioManager,
        hasCapability: (String) -> Boolean
    ) {
        table.set("getCapabilities", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                if (!hasCapability(ModCapabilities.GAME_CAPABILITIES_READ)) {
                    return queryErrorToLua(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.GAME_CAPABILITIES_READ}' required.")
                }
                val simdTbl = LuaTable()
                val simdRes = SimdDispatcher.getAllCapabilities()
                if (simdRes is QueryResult.Ok) {
                    for (cap in simdRes.value) {
                        simdTbl.set(cap.path.wireId, LuaTable().apply {
                            set("compiledIn", LuaValue.valueOf(cap.compiledIn))
                            set("deviceSupports", LuaValue.valueOf(cap.deviceSupports))
                            set("deferred", LuaValue.valueOf(cap.deferred))
                            set("available", LuaValue.valueOf(cap.isAvailable))
                            set("enabled", LuaValue.valueOf(SimdDispatcher.isPathEnabled(cap.path)))
                        })
                    }
                } else {
                    for (p in SimdPath.entries) {
                        simdTbl.set(p.wireId, LuaTable().apply {
                            set("compiledIn", LuaValue.FALSE)
                            set("deviceSupports", LuaValue.FALSE)
                            set("deferred", LuaValue.valueOf(p.isDeferred))
                            set("available", LuaValue.FALSE)
                            set("enabled", LuaValue.FALSE)
                        })
                    }
                }
                val audioCaps = audioManager.getCapabilities()
                val audioTbl = LuaTable().apply {
                    set("maxVoices", LuaValue.valueOf(audioCaps.maxVoices))
                    set("sampleRate", LuaValue.valueOf(audioCaps.sampleRate))
                }
                return queryOkToLua(LuaTable().apply {
                    set("platform", LuaValue.valueOf("Android"))
                    set("apiLevel", LuaValue.valueOf(Build.VERSION.SDK_INT))
                    set("simd", simdTbl)
                    set("audio", audioTbl)
                    set("worldgenPipeline", LuaValue.TRUE)
                    set("addonModel", LuaValue.TRUE)
                })
            }
        })
    }

    fun attachLoggingLevelApi(
        table: LuaTable,
        modId: String,
        loggingManager: ModLoggingManager,
        hasCapability: (String) -> Boolean
    ) {
        table.set("getLevel", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                if (!hasCapability(ModCapabilities.LOGGING_LEVEL_READ)) {
                    return queryErrorToLua(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.LOGGING_LEVEL_READ}' required.")
                }
                val eff = loggingManager.getEffectiveLevel(modId)
                return queryOkToLua(LuaValue.valueOf(eff.name.lowercase()))
            }
        })

        table.set("setLevel", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.LOGGING_LEVEL_MODIFY)) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.LOGGING_LEVEL_MODIFY}' required."))
                }
                if (!arg.isstring()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "logging.setLevel expects a level string."))
                }
                val parsed = ModLogLevel.fromWireName(arg.tojstring())
                    ?: return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Invalid log level '${arg.tojstring()}'."))
                loggingManager.setLevel(modId, parsed)
                return apiResultToLua(ApiResult.OK)
            }
        })

        table.set("setGlobalLevel", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.LOGGING_LEVEL_MODIFY_ALL)) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.LOGGING_LEVEL_MODIFY_ALL}' required."))
                }
                if (!arg.isstring()) {
                    return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "logging.setGlobalLevel expects a level string."))
                }
                val parsed = ModLogLevel.fromWireName(arg.tojstring())
                    ?: return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Invalid log level '${arg.tojstring()}'."))
                loggingManager.setGlobalLevel(parsed)
                return apiResultToLua(ApiResult.OK)
            }
        })
    }

    private fun luaTableToJsonObject(table: LuaTable): JSONObject {
        val obj = JSONObject()
        val keys = table.keys()
        for (k in keys) {
            val v = table.get(k)
            val keyStr = k.tojstring()
            when {
                v.isboolean() -> obj.put(keyStr, v.toboolean())
                v.isint() -> obj.put(keyStr, v.toint())
                v.isnumber() -> obj.put(keyStr, v.todouble())
                v.isstring() -> obj.put(keyStr, v.tojstring())
                v.istable() -> {
                    val sub = v.checktable()
                    if (sub.length() > 0) {
                        val arr = com.nitrous.tessellate.karmi.dom.KarmiJsonArray()
                        for (i in 1..sub.length()) {
                            val item = sub.get(i)
                            when {
                                item.isboolean() -> arr.put(item.toboolean())
                                item.isnumber() -> arr.put(item.todouble())
                                item.isstring() -> arr.put(item.tojstring())
                                item.istable() -> arr.put(luaTableToJsonObject(item.checktable()))
                            }
                        }
                        obj.put(keyStr, arr)
                    } else {
                        obj.put(keyStr, luaTableToJsonObject(sub))
                    }
                }
            }
        }
        return obj
    }

    private fun stringListToLua(values: List<String>): LuaTable {
        val tbl = LuaTable()
        for ((i, s) in values.withIndex()) tbl.set(i + 1, LuaValue.valueOf(s))
        return tbl
    }

    private fun apiResultToLua(result: ApiResult): LuaTable = LuaTable().apply {
        set("code", LuaValue.valueOf(result.code))
        set("ok", LuaValue.valueOf(result.isOk))
        if (result.detail != null) set("detail", LuaValue.valueOf(result.detail))
    }

    private fun queryOkToLua(data: LuaValue): LuaTable = LuaTable().apply {
        set("ok", LuaValue.TRUE)
        set("code", LuaValue.valueOf(ApiResultCode.OK.code))
        set("data", data)
    }

    private fun queryErrorToLua(code: Int, detail: String?): LuaTable = LuaTable().apply {
        set("ok", LuaValue.FALSE)
        set("code", LuaValue.valueOf(code))
        if (detail != null) set("detail", LuaValue.valueOf(detail))
    }
}
