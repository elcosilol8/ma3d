package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Advanced numerical integration: arbitrary-order Gauss-Legendre quadrature
 * (nodes computed by Newton iteration on Legendre polynomials), Romberg
 * extrapolation, symplectic Yoshida composition, implicit midpoint for stiff
 * oscillators, and screw-linear interpolation for dual quaternions.
 */
public object GaussLegendre {
    public class Rule(
        public val nodes: DoubleArray,
        public val weights: DoubleArray,
    )

    private val cache: MutableMap<Int, Rule> = mutableMapOf()

    /** n-point rule on [-1, 1]; exact for polynomials up to degree 2n-1. */
    public fun rule(n: Int): Rule {
        require(n in 1..64) { "n must be in 1..64" }
        cache[n]?.let { return it }
        val nodes = DoubleArray(n)
        val weights = DoubleArray(n)
        val half = (n + 1) / 2
        for (i in 0 until half) {
            var root = cos(Math.PI * (i + 0.75) / (n + 0.5))
            repeat(100) {
                val (value, derivative) = legendreAndDerivative(n, root)
                val delta = value / derivative
                root -= delta
                if (abs(delta) < 1e-15) return@repeat
            }
            val (_, derivative) = legendreAndDerivative(n, root)
            val weight = 2.0 / ((1.0 - root * root) * derivative * derivative)
            nodes[i] = -root
            nodes[n - 1 - i] = root
            weights[i] = weight
            weights[n - 1 - i] = weight
        }
        val rule = Rule(nodes, weights)
        cache[n] = rule
        return rule
    }

    public fun integrate(
        f: (Double) -> Double,
        a: Double,
        b: Double,
        n: Int = 8,
    ): Double {
        val rule = rule(n)
        val mid = (a + b) / 2.0
        val halfLength = (b - a) / 2.0
        var sum = 0.0
        for (i in 0 until n) {
            sum += rule.weights[i] * f(mid + halfLength * rule.nodes[i])
        }
        return sum * halfLength
    }

    /** Composite rule: [panels] panels of n-point Gauss-Legendre. */
    public fun integrateComposite(
        f: (Double) -> Double,
        a: Double,
        b: Double,
        panels: Int,
        n: Int = 5,
    ): Double {
        require(panels >= 1) { "panels must be >= 1" }
        val width = (b - a) / panels
        var sum = 0.0
        for (panel in 0 until panels) {
            sum += integrate(f, a + panel * width, a + (panel + 1) * width, n)
        }
        return sum
    }

    private fun legendreAndDerivative(
        n: Int,
        x: Double,
    ): Pair<Double, Double> {
        var p0 = 1.0
        var p1 = x
        if (n == 0) return 1.0 to 0.0
        if (n == 1) return x to 1.0
        for (k in 2..n) {
            val p2 = ((2 * k - 1) * x * p1 - (k - 1) * p0) / k
            p0 = p1
            p1 = p2
        }
        val derivative = n * (x * p1 - p0) / (x * x - 1.0)
        return p1 to derivative
    }
}

/** Romberg integration: Richardson extrapolation of the trapezoid rule. */
public object Romberg {
    public class Result(
        public val value: Double,
        public val errorEstimate: Double,
        public val levelsUsed: Int,
        public val evaluations: Int,
    )

    public fun integrate(
        f: (Double) -> Double,
        a: Double,
        b: Double,
        tolerance: Double = 1e-12,
        maxLevels: Int = 16,
    ): Result {
        require(maxLevels in 1..24) { "maxLevels must be in 1..24" }
        val table = Array(maxLevels) { DoubleArray(maxLevels) }
        var evaluations = 0
        var h = b - a
        table[0][0] = 0.5 * h * (f(a) + f(b))
        evaluations += 2
        for (level in 1 until maxLevels) {
            h /= 2.0
            var sum = 0.0
            val newPoints = 1 shl (level - 1)
            for (i in 0 until newPoints) {
                sum += f(a + (2 * i + 1) * h)
                evaluations++
            }
            table[level][0] = 0.5 * table[level - 1][0] + h * sum
            var factor = 4.0
            for (column in 1..level) {
                table[level][column] =
                    table[level][column - 1] +
                    (table[level][column - 1] - table[level - 1][column - 1]) / (factor - 1.0)
                factor *= 4.0
            }
            val error = abs(table[level][level] - table[level][level - 1])
            if (error <= tolerance) {
                return Result(table[level][level], error, level + 1, evaluations)
            }
        }
        val last = maxLevels - 1
        return Result(
            table[last][last],
            abs(table[last][last] - table[last][last - 1]),
            maxLevels,
            evaluations,
        )
    }
}

/**
 * Symplectic integrators for Hamiltonian systems (orbits, springs): energy
 * error stays bounded instead of drifting, unlike RK methods. Yoshida's
 * triple-jump composition lifts leapfrog to 4th order.
 */
public object SymplecticIntegrators {
    public class State(
        public val position: DoubleArray,
        public val velocity: DoubleArray,
    ) {
        public fun copy(): State = State(position.copyOf(), velocity.copyOf())
    }

    /** One leapfrog (kick-drift-kick) step; acceleration depends on position. */
    public fun leapfrogStep(
        state: State,
        dt: Double,
        acceleration: (DoubleArray) -> DoubleArray,
    ): State {
        val a0 = acceleration(state.position)
        val halfVelocity = DoubleArray(state.velocity.size) { state.velocity[it] + 0.5 * dt * a0[it] }
        val newPosition = DoubleArray(state.position.size) { state.position[it] + dt * halfVelocity[it] }
        val a1 = acceleration(newPosition)
        val newVelocity = DoubleArray(state.velocity.size) { halfVelocity[it] + 0.5 * dt * a1[it] }
        return State(newPosition, newVelocity)
    }

    /** 4th-order Yoshida composition of leapfrog steps. */
    public fun yoshida4Step(
        state: State,
        dt: Double,
        acceleration: (DoubleArray) -> DoubleArray,
    ): State {
        val w1 = 1.0 / (2.0 - Math.cbrt(2.0))
        val w0 = -Math.cbrt(2.0) * w1
        var current = leapfrogStep(state, w1 * dt, acceleration)
        current = leapfrogStep(current, w0 * dt, acceleration)
        current = leapfrogStep(current, w1 * dt, acceleration)
        return current
    }

    public fun integrate(
        initial: State,
        dt: Double,
        steps: Int,
        fourthOrder: Boolean = true,
        acceleration: (DoubleArray) -> DoubleArray,
    ): State {
        require(steps >= 0) { "steps must be >= 0" }
        var current = initial.copy()
        repeat(steps) {
            current =
                if (fourthOrder) {
                    yoshida4Step(current, dt, acceleration)
                } else {
                    leapfrogStep(current, dt, acceleration)
                }
        }
        return current
    }
}

/**
 * Implicit midpoint rule solved by Newton iteration: A-stable and
 * symplectic, so stiff oscillators stay stable at large steps where explicit
 * methods explode.
 */
public object ImplicitMidpoint {
    public class Result(
        public val state: DoubleArray,
        public val iterations: Int,
        public val converged: Boolean,
    )

    public fun step(
        state: DoubleArray,
        dt: Double,
        derivative: (DoubleArray) -> DoubleArray,
        tolerance: Double = 1e-12,
        maxIterations: Int = 100,
    ): Result {
        // Newton iteration on F(y) = y - state - dt * f((state + y) / 2) = 0
        // with a finite-difference Jacobian. Fixed-point iteration diverges
        // for stiff problems (dt * Lipschitz > 1); Newton does not.
        val n = state.size
        var estimate = state.copyOf()
        val initialDerivative = derivative(state)
        for (i in 0 until n) estimate[i] = state[i] + dt * initialDerivative[i]

        fun residual(candidate: DoubleArray): DoubleArray {
            val midpoint = DoubleArray(n) { (state[it] + candidate[it]) / 2.0 }
            val slope = derivative(midpoint)
            return DoubleArray(n) { candidate[it] - state[it] - dt * slope[it] }
        }

        for (iteration in 1..maxIterations) {
            val baseResidual = residual(estimate)
            val maxResidual = baseResidual.maxOfOrNull { abs(it) } ?: 0.0
            if (maxResidual <= tolerance) {
                return Result(estimate, iteration, converged = true)
            }
            // Jacobian by forward differences.
            val jacobian = Array(n) { DoubleArray(n) }
            for (column in 0 until n) {
                val perturbed = estimate.copyOf()
                val h = 1e-7 * maxOf(1.0, abs(estimate[column]))
                perturbed[column] += h
                val perturbedResidual = residual(perturbed)
                for (row in 0 until n) {
                    jacobian[row][column] = (perturbedResidual[row] - baseResidual[row]) / h
                }
            }
            val delta = solveLinear(jacobian, baseResidual) ?: return Result(estimate, iteration, converged = false)
            var maxChange = 0.0
            for (i in 0 until n) {
                estimate[i] -= delta[i]
                maxChange = maxOf(maxChange, abs(delta[i]))
            }
            if (maxChange <= tolerance) {
                return Result(estimate, iteration, converged = true)
            }
        }
        return Result(estimate, maxIterations, converged = false)
    }

    /** Gaussian elimination with partial pivoting; null when singular. */
    private fun solveLinear(
        matrix: Array<DoubleArray>,
        rhs: DoubleArray,
    ): DoubleArray? {
        val n = rhs.size
        val augmented = Array(n) { row -> DoubleArray(n + 1) { column -> if (column < n) matrix[row][column] else rhs[row] } }
        for (column in 0 until n) {
            var pivot = column
            for (row in column + 1 until n) {
                if (abs(augmented[row][column]) > abs(augmented[pivot][column])) pivot = row
            }
            if (abs(augmented[pivot][column]) < 1e-14) return null
            if (pivot != column) {
                val tmp = augmented[pivot]
                augmented[pivot] = augmented[column]
                augmented[column] = tmp
            }
            for (row in column + 1 until n) {
                val factor = augmented[row][column] / augmented[column][column]
                for (k in column..n) {
                    augmented[row][k] -= factor * augmented[column][k]
                }
            }
        }
        val solution = DoubleArray(n)
        for (row in n - 1 downTo 0) {
            var sum = augmented[row][n]
            for (column in row + 1 until n) {
                sum -= augmented[row][column] * solution[column]
            }
            solution[row] = sum / augmented[row][row]
        }
        return solution
    }

    public fun integrate(
        initial: DoubleArray,
        dt: Double,
        steps: Int,
        derivative: (DoubleArray) -> DoubleArray,
    ): DoubleArray {
        require(steps >= 0) { "steps must be >= 0" }
        var current = initial.copyOf()
        repeat(steps) {
            current = step(current, dt, derivative).state
        }
        return current
    }
}

/** Quaternion exponential/logarithm and angular-velocity integration. */
public object QuatIntegration {
    /** Exponential map: rotation vector (axis * angle) to unit quaternion. */
    public fun exp(rotationVector: Vec3): Quat {
        val angle = rotationVector.length()
        if (angle < 1e-8f) {
            return Quat(rotationVector.x / 2f, rotationVector.y / 2f, rotationVector.z / 2f, 1f).normalized()
        }
        val half = angle / 2f
        val scale = sin(half) / angle
        return Quat(
            rotationVector.x * scale,
            rotationVector.y * scale,
            rotationVector.z * scale,
            cos(half),
        )
    }

    /** Logarithm map: unit quaternion to rotation vector (shortest arc). */
    public fun log(quaternion: Quat): Vec3 {
        var q = quaternion.normalized()
        if (q.w < 0f) q = Quat(-q.x, -q.y, -q.z, -q.w)
        val vectorLength = sqrt(q.x * q.x + q.y * q.y + q.z * q.z)
        if (vectorLength < 1e-8f) {
            return Vec3(q.x * 2f, q.y * 2f, q.z * 2f)
        }
        val angle = 2f * acos(q.w.coerceIn(-1f, 1f))
        val scale = angle / vectorLength
        return Vec3(q.x * scale, q.y * scale, q.z * scale)
    }

    /** Integrates constant angular velocity (rad/s, world frame) over dt. */
    public fun integrateAngularVelocity(
        orientation: Quat,
        angularVelocity: Vec3,
        dt: Float,
    ): Quat = (exp(angularVelocity * dt) * orientation).normalized()

    /** Quaternion power: fractional rotation, q^t for t in any real range. */
    public fun pow(
        quaternion: Quat,
        exponent: Float,
    ): Quat = exp(log(quaternion) * exponent)
}

/**
 * Screw-linear interpolation (ScLERP) for dual quaternions: constant screw
 * motion between rigid transforms, the correct generalization of slerp.
 * Falls back to normalized lerp for near-identical transforms.
 */
public object DualQuatScrew {
    public fun interpolate(
        from: DualQuat,
        to: DualQuat,
        t: Float,
    ): DualQuat {
        val clamped = t.coerceIn(0f, 1f)
        val a = from.normalized()
        var b = to.normalized()
        if (a.real.dot(b.real) < 0f) {
            b = DualQuat(negate(b.real), negate(b.dual))
        }
        val relative = b * conjugate(a)
        val screw = screwParameters(relative)
        if (screw == null) {
            return a.blend(b, clamped)
        }
        val (axis, moment, angle, translation) = screw
        val partial = fromScrew(axis, moment, angle * clamped, translation * clamped)
        return (partial * a).normalized()
    }

    /** Dual-quaternion power via screw parameters: dq^t. */
    public fun pow(
        value: DualQuat,
        exponent: Float,
    ): DualQuat = interpolate(DualQuat.IDENTITY, value, exponent)

    private class Screw(
        val axis: Vec3,
        val moment: Vec3,
        val angle: Float,
        val translation: Float,
    ) {
        operator fun component1(): Vec3 = axis

        operator fun component2(): Vec3 = moment

        operator fun component3(): Float = angle

        operator fun component4(): Float = translation
    }

    private fun screwParameters(dq: DualQuat): Screw? {
        val real = dq.real.normalized()
        val vectorLength = sqrt(real.x * real.x + real.y * real.y + real.z * real.z)
        if (vectorLength < 1e-6f) return null
        val angle = 2f * acos(real.w.coerceIn(-1f, 1f))
        val axis = Vec3(real.x / vectorLength, real.y / vectorLength, real.z / vectorLength)
        // Dual part: qd = 0.5 * t_quat * qr  =>  translation vector extraction.
        val transform = dq.toTransform()
        val translationVector = transform.position
        val translation = translationVector.dot(axis)
        // Closest point c on the screw axis: c = 0.5 * (t_perp + cot(angle/2) * axis x t);
        // the Plücker moment is m = c x axis.
        val perpendicular = translationVector - axis * translation
        val cotHalf = cos(angle / 2f) / sin(angle / 2f)
        val axisPoint = (perpendicular + axis.cross(translationVector) * cotHalf) * 0.5f
        val moment = axisPoint.cross(axis)
        return Screw(axis, moment, angle, translation)
    }

    private fun fromScrew(
        axis: Vec3,
        moment: Vec3,
        angle: Float,
        translation: Float,
    ): DualQuat {
        val half = angle / 2f
        val sinHalf = sin(half)
        val cosHalf = cos(half)
        val real = Quat(axis.x * sinHalf, axis.y * sinHalf, axis.z * sinHalf, cosHalf)
        // Dual part from screw theory:
        // qd = (-d/2 * sinHalf,  sinHalf * m + (d/2) * cosHalf * axis) in (w, xyz) layout.
        val dualVector = moment * sinHalf + axis * (translation / 2f * cosHalf)
        val dual = Quat(dualVector.x, dualVector.y, dualVector.z, -translation / 2f * sinHalf)
        return DualQuat(real, dual)
    }

    private fun conjugate(dq: DualQuat): DualQuat = DualQuat(dq.real.conjugate(), dq.dual.conjugate())

    private fun negate(q: Quat): Quat = Quat(-q.x, -q.y, -q.z, -q.w)
}
