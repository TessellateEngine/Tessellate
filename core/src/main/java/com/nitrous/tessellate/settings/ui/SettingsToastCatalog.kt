package com.nitrous.tessellate.settings.ui

/**
 * Toast notification payload emitted by the Settings UI.
 */
data class SettingsToast(
    val title: String,
    val body: String,
    val durationMs: Long = 3500L
)

/**
 * Exact locked toast strings from TDD-034.5 §1.3.
 */
object SettingsToastCatalog {
    val EXPERIMENTS_LOCKED = SettingsToast(
        title = "Enable Experiments",
        body = "In Miscellaneous, be warned features in there may be unstable"
    )

    val DEBUG_ENABLED = SettingsToast(
        title = "Debug",
        body = "Debug enabled, expect incomprehensible errors sometimes"
    )

    val DEBUG_DISABLED = SettingsToast(
        title = "Debug",
        body = "Debug disabled, expect comprehensible errors"
    )

    val EXPERIMENTS_ENABLED = SettingsToast(
        title = "Experiments",
        body = "Experiments enabled, expect shenanifoolery"
    )

    val EXPERIMENTS_DISABLED = SettingsToast(
        title = "Experiments",
        body = "Experiments disabled, expect no shenanifoolery"
    )

    fun forDebugToggle(enabled: Boolean): SettingsToast =
        if (enabled) DEBUG_ENABLED else DEBUG_DISABLED

    fun forExperimentsToggle(enabled: Boolean): SettingsToast =
        if (enabled) EXPERIMENTS_ENABLED else EXPERIMENTS_DISABLED
}
