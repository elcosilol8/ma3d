package dev.ma3d.physics

import dev.ma3d.math.MathKit
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Capsule character controller (Fase 1+2), built for the vertical slice:
 * WASD-style input + camera yaw in, deterministic fixed-step movement out,
 * placeholder animation state derived from speed for the rig.
 *
 * Behaviour summary (all of it exercised by tests):
 * - [CharacterController.position] is the FEET position; the capsule stands on it.
 * - Horizontal velocity accelerates toward the wished velocity (walk/run speed
 *   from [CharacterTuning]); air control uses a smaller acceleration.
 * - Gravity, jump with coyote time + input buffering, terminal velocity.
 * - Ground: contact normals with normal.y >= cos(maxSlopeDegrees) count as
 *   ground. Steeper contacts do not ground the character; it slides (gravity
 *   keeps pulling, resolution pushes it out along the normal). This is basic
 *   slope handling, not a full slope-velocity projection model.
 * - Step-up: walking into a static box whose top is within stepHeight of the
 *   feet lifts the character onto it, if the capsule fits at the lifted spot.
 * - Step-down / slope stick: while grounded, a downward probe of
 *   groundSnapDistance keeps the character glued over drops up to that size.
 * - Walls: horizontal velocity into a wall is removed, so the character slides
 *   along it. Ceilings cancel upward velocity.
 * - No rotation dynamics, no pushing of rigid bodies, no moving platforms yet.
 *   Dynamic bodies do not collide with the character.
 */

/** Animation placeholder states, derived purely from grounded + speed. */
public enum class CharacterAnimState {
    IDLE,
    WALK,
    RUN,
    AIRBORNE,
}

/**
 * Every knob gameplay/Rotlang tuning needs, as plain data so a script can
 * construct or override it field by field. Distances in metres, speeds m/s,
 * accelerations m/s^2, [gravity] is a positive magnitude pulling -Y.
 */
public data class CharacterTuning(
    public val radius: Float = 0.35f,
    public val height: Float = 1.8f,
    public val walkSpeed: Float = 4f,
    public val runSpeed: Float = 7f,
    public val groundAcceleration: Float = 40f,
    public val airAcceleration: Float = 10f,
    public val gravity: Float = 9.81f,
    public val jumpSpeed: Float = 5.5f,
    public val maxSlopeDegrees: Float = 50f,
    public val stepHeight: Float = 0.45f,
    public val groundSnapDistance: Float = 0.35f,
    public val coyoteTime: Float = 0.1f,
    public val jumpBufferTime: Float = 0.12f,
    public val terminalVelocity: Float = 40f,
) {
    init {
        require(radius.isFinite() && radius > 0f) { "radius must be > 0, got $radius" }
        require(height.isFinite() && height >= 2f * radius) {
            "height must be >= 2*radius, got height=$height radius=$radius"
        }
        require(walkSpeed.isFinite() && walkSpeed >= 0f) { "walkSpeed must be >= 0" }
        require(runSpeed.isFinite() && runSpeed >= walkSpeed) { "runSpeed must be >= walkSpeed" }
        require(groundAcceleration.isFinite() && groundAcceleration > 0f) {
            "groundAcceleration must be > 0"
        }
        require(airAcceleration.isFinite() && airAcceleration >= 0f) {
            "airAcceleration must be >= 0"
        }
        require(gravity.isFinite() && gravity > 0f) { "gravity must be > 0 (magnitude)" }
        require(jumpSpeed.isFinite() && jumpSpeed >= 0f) { "jumpSpeed must be >= 0" }
        require(maxSlopeDegrees.isFinite() && maxSlopeDegrees in 0f..89f) {
            "maxSlopeDegrees must be in [0, 89], got $maxSlopeDegrees"
        }
        require(stepHeight.isFinite() && stepHeight >= 0f) { "stepHeight must be >= 0" }
        require(groundSnapDistance.isFinite() && groundSnapDistance >= 0f) {
            "groundSnapDistance must be >= 0"
        }
        require(coyoteTime.isFinite() && coyoteTime >= 0f) { "coyoteTime must be >= 0" }
        require(jumpBufferTime.isFinite() && jumpBufferTime >= 0f) {
            "jumpBufferTime must be >= 0"
        }
        require(terminalVelocity.isFinite() && terminalVelocity > 0f) {
            "terminalVelocity must be > 0"
        }
    }
}

/**
 * One step of player input. [move].x is strafe (right positive, D key),
 * [move].y is forward (W key); magnitude above 1 is clamped, below 1 is
 * analog. [yawRadians] is the camera/character yaw: 0 faces -Z, positive yaw
 * rotates counter-clockwise seen from above (toward -X). [jump] may be an
 * edge press or held; held jump re-jumps on landing via the input buffer.
 */
public data class CharacterInput(
    public val move: Vec2 = Vec2.ZERO,
    public val yawRadians: Float = 0f,
    public val jump: Boolean = false,
    public val run: Boolean = false,
) {
    init {
        require(move.isFinite()) { "move must be finite, got $move" }
        require(yawRadians.isFinite()) { "yawRadians must be finite, got $yawRadians" }
    }

    public companion object {
        public val NONE: CharacterInput = CharacterInput()
    }
}

/** Snapshot the animation rig consumes each frame (placeholder rig state). */
public data class CharacterRigState(
    public val animState: CharacterAnimState,
    public val horizontalSpeed: Float,
    public val verticalVelocity: Float,
    public val grounded: Boolean,
    public val facingYawRadians: Float,
)

public class CharacterController(
    position: Vec3,
    public val tuning: CharacterTuning = CharacterTuning(),
) {
    /** Feet position. */
    public var position: Vec3 = position
        private set

    public var velocity: Vec3 = Vec3.ZERO
        private set

    public var isGrounded: Boolean = false
        private set

    /** Normal of the ground contact; [Vec3.UP] when airborne. */
    public var groundNormal: Vec3 = Vec3.UP
        private set

    public var facingYawRadians: Float = 0f
        private set

    private var coyoteTimer: Float = 0f
    private var jumpBufferTimer: Float = 0f

    init {
        require(position.isFinite()) { "position must be finite, got $position" }
    }

    public fun capsule(): Capsule = Capsule.vertical(position, tuning.radius, tuning.height)

    public fun horizontalSpeed(): Float = sqrt(velocity.x * velocity.x + velocity.z * velocity.z)

    /** IDLE / WALK / RUN from horizontal speed, AIRBORNE when not grounded. */
    public fun animState(): CharacterAnimState {
        if (!isGrounded) return CharacterAnimState.AIRBORNE
        val speed = horizontalSpeed()
        val runThreshold = (tuning.walkSpeed + tuning.runSpeed) * 0.5f
        return when {
            speed < IDLE_SPEED_EPSILON -> CharacterAnimState.IDLE
            speed < runThreshold -> CharacterAnimState.WALK
            else -> CharacterAnimState.RUN
        }
    }

    public fun rigState(): CharacterRigState =
        CharacterRigState(
            animState = animState(),
            horizontalSpeed = horizontalSpeed(),
            verticalVelocity = velocity.y,
            grounded = isGrounded,
            facingYawRadians = facingYawRadians,
        )

    /** Moves the character instantly, clearing velocity and timers. */
    public fun teleport(newPosition: Vec3) {
        require(newPosition.isFinite()) { "position must be finite, got $newPosition" }
        position = newPosition
        velocity = Vec3.ZERO
        isGrounded = false
        groundNormal = Vec3.UP
        coyoteTimer = 0f
        jumpBufferTimer = 0f
    }

    /** Steps against a [PhysicsWorld]'s statics at its fixed timestep. */
    public fun step(
        input: CharacterInput,
        world: PhysicsWorld,
    ) {
        step(input, world.fixedTimeStep, world.staticColliders())
    }

    /**
     * Advances one fixed step of [dt] seconds against [colliders] (processed in
     * list order; pass the same order every step for determinism).
     */
    public fun step(
        input: CharacterInput,
        dt: Float,
        colliders: List<StaticCollider>,
    ) {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite, got $dt" }
        val wasGrounded = isGrounded
        facingYawRadians = input.yawRadians

        // --- wished horizontal velocity from WASD-style input + yaw ---
        val move = clampMagnitude(input.move, 1f)
        val sinYaw = sin(input.yawRadians)
        val cosYaw = cos(input.yawRadians)
        val forward = Vec3(-sinYaw, 0f, -cosYaw)
        val right = Vec3(cosYaw, 0f, -sinYaw)
        val wishDirection = right * move.x + forward * move.y
        val targetSpeed = if (input.run) tuning.runSpeed else tuning.walkSpeed
        val targetHorizontal = wishDirection * targetSpeed
        val acceleration = if (wasGrounded) tuning.groundAcceleration else tuning.airAcceleration
        var horizontal =
            moveTowards(
                Vec3(velocity.x, 0f, velocity.z),
                targetHorizontal,
                acceleration * dt,
            )

        // --- vertical velocity: jump (buffered + coyote), gravity, ground ---
        if (input.jump) jumpBufferTimer = tuning.jumpBufferTime else jumpBufferTimer -= dt
        if (wasGrounded) coyoteTimer = tuning.coyoteTime else coyoteTimer -= dt
        var verticalVelocity = velocity.y
        var jumped = false
        if (jumpBufferTimer > 0f && (wasGrounded || coyoteTimer > 0f)) {
            verticalVelocity = tuning.jumpSpeed
            jumpBufferTimer = 0f
            coyoteTimer = 0f
            jumped = true
        } else if (wasGrounded) {
            verticalVelocity = 0f
        } else {
            verticalVelocity = max(verticalVelocity - tuning.gravity * dt, -tuning.terminalVelocity)
        }

        position += Vec3(horizontal.x, verticalVelocity, horizontal.z) * dt

        // --- collision resolution, fixed passes in collider list order ---
        val slopeCos = cos(tuning.maxSlopeDegrees * MathKit.DEG_TO_RAD)
        var groundedNow = false
        var groundNormalNow = Vec3.UP
        var hitCeiling = false
        val wallNormals = mutableListOf<Vec3>()
        repeat(SOLVER_ITERATIONS) {
            for (collider in colliders) {
                val collision = collideCapsule(capsule(), collider) ?: continue
                val normal = collision.normal
                val isGround = normal.y >= slopeCos
                // Step-up only when moving into the box; a contact that is
                // pushing the character away (e.g. after stepping down beside
                // a ledge) must not teleport it back on top.
                val movingIntoBox = horizontal.dot(normal) < -1e-3f
                if (!isGround &&
                    wasGrounded &&
                    !jumped &&
                    movingIntoBox &&
                    collider is StaticBox &&
                    tryStepUp(collider, colliders, normal)
                ) {
                    groundedNow = true
                    groundNormalNow = Vec3.UP
                    continue
                }
                position += normal * collision.depth
                when {
                    isGround -> {
                        groundedNow = true
                        groundNormalNow = normal
                    }
                    normal.y < -slopeCos -> hitCeiling = true
                    else -> wallNormals.add(normal)
                }
            }
        }

        // --- ground snap / probe: stick to ground over small drops ---
        if (!groundedNow && !jumped && verticalVelocity <= 0f && wasGrounded) {
            val probe = capsule().translated(Vec3(0f, -tuning.groundSnapDistance, 0f))
            var bestGap = Float.POSITIVE_INFINITY
            var bestNormal: Vec3? = null
            for (collider in colliders) {
                val collision = collideCapsule(probe, collider) ?: continue
                if (collision.normal.y < slopeCos) continue
                val gap = tuning.groundSnapDistance - collision.depth
                if (gap >= -1e-4f && gap < bestGap) {
                    bestGap = gap
                    bestNormal = collision.normal
                }
            }
            if (bestNormal != null) {
                position = Vec3(position.x, position.y - max(bestGap, 0f), position.z)
                groundedNow = true
                groundNormalNow = bestNormal
            }
        }

        // --- velocity fix-ups from contacts ---
        if (groundedNow && verticalVelocity < 0f) verticalVelocity = 0f
        if (hitCeiling && verticalVelocity > 0f) verticalVelocity = 0f
        for (normal in wallNormals) {
            val horizontalNormal = Vec3(normal.x, 0f, normal.z)
            val length = horizontalNormal.length()
            if (length <= 1e-6f) continue
            val unit = horizontalNormal / length
            val intoWall = horizontal.dot(unit)
            if (intoWall < 0f) horizontal -= unit * intoWall
        }

        velocity = Vec3(horizontal.x, verticalVelocity, horizontal.z)
        isGrounded = groundedNow
        groundNormal = if (groundedNow) groundNormalNow else Vec3.UP
    }

    /**
     * Step-up attempt against [box]: succeeds (and lifts [position] onto the
     * box top) when the top is within stepHeight above the feet and the capsule
     * fits at the lifted position without penetrating any collider.
     */
    private fun tryStepUp(
        box: StaticBox,
        colliders: List<StaticCollider>,
        contactNormal: Vec3,
    ): Boolean {
        if (tuning.stepHeight <= 0f) return false
        val rise = box.aabb.max.y - position.y
        if (rise <= 1e-4f || rise > tuning.stepHeight) return false
        // Shift toward the ledge so the feet land over its top face instead of
        // floating beside it; fall back to smaller shifts for tight spots.
        val intoWall = Vec3(-contactNormal.x, 0f, -contactNormal.z)
        val intoLength = intoWall.length()
        val intoUnit = if (intoLength > 1e-6f) intoWall / intoLength else Vec3.ZERO
        for (shift in floatArrayOf(tuning.radius + 0.01f, tuning.radius * 0.5f, 0f)) {
            val candidate =
                Vec3(
                    position.x + intoUnit.x * shift,
                    box.aabb.max.y,
                    position.z + intoUnit.z * shift,
                )
            val candidateCapsule = Capsule.vertical(candidate, tuning.radius, tuning.height)
            var fits = true
            for (collider in colliders) {
                val collision = collideCapsule(candidateCapsule, collider) ?: continue
                if (collision.depth > 1e-4f) {
                    fits = false
                    break
                }
            }
            if (fits) {
                position = candidate
                return true
            }
        }
        return false
    }

    private fun collideCapsule(
        capsule: Capsule,
        collider: StaticCollider,
    ): Collision? =
        when (collider) {
            is StaticPlane -> Collisions.collide(capsule, collider.plane)
            is StaticBox -> Collisions.collide(capsule, collider.aabb)
        }

    private fun clampMagnitude(
        v: Vec2,
        maxLength: Float,
    ): Vec2 {
        val length = v.length()
        return if (length > maxLength) v * (maxLength / length) else v
    }

    private fun moveTowards(
        current: Vec3,
        target: Vec3,
        maxDelta: Float,
    ): Vec3 {
        val delta = target - current
        val distance = delta.length()
        if (distance <= maxDelta || distance <= 1e-9f) return target
        return current + delta * (maxDelta / distance)
    }

    private companion object {
        private const val SOLVER_ITERATIONS: Int = 4
        private const val IDLE_SPEED_EPSILON: Float = 0.1f
    }
}
