package dev.ma3d.renderpbr

import dev.ma3d.math.Mat4
import dev.ma3d.math.MathKit
import dev.ma3d.math.Vec3
import dev.ma3d.render.Camera
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/** A world-space ray with unit [direction]. */
public data class Ray(
    public val origin: Vec3,
    public val direction: Vec3,
) {
    public fun at(t: Float): Vec3 = origin + direction * t
}

/**
 * Free-fly camera: position plus yaw/pitch in radians.
 *
 * Conventions (right-handed, Y up): yaw 0 looks down -Z, positive yaw turns left,
 * positive pitch looks up. Pitch is clamped just short of vertical so the basis
 * never degenerates. Movement is WASD-style: forward/right follow the view
 * direction (including pitch), up is world +Y.
 */
public class FreeCamera(
    position: Vec3 = Vec3(0f, 2f, 6f),
    yawRadians: Float = 0f,
    pitchRadians: Float = 0f,
    public var fovYRadians: Float = 60f * MathKit.DEG_TO_RAD,
    public var near: Float = 0.1f,
    public var far: Float = 100f,
) {
    public var position: Vec3 = position

    public var yawRadians: Float = yawRadians
        private set

    public var pitchRadians: Float = pitchRadians.coerceIn(-MAX_PITCH, MAX_PITCH)
        private set

    init {
        require(fovYRadians > 0f && fovYRadians < MathKit.PI) { "fovY must be in (0, PI)" }
        require(near > 0f && far > near) { "require 0 < near < far" }
    }

    public fun forward(): Vec3 {
        val cosPitch = cos(pitchRadians)
        return Vec3(-sin(yawRadians) * cosPitch, sin(pitchRadians), -cos(yawRadians) * cosPitch)
    }

    public fun right(): Vec3 = Vec3(cos(yawRadians), 0f, -sin(yawRadians))

    public fun up(): Vec3 = right().cross(forward())

    /** Rotates the camera. Positive [deltaYaw] turns left, positive [deltaPitch] looks up. */
    public fun look(
        deltaYaw: Float,
        deltaPitch: Float,
    ) {
        yawRadians += deltaYaw
        pitchRadians = (pitchRadians + deltaPitch).coerceIn(-MAX_PITCH, MAX_PITCH)
    }

    public fun moveForward(amount: Float) {
        position += forward() * amount
    }

    public fun moveRight(amount: Float) {
        position += right() * amount
    }

    public fun moveUp(amount: Float) {
        position += Vec3.UP * amount
    }

    /** Moves along all three axes at once; amounts are in world units. */
    public fun moveLocal(
        forwardAmount: Float,
        rightAmount: Float,
        upAmount: Float,
    ) {
        position += forward() * forwardAmount + right() * rightAmount + Vec3.UP * upAmount
    }

    /** Right-handed look-at view matrix built from the camera basis. */
    public fun viewMatrix(): Mat4 {
        val right = right()
        val up = up()
        val forward = forward()
        return Mat4.of(
            floatArrayOf(
                right.x,
                right.y,
                right.z,
                -right.dot(position),
                up.x,
                up.y,
                up.z,
                -up.dot(position),
                -forward.x,
                -forward.y,
                -forward.z,
                forward.dot(position),
                0f,
                0f,
                0f,
                1f,
            ),
        )
    }

    public fun projectionMatrix(aspect: Float): Mat4 = Mat4.perspective(fovYRadians, aspect, near, far)

    /** Bridges to the frozen Phase 0 render contract camera. */
    public fun toRenderCamera(aspect: Float): Camera =
        Camera(
            position = position,
            viewMatrix = viewMatrix(),
            projectionMatrix = projectionMatrix(aspect),
        )

    /**
     * Ray through normalized image coordinates [u] (0 left, 1 right) and
     * [v] (0 top, 1 bottom) for the given aspect ratio (width / height).
     */
    public fun rayForUv(
        u: Float,
        v: Float,
        aspect: Float,
    ): Ray {
        require(aspect > 0f) { "aspect must be positive" }
        val tanHalfFov = tan(fovYRadians * 0.5f)
        val ndcX = (2f * u - 1f) * aspect * tanHalfFov
        val ndcY = (1f - 2f * v) * tanHalfFov
        val direction = (forward() + right() * ndcX + up() * ndcY).normalized()
        return Ray(position, direction)
    }

    /** Ray through the center of pixel ([x], [y]) of a [width]x[height] image. */
    public fun rayForPixel(
        x: Int,
        y: Int,
        width: Int,
        height: Int,
    ): Ray {
        require(width > 0 && height > 0) { "image size must be positive" }
        return rayForUv((x + 0.5f) / width, (y + 0.5f) / height, width.toFloat() / height)
    }

    public companion object {
        /** Pitch limit: just under 90 degrees so forward never aligns with world up. */
        public const val MAX_PITCH: Float = 1.553343f
    }
}
