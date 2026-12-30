package com.nitrous.tessellate

import android.content.Context
import android.opengl.GLES30
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.save.TmcfReadOutcome
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.QualitySettingsRegistrar
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.settings.ui.StrikeTargetType
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.world.BlockShapeEvalMode
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkGeometryBuilder
import com.nitrous.tessellate.world.ChunkMesh
import com.nitrous.tessellate.world.ChunkPos
import com.nitrous.tessellate.world.Layer2LightSource
import com.nitrous.tessellate.world.LeavesQualityMode
import com.nitrous.tessellate.world.MagnificationFilterMode
import com.nitrous.tessellate.world.MinificationFilterMode
import com.nitrous.tessellate.world.SmoothLightingConfig
import com.nitrous.tessellate.world.SmoothLightingMath
import com.nitrous.tessellate.world.SmoothLightingProfile
import com.nitrous.tessellate.world.TypedValue
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldRenderer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0357bSuiteTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newEngine(): TessellateEngine {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        return TessellateEngine(ctx, autoInitialize = false)
    }

    private fun buildWorldWithSolidAndLightCorner(): Pair<World, Chunk> {
        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        val chunk = world.getChunk(0, 0, 0)!!
        for (x in 0..15) {
            for (y in 0..15) {
                for (z in 0..15) {
                    chunk.setBlock(x, y, z, BlockType.AIR)
                }
            }
        }
        // Floor of stone at y=4 with light contrast and an occluding wall corner at (6,5,5)-(6,5,6)
        for (x in 0..15) {
            for (z in 0..15) {
                chunk.setBlock(x, 4, z, BlockType.STONE)
                val lvl = if (x < 6) 15 else 2
                chunk.setIntendedLight(x, 5, z, lvl)
                chunk.setRenderedLight(x, 5, z, lvl)
            }
        }
        chunk.setBlock(6, 5, 5, BlockType.STONE)
        chunk.setBlock(5, 5, 6, BlockType.STONE)
        chunk.setBlock(6, 5, 6, BlockType.STONE)
        chunk.recalculateEmpty()
        return world to chunk
    }

    private fun buildLeafCanopyWorld(): Pair<World, Chunk> {
        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        val chunk = world.getChunk(0, 0, 0)!!
        for (x in 0..15) {
            for (y in 0..15) {
                for (z in 0..15) {
                    chunk.setBlock(x, y, z, BlockType.AIR)
                }
            }
        }
        for (x in 3..11) {
            for (y in 3..11) {
                for (z in 3..11) {
                    chunk.setBlock(x, y, z, BlockType.LEAVES)
                }
            }
        }
        chunk.recalculateEmpty()
        return world to chunk
    }

    @Test
    fun smoothLightingProfilesPresetsAndCustomAutoFlip() {
        val basic = SmoothLightingConfig.forProfile(enabled = true, profile = SmoothLightingProfile.BASIC)
        val medium = SmoothLightingConfig.forProfile(enabled = true, profile = SmoothLightingProfile.MEDIUM)
        val agony = SmoothLightingConfig.forProfile(enabled = true, profile = SmoothLightingProfile.AGONY)

        assertFalse(basic.interpolation)
        assertEquals(BlockShapeEvalMode.OFF, basic.blockShapeEvaluation)
        assertTrue(medium.interpolation)
        assertEquals(BlockShapeEvalMode.SIMPLE, medium.blockShapeEvaluation)
        assertTrue(agony.interpolation)
        assertEquals(BlockShapeEvalMode.FULL, agony.blockShapeEvaluation)

        val engine = newEngine()
        engine.initializeStartup()
        val registry = engine.settingsRegistry
        // Select Agony preset first
        (registry.references.get("Quality.smoothLightingProfile") as com.nitrous.tessellate.settings.RegisteredReference.PropertyReference).setter("agony")
        assertEquals("agony", engine.currentSettings.smoothLightingProfile)
        assertEquals("full", engine.currentSettings.smoothLightingBlockShapeEval)

        // Flip any Custom knob -> profile must flip immediately to "custom"
        (registry.references.get("Quality.smoothLightingBitwiseOpt") as com.nitrous.tessellate.settings.RegisteredReference.PropertyReference).setter(true)
        assertEquals("custom", engine.currentSettings.smoothLightingProfile)
        assertTrue(engine.currentSettings.smoothLightingBitwiseOpt)
    }

    @Test
    fun smoothLightingBoundsPreventFullBrightOverflow() {
        // Even with maximum possible inputs, biased light is strictly bounded to 0..MAX_LIGHT_BIASED (32)
        val avgFloat = SmoothLightingMath.averageCornerLightBiased(99, 99, 99, 99, useBitwise = false)
        val avgBitwise = SmoothLightingMath.averageCornerLightBiased(99, 99, 99, 99, useBitwise = true)
        assertEquals(SmoothLightingMath.MAX_LIGHT_BIASED, avgFloat)
        assertEquals(SmoothLightingMath.MAX_LIGHT_BIASED, avgBitwise)

        val wBitwise = SmoothLightingMath.weightedCornerLightBiased(0, 256, 0, 256, 0, 256, 0, 256, useBitwise = true)
        assertEquals(0, wBitwise)
    }

    @Test
    fun bitwiseSimdIsStruckThroughUnlessEnableSimdIsOn() {
        val engine = newEngine()
        engine.initializeStartup()
        val strikeMgr = engine.uiRenderer.settingsScreen.settingsUiController.strikeThroughManager

        // Off by default -> struck through
        engine.updateAndPersistSettings { it.copy(enableSimd = false) }
        assertTrue(
            "Bitwise SIMD must be struck-through when Enable SIMD is OFF",
            strikeMgr.getDirectStrike(StrikeTargetType.SETTING, QualitySettingsRegistrar.SMOOTH_LIGHTING_BITWISE_SIMD_ID).isStruck
        )

        // Turn Enable SIMD ON -> strike cleared
        engine.updateAndPersistSettings { it.copy(enableExperiments = true, enableSimd = true) }
        assertFalse(
            "Bitwise SIMD must be unlocked when Enable SIMD is ON",
            strikeMgr.getDirectStrike(StrikeTargetType.SETTING, QualitySettingsRegistrar.SMOOTH_LIGHTING_BITWISE_SIMD_ID).isStruck
        )
    }

    @Test
    fun bitwiseOptimizationIsDeterministicAndBounded() {
        val s0 = IntArray(64) { (it * 3) % 33 }
        val s1 = IntArray(64) { (it * 5 + 7) % 33 }
        val s2 = IntArray(64) { (it * 7 + 11) % 33 }
        val s3 = IntArray(64) { (it * 11 + 13) % 33 }
        val outA = IntArray(64)
        val outB = IntArray(64)

        SmoothLightingMath.batchBlendLightBitwise(s0, s1, s2, s3, outA, 64)
        SmoothLightingMath.batchBlendLightBitwise(s0, s1, s2, s3, outB, 64)
        assertArrayEquals(outA, outB)
        for (v in outA) {
            assertTrue("Light must stay within 0..32, got $v", v in 0..SmoothLightingMath.MAX_LIGHT_BIASED)
        }
    }

    @Test
    fun mipmapDefaultTrilinearAndMipCapStaysSafe() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val pipeline = TexturePipeline(ctx)

        assertEquals(MinificationFilterMode.TRILINEAR, pipeline.minificationFilter)
        assertEquals(MagnificationFilterMode.NEAREST, pipeline.magnificationFilter)
        assertEquals(GLES30.GL_LINEAR_MIPMAP_LINEAR, pipeline.computeEffectiveAtlasMinFilter())
        assertEquals(GLES30.GL_LINEAR_MIPMAP_NEAREST, pipeline.computeEffectiveAtlasMinFilter(minMode = MinificationFilterMode.BILINEAR))
        assertEquals(GLES30.GL_NEAREST_MIPMAP_NEAREST, pipeline.computeEffectiveAtlasMinFilter(minMode = MinificationFilterMode.NEAREST))
        assertEquals(GLES30.GL_NEAREST, pipeline.computeEffectiveAtlasMagFilter(MagnificationFilterMode.NEAREST))
        assertEquals(GLES30.GL_LINEAR, pipeline.computeEffectiveAtlasMagFilter(MagnificationFilterMode.BILINEAR))

        // Mip cap must never exceed ATLAS_MAX_MIP_LEVEL (3) to avoid gutter bleed on 128x128 / 32px cells
        pipeline.mipCap = 99
        assertEquals(TexturePipeline.ATLAS_MAX_MIP_LEVEL, pipeline.mipCap)
        pipeline.mipCap = -5
        assertEquals(0, pipeline.mipCap)

        // Fragment shaders must carry uLodBias, half-texel inset clamp, and Layer 2 light mode uniforms
        for (src in listOf(
            WorldRenderer.OPAQUE_FRAGMENT_SHADER_SOURCE,
            WorldRenderer.CUTOUT_FRAGMENT_SHADER_SOURCE,
            WorldRenderer.TRANSPARENT_FRAGMENT_SHADER_SOURCE
        )) {
            assertTrue("Shader missing uLodBias", src.contains("uniform float uLodBias;"))
            assertTrue("Shader missing halfTexel clamp", src.contains("halfTexel"))
            assertTrue("Shader missing uLayer2LightMode", src.contains("uniform int uLayer2LightMode;"))
        }
    }

    @Test
    fun anisotropicLevelIsUnboundedAndAppliesOnlyAfterLeavingSettings() {
        val engine = newEngine()
        engine.initializeStartup()
        val settingsManager = SettingsManager(ApplicationProvider.getApplicationContext())

        // No clamp on setting itself (e.g. 32 or 64 passes sanitize verbatim)
        val sanitized = settingsManager.sanitize(GameSettings(anisotropicLevel = 64))
        assertEquals(64, sanitized.anisotropicLevel)

        // Enter Settings, change anisotropy -> queued as pending, NOT applied yet
        engine.setAppState(AppState.SETTINGS)
        val prevApplied = engine.texturePipeline.appliedRequestedAnisotropicLevel
        engine.updateAndPersistSettings { it.copy(anisotropicLevel = 16) }
        assertEquals(16, engine.currentSettings.anisotropicLevel)
        assertEquals(16, engine.texturePipeline.pendingAnisotropicLevel)
        assertEquals(prevApplied, engine.texturePipeline.appliedRequestedAnisotropicLevel)
        assertTrue(engine.texturePipeline.hasPendingDeferredAnisotropy)

        // Still inside Settings (e.g. clicking Apply while staying in Settings) -> still NOT applied
        engine.applySettings(engine.currentSettings)
        assertEquals(prevApplied, engine.texturePipeline.appliedRequestedAnisotropicLevel)
        assertTrue(engine.texturePipeline.hasPendingDeferredAnisotropy)

        // Leave Settings -> NOW committed
        engine.setAppState(AppState.PLAYING)
        assertEquals(16, engine.texturePipeline.appliedRequestedAnisotropicLevel)
        assertFalse(engine.texturePipeline.hasPendingDeferredAnisotropy)

        // Honest status message when extension is unavailable
        assertFalse(engine.texturePipeline.isAnisotropicSupported)
        assertTrue(engine.texturePipeline.anisotropyStatusMessage.contains("Unavailable", ignoreCase = true))
    }

    @Test
    fun liveWorldSaveManagerWritesTmcfInsteadOfTrf() {
        val worldDir = File(tempFolder.root, "tmcf_live_save")
        val manager = WorldSaveManager(worldDir)
        val pos = ChunkPos(2, 1, -3)
        val chunk = Chunk(pos.x, pos.y, pos.z).apply {
            setBlock(4, 5, 6, BlockType.STONE)
            setBlockData(4, 5, 6, "owner", TypedValue.StringValue("builder"))
            recalculateEmpty()
        }

        runBlocking {
            manager.saveChunkAndEntitiesAsync(chunk, emptyList()).join()
        }
        manager.flushBlocking()

        val tmcfFile = manager.tmcfFileFor(pos)
        assertTrue("Expected .tmcf file at ${tmcfFile.absolutePath}", tmcfFile.exists())
        assertTrue(tmcfFile.name.endsWith(".tmcf"))
        val trfFiles = manager.regionsDir.listFiles { f -> f.name.endsWith(".trf") }.orEmpty()
        assertTrue("Live saves must NOT write .trf files anymore", trfFiles.isEmpty())

        val read = manager.readChunkRecordNonDestructive(pos) as TmcfReadOutcome.Valid
        assertArrayEquals(chunk.blocks, read.blocks)
        assertEquals(
            TypedValue.StringValue("builder"),
            read.blockData[chunk.getBlockIndex(4, 5, 6)]?.get("owner")
        )
    }

    @Test
    fun leavesQualityModesAreWiredIntoChunkGeometryBuilder() {
        val (world, chunk) = buildLeafCanopyWorld()
        val builder = ChunkGeometryBuilder()
        val resolver = com.nitrous.tessellate.world.AtlasTileResolver { 1 }

        val outDefault = builder.buildChunkGeometry(world, chunk, resolver, leavesQualityMode = LeavesQualityMode.DEFAULT)
        val outFast = builder.buildChunkGeometry(world, chunk, resolver, leavesQualityMode = LeavesQualityMode.FAST)
        val outFancy = builder.buildChunkGeometry(world, chunk, resolver, leavesQualityMode = LeavesQualityMode.FANCY)
        val outFancier = builder.buildChunkGeometry(world, chunk, resolver, leavesQualityMode = LeavesQualityMode.FANCIER)
        val outSmart = builder.buildChunkGeometry(world, chunk, resolver, leavesQualityMode = LeavesQualityMode.SMART)
        val outSmartLowFps = builder.buildChunkGeometry(world, chunk, resolver, leavesQualityMode = LeavesQualityMode.SMART, fpsEstimate = 20)
        val outSmartHighFps = builder.buildChunkGeometry(world, chunk, resolver, leavesQualityMode = LeavesQualityMode.SMART, fpsEstimate = 90)
        val outPro = builder.buildChunkGeometry(world, chunk, resolver, leavesQualityMode = LeavesQualityMode.PRO)

        assertTrue("Fast leaves should emit opaque pass faces", outFast.opaqueFacesCount > 0 && outFast.cutoutFacesCount == 0)
        assertTrue("Default/Fancy leaves should emit cutout pass faces", outDefault.cutoutFacesCount > 0 && outFancy.cutoutFacesCount > 0)
        assertTrue("Pro leaves should emit cutout outer faces", outPro.cutoutFacesCount > 0)
        assertTrue("Fancier must keep more or equal leaf faces than Smart/Fast", outFancier.cutoutFacesCount >= outSmart.cutoutFacesCount)
        assertTrue("Fast (${outFast.opaqueFacesCount}) should cull interior leaf faces vs Fancier (${outFancier.cutoutFacesCount})", outFast.opaqueFacesCount < outFancier.cutoutFacesCount)
        assertNotEquals(
            "Smart mode should adapt between low FPS and high FPS",
            Triple(outSmartLowFps.opaqueFacesCount, outSmartLowFps.cutoutFacesCount, outSmartLowFps.culledFacesCount),
            Triple(outSmartHighFps.opaqueFacesCount, outSmartHighFps.cutoutFacesCount, outSmartHighFps.culledFacesCount)
        )
    }

    @Test
    fun smoothLightingAndAmbientOcclusionAffectGeneratedMeshVertices() {
        val (world, chunk) = buildWorldWithSolidAndLightCorner()
        val builder = ChunkGeometryBuilder()
        val resolver = com.nitrous.tessellate.world.AtlasTileResolver { 1 }

        val outFlatNoAo = builder.buildChunkGeometry(
            world, chunk, resolver,
            smoothLightingConfig = SmoothLightingConfig(enabled = false, profile = SmoothLightingProfile.BASIC, interpolation = false),
            ambientOcclusionEnabled = false
        )
        val outSmoothAo = builder.buildChunkGeometry(
            world, chunk, resolver,
            smoothLightingConfig = SmoothLightingConfig.forProfile(enabled = true, profile = SmoothLightingProfile.AGONY),
            ambientOcclusionEnabled = true
        )
        assertTrue(
            "AO must darken at least one corner around the stone wall (opaqueFaces=${outSmoothAo.opaqueFacesCount}, culled=${outSmoothAo.culledFacesCount}, fastPath=${builder.lastFastPathFaceCount}, darkened=${builder.lastAoDarkenedCornerCount}, stoneId=${BlockType.STONE.id}, stoneOpaque=${BlockType.STONE.isOpaque}, chunkEmpty=${chunk.isEmpty}, wallAt655=${chunk.getBlockIdUnchecked(6,5,5)})",
            builder.lastAoDarkenedCornerCount > 0
        )
        assertNotEquals(
            "Smooth lighting + AO must produce different vertex data than flat unoccluded meshing",
            outFlatNoAo.opaqueVertices.take(outFlatNoAo.opaqueVertexFloatLength),
            outSmoothAo.opaqueVertices.take(outSmoothAo.opaqueVertexFloatLength)
        )
    }

    @Test
    fun layer2LightSourceAndSmoothConfigAreWiredThroughTessellateEngine() {
        val engine = newEngine()
        engine.initializeStartup()

        engine.updateAndPersistSettings {
            it.copy(
                layer2LightSource = "live_light",
                smoothLightingProfile = "agony",
                smoothLightingBlockShapeEval = "full",
                ambientOcclusionEnabled = false
            )
        }
        assertEquals(Layer2LightSource.LIVE_LIGHT, engine.worldScene.worldRenderer.layer2LightSource)
        assertEquals(SmoothLightingProfile.AGONY, engine.worldScene.worldRenderer.smoothLightingConfig.profile)
        assertFalse(engine.worldScene.worldRenderer.ambientOcclusionEnabled)

        engine.updateAndPersistSettings { it.copy(layer2LightSource = "chunk_data") }
        assertEquals(Layer2LightSource.CHUNK_DATA, engine.worldScene.worldRenderer.layer2LightSource)

        // ChunkMesh honors forwarded config too
        val (world, chunk) = buildLeafCanopyWorld()
        val mesh = ChunkMesh(chunk)
        mesh.generateMeshData(world, engine.texturePipeline, leavesQualityMode = LeavesQualityMode.FAST)
        assertTrue(mesh.opaqueFacesCount > 0 && mesh.cutoutFacesCount == 0)
    }

    @Test
    fun qualityJsonIncludesNewSmoothLightingAndTextureFilteringSettings() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val json = ctx.assets.open("content/settings/quality.json").bufferedReader().use { it.readText() }
        for (id in listOf(
            "tessellate:smooth_lighting",
            "tessellate:smooth_lighting_profile",
            "tessellate:smooth_lighting_interpolation",
            "tessellate:smooth_lighting_block_shape_eval",
            "tessellate:smooth_lighting_bitwise_opt",
            "tessellate:smooth_lighting_bitwise_simd",
            "tessellate:minification_filter",
            "tessellate:magnification_filter",
            "tessellate:anisotropic_level",
            "tessellate:lod_bias",
            "tessellate:mip_cap"
        )) {
            assertTrue("quality.json missing $id", json.contains("\"$id\""))
        }
    }
}
