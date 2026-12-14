package com.nitrous.tessellate.graphics

/**
 * Camera interface providing view and projection transformations.
 */
interface Camera {
    val viewMatrix: FloatArray
    val projectionMatrix: FloatArray
    val viewProjectionMatrix: FloatArray
    var fovDegrees: Float
    var nearPlane: Float
    var farPlane: Float
    var pitch: Float
    var yaw: Float
    var distance: Float

    fun updateProjection(aspectRatio: Float)
    fun updateView()
    fun orbit(deltaPitch: Float, deltaYaw: Float)
    fun zoom(deltaDistance: Float)
    fun reset()
}
