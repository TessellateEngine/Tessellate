package com.nitrous.tessellate.modding

import java.security.MessageDigest

enum class ConsentTier {
    NORMAL,
    WARNING,
    DANGER
}

data class CapabilityDescriptor(
    val capability: String,
    val tier: ConsentTier,
    val description: String,
    val warningText: String? = null
)

/**
 * Canonical capability definitions, tier classification, and SHA-256 consent hashing for LuaKT (TDD-031).
 */
object ModCapabilities {
    const val WORLD_READ = "world.read"
    const val WORLD_MODIFY = "world.modify"
    const val PLAYER_READ = "player.read"
    const val PLAYER_MODIFY = "player.modify"
    const val CAMERA_READ = "camera.read"
    const val OS_QUIT = "os.quit"
    const val CONTENT_REGISTER = "content.register"
    const val FILES_IO = "files.io"
    const val FILES_IO_EXTRA = "files.io.extra"
    const val FILES_IO_OTHERMODS = "files.io.othermods"

    // Humiliation / escalation tier (exact names preserved per C-9)
    const val FILES_IO_SYMLINKS = "files.io.pleaseNitrousIWantSymlinksINeedThemPlease"
    const val CONTENT_MORE_PROGRAMMATIC = "content.pleaseNitrousMoreProgrammaticContent"
    const val CONTENT_MORE_SCRATCHPAD = "content.pleaseNitrousMoreScratchpad"

    val NORMAL_CAPABILITIES = setOf(
        WORLD_READ,
        WORLD_MODIFY,
        PLAYER_READ,
        PLAYER_MODIFY,
        CAMERA_READ,
        CONTENT_REGISTER,
        FILES_IO,
        FILES_IO_EXTRA,
        FILES_IO_OTHERMODS
    )

    val HUMILIATION_CAPABILITIES = setOf(
        FILES_IO_SYMLINKS,
        CONTENT_MORE_PROGRAMMATIC,
        CONTENT_MORE_SCRATCHPAD
    )

    val ALL_CAPABILITIES = NORMAL_CAPABILITIES + OS_QUIT + HUMILIATION_CAPABILITIES

    fun isHumiliationTier(capability: String): Boolean {
        return HUMILIATION_CAPABILITIES.contains(capability)
    }

    fun containsHumiliation(capabilities: Collection<String>): Boolean {
        return capabilities.any { isHumiliationTier(it) }
    }

    fun tierFor(capability: String): ConsentTier {
        return when {
            isHumiliationTier(capability) -> ConsentTier.DANGER
            capability == OS_QUIT -> ConsentTier.WARNING
            else -> ConsentTier.NORMAL
        }
    }

    fun describe(capability: String): CapabilityDescriptor {
        return when (capability) {
            WORLD_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read blocks, lighting, block data, and nearby entities."
            )
            WORLD_MODIFY -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Modify blocks, block data, and spawn entities in the world."
            )
            PLAYER_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read player position, held item, and attribute values."
            )
            PLAYER_MODIFY -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Modify player attributes and apply or remove modifiers."
            )
            CAMERA_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read camera position, look direction, and targeted block info."
            )
            CONTENT_REGISTER -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Register dynamic content definitions for next launch (50 files, 256KB/call)."
            )
            FILES_IO -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read and write files inside this mod's own data folder."
            )
            FILES_IO_EXTRA -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read and write files inside the app's files directory."
            )
            FILES_IO_OTHERMODS -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read and write files across all mod directories."
            )
            OS_QUIT -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.WARNING,
                description = "Close the application programmatically.",
                warningText = "This mod can close the app without warning."
            )
            FILES_IO_SYMLINKS -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Bypass filesystem path & symlink confinement checks.",
                warningText = "This mod can read and write ANY file the app can access."
            )
            CONTENT_MORE_PROGRAMMATIC -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Escalate dynamic content registration limits.",
                warningText = "This mod can register up to 500 content files (2MB each) per session."
            )
            CONTENT_MORE_SCRATCHPAD -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Escalate persistent scratchpad size limit to 32MB.",
                warningText = "This mod can store up to 32MB in persistent scratchpad storage."
            )
            else -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Custom capability: $capability"
            )
        }
    }

    /**
     * Computes SHA-256 hex digest of the sorted, deduplicated capability strings joined by `\n`.
     * Formatting/whitespace/comment differences in Permissions.json do not change this hash.
     */
    fun computeConsentHash(capabilities: Collection<String>): String {
        val canonical = capabilities
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
            .joinToString("\n")
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
