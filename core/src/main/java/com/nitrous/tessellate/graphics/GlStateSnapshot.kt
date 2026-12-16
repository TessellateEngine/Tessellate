package com.nitrous.tessellate.graphics

/**
 * Immutable snapshot of OpenGL ES pipeline state saved prior to off-screen rendering passes
 * (such as 6-face panorama capture) and restored unconditionally on completion, failure, or cancellation.
 */
data class GlStateSnapshot(
    val drawFramebuffer: Int,
    val readFramebuffer: Int,
    val renderbuffer: Int,
    val viewportX: Int,
    val viewportY: Int,
    val viewportWidth: Int,
    val viewportHeight: Int,
    val activeTextureUnit: Int,
    val boundTexture2dOnActiveUnit: Int,
    val boundTexture2dOnUnit0: Int,
    val depthTestEnabled: Boolean,
    val depthFunc: Int,
    val depthWriteMask: Boolean,
    val blendEnabled: Boolean,
    val blendSrcRgb: Int,
    val blendDstRgb: Int,
    val blendSrcAlpha: Int,
    val blendDstAlpha: Int,
    val cullFaceEnabled: Boolean,
    val cullFaceMode: Int,
    val frontFace: Int,
    val scissorTestEnabled: Boolean,
    val scissorX: Int,
    val scissorY: Int,
    val scissorWidth: Int,
    val scissorHeight: Int,
    val clearColorR: Float,
    val clearColorG: Float,
    val clearColorB: Float,
    val clearColorA: Float,
    val packAlignment: Int
)
