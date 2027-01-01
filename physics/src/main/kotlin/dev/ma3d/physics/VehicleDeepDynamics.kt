package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// Wave 7 vehicle depth: the pieces that existed side by side --
// [RaycastVehicle] (suspension + simplified tyres), [Drivetrain] (engine,
// gearbox, differential, ABS/TCS), [TyreModel] (Pacejka magic formula) and
// [AeroSpec] -- are integrated into one simulation with real wheel-spin
// dynamics.
//
// What this adds over the arcade vehicle:
//  * per-wheel angular velocity integrated from drive/brake torque minus
//    the tyre's longitudinal force reaction, so wheelspin, lock-up and
//    handbrake slides emerge instead of being scripted;
//  * combined-slip Pacejka forces with camber thrust, toe, load-sensitive
//    mu and a per-wheel surface grip scale (asphalt -> gravel -> ice);
//  * anti-roll bars coupling left/right suspension, longitudinal and
//    lateral load transfer feeding the tyre loads;
//  * tyre temperature, wear and pressure models that scale grip and
//    rolling resistance over a stint;
//  * ESC: a yaw-rate reference model (bicycle model) whose error is
//    corrected with differential braking, on top of the drivetrain's
//    ABS/TCS;
//  * telemetry + snapshot/hash for replays and determinism tests.
//
// Convention: chassis local -Z is forward, +X is right, +Y up. Wheel order
// is caller-defined; [DeepWheelSpec] carries axle/side so load transfer
// and the differential mapping stay explicit. Deterministic: fixed wheel
// iteration order, no wall clock, no RNG.

/** Which axle a wheel belongs to. */
public enum class Axle {
    FRONT,
    REAR,
}

/** Static description of one wheel of a [DeepVehicleSimulation]. */
public data class DeepWheelSpec(
    public val localPosition: Vec3,
    public val axle: Axle,
    public val isLeft: Boolean,
    public val radius: Float = 0.35f,
    public val width: Float = 0.25f,
    public val suspensionRestLength: Float = 0.42f,
    public val suspensionStiffness: Float = 32000f,
    public val suspensionDamping: Float = 2800f,
    /** Camber angle, radians; negative = top of tyre leaning in. */
    public val camberRadians: Float = -0.02f,
    /** Static toe angle, radians; positive = toe-in. */
    public val toeRadians: Float = 0.002f,
    /** Rotational inertia of wheel + brake disc, kg m^2. */
    public val spinInertia: Float = 1.1f,
) {
    init {
        require(localPosition.isFinite()) { "localPosition must be finite" }
        require(radius > 0f && width > 0f) { "wheel dimensions must be > 0" }
        require(suspensionRestLength > 0f) { "suspensionRestLength must be > 0" }
        require(suspensionStiffness >= 0f && suspensionDamping >= 0f) { "suspension rates >= 0" }
        require(spinInertia > 0f) { "spinInertia must be > 0" }
    }

    public val steers: Boolean
        get() = axle == Axle.FRONT
}

/** Chassis-level tuning for [DeepVehicleSimulation]. */
public data class DeepVehicleConfig(
    public val maxSteerAngle: Float = 0.55f,
    /** Anti-roll bar stiffness per axle, N per metre of differential travel. */
    public val frontAntiRoll: Float = 9000f,
    public val rearAntiRoll: Float = 6500f,
    /** Brake bias: fraction of brake torque on the front axle, 0..1. */
    public val brakeBiasFront: Float = 0.62f,
    /** Centre-of-mass height used by load-transfer estimates, metres. */
    public val comHeight: Float = 0.52f,
    /** ESC strength 0..1; 0 disables stability control. */
    public val escStrength: Float = 0.7f,
    /** Rolling resistance coefficient (force = c * load). */
    public val rollingResistance: Float = 0.012f,
    /** Tyre temperature (C) of peak grip. */
    public val optimalTyreTempC: Float = 95f,
    /** Ambient temperature (C) tyres cool toward. */
    public val ambientTempC: Float = 24f,
    /** Wear rate multiplier; 1 = standard stint life. */
    public val wearRate: Float = 1f,
) {
    init {
        require(maxSteerAngle > 0f) { "maxSteerAngle must be > 0" }
        require(frontAntiRoll >= 0f && rearAntiRoll >= 0f) { "anti-roll rates >= 0" }
        require(brakeBiasFront in 0f..1f) { "brakeBiasFront in [0,1]" }
        require(comHeight > 0f) { "comHeight must be > 0" }
        require(escStrength in 0f..1f) { "escStrength in [0,1]" }
        require(rollingResistance >= 0f) { "rollingResistance >= 0" }
        require(wearRate >= 0f) { "wearRate >= 0" }
    }
}

/** Driver input for the deep vehicle (pedals already normalised). */
public data class DeepVehicleInput(
    public val throttle: Float = 0f,
    public val brake: Float = 0f,
    /** -1 full left .. 1 full right. */
    public val steering: Float = 0f,
    public val handbrake: Boolean = false,
    public val reverse: Boolean = false,
    public val shiftUp: Boolean = false,
    public val shiftDown: Boolean = false,
) {
    init {
        require(throttle in 0f..1f && brake in 0f..1f) { "pedals in [0,1]" }
        require(steering in -1f..1f) { "steering in [-1,1]" }
    }

    public companion object {
        public val NONE: DeepVehicleInput = DeepVehicleInput()
    }
}

/** Live state of one wheel; read by presenter, audio and telemetry. */
public class DeepWheelState(
    public val spec: DeepWheelSpec,
) {
    public var steerAngle: Float = 0f
        internal set
    public var compression: Float = 0f
        internal set
    public var isGrounded: Boolean = false
        internal set
    public var load: Float = 0f
        internal set
    public var spinAngle: Float = 0f
        internal set
    public var angularVelocity: Float = 0f
        internal set
    public var slipRatio: Float = 0f
        internal set
    public var slipAngle: Float = 0f
        internal set
    public var longitudinalForce: Float = 0f
        internal set
    public var lateralForce: Float = 0f
        internal set
    public var contactPoint: Vec3 = Vec3.ZERO
        internal set
    public var surfaceGrip: Float = 1f
        internal set
    public var temperatureC: Float = 60f
        internal set
    public var wear: Float = 0f
        internal set
    public var pressureKpa: Float = 220f
        internal set

    /** Rolling speed of the contact patch, m/s. */
    public fun patchSpeed(): Float = angularVelocity * spec.radius

    /** Grip scale from temperature/wear/pressure, ~0.55..1.05. */
    public fun gripScale(optimalTempC: Float): Float {
        val tempDelta = abs(temperatureC - optimalTempC)
        val tempScale = (1f - 0.0035f * tempDelta).coerceIn(0.6f, 1.02f)
        val wearScale = (1f - 0.28f * wear.coerceIn(0f, 1f))
        val pressureScale = (1f - 0.0012f * abs(pressureKpa - 220f)).coerceIn(0.85f, 1f)
        return tempScale * wearScale * pressureScale
    }
}

/** One telemetry sample; the flagship HUD/replay overlay reads this. */
public data class VehicleTelemetry(
    public val stepCount: Long,
    public val speedKmh: Float,
    public val forwardSpeed: Float,
    public val lateralSpeed: Float,
    public val yawRate: Float,
    public val referenceYawRate: Float,
    public val escActive: Boolean,
    public val engineRpm: Float,
    public val gear: Int,
    public val longitudinalG: Float,
    public val lateralG: Float,
    public val wheelLoads: List<Float>,
    public val wheelSlipRatios: List<Float>,
    public val wheelTemperaturesC: List<Float>,
    public val groundedWheels: Int,
)

/** Snapshot for rollback/replay of the whole vehicle. */
public class DeepVehicleSnapshot(
    public val stepCount: Long,
    public val position: Vec3,
    public val velocity: Vec3,
    public val angularVelocity: Vec3,
    public val orientation: dev.ma3d.math.Quat,
    public val wheelAngularVelocities: List<Float>,
    public val wheelTemperaturesC: List<Float>,
    public val wheelWear: List<Float>,
)

/**
 * The integrated vehicle. Construct with a chassis body (mass/inertia from
 * the caller), four wheel specs (FL, FR, RL, RR by convention), a
 * drivetrain and a tyre model; call [step] once per fixed tick.
 *
 * [surfaceGripAt] maps a contact point to a grip multiplier so tracks can
 * paint gravel traps and ice patches without new physics code.
 */
public class DeepVehicleSimulation(
    public val chassis: RigidBody3D,
    wheelSpecs: List<DeepWheelSpec>,
    public val drivetrain: Drivetrain,
    public val tyre: TyreModel = TyreModel.DRY_ASPHALT,
    public val aero: AeroSpec = AeroSpec(),
    public val config: DeepVehicleConfig = DeepVehicleConfig(),
    public val surfaceGripAt: (Vec3) -> Float = { 1f },
) {
    public val wheels: List<DeepWheelState> = wheelSpecs.map { DeepWheelState(it) }

    public var stepCount: Long = 0L
        private set

    private var previousVelocity: Vec3 = chassis.velocity
    private var lastTelemetry: VehicleTelemetry? = null

    init {
        require(wheelSpecs.size == 4) { "deep vehicle needs exactly 4 wheels" }
        require(wheelSpecs.count { it.axle == Axle.FRONT } == 2) { "needs 2 front wheels" }
        require(wheelSpecs.count { it.axle == Axle.REAR } == 2) { "needs 2 rear wheels" }
        chassis.canSleep = false
    }

    public fun wheelbase(): Float {
        val frontZ = wheels.filter { it.spec.axle == Axle.FRONT }.map { it.spec.localPosition.z }
        val rearZ = wheels.filter { it.spec.axle == Axle.REAR }.map { it.spec.localPosition.z }
        val span = abs((frontZ.averageOrZero()) - (rearZ.averageOrZero()))
        return if (span > 0.1f) span else 2.6f
    }

    public fun trackWidth(): Float {
        val xs = wheels.map { it.spec.localPosition.x }
        val span = (xs.max() - xs.min())
        return if (span > 0.1f) span else 1.6f
    }

    public fun forwardSpeed(): Float {
        val forward = chassis.localDirectionToWorld(Vec3.FORWARD).normalized()
        return chassis.velocity.dot(forward)
    }

    public fun lateralSpeed(): Float {
        val right = chassis.localDirectionToWorld(Vec3.UNIT_X).normalized()
        return chassis.velocity.dot(right)
    }

    public fun speedKmh(): Float = forwardSpeed() * 3.6f

    public fun telemetry(): VehicleTelemetry? = lastTelemetry

    /**
     * Bicycle-model reference yaw rate for ESC: the yaw the driver is
     * asking for, capped by available friction (mu*g/v).
     */
    public fun referenceYawRate(steering: Float): Float {
        val speed = forwardSpeed()
        if (abs(speed) < 0.5f) return 0f
        val steer = steering * config.maxSteerAngle
        val kinematic = speed * kotlin.math.tan(steer) / wheelbase()
        val frictionCap = tyre.mu * 9.81f / max(1f, abs(speed))
        return kinematic.coerceIn(-frictionCap, frictionCap)
    }

    /** Ackermann angles (left, right) for a centre steering angle. */
    public fun ackermannAngles(centreAngle: Float): Pair<Float, Float> {
        if (abs(centreAngle) < 1e-6f) return 0f to 0f
        val base = wheelbase()
        val halfTrack = trackWidth() * 0.5f
        val radius = base / kotlin.math.tan(centreAngle)
        val left = atan2(base, radius + halfTrack)
        val right = atan2(base, radius - halfTrack)
        return left to right
    }

    /**
     * Static + dynamic load per wheel (newtons) for the current
     * acceleration state: weight distribution, longitudinal transfer under
     * accel/braking, lateral transfer in corners. Suspension forces are
     * what actually act on the chassis; this estimate feeds tyre load
     * sensitivity and telemetry before contact is solved.
     */
    public fun estimatedLoads(
        longitudinalAccel: Float,
        lateralAccel: Float,
    ): List<Float> {
        val mass = if (chassis.mass.isFinite()) chassis.mass else 1200f
        val weight = mass * 9.81f
        val base = wheelbase()
        val frontZ =
            wheels
                .filter { it.spec.axle == Axle.FRONT }
                .map { it.spec.localPosition.z }
                .averageOrZero()
        val rearZ =
            wheels
                .filter { it.spec.axle == Axle.REAR }
                .map { it.spec.localPosition.z }
                .averageOrZero()
        // COM at local origin: front weight fraction from geometry.
        val frontFraction = (abs(rearZ) / max(0.1f, abs(frontZ) + abs(rearZ))).coerceIn(0.2f, 0.8f)
        val longitudinalTransfer = mass * longitudinalAccel * config.comHeight / base
        val lateralTransferTotal = mass * lateralAccel * config.comHeight / trackWidth()
        return wheels.map { wheel ->
            val axleWeight =
                if (wheel.spec.axle == Axle.FRONT) {
                    weight * frontFraction - longitudinalTransfer
                } else {
                    weight * (1f - frontFraction) + longitudinalTransfer
                }
            val sideSign = if (wheel.spec.isLeft) 1f else -1f
            val lateralShare =
                if (wheel.spec.axle == Axle.FRONT) {
                    lateralTransferTotal * frontFraction
                } else {
                    lateralTransferTotal * (1f - frontFraction)
                }
            max(0f, axleWeight * 0.5f + sideSign * lateralShare * 0.5f)
        }
    }

    /** Advances the vehicle one fixed step. */
    public fun step(
        dt: Float,
        input: DeepVehicleInput,
        ground: GroundSampler,
        gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    ): VehicleTelemetry {
        require(dt.isFinite() && dt > 0f) { "dt must be positive" }
        val centreSteer = input.steering * config.maxSteerAngle
        val (leftSteer, rightSteer) = ackermannAngles(centreSteer)
        for (wheel in wheels) {
            wheel.steerAngle =
                if (!wheel.spec.steers) {
                    0f
                } else if (wheel.spec.isLeft) {
                    leftSteer
                } else {
                    rightSteer
                } + wheel.spec.toeRadians * if (wheel.spec.isLeft) 1f else -1f
        }

        // 1) Suspension rays + anti-roll coupling.
        val compressions = FloatArray(wheels.size)
        val compressionRates = FloatArray(wheels.size)
        for ((index, wheel) in wheels.withIndex()) {
            val attachWorld = chassis.localToWorld(wheel.spec.localPosition)
            val sample = ground.sample(attachWorld)
            val up = chassis.localDirectionToWorld(Vec3.UP).normalized()
            if (sample == null) {
                wheel.isGrounded = false
                wheel.compression = 0f
                wheel.load = 0f
                continue
            }
            val groundPoint = Vec3(attachWorld.x, sample.height, attachWorld.z)
            val distanceAlongUp = (attachWorld - groundPoint).dot(up)
            val travel = wheel.spec.suspensionRestLength + wheel.spec.radius
            val compression = (travel - distanceAlongUp).coerceIn(0f, wheel.spec.suspensionRestLength)
            val pointVelocity = chassis.pointVelocity(attachWorld)
            compressions[index] = compression
            compressionRates[index] = -pointVelocity.dot(up)
            wheel.compression = compression
            wheel.isGrounded = compression > 0.001f
            wheel.contactPoint = groundPoint
            wheel.surfaceGrip = surfaceGripAt(groundPoint).coerceIn(0f, 2f)
        }
        val antiRollForces = antiRollForces(compressions)
        for ((index, wheel) in wheels.withIndex()) {
            if (!wheel.isGrounded) continue
            val spring = wheel.spec.suspensionStiffness * compressions[index]
            val damper = wheel.spec.suspensionDamping * compressionRates[index]
            val force = max(0f, spring + damper + antiRollForces[index])
            wheel.load = force
            val up = chassis.localDirectionToWorld(Vec3.UP).normalized()
            val attachWorld = chassis.localToWorld(wheel.spec.localPosition)
            chassis.applyForceAtPoint(up * force, attachWorld)
        }

        // Downforce is distributed to the axles through the chassis.
        val speed = forwardSpeed()
        val downforce = aero.downforce(speed)
        if (downforce > 0f) {
            chassis.applyForce(Vec3(0f, -downforce, 0f))
        }
        val drag = aero.dragForce(speed)
        if (abs(drag) > 0f) {
            val forward = chassis.localDirectionToWorld(Vec3.FORWARD).normalized()
            chassis.applyForce(forward * -drag)
        }

        // 2) Drivetrain: driven-wheel speeds/loads in layout order.
        val drivenIndices = drivenWheelIndices()
        val drivetrainOutput =
            drivetrain.step(
                dt = dt,
                input =
                    DrivetrainInput(
                        throttle = input.throttle,
                        brake = input.brake,
                        reverse = input.reverse,
                        shiftUp = input.shiftUp,
                        shiftDown = input.shiftDown,
                    ),
                wheelAngularSpeeds = drivenIndices.map { wheels[it].angularVelocity },
                wheelLoads = drivenIndices.map { wheels[it].load },
                groundSpeed = speed,
            )

        // 3) ESC differential braking on top of ABS brake torques.
        val yawRate = chassis.angularVelocity.dot(Vec3.UP)
        val referenceYaw = referenceYawRate(input.steering)
        val escBrakes = escBrakeTorques(yawRate, referenceYaw, speed)
        val escActive = escBrakes.any { it > 1f }

        // 4) Tyre forces + wheel spin integration.
        for ((index, wheel) in wheels.withIndex()) {
            val driveTorque = driveTorqueFor(index, drivenIndices, drivetrainOutput.wheelTorques)
            var brakeTorque = brakeTorqueFor(index, input, drivetrainOutput.brakeTorques, drivenIndices)
            brakeTorque += escBrakes[index]
            if (input.handbrake && wheel.spec.axle == Axle.REAR) {
                brakeTorque += 6000f
            }
            applyTyreForces(wheel, dt, driveTorque, brakeTorque)
            updateTyreState(wheel, dt)
        }

        chassis.integrate(dt, gravity)
        stepCount++

        val acceleration = (chassis.velocity - previousVelocity) / dt
        previousVelocity = chassis.velocity
        val forward = chassis.localDirectionToWorld(Vec3.FORWARD).normalized()
        val right = chassis.localDirectionToWorld(Vec3.UNIT_X).normalized()
        val telemetry =
            VehicleTelemetry(
                stepCount = stepCount,
                speedKmh = speedKmh(),
                forwardSpeed = forwardSpeed(),
                lateralSpeed = lateralSpeed(),
                yawRate = chassis.angularVelocity.dot(Vec3.UP),
                referenceYawRate = referenceYaw,
                escActive = escActive,
                engineRpm = drivetrainOutput.engineRpm,
                gear = drivetrainOutput.gear,
                longitudinalG = acceleration.dot(forward) / 9.81f,
                lateralG = acceleration.dot(right) / 9.81f,
                wheelLoads = wheels.map { it.load },
                wheelSlipRatios = wheels.map { it.slipRatio },
                wheelTemperaturesC = wheels.map { it.temperatureC },
                groundedWheels = wheels.count { it.isGrounded },
            )
        lastTelemetry = telemetry
        return telemetry
    }

    private fun antiRollForces(compressions: FloatArray): FloatArray {
        val forces = FloatArray(wheels.size)
        for (axle in Axle.entries) {
            val leftIndex = wheels.indexOfFirst { it.spec.axle == axle && it.spec.isLeft }
            val rightIndex = wheels.indexOfFirst { it.spec.axle == axle && !it.spec.isLeft }
            if (leftIndex < 0 || rightIndex < 0) continue
            val stiffness =
                if (axle == Axle.FRONT) config.frontAntiRoll else config.rearAntiRoll
            val differential = compressions[leftIndex] - compressions[rightIndex]
            // Bar resists roll: pushes the compressed side up harder and
            // unloads the drooping side.
            forces[leftIndex] += stiffness * differential
            forces[rightIndex] -= stiffness * differential
        }
        return forces
    }

    private fun drivenWheelIndices(): List<Int> =
        when (drivetrain.layout) {
            DriveLayout.FRONT_WHEEL ->
                wheels.indices.filter { wheels[it].spec.axle == Axle.FRONT }
            DriveLayout.REAR_WHEEL ->
                wheels.indices.filter { wheels[it].spec.axle == Axle.REAR }
            DriveLayout.ALL_WHEEL ->
                wheels.indices.toList()
        }

    private fun driveTorqueFor(
        wheelIndex: Int,
        drivenIndices: List<Int>,
        wheelTorques: List<Float>,
    ): Float {
        val position = drivenIndices.indexOf(wheelIndex)
        return if (position >= 0) wheelTorques.getOrElse(position) { 0f } else 0f
    }

    private fun brakeTorqueFor(
        wheelIndex: Int,
        input: DeepVehicleInput,
        absBrakeTorques: List<Float>,
        drivenIndices: List<Int>,
    ): Float {
        // Drivetrain ABS output covers driven wheels; non-driven wheels get
        // bias-split pedal torque with a simple lock guard.
        val position = drivenIndices.indexOf(wheelIndex)
        if (position >= 0 && absBrakeTorques.isNotEmpty()) {
            return absBrakeTorques.getOrElse(position) { 0f }
        }
        val axleShare =
            if (wheels[wheelIndex].spec.axle == Axle.FRONT) {
                config.brakeBiasFront
            } else {
                1f - config.brakeBiasFront
            }
        return input.brake * 4500f * axleShare * 2f
    }

    /**
     * ESC: when actual yaw diverges from the bicycle-model reference,
     * brake the wheel that creates a correcting yaw moment (outer front
     * for oversteer, inner rear for understeer, simplified to side-based
     * differential braking proportional to the error).
     */
    private fun escBrakeTorques(
        yawRate: Float,
        referenceYaw: Float,
        speed: Float,
    ): FloatArray {
        val torques = FloatArray(wheels.size)
        if (config.escStrength <= 0f || abs(speed) < 3f) return torques
        val error = yawRate - referenceYaw
        if (abs(error) < 0.04f) return torques
        val magnitude = min(3500f, abs(error) * 9000f) * config.escStrength
        // Positive yaw error (rotating too much toward +Y): brake right
        // wheels to yaw back; negative error brakes the left side.
        val brakeLeft = error < 0f
        for ((index, wheel) in wheels.withIndex()) {
            if (wheel.spec.isLeft == brakeLeft && wheel.isGrounded) {
                torques[index] = magnitude * if (wheel.spec.axle == Axle.FRONT) 0.65f else 0.35f
            }
        }
        return torques
    }

    private fun applyTyreForces(
        wheel: DeepWheelState,
        dt: Float,
        driveTorque: Float,
        brakeTorque: Float,
    ) {
        val spec = wheel.spec
        if (!wheel.isGrounded || wheel.load <= 0f) {
            // Airborne: wheel spins freely under drive/brake torque.
            val netTorque = driveTorque - brakeTorque * signOf(wheel.angularVelocity)
            wheel.angularVelocity += netTorque / spec.spinInertia * dt
            wheel.spinAngle += wheel.angularVelocity * dt
            wheel.longitudinalForce = 0f
            wheel.lateralForce = 0f
            wheel.slipRatio = 0f
            wheel.slipAngle = 0f
            return
        }
        // Wheel frame: forward rotated by steer around chassis up.
        val chassisForward = chassis.localDirectionToWorld(Vec3.FORWARD).normalized()
        val chassisRight = chassis.localDirectionToWorld(Vec3.UNIT_X).normalized()
        val up = chassis.localDirectionToWorld(Vec3.UP).normalized()
        val cosSteer = kotlin.math.cos(wheel.steerAngle)
        val sinSteer = kotlin.math.sin(wheel.steerAngle)
        val wheelForward = (chassisForward * cosSteer + chassisRight * sinSteer).normalized()
        val wheelRight = (chassisRight * cosSteer - chassisForward * sinSteer).normalized()

        val contactVelocity = chassis.pointVelocity(wheel.contactPoint)
        val groundLongitudinal = contactVelocity.dot(wheelForward)
        val groundLateral = contactVelocity.dot(wheelRight)
        wheel.slipAngle =
            atan2(groundLateral, max(1f, abs(groundLongitudinal))) *
            if (groundLongitudinal >= 0f) 1f else -1f
        val gripScale = wheel.surfaceGrip * wheel.gripScale(config.optimalTyreTempC)
        val effectiveTyre = tyre.copy(mu = tyre.mu * gripScale)
        val camberThrust = -sin(spec.camberRadians) * wheel.load * 0.6f * gripScale
        val rolling =
            config.rollingResistance * wheel.load *
                (1f + 0.002f * abs(220f - wheel.pressureKpa))

        // Wheel spin is stiff (small inertia, big torques): substep the
        // slip/force/spin loop so launch wheelspin settles near the
        // Pacejka peak instead of overshooting into the force falloff
        // where TCS then strangles the axle. Chassis force is the
        // substep average.
        val substeps = 8
        val subDt = dt / substeps
        var longitudinalSum = 0f
        var lateralSum = 0f
        repeat(substeps) {
            val slipDenominator = max(1f, abs(groundLongitudinal))
            wheel.slipRatio = (wheel.patchSpeed() - groundLongitudinal) / slipDenominator
            var longitudinal = effectiveTyre.longitudinalForce(wheel.slipRatio, wheel.load)
            var lateral = -effectiveTyre.lateralForce(wheel.slipAngle, wheel.load) + camberThrust
            val combined = effectiveTyre.combinedSlip(longitudinal, lateral, wheel.load)
            longitudinal = combined.first - rolling * signOf(groundLongitudinal)
            lateral = combined.second
            longitudinalSum += longitudinal
            lateralSum += lateral
            val reactionTorque = longitudinal * spec.radius
            val brakeDirection = signOf(wheel.angularVelocity)
            val netTorque = driveTorque - reactionTorque - brakeTorque * brakeDirection
            val newOmega = wheel.angularVelocity + netTorque / spec.spinInertia * subDt
            wheel.angularVelocity =
                if (brakeTorque > 0f && signOf(newOmega) != brakeDirection && driveTorque == 0f) {
                    0f
                } else {
                    newOmega
                }
            wheel.spinAngle += wheel.angularVelocity * subDt
        }
        val longitudinal = longitudinalSum / substeps
        val lateral = lateralSum / substeps
        wheel.longitudinalForce = longitudinal
        wheel.lateralForce = lateral
        val force = wheelForward * longitudinal + wheelRight * lateral
        // Project out the suspension axis component; suspension owns Y.
        val planarForce = force - up * force.dot(up)
        chassis.applyForceAtPoint(planarForce, wheel.contactPoint)
    }

    private fun updateTyreState(
        wheel: DeepWheelState,
        dt: Float,
    ) {
        // Slip energy heats the tyre; airflow cools it toward ambient.
        val slipPower =
            abs(wheel.longitudinalForce * wheel.slipRatio * max(1f, abs(wheel.patchSpeed()))) +
                abs(wheel.lateralForce * wheel.slipAngle * max(1f, abs(wheel.patchSpeed())))
        val heating = slipPower * 0.000012f
        val cooling = (wheel.temperatureC - config.ambientTempC) * 0.02f
        wheel.temperatureC =
            (wheel.temperatureC + (heating - cooling) * dt).coerceIn(config.ambientTempC, 160f)
        val wearIncrement =
            (abs(wheel.slipRatio) + abs(wheel.slipAngle)) *
                (wheel.load / 4000f) * 0.0004f * config.wearRate * dt * 60f
        wheel.wear = (wheel.wear + wearIncrement).coerceIn(0f, 1f)
        // Pressure follows temperature (ideal gas, simplified).
        wheel.pressureKpa = 220f * (wheel.temperatureC + 273.15f) / (60f + 273.15f)
    }

    public fun snapshot(): DeepVehicleSnapshot =
        DeepVehicleSnapshot(
            stepCount = stepCount,
            position = chassis.position,
            velocity = chassis.velocity,
            angularVelocity = chassis.angularVelocity,
            orientation = chassis.orientation,
            wheelAngularVelocities = wheels.map { it.angularVelocity },
            wheelTemperaturesC = wheels.map { it.temperatureC },
            wheelWear = wheels.map { it.wear },
        )

    public fun restore(snapshot: DeepVehicleSnapshot) {
        require(snapshot.wheelAngularVelocities.size == wheels.size) { "snapshot wheel count differs" }
        chassis.position = snapshot.position
        chassis.velocity = snapshot.velocity
        chassis.angularVelocity = snapshot.angularVelocity
        chassis.orientation = snapshot.orientation
        for ((index, wheel) in wheels.withIndex()) {
            wheel.angularVelocity = snapshot.wheelAngularVelocities[index]
            wheel.temperatureC = snapshot.wheelTemperaturesC[index]
            wheel.wear = snapshot.wheelWear[index]
        }
        stepCount = snapshot.stepCount
        previousVelocity = chassis.velocity
    }

    /** Hash over chassis + wheel spin/thermal state for replay checks. */
    public fun stateHash(): Long {
        var hash = chassis.stateHash() xor stepCount
        for (wheel in wheels) {
            hash = hash * 1099511628211L xor (wheel.angularVelocity.toRawBits().toLong() and 0xFFFFFFFFL)
            hash = hash * 1099511628211L xor (wheel.temperatureC.toRawBits().toLong() and 0xFFFFFFFFL)
            hash = hash * 1099511628211L xor (wheel.wear.toRawBits().toLong() and 0xFFFFFFFFL)
        }
        return hash
    }

    public companion object {
        /** Standard hatchback: FL, FR, RL, RR at ride height over y=0. */
        public fun hatchback(
            position: Vec3 = Vec3(0f, 0.72f, 0f),
            layout: DriveLayout = DriveLayout.FRONT_WHEEL,
        ): DeepVehicleSimulation {
            val chassis =
                RigidBody3D.box(
                    id = 0,
                    position = position,
                    halfExtents = Vec3(0.85f, 0.35f, 2.1f),
                    mass = 1250f,
                )
            val specs =
                listOf(
                    DeepWheelSpec(Vec3(-0.78f, -0.25f, -1.35f), Axle.FRONT, isLeft = true),
                    DeepWheelSpec(Vec3(0.78f, -0.25f, -1.35f), Axle.FRONT, isLeft = false),
                    DeepWheelSpec(Vec3(-0.78f, -0.25f, 1.35f), Axle.REAR, isLeft = true),
                    DeepWheelSpec(Vec3(0.78f, -0.25f, 1.35f), Axle.REAR, isLeft = false),
                )
            return DeepVehicleSimulation(
                chassis = chassis,
                wheelSpecs = specs,
                drivetrain =
                    Drivetrain(
                        engine = EngineSpec.petrol2000(),
                        gearbox = GearboxSpec.sixSpeedManual(),
                        layout = layout,
                    ),
            )
        }

        private fun signOf(value: Float): Float =
            when {
                value > 0f -> 1f
                value < 0f -> -1f
                else -> 0f
            }

        private fun List<Float>.averageOrZero(): Float = if (isEmpty()) 0f else sum() / size
    }
}
