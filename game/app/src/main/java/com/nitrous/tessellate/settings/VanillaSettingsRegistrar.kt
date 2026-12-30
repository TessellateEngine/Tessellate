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
    const val CAT_ACCESSIBILITY = "accessibility"
    const val CAT_CONTROLS = "controls"
    const val CAT_CONTROLS_KEYBOARD = "controls_keyboard"
    const val CAT_CONTROLS_MOUSE = "controls_mouse"
    const val CAT_CONTROLS_CONTROLLER = "controls_controller"
    const val CAT_CULLING = "culling"
    const val CAT_AUDIO = "audio"
    const val CAT_GENERAL = "general"
    const val CAT_EXPERIMENTS = "experiments"
    const val CAT_DEBUG_RENDERING = "debug_rendering"
    const val CAT_PLAYER_CHEATS = "player_cheats"
    const val CAT_DEBUG_ACTIONS = "debug_actions"
    const val CAT_DEBUG_LOGGING = "debug_logging"
    const val CAT_DEBUG_ADVANCED = "debug_advanced"

    fun registerAll(engine: TessellateEngine, registry: SettingsRegistry) {
        val refs = registry.references

        // 1. Register Categories mapped cleanly to the locked 8 SettingsTabId tabs (TDD-034.5 §1.1)
        registry.registerCategory(
            SettingCategory(
                id = CAT_GENERAL,
                label = "General",
                screen = SettingScreenTarget.SETTINGS,
                order = 10,
                tabId = SettingsTabId.GENERAL
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_VIDEO,
                label = "Graphics",
                screen = SettingScreenTarget.SETTINGS,
                order = 20,
                tabId = SettingsTabId.GRAPHICS
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_ACCESSIBILITY,
                label = "Accessibility",
                screen = SettingScreenTarget.SETTINGS,
                order = 30,
                tabId = SettingsTabId.ACCESSIBILITY
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_CONTROLS,
                label = "Touch Controls",
                screen = SettingScreenTarget.SETTINGS,
                order = 40,
                tabId = SettingsTabId.CONTROLS,
                deviceKind = com.nitrous.tessellate.settings.InputDeviceKind.TOUCH
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_CONTROLS_KEYBOARD,
                label = "Keyboard Controls",
                screen = SettingScreenTarget.SETTINGS,
                order = 41,
                tabId = SettingsTabId.CONTROLS,
                deviceKind = com.nitrous.tessellate.settings.InputDeviceKind.KEYBOARD
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_CONTROLS_MOUSE,
                label = "Mouse Controls",
                screen = SettingScreenTarget.SETTINGS,
                order = 42,
                tabId = SettingsTabId.CONTROLS,
                deviceKind = com.nitrous.tessellate.settings.InputDeviceKind.MOUSE
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_CONTROLS_CONTROLLER,
                label = "Controller Controls",
                screen = SettingScreenTarget.SETTINGS,
                order = 43,
                tabId = SettingsTabId.CONTROLS,
                deviceKind = com.nitrous.tessellate.settings.InputDeviceKind.CONTROLLER
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_CULLING,
                label = "Culling",
                screen = SettingScreenTarget.SETTINGS,
                order = 50,
                tabId = SettingsTabId.CULLING
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_AUDIO,
                label = "Audio",
                screen = SettingScreenTarget.SETTINGS,
                order = 55,
                tabId = SettingsTabId.AUDIO
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_EXPERIMENTS,
                label = "Experiments",
                screen = SettingScreenTarget.SETTINGS,
                order = 70,
                tabId = SettingsTabId.EXPERIMENTS
            )
        )

        registry.registerCategory(
            SettingCategory(
                id = CAT_DEBUG_RENDERING,
                label = "Debug Rendering",
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 10,
                tabId = SettingsTabId.DEBUG
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_PLAYER_CHEATS,
                label = "Player Cheats",
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 20,
                tabId = SettingsTabId.DEBUG
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_DEBUG_ACTIONS,
                label = "Debug Actions",
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 30,
                tabId = SettingsTabId.DEBUG
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_DEBUG_LOGGING,
                label = "Logging",
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 40,
                tabId = SettingsTabId.DEBUG
            )
        )
        registry.registerCategory(
            SettingCategory(
                id = CAT_DEBUG_ADVANCED,
                label = "Advanced",
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 50,
                tabId = SettingsTabId.DEBUG
            )
        )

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

        refs.registerAction(id = "Audio.runBenchmark") {
            try {
                engine.requestBenchmarkRecalibration(com.nitrous.tessellate.audio.BenchmarkScope.AUDIO_ONLY)
                ReferenceActionResult(true, "Audio benchmark consent prompt opened")
            } catch (e: IllegalStateException) {
                ReferenceActionResult(false, e.message ?: "Exit the world before running audio benchmark")
            }
        }

        refs.registerAction(id = "Benchmark.runEverything") {
            try {
                engine.requestBenchmarkRecalibration(com.nitrous.tessellate.audio.BenchmarkScope.EVERYTHING)
                ReferenceActionResult(true, "Everything benchmark consent prompt opened")
            } catch (e: IllegalStateException) {
                ReferenceActionResult(false, e.message ?: "Exit the world before running benchmark")
            }
        }

        // --- TDD-035e §4: Audio Tab references (preserves existing soundVolume value) ---
        refs.registerProperty(
            id = "Audio.masterVolume",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.soundVolume.toDouble() },
            setter = { raw ->
                val v = ((raw as Number).toFloat()).coerceIn(GameSettings.MIN_SOUND_VOLUME, GameSettings.MAX_SOUND_VOLUME)
                engine.updateAndPersistSettings { it.copy(soundVolume = v) }
                engine.audioManager.setMasterVolume(v)
            }
        )
        for (cat in com.nitrous.tessellate.audio.SoundCategory.entries) {
            refs.registerProperty(
                id = "Audio.category.${cat.wireName}",
                valueType = ReferenceValueType.NUMBER,
                getter = { engine.audioManager.getCategoryVolume(cat).toDouble() },
                setter = { raw ->
                    val v = ((raw as Number).toFloat()).coerceIn(0f, 1f)
                    engine.audioManager.setCategoryVolume(cat, v)
                }
            )
        }
        refs.registerProperty(
            id = "Audio.atcEnabled",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.audioManager.atcSystem.isEnabled() },
            setter = { raw ->
                engine.audioManager.atcSystem.setEnabled(raw as Boolean)
            }
        )
        refs.registerProperty(
            id = "Audio.voiceBudget",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.audioManager.getVoiceBudget().maxVoices.toDouble() },
            setter = { raw ->
                engine.audioManager.setVoiceBudget((raw as Number).toInt().coerceIn(16, 256))
            }
        )
        refs.registerProperty(
            id = "Audio.resamplingQuality",
            valueType = ReferenceValueType.STRING,
            getter = { engine.audioManager.getResamplingQuality().name.lowercase() },
            setter = { raw ->
                val q = if (raw.toString().equals("cubic", ignoreCase = true)) {
                    com.nitrous.tessellate.audio.ResamplingQuality.CUBIC
                } else {
                    com.nitrous.tessellate.audio.ResamplingQuality.LINEAR
                }
                engine.audioManager.setResamplingQuality(q)
            }
        )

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

        refs.registerProperty(
            id = "Renderer.enableOcclusionCulling",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.enableOcclusionCulling },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(enableOcclusionCulling = v) }
            }
        )

        refs.registerProperty(
            id = "Renderer.enableChunkSubDataUpload",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.enableChunkSubDataUpload },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(enableChunkSubDataUpload = v) }
            }
        )

        refs.registerProperty(
            id = com.nitrous.tessellate.simd.SimdDispatcher.MASTER_REFERENCE_ID,
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.enableSimd },
            setter = { raw ->
                val v = raw as Boolean
                if (v) {
                    val res = com.nitrous.tessellate.simd.SimdDispatcher.enable(null)
                    if (res.isOk) {
                        engine.updateAndPersistSettings { it.copy(enableSimd = true) }
                    }
                } else {
                    com.nitrous.tessellate.simd.SimdDispatcher.disable(null)
                    engine.updateAndPersistSettings { it.copy(enableSimd = false) }
                }
            }
        )

        for (simdPath in com.nitrous.tessellate.simd.SimdPath.entries) {
            refs.registerProperty(
                id = simdPath.referenceId,
                valueType = ReferenceValueType.BOOLEAN,
                getter = {
                    when (simdPath) {
                        com.nitrous.tessellate.simd.SimdPath.MESHING_VISIBILITY_MASKS -> engine.currentSettings.simdMeshingVisibilityMasks
                        com.nitrous.tessellate.simd.SimdPath.DIRECT_SKYLIGHT_INIT -> engine.currentSettings.simdDirectSkylightInit
                        com.nitrous.tessellate.simd.SimdPath.AUDIO_BULK_PROCESSING -> engine.currentSettings.simdAudioBulkProcessing
                        com.nitrous.tessellate.simd.SimdPath.BATCHED_FRUSTUM_TESTS -> engine.currentSettings.simdBatchedFrustumTests
                        com.nitrous.tessellate.simd.SimdPath.BATCHED_TERRAIN_NOISE -> engine.currentSettings.simdBatchedTerrainNoise
                    }
                },
                setter = { raw ->
                    val v = raw as Boolean
                    if (simdPath.isDeferred && v) {
                        com.nitrous.tessellate.simd.SimdDispatcher.setPathEnabled(simdPath, false)
                        return@registerProperty
                    }
                    com.nitrous.tessellate.simd.SimdDispatcher.setPathEnabled(simdPath, v)
                    engine.updateAndPersistSettings { cur ->
                        when (simdPath) {
                            com.nitrous.tessellate.simd.SimdPath.MESHING_VISIBILITY_MASKS -> cur.copy(simdMeshingVisibilityMasks = v)
                            com.nitrous.tessellate.simd.SimdPath.DIRECT_SKYLIGHT_INIT -> cur.copy(simdDirectSkylightInit = v)
                            com.nitrous.tessellate.simd.SimdPath.AUDIO_BULK_PROCESSING -> cur.copy(simdAudioBulkProcessing = v)
                            com.nitrous.tessellate.simd.SimdPath.BATCHED_FRUSTUM_TESTS -> cur.copy(simdBatchedFrustumTests = v)
                            com.nitrous.tessellate.simd.SimdPath.BATCHED_TERRAIN_NOISE -> cur.copy(simdBatchedTerrainNoise = false)
                        }
                    }
                }
            )
        }

        refs.registerProperty(
            id = "Hud.enableUiFrequencyDecoupling",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.enableUiFrequencyDecoupling },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(enableUiFrequencyDecoupling = v) }
            }
        )

        refs.registerProperty(
            id = "Boot.enableFastBootPrefetch",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.enableFastBootPrefetch },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(enableFastBootPrefetch = v) }
            }
        )

        refs.registerProperty(
            id = "Ui.enableTextLayoutCache",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.enableTextLayoutCache },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(enableTextLayoutCache = v) }
            }
        )

        refs.registerAction(id = "Debug.resetFastBootCatalog") {
            val ok = engine.resetFastBootCatalog()
            ReferenceActionResult(
                ok,
                if (ok) "FastBoot catalog cleared; will re-benchmark next launch" else "Failed clearing FastBoot catalog"
            )
        }

        // --- TDD-035.5b §2 & §6: Options Fill-Out References (bounded & safe) ---
        refs.registerProperty(
            id = "Mesher.workerThreads",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.meshingWorkerThreads.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toDouble().roundToInt().coerceIn(
                    GameSettings.MESHING_WORKER_RANGE.first,
                    GameSettings.MESHING_WORKER_RANGE.last
                )
                engine.updateAndPersistSettings { it.copy(meshingWorkerThreads = v) }
            }
        )
        refs.registerProperty(
            id = "Lighting.processingBudgetUs",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.lightingProcessingBudgetUs.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toDouble().roundToInt().coerceIn(
                    GameSettings.LIGHTING_BUDGET_US_RANGE.first,
                    GameSettings.LIGHTING_BUDGET_US_RANGE.last
                )
                engine.updateAndPersistSettings { it.copy(lightingProcessingBudgetUs = v) }
            }
        )
        refs.registerProperty(
            id = "Simulation.timeBudgetMs",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.simulationTimeBudgetMs.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toDouble().roundToInt().coerceIn(
                    GameSettings.SIMULATION_BUDGET_MS_RANGE.first,
                    GameSettings.SIMULATION_BUDGET_MS_RANGE.last
                )
                engine.updateAndPersistSettings { it.copy(simulationTimeBudgetMs = v) }
            }
        )
        refs.registerProperty(
            id = "Camera3D.nearClipDistance",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.nearClipDistance.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toFloat().coerceIn(GameSettings.MIN_NEAR_CLIP, GameSettings.MAX_NEAR_CLIP)
                val guarded = NearFarRatioGuard.guard(v, engine.currentSettings.farClipDistance, engine.currentSettings.renderDistance)
                engine.updateAndPersistSettings { it.copy(nearClipDistance = guarded.near, farClipDistance = guarded.far) }
            }
        )
        refs.registerProperty(
            id = "Camera3D.farClipDistance",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.farClipDistance.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toFloat().coerceIn(GameSettings.MIN_FAR_CLIP, GameSettings.MAX_FAR_CLIP)
                val guarded = NearFarRatioGuard.guard(engine.currentSettings.nearClipDistance, v, engine.currentSettings.renderDistance)
                engine.updateAndPersistSettings { it.copy(nearClipDistance = guarded.near, farClipDistance = guarded.far) }
            }
        )
        refs.registerProperty(
            id = "Ui.frequencyHz",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.uiFrequencyHz.toDouble() },
            setter = { raw ->
                val parsed = when (raw) {
                    is Number -> raw.toInt()
                    is String -> raw.toIntOrNull() ?: 60
                    else -> 60
                }
                val v = if (parsed in GameSettings.VALID_UI_GUI_FREQUENCY_HZ) parsed else 60
                engine.updateAndPersistSettings { it.copy(uiFrequencyHz = v) }
            }
        )
        refs.registerProperty(
            id = "Gui.frequencyHz",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.guiFrequencyHz.toDouble() },
            setter = { raw ->
                val parsed = when (raw) {
                    is Number -> raw.toInt()
                    is String -> raw.toIntOrNull() ?: 60
                    else -> 60
                }
                val v = if (parsed in GameSettings.VALID_UI_GUI_FREQUENCY_HZ) parsed else 60
                engine.updateAndPersistSettings { it.copy(guiFrequencyHz = v) }
            }
        )
        refs.registerProperty(
            id = "Audio.spatialAttenuationModel",
            valueType = ReferenceValueType.STRING,
            getter = { engine.currentSettings.spatialAttenuationModel },
            setter = { raw ->
                val clean = raw.toString().trim().lowercase()
                val v = if (clean in GameSettings.VALID_ATTENUATION_MODELS) clean else "inverse_square"
                engine.updateAndPersistSettings { it.copy(spatialAttenuationModel = v) }
            }
        )
        refs.registerProperty(
            id = "Audio.spatialReferenceDistance",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.spatialReferenceDistance.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toFloat().coerceIn(GameSettings.MIN_REF_DISTANCE, GameSettings.MAX_REF_DISTANCE)
                engine.updateAndPersistSettings { it.copy(spatialReferenceDistance = v) }
            }
        )
        refs.registerProperty(
            id = "Audio.spatialDistanceRolloff",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.spatialDistanceRolloff.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toFloat().coerceIn(GameSettings.MIN_ROLLOFF, GameSettings.MAX_ROLLOFF)
                engine.updateAndPersistSettings { it.copy(spatialDistanceRolloff = v) }
            }
        )
        refs.registerProperty(
            id = "Ui.toastDisplayDurationMs",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.toastDisplayDurationMs.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toDouble().roundToInt().coerceIn(
                    GameSettings.TOAST_DURATION_MS_RANGE.first,
                    GameSettings.TOAST_DURATION_MS_RANGE.last
                )
                engine.updateAndPersistSettings { it.copy(toastDisplayDurationMs = v) }
            }
        )
        refs.registerProperty(
            id = "Mesher.inFlightLimit",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.meshingInFlightLimit.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toDouble().roundToInt().coerceIn(
                    GameSettings.MESHING_IN_FLIGHT_RANGE.first,
                    GameSettings.MESHING_IN_FLIGHT_RANGE.last
                )
                engine.updateAndPersistSettings { it.copy(meshingInFlightLimit = v) }
            }
        )
        refs.registerProperty(
            id = "Lighting.fallbackThresholdUs",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.lightingFallbackThresholdUs.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toDouble().roundToInt().coerceIn(
                    GameSettings.LIGHTING_FALLBACK_US_RANGE.first,
                    GameSettings.LIGHTING_FALLBACK_US_RANGE.last
                )
                engine.updateAndPersistSettings { it.copy(lightingFallbackThresholdUs = v) }
            }
        )
        refs.registerProperty(
            id = "Lighting.forcePath",
            valueType = ReferenceValueType.STRING,
            getter = { engine.currentSettings.forceLightingPath },
            setter = { raw ->
                val clean = raw.toString().trim().lowercase()
                val v = if (clean in GameSettings.VALID_FORCE_LIGHTING_PATHS) clean else "auto"
                engine.updateAndPersistSettings { it.copy(forceLightingPath = v) }
            }
        )
        refs.registerProperty(
            id = "Audio.voiceTierThresholdScale",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.voiceTierThresholdScale.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toFloat().coerceIn(GameSettings.MIN_VOICE_TIER_SCALE, GameSettings.MAX_VOICE_TIER_SCALE)
                engine.updateAndPersistSettings { it.copy(voiceTierThresholdScale = v) }
            }
        )
        refs.registerProperty(
            id = "NativePool.bufferSizeKb",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.nativeBufferSizeKb.toDouble() },
            setter = { raw ->
                val parsed = when (raw) {
                    is Number -> raw.toInt()
                    is String -> raw.toIntOrNull() ?: 128
                    else -> 128
                }
                val v = if (parsed in GameSettings.VALID_NATIVE_BUFFER_KB) parsed else 128
                engine.updateAndPersistSettings { it.copy(nativeBufferSizeKb = v) }
            }
        )
        refs.registerProperty(
            id = "NativePool.capacity",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.nativePoolCapacity.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toDouble().roundToInt().coerceIn(
                    GameSettings.NATIVE_POOL_CAPACITY_RANGE.first,
                    GameSettings.NATIVE_POOL_CAPACITY_RANGE.last
                )
                engine.updateAndPersistSettings { it.copy(nativePoolCapacity = v) }
            }
        )
        refs.registerProperty(
            id = "Simulation.catchUpLimit",
            valueType = ReferenceValueType.NUMBER,
            getter = { engine.currentSettings.simulationCatchUpLimit.toDouble() },
            setter = { raw ->
                val v = (raw as Number).toDouble().roundToInt().coerceIn(
                    GameSettings.SIMULATION_CATCHUP_RANGE.first,
                    GameSettings.SIMULATION_CATCHUP_RANGE.last
                )
                engine.updateAndPersistSettings { it.copy(simulationCatchUpLimit = v) }
            }
        )
        refs.registerProperty(
            id = "Audio.voiceQualityAdaptationEnabled",
            valueType = ReferenceValueType.BOOLEAN,
            getter = { engine.currentSettings.voiceQualityAdaptationEnabled },
            setter = { raw ->
                val v = raw as Boolean
                engine.updateAndPersistSettings { it.copy(voiceQualityAdaptationEnabled = v) }
            }
        )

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

        // --- Accessibility ---
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:ui_scale",
                label = "UI Scale",
                description = "HUD and touch control scaling multiplier",
                controlType = SettingControlType.SLIDER,
                referenceId = "Ui.scale",
                defaultValue = defaults.uiScale.toDouble(),
                categoryId = CAT_ACCESSIBILITY,
                min = 0.75,
                max = 1.25,
                step = 0.05,
                screen = SettingScreenTarget.SETTINGS,
                order = 10,
                precision = 2,
                valueFormatter = { v -> "${(((v as? Number)?.toDouble() ?: 1.0) * 100.0).roundToInt()}%" }
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:acc_hud_frequency_hz",
                label = "HUD Update Rate",
                description = "Limits HUD telemetry redraw rate for visual comfort",
                controlType = SettingControlType.DROPDOWN,
                referenceId = "Hud.frequencyHz",
                defaultValue = defaults.hudFrequencyHz.toString(),
                categoryId = CAT_ACCESSIBILITY,
                options = listOf(
                    SelectorOption("10", "10 Hz"),
                    SelectorOption("15", "15 Hz"),
                    SelectorOption("20", "20 Hz"),
                    SelectorOption("30", "30 Hz"),
                    SelectorOption("60", "60 Hz")
                ),
                screen = SettingScreenTarget.SETTINGS,
                order = 20
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:toast_display_duration_ms",
                label = "Toast Display Duration",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.SLIDER,
                referenceId = "Ui.toastDisplayDurationMs",
                defaultValue = defaults.toastDisplayDurationMs.toDouble(),
                categoryId = CAT_ACCESSIBILITY,
                min = GameSettings.TOAST_DURATION_MS_RANGE.first.toDouble(),
                max = GameSettings.TOAST_DURATION_MS_RANGE.last.toDouble(),
                step = 500.0,
                screen = SettingScreenTarget.SETTINGS,
                order = 30,
                performanceImpact = SettingImpact.Range(0, 0),
                memoryImpact = SettingImpact.Range(0, 1),
                thermalImpact = SettingImpact.Range(0, 0),
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.toastDisplayDurationMs} ms" }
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
                order = 70,
                performanceImpact = SettingImpact.Range(0, 3),
                memoryImpact = SettingImpact.Range(0, 1),
                thermalImpact = SettingImpact.Range(0, 2)
            )
        )

        // --- TDD-035.5b §2 & §6: Graphics fill-out ---
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:meshing_worker_threads",
                label = "Meshing Worker Threads",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.SLIDER,
                referenceId = "Mesher.workerThreads",
                defaultValue = defaults.meshingWorkerThreads.toDouble(),
                categoryId = CAT_VIDEO,
                min = GameSettings.MESHING_WORKER_RANGE.first.toDouble(),
                max = GameSettings.MESHING_WORKER_RANGE.last.toDouble(),
                step = 1.0,
                screen = SettingScreenTarget.SETTINGS,
                order = 80,
                performanceImpact = SettingImpact.Range(1, 9),
                memoryImpact = SettingImpact.Range(1, 6),
                thermalImpact = SettingImpact.Range(2, 10),
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.meshingWorkerThreads} thr" }
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:lighting_processing_budget_us",
                label = "Lighting Processing Budget",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.SLIDER,
                referenceId = "Lighting.processingBudgetUs",
                defaultValue = defaults.lightingProcessingBudgetUs.toDouble(),
                categoryId = CAT_VIDEO,
                min = GameSettings.LIGHTING_BUDGET_US_RANGE.first.toDouble(),
                max = GameSettings.LIGHTING_BUDGET_US_RANGE.last.toDouble(),
                step = 250.0,
                screen = SettingScreenTarget.SETTINGS,
                order = 90,
                performanceImpact = SettingImpact.Range(1, 10),
                memoryImpact = SettingImpact.Range(0, 1),
                thermalImpact = SettingImpact.Range(1, 8),
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.lightingProcessingBudgetUs} us" }
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:simulation_time_budget_ms",
                label = "Simulation Time Budget",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.SLIDER,
                referenceId = "Simulation.timeBudgetMs",
                defaultValue = defaults.simulationTimeBudgetMs.toDouble(),
                categoryId = CAT_VIDEO,
                min = GameSettings.SIMULATION_BUDGET_MS_RANGE.first.toDouble(),
                max = GameSettings.SIMULATION_BUDGET_MS_RANGE.last.toDouble(),
                step = 1.0,
                screen = SettingScreenTarget.SETTINGS,
                order = 100,
                performanceImpact = SettingImpact.Range(2, 8),
                memoryImpact = SettingImpact.Range(0, 1),
                thermalImpact = SettingImpact.Range(1, 7),
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.simulationTimeBudgetMs} ms" }
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:near_clip_distance",
                label = "Near Clipping Distance",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.SLIDER,
                referenceId = "Camera3D.nearClipDistance",
                defaultValue = defaults.nearClipDistance.toDouble(),
                categoryId = CAT_VIDEO,
                min = GameSettings.MIN_NEAR_CLIP.toDouble(),
                max = GameSettings.MAX_NEAR_CLIP.toDouble(),
                step = 0.05,
                precision = 2,
                screen = SettingScreenTarget.SETTINGS,
                order = 110,
                performanceImpact = SettingImpact.Range(0, 1),
                memoryImpact = SettingImpact.Range(0, 0),
                thermalImpact = SettingImpact.Range(0, 0),
                valueFormatter = { v -> "%.2f".format((v as? Number)?.toDouble() ?: defaults.nearClipDistance.toDouble()) }
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:far_clip_distance",
                label = "Far Clipping Distance",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.SLIDER,
                referenceId = "Camera3D.farClipDistance",
                defaultValue = defaults.farClipDistance.toDouble(),
                categoryId = CAT_VIDEO,
                min = GameSettings.MIN_FAR_CLIP.toDouble(),
                max = GameSettings.MAX_FAR_CLIP.toDouble(),
                step = 16.0,
                screen = SettingScreenTarget.SETTINGS,
                order = 120,
                performanceImpact = SettingImpact.Range(1, 6),
                memoryImpact = SettingImpact.Range(0, 2),
                thermalImpact = SettingImpact.Range(1, 5),
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.farClipDistance.roundToInt()} m" }
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:ui_frequency_hz",
                label = "UI Update Rate",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.DROPDOWN,
                referenceId = "Ui.frequencyHz",
                defaultValue = defaults.uiFrequencyHz.toString(),
                categoryId = CAT_VIDEO,
                options = listOf(
                    SelectorOption("20", "20 Hz"),
                    SelectorOption("30", "30 Hz"),
                    SelectorOption("60", "60 Hz"),
                    SelectorOption("0", "Unlimited")
                ),
                screen = SettingScreenTarget.SETTINGS,
                order = 130,
                performanceImpact = SettingImpact.Variable,
                memoryImpact = SettingImpact.Range(0, 0),
                thermalImpact = SettingImpact.Variable
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:gui_frequency_hz",
                label = "GUI Update Rate",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.DROPDOWN,
                referenceId = "Gui.frequencyHz",
                defaultValue = defaults.guiFrequencyHz.toString(),
                categoryId = CAT_VIDEO,
                options = listOf(
                    SelectorOption("20", "20 Hz"),
                    SelectorOption("30", "30 Hz"),
                    SelectorOption("60", "60 Hz"),
                    SelectorOption("0", "Unlimited")
                ),
                screen = SettingScreenTarget.SETTINGS,
                order = 140,
                performanceImpact = SettingImpact.Variable,
                memoryImpact = SettingImpact.Range(0, 0),
                thermalImpact = SettingImpact.Variable
            )
        )

        // --- Culling ---
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:culling_occlusion",
                label = "Occlusion Culling",
                description = "Conservative Hi-Z chunk occlusion culling (low-res depth pyramid)",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Renderer.enableOcclusionCulling",
                defaultValue = defaults.enableOcclusionCulling,
                categoryId = CAT_CULLING,
                screen = SettingScreenTarget.SETTINGS,
                order = 10
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:culling_depth_pre_pass",
                label = "Occlusion Depth Pre-Pass",
                description = "Use dedicated depth pre-pass for occlusion pyramid (off uses existing depth)",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Renderer.occlusionDepthPrePass",
                defaultValue = defaults.occlusionDepthPrePass,
                categoryId = CAT_CULLING,
                screen = SettingScreenTarget.SETTINGS,
                order = 20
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

        // --- TDD-035e §4: Audio Tab settings ---
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:sound_volume",
                label = "Master Volume",
                description = "Controls overall audio output volume",
                controlType = SettingControlType.SLIDER,
                referenceId = "Audio.masterVolume",
                defaultValue = defaults.soundVolume.toDouble(),
                categoryId = CAT_AUDIO,
                min = GameSettings.MIN_SOUND_VOLUME.toDouble(),
                max = GameSettings.MAX_SOUND_VOLUME.toDouble(),
                step = 0.05,
                screen = SettingScreenTarget.SETTINGS,
                order = 10,
                precision = 2,
                valueFormatter = { v -> "${(((v as? Number)?.toDouble() ?: 1.0) * 100.0).roundToInt()}%" }
            )
        )
        var audioCatOrder = 20
        for (cat in com.nitrous.tessellate.audio.SoundCategory.entries) {
            val label = "${cat.wireName.replaceFirstChar { it.uppercase() }} Volume"
            registry.registerSetting(
                SettingDefinition(
                    id = "tessellate:audio_volume_${cat.wireName}",
                    label = label,
                    description = "Adjusts ${cat.wireName} category gain",
                    controlType = SettingControlType.SLIDER,
                    referenceId = "Audio.category.${cat.wireName}",
                    defaultValue = 1.0,
                    categoryId = CAT_AUDIO,
                    min = 0.0,
                    max = 1.0,
                    step = 0.05,
                    screen = SettingScreenTarget.SETTINGS,
                    order = audioCatOrder,
                    precision = 2,
                    valueFormatter = { v -> "${(((v as? Number)?.toDouble() ?: 1.0) * 100.0).roundToInt()}%" }
                )
            )
            audioCatOrder += 10
        }
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:audio_atc_enabled",
                label = "Audibility Culling (ATC)",
                description = "Culls inaudible voices to conserve CPU budget",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Audio.atcEnabled",
                defaultValue = true,
                categoryId = CAT_AUDIO,
                screen = SettingScreenTarget.SETTINGS,
                order = 60
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:audio_voice_budget",
                label = "Voice Budget",
                description = "Maximum concurrent active audio voices",
                controlType = SettingControlType.SLIDER,
                referenceId = "Audio.voiceBudget",
                defaultValue = 64.0,
                categoryId = CAT_AUDIO,
                min = 16.0,
                max = 256.0,
                step = 16.0,
                screen = SettingScreenTarget.SETTINGS,
                order = 70,
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: 64} voices" }
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:audio_sample_rate_mode",
                label = "Resampling Quality",
                description = "Linear saves CPU; Cubic improves pitch clarity",
                controlType = SettingControlType.CYCLING,
                referenceId = "Audio.resamplingQuality",
                defaultValue = "linear",
                categoryId = CAT_AUDIO,
                options = listOf(
                    SelectorOption("linear", "Linear"),
                    SelectorOption("cubic", "Cubic")
                ),
                screen = SettingScreenTarget.SETTINGS,
                order = 80
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:audio_run_benchmark",
                label = "Benchmark Audio Paths",
                description = "Runs audio calibration using the unified benchmark flow (main menu only)",
                controlType = SettingControlType.BUTTON,
                referenceId = "Audio.runBenchmark",
                categoryId = CAT_AUDIO,
                persist = false,
                screen = SettingScreenTarget.SETTINGS,
                order = 90
            )
        )

        // --- TDD-035.5b §2: Audio fill-out (Voice Quality Adaptation intentionally parked in Advanced/Debug!) ---
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:spatial_attenuation_model",
                label = "Spatial Attenuation Model",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.CYCLING,
                referenceId = "Audio.spatialAttenuationModel",
                defaultValue = defaults.spatialAttenuationModel,
                categoryId = CAT_AUDIO,
                options = listOf(
                    SelectorOption("inverse_square", "Inverse Square"),
                    SelectorOption("linear", "Linear"),
                    SelectorOption("exponential", "Exponential")
                ),
                screen = SettingScreenTarget.SETTINGS,
                order = 100,
                performanceImpact = SettingImpact.Range(0, 2),
                memoryImpact = SettingImpact.Range(0, 0),
                thermalImpact = SettingImpact.Range(0, 1)
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:spatial_reference_distance",
                label = "Reference Distance",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.SLIDER,
                referenceId = "Audio.spatialReferenceDistance",
                defaultValue = defaults.spatialReferenceDistance.toDouble(),
                categoryId = CAT_AUDIO,
                min = GameSettings.MIN_REF_DISTANCE.toDouble(),
                max = GameSettings.MAX_REF_DISTANCE.toDouble(),
                step = 0.25,
                precision = 2,
                screen = SettingScreenTarget.SETTINGS,
                order = 110,
                performanceImpact = SettingImpact.Range(0, 0),
                memoryImpact = SettingImpact.Range(0, 0),
                thermalImpact = SettingImpact.Range(0, 0),
                valueFormatter = { v -> "%.2f m".format((v as? Number)?.toDouble() ?: defaults.spatialReferenceDistance.toDouble()) }
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:spatial_distance_rolloff",
                label = "Distance Rolloff",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.SLIDER,
                referenceId = "Audio.spatialDistanceRolloff",
                defaultValue = defaults.spatialDistanceRolloff.toDouble(),
                categoryId = CAT_AUDIO,
                min = GameSettings.MIN_ROLLOFF.toDouble(),
                max = GameSettings.MAX_ROLLOFF.toDouble(),
                step = 0.1,
                precision = 1,
                screen = SettingScreenTarget.SETTINGS,
                order = 120,
                performanceImpact = SettingImpact.Range(0, 0),
                memoryImpact = SettingImpact.Range(0, 0),
                thermalImpact = SettingImpact.Range(0, 0),
                valueFormatter = { v -> "%.1fx".format((v as? Number)?.toDouble() ?: defaults.spatialDistanceRolloff.toDouble()) }
            )
        )

        // TDD-035e §5 Debug dedup: legacy "Debug Options" button removed from General.
        // Dynamic Debug tab is gated solely by Miscellaneous -> "Show Debug tab".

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

        // --- TDD-035.5b §2: Debug / Advanced fill-out ---
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:meshing_in_flight_limit",
                label = "Meshing In-Flight Limit",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.SLIDER,
                referenceId = "Mesher.inFlightLimit",
                defaultValue = defaults.meshingInFlightLimit.toDouble(),
                categoryId = CAT_DEBUG_ADVANCED,
                min = GameSettings.MESHING_IN_FLIGHT_RANGE.first.toDouble(),
                max = GameSettings.MESHING_IN_FLIGHT_RANGE.last.toDouble(),
                step = 2.0,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 10,
                performanceImpact = SettingImpact.Range(1, 9),
                memoryImpact = SettingImpact.Range(1, 10),
                thermalImpact = SettingImpact.Range(1, 8),
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.meshingInFlightLimit} jobs" }
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:lighting_fallback_threshold_us",
                label = "Lighting Fallback Threshold",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.SLIDER,
                referenceId = "Lighting.fallbackThresholdUs",
                defaultValue = defaults.lightingFallbackThresholdUs.toDouble(),
                categoryId = CAT_DEBUG_ADVANCED,
                min = GameSettings.LIGHTING_FALLBACK_US_RANGE.first.toDouble(),
                max = GameSettings.LIGHTING_FALLBACK_US_RANGE.last.toDouble(),
                step = 250.0,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 20,
                performanceImpact = SettingImpact.Range(1, 8),
                memoryImpact = SettingImpact.Range(0, 1),
                thermalImpact = SettingImpact.Range(1, 7),
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.lightingFallbackThresholdUs} us" }
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:force_lighting_path",
                label = "Force Lighting Path",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.CYCLING,
                referenceId = "Lighting.forcePath",
                defaultValue = defaults.forceLightingPath,
                categoryId = CAT_DEBUG_ADVANCED,
                options = listOf(
                    SelectorOption("auto", "Auto"),
                    SelectorOption("eager", "Eager"),
                    SelectorOption("lazyprop", "Lazyprop")
                ),
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 30,
                performanceImpact = SettingImpact.Variable,
                memoryImpact = SettingImpact.Range(0, 1),
                thermalImpact = SettingImpact.Variable
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:voice_tier_threshold_scale",
                label = "Voice Tier Threshold Scale",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.SLIDER,
                referenceId = "Audio.voiceTierThresholdScale",
                defaultValue = defaults.voiceTierThresholdScale.toDouble(),
                categoryId = CAT_DEBUG_ADVANCED,
                min = GameSettings.MIN_VOICE_TIER_SCALE.toDouble(),
                max = GameSettings.MAX_VOICE_TIER_SCALE.toDouble(),
                step = 0.05,
                precision = 2,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 40,
                performanceImpact = SettingImpact.Range(0, 4),
                memoryImpact = SettingImpact.Range(0, 2),
                thermalImpact = SettingImpact.Range(0, 3),
                valueFormatter = { v -> "%.2fx".format((v as? Number)?.toDouble() ?: defaults.voiceTierThresholdScale.toDouble()) }
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:native_buffer_size_kb",
                label = "Native Buffer Size",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.DROPDOWN,
                referenceId = "NativePool.bufferSizeKb",
                defaultValue = defaults.nativeBufferSizeKb.toString(),
                categoryId = CAT_DEBUG_ADVANCED,
                options = listOf(
                    SelectorOption("16", "16 KB"),
                    SelectorOption("32", "32 KB"),
                    SelectorOption("64", "64 KB"),
                    SelectorOption("128", "128 KB"),
                    SelectorOption("256", "256 KB"),
                    SelectorOption("512", "512 KB")
                ),
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 50,
                performanceImpact = SettingImpact.Range(1, 5),
                memoryImpact = SettingImpact.Range(2, 12),
                thermalImpact = SettingImpact.Range(0, 3)
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:native_pool_capacity",
                label = "Native Pool Capacity",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.SLIDER,
                referenceId = "NativePool.capacity",
                defaultValue = defaults.nativePoolCapacity.toDouble(),
                categoryId = CAT_DEBUG_ADVANCED,
                min = GameSettings.NATIVE_POOL_CAPACITY_RANGE.first.toDouble(),
                max = GameSettings.NATIVE_POOL_CAPACITY_RANGE.last.toDouble(),
                step = 2.0,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 60,
                performanceImpact = SettingImpact.Range(0, 4),
                memoryImpact = SettingImpact.Range(1, 13),
                thermalImpact = SettingImpact.Range(0, 2),
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.nativePoolCapacity} bufs" }
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:simulation_catch_up_limit",
                label = "Simulation Tick Catch-up Limit",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.SLIDER,
                referenceId = "Simulation.catchUpLimit",
                defaultValue = defaults.simulationCatchUpLimit.toDouble(),
                categoryId = CAT_DEBUG_ADVANCED,
                min = GameSettings.SIMULATION_CATCHUP_RANGE.first.toDouble(),
                max = GameSettings.SIMULATION_CATCHUP_RANGE.last.toDouble(),
                step = 1.0,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 70,
                performanceImpact = SettingImpact.Range(1, 10),
                memoryImpact = SettingImpact.Range(0, 1),
                thermalImpact = SettingImpact.Range(1, 9),
                valueFormatter = { v -> "${(v as? Number)?.toDouble()?.roundToInt() ?: defaults.simulationCatchUpLimit} ticks" }
            )
        )
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:voice_quality_adaptation",
                label = "Voice Quality Adaptation",
                description = ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER,
                controlType = SettingControlType.TOGGLE,
                referenceId = "Audio.voiceQualityAdaptationEnabled",
                defaultValue = defaults.voiceQualityAdaptationEnabled,
                categoryId = CAT_DEBUG_ADVANCED,
                screen = SettingScreenTarget.DEBUG_OPTIONS,
                order = 80,
                performanceImpact = SettingImpact.Range(1, 5),
                memoryImpact = SettingImpact.Range(0, 1),
                thermalImpact = SettingImpact.Range(0, 4)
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
                engine.updateAndPersistSettings { it.copy(showDebugTab = v, enableDebugOptions = v) }
                engine.uiRenderer.settingsScreen.settingsUiController.setShowDebugTab(v, emitToastNotification = true)
                if (!v && engine.currentAppState == AppState.DEBUG_OPTIONS) {
                    engine.setAppState(AppState.SETTINGS)
                }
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
                id = "tessellate:misc_everything_benchmark",
                label = "Run Everything Benchmark",
                description = "Benchmarks eligible audio, SIMD, lighting, tick & culling paths (main menu only)",
                controlType = SettingControlType.BUTTON,
                referenceId = "Benchmark.runEverything",
                categoryId = catMisc,
                persist = false,
                screen = SettingScreenTarget.SETTINGS,
                order = 30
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

        // --- TDD-034.5: Experiments tab settings (unlocked by Miscellaneous -> Enable Experiments) ---
        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:exp_parallel_meshing",
                label = "Parallel Chunk Meshing",
                description = "Experimental worker-thread chunk meshing",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Renderer.parallelChunkMeshing",
                defaultValue = defaults.parallelChunkMeshing,
                categoryId = CAT_EXPERIMENTS,
                screen = SettingScreenTarget.SETTINGS,
                order = 10
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:exp_async_mesh_prebuild",
                label = "Async Mesh Prebuilding",
                description = "Experimental off-thread chunk mesh prebuild",
                controlType = SettingControlType.TOGGLE,
                referenceId = "World.asyncMeshPrebuild",
                defaultValue = defaults.asyncMeshPrebuild,
                categoryId = CAT_EXPERIMENTS,
                screen = SettingScreenTarget.SETTINGS,
                order = 20
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:exp_chunk_subdata_upload",
                label = "Chunk Sub-Data Upload",
                description = "Uses partial glBufferSubData updates when chunk buffers fit",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Renderer.enableChunkSubDataUpload",
                defaultValue = defaults.enableChunkSubDataUpload,
                categoryId = CAT_EXPERIMENTS,
                screen = SettingScreenTarget.SETTINGS,
                order = 30
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:exp_ui_frequency_decoupling",
                label = "UI Frequency Decoupling",
                description = "Drives HUD telemetry refreshes via the decoupled UI clock",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Hud.enableUiFrequencyDecoupling",
                defaultValue = defaults.enableUiFrequencyDecoupling,
                categoryId = CAT_EXPERIMENTS,
                screen = SettingScreenTarget.SETTINGS,
                order = 40
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:exp_fastboot_prefetch",
                label = "FastBoot Class Prefetch",
                description = "Prefetches safe hot engine classes on a background thread at launch",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Boot.enableFastBootPrefetch",
                defaultValue = defaults.enableFastBootPrefetch,
                categoryId = CAT_EXPERIMENTS,
                screen = SettingScreenTarget.SETTINGS,
                order = 50
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:exp_text_layout_cache",
                label = "Text Layout Cache",
                description = "512-entry LRU cache for bitmap font glyph layout and measurement",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Ui.enableTextLayoutCache",
                defaultValue = defaults.enableTextLayoutCache,
                categoryId = CAT_EXPERIMENTS,
                screen = SettingScreenTarget.SETTINGS,
                order = 60
            )
        )

        registry.registerSetting(
            SettingDefinition(
                id = "tessellate:exp_native_memory_pooling",
                label = "Native Memory Pooling",
                description = "50 DirectByteBuffers with continuous 1/tick Flood GC",
                controlType = SettingControlType.TOGGLE,
                referenceId = "Renderer.useNativeMemoryPooling",
                defaultValue = defaults.useNativeMemoryPooling,
                categoryId = CAT_EXPERIMENTS,
                screen = SettingScreenTarget.SETTINGS,
                order = 70
            )
        )

        // --- TDD-035d: SIMD Experiments Master Gate + Per-Path Toggles ---
        registry.registerSetting(
            SettingDefinition(
                id = com.nitrous.tessellate.simd.SimdDispatcher.MASTER_SETTING_ID,
                label = "Enable SIMD",
                description = "Unlocks per-path ARM64 NEON batch acceleration toggles (benchmark-gated)",
                controlType = SettingControlType.TOGGLE,
                referenceId = com.nitrous.tessellate.simd.SimdDispatcher.MASTER_REFERENCE_ID,
                defaultValue = defaults.enableSimd,
                categoryId = CAT_EXPERIMENTS,
                screen = SettingScreenTarget.SETTINGS,
                order = 80
            )
        )

        var simdOrder = 90
        for (simdPath in com.nitrous.tessellate.simd.SimdPath.entries) {
            val defaultVal = when (simdPath) {
                com.nitrous.tessellate.simd.SimdPath.MESHING_VISIBILITY_MASKS -> defaults.simdMeshingVisibilityMasks
                com.nitrous.tessellate.simd.SimdPath.DIRECT_SKYLIGHT_INIT -> defaults.simdDirectSkylightInit
                com.nitrous.tessellate.simd.SimdPath.AUDIO_BULK_PROCESSING -> defaults.simdAudioBulkProcessing
                com.nitrous.tessellate.simd.SimdPath.BATCHED_FRUSTUM_TESTS -> defaults.simdBatchedFrustumTests
                com.nitrous.tessellate.simd.SimdPath.BATCHED_TERRAIN_NOISE -> defaults.simdBatchedTerrainNoise
            }
            registry.registerSetting(
                SettingDefinition(
                    id = simdPath.settingId,
                    label = simdPath.displayName,
                    description = simdPath.description,
                    controlType = SettingControlType.TOGGLE,
                    referenceId = simdPath.referenceId,
                    defaultValue = defaultVal,
                    categoryId = CAT_EXPERIMENTS,
                    screen = SettingScreenTarget.SETTINGS,
                    order = simdOrder
                )
            )
            simdOrder += 10
        }

        // --- TDD-034.5: Hardware-gated Keybinds for Keyboard, Mouse, and Controller ---
        registerKeybindSetting(
            engine = engine,
            registry = registry,
            bindKey = "forward",
            settingId = "tessellate:keybind_forward",
            label = "Move Forward",
            defaultBind = "KEY_W",
            categoryId = CAT_CONTROLS_KEYBOARD,
            deviceKind = com.nitrous.tessellate.settings.InputDeviceKind.KEYBOARD,
            order = 10
        )
        registerKeybindSetting(
            engine = engine,
            registry = registry,
            bindKey = "backward",
            settingId = "tessellate:keybind_backward",
            label = "Move Backward",
            defaultBind = "KEY_S",
            categoryId = CAT_CONTROLS_KEYBOARD,
            deviceKind = com.nitrous.tessellate.settings.InputDeviceKind.KEYBOARD,
            order = 20
        )
        registerKeybindSetting(
            engine = engine,
            registry = registry,
            bindKey = "left",
            settingId = "tessellate:keybind_left",
            label = "Strafe Left",
            defaultBind = "KEY_A",
            categoryId = CAT_CONTROLS_KEYBOARD,
            deviceKind = com.nitrous.tessellate.settings.InputDeviceKind.KEYBOARD,
            order = 30
        )
        registerKeybindSetting(
            engine = engine,
            registry = registry,
            bindKey = "right",
            settingId = "tessellate:keybind_right",
            label = "Strafe Right",
            defaultBind = "KEY_D",
            categoryId = CAT_CONTROLS_KEYBOARD,
            deviceKind = com.nitrous.tessellate.settings.InputDeviceKind.KEYBOARD,
            order = 40
        )
        registerKeybindSetting(
            engine = engine,
            registry = registry,
            bindKey = "jump",
            settingId = "tessellate:keybind_jump",
            label = "Jump",
            defaultBind = "KEY_SPACE",
            categoryId = CAT_CONTROLS_KEYBOARD,
            deviceKind = com.nitrous.tessellate.settings.InputDeviceKind.KEYBOARD,
            order = 50
        )
        registerKeybindSetting(
            engine = engine,
            registry = registry,
            bindKey = "attack",
            settingId = "tessellate:mousebind_attack",
            label = "Attack / Break",
            defaultBind = "MOUSE_LEFT",
            categoryId = CAT_CONTROLS_MOUSE,
            deviceKind = com.nitrous.tessellate.settings.InputDeviceKind.MOUSE,
            order = 10
        )
        registerKeybindSetting(
            engine = engine,
            registry = registry,
            bindKey = "use",
            settingId = "tessellate:mousebind_use",
            label = "Use / Place",
            defaultBind = "MOUSE_RIGHT",
            categoryId = CAT_CONTROLS_MOUSE,
            deviceKind = com.nitrous.tessellate.settings.InputDeviceKind.MOUSE,
            order = 20
        )
        registerKeybindSetting(
            engine = engine,
            registry = registry,
            bindKey = "pad_jump",
            settingId = "tessellate:padbind_jump",
            label = "Controller Jump",
            defaultBind = "PAD_A",
            categoryId = CAT_CONTROLS_CONTROLLER,
            deviceKind = com.nitrous.tessellate.settings.InputDeviceKind.CONTROLLER,
            order = 10
        )
        registerKeybindSetting(
            engine = engine,
            registry = registry,
            bindKey = "pad_attack",
            settingId = "tessellate:padbind_attack",
            label = "Controller Break",
            defaultBind = "PAD_R2",
            categoryId = CAT_CONTROLS_CONTROLLER,
            deviceKind = com.nitrous.tessellate.settings.InputDeviceKind.CONTROLLER,
            order = 20
        )
        registerKeybindSetting(
            engine = engine,
            registry = registry,
            bindKey = "pad_use",
            settingId = "tessellate:padbind_use",
            label = "Controller Place",
            defaultBind = "PAD_L2",
            categoryId = CAT_CONTROLS_CONTROLLER,
            deviceKind = com.nitrous.tessellate.settings.InputDeviceKind.CONTROLLER,
            order = 30
        )
        QualitySettingsRegistrar.registerAll(engine, registry)
    }

    private fun registerKeybindSetting(
        engine: TessellateEngine,
        registry: SettingsRegistry,
        bindKey: String,
        settingId: String,
        label: String,
        defaultBind: String,
        categoryId: String,
        deviceKind: com.nitrous.tessellate.settings.InputDeviceKind,
        order: Int
    ) {
        val refId = "Keybind.$bindKey"
        registry.references.registerProperty(
            id = refId,
            valueType = ReferenceValueType.STRING,
            getter = { engine.currentSettings.keybinds[bindKey] ?: defaultBind },
            setter = { raw ->
                val rawStr = raw?.toString()?.trim().orEmpty()
                val updatedMap = engine.currentSettings.keybinds.toMutableMap()
                if (rawStr.isBlank() || rawStr.equals("NONE", ignoreCase = true) || rawStr.equals("UNBOUND", ignoreCase = true)) {
                    updatedMap[bindKey] = ""
                } else {
                    val parsed = com.nitrous.tessellate.input.InputBindingParser.fromNormalizedIdentifier(rawStr)
                        ?: com.nitrous.tessellate.input.InputBindingParser.parseTextEntry(rawStr, deviceKind)
                    if (parsed != null) {
                        updatedMap[bindKey] = parsed.toStorageString()
                    }
                }
                engine.updateAndPersistSettings { it.copy(keybinds = updatedMap) }
            }
        )
        registry.registerSetting(
            SettingDefinition(
                id = settingId,
                label = label,
                controlType = SettingControlType.KEYBIND,
                referenceId = refId,
                defaultValue = defaultBind,
                categoryId = categoryId,
                screen = SettingScreenTarget.SETTINGS,
                order = order,
                keybindDevice = deviceKind,
                valueFormatter = { v ->
                    val raw = v?.toString()?.trim().orEmpty()
                    if (raw.isBlank()) "Unbound" else raw
                }
            )
        )
    }
}
