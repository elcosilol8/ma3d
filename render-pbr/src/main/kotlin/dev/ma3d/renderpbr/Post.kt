package dev.ma3d.renderpbr

import dev.ma3d.math.Vec3
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * CPU post-processing chain over the HDR [Framebuffer] (Phase 3).
 * Order: bloom (bright-pass box blur, additive) -> color grade
 * (exposure, saturation, contrast) -> vignette. Deterministic: pure
 * functions of the input pixels, no wall-clock or randomness.
 * This is a software reference chain, not a GPU post stack.
 */
public data class PostSettings(
    public val bloomThreshold: Float = 1.0f,
    public val bloomStrength: Float = 0.35f,
    public val bloomRadius: Int = 2,
    public val exposure: Float = 1.0f,
    public val saturation: Float = 1.0f,
    public val contrast: Float = 1.0f,
    public val vignetteStrength: Float = 0.25f,
) {
    init {
        require(bloomRadius in 0..16) { "bloomRadius must be in 0..16" }
        require(exposure > 0f && saturation >= 0f && contrast >= 0f) {
            "exposure/saturation/contrast must be non-negative, exposure > 0"
        }
        require(vignetteStrength in 0f..1f) { "vignetteStrength must be in [0,1]" }
    }
}

public object PostChain {
    /** Returns a new framebuffer; the input is not mutated. */
    public fun apply(
        input: Framebuffer,
        settings: PostSettings = PostSettings(),
    ): Framebuffer {
        val bloomed = bloom(input, settings)
        val out = Framebuffer(input.width, input.height)
        val cx = (input.width - 1) / 2f
        val cy = (input.height - 1) / 2f
        val maxDist = sqrt(cx * cx + cy * cy).coerceAtLeast(1f)
        for (y in 0 until input.height) {
            for (x in 0 until input.width) {
                var c = bloomed.pixel(x, y) * settings.exposure
                val luma = 0.2126f * c.x + 0.7152f * c.y + 0.0722f * c.z
                c =
                    Vec3(
                        luma + (c.x - luma) * settings.saturation,
                        luma + (c.y - luma) * settings.saturation,
                        luma + (c.z - luma) * settings.saturation,
                    )
                c =
                    Vec3(
                        (c.x - 0.5f) * settings.contrast + 0.5f,
                        (c.y - 0.5f) * settings.contrast + 0.5f,
                        (c.z - 0.5f) * settings.contrast + 0.5f,
                    )
                val dx = x - cx
                val dy = y - cy
                val dist = sqrt(dx * dx + dy * dy) / maxDist
                val vignette = 1f - settings.vignetteStrength * dist.pow(2f)
                out.setPixel(x, y, c * vignette)
            }
        }
        return out
    }

    private fun bloom(
        input: Framebuffer,
        settings: PostSettings,
    ): Framebuffer {
        if (settings.bloomStrength <= 0f || settings.bloomRadius == 0) return copyOf(input)
        val bright = Framebuffer(input.width, input.height)
        for (y in 0 until input.height) {
            for (x in 0 until input.width) {
                val c = input.pixel(x, y)
                val luma = 0.2126f * c.x + 0.7152f * c.y + 0.0722f * c.z
                val excess = max(0f, luma - settings.bloomThreshold)
                val scale = if (luma > 0f) excess / luma else 0f
                bright.setPixel(x, y, c * scale)
            }
        }
        val out = copyOf(input)
        val r = settings.bloomRadius
        for (y in 0 until input.height) {
            for (x in 0 until input.width) {
                var sum = Vec3.ZERO
                var count = 0
                for (dy in -r..r) {
                    for (dx in -r..r) {
                        val sx = min(input.width - 1, max(0, x + dx))
                        val sy = min(input.height - 1, max(0, y + dy))
                        sum += bright.pixel(sx, sy)
                        count++
                    }
                }
                out.setPixel(x, y, input.pixel(x, y) + sum * (settings.bloomStrength / count))
            }
        }
        return out
    }

    private fun copyOf(input: Framebuffer): Framebuffer {
        val out = Framebuffer(input.width, input.height)
        for (y in 0 until input.height) {
            for (x in 0 until input.width) out.setPixel(x, y, input.pixel(x, y))
        }
        return out
    }
}

/** Debug views over an HDR frame (Phase 3): luminance, false color, channels. */
public enum class DebugView { LUMINANCE, FALSE_COLOR, RED, GREEN, BLUE }

public object DebugViews {
    public fun render(
        input: Framebuffer,
        view: DebugView,
    ): Framebuffer {
        val out = Framebuffer(input.width, input.height)
        for (y in 0 until input.height) {
            for (x in 0 until input.width) {
                val c = input.pixel(x, y)
                val luma = 0.2126f * c.x + 0.7152f * c.y + 0.0722f * c.z
                val mapped =
                    when (view) {
                        DebugView.LUMINANCE -> Vec3(luma, luma, luma)
                        DebugView.RED -> Vec3(c.x, 0f, 0f)
                        DebugView.GREEN -> Vec3(0f, c.y, 0f)
                        DebugView.BLUE -> Vec3(0f, 0f, c.z)
                        DebugView.FALSE_COLOR -> falseColor(luma)
                    }
                out.setPixel(x, y, mapped)
            }
        }
        return out
    }

    private fun falseColor(luma: Float): Vec3 {
        val t = (luma / 2f).coerceIn(0f, 1f)
        return Vec3(
            (t * 2f - 0.5f).coerceIn(0f, 1f),
            (1f - kotlin.math.abs(t - 0.5f) * 2f).coerceIn(0f, 1f),
            (1.5f - t * 2f).coerceIn(0f, 1f),
        )
    }
}

/**
 * Deterministic CPU particle system (Phase 3): seeded emission, gravity,
 * drag, lifetime fade. Same seed + same steps = identical state hash.
 */
public class ParticleSystem(
    public val capacity: Int = 1024,
    seed: Long = 1L,
) {
    public class Particle(
        public var position: Vec3,
        public var velocity: Vec3,
        public var ageSeconds: Float,
        public val lifeSeconds: Float,
    ) {
        public val alive: Boolean get() = ageSeconds < lifeSeconds
        public val fade: Float get() = (1f - ageSeconds / lifeSeconds).coerceIn(0f, 1f)
    }

    private var rngState: Long = seed
    private val particles: MutableList<Particle> = mutableListOf()

    public val aliveCount: Int get() = particles.count { it.alive }

    private fun nextFloat(): Float {
        rngState = rngState * 6364136223846793005L + 1442695040888963407L
        return ((rngState ushr 40) and 0xFFFFFF).toFloat() / 0x1000000.toFloat()
    }

    public fun emit(
        origin: Vec3,
        count: Int,
        speed: Float,
        lifeSeconds: Float,
    ) {
        repeat(count) {
            if (particles.size >= capacity) return
            val dir = Vec3(nextFloat() * 2f - 1f, nextFloat(), nextFloat() * 2f - 1f)
            particles += Particle(origin, dir * speed, 0f, lifeSeconds * (0.5f + nextFloat()))
        }
    }

    public fun step(
        dtSeconds: Float,
        gravity: Vec3 = Vec3(0f, -9.81f, 0f),
        drag: Float = 0.1f,
    ) {
        require(dtSeconds > 0f) { "dt must be positive" }
        val iterator = particles.iterator()
        while (iterator.hasNext()) {
            val p = iterator.next()
            p.ageSeconds += dtSeconds
            if (!p.alive) {
                iterator.remove()
                continue
            }
            p.velocity += gravity * dtSeconds
            p.velocity *= (1f - drag * dtSeconds).coerceIn(0f, 1f)
            p.position += p.velocity * dtSeconds
            if (p.position.y < 0f) {
                p.position = Vec3(p.position.x, 0f, p.position.z)
                p.velocity = Vec3(p.velocity.x, -p.velocity.y * 0.4f, p.velocity.z)
            }
        }
    }

    public fun snapshot(): List<Particle> = particles.toList()

    public fun stateHash(): String {
        var hash = -3750763034362895579L
        for (p in particles) {
            for (v in floatArrayOf(p.position.x, p.position.y, p.position.z, p.ageSeconds)) {
                hash = (hash xor v.toRawBits().toLong()) * 1099511628211L
            }
        }
        return "%016x".format(hash)
    }
}
