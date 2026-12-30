package com.nitrous.tessellate.settings.ui

import com.nitrous.tessellate.karmi.JsonAdapter
import com.nitrous.tessellate.karmi.JsonDataException
import com.nitrous.tessellate.karmi.Moshi
import com.nitrous.tessellate.karmi.Types
import java.io.IOException

/**
 * RGBA float color used by the data-driven settings UI theme (0f..1f per channel).
 */
data class ThemeColor(
    val r: Float,
    val g: Float,
    val b: Float,
    val a: Float = 1f
) {
    fun toHex(includeAlpha: Boolean = false): String {
        val ri = (r.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        val gi = (g.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        val bi = (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        return if (includeAlpha) {
            val ai = (a.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
            String.format("#%02X%02X%02X%02X", ai, ri, gi, bi)
        } else {
            String.format("#%02X%02X%02X", ri, gi, bi)
        }
    }

    companion object {
        fun fromHex(raw: String?, fallback: ThemeColor): ThemeColor {
            if (raw.isNullOrBlank()) return fallback
            val clean = raw.trim().removePrefix("#")
            return try {
                when (clean.length) {
                    6 -> {
                        val rgb = clean.toLong(16)
                        ThemeColor(
                            r = ((rgb shr 16) and 0xFF) / 255f,
                            g = ((rgb shr 8) and 0xFF) / 255f,
                            b = (rgb and 0xFF) / 255f,
                            a = 1f
                        )
                    }
                    8 -> {
                        val argb = clean.toLong(16)
                        ThemeColor(
                            a = ((argb shr 24) and 0xFF) / 255f,
                            r = ((argb shr 16) and 0xFF) / 255f,
                            g = ((argb shr 8) and 0xFF) / 255f,
                            b = (argb and 0xFF) / 255f
                        )
                    }
                    else -> fallback
                }
            } catch (_: NumberFormatException) {
                fallback
            }
        }
    }
}

/**
 * Data-driven charcoal theme for the Settings UI (TDD-034.5 §5).
 * Completely independent of the layout model and never reuses Tesselate's green UI textures.
 */
data class SettingsTheme(
    val name: String = "charcoal",
    val frameBackground: ThemeColor = ThemeColor.fromHex("#E6181A1D", ThemeColor(0.094f, 0.102f, 0.114f, 0.90f)),
    val railBackground: ThemeColor = ThemeColor.fromHex("#F01E2024", ThemeColor(0.118f, 0.125f, 0.141f, 0.94f)),
    val pageBackground: ThemeColor = ThemeColor.fromHex("#E822252A", ThemeColor(0.133f, 0.145f, 0.165f, 0.91f)),
    val rowBackground: ThemeColor = ThemeColor.fromHex("#FF2B2F36", ThemeColor(0.169f, 0.184f, 0.212f, 1f)),
    val rowHoverBackground: ThemeColor = ThemeColor.fromHex("#FF353A42", ThemeColor(0.208f, 0.227f, 0.259f, 1f)),
    val tabSelectedBackground: ThemeColor = ThemeColor.fromHex("#FF3A404A", ThemeColor(0.227f, 0.251f, 0.290f, 1f)),
    val border: ThemeColor = ThemeColor.fromHex("#FF434954", ThemeColor(0.263f, 0.286f, 0.329f, 1f)),
    val textPrimary: ThemeColor = ThemeColor.fromHex("#FFECEEF2", ThemeColor(0.925f, 0.933f, 0.949f, 1f)),
    val textSecondary: ThemeColor = ThemeColor.fromHex("#FFA8B0BC", ThemeColor(0.659f, 0.690f, 0.737f, 1f)),
    val textDisabled: ThemeColor = ThemeColor.fromHex("#FF6E7580", ThemeColor(0.431f, 0.459f, 0.502f, 1f)),
    val accent: ThemeColor = ThemeColor.fromHex("#FF7BA8E0", ThemeColor(0.482f, 0.659f, 0.878f, 1f)),
    val focusRing: ThemeColor = ThemeColor.fromHex("#FF9AC2F2", ThemeColor(0.604f, 0.761f, 0.949f, 1f)),
    val warning: ThemeColor = ThemeColor.fromHex("#FFE5A94C", ThemeColor(0.898f, 0.663f, 0.298f, 1f)),
    val toastBackground: ThemeColor = ThemeColor.fromHex("#F51F2329", ThemeColor(0.122f, 0.137f, 0.161f, 0.96f)),
    val scrollbarTrack: ThemeColor = ThemeColor.fromHex("#9914161A", ThemeColor(0.078f, 0.086f, 0.102f, 0.60f)),
    val scrollbarThumb: ThemeColor = ThemeColor.fromHex("#FF5D6573", ThemeColor(0.365f, 0.396f, 0.451f, 1f)),
    val popoverBackground: ThemeColor = ThemeColor.fromHex("#FA1C1F24", ThemeColor(0.110f, 0.122f, 0.141f, 0.98f)),
    val sliderTrack: ThemeColor = ThemeColor.fromHex("#FF16181C", ThemeColor(0.086f, 0.094f, 0.110f, 1f)),
    val sliderFill: ThemeColor = ThemeColor.fromHex("#FF6E9ED9", ThemeColor(0.431f, 0.620f, 0.851f, 1f)),
    val titleFontScale: Int = 3,
    val bodyFontScale: Int = 2,
    val borderThicknessPx: Int = 2,
    val focusRingThicknessPx: Int = 3,
    val useGreenUiTextures: Boolean = false
) {
    /** Sanity check verifying charcoal theme stays distinct from green HUD textures. */
    val isCharcoalNeutral: Boolean
        get() {
            val bg = pageBackground
            return !useGreenUiTextures && bg.r < 0.30f && bg.g < 0.30f && bg.b < 0.35f &&
                (bg.g - maxOf(bg.r, bg.b)) < 0.05f
        }

    companion object {
        val CHARCOAL_DEFAULT = SettingsTheme()
    }
}

/**
 * Parses data-driven `settings_theme.json` safely with per-field fallback to [SettingsTheme.CHARCOAL_DEFAULT].
 */
object SettingsThemeParser {
    private val moshi = Moshi.Builder().build()
    private val mapType = Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
    private val mapAdapter: JsonAdapter<Map<String, Any?>> = moshi.adapter(mapType)

    fun parseJson(json: String?): SettingsTheme? {
        if (json.isNullOrBlank()) return null
        val root = try {
            mapAdapter.fromJson(json)
        } catch (_: JsonDataException) {
            return null
        } catch (_: IOException) {
            return null
        } ?: return null

        val d = SettingsTheme.CHARCOAL_DEFAULT
        @Suppress("UNCHECKED_CAST")
        val colors = (root["colors"] as? Map<String, Any?>) ?: root
        fun color(key: String, fallback: ThemeColor): ThemeColor =
            ThemeColor.fromHex(colors[key] as? String, fallback)

        fun intField(key: String, fallback: Int, min: Int, max: Int): Int {
            val raw = (root[key] as? Number)?.toInt() ?: return fallback
            return raw.coerceIn(min, max)
        }

        return SettingsTheme(
            name = (root["name"] as? String)?.takeIf { it.isNotBlank() } ?: d.name,
            frameBackground = color("frameBackground", d.frameBackground),
            railBackground = color("railBackground", d.railBackground),
            pageBackground = color("pageBackground", d.pageBackground),
            rowBackground = color("rowBackground", d.rowBackground),
            rowHoverBackground = color("rowHoverBackground", d.rowHoverBackground),
            tabSelectedBackground = color("tabSelectedBackground", d.tabSelectedBackground),
            border = color("border", d.border),
            textPrimary = color("textPrimary", d.textPrimary),
            textSecondary = color("textSecondary", d.textSecondary),
            textDisabled = color("textDisabled", d.textDisabled),
            accent = color("accent", d.accent),
            focusRing = color("focusRing", d.focusRing),
            warning = color("warning", d.warning),
            toastBackground = color("toastBackground", d.toastBackground),
            scrollbarTrack = color("scrollbarTrack", d.scrollbarTrack),
            scrollbarThumb = color("scrollbarThumb", d.scrollbarThumb),
            popoverBackground = color("popoverBackground", d.popoverBackground),
            sliderTrack = color("sliderTrack", d.sliderTrack),
            sliderFill = color("sliderFill", d.sliderFill),
            titleFontScale = intField("titleFontScale", d.titleFontScale, 1, 6),
            bodyFontScale = intField("bodyFontScale", d.bodyFontScale, 1, 4),
            borderThicknessPx = intField("borderThicknessPx", d.borderThicknessPx, 1, 6),
            focusRingThicknessPx = intField("focusRingThicknessPx", d.focusRingThicknessPx, 1, 8),
            useGreenUiTextures = false
        )
    }
}
