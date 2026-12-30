package com.nitrous.tessellate.registry

/**
 * Typed enumeration of all engine content families exposed by `content.get`, `content.getInfo`,
 * and `content.list` (TDD-035.7a §2.1).
 */
enum class ContentType(val wireName: String) {
    BLOCK("block"),
    ITEM("item"),
    RECIPE("recipe"),
    ENTITY("entity"),
    SOUND("sound"),
    ATTRIBUTE("attribute"),
    COMMAND("command"),
    STRUCTURE("structure"),
    WORLDGEN_PASS("worldgenPass"),
    SETTINGS_TAB("settingsTab");

    companion object {
        fun fromWireName(raw: String?): ContentType? {
            if (raw.isNullOrBlank()) return null
            val norm = raw.trim().lowercase()
            return entries.firstOrNull {
                it.wireName.lowercase() == norm || it.name.lowercase() == norm
            }
        }
    }
}

/**
 * Lightweight identity returned by `content.get(id, type)` and `content.list(type?)`.
 */
data class ContentIdentity(
    val id: String,
    val type: ContentType,
    val namespacedId: String
)

/**
 * Full descriptor returned by `content.getInfo(id, type)` covering all 10 content families.
 */
data class ContentDescriptor(
    val id: String,
    val type: ContentType,
    val namespacedId: String,
    val fields: Map<String, Any?> = emptyMap()
) {
    val identity: ContentIdentity
        get() = ContentIdentity(id = id, type = type, namespacedId = namespacedId)
}
