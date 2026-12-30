package com.nitrous.tessellate.world

import kotlin.math.roundToInt

/**
 * Platform-independent atlas tile lookup consumed by `:core` chunk mesh workers.
 */
fun interface AtlasTileResolver {
    fun getTileIndex(textureId: String): Int
}

/**
 * Raw CPU mesh geometry produced by `:core` (both synchronously and by [ParallelChunkMesher]
 * worker threads). Vertex data is emitted as raw [FloatArray] objects ready for `:app` GPU upload.
 */
class ChunkMeshOutput(
    val chunk: Chunk,
    val opaqueVertices: FloatArray,
    val opaqueVertexFloatLength: Int,
    val opaqueIndices: ShortArray,
    val opaqueIndexLength: Int,
    val opaqueQuadCount: Int,
    val opaqueFacesCount: Int,
    val transparentVertices: FloatArray,
    val transparentVertexFloatLength: Int,
    val transparentIndices: ShortArray,
    val transparentIndexLength: Int,
    val transparentQuadCount: Int,
    val transparentFacesCount: Int,
    val culledFacesCount: Int,
    val dirtyEpoch: Long = 0L,
    val cutoutVertices: FloatArray = ChunkGeometryBuilder.EMPTY_FLOAT_ARRAY,
    val cutoutVertexFloatLength: Int = 0,
    val cutoutIndices: ShortArray = ChunkGeometryBuilder.EMPTY_SHORT_ARRAY,
    val cutoutIndexLength: Int = 0,
    val cutoutQuadCount: Int = 0,
    val cutoutFacesCount: Int = 0
) {
    val totalIndexCount: Int
        get() = opaqueIndexLength + cutoutIndexLength + transparentIndexLength
}

/**
 * Pure Kotlin greedy chunk & cross-model geometry builder in `:core` (zero OpenGL/Android deps).
 * Packs 3 32-bit vertex words (`3 floats = 12 bytes`) into raw [FloatArray] buffers whose bit
 * representations never collide with IEEE-754 NaN/Infinity encodings.
 */
class ChunkGeometryBuilder {

    private val sliceKeysScratch = IntArray(SLICE_AREA)
    private val sliceBlocksScratch = ByteArray(SLICE_AREA)
    private val sliceLightScratch = IntArray(SLICE_AREA)
    // Per-face light & AO cache scratch buffers (integer-packed 4 corners per cell; zero heap churn)
    private val sliceCornerLightPackedScratch = IntArray(SLICE_AREA)
    private val sliceCornerAoPackedScratch = IntArray(SLICE_AREA)
    private val sliceLeafDepthCache = IntArray(Chunk.VOLUME)
    private val blockByIdCache = arrayOfNulls<BlockType>(256)
    // Lazily allocated only when SimdPath.MESHING_VISIBILITY_MASKS is active (zero allocation when SIMD is off).
    private var visibilityMaskScratch: ByteArray? = null

    /** Exposed for tests verifying zero visibility-mask allocation when SIMD is disabled. */
    internal val hasAllocatedVisibilityMask: Boolean
        get() = visibilityMaskScratch != null

    /** Last mesh build's count of grid-aligned faces that took the uniform-light fast path. */
    var lastFastPathFaceCount: Int = 0
        private set

    /** Last mesh build's count of leaf faces culled by [LeavesQualityPolicy]. */
    var lastLeafCulledFaceCount: Int = 0
        private set

    /** Last mesh build's count of AO-darkened quad corners emitted. */
    var lastAoDarkenedCornerCount: Int = 0
        private set

    private var opaqueVertsScratch = EMPTY_FLOAT_ARRAY
    private var opaqueIndsScratch = EMPTY_SHORT_ARRAY
    private var cutoutVertsScratch = EMPTY_FLOAT_ARRAY
    private var cutoutIndsScratch = EMPTY_SHORT_ARRAY
    private var transVertsScratch = EMPTY_FLOAT_ARRAY
    private var transIndsScratch = EMPTY_SHORT_ARRAY

    private inline fun resolveBlockType(id: Byte, air: BlockType): BlockType {
        if (id == air.id) return air
        val slot = id.toInt() and 0xFF
        val cached = blockByIdCache[slot]
        if (cached != null) return cached
        val resolved = BlockType.fromId(id)
        blockByIdCache[slot] = resolved
        return resolved
    }

    fun buildChunkGeometry(
        world: World,
        chunk: Chunk,
        tileResolver: AtlasTileResolver,
        leavesQualityMode: LeavesQualityMode = LeavesQualityMode.DEFAULT,
        smoothLightingConfig: SmoothLightingConfig = SmoothLightingConfig(),
        ambientOcclusionEnabled: Boolean = true,
        fpsEstimate: Int = 60
    ): ChunkMeshOutput {
        val startEpoch = chunk.meshDirtyEpoch
        if (chunk.isEmpty) {
            if (chunk.meshDirtyEpoch == startEpoch) {
                chunk.needsMeshRebuild = false
            }
            return ChunkMeshOutput(
                chunk = chunk,
                opaqueVertices = EMPTY_FLOAT_ARRAY,
                opaqueVertexFloatLength = 0,
                opaqueIndices = EMPTY_SHORT_ARRAY,
                opaqueIndexLength = 0,
                opaqueQuadCount = 0,
                opaqueFacesCount = 0,
                transparentVertices = EMPTY_FLOAT_ARRAY,
                transparentVertexFloatLength = 0,
                transparentIndices = EMPTY_SHORT_ARRAY,
                transparentIndexLength = 0,
                transparentQuadCount = 0,
                transparentFacesCount = 0,
                culledFacesCount = 0,
                dirtyEpoch = startEpoch
            )
        }

        val cx = chunk.chunkX
        val cy = chunk.chunkY
        val cz = chunk.chunkZ
        val nXNeg = world.getChunk(cx - 1, cy, cz)
        val nXPos = world.getChunk(cx + 1, cy, cz)
        val nYNeg = world.getChunk(cx, cy - 1, cz)
        val nYPos = world.getChunk(cx, cy + 1, cz)
        val nZNeg = world.getChunk(cx, cy, cz - 1)
        val nZPos = world.getChunk(cx, cy, cz + 1)

        val air = BlockType.AIR
        val airId = air.id
        blockByIdCache.fill(null)
        blockByIdCache[airId.toInt() and 0xFF] = air

        var opaqueVerts = opaqueVertsScratch
        var opaqueInds = opaqueIndsScratch
        var opaqueVCount = 0
        var opaqueICount = 0
        var opaqueQuads = 0
        var opaqueFaces = 0
        var opaqueVOffset = 0
        var opaqueIOffset = 0

        var cutoutVerts = cutoutVertsScratch
        var cutoutInds = cutoutIndsScratch
        var cutoutVCount = 0
        var cutoutICount = 0
        var cutoutQuads = 0
        var cutoutFaces = 0
        var cutoutVOffset = 0
        var cutoutIOffset = 0

        var transVerts = transVertsScratch
        var transInds = transIndsScratch
        var transVCount = 0
        var transICount = 0
        var transQuads = 0
        var transFaces = 0
        var transVOffset = 0
        var transIOffset = 0

        val culledCountInitial = 0
        var culledCount = culledCountInitial
        var fastPathFaces = 0
        var leafCulledFaces = 0
        var aoDarkenedCorners = 0
        val blockDataSnapshot = chunk.snapshotBlockData()
        val hasBlockData = blockDataSnapshot.isNotEmpty()
        val smoothActive = smoothLightingConfig.enabled && smoothLightingConfig.interpolation
        val shapeEvalMode = smoothLightingConfig.blockShapeEvaluation
        val useBitwise = smoothLightingConfig.bitwiseOptimization ||
            (smoothLightingConfig.bitwiseSimd && com.nitrous.tessellate.simd.SimdDispatcher.masterEnabled)
        val aoActive = ambientOcclusionEnabled
        // Invalidate per-chunk leaf depth cache (0 = uncomputed) only when needed
        sliceLeafDepthCache.fill(0)

        // Optional TDD-035d/035.4 batch visibility-mask prepass (greedy rectangle merge stays scalar).
        // Zero allocation and zero dispatch when SIMD meshing visibility masks are off.
        val simdMaskActive = com.nitrous.tessellate.simd.SimdDispatcher.isPathActive(
            com.nitrous.tessellate.simd.SimdPath.MESHING_VISIBILITY_MASKS
        )
        val visibilityMask: ByteArray? = if (simdMaskActive) {
            val maskBuf = visibilityMaskScratch ?: ByteArray(Chunk.VOLUME).also {
                visibilityMaskScratch = it
            }
            com.nitrous.tessellate.simd.SimdDispatcher.dispatchChunkVisibilityMask(
                blocks = chunk.blocks,
                opaqueLut = BlockRegistry.opaqueLut,
                outMask = maskBuf,
                opaqueLutVersion = BlockRegistry.opaqueLutVersion
            )
            maskBuf
        } else {
            null
        }

        // 1. Greedy mesh standard cube blocks along all 6 primary directions
        for (dIdx in 0 until DIRECTIONS.size) {
            val dir = DIRECTIONS[dIdx]
            val dirMaskBit = when (dir) {
                Direction.WEST -> com.nitrous.tessellate.simd.SimdDispatcher.MASK_EXPOSED_X_NEG
                Direction.EAST -> com.nitrous.tessellate.simd.SimdDispatcher.MASK_EXPOSED_X_POS
                Direction.DOWN -> com.nitrous.tessellate.simd.SimdDispatcher.MASK_EXPOSED_Y_NEG
                Direction.UP -> com.nitrous.tessellate.simd.SimdDispatcher.MASK_EXPOSED_Y_POS
                Direction.NORTH -> com.nitrous.tessellate.simd.SimdDispatcher.MASK_EXPOSED_Z_NEG
                Direction.SOUTH -> com.nitrous.tessellate.simd.SimdDispatcher.MASK_EXPOSED_Z_POS
            }
            val neighborChunk = when (dir) {
                Direction.WEST -> nXNeg
                Direction.EAST -> nXPos
                Direction.DOWN -> nYNeg
                Direction.UP -> nYPos
                Direction.NORTH -> nZNeg
                Direction.SOUTH -> nZPos
            }

            for (slice in 0 until Chunk.SIZE) {
                var sliceHasVisible = false
                sliceKeysScratch.fill(0)
                sliceCornerLightPackedScratch.fill(0)
                sliceCornerAoPackedScratch.fill(0)

                for (v in 0 until Chunk.SIZE) {
                    for (u in 0 until Chunk.SIZE) {
                        val lx: Int
                        val ly: Int
                        val lz: Int
                        when (dir) {
                            Direction.UP, Direction.DOWN -> { lx = u; ly = slice; lz = v }
                            Direction.NORTH, Direction.SOUTH -> { lx = u; ly = v; lz = slice }
                            Direction.WEST, Direction.EAST -> { lx = slice; ly = v; lz = u }
                        }

                        val blockIdx = chunk.getBlockIndex(lx, ly, lz)
                        val nlx = lx + dir.dx
                        val nly = ly + dir.dy
                        val nlz = lz + dir.dz
                        val neighborInterior = ((nlx or nly or nlz) and -16) == 0

                        if (visibilityMask != null) {
                            val m = visibilityMask[blockIdx].toInt() and 0xFF
                            if ((m and com.nitrous.tessellate.simd.SimdDispatcher.MASK_NON_AIR) == 0) continue
                            // Fast-path cull for hidden interior opaque faces before block/BlockType lookup.
                            if (neighborInterior &&
                                (m and com.nitrous.tessellate.simd.SimdDispatcher.MASK_OPAQUE) != 0 &&
                                (m and dirMaskBit) == 0
                            ) {
                                culledCount++
                                continue
                            }
                        }

                        val blockId = chunk.getBlockIdUnchecked(lx, ly, lz)
                        if (blockId == airId) continue
                        val block = resolveBlockType(blockId, air)
                        if (block.isCrossModel || (!block.isOpaque && !block.isTransparent)) continue

                        val isLeaf = block.identifier.path == "leaves"
                        val leafDecision = if (isLeaf) {
                            val cachedDepth = sliceLeafDepthCache[blockIdx]
                            val depth = if (cachedDepth > 0) {
                                cachedDepth
                            } else {
                                computeLeafDepthFromAir(world, chunk, lx, ly, lz).also {
                                    sliceLeafDepthCache[blockIdx] = it
                                }
                            }
                            val decision = LeavesQualityPolicy.evaluate(leavesQualityMode, depth, fpsEstimate)
                            if (depth > decision.cullDepthBlocks) {
                                culledCount++
                                leafCulledFaces++
                                continue
                            }
                            if (decision.dynamicBackfaceCull && !neighborInterior && dir == Direction.DOWN && depth > 1) {
                                culledCount++
                                leafCulledFaces++
                                continue
                            }
                            decision
                        } else {
                            null
                        }

                        val neighborId: Byte
                        val neighborRenderedLight: Int
                        if (neighborInterior) {
                            neighborId = chunk.getBlockIdUnchecked(nlx, nly, nlz)
                            if (neighborId == blockId) {
                                val cullSameLeaf = leafDecision == null ||
                                    leafDecision.renderInnerCoreOpaque ||
                                    !leafDecision.isTransparent ||
                                    leafDecision.cullDepthBlocks <= 1
                                if (cullSameLeaf) {
                                    culledCount++
                                    if (leafDecision != null) leafCulledFaces++
                                    continue
                                }
                            } else {
                                val neighbor = resolveBlockType(neighborId, air)
                                if (!shouldRenderFace(block, neighbor)) {
                                    culledCount++
                                    continue
                                }
                            }
                            neighborRenderedLight = chunk.getRenderedLightUnchecked(nlx, nly, nlz)
                        } else if (neighborChunk != null) {
                            val rlx = nlx and Chunk.MASK
                            val rly = nly and Chunk.MASK
                            val rlz = nlz and Chunk.MASK
                            neighborId = neighborChunk.getBlockIdUnchecked(rlx, rly, rlz)
                            if (neighborId == blockId) {
                                val cullSameLeaf = leafDecision == null ||
                                    leafDecision.renderInnerCoreOpaque ||
                                    !leafDecision.isTransparent ||
                                    leafDecision.cullDepthBlocks <= 1
                                if (cullSameLeaf) {
                                    culledCount++
                                    if (leafDecision != null) leafCulledFaces++
                                    continue
                                }
                            } else {
                                val neighbor = resolveBlockType(neighborId, air)
                                if (!shouldRenderFace(block, neighbor)) {
                                    culledCount++
                                    continue
                                }
                            }
                            neighborRenderedLight = neighborChunk.getRenderedLightUnchecked(rlx, rly, rlz)
                        } else {
                            neighborId = airId
                            val neighbor = air
                            if (!shouldRenderFace(block, neighbor)) {
                                culledCount++
                                continue
                            }
                            neighborRenderedLight = Chunk.MAX_LIGHT
                        }

                        val passMode: Int = if (leafDecision != null) {
                            if (leafDecision.renderInnerCoreOpaque || !leafDecision.isTransparent) {
                                PASS_OPAQUE
                            } else {
                                PASS_CUTOUT
                            }
                        } else {
                            when {
                                block.isOpaque -> PASS_OPAQUE
                                block.isCutout -> PASS_CUTOUT
                                else -> PASS_TRANSPARENT
                            }
                        }
                        when (passMode) {
                            PASS_OPAQUE -> opaqueFaces++
                            PASS_CUTOUT -> cutoutFaces++
                            else -> transFaces++
                        }

                        val isDevPainted = hasBlockData &&
                            ((blockDataSnapshot[blockIdx]?.get("devpaint") as? TypedValue.BooleanValue)?.value == true)

                        val baseLightBiased = (neighborRenderedLight + LIGHT_BIAS).coerceIn(0, MAX_LIGHT_BIASED)
                        val packedCornerLight: Int
                        val packedCornerAo: Int
                        if ((smoothActive || aoActive) && passMode != PASS_TRANSPARENT) {
                            val res = sampleFaceCornerLightAndAo(
                                world = world,
                                chunk = chunk,
                                dir = dir,
                                nlx = nlx,
                                nly = nly,
                                nlz = nlz,
                                baseLightBiased = baseLightBiased,
                                smoothActive = smoothActive,
                                shapeEvalMode = shapeEvalMode,
                                useBitwise = useBitwise,
                                aoActive = aoActive,
                                isOpaqueBlock = block.isOpaque,
                                air = air
                            )
                            packedCornerLight = res.packedLight
                            packedCornerAo = res.packedAo
                            if (res.usedFastPath) fastPathFaces++
                            aoDarkenedCorners += res.darkenedCorners
                        } else {
                            packedCornerLight = SmoothLightingMath.pack4(
                                baseLightBiased, baseLightBiased, baseLightBiased, baseLightBiased
                            )
                            packedCornerAo = 0
                            fastPathFaces++
                        }

                        val cellIdx = (v shl 4) or u
                        // Pack merge key: include light/AO signature hash so uniform faces greedy-merge
                        // while smooth-lit or AO-varied corners split cleanly without artifacts!
                        val uniformLight = (packedCornerLight == SmoothLightingMath.pack4(
                            baseLightBiased, baseLightBiased, baseLightBiased, baseLightBiased
                        ))
                        val uniformAo = (packedCornerAo == 0)
                        val canMergeKey = uniformLight && uniformAo
                        val key = if (canMergeKey) {
                            (1 shl 31) or
                                ((if (isDevPainted) 1 else 0) shl 18) or
                                ((passMode and 0x3) shl 16) or
                                ((baseLightBiased and 0x3F) shl 8) or
                                (blockId.toInt() and 0xFF)
                        } else {
                            // Unique non-merge sentinel for smooth/AO-varied cells so each corner stays exact
                            (1 shl 31) or (1 shl 30) or
                                ((if (isDevPainted) 1 else 0) shl 18) or
                                ((passMode and 0x3) shl 16) or
                                ((cellIdx and 0xFF) shl 8) or
                                (blockId.toInt() and 0xFF)
                        }
                        sliceKeysScratch[cellIdx] = key
                        sliceBlocksScratch[cellIdx] = blockId
                        sliceLightScratch[cellIdx] = baseLightBiased
                        sliceCornerLightPackedScratch[cellIdx] = packedCornerLight
                        sliceCornerAoPackedScratch[cellIdx] = packedCornerAo
                        sliceHasVisible = true
                    }
                }

                if (!sliceHasVisible) continue

                var v = 0
                while (v < Chunk.SIZE) {
                    var u = 0
                    while (u < Chunk.SIZE) {
                        val startIdx = (v shl 4) or u
                        val key = sliceKeysScratch[startIdx]
                        if (key == 0) {
                            u++
                            continue
                        }

                        var w = 1
                        while (u + w < Chunk.SIZE && sliceKeysScratch[(v shl 4) or (u + w)] == key) {
                            w++
                        }

                        var h = 1
                        outer@ while (v + h < Chunk.SIZE) {
                            val rowOffset = (v + h) shl 4
                            for (du in 0 until w) {
                                if (sliceKeysScratch[rowOffset or (u + du)] != key) {
                                    break@outer
                                }
                            }
                            h++
                        }

                        for (dv in 0 until h) {
                            val rowOffset = (v + dv) shl 4
                            for (du in 0 until w) {
                                sliceKeysScratch[rowOffset or (u + du)] = 0
                            }
                        }

                        val block = resolveBlockType(sliceBlocksScratch[startIdx], air)
                        val lightBiased = sliceLightScratch[startIdx]
                        val packedLight = sliceCornerLightPackedScratch[startIdx]
                        val packedAo = sliceCornerAoPackedScratch[startIdx]
                        val tileIndex = tileResolver.getTileIndex(block.getTextureForFace(dir))
                        val passMode = (key ushr 16) and 0x3
                        val isDevPainted = (key and (1 shl 18)) != 0
                        val colorR = if (isDevPainted) DEV_PAINT_R else 1.0f
                        val colorG = if (isDevPainted) DEV_PAINT_G else 1.0f
                        val colorB = if (isDevPainted) DEV_PAINT_B else 1.0f

                        when (passMode) {
                            PASS_CUTOUT -> {
                                if (cutoutVCount + 4 <= MAX_SHORT_INDEX_VERTICES) {
                                    val neededFloats = cutoutVOffset + FLOATS_PER_QUAD
                                    if (neededFloats > cutoutVerts.size) {
                                        cutoutVerts = if (cutoutVerts.isEmpty()) {
                                            FloatArray(maxOf(neededFloats, INITIAL_CUTOUT_VERT_FLOATS))
                                        } else {
                                            cutoutVerts.copyOf(maxOf(neededFloats, cutoutVerts.size * 2))
                                        }
                                    }
                                    val neededIdx = cutoutIOffset + INDICES_PER_QUAD
                                    if (neededIdx > cutoutInds.size) {
                                        cutoutInds = if (cutoutInds.isEmpty()) {
                                            ShortArray(maxOf(neededIdx, INITIAL_CUTOUT_INDS))
                                        } else {
                                            cutoutInds.copyOf(maxOf(neededIdx, cutoutInds.size * 2))
                                        }
                                    }
                                    val startVert = cutoutVCount.toShort()
                                    val flipDiag = emitGreedyCubeQuad(
                                        target = cutoutVerts,
                                        offset = cutoutVOffset,
                                        dir = dir,
                                        slice = slice,
                                        u0 = u,
                                        v0 = v,
                                        w = w,
                                        h = h,
                                        lightBiased = lightBiased,
                                        packedCornerLight = packedLight,
                                        packedCornerAo = packedAo,
                                        useBitwise = useBitwise,
                                        tileIndex = tileIndex,
                                        colorR = colorR,
                                        colorG = colorG,
                                        colorB = colorB
                                    )
                                    cutoutVOffset += FLOATS_PER_QUAD
                                    writeQuadIndices(cutoutInds, cutoutIOffset, startVert, flipDiag)
                                    cutoutIOffset += INDICES_PER_QUAD
                                    cutoutVCount += 4
                                    cutoutICount += 6
                                    cutoutQuads++
                                }
                            }
                            PASS_TRANSPARENT -> {
                                if (transVCount + 4 <= MAX_SHORT_INDEX_VERTICES) {
                                    val neededFloats = transVOffset + FLOATS_PER_QUAD
                                    if (neededFloats > transVerts.size) {
                                        transVerts = if (transVerts.isEmpty()) {
                                            FloatArray(maxOf(neededFloats, INITIAL_TRANS_VERT_FLOATS))
                                        } else {
                                            transVerts.copyOf(maxOf(neededFloats, transVerts.size * 2))
                                        }
                                    }
                                    val neededIdx = transIOffset + INDICES_PER_QUAD
                                    if (neededIdx > transInds.size) {
                                        transInds = if (transInds.isEmpty()) {
                                            ShortArray(maxOf(neededIdx, INITIAL_TRANS_INDS))
                                        } else {
                                            transInds.copyOf(maxOf(neededIdx, transInds.size * 2))
                                        }
                                    }
                                    val startVert = transVCount.toShort()
                                    val flipDiag = emitGreedyCubeQuad(
                                        target = transVerts,
                                        offset = transVOffset,
                                        dir = dir,
                                        slice = slice,
                                        u0 = u,
                                        v0 = v,
                                        w = w,
                                        h = h,
                                        lightBiased = lightBiased,
                                        packedCornerLight = packedLight,
                                        packedCornerAo = packedAo,
                                        useBitwise = useBitwise,
                                        tileIndex = tileIndex,
                                        colorR = colorR,
                                        colorG = colorG,
                                        colorB = colorB
                                    )
                                    transVOffset += FLOATS_PER_QUAD
                                    writeQuadIndices(transInds, transIOffset, startVert, flipDiag)
                                    transIOffset += INDICES_PER_QUAD
                                    transVCount += 4
                                    transICount += 6
                                    transQuads++
                                }
                            }
                            else -> {
                                if (opaqueVCount + 4 <= MAX_SHORT_INDEX_VERTICES) {
                                    val neededFloats = opaqueVOffset + FLOATS_PER_QUAD
                                    if (neededFloats > opaqueVerts.size) {
                                        opaqueVerts = if (opaqueVerts.isEmpty()) {
                                            FloatArray(maxOf(neededFloats, INITIAL_OPAQUE_VERT_FLOATS))
                                        } else {
                                            opaqueVerts.copyOf(maxOf(neededFloats, opaqueVerts.size * 2))
                                        }
                                    }
                                    val neededIdx = opaqueIOffset + INDICES_PER_QUAD
                                    if (neededIdx > opaqueInds.size) {
                                        opaqueInds = if (opaqueInds.isEmpty()) {
                                            ShortArray(maxOf(neededIdx, INITIAL_OPAQUE_INDS))
                                        } else {
                                            opaqueInds.copyOf(maxOf(neededIdx, opaqueInds.size * 2))
                                        }
                                    }
                                    val startVert = opaqueVCount.toShort()
                                    val flipDiag = emitGreedyCubeQuad(
                                        target = opaqueVerts,
                                        offset = opaqueVOffset,
                                        dir = dir,
                                        slice = slice,
                                        u0 = u,
                                        v0 = v,
                                        w = w,
                                        h = h,
                                        lightBiased = lightBiased,
                                        packedCornerLight = packedLight,
                                        packedCornerAo = packedAo,
                                        useBitwise = useBitwise,
                                        tileIndex = tileIndex,
                                        colorR = colorR,
                                        colorG = colorG,
                                        colorB = colorB
                                    )
                                    opaqueVOffset += FLOATS_PER_QUAD
                                    writeQuadIndices(opaqueInds, opaqueIOffset, startVert, flipDiag)
                                    opaqueIOffset += INDICES_PER_QUAD
                                    opaqueVCount += 4
                                    opaqueICount += 6
                                    opaqueQuads++
                                }
                            }
                        }

                        u += w
                    }
                    v++
                }
            }
        }

        // 2. Cross-model blocks (e.g., tessellate:torch) rendered as double-sided intersecting X-quads in Cutout pass
        for (ly in 0 until Chunk.SIZE) {
            for (lz in 0 until Chunk.SIZE) {
                for (lx in 0 until Chunk.SIZE) {
                    val blockIdx = chunk.getBlockIndex(lx, ly, lz)
                    if (visibilityMask != null) {
                        val m = visibilityMask[blockIdx].toInt() and 0xFF
                        if ((m and com.nitrous.tessellate.simd.SimdDispatcher.MASK_NON_AIR) == 0 ||
                            (m and com.nitrous.tessellate.simd.SimdDispatcher.MASK_OPAQUE) != 0
                        ) {
                            continue
                        }
                    }
                    val blockId = chunk.getBlockIdUnchecked(lx, ly, lz)
                    if (blockId == airId) continue
                    val block = resolveBlockType(blockId, air)
                    if (!block.isCrossModel) continue

                    if (cutoutVCount + 16 > MAX_SHORT_INDEX_VERTICES) continue

                    val tileIndex = tileResolver.getTileIndex(block.topTexture)
                    val voxelLight = chunk.getRenderedLightUnchecked(lx, ly, lz)
                    val lightBiased = (voxelLight + LIGHT_BIAS).coerceIn(0, MAX_LIGHT_BIASED)
                    val isDevPainted = hasBlockData &&
                        ((blockDataSnapshot[blockIdx]?.get("devpaint") as? TypedValue.BooleanValue)?.value == true)
                    val colorR = if (isDevPainted) DEV_PAINT_R else 1.0f
                    val colorG = if (isDevPainted) DEV_PAINT_G else 1.0f
                    val colorB = if (isDevPainted) DEV_PAINT_B else 1.0f

                    val neededFloats = cutoutVOffset + FLOATS_PER_QUAD * 4
                    if (neededFloats > cutoutVerts.size) {
                        cutoutVerts = if (cutoutVerts.isEmpty()) {
                            FloatArray(maxOf(neededFloats, INITIAL_CUTOUT_VERT_FLOATS))
                        } else {
                            cutoutVerts.copyOf(maxOf(neededFloats, cutoutVerts.size * 2))
                        }
                    }
                    val neededIdx = cutoutIOffset + INDICES_PER_QUAD * 4
                    if (neededIdx > cutoutInds.size) {
                        cutoutInds = if (cutoutInds.isEmpty()) {
                            ShortArray(maxOf(neededIdx, INITIAL_CUTOUT_INDS))
                        } else {
                            cutoutInds.copyOf(maxOf(neededIdx, cutoutInds.size * 2))
                        }
                    }

                    val fx = lx.toFloat()
                    val fy = ly.toFloat()
                    val fz = lz.toFloat()
                    val minOff = CROSS_MIN_OFFSET
                    val maxOff = CROSS_MAX_OFFSET

                    emitDoubleSidedCrossQuad(
                        targetVerts = cutoutVerts,
                        vOffset = cutoutVOffset,
                        targetIndices = cutoutInds,
                        iOffset = cutoutIOffset,
                        baseVertex = cutoutVCount,
                        x0 = fx + minOff, y0 = fy, z0 = fz + minOff,
                        x1 = fx + maxOff, y1 = fy + 1f, z1 = fz + maxOff,
                        lightBiased = lightBiased,
                        tileIndex = tileIndex,
                        colorR = colorR,
                        colorG = colorG,
                        colorB = colorB
                    )
                    cutoutVOffset += FLOATS_PER_QUAD * 2
                    cutoutIOffset += INDICES_PER_QUAD * 2
                    cutoutVCount += 8
                    cutoutICount += 12

                    emitDoubleSidedCrossQuad(
                        targetVerts = cutoutVerts,
                        vOffset = cutoutVOffset,
                        targetIndices = cutoutInds,
                        iOffset = cutoutIOffset,
                        baseVertex = cutoutVCount,
                        x0 = fx + minOff, y0 = fy, z0 = fz + maxOff,
                        x1 = fx + maxOff, y1 = fy + 1f, z1 = fz + minOff,
                        lightBiased = lightBiased,
                        tileIndex = tileIndex,
                        colorR = colorR,
                        colorG = colorG,
                        colorB = colorB
                    )
                    cutoutVOffset += FLOATS_PER_QUAD * 2
                    cutoutIOffset += INDICES_PER_QUAD * 2
                    cutoutVCount += 8
                    cutoutICount += 12

                    cutoutQuads += 4
                    cutoutFaces += 4
                }
            }
        }

        if (chunk.meshDirtyEpoch == startEpoch) {
            chunk.needsMeshRebuild = false
        }

        // Hand off backing arrays directly alongside their exact valid counts (no trailing copyOf trim).
        // When a non-empty array is transferred to ChunkMeshOutput, detach the builder's scratch slot so
        // subsequent builds on the same thread never mutate an array owned by an in-flight ChunkMeshOutput.
        val finalOpaqueVerts = if (opaqueVOffset == 0) {
            opaqueVertsScratch = opaqueVerts
            EMPTY_FLOAT_ARRAY
        } else {
            opaqueVertsScratch = EMPTY_FLOAT_ARRAY
            opaqueVerts
        }
        val finalOpaqueInds = if (opaqueIOffset == 0) {
            opaqueIndsScratch = opaqueInds
            EMPTY_SHORT_ARRAY
        } else {
            opaqueIndsScratch = EMPTY_SHORT_ARRAY
            opaqueInds
        }
        val finalCutoutVerts = if (cutoutVOffset == 0) {
            cutoutVertsScratch = cutoutVerts
            EMPTY_FLOAT_ARRAY
        } else {
            cutoutVertsScratch = EMPTY_FLOAT_ARRAY
            cutoutVerts
        }
        val finalCutoutInds = if (cutoutIOffset == 0) {
            cutoutIndsScratch = cutoutInds
            EMPTY_SHORT_ARRAY
        } else {
            cutoutIndsScratch = EMPTY_SHORT_ARRAY
            cutoutInds
        }
        val finalTransVerts = if (transVOffset == 0) {
            transVertsScratch = transVerts
            EMPTY_FLOAT_ARRAY
        } else {
            transVertsScratch = EMPTY_FLOAT_ARRAY
            transVerts
        }
        val finalTransInds = if (transIOffset == 0) {
            transIndsScratch = transInds
            EMPTY_SHORT_ARRAY
        } else {
            transIndsScratch = EMPTY_SHORT_ARRAY
            transInds
        }

        lastFastPathFaceCount = fastPathFaces
        lastLeafCulledFaceCount = leafCulledFaces
        lastAoDarkenedCornerCount = aoDarkenedCorners

        return ChunkMeshOutput(
            chunk = chunk,
            opaqueVertices = finalOpaqueVerts,
            opaqueVertexFloatLength = opaqueVOffset,
            opaqueIndices = finalOpaqueInds,
            opaqueIndexLength = opaqueIOffset,
            opaqueQuadCount = opaqueQuads,
            opaqueFacesCount = opaqueFaces,
            transparentVertices = finalTransVerts,
            transparentVertexFloatLength = transVOffset,
            transparentIndices = finalTransInds,
            transparentIndexLength = transIOffset,
            transparentQuadCount = transQuads,
            transparentFacesCount = transFaces,
            culledFacesCount = culledCount,
            dirtyEpoch = startEpoch,
            cutoutVertices = finalCutoutVerts,
            cutoutVertexFloatLength = cutoutVOffset,
            cutoutIndices = finalCutoutInds,
            cutoutIndexLength = cutoutIOffset,
            cutoutQuadCount = cutoutQuads,
            cutoutFacesCount = cutoutFaces
        )
    }

    private data class CornerSampleResult(
        val packedLight: Int,
        val packedAo: Int,
        val usedFastPath: Boolean,
        val darkenedCorners: Int
    )

    private fun writeQuadIndices(target: ShortArray, offset: Int, startVert: Short, flipDiagonal: Boolean) {
        if (!flipDiagonal) {
            target[offset] = startVert
            target[offset + 1] = (startVert + 1).toShort()
            target[offset + 2] = (startVert + 2).toShort()
            target[offset + 3] = startVert
            target[offset + 4] = (startVert + 2).toShort()
            target[offset + 5] = (startVert + 3).toShort()
        } else {
            // Flip diagonal to avoid interpolation anisotropy across AO/light gradients
            target[offset] = (startVert + 1).toShort()
            target[offset + 1] = (startVert + 2).toShort()
            target[offset + 2] = (startVert + 3).toShort()
            target[offset + 3] = (startVert + 1).toShort()
            target[offset + 4] = (startVert + 3).toShort()
            target[offset + 5] = startVert
        }
    }

    private fun computeLeafDepthFromAir(world: World, chunk: Chunk, lx: Int, ly: Int, lz: Int): Int {
        val wxBase = (chunk.chunkX shl 4) + lx
        val wyBase = (chunk.chunkY shl 4) + ly
        val wzBase = (chunk.chunkZ shl 4) + lz
        var minDist = 7
        for (dIdx in 0 until DIRECTIONS.size) {
            val d = DIRECTIONS[dIdx]
            for (step in 1..6) {
                val wx = wxBase + d.dx * step
                val wy = wyBase + d.dy * step
                val wz = wzBase + d.dz * step
                val block = if (wx in (chunk.chunkX shl 4)..((chunk.chunkX shl 4) + 15) &&
                    wy in (chunk.chunkY shl 4)..((chunk.chunkY shl 4) + 15) &&
                    wz in (chunk.chunkZ shl 4)..((chunk.chunkZ shl 4) + 15)
                ) {
                    chunk.getBlockUnchecked((wx and 15L).toInt(), (wy and 15L).toInt(), (wz and 15L).toInt())
                } else {
                    world.getBlock(wx, wy, wz)
                }
                if (block.identifier.path != "leaves" && !block.isOpaque) {
                    if (step < minDist) minDist = step
                    break
                }
            }
            if (minDist == 1) return 1
        }
        return minDist
    }

    private fun sampleNeighborBlockAndLight(
        world: World,
        chunk: Chunk,
        lx: Int,
        ly: Int,
        lz: Int,
        air: BlockType
    ): Long {
        // Returns packed (lightBiased: low 16 bits, shapeWeightQ8: next 16 bits, isOpaque: bit 32)
        val block: BlockType
        val light: Int
        if (((lx or ly or lz) and -16) == 0) {
            block = resolveBlockType(chunk.getBlockIdUnchecked(lx, ly, lz), air)
            light = chunk.getRenderedLightUnchecked(lx, ly, lz)
        } else {
            val wx = (chunk.chunkX shl 4) + lx
            val wy = (chunk.chunkY shl 4) + ly
            val wz = (chunk.chunkZ shl 4) + lz
            block = world.getBlock(wx, wy, wz)
            light = world.getRenderedLight(wx, wy, wz).toInt()
        }
        val biased = (light + LIGHT_BIAS).coerceIn(0, MAX_LIGHT_BIASED)
        val weightQ8 = when {
            block.isOpaque -> 0
            block.isCutout || block.isCrossModel -> 192
            else -> 256
        }
        val opaqueBit = if (block.isOpaque) 1L else 0L
        return (biased.toLong() and 0xFFFFL) or
            ((weightQ8.toLong() and 0xFFFFL) shl 16) or
            (opaqueBit shl 32)
    }

    private fun sampleFaceCornerLightAndAo(
        world: World,
        chunk: Chunk,
        dir: Direction,
        nlx: Int,
        nly: Int,
        nlz: Int,
        baseLightBiased: Int,
        smoothActive: Boolean,
        shapeEvalMode: BlockShapeEvalMode,
        useBitwise: Boolean,
        aoActive: Boolean,
        isOpaqueBlock: Boolean,
        air: BlockType
    ): CornerSampleResult {
        // Face tangent axes (uAxis, vAxis) matching emitGreedyCubeQuad
        val udx: Int; val udy: Int; val udz: Int
        val vdx: Int; val vdy: Int; val vdz: Int
        when (dir) {
            Direction.UP, Direction.DOWN -> { udx = 1; udy = 0; udz = 0; vdx = 0; vdy = 0; vdz = 1 }
            Direction.NORTH, Direction.SOUTH -> { udx = 1; udy = 0; udz = 0; vdx = 0; vdy = 1; vdz = 0 }
            Direction.WEST, Direction.EAST -> { udx = 0; udy = 0; udz = 1; vdx = 0; vdy = 1; vdz = 0 }
        }

        // Canonical 4 corners: BL(-1,-1), BR(+1,-1), TR(+1,+1), TL(-1,+1)
        val c0Light: Int; val c1Light: Int; val c2Light: Int; val c3Light: Int
        val c0Ao: Int; val c1Ao: Int; val c2Ao: Int; val c3Ao: Int

        // Sample 8-neighbor ring once (single pass over block + unified light)
        val sNegU = sampleNeighborBlockAndLight(world, chunk, nlx - udx, nly - udy, nlz - udz, air)
        val sPosU = sampleNeighborBlockAndLight(world, chunk, nlx + udx, nly + udy, nlz + udz, air)
        val sNegV = sampleNeighborBlockAndLight(world, chunk, nlx - vdx, nly - vdy, nlz - vdz, air)
        val sPosV = sampleNeighborBlockAndLight(world, chunk, nlx + vdx, nly + vdy, nlz + vdz, air)

        val dBL = sampleNeighborBlockAndLight(world, chunk, nlx - udx - vdx, nly - udy - vdy, nlz - udz - vdz, air)
        val dBR = sampleNeighborBlockAndLight(world, chunk, nlx + udx - vdx, nly + udy - vdy, nlz + udz - vdz, air)
        val dTR = sampleNeighborBlockAndLight(world, chunk, nlx + udx + vdx, nly + udy + vdy, nlz + udz + vdz, air)
        val dTL = sampleNeighborBlockAndLight(world, chunk, nlx - udx + vdx, nly - udy + vdy, nlz - udz + vdz, air)

        // Grid-aligned fast path: full opaque cube face whose 3x3 ring is completely uniform & unoccluded
        val lNegU = (sNegU and 0xFFFFL).toInt(); val lPosU = (sPosU and 0xFFFFL).toInt()
        val lNegV = (sNegV and 0xFFFFL).toInt(); val lPosV = (sPosV and 0xFFFFL).toInt()
        val lBL = (dBL and 0xFFFFL).toInt(); val lBR = (dBR and 0xFFFFL).toInt()
        val lTR = (dTR and 0xFFFFL).toInt(); val lTL = (dTL and 0xFFFFL).toInt()
        val anyOpaque = ((sNegU or sPosU or sNegV or sPosV or dBL or dBR or dTR or dTL) and (1L shl 32)) != 0L
        val allSameLight = lNegU == baseLightBiased && lPosU == baseLightBiased &&
            lNegV == baseLightBiased && lPosV == baseLightBiased &&
            lBL == baseLightBiased && lBR == baseLightBiased &&
            lTR == baseLightBiased && lTL == baseLightBiased

        if (isOpaqueBlock && allSameLight && !anyOpaque) {
            val pLight = SmoothLightingMath.pack4(baseLightBiased, baseLightBiased, baseLightBiased, baseLightBiased)
            return CornerSampleResult(pLight, 0, usedFastPath = true, darkenedCorners = 0)
        }

        if (aoActive && isOpaqueBlock) {
            val oNegU = (sNegU ushr 32) != 0L; val oPosU = (sPosU ushr 32) != 0L
            val oNegV = (sNegV ushr 32) != 0L; val oPosV = (sPosV ushr 32) != 0L
            c0Ao = SmoothLightingMath.computeCornerAoLevel(oNegU, oNegV, (dBL ushr 32) != 0L)
            c1Ao = SmoothLightingMath.computeCornerAoLevel(oPosU, oNegV, (dBR ushr 32) != 0L)
            c2Ao = SmoothLightingMath.computeCornerAoLevel(oPosU, oPosV, (dTR ushr 32) != 0L)
            c3Ao = SmoothLightingMath.computeCornerAoLevel(oNegU, oPosV, (dTL ushr 32) != 0L)
        } else {
            c0Ao = 0; c1Ao = 0; c2Ao = 0; c3Ao = 0
        }

        if (smoothActive) {
            when (shapeEvalMode) {
                BlockShapeEvalMode.OFF -> {
                    c0Light = SmoothLightingMath.averageCornerLightBiased(baseLightBiased, lNegU, lNegV, lBL, useBitwise)
                    c1Light = SmoothLightingMath.averageCornerLightBiased(baseLightBiased, lPosU, lNegV, lBR, useBitwise)
                    c2Light = SmoothLightingMath.averageCornerLightBiased(baseLightBiased, lPosU, lPosV, lTR, useBitwise)
                    c3Light = SmoothLightingMath.averageCornerLightBiased(baseLightBiased, lNegU, lPosV, lTL, useBitwise)
                }
                BlockShapeEvalMode.SIMPLE -> {
                    val wNegU = if ((sNegU ushr 32) != 0L) 0 else 256
                    val wPosU = if ((sPosU ushr 32) != 0L) 0 else 256
                    val wNegV = if ((sNegV ushr 32) != 0L) 0 else 256
                    val wPosV = if ((sPosV ushr 32) != 0L) 0 else 256
                    c0Light = SmoothLightingMath.weightedCornerLightBiased(baseLightBiased, 256, lNegU, wNegU, lNegV, wNegV, lBL, if ((dBL ushr 32) != 0L) 0 else 256, useBitwise)
                    c1Light = SmoothLightingMath.weightedCornerLightBiased(baseLightBiased, 256, lPosU, wPosU, lNegV, wNegV, lBR, if ((dBR ushr 32) != 0L) 0 else 256, useBitwise)
                    c2Light = SmoothLightingMath.weightedCornerLightBiased(baseLightBiased, 256, lPosU, wPosU, lPosV, wPosV, lTR, if ((dTR ushr 32) != 0L) 0 else 256, useBitwise)
                    c3Light = SmoothLightingMath.weightedCornerLightBiased(baseLightBiased, 256, lNegU, wNegU, lPosV, wPosV, lTL, if ((dTL ushr 32) != 0L) 0 else 256, useBitwise)
                }
                BlockShapeEvalMode.FULL -> {
                    val wNegU = ((sNegU ushr 16) and 0xFFFFL).toInt()
                    val wPosU = ((sPosU ushr 16) and 0xFFFFL).toInt()
                    val wNegV = ((sNegV ushr 16) and 0xFFFFL).toInt()
                    val wPosV = ((sPosV ushr 16) and 0xFFFFL).toInt()
                    val wBL = ((dBL ushr 16) and 0xFFFFL).toInt()
                    val wBR = ((dBR ushr 16) and 0xFFFFL).toInt()
                    val wTR = ((dTR ushr 16) and 0xFFFFL).toInt()
                    val wTL = ((dTL ushr 16) and 0xFFFFL).toInt()
                    c0Light = SmoothLightingMath.weightedCornerLightBiased(baseLightBiased, 256, lNegU, wNegU, lNegV, wNegV, lBL, wBL, useBitwise)
                    c1Light = SmoothLightingMath.weightedCornerLightBiased(baseLightBiased, 256, lPosU, wPosU, lNegV, wNegV, lBR, wBR, useBitwise)
                    c2Light = SmoothLightingMath.weightedCornerLightBiased(baseLightBiased, 256, lPosU, wPosU, lPosV, wPosV, lTR, wTR, useBitwise)
                    c3Light = SmoothLightingMath.weightedCornerLightBiased(baseLightBiased, 256, lNegU, wNegU, lPosV, wPosV, lTL, wTL, useBitwise)
                }
            }
        } else {
            c0Light = baseLightBiased; c1Light = baseLightBiased; c2Light = baseLightBiased; c3Light = baseLightBiased
        }

        var darkened = 0
        if (c0Ao > 0) darkened++
        if (c1Ao > 0) darkened++
        if (c2Ao > 0) darkened++
        if (c3Ao > 0) darkened++

        return CornerSampleResult(
            packedLight = SmoothLightingMath.pack4(c0Light, c1Light, c2Light, c3Light),
            packedAo = SmoothLightingMath.pack4(c0Ao, c1Ao, c2Ao, c3Ao),
            usedFastPath = false,
            darkenedCorners = darkened
        )
    }

    private fun emitGreedyCubeQuad(
        target: FloatArray,
        offset: Int,
        dir: Direction,
        slice: Int,
        u0: Int,
        v0: Int,
        w: Int,
        h: Int,
        lightBiased: Int,
        packedCornerLight: Int,
        packedCornerAo: Int,
        useBitwise: Boolean,
        tileIndex: Int,
        colorR: Float = 1.0f,
        colorG: Float = 1.0f,
        colorB: Float = 1.0f
    ): Boolean {
        val normIdx = dir.ordinal
        val baseShadeByte = (dir.faceShade * 255f).roundToInt().coerceIn(0, 255)
        var o = offset

        val cl0 = (packedCornerLight and 0xFF).takeIf { packedCornerLight != 0 } ?: lightBiased
        val cl1 = ((packedCornerLight ushr 8) and 0xFF).takeIf { packedCornerLight != 0 } ?: lightBiased
        val cl2 = ((packedCornerLight ushr 16) and 0xFF).takeIf { packedCornerLight != 0 } ?: lightBiased
        val cl3 = ((packedCornerLight ushr 24) and 0xFF).takeIf { packedCornerLight != 0 } ?: lightBiased

        val ao0 = packedCornerAo and 0xFF
        val ao1 = (packedCornerAo ushr 8) and 0xFF
        val ao2 = (packedCornerAo ushr 16) and 0xFF
        val ao3 = (packedCornerAo ushr 24) and 0xFF

        val sh0 = SmoothLightingMath.applyAoToShadeByte(baseShadeByte, ao0, useBitwise)
        val sh1 = SmoothLightingMath.applyAoToShadeByte(baseShadeByte, ao1, useBitwise)
        val sh2 = SmoothLightingMath.applyAoToShadeByte(baseShadeByte, ao2, useBitwise)
        val sh3 = SmoothLightingMath.applyAoToShadeByte(baseShadeByte, ao3, useBitwise)

        when (dir) {
            Direction.UP -> {
                val fy = (slice + 1).toFloat()
                val fx0 = u0.toFloat()
                val fx1 = (u0 + w).toFloat()
                val fz0 = v0.toFloat()
                val fz1 = (v0 + h).toFloat()
                // v0=TL(3), v1=TR(2), v2=BR(1), v3=BL(0)
                packVertex(target, o, fx0, fy, fz1, normIdx, 0, cl3, 0, h, tileIndex, sh3, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx1, fy, fz1, normIdx, 0, cl2, w, h, tileIndex, sh2, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx1, fy, fz0, normIdx, 0, cl1, w, 0, tileIndex, sh1, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx0, fy, fz0, normIdx, 0, cl0, 0, 0, tileIndex, sh0, colorR, colorG, colorB)
                return (ao3 + ao1) > (ao2 + ao0)
            }
            Direction.DOWN -> {
                val fy = slice.toFloat()
                val fx0 = u0.toFloat()
                val fx1 = (u0 + w).toFloat()
                val fz0 = v0.toFloat()
                val fz1 = (v0 + h).toFloat()
                packVertex(target, o, fx0, fy, fz0, normIdx, 0, cl0, 0, h, tileIndex, sh0, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx1, fy, fz0, normIdx, 0, cl1, w, h, tileIndex, sh1, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx1, fy, fz1, normIdx, 0, cl2, w, 0, tileIndex, sh2, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx0, fy, fz1, normIdx, 0, cl3, 0, 0, tileIndex, sh3, colorR, colorG, colorB)
                return (ao0 + ao2) > (ao1 + ao3)
            }
            Direction.NORTH -> {
                val fz = slice.toFloat()
                val fx0 = u0.toFloat()
                val fx1 = (u0 + w).toFloat()
                val fy0 = v0.toFloat()
                val fy1 = (v0 + h).toFloat()
                // v0=BR(1), v1=BL(0), v2=TL(3), v3=TR(2)
                packVertex(target, o, fx1, fy0, fz, normIdx, 0, cl1, 0, h, tileIndex, sh1, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx0, fy0, fz, normIdx, 0, cl0, w, h, tileIndex, sh0, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx0, fy1, fz, normIdx, 0, cl3, w, 0, tileIndex, sh3, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx1, fy1, fz, normIdx, 0, cl2, 0, 0, tileIndex, sh2, colorR, colorG, colorB)
                return (ao1 + ao3) > (ao0 + ao2)
            }
            Direction.SOUTH -> {
                val fz = (slice + 1).toFloat()
                val fx0 = u0.toFloat()
                val fx1 = (u0 + w).toFloat()
                val fy0 = v0.toFloat()
                val fy1 = (v0 + h).toFloat()
                packVertex(target, o, fx0, fy0, fz, normIdx, 0, cl0, 0, h, tileIndex, sh0, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx1, fy0, fz, normIdx, 0, cl1, w, h, tileIndex, sh1, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx1, fy1, fz, normIdx, 0, cl2, w, 0, tileIndex, sh2, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx0, fy1, fz, normIdx, 0, cl3, 0, 0, tileIndex, sh3, colorR, colorG, colorB)
                return (ao0 + ao2) > (ao1 + ao3)
            }
            Direction.WEST -> {
                val fx = slice.toFloat()
                val fy0 = v0.toFloat()
                val fy1 = (v0 + h).toFloat()
                val fz0 = u0.toFloat()
                val fz1 = (u0 + w).toFloat()
                packVertex(target, o, fx, fy0, fz0, normIdx, 0, cl0, 0, h, tileIndex, sh0, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx, fy0, fz1, normIdx, 0, cl1, w, h, tileIndex, sh1, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx, fy1, fz1, normIdx, 0, cl2, w, 0, tileIndex, sh2, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx, fy1, fz0, normIdx, 0, cl3, 0, 0, tileIndex, sh3, colorR, colorG, colorB)
                return (ao0 + ao2) > (ao1 + ao3)
            }
            Direction.EAST -> {
                val fx = (slice + 1).toFloat()
                val fy0 = v0.toFloat()
                val fy1 = (v0 + h).toFloat()
                val fz0 = u0.toFloat()
                val fz1 = (u0 + w).toFloat()
                // v0=BR(1), v1=BL(0), v2=TL(3), v3=TR(2)
                packVertex(target, o, fx, fy0, fz1, normIdx, 0, cl1, 0, h, tileIndex, sh1, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx, fy0, fz0, normIdx, 0, cl0, w, h, tileIndex, sh0, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx, fy1, fz0, normIdx, 0, cl3, w, 0, tileIndex, sh3, colorR, colorG, colorB); o += FLOATS_PER_VERTEX
                packVertex(target, o, fx, fy1, fz1, normIdx, 0, cl2, 0, 0, tileIndex, sh2, colorR, colorG, colorB)
                return (ao1 + ao3) > (ao0 + ao2)
            }
        }
    }

    private fun emitDoubleSidedCrossQuad(
        targetVerts: FloatArray,
        vOffset: Int,
        targetIndices: ShortArray,
        iOffset: Int,
        baseVertex: Int,
        x0: Float, y0: Float, z0: Float,
        x1: Float, y1: Float, z1: Float,
        lightBiased: Int,
        tileIndex: Int,
        colorR: Float = 1.0f,
        colorG: Float = 1.0f,
        colorB: Float = 1.0f
    ) {
        val normIdx = CROSS_NORMAL_INDEX
        val flags = CROSS_FLAG
        val shadeByte = 255
        var vo = vOffset

        packVertex(targetVerts, vo, x0, y0, z0, normIdx, flags, lightBiased, 0, 1, tileIndex, shadeByte, colorR, colorG, colorB); vo += FLOATS_PER_VERTEX
        packVertex(targetVerts, vo, x1, y0, z1, normIdx, flags, lightBiased, 1, 1, tileIndex, shadeByte, colorR, colorG, colorB); vo += FLOATS_PER_VERTEX
        packVertex(targetVerts, vo, x1, y1, z1, normIdx, flags, lightBiased, 1, 0, tileIndex, shadeByte, colorR, colorG, colorB); vo += FLOATS_PER_VERTEX
        packVertex(targetVerts, vo, x0, y1, z0, normIdx, flags, lightBiased, 0, 0, tileIndex, shadeByte, colorR, colorG, colorB); vo += FLOATS_PER_VERTEX

        packVertex(targetVerts, vo, x1, y0, z1, normIdx, flags, lightBiased, 0, 1, tileIndex, shadeByte, colorR, colorG, colorB); vo += FLOATS_PER_VERTEX
        packVertex(targetVerts, vo, x0, y0, z0, normIdx, flags, lightBiased, 1, 1, tileIndex, shadeByte, colorR, colorG, colorB); vo += FLOATS_PER_VERTEX
        packVertex(targetVerts, vo, x0, y1, z0, normIdx, flags, lightBiased, 1, 0, tileIndex, shadeByte, colorR, colorG, colorB); vo += FLOATS_PER_VERTEX
        packVertex(targetVerts, vo, x1, y1, z1, normIdx, flags, lightBiased, 0, 0, tileIndex, shadeByte, colorR, colorG, colorB)

        val fStart = baseVertex.toShort()
        targetIndices[iOffset + 0] = fStart
        targetIndices[iOffset + 1] = (fStart + 1).toShort()
        targetIndices[iOffset + 2] = (fStart + 2).toShort()
        targetIndices[iOffset + 3] = fStart
        targetIndices[iOffset + 4] = (fStart + 2).toShort()
        targetIndices[iOffset + 5] = (fStart + 3).toShort()

        val bStart = (baseVertex + 4).toShort()
        targetIndices[iOffset + 6] = bStart
        targetIndices[iOffset + 7] = (bStart + 1).toShort()
        targetIndices[iOffset + 8] = (bStart + 2).toShort()
        targetIndices[iOffset + 9] = bStart
        targetIndices[iOffset + 10] = (bStart + 2).toShort()
        targetIndices[iOffset + 11] = (bStart + 3).toShort()
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun packVertex(
        target: FloatArray,
        offset: Int,
        localX: Float,
        localY: Float,
        localZ: Float,
        normIdx: Int,
        flags: Int,
        lightBiased: Int,
        uvU: Int,
        uvV: Int,
        tileIndex: Int,
        shadeByte: Int,
        colorR: Float = 1.0f,
        colorG: Float = 1.0f,
        colorB: Float = 1.0f
    ) {
        val xQ = (localX * POS_QUANT_SCALE).roundToInt().coerceIn(0, 8191)
        val yQ = (localY * POS_QUANT_SCALE).roundToInt().coerceIn(0, 8191)
        val zQ = (localZ * POS_QUANT_SCALE).roundToInt().coerceIn(0, 8191)

        val word0 = (xQ and 0x1FFF) or
            ((yQ and 0x1FFF) shl 13) or
            ((normIdx and 0x7) shl 26) or
            ((flags and 0x7) shl 29)

        val word1 = (zQ and 0x1FFF) or
            ((lightBiased and 0x3F) shl 13) or
            ((uvU and 0x1F) shl 19) or
            ((uvV and 0x1F) shl 24)

        val rQ = (colorR * COLOR_QUANT_SCALE).roundToInt().coerceIn(0, COLOR_QUANT_MAX)
        val gQ = (colorG * COLOR_QUANT_SCALE).roundToInt().coerceIn(0, COLOR_QUANT_MAX)
        val bQ = (colorB * COLOR_QUANT_SCALE).roundToInt().coerceIn(0, COLOR_QUANT_MAX)

        // Note: bit 30 stays 0 so IEEE-754 exponent bits [23..30] can never form NaN/Infinity.
        val word2 = (tileIndex and 0xFF) or
            ((shadeByte and 0xFF) shl 8) or
            ((rQ and 0x1F) shl 16) or
            ((gQ and 0x1F) shl 21) or
            ((bQ and 0x0F) shl 26) or
            (((bQ ushr 4) and 0x1) shl 31)

        target[offset] = Float.fromBits(word0)
        target[offset + 1] = Float.fromBits(word1)
        target[offset + 2] = Float.fromBits(word2)
    }

    companion object {
        const val FLOATS_PER_VERTEX = 3
        const val VERTEX_STRIDE_BYTES = FLOATS_PER_VERTEX * 4 // 12 bytes
        const val FLOATS_PER_QUAD = FLOATS_PER_VERTEX * 4
        const val INDICES_PER_QUAD = 6
        const val DEV_PAINT_R = 0.3f
        const val DEV_PAINT_G = 1.0f
        const val DEV_PAINT_B = 0.3f
        private const val COLOR_QUANT_MAX = 30
        private const val COLOR_QUANT_SCALE = 30f
        private const val SLICE_AREA = Chunk.SIZE * Chunk.SIZE
        private const val POS_QUANT_SCALE = 256f
        private const val LIGHT_BIAS = 16
        private const val MAX_LIGHT_BIASED = 32
        private const val PASS_OPAQUE = 0
        private const val PASS_CUTOUT = 1
        private const val PASS_TRANSPARENT = 2

        private const val CROSS_NORMAL_INDEX = 6
        private const val CROSS_FLAG = 1
        private const val CROSS_MIN_OFFSET = 0.15f
        private const val CROSS_MAX_OFFSET = 0.85f
        private const val MAX_SHORT_INDEX_VERTICES = 65532
        private const val INITIAL_OPAQUE_VERT_FLOATS = 128 * FLOATS_PER_QUAD
        private const val INITIAL_OPAQUE_INDS = 128 * INDICES_PER_QUAD
        private const val INITIAL_CUTOUT_VERT_FLOATS = 64 * FLOATS_PER_QUAD
        private const val INITIAL_CUTOUT_INDS = 64 * INDICES_PER_QUAD
        private const val INITIAL_TRANS_VERT_FLOATS = 64 * FLOATS_PER_QUAD
        private const val INITIAL_TRANS_INDS = 64 * INDICES_PER_QUAD

        val EMPTY_FLOAT_ARRAY = FloatArray(0)
        val EMPTY_SHORT_ARRAY = ShortArray(0)
        private val DIRECTIONS = Direction.values()

        fun decodeVertexColor(word2: Int): Triple<Float, Float, Float> {
            val rQ = (word2 ushr 16) and 0x1F
            val gQ = (word2 ushr 21) and 0x1F
            val bQ = ((word2 ushr 26) and 0x0F) or (((word2 ushr 31) and 0x1) shl 4)
            return Triple(
                (rQ / COLOR_QUANT_SCALE).coerceIn(0f, 1f),
                (gQ / COLOR_QUANT_SCALE).coerceIn(0f, 1f),
                (bQ / COLOR_QUANT_SCALE).coerceIn(0f, 1f)
            )
        }

        fun shouldRenderFace(block: BlockType, neighbor: BlockType): Boolean {
            if (block == BlockType.AIR || block.isCrossModel) return false
            if (block.isOpaque) {
                return !neighbor.isOpaque
            }
            if (block.isTransparent) {
                if (neighbor.isOpaque) return false
                if (neighbor == block) return false
                return true
            }
            return false
        }
    }
}
