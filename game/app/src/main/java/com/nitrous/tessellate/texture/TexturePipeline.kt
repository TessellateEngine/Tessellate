package com.nitrous.tessellate.texture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.opengl.GLES30
import android.opengl.GLUtils
import android.util.Log
import com.nitrous.tessellate.core.ITexturePipeline
import com.nitrous.tessellate.core.TextureDiagnostic
import com.nitrous.tessellate.graphics.BitmapTextureHelper
import com.nitrous.tessellate.graphics.GlConstants
import com.nitrous.tessellate.graphics.GlesGraphicsBackend
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.world.AtlasTileResolver
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkMesh
import com.nitrous.tessellate.world.ChunkMeshPrebuilder
import com.nitrous.tessellate.world.MagnificationFilterMode
import com.nitrous.tessellate.world.MinificationFilterMode
import com.nitrous.tessellate.world.PrebuiltChunkMesh
import com.nitrous.tessellate.world.World
import java.io.IOException

enum class TextureFilterMode {
    NEAREST, // Pixel-perfect voxel retro filtering
    LINEAR   // Bilinear filtering
}

data class TextureUvRect(
    val uMin: Float,
    val vMin: Float,
    val uMax: Float,
    val vMax: Float
)

/**
 * Robust OpenGL ES 3.0 texture pipeline for Tessellate.
 * Manages prototype texture loading from assets, pixel-art filtering,
 * mipmap generation, texture atlas construction, and missing texture diagnostics.
 */
class TexturePipeline(
    private val context: Context,
    private val graphicsBackend: GraphicsBackend = GlesGraphicsBackend(),
    private val assetStreamOpener: (String) -> java.io.InputStream = { path -> context.assets.open(path) }
) : ITexturePipeline, ChunkMeshPrebuilder, AtlasTileResolver {

    override fun getTileIndex(textureId: String): Int = getAtlasTileIndex(textureId)

    override fun buildPrebuiltMesh(world: World, chunk: Chunk): PrebuiltChunkMesh {
        return ChunkMesh(chunk).apply {
            generateMeshData(world, this@TexturePipeline)
        }
    }

    private val textureHandles = mutableMapOf<String, Int>()
    private val diagnostics = mutableMapOf<String, TextureDiagnostic>()
    private val loadedBitmaps = mutableMapOf<String, Bitmap>()
    private val loadedAstcTextures = mutableMapOf<String, ParsedAstcTexture>()
    private val loggedPathDecisions = HashSet<String>()
    @Volatile
    private var atlasUvMap: Map<String, TextureUvRect> = emptyMap()

    @Volatile
    private var filterModeDirty: Boolean = false

    @Volatile
    var filterMode: TextureFilterMode = TextureFilterMode.NEAREST
        set(value) {
            field = value
            filterModeDirty = true
        }

    @Volatile
    var mipmappingEnabled: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                filterModeDirty = true
            }
        }

    @Volatile
    var anisotropicFilteringEnabled: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                filterModeDirty = true
            }
        }

    @Volatile
    var minificationFilter: MinificationFilterMode = MinificationFilterMode.TRILINEAR
        set(value) {
            if (field != value) {
                field = value
                filterModeDirty = true
            }
        }

    @Volatile
    var magnificationFilter: MagnificationFilterMode = MagnificationFilterMode.NEAREST
        set(value) {
            if (field != value) {
                field = value
                filterModeDirty = true
            }
        }

    @Volatile
    var lodBias: Float = 0.0f
        set(value) {
            val clamped = if (value.isFinite()) value.coerceIn(-1.0f, 2.0f) else 0.0f
            if (field != clamped) {
                field = clamped
            }
        }

    /**
     * Maximum mipmap level uploaded for the 128x128 (4x4 grid of 32x32 cells) atlas.
     * Strictly clamped to `0..3` so mip level 4+ cannot bleed across adjacent tile gutters.
     */
    @Volatile
    var mipCap: Int = ATLAS_MAX_MIP_LEVEL
        set(value) {
            val clamped = value.coerceIn(0, ATLAS_MAX_MIP_LEVEL)
            if (field != clamped) {
                field = clamped
                filterModeDirty = true
            }
        }

    /**
     * TDD-035.7b §3: Unbounded requested anisotropic filtering level queued while in Settings.
     * Deliberately NOT clamped at setting level; hardware limit is checked only on GL upload.
     * NOT applied until [commitDeferredAnisotropy] runs after leaving Settings.
     */
    @Volatile
    var pendingAnisotropicLevel: Int = 8
        private set

    @Volatile
    var appliedRequestedAnisotropicLevel: Int = 8
        private set

    @Volatile
    var isAnisotropicSupported: Boolean = false
        private set

    @Volatile
    var maxHardwareAnisotropy: Float = 1.0f
        private set

    @Volatile
    var appliedAtlasAnisotropy: Float = 1.0f
        private set

    val hasPendingDeferredAnisotropy: Boolean
        get() = pendingAnisotropicLevel != appliedRequestedAnisotropicLevel

    val anisotropyStatusMessage: String
        get() = if (!isAnisotropicSupported) {
            "Unavailable on this device (GL_EXT_texture_filter_anisotropic missing)"
        } else if (pendingAnisotropicLevel.toFloat() > maxHardwareAnisotropy) {
            "Requested ${pendingAnisotropicLevel}x (device max ${maxHardwareAnisotropy.toInt()}x)"
        } else {
            "Active ${appliedAtlasAnisotropy.toInt()}x"
        }

    fun setRequestedAnisotropicLevel(level: Int) {
        // Store verbatim with NO clamp on the setting itself; defer GL apply until leaving Settings.
        pendingAnisotropicLevel = level
    }

    /**
     * Commits any queued anisotropic filtering level change when the user leaves the Settings screen.
     */
    fun commitDeferredAnisotropy(): Boolean {
        val pending = pendingAnisotropicLevel
        if (pending == appliedRequestedAnisotropicLevel) return false
        appliedRequestedAnisotropicLevel = pending
        filterModeDirty = true
        return true
    }

    @Volatile
    var isAstcSupported: Boolean = false
        private set

    @Volatile
    var allowAstcTextures: Boolean = true

    private var proceduralDebugHandle: Int = 0
    var atlasTextureHandle: Int = 0
        private set

    private var isGlInitialized: Boolean = false

    // TDD-035.5b §7: Three 1024x1024 static atlases + separate dynamic animated textures
    private val animatedTextureIds = HashSet<String>()

    fun markAnimatedTexture(textureId: String, animated: Boolean = true) {
        synchronized(animatedTextureIds) {
            if (animated) animatedTextureIds.add(textureId) else animatedTextureIds.remove(textureId)
        }
    }

    fun isAnimatedTexture(textureId: String): Boolean = synchronized(animatedTextureIds) {
        textureId in animatedTextureIds
    }

    fun getAnimatedTextureIds(): Set<String> = synchronized(animatedTextureIds) {
        animatedTextureIds.toSet()
    }

    fun getAtlasDomain(textureId: String): AtlasDomain? {
        return AtlasLayoutManager.classifyDomain(textureId, isAnimatedTexture(textureId))
    }

    fun getAtlasMemoryComparison(): AtlasMemoryComparison = AtlasLayoutManager.memoryComparison()

    /**
     * Initializes GL-dependent texture resources.
     * MUST be called from the OpenGL render thread inside onSurfaceCreated.
     */
    fun initGl(buildAtlasNow: Boolean = true) {
        isGlInitialized = true
        probeAnisotropyCapability()
        probeAstcCapability()
        createProceduralFallback()
        reloadAll(buildAtlasNow = false)
        if (buildAtlasNow) {
            buildAtlas()
        }
    }

    internal fun probeAstcCapability() {
        val extensions = graphicsBackend.queryExtensions()
        val supported = AstcAssetParser.isAstcLdrSupported(extensions)
        isAstcSupported = supported
        Log.i(
            TAG,
            "ASTC LDR capability: supported=$supported (allowAstcTextures=$allowAstcTextures)"
        )
    }

    internal fun probeAnisotropyCapability() {
        val extensions = graphicsBackend.queryExtensions() ?: try {
            GLES30.glGetString(GLES30.GL_EXTENSIONS)
        } catch (_: Throwable) {
            null
        }
        val supported = extensions?.contains(EXT_TEXTURE_FILTER_ANISOTROPIC, ignoreCase = true) == true
        isAnisotropicSupported = supported
        if (supported && graphicsBackend is GlesGraphicsBackend) {
            val maxBuf = FloatArray(1)
            GLES30.glGetFloatv(GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT, maxBuf, 0)
            val hwMax = maxBuf[0]
            maxHardwareAnisotropy = if (hwMax.isFinite() && hwMax >= 1.0f) hwMax else TARGET_ANISOTROPY
        } else if (supported) {
            maxHardwareAnisotropy = TARGET_ANISOTROPY
        } else {
            maxHardwareAnisotropy = 1.0f
        }
        appliedAtlasAnisotropy = computeEffectiveAnisotropy()
    }

    fun computeEffectiveAtlasMinFilter(
        mode: TextureFilterMode = filterMode,
        minMode: MinificationFilterMode = minificationFilter
    ): Int {
        if (!mipmappingEnabled) {
            return when (minMode) {
                MinificationFilterMode.NEAREST -> GLES30.GL_NEAREST
                MinificationFilterMode.BILINEAR,
                MinificationFilterMode.TRILINEAR -> when (mode) {
                    TextureFilterMode.NEAREST -> GLES30.GL_NEAREST
                    TextureFilterMode.LINEAR -> GLES30.GL_LINEAR
                }
            }
        }
        return when (minMode) {
            MinificationFilterMode.NEAREST -> GLES30.GL_NEAREST_MIPMAP_NEAREST
            MinificationFilterMode.BILINEAR -> GLES30.GL_LINEAR_MIPMAP_NEAREST
            MinificationFilterMode.TRILINEAR -> GLES30.GL_LINEAR_MIPMAP_LINEAR
        }
    }

    fun computeEffectiveAtlasMagFilter(magMode: MagnificationFilterMode = magnificationFilter): Int {
        return when (magMode) {
            MagnificationFilterMode.NEAREST -> GLES30.GL_NEAREST
            MagnificationFilterMode.BILINEAR -> GLES30.GL_LINEAR
        }
    }

    fun computeEffectiveAnisotropy(maxSupported: Float = maxHardwareAnisotropy): Float {
        if (!anisotropicFilteringEnabled || !isAnisotropicSupported) return 1.0f
        if (!maxSupported.isFinite() || maxSupported < 1.0f) return 1.0f
        val requested = appliedRequestedAnisotropicLevel
        if (requested <= 1) return 1.0f
        return minOf(requested.toFloat(), maxSupported).coerceAtLeast(1.0f)
    }

    private fun createProceduralFallback() {
        if (proceduralDebugHandle != 0) {
            graphicsBackend.deleteTexture(proceduralDebugHandle)
            proceduralDebugHandle = 0
        }

        val size = 16
        val bitmap = try {
            Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        } catch (oom: OutOfMemoryError) {
            Log.e(TAG, "OOM creating procedural fallback texture", oom)
            return
        }
        for (y in 0 until size) {
            for (x in 0 until size) {
                // Magenta and black diagnostic checkerboard
                val isMagenta = ((x / 4) + (y / 4)) % 2 == 0
                val color = if (isMagenta) Color.rgb(255, 0, 255) else Color.BLACK
                bitmap.setPixel(x, y, color)
            }
        }
        proceduralDebugHandle = uploadBitmapToGl(bitmap, TextureFilterMode.NEAREST)
        bitmap.recycle()
    }

    override fun loadTexture(id: String, assetPath: String): Boolean {
        if (TextureConstants.isAstcCandidate(id)) {
            if (isGlInitialized && allowAstcTextures && isAstcSupported) {
                if (tryLoadAstcAsset(id)) {
                    return true
                }
            } else {
                val reason = when {
                    !allowAstcTextures -> "ASTC disabled by runtime/SafeMode override"
                    !isAstcSupported -> "GL_KHR_texture_compression_astc_ldr unsupported"
                    else -> "GL context not initialized"
                }
                logPathDecisionOnce(id, "png_gate", "Loading PNG for '$id' ($reason)")
            }
        }

        loadedAstcTextures.remove(id)
        try {
            assetStreamOpener(assetPath).use { inputStream ->
                val options = BitmapFactory.Options().apply {
                    inScaled = false
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val bitmap = BitmapFactory.decodeStream(inputStream, null, options)
                if (bitmap == null) {
                    val msg = "BitmapFactory returned null for asset: $assetPath"
                    Log.e(TAG, msg)
                    diagnostics[id] = TextureDiagnostic(id, isSuccess = false, isFallback = true, message = msg)
                    return false
                }

                val previousBitmap = loadedBitmaps.put(id, bitmap)
                if (previousBitmap != null && previousBitmap !== bitmap && !previousBitmap.isRecycled) {
                    previousBitmap.recycle()
                }

                if (isGlInitialized) {
                    val previousHandle = textureHandles[id]
                    if (previousHandle != null && previousHandle != 0 && previousHandle != proceduralDebugHandle) {
                        graphicsBackend.deleteTexture(previousHandle)
                    }
                    val handle = if (isUiTextureId(id)) {
                        uploadUiBitmapToGl(bitmap)
                    } else {
                        uploadBitmapToGl(bitmap, filterMode)
                    }
                    textureHandles[id] = handle
                }

                diagnostics[id] = TextureDiagnostic(
                    textureId = id,
                    isSuccess = true,
                    isFallback = false,
                    message = "Loaded ${bitmap.width}x${bitmap.height} ARGB_8888 texture from $assetPath"
                )
                Log.i(TAG, "Successfully loaded prototype texture '$id' ($assetPath)")
                return true
            }
        } catch (e: IOException) {
            val msg = "Asset not found: $assetPath (${e.message})"
            Log.w(TAG, "Diagnosing missing texture '$id': $msg")
            diagnostics[id] = TextureDiagnostic(id, isSuccess = false, isFallback = true, message = msg)
            return false
        } catch (e: Exception) {
            val msg = "Unexpected error loading $id: ${e.message}"
            Log.e(TAG, msg, e)
            diagnostics[id] = TextureDiagnostic(id, isSuccess = false, isFallback = true, message = msg)
            return false
        }
    }

    private fun tryLoadAstcAsset(id: String): Boolean {
        val astcPath = TextureConstants.getAstcAssetPath(id)
        val rawBytes = try {
            assetStreamOpener(astcPath).use { it.readBytes() }
        } catch (_: IOException) {
            logPathDecisionOnce(id, "astc_missing", "ASTC asset missing ($astcPath); falling back to PNG")
            return false
        } catch (t: Throwable) {
            logPathDecisionOnce(id, "astc_read_err", "ASTC asset read failed ($astcPath: ${t.message}); falling back to PNG")
            return false
        }

        val parsed = when (val parseResult = AstcAssetParser.parse(rawBytes)) {
            is AstcParseResult.Success -> parseResult.texture
            is AstcParseResult.Invalid -> {
                logPathDecisionOnce(id, "astc_invalid", "Malformed ASTC asset $astcPath (${parseResult.reason}); falling back to PNG")
                return false
            }
        }

        val handle = uploadAstcTextureToGl(id, parsed)
        if (handle == 0) {
            logPathDecisionOnce(id, "astc_upload_fail", "ASTC GL upload failed for '$id'; falling back to PNG")
            return false
        }

        val previousHandle = textureHandles[id]
        if (previousHandle != null && previousHandle != 0 && previousHandle != proceduralDebugHandle && previousHandle != handle) {
            graphicsBackend.deleteTexture(previousHandle)
        }
        val previousBitmap = loadedBitmaps.remove(id)
        if (previousBitmap != null && !previousBitmap.isRecycled) {
            previousBitmap.recycle()
        }

        textureHandles[id] = handle
        loadedAstcTextures[id] = parsed
        diagnostics[id] = TextureDiagnostic(
            textureId = id,
            isSuccess = true,
            isFallback = false,
            message = "Loaded ${parsed.width}x${parsed.height} ASTC_${parsed.blockWidth}x${parsed.blockHeight} from $astcPath"
        )
        logPathDecisionOnce(
            id,
            "astc_ok",
            "Loaded ASTC ${parsed.blockWidth}x${parsed.blockHeight} (${parsed.width}x${parsed.height}) for '$id' without CPU Bitmap decode"
        )
        return true
    }

    private fun uploadAstcTextureToGl(id: String, parsed: ParsedAstcTexture): Int {
        val handle = graphicsBackend.createTexture()
        if (handle == 0) {
            Log.e(TAG, "Failed to allocate GL texture handle for ASTC asset '$id'")
            return 0
        }

        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, handle)
        graphicsBackend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_S, GlConstants.GL_CLAMP_TO_EDGE)
        graphicsBackend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_T, GlConstants.GL_CLAMP_TO_EDGE)
        val filterParam = if (isUiTextureId(id) || filterMode == TextureFilterMode.NEAREST) {
            GlConstants.GL_NEAREST
        } else {
            GlConstants.GL_LINEAR
        }
        graphicsBackend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_MIN_FILTER, filterParam)
        graphicsBackend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_MAG_FILTER, filterParam)

        val directBuffer = parsed.toDirectPayloadBuffer()
        val uploaded = graphicsBackend.compressedTexImage2D(
            target = GlConstants.GL_TEXTURE_2D,
            level = 0,
            internalFormat = parsed.glInternalFormat,
            width = parsed.width,
            height = parsed.height,
            border = 0,
            data = directBuffer
        )
        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, 0)
        if (!uploaded) {
            graphicsBackend.deleteTexture(handle)
            return 0
        }
        return handle
    }

    private fun logPathDecisionOnce(id: String, outcome: String, message: String) {
        val key = "$id:$outcome"
        if (loggedPathDecisions.add(key)) {
            Log.i(TAG, message)
        }
    }

    private fun isUiTextureId(id: String): Boolean {
        return TextureConstants.ALL_UI_IDS.contains(id) ||
            TextureConstants.ALL_CONTROLLER_IDS.contains(id) ||
            TextureConstants.ALL_TOOL_IDS.contains(id)
    }

    /**
     * Stitches block and prototype textures into a unified 128x128 power-of-two texture atlas
     * (4x4 grid of 32x32 padded cells around each 16x16 inner texture) enabling single-draw-call
     * chunk rendering with safe trilinear mipmapping and zero neighbor/magenta bleed.
     */
    fun buildAtlas() {
        val atlasBitmap = createAtlasBitmap()
        if (!isGlInitialized) {
            atlasBitmap.recycle()
            return
        }

        if (atlasTextureHandle != 0) {
            graphicsBackend.deleteTexture(atlasTextureHandle)
            atlasTextureHandle = 0
        }

        atlasTextureHandle = uploadAtlasBitmapToGl(atlasBitmap, filterMode)
        atlasBitmap.recycle()
        Log.i(TAG, "Generated Padded Texture Atlas (${ATLAS_SIZE}x${ATLAS_SIZE}, handle: $atlasTextureHandle)")
    }

    /**
     * Generates the CPU-side 128x128 RGBA atlas bitmap with 2-pixel (and cell-safe) extruded edge
     * padding around each 16x16 tile and updates [atlasUvMap] to point strictly to the inner 16x16 region.
     */
    fun createAtlasBitmap(): Bitmap {
        val nextUvMap = HashMap<String, TextureUvRect>(ATLAS_TILE_GRID.size + PROCEDURAL_ATLAS_TILES.size)

        val atlasBitmap = Bitmap.createBitmap(ATLAS_SIZE, ATLAS_SIZE, Bitmap.Config.ARGB_8888)
        atlasBitmap.eraseColor(Color.TRANSPARENT)

        for ((id, gridCoord) in ATLAS_TILE_GRID) {
            val (col, row) = gridCoord
            val cellX = col * ATLAS_CELL_STRIDE
            val cellY = row * ATLAS_CELL_STRIDE
            val innerX = cellX + ATLAS_INNER_OFFSET
            val innerY = cellY + ATLAS_INNER_OFFSET

            val bmp = loadedBitmaps[id]
            if (bmp != null) {
                blitTileWithExtrudedPadding(
                    source = bmp,
                    atlas = atlasBitmap,
                    cellX = cellX,
                    cellY = cellY,
                    innerX = innerX,
                    innerY = innerY
                )
            }

            val uMin = innerX.toFloat() / ATLAS_SIZE
            val vMin = innerY.toFloat() / ATLAS_SIZE
            val uMax = (innerX + ATLAS_TILE_SIZE).toFloat() / ATLAS_SIZE
            val vMax = (innerY + ATLAS_TILE_SIZE).toFloat() / ATLAS_SIZE
            nextUvMap[id] = TextureUvRect(uMin, vMin, uMax, vMax)
        }

        // Procedural fallback tiles for tree blocks when standalone PNGs aren't bundled
        for ((id, gridCoord) in PROCEDURAL_ATLAS_TILES) {
            val (col, row) = gridCoord
            val cellX = col * ATLAS_CELL_STRIDE
            val cellY = row * ATLAS_CELL_STRIDE
            val innerX = cellX + ATLAS_INNER_OFFSET
            val innerY = cellY + ATLAS_INNER_OFFSET

            val bmp = loadedBitmaps[id] ?: createProceduralBlockTile(id)
            blitTileWithExtrudedPadding(
                source = bmp,
                atlas = atlasBitmap,
                cellX = cellX,
                cellY = cellY,
                innerX = innerX,
                innerY = innerY
            )
            if (loadedBitmaps[id] == null) {
                bmp.recycle()
            }

            val uMin = innerX.toFloat() / ATLAS_SIZE
            val vMin = innerY.toFloat() / ATLAS_SIZE
            val uMax = (innerX + ATLAS_TILE_SIZE).toFloat() / ATLAS_SIZE
            val vMax = (innerY + ATLAS_TILE_SIZE).toFloat() / ATLAS_SIZE
            nextUvMap[id] = TextureUvRect(uMin, vMin, uMax, vMax)
        }

        atlasUvMap = nextUvMap
        rebuildOrderedTileRects(nextUvMap)
        return atlasBitmap
    }

    private fun createProceduralBlockTile(id: String): Bitmap {
        val w = ATLAS_TILE_SIZE
        val h = ATLAS_TILE_SIZE
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val color = when (id) {
                    TextureConstants.BLOCK_OAK_LOG -> {
                        val stripe = ((x * 7 + y * 3) % 5 == 0) || (x % 4 == 1)
                        if (stripe) Color.rgb(92, 62, 34) else Color.rgb(122, 86, 48)
                    }
                    TextureConstants.BLOCK_LEAVES -> {
                        val hole = ((x + y * 3) % 7 == 0) && ((x * y) % 3 == 0)
                        if (hole) Color.argb(175, 42, 118, 36) else Color.argb(245, 58, 148, 44)
                    }
                    TextureConstants.BLOCK_OAK_PLANKS -> {
                        val seamH = (y % 4 == 0)
                        val seamV = ((x + (y / 4) * 8) % 16 == 0)
                        when {
                            seamH || seamV -> Color.rgb(138, 102, 56)
                            ((x * 3 + y) % 7 == 0) -> Color.rgb(176, 134, 78)
                            else -> Color.rgb(194, 152, 92)
                        }
                    }
                    else -> Color.rgb(128, 128, 128)
                }
                bitmap.setPixel(x, y, color)
            }
        }
        return bitmap
    }

    /**
     * Generates crisp 16x16 procedural ARGB_8888 textures for composite tool layers:
     * - `tool_stick`: untinted diagonal wooden handle
     * - `tool_pickaxe_head`: neutral grayscale (`R == G == B`) head designed for HSL tinting
     */
    fun createProceduralToolBitmap(id: String): Bitmap {
        val size = ATLAS_TILE_SIZE
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.TRANSPARENT)

        when (id) {
            TextureConstants.TOOL_STICK -> {
                val woodDark = Color.rgb(104, 70, 34)
                val woodMid = Color.rgb(142, 96, 48)
                val woodLight = Color.rgb(178, 128, 72)

                // Diagonal shaft from bottom-left (2, 13) to top-right (12, 3)
                for (x in 2..12) {
                    val y = 15 - x
                    bitmap.setPixel(x, y, woodLight)
                    if (x - 1 >= 1) bitmap.setPixel(x - 1, y, woodDark)
                    if (y + 1 <= 14) bitmap.setPixel(x, y + 1, woodMid)
                }
                // Handle pommel cap
                bitmap.setPixel(1, 14, woodDark)
                bitmap.setPixel(2, 14, woodDark)
            }

            TextureConstants.TOOL_PICKAXE_HEAD -> {
                val shade = Color.rgb(116, 116, 116)
                val body = Color.rgb(172, 172, 172)
                val edge = Color.rgb(222, 222, 222)

                // Top horizontal blade tapering left
                bitmap.setPixel(3, 2, edge)
                bitmap.setPixel(4, 1, edge)
                bitmap.setPixel(4, 2, body)
                for (x in 5..10) {
                    bitmap.setPixel(x, 1, edge)
                    bitmap.setPixel(x, 2, body)
                    bitmap.setPixel(x, 3, shade)
                }

                // Corner collar/socket joining handle at (11..13, 2..4)
                bitmap.setPixel(11, 1, edge)
                bitmap.setPixel(11, 2, edge)
                bitmap.setPixel(11, 3, body)
                bitmap.setPixel(11, 4, shade)
                bitmap.setPixel(12, 2, edge)
                bitmap.setPixel(12, 3, edge)
                bitmap.setPixel(12, 4, body)
                bitmap.setPixel(13, 2, body)
                bitmap.setPixel(13, 3, edge)
                bitmap.setPixel(13, 4, body)

                // Right vertical blade tapering down
                for (y in 5..10) {
                    bitmap.setPixel(12, y, shade)
                    bitmap.setPixel(13, y, body)
                    bitmap.setPixel(14, y, edge)
                }
                bitmap.setPixel(13, 11, body)
                bitmap.setPixel(14, 11, edge)
                bitmap.setPixel(13, 12, edge)
            }

            else -> {
                bitmap.eraseColor(Color.rgb(160, 160, 160))
            }
        }
        return bitmap
    }

    /**
     * Copies a 16x16 source tile into ([innerX], [innerY]) and extrudes its edge pixels outward
     * by at least [ATLAS_PADDING] (2px) — and across the surrounding cell guard band — so mipmap
     * generation and linear filtering never bleed into neighboring tiles or background pixels.
     */
    private fun blitTileWithExtrudedPadding(
        source: Bitmap,
        atlas: Bitmap,
        cellX: Int,
        cellY: Int,
        innerX: Int,
        innerY: Int
    ) {
        val w = ATLAS_TILE_SIZE
        val h = ATLAS_TILE_SIZE
        val scaledSource = if (source.width != w || source.height != h) {
            Bitmap.createScaledBitmap(source, w, h, false)
        } else {
            source
        }

        val srcPixels = IntArray(w * h)
        scaledSource.getPixels(srcPixels, 0, w, 0, 0, w, h)
        if (scaledSource !== source) {
            scaledSource.recycle()
        }

        // Copy inner 16x16 pixels verbatim
        atlas.setPixels(srcPixels, 0, w, innerX, innerY, w, h)

        val cellEndX = cellX + ATLAS_CELL_STRIDE
        val cellEndY = cellY + ATLAS_CELL_STRIDE

        for (ay in cellY until cellEndY) {
            for (ax in cellX until cellEndX) {
                if (ax in innerX until (innerX + w) && ay in innerY until (innerY + h)) {
                    continue
                }
                val sx = (ax - innerX).coerceIn(0, w - 1)
                val sy = (ay - innerY).coerceIn(0, h - 1)
                atlas.setPixel(ax, ay, srcPixels[sy * w + sx])
            }
        }
    }

    @Volatile
    private var orderedTileRects: FloatArray = FloatArray(MAX_ATLAS_TILES * 4)

    private fun rebuildOrderedTileRects(uvMap: Map<String, TextureUvRect>) {
        val rects = FloatArray(MAX_ATLAS_TILES * 4)
        val fallback = uvMap[TextureConstants.PROTO_DEBUG_BUG] ?: DEFAULT_FALLBACK_UV
        for (i in 0 until MAX_ATLAS_TILES) {
            val tileId = ALL_ATLAS_TILE_IDS.getOrNull(i)
            val uv = if (tileId != null) uvMap[tileId] ?: fallback else fallback
            val o = i * 4
            rects[o] = uv.uMin
            rects[o + 1] = uv.vMin
            rects[o + 2] = uv.uMax
            rects[o + 3] = uv.vMax
        }
        orderedTileRects = rects
    }

    fun getAtlasTileIndex(textureId: String): Int {
        return ATLAS_TILE_INDEX_MAP[textureId] ?: FALLBACK_TILE_INDEX
    }

    fun getAtlasTileIdByIndex(tileIndex: Int): String {
        return ALL_ATLAS_TILE_IDS.getOrNull(tileIndex) ?: TextureConstants.PROTO_DEBUG_BUG
    }

    fun copyAtlasTileRects(dest: FloatArray) {
        if (atlasUvMap.isEmpty()) {
            // Ensure deterministic default UVs if called before buildAtlas() in headless tests
            val rects = orderedTileRects
            val fallback = DEFAULT_FALLBACK_UV
            for (i in 0 until minOf(MAX_ATLAS_TILES, dest.size / 4)) {
                val o = i * 4
                val hasValue = rects[o + 2] > rects[o]
                dest[o] = if (hasValue) rects[o] else fallback.uMin
                dest[o + 1] = if (hasValue) rects[o + 1] else fallback.vMin
                dest[o + 2] = if (hasValue) rects[o + 2] else fallback.uMax
                dest[o + 3] = if (hasValue) rects[o + 3] else fallback.vMax
            }
            return
        }
        val count = minOf(orderedTileRects.size, dest.size)
        System.arraycopy(orderedTileRects, 0, dest, 0, count)
    }

    fun getAtlasUv(textureId: String): TextureUvRect {
        val snapshot = atlasUvMap
        return snapshot[textureId] ?: snapshot[TextureConstants.PROTO_DEBUG_BUG] ?: DEFAULT_FALLBACK_UV
    }

    override fun getTextureHandle(id: String): Int {
        val handle = textureHandles[id]
        if (handle != null && handle != 0) {
            return handle
        }

        // Section 5 Requirement: Missing or invalid references diagnosed and fall back to proto_debugbug
        val fallbackHandle = textureHandles[TextureConstants.PROTO_DEBUG_BUG]
        val resolvedHandle = if (fallbackHandle != null && fallbackHandle != 0) {
            if (!diagnostics.containsKey(id)) {
                Log.w(TAG, "Diagnosing texture reference '$id': Not found. Redirected to '${TextureConstants.PROTO_DEBUG_BUG}'.")
                diagnostics[id] = TextureDiagnostic(
                    textureId = id,
                    isSuccess = false,
                    isFallback = true,
                    message = "Diagnosed: Missing '$id', routed to fallback ${TextureConstants.PROTO_DEBUG_BUG}"
                )
            }
            fallbackHandle
        } else {
            proceduralDebugHandle
        }

        textureHandles[id] = resolvedHandle
        return resolvedHandle
    }

    override fun getDiagnostic(id: String): TextureDiagnostic {
        return diagnostics[id] ?: TextureDiagnostic(
            textureId = id,
            isSuccess = false,
            isFallback = true,
            message = "Texture ID '$id' was not found"
        )
    }

    override fun getAllLoadedIds(): List<String> = textureHandles.keys.toList()

    override fun reloadAll() {
        reloadAll(buildAtlasNow = true)
    }

    fun reloadAll(buildAtlasNow: Boolean) {
        val oldHandles = textureHandles.values.filter { it != 0 && it != proceduralDebugHandle }.toIntArray()
        for (old in oldHandles) {
            graphicsBackend.deleteTexture(old)
        }
        textureHandles.clear()

        createProceduralFallback()

        // Re-upload cached ASTC textures when still permitted & supported, else drop back to PNG
        if (allowAstcTextures && isAstcSupported) {
            val astcIter = loadedAstcTextures.entries.iterator()
            while (astcIter.hasNext()) {
                val (id, parsed) = astcIter.next()
                val handle = uploadAstcTextureToGl(id, parsed)
                if (handle != 0) {
                    textureHandles[id] = handle
                } else {
                    astcIter.remove()
                    loadTexture(id, TextureConstants.getAssetPath(id))
                }
            }
        } else if (loadedAstcTextures.isNotEmpty()) {
            val idsToReloadPng = loadedAstcTextures.keys.toList()
            loadedAstcTextures.clear()
            for (id in idsToReloadPng) {
                loadTexture(id, TextureConstants.getAssetPath(id))
            }
        }

        // Re-upload cached bitmaps
        for ((id, bitmap) in loadedBitmaps) {
            if (textureHandles.containsKey(id)) continue
            val handle = if (isUiTextureId(id)) {
                uploadUiBitmapToGl(bitmap)
            } else {
                uploadBitmapToGl(bitmap, filterMode)
            }
            textureHandles[id] = handle
        }

        // Upload standalone procedural block tiles so 2D hotbar & inventory icons match world blocks
        for ((id, _) in PROCEDURAL_ATLAS_TILES) {
            if (!textureHandles.containsKey(id)) {
                val procBitmap = createProceduralBlockTile(id)
                val handle = uploadUiBitmapToGl(procBitmap)
                procBitmap.recycle()
                if (handle != 0) {
                    textureHandles[id] = handle
                    diagnostics[id] = TextureDiagnostic(
                        textureId = id,
                        isSuccess = true,
                        isFallback = false,
                        message = "Generated procedural 16x16 UI tile for $id"
                    )
                }
            }
        }

        // Upload standalone procedural tool component textures (tool_stick, tool_pickaxe_head)
        for (id in TextureConstants.ALL_TOOL_IDS) {
            if (!textureHandles.containsKey(id)) {
                val toolBitmap = createProceduralToolBitmap(id)
                val handle = uploadUiBitmapToGl(toolBitmap)
                toolBitmap.recycle()
                if (handle != 0) {
                    textureHandles[id] = handle
                    diagnostics[id] = TextureDiagnostic(
                        textureId = id,
                        isSuccess = true,
                        isFallback = false,
                        message = "Generated procedural 16x16 tool component texture for $id"
                    )
                }
            }
        }

        if (buildAtlasNow) {
            buildAtlas()
        }
    }

    private fun uploadUiBitmapToGl(bitmap: Bitmap): Int {
        val handle = graphicsBackend.createTexture()
        if (handle == 0) {
            Log.e(TAG, "Failed to allocate OpenGL UI texture handle")
            return 0
        }

        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, handle)
        graphicsBackend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_S, GlConstants.GL_CLAMP_TO_EDGE)
        graphicsBackend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_T, GlConstants.GL_CLAMP_TO_EDGE)
        graphicsBackend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_MIN_FILTER, GlConstants.GL_NEAREST)
        graphicsBackend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_MAG_FILTER, GlConstants.GL_NEAREST)
        BitmapTextureHelper.uploadBitmap2D(graphicsBackend, bitmap)
        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, 0)
        return handle
    }

    private fun uploadBitmapToGl(bitmap: Bitmap, mode: TextureFilterMode): Int {
        val handle = graphicsBackend.createTexture()
        if (handle == 0) {
            Log.e(TAG, "Failed to allocate OpenGL texture handle")
            return 0
        }

        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, handle)

        // Texture wrapping
        graphicsBackend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_S, GlConstants.GL_CLAMP_TO_EDGE)
        graphicsBackend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_T, GlConstants.GL_CLAMP_TO_EDGE)

        // Texture filtering
        applyFilterParameters(mode)

        // Upload pixel data
        BitmapTextureHelper.uploadBitmap2D(graphicsBackend, bitmap)

        // Generate Mipmaps only when mipmapping is enabled on a real GLES backend
        if (mipmappingEnabled && graphicsBackend is GlesGraphicsBackend) {
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        } else if (graphicsBackend is GlesGraphicsBackend) {
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAX_LEVEL, 0)
        }

        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, 0)
        return handle
    }

    private fun uploadAtlasBitmapToGl(bitmap: Bitmap, mode: TextureFilterMode): Int {
        val handle = graphicsBackend.createTexture()
        if (handle == 0) {
            Log.e(TAG, "Failed to allocate OpenGL atlas texture handle")
            return 0
        }

        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, handle)

        // Clamp wrap mode prevents sampling across atlas borders; mipCap <= 3 prevents gutter bleed
        graphicsBackend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_S, GlConstants.GL_CLAMP_TO_EDGE)
        graphicsBackend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_T, GlConstants.GL_CLAMP_TO_EDGE)
        val effectiveMaxLevel = if (mipmappingEnabled) mipCap.coerceIn(0, ATLAS_MAX_MIP_LEVEL) else 0
        graphicsBackend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAX_LEVEL, effectiveMaxLevel)

        applyAtlasFilterParameters(mode)

        BitmapTextureHelper.uploadBitmap2D(graphicsBackend, bitmap)
        if (mipmappingEnabled && graphicsBackend is GlesGraphicsBackend) {
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        }

        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, 0)
        return handle
    }

    private fun applyAtlasFilterParameters(mode: TextureFilterMode) {
        val minFilter = computeEffectiveAtlasMinFilter(mode, minificationFilter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, minFilter)
        val magFilter = computeEffectiveAtlasMagFilter(magnificationFilter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, magFilter)
        val effectiveMaxLevel = if (mipmappingEnabled) mipCap.coerceIn(0, ATLAS_MAX_MIP_LEVEL) else 0
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAX_LEVEL, effectiveMaxLevel)

        val effectiveAniso = computeEffectiveAnisotropy(maxHardwareAnisotropy)
        appliedAtlasAnisotropy = effectiveAniso
        if (isAnisotropicSupported) {
            GLES30.glTexParameterf(GLES30.GL_TEXTURE_2D, GL_TEXTURE_MAX_ANISOTROPY_EXT, effectiveAniso)
        }
    }

    private fun applyFilterParameters(mode: TextureFilterMode) {
        val minFilter = computeEffectiveAtlasMinFilter(mode, minificationFilter)
        val magFilter = computeEffectiveAtlasMagFilter(magnificationFilter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, minFilter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, magFilter)
    }

    fun applyPendingFilterMode() {
        if (filterModeDirty) {
            filterModeDirty = false
            applyFilterModeToAll()
        }
    }

    private fun applyFilterModeToAll() {
        if (!isGlInitialized) return
        filterModeDirty = false
        for ((id, handle) in textureHandles) {
            if (handle != 0 && !isUiTextureId(id)) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, handle)
                applyFilterParameters(filterMode)
            }
        }
        if (proceduralDebugHandle != 0) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, proceduralDebugHandle)
            applyFilterParameters(filterMode)
        }
        if (atlasTextureHandle != 0) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, atlasTextureHandle)
            applyAtlasFilterParameters(filterMode)
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    fun invalidateGlResources() {
        textureHandles.clear()
        proceduralDebugHandle = 0
        atlasTextureHandle = 0
        isGlInitialized = false
        isAstcSupported = false
    }

    override fun release() {
        val handles = textureHandles.values.toIntArray()
        for (handle in handles) {
            if (handle != 0) {
                graphicsBackend.deleteTexture(handle)
            }
        }
        if (proceduralDebugHandle != 0) {
            graphicsBackend.deleteTexture(proceduralDebugHandle)
            proceduralDebugHandle = 0
        }
        if (atlasTextureHandle != 0) {
            graphicsBackend.deleteTexture(atlasTextureHandle)
            atlasTextureHandle = 0
        }
        textureHandles.clear()
        loadedAstcTextures.clear()
        loggedPathDecisions.clear()
        diagnostics.clear()
        atlasUvMap = emptyMap()
        loadedBitmaps.values.forEach { if (!it.isRecycled) it.recycle() }
        loadedBitmaps.clear()
        isGlInitialized = false
        isAstcSupported = false
    }

    companion object {
        private const val TAG = "Tessellate.Texture"
        const val ATLAS_SIZE = 128
        const val ATLAS_TILE_SIZE = 16
        @Deprecated("Use ATLAS_INNER_OFFSET (8 px extruded gutter) for atlas cell layout math")
        const val ATLAS_PADDING = 2
        const val ATLAS_CELL_STRIDE = 32
        const val ATLAS_INNER_OFFSET = 8
        const val ATLAS_MAX_MIP_LEVEL = 3
        const val ATLAS_MIN_FILTER = GLES30.GL_LINEAR_MIPMAP_LINEAR
        const val ATLAS_WRAP_MODE = GLES30.GL_CLAMP_TO_EDGE

        const val EXT_TEXTURE_FILTER_ANISOTROPIC = "GL_EXT_texture_filter_anisotropic"
        const val GL_TEXTURE_MAX_ANISOTROPY_EXT = 0x84FE
        const val GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT = 0x84FF
        const val TARGET_ANISOTROPY = 8.0f

        const val MAX_ATLAS_TILES = 32

        val DEFAULT_FALLBACK_UV = TextureUvRect(0f, 0f, 1f, 1f)

        val ATLAS_TILE_GRID: List<Pair<String, Pair<Int, Int>>> = listOf(
            TextureConstants.PROTO_GRASS to Pair(0, 0),
            TextureConstants.PROTO_GRASS_SIDE to Pair(1, 0),
            TextureConstants.PROTO_DIRT to Pair(2, 0),
            TextureConstants.PROTO_STONE to Pair(3, 0),
            TextureConstants.PROTO_DEBUG_BUG to Pair(0, 1),
            TextureConstants.BLOCK_STONE to Pair(1, 1),
            TextureConstants.BLOCK_COBBLESTONE to Pair(2, 1),
            TextureConstants.BLOCK_SAND to Pair(3, 1),
            TextureConstants.BLOCK_GLASS to Pair(0, 2),
            TextureConstants.BLOCK_TORCH to Pair(0, 3)
        )

        val PROCEDURAL_ATLAS_TILES: List<Pair<String, Pair<Int, Int>>> = listOf(
            TextureConstants.BLOCK_OAK_LOG to Pair(1, 2),
            TextureConstants.BLOCK_LEAVES to Pair(2, 2),
            TextureConstants.BLOCK_OAK_PLANKS to Pair(3, 2)
        )

        val ALL_ATLAS_TILE_IDS: List<String> = (ATLAS_TILE_GRID + PROCEDURAL_ATLAS_TILES).map { it.first }

        private val ATLAS_TILE_INDEX_MAP: Map<String, Int> = ALL_ATLAS_TILE_IDS
            .mapIndexed { idx, id -> id to idx }
            .toMap()

        private val FALLBACK_TILE_INDEX: Int = ATLAS_TILE_INDEX_MAP[TextureConstants.PROTO_DEBUG_BUG] ?: 0
    }
}
