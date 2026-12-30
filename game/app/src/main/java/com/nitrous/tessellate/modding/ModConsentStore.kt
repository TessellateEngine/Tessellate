package com.nitrous.tessellate.modding

import android.util.Log
import com.nitrous.tessellate.karmi.dom.KarmiJsonArray as JSONArray
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject as JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Persists user consent decisions as SHA-256 hashes of each mod's canonical sorted capability
 * and target-bound grant set (`mod_consents.json`).
 *
 * TDD-035.2 §2.1–2.2 & §4.4:
 * - Target-bound consent hashes include `targetModId` for every targeted grant.
 * - By default (`persistConsent == false`), Humiliation, Ultra, and **Engine** tiers remain
 *   session-only and re-prompt next launch.
 * - When a user opts into the **per-mod consent persistence** setting (`setConsentPersistence(modId, true)`),
 *   consent persists across sessions for **ANY** tier — including Humiliation, Ultra, and Engine.
 */
class ModConsentStore(
    val consentsFile: File
) {
    private val lock = Any()
    private val persistedHashes = ConcurrentHashMap<String, String>()
    private val sessionOnlyGrants = ConcurrentHashMap<String, String>()
    private val revokedCapabilitiesByMod = ConcurrentHashMap<String, MutableSet<String>>()
    private val persistConsentMods = ConcurrentHashMap.newKeySet<String>()

    var onRevocationChanged: ((modId: String, capability: String?) -> Unit)? = null

    init {
        loadFromDisk()
    }

    fun getStoredHash(modId: String): String? = persistedHashes[modId]

    /**
     * Per-mod consent persistence setting (TDD-035.2 §2.2). Defaults to `false` (session-only for high tiers).
     */
    fun isConsentPersisted(modId: String): Boolean = persistConsentMods.contains(modId.trim())

    /**
     * Opt-in toggle for persisting consent across sessions for ALL tiers (including Engine & Ultra).
     * Disabling persistence immediately removes any stored disk hash for session-only tiers.
     */
    fun setConsentPersistence(modId: String, persist: Boolean, currentCapabilities: Set<String> = emptySet()) {
        val cleanId = modId.trim()
        if (cleanId.isEmpty()) return
        synchronized(lock) {
            if (persist) {
                persistConsentMods.add(cleanId)
                // Promote active session grant to disk if present
                val activeSession = sessionOnlyGrants[cleanId]
                if (activeSession != null) {
                    persistedHashes[cleanId] = activeSession
                }
            } else {
                persistConsentMods.remove(cleanId)
                if (currentCapabilities.isNotEmpty() && ModCapabilities.requiresSessionOnlyConsent(currentCapabilities)) {
                    persistedHashes.remove(cleanId)
                }
            }
            writeToDiskLocked()
        }
    }

    fun requiresConsent(
        modId: String,
        capabilities: Set<String>,
        targetedGrants: List<TargetedCapabilityGrant> = emptyList()
    ): Boolean {
        val knownCaps = capabilities.map { it.trim() }.filter { ModCapabilities.isKnownCapability(it) }.toSet()
        val knownGrants = targetedGrants.filter { ModCapabilities.isKnownCapability(it.normalizedCapability) }
        if (knownCaps.isEmpty() && knownGrants.isEmpty()) return false
        val currentHash = ModCapabilities.computeConsentHashForGrants(knownCaps, knownGrants)
        val allCapNames = knownCaps + knownGrants.map { it.normalizedCapability }
        if (ModCapabilities.requiresSessionOnlyConsent(allCapNames) && !isConsentPersisted(modId)) {
            // Ensure no stale persisted hash on disk can ever satisfy session-only grants
            synchronized(lock) {
                if (persistedHashes.remove(modId) != null) {
                    writeToDiskLocked()
                }
            }
            return sessionOnlyGrants[modId] != currentHash
        }
        return persistedHashes[modId] != currentHash
    }

    fun recordConsent(
        modId: String,
        capabilities: Set<String>,
        targetedGrants: List<TargetedCapabilityGrant> = emptyList()
    ) {
        val knownCaps = capabilities.map { it.trim() }.filter { ModCapabilities.isKnownCapability(it) }.toSet()
        val knownGrants = targetedGrants.filter { ModCapabilities.isKnownCapability(it.normalizedCapability) }
        if (knownCaps.isEmpty() && knownGrants.isEmpty()) return
        revokedCapabilitiesByMod.remove(modId)
        val hash = ModCapabilities.computeConsentHashForGrants(knownCaps, knownGrants)
        val allCapNames = knownCaps + knownGrants.map { it.normalizedCapability }
        if (ModCapabilities.requiresSessionOnlyConsent(allCapNames) && !isConsentPersisted(modId)) {
            // Session-only by default for Humiliation, Ultra, and Engine tiers
            sessionOnlyGrants[modId] = hash
            synchronized(lock) {
                if (persistedHashes.remove(modId) != null) {
                    writeToDiskLocked()
                }
            }
            return
        }
        sessionOnlyGrants[modId] = hash
        synchronized(lock) {
            persistedHashes[modId] = hash
            writeToDiskLocked()
        }
    }

    fun isCapabilityRevoked(modId: String, capability: String): Boolean {
        val revoked = revokedCapabilitiesByMod[modId] ?: return false
        return revoked.contains(ALL_MARKER) || revoked.contains(capability.trim())
    }

    fun clearSessionGrant(modId: String) {
        sessionOnlyGrants.remove(modId)
    }

    /**
     * Records denial of a **pending** consent prompt (mod was not yet granted/loaded).
     */
    fun recordDenied(modId: String) {
        revokedCapabilitiesByMod
            .computeIfAbsent(modId) { ConcurrentHashMap.newKeySet() }
            .add(ALL_MARKER)
        sessionOnlyGrants.remove(modId)
        synchronized(lock) {
            if (persistedHashes.remove(modId) != null) {
                writeToDiskLocked()
            }
        }
    }

    /**
     * Runtime revocation is strictly forbidden (TDD-033.5 Part E3).
     * Permissions may only be changed across a game restart.
     */
    fun revokeCapability(modId: String, capability: String) {
        throw IllegalStateException(
            "Runtime permission revocation is forbidden for '$modId' ('$capability'). Restart the game to change permissions."
        )
    }

    /**
     * Runtime revocation is strictly forbidden (TDD-033.5 Part E3).
     * Permissions may only be changed across a game restart.
     */
    fun revokeConsent(modId: String) {
        throw IllegalStateException(
            "Runtime permission revocation is forbidden for '$modId'. Restart the game to change permissions."
        )
    }

    fun reload() {
        sessionOnlyGrants.clear()
        revokedCapabilitiesByMod.clear()
        loadFromDisk()
    }

    private fun loadFromDisk() {
        synchronized(lock) {
            persistedHashes.clear()
            persistConsentMods.clear()
            if (!consentsFile.isFile) return
            try {
                val raw = consentsFile.readText(Charsets.UTF_8).trim()
                if (raw.isEmpty()) return
                val root = JSONObject(raw)
                // Load per-mod consent persistence opt-ins (TDD-035.2 §2.2)
                root.optJSONArray(PERSIST_CONSENT_KEY)?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val id = arr.optString(i).trim()
                        if (id.isNotEmpty()) {
                            persistConsentMods.add(id)
                        }
                    }
                }
                // Support both legacy flat modId -> hash and optional wrapped {"grants": {...}} format
                val sourceObj = root.optJSONObject("grants") ?: root
                val keys = sourceObj.keys()
                while (keys.hasNext()) {
                    val modId = keys.next()
                    if (modId == "schemaVersion" || modId == PERSIST_CONSENT_KEY) continue
                    val hash = (sourceObj.opt(modId) as? String)?.trim()?.lowercase().orEmpty()
                    if (modId.isNotBlank() && isValidSha256Hex(hash)) {
                        persistedHashes[modId] = hash
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed reading mod_consents.json at ${consentsFile.absolutePath}", t)
            }
        }
    }

    private fun writeToDiskLocked() {
        try {
            consentsFile.parentFile?.mkdirs()
            val root = JSONObject()
            for ((modId, hash) in persistedHashes.toSortedMap()) {
                root.put(modId, hash)
            }
            if (persistConsentMods.isNotEmpty()) {
                val arr = JSONArray()
                for (id in persistConsentMods.toSortedSet()) {
                    arr.put(id)
                }
                root.put(PERSIST_CONSENT_KEY, arr)
            }
            val tmp = File(consentsFile.parentFile, "${consentsFile.name}.tmp")
            tmp.writeText(root.toString(2), Charsets.UTF_8)
            if (consentsFile.exists()) {
                consentsFile.delete()
            }
            if (!tmp.renameTo(consentsFile)) {
                consentsFile.writeText(root.toString(2), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed writing mod_consents.json", t)
        }
    }

    private fun isValidSha256Hex(value: String): Boolean {
        if (value.length != 64) return false
        return value.all { (it in '0'..'9') || (it in 'a'..'f') }
    }

    companion object {
        private const val TAG = "ModLoader.Consent"
        private const val ALL_MARKER = "*"
        private const val PERSIST_CONSENT_KEY = "persistConsentMods"
        const val CONSENTS_FILE_NAME = "mod_consents.json"
    }
}
