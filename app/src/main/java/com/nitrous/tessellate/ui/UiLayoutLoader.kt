package com.nitrous.tessellate.ui

import android.content.Context
import android.util.Log
import com.nitrous.tessellate.ui.model.UiLayoutConfig
import com.nitrous.tessellate.ui.model.UiLayoutParser
import java.io.File

/**
 * Android loader for [UiLayoutConfig] that reads modder overrides in `filesDir/ui_layout.json`
 * if present, otherwise bundled `assets/ui_layout.json`, delegating parsing to `:core`'s [UiLayoutParser].
 */
object UiLayoutLoader {
    private const val TAG = "Tessellate.UiLayout"
    const val LAYOUT_FILE_NAME = "ui_layout.json"

    fun load(context: Context, bypassUserOverrides: Boolean = false): UiLayoutConfig {
        if (!bypassUserOverrides) {
            val overrideFile = File(context.filesDir, LAYOUT_FILE_NAME)
            if (overrideFile.exists() && overrideFile.isFile) {
                try {
                    parseJson(overrideFile.readText(), "filesDir/$LAYOUT_FILE_NAME")?.let { return it }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to read override $LAYOUT_FILE_NAME; falling back.", e)
                }
            }
        }

        return try {
            val json = context.assets.open(LAYOUT_FILE_NAME).bufferedReader().use { it.readText() }
            parseJson(json, "assets/$LAYOUT_FILE_NAME") ?: UiLayoutConfig()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open $LAYOUT_FILE_NAME from assets; using default layout.", e)
            UiLayoutConfig()
        }
    }

    fun parseJson(json: String, sourceLabel: String = "json"): UiLayoutConfig? {
        if (json.isBlank()) return null
        val parsed = UiLayoutParser.parseJson(json)
        if (parsed == null) {
            Log.w(TAG, "Malformed UI layout in $sourceLabel; falling back.")
        }
        return parsed
    }
}
