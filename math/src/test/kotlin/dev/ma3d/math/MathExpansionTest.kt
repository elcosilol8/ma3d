package dev.ma3d.math

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LinearAlgebraTest {
    @Test fun `solve linear system`() {
        val a =
            Matrix.ofRows(
                listOf(
                    doubleArrayOf(2.0, 1.0, -1.0),
                    doubleArrayOf(-3.0, -1.0, 2.0),
                    doubleArrayOf(-2.0, 1.0, 2.0),
                ),
            )
        val x = a.solve(VectorN.of(8.0, -11.0, -3.0))
        assertTrue(abs(x[0] - 2.0) < 1e-9, "x0=${x[0]}")
        assertTrue(abs(x[1] - 3.0) < 1e-9)
        assertTrue(abs(x[2] + 1.0) < 1e-9)
    }

    @Test fun `inverse times original is identity`() {
        val a =
            Matrix.ofRows(
                listOf(
                    doubleArrayOf(4.0, 7.0),
                    doubleArrayOf(2.0, 6.0),
                ),
            )
        val product = a * a.inverse()
        assertTrue(abs(product[0, 0] - 1.0) < 1e-10)
        assertTrue(abs(product[0, 1]) < 1e-10)
        assertTrue(abs(product[1, 1] - 1.0) < 1e-10)
        assertTrue(abs(a.determinant() - 10.0) < 1e-9)
    }

    @Test fun `qr reconstructs and q is orthogonal`() {
        val a =
            Matrix.ofRows(
                listOf(
                    doubleArrayOf(12.0, -51.0, 4.0),
                    doubleArrayOf(6.0, 167.0, -68.0),
                    doubleArrayOf(-4.0, 24.0, -41.0),
                ),
            )
        val qr = a.qr()
        val reconstructed = qr.q * qr.r
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                assertTrue(abs(reconstructed[r, c] - a[r, c]) < 1e-8, "($r,$c)")
            }
        }
        val qtq = qr.q.transpose() * qr.q
        assertTrue(abs(qtq[0, 0] - 1.0) < 1e-10)
        assertTrue(abs(qtq[0, 1]) < 1e-10)
    }

    @Test fun `least squares fits line`() {
        val design =
            Matrix.ofRows(
                listOf(
                    doubleArrayOf(1.0, 0.0),
                    doubleArrayOf(1.0, 1.0),
                    doubleArrayOf(1.0, 2.0),
                    doubleArrayOf(1.0, 3.0),
                ),
            )
        val solution = design.leastSquares(VectorN.of(1.0, 3.0, 5.0, 7.0))
        assertTrue(abs(solution[0] - 1.0) < 1e-9)
        assertTrue(abs(solution[1] - 2.0) < 1e-9)
    }

    @Test fun `cholesky and positive definiteness`() {
        val a =
            Matrix.ofRows(
                listOf(
                    doubleArrayOf(4.0, 12.0, -16.0),
                    doubleArrayOf(12.0, 37.0, -43.0),
                    doubleArrayOf(-16.0, -43.0, 98.0),
                ),
            )
        val l = a.cholesky()
        val reconstructed = l * l.transpose()
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                assertTrue(abs(reconstructed[r, c] - a[r, c]) < 1e-8)
            }
        }
        assertTrue(a.isPositiveDefinite())
        assertTrue(!Matrix.ofRows(listOf(doubleArrayOf(1.0, 2.0), doubleArrayOf(2.0, 1.0))).isPositiveDefinite())
    }

    @Test fun `symmetric eigen decomposition`() {
        val a =
            Matrix.ofRows(
                listOf(
                    doubleArrayOf(2.0, 1.0),
                    doubleArrayOf(1.0, 2.0),
                ),
            )
        val eigen = a.symmetricEigen()
        assertTrue(abs(eigen.values[0] - 3.0) < 1e-10)
        assertTrue(abs(eigen.values[1] - 1.0) < 1e-10)
        val v0 = eigen.vectors.column(0)
        val av = a * v0
        assertTrue(abs(av[0] - 3.0 * v0[0]) < 1e-9)
        assertTrue(abs(av[1] - 3.0 * v0[1]) < 1e-9)
    }

    @Test fun `svd reconstructs rectangular matrix`() {
        val a =
            Matrix.ofRows(
                listOf(
                    doubleArrayOf(1.0, 2.0, 3.0),
                    doubleArrayOf(4.0, 5.0, 6.0),
                ),
            )
        val svd = a.svd()
        val reconstructed = svd.reconstruct()
        for (r in 0 until 2) {
            for (c in 0 until 3) {
                assertTrue(abs(reconstructed[r, c] - a[r, c]) < 1e-9, "($r,$c)")
            }
        }
        assertTrue(svd.singularValues[0] >= svd.singularValues[1])
        assertEquals(2, a.rank())
    }

    @Test fun `pseudoinverse solves underdetermined`() {
        val a = Matrix.ofRows(listOf(doubleArrayOf(1.0, 1.0)))
        val x = a.pseudoinverse() * VectorN.of(2.0)
        assertTrue(abs(x[0] - 1.0) < 1e-9)
        assertTrue(abs(x[1] - 1.0) < 1e-9)
    }

    @Test fun `iterative solvers converge`() {
        val a =
            Matrix.ofRows(
                listOf(
                    doubleArrayOf(4.0, 1.0),
                    doubleArrayOf(1.0, 3.0),
                ),
            )
        val rhs = VectorN.of(1.0, 2.0)
        val expected = a.solve(rhs)
        val cg = IterativeSolvers.conjugateGradient({ a * it }, rhs)
        assertTrue(abs(cg[0] - expected[0]) < 1e-8)
        val gs = IterativeSolvers.gaussSeidel(a, rhs)
        assertTrue(abs(gs[0] - expected[0]) < 1e-8)
        val jacobi = IterativeSolvers.jacobi(a, rhs)
        assertTrue(abs(jacobi[1] - expected[1]) < 1e-8)
        val (value, _) = IterativeSolvers.powerIteration({ a * it }, 2)
        assertTrue(value > 4.6 && value < 4.7, "dominant eigenvalue $value")
    }

    @Test fun `singular matrix rejected`() {
        val singular =
            Matrix.ofRows(
                listOf(doubleArrayOf(1.0, 2.0), doubleArrayOf(2.0, 4.0)),
            )
        assertFailsWith<IllegalArgumentException> { singular.solve(VectorN.of(1.0, 2.0)) }
        assertTrue(abs(singular.determinant()) < 1e-12)
    }
}

class GeometryTest {
    @Test fun `convex hull of square with interior points`() {
        val points =
            listOf(
                Vec2(0f, 0f),
                Vec2(1f, 0f),
                Vec2(1f, 1f),
                Vec2(0f, 1f),
                Vec2(0.5f, 0.5f),
                Vec2(0.2f, 0.8f),
            )
        val hull = Polygon.convexHull(points)
        assertEquals(4, hull.size)
        assertTrue(abs(Polygon.area(hull) - 1f) < 1e-6f)
        assertTrue(Polygon.isCounterClockwise(hull))
    }

    @Test fun `polygon area centroid contains`() {
        val square = listOf(Vec2(0f, 0f), Vec2(2f, 0f), Vec2(2f, 2f), Vec2(0f, 2f))
        assertTrue(abs(Polygon.area(square) - 4f) < 1e-6f)
        val centroid = Polygon.centroid(square)
        assertTrue(abs(centroid.x - 1f) < 1e-6f && abs(centroid.y - 1f) < 1e-6f)
        assertTrue(Polygon.contains(square, Vec2(1f, 1f)))
        assertTrue(!Polygon.contains(square, Vec2(3f, 1f)))
        assertTrue(Polygon.isConvex(square))
    }

    @Test fun `ear clipping triangulation area matches`() {
        val concave =
            listOf(
                Vec2(0f, 0f),
                Vec2(3f, 0f),
                Vec2(3f, 3f),
                Vec2(1.5f, 1.5f),
                Vec2(0f, 3f),
            )
        val triangles = Polygon.triangulate(concave)
        assertEquals(3, triangles.size)
        var area = 0f
        for ((a, b, c) in triangles) {
            area += abs(Vec2Ops.cross(concave[b] - concave[a], concave[c] - concave[a])) / 2f
        }
        assertTrue(abs(area - Polygon.area(concave)) < 1e-5f, "$area vs ${Polygon.area(concave)}")
    }

    @Test fun `delaunay triangulation covers hull`() {
        val points =
            listOf(
                Vec2(0f, 0f),
                Vec2(2f, 0f),
                Vec2(2f, 2f),
                Vec2(0f, 2f),
                Vec2(1f, 1f),
            )
        val triangles = Polygon.delaunay(points)
        assertTrue(triangles.isNotEmpty())
        var area = 0f
        for ((a, b, c) in triangles) {
            area += abs(Vec2Ops.cross(points[b] - points[a], points[c] - points[a])) / 2f
        }
        assertTrue(abs(area - 4f) < 1e-4f, "delaunay area $area")
    }

    @Test fun `ray intersections`() {
        val ray = Ray3(Vec3(0f, 0f, 5f), Vec3(0f, 0f, -1f))
        val sphereHit = Intersections.raySphere(ray, Sphere(Vec3.ZERO, 1f))
        assertTrue(sphereHit != null && abs(sphereHit - 4f) < 1e-6f)
        val boxHit =
            Intersections.rayAabb(
                ray,
                Aabb3(Vec3(-1f, -1f, -1f), Vec3(1f, 1f, 1f)),
            )
        assertTrue(boxHit != null && abs(boxHit - 4f) < 1e-6f)
        val planeHit =
            Intersections.rayPlane(
                ray,
                Plane.fromPointNormal(Vec3.ZERO, Vec3.UNIT_Z),
            )
        assertTrue(planeHit != null && abs(planeHit - 5f) < 1e-6f)
        val triangleHit =
            Intersections.rayTriangle(
                ray,
                Vec3(-1f, -1f, 0f),
                Vec3(1f, -1f, 0f),
                Vec3(0f, 1f, 0f),
            )
        assertTrue(triangleHit != null && abs(triangleHit.first - 5f) < 1e-6f)
        assertTrue(Intersections.raySphere(ray, Sphere(Vec3(5f, 0f, 0f), 1f)) == null)
    }

    @Test fun `segment intersections and distances`() {
        val crossing =
            Intersections.segmentSegment(
                Vec2(0f, 0f),
                Vec2(2f, 2f),
                Vec2(0f, 2f),
                Vec2(2f, 0f),
            )
        assertTrue(crossing != null && abs(crossing.x - 1f) < 1e-6f)
        assertTrue(
            abs(
                Intersections.distancePointSegment(
                    Vec2(1f, 1f),
                    Vec2(0f, 0f),
                    Vec2(2f, 0f),
                ) - 1f,
            ) < 1e-6f,
        )
        val (c1, c2, distance) =
            Intersections.segmentSegment3D(
                Vec3(0f, 0f, 0f),
                Vec3(2f, 0f, 0f),
                Vec3(1f, 1f, -1f),
                Vec3(1f, 1f, 1f),
            )
        assertTrue(abs(distance - 1f) < 1e-6f, "distance $distance $c1 $c2")
    }

    @Test fun `frustum culling`() {
        val projection = Mat4.perspective(1f, 1f, 0.1f, 100f)
        val frustum = Frustum.fromViewProjection(projection)
        assertTrue(frustum.containsPoint(Vec3(0f, 0f, -10f)))
        assertTrue(!frustum.containsPoint(Vec3(0f, 0f, 10f)))
        assertTrue(frustum.intersectsSphere(Sphere(Vec3(0f, 0f, -10f), 1f)))
        assertTrue(!frustum.intersectsSphere(Sphere(Vec3(100f, 0f, -10f), 1f)))
        assertTrue(
            frustum.intersectsAabb(Aabb3(Vec3(-1f, -1f, -11f), Vec3(1f, 1f, -9f))),
        )
    }

    @Test fun `bounding sphere contains points`() {
        val points =
            listOf(
                Vec3(1f, 0f, 0f),
                Vec3(-1f, 0f, 0f),
                Vec3(0f, 2f, 0f),
                Vec3(0f, 0f, 0.5f),
            )
        val sphere = Sphere.bounding(points)
        for (point in points) {
            assertTrue(sphere.center.distanceTo(point) <= sphere.radius + 1e-5f)
        }
    }

    @Test fun `clip convex polygon`() {
        val subject = listOf(Vec2(-1f, -1f), Vec2(2f, -1f), Vec2(2f, 2f), Vec2(-1f, 2f))
        val clip = listOf(Vec2(0f, 0f), Vec2(1f, 0f), Vec2(1f, 1f), Vec2(0f, 1f))
        val clipped = Polygon.clipConvex(subject, clip)
        assertTrue(abs(Polygon.area(clipped) - 1f) < 1e-5f)
    }

    @Test fun `circle intersections`() {
        val a = Circle(Vec2(0f, 0f), 1f)
        val b = Circle(Vec2(1f, 0f), 1f)
        val points = a.outlineIntersections(b)
        assertEquals(2, points.size)
        for (point in points) {
            assertTrue(abs(point.distanceTo(a.center) - 1f) < 1e-5f)
            assertTrue(abs(point.distanceTo(b.center) - 1f) < 1e-5f)
        }
    }
}

class SplinesTest {
    @Test fun `bezier endpoints and midpoint`() {
        val curve =
            BezierCurve.cubic(
                Vec3.ZERO,
                Vec3(0f, 1f, 0f),
                Vec3(1f, 1f, 0f),
                Vec3(1f, 0f, 0f),
            )
        assertEquals(Vec3.ZERO, curve.evaluate(0f))
        assertEquals(Vec3(1f, 0f, 0f), curve.evaluate(1f))
        val mid = curve.evaluate(0.5f)
        assertTrue(abs(mid.x - 0.5f) < 1e-6f)
        assertTrue(abs(mid.y - 0.75f) < 1e-6f)
        val (left, right) = curve.split(0.5f)
        assertTrue(left.evaluate(1f).distanceTo(mid) < 1e-6f)
        assertTrue(right.evaluate(0f).distanceTo(mid) < 1e-6f)
        assertTrue(curve.length() > 1f)
    }

    @Test fun `catmull rom passes through points`() {
        val points =
            listOf(
                Vec3(0f, 0f, 0f),
                Vec3(1f, 1f, 0f),
                Vec3(2f, 0f, 0f),
                Vec3(3f, 1f, 0f),
            )
        val spline = CatmullRomSpline(points)
        for (i in points.indices) {
            val t = i.toFloat() / (points.size - 1)
            assertTrue(spline.evaluate(t).distanceTo(points[i]) < 1e-5f, "point $i")
        }
    }

    @Test fun `bspline endpoints and partition of unity`() {
        val spline =
            BSpline(
                listOf(
                    Vec3(0f, 0f, 0f),
                    Vec3(1f, 2f, 0f),
                    Vec3(2f, 2f, 0f),
                    Vec3(3f, 0f, 0f),
                    Vec3(4f, 1f, 0f),
                ),
            )
        assertTrue(spline.evaluate(0f).distanceTo(Vec3.ZERO) < 1e-5f)
        assertTrue(spline.evaluate(1f).distanceTo(Vec3(4f, 1f, 0f)) < 1e-5f)
        val mid = spline.evaluate(0.5f)
        assertTrue(mid.x in 0f..4f && mid.y in 0f..2f)
    }

    @Test fun `natural cubic spline interpolates`() {
        val spline =
            NaturalCubicSpline(
                doubleArrayOf(0.0, 1.0, 2.0, 3.0),
                doubleArrayOf(0.0, 1.0, 8.0, 27.0),
            )
        assertTrue(abs(spline.evaluate(1.0) - 1.0) < 1e-9)
        assertTrue(abs(spline.evaluate(2.0) - 8.0) < 1e-9)
        assertTrue(spline.evaluate(1.5) in 2.0..5.0)
    }

    @Test fun `arc length reparameterization is uniform`() {
        val curve =
            BezierCurve.cubic(
                Vec3.ZERO,
                Vec3(0f, 3f, 0f),
                Vec3(3f, 3f, 0f),
                Vec3(3f, 0f, 0f),
            )
        val arcLength = ArcLengthCurve({ curve.evaluate(it) })
        val samples = arcLength.resample(9)
        val distances =
            (0 until samples.size - 1).map {
                samples[it].distanceTo(samples[it + 1])
            }
        val mean = distances.average()
        for (distance in distances) {
            assertTrue(abs(distance - mean) < mean * 0.15, "spacing $distance vs $mean")
        }
    }

    @Test fun `combinatorics values`() {
        assertEquals(120L, Combinatorics.factorial(5))
        assertEquals(10L, Combinatorics.binomial(5, 2))
        assertEquals(55L, Combinatorics.fibonacci(10))
        assertEquals(6L, Combinatorics.gcd(48, 18))
        assertEquals(144L, Combinatorics.lcm(48, 18))
        assertEquals(listOf(2, 3, 5, 7, 11, 13), Combinatorics.primesUpTo(14))
        assertTrue(Combinatorics.isPrime(97))
        assertTrue(!Combinatorics.isPrime(91))
        assertEquals(3L, Combinatorics.modInverse(7, 10))
        assertEquals(24L, Combinatorics.modPow(2, 10, 1000))
        assertEquals(10, Combinatorics.combinations(listOf(1, 2, 3, 4, 5), 2).size)
    }
}

class NoiseTest {
    @Test fun `rng is deterministic and bounded`() {
        val a = Xoshiro256(42L)
        val b = Xoshiro256(42L)
        repeat(100) {
            assertEquals(a.nextLong(), b.nextLong())
        }
        val rng = SplitMix64(7L)
        repeat(1000) {
            val value = rng.nextInt(10)
            assertTrue(value in 0 until 10)
            val double = rng.nextDouble()
            assertTrue(double in 0.0..1.0)
        }
        val pcgA = Pcg32(123L)
        val pcgB = Pcg32(123L)
        repeat(50) { assertEquals(pcgA.nextInt(), pcgB.nextInt()) }
    }

    @Test fun `perlin noise is deterministic continuous bounded`() {
        val noise = PerlinNoise(99L)
        assertEquals(noise.noise2(1.5f, 2.5f), PerlinNoise(99L).noise2(1.5f, 2.5f))
        var maxAbs = 0f
        for (x in 0 until 50) {
            for (y in 0 until 50) {
                val value = noise.noise2(x * 0.37f, y * 0.41f)
                maxAbs = maxOf(maxAbs, abs(value))
            }
        }
        assertTrue(maxAbs <= 1.2f, "perlin max $maxAbs")
        val jump = abs(noise.noise2(1.0f, 1.0f) - noise.noise2(1.001f, 1.0f))
        assertTrue(jump < 0.01f, "continuity jump $jump")
        assertTrue(abs(noise.fbm2(0.5f, 0.5f)) <= 1.2f)
        assertTrue(noise.ridged2(0.5f, 0.5f) in 0f..1.5f)
        assertTrue(abs(noise.noise3(1f, 2f, 3f)) <= 1.5f)
    }

    @Test fun `simplex and value and cellular noise`() {
        val simplex = SimplexNoise(5L)
        assertEquals(simplex.noise2(0.3f, 0.7f), SimplexNoise(5L).noise2(0.3f, 0.7f))
        var maxAbs = 0f
        for (i in 0 until 200) {
            maxAbs = maxOf(maxAbs, abs(simplex.noise2(i * 0.13f, i * 0.29f)))
            maxAbs = maxOf(maxAbs, abs(simplex.noise3(i * 0.11f, i * 0.17f, i * 0.23f)))
        }
        assertTrue(maxAbs <= 1.2f, "simplex max $maxAbs")
        val value = ValueNoise(3L)
        for (i in 0 until 100) {
            val sample = value.noise2(i * 0.31f, i * 0.47f)
            assertTrue(sample in 0f..1f)
        }
        val cellular = CellularNoise(11L)
        val (f1, f2) = cellular.distances2(2.5f, 3.5f)
        assertTrue(f1 <= f2)
        assertTrue(cellular.edge(2.5f, 3.5f) >= 0f)
    }
}

class SignalTest {
    @Test fun `fft of cosine peaks at its bin`() {
        val n = 64
        val samples = DoubleArray(n) { cos(2.0 * PI * 4 * it / n) }
        val spectrum = Fourier.fftReal(samples)
        assertTrue(abs(spectrum[4].magnitude() - n / 2.0) < 1e-8)
        assertTrue(spectrum[5].magnitude() < 1e-8)
        val roundTrip = Fourier.ifft(spectrum)
        for (i in 0 until n) {
            assertTrue(abs(roundTrip[i].re - samples[i]) < 1e-9)
        }
        assertTrue(abs(Fourier.dominantFrequency(samples, 640.0) - 40.0) < 1e-9)
    }

    @Test fun `convolution matches direct`() {
        val a = doubleArrayOf(1.0, 2.0, 3.0)
        val b = doubleArrayOf(0.5, 0.25)
        val fast = Fourier.convolve(a, b)
        val direct = Fourier.convolveDirect(a, b)
        assertEquals(direct.size, fast.size)
        for (i in direct.indices) {
            assertTrue(abs(fast[i] - direct[i]) < 1e-9)
        }
    }

    @Test fun `dct round trip`() {
        val input = doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0)
        val roundTrip = Fourier.dct3(Fourier.dct2(input))
        for (i in input.indices) {
            assertTrue(abs(roundTrip[i] - input[i]) < 1e-9, "index $i")
        }
    }

    @Test fun `biquad lowpass attenuates high frequencies`() {
        val filter = Biquad.design(BiquadKind.LOW_PASS, 1000.0, 48000.0)
        assertTrue(filter.magnitudeAt(100.0, 48000.0) > 0.9)
        assertTrue(filter.magnitudeAt(10000.0, 48000.0) < 0.1)
        val step = filter.processBlock(DoubleArray(1000) { 1.0 })
        assertTrue(abs(step[999] - 1.0) < 0.01)
    }

    @Test fun `fir lowpass sums to one and windows peak center`() {
        val coefficients = FirFilter.lowPass(1000.0, 8000.0, 31)
        assertTrue(abs(coefficients.sum() - 1.0) < 1e-9)
        val hann = Windows.coefficients(WindowKind.HANN, 33)
        assertTrue(abs(hann[16] - 1.0) < 1e-12)
        assertTrue(abs(hann[0]) < 1e-12)
        val smoothed = FirFilter.movingAverage(doubleArrayOf(0.0, 10.0, 0.0), 3)
        assertTrue(abs(smoothed[2] - 10.0 / 3.0) < 1e-9)
    }

    @Test fun `complex arithmetic`() {
        val z = Complex(3.0, 4.0)
        assertTrue(abs(z.magnitude() - 5.0) < 1e-12)
        val product = z * z.conjugate()
        assertTrue(abs(product.re - 25.0) < 1e-12 && abs(product.im) < 1e-12)
        val root = Complex(-1.0, 0.0).sqrt()
        assertTrue(abs(root.im - 1.0) < 1e-12)
    }
}

class StatisticsTest {
    @Test fun `descriptive statistics`() {
        val data = doubleArrayOf(2.0, 4.0, 4.0, 4.0, 5.0, 5.0, 7.0, 9.0)
        assertTrue(abs(Statistics.mean(data) - 5.0) < 1e-12)
        assertTrue(abs(Statistics.standardDeviation(data) - 2.0) < 1e-12)
        assertTrue(abs(Statistics.median(data) - 4.5) < 1e-12)
        assertTrue(abs(Statistics.percentile(data, 25.0) - 4.0) < 1e-12)
        val running = RunningStats()
        running.addAll(data)
        assertTrue(abs(running.mean - 5.0) < 1e-12)
        assertTrue(abs(running.variance - 4.0) < 1e-12)
    }

    @Test fun `correlation and regression`() {
        val x = doubleArrayOf(1.0, 2.0, 3.0, 4.0)
        val y = doubleArrayOf(2.0, 4.0, 6.0, 8.0)
        assertTrue(abs(Statistics.correlation(x, y) - 1.0) < 1e-12)
        val fit = Regression.linear(x, y)
        assertTrue(abs(fit.slope - 2.0) < 1e-12)
        assertTrue(abs(fit.rSquared - 1.0) < 1e-12)
        val coefficients =
            Regression.polynomial(
                doubleArrayOf(0.0, 1.0, 2.0, 3.0),
                doubleArrayOf(1.0, 2.0, 5.0, 10.0),
                degree = 2,
            )
        assertTrue(abs(coefficients[0] - 1.0) < 1e-8)
        assertTrue(abs(coefficients[2] - 1.0) < 1e-8)
    }

    @Test fun `distributions known values`() {
        assertTrue(abs(Distributions.normalCdf(0.0) - 0.5) < 1e-7)
        assertTrue(abs(Distributions.normalCdf(1.96) - 0.975) < 1e-3)
        assertTrue(abs(Distributions.normalQuantile(0.975) - 1.96) < 1e-3)
        assertTrue(abs(Distributions.poissonPmf(0, 1.0) - exp(-1.0)) < 1e-12)
        assertTrue(abs(Distributions.binomialPmf(2, 4, 0.5) - 0.375) < 1e-12)
        assertTrue(abs(Distributions.exponentialCdf(1.0, 1.0) - (1.0 - exp(-1.0))) < 1e-12)
        assertTrue(abs(SpecialFunctions.gamma(5.0) - 24.0) < 1e-9)
        assertTrue(abs(SpecialFunctions.erf(0.0)) < 1e-12)
        assertTrue(abs(SpecialFunctions.beta(2.0, 2.0) - 1.0 / 6.0) < 1e-12)
    }

    @Test fun `easing endpoints and monotonicity`() {
        for (kind in EaseKind.entries) {
            assertTrue(abs(Easing.apply(kind, 0.0)) < 1e-9, "$kind at 0")
            assertTrue(abs(Easing.apply(kind, 1.0) - 1.0) < 1e-9, "$kind at 1")
        }
        var previous = 0.0
        for (i in 0..20) {
            val value = Easing.apply(EaseKind.IN_OUT_CUBIC, i / 20.0)
            assertTrue(value >= previous)
            previous = value
        }
        assertTrue(abs(Easing.smoothstep(0.0, 1.0, 0.5) - 0.5) < 1e-12)
        assertTrue(abs(CubicBezierEasing.EASE.apply(0.5) - 0.8024) < 1e-3)
        assertTrue(abs(CubicBezierEasing.LINEAR.apply(0.37) - 0.37) < 1e-9)
    }

    @Test fun `color conversions round trip`() {
        val color = Color.fromHex("#3A7BD5")
        assertEquals("#3A7BD5", color.toHexString())
        val lab = color.toLab()
        val backFromLab = Color.fromLab(lab)
        assertTrue(abs(backFromLab.r - color.r) < 1e-4f)
        val oklab = color.toOklab()
        val backFromOklab = Color.fromOklab(oklab)
        assertTrue(abs(backFromOklab.g - color.g) < 1e-4f)
        val hsv = Color.RED.toHsv()
        assertTrue(abs(hsv.h) < 1e-4f && abs(hsv.s - 1f) < 1e-4f)
        assertTrue(ColorSpaces.deltaE2000(lab, lab) < 1e-6f)
        val gradient = ColorGradient.twoColor(Color.BLACK, Color.WHITE)
        val mid = gradient.sample(0.5f)
        assertTrue(abs(mid.r - 0.5f) < 1e-6f)
        val kelvin = Color.fromKelvin(6500f)
        assertTrue(kelvin.r > 0.5f && kelvin.b > 0.5f)
    }
}

class OdeOptimizeTest {
    @Test fun `rk4 solves exponential decay`() {
        val derivative = OdeFunction { _, y -> doubleArrayOf(-y[0]) }
        val trajectory = Ode.integrateFixed(derivative, 0.0, doubleArrayOf(1.0), 0.01, 100)
        val final = trajectory[trajectory.size - 1][0]
        assertTrue(abs(final - exp(-1.0)) < 1e-7, "final $final")
    }

    @Test fun `adaptive rk45 harmonic oscillator conserves energy`() {
        val oscillator = OdeFunction { _, y -> doubleArrayOf(y[1], -y[0]) }
        val result =
            Ode.integrateAdaptive(
                oscillator,
                0.0,
                2.0 * PI,
                doubleArrayOf(1.0, 0.0),
                tolerance = 1e-10,
            )
        assertTrue(abs(result.y[0] - 1.0) < 1e-7, "x=${result.y[0]}")
        assertTrue(abs(result.y[1]) < 1e-7)
        assertTrue(result.acceptedSteps > 0)
    }

    @Test fun `verlet orbit stays bounded`() {
        val state = VerletState(doubleArrayOf(1.0, 0.0), doubleArrayOf(0.0, 1.0))
        repeat(628) {
            SecondOrderIntegrators.velocityVerlet(state, 0.0, 0.01) { _, position, _ ->
                val r = sqrt(position[0] * position[0] + position[1] * position[1])
                doubleArrayOf(-position[0] / (r * r * r), -position[1] / (r * r * r))
            }
        }
        val radius =
            sqrt(
                state.position[0] * state.position[0] + state.position[1] * state.position[1],
            )
        assertTrue(abs(radius - 1.0) < 0.01, "radius $radius")
    }

    @Test fun `optimizers find rosenbrock and quadratic minima`() {
        val quadratic = { x: DoubleArray -> (x[0] - 3.0) * (x[0] - 3.0) + (x[1] + 1.0) * (x[1] + 1.0) }
        val gd = Optimize.gradientDescent(quadratic, doubleArrayOf(0.0, 0.0))
        assertTrue(abs(gd.point[0] - 3.0) < 1e-6)
        assertTrue(abs(gd.point[1] + 1.0) < 1e-6)
        val rosenbrock = { x: DoubleArray ->
            (1.0 - x[0]) * (1.0 - x[0]) + 100.0 * (x[1] - x[0] * x[0]) * (x[1] - x[0] * x[0])
        }
        val nm = Optimize.nelderMead(rosenbrock, doubleArrayOf(-1.0, 1.0), maxIterations = 2000)
        assertTrue(nm.value < 1e-6, "rosenbrock value ${nm.value} at ${nm.point.toList()}")
        val adam = Optimize.adam(quadratic, doubleArrayOf(0.0, 0.0), maxIterations = 2000)
        assertTrue(abs(adam.point[0] - 3.0) < 0.05)
        val (xMin, fMin) = Optimize.goldenSection({ (it - 2.0) * (it - 2.0) }, 0.0, 5.0)
        assertTrue(abs(xMin - 2.0) < 1e-9 && fMin < 1e-18)
        val annealed =
            Optimize.simulatedAnnealing(
                quadratic,
                doubleArrayOf(10.0, 10.0),
                iterations = 5000,
            )
        assertTrue(annealed.value < 1.0, "annealed ${annealed.value}")
    }

    @Test fun `root finding methods agree`() {
        val f = { x: Double -> x * x - 2.0 }
        val expected = sqrt(2.0)
        assertTrue(abs(RootFinding.bisection(f, 0.0, 2.0) - expected) < 1e-10)
        assertTrue(abs(RootFinding.brent(f, 0.0, 2.0) - expected) < 1e-10)
        assertTrue(abs(RootFinding.newton(f, { 2.0 * it }, 1.0) - expected) < 1e-12)
        assertTrue(abs(RootFinding.secant(f, 1.0, 2.0) - expected) < 1e-10)
        assertTrue(abs(RootFinding.fixedPoint({ cos(it) }, 0.5) - 0.7390851332) < 1e-9)
    }

    @Test fun `polynomial roots and calculus`() {
        val polynomial = Polynomial.fromRoots(doubleArrayOf(1.0, 2.0, 3.0))
        assertTrue(abs(polynomial.evaluate(2.0)) < 1e-12)
        val roots = polynomial.realRoots(-10.0, 10.0)
        assertEquals(3, roots.size)
        assertTrue(abs(roots[0] - 1.0) < 1e-8)
        val complexRoots = Polynomial.of(1.0, 0.0, 1.0).complexRoots()
        assertEquals(2, complexRoots.size)
        assertTrue(complexRoots.all { abs(abs(it.im) - 1.0) < 1e-8 })
        val integral = Polynomial.of(0.0, 1.0).definiteIntegral(0.0, 1.0)
        assertTrue(abs(integral - 0.5) < 1e-12)
    }

    @Test fun `interpolation and quadrature and dual numbers`() {
        val barycentric =
            Interpolation.Barycentric(
                doubleArrayOf(0.0, 1.0, 2.0),
                doubleArrayOf(0.0, 1.0, 4.0),
            )
        assertTrue(abs(barycentric.evaluate(1.5) - 2.25) < 1e-12)
        val integral = Quadrature.adaptiveSimpson({ sin(it) }, 0.0, PI)
        assertTrue(abs(integral - 2.0) < 1e-10)
        val gauss = Quadrature.gaussLegendre5({ it * it * it }, 0.0, 1.0)
        assertTrue(abs(gauss - 0.25) < 1e-12)
        val (value, derivative) =
            Dual.evaluateWithDerivative(
                { x -> x * x * x + x.sin() },
                2.0,
            )
        assertTrue(abs(value - (8.0 + sin(2.0))) < 1e-12)
        assertTrue(abs(derivative - (12.0 + cos(2.0))) < 1e-12)
        val interval = Interval(1.0, 2.0) * Interval(3.0, 4.0)
        assertEquals(Interval(3.0, 8.0), interval)
    }
}

class TransformsSpatialTest {
    @Test fun `mat3 inverse and quat conversions`() {
        val rotation = Mat3.rotationY(0.7f) * Mat3.rotationX(-0.3f)
        val product = rotation * rotation.inverse()
        assertTrue(abs(product[0, 0] - 1f) < 1e-5f)
        assertTrue(abs(product[0, 1]) < 1e-5f)
        val quat = QuatOps.fromMat3(rotation)
        val back = Mat3.fromQuat(quat)
        for (r in 0..2) {
            for (c in 0..2) {
                assertTrue(abs(back[r, c] - rotation[r, c]) < 1e-5f, "($r,$c)")
            }
        }
        val euler = QuatOps.fromEulerYawPitchRoll(0.5f, 0.2f, -0.1f)
        val (yaw, pitch, roll) = QuatOps.toEulerYawPitchRoll(euler)
        assertTrue(abs(yaw - 0.5f) < 1e-5f)
        assertTrue(abs(pitch - 0.2f) < 1e-5f)
        assertTrue(abs(roll + 0.1f) < 1e-5f)
    }

    @Test fun `look rotation faces forward`() {
        val quat = QuatOps.lookRotation(Vec3(1f, 0f, 0f))
        val forward = quat.rotate(Vec3(0f, 0f, -1f))
        assertTrue(forward.distanceTo(Vec3.UNIT_X) < 1e-5f, "forward $forward")
        val fromTo = QuatOps.fromToRotation(Vec3.UNIT_X, Vec3.UNIT_Y)
        assertTrue(fromTo.rotate(Vec3.UNIT_X).distanceTo(Vec3.UNIT_Y) < 1e-5f)
    }

    @Test fun `mat4 inverse decompose lookat`() {
        val transform =
            Transform(
                position = Vec3(3f, -2f, 5f),
                rotation = Quat.axisAngle(Vec3.UNIT_Y, 0.9f),
                scale = Vec3(2f, 1f, 0.5f),
            )
        val matrix = transform.toMatrix()
        val product = matrix * Mat4Ops.inverse(matrix)
        assertTrue(abs(product[0, 0] - 1f) < 1e-4f)
        assertTrue(abs(product[1, 1] - 1f) < 1e-4f)
        assertTrue(abs(product[0, 3]) < 1e-4f)
        val decomposed = Mat4Ops.decompose(matrix)
        assertTrue(decomposed.position.distanceTo(transform.position) < 1e-4f)
        assertTrue(decomposed.scale.distanceTo(transform.scale) < 1e-4f)
        val view = Mat4Ops.lookAt(Vec3(0f, 0f, 5f), Vec3.ZERO, Vec3.UNIT_Y)
        val originInView = view.transformPoint(Vec3.ZERO)
        assertTrue(abs(originInView.z + 5f) < 1e-5f)
    }

    @Test fun `dual quaternion rigid transform`() {
        val transform =
            Transform(
                position = Vec3(1f, 2f, 3f),
                rotation = Quat.axisAngle(Vec3.UNIT_Z, 1.0f),
            )
        val dual = DualQuat.fromTransform(transform)
        val point = Vec3(0.5f, -1f, 2f)
        assertTrue(dual.transformPoint(point).distanceTo(transform.transformPoint(point)) < 1e-5f)
        val blended = DualQuat.IDENTITY.blend(dual, 0f)
        assertTrue(blended.transformPoint(point).distanceTo(point) < 1e-5f)
    }

    @Test fun `kd tree and spatial hash and bvh and quadtree`() {
        val points =
            listOf(
                Vec3(0f, 0f, 0f),
                Vec3(1f, 0f, 0f),
                Vec3(0f, 2f, 0f),
                Vec3(5f, 5f, 5f),
            )
        val tree = KdTree(points)
        assertEquals(1, tree.nearest(Vec3(0.9f, 0.1f, 0f)))
        assertEquals(2, tree.kNearest(Vec3.ZERO, 2).size)
        assertEquals(setOf(0, 1), tree.withinRadius(Vec3.ZERO, 1.1f).toSet())
        val grid = SpatialHashGrid(1f)
        points.forEachIndexed { index, point -> grid.insert(index, point) }
        assertEquals(setOf(0, 1), grid.queryRadius(Vec3.ZERO, 1.1f).toSet())
        val bvh =
            Bvh(
                listOf(
                    Aabb3(Vec3(-1f, -1f, -1f), Vec3(1f, 1f, 1f)),
                    Aabb3(Vec3(4f, 4f, 4f), Vec3(6f, 6f, 6f)),
                ),
            )
        val hit = bvh.raycast(Ray3(Vec3(0f, 0f, 5f), Vec3(0f, 0f, -1f)))
        assertTrue(hit != null && hit.first == 0 && abs(hit.second - 4f) < 1e-6f)
        val quadtree = Quadtree(Aabb2(Vec2(0f, 0f), Vec2(10f, 10f)), capacity = 2)
        for (i in 0 until 20) {
            quadtree.insert(i, Vec2(i % 10 + 0.5f, i / 10 + 0.5f))
        }
        assertEquals(20, quadtree.size)
        assertTrue(quadtree.queryRect(Aabb2(Vec2(0f, 0f), Vec2(5f, 5f))).isNotEmpty())
    }

    @Test fun `graph algorithms`() {
        val graph = WeightedGraph(5)
        graph.addEdge(0, 1, 1.0, bidirectional = true)
        graph.addEdge(1, 2, 2.0, bidirectional = true)
        graph.addEdge(0, 2, 4.0, bidirectional = true)
        graph.addEdge(2, 3, 1.0, bidirectional = true)
        graph.addEdge(3, 4, 1.0, bidirectional = true)
        val path = graph.shortestPath(0, 4)
        assertTrue(abs(path.distance - 5.0) < 1e-12)
        assertEquals(listOf(0, 1, 2, 3, 4), path.path)
        val astar = graph.aStar(0, 4) { 0.0 }
        assertTrue(abs(astar.distance - 5.0) < 1e-12)
        assertEquals(4, graph.minimumSpanningTree().size)
        val dag = WeightedGraph(3)
        dag.addEdge(0, 1, 1.0)
        dag.addEdge(1, 2, 1.0)
        assertEquals(listOf(0, 1, 2), dag.topologicalSort())
        val cyclic = WeightedGraph(2)
        cyclic.addEdge(0, 1, 1.0)
        cyclic.addEdge(1, 0, 1.0)
        assertTrue(cyclic.topologicalSort() == null)
        val disjoint = DisjointSet(5)
        disjoint.union(0, 1)
        disjoint.union(1, 2)
        assertTrue(disjoint.connected(0, 2))
        assertEquals(3, disjoint.componentCount)
    }
}
