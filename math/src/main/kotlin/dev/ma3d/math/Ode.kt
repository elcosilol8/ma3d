package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/** Derivative function dy/dt = f(t, y) for ODE integrators. */
public fun interface OdeFunction {
    public fun derivative(
        t: Double,
        y: DoubleArray,
    ): DoubleArray
}

/**
 * ODE integrators over DoubleArray state: Euler, midpoint, RK4, adaptive
 * Dormand-Prince RK45 with error control, velocity Verlet and symplectic
 * Euler for second-order systems.
 */
public object Ode {
    public fun eulerStep(
        f: OdeFunction,
        t: Double,
        y: DoubleArray,
        h: Double,
    ): DoubleArray {
        val derivative = f.derivative(t, y)
        return DoubleArray(y.size) { y[it] + h * derivative[it] }
    }

    public fun midpointStep(
        f: OdeFunction,
        t: Double,
        y: DoubleArray,
        h: Double,
    ): DoubleArray {
        val k1 = f.derivative(t, y)
        val mid = DoubleArray(y.size) { y[it] + 0.5 * h * k1[it] }
        val k2 = f.derivative(t + 0.5 * h, mid)
        return DoubleArray(y.size) { y[it] + h * k2[it] }
    }

    public fun rk4Step(
        f: OdeFunction,
        t: Double,
        y: DoubleArray,
        h: Double,
    ): DoubleArray {
        val k1 = f.derivative(t, y)
        val y2 = DoubleArray(y.size) { y[it] + 0.5 * h * k1[it] }
        val k2 = f.derivative(t + 0.5 * h, y2)
        val y3 = DoubleArray(y.size) { y[it] + 0.5 * h * k2[it] }
        val k3 = f.derivative(t + 0.5 * h, y3)
        val y4 = DoubleArray(y.size) { y[it] + h * k3[it] }
        val k4 = f.derivative(t + h, y4)
        return DoubleArray(y.size) {
            y[it] + h / 6.0 * (k1[it] + 2.0 * k2[it] + 2.0 * k3[it] + k4[it])
        }
    }

    /** Heun's method (explicit trapezoid, second order). */
    public fun heunStep(
        f: OdeFunction,
        t: Double,
        y: DoubleArray,
        h: Double,
    ): DoubleArray {
        val k1 = f.derivative(t, y)
        val predicted = DoubleArray(y.size) { y[it] + h * k1[it] }
        val k2 = f.derivative(t + h, predicted)
        return DoubleArray(y.size) { y[it] + 0.5 * h * (k1[it] + k2[it]) }
    }

    /** Classic RK45 (Fehlberg coefficients), returns 5th-order result to error estimate. */
    public fun rk45Step(
        f: OdeFunction,
        t: Double,
        y: DoubleArray,
        h: Double,
    ): Pair<DoubleArray, DoubleArray> {
        val n = y.size

        fun combine(vararg terms: Pair<Double, DoubleArray>): DoubleArray {
            val result = y.copyOf()
            for ((coefficient, k) in terms) {
                for (i in 0 until n) result[i] += h * coefficient * k[i]
            }
            return result
        }
        val k1 = f.derivative(t, y)
        val k2 = f.derivative(t + h / 4.0, combine(0.25 to k1))
        val k3 = f.derivative(t + 3.0 * h / 8.0, combine(3.0 / 32.0 to k1, 9.0 / 32.0 to k2))
        val k4 =
            f.derivative(
                t + 12.0 * h / 13.0,
                combine(1932.0 / 2197.0 to k1, -7200.0 / 2197.0 to k2, 7296.0 / 2197.0 to k3),
            )
        val k5 =
            f.derivative(
                t + h,
                combine(
                    439.0 / 216.0 to k1,
                    -8.0 to k2,
                    3680.0 / 513.0 to k3,
                    -845.0 / 4104.0 to k4,
                ),
            )
        val k6 =
            f.derivative(
                t + h / 2.0,
                combine(
                    -8.0 / 27.0 to k1,
                    2.0 to k2,
                    -3544.0 / 2565.0 to k3,
                    1859.0 / 4104.0 to k4,
                    -11.0 / 40.0 to k5,
                ),
            )
        val y5 =
            DoubleArray(n) {
                y[it] + h * (
                    16.0 / 135.0 * k1[it] + 6656.0 / 12825.0 * k3[it] +
                        28561.0 / 56430.0 * k4[it] - 9.0 / 50.0 * k5[it] + 2.0 / 55.0 * k6[it]
                )
            }
        val y4 =
            DoubleArray(n) {
                y[it] + h * (
                    25.0 / 216.0 * k1[it] + 1408.0 / 2565.0 * k3[it] +
                        2197.0 / 4104.0 * k4[it] - 1.0 / 5.0 * k5[it]
                )
            }
        val error = DoubleArray(n) { y5[it] - y4[it] }
        return y5 to error
    }

    public data class AdaptiveResult(
        public val t: Double,
        public val y: DoubleArray,
        public val acceptedSteps: Int,
        public val rejectedSteps: Int,
    ) {
        override fun equals(other: Any?): Boolean =
            other is AdaptiveResult &&
                t == other.t &&
                y.contentEquals(other.y) &&
                acceptedSteps == other.acceptedSteps &&
                rejectedSteps == other.rejectedSteps

        override fun hashCode(): Int = 31 * (31 * t.hashCode() + y.contentHashCode()) + acceptedSteps
    }

    /** Adaptive RK45 integration from t0 to t1 with absolute/relative tolerances. */
    public fun integrateAdaptive(
        f: OdeFunction,
        t0: Double,
        t1: Double,
        y0: DoubleArray,
        tolerance: Double = 1e-9,
        initialStep: Double = 0.01,
        maxSteps: Int = 100000,
    ): AdaptiveResult {
        require(t1 > t0) { "integrateAdaptive needs t1 > t0" }
        require(tolerance > 0.0) { "tolerance must be positive" }
        var t = t0
        var y = y0.copyOf()
        var h = initialStep
        var accepted = 0
        var rejected = 0
        var steps = 0
        while (t < t1 && steps < maxSteps) {
            steps++
            if (t + h > t1) h = t1 - t
            val (candidate, error) = rk45Step(f, t, y, h)
            var errorNorm = 0.0
            for (i in y.indices) {
                val scale = tolerance + tolerance * maxOf(abs(y[i]), abs(candidate[i]))
                val ratio = error[i] / scale
                errorNorm += ratio * ratio
            }
            errorNorm = sqrt(errorNorm / y.size)
            if (errorNorm <= 1.0) {
                t += h
                y = candidate
                accepted++
            } else {
                rejected++
            }
            val factor =
                if (errorNorm == 0.0) {
                    5.0
                } else {
                    (0.9 * errorNorm.pow(-0.2)).coerceIn(0.2, 5.0)
                }
            h *= factor
            require(h > 1e-15) { "adaptive step size underflow at t=$t" }
        }
        require(t >= t1 - 1e-12) { "adaptive integration exceeded maxSteps" }
        return AdaptiveResult(t, y, accepted, rejected)
    }

    /** Fixed-step integration recording every state (including the initial one). */
    public fun integrateFixed(
        f: OdeFunction,
        t0: Double,
        y0: DoubleArray,
        step: Double,
        steps: Int,
        method: (OdeFunction, Double, DoubleArray, Double) -> DoubleArray = { fn, t, y, h ->
            rk4Step(fn, t, y, h)
        },
    ): List<DoubleArray> {
        require(steps >= 0) { "steps must be >= 0" }
        val trajectory = mutableListOf(y0.copyOf())
        var y = y0.copyOf()
        var t = t0
        repeat(steps) {
            y = method(f, t, y, step)
            t += step
            trajectory.add(y.copyOf())
        }
        return trajectory
    }
}

/** Second-order system state for Verlet-family integrators: x'' = a(t, x, v). */
public class VerletState(
    public var position: DoubleArray,
    public var velocity: DoubleArray,
) {
    public fun copy(): VerletState = VerletState(position.copyOf(), velocity.copyOf())
}

public object SecondOrderIntegrators {
    /** Velocity Verlet; acceleration may depend on position only for exactness. */
    public fun velocityVerlet(
        state: VerletState,
        t: Double,
        h: Double,
        acceleration: (Double, DoubleArray, DoubleArray) -> DoubleArray,
    ) {
        val a0 = acceleration(t, state.position, state.velocity)
        val n = state.position.size
        val newPosition =
            DoubleArray(n) {
                state.position[it] + state.velocity[it] * h + 0.5 * a0[it] * h * h
            }
        val predictedVelocity = DoubleArray(n) { state.velocity[it] + a0[it] * h }
        val a1 = acceleration(t + h, newPosition, predictedVelocity)
        state.velocity = DoubleArray(n) { state.velocity[it] + 0.5 * (a0[it] + a1[it]) * h }
        state.position = newPosition
    }

    /** Symplectic (semi-implicit) Euler: stable orbits, first order. */
    public fun symplecticEuler(
        state: VerletState,
        t: Double,
        h: Double,
        acceleration: (Double, DoubleArray, DoubleArray) -> DoubleArray,
    ) {
        val a = acceleration(t, state.position, state.velocity)
        for (i in state.position.indices) {
            state.velocity[i] += a[i] * h
            state.position[i] += state.velocity[i] * h
        }
    }

    /** Leapfrog (kick-drift-kick form shares code with velocity Verlet). */
    public fun leapfrog(
        state: VerletState,
        t: Double,
        h: Double,
        acceleration: (Double, DoubleArray, DoubleArray) -> DoubleArray,
    ) {
        velocityVerlet(state, t, h, acceleration)
    }
}

/** Damped spring solved analytically (for UI/physics smoothing). */
public class DampedSpring(
    public val stiffness: Double,
    public val damping: Double,
    public val mass: Double = 1.0,
) {
    init {
        require(stiffness > 0.0 && damping >= 0.0 && mass > 0.0) { "bad spring parameters" }
    }

    public val naturalFrequency: Double get() = sqrt(stiffness / mass)
    public val dampingRatio: Double get() = damping / (2.0 * sqrt(stiffness * mass))
    public val isUnderdamped: Boolean get() = dampingRatio < 1.0

    /** Position at time t given initial displacement x0 from target and velocity v0. */
    public fun displacement(
        t: Double,
        x0: Double,
        v0: Double,
    ): Double {
        val omega = naturalFrequency
        val zeta = dampingRatio
        return when {
            zeta < 1.0 -> {
                val omegaD = omega * sqrt(1.0 - zeta * zeta)
                val envelope = kotlin.math.exp(-zeta * omega * t)
                val a = x0
                val b = (v0 + zeta * omega * x0) / omegaD
                envelope * (a * kotlin.math.cos(omegaD * t) + b * kotlin.math.sin(omegaD * t))
            }
            zeta == 1.0 -> {
                kotlin.math.exp(-omega * t) * (x0 + (v0 + omega * x0) * t)
            }
            else -> {
                val sqrtTerm = omega * sqrt(zeta * zeta - 1.0)
                val r1 = -zeta * omega + sqrtTerm
                val r2 = -zeta * omega - sqrtTerm
                val c1 = (v0 - r2 * x0) / (r1 - r2)
                val c2 = x0 - c1
                c1 * kotlin.math.exp(r1 * t) + c2 * kotlin.math.exp(r2 * t)
            }
        }
    }

    public companion object {
        public fun criticallyDamped(
            stiffness: Double,
            mass: Double = 1.0,
        ): DampedSpring = DampedSpring(stiffness, 2.0 * sqrt(stiffness * mass), mass)

        public fun fromFrequencyAndRatio(
            frequencyHz: Double,
            dampingRatio: Double,
            mass: Double = 1.0,
        ): DampedSpring {
            val omega = 2.0 * kotlin.math.PI * frequencyHz
            val stiffness = mass * omega * omega
            val damping = 2.0 * dampingRatio * sqrt(stiffness * mass)
            return DampedSpring(stiffness, damping, mass)
        }
    }
}
