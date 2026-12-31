package dev.ma3d.renderpbr

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Extended CPU post stack: Gaussian bloom (separable, mip-style downsample),
 * depth of field from a depth buffer, velocity-buffer motion blur, chromatic
 * aberration, film grain (seeded), sharpening, FXAA-lite edge smoothing and
 * ACES tonemapping with exposure. Each pass is a pure function Framebuffer ->
 * Framebuffer so passes compose and golden-test independently.
 */
public object PostFx {
    private fun copyOf(input: Framebuffer): Framebuffer {
        val out = Framebuffer(input.width, input.height)
        for (y in 0 until input.height) {
            for (x in 0 until input.width) out.setPixel(x, y, input.pixel(x, y))
        }
        return out
    }

    private fun luminance(c: Vec3): Float = 0.2126f * c.x + 0.7152f * c.y + 0.0722f * c.z

    /** Separable Gaussian blur with clamp addressing. */
    public fun gaussianBlur(
        input: Framebuffer,
        sigma: Float,
    ): Framebuffer {
        require(sigma > 0f) { "sigma must be positive" }
        val radius = max(1, (sigma * 3f).toInt())
        val weights =
            FloatArray(radius * 2 + 1) { i ->
                val d = (i - radius).toFloat()
                exp(-(d * d) / (2f * sigma * sigma))
            }
        val weightSum = weights.sum()
        for (i in weights.indices) weights[i] /= weightSum
        val horizontal = Framebuffer(input.width, input.height)
        for (y in 0 until input.height) {
            for (x in 0 until input.width) {
                var sum = Vec3.ZERO
                for (k in -radius..radius) {
                    val sx = (x + k).coerceIn(0, input.width - 1)
                    sum += input.pixel(sx, y) * weights[k + radius]
                }
                horizontal.setPixel(x, y, sum)
            }
        }
        val out = Framebuffer(input.width, input.height)
        for (y in 0 until input.height) {
            for (x in 0 until input.width) {
                var sum = Vec3.ZERO
                for (k in -radius..radius) {
                    val sy = (y + k).coerceIn(0, input.height - 1)
                    sum += horizontal.pixel(x, sy) * weights[k + radius]
                }
                out.setPixel(x, y, sum)
            }
        }
        return out
    }

    /** 2x box downsample (odd sizes drop the last row/column). */
    public fun downsample2x(input: Framebuffer): Framebuffer {
        val w = max(1, input.width / 2)
        val h = max(1, input.height / 2)
        val out = Framebuffer(w, h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var sum = Vec3.ZERO
                var count = 0
                for (dy in 0..1) {
                    for (dx in 0..1) {
                        val sx = x * 2 + dx
                        val sy = y * 2 + dy
                        if (sx < input.width && sy < input.height) {
                            sum += input.pixel(sx, sy)
                            count++
                        }
                    }
                }
                out.setPixel(x, y, sum * (1f / count))
            }
        }
        return out
    }

    /** Bilinear upsample to an exact target size. */
    public fun upsample(
        input: Framebuffer,
        width: Int,
        height: Int,
    ): Framebuffer {
        val out = Framebuffer(width, height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val u = (x + 0.5f) / width * input.width - 0.5f
                val v = (y + 0.5f) / height * input.height - 0.5f
                val x0 = kotlin.math.floor(u).toInt()
                val y0 = kotlin.math.floor(v).toInt()
                val fx = u - x0
                val fy = v - y0

                fun texel(
                    tx: Int,
                    ty: Int,
                ): Vec3 = input.pixel(tx.coerceIn(0, input.width - 1), ty.coerceIn(0, input.height - 1))
                val top = texel(x0, y0).lerp(texel(x0 + 1, y0), fx)
                val bottom = texel(x0, y0 + 1).lerp(texel(x0 + 1, y0 + 1), fx)
                out.setPixel(x, y, top.lerp(bottom, fy))
            }
        }
        return out
    }

    /**
     * Multi-scale bloom: bright-pass, progressive downsample+blur pyramid,
     * additive composite. Softer and wider than the single box blur in PostChain.
     */
    public fun bloomPyramid(
        input: Framebuffer,
        threshold: Float = 1f,
        strength: Float = 0.5f,
        levels: Int = 4,
    ): Framebuffer {
        require(levels in 1..8) { "levels must be in 1..8" }
        var current = Framebuffer(input.width, input.height)
        for (y in 0 until input.height) {
            for (x in 0 until input.width) {
                val c = input.pixel(x, y)
                val luma = luminance(c)
                val excess = max(0f, luma - threshold)
                val scale = if (luma > 0f) excess / luma else 0f
                current.setPixel(x, y, c * scale)
            }
        }
        val out = copyOf(input)
        var levelWeight = strength
        repeat(levels) {
            current = gaussianBlur(downsample2x(current), 1.2f)
            val up = upsample(current, input.width, input.height)
            for (y in 0 until input.height) {
                for (x in 0 until input.width) {
                    out.setPixel(x, y, out.pixel(x, y) + up.pixel(x, y) * levelWeight)
                }
            }
            levelWeight *= 0.7f
        }
        return out
    }

    /**
     * Depth of field: circle of confusion from [depth] (per-pixel distance),
     * gathers a variable-radius disc. Simple gather (no foreground bleed fix).
     */
    public fun depthOfField(
        input: Framebuffer,
        depth: FloatArray,
        focusDistance: Float,
        aperture: Float = 0.5f,
        maxRadius: Int = 8,
    ): Framebuffer {
        require(depth.size == input.width * input.height) { "depth size mismatch" }
        require(focusDistance > 0f && maxRadius in 1..32) { "bad dof parameters" }
        val out = Framebuffer(input.width, input.height)
        for (y in 0 until input.height) {
            for (x in 0 until input.width) {
                val d = depth[y * input.width + x]
                val coc =
                    if (d.isInfinite() || d <= 0f) {
                        1f
                    } else {
                        (abs(d - focusDistance) / max(d, focusDistance) * aperture * 4f).coerceIn(0f, 1f)
                    }
                val radius = (coc * maxRadius).toInt()
                if (radius == 0) {
                    out.setPixel(x, y, input.pixel(x, y))
                    continue
                }
                var sum = Vec3.ZERO
                var count = 0
                for (dy in -radius..radius) {
                    for (dx in -radius..radius) {
                        if (dx * dx + dy * dy > radius * radius) continue
                        val sx = (x + dx).coerceIn(0, input.width - 1)
                        val sy = (y + dy).coerceIn(0, input.height - 1)
                        sum += input.pixel(sx, sy)
                        count++
                    }
                }
                out.setPixel(x, y, sum * (1f / count))
            }
        }
        return out
    }

    /** Motion blur gathering along per-pixel velocity (in pixels/frame). */
    public fun motionBlur(
        input: Framebuffer,
        velocity: Array<Vec2>,
        samples: Int = 8,
        shutterAngle: Float = 0.5f,
    ): Framebuffer {
        require(velocity.size == input.width * input.height) { "velocity size mismatch" }
        require(samples in 2..32) { "samples must be in 2..32" }
        val out = Framebuffer(input.width, input.height)
        for (y in 0 until input.height) {
            for (x in 0 until input.width) {
                val v = velocity[y * input.width + x] * shutterAngle
                if (v.lengthSquared() < 0.25f) {
                    out.setPixel(x, y, input.pixel(x, y))
                    continue
                }
                var sum = Vec3.ZERO
                for (i in 0 until samples) {
                    val t = i.toFloat() / (samples - 1) - 0.5f
                    val sx = (x + (v.x * t).toInt()).coerceIn(0, input.width - 1)
                    val sy = (y + (v.y * t).toInt()).coerceIn(0, input.height - 1)
                    sum += input.pixel(sx, sy)
                }
                out.setPixel(x, y, sum * (1f / samples))
            }
        }
        return out
    }

    /** Radial chromatic aberration: R/B channels sampled at offset radii. */
    public fun chromaticAberration(
        input: Framebuffer,
        strength: Float = 0.004f,
    ): Framebuffer {
        val out = Framebuffer(input.width, input.height)
        val cx = input.width / 2f
        val cy = input.height / 2f
        for (y in 0 until input.height) {
            for (x in 0 until input.width) {
                val dx = x - cx
                val dy = y - cy
                val dist = sqrt(dx * dx + dy * dy) / max(cx, cy)
                val offset = (strength * dist * dist * input.width).toInt()
                val dirX = if (dist > 0f) dx / (dist * max(cx, cy)) else 0f
                val dirY = if (dist > 0f) dy / (dist * max(cx, cy)) else 0f
                val rPos =
                    input.pixel(
                        (x + (dirX * offset).toInt()).coerceIn(0, input.width - 1),
                        (y + (dirY * offset).toInt()).coerceIn(0, input.height - 1),
                    )
                val bPos =
                    input.pixel(
                        (x - (dirX * offset).toInt()).coerceIn(0, input.width - 1),
                        (y - (dirY * offset).toInt()).coerceIn(0, input.height - 1),
                    )
                val center = input.pixel(x, y)
                out.setPixel(x, y, Vec3(rPos.x, center.y, bPos.z))
            }
        }
        return out
    }

    /** Seeded film grain, stronger in shadows. Same seed+frame = same grain. */
    public fun filmGrain(
        input: Framebuffer,
        amount: Float = 0.03f,
        seed: Long = 0L,
    ): Framebuffer {
        val out = Framebuffer(input.width, input.height)
        for (y in 0 until input.height) {
            for (x in 0 until input.width) {
                val c = input.pixel(x, y)
                val noise = Sampler.hash01(seed + (y * input.width + x).toLong() * 2654435761L) - 0.5f
                val shadowWeight = 1f - luminance(c).coerceIn(0f, 1f) * 0.7f
                val grain = noise * amount * shadowWeight
                out.setPixel(x, y, Vec3(c.x + grain, c.y + grain, c.z + grain))
            }
        }
        return out
    }

    /** Unsharp mask sharpening. */
    public fun sharpen(
        input: Framebuffer,
        amount: Float = 0.5f,
    ): Framebuffer {
        val blurred = gaussianBlur(input, 1f)
        val out = Framebuffer(input.width, input.height)
        for (y in 0 until input.height) {
            for (x in 0 until input.width) {
                val c = input.pixel(x, y)
                out.setPixel(x, y, c + (c - blurred.pixel(x, y)) * amount)
            }
        }
        return out
    }

    /**
     * FXAA-lite: blends a pixel toward its neighborhood average proportionally
     * to local luma contrast (edge smoothing without a full FXAA implementation).
     */
    public fun fxaaLite(
        input: Framebuffer,
        strength: Float = 0.75f,
    ): Framebuffer {
        val out = copyOf(input)
        for (y in 1 until input.height - 1) {
            for (x in 1 until input.width - 1) {
                val center = input.pixel(x, y)
                val neighbors =
                    listOf(
                        input.pixel(x - 1, y),
                        input.pixel(x + 1, y),
                        input.pixel(x, y - 1),
                        input.pixel(x, y + 1),
                    )
                val lumas = neighbors.map { luminance(it) } + luminance(center)
                val range = (lumas.max() - lumas.min()).coerceAtLeast(0f)
                val blend = (range * 2f).coerceIn(0f, 1f) * strength * 0.5f
                var average = Vec3.ZERO
                for (n in neighbors) average += n
                average *= 0.25f
                out.setPixel(x, y, center.lerp(average, blend))
            }
        }
        return out
    }

    /** ACES filmic tonemap + exposure + gamma-ish lift, returns display-linear. */
    public fun acesTonemap(
        input: Framebuffer,
        exposure: Float = 1f,
    ): Framebuffer {
        require(exposure > 0f) { "exposure must be positive" }
        val out = Framebuffer(input.width, input.height)
        for (y in 0 until input.height) {
            for (x in 0 until input.width) {
                out.setPixel(x, y, Tonemapper.ACES.map(input.pixel(x, y) * exposure))
            }
        }
        return out
    }

    /** Color grading: lift/gamma/gain wheels + temperature tint. */
    public fun colorGrade(
        input: Framebuffer,
        lift: Vec3 = Vec3.ZERO,
        gamma: Vec3 = Vec3.ONE,
        gain: Vec3 = Vec3.ONE,
        temperature: Float = 0f,
    ): Framebuffer {
        val out = Framebuffer(input.width, input.height)
        val tempTint = Vec3(1f + temperature * 0.1f, 1f, 1f - temperature * 0.1f)
        for (y in 0 until input.height) {
            for (x in 0 until input.width) {
                val c = input.pixel(x, y)

                fun channel(
                    value: Float,
                    l: Float,
                    g: Float,
                    gn: Float,
                    tint: Float,
                ): Float {
                    val lifted = value * gn + l * (1f - value.coerceIn(0f, 1f))
                    val corrected = max(lifted, 0f).pow(1f / max(g, 0.01f))
                    return corrected * tint
                }
                out.setPixel(
                    x,
                    y,
                    Vec3(
                        channel(c.x, lift.x, gamma.x, gain.x, tempTint.x),
                        channel(c.y, lift.y, gamma.y, gain.y, tempTint.y),
                        channel(c.z, lift.z, gamma.z, gain.z, tempTint.z),
                    ),
                )
            }
        }
        return out
    }

    /** Full default chain: bloom pyramid -> grade -> grain -> ACES. */
    public fun fullChain(
        input: Framebuffer,
        exposure: Float = 1f,
        bloomStrength: Float = 0.45f,
        grainAmount: Float = 0.02f,
        frameSeed: Long = 0L,
    ): Framebuffer {
        var current = bloomPyramid(input, strength = bloomStrength)
        current = colorGrade(current)
        if (grainAmount > 0f) current = filmGrain(current, grainAmount, frameSeed)
        return acesTonemap(current, exposure)
    }
}

/** Depth+velocity buffers captured alongside color for post passes. */
public class GBuffer(
    public val width: Int,
    public val height: Int,
) {
    public val depth: FloatArray = FloatArray(width * height) { Float.POSITIVE_INFINITY }
    public val normals: Array<Vec3> = Array(width * height) { Vec3.ZERO }
    public val velocity: Array<Vec2> = Array(width * height) { Vec2.ZERO }

    public fun set(
        x: Int,
        y: Int,
        hitDepth: Float,
        normal: Vec3,
        pixelVelocity: Vec2 = Vec2.ZERO,
    ) {
        val i = y * width + x
        depth[i] = hitDepth
        normals[i] = normal
        velocity[i] = pixelVelocity
    }

    /** SSAO approximation from depth+normal buffers (hemisphere sample compare). */
    public fun ssao(
        radiusPixels: Int = 4,
        bias: Float = 0.02f,
        samples: Int = 12,
    ): FloatArray {
        require(radiusPixels in 1..16 && samples in 1..64) { "bad ssao parameters" }
        val out = FloatArray(width * height) { 1f }
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val centerDepth = depth[i]
                if (centerDepth.isInfinite()) continue
                var occluded = 0f
                for (s in 0 until samples) {
                    val angle = s.toFloat() / samples * 2f * Math.PI.toFloat()
                    val dist = radiusPixels * (0.35f + 0.65f * Sampler.hash01(i.toLong() * 31 + s))
                    val sx = (x + (kotlin.math.cos(angle) * dist).toInt()).coerceIn(0, width - 1)
                    val sy = (y + (kotlin.math.sin(angle) * dist).toInt()).coerceIn(0, height - 1)
                    val sampleDepth = depth[sy * width + sx]
                    val depthDifference = centerDepth - sampleDepth
                    if (depthDifference > bias && depthDifference < 20f) {
                        occluded += 1f / (1f + depthDifference * 0.25f)
                    }
                }
                out[i] = (1f - occluded / samples * 0.85f).coerceIn(0f, 1f)
            }
        }
        return out
    }
}
