package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Raycast vehicle: a [RigidBody3D] chassis with spring-damper suspension
 * wheels, Ackermann steering, engine/brake torque and a simplified tyre
 * friction model (longitudinal + lateral slip with a friction ellipse).
 *
 * Ground contact comes from a caller-supplied height/normal sampler so the
 * vehicle works over planes, heightfields or physics raycasts alike:
 * the sampler receives a world point and returns ground height there
 * (or null for "no ground"). This is the standard arcade-vehicle model used
 * by Bullet/PhysX raycast vehicles, scoped honestly: no Pacejka curves, no
 * differential simulation beyond torque split, no deformable tyres.
 */

public data class GroundSample(
    public val height: Float,
    public val normal: Vec3 = Vec3.UP,
) {
    init {
        require(height.isFinite()) { "ground height must be finite" }
        require(normal.isFinite() && normal.lengthSquared() > 0f) {
            "ground normal must be non-zero and finite"
        }
    }
}

public fun interface GroundSampler {
    /** Ground under [worldPoint], or null when there is none (void). */
    public fun sample(worldPoint: Vec3): GroundSample?
}

public class Wheel(
    /** Attachment point in chassis-local space (suspension top). */
    public val localPosition: Vec3,
    public val radius: Float = 0.35f,
    public val suspensionRestLength: Float = 0.4f,
    public val suspensionStiffness: Float = 30000f,
    public val suspensionDamping: Float = 2500f,
    /** True for wheels that steer (front axle typically). */
    public val steers: Boolean = false,
    /** True for wheels receiving engine torque. */
    public val driven: Boolean = false,
    /** Left-side wheels get positive Ackermann offset sign handling. */
    public val isLeft: Boolean = true,
) {
    init {
        require(localPosition.isFinite()) { "localPosition must be finite" }
        require(radius.isFinite() && radius > 0f) { "radius must be > 0, got $radius" }
        require(suspensionRestLength.isFinite() && suspensionRestLength > 0f) {
            "suspensionRestLength must be > 0, got $suspensionRestLength"
        }
        require(suspensionStiffness.isFinite() && suspensionStiffness >= 0f) {
            "suspensionStiffness must be >= 0"
        }
        require(suspensionDamping.isFinite() && suspensionDamping >= 0f) {
            "suspensionDamping must be >= 0"
        }
    }

    /** Current steering angle (radians), set by the vehicle each step. */
    public var steerAngle: Float = 0f
        internal set

    /** Suspension compression in metres (0 = fully extended). */
    public var compression: Float = 0f
        internal set

    public var isGrounded: Boolean = false
        internal set

    /** Normal load on the tyre in newtons from the last step. */
    public var load: Float = 0f
        internal set

    /** Wheel spin angle for visuals, integrated from rolling speed. */
    public var spinAngle: Float = 0f
        internal set

    /** Angular velocity of the wheel (rad/s), for drivetrain feedback. */
    public var angularVelocity: Float = 0f
        internal set

    public var contactPoint: Vec3 = Vec3.ZERO
        internal set

    /** Compression as a fraction of rest length, clamped to [0, 1]. */
    public fun compressionFraction(): Float = (compression / suspensionRestLength).coerceIn(0f, 1f)
}

public data class VehicleInput(
    /** -1 (full reverse/brake) .. 1 (full throttle). */
    public val throttle: Float = 0f,
    /** -1 (full left) .. 1 (full right). */
    public val steering: Float = 0f,
    /** 0..1 brake pedal. */
    public val brake: Float = 0f,
    public val handbrake: Boolean = false,
) {
    init {
        require(throttle.isFinite() && throttle in -1f..1f) {
            "throttle must be in [-1, 1], got $throttle"
        }
        require(steering.isFinite() && steering in -1f..1f) {
            "steering must be in [-1, 1], got $steering"
        }
        require(brake.isFinite() && brake in 0f..1f) { "brake must be in [0, 1], got $brake" }
    }

    public companion object {
        public val NONE: VehicleInput = VehicleInput()
    }
}

public class RaycastVehicle(
    public val chassis: RigidBody3D,
    public val wheels: List<Wheel>,
    public val maxSteerAngle: Float = 0.55f,
    /** Engine torque at the driven wheels, newton-metres at full throttle. */
    public val engineTorque: Float = 2500f,
    public val brakeTorque: Float = 4000f,
    /** Tyre grip coefficient mu; friction limit = mu * load. */
    public val tyreGrip: Float = 1.1f,
    /** Lateral slip stiffness: lateral force per radian of slip angle / load. */
    public val corneringStiffness: Float = 8f,
    public val maxSpeed: Float = 60f,
    public val reverseMaxSpeed: Float = 12f,
) {
    init {
        require(wheels.isNotEmpty()) { "vehicle needs at least one wheel" }
        require(maxSteerAngle.isFinite() && maxSteerAngle > 0f) {
            "maxSteerAngle must be > 0, got $maxSteerAngle"
        }
        require(engineTorque >= 0f && brakeTorque >= 0f) { "torques must be >= 0" }
        require(tyreGrip.isFinite() && tyreGrip >= 0f) { "tyreGrip must be >= 0" }
        require(corneringStiffness >= 0f) { "corneringStiffness must be >= 0" }
        require(maxSpeed > 0f && reverseMaxSpeed > 0f) { "speed limits must be > 0" }
    }

    /** Wheelbase: distance between front-most and rear-most wheel axles. */
    public fun wheelbase(): Float {
        val zs = wheels.map { it.localPosition.z }
        return (zs.max() - zs.min()).let { if (it > 0f) it else 1f }
    }

    /** Track width: distance between left-most and right-most wheels. */
    public fun trackWidth(): Float {
        val xs = wheels.map { it.localPosition.x }
        return (xs.max() - xs.min()).let { if (it > 0f) it else 1f }
    }

    /** Forward speed of the chassis (local -Z is forward, Ma3d convention). */
    public fun forwardSpeed(): Float {
        val forward = chassis.localDirectionToWorld(Vec3.FORWARD).normalized()
        return chassis.velocity.dot(forward)
    }

    public fun speedKmh(): Float = forwardSpeed() * 3.6f

    public fun groundedWheelCount(): Int = wheels.count { it.isGrounded }

    public fun isGrounded(): Boolean = groundedWheelCount() > 0

    /**
     * Ackermann steering angles for the front axle: the inner wheel turns
     * more than the outer. Returns (leftAngle, rightAngle) for a centre
     * steering angle; positive angle = turning right (toward +X local).
     */
    public fun ackermannAngles(centreAngle: Float): Pair<Float, Float> {
        if (abs(centreAngle) < 1e-6f) return 0f to 0f
        val wheelbase = wheelbase()
        val halfTrack = trackWidth() * 0.5f
        val radius = wheelbase / tan(centreAngle)
        val left = kotlin.math.atan(wheelbase / (radius + halfTrack))
        val right = kotlin.math.atan(wheelbase / (radius - halfTrack))
        return left to right
    }

    /**
     * Applies suspension/tyre forces for one step and integrates the chassis.
     * Call once per fixed step with the same dt used for the rest of physics.
     */
    public fun step(
        dt: Float,
        input: VehicleInput,
        ground: GroundSampler,
        gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    ) {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite, got $dt" }
        val centreSteer = input.steering * maxSteerAngle
        val (leftAngle, rightAngle) = ackermannAngles(centreSteer)
        val drivenCount = max(1, wheels.count { it.driven })
        val speed = forwardSpeed()

        for (wheel in wheels) {
            wheel.steerAngle =
                if (wheel.steers) {
                    if (wheel.isLeft) leftAngle else rightAngle
                } else {
                    0f
                }
            applyWheel(wheel, dt, input, ground, drivenCount, speed)
        }
        chassis.integrate(dt, gravity)
        // Soft speed limiter: bleed forward velocity beyond the cap.
        val newSpeed = forwardSpeed()
        val forward = chassis.localDirectionToWorld(Vec3.FORWARD).normalized()
        when {
            newSpeed > maxSpeed ->
                chassis.velocity -= forward * (newSpeed - maxSpeed)
            newSpeed < -reverseMaxSpeed ->
                chassis.velocity -= forward * (newSpeed + reverseMaxSpeed)
        }
    }

    private fun applyWheel(
        wheel: Wheel,
        dt: Float,
        input: VehicleInput,
        ground: GroundSampler,
        drivenCount: Int,
        forwardSpeed: Float,
    ) {
        val attachWorld = chassis.localToWorld(wheel.localPosition)
        val down = chassis.localDirectionToWorld(Vec3(0f, -1f, 0f)).normalized()
        val sample = ground.sample(attachWorld)
        wheel.isGrounded = false
        wheel.load = 0f
        wheel.compression = 0f
        if (sample == null) {
            wheel.angularVelocity *= max(0f, 1f - dt)
            wheel.spinAngle += wheel.angularVelocity * dt
            return
        }
        // Distance from attachment to ground along the suspension direction,
        // approximated vertically (standard raycast-vehicle simplification).
        val groundPoint = Vec3(attachWorld.x, sample.height, attachWorld.z)
        val suspensionLength = (attachWorld.y - sample.height) - wheel.radius
        if (suspensionLength > wheel.suspensionRestLength) {
            wheel.angularVelocity *= max(0f, 1f - dt)
            wheel.spinAngle += wheel.angularVelocity * dt
            return
        }
        val compression =
            (wheel.suspensionRestLength - max(suspensionLength, 0f))
                .coerceAtLeast(0f)
        wheel.compression = compression
        wheel.isGrounded = true
        wheel.contactPoint = groundPoint

        val contactVelocity = chassis.pointVelocity(groundPoint)
        val compressionVelocity = contactVelocity.dot(down)
        var suspensionForce =
            wheel.suspensionStiffness * compression +
                wheel.suspensionDamping * compressionVelocity
        suspensionForce = max(suspensionForce, 0f)
        wheel.load = suspensionForce
        val up = -down
        chassis.applyForceAtPoint(up * suspensionForce, groundPoint)

        // Tyre frame: forward rotated by steer angle about local Y.
        val steerQuat =
            dev.ma3d.math.Quat
                .axisAngle(Vec3.UNIT_Y, -wheel.steerAngle)
        val localForward = steerQuat.rotate(Vec3.FORWARD)
        val tyreForward = chassis.localDirectionToWorld(localForward).normalized()
        val tyreRight =
            chassis
                .localDirectionToWorld(
                    steerQuat.rotate(Vec3.UNIT_X),
                ).normalized()
        val longitudinalSpeed = contactVelocity.dot(tyreForward)
        val lateralSpeed = contactVelocity.dot(tyreRight)

        // Longitudinal force: engine/brake torque converted at the contact
        // patch, capped by the friction ellipse budget.
        var longitudinalForce = 0f
        if (wheel.driven && input.throttle != 0f) {
            val torque = engineTorque * input.throttle / drivenCount
            longitudinalForce += torque / wheel.radius
        }
        val braking =
            input.brake > 0f ||
                input.handbrake ||
                (input.throttle < 0f && forwardSpeed > 0.5f)
        if (braking && abs(longitudinalSpeed) > 0.01f) {
            val brakeForce =
                brakeTorque / wheel.radius *
                    max(input.brake, if (input.handbrake) 1f else 0.6f)
            longitudinalForce -= signOf(longitudinalSpeed) * brakeForce
        }
        // Rolling resistance.
        longitudinalForce -= longitudinalSpeed * 12f

        // Lateral force from slip angle, linear then saturated.
        val slipAngle = atan2(lateralSpeed, max(abs(longitudinalSpeed), 1f))
        var lateralForce = -corneringStiffness * slipAngle * suspensionForce
        if (input.handbrake && !wheel.steers) {
            lateralForce *= 0.25f
        }

        // Friction ellipse: total tyre force capped at mu * load.
        val maxForce = tyreGrip * suspensionForce
        val totalForce =
            sqrt(
                longitudinalForce * longitudinalForce +
                    lateralForce * lateralForce,
            )
        if (totalForce > maxForce && totalForce > 0f) {
            val scale = maxForce / totalForce
            longitudinalForce *= scale
            lateralForce *= scale
        }
        val tyreForce = tyreForward * longitudinalForce + tyreRight * lateralForce
        chassis.applyForceAtPoint(tyreForce, groundPoint)

        wheel.angularVelocity = longitudinalSpeed / wheel.radius
        wheel.spinAngle += wheel.angularVelocity * dt
    }

    private fun signOf(value: Float): Float =
        when {
            value > 0f -> 1f
            value < 0f -> -1f
            else -> 0f
        }

    public companion object {
        /**
         * Standard four-wheel car: front steers, rear driven (RWD) by
         * default; pass drivenFront for FWD or both for AWD. Chassis mass
         * and inertia come from a box of the given half extents.
         */
        public fun car(
            id: Int,
            position: Vec3,
            mass: Float = 1200f,
            halfExtents: Vec3 = Vec3(0.9f, 0.35f, 2.1f),
            wheelRadius: Float = 0.35f,
            drivenFront: Boolean = false,
            drivenRear: Boolean = true,
        ): RaycastVehicle {
            val chassis = RigidBody3D.box(id, position, halfExtents, mass)
            val x = halfExtents.x - 0.1f
            val zFront = -halfExtents.z + 0.55f
            val zRear = halfExtents.z - 0.55f
            val y = -halfExtents.y + 0.1f
            // Suspension stiffness tuned so static compression is ~30% of travel.
            val stiffness = mass * 9.81f / 4f / 0.12f
            val damping = 2f * sqrt(stiffness * (mass / 4f)) * 0.7f

            fun makeWheel(
                localX: Float,
                localZ: Float,
                steers: Boolean,
                driven: Boolean,
                isLeft: Boolean,
            ): Wheel =
                Wheel(
                    localPosition = Vec3(localX, y, localZ),
                    radius = wheelRadius,
                    suspensionRestLength = 0.4f,
                    suspensionStiffness = stiffness,
                    suspensionDamping = damping,
                    steers = steers,
                    driven = driven,
                    isLeft = isLeft,
                )
            val wheels =
                listOf(
                    makeWheel(-x, zFront, steers = true, driven = drivenFront, isLeft = true),
                    makeWheel(x, zFront, steers = true, driven = drivenFront, isLeft = false),
                    makeWheel(-x, zRear, steers = false, driven = drivenRear, isLeft = true),
                    makeWheel(x, zRear, steers = false, driven = drivenRear, isLeft = false),
                )
            return RaycastVehicle(chassis, wheels)
        }

        /** Flat-ground sampler at height [y]. */
        public fun flatGround(y: Float = 0f): GroundSampler = GroundSampler { GroundSample(y, Vec3.UP) }

        /**
         * Heightfield sampler over a regular grid. [heights] is row-major
         * (z rows, x columns), bilinearly interpolated, clamped at edges.
         */
        public fun heightfieldGround(
            heights: FloatArray,
            columns: Int,
            rows: Int,
            cellSize: Float,
            origin: Vec3 = Vec3.ZERO,
        ): GroundSampler {
            require(columns >= 2 && rows >= 2) { "heightfield needs at least 2x2 samples" }
            require(heights.size == columns * rows) {
                "heights size ${heights.size} != $columns * $rows"
            }
            require(cellSize.isFinite() && cellSize > 0f) { "cellSize must be > 0" }
            return GroundSampler { point ->
                val gx = ((point.x - origin.x) / cellSize).coerceIn(0f, columns - 1f)
                val gz = ((point.z - origin.z) / cellSize).coerceIn(0f, rows - 1f)
                val x0 = gx.toInt().coerceAtMost(columns - 2)
                val z0 = gz.toInt().coerceAtMost(rows - 2)
                val fx = gx - x0
                val fz = gz - z0

                fun h(
                    cx: Int,
                    cz: Int,
                ): Float = heights[cz * columns + cx]
                val height =
                    (h(x0, z0) * (1f - fx) + h(x0 + 1, z0) * fx) * (1f - fz) +
                        (h(x0, z0 + 1) * (1f - fx) + h(x0 + 1, z0 + 1) * fx) * fz
                val dhdx = (h(x0 + 1, z0) - h(x0, z0)) / cellSize
                val dhdz = (h(x0, z0 + 1) - h(x0, z0)) / cellSize
                val normal = Vec3(-dhdx, 1f, -dhdz).normalized()
                GroundSample(origin.y + height, normal)
            }
        }

        /** Minimum turning radius for a wheelbase and max steer angle. */
        public fun turningRadius(
            wheelbase: Float,
            maxSteerAngle: Float,
        ): Float {
            require(wheelbase > 0f && maxSteerAngle > 0f) { "invalid turning inputs" }
            return wheelbase / tan(maxSteerAngle)
        }
    }
}
