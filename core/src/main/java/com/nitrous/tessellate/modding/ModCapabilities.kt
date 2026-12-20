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
    val warningText: String? = null,
    val shortName: String = capability,
    val isLowerHumiliation: Boolean = false,
    val isUpperHumiliation: Boolean = false,
    val isEnginePermission: Boolean = false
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
    const val TESS_STARTUP_READ = "tessellate.startup.read"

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

    // TDD-033.5 Part E1 — Separate Lower Humiliation cross-mod permissions (do NOT imply each other)
    const val AUDIO_CROSS_MOD_DISFIGURE = "audio.pleaseNitrousIWantToDisfigureOtherModsSounds"
    const val AUDIO_CROSS_MOD_SEE = "audio.pleaseNitrousIWantToSeeOtherModsSounds"
    const val AUDIO_MORE_BUDGET = "audio.moreAudioBudget"

    // TDD-033.5 Part E2/E4 — Upper Humiliation permissions (exact locked identifiers)
    const val AUDIO_PER_SAMPLE_LUA = "audio.pleaseNitrousINeedPerSampleLuaIBeg"
    const val AUDIO_DISABLE_ATC_GLOBAL = "audio.pleaseNitrousINeedToNullifyATCIBeg"

    // TDD-033.5 Part A — Normal per-voice ATC exemption (own voices only)
    const val AUDIO_NULLIFY_ATC = "audio.nullifyATC"

    // Legacy alias kept only so pre-Part-E references compile cleanly; Part E splits into Disfigure + See
    @Deprecated("Split into AUDIO_CROSS_MOD_DISFIGURE and AUDIO_CROSS_MOD_SEE in TDD-033.5 Part E")
    const val AUDIO_CROSS_MOD = "audio.pleaseNitrousIWantToMurderOtherModsSounds"

    // Exact locked Upper-tier consent warnings (Appendix A7 & A8)
    const val PER_SAMPLE_LUA_WARNING =
        "PER-SAMPLE LUA PROCESSING\n\n" +
            "This mod requests permission to execute Lua processing for individual audio samples.\n\n" +
            "This can introduce significant CPU overhead and may cause audio glitches, increased latency, or reduced performance.\n\n" +
            "This permission allows the mod to execute its audio extension at sample-level frequency rather than once per audio block.\n\n" +
            "This is an advanced performance-intensive permission.\n" +
            "Only grant it if you trust this mod and understand the potential performance impact."

    const val GLOBAL_ATC_DISABLE_WARNING =
        "GLOBAL AUDIO CULLING OVERRIDE\n\n" +
            "This mod requests permission to disable Audibility Threshold Culling (ATC).\n\n" +
            "Granting this permission affects every audio voice, including sounds produced by other mods.\n\n" +
            "While disabled, normally inaudible voices may continue consuming processing resources.\n\n" +
            "This permission is runtime-scoped. ATC returns to its default state when the game runtime terminates.\n\n" +
            "This permission affects the entire audio engine, not just this mod."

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
        TESS_STARTUP_READ,
        AUDIO_PLAY,
        AUDIO_LOOP,
        AUDIO_MUSIC,
        AUDIO_CONTROL,
        AUDIO_QUERY,
        AUDIO_REGISTER,
        AUDIO_NULLIFY_ATC,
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

    val LOWER_HUMILIATION_CAPABILITIES = setOf(
        FILES_IO_SYMLINKS,
        CONTENT_MORE_PROGRAMMATIC,
        CONTENT_MORE_SCRATCHPAD,
        AUDIO_CROSS_MOD_DISFIGURE,
        AUDIO_CROSS_MOD_SEE,
        AUDIO_MORE_BUDGET,
        @Suppress("DEPRECATION") AUDIO_CROSS_MOD
    )

    val UPPER_HUMILIATION_CAPABILITIES = setOf(
        AUDIO_PER_SAMPLE_LUA,
        AUDIO_DISABLE_ATC_GLOBAL
    )

    val HUMILIATION_CAPABILITIES = LOWER_HUMILIATION_CAPABILITIES + UPPER_HUMILIATION_CAPABILITIES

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

    fun isLowerHumiliationTier(capability: String): Boolean {
        return LOWER_HUMILIATION_CAPABILITIES.contains(capability)
    }

    fun isUpperHumiliationTier(capability: String): Boolean {
        return UPPER_HUMILIATION_CAPABILITIES.contains(capability)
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
                warningText = "ULTRA-TIER RISK: Protected mod-security files become accessible and potentially modifiable by this mod. Only consent if you completely trust the author.",
                shortName = "Protected File Access Override"
            )
            AUDIO_PLAY -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Play 2D and 3D one-shot sounds and stop this mod's own sounds.",
                shortName = "Play Sounds"
            )
            AUDIO_LOOP -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Play, update, and stop looping dynamic sounds owned by this mod.",
                shortName = "Looping Audio"
            )
            AUDIO_MUSIC -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Start, stop, and inspect background music playback.",
                shortName = "Music Control"
            )
            AUDIO_CONTROL -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read and adjust master and category audio volumes.",
                shortName = "Volume Control"
            )
            AUDIO_QUERY -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Query active own sounds, durations, formats, and audio sample rate.",
                shortName = "Audio Information"
            )
            AUDIO_REGISTER -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Register and unregister sound definitions in the audio registry.",
                shortName = "Sound Registration"
            )
            AUDIO_CROSS_MOD_DISFIGURE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Control active sound handles owned by other mods (stopSound, isPlaying, updateLoop). Does not grant viewing all active sounds, file access, or engine intervention.",
                warningText = "This mod can alter and stop sounds played by OTHER mods.",
                shortName = "Cross-Mod Sound Control",
                isLowerHumiliation = true
            )
            AUDIO_CROSS_MOD_SEE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "List all active sounds across every mod via getAllActiveSounds(). Does not grant handle control.",
                warningText = "This mod can see every active sound played by OTHER mods.",
                shortName = "Global Sound Visibility",
                isLowerHumiliation = true
            )
            AUDIO_MORE_BUDGET -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Add +1,500 Lua instructions per separately approved grant (capped at 10,000) for audio mixer extensions.",
                warningText = "Raises audio processing CPU budget; excessive stacking can impact performance.",
                shortName = "Extended Audio Budget",
                isLowerHumiliation = true
            )
            @Suppress("DEPRECATION")
            AUDIO_CROSS_MOD -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Legacy cross-mod audio permission (prefer separate Disfigure and See permissions).",
                warningText = "This mod can inspect, modify, and stop sounds played by OTHER mods.",
                shortName = "Cross-Mod Sound Control (Legacy)",
                isLowerHumiliation = true
            )
            AUDIO_NULLIFY_ATC -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Exempt this mod's own sounds from Audibility Threshold Culling (ATC).",
                shortName = "ATC Protection"
            )
            AUDIO_PER_SAMPLE_LUA -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Run a Tier 3 audio mixer extension once per audio sample instead of once per block (500 instructions/sample base).",
                warningText = PER_SAMPLE_LUA_WARNING,
                shortName = "Per-Sample Lua Processing",
                isUpperHumiliation = true
            )
            AUDIO_DISABLE_ATC_GLOBAL -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Disable Audibility Threshold Culling (ATC) globally for EVERY voice and EVERY mod during this session.",
                warningText = GLOBAL_ATC_DISABLE_WARNING,
                shortName = "Global ATC Override",
                isUpperHumiliation = true
            )
            ENGINE_AUDIO_ATC_OBSERVE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Observe engine audio voice budget, allocation, mixer configuration, and ATC state (engine mods only).",
                shortName = "ATC Inspection",
                isEnginePermission = true
            )
            ENGINE_AUDIO_ATC_CONFIGURE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.WARNING,
                description = "Configure engine ATC audio thresholds (engine mods only).",
                warningText = "Engine-level audio configuration access.",
                shortName = "ATC Configuration",
                isEnginePermission = true
            )
            ENGINE_AUDIO_ATC_OVERRIDE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Override per-handle engine ATC modes (engine mods only).",
                warningText = "Engine-level ATC override can bypass engine voice throttling.",
                shortName = "ATC Override",
                isEnginePermission = true
            )
            ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.WARNING,
                description = "Configure engine active voice pool budget up to min(maxVoices, 512) (engine mods only).",
                warningText = "Can alter engine voice cap up to hardware maximum (capped at 512).",
                shortName = "Voice Budget Configuration",
                isEnginePermission = true
            )
            ENGINE_AUDIO_MIXER_CONFIGURE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.WARNING,
                description = "Configure engine audio mixer behavior (engine mods only).",
                warningText = "Can alter global mixer channel/clipping configuration.",
                shortName = "Mixer Configuration",
                isEnginePermission = true
            )
            ENGINE_AUDIO_MIXER_EXTENSION -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Register bounded per-block audio mixer extensions on the mixer thread (engine mods only).",
                warningText = "Engine-level mixer hook.",
                shortName = "Mixer Extensions",
                isEnginePermission = true
            )
            TESS_STARTUP_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read startup lifecycle stage timings via tessellate.getStartupTimings().",
                shortName = "Startup Timings"
            )
            else -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.WARNING,
                description = "Unrecognized capability: $capability",
                warningText = "Unknown capability — fails closed and will not be granted.",
                shortName = capability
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
