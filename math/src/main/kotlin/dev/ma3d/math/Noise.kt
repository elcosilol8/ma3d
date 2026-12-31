package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Deterministic random number generators. Every generator is a pure function
 * of its seed and call count: same seed, same stream, on every platform.
 */
public interface RandomSource {
    public fun nextLong(): Long

    public fun nextInt(): Int = (nextLong() ushr 32).toInt()

    public fun nextInt(bound: Int): Int {
        require(bound > 0) { "bound must be positive" }
        val mask = bound - 1
        if (bound and mask == 0) return nextInt() and mask
        var bits = nextInt() ushr 1
        var value = bits % bound
        while (bits - value + mask < 0) {
            bits = nextInt() ushr 1
            value = bits % bound
        }
        return value
    }

    public fun nextInt(
        from: Int,
        until: Int,
    ): Int {
        require(until > from) { "until must be > from" }
        return from + nextInt(until - from)
    }

    /** Uniform double in [0, 1) with 53 bits of precision. */
    public fun nextDouble(): Double = (nextLong() ushr 11).toDouble() * (1.0 / (1L shl 53))

    public fun nextFloat(): Float = (nextLong() ushr 40).toFloat() * (1.0f / (1 shl 24))

    public fun nextBoolean(): Boolean = nextLong() < 0

    public fun nextDouble(
        from: Double,
        until: Double,
    ): Double = from + nextDouble() * (until - from)

    public fun nextFloat(
        from: Float,
        until: Float,
    ): Float = from + nextFloat() * (until - from)

    /** Standard normal via Box-Muller (one value per call, deterministic). */
    public fun nextGaussian(): Double {
        var u1 = nextDouble()
        if (u1 < 1e-300) u1 = 1e-300
        val u2 = nextDouble()
        return sqrt(-2.0 * kotlin.math.ln(u1)) * kotlin.math.cos(2.0 * Math.PI * u2)
    }

    public fun nextUnitVec3(): Vec3 {
        val z = nextFloat(-1f, 1f)
        val theta = nextFloat(0f, MathKit.TAU)
        val r = sqrt(maxOf(0f, 1f - z * z))
        return Vec3(r * kotlin.math.cos(theta), r * kotlin.math.sin(theta), z)
    }

    public fun <T> shuffle(items: MutableList<T>) {
        for (i in items.size - 1 downTo 1) {
            val j = nextInt(i + 1)
            val tmp = items[i]
            items[i] = items[j]
            items[j] = tmp
        }
    }

    public fun <T> choice(items: List<T>): T {
        require(items.isNotEmpty()) { "choice needs a non-empty list" }
        return items[nextInt(items.size)]
    }

    public fun fillBytes(bytes: ByteArray) {
        var i = 0
        while (i < bytes.size) {
            var value = nextLong()
            var count = 0
            while (count < 8 && i < bytes.size) {
                bytes[i] = (value and 0xFF).toByte()
                value = value ushr 8
                i++
                count++
            }
        }
    }
}

/** SplitMix64: tiny, fast, excellent for seeding other generators. */
public class SplitMix64(
    seed: Long,
) : RandomSource {
    private var state: Long = seed

    override fun nextLong(): Long {
        state += -7046029254386353131L
        var z = state
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }

    public companion object {
        public fun mix(seed: Long): Long = SplitMix64(seed).nextLong()
    }
}

/** xoshiro256** with a 256-bit state seeded through SplitMix64. */
public class Xoshiro256(
    seed: Long,
) : RandomSource {
    private val s: LongArray = LongArray(4)

    init {
        val seeder = SplitMix64(seed)
        for (i in 0..3) s[i] = seeder.nextLong()
    }

    private fun rotl(
        x: Long,
        k: Int,
    ): Long = (x shl k) or (x ushr (64 - k))

    override fun nextLong(): Long {
        val result = rotl(s[1] * 5, 7) * 9
        val t = s[1] shl 17
        s[2] = s[2] xor s[0]
        s[3] = s[3] xor s[1]
        s[1] = s[1] xor s[2]
        s[0] = s[0] xor s[3]
        s[2] = s[2] xor t
        s[3] = rotl(s[3], 45)
        return result
    }
}

/** PCG32 (XSL RR 128/64 truncated to the classic 64/32 form). */
public class Pcg32(
    seed: Long,
    stream: Long = 54L,
) : RandomSource {
    private var state: Long = 0L
    private val increment: Long = (stream shl 1) or 1L

    init {
        nextInt32()
        state += seed
        nextInt32()
    }

    private fun nextInt32(): Int {
        val old = state
        state = old * 6364136223846793005L + increment
        val xorshifted = (((old ushr 18) xor old) ushr 27).toInt()
        val rot = (old ushr 59).toInt()
        return (xorshifted ushr rot) or (xorshifted shl ((-rot) and 31))
    }

    override fun nextLong(): Long {
        val high = nextInt32().toLong() and 0xFFFFFFFFL
        val low = nextInt32().toLong() and 0xFFFFFFFFL
        return (high shl 32) or low
    }

    override fun nextInt(): Int = nextInt32()
}

/** Integer lattice hashing shared by value/Perlin noise (deterministic, seedable). */
public object LatticeHash {
    public fun hash2(
        seed: Long,
        x: Int,
        y: Int,
    ): Long {
        var h = seed + x.toLong() * -7046029254386353131L + y.toLong() * -4658895280553007687L
        h = (h xor (h ushr 30)) * -7723592293110705685L
        h = (h xor (h ushr 27)) * -4658895280553007687L
        return h xor (h ushr 31)
    }

    public fun hash3(
        seed: Long,
        x: Int,
        y: Int,
        z: Int,
    ): Long {
        var h =
            seed + x.toLong() * -7046029254386353131L +
                y.toLong() * -4658895280553007687L + z.toLong() * -7723592293110705685L
        h = (h xor (h ushr 30)) * -4658895280553007687L
        h = (h xor (h ushr 27)) * -7723592293110705685L
        return h xor (h ushr 31)
    }

    /** Hash mapped to [0, 1). */
    public fun unit2(
        seed: Long,
        x: Int,
        y: Int,
    ): Float = ((hash2(seed, x, y) ushr 40).toFloat()) * (1.0f / (1 shl 24))

    public fun unit3(
        seed: Long,
        x: Int,
        y: Int,
        z: Int,
    ): Float = ((hash3(seed, x, y, z) ushr 40).toFloat()) * (1.0f / (1 shl 24))
}

private fun fade(t: Float): Float = t * t * t * (t * (t * 6f - 15f) + 10f)

private fun lerpF(
    a: Float,
    b: Float,
    t: Float,
): Float = a + (b - a) * t

/** Classic Perlin gradient noise in 2D and 3D, output roughly in [-1, 1]. */
public class PerlinNoise(
    public val seed: Long = 0L,
) {
    private val permutation: IntArray = IntArray(512)

    init {
        val p = IntArray(256) { it }
        val rng = SplitMix64(seed)
        for (i in 255 downTo 1) {
            val j = rng.nextInt(i + 1)
            val tmp = p[i]
            p[i] = p[j]
            p[j] = tmp
        }
        for (i in 0 until 512) permutation[i] = p[i and 255]
    }

    private fun grad2(
        hash: Int,
        x: Float,
        y: Float,
    ): Float =
        when (hash and 7) {
            0 -> x + y
            1 -> x - y
            2 -> -x + y
            3 -> -x - y
            4 -> x
            5 -> -x
            6 -> y
            else -> -y
        }

    public fun noise2(
        x: Float,
        y: Float,
    ): Float {
        val xi = floor(x).toInt()
        val yi = floor(y).toInt()
        val xf = x - xi
        val yf = y - yi
        val u = fade(xf)
        val v = fade(yf)
        val aa = permutation[(permutation[xi and 255] + yi) and 255]
        val ab = permutation[(permutation[xi and 255] + yi + 1) and 255]
        val ba = permutation[(permutation[(xi + 1) and 255] + yi) and 255]
        val bb = permutation[(permutation[(xi + 1) and 255] + yi + 1) and 255]
        val x1 = lerpF(grad2(aa, xf, yf), grad2(ba, xf - 1f, yf), u)
        val x2 = lerpF(grad2(ab, xf, yf - 1f), grad2(bb, xf - 1f, yf - 1f), u)
        return lerpF(x1, x2, v) * 0.7071f
    }

    private fun grad3(
        hash: Int,
        x: Float,
        y: Float,
        z: Float,
    ): Float {
        val h = hash and 15
        val u = if (h < 8) x else y
        val v =
            if (h < 4) {
                y
            } else if (h == 12 || h == 14) {
                x
            } else {
                z
            }
        return (if (h and 1 == 0) u else -u) + (if (h and 2 == 0) v else -v)
    }

    public fun noise3(
        x: Float,
        y: Float,
        z: Float,
    ): Float {
        val xi = floor(x).toInt()
        val yi = floor(y).toInt()
        val zi = floor(z).toInt()
        val xf = x - xi
        val yf = y - yi
        val zf = z - zi
        val u = fade(xf)
        val v = fade(yf)
        val w = fade(zf)
        val x0 = xi and 255
        val x1 = (xi + 1) and 255
        val aaa = permutation[(permutation[(permutation[x0] + yi) and 255] + zi) and 255]
        val aba = permutation[(permutation[(permutation[x0] + yi + 1) and 255] + zi) and 255]
        val aab = permutation[(permutation[(permutation[x0] + yi) and 255] + zi + 1) and 255]
        val abb = permutation[(permutation[(permutation[x0] + yi + 1) and 255] + zi + 1) and 255]
        val baa = permutation[(permutation[(permutation[x1] + yi) and 255] + zi) and 255]
        val bba = permutation[(permutation[(permutation[x1] + yi + 1) and 255] + zi) and 255]
        val bab = permutation[(permutation[(permutation[x1] + yi) and 255] + zi + 1) and 255]
        val bbb = permutation[(permutation[(permutation[x1] + yi + 1) and 255] + zi + 1) and 255]
        val x00 = lerpF(grad3(aaa, xf, yf, zf), grad3(baa, xf - 1f, yf, zf), u)
        val x10 = lerpF(grad3(aba, xf, yf - 1f, zf), grad3(bba, xf - 1f, yf - 1f, zf), u)
        val x01 = lerpF(grad3(aab, xf, yf, zf - 1f), grad3(bab, xf - 1f, yf, zf - 1f), u)
        val x11 = lerpF(grad3(abb, xf, yf - 1f, zf - 1f), grad3(bbb, xf - 1f, yf - 1f, zf - 1f), u)
        return lerpF(lerpF(x00, x10, v), lerpF(x01, x11, v), w)
    }

    /** Fractal Brownian motion over [noise2]. */
    public fun fbm2(
        x: Float,
        y: Float,
        octaves: Int = 5,
        lacunarity: Float = 2f,
        gain: Float = 0.5f,
    ): Float {
        require(octaves >= 1) { "octaves must be >= 1" }
        var sum = 0f
        var amplitude = 1f
        var frequency = 1f
        var normalization = 0f
        repeat(octaves) {
            sum += amplitude * noise2(x * frequency, y * frequency)
            normalization += amplitude
            amplitude *= gain
            frequency *= lacunarity
        }
        return sum / normalization
    }

    public fun fbm3(
        x: Float,
        y: Float,
        z: Float,
        octaves: Int = 5,
        lacunarity: Float = 2f,
        gain: Float = 0.5f,
    ): Float {
        require(octaves >= 1) { "octaves must be >= 1" }
        var sum = 0f
        var amplitude = 1f
        var frequency = 1f
        var normalization = 0f
        repeat(octaves) {
            sum += amplitude * noise3(x * frequency, y * frequency, z * frequency)
            normalization += amplitude
            amplitude *= gain
            frequency *= lacunarity
        }
        return sum / normalization
    }

    /** Ridged multifractal: sharp crests where the base noise crosses zero. */
    public fun ridged2(
        x: Float,
        y: Float,
        octaves: Int = 5,
    ): Float {
        require(octaves >= 1) { "octaves must be >= 1" }
        var sum = 0f
        var amplitude = 0.5f
        var frequency = 1f
        var normalization = 0f
        repeat(octaves) {
            val n = 1f - abs(noise2(x * frequency, y * frequency))
            sum += amplitude * n * n
            normalization += amplitude
            amplitude *= 0.5f
            frequency *= 2f
        }
        return sum / normalization
    }

    /** Turbulence: sum of absolute octaves, in [0, 1]. */
    public fun turbulence2(
        x: Float,
        y: Float,
        octaves: Int = 5,
    ): Float {
        require(octaves >= 1) { "octaves must be >= 1" }
        var sum = 0f
        var amplitude = 1f
        var frequency = 1f
        var normalization = 0f
        repeat(octaves) {
            sum += amplitude * abs(noise2(x * frequency, y * frequency))
            normalization += amplitude
            amplitude *= 0.5f
            frequency *= 2f
        }
        return sum / normalization
    }
}

/** Simplex noise 2D/3D (Gustavson-style), output roughly in [-1, 1]. */
public class SimplexNoise(
    public val seed: Long = 0L,
) {
    private val permutation: IntArray = IntArray(512)
    private val permMod12: IntArray = IntArray(512)

    init {
        val p = IntArray(256) { it }
        val rng = SplitMix64(seed)
        for (i in 255 downTo 1) {
            val j = rng.nextInt(i + 1)
            val tmp = p[i]
            p[i] = p[j]
            p[j] = tmp
        }
        for (i in 0 until 512) {
            permutation[i] = p[i and 255]
            permMod12[i] = permutation[i] % 12
        }
    }

    public fun noise2(
        xin: Float,
        yin: Float,
    ): Float {
        val f2 = 0.5f * (sqrt(3f) - 1f)
        val g2 = (3f - sqrt(3f)) / 6f
        val s = (xin + yin) * f2
        val i = floor(xin + s).toInt()
        val j = floor(yin + s).toInt()
        val t = (i + j) * g2
        val x0 = xin - (i - t)
        val y0 = yin - (j - t)
        val i1 = if (x0 > y0) 1 else 0
        val j1 = if (x0 > y0) 0 else 1
        val x1 = x0 - i1 + g2
        val y1 = y0 - j1 + g2
        val x2 = x0 - 1f + 2f * g2
        val y2 = y0 - 1f + 2f * g2
        val ii = i and 255
        val jj = j and 255
        var n = 0f
        var t0 = 0.5f - x0 * x0 - y0 * y0
        if (t0 >= 0f) {
            val g = GRAD3[permMod12[ii + permutation[jj]]]
            t0 *= t0
            n += t0 * t0 * (g[0] * x0 + g[1] * y0)
        }
        var t1 = 0.5f - x1 * x1 - y1 * y1
        if (t1 >= 0f) {
            val g = GRAD3[permMod12[ii + i1 + permutation[jj + j1]]]
            t1 *= t1
            n += t1 * t1 * (g[0] * x1 + g[1] * y1)
        }
        var t2 = 0.5f - x2 * x2 - y2 * y2
        if (t2 >= 0f) {
            val g = GRAD3[permMod12[ii + 1 + permutation[jj + 1]]]
            t2 *= t2
            n += t2 * t2 * (g[0] * x2 + g[1] * y2)
        }
        return 70f * n
    }

    public fun noise3(
        xin: Float,
        yin: Float,
        zin: Float,
    ): Float {
        val f3 = 1f / 3f
        val g3 = 1f / 6f
        val s = (xin + yin + zin) * f3
        val i = floor(xin + s).toInt()
        val j = floor(yin + s).toInt()
        val k = floor(zin + s).toInt()
        val t = (i + j + k) * g3
        val x0 = xin - (i - t)
        val y0 = yin - (j - t)
        val z0 = zin - (k - t)
        val i1: Int
        val j1: Int
        val k1: Int
        val i2: Int
        val j2: Int
        val k2: Int
        if (x0 >= y0) {
            if (y0 >= z0) {
                i1 = 1
                j1 = 0
                k1 = 0
                i2 = 1
                j2 = 1
                k2 = 0
            } else if (x0 >= z0) {
                i1 = 1
                j1 = 0
                k1 = 0
                i2 = 1
                j2 = 0
                k2 = 1
            } else {
                i1 = 0
                j1 = 0
                k1 = 1
                i2 = 1
                j2 = 0
                k2 = 1
            }
        } else {
            if (y0 < z0) {
                i1 = 0
                j1 = 0
                k1 = 1
                i2 = 0
                j2 = 1
                k2 = 1
            } else if (x0 < z0) {
                i1 = 0
                j1 = 1
                k1 = 0
                i2 = 0
                j2 = 1
                k2 = 1
            } else {
                i1 = 0
                j1 = 1
                k1 = 0
                i2 = 1
                j2 = 1
                k2 = 0
            }
        }
        val x1 = x0 - i1 + g3
        val y1 = y0 - j1 + g3
        val z1 = z0 - k1 + g3
        val x2 = x0 - i2 + 2f * g3
        val y2 = y0 - j2 + 2f * g3
        val z2 = z0 - k2 + 2f * g3
        val x3 = x0 - 1f + 3f * g3
        val y3 = y0 - 1f + 3f * g3
        val z3 = z0 - 1f + 3f * g3
        val ii = i and 255
        val jj = j and 255
        val kk = k and 255
        var n = 0f
        var t0 = 0.6f - x0 * x0 - y0 * y0 - z0 * z0
        if (t0 >= 0f) {
            val g = GRAD3[permMod12[ii + permutation[jj + permutation[kk]]]]
            t0 *= t0
            n += t0 * t0 * (g[0] * x0 + g[1] * y0 + g[2] * z0)
        }
        var t1 = 0.6f - x1 * x1 - y1 * y1 - z1 * z1
        if (t1 >= 0f) {
            val g = GRAD3[permMod12[ii + i1 + permutation[jj + j1 + permutation[kk + k1]]]]
            t1 *= t1
            n += t1 * t1 * (g[0] * x1 + g[1] * y1 + g[2] * z1)
        }
        var t2 = 0.6f - x2 * x2 - y2 * y2 - z2 * z2
        if (t2 >= 0f) {
            val g = GRAD3[permMod12[ii + i2 + permutation[jj + j2 + permutation[kk + k2]]]]
            t2 *= t2
            n += t2 * t2 * (g[0] * x2 + g[1] * y2 + g[2] * z2)
        }
        var t3 = 0.6f - x3 * x3 - y3 * y3 - z3 * z3
        if (t3 >= 0f) {
            val g = GRAD3[permMod12[ii + 1 + permutation[jj + 1 + permutation[kk + 1]]]]
            t3 *= t3
            n += t3 * t3 * (g[0] * x3 + g[1] * y3 + g[2] * z3)
        }
        return 32f * n
    }

    public fun fbm2(
        x: Float,
        y: Float,
        octaves: Int = 5,
        lacunarity: Float = 2f,
        gain: Float = 0.5f,
    ): Float {
        require(octaves >= 1) { "octaves must be >= 1" }
        var sum = 0f
        var amplitude = 1f
        var frequency = 1f
        var normalization = 0f
        repeat(octaves) {
            sum += amplitude * noise2(x * frequency, y * frequency)
            normalization += amplitude
            amplitude *= gain
            frequency *= lacunarity
        }
        return sum / normalization
    }

    private companion object {
        private val GRAD3: Array<FloatArray> =
            arrayOf(
                floatArrayOf(1f, 1f, 0f),
                floatArrayOf(-1f, 1f, 0f),
                floatArrayOf(1f, -1f, 0f),
                floatArrayOf(-1f, -1f, 0f),
                floatArrayOf(1f, 0f, 1f),
                floatArrayOf(-1f, 0f, 1f),
                floatArrayOf(1f, 0f, -1f),
                floatArrayOf(-1f, 0f, -1f),
                floatArrayOf(0f, 1f, 1f),
                floatArrayOf(0f, -1f, 1f),
                floatArrayOf(0f, 1f, -1f),
                floatArrayOf(0f, -1f, -1f),
            )
    }
}

/** Value noise: smooth interpolation of hashed lattice values, output in [0, 1]. */
public class ValueNoise(
    public val seed: Long = 0L,
) {
    public fun noise2(
        x: Float,
        y: Float,
    ): Float {
        val xi = floor(x).toInt()
        val yi = floor(y).toInt()
        val xf = x - xi
        val yf = y - yi
        val u = fade(xf)
        val v = fade(yf)
        val a = LatticeHash.unit2(seed, xi, yi)
        val b = LatticeHash.unit2(seed, xi + 1, yi)
        val c = LatticeHash.unit2(seed, xi, yi + 1)
        val d = LatticeHash.unit2(seed, xi + 1, yi + 1)
        return lerpF(lerpF(a, b, u), lerpF(c, d, u), v)
    }

    public fun noise3(
        x: Float,
        y: Float,
        z: Float,
    ): Float {
        val xi = floor(x).toInt()
        val yi = floor(y).toInt()
        val zi = floor(z).toInt()
        val xf = x - xi
        val yf = y - yi
        val zf = z - zi
        val u = fade(xf)
        val v = fade(yf)
        val w = fade(zf)

        fun corner(
            dx: Int,
            dy: Int,
            dz: Int,
        ): Float = LatticeHash.unit3(seed, xi + dx, yi + dy, zi + dz)
        val x00 = lerpF(corner(0, 0, 0), corner(1, 0, 0), u)
        val x10 = lerpF(corner(0, 1, 0), corner(1, 1, 0), u)
        val x01 = lerpF(corner(0, 0, 1), corner(1, 0, 1), u)
        val x11 = lerpF(corner(0, 1, 1), corner(1, 1, 1), u)
        return lerpF(lerpF(x00, x10, v), lerpF(x01, x11, v), w)
    }

    public fun fbm2(
        x: Float,
        y: Float,
        octaves: Int = 5,
    ): Float {
        require(octaves >= 1) { "octaves must be >= 1" }
        var sum = 0f
        var amplitude = 1f
        var frequency = 1f
        var normalization = 0f
        repeat(octaves) {
            sum += amplitude * noise2(x * frequency, y * frequency)
            normalization += amplitude
            amplitude *= 0.5f
            frequency *= 2f
        }
        return sum / normalization
    }
}

/** Cellular (Worley) noise: distances to the nearest feature points. */
public class CellularNoise(
    public val seed: Long = 0L,
) {
    /** Returns (F1, F2): distances to nearest and second-nearest feature points. */
    public fun distances2(
        x: Float,
        y: Float,
    ): Pair<Float, Float> {
        val xi = floor(x).toInt()
        val yi = floor(y).toInt()
        var f1 = Float.MAX_VALUE
        var f2 = Float.MAX_VALUE
        for (dy in -1..1) {
            for (dx in -1..1) {
                val cellX = xi + dx
                val cellY = yi + dy
                val px = cellX + LatticeHash.unit2(seed, cellX, cellY)
                val py = cellY + LatticeHash.unit2(seed xor 0x5DEECE66DL, cellX, cellY)
                val distX = px - x
                val distY = py - y
                val dist = sqrt(distX * distX + distY * distY)
                if (dist < f1) {
                    f2 = f1
                    f1 = dist
                } else if (dist < f2) {
                    f2 = dist
                }
            }
        }
        return f1 to f2
    }

    public fun f1(
        x: Float,
        y: Float,
    ): Float = distances2(x, y).first

    /** Edge intensity F2 - F1: near zero at cell borders. */
    public fun edge(
        x: Float,
        y: Float,
    ): Float {
        val (f1, f2) = distances2(x, y)
        return f2 - f1
    }

    /** Stable id of the nearest cell, for per-cell coloring. */
    public fun cellId(
        x: Float,
        y: Float,
    ): Long {
        val xi = floor(x).toInt()
        val yi = floor(y).toInt()
        var best = Float.MAX_VALUE
        var bestId = 0L
        for (dy in -1..1) {
            for (dx in -1..1) {
                val cellX = xi + dx
                val cellY = yi + dy
                val px = cellX + LatticeHash.unit2(seed, cellX, cellY)
                val py = cellY + LatticeHash.unit2(seed xor 0x5DEECE66DL, cellX, cellY)
                val distX = px - x
                val distY = py - y
                val dist = distX * distX + distY * distY
                if (dist < best) {
                    best = dist
                    bestId = LatticeHash.hash2(seed, cellX, cellY)
                }
            }
        }
        return bestId
    }
}

/** Domain-warped fbm (Inigo Quilez style) built on Perlin noise. */
public class WarpedNoise(
    public val seed: Long = 0L,
) {
    private val perlin: PerlinNoise = PerlinNoise(seed)

    public fun warp2(
        x: Float,
        y: Float,
        strength: Float = 4f,
        octaves: Int = 5,
    ): Float {
        val qx = perlin.fbm2(x, y, octaves)
        val qy = perlin.fbm2(x + 5.2f, y + 1.3f, octaves)
        val rx = perlin.fbm2(x + strength * qx + 1.7f, y + strength * qy + 9.2f, octaves)
        val ry = perlin.fbm2(x + strength * qx + 8.3f, y + strength * qy + 2.8f, octaves)
        return perlin.fbm2(x + strength * rx, y + strength * ry, octaves)
    }
}
