package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Constrained and robust least squares: the solvers behind animation IK
// weights, audio source separation gains, terrain fitting and telemetry-free
// gameplay analytics. NNLS (Lawson-Hanson), bounded-variable least squares,
// isotonic regression (PAVA), robust IRLS regression, total least squares,
// ridge/lasso and deterministic RANSAC.
//
// Matrices are row-major Array<DoubleArray>. All solvers are deterministic:
// fixed iteration orders, no randomness except RANSAC's seeded RandomSource.

/** Result of a least-squares solve with diagnostics. */
public class LeastSquaresResult internal constructor(
    public val solution: DoubleArray,
    public val residualNorm: Double,
    public val iterations: Int,
    public val converged: Boolean,
) {
    public fun predict(row: DoubleArray): Double {
        require(row.size == solution.size) { "row width mismatch" }
        return row.indices.sumOf { row[it] * solution[it] }
    }
}

public object ConstrainedSolvers {
    private fun validate(
        a: Array<DoubleArray>,
        b: DoubleArray,
    ) {
        require(a.isNotEmpty()) { "matrix must have at least one row" }
        require(a.size == b.size) { "row count must match b length" }
        val width = a[0].size
        require(width > 0) { "matrix must have at least one column" }
        require(a.all { it.size == width }) { "matrix rows must share width" }
    }

    private fun residualNorm(
        a: Array<DoubleArray>,
        b: DoubleArray,
        x: DoubleArray,
    ): Double {
        var sum = 0.0
        for (i in a.indices) {
            val predicted = a[i].indices.sumOf { a[i][it] * x[it] }
            val r = b[i] - predicted
            sum += r * r
        }
        return sqrt(sum)
    }

    /** Solves the normal equations for the given column subset (Gaussian elimination). */
    private fun solveSubset(
        a: Array<DoubleArray>,
        b: DoubleArray,
        columns: List<Int>,
    ): DoubleArray {
        val k = columns.size
        if (k == 0) return DoubleArray(0)
        val normal = Array(k) { DoubleArray(k) }
        val rhs = DoubleArray(k)
        for (row in a.indices) {
            for (i in 0 until k) {
                rhs[i] += a[row][columns[i]] * b[row]
                for (j in 0 until k) {
                    normal[i][j] += a[row][columns[i]] * a[row][columns[j]]
                }
            }
        }
        // Tiny Tikhonov term keeps singular subsets solvable and deterministic.
        for (i in 0 until k) normal[i][i] += 1e-12
        return gaussianSolve(normal, rhs)
    }

    private fun gaussianSolve(
        matrix: Array<DoubleArray>,
        rhs: DoubleArray,
    ): DoubleArray {
        val n = rhs.size
        val aug = Array(n) { i -> DoubleArray(n + 1) { j -> if (j < n) matrix[i][j] else rhs[i] } }
        for (col in 0 until n) {
            var pivot = col
            for (row in col + 1 until n) {
                if (abs(aug[row][col]) > abs(aug[pivot][col])) pivot = row
            }
            if (pivot != col) {
                val tmp = aug[col]
                aug[col] = aug[pivot]
                aug[pivot] = tmp
            }
            val divisor = aug[col][col]
            if (abs(divisor) < 1e-300) continue
            for (row in col + 1 until n) {
                val factor = aug[row][col] / divisor
                if (factor != 0.0) {
                    for (j in col..n) aug[row][j] -= factor * aug[col][j]
                }
            }
        }
        val x = DoubleArray(n)
        for (i in n - 1 downTo 0) {
            var sum = aug[i][n]
            for (j in i + 1 until n) sum -= aug[i][j] * x[j]
            x[i] = if (abs(aug[i][i]) < 1e-300) 0.0 else sum / aug[i][i]
        }
        return x
    }

    /**
     * Non-negative least squares (Lawson-Hanson active set):
     * minimise ||Ax - b|| subject to x >= 0. Exact KKT solution, finite
     * termination; the workhorse for blend weights that must stay positive.
     */
    public fun nnls(
        a: Array<DoubleArray>,
        b: DoubleArray,
    ): LeastSquaresResult {
        validate(a, b)
        val n = a[0].size
        val x = DoubleArray(n)
        val passive = BooleanArray(n)
        var iterations = 0
        val maxIterations = 30 * n + 30
        while (iterations < maxIterations) {
            // Gradient of -||Ax-b||^2 / 2 restricted to inactive variables.
            val w = DoubleArray(n)
            for (row in a.indices) {
                val predicted = a[row].indices.sumOf { a[row][it] * x[it] }
                val r = b[row] - predicted
                for (j in 0 until n) w[j] += a[row][j] * r
            }
            var candidate = -1
            var best = 1e-12
            for (j in 0 until n) {
                if (!passive[j] && w[j] > best) {
                    best = w[j]
                    candidate = j
                }
            }
            if (candidate < 0) break
            passive[candidate] = true
            // Inner loop: solve on the passive set, backtrack to feasibility.
            var innerGuard = 0
            while (innerGuard++ < maxIterations) {
                iterations++
                val columns = (0 until n).filter { passive[it] }
                val subset = solveSubset(a, b, columns)
                val s = DoubleArray(n)
                for ((index, column) in columns.withIndex()) s[column] = subset[index]
                if (columns.all { s[it] > 0.0 }) {
                    s.copyInto(x)
                    break
                }
                var alpha = 1.0
                for (column in columns) {
                    if (s[column] <= 0.0 && x[column] - s[column] > 0.0) {
                        alpha = min(alpha, x[column] / (x[column] - s[column]))
                    }
                }
                for (j in 0 until n) x[j] += alpha * (s[j] - x[j])
                for (column in columns) {
                    if (x[column] <= 1e-14) {
                        x[column] = 0.0
                        passive[column] = false
                    }
                }
            }
        }
        return LeastSquaresResult(x, residualNorm(a, b, x), iterations, iterations < maxIterations)
    }

    /**
     * Bounded-variable least squares: minimise ||Ax - b|| with
     * lower[j] <= x[j] <= upper[j], by an active-set method with gradient
     * projection release. Bounds may be infinite on either side.
     */
    public fun bvls(
        a: Array<DoubleArray>,
        b: DoubleArray,
        lower: DoubleArray,
        upper: DoubleArray,
    ): LeastSquaresResult {
        validate(a, b)
        val n = a[0].size
        require(lower.size == n && upper.size == n) { "bound width mismatch" }
        require((0 until n).all { lower[it] <= upper[it] }) { "lower bound above upper bound" }
        val x = bvlsInitialPoint(lower, upper)
        // state: -1 at lower, 0 free, +1 at upper
        val state = bvlsInitialState(x, lower, upper)
        var iterations = 0
        val maxIterations = 60 * n + 60
        while (iterations < maxIterations) {
            iterations++
            if (bvlsFreeStep(a, b, lower, upper, x, state)) continue
            val release = bvlsReleaseCandidate(a, b, x, state)
            if (release < 0) break
            state[release] = 0
        }
        return LeastSquaresResult(x, residualNorm(a, b, x), iterations, iterations < maxIterations)
    }

    private fun bvlsInitialPoint(
        lower: DoubleArray,
        upper: DoubleArray,
    ): DoubleArray =
        DoubleArray(lower.size) { j ->
            when {
                lower[j].isFinite() && upper[j].isFinite() -> (lower[j] + upper[j]) / 2.0
                lower[j].isFinite() -> lower[j]
                upper[j].isFinite() -> upper[j]
                else -> 0.0
            }
        }

    private fun bvlsInitialState(
        x: DoubleArray,
        lower: DoubleArray,
        upper: DoubleArray,
    ): IntArray =
        IntArray(x.size) { j ->
            when {
                x[j] == lower[j] && lower[j].isFinite() -> -1
                x[j] == upper[j] && upper[j].isFinite() -> 1
                else -> 0
            }
        }

    /**
     * Solves for the free variables, stepping to the first bound hit.
     * Returns true when a variable was pinned at a bound (caller loops).
     */
    private fun bvlsFreeStep(
        a: Array<DoubleArray>,
        b: DoubleArray,
        lower: DoubleArray,
        upper: DoubleArray,
        x: DoubleArray,
        state: IntArray,
    ): Boolean {
        val n = x.size
        val free = (0 until n).filter { state[it] == 0 }
        if (free.isEmpty()) return false
        // Fixed variables fold into the right-hand side.
        val adjusted =
            DoubleArray(b.size) { row ->
                b[row] - (0 until n).filter { state[it] != 0 }.sumOf { a[row][it] * x[it] }
            }
        val subset = solveSubset(a, adjusted, free)
        var alpha = 1.0
        var blocking = -1
        var blockingState = 0
        for ((index, column) in free.withIndex()) {
            val target = subset[index]
            val hit = bvlsBoundHit(x[column], target, lower[column], upper[column])
            if (hit != null && hit.first < alpha) {
                alpha = hit.first
                blocking = column
                blockingState = hit.second
            }
        }
        for ((index, column) in free.withIndex()) {
            x[column] += alpha * (subset[index] - x[column])
            x[column] = x[column].coerceIn(lower[column], upper[column])
        }
        if (blocking < 0) return false
        state[blocking] = blockingState
        x[blocking] = if (blockingState < 0) lower[blocking] else upper[blocking]
        return true
    }

    /** (step fraction, bound state) when moving current->target crosses a bound. */
    private fun bvlsBoundHit(
        current: Double,
        target: Double,
        lower: Double,
        upper: Double,
    ): Pair<Double, Int>? =
        when {
            target < lower && current > target -> (current - lower) / (current - target) to -1
            target > upper && target > current -> (upper - current) / (target - current) to 1
            else -> null
        }

    /** KKT check: bound variable whose gradient most wants to move inward. */
    private fun bvlsReleaseCandidate(
        a: Array<DoubleArray>,
        b: DoubleArray,
        x: DoubleArray,
        state: IntArray,
    ): Int {
        val n = x.size
        val gradient = DoubleArray(n)
        for (row in a.indices) {
            val predicted = a[row].indices.sumOf { a[row][it] * x[it] }
            val r = predicted - b[row]
            for (j in 0 until n) gradient[j] += a[row][j] * r
        }
        var release = -1
        var worst = 1e-11
        for (j in 0 until n) {
            val violation =
                when (state[j]) {
                    -1 -> -gradient[j]
                    1 -> gradient[j]
                    else -> 0.0
                }
            if (violation > worst) {
                worst = violation
                release = j
            }
        }
        return release
    }

    /**
     * Isotonic regression (pool-adjacent-violators): the non-decreasing
     * sequence closest to [values] in weighted L2. Used for difficulty
     * curves, LOD thresholds and monotone calibration tables.
     */
    public fun isotonic(
        values: DoubleArray,
        weights: DoubleArray? = null,
        increasing: Boolean = true,
    ): DoubleArray {
        require(values.isNotEmpty()) { "isotonic input must not be empty" }
        val w = weights ?: DoubleArray(values.size) { 1.0 }
        require(w.size == values.size && w.all { it > 0.0 }) { "weights must be positive and match length" }
        val sign = if (increasing) 1.0 else -1.0
        val blockValue = mutableListOf<Double>()
        val blockWeight = mutableListOf<Double>()
        val blockCount = mutableListOf<Int>()
        for (i in values.indices) {
            var value = sign * values[i]
            var weight = w[i]
            var count = 1
            while (blockValue.isNotEmpty() && blockValue.last() > value) {
                val mergedWeight = blockWeight.last() + weight
                value = (blockValue.last() * blockWeight.last() + value * weight) / mergedWeight
                weight = mergedWeight
                count += blockCount.last()
                blockValue.removeAt(blockValue.size - 1)
                blockWeight.removeAt(blockWeight.size - 1)
                blockCount.removeAt(blockCount.size - 1)
            }
            blockValue.add(value)
            blockWeight.add(weight)
            blockCount.add(count)
        }
        val out = DoubleArray(values.size)
        var pos = 0
        for (block in blockValue.indices) {
            repeat(blockCount[block]) {
                out[pos++] = sign * blockValue[block]
            }
        }
        return out
    }

    /** Ridge regression: minimise ||Ax-b||^2 + lambda*||x||^2. */
    public fun ridge(
        a: Array<DoubleArray>,
        b: DoubleArray,
        lambda: Double,
    ): LeastSquaresResult {
        validate(a, b)
        require(lambda >= 0.0) { "lambda must be >= 0" }
        val n = a[0].size
        val augmented =
            Array(a.size + n) { row ->
                if (row < a.size) a[row].copyOf() else DoubleArray(n) { if (it == row - a.size) sqrt(lambda) else 0.0 }
            }
        val augmentedB = DoubleArray(a.size + n) { if (it < b.size) b[it] else 0.0 }
        val x = solveSubset(augmented, augmentedB, (0 until n).toList())
        return LeastSquaresResult(x, residualNorm(a, b, x), 1, true)
    }

    /**
     * Lasso by cyclic coordinate descent with soft thresholding:
     * minimise (1/2)||Ax-b||^2 + lambda*||x||_1. Deterministic sweep order.
     */
    public fun lasso(
        a: Array<DoubleArray>,
        b: DoubleArray,
        lambda: Double,
        maxSweeps: Int = 1000,
        tolerance: Double = 1e-10,
    ): LeastSquaresResult {
        validate(a, b)
        require(lambda >= 0.0) { "lambda must be >= 0" }
        val n = a[0].size
        val x = DoubleArray(n)
        val columnNormSq = DoubleArray(n) { j -> a.indices.sumOf { a[it][j] * a[it][j] } }
        val residual = b.copyOf()
        var sweeps = 0
        var converged = false
        while (sweeps < maxSweeps) {
            sweeps++
            var maxChange = 0.0
            for (j in 0 until n) {
                if (columnNormSq[j] == 0.0) continue
                var rho = 0.0
                for (row in a.indices) rho += a[row][j] * (residual[row] + a[row][j] * x[j])
                val updated = softThreshold(rho, lambda) / columnNormSq[j]
                val delta = updated - x[j]
                if (delta != 0.0) {
                    for (row in a.indices) residual[row] -= a[row][j] * delta
                    x[j] = updated
                    maxChange = max(maxChange, abs(delta))
                }
            }
            if (maxChange < tolerance) {
                converged = true
                break
            }
        }
        return LeastSquaresResult(x, residualNorm(a, b, x), sweeps, converged)
    }

    private fun softThreshold(
        value: Double,
        threshold: Double,
    ): Double =
        when {
            value > threshold -> value - threshold
            value < -threshold -> value + threshold
            else -> 0.0
        }
}

/** Robust loss families for IRLS regression. */
public enum class RobustLoss {
    HUBER,
    TUKEY_BISQUARE,
    CAUCHY,
}

/**
 * Robust linear regression by iteratively reweighted least squares. Outliers
 * (bad tracking samples, griefed inputs, sensor spikes) are downweighted
 * instead of dragging the fit. Scale is the MAD of residuals, re-estimated
 * each iteration; fully deterministic.
 */
public object RobustRegression {
    public fun fit(
        a: Array<DoubleArray>,
        b: DoubleArray,
        loss: RobustLoss = RobustLoss.HUBER,
        tuning: Double = 1.345,
        maxIterations: Int = 100,
    ): LeastSquaresResult {
        require(a.isNotEmpty() && a.size == b.size) { "shape mismatch" }
        require(tuning > 0.0) { "tuning must be positive" }
        val n = a[0].size
        var x = ConstrainedSolvers.ridge(a, b, 1e-9).solution
        var iterations = 0
        var converged = false
        while (iterations < maxIterations) {
            iterations++
            val residuals =
                DoubleArray(a.size) { row ->
                    b[row] - a[row].indices.sumOf { a[row][it] * x[it] }
                }
            val scale = max(1.4826 * Wavelet.medianAbsoluteDeviation(residuals), 1e-12)
            val weights =
                DoubleArray(a.size) { row ->
                    val u = residuals[row] / (tuning * scale)
                    when (loss) {
                        RobustLoss.HUBER -> if (abs(u) <= 1.0) 1.0 else 1.0 / abs(u)
                        RobustLoss.TUKEY_BISQUARE -> if (abs(u) >= 1.0) 0.0 else (1.0 - u * u) * (1.0 - u * u)
                        RobustLoss.CAUCHY -> 1.0 / (1.0 + u * u)
                    }
                }
            val weightedA =
                Array(a.size) { row ->
                    val s = sqrt(weights[row])
                    DoubleArray(n) { a[row][it] * s }
                }
            val weightedB = DoubleArray(b.size) { b[it] * sqrt(weights[it]) }
            val next = ConstrainedSolvers.ridge(weightedA, weightedB, 1e-10).solution
            val change = (0 until n).maxOf { abs(next[it] - x[it]) }
            x = next
            if (change < 1e-12) {
                converged = true
                break
            }
        }
        var residualSum = 0.0
        for (row in a.indices) {
            val r = b[row] - a[row].indices.sumOf { a[row][it] * x[it] }
            residualSum += r * r
        }
        return LeastSquaresResult(x, sqrt(residualSum), iterations, converged)
    }

    /**
     * Total least squares line fit y = slope*x + intercept minimising
     * perpendicular distances (both coordinates noisy, e.g. trajectory
     * smoothing). Returns (slope, intercept); slope is infinite for a
     * vertical line.
     */
    public fun totalLeastSquaresLine(points: List<PointD>): Pair<Double, Double> {
        require(points.size >= 2) { "need at least 2 points" }
        val cx = points.sumOf { it.x } / points.size
        val cy = points.sumOf { it.y } / points.size
        var sxx = 0.0
        var syy = 0.0
        var sxy = 0.0
        for (p in points) {
            val dx = p.x - cx
            val dy = p.y - cy
            sxx += dx * dx
            syy += dy * dy
            sxy += dx * dy
        }
        if (abs(sxy) < 1e-300) {
            return if (sxx >= syy) 0.0 to cy else Double.POSITIVE_INFINITY to cx
        }
        val slope = (syy - sxx + sqrt((syy - sxx) * (syy - sxx) + 4.0 * sxy * sxy)) / (2.0 * sxy)
        return slope to (cy - slope * cx)
    }
}

/** RANSAC result: model coefficients plus inlier mask. */
public class RansacResult internal constructor(
    public val coefficients: DoubleArray,
    public val inliers: BooleanArray,
    public val iterations: Int,
) {
    public val inlierCount: Int get() = inliers.count { it }
}

/**
 * Deterministic RANSAC for linear models: sample minimal subsets with a
 * seeded [RandomSource], score by inliers within [threshold], refit on all
 * inliers with ordinary least squares. Same seed, same model, every peer.
 */
public object Ransac {
    public fun fitLinear(
        a: Array<DoubleArray>,
        b: DoubleArray,
        threshold: Double,
        seed: Long,
        maxIterations: Int = 500,
    ): RansacResult {
        require(a.isNotEmpty() && a.size == b.size) { "shape mismatch" }
        require(threshold > 0.0) { "threshold must be positive" }
        val n = a[0].size
        require(a.size >= n) { "need at least as many rows as coefficients" }
        val random = Pcg32(seed)
        var bestInliers = BooleanArray(a.size)
        var bestCount = -1
        var iterations = 0
        while (iterations < maxIterations) {
            iterations++
            val sample = sampleDistinct(random, a.size, n)
            val sampleA = Array(n) { a[sample[it]] }
            val sampleB = DoubleArray(n) { b[sample[it]] }
            val candidate = ConstrainedSolvers.ridge(sampleA, sampleB, 1e-12).solution
            val inliers =
                BooleanArray(a.size) { row ->
                    abs(b[row] - a[row].indices.sumOf { a[row][it] * candidate[it] }) <= threshold
                }
            val count = inliers.count { it }
            if (count > bestCount) {
                bestCount = count
                bestInliers = inliers
                if (count == a.size) break
            }
        }
        val inlierRows = a.indices.filter { bestInliers[it] }
        val coefficients =
            if (inlierRows.size >= n) {
                ConstrainedSolvers
                    .ridge(
                        Array(inlierRows.size) { a[inlierRows[it]] },
                        DoubleArray(inlierRows.size) { b[inlierRows[it]] },
                        1e-12,
                    ).solution
            } else {
                DoubleArray(n)
            }
        // Final inlier mask against the refitted model.
        val finalInliers =
            BooleanArray(a.size) { row ->
                abs(b[row] - a[row].indices.sumOf { a[row][it] * coefficients[it] }) <= threshold
            }
        return RansacResult(coefficients, finalInliers, iterations)
    }

    private fun sampleDistinct(
        random: RandomSource,
        bound: Int,
        count: Int,
    ): IntArray {
        val chosen = IntArray(count)
        var filled = 0
        while (filled < count) {
            val value = random.nextInt(bound)
            if ((0 until filled).none { chosen[it] == value }) {
                chosen[filled++] = value
            }
        }
        return chosen
    }
}
