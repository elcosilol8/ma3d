package dev.ma3d.editor.gui

import dev.ma3d.editor.GizmoMode
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * ID-buffer picking and gizmo overlay geometry.
 *
 * Ray picking against node boxes is exact for boxes, but the moment
 * meshes replace boxes the editor needs per-pixel identity: render each
 * node with a unique colour, read the pixel under the cursor. This
 * file defines that scheme (24-bit ID encoding shared with a future GPU
 * ID pass), a CPU ID rasterizer over the same node boxes the frame
 * source draws, and the pure geometry of the gizmo overlay (axis lines,
 * plane quads, rotate rings) as a draw list the Compose canvas renders
 * over the GPU frame — testable without a window.
 */

/** 24-bit node ID <-> RGB encoding for ID passes (0 = background). */
public object PickIdEncoding {
    public const val MAX_ID: Int = 0xFF_FFFF

    /** Encodes a 1-based node index as packed RGB (alpha 255). */
    public fun encode(index: Int): Int {
        require(index in 0..MAX_ID) { "pick id $index out of 24-bit range" }
        val id = index + 1
        val r = (id shr 16) and 0xFF
        val g = (id shr 8) and 0xFF
        val b = id and 0xFF
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** Decodes packed ARGB/RGBA bytes to a node index, -1 = background. */
    public fun decodeArgb(argb: Int): Int {
        val id = argb and 0xFF_FFFF
        return if (id == 0) -1 else id - 1
    }

    /** Decodes one RGBA8 pixel (bytes at [offset]) to a node index. */
    public fun decodeRgba(
        pixels: ByteArray,
        offset: Int,
    ): Int {
        val r = pixels[offset].toInt() and 0xFF
        val g = pixels[offset + 1].toInt() and 0xFF
        val b = pixels[offset + 2].toInt() and 0xFF
        val id = (r shl 16) or (g shl 8) or b
        return if (id == 0) -1 else id - 1
    }
}

/**
 * CPU ID buffer over node boxes: depth-tested triangle rasterization
 * storing the winning node index per pixel. Matches the GPU frame's
 * geometry (unit cubes under world transforms), so a click picks what
 * the user sees, including occlusion.
 */
public class IdPickBuffer(
    public val width: Int,
    public val height: Int,
) {
    init {
        require(width > 0 && height > 0) { "pick buffer extent must be positive" }
    }

    /** Node index per pixel, -1 = background. */
    public val ids: IntArray = IntArray(width * height) { -1 }
    private val depth: FloatArray = FloatArray(width * height) { Float.POSITIVE_INFINITY }

    /** Rasterizes [nodes] from [camera]; returns covered pixel count. */
    public fun render(
        camera: OrbitCamera,
        nodes: List<FrameNodeBox>,
    ): Int {
        ids.fill(-1)
        depth.fill(Float.POSITIVE_INFINITY)
        val projector = Projector(camera, width.toFloat(), height.toFloat())
        nodes.forEachIndexed { index, node ->
            val corners = cubeCorners().map { node.worldTransform.transformPoint(it) }
            for (face in FACES) {
                rasterize(projector, corners[face[0]], corners[face[1]], corners[face[2]], index)
                rasterize(projector, corners[face[0]], corners[face[2]], corners[face[3]], index)
            }
        }
        return ids.count { it >= 0 }
    }

    private fun rasterize(
        projector: Projector,
        a: Vec3,
        b: Vec3,
        c: Vec3,
        index: Int,
    ) {
        val pa = projector.project(a)
        val pb = projector.project(b)
        val pc = projector.project(c)
        if (!pa.inFront || !pb.inFront || !pc.inFront) return
        val minX = max(0, min(pa.x, min(pb.x, pc.x)).toInt())
        val maxX = min(width - 1, max(pa.x, max(pb.x, pc.x)).toInt())
        val minY = max(0, min(pa.y, min(pb.y, pc.y)).toInt())
        val maxY = min(height - 1, max(pa.y, max(pb.y, pc.y)).toInt())
        if (minX > maxX || minY > maxY) return
        val denominator = (pb.y - pc.y) * (pa.x - pc.x) + (pc.x - pb.x) * (pa.y - pc.y)
        if (abs(denominator) < 1e-9f) return
        for (y in minY..maxY) {
            for (x in minX..maxX) {
                val px = x + 0.5f
                val py = y + 0.5f
                val w0 = ((pb.y - pc.y) * (px - pc.x) + (pc.x - pb.x) * (py - pc.y)) / denominator
                val w1 = ((pc.y - pa.y) * (px - pc.x) + (pa.x - pc.x) * (py - pc.y)) / denominator
                val w2 = 1f - w0 - w1
                if (w0 < 0f || w1 < 0f || w2 < 0f) continue
                val invDepth = w0 / pa.depth + w1 / pb.depth + w2 / pc.depth
                if (invDepth <= 0f) continue
                val pixelDepth = 1f / invDepth
                val offset = y * width + x
                if (pixelDepth < depth[offset]) {
                    depth[offset] = pixelDepth
                    ids[offset] = index
                }
            }
        }
    }

    /** Node index at a pixel, or -1 (background / outside). */
    public fun pick(
        x: Int,
        y: Int,
    ): Int {
        if (x !in 0 until width || y !in 0 until height) return -1
        return ids[y * width + x]
    }

    /**
     * Nearest node within [radiusPx] of a point (forgiving clicks on
     * thin/small nodes): expanding ring search, closest hit wins.
     */
    public fun pickWithRadius(
        x: Int,
        y: Int,
        radiusPx: Int,
    ): Int {
        require(radiusPx >= 0) { "radiusPx must be >= 0" }
        val direct = pick(x, y)
        if (direct >= 0) return direct
        var best = -1
        var bestDistance = Int.MAX_VALUE
        for (dy in -radiusPx..radiusPx) {
            for (dx in -radiusPx..radiusPx) {
                val candidate = pick(x + dx, y + dy)
                if (candidate < 0) continue
                val distance = dx * dx + dy * dy
                if (distance < bestDistance) {
                    bestDistance = distance
                    best = candidate
                }
            }
        }
        return best
    }

    /** Depth at a pixel (view depth), or +inf for background. */
    public fun depthAt(
        x: Int,
        y: Int,
    ): Float {
        if (x !in 0 until width || y !in 0 until height) return Float.POSITIVE_INFINITY
        return depth[y * width + x]
    }

    /** Pixel coverage per node index (selection outline / stats). */
    public fun coverageByNode(nodeCount: Int): IntArray {
        val coverage = IntArray(nodeCount)
        for (id in ids) {
            if (id in 0 until nodeCount) coverage[id]++
        }
        return coverage
    }

    /** Screen-space bounds of one node's pixels, or null when invisible. */
    public fun boundsOf(index: Int): IntArray? {
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (ids[y * width + x] == index) {
                    minX = min(minX, x)
                    maxX = max(maxX, x)
                    minY = min(minY, y)
                    maxY = max(maxY, y)
                }
            }
        }
        return if (maxX == Int.MIN_VALUE) null else intArrayOf(minX, minY, maxX, maxY)
    }

    private companion object {
        val FACES: List<IntArray> =
            listOf(
                intArrayOf(0, 1, 2, 3),
                intArrayOf(5, 4, 7, 6),
                intArrayOf(4, 0, 3, 7),
                intArrayOf(1, 5, 6, 2),
                intArrayOf(3, 2, 6, 7),
                intArrayOf(4, 5, 1, 0),
            )
    }
}

/** One overlay line segment in screen space. */
public data class OverlaySegment(
    public val x0: Float,
    public val y0: Float,
    public val x1: Float,
    public val y1: Float,
    public val colorArgb: Int,
    public val widthPx: Float,
    public val handle: GizmoHandle,
) {
    /** Distance from a point to this segment (hit testing). */
    public fun distanceTo(
        x: Float,
        y: Float,
    ): Float {
        val dx = x1 - x0
        val dy = y1 - y0
        val lengthSquared = dx * dx + dy * dy
        val t =
            if (lengthSquared == 0f) {
                0f
            } else {
                (((x - x0) * dx + (y - y0) * dy) / lengthSquared).coerceIn(0f, 1f)
            }
        val closestX = x0 + t * dx
        val closestY = y0 + t * dy
        return sqrt((x - closestX) * (x - closestX) + (y - closestY) * (y - closestY))
    }
}

/** One overlay quad (plane handle) in screen space. */
public data class OverlayQuad(
    public val corners: List<Pair<Float, Float>>,
    public val colorArgb: Int,
    public val handle: GizmoHandle,
) {
    init {
        require(corners.size == 4) { "overlay quad needs 4 corners" }
    }

    public fun contains(
        x: Float,
        y: Float,
    ): Boolean {
        // Same-side test for a convex quad (either winding).
        var sign = 0
        for (i in corners.indices) {
            val (ax, ay) = corners[i]
            val (bx, by) = corners[(i + 1) % corners.size]
            val cross = (bx - ax) * (y - ay) - (by - ay) * (x - ax)
            val current =
                when {
                    cross > 0f -> 1
                    cross < 0f -> -1
                    else -> 0
                }
            if (current != 0) {
                if (sign == 0) {
                    sign = current
                } else if (sign != current) {
                    return false
                }
            }
        }
        return true
    }
}

/** Complete gizmo overlay draw list for one frame. */
public data class GizmoOverlay(
    public val segments: List<OverlaySegment>,
    public val quads: List<OverlayQuad>,
    public val centreX: Float,
    public val centreY: Float,
    public val mode: GizmoMode,
) {
    /**
     * Handle under a point: plane quads first (they overlap axes),
     * then the nearest segment within [thresholdPx], then centre.
     */
    public fun hitTest(
        x: Float,
        y: Float,
        thresholdPx: Float = 8f,
    ): GizmoHandle {
        // The centre handle wins over axis segments passing through it.
        val centreDistance = sqrt((x - centreX) * (x - centreX) + (y - centreY) * (y - centreY))
        if (centreDistance <= thresholdPx) return GizmoHandle.CENTER
        for (quad in quads) {
            if (quad.contains(x, y)) return quad.handle
        }
        var best = GizmoHandle.NONE
        var bestDistance = thresholdPx
        for (segment in segments) {
            val distance = segment.distanceTo(x, y)
            if (distance <= bestDistance) {
                bestDistance = distance
                best = segment.handle
            }
        }
        return best
    }
}

/**
 * Builds the gizmo overlay draw list: constant screen-space size
 * (world length derived from depth), axis colours matching the editor
 * palette convention (X red, Y green, Z blue), plane quads for
 * translate/scale, full rings for rotate.
 */
public object GizmoOverlayGeometry {
    public const val COLOR_X: Int = 0xFFE5484D.toInt()
    public const val COLOR_Y: Int = 0xFF46A758.toInt()
    public const val COLOR_Z: Int = 0xFF3E63DD.toInt()
    public const val COLOR_ACTIVE: Int = 0xFFFFFFFF.toInt()

    @Suppress("LongParameterList")
    public fun build(
        camera: OrbitCamera,
        pivot: Vec3,
        mode: GizmoMode,
        viewportWidth: Float,
        viewportHeight: Float,
        sizePx: Float = 96f,
        activeHandle: GizmoHandle = GizmoHandle.NONE,
        ringSegments: Int = 48,
    ): GizmoOverlay? {
        require(sizePx > 0f) { "sizePx must be positive" }
        require(ringSegments >= 12) { "ringSegments must be >= 12" }
        val projector = Projector(camera, viewportWidth, viewportHeight)
        val centre = projector.project(pivot)
        if (!centre.inFront) return null
        val worldLength = projector.worldPerPixel(centre.depth) * sizePx
        val axes =
            listOf(
                Triple(GizmoHandle.AXIS_X, Vec3.UNIT_X, COLOR_X),
                Triple(GizmoHandle.AXIS_Y, Vec3.UNIT_Y, COLOR_Y),
                Triple(GizmoHandle.AXIS_Z, Vec3.UNIT_Z, COLOR_Z),
            )
        val segments = mutableListOf<OverlaySegment>()
        val quads = mutableListOf<OverlayQuad>()

        fun colorFor(
            handle: GizmoHandle,
            base: Int,
        ): Int = if (handle == activeHandle) COLOR_ACTIVE else base

        fun widthFor(handle: GizmoHandle): Float = if (handle == activeHandle) 3.6f else 2.4f

        fun addSegment(
            from: Vec3,
            to: Vec3,
            handle: GizmoHandle,
            baseColor: Int,
        ) {
            val a = projector.project(from)
            val b = projector.project(to)
            if (!a.inFront || !b.inFront) return
            segments +=
                OverlaySegment(
                    x0 = a.x,
                    y0 = a.y,
                    x1 = b.x,
                    y1 = b.y,
                    colorArgb = colorFor(handle, baseColor),
                    widthPx = widthFor(handle),
                    handle = handle,
                )
        }
        when (mode) {
            GizmoMode.TRANSLATE, GizmoMode.SCALE -> {
                for ((handle, axis, color) in axes) {
                    addSegment(pivot, pivot + axis * worldLength, handle, color)
                    // Tip tick perpendicular-ish: short cross at the end.
                    val tip = pivot + axis * worldLength
                    val side =
                        if (abs(axis.y) > 0.99f) Vec3.UNIT_X else Vec3.UP
                    val tick = axis.cross(side).normalized() * (worldLength * 0.08f)
                    addSegment(tip - tick, tip + tick, handle, color)
                }
                // Plane handles: quads offset along both plane axes.
                val planes =
                    listOf(
                        Triple(GizmoHandle.PLANE_XY, Vec3.UNIT_X to Vec3.UNIT_Y, COLOR_Z),
                        Triple(GizmoHandle.PLANE_XZ, Vec3.UNIT_X to Vec3.UNIT_Z, COLOR_Y),
                        Triple(GizmoHandle.PLANE_YZ, Vec3.UNIT_Y to Vec3.UNIT_Z, COLOR_X),
                    )
                for ((handle, planeAxes, color) in planes) {
                    val (axisA, axisB) = planeAxes
                    val inner = worldLength * 0.28f
                    val outer = worldLength * 0.52f
                    val cornersWorld =
                        listOf(
                            pivot + axisA * inner + axisB * inner,
                            pivot + axisA * outer + axisB * inner,
                            pivot + axisA * outer + axisB * outer,
                            pivot + axisA * inner + axisB * outer,
                        )
                    val projected = cornersWorld.map { projector.project(it) }
                    if (projected.all { it.inFront }) {
                        quads +=
                            OverlayQuad(
                                corners = projected.map { it.x to it.y },
                                colorArgb = colorFor(handle, color),
                                handle = handle,
                            )
                    }
                }
            }
            GizmoMode.ROTATE -> {
                for ((handle, axis, color) in axes) {
                    val helper = if (abs(axis.y) > 0.99f) Vec3.UNIT_X else Vec3.UP
                    val tangent = helper.cross(axis).normalized()
                    val bitangent = axis.cross(tangent)
                    var previous: Vec3? = null
                    var first: Vec3? = null
                    for (step in 0..ringSegments) {
                        val angle = step.toFloat() / ringSegments * 2f * Math.PI.toFloat()
                        val point =
                            pivot +
                                (tangent * cos(angle) + bitangent * sin(angle)) * worldLength
                        if (first == null) first = point
                        val before = previous
                        if (before != null) addSegment(before, point, handle, color)
                        previous = point
                    }
                }
            }
        }
        return GizmoOverlay(
            segments = segments,
            quads = quads,
            centreX = centre.x,
            centreY = centre.y,
            mode = mode,
        )
    }
}
