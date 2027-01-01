package com.nitrous.tessellate.graphics

/**
 * Standard OpenGL ES 3.0 numeric constants for platform-independent [GraphicsBackend] callers.
 */
object GlConstants {
    const val GL_LINES = 0x0001
    const val GL_TRIANGLES = 0x0004

    const val GL_UNSIGNED_BYTE = 0x1401
    const val GL_UNSIGNED_SHORT = 0x1403
    const val GL_UNSIGNED_INT = 0x1405
    const val GL_FLOAT = 0x1406

    const val GL_RGBA = 0x1908

    const val GL_ARRAY_BUFFER = 0x8892
    const val GL_ELEMENT_ARRAY_BUFFER = 0x8893

    const val GL_STREAM_DRAW = 0x88E0
    const val GL_STATIC_DRAW = 0x88E4
    const val GL_DYNAMIC_DRAW = 0x88E8

    const val GL_TEXTURE_2D = 0x0DE1
    const val GL_TEXTURE0 = 0x84C0
    const val GL_TEXTURE_MAG_FILTER = 0x2800
    const val GL_TEXTURE_MIN_FILTER = 0x2801
    const val GL_TEXTURE_WRAP_S = 0x2802
    const val GL_TEXTURE_WRAP_T = 0x2803
    const val GL_NEAREST = 0x2600
    const val GL_LINEAR = 0x2601
    const val GL_CLAMP_TO_EDGE = 0x812F
    const val GL_REPEAT = 0x2901

    const val GL_LEQUAL = 0x0203
    const val GL_CCW = 0x0901
    const val GL_BACK = 0x0405
    const val GL_SRC_ALPHA = 0x0302
    const val GL_ONE_MINUS_SRC_ALPHA = 0x0303
    const val GL_CLIP_DISTANCE0_EXT = 0x3000
    const val GL_DEPTH_BUFFER_BIT = 0x00000100
    const val GL_COLOR_BUFFER_BIT = 0x00004000

    const val GL_FRAMEBUFFER = 0x8D40
    const val GL_READ_FRAMEBUFFER = 0x8CA8
    const val GL_DRAW_FRAMEBUFFER = 0x8CA9
    const val GL_RENDERBUFFER = 0x8D41
    const val GL_COLOR_ATTACHMENT0 = 0x8CE0
    const val GL_DEPTH_ATTACHMENT = 0x8D00
    const val GL_RGBA8 = 0x8058
    const val GL_DEPTH_COMPONENT16 = 0x81A5
    const val GL_DEPTH_COMPONENT24 = 0x81A6
    const val GL_FRAMEBUFFER_COMPLETE = 0x8CD5
}
