package dev.ma3d.editor.gui

import dev.ma3d.core.SceneNode
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/*
 * Viewport camera and projection math, independent of Compose.
 *
 * The viewport is a software-projected placeholder for the real renderer:
 * scene nodes are drawn as wireframe boxes with parent/child links on a
 * ground grid. That still needs a correct orbit camera, perspective
 * projection, picking and framing, which is what lives here as pure
 * functions over [Vec3] so it can be tested exactly.
 *
 * Conventions match the engine: right-handed, Y up, camera looks down its
 * local -Z. Screen coordinates are pixels/dp with the origin at the
 * top-left and Y growing downwards.
 */

/** Orbit camera: yaw/pitch around a target at a given distance. */
public data class OrbitCamera(
    public val target: Vec3 = Vec3.ZERO,
    public val yawDegrees: Float = -38f,
    public val pitchDegrees: Float = 26f,
    public val distance: Float = 14f,
    public val fovDegrees: Float = 50f,
    public val near: Float = 0.1f,
    public val far: Float = 400f,
) {
    init {
        require(distance > 0f) { "camera distance must be positive" }
        require(fovDegrees in 5f..170f) { "fov must be in 5..170 degrees" }
        require(near > 0f && far > near) { "near/far planes are invalid" }
    }

    /** World-space eye position derived from target, angles and distance. */
    public fun eye(): Vec3 {
        val yaw = yawDegrees * DEG_TO_RAD
        val pitch = pitchDegrees.coerceIn(-MAX_PITCH, MAX_PITCH) * DEG_TO_RAD
        val offset =
            Vec3(
                sin(yaw) * cos(pitch),
                sin(pitch),
                cos(yaw) * cos(pitch),
            ) * distance
        return target + offset
    }

    /** Orthonormal camera basis: right, up and forward (towards the target). */
    public fun basis(): CameraBasis {
        val forward = (target - eye()).normalized()
        val worldUp = if (abs(forward.y) > 0.999f) Vec3.UNIT_Z else Vec3.UP
        val right = forward.cross(worldUp).normalized()
        val up = right.cross(forward).normalized()
        return CameraBasis(right, up, forward)
    }

    /** Orbits by the given degree deltas; pitch is clamped off the poles. */
    public fun orbit(
        deltaYawDegrees: Float,
        deltaPitchDegrees: Float,
    ): OrbitCamera =
        copy(
            yawDegrees = wrapDegrees(yawDegrees + deltaYawDegrees),
            pitchDegrees = (pitchDegrees + deltaPitchDegrees).coerceIn(-MAX_PITCH, MAX_PITCH),
        )

    /** Dollies towards/away from the target by a multiplicative factor. */
    public fun dolly(factor: Float): OrbitCamera {
        require(factor > 0f) { "dolly factor must be positive" }
        return copy(distance = (distance * factor).coerceIn(MIN_DISTANCE, MAX_DISTANCE))
    }

    /** Pans the target in the camera plane by screen-space amounts. */
    public fun pan(
        rightAmount: Float,
        upAmount: Float,
    ): OrbitCamera {
        val basis = basis()
        return copy(target = target + basis.right * rightAmount + basis.up * upAmount)
    }

    /**
     * Frames [center] with bounding [radius] so the sphere fits vertically
     * in the field of view, keeping the current orbit angles.
     */
    public fun frame(
        center: Vec3,
        radius: Float,
    ): OrbitCamera {
        val safeRadius = max(radius, 0.5f)
        val halfFov = fovDegrees * 0.5f * DEG_TO_RAD
        val needed = safeRadius / tan(halfFov) * FRAME_MARGIN
        return copy(target = center, distance = needed.coerceIn(MIN_DISTANCE, MAX_DISTANCE))
    }

    public companion object {
        public const val MAX_PITCH: Float = 89f
        public const val MIN_DISTANCE: Float = 0.5f
        public const val MAX_DISTANCE: Float = 500f
        public const val DEG_TO_RAD: Float = (PI / 180.0).toFloat()
        public const val FRAME_MARGIN: Float = 1.18f
    }
}

/** Orthonormal camera basis vectors in world space. */
public data class CameraBasis(
    public val right: Vec3,
    public val up: Vec3,
    public val forward: Vec3,
)

/** One projected point: screen position, view depth and visibility. */
public data class ProjectedPoint(
    public val x: Float,
    public val y: Float,
    public val depth: Float,
    public val inFront: Boolean,
)

/** Projects world points into a viewport of a given pixel size. */
public class Projector(
    public val camera: OrbitCamera,
    public val width: Float,
    public val height: Float,
) {
    init {
        require(width > 0f && height > 0f) { "viewport size must be positive" }
    }

    private val eye: Vec3 = camera.eye()
    private val basis: CameraBasis = camera.basis()

    /** Focal length in pixels for the vertical field of view. */
    public val focalPixels: Float =
        (height * 0.5f) / tan(camera.fovDegrees * 0.5f * OrbitCamera.DEG_TO_RAD)

    /** Projects [point]; points behind the eye get `inFront = false`. */
    public fun project(point: Vec3): ProjectedPoint {
        val relative = point - eye
        val viewX = relative.dot(basis.right)
        val viewY = relative.dot(basis.up)
        val viewZ = relative.dot(basis.forward)
        if (viewZ <= camera.near) {
            // Behind (or on) the near plane: return the mirrored position so
            // callers can still clip segments, flagged as not in front.
            val safeZ = if (viewZ == 0f) -camera.near else viewZ
            return ProjectedPoint(
                x = width * 0.5f + viewX / safeZ * focalPixels,
                y = height * 0.5f - viewY / safeZ * focalPixels,
                depth = viewZ,
                inFront = false,
            )
        }
        return ProjectedPoint(
            x = width * 0.5f + viewX / viewZ * focalPixels,
            y = height * 0.5f - viewY / viewZ * focalPixels,
            depth = viewZ,
            inFront = true,
        )
    }

    /** True when [point] projects inside the viewport rectangle. */
    public fun isOnScreen(point: Vec3): Boolean {
        val projected = project(point)
        return projected.inFront &&
            projected.x >= 0f &&
            projected.x <= width &&
            projected.y >= 0f &&
            projected.y <= height
    }

    /**
     * World-space size of one screen pixel at [depth]; used to convert drag
     * deltas and gizmo sizes between screen and world units.
     */
    public fun worldPerPixel(depth: Float): Float = max(depth, camera.near) / focalPixels

    /** Ray through a screen position, for picking against scene geometry. */
    public fun rayThrough(
        screenX: Float,
        screenY: Float,
    ): ViewportRay {
        val ndcX = (screenX - width * 0.5f) / focalPixels
        val ndcY = (height * 0.5f - screenY) / focalPixels
        val direction =
            (basis.forward + basis.right * ndcX + basis.up * ndcY).normalized()
        return ViewportRay(eye, direction)
    }
}

/** A world-space picking ray. */
public data class ViewportRay(
    public val origin: Vec3,
    public val direction: Vec3,
) {
    /** Point at distance [t] along the ray. */
    public fun at(t: Float): Vec3 = origin + direction * t

    /** Closest distance from [point] to the ray (behind-origin clamped). */
    public fun distanceToPoint(point: Vec3): Float {
        val relative = point - origin
        val along = max(relative.dot(direction), 0f)
        return (point - at(along)).length()
    }

    /** Ray parameter of the closest approach to [point]. */
    public fun closestParameter(point: Vec3): Float = max((point - origin).dot(direction), 0f)
}

/** Bounding sphere of a set of world points. */
public data class BoundingSphere(
    public val center: Vec3,
    public val radius: Float,
)

/** Computes the bounding sphere of [points]; empty input gives origin/1. */
public fun boundingSphere(points: List<Vec3>): BoundingSphere {
    if (points.isEmpty()) return BoundingSphere(Vec3.ZERO, 1f)
    var minX = Float.POSITIVE_INFINITY
    var minY = Float.POSITIVE_INFINITY
    var minZ = Float.POSITIVE_INFINITY
    var maxX = Float.NEGATIVE_INFINITY
    var maxY = Float.NEGATIVE_INFINITY
    var maxZ = Float.NEGATIVE_INFINITY
    for (point in points) {
        minX = min(minX, point.x)
        minY = min(minY, point.y)
        minZ = min(minZ, point.z)
        maxX = max(maxX, point.x)
        maxY = max(maxY, point.y)
        maxZ = max(maxZ, point.z)
    }
    val center = Vec3((minX + maxX) * 0.5f, (minY + maxY) * 0.5f, (minZ + maxZ) * 0.5f)
    var radius = 0f
    for (point in points) {
        radius = max(radius, center.distanceTo(point))
    }
    return BoundingSphere(center, max(radius, 0.5f))
}

/** World positions of every node in the subtree rooted at [root]. */
public fun sceneWorldPositions(root: SceneNode): List<Pair<SceneNode, Vec3>> {
    val result = mutableListOf<Pair<SceneNode, Vec3>>()
    root.walk { node, _ -> result.add(node to node.worldPosition()) }
    return result
}

/**
 * Picks the node whose projected centre is closest to ([screenX],
 * [screenY]) within [maxDistancePixels]. Depth breaks near-ties so the
 * front-most node wins when two centres overlap on screen.
 */
public fun pickNode(
    projector: Projector,
    nodes: List<Pair<SceneNode, Vec3>>,
    screenX: Float,
    screenY: Float,
    maxDistancePixels: Float = 28f,
): SceneNode? {
    var best: SceneNode? = null
    var bestScore = Float.POSITIVE_INFINITY
    for ((node, position) in nodes) {
        val projected = projector.project(position)
        if (!projected.inFront) continue
        val dx = projected.x - screenX
        val dy = projected.y - screenY
        val distance = kotlin.math.sqrt(dx * dx + dy * dy)
        if (distance > maxDistancePixels) continue
        // Prefer close on screen, then close to the camera.
        val score = distance + projected.depth * 0.01f
        if (score < bestScore) {
            bestScore = score
            best = node
        }
    }
    return best
}

/** The 8 corners of the unit cube centred at the origin, scaled by [half]. */
public fun cubeCorners(half: Float = 0.5f): List<Vec3> =
    listOf(
        Vec3(-half, -half, -half),
        Vec3(half, -half, -half),
        Vec3(half, half, -half),
        Vec3(-half, half, -half),
        Vec3(-half, -half, half),
        Vec3(half, -half, half),
        Vec3(half, half, half),
        Vec3(-half, half, half),
    )

/** Cube edges as index pairs into [cubeCorners]. */
public val cubeEdges: List<Pair<Int, Int>> =
    listOf(
        0 to 1,
        1 to 2,
        2 to 3,
        3 to 0,
        4 to 5,
        5 to 6,
        6 to 7,
        7 to 4,
        0 to 4,
        1 to 5,
        2 to 6,
        3 to 7,
    )

/** World-space wireframe box for a node: unit cube under its world transform. */
public fun nodeBoxCorners(node: SceneNode): List<Vec3> {
    val world: Transform = node.worldTransform()
    return cubeCorners().map { corner -> world.transformPoint(corner) }
}

/**
 * Ground-grid line segments on the XZ plane: [extent] half-size in world
 * units, one line every [step]. Returns (from, to, isMajor) triples where
 * major lines fall on whole multiples of [majorEvery] steps.
 */
public fun groundGridSegments(
    extent: Float = 10f,
    step: Float = 1f,
    majorEvery: Int = 5,
): List<Triple<Vec3, Vec3, Boolean>> {
    require(extent > 0f && step > 0f) { "grid extent/step must be positive" }
    require(majorEvery >= 1) { "majorEvery must be >= 1" }
    val count = (extent / step).toInt()
    val segments = mutableListOf<Triple<Vec3, Vec3, Boolean>>()
    for (i in -count..count) {
        val offset = i * step
        val major = i % majorEvery == 0
        segments.add(Triple(Vec3(offset, 0f, -extent), Vec3(offset, 0f, extent), major))
        segments.add(Triple(Vec3(-extent, 0f, offset), Vec3(extent, 0f, offset), major))
    }
    return segments
}

/** Wraps an angle in degrees into (-180, 180]. */
public fun wrapDegrees(degrees: Float): Float {
    var wrapped = degrees % 360f
    if (wrapped <= -180f) wrapped += 360f
    if (wrapped > 180f) wrapped -= 360f
    return wrapped
}

/**
 * Converts a screen-space drag into a world-space translation in the camera
 * plane at the given depth (used when dragging a node in the viewport).
 */
public fun screenDragToWorld(
    projector: Projector,
    depth: Float,
    deltaXPixels: Float,
    deltaYPixels: Float,
): Vec3 {
    val basis = projector.camera.basis()
    val scale = projector.worldPerPixel(depth)
    return basis.right * (deltaXPixels * scale) + basis.up * (-deltaYPixels * scale)
}

/** Snaps [value] to the nearest multiple of [step] (step <= 0 disables). */
public fun snapValue(
    value: Float,
    step: Float,
): Float = if (step <= 0f) value else kotlin.math.round(value / step) * step

/** Snaps every component of [value] to [step]. */
public fun snapVector(
    value: Vec3,
    step: Float,
): Vec3 = Vec3(snapValue(value.x, step), snapValue(value.y, step), snapValue(value.z, step))
