package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.sqrt

// Advanced curves and surfaces: rational B-splines (NURBS), Bézier surfaces,
// rotation-minimizing frames for swept geometry, adaptive arc length and
// closest-point queries. Builds on the spline primitives in Splines.kt.

/**
 * NURBS curve: B-spline basis with per-control-point weights. Rational form
 * represents conics exactly (circles, ellipses) — the reason CAD and camera
 * paths use it. Evaluation is de Boor on homogeneous coordinates.
 */
public class NurbsCurve(
    public val controlPoints: List<Vec3>,
    public val weights: List<Float>,
    public val degree: Int = 3,
    knots: List<Float>? = null,
) {
    public val knots: List<Float>

    init {
        require(controlPoints.size >= 2) { "NURBS needs at least 2 control points" }
        require(weights.size == controlPoints.size) { "weights must match control points" }
        require(weights.all { it > 0f }) { "weights must be > 0" }
        require(degree in 1 until controlPoints.size) { "degree must be in 1..${controlPoints.size - 1}" }
        this.knots = knots ?: clampedUniformKnots(controlPoints.size, degree)
        require(this.knots.size == controlPoints.size + degree + 1) {
            "knot vector size must be controlPoints + degree + 1"
        }
        require(this.knots.zipWithNext().all { (a, b) -> b >= a }) { "knots must be non-decreasing" }
    }

    public val domainStart: Float get() = knots[degree]
    public val domainEnd: Float get() = knots[knots.size - degree - 1]

    public fun evaluate(t: Float): Vec3 {
        val homogeneous = evaluateHomogeneous(t)
        require(abs(homogeneous.w) > 1e-12f) { "NURBS weight vanished at t=$t" }
        return Vec3(homogeneous.x / homogeneous.w, homogeneous.y / homogeneous.w, homogeneous.z / homogeneous.w)
    }

    /** Derivative via quotient rule on homogeneous curve and its derivative. */
    public fun derivative(t: Float): Vec3 {
        val point = evaluateHomogeneous(t)
        val slope = derivativeHomogeneous(t)
        val w = point.w
        return Vec3(
            (slope.x * w - point.x * slope.w) / (w * w),
            (slope.y * w - point.y * slope.w) / (w * w),
            (slope.z * w - point.z * slope.w) / (w * w),
        )
    }

    public fun tangent(t: Float): Vec3 = derivative(t).normalized()

    public fun sample(count: Int): List<Vec3> {
        require(count >= 2) { "count must be >= 2" }
        return List(count) { i ->
            val fraction = i.toFloat() / (count - 1)
            evaluate(domainStart + (domainEnd - domainStart) * fraction)
        }
    }

    /**
     * Arc length by adaptive Simpson integration of |derivative|, split at
     * interior knots: speed can alias at knot points (a circle's speed peaks
     * mid-segment), so a single adaptive pass over the whole domain can
     * converge to a wrong value.
     */
    public fun length(tolerance: Float = 1e-5f): Float {
        fun speed(t: Float): Float = derivative(t).length()
        val breakpoints =
            (listOf(domainStart) + knots.filter { it > domainStart && it < domainEnd } + listOf(domainEnd))
                .distinct()
                .sorted()
        var total = 0.0
        for (i in 0 until breakpoints.size - 1) {
            total += adaptiveSimpson(::speed, breakpoints[i], breakpoints[i + 1], tolerance)
        }
        return total.toFloat()
    }

    private fun evaluateHomogeneous(t: Float): Vec4 {
        val clamped = t.coerceIn(domainStart, domainEnd)
        val span = findSpan(clamped)
        val points =
            MutableList(degree + 1) { j ->
                val index = span - degree + j
                val weight = weights[index]
                val point = controlPoints[index]
                Vec4(point.x * weight, point.y * weight, point.z * weight, weight)
            }
        for (r in 1..degree) {
            for (j in degree downTo r) {
                val index = span - degree + j
                val denominator = knots[index + degree - r + 1] - knots[index]
                val alpha = if (abs(denominator) < 1e-12f) 0f else (clamped - knots[index]) / denominator
                points[j] = points[j - 1] * (1f - alpha) + points[j] * alpha
            }
        }
        return points[degree]
    }

    private fun derivativeHomogeneous(t: Float): Vec4 {
        // Analytic derivative: a degree-(p-1) B-spline over homogeneous
        // control points Q_i = p * (P_{i+1} - P_i) / (knots[i+p+1] - knots[i+1]).
        if (degree == 0) return Vec4.ZERO
        val clamped = t.coerceIn(domainStart, domainEnd)
        val derivativePoints =
            List(controlPoints.size - 1) { i ->
                val denominator = knots[i + degree + 1] - knots[i + 1]
                val scale = if (abs(denominator) < 1e-12f) 0f else degree / denominator
                (homogeneousPoint(i + 1) - homogeneousPoint(i)) * scale
            }
        val derivativeKnots = knots.subList(1, knots.size - 1)
        return evaluateBSpline(derivativePoints, degree - 1, derivativeKnots, clamped)
    }

    private fun homogeneousPoint(index: Int): Vec4 {
        val weight = weights[index]
        val point = controlPoints[index]
        return Vec4(point.x * weight, point.y * weight, point.z * weight, weight)
    }

    private fun evaluateBSpline(
        points: List<Vec4>,
        curveDegree: Int,
        curveKnots: List<Float>,
        t: Float,
    ): Vec4 {
        val n = points.size - 1
        var span = curveDegree
        if (t >= curveKnots[n + 1]) {
            span = n
        } else if (t > curveKnots[curveDegree]) {
            var low = curveDegree
            var high = n + 1
            var mid = (low + high) / 2
            while (t < curveKnots[mid] || t >= curveKnots[mid + 1]) {
                if (t < curveKnots[mid]) high = mid else low = mid
                mid = (low + high) / 2
            }
            span = mid
        }
        val work = MutableList(curveDegree + 1) { j -> points[span - curveDegree + j] }
        for (r in 1..curveDegree) {
            for (j in curveDegree downTo r) {
                val index = span - curveDegree + j
                val denominator = curveKnots[index + curveDegree - r + 1] - curveKnots[index]
                val alpha = if (abs(denominator) < 1e-12f) 0f else (t - curveKnots[index]) / denominator
                work[j] = work[j - 1] * (1f - alpha) + work[j] * alpha
            }
        }
        return work[curveDegree]
    }

    private fun findSpan(t: Float): Int {
        val n = controlPoints.size - 1
        if (t >= knots[n + 1]) return n
        if (t <= knots[degree]) return degree
        var low = degree
        var high = n + 1
        var mid = (low + high) / 2
        while (t < knots[mid] || t >= knots[mid + 1]) {
            if (t < knots[mid]) {
                high = mid
            } else {
                low = mid
            }
            mid = (low + high) / 2
        }
        return mid
    }

    public companion object {
        public fun clampedUniformKnots(
            controlPointCount: Int,
            degree: Int,
        ): List<Float> {
            val interior = controlPointCount - degree - 1
            val knots = mutableListOf<Float>()
            repeat(degree + 1) { knots.add(0f) }
            for (i in 1..interior) {
                knots.add(i.toFloat() / (interior + 1))
            }
            repeat(degree + 1) { knots.add(1f) }
            return knots
        }

        /** Exact circle in the XZ plane via rational quadratic segments. */
        public fun circle(
            center: Vec3,
            radius: Float,
        ): NurbsCurve {
            require(radius > 0f) { "radius must be > 0" }
            val w = sqrt(2f) / 2f
            val points =
                listOf(
                    Vec3(1f, 0f, 0f),
                    Vec3(1f, 0f, 1f),
                    Vec3(0f, 0f, 1f),
                    Vec3(-1f, 0f, 1f),
                    Vec3(-1f, 0f, 0f),
                    Vec3(-1f, 0f, -1f),
                    Vec3(0f, 0f, -1f),
                    Vec3(1f, 0f, -1f),
                    Vec3(1f, 0f, 0f),
                ).map { center + it * radius }
            val weights = listOf(1f, w, 1f, w, 1f, w, 1f, w, 1f)
            val knots = listOf(0f, 0f, 0f, 0.25f, 0.25f, 0.5f, 0.5f, 0.75f, 0.75f, 1f, 1f, 1f)
            return NurbsCurve(points, weights, degree = 2, knots = knots)
        }
    }
}

/** Tensor-product Bézier surface over a grid of control points. */
public class BezierSurface(
    public val controlGrid: List<List<Vec3>>,
) {
    init {
        require(controlGrid.size >= 2) { "surface needs at least 2 rows" }
        require(controlGrid.all { it.size == controlGrid[0].size && it.size >= 2 }) {
            "control grid must be rectangular with at least 2 columns"
        }
    }

    public val degreeU: Int get() = controlGrid.size - 1
    public val degreeV: Int get() = controlGrid[0].size - 1

    public fun evaluate(
        u: Float,
        v: Float,
    ): Vec3 {
        val rows =
            controlGrid.map { row ->
                deCasteljau(row, v.coerceIn(0f, 1f))
            }
        return deCasteljau(rows, u.coerceIn(0f, 1f))
    }

    public fun derivativeU(
        u: Float,
        v: Float,
    ): Vec3 {
        val h = 1e-3f
        val u0 = maxOf(0f, u - h)
        val u1 = minOf(1f, u + h)
        return (evaluate(u1, v) - evaluate(u0, v)) / (u1 - u0)
    }

    public fun derivativeV(
        u: Float,
        v: Float,
    ): Vec3 {
        val h = 1e-3f
        val v0 = maxOf(0f, v - h)
        val v1 = minOf(1f, v + h)
        return (evaluate(u, v1) - evaluate(u, v0)) / (v1 - v0)
    }

    public fun normal(
        u: Float,
        v: Float,
    ): Vec3 = derivativeU(u, v).cross(derivativeV(u, v)).normalized()

    /** Grid of points, (rows x columns), u along rows. */
    public fun tessellate(
        rows: Int,
        columns: Int,
    ): List<List<Vec3>> {
        require(rows >= 2 && columns >= 2) { "tessellation needs at least 2x2" }
        return List(rows) { i ->
            List(columns) { j ->
                evaluate(i.toFloat() / (rows - 1), j.toFloat() / (columns - 1))
            }
        }
    }

    /** Approximate surface area by triangulating a tessellation. */
    public fun area(
        rows: Int = 24,
        columns: Int = 24,
    ): Float {
        val grid = tessellate(rows, columns)
        var total = 0f
        for (i in 0 until rows - 1) {
            for (j in 0 until columns - 1) {
                total += Triangle3(grid[i][j], grid[i + 1][j], grid[i][j + 1]).area
                total += Triangle3(grid[i + 1][j], grid[i + 1][j + 1], grid[i][j + 1]).area
            }
        }
        return total
    }

    private fun deCasteljau(
        points: List<Vec3>,
        t: Float,
    ): Vec3 {
        val work = points.toMutableList()
        for (level in 1 until points.size) {
            for (i in 0 until points.size - level) {
                work[i] = work[i].lerp(work[i + 1], t)
            }
        }
        return work[0]
    }
}

/** Orthonormal frame at a curve point: tangent, normal, binormal. */
public data class CurveFrame(
    public val point: Vec3,
    public val tangent: Vec3,
    public val normal: Vec3,
    public val binormal: Vec3,
) {
    public fun toQuat(): Quat = Mat3.fromColumns(tangent, normal, binormal).toQuat()
}

/**
 * Rotation-minimizing (parallel transport) frames along a sampled curve.
 * Unlike Frenet frames they never flip at inflection points, which is what
 * tube/ribbon geometry and camera rails need.
 */
public object ParallelTransportFrames {
    public fun compute(
        points: List<Vec3>,
        initialNormal: Vec3? = null,
    ): List<CurveFrame> {
        require(points.size >= 2) { "need at least 2 points" }
        val tangents =
            points.indices.map { i ->
                val delta =
                    when (i) {
                        0 -> points[1] - points[0]
                        points.size - 1 -> points[i] - points[i - 1]
                        else -> points[i + 1] - points[i - 1]
                    }
                delta.normalized()
            }
        var normal =
            initialNormal?.let { projectPerpendicular(it, tangents[0]) }
                ?: arbitraryPerpendicular(tangents[0])
        val frames = mutableListOf<CurveFrame>()
        for (i in points.indices) {
            if (i > 0) {
                normal = transport(normal, tangents[i - 1], tangents[i])
            }
            val binormal = tangents[i].cross(normal).normalized()
            val correctedNormal = binormal.cross(tangents[i]).normalized()
            frames.add(CurveFrame(points[i], tangents[i], correctedNormal, binormal))
            normal = correctedNormal
        }
        return frames
    }

    /** Frames along any parametric curve sampled at [count] parameters. */
    public fun alongCurve(
        count: Int,
        evaluate: (Float) -> Vec3,
    ): List<CurveFrame> {
        require(count >= 2) { "count must be >= 2" }
        val points = List(count) { i -> evaluate(i.toFloat() / (count - 1)) }
        return compute(points)
    }

    private fun transport(
        normal: Vec3,
        fromTangent: Vec3,
        toTangent: Vec3,
    ): Vec3 {
        val axis = fromTangent.cross(toTangent)
        val axisLength = axis.length()
        if (axisLength < 1e-9f) {
            return projectPerpendicular(normal, toTangent)
        }
        val angle = kotlin.math.acos(fromTangent.dot(toTangent).coerceIn(-1f, 1f))
        val rotation = Quat.axisAngle(axis / axisLength, angle)
        return projectPerpendicular(rotation.rotate(normal), toTangent)
    }

    private fun projectPerpendicular(
        vector: Vec3,
        tangent: Vec3,
    ): Vec3 {
        val projected = vector - tangent * vector.dot(tangent)
        return if (projected.lengthSquared() < 1e-12f) {
            arbitraryPerpendicular(tangent)
        } else {
            projected.normalized()
        }
    }

    private fun arbitraryPerpendicular(tangent: Vec3): Vec3 {
        val candidate = if (abs(tangent.y) < 0.9f) Vec3.UNIT_Y else Vec3.UNIT_X
        return projectPerpendicular(candidate, tangent)
    }
}

/** Closest-point and length queries over parametric curves. */
public object CurveQueries {
    /**
     * Closest parameter to [target] on a curve over [0, 1], by coarse
     * sampling plus golden-section refinement around the best sample.
     */
    public fun closestParameter(
        target: Vec3,
        samples: Int = 64,
        evaluate: (Float) -> Vec3,
    ): Float {
        require(samples >= 4) { "samples must be >= 4" }
        var bestT = 0f
        var bestDistance = Float.POSITIVE_INFINITY
        for (i in 0..samples) {
            val t = i.toFloat() / samples
            val distance = evaluate(t).distanceTo(target)
            if (distance < bestDistance) {
                bestDistance = distance
                bestT = t
            }
        }
        val step = 1f / samples
        var low = maxOf(0f, bestT - step)
        var high = minOf(1f, bestT + step)
        val invPhi = (sqrt(5f) - 1f) / 2f
        var c = high - invPhi * (high - low)
        var d = low + invPhi * (high - low)
        repeat(48) {
            val distanceC = evaluate(c).distanceTo(target)
            val distanceD = evaluate(d).distanceTo(target)
            if (distanceC < distanceD) {
                high = d
                d = c
                c = high - invPhi * (high - low)
            } else {
                low = c
                c = d
                d = low + invPhi * (high - low)
            }
        }
        return (low + high) / 2f
    }

    public fun closestPoint(
        target: Vec3,
        samples: Int = 64,
        evaluate: (Float) -> Vec3,
    ): Vec3 = evaluate(closestParameter(target, samples, evaluate))

    /** Adaptive arc length of a curve over [0, 1] via derivative speed. */
    public fun arcLength(
        tolerance: Float = 1e-5f,
        evaluate: (Float) -> Vec3,
    ): Float {
        fun speed(t: Float): Float {
            val h = 1e-4f
            val t0 = maxOf(0f, t - h)
            val t1 = minOf(1f, t + h)
            return (evaluate(t1) - evaluate(t0)).length() / (t1 - t0)
        }
        // Panel-split first: adaptive Simpson alone can alias on periodic speed.
        var total = 0.0
        val panels = 16
        for (panel in 0 until panels) {
            total += adaptiveSimpson(::speed, panel.toFloat() / panels, (panel + 1).toFloat() / panels, tolerance)
        }
        return total.toFloat()
    }

    /** Curvature of a parametric curve at [t] (finite differences). */
    public fun curvature(
        t: Float,
        evaluate: (Float) -> Vec3,
    ): Float {
        val h = 1e-3f
        val t0 = maxOf(0f, t - h)
        val t1 = minOf(1f, t + h)
        val first = (evaluate(t1) - evaluate(t0)) / (t1 - t0)
        val second = (evaluate(t1) - evaluate(t) * 2f + evaluate(t0)) / (h * h)
        val speed = first.length()
        if (speed < 1e-9f) return 0f
        return first.cross(second).length() / (speed * speed * speed)
    }
}

internal fun adaptiveSimpson(
    f: (Float) -> Float,
    a: Float,
    b: Float,
    tolerance: Float,
): Double {
    fun simpson(
        left: Float,
        right: Float,
        fa: Float,
        fm: Float,
        fb: Float,
    ): Double = (right - left) / 6.0 * (fa + 4.0 * fm + fb)

    fun recurse(
        left: Float,
        right: Float,
        fa: Float,
        fm: Float,
        fb: Float,
        whole: Double,
        eps: Double,
        depth: Int,
    ): Double {
        val mid = (left + right) / 2f
        val leftMid = (left + mid) / 2f
        val rightMid = (mid + right) / 2f
        val flm = f(leftMid)
        val frm = f(rightMid)
        val leftEstimate = simpson(left, mid, fa, flm, fm)
        val rightEstimate = simpson(mid, right, fm, frm, fb)
        val delta = leftEstimate + rightEstimate - whole
        if (depth <= 0 || abs(delta) <= 15.0 * eps) {
            return leftEstimate + rightEstimate + delta / 15.0
        }
        return recurse(left, mid, fa, flm, fm, leftEstimate, eps / 2, depth - 1) +
            recurse(mid, right, fm, frm, fb, rightEstimate, eps / 2, depth - 1)
    }
    val mid = (a + b) / 2f
    val fa = f(a)
    val fm = f(mid)
    val fb = f(b)
    return recurse(a, b, fa, fm, fb, simpson(a, b, fa, fm, fb), tolerance.toDouble(), 12)
}
