package com.nitrous.tessellate.scene

import com.nitrous.tessellate.core.ITexturePipeline
import com.nitrous.tessellate.graphics.GlConstants
import com.nitrous.tessellate.graphics.GlesGraphicsBackend
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.graphics.Shader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

enum class CubeFace(val index: Int) {
    TOP(0),
    BOTTOM(1),
    NORTH(2),
    SOUTH(3),
    WEST(4),
    EAST(5)
}

/**
 * 3D Voxel Cube Geometric Primitive.
 * Features 6 distinct faces with verified outward-facing normals and CCW winding.
 * Fully resolves inside-out and negative-shading bugs under GL_BACK culling.
 */
class VoxelMesh(
    private val graphicsBackend: GraphicsBackend = GlesGraphicsBackend()
) {

    private var vaoId: Int = 0
    private var vboId: Int = 0
    private var eboId: Int = 0
    private var instancedVaoId: Int = 0
    private var instanceVboId: Int = 0
    private var instanceVboCapacityFloats: Int = 0

    var isReady: Boolean = false
        private set
    var isInstancedReady: Boolean = false
        private set

    val baseVaoHandle: Int
        get() = vaoId
    val instancedVaoHandle: Int
        get() = instancedVaoId

    // Stride: 3 (Pos) + 3 (Normal) + 2 (UV) = 8 floats = 32 bytes
    private val vertexStrideBytes = 8 * 4

    init {
        initGl()
    }

    fun initGl() {
        release()
        initBuffers()
    }

    private fun initBuffers() {
        val vao = graphicsBackend.createVertexArray()
        val vbo = graphicsBackend.createBuffer()
        val ebo = graphicsBackend.createBuffer()
        if (vao == 0 || vbo == 0 || ebo == 0) {
            android.util.Log.e(TAG, "VoxelMesh base VAO/VBO/EBO creation failed (vao=$vao, vbo=$vbo, ebo=$ebo)")
            if (vao != 0) graphicsBackend.deleteVertexArray(vao)
            if (vbo != 0) graphicsBackend.deleteBuffer(vbo)
            if (ebo != 0) graphicsBackend.deleteBuffer(ebo)
            isReady = false
            isInstancedReady = false
            return
        }
        vaoId = vao
        vboId = vbo
        eboId = ebo

        // 6 faces * 4 vertices = 24 vertices
        // All faces defined with CCW winding when viewed from the outside
        val vertices = floatArrayOf(
            // --- TOP FACE (+Y) --- Normal: (0, 1, 0)
            -0.5f,  0.5f,  0.5f,   0f,  1f,  0f,   0f, 1f, // 0 (BL)
             0.5f,  0.5f,  0.5f,   0f,  1f,  0f,   1f, 1f, // 1 (BR)
             0.5f,  0.5f, -0.5f,   0f,  1f,  0f,   1f, 0f, // 2 (TR)
            -0.5f,  0.5f, -0.5f,   0f,  1f,  0f,   0f, 0f, // 3 (TL)

            // --- BOTTOM FACE (-Y) --- Normal: (0, -1, 0)
            -0.5f, -0.5f, -0.5f,   0f, -1f,  0f,   0f, 1f, // 4 (BL)
             0.5f, -0.5f, -0.5f,   0f, -1f,  0f,   1f, 1f, // 5 (BR)
             0.5f, -0.5f,  0.5f,   0f, -1f,  0f,   1f, 0f, // 6 (TR)
            -0.5f, -0.5f,  0.5f,   0f, -1f,  0f,   0f, 0f, // 7 (TL)

            // --- NORTH FACE (-Z) --- Normal: (0, 0, -1)
             0.5f, -0.5f, -0.5f,   0f,  0f, -1f,   0f, 1f, // 8 (BL)
            -0.5f, -0.5f, -0.5f,   0f,  0f, -1f,   1f, 1f, // 9 (BR)
            -0.5f,  0.5f, -0.5f,   0f,  0f, -1f,   1f, 0f, // 10 (TR)
             0.5f,  0.5f, -0.5f,   0f,  0f, -1f,   0f, 0f, // 11 (TL)

            // --- SOUTH FACE (+Z) --- Normal: (0, 0, 1)
            -0.5f, -0.5f,  0.5f,   0f,  0f,  1f,   0f, 1f, // 12 (BL)
             0.5f, -0.5f,  0.5f,   0f,  0f,  1f,   1f, 1f, // 13 (BR)
             0.5f,  0.5f,  0.5f,   0f,  0f,  1f,   1f, 0f, // 14 (TR)
            -0.5f,  0.5f,  0.5f,   0f,  0f,  1f,   0f, 0f, // 15 (TL)

            // --- WEST FACE (-X) --- Normal: (-1, 0, 0)
            -0.5f, -0.5f, -0.5f,  -1f,  0f,  0f,   0f, 1f, // 16 (BL)
            -0.5f, -0.5f,  0.5f,  -1f,  0f,  0f,   1f, 1f, // 17 (BR)
            -0.5f,  0.5f,  0.5f,  -1f,  0f,  0f,   1f, 0f, // 18 (TR)
            -0.5f,  0.5f, -0.5f,  -1f,  0f,  0f,   0f, 0f, // 19 (TL)

            // --- EAST FACE (+X) --- Normal: (1, 0, 0)
             0.5f, -0.5f,  0.5f,   1f,  0f,  0f,   0f, 1f, // 20 (BL)
             0.5f, -0.5f, -0.5f,   1f,  0f,  0f,   1f, 1f, // 21 (BR)
             0.5f,  0.5f, -0.5f,   1f,  0f,  0f,   1f, 0f, // 22 (TR)
             0.5f,  0.5f,  0.5f,   1f,  0f,  0f,   0f, 0f  // 23 (TL)
        )

        // 6 faces * 6 indices = 36 indices with CCW order: (0, 1, 2) and (0, 2, 3)
        val indices = ShortArray(36)
        for (i in 0 until 6) {
            val baseVertex = (i * 4).toShort()
            val baseIndex = i * 6
            indices[baseIndex + 0] = baseVertex
            indices[baseIndex + 1] = (baseVertex + 1).toShort()
            indices[baseIndex + 2] = (baseVertex + 2).toShort()
            indices[baseIndex + 3] = baseVertex
            indices[baseIndex + 4] = (baseVertex + 2).toShort()
            indices[baseIndex + 5] = (baseVertex + 3).toShort()
        }

        val vertexBuffer: FloatBuffer = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(vertices)
                position(0)
            }

        val indexBuffer: ShortBuffer = ByteBuffer.allocateDirect(indices.size * 2)
            .order(ByteOrder.nativeOrder())
            .asShortBuffer()
            .apply {
                put(indices)
                position(0)
            }

        graphicsBackend.bindVertexArray(vaoId)

        // Upload vertex buffer
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, vboId)
        graphicsBackend.uploadBuffer(GlConstants.GL_ARRAY_BUFFER, vertexBuffer, GlConstants.GL_STATIC_DRAW)

        // Upload index buffer
        graphicsBackend.bindBuffer(GlConstants.GL_ELEMENT_ARRAY_BUFFER, eboId)
        graphicsBackend.uploadBuffer(GlConstants.GL_ELEMENT_ARRAY_BUFFER, indexBuffer, GlConstants.GL_STATIC_DRAW)

        // Attribute 0: Position (vec3)
        graphicsBackend.enableVertexAttribArray(0)
        graphicsBackend.vertexAttribPointer(0, 3, GlConstants.GL_FLOAT, false, vertexStrideBytes, 0)

        // Attribute 1: Normal (vec3)
        graphicsBackend.enableVertexAttribArray(1)
        graphicsBackend.vertexAttribPointer(1, 3, GlConstants.GL_FLOAT, false, vertexStrideBytes, 3 * 4)

        // Attribute 2: TexCoord (vec2)
        graphicsBackend.enableVertexAttribArray(2)
        graphicsBackend.vertexAttribPointer(2, 2, GlConstants.GL_FLOAT, false, vertexStrideBytes, 6 * 4)

        // Unbind VAO
        graphicsBackend.bindVertexArray(0)
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, 0)
        isReady = true

        initInstancedVao()
    }

    private fun initInstancedVao() {
        val vao = graphicsBackend.createVertexArray()
        val vbo = graphicsBackend.createBuffer()
        if (vao == 0 || vbo == 0 || vboId == 0 || eboId == 0) {
            android.util.Log.e(TAG, "VoxelMesh instanced VAO/VBO creation failed (vao=$vao, vbo=$vbo)")
            if (vao != 0) graphicsBackend.deleteVertexArray(vao)
            if (vbo != 0) graphicsBackend.deleteBuffer(vbo)
            isInstancedReady = false
            return
        }
        instancedVaoId = vao
        instanceVboId = vbo

        graphicsBackend.bindVertexArray(instancedVaoId)

        // Bind shared base cube vertices & indices (attributes 0, 1, 2)
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, vboId)
        graphicsBackend.bindBuffer(GlConstants.GL_ELEMENT_ARRAY_BUFFER, eboId)
        graphicsBackend.enableVertexAttribArray(0)
        graphicsBackend.vertexAttribPointer(0, 3, GlConstants.GL_FLOAT, false, vertexStrideBytes, 0)
        graphicsBackend.enableVertexAttribArray(1)
        graphicsBackend.vertexAttribPointer(1, 3, GlConstants.GL_FLOAT, false, vertexStrideBytes, 3 * 4)
        graphicsBackend.enableVertexAttribArray(2)
        graphicsBackend.vertexAttribPointer(2, 2, GlConstants.GL_FLOAT, false, vertexStrideBytes, 6 * 4)

        // Bind per-instance attribute buffer:
        // loc 3: vec4 (cx, cy, cz, rotYawRad)
        // loc 4: vec4 (scale, lightMul, 0, 0)
        // loc 5: vec4 (uMin, vMin, uMax, vMax)
        val instanceStrideBytes = FLOATS_PER_INSTANCE * 4
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, instanceVboId)
        instanceVboCapacityFloats = 256 * FLOATS_PER_INSTANCE
        graphicsBackend.allocateBuffer(
            GlConstants.GL_ARRAY_BUFFER,
            instanceVboCapacityFloats * 4,
            GlConstants.GL_STREAM_DRAW
        )
        graphicsBackend.enableVertexAttribArray(3)
        graphicsBackend.vertexAttribPointer(3, 4, GlConstants.GL_FLOAT, false, instanceStrideBytes, 0)
        graphicsBackend.vertexAttribDivisor(3, 1)

        graphicsBackend.enableVertexAttribArray(4)
        graphicsBackend.vertexAttribPointer(4, 4, GlConstants.GL_FLOAT, false, instanceStrideBytes, 4 * 4)
        graphicsBackend.vertexAttribDivisor(4, 1)

        graphicsBackend.enableVertexAttribArray(5)
        graphicsBackend.vertexAttribPointer(5, 4, GlConstants.GL_FLOAT, false, instanceStrideBytes, 8 * 4)
        graphicsBackend.vertexAttribDivisor(5, 1)

        graphicsBackend.bindVertexArray(0)
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, 0)
        isInstancedReady = true
    }

    /**
     * Draws [instanceCount] cubes in a single instanced draw call.
     */
    fun drawInstanced(instanceData: FloatBuffer, instanceCount: Int) {
        if (!isInstancedReady || instanceCount <= 0 || instancedVaoId == 0 || instanceVboId == 0) return
        val neededFloats = instanceCount * FLOATS_PER_INSTANCE

        graphicsBackend.bindVertexArray(instancedVaoId)
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, instanceVboId)
        if (neededFloats > instanceVboCapacityFloats) {
            instanceVboCapacityFloats = maxOf(neededFloats, maxOf(256 * FLOATS_PER_INSTANCE, instanceVboCapacityFloats * 2))
            graphicsBackend.allocateBuffer(
                GlConstants.GL_ARRAY_BUFFER,
                instanceVboCapacityFloats * 4,
                GlConstants.GL_STREAM_DRAW
            )
        }
        graphicsBackend.uploadBufferSubData(GlConstants.GL_ARRAY_BUFFER, 0, instanceData)
        graphicsBackend.drawElementsInstanced(
            GlConstants.GL_TRIANGLES,
            36,
            GlConstants.GL_UNSIGNED_SHORT,
            0,
            instanceCount
        )
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, 0)
        graphicsBackend.bindVertexArray(0)
    }

    /**
     * Draws a single face with a specified texture.
     */
    fun drawFace(face: CubeFace, textureHandle: Int, shader: Shader) {
        if (!isReady || vaoId == 0) return
        graphicsBackend.activeTexture(GlConstants.GL_TEXTURE0)
        graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, textureHandle)
        shader.setUniform1i("uTexture", 0)

        graphicsBackend.bindVertexArray(vaoId)
        val offsetBytes = face.index * 6 * 2
        graphicsBackend.drawElements(GlConstants.GL_TRIANGLES, 6, GlConstants.GL_UNSIGNED_SHORT, offsetBytes)
        graphicsBackend.bindVertexArray(0)
    }

    /**
     * Draws a voxel block with custom textures for top, sides, and bottom.
     */
    fun drawVoxelBlock(
        pipeline: ITexturePipeline,
        shader: Shader,
        topTextureId: String,
        sideTextureId: String,
        bottomTextureId: String
    ) {
        val topHandle = pipeline.getTextureHandle(topTextureId)
        val sideHandle = pipeline.getTextureHandle(sideTextureId)
        val bottomHandle = pipeline.getTextureHandle(bottomTextureId)

        drawFace(CubeFace.TOP, topHandle, shader)
        drawFace(CubeFace.BOTTOM, bottomHandle, shader)
        drawFace(CubeFace.NORTH, sideHandle, shader)
        drawFace(CubeFace.SOUTH, sideHandle, shader)
        drawFace(CubeFace.WEST, sideHandle, shader)
        drawFace(CubeFace.EAST, sideHandle, shader)
    }

    /**
     * Draws a uniform cube where all 6 faces share the same texture.
     */
    fun drawUniformBlock(
        pipeline: ITexturePipeline,
        shader: Shader,
        textureId: String,
        bindTexture: Boolean = true
    ) {
        if (!isReady || vaoId == 0) return
        if (bindTexture) {
            val handle = pipeline.getTextureHandle(textureId)
            graphicsBackend.activeTexture(GlConstants.GL_TEXTURE0)
            graphicsBackend.bindTexture(GlConstants.GL_TEXTURE_2D, handle)
            shader.setUniform1i("uTexture", 0)
        }

        graphicsBackend.bindVertexArray(vaoId)
        graphicsBackend.drawElements(GlConstants.GL_TRIANGLES, 36, GlConstants.GL_UNSIGNED_SHORT, 0)
        graphicsBackend.bindVertexArray(0)
    }

    fun invalidateGlResources() {
        vaoId = 0
        instancedVaoId = 0
        vboId = 0
        eboId = 0
        instanceVboId = 0
        instanceVboCapacityFloats = 0
        isReady = false
        isInstancedReady = false
    }

    fun release() {
        if (vaoId != 0) {
            graphicsBackend.deleteVertexArray(vaoId)
            vaoId = 0
        }
        if (instancedVaoId != 0) {
            graphicsBackend.deleteVertexArray(instancedVaoId)
            instancedVaoId = 0
        }
        if (vboId != 0) {
            graphicsBackend.deleteBuffer(vboId)
            vboId = 0
        }
        if (eboId != 0) {
            graphicsBackend.deleteBuffer(eboId)
            eboId = 0
        }
        if (instanceVboId != 0) {
            graphicsBackend.deleteBuffer(instanceVboId)
            instanceVboId = 0
        }
        instanceVboCapacityFloats = 0
        isReady = false
        isInstancedReady = false
    }

    companion object {
        private const val TAG = "Tessellate.VoxelMesh"
        const val FLOATS_PER_INSTANCE = 12
    }
}
