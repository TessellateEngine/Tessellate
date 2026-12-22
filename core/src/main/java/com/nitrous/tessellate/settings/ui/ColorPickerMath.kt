package com.nitrous.tessellate.settings.ui

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Full-float internal RGBA color (channels in `[0f, 1f]`).
 * Display/hex conversion uses round-to-nearest 8-bit quantization (no truncation).
 */
data class RgbaColor(
    val r: Float,
    val g: Float,
    val b: Float,
    val a: Float = 1f
) {
    fun clamped(): RgbaColor = RgbaColor(
        r = r.coerceIn(0f, 1f),
        g = g.coerceIn(0f, 1f),
        b = b.coerceIn(0f, 1f),
        a = a.coerceIn(0f, 1f)
    )

    fun r8(): Int = (r.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
    fun g8(): Int = (g.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
    fun b8(): Int = (b.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
    fun a8(): Int = (a.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)

    fun toArgbInt(): Int = (a8() shl 24) or (r8() shl 16) or (g8() shl 8) or b8()

    fun toHexString(includeAlpha: Boolean = false): String = if (includeAlpha) {
        String.format("#%02X%02X%02X%02X", a8(), r8(), g8(), b8())
    } else {
        String.format("#%02X%02X%02X", r8(), g8(), b8())
    }

    companion object {
        fun fromArgbInt(argb: Int): RgbaColor = RgbaColor(
            a = ((argb ushr 24) and 0xFF) / 255f,
            r = ((argb ushr 16) and 0xFF) / 255f,
            g = ((argb ushr 8) and 0xFF) / 255f,
            b = (argb and 0xFF) / 255f
        )

        fun fromHex(raw: String?, hasAlpha: Boolean = false): RgbaColor? {
            if (raw.isNullOrBlank()) return null
            val clean = raw.trim().removePrefix("#")
            return try {
                when (clean.length) {
                    6 -> {
                        val rgb = clean.toLong(16)
                        RgbaColor(
                            r = ((rgb shr 16) and 0xFF) / 255f,
                            g = ((rgb shr 8) and 0xFF) / 255f,
                            b = (rgb and 0xFF) / 255f,
                            a = 1f
                        )
                    }
                    8 -> {
                        if (!hasAlpha) return null
                        val argb = clean.toLong(16)
                        RgbaColor(
                            a = ((argb shr 24) and 0xFF) / 255f,
                            r = ((argb shr 16) and 0xFF) / 255f,
                            g = ((argb shr 8) and 0xFF) / 255f,
                            b = (argb and 0xFF) / 255f
                        )
                    }
                    else -> null
                }
            } catch (_: NumberFormatException) {
                null
            }
        }
    }
}

/**
 * Full-float internal HSV color with optional alpha (`h` in `[0f, 360f)`, `s`/`v`/`a` in `[0f, 1f]`).
 */
data class HsvColor(
    val h: Float,
    val s: Float,
    val v: Float,
    val a: Float = 1f
) {
    fun normalized(): HsvColor {
        val wrappedH = ((h % 360f) + 360f) % 360f
        return HsvColor(
            h = wrappedH,
            s = s.coerceIn(0f, 1f),
            v = v.coerceIn(0f, 1f),
            a = a.coerceIn(0f, 1f)
        )
    }
}

/**
 * Stop on a gradient variance picker (TDD-034.5.1 §7.2).
 * Interpolation space: **sRGB linear blend** to match UI rendering.
 */
data class GradientStop(
    val color: RgbaColor,
    val position: Float
)

data class GradientVarianceState(
    val minStop: GradientStop,
    val maxStop: GradientStop,
    val interpolationSpace: String = "sRGB"
) {
    /** Enforces min.position <= max.position (stop-at-other-stop policy) and `[0f, 1f]` bounds. */
    fun withMinPosition(newPos: Float): GradientVarianceState {
        val clamped = newPos.coerceIn(0f, maxStop.position.coerceIn(0f, 1f))
        return copy(minStop = minStop.copy(position = clamped))
    }

    fun withMaxPosition(newPos: Float): GradientVarianceState {
        val clamped = newPos.coerceIn(minStop.position.coerceIn(0f, 1f), 1f)
        return copy(maxStop = maxStop.copy(position = clamped))
    }

    /** Samples the linear sRGB gradient at position [t] in `[0f, 1f]`. */
    fun sampleSrgb(t: Float): RgbaColor {
        val clampedT = t.coerceIn(0f, 1f)
        val lo = minStop.position.coerceIn(0f, 1f)
        val hi = maxStop.position.coerceIn(lo, 1f)
        if (clampedT <= lo) return minStop.color.clamped()
        if (clampedT >= hi) return maxStop.color.clamped()
        val span = (hi - lo).coerceAtLeast(1e-6f)
        val u = (clampedT - lo) / span
        return RgbaColor(
            r = minStop.color.r + (maxStop.color.r - minStop.color.r) * u,
            g = minStop.color.g + (maxStop.color.g - minStop.color.g) * u,
            b = minStop.color.b + (maxStop.color.b - minStop.color.b) * u,
            a = minStop.color.a + (maxStop.color.a - minStop.color.a) * u
        ).clamped()
    }
}

/**
 * Documented HSV shape coordinate mappings and RGB/HSV conversions (TDD-034.5.1 §7).
 *
 * - **Triangle (equilateral RGB-primary slice):**
 *   Normalized vertices inside unit square `[0, 1]²`:
 *   - Top vertex `R = (0.5, 0.0)` → pure Red `(H = 0°, S = 1, V = 1)`
 *   - Bottom-right vertex `G = (1.0, 1.0)` → pure Green `(H = 120°, S = 1, V = 1)`
 *   - Bottom-left vertex `B = (0.0, 1.0)` → pure Blue `(H = 240°, S = 1, V = 1)`
 *   Formula: compute barycentric weights `(wR, wG, wB)` for point `(nx, ny)`, clamp & normalize
 *   so `wR + wG + wB = 1`, treat `(wR, wG, wB)` as RGB, and convert via [rgbToHsv].
 *
 * - **Square:**
 *   - Horizontal axis `nx` (`0` left → `1` right) = Saturation `[0, 1]`
 *   - Vertical axis `ny` (`0` top → `1` bottom) = `1 - Value` (`Value` `[1, 0]`)
 *   - Hue is held fixed from the Hue slider.
 *
 * - **Circle:**
 *   - Center `(0.5, 0.5)`, unit radius `0.5`.
 *   - Angle `atan2(dy, dx)` mapped to `[0°, 360°)` = Hue
 *   - Normalized radius `hypot(dx, dy) / 0.5` clamped to `[0, 1]` = Saturation
 *   - Value comes from the Value slider (or optional radial falloff when enabled).
 */
object ColorPickerMath {
    private const val TRI_RX = 0.5f
    private const val TRI_RY = 0.0f
    private const val TRI_GX = 1.0f
    private const val TRI_GY = 1.0f
    private const val TRI_BX = 0.0f
    private const val TRI_BY = 1.0f

    fun hsvToRgb(hsv: HsvColor): RgbaColor {
        val norm = hsv.normalized()
        val c = norm.v * norm.s
        val hPrime = norm.h / 60f
        val x = c * (1f - kotlin.math.abs((hPrime % 2f) - 1f))
        val m = norm.v - c
        val (r1, g1, b1) = when {
            hPrime < 1f -> Triple(c, x, 0f)
            hPrime < 2f -> Triple(x, c, 0f)
            hPrime < 3f -> Triple(0f, c, x)
            hPrime < 4f -> Triple(0f, x, c)
            hPrime < 5f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        return RgbaColor(r = r1 + m, g = g1 + m, b = b1 + m, a = norm.a).clamped()
    }

    fun rgbToHsv(rgb: RgbaColor): HsvColor {
        val c = rgb.clamped()
        val maxC = maxOf(c.r, c.g, c.b)
        val minC = minOf(c.r, c.g, c.b)
        val delta = maxC - minC

        val h = when {
            delta <= 1e-6f -> 0f
            maxC == c.r -> 60f * (((c.g - c.b) / delta) % 6f)
            maxC == c.g -> 60f * (((c.b - c.r) / delta) + 2f)
            else -> 60f * (((c.r - c.g) / delta) + 4f)
        }
        val s = if (maxC <= 1e-6f) 0f else delta / maxC
        return HsvColor(h = h, s = s, v = maxC, a = c.a).normalized()
    }

    /** Maps normalized `(nx, ny)` in `[0, 1]²` inside the RGB-primary triangle to [HsvColor]. */
    fun triangleCoordToHsv(nx: Float, ny: Float, alpha: Float = 1f): HsvColor {
        val denom = (TRI_GY - TRI_BY) * (TRI_RX - TRI_BX) + (TRI_BX - TRI_GX) * (TRI_RY - TRI_BY)
        var wR = ((TRI_GY - TRI_BY) * (nx - TRI_BX) + (TRI_BX - TRI_GX) * (ny - TRI_BY)) / denom
        var wG = ((TRI_BY - TRI_RY) * (nx - TRI_BX) + (TRI_RX - TRI_BX) * (ny - TRI_BY)) / denom
        var wB = 1f - wR - wG

        // Clamp point into triangle simplex and renormalize barycentric weights.
        wR = wR.coerceAtLeast(0f)
        wG = wG.coerceAtLeast(0f)
        wB = wB.coerceAtLeast(0f)
        val sum = (wR + wG + wB).coerceAtLeast(1e-6f)
        wR /= sum
        wG /= sum
        wB /= sum

        // Scale so brightest channel stays normalized at 1.0 within the simplex hue/sat face.
        val peak = maxOf(wR, wG, wB).coerceAtLeast(1e-6f)
        return rgbToHsv(RgbaColor(r = wR / peak, g = wG / peak, b = wB / peak, a = alpha))
    }

    /** Inverse of [triangleCoordToHsv]: maps [HsvColor] to normalized `(nx, ny)` in `[0, 1]²`. */
    fun hsvToTriangleCoord(hsv: HsvColor): Pair<Float, Float> {
        val rgb = hsvToRgb(hsv.copy(v = 1f, a = 1f))
        val sum = (rgb.r + rgb.g + rgb.b).coerceAtLeast(1e-6f)
        val wR = rgb.r / sum
        val wG = rgb.g / sum
        val wB = rgb.b / sum
        val nx = (wR * TRI_RX + wG * TRI_GX + wB * TRI_BX).coerceIn(0f, 1f)
        val ny = (wR * TRI_RY + wG * TRI_GY + wB * TRI_BY).coerceIn(0f, 1f)
        return nx to ny
    }

    /** Maps normalized `(nx, ny)` in `[0, 1]²` inside the SV square to [HsvColor]. */
    fun squareCoordToHsv(nx: Float, ny: Float, hueDegrees: Float, alpha: Float = 1f): HsvColor =
        HsvColor(
            h = hueDegrees,
            s = nx.coerceIn(0f, 1f),
            v = 1f - ny.coerceIn(0f, 1f),
            a = alpha
        ).normalized()

    /** Inverse of [squareCoordToHsv]: returns `(nx, ny)` in `[0, 1]²`. */
    fun hsvToSquareCoord(hsv: HsvColor): Pair<Float, Float> {
        val n = hsv.normalized()
        return n.s to (1f - n.v)
    }

    /**
     * Maps normalized `(nx, ny)` inside `[0, 1]²` on the hue/saturation color circle to [HsvColor].
     * When [radialValueFalloff] is `false`, `v` comes from [valueSlider]; when `true`, `v = 1 - r * 0.5f`.
     */
    fun circleCoordToHsv(
        nx: Float,
        ny: Float,
        valueSlider: Float = 1f,
        alpha: Float = 1f,
        radialValueFalloff: Boolean = false
    ): HsvColor {
        val dx = (nx - 0.5f) * 2f
        val dy = (ny - 0.5f) * 2f
        val radius = hypot(dx, dy).coerceIn(0f, 1f)
        val angleDeg = (atan2(dy.toDouble(), dx.toDouble()) * (180.0 / PI)).toFloat()
        val value = if (radialValueFalloff) (1f - radius * 0.5f).coerceIn(0f, 1f) else valueSlider
        return HsvColor(h = angleDeg, s = radius, v = value, a = alpha).normalized()
    }

    /** Inverse of [circleCoordToHsv] (returns `(nx, ny)` in `[0, 1]²`). */
    fun hsvToCircleCoord(hsv: HsvColor): Pair<Float, Float> {
        val n = hsv.normalized()
        val rad = n.h * (PI / 180.0)
        val nx = 0.5f + (cos(rad).toFloat() * n.s) * 0.5f
        val ny = 0.5f + (sin(rad).toFloat() * n.s) * 0.5f
        return nx to ny
    }

    /** Helper for equilateral vertex inspection in tests/rendering (R, G, B in normalized `[0,1]²`). */
    fun triangleVerticesNormalized(): Triple<Pair<Float, Float>, Pair<Float, Float>, Pair<Float, Float>> {
        val h = sqrt(3f) * 0.5f
        // Documented mapping matches triangleCoordToHsv directly; h exposed for aspect-locked rendering.
        return if (h > 0f) {
            Triple(TRI_RX to TRI_RY, TRI_GX to TRI_GY, TRI_BX to TRI_BY)
        } else {
            Triple(TRI_RX to TRI_RY, TRI_GX to TRI_GY, TRI_BX to TRI_BY)
        }
    }
}
