package com.nitrous.tessellate.modding

import com.nitrous.tessellate.api.ApiResult
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.settings.ui.SettingsStrikeThroughManager
import com.nitrous.tessellate.settings.ui.StrikeTargetType
import com.nitrous.tessellate.ui.DebugHudLineProvider
import com.nitrous.tessellate.ui.DebugHudLineRegistry
import com.nitrous.tessellate.ui.HudColumn
import com.nitrous.tessellate.ui.HudLinePlacement
import com.nitrous.tessellate.ui.HudRefreshCadence
import com.nitrous.tessellate.ui.SlidingToastManager
import com.nitrous.tessellate.ui.ToastInfo
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.Varargs
import org.luaj.vm2.lib.OneArgFunction
import org.luaj.vm2.lib.ThreeArgFunction
import org.luaj.vm2.lib.VarArgFunction
import org.luaj.vm2.lib.ZeroArgFunction

/**
 * LuaKT bridges for TDD-035.2:
 * - `ui.toast` (`show`, `dismiss`, `dismissAll`, `getQueue`) gated on `ui.toast`
 * - `addon.<namespace>.<verb>` (`content`, `settings`, `worldgen`, `audio`, `scratchpad`)
 * - `mod.isLoaded`, `mod.getLoadedMods`, `mod.declareHook`, `mod.fireHook`
 */
object LuaToastAndAddonApi {

    fun buildUiTable(
        modId: String,
        toastManager: SlidingToastManager,
        hasCapability: (String) -> Boolean,
        onEnqueued: () -> Unit = {},
        debugHudRegistry: DebugHudLineRegistry? = null
    ): LuaTable {
        val ui = LuaTable()
        val toast = LuaTable()

        toast.set("show", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!arg.isstring()) {
                    return apiResultToLua(
                        ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "ui.toast.show expects a JSON string.")
                    )
                }
                val (res, handle) = toastManager.enqueueFromJson(
                    toastJson = arg.tojstring(),
                    ownerModId = modId,
                    hasToastCapability = { hasCapability(ModCapabilities.UI_TOAST) }
                )
                if (res.isOk) {
                    onEnqueued()
                }
                val tbl = apiResultToLua(res)
                if (handle != null) {
                    tbl.set("handle", LuaValue.valueOf(handle.toDouble()))
                }
                return tbl
            }
        })

        toast.set("dismiss", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                if (!hasCapability(ModCapabilities.UI_TOAST)) {
                    return apiResultToLua(
                        ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.UI_TOAST}' required.")
                    )
                }
                if (!arg.isnumber()) {
                    return apiResultToLua(
                        ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "ui.toast.dismiss expects a numeric handle.")
                    )
                }
                return apiResultToLua(toastManager.dismiss(arg.tolong()))
            }
        })

        toast.set("dismissAll", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                if (!hasCapability(ModCapabilities.UI_TOAST)) {
                    return apiResultToLua(
                        ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.UI_TOAST}' required.")
                    )
                }
                return apiResultToLua(toastManager.dismissAll())
            }
        })

        toast.set("getQueue", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                if (!hasCapability(ModCapabilities.UI_TOAST)) {
                    return queryErrorToLua(ApiResultCode.NO_PERMISSION.code, "Capability '${ModCapabilities.UI_TOAST}' required.")
                }
                return when (val q = toastManager.getQueue()) {
                    is QueryResult.Err -> queryErrorToLua(q.code, q.detail)
                    is QueryResult.Ok -> {
                        val arr = LuaTable()
                        for ((idx, info) in q.value.withIndex()) {
                            arr.set(idx + 1, toastInfoToLua(info))
                        }
                        queryOkToLua(arr)
                    }
                }
            }
        })

        ui.set("toast", toast)

        if (debugHudRegistry != null) {
            val debugHud = LuaTable()
            debugHud.set("addLine", object : VarArgFunction() {
                override fun invoke(args: Varargs): Varargs {
                    if (!hasCapability(ModCapabilities.UI_DEBUG_HUD)) {
                        return apiResultToLua(
                            ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.UI_DEBUG_HUD}' required.")
                        )
                    }
                    val providerId = args.optjstring(1, "").trim()
                    val columnRaw = args.optjstring(2, "left").trim().lowercase()
                    val column = if (columnRaw == "right") HudColumn.RIGHT else HudColumn.LEFT
                    val supplierOrText = args.arg(3)
                    val placementRaw = args.optjstring(4, "after").trim().lowercase()
                    val placement = when (placementRaw) {
                        "before" -> HudLinePlacement.BEFORE
                        "slot" -> HudLinePlacement.SLOT
                        else -> HudLinePlacement.AFTER
                    }
                    val anchorOrSlot = args.arg(5)
                    val anchorId = if (anchorOrSlot.isstring()) anchorOrSlot.tojstring() else null
                    val slotIdx = if (anchorOrSlot.isnumber()) anchorOrSlot.toint().coerceAtLeast(0) else Int.MAX_VALUE
                    val cadenceRaw = args.optjstring(6, "tick").trim().lowercase()
                    val cadence = if (cadenceRaw == "frame" || cadenceRaw == "ui") {
                        HudRefreshCadence.FRAME_UI_HZ
                    } else {
                        HudRefreshCadence.TICK_20HZ
                    }
                    if (providerId.isEmpty()) {
                        return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "providerId must not be empty."))
                    }
                    val supplier: () -> List<String> = when {
                        supplierOrText.isfunction() -> {
                            {
                                val res = supplierOrText.call()
                                if (res.istable()) {
                                    val t = res.checktable()
                                    val len = minOf(t.length(), debugHudRegistry.maxLinesPerProvider)
                                    ArrayList<String>(len).apply {
                                        for (idx in 1..len) {
                                            add(t.get(idx).optjstring(""))
                                        }
                                    }
                                } else if (!res.isnil()) {
                                    listOf(res.optjstring(""))
                                } else {
                                    emptyList()
                                }
                            }
                        }
                        supplierOrText.istable() -> {
                            val t = supplierOrText.checktable()
                            val len = minOf(t.length(), debugHudRegistry.maxLinesPerProvider)
                            val frozen = ArrayList<String>(len).apply {
                                for (idx in 1..len) add(t.get(idx).optjstring(""))
                            }
                            ({ frozen })
                        }
                        supplierOrText.isstring() -> {
                            val text = supplierOrText.tojstring()
                            ({ listOf(text) })
                        }
                        else -> return apiResultToLua(
                            ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "addLine expects string, table, or function as arg 3.")
                        )
                    }
                    val ok = debugHudRegistry.registerProvider(
                        DebugHudLineProvider(
                            providerId = providerId,
                            ownerModId = modId,
                            column = column,
                            placement = placement,
                            anchorLineId = anchorId,
                            slotIndex = slotIdx,
                            cadence = cadence,
                            linesSupplier = supplier
                        )
                    )
                    return if (ok) {
                        apiResultToLua(ApiResult.ok())
                    } else {
                        apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Debug HUD provider limit reached."))
                    }
                }
            })
            debugHud.set("removeLine", object : OneArgFunction() {
                override fun call(arg: LuaValue): LuaValue {
                    if (!hasCapability(ModCapabilities.UI_DEBUG_HUD)) {
                        return apiResultToLua(
                            ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.UI_DEBUG_HUD}' required.")
                        )
                    }
                    val id = arg.optjstring("").trim()
                    if (id.isEmpty()) {
                        return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "providerId must not be empty."))
                    }
                    debugHudRegistry.unregisterProvider(id, modId)
                    return apiResultToLua(ApiResult.ok())
                }
            })
            debugHud.set("hideVanillaLine", object : OneArgFunction() {
                override fun call(arg: LuaValue): LuaValue {
                    if (!hasCapability(ModCapabilities.UI_DEBUG_HUD)) {
                        return apiResultToLua(
                            ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.UI_DEBUG_HUD}' required.")
                        )
                    }
                    debugHudRegistry.hideVanillaLine(arg.optjstring(""))
                    return apiResultToLua(ApiResult.ok())
                }
            })
            debugHud.set("restoreVanillaLine", object : OneArgFunction() {
                override fun call(arg: LuaValue): LuaValue {
                    if (!hasCapability(ModCapabilities.UI_DEBUG_HUD)) {
                        return apiResultToLua(
                            ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.UI_DEBUG_HUD}' required.")
                        )
                    }
                    debugHudRegistry.restoreVanillaLine(arg.optjstring(""))
                    return apiResultToLua(ApiResult.ok())
                }
            })
            debugHud.set("clear", object : ZeroArgFunction() {
                override fun call(): LuaValue {
                    if (!hasCapability(ModCapabilities.UI_DEBUG_HUD)) {
                        return apiResultToLua(
                            ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '${ModCapabilities.UI_DEBUG_HUD}' required.")
                        )
                    }
                    debugHudRegistry.unregisterMod(modId)
                    return apiResultToLua(ApiResult.ok())
                }
            })
            ui.set("debugHud", debugHud)
        }
        return ui
    }

    fun attachModLifecycleAndHooks(
        modTable: LuaTable,
        modId: String,
        addonManager: AddonManager
    ) {
        // Ungated Self/Normal queries (TDD-035.2 §4.6)
        modTable.set("isLoaded", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                val targetId = if (arg.isstring()) arg.tojstring() else null
                return when (val q = addonManager.isModLoaded(targetId)) {
                    is QueryResult.Ok -> queryOkToLua(LuaValue.valueOf(q.value))
                    is QueryResult.Err -> queryErrorToLua(q.code, q.detail)
                }
            }
        })

        modTable.set("getLoadedMods", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                return when (val q = addonManager.getLoadedMods()) {
                    is QueryResult.Ok -> {
                        val arr = LuaTable()
                        for ((idx, id) in q.value.withIndex()) {
                            arr.set(idx + 1, LuaValue.valueOf(id))
                        }
                        queryOkToLua(arr)
                    }
                    is QueryResult.Err -> queryErrorToLua(q.code, q.detail)
                }
            }
        })

        modTable.set("declareHook", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                val nsRaw = args.optjstring(1, "")
                val ns = AddonNamespace.fromWireName(nsRaw)
                    ?: return apiResultToLua(
                        ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Unknown hook namespace '$nsRaw'.")
                    )
                val hookName = args.optjstring(2, "")
                val cb = if (args.narg() >= 3 && args.arg(3).isfunction()) args.arg(3) else null
                val defaultHandler = cb?.let { fn ->
                    HookInterceptor { hookArgs ->
                        val ret = fn.call(hookArgsToLua(hookArgs))
                        luaToInterceptResult(ret, hookArgs)
                    }
                }
                return apiResultToLua(addonManager.declareHook(modId, ns, hookName, defaultHandler))
            }
        })

        modTable.set("fireHook", object : ThreeArgFunction() {
            override fun call(nsArg: LuaValue, hookArg: LuaValue, dataArg: LuaValue): LuaValue {
                val ns = AddonNamespace.fromWireName(nsArg.optjstring(""))
                    ?: return LuaValue.NIL
                val hookName = hookArg.optjstring("")
                val typedArgs = luaToHookArgs(ns, dataArg)
                return interceptResultToLua(addonManager.fireHook(modId, ns, hookName, typedArgs))
            }
        })
    }

    fun buildAddonTable(
        modId: String,
        addonManager: AddonManager,
        strikeThroughManager: SettingsStrikeThroughManager,
        stableIdentityProvider: () -> String,
        hasCapability: (String) -> Boolean,
        scratchpadAccessor: (targetModId: String) -> LuaTable?
    ): LuaTable {
        val root = LuaTable()

        for (ns in AddonNamespace.entries) {
            val nsTable = LuaTable()

            // Intercept sub-table: addon.<ns>.intercept.register(targetModId, hookName, callback)
            val interceptTbl = LuaTable()
            interceptTbl.set("register", object : ThreeArgFunction() {
                override fun call(targetArg: LuaValue, hookArg: LuaValue, cbArg: LuaValue): LuaValue {
                    val targetModId = targetArg.optjstring("")
                    val hookName = hookArg.optjstring("")
                    if (!cbArg.isfunction()) {
                        return apiResultToLua(
                            ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Intercept callback must be a function.")
                        )
                    }
                    val res = addonManager.registerInterceptor(
                        addonModId = modId,
                        namespace = ns,
                        targetModId = targetModId,
                        hookName = hookName,
                        callback = HookInterceptor { hookArgs ->
                            val ret = cbArg.call(hookArgsToLua(hookArgs))
                            luaToInterceptResult(ret, hookArgs)
                        }
                    )
                    return apiResultToLua(res)
                }
            })
            nsTable.set("intercept", interceptTbl)

            // Guarded verbs for add/modify/remove
            nsTable.set("checkAccess", object : VarArgFunction() {
                override fun invoke(args: Varargs): Varargs {
                    val verb = AddonVerb.fromWireName(args.optjstring(1, ""))
                        ?: return apiResultToLua(ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Unknown addon verb."))
                    val targetModId = args.optjstring(2, "")
                    val cap = ModCapabilities.addonCapabilityFor(ns.wireName, verb.wireName)
                    return apiResultToLua(addonManager.checkAddonGrant(modId, cap, targetModId))
                }
            })

            if (ns == AddonNamespace.SETTINGS) {
                nsTable.set("strikeThrough", object : VarArgFunction() {
                    override fun invoke(args: Varargs): Varargs {
                        val targetModId = args.optjstring(1, "")
                        val targetTypeRaw = args.optjstring(2, "setting").trim().lowercase()
                        val targetId = args.optjstring(3, "")
                        val reason = args.optjstring(4, null)
                        val grantCheck = addonManager.checkAddonGrant(
                            modId,
                            ModCapabilities.ADDON_SETTINGS_STRIKE_THROUGH,
                            targetModId
                        )
                        if (!grantCheck.isOk) return apiResultToLua(grantCheck)
                        val targetType = when (targetTypeRaw) {
                            "tab" -> StrikeTargetType.TAB
                            "section" -> StrikeTargetType.SECTION
                            else -> StrikeTargetType.SETTING
                        }
                        val res = strikeThroughManager.applyStrike(
                            actorModId = modId,
                            stableIdentity = stableIdentityProvider(),
                            targetType = targetType,
                            targetId = targetId,
                            targetOwnerModId = targetModId,
                            reason = reason,
                            hasCapability = { cap ->
                                cap == ModCapabilities.SETTINGS_STRIKE_THROUGH_OTHER_MODS || hasCapability(cap)
                            }
                        )
                        return apiResultToLua(res)
                    }
                })
            }

            if (ns == AddonNamespace.SCRATCHPAD) {
                nsTable.set("remove", object : VarArgFunction() {
                    override fun invoke(args: Varargs): Varargs {
                        val targetModId = args.optjstring(1, "")
                        val key = args.optjstring(2, "")
                        val hasExpected = args.narg() >= 3 && !args.arg(3).isnil()
                        val expected: Any? = if (hasExpected) luaScalarToAny(args.arg(3)) else null
                        val targetPad = scratchpadAccessor(targetModId)
                            ?: return apiResultToLua(
                                ApiResult.of(
                                    com.nitrous.tessellate.api.AddonCode.TARGET_NOT_LOADED,
                                    "Target mod '$targetModId' scratchpad is not loaded."
                                )
                            )
                        val res = addonManager.removeScratchpadEntry(
                            callerModId = modId,
                            targetModId = targetModId,
                            key = key,
                            hasExpectedValue = hasExpected,
                            expectedValue = expected,
                            actualResourceOwnerModId = targetModId,
                            readCurrent = { k -> luaScalarToAny(targetPad.get(k)) },
                            deleteKey = { k ->
                                val existed = !targetPad.get(k).isnil()
                                if (existed) {
                                    targetPad.set(k, LuaValue.NIL)
                                }
                                existed
                            }
                        )
                        return apiResultToLua(res)
                    }
                })
            }

            root.set(ns.wireName, nsTable)
        }
        return root
    }

    private fun toastInfoToLua(info: ToastInfo): LuaTable {
        val tbl = LuaTable()
        tbl.set("handle", LuaValue.valueOf(info.handle.toDouble()))
        tbl.set("title", LuaValue.valueOf(info.title))
        tbl.set("body", LuaValue.valueOf(info.body))
        tbl.set("category", LuaValue.valueOf(info.category))
        tbl.set("priority", LuaValue.valueOf(info.priority))
        tbl.set("duration", LuaValue.valueOf(info.durationMs.toDouble()))
        tbl.set("sticky", LuaValue.valueOf(info.sticky))
        tbl.set("ownerModId", LuaValue.valueOf(info.ownerModId))
        tbl.set("isActive", LuaValue.valueOf(info.isActive))
        info.iconType?.let { tbl.set("iconType", LuaValue.valueOf(it)) }
        info.iconRef?.let { tbl.set("iconRef", LuaValue.valueOf(it)) }
        tbl.set("modelPending", LuaValue.valueOf(info.modelPending))
        info.actionLabel?.let { tbl.set("actionLabel", LuaValue.valueOf(it)) }
        return tbl
    }

    private fun hookArgsToLua(args: HookArgs): LuaTable {
        val tbl = LuaTable()
        when (args) {
            is HookArgs.Content -> {
                tbl.set("blockId", LuaValue.valueOf(args.blockId))
                tbl.set("x", LuaValue.valueOf(args.x))
                tbl.set("y", LuaValue.valueOf(args.y))
                tbl.set("z", LuaValue.valueOf(args.z))
            }
            is HookArgs.Settings -> {
                tbl.set("settingId", LuaValue.valueOf(args.settingId))
                tbl.set("oldValue", anyToLua(args.oldValue))
                tbl.set("newValue", anyToLua(args.newValue))
            }
            is HookArgs.Worldgen -> {
                tbl.set("passId", LuaValue.valueOf(args.passId))
                tbl.set("stage", LuaValue.valueOf(args.stage))
                tbl.set("chunkX", LuaValue.valueOf(args.chunkX))
                tbl.set("chunkZ", LuaValue.valueOf(args.chunkZ))
            }
            is HookArgs.Audio -> {
                tbl.set("soundId", LuaValue.valueOf(args.soundId))
                tbl.set("handle", LuaValue.valueOf(args.handle.toDouble()))
            }
            is HookArgs.Scratchpad -> {
                tbl.set("key", LuaValue.valueOf(args.key))
                tbl.set("value", anyToLua(args.value))
            }
        }
        return tbl
    }

    private fun luaToHookArgs(ns: AddonNamespace, value: LuaValue): HookArgs {
        val tbl = if (value.istable()) value.checktable() else LuaTable()
        return when (ns) {
            AddonNamespace.CONTENT -> HookArgs.Content(
                blockId = tbl.get("blockId").optjstring(""),
                x = tbl.get("x").optint(0),
                y = tbl.get("y").optint(0),
                z = tbl.get("z").optint(0)
            )
            AddonNamespace.SETTINGS -> HookArgs.Settings(
                settingId = tbl.get("settingId").optjstring(""),
                oldValue = luaScalarToAny(tbl.get("oldValue")),
                newValue = luaScalarToAny(tbl.get("newValue"))
            )
            AddonNamespace.WORLDGEN -> HookArgs.Worldgen(
                passId = tbl.get("passId").optjstring(""),
                stage = tbl.get("stage").optjstring(""),
                chunkX = tbl.get("chunkX").optint(0),
                chunkZ = tbl.get("chunkZ").optint(0)
            )
            AddonNamespace.AUDIO -> HookArgs.Audio(
                soundId = tbl.get("soundId").optjstring(""),
                handle = if (tbl.get("handle").isnumber()) tbl.get("handle").tolong() else 0L
            )
            AddonNamespace.SCRATCHPAD -> HookArgs.Scratchpad(
                key = tbl.get("key").optjstring(""),
                value = luaScalarToAny(tbl.get("value"))
            )
        }
    }

    private fun luaToInterceptResult(ret: LuaValue, fallback: HookArgs): InterceptResult {
        if (!ret.istable()) {
            return if (ret.isboolean() && !ret.toboolean()) InterceptResult.Cancel else InterceptResult.Observe(fallback)
        }
        val tbl = ret.checktable()
        val action = tbl.get("action").optjstring("observe").lowercase()
        return when (action) {
            "cancel" -> InterceptResult.Cancel
            "modified", "modify" -> {
                val ns = when (fallback) {
                    is HookArgs.Content -> AddonNamespace.CONTENT
                    is HookArgs.Settings -> AddonNamespace.SETTINGS
                    is HookArgs.Worldgen -> AddonNamespace.WORLDGEN
                    is HookArgs.Audio -> AddonNamespace.AUDIO
                    is HookArgs.Scratchpad -> AddonNamespace.SCRATCHPAD
                }
                val nextArgsVal = tbl.get("args")
                InterceptResult.Modified(
                    if (nextArgsVal.istable()) luaToHookArgs(ns, nextArgsVal) else fallback
                )
            }
            else -> InterceptResult.Observe(fallback)
        }
    }

    private fun interceptResultToLua(res: InterceptResult): LuaTable {
        val tbl = LuaTable()
        when (res) {
            is InterceptResult.Cancel -> {
                tbl.set("action", LuaValue.valueOf("cancel"))
                tbl.set("cancelled", LuaValue.TRUE)
            }
            is InterceptResult.Modified -> {
                tbl.set("action", LuaValue.valueOf("modified"))
                tbl.set("cancelled", LuaValue.FALSE)
                tbl.set("args", hookArgsToLua(res.args))
            }
            is InterceptResult.Observe -> {
                tbl.set("action", LuaValue.valueOf("observe"))
                tbl.set("cancelled", LuaValue.FALSE)
                tbl.set("args", hookArgsToLua(res.args))
            }
        }
        return tbl
    }

    private fun luaScalarToAny(v: LuaValue): Any? = when {
        v.isnil() -> null
        v.isboolean() -> v.toboolean()
        v.isint() -> v.toint()
        v.isnumber() -> v.todouble()
        v.isstring() -> v.tojstring()
        else -> v.tojstring()
    }

    private fun anyToLua(v: Any?): LuaValue = when (v) {
        null -> LuaValue.NIL
        is Boolean -> LuaValue.valueOf(v)
        is Int -> LuaValue.valueOf(v)
        is Long -> LuaValue.valueOf(v.toDouble())
        is Float -> LuaValue.valueOf(v.toDouble())
        is Double -> LuaValue.valueOf(v)
        is String -> LuaValue.valueOf(v)
        else -> LuaValue.valueOf(v.toString())
    }

    private fun apiResultToLua(res: ApiResult): LuaTable {
        val tbl = LuaTable()
        tbl.set("ok", LuaValue.valueOf(res.isOk))
        tbl.set("code", LuaValue.valueOf(res.code))
        if (res.detail != null) {
            tbl.set("detail", LuaValue.valueOf(res.detail))
        }
        return tbl
    }

    private fun queryOkToLua(data: LuaValue): LuaTable {
        val tbl = LuaTable()
        tbl.set("ok", LuaValue.TRUE)
        tbl.set("code", LuaValue.valueOf(ApiResultCode.OK.code))
        tbl.set("data", data)
        return tbl
    }

    private fun queryErrorToLua(code: Int, detail: String?): LuaTable {
        val tbl = LuaTable()
        tbl.set("ok", LuaValue.FALSE)
        tbl.set("code", LuaValue.valueOf(code))
        if (detail != null) {
            tbl.set("detail", LuaValue.valueOf(detail))
        }
        return tbl
    }
}
