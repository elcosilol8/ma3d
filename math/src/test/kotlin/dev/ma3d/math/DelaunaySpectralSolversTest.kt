package dev.ma3d.math

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class DelaunaySpectralSolversTest {
    private fun randomPoints(
        count: Int,
        seed: Long,
        extent: Double = 100.0,
    ): List<PointD> {
        val random = Pcg32(seed)
        return List(count) { PointD(random.nextDouble() * extent, random.nextDouble() * extent) }
    }

    @Test
    public fun robustPredicatesHandleNearDegenerate() {
        val a = PointD(0.0, 0.0)
        val b = PointD(1.0, 1.0)
        assertEquals(0, RobustPredicates.orient2d(a, b, PointD(2.0, 2.0)))
        assertEquals(1, RobustPredicates.orient2d(a, b, PointD(0.0, 1.0)))
        assertEquals(-1, RobustPredicates.orient2d(a, b, PointD(1.0, 0.0)))
        // Cocircular square: d exactly on circumcircle of (a,b,c).
        val p = PointD(0.0, 0.0)
        val q = PointD(2.0, 0.0)
        val r = PointD(2.0, 2.0)
        assertEquals(0, RobustPredicates.incircle(p, q, r, PointD(0.0, 2.0)))
        assertEquals(1, RobustPredicates.incircle(p, q, r, PointD(1.0, 1.0)))
        assertEquals(-1, RobustPredicates.incircle(p, q, r, PointD(5.0, 5.0)))
    }

    @Test
    public fun delaunaySatisfiesEmptyCircleAndEuler() {
        val points = randomPoints(200, seed = 42)
        val triangulation = Delaunay.triangulate(points)
        assertTrue(triangulation.triangles.isNotEmpty())
        // Empty circumcircle property for every triangle/site pair.
        for (triangle in triangulation.triangles) {
            val center = triangulation.circumcenter(triangle)!!
            val radius = triangulation.circumradius(triangle)
            for (site in points.indices) {
                if (triangle.hasVertex(site)) continue
                assertTrue(
                    points[site].distanceTo(center) >= radius - 1e-7,
                    "site $site inside circumcircle of $triangle",
                )
            }
            assertTrue(triangulation.area(triangle) > 0.0, "triangle must be CCW")
        }
        // Euler: T = 2n - 2 - h for a triangulation of n points, h on hull.
        val hull = triangulation.hullSites()
        assertEquals(2 * points.size - 2 - hull.size, triangulation.triangles.size)
        // Total area equals hull polygon area.
        val hullArea = VoronoiCell(0, hull.map { points[it] }).area()
        assertEquals(hullArea, triangulation.totalArea(), 1e-6)
        assertTrue(triangulation.minQuality() > 0.0)
        assertTrue(triangulation.meanQuality() > 0.5)
    }

    @Test
    public fun delaunayDeterministicAndDuplicatesCollapse() {
        val points = randomPoints(80, seed = 7) + randomPoints(80, seed = 7).take(10)
        val first = Delaunay.triangulate(points)
        val second = Delaunay.triangulate(points)
        assertEquals(first.fingerprint(), second.fingerprint())
        assertEquals(80, first.siteCount)
        assertEquals(0, first.uniqueIndexOf[80])
    }

    @Test
    public fun delaunayDegenerateInputs() {
        assertTrue(Delaunay.triangulate(emptyList()).triangles.isEmpty())
        assertTrue(Delaunay.triangulate(listOf(PointD.ZERO, PointD(1.0, 0.0))).triangles.isEmpty())
        val collinear = Delaunay.triangulate(listOf(PointD(0.0, 0.0), PointD(1.0, 1.0), PointD(2.0, 2.0)))
        assertTrue(collinear.triangles.isEmpty())
        val single = Delaunay.triangulate(listOf(PointD(0.0, 0.0), PointD(4.0, 0.0), PointD(0.0, 3.0)))
        assertEquals(1, single.triangles.size)
        assertEquals(6.0, single.totalArea(), 1e-12)
        assertEquals(2.5, single.circumradius(single.triangles[0]), 1e-12)
        val bary = single.barycentric(PointD(1.0, 1.0), single.triangles[0])
        assertEquals(1.0, bary.sum(), 1e-12)
        assertTrue(bary.all { it >= 0.0 })
        assertEquals(0, single.locate(PointD(1.0, 1.0)))
        assertEquals(-1, single.locate(PointD(10.0, 10.0)))
    }

    @Test
    public fun nearestSiteWalkMatchesBruteForce() {
        val points = randomPoints(300, seed = 99)
        val triangulation = Delaunay.triangulate(points)
        val random = Pcg32(5)
        repeat(50) {
            val query = PointD(random.nextDouble() * 100.0, random.nextDouble() * 100.0)
            val walked = triangulation.nearestSite(query, startSite = random.nextInt(points.size))
            val brute = points.indices.minByOrNull { points[it].distanceSquaredTo(query) }!!
            assertEquals(
                points[brute].distanceSquaredTo(query),
                points[walked].distanceSquaredTo(query),
                1e-9,
            )
        }
    }

    @Test
    public fun voronoiCellsTileBoundsAndContainSites() {
        val points = randomPoints(120, seed = 1234)
        val bounds = BoundsD(0.0, 0.0, 100.0, 100.0)
        val diagram = VoronoiDiagram.of(points, bounds)
        assertEquals(10000.0, diagram.totalCellArea(), 1e-4)
        for (cell in diagram.cells) {
            assertTrue(cell.polygon.size >= 3)
            assertTrue(cell.contains(points[cell.site]), "cell must contain its site")
            assertTrue(cell.area() > 0.0)
        }
        // siteAt agrees with brute-force nearest.
        val random = Pcg32(3)
        repeat(30) {
            val query = PointD(random.nextDouble() * 100.0, random.nextDouble() * 100.0)
            val brute = points.indices.minByOrNull { points[it].distanceSquaredTo(query) }!!
            assertEquals(brute, diagram.siteAt(query))
        }
    }

    @Test
    public fun lloydRelaxationImprovesUniformity() {
        var points = randomPoints(60, seed = 2024)
        val bounds = BoundsD(0.0, 0.0, 100.0, 100.0)

        fun areaVariance(pts: List<PointD>): Double {
            val areas = VoronoiDiagram.of(pts, bounds).cells.map { it.area() }
            val mean = areas.average()
            return areas.sumOf { (it - mean) * (it - mean) } / areas.size
        }
        val before = areaVariance(points)
        repeat(12) {
            points = VoronoiDiagram.of(points, bounds).lloydStep()
        }
        val after = areaVariance(points)
        assertTrue(after < before * 0.5, "Lloyd should even out cells: $before -> $after")
    }

    @Test
    public fun convexHullMonotoneChain() {
        val points = randomPoints(100, seed = 8)
        val hull = Delaunay.convexHull(points)
        assertTrue(hull.size >= 3)
        // Every point inside or on the hull polygon.
        val cell = VoronoiCell(0, hull)
        for (p in points) {
            var inside = true
            for (i in hull.indices) {
                if (RobustPredicates.orient2d(hull[i], hull[(i + 1) % hull.size], p) < 0) inside = false
            }
            assertTrue(inside, "point outside hull: $p")
        }
        assertTrue(cell.area() > 0.0)
    }

    @Test
    public fun bluesteinMatchesDirectDft() {
        val random = Pcg32(11)
        for (n in listOf(3, 5, 17, 100, 255, 1000)) {
            val input = Array(n) { Complex(random.nextDouble() - 0.5, random.nextDouble() - 0.5) }
            val fast = ArbitraryFft.fft(input)
            val direct = Fourier.dft(input)
            for (k in 0 until n) {
                assertEquals(direct[k].re, fast[k].re, 1e-8, "n=$n k=$k re")
                assertEquals(direct[k].im, fast[k].im, 1e-8, "n=$n k=$k im")
            }
            val roundTrip = ArbitraryFft.ifft(fast)
            for (k in 0 until n) {
                assertEquals(input[k].re, roundTrip[k].re, 1e-9)
                assertEquals(input[k].im, roundTrip[k].im, 1e-9)
            }
        }
    }

    @Test
    public fun goertzelDetectsTones() {
        val sampleRate = 8000.0
        val samples =
            DoubleArray(800) { i ->
                sin(2.0 * PI * 440.0 * i / sampleRate) + 0.5 * sin(2.0 * PI * 1200.0 * i / sampleRate)
            }
        val at440 = ArbitraryFft.goertzelMagnitude(samples, 440.0, sampleRate)
        val at1200 = ArbitraryFft.goertzelMagnitude(samples, 1200.0, sampleRate)
        val at700 = ArbitraryFft.goertzelMagnitude(samples, 700.0, sampleRate)
        assertTrue(at440 > at1200 * 1.5, "440Hz amplitude 1 vs 1200Hz 0.5: $at440 $at1200")
        assertTrue(at700 < at1200 * 0.2, "no tone at 700Hz: $at700")
        val bank = ArbitraryFft.toneBank(samples, doubleArrayOf(440.0, 1200.0), sampleRate)
        assertEquals(at440, bank[0], 1e-9)
    }

    @Test
    public fun waveletRoundTripAndEnergy() {
        val random = Pcg32(21)
        val samples = DoubleArray(256) { random.nextDouble() * 2.0 - 1.0 }
        for (kind in WaveletKind.values()) {
            val result = Wavelet.dwt(samples, kind, levels = 5)
            assertEquals(samples.sumOf { it * it }, result.energy(), 1e-9, "Parseval $kind")
            val restored = Wavelet.idwt(result)
            for (i in samples.indices) {
                assertEquals(samples[i], restored[i], 1e-10, "$kind sample $i")
            }
        }
    }

    @Test
    public fun waveletDenoiseReducesNoiseKeepsSignal() {
        val random = Pcg32(31)
        val clean = DoubleArray(512) { i -> if (i in 128..383) 1.0 else 0.0 }
        val noisy = DoubleArray(512) { clean[it] + (random.nextDouble() - 0.5) * 0.6 }
        val denoised = Wavelet.denoise(noisy, WaveletKind.DAUBECHIES4, levels = 5)

        fun mse(a: DoubleArray): Double = a.indices.sumOf { (a[it] - clean[it]) * (a[it] - clean[it]) } / a.size
        assertTrue(mse(denoised) < mse(noisy) * 0.4, "denoise MSE ${mse(noisy)} -> ${mse(denoised)}")
    }

    @Test
    public fun stftPerfectReconstructionAndGate() {
        val random = Pcg32(41)
        val samples =
            DoubleArray(4096) { i ->
                sin(2.0 * PI * 8.0 * i / 4096.0) + 0.1 * (random.nextDouble() - 0.5)
            }
        val stft = Stft(frameSize = 512, hopSize = 128)
        val restored = stft.synthesize(stft.analyze(samples), samples.size)
        var maxError = 0.0
        for (i in 512 until samples.size - 512) {
            maxError = maxOf(maxError, abs(restored[i] - samples[i]))
        }
        assertTrue(maxError < 1e-9, "COLA reconstruction error $maxError")
        val gated = stft.spectralGate(samples, thresholdDb = -20.0)
        assertEquals(samples.size, gated.size)
        assertTrue(gated.all { it.isFinite() })
    }

    @Test
    public fun welchPsdPeaksAtToneAndDescriptors() {
        val sampleRate = 8000.0
        val samples = DoubleArray(16384) { i -> sin(2.0 * PI * 1000.0 * i / sampleRate) }
        val psd = SpectralAnalysis.welchPsd(samples, segmentSize = 1024, sampleRate = sampleRate)
        val peakBin = psd.indices.maxByOrNull { psd[it] }!!
        assertEquals(1000.0, SpectralAnalysis.binFrequency(peakBin, 1024, sampleRate), 8.0)
        // Integrated PSD approximates variance (0.5 for unit sine).
        val integrated = psd.sum() * (sampleRate / 1024)
        assertEquals(0.5, integrated, 0.05)
        val magnitudes = DoubleArray(513) { sqrt(psd[it]) }
        val centroid = SpectralAnalysis.centroid(magnitudes, sampleRate, 1024)
        assertTrue(abs(centroid - 1000.0) < 60.0, "centroid $centroid")
        assertTrue(SpectralAnalysis.flatness(magnitudes) < 0.1)
        val noise = DoubleArray(513) { 1.0 }
        assertEquals(1.0, SpectralAnalysis.flatness(noise), 1e-12)
        assertTrue(SpectralAnalysis.bandEnergyFraction(magnitudes, sampleRate, 1024, 900.0, 1100.0) > 0.9)
    }

    @Test
    public fun autocorrelationAndCepstrumFindPeriod() {
        val period = 40
        val samples =
            DoubleArray(2048) { i ->
                sin(2.0 * PI * i / period) + 0.5 * sin(4.0 * PI * i / period)
            }
        val corr = ArbitraryFft.autocorrelation(samples, maxLag = 120)
        assertEquals(samples.sumOf { it * it } / samples.size, corr[0], 1e-9)
        assertTrue(corr[period] > corr[period / 2], "autocorrelation peaks at period")
        val estimated = ArbitraryFft.cepstralPitchPeriod(samples, minPeriod = 10, maxPeriod = 200)
        assertTrue(abs(estimated - period) <= 2, "cepstral period $estimated vs $period")
    }

    @Test
    public fun nnlsExactAndKkt() {
        // Unconstrained solution has a negative component; NNLS clamps it.
        val a =
            arrayOf(
                doubleArrayOf(1.0, 0.0),
                doubleArrayOf(0.0, 1.0),
                doubleArrayOf(1.0, 1.0),
            )
        val b = doubleArrayOf(2.0, -1.0, 1.0)
        val result = ConstrainedSolvers.nnls(a, b)
        assertTrue(result.solution.all { it >= 0.0 })
        assertEquals(0.0, result.solution[1], 1e-9)
        assertEquals(1.5, result.solution[0], 1e-9)
        // Random problem: KKT conditions x>=0, A^T(Ax-b)>=0, complementary.
        val random = Pcg32(51)
        val rows = 40
        val cols = 8
        val matrix = Array(rows) { DoubleArray(cols) { random.nextDouble() } }
        val truth = doubleArrayOf(1.0, 0.0, 2.0, 0.0, 0.5, 0.0, 0.0, 3.0)
        val rhs = DoubleArray(rows) { row -> (0 until cols).sumOf { matrix[row][it] * truth[it] } }
        val solved = ConstrainedSolvers.nnls(matrix, rhs)
        for (j in 0 until cols) {
            assertEquals(truth[j], solved.solution[j], 1e-6, "coefficient $j")
        }
        assertTrue(solved.residualNorm < 1e-8)
    }

    @Test
    public fun bvlsRespectsBounds() {
        val a =
            arrayOf(
                doubleArrayOf(1.0, 0.0),
                doubleArrayOf(0.0, 1.0),
                doubleArrayOf(1.0, 1.0),
            )
        val b = doubleArrayOf(5.0, -3.0, 2.0)
        val result =
            ConstrainedSolvers.bvls(
                a,
                b,
                lower = doubleArrayOf(0.0, -1.0),
                upper = doubleArrayOf(2.0, 2.0),
            )
        assertTrue(result.solution[0] in 0.0..2.0)
        assertTrue(result.solution[1] in -1.0..2.0)
        assertEquals(2.0, result.solution[0], 1e-9)
        assertEquals(-1.0, result.solution[1], 1e-9)
    }

    @Test
    public fun isotonicRegressionPoolsViolators() {
        val fitted = ConstrainedSolvers.isotonic(doubleArrayOf(1.0, 3.0, 2.0, 4.0, 3.5))
        assertTrue((0 until fitted.size - 1).all { fitted[it] <= fitted[it + 1] })
        assertEquals(1.0, fitted[0], 1e-12)
        assertEquals(2.5, fitted[1], 1e-12)
        assertEquals(2.5, fitted[2], 1e-12)
        assertEquals(3.75, fitted[3], 1e-12)
        val decreasing = ConstrainedSolvers.isotonic(doubleArrayOf(3.0, 1.0, 2.0), increasing = false)
        assertTrue((0 until decreasing.size - 1).all { decreasing[it] >= decreasing[it + 1] })
    }

    @Test
    public fun ridgeLassoAndRobustRegression() {
        val random = Pcg32(61)
        val rows = 60
        val a = Array(rows) { doubleArrayOf(1.0, random.nextDouble() * 4.0 - 2.0) }
        val b = DoubleArray(rows) { 3.0 + 2.0 * a[it][1] }
        val ridge = ConstrainedSolvers.ridge(a, b, lambda = 1e-8)
        assertEquals(3.0, ridge.solution[0], 1e-5)
        assertEquals(2.0, ridge.solution[1], 1e-5)

        // Lasso recovers sparsity.
        val cols = 6
        val design = Array(80) { DoubleArray(cols) { random.nextDouble() * 2.0 - 1.0 } }
        val sparseTruth = doubleArrayOf(2.0, 0.0, 0.0, -1.5, 0.0, 0.0)
        val response = DoubleArray(80) { row -> (0 until cols).sumOf { design[row][it] * sparseTruth[it] } }
        val lasso = ConstrainedSolvers.lasso(design, response, lambda = 0.5)
        assertTrue(abs(lasso.solution[1]) < 0.05 && abs(lasso.solution[2]) < 0.05)
        assertTrue(abs(lasso.solution[0] - 2.0) < 0.2)

        // Robust fit ignores gross outliers that wreck ordinary LS.
        val contaminated = b.copyOf()
        for (i in 0 until rows step 7) contaminated[i] += 40.0
        val robust = RobustRegression.fit(a, contaminated, RobustLoss.HUBER)
        val plain = ConstrainedSolvers.ridge(a, contaminated, 1e-9)
        assertTrue(abs(robust.solution[1] - 2.0) < abs(plain.solution[1] - 2.0))
        assertTrue(abs(robust.solution[1] - 2.0) < 0.15, "robust slope ${robust.solution[1]}")
        val tukey = RobustRegression.fit(a, contaminated, RobustLoss.TUKEY_BISQUARE, tuning = 4.685)
        assertTrue(abs(tukey.solution[1] - 2.0) < 0.15)
    }

    @Test
    public fun totalLeastSquaresAndRansac() {
        val points =
            (0..20).map { i ->
                val x = i * 0.5
                PointD(x, 2.0 * x + 1.0)
            }
        val (slope, intercept) = RobustRegression.totalLeastSquaresLine(points)
        assertEquals(2.0, slope, 1e-9)
        assertEquals(1.0, intercept, 1e-9)

        val random = Pcg32(71)
        val rows = 100
        val a = Array(rows) { doubleArrayOf(1.0, random.nextDouble() * 10.0) }
        val b =
            DoubleArray(rows) { row ->
                val clean = 1.0 + 0.5 * a[row][1]
                if (row % 4 == 0) clean + 25.0 else clean + (random.nextDouble() - 0.5) * 0.02
            }
        val ransac = Ransac.fitLinear(a, b, threshold = 0.1, seed = 123)
        assertEquals(0.5, ransac.coefficients[1], 0.02)
        assertEquals(1.0, ransac.coefficients[0], 0.05)
        assertTrue(ransac.inlierCount >= 70, "inliers ${ransac.inlierCount}")
        val again = Ransac.fitLinear(a, b, threshold = 0.1, seed = 123)
        assertTrue(ransac.coefficients.contentEquals(again.coefficients), "RANSAC must be deterministic")
        // cos/sin referenced to keep imports honest in spectral tests above.
        assertTrue(abs(cos(0.0) - 1.0) < 1e-12)
    }
}
