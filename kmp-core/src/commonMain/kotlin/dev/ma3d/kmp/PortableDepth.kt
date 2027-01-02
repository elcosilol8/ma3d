package dev.ma3d.kmp

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

// Portable depth for the KMP core: easing/tween tracks, Bezier and
// Catmull-Rom curves, a spatial hash grid, grid A* pathfinding, seeded
// Perlin noise with fBm, HSL colour conversion, UTF-8 and varint codecs
// and a deterministic weighted sampler. Common code only: identical
// results on JVM, JS, wasmJs, native and Android. No telemetry.

/** Easing curves mapping linear t in [0, 1] to eased progress. */
public enum class EasingCurve {
    LINEAR,
    SINE_IN,
    SINE_OUT,
    SINE_IN_OUT,
    QUAD_IN,
    QUAD_OUT,
    QUAD_IN_OUT,
    CUBIC_IN,
    CUBIC_OUT,
    CUBIC_IN_OUT,
    EXPO_OUT,
    BACK_OUT,
    ELASTIC_OUT,
    BOUNCE_OUT,
    ;

    public fun apply(t: Double): Double {
        val x = t.coerceIn(0.0, 1.0)
        return when (this) {
            LINEAR -> x
            SINE_IN -> 1.0 - cos(x * PI / 2.0)
            SINE_OUT -> sin(x * PI / 2.0)
            SINE_IN_OUT -> -(cos(PI * x) - 1.0) / 2.0
            QUAD_IN -> x * x
            QUAD_OUT -> 1.0 - (1.0 - x) * (1.0 - x)
            QUAD_IN_OUT -> if (x < 0.5) 2.0 * x * x else 1.0 - (-2.0 * x + 2.0).pow(2) / 2.0
            CUBIC_IN -> x * x * x
            CUBIC_OUT -> 1.0 - (1.0 - x).pow(3)
            CUBIC_IN_OUT -> if (x < 0.5) 4.0 * x * x * x else 1.0 - (-2.0 * x + 2.0).pow(3) / 2.0
            EXPO_OUT -> if (x >= 1.0) 1.0 else 1.0 - 2.0.pow(-10.0 * x)
            BACK_OUT -> {
                val c1 = 1.70158
                val c3 = c1 + 1.0
                1.0 + c3 * (x - 1.0).pow(3) + c1 * (x - 1.0).pow(2)
            }
            ELASTIC_OUT -> {
                if (x == 0.0 || x == 1.0) {
                    x
                } else {
                    val c4 = 2.0 * PI / 3.0
                    2.0.pow(-10.0 * x) * sin((x * 10.0 - 0.75) * c4) + 1.0
                }
            }
            BOUNCE_OUT -> bounceOut(x)
        }
    }

    private fun bounceOut(x: Double): Double {
        val n1 = 7.5625
        val d1 = 2.75
        return when {
            x < 1.0 / d1 -> n1 * x * x
            x < 2.0 / d1 -> {
                val y = x - 1.5 / d1
                n1 * y * y + 0.75
            }
            x < 2.5 / d1 -> {
                val y = x - 2.25 / d1
                n1 * y * y + 0.9375
            }
            else -> {
                val y = x - 2.625 / d1
                n1 * y * y + 0.984375
            }
        }
    }

    public companion object {
        public const val PI: Double = 3.141592653589793
    }
}

/** One keyframe of a [TweenTrack]. */
public data class TweenKeyframe(
    public val timeSeconds: Double,
    public val value: Double,
    public val easingToNext: EasingCurve = EasingCurve.LINEAR,
) {
    init {
        require(timeSeconds >= 0.0) { "timeSeconds must be >= 0" }
    }
}

/**
 * Keyframed scalar track with per-segment easing, looping modes and
 * sampling by binary search. Used for UI animation, camera moves and
 * Rotlang timelines; deterministic on every target.
 */
public class TweenTrack(
    keyframes: List<TweenKeyframe>,
) {
    public val keyframes: List<TweenKeyframe> = keyframes.sortedBy { it.timeSeconds }

    public val durationSeconds: Double
        get() = keyframes.lastOrNull()?.timeSeconds ?: 0.0

    init {
        require(keyframes.isNotEmpty()) { "keyframes must not be empty" }
    }

    public enum class LoopMode { ONCE, LOOP, PING_PONG }

    public fun sample(
        timeSeconds: Double,
        loopMode: LoopMode = LoopMode.ONCE,
    ): Double {
        val duration = durationSeconds
        if (duration <= 0.0) return keyframes.first().value
        val time =
            when (loopMode) {
                LoopMode.ONCE -> timeSeconds.coerceIn(0.0, duration)
                LoopMode.LOOP -> {
                    val wrapped = timeSeconds % duration
                    if (wrapped < 0.0) wrapped + duration else wrapped
                }
                LoopMode.PING_PONG -> {
                    val period = duration * 2.0
                    var wrapped = timeSeconds % period
                    if (wrapped < 0.0) wrapped += period
                    if (wrapped > duration) period - wrapped else wrapped
                }
            }
        if (time <= keyframes.first().timeSeconds) return keyframes.first().value
        if (time >= duration) return keyframes.last().value
        var low = 0
        var high = keyframes.size - 1
        while (low < high - 1) {
            val mid = (low + high) / 2
            if (keyframes[mid].timeSeconds <= time) low = mid else high = mid
        }
        val from = keyframes[low]
        val to = keyframes[low + 1]
        val span = to.timeSeconds - from.timeSeconds
        if (span <= 0.0) return to.value
        val local = (time - from.timeSeconds) / span
        val eased = from.easingToNext.apply(local)
        return from.value + (to.value - from.value) * eased
    }
}

/** Cubic Bezier curve in 2D with arc-length approximation. */
public data class CubicBezier2d(
    public val startX: Double,
    public val startY: Double,
    public val control1X: Double,
    public val control1Y: Double,
    public val control2X: Double,
    public val control2Y: Double,
    public val endX: Double,
    public val endY: Double,
) {
    public fun pointAt(t: Double): Pair<Double, Double> {
        val x = t.coerceIn(0.0, 1.0)
        val inverse = 1.0 - x
        val a = inverse * inverse * inverse
        val b = 3.0 * inverse * inverse * x
        val c = 3.0 * inverse * x * x
        val d = x * x * x
        return Pair(
            a * startX + b * control1X + c * control2X + d * endX,
            a * startY + b * control1Y + c * control2Y + d * endY,
        )
    }

    public fun tangentAt(t: Double): Pair<Double, Double> {
        val x = t.coerceIn(0.0, 1.0)
        val inverse = 1.0 - x
        val dx =
            3.0 * inverse * inverse * (control1X - startX) +
                6.0 * inverse * x * (control2X - control1X) +
                3.0 * x * x * (endX - control2X)
        val dy =
            3.0 * inverse * inverse * (control1Y - startY) +
                6.0 * inverse * x * (control2Y - control1Y) +
                3.0 * x * x * (endY - control2Y)
        val length = sqrt(dx * dx + dy * dy)
        return if (length == 0.0) 0.0 to 0.0 else dx / length to dy / length
    }

    /** Arc length by subdivision; [segments] trades speed for accuracy. */
    public fun approximateLength(segments: Int = 32): Double {
        require(segments > 0) { "segments must be > 0" }
        var length = 0.0
        var previous = pointAt(0.0)
        for (step in 1..segments) {
            val point = pointAt(step.toDouble() / segments)
            val dx = point.first - previous.first
            val dy = point.second - previous.second
            length += sqrt(dx * dx + dy * dy)
            previous = point
        }
        return length
    }

    /** Splits at [t] into two curves (de Casteljau). */
    public fun split(t: Double): Pair<CubicBezier2d, CubicBezier2d> {
        val x = t.coerceIn(0.0, 1.0)

        fun lerp(
            a: Double,
            b: Double,
        ): Double = a + (b - a) * x
        val ax = lerp(startX, control1X)
        val ay = lerp(startY, control1Y)
        val bx = lerp(control1X, control2X)
        val by = lerp(control1Y, control2Y)
        val cx = lerp(control2X, endX)
        val cy = lerp(control2Y, endY)
        val dx = lerp(ax, bx)
        val dy = lerp(ay, by)
        val ex = lerp(bx, cx)
        val ey = lerp(by, cy)
        val fx = lerp(dx, ex)
        val fy = lerp(dy, ey)
        return Pair(
            CubicBezier2d(startX, startY, ax, ay, dx, dy, fx, fy),
            CubicBezier2d(fx, fy, ex, ey, cx, cy, endX, endY),
        )
    }
}

/**
 * Catmull-Rom spline through control points (centripetal-free uniform
 * form), the standard camera-path and patrol-route curve.
 */
public class CatmullRomSpline(
    public val points: List<Pair<Double, Double>>,
) {
    init {
        require(points.size >= 2) { "need at least two points" }
    }

    public val segmentCount: Int
        get() = points.size - 1

    private fun pointAtIndex(index: Int): Pair<Double, Double> = points[index.coerceIn(0, points.size - 1)]

    /** Samples the whole spline at [t] in [0, 1]. */
    public fun sample(t: Double): Pair<Double, Double> {
        val clamped = t.coerceIn(0.0, 1.0)
        val scaled = clamped * segmentCount
        val segment = min(segmentCount - 1, floor(scaled).toInt())
        val local = scaled - segment
        val p0 = pointAtIndex(segment - 1)
        val p1 = pointAtIndex(segment)
        val p2 = pointAtIndex(segment + 1)
        val p3 = pointAtIndex(segment + 2)

        fun axis(
            a: Double,
            b: Double,
            c: Double,
            d: Double,
        ): Double {
            val t2 = local * local
            val t3 = t2 * local
            return 0.5 * (
                2.0 * b +
                    (-a + c) * local +
                    (2.0 * a - 5.0 * b + 4.0 * c - d) * t2 +
                    (-a + 3.0 * b - 3.0 * c + d) * t3
            )
        }
        return axis(p0.first, p1.first, p2.first, p3.first) to axis(p0.second, p1.second, p2.second, p3.second)
    }

    public fun approximateLength(samplesPerSegment: Int = 16): Double {
        require(samplesPerSegment > 0) { "samplesPerSegment must be > 0" }
        val total = segmentCount * samplesPerSegment
        var length = 0.0
        var previous = sample(0.0)
        for (step in 1..total) {
            val point = sample(step.toDouble() / total)
            val dx = point.first - previous.first
            val dy = point.second - previous.second
            length += sqrt(dx * dx + dy * dy)
            previous = point
        }
        return length
    }
}

/**
 * Uniform spatial hash grid for broad-phase queries: insert entities by
 * position, query neighbours within a radius. Cell size should match
 * the typical query radius; results are exact (distance-filtered).
 */
public class SpatialHashGrid(
    public val cellSize: Double,
) {
    private val cells = HashMap<Long, MutableList<Int>>()
    private val positions = HashMap<Int, Pair<Double, Double>>()

    init {
        require(cellSize > 0.0) { "cellSize must be > 0" }
    }

    public val size: Int
        get() = positions.size

    private fun cellKey(
        cellX: Int,
        cellY: Int,
    ): Long = (cellX.toLong() shl 32) or (cellY.toLong() and 0xFFFFFFFFL)

    private fun cellOf(value: Double): Int = floor(value / cellSize).toInt()

    public fun insert(
        entityId: Int,
        x: Double,
        y: Double,
    ) {
        remove(entityId)
        positions[entityId] = x to y
        val key = cellKey(cellOf(x), cellOf(y))
        cells.getOrPut(key) { ArrayList() }.add(entityId)
    }

    public fun remove(entityId: Int): Boolean {
        val position = positions.remove(entityId) ?: return false
        val key = cellKey(cellOf(position.first), cellOf(position.second))
        cells[key]?.remove(entityId)
        if (cells[key]?.isEmpty() == true) cells.remove(key)
        return true
    }

    /** Entities within [radius] of ([x], [y]), sorted by distance. */
    public fun queryRadius(
        x: Double,
        y: Double,
        radius: Double,
    ): List<Int> {
        require(radius >= 0.0) { "radius must be >= 0" }
        val minCellX = cellOf(x - radius)
        val maxCellX = cellOf(x + radius)
        val minCellY = cellOf(y - radius)
        val maxCellY = cellOf(y + radius)
        val found = ArrayList<Pair<Int, Double>>()
        for (cellX in minCellX..maxCellX) {
            for (cellY in minCellY..maxCellY) {
                val bucket = cells[cellKey(cellX, cellY)] ?: continue
                for (entityId in bucket) {
                    val position = positions.getValue(entityId)
                    val dx = position.first - x
                    val dy = position.second - y
                    val distanceSquared = dx * dx + dy * dy
                    if (distanceSquared <= radius * radius) {
                        found += entityId to distanceSquared
                    }
                }
            }
        }
        return found.sortedWith(compareBy({ it.second }, { it.first })).map { it.first }
    }

    /** Nearest entity to ([x], [y]) within [maxRadius], or null. */
    public fun nearest(
        x: Double,
        y: Double,
        maxRadius: Double,
    ): Int? = queryRadius(x, y, maxRadius).firstOrNull()

    public fun clear() {
        cells.clear()
        positions.clear()
    }
}

/** Grid cell coordinate for [AStarGrid]. */
public data class GridCell(
    public val x: Int,
    public val y: Int,
)

/**
 * A* pathfinding on a tile grid with per-cell movement costs (0 or
 * negative = blocked), 4- or 8-directional movement and octile/Manhattan
 * heuristics scaled by the cheapest cell so the heuristic stays
 * admissible. Returns the path including start and goal, or empty.
 */
public class AStarGrid(
    public val width: Int,
    public val height: Int,
    costs: DoubleArray,
    public val diagonalMovement: Boolean = true,
) {
    private val costs: DoubleArray = costs.copyOf()
    private val minCost: Double

    init {
        require(width > 0 && height > 0) { "grid dimensions must be > 0" }
        require(costs.size == width * height) { "costs size must equal width*height" }
        minCost = costs.filter { it > 0.0 }.minOrNull() ?: 1.0
    }

    public fun isWalkable(
        x: Int,
        y: Int,
    ): Boolean = x in 0 until width && y in 0 until height && costs[y * width + x] > 0.0

    public fun costAt(
        x: Int,
        y: Int,
    ): Double = if (x in 0 until width && y in 0 until height) costs[y * width + x] else -1.0

    private fun heuristic(
        from: GridCell,
        goal: GridCell,
    ): Double {
        val dx = abs(from.x - goal.x).toDouble()
        val dy = abs(from.y - goal.y).toDouble()
        return if (diagonalMovement) {
            val diagonal = min(dx, dy)
            val straight = max(dx, dy) - diagonal
            (diagonal * sqrt(2.0) + straight) * minCost
        } else {
            (dx + dy) * minCost
        }
    }

    @Suppress("CyclomaticComplexMethod") // A* neighbour expansion
    public fun findPath(
        start: GridCell,
        goal: GridCell,
    ): List<GridCell> {
        if (!isWalkable(start.x, start.y) || !isWalkable(goal.x, goal.y)) return emptyList()
        if (start == goal) return listOf(start)
        val open = ArrayList<GridCell>()
        val cameFrom = HashMap<GridCell, GridCell>()
        val gScore = HashMap<GridCell, Double>()
        val fScore = HashMap<GridCell, Double>()
        val closed = HashSet<GridCell>()
        open += start
        gScore[start] = 0.0
        fScore[start] = heuristic(start, goal)
        val directions =
            if (diagonalMovement) {
                listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, 1 to -1, -1 to 1, -1 to -1)
            } else {
                listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
            }
        while (open.isNotEmpty()) {
            var currentIndex = 0
            for (index in open.indices) {
                if ((fScore[open[index]] ?: Double.MAX_VALUE) < (fScore[open[currentIndex]] ?: Double.MAX_VALUE)) {
                    currentIndex = index
                }
            }
            val current = open.removeAt(currentIndex)
            if (current == goal) {
                val path = ArrayList<GridCell>()
                var node: GridCell? = current
                while (node != null) {
                    path.add(0, node)
                    node = cameFrom[node]
                }
                return path
            }
            closed += current
            for ((dx, dy) in directions) {
                val next = GridCell(current.x + dx, current.y + dy)
                if (!isWalkable(next.x, next.y) || next in closed) continue
                if (dx != 0 && dy != 0) {
                    // No corner cutting through blocked orthogonal cells.
                    if (!isWalkable(current.x + dx, current.y) || !isWalkable(current.x, current.y + dy)) continue
                }
                val stepCost = costs[next.y * width + next.x] * if (dx != 0 && dy != 0) sqrt(2.0) else 1.0
                val tentative = (gScore[current] ?: Double.MAX_VALUE) + stepCost
                if (tentative < (gScore[next] ?: Double.MAX_VALUE)) {
                    cameFrom[next] = current
                    gScore[next] = tentative
                    fScore[next] = tentative + heuristic(next, goal)
                    if (next !in open) open += next
                }
            }
        }
        return emptyList()
    }

    /** Total movement cost of [path] under this grid's costs. */
    public fun pathCost(path: List<GridCell>): Double {
        var total = 0.0
        for (index in 1 until path.size) {
            val from = path[index - 1]
            val to = path[index]
            val diagonal = from.x != to.x && from.y != to.y
            total += costs[to.y * width + to.x] * if (diagonal) sqrt(2.0) else 1.0
        }
        return total
    }
}

/**
 * Seeded 2D Perlin gradient noise with fractal Brownian motion. The
 * permutation table derives from the seed with a fixed shuffle, so a
 * terrain generated from a seed is identical on every platform.
 */
public class PerlinNoise2d(
    seed: Long = 1337L,
) {
    private val permutation = IntArray(512)

    init {
        val base = IntArray(256) { it }
        var state = if (seed == 0L) 0x2545F4914F6CDD1DL else seed

        fun nextRandom(): Long {
            state = state xor (state shl 13)
            state = state xor (state ushr 7)
            state = state xor (state shl 17)
            return state
        }
        for (index in 255 downTo 1) {
            val swap = ((nextRandom() ushr 16) % (index + 1)).toInt().let { if (it < 0) -it else it }
            val temp = base[index]
            base[index] = base[swap]
            base[swap] = temp
        }
        for (index in 0 until 512) permutation[index] = base[index and 255]
    }

    private fun fade(t: Double): Double = t * t * t * (t * (t * 6.0 - 15.0) + 10.0)

    private fun gradient(
        hash: Int,
        x: Double,
        y: Double,
    ): Double =
        when (hash and 7) {
            0 -> x + y
            1 -> x - y
            2 -> -x + y
            3 -> -x - y
            4 -> x
            5 -> -x
            6 -> y
            else -> -y
        }

    /** Noise in roughly [-1, 1] at ([x], [y]). */
    public fun noise(
        x: Double,
        y: Double,
    ): Double {
        val cellX = floor(x).toInt() and 255
        val cellY = floor(y).toInt() and 255
        val localX = x - floor(x)
        val localY = y - floor(y)
        val u = fade(localX)
        val v = fade(localY)
        val aa = permutation[permutation[cellX] + cellY]
        val ab = permutation[permutation[cellX] + cellY + 1]
        val ba = permutation[permutation[cellX + 1] + cellY]
        val bb = permutation[permutation[cellX + 1] + cellY + 1]
        val x1 = lerp(gradient(aa, localX, localY), gradient(ba, localX - 1.0, localY), u)
        val x2 = lerp(gradient(ab, localX, localY - 1.0), gradient(bb, localX - 1.0, localY - 1.0), u)
        return lerp(x1, x2, v).coerceIn(-1.0, 1.0)
    }

    private fun lerp(
        a: Double,
        b: Double,
        t: Double,
    ): Double = a + (b - a) * t

    /** Fractal Brownian motion: summed octaves, normalised to [-1, 1]. */
    public fun fbm(
        x: Double,
        y: Double,
        octaves: Int = 4,
        lacunarity: Double = 2.0,
        gain: Double = 0.5,
    ): Double {
        require(octaves in 1..10) { "octaves must be in 1..10" }
        var amplitude = 1.0
        var frequency = 1.0
        var sum = 0.0
        var normaliser = 0.0
        repeat(octaves) {
            sum += amplitude * noise(x * frequency, y * frequency)
            normaliser += amplitude
            amplitude *= gain
            frequency *= lacunarity
        }
        return (sum / normaliser).coerceIn(-1.0, 1.0)
    }
}

/** HSL colour with conversion to/from 8-bit RGB. */
public data class HslColor(
    public val hueDegrees: Double,
    public val saturation: Double,
    public val lightness: Double,
) {
    init {
        require(saturation in 0.0..1.0) { "saturation must be in 0..1" }
        require(lightness in 0.0..1.0) { "lightness must be in 0..1" }
    }

    public val normalisedHue: Double
        get() {
            val wrapped = hueDegrees % 360.0
            return if (wrapped < 0.0) wrapped + 360.0 else wrapped
        }

    /** Returns (red, green, blue) each in 0..255. */
    public fun toRgb(): Triple<Int, Int, Int> {
        val hue = normalisedHue / 60.0
        val chroma = (1.0 - abs(2.0 * lightness - 1.0)) * saturation
        val x = chroma * (1.0 - abs(hue % 2.0 - 1.0))
        val match = lightness - chroma / 2.0
        val (r, g, b) =
            when {
                hue < 1.0 -> Triple(chroma, x, 0.0)
                hue < 2.0 -> Triple(x, chroma, 0.0)
                hue < 3.0 -> Triple(0.0, chroma, x)
                hue < 4.0 -> Triple(0.0, x, chroma)
                hue < 5.0 -> Triple(x, 0.0, chroma)
                else -> Triple(chroma, 0.0, x)
            }

        fun channel(value: Double): Int = ((value + match) * 255.0 + 0.5).toInt().coerceIn(0, 255)
        return Triple(channel(r), channel(g), channel(b))
    }

    public fun rotated(degrees: Double): HslColor = copy(hueDegrees = hueDegrees + degrees)

    /** Complementary colour (hue + 180). */
    public fun complement(): HslColor = rotated(180.0)

    public companion object {
        public fun fromRgb(
            red: Int,
            green: Int,
            blue: Int,
        ): HslColor {
            require(red in 0..255 && green in 0..255 && blue in 0..255) { "channels must be in 0..255" }
            val r = red / 255.0
            val g = green / 255.0
            val b = blue / 255.0
            val maxChannel = max(r, max(g, b))
            val minChannel = min(r, min(g, b))
            val lightness = (maxChannel + minChannel) / 2.0
            if (maxChannel == minChannel) return HslColor(0.0, 0.0, lightness)
            val delta = maxChannel - minChannel
            val saturation =
                if (lightness > 0.5) delta / (2.0 - maxChannel - minChannel) else delta / (maxChannel + minChannel)
            val hue =
                when (maxChannel) {
                    r -> 60.0 * (((g - b) / delta) % 6.0)
                    g -> 60.0 * ((b - r) / delta + 2.0)
                    else -> 60.0 * ((r - g) / delta + 4.0)
                }
            return HslColor(hue, saturation.coerceIn(0.0, 1.0), lightness)
        }
    }
}

/**
 * UTF-8 codec in common code (no platform charset): encodes strings
 * including surrogate pairs, decodes with replacement of invalid
 * sequences instead of throwing, matching web behaviour.
 */
public object Utf8Codec {
    public fun encode(text: String): ByteArray {
        val out = ArrayList<Byte>()
        var index = 0
        while (index < text.length) {
            var codePoint = text[index].code
            if (codePoint in 0xD800..0xDBFF && index + 1 < text.length) {
                val low = text[index + 1].code
                if (low in 0xDC00..0xDFFF) {
                    codePoint = 0x10000 + ((codePoint - 0xD800) shl 10) + (low - 0xDC00)
                    index++
                } else {
                    codePoint = 0xFFFD
                }
            } else if (codePoint in 0xDC00..0xDFFF) {
                codePoint = 0xFFFD
            }
            when {
                codePoint < 0x80 -> out += codePoint.toByte()
                codePoint < 0x800 -> {
                    out += (0xC0 or (codePoint shr 6)).toByte()
                    out += (0x80 or (codePoint and 0x3F)).toByte()
                }
                codePoint < 0x10000 -> {
                    out += (0xE0 or (codePoint shr 12)).toByte()
                    out += (0x80 or ((codePoint shr 6) and 0x3F)).toByte()
                    out += (0x80 or (codePoint and 0x3F)).toByte()
                }
                else -> {
                    out += (0xF0 or (codePoint shr 18)).toByte()
                    out += (0x80 or ((codePoint shr 12) and 0x3F)).toByte()
                    out += (0x80 or ((codePoint shr 6) and 0x3F)).toByte()
                    out += (0x80 or (codePoint and 0x3F)).toByte()
                }
            }
            index++
        }
        return out.toByteArray()
    }

    public fun decode(bytes: ByteArray): String {
        val builder = StringBuilder()
        var index = 0
        while (index < bytes.size) {
            val first = bytes[index].toInt() and 0xFF
            val (length, initial) =
                when {
                    first < 0x80 -> 1 to first
                    first and 0xE0 == 0xC0 -> 2 to (first and 0x1F)
                    first and 0xF0 == 0xE0 -> 3 to (first and 0x0F)
                    first and 0xF8 == 0xF0 -> 4 to (first and 0x07)
                    else -> 0 to 0
                }
            if (length == 0 || index + length > bytes.size) {
                builder.append('�')
                index++
                continue
            }
            var codePoint = initial
            var valid = true
            for (offset in 1 until length) {
                val continuation = bytes[index + offset].toInt() and 0xFF
                if (continuation and 0xC0 != 0x80) {
                    valid = false
                    break
                }
                codePoint = (codePoint shl 6) or (continuation and 0x3F)
            }
            val overlong =
                (length == 2 && codePoint < 0x80) ||
                    (length == 3 && codePoint < 0x800) ||
                    (length == 4 && codePoint < 0x10000)
            if (!valid || overlong || codePoint > 0x10FFFF || codePoint in 0xD800..0xDFFF) {
                builder.append('�')
                index++
                continue
            }
            if (codePoint < 0x10000) {
                builder.append(codePoint.toChar())
            } else {
                val adjusted = codePoint - 0x10000
                builder.append((0xD800 + (adjusted shr 10)).toChar())
                builder.append((0xDC00 + (adjusted and 0x3FF)).toChar())
            }
            index += length
        }
        return builder.toString()
    }

    /** Byte length [text] would occupy encoded, without encoding it. */
    public fun encodedLength(text: String): Int = encode(text).size
}

/**
 * LEB128 varint and zigzag codec for save files and network payloads,
 * identical on every target (no endianness surprises).
 */
public object VarintCodec {
    public fun encodeUnsigned(value: Long): ByteArray {
        require(value >= 0L) { "value must be >= 0" }
        val out = ArrayList<Byte>()
        var remaining = value
        do {
            var byte = (remaining and 0x7FL).toInt()
            remaining = remaining ushr 7
            if (remaining != 0L) byte = byte or 0x80
            out += byte.toByte()
        } while (remaining != 0L)
        return out.toByteArray()
    }

    /** Decodes at [offset]; returns value and bytes consumed, or null. */
    public fun decodeUnsigned(
        bytes: ByteArray,
        offset: Int = 0,
    ): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var index = offset
        while (index < bytes.size) {
            val byte = bytes[index].toInt() and 0xFF
            if (shift >= 64) return null
            result = result or ((byte and 0x7F).toLong() shl shift)
            index++
            if (byte and 0x80 == 0) return result to (index - offset)
            shift += 7
        }
        return null
    }

    public fun zigzagEncode(value: Long): Long = (value shl 1) xor (value shr 63)

    public fun zigzagDecode(value: Long): Long = (value ushr 1) xor -(value and 1L)

    public fun encodeSigned(value: Long): ByteArray = encodeUnsigned(zigzagEncode(value))

    public fun decodeSigned(
        bytes: ByteArray,
        offset: Int = 0,
    ): Pair<Long, Int>? {
        val decoded = decodeUnsigned(bytes, offset) ?: return null
        return zigzagDecode(decoded.first) to decoded.second
    }

    /** Encoded size of [value] as an unsigned varint. */
    public fun unsignedSize(value: Long): Int {
        require(value >= 0L) { "value must be >= 0" }
        var size = 1
        var remaining = value ushr 7
        while (remaining != 0L) {
            size++
            remaining = remaining ushr 7
        }
        return size
    }
}

/**
 * Deterministic weighted sampler (loot tables, spawn picks): seeded
 * xorshift generator, binary search over cumulative weights. Same seed,
 * same sequence, on every platform.
 */
public class WeightedSampler<T>(
    entries: List<Pair<T, Double>>,
    seed: Long = 99L,
) {
    private val values: List<T> = entries.map { it.first }
    private val cumulative: DoubleArray
    private var state: Long = if (seed == 0L) 0x2545F4914F6CDD1DL else seed

    public val totalWeight: Double

    init {
        require(entries.isNotEmpty()) { "entries must not be empty" }
        require(entries.all { it.second > 0.0 }) { "weights must be > 0" }
        cumulative = DoubleArray(entries.size)
        var sum = 0.0
        for ((index, entry) in entries.withIndex()) {
            sum += entry.second
            cumulative[index] = sum
        }
        totalWeight = sum
    }

    private fun nextUnit(): Double {
        var x = state
        x = x xor (x shl 13)
        x = x xor (x ushr 7)
        x = x xor (x shl 17)
        state = x
        return ((x ushr 11).toDouble() / (1L shl 53).toDouble()).coerceIn(0.0, 0.999999999)
    }

    public fun next(): T {
        val target = nextUnit() * totalWeight
        var low = 0
        var high = cumulative.size - 1
        while (low < high) {
            val mid = (low + high) / 2
            if (cumulative[mid] <= target) low = mid + 1 else high = mid
        }
        return values[low]
    }

    /** Probability of each entry, in declaration order. */
    public fun probabilities(): List<Double> {
        val result = ArrayList<Double>()
        var previous = 0.0
        for (bound in cumulative) {
            result += (bound - previous) / totalWeight
            previous = bound
        }
        return result
    }

    public fun sampleMany(count: Int): List<T> {
        require(count >= 0) { "count must be >= 0" }
        return List(count) { next() }
    }
}

/** Small numeric helpers shared by portable gameplay code. */
public object PortableMath {
    public fun clamp(
        value: Double,
        min: Double,
        max: Double,
    ): Double {
        require(max >= min) { "max must be >= min" }
        return value.coerceIn(min, max)
    }

    public fun lerp(
        from: Double,
        to: Double,
        t: Double,
    ): Double = from + (to - from) * t.coerceIn(0.0, 1.0)

    /** Frame-rate independent exponential smoothing factor. */
    public fun dampFactor(
        lambda: Double,
        deltaSeconds: Double,
    ): Double {
        require(lambda >= 0.0 && deltaSeconds >= 0.0) { "lambda and delta must be >= 0" }
        return 1.0 - kotlin.math.exp(-lambda * deltaSeconds)
    }

    public fun damp(
        current: Double,
        target: Double,
        lambda: Double,
        deltaSeconds: Double,
    ): Double = lerp(current, target, dampFactor(lambda, deltaSeconds))

    /** Shortest signed angle from [fromDegrees] to [toDegrees]. */
    public fun angleDeltaDegrees(
        fromDegrees: Double,
        toDegrees: Double,
    ): Double {
        var delta = (toDegrees - fromDegrees) % 360.0
        if (delta > 180.0) delta -= 360.0
        if (delta < -180.0) delta += 360.0
        return delta
    }

    public fun smoothstep(
        edge0: Double,
        edge1: Double,
        value: Double,
    ): Double {
        require(edge1 > edge0) { "edge1 must exceed edge0" }
        val t = ((value - edge0) / (edge1 - edge0)).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /** Maps [value] from one range to another, clamped to the target. */
    public fun remap(
        value: Double,
        fromMin: Double,
        fromMax: Double,
        toMin: Double,
        toMax: Double,
    ): Double {
        require(fromMax > fromMin) { "fromMax must exceed fromMin" }
        val t = ((value - fromMin) / (fromMax - fromMin)).coerceIn(0.0, 1.0)
        return toMin + (toMax - toMin) * t
    }

    public fun ceilToInt(value: Double): Int = ceil(value).toInt()
}
