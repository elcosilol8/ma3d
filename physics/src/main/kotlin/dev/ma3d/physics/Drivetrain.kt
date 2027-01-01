package dev.ma3d.physics

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Drivetrain deepening for the raycast vehicle: engine torque curve,
 * gearbox with automatic/manual shifting and shift timing, clutch launch,
 * open/locked/limited-slip differentials, Pacejka-lite tyre forces,
 * ABS/TCS/stability assists and aerodynamic drag/downforce.
 *
 * The existing [RaycastVehicle] takes a flat engine torque; this layer
 * computes the honest wheel torque for the current gear, rpm and grip so
 * the flagship vehicles accelerate, shift and slide like vehicles instead
 * of constants. Everything is a deterministic function of state + input:
 * same seed inputs, same rpm trace, replay-safe.
 */

public data class EngineSpec(
    /** (rpm, torque Nm) samples, ascending rpm; interpolated linearly. */
    public val torqueCurve: List<Pair<Float, Float>>,
    public val idleRpm: Float = 900f,
    public val redlineRpm: Float = 7000f,
    /** Engine braking torque at closed throttle, Nm at redline. */
    public val engineBrakingTorque: Float = 60f,
    /** Rotational inertia of engine + flywheel, kg m^2. */
    public val inertia: Float = 0.25f,
) {
    init {
        require(torqueCurve.size >= 2) { "torque curve needs at least two samples" }
        require(torqueCurve.zipWithNext().all { (a, b) -> a.first < b.first }) {
            "torque curve rpm must be ascending"
        }
        require(idleRpm > 0f && redlineRpm > idleRpm) { "idle/redline rpm invalid" }
    }

    public fun torqueAt(rpm: Float): Float {
        val clamped = rpm.coerceIn(torqueCurve.first().first, torqueCurve.last().first)
        for (i in 0 until torqueCurve.size - 1) {
            val (rpm0, torque0) = torqueCurve[i]
            val (rpm1, torque1) = torqueCurve[i + 1]
            if (clamped in rpm0..rpm1) {
                val t = (clamped - rpm0) / (rpm1 - rpm0)
                return torque0 + (torque1 - torque0) * t
            }
        }
        return torqueCurve.last().second
    }

    public fun peakTorque(): Float = torqueCurve.maxOf { it.second }

    public fun peakPowerKw(): Float = torqueCurve.maxOf { (rpm, torque) -> torque * rpm * RPM_TO_RAD_PER_SEC } / 1000f

    public companion object {
        public const val RPM_TO_RAD_PER_SEC: Float = 0.10471976f

        /** Naturally aspirated 2.0L petrol, ~200 Nm peak. */
        public fun petrol2000(): EngineSpec =
            EngineSpec(
                listOf(
                    900f to 90f,
                    2000f to 150f,
                    3500f to 185f,
                    4500f to 200f,
                    5500f to 195f,
                    6500f to 175f,
                    7000f to 155f,
                ),
            )

        /** Turbo diesel: early torque plateau, low redline. */
        public fun dieselTurbo(): EngineSpec =
            EngineSpec(
                listOf(
                    800f to 180f,
                    1500f to 320f,
                    2500f to 340f,
                    3500f to 300f,
                    4500f to 240f,
                ),
                idleRpm = 800f,
                redlineRpm = 4500f,
                engineBrakingTorque = 90f,
                inertia = 0.4f,
            )

        /** Electric motor: instant torque, single-speed friendly. */
        public fun electric(): EngineSpec =
            EngineSpec(
                listOf(
                    0f to 320f,
                    3000f to 320f,
                    8000f to 200f,
                    14000f to 110f,
                ),
                idleRpm = 1f,
                redlineRpm = 14000f,
                engineBrakingTorque = 120f,
                inertia = 0.08f,
            )
    }
}

public data class GearboxSpec(
    /** Forward gear ratios, first gear first. */
    public val gearRatios: List<Float>,
    public val finalDrive: Float = 3.7f,
    public val reverseRatio: Float = 3.2f,
    /** Drivetrain efficiency (0..1) applied to wheel torque. */
    public val efficiency: Float = 0.88f,
    /** Seconds with no drive torque while a shift completes. */
    public val shiftTimeSeconds: Float = 0.25f,
    /** Automatic upshift/downshift rpm thresholds. */
    public val upshiftRpmFraction: Float = 0.92f,
    public val downshiftRpmFraction: Float = 0.38f,
) {
    init {
        require(gearRatios.isNotEmpty() && gearRatios.all { it > 0f }) { "gear ratios must be > 0" }
        require(finalDrive > 0f && reverseRatio > 0f) { "final drive/reverse must be > 0" }
        require(efficiency in 0f..1f) { "efficiency must be in [0, 1]" }
        require(shiftTimeSeconds >= 0f) { "shiftTimeSeconds must be >= 0" }
    }

    public val gearCount: Int get() = gearRatios.size

    /** Total ratio engine->wheel for [gear] (0 = neutral, -1 = reverse). */
    public fun totalRatio(gear: Int): Float =
        when {
            gear == 0 -> 0f
            gear < 0 -> -reverseRatio * finalDrive
            else -> gearRatios[(gear - 1).coerceIn(0, gearRatios.size - 1)] * finalDrive
        }

    public companion object {
        public fun sixSpeedManual(): GearboxSpec = GearboxSpec(listOf(3.6f, 2.1f, 1.45f, 1.1f, 0.87f, 0.69f))

        public fun eightSpeedAuto(): GearboxSpec =
            GearboxSpec(
                listOf(4.7f, 3.1f, 2.1f, 1.6f, 1.27f, 1f, 0.84f, 0.67f),
                shiftTimeSeconds = 0.15f,
            )

        public fun singleSpeedEv(): GearboxSpec = GearboxSpec(listOf(1f), finalDrive = 9f, shiftTimeSeconds = 0f, efficiency = 0.95f)
    }
}

public enum class DifferentialKind {
    OPEN,
    LOCKED,
    LIMITED_SLIP,
}

public enum class DriveLayout {
    FRONT_WHEEL,
    REAR_WHEEL,
    ALL_WHEEL,
}

/**
 * Pacejka "magic formula" lite: F = mu * load * sin(C * atan(B * slip)).
 * Captures the rise, peak and falloff of tyre force with slip that a
 * linear model misses; coefficients are per-surface presets.
 */
public data class TyreModel(
    public val mu: Float = 1.1f,
    public val stiffnessB: Float = 10f,
    public val shapeC: Float = 1.9f,
    /** Load sensitivity: grip coefficient falls as load grows past nominal. */
    public val loadSensitivity: Float = 0.12f,
    public val nominalLoad: Float = 4000f,
) {
    init {
        require(mu >= 0f && stiffnessB > 0f && shapeC > 0f) { "tyre coefficients invalid" }
        require(nominalLoad > 0f) { "nominalLoad must be > 0" }
    }

    /** Effective mu at [load] newtons (load sensitivity). */
    public fun effectiveMu(load: Float): Float {
        if (load <= 0f) return 0f
        val ratio = load / nominalLoad
        return mu * (1f - loadSensitivity * (ratio - 1f).coerceIn(-0.5f, 2f))
    }

    /** Longitudinal force for [slipRatio] ((wheelSpeed - groundSpeed)/|groundSpeed|). */
    public fun longitudinalForce(
        slipRatio: Float,
        load: Float,
    ): Float = magicFormula(slipRatio, load)

    /** Lateral force for [slipAngleRadians]. */
    public fun lateralForce(
        slipAngleRadians: Float,
        load: Float,
    ): Float = magicFormula(slipAngleRadians, load)

    private fun magicFormula(
        slip: Float,
        load: Float,
    ): Float {
        if (load <= 0f) return 0f
        val peak = effectiveMu(load) * load
        return peak * kotlin.math.sin(shapeC * kotlin.math.atan(stiffnessB * slip))
    }

    /** Slip at which force peaks (for TCS/ABS target slip). */
    public fun peakSlip(): Float {
        // d/ds sin(C atan(B s)) = 0  =>  C atan(B s) = pi/2
        return kotlin.math.tan((kotlin.math.PI / 2.0 / shapeC).toFloat()) / stiffnessB
    }

    /**
     * Combined-slip friction ellipse: scales (fx, fy) so the resultant
     * never exceeds mu * load. Returns the scaled pair.
     */
    public fun combinedSlip(
        longitudinal: Float,
        lateral: Float,
        load: Float,
    ): Pair<Float, Float> {
        val limit = effectiveMu(load) * load
        val magnitude = kotlin.math.sqrt(longitudinal * longitudinal + lateral * lateral)
        if (magnitude <= limit || magnitude < 1e-9f) return longitudinal to lateral
        val scale = limit / magnitude
        return longitudinal * scale to lateral * scale
    }

    public companion object {
        public val DRY_ASPHALT: TyreModel = TyreModel(mu = 1.15f)
        public val WET_ASPHALT: TyreModel = TyreModel(mu = 0.65f, stiffnessB = 7f)
        public val GRAVEL: TyreModel = TyreModel(mu = 0.75f, stiffnessB = 6f, shapeC = 1.6f)
        public val SNOW: TyreModel = TyreModel(mu = 0.35f, stiffnessB = 5f, shapeC = 1.5f)
        public val ICE: TyreModel = TyreModel(mu = 0.15f, stiffnessB = 4f, shapeC = 1.4f)
        public val SLICKS: TyreModel = TyreModel(mu = 1.5f, stiffnessB = 14f, shapeC = 2f)
    }
}

public data class DrivetrainInput(
    /** 0..1 throttle pedal. */
    public val throttle: Float = 0f,
    /** 0..1 brake pedal. */
    public val brake: Float = 0f,
    /** 0..1 clutch pedal (1 = fully disengaged); manual mode. */
    public val clutch: Float = 0f,
    public val shiftUp: Boolean = false,
    public val shiftDown: Boolean = false,
    public val reverse: Boolean = false,
) {
    init {
        require(throttle in 0f..1f && brake in 0f..1f && clutch in 0f..1f) {
            "pedals must be in [0, 1]"
        }
    }
}

public data class DrivetrainOutput(
    /** Torque delivered to each driven wheel, Nm, in wheel order given. */
    public val wheelTorques: List<Float>,
    public val engineRpm: Float,
    public val gear: Int,
    public val shifting: Boolean,
    /** 0..1 clutch engagement (1 = locked). */
    public val clutchEngagement: Float,
    /** True when TCS cut engine torque this step. */
    public val tractionControlActive: Boolean,
    /** Per-wheel brake torque after ABS modulation, Nm. */
    public val brakeTorques: List<Float>,
    public val absActive: Boolean,
)

public data class AssistConfig(
    public val tractionControl: Boolean = true,
    public val abs: Boolean = true,
    /** Slip ratio above which TCS intervenes. */
    public val tcsSlipThreshold: Float = 0.18f,
    /** Slip ratio below which ABS releases brake pressure. */
    public val absSlipThreshold: Float = -0.18f,
    public val maxBrakeTorque: Float = 4500f,
) {
    init {
        require(tcsSlipThreshold > 0f && absSlipThreshold < 0f) { "slip thresholds invalid" }
        require(maxBrakeTorque >= 0f) { "maxBrakeTorque must be >= 0" }
    }
}

/**
 * Stateful drivetrain: feed it wheel speeds/loads each fixed step, apply
 * the returned torques through the vehicle's tyre model. Gear/rpm/clutch
 * state evolves deterministically.
 */
public class Drivetrain(
    public val engine: EngineSpec,
    public val gearbox: GearboxSpec,
    public val layout: DriveLayout = DriveLayout.REAR_WHEEL,
    public val differential: DifferentialKind = DifferentialKind.LIMITED_SLIP,
    /** Limited-slip locking factor 0..1 (torque bias strength). */
    public val lsdLocking: Float = 0.5f,
    public val automatic: Boolean = true,
    public val assists: AssistConfig = AssistConfig(),
    public val wheelRadius: Float = 0.35f,
) {
    init {
        require(lsdLocking in 0f..1f) { "lsdLocking must be in [0, 1]" }
        require(wheelRadius > 0f) { "wheelRadius must be > 0" }
    }

    public var gear: Int = 1
        private set

    public var engineRpm: Float = engine.idleRpm
        private set

    private var shiftTimer: Float = 0f
    private var pendingGear: Int = 1
    private var clutchEngagement: Float = 0f

    public val isShifting: Boolean get() = shiftTimer > 0f

    /** Road speed (m/s) at [rpm] in [gear]; 0 in neutral. */
    public fun speedAtRpm(
        rpm: Float,
        gear: Int,
    ): Float {
        val ratio = gearbox.totalRatio(gear)
        if (ratio == 0f) return 0f
        val wheelRadPerSec = rpm * EngineSpec.RPM_TO_RAD_PER_SEC / ratio
        return wheelRadPerSec * wheelRadius
    }

    /** Engine rpm implied by road [speed] in the current gear. */
    public fun rpmAtSpeed(speed: Float): Float {
        val ratio = gearbox.totalRatio(gear)
        if (ratio == 0f) return engine.idleRpm
        val wheelRadPerSec = speed / wheelRadius
        return abs(wheelRadPerSec * ratio) / EngineSpec.RPM_TO_RAD_PER_SEC
    }

    /** Theoretical top speed in top gear at redline (before drag). */
    public fun gearedTopSpeed(): Float = speedAtRpm(engine.redlineRpm, gearbox.gearCount)

    private fun requestShift(target: Int) {
        val clamped = target.coerceIn(-1, gearbox.gearCount)
        if (clamped == gear || isShifting) return
        pendingGear = clamped
        shiftTimer = gearbox.shiftTimeSeconds
        if (shiftTimer <= 0f) gear = clamped
    }

    /**
     * One fixed step. [wheelAngularSpeeds] and [wheelLoads] cover the
     * driven wheels (layout order: front axle first for AWD); [groundSpeed]
     * is chassis forward speed for slip computation.
     */
    public fun step(
        dt: Float,
        input: DrivetrainInput,
        wheelAngularSpeeds: List<Float>,
        wheelLoads: List<Float>,
        groundSpeed: Float,
    ): DrivetrainOutput {
        require(dt > 0f) { "dt must be > 0" }
        require(wheelAngularSpeeds.isNotEmpty()) { "needs at least one driven wheel" }
        require(wheelLoads.size == wheelAngularSpeeds.size) { "loads/speeds size mismatch" }

        if (input.reverse && gear >= 0 && abs(groundSpeed) < 0.5f) requestShift(-1)
        if (!input.reverse && gear < 0 && abs(groundSpeed) < 0.5f) requestShift(1)
        if (!automatic) {
            if (input.shiftUp) requestShift(gear + 1)
            if (input.shiftDown) requestShift(gear - 1)
        }
        if (isShifting) {
            shiftTimer -= dt
            if (shiftTimer <= 0f) {
                gear = pendingGear
                shiftTimer = 0f
            }
        }

        // Clutch: automatic launch control engages progressively with
        // throttle and speed; manual mode follows the pedal.
        clutchEngagement =
            if (automatic) {
                val launch = (abs(groundSpeed) / 3f).coerceIn(0f, 1f)
                val throttleEngage = (input.throttle * 1.5f).coerceIn(0f, 1f)
                max(launch, throttleEngage * 0.85f).coerceIn(0f, 1f)
            } else {
                1f - input.clutch
            }
        if (isShifting) clutchEngagement = 0f

        // Engine rpm: locked to wheels through the gearbox when the clutch
        // is engaged, free-revving toward throttle demand otherwise.
        val wheelRpm = rpmAtSpeed(groundSpeed)
        val freeRevTarget =
            engine.idleRpm + input.throttle * (engine.redlineRpm - engine.idleRpm)
        val targetRpm =
            if (gear == 0) {
                freeRevTarget
            } else {
                max(engine.idleRpm, wheelRpm) * clutchEngagement +
                    freeRevTarget * (1f - clutchEngagement)
            }
        val rpmRate = 9000f * dt
        engineRpm += (targetRpm - engineRpm).coerceIn(-rpmRate, rpmRate)
        engineRpm = engineRpm.coerceIn(engine.idleRpm * 0.8f, engine.redlineRpm * 1.02f)

        maybeAutoShift(input)

        // Engine torque at the crank, through gearbox and clutch.
        val engineTorque =
            if (input.throttle > 0.01f) {
                engine.torqueAt(engineRpm) * input.throttle
            } else {
                -engine.engineBrakingTorque * (engineRpm / engine.redlineRpm)
            }
        var axleTorque =
            engineTorque * gearbox.totalRatio(gear) * gearbox.efficiency * clutchEngagement
        if (gear < 0) axleTorque = -abs(axleTorque)

        // Traction control: cut torque when driven wheels spin excessively.
        var tcsActive = false
        if (assists.tractionControl && input.throttle > 0.05f) {
            val worstSlip =
                wheelAngularSpeeds.maxOf { slipRatio(it, groundSpeed) }
            if (worstSlip > assists.tcsSlipThreshold) {
                val excess = worstSlip - assists.tcsSlipThreshold
                val cut = (1f - excess * 3f).coerceIn(0.15f, 1f)
                axleTorque *= cut
                tcsActive = true
            }
        }

        val wheelTorques = distributeTorque(axleTorque, wheelAngularSpeeds, wheelLoads)

        val (brakeTorques, absActive) = brakeTorquesWithAbs(input, wheelAngularSpeeds, groundSpeed)

        return DrivetrainOutput(
            wheelTorques = wheelTorques,
            engineRpm = engineRpm,
            gear = gear,
            shifting = isShifting,
            clutchEngagement = clutchEngagement,
            tractionControlActive = tcsActive,
            brakeTorques = brakeTorques,
            absActive = absActive,
        )
    }

    private fun maybeAutoShift(input: DrivetrainInput) {
        if (!automatic || isShifting || gear <= 0) return
        if (engineRpm > engine.redlineRpm * gearbox.upshiftRpmFraction &&
            gear < gearbox.gearCount &&
            input.throttle > 0.15f
        ) {
            requestShift(gear + 1)
        } else if (engineRpm < engine.redlineRpm * gearbox.downshiftRpmFraction &&
            gear > 1 &&
            input.throttle > 0.5f
        ) {
            requestShift(gear - 1)
        }
    }

    private fun brakeTorquesWithAbs(
        input: DrivetrainInput,
        wheelAngularSpeeds: List<Float>,
        groundSpeed: Float,
    ): Pair<List<Float>, Boolean> {
        var absActive = false
        val torques =
            wheelAngularSpeeds.map { wheelSpeed ->
                var torque = input.brake * assists.maxBrakeTorque
                if (assists.abs && input.brake > 0.05f && abs(groundSpeed) > 1f) {
                    val slip = slipRatio(wheelSpeed, groundSpeed)
                    if (slip < assists.absSlipThreshold) {
                        val excess = assists.absSlipThreshold - slip
                        torque *= (1f - excess * 4f).coerceIn(0.1f, 1f)
                        absActive = true
                    }
                }
                torque
            }
        return torques to absActive
    }

    /** Slip ratio of a wheel: > 0 spinning, < 0 locking under braking. */
    public fun slipRatio(
        wheelAngularSpeed: Float,
        groundSpeed: Float,
    ): Float {
        val wheelSurfaceSpeed = wheelAngularSpeed * wheelRadius
        val denominator = max(abs(groundSpeed), 1f)
        return (wheelSurfaceSpeed - groundSpeed) / denominator
    }

    private fun distributeTorque(
        axleTorque: Float,
        wheelAngularSpeeds: List<Float>,
        wheelLoads: List<Float>,
    ): List<Float> {
        val count = wheelAngularSpeeds.size
        if (count == 1) return listOf(axleTorque)
        return when (differential) {
            DifferentialKind.OPEN -> {
                // Open diff: torque limited by the wheel with least grip,
                // approximated by load share; both sides get the same.
                val minLoad = wheelLoads.min()
                val totalLoad = wheelLoads.sum()
                val limited =
                    if (totalLoad > 0f) {
                        axleTorque * min(1f, count * minLoad / totalLoad)
                    } else {
                        axleTorque
                    }
                List(count) { limited / count }
            }
            DifferentialKind.LOCKED -> {
                val totalLoad = max(1f, wheelLoads.sum())
                wheelLoads.map { axleTorque * it / totalLoad }
            }
            DifferentialKind.LIMITED_SLIP -> {
                val openShare = axleTorque / count
                val totalLoad = max(1f, wheelLoads.sum())
                wheelLoads.map { load ->
                    val lockedShare = axleTorque * load / totalLoad
                    openShare * (1f - lsdLocking) + lockedShare * lsdLocking
                }
            }
        }
    }

    /** Resets to first gear at idle (respawn). */
    public fun reset() {
        gear = 1
        pendingGear = 1
        shiftTimer = 0f
        engineRpm = engine.idleRpm
        clutchEngagement = 0f
    }
}

/** Aerodynamic drag and downforce for a vehicle body. */
public data class AeroSpec(
    /** Drag area Cd*A in m^2. */
    public val dragArea: Float = 0.65f,
    /** Downforce area Cl*A in m^2 (positive = downforce). */
    public val downforceArea: Float = 0.4f,
    public val airDensity: Float = 1.225f,
) {
    init {
        require(dragArea >= 0f && airDensity > 0f) { "aero spec invalid" }
    }

    /** Drag force magnitude opposing motion at [speed] m/s. */
    public fun dragForce(speed: Float): Float = 0.5f * airDensity * dragArea * speed * abs(speed)

    /** Downforce magnitude (positive presses the car into the road). */
    public fun downforce(speed: Float): Float = 0.5f * airDensity * downforceArea * speed * abs(speed)

    /** Power needed just to overcome drag at [speed], watts. */
    public fun dragPower(speed: Float): Float = abs(dragForce(speed) * speed)

    /**
     * Drag-limited top speed for [wheelPowerWatts] at the wheels, by
     * bisection on drag power (deterministic, fixed iterations).
     */
    public fun dragLimitedTopSpeed(wheelPowerWatts: Float): Float {
        require(wheelPowerWatts >= 0f) { "power must be >= 0" }
        var low = 0f
        var high = 150f
        repeat(48) {
            val mid = (low + high) * 0.5f
            if (dragPower(mid) < wheelPowerWatts) low = mid else high = mid
        }
        return low
    }
}
