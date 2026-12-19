package com.nitrous.tessellate.modding

import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Persists user consent decisions as SHA-256 hashes of each mod's canonical sorted capability set
 * (`mod_consents.json`), while strictly enforcing C-9 & TDD-032.5: humiliation-tier and Ultra-tier
 * capabilities are NEVER cached across app launches or disable/re-enable cycles, and permission
 * revocation takes effect immediately.
 */
class ModConsentStore(
    val consentsFile: File
) {
    private val lock = Any()
    private val persistedHashes = ConcurrentHashMap<String, String>()
    private val sessionOnlyGrants = ConcurrentHashMap<String, String>()
    private val revokedCapabilitiesByMod = ConcurrentHashMap<String, MutableSet<String>>()

    var onRevocationChanged: ((modId: String, capability: String?) -> Unit)? = null

    init {
        loadFromDisk()
    }

    fun getStoredHash(modId: String): String? = persistedHashes[modId]

    fun requiresConsent(modId: String, capabilities: Set<String>): Boolean {
        val knownCaps = capabilities.map { it.trim() }.filter { ModCapabilities.isKnownCapability(it) }.toSet()
        if (knownCaps.isEmpty()) return false
        val currentHash = ModCapabilities.computeConsentHash(knownCaps)
        if (ModCapabilities.requiresSessionOnlyConsent(knownCaps)) {
            // Ensure no stale persisted hash on disk can ever satisfy or linger for session-only grants
            synchronized(lock) {
                if (persistedHashes.remove(modId) != null) {
                    writeToDiskLocked()
                }
            }
            return sessionOnlyGrants[modId] != currentHash
        }
        return persistedHashes[modId] != currentHash
    }

    fun recordConsent(modId: String, capabilities: Set<String>) {
        val knownCaps = capabilities.map { it.trim() }.filter { ModCapabilities.isKnownCapability(it) }.toSet()
        if (knownCaps.isEmpty()) return
        revokedCapabilitiesByMod.remove(modId)
        val hash = ModCapabilities.computeConsentHash(knownCaps)
        if (ModCapabilities.requiresSessionOnlyConsent(knownCaps)) {
            // Never cache humiliation-tier or Ultra-tier consent on disk
            sessionOnlyGrants[modId] = hash
            synchronized(lock) {
                if (persistedHashes.remove(modId) != null) {
                    writeToDiskLocked()
                }
            }
            return
        }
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
            if (!consentsFile.isFile) return
            try {
                val raw = consentsFile.readText(Charsets.UTF_8).trim()
                if (raw.isEmpty()) return
                val root = JSONObject(raw)
                // Support both legacy flat modId -> hash and optional wrapped {"grants": {...}} format
                val sourceObj = root.optJSONObject("grants") ?: root
                val keys = sourceObj.keys()
                while (keys.hasNext()) {
                    val modId = keys.next()
                    if (modId == "schemaVersion") continue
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
        const val CONSENTS_FILE_NAME = "mod_consents.json"
    }
}
