package com.nitrous.tessellate

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.entity.EntityRenderer
import com.nitrous.tessellate.item.Item
import com.nitrous.tessellate.item.ItemRegistry
import com.nitrous.tessellate.item.ItemType
import com.nitrous.tessellate.item.ToolMaterialRegistry
import com.nitrous.tessellate.item.ToolTextures
import com.nitrous.tessellate.math.Matrix4
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.registry.Identifier
import com.nitrous.tessellate.texture.HslColorUtil
import com.nitrous.tessellate.texture.TextureConstants
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.ui.TexturedUiRenderer
import com.nitrous.tessellate.ui.UiBatchRenderer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs

/**
 * Verification test suite for TDD-026C: Component Rendering & HSL Tint.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd026cComponentRenderingAndHslTintTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "content").deleteRecursively()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
    }

    @After
    fun tearDown() {
        File(context.filesDir, "content").deleteRecursively()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
    }

    @Test
    fun `copper pickaxe in inventory shows untinted wooden stick and orange head without debug texture`() {
        val uiRenderer = TexturedUiRenderer(context, com.nitrous.tessellate.core.TessellateEngine(context))
        val copperId = "tessellate:copper_pickaxe"

        val resolvedPrimary = uiRenderer.resolveItemTextureId(copperId)
        assertNotEquals(
            "Tool item must not fall back to proto_debugbug",
            TextureConstants.PROTO_DEBUG_BUG,
            resolvedPrimary
        )
        assertEquals(TextureConstants.TOOL_STICK, resolvedPrimary)

        val layers = uiRenderer.resolveItemIconLayers(copperId)
        assertEquals("Tool icon must resolve to 2 layers (base + head)", 2, layers.size)

        val baseLayer = layers[0]
        assertEquals(TextureConstants.TOOL_STICK, baseLayer.textureId)
        assertEquals(0f, baseLayer.hslShiftH, 0.001f)
        assertEquals(0f, baseLayer.hslShiftS, 0.001f)
        assertEquals(0f, baseLayer.hslShiftL, 0.001f)

        val headLayer = layers[1]
        assertEquals(TextureConstants.TOOL_PICKAXE_HEAD, headLayer.textureId)
        assertEquals(30f, headLayer.hslShiftH, 0.001f)
        assertEquals(80f, headLayer.hslShiftS, 0.001f)
        assertEquals(-10f, headLayer.hslShiftL, 0.001f)

        // Load actual bundled tool_stick.png and tool_pickaxe_head.png assets and verify Copper HSL tinting
        assertTrue(TextureConstants.ALL_ASSET_IDS.contains(TextureConstants.TOOL_STICK))
        assertTrue(TextureConstants.ALL_ASSET_IDS.contains(TextureConstants.TOOL_PICKAXE_HEAD))

        val pipeline = TexturePipeline(context)
        assertTrue(
            "Bundled tool_stick.png must load cleanly from assets",
            pipeline.loadTexture(TextureConstants.TOOL_STICK, TextureConstants.getAssetPath(TextureConstants.TOOL_STICK))
        )
        assertTrue(
            "Bundled tool_pickaxe_head.png must load cleanly from assets",
            pipeline.loadTexture(TextureConstants.TOOL_PICKAXE_HEAD, TextureConstants.getAssetPath(TextureConstants.TOOL_PICKAXE_HEAD))
        )

        val decodeOpts = BitmapFactory.Options().apply { inScaled = false }
        val stickBmp = context.assets.open(TextureConstants.getAssetPath(TextureConstants.TOOL_STICK)).use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        }!!
        val headBmp = context.assets.open(TextureConstants.getAssetPath(TextureConstants.TOOL_PICKAXE_HEAD)).use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        }!!

        var stickOpaqueCount = 0
        for (y in 0 until stickBmp.height) {
            for (x in 0 until stickBmp.width) {
                val px = stickBmp.getPixel(x, y)
                if (Color.alpha(px) > 0) {
                    stickOpaqueCount++
                    val r = Color.red(px)
                    val g = Color.green(px)
                    val b = Color.blue(px)
                    assertTrue("Wooden stick pixels must be warm brown (R > G > B)", r > g && g > b)
                    val untinted = HslColorUtil.applyHslShiftColor(px, 0f, 0f, 0f)
                    assertEquals("Untinted stick color must remain exact", px, untinted)
                }
            }
        }
        assertTrue("Stick texture must contain wooden pixels", stickOpaqueCount > 10)

        var headOpaqueCount = 0
        for (y in 0 until headBmp.height) {
            for (x in 0 until headBmp.width) {
                val px = headBmp.getPixel(x, y)
                if (Color.alpha(px) > 0) {
                    headOpaqueCount++
                    val tinted = HslColorUtil.applyHslShiftColor(
                        px,
                        headLayer.hslShiftH,
                        headLayer.hslShiftS,
                        headLayer.hslShiftL
                    )
                    val r = Color.red(tinted)
                    val g = Color.green(tinted)
                    val b = Color.blue(tinted)
                    assertTrue(
                        "Copper HSL shift [30, 80, -10] must produce orange (R > G > B), got ($r,$g,$b)",
                        r > g && g > b
                    )
                }
            }
        }
        assertTrue("Pickaxe head texture must contain metallic pixels", headOpaqueCount > 10)

        stickBmp.recycle()
        headBmp.recycle()
    }

    @Test
    fun `diamond pickaxe in inventory shows untinted stick and cyan head`() {
        val diamondPickaxeJson = """
            {
              "id": "tessellate:diamond_pickaxe",
              "display_name": "Diamond Pickaxe",
              "item_type": "TOOL",
              "tool_type": "pickaxe",
              "material": "tessellate:diamond",
              "textures": {
                "base": "tool_stick",
                "head": "tool_pickaxe_head"
              }
            }
        """.trimIndent()
        AndroidRegistryBootstrap.initialize(
            context = context,
            extraItemJsons = listOf(diamondPickaxeJson),
            forceReinitialize = true
        )

        val uiRenderer = TexturedUiRenderer(context, com.nitrous.tessellate.core.TessellateEngine(context))
        val layers = uiRenderer.resolveItemIconLayers("tessellate:diamond_pickaxe")
        assertEquals(2, layers.size)
        assertEquals(TextureConstants.TOOL_STICK, layers[0].textureId)
        assertEquals(0f, layers[0].hslShiftH, 0.001f)
        assertEquals(TextureConstants.TOOL_PICKAXE_HEAD, layers[1].textureId)
        assertEquals(180f, layers[1].hslShiftH, 0.001f)
        assertEquals(85f, layers[1].hslShiftS, 0.001f)
        assertEquals(10f, layers[1].hslShiftL, 0.001f)

        val decodeOpts = BitmapFactory.Options().apply { inScaled = false }
        val headBmp = context.assets.open(TextureConstants.getAssetPath(TextureConstants.TOOL_PICKAXE_HEAD)).use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        }!!
        var checked = 0
        for (y in 0 until headBmp.height) {
            for (x in 0 until headBmp.width) {
                val px = headBmp.getPixel(x, y)
                if (Color.alpha(px) > 0) {
                    checked++
                    val tinted = HslColorUtil.applyHslShiftColor(
                        px,
                        layers[1].hslShiftH,
                        layers[1].hslShiftS,
                        layers[1].hslShiftL
                    )
                    val r = Color.red(tinted)
                    val g = Color.green(tinted)
                    val b = Color.blue(tinted)
                    assertTrue(
                        "Diamond HSL shift [180, 85, 10] must produce cyan (G > R and B > R), got ($r,$g,$b)",
                        g > r && b > r && abs(g - b) <= 2
                    )
                }
            }
        }
        assertTrue(checked > 10)
        headBmp.recycle()
    }

    @Test
    fun `batch renderer flushes between base stick and tinted head so tint never leaks`() {
        val uiRenderer = TexturedUiRenderer(context, com.nitrous.tessellate.core.TessellateEngine(context))
        val batcher = UiBatchRenderer()
        val ortho = Matrix4.create()
        Matrix4.ortho(ortho, 0f, 1280f, 720f, 0f, -1f, 1f)

        val handleMap = mapOf(
            TextureConstants.TOOL_STICK to 101,
            TextureConstants.TOOL_PICKAXE_HEAD to 102,
            TextureConstants.BLOCK_STONE to 103
        )

        batcher.begin(ortho)
        // Draw Copper Pickaxe followed immediately by a Stone block icon
        uiRenderer.emitItemIconToBatcher(
            batcher = batcher,
            resolveHandle = { id -> handleMap[id] ?: 999 },
            itemId = "tessellate:copper_pickaxe",
            x = 100f, y = 100f, width = 32f, height = 32f
        )
        uiRenderer.emitItemIconToBatcher(
            batcher = batcher,
            resolveHandle = { id -> handleMap[id] ?: 999 },
            itemId = "tessellate:stone",
            x = 140f, y = 100f, width = 32f, height = 32f
        )
        batcher.endFrame()

        val batches = batcher.lastFrameBatches
        assertEquals(
            "Stick (untinted), Head (HSL tinted), and following Stone (untinted) must flush into 3 separate batches",
            3,
            batches.size
        )

        // Batch 0: Wooden stick (untinted)
        assertEquals(101, batches[0].textureHandle)
        assertEquals(1, batches[0].quadCount)
        assertEquals(0f, batches[0].hslShiftX, 0.001f)
        assertEquals(0f, batches[0].hslShiftY, 0.001f)
        assertEquals(0f, batches[0].hslShiftZ, 0.001f)

        // Batch 1: Pickaxe head (Copper HSL shift)
        assertEquals(102, batches[1].textureHandle)
        assertEquals(1, batches[1].quadCount)
        assertEquals(30f, batches[1].hslShiftX, 0.001f)
        assertEquals(80f, batches[1].hslShiftY, 0.001f)
        assertEquals(-10f, batches[1].hslShiftZ, 0.001f)

        // Batch 2: Stone block (untinted — tint did not leak)
        assertEquals(103, batches[2].textureHandle)
        assertEquals(1, batches[2].quadCount)
        assertEquals(0f, batches[2].hslShiftX, 0.001f)
        assertEquals(0f, batches[2].hslShiftY, 0.001f)
        assertEquals(0f, batches[2].hslShiftZ, 0.001f)

        // Also verify same-handle HSL change forces a flush cleanly
        batcher.begin(ortho)
        batcher.pushTexturedQuad(200, 0f, 0f, 16f, 16f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, hslShiftX = 0f, hslShiftY = 0f, hslShiftZ = 0f)
        batcher.pushTexturedQuad(200, 0f, 0f, 16f, 16f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, hslShiftX = 30f, hslShiftY = 80f, hslShiftZ = -10f)
        batcher.pushTexturedQuad(200, 16f, 0f, 16f, 16f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, hslShiftX = 0f, hslShiftY = 0f, hslShiftZ = 0f)
        batcher.endFrame()

        assertEquals("Even with identical texture handle, uHslShift transition must flush between quads", 3, batcher.lastFrameFlushCount)
    }

    @Test
    fun `first person hand resolves tool, block, and empty hand specs and shader exposes uHslShift`() {
        val copperPickaxe = ItemRegistry.get("tessellate:copper_pickaxe")!!
        val toolSpec = EntityRenderer.resolveFirstPersonHandSpec(copperPickaxe)
        assertEquals(EntityRenderer.FirstPersonHandMode.TOOL, toolSpec.mode)
        assertEquals(TextureConstants.TOOL_STICK, toolSpec.baseTextureId)
        assertEquals(TextureConstants.TOOL_PICKAXE_HEAD, toolSpec.headTextureId)
        assertEquals(30f, toolSpec.hslShiftH, 0.001f)
        assertEquals(80f, toolSpec.hslShiftS, 0.001f)
        assertEquals(-10f, toolSpec.hslShiftL, 0.001f)

        val stoneSpec = EntityRenderer.resolveFirstPersonHandSpec(ItemRegistry.STONE)
        assertEquals(EntityRenderer.FirstPersonHandMode.BLOCK, stoneSpec.mode)
        assertEquals(TextureConstants.BLOCK_STONE, stoneSpec.baseTextureId)
        assertNull(stoneSpec.headTextureId)
        assertEquals(0f, stoneSpec.hslShiftH, 0.001f)

        val emptySpec = EntityRenderer.resolveFirstPersonHandSpec(null)
        assertEquals(EntityRenderer.FirstPersonHandMode.EMPTY_HAND, emptySpec.mode)
        assertEquals(TextureConstants.PROTO_DIRT, emptySpec.baseTextureId)
        assertEquals(0.92f, emptySpec.tintR, 0.001f)
        assertEquals(0.72f, emptySpec.tintG, 0.001f)
        assertEquals(0.58f, emptySpec.tintB, 0.001f)

        val airSpec = EntityRenderer.resolveFirstPersonHandSpec(ItemRegistry.AIR)
        assertEquals(EntityRenderer.FirstPersonHandMode.EMPTY_HAND, airSpec.mode)

        val uiFrag = UiBatchRenderer.createFragmentShaderSource()
        assertTrue(uiFrag.contains("uniform vec3 uHslShift;"))
        assertTrue(uiFrag.contains("tessApplyHslShift"))

        val entityFrag = EntityRenderer.createEntityFragmentShaderSource()
        assertTrue(entityFrag.contains("uniform vec3 uHslShift;"))
        assertTrue(entityFrag.contains("tessApplyHslShift"))
    }
}
