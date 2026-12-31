package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Linear-light RGBA color, components nominally in [0, 1] (HDR values allowed). */
public data class Color(
    public val r: Float,
    public val g: Float,
    public val b: Float,
    public val a: Float = 1f,
) {
    public operator fun plus(other: Color): Color = Color(r + other.r, g + other.g, b + other.b, a + other.a)

    public operator fun minus(other: Color): Color = Color(r - other.r, g - other.g, b - other.b, a - other.a)

    public operator fun times(scale: Float): Color = Color(r * scale, g * scale, b * scale, a * scale)

    public operator fun times(other: Color): Color = Color(r * other.r, g * other.g, b * other.b, a * other.a)

    public fun lerp(
        other: Color,
        t: Float,
    ): Color = this + (other - this) * t

    public fun clamped(): Color =
        Color(
            r.coerceIn(0f, 1f),
            g.coerceIn(0f, 1f),
            b.coerceIn(0f, 1f),
            a.coerceIn(0f, 1f),
        )

    public fun withAlpha(alpha: Float): Color = Color(r, g, b, alpha)

    /** Rec. 709 luma of the linear components. */
    public fun luminance(): Float = 0.2126f * r + 0.7152f * g + 0.0722f * b

    public fun grayscale(): Color {
        val l = luminance()
        return Color(l, l, l, a)
    }

    public fun inverted(): Color = Color(1f - r, 1f - g, 1f - b, a)

    public fun premultiplied(): Color = Color(r * a, g * a, b * a, a)

    public fun unpremultiplied(): Color = if (a == 0f) Color(0f, 0f, 0f, 0f) else Color(r / a, g / a, b / a, a)

    /** Source-over alpha compositing (this over [background]). */
    public fun over(background: Color): Color {
        val outAlpha = a + background.a * (1f - a)
        if (outAlpha == 0f) return Color(0f, 0f, 0f, 0f)

        fun channel(
            fg: Float,
            bg: Float,
        ): Float = (fg * a + bg * background.a * (1f - a)) / outAlpha
        return Color(
            channel(r, background.r),
            channel(g, background.g),
            channel(b, background.b),
            outAlpha,
        )
    }

    public fun toSrgb(): Color =
        Color(
            ColorSpaces.linearToSrgb(r),
            ColorSpaces.linearToSrgb(g),
            ColorSpaces.linearToSrgb(b),
            a,
        )

    public fun toLinearFromSrgb(): Color =
        Color(
            ColorSpaces.srgbToLinear(r),
            ColorSpaces.srgbToLinear(g),
            ColorSpaces.srgbToLinear(b),
            a,
        )

    /** Packs sRGB-encoded components into 0xAARRGGBB. */
    public fun toArgb8888(): Int {
        val srgb = clamped().toSrgb()

        fun byte(v: Float): Int = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        return (byte(a) shl 24) or (byte(srgb.r) shl 16) or (byte(srgb.g) shl 8) or byte(srgb.b)
    }

    public fun toHexString(): String {
        val argb = toArgb8888()
        return "#" + (argb and 0xFFFFFF).toString(16).padStart(6, '0').uppercase()
    }

    public fun toHsv(): HsvColor = ColorSpaces.rgbToHsv(toSrgb())

    public fun toHsl(): HslColor = ColorSpaces.rgbToHsl(toSrgb())

    public fun toXyz(): XyzColor = ColorSpaces.linearRgbToXyz(this)

    public fun toLab(): LabColor = ColorSpaces.xyzToLab(toXyz())

    public fun toOklab(): OklabColor = ColorSpaces.linearRgbToOklab(this)

    public fun isFinite(): Boolean = r.isFinite() && g.isFinite() && b.isFinite() && a.isFinite()

    public companion object {
        public val BLACK: Color = Color(0f, 0f, 0f)
        public val WHITE: Color = Color(1f, 1f, 1f)
        public val RED: Color = Color(1f, 0f, 0f)
        public val GREEN: Color = Color(0f, 1f, 0f)
        public val BLUE: Color = Color(0f, 0f, 1f)
        public val TRANSPARENT: Color = Color(0f, 0f, 0f, 0f)

        public fun fromArgb8888(argb: Int): Color {
            val srgb =
                Color(
                    ((argb shr 16) and 0xFF) / 255f,
                    ((argb shr 8) and 0xFF) / 255f,
                    (argb and 0xFF) / 255f,
                    ((argb ushr 24) and 0xFF) / 255f,
                )
            return srgb.toLinearFromSrgb()
        }

        /** Parses #RGB, #RRGGBB and #AARRGGBB (sRGB). */
        public fun fromHex(text: String): Color {
            val hex = text.trim().removePrefix("#")
            val expanded =
                when (hex.length) {
                    3 -> hex.map { "$it$it" }.joinToString("")
                    6, 8 -> hex
                    else -> throw IllegalArgumentException("bad hex color: $text")
                }
            val value =
                expanded.toLongOrNull(16)
                    ?: throw IllegalArgumentException("bad hex color: $text")
            val argb =
                if (expanded.length == 6) {
                    (0xFF000000L or value).toInt()
                } else {
                    value.toInt()
                }
            return fromArgb8888(argb)
        }

        public fun fromHsv(
            hsv: HsvColor,
            alpha: Float = 1f,
        ): Color = ColorSpaces.hsvToRgb(hsv).copy(a = alpha).toLinearFromSrgb()

        public fun fromHsl(
            hsl: HslColor,
            alpha: Float = 1f,
        ): Color = ColorSpaces.hslToRgb(hsl).copy(a = alpha).toLinearFromSrgb()

        public fun fromLab(
            lab: LabColor,
            alpha: Float = 1f,
        ): Color = ColorSpaces.xyzToLinearRgb(ColorSpaces.labToXyz(lab)).copy(a = alpha)

        public fun fromOklab(
            oklab: OklabColor,
            alpha: Float = 1f,
        ): Color = ColorSpaces.oklabToLinearRgb(oklab).copy(a = alpha)

        /** Approximate black-body color for a temperature in kelvin (1000..40000). */
        public fun fromKelvin(kelvin: Float): Color {
            require(kelvin in 1000f..40000f) { "kelvin out of supported range" }
            val t = kelvin / 100f
            val red = if (t <= 66f) 255f else 329.698727446f * (t - 60f).pow(-0.1332047592f)
            val green =
                if (t <= 66f) {
                    99.4708025861f * kotlin.math.ln(t) - 161.1195681661f
                } else {
                    288.1221695283f * (t - 60f).pow(-0.0755148492f)
                }
            val blue =
                when {
                    t >= 66f -> 255f
                    t <= 19f -> 0f
                    else -> 138.5177312231f * kotlin.math.ln(t - 10f) - 305.0447927307f
                }
            val srgb =
                Color(
                    red.coerceIn(0f, 255f) / 255f,
                    green.coerceIn(0f, 255f) / 255f,
                    blue.coerceIn(0f, 255f) / 255f,
                )
            return srgb.toLinearFromSrgb()
        }
    }
}

public data class HsvColor(
    public val h: Float,
    public val s: Float,
    public val v: Float,
)

public data class HslColor(
    public val h: Float,
    public val s: Float,
    public val l: Float,
)

public data class XyzColor(
    public val x: Float,
    public val y: Float,
    public val z: Float,
)

public data class LabColor(
    public val l: Float,
    public val a: Float,
    public val b: Float,
)

public data class OklabColor(
    public val l: Float,
    public val a: Float,
    public val b: Float,
)

public data class YcbcrColor(
    public val y: Float,
    public val cb: Float,
    public val cr: Float,
)

/** Color-space conversions. Hue is in degrees [0, 360); Lab L is in [0, 100]. */
public object ColorSpaces {
    public fun srgbToLinear(c: Float): Float = if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)

    public fun linearToSrgb(c: Float): Float = if (c <= 0.0031308f) c * 12.92f else 1.055f * c.coerceAtLeast(0f).pow(1f / 2.4f) - 0.055f

    public fun rgbToHsv(rgb: Color): HsvColor {
        val max = maxOf(rgb.r, rgb.g, rgb.b)
        val min = minOf(rgb.r, rgb.g, rgb.b)
        val delta = max - min
        val hue = hueDegrees(rgb, max, delta)
        val saturation = if (max == 0f) 0f else delta / max
        return HsvColor(hue, saturation, max)
    }

    public fun hsvToRgb(hsv: HsvColor): Color {
        val h = ((hsv.h % 360f) + 360f) % 360f
        val c = hsv.v * hsv.s
        val x = c * (1f - abs((h / 60f) % 2f - 1f))
        val m = hsv.v - c
        val (r, g, b) =
            when {
                h < 60f -> Triple(c, x, 0f)
                h < 120f -> Triple(x, c, 0f)
                h < 180f -> Triple(0f, c, x)
                h < 240f -> Triple(0f, x, c)
                h < 300f -> Triple(x, 0f, c)
                else -> Triple(c, 0f, x)
            }
        return Color(r + m, g + m, b + m)
    }

    public fun rgbToHsl(rgb: Color): HslColor {
        val max = maxOf(rgb.r, rgb.g, rgb.b)
        val min = minOf(rgb.r, rgb.g, rgb.b)
        val delta = max - min
        val lightness = (max + min) / 2f
        val saturation =
            when {
                delta == 0f -> 0f
                lightness > 0.5f -> delta / (2f - max - min)
                else -> delta / (max + min)
            }
        return HslColor(hueDegrees(rgb, max, delta), saturation, lightness)
    }

    public fun hslToRgb(hsl: HslColor): Color {
        val h = ((hsl.h % 360f) + 360f) % 360f
        val c = (1f - abs(2f * hsl.l - 1f)) * hsl.s
        val x = c * (1f - abs((h / 60f) % 2f - 1f))
        val m = hsl.l - c / 2f
        val (r, g, b) =
            when {
                h < 60f -> Triple(c, x, 0f)
                h < 120f -> Triple(x, c, 0f)
                h < 180f -> Triple(0f, c, x)
                h < 240f -> Triple(0f, x, c)
                h < 300f -> Triple(x, 0f, c)
                else -> Triple(c, 0f, x)
            }
        return Color(r + m, g + m, b + m)
    }

    private fun hueDegrees(
        rgb: Color,
        max: Float,
        delta: Float,
    ): Float {
        if (delta == 0f) return 0f
        val hue =
            when (max) {
                rgb.r -> 60f * (((rgb.g - rgb.b) / delta) % 6f)
                rgb.g -> 60f * ((rgb.b - rgb.r) / delta + 2f)
                else -> 60f * ((rgb.r - rgb.g) / delta + 4f)
            }
        return ((hue % 360f) + 360f) % 360f
    }

    /** Linear sRGB (D65) to CIE XYZ. */
    public fun linearRgbToXyz(color: Color): XyzColor =
        XyzColor(
            0.41239080f * color.r + 0.35758434f * color.g + 0.18048079f * color.b,
            0.21263901f * color.r + 0.71516868f * color.g + 0.07219232f * color.b,
            0.01933082f * color.r + 0.11919478f * color.g + 0.95053215f * color.b,
        )

    public fun xyzToLinearRgb(xyz: XyzColor): Color =
        Color(
            3.24096994f * xyz.x - 1.53738318f * xyz.y - 0.49861076f * xyz.z,
            -0.96924364f * xyz.x + 1.8759675f * xyz.y + 0.04155506f * xyz.z,
            0.05563008f * xyz.x - 0.20397696f * xyz.y + 1.05697151f * xyz.z,
        )

    private const val D65_X: Float = 0.95047f
    private const val D65_Y: Float = 1.0f
    private const val D65_Z: Float = 1.08883f

    private fun labF(t: Float): Float = if (t > 216f / 24389f) t.pow(1f / 3f) else (24389f / 27f * t + 16f) / 116f

    private fun labFInv(t: Float): Float = if (t > 6f / 29f) t * t * t else 3f * (6f / 29f).pow(2) * (t - 16f / 116f)

    public fun xyzToLab(xyz: XyzColor): LabColor {
        val fx = labF(xyz.x / D65_X)
        val fy = labF(xyz.y / D65_Y)
        val fz = labF(xyz.z / D65_Z)
        return LabColor(116f * fy - 16f, 500f * (fx - fy), 200f * (fy - fz))
    }

    public fun labToXyz(lab: LabColor): XyzColor {
        val fy = (lab.l + 16f) / 116f
        val fx = fy + lab.a / 500f
        val fz = fy - lab.b / 200f
        return XyzColor(D65_X * labFInv(fx), D65_Y * labFInv(fy), D65_Z * labFInv(fz))
    }

    /** CIE76 color difference. */
    public fun deltaE76(
        a: LabColor,
        b: LabColor,
    ): Float {
        val dl = a.l - b.l
        val da = a.a - b.a
        val db = a.b - b.b
        return sqrt(dl * dl + da * da + db * db)
    }

    /** CIEDE2000 color difference (the full formula). */
    public fun deltaE2000(
        lab1: LabColor,
        lab2: LabColor,
    ): Float {
        val avgL = (lab1.l + lab2.l) / 2f
        val c1 = sqrt(lab1.a * lab1.a + lab1.b * lab1.b)
        val c2 = sqrt(lab2.a * lab2.a + lab2.b * lab2.b)
        val avgC = (c1 + c2) / 2f
        val avgC7 = avgC.pow(7)
        val g = 0.5f * (1f - sqrt(avgC7 / (avgC7 + 25f.pow(7))))
        val a1p = lab1.a * (1f + g)
        val a2p = lab2.a * (1f + g)
        val c1p = sqrt(a1p * a1p + lab1.b * lab1.b)
        val c2p = sqrt(a2p * a2p + lab2.b * lab2.b)

        fun hueAngle(
            ap: Float,
            b: Float,
        ): Float {
            if (ap == 0f && b == 0f) return 0f
            val angle = atan2(b, ap) * 180f / MathKit.PI
            return if (angle < 0f) angle + 360f else angle
        }
        val h1p = hueAngle(a1p, lab1.b)
        val h2p = hueAngle(a2p, lab2.b)
        val dLp = lab2.l - lab1.l
        val dCp = c2p - c1p
        val dhp =
            when {
                c1p * c2p == 0f -> 0f
                abs(h2p - h1p) <= 180f -> h2p - h1p
                h2p - h1p > 180f -> h2p - h1p - 360f
                else -> h2p - h1p + 360f
            }
        val dHp = 2f * sqrt(c1p * c2p) * sin(dhp * MathKit.PI / 360f)
        val avgLp = (lab1.l + lab2.l) / 2f
        val avgCp = (c1p + c2p) / 2f
        val avgHp =
            when {
                c1p * c2p == 0f -> h1p + h2p
                abs(h1p - h2p) <= 180f -> (h1p + h2p) / 2f
                h1p + h2p < 360f -> (h1p + h2p + 360f) / 2f
                else -> (h1p + h2p - 360f) / 2f
            }
        val t =
            1f - 0.17f * cos((avgHp - 30f) * MathKit.DEG_TO_RAD) +
                0.24f * cos(2f * avgHp * MathKit.DEG_TO_RAD) +
                0.32f * cos((3f * avgHp + 6f) * MathKit.DEG_TO_RAD) -
                0.20f * cos((4f * avgHp - 63f) * MathKit.DEG_TO_RAD)
        val dTheta = 30f * kotlin.math.exp(-((avgHp - 275f) / 25f).pow(2))
        val avgCp7 = avgCp.pow(7)
        val rc = 2f * sqrt(avgCp7 / (avgCp7 + 25f.pow(7)))
        val sl = 1f + 0.015f * (avgLp - 50f).pow(2) / sqrt(20f + (avgLp - 50f).pow(2))
        val sc = 1f + 0.045f * avgCp
        val sh = 1f + 0.015f * avgCp * t
        val rt = -sin(2f * dTheta * MathKit.DEG_TO_RAD) * rc
        val termL = dLp / sl
        val termC = dCp / sc
        val termH = dHp / sh
        return sqrt(termL * termL + termC * termC + termH * termH + rt * termC * termH)
    }

    public fun linearRgbToOklab(color: Color): OklabColor {
        val l = 0.4122214708f * color.r + 0.5363325363f * color.g + 0.0514459929f * color.b
        val m = 0.2119034982f * color.r + 0.6806995451f * color.g + 0.1073969566f * color.b
        val s = 0.0883024619f * color.r + 0.2817188376f * color.g + 0.6299787005f * color.b
        val lRoot = cbrtSigned(l)
        val mRoot = cbrtSigned(m)
        val sRoot = cbrtSigned(s)
        return OklabColor(
            0.2104542553f * lRoot + 0.7936177850f * mRoot - 0.0040720468f * sRoot,
            1.9779984951f * lRoot - 2.4285922050f * mRoot + 0.4505937099f * sRoot,
            0.0259040371f * lRoot + 0.7827717662f * mRoot - 0.8086757660f * sRoot,
        )
    }

    public fun oklabToLinearRgb(oklab: OklabColor): Color {
        val lRoot = oklab.l + 0.3963377774f * oklab.a + 0.2158037573f * oklab.b
        val mRoot = oklab.l - 0.1055613458f * oklab.a - 0.0638541728f * oklab.b
        val sRoot = oklab.l - 0.0894841775f * oklab.a - 1.2914855480f * oklab.b
        val l = lRoot * lRoot * lRoot
        val m = mRoot * mRoot * mRoot
        val s = sRoot * sRoot * sRoot
        return Color(
            4.0767416621f * l - 3.3077115913f * m + 0.2309699292f * s,
            -1.2684380046f * l + 2.6097574011f * m - 0.3413193965f * s,
            -0.0041960863f * l - 0.7034186147f * m + 1.7076147010f * s,
        )
    }

    private fun cbrtSigned(v: Float): Float = if (v >= 0f) v.pow(1f / 3f) else -(-v).pow(1f / 3f)

    /** BT.601 YCbCr from sRGB components, all in [0, 1] with chroma centered at 0.5. */
    public fun srgbToYcbcr(rgb: Color): YcbcrColor {
        val y = 0.299f * rgb.r + 0.587f * rgb.g + 0.114f * rgb.b
        val cb = 0.5f + (rgb.b - y) * 0.564f
        val cr = 0.5f + (rgb.r - y) * 0.713f
        return YcbcrColor(y, cb, cr)
    }

    public fun ycbcrToSrgb(ycbcr: YcbcrColor): Color {
        val r = ycbcr.y + 1.403f * (ycbcr.cr - 0.5f)
        val g = ycbcr.y - 0.714f * (ycbcr.cr - 0.5f) - 0.344f * (ycbcr.cb - 0.5f)
        val b = ycbcr.y + 1.773f * (ycbcr.cb - 0.5f)
        return Color(r, g, b)
    }

    /** Perceptually uniform interpolation in Oklab space. */
    public fun lerpOklab(
        a: Color,
        b: Color,
        t: Float,
    ): Color {
        val la = a.toOklab()
        val lb = b.toOklab()
        val mixed =
            OklabColor(
                la.l + (lb.l - la.l) * t,
                la.a + (lb.a - la.a) * t,
                la.b + (lb.b - la.b) * t,
            )
        return Color.fromOklab(mixed, a.a + (b.a - a.a) * t)
    }

    /** Hue interpolation taking the shortest way around the wheel. */
    public fun lerpHue(
        a: Color,
        b: Color,
        t: Float,
    ): Color {
        val ha = a.toHsv()
        val hb = b.toHsv()
        var delta = hb.h - ha.h
        if (delta > 180f) delta -= 360f
        if (delta < -180f) delta += 360f
        val mixed =
            HsvColor(
                ha.h + delta * t,
                ha.s + (hb.s - ha.s) * t,
                ha.v + (hb.v - ha.v) * t,
            )
        return Color.fromHsv(mixed, a.a + (b.a - a.a) * t)
    }
}

/** Multi-stop gradient sampled in linear space or Oklab space. */
public class ColorGradient(
    stops: List<Pair<Float, Color>>,
) {
    private val stops: List<Pair<Float, Color>> = stops.sortedBy { it.first }

    init {
        require(this.stops.size >= 2) { "gradient needs at least 2 stops" }
    }

    public fun sample(t: Float): Color {
        val clamped = t.coerceIn(stops[0].first, stops[stops.size - 1].first)
        for (i in 0 until stops.size - 1) {
            val (t0, c0) = stops[i]
            val (t1, c1) = stops[i + 1]
            if (clamped in t0..t1) {
                val fraction = if (t1 == t0) 0f else (clamped - t0) / (t1 - t0)
                return c0.lerp(c1, fraction)
            }
        }
        return stops[stops.size - 1].second
    }

    public fun sampleOklab(t: Float): Color {
        val clamped = t.coerceIn(stops[0].first, stops[stops.size - 1].first)
        for (i in 0 until stops.size - 1) {
            val (t0, c0) = stops[i]
            val (t1, c1) = stops[i + 1]
            if (clamped in t0..t1) {
                val fraction = if (t1 == t0) 0f else (clamped - t0) / (t1 - t0)
                return ColorSpaces.lerpOklab(c0, c1, fraction)
            }
        }
        return stops[stops.size - 1].second
    }

    public fun bake(count: Int): List<Color> {
        require(count >= 2) { "bake count must be >= 2" }
        val from = stops[0].first
        val to = stops[stops.size - 1].first
        return List(count) { sample(from + (to - from) * it / (count - 1)) }
    }

    public companion object {
        public fun twoColor(
            a: Color,
            b: Color,
        ): ColorGradient = ColorGradient(listOf(0f to a, 1f to b))

        /** Turbo colormap approximation (polynomial fit). */
        public fun turbo(t: Float): Color {
            val x = t.coerceIn(0f, 1f)

            fun poly(coeffs: FloatArray): Float {
                var result = 0f
                var power = 1f
                for (c in coeffs) {
                    result += c * power
                    power *= x
                }
                return result.coerceIn(0f, 1f)
            }
            val srgb =
                Color(
                    poly(
                        floatArrayOf(
                            0.13572138f,
                            4.61539260f,
                            -42.66032258f,
                            132.13108234f,
                            -152.94239396f,
                            59.28637943f,
                        ),
                    ),
                    poly(floatArrayOf(0.09140261f, 2.19418839f, 4.84296658f, -14.18503333f, 4.27729857f, 2.82956604f)),
                    poly(
                        floatArrayOf(
                            0.10667330f,
                            12.64194608f,
                            -60.58204836f,
                            110.36276771f,
                            -89.90310912f,
                            27.34824973f,
                        ),
                    ),
                )
            return srgb.toLinearFromSrgb()
        }

        /** Viridis approximation via its published stop colors. */
        public fun viridis(t: Float): Color {
            val gradient =
                ColorGradient(
                    listOf(
                        0f to Color.fromHex("#440154"),
                        0.25f to Color.fromHex("#3B528B"),
                        0.5f to Color.fromHex("#21918C"),
                        0.75f to Color.fromHex("#5EC962"),
                        1f to Color.fromHex("#FDE725"),
                    ),
                )
            return gradient.sampleOklab(t)
        }
    }
}
