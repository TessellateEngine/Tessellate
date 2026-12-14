package com.nitrous.tessellate.graphics

import android.opengl.GLES30
import android.util.Log
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.ShortBuffer

/**
 * OpenGL ES 3.2 [GraphicsBackend] implementation for Android.
 */
class GlesGraphicsBackend : GraphicsBackend {

    var apiVersion: String = "OpenGL ES 3.2"
        private set

    var vendorInfo: String = "Unknown Vendor"
        private set

    var rendererInfo: String = "Unknown Renderer"
        private set

    private val intScratch = IntArray(1)

    override fun initialize() {
        apiVersion = GLES30.glGetString(GLES30.GL_VERSION) ?: "OpenGL ES 3.2"
        vendorInfo = GLES30.glGetString(GLES30.GL_VENDOR) ?: "Android GPU"
        rendererInfo = GLES30.glGetString(GLES30.GL_RENDERER) ?: "GLES3 Device"

        Log.i(TAG, "Initialized OpenGL ES 3.2 Backend: $apiVersion | Vendor: $vendorInfo | Renderer: $rendererInfo")

        setDepthTest(true)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)

        setCullFace(true)
        GLES30.glFrontFace(GLES30.GL_CCW)
        GLES30.glCullFace(GLES30.GL_BACK)

        setBlending(true)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        GLES30.glClearColor(0.45f, 0.65f, 1.0f, 1.0f)

        checkGlError("Backend initialize")
    }

    fun setViewport(x: Int, y: Int, width: Int, height: Int) {
        GLES30.glViewport(x, y, width, height)
    }

    override fun clear(r: Float, g: Float, b: Float, a: Float) {
        GLES30.glClearColor(r, g, b, a)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
    }

    override fun createVertexArray(): Int {
        GLES30.glGenVertexArrays(1, intScratch, 0)
        return intScratch[0]
    }

    override fun bindVertexArray(handle: Int) {
        GLES30.glBindVertexArray(handle)
    }

    override fun deleteVertexArray(handle: Int) {
        if (handle != 0) {
            intScratch[0] = handle
            GLES30.glDeleteVertexArrays(1, intScratch, 0)
        }
    }

    override fun createBuffer(): Int {
        GLES30.glGenBuffers(1, intScratch, 0)
        return intScratch[0]
    }

    override fun bindBuffer(target: Int, handle: Int) {
        GLES30.glBindBuffer(target, handle)
    }

    override fun allocateBuffer(target: Int, sizeBytes: Int, usage: Int) {
        GLES30.glBufferData(target, sizeBytes, null, usage)
    }

    override fun uploadBuffer(target: Int, data: Buffer, usage: Int) {
        GLES30.glBufferData(target, bufferByteSize(data), data, usage)
    }

    override fun uploadBufferSubData(target: Int, offsetBytes: Int, data: Buffer) {
        GLES30.glBufferSubData(target, offsetBytes, bufferByteSize(data), data)
    }

    private fun bufferByteSize(data: Buffer): Int {
        return when (data) {
            is ByteBuffer -> data.remaining()
            is ShortBuffer -> data.remaining() * 2
            is FloatBuffer -> data.remaining() * 4
            is IntBuffer -> data.remaining() * 4
            else -> data.remaining()
        }
    }

    override fun deleteBuffer(handle: Int) {
        if (handle != 0) {
            intScratch[0] = handle
            GLES30.glDeleteBuffers(1, intScratch, 0)
        }
    }

    override fun enableVertexAttribArray(index: Int) {
        GLES30.glEnableVertexAttribArray(index)
    }

    override fun vertexAttribPointer(
        index: Int,
        size: Int,
        type: Int,
        normalized: Boolean,
        stride: Int,
        offset: Int
    ) {
        GLES30.glVertexAttribPointer(index, size, type, normalized, stride, offset)
    }

    override fun vertexAttribIPointer(index: Int, size: Int, type: Int, stride: Int, offset: Int) {
        GLES30.glVertexAttribIPointer(index, size, type, stride, offset)
    }

    override fun vertexAttribDivisor(index: Int, divisor: Int) {
        GLES30.glVertexAttribDivisor(index, divisor)
    }

    override fun drawArrays(mode: Int, first: Int, count: Int) {
        GLES30.glDrawArrays(mode, first, count)
    }

    override fun drawElements(mode: Int, count: Int, type: Int, offset: Int) {
        GLES30.glDrawElements(mode, count, type, offset)
    }

    override fun drawElementsInstanced(mode: Int, count: Int, type: Int, offset: Int, instanceCount: Int) {
        GLES30.glDrawElementsInstanced(mode, count, type, offset, instanceCount)
    }

    override fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource)
        if (vertexShader == 0) return 0

        val fragmentShader = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
        if (fragmentShader == 0) {
            GLES30.glDeleteShader(vertexShader)
            return 0
        }

        val programId = GLES30.glCreateProgram()
        if (programId == 0) {
            Log.e(TAG, "Failed to create GL program")
            GLES30.glDeleteShader(vertexShader)
            GLES30.glDeleteShader(fragmentShader)
            return 0
        }

        GLES30.glAttachShader(programId, vertexShader)
        GLES30.glAttachShader(programId, fragmentShader)
        GLES30.glLinkProgram(programId)

        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(programId, GLES30.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(programId)
            Log.e(TAG, "Shader program link failed: $log")
            GLES30.glDetachShader(programId, vertexShader)
            GLES30.glDetachShader(programId, fragmentShader)
            GLES30.glDeleteShader(vertexShader)
            GLES30.glDeleteShader(fragmentShader)
            GLES30.glDeleteProgram(programId)
            return 0
        }

        GLES30.glDetachShader(programId, vertexShader)
        GLES30.glDetachShader(programId, fragmentShader)
        GLES30.glDeleteShader(vertexShader)
        GLES30.glDeleteShader(fragmentShader)
        return programId
    }

    override fun deleteProgram(program: Int) {
        if (program != 0) {
            GLES30.glDeleteProgram(program)
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shaderId = GLES30.glCreateShader(type)
        if (shaderId == 0) {
            Log.e(TAG, "Could not create shader of type $type")
            return 0
        }

        GLES30.glShaderSource(shaderId, source)
        GLES30.glCompileShader(shaderId)

        val compileStatus = IntArray(1)
        GLES30.glGetShaderiv(shaderId, GLES30.GL_COMPILE_STATUS, compileStatus, 0)
        if (compileStatus[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shaderId)
            val typeStr = if (type == GLES30.GL_VERTEX_SHADER) "VERTEX" else "FRAGMENT"
            Log.e(TAG, "$typeStr compilation failed:\n$log")
            GLES30.glDeleteShader(shaderId)
            return 0
        }
        return shaderId
    }

    override fun useProgram(program: Int) {
        GLES30.glUseProgram(program)
    }

    override fun getUniformLocation(program: Int, name: String): Int {
        return GLES30.glGetUniformLocation(program, name)
    }

    override fun setUniform1i(location: Int, value: Int) {
        GLES30.glUniform1i(location, value)
    }

    override fun setUniform1f(location: Int, value: Float) {
        GLES30.glUniform1f(location, value)
    }

    override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {
        GLES30.glUniform3f(location, x, y, z)
    }

    override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {
        GLES30.glUniform4f(location, x, y, z, w)
    }

    override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {
        GLES30.glUniform4fv(location, count, values, offset)
    }

    override fun setUniformMatrix4(location: Int, matrix: FloatArray) {
        GLES30.glUniformMatrix4fv(location, 1, false, matrix, 0)
    }

    override fun createTexture(): Int {
        GLES30.glGenTextures(1, intScratch, 0)
        return intScratch[0]
    }

    override fun deleteTexture(handle: Int) {
        if (handle != 0) {
            intScratch[0] = handle
            GLES30.glDeleteTextures(1, intScratch, 0)
        }
    }

    override fun activeTexture(textureUnit: Int) {
        GLES30.glActiveTexture(textureUnit)
    }

    override fun bindTexture(target: Int, handle: Int) {
        GLES30.glBindTexture(target, handle)
    }

    override fun setTextureParameteri(target: Int, pname: Int, param: Int) {
        GLES30.glTexParameteri(target, pname, param)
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
        GLES30.glTexImage2D(target, level, internalFormat, width, height, border, format, type, pixels)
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
        GLES30.glTexSubImage2D(target, level, xOffset, yOffset, width, height, format, type, pixels)
    }

    override fun setDepthTest(enabled: Boolean) {
        if (enabled) {
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        } else {
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        }
    }

    override fun setDepthFunc(func: Int) {
        GLES30.glDepthFunc(func)
    }

    override fun setCullFace(enabled: Boolean) {
        if (enabled) {
            GLES30.glEnable(GLES30.GL_CULL_FACE)
        } else {
            GLES30.glDisable(GLES30.GL_CULL_FACE)
        }
    }

    override fun setFrontFace(mode: Int) {
        GLES30.glFrontFace(mode)
    }

    override fun setCullFaceMode(mode: Int) {
        GLES30.glCullFace(mode)
    }

    override fun setBlending(enabled: Boolean) {
        if (enabled) {
            GLES30.glEnable(GLES30.GL_BLEND)
        } else {
            GLES30.glDisable(GLES30.GL_BLEND)
        }
    }

    fun release() {
        Log.i(TAG, "Releasing OpenGL ES 3 Backend resources")
    }

    fun checkGlError(op: String) {
        val error = GLES30.glGetError()
        if (error != GLES30.GL_NO_ERROR) {
            Log.e(TAG, "GL Error after $op: 0x${Integer.toHexString(error)}")
        }
    }

    companion object {
        private const val TAG = "Tessellate.GLES3"
    }
}
