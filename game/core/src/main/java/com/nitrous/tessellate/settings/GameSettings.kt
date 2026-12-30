package com.nitrous.tessellate.settings

import com.nitrous.tessellate.karmi.JsonClass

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
    // TDD-035.5b §2 & §6: Options fill-out (bounded, safe defaults) + UI/GUI Hz throttling
    var meshingWorkerThreads: Int = DEFAULT_MESHING_WORKERS,
    var lightingProcessingBudgetUs: Int = 1_500,
    var simulationTimeBudgetMs: Int = 35,
    var nearClipDistance: Float = 0.1f,
    var farClipDistance: Float = 250.0f,
    var spatialAttenuationModel: String = "inverse_square",
    var spatialReferenceDistance: Float = 1.0f,
    var spatialDistanceRolloff: Float = 1.0f,
    var toastDisplayDurationMs: Int = 3_500,
    var meshingInFlightLimit: Int = 50,
    var lightingFallbackThresholdUs: Int = 1_500,
    var forceLightingPath: String = "auto",
    var voiceTierThresholdScale: Float = 1.0f,
    var nativeBufferSizeKb: Int = 128,
    var nativePoolCapacity: Int = 50,
    var simulationCatchUpLimit: Int = 4,
    var voiceQualityAdaptationEnabled: Boolean = true,
    var uiFrequencyHz: Int = 60,
    var guiFrequencyHz: Int = 60,
    // TDD-035.6: Fog, Skybox, Quality tab, Distant View (3-layer LODs), and hidden LOD Rot
    var distanceFogEnabled: Boolean = true,
    var leavesQualityMode: String = "default",
    var distantViewEnabled: Boolean = true,
    var distantViewDistanceChunks: Int = 64,
    var layer2DistanceChunks: Int = 12,
    var layer3DistanceChunks: Int = 24,
    var lodQualityPreset: String = "medium",
    var lodUpdateRateHz: Int = 30,
    var farplaneMode: String = "dynamic",
    var layer2EntitiesEnabled: Boolean = false,
    var layer3Style: String = "downsampled_texture",
    var lodCellSize: Int = 1,
    var lodMaxCellSize: Int = 4,
    var layer3EntityPolicy: String = "none",
    var lodMergeAxis: String = "auto",
    var lodClipDistanceBlocks: Float = 64f,
    var lodFadeEnabled: Boolean = true,
    var lodBackfaceCulling: Boolean = true,
    var lodCaveCulling: Boolean = true,
    var lodPauseOnFastMovement: Boolean = true,
    var lodMemoryProfile: String = "balanced",
    var layer2LightSource: String = "chunk_data",
    var layer3TextureSampling: Boolean = true,
    var smoothLightingEnabled: Boolean = true,
    var ambientOcclusionEnabled: Boolean = true,
    var particleQuality: String = "medium",
    var lodRotEnabled: Boolean = false,
    // TDD-035.7a §2.3: world.getDistanceTier return format ("value" default | "enum")
    var distanceTierReturnFormat: String = "value",
    // TDD-035.7b §2: Smooth lighting profiles + bounded Custom knobs (no radius/strength breakers)
    var smoothLightingProfile: String = "medium",
    var smoothLightingInterpolation: Boolean = true,
    var smoothLightingBlockShapeEval: String = "simple",
    var smoothLightingBitwiseOpt: Boolean = false,
    var smoothLightingBitwiseSimd: Boolean = false,
    // TDD-035.7b §3.2: Mipmap/filter settings (anisotropicLevel intentionally has NO upper/lower clamp on the setting itself)
    var minificationFilter: String = "trilinear",
    var magnificationFilter: String = "nearest",
    var anisotropicLevel: Int = 8,
    var lodBias: Float = 0.0f,
    var mipCap: Int = 3,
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

        // TDD-035.5b safe bounds (prevents phone-bricking values)
        const val MAX_MESHING_WORKERS = 8
        val DEFAULT_MESHING_WORKERS: Int = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, MAX_MESHING_WORKERS)
        val MESHING_WORKER_RANGE = 1..MAX_MESHING_WORKERS
        val LIGHTING_BUDGET_US_RANGE = 250..8_000
        val SIMULATION_BUDGET_MS_RANGE = 10..50
        const val MIN_NEAR_CLIP = NearFarRatioGuard.MIN_NEAR
        const val MAX_NEAR_CLIP = NearFarRatioGuard.MAX_NEAR
        const val MIN_FAR_CLIP = NearFarRatioGuard.MIN_FAR
        const val MAX_FAR_CLIP = NearFarRatioGuard.MAX_FAR
        val VALID_ATTENUATION_MODELS = setOf("inverse_square", "linear", "exponential")
        const val MIN_REF_DISTANCE = 0.25f
        const val MAX_REF_DISTANCE = 16.0f
        const val MIN_ROLLOFF = 0.0f
        const val MAX_ROLLOFF = 4.0f
        val TOAST_DURATION_MS_RANGE = 1_500..10_000
        val MESHING_IN_FLIGHT_RANGE = 4..128
        val LIGHTING_FALLBACK_US_RANGE = 250..10_000
        val VALID_FORCE_LIGHTING_PATHS = setOf("auto", "eager", "lazyprop")
        const val MIN_VOICE_TIER_SCALE = 0.5f
        const val MAX_VOICE_TIER_SCALE = 2.0f
        val VALID_NATIVE_BUFFER_KB = setOf(16, 32, 64, 128, 256, 512)
        val NATIVE_POOL_CAPACITY_RANGE = 4..200
        val SIMULATION_CATCHUP_RANGE = 1..10
        val VALID_UI_GUI_FREQUENCY_HZ = setOf(20, 30, 60, 0) // 0 = Unlimited (sync to frame schedule)

        // TDD-035.6 Distant View & Quality bounds
        val DISTANT_VIEW_DISTANCE_RANGE = 8..384 // up to 12,288 blocks across (3x3 .tmcf diameter / 2)
        val LAYER_DISTANCE_RANGE = 2..384
        val VALID_LEAVES_QUALITY = setOf("default", "fast", "fancy", "fancier", "smart", "pro")
        val VALID_LOD_QUALITY = setOf("low", "medium", "high")
        val VALID_LOD_UPDATE_RATE = setOf(20, 30, 60, 0)
        val VALID_FARPLANE_MODES = setOf("static", "dynamic")
        val VALID_LAYER3_STYLES = setOf("downsampled_texture", "solid_color")
        val VALID_LOD_CELL_SIZES = setOf(1, 2, 4)
        val VALID_LOD_MAX_CELL_SIZES = setOf(2, 4, 8)
        val VALID_LAYER3_ENTITY_POLICIES = setOf("none", "massive_only", "force_tag_only")
        val VALID_LOD_MERGE_AXES = setOf("auto", "east_west", "north_south")
        val VALID_LOD_MEMORY_PROFILES = setOf("low", "balanced", "performance")
        val VALID_LAYER2_LIGHT_SOURCES = setOf("chunk_data", "live_light")
        val VALID_PARTICLE_QUALITY = setOf("low", "medium", "high")
        const val MIN_LOD_CLIP_DISTANCE = 16f
        const val MAX_LOD_CLIP_DISTANCE = 512f
        val VALID_DISTANCE_TIER_FORMATS = setOf("value", "enum")

        // TDD-035.7b Smooth lighting & Mipmap/Filter constants
        val VALID_SMOOTH_LIGHTING_PROFILES = setOf("basic", "medium", "agony", "custom")
        val VALID_BLOCK_SHAPE_EVAL_MODES = setOf("off", "simple", "full")
        val VALID_MIN_FILTERS = setOf("nearest", "bilinear", "trilinear")
        val VALID_MAG_FILTERS = setOf("nearest", "bilinear")
        val VALID_ANISOTROPIC_LEVELS = listOf(1, 2, 4, 8, 16)
        const val MIN_LOD_BIAS = -1.0f
        const val MAX_LOD_BIAS = 2.0f
        val MIP_CAP_RANGE = 0..3
    }
}
