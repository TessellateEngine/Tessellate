package com.nitrous.tessellate.settings.ui

import com.nitrous.tessellate.api.ApiResult
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.SettingsCode
import com.nitrous.tessellate.modding.ModCapabilities

/**
 * Target granularity for the TDD-035e §6 strike-through framework.
 */
enum class StrikeTargetType {
    TAB,
    SECTION,
    SETTING
}

/**
 * Disjoint ownership scope for strike-through authorization (TDD-035e §6.2).
 * Broader capabilities do NOT override narrower scopes.
 */
enum class StrikeTargetScope {
    OWN_ISLAND,
    OTHER_MOD,
    VANILLA
}

/**
 * Persisted strike-through record bound to the owning mod's stable identity (035b §2.8 / 035e §6.4).
 */
data class StrikeEntry(
    val ownerModId: String,
    val stableIdentity: String,
    val targetType: StrikeTargetType,
    val targetId: String,
    val targetOwnerModId: String?,
    val reason: String? = null,
    val active: Boolean = true
)

/**
 * Resolved strike-through state for a UI node including parent inheritance (TDD-035e §6.3).
 */
data class EffectiveStrikeState(
    val isStruck: Boolean,
    val struckByModId: String? = null,
    val reason: String? = null,
    val inheritedFrom: StrikeTargetType? = null
) {
    /**
     * Accessibility announcement required by TDD-035e §6.5.
     * Struck controls remain focusable and announce why they are unavailable.
     */
    fun toAccessibilityAnnouncement(): String {
        if (!isStruck) return ""
        val by = struckByModId ?: "system"
        val base = "unavailable, struck through by $by"
        return if (reason.isNullOrBlank()) base else "$base ($reason)"
    }

    /**
     * Toast notification displayed when a user taps a struck tab, section, or setting.
     */
    fun toToast(targetLabel: String): SettingsToast {
        val by = struckByModId ?: "system"
        val body = if (reason.isNullOrBlank()) {
            "$targetLabel is struck through by $by"
        } else {
            "$targetLabel is struck through by $by: $reason"
        }
        return SettingsToast(title = "Unavailable", body = body)
    }

    companion object {
        val NONE = EffectiveStrikeState(isStruck = false)
    }
}

/**
 * Framework-level strike-through manager implementing TDD-035e §6:
 * - Tabs, sections, and settings individually strikeable
 * - Disjoint permission scopes (`settings.strikeThrough`, `settings.strikeThroughOtherMods`, `settings.strikeThroughVanilla`)
 * - Parent-to-child inheritance (child cannot become usable while parent is struck)
 * - Stable-identity persistence with orphan deactivation on mod unload / capability loss
 * - Accessibility announcement & tap toast generation
 *
 * Note: The mod-facing Lua invocation API (`settings.strikeThrough(...)` / `settings.unstrike(...)`)
 * lands in TDD-035.2; this class provides the engine framework + capability checks.
 */
class SettingsStrikeThroughManager {

    private data class Key(val targetType: StrikeTargetType, val targetId: String)

    private val lock = Any()
    private val entries = LinkedHashMap<Key, MutableList<StrikeEntry>>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<StrikeChangeListener>()

    fun interface StrikeChangeListener {
        fun onStrikeChanged(
            targetType: StrikeTargetType,
            targetId: String,
            struck: Boolean,
            actorModId: String,
            reason: String?
        )
    }

    fun addStrikeListener(listener: StrikeChangeListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeStrikeListener(listener: StrikeChangeListener) {
        listeners.remove(listener)
    }

    /**
     * Resolves the disjoint [StrikeTargetScope] for [actorModId] targeting [targetOwnerModId].
     */
    fun resolveScope(actorModId: String, targetOwnerModId: String?): StrikeTargetScope = when {
        targetOwnerModId == null || targetOwnerModId == VANILLA_OWNER -> StrikeTargetScope.VANILLA
        targetOwnerModId == actorModId -> StrikeTargetScope.OWN_ISLAND
        else -> StrikeTargetScope.OTHER_MOD
    }

    /**
     * Returns the exact capability required for [scope]. Scopes are strictly disjoint (TDD-035e §6.2).
     */
    fun requiredCapabilityFor(scope: StrikeTargetScope): String = when (scope) {
        StrikeTargetScope.OWN_ISLAND -> ModCapabilities.SETTINGS_STRIKE_THROUGH
        StrikeTargetScope.OTHER_MOD -> ModCapabilities.SETTINGS_STRIKE_THROUGH_OTHER_MODS
        StrikeTargetScope.VANILLA -> ModCapabilities.SETTINGS_STRIKE_THROUGH_VANILLA
    }

    /**
     * Applies a strike-through entry after verifying the disjoint scope capability at invocation time.
     */
    fun applyStrike(
        actorModId: String,
        stableIdentity: String,
        targetType: StrikeTargetType,
        targetId: String,
        targetOwnerModId: String?,
        reason: String? = null,
        hasCapability: (String) -> Boolean
    ): ApiResult {
        if (actorModId.isBlank() || stableIdentity.isBlank() || targetId.isBlank()) {
            return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Mod ID, stable identity, and target ID are required.")
        }
        val scope = resolveScope(actorModId, targetOwnerModId)
        val requiredCap = requiredCapabilityFor(scope)
        if (!hasCapability(requiredCap)) {
            return ApiResult.of(
                ApiResultCode.NO_PERMISSION,
                "Scope $scope requires '$requiredCap' (disjoint scopes; broader permissions do not override)."
            )
        }
        synchronized(lock) {
            val key = Key(targetType, targetId)
            val list = entries.getOrPut(key) { mutableListOf() }
            list.removeAll { it.stableIdentity == stableIdentity }
            list.add(
                StrikeEntry(
                    ownerModId = actorModId,
                    stableIdentity = stableIdentity,
                    targetType = targetType,
                    targetId = targetId,
                    targetOwnerModId = targetOwnerModId,
                    reason = reason,
                    active = true
                )
            )
        }
        for (listener in listeners) {
            listener.onStrikeChanged(targetType, targetId, true, actorModId, reason)
        }
        return ApiResult.OK
    }

    /**
     * Removes a strike-through owned by [stableIdentity].
     */
    fun removeStrike(
        stableIdentity: String,
        targetType: StrikeTargetType,
        targetId: String
    ): ApiResult {
        val removedOwner: String?
        synchronized(lock) {
            val key = Key(targetType, targetId)
            val list = entries[key] ?: return ApiResult.of(SettingsCode.SETTING_NOT_FOUND, "No strike-through on $targetId.")
            val owned = list.firstOrNull { it.stableIdentity == stableIdentity }
                ?: return ApiResult.of(SettingsCode.OWNER_MISMATCH, "Only the owning mod identity may unstrike $targetId.")
            removedOwner = owned.ownerModId
            list.removeAll { it.stableIdentity == stableIdentity }
            if (list.isEmpty()) entries.remove(key)
        }
        if (removedOwner != null) {
            for (listener in listeners) {
                listener.onStrikeChanged(targetType, targetId, false, removedOwner, null)
            }
        }
        return ApiResult.OK
    }

    /**
     * Deactivates all strikes owned by [stableIdentity] without deleting them (TDD-035e §6.4 orphan rules).
     * Re-activated when the same stable identity returns with the capability.
     */
    fun deactivateForIdentity(stableIdentity: String) {
        synchronized(lock) {
            for (list in entries.values) {
                for (i in list.indices) {
                    if (list[i].stableIdentity == stableIdentity) {
                        list[i] = list[i].copy(active = false)
                    }
                }
            }
        }
    }

    /**
     * Re-activates persisted strikes for [stableIdentity] only where [hasCapability] still holds.
     */
    fun reactivateForIdentity(stableIdentity: String, hasCapability: (String) -> Boolean) {
        synchronized(lock) {
            for (list in entries.values) {
                for (i in list.indices) {
                    val entry = list[i]
                    if (entry.stableIdentity == stableIdentity) {
                        val scope = resolveScope(entry.ownerModId, entry.targetOwnerModId)
                        val allowed = hasCapability(requiredCapabilityFor(scope))
                        list[i] = entry.copy(active = allowed)
                    }
                }
            }
        }
    }

    /**
     * Computes effective strike state for a single node without parent lookup.
     */
    fun getDirectStrike(targetType: StrikeTargetType, targetId: String): EffectiveStrikeState {
        synchronized(lock) {
            val entry = entries[Key(targetType, targetId)]?.firstOrNull { it.active } ?: return EffectiveStrikeState.NONE
            return EffectiveStrikeState(
                isStruck = true,
                struckByModId = entry.ownerModId,
                reason = entry.reason,
                inheritedFrom = null
            )
        }
    }

    /**
     * Computes effective strike state including parent inheritance (TDD-035e §6.3):
     * effective = own struck OR parent section struck OR parent tab struck.
     */
    fun getEffectiveStrike(
        tabId: String? = null,
        sectionId: String? = null,
        settingId: String? = null
    ): EffectiveStrikeState {
        if (tabId != null) {
            val tabStrike = getDirectStrike(StrikeTargetType.TAB, tabId)
            if (tabStrike.isStruck) {
                return tabStrike.copy(
                    inheritedFrom = if (sectionId != null || settingId != null) StrikeTargetType.TAB else null
                )
            }
        }
        if (sectionId != null) {
            val secStrike = getDirectStrike(StrikeTargetType.SECTION, sectionId)
            if (secStrike.isStruck) {
                return secStrike.copy(
                    inheritedFrom = if (settingId != null) StrikeTargetType.SECTION else null
                )
            }
        }
        if (settingId != null) {
            val setStrike = getDirectStrike(StrikeTargetType.SETTING, settingId)
            if (setStrike.isStruck) return setStrike
        }
        return EffectiveStrikeState.NONE
    }

    /**
     * Exports all persisted strike entries (active and orphaned) for durable storage.
     */
    fun exportEntries(): List<StrikeEntry> = synchronized(lock) {
        entries.values.flatten()
    }

    /**
     * Restores persisted entries (loaded inactive until owning mod re-activates with capability).
     */
    fun restoreEntriesInactive(saved: Collection<StrikeEntry>) {
        synchronized(lock) {
            entries.clear()
            for (entry in saved) {
                val list = entries.getOrPut(Key(entry.targetType, entry.targetId)) { mutableListOf() }
                list.add(entry.copy(active = false))
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            entries.clear()
        }
    }

    companion object {
        const val VANILLA_OWNER = "tessellate"
    }
}
