package com.nitrous.tessellate.graphics

import java.nio.Buffer
import java.nio.ByteBuffer

/**
 * Platform-independent rendering backend contract for Tessellate.
 */
interface GraphicsBackend {
    fun initialize()
    fun clear(r: Float, g: Float, b: Float, a: Float)

    // Buffers & Meshes
    fun createVertexArray(): Int
    fun bindVertexArray(handle: Int)
    fun deleteVertexArray(handle: Int)
    fun createBuffer(): Int
    fun bindBuffer(target: Int, handle: Int)
    fun allocateBuffer(target: Int, sizeBytes: Int, usage: Int)
    fun uploadBuffer(target: Int, data: Buffer, usage: Int)
    fun uploadBufferSubData(target: Int, offsetBytes: Int, data: Buffer)
    fun deleteBuffer(handle: Int)
    fun enableVertexAttribArray(index: Int)
    fun vertexAttribPointer(index: Int, size: Int, type: Int, normalized: Boolean, stride: Int, offset: Int)
    fun vertexAttribIPointer(index: Int, size: Int, type: Int, stride: Int, offset: Int)
    fun vertexAttribDivisor(index: Int, divisor: Int)
    fun drawArrays(mode: Int, first: Int, count: Int)
    fun drawElements(mode: Int, count: Int, type: Int, offset: Int)
    fun drawElementsInstanced(mode: Int, count: Int, type: Int, offset: Int, instanceCount: Int)

    // Shaders
    fun createProgram(vertexSource: String, fragmentSource: String): Int
    fun deleteProgram(program: Int)
    fun useProgram(program: Int)
    fun getUniformLocation(program: Int, name: String): Int
    fun setUniform1i(location: Int, value: Int)
    fun setUniform1f(location: Int, value: Float)
    fun setUniform3f(location: Int, x: Float, y: Float, z: Float)
    fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float)
    fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int = 0)
    fun setUniformMatrix4(location: Int, matrix: FloatArray)

    // Textures & State
    fun createTexture(): Int
    fun deleteTexture(handle: Int)
    fun activeTexture(textureUnit: Int)
    fun bindTexture(target: Int, handle: Int)
    fun setTextureParameteri(target: Int, pname: Int, param: Int)
    fun uploadTexture2D(
        target: Int,
        level: Int,
        internalFormat: Int,
        width: Int,
        height: Int,
        border: Int,
        format: Int,
        type: Int,
        pixels: Buffer?
    )
    fun uploadTextureSubImage2D(
        target: Int,
        level: Int,
        xOffset: Int,
        yOffset: Int,
        width: Int,
        height: Int,
        format: Int,
        type: Int,
        pixels: Buffer
    )
    fun queryExtensions(): String? = null
    fun compressedTexImage2D(
        target: Int,
        level: Int,
        internalFormat: Int,
        width: Int,
        height: Int,
        border: Int,
        data: Buffer
    ): Boolean = false
    fun setDepthTest(enabled: Boolean)
    fun setDepthFunc(func: Int)
    fun setDepthMask(enabled: Boolean) {}
    fun setCullFace(enabled: Boolean)
    fun setFrontFace(mode: Int)
    fun setCullFaceMode(mode: Int)
    fun setBlending(enabled: Boolean)
    fun setClipDistanceEnabled(index: Int = 0, enabled: Boolean) {}
    fun setScissorTest(enabled: Boolean) {}
    fun setClearColor(r: Float, g: Float, b: Float, a: Float) {}
    fun setViewport(x: Int, y: Int, width: Int, height: Int) {}

    // Framebuffers & Readback
    fun createFramebuffer(): Int = 0
    fun deleteFramebuffer(handle: Int) {}
    fun bindFramebuffer(target: Int, handle: Int) {}
    fun framebufferTexture2D(target: Int, attachment: Int, texTarget: Int, texture: Int, level: Int) {}
    fun createRenderbuffer(): Int = 0
    fun deleteRenderbuffer(handle: Int) {}
    fun bindRenderbuffer(target: Int, handle: Int) {}
    fun renderbufferStorage(target: Int, internalFormat: Int, width: Int, height: Int) {}
    fun framebufferRenderbuffer(target: Int, attachment: Int, renderbufferTarget: Int, renderbuffer: Int) {}
    fun checkFramebufferStatus(target: Int): Int = GlConstants.GL_FRAMEBUFFER_COMPLETE
    fun queryMaxRenderTargetSize(): Int = 4096
    fun readPixelsRgba(x: Int, y: Int, width: Int, height: Int, pixels: ByteBuffer) {}
    fun captureGlState(): GlStateSnapshot? = null
    fun restoreGlState(snapshot: GlStateSnapshot) {}
}
