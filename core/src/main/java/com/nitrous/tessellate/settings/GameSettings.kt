package com.nitrous.tessellate.settings

import com.squareup.moshi.JsonClass

/**
 * Persistent game configuration settings serialized to `files/settings.json`.
 */
@JsonClass(generateAdapter = true)
data class GameSettings(
    var renderDistance: Int = 4,
    var sensitivity: Float = 0.22f,
    var fov: Float = 60.0f,
    var soundVolume: Float = 1.0f,
    var maxFps: Int = 60,
    var viewBobbing: Boolean = true,
    var mipmapping: Boolean = true,
    var anisotropicFiltering: Boolean = true,
    var uiScale: Float = 1.0f,
    var invertYAxis: Boolean = false,
    var autoJump: Boolean = false,
    var showCoordinates: Boolean = true,
    var enableDebugOptions: Boolean = false,
    var showDebugHud: Boolean = true,
    var showHitboxes: Boolean = false,
    var showRamUsage: Boolean = false,
    var enableNanoTimeProfiler: Boolean = false,
    var useNativeMemoryPooling: Boolean = false,
    var parallelChunkMeshing: Boolean = false,
    var asyncMeshPrebuild: Boolean = false,
    var logcatBufferSize: Int = 500,
    var enableVerboseLogging: Boolean = false,
    // TDD-034b: benchmark-gated optimization flags (ALL disabled by default until benchmark confirmation)
    var occlusionDepthPrePass: Boolean = false,
    var hudFrequencyHz: Int = 20,
    var enableOcclusionCulling: Boolean = false,
    var enableUiFrequencyDecoupling: Boolean = false,
    var enableFastBootPrefetch: Boolean = false,
    var enableTextLayoutCache: Boolean = false,
    var enableChunkSubDataUpload: Boolean = false,
    // TDD-034.5: tab gating, Controls section debug force-enable, and normalized keybinds
    var showDebugTab: Boolean = false,
    var enableExperiments: Boolean = false,
    var debugForceKeyboardSection: Boolean = false,
    var debugForceMouseSection: Boolean = false,
    var debugForceControllerSection: Boolean = false,
    // TDD-035d: SIMD master toggle and per-path toggles (all off by default)
    var enableSimd: Boolean = false,
    var simdMeshingVisibilityMasks: Boolean = false,
    var simdDirectSkylightInit: Boolean = false,
    var simdAudioBulkProcessing: Boolean = false,
    var simdBatchedFrustumTests: Boolean = false,
    var simdBatchedTerrainNoise: Boolean = false,
    var keybinds: Map<String, String> = emptyMap(),
    var modValues: Map<String, String> = emptyMap(),
    var modValueOwners: Map<String, String> = emptyMap()
) {
    companion object {
        val RENDER_DISTANCE_RANGE = 1..16
        const val MIN_SENSITIVITY = 0.05f
        const val MAX_SENSITIVITY = 2.0f
        const val MIN_FOV = 30.0f
        const val MAX_FOV = 110.0f
        const val MIN_SOUND_VOLUME = 0.0f
        const val MAX_SOUND_VOLUME = 1.0f
        const val MIN_UI_SCALE = 0.75f
        const val MAX_UI_SCALE = 1.25f
        val VALID_MAX_FPS = setOf(0, 30, 60, 120)
        val VALID_HUD_FREQUENCY_HZ = setOf(10, 15, 20, 30, 60)
    }
}
