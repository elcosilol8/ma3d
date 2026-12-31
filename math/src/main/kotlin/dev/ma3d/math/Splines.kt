package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.pow

/** Cubic Hermite segment between two points with explicit tangents. */
public data class HermiteSegment(
    public val p0: Vec3,
    public val p1: Vec3,
    public val m0: Vec3,
    public val m1: Vec3,
) {
    public fun evaluate(t: Float): Vec3 {
        val t2 = t * t
        val t3 = t2 * t
        val h00 = 2f * t3 - 3f * t2 + 1f
        val h10 = t3 - 2f * t2 + t
        val h01 = -2f * t3 + 3f * t2
        val h11 = t3 - t2
        return p0 * h00 + m0 * h10 + p1 * h01 + m1 * h11
    }

    public fun derivative(t: Float): Vec3 {
        val t2 = t * t
        val h00 = 6f * t2 - 6f * t
        val h10 = 3f * t2 - 4f * t + 1f
        val h01 = -6f * t2 + 6f * t
        val h11 = 3f * t2 - 2f * t
        return p0 * h00 + m0 * h10 + p1 * h01 + m1 * h11
    }

    public fun secondDerivative(t: Float): Vec3 {
        val h00 = 12f * t - 6f
        val h10 = 6f * t - 4f
        val h01 = -12f * t + 6f
        val h11 = 6f * t - 2f
        return p0 * h00 + m0 * h10 + p1 * h01 + m1 * h11
    }

    public fun length(samples: Int = 32): Float {
        require(samples >= 1) { "samples must be >= 1" }
        var total = 0f
        var previous = evaluate(0f)
        for (i in 1..samples) {
            val current = evaluate(i.toFloat() / samples)
            total += previous.distanceTo(current)
            previous = current
        }
        return total
    }
}

/** Bezier curve of arbitrary degree, evaluated by de Casteljau (numerically stable). */
public class BezierCurve(
    public val controlPoints: List<Vec3>,
) {
    init {
        require(controlPoints.size >= 2) { "BezierCurve needs at least 2 control points" }
    }

    public val degree: Int get() = controlPoints.size - 1

    public fun evaluate(t: Float): Vec3 {
        val work = controlPoints.toMutableList()
        val clamped = t.coerceIn(0f, 1f)
        for (level in 1 until work.size) {
            for (i in 0 until work.size - level) {
                work[i] = work[i].lerp(work[i + 1], clamped)
            }
        }
        return work[0]
    }

    public fun derivative(t: Float): Vec3 {
        if (degree == 0) return Vec3.ZERO
        val diffs = List(degree) { (controlPoints[it + 1] - controlPoints[it]) * degree.toFloat() }
        return BezierCurve(diffs).evaluate(t)
    }

    public fun secondDerivative(t: Float): Vec3 {
        if (degree < 2) return Vec3.ZERO
        val diffs =
            List(degree - 1) {
                (controlPoints[it + 2] - controlPoints[it + 1] * 2f + controlPoints[it]) *
                    (degree * (degree - 1)).toFloat()
            }
        return BezierCurve(diffs).evaluate(t)
    }

    public fun tangent(t: Float): Vec3 {
        val d = derivative(t)
        return if (d.lengthSquared() == 0f) Vec3.UNIT_X else d.normalized()
    }

    public fun curvature(t: Float): Float {
        val first = derivative(t)
        val second = secondDerivative(t)
        val speed = first.length()
        if (speed == 0f) return 0f
        return first.cross(second).length() / (speed * speed * speed)
    }

    /** Splits at [t] into (left, right) curves that join exactly at the split point. */
    public fun split(t: Float): Pair<BezierCurve, BezierCurve> {
        val clamped = t.coerceIn(0f, 1f)
        val left = mutableListOf<Vec3>()
        val right = mutableListOf<Vec3>()
        var level = controlPoints
        left.add(level[0])
        right.add(level[level.size - 1])
        while (level.size > 1) {
            level = List(level.size - 1) { level[it].lerp(level[it + 1], clamped) }
            left.add(level[0])
            right.add(level[level.size - 1])
        }
        return BezierCurve(left) to BezierCurve(right.asReversed())
    }

    /** Degree elevation: same curve, one more control point. */
    public fun elevateDegree(): BezierCurve {
        val n = degree
        val elevated = mutableListOf(controlPoints[0])
        for (i in 1..n) {
            val alpha = i.toFloat() / (n + 1)
            elevated.add(controlPoints[i - 1] * alpha + controlPoints[i] * (1f - alpha))
        }
        elevated.add(controlPoints[n])
        return BezierCurve(elevated)
    }

    public fun length(samples: Int = 64): Float {
        require(samples >= 1) { "samples must be >= 1" }
        var total = 0f
        var previous = evaluate(0f)
        for (i in 1..samples) {
            val current = evaluate(i.toFloat() / samples)
            total += previous.distanceTo(current)
            previous = current
        }
        return total
    }

    public fun bounds(): Aabb3 = Aabb3.ofPoints(controlPoints)

    public fun sample(count: Int): List<Vec3> {
        require(count >= 2) { "sample count must be >= 2" }
        return List(count) { evaluate(it.toFloat() / (count - 1)) }
    }

    public companion object {
        public fun cubic(
            p0: Vec3,
            p1: Vec3,
            p2: Vec3,
            p3: Vec3,
        ): BezierCurve = BezierCurve(listOf(p0, p1, p2, p3))

        public fun quadratic(
            p0: Vec3,
            p1: Vec3,
            p2: Vec3,
        ): BezierCurve = BezierCurve(listOf(p0, p1, p2))

        /** Bernstein basis value B(i, n, t), computed via the binomial coefficient. */
        public fun bernstein(
            i: Int,
            n: Int,
            t: Float,
        ): Float {
            require(i in 0..n) { "bernstein index out of range" }
            return Combinatorics.binomial(n, i).toFloat() *
                t.pow(i) * (1f - t).pow(n - i)
        }
    }
}

/** 2D Bezier (UI paths, easing curves). */
public class BezierCurve2(
    public val controlPoints: List<Vec2>,
) {
    init {
        require(controlPoints.size >= 2) { "BezierCurve2 needs at least 2 control points" }
    }

    public val degree: Int get() = controlPoints.size - 1

    public fun evaluate(t: Float): Vec2 {
        val work = controlPoints.toMutableList()
        val clamped = t.coerceIn(0f, 1f)
        for (level in 1 until work.size) {
            for (i in 0 until work.size - level) {
                work[i] = work[i].lerp(work[i + 1], clamped)
            }
        }
        return work[0]
    }

    public fun derivative(t: Float): Vec2 {
        val diffs = List(degree) { (controlPoints[it + 1] - controlPoints[it]) * degree.toFloat() }
        return if (diffs.size == 1) diffs[0] else BezierCurve2(diffs).evaluate(t)
    }

    public fun length(samples: Int = 64): Float {
        var total = 0f
        var previous = evaluate(0f)
        for (i in 1..samples) {
            val current = evaluate(i.toFloat() / samples)
            total += previous.distanceTo(current)
            previous = current
        }
        return total
    }
}

/**
 * Catmull-Rom spline through all control points. [tension] 0.5 is the classic
 * centripetal-free form; 0 gives straight segments through points.
 */
public class CatmullRomSpline(
    public val points: List<Vec3>,
    public val closed: Boolean = false,
    public val tension: Float = 0.5f,
) {
    init {
        require(points.size >= 2) { "CatmullRomSpline needs at least 2 points" }
        require(!closed || points.size >= 3) { "closed CatmullRomSpline needs at least 3 points" }
    }

    public val segmentCount: Int get() = if (closed) points.size else points.size - 1

    private fun pointAt(index: Int): Vec3 =
        when {
            closed -> points[((index % points.size) + points.size) % points.size]
            index < 0 -> points[0] * 2f - points[1]
            index >= points.size -> points[points.size - 1] * 2f - points[points.size - 2]
            else -> points[index]
        }

    public fun segment(index: Int): HermiteSegment {
        require(index in 0 until segmentCount) { "segment index out of range" }
        val p0 = pointAt(index)
        val p1 = pointAt(index + 1)
        val m0 = (pointAt(index + 1) - pointAt(index - 1)) * tension
        val m1 = (pointAt(index + 2) - pointAt(index)) * tension
        return HermiteSegment(p0, p1, m0, m1)
    }

    /** Global parameter in [0, 1] across all segments. */
    public fun evaluate(t: Float): Vec3 {
        val clamped = t.coerceIn(0f, 1f)
        val scaled = clamped * segmentCount
        val index = minOf(scaled.toInt(), segmentCount - 1)
        return segment(index).evaluate(scaled - index)
    }

    public fun derivative(t: Float): Vec3 {
        val clamped = t.coerceIn(0f, 1f)
        val scaled = clamped * segmentCount
        val index = minOf(scaled.toInt(), segmentCount - 1)
        return segment(index).derivative(scaled - index) * segmentCount.toFloat()
    }

    public fun length(samplesPerSegment: Int = 16): Float {
        var total = 0f
        for (i in 0 until segmentCount) total += segment(i).length(samplesPerSegment)
        return total
    }

    public fun sample(count: Int): List<Vec3> {
        require(count >= 2) { "sample count must be >= 2" }
        return List(count) { evaluate(it.toFloat() / (count - 1)) }
    }
}

/** Uniform B-spline of arbitrary degree via Cox-de Boor recursion. */
public class BSpline(
    public val controlPoints: List<Vec3>,
    public val degree: Int = 3,
) {
    init {
        require(degree >= 1) { "B-spline degree must be >= 1" }
        require(controlPoints.size > degree) { "B-spline needs more control points than degree" }
    }

    private val knots: FloatArray = buildKnots()

    private fun buildKnots(): FloatArray {
        val n = controlPoints.size - 1
        val count = n + degree + 2
        val result = FloatArray(count)
        for (i in 0 until count) {
            result[i] =
                when {
                    i <= degree -> 0f
                    i > n -> 1f
                    else -> (i - degree).toFloat() / (n - degree + 1)
                }
        }
        return result
    }

    public fun knotVector(): FloatArray = knots.copyOf()

    private fun basis(
        i: Int,
        k: Int,
        t: Float,
    ): Float {
        if (k == 0) {
            val inSpan = t >= knots[i] && (t < knots[i + 1] || (t == 1f && knots[i + 1] == 1f && knots[i] < 1f))
            return if (inSpan) 1f else 0f
        }
        var result = 0f
        val denom1 = knots[i + k] - knots[i]
        if (denom1 > 0f) result += (t - knots[i]) / denom1 * basis(i, k - 1, t)
        val denom2 = knots[i + k + 1] - knots[i + 1]
        if (denom2 > 0f) result += (knots[i + k + 1] - t) / denom2 * basis(i + 1, k - 1, t)
        return result
    }

    public fun evaluate(t: Float): Vec3 {
        val clamped = t.coerceIn(0f, 1f)
        if (clamped == 1f) return controlPoints[controlPoints.size - 1]
        var result = Vec3.ZERO
        for (i in controlPoints.indices) {
            val weight = basis(i, degree, clamped)
            if (weight != 0f) result += controlPoints[i] * weight
        }
        return result
    }

    public fun derivative(t: Float): Vec3 {
        val h = 1e-4f
        val t0 = (t - h).coerceIn(0f, 1f)
        val t1 = (t + h).coerceIn(0f, 1f)
        return (evaluate(t1) - evaluate(t0)) / (t1 - t0)
    }

    public fun sample(count: Int): List<Vec3> {
        require(count >= 2) { "sample count must be >= 2" }
        return List(count) { evaluate(it.toFloat() / (count - 1)) }
    }
}

/** Natural cubic spline interpolating (x, y) samples with zero end curvature. */
public class NaturalCubicSpline(
    xs: DoubleArray,
    ys: DoubleArray,
) {
    private val xs: DoubleArray = xs.copyOf()
    private val ys: DoubleArray = ys.copyOf()
    private val secondDerivatives: DoubleArray

    init {
        require(xs.size == ys.size && xs.size >= 2) { "spline needs matching xs/ys, at least 2" }
        for (i in 1 until xs.size) {
            require(xs[i] > xs[i - 1]) { "spline xs must be strictly increasing" }
        }
        val n = xs.size
        val a = DoubleArray(n)
        val b = DoubleArray(n)
        val c = DoubleArray(n)
        val d = DoubleArray(n)
        b[0] = 1.0
        b[n - 1] = 1.0
        for (i in 1 until n - 1) {
            val h0 = xs[i] - xs[i - 1]
            val h1 = xs[i + 1] - xs[i]
            a[i] = h0
            b[i] = 2.0 * (h0 + h1)
            c[i] = h1
            d[i] = 6.0 * ((ys[i + 1] - ys[i]) / h1 - (ys[i] - ys[i - 1]) / h0)
        }
        for (i in 1 until n) {
            val factor = a[i] / b[i - 1]
            b[i] -= factor * c[i - 1]
            d[i] -= factor * d[i - 1]
        }
        secondDerivatives = DoubleArray(n)
        for (i in n - 2 downTo 0) {
            secondDerivatives[i] = (d[i] - c[i] * secondDerivatives[i + 1]) / b[i]
        }
    }

    private fun segmentIndex(x: Double): Int {
        if (x <= xs[0]) return 0
        if (x >= xs[xs.size - 1]) return xs.size - 2
        var low = 0
        var high = xs.size - 1
        while (high - low > 1) {
            val mid = (low + high) / 2
            if (xs[mid] <= x) low = mid else high = mid
        }
        return low
    }

    public fun evaluate(x: Double): Double {
        val i = segmentIndex(x)
        val h = xs[i + 1] - xs[i]
        val a = (xs[i + 1] - x) / h
        val b = (x - xs[i]) / h
        return a * ys[i] + b * ys[i + 1] +
            ((a * a * a - a) * secondDerivatives[i] + (b * b * b - b) * secondDerivatives[i + 1]) * h * h / 6.0
    }

    public fun derivative(x: Double): Double {
        val i = segmentIndex(x)
        val h = xs[i + 1] - xs[i]
        val a = (xs[i + 1] - x) / h
        val b = (x - xs[i]) / h
        return (ys[i + 1] - ys[i]) / h +
            ((3.0 * b * b - 1.0) * secondDerivatives[i + 1] - (3.0 * a * a - 1.0) * secondDerivatives[i]) * h / 6.0
    }

    public fun integrate(
        from: Double,
        to: Double,
        steps: Int = 1000,
    ): Double {
        require(steps >= 2 && steps % 2 == 0) { "integrate steps must be even and >= 2" }
        val h = (to - from) / steps
        var sum = evaluate(from) + evaluate(to)
        for (i in 1 until steps) {
            sum += evaluate(from + i * h) * if (i % 2 == 1) 4.0 else 2.0
        }
        return sum * h / 3.0
    }
}

/** Arc-length reparameterization wrapper for any parametric curve. */
public class ArcLengthCurve(
    private val evaluateFn: (Float) -> Vec3,
    samples: Int = 256,
) {
    private val cumulative: FloatArray
    public val totalLength: Float

    init {
        require(samples >= 2) { "samples must be >= 2" }
        cumulative = FloatArray(samples + 1)
        var previous = evaluateFn(0f)
        var total = 0f
        for (i in 1..samples) {
            val current = evaluateFn(i.toFloat() / samples)
            total += previous.distanceTo(current)
            cumulative[i] = total
            previous = current
        }
        totalLength = total
    }

    /** Maps arc distance in [0, totalLength] back to the curve parameter. */
    public fun parameterAt(distance: Float): Float {
        if (totalLength == 0f) return 0f
        val target = distance.coerceIn(0f, totalLength)
        var low = 0
        var high = cumulative.size - 1
        while (high - low > 1) {
            val mid = (low + high) / 2
            if (cumulative[mid] <= target) low = mid else high = mid
        }
        val segmentLength = cumulative[high] - cumulative[low]
        val fraction = if (segmentLength == 0f) 0f else (target - cumulative[low]) / segmentLength
        return (low + fraction) / (cumulative.size - 1)
    }

    public fun pointAtDistance(distance: Float): Vec3 = evaluateFn(parameterAt(distance))

    public fun pointAtFraction(fraction: Float): Vec3 = pointAtDistance(fraction * totalLength)

    public fun resample(count: Int): List<Vec3> {
        require(count >= 2) { "count must be >= 2" }
        return List(count) { pointAtFraction(it.toFloat() / (count - 1)) }
    }
}

/** Polyline utilities: length, resampling, Chaikin corner cutting, offsetting. */
public object Polyline {
    public fun length(
        points: List<Vec3>,
        closed: Boolean = false,
    ): Float {
        var total = 0f
        for (i in 0 until points.size - 1) total += points[i].distanceTo(points[i + 1])
        if (closed && points.size > 2) total += points[points.size - 1].distanceTo(points[0])
        return total
    }

    public fun length2(
        points: List<Vec2>,
        closed: Boolean = false,
    ): Float {
        var total = 0f
        for (i in 0 until points.size - 1) total += points[i].distanceTo(points[i + 1])
        if (closed && points.size > 2) total += points[points.size - 1].distanceTo(points[0])
        return total
    }

    /** Evenly spaced points along the polyline (constant-speed traversal). */
    public fun resample(
        points: List<Vec3>,
        spacing: Float,
    ): List<Vec3> {
        require(points.size >= 2) { "resample needs at least 2 points" }
        require(spacing > 0f) { "spacing must be positive" }
        val result = mutableListOf(points[0])
        var remaining = spacing
        var previous = points[0]
        for (i in 1 until points.size) {
            var current = points[i]
            var segmentLength = previous.distanceTo(current)
            while (segmentLength >= remaining && segmentLength > 0f) {
                val t = remaining / segmentLength
                val inserted = previous.lerp(current, t)
                result.add(inserted)
                previous = inserted
                segmentLength = previous.distanceTo(current)
                remaining = spacing
            }
            remaining -= segmentLength
            previous = current
            current = points[i]
        }
        if (result[result.size - 1] != points[points.size - 1]) {
            result.add(points[points.size - 1])
        }
        return result
    }

    /** Chaikin smoothing iterations; endpoints are preserved for open polylines. */
    public fun chaikin(
        points: List<Vec2>,
        iterations: Int = 1,
        closed: Boolean = false,
    ): List<Vec2> {
        require(iterations >= 0) { "iterations must be >= 0" }
        var current = points
        repeat(iterations) {
            if (current.size < 2) return current
            val next = mutableListOf<Vec2>()
            if (!closed) next.add(current[0])
            val segmentCount = if (closed) current.size else current.size - 1
            for (i in 0 until segmentCount) {
                val a = current[i]
                val b = current[(i + 1) % current.size]
                next.add(a.lerp(b, 0.25f))
                next.add(a.lerp(b, 0.75f))
            }
            if (!closed) next.add(current[current.size - 1])
            current = next
        }
        return current
    }

    public fun chaikin3(
        points: List<Vec3>,
        iterations: Int = 1,
        closed: Boolean = false,
    ): List<Vec3> {
        require(iterations >= 0) { "iterations must be >= 0" }
        var current = points
        repeat(iterations) {
            if (current.size < 2) return current
            val next = mutableListOf<Vec3>()
            if (!closed) next.add(current[0])
            val segmentCount = if (closed) current.size else current.size - 1
            for (i in 0 until segmentCount) {
                val a = current[i]
                val b = current[(i + 1) % current.size]
                next.add(a.lerp(b, 0.25f))
                next.add(a.lerp(b, 0.75f))
            }
            if (!closed) next.add(current[current.size - 1])
            current = next
        }
        return current
    }

    /** Closest point on the polyline plus its segment index and distance. */
    public fun closestPoint(
        points: List<Vec3>,
        query: Vec3,
    ): Triple<Vec3, Int, Float> {
        require(points.size >= 2) { "closestPoint needs at least 2 points" }
        var bestPoint = points[0]
        var bestSegment = 0
        var bestDistance = Float.MAX_VALUE
        for (i in 0 until points.size - 1) {
            val candidate = Intersections.closestPointOnSegment(query, points[i], points[i + 1])
            val dist = query.distanceTo(candidate)
            if (dist < bestDistance) {
                bestDistance = dist
                bestPoint = candidate
                bestSegment = i
            }
        }
        return Triple(bestPoint, bestSegment, bestDistance)
    }
}

/** Small combinatorics used by curves and statistics. */
public object Combinatorics {
    public fun factorial(n: Int): Long {
        require(n in 0..20) { "factorial argument out of exact Long range" }
        var result = 1L
        for (i in 2..n) result *= i
        return result
    }

    public fun binomial(
        n: Int,
        k: Int,
    ): Long {
        require(n >= 0) { "n must be >= 0" }
        if (k < 0 || k > n) return 0L
        val kk = minOf(k, n - k)
        var result = 1L
        for (i in 1..kk) {
            result = result * (n - kk + i) / i
        }
        return result
    }

    public fun permutations(
        n: Int,
        k: Int,
    ): Long {
        require(n >= 0 && k in 0..n) { "permutations needs 0 <= k <= n" }
        var result = 1L
        for (i in 0 until k) result *= (n - i)
        return result
    }

    /** All k-combinations of [items] in lexicographic index order. */
    public fun <T> combinations(
        items: List<T>,
        k: Int,
    ): List<List<T>> {
        require(k in 0..items.size) { "k out of range" }
        if (k == 0) return listOf(emptyList())
        val result = mutableListOf<List<T>>()
        val indices = IntArray(k) { it }
        while (true) {
            result.add(indices.map { items[it] })
            var i = k - 1
            while (i >= 0 && indices[i] == items.size - k + i) i--
            if (i < 0) break
            indices[i]++
            for (j in i + 1 until k) indices[j] = indices[j - 1] + 1
        }
        return result
    }

    /** Next lexicographic permutation in place; false when it was the last one. */
    public fun nextPermutation(values: IntArray): Boolean {
        var i = values.size - 2
        while (i >= 0 && values[i] >= values[i + 1]) i--
        if (i < 0) {
            values.reverse()
            return false
        }
        var j = values.size - 1
        while (values[j] <= values[i]) j--
        val tmp = values[i]
        values[i] = values[j]
        values[j] = tmp
        var low = i + 1
        var high = values.size - 1
        while (low < high) {
            val t = values[low]
            values[low] = values[high]
            values[high] = t
            low++
            high--
        }
        return true
    }

    public fun catalan(n: Int): Long {
        require(n in 0..30) { "catalan argument out of range" }
        return binomial(2 * n, n) / (n + 1)
    }

    public fun fibonacci(n: Int): Long {
        require(n in 0..92) { "fibonacci argument out of exact Long range" }
        var a = 0L
        var b = 1L
        repeat(n) {
            val next = a + b
            a = b
            b = next
        }
        return a
    }

    public fun gcd(
        a: Long,
        b: Long,
    ): Long {
        var x = abs(a)
        var y = abs(b)
        while (y != 0L) {
            val r = x % y
            x = y
            y = r
        }
        return x
    }

    public fun lcm(
        a: Long,
        b: Long,
    ): Long {
        if (a == 0L || b == 0L) return 0L
        return abs(a / gcd(a, b) * b)
    }

    public fun extendedGcd(
        a: Long,
        b: Long,
    ): Triple<Long, Long, Long> {
        if (b == 0L) return Triple(a, 1L, 0L)
        val (g, x1, y1) = extendedGcd(b, a % b)
        return Triple(g, y1, x1 - (a / b) * y1)
    }

    public fun modInverse(
        a: Long,
        modulus: Long,
    ): Long {
        require(modulus > 1) { "modulus must be > 1" }
        val (g, x, _) = extendedGcd(((a % modulus) + modulus) % modulus, modulus)
        require(g == 1L) { "$a has no inverse modulo $modulus" }
        return ((x % modulus) + modulus) % modulus
    }

    public fun modPow(
        base: Long,
        exponent: Long,
        modulus: Long,
    ): Long {
        require(exponent >= 0 && modulus > 0) { "modPow needs exponent >= 0 and modulus > 0" }
        var result = 1L % modulus
        var b = ((base % modulus) + modulus) % modulus
        var e = exponent
        while (e > 0) {
            if (e and 1L == 1L) result = result * b % modulus
            b = b * b % modulus
            e = e shr 1
        }
        return result
    }

    public fun isPrime(n: Long): Boolean {
        if (n < 2) return false
        if (n % 2L == 0L) return n == 2L
        var d = 3L
        while (d * d <= n) {
            if (n % d == 0L) return false
            d += 2
        }
        return true
    }

    /** Sieve of Eratosthenes: all primes up to [limit] inclusive. */
    public fun primesUpTo(limit: Int): List<Int> {
        require(limit >= 0) { "limit must be >= 0" }
        if (limit < 2) return emptyList()
        val composite = BooleanArray(limit + 1)
        val primes = mutableListOf<Int>()
        for (i in 2..limit) {
            if (!composite[i]) {
                primes.add(i)
                var j = i.toLong() * i
                while (j <= limit) {
                    composite[j.toInt()] = true
                    j += i
                }
            }
        }
        return primes
    }
}
