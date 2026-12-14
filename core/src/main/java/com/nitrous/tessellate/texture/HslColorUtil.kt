package com.nitrous.tessellate.texture

import kotlin.math.abs

/**
 * Shared RGB <-> HSL conversion and shift utilities for tool component tinting.
 *
 * Provides both:
 * - [GLSL_HSL_FUNCTIONS]: GLSL ES 3.00 shader helper functions (`tessApplyHslShift`)
 * - [applyHslShiftColor] / [applyHslShiftRgb]: identical CPU-side math for verification & tests
 */
object HslColorUtil {

    val GLSL_HSL_FUNCTIONS: String = """
        vec3 tessRgbToHsl(vec3 c) {
            float cMax = max(max(c.r, c.g), c.b);
            float cMin = min(min(c.r, c.g), c.b);
            float delta = cMax - cMin;
            float l = 0.5 * (cMax + cMin);
            if (delta <= 0.00001) {
                return vec3(0.0, 0.0, l);
            }
            float s = clamp(delta / max(1.0 - abs(2.0 * l - 1.0), 0.00001), 0.0, 1.0);
            float h;
            if (cMax == c.r) {
                h = mod((c.g - c.b) / delta + (c.g < c.b ? 6.0 : 0.0), 6.0) / 6.0;
            } else if (cMax == c.g) {
                h = ((c.b - c.r) / delta + 2.0) / 6.0;
            } else {
                h = ((c.r - c.g) / delta + 4.0) / 6.0;
            }
            return vec3(h, s, l);
        }

        vec3 tessHslToRgb(vec3 hsl) {
            float h = fract(hsl.x);
            float s = clamp(hsl.y, 0.0, 1.0);
            float l = clamp(hsl.z, 0.0, 1.0);
            float c = (1.0 - abs(2.0 * l - 1.0)) * s;
            float hp = h * 6.0;
            float x = c * (1.0 - abs(mod(hp, 2.0) - 1.0));
            float m = l - 0.5 * c;
            vec3 rgb1;
            if (hp < 1.0) {
                rgb1 = vec3(c, x, 0.0);
            } else if (hp < 2.0) {
                rgb1 = vec3(x, c, 0.0);
            } else if (hp < 3.0) {
                rgb1 = vec3(0.0, c, x);
            } else if (hp < 4.0) {
                rgb1 = vec3(0.0, x, c);
            } else if (hp < 5.0) {
                rgb1 = vec3(x, 0.0, c);
            } else {
                rgb1 = vec3(c, 0.0, x);
            }
            return clamp(rgb1 + vec3(m), 0.0, 1.0);
        }

        vec3 tessApplyHslShift(vec3 rgb, vec3 hslShift) {
            if (abs(hslShift.x) + abs(hslShift.y) + abs(hslShift.z) < 0.001) {
                return rgb;
            }
            vec3 hsl = tessRgbToHsl(rgb);
            hsl.x = fract(hsl.x + hslShift.x / 360.0);
            hsl.y = clamp(hsl.y + hslShift.y / 100.0, 0.0, 1.0);
            hsl.z = clamp(hsl.z + hslShift.z / 100.0, 0.0, 1.0);
            return tessHslToRgb(hsl);
        }
    """.trimIndent()

    fun applyHslShiftColor(
        argb: Int,
        hueShiftDeg: Float,
        satShiftPct: Float,
        lightShiftPct: Float
    ): Int {
        val alpha = (argb ushr 24) and 0xFF
        if (alpha == 0) return argb
        if (abs(hueShiftDeg) + abs(satShiftPct) + abs(lightShiftPct) < 0.001f) {
            return argb
        }
        val out = FloatArray(3)
        applyHslShiftRgb(
            r = ((argb ushr 16) and 0xFF) / 255f,
            g = ((argb ushr 8) and 0xFF) / 255f,
            b = (argb and 0xFF) / 255f,
            hueShiftDeg = hueShiftDeg,
            satShiftPct = satShiftPct,
            lightShiftPct = lightShiftPct,
            outRgb = out
        )
        val rOut = (out[0] * 255f + 0.5f).toInt().coerceIn(0, 255)
        val gOut = (out[1] * 255f + 0.5f).toInt().coerceIn(0, 255)
        val bOut = (out[2] * 255f + 0.5f).toInt().coerceIn(0, 255)
        return (alpha shl 24) or (rOut shl 16) or (gOut shl 8) or bOut
    }

    fun applyHslShiftRgb(
        r: Float,
        g: Float,
        b: Float,
        hueShiftDeg: Float,
        satShiftPct: Float,
        lightShiftPct: Float,
        outRgb: FloatArray
    ) {
        if (abs(hueShiftDeg) + abs(satShiftPct) + abs(lightShiftPct) < 0.001f) {
            outRgb[0] = r
            outRgb[1] = g
            outRgb[2] = b
            return
        }

        val cMax = maxOf(r, maxOf(g, b))
        val cMin = minOf(r, minOf(g, b))
        val delta = cMax - cMin
        var l = 0.5f * (cMax + cMin)
        var s: Float
        var h: Float

        if (delta <= 0.00001f) {
            h = 0f
            s = 0f
        } else {
            val denom = maxOf(1f - abs(2f * l - 1f), 0.00001f)
            s = (delta / denom).coerceIn(0f, 1f)
            h = when (cMax) {
                r -> {
                    val seg = ((g - b) / delta + if (g < b) 6f else 0f) % 6f
                    seg / 6f
                }
                g -> ((b - r) / delta + 2f) / 6f
                else -> ((r - g) / delta + 4f) / 6f
            }
        }

        h = fract(h + hueShiftDeg / 360f)
        s = (s + satShiftPct / 100f).coerceIn(0f, 1f)
        l = (l + lightShiftPct / 100f).coerceIn(0f, 1f)

        val c = (1f - abs(2f * l - 1f)) * s
        val hp = h * 6f
        val x = c * (1f - abs((hp % 2f) - 1f))
        val m = l - 0.5f * c

        val r1: Float
        val g1: Float
        val b1: Float
        when {
            hp < 1f -> { r1 = c; g1 = x; b1 = 0f }
            hp < 2f -> { r1 = x; g1 = c; b1 = 0f }
            hp < 3f -> { r1 = 0f; g1 = c; b1 = x }
            hp < 4f -> { r1 = 0f; g1 = x; b1 = c }
            hp < 5f -> { r1 = x; g1 = 0f; b1 = c }
            else -> { r1 = c; g1 = 0f; b1 = x }
        }

        outRgb[0] = (r1 + m).coerceIn(0f, 1f)
        outRgb[1] = (g1 + m).coerceIn(0f, 1f)
        outRgb[2] = (b1 + m).coerceIn(0f, 1f)
    }

    private fun fract(value: Float): Float {
        val f = value - kotlin.math.floor(value)
        return if (f < 0f) f + 1f else f
    }
}
