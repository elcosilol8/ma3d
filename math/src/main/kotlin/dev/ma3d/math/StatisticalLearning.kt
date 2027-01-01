package dev.ma3d.math

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Deterministic statistical learning for gameplay AI, procedural generation
 * and tooling: clustering, mixture models, hidden Markov models, Markov
 * chains and spectral transforms.
 *
 * Every randomised step takes an explicit seed and runs on a local SplitMix64
 * stream, so a model trained in the editor reproduces bit-for-bit in a
 * headless build and inside a replay. No ambient randomness, no telemetry.
 */
public object StatisticalLearning {
    private class SeededRandom(
        seed: Long,
    ) {
        private var state: Long = seed

        fun nextLong(): Long {
            state += -7046029254386353131L
            var z = state
            z = (z xor (z ushr 30)) * -4658895280553007687L
            z = (z xor (z ushr 27)) * -7723592293110705685L
            return z xor (z ushr 31)
        }

        fun nextDouble(): Double = (nextLong() ushr 11).toDouble() / (1L shl 53).toDouble()

        fun nextInt(bound: Int): Int = (nextDouble() * bound).toInt().coerceIn(0, bound - 1)
    }

    private fun squaredDistance(
        a: DoubleArray,
        b: DoubleArray,
    ): Double {
        var sum = 0.0
        for (i in a.indices) {
            val diff = a[i] - b[i]
            sum += diff * diff
        }
        return sum
    }

    /** Outcome of a clustering run. */
    public data class Clustering(
        public val assignments: IntArray,
        public val centroids: Array<DoubleArray>,
        public val inertia: Double,
        public val iterations: Int,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Clustering) return false
            return assignments.contentEquals(other.assignments) &&
                centroids.size == other.centroids.size &&
                centroids.indices.all { centroids[it].contentEquals(other.centroids[it]) } &&
                inertia == other.inertia &&
                iterations == other.iterations
        }

        override fun hashCode(): Int {
            var result = assignments.contentHashCode()
            for (centroid in centroids) result = 31 * result + centroid.contentHashCode()
            result = 31 * result + inertia.hashCode()
            result = 31 * result + iterations
            return result
        }
    }

    /**
     * K-means with k-means++ seeding. Empty clusters are reseeded at the point
     * farthest from its centroid, so the result always has [k] live clusters
     * when the data has at least [k] distinct points.
     */
    public fun kMeans(
        points: Array<DoubleArray>,
        k: Int,
        seed: Long = 42L,
        maxIterations: Int = 300,
    ): Clustering {
        require(points.isNotEmpty()) { "points must not be empty" }
        require(k in 1..points.size) { "k out of range" }
        val dimension = points[0].size
        require(points.all { it.size == dimension }) { "points must share a dimension" }
        val random = SeededRandom(seed)
        val centroids = Array(k) { DoubleArray(dimension) }
        points[random.nextInt(points.size)].copyInto(centroids[0])
        val nearest = DoubleArray(points.size) { squaredDistance(points[it], centroids[0]) }
        for (cluster in 1 until k) {
            var total = 0.0
            for (value in nearest) total += value
            var chosen = points.size - 1
            if (total > 0.0) {
                var threshold = random.nextDouble() * total
                for (i in points.indices) {
                    threshold -= nearest[i]
                    if (threshold <= 0.0) {
                        chosen = i
                        break
                    }
                }
            } else {
                chosen = random.nextInt(points.size)
            }
            points[chosen].copyInto(centroids[cluster])
            for (i in points.indices) {
                nearest[i] = min(nearest[i], squaredDistance(points[i], centroids[cluster]))
            }
        }
        val assignments = IntArray(points.size)
        var iterations = 0
        while (iterations < maxIterations) {
            iterations++
            var changed = false
            for (i in points.indices) {
                var best = 0
                var bestDistance = Double.POSITIVE_INFINITY
                for (cluster in 0 until k) {
                    val distance = squaredDistance(points[i], centroids[cluster])
                    if (distance < bestDistance) {
                        bestDistance = distance
                        best = cluster
                    }
                }
                if (assignments[i] != best) {
                    assignments[i] = best
                    changed = true
                }
            }
            val sums = Array(k) { DoubleArray(dimension) }
            val counts = IntArray(k)
            for (i in points.indices) {
                counts[assignments[i]]++
                for (d in 0 until dimension) sums[assignments[i]][d] += points[i][d]
            }
            for (cluster in 0 until k) {
                if (counts[cluster] > 0) {
                    for (d in 0 until dimension) centroids[cluster][d] = sums[cluster][d] / counts[cluster]
                } else {
                    var farthest = 0
                    var farthestDistance = -1.0
                    for (i in points.indices) {
                        val distance = squaredDistance(points[i], centroids[assignments[i]])
                        if (distance > farthestDistance) {
                            farthestDistance = distance
                            farthest = i
                        }
                    }
                    points[farthest].copyInto(centroids[cluster])
                    changed = true
                }
            }
            if (!changed) break
        }
        var inertia = 0.0
        for (i in points.indices) inertia += squaredDistance(points[i], centroids[assignments[i]])
        return Clustering(assignments, centroids, inertia, iterations)
    }

    /**
     * DBSCAN density clustering. Noise points get assignment -1; cluster ids
     * follow discovery order. Neighbourhood queries are O(n^2), which suits
     * editor-scale point sets (spawn points, foliage instances).
     */
    public fun dbscan(
        points: Array<DoubleArray>,
        epsilon: Double,
        minPoints: Int,
    ): IntArray {
        require(epsilon > 0.0) { "epsilon must be positive" }
        require(minPoints >= 1) { "minPoints must be positive" }
        val labels = IntArray(points.size) { -2 }
        val epsilonSquared = epsilon * epsilon

        fun neighbours(index: Int): List<Int> {
            val result = ArrayList<Int>()
            for (i in points.indices) {
                if (squaredDistance(points[index], points[i]) <= epsilonSquared) result.add(i)
            }
            return result
        }
        var cluster = 0
        for (index in points.indices) {
            if (labels[index] != -2) continue
            val seeds = neighbours(index)
            if (seeds.size < minPoints) {
                labels[index] = -1
                continue
            }
            labels[index] = cluster
            val queue = ArrayDeque<Int>()
            queue.addAll(seeds)
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                if (labels[current] == -1) labels[current] = cluster
                if (labels[current] != -2) continue
                labels[current] = cluster
                val currentNeighbours = neighbours(current)
                if (currentNeighbours.size >= minPoints) queue.addAll(currentNeighbours)
            }
            cluster++
        }
        return labels
    }

    /** Diagonal-covariance Gaussian mixture fitted by expectation-maximisation. */
    public data class GaussianMixture(
        public val weights: DoubleArray,
        public val means: Array<DoubleArray>,
        public val variances: Array<DoubleArray>,
        public val logLikelihood: Double,
        public val iterations: Int,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is GaussianMixture) return false
            return weights.contentEquals(other.weights) &&
                means.size == other.means.size &&
                means.indices.all { means[it].contentEquals(other.means[it]) } &&
                variances.size == other.variances.size &&
                variances.indices.all { variances[it].contentEquals(other.variances[it]) } &&
                logLikelihood == other.logLikelihood &&
                iterations == other.iterations
        }

        override fun hashCode(): Int {
            var result = weights.contentHashCode()
            for (mean in means) result = 31 * result + mean.contentHashCode()
            for (variance in variances) result = 31 * result + variance.contentHashCode()
            result = 31 * result + logLikelihood.hashCode()
            result = 31 * result + iterations
            return result
        }

        /** Posterior responsibility of each component for [point]. */
        public fun responsibilities(point: DoubleArray): DoubleArray {
            val logDensities =
                DoubleArray(weights.size) { component ->
                    var value = ln(max(weights[component], 1e-300))
                    for (d in point.indices) {
                        val variance = max(variances[component][d], 1e-12)
                        val diff = point[d] - means[component][d]
                        value += -0.5 * (ln(2.0 * PI * variance) + diff * diff / variance)
                    }
                    value
                }
            val peak = logDensities.max()
            var sum = 0.0
            val out = DoubleArray(weights.size)
            for (i in out.indices) {
                out[i] = exp(logDensities[i] - peak)
                sum += out[i]
            }
            for (i in out.indices) out[i] /= sum
            return out
        }
    }

    /** Fits a [components]-component Gaussian mixture, initialised from k-means. */
    public fun fitGaussianMixture(
        points: Array<DoubleArray>,
        components: Int,
        seed: Long = 7L,
        maxIterations: Int = 200,
        tolerance: Double = 1e-9,
    ): GaussianMixture {
        val initial = kMeans(points, components, seed)
        val dimension = points[0].size
        val weights = DoubleArray(components) { 1.0 / components }
        val means = Array(components) { initial.centroids[it].copyOf() }
        val variances = Array(components) { DoubleArray(dimension) { 1.0 } }
        for (component in 0 until components) {
            val members = points.indices.filter { initial.assignments[it] == component }
            weights[component] = max(members.size.toDouble() / points.size, 1e-6)
            for (d in 0 until dimension) {
                var variance = 0.0
                for (member in members) {
                    val diff = points[member][d] - means[component][d]
                    variance += diff * diff
                }
                variances[component][d] = max(if (members.isEmpty()) 1.0 else variance / members.size, 1e-6)
            }
        }
        var previousLogLikelihood = Double.NEGATIVE_INFINITY
        var logLikelihood = previousLogLikelihood
        var iterations = 0
        while (iterations < maxIterations) {
            iterations++
            val model = GaussianMixture(weights, means, variances, 0.0, iterations)
            val responsibilities = Array(points.size) { model.responsibilities(points[it]) }
            logLikelihood = 0.0
            for (i in points.indices) {
                var density = 0.0
                for (component in 0 until components) {
                    var logDensity = ln(max(weights[component], 1e-300))
                    for (d in 0 until dimension) {
                        val variance = max(variances[component][d], 1e-12)
                        val diff = points[i][d] - means[component][d]
                        logDensity += -0.5 * (ln(2.0 * PI * variance) + diff * diff / variance)
                    }
                    density += exp(logDensity)
                }
                logLikelihood += ln(max(density, 1e-300))
            }
            for (component in 0 until components) {
                var responsibilitySum = 0.0
                for (i in points.indices) responsibilitySum += responsibilities[i][component]
                responsibilitySum = max(responsibilitySum, 1e-12)
                weights[component] = responsibilitySum / points.size
                for (d in 0 until dimension) {
                    var mean = 0.0
                    for (i in points.indices) mean += responsibilities[i][component] * points[i][d]
                    means[component][d] = mean / responsibilitySum
                }
                for (d in 0 until dimension) {
                    var variance = 0.0
                    for (i in points.indices) {
                        val diff = points[i][d] - means[component][d]
                        variance += responsibilities[i][component] * diff * diff
                    }
                    variances[component][d] = max(variance / responsibilitySum, 1e-6)
                }
            }
            if (abs(logLikelihood - previousLogLikelihood) < tolerance) break
            previousLogLikelihood = logLikelihood
        }
        return GaussianMixture(weights, means, variances, logLikelihood, iterations)
    }

    /**
     * Discrete hidden Markov model with scaled forward-backward inference,
     * Viterbi decoding and Baum-Welch training. Rows of [transition] and
     * [emission] must be probability distributions.
     */
    public class HiddenMarkovModel(
        public val initial: DoubleArray,
        public val transition: Array<DoubleArray>,
        public val emission: Array<DoubleArray>,
    ) {
        public val stateCount: Int get() = initial.size
        public val symbolCount: Int get() = emission[0].size

        init {
            require(initial.isNotEmpty()) { "at least one state required" }
            require(transition.size == stateCount && transition.all { it.size == stateCount }) { "transition shape mismatch" }
            require(emission.size == stateCount && emission.all { it.isNotEmpty() }) { "emission shape mismatch" }
            require(emission.all { it.size == symbolCount }) { "emission rows must share a length" }
        }

        /** Log probability of an observation sequence (scaled forward pass). */
        public fun logLikelihood(observations: IntArray): Double {
            val (alpha, scales) = forward(observations)
            var log = 0.0
            for (scale in scales) log += ln(max(scale, 1e-300))
            val tail = alpha[observations.size - 1].sum()
            return log + ln(max(tail, 1e-300))
        }

        /** Most likely state sequence for [observations] (Viterbi). */
        public fun viterbi(observations: IntArray): IntArray {
            require(observations.isNotEmpty()) { "observations must not be empty" }
            val length = observations.size
            val delta = Array(length) { DoubleArray(stateCount) }
            val psi = Array(length) { IntArray(stateCount) }
            for (state in 0 until stateCount) {
                delta[0][state] = ln(max(initial[state], 1e-300)) + ln(max(emission[state][observations[0]], 1e-300))
            }
            for (t in 1 until length) {
                for (state in 0 until stateCount) {
                    var best = Double.NEGATIVE_INFINITY
                    var bestPrevious = 0
                    for (previous in 0 until stateCount) {
                        val candidate = delta[t - 1][previous] + ln(max(transition[previous][state], 1e-300))
                        if (candidate > best) {
                            best = candidate
                            bestPrevious = previous
                        }
                    }
                    delta[t][state] = best + ln(max(emission[state][observations[t]], 1e-300))
                    psi[t][state] = bestPrevious
                }
            }
            val path = IntArray(length)
            var bestFinal = 0
            for (state in 1 until stateCount) {
                if (delta[length - 1][state] > delta[length - 1][bestFinal]) bestFinal = state
            }
            path[length - 1] = bestFinal
            for (t in length - 1 downTo 1) path[t - 1] = psi[t][path[t]]
            return path
        }

        /** Posterior state probabilities per time step (forward-backward). */
        public fun posterior(observations: IntArray): Array<DoubleArray> {
            val (alpha, scales) = forward(observations)
            val beta = backward(observations, scales)
            return Array(observations.size) { t ->
                val row = DoubleArray(stateCount) { alpha[t][it] * beta[t][it] }
                val sum = row.sum()
                if (sum > 0.0) for (i in row.indices) row[i] /= sum
                row
            }
        }

        /** One Baum-Welch re-estimation over several sequences; returns a new model. */
        public fun trainBaumWelch(
            sequences: List<IntArray>,
            iterations: Int,
        ): HiddenMarkovModel {
            require(sequences.isNotEmpty() && sequences.all { it.isNotEmpty() }) { "sequences must be non-empty" }
            var model = this
            repeat(iterations) {
                val newInitial = DoubleArray(stateCount)
                val transitionNumerator = Array(stateCount) { DoubleArray(stateCount) }
                val transitionDenominator = DoubleArray(stateCount)
                val emissionNumerator = Array(stateCount) { DoubleArray(symbolCount) }
                val emissionDenominator = DoubleArray(stateCount)
                for (observations in sequences) {
                    val (alpha, scales) = model.forward(observations)
                    val beta = model.backward(observations, scales)
                    val gamma =
                        Array(observations.size) { t ->
                            val row = DoubleArray(stateCount) { alpha[t][it] * beta[t][it] }
                            val sum = row.sum()
                            if (sum > 0.0) for (i in row.indices) row[i] /= sum
                            row
                        }
                    for (state in 0 until stateCount) newInitial[state] += gamma[0][state]
                    for (t in observations.indices) {
                        for (state in 0 until stateCount) {
                            emissionNumerator[state][observations[t]] += gamma[t][state]
                            emissionDenominator[state] += gamma[t][state]
                            if (t < observations.size - 1) transitionDenominator[state] += gamma[t][state]
                        }
                    }
                    for (t in 0 until observations.size - 1) {
                        var xiSum = 0.0
                        val xi =
                            Array(stateCount) { from ->
                                DoubleArray(stateCount) { to ->
                                    val value =
                                        alpha[t][from] * model.transition[from][to] *
                                            model.emission[to][observations[t + 1]] * beta[t + 1][to]
                                    xiSum += value
                                    value
                                }
                            }
                        if (xiSum > 0.0) {
                            for (from in 0 until stateCount) {
                                for (to in 0 until stateCount) {
                                    transitionNumerator[from][to] += xi[from][to] / xiSum
                                }
                            }
                        }
                    }
                }
                val initialSum = newInitial.sum()
                for (state in 0 until stateCount) {
                    newInitial[state] = if (initialSum > 0.0) newInitial[state] / initialSum else 1.0 / stateCount
                }
                val newTransition =
                    Array(stateCount) { from ->
                        DoubleArray(stateCount) { to ->
                            if (transitionDenominator[from] > 0.0) {
                                transitionNumerator[from][to] / transitionDenominator[from]
                            } else {
                                model.transition[from][to]
                            }
                        }
                    }
                val newEmission =
                    Array(stateCount) { state ->
                        DoubleArray(symbolCount) { symbol ->
                            if (emissionDenominator[state] > 0.0) {
                                emissionNumerator[state][symbol] / emissionDenominator[state]
                            } else {
                                model.emission[state][symbol]
                            }
                        }
                    }
                model = HiddenMarkovModel(newInitial, newTransition, newEmission)
            }
            return model
        }

        private fun forward(observations: IntArray): Pair<Array<DoubleArray>, DoubleArray> {
            require(observations.isNotEmpty()) { "observations must not be empty" }
            val alpha = Array(observations.size) { DoubleArray(stateCount) }
            val scales = DoubleArray(observations.size)
            for (state in 0 until stateCount) {
                alpha[0][state] = initial[state] * emission[state][observations[0]]
            }
            scales[0] = alpha[0].sum()
            if (scales[0] > 0.0) for (state in 0 until stateCount) alpha[0][state] /= scales[0]
            for (t in 1 until observations.size) {
                for (state in 0 until stateCount) {
                    var sum = 0.0
                    for (previous in 0 until stateCount) {
                        sum += alpha[t - 1][previous] * transition[previous][state]
                    }
                    alpha[t][state] = sum * emission[state][observations[t]]
                }
                scales[t] = alpha[t].sum()
                if (scales[t] > 0.0) for (state in 0 until stateCount) alpha[t][state] /= scales[t]
            }
            return alpha to scales
        }

        private fun backward(
            observations: IntArray,
            scales: DoubleArray,
        ): Array<DoubleArray> {
            val beta = Array(observations.size) { DoubleArray(stateCount) { 1.0 } }
            for (t in observations.size - 2 downTo 0) {
                for (state in 0 until stateCount) {
                    var sum = 0.0
                    for (next in 0 until stateCount) {
                        sum += transition[state][next] * emission[next][observations[t + 1]] * beta[t + 1][next]
                    }
                    beta[t][state] = if (scales[t + 1] > 0.0) sum / scales[t + 1] else sum
                }
            }
            return beta
        }
    }

    /** Stationary distribution of a Markov chain by power iteration. */
    public fun markovStationaryDistribution(
        transition: Array<DoubleArray>,
        tolerance: Double = 1e-14,
        maxIterations: Int = 100_000,
    ): DoubleArray {
        val n = transition.size
        require(n >= 1 && transition.all { it.size == n }) { "transition must be square" }
        var distribution = DoubleArray(n) { 1.0 / n }
        repeat(maxIterations) {
            val next = DoubleArray(n)
            for (from in 0 until n) {
                for (to in 0 until n) next[to] += distribution[from] * transition[from][to]
            }
            var change = 0.0
            for (i in 0 until n) change = max(change, abs(next[i] - distribution[i]))
            distribution = next
            if (change < tolerance) return distribution
        }
        return distribution
    }

    /**
     * Expected absorption times for a chain whose absorbing states are given;
     * solves (I - Q) t = 1 over the transient states by Gaussian elimination.
     * Absorbing states report 0.
     */
    public fun markovAbsorptionTimes(
        transition: Array<DoubleArray>,
        absorbing: Set<Int>,
    ): DoubleArray {
        val n = transition.size
        val transient = (0 until n).filter { it !in absorbing }
        val result = DoubleArray(n)
        if (transient.isEmpty()) return result
        val size = transient.size
        val matrix =
            Array(size) { row ->
                DoubleArray(size + 1) { column ->
                    when {
                        column == size -> 1.0
                        row == column -> 1.0 - transition[transient[row]][transient[column]]
                        else -> -transition[transient[row]][transient[column]]
                    }
                }
            }
        for (column in 0 until size) {
            var pivot = column
            for (row in column + 1 until size) {
                if (abs(matrix[row][column]) > abs(matrix[pivot][column])) pivot = row
            }
            require(abs(matrix[pivot][column]) > 1e-15) { "singular transient submatrix" }
            if (pivot != column) {
                val temp = matrix[column]
                matrix[column] = matrix[pivot]
                matrix[pivot] = temp
            }
            for (row in column + 1 until size) {
                val factor = matrix[row][column] / matrix[column][column]
                for (k in column until size + 1) matrix[row][k] -= factor * matrix[column][k]
            }
        }
        val solution = DoubleArray(size)
        for (row in size - 1 downTo 0) {
            var sum = matrix[row][size]
            for (column in row + 1 until size) sum -= matrix[row][column] * solution[column]
            solution[row] = sum / matrix[row][row]
        }
        for (i in transient.indices) result[transient[i]] = solution[i]
        return result
    }

    /**
     * Chebyshev polynomial approximation of a function on [[low], [high]] via
     * interpolation at Chebyshev nodes; evaluation uses Clenshaw's recurrence.
     * Near-minimax accuracy makes this ideal for baking easing and falloff
     * curves into cheap polynomials.
     */
    public class ChebyshevApproximation(
        private val coefficients: DoubleArray,
        public val low: Double,
        public val high: Double,
    ) {
        public val degree: Int get() = coefficients.size - 1

        public fun evaluate(x: Double): Double {
            val mapped = (2.0 * x - low - high) / (high - low)
            var bNext = 0.0
            var bNextNext = 0.0
            for (i in coefficients.size - 1 downTo 1) {
                val current = 2.0 * mapped * bNext - bNextNext + coefficients[i]
                bNextNext = bNext
                bNext = current
            }
            return mapped * bNext - bNextNext + coefficients[0]
        }

        public companion object {
            public fun fit(
                low: Double,
                high: Double,
                degree: Int,
                function: (Double) -> Double,
            ): ChebyshevApproximation {
                require(high > low) { "high must exceed low" }
                require(degree >= 1) { "degree must be positive" }
                val count = degree + 1
                val values = DoubleArray(count)
                for (i in 0 until count) {
                    val node = cos(PI * (i + 0.5) / count)
                    val x = 0.5 * (low + high) + 0.5 * (high - low) * node
                    values[i] = function(x)
                }
                val coefficients = DoubleArray(count)
                for (k in 0 until count) {
                    var sum = 0.0
                    for (i in 0 until count) {
                        sum += values[i] * cos(PI * k * (i + 0.5) / count)
                    }
                    coefficients[k] = 2.0 * sum / count
                }
                coefficients[0] /= 2.0
                return ChebyshevApproximation(coefficients, low, high)
            }
        }
    }

    /** Orthonormal DCT-II; the workhorse behind block audio/image coding. */
    public fun dctII(input: DoubleArray): DoubleArray {
        val n = input.size
        val out = DoubleArray(n)
        for (k in 0 until n) {
            var sum = 0.0
            for (i in 0 until n) {
                sum += input[i] * cos(PI * k * (2.0 * i + 1.0) / (2.0 * n))
            }
            val scale = if (k == 0) sqrt(1.0 / n) else sqrt(2.0 / n)
            out[k] = sum * scale
        }
        return out
    }

    /** Inverse of [dctII] (orthonormal DCT-III). */
    public fun dctIII(input: DoubleArray): DoubleArray {
        val n = input.size
        val out = DoubleArray(n)
        for (i in 0 until n) {
            var sum = input[0] * sqrt(1.0 / n)
            for (k in 1 until n) {
                sum += input[k] * sqrt(2.0 / n) * cos(PI * k * (2.0 * i + 1.0) / (2.0 * n))
            }
            out[i] = sum
        }
        return out
    }

    /**
     * In-place orthonormal Haar wavelet transform; [input] length must be a
     * power of two. Coefficients are ordered coarse-to-fine.
     */
    public fun haarWavelet(input: DoubleArray): DoubleArray {
        val n = input.size
        require(n >= 1 && (n and (n - 1)) == 0) { "length must be a power of two" }
        val data = input.copyOf()
        var length = n
        val temp = DoubleArray(n)
        while (length > 1) {
            val half = length / 2
            for (i in 0 until half) {
                val a = data[2 * i]
                val b = data[2 * i + 1]
                temp[i] = (a + b) / sqrt(2.0)
                temp[half + i] = (a - b) / sqrt(2.0)
            }
            temp.copyInto(data, 0, 0, length)
            length = half
        }
        return data
    }

    /** Inverse of [haarWavelet]. */
    public fun inverseHaarWavelet(input: DoubleArray): DoubleArray {
        val n = input.size
        require(n >= 1 && (n and (n - 1)) == 0) { "length must be a power of two" }
        val data = input.copyOf()
        val temp = DoubleArray(n)
        var length = 2
        while (length <= n) {
            val half = length / 2
            for (i in 0 until half) {
                val average = data[i]
                val detail = data[half + i]
                temp[2 * i] = (average + detail) / sqrt(2.0)
                temp[2 * i + 1] = (average - detail) / sqrt(2.0)
            }
            temp.copyInto(data, 0, 0, length)
            length *= 2
        }
        return data
    }

    /**
     * Theil–Sen robust line fit: median of pairwise slopes, then median
     * intercept. Breakdown point near 29%, far beyond least squares, which
     * suits noisy telemetry-free gameplay measurements.
     */
    public fun theilSenLine(
        x: DoubleArray,
        y: DoubleArray,
    ): Pair<Double, Double> {
        require(x.size == y.size && x.size >= 2) { "need at least two paired samples" }
        val slopes = ArrayList<Double>()
        for (i in x.indices) {
            for (j in i + 1 until x.size) {
                if (x[j] != x[i]) slopes.add((y[j] - y[i]) / (x[j] - x[i]))
            }
        }
        require(slopes.isNotEmpty()) { "all x values identical" }
        val slope = median(slopes)
        val intercepts = x.indices.map { y[it] - slope * x[it] }
        return slope to median(intercepts)
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2.0
    }
}
