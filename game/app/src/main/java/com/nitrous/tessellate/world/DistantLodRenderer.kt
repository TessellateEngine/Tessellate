package com.nitrous.tessellate.world

import android.os.SystemClock
import com.nitrous.tessellate.graphics.GlConstants
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.graphics.Shader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.sqrt

/**
 * GPU-backed Layer 3 Distant View voxel LOD renderer.
 *
 * Generates real [ChunkLodData] directly from chunks via [LodGenerator], merges faces with
 * [LodMeshBuilder], caches GPU VBOs across chunk unloads inside a bounded LRU map (sized by
 * [LodMemoryProfile]), and draws distant terrain using the GLES 3.0 LOD shader from
 * [SkyboxAndFogRenderer] (hardware `gl_ClipDistance` when available, fragment discard fallback
 * on cloud phones / emulators).
 */
class DistantLodRenderer(
    private val graphicsBackend: GraphicsBackend,
    private val lodRegenerationQueue: LodRegenerationQueue
) {
    private class LodGpuEntry(
        val pos: ChunkPos,
        var vaoId: Int = 0,
        var vboId: Int = 0,
        var vertexCount: Int = 0,
        var sourceRevision: Long = -1L,
        var builtStyle: Layer3Style = Layer3Style.DOWNSAMPLED_TEXTURE,
        var builtCellDim: Int = 1,
        var builtMergeAxis: LodMergeAxis = LodMergeAxis.AUTO,
        var builtCaveCulling: Boolean = true,
        var builtBackfaceCulling: Boolean = true
    ) {
        val centerX: Double = pos.x * Chunk.SIZE + Chunk.SIZE * 0.5
        val centerY: Double = pos.y * Chunk.SIZE.toDouble()
        val centerZ: Double = pos.z * Chunk.SIZE + Chunk.SIZE * 0.5
    }

    private var lodShader: Shader? = null
    private var clipDistanceEnabled: Boolean = false
    private val entries = LinkedHashMap<ChunkPos, LodGpuEntry>(128, 0.75f, true)
    private var cachedWorldRef: World? = null
    private var lastUpdateMs: Long = Long.MIN_VALUE

    // Runtime configuration mirrored from GameSettings via TessellateEngine.applySettings()
    @Volatile var layer3Style: Layer3Style = Layer3Style.DOWNSAMPLED_TEXTURE
    @Volatile var layer3TextureSampling: Boolean = true
    @Volatile var lodCellSize: Int = 1
    @Volatile var lodMaxCellSize: Int = 4
    @Volatile var lodDistanceScaling: Boolean = true
    @Volatile var lodMergeAxis: LodMergeAxis = LodMergeAxis.AUTO
    @Volatile var lodCaveCulling: Boolean = true
    @Volatile var lodBackfaceCulling: Boolean = true
    @Volatile var lodFadeEnabled: Boolean = true
    @Volatile var lodUpdateRateHz: Int = 30
    @Volatile var lodMemoryProfile: LodMemoryProfile = LodMemoryProfile.BALANCED
    @Volatile var lodRotEnabled: Boolean = false

    @Volatile var lastLodDrawCount: Int = 0
        private set
    @Volatile var lastLodVertexCount: Int = 0
        private set
    @Volatile var cachedEntryCount: Int = 0
        private set
    @Volatile var maxCachedChunkRadius: Int = 0
        private set

    val isShaderReady: Boolean
        get() = lodShader != null && (lodShader?.programId ?: 0) != 0

    val usesHardwareClipDistance: Boolean
        get() = clipDistanceEnabled

    // Reusable CPU staging buffer to avoid per-chunk/per-frame allocations
    private var stagingFloats = FloatArray(INITIAL_STAGING_FLOATS)
    private var stagingBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(INITIAL_STAGING_FLOATS * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    fun initGl(clipDistanceSupported: Boolean) {
        release()
        val tryHwClip = clipDistanceSupported
        var compiled = compileLodShader(tryHwClip)
        if (compiled == null && tryHwClip) {
            // Some GLES 3.x drivers advertise GL_EXT_clip_cull_distance but reject #extension : require
            compiled = compileLodShader(false)
            clipDistanceEnabled = false
        } else {
            clipDistanceEnabled = tryHwClip && compiled != null
        }
        lodShader = compiled
    }

    private fun compileLodShader(useHardwareClip: Boolean): Shader? {
        val vs = SkyboxAndFogRenderer.buildLodVertexShader(useHardwareClip)
        val fs = SkyboxAndFogRenderer.buildLodFragmentShader(useHardwareClip)
        val candidate = Shader(vs, fs, graphicsBackend)
        return if (candidate.compile() && candidate.programId != 0) {
            candidate
        } else {
            candidate.release()
            null
        }
    }

    /**
     * Tracks loaded chunks, queues dirty revisions into [lodRegenerationQueue], drains a bounded
     * build batch honoring [lodUpdateRateHz], and uploads ready LOD meshes to the GPU.
     */
    fun updateFromWorld(
        world: World,
        loadedChunks: List<Chunk>,
        focusX: Double,
        focusZ: Double,
        layer2EndBlocks: Float,
        distantViewEndBlocks: Float,
        distantViewEnabled: Boolean,
        uploadToGpu: Boolean
    ) {
        if (!distantViewEnabled) return
        if (cachedWorldRef !== world) {
            clearEntries(releaseGpu = uploadToGpu)
            lodRegenerationQueue.clear()
            cachedWorldRef = world
        }

        val nowMs = SystemClock.elapsedRealtime()
        val rateHz = lodUpdateRateHz
        if (rateHz > 0 && lastUpdateMs != Long.MIN_VALUE) {
            val minIntervalMs = (1000.0 / rateHz.toDouble()).toLong().coerceAtLeast(1L)
            if (nowMs - lastUpdateMs < minIntervalMs) {
                return
            }
        }
        lastUpdateMs = nowMs

        val maxEntries = maxEntriesForProfile(lodMemoryProfile)
        var maxRadiusChunks = 0

        for (i in 0 until loadedChunks.size) {
            val chunk = loadedChunks[i]
            if (chunk.isEmpty) continue
            val pos = chunk.pos
            val existing = entries[pos]
            val rev = chunk.meshDirtyEpoch
            if (existing != null && existing.sourceRevision == rev) continue
            val queued = lodRegenerationQueue.getLodWithStaleFallback(pos)
            if (queued != null && queued.chunkRevision == rev) continue
            lodRegenerationQueue.invalidate(pos, rev)
        }

        // Process a strictly bounded number of chunk LOD rebuilds per update slice
        val baseCellEnum = LodCellSize.fromWire(lodCellSize.toString())
        val maxCellEnum = LodMaxCellSize.fromWire(lodMaxCellSize.toString())
        lodRegenerationQueue.processBackgroundBatch(MAX_BUILDS_PER_UPDATE) { pos, rev ->
            val chunk = world.getChunk(pos.x, pos.y, pos.z) ?: return@processBackgroundBatch null
            if (chunk.isEmpty) return@processBackgroundBatch null
            val dx = (pos.x * Chunk.SIZE + Chunk.SIZE * 0.5 - focusX).toFloat()
            val dz = (pos.z * Chunk.SIZE + Chunk.SIZE * 0.5 - focusZ).toFloat()
            val distBlocks = sqrt(dx * dx + dz * dz)
            val cellDim = if (lodDistanceScaling || lodRotEnabled) {
                LodCellScaling.cellDimForDistance(
                    distanceBlocks = distBlocks,
                    baseCell = baseCellEnum,
                    maxCell = maxCellEnum,
                    layer2EndBlocks = layer2EndBlocks,
                    distantViewEndBlocks = distantViewEndBlocks,
                    lodRotEnabled = lodRotEnabled
                )
            } else {
                baseCellEnum.dim
            }
            LodGenerator.generateFromChunk(
                chunk = chunk,
                cellDim = cellDim,
                revision = rev
            )
        }

        if (uploadToGpu) {
            var uploads = 0
            val activeStyle = if (!layer3TextureSampling) Layer3Style.SOLID_COLOR else layer3Style
            val activeMergeAxis = lodMergeAxis
            val activeCaveCulling = lodCaveCulling
            val activeBackfaceCulling = lodBackfaceCulling

            for (i in 0 until loadedChunks.size) {
                if (uploads >= MAX_UPLOADS_PER_UPDATE) break
                val chunk = loadedChunks[i]
                if (chunk.isEmpty) continue
                val pos = chunk.pos
                val lodData = lodRegenerationQueue.getLodWithStaleFallback(pos) ?: continue
                val existing = entries[pos]
                val needsUpload = existing == null ||
                    existing.sourceRevision != lodData.chunkRevision ||
                    existing.builtStyle != activeStyle ||
                    existing.builtCellDim != lodData.cellDim ||
                    existing.builtMergeAxis != activeMergeAxis ||
                    existing.builtCaveCulling != activeCaveCulling ||
                    existing.builtBackfaceCulling != activeBackfaceCulling

                if (needsUpload) {
                    val quads = LodMeshBuilder.buildMergedQuads(
                        lod = lodData,
                        style = activeStyle,
                        mergeAxis = activeMergeAxis,
                        caveCulling = activeCaveCulling,
                        backfaceCulling = activeBackfaceCulling
                    )
                    val target = existing ?: LodGpuEntry(pos).also { entries[pos] = it }
                    uploadQuadsToEntry(target, quads, lodData.chunkRevision, lodData.cellDim, activeStyle, activeMergeAxis, activeCaveCulling, activeBackfaceCulling)
                    uploads++
                }
            }
        }

        // Bound GPU/CPU cache size with LRU eviction
        if (entries.size > maxEntries) {
            val it = entries.entries.iterator()
            while (entries.size > maxEntries && it.hasNext()) {
                val doomed = it.next().value
                if (uploadToGpu) releaseEntryGpu(doomed)
                it.remove()
            }
        }

        for (entry in entries.values) {
            val dx = (entry.centerX - focusX) / Chunk.SIZE
            val dz = (entry.centerZ - focusZ) / Chunk.SIZE
            val distChunks = sqrt(dx * dx + dz * dz).toInt()
            if (distChunks > maxRadiusChunks) {
                maxRadiusChunks = distChunks
            }
        }
        cachedEntryCount = entries.size
        maxCachedChunkRadius = maxRadiusChunks
    }

    /**
     * Draws all cached Layer 3 LOD meshes outside [layerThresholds].`layer2EndBlocks` (or any
     * unloaded cached chunk within `distantViewDistanceChunks`), clipped cleanly via
     * `gl_ClipDistance` or shader fragment discard fallback.
     */
    fun render(
        viewProjectionMatrix: FloatArray,
        cameraX: Double,
        cameraY: Double,
        cameraZ: Double,
        fogState: SkyFogState,
        layerThresholds: EffectiveLayerThresholds,
        distantViewEnabled: Boolean,
        distantViewDistanceChunks: Int,
        loadedChunkPositions: Set<ChunkPos>
    ): Int {
        lastLodDrawCount = 0
        lastLodVertexCount = 0
        if (!distantViewEnabled || entries.isEmpty()) return 0
        val shader = lodShader ?: return 0
        if (shader.programId == 0) return 0

        val maxDistBlocks = distantViewDistanceChunks.coerceAtLeast(1) * Chunk.SIZE.toFloat()
        val loadedCutoffBlocks = layerThresholds.layer2EndBlocks
        val loadedClipRadius = if (lodRotEnabled) 0f else layerThresholds.layer1EndBlocks

        graphicsBackend.setBlending(false)
        graphicsBackend.setDepthTest(true)
        graphicsBackend.setDepthFunc(GlConstants.GL_LEQUAL)
        graphicsBackend.setCullFace(lodBackfaceCulling)

        val useHwClip = clipDistanceEnabled
        if (useHwClip) {
            graphicsBackend.setClipDistanceEnabled(0, true)
        }

        var drawn = 0
        var verts = 0
        try {
            shader.bind()
            shader.setUniformMatrix4fv("uMVPMatrix", viewProjectionMatrix)
            shader.setUniform1f("uClipRadius", loadedClipRadius)
            shader.setUniform3f("uSunDir", fogState.sunDirX, fogState.sunDirY, fogState.sunDirZ)
            shader.setUniform3f("uFogColor", fogState.horizonR, fogState.horizonG, fogState.horizonB)
            shader.setUniform1f("uFogStart", fogState.fogStartBlocks)
            shader.setUniform1f("uFogEnd", fogState.fogEndBlocks)
            shader.setUniform1i("uFogEnabled", if (fogState.fogEnabled) 1 else 0)
            shader.setUniform1i("uFadeEnabled", if (lodFadeEnabled && loadedClipRadius > 0f) 1 else 0)
            shader.setUniform1f("uFadeStart", (loadedClipRadius - Chunk.SIZE).coerceAtLeast(0f))
            shader.setUniform1f("uFadeEnd", loadedClipRadius)

            var activeClip = loadedClipRadius
            for (entry in entries.values) {
                if (entry.vaoId == 0 || entry.vertexCount <= 0) continue
                val dx = (entry.centerX - cameraX).toFloat()
                val dz = (entry.centerZ - cameraZ).toFloat()
                val dist = sqrt(dx * dx + dz * dz)
                if (dist > maxDistBlocks) continue
                val isLoaded = loadedChunkPositions.contains(entry.pos)
                // Skip loaded chunks that Layer 1/2 already draw in full detail
                if (!lodRotEnabled && isLoaded && dist < loadedCutoffBlocks) {
                    continue
                }
                // Unloaded cached LOD entries must NEVER be discarded by the full-chunk clip radius
                val desiredClip = if (!isLoaded || lodRotEnabled) 0f else loadedClipRadius
                if (desiredClip != activeClip) {
                    activeClip = desiredClip
                    shader.setUniform1f("uClipRadius", activeClip)
                    shader.setUniform1i("uFadeEnabled", if (lodFadeEnabled && activeClip > 0f) 1 else 0)
                    shader.setUniform1f("uFadeStart", (activeClip - Chunk.SIZE).coerceAtLeast(0f))
                    shader.setUniform1f("uFadeEnd", activeClip)
                }
                shader.setUniform3f(
                    "uCameraOffset",
                    (entry.pos.x * Chunk.SIZE - cameraX).toFloat(),
                    (entry.pos.y * Chunk.SIZE - cameraY).toFloat(),
                    (entry.pos.z * Chunk.SIZE - cameraZ).toFloat()
                )
                graphicsBackend.bindVertexArray(entry.vaoId)
                graphicsBackend.drawArrays(GlConstants.GL_TRIANGLES, 0, entry.vertexCount)
                drawn++
                verts += entry.vertexCount
            }
            graphicsBackend.bindVertexArray(0)
            shader.unbind()
        } finally {
            if (useHwClip) {
                graphicsBackend.setClipDistanceEnabled(0, false)
            }
        }

        lastLodDrawCount = drawn
        lastLodVertexCount = verts
        return drawn
    }

    private fun uploadQuadsToEntry(
        entry: LodGpuEntry,
        quads: List<LodMergedQuad>,
        revision: Long,
        cellDim: Int,
        style: Layer3Style,
        mergeAxis: LodMergeAxis,
        caveCulling: Boolean,
        backfaceCulling: Boolean
    ) {
        entry.sourceRevision = revision
        entry.builtStyle = style
        entry.builtCellDim = cellDim
        entry.builtMergeAxis = mergeAxis
        entry.builtCaveCulling = caveCulling
        entry.builtBackfaceCulling = backfaceCulling

        var faceCount = 0
        for (i in 0 until quads.size) {
            faceCount += Integer.bitCount(quads[i].exposedFaceMask and 0x3F)
        }
        val vertexCount = faceCount * 6
        if (vertexCount == 0) {
            entry.vertexCount = 0
            return
        }

        val floatCount = vertexCount * FLOATS_PER_VERTEX
        ensureStagingCapacity(floatCount)
        val out = stagingFloats
        var cursor = 0

        for (i in 0 until quads.size) {
            val q = quads[i]
            val x0 = (q.startCellX * cellDim).toFloat()
            val x1 = ((q.startCellX + q.widthCells) * cellDim).toFloat()
            val z0 = (q.startCellZ * cellDim).toFloat()
            val z1 = ((q.startCellZ + q.depthCells) * cellDim).toFloat()
            val y0 = q.bottomY.toFloat()
            val y1 = (q.topY + 1).toFloat()
            val r = ((q.colorArgb ushr 16) and 0xFF) / 255f
            val g = ((q.colorArgb ushr 8) and 0xFF) / 255f
            val b = (q.colorArgb and 0xFF) / 255f
            val mask = q.exposedFaceMask

            if ((mask and LodMeshBuilder.FACE_POS_Y) != 0) {
                cursor = writeFace(out, cursor, x0, y1, z0, x0, y1, z1, x1, y1, z1, x1, y1, z0, r, g, b, 0f, 1f, 0f)
            }
            if ((mask and LodMeshBuilder.FACE_NEG_Y) != 0) {
                cursor = writeFace(out, cursor, x0, y0, z1, x0, y0, z0, x1, y0, z0, x1, y0, z1, r, g, b, 0f, -1f, 0f)
            }
            if ((mask and LodMeshBuilder.FACE_POS_X) != 0) {
                cursor = writeFace(out, cursor, x1, y0, z1, x1, y0, z0, x1, y1, z0, x1, y1, z1, r, g, b, 1f, 0f, 0f)
            }
            if ((mask and LodMeshBuilder.FACE_NEG_X) != 0) {
                cursor = writeFace(out, cursor, x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0, r, g, b, -1f, 0f, 0f)
            }
            if ((mask and LodMeshBuilder.FACE_POS_Z) != 0) {
                cursor = writeFace(out, cursor, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, r, g, b, 0f, 0f, 1f)
            }
            if ((mask and LodMeshBuilder.FACE_NEG_Z) != 0) {
                cursor = writeFace(out, cursor, x1, y0, z0, x0, y0, z0, x0, y1, z0, x1, y1, z0, r, g, b, 0f, 0f, -1f)
            }
        }

        if (entry.vaoId == 0) {
            entry.vaoId = graphicsBackend.createVertexArray()
        }
        if (entry.vboId == 0) {
            entry.vboId = graphicsBackend.createBuffer()
        }
        if (entry.vaoId == 0 || entry.vboId == 0) {
            entry.vertexCount = 0
            return
        }

        stagingBuffer.clear()
        stagingBuffer.put(out, 0, cursor)
        stagingBuffer.flip()

        graphicsBackend.bindVertexArray(entry.vaoId)
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, entry.vboId)
        graphicsBackend.uploadBuffer(GlConstants.GL_ARRAY_BUFFER, stagingBuffer, GlConstants.GL_STATIC_DRAW)
        graphicsBackend.enableVertexAttribArray(0)
        graphicsBackend.vertexAttribPointer(0, 3, GlConstants.GL_FLOAT, false, STRIDE_BYTES, 0)
        graphicsBackend.enableVertexAttribArray(1)
        graphicsBackend.vertexAttribPointer(1, 3, GlConstants.GL_FLOAT, false, STRIDE_BYTES, 3 * 4)
        graphicsBackend.enableVertexAttribArray(2)
        graphicsBackend.vertexAttribPointer(2, 3, GlConstants.GL_FLOAT, false, STRIDE_BYTES, 6 * 4)
        graphicsBackend.bindVertexArray(0)
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, 0)

        entry.vertexCount = cursor / FLOATS_PER_VERTEX
    }

    private fun writeFace(
        out: FloatArray,
        start: Int,
        x0: Float, y0: Float, z0: Float,
        x1: Float, y1: Float, z1: Float,
        x2: Float, y2: Float, z2: Float,
        x3: Float, y3: Float, z3: Float,
        r: Float, g: Float, b: Float,
        nx: Float, ny: Float, nz: Float
    ): Int {
        var c = start
        c = writeVert(out, c, x0, y0, z0, r, g, b, nx, ny, nz)
        c = writeVert(out, c, x1, y1, z1, r, g, b, nx, ny, nz)
        c = writeVert(out, c, x2, y2, z2, r, g, b, nx, ny, nz)
        c = writeVert(out, c, x0, y0, z0, r, g, b, nx, ny, nz)
        c = writeVert(out, c, x2, y2, z2, r, g, b, nx, ny, nz)
        c = writeVert(out, c, x3, y3, z3, r, g, b, nx, ny, nz)
        return c
    }

    private fun writeVert(
        out: FloatArray,
        c: Int,
        x: Float, y: Float, z: Float,
        r: Float, g: Float, b: Float,
        nx: Float, ny: Float, nz: Float
    ): Int {
        out[c] = x; out[c + 1] = y; out[c + 2] = z
        out[c + 3] = r; out[c + 4] = g; out[c + 5] = b
        out[c + 6] = nx; out[c + 7] = ny; out[c + 8] = nz
        return c + 9
    }

    private fun ensureStagingCapacity(requiredFloats: Int) {
        if (stagingFloats.size >= requiredFloats) return
        var newSize = stagingFloats.size
        while (newSize < requiredFloats) {
            newSize *= 2
        }
        stagingFloats = FloatArray(newSize)
        stagingBuffer = ByteBuffer.allocateDirect(newSize * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }

    fun invalidate() {
        lodShader?.invalidate()
        lodShader = null
        for (entry in entries.values) {
            entry.vaoId = 0
            entry.vboId = 0
            entry.vertexCount = 0
            entry.sourceRevision = -1L
        }
    }

    fun release() {
        lodShader?.release()
        lodShader = null
        clearEntries(releaseGpu = true)
    }

    private fun clearEntries(releaseGpu: Boolean) {
        if (releaseGpu) {
            for (entry in entries.values) {
                releaseEntryGpu(entry)
            }
        }
        entries.clear()
        cachedEntryCount = 0
        maxCachedChunkRadius = 0
    }

    private fun releaseEntryGpu(entry: LodGpuEntry) {
        if (entry.vboId != 0) {
            graphicsBackend.deleteBuffer(entry.vboId)
            entry.vboId = 0
        }
        if (entry.vaoId != 0) {
            graphicsBackend.deleteVertexArray(entry.vaoId)
            entry.vaoId = 0
        }
        entry.vertexCount = 0
    }

    companion object {
        private const val FLOATS_PER_VERTEX = 9 // pos(3) + color(3) + normal(3)
        private const val STRIDE_BYTES = FLOATS_PER_VERTEX * 4
        private const val INITIAL_STAGING_FLOATS = 16384
        private const val MAX_BUILDS_PER_UPDATE = 4
        private const val MAX_UPLOADS_PER_UPDATE = 4

        fun maxEntriesForProfile(profile: LodMemoryProfile): Int = when (profile) {
            LodMemoryProfile.LOW -> 256
            LodMemoryProfile.BALANCED -> 1024
            LodMemoryProfile.PERFORMANCE -> 2560
        }
    }
}
