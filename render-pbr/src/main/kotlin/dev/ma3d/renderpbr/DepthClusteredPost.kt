package dev.ma3d.renderpbr

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tan

/*
 * Depth-aware clustered lighting + depth post (wave 8).
 *
 * Wave 7's clustered assignment was, by its own honest-limits note, "a
 * shading-correct superset of the CPU one": every light whose sphere
 * touched a cluster's frustum slice was assigned, even when the actual
 * geometry in that tile sat far in front of or behind the light. The
 * fix every production clustered renderer uses is depth tightening:
 * a depth prepass gives per-tile min/max depth, and a cluster only
 * receives lights whose depth range overlaps the geometry that is
 * really there. Empty (sky) tiles receive nothing at all.
 *
 * This file is the CPU definition:
 *  - depth conventions (standard and reverse-Z) with exact inverses,
 *    view-position and normal reconstruction from depth alone;
 *  - per-tile depth bounds and exponential cluster slices;
 *  - assignment with tightening, per-cluster caps by light importance
 *    and spill accounting, plus a naive mode so tests can measure
 *    exactly how many assignments tightening saves;
 *  - depth post that needs the same reconstruction: joint bilateral
 *    upsampling of half-resolution effects, horizon-based ambient
 *    occlusion (GTAO-style) and screen-space contact shadows.
 *
 * View space convention: camera at origin looking down -Z, depth is
 * positive distance along -Z. UV origin is top-left, as everywhere in
 * Ma3d. All functions are deterministic and allocation-light.
 */

/** How depth01 maps to distance. Reverse-Z is the precision-friendly one. */
public enum class DepthConvention {
    /** depth01 = 0 at near, 1 at far (OpenGL default remapped). */
    STANDARD,

    /** depth01 = 1 at near, 0 at far; float depth precision near camera. */
    REVERSE_Z,
}

/** Camera parameters needed to reconstruct view space from depth. */
public data class DepthCamera(
    public val near: Float,
    public val far: Float,
    public val fovYRadians: Float,
    public val aspect: Float,
    public val convention: DepthConvention = DepthConvention.REVERSE_Z,
) {
    init {
        require(near > 0f && far > near) { "require 0 < near < far" }
        require(fovYRadians > 0f && fovYRadians < 3.13f) { "fovY must be in (0, pi)" }
        require(aspect > 0f) { "aspect must be positive" }
    }

    public val tanHalfFovY: Float
        get() = tan(fovYRadians * 0.5f)

    /** depth01 -> positive view distance. Sky (far) returns [far]. */
    public fun linearizeDepth(depth01: Float): Float {
        val d = depth01.coerceIn(0f, 1f)
        return when (convention) {
            DepthConvention.STANDARD -> {
                // NDC z in [-1, 1]: z = (far+near)/(far-near) - 2*far*near/((far-near)*dist)
                val ndc = d * 2f - 1f
                2f * far * near / (far + near - ndc * (far - near))
            }
            DepthConvention.REVERSE_Z -> {
                // depth01 = near/dist remapped so far -> 0 exactly:
                // d = (near/dist - near/far) / (1 - near/far)
                val ratio = near / far
                near / (d * (1f - ratio) + ratio)
            }
        }
    }

    /** Positive view distance -> depth01, exact inverse of [linearizeDepth]. */
    public fun depth01FromDistance(distance: Float): Float {
        val dist = distance.coerceIn(near, far)
        return when (convention) {
            DepthConvention.STANDARD -> {
                val ndc = (far + near) / (far - near) - 2f * far * near / ((far - near) * dist)
                (ndc * 0.5f + 0.5f).coerceIn(0f, 1f)
            }
            DepthConvention.REVERSE_Z -> {
                val ratio = near / far
                ((near / dist - ratio) / (1f - ratio)).coerceIn(0f, 1f)
            }
        }
    }

    public fun isSky(depth01: Float): Boolean =
        when (convention) {
            DepthConvention.STANDARD -> depth01 >= 0.999999f
            DepthConvention.REVERSE_Z -> depth01 <= 0.000001f
        }

    /** View-space position of the surface at [uv] with [depth01]. */
    public fun reconstructViewPosition(
        uv: Vec2,
        depth01: Float,
    ): Vec3 {
        val distance = linearizeDepth(depth01)
        val ndcX = uv.x * 2f - 1f
        val ndcY = 1f - uv.y * 2f
        return Vec3(
            ndcX * tanHalfFovY * aspect * distance,
            ndcY * tanHalfFovY * distance,
            -distance,
        )
    }

    /** UV of a view-space point (inverse of [reconstructViewPosition]). */
    public fun projectViewPosition(viewPosition: Vec3): Vec2 {
        require(viewPosition.z < -1e-6f) { "point must be in front of the camera" }
        val distance = -viewPosition.z
        val ndcX = viewPosition.x / (tanHalfFovY * aspect * distance)
        val ndcY = viewPosition.y / (tanHalfFovY * distance)
        return Vec2(ndcX * 0.5f + 0.5f, 0.5f - ndcY * 0.5f)
    }
}

/** Per-tile min/max linear depth from a depth prepass. */
public class TileDepthBounds(
    public val width: Int,
    public val height: Int,
    public val tileSize: Int,
    /** Row-major tile bounds; minDepth > maxDepth marks an empty tile. */
    public val minDepth: FloatArray,
    public val maxDepth: FloatArray,
) {
    public val tilesX: Int = (width + tileSize - 1) / tileSize
    public val tilesY: Int = (height + tileSize - 1) / tileSize

    init {
        require(minDepth.size == tilesX * tilesY && maxDepth.size == tilesX * tilesY) { "tile bounds size mismatch" }
    }

    public fun isEmpty(
        tileX: Int,
        tileY: Int,
    ): Boolean = minDepth[tileY * tilesX + tileX] > maxDepth[tileY * tilesX + tileX]

    public fun emptyTileFraction(): Float {
        var empty = 0
        for (i in minDepth.indices) if (minDepth[i] > maxDepth[i]) empty++
        return empty.toFloat() / minDepth.size
    }

    /** Mean depth range per non-empty tile: tight tiles cull more lights. */
    public fun meanDepthRange(): Float {
        var sum = 0f
        var count = 0
        for (i in minDepth.indices) {
            if (minDepth[i] <= maxDepth[i]) {
                sum += maxDepth[i] - minDepth[i]
                count++
            }
        }
        return if (count == 0) 0f else sum / count
    }

    public companion object {
        /** Builds bounds from depth01, ignoring sky pixels. */
        public fun build(
            depth01: FloatArray,
            width: Int,
            height: Int,
            camera: DepthCamera,
            tileSize: Int = 16,
        ): TileDepthBounds {
            require(depth01.size == width * height) { "depth size mismatch" }
            require(tileSize > 0) { "tileSize must be positive" }
            val tilesX = (width + tileSize - 1) / tileSize
            val tilesY = (height + tileSize - 1) / tileSize
            val minDepth = FloatArray(tilesX * tilesY) { Float.POSITIVE_INFINITY }
            val maxDepth = FloatArray(tilesX * tilesY) { Float.NEGATIVE_INFINITY }
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val d = depth01[y * width + x]
                    if (camera.isSky(d)) continue
                    val distance = camera.linearizeDepth(d)
                    val tile = (y / tileSize) * tilesX + (x / tileSize)
                    if (distance < minDepth[tile]) minDepth[tile] = distance
                    if (distance > maxDepth[tile]) maxDepth[tile] = distance
                }
            }
            return TileDepthBounds(width, height, tileSize, minDepth, maxDepth)
        }
    }
}

/** Cluster grid: screen tiles x exponential depth slices. */
public data class DepthClusterGrid(
    public val tilesX: Int = 16,
    public val tilesY: Int = 9,
    public val slices: Int = 24,
) {
    init {
        require(tilesX > 0 && tilesY > 0 && slices > 0) { "cluster grid dimensions must be positive" }
    }

    public val clusterCount: Int
        get() = tilesX * tilesY * slices

    /** Exponential slice boundaries: slice s covers [depth(s), depth(s+1)). */
    public fun sliceDepth(
        slice: Int,
        near: Float,
        far: Float,
    ): Float {
        require(slice in 0..slices) { "slice out of range" }
        val fraction = slice.toFloat() / slices
        return near * (far / near).pow(fraction)
    }

    public fun sliceForDepth(
        depth: Float,
        near: Float,
        far: Float,
    ): Int {
        if (depth <= near) return 0
        if (depth >= far) return slices - 1
        val fraction = ln(depth / near) / ln(far / near)
        return (fraction * slices).toInt().coerceIn(0, slices - 1)
    }

    public fun clusterIndex(
        tileX: Int,
        tileY: Int,
        slice: Int,
    ): Int = (slice * tilesY + tileY) * tilesX + tileX

    /**
     * View-space AABB of one cluster (before depth tightening).
     * Returns (min, max) with z negative (in front of the camera).
     */
    public fun clusterAabb(
        tileX: Int,
        tileY: Int,
        slice: Int,
        camera: DepthCamera,
    ): Pair<Vec3, Vec3> {
        val nearDepth = sliceDepth(slice, camera.near, camera.far)
        val farDepth = sliceDepth(slice + 1, camera.near, camera.far)
        val ndcX0 = tileX.toFloat() / tilesX * 2f - 1f
        val ndcX1 = (tileX + 1).toFloat() / tilesX * 2f - 1f
        val ndcY1 = 1f - tileY.toFloat() / tilesY * 2f
        val ndcY0 = 1f - (tileY + 1).toFloat() / tilesY * 2f
        val tanY = camera.tanHalfFovY
        val tanX = tanY * camera.aspect
        // Frustum widens with depth: x/y extremes come from both ends.
        val minX = min(ndcX0 * tanX * nearDepth, ndcX0 * tanX * farDepth)
        val maxX = max(ndcX1 * tanX * nearDepth, ndcX1 * tanX * farDepth)
        val minY = min(ndcY0 * tanY * nearDepth, ndcY0 * tanY * farDepth)
        val maxY = max(ndcY1 * tanY * nearDepth, ndcY1 * tanY * farDepth)
        return Vec3(minX, minY, -farDepth) to Vec3(maxX, maxY, -nearDepth)
    }
}

/** A light in view space for clustered assignment. */
public data class DepthClusterLight(
    public val viewPosition: Vec3,
    public val radius: Float,
    public val intensity: Float = 1f,
    /** Spot cone axis (view space, normalized); null = point light. */
    public val coneDirection: Vec3? = null,
    /** Cosine of the cone half-angle; ignored for point lights. */
    public val coneCos: Float = -1f,
) {
    init {
        require(radius > 0f) { "light radius must be positive" }
        require(intensity >= 0f) { "light intensity must be >= 0" }
    }

    /** Depth range [near, far] the light can influence (positive distances). */
    public fun depthRange(): Pair<Float, Float> {
        val centerDepth = -viewPosition.z
        return max(0f, centerDepth - radius) to centerDepth + radius
    }

    /** Importance for cap eviction: bright, small lights matter most locally. */
    public fun importance(): Float = intensity / max(radius, 0.1f)

    /** Sphere vs AABB test (the naive assignment predicate). */
    public fun intersectsAabb(
        min: Vec3,
        max: Vec3,
    ): Boolean {
        val closestX = viewPosition.x.coerceIn(min.x, max.x)
        val closestY = viewPosition.y.coerceIn(min.y, max.y)
        val closestZ = viewPosition.z.coerceIn(min.z, max.z)
        val dx = viewPosition.x - closestX
        val dy = viewPosition.y - closestY
        val dz = viewPosition.z - closestZ
        if (dx * dx + dy * dy + dz * dz > radius * radius) return false
        val direction = coneDirection ?: return true
        // Cone: the AABB centre must be inside the cone expanded by the
        // AABB's angular radius, approximated by its bounding sphere.
        val center = Vec3((min.x + max.x) * 0.5f, (min.y + max.y) * 0.5f, (min.z + max.z) * 0.5f)
        val toCenter = center - viewPosition
        val distance = toCenter.length()
        if (distance < 1e-6f) return true
        val boundingRadius = (max - min).length() * 0.5f
        val cosAngle = direction.normalized().dot(toCenter / distance)
        val slack = sqrt(max(0f, 1f - coneCos * coneCos)) * boundingRadius / max(distance, 1e-6f)
        return cosAngle + slack >= coneCos
    }
}

/** Assignment result: light indices per cluster plus accounting. */
public class DepthClusterAssignment(
    public val grid: DepthClusterGrid,
    /** Light indices per cluster, importance-sorted, capped. */
    public val lightsPerCluster: List<IntArray>,
    public val totalAssignments: Int,
    /** Assignments dropped by the per-cluster cap. */
    public val spilledAssignments: Int,
    public val emptyClusters: Int,
    public val maxLightsInCluster: Int,
) {
    public fun meanLightsPerNonEmptyCluster(): Float {
        val nonEmpty = grid.clusterCount - emptyClusters
        return if (nonEmpty == 0) 0f else totalAssignments.toFloat() / nonEmpty
    }

    public fun describe(): String =
        "depthClusters clusters=${grid.clusterCount} assignments=$totalAssignments " +
            "spilled=$spilledAssignments empty=$emptyClusters max=$maxLightsInCluster " +
            "mean=${"%.2f".format(meanLightsPerNonEmptyCluster())}"
}

/**
 * Clustered assignment with optional depth tightening. With tightening
 * on, a light must overlap both the cluster AABB and the tile's actual
 * geometry depth range; sky tiles get no lights. This is the CPU
 * definition the compute pass in gpu-lwjgl mirrors.
 */
public object DepthClusterAssigner {
    @Suppress("LongMethod", "NestedBlockDepth")
    public fun assign(
        lights: List<DepthClusterLight>,
        grid: DepthClusterGrid,
        camera: DepthCamera,
        tileBounds: TileDepthBounds?,
        maxLightsPerCluster: Int = 64,
    ): DepthClusterAssignment {
        require(maxLightsPerCluster > 0) { "maxLightsPerCluster must be positive" }
        if (tileBounds != null) {
            require(tileBounds.tilesX == grid.tilesX && tileBounds.tilesY == grid.tilesY) {
                "tile bounds grid ${tileBounds.tilesX}x${tileBounds.tilesY} != cluster grid ${grid.tilesX}x${grid.tilesY}"
            }
        }
        val perCluster = ArrayList<IntArray>(grid.clusterCount)
        var total = 0
        var spilled = 0
        var empty = 0
        var maxInCluster = 0
        for (slice in 0 until grid.slices) {
            val sliceNear = grid.sliceDepth(slice, camera.near, camera.far)
            val sliceFar = grid.sliceDepth(slice + 1, camera.near, camera.far)
            for (tileY in 0 until grid.tilesY) {
                for (tileX in 0 until grid.tilesX) {
                    val tileIndex = tileY * grid.tilesX + tileX
                    val tileEmpty = tileBounds?.isEmpty(tileX, tileY) == true
                    // Tightened depth window: slice ∩ geometry.
                    val windowNear: Float
                    val windowFar: Float
                    if (tileBounds == null) {
                        windowNear = sliceNear
                        windowFar = sliceFar
                    } else if (tileEmpty) {
                        windowNear = 1f
                        windowFar = 0f // empty window: nothing assigned
                    } else {
                        windowNear = max(sliceNear, tileBounds.minDepth[tileIndex])
                        windowFar = min(sliceFar, tileBounds.maxDepth[tileIndex])
                    }
                    if (windowNear > windowFar) {
                        perCluster.add(IntArray(0))
                        empty++
                        continue
                    }
                    val (aabbMin, aabbMax) = grid.clusterAabb(tileX, tileY, slice, camera)
                    val candidates = ArrayList<Int>()
                    for (index in lights.indices) {
                        val light = lights[index]
                        val (lightNear, lightFar) = light.depthRange()
                        if (lightFar < windowNear || lightNear > windowFar) continue
                        if (!light.intersectsAabb(aabbMin, aabbMax)) continue
                        candidates.add(index)
                    }
                    candidates.sortWith(
                        compareByDescending<Int> { lights[it].importance() }.thenBy { it },
                    )
                    val kept = candidates.take(maxLightsPerCluster)
                    spilled += candidates.size - kept.size
                    total += kept.size
                    if (kept.isEmpty()) empty++
                    maxInCluster = max(maxInCluster, kept.size)
                    perCluster.add(kept.toIntArray())
                }
            }
        }
        return DepthClusterAssignment(grid, perCluster, total, spilled, empty, maxInCluster)
    }

    /**
     * Fraction of naive assignments that depth tightening removes.
     * 0 = tightening saved nothing, 0.5 = half the light work gone.
     */
    public fun tighteningSavings(
        lights: List<DepthClusterLight>,
        grid: DepthClusterGrid,
        camera: DepthCamera,
        tileBounds: TileDepthBounds,
        maxLightsPerCluster: Int = 64,
    ): Float {
        val naive = assign(lights, grid, camera, null, maxLightsPerCluster)
        if (naive.totalAssignments == 0) return 0f
        val tightened = assign(lights, grid, camera, tileBounds, maxLightsPerCluster)
        return 1f - tightened.totalAssignments.toFloat() / naive.totalAssignments
    }

    /** Packed cluster index buffer: (offset, count) pairs + index list. */
    public fun packIndexBuffer(assignment: DepthClusterAssignment): IntArray {
        val headerSize = assignment.grid.clusterCount * 2
        val out = IntArray(headerSize + assignment.totalAssignments)
        var offset = 0
        for (cluster in assignment.lightsPerCluster.indices) {
            out[cluster * 2] = offset
            out[cluster * 2 + 1] = assignment.lightsPerCluster[cluster].size
            assignment.lightsPerCluster[cluster].copyInto(out, headerSize + offset)
            offset += assignment.lightsPerCluster[cluster].size
        }
        return out
    }
}

/** Depth-based normal reconstruction and post effects (CPU reference). */
public object DepthPost {
    /**
     * Normal from depth neighbours, choosing the closer neighbour on
     * each axis so silhouettes do not smear normals across objects.
     * Returns view-space normals facing the camera (+Z hemisphere).
     */
    @Suppress("NestedBlockDepth")
    public fun reconstructNormals(
        depth01: FloatArray,
        width: Int,
        height: Int,
        camera: DepthCamera,
    ): Array<Vec3> {
        require(depth01.size == width * height) { "depth size mismatch" }

        fun positionAt(
            x: Int,
            y: Int,
        ): Vec3 {
            val cx = x.coerceIn(0, width - 1)
            val cy = y.coerceIn(0, height - 1)
            val uv = Vec2((cx + 0.5f) / width, (cy + 0.5f) / height)
            return camera.reconstructViewPosition(uv, depth01[cy * width + cx])
        }
        return Array(width * height) { index ->
            val x = index % width
            val y = index / width
            if (camera.isSky(depth01[index])) {
                Vec3(0f, 0f, 1f)
            } else {
                val center = positionAt(x, y)
                val left = positionAt(x - 1, y)
                val right = positionAt(x + 1, y)
                val up = positionAt(x, y - 1)
                val down = positionAt(x, y + 1)
                val dx = if (abs(left.z - center.z) < abs(right.z - center.z)) center - left else right - center
                val dy = if (abs(up.z - center.z) < abs(down.z - center.z)) center - up else down - center
                val normal = dy.cross(dx)
                val length = normal.length()
                if (length < 1e-9f) {
                    Vec3(0f, 0f, 1f)
                } else {
                    var n = normal / length
                    if (n.z < 0f) n = -n
                    n
                }
            }
        }
    }

    /**
     * Joint bilateral upsample: half-resolution effect values (AO, SSR,
     * volumetrics) guided by full-resolution depth+normal, so effect
     * edges follow geometry instead of the half-res grid.
     */
    @Suppress("LongParameterList", "NestedBlockDepth")
    public fun jointBilateralUpsample(
        lowRes: FloatArray,
        lowWidth: Int,
        lowHeight: Int,
        depth01: FloatArray,
        normals: Array<Vec3>,
        width: Int,
        height: Int,
        camera: DepthCamera,
        depthSigma: Float = 0.5f,
        normalPower: Float = 8f,
    ): FloatArray {
        require(lowRes.size == lowWidth * lowHeight) { "lowRes size mismatch" }
        require(depth01.size == width * height && normals.size == width * height) { "guide size mismatch" }
        require(depthSigma > 0f) { "depthSigma must be positive" }
        val out = FloatArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val at = y * width + x
                val centerDepth = camera.linearizeDepth(depth01[at])
                val centerNormal = normals[at]
                val lowX = (x + 0.5f) * lowWidth / width - 0.5f
                val lowY = (y + 0.5f) * lowHeight / height - 0.5f
                val baseX = kotlin.math.floor(lowX).toInt()
                val baseY = kotlin.math.floor(lowY).toInt()
                var weightSum = 0f
                var valueSum = 0f
                for (dy in 0..1) {
                    for (dx in 0..1) {
                        val lx = (baseX + dx).coerceIn(0, lowWidth - 1)
                        val ly = (baseY + dy).coerceIn(0, lowHeight - 1)
                        val spatialX = 1f - abs(lowX - (baseX + dx))
                        val spatialY = 1f - abs(lowY - (baseY + dy))
                        // Guide depth/normal at the full-res pixel nearest
                        // the low-res texel centre.
                        val guideX = ((lx + 0.5f) * width / lowWidth).toInt().coerceIn(0, width - 1)
                        val guideY = ((ly + 0.5f) * height / lowHeight).toInt().coerceIn(0, height - 1)
                        val guideAt = guideY * width + guideX
                        val guideDepth = camera.linearizeDepth(depth01[guideAt])
                        val depthDelta = (guideDepth - centerDepth) / max(depthSigma, 1e-6f)
                        val depthWeight = exp(-depthDelta * depthDelta)
                        val normalWeight = max(0f, centerNormal.dot(normals[guideAt])).pow(normalPower)
                        val weight = max(spatialX, 0f) * max(spatialY, 0f) * depthWeight * normalWeight + 1e-6f
                        weightSum += weight
                        valueSum += weight * lowRes[ly * lowWidth + lx]
                    }
                }
                out[at] = valueSum / weightSum
            }
        }
        return out
    }

    /**
     * Horizon-based AO (GTAO-style, simplified): for each of
     * [directions] screen-space directions, march outward and track the
     * highest horizon angle; visibility is the unoccluded fraction of
     * the hemisphere above the surface. 1 = fully visible.
     */
    @Suppress("LongParameterList", "NestedBlockDepth", "LongMethod")
    public fun horizonAo(
        depth01: FloatArray,
        width: Int,
        height: Int,
        camera: DepthCamera,
        radiusPixels: Int = 12,
        directions: Int = 6,
        stepsPerDirection: Int = 6,
        strength: Float = 1f,
    ): FloatArray {
        require(depth01.size == width * height) { "depth size mismatch" }
        require(radiusPixels > 0 && directions > 0 && stepsPerDirection > 0) { "AO parameters must be positive" }
        val normals = reconstructNormals(depth01, width, height, camera)
        val out = FloatArray(width * height) { 1f }
        for (y in 0 until height) {
            for (x in 0 until width) {
                val at = y * width + x
                if (camera.isSky(depth01[at])) continue
                val uv = Vec2((x + 0.5f) / width, (y + 0.5f) / height)
                val center = camera.reconstructViewPosition(uv, depth01[at])
                val normal = normals[at]
                var visibility = 0f
                for (direction in 0 until directions) {
                    val angle = direction.toFloat() / directions * 6.2831855f
                    val dirX = kotlin.math.cos(angle)
                    val dirY = kotlin.math.sin(angle)
                    var horizonCos = 1f // cos of horizon angle from normal
                    for (step in 1..stepsPerDirection) {
                        val distance = radiusPixels.toFloat() * step / stepsPerDirection
                        val sampleX = (x + dirX * distance).toInt()
                        val sampleY = (y + dirY * distance).toInt()
                        if (sampleX !in 0 until width || sampleY !in 0 until height) break
                        val sampleAt = sampleY * width + sampleX
                        if (camera.isSky(depth01[sampleAt])) continue
                        val sampleUv = Vec2((sampleX + 0.5f) / width, (sampleY + 0.5f) / height)
                        val samplePos = camera.reconstructViewPosition(sampleUv, depth01[sampleAt])
                        val toSample = samplePos - center
                        val length = toSample.length()
                        if (length < 1e-6f) continue
                        // Falloff: distant occluders count less.
                        val falloff = (1f - min(length / (radiusPixels * 0.05f + 1f), 1f) * 0.5f)
                        val cosAngle = normal.dot(toSample / length) * falloff
                        if (cosAngle < horizonCos) horizonCos = cosAngle
                    }
                    // Visible fraction for this slice of the hemisphere.
                    visibility += (1f - max(0f, horizonCos).pow(2)) / directions
                }
                out[at] = (1f - strength * (1f - visibility.coerceIn(0f, 1f))).coerceIn(0f, 1f)
            }
        }
        return out
    }

    /**
     * Screen-space contact shadow: march from the surface toward the
     * light in screen space; if the depth buffer blocks the ray within
     * [maxDistance] world units, the pixel is shadowed. Returns
     * visibility 0..1 (soft edge from the closest approach).
     */
    @Suppress("LongParameterList", "NestedBlockDepth")
    public fun contactShadows(
        depth01: FloatArray,
        width: Int,
        height: Int,
        camera: DepthCamera,
        lightDirectionView: Vec3,
        maxDistance: Float = 2f,
        steps: Int = 24,
        thickness: Float = 0.15f,
    ): FloatArray {
        require(depth01.size == width * height) { "depth size mismatch" }
        require(maxDistance > 0f && steps > 0 && thickness > 0f) { "contact shadow parameters must be positive" }
        val lightDir = lightDirectionView.normalized()
        val out = FloatArray(width * height) { 1f }
        for (y in 0 until height) {
            for (x in 0 until width) {
                val at = y * width + x
                if (camera.isSky(depth01[at])) continue
                val uv = Vec2((x + 0.5f) / width, (y + 0.5f) / height)
                val center = camera.reconstructViewPosition(uv, depth01[at])
                var visibility = 1f
                for (step in 1..steps) {
                    val t = maxDistance * step / steps
                    val rayPos = center + lightDir * t + Vec3(0f, 0f, 0.01f)
                    if (rayPos.z >= -camera.near) break
                    val rayUv = camera.projectViewPosition(rayPos)
                    if (rayUv.x !in 0f..1f || rayUv.y !in 0f..1f) break
                    val sampleX = (rayUv.x * width).toInt().coerceIn(0, width - 1)
                    val sampleY = (rayUv.y * height).toInt().coerceIn(0, height - 1)
                    if (sampleX == x && sampleY == y) continue
                    val sampleDepth = depth01[sampleY * width + sampleX]
                    if (camera.isSky(sampleDepth)) continue
                    val sceneDistance = camera.linearizeDepth(sampleDepth)
                    val rayDistance = -rayPos.z
                    // Scene surface in front of the ray point = occluder,
                    // but only within thickness (else it is background).
                    val behind = rayDistance - sceneDistance
                    if (behind > 0f && behind < thickness) {
                        val fade = 1f - t / maxDistance
                        visibility = min(visibility, 1f - fade)
                        break
                    }
                }
                out[at] = visibility.coerceIn(0f, 1f)
            }
        }
        return out
    }

    /** Angle between two normals in radians (test/debug helper). */
    public fun normalAngle(
        a: Vec3,
        b: Vec3,
    ): Float = acos(a.normalized().dot(b.normalized()).coerceIn(-1f, 1f))
}

/** GLSL for the depth-bounds + tightening compute passes. */
public object DepthClusterGlsl {
    public fun tileBoundsCompute(tileSize: Int = 16): String =
        """
        #version 450
        // Ma3d tile depth bounds (wave 8): one workgroup per tile.
        layout(local_size_x = $tileSize, local_size_y = $tileSize) in;
        layout(set = 0, binding = 0) uniform sampler2D depthTexture;
        layout(set = 0, binding = 1, std430) buffer TileBounds {
            vec2 bounds[]; // minDepth, maxDepth (linear); min > max = empty
        } tiles;
        layout(push_constant) uniform Push {
            vec4 camera; // near, far, tilesX, reverseZ flag
        } push;
        shared float sharedMin[$tileSize * $tileSize];
        shared float sharedMax[$tileSize * $tileSize];
        float linearize(float d) {
            float near = push.camera.x;
            float far = push.camera.y;
            if (push.camera.w > 0.5) {
                float ratio = near / far;
                return near / (d * (1.0 - ratio) + ratio);
            }
            float ndc = d * 2.0 - 1.0;
            return 2.0 * far * near / (far + near - ndc * (far - near));
        }
        void main() {
            ivec2 pixel = ivec2(gl_GlobalInvocationID.xy);
            float depth = texelFetch(depthTexture, pixel, 0).r;
            bool sky = push.camera.w > 0.5 ? depth <= 0.000001 : depth >= 0.999999;
            float distance = sky ? 1e30 : linearize(depth);
            uint local = gl_LocalInvocationIndex;
            sharedMin[local] = distance;
            sharedMax[local] = sky ? -1e30 : distance;
            barrier();
            for (uint stride = ${tileSize * tileSize / 2}; stride > 0; stride >>= 1) {
                if (local < stride) {
                    sharedMin[local] = min(sharedMin[local], sharedMin[local + stride]);
                    sharedMax[local] = max(sharedMax[local], sharedMax[local + stride]);
                }
                barrier();
            }
            if (local == 0) {
                uint tile = gl_WorkGroupID.y * uint(push.camera.z) + gl_WorkGroupID.x;
                tiles.bounds[tile] = vec2(sharedMin[0], sharedMax[0]);
            }
        }
        """.trimIndent() + "\n"
}
