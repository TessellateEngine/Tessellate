package com.nitrous.tessellate.settings

import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.settings.ui.StrikeTargetType
import com.nitrous.tessellate.ui.ToastKind
import com.nitrous.tessellate.world.BlockShapeEvalMode
import com.nitrous.tessellate.world.DistanceSliderField
import com.nitrous.tessellate.world.DistantViewDistances
import com.nitrous.tessellate.world.FarplaneMode
import com.nitrous.tessellate.world.Layer2LightSource
import com.nitrous.tessellate.world.Layer3EntityPolicy
import com.nitrous.tessellate.world.Layer3Style
import com.nitrous.tessellate.world.LeavesQualityMode
import com.nitrous.tessellate.world.LodCellSize
import com.nitrous.tessellate.world.LodMaxCellSize
import com.nitrous.tessellate.world.LodMemoryProfile
import com.nitrous.tessellate.world.LodMergeAxis
import com.nitrous.tessellate.world.LodQualityPreset
import com.nitrous.tessellate.world.LodUpdateRate
import com.nitrous.tessellate.world.MagnificationFilterMode
import com.nitrous.tessellate.world.MinificationFilterMode
import com.nitrous.tessellate.world.SmoothLightingConfig
import com.nitrous.tessellate.world.SmoothLightingProfile
import kotlin.math.roundToInt

/**
 * Registers all TDD-035.6 / TDD-035.7b Quality tab, Distance Fog, Distant View (Section 1 & Section 2),
 * Smooth Lighting profiles, Texture Filtering, Other Quality, and hidden `LOD Rot` settings into [SettingsRegistry].
 */
object QualitySettingsRegistrar {

    const val CAT_QUALITY_LEAVES = "quality_leaves"
    const val CAT_QUALITY_DISTANT_VIEW_BASIC = "quality_distant_view_basic"
    const val CAT_QUALITY_DISTANT_VIEW_ADVANCED = "quality_distant_view_advanced"
    const val CAT_QUALITY_SMOOTH_LIGHTING = "quality_smooth_lighting"
    const val CAT_QUALITY_TEXTURE_FILTERING = "quality_texture_filtering"
    const val CAT_QUALITY_OTHER = "quality_other"
    const val CAT_QUALITY_LOD_ROT = "quality_lod_rot"

    const val SMOOTH_LIGHTING_BITWISE_SIMD_ID = "tessellate:smooth_lighting_bitwise_simd"
    const val ANISOTROPIC_LEVEL_ID = "tessellate:anisotropic_level"
    const val LOD_ROT_SETTING_ID = "tessellate:lod_rot"
    const val LOD_ROT_DESCRIPTION = "causes myopia"
    private const val STRIKE_OWNER_ENGINE = "tessellate"
    private const val STRIKE_ID_DV_ADV = "tessellate:distant_view_section2_gate"
    private const val STRIKE_ID_BITWISE_SIMD = "tessellate:smooth_lighting_bitwise_simd_gate"

    fun registerAll(engine: TessellateEngine, registry: SettingsRegistry) {
        val refs = registry.references
        val defaults = GameSettings()
        val placeholder = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER

        // Distance Fog toggle in Graphics tab (ON by default)
        refs.registerProperty(
            id = "Render.distanceFogEnabled",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.distanceFogEnabled },
            setter = { raw ->
                val v = (raw as? Boolean) ?: defaults.distanceFogEnabled
                engine.updateAndPersistSettings { it.copy(distanceFogEnabled = v) }
            }
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:distance_fog",
                label = "Distance Fog",
                description = placeholder,
                controlType = SettingControlType.TOGGLE,
                referenceId = "Render.distanceFogEnabled",
                defaultValue = defaults.distanceFogEnabled,
                categoryId = VanillaSettingsRegistrar.CAT_VIDEO,
                screen = SettingScreenTarget.SETTINGS,
                order = 5,
                performanceImpact = SettingImpact.Range(0, 1),
                memoryImpact = SettingImpact.Range(0, 0),
                thermalImpact = SettingImpact.Range(0, 1)
            )
        )

        // Quality tab categories (ordered cleanly between Graphics and Accessibility)
        registry.registerCategory(
            SettingCategory(
                id = CAT_QUALITY_LEAVES,
                label = "Leaves Quality",
                screen = SettingScreenTarget.SETTINGS,
                order = 21,
                tabId = SettingsTabId.QUALITY
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_QUALITY_DISTANT_VIEW_BASIC,
                label = "Distant View",
                screen = SettingScreenTarget.SETTINGS,
                order = 22,
                tabId = SettingsTabId.QUALITY
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_QUALITY_DISTANT_VIEW_ADVANCED,
                label = "Distant View (Advanced)",
                screen = SettingScreenTarget.SETTINGS,
                order = 23,
                tabId = SettingsTabId.QUALITY
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_QUALITY_SMOOTH_LIGHTING,
                label = "Smooth Lighting",
                screen = SettingScreenTarget.SETTINGS,
                order = 24,
                tabId = SettingsTabId.QUALITY
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_QUALITY_TEXTURE_FILTERING,
                label = "Texture Filtering",
                screen = SettingScreenTarget.SETTINGS,
                order = 25,
                tabId = SettingsTabId.QUALITY
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_QUALITY_OTHER,
                label = "Other Quality",
                screen = SettingScreenTarget.SETTINGS,
                order = 26,
                tabId = SettingsTabId.QUALITY
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_QUALITY_LOD_ROT,
                label = "LOD Rot",
                screen = SettingScreenTarget.SETTINGS,
                order = 27,
                tabId = SettingsTabId.QUALITY
            )
        )

        // --- Leaves Quality (cycling, 6 modes) ---
        refs.registerProperty(
            id = "Quality.leavesMode",
            valueType = ReferenceValueType.STRING,
            getter = { engine.currentSettings.leavesQualityMode },
            setter = { raw ->
                val v = LeavesQualityMode.fromWire(raw?.toString()).wireValue
                engine.updateAndPersistSettings { it.copy(leavesQualityMode = v) }
            }
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:leaves_quality",
                label = "Leaves Quality",
                description = placeholder,
                controlType = SettingControlType.CYCLING,
                referenceId = "Quality.leavesMode",
                defaultValue = defaults.leavesQualityMode,
                categoryId = CAT_QUALITY_LEAVES,
                screen = SettingScreenTarget.SETTINGS,
                order = 1,
                options = LeavesQualityMode.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
                performanceImpact = SettingImpact.Range(1, 7),
                memoryImpact = SettingImpact.Range(0, 2),
                thermalImpact = SettingImpact.Range(1, 6)
            )
        )

        // --- Distant View Section 1 (basic, master toggle gates Section 2) ---
        refs.registerProperty(
            id = "DistantView.enabled",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.distantViewEnabled },
            setter = { raw ->
                val v = (raw as? Boolean) ?: defaults.distantViewEnabled
                engine.updateAndPersistSettings { it.copy(distantViewEnabled = v) }
                syncDistantViewSectionStrike(engine)
            }
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:distant_view_enabled",
                label = "Enable Distant View",
                description = placeholder,
                controlType = SettingControlType.TOGGLE,
                referenceId = "DistantView.enabled",
                defaultValue = defaults.distantViewEnabled,
                categoryId = CAT_QUALITY_DISTANT_VIEW_BASIC,
                screen = SettingScreenTarget.SETTINGS,
                order = 1,
                performanceImpact = SettingImpact.Range(0, 8),
                memoryImpact = SettingImpact.Range(0, 9),
                thermalImpact = SettingImpact.Range(0, 7)
            )
        )

        fun applyDistanceChange(
            dvd: Int,
            l2: Int,
            l3: Int,
            changed: DistanceSliderField
        ) {
            val result = DistantViewDistances.enforce(dvd, l2, l3, changed)
            val toastMsg = result.rejectionToastMessage
            if (result.wasAdjusted && toastMsg != null) {
                emitDistanceClampToast(engine, toastMsg)
            }
            engine.updateAndPersistSettings {
                it.copy(
                    distantViewDistanceChunks = result.distantViewDistanceChunks,
                    layer2DistanceChunks = result.layer2DistanceChunks,
                    layer3DistanceChunks = result.layer3DistanceChunks
                )
            }
        }

        refs.registerProperty(
            id = "DistantView.distanceChunks",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.distantViewDistanceChunks.toDouble() },
            setter = { raw ->
                val cur = engine.currentSettings
                val nextDvd = (raw as? Number)?.toDouble()?.roundToInt() ?: cur.distantViewDistanceChunks
                applyDistanceChange(nextDvd, cur.layer2DistanceChunks, cur.layer3DistanceChunks, DistanceSliderField.DISTANT_VIEW_DISTANCE)
            }
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:distant_view_distance",
                label = "Distant View Distance",
                description = placeholder,
                controlType = SettingControlType.SLIDER,
                referenceId = "DistantView.distanceChunks",
                defaultValue = defaults.distantViewDistanceChunks.toDouble(),
                categoryId = CAT_QUALITY_DISTANT_VIEW_BASIC,
                screen = SettingScreenTarget.SETTINGS,
                order = 2,
                min = GameSettings.DISTANT_VIEW_DISTANCE_RANGE.first.toDouble(),
                max = GameSettings.DISTANT_VIEW_DISTANCE_RANGE.last.toDouble(),
                step = 2.0,
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.distantViewDistanceChunks} ch" },
                performanceImpact = SettingImpact.Range(2, 13),
                memoryImpact = SettingImpact.Range(2, 14),
                thermalImpact = SettingImpact.Range(2, 12)
            )
        )

        refs.registerProperty(
            id = "DistantView.layer2DistanceChunks",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.layer2DistanceChunks.toDouble() },
            setter = { raw ->
                val cur = engine.currentSettings
                val nextL2 = (raw as? Number)?.toDouble()?.roundToInt() ?: cur.layer2DistanceChunks
                applyDistanceChange(cur.distantViewDistanceChunks, nextL2, cur.layer3DistanceChunks, DistanceSliderField.LAYER_2_DISTANCE)
            }
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:layer2_distance",
                label = "Layer 2 Distance",
                description = placeholder,
                controlType = SettingControlType.SLIDER,
                referenceId = "DistantView.layer2DistanceChunks",
                defaultValue = defaults.layer2DistanceChunks.toDouble(),
                categoryId = CAT_QUALITY_DISTANT_VIEW_BASIC,
                screen = SettingScreenTarget.SETTINGS,
                order = 3,
                min = GameSettings.LAYER_DISTANCE_RANGE.first.toDouble(),
                max = GameSettings.LAYER_DISTANCE_RANGE.last.toDouble(),
                step = 1.0,
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.layer2DistanceChunks} ch" },
                performanceImpact = SettingImpact.Range(1, 9),
                memoryImpact = SettingImpact.Range(1, 8),
                thermalImpact = SettingImpact.Range(1, 8)
            )
        )

        refs.registerProperty(
            id = "DistantView.layer3DistanceChunks",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.layer3DistanceChunks.toDouble() },
            setter = { raw ->
                val cur = engine.currentSettings
                val nextL3 = (raw as? Number)?.toDouble()?.roundToInt() ?: cur.layer3DistanceChunks
                applyDistanceChange(cur.distantViewDistanceChunks, cur.layer2DistanceChunks, nextL3, DistanceSliderField.LAYER_3_DISTANCE)
            }
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:layer3_distance",
                label = "Layer 3 Distance",
                description = placeholder,
                controlType = SettingControlType.SLIDER,
                referenceId = "DistantView.layer3DistanceChunks",
                defaultValue = defaults.layer3DistanceChunks.toDouble(),
                categoryId = CAT_QUALITY_DISTANT_VIEW_BASIC,
                screen = SettingScreenTarget.SETTINGS,
                order = 4,
                min = GameSettings.LAYER_DISTANCE_RANGE.first.toDouble(),
                max = GameSettings.LAYER_DISTANCE_RANGE.last.toDouble(),
                step = 1.0,
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.layer3DistanceChunks} ch" },
                performanceImpact = SettingImpact.Range(1, 10),
                memoryImpact = SettingImpact.Range(2, 11),
                thermalImpact = SettingImpact.Range(1, 9)
            )
        )

        registerDropdown(
            registry, refs, "DistantView.lodQuality", "tessellate:lod_quality", "LOD Quality",
            CAT_QUALITY_DISTANT_VIEW_BASIC, 5, defaults.lodQualityPreset,
            LodQualityPreset.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
            getter = { engine.currentSettings.lodQualityPreset },
            setter = { v -> engine.updateAndPersistSettings { it.copy(lodQualityPreset = LodQualityPreset.fromWire(v).wireValue) } },
            perf = SettingImpact.Range(1, 8), mem = SettingImpact.Range(1, 9), therm = SettingImpact.Range(1, 7)
        )
        registerDropdown(
            registry, refs, "DistantView.lodUpdateRate", "tessellate:lod_update_rate", "LOD Update Rate",
            CAT_QUALITY_DISTANT_VIEW_BASIC, 6, defaults.lodUpdateRateHz.toString(),
            LodUpdateRate.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
            getter = { engine.currentSettings.lodUpdateRateHz.toString() },
            setter = { v -> engine.updateAndPersistSettings { it.copy(lodUpdateRateHz = LodUpdateRate.fromWire(v).hz) } },
            perf = SettingImpact.Range(1, 6), mem = SettingImpact.Range(0, 2), therm = SettingImpact.Range(1, 6)
        )
        registerToggle(
            registry, refs, "DistantView.layer2Entities", "tessellate:layer2_entities", "Layer 2 Entities",
            CAT_QUALITY_DISTANT_VIEW_BASIC, 8, defaults.layer2EntitiesEnabled,
            getter = { engine.currentSettings.layer2EntitiesEnabled },
            setter = { v -> engine.updateAndPersistSettings { it.copy(layer2EntitiesEnabled = v) } },
            perf = SettingImpact.Range(0, 6), mem = SettingImpact.Range(0, 3), therm = SettingImpact.Range(0, 5)
        )
        registerDropdown(
            registry, refs, "DistantView.farplaneMode", "tessellate:farplane_mode", "Farplane Mode",
            CAT_QUALITY_DISTANT_VIEW_BASIC, 7, defaults.farplaneMode,
            FarplaneMode.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
            getter = { engine.currentSettings.farplaneMode },
            setter = { v -> engine.updateAndPersistSettings { it.copy(farplaneMode = FarplaneMode.fromWire(v).wireValue) } },
            perf = SettingImpact.Range(1, 3), mem = SettingImpact.Range(0, 1), therm = SettingImpact.Range(0, 2)
        )
        registerDropdown(
            registry, refs, "DistantView.layer3Style", "tessellate:layer3_style", "Layer 3 Style",
            CAT_QUALITY_DISTANT_VIEW_BASIC, 9, defaults.layer3Style,
            Layer3Style.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
            getter = { engine.currentSettings.layer3Style },
            setter = { v -> engine.updateAndPersistSettings { it.copy(layer3Style = Layer3Style.fromWire(v).wireValue) } },
            perf = SettingImpact.Range(1, 5), mem = SettingImpact.Range(1, 4), therm = SettingImpact.Range(1, 4)
        )

        // --- Distant View Section 2 (advanced — struck when Enable Distant View is OFF) ---
        registerDropdown(
            registry, refs, "DistantView.lodCellSize", "tessellate:lod_cell_size", "LOD Cell Size",
            CAT_QUALITY_DISTANT_VIEW_ADVANCED, 1, defaults.lodCellSize.toString(),
            LodCellSize.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
            getter = { engine.currentSettings.lodCellSize.toString() },
            setter = { v -> engine.updateAndPersistSettings { it.copy(lodCellSize = LodCellSize.fromWire(v).dim) } },
            perf = SettingImpact.Range(2, 10), mem = SettingImpact.Range(2, 10), therm = SettingImpact.Range(2, 9)
        )
        registerDropdown(
            registry, refs, "DistantView.lodMaxCellSize", "tessellate:lod_max_cell_size", "LOD Max Cell Size",
            CAT_QUALITY_DISTANT_VIEW_ADVANCED, 2, defaults.lodMaxCellSize.toString(),
            LodMaxCellSize.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
            getter = { engine.currentSettings.lodMaxCellSize.toString() },
            setter = { v -> engine.updateAndPersistSettings { it.copy(lodMaxCellSize = LodMaxCellSize.fromWire(v).dim) } },
            perf = SettingImpact.Range(1, 7), mem = SettingImpact.Range(1, 8), therm = SettingImpact.Range(1, 6)
        )
        registerDropdown(
            registry, refs, "DistantView.layer3EntityPolicy", "tessellate:layer3_entity_policy", "Layer 3 Entity Policy",
            CAT_QUALITY_DISTANT_VIEW_ADVANCED, 3, defaults.layer3EntityPolicy,
            Layer3EntityPolicy.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
            getter = { engine.currentSettings.layer3EntityPolicy },
            setter = { v -> engine.updateAndPersistSettings { it.copy(layer3EntityPolicy = Layer3EntityPolicy.fromWire(v).wireValue) } },
            perf = SettingImpact.Range(0, 4), mem = SettingImpact.Range(0, 2), therm = SettingImpact.Range(0, 3)
        )
        registerDropdown(
            registry, refs, "DistantView.lodMergeAxis", "tessellate:lod_merge_axis", "LOD Merge Axis",
            CAT_QUALITY_DISTANT_VIEW_ADVANCED, 4, defaults.lodMergeAxis,
            LodMergeAxis.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
            getter = { engine.currentSettings.lodMergeAxis },
            setter = { v -> engine.updateAndPersistSettings { it.copy(lodMergeAxis = LodMergeAxis.fromWire(v).wireValue) } },
            perf = SettingImpact.Range(1, 3), mem = SettingImpact.Range(0, 1), therm = SettingImpact.Range(0, 2)
        )
        refs.registerProperty(
            id = "DistantView.lodClipDistance",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.lodClipDistanceBlocks.toDouble() },
            setter = { raw ->
                val v = (raw as? Number)?.toFloat()?.coerceIn(
                    GameSettings.MIN_LOD_CLIP_DISTANCE,
                    GameSettings.MAX_LOD_CLIP_DISTANCE
                ) ?: defaults.lodClipDistanceBlocks
                engine.updateAndPersistSettings { it.copy(lodClipDistanceBlocks = v) }
            }
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:lod_clip_distance",
                label = "LOD Clip Distance",
                description = placeholder,
                controlType = SettingControlType.SLIDER,
                referenceId = "DistantView.lodClipDistance",
                defaultValue = defaults.lodClipDistanceBlocks.toDouble(),
                categoryId = CAT_QUALITY_DISTANT_VIEW_ADVANCED,
                screen = SettingScreenTarget.SETTINGS,
                order = 5,
                min = GameSettings.MIN_LOD_CLIP_DISTANCE.toDouble(),
                max = GameSettings.MAX_LOD_CLIP_DISTANCE.toDouble(),
                step = 8.0,
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.lodClipDistanceBlocks.toInt()} b" },
                performanceImpact = SettingImpact.Range(1, 5),
                memoryImpact = SettingImpact.Range(0, 1),
                thermalImpact = SettingImpact.Range(1, 4)
            )
        )
        registerToggle(
            registry, refs, "DistantView.lodFade", "tessellate:lod_fade", "LOD Fade",
            CAT_QUALITY_DISTANT_VIEW_ADVANCED, 6, defaults.lodFadeEnabled,
            getter = { engine.currentSettings.lodFadeEnabled },
            setter = { v -> engine.updateAndPersistSettings { it.copy(lodFadeEnabled = v) } },
            perf = SettingImpact.Range(0, 2), mem = SettingImpact.Range(0, 0), therm = SettingImpact.Range(0, 2)
        )
        registerToggle(
            registry, refs, "DistantView.lodBackfaceCulling", "tessellate:lod_backface_culling", "LOD Backface Culling",
            CAT_QUALITY_DISTANT_VIEW_ADVANCED, 7, defaults.lodBackfaceCulling,
            getter = { engine.currentSettings.lodBackfaceCulling },
            setter = { v -> engine.updateAndPersistSettings { it.copy(lodBackfaceCulling = v) } },
            perf = SettingImpact.Range(0, 4), mem = SettingImpact.Range(0, 1), therm = SettingImpact.Range(0, 3)
        )
        registerToggle(
            registry, refs, "DistantView.lodCaveCulling", "tessellate:lod_cave_culling", "LOD Cave Culling",
            CAT_QUALITY_DISTANT_VIEW_ADVANCED, 8, defaults.lodCaveCulling,
            getter = { engine.currentSettings.lodCaveCulling },
            setter = { v -> engine.updateAndPersistSettings { it.copy(lodCaveCulling = v) } },
            perf = SettingImpact.Range(0, 5), mem = SettingImpact.Range(0, 2), therm = SettingImpact.Range(0, 4)
        )
        registerToggle(
            registry, refs, "DistantView.lodPauseOnFastMove", "tessellate:lod_pause_on_fast_move", "LOD Pause on Fast Movement",
            CAT_QUALITY_DISTANT_VIEW_ADVANCED, 9, defaults.lodPauseOnFastMovement,
            getter = { engine.currentSettings.lodPauseOnFastMovement },
            setter = { v -> engine.updateAndPersistSettings { it.copy(lodPauseOnFastMovement = v) } },
            perf = SettingImpact.Range(0, 4), mem = SettingImpact.Range(0, 1), therm = SettingImpact.Range(0, 4)
        )
        registerDropdown(
            registry, refs, "DistantView.lodMemoryProfile", "tessellate:lod_memory_profile", "LOD Memory Profile",
            CAT_QUALITY_DISTANT_VIEW_ADVANCED, 10, defaults.lodMemoryProfile,
            LodMemoryProfile.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
            getter = { engine.currentSettings.lodMemoryProfile },
            setter = { v -> engine.updateAndPersistSettings { it.copy(lodMemoryProfile = LodMemoryProfile.fromWire(v).wireValue) } },
            perf = SettingImpact.Range(1, 5), mem = SettingImpact.Range(2, 12), therm = SettingImpact.Range(1, 5)
        )
        registerDropdown(
            registry, refs, "DistantView.layer2LightSource", "tessellate:layer2_light_source", "Layer 2 Light Source",
            CAT_QUALITY_DISTANT_VIEW_ADVANCED, 11, defaults.layer2LightSource,
            Layer2LightSource.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
            getter = { engine.currentSettings.layer2LightSource },
            setter = { v -> engine.updateAndPersistSettings { it.copy(layer2LightSource = Layer2LightSource.fromWire(v).wireValue) } },
            perf = SettingImpact.Range(1, 7), mem = SettingImpact.Range(0, 2), therm = SettingImpact.Range(1, 6)
        )
        registerToggle(
            registry, refs, "DistantView.layer3TextureSampling", "tessellate:layer3_texture_sampling", "Layer 3 Texture Sampling",
            CAT_QUALITY_DISTANT_VIEW_ADVANCED, 12, defaults.layer3TextureSampling,
            getter = { engine.currentSettings.layer3TextureSampling },
            setter = { v -> engine.updateAndPersistSettings { it.copy(layer3TextureSampling = v) } },
            perf = SettingImpact.Range(0, 4), mem = SettingImpact.Range(0, 3), therm = SettingImpact.Range(0, 3)
        )
        registerDropdown(
            registry, refs, "DistantView.distanceTierReturnFormat", "tessellate:distance_tier_return_format", "Distance Tier Return Format",
            CAT_QUALITY_DISTANT_VIEW_ADVANCED, 13, defaults.distanceTierReturnFormat,
            listOf(
                SelectorOption("value", "Value"),
                SelectorOption("enum", "Enum")
            ),
            getter = { engine.currentSettings.distanceTierReturnFormat },
            setter = { v ->
                val clean = v.trim().lowercase().let { if (it in GameSettings.VALID_DISTANCE_TIER_FORMATS) it else "value" }
                engine.updateAndPersistSettings { it.copy(distanceTierReturnFormat = clean) }
            },
            perf = SettingImpact.Range(0, 0), mem = SettingImpact.Range(0, 0), therm = SettingImpact.Range(0, 0)
        )

        // --- Smooth Lighting Profiles & Bounded Custom Knobs (TDD-035.7b §2) ---
        registerToggle(
            registry, refs, "Quality.smoothLighting", "tessellate:smooth_lighting", "Enable Smooth Lighting",
            CAT_QUALITY_SMOOTH_LIGHTING, 1, defaults.smoothLightingEnabled,
            getter = { engine.currentSettings.smoothLightingEnabled },
            setter = { v -> engine.updateAndPersistSettings { it.copy(smoothLightingEnabled = v) } },
            perf = SettingImpact.Range(0, 3), mem = SettingImpact.Range(0, 0), therm = SettingImpact.Range(0, 2)
        )
        registerDropdown(
            registry, refs, "Quality.smoothLightingProfile", "tessellate:smooth_lighting_profile", "Smooth Lighting Profile",
            CAT_QUALITY_SMOOTH_LIGHTING, 2, defaults.smoothLightingProfile,
            SmoothLightingProfile.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
            getter = { engine.currentSettings.smoothLightingProfile },
            setter = { raw ->
                val profile = SmoothLightingProfile.fromWire(raw)
                engine.updateAndPersistSettings { cur ->
                    if (profile == SmoothLightingProfile.CUSTOM) {
                        cur.copy(smoothLightingProfile = SmoothLightingProfile.CUSTOM.wireValue)
                    } else {
                        val preset = SmoothLightingConfig.forProfile(
                            enabled = cur.smoothLightingEnabled,
                            profile = profile
                        )
                        cur.copy(
                            smoothLightingProfile = profile.wireValue,
                            smoothLightingInterpolation = preset.interpolation,
                            smoothLightingBlockShapeEval = preset.blockShapeEvaluation.wireValue,
                            smoothLightingBitwiseOpt = preset.bitwiseOptimization,
                            smoothLightingBitwiseSimd = preset.bitwiseSimd && cur.enableSimd
                        )
                    }
                }
            },
            perf = SettingImpact.Range(1, 6), mem = SettingImpact.Range(0, 1), therm = SettingImpact.Range(1, 5)
        )
        fun updateSmoothKnob(
            interp: Boolean? = null,
            shapeEval: BlockShapeEvalMode? = null,
            bitwiseOpt: Boolean? = null,
            bitwiseSimd: Boolean? = null
        ) {
            engine.updateAndPersistSettings { cur ->
                val nextInterp = interp ?: cur.smoothLightingInterpolation
                val nextShape = shapeEval ?: BlockShapeEvalMode.fromWire(cur.smoothLightingBlockShapeEval)
                val nextBitwise = bitwiseOpt ?: cur.smoothLightingBitwiseOpt
                val nextSimd = bitwiseSimd ?: cur.smoothLightingBitwiseSimd
                // TDD-035.7b §2.1: changing any Custom knob flips the profile instantly to Custom
                cur.copy(
                    smoothLightingProfile = SmoothLightingProfile.CUSTOM.wireValue,
                    smoothLightingInterpolation = nextInterp,
                    smoothLightingBlockShapeEval = nextShape.wireValue,
                    smoothLightingBitwiseOpt = nextBitwise,
                    smoothLightingBitwiseSimd = nextSimd
                )
            }
        }
        registerToggle(
            registry, refs, "Quality.smoothLightingInterpolation", "tessellate:smooth_lighting_interpolation", "Interpolation",
            CAT_QUALITY_SMOOTH_LIGHTING, 3, defaults.smoothLightingInterpolation,
            getter = { engine.currentSettings.smoothLightingInterpolation },
            setter = { v -> updateSmoothKnob(interp = v) },
            perf = SettingImpact.Range(1, 4), mem = SettingImpact.Range(0, 0), therm = SettingImpact.Range(1, 3)
        )
        registerDropdown(
            registry, refs, "Quality.smoothLightingBlockShapeEval", "tessellate:smooth_lighting_block_shape_eval", "Block Shape Evaluation",
            CAT_QUALITY_SMOOTH_LIGHTING, 4, defaults.smoothLightingBlockShapeEval,
            BlockShapeEvalMode.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
            getter = { engine.currentSettings.smoothLightingBlockShapeEval },
            setter = { raw -> updateSmoothKnob(shapeEval = BlockShapeEvalMode.fromWire(raw)) },
            perf = SettingImpact.Range(0, 5), mem = SettingImpact.Range(0, 1), therm = SettingImpact.Range(0, 4)
        )
        registerToggle(
            registry, refs, "Quality.smoothLightingBitwiseOpt", "tessellate:smooth_lighting_bitwise_opt", "Bitwise Optimization",
            CAT_QUALITY_SMOOTH_LIGHTING, 5, defaults.smoothLightingBitwiseOpt,
            getter = { engine.currentSettings.smoothLightingBitwiseOpt },
            setter = { v -> updateSmoothKnob(bitwiseOpt = v) },
            perf = SettingImpact.Range(0, 3), mem = SettingImpact.Range(0, 0), therm = SettingImpact.Range(0, 2)
        )
        registerToggle(
            registry, refs, "Quality.smoothLightingBitwiseSimd", SMOOTH_LIGHTING_BITWISE_SIMD_ID, "Bitwise SIMD",
            CAT_QUALITY_SMOOTH_LIGHTING, 6, defaults.smoothLightingBitwiseSimd,
            getter = { engine.currentSettings.smoothLightingBitwiseSimd },
            setter = { v ->
                if (engine.currentSettings.enableSimd) {
                    updateSmoothKnob(bitwiseSimd = v)
                }
            },
            perf = SettingImpact.Range(0, 3), mem = SettingImpact.Range(0, 1), therm = SettingImpact.Range(0, 2)
        )

        // --- Mipmap / Moire Fix & Texture Filter Settings (TDD-035.7b §3) ---
        registerDropdown(
            registry, refs, "Quality.minificationFilter", "tessellate:minification_filter", "Minification Filter",
            CAT_QUALITY_TEXTURE_FILTERING, 1, defaults.minificationFilter,
            MinificationFilterMode.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
            getter = { engine.currentSettings.minificationFilter },
            setter = { raw ->
                engine.updateAndPersistSettings { it.copy(minificationFilter = MinificationFilterMode.fromWire(raw).wireValue) }
            },
            perf = SettingImpact.Range(1, 5), mem = SettingImpact.Range(0, 1), therm = SettingImpact.Range(1, 4)
        )
        registerDropdown(
            registry, refs, "Quality.magnificationFilter", "tessellate:magnification_filter", "Magnification Filter",
            CAT_QUALITY_TEXTURE_FILTERING, 2, defaults.magnificationFilter,
            MagnificationFilterMode.entries.map { SelectorOption(it.wireValue, it.displayLabel) },
            getter = { engine.currentSettings.magnificationFilter },
            setter = { raw ->
                engine.updateAndPersistSettings { it.copy(magnificationFilter = MagnificationFilterMode.fromWire(raw).wireValue) }
            },
            perf = SettingImpact.Range(0, 2), mem = SettingImpact.Range(0, 0), therm = SettingImpact.Range(0, 1)
        )
        registerDropdown(
            registry, refs, "Quality.anisotropicLevel", ANISOTROPIC_LEVEL_ID, "Anisotropic Level",
            CAT_QUALITY_TEXTURE_FILTERING, 3, defaults.anisotropicLevel.toString(),
            GameSettings.VALID_ANISOTROPIC_LEVELS.map { SelectorOption(it.toString(), "${it}x") },
            getter = { engine.currentSettings.anisotropicLevel.toString() },
            setter = { raw ->
                val parsed = raw.trim().toIntOrNull()
                if (parsed != null && parsed >= 1) {
                    // NO clamp on the setting itself; deferred apply happens ONLY on leaving Settings
                    engine.updateAndPersistSettings { it.copy(anisotropicLevel = parsed) }
                }
            },
            perf = SettingImpact.Range(1, 6), mem = SettingImpact.Range(0, 1), therm = SettingImpact.Range(1, 5)
        )
        refs.registerProperty(
            id = "Quality.lodBias",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.lodBias.toDouble() },
            setter = { raw ->
                val v = (raw as? Number)?.toFloat()?.let {
                    if (it.isFinite()) it.coerceIn(GameSettings.MIN_LOD_BIAS, GameSettings.MAX_LOD_BIAS) else defaults.lodBias
                } ?: defaults.lodBias
                engine.updateAndPersistSettings { it.copy(lodBias = v) }
            }
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:lod_bias",
                label = "LOD Bias",
                description = placeholder,
                controlType = SettingControlType.SLIDER,
                referenceId = "Quality.lodBias",
                defaultValue = defaults.lodBias.toDouble(),
                categoryId = CAT_QUALITY_TEXTURE_FILTERING,
                screen = SettingScreenTarget.SETTINGS,
                order = 4,
                min = GameSettings.MIN_LOD_BIAS.toDouble(),
                max = GameSettings.MAX_LOD_BIAS.toDouble(),
                step = 0.25,
                valueFormatter = { v -> String.format("%.2f", (v as? Number)?.toDouble() ?: 0.0) },
                performanceImpact = SettingImpact.Range(0, 3),
                memoryImpact = SettingImpact.Range(0, 0),
                thermalImpact = SettingImpact.Range(0, 2)
            )
        )
        refs.registerProperty(
            id = "Quality.mipCap",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.mipCap.toDouble() },
            setter = { raw ->
                val v = (raw as? Number)?.toDouble()?.roundToInt()?.coerceIn(GameSettings.MIP_CAP_RANGE) ?: defaults.mipCap
                engine.updateAndPersistSettings { it.copy(mipCap = v) }
            }
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:mip_cap",
                label = "Mip Cap",
                description = placeholder,
                controlType = SettingControlType.SLIDER,
                referenceId = "Quality.mipCap",
                defaultValue = defaults.mipCap.toDouble(),
                categoryId = CAT_QUALITY_TEXTURE_FILTERING,
                screen = SettingScreenTarget.SETTINGS,
                order = 5,
                min = GameSettings.MIP_CAP_RANGE.first.toDouble(),
                max = GameSettings.MIP_CAP_RANGE.last.toDouble(),
                step = 1.0,
                valueFormatter = { v -> "L${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.mipCap}" },
                performanceImpact = SettingImpact.Range(0, 2),
                memoryImpact = SettingImpact.Range(0, 1),
                thermalImpact = SettingImpact.Range(0, 2)
            )
        )

        // --- Other Quality ---
        registerToggle(
            registry, refs, "Quality.ambientOcclusion", "tessellate:ambient_occlusion", "Ambient Occlusion",
            CAT_QUALITY_OTHER, 1, defaults.ambientOcclusionEnabled,
            getter = { engine.currentSettings.ambientOcclusionEnabled },
            setter = { v -> engine.updateAndPersistSettings { it.copy(ambientOcclusionEnabled = v) } },
            perf = SettingImpact.Range(0, 5), mem = SettingImpact.Range(0, 1), therm = SettingImpact.Range(0, 4)
        )
        registerDropdown(
            registry, refs, "Quality.particleQuality", "tessellate:particle_quality", "Particle Quality",
            CAT_QUALITY_OTHER, 2, defaults.particleQuality,
            listOf(
                SelectorOption("low", "Low"),
                SelectorOption("medium", "Medium"),
                SelectorOption("high", "High")
            ),
            getter = { engine.currentSettings.particleQuality },
            setter = { v -> engine.updateAndPersistSettings { it.copy(particleQuality = v) } },
            perf = SettingImpact.Range(0, 5), mem = SettingImpact.Range(0, 3), therm = SettingImpact.Range(0, 4)
        )

        // --- Hidden LOD Rot toggle (Experiments AND Debug both enabled ONLY; real description "causes myopia") ---
        refs.registerProperty(
            id = "DistantView.lodRotEnabled",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.lodRotEnabled },
            setter = { raw ->
                val v = (raw as? Boolean) ?: false
                engine.updateAndPersistSettings { it.copy(lodRotEnabled = v) }
            }
        )
        registry.registerSetting(
            SettingDefinition(
                id = LOD_ROT_SETTING_ID,
                label = "LOD Rot",
                description = LOD_ROT_DESCRIPTION,
                controlType = SettingControlType.TOGGLE,
                referenceId = "DistantView.lodRotEnabled",
                defaultValue = false,
                categoryId = CAT_QUALITY_LOD_ROT,
                screen = SettingScreenTarget.SETTINGS,
                order = 1,
                visibleWhen = {
                    val s = engine.currentSettings
                    s.enableExperiments && (s.showDebugTab || s.enableDebugOptions)
                },
                performanceImpact = SettingImpact.Range(0, 2),
                memoryImpact = SettingImpact.Range(0, 2),
                thermalImpact = SettingImpact.Range(0, 2)
            )
        )

        syncDistantViewSectionStrike(engine)
        syncBitwiseSimdStrike(engine)
    }

    /**
     * Strikes Distant View Section 2 (advanced) when the master `Enable Distant View` toggle is OFF.
     */
    fun syncDistantViewSectionStrike(engine: TessellateEngine) {
        @Suppress("SENSELESS_COMPARISON")
        val ui = engine.uiRenderer ?: return
        val strikeMgr = ui.settingsScreen.settingsUiController.strikeThroughManager
        if (engine.currentSettings.distantViewEnabled) {
            strikeMgr.removeStrike(
                stableIdentity = STRIKE_ID_DV_ADV,
                targetType = StrikeTargetType.SECTION,
                targetId = CAT_QUALITY_DISTANT_VIEW_ADVANCED
            )
        } else {
            strikeMgr.applyStrike(
                actorModId = STRIKE_OWNER_ENGINE,
                stableIdentity = STRIKE_ID_DV_ADV,
                targetType = StrikeTargetType.SECTION,
                targetId = CAT_QUALITY_DISTANT_VIEW_ADVANCED,
                targetOwnerModId = null,
                reason = "Enable Distant View to configure advanced LOD options.",
                hasCapability = { true }
            )
        }
    }

    /**
     * TDD-035.7b §2.1: Strikes `Bitwise SIMD` (visible, locked) unless `Enable SIMD` (035d) is ON.
     */
    fun syncBitwiseSimdStrike(engine: TessellateEngine) {
        @Suppress("SENSELESS_COMPARISON")
        val ui = engine.uiRenderer ?: return
        val strikeMgr = ui.settingsScreen.settingsUiController.strikeThroughManager
        if (engine.currentSettings.enableSimd) {
            strikeMgr.removeStrike(
                stableIdentity = STRIKE_ID_BITWISE_SIMD,
                targetType = StrikeTargetType.SETTING,
                targetId = SMOOTH_LIGHTING_BITWISE_SIMD_ID
            )
        } else {
            strikeMgr.applyStrike(
                actorModId = STRIKE_OWNER_ENGINE,
                stableIdentity = STRIKE_ID_BITWISE_SIMD,
                targetType = StrikeTargetType.SETTING,
                targetId = SMOOTH_LIGHTING_BITWISE_SIMD_ID,
                targetOwnerModId = null,
                reason = "Enable SIMD in Experiments to unlock NEON bitwise smooth lighting.",
                hasCapability = { true }
            )
        }
    }

    private fun emitDistanceClampToast(engine: TessellateEngine, message: String) {
        engine.slidingToastManager.enqueue(
            title = "Distant View",
            body = message,
            kind = ToastKind.WARNING,
            ownerModId = "tessellate"
        )
    }

    private fun registerToggle(
        registry: SettingsRegistry,
        refs: SettingReferenceRegistry,
        refId: String,
        settingId: String,
        label: String,
        categoryId: String,
        order: Int,
        defaultVal: Boolean,
        getter: () -> Boolean,
        setter: (Boolean) -> Unit,
        perf: SettingImpact,
        mem: SettingImpact,
        therm: SettingImpact
    ) {
        refs.registerProperty(
            id = refId,
            valueType = ReferenceValueType.BOOLEAN,
            getter = getter,
            setter = { raw -> setter((raw as? Boolean) ?: defaultVal) }
        )
        registry.registerSetting(
            SettingDefinition(
                id = settingId,
                label = label,
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.TOGGLE,
                referenceId = refId,
                defaultValue = defaultVal,
                categoryId = categoryId,
                screen = SettingScreenTarget.SETTINGS,
                order = order,
                performanceImpact = perf,
                memoryImpact = mem,
                thermalImpact = therm
            )
        )
    }

    private fun registerDropdown(
        registry: SettingsRegistry,
        refs: SettingReferenceRegistry,
        refId: String,
        settingId: String,
        label: String,
        categoryId: String,
        order: Int,
        defaultVal: String,
        options: List<SelectorOption>,
        getter: () -> String,
        setter: (String) -> Unit,
        perf: SettingImpact,
        mem: SettingImpact,
        therm: SettingImpact
    ) {
        refs.registerProperty(
            id = refId,
            valueType = ReferenceValueType.STRING,
            getter = getter,
            setter = { raw -> setter(raw?.toString() ?: defaultVal) }
        )
        registry.registerSetting(
            SettingDefinition(
                id = settingId,
                label = label,
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.DROPDOWN,
                referenceId = refId,
                defaultValue = defaultVal,
                categoryId = categoryId,
                screen = SettingScreenTarget.SETTINGS,
                order = order,
                options = options,
                performanceImpact = perf,
                memoryImpact = mem,
                thermalImpact = therm
            )
        )
    }
}
