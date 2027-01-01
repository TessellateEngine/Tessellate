package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.IGraphicsRuntime
import com.nitrous.tessellate.core.ITexturePipeline
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.Camera
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.texture.TextureConstants
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.ui.BitmapFontRenderer
import com.nitrous.tessellate.ui.TexturedUiRenderer
import com.nitrous.tessellate.watchdog.RecoveryAction
import com.nitrous.tessellate.watchdog.SafeModeConfig
import com.nitrous.tessellate.watchdog.StartupFailureCategory
import com.nitrous.tessellate.watchdog.StartupStage
import com.nitrous.tessellate.watchdog.WatchdogIssue
import com.nitrous.tessellate.watchdog.WatchdogIssueKind
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.ChunkMesh
import com.nitrous.tessellate.world.NativeBufferPool
import com.nitrous.tessellate.world.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.Buffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * TDD-036.6 on-device replica regression tests:
 * - Normal boot, SafeMode boot, and all 8 SafeMode toggles (individually & combined)
 * - Watchdog recovery does not deadlock the Main UI thread on startupLock contention
 * - NativeBufferPool capacity ordering, burst uploads on a single frame, and exception-path release
 * - Off-GL-thread BitmapFontRenderer reload never deletes/creates GL textures off-thread
 * - Cold SafeMode boot preserves non-zero font texture handle, glyphs, and emitted text draw quads
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0366RegressionTest {

    private class ThreadTrackingMockBackend(
        var expectedGlThread: Thread? = null,
        var failNextBufferUpload: Boolean = false
    ) : GraphicsBackend {
        private val nextId = AtomicInteger(1)
        val createTextureCalls = AtomicInteger(0)
        val deleteTextureCalls = AtomicInteger(0)
        val offThreadTextureCalls = AtomicInteger(0)
        val drawElementsCalls = AtomicInteger(0)
        val uploadTextureCalls = AtomicInteger(0)
        val textureHandlesUsedInDraw = mutableSetOf<Int>()
        @Volatile
        var boundTextureHandle: Int = 0
        @Volatile
        var extensions: String? = "GL_EXT_texture_filter_anisotropic"

        private fun recordTextureThreadCheck() {
            val owner = expectedGlThread
            if (owner != null && Thread.currentThread() !== owner) {
                offThreadTextureCalls.incrementAndGet()
            }
        }

        override fun initialize() {}
        override fun clear(r: Float, g: Float, b: Float, a: Float) {}
        override fun createVertexArray(): Int = nextId.getAndIncrement()
        override fun bindVertexArray(handle: Int) {}
        override fun deleteVertexArray(handle: Int) {}
        override fun createBuffer(): Int = nextId.getAndIncrement()
        override fun bindBuffer(target: Int, handle: Int) {}
        override fun allocateBuffer(target: Int, sizeBytes: Int, usage: Int) {}
        override fun uploadBuffer(target: Int, data: Buffer, usage: Int) {
            if (failNextBufferUpload) {
                failNextBufferUpload = false
                throw RuntimeException("Simulated GL upload failure")
            }
        }
        override fun uploadBufferSubData(target: Int, offsetBytes: Int, data: Buffer) {
            if (failNextBufferUpload) {
                failNextBufferUpload = false
                throw RuntimeException("Simulated GL sub-data failure")
            }
        }
        override fun deleteBuffer(handle: Int) {}
        override fun enableVertexAttribArray(index: Int) {}
        override fun vertexAttribPointer(index: Int, size: Int, type: Int, normalized: Boolean, stride: Int, offset: Int) {}
        override fun vertexAttribIPointer(index: Int, size: Int, type: Int, stride: Int, offset: Int) {}
        override fun vertexAttribDivisor(index: Int, divisor: Int) {}
        override fun drawArrays(mode: Int, first: Int, count: Int) {}
        override fun drawElements(mode: Int, count: Int, type: Int, offset: Int) {
            drawElementsCalls.incrementAndGet()
            if (boundTextureHandle != 0) {
                synchronized(textureHandlesUsedInDraw) {
                    textureHandlesUsedInDraw.add(boundTextureHandle)
                }
            }
        }
        override fun drawElementsInstanced(mode: Int, count: Int, type: Int, offset: Int, instanceCount: Int) {}
        override fun createProgram(vertexSource: String, fragmentSource: String): Int = nextId.getAndIncrement()
        override fun deleteProgram(program: Int) {}
        override fun useProgram(program: Int) {}
        override fun getUniformLocation(program: Int, name: String): Int = 1
        override fun setUniform1i(location: Int, value: Int) {}
        override fun setUniform1f(location: Int, value: Float) {}
        override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {}
        override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {}
        override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {}
        override fun setUniformMatrix4(location: Int, matrix: FloatArray) {}
        override fun createTexture(): Int {
            recordTextureThreadCheck()
            createTextureCalls.incrementAndGet()
            return nextId.getAndIncrement()
        }
        override fun deleteTexture(handle: Int) {
            recordTextureThreadCheck()
            deleteTextureCalls.incrementAndGet()
        }
        override fun activeTexture(textureUnit: Int) {}
        override fun bindTexture(target: Int, handle: Int) {
            boundTextureHandle = handle
        }
        override fun setTextureParameteri(target: Int, pname: Int, param: Int) {}
        override fun uploadTexture2D(
            target: Int,
            level: Int,
            internalFormat: Int,
            width: Int,
            height: Int,
            border: Int,
            format: Int,
            type: Int,
            pixels: Buffer?
        ) {
            recordTextureThreadCheck()
            uploadTextureCalls.incrementAndGet()
        }
        override fun uploadTextureSubImage2D(
            target: Int,
            level: Int,
            xOffset: Int,
            yOffset: Int,
            width: Int,
            height: Int,
            format: Int,
            type: Int,
            pixels: Buffer
        ) {
            recordTextureThreadCheck()
        }
        override fun queryExtensions(): String? = extensions
        override fun setDepthTest(enabled: Boolean) {}
        override fun setDepthFunc(func: Int) {}
        override fun setCullFace(enabled: Boolean) {}
        override fun setFrontFace(mode: Int) {}
        override fun setCullFaceMode(mode: Int) {}
        override fun setBlending(enabled: Boolean) {}
    }

    private fun createMockRuntime(
        mockBackend: GraphicsBackend,
        pipeline: ITexturePipeline,
        camera: Camera
    ): IGraphicsRuntime = object : IGraphicsRuntime {
        override val backend: GraphicsBackend = mockBackend
        override val texturePipeline: ITexturePipeline = pipeline
        override val camera: Camera = camera
        override fun onSurfaceCreated() {}
        override fun onSurfaceChanged(width: Int, height: Int) {}
        override fun onDrawFrame() {}
        override fun onPause() {}
        override fun onResume() {}
        override fun onDestroy() {}
    }

    @Test
    fun normalAndAllSafeModeTogglesBootCleanlyAndRenderText() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val configs = listOf(
            "normal" to SafeModeConfig(enabled = false),
            "safe_all" to SafeModeConfig(enabled = true),
            "safe_astc" to SafeModeConfig(
                enabled = true,
                disableAstcTextures = true,
                disableMipmapping = false,
                disableAnisotropicFiltering = false,
                disableParallelMeshing = false,
                disableAsyncMeshPrebuild = false,
                disableNanoTimeProfiler = false,
                bypassUserUiOverrides = false,
                skipModsOnBoot = false
            ),
            "safe_mipmap" to SafeModeConfig(
                enabled = true,
                disableAstcTextures = false,
                disableMipmapping = true,
                disableAnisotropicFiltering = false,
                disableParallelMeshing = false,
                disableAsyncMeshPrebuild = false,
                disableNanoTimeProfiler = false,
                bypassUserUiOverrides = false,
                skipModsOnBoot = false
            ),
            "safe_aniso" to SafeModeConfig(
                enabled = true,
                disableAstcTextures = false,
                disableMipmapping = false,
                disableAnisotropicFiltering = true,
                disableParallelMeshing = false,
                disableAsyncMeshPrebuild = false,
                disableNanoTimeProfiler = false,
                bypassUserUiOverrides = false,
                skipModsOnBoot = false
            ),
            "safe_parallel" to SafeModeConfig(
                enabled = true,
                disableAstcTextures = false,
                disableMipmapping = false,
                disableAnisotropicFiltering = false,
                disableParallelMeshing = true,
                disableAsyncMeshPrebuild = false,
                disableNanoTimeProfiler = false,
                bypassUserUiOverrides = false,
                skipModsOnBoot = false
            ),
            "safe_prebuild" to SafeModeConfig(
                enabled = true,
                disableAstcTextures = false,
                disableMipmapping = false,
                disableAnisotropicFiltering = false,
                disableParallelMeshing = false,
                disableAsyncMeshPrebuild = true,
                disableNanoTimeProfiler = false,
                bypassUserUiOverrides = false,
                skipModsOnBoot = false
            ),
            "safe_profiler" to SafeModeConfig(
                enabled = true,
                disableAstcTextures = false,
                disableMipmapping = false,
                disableAnisotropicFiltering = false,
                disableParallelMeshing = false,
                disableAsyncMeshPrebuild = false,
                disableNanoTimeProfiler = true,
                bypassUserUiOverrides = false,
                skipModsOnBoot = false
            ),
            "safe_ui_overrides" to SafeModeConfig(
                enabled = true,
                disableAstcTextures = false,
                disableMipmapping = false,
                disableAnisotropicFiltering = false,
                disableParallelMeshing = false,
                disableAsyncMeshPrebuild = false,
                disableNanoTimeProfiler = false,
                bypassUserUiOverrides = true,
                skipModsOnBoot = false
            ),
            "safe_mods" to SafeModeConfig(
                enabled = true,
                disableAstcTextures = false,
                disableMipmapping = false,
                disableAnisotropicFiltering = false,
                disableParallelMeshing = false,
                disableAsyncMeshPrebuild = false,
                disableNanoTimeProfiler = false,
                bypassUserUiOverrides = false,
                skipModsOnBoot = true
            )
        )

        for ((label, cfg) in configs) {
            val mockBackend = ThreadTrackingMockBackend(expectedGlThread = Thread.currentThread())
            val engine = TessellateEngine(context, autoInitialize = false)
            val mockPipeline = TexturePipeline(context, graphicsBackend = mockBackend)
            val mockUi = TexturedUiRenderer(context, engine, graphicsBackend = mockBackend)
            try {
                val initResult = engine.initializeStartup(cfg)
                assertTrue("Startup failed for $label: ${initResult.exceptionOrNull()}", initResult.isSuccess)
                assertTrue("Engine failed to mark startup initialized for $label", engine.isStartupInitialized)

                // Mirror onSurfaceCreated texture & UI init order on GL thread
                mockPipeline.mipmappingEnabled = engine.texturePipeline.mipmappingEnabled
                mockPipeline.anisotropicFilteringEnabled = engine.texturePipeline.anisotropicFilteringEnabled
                mockPipeline.allowAstcTextures = engine.texturePipeline.allowAstcTextures
                mockPipeline.initGl(buildAtlasNow = false)
                for (id in TextureConstants.ALL_ASSET_IDS) {
                    mockPipeline.loadTexture(id, TextureConstants.getAssetPath(id))
                }
                mockPipeline.buildAtlas()

                mockUi.initGl()
                mockUi.onSurfaceChanged(1280, 720)
                val runtime = createMockRuntime(mockBackend, mockPipeline, engine.camera)
                mockUi.renderUi(runtime, engine.currentSceneMode, engine.currentAppState, isPaused = false)

                assertTrue(
                    "Font texture handle missing for $label",
                    mockUi.bitmapFontRenderer.fontTextureHandle != 0
                )
                assertTrue(
                    "Font glyphs empty for $label",
                    mockUi.bitmapFontRenderer.getLoadedGlyphCount() > 0
                )
                assertTrue(
                    "Main menu emitted zero UI quads for $label",
                    mockUi.uiBatchRenderer.lastFrameBatchedQuadCount > 0
                )
                assertTrue(
                    "Font texture handle was never bound in a draw call for $label",
                    mockUi.bitmapFontRenderer.fontTextureHandle in mockBackend.textureHandlesUsedInDraw
                )
                assertEquals(
                    "Unexpected off-thread texture call during $label",
                    0,
                    mockBackend.offThreadTextureCalls.get()
                )
            } finally {
                mockUi.release()
                mockPipeline.release()
                engine.onDestroy()
            }
        }
    }

    @Test
    fun offThreadFontReloadDefersGlUploadAndInvalidatesReplay() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val mockBackend = ThreadTrackingMockBackend(expectedGlThread = Thread.currentThread())
        val engine = TessellateEngine(context, autoInitialize = false)
        val mockPipeline = TexturePipeline(context, graphicsBackend = mockBackend)
        val mockUi = TexturedUiRenderer(context, engine, graphicsBackend = mockBackend)
        try {
            assertTrue(engine.initializeStartup(SafeModeConfig(enabled = false)).isSuccess)
            mockPipeline.initGl(buildAtlasNow = true)
            mockUi.initGl()
            mockUi.onSurfaceChanged(1280, 720)
            val runtime = createMockRuntime(mockBackend, mockPipeline, engine.camera)
            mockUi.renderUi(runtime, engine.currentSceneMode, engine.currentAppState, isPaused = false)

            val initialFontHandle = mockUi.bitmapFontRenderer.fontTextureHandle
            assertTrue(initialFontHandle != 0)
            val offThreadErr = AtomicReference<Throwable?>(null)
            val bgThread = Thread({
                try {
                    mockUi.reloadUiLayout(bypassUserOverrides = true)
                } catch (t: Throwable) {
                    offThreadErr.set(t)
                }
            }, "Test-MainThreadStandIn")
            bgThread.start()
            bgThread.join(5_000)
            assertFalse("Off-thread reloadUiLayout timed out", bgThread.isAlive)
            assertEquals("Off-thread reloadUiLayout threw", null, offThreadErr.get())

            // Must NOT have called deleteTexture/createTexture off the GL thread
            assertEquals(0, mockBackend.offThreadTextureCalls.get())
            assertTrue(
                "Expected fontTextureHandle to stay valid while reload is deferred",
                mockUi.bitmapFontRenderer.fontTextureHandle != 0
            )
            assertTrue(
                "Expected pendingGlReload to be queued after off-thread reload",
                mockUi.bitmapFontRenderer.pendingGlReload
            )

            // Next GL frame flushes the deferred font reload cleanly
            mockUi.renderUi(runtime, engine.currentSceneMode, engine.currentAppState, isPaused = false)
            assertFalse(mockUi.bitmapFontRenderer.pendingGlReload)
            assertTrue(mockUi.bitmapFontRenderer.fontTextureHandle != 0)
            assertEquals(0, mockBackend.offThreadTextureCalls.get())
            assertTrue(mockUi.uiBatchRenderer.lastFrameBatchedQuadCount > 0)
        } finally {
            mockUi.release()
            mockPipeline.release()
            engine.onDestroy()
        }
    }

    @Test
    fun nativePoolCapacityAppliedBeforePreallocationAndSafeModeDisablesPrebuild() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val engine = TessellateEngine(context, autoInitialize = false)
        try {
            val pool = engine.worldScene.worldRenderer.nativeBufferPool
            assertEquals(NativeBufferPool.DEFAULT_POOL_CAPACITY, pool.configuredCapacity)

            val custom = GameSettings(
                useNativeMemoryPooling = true,
                nativePoolCapacity = 200,
                nativeBufferSizeKb = 128,
                asyncMeshPrebuild = true,
                renderDistance = 6
            )
            engine.applySettings(custom)
            assertEquals(200, pool.configuredCapacity)
            assertEquals(200, pool.diagnosticsSnapshot().availableCount)
            assertEquals(131_072, pool.configuredBufferBytes)

            engine.applySafeModeConfig(SafeModeConfig(enabled = true, disableAsyncMeshPrebuild = true))
            assertFalse(engine.worldScene.asyncMeshPrebuildEnabled)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun chunkMeshBurstUploadsAndExceptionsNeverExhaustOrLeakNativePool() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val mockBackend = ThreadTrackingMockBackend()
        val pipeline = TexturePipeline(context, graphicsBackend = mockBackend)
        val pool = NativeBufferPool(capacity = 50, defaultBufferBytes = 65_536)
        pool.setEnabled(true)

        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        try {
            val chunk = world.getChunk(0, 0, 0)!!
            chunk.fill(BlockType.AIR)
            chunk.setBlock(2, 2, 2, BlockType.STONE)
            chunk.setBlock(3, 2, 2, BlockType.DIRT)
            chunk.setBlock(2, 2, 3, BlockType.GRASS)
            chunk.recalculateEmpty()

            val mesh = ChunkMesh(chunk, graphicsBackend = mockBackend)
            mesh.generateMeshData(world, pipeline)
            assertTrue(mesh.hasPendingGpuUpload)

            // 80 consecutive real GPU uploads on the exact SAME frame index (160+ borrows > capacity 50)
            repeat(80) {
                mesh.generateMeshData(world, pipeline)
                assertTrue(mesh.hasPendingGpuUpload)
                mesh.uploadCpuMeshToGpu(bufferPool = pool, currentFrameIndex = 1L)
            }
            val snapAfterBurst = pool.diagnosticsSnapshot()
            assertTrue("Expected >= 160 real pool borrows, got ${snapAfterBurst.borrowCount}", snapAfterBurst.borrowCount >= 160L)
            assertEquals("Burst uploads should never exhaust pool", 0L, snapAfterBurst.exhaustedWarnings)
            assertEquals("Burst uploads should never fall back to heap", 0L, snapAfterBurst.fallbackCount)
            assertEquals("All buffers must be returned after synchronous upload", 50, snapAfterBurst.availableCount)
            assertEquals("Zero buffers should remain leaked in-flight", 0, snapAfterBurst.inFlightCount)

            // Simulated GL upload exception must still release the borrowed buffer
            mesh.generateMeshData(world, pipeline)
            assertTrue(mesh.hasPendingGpuUpload)
            mockBackend.failNextBufferUpload = true
            var caught = false
            try {
                mesh.uploadCpuMeshToGpu(bufferPool = pool, currentFrameIndex = 2L)
            } catch (_: RuntimeException) {
                caught = true
            }
            assertTrue("Expected simulated upload exception", caught)
            val snapAfterError = pool.diagnosticsSnapshot()
            assertEquals("Buffer leaked after GL upload exception", 50, snapAfterError.availableCount)
            assertEquals("Zero buffers should be in-flight after exception", 0, snapAfterError.inFlightCount)

            mesh.release()
        } finally {
            world.destroy()
            pipeline.release()
            pool.release()
        }
    }

    @Test
    fun watchdogRecoveryDoesNotDeadlockMainThreadWhenStartupLockHeld() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            activity.forceAsyncRecoveryForTest = true
            val engine = activity.surfaceView?.engine ?: error("Engine missing")

            val lockField = TessellateEngine::class.java.getDeclaredField("startupLock")
            lockField.isAccessible = true
            val startupLock = lockField.get(engine)!!

            val lockHeld = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            val locker = Thread({
                synchronized(startupLock) {
                    lockHeld.countDown()
                    releaseLock.await(3, TimeUnit.SECONDS)
                }
            }, "Test-StartupLockHolder").apply {
                isDaemon = true
                start()
            }
            assertTrue(lockHeld.await(2, TimeUnit.SECONDS))

            val issue = WatchdogIssue(
                kind = WatchdogIssueKind.STARTUP_FREEZE,
                title = "Startup Hang",
                displayFilePath = "startup",
                detailText = "Simulated startup lock contention",
                failedStage = StartupStage.REGISTRY_INITIALIZING,
                failureCategory = StartupFailureCategory.REGISTRY_OR_CONTENT,
                supportedActions = listOf(RecoveryAction.ENTER_SAFE_MODE, RecoveryAction.CLOSE_APP)
            )
            val handleMethod = MainActivity::class.java.getDeclaredMethod(
                "handleWatchdogAction",
                WatchdogIssue::class.java,
                RecoveryAction::class.java
            )
            handleMethod.isAccessible = true

            val startNs = System.nanoTime()
            handleMethod.invoke(activity, issue, RecoveryAction.ENTER_SAFE_MODE)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            assertTrue(
                "handleWatchdogAction blocked the Main UI thread for ${elapsedMs}ms while startupLock was held!",
                elapsedMs < 250L
            )
            releaseLock.countDown()
            locker.join(2_000)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun texturePipelineInitGlWithoutAtlasMatchesSingleBuildAndSafeAnisoProbe() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val mockBackend = ThreadTrackingMockBackend()
        val pipeline = TexturePipeline(context, graphicsBackend = mockBackend)
        try {
            pipeline.mipmappingEnabled = false
            pipeline.anisotropicFilteringEnabled = false
            pipeline.initGl(buildAtlasNow = false)
            assertEquals("initGl(buildAtlasNow=false) should not build atlas yet", 0, pipeline.atlasTextureHandle)
            assertTrue("Fake backend anisotropy probe should safely resolve", pipeline.isAnisotropicSupported)
            assertEquals(1.0f, pipeline.appliedAtlasAnisotropy, 0.001f)

            for (id in TextureConstants.ALL_ASSET_IDS) {
                pipeline.loadTexture(id, TextureConstants.getAssetPath(id))
            }
            pipeline.buildAtlas()
            assertTrue("Atlas should be created once after explicit buildAtlas()", pipeline.atlasTextureHandle != 0)
        } finally {
            pipeline.release()
        }
    }

    @Test
    fun bitmapFontRendererRejectsZeroTextureHandleSafely() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val zeroHandleBackend = object : GraphicsBackend {
            override fun initialize() {}
            override fun clear(r: Float, g: Float, b: Float, a: Float) {}
            override fun createVertexArray(): Int = 1
            override fun bindVertexArray(handle: Int) {}
            override fun deleteVertexArray(handle: Int) {}
            override fun createBuffer(): Int = 1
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
            override fun createProgram(vertexSource: String, fragmentSource: String): Int = 1
            override fun deleteProgram(program: Int) {}
            override fun useProgram(program: Int) {}
            override fun getUniformLocation(program: Int, name: String): Int = 1
            override fun setUniform1i(location: Int, value: Int) {}
            override fun setUniform1f(location: Int, value: Float) {}
            override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {}
            override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {}
            override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {}
            override fun setUniformMatrix4(location: Int, matrix: FloatArray) {}
            override fun createTexture(): Int = 0
            override fun deleteTexture(handle: Int) {}
            override fun activeTexture(textureUnit: Int) {}
            override fun bindTexture(target: Int, handle: Int) {}
            override fun setTextureParameteri(target: Int, pname: Int, param: Int) {}
            override fun uploadTexture2D(
                target: Int,
                level: Int,
                internalFormat: Int,
                width: Int,
                height: Int,
                border: Int,
                format: Int,
                type: Int,
                pixels: Buffer?
            ) {}
            override fun uploadTextureSubImage2D(
                target: Int,
                level: Int,
                xOffset: Int,
                yOffset: Int,
                width: Int,
                height: Int,
                format: Int,
                type: Int,
                pixels: Buffer
            ) {}
            override fun setDepthTest(enabled: Boolean) {}
            override fun setDepthFunc(func: Int) {}
            override fun setCullFace(enabled: Boolean) {}
            override fun setFrontFace(mode: Int) {}
            override fun setCullFaceMode(mode: Int) {}
            override fun setBlending(enabled: Boolean) {}
        }

        val font = BitmapFontRenderer(context, graphicsBackend = zeroHandleBackend)
        try {
            font.initGl()
            assertEquals(0, font.fontTextureHandle)
            assertTrue(font.hasGlReloadFailed)
        } finally {
            font.release()
        }
    }
}
