package com.nitrous.tessellate.desktop.graphics

import com.nitrous.tessellate.graphics.GraphicsBackend
import java.nio.Buffer

/**
 * Desktop JVM stub for [GraphicsBackend] (TDD-029 Phase 3).
 * Verifies platform-independent compilation of `:core` rendering contracts on Desktop.
 */
class DesktopGraphicsBackend : GraphicsBackend {
    override fun initialize() {
        throw NotImplementedError("DesktopGraphicsBackend.initialize is not implemented")
    }

    override fun clear(r: Float, g: Float, b: Float, a: Float) {
        throw NotImplementedError("DesktopGraphicsBackend.clear is not implemented")
    }

    override fun createVertexArray(): Int {
        throw NotImplementedError("DesktopGraphicsBackend.createVertexArray is not implemented")
    }

    override fun bindVertexArray(handle: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.bindVertexArray is not implemented")
    }

    override fun deleteVertexArray(handle: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.deleteVertexArray is not implemented")
    }

    override fun createBuffer(): Int {
        throw NotImplementedError("DesktopGraphicsBackend.createBuffer is not implemented")
    }

    override fun bindBuffer(target: Int, handle: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.bindBuffer is not implemented")
    }

    override fun allocateBuffer(target: Int, sizeBytes: Int, usage: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.allocateBuffer is not implemented")
    }

    override fun uploadBuffer(target: Int, data: Buffer, usage: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.uploadBuffer is not implemented")
    }

    override fun uploadBufferSubData(target: Int, offsetBytes: Int, data: Buffer) {
        throw NotImplementedError("DesktopGraphicsBackend.uploadBufferSubData is not implemented")
    }

    override fun deleteBuffer(handle: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.deleteBuffer is not implemented")
    }

    override fun enableVertexAttribArray(index: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.enableVertexAttribArray is not implemented")
    }

    override fun vertexAttribPointer(
        index: Int,
        size: Int,
        type: Int,
        normalized: Boolean,
        stride: Int,
        offset: Int
    ) {
        throw NotImplementedError("DesktopGraphicsBackend.vertexAttribPointer is not implemented")
    }

    override fun vertexAttribIPointer(index: Int, size: Int, type: Int, stride: Int, offset: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.vertexAttribIPointer is not implemented")
    }

    override fun vertexAttribDivisor(index: Int, divisor: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.vertexAttribDivisor is not implemented")
    }

    override fun drawArrays(mode: Int, first: Int, count: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.drawArrays is not implemented")
    }

    override fun drawElements(mode: Int, count: Int, type: Int, offset: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.drawElements is not implemented")
    }

    override fun drawElementsInstanced(mode: Int, count: Int, type: Int, offset: Int, instanceCount: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.drawElementsInstanced is not implemented")
    }

    override fun createProgram(vertexSource: String, fragmentSource: String): Int {
        throw NotImplementedError("DesktopGraphicsBackend.createProgram is not implemented")
    }

    override fun deleteProgram(program: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.deleteProgram is not implemented")
    }

    override fun useProgram(program: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.useProgram is not implemented")
    }

    override fun getUniformLocation(program: Int, name: String): Int {
        throw NotImplementedError("DesktopGraphicsBackend.getUniformLocation is not implemented")
    }

    override fun setUniform1i(location: Int, value: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.setUniform1i is not implemented")
    }

    override fun setUniform1f(location: Int, value: Float) {
        throw NotImplementedError("DesktopGraphicsBackend.setUniform1f is not implemented")
    }

    override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {
        throw NotImplementedError("DesktopGraphicsBackend.setUniform3f is not implemented")
    }

    override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {
        throw NotImplementedError("DesktopGraphicsBackend.setUniform4f is not implemented")
    }

    override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.setUniform4fv is not implemented")
    }

    override fun setUniformMatrix4(location: Int, matrix: FloatArray) {
        throw NotImplementedError("DesktopGraphicsBackend.setUniformMatrix4 is not implemented")
    }

    override fun createTexture(): Int {
        throw NotImplementedError("DesktopGraphicsBackend.createTexture is not implemented")
    }

    override fun deleteTexture(handle: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.deleteTexture is not implemented")
    }

    override fun activeTexture(textureUnit: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.activeTexture is not implemented")
    }

    override fun bindTexture(target: Int, handle: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.bindTexture is not implemented")
    }

    override fun setTextureParameteri(target: Int, pname: Int, param: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.setTextureParameteri is not implemented")
    }

    override fun uploadTexture2D(
        target: Int,
        level: Int,
        internalFormat: Int,
        width: Int,
        height: Int,
        border: Int,
        format: Int,
        type: Int,
        pixels: Buffer?
    ) {
        throw NotImplementedError("DesktopGraphicsBackend.uploadTexture2D is not implemented")
    }

    override fun uploadTextureSubImage2D(
        target: Int,
        level: Int,
        xOffset: Int,
        yOffset: Int,
        width: Int,
        height: Int,
        format: Int,
        type: Int,
        pixels: Buffer
    ) {
        throw NotImplementedError("DesktopGraphicsBackend.uploadTextureSubImage2D is not implemented")
    }

    override fun setDepthTest(enabled: Boolean) {
        throw NotImplementedError("DesktopGraphicsBackend.setDepthTest is not implemented")
    }

    override fun setDepthFunc(func: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.setDepthFunc is not implemented")
    }

    override fun setCullFace(enabled: Boolean) {
        throw NotImplementedError("DesktopGraphicsBackend.setCullFace is not implemented")
    }

    override fun setFrontFace(mode: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.setFrontFace is not implemented")
    }

    override fun setCullFaceMode(mode: Int) {
        throw NotImplementedError("DesktopGraphicsBackend.setCullFaceMode is not implemented")
    }

    override fun setBlending(enabled: Boolean) {
        throw NotImplementedError("DesktopGraphicsBackend.setBlending is not implemented")
    }
}
