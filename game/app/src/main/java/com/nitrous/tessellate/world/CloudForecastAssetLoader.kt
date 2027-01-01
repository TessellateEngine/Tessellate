package com.nitrous.tessellate.world

import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.util.Log

/**
 * Loads `assets/textures/world_sky_cloudforecast.png` (512×512, 1 texel = 16×16 world blocks)
 * into a [CloudMapTexture]. Falls back gracefully if absent or unreadable in test environments.
 */
object CloudForecastAssetLoader {
    private const val TAG = "Tessellate.Clouds"

    fun loadInto(assets: AssetManager, target: CloudMapTexture): Boolean {
        return try {
            assets.open(CloudMapTexture.CLOUD_FORECAST_ASSET_PATH).use { stream ->
                val bmp = BitmapFactory.decodeStream(stream) ?: return false
                try {
                    val w = bmp.width
                    val h = bmp.height
                    if (w <= 0 || h <= 0) return false
                    val outSize = target.size
                    val texels = ByteArray(outSize * outSize)
                    val rowPixels = IntArray(outSize)
                    for (z in 0 until outSize) {
                        val srcY = (z * h) / outSize
                        if (w == outSize) {
                            bmp.getPixels(rowPixels, 0, outSize, 0, srcY, outSize, 1)
                        } else {
                            for (x in 0 until outSize) {
                                rowPixels[x] = bmp.getPixel((x * w) / outSize, srcY)
                            }
                        }
                        val rowOffset = z * outSize
                        for (x in 0 until outSize) {
                            val argb = rowPixels[x]
                            val alpha = (argb ushr 24) and 0xFF
                            val luma = ((argb shr 16) and 0xFF)
                            val density = if (alpha < 16) 0 else luma
                            texels[rowOffset + x] = density.toByte()
                        }
                    }
                    target.loadFromForecastTexels(texels, rebuildBlobs = true)
                    true
                } finally {
                    bmp.recycle()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to load ${CloudMapTexture.CLOUD_FORECAST_ASSET_PATH}: ${t.message}")
            false
        }
    }
}
