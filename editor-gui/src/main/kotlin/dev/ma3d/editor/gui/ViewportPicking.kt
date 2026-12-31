package dev.ma3d.editor.gui

import dev.ma3d.core.SceneNode
import dev.ma3d.editor.GizmoAxis
import dev.ma3d.editor.GizmoMode
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Raycast picking and gizmo interaction math for the embedded viewport.
 *
 * The wave-3 viewport picked the node whose projected CENTRE was nearest
 * the click — wrong as soon as boxes overlap or a big ground plane covers
 * the screen. This layer does the real thing:
 * - ray vs oriented box (each node's unit cube under its world transform,
 *   slab test in box space), closest hit wins, with hit point/normal,
 * - marquee (rubber-band) selection over projected box corners,
 * - gizmo handle picking in screen space (axis shafts/tips, plane handles,
 *   centre), so dragging starts on the handle the user actually grabbed,
 * - gizmo drag solving per axis: closest-point-on-axis for translate,
 *   angle around the axis for rotate, distance ratio for scale, all from
 *   the drag-start ray so previews are stable and snapping is exact.
 *
 * Everything is pure math over [Projector]/[Vec3]: unit-testable without
 * Compose, Skiko or a GPU.
 */

/** One raycast hit against a scene node. */
public data class PickHit(
    public val node: SceneNode,
    public val distance: Float,
    public val point: Vec3,
    public val normal: Vec3,
)

/** Ray vs oriented unit-cube picking over the scene graph. */
public object ScenePicker {
    /**
     * Casts [ray] against every node box under [root] (root excluded) and
     * returns the closest hit, or null. [maxDistance] caps the ray.
     * Huge volume boxes (ground/fog) still hit — callers that want to
     * ignore them pass [ignore] (e.g. locked/hidden sets).
     */
    public fun pick(
        root: SceneNode,
        ray: ViewportRay,
        maxDistance: Float = Float.POSITIVE_INFINITY,
        ignore: Set<SceneNode> = emptySet(),
    ): PickHit? {
        var best: PickHit? = null
        root.walk { node, _ ->
            if (node === root || node in ignore) return@walk
            val hit = rayVsNodeBox(node, ray) ?: return@walk
            if (hit.distance > maxDistance) return@walk
            val current = best
            if (current == null || hit.distance < current.distance) {
                best = hit
            }
        }
        return best
    }

    /** All hits along [ray], nearest first (click-cycling through overlaps). */
    public fun pickAll(
        root: SceneNode,
        ray: ViewportRay,
        maxDistance: Float = Float.POSITIVE_INFINITY,
    ): List<PickHit> {
        val hits = mutableListOf<PickHit>()
        root.walk { node, _ ->
            if (node === root) return@walk
            val hit = rayVsNodeBox(node, ray) ?: return@walk
            if (hit.distance <= maxDistance) hits += hit
        }
        return hits.sortedBy { it.distance }
    }

    /**
     * Ray vs one node's oriented box. Transforms the ray into box space
     * (unit cube centred at origin, half-extent 0.5) and slab-tests it;
     * the normal is the entered face's axis rotated back to world space.
     */
    public fun rayVsNodeBox(
        node: SceneNode,
        ray: ViewportRay,
    ): PickHit? {
        val world = node.worldTransform()
        val inverseRotation = world.rotation.inverse()
        val localOrigin =
            inverseRotation.rotate(ray.origin - world.position).let { unrotated ->
                Vec3(
                    unrotated.x / safeScale(world.scale.x),
                    unrotated.y / safeScale(world.scale.y),
                    unrotated.z / safeScale(world.scale.z),
                )
            }
        val localDirection =
            inverseRotation.rotate(ray.direction).let { unrotated ->
                Vec3(
                    unrotated.x / safeScale(world.scale.x),
                    unrotated.y / safeScale(world.scale.y),
                    unrotated.z / safeScale(world.scale.z),
                )
            }
        val slab = rayVsUnitCube(localOrigin, localDirection) ?: return null
        // localDirection is not unit length; slab t is in local units.
        // Convert: world point = transform(localOrigin + t*localDirection).
        val localPoint = localOrigin + localDirection * slab.first
        val worldPoint = world.transformPoint(localPoint)
        val distance = (worldPoint - ray.origin).length()
        if ((worldPoint - ray.origin).dot(ray.direction) < 0f) return null
        val worldNormal = world.rotation.rotate(slab.second).normalized()
        return PickHit(node, distance, worldPoint, worldNormal)
    }

    /**
     * Slab test against the unit cube (half-extent 0.5). Returns
     * (tEnter, faceNormal) or null. A ray starting inside the cube hits
     * the exit face with tEnter clamped to 0 and the dominant-axis normal.
     */
    public fun rayVsUnitCube(
        origin: Vec3,
        direction: Vec3,
    ): Pair<Float, Vec3>? {
        var tMin = Float.NEGATIVE_INFINITY
        var tMax = Float.POSITIVE_INFINITY
        var enterAxis = -1
        var enterSign = 0f
        val origins = floatArrayOf(origin.x, origin.y, origin.z)
        val directions = floatArrayOf(direction.x, direction.y, direction.z)
        for (axis in 0..2) {
            val o = origins[axis]
            val d = directions[axis]
            if (abs(d) < 1e-9f) {
                if (o < -0.5f || o > 0.5f) return null
                continue
            }
            var t1 = (-0.5f - o) / d
            var t2 = (0.5f - o) / d
            var sign = -1f
            if (t1 > t2) {
                val swap = t1
                t1 = t2
                t2 = swap
                sign = 1f
            }
            if (t1 > tMin) {
                tMin = t1
                enterAxis = axis
                enterSign = sign
            }
            if (t2 < tMax) tMax = t2
            if (tMin > tMax) return null
        }
        if (tMax < 0f) return null
        if (tMin < 0f) {
            // Origin inside: report the dominant axis as the normal.
            val dominant =
                when {
                    abs(origin.x) >= abs(origin.y) && abs(origin.x) >= abs(origin.z) -> 0
                    abs(origin.y) >= abs(origin.z) -> 1
                    else -> 2
                }
            val sign = if (origins[dominant] >= 0f) 1f else -1f
            return 0f to axisVector(dominant, sign)
        }
        if (enterAxis < 0) return null
        return tMin to axisVector(enterAxis, enterSign)
    }

    /** Ray vs sphere; nearest positive t or null. */
    public fun rayVsSphere(
        ray: ViewportRay,
        center: Vec3,
        radius: Float,
    ): Float? {
        require(radius > 0f) { "radius must be positive" }
        val relative = ray.origin - center
        val b = relative.dot(ray.direction)
        val c = relative.dot(relative) - radius * radius
        val discriminant = b * b - c
        if (discriminant < 0f) return null
        val root = sqrt(discriminant)
        val t = -b - root
        if (t >= 0f) return t
        val t2 = -b + root
        return if (t2 >= 0f) t2 else null
    }

    /** Ray vs plane (point + normal); t or null when parallel/behind. */
    public fun rayVsPlane(
        ray: ViewportRay,
        planePoint: Vec3,
        planeNormal: Vec3,
    ): Float? {
        val denominator = ray.direction.dot(planeNormal)
        if (abs(denominator) < 1e-9f) return null
        val t = (planePoint - ray.origin).dot(planeNormal) / denominator
        return if (t >= 0f) t else null
    }

    /**
     * Möller–Trumbore ray/triangle test. Returns (t, u, v) barycentric
     * hit or null; back faces count (editor picking is double-sided).
     */
    public fun rayVsTriangle(
        ray: ViewportRay,
        a: Vec3,
        b: Vec3,
        c: Vec3,
    ): Triple<Float, Float, Float>? {
        val edge1 = b - a
        val edge2 = c - a
        val p = ray.direction.cross(edge2)
        val determinant = edge1.dot(p)
        if (abs(determinant) < 1e-9f) return null
        val inverse = 1f / determinant
        val tVector = ray.origin - a
        val u = tVector.dot(p) * inverse
        if (u < 0f || u > 1f) return null
        val q = tVector.cross(edge1)
        val v = ray.direction.dot(q) * inverse
        if (v < 0f || u + v > 1f) return null
        val t = edge2.dot(q) * inverse
        if (t < 0f) return null
        return Triple(t, u, v)
    }

    private fun axisVector(
        axis: Int,
        sign: Float,
    ): Vec3 =
        when (axis) {
            0 -> Vec3(sign, 0f, 0f)
            1 -> Vec3(0f, sign, 0f)
            else -> Vec3(0f, 0f, sign)
        }

    private fun safeScale(value: Float): Float = if (abs(value) < 1e-9f) 1f else value
}

/** A screen-space rectangle for marquee selection (pixels/dp, any corner order). */
public data class ScreenRect(
    public val x0: Float,
    public val y0: Float,
    public val x1: Float,
    public val y1: Float,
) {
    public val left: Float
        get() = min(x0, x1)
    public val right: Float
        get() = max(x0, x1)
    public val top: Float
        get() = min(y0, y1)
    public val bottom: Float
        get() = max(y0, y1)
    public val width: Float
        get() = right - left
    public val height: Float
        get() = bottom - top

    /** True when the rect is big enough to be a marquee, not a click. */
    public val isMarquee: Boolean
        get() = width > 4f && height > 4f

    public fun contains(
        x: Float,
        y: Float,
    ): Boolean = x in left..right && y in top..bottom

    /** True when [other] is fully inside this rect. */
    public fun containsRect(other: ScreenRect): Boolean =
        other.left >= left && other.right <= right && other.top >= top && other.bottom <= bottom

    /** True when the rects overlap at all. */
    public fun intersects(other: ScreenRect): Boolean =
        left <= other.right && other.left <= right && top <= other.bottom && other.top <= bottom
}

/** How marquee selection treats partially covered boxes. */
public enum class MarqueeMode {
    /** Centre inside the marquee selects (Unity-style). */
    CENTER,

    /** Any projected corner inside selects. */
    ANY_CORNER,

    /** Whole projected box inside selects (CAD-style window). */
    FULLY_INSIDE,
}

/** Marquee (rubber-band) selection over projected node boxes. */
public object MarqueeSelection {
    /**
     * Nodes under [root] whose projected box matches [rect] under [mode].
     * Direction convention: dragging right-to-left means "crossing"
     * (ANY_CORNER), left-to-right means "window" (FULLY_INSIDE) when
     * [directionSensitive] is on, like CAD tools.
     */
    public fun select(
        root: SceneNode,
        projector: Projector,
        rect: ScreenRect,
        mode: MarqueeMode = MarqueeMode.CENTER,
        directionSensitive: Boolean = false,
    ): List<SceneNode> {
        val effectiveMode =
            if (directionSensitive) {
                if (rect.x1 < rect.x0) MarqueeMode.ANY_CORNER else MarqueeMode.FULLY_INSIDE
            } else {
                mode
            }
        val result = mutableListOf<SceneNode>()
        root.walk { node, _ ->
            if (node === root) return@walk
            if (matches(node, projector, rect, effectiveMode)) result += node
        }
        return result
    }

    /** Projected screen rect of a node's box, or null when behind camera. */
    public fun projectedBoxRect(
        node: SceneNode,
        projector: Projector,
    ): ScreenRect? {
        val corners = nodeBoxCorners(node).map { projector.project(it) }
        val inFront = corners.filter { it.inFront }
        if (inFront.isEmpty()) return null
        return ScreenRect(
            x0 = inFront.minOf { it.x },
            y0 = inFront.minOf { it.y },
            x1 = inFront.maxOf { it.x },
            y1 = inFront.maxOf { it.y },
        )
    }

    private fun matches(
        node: SceneNode,
        projector: Projector,
        rect: ScreenRect,
        mode: MarqueeMode,
    ): Boolean =
        when (mode) {
            MarqueeMode.CENTER -> {
                val projected = projector.project(node.worldPosition())
                projected.inFront && rect.contains(projected.x, projected.y)
            }
            MarqueeMode.ANY_CORNER -> {
                val boxRect = projectedBoxRect(node, projector)
                boxRect != null && rect.intersects(boxRect)
            }
            MarqueeMode.FULLY_INSIDE -> {
                val boxRect = projectedBoxRect(node, projector)
                boxRect != null && rect.containsRect(boxRect)
            }
        }
}

/** Which gizmo handle a pointer grabbed. */
public enum class GizmoHandle {
    AXIS_X,
    AXIS_Y,
    AXIS_Z,
    PLANE_XY,
    PLANE_XZ,
    PLANE_YZ,
    CENTER,
    NONE,
    ;

    /** The editor axis this handle drives (planes/centre are FREE). */
    public val axis: GizmoAxis
        get() =
            when (this) {
                AXIS_X -> GizmoAxis.X
                AXIS_Y -> GizmoAxis.Y
                AXIS_Z -> GizmoAxis.Z
                else -> GizmoAxis.FREE
            }

    /** World direction of an axis handle, or null for plane/centre/none. */
    public val direction: Vec3?
        get() =
            when (this) {
                AXIS_X -> Vec3.UNIT_X
                AXIS_Y -> Vec3.UNIT_Y
                AXIS_Z -> Vec3.UNIT_Z
                else -> null
            }

    /** Plane normal for plane handles, or null otherwise. */
    public val planeNormal: Vec3?
        get() =
            when (this) {
                PLANE_XY -> Vec3.UNIT_Z
                PLANE_XZ -> Vec3.UNIT_Y
                PLANE_YZ -> Vec3.UNIT_X
                else -> null
            }
}

/**
 * Gizmo geometry + handle picking + drag solving. The gizmo is sized in
 * screen pixels (constant on screen at any depth), drawn projected over
 * the rendered frame, and picked in screen space with a pixel tolerance.
 */
public class GizmoRig(
    public val centre: Vec3,
    public val mode: GizmoMode,
    public val sizePixels: Float = 84f,
) {
    init {
        require(sizePixels > 0f) { "gizmo size must be positive" }
    }

    /** World length of one axis shaft at the gizmo's depth. */
    public fun axisLength(projector: Projector): Float {
        val depth = projector.project(centre).depth
        return projector.worldPerPixel(max(depth, projector.camera.near)) * sizePixels
    }

    /** World tip of an axis handle. */
    public fun axisTip(
        handle: GizmoHandle,
        projector: Projector,
    ): Vec3? {
        val direction = handle.direction ?: return null
        return centre + direction * axisLength(projector)
    }

    /** World centre of a plane handle (offset along both plane axes). */
    public fun planeCentre(
        handle: GizmoHandle,
        projector: Projector,
    ): Vec3? {
        val length = axisLength(projector) * PLANE_OFFSET
        return when (handle) {
            GizmoHandle.PLANE_XY -> centre + Vec3(length, length, 0f)
            GizmoHandle.PLANE_XZ -> centre + Vec3(length, 0f, length)
            GizmoHandle.PLANE_YZ -> centre + Vec3(0f, length, length)
            else -> null
        }
    }

    /**
     * Picks the handle nearest ([screenX], [screenY]) within
     * [tolerancePixels]. Centre wins ties, then plane handles, then axes —
     * the smallest targets get priority, like real editor gizmos.
     */
    public fun pickHandle(
        projector: Projector,
        screenX: Float,
        screenY: Float,
        tolerancePixels: Float = 10f,
    ): GizmoHandle {
        val projectedCentre = projector.project(centre)
        if (!projectedCentre.inFront) return GizmoHandle.NONE
        if (distance(projectedCentre.x, projectedCentre.y, screenX, screenY) <= tolerancePixels) {
            return GizmoHandle.CENTER
        }
        var best = GizmoHandle.NONE
        var bestDistance = tolerancePixels
        for (handle in PLANE_HANDLES) {
            val planeCentre = planeCentre(handle, projector) ?: continue
            val projected = projector.project(planeCentre)
            if (!projected.inFront) continue
            val d = distance(projected.x, projected.y, screenX, screenY)
            if (d <= bestDistance) {
                bestDistance = d
                best = handle
            }
        }
        if (best != GizmoHandle.NONE) return best
        for (handle in AXIS_HANDLES) {
            val tip = axisTip(handle, projector) ?: continue
            val projectedTip = projector.project(tip)
            if (!projectedTip.inFront) continue
            val d =
                pointSegmentDistance(
                    screenX,
                    screenY,
                    projectedCentre.x,
                    projectedCentre.y,
                    projectedTip.x,
                    projectedTip.y,
                )
            if (d <= bestDistance) {
                bestDistance = d
                best = handle
            }
        }
        return best
    }

    private fun distance(
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
    ): Float {
        val dx = x1 - x0
        val dy = y1 - y0
        return sqrt(dx * dx + dy * dy)
    }

    public companion object {
        public const val PLANE_OFFSET: Float = 0.38f
        public val AXIS_HANDLES: List<GizmoHandle> =
            listOf(GizmoHandle.AXIS_X, GizmoHandle.AXIS_Y, GizmoHandle.AXIS_Z)
        public val PLANE_HANDLES: List<GizmoHandle> =
            listOf(GizmoHandle.PLANE_XY, GizmoHandle.PLANE_XZ, GizmoHandle.PLANE_YZ)
    }
}

/** Distance from point ([px], [py]) to segment ([x0], [y0])-([x1], [y1]). */
public fun pointSegmentDistance(
    px: Float,
    py: Float,
    x0: Float,
    y0: Float,
    x1: Float,
    y1: Float,
): Float {
    val dx = x1 - x0
    val dy = y1 - y0
    val lengthSquared = dx * dx + dy * dy
    if (lengthSquared < 1e-9f) {
        val ox = px - x0
        val oy = py - y0
        return sqrt(ox * ox + oy * oy)
    }
    val t = (((px - x0) * dx + (py - y0) * dy) / lengthSquared).coerceIn(0f, 1f)
    val closestX = x0 + t * dx
    val closestY = y0 + t * dy
    val ox = px - closestX
    val oy = py - closestY
    return sqrt(ox * ox + oy * oy)
}

/**
 * One in-progress gizmo drag, solved from the drag-start state. Feed it
 * the current pointer ray; it returns the transform delta in the same
 * convention [dev.ma3d.editor.Gizmo.drag] and MultiTransform consume:
 * translate = world delta, rotate = angle in the axis component,
 * scale = (factor-1) per component.
 */
public class GizmoDragSession(
    public val rig: GizmoRig,
    public val handle: GizmoHandle,
    startRay: ViewportRay,
    private val cameraForward: Vec3,
) {
    private val startAxisParameter: Float = axisParameter(startRay)
    private val startPlanePoint: Vec3? = planePoint(startRay)
    private val startAngle: Float = angleAroundAxis(startRay)
    private val startDistance: Float = distanceFromCentre(startRay)

    /** Delta for the current pointer ray (see class doc for convention). */
    public fun deltaFor(currentRay: ViewportRay): Vec3 =
        when (rig.mode) {
            GizmoMode.TRANSLATE -> translateDelta(currentRay)
            GizmoMode.ROTATE -> rotateDelta(currentRay)
            GizmoMode.SCALE -> scaleDelta(currentRay)
        }

    private fun translateDelta(currentRay: ViewportRay): Vec3 {
        val direction = handle.direction
        if (direction != null) {
            val moved = axisParameter(currentRay) - startAxisParameter
            return direction * moved
        }
        val start = startPlanePoint ?: return Vec3.ZERO
        val current = planePoint(currentRay) ?: return Vec3.ZERO
        val delta = current - start
        // Plane handles move only inside their plane; centre moves in the
        // camera plane (already enforced by the plane choice below).
        val normal = handle.planeNormal
        return if (normal != null) delta - normal * delta.dot(normal) else delta
    }

    private fun rotateDelta(currentRay: ViewportRay): Vec3 {
        var angle = angleAroundAxis(currentRay) - startAngle
        // Wrap to (-pi, pi] so crossing the branch cut does not spin 360°.
        while (angle > Math.PI) angle -= (2.0 * Math.PI).toFloat()
        while (angle <= -Math.PI) angle += (2.0 * Math.PI).toFloat()
        return when (handle) {
            GizmoHandle.AXIS_X -> Vec3(angle, 0f, 0f)
            GizmoHandle.AXIS_Z -> Vec3(0f, 0f, angle)
            else -> Vec3(0f, angle, 0f)
        }
    }

    private fun scaleDelta(currentRay: ViewportRay): Vec3 {
        if (startDistance < 1e-6f) return Vec3.ZERO
        val factor = (distanceFromCentre(currentRay) / startDistance).coerceIn(0.05f, 20f)
        val delta = factor - 1f
        return when (handle) {
            GizmoHandle.AXIS_X -> Vec3(delta, 0f, 0f)
            GizmoHandle.AXIS_Y -> Vec3(0f, delta, 0f)
            GizmoHandle.AXIS_Z -> Vec3(0f, 0f, delta)
            else -> Vec3(delta, delta, delta)
        }
    }

    /** Parameter of the closest point on the handle axis to [ray]. */
    private fun axisParameter(ray: ViewportRay): Float {
        val direction = handle.direction ?: return 0f
        // Closest points between ray (origin + t*dir) and axis line
        // (centre + s*direction): solve the 2x2 system.
        val w0 = ray.origin - rig.centre
        val a = ray.direction.dot(ray.direction)
        val b = ray.direction.dot(direction)
        val c = direction.dot(direction)
        val d = ray.direction.dot(w0)
        val e = direction.dot(w0)
        val denominator = a * c - b * b
        if (abs(denominator) < 1e-9f) return 0f
        return (a * e - b * d) / denominator
    }

    /** Intersection of [ray] with the drag plane, or null. */
    private fun planePoint(ray: ViewportRay): Vec3? {
        val normal = handle.planeNormal ?: cameraForward
        val t = ScenePicker.rayVsPlane(ray, rig.centre, normal) ?: return null
        return ray.at(t)
    }

    /** Angle of the ray's plane intersection around the handle axis. */
    private fun angleAroundAxis(ray: ViewportRay): Float {
        val axis = handle.direction ?: Vec3.UP
        val t = ScenePicker.rayVsPlane(ray, rig.centre, axis) ?: return 0f
        val relative = ray.at(t) - rig.centre
        val reference = referencePerpendicular(axis)
        val other = axis.cross(reference)
        return atan2(relative.dot(other), relative.dot(reference))
    }

    private fun distanceFromCentre(ray: ViewportRay): Float {
        val point = planePoint(ray) ?: return 0f
        return (point - rig.centre).length()
    }

    private fun referencePerpendicular(axis: Vec3): Vec3 {
        val candidate = if (abs(axis.y) < 0.9f) Vec3.UP else Vec3.UNIT_X
        return axis.cross(candidate).normalized()
    }
}

/** Convenience: world transform list snapshot for a drag start. */
public fun snapshotTransforms(nodes: List<SceneNode>): List<Transform> = nodes.map { it.localTransform }

/** Centroid of node world positions (gizmo centre for multi-selection). */
public fun selectionCentroid(nodes: List<SceneNode>): Vec3 {
    if (nodes.isEmpty()) return Vec3.ZERO
    var sum = Vec3.ZERO
    for (node in nodes) sum += node.worldPosition()
    return sum * (1f / nodes.size)
}
