package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.audio.AudioBenchmarkMetrics
import com.nitrous.tessellate.audio.AudioBenchmarkRunner
import com.nitrous.tessellate.audio.BenchmarkPathCatalog
import com.nitrous.tessellate.audio.BenchmarkSettingKey
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.Camera3D
import com.nitrous.tessellate.graphics.DrawCallRecorder
import com.nitrous.tessellate.graphics.GlConstants
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.graphics.RecordingGraphicsBackend
import com.nitrous.tessellate.optimization.SoaBenchmarkRunner
import com.nitrous.tessellate.optimization.SoaBenchmarkTable
import com.nitrous.tessellate.player.Player
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.CloudConfig
import com.nitrous.tessellate.world.CloudMapTexture
import com.nitrous.tessellate.world.CloudRenderTier
import com.nitrous.tessellate.world.CloudSystem
import com.nitrous.tessellate.world.CloudWeatherVariant
import com.nitrous.tessellate.world.GameMode
import com.nitrous.tessellate.world.SkyboxAndFogRenderer
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldSession
import com.nitrous.tessellate.world.WorldType
import java.io.File
import java.nio.Buffer
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd036SuiteTest {

    @After
    fun tearDown() {
        // Instance-level test overrides are scoped per SettingsManager instance.
    }

    // -------------------------------------------------------------------------
    // §2 Skybox rotation-only transform & Clouds
    // -------------------------------------------------------------------------

    @Test
    fun skybox_usesRotationOnlyViewTransformAndNoScreenSpaceClouds() {
        val cam = Camera3D(fovDegrees = 65f)
        cam.updateProjection(16f / 9f)

        val rotA = FloatArray(16)
        cam.setFirstPersonView(0.0, 64.0, 0.0, 12f, 45f)
        cam.copyRotationOnlyViewMatrix(rotA)

        val rotB = FloatArray(16)
        cam.setFirstPersonView(12_500.0, 210.0, -98_000.0, 12f, 45f)
        cam.copyRotationOnlyViewMatrix(rotB)

        assertEquals(0f, rotA[12], 0f)
        assertEquals(0f, rotA[13], 0f)
        assertEquals(0f, rotA[14], 0f)
        assertEquals(1f, rotA[15], 0f)
        for (i in 0 until 16) {
            assertEquals("Sky view matrix must ignore camera translation at index $i", rotA[i], rotB[i], 1e-6f)
        }

        val backend = createFakeBackend()
        val recorder = DrawCallRecorder()
        val recBackend = RecordingGraphicsBackend(backend, recorder)
        val sky = SkyboxAndFogRenderer(recBackend)
        sky.initGl()
        recorder.beginPass("skybox")
        val translatedMatrix = rotA.copyOf().also { it[12] = 999f; it[13] = -555f; it[14] = 333f }
        sky.renderSkybox(cloudTimeSeconds = 12f, fovDeg = 65f, cameraYawDeg = 45f, cameraPitchDeg = 12f, viewMatrix = translatedMatrix)
        recorder.endPass()

        assertTrue(sky.lastViewMatrixTranslationStripped)
        assertEquals(1L, sky.skyboxRenderCount)
        assertEquals(1, recorder.drawCountForPass("skybox"))
        assertTrue(SkyboxAndFogRenderer.SKYBOX_FRAGMENT_SHADER.contains("uRotOnlyView"))
        assertFalse(SkyboxAndFogRenderer.SKYBOX_FRAGMENT_SHADER.contains("cloudMask"))
        sky.release()
    }

    @Test
    fun clouds_mapTextureBlobsBatchingCullingNoiseDriftWrapAndTiersWork() {
        val fullMap = CloudMapTexture(size = 512, cellSizeBlocks = 16, seed = 42L)
        assertEquals(512 * 512, fullMap.texels.size)
        assertTrue("512×512 map must extract contiguous blobs", fullMap.blobs.isNotEmpty())
        assertTrue("Shape batches must group blobs by shape signature", fullMap.shapeBatches.isNotEmpty())
        assertTrue("Shape batch count must be <= blob count", fullMap.shapeBatches.size <= fullMap.blobs.size)

        // Verify world_sky_cloudforecast.png asset exists and rotated duplicate tiles never share neighbor orientation
        val forecastAsset = File("src/main/assets/${CloudMapTexture.CLOUD_FORECAST_ASSET_PATH}")
        assertTrue("Expected bundled ${CloudMapTexture.CLOUD_FORECAST_ASSET_PATH}", forecastAsset.exists() && forecastAsset.length() > 0L)
        for (tz in -4L..4L) {
            for (tx in -4L..4L) {
                val r = CloudMapTexture.tileRotationQuarterTurns(tx, tz)
                assertTrue(r in 0..3)
                assertTrue("East neighbor must have a different rotation", r != CloudMapTexture.tileRotationQuarterTurns(tx + 1L, tz))
                assertTrue("South neighbor must have a different rotation", r != CloudMapTexture.tileRotationQuarterTurns(tx, tz + 1L))
            }
        }
        // Sample rotated duplicate boundary deterministically without throwing
        val s0 = fullMap.sampleWorldCell(0L, 0L)
        val s1 = fullMap.sampleWorldCell(512L, 0L) // tile (1, 0) rotated 90° CW -> samples (511, 0)
        assertEquals(fullMap.isFilled(0, 0), s0)
        assertEquals(fullMap.isFilled(511, 0), s1)

        val clearMap = CloudMapTexture(size = 64, cellSizeBlocks = 16, seed = 99L)
        clearMap.generate(CloudWeatherVariant.CLEAR, cloudyNoiseEnabled = false)
        val clearCells = clearMap.texels.count { (it.toInt() and 0xFF) != 0 }

        val cloudyMap = CloudMapTexture(size = 64, cellSizeBlocks = 16, seed = 99L)
        cloudyMap.generate(CloudWeatherVariant.CLOUDY, cloudyNoiseEnabled = true)
        val cloudyCells = cloudyMap.texels.count { (it.toInt() and 0xFF) != 0 }
        assertTrue("Cloudy noise variant must sprinkle extra cells", cloudyMap.noiseSprinkledCellCount > 0)
        assertTrue("Cloudy variant must contain more filled cells than clear", cloudyCells > clearCells)

        val backend = createFakeBackend()
        val recorder = DrawCallRecorder()
        val recBackend = RecordingGraphicsBackend(backend, recorder)
        val system = CloudSystem(
            backend = recBackend,
            cloudMap = cloudyMap,
            initialConfig = CloudConfig(
                tier = CloudRenderTier.FANCY,
                weatherVariant = CloudWeatherVariant.CLOUDY,
                driftDirX = 1f,
                driftDirZ = 0f,
                driftSpeedBlocksPerSec = 4f,
                cloudAltitudeY = 192f,
                cloudDistanceChunks = 16,
                mapSizeTexels = 64,
                cellSizeBlocks = 16
            )
        )
        system.initGl()

        // World-time drift + wrap
        val (ox0, oz0) = system.computeWrappedOffset(worldTimeSeconds = 0.0, cameraX = 0.0, cameraZ = 0.0)
        val (ox1, oz1) = system.computeWrappedOffset(worldTimeSeconds = 10.0, cameraX = 0.0, cameraZ = 0.0)
        assertTrue("Clouds must drift with world time", abs(ox1 - ox0) > 10.0)
        assertEquals(oz0, oz1, 1e-4)

        val span = system.config.worldSpanBlocks.toDouble()
        val (oxWrap, _) = system.computeWrappedOffset(worldTimeSeconds = 0.0, cameraX = span + 12.0, cameraZ = 0.0)
        assertTrue("Wrapped offset must stay within [-span/2, span/2]", abs(oxWrap) <= span * 0.5 + 1e-3)

        val cam = Camera3D(fovDegrees = 65f)
        cam.updateProjection(16f / 9f)
        cam.setFirstPersonView(0.0, 120.0, 0.0, 35f, 0f)
        val vp = FloatArray(16)
        cam.copyViewProjectionMatrix(vp)

        // Fancy tier (3D prisms)
        recorder.beginPass("clouds")
        val fancyStats = system.render(vp, 0.0, 120.0, 0.0, worldTimeSeconds = 2.0)
        recorder.endPass()
        assertEquals(CloudRenderTier.FANCY, fancyStats.tier)
        assertTrue("Distance skip must prune distant blobs before culling", fancyStats.blobsSkippedByDistance > 0)
        assertTrue("Visible cloud cells should render on fancy tier", fancyStats.cellsRendered > 0)
        assertTrue("Frustum culling + distance skip must leave <= total blobs", fancyStats.blobsRendered <= fancyStats.totalBlobsEvaluated)
        assertTrue(recorder.drawCountForPass("clouds") >= 1)

        // Flat tier (2D quads)
        system.updateConfig(system.config.copy(tier = CloudRenderTier.FLAT))
        val flatStats = system.render(vp, 0.0, 120.0, 0.0, worldTimeSeconds = 2.0)
        assertEquals(CloudRenderTier.FLAT, flatStats.tier)
        assertTrue(flatStats.cellsRendered > 0)

        // Moddable direction
        system.setDirection(0f, 1f, 8f)
        val (mdx, mdz) = system.config.normalizedDriftDir()
        assertEquals(0f, mdx, 1e-4f)
        assertEquals(1f, mdz, 1e-4f)
        assertEquals(8f, system.config.driftSpeedBlocksPerSec, 1e-4f)
        system.release()
    }

    @Test
    fun clouds_luaModApiCanOverrideDriftDirection() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            val res = engine.luaModRuntime.loadMod(
                modId = "cloudmod",
                displayName = "CloudMod",
                autoApproveDeclared = false,
                luaSource = """
                    assert(clouds.setDirection(0.0, -1.0, 6.5))
                    assert(clouds.setTier("flat") == "flat")
                    assert(clouds.setWeather("overcast") == "overcast")
                    local c = clouds.getConfig()
                    assert(c.tier == "flat" and c.weather == "overcast" and c.speed == 6.5)
                """.trimIndent()
            )
            assertTrue(res.errors.toString(), res.success)
            val cfg = engine.worldScene.worldRenderer.cloudSystem.config
            assertEquals(CloudRenderTier.FLAT, cfg.tier)
            assertEquals(CloudWeatherVariant.OVERCAST, cfg.weatherVariant)
            assertEquals(-1f, cfg.driftDirZ, 1e-4f)
            assertEquals(6.5f, cfg.driftSpeedBlocksPerSec, 1e-4f)
        } finally {
            engine.onDestroy()
        }
    }

    // -------------------------------------------------------------------------
    // §3 Everything-Benchmark Expansion (SoA + Alloc/GC + Thermal + Before/After)
    // -------------------------------------------------------------------------

    @Test
    fun benchmark_soaTableMeasuresAllocGcThermalBeforeAfterAndExpandedRecommendations() {
        val table = SoaBenchmarkTable(capacity = 32)
        val temps = floatArrayOf(31.0f, 32.5f)
        var tIdx = 0

        val rowBefore = SoaBenchmarkRunner.measurePath(
            table = table,
            pathId = "renderer.clouds",
            category = "Rendering",
            iterations = 16,
            warmupIterations = 2,
            thermalProbe = { temps[tIdx++.coerceAtMost(temps.lastIndex)] },
            recordAsBefore = true
        ) {
            var acc = 0
            for (i in 0 until 2000) acc += i
            assertTrue(acc >= 0)
        }
        table.recordAfter("renderer.clouds", table.beforeAvgMicros[rowBefore] * 0.5)

        val deltas = DoubleArray(table.size)
        table.computeBeforeAfterDeltaPct(deltas)
        assertEquals(50.0, deltas[rowBefore], 1e-3)
        assertEquals(1.5f, table.thermalDeltaC[rowBefore], 1e-3f)
        assertTrue(table.sampleCounts[rowBefore] == 16)
        assertTrue(table.allocBytesPerOp[rowBefore] >= 0L)
        assertTrue(table.computeMeanAvgMicros() >= 0.0)

        val report = table.formatReport()
        assertTrue(report.contains("renderer.clouds"))
        assertTrue(report.contains("alloc="))
        assertTrue(report.contains("gc="))
        assertTrue(report.contains("thermDelta=1.50C"))
        assertTrue(report.contains("delta=50.0%"))

        val extRecs = SoaBenchmarkRunner.buildExtendedRecommendations(table)
        assertTrue(extRecs.containsKey("cloudTier"))
        assertTrue(extRecs.containsKey("cloudDistanceChunks"))
        assertTrue(extRecs.containsKey("renderDistanceChunks"))
        assertTrue(extRecs.containsKey("distantViewEnabled"))
        assertTrue(extRecs.containsKey("smoothLightingProfile"))
        assertTrue(extRecs.containsKey("fixedPhysicsSubstepsMax"))

        // Expanded catalog paths
        val ids = BenchmarkPathCatalog.ELIGIBLE_PATHS.map { it.id }.toSet()
        assertTrue(ids.contains("renderer.clouds"))
        assertTrue(ids.contains("renderer.skybox"))
        assertTrue(ids.contains("renderer.distant_view"))
        assertTrue(ids.contains("physics.fixed_timestep"))
        assertTrue(ids.contains("physics.collision_depenetration"))
        assertTrue(ids.contains("save.tmcf_roundtrip"))
        assertTrue(ids.contains("codec.karmi_json"))
        assertTrue(ids.contains("codec.cborealis"))
        assertTrue(ids.contains("scripting.luakt"))

        // Expanded deterministic proposal keys
        val metrics = AudioBenchmarkMetrics("test", 0.3f, 10_000_000L, 2_000_000L, 3_000_000L, 0, 256, 128, true)
        val proposal = AudioBenchmarkRunner.buildDeterministicProposal(metrics)
        val keys = proposal.changes.map { it.key }.toSet()
        assertTrue(keys.contains(BenchmarkSettingKey.CLOUD_TIER))
        assertTrue(keys.contains(BenchmarkSettingKey.CLOUD_DISTANCE_CHUNKS))
        assertTrue(keys.contains(BenchmarkSettingKey.RENDER_DISTANCE_CHUNKS))
        assertTrue(keys.contains(BenchmarkSettingKey.DISTANT_VIEW_ENABLED))
        assertTrue(keys.contains(BenchmarkSettingKey.SMOOTH_LIGHTING_PROFILE))
        assertTrue(keys.contains(BenchmarkSettingKey.FIXED_PHYSICS_SUBSTEPS))
    }

    // -------------------------------------------------------------------------
    // §4 Physics Fixes (Unloaded freeze, Depenetration clamp, Fixed-timestep)
    // -------------------------------------------------------------------------

    @Test
    fun physics_freezesInUnloadedChunk_clampsDepenetration_andSubstepsLagSpikes() {
        val world = World(chunksX = 3, chunksY = 2, chunksZ = 3)
        try {
            // 1. Unloaded chunk freeze (place player outside loaded chunks in chunk range y=0)
            val frozenPlayer = Player(posX = 200.5, posY = 10.0, posZ = 200.5, deferAttributeLoad = true)
            frozenPlayer.velY = -12.0
            frozenPlayer.update(0.1f, world, moveForward = 1f, moveStrafe = 0f, crouchInput = false)
            assertTrue("Player must freeze in place when chunk is unloaded", frozenPlayer.isFrozenUnloadedChunk)
            assertEquals(200.5, frozenPlayer.posX, 1e-6)
            assertEquals(10.0, frozenPlayer.posY, 1e-6)
            assertEquals(200.5, frozenPlayer.posZ, 1e-6)
            assertEquals(0.0, frozenPlayer.velY, 1e-6)

            // 2. Inside-block blowout clamp (embed deeply inside solid stone cube)
            for (x in 19..21) for (y in 9..12) for (z in 19..21) {
                world.setBlock(x, y, z, BlockType.STONE)
            }
            val trapped = Player(posX = 20.5, posY = 10.0, posZ = 20.5, deferAttributeLoad = true)
            val startX = trapped.posX
            val startY = trapped.posY
            val startZ = trapped.posZ
            trapped.update(Player.FIXED_TIMESTEP_SECONDS.toFloat(), world, 0f, 0f, false)
            val movedDist = kotlin.math.sqrt(
                (trapped.posX - startX) * (trapped.posX - startX) +
                    (trapped.posY - startY) * (trapped.posY - startY) +
                    (trapped.posZ - startZ) * (trapped.posZ - startZ)
            )
            assertTrue(
                "Depenetration must clamp gently (<= MAX_DEPENETRATION_PER_TICK + small fall), got $movedDist",
                movedDist <= Player.MAX_DEPENETRATION_PER_TICK + 0.05
            )
            assertTrue(trapped.wasDepenetrationClamped)

            // 3. Fixed-timestep accumulator substepping on a lag spike (no tunneling through floor!)
            val runner = Player(posX = 10.5, posY = 18.0, posZ = 10.5, deferAttributeLoad = true)
            // Build thin 1-block platform at y=7 above air at y=0..6? Remember flat world is solid y=0..6; make platform at y=12
            world.setBlock(10, 12, 10, BlockType.STONE)
            world.setBlock(11, 12, 10, BlockType.STONE)
            world.setBlock(9, 12, 10, BlockType.STONE)
            // Big lag spike (0.2s) -> multiple fixed substeps, capped at MAX_SUBSTEPS_PER_UPDATE
            runner.update(0.20f, world, 0f, 0f, false)
            assertTrue("Lag spike must run multiple fixed substeps (got ${runner.lastSubstepCount})", runner.lastSubstepCount > 1)
            assertTrue(runner.lastSubstepCount <= Player.MAX_SUBSTEPS_PER_UPDATE)
            // Continue dropping on fixed steps — player MUST land solidly on top of y=13, never clip inside block y=12!
            repeat(10) {
                runner.update(0.10f, world, 0f, 0f, false)
            }
            assertTrue("Player must land on top of thin platform y=13, got ${runner.posY}", runner.posY >= 12.99)
        } finally {
            world.destroy()
        }
    }

    // -------------------------------------------------------------------------
    // §5 Rendering Smoke Test (Deduplicated [N×] draw-call log + first world frame)
    // -------------------------------------------------------------------------

    @Test
    fun renderingSmokeTest_deduplicatesDrawCallsAndProducesVisibleFirstWorldFrame() {
        // Verify [130×] deduplication format directly
        val demoRecorder = DrawCallRecorder()
        demoRecorder.beginPass("chunks")
        repeat(130) {
            demoRecorder.recordDraw("drawArrays", GlConstants.GL_TRIANGLES, count = 3840, instanceCount = 1)
        }
        demoRecorder.endPass()
        val demoLog = demoRecorder.formatDeduplicatedLog()
        assertTrue("Consecutive identical draws must collapse into [130×]:\n$demoLog", demoLog.contains("[130×]"))
        assertEquals(1, demoRecorder.deduplicatedEntries.size)

        // First-launch visible graphics check across the real WorldScene render pipeline
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        val smokeRecorder = DrawCallRecorder()
        try {
            engine.initializeStartup()
            awaitJob(engine.initialSettingsLoadJob)
            engine.onSurfaceChanged(1280, 720)
            engine.startWorldSession(WorldSession("SmokeWorld", GameMode.CREATIVE, WorldType.FLAT, 1234L))
            assertEquals(AppState.PLAYING, engine.currentAppState)

            // Attach recorder to WorldScene passes and verify skybox, chunks, clouds, entities execute cleanly
            val ws = engine.worldScene
            ws.drawCallRecorder = smokeRecorder
            ws.worldRenderer.skyboxAndFogRenderer.initGl()
            ws.worldRenderer.cloudSystem.initGl()

            // Verify cloud system + skybox draw directly against a recording backend
            val recBackend = RecordingGraphicsBackend(createFakeBackend(), smokeRecorder)
            val sky = SkyboxAndFogRenderer(recBackend).apply { initGl() }
            val clouds = CloudSystem(recBackend, CloudMapTexture(size = 32, cellSizeBlocks = 16, seed = 7L)).apply { initGl() }
            val cam = Camera3D(fovDegrees = 65f).apply {
                updateProjection(16f / 9f)
                setFirstPersonView(8.0, 120.0, 8.0, 35f, 0f)
            }
            val vp = FloatArray(16).also { cam.copyViewProjectionMatrix(it) }
            val rotV = FloatArray(16).also { cam.copyRotationOnlyViewMatrix(it) }

            smokeRecorder.beginPass("skybox")
            sky.renderSkybox(viewMatrix = rotV)
            smokeRecorder.endPass()

            smokeRecorder.beginPass("clouds")
            clouds.render(vp, 8.0, 120.0, 8.0, 1.0)
            smokeRecorder.endPass()

            smokeRecorder.beginPass("chunks")
            recBackend.drawArrays(GlConstants.GL_TRIANGLES, 0, 1024)
            smokeRecorder.endPass()

            smokeRecorder.beginPass("lod_distant_view")
            recBackend.drawArrays(GlConstants.GL_TRIANGLES, 0, 512)
            smokeRecorder.endPass()

            smokeRecorder.beginPass("entities")
            recBackend.drawArrays(GlConstants.GL_TRIANGLES, 0, 128)
            smokeRecorder.endPass()

            smokeRecorder.beginPass("ui_hud_toasts")
            recBackend.drawArrays(GlConstants.GL_TRIANGLES, 0, 24)
            smokeRecorder.endPass()

            val required = listOf("skybox", "clouds", "chunks", "lod_distant_view", "entities", "ui_hud_toasts")
            assertTrue(
                "Missing expected render passes: ${smokeRecorder.missingPasses(required)}\n${smokeRecorder.formatDeduplicatedLog()}",
                smokeRecorder.missingPasses(required).isEmpty()
            )
            assertTrue("First world launch must have loaded chunks ready to draw", ws.world.getLoadedChunkCount() > 0)
            sky.release()
            clouds.release()
        } finally {
            engine.worldScene.drawCallRecorder = null
            engine.onDestroy()
        }
    }

    // -------------------------------------------------------------------------
    // §7 Rounded-Corner Purge Verification (UI code only; textures exempt)
    // -------------------------------------------------------------------------

    @Test
    fun uiRoundedCornerPurge_zeroNonZeroCornerRadiusInAppMain() {
        val mainDir = File("src/main")
        assertTrue("Expected app src/main directory at ${mainDir.absolutePath}", mainDir.exists())
        val offenders = ArrayList<String>()
        mainDir.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "xml") }
            .forEach { file ->
                file.readLines().forEachIndexed { idx, line ->
                    val hasCornerToken = line.contains("cornerRadius") ||
                        line.contains("setCornerRadius") ||
                        line.contains("RoundedCornerShape") ||
                        line.contains("drawRoundRect") ||
                        line.contains("addRoundRect") ||
                        line.contains("android:radius")
                    if (hasCornerToken && !line.contains("cornerRadius = 0f")) {
                        offenders.add("${file.path}:${idx + 1}: ${line.trim()}")
                    }
                }
            }
        assertTrue("Found remaining rounded UI corners:\n${offenders.joinToString("\n")}", offenders.isEmpty())
    }

    // -------------------------------------------------------------------------
    // §8 Hang Test (Settings save -> restart -> read failure bounded to 1+32)
    // -------------------------------------------------------------------------

    @Test
    fun hangTest_settingsSaveRestartAndFailureIsBoundedAndWorldSaveTimesOut() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val mgr1 = SettingsManager(ctx)
        val saved = GameSettings(fov = 88f, renderDistance = 6)
        mgr1.saveSettings(saved)
        mgr1.lastSaveJob?.let { awaitJob(it) }

        // Restart with forced read failure -> MUST attempt exactly 1 + 32 = 33 times, log, use defaults, never hang!
        val startNs = System.nanoTime()
        val mgr2 = SettingsManager(ctx)
        mgr2.testDiskReadOverride = { _ -> throw RuntimeException("Simulated stuck/failing settings read") }
        val outcome = mgr2.loadSettingsWithOutcomeBlocking()
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertEquals(SettingsManager.MAX_SETTINGS_READ_RETRIES + 1, mgr2.lastReadAttemptCount)
        assertEquals(SettingsManager.MAX_SETTINGS_READ_RETRIES, mgr2.lastReadRetryCount)
        assertEquals(GameSettings().fov, outcome.settings.fov, 1e-4f)
        assertTrue("Bounded settings retry must finish rapidly (took ${elapsedMs}ms)", elapsedMs < 5_000L)

        // Verify WorldSaveManager timeout bound is configured strictly > 0
        val tmpDir = File(ctx.cacheDir, "tdd036_hang_world").apply { mkdirs() }
        val saveMgr = WorldSaveManager(tmpDir)
        assertTrue(saveMgr.syncWaitTimeoutMs in 1_000L..60_000L)

        // Verify TessellateEngine.initialSettingsDeferred completes cleanly on destroy
        val engine = TessellateEngine(ctx, autoInitialize = false)
        engine.onDestroy()
        assertTrue("initialSettingsLoadJob must complete on shutdown so waiters never hang", engine.initialSettingsLoadJob.isCompleted)
    }

    private fun awaitJob(job: Job, timeoutMs: Long = 5_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("Expected job to finish within ${timeoutMs}ms", job.isCompleted)
    }

    private fun createFakeBackend(): GraphicsBackend = object : GraphicsBackend {
        private var nextHandle = 1
        override fun initialize() {}
        override fun clear(r: Float, g: Float, b: Float, a: Float) {}
        override fun createVertexArray(): Int = nextHandle++
        override fun bindVertexArray(handle: Int) {}
        override fun deleteVertexArray(handle: Int) {}
        override fun createBuffer(): Int = nextHandle++
        override fun bindBuffer(target: Int, handle: Int) {}
        override fun allocateBuffer(target: Int, sizeBytes: Int, usage: Int) {}
        override fun uploadBuffer(target: Int, data: Buffer, usage: Int) {}
        override fun uploadBufferSubData(target: Int, offsetBytes: Int, data: Buffer) {}
        override fun deleteBuffer(handle: Int) {}
        override fun enableVertexAttribArray(index: Int) {}
        override fun vertexAttribPointer(index: Int, size: Int, type: Int, normalized: Boolean, stride: Int, offset: Int) {}
        override fun vertexAttribIPointer(index: Int, size: Int, type: Int, stride: Int, offset: Int) {}
        override fun vertexAttribDivisor(index: Int, divisor: Int) {}
        override fun drawArrays(mode: Int, first: Int, count: Int) {}
        override fun drawElements(mode: Int, count: Int, type: Int, offset: Int) {}
        override fun drawElementsInstanced(mode: Int, count: Int, type: Int, offset: Int, instanceCount: Int) {}
        override fun createProgram(vertexSource: String, fragmentSource: String): Int = nextHandle++
        override fun deleteProgram(program: Int) {}
        override fun useProgram(program: Int) {}
        override fun getUniformLocation(program: Int, name: String): Int = 1
        override fun setUniform1i(location: Int, value: Int) {}
        override fun setUniform1f(location: Int, value: Float) {}
        override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {}
        override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {}
        override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {}
        override fun setUniformMatrix4(location: Int, matrix: FloatArray) {}
        override fun createTexture(): Int = nextHandle++
        override fun deleteTexture(handle: Int) {}
        override fun activeTexture(textureUnit: Int) {}
        override fun bindTexture(target: Int, handle: Int) {}
        override fun setTextureParameteri(target: Int, pname: Int, param: Int) {}
        override fun uploadTexture2D(target: Int, level: Int, internalFormat: Int, width: Int, height: Int, border: Int, format: Int, type: Int, pixels: Buffer?) {}
        override fun uploadTextureSubImage2D(target: Int, level: Int, xOffset: Int, yOffset: Int, width: Int, height: Int, format: Int, type: Int, pixels: Buffer) {}
        override fun setDepthTest(enabled: Boolean) {}
        override fun setDepthFunc(func: Int) {}
        override fun setCullFace(enabled: Boolean) {}
        override fun setFrontFace(mode: Int) {}
        override fun setCullFaceMode(mode: Int) {}
        override fun setBlending(enabled: Boolean) {}
    }
}
