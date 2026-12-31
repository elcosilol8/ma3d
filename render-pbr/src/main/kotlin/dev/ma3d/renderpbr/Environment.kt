package dev.ma3d.renderpbr

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Deterministic value-noise / fBm used by procedural textures and terrain. */
public object Noise {
    private fun hash2(
        ix: Int,
        iy: Int,
        seed: Long,
    ): Float {
        var z = seed + ix.toLong() * -7046029254386353131L + iy.toLong() * -4658895280553007687L
        z = (z xor (z ushr 30)) * -7723592293110705685L
        z = (z xor (z ushr 27)) * -4658895280553007687L
        z = z xor (z ushr 31)
        return ((z ushr 40) and 0xFFFFFF).toFloat() / 0x1000000.toFloat()
    }

    private fun smooth(t: Float): Float = t * t * (3f - 2f * t)

    /** Value noise in [0,1], C1-continuous, tileable when [period] > 0. */
    public fun value2(
        x: Float,
        y: Float,
        seed: Long = 0L,
        period: Int = 0,
    ): Float {
        val ix = floor(x).toInt()
        val iy = floor(y).toInt()
        val fx = x - ix
        val fy = y - iy

        fun wrap(v: Int): Int = if (period > 0) ((v % period) + period) % period else v
        val v00 = hash2(wrap(ix), wrap(iy), seed)
        val v10 = hash2(wrap(ix + 1), wrap(iy), seed)
        val v01 = hash2(wrap(ix), wrap(iy + 1), seed)
        val v11 = hash2(wrap(ix + 1), wrap(iy + 1), seed)
        val sx = smooth(fx)
        val sy = smooth(fy)
        return (v00 * (1f - sx) + v10 * sx) * (1f - sy) + (v01 * (1f - sx) + v11 * sx) * sy
    }

    /** Fractal Brownian motion in [0,1] (normalized by amplitude sum). */
    public fun fbm2(
        x: Float,
        y: Float,
        octaves: Int = 5,
        lacunarity: Float = 2f,
        gain: Float = 0.5f,
        seed: Long = 0L,
    ): Float {
        require(octaves in 1..12) { "octaves must be in 1..12" }
        var amplitude = 1f
        var frequency = 1f
        var sum = 0f
        var norm = 0f
        for (octave in 0 until octaves) {
            sum += amplitude * value2(x * frequency, y * frequency, seed + octave * 101L)
            norm += amplitude
            amplitude *= gain
            frequency *= lacunarity
        }
        return sum / norm
    }

    /** Ridged multifractal in [0,1]: sharp mountain ridges. */
    public fun ridged2(
        x: Float,
        y: Float,
        octaves: Int = 5,
        seed: Long = 0L,
    ): Float {
        var amplitude = 0.5f
        var frequency = 1f
        var sum = 0f
        var norm = 0f
        for (octave in 0 until octaves) {
            val n = 1f - abs(2f * value2(x * frequency, y * frequency, seed + octave * 57L) - 1f)
            sum += amplitude * n * n
            norm += amplitude
            amplitude *= 0.5f
            frequency *= 2f
        }
        return (sum / norm).coerceIn(0f, 1f)
    }

    /** Worley/cellular F1 distance in cell units (for cracks, scales, foam). */
    public fun worley2(
        x: Float,
        y: Float,
        seed: Long = 0L,
    ): Float {
        val ix = floor(x).toInt()
        val iy = floor(y).toInt()
        var best = Float.POSITIVE_INFINITY
        for (dy in -1..1) {
            for (dx in -1..1) {
                val cx = ix + dx
                val cy = iy + dy
                val px = cx + hash2(cx, cy, seed)
                val py = cy + hash2(cx, cy, seed + 999L)
                val ddx = px - x
                val ddy = py - y
                best = min(best, ddx * ddx + ddy * ddy)
            }
        }
        return sqrt(best)
    }
}

/** Procedural texture generators producing linear-space RGB float images. */
public object ProceduralTextures {
    /** Checkerboard with optional soft edges. */
    public fun checker(
        size: Int,
        cells: Int,
        a: Color,
        b: Color,
    ): FloatArray {
        require(size > 0 && cells > 0) { "size/cells must be positive" }
        val out = FloatArray(size * size * 3)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val cx = x * cells / size
                val cy = y * cells / size
                val color = if ((cx + cy) % 2 == 0) a else b
                val i = (y * size + x) * 3
                out[i] = color.r
                out[i + 1] = color.g
                out[i + 2] = color.b
            }
        }
        return out
    }

    /** fBm marble: sine bands warped by noise. */
    public fun marble(
        size: Int,
        scale: Float = 4f,
        seed: Long = 7L,
    ): FloatArray {
        val out = FloatArray(size * size * 3)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val u = x.toFloat() / size * scale
                val v = y.toFloat() / size * scale
                val warp = Noise.fbm2(u, v, 5, seed = seed) * 6f
                val band = 0.5f + 0.5f * sin((u + warp) * Math.PI.toFloat())
                val value = band.pow(1.5f)
                val i = (y * size + x) * 3
                out[i] = value * 0.92f
                out[i + 1] = value * 0.94f
                out[i + 2] = value
            }
        }
        return out
    }

    /** Wood rings around a center, warped by fBm. */
    public fun wood(
        size: Int,
        rings: Float = 12f,
        seed: Long = 3L,
    ): FloatArray {
        val out = FloatArray(size * size * 3)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val u = x.toFloat() / size - 0.5f
                val v = y.toFloat() / size - 0.5f
                val dist = sqrt(u * u + v * v)
                val warp = Noise.fbm2(u * 6f, v * 6f, 4, seed = seed) * 0.08f
                val ring = 0.5f + 0.5f * sin((dist + warp) * rings * 2f * Math.PI.toFloat())
                val light = Color(0.72f, 0.50f, 0.28f)
                val dark = Color(0.42f, 0.26f, 0.13f)
                val color = dark.lerp(light, ring)
                val i = (y * size + x) * 3
                out[i] = color.r
                out[i + 1] = color.g
                out[i + 2] = color.b
            }
        }
        return out
    }

    /** Brick pattern with mortar lines; rows offset by half a brick. */
    public fun brick(
        size: Int,
        bricksX: Int = 6,
        bricksY: Int = 12,
        brickColor: Color = Color(0.55f, 0.22f, 0.16f),
        mortarColor: Color = Color(0.75f, 0.72f, 0.68f),
        seed: Long = 5L,
    ): FloatArray {
        val out = FloatArray(size * size * 3)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val v = y.toFloat() / size * bricksY
                val row = floor(v).toInt()
                val offset = if (row % 2 == 0) 0f else 0.5f
                val u = x.toFloat() / size * bricksX + offset
                val fu = u - floor(u)
                val fv = v - floor(v)
                val mortar = fu < 0.04f || fu > 0.96f || fv < 0.08f || fv > 0.92f
                val variation = 0.85f + 0.3f * Noise.value2(floor(u), row.toFloat(), seed)
                val color =
                    if (mortar) {
                        mortarColor
                    } else {
                        Color(
                            (brickColor.r * variation).coerceAtMost(1f),
                            (brickColor.g * variation).coerceAtMost(1f),
                            (brickColor.b * variation).coerceAtMost(1f),
                        )
                    }
                val i = (y * size + x) * 3
                out[i] = color.r
                out[i + 1] = color.g
                out[i + 2] = color.b
            }
        }
        return out
    }

    /** Tangent-space normal map from a height function (central differences). */
    public fun normalFromHeight(
        size: Int,
        strength: Float,
        height: (Float, Float) -> Float,
    ): FloatArray {
        val out = FloatArray(size * size * 3)
        val eps = 1f / size
        for (y in 0 until size) {
            for (x in 0 until size) {
                val u = x.toFloat() / size
                val v = y.toFloat() / size
                val dx = (height(u + eps, v) - height(u - eps, v)) * strength
                val dy = (height(u, v + eps) - height(u, v - eps)) * strength
                val normal = Vec3(-dx, -dy, 1f).normalized()
                val i = (y * size + x) * 3
                out[i] = normal.x * 0.5f + 0.5f
                out[i + 1] = normal.y * 0.5f + 0.5f
                out[i + 2] = normal.z * 0.5f + 0.5f
            }
        }
        return out
    }

    /** Bilinear sample of an RGB float texture with wrap addressing. */
    public fun sample(
        texture: FloatArray,
        size: Int,
        u: Float,
        v: Float,
    ): Vec3 {
        require(texture.size == size * size * 3) { "texture size mismatch" }
        val x = (u - floor(u)) * size - 0.5f
        val y = (v - floor(v)) * size - 0.5f
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        val fx = x - x0
        val fy = y - y0

        fun texel(
            tx: Int,
            ty: Int,
        ): Vec3 {
            val wx = ((tx % size) + size) % size
            val wy = ((ty % size) + size) % size
            val i = (wy * size + wx) * 3
            return Vec3(texture[i], texture[i + 1], texture[i + 2])
        }
        val top = texel(x0, y0).lerp(texel(x0 + 1, y0), fx)
        val bottom = texel(x0, y0 + 1).lerp(texel(x0 + 1, y0 + 1), fx)
        return top.lerp(bottom, fy)
    }
}

/**
 * Heightmap terrain: bilinear height/normal queries, slope-based splat weights,
 * triangle mesh generation at a chosen LOD step, and ray marching intersection
 * (fixed-step + bisection refinement) usable as a scene primitive source.
 */
public class HeightmapTerrain(
    public val resolution: Int,
    heights: FloatArray,
    public val worldSize: Float = 100f,
    public val heightScale: Float = 10f,
) {
    private val data: FloatArray = heights.copyOf()

    init {
        require(resolution >= 2) { "resolution must be >= 2" }
        require(heights.size == resolution * resolution) { "height count mismatch" }
        require(worldSize > 0f && heightScale > 0f) { "worldSize/heightScale must be positive" }
    }

    /** Height at normalized [u], [v] in [0,1], bilinear, in world units. */
    public fun heightAtUv(
        u: Float,
        v: Float,
    ): Float {
        val x = u.coerceIn(0f, 1f) * (resolution - 1)
        val y = v.coerceIn(0f, 1f) * (resolution - 1)
        val x0 = floor(x).toInt().coerceAtMost(resolution - 2)
        val y0 = floor(y).toInt().coerceAtMost(resolution - 2)
        val fx = x - x0
        val fy = y - y0

        fun h(
            tx: Int,
            ty: Int,
        ): Float = data[ty * resolution + tx]
        val top = h(x0, y0) * (1f - fx) + h(x0 + 1, y0) * fx
        val bottom = h(x0, y0 + 1) * (1f - fx) + h(x0 + 1, y0 + 1) * fx
        return (top * (1f - fy) + bottom * fy) * heightScale
    }

    /** Height at world (x,z); terrain spans [-worldSize/2, worldSize/2]^2. */
    public fun heightAtWorld(
        x: Float,
        z: Float,
    ): Float = heightAtUv(x / worldSize + 0.5f, z / worldSize + 0.5f)

    public fun normalAtWorld(
        x: Float,
        z: Float,
    ): Vec3 {
        val eps = worldSize / resolution
        val dx = heightAtWorld(x + eps, z) - heightAtWorld(x - eps, z)
        val dz = heightAtWorld(x, z + eps) - heightAtWorld(x, z - eps)
        return Vec3(-dx / (2f * eps), 1f, -dz / (2f * eps)).normalized()
    }

    /** Slope in [0,1]: 0 flat, 1 vertical. */
    public fun slopeAtWorld(
        x: Float,
        z: Float,
    ): Float = 1f - normalAtWorld(x, z).y

    /** Splat weights (grass, rock, snow, sand) by height and slope; sums to 1. */
    public fun splatWeights(
        x: Float,
        z: Float,
    ): FloatArray {
        val height = heightAtWorld(x, z) / heightScale
        val slope = slopeAtWorld(x, z)
        var sand = (1f - smoothStep(0.02f, 0.10f, height)) * (1f - slope)
        var snow = smoothStep(0.65f, 0.85f, height) * (1f - smoothStep(0.35f, 0.6f, slope))
        var rock = smoothStep(0.25f, 0.55f, slope)
        var grass = max(0f, 1f - sand - snow - rock)
        val sum = sand + snow + rock + grass
        if (sum <= 0f) return floatArrayOf(1f, 0f, 0f, 0f)
        sand /= sum
        rock /= sum
        snow /= sum
        grass /= sum
        return floatArrayOf(grass, rock, snow, sand)
    }

    private fun smoothStep(
        edge0: Float,
        edge1: Float,
        x: Float,
    ): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * Mesh at LOD [step] (1 = full resolution, 2 = every other vertex...).
     * Vertex count is ((resolution-1)/step + 1)^2 when divisible.
     */
    public fun buildMesh(
        step: Int,
        material: PbrMaterial,
    ): TriangleMesh {
        require(step >= 1 && (resolution - 1) % step == 0) {
            "step must divide resolution-1 (${resolution - 1})"
        }
        val vertsPerSide = (resolution - 1) / step + 1
        val positions = mutableListOf<Vec3>()
        val normals = mutableListOf<Vec3>()
        for (vy in 0 until vertsPerSide) {
            for (vx in 0 until vertsPerSide) {
                val u = vx.toFloat() / (vertsPerSide - 1)
                val v = vy.toFloat() / (vertsPerSide - 1)
                val x = (u - 0.5f) * worldSize
                val z = (v - 0.5f) * worldSize
                positions.add(Vec3(x, heightAtUv(u, v), z))
                normals.add(normalAtWorld(x, z))
            }
        }
        val indices = mutableListOf<Int>()
        for (y in 0 until vertsPerSide - 1) {
            for (x in 0 until vertsPerSide - 1) {
                val a = y * vertsPerSide + x
                val b = a + 1
                val c = a + vertsPerSide
                val d = c + 1
                indices.addAll(listOf(a, c, b, b, c, d))
            }
        }
        return TriangleMesh(positions, indices, material, normals)
    }

    /** LOD step for a viewer distance: doubles per [lodDistance] band. */
    public fun lodStepForDistance(
        distance: Float,
        lodDistance: Float = 50f,
    ): Int {
        require(lodDistance > 0f) { "lodDistance must be positive" }
        var step = 1
        var band = lodDistance
        while (distance > band && (resolution - 1) % (step * 2) == 0) {
            step *= 2
            band *= 2f
        }
        return step
    }

    /** Ray vs heightfield by marching + bisection. Returns hit t or null. */
    public fun raycast(
        ray: Ray,
        maxDistance: Float = 1000f,
        steps: Int = 256,
    ): Float? {
        require(steps >= 8) { "steps must be >= 8" }

        fun clearance(t: Float): Float {
            val p = ray.at(t)
            return p.y - heightAtWorld(p.x, p.z)
        }
        var prevT = 0f
        var prevClearance = clearance(0f)
        if (prevClearance <= 0f) return 0f
        val stepSize = maxDistance / steps
        for (i in 1..steps) {
            val t = i * stepSize
            val current = clearance(t)
            if (current <= 0f) {
                var lo = prevT
                var hi = t
                repeat(24) {
                    val mid = (lo + hi) * 0.5f
                    if (clearance(mid) > 0f) lo = mid else hi = mid
                }
                return (lo + hi) * 0.5f
            }
            prevT = t
            prevClearance = current
        }
        return null
    }

    public companion object {
        /** fBm terrain with island falloff (edges sink below sea level). */
        public fun procedural(
            resolution: Int = 129,
            worldSize: Float = 100f,
            heightScale: Float = 12f,
            seed: Long = 11L,
            frequency: Float = 4f,
            islandFalloff: Boolean = true,
        ): HeightmapTerrain {
            val heights = FloatArray(resolution * resolution)
            for (y in 0 until resolution) {
                for (x in 0 until resolution) {
                    val u = x.toFloat() / (resolution - 1)
                    val v = y.toFloat() / (resolution - 1)
                    var h = Noise.fbm2(u * frequency, v * frequency, 6, seed = seed)
                    h = h.pow(1.4f)
                    if (islandFalloff) {
                        val dx = u - 0.5f
                        val dy = v - 0.5f
                        val dist = sqrt(dx * dx + dy * dy) * 2f
                        h *= (1f - dist.pow(3)).coerceIn(0f, 1f)
                    }
                    heights[y * resolution + x] = h
                }
            }
            return HeightmapTerrain(resolution, heights, worldSize, heightScale)
        }
    }
}

/** One Gerstner wave component for the water surface model. */
public data class GerstnerWave(
    public val direction: Vec2,
    public val wavelength: Float,
    public val amplitude: Float,
    public val steepness: Float = 0.5f,
    public val speed: Float = 1f,
) {
    init {
        require(wavelength > 0f && amplitude >= 0f) { "wavelength/amplitude invalid" }
        require(steepness in 0f..1f) { "steepness must be in [0,1]" }
    }

    public val waveNumber: Float get() = 2f * Math.PI.toFloat() / wavelength
    public val angularFrequency: Float get() = sqrt(9.81f * waveNumber) * speed
}

/**
 * Gerstner-wave water surface: displaced position + analytic normal at any
 * (x, z, time), Fresnel reflectance, and a foam factor from wave crest height.
 * CPU model of the classic GPU vertex-shader formulation.
 */
public class WaterSurface(
    public val waves: List<GerstnerWave>,
) {
    init {
        require(waves.isNotEmpty()) { "water needs at least one wave" }
    }

    /** Displaced surface point above base position (x, 0, z) at [timeSeconds]. */
    public fun displacedPoint(
        x: Float,
        z: Float,
        timeSeconds: Float,
    ): Vec3 {
        var px = x
        var py = 0f
        var pz = z
        for (wave in waves) {
            val dir = wave.direction.normalized()
            val k = wave.waveNumber
            val phase = k * (dir.x * x + dir.y * z) - wave.angularFrequency * timeSeconds
            val q = wave.steepness / (k * wave.amplitude * waves.size).coerceAtLeast(1e-6f)
            px += q * wave.amplitude * dir.x * cos(phase)
            pz += q * wave.amplitude * dir.y * cos(phase)
            py += wave.amplitude * sin(phase)
        }
        return Vec3(px, py, pz)
    }

    /** Surface normal via the analytic Gerstner tangent frame. */
    public fun normalAt(
        x: Float,
        z: Float,
        timeSeconds: Float,
    ): Vec3 {
        var tangentX = Vec3.UNIT_X
        var tangentZ = Vec3.UNIT_Z
        for (wave in waves) {
            val dir = wave.direction.normalized()
            val k = wave.waveNumber
            val phase = k * (dir.x * x + dir.y * z) - wave.angularFrequency * timeSeconds
            val q = wave.steepness / (k * wave.amplitude * waves.size).coerceAtLeast(1e-6f)
            val wa = k * wave.amplitude
            val s = sin(phase)
            val c = cos(phase)
            tangentX +=
                Vec3(
                    -q * dir.x * dir.x * wa * s,
                    dir.x * wa * c,
                    -q * dir.x * dir.y * wa * s,
                )
            tangentZ +=
                Vec3(
                    -q * dir.x * dir.y * wa * s,
                    dir.y * wa * c,
                    -q * dir.y * dir.y * wa * s,
                )
        }
        val normal = tangentZ.cross(tangentX)
        return if (normal.lengthSquared() == 0f) Vec3.UP else normal.normalized()
    }

    public fun heightAt(
        x: Float,
        z: Float,
        timeSeconds: Float,
    ): Float = displacedPoint(x, z, timeSeconds).y

    /** Foam factor in [0,1]: crests above [crestThreshold] of total amplitude foam up. */
    public fun foamFactor(
        x: Float,
        z: Float,
        timeSeconds: Float,
        crestThreshold: Float = 0.6f,
    ): Float {
        val totalAmplitude = waves.sumOf { it.amplitude.toDouble() }.toFloat()
        if (totalAmplitude == 0f) return 0f
        val normalized = heightAt(x, z, timeSeconds) / totalAmplitude
        return ((normalized - crestThreshold) / (1f - crestThreshold)).coerceIn(0f, 1f)
    }

    /** Water shading: deep/shallow tint by view fresnel + reflected sky color. */
    public fun shade(
        x: Float,
        z: Float,
        timeSeconds: Float,
        viewDir: Vec3,
        skyColor: Vec3,
        deepColor: Vec3 = Vec3(0.01f, 0.08f, 0.12f),
        shallowColor: Vec3 = Vec3(0.05f, 0.35f, 0.40f),
    ): Vec3 {
        val normal = normalAt(x, z, timeSeconds)
        val fresnel = dielectricReflectance(max(normal.dot(viewDir), 0f), 1f / 1.33f)
        val body = deepColor.lerp(shallowColor, foamFactor(x, z, timeSeconds) * 0.5f)
        val foam = Vec3.ONE * foamFactor(x, z, timeSeconds) * 0.6f
        return body * (1f - fresnel) + skyColor * fresnel + foam
    }

    public companion object {
        /** Four-wave default sea state. */
        public fun defaultSea(): WaterSurface =
            WaterSurface(
                listOf(
                    GerstnerWave(Vec2(1f, 0.3f), wavelength = 18f, amplitude = 0.22f, steepness = 0.6f),
                    GerstnerWave(Vec2(-0.7f, 1f), wavelength = 9f, amplitude = 0.12f, steepness = 0.5f),
                    GerstnerWave(Vec2(0.4f, -1f), wavelength = 4.5f, amplitude = 0.05f, steepness = 0.4f),
                    GerstnerWave(Vec2(1f, -0.8f), wavelength = 2.2f, amplitude = 0.02f, steepness = 0.3f),
                ),
            )
    }
}

/** Signed distance field node for raymarched scenes. */
public sealed interface Sdf {
    public fun distance(point: Vec3): Float
}

public data class SdfSphere(
    public val center: Vec3,
    public val radius: Float,
) : Sdf {
    override fun distance(point: Vec3): Float = (point - center).length() - radius
}

public data class SdfBox(
    public val center: Vec3,
    public val halfExtents: Vec3,
    public val rounding: Float = 0f,
) : Sdf {
    override fun distance(point: Vec3): Float {
        val q =
            Vec3(
                abs(point.x - center.x) - halfExtents.x,
                abs(point.y - center.y) - halfExtents.y,
                abs(point.z - center.z) - halfExtents.z,
            )
        val outside = Vec3(max(q.x, 0f), max(q.y, 0f), max(q.z, 0f)).length()
        val inside = min(max(q.x, max(q.y, q.z)), 0f)
        return outside + inside - rounding
    }
}

public data class SdfTorus(
    public val center: Vec3,
    public val majorRadius: Float,
    public val minorRadius: Float,
) : Sdf {
    override fun distance(point: Vec3): Float {
        val p = point - center
        val qx = sqrt(p.x * p.x + p.z * p.z) - majorRadius
        return sqrt(qx * qx + p.y * p.y) - minorRadius
    }
}

public data class SdfPlane(
    public val height: Float,
) : Sdf {
    override fun distance(point: Vec3): Float = point.y - height
}

public enum class SdfOp { UNION, INTERSECTION, SUBTRACTION, SMOOTH_UNION }

public data class SdfCombine(
    public val a: Sdf,
    public val b: Sdf,
    public val op: SdfOp,
    public val smoothness: Float = 0.3f,
) : Sdf {
    override fun distance(point: Vec3): Float {
        val da = a.distance(point)
        val db = b.distance(point)
        return when (op) {
            SdfOp.UNION -> min(da, db)
            SdfOp.INTERSECTION -> max(da, db)
            SdfOp.SUBTRACTION -> max(da, -db)
            SdfOp.SMOOTH_UNION -> {
                val h = (0.5f + 0.5f * (db - da) / smoothness).coerceIn(0f, 1f)
                (db * (1f - h) + da * h) - smoothness * h * (1f - h)
            }
        }
    }
}

/** Sphere-tracing raymarcher over an [Sdf] with gradient normals and soft shadows. */
public object SdfRaymarcher {
    public data class MarchResult(
        public val t: Float,
        public val point: Vec3,
        public val normal: Vec3,
        public val steps: Int,
    )

    public fun march(
        sdf: Sdf,
        ray: Ray,
        maxDistance: Float = 100f,
        epsilon: Float = 0.001f,
        maxSteps: Int = 128,
    ): MarchResult? {
        var t = 0f
        for (step in 0 until maxSteps) {
            val point = ray.at(t)
            val d = sdf.distance(point)
            if (d < epsilon) {
                return MarchResult(t, point, normal(sdf, point), step)
            }
            t += max(d * 0.9f, epsilon)
            if (t > maxDistance) return null
        }
        return null
    }

    /** Gradient normal by central differences (tetrahedron trick, 4 taps). */
    public fun normal(
        sdf: Sdf,
        point: Vec3,
        epsilon: Float = 0.001f,
    ): Vec3 {
        val k1 = Vec3(1f, -1f, -1f)
        val k2 = Vec3(-1f, -1f, 1f)
        val k3 = Vec3(-1f, 1f, -1f)
        val k4 = Vec3(1f, 1f, 1f)
        val n =
            k1 * sdf.distance(point + k1 * epsilon) +
                k2 * sdf.distance(point + k2 * epsilon) +
                k3 * sdf.distance(point + k3 * epsilon) +
                k4 * sdf.distance(point + k4 * epsilon)
        return if (n.lengthSquared() == 0f) Vec3.UP else n.normalized()
    }

    /** Soft shadow factor in [0,1] marching toward the light (Inigo Quilez). */
    public fun softShadow(
        sdf: Sdf,
        origin: Vec3,
        directionToLight: Vec3,
        maxDistance: Float = 30f,
        softness: Float = 12f,
    ): Float {
        var result = 1f
        var t = 0.02f
        for (i in 0 until 64) {
            val d = sdf.distance(origin + directionToLight * t)
            if (d < 0.001f) return 0f
            result = min(result, softness * d / t)
            t += max(d, 0.01f)
            if (t > maxDistance) break
        }
        return result.coerceIn(0f, 1f)
    }

    /** Ambient occlusion by sampling the SDF along the normal. */
    public fun ambientOcclusion(
        sdf: Sdf,
        point: Vec3,
        normal: Vec3,
    ): Float {
        var occlusion = 0f
        var weight = 1f
        for (i in 1..5) {
            val dist = 0.02f * i * i
            val d = sdf.distance(point + normal * dist)
            occlusion += (dist - d) * weight
            weight *= 0.75f
        }
        return (1f - occlusion * 2.2f).coerceIn(0f, 1f)
    }
}

/**
 * GPU-model particle system simulated on CPU with structure-of-arrays storage:
 * emitters with cone/spread, gravity, drag, curl-ish turbulence, ground bounce,
 * color/size over lifetime curves, and additive splat rendering into a framebuffer.
 */
public class GpuModelParticles(
    public val capacity: Int = 4096,
    seed: Long = 1L,
) {
    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val px = FloatArray(capacity)
    private val py = FloatArray(capacity)
    private val pz = FloatArray(capacity)
    private val vx = FloatArray(capacity)
    private val vy = FloatArray(capacity)
    private val vz = FloatArray(capacity)
    private val age = FloatArray(capacity)
    private val life = FloatArray(capacity)
    private var rngState: Long = seed

    public var aliveCount: Int = 0
        private set
    public var totalEmitted: Long = 0L
        private set

    private fun nextFloat(): Float {
        rngState = rngState * 6364136223846793005L + 1442695040888963407L
        return ((rngState ushr 40) and 0xFFFFFF).toFloat() / 0x1000000.toFloat()
    }

    public fun emit(
        origin: Vec3,
        direction: Vec3,
        count: Int,
        speed: Float,
        spreadRadians: Float,
        lifeSeconds: Float,
    ): Int {
        var emitted = 0
        val axis = if (direction.lengthSquared() == 0f) Vec3.UP else direction.normalized()
        repeat(count) {
            if (aliveCount >= capacity) return emitted
            val i = aliveCount++
            val u = nextFloat()
            val v = nextFloat()
            val dir = Sampler.coneDirection(axis, cos(spreadRadians), u, v)
            val particleSpeed = speed * (0.6f + 0.8f * nextFloat())
            px[i] = origin.x
            py[i] = origin.y
            pz[i] = origin.z
            vx[i] = dir.x * particleSpeed
            vy[i] = dir.y * particleSpeed
            vz[i] = dir.z * particleSpeed
            age[i] = 0f
            life[i] = lifeSeconds * (0.5f + nextFloat())
            emitted++
            totalEmitted++
        }
        return emitted
    }

    public fun step(
        dtSeconds: Float,
        gravity: Vec3 = Vec3(0f, -9.81f, 0f),
        drag: Float = 0.1f,
        turbulence: Float = 0f,
        timeSeconds: Float = 0f,
        groundY: Float? = 0f,
        restitution: Float = 0.4f,
    ) {
        require(dtSeconds > 0f) { "dt must be positive" }
        var i = 0
        while (i < aliveCount) {
            age[i] += dtSeconds
            if (age[i] >= life[i]) {
                // Swap-remove with the last alive particle (SoA compaction).
                val last = --aliveCount
                if (i != last) {
                    px[i] = px[last]
                    py[i] = py[last]
                    pz[i] = pz[last]
                    vx[i] = vx[last]
                    vy[i] = vy[last]
                    vz[i] = vz[last]
                    age[i] = age[last]
                    life[i] = life[last]
                }
                continue
            }
            var ax = gravity.x
            var ay = gravity.y
            var az = gravity.z
            if (turbulence > 0f) {
                // Cheap curl-ish field from sin/cos of position+time.
                ax += turbulence * sin(py[i] * 2.1f + timeSeconds * 3f)
                ay += turbulence * cos(pz[i] * 1.7f + timeSeconds * 2.3f)
                az += turbulence * sin(px[i] * 1.9f - timeSeconds * 2.7f)
            }
            val dragFactor = (1f - drag * dtSeconds).coerceIn(0f, 1f)
            vx[i] = (vx[i] + ax * dtSeconds) * dragFactor
            vy[i] = (vy[i] + ay * dtSeconds) * dragFactor
            vz[i] = (vz[i] + az * dtSeconds) * dragFactor
            px[i] += vx[i] * dtSeconds
            py[i] += vy[i] * dtSeconds
            pz[i] += vz[i] * dtSeconds
            if (groundY != null && py[i] < groundY) {
                py[i] = groundY
                vy[i] = -vy[i] * restitution
                vx[i] *= 0.8f
                vz[i] *= 0.8f
            }
            i++
        }
    }

    public fun positionAt(index: Int): Vec3 {
        require(index in 0 until aliveCount) { "particle index out of range" }
        return Vec3(px[index], py[index], pz[index])
    }

    /** Lifetime fraction in [0,1] for color/size curves. */
    public fun lifeFractionAt(index: Int): Float {
        require(index in 0 until aliveCount) { "particle index out of range" }
        return (age[index] / life[index]).coerceIn(0f, 1f)
    }

    /** Color over lifetime: hot white -> orange -> dark red -> transparent black. */
    public fun colorAt(index: Int): Vec3 {
        val t = lifeFractionAt(index)
        return when {
            t < 0.25f -> Vec3(1f, 0.95f, 0.85f).lerp(Vec3(1f, 0.55f, 0.15f), t / 0.25f)
            t < 0.7f -> Vec3(1f, 0.55f, 0.15f).lerp(Vec3(0.55f, 0.08f, 0.02f), (t - 0.25f) / 0.45f)
            else -> Vec3(0.55f, 0.08f, 0.02f).lerp(Vec3.ZERO, (t - 0.7f) / 0.3f)
        }
    }

    /** Additive splats projected through [camera]; returns splats drawn. */
    public fun splatInto(
        frame: Framebuffer,
        camera: FreeCamera,
        intensity: Float = 1f,
    ): Int {
        val aspect = frame.width.toFloat() / frame.height
        val tanHalf = kotlin.math.tan(camera.fovYRadians * 0.5f)
        val forward = camera.forward()
        val right = camera.right()
        val up = camera.up()
        var drawn = 0
        for (i in 0 until aliveCount) {
            val rel = Vec3(px[i], py[i], pz[i]) - camera.position
            val depth = rel.dot(forward)
            if (depth <= camera.near) continue
            val ndcX = rel.dot(right) / (depth * aspect * tanHalf)
            val ndcY = rel.dot(up) / (depth * tanHalf)
            val sx = ((ndcX * 0.5f + 0.5f) * frame.width).toInt()
            val sy = ((0.5f - ndcY * 0.5f) * frame.height).toInt()
            if (sx !in 0 until frame.width || sy !in 0 until frame.height) continue
            val fade = 1f - lifeFractionAt(i)
            frame.setPixel(sx, sy, frame.pixel(sx, sy) + colorAt(i) * (intensity * fade))
            drawn++
        }
        return drawn
    }

    public fun stateHash(): String {
        var hash = -3750763034362895579L
        for (i in 0 until aliveCount) {
            for (v in floatArrayOf(px[i], py[i], pz[i], age[i])) {
                hash = (hash xor v.toRawBits().toLong()) * 1099511628211L
            }
        }
        return "%016x".format(hash)
    }

    public fun clear() {
        aliveCount = 0
    }
}

/** Exponential decay helper shared by fog/particle curves. */
public fun expDecay(
    rate: Float,
    dt: Float,
): Float = exp(-rate * dt)
