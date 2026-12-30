package com.nitrous.tessellate.ui

import com.nitrous.tessellate.graphics.GlConstants
import com.nitrous.tessellate.graphics.GlesGraphicsBackend
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.graphics.Shader
import com.nitrous.tessellate.math.Matrix4
import com.nitrous.tessellate.texture.HslColorUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Dynamic 2D quad batcher for OpenGL ES 3.0 UI and bitmap font rendering.
 *
 * Groups consecutive screen-space quads sharing the same `(useTexture, whiteOverlay, textureHandle, hslShift)`
 * state into a single dynamic VBO + shared static EBO `glDrawElements` call, collapsing dozens of
 * per-glyph, 9-slice, and outline draw calls down to minimal GPU state changes while ensuring HSL
 * tints flush cleanly and never bleed between tool layers.
 */
class UiBatchRenderer(
    private val graphicsBackend: GraphicsBackend = GlesGraphicsBackend()
) {

    data class BatchRecord(
        var useTexture: Int = 0,
        var whiteOverlay: Int = 0,
        var textureHandle: Int = 0,
        var quadCount: Int = 0,
        var hslShiftX: Float = 0f,
        var hslShiftY: Float = 0f,
        var hslShiftZ: Float = 0f,
        var forceNearest: Boolean = true
    ) {
        fun set(
            useTexture: Int,
            whiteOverlay: Int,
            textureHandle: Int,
            quadCount: Int,
            hslShiftX: Float,
            hslShiftY: Float,
            hslShiftZ: Float,
            forceNearest: Boolean = true
        ) {
            this.useTexture = useTexture
            this.whiteOverlay = whiteOverlay
            this.textureHandle = textureHandle
            this.quadCount = quadCount
            this.hslShiftX = hslShiftX
            this.hslShiftY = hslShiftY
            this.hslShiftZ = hslShiftZ
            this.forceNearest = forceNearest
        }
    }

    private var batchShader: Shader? = null
    private var vaoId: Int = 0
    private var vboId: Int = 0
    private var eboId: Int = 0

    // 8 floats per vertex: (x, y, u, v, r, g, b, a) * 4 verts * MAX_QUADS
    private val vertexData = FloatArray(MAX_QUADS * FLOATS_PER_QUAD)
    private var vertexBuffer: FloatBuffer? = null
    private val activeOrtho = Matrix4.create()

    private var activeQuadCount: Int = 0
    private var batchUseTexture: Int = -1
    private var batchWhiteOverlay: Int = -1
    private var batchTextureHandle: Int = -1
    private var batchForceNearest: Boolean = true
    private var batchHslShiftX: Float = 0f
    private var batchHslShiftY: Float = 0f
    private var batchHslShiftZ: Float = 0f
    private var isInFrame: Boolean = false

    private val batchPool = ArrayList<BatchRecord>(32)
    private val recordedBatches = ArrayList<BatchRecord>(32)
    val lastFrameBatches: List<BatchRecord>
        get() = recordedBatches

    var lastFrameFlushCount: Int = 0
        private set
    var lastFrameBatchedQuadCount: Int = 0
        private set

    private var currentFrameFlushCount: Int = 0
    private var currentFrameQuadCount: Int = 0

    // Lazy retained replay buffer for throttled GUI frames (prevents blank-frame menu flicker)
    private var replayVertexData: FloatArray? = null
    private var replayFloatCursor: Int = 0
    private var replayQuadCount: Int = 0
    private val replayBatchPool = ArrayList<BatchRecord>(32)
    private val replayBatches = ArrayList<BatchRecord>(32)
    private var isCapturingGuiReplay: Boolean = false
    private var replayOverflowed: Boolean = false
    var hasGuiReplay: Boolean = false
        private set
    var lastFrameWasReplay: Boolean = false
        private set

    val activeVaoId: Int
        get() = vaoId

    val isGlInitialized: Boolean
        get() = (batchShader?.programId ?: 0) != 0 && vaoId != 0 && vboId != 0 && eboId != 0

    fun initGl() {
        release()

        val vao = graphicsBackend.createVertexArray()
        val vbo = graphicsBackend.createBuffer()
        val ebo = graphicsBackend.createBuffer()
        if (vao == 0 || vbo == 0 || ebo == 0) {
            android.util.Log.e("Tessellate.UiBatch", "UiBatchRenderer VAO/VBO/EBO creation failed (vao=$vao, vbo=$vbo, ebo=$ebo)")
            if (vao != 0) graphicsBackend.deleteVertexArray(vao)
            if (vbo != 0) graphicsBackend.deleteBuffer(vbo)
            if (ebo != 0) graphicsBackend.deleteBuffer(ebo)
            return
        }
        vaoId = vao
        vboId = vbo
        eboId = ebo

        vertexBuffer = ByteBuffer.allocateDirect(MAX_QUADS * FLOATS_PER_QUAD * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        val indices = ShortArray(MAX_QUADS * INDICES_PER_QUAD)
        for (q in 0 until MAX_QUADS) {
            val baseV = (q * 4).toShort()
            val iBase = q * 6
            indices[iBase + 0] = baseV
            indices[iBase + 1] = (baseV + 1).toShort()
            indices[iBase + 2] = (baseV + 2).toShort()
            indices[iBase + 3] = baseV
            indices[iBase + 4] = (baseV + 2).toShort()
            indices[iBase + 5] = (baseV + 3).toShort()
        }
        val iBuf = ByteBuffer.allocateDirect(indices.size * 2)
            .order(ByteOrder.nativeOrder())
            .asShortBuffer()
            .apply {
                put(indices)
                position(0)
            }

        graphicsBackend.bindVertexArray(vaoId)

        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, vboId)
        graphicsBackend.allocateBuffer(
            GlConstants.GL_ARRAY_BUFFER,
            MAX_QUADS * FLOATS_PER_QUAD * 4,
            GlConstants.GL_DYNAMIC_DRAW
        )

        graphicsBackend.bindBuffer(GlConstants.GL_ELEMENT_ARRAY_BUFFER, eboId)
        graphicsBackend.uploadBuffer(
            GlConstants.GL_ELEMENT_ARRAY_BUFFER,
            iBuf,
            GlConstants.GL_STATIC_DRAW
        )

        // Attrib 0: aPosition (vec2)
        graphicsBackend.enableVertexAttribArray(0)
        graphicsBackend.vertexAttribPointer(0, 2, GlConstants.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 0)
        // Attrib 1: aTexCoord (vec2)
        graphicsBackend.enableVertexAttribArray(1)
        graphicsBackend.vertexAttribPointer(1, 2, GlConstants.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 2 * 4)
        // Attrib 2: aColor (vec4)
        graphicsBackend.enableVertexAttribArray(2)
        graphicsBackend.vertexAttribPointer(2, 4, GlConstants.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 4 * 4)

        graphicsBackend.bindVertexArray(0)
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, 0)

        val vs = """
            #version 310 es
            layout (location = 0) in vec2 aPosition;
            layout (location = 1) in vec2 aTexCoord;
            layout (location = 2) in vec4 aColor;

            uniform mat4 uOrthoMatrix;
            out vec2 vTexCoord;
            out vec4 vColor;

            void main() {
                vTexCoord = aTexCoord;
                vColor = aColor;
                gl_Position = uOrthoMatrix * vec4(aPosition, 0.0, 1.0);
            }
        """.trimIndent()

        val fs = createFragmentShaderSource()

        batchShader = Shader(vs, fs, graphicsBackend).apply {
            if (!compile()) {
                android.util.Log.e("Tessellate.UiBatch", "UiBatchRenderer shader compilation failed; releasing partial GPU state")
                release()
                return
            }
        }
    }

    fun begin(orthoMatrix: FloatArray) {
        System.arraycopy(orthoMatrix, 0, activeOrtho, 0, minOf(16, orthoMatrix.size))
        activeQuadCount = 0
        batchUseTexture = -1
        batchWhiteOverlay = -1
        batchTextureHandle = -1
        batchHslShiftX = 0f
        batchHslShiftY = 0f
        batchHslShiftZ = 0f
        currentFrameFlushCount = 0
        currentFrameQuadCount = 0
        recordedBatches.clear()
        lastFrameWasReplay = false
        isInFrame = true
    }

    fun beginGuiCapture() {
        replayBatches.clear()
        replayFloatCursor = 0
        replayQuadCount = 0
        replayOverflowed = false
        hasGuiReplay = false
        isCapturingGuiReplay = true
    }

    fun endGuiCapture() {
        if (!isCapturingGuiReplay) return
        flushCurrentBatch()
        isCapturingGuiReplay = false
        hasGuiReplay = !replayOverflowed && replayBatches.isNotEmpty()
    }

    fun invalidateGuiReplay() {
        replayBatches.clear()
        replayFloatCursor = 0
        replayQuadCount = 0
        isCapturingGuiReplay = false
        replayOverflowed = false
        hasGuiReplay = false
    }

    fun replayGuiFrame(orthoMatrix: FloatArray): Boolean {
        val data = replayVertexData ?: return false
        if (!hasGuiReplay || replayBatches.isEmpty()) return false
        val shader = batchShader ?: return false
        val buf = vertexBuffer ?: return false
        if (shader.programId == 0 || vaoId == 0 || vboId == 0) return false

        System.arraycopy(orthoMatrix, 0, activeOrtho, 0, minOf(16, orthoMatrix.size))
        var offsetFloats = 0
        for (i in 0 until replayBatches.size) {
            val rec = replayBatches[i]
            val floatCount = rec.quadCount * FLOATS_PER_QUAD
            if (rec.quadCount <= 0 || rec.quadCount > MAX_QUADS || offsetFloats + floatCount > replayFloatCursor) {
                invalidateGuiReplay()
                return false
            }
            drawBatchSlice(
                shader = shader,
                buf = buf,
                sourceData = data,
                sourceOffsetFloats = offsetFloats,
                floatCount = floatCount,
                quadCount = rec.quadCount,
                useTexture = rec.useTexture,
                whiteOverlay = rec.whiteOverlay,
                textureHandle = rec.textureHandle,
                forceNearest = rec.forceNearest,
                hslShiftX = rec.hslShiftX,
                hslShiftY = rec.hslShiftY,
                hslShiftZ = rec.hslShiftZ
            )
            offsetFloats += floatCount
            currentFrameFlushCount++
            currentFrameQuadCount += rec.quadCount
        }
        lastFrameWasReplay = true
        return true
    }

    fun pushSolidQuad(
        x: Float, y: Float, width: Float, height: Float,
        r: Float, g: Float, b: Float, a: Float
    ) {
        pushQuadInternal(
            useTexture = 0,
            whiteOverlay = 0,
            textureHandle = 0,
            forceNearest = false,
            hslShiftX = 0f,
            hslShiftY = 0f,
            hslShiftZ = 0f,
            x = x, y = y, width = width, height = height,
            u1 = 0f, v1 = 0f, u2 = 1f, v2 = 1f,
            r = r, g = g, b = b, a = a
        )
    }

    fun pushTexturedQuad(
        textureHandle: Int,
        x: Float, y: Float, width: Float, height: Float,
        u1: Float, v1: Float, u2: Float, v2: Float,
        r: Float, g: Float, b: Float, a: Float,
        whiteOverlay: Boolean = false,
        forceNearest: Boolean = true,
        hslShiftX: Float = 0f,
        hslShiftY: Float = 0f,
        hslShiftZ: Float = 0f
    ) {
        if (textureHandle == 0) return
        pushQuadInternal(
            useTexture = 1,
            whiteOverlay = if (whiteOverlay) 1 else 0,
            textureHandle = textureHandle,
            forceNearest = forceNearest,
            hslShiftX = hslShiftX,
            hslShiftY = hslShiftY,
            hslShiftZ = hslShiftZ,
            x = x, y = y, width = width, height = height,
            u1 = u1, v1 = v1, u2 = u2, v2 = v2,
            r = r, g = g, b = b, a = a
        )
    }

    private fun pushQuadInternal(
        useTexture: Int,
        whiteOverlay: Int,
        textureHandle: Int,
        forceNearest: Boolean,
        hslShiftX: Float,
        hslShiftY: Float,
        hslShiftZ: Float,
        x: Float, y: Float, width: Float, height: Float,
        u1: Float, v1: Float, u2: Float, v2: Float,
        r: Float, g: Float, b: Float, a: Float
    ) {
        if (!isInFrame || width <= 0f || height <= 0f) return

        val stateChanged = activeQuadCount > 0 && (
            batchUseTexture != useTexture ||
                batchWhiteOverlay != whiteOverlay ||
                batchTextureHandle != textureHandle ||
                (useTexture == 1 && batchForceNearest != forceNearest) ||
                (useTexture == 1 && (
                    batchHslShiftX != hslShiftX ||
                        batchHslShiftY != hslShiftY ||
                        batchHslShiftZ != hslShiftZ
                    ))
            )

        if (stateChanged || activeQuadCount >= MAX_QUADS) {
            flushCurrentBatch()
        }

        batchUseTexture = useTexture
        batchWhiteOverlay = whiteOverlay
        batchTextureHandle = textureHandle
        batchForceNearest = forceNearest
        batchHslShiftX = hslShiftX
        batchHslShiftY = hslShiftY
        batchHslShiftZ = hslShiftZ

        val x2 = x + width
        val y2 = y + height
        var o = activeQuadCount * FLOATS_PER_QUAD

        // Top-Left (v0)
        vertexData[o++] = x;  vertexData[o++] = y;  vertexData[o++] = u1; vertexData[o++] = v1
        vertexData[o++] = r;  vertexData[o++] = g;  vertexData[o++] = b;  vertexData[o++] = a

        // Top-Right (v1)
        vertexData[o++] = x2; vertexData[o++] = y;  vertexData[o++] = u2; vertexData[o++] = v1
        vertexData[o++] = r;  vertexData[o++] = g;  vertexData[o++] = b;  vertexData[o++] = a

        // Bottom-Right (v2)
        vertexData[o++] = x2; vertexData[o++] = y2; vertexData[o++] = u2; vertexData[o++] = v2
        vertexData[o++] = r;  vertexData[o++] = g;  vertexData[o++] = b;  vertexData[o++] = a

        // Bottom-Left (v3)
        vertexData[o++] = x;  vertexData[o++] = y2; vertexData[o++] = u1; vertexData[o++] = v2
        vertexData[o++] = r;  vertexData[o++] = g;  vertexData[o++] = b;  vertexData[o++] = a

        activeQuadCount++
        currentFrameQuadCount++
    }

    private fun flushCurrentBatch() {
        if (activeQuadCount <= 0) return

        val floatCount = activeQuadCount * FLOATS_PER_QUAD
        if (isCapturingGuiReplay && !replayOverflowed) {
            val required = replayFloatCursor + floatCount
            if (required > MAX_REPLAY_QUADS * FLOATS_PER_QUAD) {
                replayOverflowed = true
            } else {
                var target = replayVertexData
                if (target == null || target.size < required) {
                    val grownSize = minOf(
                        MAX_REPLAY_QUADS * FLOATS_PER_QUAD,
                        maxOf(required, (target?.size ?: (MAX_QUADS * FLOATS_PER_QUAD)) * 2)
                    )
                    target = if (target == null) FloatArray(grownSize) else target.copyOf(grownSize)
                    replayVertexData = target
                }
                System.arraycopy(vertexData, 0, target, replayFloatCursor, floatCount)
                val rIdx = replayBatches.size
                val rRec = if (rIdx < replayBatchPool.size) {
                    replayBatchPool[rIdx]
                } else {
                    BatchRecord().also { replayBatchPool.add(it) }
                }
                rRec.set(
                    useTexture = batchUseTexture,
                    whiteOverlay = batchWhiteOverlay,
                    textureHandle = batchTextureHandle,
                    quadCount = activeQuadCount,
                    hslShiftX = batchHslShiftX,
                    hslShiftY = batchHslShiftY,
                    hslShiftZ = batchHslShiftZ,
                    forceNearest = batchForceNearest
                )
                replayBatches.add(rRec)
                replayFloatCursor = required
                replayQuadCount += activeQuadCount
            }
        }

        val shader = batchShader
        val buf = vertexBuffer
        if (shader != null && shader.programId != 0 && vaoId != 0 && vboId != 0 && buf != null) {
            drawBatchSlice(
                shader = shader,
                buf = buf,
                sourceData = vertexData,
                sourceOffsetFloats = 0,
                floatCount = floatCount,
                quadCount = activeQuadCount,
                useTexture = batchUseTexture,
                whiteOverlay = batchWhiteOverlay,
                textureHandle = batchTextureHandle,
                forceNearest = batchForceNearest,
                hslShiftX = batchHslShiftX,
                hslShiftY = batchHslShiftY,
                hslShiftZ = batchHslShiftZ
            )
        }

        val poolIdx = recordedBatches.size
        val rec = if (poolIdx < batchPool.size) {
            batchPool[poolIdx]
        } else {
            BatchRecord().also { batchPool.add(it) }
        }
        rec.set(
            useTexture = batchUseTexture,
            whiteOverlay = batchWhiteOverlay,
            textureHandle = batchTextureHandle,
            quadCount = activeQuadCount,
            hslShiftX = batchHslShiftX,
            hslShiftY = batchHslShiftY,
            hslShiftZ = batchHslShiftZ,
            forceNearest = batchForceNearest
        )
        recordedBatches.add(rec)
        currentFrameFlushCount++
        activeQuadCount = 0
    }

    private fun drawBatchSlice(
        shader: Shader,
        buf: FloatBuffer,
        sourceData: FloatArray,
        sourceOffsetFloats: Int,
        floatCount: Int,
        quadCount: Int,
        useTexture: Int,
        whiteOverlay: Int,
        textureHandle: Int,
        forceNearest: Boolean,
        hslShiftX: Float,
        hslShiftY: Float,
        hslShiftZ: Float
    ) {
        buf.clear()
        buf.put(sourceData, sourceOffsetFloats, floatCount)
        buf.flip()

        shader.bind()
        shader.setUniformMatrix4fv("uOrthoMatrix", activeOrtho)
        shader.setUniform1i("uUseTexture", useTexture)
        shader.setUniform1i("uWhiteOverlay", whiteOverlay)
        shader.setUniform3f("uHslShift", hslShiftX, hslShiftY, hslShiftZ)

        if (useTexture == 1 && textureHandle != 0) {
            graphicsBackend.activeTexture(GlConstants.GL_TEXTURE0)
            graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, textureHandle)
            if (forceNearest) {
                graphicsBackend.setTextureParameteri(
                    GlConstants.GL_TEXTURE_2D,
                    GlConstants.GL_TEXTURE_MIN_FILTER,
                    GlConstants.GL_NEAREST
                )
                graphicsBackend.setTextureParameteri(
                    GlConstants.GL_TEXTURE_2D,
                    GlConstants.GL_TEXTURE_MAG_FILTER,
                    GlConstants.GL_NEAREST
                )
            }
            shader.setUniform1i("uTexture", 0)
        }

        graphicsBackend.bindVertexArray(vaoId)
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, vboId)
        graphicsBackend.uploadBufferSubData(GlConstants.GL_ARRAY_BUFFER, 0, buf)
        graphicsBackend.drawElements(
            GlConstants.GL_TRIANGLES,
            quadCount * INDICES_PER_QUAD,
            GlConstants.GL_UNSIGNED_SHORT,
            0
        )
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, 0)
        graphicsBackend.bindVertexArray(0)
        shader.unbind()
    }

    fun endFrame() {
        if (!isInFrame) return
        flushCurrentBatch()
        lastFrameFlushCount = currentFrameFlushCount
        lastFrameBatchedQuadCount = currentFrameQuadCount
        isInFrame = false
    }

    fun invalidateGlResources() {
        batchShader?.invalidate()
        batchShader = null
        vaoId = 0
        vboId = 0
        eboId = 0
        vertexBuffer = null
        activeQuadCount = 0
        isInFrame = false
        invalidateGuiReplay()
    }

    fun release() {
        batchShader?.release()
        batchShader = null
        if (vaoId != 0) {
            graphicsBackend.deleteVertexArray(vaoId)
            vaoId = 0
        }
        if (vboId != 0) {
            graphicsBackend.deleteBuffer(vboId)
            vboId = 0
        }
        if (eboId != 0) {
            graphicsBackend.deleteBuffer(eboId)
            eboId = 0
        }
        vertexBuffer = null
        activeQuadCount = 0
        isInFrame = false
        invalidateGuiReplay()
        replayVertexData = null
    }

    companion object {
        const val MAX_QUADS = 2048
        const val MAX_REPLAY_QUADS = 16384
        const val FLOATS_PER_VERTEX = 8
        const val VERTEX_STRIDE_BYTES = FLOATS_PER_VERTEX * 4 // 32 bytes
        const val FLOATS_PER_QUAD = FLOATS_PER_VERTEX * 4
        const val INDICES_PER_QUAD = 6

        fun createFragmentShaderSource(): String = """
            #version 310 es
            precision mediump float;

            in vec2 vTexCoord;
            in vec4 vColor;

            uniform sampler2D uTexture;
            uniform int uUseTexture;
            uniform int uWhiteOverlay;
            uniform vec3 uHslShift;

            out vec4 fragColor;

            ${HslColorUtil.GLSL_HSL_FUNCTIONS}

            void main() {
                if (uUseTexture == 1) {
                    vec4 texColor = texture(uTexture, vTexCoord);
                    if (uWhiteOverlay == 1) {
                        fragColor = vec4(vColor.rgb, texColor.a * vColor.a);
                    } else {
                        vec3 shiftedRgb = tessApplyHslShift(texColor.rgb, uHslShift);
                        fragColor = vec4(shiftedRgb, texColor.a) * vColor;
                    }
                } else {
                    fragColor = vColor;
                }
            }
        """.trimIndent()
    }
}
