package com.nitrous.tessellate.graphics

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import com.nitrous.tessellate.save.WorldSaveManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import com.nitrous.tessellate.karmi.dom.KarmiJsonArray as JSONArray
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject as JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Cubemap panorama face specification verified against Tessellate's coordinate system.
 *
 * Coordinate Convention (verified against [Camera3D] & [com.nitrous.tessellate.math.Matrix4.lookAt]):
 * - World axes: Right-handed, +Y up, +X east/right when facing North (-Z).
 * - Reference forward: Camera yaw=0, pitch=0 faces -Z `(0, 0, -1)` with world +Y `(0, 1, 0)` up.
 * - Camera-relative rendering: World/Entity/Showcase shaders subtract `(eyeX, eyeY, eyeZ)` so the
 *   view matrix camera sits at `(0, 0, 0)` looking along `(forwardX, forwardY, forwardZ)`.
 * - Framebuffer readback orientation: `glReadPixels` yields bottom-to-top rows; rows are flipped
 *   vertically in place prior to PNG encoding so every saved PNG is top-to-bottom right-side-up.
 * - Unfolded cross layout around `Z-` (Front):
 *   - `X+` (Right):  forward `(1, 0, 0)`,  up `(0, 1, 0)`
 *   - `X-` (Left):   forward `(-1, 0, 0)`, up `(0, 1, 0)`
 *   - `Y+` (Top):    forward `(0, 1, 0)`,  up `(0, 0, 1)`  (bottom edge meets top of `Z-`)
 *   - `Y-` (Bottom): forward `(0, -1, 0)`, up `(0, 0, -1)` (top edge meets bottom of `Z-`)
 *   - `Z+` (Back):   forward `(0, 0, 1)`,  up `(0, 1, 0)`
 *   - `Z-` (Front):  forward `(0, 0, -1)`, up `(0, 1, 0)`
 */
enum class PanoramaFace(
    val label: String,
    val fileName: String,
    val forwardX: Float,
    val forwardY: Float,
    val forwardZ: Float,
    val upX: Float,
    val upY: Float,
    val upZ: Float
) {
    X_POS("X+", "panorama_x_pos.png", 1f, 0f, 0f, 0f, 1f, 0f),
    X_NEG("X-", "panorama_x_neg.png", -1f, 0f, 0f, 0f, 1f, 0f),
    Y_POS("Y+", "panorama_y_pos.png", 0f, 1f, 0f, 0f, 0f, 1f),
    Y_NEG("Y-", "panorama_y_neg.png", 0f, -1f, 0f, 0f, 0f, -1f),
    Z_POS("Z+", "panorama_z_pos.png", 0f, 0f, 1f, 0f, 1f, 0f),
    Z_NEG("Z-", "panorama_z_neg.png", 0f, 0f, -1f, 0f, 1f, 0f)
}

data class PanoramaOrigin(
    val x: Double,
    val y: Double,
    val z: Double
)

data class PanoramaCaptureResult(
    val zipFile: File,
    val faceFileNames: List<String>,
    val metadataJson: String,
    val origin: PanoramaOrigin,
    val resolution: Int,
    val timestampEpochMs: Long
)

sealed interface PanoramaStepOutcome {
    data object Idle : PanoramaStepOutcome
    data class CapturedFace(val face: PanoramaFace, val completedCount: Int, val totalCount: Int) : PanoramaStepOutcome
    data object Packaging : PanoramaStepOutcome
    data class Failed(val error: Throwable) : PanoramaStepOutcome
}

/**
 * Developer utility capturing 6 square 90-degree cubemap faces from a single camera origin
 * into an off-screen FBO, vertically orienting readback pixels, compressing PNGs off the GL thread,
 * and packaging them with `panorama_metadata.json` into a shareable ZIP archive.
 */
class PanoramaCapture(
    private val context: Context,
    private val backend: GraphicsBackend,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val outputDirProvider: () -> File = { File(WorldSaveManager.getBaseFilesDir(context), "panoramas") },
    private val rendererInfoProvider: () -> Map<String, String> = { emptyMap() }
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val encodeMutex = Mutex()
    private val sessionLock = Any()

    private var activeSession: ActiveSession? = null

    private class ActiveSession(
        val resolution: Int,
        val origin: PanoramaOrigin,
        val timestampMs: Long,
        val workDir: File,
        val zipFile: File,
        val metadataJson: String,
        val rendererScene: (PanoramaFace) -> Unit,
        val onProgress: ((String) -> Unit)?,
        val onComplete: (Result<PanoramaCaptureResult>) -> Unit
    ) {
        var nextFaceIndex: Int = 0
        var fboId: Int = 0
        var colorTexId: Int = 0
        var depthRboId: Int = 0
        var glResourcesInitialized: Boolean = false
        var readbackBuffer: ByteBuffer? = null
        var topRowScratch: ByteArray? = null
        var bottomRowScratch: ByteArray? = null
        val encodeJobs = ArrayList<Job>(PanoramaFace.entries.size)
        val inFlightSlots = java.util.concurrent.Semaphore(MAX_IN_FLIGHT_ENCODES)
        var cancelled: Boolean = false
        var finished: Boolean = false
    }

    val isCaptureInProgress: Boolean
        get() = synchronized(sessionLock) { activeSession != null && !(activeSession?.finished ?: true) }

    /**
     * Queues a 6-face panorama capture at [resolution] (1080 or 2048).
     * Does not run at startup and executes GL work only when driven on the GL thread via [stepGlCapture].
     */
    fun requestCapture(
        resolution: Int,
        camera: Camera3D,
        rendererScene: (PanoramaFace) -> Unit,
        onProgress: ((String) -> Unit)? = null,
        onComplete: (Result<PanoramaCaptureResult>) -> Unit
    ): Boolean {
        if (resolution !in SUPPORTED_RESOLUTIONS) {
            val err = IllegalArgumentException("Unsupported panorama resolution $resolution. Supported: 1080, 2048.")
            onComplete(Result.failure(err))
            return false
        }

        val originSnapshot = camera.captureSnapshot()
        val origin = PanoramaOrigin(originSnapshot.eyeX, originSnapshot.eyeY, originSnapshot.eyeZ)
        val timestampMs = System.currentTimeMillis()
        val rootDir = outputDirProvider()
        if (!rootDir.exists() && !rootDir.mkdirs()) {
            onComplete(Result.failure(IllegalStateException("Unable to create panorama output directory: ${rootDir.absolutePath}")))
            return false
        }
        val workDir = File(rootDir, "tmp_${timestampMs}_${UUID.randomUUID().toString().take(8)}")
        if (!workDir.exists() && !workDir.mkdirs()) {
            onComplete(Result.failure(IllegalStateException("Unable to create temporary panorama directory: ${workDir.absolutePath}")))
            return false
        }

        val zipFile = File(rootDir, "tessellate_panorama_${resolution}_${timestampMs}.zip")
        val metadataJson = buildMetadataJson(
            origin = origin,
            resolution = resolution,
            timestampMs = timestampMs,
            rendererInfo = rendererInfoProvider()
        )

        synchronized(sessionLock) {
            if (activeSession != null && !(activeSession?.finished ?: true)) {
                workDir.deleteRecursively()
                onComplete(Result.failure(IllegalStateException("Panorama capture already in progress.")))
                return false
            }
            activeSession = ActiveSession(
                resolution = resolution,
                origin = origin,
                timestampMs = timestampMs,
                workDir = workDir,
                zipFile = zipFile,
                metadataJson = metadataJson,
                rendererScene = rendererScene,
                onProgress = onProgress,
                onComplete = onComplete
            )
        }
        onProgress?.invoke("Queued ${resolution}x${resolution} panorama capture...")
        return true
    }

    /**
     * Advances the active panorama capture by one face on the current GL thread.
     * Always captures and restores GL state + [camera] state around every GL touch.
     */
    fun stepGlCapture(camera: Camera3D): PanoramaStepOutcome {
        val session = synchronized(sessionLock) {
            activeSession
        } ?: return PanoramaStepOutcome.Idle

        if (session.finished || session.cancelled) {
            cleanupGlSession(session)
            return PanoramaStepOutcome.Idle
        }

        if (session.nextFaceIndex >= PanoramaFace.entries.size) {
            return PanoramaStepOutcome.Packaging
        }

        // Bound simultaneous raw buffers in memory: wait cleanly until an encoder slot is free
        if (!session.inFlightSlots.tryAcquire()) {
            return PanoramaStepOutcome.Packaging
        }

        val face = PanoramaFace.entries[session.nextFaceIndex]
        var savedCamera: Camera3D.Snapshot? = null
        var savedGl: GlStateSnapshot? = null
        // Once an encoder job is launched, that job owns releasing the semaphore slot.
        var slotOwnedByEncoder = false

        try {
            // These calls can fail too. Keep them inside the protected region so every
            // acquired slot is released and a successfully captured camera state is restored.
            savedCamera = camera.captureSnapshot()
            savedGl = backend.captureGlState()

            val maxSize = backend.queryMaxRenderTargetSize()
            if (session.resolution > maxSize) {
                throw IllegalStateException(
                    "Requested panorama resolution ${session.resolution} exceeds max GPU render target size $maxSize."
                )
            }

            if (!session.glResourcesInitialized) {
                initRenderTarget(session)
            }

            backend.bindFramebuffer(GlConstants.GL_FRAMEBUFFER, session.fboId)
            backend.setViewport(0, 0, session.resolution, session.resolution)
            backend.setScissorTest(false)
            backend.setDepthMask(true)
            backend.clear(SKY_CLEAR_R, SKY_CLEAR_G, SKY_CLEAR_B, SKY_CLEAR_A)

            camera.setFixedOriginOrientation(
                originX = session.origin.x,
                originY = session.origin.y,
                originZ = session.origin.z,
                dirX = face.forwardX,
                dirY = face.forwardY,
                dirZ = face.forwardZ,
                upX = face.upX,
                upY = face.upY,
                upZ = face.upZ,
                fovDegrees = PANORAMA_FOV_DEGREES,
                aspectRatio = 1.0f
            )

            session.rendererScene.invoke(face)

            val buffer = ensureReadbackBuffer(session)
            buffer.clear()
            backend.readPixelsRgba(0, 0, session.resolution, session.resolution, buffer)
            buffer.rewind()

            val (topScratch, bottomScratch) = ensureRowScratches(session)
            flipRowsVerticallyInPlace(buffer, session.resolution, session.resolution, topScratch, bottomScratch)

            val faceFile = File(session.workDir, face.fileName)
            val width = session.resolution
            val height = session.resolution
            val argbPixels = rgbaBufferToArgbIntArray(buffer, width, height)

            val job = scope.launch {
                try {
                    encodeMutex.withLock {
                        if (!session.cancelled) {
                            writePngFromArgbPixels(argbPixels, width, height, faceFile)
                        }
                    }
                } finally {
                    session.inFlightSlots.release()
                }
            }
            session.encodeJobs.add(job)
            slotOwnedByEncoder = true
            session.nextFaceIndex++

            val completed = session.nextFaceIndex
            val total = PanoramaFace.entries.size
            session.onProgress?.invoke("Captured ${face.label} ($completed/$total)")

            if (completed >= total) {
                cleanupGlSession(session)
                finalizeArchiveAsync(session)
            }
            return PanoramaStepOutcome.CapturedFace(face, completed, total)
        } catch (t: Throwable) {
            if (!slotOwnedByEncoder) {
                session.inFlightSlots.release()
            }
            Log.e(TAG, "Panorama capture failed during face ${face.label}", t)
            session.cancelled = true
            session.finished = true
            runCatching { cleanupGlSession(session) }
                .onFailure { Log.e(TAG, "Failed releasing panorama GL resources after capture error", it) }
            session.encodeJobs.forEach { it.cancel() }
            deleteWorkDirAfterEncoders(session)
            synchronized(sessionLock) {
                if (activeSession === session) {
                    activeSession = null
                }
            }
            session.onComplete(Result.failure(t))
            return PanoramaStepOutcome.Failed(t)
        } finally {
            // Restoration must not mask the original capture failure.
            savedCamera?.let { snapshot ->
                runCatching { camera.restoreSnapshot(snapshot) }
                    .onFailure { Log.e(TAG, "Failed restoring camera after panorama capture", it) }
            }
            savedGl?.let { snapshot ->
                runCatching { backend.restoreGlState(snapshot) }
                    .onFailure { Log.e(TAG, "Failed restoring GL state after panorama capture", it) }
            }
        }
    }

    /**
     * Cancels any in-flight capture, releases GPU FBO/texture/renderbuffer resources (when invoked on GL thread)
     * or marks the session cancelled for immediate cleanup on the next GL frame, and deletes temporary files.
     */
    fun cancelCapture(isGlThread: Boolean = false) {
        val session = synchronized(sessionLock) {
            val current = activeSession
            if (current != null && !current.finished) {
                current.cancelled = true
                current.finished = true
                activeSession = null
                current
            } else {
                null
            }
        } ?: return

        if (isGlThread) {
            cleanupGlSession(session)
        }
        session.encodeJobs.forEach { it.cancel() }
        deleteWorkDirAfterEncoders(session)
        session.onComplete(Result.failure(InterruptedException("Panorama capture cancelled.")))
    }

    fun releaseOnGlThread() {
        val session = synchronized(sessionLock) {
            activeSession.also { activeSession = null }
        } ?: return
        session.cancelled = true
        session.finished = true
        cleanupGlSession(session)
        session.encodeJobs.forEach { it.cancel() }
        deleteWorkDirAfterEncoders(session)
    }

    /**
     * Bitmap compression is blocking and may not stop immediately when its coroutine is
     * cancelled. Wait for every encoder to leave the file before deleting its work directory.
     */
    private fun deleteWorkDirAfterEncoders(session: ActiveSession) {
        scope.launch {
            session.encodeJobs.forEach { job ->
                val finished = withTimeoutOrNull(ENCODE_JOIN_TIMEOUT_MS) {
                    job.join()
                    true
                } ?: false
                if (!finished) {
                    Log.w(TAG, "Timed out waiting for panorama encoder job during cleanup after ${ENCODE_JOIN_TIMEOUT_MS}ms")
                }
            }
            session.workDir.deleteRecursively()
        }
    }

    private fun initRenderTarget(session: ActiveSession) {
        val res = session.resolution
        val fbo = backend.createFramebuffer()
        val colorTex = backend.createTexture()
        val depthRb = backend.createRenderbuffer()
        if (fbo == 0 || colorTex == 0 || depthRb == 0) {
            if (fbo != 0) backend.deleteFramebuffer(fbo)
            if (colorTex != 0) backend.deleteTexture(colorTex)
            if (depthRb != 0) backend.deleteRenderbuffer(depthRb)
            throw IllegalStateException("Failed creating off-screen panorama render target (fbo=$fbo, tex=$colorTex, rbo=$depthRb)")
        }

        try {
            backend.activeTexture(GlConstants.GL_TEXTURE0)
            backend.bindTexture(GlConstants.GL_TEXTURE_2D, colorTex)
            backend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_MIN_FILTER, GlConstants.GL_LINEAR)
            backend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_MAG_FILTER, GlConstants.GL_LINEAR)
            backend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_S, GlConstants.GL_CLAMP_TO_EDGE)
            backend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_T, GlConstants.GL_CLAMP_TO_EDGE)
            backend.uploadTexture2D(
                target = GlConstants.GL_TEXTURE_2D,
                level = 0,
                internalFormat = GlConstants.GL_RGBA8,
                width = res,
                height = res,
                border = 0,
                format = GlConstants.GL_RGBA,
                type = GlConstants.GL_UNSIGNED_BYTE,
                pixels = null
            )

            backend.bindRenderbuffer(GlConstants.GL_RENDERBUFFER, depthRb)
            backend.renderbufferStorage(GlConstants.GL_RENDERBUFFER, GlConstants.GL_DEPTH_COMPONENT16, res, res)

            backend.bindFramebuffer(GlConstants.GL_FRAMEBUFFER, fbo)
            backend.framebufferTexture2D(GlConstants.GL_FRAMEBUFFER, GlConstants.GL_COLOR_ATTACHMENT0, GlConstants.GL_TEXTURE_2D, colorTex, 0)
            backend.framebufferRenderbuffer(GlConstants.GL_FRAMEBUFFER, GlConstants.GL_DEPTH_ATTACHMENT, GlConstants.GL_RENDERBUFFER, depthRb)

            val status = backend.checkFramebufferStatus(GlConstants.GL_FRAMEBUFFER)
            if (status != GlConstants.GL_FRAMEBUFFER_COMPLETE) {
                throw IllegalStateException("Panorama framebuffer incomplete: 0x${Integer.toHexString(status)}")
            }

            session.fboId = fbo
            session.colorTexId = colorTex
            session.depthRboId = depthRb
            session.glResourcesInitialized = true
        } catch (t: Throwable) {
            backend.deleteFramebuffer(fbo)
            backend.deleteTexture(colorTex)
            backend.deleteRenderbuffer(depthRb)
            throw t
        }
    }

    private fun ensureReadbackBuffer(session: ActiveSession): ByteBuffer {
        val needed = session.resolution * session.resolution * 4
        val existing = session.readbackBuffer
        if (existing != null && existing.capacity() >= needed) {
            return existing
        }
        return ByteBuffer.allocateDirect(needed).order(ByteOrder.nativeOrder()).also {
            session.readbackBuffer = it
        }
    }

    private fun ensureRowScratches(session: ActiveSession): Pair<ByteArray, ByteArray> {
        val rowBytes = session.resolution * 4
        val top = session.topRowScratch?.takeIf { it.size >= rowBytes }
            ?: ByteArray(rowBytes).also { session.topRowScratch = it }
        val bottom = session.bottomRowScratch?.takeIf { it.size >= rowBytes }
            ?: ByteArray(rowBytes).also { session.bottomRowScratch = it }
        return top to bottom
    }

    private fun cleanupGlSession(session: ActiveSession) {
        if (session.glResourcesInitialized || session.fboId != 0 || session.colorTexId != 0 || session.depthRboId != 0) {
            if (session.fboId != 0) {
                backend.deleteFramebuffer(session.fboId)
                session.fboId = 0
            }
            if (session.colorTexId != 0) {
                backend.deleteTexture(session.colorTexId)
                session.colorTexId = 0
            }
            if (session.depthRboId != 0) {
                backend.deleteRenderbuffer(session.depthRboId)
                session.depthRboId = 0
            }
            session.glResourcesInitialized = false
        }
        session.readbackBuffer = null
        session.topRowScratch = null
        session.bottomRowScratch = null
    }

    private fun finalizeArchiveAsync(session: ActiveSession) {
        scope.launch {
            try {
                for (job in session.encodeJobs) {
                    val finished = withTimeoutOrNull(ENCODE_JOIN_TIMEOUT_MS) {
                        job.join()
                        true
                    } ?: false
                    if (!finished) {
                        throw IllegalStateException("Panorama face encoder timed out after ${ENCODE_JOIN_TIMEOUT_MS}ms")
                    }
                }
                if (session.cancelled) {
                    session.workDir.deleteRecursively()
                    return@launch
                }

                val metadataFile = File(session.workDir, METADATA_FILE_NAME)
                metadataFile.writeText(session.metadataJson, Charsets.UTF_8)

                val expectedFiles = PanoramaFace.entries.map { File(session.workDir, it.fileName) } + metadataFile
                for (f in expectedFiles) {
                    if (!f.exists() || f.length() <= 0L) {
                        throw IllegalStateException("Missing or empty panorama entry: ${f.name}")
                    }
                }

                packageFilesToZip(expectedFiles, session.zipFile)
                session.workDir.deleteRecursively()

                synchronized(sessionLock) {
                    session.finished = true
                    if (activeSession === session) {
                        activeSession = null
                    }
                }
                session.onComplete(
                    Result.success(
                        PanoramaCaptureResult(
                            zipFile = session.zipFile,
                            faceFileNames = PanoramaFace.entries.map { it.fileName },
                            metadataJson = session.metadataJson,
                            origin = session.origin,
                            resolution = session.resolution,
                            timestampEpochMs = session.timestampMs
                        )
                    )
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Failed packaging panorama ZIP", t)
                session.workDir.deleteRecursively()
                session.zipFile.delete()
                synchronized(sessionLock) {
                    session.finished = true
                    if (activeSession === session) {
                        activeSession = null
                    }
                }
                session.onComplete(Result.failure(t))
            }
        }
    }

    companion object {
        private const val TAG = "Tessellate.Panorama"
        const val RES_1080 = 1080
        const val RES_2048 = 2048
        val SUPPORTED_RESOLUTIONS = setOf(RES_1080, RES_2048)
        const val PANORAMA_FOV_DEGREES = 90f
        const val METADATA_FILE_NAME = "panorama_metadata.json"
        private const val MAX_IN_FLIGHT_ENCODES = 1

        private const val SKY_CLEAR_R = 0.45f
        private const val SKY_CLEAR_G = 0.65f
        private const val SKY_CLEAR_B = 1.0f
        private const val SKY_CLEAR_A = 1.0f

        /**
         * Flips a bottom-to-top `glReadPixels` RGBA buffer vertically in place to top-to-bottom order.
         */
        fun flipRowsVerticallyInPlace(
            rgbaBuffer: ByteBuffer,
            width: Int,
            height: Int,
            topRowScratch: ByteArray = ByteArray(width * 4),
            bottomRowScratch: ByteArray = ByteArray(width * 4)
        ) {
            val rowBytes = width * 4
            val halfHeight = height / 2
            val dup = rgbaBuffer.duplicate()
            for (y in 0 until halfHeight) {
                val topOffset = y * rowBytes
                val bottomOffset = (height - 1 - y) * rowBytes

                dup.position(topOffset)
                dup.get(topRowScratch, 0, rowBytes)

                dup.position(bottomOffset)
                dup.get(bottomRowScratch, 0, rowBytes)

                dup.position(topOffset)
                dup.put(bottomRowScratch, 0, rowBytes)

                dup.position(bottomOffset)
                dup.put(topRowScratch, 0, rowBytes)
            }
        }

        fun rgbaBufferToArgbIntArray(rgbaBuffer: ByteBuffer, width: Int, height: Int): IntArray {
            val pixelCount = width * height
            val argb = IntArray(pixelCount)
            val dup = rgbaBuffer.duplicate()
            dup.position(0)
            val rowBytes = ByteArray(width * 4)
            var outIdx = 0
            for (y in 0 until height) {
                dup.get(rowBytes, 0, rowBytes.size)
                var b = 0
                while (b < rowBytes.size) {
                    val r = rowBytes[b].toInt() and 0xFF
                    val g = rowBytes[b + 1].toInt() and 0xFF
                    val bl = rowBytes[b + 2].toInt() and 0xFF
                    val a = rowBytes[b + 3].toInt() and 0xFF
                    argb[outIdx++] = (a shl 24) or (r shl 16) or (g shl 8) or bl
                    b += 4
                }
            }
            return argb
        }

        private fun writePngFromArgbPixels(argbPixels: IntArray, width: Int, height: Int, outFile: File) {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                bitmap.setPixels(argbPixels, 0, width, 0, 0, width, height)
                FileOutputStream(outFile).use { fos ->
                    BufferedOutputStream(fos).use { bos ->
                        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, bos)) {
                            throw IllegalStateException("Bitmap.compress failed for ${outFile.name}")
                        }
                        bos.flush()
                    }
                }
            } finally {
                bitmap.recycle()
            }
        }

        private fun packageFilesToZip(files: List<File>, zipOutFile: File) {
            val tmpZip = File(zipOutFile.parentFile, "${zipOutFile.name}.tmp")
            try {
                val buf = ByteArray(16 * 1024)
                ZipOutputStream(BufferedOutputStream(FileOutputStream(tmpZip))).use { zos ->
                    for (file in files) {
                        val entry = ZipEntry(file.name)
                        zos.putNextEntry(entry)
                        FileInputStream(file).use { fis ->
                            var totalBytes = 0L
                            var reads = 0
                            while (reads < MAX_ZIP_READ_ITERATIONS && totalBytes < MAX_ZIP_ENTRY_BYTES) {
                                reads++
                                val read = fis.read(buf)
                                if (read <= 0) break
                                totalBytes += read
                                zos.write(buf, 0, read)
                            }
                        }
                        zos.closeEntry()
                    }
                    zos.flush()
                }
                if (zipOutFile.exists()) {
                    zipOutFile.delete()
                }
                if (!tmpZip.renameTo(zipOutFile)) {
                    tmpZip.copyTo(zipOutFile, overwrite = true)
                    tmpZip.delete()
                }
            } finally {
                if (tmpZip.exists()) {
                    tmpZip.delete()
                }
            }
        }

        fun buildMetadataJson(
            origin: PanoramaOrigin,
            resolution: Int,
            timestampMs: Long,
            rendererInfo: Map<String, String> = emptyMap()
        ): String {
            val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val root = JSONObject().apply {
                put("formatVersion", 1)
                put("resolution", resolution)
                put("width", resolution)
                put("height", resolution)
                put("fovDegrees", PANORAMA_FOV_DEGREES.toDouble())
                put("aspectRatio", 1.0)
                put("worldAxisConvention", "right_handed_y_up_camera_relative_minus_z_reference_forward")
                put("rowOrientation", "top_to_bottom_vertically_flipped_from_gl_readpixels")
                put("timestampEpochMs", timestampMs)
                put("timestampIsoUtc", isoFormat.format(Date(timestampMs)))
                put(
                    "captureOrigin",
                    JSONObject().apply {
                        put("x", origin.x)
                        put("y", origin.y)
                        put("z", origin.z)
                    }
                )
                val facesArr = JSONArray()
                for (face in PanoramaFace.entries) {
                    facesArr.put(
                        JSONObject().apply {
                            put("label", face.label)
                            put("fileName", face.fileName)
                            put("forward", JSONArray().apply {
                                put(face.forwardX.toDouble())
                                put(face.forwardY.toDouble())
                                put(face.forwardZ.toDouble())
                            })
                            put("up", JSONArray().apply {
                                put(face.upX.toDouble())
                                put(face.upY.toDouble())
                                put(face.upZ.toDouble())
                            })
                        }
                    )
                }
                put("faces", facesArr)
                put(
                    "deviceRenderer",
                    JSONObject().apply {
                        put("deviceModel", Build.MODEL ?: "Android")
                        for ((k, v) in rendererInfo) {
                            put(k, v)
                        }
                    }
                )
            }
            return root.toString(2)
        }

        const val ENCODE_JOIN_TIMEOUT_MS: Long = 10_000L
        const val MAX_ZIP_ENTRY_BYTES: Long = 64L * 1024L * 1024L
        const val MAX_ZIP_READ_ITERATIONS: Int = 8192
    }
}
