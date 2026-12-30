package com.nitrous.tessellate.ui

import android.content.Context
import android.util.Log
import com.nitrous.tessellate.settings.ui.SettingsTheme
import com.nitrous.tessellate.settings.ui.SettingsThemeParser
import java.io.File
import java.io.IOException

/**
 * Loads the data-driven charcoal [SettingsTheme] from `filesDir/settings_theme.json` override
 * if present, otherwise bundled `assets/settings_theme.json`.
 */
object SettingsThemeLoader {
    private const val TAG = "Tessellate.SettingsTheme"
    const val THEME_FILE_NAME = "settings_theme.json"

    fun load(context: Context, bypassUserOverrides: Boolean = false): SettingsTheme {
        if (!bypassUserOverrides) {
            val overrideFile = File(context.filesDir, THEME_FILE_NAME)
            if (overrideFile.exists() && overrideFile.isFile) {
                try {
                    SettingsThemeParser.parseJson(overrideFile.readText())?.let { return it }
                } catch (e: IOException) {
                    Log.w(TAG, "Failed to read override $THEME_FILE_NAME; falling back.", e)
                }
            }
        }
        return try {
            val json = context.assets.open(THEME_FILE_NAME).bufferedReader().use { it.readText() }
            SettingsThemeParser.parseJson(json) ?: SettingsTheme.CHARCOAL_DEFAULT
        } catch (e: IOException) {
            Log.w(TAG, "Failed to load $THEME_FILE_NAME from assets; using charcoal default.", e)
            SettingsTheme.CHARCOAL_DEFAULT
        }
    }
}
