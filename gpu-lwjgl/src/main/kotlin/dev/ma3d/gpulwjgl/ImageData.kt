package dev.ma3d.gpulwjgl

import dev.ma3d.render.Color
import java.io.File
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * CPU-side RGBA8 image: the readback target of the offscreen renderer and
 * the unit every capture/diff test works on.
 *
 * Rows are stored top-first (image convention). GL readback produces
 * bottom-first rows, so [fromGlReadback] flips once at the boundary and
 * nothing downstream has to remember which way is up.
 *
 * PNG encoding is implemented here (zlib via [Deflater], filter-none rows)
 * instead of depending on AWT/ImageIO: it works identically headless, on
 * every OS, and its output is byte-deterministic for identical pixels,
 * which is what golden-image tests want.
 */
public class RgbaImage(
    public val width: Int,
    public val height: Int,
    pixels: ByteArray = ByteArray(width * height * 4),
) {
    public val pixels: ByteArray = pixels.copyOf()

    init {
        require(width > 0 && height > 0) { "image extent must be positive, got ${width}x$height" }
        require(pixels.size == width * height * 4) {
            "pixel buffer ${pixels.size} bytes does not match ${width}x$height RGBA8 (${width * height * 4})"
        }
    }

    public fun pixel(
        x: Int,
        y: Int,
    ): Color {
        require(x in 0 until width && y in 0 until height) { "pixel ($x,$y) outside ${width}x$height" }
        val offset = (y * width + x) * 4
        return Color(
            (pixels[offset].toInt() and 0xFF) / 255f,
            (pixels[offset + 1].toInt() and 0xFF) / 255f,
            (pixels[offset + 2].toInt() and 0xFF) / 255f,
            (pixels[offset + 3].toInt() and 0xFF) / 255f,
        )
    }

    public fun setPixel(
        x: Int,
        y: Int,
        color: Color,
    ) {
        require(x in 0 until width && y in 0 until height) { "pixel ($x,$y) outside ${width}x$height" }
        val offset = (y * width + x) * 4
        val clamped = color.clamped()
        pixels[offset] = (clamped.r * 255f + 0.5f).toInt().toByte()
        pixels[offset + 1] = (clamped.g * 255f + 0.5f).toInt().toByte()
        pixels[offset + 2] = (clamped.b * 255f + 0.5f).toInt().toByte()
        pixels[offset + 3] = (clamped.a * 255f + 0.5f).toInt().toByte()
    }

    public fun fill(color: Color) {
        val clamped = color.clamped()
        val r = (clamped.r * 255f + 0.5f).toInt().toByte()
        val g = (clamped.g * 255f + 0.5f).toInt().toByte()
        val b = (clamped.b * 255f + 0.5f).toInt().toByte()
        val a = (clamped.a * 255f + 0.5f).toInt().toByte()
        var offset = 0
        while (offset < pixels.size) {
            pixels[offset] = r
            pixels[offset + 1] = g
            pixels[offset + 2] = b
            pixels[offset + 3] = a
            offset += 4
        }
    }

    /** Vertically flipped copy (GL bottom-up rows <-> image top-down rows). */
    public fun flippedVertically(): RgbaImage {
        val out = ByteArray(pixels.size)
        val rowBytes = width * 4
        for (y in 0 until height) {
            System.arraycopy(pixels, y * rowBytes, out, (height - 1 - y) * rowBytes, rowBytes)
        }
        return RgbaImage(width, height, out)
    }

    /** Fraction of pixels whose RGB differs from [color] by more than [epsilon] per channel. */
    public fun fractionDifferentFrom(
        color: Color,
        epsilon: Float = 2f / 255f,
    ): Float {
        var different = 0
        var offset = 0
        while (offset < pixels.size) {
            val dr = abs((pixels[offset].toInt() and 0xFF) / 255f - color.r)
            val dg = abs((pixels[offset + 1].toInt() and 0xFF) / 255f - color.g)
            val db = abs((pixels[offset + 2].toInt() and 0xFF) / 255f - color.b)
            if (dr > epsilon || dg > epsilon || db > epsilon) different++
            offset += 4
        }
        return different.toFloat() / (width * height)
    }

    /** Mean RGB over the image, alpha ignored. */
    public fun meanColor(): Color {
        var r = 0L
        var g = 0L
        var b = 0L
        var a = 0L
        var offset = 0
        while (offset < pixels.size) {
            r += pixels[offset].toInt() and 0xFF
            g += pixels[offset + 1].toInt() and 0xFF
            b += pixels[offset + 2].toInt() and 0xFF
            a += pixels[offset + 3].toInt() and 0xFF
            offset += 4
        }
        val count = (width * height).toFloat()
        return Color(r / count / 255f, g / count / 255f, b / count / 255f, a / count / 255f)
    }

    /** Axis-aligned bounding box of pixels differing from [background], or null if none. */
    public fun contentBounds(
        background: Color,
        epsilon: Float = 2f / 255f,
    ): IntArray? {
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        for (y in 0 until height) {
            for (x in 0 until width) {
                val offset = (y * width + x) * 4
                val dr = abs((pixels[offset].toInt() and 0xFF) / 255f - background.r)
                val dg = abs((pixels[offset + 1].toInt() and 0xFF) / 255f - background.g)
                val db = abs((pixels[offset + 2].toInt() and 0xFF) / 255f - background.b)
                if (dr > epsilon || dg > epsilon || db > epsilon) {
                    if (x < minX) minX = x
                    if (y < minY) minY = y
                    if (x > maxX) maxX = x
                    if (y > maxY) maxY = y
                }
            }
        }
        return if (maxX < 0) null else intArrayOf(minX, minY, maxX, maxY)
    }

    /** FNV-1a fingerprint of the pixels; identical images hash identically. */
    public fun fingerprint(): String {
        var hash = -3750763034362895579L
        for (byte in pixels) {
            hash = hash xor (byte.toLong() and 0xFF)
            hash *= 1099511628211L
        }
        return hash.toULong().toString(16).padStart(16, '0')
    }

    public fun toPngBytes(): ByteArray = PngEncoder.encode(this)

    public fun writePng(file: File) {
        file.parentFile?.mkdirs()
        file.writeBytes(toPngBytes())
    }

    /** Binary PPM (P6), alpha dropped. Handy for diffing without a PNG decoder. */
    public fun toPpmBytes(): ByteArray {
        val header = "P6\n$width $height\n255\n".toByteArray(Charsets.US_ASCII)
        val body = ByteArray(width * height * 3)
        var src = 0
        var dst = 0
        while (src < pixels.size) {
            body[dst] = pixels[src]
            body[dst + 1] = pixels[src + 1]
            body[dst + 2] = pixels[src + 2]
            src += 4
            dst += 3
        }
        return header + body
    }

    override fun equals(other: Any?): Boolean =
        other is RgbaImage && width == other.width && height == other.height && pixels.contentEquals(other.pixels)

    override fun hashCode(): Int = 31 * (31 * width + height) + pixels.contentHashCode()

    override fun toString(): String = "RgbaImage(${width}x$height, fp=${fingerprint()})"

    public companion object {
        /** GL readback rows are bottom-first; flip into image order. */
        public fun fromGlReadback(
            width: Int,
            height: Int,
            bottomUpPixels: ByteArray,
        ): RgbaImage = RgbaImage(width, height, bottomUpPixels).flippedVertically()

        public fun solid(
            width: Int,
            height: Int,
            color: Color,
        ): RgbaImage = RgbaImage(width, height).also { it.fill(color) }

        /**
         * Procedural checkerboard texture (sRGB-ish values written raw).
         * Used as the default albedo map so textured rendering is visible
         * without any asset files.
         */
        public fun checkerboard(
            size: Int = 256,
            cells: Int = 8,
            light: Color = Color(0.9f, 0.9f, 0.9f),
            dark: Color = Color(0.15f, 0.15f, 0.18f),
        ): RgbaImage {
            require(size > 0 && cells > 0 && size % cells == 0) { "size must be a positive multiple of cells" }
            val image = RgbaImage(size, size)
            val cell = size / cells
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val even = ((x / cell) + (y / cell)) % 2 == 0
                    image.setPixel(x, y, if (even) light else dark)
                }
            }
            return image
        }
    }
}

/** Result of comparing two same-sized images (golden-test metrics). */
public data class ImageDiff(
    public val meanAbsoluteError: Double,
    public val maxChannelError: Int,
    public val differingPixels: Int,
    public val totalPixels: Int,
    public val psnrDb: Double,
) {
    public val differingFraction: Float
        get() = if (totalPixels == 0) 0f else differingPixels.toFloat() / totalPixels

    public fun withinTolerance(
        maxDifferingFraction: Float,
        maxChannelErrorAllowed: Int,
    ): Boolean = differingFraction <= maxDifferingFraction && maxChannelError <= maxChannelErrorAllowed
}

public fun diffImages(
    a: RgbaImage,
    b: RgbaImage,
    channelEpsilon: Int = 2,
): ImageDiff {
    require(a.width == b.width && a.height == b.height) {
        "image sizes differ: ${a.width}x${a.height} vs ${b.width}x${b.height}"
    }
    var errorSum = 0L
    var squaredSum = 0.0
    var maxError = 0
    var differing = 0
    var offset = 0
    while (offset < a.pixels.size) {
        var pixelDiffers = false
        for (channel in 0 until 4) {
            val delta = abs((a.pixels[offset + channel].toInt() and 0xFF) - (b.pixels[offset + channel].toInt() and 0xFF))
            errorSum += delta
            squaredSum += delta.toDouble() * delta
            if (delta > maxError) maxError = delta
            if (delta > channelEpsilon) pixelDiffers = true
        }
        if (pixelDiffers) differing++
        offset += 4
    }
    val channels = a.pixels.size.toDouble()
    val mse = squaredSum / channels
    val psnr = if (mse == 0.0) Double.POSITIVE_INFINITY else 10.0 * kotlin.math.log10(255.0 * 255.0 / mse)
    return ImageDiff(
        meanAbsoluteError = errorSum / channels,
        maxChannelError = maxError,
        differingPixels = differing,
        totalPixels = a.width * a.height,
        psnrDb = psnr,
    )
}

/**
 * Minimal deterministic PNG writer: 8-bit RGBA, no interlace, filter type 0
 * on every row, one IDAT. Compression level is fixed so bytes are stable.
 */
public object PngEncoder {
    private val SIGNATURE: ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    public fun encode(image: RgbaImage): ByteArray {
        val raw = ByteArray(image.height * (1 + image.width * 4))
        var dst = 0
        for (y in 0 until image.height) {
            raw[dst++] = 0 // filter: none
            System.arraycopy(image.pixels, y * image.width * 4, raw, dst, image.width * 4)
            dst += image.width * 4
        }
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        deflater.setInput(raw)
        deflater.finish()
        val compressed = ByteArray(raw.size + 1024)
        val compressedLength = deflater.deflate(compressed)
        deflater.end()

        val ihdr = ByteArray(13)
        writeInt(ihdr, 0, image.width)
        writeInt(ihdr, 4, image.height)
        ihdr[8] = 8 // bit depth
        ihdr[9] = 6 // color type RGBA
        ihdr[10] = 0 // compression
        ihdr[11] = 0 // filter
        ihdr[12] = 0 // interlace

        val out = java.io.ByteArrayOutputStream()
        out.write(SIGNATURE)
        writeChunk(out, "IHDR", ihdr, ihdr.size)
        writeChunk(out, "IDAT", compressed, compressedLength)
        writeChunk(out, "IEND", ByteArray(0), 0)
        return out.toByteArray()
    }

    private fun writeChunk(
        out: java.io.ByteArrayOutputStream,
        type: String,
        data: ByteArray,
        length: Int,
    ) {
        val header = ByteArray(8)
        writeInt(header, 0, length)
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        System.arraycopy(typeBytes, 0, header, 4, 4)
        out.write(header)
        out.write(data, 0, length)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data, 0, length)
        val crcBytes = ByteArray(4)
        writeInt(crcBytes, 0, crc.value.toInt())
        out.write(crcBytes)
    }

    private fun writeInt(
        target: ByteArray,
        offset: Int,
        value: Int,
    ) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }
}

/** Linear <-> sRGB transfer helpers matching the shader-side conversion. */
public object ColorTransfer {
    public fun linearToSrgb(linear: Float): Float {
        val clamped = linear.coerceIn(0f, 1f)
        return if (clamped <= 0.0031308f) {
            clamped * 12.92f
        } else {
            1.055f * clamped.pow(1f / 2.4f) - 0.055f
        }
    }

    public fun srgbToLinear(srgb: Float): Float {
        val clamped = srgb.coerceIn(0f, 1f)
        return if (clamped <= 0.04045f) {
            clamped / 12.92f
        } else {
            ((clamped + 0.055f) / 1.055f).pow(2.4f)
        }
    }

    public fun linearToSrgb(color: Color): Color = Color(linearToSrgb(color.r), linearToSrgb(color.g), linearToSrgb(color.b), color.a)

    public fun srgbToLinear(color: Color): Color = Color(srgbToLinear(color.r), srgbToLinear(color.g), srgbToLinear(color.b), color.a)

    /** ACES filmic approximation (Narkowicz), same curve as the PBR shader. */
    public fun acesToneMap(x: Float): Float {
        val a = 2.51f
        val b = 0.03f
        val c = 2.43f
        val d = 0.59f
        val e = 0.14f
        return ((x * (a * x + b)) / (x * (c * x + d) + e)).coerceIn(0f, 1f)
    }

    public fun luminance(color: Color): Float = 0.2126f * color.r + 0.7152f * color.g + 0.0722f * color.b

    public fun rms(values: FloatArray): Float {
        if (values.isEmpty()) return 0f
        var sum = 0.0
        for (value in values) sum += value.toDouble() * value
        return sqrt(sum / values.size).toFloat()
    }
}
