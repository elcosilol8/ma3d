package dev.ma3d.renderpbr

import dev.ma3d.core.StateHasher
import dev.ma3d.math.Vec3
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * CPU framebuffer of linear HDR RGB pixels (row-major, origin at top-left).
 * Values are unclamped radiance; tone mapping and sRGB encoding happen only when
 * converting to display bytes, PPM or PNG, so the buffer stays usable for tests
 * and further compositing.
 */
public class Framebuffer(
    public val width: Int,
    public val height: Int,
) {
    init {
        require(width > 0 && height > 0) { "Framebuffer size must be positive, got ${width}x$height" }
    }

    private val pixels: FloatArray = FloatArray(width * height * 3)

    public val pixelCount: Int
        get() = width * height

    public fun setPixel(
        x: Int,
        y: Int,
        color: Vec3,
    ) {
        val index = indexOf(x, y)
        pixels[index] = color.x
        pixels[index + 1] = color.y
        pixels[index + 2] = color.z
    }

    public fun pixel(
        x: Int,
        y: Int,
    ): Vec3 {
        val index = indexOf(x, y)
        return Vec3(pixels[index], pixels[index + 1], pixels[index + 2])
    }

    public fun clear(color: Vec3) {
        for (i in pixels.indices step 3) {
            pixels[i] = color.x
            pixels[i + 1] = color.y
            pixels[i + 2] = color.z
        }
    }

    /** Mean Rec. 709 luminance over all pixels, in linear HDR space. */
    public fun meanLuminance(): Float {
        var sum = 0.0
        for (i in pixels.indices step 3) {
            sum += 0.2126 * pixels[i] + 0.7152 * pixels[i + 1] + 0.0722 * pixels[i + 2]
        }
        return (sum / pixelCount).toFloat()
    }

    public fun allFinite(): Boolean = pixels.all { it.isFinite() }

    /**
     * FNV-1a hash (via core [StateHasher]) of size and every raw pixel float.
     * Two renders of the same scene with the same settings on the same JVM produce
     * the same hash; transcendental math may differ in the last bit across JVMs or
     * CPU architectures, so treat cross-platform golden hashes with tolerance.
     */
    public fun hashHex(): String {
        val hasher = StateHasher()
        hasher.addInt(width)
        hasher.addInt(height)
        for (value in pixels) {
            hasher.addFloat(value)
        }
        return hasher.resultHex()
    }

    /** Display-ready RGB bytes: exposure, tone mapping, then sRGB encoding. */
    public fun toLdrRgbBytes(
        exposure: Float = 1f,
        tonemapper: Tonemapper = Tonemapper.ACES,
    ): ByteArray {
        require(exposure > 0f) { "exposure must be positive, got $exposure" }
        val bytes = ByteArray(pixelCount * 3)
        for (i in pixels.indices step 3) {
            val mapped =
                tonemapper.map(
                    Vec3(pixels[i], pixels[i + 1], pixels[i + 2]) * exposure,
                )
            bytes[i] = Srgb.encodeToByte(mapped.x).toByte()
            bytes[i + 1] = Srgb.encodeToByte(mapped.y).toByte()
            bytes[i + 2] = Srgb.encodeToByte(mapped.z).toByte()
        }
        return bytes
    }

    /** Writes a binary PPM (P6, max value 255) of the tone-mapped image. */
    public fun writePpm(
        file: File,
        exposure: Float = 1f,
        tonemapper: Tonemapper = Tonemapper.ACES,
    ) {
        file.parentFile?.mkdirs()
        file.outputStream().buffered().use { out ->
            out.write("P6\n$width $height\n255\n".encodeToByteArray())
            out.write(toLdrRgbBytes(exposure, tonemapper))
        }
    }

    /** Writes a PNG of the tone-mapped image using javax.imageio. */
    public fun writePng(
        file: File,
        exposure: Float = 1f,
        tonemapper: Tonemapper = Tonemapper.ACES,
    ) {
        file.parentFile?.mkdirs()
        val written = ImageIO.write(toBufferedImage(exposure, tonemapper), "png", file)
        check(written) { "No PNG ImageIO writer available" }
    }

    /** Converts to a [BufferedImage] for display or ImageIO encoding. Works headless. */
    public fun toBufferedImage(
        exposure: Float = 1f,
        tonemapper: Tonemapper = Tonemapper.ACES,
    ): BufferedImage {
        val bytes = toLdrRgbBytes(exposure, tonemapper)
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        var i = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val r = bytes[i].toInt() and 0xFF
                val g = bytes[i + 1].toInt() and 0xFF
                val b = bytes[i + 2].toInt() and 0xFF
                image.setRGB(x, y, (r shl 16) or (g shl 8) or b)
                i += 3
            }
        }
        return image
    }

    private fun indexOf(
        x: Int,
        y: Int,
    ): Int {
        require(x in 0 until width && y in 0 until height) {
            "Pixel ($x, $y) outside ${width}x$height framebuffer"
        }
        return (y * width + x) * 3
    }
}
