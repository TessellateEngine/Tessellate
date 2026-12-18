package com.nitrous.tessellate.modding

import java.security.MessageDigest

enum class ConsentTier {
    NORMAL,
    WARNING,
    DANGER,
    ULTRA
}

data class CapabilityDescriptor(
    val capability: String,
    val tier: ConsentTier,
    val description: String,
    val warningText: String? = null
)

/**
 * Canonical capability definitions, tier classification, and SHA-256 consent hashing for LuaKT (TDD-031 / TDD-032.5).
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

    // TDD-032.5 Settings, OS/Game Info, Logging, UI Alerts & Logcat
    const val SETTINGS_READ = "settings.read"
    const val SETTINGS_MODIFY = "settings.modify"
    const val SETTINGS_DEBUG_READ = "settings.debug.read"
    const val SETTINGS_DEBUG_MODIFY = "settings.debug.modify"
    const val OS_INFO_READ = "os.info.read"
    const val GAME_INFO_READ = "game.info.read"
    const val GAME_INFO_FULL_READ = "game.info.full.read"
    const val LOGS_WRITE = "logs.write"
    const val LOGS_READ = "logs.read"
    const val LOGS_READ_LIVE = "logs.read.live"
    const val UI_ALERT = "ui.alert"
    const val LOGCAT_READ_LIVE = "logcat.read.live"

    // Humiliation / escalation tier (exact names preserved per C-9)
    const val FILES_IO_SYMLINKS = "files.io.pleaseNitrousIWantSymlinksINeedThemPlease"
    const val CONTENT_MORE_PROGRAMMATIC = "content.pleaseNitrousMoreProgrammaticContent"
    const val CONTENT_MORE_SCRATCHPAD = "content.pleaseNitrousMoreScratchpad"

    // TDD-032.5 Ultra-tier permission (exact identifier; never shorten, rename, wildcard, or alias)
    const val ULTRA_PROTECTED_FILES =
        "reallypowerfuldonotconsentifyouwantsocialsecurity.ibegyounitrousirequirethisamountofpoweriamalardwhorequiresthispleasegivemeibeg"

    // TDD-033 Audio Mod API permissions
    const val AUDIO_PLAY = "audio.play"
    const val AUDIO_LOOP = "audio.loop"
    const val AUDIO_MUSIC = "audio.music"
    const val AUDIO_CONTROL = "audio.control"
    const val AUDIO_QUERY = "audio.query"
    const val AUDIO_REGISTER = "audio.register"

    // Humiliation-tier cross-mod audio handle permission (content-mod, not engine-mod)
    const val AUDIO_CROSS_MOD = "audio.pleaseNitrousIWantToMurderOtherModsSounds"

    // TDD-033 Engine Audio Intervention permissions (require type = "engine" in manifest)
    const val ENGINE_AUDIO_ATC_OBSERVE = "engine.audio.atc.observe"
    const val ENGINE_AUDIO_ATC_CONFIGURE = "engine.audio.atc.configure"
    const val ENGINE_AUDIO_ATC_OVERRIDE = "engine.audio.atc.override"
    const val ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE = "engine.audio.voice_budget.configure"
    const val ENGINE_AUDIO_MIXER_CONFIGURE = "engine.audio.mixer.configure"
    const val ENGINE_AUDIO_MIXER_EXTENSION = "engine.audio.mixer.extension"

    val ENGINE_CAPABILITIES = setOf(
        ENGINE_AUDIO_ATC_OBSERVE,
        ENGINE_AUDIO_ATC_CONFIGURE,
        ENGINE_AUDIO_ATC_OVERRIDE,
        ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE,
        ENGINE_AUDIO_MIXER_CONFIGURE,
        ENGINE_AUDIO_MIXER_EXTENSION
    )

    val NORMAL_CAPABILITIES = setOf(
        WORLD_READ,
        WORLD_MODIFY,
        PLAYER_READ,
        PLAYER_MODIFY,
        CAMERA_READ,
        CONTENT_REGISTER,
        FILES_IO,
        FILES_IO_EXTRA,
        FILES_IO_OTHERMODS,
        SETTINGS_READ,
        OS_INFO_READ,
        GAME_INFO_READ,
        LOGS_WRITE,
        LOGS_READ,
        LOGS_READ_LIVE,
        UI_ALERT,
        AUDIO_PLAY,
        AUDIO_LOOP,
        AUDIO_MUSIC,
        AUDIO_CONTROL,
        AUDIO_QUERY,
        AUDIO_REGISTER,
        ENGINE_AUDIO_ATC_OBSERVE
    )

    val WARNING_CAPABILITIES = setOf(
        OS_QUIT,
        SETTINGS_MODIFY,
        SETTINGS_DEBUG_READ,
        GAME_INFO_FULL_READ,
        ENGINE_AUDIO_ATC_CONFIGURE,
        ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE,
        ENGINE_AUDIO_MIXER_CONFIGURE
    )

    val DANGER_ONLY_CAPABILITIES = setOf(
        SETTINGS_DEBUG_MODIFY,
        LOGCAT_READ_LIVE,
        ENGINE_AUDIO_ATC_OVERRIDE,
        ENGINE_AUDIO_MIXER_EXTENSION
    )

    val HUMILIATION_CAPABILITIES = setOf(
        FILES_IO_SYMLINKS,
        CONTENT_MORE_PROGRAMMATIC,
        CONTENT_MORE_SCRATCHPAD,
        AUDIO_CROSS_MOD
    )

    val ULTRA_CAPABILITIES = setOf(
        ULTRA_PROTECTED_FILES
    )

    val ALL_CAPABILITIES =
        NORMAL_CAPABILITIES +
            WARNING_CAPABILITIES +
            DANGER_ONLY_CAPABILITIES +
            HUMILIATION_CAPABILITIES +
            ULTRA_CAPABILITIES

    fun isKnownCapability(capability: String): Boolean {
        return ALL_CAPABILITIES.contains(capability.trim())
    }

    fun isEngineCapability(capability: String): Boolean {
        val clean = capability.trim()
        return ENGINE_CAPABILITIES.contains(clean) || clean.startsWith("engine.")
    }

    fun isHumiliationTier(capability: String): Boolean {
        return HUMILIATION_CAPABILITIES.contains(capability)
    }

    fun containsHumiliation(capabilities: Collection<String>): Boolean {
        return capabilities.any { isHumiliationTier(it) }
    }

    fun isUltraTier(capability: String): Boolean {
        return ULTRA_CAPABILITIES.contains(capability)
    }

    fun containsUltra(capabilities: Collection<String>): Boolean {
        return capabilities.any { isUltraTier(it) }
    }

    fun requiresSessionOnlyConsent(capabilities: Collection<String>): Boolean {
        return containsHumiliation(capabilities) || containsUltra(capabilities)
    }

    fun tierFor(capability: String): ConsentTier {
        return when {
            isUltraTier(capability) -> ConsentTier.ULTRA
            isHumiliationTier(capability) || DANGER_ONLY_CAPABILITIES.contains(capability) -> ConsentTier.DANGER
            WARNING_CAPABILITIES.contains(capability) -> ConsentTier.WARNING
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
            SETTINGS_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read ordinary game settings values."
            )
            SETTINGS_MODIFY -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.WARNING,
                description = "Modify ordinary game settings through validated engine controls.",
                warningText = "This mod can alter your ordinary game settings."
            )
            SETTINGS_DEBUG_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.WARNING,
                description = "Read debug settings values.",
                warningText = "This mod can inspect internal debug configuration values."
            )
            SETTINGS_DEBUG_MODIFY -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Modify debug settings values through validated engine controls.",
                warningText = "This mod can alter internal debug flags and diagnostics."
            )
            OS_INFO_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read basic operating system name, version, architecture, and runtime info."
            )
            GAME_INFO_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read basic game version, engine version, platform, and current game state."
            )
            GAME_INFO_FULL_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.WARNING,
                description = "Read all game-information telemetry exposed by the engine API.",
                warningText = "Exposes detailed runtime telemetry, active world info, and render state."
            )
            LOGS_WRITE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Write log entries to this mod's own log directory and stream."
            )
            LOGS_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read this mod's own stored log files."
            )
            LOGS_READ_LIVE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read this mod's own live log stream."
            )
            UI_ALERT -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Display brief in-game toast notifications."
            )
            LOGCAT_READ_LIVE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Read live filtered Android Logcat output while running.",
                warningText = "Significantly broader than mod logs: exposes live application log output."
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
            ULTRA_PROTECTED_FILES -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.ULTRA,
                description = "Bypass protected mod-security file restrictions (Permissions.json, manifest.yml, granted.json, consent.json).",
                warningText = "ULTRA-TIER RISK: Protected mod-security files become accessible and potentially modifiable by this mod. Only consent if you completely trust the author."
            )
            AUDIO_PLAY -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Play 2D and 3D one-shot sounds and stop this mod's own sounds."
            )
            AUDIO_LOOP -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Play, update, and stop looping dynamic sounds owned by this mod."
            )
            AUDIO_MUSIC -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Start, stop, and inspect background music playback."
            )
            AUDIO_CONTROL -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read and adjust master and category audio volumes."
            )
            AUDIO_QUERY -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Query active own sounds, durations, formats, and audio sample rate."
            )
            AUDIO_REGISTER -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Register and unregister sound definitions in the audio registry."
            )
            AUDIO_CROSS_MOD -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Inspect and control active audio handles owned by other mods.",
                warningText = "This mod can inspect, modify, and stop sounds played by OTHER mods."
            )
            ENGINE_AUDIO_ATC_OBSERVE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Observe engine audio voice budget, allocation, mixer configuration, and ATC state (engine mods only)."
            )
            ENGINE_AUDIO_ATC_CONFIGURE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.WARNING,
                description = "Configure engine ATC audio thresholds (engine mods only).",
                warningText = "Engine-level audio configuration access."
            )
            ENGINE_AUDIO_ATC_OVERRIDE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Override per-handle engine ATC modes (engine mods only).",
                warningText = "Engine-level ATC override can bypass engine voice throttling."
            )
            ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.WARNING,
                description = "Configure engine active voice pool budget (engine mods only).",
                warningText = "Can alter engine voice cap up to hardware maximum."
            )
            ENGINE_AUDIO_MIXER_CONFIGURE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.WARNING,
                description = "Configure engine audio mixer behavior (engine mods only).",
                warningText = "Can alter global mixer channel/clipping configuration."
            )
            ENGINE_AUDIO_MIXER_EXTENSION -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Register bounded per-block audio mixer extensions (engine mods only).",
                warningText = "Engine-level mixer hook."
            )
            else -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.WARNING,
                description = "Unrecognized capability: $capability",
                warningText = "Unknown capability — fails closed and will not be granted."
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
