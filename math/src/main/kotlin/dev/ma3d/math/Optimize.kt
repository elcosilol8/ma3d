package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

/** Result of an optimization run. */
public data class OptimizeResult(
    public val point: DoubleArray,
    public val value: Double,
    public val iterations: Int,
    public val converged: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is OptimizeResult &&
            point.contentEquals(other.point) &&
            value == other.value &&
            iterations == other.iterations &&
            converged == other.converged

    override fun hashCode(): Int = 31 * point.contentHashCode() + value.hashCode()
}

/** Numerical differentiation helpers (central differences). */
public object FiniteDifferences {
    public fun gradient(
        f: (DoubleArray) -> Double,
        x: DoubleArray,
        epsilon: Double = 1e-6,
    ): DoubleArray {
        val result = DoubleArray(x.size)
        val work = x.copyOf()
        for (i in x.indices) {
            val original = work[i]
            work[i] = original + epsilon
            val plus = f(work)
            work[i] = original - epsilon
            val minus = f(work)
            work[i] = original
            result[i] = (plus - minus) / (2.0 * epsilon)
        }
        return result
    }

    public fun jacobian(
        f: (DoubleArray) -> DoubleArray,
        x: DoubleArray,
        epsilon: Double = 1e-6,
    ): Matrix {
        val base = f(x)
        val rows = base.size
        val cols = x.size
        val data = DoubleArray(rows * cols)
        val work = x.copyOf()
        for (j in 0 until cols) {
            val original = work[j]
            work[j] = original + epsilon
            val plus = f(work)
            work[j] = original - epsilon
            val minus = f(work)
            work[j] = original
            for (i in 0 until rows) {
                data[i * cols + j] = (plus[i] - minus[i]) / (2.0 * epsilon)
            }
        }
        return Matrix.of(rows, cols, data)
    }

    public fun hessian(
        f: (DoubleArray) -> Double,
        x: DoubleArray,
        epsilon: Double = 1e-4,
    ): Matrix {
        val n = x.size
        val data = DoubleArray(n * n)
        val work = x.copyOf()
        val center = f(x)
        for (i in 0 until n) {
            val originalI = work[i]
            work[i] = originalI + epsilon
            val plusI = f(work)
            work[i] = originalI - epsilon
            val minusI = f(work)
            work[i] = originalI
            data[i * n + i] = (plusI - 2.0 * center + minusI) / (epsilon * epsilon)
            for (j in i + 1 until n) {
                val originalJ = work[j]
                work[i] = originalI + epsilon
                work[j] = originalJ + epsilon
                val pp = f(work)
                work[j] = originalJ - epsilon
                val pm = f(work)
                work[i] = originalI - epsilon
                val mm = f(work)
                work[j] = originalJ + epsilon
                val mp = f(work)
                work[i] = originalI
                work[j] = originalJ
                val value = (pp - pm - mp + mm) / (4.0 * epsilon * epsilon)
                data[i * n + j] = value
                data[j * n + i] = value
            }
        }
        return Matrix.of(n, n, data)
    }
}

/**
 * Minimization algorithms: gradient descent with line search, momentum,
 * Adam, Nelder-Mead simplex, coordinate descent, conjugate gradient,
 * simulated annealing (seeded) and 1D methods (golden section, Brent).
 */
public object Optimize {
    private fun norm(v: DoubleArray): Double {
        var sum = 0.0
        for (value in v) sum += value * value
        return sqrt(sum)
    }

    /** Backtracking Armijo line search along [direction]; returns the step size. */
    public fun lineSearch(
        f: (DoubleArray) -> Double,
        x: DoubleArray,
        direction: DoubleArray,
        gradientAtX: DoubleArray,
        initialStep: Double = 1.0,
    ): Double {
        val fx = f(x)
        var slope = 0.0
        for (i in x.indices) slope += gradientAtX[i] * direction[i]
        var step = initialStep
        for (iteration in 0 until 60) {
            val candidate = DoubleArray(x.size) { x[it] + step * direction[it] }
            if (f(candidate) <= fx + 1e-4 * step * slope) return step
            step *= 0.5
        }
        return step
    }

    public fun gradientDescent(
        f: (DoubleArray) -> Double,
        start: DoubleArray,
        tolerance: Double = 1e-10,
        maxIterations: Int = 10000,
    ): OptimizeResult {
        var x = start.copyOf()
        var iterations = 0
        var converged = false
        while (iterations < maxIterations) {
            val gradient = FiniteDifferences.gradient(f, x)
            if (norm(gradient) < tolerance) {
                converged = true
                break
            }
            val direction = DoubleArray(x.size) { -gradient[it] }
            val step = lineSearch(f, x, direction, gradient)
            x = DoubleArray(x.size) { x[it] + step * direction[it] }
            iterations++
        }
        return OptimizeResult(x, f(x), iterations, converged)
    }

    public fun momentumDescent(
        f: (DoubleArray) -> Double,
        start: DoubleArray,
        learningRate: Double = 0.01,
        momentum: Double = 0.9,
        tolerance: Double = 1e-10,
        maxIterations: Int = 100000,
    ): OptimizeResult {
        var x = start.copyOf()
        val velocity = DoubleArray(x.size)
        var iterations = 0
        var converged = false
        while (iterations < maxIterations) {
            val gradient = FiniteDifferences.gradient(f, x)
            if (norm(gradient) < tolerance) {
                converged = true
                break
            }
            for (i in x.indices) {
                velocity[i] = momentum * velocity[i] - learningRate * gradient[i]
                x[i] += velocity[i]
            }
            iterations++
        }
        return OptimizeResult(x, f(x), iterations, converged)
    }

    public fun adam(
        f: (DoubleArray) -> Double,
        start: DoubleArray,
        learningRate: Double = 0.1,
        beta1: Double = 0.9,
        beta2: Double = 0.999,
        epsilon: Double = 1e-8,
        tolerance: Double = 1e-10,
        maxIterations: Int = 100000,
    ): OptimizeResult {
        var x = start.copyOf()
        val m = DoubleArray(x.size)
        val v = DoubleArray(x.size)
        var iterations = 0
        var converged = false
        while (iterations < maxIterations) {
            val gradient = FiniteDifferences.gradient(f, x)
            if (norm(gradient) < tolerance) {
                converged = true
                break
            }
            iterations++
            val biasCorrection1 = 1.0 - beta1.pow(iterations)
            val biasCorrection2 = 1.0 - beta2.pow(iterations)
            for (i in x.indices) {
                m[i] = beta1 * m[i] + (1.0 - beta1) * gradient[i]
                v[i] = beta2 * v[i] + (1.0 - beta2) * gradient[i] * gradient[i]
                val mHat = m[i] / biasCorrection1
                val vHat = v[i] / biasCorrection2
                x[i] -= learningRate * mHat / (sqrt(vHat) + epsilon)
            }
        }
        return OptimizeResult(x, f(x), iterations, converged)
    }

    /** Nelder-Mead simplex minimization (derivative-free). */
    public fun nelderMead(
        f: (DoubleArray) -> Double,
        start: DoubleArray,
        initialStep: Double = 0.5,
        tolerance: Double = 1e-12,
        maxIterations: Int = 10000,
    ): OptimizeResult {
        val n = start.size
        val simplex =
            MutableList(n + 1) { index ->
                val point = start.copyOf()
                if (index > 0) point[index - 1] += initialStep
                point
            }
        val values = DoubleArray(n + 1) { f(simplex[it]) }
        var iterations = 0
        var converged = false
        while (iterations < maxIterations) {
            val order = (0..n).sortedBy { values[it] }
            val sortedSimplex = order.map { simplex[it] }
            val sortedValues = DoubleArray(n + 1) { values[order[it]] }
            for (i in 0..n) {
                simplex[i] = sortedSimplex[i]
                values[i] = sortedValues[i]
            }
            var spread = 0.0
            for (i in 1..n) spread = maxOf(spread, abs(values[i] - values[0]))
            if (spread < tolerance) {
                converged = true
                break
            }
            val centroid = DoubleArray(n)
            for (i in 0 until n) {
                for (j in 0 until n) centroid[j] += simplex[i][j] / n
            }
            val worst = simplex[n]
            val reflected = DoubleArray(n) { centroid[it] + (centroid[it] - worst[it]) }
            val reflectedValue = f(reflected)
            when {
                reflectedValue < values[0] -> {
                    val expanded = DoubleArray(n) { centroid[it] + 2.0 * (centroid[it] - worst[it]) }
                    val expandedValue = f(expanded)
                    if (expandedValue < reflectedValue) {
                        simplex[n] = expanded
                        values[n] = expandedValue
                    } else {
                        simplex[n] = reflected
                        values[n] = reflectedValue
                    }
                }
                reflectedValue < values[n - 1] -> {
                    simplex[n] = reflected
                    values[n] = reflectedValue
                }
                else -> {
                    val contracted =
                        if (reflectedValue < values[n]) {
                            DoubleArray(n) { centroid[it] + 0.5 * (reflected[it] - centroid[it]) }
                        } else {
                            DoubleArray(n) { centroid[it] - 0.5 * (centroid[it] - worst[it]) }
                        }
                    val contractedValue = f(contracted)
                    if (contractedValue < minOf(reflectedValue, values[n])) {
                        simplex[n] = contracted
                        values[n] = contractedValue
                    } else {
                        for (i in 1..n) {
                            simplex[i] = DoubleArray(n) { simplex[0][it] + 0.5 * (simplex[i][it] - simplex[0][it]) }
                            values[i] = f(simplex[i])
                        }
                    }
                }
            }
            iterations++
        }
        var bestIndex = 0
        for (i in 1..n) if (values[i] < values[bestIndex]) bestIndex = i
        return OptimizeResult(simplex[bestIndex], values[bestIndex], iterations, converged)
    }

    public fun coordinateDescent(
        f: (DoubleArray) -> Double,
        start: DoubleArray,
        tolerance: Double = 1e-12,
        maxSweeps: Int = 1000,
    ): OptimizeResult {
        val x = start.copyOf()
        var sweeps = 0
        var converged = false
        while (sweeps < maxSweeps) {
            var maxChange = 0.0
            for (i in x.indices) {
                val before = x[i]
                val result =
                    goldenSection(
                        { coordinate ->
                            val trial = x.copyOf()
                            trial[i] = coordinate
                            f(trial)
                        },
                        before - 1.0,
                        before + 1.0,
                        tolerance * 0.1,
                    )
                x[i] = result.first
                maxChange = maxOf(maxChange, abs(x[i] - before))
            }
            sweeps++
            if (maxChange < tolerance) {
                converged = true
                break
            }
        }
        return OptimizeResult(x, f(x), sweeps, converged)
    }

    /** Nonlinear conjugate gradient (Polak-Ribiere) with line search. */
    public fun conjugateGradient(
        f: (DoubleArray) -> Double,
        start: DoubleArray,
        tolerance: Double = 1e-10,
        maxIterations: Int = 10000,
    ): OptimizeResult {
        var x = start.copyOf()
        var gradient = FiniteDifferences.gradient(f, x)
        var direction = DoubleArray(x.size) { -gradient[it] }
        var iterations = 0
        var converged = false
        while (iterations < maxIterations) {
            if (norm(gradient) < tolerance) {
                converged = true
                break
            }
            val step = lineSearch(f, x, direction, gradient)
            x = DoubleArray(x.size) { x[it] + step * direction[it] }
            val newGradient = FiniteDifferences.gradient(f, x)
            var numerator = 0.0
            var denominator = 0.0
            for (i in x.indices) {
                numerator += newGradient[i] * (newGradient[i] - gradient[i])
                denominator += gradient[i] * gradient[i]
            }
            val beta = if (denominator == 0.0) 0.0 else maxOf(0.0, numerator / denominator)
            direction = DoubleArray(x.size) { -newGradient[it] + beta * direction[it] }
            gradient = newGradient
            iterations++
        }
        return OptimizeResult(x, f(x), iterations, converged)
    }

    /** Simulated annealing with a seeded RNG: reproducible global search. */
    public fun simulatedAnnealing(
        f: (DoubleArray) -> Double,
        start: DoubleArray,
        seed: Long = 42L,
        initialTemperature: Double = 1.0,
        coolingRate: Double = 0.999,
        stepScale: Double = 0.5,
        iterations: Int = 20000,
    ): OptimizeResult {
        val rng = Xoshiro256(seed)
        var current = start.copyOf()
        var currentValue = f(current)
        var best = current.copyOf()
        var bestValue = currentValue
        var temperature = initialTemperature
        for (iteration in 0 until iterations) {
            val candidate =
                DoubleArray(current.size) {
                    current[it] + rng.nextGaussian() * stepScale * temperature
                }
            val candidateValue = f(candidate)
            val delta = candidateValue - currentValue
            if (delta < 0.0 || rng.nextDouble() < exp(-delta / maxOf(temperature, 1e-12))) {
                current = candidate
                currentValue = candidateValue
                if (candidateValue < bestValue) {
                    best = candidate.copyOf()
                    bestValue = candidateValue
                }
            }
            temperature *= coolingRate
        }
        return OptimizeResult(best, bestValue, iterations, false)
    }

    /** Golden-section search on [a, b]; returns (xMin, fMin). */
    public fun goldenSection(
        f: (Double) -> Double,
        a: Double,
        b: Double,
        tolerance: Double = 1e-12,
    ): Pair<Double, Double> {
        require(b > a) { "goldenSection needs b > a" }
        val invPhi = (sqrt(5.0) - 1.0) / 2.0
        var low = a
        var high = b
        var c = high - invPhi * (high - low)
        var d = low + invPhi * (high - low)
        var fc = f(c)
        var fd = f(d)
        while (high - low > tolerance) {
            if (fc < fd) {
                high = d
                d = c
                fd = fc
                c = high - invPhi * (high - low)
                fc = f(c)
            } else {
                low = c
                c = d
                fc = fd
                d = low + invPhi * (high - low)
                fd = f(d)
            }
        }
        val x = (low + high) / 2.0
        return x to f(x)
    }

    /** Brent's method for 1D minimization on [a, b]. */
    public fun brent(
        f: (Double) -> Double,
        a: Double,
        b: Double,
        tolerance: Double = 1e-12,
        maxIterations: Int = 200,
    ): Pair<Double, Double> {
        require(b > a) { "brent needs b > a" }
        val golden = (3.0 - sqrt(5.0)) / 2.0
        var low = a
        var high = b
        var x = low + golden * (high - low)
        var w = x
        var v = x
        var fx = f(x)
        var fw = fx
        var fv = fx
        var step = 0.0
        var previousStep = 0.0
        for (iteration in 0 until maxIterations) {
            val midpoint = (low + high) / 2.0
            val tol1 = tolerance * abs(x) + 1e-15
            val tol2 = 2.0 * tol1
            if (abs(x - midpoint) <= tol2 - (high - low) / 2.0) break
            var useParabolic = false
            if (abs(previousStep) > tol1) {
                val r = (x - w) * (fx - fv)
                var q = (x - v) * (fx - fw)
                var p = (x - v) * q - (x - w) * r
                q = 2.0 * (q - r)
                if (q > 0.0) p = -p
                q = abs(q)
                val previousStepAbs = abs(previousStep)
                previousStep = step
                if (abs(p) < abs(0.5 * q * previousStepAbs) &&
                    p > q * (low - x) &&
                    p < q * (high - x)
                ) {
                    step = p / q
                    val candidate = x + step
                    if (candidate - low < tol2 || high - candidate < tol2) {
                        step = if (x < midpoint) tol1 else -tol1
                    }
                    useParabolic = true
                }
            }
            if (!useParabolic) {
                previousStep = if (x < midpoint) high - x else low - x
                step = golden * previousStep
            }
            val candidate = if (abs(step) >= tol1) x + step else x + if (step > 0.0) tol1 else -tol1
            val candidateValue = f(candidate)
            if (candidateValue <= fx) {
                if (candidate >= x) low = x else high = x
                v = w
                fv = fw
                w = x
                fw = fx
                x = candidate
                fx = candidateValue
            } else {
                if (candidate < x) low = candidate else high = candidate
                if (candidateValue <= fw || w == x) {
                    v = w
                    fv = fw
                    w = candidate
                    fw = candidateValue
                } else if (candidateValue <= fv || v == x || v == w) {
                    v = candidate
                    fv = candidateValue
                }
            }
        }
        return x to fx
    }
}

/** Scalar root finding: bisection, Newton, secant, Brent, fixed point. */
public object RootFinding {
    public fun bisection(
        f: (Double) -> Double,
        a: Double,
        b: Double,
        tolerance: Double = 1e-13,
        maxIterations: Int = 200,
    ): Double {
        var low = a
        var high = b
        var fLow = f(low)
        val fHigh = f(high)
        require(fLow * fHigh <= 0.0) { "bisection needs a sign change on [a, b]" }
        for (iteration in 0 until maxIterations) {
            val mid = (low + high) / 2.0
            val fMid = f(mid)
            if (abs(fMid) < tolerance || (high - low) / 2.0 < tolerance) return mid
            if (fLow * fMid < 0.0) {
                high = mid
            } else {
                low = mid
                fLow = fMid
            }
        }
        return (low + high) / 2.0
    }

    public fun newton(
        f: (Double) -> Double,
        derivative: (Double) -> Double,
        start: Double,
        tolerance: Double = 1e-13,
        maxIterations: Int = 100,
    ): Double {
        var x = start
        for (iteration in 0 until maxIterations) {
            val fx = f(x)
            if (abs(fx) < tolerance) return x
            val dfx = derivative(x)
            require(abs(dfx) > 1e-300) { "newton hit a zero derivative" }
            x -= fx / dfx
        }
        return x
    }

    public fun newtonNumeric(
        f: (Double) -> Double,
        start: Double,
        tolerance: Double = 1e-13,
        maxIterations: Int = 100,
    ): Double = newton(f, { x -> (f(x + 1e-7) - f(x - 1e-7)) / 2e-7 }, start, tolerance, maxIterations)

    public fun secant(
        f: (Double) -> Double,
        x0: Double,
        x1: Double,
        tolerance: Double = 1e-13,
        maxIterations: Int = 100,
    ): Double {
        var previous = x0
        var current = x1
        var fPrevious = f(previous)
        var fCurrent = f(current)
        for (iteration in 0 until maxIterations) {
            if (abs(fCurrent) < tolerance) return current
            val denom = fCurrent - fPrevious
            require(abs(denom) > 1e-300) { "secant hit a zero denominator" }
            val next = current - fCurrent * (current - previous) / denom
            previous = current
            fPrevious = fCurrent
            current = next
            fCurrent = f(current)
        }
        return current
    }

    /** Brent's root finder: superlinear, guaranteed bracket retention. */
    public fun brent(
        f: (Double) -> Double,
        a: Double,
        b: Double,
        tolerance: Double = 1e-13,
        maxIterations: Int = 200,
    ): Double {
        var low = a
        var high = b
        var fLow = f(low)
        var fHigh = f(high)
        require(fLow * fHigh <= 0.0) { "brent needs a sign change on [a, b]" }
        if (abs(fLow) < abs(fHigh)) {
            val tmpX = low
            low = high
            high = tmpX
            val tmpF = fLow
            fLow = fHigh
            fHigh = tmpF
        }
        var previous = low
        var fPrevious = fLow
        var mflag = true
        var s = high
        var fS = fHigh
        for (iteration in 0 until maxIterations) {
            if (abs(fHigh) < tolerance || abs(high - low) < tolerance) return high
            s =
                if (fLow != fPrevious && fHigh != fPrevious) {
                    low * fHigh * fPrevious / ((fLow - fHigh) * (fLow - fPrevious)) +
                        high * fLow * fPrevious / ((fHigh - fLow) * (fHigh - fPrevious)) +
                        previous * fLow * fHigh / ((fPrevious - fLow) * (fPrevious - fHigh))
                } else {
                    high - fHigh * (high - low) / (fHigh - fLow)
                }
            val bound = (3.0 * low + high) / 4.0
            val condition1 = !((s > minOf(bound, high) && s < maxOf(bound, high)))
            val condition2 = mflag && abs(s - high) >= abs(high - previous) / 2.0
            val condition3 = !mflag && abs(s - high) >= abs(previous - low) / 2.0
            val condition4 = mflag && abs(high - previous) < tolerance
            val condition5 = !mflag && abs(previous - low) < tolerance
            if (condition1 || condition2 || condition3 || condition4 || condition5) {
                s = (low + high) / 2.0
                mflag = true
            } else {
                mflag = false
            }
            fS = f(s)
            previous = high
            fPrevious = fHigh
            if (fLow * fS < 0.0) {
                high = s
                fHigh = fS
            } else {
                low = s
                fLow = fS
            }
            if (abs(fLow) < abs(fHigh)) {
                val tmpX = low
                low = high
                high = tmpX
                val tmpF = fLow
                fLow = fHigh
                fHigh = tmpF
            }
        }
        return high
    }

    public fun fixedPoint(
        g: (Double) -> Double,
        start: Double,
        tolerance: Double = 1e-13,
        maxIterations: Int = 10000,
    ): Double {
        var x = start
        for (iteration in 0 until maxIterations) {
            val next = g(x)
            if (abs(next - x) < tolerance) return next
            x = next
        }
        return x
    }

    /** Newton for systems F(x) = 0 using the numerical Jacobian. */
    public fun newtonSystem(
        f: (DoubleArray) -> DoubleArray,
        start: DoubleArray,
        tolerance: Double = 1e-12,
        maxIterations: Int = 50,
    ): DoubleArray {
        var x = start.copyOf()
        for (iteration in 0 until maxIterations) {
            val fx = f(x)
            var norm = 0.0
            for (value in fx) norm += value * value
            if (sqrt(norm) < tolerance) return x
            val jacobian = FiniteDifferences.jacobian(f, x)
            val step = jacobian.solve(VectorN.fromArray(fx))
            x = DoubleArray(x.size) { x[it] - step[it] }
        }
        return x
    }
}
