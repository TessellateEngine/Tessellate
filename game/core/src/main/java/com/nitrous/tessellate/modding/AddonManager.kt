package com.nitrous.tessellate.modding

import com.nitrous.tessellate.api.AddonCode
import com.nitrous.tessellate.api.ApiResult
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.ModQueryCode
import com.nitrous.tessellate.api.QueryResult
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Five namespaces in the TDD-035.2 §4.1 addon 5×4 matrix.
 */
enum class AddonNamespace(val wireName: String) {
    CONTENT("content"),
    SETTINGS("settings"),
    WORLDGEN("worldgen"),
    AUDIO("audio"),
    SCRATCHPAD("scratchpad");

    companion object {
        fun fromWireName(raw: String?): AddonNamespace? {
            val clean = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.wireName == clean }
        }
    }
}

/**
 * Four verbs in the TDD-035.2 §4.1 addon 5×4 matrix.
 * `add` / `modify` / `remove` = Addon reach, Normal tier.
 * `intercept` = Addon reach, Warning tier.
 */
enum class AddonVerb(val wireName: String) {
    ADD("add"),
    MODIFY("modify"),
    REMOVE("remove"),
    INTERCEPT("intercept");

    companion object {
        fun fromWireName(raw: String?): AddonVerb? {
            val clean = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.wireName == clean }
        }
    }
}

/**
 * Typed per-namespace hook arguments (TDD-035.2 §4.3 — zero map allocation).
 */
sealed class HookArgs {
    data class Content(val blockId: String, val x: Int, val y: Int, val z: Int) : HookArgs()
    data class Settings(val settingId: String, val oldValue: Any?, val newValue: Any?) : HookArgs()
    data class Worldgen(val passId: String, val stage: String, val chunkX: Int, val chunkZ: Int) : HookArgs()
    data class Audio(val soundId: String, val handle: Long) : HookArgs()
    data class Scratchpad(val key: String, val value: Any?) : HookArgs()
}

/**
 * Result returned by hook interceptors and `mod.fireHook` (TDD-035.2 §4.3).
 */
sealed class InterceptResult {
    data class Observe(val args: HookArgs) : InterceptResult()
    data class Modified(val args: HookArgs) : InterceptResult()
    object Cancel : InterceptResult()
}

fun interface HookInterceptor {
    fun onIntercept(args: HookArgs): InterceptResult
}

/**
 * Runtime state of an immutable target-bound addon grant (TDD-035.2 §4.4–4.5).
 */
data class ActiveAddonGrant(
    val addonModId: String,
    val capability: String,
    val targetModId: String,
    val force: Boolean,
    @Volatile var boundTargetIdentity: String? = null,
    @Volatile var active: Boolean = false
)

/**
 * Snapshot returned by `addon.info.get(targetModId)` (TDD-035.7a §2.7).
 */
data class DeclaredHookInfo(
    val namespace: String,
    val hookName: String
)

data class ConnectedAddonInfo(
    val modId: String,
    val capabilities: List<String>,
    val active: Boolean
)

data class TargetAddonInfo(
    val targetModId: String,
    val hooks: List<DeclaredHookInfo>,
    val addons: List<ConnectedAddonInfo>
)

/**
 * Central manager for TDD-035.2 §4 Addon Model, Hook Declaration/Interception,
 * Target-Bound Consent Grants, and Safeguards.
 *
 * Explicit contract notes:
 * - Multiple addons intercepting the same target hook have **no ordering guarantee**.
 * - Absent-target grants stay **delayed/inactive** until the target registers, unless `force = true`.
 * - Target unload deactivates grants without silent transfer to a different mod reusing the same ID
 *   (verified via `stableIdentity`).
 */
class AddonManager {

    private data class HookKey(val ownerModId: String, val namespace: AddonNamespace, val hookName: String)
    private class HookSlot(val defaultHandler: HookInterceptor?)

    private val lock = Any()
    private val loadedTargets = ConcurrentHashMap<String, String>() // normModId -> stableIdentity
    private val grantsByAddon = ConcurrentHashMap<String, CopyOnWriteArrayList<ActiveAddonGrant>>()
    private val declaredHooks = ConcurrentHashMap<HookKey, HookSlot>()
    private val hookInterceptors = ConcurrentHashMap<HookKey, CopyOnWriteArrayList<Pair<String, HookInterceptor>>>()

    private fun normId(raw: String?): String? = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    /**
     * Marks a host mod as loaded with its [stableIdentity].
     * Activates delayed grants targeting this mod (and reactivates previously bound grants
     * ONLY if the stable identity matches — preventing silent inheritance on ID reuse).
     */
    fun onModLoaded(modId: String, stableIdentity: String) {
        val norm = normId(modId) ?: return
        val identity = stableIdentity.trim().ifEmpty { "id:$norm" }
        synchronized(lock) {
            loadedTargets[norm] = identity
            for (list in grantsByAddon.values) {
                for (grant in list) {
                    if (grant.targetModId == norm) {
                        val bound = grant.boundTargetIdentity
                        if (bound == null) {
                            grant.boundTargetIdentity = identity
                            grant.active = true
                        } else if (bound == identity) {
                            grant.active = true
                        } else {
                            // Different mod reusing the same textual ID: NEVER inherit grant!
                            grant.active = false
                        }
                    }
                }
            }
        }
    }

    /**
     * Deactivates all addon grants targeting [modId] and unregisters its declared hooks.
     * Grants remain recorded as inactive so they reactivate if the SAME target returns.
     */
    fun onModUnloaded(modId: String) {
        val norm = normId(modId) ?: return
        synchronized(lock) {
            loadedTargets.remove(norm)
            for (list in grantsByAddon.values) {
                for (grant in list) {
                    if (grant.targetModId == norm) {
                        grant.active = false
                    }
                }
            }
            declaredHooks.keys.removeIf { it.ownerModId == norm }
            hookInterceptors.keys.removeIf { it.ownerModId == norm }
            // Also remove interceptors authored by the unloaded addon
            for (list in hookInterceptors.values) {
                list.removeIf { it.first == norm }
            }
        }
    }

    /**
     * Registers immutable target-bound grants declared by [addonModId].
     * Grants targeting absent mods stay delayed/inactive unless `force = true`.
     */
    fun registerGrants(addonModId: String, grants: Collection<TargetedCapabilityGrant>) {
        val normAddon = normId(addonModId) ?: return
        synchronized(lock) {
            val list = grantsByAddon.computeIfAbsent(normAddon) { CopyOnWriteArrayList() }
            list.clear()
            for (g in grants) {
                val target = g.normalizedTargetModId ?: continue
                if (!ModCapabilities.isKnownCapability(g.normalizedCapability)) continue
                val loadedIdentity = loadedTargets[target]
                val isActive = (loadedIdentity != null) || g.force
                list.add(
                    ActiveAddonGrant(
                        addonModId = normAddon,
                        capability = g.normalizedCapability,
                        targetModId = target,
                        force = g.force,
                        boundTargetIdentity = loadedIdentity,
                        active = isActive
                    )
                )
            }
        }
    }

    fun getGrantsForAddon(addonModId: String): List<ActiveAddonGrant> {
        val normAddon = normId(addonModId) ?: return emptyList()
        return grantsByAddon[normAddon]?.toList().orEmpty()
    }

    /**
     * Validates an addon call against target-bound grants, target lifecycle, and
     * immutable target substitution prevention (TDD-035.2 §4.5).
     */
    fun checkAddonGrant(
        callerModId: String,
        capability: String,
        targetModId: String
    ): ApiResult {
        val normCaller = normId(callerModId)
            ?: return ApiResult.of(ModQueryCode.INVALID_MOD_ID, "Invalid caller modId.")
        val normTarget = normId(targetModId)
            ?: return ApiResult.of(ModQueryCode.INVALID_MOD_ID, "Invalid targetModId '$targetModId'.")
        val cleanCap = capability.trim()
        val list = grantsByAddon[normCaller]
            ?: return ApiResult.of(ApiResultCode.NO_PERMISSION, "No addon grants held by '$normCaller'.")

        val matchingForCap = list.filter { it.capability == cleanCap }
        if (matchingForCap.isEmpty()) {
            return ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability '$cleanCap' not granted to '$normCaller'.")
        }

        val grant = matchingForCap.firstOrNull { it.targetModId == normTarget }
            ?: return ApiResult.of(
                AddonCode.TARGET_MISMATCH,
                "Grant for '$cleanCap' is bound to a different target mod (cannot substitute '$normTarget')."
            )

        if (!grant.active) {
            return if (loadedTargets.containsKey(normTarget)) {
                ApiResult.of(
                    AddonCode.TARGET_GRANT_INACTIVE,
                    "Grant for '$cleanCap' targeting '$normTarget' is inactive (target identity changed or revoked)."
                )
            } else {
                ApiResult.of(
                    AddonCode.TARGET_NOT_LOADED,
                    "Target mod '$normTarget' is not currently loaded."
                )
            }
        }
        return ApiResult.OK
    }

    /**
     * Runtime ownership safeguard: verifies both the addon grant AND that the target resource
     * actually belongs to the declared [targetModId] (TDD-035.2 §4.5).
     */
    fun validateAddonResourceAccess(
        callerModId: String,
        capability: String,
        targetModId: String,
        actualResourceOwnerModId: String
    ): ApiResult {
        val grantCheck = checkAddonGrant(callerModId, capability, targetModId)
        if (!grantCheck.isOk) return grantCheck
        val normTarget = normId(targetModId)
        val normOwner = normId(actualResourceOwnerModId)
        if (normTarget != normOwner) {
            return ApiResult.of(
                AddonCode.OWNER_MISMATCH,
                "Resource belongs to '$actualResourceOwnerModId', not declared target '$targetModId'."
            )
        }
        return ApiResult.OK
    }

    // -------------------------------------------------------------------------
    // Hook declaration & interception (TDD-035.2 §4.2–4.3)
    // -------------------------------------------------------------------------

    fun declareHook(
        hostModId: String,
        namespace: AddonNamespace,
        hookName: String,
        defaultHandler: HookInterceptor? = null
    ): ApiResult {
        val normHost = normId(hostModId)
            ?: return ApiResult.of(ModQueryCode.INVALID_MOD_ID, "Invalid host modId.")
        val cleanHook = hookName.trim().lowercase()
        if (cleanHook.isEmpty()) {
            return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Hook name must not be blank.")
        }
        val key = HookKey(normHost, namespace, cleanHook)
        declaredHooks[key] = HookSlot(defaultHandler)
        hookInterceptors.computeIfAbsent(key) { CopyOnWriteArrayList() }
        return ApiResult.OK
    }

    fun isHookDeclared(hostModId: String, namespace: AddonNamespace, hookName: String): Boolean {
        val normHost = normId(hostModId) ?: return false
        val cleanHook = hookName.trim().lowercase()
        return declaredHooks.containsKey(HookKey(normHost, namespace, cleanHook))
    }

    /**
     * Registers an addon interception callback against a host-declared hook point.
     * Undeclared hooks strictly fail with [AddonCode.HOOK_NOT_DECLARED].
     */
    fun registerInterceptor(
        addonModId: String,
        namespace: AddonNamespace,
        targetModId: String,
        hookName: String,
        callback: HookInterceptor
    ): ApiResult {
        val interceptCap = ModCapabilities.addonCapabilityFor(namespace.wireName, AddonVerb.INTERCEPT.wireName)
        val grantCheck = checkAddonGrant(addonModId, interceptCap, targetModId)
        if (!grantCheck.isOk) return grantCheck

        val normTarget = normId(targetModId)!!
        val normAddon = normId(addonModId)!!
        val cleanHook = hookName.trim().lowercase()
        if (cleanHook.isEmpty()) {
            return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Hook name must not be blank.")
        }
        val key = HookKey(normTarget, namespace, cleanHook)
        if (!declaredHooks.containsKey(key)) {
            return ApiResult.of(
                AddonCode.HOOK_NOT_DECLARED,
                "Hook '$cleanHook' is not declared by '$normTarget' in namespace '${namespace.wireName}'."
            )
        }
        val list = hookInterceptors.computeIfAbsent(key) { CopyOnWriteArrayList() }
        list.add(normAddon to callback)
        return ApiResult.OK
    }

    /**
     * Fires a declared hook with typed [HookArgs] (zero map allocation).
     * Multiple addons have no ordering guarantee. Any [InterceptResult.Cancel] aborts dispatch.
     */
    fun fireHook(
        hostModId: String,
        namespace: AddonNamespace,
        hookName: String,
        args: HookArgs
    ): InterceptResult {
        val normHost = normId(hostModId) ?: return InterceptResult.Observe(args)
        val cleanHook = hookName.trim().lowercase()
        val key = HookKey(normHost, namespace, cleanHook)
        val interceptors = hookInterceptors[key]

        var currentArgs = args
        var wasModified = false
        if (interceptors != null) {
            for (i in 0 until interceptors.size) {
                val entry = interceptors.getOrNull(i) ?: continue
                when (val res = entry.second.onIntercept(currentArgs)) {
                    is InterceptResult.Cancel -> return InterceptResult.Cancel
                    is InterceptResult.Modified -> {
                        currentArgs = res.args
                        wasModified = true
                    }
                    is InterceptResult.Observe -> {
                        // Pass through
                    }
                }
            }
        }
        val defaultHandler = declaredHooks[key]?.defaultHandler
        if (defaultHandler != null) {
            when (val res = defaultHandler.onIntercept(currentArgs)) {
                is InterceptResult.Cancel -> return InterceptResult.Cancel
                is InterceptResult.Modified -> {
                    currentArgs = res.args
                    wasModified = true
                }
                is InterceptResult.Observe -> Unit
            }
        }
        return if (wasModified) InterceptResult.Modified(currentArgs) else InterceptResult.Observe(currentArgs)
    }

    // -------------------------------------------------------------------------
    // Scratchpad removal safeguard (TDD-035.2 §4.5)
    // -------------------------------------------------------------------------

    /**
     * Removes a single key from a target mod's scratchpad.
     * If [hasExpectedValue] is true, removes only when current value equals [expectedValue].
     * Never removes the entire scratchpad.
     */
    fun removeScratchpadEntry(
        callerModId: String,
        targetModId: String,
        key: String,
        hasExpectedValue: Boolean,
        expectedValue: Any?,
        actualResourceOwnerModId: String,
        readCurrent: (String) -> Any?,
        deleteKey: (String) -> Boolean
    ): ApiResult {
        if (key.isBlank()) {
            return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Scratchpad key must not be blank (cannot remove entire scratchpad).")
        }
        val access = validateAddonResourceAccess(
            callerModId = callerModId,
            capability = ModCapabilities.ADDON_SCRATCHPAD_REMOVE,
            targetModId = targetModId,
            actualResourceOwnerModId = actualResourceOwnerModId
        )
        if (!access.isOk) return access

        if (hasExpectedValue) {
            val current = readCurrent(key)
            if (current != expectedValue) {
                return ApiResult.of(
                    AddonCode.RESOURCE_NOT_FOUND,
                    "Scratchpad key '$key' current value does not match expected value."
                )
            }
        }
        return if (deleteKey(key)) {
            ApiResult.OK
        } else {
            ApiResult.of(AddonCode.RESOURCE_NOT_FOUND, "Scratchpad key '$key' not found.")
        }
    }

    // -------------------------------------------------------------------------
    // Ungated mod queries (TDD-035.2 §4.6 — Self, Normal, ungated)
    // -------------------------------------------------------------------------

    fun isModLoaded(modId: String?): QueryResult<Boolean> {
        val norm = normId(modId)
            ?: return QueryResult.err(ModQueryCode.INVALID_MOD_ID, "modId must not be blank.")
        return QueryResult.ok(loadedTargets.containsKey(norm))
    }

    /**
     * Returns declared hooks and connected addons for [targetModId] (TDD-035.7a §2.7).
     * Requires [ModCapabilities.ADDON_INFO_READ] bound to [targetModId].
     */
    fun getAddonInfo(callerModId: String, targetModId: String): QueryResult<TargetAddonInfo> {
        val grantCheck = checkAddonGrant(callerModId, ModCapabilities.ADDON_INFO_READ, targetModId)
        if (!grantCheck.isOk) {
            return QueryResult.err(grantCheck.code, grantCheck.detail)
        }
        val normTarget = normId(targetModId)!!
        val hooks = declaredHooks.keys
            .filter { it.ownerModId == normTarget }
            .map { DeclaredHookInfo(namespace = it.namespace.wireName, hookName = it.hookName) }
            .sortedWith(compareBy({ it.namespace }, { it.hookName }))
        val byAddon = LinkedHashMap<String, MutableList<ActiveAddonGrant>>()
        for ((addonId, grants) in grantsByAddon) {
            for (g in grants) {
                if (g.targetModId == normTarget) {
                    byAddon.getOrPut(addonId) { ArrayList() }.add(g)
                }
            }
        }
        val addons = byAddon.entries
            .sortedBy { it.key }
            .map { (addonId, grants) ->
                ConnectedAddonInfo(
                    modId = addonId,
                    capabilities = grants.map { it.capability }.distinct().sorted(),
                    active = grants.any { it.active }
                )
            }
        return QueryResult.ok(
            TargetAddonInfo(
                targetModId = normTarget,
                hooks = hooks,
                addons = addons
            )
        )
    }

    fun getLoadedMods(): QueryResult<List<String>> {
        return QueryResult.ok(loadedTargets.keys.sorted())
    }

    fun clearAll() {
        synchronized(lock) {
            loadedTargets.clear()
            grantsByAddon.clear()
            declaredHooks.clear()
            hookInterceptors.clear()
        }
    }
}
