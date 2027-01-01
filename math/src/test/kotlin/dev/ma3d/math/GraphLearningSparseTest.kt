package dev.ma3d.math

import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GraphLearningSparseTest {
    private fun graph(
        nodeCount: Int,
        vararg edges: Triple<Int, Int, Double>,
        bidirectional: Boolean = false,
    ): WeightedGraph {
        val graph = WeightedGraph(nodeCount)
        for ((from, to, weight) in edges) graph.addEdge(from, to, weight, bidirectional)
        return graph
    }

    @Test
    fun stronglyConnectedComponentsAndCycles() {
        val graph =
            graph(
                6,
                Triple(0, 1, 1.0),
                Triple(1, 2, 1.0),
                Triple(2, 0, 1.0),
                Triple(2, 3, 1.0),
                Triple(3, 4, 1.0),
                Triple(4, 3, 1.0),
                Triple(4, 5, 1.0),
            )
        assertEquals(listOf(listOf(0, 1, 2), listOf(3, 4), listOf(5)), GraphAnalysis.stronglyConnectedComponents(graph))
        assertTrue(GraphAnalysis.hasCycle(graph))
        assertNull(GraphAnalysis.topologicalOrder(graph))
        val dag = graph(4, Triple(0, 1, 2.0), Triple(0, 2, 1.0), Triple(1, 3, 3.0), Triple(2, 3, 1.0))
        assertFalse(GraphAnalysis.hasCycle(dag))
        val order = assertNotNull(GraphAnalysis.topologicalOrder(dag))
        assertTrue(order.indexOf(0) < order.indexOf(1))
        assertTrue(order.indexOf(1) < order.indexOf(3))
        val (distances, _) = GraphAnalysis.dagLongestPaths(dag)
        assertEquals(5.0, distances[3], 1e-12)
    }

    @Test
    fun articulationPointsAndBridges() {
        // Two triangles joined by a single bridge 2-3.
        val graph =
            graph(
                6,
                Triple(0, 1, 1.0),
                Triple(1, 2, 1.0),
                Triple(2, 0, 1.0),
                Triple(2, 3, 1.0),
                Triple(3, 4, 1.0),
                Triple(4, 5, 1.0),
                Triple(5, 3, 1.0),
            )
        assertEquals(setOf(2, 3), GraphAnalysis.articulationPoints(graph))
        assertEquals(listOf(2 to 3), GraphAnalysis.bridges(graph))
        assertTrue(GraphAnalysis.isConnected(graph))
        assertEquals(1, GraphAnalysis.connectedComponents(graph).size)
    }

    @Test
    fun bipartiteAndDsaturColoring() {
        val path = graph(4, Triple(0, 1, 1.0), Triple(1, 2, 1.0), Triple(2, 3, 1.0))
        val coloring = assertNotNull(GraphAnalysis.bipartiteColoring(path))
        for (edge in path.edges()) assertTrue(coloring[edge.from] != coloring[edge.to])
        val triangle = graph(3, Triple(0, 1, 1.0), Triple(1, 2, 1.0), Triple(2, 0, 1.0))
        assertNull(GraphAnalysis.bipartiteColoring(triangle))
        val dsatur = GraphAnalysis.dsaturColoring(triangle)
        assertEquals(3, dsatur.toSet().size)
        val square = graph(4, Triple(0, 1, 1.0), Triple(1, 2, 1.0), Triple(2, 3, 1.0), Triple(3, 0, 1.0), Triple(0, 2, 1.0))
        val squareColors = GraphAnalysis.dsaturColoring(square)
        for (edge in square.edges()) assertTrue(squareColors[edge.from] != squareColors[edge.to])
    }

    @Test
    fun eulerianTrailUsesEveryEdge() {
        val graph =
            graph(
                4,
                Triple(0, 1, 1.0),
                Triple(1, 2, 1.0),
                Triple(2, 0, 1.0),
                Triple(0, 3, 1.0),
                Triple(3, 1, 1.0),
            )
        val trail = assertNotNull(GraphAnalysis.eulerianTrail(graph))
        assertEquals(6, trail.size)
        val usedEdges = trail.zipWithNext().map { (a, b) -> minOf(a, b) to maxOf(a, b) }.toSet()
        assertEquals(5, usedEdges.size)
        val star = graph(4, Triple(0, 1, 1.0), Triple(0, 2, 1.0), Triple(0, 3, 1.0))
        assertNull(GraphAnalysis.eulerianTrail(star))
    }

    @Test
    fun pageRankSumsToOneAndRanksHubFirst() {
        val graph =
            graph(
                4,
                Triple(0, 2, 1.0),
                Triple(1, 2, 1.0),
                Triple(3, 2, 1.0),
                Triple(2, 0, 1.0),
            )
        val rank = GraphAnalysis.pageRank(graph)
        assertEquals(1.0, rank.sum(), 1e-9)
        assertEquals(2, rank.indices.maxByOrNull { rank[it] })
    }

    @Test
    fun betweennessFindsTheBridgeNode() {
        val graph =
            graph(
                5,
                Triple(0, 1, 1.0),
                Triple(1, 0, 1.0),
                Triple(1, 2, 1.0),
                Triple(2, 1, 1.0),
                Triple(2, 3, 1.0),
                Triple(3, 2, 1.0),
                Triple(3, 4, 1.0),
                Triple(4, 3, 1.0),
            )
        val centrality = GraphAnalysis.betweennessCentrality(graph)
        assertEquals(2, centrality.indices.maxByOrNull { centrality[it] })
        assertTrue(centrality[0] < centrality[2])
    }

    @Test
    fun travellingSalesmanFindsOptimumOnCircle() {
        val points = Array(10) { i -> cos(i * 2 * Math.PI / 10) to sin(i * 2 * Math.PI / 10) }
        val tour =
            GraphAnalysis.travellingSalesman(10) { a, b ->
                val dx = points[a].first - points[b].first
                val dy = points[a].second - points[b].second
                sqrt(dx * dx + dy * dy)
            }
        assertEquals((0 until 10).toSet(), tour.order.toSet())
        val optimal = 10 * 2 * sin(Math.PI / 10)
        assertEquals(optimal, tour.totalDistance, 1e-9)
    }

    @Test
    fun transitiveClosure() {
        val graph = graph(4, Triple(0, 1, 1.0), Triple(1, 2, 1.0), Triple(2, 3, 1.0))
        val closure = GraphAnalysis.transitiveClosure(graph)
        assertTrue(GraphAnalysis.reaches(closure, 0, 3))
        assertFalse(GraphAnalysis.reaches(closure, 3, 0))
    }

    @Test
    fun kMeansRecoversClustersDeterministically() {
        val points =
            arrayOf(
                doubleArrayOf(0.0, 0.0),
                doubleArrayOf(0.2, -0.1),
                doubleArrayOf(-0.1, 0.2),
                doubleArrayOf(10.0, 10.0),
                doubleArrayOf(10.2, 9.9),
                doubleArrayOf(9.8, 10.1),
                doubleArrayOf(0.0, 10.0),
                doubleArrayOf(0.1, 10.2),
                doubleArrayOf(-0.2, 9.9),
            )
        val first = StatisticalLearning.kMeans(points, k = 3, seed = 42L)
        val second = StatisticalLearning.kMeans(points, k = 3, seed = 42L)
        assertContentEquals(first.assignments, second.assignments)
        assertEquals(first.assignments[0], first.assignments[1])
        assertEquals(first.assignments[3], first.assignments[4])
        assertTrue(first.assignments[0] != first.assignments[3])
        assertTrue(first.inertia < 1.0)
    }

    @Test
    fun dbscanLabelsNoise() {
        val points =
            arrayOf(
                doubleArrayOf(0.0, 0.0),
                doubleArrayOf(0.1, 0.0),
                doubleArrayOf(0.0, 0.1),
                doubleArrayOf(0.1, 0.1),
                doubleArrayOf(5.0, 5.0),
                doubleArrayOf(5.1, 5.0),
                doubleArrayOf(5.0, 5.1),
                doubleArrayOf(5.1, 5.1),
                doubleArrayOf(100.0, 100.0),
            )
        val labels = StatisticalLearning.dbscan(points, epsilon = 0.3, minPoints = 3)
        assertEquals(labels[0], labels[3])
        assertEquals(labels[4], labels[7])
        assertTrue(labels[0] != labels[4])
        assertEquals(-1, labels[8])
    }

    @Test
    fun gaussianMixtureRecoversMeans() {
        val points = ArrayList<DoubleArray>()
        var state = 999L

        fun noise(): Double {
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 40).toDouble() / (1L shl 24) - 0.5)
        }
        repeat(200) { points.add(doubleArrayOf(-3.0 + noise(), noise())) }
        repeat(200) { points.add(doubleArrayOf(4.0 + noise(), 2.0 + noise())) }
        val mixture = StatisticalLearning.fitGaussianMixture(points.toTypedArray(), components = 2, seed = 3L)
        val means = mixture.means.map { it[0] }.sorted()
        assertEquals(-3.0, means[0], 0.2)
        assertEquals(4.0, means[1], 0.2)
        assertEquals(1.0, mixture.weights.sum(), 1e-6)
        val responsibilities = mixture.responsibilities(doubleArrayOf(-3.0, 0.0))
        assertEquals(1.0, responsibilities.sum(), 1e-9)
        assertTrue(responsibilities.max() > 0.99)
    }

    @Test
    fun hiddenMarkovModelDecodesAndTrains() {
        val model =
            StatisticalLearning.HiddenMarkovModel(
                initial = doubleArrayOf(0.6, 0.4),
                transition = arrayOf(doubleArrayOf(0.7, 0.3), doubleArrayOf(0.4, 0.6)),
                emission = arrayOf(doubleArrayOf(0.9, 0.1), doubleArrayOf(0.2, 0.8)),
            )
        val observations = intArrayOf(0, 0, 0, 1, 1, 1, 0, 0)
        val path = model.viterbi(observations)
        assertEquals(observations.size, path.size)
        assertEquals(0, path[0])
        assertEquals(1, path[4])
        val posterior = model.posterior(observations)
        for (row in posterior) assertEquals(1.0, row.sum(), 1e-9)
        assertTrue(model.logLikelihood(observations) < 0.0)
        val trained = model.trainBaumWelch(listOf(observations, intArrayOf(0, 1, 1, 0, 0, 1)), iterations = 20)
        for (row in trained.transition) assertEquals(1.0, row.sum(), 1e-6)
        for (row in trained.emission) assertEquals(1.0, row.sum(), 1e-6)
        assertTrue(trained.logLikelihood(observations) >= model.logLikelihood(observations) - 1e-6)
    }

    @Test
    fun markovChainStationaryAndAbsorption() {
        val transition = arrayOf(doubleArrayOf(0.9, 0.1), doubleArrayOf(0.5, 0.5))
        val stationary = StatisticalLearning.markovStationaryDistribution(transition)
        assertEquals(1.0, stationary.sum(), 1e-12)
        // pi0 = 0.5 / (0.1 + 0.5)
        assertEquals(0.5 / 0.6, stationary[0], 1e-9)
        val absorbingChain =
            arrayOf(
                doubleArrayOf(0.5, 0.5, 0.0),
                doubleArrayOf(0.0, 0.5, 0.5),
                doubleArrayOf(0.0, 0.0, 1.0),
            )
        val times = StatisticalLearning.markovAbsorptionTimes(absorbingChain, setOf(2))
        assertEquals(0.0, times[2], 1e-12)
        assertEquals(2.0, times[1], 1e-9)
        assertEquals(4.0, times[0], 1e-9)
    }

    @Test
    fun chebyshevApproximatesExpAccurately() {
        val approximation = StatisticalLearning.ChebyshevApproximation.fit(-1.0, 1.0, degree = 12) { exp(it) }
        var maxError = 0.0
        for (i in 0..100) {
            val x = -1.0 + i * 0.02
            maxError = maxOf(maxError, abs(approximation.evaluate(x) - exp(x)))
        }
        assertTrue(maxError < 1e-9, "max error $maxError")
    }

    @Test
    fun dctAndWaveletRoundTrip() {
        val input = DoubleArray(64) { sin(it * 0.3) + 0.5 * cos(it * 1.7) }
        val transformed = StatisticalLearning.dctII(input)
        val restored = StatisticalLearning.dctIII(transformed)
        for (i in input.indices) assertEquals(input[i], restored[i], 1e-10)
        // Parseval: orthonormal transform preserves energy.
        assertEquals(input.sumOf { it * it }, transformed.sumOf { it * it }, 1e-8)
        val wavelet = StatisticalLearning.haarWavelet(input)
        val inverse = StatisticalLearning.inverseHaarWavelet(wavelet)
        for (i in input.indices) assertEquals(input[i], inverse[i], 1e-10)
    }

    @Test
    fun robustLineFitsIgnoreOutliers() {
        val x = DoubleArray(20) { it.toDouble() }
        val y = DoubleArray(20) { 2.0 * it + 1.0 }
        y[5] = 500.0
        y[15] = -400.0
        val (slope, intercept) = StatisticalLearning.theilSenLine(x, y)
        assertEquals(2.0, slope, 1e-9)
        assertEquals(1.0, intercept, 1e-9)
    }

    @Test
    fun sparseMatrixBasics() {
        val matrix =
            SparseMatrixCsr.fromDense(
                arrayOf(
                    doubleArrayOf(2.0, 0.0, 1.0),
                    doubleArrayOf(0.0, 3.0, 0.0),
                    doubleArrayOf(1.0, 0.0, 2.0),
                ),
            )
        assertEquals(5, matrix.nonZeros)
        assertContentEquals(doubleArrayOf(3.0, 3.0, 3.0), matrix.multiply(doubleArrayOf(1.0, 1.0, 1.0)))
        assertEquals(1.0, matrix[0, 2])
        assertEquals(0.0, matrix[0, 1])
        val transposed = matrix.transpose()
        assertContentEquals(matrix.multiply(doubleArrayOf(1.0, 2.0, 3.0)), transposed.multiplyTranspose(doubleArrayOf(1.0, 2.0, 3.0)))
        val poisson = SparseMatrixCsr.poisson2d(4, 4)
        assertEquals(16, poisson.rows)
        assertEquals(4.0, poisson[5, 5])
        assertEquals(-1.0, poisson[5, 6])
    }

    @Test
    fun iterativeSolversSolvePoisson() {
        val matrix = SparseMatrixCsr.poisson2d(16, 16)
        val exact = DoubleArray(256) { sin(it * 0.1) }
        val b = matrix.multiply(exact)
        val cg = SparseSolvers.conjugateGradient(matrix, b, tolerance = 1e-12)
        assertTrue(cg.converged, "CG residual ${cg.residualNorm}")
        for (i in exact.indices) assertEquals(exact[i], cg.solution[i], 1e-6)
        val gmres = SparseSolvers.gmres(matrix, b, restart = 20, tolerance = 1e-10)
        assertTrue(gmres.converged, "GMRES residual ${gmres.residualNorm}")
        val bicg = SparseSolvers.bicgstab(matrix, b, tolerance = 1e-10)
        assertTrue(bicg.converged, "BiCGSTAB residual ${bicg.residualNorm}")
        val sor = SparseSolvers.gaussSeidelSor(matrix, b, omega = 1.5, tolerance = 1e-8, maxIterations = 5000)
        assertTrue(sor.converged, "SOR residual ${sor.residualNorm} after ${sor.iterations}")
        val jacobi = SparseSolvers.jacobi(matrix, b, tolerance = 1e-6, maxIterations = 20000)
        assertTrue(jacobi.converged, "Jacobi residual ${jacobi.residualNorm}")
    }

    @Test
    fun dominantEigenpair() {
        val matrix =
            SparseMatrixCsr.fromDense(
                arrayOf(
                    doubleArrayOf(2.0, 1.0),
                    doubleArrayOf(1.0, 2.0),
                ),
            )
        val (eigenvalue, eigenvector) = SparseSolvers.dominantEigenpair(matrix)
        assertEquals(3.0, eigenvalue, 1e-9)
        assertEquals(abs(eigenvector[0]), abs(eigenvector[1]), 1e-9)
    }
}
