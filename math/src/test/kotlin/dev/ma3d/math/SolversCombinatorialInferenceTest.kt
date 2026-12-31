package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.exp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class SolversAdvancedTest {
    @Test
    public fun linearProgramClassic() {
        // maximize 3x + 5y s.t. x <= 4, 2y <= 12, 3x + 2y <= 18 -> (2, 6), 36
        val result =
            LinearProgram.maximize(
                objective = doubleArrayOf(3.0, 5.0),
                constraints =
                    arrayOf(
                        doubleArrayOf(1.0, 0.0),
                        doubleArrayOf(0.0, 2.0),
                        doubleArrayOf(3.0, 2.0),
                    ),
                bounds = doubleArrayOf(4.0, 12.0, 18.0),
            )
        assertEquals(LpResult.Status.OPTIMAL, result.status)
        assertEquals(36.0, result.objective, 1e-9)
        assertEquals(2.0, result.solution[0], 1e-9)
        assertEquals(6.0, result.solution[1], 1e-9)
    }

    @Test
    public fun linearProgramNegativeBoundsAndInfeasible() {
        // maximize x + y s.t. -x - y <= -3 (x + y >= 3), x <= 2, y <= 2 -> 4
        val feasible =
            LinearProgram.maximize(
                objective = doubleArrayOf(1.0, 1.0),
                constraints =
                    arrayOf(
                        doubleArrayOf(-1.0, -1.0),
                        doubleArrayOf(1.0, 0.0),
                        doubleArrayOf(0.0, 1.0),
                    ),
                bounds = doubleArrayOf(-3.0, 2.0, 2.0),
            )
        assertEquals(LpResult.Status.OPTIMAL, feasible.status)
        assertEquals(4.0, feasible.objective, 1e-9)

        // x <= 1 and -x <= -2 (x >= 2): infeasible.
        val infeasible =
            LinearProgram.maximize(
                objective = doubleArrayOf(1.0),
                constraints = arrayOf(doubleArrayOf(1.0), doubleArrayOf(-1.0)),
                bounds = doubleArrayOf(1.0, -2.0),
            )
        assertEquals(LpResult.Status.INFEASIBLE, infeasible.status)

        // maximize x with no upper bound constraint: unbounded.
        val unbounded =
            LinearProgram.maximize(
                objective = doubleArrayOf(1.0),
                constraints = arrayOf(doubleArrayOf(-1.0)),
                bounds = doubleArrayOf(0.0),
            )
        assertEquals(LpResult.Status.UNBOUNDED, unbounded.status)
    }

    @Test
    public fun linearProgramMatchesBruteForceGrid() {
        // Random small LPs verified against fine grid search (objective within grid error).
        val rng = SplitMix64(2026L)
        repeat(20) {
            val objective = DoubleArray(2) { rng.nextDouble() * 4.0 }
            val constraints =
                Array(4) { DoubleArray(2) { rng.nextDouble() * 2.0 } }
            val bounds = DoubleArray(4) { 1.0 + rng.nextDouble() * 5.0 }
            val result = LinearProgram.maximize(objective, constraints, bounds)
            assertEquals(LpResult.Status.OPTIMAL, result.status)
            // Feasibility of the returned solution.
            for (i in constraints.indices) {
                val lhs = constraints[i][0] * result.solution[0] + constraints[i][1] * result.solution[1]
                assertTrue(lhs <= bounds[i] + 1e-7, "constraint $i violated: $lhs > ${bounds[i]}")
            }
            assertTrue(result.solution.all { it >= -1e-9 })
            // Grid oracle cannot beat the LP optimum.
            var gridBest = 0.0
            var gx = 0.0
            while (gx <= 6.0) {
                var gy = 0.0
                while (gy <= 6.0) {
                    val feasible =
                        constraints.indices.all { i ->
                            constraints[i][0] * gx + constraints[i][1] * gy <= bounds[i] + 1e-9
                        }
                    if (feasible) {
                        gridBest = maxOf(gridBest, objective[0] * gx + objective[1] * gy)
                    }
                    gy += 0.05
                }
                gx += 0.05
            }
            assertTrue(result.objective >= gridBest - 1e-9, "LP ${result.objective} < grid $gridBest")
        }
    }

    @Test
    public fun levenbergMarquardtFitsExponential() {
        // y = a * exp(b x) + c with a=2, b=-0.5, c=1, noiseless samples.
        val xs = DoubleArray(20) { it * 0.25 }
        val ys = DoubleArray(20) { 2.0 * exp(-0.5 * xs[it]) + 1.0 }
        val result =
            LevenbergMarquardt.fit(
                initial = doubleArrayOf(1.0, -0.1, 0.0),
                residuals = { params ->
                    DoubleArray(xs.size) { i ->
                        params[0] * exp(params[1] * xs[i]) + params[2] - ys[i]
                    }
                },
            )
        assertEquals(2.0, result.parameters[0], 1e-4)
        assertEquals(-0.5, result.parameters[1], 1e-4)
        assertEquals(1.0, result.parameters[2], 1e-4)
        assertTrue(result.residualNorm < 1e-6, "residual ${result.residualNorm}")
    }

    @Test
    public fun kalmanFilterSmoothsNoise() {
        val rng = SplitMix64(88L)
        val filter = KalmanFilter1d(processNoise = 0.001, measurementNoise = 1.0)
        var rawError = 0.0
        var filteredError = 0.0
        val truth = 10.0
        repeat(500) {
            val measurement = truth + (rng.nextDouble() - 0.5) * 4.0
            rawError += abs(measurement - truth)
            filteredError += abs(filter.predictAndUpdate(measurement) - truth)
        }
        assertTrue(filteredError < rawError * 0.5, "filtered $filteredError vs raw $rawError")
        assertEquals(truth, filter.estimate, 0.5)
    }

    @Test
    public fun kalmanTrackerFollowsMotion() {
        val tracker = KalmanTracker2d(processNoise = 1.0, measurementNoise = 0.01)
        val dt = 0.1
        var position = Vec2(0f, 0f)
        repeat(100) { step ->
            val t = step * dt
            position = tracker.update(Vec2((2.0 * t).toFloat(), (1.0 * t).toFloat()), dt)
        }
        // After 10s at velocity (2, 1): position ~(19.8, 9.9), velocity ~(2, 1).
        assertEquals(19.8f, position.x, 0.5f)
        assertEquals(9.9f, position.y, 0.5f)
        assertEquals(2f, tracker.velocity.x, 0.3f)
        assertEquals(1f, tracker.velocity.y, 0.3f)
    }

    @Test
    public fun pidControllerReachesSetpoint() {
        val pid = PidController(kp = 2.0, ki = 0.5, kd = 0.1, outputMin = -10.0, outputMax = 10.0)
        var measurement = 0.0
        val dt = 0.05
        repeat(400) {
            val output = pid.update(setpoint = 5.0, measurement = measurement, dt = dt)
            // First-order plant: dy/dt = output - 0.2*y
            measurement += (output - 0.2 * measurement) * dt
        }
        assertEquals(5.0, measurement, 0.1)
    }
}

public class CombinatorialTest {
    @Test
    public fun hungarianKnownExample() {
        val cost =
            arrayOf(
                doubleArrayOf(9.0, 2.0, 7.0, 8.0),
                doubleArrayOf(6.0, 4.0, 3.0, 7.0),
                doubleArrayOf(5.0, 8.0, 1.0, 8.0),
                doubleArrayOf(7.0, 6.0, 9.0, 4.0),
            )
        val result = Hungarian.assign(cost)
        assertEquals(13.0, result.totalCost, 1e-9)
        assertEquals(setOf(0, 1, 2, 3), result.rowToColumn.toSet())
    }

    @Test
    public fun hungarianMatchesBruteForce() {
        val rng = SplitMix64(31415L)
        repeat(30) {
            val n = 5
            val cost = Array(n) { DoubleArray(n) { rng.nextInt(20).toDouble() } }
            val result = Hungarian.assign(cost)
            var bruteBest = Double.POSITIVE_INFINITY

            fun permute(
                row: Int,
                used: BooleanArray,
                total: Double,
            ) {
                if (row == n) {
                    bruteBest = minOf(bruteBest, total)
                    return
                }
                for (col in 0 until n) {
                    if (!used[col]) {
                        used[col] = true
                        permute(row + 1, used, total + cost[row][col])
                        used[col] = false
                    }
                }
            }
            permute(0, BooleanArray(n), 0.0)
            assertEquals(bruteBest, result.totalCost, 1e-9)
        }
        // Rectangular: more rows than columns leaves rows unassigned.
        val rectangular =
            Hungarian.assign(
                arrayOf(
                    doubleArrayOf(1.0, 100.0),
                    doubleArrayOf(100.0, 1.0),
                    doubleArrayOf(50.0, 50.0),
                ),
            )
        assertEquals(2.0, rectangular.totalCost, 1e-9)
        assertEquals(1, rectangular.rowToColumn.count { it == -1 })
    }

    @Test
    public fun maxFlowClassicNetwork() {
        // CLRS flow network: max flow = 23.
        val flow = MaxFlow(6)
        flow.addEdge(0, 1, 16)
        flow.addEdge(0, 2, 13)
        flow.addEdge(1, 2, 10)
        flow.addEdge(2, 1, 4)
        flow.addEdge(1, 3, 12)
        flow.addEdge(2, 4, 14)
        flow.addEdge(3, 2, 9)
        flow.addEdge(4, 3, 7)
        flow.addEdge(3, 5, 20)
        flow.addEdge(4, 5, 4)
        assertEquals(23L, flow.maxFlow(0, 5))
        val reachable = flow.minCutReachable(0)
        assertTrue(reachable[0])
        assertFalse(reachable[5])
    }

    @Test
    public fun bipartiteMatchingMaximum() {
        val assignment =
            BipartiteMatching.maximumMatching(
                leftCount = 3,
                rightCount = 3,
                edges = listOf(0 to 0, 0 to 1, 1 to 0, 2 to 1, 2 to 2),
            )
        assertEquals(3, assignment.count { it >= 0 })
        assertEquals(3, assignment.toSet().size)
        val impossible =
            BipartiteMatching.maximumMatching(
                leftCount = 2,
                rightCount = 1,
                edges = listOf(0 to 0, 1 to 0),
            )
        assertEquals(1, impossible.count { it >= 0 })
    }
}

public class StatisticsInferenceTest {
    @Test
    public fun tTestsDetectDifferences() {
        val rng = SplitMix64(60606L)

        fun sample(
            mean: Double,
            count: Int,
        ): DoubleArray {
            // Box-Muller via Distributions-free approach: sum of uniforms.
            return DoubleArray(count) {
                var sum = 0.0
                repeat(12) { sum += rng.nextDouble() }
                mean + (sum - 6.0)
            }
        }
        val a = sample(10.0, 100)
        val b = sample(12.0, 100)
        val same = sample(10.0, 100)
        assertTrue(HypothesisTests.welchT(a, b).isSignificant(0.001))
        assertFalse(HypothesisTests.welchT(a, same).isSignificant(0.001))
        assertTrue(HypothesisTests.oneSampleT(a, 10.0).pValue > 0.001)
        assertTrue(HypothesisTests.oneSampleT(a, 20.0).isSignificant(0.001))
    }

    @Test
    public fun chiSquareTests() {
        // Fair die: observed close to uniform -> not significant.
        val fair =
            HypothesisTests.chiSquareGoodnessOfFit(
                observed = doubleArrayOf(98.0, 102.0, 95.0, 105.0, 100.0, 100.0),
                expected = DoubleArray(6) { 100.0 },
            )
        assertFalse(fair.isSignificant())
        // Loaded die -> significant.
        val loaded =
            HypothesisTests.chiSquareGoodnessOfFit(
                observed = doubleArrayOf(50.0, 50.0, 50.0, 50.0, 50.0, 350.0),
                expected = DoubleArray(6) { 100.0 },
            )
        assertTrue(loaded.isSignificant(0.001))
        val independence =
            HypothesisTests.chiSquareIndependence(
                arrayOf(
                    doubleArrayOf(90.0, 10.0),
                    doubleArrayOf(10.0, 90.0),
                ),
            )
        assertTrue(independence.isSignificant(0.001))
    }

    @Test
    public fun proportionAndMannWhitneyAndAnova() {
        assertTrue(HypothesisTests.twoProportionZ(50, 100, 80, 100).isSignificant(0.001))
        assertFalse(HypothesisTests.twoProportionZ(50, 100, 52, 100).isSignificant())
        val low = DoubleArray(20) { it.toDouble() }
        val high = DoubleArray(20) { it.toDouble() + 100.0 }
        assertTrue(HypothesisTests.mannWhitneyU(low, high).isSignificant(0.001))
        val anova =
            HypothesisTests.oneWayAnova(
                listOf(
                    doubleArrayOf(1.0, 2.0, 3.0, 2.0, 1.0),
                    doubleArrayOf(10.0, 11.0, 12.0, 11.0, 10.0),
                    doubleArrayOf(1.5, 2.5, 2.0, 1.0, 3.0),
                ),
            )
        assertTrue(anova.isSignificant(0.001))
        assertTrue(HypothesisTests.fCdf(0.0, 2.0, 10.0) == 0.0)
        assertTrue(HypothesisTests.fCdf(100.0, 2.0, 10.0) > 0.999)
    }

    @Test
    public fun confidenceIntervals() {
        val rng = SplitMix64(111L)
        val values =
            DoubleArray(200) {
                var sum = 0.0
                repeat(12) { sum += rng.nextDouble() }
                5.0 + (sum - 6.0)
            }
        val interval = ConfidenceIntervals.meanInterval(values, 0.95)
        assertTrue(interval.contains(5.0), "interval $interval should contain true mean")
        val proportion = ConfidenceIntervals.proportionInterval(50, 100, 0.95)
        assertTrue(proportion.contains(0.5))
        assertTrue(proportion.width() in 0.15..0.25, "width ${proportion.width()}")
        val edge = ConfidenceIntervals.proportionInterval(0, 100, 0.95)
        assertEquals(0.0, edge.low, 1e-9)
        assertTrue(edge.high in 0.02..0.05)
        assertEquals(1.96, ConfidenceIntervals.studentTQuantile(0.975, 100000.0), 0.01)
        assertEquals(2.228, ConfidenceIntervals.studentTQuantile(0.975, 10.0), 0.01)
        val bootstrap = ConfidenceIntervals.bootstrapInterval(values, resamples = 1000, seed = 7L)
        assertTrue(bootstrap.contains(5.0), "bootstrap $bootstrap")
    }

    @Test
    public fun kernelDensityIntegratesToOne() {
        val rng = SplitMix64(222L)
        val values =
            DoubleArray(500) {
                var sum = 0.0
                repeat(12) { sum += rng.nextDouble() }
                sum - 6.0
            }
        val kde = KernelDensity(values)
        assertTrue(kde.bandwidth > 0.0)
        // Numeric integration over a wide range.
        var integral = 0.0
        val step = 0.01
        var x = -6.0
        while (x < 6.0) {
            integral += kde.densityAt(x) * step
            x += step
        }
        assertEquals(1.0, integral, 0.02)
        assertTrue(kde.densityAt(0.0) > kde.densityAt(3.0))
    }

    @Test
    public fun pcaFindsDominantAxis() {
        val rng = SplitMix64(333L)
        // Data stretched along (1, 1) direction with small perpendicular noise.
        val observations =
            Array(200) {
                val t = (rng.nextDouble() - 0.5) * 20.0
                val noise = (rng.nextDouble() - 0.5) * 0.2
                doubleArrayOf(t + noise, t - noise)
            }
        val pca = Pca.analyze(observations)
        val ratio = pca.explainedVarianceRatio()
        assertTrue(ratio[0] > 0.99, "ratio ${ratio.toList()}")
        val first = pca.components[0]
        assertEquals(abs(first[0]), abs(first[1]), 0.05)
        assertTrue(first[0] > 0.0 && first[1] > 0.0, "sign convention: ${first.toList()}")
        val projected = pca.project(doubleArrayOf(10.0, 10.0), dimensions = 1)
        assertTrue(projected[0] > 10.0)
    }
}
