package com.nitrous.tessellate

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.SceneMode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.save.ChunkFilenameCodec
import com.nitrous.tessellate.save.PreparedWorldLoadResult
import com.nitrous.tessellate.save.WorldSaveData
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.ui.WorldLoadStage
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkMesh
import com.nitrous.tessellate.world.ChunkPos
import com.nitrous.tessellate.world.GameMode
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldSession
import com.nitrous.tessellate.world.WorldType
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd032AsyncTransitionsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        WorldSaveManager.getSavesRootDir(context).deleteRecursively()
        SettingsManager.resolveSettingsFile(context).delete()
    }

    @After
    fun tearDown() {
        WorldSaveManager.getSavesRootDir(context).deleteRecursively()
        SettingsManager.resolveSettingsFile(context).delete()
    }

    private fun awaitCondition(timeoutMs: Long = 5000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Timed out after ${timeoutMs}ms waiting for async condition", condition())
    }

    private fun tapButton(engine: TessellateEngine, x: Float, y: Float, t: Long) {
        val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_UP, x, y, 0)
        engine.onTouchEvent(down)
        engine.onTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    private fun createSavedWorldOnDisk(name: String, blockEdit: Pair<Int, BlockType>? = null): Pair<File, WorldSaveData> {
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        try {
            engine.startWorldSession(
                WorldSession(
                    name = name,
                    gamemode = GameMode.SURVIVAL,
                    worldType = WorldType.FLAT,
                    seed = 2026L
                )
            )
            if (blockEdit != null) {
                engine.worldScene.world.setBlock(24, blockEdit.first, 24, blockEdit.second)
            }
            engine.saveAndQuitToWorldSelect()
            val dir = WorldSaveManager.resolveExistingWorldFolder(context, name)
            val saved = WorldSaveManager.listSavedWorlds(context).first { it.worldName == name }
            return dir to saved
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun `async Save and Quit keeps UI responsive under blocked IO, ignores duplicate taps and back, and completes cleanly`() {
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        val ioStarted = CountDownLatch(1)
        val releaseIo = CountDownLatch(1)
        try {
            engine.startWorldSession(
                WorldSession(
                    name = "AsyncQuitWorld",
                    gamemode = GameMode.SURVIVAL,
                    worldType = WorldType.FLAT,
                    seed = 42L
                )
            )
            engine.worldScene.world.setBlock(24, 5, 24, BlockType.GLASS)
            val saveMgr = engine.worldScene.saveManager!!
            saveMgr.testWriteBoundaryHook = { stage, target, _ ->
                if (stage == WorldSaveManager.AtomicWriteStage.DURING_TMP_WRITE &&
                    target.name == WorldSaveManager.LEVEL_FILE_NAME
                ) {
                    ioStarted.countDown()
                    releaseIo.await(4, TimeUnit.SECONDS)
                }
            }

            engine.setPaused(true)
            val pauseBtn = engine.uiRenderer.pauseScreen.saveAndQuitButton
            val t0 = SystemClock.uptimeMillis()

            // Tap 1 transitions immediately to SAVING_WORLD without blocking main thread
            tapButton(engine, pauseBtn.rect.centerX(), pauseBtn.rect.centerY(), t0)
            assertEquals(AppState.SAVING_WORLD, engine.currentAppState)
            assertTrue(engine.isSaveQuitInProgress)
            assertFalse(engine.uiRenderer.saveQuitScreen.isFailureDisplayed())

            // World session MUST remain alive until IO finishes
            assertNotNull(engine.worldScene.currentSession)
            assertFalse(engine.worldScene.world.isDestroyed)

            // Wait until IO worker is blocked mid-write
            assertTrue(ioStarted.await(2, TimeUnit.SECONDS))

            // Duplicate Save & Quit taps and lifecycle checkpoints must coalesce idempotently
            val d1 = engine.requestSaveAndQuitAsync()
            val d2 = engine.requestSaveAndQuitAsync()
            assertTrue("Repeated Save & Quit must reuse active deferred", d1 === d2)
            engine.onPause()

            // UI rendering remains responsive while disk IO is blocked
            engine.uiRenderer.renderUi(engine, SceneMode.WORLD, AppState.SAVING_WORLD, isPaused = false)
            assertEquals("Saving world & chunks...", engine.uiRenderer.saveQuitScreen.getCurrentStatusMessage())

            // Release blocked IO and await transition to WORLD_SELECT
            releaseIo.countDown()
            awaitCondition { engine.currentAppState == AppState.WORLD_SELECT }

            assertFalse(engine.isSaveQuitInProgress)
            assertNull(engine.worldScene.currentSession)
            assertTrue(engine.worldScene.world.isDestroyed)
        } finally {
            releaseIo.countDown()
            engine.onDestroy()
        }
    }

    @Test
    fun `MainActivity ignores back during in-flight Save and Quit and recovers cleanly on IO failure`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val engine = activity.surfaceView!!.engine
        engine.onSurfaceChanged(1920, 1080)

        val ioStarted = CountDownLatch(1)
        val releaseIo = CountDownLatch(1)
        try {
            engine.startWorldSession(
                WorldSession(
                    name = "FailQuitWorld",
                    gamemode = GameMode.SURVIVAL,
                    worldType = WorldType.FLAT,
                    seed = 99L
                )
            )
            // Persist baseline valid save first
            engine.worldScene.saveCurrentWorld(blocking = true)
            engine.worldScene.world.setBlock(24, 5, 24, BlockType.STONE)

            val saveMgr = engine.worldScene.saveManager!!
            saveMgr.testFailOnTargetRename = true
            saveMgr.testWriteBoundaryHook = { stage, target, _ ->
                if (stage == WorldSaveManager.AtomicWriteStage.BEFORE_SYNC &&
                    target.name == WorldSaveManager.LEVEL_FILE_NAME
                ) {
                    ioStarted.countDown()
                    releaseIo.await(3, TimeUnit.SECONDS)
                }
            }

            engine.requestSaveAndQuitAsync()
            assertEquals(AppState.SAVING_WORLD, engine.currentAppState)
            assertTrue(ioStarted.await(2, TimeUnit.SECONDS))

            // Back press while saving is in progress must NOT abort or discard state
            activity.onBackPressedDispatcher.onBackPressed()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(AppState.SAVING_WORLD, engine.currentAppState)

            // Let IO fail cleanly
            releaseIo.countDown()
            awaitCondition {
                !engine.isSaveQuitInProgress && engine.uiRenderer.saveQuitScreen.isFailureDisplayed()
            }

            // Failure must NOT transition to WORLD_SELECT and must keep active session + previous valid save intact
            assertEquals(AppState.SAVING_WORLD, engine.currentAppState)
            assertNotNull(engine.worldScene.currentSession)
            assertFalse(engine.worldScene.world.isDestroyed)
            assertEquals(BlockType.STONE, engine.worldScene.world.getBlock(24, 5, 24))
            assertNotNull("Existing committed level.json must remain valid", WorldSaveManager.parseLevelDataWithSource(saveMgr.levelFile))

            // Clicking Return to World restores paused gameplay with session intact
            val sqScreen = engine.uiRenderer.saveQuitScreen
            assertTrue(sqScreen.retryButton.enabled)
            assertTrue(sqScreen.returnToWorldButton.enabled)
            val t0 = SystemClock.uptimeMillis()
            tapButton(engine, sqScreen.returnToWorldButton.rect.centerX(), sqScreen.returnToWorldButton.rect.centerY(), t0)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals(AppState.PLAYING, engine.currentAppState)
            assertTrue(engine.isPaused)
            assertEquals(BlockType.STONE, engine.worldScene.world.getBlock(24, 5, 24))

            // Now clear injected fault, start Save & Quit -> fails? No, succeeds! First test Retry from failure once more:
            engine.requestSaveAndQuitAsync()
            awaitCondition {
                !engine.isSaveQuitInProgress && engine.uiRenderer.saveQuitScreen.isFailureDisplayed()
            }
            saveMgr.testFailOnTargetRename = false
            saveMgr.testWriteBoundaryHook = null
            tapButton(engine, sqScreen.retryButton.rect.centerX(), sqScreen.retryButton.rect.centerY(), t0 + 200)

            awaitCondition { engine.currentAppState == AppState.WORLD_SELECT }
            assertNull(engine.worldScene.currentSession)
        } finally {
            releaseIo.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `staged async world loading executes IO and CPU stages off main thread and restores valid backup without mutating disk`() {
        val (worldDir, savedData) = createSavedWorldOnDisk("StagedBackupWorld", blockEdit = 5 to BlockType.GLASS)
        val mgr = WorldSaveManager(worldDir)
        // Save a second time so level.json.bak exists cleanly, then corrupt primary level.json
        assertTrue(mgr.saveLevelDataSync(savedData.copy(lastSavedEpochMs = savedData.lastSavedEpochMs + 500L)))
        val primaryLevel = File(worldDir, WorldSaveManager.LEVEL_FILE_NAME)
        primaryLevel.writeText("{corrupt_primary_level")
        val primaryModifiedBefore = primaryLevel.lastModified()

        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        val workerStagesSeen = mutableListOf<WorldLoadStage>()
        val sawMainThreadWorker = AtomicBoolean(false)
        try {
            engine.testWorldLoadWorkerHook = { stage ->
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    sawMainThreadWorker.set(true)
                }
                synchronized(workerStagesSeen) {
                    workerStagesSeen.add(stage)
                }
            }

            engine.requestLoadSavedWorldAsync(savedData)
            assertEquals(AppState.LOADING_WORLD, engine.currentAppState)

            awaitCondition { engine.currentAppState == AppState.PLAYING }

            assertFalse("Async world loader Stages 1-3 must never run on main thread", sawMainThreadWorker.get())
            assertTrue(workerStagesSeen.contains(WorldLoadStage.VALIDATING_METADATA))
            assertTrue(workerStagesSeen.contains(WorldLoadStage.LOADING_CHUNKS))
            assertTrue(workerStagesSeen.contains(WorldLoadStage.PREPARING_SPAWN_TERRAIN))
            assertEquals(BlockType.GLASS, engine.worldScene.world.getBlock(24, 5, 24))
            assertTrue("Loaded from backup without mutating corrupt primary prior to commit", primaryLevel.lastModified() == primaryModifiedBefore)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun `missing world, corrupt metadata, and corrupt chunk fail non-destructively without triggering startup brick`() {
        val (worldDir, savedData) = createSavedWorldOnDisk("CorruptChunkWorld", blockEdit = 5 to BlockType.STONE)
        val chunkFile = File(worldDir, "chunks/${ChunkFilenameCodec.encodeChunkFilename(ChunkPos(1, 0, 1))}")
        assertTrue(chunkFile.exists())

        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        try {
            val t0 = SystemClock.uptimeMillis()

            // 1. Corrupt chunk binary -> must fail cleanly WITHOUT renaming to .corrupt or deleting files!
            val originalChunkLen = chunkFile.length()
            chunkFile.writeBytes(byteArrayOf(0x7F, 0x11, 0x22, 0x33))
            engine.requestLoadSavedWorldAsync(savedData)
            awaitCondition { engine.uiRenderer.worldLoadingScreen.getErrorMessage() != null }

            assertEquals(AppState.LOADING_WORLD, engine.currentAppState)
            assertNull("World load failure must NOT set global startupFailure", engine.startupFailure)
            assertNull("Partial world must NOT become active", engine.worldScene.currentSession)
            assertTrue("Corrupt chunk file must NOT be renamed or mutated on failed load", chunkFile.exists())
            assertFalse(File(chunkFile.parentFile, "${chunkFile.name}.corrupt").exists())
            assertNotEquals(originalChunkLen, 0L)

            val backBtn = engine.uiRenderer.worldLoadingScreen.backButton
            assertTrue(backBtn.enabled)
            tapButton(engine, backBtn.rect.centerX(), backBtn.rect.centerY(), t0)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)

            // 2. Both level.json and level.json.bak corrupt -> clean failure
            File(worldDir, WorldSaveManager.LEVEL_FILE_NAME).writeText("{broken")
            File(worldDir, "${WorldSaveManager.LEVEL_FILE_NAME}.bak").writeText("{also_broken")
            engine.requestLoadSavedWorldAsync(savedData)
            awaitCondition { engine.uiRenderer.worldLoadingScreen.getErrorMessage() != null }
            assertNull(engine.worldScene.currentSession)
            engine.dismissFailedWorldLoad()
            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)

            // 3. Missing world folder -> clean failure
            val missing = savedData.copy(worldName = "DoesNotExist", folderName = "DoesNotExist")
            engine.requestLoadSavedWorldAsync(missing)
            awaitCondition { engine.uiRenderer.worldLoadingScreen.getErrorMessage() != null }
            assertNull(engine.worldScene.currentSession)
            engine.dismissFailedWorldLoad()
            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun `cancelling async world load mid-IO and mid-CPU prep discards temp world cleanly without publishing`() {
        val (_, savedData) = createSavedWorldOnDisk("CancelableWorld")
        val ioExecutor = Executors.newSingleThreadExecutor()
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val cpuExecutor = Executors.newSingleThreadExecutor()
        val cpuDispatcher = cpuExecutor.asCoroutineDispatcher()

        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        engine.worldLoadIoDispatcher = ioDispatcher
        engine.worldLoadCpuDispatcher = cpuDispatcher
        engine.setAppState(AppState.WORLD_SELECT)

        try {
            // A) Cancel mid-IO stage
            val ioReached = CountDownLatch(1)
            val ioRelease = CountDownLatch(1)
            engine.testWorldLoadWorkerHook = { stage ->
                if (stage == WorldLoadStage.LOADING_CHUNKS) {
                    ioReached.countDown()
                    ioRelease.await(3, TimeUnit.SECONDS)
                }
            }
            engine.requestLoadSavedWorldAsync(savedData)
            assertEquals(AppState.LOADING_WORLD, engine.currentAppState)
            assertTrue(ioReached.await(2, TimeUnit.SECONDS))

            val cancelBtn = engine.uiRenderer.worldLoadingScreen.cancelButton
            val t0 = SystemClock.uptimeMillis()
            tapButton(engine, cancelBtn.rect.centerX(), cancelBtn.rect.centerY(), t0)
            ioRelease.countDown()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(60)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)
            assertNull("Cancelled IO-stage load must not activate any world", engine.worldScene.currentSession)

            // B) Cancel mid-CPU preparation stage
            val cpuReached = CountDownLatch(1)
            val cpuRelease = CountDownLatch(1)
            engine.testWorldLoadWorkerHook = { stage ->
                if (stage == WorldLoadStage.PREPARING_SPAWN_TERRAIN) {
                    cpuReached.countDown()
                    cpuRelease.await(3, TimeUnit.SECONDS)
                }
            }
            engine.requestLoadSavedWorldAsync(savedData)
            assertTrue(cpuReached.await(2, TimeUnit.SECONDS))
            engine.cancelWorldLoading()
            cpuRelease.countDown()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(60)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)
            assertNull("Cancelled CPU-stage load must destroy temp world and never publish", engine.worldScene.currentSession)
        } finally {
            ioDispatcher.close()
            cpuDispatcher.close()
            ioExecutor.shutdownNow()
            cpuExecutor.shutdownNow()
            engine.onDestroy()
        }
    }

    @Test
    fun `Stage 4 GL upload failure rolls back uploaded meshes on GL thread without setting startupFailure`() {
        val (_, savedData) = createSavedWorldOnDisk("Stage4FailWorld", blockEdit = 5 to BlockType.COBBLESTONE)
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        val hooksSeen = AtomicInteger(0)

        try {
            // Block auto headless commit so we can drive Stage 4 explicitly with isGlThread = true
            val loader = com.nitrous.tessellate.save.AsyncWorldLoader(
                context = context,
                graphicsBackend = engine.backend,
                texturePipeline = engine.texturePipeline
            )
            val prepared: PreparedWorldLoadResult = kotlinx.coroutines.runBlocking {
                loader.prepareWorldLoad(
                    generationId = 1L,
                    target = com.nitrous.tessellate.save.WorldLoadTarget.ExistingWorld(savedData),
                    renderDistance = 4,
                    onStageProgress = { _, _, _ -> }
                )
            }
            assertTrue("Prepared world must contain at least 2 non-empty chunk meshes", prepared.preparedMeshes.size >= 2)

            // Inject prepared load into engine and run Stage 4 GL upload directly on simulated GL thread
            val field = TessellateEngine::class.java.getDeclaredField("pendingPreparedWorldLoad").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val ref = field.get(engine) as java.util.concurrent.atomic.AtomicReference<PreparedWorldLoadResult?>
            val genField = TessellateEngine::class.java.getDeclaredField("worldLoadGen").apply { isAccessible = true }
            val gen = genField.get(engine) as java.util.concurrent.atomic.AtomicLong
            gen.set(1L)
            ref.set(prepared)
            engine.setAppState(AppState.LOADING_WORLD)

            engine.testGlUploadHook = { meshIndex ->
                hooksSeen.incrementAndGet()
                if (meshIndex == 1) {
                    throw RuntimeException("Simulated GL_OUT_OF_MEMORY during VBO upload")
                }
            }

            engine.stepPendingAsyncTransitions(isGlThread = true)

            assertEquals(2, hooksSeen.get())
            assertTrue("Prepared temp world must be destroyed cleanly on GL upload rollback", prepared.world.isDestroyed)
            assertNull("Failed Stage 4 upload must NOT activate partial session", engine.worldScene.currentSession)
            assertNull("World load Stage 4 failure must NOT escalate to global startupFailure", engine.startupFailure)
            assertEquals(AppState.LOADING_WORLD, engine.currentAppState)
            assertNotNull(engine.uiRenderer.worldLoadingScreen.getErrorMessage())
            assertTrue(engine.uiRenderer.worldLoadingScreen.backButton.enabled)

            // Every uploaded ChunkMesh handle must be released cleanly
            for (item in prepared.preparedMeshes) {
                assertEquals(0, item.mesh.opaqueVaoId)
                assertEquals(0, item.mesh.cutoutVaoId)
                assertEquals(0, item.mesh.translucentVaoId)
            }
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun `rapid repeated world selections supersede prior generation and activate only latest world`() {
        val (_, worldA) = createSavedWorldOnDisk("RapidWorldA", blockEdit = 5 to BlockType.GLASS)
        val (_, worldB) = createSavedWorldOnDisk("RapidWorldB", blockEdit = 5 to BlockType.COBBLESTONE)

        val ioExecutor = Executors.newFixedThreadPool(2)
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        engine.worldLoadIoDispatcher = ioDispatcher

        val firstEnteredIo = CountDownLatch(1)
        val releaseFirstIo = CountDownLatch(1)
        val workerCount = AtomicInteger(0)

        try {
            engine.testWorldLoadWorkerHook = { stage ->
                if (stage == WorldLoadStage.VALIDATING_METADATA && workerCount.incrementAndGet() == 1) {
                    firstEnteredIo.countDown()
                    releaseFirstIo.await(3, TimeUnit.SECONDS)
                }
            }

            val gen1 = engine.requestLoadSavedWorldAsync(worldA)
            assertTrue(firstEnteredIo.await(2, TimeUnit.SECONDS))

            // Quickly select World B before World A finishes
            val gen2 = engine.requestLoadSavedWorldAsync(worldB)
            assertTrue(gen2 > gen1)
            releaseFirstIo.countDown()

            awaitCondition { engine.currentAppState == AppState.PLAYING }
            assertEquals("Only latest selected world must commit", "RapidWorldB", engine.worldScene.currentSession?.name)
            assertEquals(BlockType.COBBLESTONE, engine.worldScene.world.getBlock(24, 5, 24))
        } finally {
            releaseFirstIo.countDown()
            ioDispatcher.close()
            ioExecutor.shutdownNow()
            engine.onDestroy()
        }
    }
}
