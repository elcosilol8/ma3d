package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Solvers beyond Optimize/LinearAlgebra: linear programming (two-phase
// simplex), Levenberg-Marquardt nonlinear least squares, Kalman filtering
// and PID control. These are the workhorses behind economy balancing,
// camera/IK fitting, sensor smoothing and vehicle control.

/** Result of a linear program. */
public class LpResult(
    public val status: Status,
    public val objective: Double,
    public val solution: DoubleArray,
    public val iterations: Int,
) {
    public enum class Status {
        OPTIMAL,
        INFEASIBLE,
        UNBOUNDED,
    }
}

/**
 * Linear programming in standard form:
 * maximize c·x subject to A·x <= b, x >= 0.
 * Two-phase simplex with Bland-style smallest-index pivoting (anti-cycling),
 * so negative b entries (forcing artificial variables) are handled.
 */
public object LinearProgram {
    public fun maximize(
        objective: DoubleArray,
        constraints: Array<DoubleArray>,
        bounds: DoubleArray,
        maxIterations: Int = 10000,
    ): LpResult {
        val n = objective.size
        val m = constraints.size
        require(n > 0) { "objective must not be empty" }
        require(bounds.size == m) { "bounds size must match constraints" }
        for (row in constraints) require(row.size == n) { "constraint row size must match objective" }
        val tableau = SimplexTableau(constraints, bounds, maxIterations)
        if (!tableau.findFeasibleBasis()) {
            return LpResult(LpResult.Status.INFEASIBLE, Double.NaN, DoubleArray(n), tableau.iterations)
        }
        val bounded = tableau.optimize(objective)
        val solution = tableau.structuralSolution(n)
        if (!bounded) {
            return LpResult(LpResult.Status.UNBOUNDED, Double.POSITIVE_INFINITY, solution, tableau.iterations)
        }
        var objectiveValue = 0.0
        for (j in 0 until n) objectiveValue += objective[j] * solution[j]
        return LpResult(LpResult.Status.OPTIMAL, objectiveValue, solution, tableau.iterations)
    }

    /** Minimization wrapper: min c·x s.t. A·x <= b, x >= 0. */
    public fun minimize(
        objective: DoubleArray,
        constraints: Array<DoubleArray>,
        bounds: DoubleArray,
    ): LpResult {
        val negated = DoubleArray(objective.size) { -objective[it] }
        val result = maximize(negated, constraints, bounds)
        return LpResult(
            result.status,
            if (result.status == LpResult.Status.UNBOUNDED) Double.NEGATIVE_INFINITY else -result.objective,
            result.solution,
            result.iterations,
        )
    }
}

/**
 * Simplex tableau: variables = structural n + slack m + artificial m.
 * Rows: m constraint rows + 1 objective row. Last column = RHS.
 * Bland smallest-index entering/leaving rules prevent cycling.
 */
private class SimplexTableau(
    constraints: Array<DoubleArray>,
    bounds: DoubleArray,
    private val maxIterations: Int,
) {
    private val n: Int = constraints.firstOrNull()?.size ?: 0
    private val m: Int = constraints.size
    private val artificialStart: Int = n + m
    private val width: Int = n + 2 * m + 1
    private val rhs: Int = width - 1
    private val tableau: Array<DoubleArray> = Array(m + 1) { DoubleArray(width) }
    private val basis: IntArray = IntArray(m)

    public var iterations: Int = 0
        private set

    init {
        for (i in 0 until m) {
            for (j in 0 until n) tableau[i][j] = constraints[i][j]
            tableau[i][n + i] = 1.0
            tableau[i][artificialStart + i] = 1.0
            tableau[i][rhs] = bounds[i]
            // If b_i < 0 multiply the row by -1 so the artificial basis is
            // feasible: -A x - s + a = -b with a >= 0 basic.
            if (bounds[i] < 0.0) {
                for (j in 0 until width) tableau[i][j] = -tableau[i][j]
                tableau[i][artificialStart + i] = 1.0
            }
            basis[i] = artificialStart + i
        }
    }

    /** Phase 1: maximize -(sum of artificials). False when infeasible. */
    public fun findFeasibleBasis(): Boolean {
        val phase1Objective = DoubleArray(width)
        for (i in 0 until m) phase1Objective[artificialStart + i] = -1.0
        runPhase(phase1Objective, 0 until artificialStart + m)
        var artificialSum = 0.0
        for (i in 0 until m) {
            if (basis[i] >= artificialStart) artificialSum += tableau[i][rhs]
        }
        if (artificialSum > 1e-7) return false
        // Drive any remaining basic artificials (at zero level) out.
        for (i in 0 until m) {
            if (basis[i] >= artificialStart) {
                for (j in 0 until artificialStart) {
                    if (abs(tableau[i][j]) > EPS) {
                        pivot(i, j)
                        break
                    }
                }
            }
        }
        return true
    }

    /** Phase 2: the real objective; artificial columns are banned. */
    public fun optimize(objective: DoubleArray): Boolean {
        val phase2Objective = DoubleArray(width)
        for (j in 0 until n) phase2Objective[j] = objective[j]
        return runPhase(phase2Objective, 0 until artificialStart)
    }

    public fun structuralSolution(structuralCount: Int): DoubleArray {
        val solution = DoubleArray(structuralCount)
        for (i in 0 until m) {
            if (basis[i] < structuralCount) {
                solution[basis[i]] = max(0.0, tableau[i][rhs])
            }
        }
        return solution
    }

    /** Returns false when the phase is unbounded. */
    private fun runPhase(
        objectiveRow: DoubleArray,
        allowedColumns: IntRange,
    ): Boolean {
        // Reduced costs stored negated so the loop picks the most negative.
        for (j in 0 until width) tableau[m][j] = -objectiveRow[j]
        for (i in 0 until m) {
            val basicCost = objectiveRow[basis[i]]
            if (basicCost != 0.0) {
                for (j in 0 until width) tableau[m][j] += basicCost * tableau[i][j]
            }
        }
        while (iterations < maxIterations) {
            val entering = enteringColumn(allowedColumns)
            if (entering < 0) return true
            val leaving = leavingRow(entering)
            if (leaving < 0) return false
            pivot(leaving, entering)
        }
        return true
    }

    private fun enteringColumn(allowedColumns: IntRange): Int {
        for (j in allowedColumns) {
            if (tableau[m][j] < -EPS) return j // Bland: smallest index
        }
        return -1
    }

    private fun leavingRow(entering: Int): Int {
        var leaving = -1
        var bestRatio = Double.POSITIVE_INFINITY
        for (i in 0 until m) {
            val coefficient = tableau[i][entering]
            if (coefficient > EPS) {
                val ratio = tableau[i][rhs] / coefficient
                val tieBreak =
                    abs(ratio - bestRatio) <= EPS && leaving >= 0 && basis[i] < basis[leaving]
                if (ratio < bestRatio - EPS || tieBreak) {
                    bestRatio = ratio
                    leaving = i
                }
            }
        }
        return leaving
    }

    private fun pivot(
        row: Int,
        col: Int,
    ) {
        val pivotValue = tableau[row][col]
        for (j in 0 until width) tableau[row][j] /= pivotValue
        for (i in 0..m) {
            if (i == row) continue
            val factor = tableau[i][col]
            if (factor != 0.0) {
                for (j in 0 until width) tableau[i][j] -= factor * tableau[row][j]
            }
        }
        basis[row] = col
        iterations++
    }

    private companion object {
        private const val EPS: Double = 1e-9
    }
}

/** Result of a Levenberg-Marquardt fit. */
public class LmResult(
    public val parameters: DoubleArray,
    public val residualNorm: Double,
    public val iterations: Int,
    public val converged: Boolean,
)

/**
 * Levenberg-Marquardt nonlinear least squares: minimize sum of squares of
 * [residuals] over the parameter vector, with a numeric Jacobian. The
 * damping term interpolates between Gauss-Newton and gradient descent,
 * which makes it robust for curve fitting (damage falloff, economy curves,
 * camera calibration) from mediocre initial guesses.
 */
public object LevenbergMarquardt {
    public fun fit(
        initial: DoubleArray,
        residuals: (DoubleArray) -> DoubleArray,
        maxIterations: Int = 100,
        tolerance: Double = 1e-10,
    ): LmResult {
        require(initial.isNotEmpty()) { "initial parameters must not be empty" }
        val n = initial.size
        var params = initial.copyOf()
        var currentResiduals = residuals(params)
        var currentCost = cost(currentResiduals)
        var lambda = 1e-3
        var iterations = 0
        var converged = false
        while (iterations < maxIterations) {
            iterations++
            val jacobian = numericJacobian(params, currentResiduals, residuals)
            val m = currentResiduals.size
            // Normal equations: (J^T J + lambda * diag(J^T J)) delta = -J^T r
            val jtj = Array(n) { DoubleArray(n) }
            val jtr = DoubleArray(n)
            for (i in 0 until n) {
                for (j in 0 until n) {
                    var sum = 0.0
                    for (k in 0 until m) sum += jacobian[k][i] * jacobian[k][j]
                    jtj[i][j] = sum
                }
                var sum = 0.0
                for (k in 0 until m) sum += jacobian[k][i] * currentResiduals[k]
                jtr[i] = -sum
            }
            var accepted = false
            var innerAttempts = 0
            while (!accepted && innerAttempts < 50) {
                innerAttempts++
                val damped = Array(n) { i -> jtj[i].copyOf() }
                for (i in 0 until n) {
                    damped[i][i] += lambda * max(jtj[i][i], 1e-12)
                }
                val delta = solveLinear(damped, jtr.copyOf())
                if (delta == null) {
                    lambda *= 10.0
                    continue
                }
                val candidate = DoubleArray(n) { params[it] + delta[it] }
                val candidateResiduals = residuals(candidate)
                val candidateCost = cost(candidateResiduals)
                if (candidateCost < currentCost) {
                    val improvement = currentCost - candidateCost
                    params = candidate
                    currentResiduals = candidateResiduals
                    currentCost = candidateCost
                    lambda = max(lambda / 3.0, 1e-12)
                    accepted = true
                    if (improvement <= tolerance * max(1.0, currentCost)) {
                        converged = true
                    }
                } else {
                    lambda *= 10.0
                    if (lambda > 1e12) break
                }
            }
            if (converged || !accepted) break
        }
        return LmResult(params, sqrt(currentCost), iterations, converged || currentCost <= tolerance)
    }

    private fun cost(residuals: DoubleArray): Double {
        var sum = 0.0
        for (r in residuals) sum += r * r
        return sum
    }

    private fun numericJacobian(
        params: DoubleArray,
        baseResiduals: DoubleArray,
        residuals: (DoubleArray) -> DoubleArray,
    ): Array<DoubleArray> {
        val m = baseResiduals.size
        val n = params.size
        val jacobian = Array(m) { DoubleArray(n) }
        for (j in 0 until n) {
            val step = 1e-6 * max(1.0, abs(params[j]))
            val perturbed = params.copyOf()
            perturbed[j] += step
            val perturbedResiduals = residuals(perturbed)
            for (i in 0 until m) {
                jacobian[i][j] = (perturbedResiduals[i] - baseResiduals[i]) / step
            }
        }
        return jacobian
    }

    /** Gaussian elimination with partial pivoting; null when singular. */
    private fun solveLinear(
        matrix: Array<DoubleArray>,
        rhs: DoubleArray,
    ): DoubleArray? {
        val n = rhs.size
        val a = Array(n) { i -> matrix[i].copyOf() }
        val b = rhs.copyOf()
        for (col in 0 until n) {
            var pivotRow = col
            var pivotAbs = abs(a[col][col])
            for (row in col + 1 until n) {
                if (abs(a[row][col]) > pivotAbs) {
                    pivotAbs = abs(a[row][col])
                    pivotRow = row
                }
            }
            if (pivotAbs < 1e-14) return null
            if (pivotRow != col) {
                val tmpRow = a[col]
                a[col] = a[pivotRow]
                a[pivotRow] = tmpRow
                val tmp = b[col]
                b[col] = b[pivotRow]
                b[pivotRow] = tmp
            }
            for (row in col + 1 until n) {
                val factor = a[row][col] / a[col][col]
                for (j in col until n) a[row][j] -= factor * a[col][j]
                b[row] -= factor * b[col]
            }
        }
        val x = DoubleArray(n)
        for (row in n - 1 downTo 0) {
            var sum = b[row]
            for (j in row + 1 until n) sum -= a[row][j] * x[j]
            x[row] = sum / a[row][row]
        }
        return x
    }
}

/**
 * Scalar Kalman filter for smoothing a noisy 1D signal (ping, position,
 * battery): predict with process noise, update with a measurement.
 */
public class KalmanFilter1d(
    initialEstimate: Double = 0.0,
    initialVariance: Double = 1.0,
    public var processNoise: Double = 0.01,
    public var measurementNoise: Double = 0.1,
) {
    public var estimate: Double = initialEstimate
        private set

    public var variance: Double = initialVariance
        private set

    init {
        require(initialVariance >= 0.0) { "initialVariance must be >= 0" }
        require(processNoise >= 0.0 && measurementNoise > 0.0) { "noise parameters invalid" }
    }

    /** Advances time by [dt] under a constant-velocity-free model. */
    public fun predict(
        dt: Double = 1.0,
        controlInput: Double = 0.0,
    ): Double {
        require(dt >= 0.0) { "dt must be >= 0" }
        estimate += controlInput * dt
        variance += processNoise * dt
        return estimate
    }

    /** Incorporates a measurement; returns the posterior estimate. */
    public fun update(measurement: Double): Double {
        val gain = variance / (variance + measurementNoise)
        estimate += gain * (measurement - estimate)
        variance *= (1.0 - gain)
        return estimate
    }

    public fun predictAndUpdate(
        measurement: Double,
        dt: Double = 1.0,
    ): Double {
        predict(dt)
        return update(measurement)
    }

    public fun reset(
        estimate: Double,
        variance: Double,
    ) {
        this.estimate = estimate
        this.variance = variance
    }
}

/**
 * Constant-velocity Kalman tracker for 2D positions (entity smoothing,
 * aim assist): state (x, y, vx, vy), position measurements. Implemented as
 * two independent per-axis filters with the standard CV transition, which
 * is exact when process/measurement noise are axis-aligned.
 */
public class KalmanTracker2d(
    public var processNoise: Double = 0.1,
    public var measurementNoise: Double = 0.25,
) {
    // Per-axis state [position, velocity] and 2x2 covariance.
    private val stateX = DoubleArray(2)
    private val stateY = DoubleArray(2)
    private var covX = doubleArrayOf(1.0, 0.0, 0.0, 1.0)
    private var covY = doubleArrayOf(1.0, 0.0, 0.0, 1.0)
    private var initialized = false

    public val position: Vec2 get() = Vec2(stateX[0].toFloat(), stateY[0].toFloat())
    public val velocity: Vec2 get() = Vec2(stateX[1].toFloat(), stateY[1].toFloat())
    public val isInitialized: Boolean get() = initialized

    public fun reset(position: Vec2) {
        stateX[0] = position.x.toDouble()
        stateX[1] = 0.0
        stateY[0] = position.y.toDouble()
        stateY[1] = 0.0
        covX = doubleArrayOf(1.0, 0.0, 0.0, 1.0)
        covY = doubleArrayOf(1.0, 0.0, 0.0, 1.0)
        initialized = true
    }

    /** Predicts forward [dt] seconds without a measurement. */
    public fun predict(dt: Double) {
        require(dt >= 0.0) { "dt must be >= 0" }
        if (!initialized) return
        predictAxis(stateX, covX, dt)
        predictAxis(stateY, covY, dt)
    }

    /** Predicts [dt] then updates with a position measurement. */
    public fun update(
        measurement: Vec2,
        dt: Double,
    ): Vec2 {
        if (!initialized) {
            reset(measurement)
            return position
        }
        predict(dt)
        updateAxis(stateX, covX, measurement.x.toDouble())
        updateAxis(stateY, covY, measurement.y.toDouble())
        return position
    }

    private fun predictAxis(
        state: DoubleArray,
        cov: DoubleArray,
        dt: Double,
    ) {
        state[0] += state[1] * dt
        // P = F P F^T + Q, F = [[1, dt], [0, 1]], Q from continuous white noise accel.
        val p00 = cov[0] + dt * (cov[2] + cov[1]) + dt * dt * cov[3]
        val p01 = cov[1] + dt * cov[3]
        val p10 = cov[2] + dt * cov[3]
        val p11 = cov[3]
        val q = processNoise
        cov[0] = p00 + q * dt * dt * dt * dt / 4.0
        cov[1] = p01 + q * dt * dt * dt / 2.0
        cov[2] = p10 + q * dt * dt * dt / 2.0
        cov[3] = p11 + q * dt * dt
    }

    private fun updateAxis(
        state: DoubleArray,
        cov: DoubleArray,
        measurement: Double,
    ) {
        val innovationVariance = cov[0] + measurementNoise
        val gain0 = cov[0] / innovationVariance
        val gain1 = cov[2] / innovationVariance
        val innovation = measurement - state[0]
        state[0] += gain0 * innovation
        state[1] += gain1 * innovation
        val p00 = (1.0 - gain0) * cov[0]
        val p01 = (1.0 - gain0) * cov[1]
        val p10 = cov[2] - gain1 * cov[0]
        val p11 = cov[3] - gain1 * cov[1]
        cov[0] = p00
        cov[1] = p01
        cov[2] = p10
        cov[3] = p11
    }
}

/**
 * PID controller with anti-windup (integral clamping), derivative on
 * measurement (no setpoint kick) and output limits. For vehicle steering,
 * camera smoothing, difficulty/balance feedback loops.
 */
public class PidController(
    public var kp: Double,
    public var ki: Double,
    public var kd: Double,
    public var outputMin: Double = Double.NEGATIVE_INFINITY,
    public var outputMax: Double = Double.POSITIVE_INFINITY,
    public var integralLimit: Double = Double.POSITIVE_INFINITY,
) {
    private var integral: Double = 0.0
    private var previousMeasurement: Double? = null

    public var lastOutput: Double = 0.0
        private set

    init {
        require(outputMin <= outputMax) { "outputMin must be <= outputMax" }
        require(integralLimit > 0.0) { "integralLimit must be > 0" }
    }

    public fun update(
        setpoint: Double,
        measurement: Double,
        dt: Double,
    ): Double {
        require(dt > 0.0) { "dt must be > 0" }
        val error = setpoint - measurement
        integral = (integral + error * dt).coerceIn(-integralLimit, integralLimit)
        val derivative =
            if (previousMeasurement == null) {
                0.0
            } else {
                -(measurement - previousMeasurement!!) / dt
            }
        previousMeasurement = measurement
        val output = kp * error + ki * integral + kd * derivative
        lastOutput = output.coerceIn(outputMin, outputMax)
        // Conditional anti-windup: if saturated and error pushes further
        // into saturation, undo this step's integral accumulation.
        if (lastOutput != output && ((output > outputMax && error > 0.0) || (output < outputMin && error < 0.0))) {
            integral -= error * dt
        }
        return lastOutput
    }

    public fun reset() {
        integral = 0.0
        previousMeasurement = null
        lastOutput = 0.0
    }

    public fun integralValue(): Double = integral
}

/** Clamps [value] into [min, max]; small helper shared by control code. */
public fun clampDouble(
    value: Double,
    min: Double,
    max: Double,
): Double = min(max(value, min), max)
