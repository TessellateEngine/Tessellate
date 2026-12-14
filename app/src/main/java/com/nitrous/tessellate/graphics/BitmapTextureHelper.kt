package com.nitrous.tessellate.graphics

import android.graphics.Bitmap
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Extracts Android [Bitmap] RGBA pixel bytes into a direct [ByteBuffer] so GPU uploads can be
 * routed cleanly through [GraphicsBackend.uploadTexture2D] / [GraphicsBackend.uploadTextureSubImage2D].
 */
internal object BitmapTextureHelper {
    fun copyRgbaToDirectBuffer(bitmap: Bitmap, reuseBuffer: ByteBuffer? = null): ByteBuffer {
        val argbBitmap = if (bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        val neededBytes = argbBitmap.byteCount
        val buffer = if (reuseBuffer != null && reuseBuffer.capacity() >= neededBytes) {
            reuseBuffer
        } else {
            ByteBuffer.allocateDirect(neededBytes).order(ByteOrder.nativeOrder())
        }
        buffer.clear()
        buffer.limit(neededBytes)
        argbBitmap.copyPixelsToBuffer(buffer)
        buffer.flip()
        if (argbBitmap !== bitmap) {
            argbBitmap.recycle()
        }
        return buffer
    }

    fun uploadBitmap2D(
        backend: GraphicsBackend,
        bitmap: Bitmap,
        reuseBuffer: ByteBuffer? = null
    ): ByteBuffer {
        val pixels = copyRgbaToDirectBuffer(bitmap, reuseBuffer)
        backend.uploadTexture2D(
            target = GlConstants.GL_TEXTURE_2D,
            level = 0,
            internalFormat = GlConstants.GL_RGBA,
            width = bitmap.width,
            height = bitmap.height,
            border = 0,
            format = GlConstants.GL_RGBA,
            type = GlConstants.GL_UNSIGNED_BYTE,
            pixels = pixels
        )
        return pixels
    }

    fun uploadBitmapSubImage2D(
        backend: GraphicsBackend,
        bitmap: Bitmap,
        xOffset: Int = 0,
        yOffset: Int = 0,
        reuseBuffer: ByteBuffer? = null
    ): ByteBuffer {
        val pixels = copyRgbaToDirectBuffer(bitmap, reuseBuffer)
        backend.uploadTextureSubImage2D(
            target = GlConstants.GL_TEXTURE_2D,
            level = 0,
            xOffset = xOffset,
            yOffset = yOffset,
            width = bitmap.width,
            height = bitmap.height,
            format = GlConstants.GL_RGBA,
            type = GlConstants.GL_UNSIGNED_BYTE,
            pixels = pixels
        )
        return pixels
    }
}
