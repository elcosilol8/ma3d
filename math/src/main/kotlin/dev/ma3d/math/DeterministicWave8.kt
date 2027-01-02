package dev.ma3d.math

import kotlin.math.abs

// Wave 8 depth: the deterministic foundation every other lane mirrors in
// Rust. Everything here is integer arithmetic with a written contract, so a
// replay, a rollback resimulation and a dedicated server agree bit-for-bit
// on any CPU. Float entry points exist only at the boundary (authoring,
// rendering); once a value enters simulation it is Fixed32 / Long / Int.

/**
 * FNV-1a 64-bit streaming hash with explicit field framing.
 *
 * Hashing raw concatenated fields is ambiguous (`1,23` vs `12,3`); every
 * [mix] call therefore also mixes a domain tag supplied by the caller, and
 * variable-length data goes through [mixBytes] which mixes its length
 * first. The result is the state hash replays store per tick and desync
 * forensics compare across peers.
 */
public class DetHash64(
    seed: Long = OFFSET_BASIS,
) {
    public var value: Long = seed
        private set

    public fun mix(
        tag: Int,
        field: Long,
    ): DetHash64 {
        mixByte(tag)
        var remaining = field
        repeat(8) {
            mixByte((remaining and 0xFFL).toInt())
            remaining = remaining ushr 8
        }
        return this
    }

    public fun mixInt(
        tag: Int,
        field: Int,
    ): DetHash64 = mix(tag, field.toLong())

    public fun mixFixed(
        tag: Int,
        field: Fixed32,
    ): DetHash64 = mixInt(tag, field.raw)

    public fun mixVec2(
        tag: Int,
        field: FixedVec2,
    ): DetHash64 = mixFixed(tag, field.x).mixFixed(tag + 1, field.y)

    public fun mixVec3(
        tag: Int,
        field: FixedVec3,
    ): DetHash64 = mixFixed(tag, field.x).mixFixed(tag + 1, field.y).mixFixed(tag + 2, field.z)

    public fun mixBoolean(
        tag: Int,
        field: Boolean,
    ): DetHash64 = mixInt(tag, if (field) 1 else 0)

    public fun mixBytes(
        tag: Int,
        bytes: ByteArray,
    ): DetHash64 {
        mixInt(tag, bytes.size)
        for (byte in bytes) mixByte(byte.toInt())
        return this
    }

    public fun mixString(
        tag: Int,
        text: String,
    ): DetHash64 = mixBytes(tag, text.encodeToByteArray())

    /** Order-independent combine for sets: XOR of per-element hashes. */
    public fun mixUnordered(elementHash: Long): DetHash64 {
        value = value xor (elementHash * PRIME)
        return this
    }

    public fun fork(tag: Int): DetHash64 = DetHash64(value).mixInt(tag, 0x5EED)

    public fun reset(seed: Long = OFFSET_BASIS) {
        value = seed
    }

    private fun mixByte(byte: Int) {
        value = (value xor (byte.toLong() and 0xFFL)) * PRIME
    }

    public companion object {
        public const val OFFSET_BASIS: Long = -3750763034362895579L
        public const val PRIME: Long = 1099511628211L

        public fun of(vararg fields: Long): Long {
            val hash = DetHash64()
            fields.forEachIndexed { index, field -> hash.mix(index, field) }
            return hash.value
        }

        /** SplitMix64 finalizer: avalanches a weak sequential id. */
        public fun avalanche(input: Long): Long {
            var z = input + -7046029254386353131L
            z = (z xor (z ushr 30)) * -4658895280553007687L
            z = (z xor (z ushr 27)) * -7723592293110705685L
            return z xor (z ushr 31)
        }
    }
}

/**
 * PCG32 deterministic RNG. One stream per system (AI, loot, physics jitter)
 * via [stream]: consuming numbers in one system can never shift another
 * system's sequence, which is what makes replays robust to content changes
 * in unrelated systems. State is two Longs and snapshots trivially.
 */
public class DetRng(
    seed: Long,
    streamId: Long = 0L,
) {
    public var state: Long = 0L
        private set
    public var increment: Long = (streamId shl 1) or 1L
        private set

    init {
        nextUInt()
        state += seed
        nextUInt()
    }

    private constructor(state: Long, increment: Long, restored: Boolean) : this(0L) {
        this.state = state
        this.increment = increment
        require(restored) { "use restore()" }
    }

    public fun nextUInt(): Int {
        val old = state
        state = old * MULTIPLIER + increment
        val xorshifted = (((old ushr 18) xor old) ushr 27).toInt()
        val rotation = (old ushr 59).toInt()
        return (xorshifted ushr rotation) or (xorshifted shl ((-rotation) and 31))
    }

    /** Uniform in [0, bound) without modulo bias (rejection sampling). */
    public fun nextInt(bound: Int): Int {
        require(bound > 0) { "DetRng bound must be positive, got $bound" }
        val threshold = (0x1_0000_0000L % bound).toInt()
        while (true) {
            val candidate = nextUInt()
            if (candidate.toLong() and 0xFFFF_FFFFL >= threshold.toLong()) {
                return ((candidate.toLong() and 0xFFFF_FFFFL) % bound).toInt()
            }
        }
    }

    public fun nextIntIn(
        minInclusive: Int,
        maxInclusive: Int,
    ): Int {
        require(maxInclusive >= minInclusive) { "empty range $minInclusive..$maxInclusive" }
        val span = maxInclusive.toLong() - minInclusive.toLong() + 1L
        require(span <= Int.MAX_VALUE) { "range too wide" }
        return minInclusive + nextInt(span.toInt())
    }

    /** Fixed in [0, 1): top 16 bits become the fraction, exact everywhere. */
    public fun nextFixed01(): Fixed32 = Fixed32(nextUInt() ushr 16)

    public fun nextFixedIn(
        min: Fixed32,
        max: Fixed32,
    ): Fixed32 {
        require(max >= min) { "empty fixed range" }
        return min + (max - min) * nextFixed01()
    }

    public fun nextBoolean(probability: Fixed32 = Fixed32.HALF): Boolean = nextFixed01() < probability.coerceIn(Fixed32.ZERO, Fixed32.ONE)

    /** Deterministic Fisher-Yates; same seed, same permutation, any peer. */
    public fun <T> shuffled(items: List<T>): List<T> {
        val copy = items.toMutableList()
        for (index in copy.lastIndex downTo 1) {
            val swap = nextInt(index + 1)
            val held = copy[index]
            copy[index] = copy[swap]
            copy[swap] = held
        }
        return copy
    }

    public fun <T> pick(items: List<T>): T {
        require(items.isNotEmpty()) { "DetRng.pick from empty list" }
        return items[nextInt(items.size)]
    }

    /** Weighted pick; weights are Fixed32 so loot tables stay exact. */
    public fun pickWeighted(weights: List<Fixed32>): Int {
        require(weights.isNotEmpty()) { "pickWeighted needs weights" }
        var total = Fixed32.ZERO
        for (weight in weights) {
            require(weight.raw >= 0) { "negative weight" }
            total += weight
        }
        require(total.raw > 0) { "weights sum to zero" }
        var roll = nextFixed01() * total
        for ((index, weight) in weights.withIndex()) {
            if (roll < weight) return index
            roll -= weight
        }
        return weights.lastIndex
    }

    /** Child stream derived from this one without consuming parent output. */
    public fun stream(streamId: Long): DetRng = DetRng(DetHash64.avalanche(state xor streamId), streamId)

    public fun snapshot(): LongArray = longArrayOf(state, increment)

    public companion object {
        private const val MULTIPLIER: Long = 6364136223846793005L

        public fun restore(snapshot: LongArray): DetRng {
            require(snapshot.size == 2) { "DetRng snapshot must have 2 longs" }
            return DetRng(snapshot[0], snapshot[1], restored = true)
        }

        /** Named streams keep call sites readable and stable across refactors. */
        public fun named(
            seed: Long,
            name: String,
        ): DetRng = DetRng(seed, DetHash64.of(name.hashCode().toLong()))
    }
}

/** Axis-aligned box in fixed point: broadphase, triggers, interest areas. */
public data class FixedAabb2(
    public val min: FixedVec2,
    public val max: FixedVec2,
) {
    init {
        require(min.x <= max.x && min.y <= max.y) { "FixedAabb2 min must not exceed max" }
    }

    public val center: FixedVec2 get() = FixedVec2((min.x + max.x) * Fixed32.HALF, (min.y + max.y) * Fixed32.HALF)
    public val halfExtents: FixedVec2 get() = FixedVec2((max.x - min.x) * Fixed32.HALF, (max.y - min.y) * Fixed32.HALF)
    public val area: Fixed32 get() = (max.x - min.x) * (max.y - min.y)

    public fun contains(point: FixedVec2): Boolean = point.x >= min.x && point.x <= max.x && point.y >= min.y && point.y <= max.y

    public fun overlaps(other: FixedAabb2): Boolean =
        min.x <= other.max.x && max.x >= other.min.x && min.y <= other.max.y && max.y >= other.min.y

    public fun intersection(other: FixedAabb2): FixedAabb2? {
        if (!overlaps(other)) return null
        return FixedAabb2(
            FixedVec2(maxFixed(min.x, other.min.x), maxFixed(min.y, other.min.y)),
            FixedVec2(minFixed(max.x, other.max.x), minFixed(max.y, other.max.y)),
        )
    }

    public fun union(other: FixedAabb2): FixedAabb2 =
        FixedAabb2(
            FixedVec2(minFixed(min.x, other.min.x), minFixed(min.y, other.min.y)),
            FixedVec2(maxFixed(max.x, other.max.x), maxFixed(max.y, other.max.y)),
        )

    public fun expanded(margin: Fixed32): FixedAabb2 =
        FixedAabb2(
            FixedVec2(min.x - margin, min.y - margin),
            FixedVec2(max.x + margin, max.y + margin),
        )

    public fun translated(delta: FixedVec2): FixedAabb2 = FixedAabb2(min + delta, max + delta)

    public fun clampPoint(point: FixedVec2): FixedVec2 = FixedVec2(point.x.coerceIn(min.x, max.x), point.y.coerceIn(min.y, max.y))

    /** Squared distance to the box (zero inside): cheap broadphase reject. */
    public fun distanceSquaredTo(point: FixedVec2): Fixed32 {
        val clamped = clampPoint(point)
        return (point - clamped).lengthSquared()
    }

    /** Swept box covering a body moving by [delta] this tick (CCD bounds). */
    public fun swept(delta: FixedVec2): FixedAabb2 = union(translated(delta))

    public fun hashInto(
        hash: DetHash64,
        tag: Int,
    ) {
        hash.mixVec2(tag, min).mixVec2(tag + 2, max)
    }

    public companion object {
        public fun around(
            center: FixedVec2,
            halfExtents: FixedVec2,
        ): FixedAabb2 = FixedAabb2(center - halfExtents, center + halfExtents)

        public fun ofPoints(points: List<FixedVec2>): FixedAabb2 {
            require(points.isNotEmpty()) { "FixedAabb2.ofPoints needs points" }
            var box = FixedAabb2(points.first(), points.first())
            for (point in points.drop(1)) box = box.union(FixedAabb2(point, point))
            return box
        }
    }
}

/** 3D counterpart; Y-up, same contract as [FixedAabb2]. */
public data class FixedAabb3(
    public val min: FixedVec3,
    public val max: FixedVec3,
) {
    init {
        require(min.x <= max.x && min.y <= max.y && min.z <= max.z) { "FixedAabb3 min must not exceed max" }
    }

    public val center: FixedVec3
        get() =
            FixedVec3(
                (min.x + max.x) * Fixed32.HALF,
                (min.y + max.y) * Fixed32.HALF,
                (min.z + max.z) * Fixed32.HALF,
            )
    public val halfExtents: FixedVec3
        get() =
            FixedVec3(
                (max.x - min.x) * Fixed32.HALF,
                (max.y - min.y) * Fixed32.HALF,
                (max.z - min.z) * Fixed32.HALF,
            )
    public val volume: Fixed32 get() = (max.x - min.x) * (max.y - min.y) * (max.z - min.z)
    public val surfaceArea: Fixed32
        get() {
            val size = max - min
            return (size.x * size.y + size.y * size.z + size.z * size.x) * Fixed32.ofInt(2)
        }

    public fun contains(point: FixedVec3): Boolean =
        point.x >= min.x &&
            point.x <= max.x &&
            point.y >= min.y &&
            point.y <= max.y &&
            point.z >= min.z &&
            point.z <= max.z

    public fun overlaps(other: FixedAabb3): Boolean =
        min.x <= other.max.x &&
            max.x >= other.min.x &&
            min.y <= other.max.y &&
            max.y >= other.min.y &&
            min.z <= other.max.z &&
            max.z >= other.min.z

    public fun union(other: FixedAabb3): FixedAabb3 =
        FixedAabb3(
            FixedVec3(minFixed(min.x, other.min.x), minFixed(min.y, other.min.y), minFixed(min.z, other.min.z)),
            FixedVec3(maxFixed(max.x, other.max.x), maxFixed(max.y, other.max.y), maxFixed(max.z, other.max.z)),
        )

    public fun expanded(margin: Fixed32): FixedAabb3 =
        FixedAabb3(
            FixedVec3(min.x - margin, min.y - margin, min.z - margin),
            FixedVec3(max.x + margin, max.y + margin, max.z + margin),
        )

    public fun translated(delta: FixedVec3): FixedAabb3 = FixedAabb3(min + delta, max + delta)

    public fun clampPoint(point: FixedVec3): FixedVec3 =
        FixedVec3(
            point.x.coerceIn(min.x, max.x),
            point.y.coerceIn(min.y, max.y),
            point.z.coerceIn(min.z, max.z),
        )

    public fun distanceSquaredTo(point: FixedVec3): Fixed32 = (point - clampPoint(point)).lengthSquared()

    /** Longest axis index (0=x, 1=y, 2=z): BVH / kd-tree split choice. */
    public fun longestAxis(): Int {
        val size = max - min
        return when {
            size.x >= size.y && size.x >= size.z -> 0
            size.y >= size.z -> 1
            else -> 2
        }
    }

    public fun hashInto(
        hash: DetHash64,
        tag: Int,
    ) {
        hash.mixVec3(tag, min).mixVec3(tag + 3, max)
    }

    public companion object {
        public fun around(
            center: FixedVec3,
            halfExtents: FixedVec3,
        ): FixedAabb3 = FixedAabb3(center - halfExtents, center + halfExtents)
    }
}

/**
 * Deterministic 2D segment geometry: line-of-sight, navmesh edges, swept
 * tests. Orientation uses a 64-bit cross product of raw values, exact for
 * coordinates inside the Fixed32 range, so collinearity never depends on
 * floating-point rounding.
 */
public object DetGeometry2 {
    /** Sign of the turn a->b->c: +1 left, -1 right, 0 collinear (exact). */
    public fun orientation(
        a: FixedVec2,
        b: FixedVec2,
        c: FixedVec2,
    ): Int {
        val abx = (b.x.raw - a.x.raw).toLong()
        val aby = (b.y.raw - a.y.raw).toLong()
        val acx = (c.x.raw - a.x.raw).toLong()
        val acy = (c.y.raw - a.y.raw).toLong()
        val cross = abx * acy - aby * acx
        return cross.compareTo(0L)
    }

    public fun segmentsIntersect(
        a: FixedVec2,
        b: FixedVec2,
        c: FixedVec2,
        d: FixedVec2,
    ): Boolean {
        val o1 = orientation(a, b, c)
        val o2 = orientation(a, b, d)
        val o3 = orientation(c, d, a)
        val o4 = orientation(c, d, b)
        if (o1 != o2 && o3 != o4) return true
        return (o1 == 0 && onSegment(a, c, b)) ||
            (o2 == 0 && onSegment(a, d, b)) ||
            (o3 == 0 && onSegment(c, a, d)) ||
            (o4 == 0 && onSegment(c, b, d))
    }

    public fun onSegment(
        a: FixedVec2,
        point: FixedVec2,
        b: FixedVec2,
    ): Boolean =
        point.x >= minFixed(a.x, b.x) &&
            point.x <= maxFixed(a.x, b.x) &&
            point.y >= minFixed(a.y, b.y) &&
            point.y <= maxFixed(a.y, b.y)

    /** Closest point on segment ab to [point], plus parameter t in [0,1]. */
    public fun closestOnSegment(
        a: FixedVec2,
        b: FixedVec2,
        point: FixedVec2,
    ): Pair<FixedVec2, Fixed32> {
        val ab = b - a
        val lengthSquared = ab.lengthSquared()
        if (lengthSquared.raw == 0) return a to Fixed32.ZERO
        val t = ((point - a).dot(ab) / lengthSquared).coerceIn(Fixed32.ZERO, Fixed32.ONE)
        return (a + ab * t) to t
    }

    public fun distancePointSegment(
        a: FixedVec2,
        b: FixedVec2,
        point: FixedVec2,
    ): Fixed32 = (point - closestOnSegment(a, b, point).first).length()

    /** Even-odd point-in-polygon with exact integer ray casting. */
    public fun pointInPolygon(
        point: FixedVec2,
        polygon: List<FixedVec2>,
    ): Boolean {
        require(polygon.size >= 3) { "polygon needs at least 3 points" }
        var inside = false
        var previous = polygon.last()
        for (current in polygon) {
            val crosses =
                (current.y > point.y) != (previous.y > point.y) &&
                    point.x < intersectX(current, previous, point.y)
            if (crosses) inside = !inside
            previous = current
        }
        return inside
    }

    private fun intersectX(
        a: FixedVec2,
        b: FixedVec2,
        y: Fixed32,
    ): Fixed32 = a.x + (y - a.y) * (b.x - a.x) / (b.y - a.y)

    /** Signed polygon area (positive = counter-clockwise). */
    public fun signedArea(polygon: List<FixedVec2>): Fixed32 {
        var sum = 0L
        for (index in polygon.indices) {
            val current = polygon[index]
            val next = polygon[(index + 1) % polygon.size]
            sum += current.x.raw.toLong() * next.y.raw.toLong() -
                next.x.raw.toLong() * current.y.raw.toLong()
        }
        // Raw products are Q32.32; halving and shifting back to Q16.16.
        return Fixed32((sum / 2L shr Fixed32.FRACTION_BITS).toInt())
    }

    public fun polygonCentroid(polygon: List<FixedVec2>): FixedVec2 {
        require(polygon.isNotEmpty()) { "centroid of empty polygon" }
        var x = 0L
        var y = 0L
        for (point in polygon) {
            x += point.x.raw.toLong()
            y += point.y.raw.toLong()
        }
        return FixedVec2(
            Fixed32((x / polygon.size).toInt()),
            Fixed32((y / polygon.size).toInt()),
        )
    }

    /** Convex hull (Andrew monotone chain), CCW, no duplicate last point. */
    public fun convexHull(points: List<FixedVec2>): List<FixedVec2> {
        val sorted = points.distinct().sortedWith(compareBy({ it.x.raw }, { it.y.raw }))
        if (sorted.size <= 1) return sorted
        val lower = mutableListOf<FixedVec2>()
        for (point in sorted) {
            while (lower.size >= 2 &&
                orientation(lower[lower.size - 2], lower.last(), point) <= 0
            ) {
                lower.removeAt(lower.lastIndex)
            }
            lower.add(point)
        }
        val upper = mutableListOf<FixedVec2>()
        for (point in sorted.asReversed()) {
            while (upper.size >= 2 &&
                orientation(upper[upper.size - 2], upper.last(), point) <= 0
            ) {
                upper.removeAt(upper.lastIndex)
            }
            upper.add(point)
        }
        return lower.dropLast(1) + upper.dropLast(1)
    }
}

/**
 * Fixed-point easing / shaping curves for gameplay timing (dash curves,
 * damage falloff, AI response curves). Pure integer math: a curve evaluated
 * on the server and on a replaying client returns the same bits.
 */
public object DetCurves {
    public fun clamp01(value: Fixed32): Fixed32 = value.coerceIn(Fixed32.ZERO, Fixed32.ONE)

    public fun smoothstep(
        edge0: Fixed32,
        edge1: Fixed32,
        value: Fixed32,
    ): Fixed32 {
        require(edge1 > edge0) { "smoothstep edges inverted" }
        val t = clamp01((value - edge0) / (edge1 - edge0))
        return t * t * (Fixed32.ofInt(3) - t * Fixed32.ofInt(2))
    }

    public fun smootherstep(
        edge0: Fixed32,
        edge1: Fixed32,
        value: Fixed32,
    ): Fixed32 {
        require(edge1 > edge0) { "smootherstep edges inverted" }
        val t = clamp01((value - edge0) / (edge1 - edge0))
        val inner = t * Fixed32.ofInt(6) - Fixed32.ofInt(15)
        return t * t * t * (t * inner + Fixed32.ofInt(10))
    }

    public fun easeInQuad(t: Fixed32): Fixed32 = clamp01(t).let { it * it }

    public fun easeOutQuad(t: Fixed32): Fixed32 = clamp01(t).let { Fixed32.ONE - (Fixed32.ONE - it) * (Fixed32.ONE - it) }

    public fun easeInOutQuad(t: Fixed32): Fixed32 {
        val x = clamp01(t)
        return if (x < Fixed32.HALF) {
            x * x * Fixed32.ofInt(2)
        } else {
            val rest = Fixed32.ONE - x
            Fixed32.ONE - rest * rest * Fixed32.ofInt(2)
        }
    }

    public fun easeOutCubic(t: Fixed32): Fixed32 {
        val rest = Fixed32.ONE - clamp01(t)
        return Fixed32.ONE - rest * rest * rest
    }

    /** Overshoot ease (back-out) with the classic 1.70158 strength. */
    public fun easeOutBack(
        t: Fixed32,
        strength: Fixed32 = Fixed32.ofDouble(1.70158),
    ): Fixed32 {
        val x = clamp01(t) - Fixed32.ONE
        return Fixed32.ONE + x * x * ((strength + Fixed32.ONE) * x + strength)
    }

    /** Critically-damped-ish approach that never overshoots, frame-rate free. */
    public fun damp(
        current: Fixed32,
        target: Fixed32,
        lambda: Fixed32,
        dt: Fixed32,
    ): Fixed32 {
        require(lambda.raw >= 0 && dt.raw >= 0) { "damp lambda/dt must be >= 0" }
        val factor = Fixed32.ONE - expNeg(lambda * dt)
        return current + (target - current) * factor
    }

    public fun dampVec2(
        current: FixedVec2,
        target: FixedVec2,
        lambda: Fixed32,
        dt: Fixed32,
    ): FixedVec2 =
        FixedVec2(
            damp(current.x, target.x, lambda, dt),
            damp(current.y, target.y, lambda, dt),
        )

    public fun dampVec3(
        current: FixedVec3,
        target: FixedVec3,
        lambda: Fixed32,
        dt: Fixed32,
    ): FixedVec3 =
        FixedVec3(
            damp(current.x, target.x, lambda, dt),
            damp(current.y, target.y, lambda, dt),
            damp(current.z, target.z, lambda, dt),
        )

    /** exp(-x) for x >= 0 via range reduction + Taylor, integer only. */
    public fun expNeg(x: Fixed32): Fixed32 {
        require(x.raw >= 0) { "expNeg needs x >= 0" }
        if (x > Fixed32.ofInt(20)) return Fixed32.ZERO
        // exp(-x) = (exp(-x/16))^16 keeps the Taylor argument tiny.
        val small = x / Fixed32.ofInt(16)
        var term = Fixed32.ONE
        var sum = Fixed32.ONE
        for (n in 1..8) {
            term = term * (-small) / Fixed32.ofInt(n)
            sum += term
        }
        var result = sum
        repeat(4) { result *= result }
        return result.coerceIn(Fixed32.ZERO, Fixed32.ONE)
    }

    /** Piecewise-linear response curve from sorted (x, y) keys. */
    public fun piecewise(
        keys: List<Pair<Fixed32, Fixed32>>,
        value: Fixed32,
    ): Fixed32 {
        require(keys.isNotEmpty()) { "piecewise needs keys" }
        if (value <= keys.first().first) return keys.first().second
        if (value >= keys.last().first) return keys.last().second
        for (index in 1 until keys.size) {
            val (x1, y1) = keys[index]
            if (value <= x1) {
                val (x0, y0) = keys[index - 1]
                require(x1 > x0) { "piecewise keys must increase in x" }
                val t = (value - x0) / (x1 - x0)
                return y0 + (y1 - y0) * t
            }
        }
        return keys.last().second
    }

    /** Inverse-square-ish falloff clamped at [inner]: damage / audio gain. */
    public fun falloff(
        distance: Fixed32,
        inner: Fixed32,
        outer: Fixed32,
    ): Fixed32 {
        require(outer > inner && inner.raw >= 0) { "falloff radii invalid" }
        if (distance <= inner) return Fixed32.ONE
        if (distance >= outer) return Fixed32.ZERO
        val t = (distance - inner) / (outer - inner)
        val rest = Fixed32.ONE - t
        return rest * rest
    }
}

/**
 * Deterministic 1D Kalman filter + alpha-beta tracker for replicated state:
 * smoothing remote entities without float drift between peers that run the
 * same estimator (spectator, replay, server-side anti-cheat shadow).
 */
public class DetKalman1D(
    initial: Fixed32 = Fixed32.ZERO,
    public val processNoise: Fixed32 = Fixed32.ofDouble(0.001),
    public val measurementNoise: Fixed32 = Fixed32.ofDouble(0.01),
) {
    public var estimate: Fixed32 = initial
        private set
    public var variance: Fixed32 = Fixed32.ONE
        private set
    public var updates: Long = 0L
        private set

    public fun predict(delta: Fixed32 = Fixed32.ZERO) {
        estimate += delta
        variance += processNoise
    }

    public fun update(measurement: Fixed32): Fixed32 {
        val gain = variance / (variance + measurementNoise)
        estimate += gain * (measurement - estimate)
        variance = (Fixed32.ONE - gain) * variance
        updates++
        return estimate
    }

    public fun reset(value: Fixed32) {
        estimate = value
        variance = Fixed32.ONE
        updates = 0L
    }
}

/** Saturating fixed arithmetic for gameplay stats that must never wrap. */
public object DetSaturating {
    public fun add(
        a: Fixed32,
        b: Fixed32,
    ): Fixed32 {
        val sum = a.raw.toLong() + b.raw.toLong()
        return Fixed32(sum.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt())
    }

    public fun sub(
        a: Fixed32,
        b: Fixed32,
    ): Fixed32 {
        val diff = a.raw.toLong() - b.raw.toLong()
        return Fixed32(diff.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt())
    }

    public fun mul(
        a: Fixed32,
        b: Fixed32,
    ): Fixed32 {
        val product = (a.raw.toLong() * b.raw.toLong()) shr Fixed32.FRACTION_BITS
        return Fixed32(product.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt())
    }

    public fun moveTowards(
        current: Fixed32,
        target: Fixed32,
        maxDelta: Fixed32,
    ): Fixed32 {
        require(maxDelta.raw >= 0) { "maxDelta must be >= 0" }
        val delta = target - current
        return when {
            delta > maxDelta -> current + maxDelta
            delta < -maxDelta -> current - maxDelta
            else -> target
        }
    }

    public fun moveTowardsVec2(
        current: FixedVec2,
        target: FixedVec2,
        maxDelta: Fixed32,
    ): FixedVec2 {
        val delta = target - current
        val distance = delta.length()
        if (distance.raw == 0 || distance <= maxDelta) return target
        return current + delta * (maxDelta / distance)
    }

    public fun moveTowardsVec3(
        current: FixedVec3,
        target: FixedVec3,
        maxDelta: Fixed32,
    ): FixedVec3 {
        val delta = target - current
        val distance = delta.length()
        if (distance.raw == 0 || distance <= maxDelta) return target
        return current + delta * (maxDelta / distance)
    }

    /** Shortest-path angle approach in radians, wrap-aware. */
    public fun moveTowardsAngle(
        current: Fixed32,
        target: Fixed32,
        maxDelta: Fixed32,
    ): Fixed32 {
        val delta = FixedTrig.wrapAngle(target - current)
        val clamped = delta.coerceIn(-maxDelta, maxDelta)
        return FixedTrig.wrapAngle(current + clamped)
    }

    public fun angleDifference(
        a: Fixed32,
        b: Fixed32,
    ): Fixed32 = FixedTrig.wrapAngle(b - a)

    public fun approximately(
        a: Fixed32,
        b: Fixed32,
        epsilon: Fixed32,
    ): Boolean = abs(a.raw - b.raw) <= epsilon.raw
}

/**
 * Integer grid coordinates for deterministic spatial hashing. Cell size is a
 * power-of-two shift so cell lookup is exact and branch-light; iteration
 * order over cells is sorted, never hash-map order.
 */
public data class DetCell(
    public val x: Int,
    public val y: Int,
    public val z: Int = 0,
) : Comparable<DetCell> {
    override fun compareTo(other: DetCell): Int = compareValuesBy(this, other, DetCell::x, DetCell::y, DetCell::z)

    public fun neighbors2D(): List<DetCell> = (-1..1).flatMap { dx -> (-1..1).map { dy -> DetCell(x + dx, y + dy, z) } }

    public fun neighbors3D(): List<DetCell> =
        (-1..1).flatMap { dx ->
            (-1..1).flatMap { dy -> (-1..1).map { dz -> DetCell(x + dx, y + dy, z + dz) } }
        }

    public fun hash64(): Long = DetHash64.of(x.toLong(), y.toLong(), z.toLong())

    public companion object {
        /** Cell of a fixed-point position; [shift] = log2(cell size in raw). */
        public fun of2D(
            position: FixedVec2,
            shift: Int,
        ): DetCell {
            require(shift in 0..30) { "cell shift out of range" }
            return DetCell(position.x.raw shr shift, position.y.raw shr shift)
        }

        public fun of3D(
            position: FixedVec3,
            shift: Int,
        ): DetCell {
            require(shift in 0..30) { "cell shift out of range" }
            return DetCell(position.x.raw shr shift, position.y.raw shr shift, position.z.raw shr shift)
        }
    }
}
