package dev.ma3d.physics

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Heightfield terrain collision: the ground the flagship worlds stand on.
//
// A regular grid of heights over an XZ rectangle, sampled bilinearly so the
// surface is continuous (C0) and every query is a pure function of the grid:
// height, normal, slope, raycast, sphere/capsule/box penetration, walkability
// and material selection all agree with each other because they read the same
// samples. Deformation (craters, brushes, flattening for building placement)
// is explicit and versioned, so a snapshot hash detects any terrain change
// for rollback/replay purposes.
//
// Coordinates: the grid spans [origin] .. origin + (width, depth) in XZ.
// Sample (i, j) sits at origin + (i * cellSize, j * cellSize). Outside the
// rectangle, heights clamp to the border (the world edge behaves like a
// plateau) unless a query documents otherwise.

/** Result of a terrain raycast. */
public data class TerrainRayHit(
    public val point: Vec3,
    public val normal: Vec3,
    public val distance: Float,
    public val slopeRadians: Float,
)

/** Penetration result for a shape against the terrain surface. */
public data class TerrainContact(
    /** Unit normal pointing out of the ground. */
    public val normal: Vec3,
    /** How far the shape must move along [normal] to separate. */
    public val depth: Float,
    /** Approximate contact point on the surface. */
    public val point: Vec3,
    public val slopeRadians: Float,
)

/** Surface material chosen by height/slope rules, for friction and footsteps. */
public enum class TerrainMaterial {
    ROCK,
    GRASS,
    SAND,
    SNOW,
    MUD,
    GRAVEL,
}

/** Thresholds mapping (height, slope) to a [TerrainMaterial]. */
public data class TerrainMaterialRules(
    public val snowHeight: Float = 40f,
    public val sandHeight: Float = 1.5f,
    public val rockSlopeRadians: Float = 0.9f,
    public val gravelSlopeRadians: Float = 0.55f,
    public val mudHeight: Float = 0.4f,
) {
    init {
        require(snowHeight > sandHeight) { "snowHeight must exceed sandHeight" }
        require(rockSlopeRadians > gravelSlopeRadians) { "rock slope must exceed gravel slope" }
    }
}

public class HeightfieldTerrain(
    public val samplesX: Int,
    public val samplesZ: Int,
    public val cellSize: Float,
    public val origin: Vec2 = Vec2.ZERO,
    initialHeights: FloatArray? = null,
) {
    private val heights: FloatArray

    /** Bumped on every deformation; part of the state hash. */
    public var version: Long = 0L
        private set

    init {
        require(samplesX >= 2 && samplesZ >= 2) { "heightfield needs at least 2x2 samples" }
        require(cellSize.isFinite() && cellSize > 0f) { "cellSize must be positive" }
        require(origin.isFinite()) { "origin must be finite" }
        heights =
            if (initialHeights == null) {
                FloatArray(samplesX * samplesZ)
            } else {
                require(initialHeights.size == samplesX * samplesZ) {
                    "heights size ${initialHeights.size} != ${samplesX * samplesZ}"
                }
                require(initialHeights.all { it.isFinite() }) { "heights must be finite" }
                initialHeights.copyOf()
            }
    }

    public val widthMetres: Float
        get() = (samplesX - 1) * cellSize

    public val depthMetres: Float
        get() = (samplesZ - 1) * cellSize

    public fun sampleHeight(
        i: Int,
        j: Int,
    ): Float {
        require(i in 0 until samplesX && j in 0 until samplesZ) { "sample ($i,$j) out of range" }
        return heights[j * samplesX + i]
    }

    public fun setSampleHeight(
        i: Int,
        j: Int,
        height: Float,
    ) {
        require(i in 0 until samplesX && j in 0 until samplesZ) { "sample ($i,$j) out of range" }
        require(height.isFinite()) { "height must be finite" }
        heights[j * samplesX + i] = height
        version++
    }

    /** Defensive copy of the raw height grid, row-major (z rows). */
    public fun heightsCopy(): FloatArray = heights.copyOf()

    public fun minHeight(): Float {
        var result = Float.POSITIVE_INFINITY
        for (h in heights) result = min(result, h)
        return result
    }

    public fun maxHeight(): Float {
        var result = Float.NEGATIVE_INFINITY
        for (h in heights) result = max(result, h)
        return result
    }

    public fun meanHeight(): Float {
        var sum = 0.0
        for (h in heights) sum += h
        return (sum / heights.size).toFloat()
    }

    /** True when (x, z) lies inside the grid rectangle. */
    public fun contains(
        x: Float,
        z: Float,
    ): Boolean =
        x >= origin.x &&
            x <= origin.x + widthMetres &&
            z >= origin.y &&
            z <= origin.y + depthMetres

    /**
     * Bilinear height at world (x, z); coordinates clamp to the border so
     * queries just outside the world still return the plateau height.
     */
    public fun heightAt(
        x: Float,
        z: Float,
    ): Float {
        val gx = ((x - origin.x) / cellSize).coerceIn(0f, (samplesX - 1).toFloat())
        val gz = ((z - origin.y) / cellSize).coerceIn(0f, (samplesZ - 1).toFloat())
        val i0 = floor(gx).toInt().coerceAtMost(samplesX - 2)
        val j0 = floor(gz).toInt().coerceAtMost(samplesZ - 2)
        val fx = gx - i0
        val fz = gz - j0
        val h00 = heights[j0 * samplesX + i0]
        val h10 = heights[j0 * samplesX + i0 + 1]
        val h01 = heights[(j0 + 1) * samplesX + i0]
        val h11 = heights[(j0 + 1) * samplesX + i0 + 1]
        val top = h00 + (h10 - h00) * fx
        val bottom = h01 + (h11 - h01) * fx
        return top + (bottom - top) * fz
    }

    public fun heightAt(position: Vec3): Float = heightAt(position.x, position.z)

    /**
     * Surface gradient (dh/dx, dh/dz) from central differences of the
     * bilinear surface, sampled one cell apart for smoothness.
     */
    public fun gradientAt(
        x: Float,
        z: Float,
    ): Vec2 {
        val e = cellSize
        val dx = (heightAt(x + e, z) - heightAt(x - e, z)) / (2f * e)
        val dz = (heightAt(x, z + e) - heightAt(x, z - e)) / (2f * e)
        return Vec2(dx, dz)
    }

    /** Unit surface normal at (x, z): normalize(-dh/dx, 1, -dh/dz). */
    public fun normalAt(
        x: Float,
        z: Float,
    ): Vec3 {
        val gradient = gradientAt(x, z)
        return Vec3(-gradient.x, 1f, -gradient.y).normalized()
    }

    /** Slope angle from horizontal, in radians (0 = flat, PI/2 = cliff). */
    public fun slopeAt(
        x: Float,
        z: Float,
    ): Float {
        val gradient = gradientAt(x, z)
        return atan2(gradient.length(), 1f)
    }

    /** Downhill direction in XZ (unit), or ZERO on flat ground. */
    public fun downhillAt(
        x: Float,
        z: Float,
    ): Vec2 {
        val gradient = gradientAt(x, z)
        val length = gradient.length()
        return if (length < 1e-9f) Vec2.ZERO else Vec2(-gradient.x / length, -gradient.y / length)
    }

    /** Surface point directly below/above (x, z). */
    public fun surfacePoint(
        x: Float,
        z: Float,
    ): Vec3 = Vec3(x, heightAt(x, z), z)

    /** Signed clearance of a point above the surface (negative = buried). */
    public fun clearance(position: Vec3): Float = position.y - heightAt(position.x, position.z)

    /**
     * Walkability for character controllers and navmesh baking: inside the
     * world, slope below [maxSlopeRadians], and not under [waterLevel] by
     * more than [maxWadingDepth].
     */
    public fun isWalkable(
        x: Float,
        z: Float,
        maxSlopeRadians: Float = 0.785f,
        waterLevel: Float = Float.NEGATIVE_INFINITY,
        maxWadingDepth: Float = 0.5f,
    ): Boolean {
        if (!contains(x, z)) return false
        if (slopeAt(x, z) > maxSlopeRadians) return false
        return heightAt(x, z) >= waterLevel - maxWadingDepth
    }

    /** Material at (x, z) under [rules]; slope wins over height for rock. */
    public fun materialAt(
        x: Float,
        z: Float,
        rules: TerrainMaterialRules = TerrainMaterialRules(),
    ): TerrainMaterial {
        val height = heightAt(x, z)
        val slope = slopeAt(x, z)
        return when {
            slope >= rules.rockSlopeRadians -> TerrainMaterial.ROCK
            height >= rules.snowHeight -> TerrainMaterial.SNOW
            slope >= rules.gravelSlopeRadians -> TerrainMaterial.GRAVEL
            height <= rules.mudHeight -> TerrainMaterial.MUD
            height <= rules.sandHeight -> TerrainMaterial.SAND
            else -> TerrainMaterial.GRASS
        }
    }

    /** Friction coefficient suggestion per material (character/vehicle tuning). */
    public fun frictionFor(material: TerrainMaterial): Float =
        when (material) {
            TerrainMaterial.ROCK -> 0.9f
            TerrainMaterial.GRASS -> 0.8f
            TerrainMaterial.SAND -> 0.6f
            TerrainMaterial.SNOW -> 0.25f
            TerrainMaterial.MUD -> 0.45f
            TerrainMaterial.GRAVEL -> 0.7f
        }

    /**
     * Ray vs terrain by sphere-tracing the height function with bisection
     * refinement. Step size adapts to clearance so flat-ground rays are fast
     * and grazing rays stay accurate; fully deterministic for a given grid.
     * [direction] need not be unit; [maxDistance] is in world units along
     * the normalised direction.
     */
    public fun raycast(
        originPoint: Vec3,
        direction: Vec3,
        maxDistance: Float = 1000f,
    ): TerrainRayHit? {
        require(originPoint.isFinite() && direction.isFinite()) { "ray must be finite" }
        require(direction.lengthSquared() > 0f) { "ray direction must be non-zero" }
        require(maxDistance > 0f) { "maxDistance must be positive" }
        val dir = direction.normalized()
        if (clearance(originPoint) <= 0f) {
            return TerrainRayHit(
                originPoint,
                normalAt(originPoint.x, originPoint.z),
                0f,
                slopeAt(originPoint.x, originPoint.z),
            )
        }
        var travelled = 0f
        var previous = 0f
        val minStep = cellSize * 0.25f
        while (travelled < maxDistance) {
            val point = originPoint + dir * travelled
            val clear = clearance(point)
            if (clear <= 0f) {
                // Bisect between previous (above) and travelled (below).
                var low = previous
                var high = travelled
                repeat(24) {
                    val mid = (low + high) * 0.5f
                    val midPoint = originPoint + dir * mid
                    if (clearance(midPoint) > 0f) low = mid else high = mid
                }
                val hitDistance = (low + high) * 0.5f
                val hitPoint = originPoint + dir * hitDistance
                val surface = surfacePoint(hitPoint.x, hitPoint.z)
                return TerrainRayHit(
                    surface,
                    normalAt(hitPoint.x, hitPoint.z),
                    hitDistance,
                    slopeAt(hitPoint.x, hitPoint.z),
                )
            }
            previous = travelled
            // Safe step: clearance shrinks at most |dir.y| + slope per unit;
            // use a conservative fraction so we never tunnel through a ridge.
            val gradient = gradientAt(point.x, point.z)
            val closingRate = abs(dir.y) + gradient.length() * sqrt(dir.x * dir.x + dir.z * dir.z) + 0.05f
            val step = max(minStep, min(clear / closingRate, cellSize * 4f))
            travelled += step
            if (!contains(point.x, point.z) && dir.y >= 0f) {
                // Leaving the world while ascending: no hit is possible.
                val exitPoint = originPoint + dir * travelled
                if (!contains(exitPoint.x, exitPoint.z) && clearance(exitPoint) > 0f) return null
            }
        }
        return null
    }

    /**
     * Sphere vs terrain: samples the surface under the sphere centre and at
     * the rim points toward the gradient, returning the deepest contact.
     * Good enough for characters, vehicles and debris resting on ground.
     */
    public fun sphereContact(
        center: Vec3,
        radius: Float,
    ): TerrainContact? {
        require(radius > 0f) { "radius must be positive" }
        var best: TerrainContact? = null
        val offsets =
            arrayOf(
                Vec2.ZERO,
                Vec2(radius * 0.7f, 0f),
                Vec2(-radius * 0.7f, 0f),
                Vec2(0f, radius * 0.7f),
                Vec2(0f, -radius * 0.7f),
            )
        for (offset in offsets) {
            val x = center.x + offset.x
            val z = center.z + offset.y
            val surfaceY = heightAt(x, z)
            val normal = normalAt(x, z)
            val surface = Vec3(x, surfaceY, z)
            val signedDistance = (center - surface).dot(normal)
            val depth = radius - signedDistance
            if (depth > 0f && (best == null || depth > best.depth)) {
                best = TerrainContact(normal, depth, surface, slopeAt(x, z))
            }
        }
        return best
    }

    /** Capsule (segment + radius) vs terrain via sampled sphere contacts. */
    public fun capsuleContact(
        start: Vec3,
        end: Vec3,
        radius: Float,
        samples: Int = 5,
    ): TerrainContact? {
        require(samples >= 2) { "capsule samples must be >= 2" }
        var best: TerrainContact? = null
        for (i in 0 until samples) {
            val t = i.toFloat() / (samples - 1)
            val contact = sphereContact(start.lerp(end, t), radius) ?: continue
            if (best == null || contact.depth > best.depth) best = contact
        }
        return best
    }

    /**
     * Box (centre + half extents, axis aligned) resting contact: deepest of
     * the four bottom corners and the centre. Used for crates and vehicles
     * before full manifold generation takes over.
     */
    public fun boxContact(
        center: Vec3,
        halfExtents: Vec3,
    ): TerrainContact? {
        require(halfExtents.x >= 0f && halfExtents.y >= 0f && halfExtents.z >= 0f) {
            "halfExtents must be >= 0"
        }
        val bottomY = center.y - halfExtents.y
        var best: TerrainContact? = null
        val corners =
            arrayOf(
                Vec2(center.x, center.z),
                Vec2(center.x - halfExtents.x, center.z - halfExtents.z),
                Vec2(center.x + halfExtents.x, center.z - halfExtents.z),
                Vec2(center.x - halfExtents.x, center.z + halfExtents.z),
                Vec2(center.x + halfExtents.x, center.z + halfExtents.z),
            )
        for (corner in corners) {
            val surfaceY = heightAt(corner.x, corner.y)
            val depth = surfaceY - bottomY
            if (depth > 0f && (best == null || depth > best.depth)) {
                best =
                    TerrainContact(
                        normalAt(corner.x, corner.y),
                        depth,
                        Vec3(corner.x, surfaceY, corner.y),
                        slopeAt(corner.x, corner.y),
                    )
            }
        }
        return best
    }

    // ------------------------------------------------------------------
    // Deformation. Every operation bumps [version] exactly once.
    // ------------------------------------------------------------------

    /**
     * Radial brush: adds [amount] * falloff(distance / radius) to heights in
     * the disc. Positive raises, negative digs. Falloff is smoothstep so
     * repeated stamps blend without creases.
     */
    public fun applyBrush(
        centerX: Float,
        centerZ: Float,
        radius: Float,
        amount: Float,
    ): Int {
        require(radius > 0f) { "brush radius must be positive" }
        require(amount.isFinite()) { "brush amount must be finite" }
        var touched = 0
        forEachSampleInDisc(centerX, centerZ, radius) { i, j, falloff ->
            heights[j * samplesX + i] += amount * falloff
            touched++
        }
        if (touched > 0) version++
        return touched
    }

    /** Explosion crater: depresses the centre and raises a rim ring. */
    public fun applyCrater(
        centerX: Float,
        centerZ: Float,
        radius: Float,
        depth: Float,
        rimHeight: Float = depth * 0.25f,
    ): Int {
        require(radius > 0f && depth > 0f) { "crater radius/depth must be positive" }
        var touched = 0
        val outerRadius = radius * 1.4f
        forEachSampleInDisc(centerX, centerZ, outerRadius) { i, j, _ ->
            val sampleX = origin.x + i * cellSize
            val sampleZ = origin.y + j * cellSize
            val distance = sqrt((sampleX - centerX) * (sampleX - centerX) + (sampleZ - centerZ) * (sampleZ - centerZ))
            val t = distance / radius
            val delta =
                when {
                    t < 1f -> -depth * (1f - t * t)
                    t < 1.4f -> rimHeight * (1f - abs(t - 1.2f) / 0.2f).coerceAtLeast(0f)
                    else -> 0f
                }
            if (delta != 0f) {
                heights[j * samplesX + i] += delta
                touched++
            }
        }
        if (touched > 0) version++
        return touched
    }

    /** Flattens a disc toward [targetHeight] (building pads, roads). */
    public fun flattenDisc(
        centerX: Float,
        centerZ: Float,
        radius: Float,
        targetHeight: Float,
        strength: Float = 1f,
    ): Int {
        require(radius > 0f) { "flatten radius must be positive" }
        require(strength in 0f..1f) { "strength must be in [0,1]" }
        var touched = 0
        forEachSampleInDisc(centerX, centerZ, radius) { i, j, falloff ->
            val index = j * samplesX + i
            heights[index] += (targetHeight - heights[index]) * falloff * strength
            touched++
        }
        if (touched > 0) version++
        return touched
    }

    /** Smooths heights in a disc toward the local average (erosion touch-up). */
    public fun smoothDisc(
        centerX: Float,
        centerZ: Float,
        radius: Float,
        strength: Float = 0.5f,
    ): Int {
        require(radius > 0f) { "smooth radius must be positive" }
        require(strength in 0f..1f) { "strength must be in [0,1]" }
        val source = heights.copyOf()
        var touched = 0
        forEachSampleInDisc(centerX, centerZ, radius) { i, j, falloff ->
            var sum = 0f
            var count = 0
            for (dj in -1..1) {
                for (di in -1..1) {
                    val ni = i + di
                    val nj = j + dj
                    if (ni in 0 until samplesX && nj in 0 until samplesZ) {
                        sum += source[nj * samplesX + ni]
                        count++
                    }
                }
            }
            val average = sum / count
            val index = j * samplesX + i
            heights[index] += (average - heights[index]) * falloff * strength
            touched++
        }
        if (touched > 0) version++
        return touched
    }

    private inline fun forEachSampleInDisc(
        centerX: Float,
        centerZ: Float,
        radius: Float,
        action: (Int, Int, Float) -> Unit,
    ) {
        val iMin = max(0, floor((centerX - radius - origin.x) / cellSize).toInt())
        val iMax = min(samplesX - 1, ceil((centerX + radius - origin.x) / cellSize).toInt())
        val jMin = max(0, floor((centerZ - radius - origin.y) / cellSize).toInt())
        val jMax = min(samplesZ - 1, ceil((centerZ + radius - origin.y) / cellSize).toInt())
        for (j in jMin..jMax) {
            for (i in iMin..iMax) {
                val sampleX = origin.x + i * cellSize
                val sampleZ = origin.y + j * cellSize
                val dx = sampleX - centerX
                val dz = sampleZ - centerZ
                val distance = sqrt(dx * dx + dz * dz)
                if (distance <= radius) {
                    val t = 1f - distance / radius
                    val falloff = t * t * (3f - 2f * t)
                    action(i, j, falloff)
                }
            }
        }
    }

    /** AABB of the whole terrain (for broadphase insertion). */
    public fun bounds(): Aabb =
        Aabb(
            Vec3(origin.x, minHeight(), origin.y),
            Vec3(origin.x + widthMetres, maxHeight(), origin.y + depthMetres),
        )

    /** FNV-1a hash over version and every height's raw bits. */
    public fun stateHash(): Long {
        var hash = FNV_OFFSET
        hash = mix(hash, version)
        for (h in heights) {
            hash = mix(hash, h.toRawBits().toLong() and 0xFFFFFFFFL)
        }
        return hash
    }

    /** Restores heights from a copy taken earlier (rollback of deformation). */
    public fun restoreHeights(source: FloatArray) {
        require(source.size == heights.size) { "height array size mismatch" }
        require(source.all { it.isFinite() }) { "heights must be finite" }
        source.copyInto(heights)
        version++
    }

    public companion object {
        private const val FNV_OFFSET: Long = -3750763034362895579L
        private const val FNV_PRIME: Long = 1099511628211L

        private fun mix(
            hash: Long,
            value: Long,
        ): Long {
            var h = hash
            var v = value
            repeat(8) {
                h = (h xor (v and 0xFFL)) * FNV_PRIME
                v = v ushr 8
            }
            return h
        }

        /** Flat terrain at [height]. */
        public fun flat(
            samplesX: Int,
            samplesZ: Int,
            cellSize: Float,
            height: Float = 0f,
            origin: Vec2 = Vec2.ZERO,
        ): HeightfieldTerrain =
            HeightfieldTerrain(
                samplesX,
                samplesZ,
                cellSize,
                origin,
                FloatArray(samplesX * samplesZ) { height },
            )

        /**
         * Terrain from an analytic height function h(x, z) -- hills, ramps and
         * test fixtures without storing a heightmap asset.
         */
        public fun fromFunction(
            samplesX: Int,
            samplesZ: Int,
            cellSize: Float,
            origin: Vec2 = Vec2.ZERO,
            heightFunction: (Float, Float) -> Float,
        ): HeightfieldTerrain {
            val heights = FloatArray(samplesX * samplesZ)
            for (j in 0 until samplesZ) {
                for (i in 0 until samplesX) {
                    heights[j * samplesX + i] =
                        heightFunction(origin.x + i * cellSize, origin.y + j * cellSize)
                }
            }
            return HeightfieldTerrain(samplesX, samplesZ, cellSize, origin, heights)
        }
    }
}
