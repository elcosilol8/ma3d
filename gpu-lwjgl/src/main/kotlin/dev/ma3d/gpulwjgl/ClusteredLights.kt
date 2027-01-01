package dev.ma3d.gpulwjgl

import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import dev.ma3d.renderpbr.PointLight
import dev.ma3d.renderpbr.SpotLight
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tan

/*
 * Clustered forward light assignment (froxel grid).
 *
 * The view frustum is sliced into a 3D grid — screen tiles × exponential
 * depth slices — and every point/spot light is assigned to the clusters
 * its influence sphere overlaps. The fragment shader then iterates only
 * the lights of its own cluster instead of every light in the scene,
 * which is what makes hundreds of punctual lights affordable.
 *
 * This file is the CPU definition of the whole scheme: grid geometry,
 * assignment, the std430 buffer layout the shader reads, and a CPU
 * reference evaluation used to verify the GPU path. The compute shader
 * that fills the same buffers on device mirrors [assign] exactly.
 */

/** Grid dimensions and depth distribution. */
public data class ClusterGridConfig(
    public val tilesX: Int = 16,
    public val tilesY: Int = 9,
    public val depthSlices: Int = 24,
    public val near: Float = 0.1f,
    public val far: Float = 200f,
    public val maxLightsPerCluster: Int = 64,
) {
    init {
        require(tilesX > 0 && tilesY > 0 && depthSlices > 0) { "grid dimensions must be positive" }
        require(near > 0f && far > near) { "require 0 < near < far" }
        require(maxLightsPerCluster > 0) { "maxLightsPerCluster must be positive" }
    }

    public val clusterCount: Int
        get() = tilesX * tilesY * depthSlices

    /** Bytes of the cluster index buffer: count + fixed index list each. */
    public val indexBufferBytes: Long
        get() = clusterCount.toLong() * (maxLightsPerCluster + 1) * 4L

    /**
     * Depth of slice boundary [slice] (0..depthSlices). Exponential
     * distribution: slices are thin near the camera where screen-space
     * density is high and grow with distance, matching perspective.
     */
    public fun sliceDepth(slice: Int): Float {
        require(slice in 0..depthSlices) { "slice $slice out of range" }
        val fraction = slice.toFloat() / depthSlices
        return near * (far / near).pow(fraction)
    }

    /** Slice containing view depth [depth] (clamped to the grid). */
    public fun sliceForDepth(depth: Float): Int {
        if (depth <= near) return 0
        if (depth >= far) return depthSlices - 1
        val fraction = ln(depth / near) / ln(far / near)
        return floor(fraction * depthSlices).toInt().coerceIn(0, depthSlices - 1)
    }

    /** Flat cluster index for tile/slice coordinates. */
    public fun clusterIndex(
        tileX: Int,
        tileY: Int,
        slice: Int,
    ): Int {
        require(tileX in 0 until tilesX && tileY in 0 until tilesY && slice in 0 until depthSlices) {
            "cluster ($tileX,$tileY,$slice) outside ${tilesX}x${tilesY}x$depthSlices"
        }
        return (slice * tilesY + tileY) * tilesX + tileX
    }

    /** Tile for a normalized screen position (0..1, origin top-left). */
    public fun tileForUv(
        u: Float,
        v: Float,
    ): Pair<Int, Int> =
        floor(u.coerceIn(0f, 0.999999f) * tilesX).toInt() to
            floor(v.coerceIn(0f, 0.999999f) * tilesY).toInt()

    /** Cluster a fragment at ([u], [v], view [depth]) belongs to. */
    public fun clusterForFragment(
        u: Float,
        v: Float,
        depth: Float,
    ): Int {
        val (tileX, tileY) = tileForUv(u, v)
        return clusterIndex(tileX, tileY, sliceForDepth(depth))
    }
}

/** Axis-aligned box in view space (camera at origin, looking down -Z). */
public data class ViewAabb(
    public val min: Vec3,
    public val max: Vec3,
) {
    public val center: Vec3
        get() = (min + max) * 0.5f

    public val extents: Vec3
        get() = (max - min) * 0.5f

    /** Sphere/AABB overlap: closest point distance vs radius. */
    public fun intersectsSphere(
        center: Vec3,
        radius: Float,
    ): Boolean {
        val closestX = center.x.coerceIn(min.x, max.x)
        val closestY = center.y.coerceIn(min.y, max.y)
        val closestZ = center.z.coerceIn(min.z, max.z)
        val dx = center.x - closestX
        val dy = center.y - closestY
        val dz = center.z - closestZ
        return dx * dx + dy * dy + dz * dz <= radius * radius
    }

    public fun contains(point: Vec3): Boolean = point.x in min.x..max.x && point.y in min.y..max.y && point.z in min.z..max.z

    public fun union(other: ViewAabb): ViewAabb = ViewAabb(min.componentMin(other.min), max.componentMax(other.max))
}

/**
 * Cluster geometry for one camera. View space: X right, Y up, camera
 * looks down -Z, so a point at view depth d has z = -d.
 */
public class ClusterGrid(
    public val config: ClusterGridConfig,
    public val fovYRadians: Float,
    public val aspect: Float,
) {
    init {
        require(fovYRadians > 0f && fovYRadians < Math.PI.toFloat()) { "fovY must be in (0, pi)" }
        require(aspect > 0f) { "aspect must be positive" }
    }

    private val tanHalfFovY: Float = tan(fovYRadians * 0.5f)
    private val tanHalfFovX: Float = tanHalfFovY * aspect

    /**
     * View-space AABB of one cluster. The frustum slice is a truncated
     * pyramid; its AABB is bounded by the far plane corners (the widest),
     * which is conservative — a light assigned to a cluster it barely
     * misses costs one iteration, never a missing highlight.
     */
    public fun clusterAabb(
        tileX: Int,
        tileY: Int,
        slice: Int,
    ): ViewAabb {
        val depthNear = config.sliceDepth(slice)
        val depthFar = config.sliceDepth(slice + 1)
        // NDC tile bounds; tileY 0 is the top row (v = 0 at top).
        val ndcX0 = tileX.toFloat() / config.tilesX * 2f - 1f
        val ndcX1 = (tileX + 1).toFloat() / config.tilesX * 2f - 1f
        val ndcY1 = 1f - tileY.toFloat() / config.tilesY * 2f
        val ndcY0 = 1f - (tileY + 1).toFloat() / config.tilesY * 2f

        fun corner(
            ndcX: Float,
            ndcY: Float,
            depth: Float,
        ): Vec3 = Vec3(ndcX * tanHalfFovX * depth, ndcY * tanHalfFovY * depth, -depth)
        var box =
            ViewAabb(corner(ndcX0, ndcY0, depthNear), corner(ndcX0, ndcY0, depthNear))
        for (depth in floatArrayOf(depthNear, depthFar)) {
            for (ndcX in floatArrayOf(ndcX0, ndcX1)) {
                for (ndcY in floatArrayOf(ndcY0, ndcY1)) {
                    val point = corner(ndcX, ndcY, depth)
                    box = box.union(ViewAabb(point, point))
                }
            }
        }
        return box
    }

    /** All cluster AABBs, indexed by [ClusterGridConfig.clusterIndex]. */
    public fun allClusterAabbs(): List<ViewAabb> =
        List(config.clusterCount) { index ->
            val tileX = index % config.tilesX
            val tileY = (index / config.tilesX) % config.tilesY
            val slice = index / (config.tilesX * config.tilesY)
            clusterAabb(tileX, tileY, slice)
        }

    /**
     * Tile range a view-space sphere can touch, from projecting its
     * bounds. Used to avoid testing every cluster for every light:
     * assignment iterates only this window × the depth-slice window.
     */
    public fun tileRangeForSphere(
        viewCenter: Vec3,
        radius: Float,
    ): IntRange2D {
        val depth = -viewCenter.z
        if (depth + radius <= 0f) return IntRange2D.EMPTY
        // Project at the closest depth the sphere reaches (widest spread).
        val closestDepth = max(depth - radius, config.near)
        val halfWidthAtDepth = tanHalfFovX * closestDepth
        val halfHeightAtDepth = tanHalfFovY * closestDepth
        val ndcX0 = (viewCenter.x - radius) / halfWidthAtDepth
        val ndcX1 = (viewCenter.x + radius) / halfWidthAtDepth
        val ndcY0 = (viewCenter.y - radius) / halfHeightAtDepth
        val ndcY1 = (viewCenter.y + radius) / halfHeightAtDepth
        val tileX0 = floor((ndcX0 * 0.5f + 0.5f) * config.tilesX).toInt()
        val tileX1 = floor((ndcX1 * 0.5f + 0.5f) * config.tilesX).toInt()
        // Screen v grows downward, NDC y upward.
        val tileY0 = floor((0.5f - ndcY1 * 0.5f) * config.tilesY).toInt()
        val tileY1 = floor((0.5f - ndcY0 * 0.5f) * config.tilesY).toInt()
        return IntRange2D(
            x0 = tileX0.coerceIn(0, config.tilesX - 1),
            x1 = tileX1.coerceIn(0, config.tilesX - 1),
            y0 = tileY0.coerceIn(0, config.tilesY - 1),
            y1 = tileY1.coerceIn(0, config.tilesY - 1),
        )
    }

    /** Depth-slice range a view-space sphere can touch. */
    public fun sliceRangeForSphere(
        viewCenter: Vec3,
        radius: Float,
    ): IntRange {
        val depth = -viewCenter.z
        val nearest = depth - radius
        val farthest = depth + radius
        if (farthest <= 0f) return IntRange.EMPTY
        return config.sliceForDepth(max(nearest, config.near))..config.sliceForDepth(min(farthest, config.far))
    }
}

/** Inclusive 2D integer range (tile window). */
public data class IntRange2D(
    public val x0: Int,
    public val x1: Int,
    public val y0: Int,
    public val y1: Int,
) {
    public val isEmpty: Boolean
        get() = x1 < x0 || y1 < y0

    public val count: Int
        get() = if (isEmpty) 0 else (x1 - x0 + 1) * (y1 - y0 + 1)

    public companion object {
        public val EMPTY: IntRange2D = IntRange2D(0, -1, 0, -1)
    }
}

/** One punctual light flattened for clustering (world space). */
public data class ClusterLight(
    public val position: Vec3,
    public val color: Color,
    public val intensity: Float,
    /** Influence radius; lights past it contribute exactly zero. */
    public val radius: Float,
    /** Spot axis (unit), or ZERO for point lights. */
    public val spotDirection: Vec3 = Vec3.ZERO,
    public val cosInnerCone: Float = -1f,
    public val cosOuterCone: Float = -1f,
) {
    init {
        require(radius > 0f) { "light radius must be positive" }
        require(intensity >= 0f) { "intensity must be >= 0" }
    }

    public val isSpot: Boolean
        get() = spotDirection.lengthSquared() > 0f

    public companion object {
        /**
         * Radius at which a point light's radiance falls below
         * [threshold] (default ~1/256 of full): solves intensity/r^2 =
         * threshold, clamped by the light's authored range when set.
         */
        public fun influenceRadius(
            intensity: Float,
            range: Float,
            threshold: Float = 1f / 256f,
        ): Float {
            require(threshold > 0f) { "threshold must be positive" }
            val byIntensity = sqrt(max(intensity, 0f) / threshold)
            val radius = if (range > 0f) min(byIntensity, range) else byIntensity
            return max(radius, 0.01f)
        }

        public fun fromPointLight(light: PointLight): ClusterLight =
            ClusterLight(
                position = light.position,
                color = light.color,
                intensity = light.intensity,
                radius = influenceRadius(light.intensity, light.range),
            )

        public fun fromSpotLight(light: SpotLight): ClusterLight =
            ClusterLight(
                position = light.position,
                color = light.color,
                intensity = light.intensity,
                radius = influenceRadius(light.intensity, light.range),
                spotDirection = light.direction.normalized(),
                cosInnerCone = kotlin.math.cos(light.innerConeRadians),
                cosOuterCone = kotlin.math.cos(light.outerConeRadians),
            )
    }
}

/** Result of one assignment pass. */
public class ClusterAssignment(
    public val config: ClusterGridConfig,
    /** Per-cluster light indices, each capped at maxLightsPerCluster. */
    public val clusterLights: List<IntArray>,
    /** Lights dropped because a cluster was full (per cluster). */
    public val overflowPerCluster: IntArray,
    public val totalAssignments: Int,
) {
    public val maxLightsInAnyCluster: Int
        get() = clusterLights.maxOfOrNull { it.size } ?: 0

    public val overflowTotal: Int
        get() = overflowPerCluster.sum()

    public val averageLightsPerCluster: Float
        get() = if (clusterLights.isEmpty()) 0f else totalAssignments.toFloat() / clusterLights.size

    /** Histogram: bucket i = clusters holding i lights (last = capped). */
    public fun histogram(): IntArray {
        val buckets = IntArray(config.maxLightsPerCluster + 1)
        for (lights in clusterLights) buckets[lights.size]++
        return buckets
    }

    public fun describe(): String =
        "clusters=${config.clusterCount} assignments=$totalAssignments " +
            "avg=${"%.2f".format(averageLightsPerCluster)} max=$maxLightsInAnyCluster " +
            "overflow=$overflowTotal"
}

/**
 * Assignment + buffer packing. [viewMatrix] transforms world to view
 * space (camera at origin looking down -Z), matching PbrCamera.
 */
public object ClusteredLighting {
    public fun assign(
        grid: ClusterGrid,
        lights: List<ClusterLight>,
        viewMatrix: dev.ma3d.math.Mat4,
    ): ClusterAssignment {
        val config = grid.config
        val aabbs = grid.allClusterAabbs()
        val perCluster = Array(config.clusterCount) { mutableListOf<Int>() }
        val overflow = IntArray(config.clusterCount)
        lights.forEachIndexed { lightIndex, light ->
            val viewCenter = viewMatrix.transformPoint(light.position)
            val tiles = grid.tileRangeForSphere(viewCenter, light.radius)
            val slices = grid.sliceRangeForSphere(viewCenter, light.radius)
            if (tiles.isEmpty || slices.isEmpty()) return@forEachIndexed
            for (slice in slices) {
                for (tileY in tiles.y0..tiles.y1) {
                    for (tileX in tiles.x0..tiles.x1) {
                        val cluster = config.clusterIndex(tileX, tileY, slice)
                        if (!aabbs[cluster].intersectsSphere(viewCenter, light.radius)) continue
                        if (perCluster[cluster].size < config.maxLightsPerCluster) {
                            perCluster[cluster] += lightIndex
                        } else {
                            overflow[cluster]++
                        }
                    }
                }
            }
        }
        val frozen = perCluster.map { it.toIntArray() }
        return ClusterAssignment(
            config = config,
            clusterLights = frozen,
            overflowPerCluster = overflow,
            totalAssignments = frozen.sumOf { it.size },
        )
    }

    /**
     * std430 layout of the light buffer the shader reads:
     * struct ClusterLight { vec4 positionRadius; vec4 colorIntensity;
     * vec4 spotDirCosOuter; vec4 spotCosInnerPad; } — 64 bytes each,
     * positions in view space so the shader needs no extra transform.
     */
    public const val LIGHT_STRIDE_BYTES: Int = 64

    public fun packLights(
        lights: List<ClusterLight>,
        viewMatrix: dev.ma3d.math.Mat4,
    ): ByteArray {
        val buffer =
            ByteBuffer.allocate(lights.size * LIGHT_STRIDE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (light in lights) {
            val viewPosition = viewMatrix.transformPoint(light.position)
            val viewSpot =
                if (light.isSpot) {
                    viewMatrix.transformDirection(light.spotDirection).normalized()
                } else {
                    Vec3.ZERO
                }
            buffer.putFloat(viewPosition.x)
            buffer.putFloat(viewPosition.y)
            buffer.putFloat(viewPosition.z)
            buffer.putFloat(light.radius)
            buffer.putFloat(light.color.r)
            buffer.putFloat(light.color.g)
            buffer.putFloat(light.color.b)
            buffer.putFloat(light.intensity)
            buffer.putFloat(viewSpot.x)
            buffer.putFloat(viewSpot.y)
            buffer.putFloat(viewSpot.z)
            buffer.putFloat(light.cosOuterCone)
            buffer.putFloat(light.cosInnerCone)
            buffer.putFloat(0f)
            buffer.putFloat(0f)
            buffer.putFloat(0f)
        }
        return buffer.array()
    }

    /**
     * std430 layout of the cluster index buffer: per cluster a uint
     * count followed by maxLightsPerCluster uint indices (unused slots
     * zeroed). Fixed stride keeps the shader addressing trivial.
     */
    public fun packClusterIndices(assignment: ClusterAssignment): ByteArray {
        val config = assignment.config
        val buffer =
            ByteBuffer.allocate(config.indexBufferBytes.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        for (lights in assignment.clusterLights) {
            buffer.putInt(lights.size)
            for (slot in 0 until config.maxLightsPerCluster) {
                buffer.putInt(if (slot < lights.size) lights[slot] else 0)
            }
        }
        return buffer.array()
    }

    /** Inverse of [packClusterIndices] for verification and tooling. */
    public fun unpackClusterIndices(
        bytes: ByteArray,
        config: ClusterGridConfig,
    ): List<IntArray> {
        require(bytes.size.toLong() == config.indexBufferBytes) {
            "cluster index buffer ${bytes.size} bytes, expected ${config.indexBufferBytes}"
        }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return List(config.clusterCount) {
            val count = buffer.int
            val indices = IntArray(count)
            for (slot in 0 until config.maxLightsPerCluster) {
                val value = buffer.int
                if (slot < count) indices[slot] = value
            }
            indices
        }
    }

    /**
     * CPU reference: total incident radiance at a world [point] from the
     * lights of one cluster only. Must match evaluating every light and
     * filtering by radius — that equality is the assignment correctness
     * test, and the shader mirrors this math.
     */
    public fun radianceFromCluster(
        lights: List<ClusterLight>,
        lightIndices: IntArray,
        point: Vec3,
        normal: Vec3,
    ): Vec3 {
        var total = Vec3.ZERO
        for (index in lightIndices) {
            total += radianceFromLight(lights[index], point, normal)
        }
        return total
    }

    public fun radianceFromAllLights(
        lights: List<ClusterLight>,
        point: Vec3,
        normal: Vec3,
    ): Vec3 {
        var total = Vec3.ZERO
        for (light in lights) {
            if (light.position.distanceTo(point) <= light.radius) {
                total += radianceFromLight(light, point, normal)
            }
        }
        return total
    }

    private fun radianceFromLight(
        light: ClusterLight,
        point: Vec3,
        normal: Vec3,
    ): Vec3 {
        val toLight = light.position - point
        val distance = max(toLight.length(), 0.01f)
        if (distance > light.radius) return Vec3.ZERO
        val direction = toLight / distance
        val nDotL = max(normal.normalized().dot(direction), 0f)
        if (nDotL == 0f) return Vec3.ZERO
        // Windowed inverse-square, same falloff as PointLight.radianceAt.
        val ratio = distance / light.radius
        val window = (1f - ratio.pow(4)).coerceIn(0f, 1f)
        var attenuation = window * window / (distance * distance)
        if (light.isSpot) {
            val cosAngle = light.spotDirection.normalized().dot((point - light.position).normalized())
            val cone =
                when {
                    cosAngle <= light.cosOuterCone -> 0f
                    cosAngle >= light.cosInnerCone -> 1f
                    else -> {
                        val t =
                            (cosAngle - light.cosOuterCone) /
                                (light.cosInnerCone - light.cosOuterCone)
                        t * t * (3f - 2f * t)
                    }
                }
            attenuation *= cone
        }
        val scale = light.intensity * attenuation * nDotL
        return Vec3(light.color.r * scale, light.color.g * scale, light.color.b * scale)
    }

    /**
     * Workgroup count for the GPU assignment dispatch: one invocation
     * per cluster, 64-thread groups (the shape the compute shader uses).
     */
    public fun assignmentDispatchGroups(config: ClusterGridConfig): Int = ceil(config.clusterCount / 64.0).toInt()
}
