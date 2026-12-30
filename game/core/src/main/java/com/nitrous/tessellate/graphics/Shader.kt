package com.nitrous.tessellate.graphics

/**
 * Encapsulates a shader program routed through [GraphicsBackend].
 */
class Shader(
    private val vertexSource: String,
    private val fragmentSource: String,
    private val backend: GraphicsBackend
) {
    var programId: Int = 0
        private set

    private val uniformLocations = mutableMapOf<String, Int>()

    fun compile(): Boolean {
        release()
        programId = backend.createProgram(vertexSource, fragmentSource)
        uniformLocations.clear()
        return programId != 0
    }

    fun bind() {
        if (programId != 0) {
            backend.useProgram(programId)
        }
    }

    fun unbind() {
        backend.useProgram(0)
    }

    fun getUniformLocation(name: String): Int {
        if (programId == 0) return -1
        return uniformLocations.getOrPut(name) {
            backend.getUniformLocation(programId, name)
        }
    }

    fun setUniform1i(name: String, value: Int) {
        val location = getUniformLocation(name)
        if (location >= 0) {
            backend.setUniform1i(location, value)
        }
    }

    fun setUniform1f(name: String, value: Float) {
        val location = getUniformLocation(name)
        if (location >= 0) {
            backend.setUniform1f(location, value)
        }
    }

    fun setUniform3f(name: String, x: Float, y: Float, z: Float) {
        val location = getUniformLocation(name)
        if (location >= 0) {
            backend.setUniform3f(location, x, y, z)
        }
    }

    fun setUniform4f(name: String, x: Float, y: Float, z: Float, w: Float) {
        val location = getUniformLocation(name)
        if (location >= 0) {
            backend.setUniform4f(location, x, y, z, w)
        }
    }

    fun setUniformMatrix4fv(name: String, matrix: FloatArray) {
        val location = getUniformLocation(name)
        if (location >= 0) {
            backend.setUniformMatrix4(location, matrix)
        }
    }

    fun setUniform4fv(name: String, count: Int, values: FloatArray, offset: Int = 0) {
        val location = getUniformLocation(name)
        if (location >= 0 && count > 0) {
            backend.setUniform4fv(location, count, values, offset)
        }
    }

    fun invalidate() {
        programId = 0
        uniformLocations.clear()
    }

    fun release() {
        if (programId != 0) {
            backend.deleteProgram(programId)
            programId = 0
            uniformLocations.clear()
        }
    }
}
