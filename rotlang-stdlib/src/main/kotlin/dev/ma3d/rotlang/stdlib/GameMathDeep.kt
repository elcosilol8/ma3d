package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Deeper deterministic game math: fractal noise, analytic springs,
 * steering behaviours, spatial hashing, grid A*, Poisson-disc sampling,
 * Bézier/Catmull-Rom curves and loot tables with pity.
 *
 * Everything is a pure function of its inputs (explicit seeds, explicit
 * dt): the same call sequence produces the same world on every platform,
 * which is what replays, rollback and procedural generation need.
 */

/** Immutable 2D vector for steering/curve math. */
public data class RotVec2(
    public val x: Double,
    public val y: Double,
) {
    public operator fun plus(other: RotVec2): RotVec2 = RotVec2(x + other.x, y + other.y)

    public operator fun minus(other: RotVec2): RotVec2 = RotVec2(x - other.x, y - other.y)

    public operator fun times(scale: Double): RotVec2 = RotVec2(x * scale, y * scale)

    public operator fun div(scale: Double): RotVec2 = RotVec2(x / scale, y / scale)

    public fun dot(other: RotVec2): Double = x * other.x + y * other.y

    public fun lengthSquared(): Double = x * x + y * y

    public fun length(): Double = sqrt(lengthSquared())

    public fun normalized(): RotVec2 {
        val length = length()
        return if (length < 1e-12) ZERO else this / length
    }

    public fun distanceTo(other: RotVec2): Double = (this - other).length()

    public fun angle(): Double = atan2(y, x)

    public fun rotated(radians: Double): RotVec2 {
        val c = cos(radians)
        val s = sin(radians)
        return RotVec2(x * c - y * s, x * s + y * c)
    }

    public fun perpendicular(): RotVec2 = RotVec2(-y, x)

    public fun lerp(
        other: RotVec2,
        t: Double,
    ): RotVec2 = this + (other - this) * t

    public fun clampedLength(maxLength: Double): RotVec2 {
        val length = length()
        return if (length <= maxLength || length < 1e-12) {
            this
        } else {
            this * (maxLength / length)
        }
    }

    public companion object {
        public val ZERO: RotVec2 = RotVec2(0.0, 0.0)

        public fun fromAngle(
            radians: Double,
            length: Double = 1.0,
        ): RotVec2 = RotVec2(cos(radians) * length, sin(radians) * length)
    }
}

/** Deterministic seeded value noise and fractal compositions. */
public object RotNoise {
    /** SplitMix64-style integer hash to [0, 1); stable across platforms. */
    public fun hash01(
        seed: Long,
        x: Long,
        y: Long = 0,
        z: Long = 0,
    ): Double {
        var hash = seed + x * -7046029254386353131L
        hash = hash xor (y * -4658895280553007687L)
        hash = hash xor (z * -7723592293110705685L)
        hash = (hash xor (hash ushr 30)) * -4658895280553007687L
        hash = (hash xor (hash ushr 27)) * -7723592293110705685L
        hash = hash xor (hash ushr 31)
        return (hash ushr 11).toDouble() / (1L shl 53).toDouble()
    }

    private fun fade(t: Double): Double = t * t * t * (t * (t * 6.0 - 15.0) + 10.0)

    /** Smooth value noise in [0, 1) at (x, y). */
    public fun value2d(
        seed: Long,
        x: Double,
        y: Double,
    ): Double {
        val cellX = floor(x).toLong()
        val cellY = floor(y).toLong()
        val fracX = fade(x - cellX)
        val fracY = fade(y - cellY)
        val a = hash01(seed, cellX, cellY)
        val b = hash01(seed, cellX + 1, cellY)
        val c = hash01(seed, cellX, cellY + 1)
        val d = hash01(seed, cellX + 1, cellY + 1)
        val top = a + (b - a) * fracX
        val bottom = c + (d - c) * fracX
        return top + (bottom - top) * fracY
    }

    /** Smooth value noise in [0, 1) at (x, y, z). */
    public fun value3d(
        seed: Long,
        x: Double,
        y: Double,
        z: Double,
    ): Double {
        val cellX = floor(x).toLong()
        val cellY = floor(y).toLong()
        val cellZ = floor(z).toLong()
        val fracX = fade(x - cellX)
        val fracY = fade(y - cellY)
        val fracZ = fade(z - cellZ)

        fun corner(
            dx: Long,
            dy: Long,
            dz: Long,
        ): Double = hash01(seed, cellX + dx, cellY + dy, cellZ + dz)
        val x00 = corner(0, 0, 0) + (corner(1, 0, 0) - corner(0, 0, 0)) * fracX
        val x10 = corner(0, 1, 0) + (corner(1, 1, 0) - corner(0, 1, 0)) * fracX
        val x01 = corner(0, 0, 1) + (corner(1, 0, 1) - corner(0, 0, 1)) * fracX
        val x11 = corner(0, 1, 1) + (corner(1, 1, 1) - corner(0, 1, 1)) * fracX
        val y0 = x00 + (x10 - x00) * fracY
        val y1 = x01 + (x11 - x01) * fracY
        return y0 + (y1 - y0) * fracZ
    }

    /**
     * Fractal Brownian motion: [octaves] layers of value noise, each
     * [lacunarity]x the frequency and [gain]x the amplitude. Result in
     * [0, 1) (normalised by total amplitude).
     */
    public fun fbm2d(
        seed: Long,
        x: Double,
        y: Double,
        octaves: Int = 4,
        lacunarity: Double = 2.0,
        gain: Double = 0.5,
    ): Double {
        require(octaves in 1..16) { "octaves must be in 1..16" }
        var amplitude = 1.0
        var frequency = 1.0
        var total = 0.0
        var normaliser = 0.0
        for (octave in 0 until octaves) {
            total += amplitude * value2d(seed + octave * 1013904223L, x * frequency, y * frequency)
            normaliser += amplitude
            amplitude *= gain
            frequency *= lacunarity
        }
        return total / normaliser
    }

    /** Ridged fractal noise in [0, 1]: sharp crests, good for mountains. */
    public fun ridged2d(
        seed: Long,
        x: Double,
        y: Double,
        octaves: Int = 4,
    ): Double {
        require(octaves in 1..16) { "octaves must be in 1..16" }
        var amplitude = 0.5
        var frequency = 1.0
        var total = 0.0
        var normaliser = 0.0
        for (octave in 0 until octaves) {
            val signal = 1.0 - abs(2.0 * value2d(seed + octave * 1664525L, x * frequency, y * frequency) - 1.0)
            total += amplitude * signal * signal
            normaliser += amplitude
            amplitude *= 0.5
            frequency *= 2.0
        }
        return (total / normaliser).coerceIn(0.0, 1.0)
    }

    /** Domain-warped fbm: organic, swirled terrain/cloud shapes. */
    public fun warped2d(
        seed: Long,
        x: Double,
        y: Double,
        warpStrength: Double = 1.0,
        octaves: Int = 4,
    ): Double {
        val warpX = fbm2d(seed + 17, x + 5.2, y + 1.3, octaves)
        val warpY = fbm2d(seed + 43, x + 8.3, y + 2.8, octaves)
        return fbm2d(
            seed,
            x + warpStrength * (warpX - 0.5) * 2.0,
            y + warpStrength * (warpY - 0.5) * 2.0,
            octaves,
        )
    }

    /** Tileable-ish cellular (Worley) noise: distance to nearest feature point. */
    public fun cellular2d(
        seed: Long,
        x: Double,
        y: Double,
    ): Double {
        val cellX = floor(x).toLong()
        val cellY = floor(y).toLong()
        var nearest = Double.MAX_VALUE
        for (dy in -1L..1L) {
            for (dx in -1L..1L) {
                val featureX = cellX + dx + hash01(seed, cellX + dx, cellY + dy)
                val featureY = cellY + dy + hash01(seed + 99, cellX + dx, cellY + dy)
                val distanceX = featureX - x
                val distanceY = featureY - y
                nearest = min(nearest, distanceX * distanceX + distanceY * distanceY)
            }
        }
        return sqrt(nearest)
    }
}

/** Analytic damped spring (frame-rate independent, no integration drift). */
public object RotSpring {
    /** Spring state: current value and velocity. */
    public data class State(
        public val value: Double,
        public val velocity: Double,
    )

    /**
     * Advances a spring toward [target] by [dt] seconds. [frequency] is
     * the natural frequency in Hz, [dampingRatio] 1 = critically damped
     * (fastest without overshoot), < 1 bouncy, > 1 sluggish. Solved in
     * closed form, so any dt (including hitches) stays stable.
     */
    public fun step(
        state: State,
        target: Double,
        frequency: Double,
        dampingRatio: Double,
        dt: Double,
    ): State {
        require(frequency > 0.0) { "frequency must be positive" }
        require(dampingRatio >= 0.0) { "dampingRatio must not be negative" }
        if (dt <= 0.0) return state
        val omega = 2.0 * Math.PI * frequency
        val offset = state.value - target
        val velocity = state.velocity
        return when {
            dampingRatio < 1.0 -> {
                val damped = omega * sqrt(1.0 - dampingRatio * dampingRatio)
                val decay = exp(-dampingRatio * omega * dt)
                val cosTerm = cos(damped * dt)
                val sinTerm = sin(damped * dt)
                val a = offset
                val b = (velocity + dampingRatio * omega * offset) / damped
                val newOffset = decay * (a * cosTerm + b * sinTerm)
                val newVelocity =
                    decay * (
                        (b * damped - dampingRatio * omega * a) * cosTerm -
                            (a * damped + dampingRatio * omega * b) * sinTerm
                    )
                State(target + newOffset, newVelocity)
            }
            dampingRatio == 1.0 -> {
                val decay = exp(-omega * dt)
                val a = offset
                val b = velocity + omega * offset
                State(
                    target + decay * (a + b * dt),
                    decay * (b - omega * (a + b * dt)),
                )
            }
            else -> {
                val root = sqrt(dampingRatio * dampingRatio - 1.0)
                val r1 = -omega * (dampingRatio - root)
                val r2 = -omega * (dampingRatio + root)
                val a = (velocity - r2 * offset) / (r1 - r2)
                val b = offset - a
                State(
                    target + a * exp(r1 * dt) + b * exp(r2 * dt),
                    a * r1 * exp(r1 * dt) + b * r2 * exp(r2 * dt),
                )
            }
        }
    }

    /** 2D spring over [RotVec2] (camera follow, UI, knockback recovery). */
    public fun step2d(
        position: RotVec2,
        velocity: RotVec2,
        target: RotVec2,
        frequency: Double,
        dampingRatio: Double,
        dt: Double,
    ): Pair<RotVec2, RotVec2> {
        val x = step(State(position.x, velocity.x), target.x, frequency, dampingRatio, dt)
        val y = step(State(position.y, velocity.y), target.y, frequency, dampingRatio, dt)
        return RotVec2(x.value, y.value) to RotVec2(x.velocity, y.velocity)
    }
}

/** Classic steering behaviours as pure functions returning desired velocity. */
public object RotSteering {
    public fun seek(
        position: RotVec2,
        target: RotVec2,
        maxSpeed: Double,
    ): RotVec2 = (target - position).normalized() * maxSpeed

    public fun flee(
        position: RotVec2,
        threat: RotVec2,
        maxSpeed: Double,
    ): RotVec2 = (position - threat).normalized() * maxSpeed

    /** Seek that slows inside [slowRadius] and stops at the target. */
    public fun arrive(
        position: RotVec2,
        target: RotVec2,
        maxSpeed: Double,
        slowRadius: Double,
    ): RotVec2 {
        val offset = target - position
        val distance = offset.length()
        if (distance < 1e-9) return RotVec2.ZERO
        val speed = if (distance < slowRadius) maxSpeed * distance / slowRadius else maxSpeed
        return offset.normalized() * speed
    }

    /** Intercept a moving target using a first-order time estimate. */
    public fun pursuit(
        position: RotVec2,
        targetPosition: RotVec2,
        targetVelocity: RotVec2,
        maxSpeed: Double,
    ): RotVec2 {
        val distance = position.distanceTo(targetPosition)
        val lookAhead = if (maxSpeed > 0.0) distance / maxSpeed else 0.0
        return seek(position, targetPosition + targetVelocity * lookAhead, maxSpeed)
    }

    public fun evade(
        position: RotVec2,
        threatPosition: RotVec2,
        threatVelocity: RotVec2,
        maxSpeed: Double,
    ): RotVec2 {
        val distance = position.distanceTo(threatPosition)
        val lookAhead = if (maxSpeed > 0.0) distance / maxSpeed else 0.0
        return flee(position, threatPosition + threatVelocity * lookAhead, maxSpeed)
    }

    /** Deterministic wander: heading jitter from a seeded hash of [tick]. */
    public fun wander(
        headingRadians: Double,
        tick: Long,
        seed: Long,
        jitter: Double,
        maxSpeed: Double,
    ): RotVec2 {
        val turn = (RotNoise.hash01(seed, tick) - 0.5) * 2.0 * jitter
        return RotVec2.fromAngle(headingRadians + turn, maxSpeed)
    }

    /** Boids separation: push away from neighbours inside [radius]. */
    public fun separation(
        position: RotVec2,
        neighbours: List<RotVec2>,
        radius: Double,
        maxSpeed: Double,
    ): RotVec2 {
        var push = RotVec2.ZERO
        for (neighbour in neighbours) {
            val offset = position - neighbour
            val distance = offset.length()
            if (distance > 1e-9 && distance < radius) {
                push += offset.normalized() * ((radius - distance) / radius)
            }
        }
        return if (push.length() < 1e-9) RotVec2.ZERO else push.normalized() * maxSpeed
    }

    /** Boids alignment: match average neighbour velocity. */
    public fun alignment(
        velocities: List<RotVec2>,
        maxSpeed: Double,
    ): RotVec2 {
        if (velocities.isEmpty()) return RotVec2.ZERO
        var average = RotVec2.ZERO
        for (velocity in velocities) average += velocity
        average /= velocities.size.toDouble()
        return average.normalized() * maxSpeed
    }

    /** Boids cohesion: steer toward the neighbour centroid. */
    public fun cohesion(
        position: RotVec2,
        neighbours: List<RotVec2>,
        maxSpeed: Double,
    ): RotVec2 {
        if (neighbours.isEmpty()) return RotVec2.ZERO
        var centroid = RotVec2.ZERO
        for (neighbour in neighbours) centroid += neighbour
        centroid /= neighbours.size.toDouble()
        return seek(position, centroid, maxSpeed)
    }

    /** Weighted blend of behaviours, clamped to [maxSpeed]. */
    public fun blend(
        behaviours: List<Pair<RotVec2, Double>>,
        maxSpeed: Double,
    ): RotVec2 {
        var total = RotVec2.ZERO
        for ((velocity, weight) in behaviours) total += velocity * weight
        return total.clampedLength(maxSpeed)
    }
}

/**
 * Uniform spatial hash for broad-phase queries: insert entity ids at
 * positions, query neighbours within a radius without O(n^2) scans.
 * Iteration order is insertion order per cell; query results are sorted
 * by id so gameplay decisions are deterministic.
 */
public class RotSpatialHash(
    public val cellSize: Double,
) {
    init {
        require(cellSize > 0.0) { "cellSize must be positive" }
    }

    private val cells: MutableMap<Long, MutableList<Int>> = mutableMapOf()
    private val positions: MutableMap<Int, RotVec2> = mutableMapOf()

    public val size: Int
        get() = positions.size

    private fun cellKey(
        cellX: Int,
        cellY: Int,
    ): Long = (cellX.toLong() shl 32) xor (cellY.toLong() and 0xFFFFFFFFL)

    private fun cellOf(position: RotVec2): Pair<Int, Int> = floor(position.x / cellSize).toInt() to floor(position.y / cellSize).toInt()

    public fun insert(
        id: Int,
        position: RotVec2,
    ) {
        remove(id)
        positions[id] = position
        val (cellX, cellY) = cellOf(position)
        cells.getOrPut(cellKey(cellX, cellY)) { mutableListOf() } += id
    }

    public fun remove(id: Int): Boolean {
        val position = positions.remove(id) ?: return false
        val (cellX, cellY) = cellOf(position)
        val key = cellKey(cellX, cellY)
        cells[key]?.remove(id)
        if (cells[key]?.isEmpty() == true) cells.remove(key)
        return true
    }

    public fun clear() {
        cells.clear()
        positions.clear()
    }

    public fun positionOf(id: Int): RotVec2? = positions[id]

    /** Ids within [radius] of [center], sorted ascending. */
    public fun queryRadius(
        center: RotVec2,
        radius: Double,
    ): List<Int> {
        val minCellX = floor((center.x - radius) / cellSize).toInt()
        val maxCellX = floor((center.x + radius) / cellSize).toInt()
        val minCellY = floor((center.y - radius) / cellSize).toInt()
        val maxCellY = floor((center.y + radius) / cellSize).toInt()
        val result = mutableListOf<Int>()
        for (cellY in minCellY..maxCellY) {
            for (cellX in minCellX..maxCellX) {
                val ids = cells[cellKey(cellX, cellY)] ?: continue
                for (id in ids) {
                    val position = positions[id] ?: continue
                    if (position.distanceTo(center) <= radius) result += id
                }
            }
        }
        return result.sorted()
    }

    /** Nearest id to [center] within [maxRadius], or null. Ties: lowest id. */
    public fun nearest(
        center: RotVec2,
        maxRadius: Double,
        excludeId: Int = -1,
    ): Int? =
        queryRadius(center, maxRadius)
            .filter { it != excludeId }
            .minWithOrNull(
                compareBy<Int> { positions[it]?.distanceTo(center) ?: Double.MAX_VALUE }
                    .thenBy { it },
            )
}

/** Grid pathfinding (A*) with deterministic tie-breaking. */
public object RotPathfinding {
    /** One path cell. */
    public data class Cell(
        public val x: Int,
        public val y: Int,
    )

    /**
     * A* over a [width]x[height] grid. [walkable] decides passability,
     * [cost] the extra cost of entering a cell (default 1). Diagonal
     * movement costs sqrt(2) and cannot cut corners through blocked
     * orthogonal neighbours. Returns the path including start and goal,
     * or an empty list when unreachable. Ties break by (f, h, insertion
     * order) so paths are reproducible.
     */
    public fun aStar(
        width: Int,
        height: Int,
        start: Cell,
        goal: Cell,
        diagonal: Boolean = true,
        walkable: (Int, Int) -> Boolean,
        cost: (Int, Int) -> Double = { _, _ -> 1.0 },
    ): List<Cell> {
        require(width > 0 && height > 0) { "grid must not be empty" }

        if (!aStarEndpointsUsable(width, height, start, goal, walkable)) return emptyList()
        if (start == goal) return listOf(start)

        fun heuristic(cell: Cell): Double = aStarHeuristic(cell, goal, diagonal)

        data class OpenEntry(
            val cell: Cell,
            val fScore: Double,
            val hScore: Double,
            val order: Long,
        )

        val open =
            java.util.PriorityQueue<OpenEntry>(
                compareBy<OpenEntry> { it.fScore }.thenBy { it.hScore }.thenBy { it.order },
            )
        val cameFrom = mutableMapOf<Cell, Cell>()
        val gScore = mutableMapOf(start to 0.0)
        val closed = mutableSetOf<Cell>()
        var order = 0L
        open += OpenEntry(start, heuristic(start), heuristic(start), order++)
        val directions = aStarDirections(diagonal)
        while (open.isNotEmpty()) {
            val current = open.poll().cell
            if (current == goal) return reconstructPath(start, current, cameFrom)
            if (!closed.add(current)) continue
            for ((dx, dy) in directions) {
                val next = Cell(current.x + dx, current.y + dy)
                if (next.x !in 0 until width || next.y !in 0 until height || next in closed) continue
                if (!walkable(next.x, next.y)) continue
                // No corner cutting on diagonals.
                if (dx != 0 && dy != 0 && diagonalBlocked(current, dx, dy, walkable)) continue
                val stepCost = aStarStepCost(dx, dy, next, cost)
                val tentative = (gScore[current] ?: Double.MAX_VALUE) + stepCost
                if (tentative < (gScore[next] ?: Double.MAX_VALUE)) {
                    gScore[next] = tentative
                    cameFrom[next] = current
                    val h = heuristic(next)
                    open += OpenEntry(next, tentative + h, h, order++)
                }
            }
        }
        return emptyList()
    }

    private fun aStarStepCost(
        dx: Int,
        dy: Int,
        next: Cell,
        cost: (Int, Int) -> Double,
    ): Double = (if (dx != 0 && dy != 0) sqrt(2.0) else 1.0) * max(0.0, cost(next.x, next.y))

    private fun aStarDirections(diagonal: Boolean): List<Pair<Int, Int>> =
        if (diagonal) {
            listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, 1 to -1, -1 to 1, -1 to -1)
        } else {
            listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
        }

    private fun aStarEndpointsUsable(
        width: Int,
        height: Int,
        start: Cell,
        goal: Cell,
        walkable: (Int, Int) -> Boolean,
    ): Boolean {
        fun inside(cell: Cell): Boolean = cell.x in 0 until width && cell.y in 0 until height
        return inside(start) && inside(goal) && walkable(goal.x, goal.y) && walkable(start.x, start.y)
    }

    private fun aStarHeuristic(
        cell: Cell,
        goal: Cell,
        diagonal: Boolean,
    ): Double {
        val dx = abs(cell.x - goal.x).toDouble()
        val dy = abs(cell.y - goal.y).toDouble()
        return if (diagonal) {
            max(dx, dy) + (sqrt(2.0) - 1.0) * min(dx, dy)
        } else {
            dx + dy
        }
    }

    private fun reconstructPath(
        start: Cell,
        goal: Cell,
        cameFrom: Map<Cell, Cell>,
    ): List<Cell> {
        val path = mutableListOf(goal)
        var node = goal
        while (node != start) {
            node = cameFrom.getValue(node)
            path += node
        }
        return path.reversed()
    }

    private fun diagonalBlocked(
        current: Cell,
        dx: Int,
        dy: Int,
        walkable: (Int, Int) -> Boolean,
    ): Boolean = !walkable(current.x + dx, current.y) || !walkable(current.x, current.y + dy)

    /**
     * Poisson-disc sampling (Bridson): points in a [width]x[height]
     * rectangle, each at least [minDistance] from the others. Seeded and
     * deterministic; ideal for scattering trees/rocks/spawns.
     */
    public fun poissonDisc(
        seed: Long,
        width: Double,
        height: Double,
        minDistance: Double,
        maxAttempts: Int = 30,
    ): List<RotVec2> {
        require(width > 0.0 && height > 0.0 && minDistance > 0.0) {
            "width/height/minDistance must be positive"
        }
        var state = seed

        fun random(): Double {
            state = state * 6364136223846793005L + 1442695040888963407L
            return (state ushr 11).toDouble() / (1L shl 53).toDouble()
        }
        val cellSize = minDistance / sqrt(2.0)
        val gridWidth = max(1, ceil(width / cellSize).toInt())
        val gridHeight = max(1, ceil(height / cellSize).toInt())
        val grid = IntArray(gridWidth * gridHeight) { -1 }
        val points = mutableListOf<RotVec2>()
        val active = mutableListOf<Int>()

        fun gridIndex(point: RotVec2): Int {
            val gx = (point.x / cellSize).toInt().coerceIn(0, gridWidth - 1)
            val gy = (point.y / cellSize).toInt().coerceIn(0, gridHeight - 1)
            return gy * gridWidth + gx
        }

        fun farEnough(candidate: RotVec2): Boolean {
            val gx = (candidate.x / cellSize).toInt()
            val gy = (candidate.y / cellSize).toInt()
            for (dy in -2..2) {
                for (dx in -2..2) {
                    val nx = gx + dx
                    val ny = gy + dy
                    if (nx !in 0 until gridWidth || ny !in 0 until gridHeight) continue
                    val otherIndex = grid[ny * gridWidth + nx]
                    if (otherIndex >= 0 &&
                        points[otherIndex].distanceTo(candidate) < minDistance
                    ) {
                        return false
                    }
                }
            }
            return true
        }

        val first = RotVec2(random() * width, random() * height)
        points += first
        active += 0
        grid[gridIndex(first)] = 0
        while (active.isNotEmpty()) {
            val activeIndex = (random() * active.size).toInt().coerceIn(0, active.size - 1)
            val center = points[active[activeIndex]]
            var placed = false
            for (attempt in 0 until maxAttempts) {
                val angle = random() * 2.0 * Math.PI
                val distance = minDistance * (1.0 + random())
                val candidate =
                    RotVec2(
                        center.x + cos(angle) * distance,
                        center.y + sin(angle) * distance,
                    )
                if (candidate.x !in 0.0..width || candidate.y !in 0.0..height) continue
                if (!farEnough(candidate)) continue
                val index = points.size
                points += candidate
                active += index
                grid[gridIndex(candidate)] = index
                placed = true
                break
            }
            if (!placed) active.removeAt(activeIndex)
        }
        return points
    }
}

/** Bézier and Catmull-Rom curves with arc-length helpers. */
public object RotCurves {
    public fun quadraticBezier(
        p0: RotVec2,
        p1: RotVec2,
        p2: RotVec2,
        t: Double,
    ): RotVec2 {
        val u = 1.0 - t
        return p0 * (u * u) + p1 * (2.0 * u * t) + p2 * (t * t)
    }

    public fun cubicBezier(
        p0: RotVec2,
        p1: RotVec2,
        p2: RotVec2,
        p3: RotVec2,
        t: Double,
    ): RotVec2 {
        val u = 1.0 - t
        return p0 * (u * u * u) +
            p1 * (3.0 * u * u * t) +
            p2 * (3.0 * u * t * t) +
            p3 * (t * t * t)
    }

    public fun cubicBezierTangent(
        p0: RotVec2,
        p1: RotVec2,
        p2: RotVec2,
        p3: RotVec2,
        t: Double,
    ): RotVec2 {
        val u = 1.0 - t
        return (p1 - p0) * (3.0 * u * u) +
            (p2 - p1) * (6.0 * u * t) +
            (p3 - p2) * (3.0 * t * t)
    }

    /** Approximate arc length by subdivision (deterministic). */
    public fun cubicBezierLength(
        p0: RotVec2,
        p1: RotVec2,
        p2: RotVec2,
        p3: RotVec2,
        segments: Int = 64,
    ): Double {
        var length = 0.0
        var previous = p0
        for (segment in 1..segments) {
            val point = cubicBezier(p0, p1, p2, p3, segment.toDouble() / segments)
            length += previous.distanceTo(point)
            previous = point
        }
        return length
    }

    /** Point at arc [distance] along a cubic Bézier (constant-speed motion). */
    public fun cubicBezierAtDistance(
        p0: RotVec2,
        p1: RotVec2,
        p2: RotVec2,
        p3: RotVec2,
        distance: Double,
        segments: Int = 128,
    ): RotVec2 {
        if (distance <= 0.0) return p0
        var travelled = 0.0
        var previous = p0
        for (segment in 1..segments) {
            val t = segment.toDouble() / segments
            val point = cubicBezier(p0, p1, p2, p3, t)
            val step = previous.distanceTo(point)
            if (travelled + step >= distance) {
                val fraction = if (step < 1e-12) 0.0 else (distance - travelled) / step
                return previous.lerp(point, fraction)
            }
            travelled += step
            previous = point
        }
        return p3
    }

    /** Catmull-Rom spline through [points] (endpoints duplicated). */
    public fun catmullRom(
        points: List<RotVec2>,
        t: Double,
    ): RotVec2 {
        require(points.size >= 2) { "catmullRom needs at least 2 points" }
        val clamped = t.coerceIn(0.0, 1.0)
        val scaled = clamped * (points.size - 1)
        val index = min(floor(scaled).toInt(), points.size - 2)
        val local = scaled - index
        val p0 = points[max(0, index - 1)]
        val p1 = points[index]
        val p2 = points[index + 1]
        val p3 = points[min(points.size - 1, index + 2)]
        val t2 = local * local
        val t3 = t2 * local
        return (
            p1 * 2.0 +
                (p2 - p0) * local +
                (p0 * 2.0 - p1 * 5.0 + p2 * 4.0 - p3) * t2 +
                (p1 * 3.0 - p0 - p2 * 3.0 + p3) * t3
        ) * 0.5
    }
}

/** Weighted loot table with a pity timer (guaranteed rare after N misses). */
public class RotLootTable<T>(
    entries: List<Pair<T, Double>>,
    public val pityIndex: Int = -1,
    public val pityAfter: Int = 0,
) {
    private val items: List<T> = entries.map { it.first }
    private val weights: List<Double> = entries.map { it.second }
    private var missesSincePity: Int = 0

    init {
        require(entries.isNotEmpty()) { "loot table must not be empty" }
        require(weights.all { it >= 0.0 } && weights.sum() > 0.0) {
            "loot weights must be non-negative with a positive sum"
        }
        require(pityIndex in -1 until entries.size) { "pityIndex out of range" }
        require(pityAfter >= 0) { "pityAfter must not be negative" }
    }

    public val size: Int
        get() = items.size

    public fun probability(index: Int): Double = weights[index] / weights.sum()

    public fun misses(): Int = missesSincePity

    /**
     * Rolls with [roll] in [0, 1). When pity is armed and [pityAfter]
     * consecutive rolls missed the pity entry, it is forced.
     */
    public fun roll(roll: Double): T {
        val index = rollIndex(roll)
        return items[index]
    }

    public fun rollIndex(roll: Double): Int {
        if (pityIndex >= 0 && pityAfter > 0 && missesSincePity >= pityAfter) {
            missesSincePity = 0
            return pityIndex
        }
        val total = weights.sum()
        var threshold = roll.coerceIn(0.0, 0.999999999) * total
        var chosen = items.size - 1
        for (index in weights.indices) {
            threshold -= weights[index]
            if (threshold < 0.0) {
                chosen = index
                break
            }
        }
        if (pityIndex >= 0) {
            missesSincePity = if (chosen == pityIndex) 0 else missesSincePity + 1
        }
        return chosen
    }

    public fun resetPity() {
        missesSincePity = 0
    }
}

/** Script-facing deep game math. Vectors cross as [x, y] lists. */
internal fun registerGameMathDeepLib(registry: HostRegistry): List<HostFunctionDoc> = GameMathDeepLibRegistrar(registry).registerAll()

/** Registration state for [registerGameMathDeepLib]: shared params + docs. */
private class GameMathDeepLibRegistrar(
    private val registry: HostRegistry,
) {
    private val docs = mutableListOf<HostFunctionDoc>()

    fun number(
        args: List<RotValue>,
        index: Int,
    ): Double =
        when (val value = args[index]) {
            is RotValue.FloatValue -> value.value
            is RotValue.IntValue -> value.value.toDouble()
            else -> throw IllegalArgumentException("expected a number, got ${value.typeName}")
        }

    fun longArg(
        args: List<RotValue>,
        index: Int,
    ): Long = (args[index] as RotValue.IntValue).value

    fun vecArg(
        args: List<RotValue>,
        index: Int,
    ): RotVec2 {
        val values = (args[index] as RotValue.ListValue).values
        require(values.size >= 2) { "vector needs [x, y]" }

        fun component(value: RotValue): Double =
            when (value) {
                is RotValue.FloatValue -> value.value
                is RotValue.IntValue -> value.value.toDouble()
                else -> throw IllegalArgumentException("vector component must be a number")
            }
        return RotVec2(component(values[0]), component(values[1]))
    }

    fun vecValue(vector: RotVec2): RotValue =
        RotValue.ListValue(
            listOf(RotValue.FloatValue(vector.x), RotValue.FloatValue(vector.y)),
        )

    fun register(
        name: String,
        params: List<HostParameter>,
        returnType: String,
        summary: String,
        signatureText: String,
        body: (List<RotValue>) -> RotValue,
    ) {
        registry.register(HostSignature(name, params, returnType)) { args -> body(args) }
        docs += HostFunctionDoc(name, "gamemath", summary, signatureText)
    }

    val seed = HostParameter("seed", "Int")
    val x = HostParameter("x", "Float")
    val y = HostParameter("y", "Float")

    fun registerAll(): List<HostFunctionDoc> {
        registerNoise()
        registerSteeringAndPaths()
        registerSamplingAndCurves()
        return docs
    }

    private fun registerNoise() {
        register(
            "fbmNoise",
            listOf(seed, x, y, HostParameter("octaves", "Int")),
            "Float",
            "Fractal Brownian motion noise in [0, 1)",
            "fbmNoise(seed: Int, x: Float, y: Float, octaves: Int) -> Float",
        ) { args ->
            RotValue.FloatValue(
                RotNoise.fbm2d(longArg(args, 0), number(args, 1), number(args, 2), longArg(args, 3).toInt()),
            )
        }
        register(
            "ridgedNoise",
            listOf(seed, x, y, HostParameter("octaves", "Int")),
            "Float",
            "Ridged fractal noise in [0, 1] for mountains",
            "ridgedNoise(seed: Int, x: Float, y: Float, octaves: Int) -> Float",
        ) { args ->
            RotValue.FloatValue(
                RotNoise.ridged2d(longArg(args, 0), number(args, 1), number(args, 2), longArg(args, 3).toInt()),
            )
        }
        register(
            "warpedNoise",
            listOf(seed, x, y, HostParameter("warp", "Float")),
            "Float",
            "Domain-warped fbm noise in [0, 1)",
            "warpedNoise(seed: Int, x: Float, y: Float, warp: Float) -> Float",
        ) { args ->
            RotValue.FloatValue(
                RotNoise.warped2d(longArg(args, 0), number(args, 1), number(args, 2), number(args, 3)),
            )
        }
        register(
            "cellularNoise",
            listOf(seed, x, y),
            "Float",
            "Worley cellular noise distance to nearest feature point",
            "cellularNoise(seed: Int, x: Float, y: Float) -> Float",
        ) { args ->
            RotValue.FloatValue(
                RotNoise.cellular2d(longArg(args, 0), number(args, 1), number(args, 2)),
            )
        }
    }

    private fun registerSteeringAndPaths() {
        register(
            "springStep",
            listOf(
                HostParameter("value", "Float"),
                HostParameter("velocity", "Float"),
                HostParameter("target", "Float"),
                HostParameter("frequency", "Float"),
                HostParameter("damping", "Float"),
                HostParameter("dt", "Float"),
            ),
            "List",
            "Analytic damped spring step; returns [value, velocity]",
            "springStep(value, velocity, target, frequency, damping, dt) -> List",
        ) { args ->
            val state =
                RotSpring.step(
                    RotSpring.State(number(args, 0), number(args, 1)),
                    number(args, 2),
                    number(args, 3),
                    number(args, 4),
                    number(args, 5),
                )
            RotValue.ListValue(
                listOf(RotValue.FloatValue(state.value), RotValue.FloatValue(state.velocity)),
            )
        }
        register(
            "steerArrive",
            listOf(
                HostParameter("position", "List"),
                HostParameter("target", "List"),
                HostParameter("maxSpeed", "Float"),
                HostParameter("slowRadius", "Float"),
            ),
            "List",
            "Arrive steering desired velocity as [x, y]",
            "steerArrive(position: List, target: List, maxSpeed: Float, slowRadius: Float) -> List",
        ) { args ->
            vecValue(
                RotSteering.arrive(
                    vecArg(args, 0),
                    vecArg(args, 1),
                    number(args, 2),
                    number(args, 3),
                ),
            )
        }
        register(
            "steerPursuit",
            listOf(
                HostParameter("position", "List"),
                HostParameter("target", "List"),
                HostParameter("targetVelocity", "List"),
                HostParameter("maxSpeed", "Float"),
            ),
            "List",
            "Pursuit steering desired velocity as [x, y]",
            "steerPursuit(position, target, targetVelocity, maxSpeed) -> List",
        ) { args ->
            vecValue(
                RotSteering.pursuit(
                    vecArg(args, 0),
                    vecArg(args, 1),
                    vecArg(args, 2),
                    number(args, 3),
                ),
            )
        }
        register(
            "astarGrid",
            listOf(
                HostParameter("width", "Int"),
                HostParameter("height", "Int"),
                HostParameter("blocked", "List"),
                HostParameter("startX", "Int"),
                HostParameter("startY", "Int"),
                HostParameter("goalX", "Int"),
                HostParameter("goalY", "Int"),
            ),
            "List",
            "A* path as [[x, y], ...]; blocked is a list of [x, y] cells",
            "astarGrid(width, height, blocked, startX, startY, goalX, goalY) -> List",
        ) { args ->
            val blockedCells =
                (args[2] as RotValue.ListValue)
                    .values
                    .map { cell ->
                        val pair = (cell as RotValue.ListValue).values
                        (pair[0] as RotValue.IntValue).value.toInt() to
                            (pair[1] as RotValue.IntValue).value.toInt()
                    }.toSet()
            val path =
                RotPathfinding.aStar(
                    width = longArg(args, 0).toInt(),
                    height = longArg(args, 1).toInt(),
                    start = RotPathfinding.Cell(longArg(args, 3).toInt(), longArg(args, 4).toInt()),
                    goal = RotPathfinding.Cell(longArg(args, 5).toInt(), longArg(args, 6).toInt()),
                    walkable = { cellX, cellY -> (cellX to cellY) !in blockedCells },
                )
            RotValue.ListValue(
                path.map { cell ->
                    RotValue.ListValue(
                        listOf(
                            RotValue.IntValue(cell.x.toLong()),
                            RotValue.IntValue(cell.y.toLong()),
                        ),
                    )
                },
            )
        }
    }

    private fun registerSamplingAndCurves() {
        register(
            "poissonDisc",
            listOf(
                seed,
                HostParameter("width", "Float"),
                HostParameter("height", "Float"),
                HostParameter("minDistance", "Float"),
            ),
            "List",
            "Poisson-disc scatter points as [[x, y], ...]",
            "poissonDisc(seed: Int, width: Float, height: Float, minDistance: Float) -> List",
        ) { args ->
            RotValue.ListValue(
                RotPathfinding
                    .poissonDisc(longArg(args, 0), number(args, 1), number(args, 2), number(args, 3))
                    .map { vecValue(it) },
            )
        }
        register(
            "bezierPoint",
            listOf(
                HostParameter("p0", "List"),
                HostParameter("p1", "List"),
                HostParameter("p2", "List"),
                HostParameter("p3", "List"),
                HostParameter("t", "Float"),
            ),
            "List",
            "Cubic Bézier point as [x, y]",
            "bezierPoint(p0, p1, p2, p3, t) -> List",
        ) { args ->
            vecValue(
                RotCurves.cubicBezier(
                    vecArg(args, 0),
                    vecArg(args, 1),
                    vecArg(args, 2),
                    vecArg(args, 3),
                    number(args, 4),
                ),
            )
        }
        register(
            "catmullRomPoint",
            listOf(HostParameter("points", "List"), HostParameter("t", "Float")),
            "List",
            "Catmull-Rom spline point through [[x, y], ...] as [x, y]",
            "catmullRomPoint(points: List, t: Float) -> List",
        ) { args ->
            val points =
                (args[0] as RotValue.ListValue).values.map { value ->
                    val pair = (value as RotValue.ListValue).values
                    RotVec2(
                        (pair[0] as? RotValue.FloatValue)?.value
                            ?: (pair[0] as RotValue.IntValue).value.toDouble(),
                        (pair[1] as? RotValue.FloatValue)?.value
                            ?: (pair[1] as RotValue.IntValue).value.toDouble(),
                    )
                }
            vecValue(RotCurves.catmullRom(points, number(args, 1)))
        }
    }
}
