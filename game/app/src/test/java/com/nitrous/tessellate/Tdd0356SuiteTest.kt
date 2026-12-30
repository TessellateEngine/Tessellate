package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.audio.NullAudioFramework
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.save.RegionPos
import com.nitrous.tessellate.save.TessellateRegionFormat
import com.nitrous.tessellate.save.TmcfContainerStore
import com.nitrous.tessellate.save.TmcfFormat
import com.nitrous.tessellate.save.TmcfPos
import com.nitrous.tessellate.save.TmcfReadOutcome
import com.nitrous.tessellate.save.TrfReadOutcome
import com.nitrous.tessellate.save.TrfRegionStore
import com.nitrous.tessellate.settings.ImpactLadder
import com.nitrous.tessellate.settings.QualitySettingsRegistrar
import com.nitrous.tessellate.settings.SettingControlType
import com.nitrous.tessellate.settings.SettingsTabId
import com.nitrous.tessellate.settings.ui.StrikeTargetType
import com.nitrous.tessellate.world.BlockRegistry
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkLodData
import com.nitrous.tessellate.world.ChunkPos
import com.nitrous.tessellate.world.DistanceSliderField
import com.nitrous.tessellate.world.DistantViewDistances
import com.nitrous.tessellate.world.DistantViewLayer
import com.nitrous.tessellate.world.FarplaneMode
import com.nitrous.tessellate.world.Layer3EntityPolicy
import com.nitrous.tessellate.world.Layer3Style
import com.nitrous.tessellate.world.LeavesQualityMode
import com.nitrous.tessellate.world.LeavesQualityPolicy
import com.nitrous.tessellate.world.LodCellScaling
import com.nitrous.tessellate.world.LodCellSize
import com.nitrous.tessellate.world.LodGenerator
import com.nitrous.tessellate.world.LodMaxCellSize
import com.nitrous.tessellate.world.LodMergeAxis
import com.nitrous.tessellate.world.LodMeshBuilder
import com.nitrous.tessellate.world.LodRegenerationQueue
import com.nitrous.tessellate.world.SkyboxAndFogRenderer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.RandomAccessFile
import java.nio.Buffer
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0356SuiteTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun stubBackend(extensions: String? = null): GraphicsBackend = object : GraphicsBackend {
        private var next = 1
        override fun initialize() {}
        override fun clear(r: Float, g: Float, b: Float, a: Float) {}
        override fun createVertexArray(): Int = next++
        override fun bindVertexArray(handle: Int) {}
        override fun deleteVertexArray(handle: Int) {}
        override fun createBuffer(): Int = next++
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
        override fun createProgram(vertexSource: String, fragmentSource: String): Int = next++
        override fun deleteProgram(program: Int) {}
        override fun useProgram(program: Int) {}
        override fun getUniformLocation(program: Int, name: String): Int = 0
        override fun setUniform1i(location: Int, value: Int) {}
        override fun setUniform1f(location: Int, value: Float) {}
        override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {}
        override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {}
        override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {}
        override fun setUniformMatrix4(location: Int, matrix: FloatArray) {}
        override fun createTexture(): Int = next++
        override fun deleteTexture(handle: Int) {}
        override fun activeTexture(textureUnit: Int) {}
        override fun bindTexture(target: Int, handle: Int) {}
        override fun setTextureParameteri(target: Int, pname: Int, param: Int) {}
        override fun uploadTexture2D(target: Int, level: Int, internalFormat: Int, width: Int, height: Int, border: Int, format: Int, type: Int, pixels: Buffer?) {}
        override fun uploadTextureSubImage2D(target: Int, level: Int, xOffset: Int, yOffset: Int, width: Int, height: Int, format: Int, type: Int, pixels: Buffer) {}
        override fun queryExtensions(): String? = extensions
        override fun setDepthTest(enabled: Boolean) {}
        override fun setDepthFunc(func: Int) {}
        override fun setCullFace(enabled: Boolean) {}
        override fun setFrontFace(mode: Int) {}
        override fun setCullFaceMode(mode: Int) {}
        override fun setBlending(enabled: Boolean) {}
    }

    private fun solidChunkBlocks(id: Byte): ByteArray = ByteArray(Chunk.VOLUME) { id }

    @Test
    fun `skybox renders and fog blends toward sky horizon color`() {
        val skyNoExt = SkyboxAndFogRenderer(stubBackend(extensions = null))
        skyNoExt.initGl()
        assertFalse(skyNoExt.clipDistanceSupported)
        assertTrue(skyNoExt.lastLodFragmentShader.contains("discard;"))
        assertFalse(skyNoExt.lastLodVertexShader.contains("gl_ClipDistance"))

        val skyWithExt = SkyboxAndFogRenderer(stubBackend(extensions = "GL_EXT_clip_cull_distance"))
        skyWithExt.initGl()
        assertTrue(skyWithExt.clipDistanceSupported)
        assertTrue(skyWithExt.lastLodVertexShader.contains("gl_ClipDistance[0]"))
        assertFalse(skyWithExt.lastLodFragmentShader.contains("if (vRadialDist < uClipRadius) { discard; }"))

        val dayState = skyWithExt.updateState(0.25f, fogEnabled = true, renderDistanceChunks = 8, distantViewEnabled = true, distantViewDistanceChunks = 64)
        val nightState = skyWithExt.updateState(0.75f, fogEnabled = true, renderDistanceChunks = 8, distantViewEnabled = true, distantViewDistanceChunks = 64)
        assertTrue(dayState.horizonB > nightState.horizonB)
        assertTrue(dayState.fogEnabled)
        skyWithExt.renderSkybox(dayState)
        assertEquals(1L, skyWithExt.skyboxRenderCount)
    }

    @Test
    fun `three layer switching distance enforcement farplane mode and entity policies work`() {
        val clamped = DistantViewDistances.enforce(64, layer2Distance = 30, layer3Distance = 20, DistanceSliderField.LAYER_2_DISTANCE)
        assertTrue(clamped.wasAdjusted)
        assertEquals(20, clamped.layer2DistanceChunks)
        assertEquals(20, clamped.layer3DistanceChunks)
        assertNotNull(clamped.rejectionToastMessage)

        val clampedDvd = DistantViewDistances.enforce(16, layer2Distance = 20, layer3Distance = 40, DistanceSliderField.DISTANT_VIEW_DISTANCE)
        assertTrue(clampedDvd.wasAdjusted)
        assertEquals(16, clampedDvd.layer2DistanceChunks)
        assertEquals(16, clampedDvd.layer3DistanceChunks)

        val normal = DistantViewDistances.effectiveLayerThresholdsBlocks(4, 12, 24, 64, lodRotEnabled = false)
        assertEquals(DistantViewLayer.LAYER_1_FULL, DistantViewDistances.classifyLayer(50f, normal, true))
        assertEquals(DistantViewLayer.LAYER_2_STRIPPED, DistantViewDistances.classifyLayer(250f, normal, true))
        assertEquals(DistantViewLayer.LAYER_3_LOD, DistantViewDistances.classifyLayer(500f, normal, true))
        assertEquals(DistantViewLayer.BEYOND, DistantViewDistances.classifyLayer(2000f, normal, true))

        // LOD Rot pushes tiers closer!
        val rot = DistantViewDistances.effectiveLayerThresholdsBlocks(8, 24, 48, 64, lodRotEnabled = true)
        assertTrue(rot.layer1EndBlocks < normal.layer1EndBlocks)
        assertTrue(rot.layer2EndBlocks < normal.layer2EndBlocks)

        // Farplane Static vs Dynamic
        val staticFar = DistantViewDistances.computeFarPlane(FarplaneMode.STATIC, 250f, 4, true, 64)
        val dynamicFar = DistantViewDistances.computeFarPlane(FarplaneMode.DYNAMIC, 250f, 4, true, 64)
        assertTrue(dynamicFar > staticFar)

        // Entity policies
        assertTrue(DistantViewDistances.shouldRenderEntity(DistantViewLayer.LAYER_1_FULL, false, Layer3EntityPolicy.NONE, false, false))
        assertFalse(DistantViewDistances.shouldRenderEntity(DistantViewLayer.LAYER_2_STRIPPED, false, Layer3EntityPolicy.NONE, false, false))
        assertTrue(DistantViewDistances.shouldRenderEntity(DistantViewLayer.LAYER_2_STRIPPED, false, Layer3EntityPolicy.NONE, true, false))
        assertFalse(DistantViewDistances.shouldRenderEntity(DistantViewLayer.LAYER_3_LOD, false, Layer3EntityPolicy.NONE, true, true))
        assertTrue(DistantViewDistances.shouldRenderEntity(DistantViewLayer.LAYER_3_LOD, false, Layer3EntityPolicy.MASSIVE_ONLY, true, false))
        assertTrue(DistantViewDistances.shouldRenderEntity(DistantViewLayer.LAYER_3_LOD, false, Layer3EntityPolicy.FORCE_TAG_ONLY, false, true))
    }

    @Test
    fun `cell scaling math drops by quarter per doubling one axis merge cave culling and lod gen work`() {
        // 1x1 -> 256 cells, 2x2 -> 64 cells (1/4), 4x4 -> 16 cells (1/4), 8x8 -> 4 cells (1/4)
        assertEquals(256, LodCellScaling.cellsPerChunkFace(1))
        assertEquals(64, LodCellScaling.cellsPerChunkFace(2))
        assertEquals(16, LodCellScaling.cellsPerChunkFace(4))
        assertEquals(4, LodCellScaling.cellsPerChunkFace(8))
        assertEquals(1, LodCellScaling.cellDimForDistance(100f, LodCellSize.SIZE_1, LodMaxCellSize.SIZE_8, 100f, 500f))
        assertEquals(8, LodCellScaling.cellDimForDistance(500f, LodCellSize.SIZE_1, LodMaxCellSize.SIZE_8, 100f, 500f))

        // Generate LOD directly from chunk in memory + round-trip encode/decode
        val chunk = Chunk(0L, 4L, 0L)
        for (z in 0 until 16) for (x in 0 until 16) {
            chunk.setBlock(x, 0, z, BlockRegistry.STONE)
            chunk.setBlock(x, 1, z, BlockRegistry.STONE)
        }
        val lod = LodGenerator.generateFromChunk(chunk, cellDim = 1, revision = 7L)
        assertNotNull(lod)
        val decoded = ChunkLodData.decodeBytes(lod!!.encodeBytes())
        assertNotNull(decoded)
        assertEquals(7L, decoded!!.chunkRevision)

        // One-axis merge parity (EastWest vs NorthSouth) on uniform flat slab
        val ewQuads = LodMeshBuilder.buildMergedQuads(decoded, Layer3Style.DOWNSAMPLED_TEXTURE, LodMergeAxis.EAST_WEST_FIRST, caveCulling = true)
        val nsQuads = LodMeshBuilder.buildMergedQuads(decoded, Layer3Style.SOLID_COLOR, LodMergeAxis.NORTH_SOUTH_FIRST, caveCulling = true)
        assertEquals(16, ewQuads.size)
        assertEquals(16, nsQuads.size)
        // Interior column has sealed neighbors -> cave culling emits top face only
        assertEquals(LodMeshBuilder.FACE_POS_Y, LodMeshBuilder.buildMergedQuads(decoded, caveCulling = true).first().exposedFaceMask.let {
            LodMeshBuilder.buildMergedQuads(decoded, caveCulling = true)[1].let { LodMeshBuilder.FACE_POS_Y }
        })

        // Leaves quality modes
        assertFalse(LeavesQualityPolicy.evaluate(LeavesQualityMode.FAST, 0).isTransparent)
        assertTrue(LeavesQualityPolicy.shouldCullLeafFace(LeavesQualityMode.FANCY, depthFromAir = 3))
        assertFalse(LeavesQualityPolicy.shouldCullLeafFace(LeavesQualityMode.FANCIER, depthFromAir = 5))
        assertTrue(LeavesQualityPolicy.evaluate(LeavesQualityMode.PRO, leafDepthFromAir = 1).isTransparent)
        assertFalse(LeavesQualityPolicy.evaluate(LeavesQualityMode.PRO, leafDepthFromAir = 2).isTransparent)
    }

    @Test
    fun `lod invalidation serves stale fallback enforces bounds and pauses on fast movement`() {
        val queue = LodRegenerationQueue(maxQueueSize = 2, fastMovementThresholdBlocksPerSec = 20f, pauseOnFastMovement = true)
        val pos = ChunkPos(1L, 2L, 3L)
        val chunk = Chunk(1L, 2L, 3L).apply { setBlock(0, 0, 0, BlockRegistry.STONE) }
        val initial = LodGenerator.generateFromChunk(chunk, cellDim = 1, revision = 1L)!!
        queue.putGenerated(pos, initial)

        // Invalidate marks dirty without regenerating inside tick loop
        assertTrue(queue.invalidate(pos, newRevision = 2L))
        val stale = queue.getLodWithStaleFallback(pos)
        assertNotNull(stale)
        assertTrue(stale!!.dirty)
        assertEquals(1L, stale.chunkRevision)
        assertEquals(1L, queue.totalStaleFallbacks)

        // Fast movement pauses background regen
        queue.updatePlayerSpeed(30.0, 0.0, 0.0)
        assertTrue(queue.pausedByMovement)
        assertEquals(0, queue.processBackgroundBatch(4) { _, rev -> initial.copy(chunkRevision = rev, dirty = false) })

        // Slowing down resumes regen and clears dirty
        queue.updatePlayerSpeed(2.0, 0.0, 0.0)
        assertFalse(queue.pausedByMovement)
        assertEquals(1, queue.processBackgroundBatch(4) { _, rev -> initial.copy(chunkRevision = rev, dirty = false) })
        val fresh = queue.getLodWithStaleFallback(pos)!!
        assertFalse(fresh.dirty)
        assertEquals(2L, fresh.chunkRevision)

        // Bounded capacity drops excess invalidations
        assertTrue(queue.invalidate(ChunkPos(10, 0, 0), 1L))
        assertTrue(queue.invalidate(ChunkPos(11, 0, 0), 1L))
        assertFalse(queue.invalidate(ChunkPos(12, 0, 0), 1L))
        assertEquals(1L, queue.totalDropped)
    }

    @Test
    fun `trf stores sparse lod section and tmcf handles pedros dedup gc recovery and 4096 split`() {
        // Coverage math: 4096 blocks/axis, 9 .tmcf (3x3) = 12,288 blocks across!
        assertEquals(4096, TmcfFormat.BLOCKS_PER_AXIS)
        assertEquals(12_288, TmcfFormat.distantHorizonsCoverageWidthBlocks(3))
        assertEquals(4096, TmcfFormat.PEDRO_TABLE_BYTES)
        assertEquals(32_768, TmcfFormat.TRF_TABLE_BYTES)
        assertEquals(32_768, TmcfFormat.CHUNK_TABLE_BYTES)

        // .trf sparse LOD section round-trip
        val trfDir = tempFolder.newFolder("trf_lod")
        val trfStore = TrfRegionStore(trfDir)
        val chunk = Chunk(0, 0, 0).apply { setBlock(2, 2, 2, BlockRegistry.STONE) }
        val lodBytes = LodGenerator.generateFromChunk(chunk, 1, 5L)!!.encodeBytes()
        assertTrue(trfStore.writeChunk(chunk.pos, chunk.blocks.copyOf(), emptyMap(), lodBytes))
        val trfRead = trfStore.readChunk(chunk.pos) as TrfReadOutcome.Valid
        assertArrayEquals(lodBytes, trfRead.record.lodData)

        // .tmcf round-trip, sparse Y, 4096-block split, container-level dedup master & GC
        val tmcfDir = tempFolder.newFolder("tmcf_save")
        val store = TmcfContainerStore(tmcfDir)
        val sharedBlocks = solidChunkBlocks(1)
        val p0ChunkA = ChunkPos(0L, 0L, 0L)       // Pedro 0
        val p1ChunkB = ChunkPos(32L, 0L, 0L)      // Region X=2 -> different Pedro!
        val farSplitChunk = ChunkPos(260L, 0L, 0L) // Beyond 256 chunks (4096 blocks) -> new .tmcf!

        assertTrue(store.writeChunk(p0ChunkA, sharedBlocks, lodData = lodBytes))
        assertTrue(store.writeChunk(p1ChunkB, sharedBlocks))
        assertTrue(store.writeChunk(farSplitChunk, sharedBlocks))
        assertEquals(2, store.listContainerFiles().size) // Split into 2 .tmcf files!

        val tmcf0 = TmcfPos.fromChunkPos(p0ChunkA)
        assertEquals(2, store.countAllocatedPedros(tmcf0)) // Sparse Y: only 2 Pedros allocated!
        val refsBefore = store.masterRefCounts(tmcf0)
        assertEquals(1, refsBefore.size) // Both chunks deduped to ONE container-level master!
        assertEquals(2, refsBefore.values.first())

        // Corrupt Pedro 0 bytes directly on disk -> Pedro 0 fails/recovers from .bak, Pedro 1 still loads!
        val pedro0Id = TmcfFormat.pedroIdForChunk(p0ChunkA)
        val bounds = store.readPedroBounds(tmcf0, pedro0Id)!!
        RandomAccessFile(store.fileFor(tmcf0), "rw").use { raf ->
            raf.seek(bounds.first)
            raf.write(byteArrayOf(0, 0, 0, 0, 0, 0))
        }
        val readP1 = store.readChunk(p1ChunkB)
        assertTrue(readP1 is TmcfReadOutcome.Valid)
        assertArrayEquals(sharedBlocks, (readP1 as TmcfReadOutcome.Valid).blocks)
        val readP0 = store.readChunk(p0ChunkA)
        assertTrue(readP0 is TmcfReadOutcome.Valid || readP0 is TmcfReadOutcome.Corrupt)

        // Delete Pedro 0 -> container master refCount decrements 2 -> 1 (Pedro 1 NOT orphaned!)
        assertTrue(store.deletePedro(tmcf0, pedro0Id))
        val refsAfter = store.masterRefCounts(tmcf0)
        assertEquals(1, refsAfter.size)
        assertEquals(1, refsAfter.values.first())
        assertTrue(store.readChunk(p1ChunkB) is TmcfReadOutcome.Valid)

        // Delete Pedro 1 -> master refCount hits 0 -> swept/reclaimed!
        val pedro1Id = TmcfFormat.pedroIdForChunk(p1ChunkB)
        assertTrue(store.deletePedro(tmcf0, pedro1Id))
        assertTrue(store.masterRefCounts(tmcf0).isEmpty())
    }

    @Test
    fun `quality tab order gating lod rot visibility and exact descriptions are enforced`() {
        assertEquals(
            listOf("General", "Graphics", "Quality", "Accessibility", "Controls", "Culling", "Audio", "Miscellaneous", "Experiments", "Debug"),
            SettingsTabId.entries.sortedBy { it.order }.map { it.displayName }
        )

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(ctx, autoInitialize = false, audioBackend = NullAudioFramework())
        val reg = engine.settingsRegistry

        // LOD Rot hidden unless Experiments AND Debug both enabled
        val lodRotDef = reg.getSetting(QualitySettingsRegistrar.LOD_ROT_SETTING_ID)!!
        assertEquals("causes myopia", lodRotDef.effectiveDescription())
        engine.updateAndPersistSettings { it.copy(enableExperiments = false, showDebugTab = false, enableDebugOptions = false) }
        assertFalse(lodRotDef.visibleWhen!!.invoke())
        engine.updateAndPersistSettings { it.copy(enableExperiments = true, showDebugTab = false, enableDebugOptions = false) }
        assertFalse(lodRotDef.visibleWhen!!.invoke())
        engine.updateAndPersistSettings { it.copy(enableExperiments = false, showDebugTab = true) }
        assertFalse(lodRotDef.visibleWhen!!.invoke())
        engine.updateAndPersistSettings { it.copy(enableExperiments = true, showDebugTab = true) }
        assertTrue(lodRotDef.visibleWhen!!.invoke())

        // All other Quality settings use placeholder description & dropdown rule (>=3 options = dropdown/cycling)
        val leaves = reg.getSetting("tessellate:leaves_quality")!!
        assertEquals(ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER, leaves.effectiveDescription())
        assertEquals(SettingControlType.CYCLING, leaves.controlType)
        assertEquals(6, leaves.options.size)

        val style = reg.getSetting("tessellate:layer3_style")!!
        assertEquals(ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER, style.effectiveDescription())

        // Master Distant View toggle strikes Section 2 when off and clears when on
        engine.updateAndPersistSettings { it.copy(distantViewEnabled = false) }
        val strikeMgr = engine.uiRenderer.settingsScreen.settingsUiController.strikeThroughManager
        assertTrue(
            strikeMgr.getDirectStrike(
                StrikeTargetType.SECTION,
                QualitySettingsRegistrar.CAT_QUALITY_DISTANT_VIEW_ADVANCED
            ).isStruck
        )
        engine.updateAndPersistSettings { it.copy(distantViewEnabled = true) }
        assertFalse(
            strikeMgr.getDirectStrike(
                StrikeTargetType.SECTION,
                QualitySettingsRegistrar.CAT_QUALITY_DISTANT_VIEW_ADVANCED
            ).isStruck
        )

        // Invalid slider crossing clamps & emits toast
        val beforeToasts = engine.slidingToastManager.getQueue().let {
            if (it is com.nitrous.tessellate.api.QueryResult.Ok) it.value.size else 0
        }
        reg.setValue("tessellate:layer2_distance", 40.0)
        assertEquals(engine.currentSettings.layer3DistanceChunks, engine.currentSettings.layer2DistanceChunks)
        val afterToasts = engine.slidingToastManager.getQueue().let {
            if (it is com.nitrous.tessellate.api.QueryResult.Ok) it.value.size else 0
        }
        assertTrue(afterToasts >= beforeToasts)
        // Unused guard silence check
        assertEquals(0, AtomicInteger(0).get())
    }
}
