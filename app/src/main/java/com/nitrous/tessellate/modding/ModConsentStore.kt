package com.nitrous.tessellate.modding

import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Persists user consent decisions as SHA-256 hashes of each mod's canonical sorted capability set
 * (`mod_consents.json`), while strictly enforcing C-9: humiliation-tier capabilities are NEVER
 * cached across app launches or disable/re-enable cycles.
 */
class ModConsentStore(
    val consentsFile: File
) {
    private val lock = Any()
    private val persistedHashes = ConcurrentHashMap<String, String>()
    private val sessionHumiliationGrants = ConcurrentHashMap<String, String>()

    init {
        loadFromDisk()
    }

    fun getStoredHash(modId: String): String? = persistedHashes[modId]

    fun requiresConsent(modId: String, capabilities: Set<String>): Boolean {
        if (capabilities.isEmpty()) return false
        val currentHash = ModCapabilities.computeConsentHash(capabilities)
        if (ModCapabilities.containsHumiliation(capabilities)) {
            return sessionHumiliationGrants[modId] != currentHash
        }
        return persistedHashes[modId] != currentHash
    }

    fun recordConsent(modId: String, capabilities: Set<String>) {
        if (capabilities.isEmpty()) return
        val hash = ModCapabilities.computeConsentHash(capabilities)
        if (ModCapabilities.containsHumiliation(capabilities)) {
            // C-9: Never cache humiliation-tier consent on disk
            sessionHumiliationGrants[modId] = hash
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

    fun clearSessionGrant(modId: String) {
        sessionHumiliationGrants.remove(modId)
    }

    fun revokeConsent(modId: String) {
        sessionHumiliationGrants.remove(modId)
        synchronized(lock) {
            if (persistedHashes.remove(modId) != null) {
                writeToDiskLocked()
            }
        }
    }

    fun reload() {
        sessionHumiliationGrants.clear()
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
                val keys = root.keys()
                while (keys.hasNext()) {
                    val modId = keys.next()
                    val hash = root.optString(modId, "").trim()
                    if (modId.isNotBlank() && hash.isNotEmpty()) {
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

    companion object {
        private const val TAG = "ModLoader.Consent"
        const val CONSENTS_FILE_NAME = "mod_consents.json"
    }
}
