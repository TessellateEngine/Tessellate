package com.nitrous.tessellate.settings

import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.item.ItemRegistry
import com.nitrous.tessellate.logging.TessellateLogcatReader
import kotlin.math.roundToInt

/**
 * Registers all built-in Vanilla Settings, Debug Options, and their strongly typed References
 * (Properties, Actions, Commands) into [SettingsRegistry].
 */
object VanillaSettingsRegistrar {

    const val CAT_VIDEO = "video"
    const val CAT_CONTROLS = "controls"
    const val CAT_GENERAL = "general"
    const val CAT_DEBUG_RENDERING = "debug_rendering"
    const val CAT_PLAYER_CHEATS = "player_cheats"
    const val CAT_DEBUG_ACTIONS = "debug_actions"
    const val CAT_DEBUG_LOGGING = "debug_logging"

    fun registerAll(engine: TessellateEngine, registry: SettingsRegistry) {
        val refs = registry.references

        // 1. Register Categories
        registry.registerCategory(SettingCategory(CAT_VIDEO, "Video", screen = SettingScreenTarget.SETTINGS, order = 10))
        registry.registerCategory(SettingCategory(CAT_CONTROLS, "Controls", screen = SettingScreenTarget.SETTINGS, order = 20))
        registry.registerCategory(SettingCategory(CAT_GENERAL, "General", screen = SettingScreenTarget.SETTINGS, order = 30))

        registry.registerCategory(SettingCategory(CAT_DEBUG_RENDERING, "Debug Rendering", screen = SettingScreenTarget.DEBUG_OPTIONS, order = 10))
        registry.registerCategory(SettingCategory(CAT_PLAYER_CHEATS, "Player Cheats", screen = SettingScreenTarget.DEBUG_OPTIONS, order = 20))
        registry.registerCategory(SettingCategory(CAT_DEBUG_ACTIONS, "Debug Actions", screen = SettingScreenTarget.DEBUG_OPTIONS, order = 30))
        registry.registerCategory(SettingCategory(CAT_DEBUG_LOGGING, "Logging", screen = SettingScreenTarget.DEBUG_OPTIONS, order = 40))

        // 2. Register Explicit Non-Reflection References
        refs.registerProperty(
            id = "Camera3D.fov",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.fov.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toFloat().coerceIn(30f, 110f).roundToInt().toFloat()
                engine.updateAndPersistSettings { it.copy(fov = v) }
            }
        )

        refs.registerProperty(
            id = "World.renderDistance",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.renderDistance.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toDouble().roundToInt().coerceIn(1, 16)
                engine.updateAndPersistSettings { it.copy(renderDistance = v) }
            }
        )

        refs.registerProperty(
            id = "Renderer.maxFps",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.maxFps.toDouble() },
            setter = { raw ->
                val parsed = when (raw) {
                    is Number -> raw.toInt()
                    is String -> raw.toIntOrNull() ?: 60
                    else -> 60
                }
                val v = if (parsed in GameSettings.VALID_MAX_FPS) parsed else 60
                engine.updateAndPersistSettings { it.copy(maxFps = v) }
            }
        )

        refs.registerProperty(
            id = "Camera3D.viewBobbing",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.viewBobbing },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(viewBobbing = v) }
            }
        )

        refs.registerProperty(
            id = "TexturePipeline.mipmapping",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.mipmapping },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(mipmapping = v) }
            }
        )

        refs.registerProperty(
            id = "TexturePipeline.anisotropicFiltering",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.anisotropicFiltering },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(anisotropicFiltering = v) }
            }
        )

        refs.registerProperty(
            id = "Ui.scale",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.uiScale.toDouble() },
            setter = { raw ->
                val v = ((raw as Number).toDouble().coerceIn(0.75, 1.25) * 20.0).roundToInt() / 20.0f
                engine.updateAndPersistSettings { it.copy(uiScale = v) }
            }
        )

        refs.registerProperty(
            id = "TouchInputController.sensitivity",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.sensitivity.toDouble() },
            setter = { raw ->
                val rounded = (((raw as Number).toDouble() * 100.0).roundToInt() / 100.0f).coerceIn(0.05f, 2.0f)
                engine.updateAndPersistSettings { it.copy(sensitivity = rounded) }
            }
        )

        refs.registerProperty(
            id = "TouchInputController.invertYAxis",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.invertYAxis },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(invertYAxis = v) }
            }
        )

        refs.registerProperty(
            id = "Player.autoJump",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.autoJump },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(autoJump = v) }
            }
        )

        refs.registerProperty(
            id = "Hud.showCoordinates",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.showCoordinates },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(showCoordinates = v) }
            }
        )

        refs.registerAction(id = "System.openAppFolder") {
            engine.openAppFolder()
        }

        refs.registerAction(id = "System.clearCache") {
            val res = engine.clearCache()
            ReferenceActionResult(
                true,
                "Cleared ${res.deletedFiles} cached files (${res.freedBytes} B) & queued GPU flush"
            )
        }

        refs.registerAction(id = "Settings.resetDefaults") {
            engine.resetAllSettingsToDefaults()
            ReferenceActionResult(true, "Settings reset to defaults")
        }

        refs.registerProperty(
            id = "App.enableDebugOptions",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.enableDebugOptions },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(enableDebugOptions = v) }
            }
        )

        refs.registerAction(id = "App.openDebugOptions") {
            if (!engine.currentSettings.enableDebugOptions) {
                ReferenceActionResult(false, "Debug Options are disabled")
            } else {
                engine.setAppState(AppState.DEBUG_OPTIONS)
                ReferenceActionResult(true, "Opened Debug Options")
            }
        }

        // Debug Options References
        refs.registerProperty(
            id = "Hud.showDebug",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.showDebugHud },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(showDebugHud = v) }
            }
        )

        refs.registerProperty(
            id = "WorldRenderer.showHitboxes",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.showHitboxes },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(showHitboxes = v) }
            }
        )

        refs.registerProperty(
            id = "Hud.showRamUsage",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.showRamUsage },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(showRamUsage = v) }
            }
        )

        refs.registerProperty(
            id = "Profiler.nanoTime",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.enableNanoTimeProfiler },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(enableNanoTimeProfiler = v) }
            }
        )

        refs.registerProperty(
            id = "Renderer.useNativeMemoryPooling",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.useNativeMemoryPooling },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(useNativeMemoryPooling = v) }
            }
        )

        refs.registerProperty(
            id = "Renderer.parallelChunkMeshing",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.parallelChunkMeshing },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(parallelChunkMeshing = v) }
            }
        )

        refs.registerProperty(
            id = "World.asyncMeshPrebuild",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.asyncMeshPrebuild },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(asyncMeshPrebuild = v) }
            }
        )

        refs.registerProperty(
            id = "Logcat.bufferSize",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.logcatBufferSize.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toDouble().roundToInt().coerceIn(
                    TessellateLogcatReader.MIN_BUFFER_SIZE,
                    TessellateLogcatReader.MAX_BUFFER_SIZE
                )
                engine.updateAndPersistSettings { it.copy(logcatBufferSize = v) }
            }
        )

        refs.registerProperty(
            id = "Logcat.verboseLogging",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.enableVerboseLogging },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(enableVerboseLogging = v) }
            }
        )

        refs.registerCommand(
            id = "Command.fly",
            commandLine = "/fly",
            stateType = ReferenceValueType.BOOLEAN,
            stateGetter = { engine.worldScene.player.isFlying },
            stateSetter = { desired ->
                val target = desired as? Boolean ?: false
                if (engine.worldScene.player.isFlying != target) {
                    engine.executeCommand("/fly")
                }
            },
            commandExecutor = { cmd -> engine.executeCommand(cmd) }
        )

        refs.registerCommand(
            id = "Command.instamine",
            commandLine = "/instamine",
            stateType = ReferenceValueType.BOOLEAN,
            stateGetter = { engine.worldScene.player.isInstaMine },
            stateSetter = { desired ->
                val target = desired as? Boolean ?: false
                if (engine.worldScene.player.isInstaMine != target) {
                    engine.executeCommand("/instamine")
                }
            },
            commandExecutor = { cmd -> engine.executeCommand(cmd) }
        )

        refs.registerAction(id = "Debug.give64Dirt") {
            val dirtId = ItemRegistry.DIRT.identifier.toCanonicalString()
            val leftover = engine.worldScene.player.inventory.addItem(dirtId, 64)
            engine.worldScene.syncSelectedItemFromInventory()
            engine.uiRenderer.invalidateHud()
            val added = 64 - leftover
            if (leftover == 0) {
                ReferenceActionResult(true, "Added 64 Dirt to inventory")
            } else if (added > 0) {
                ReferenceActionResult(true, "Added $added Dirt ($leftover did not fit)")
            } else {
                ReferenceActionResult(false, "Inventory is full")
            }
        }

        refs.registerAction(id = "Debug.vaporizeChunk") {
            val removedPos = engine.worldScene.vaporizeTargetedChunk(engine.camera)
            if (removedPos != null) {
                engine.uiRenderer.invalidateHud()
                ReferenceActionResult(true, "Vaporized chunk (${removedPos.x}, ${removedPos.y}, ${removedPos.z})")
            } else {
                ReferenceActionResult(false, "No targeted chunk available")
            }
        }

        refs.registerAction(id = "Renderer.flushGPU") {
            engine.worldScene.worldRenderer.requestSafeGpuFlush()
            ReferenceActionResult(true, "Requested safe GPU resource cleanup")
        }

        refs.registerAction(id = "Debug.shareMemoryProfile") {
            engine.shareMemoryProfile()
        }

        refs.registerAction(id = "Debug.capturePanorama1080") {
            engine.requestPanoramaCapture(com.nitrous.tessellate.graphics.PanoramaCapture.RES_1080)
        }

        refs.registerAction(id = "Debug.capturePanorama2048") {
            engine.requestPanoramaCapture(com.nitrous.tessellate.graphics.PanoramaCapture.RES_2048)
        }

        refs.registerAction(id = "Debug.runAudioBenchmark") {
            try {
                engine.requestAudioBenchmarkRecalibration()
                ReferenceActionResult(true, "Audio benchmark consent prompt opened")
            } catch (e: IllegalStateException) {
                ReferenceActionResult(false, e.message ?: "Exit the world before running audio benchmark")
            }
        }

        refs.registerProperty(
            id = "Hud.frequencyHz",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.hudFrequencyHz.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toDouble().roundToInt().let { cand ->
                    if (cand in GameSettings.VALID_HUD_FREQUENCY_HZ) cand else 20
                }
                engine.updateAndPersistSettings { it.copy(hudFrequencyHz = v) }
            }
        )

        refs.registerProperty(
            id = "Renderer.occlusionDepthPrePass",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.occlusionDepthPrePass },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(occlusionDepthPrePass = v) }
            }
        )

        refs.registerAction(id = "Debug.resetFastBootCatalog") {
            val ok = engine.resetFastBootCatalog()
            ReferenceActionResult(
                ok,
                if (ok) "FastBoot catalog cleared; will re-benchmark next launch" else "Failed clearing FastBoot catalog"
            )
        }

        // 3. Register Vanilla Settings Definitions (ONLY existing engine functionality)
        val defaults = GameSettings()

        // --- Video ---
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:fov",
                label = "Field of View",
                description = "Camera horizontal/vertical field of view in degrees",
                controlType = SettingControlType.SLIDER,
                referenceId = "Camera3D.fov",
                defaultValue = defaults.fov.toDouble(),
                categoryId = CAT_VIDEO,
                min = 30.0,
                max = 110.0,
                step = 5.0,
                screen = SettingScreenTarget.SETTINGS,
                order = 10,
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: 60}" }
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:render_distance",
                label = "Render Distance",
                description = "Radius of streamed voxel chunks",
                controlType = SettingControlType.SLIDER,
                referenceId = "World.renderDistance",
                defaultValue = defaults.renderDistance.toDouble(),
                categoryId = CAT_VIDEO,
                min = 1.0,
                max = 16.0,
                step = 1.0,
                screen = SettingScreenTarget.SETTINGS,
                order = 20,
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: 4} ch" }
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:max_fps",
                label = "Max FPS",
                description = "Frame rate cap (Unlimited = uncapped)",
                controlType = SettingControlType.SELECTOR,
                referenceId = "Renderer.maxFps",
                defaultValue = defaults.maxFps.toString(),
                categoryId = CAT_VIDEO,
                options = listOf(
                    SelectorOption("30", "30 FPS"),
                    SelectorOption("60", "60 FPS"),
                    SelectorOption("120", "120 FPS"),
                    SelectorOption("0", "Unlimited")
                ),
                screen = SettingScreenTarget.SETTINGS,
                order = 30
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:view_bobbing",
                label = "View Bobbing",
                description = "Subtle walking camera bob while grounded",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Camera3D.viewBobbing",
                defaultValue = defaults.viewBobbing,
                categoryId = CAT_VIDEO,
                screen = SettingScreenTarget.SETTINGS,
                order = 40
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:ui_scale",
                label = "UI Scale",
                description = "HUD and touch control scaling multiplier",
                controlType = SettingControlType.SLIDER,
                referenceId = "Ui.scale",
                defaultValue = defaults.uiScale.toDouble(),
                categoryId = CAT_VIDEO,
                min = 0.75,
                max = 1.25,
                step = 0.05,
                screen = SettingScreenTarget.SETTINGS,
                order = 50,
                valueFormatter = { v -> "${(((v as? Number)?.toDouble() ?: 1.0) * 100.0).roundToInt()}%" }
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:mipmapping",
                label = "Mipmapping",
                description = "Trilinear mipmap filtering to eliminate distant texture shimmer",
                controlType = SettingControlType.TOGGLE,
                referenceId = "TexturePipeline.mipmapping",
                defaultValue = defaults.mipmapping,
                categoryId = CAT_VIDEO,
                screen = SettingScreenTarget.SETTINGS,
                order = 60
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:anisotropic_filtering",
                label = "Anisotropic Filtering",
                description = "Reduces texture distortion on blocks viewed at shallow angles",
                controlType = SettingControlType.TOGGLE,
                referenceId = "TexturePipeline.anisotropicFiltering",
                defaultValue = defaults.anisotropicFiltering,
                categoryId = CAT_VIDEO,
                screen = SettingScreenTarget.SETTINGS,
                order = 70
            )
        )

        // --- Controls ---
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:sensitivity",
                label = "Sensitivity",
                description = "Touch look rotation speed",
                controlType = SettingControlType.SLIDER,
                referenceId = "TouchInputController.sensitivity",
                defaultValue = defaults.sensitivity.toDouble(),
                categoryId = CAT_CONTROLS,
                min = 0.05,
                max = 2.0,
                step = 0.05,
                screen = SettingScreenTarget.SETTINGS,
                order = 10,
                valueFormatter = { v -> "%.2f".format((v as? Number)?.toDouble() ?: 0.22) }
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:invert_y",
                label = "Invert Y-Axis",
                description = "Inverts vertical touch camera pitch",
                controlType = SettingControlType.TOGGLE,
                referenceId = "TouchInputController.invertYAxis",
                defaultValue = defaults.invertYAxis,
                categoryId = CAT_CONTROLS,
                screen = SettingScreenTarget.SETTINGS,
                order = 20
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:auto_jump",
                label = "Auto Jump",
                description = "Automatically step-jump onto 1-block ledges",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Player.autoJump",
                defaultValue = defaults.autoJump,
                categoryId = CAT_CONTROLS,
                screen = SettingScreenTarget.SETTINGS,
                order = 30
            )
        )

        // --- General ---
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:show_coordinates",
                label = "Show Coordinates",
                description = "Displays XYZ coordinates in the HUD",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Hud.showCoordinates",
                defaultValue = defaults.showCoordinates,
                categoryId = CAT_GENERAL,
                screen = SettingScreenTarget.SETTINGS,
                order = 10
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:open_app_folder",
                label = "Open App Folder",
                description = "Opens Android/data/com.nitrous.tessellate/files/",
                controlType = SettingControlType.BUTTON,
                referenceId = "System.openAppFolder",
                categoryId = CAT_GENERAL,
                persist = false,
                screen = SettingScreenTarget.SETTINGS,
                order = 20
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:clear_cache",
                label = "Clear Cache",
                description = "Clears temporary cached meshes/textures safely",
                controlType = SettingControlType.BUTTON,
                referenceId = "System.clearCache",
                categoryId = CAT_GENERAL,
                persist = false,
                screen = SettingScreenTarget.SETTINGS,
                order = 30
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:reset_settings",
                label = "Reset Settings",
                description = "Restores all vanilla settings to defaults",
                controlType = SettingControlType.BUTTON,
                referenceId = "Settings.resetDefaults",
                categoryId = CAT_GENERAL,
                persist = false,
                screen = SettingScreenTarget.SETTINGS,
                order = 40
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:enable_debug_options",
                label = "Enable Debug Options",
                description = "Reveals Debug Options in General Settings",
                controlType = SettingControlType.TOGGLE,
                referenceId = "App.enableDebugOptions",
                defaultValue = defaults.enableDebugOptions,
                categoryId = CAT_GENERAL,
                screen = SettingScreenTarget.SETTINGS,
                order = 50
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:open_debug_options",
                label = "Debug Options",
                description = "Opens advanced rendering and cheat tools",
                controlType = SettingControlType.BUTTON,
                referenceId = "App.openDebugOptions",
                categoryId = CAT_GENERAL,
                persist = false,
                screen = SettingScreenTarget.SETTINGS,
                order = 60,
                visibleWhen = { engine.currentSettings.enableDebugOptions }
            )
        )

        // --- Debug Options: Debug Rendering ---
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_hud",
                label = "Show Debug HUD",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Hud.showDebug",
                defaultValue = defaults.showDebugHud,
                categoryId = CAT_DEBUG_RENDERING,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 10
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_hitboxes",
                label = "Show Hitboxes",
                controlType = SettingControlType.TOGGLE,
                referenceId = "WorldRenderer.showHitboxes",
                defaultValue = defaults.showHitboxes,
                categoryId = CAT_DEBUG_RENDERING,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 20
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_ram_usage",
                label = "Show RAM Usage",
                description = "Displays live heap memory telemetry on HUD",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Hud.showRamUsage",
                defaultValue = defaults.showRamUsage,
                categoryId = CAT_DEBUG_RENDERING,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 25
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_nanotime",
                label = "NanoTime Profiler",
                description = "Shows live nanoTime stage timings in HUD & Logcat",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Profiler.nanoTime",
                defaultValue = defaults.enableNanoTimeProfiler,
                categoryId = CAT_DEBUG_RENDERING,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 30
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_native_memory_pooling",
                label = "Use Native Memory Pooling",
                description = "50 DirectByteBuffers with continuous 1/tick Flood GC",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Renderer.useNativeMemoryPooling",
                defaultValue = defaults.useNativeMemoryPooling,
                categoryId = CAT_DEBUG_RENDERING,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 40
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_parallel_meshing",
                label = "Parallel Chunk Meshing",
                description = "Experimental worker-thread chunk meshing",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Renderer.parallelChunkMeshing",
                defaultValue = defaults.parallelChunkMeshing,
                categoryId = CAT_DEBUG_RENDERING,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 45
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_async_mesh_prebuild",
                label = "Async Mesh Prebuilding",
                description = "Experimental off-thread chunk mesh prebuild",
                controlType = SettingControlType.TOGGLE,
                referenceId = "World.asyncMeshPrebuild",
                defaultValue = defaults.asyncMeshPrebuild,
                categoryId = CAT_DEBUG_RENDERING,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 46
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_occlusion_depth_pre_pass",
                label = "Occlusion Depth Pre-Pass",
                description = "Testing toggle: off uses hierarchy-from-existing-depth (default)",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Renderer.occlusionDepthPrePass",
                defaultValue = defaults.occlusionDepthPrePass,
                categoryId = CAT_DEBUG_RENDERING,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 47
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:hud_frequency_hz",
                label = "HUD Update Rate",
                description = "Decoupled HUD frequency independent of world FPS",
                controlType = SettingControlType.SELECTOR,
                referenceId = "Hud.frequencyHz",
                defaultValue = defaults.hudFrequencyHz.toString(),
                categoryId = CAT_DEBUG_RENDERING,
                options = listOf(
                    SelectorOption("10", "10 Hz"),
                    SelectorOption("15", "15 Hz"),
                    SelectorOption("20", "20 Hz"),
                    SelectorOption("30", "30 Hz"),
                    SelectorOption("60", "60 Hz")
                ),
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 48
            )
        )

        // --- Debug Options: Player Cheats ---
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_flight",
                label = "Flight",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Command.fly",
                defaultValue = false,
                categoryId = CAT_PLAYER_CHEATS,
                persist = false,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 10
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_instamine",
                label = "Instamine",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Command.instamine",
                defaultValue = false,
                categoryId = CAT_PLAYER_CHEATS,
                persist = false,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 20
            )
        )

        // --- Debug Options: Debug Actions ---
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_give_dirt",
                label = "Give 64 Dirt",
                controlType = SettingControlType.BUTTON,
                referenceId = "Debug.give64Dirt",
                categoryId = CAT_DEBUG_ACTIONS,
                persist = false,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 10
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_vaporize_chunk",
                label = "Vaporize Chunk",
                controlType = SettingControlType.BUTTON,
                referenceId = "Debug.vaporizeChunk",
                categoryId = CAT_DEBUG_ACTIONS,
                requiresConfirmation = true,
                confirmationMessage = "Confirm: Vaporize targeted chunk?",
                persist = false,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 20
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_flush_gpu",
                label = "Flush GPU?",
                controlType = SettingControlType.BUTTON,
                referenceId = "Renderer.flushGPU",
                categoryId = CAT_DEBUG_ACTIONS,
                persist = false,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 30
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_panorama_1080",
                label = "Panorama 1080x1080",
                description = "Captures a 6-face 1080x1080 cubemap panorama ZIP from camera origin",
                controlType = SettingControlType.BUTTON,
                referenceId = "Debug.capturePanorama1080",
                categoryId = CAT_DEBUG_ACTIONS,
                persist = false,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 40
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_panorama_2048",
                label = "Panorama 2048x2048",
                description = "Captures a 6-face 2048x2048 cubemap panorama ZIP from camera origin",
                controlType = SettingControlType.BUTTON,
                referenceId = "Debug.capturePanorama2048",
                categoryId = CAT_DEBUG_ACTIONS,
                persist = false,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 45
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_audio_benchmark",
                label = "Audio Benchmark (Recalibrate)",
                description = "Re-run Nitrous audio calibration (main menu only; requires consent)",
                controlType = SettingControlType.BUTTON,
                referenceId = "Debug.runAudioBenchmark",
                categoryId = CAT_DEBUG_ACTIONS,
                persist = false,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 50
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_reset_fastboot_catalog",
                label = "Reset FastBoot Catalog",
                description = "Clears saved class prefetch catalog; re-benchmarks next launch",
                controlType = SettingControlType.BUTTON,
                referenceId = "Debug.resetFastBootCatalog",
                categoryId = CAT_DEBUG_ACTIONS,
                persist = false,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 55
            )
        )

        // --- Debug Options: Logging ---
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_logcat_buffer_size",
                label = "Logcat Buffer Size",
                description = "Maximum filtered log lines retained in memory for Share Logs",
                controlType = SettingControlType.SLIDER,
                referenceId = "Logcat.bufferSize",
                defaultValue = defaults.logcatBufferSize.toDouble(),
                categoryId = CAT_DEBUG_LOGGING,
                min = TessellateLogcatReader.MIN_BUFFER_SIZE.toDouble(),
                max = TessellateLogcatReader.MAX_BUFFER_SIZE.toDouble(),
                step = 100.0,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 10,
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.logcatBufferSize} lines" }
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_verbose_logging",
                label = "Enable Verbose Logging",
                description = "Captures verbose diagnostic log lines in the logcat ring buffer",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Logcat.verboseLogging",
                defaultValue = defaults.enableVerboseLogging,
                categoryId = CAT_DEBUG_LOGGING,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 20
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_share_memory_profile",
                label = "Share Memory Profile",
                description = "Exports the 5-minute Heap & Native memory ring buffer to CSV",
                controlType = SettingControlType.BUTTON,
                referenceId = "Debug.shareMemoryProfile",
                categoryId = CAT_DEBUG_LOGGING,
                persist = false,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 30
            )
        )

        // --- TDD-034.5: Miscellaneous tab gating & Debug Controls force-enable ---
        val catMisc = "miscellaneous"
        registry.registerCategory(
            SettingCategory(
                id = catMisc,
                label = "Miscellaneous",
                screen = SettingScreenTarget.SETTINGS,
                order = 60,
                tabId = SettingsTabId.MISCELLANEOUS
            )
        )

        refs.registerProperty(
            id = "Settings.showDebugTab",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.showDebugTab },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(showDebugTab = v) }
                engine.uiRenderer.settingsScreen.settingsUiController.setShowDebugTab(v, emitToastNotification = true)
            }
        )

        refs.registerProperty(
            id = "Settings.enableExperiments",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.enableExperiments },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(enableExperiments = v) }
                engine.uiRenderer.settingsScreen.settingsUiController.setEnableExperiments(v, emitToastNotification = true)
            }
        )

        refs.registerProperty(
            id = "Debug.forceKeyboardSection",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.debugForceKeyboardSection },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(debugForceKeyboardSection = v) }
                engine.uiRenderer.settingsScreen.settingsUiController.setDebugForceSections(keyboard = v)
            }
        )

        refs.registerProperty(
            id = "Debug.forceMouseSection",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.debugForceMouseSection },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(debugForceMouseSection = v) }
                engine.uiRenderer.settingsScreen.settingsUiController.setDebugForceSections(mouse = v)
            }
        )

        refs.registerProperty(
            id = "Debug.forceControllerSection",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.debugForceControllerSection },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(debugForceControllerSection = v) }
                engine.uiRenderer.settingsScreen.settingsUiController.setDebugForceSections(controller = v)
            }
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:misc_show_debug_tab",
                label = "Show Debug tab",
                description = "Shows the Debug tab at the end of the settings rail",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Settings.showDebugTab",
                defaultValue = defaults.showDebugTab,
                categoryId = catMisc,
                screen = SettingScreenTarget.SETTINGS,
                order = 10
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:misc_enable_experiments",
                label = "Enable Experiments",
                description = "Unlocks the Experiments tab (unstable features)",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Settings.enableExperiments",
                defaultValue = defaults.enableExperiments,
                categoryId = catMisc,
                screen = SettingScreenTarget.SETTINGS,
                order = 20
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_force_keyboard_section",
                label = "Force Keyboard Section",
                description = "Shows Keyboard Controls section even when no keyboard is detected",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Debug.forceKeyboardSection",
                defaultValue = defaults.debugForceKeyboardSection,
                categoryId = CAT_DEBUG_ACTIONS,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 60
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_force_mouse_section",
                label = "Force Mouse Section",
                description = "Shows Mouse Controls section even when no mouse is detected",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Debug.forceMouseSection",
                defaultValue = defaults.debugForceMouseSection,
                categoryId = CAT_DEBUG_ACTIONS,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 61
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:debug_force_controller_section",
                label = "Force Controller Section",
                description = "Shows Controller Controls section even when no controller is detected",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Debug.forceControllerSection",
                defaultValue = defaults.debugForceControllerSection,
                categoryId = CAT_DEBUG_ACTIONS,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 62
            )
        )
    }
}
