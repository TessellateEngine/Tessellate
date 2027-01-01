package com.nitrous.tessellate.graphics

import android.opengl.GLES30
import android.util.Log
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.ShortBuffer

/**
 * OpenGL ES 3.1+ [GraphicsBackend] implementation for Android.
 */
class GlesGraphicsBackend : GraphicsBackend {

    var apiVersion: String = "Unknown"
        private set

    var vendorInfo: String = "Unknown Vendor"
        private set

    var rendererInfo: String = "Unknown Renderer"
        private set

    var majorVersion: Int = 0
        private set

    var minorVersion: Int = 0
        private set

    val isGles31OrHigher: Boolean
        get() = majorVersion > 3 || (majorVersion == 3 && minorVersion >= 1)

    private val intScratch = IntArray(1)

    override fun initialize() {
        val rawVersion = GLES30.glGetString(GLES30.GL_VERSION)
        apiVersion = rawVersion ?: "Unknown"
        val parsed = parseGlesVersion(rawVersion)
        majorVersion = parsed?.first ?: 0
        minorVersion = parsed?.second ?: 0
        vendorInfo = GLES30.glGetString(GLES30.GL_VENDOR) ?: "Android GPU"
        rendererInfo = GLES30.glGetString(GLES30.GL_RENDERER) ?: "Unknown Renderer"

        Log.i(TAG, "Initialized GLES Backend: $apiVersion (parsed=$majorVersion.$minorVersion) | Vendor: $vendorInfo | Renderer: $rendererInfo")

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

    override fun setViewport(x: Int, y: Int, width: Int, height: Int) {
        GLES30.glViewport(x, y, width, height)
    }

    override fun clear(r: Float, g: Float, b: Float, a: Float) {
        GLES30.glClearColor(r, g, b, a)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
    }

    override fun setClearColor(r: Float, g: Float, b: Float, a: Float) {
        GLES30.glClearColor(r, g, b, a)
    }

    override fun createVertexArray(): Int {
        intScratch[0] = 0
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
        intScratch[0] = 0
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
        intScratch[0] = 0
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

    override fun queryExtensions(): String? {
        return try {
            val legacy = GLES30.glGetString(GLES30.GL_EXTENSIONS)
            if (!legacy.isNullOrBlank()) {
                return legacy
            }
            val countArr = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_NUM_EXTENSIONS, countArr, 0)
            val count = countArr[0].coerceIn(0, 4096)
            if (count <= 0) return null
            val sb = StringBuilder(count * 24)
            for (i in 0 until count) {
                val ext = GLES30.glGetStringi(GLES30.GL_EXTENSIONS, i) ?: continue
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(ext)
            }
            sb.toString().takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    override fun compressedTexImage2D(
        target: Int,
        level: Int,
        internalFormat: Int,
        width: Int,
        height: Int,
        border: Int,
        data: Buffer
    ): Boolean {
        // Drain any pre-existing GL error so our check isolates glCompressedTexImage2D.
        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
            // Drain
        }
        GLES30.glCompressedTexImage2D(
            target,
            level,
            internalFormat,
            width,
            height,
            border,
            data.remaining(),
            data
        )
        val err = GLES30.glGetError()
        if (err != GLES30.GL_NO_ERROR) {
            Log.e(TAG, "glCompressedTexImage2D failed (format=0x${Integer.toHexString(internalFormat)}, ${width}x${height}, err=0x${Integer.toHexString(err)})")
            return false
        }
        return true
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

    override fun setDepthMask(enabled: Boolean) {
        GLES30.glDepthMask(enabled)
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

    override fun setClipDistanceEnabled(index: Int, enabled: Boolean) {
        val cap = GlConstants.GL_CLIP_DISTANCE0_EXT + index
        if (enabled) {
            GLES30.glEnable(cap)
        } else {
            GLES30.glDisable(cap)
        }
    }

    override fun setScissorTest(enabled: Boolean) {
        if (enabled) {
            GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
        } else {
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        }
    }

    override fun createFramebuffer(): Int {
        intScratch[0] = 0
        GLES30.glGenFramebuffers(1, intScratch, 0)
        return intScratch[0]
    }

    override fun deleteFramebuffer(handle: Int) {
        if (handle != 0) {
            intScratch[0] = handle
            GLES30.glDeleteFramebuffers(1, intScratch, 0)
        }
    }

    override fun bindFramebuffer(target: Int, handle: Int) {
        GLES30.glBindFramebuffer(target, handle)
    }

    override fun framebufferTexture2D(target: Int, attachment: Int, texTarget: Int, texture: Int, level: Int) {
        GLES30.glFramebufferTexture2D(target, attachment, texTarget, texture, level)
    }

    override fun createRenderbuffer(): Int {
        intScratch[0] = 0
        GLES30.glGenRenderbuffers(1, intScratch, 0)
        return intScratch[0]
    }

    override fun deleteRenderbuffer(handle: Int) {
        if (handle != 0) {
            intScratch[0] = handle
            GLES30.glDeleteRenderbuffers(1, intScratch, 0)
        }
    }

    override fun bindRenderbuffer(target: Int, handle: Int) {
        GLES30.glBindRenderbuffer(target, handle)
    }

    override fun renderbufferStorage(target: Int, internalFormat: Int, width: Int, height: Int) {
        GLES30.glRenderbufferStorage(target, internalFormat, width, height)
    }

    override fun framebufferRenderbuffer(target: Int, attachment: Int, renderbufferTarget: Int, renderbuffer: Int) {
        GLES30.glFramebufferRenderbuffer(target, attachment, renderbufferTarget, renderbuffer)
    }

    override fun checkFramebufferStatus(target: Int): Int {
        return GLES30.glCheckFramebufferStatus(target)
    }

    override fun queryMaxRenderTargetSize(): Int {
        val maxTex = IntArray(1)
        val maxRb = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTex, 0)
        GLES30.glGetIntegerv(GLES30.GL_MAX_RENDERBUFFER_SIZE, maxRb, 0)
        val tex = maxTex[0].takeIf { it > 0 } ?: 4096
        val rb = maxRb[0].takeIf { it > 0 } ?: 4096
        return minOf(tex, rb)
    }

    override fun readPixelsRgba(x: Int, y: Int, width: Int, height: Int, pixels: ByteBuffer) {
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
        GLES30.glReadPixels(x, y, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
    }

    override fun captureGlState(): GlStateSnapshot {
        val singleInt = IntArray(1)
        val quadInt = IntArray(4)
        val clearColor = FloatArray(4)
        val boolScratch = BooleanArray(1)

        GLES30.glGetIntegerv(GLES30.GL_DRAW_FRAMEBUFFER_BINDING, singleInt, 0)
        val drawFbo = singleInt[0]

        GLES30.glGetIntegerv(GLES30.GL_READ_FRAMEBUFFER_BINDING, singleInt, 0)
        val readFbo = singleInt[0]

        GLES30.glGetIntegerv(GLES30.GL_RENDERBUFFER_BINDING, singleInt, 0)
        val rbo = singleInt[0]

        GLES30.glGetIntegerv(GLES30.GL_VIEWPORT, quadInt, 0)
        val vpX = quadInt[0]
        val vpY = quadInt[1]
        val vpW = quadInt[2]
        val vpH = quadInt[3]

        GLES30.glGetIntegerv(GLES30.GL_ACTIVE_TEXTURE, singleInt, 0)
        val activeUnit = singleInt[0]

        GLES30.glGetIntegerv(GLES30.GL_TEXTURE_BINDING_2D, singleInt, 0)
        val boundTexActive = singleInt[0]

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glGetIntegerv(GLES30.GL_TEXTURE_BINDING_2D, singleInt, 0)
        val boundTex0 = singleInt[0]
        GLES30.glActiveTexture(activeUnit)

        val depthTest = GLES30.glIsEnabled(GLES30.GL_DEPTH_TEST)
        GLES30.glGetIntegerv(GLES30.GL_DEPTH_FUNC, singleInt, 0)
        val depthFunc = singleInt[0]

        GLES30.glGetBooleanv(GLES30.GL_DEPTH_WRITEMASK, boolScratch, 0)
        val depthMask = boolScratch[0]

        val blend = GLES30.glIsEnabled(GLES30.GL_BLEND)
        GLES30.glGetIntegerv(GLES30.GL_BLEND_SRC_RGB, singleInt, 0)
        val blendSrcRgb = singleInt[0]
        GLES30.glGetIntegerv(GLES30.GL_BLEND_DST_RGB, singleInt, 0)
        val blendDstRgb = singleInt[0]
        GLES30.glGetIntegerv(GLES30.GL_BLEND_SRC_ALPHA, singleInt, 0)
        val blendSrcAlpha = singleInt[0]
        GLES30.glGetIntegerv(GLES30.GL_BLEND_DST_ALPHA, singleInt, 0)
        val blendDstAlpha = singleInt[0]

        val cullFace = GLES30.glIsEnabled(GLES30.GL_CULL_FACE)
        GLES30.glGetIntegerv(GLES30.GL_CULL_FACE_MODE, singleInt, 0)
        val cullMode = singleInt[0]
        GLES30.glGetIntegerv(GLES30.GL_FRONT_FACE, singleInt, 0)
        val frontFace = singleInt[0]

        val scissor = GLES30.glIsEnabled(GLES30.GL_SCISSOR_TEST)
        GLES30.glGetIntegerv(GLES30.GL_SCISSOR_BOX, quadInt, 0)
        val scX = quadInt[0]
        val scY = quadInt[1]
        val scW = quadInt[2]
        val scH = quadInt[3]

        GLES30.glGetFloatv(GLES30.GL_COLOR_CLEAR_VALUE, clearColor, 0)
        GLES30.glGetIntegerv(GLES30.GL_PACK_ALIGNMENT, singleInt, 0)
        val packAlign = singleInt[0].takeIf { it > 0 } ?: 4

        return GlStateSnapshot(
            drawFramebuffer = drawFbo,
            readFramebuffer = readFbo,
            renderbuffer = rbo,
            viewportX = vpX,
            viewportY = vpY,
            viewportWidth = vpW,
            viewportHeight = vpH,
            activeTextureUnit = activeUnit,
            boundTexture2dOnActiveUnit = boundTexActive,
            boundTexture2dOnUnit0 = boundTex0,
            depthTestEnabled = depthTest,
            depthFunc = depthFunc,
            depthWriteMask = depthMask,
            blendEnabled = blend,
            blendSrcRgb = blendSrcRgb,
            blendDstRgb = blendDstRgb,
            blendSrcAlpha = blendSrcAlpha,
            blendDstAlpha = blendDstAlpha,
            cullFaceEnabled = cullFace,
            cullFaceMode = cullMode,
            frontFace = frontFace,
            scissorTestEnabled = scissor,
            scissorX = scX,
            scissorY = scY,
            scissorWidth = scW,
            scissorHeight = scH,
            clearColorR = clearColor[0],
            clearColorG = clearColor[1],
            clearColorB = clearColor[2],
            clearColorA = clearColor[3],
            packAlignment = packAlign
        )
    }

    override fun restoreGlState(snapshot: GlStateSnapshot) {
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, snapshot.drawFramebuffer)
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, snapshot.readFramebuffer)
        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, snapshot.renderbuffer)
        GLES30.glViewport(snapshot.viewportX, snapshot.viewportY, snapshot.viewportWidth, snapshot.viewportHeight)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, snapshot.boundTexture2dOnUnit0)
        GLES30.glActiveTexture(snapshot.activeTextureUnit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, snapshot.boundTexture2dOnActiveUnit)

        setDepthTest(snapshot.depthTestEnabled)
        GLES30.glDepthFunc(snapshot.depthFunc)
        GLES30.glDepthMask(snapshot.depthWriteMask)

        setBlending(snapshot.blendEnabled)
        GLES30.glBlendFuncSeparate(
            snapshot.blendSrcRgb,
            snapshot.blendDstRgb,
            snapshot.blendSrcAlpha,
            snapshot.blendDstAlpha
        )

        setCullFace(snapshot.cullFaceEnabled)
        GLES30.glCullFace(snapshot.cullFaceMode)
        GLES30.glFrontFace(snapshot.frontFace)

        setScissorTest(snapshot.scissorTestEnabled)
        GLES30.glScissor(snapshot.scissorX, snapshot.scissorY, snapshot.scissorWidth, snapshot.scissorHeight)
        GLES30.glClearColor(snapshot.clearColorR, snapshot.clearColorG, snapshot.clearColorB, snapshot.clearColorA)
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, snapshot.packAlignment)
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
        private val GLES_VERSION_REGEX = Regex("""OpenGL ES(?:-CM)?\s+(\d+)\.(\d+)""", RegexOption.IGNORE_CASE)

        fun parseGlesVersion(versionString: String?): Pair<Int, Int>? {
            if (versionString.isNullOrBlank()) return null
            val match = GLES_VERSION_REGEX.find(versionString) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            return major to minor
        }
    }
}
