package com.nitrous.tessellate.modding

import java.security.MessageDigest

enum class CapabilityReach {
    SELF,
    ADDON,
    ALL_OTHER,
    VANILLA
}

enum class ConsentTier {
    NORMAL,
    WARNING,
    DANGER,
    ENGINE,
    ULTRA
}

/**
 * Immutable grant binding a capability to an optional target mod ID (TDD-035.2 §4.4–4.5).
 * [targetModId] cannot be substituted for the lifetime of the grant.
 * [force] allows early engine-mod declarations targeting mods that load later.
 */
data class TargetedCapabilityGrant(
    val capability: String,
    val targetModId: String? = null,
    val force: Boolean = false
) {
    val normalizedCapability: String = capability.trim()
    val normalizedTargetModId: String? = targetModId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    fun canonicalKey(): String = if (normalizedTargetModId != null) {
        "$normalizedCapability@$normalizedTargetModId"
    } else {
        normalizedCapability
    }
}

data class CapabilityDescriptor(
    val capability: String,
    val tier: ConsentTier,
    val description: String,
    val warningText: String? = null,
    val shortName: String = capability,
    val isLowerHumiliation: Boolean = false,
    val isUpperHumiliation: Boolean = false,
    val isEnginePermission: Boolean = false,
    val reach: CapabilityReach = CapabilityReach.SELF,
    val uiTierRank: Int = 0
)

/**
 * Canonical capability definitions, Reach × Tier classification, and SHA-256 consent hashing
 * for LuaKT (TDD-031 through TDD-035.2).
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
    const val SETTINGS_REGISTER_OWN = "settings.register.own"
    const val SETTINGS_REGISTER_VANILLA = "settings.register.vanilla"
    // TDD-035e §6.1 Strike-Through capabilities (disjoint scopes; addon.settings.strikeThrough belongs to 035f)
    const val SETTINGS_STRIKE_THROUGH = "settings.strikeThrough"
    const val SETTINGS_STRIKE_THROUGH_OTHER_MODS = "settings.strikeThroughOtherMods"
    const val SETTINGS_STRIKE_THROUGH_VANILLA = "settings.strikeThroughVanilla"

    // TDD-035c Worldgen Pass & Bulk Writer Capabilities
    const val WORLDGEN_PASS_REGISTER = "worldgen.pass.register"
    const val WORLDGEN_READ = "worldgen.read"
    const val WORLDGEN_WRITE_CREATE = "worldgen.write.create"
    const val WORLDGEN_WRITE_MODIFY = "worldgen.write.modify"
    const val WORLDGEN_ORDER_DECLARE = "worldgen.order.declare"
    const val WORLDGEN_BUDGET_EXTENDED = "worldgen.budget.extended"
    const val WORLDGEN_STRUCTOID_BUDGET_EXTENDED = "worldgen.structoid.budget.extended"
    const val WORLDGEN_BUDGET_MAX = "worldgen.budget.pleaseNitrousINeedMoreBudget"
    const val WORLDGEN_STRUCTOID_BUDGET_MAX = "worldgen.structoid.budget.pleaseNitrousINeedMoreBudget"
    const val WORLDGEN_PASS_CROSS_MOD = "worldgen.pass.pleaseNitrousINeedToDoThingsToOtherModPasses"

    const val OS_INFO_READ = "os.info.read"
    const val GAME_INFO_READ = "game.info.read"
    const val GAME_INFO_FULL_READ = "game.info.full.read"
    const val LOGS_WRITE = "logs.write"
    const val LOGS_READ = "logs.read"
    const val LOGS_READ_LIVE = "logs.read.live"
    const val UI_TOAST = "ui.toast"
    const val UI_ALERT = "ui.alert"
    const val UI_DEBUG_HUD = "ui.debugHud"
    const val LOGCAT_READ_LIVE = "logcat.read.live"
    const val TESS_STARTUP_READ = "tessellate.startup.read"

    // TDD-035.3 API Surface Completion & Gap Capabilities
    const val SETTINGS_QUERY = "settings.query"
    const val SETTINGS_OWNER_READ = "settings.owner.read"
    const val WORLDGEN_QUERY = "worldgen.query"
    const val WORLDGEN_CANCEL = "worldgen.cancel"
    const val WORLDGEN_HOOK_REGISTER = "worldgen.hook.register"
    const val WORLD_SIMULATION_READ = "world.simulation.read"
    const val MOD_SELF_READ = "mod.self.read"
    const val BENCHMARK_QUERY = "benchmark.query"
    const val BENCHMARK_CANCEL = "benchmark.cancel"
    const val GAME_CAPABILITIES_READ = "game.capabilities.read"
    const val LOGGING_LEVEL_READ = "logging.level.read"
    const val LOGGING_LEVEL_MODIFY = "logging.level.modify"
    const val LOGGING_LEVEL_MODIFY_ALL = "logging.level.modify.all"
    const val WORLD_EVENT_BLOCK_CHANGED = "world.event.blockChanged"
    const val WORLD_EVENT_CHUNK = "world.event.chunk"
    const val PLAYER_EVENT = "player.event"

    // TDD-035.7a Mod API Gaps & Settings-as-JSON Capabilities (§2.12)
    const val CONTENT_READ = "content.read"
    const val CONTENT_EVENT = "content.event"
    const val PLAYER_ATTRIBUTE_READ = "player.attribute.read"
    const val GAME_DIAGNOSTICS_READ = "game.diagnostics.read"
    const val WORLDGEN_LOD_INVALIDATE = "worldgen.lod.invalidate"
    const val WORLDGEN_EVENT = "worldgen.event"
    const val ADDON_INFO_READ = "addon.info.read"
    const val SETTINGS_ISLAND_REGISTER = "settings.island.register"
    const val SETTINGS_ISLAND_READ = "settings.island.read"
    const val AUDIO_EVENT = "audio.event"
    const val ENGINE_DIAGNOSTICS_READ = "engine.diagnostics.read"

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

    // TDD-035.2 §2.1: Reclassified weak observe capability — stripped engine.* prefix, Self/Normal
    const val AUDIO_ATC_OBSERVE = "audio.atc.observe"

    // TDD-033 / TDD-035.2 Engine Audio Intervention permissions (require type = "engine" + Engine tier consent)
    const val ENGINE_AUDIO_ATC_CONFIGURE = "engine.audio.atc.configure"
    const val ENGINE_AUDIO_ATC_OVERRIDE = "engine.audio.atc.override"
    const val ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE = "engine.audio.voice_budget.configure"
    const val ENGINE_AUDIO_MIXER_CONFIGURE = "engine.audio.mixer.configure"
    const val ENGINE_AUDIO_MIXER_EXTENSION = "engine.audio.mixer.extension"

    // TDD-035.2 §4.1 Addon 5×4 capability matrix (Addon reach; add/modify/remove = Normal, intercept = Warning)
    const val ADDON_CONTENT_ADD = "addon.content.add"
    const val ADDON_CONTENT_MODIFY = "addon.content.modify"
    const val ADDON_CONTENT_REMOVE = "addon.content.remove"
    const val ADDON_CONTENT_INTERCEPT = "addon.content.intercept"

    const val ADDON_SETTINGS_ADD = "addon.settings.add"
    const val ADDON_SETTINGS_MODIFY = "addon.settings.modify"
    const val ADDON_SETTINGS_REMOVE = "addon.settings.remove"
    const val ADDON_SETTINGS_INTERCEPT = "addon.settings.intercept"
    const val ADDON_SETTINGS_STRIKE_THROUGH = "addon.settings.strikeThrough"

    const val ADDON_WORLDGEN_ADD = "addon.worldgen.add"
    const val ADDON_WORLDGEN_MODIFY = "addon.worldgen.modify"
    const val ADDON_WORLDGEN_REMOVE = "addon.worldgen.remove"
    const val ADDON_WORLDGEN_INTERCEPT = "addon.worldgen.intercept"

    const val ADDON_AUDIO_ADD = "addon.audio.add"
    const val ADDON_AUDIO_MODIFY = "addon.audio.modify"
    const val ADDON_AUDIO_REMOVE = "addon.audio.remove"
    const val ADDON_AUDIO_INTERCEPT = "addon.audio.intercept"

    const val ADDON_SCRATCHPAD_ADD = "addon.scratchpad.add"
    const val ADDON_SCRATCHPAD_MODIFY = "addon.scratchpad.modify"
    const val ADDON_SCRATCHPAD_REMOVE = "addon.scratchpad.remove"
    const val ADDON_SCRATCHPAD_INTERCEPT = "addon.scratchpad.intercept"

    val ADDON_NORMAL_CAPABILITIES = setOf(
        ADDON_CONTENT_ADD, ADDON_CONTENT_MODIFY, ADDON_CONTENT_REMOVE,
        ADDON_SETTINGS_ADD, ADDON_SETTINGS_MODIFY, ADDON_SETTINGS_REMOVE, ADDON_SETTINGS_STRIKE_THROUGH,
        ADDON_WORLDGEN_ADD, ADDON_WORLDGEN_MODIFY, ADDON_WORLDGEN_REMOVE,
        ADDON_AUDIO_ADD, ADDON_AUDIO_MODIFY, ADDON_AUDIO_REMOVE,
        ADDON_SCRATCHPAD_ADD, ADDON_SCRATCHPAD_MODIFY, ADDON_SCRATCHPAD_REMOVE,
        ADDON_INFO_READ
    )

    val ADDON_INTERCEPT_CAPABILITIES = setOf(
        ADDON_CONTENT_INTERCEPT,
        ADDON_SETTINGS_INTERCEPT,
        ADDON_WORLDGEN_INTERCEPT,
        ADDON_AUDIO_INTERCEPT,
        ADDON_SCRATCHPAD_INTERCEPT
    )

    val ADDON_CAPABILITIES = ADDON_NORMAL_CAPABILITIES + ADDON_INTERCEPT_CAPABILITIES

    val ENGINE_CAPABILITIES = setOf(
        ENGINE_AUDIO_ATC_CONFIGURE,
        ENGINE_AUDIO_ATC_OVERRIDE,
        ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE,
        ENGINE_AUDIO_MIXER_CONFIGURE,
        ENGINE_AUDIO_MIXER_EXTENSION,
        ENGINE_DIAGNOSTICS_READ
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
        SETTINGS_REGISTER_OWN,
        SETTINGS_REGISTER_VANILLA,
        SETTINGS_STRIKE_THROUGH,
        WORLDGEN_PASS_REGISTER,
        WORLDGEN_READ,
        WORLDGEN_WRITE_CREATE,
        WORLDGEN_WRITE_MODIFY,
        WORLDGEN_ORDER_DECLARE,
        WORLDGEN_BUDGET_EXTENDED,
        WORLDGEN_STRUCTOID_BUDGET_EXTENDED,
        OS_INFO_READ,
        GAME_INFO_READ,
        LOGS_WRITE,
        LOGS_READ,
        LOGS_READ_LIVE,
        UI_TOAST,
        UI_ALERT,
        UI_DEBUG_HUD,
        TESS_STARTUP_READ,
        AUDIO_PLAY,
        AUDIO_LOOP,
        AUDIO_MUSIC,
        AUDIO_CONTROL,
        AUDIO_QUERY,
        AUDIO_REGISTER,
        AUDIO_NULLIFY_ATC,
        AUDIO_ATC_OBSERVE,
        // TDD-035.3 Self/Normal capabilities
        SETTINGS_QUERY,
        SETTINGS_OWNER_READ,
        WORLDGEN_QUERY,
        WORLDGEN_CANCEL,
        WORLDGEN_HOOK_REGISTER,
        WORLD_SIMULATION_READ,
        MOD_SELF_READ,
        BENCHMARK_QUERY,
        BENCHMARK_CANCEL,
        GAME_CAPABILITIES_READ,
        LOGGING_LEVEL_READ,
        LOGGING_LEVEL_MODIFY,
        WORLD_EVENT_BLOCK_CHANGED,
        WORLD_EVENT_CHUNK,
        PLAYER_EVENT,
        // TDD-035.7a Self/Normal capabilities (ADDON_INFO_READ included via ADDON_NORMAL_CAPABILITIES)
        CONTENT_READ,
        CONTENT_EVENT,
        PLAYER_ATTRIBUTE_READ,
        GAME_DIAGNOSTICS_READ,
        WORLDGEN_LOD_INVALIDATE,
        WORLDGEN_EVENT,
        SETTINGS_ISLAND_REGISTER,
        SETTINGS_ISLAND_READ,
        AUDIO_EVENT
    ) + ADDON_NORMAL_CAPABILITIES

    val WARNING_CAPABILITIES = setOf(
        OS_QUIT,
        SETTINGS_MODIFY,
        SETTINGS_DEBUG_READ,
        SETTINGS_STRIKE_THROUGH_OTHER_MODS,
        GAME_INFO_FULL_READ,
        LOGGING_LEVEL_MODIFY_ALL
    ) + ADDON_INTERCEPT_CAPABILITIES

    val DANGER_ONLY_CAPABILITIES = setOf(
        SETTINGS_DEBUG_MODIFY,
        SETTINGS_STRIKE_THROUGH_VANILLA,
        LOGCAT_READ_LIVE
    )

    val LOWER_HUMILIATION_CAPABILITIES = setOf(
        FILES_IO_SYMLINKS,
        CONTENT_MORE_PROGRAMMATIC,
        CONTENT_MORE_SCRATCHPAD,
        AUDIO_CROSS_MOD_DISFIGURE,
        AUDIO_CROSS_MOD_SEE,
        AUDIO_MORE_BUDGET,
        WORLDGEN_BUDGET_MAX,
        WORLDGEN_STRUCTOID_BUDGET_MAX,
        @Suppress("DEPRECATION") AUDIO_CROSS_MOD
    )

    val UPPER_HUMILIATION_CAPABILITIES = setOf(
        AUDIO_PER_SAMPLE_LUA,
        AUDIO_DISABLE_ATC_GLOBAL,
        WORLDGEN_PASS_CROSS_MOD
    )

    val HUMILIATION_CAPABILITIES = LOWER_HUMILIATION_CAPABILITIES + UPPER_HUMILIATION_CAPABILITIES

    val ULTRA_CAPABILITIES = setOf(
        ULTRA_PROTECTED_FILES
    )

    val ALL_CAPABILITIES =
        NORMAL_CAPABILITIES +
            WARNING_CAPABILITIES +
            DANGER_ONLY_CAPABILITIES +
            ENGINE_CAPABILITIES +
            HUMILIATION_CAPABILITIES +
            ULTRA_CAPABILITIES

    fun isKnownCapability(capability: String): Boolean {
        return ALL_CAPABILITIES.contains(capability.trim())
    }

    fun isAddonCapability(capability: String): Boolean {
        val clean = capability.trim()
        return ADDON_CAPABILITIES.contains(clean) || clean.startsWith("addon.")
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

    fun containsEngine(capabilities: Collection<String>): Boolean {
        return capabilities.any { isEngineCapability(it) }
    }

    /**
     * Humiliation, Ultra, and Engine tiers default to session-only / explicit consent
     * unless the user enables per-mod consent persistence (TDD-035.2 §2.1–2.2).
     */
    fun requiresSessionOnlyConsent(capabilities: Collection<String>): Boolean {
        return containsHumiliation(capabilities) || containsUltra(capabilities) || containsEngine(capabilities)
    }

    fun reachFor(capability: String): CapabilityReach {
        val clean = capability.trim()
        return when {
            isAddonCapability(clean) -> CapabilityReach.ADDON
            clean == ENGINE_DIAGNOSTICS_READ -> CapabilityReach.SELF
            clean == SETTINGS_REGISTER_VANILLA ||
                clean == SETTINGS_STRIKE_THROUGH_VANILLA ||
                isEngineCapability(clean) -> CapabilityReach.VANILLA
            clean == SETTINGS_STRIKE_THROUGH_OTHER_MODS ||
                clean == FILES_IO_OTHERMODS ||
                clean == LOGGING_LEVEL_MODIFY_ALL ||
                clean == WORLDGEN_PASS_CROSS_MOD ||
                clean == AUDIO_CROSS_MOD_DISFIGURE ||
                clean == AUDIO_CROSS_MOD_SEE ||
                @Suppress("DEPRECATION") (clean == AUDIO_CROSS_MOD) -> CapabilityReach.ALL_OTHER
            else -> CapabilityReach.SELF
        }
    }

    fun tierFor(capability: String): ConsentTier {
        val clean = capability.trim()
        return when {
            isUltraTier(clean) -> ConsentTier.ULTRA
            isEngineCapability(clean) -> ConsentTier.ENGINE
            isHumiliationTier(clean) || DANGER_ONLY_CAPABILITIES.contains(clean) -> ConsentTier.DANGER
            WARNING_CAPABILITIES.contains(clean) -> ConsentTier.WARNING
            else -> ConsentTier.NORMAL
        }
    }

    /**
     * Builds the canonical addon capability name for a (namespace, verb) pair in the 5×4 matrix.
     */
    fun addonCapabilityFor(namespace: String, verb: String): String =
        "addon.${namespace.trim().lowercase()}.${verb.trim().lowercase()}"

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
            SETTINGS_REGISTER_OWN -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Register tabs, sections, and settings inside this mod's own settings island.",
                shortName = "Register Mod Settings"
            )
            SETTINGS_REGISTER_VANILLA -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Register mod-owned setting sections inside vanilla Settings tabs.",
                shortName = "Register Vanilla Tab Settings"
            )
            SETTINGS_STRIKE_THROUGH -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Strike through (disable) this mod's own tabs, sections, and settings.",
                shortName = "Strike-Through Own Settings"
            )
            SETTINGS_STRIKE_THROUGH_OTHER_MODS -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.WARNING,
                description = "Strike through (disable) other mods' tabs, sections, and settings (cannot affect vanilla).",
                warningText = "This mod can disable controls inside other mods' settings islands.",
                shortName = "Strike-Through Other Mods"
            )
            SETTINGS_STRIKE_THROUGH_VANILLA -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Strike through (disable) vanilla Settings tabs, sections, and settings.",
                warningText = "DANGER: This mod can disable core game settings and make them unusable until removed.",
                shortName = "Strike-Through Vanilla Settings"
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
            UI_TOAST -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                uiTierRank = 1,
                description = "Display non-blocking, dismissible sliding toast notifications (lower tier than ui.alert).",
                shortName = "Show Toasts"
            )
            UI_ALERT -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                uiTierRank = 2,
                description = "Display prominent in-game alert banners.",
                shortName = "Show Alerts"
            )
            UI_DEBUG_HUD -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                uiTierRank = 1,
                description = "Register, remove, and reorder custom lines on the F3-style Debug HUD.",
                shortName = "Debug HUD Lines"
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
            AUDIO_ATC_OBSERVE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Observe audio voice budget, allocation, mixer configuration, and ATC state.",
                shortName = "ATC Inspection",
                isEnginePermission = false
            )
            ENGINE_AUDIO_ATC_CONFIGURE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.ENGINE,
                reach = CapabilityReach.VANILLA,
                description = "Configure engine ATC audio thresholds (engine mods only; applies after restart).",
                warningText = "ENGINE TIER: Alters engine-level audio culling configuration after restart.",
                shortName = "ATC Configuration",
                isEnginePermission = true
            )
            ENGINE_AUDIO_ATC_OVERRIDE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.ENGINE,
                reach = CapabilityReach.VANILLA,
                description = "Override per-handle engine ATC modes (engine mods only; applies after restart).",
                warningText = "ENGINE TIER: Can bypass engine voice throttling across handles after restart.",
                shortName = "ATC Override",
                isEnginePermission = true
            )
            ENGINE_AUDIO_VOICE_BUDGET_CONFIGURE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.ENGINE,
                reach = CapabilityReach.VANILLA,
                description = "Configure engine active voice pool budget up to min(maxVoices, 512) (engine mods only).",
                warningText = "ENGINE TIER: Can alter global engine voice cap up to hardware maximum (512).",
                shortName = "Voice Budget Configuration",
                isEnginePermission = true
            )
            ENGINE_AUDIO_MIXER_CONFIGURE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.ENGINE,
                reach = CapabilityReach.VANILLA,
                description = "Configure engine audio mixer behavior (engine mods only).",
                warningText = "ENGINE TIER: Can alter global mixer channel/clipping configuration.",
                shortName = "Mixer Configuration",
                isEnginePermission = true
            )
            ENGINE_AUDIO_MIXER_EXTENSION -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.ENGINE,
                reach = CapabilityReach.VANILLA,
                description = "Register bounded per-block audio mixer extensions on the mixer thread (engine mods only).",
                warningText = "ENGINE TIER: Installs an engine-level mixer thread hook after restart.",
                shortName = "Mixer Extensions",
                isEnginePermission = true
            )
            TESS_STARTUP_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read startup lifecycle stage timings via tessellate.getStartupTimings().",
                shortName = "Startup Timings"
            )
            WORLDGEN_PASS_REGISTER -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Register custom worldgen passes into Atomic Lasagna stages.",
                shortName = "Worldgen Pass Registration"
            )
            WORLDGEN_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Read blocks from the in-progress chunk during worldgen passes.",
                shortName = "Worldgen Read"
            )
            WORLDGEN_WRITE_CREATE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Write blocks via the bulk writer inside create worldgen passes.",
                shortName = "Worldgen Create Write"
            )
            WORLDGEN_WRITE_MODIFY -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Write blocks via the bulk writer inside modify worldgen passes.",
                shortName = "Worldgen Modify Write"
            )
            WORLDGEN_ORDER_DECLARE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Declare before/after ordering constraints against named passes.",
                shortName = "Worldgen Ordering"
            )
            WORLDGEN_BUDGET_EXTENDED -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Extend chunk worldgen write budget to 32767 writes per chunk.",
                shortName = "Worldgen Budget (Extended)"
            )
            WORLDGEN_STRUCTOID_BUDGET_EXTENDED -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                description = "Extend structoid worldgen write budget to 65536 writes per pass.",
                shortName = "Structoid Budget (Extended)"
            )
            WORLDGEN_BUDGET_MAX -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Raise chunk worldgen write budget to 65536 writes per chunk.",
                warningText = "High worldgen write budget can slow chunk generation on mobile devices.",
                shortName = "Worldgen Budget (Max)",
                isLowerHumiliation = true
            )
            WORLDGEN_STRUCTOID_BUDGET_MAX -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Raise structoid worldgen write budget to 131072 writes per pass.",
                warningText = "Very high structoid write budget can spike chunk generation latency and memory.",
                shortName = "Structoid Budget (Max)",
                isLowerHumiliation = true
            )
            WORLDGEN_PASS_CROSS_MOD -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.DANGER,
                description = "Remove, reorder, or modify metadata on another mod's worldgen passes (session-only).",
                warningText = "Session-only cross-mod worldgen admin access. Allows altering or deleting other mods' generation passes.",
                shortName = "Cross-Mod Worldgen Admin",
                isUpperHumiliation = true
            )
            SETTINGS_QUERY -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Query settings tabs, sections, definitions, strike states, and effective values.",
                shortName = "Settings Introspection"
            )
            SETTINGS_OWNER_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Read the owning mod ID of settings tabs, sections, and settings.",
                shortName = "Settings Ownership"
            )
            WORLDGEN_QUERY -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Query worldgen seed, active pass/stage context, budgets, structures, and generated regions.",
                shortName = "Worldgen Queries"
            )
            WORLDGEN_CANCEL -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Cancel own worldgen passes and remove own ordering rules.",
                shortName = "Worldgen Pass Cancel"
            )
            WORLDGEN_HOOK_REGISTER -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Register worldgen pass and stage completion callbacks.",
                shortName = "Worldgen Hooks"
            )
            WORLD_SIMULATION_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Read tick rate, current TPS, lighting mode, simulation state, chunk loaded state, and dimension.",
                shortName = "World Simulation Read"
            )
            MOD_SELF_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Read own mod identity, capabilities, dependents, and enabled state.",
                shortName = "Mod Self Inspection"
            )
            BENCHMARK_QUERY -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Read the last benchmark result and staleness state.",
                shortName = "Benchmark Read"
            )
            BENCHMARK_CANCEL -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Cancel an in-flight benchmark run and trigger a new benchmark request.",
                shortName = "Benchmark Control"
            )
            GAME_CAPABILITIES_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Read platform, SIMD, audio, and engine feature capabilities.",
                shortName = "Game Capabilities Read"
            )
            LOGGING_LEVEL_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Read this mod's current minimum logging level.",
                shortName = "Log Level Read"
            )
            LOGGING_LEVEL_MODIFY -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Modify this mod's own minimum logging level.",
                shortName = "Log Level Modify"
            )
            LOGGING_LEVEL_MODIFY_ALL -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.WARNING,
                reach = CapabilityReach.ALL_OTHER,
                description = "Modify the global minimum logging level affecting all mods.",
                warningText = "This mod can suppress or raise log verbosity for every installed mod.",
                shortName = "Global Log Level Modify"
            )
            WORLD_EVENT_BLOCK_CHANGED -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Subscribe to bounded opt-in block change notifications within a declared radius.",
                shortName = "Block Change Events"
            )
            WORLD_EVENT_CHUNK -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Subscribe to chunk loaded and unloaded notifications.",
                shortName = "Chunk Events"
            )
            PLAYER_EVENT -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Subscribe to player movement and damage lifecycle events.",
                shortName = "Player Events"
            )
            CONTENT_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Query registered content identities and full descriptors across all content families.",
                shortName = "Content Read"
            )
            CONTENT_EVENT -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Subscribe to content registration notifications.",
                shortName = "Content Events"
            )
            PLAYER_ATTRIBUTE_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Read detailed player attribute info including base, final, bounds, and active modifiers.",
                shortName = "Player Attribute Read"
            )
            GAME_DIAGNOSTICS_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Read runtime memory telemetry, thermal source statuses, and device capabilities.",
                shortName = "Game Diagnostics Read"
            )
            WORLDGEN_LOD_INVALIDATE -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Request invalidation of Distant View LOD data for a chunk column.",
                shortName = "Worldgen LOD Invalidate"
            )
            WORLDGEN_EVENT -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Subscribe to worldgen LOD invalidation notifications.",
                shortName = "Worldgen Events"
            )
            ADDON_INFO_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.ADDON,
                description = "Inspect declared hooks and connected addons on a declared target mod.",
                shortName = "Addon Info Read"
            )
            SETTINGS_ISLAND_REGISTER -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Register custom settings islands and tabs using the Settings-as-JSON schema.",
                shortName = "Settings Island Register"
            )
            SETTINGS_ISLAND_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Read metadata and tabs for registered settings islands.",
                shortName = "Settings Island Read"
            )
            AUDIO_EVENT -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.NORMAL,
                reach = CapabilityReach.SELF,
                description = "Subscribe to audio voice tier change and ATC cull notifications.",
                shortName = "Audio Events"
            )
            ENGINE_DIAGNOSTICS_READ -> CapabilityDescriptor(
                capability = capability,
                tier = ConsentTier.ENGINE,
                reach = CapabilityReach.SELF,
                description = "Read internal engine tick cost breakdown and per-subsystem memory usage (engine mods only).",
                warningText = "ENGINE TIER: Requires engine mod type and explicit user consent.",
                shortName = "Engine Diagnostics Read",
                isEnginePermission = true
            )
            else -> when {
                ADDON_CAPABILITIES.contains(capability) -> {
                    val isIntercept = ADDON_INTERCEPT_CAPABILITIES.contains(capability)
                    val isStrike = capability == ADDON_SETTINGS_STRIKE_THROUGH
                    val parts = capability.split('.')
                    val ns = parts.getOrNull(1) ?: "mod"
                    val verb = parts.getOrNull(2) ?: "access"
                    CapabilityDescriptor(
                        capability = capability,
                        tier = if (isIntercept) ConsentTier.WARNING else ConsentTier.NORMAL,
                        reach = CapabilityReach.ADDON,
                        description = when {
                            isStrike -> "Strike through (disable) controls in a declared target mod's settings island."
                            isIntercept -> "Intercept declared hook points in a target mod's $ns namespace."
                            else -> "Perform '$verb' operations inside a declared target mod's $ns namespace."
                        },
                        warningText = if (isIntercept) {
                            "Allows observing, modifying, or cancelling declared hooks inside the target mod."
                        } else {
                            null
                        },
                        shortName = "Addon ${ns.replaceFirstChar { it.uppercase() }} ${verb.replaceFirstChar { it.uppercase() }}"
                    )
                }
                isEngineCapability(capability) -> CapabilityDescriptor(
                    capability = capability,
                    tier = ConsentTier.ENGINE,
                    reach = CapabilityReach.VANILLA,
                    description = "Engine-tier capability: $capability (applies after restart).",
                    warningText = "ENGINE TIER: Requires engine mod type and explicit user consent.",
                    shortName = capability,
                    isEnginePermission = true
                )
                else -> CapabilityDescriptor(
                    capability = capability,
                    tier = ConsentTier.WARNING,
                    reach = reachFor(capability),
                    description = "Unrecognized capability: $capability",
                    warningText = "Unknown capability — fails closed and will not be granted.",
                    shortName = capability
                )
            }
        }.let { desc ->
            val canonicalReach = reachFor(capability)
            if (desc.reach == canonicalReach) desc else desc.copy(reach = canonicalReach)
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

    /**
     * Target-bound SHA-256 consent hash (TDD-035.2 §4.4).
     * Canonicalizes each `(capability, targetModId)` pair deterministically so two grants
     * targeting different mods always produce distinct hashes.
     */
    fun computeConsentHashForGrants(
        capabilities: Collection<String>,
        targetedGrants: Collection<TargetedCapabilityGrant>
    ): String {
        if (targetedGrants.isEmpty()) return computeConsentHash(capabilities)
        val entries = LinkedHashSet<String>()
        val targetedCapNames = targetedGrants.map { it.normalizedCapability }.toSet()
        for (cap in capabilities) {
            val clean = cap.trim()
            if (clean.isNotEmpty() && !targetedCapNames.contains(clean)) {
                entries.add(clean)
            }
        }
        for (grant in targetedGrants) {
            if (grant.normalizedCapability.isNotEmpty()) {
                entries.add(grant.canonicalKey())
            }
        }
        return computeConsentHash(entries)
    }
}
