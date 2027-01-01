package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Delaunay triangulation, Voronoi dual and robust geometric predicates.
//
// Flagship games need these for navmesh seeding, procedural territory /
// biome partitioning, scattering with blue-noise relaxation (Lloyd) and
// nearest-site gameplay queries. The implementation is Bowyer-Watson with
// double-double (compensated) orient/incircle predicates, so the result is
// deterministic for a given input order and does not flip on near-degenerate
// cocircular configurations the way a plain Double determinant does.
//
// Everything here is pure: same points in, same triangles out, on every
// platform. No hash-map iteration order leaks into the output; adjacency is
// always exposed sorted.

/** Double-precision 2D point for geometric construction (Vec2 is Float). */
public data class PointD(
    public val x: Double,
    public val y: Double,
) {
    public operator fun plus(other: PointD): PointD = PointD(x + other.x, y + other.y)

    public operator fun minus(other: PointD): PointD = PointD(x - other.x, y - other.y)

    public operator fun times(scale: Double): PointD = PointD(x * scale, y * scale)

    public fun dot(other: PointD): Double = x * other.x + y * other.y

    public fun cross(other: PointD): Double = x * other.y - y * other.x

    public fun lengthSquared(): Double = dot(this)

    public fun length(): Double = sqrt(lengthSquared())

    public fun distanceSquaredTo(other: PointD): Double = (this - other).lengthSquared()

    public fun distanceTo(other: PointD): Double = sqrt(distanceSquaredTo(other))

    public fun lerp(
        other: PointD,
        t: Double,
    ): PointD = this + (other - this) * t

    public fun toVec2(): Vec2 = Vec2(x.toFloat(), y.toFloat())

    public companion object {
        public val ZERO: PointD = PointD(0.0, 0.0)

        public fun of(v: Vec2): PointD = PointD(v.x.toDouble(), v.y.toDouble())
    }
}

/**
 * Compensated (double-double) arithmetic: a value is hi + lo with
 * |lo| <= ulp(hi)/2, giving roughly 106 bits of mantissa. Used only inside
 * the predicates, where the sign of a determinant must be right even when
 * cancellation destroys the plain Double result.
 */
internal class DoubleDouble(
    val hi: Double,
    val lo: Double,
) {
    operator fun plus(other: DoubleDouble): DoubleDouble {
        val s = hi + other.hi
        val bb = s - hi
        var err = (hi - (s - bb)) + (other.hi - bb)
        err += lo + other.lo
        val hi2 = s + err
        val lo2 = err - (hi2 - s)
        return DoubleDouble(hi2, lo2)
    }

    operator fun minus(other: DoubleDouble): DoubleDouble = this + DoubleDouble(-other.hi, -other.lo)

    operator fun times(other: DoubleDouble): DoubleDouble {
        val p = hi * other.hi
        var err = Math.fma(hi, other.hi, -p)
        err += hi * other.lo + lo * other.hi
        val hi2 = p + err
        val lo2 = err - (hi2 - p)
        return DoubleDouble(hi2, lo2)
    }

    operator fun unaryMinus(): DoubleDouble = DoubleDouble(-hi, -lo)

    fun sign(): Int =
        when {
            hi > 0.0 -> 1
            hi < 0.0 -> -1
            lo > 0.0 -> 1
            lo < 0.0 -> -1
            else -> 0
        }

    fun toDouble(): Double = hi + lo

    companion object {
        fun of(v: Double): DoubleDouble = DoubleDouble(v, 0.0)

        /** Exact difference a - b as a double-double (Knuth two-sum). */
        fun diff(
            a: Double,
            b: Double,
        ): DoubleDouble {
            val s = a - b
            val bb = s - a
            val err = (a - (s - bb)) + (-b - bb)
            return DoubleDouble(s, err)
        }
    }
}

/** Sign-exact geometric predicates built on compensated arithmetic. */
public object RobustPredicates {
    /**
     * Sign of the oriented area of triangle (a, b, c): +1 when c lies left
     * of the directed line a->b (counter-clockwise), -1 right, 0 collinear.
     * Correct even when the three points are collinear to within rounding.
     */
    public fun orient2d(
        a: PointD,
        b: PointD,
        c: PointD,
    ): Int {
        val bax = DoubleDouble.diff(b.x, a.x)
        val bay = DoubleDouble.diff(b.y, a.y)
        val cax = DoubleDouble.diff(c.x, a.x)
        val cay = DoubleDouble.diff(c.y, a.y)
        return (bax * cay - bay * cax).sign()
    }

    /** Twice the signed area, compensated; accurate magnitude, not just sign. */
    public fun orient2dValue(
        a: PointD,
        b: PointD,
        c: PointD,
    ): Double {
        val bax = DoubleDouble.diff(b.x, a.x)
        val bay = DoubleDouble.diff(b.y, a.y)
        val cax = DoubleDouble.diff(c.x, a.x)
        val cay = DoubleDouble.diff(c.y, a.y)
        return (bax * cay - bay * cax).toDouble()
    }

    /**
     * Sign of the incircle test: assuming (a, b, c) is counter-clockwise,
     * +1 when d lies strictly inside the circumcircle of (a, b, c),
     * -1 outside, 0 exactly on it (cocircular).
     */
    public fun incircle(
        a: PointD,
        b: PointD,
        c: PointD,
        d: PointD,
    ): Int {
        val adx = DoubleDouble.diff(a.x, d.x)
        val ady = DoubleDouble.diff(a.y, d.y)
        val bdx = DoubleDouble.diff(b.x, d.x)
        val bdy = DoubleDouble.diff(b.y, d.y)
        val cdx = DoubleDouble.diff(c.x, d.x)
        val cdy = DoubleDouble.diff(c.y, d.y)
        val abdet = adx * bdy - bdx * ady
        val bcdet = bdx * cdy - cdx * bdy
        val cadet = cdx * ady - adx * cdy
        val alift = adx * adx + ady * ady
        val blift = bdx * bdx + bdy * bdy
        val clift = cdx * cdx + cdy * cdy
        return (alift * bcdet + blift * cadet + clift * abdet).sign()
    }

    /** True when p is inside or on the boundary of CCW triangle (a, b, c). */
    public fun pointInTriangle(
        p: PointD,
        a: PointD,
        b: PointD,
        c: PointD,
    ): Boolean = orient2d(a, b, p) >= 0 && orient2d(b, c, p) >= 0 && orient2d(c, a, p) >= 0
}

/** One Delaunay triangle; vertex indices refer to the input point list. */
public data class DelaunayTriangle(
    public val a: Int,
    public val b: Int,
    public val c: Int,
) {
    public fun vertices(): IntArray = intArrayOf(a, b, c)

    public fun hasVertex(index: Int): Boolean = index == a || index == b || index == c

    /** The edge opposite [vertex] as an ordered pair, or null if absent. */
    public fun oppositeEdge(vertex: Int): Pair<Int, Int>? =
        when (vertex) {
            a -> b to c
            b -> c to a
            c -> a to b
            else -> null
        }
}

/** Axis-aligned bounds in double precision, used to clip Voronoi cells. */
public data class BoundsD(
    public val minX: Double,
    public val minY: Double,
    public val maxX: Double,
    public val maxY: Double,
) {
    init {
        require(maxX > minX && maxY > minY) { "bounds must have positive area" }
    }

    public val width: Double get() = maxX - minX
    public val height: Double get() = maxY - minY
    public val center: PointD get() = PointD((minX + maxX) / 2.0, (minY + maxY) / 2.0)

    public fun contains(p: PointD): Boolean = p.x in minX..maxX && p.y in minY..maxY

    public fun expanded(margin: Double): BoundsD = BoundsD(minX - margin, minY - margin, maxX + margin, maxY + margin)

    public fun corners(): List<PointD> =
        listOf(
            PointD(minX, minY),
            PointD(maxX, minY),
            PointD(maxX, maxY),
            PointD(minX, maxY),
        )

    public companion object {
        public fun of(
            points: List<PointD>,
            margin: Double = 0.0,
        ): BoundsD {
            require(points.isNotEmpty()) { "cannot bound an empty point set" }
            var loX = Double.POSITIVE_INFINITY
            var loY = Double.POSITIVE_INFINITY
            var hiX = Double.NEGATIVE_INFINITY
            var hiY = Double.NEGATIVE_INFINITY
            for (p in points) {
                loX = min(loX, p.x)
                loY = min(loY, p.y)
                hiX = max(hiX, p.x)
                hiY = max(hiY, p.y)
            }
            if (hiX == loX) {
                hiX += 0.5
                loX -= 0.5
            }
            if (hiY == loY) {
                hiY += 0.5
                loY -= 0.5
            }
            return BoundsD(loX, loY, hiX, hiY).expanded(margin)
        }
    }
}

/**
 * Result of a Delaunay triangulation. Triangles are counter-clockwise.
 * Duplicate input points are collapsed: [uniqueIndexOf] maps every input
 * index to the representative that was triangulated.
 */
public class DelaunayTriangulation internal constructor(
    public val points: List<PointD>,
    public val triangles: List<DelaunayTriangle>,
    public val uniqueIndexOf: IntArray,
) {
    /** Unique (deduplicated) sites actually triangulated, in input order. */
    public val siteCount: Int get() = uniqueIndexOf.distinct().size

    private val adjacency: Map<Int, List<Int>> by lazy { buildAdjacency() }
    private val hull: List<Int> by lazy { buildHull() }

    /** Delaunay neighbours of a site (input index), sorted ascending. */
    public fun neighborsOf(site: Int): List<Int> = adjacency[uniqueIndexOf[site]] ?: emptyList()

    /** Convex hull site indices, counter-clockwise, no repeated endpoint. */
    public fun hullSites(): List<Int> = hull

    public fun isHullSite(site: Int): Boolean = uniqueIndexOf[site] in hull

    /** Circumcenter of a triangle; null only for a degenerate triangle. */
    public fun circumcenter(triangle: DelaunayTriangle): PointD? {
        val a = points[triangle.a]
        val b = points[triangle.b]
        val c = points[triangle.c]
        val d = 2.0 * (a.x * (b.y - c.y) + b.x * (c.y - a.y) + c.x * (a.y - b.y))
        if (abs(d) < 1e-300) return null
        val a2 = a.lengthSquared()
        val b2 = b.lengthSquared()
        val c2 = c.lengthSquared()
        return PointD(
            (a2 * (b.y - c.y) + b2 * (c.y - a.y) + c2 * (a.y - b.y)) / d,
            (a2 * (c.x - b.x) + b2 * (a.x - c.x) + c2 * (b.x - a.x)) / d,
        )
    }

    public fun circumradius(triangle: DelaunayTriangle): Double {
        val center = circumcenter(triangle) ?: return Double.POSITIVE_INFINITY
        return center.distanceTo(points[triangle.a])
    }

    /** Signed area (positive: triangles are CCW). */
    public fun area(triangle: DelaunayTriangle): Double =
        RobustPredicates.orient2dValue(points[triangle.a], points[triangle.b], points[triangle.c]) / 2.0

    public fun totalArea(): Double = triangles.sumOf { area(it) }

    /**
     * Triangle quality in (0, 1]: 1 for equilateral, approaching 0 for a
     * sliver. 4*sqrt(3)*area / sum of squared edge lengths.
     */
    public fun quality(triangle: DelaunayTriangle): Double {
        val a = points[triangle.a]
        val b = points[triangle.b]
        val c = points[triangle.c]
        val denom = a.distanceSquaredTo(b) + b.distanceSquaredTo(c) + c.distanceSquaredTo(a)
        if (denom == 0.0) return 0.0
        return 4.0 * sqrt(3.0) * area(triangle) / denom
    }

    public fun minQuality(): Double = triangles.minOfOrNull { quality(it) } ?: 0.0

    public fun meanQuality(): Double = if (triangles.isEmpty()) 0.0 else triangles.sumOf { quality(it) } / triangles.size

    /**
     * Barycentric coordinates of [p] in [triangle] (weights for a, b, c).
     * Works for points outside too; negative weights mean outside.
     */
    public fun barycentric(
        p: PointD,
        triangle: DelaunayTriangle,
    ): DoubleArray {
        val a = points[triangle.a]
        val b = points[triangle.b]
        val c = points[triangle.c]
        val total = RobustPredicates.orient2dValue(a, b, c)
        require(total != 0.0) { "degenerate triangle has no barycentric coordinates" }
        return doubleArrayOf(
            RobustPredicates.orient2dValue(p, b, c) / total,
            RobustPredicates.orient2dValue(a, p, c) / total,
            RobustPredicates.orient2dValue(a, b, p) / total,
        )
    }

    /** Index into [triangles] of the triangle containing [p], or -1 outside the hull. */
    public fun locate(p: PointD): Int {
        for ((index, triangle) in triangles.withIndex()) {
            if (RobustPredicates.pointInTriangle(p, points[triangle.a], points[triangle.b], points[triangle.c])) {
                return index
            }
        }
        return -1
    }

    /**
     * Nearest site to [p] by walking the Delaunay graph from [startSite]:
     * repeatedly move to a strictly closer neighbour. The walk is exact for
     * Delaunay graphs and visits O(sqrt n) sites on typical distributions.
     */
    public fun nearestSite(
        p: PointD,
        startSite: Int = 0,
    ): Int {
        require(points.isNotEmpty()) { "no sites" }
        var current = uniqueIndexOf[startSite.coerceIn(points.indices)]
        var currentDist = points[current].distanceSquaredTo(p)
        var improved = true
        while (improved) {
            improved = false
            for (next in neighborsOf(current)) {
                val dist = points[next].distanceSquaredTo(p)
                if (dist < currentDist) {
                    current = next
                    currentDist = dist
                    improved = true
                }
            }
        }
        return current
    }

    /** Deterministic 64-bit fingerprint of sites + triangles (FNV-1a style). */
    public fun fingerprint(): Long {
        var hash = -3750763034362895579L

        fun mix(value: Long) {
            hash = (hash xor value) * 1099511628211L
        }
        for (p in points) {
            mix(p.x.toRawBits())
            mix(p.y.toRawBits())
        }
        for (t in triangles) {
            mix(t.a.toLong())
            mix(t.b.toLong())
            mix(t.c.toLong())
        }
        return hash
    }

    private fun buildAdjacency(): Map<Int, List<Int>> {
        val sets = mutableMapOf<Int, MutableSet<Int>>()

        fun link(
            u: Int,
            v: Int,
        ) {
            sets.getOrPut(u) { mutableSetOf() }.add(v)
            sets.getOrPut(v) { mutableSetOf() }.add(u)
        }
        for (t in triangles) {
            link(t.a, t.b)
            link(t.b, t.c)
            link(t.c, t.a)
        }
        return sets.mapValues { it.value.sorted() }
    }

    private fun buildHull(): List<Int> {
        if (triangles.isEmpty()) {
            return uniqueIndexOf.distinct()
        }
        // Boundary edges are directed edges with no opposite twin.
        val directed = HashSet<Long>()

        fun key(
            u: Int,
            v: Int,
        ): Long = (u.toLong() shl 32) or (v.toLong() and 0xFFFFFFFFL)
        for (t in triangles) {
            directed.add(key(t.a, t.b))
            directed.add(key(t.b, t.c))
            directed.add(key(t.c, t.a))
        }
        val next = mutableMapOf<Int, Int>()
        for (t in triangles) {
            for ((u, v) in listOf(t.a to t.b, t.b to t.c, t.c to t.a)) {
                if (key(v, u) !in directed) next[u] = v
            }
        }
        if (next.isEmpty()) return emptyList()
        val start = next.keys.min()
        val hull = mutableListOf<Int>()
        var current = start
        do {
            hull.add(current)
            current = next[current] ?: break
        } while (current != start && hull.size <= next.size)
        return hull
    }
}

/** Bowyer-Watson Delaunay triangulation with robust predicates. */
public object Delaunay {
    /**
     * Triangulates [points]. Exact duplicates collapse to their first index.
     * Fewer than 3 unique points, or all points collinear, yields no
     * triangles (the hull then reports the extreme sites).
     */
    public fun triangulate(points: List<PointD>): DelaunayTriangulation {
        require(points.all { it.x.isFinite() && it.y.isFinite() }) { "points must be finite" }
        val uniqueIndexOf = IntArray(points.size)
        val unique = mutableListOf<PointD>()
        val firstIndex = mutableListOf<Int>()
        val seen = HashMap<Pair<Long, Long>, Int>()
        for ((index, p) in points.withIndex()) {
            val key = p.x.toRawBits() to p.y.toRawBits()
            val existing = seen[key]
            if (existing != null) {
                uniqueIndexOf[index] = firstIndex[existing]
            } else {
                seen[key] = unique.size
                unique.add(p)
                firstIndex.add(index)
                uniqueIndexOf[index] = index
            }
        }
        if (unique.size < 3) {
            return DelaunayTriangulation(points, emptyList(), uniqueIndexOf)
        }
        // All collinear: no area to triangulate.
        val origin = unique[0]
        var far = unique[1]
        for (p in unique) {
            if (p.distanceSquaredTo(origin) > far.distanceSquaredTo(origin)) far = p
        }
        if (unique.all { RobustPredicates.orient2d(origin, far, it) == 0 }) {
            return DelaunayTriangulation(points, emptyList(), uniqueIndexOf)
        }

        val bounds = BoundsD.of(unique)
        val span = max(bounds.width, bounds.height)
        val mid = bounds.center
        // Supertriangle comfortably containing every circumcircle interaction.
        val r = span * 100.0 + 1.0
        val work = unique.toMutableList()
        val s0 = work.size
        // Counter-clockwise: incircle's sign convention requires it.
        work.add(PointD(mid.x - 2.0 * r, mid.y - r))
        work.add(PointD(mid.x + 2.0 * r, mid.y - r))
        work.add(PointD(mid.x, mid.y + 2.0 * r))

        var triangles = mutableListOf(Tri(s0, s0 + 1, s0 + 2))
        for (site in unique.indices) {
            val p = unique[site]
            val bad =
                triangles.filter { tri ->
                    RobustPredicates.incircle(work[tri.a], work[tri.b], work[tri.c], p) > 0
                }
            if (bad.isEmpty()) continue
            // Polygonal hole boundary: directed edges used by exactly one bad triangle.
            val edgeCount = HashMap<Long, Int>()
            val edges = mutableListOf<Pair<Int, Int>>()

            fun key(
                u: Int,
                v: Int,
            ): Long = (min(u, v).toLong() shl 32) or (max(u, v).toLong() and 0xFFFFFFFFL)
            for (tri in bad) {
                for ((u, v) in listOf(tri.a to tri.b, tri.b to tri.c, tri.c to tri.a)) {
                    edgeCount[key(u, v)] = (edgeCount[key(u, v)] ?: 0) + 1
                    edges.add(u to v)
                }
            }
            triangles.removeAll(bad.toSet())
            for ((u, v) in edges) {
                if (edgeCount[key(u, v)] == 1) {
                    // Hole boundary edge keeps its direction; fan to the site.
                    val orient = RobustPredicates.orient2d(work[u], work[v], p)
                    when {
                        orient > 0 -> triangles.add(Tri(u, v, site))
                        orient < 0 -> triangles.add(Tri(v, u, site))
                        // Collinear with the boundary edge: no area, skip.
                    }
                }
            }
        }
        val result =
            triangles
                .filter { it.a < unique.size && it.b < unique.size && it.c < unique.size }
                .map { DelaunayTriangle(firstIndex[it.a], firstIndex[it.b], firstIndex[it.c]) }
                .sortedWith(compareBy({ minOf(it.a, it.b, it.c) }, { maxOf(it.a, it.b, it.c) }, { it.a + it.b + it.c }))
        return DelaunayTriangulation(points, result, uniqueIndexOf)
    }

    private data class Tri(
        val a: Int,
        val b: Int,
        val c: Int,
    )

    /** Monotone-chain convex hull over [points]; CCW, collinear edge points dropped. */
    public fun convexHull(points: List<PointD>): List<PointD> {
        val sorted = points.distinct().sortedWith(compareBy({ it.x }, { it.y }))
        if (sorted.size <= 1) return sorted

        fun half(sequence: List<PointD>): List<PointD> {
            val stack = mutableListOf<PointD>()
            for (p in sequence) {
                while (stack.size >= 2 &&
                    RobustPredicates.orient2d(stack[stack.size - 2], stack[stack.size - 1], p) <= 0
                ) {
                    stack.removeAt(stack.size - 1)
                }
                stack.add(p)
            }
            return stack
        }
        val lower = half(sorted)
        val upper = half(sorted.reversed())
        return lower.dropLast(1) + upper.dropLast(1)
    }
}

/** One Voronoi cell: convex polygon (CCW) of points closest to [site]. */
public data class VoronoiCell(
    public val site: Int,
    public val polygon: List<PointD>,
) {
    public fun area(): Double {
        var sum = 0.0
        for (i in polygon.indices) {
            val p = polygon[i]
            val q = polygon[(i + 1) % polygon.size]
            sum += p.x * q.y - q.x * p.y
        }
        return abs(sum) / 2.0
    }

    public fun centroid(): PointD {
        var cross = 0.0
        var cx = 0.0
        var cy = 0.0
        for (i in polygon.indices) {
            val p = polygon[i]
            val q = polygon[(i + 1) % polygon.size]
            val f = p.x * q.y - q.x * p.y
            cross += f
            cx += (p.x + q.x) * f
            cy += (p.y + q.y) * f
        }
        if (abs(cross) < 1e-300) {
            return if (polygon.isEmpty()) PointD.ZERO else polygon[0]
        }
        return PointD(cx / (3.0 * cross), cy / (3.0 * cross))
    }

    public fun contains(p: PointD): Boolean {
        if (polygon.size < 3) return false
        for (i in polygon.indices) {
            if (RobustPredicates.orient2d(polygon[i], polygon[(i + 1) % polygon.size], p) < 0) return false
        }
        return true
    }
}

/**
 * Voronoi diagram clipped to [bounds], built by intersecting the bounds
 * rectangle with the bisector half-planes of each site's Delaunay
 * neighbours (exact dual, no circumcenter ordering pitfalls at the hull).
 */
public class VoronoiDiagram internal constructor(
    public val triangulation: DelaunayTriangulation,
    public val bounds: BoundsD,
    public val cells: List<VoronoiCell>,
) {
    public fun cellOf(site: Int): VoronoiCell = cells.first { it.site == triangulation.uniqueIndexOf[site] }

    /** Site whose cell contains [p] (nearest site), via the Delaunay walk. */
    public fun siteAt(p: PointD): Int = triangulation.nearestSite(p)

    public fun totalCellArea(): Double = cells.sumOf { it.area() }

    /**
     * One Lloyd relaxation step: move every site to its cell centroid.
     * Iterating this converges to a centroidal Voronoi tessellation, the
     * classic blue-noise scatter for props, trees and spawn points.
     * Sites are returned in unique-site order of the input list.
     */
    public fun lloydStep(): List<PointD> {
        val moved = triangulation.points.toMutableList()
        for (cell in cells) {
            if (cell.polygon.size >= 3) {
                moved[cell.site] = cell.centroid()
            }
        }
        return moved
    }

    public companion object {
        public fun of(
            points: List<PointD>,
            bounds: BoundsD,
        ): VoronoiDiagram {
            val triangulation = Delaunay.triangulate(points)
            val sites = triangulation.uniqueIndexOf.distinct().sorted()
            val cells =
                sites.map { site ->
                    var polygon = bounds.corners()
                    val neighbours = triangulation.neighborsOf(site)
                    // Isolated sites (degenerate inputs) clip against everyone.
                    val others = if (neighbours.isNotEmpty()) neighbours else sites.filter { it != site }
                    for (other in others) {
                        polygon = clipBisector(polygon, points[site], points[other])
                        if (polygon.isEmpty()) break
                    }
                    VoronoiCell(site, polygon)
                }
            return VoronoiDiagram(triangulation, bounds, cells)
        }

        /** Keeps the part of [polygon] at least as close to [site] as to [other]. */
        private fun clipBisector(
            polygon: List<PointD>,
            site: PointD,
            other: PointD,
        ): List<PointD> {
            if (polygon.isEmpty()) return polygon
            val mid = site.lerp(other, 0.5)
            val dir = other - site

            fun side(p: PointD): Double = (p - mid).dot(dir)
            val out = mutableListOf<PointD>()
            for (i in polygon.indices) {
                val current = polygon[i]
                val next = polygon[(i + 1) % polygon.size]
                val currentSide = side(current)
                val nextSide = side(next)
                if (currentSide <= 0.0) out.add(current)
                if ((currentSide < 0.0 && nextSide > 0.0) || (currentSide > 0.0 && nextSide < 0.0)) {
                    val t = currentSide / (currentSide - nextSide)
                    out.add(current.lerp(next, t))
                }
            }
            return out
        }
    }
}
