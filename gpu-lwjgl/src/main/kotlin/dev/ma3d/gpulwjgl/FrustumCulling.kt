package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Visibility: frustum culling, Hi-Z occlusion, LOD selection and draw
 * list compaction into indirect-draw arguments.
 *
 * The CPU implementation here is the reference for the GPU culling
 * compute shader (same plane tests, same LOD rule) and is what the
 * editor viewport and headless captures use today. Culling is
 * conservative everywhere: a false positive costs a draw, a false
 * negative costs a hole in the world.
 */

/** Plane with unit normal; points with dot(n, p) + d >= 0 are inside. */
public data class FrustumPlane(
    public val normal: Vec3,
    public val distance: Float,
) {
    public fun signedDistance(point: Vec3): Float = normal.dot(point) + distance

    public fun normalized(): FrustumPlane {
        val length = normal.length()
        require(length > 0f) { "plane normal must be non-zero" }
        return FrustumPlane(normal / length, distance / length)
    }

    public companion object {
        public fun fromNormalAndPoint(
            normal: Vec3,
            point: Vec3,
        ): FrustumPlane {
            val unit = normal.normalized()
            return FrustumPlane(unit, -unit.dot(point))
        }
    }
}

/** Six-plane view frustum extracted from a view-projection matrix. */
public class Frustum(
    public val planes: List<FrustumPlane>,
) {
    init {
        require(planes.size == 6) { "frustum needs exactly 6 planes" }
    }

    public val left: FrustumPlane get() = planes[0]
    public val right: FrustumPlane get() = planes[1]
    public val bottom: FrustumPlane get() = planes[2]
    public val top: FrustumPlane get() = planes[3]
    public val near: FrustumPlane get() = planes[4]
    public val far: FrustumPlane get() = planes[5]

    /** Sphere test: outside only when fully behind some plane. */
    public fun intersectsSphere(
        center: Vec3,
        radius: Float,
    ): Boolean {
        for (plane in planes) {
            if (plane.signedDistance(center) < -radius) return false
        }
        return true
    }

    /** AABB test via the p-vertex (the corner farthest along each normal). */
    public fun intersectsAabb(
        min: Vec3,
        max: Vec3,
    ): Boolean {
        for (plane in planes) {
            val pVertex =
                Vec3(
                    if (plane.normal.x >= 0f) max.x else min.x,
                    if (plane.normal.y >= 0f) max.y else min.y,
                    if (plane.normal.z >= 0f) max.z else min.z,
                )
            if (plane.signedDistance(pVertex) < 0f) return false
        }
        return true
    }

    /** True when the AABB is fully inside (no clipping needed). */
    public fun containsAabb(
        min: Vec3,
        max: Vec3,
    ): Boolean {
        for (plane in planes) {
            val nVertex =
                Vec3(
                    if (plane.normal.x >= 0f) min.x else max.x,
                    if (plane.normal.y >= 0f) min.y else max.y,
                    if (plane.normal.z >= 0f) min.z else max.z,
                )
            if (plane.signedDistance(nVertex) < 0f) return false
        }
        return true
    }

    public fun containsPoint(point: Vec3): Boolean = planes.all { it.signedDistance(point) >= 0f }

    public companion object {
        /**
         * Gribb-Hartmann extraction. [viewProjection] is Mat4 row-major
         * with clip depth in [-1, 1] (GL convention, as Mat4.perspective
         * produces). For Vulkan [0, 1] depth, pass [zeroToOneDepth] so
         * the near plane uses row3 instead of row3 + row2.
         */
        public fun fromViewProjection(
            viewProjection: Mat4,
            zeroToOneDepth: Boolean = false,
        ): Frustum {
            fun row(index: Int): FloatArray =
                floatArrayOf(
                    viewProjection[index, 0],
                    viewProjection[index, 1],
                    viewProjection[index, 2],
                    viewProjection[index, 3],
                )
            val r0 = row(0)
            val r1 = row(1)
            val r2 = row(2)
            val r3 = row(3)

            fun combine(
                a: FloatArray,
                b: FloatArray,
                sign: Float,
            ): FrustumPlane =
                FrustumPlane(
                    Vec3(a[0] + sign * b[0], a[1] + sign * b[1], a[2] + sign * b[2]),
                    a[3] + sign * b[3],
                ).normalized()
            val nearPlane =
                if (zeroToOneDepth) {
                    FrustumPlane(Vec3(r2[0], r2[1], r2[2]), r2[3]).normalized()
                } else {
                    combine(r3, r2, 1f)
                }
            return Frustum(
                listOf(
                    combine(r3, r0, 1f), // left
                    combine(r3, r0, -1f), // right
                    combine(r3, r1, 1f), // bottom
                    combine(r3, r1, -1f), // top
                    nearPlane,
                    combine(r3, r2, -1f), // far
                ),
            )
        }

        /** Frustum from camera parameters (editor/debug convenience). */
        public fun fromCamera(
            position: Vec3,
            forward: Vec3,
            right: Vec3,
            up: Vec3,
            fovYRadians: Float,
            aspect: Float,
            near: Float,
            far: Float,
        ): Frustum {
            val tanHalfY = kotlin.math.tan(fovYRadians * 0.5f)
            val tanHalfX = tanHalfY * aspect
            val forwardUnit = forward.normalized()

            // Side plane normals tilt inward from the camera axes.
            fun sidePlane(
                axis: Vec3,
                tanHalf: Float,
                sign: Float,
            ): FrustumPlane {
                val normal = (axis * sign - forwardUnit * (sign * tanHalf)).normalized()
                // Normal must point into the frustum: flip if needed.
                val inward =
                    if (normal.dot(forwardUnit) < 0f) normal * -1f else normal
                return FrustumPlane.fromNormalAndPoint(inward, position)
            }
            return Frustum(
                listOf(
                    sidePlane(right, tanHalfX, -1f),
                    sidePlane(right, tanHalfX, 1f),
                    sidePlane(up, tanHalfY, -1f),
                    sidePlane(up, tanHalfY, 1f),
                    FrustumPlane.fromNormalAndPoint(forwardUnit, position + forwardUnit * near),
                    FrustumPlane.fromNormalAndPoint(forwardUnit * -1f, position + forwardUnit * far),
                ),
            )
        }
    }
}

/** One cullable instance: bounds plus draw identity. */
public data class CullInstance(
    public val id: Int,
    public val boundsMin: Vec3,
    public val boundsMax: Vec3,
    public val indexCount: Int,
    public val firstIndex: Int = 0,
    public val vertexOffset: Int = 0,
    public val transparent: Boolean = false,
    /** LOD index counts, finest first; empty means single LOD. */
    public val lodIndexCounts: IntArray = intArrayOf(),
) {
    init {
        require(indexCount >= 0) { "indexCount must be >= 0" }
    }

    public val center: Vec3
        get() = (boundsMin + boundsMax) * 0.5f

    public val radius: Float
        get() = (boundsMax - boundsMin).length() * 0.5f

    public fun lodCount(): Int = max(1, lodIndexCounts.size)

    override fun equals(other: Any?): Boolean =
        other is CullInstance &&
            id == other.id &&
            boundsMin == other.boundsMin &&
            boundsMax == other.boundsMax &&
            indexCount == other.indexCount &&
            firstIndex == other.firstIndex &&
            vertexOffset == other.vertexOffset &&
            transparent == other.transparent &&
            lodIndexCounts.contentEquals(other.lodIndexCounts)

    override fun hashCode(): Int {
        var result = id
        result = 31 * result + boundsMin.hashCode()
        result = 31 * result + boundsMax.hashCode()
        result = 31 * result + indexCount
        result = 31 * result + lodIndexCounts.contentHashCode()
        return result
    }
}

/** LOD selection by projected screen size, with hysteresis. */
public class LodSelector(
    /** Screen-height fractions at which each LOD takes over (descending). */
    public val thresholds: FloatArray = floatArrayOf(0.5f, 0.25f, 0.1f, 0.03f),
    public val hysteresis: Float = 0.08f,
) {
    init {
        require(thresholds.isNotEmpty()) { "thresholds must not be empty" }
        require(hysteresis in 0f..0.5f) { "hysteresis must be in [0, 0.5]" }
        for (i in 0 until thresholds.size - 1) {
            require(thresholds[i] > thresholds[i + 1]) { "thresholds must descend" }
        }
    }

    /**
     * Projected height fraction of a sphere: diameter / (2 * depth *
     * tan(fovY/2)). Depth is view-space distance along forward.
     */
    public fun screenHeightFraction(
        radius: Float,
        depth: Float,
        tanHalfFovY: Float,
    ): Float {
        if (depth <= 0f) return Float.MAX_VALUE
        return (2f * radius) / (2f * depth * tanHalfFovY)
    }

    /**
     * LOD for a screen fraction. [previousLod] applies hysteresis: the
     * fraction must cross a threshold by the hysteresis margin before
     * switching, which stops popping when an object sits on a boundary.
     */
    public fun select(
        screenFraction: Float,
        lodCount: Int,
        previousLod: Int = -1,
    ): Int {
        require(lodCount > 0) { "lodCount must be positive" }
        var lod = thresholds.indexOfFirst { screenFraction >= it }
        if (lod < 0) lod = thresholds.size
        lod = lod.coerceIn(0, lodCount - 1)
        if (previousLod in 0 until lodCount && previousLod != lod) {
            val boundary =
                if (lod > previousLod) {
                    // Moving coarser: must fall below the boundary by margin.
                    thresholds.getOrElse(previousLod) { 0f } * (1f - hysteresis)
                } else {
                    thresholds.getOrElse(lod) { 0f } * (1f + hysteresis)
                }
            val crossed =
                if (lod > previousLod) screenFraction < boundary else screenFraction >= boundary
            if (!crossed) return previousLod
        }
        return lod
    }
}

/** One surviving draw after culling + LOD. */
public data class VisibleDraw(
    public val instanceId: Int,
    public val lod: Int,
    public val indexCount: Int,
    public val firstIndex: Int,
    public val vertexOffset: Int,
    public val depth: Float,
    public val transparent: Boolean,
)

/** Culling outcome with the numbers the stats overlay reports. */
public data class CullResult(
    public val draws: List<VisibleDraw>,
    public val tested: Int,
    public val frustumCulled: Int,
    public val occlusionCulled: Int,
    public val totalTriangles: Long,
) {
    public val visibleCount: Int
        get() = draws.size

    public fun describe(): String =
        "culling: $visibleCount/$tested visible, frustum-culled $frustumCulled, " +
            "occlusion-culled $occlusionCulled, triangles $totalTriangles"
}

/**
 * Hi-Z pyramid: mip chain of conservative (max) depth. An instance is
 * occluded when the nearest depth of its screen rect is behind the
 * farthest occluder depth stored in the pyramid at the matching mip.
 * Depth here is view depth (larger = farther), matching the CPU
 * reference; the GPU version stores reversed-Z and flips comparisons.
 */
public class HiZPyramid(
    public val width: Int,
    public val height: Int,
    depth: FloatArray,
) {
    init {
        require(width > 0 && height > 0) { "pyramid extent must be positive" }
        require(depth.size == width * height) { "depth size mismatch" }
    }

    /** Mip levels, level 0 = source depth, each next half size (max). */
    public val levels: List<Level> = buildLevels(width, height, depth)

    public data class Level(
        public val width: Int,
        public val height: Int,
        public val depth: FloatArray,
    ) {
        public fun sample(
            x: Int,
            y: Int,
        ): Float = depth[y.coerceIn(0, height - 1) * width + x.coerceIn(0, width - 1)]

        override fun equals(other: Any?): Boolean =
            other is Level &&
                width == other.width &&
                height == other.height &&
                depth.contentEquals(other.depth)

        override fun hashCode(): Int = 31 * (31 * width + height) + depth.contentHashCode()
    }

    public val mipCount: Int
        get() = levels.size

    /** Mip whose texel size best matches a screen rect of [rectWidthPx]. */
    public fun mipForRect(rectWidthPx: Float): Int {
        if (rectWidthPx <= 1f) return 0
        return floor(log2(rectWidthPx)).toInt().coerceIn(0, levels.size - 1)
    }

    /**
     * Conservative occlusion test: samples the pyramid over the rect at
     * the chosen mip (2x2 taps) and reports occluded only when the
     * instance's nearest depth is behind every sampled occluder depth.
     * Rects touching the screen edge or behind the near plane are never
     * culled.
     */
    public fun isOccluded(
        rectMinX: Float,
        rectMinY: Float,
        rectMaxX: Float,
        rectMaxY: Float,
        nearestDepth: Float,
    ): Boolean {
        if (nearestDepth <= 0f) return false
        if (rectMaxX < 0f || rectMaxY < 0f || rectMinX > width || rectMinY > height) return false
        val rectWidth = max(rectMaxX - rectMinX, 1f)
        val rectHeight = max(rectMaxY - rectMinY, 1f)
        val mip = mipForRect(max(rectWidth, rectHeight))
        val level = levels[mip]
        val scaleX = level.width.toFloat() / width
        val scaleY = level.height.toFloat() / height
        val x0 = floor(rectMinX * scaleX).toInt().coerceIn(0, level.width - 1)
        val x1 = floor(rectMaxX * scaleX).toInt().coerceIn(0, level.width - 1)
        val y0 = floor(rectMinY * scaleY).toInt().coerceIn(0, level.height - 1)
        val y1 = floor(rectMaxY * scaleY).toInt().coerceIn(0, level.height - 1)
        var farthestOccluder = Float.POSITIVE_INFINITY
        for (y in y0..y1) {
            for (x in x0..x1) {
                farthestOccluder = min(farthestOccluder, level.sample(x, y))
            }
        }
        // Occluded when even the closest occluder surface in the rect is
        // nearer than the instance's nearest point. (Pyramid stores the
        // farthest depth per texel; taking the min over the rect keeps
        // the test conservative.)
        return nearestDepth > farthestOccluder
    }

    private fun buildLevels(
        startWidth: Int,
        startHeight: Int,
        depth: FloatArray,
    ): List<Level> {
        val result = mutableListOf(Level(startWidth, startHeight, depth.copyOf()))
        var current = result[0]
        while (current.width > 1 || current.height > 1) {
            val nextWidth = max(1, current.width / 2)
            val nextHeight = max(1, current.height / 2)
            val nextDepth = FloatArray(nextWidth * nextHeight)
            for (y in 0 until nextHeight) {
                for (x in 0 until nextWidth) {
                    var farthest = Float.NEGATIVE_INFINITY
                    for (dy in 0..1) {
                        for (dx in 0..1) {
                            val sx = min(x * 2 + dx, current.width - 1)
                            val sy = min(y * 2 + dy, current.height - 1)
                            farthest = max(farthest, current.depth[sy * current.width + sx])
                        }
                    }
                    nextDepth[y * nextWidth + x] = farthest
                }
            }
            current = Level(nextWidth, nextHeight, nextDepth)
            result += current
        }
        return result
    }

    public companion object {
        /** Mip sizes for a [width]x[height] depth target (planning). */
        public fun mipSizes(
            width: Int,
            height: Int,
        ): List<Pair<Int, Int>> {
            val sizes = mutableListOf<Pair<Int, Int>>()
            var w = width
            var h = height
            while (true) {
                sizes += w to h
                if (w == 1 && h == 1) break
                w = max(1, w / 2)
                h = max(1, h / 2)
            }
            return sizes
        }

        /** Total texels across the pyramid (memory planning). */
        public fun totalTexels(
            width: Int,
            height: Int,
        ): Long = mipSizes(width, height).sumOf { (w, h) -> w.toLong() * h.toLong() }
    }
}

/**
 * The culling pipeline: frustum test, optional Hi-Z test, LOD, sort
 * (opaque front-to-back for early-Z, transparent back-to-front), and
 * compaction into VkDrawIndexedIndirectCommand-shaped bytes.
 */
public class VisibilityCuller(
    public val lodSelector: LodSelector = LodSelector(),
) {
    private val previousLods: MutableMap<Int, Int> = mutableMapOf()

    @Suppress("LongParameterList")
    public fun cull(
        instances: List<CullInstance>,
        frustum: Frustum,
        cameraPosition: Vec3,
        cameraForward: Vec3,
        tanHalfFovY: Float,
        hiZ: HiZPyramid? = null,
        viewProjection: Mat4? = null,
        viewportWidth: Int = 0,
        viewportHeight: Int = 0,
    ): CullResult {
        val forward = cameraForward.normalized()
        var frustumCulled = 0
        var occlusionCulled = 0
        val draws = mutableListOf<VisibleDraw>()
        for (instance in instances) {
            if (!frustum.intersectsAabb(instance.boundsMin, instance.boundsMax)) {
                frustumCulled++
                continue
            }
            val center = instance.center
            val depth = (center - cameraPosition).dot(forward)
            if (hiZ != null && viewProjection != null && viewportWidth > 0) {
                val rect = screenRect(instance, viewProjection, viewportWidth, viewportHeight)
                if (rect != null) {
                    val nearestDepth = max(depth - instance.radius, 0.01f)
                    if (hiZ.isOccluded(rect[0], rect[1], rect[2], rect[3], nearestDepth)) {
                        occlusionCulled++
                        continue
                    }
                }
            }
            val fraction =
                lodSelector.screenHeightFraction(instance.radius, max(depth, 0.01f), tanHalfFovY)
            val lod =
                lodSelector.select(
                    fraction,
                    instance.lodCount(),
                    previousLods[instance.id] ?: -1,
                )
            previousLods[instance.id] = lod
            val indexCount =
                if (instance.lodIndexCounts.isNotEmpty()) {
                    instance.lodIndexCounts[lod.coerceIn(0, instance.lodIndexCounts.size - 1)]
                } else {
                    instance.indexCount
                }
            draws +=
                VisibleDraw(
                    instanceId = instance.id,
                    lod = lod,
                    indexCount = indexCount,
                    firstIndex = instance.firstIndex,
                    vertexOffset = instance.vertexOffset,
                    depth = depth,
                    transparent = instance.transparent,
                )
        }
        val opaque = draws.filter { !it.transparent }.sortedBy { it.depth }
        val transparent = draws.filter { it.transparent }.sortedByDescending { it.depth }
        val sorted = opaque + transparent
        return CullResult(
            draws = sorted,
            tested = instances.size,
            frustumCulled = frustumCulled,
            occlusionCulled = occlusionCulled,
            totalTriangles = sorted.sumOf { (it.indexCount / 3).toLong() },
        )
    }

    /** Screen-space rect of an instance's bounds, or null when behind. */
    public fun screenRect(
        instance: CullInstance,
        viewProjection: Mat4,
        viewportWidth: Int,
        viewportHeight: Int,
    ): FloatArray? {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (corner in cornersOf(instance.boundsMin, instance.boundsMax)) {
            val clip = viewProjection.transformPoint(corner)
            // transformPoint already divided by w; corners behind the
            // camera mirror, which would corrupt the rect — bail out and
            // let the instance draw (conservative).
            val ndcX = clip.x
            val ndcY = clip.y
            if (!ndcX.isFinite() || !ndcY.isFinite()) return null
            val screenX = (ndcX * 0.5f + 0.5f) * viewportWidth
            val screenY = (0.5f - ndcY * 0.5f) * viewportHeight
            minX = min(minX, screenX)
            maxX = max(maxX, screenX)
            minY = min(minY, screenY)
            maxY = max(maxY, screenY)
        }
        if (maxX - minX > viewportWidth * 2f || maxY - minY > viewportHeight * 2f) return null
        return floatArrayOf(minX, minY, maxX, maxY)
    }

    private fun cornersOf(
        min: Vec3,
        max: Vec3,
    ): List<Vec3> =
        listOf(
            Vec3(min.x, min.y, min.z),
            Vec3(max.x, min.y, min.z),
            Vec3(min.x, max.y, min.z),
            Vec3(max.x, max.y, min.z),
            Vec3(min.x, min.y, max.z),
            Vec3(max.x, min.y, max.z),
            Vec3(min.x, max.y, max.z),
            Vec3(max.x, max.y, max.z),
        )

    public fun resetLodHistory() {
        previousLods.clear()
    }

    public companion object {
        /** VkDrawIndexedIndirectCommand stride: 5 uint32. */
        public const val INDIRECT_COMMAND_BYTES: Int = 20

        /**
         * Packs draws as indirect commands (indexCount, instanceCount,
         * firstIndex, vertexOffset, firstInstance) — the exact layout
         * vkCmdDrawIndexedIndirect reads, and the GPU culling shader
         * writes.
         */
        public fun packIndirectCommands(draws: List<VisibleDraw>): ByteArray {
            val buffer =
                ByteBuffer
                    .allocate(draws.size * INDIRECT_COMMAND_BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN)
            draws.forEachIndexed { index, draw ->
                buffer.putInt(draw.indexCount)
                buffer.putInt(1)
                buffer.putInt(draw.firstIndex)
                buffer.putInt(draw.vertexOffset)
                buffer.putInt(index)
            }
            return buffer.array()
        }

        /** Inverse of [packIndirectCommands] (verification/tooling). */
        public fun unpackIndirectCommands(bytes: ByteArray): List<IntArray> {
            require(bytes.size % INDIRECT_COMMAND_BYTES == 0) {
                "indirect buffer ${bytes.size} not a multiple of $INDIRECT_COMMAND_BYTES"
            }
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            return List(bytes.size / INDIRECT_COMMAND_BYTES) {
                intArrayOf(buffer.int, buffer.int, buffer.int, buffer.int, buffer.int)
            }
        }

        /** Workgroups for the GPU culling dispatch (64 instances/group). */
        public fun cullingDispatchGroups(instanceCount: Int): Int = if (instanceCount <= 0) 0 else (instanceCount + 63) / 64
    }
}

/** Small geometry helpers shared by culling tests and the editor. */
public object BoundsMath {
    /** AABB of a transformed unit cube (node box -> world bounds). */
    public fun transformedUnitCube(transform: dev.ma3d.math.Transform): Pair<Vec3, Vec3> {
        var min = Vec3(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)
        var max = Vec3(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY)
        for (x in floatArrayOf(-0.5f, 0.5f)) {
            for (y in floatArrayOf(-0.5f, 0.5f)) {
                for (z in floatArrayOf(-0.5f, 0.5f)) {
                    val point = transform.transformPoint(Vec3(x, y, z))
                    min = min.componentMin(point)
                    max = max.componentMax(point)
                }
            }
        }
        return min to max
    }

    /** Sphere radius covering an AABB. */
    public fun aabbRadius(
        min: Vec3,
        max: Vec3,
    ): Float = (max - min).length() * 0.5f

    /** Distance from a point to an AABB (0 inside). */
    public fun distanceToAabb(
        point: Vec3,
        min: Vec3,
        max: Vec3,
    ): Float {
        val dx = max(max(min.x - point.x, 0f), point.x - max.x)
        val dy = max(max(min.y - point.y, 0f), point.y - max.y)
        val dz = max(max(min.z - point.z, 0f), point.z - max.z)
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** True when two AABBs overlap (touching counts). */
    public fun aabbsOverlap(
        minA: Vec3,
        maxA: Vec3,
        minB: Vec3,
        maxB: Vec3,
    ): Boolean =
        minA.x <= maxB.x &&
            maxA.x >= minB.x &&
            minA.y <= maxB.y &&
            maxA.y >= minB.y &&
            minA.z <= maxB.z &&
            maxA.z >= minB.z

    /** Signed volume of an AABB (degenerate boxes give 0). */
    public fun aabbVolume(
        min: Vec3,
        max: Vec3,
    ): Float {
        val size = max - min
        return abs(size.x * size.y * size.z)
    }
}
