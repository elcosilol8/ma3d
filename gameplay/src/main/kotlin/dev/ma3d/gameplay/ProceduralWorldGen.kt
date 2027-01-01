package dev.ma3d.gameplay

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// Procedural generation toolkit for the flagship worlds: wave function
// collapse for tile maps, BSP dungeons, cellular-automata caves, hydraulic
// erosion for terrain, and L-systems for vegetation/architecture.
//
// Everything takes a [DeterministicRng] (or a seed) and produces identical
// output for identical input on every platform -- a generated dungeon is
// part of the deterministic simulation, so replays and multiplayer peers
// regenerate the same world from the same seed instead of shipping it.

// ----------------------------------------------------------------------
// Wave Function Collapse
// ----------------------------------------------------------------------

/**
 * One WFC tile. Sockets describe what each edge connects to: two tiles may
 * sit side by side when the touching sockets are equal. Weights bias the
 * collapse choice (common floor vs rare treasure room).
 */
public data class WfcTile(
    public val id: Int,
    public val name: String,
    public val northSocket: Int,
    public val eastSocket: Int,
    public val southSocket: Int,
    public val westSocket: Int,
    public val weight: Float = 1f,
) {
    init {
        require(name.isNotBlank()) { "tile name must not be blank" }
        require(weight > 0f) { "tile weight must be positive" }
    }

    /** Socket on [direction] (0=N, 1=E, 2=S, 3=W). */
    public fun socket(direction: Int): Int =
        when (direction) {
            0 -> northSocket
            1 -> eastSocket
            2 -> southSocket
            3 -> westSocket
            else -> throw IllegalArgumentException("direction $direction out of range")
        }
}

/** Outcome of a WFC run; [contradiction] true means the rules admit no tiling. */
public class WfcResult(
    public val width: Int,
    public val height: Int,
    /** Tile id per cell, row-major; -1 where unresolved after contradiction. */
    public val cells: IntArray,
    public val contradiction: Boolean,
    public val collapses: Int,
    public val backtracks: Int,
) {
    public fun tileAt(
        x: Int,
        y: Int,
    ): Int {
        require(x in 0 until width && y in 0 until height) { "cell ($x,$y) out of range" }
        return cells[y * width + x]
    }

    /** True when every adjacent pair has matching sockets. */
    public fun validate(tiles: List<WfcTile>): Boolean {
        if (contradiction) return false
        val byId = tiles.associateBy { it.id }
        for (y in 0 until height) {
            for (x in 0 until width) {
                val tile = byId[tileAt(x, y)] ?: return false
                if (x + 1 < width) {
                    val east = byId[tileAt(x + 1, y)] ?: return false
                    if (tile.eastSocket != east.westSocket) return false
                }
                if (y + 1 < height) {
                    val south = byId[tileAt(x, y + 1)] ?: return false
                    if (tile.southSocket != south.northSocket) return false
                }
            }
        }
        return true
    }
}

/**
 * Wave Function Collapse with arc-consistency propagation (AC-3 style queue)
 * and lowest-entropy cell selection. Entropy includes tile weights
 * (Shannon entropy of the weighted distribution), so rare tiles appear
 * rarely but the solver still prefers the most constrained cell.
 */
public class WaveFunctionCollapse(
    public val tiles: List<WfcTile>,
) {
    init {
        require(tiles.isNotEmpty()) { "WFC needs at least one tile" }
        require(tiles.map { it.id }.distinct().size == tiles.size) { "duplicate tile id" }
    }

    /**
     * Generates a [width] x [height] tiling. [fixedCells] pins tile ids at
     * (x, y) positions (spawn room, boss door). On contradiction the result
     * reports it instead of looping forever; callers typically retry with
     * the next seed.
     */
    public fun generate(
        width: Int,
        height: Int,
        rng: DeterministicRng,
        fixedCells: Map<Pair<Int, Int>, Int> = emptyMap(),
    ): WfcResult {
        require(width >= 1 && height >= 1) { "grid must be at least 1x1" }
        val tileCount = tiles.size
        val indexById = tiles.mapIndexed { index, tile -> tile.id to index }.toMap()
        // possibilities[cell] = bitmask over tile indices (tileCount <= 64).
        require(tileCount <= 64) { "WFC supports at most 64 tiles, got $tileCount" }
        val fullMask = if (tileCount == 64) -1L else (1L shl tileCount) - 1L
        val possibilities = LongArray(width * height) { fullMask }
        for ((position, tileId) in fixedCells) {
            val (x, y) = position
            require(x in 0 until width && y in 0 until height) { "fixed cell out of range" }
            val index = indexById[tileId] ?: throw IllegalArgumentException("unknown fixed tile $tileId")
            possibilities[y * width + x] = 1L shl index
        }
        var collapses = 0
        // Initial propagation from fixed cells.
        val initialQueue = ArrayDeque<Int>()
        for ((position, _) in fixedCells) {
            initialQueue.add(position.second * width + position.first)
        }
        if (!propagate(possibilities, width, height, initialQueue)) {
            return WfcResult(width, height, IntArray(width * height) { -1 }, true, 0, 0)
        }
        while (true) {
            val cell = lowestEntropyCell(possibilities, rng)
            if (cell < 0) break
            val mask = possibilities[cell]
            if (mask == 0L) {
                return WfcResult(width, height, extract(possibilities), true, collapses, 0)
            }
            possibilities[cell] = 1L shl weightedChoice(mask, rng)
            collapses++
            val queue = ArrayDeque<Int>()
            queue.add(cell)
            if (!propagate(possibilities, width, height, queue)) {
                return WfcResult(width, height, extract(possibilities), true, collapses, 0)
            }
        }
        return WfcResult(width, height, extract(possibilities), false, collapses, 0)
    }

    private fun extract(possibilities: LongArray): IntArray =
        IntArray(possibilities.size) { cell ->
            val mask = possibilities[cell]
            if (mask != 0L && (mask and (mask - 1)) == 0L) {
                tiles[mask.countTrailingZeroBits()].id
            } else {
                -1
            }
        }

    private fun lowestEntropyCell(
        possibilities: LongArray,
        rng: DeterministicRng,
    ): Int {
        var best = -1
        var bestEntropy = Float.POSITIVE_INFINITY
        for (cell in possibilities.indices) {
            val mask = possibilities[cell]
            val options = mask.countOneBits()
            if (options <= 1) continue
            var weightSum = 0f
            var weightedLogSum = 0f
            for (tileIndex in tiles.indices) {
                if (mask and (1L shl tileIndex) != 0L) {
                    val weight = tiles[tileIndex].weight
                    weightSum += weight
                    weightedLogSum += weight * ln(weight)
                }
            }
            val entropy = ln(weightSum) - weightedLogSum / weightSum
            // Tiny deterministic jitter breaks ties without biasing choice.
            val jittered = entropy + rng.nextFloat() * 1e-4f
            if (jittered < bestEntropy) {
                bestEntropy = jittered
                best = cell
            }
        }
        return best
    }

    private fun weightedChoice(
        mask: Long,
        rng: DeterministicRng,
    ): Int {
        var total = 0f
        for (tileIndex in tiles.indices) {
            if (mask and (1L shl tileIndex) != 0L) total += tiles[tileIndex].weight
        }
        var roll = rng.nextFloat() * total
        for (tileIndex in tiles.indices) {
            if (mask and (1L shl tileIndex) != 0L) {
                roll -= tiles[tileIndex].weight
                if (roll <= 0f) return tileIndex
            }
        }
        return mask.countTrailingZeroBits()
    }

    /**
     * Arc consistency: when a cell loses options, neighbours lose any tile
     * whose touching socket no remaining option can match. Returns false on
     * contradiction (a cell with zero options).
     */
    private fun propagate(
        possibilities: LongArray,
        width: Int,
        height: Int,
        queue: ArrayDeque<Int>,
    ): Boolean {
        val inQueue = BooleanArray(width * height)
        for (cell in queue) inQueue[cell] = true
        while (queue.isNotEmpty()) {
            val cell = queue.removeFirst()
            inQueue[cell] = false
            val x = cell % width
            val y = cell / width
            for (direction in 0..3) {
                val nx = x + DIRECTION_X[direction]
                val ny = y + DIRECTION_Y[direction]
                if (nx !in 0 until width || ny !in 0 until height) continue
                val neighbour = ny * width + nx
                val supportedSockets = mutableSetOf<Int>()
                for (tileIndex in tiles.indices) {
                    if (possibilities[cell] and (1L shl tileIndex) != 0L) {
                        supportedSockets.add(tiles[tileIndex].socket(direction))
                    }
                }
                val opposite = (direction + 2) % 4
                var newMask = possibilities[neighbour]
                for (tileIndex in tiles.indices) {
                    if (newMask and (1L shl tileIndex) != 0L &&
                        tiles[tileIndex].socket(opposite) !in supportedSockets
                    ) {
                        newMask = newMask and (1L shl tileIndex).inv()
                    }
                }
                if (newMask == 0L) return false
                if (newMask != possibilities[neighbour]) {
                    possibilities[neighbour] = newMask
                    if (!inQueue[neighbour]) {
                        queue.add(neighbour)
                        inQueue[neighbour] = true
                    }
                }
            }
        }
        return true
    }

    private fun ln(value: Float): Float = kotlin.math.ln(value)

    public companion object {
        private val DIRECTION_X = intArrayOf(0, 1, 0, -1)
        private val DIRECTION_Y = intArrayOf(-1, 0, 1, 0)

        /**
         * A ready-made socket set for terrain-ish maps: water, sand, grass,
         * forest, rock with adjacency rules encoded as sockets. Socket ids:
         * 0 deep, 1 shore, 2 land, 3 forest edge, 4 rock edge.
         */
        public fun terrainTiles(): List<WfcTile> =
            listOf(
                WfcTile(0, "deep_water", 0, 0, 0, 0, weight = 2f),
                WfcTile(1, "shallow_water", 1, 1, 1, 1, weight = 1.5f),
                WfcTile(2, "sand", 1, 2, 2, 1, weight = 1f),
                WfcTile(3, "grass", 2, 2, 2, 2, weight = 4f),
                WfcTile(4, "forest", 3, 3, 3, 3, weight = 2f),
                WfcTile(5, "grass_forest_edge", 2, 3, 2, 2, weight = 1f),
                WfcTile(6, "rock", 4, 4, 4, 4, weight = 1f),
                WfcTile(7, "grass_rock_edge", 2, 4, 2, 2, weight = 0.7f),
            )
    }
}

// ----------------------------------------------------------------------
// BSP dungeon
// ----------------------------------------------------------------------

/** Axis-aligned room rectangle in tile coordinates. */
public data class BspRoom(
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
    public val depth: Int,
) {
    public val centerX: Int
        get() = x + width / 2

    public val centerY: Int
        get() = y + height / 2

    public fun area(): Int = width * height

    public fun contains(
        px: Int,
        py: Int,
    ): Boolean = px in x until x + width && py in y until y + height
}

/** Generated dungeon: tile grid (0 wall, 1 floor, 2 door) plus rooms. */
public class GeneratedDungeon(
    public val width: Int,
    public val height: Int,
    public val tiles: IntArray,
    public val rooms: List<BspRoom>,
    public val entrance: Pair<Int, Int>,
    public val exit: Pair<Int, Int>,
) {
    public fun tileAt(
        x: Int,
        y: Int,
    ): Int {
        require(x in 0 until width && y in 0 until height) { "tile ($x,$y) out of range" }
        return tiles[y * width + x]
    }

    public fun isWalkable(
        x: Int,
        y: Int,
    ): Boolean = x in 0 until width && y in 0 until height && tiles[y * width + x] != TILE_WALL

    public fun walkableCount(): Int = tiles.count { it != TILE_WALL }

    /** Flood-fill reachability between two tiles (4-connected). */
    public fun isReachable(
        from: Pair<Int, Int>,
        to: Pair<Int, Int>,
    ): Boolean {
        if (!isWalkable(from.first, from.second) || !isWalkable(to.first, to.second)) return false
        val visited = BooleanArray(width * height)
        val stack = mutableListOf(from)
        visited[from.second * width + from.first] = true
        while (stack.isNotEmpty()) {
            val (x, y) = stack.removeAt(stack.size - 1)
            if (x == to.first && y == to.second) return true
            for ((dx, dy) in CARDINALS) {
                val nx = x + dx
                val ny = y + dy
                if (isWalkable(nx, ny) && !visited[ny * width + nx]) {
                    visited[ny * width + nx] = true
                    stack.add(nx to ny)
                }
            }
        }
        return false
    }

    /** ASCII rendering for debug overlays and golden tests. */
    public fun render(): String {
        val builder = StringBuilder()
        for (y in 0 until height) {
            for (x in 0 until width) {
                builder.append(
                    when {
                        x == entrance.first && y == entrance.second -> 'E'
                        x == exit.first && y == exit.second -> 'X'
                        tiles[y * width + x] == TILE_WALL -> '#'
                        tiles[y * width + x] == TILE_DOOR -> '+'
                        else -> '.'
                    },
                )
            }
            if (y < height - 1) builder.append('\n')
        }
        return builder.toString()
    }

    public companion object {
        public const val TILE_WALL: Int = 0
        public const val TILE_FLOOR: Int = 1
        public const val TILE_DOOR: Int = 2
        private val CARDINALS = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
    }
}

/**
 * BSP dungeon generator: recursively split the map, carve a room in each
 * leaf, connect sibling subtrees with L corridors. Entrance is the room
 * nearest the top-left, exit the farthest room by centre distance, which
 * gives the classic descend-and-escape layout. Connectivity is guaranteed
 * by construction (every split connects its children).
 */
public class BspDungeonGenerator(
    public val minRoomSize: Int = 4,
    public val maxDepth: Int = 5,
    public val corridorWidth: Int = 1,
) {
    init {
        require(minRoomSize >= 3) { "minRoomSize must be >= 3" }
        require(maxDepth >= 1) { "maxDepth must be >= 1" }
        require(corridorWidth >= 1) { "corridorWidth must be >= 1" }
    }

    private class Node(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val depth: Int,
    ) {
        var left: Node? = null
        var right: Node? = null
        var room: BspRoom? = null
    }

    public fun generate(
        width: Int,
        height: Int,
        rng: DeterministicRng,
    ): GeneratedDungeon {
        require(width >= minRoomSize * 2 && height >= minRoomSize * 2) {
            "map too small for BSP dungeon"
        }
        val root = Node(1, 1, width - 2, height - 2, 0)
        split(root, rng)
        val rooms = mutableListOf<BspRoom>()
        collectRooms(root, rooms)
        val tiles = IntArray(width * height) { GeneratedDungeon.TILE_WALL }
        for (room in rooms) {
            for (y in room.y until room.y + room.height) {
                for (x in room.x until room.x + room.width) {
                    tiles[y * width + x] = GeneratedDungeon.TILE_FLOOR
                }
            }
        }
        connect(root, tiles, width, rng)
        val entranceRoom = rooms.minByOrNull { it.centerX + it.centerY } ?: rooms.first()
        val exitRoom =
            rooms.maxByOrNull {
                val dx = it.centerX - entranceRoom.centerX
                val dy = it.centerY - entranceRoom.centerY
                dx * dx + dy * dy
            } ?: rooms.last()
        return GeneratedDungeon(
            width,
            height,
            tiles,
            rooms,
            entranceRoom.centerX to entranceRoom.centerY,
            exitRoom.centerX to exitRoom.centerY,
        )
    }

    private fun split(
        node: Node,
        rng: DeterministicRng,
    ) {
        val canSplitX = node.width >= minRoomSize * 2 + 2
        val canSplitY = node.height >= minRoomSize * 2 + 2
        if (node.depth >= maxDepth || (!canSplitX && !canSplitY)) {
            node.room = carveRoom(node, rng)
            return
        }
        val splitVertical =
            when {
                canSplitX && canSplitY -> node.width > node.height || rng.nextBoolean()
                else -> canSplitX
            }
        if (splitVertical) {
            val cut = rng.nextIntInRange(minRoomSize + 1, node.width - minRoomSize - 1)
            node.left = Node(node.x, node.y, cut, node.height, node.depth + 1)
            node.right = Node(node.x + cut, node.y, node.width - cut, node.height, node.depth + 1)
        } else {
            val cut = rng.nextIntInRange(minRoomSize + 1, node.height - minRoomSize - 1)
            node.left = Node(node.x, node.y, node.width, cut, node.depth + 1)
            node.right = Node(node.x, node.y + cut, node.width, node.height - cut, node.depth + 1)
        }
        split(node.left!!, rng)
        split(node.right!!, rng)
    }

    private fun carveRoom(
        node: Node,
        rng: DeterministicRng,
    ): BspRoom {
        val roomWidth = rng.nextIntInRange(minRoomSize, max(minRoomSize, node.width - 1))
        val roomHeight = rng.nextIntInRange(minRoomSize, max(minRoomSize, node.height - 1))
        val roomX = node.x + rng.nextInt(max(1, node.width - roomWidth))
        val roomY = node.y + rng.nextInt(max(1, node.height - roomHeight))
        return BspRoom(roomX, roomY, roomWidth, roomHeight, node.depth)
    }

    private fun collectRooms(
        node: Node,
        rooms: MutableList<BspRoom>,
    ) {
        node.room?.let { rooms.add(it) }
        node.left?.let { collectRooms(it, rooms) }
        node.right?.let { collectRooms(it, rooms) }
    }

    private fun representativeRoom(node: Node): BspRoom {
        node.room?.let { return it }
        return representativeRoom(node.left ?: node.right!!)
    }

    private fun connect(
        node: Node,
        tiles: IntArray,
        mapWidth: Int,
        rng: DeterministicRng,
    ) {
        val left = node.left ?: return
        val right = node.right ?: return
        connect(left, tiles, mapWidth, rng)
        connect(right, tiles, mapWidth, rng)
        val a = representativeRoom(left)
        val b = representativeRoom(right)
        carveCorridor(tiles, mapWidth, a.centerX, a.centerY, b.centerX, b.centerY, rng)
    }

    private fun carveCorridor(
        tiles: IntArray,
        mapWidth: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        rng: DeterministicRng,
    ) {
        var x = x0
        var y = y0
        val horizontalFirst = rng.nextBoolean()

        fun carve() {
            for (dy in 0 until corridorWidth) {
                for (dx in 0 until corridorWidth) {
                    val index = (y + dy) * mapWidth + (x + dx)
                    if (index in tiles.indices) {
                        tiles[index] =
                            if (tiles[index] == GeneratedDungeon.TILE_WALL) {
                                GeneratedDungeon.TILE_DOOR
                            } else {
                                tiles[index]
                            }
                    }
                }
            }
            // Corridor interior is floor; doors only where it pierces walls
            // adjacent to rooms is over-detail -- mark centre as floor.
            tiles[y * mapWidth + x] = GeneratedDungeon.TILE_FLOOR
        }

        fun walkHorizontal() {
            while (x != x1) {
                carve()
                x += if (x1 > x) 1 else -1
            }
            carve()
        }

        fun walkVertical() {
            while (y != y1) {
                carve()
                y += if (y1 > y) 1 else -1
            }
            carve()
        }
        if (horizontalFirst) {
            walkHorizontal()
            walkVertical()
        } else {
            walkVertical()
            walkHorizontal()
        }
    }
}

// ----------------------------------------------------------------------
// Cellular caves
// ----------------------------------------------------------------------

/**
 * Cellular-automata caves: random fill, then smoothing generations with the
 * classic 4-5 rule. The largest connected cavern is kept and everything
 * else filled back in, so the result is one explorable space.
 */
public object CellularCaves {
    public fun generate(
        width: Int,
        height: Int,
        rng: DeterministicRng,
        fillProbability: Float = 0.45f,
        generations: Int = 5,
    ): GeneratedDungeon {
        require(width >= 8 && height >= 8) { "cave map too small" }
        require(fillProbability in 0f..1f) { "fillProbability must be in [0,1]" }
        require(generations >= 1) { "generations must be >= 1" }
        var walls = BooleanArray(width * height) { rng.nextFloat() < fillProbability }
        repeat(generations) {
            val next = BooleanArray(width * height)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val wallNeighbours = countWallNeighbours(walls, width, height, x, y)
                    next[y * width + x] =
                        if (walls[y * width + x]) wallNeighbours >= 4 else wallNeighbours >= 5
                }
            }
            walls = next
        }
        // Border is always wall.
        for (x in 0 until width) {
            walls[x] = true
            walls[(height - 1) * width + x] = true
        }
        for (y in 0 until height) {
            walls[y * width] = true
            walls[y * width + width - 1] = true
        }
        keepLargestCavern(walls, width, height)
        val tiles =
            IntArray(width * height) { index ->
                if (walls[index]) GeneratedDungeon.TILE_WALL else GeneratedDungeon.TILE_FLOOR
            }
        val openCells =
            tiles.indices
                .filter { tiles[it] != GeneratedDungeon.TILE_WALL }
                .map { (it % width) to (it / width) }
        require(openCells.isNotEmpty()) { "cave generation produced no open cells" }
        val entrance = openCells.minByOrNull { it.first + it.second } ?: openCells.first()
        val exit =
            openCells.maxByOrNull {
                val dx = it.first - entrance.first
                val dy = it.second - entrance.second
                dx * dx + dy * dy
            } ?: openCells.last()
        return GeneratedDungeon(width, height, tiles, emptyList(), entrance, exit)
    }

    private fun countWallNeighbours(
        walls: BooleanArray,
        width: Int,
        height: Int,
        x: Int,
        y: Int,
    ): Int {
        var count = 0
        for (dy in -1..1) {
            for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val nx = x + dx
                val ny = y + dy
                if (nx !in 0 until width || ny !in 0 until height || walls[ny * width + nx]) count++
            }
        }
        return count
    }

    private fun keepLargestCavern(
        walls: BooleanArray,
        width: Int,
        height: Int,
    ) {
        val region = IntArray(width * height) { -1 }
        var bestRegion = -1
        var bestSize = 0
        var regionCount = 0
        for (start in walls.indices) {
            if (walls[start] || region[start] >= 0) continue
            var size = 0
            val stack = mutableListOf(start)
            region[start] = regionCount
            while (stack.isNotEmpty()) {
                val cell = stack.removeAt(stack.size - 1)
                size++
                val x = cell % width
                val y = cell / width
                for ((dx, dy) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx in 0 until width && ny in 0 until height) {
                        val neighbour = ny * width + nx
                        if (!walls[neighbour] && region[neighbour] < 0) {
                            region[neighbour] = regionCount
                            stack.add(neighbour)
                        }
                    }
                }
            }
            if (size > bestSize) {
                bestSize = size
                bestRegion = regionCount
            }
            regionCount++
        }
        for (index in walls.indices) {
            if (!walls[index] && region[index] != bestRegion) walls[index] = true
        }
    }
}

// ----------------------------------------------------------------------
// Hydraulic erosion
// ----------------------------------------------------------------------

/** Tuning for droplet hydraulic erosion. */
public data class ErosionConfig(
    public val droplets: Int = 20000,
    public val maxLifetime: Int = 30,
    public val inertia: Float = 0.05f,
    public val sedimentCapacityFactor: Float = 4f,
    public val minSedimentCapacity: Float = 0.01f,
    public val erodeSpeed: Float = 0.3f,
    public val depositSpeed: Float = 0.3f,
    public val evaporateSpeed: Float = 0.01f,
    public val gravity: Float = 4f,
    public val initialWater: Float = 1f,
    public val initialSpeed: Float = 1f,
) {
    init {
        require(droplets >= 1 && maxLifetime >= 1) { "erosion needs droplets and lifetime" }
        require(inertia in 0f..1f) { "inertia must be in [0,1]" }
    }
}

/**
 * Hydraulic erosion by simulated raindrops (the Beyer/Mei droplet model):
 * each droplet flows downhill, picks up sediment where it speeds up and
 * drops it where it slows, carving channels and building deltas. Operates
 * in place on a height grid; deterministic for a seeded RNG.
 */
public object HydraulicErosion {
    public fun erode(
        heights: FloatArray,
        width: Int,
        height: Int,
        rng: DeterministicRng,
        config: ErosionConfig = ErosionConfig(),
    ) {
        require(heights.size == width * height) { "height grid size mismatch" }
        require(width >= 3 && height >= 3) { "erosion grid too small" }
        repeat(config.droplets) {
            simulateDroplet(heights, width, height, rng, config)
        }
    }

    private fun simulateDroplet(
        heights: FloatArray,
        width: Int,
        height: Int,
        rng: DeterministicRng,
        config: ErosionConfig,
    ) {
        var posX = rng.nextFloat() * (width - 1)
        var posY = rng.nextFloat() * (height - 1)
        var dirX = 0f
        var dirY = 0f
        var speed = config.initialSpeed
        var water = config.initialWater
        var sediment = 0f
        repeat(config.maxLifetime) {
            val cellX = posX.toInt()
            val cellY = posY.toInt()
            if (cellX !in 0 until width - 1 || cellY !in 0 until height - 1) return
            val fracX = posX - cellX
            val fracY = posY - cellY
            val gradient = heightAndGradient(heights, width, cellX, cellY, fracX, fracY)
            val oldHeight = gradient.first
            dirX = dirX * config.inertia - gradient.second * (1f - config.inertia)
            dirY = dirY * config.inertia - gradient.third * (1f - config.inertia)
            val dirLength = sqrt(dirX * dirX + dirY * dirY)
            if (dirLength < 1e-9f) return
            dirX /= dirLength
            dirY /= dirLength
            posX += dirX
            posY += dirY
            if (posX < 0f || posX >= width - 1 || posY < 0f || posY >= height - 1) return
            val newCellX = posX.toInt()
            val newCellY = posY.toInt()
            val newHeight =
                heightAndGradient(
                    heights,
                    width,
                    newCellX,
                    newCellY,
                    posX - newCellX,
                    posY - newCellY,
                ).first
            val deltaHeight = newHeight - oldHeight
            val capacity =
                max(
                    -deltaHeight * speed * water * config.sedimentCapacityFactor,
                    config.minSedimentCapacity,
                )
            if (sediment > capacity || deltaHeight > 0f) {
                val deposit =
                    if (deltaHeight > 0f) {
                        min(deltaHeight, sediment)
                    } else {
                        (sediment - capacity) * config.depositSpeed
                    }
                sediment -= deposit
                depositAt(heights, width, cellX, cellY, fracX, fracY, deposit)
            } else {
                val erodeAmount = min((capacity - sediment) * config.erodeSpeed, -deltaHeight)
                sediment += erodeAmount
                depositAt(heights, width, cellX, cellY, fracX, fracY, -erodeAmount)
            }
            speed = sqrt(max(0f, speed * speed + deltaHeight * config.gravity))
            water *= (1f - config.evaporateSpeed)
            if (water <= 0.001f) return
        }
    }

    /** Bilinear height and gradient at a cell with fractional offsets. */
    private fun heightAndGradient(
        heights: FloatArray,
        width: Int,
        cellX: Int,
        cellY: Int,
        fracX: Float,
        fracY: Float,
    ): Triple<Float, Float, Float> {
        val h00 = heights[cellY * width + cellX]
        val h10 = heights[cellY * width + cellX + 1]
        val h01 = heights[(cellY + 1) * width + cellX]
        val h11 = heights[(cellY + 1) * width + cellX + 1]
        val gradientX = (h10 - h00) * (1f - fracY) + (h11 - h01) * fracY
        val gradientY = (h01 - h00) * (1f - fracX) + (h11 - h10) * fracX
        val height =
            h00 * (1f - fracX) * (1f - fracY) +
                h10 * fracX * (1f - fracY) +
                h01 * (1f - fracX) * fracY +
                h11 * fracX * fracY
        return Triple(height, gradientX, gradientY)
    }

    private fun depositAt(
        heights: FloatArray,
        width: Int,
        cellX: Int,
        cellY: Int,
        fracX: Float,
        fracY: Float,
        amount: Float,
    ) {
        heights[cellY * width + cellX] += amount * (1f - fracX) * (1f - fracY)
        heights[cellY * width + cellX + 1] += amount * fracX * (1f - fracY)
        heights[(cellY + 1) * width + cellX] += amount * (1f - fracX) * fracY
        heights[(cellY + 1) * width + cellX + 1] += amount * fracX * fracY
    }
}

// ----------------------------------------------------------------------
// L-systems
// ----------------------------------------------------------------------

/** One turtle-graphics segment produced by an L-system. */
public data class LSystemSegment(
    public val start: Vec2,
    public val end: Vec2,
    public val depth: Int,
    public val width: Float,
) {
    public fun length(): Float = start.distanceTo(end)
}

/**
 * Lindenmayer system: parallel string rewriting plus turtle interpretation.
 * Rules may be stochastic (weighted alternatives) -- the seeded RNG keeps
 * growth reproducible. Turtle symbols: F draw, f move, + - turn, [ ] push/pop
 * state, ! shrink width. Used for trees, lightning, cracks and architecture.
 */
public class LSystem(
    public val axiom: String,
    public val rules: Map<Char, List<Pair<String, Float>>>,
    public val angleRadians: Float = 0.4363f,
    public val stepLength: Float = 1f,
    public val lengthDecay: Float = 0.85f,
    public val widthDecay: Float = 0.7f,
) {
    init {
        require(axiom.isNotEmpty()) { "axiom must not be empty" }
        require(stepLength > 0f) { "stepLength must be positive" }
        for ((symbol, alternatives) in rules) {
            require(alternatives.isNotEmpty()) { "rule $symbol has no alternatives" }
            require(alternatives.all { it.second > 0f }) { "rule weights must be positive" }
        }
    }

    /** Expands the axiom [iterations] times. Guards against runaway growth. */
    public fun expand(
        iterations: Int,
        rng: DeterministicRng,
        maxLength: Int = 200_000,
    ): String {
        require(iterations >= 0) { "iterations must be >= 0" }
        var current = axiom
        repeat(iterations) {
            val builder = StringBuilder(current.length * 2)
            for (symbol in current) {
                val alternatives = rules[symbol]
                if (alternatives == null) {
                    builder.append(symbol)
                } else if (alternatives.size == 1) {
                    builder.append(alternatives[0].first)
                } else {
                    var total = 0f
                    for (alternative in alternatives) total += alternative.second
                    var roll = rng.nextFloat() * total
                    var chosen = alternatives.last().first
                    for (alternative in alternatives) {
                        roll -= alternative.second
                        if (roll <= 0f) {
                            chosen = alternative.first
                            break
                        }
                    }
                    builder.append(chosen)
                }
                if (builder.length > maxLength) {
                    return builder.substring(0, maxLength)
                }
            }
            current = builder.toString()
        }
        return current
    }

    /**
     * Turtle-interprets an expanded string into segments, starting at
     * [origin] heading [initialAngleRadians] (0 = +X, PI/2 = +Y up).
     * Branch depth ([ nesting) shrinks step length and width.
     */
    public fun interpret(
        expanded: String,
        origin: Vec2 = Vec2.ZERO,
        initialAngleRadians: Float = 1.5707963f,
        initialWidth: Float = 1f,
    ): List<LSystemSegment> {
        data class TurtleState(
            val position: Vec2,
            val angle: Float,
            val depth: Int,
            val widthScale: Float,
        )
        val segments = mutableListOf<LSystemSegment>()
        var position = origin
        var angle = initialAngleRadians
        var depth = 0
        var widthScale = 1f
        val stack = mutableListOf<TurtleState>()
        for (symbol in expanded) {
            when (symbol) {
                'F', 'G' -> {
                    var scale = 1f
                    repeat(depth) { scale *= lengthDecay }
                    val step = stepLength * scale
                    val next = Vec2(position.x + cos(angle) * step, position.y + sin(angle) * step)
                    segments.add(
                        LSystemSegment(position, next, depth, initialWidth * widthScale),
                    )
                    position = next
                }
                'f' -> {
                    var scale = 1f
                    repeat(depth) { scale *= lengthDecay }
                    val step = stepLength * scale
                    position = Vec2(position.x + cos(angle) * step, position.y + sin(angle) * step)
                }
                '+' -> angle += angleRadians
                '-' -> angle -= angleRadians
                '[' -> {
                    stack.add(TurtleState(position, angle, depth, widthScale))
                    depth++
                    widthScale *= widthDecay
                }
                ']' -> {
                    if (stack.isNotEmpty()) {
                        val state = stack.removeAt(stack.size - 1)
                        position = state.position
                        angle = state.angle
                        depth = state.depth
                        widthScale = state.widthScale
                    }
                }
                '!' -> widthScale *= widthDecay
                else -> Unit
            }
        }
        return segments
    }

    /** Convenience: expand then interpret. */
    public fun grow(
        iterations: Int,
        rng: DeterministicRng,
        origin: Vec2 = Vec2.ZERO,
    ): List<LSystemSegment> = interpret(expand(iterations, rng), origin)

    public companion object {
        /** Classic fractal plant (Prusinkiewicz). */
        public fun fractalPlant(): LSystem =
            LSystem(
                axiom = "X",
                rules =
                    mapOf(
                        'X' to listOf("F+[[X]-X]-F[-FX]+X" to 1f),
                        'F' to listOf("FF" to 1f),
                    ),
                angleRadians = 0.4363f,
                stepLength = 0.35f,
            )

        /** Stochastic tree with two branch shapes. */
        public fun stochasticTree(): LSystem =
            LSystem(
                axiom = "F",
                rules =
                    mapOf(
                        'F' to
                            listOf(
                                "F[+F]F[-F]F" to 0.6f,
                                "F[+F]F" to 0.25f,
                                "F[-F]F" to 0.15f,
                            ),
                    ),
                angleRadians = 0.3491f,
                stepLength = 1f,
            )

        /** Koch snowflake edge (angle 60 degrees). */
        public fun kochCurve(): LSystem =
            LSystem(
                axiom = "F",
                rules = mapOf('F' to listOf("F+F--F+F" to 1f)),
                angleRadians = 1.0472f,
                stepLength = 1f,
                lengthDecay = 1f,
            )
    }
}

/** Shared helpers for procedural content. */
public object ProceduralMath {
    /** Value-noise height grid with fBm octaves, seeded and tileable-free. */
    public fun fbmHeightGrid(
        width: Int,
        height: Int,
        rng: DeterministicRng,
        octaves: Int = 5,
        baseFrequency: Float = 4f,
        amplitude: Float = 10f,
    ): FloatArray {
        require(width >= 2 && height >= 2 && octaves >= 1) { "invalid fBm parameters" }
        val heights = FloatArray(width * height)
        var octaveAmplitude = amplitude
        var frequency = baseFrequency
        var totalAmplitude = 0f
        repeat(octaves) {
            val latticeSize = max(2, frequency.toInt() + 1)
            val lattice = FloatArray(latticeSize * latticeSize) { rng.nextFloat() * 2f - 1f }
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val gx = x.toFloat() / (width - 1) * (latticeSize - 1)
                    val gy = y.toFloat() / (height - 1) * (latticeSize - 1)
                    heights[y * width + x] +=
                        bilinear(lattice, latticeSize, gx, gy) * octaveAmplitude
                }
            }
            totalAmplitude += octaveAmplitude
            octaveAmplitude *= 0.5f
            frequency *= 2f
        }
        if (totalAmplitude > 0f) {
            val scale = amplitude / totalAmplitude
            for (index in heights.indices) heights[index] *= scale
        }
        return heights
    }

    private fun bilinear(
        lattice: FloatArray,
        latticeSize: Int,
        gx: Float,
        gy: Float,
    ): Float {
        val x0 = gx.toInt().coerceIn(0, latticeSize - 2)
        val y0 = gy.toInt().coerceIn(0, latticeSize - 2)
        val fx = (gx - x0).coerceIn(0f, 1f)
        val fy = (gy - y0).coerceIn(0f, 1f)
        val smoothX = fx * fx * (3f - 2f * fx)
        val smoothY = fy * fy * (3f - 2f * fy)
        val v00 = lattice[y0 * latticeSize + x0]
        val v10 = lattice[y0 * latticeSize + x0 + 1]
        val v01 = lattice[(y0 + 1) * latticeSize + x0]
        val v11 = lattice[(y0 + 1) * latticeSize + x0 + 1]
        val top = v00 + (v10 - v00) * smoothX
        val bottom = v01 + (v11 - v01) * smoothX
        return top + (bottom - top) * smoothY
    }

    /** Normalises a height grid into [0, 1] in place; returns the old range. */
    public fun normalizeHeights(heights: FloatArray): Pair<Float, Float> {
        var minValue = Float.POSITIVE_INFINITY
        var maxValue = Float.NEGATIVE_INFINITY
        for (value in heights) {
            minValue = min(minValue, value)
            maxValue = max(maxValue, value)
        }
        val range = maxValue - minValue
        if (range > 0f) {
            for (index in heights.indices) {
                heights[index] = (heights[index] - minValue) / range
            }
        }
        return minValue to maxValue
    }

    /** Mean absolute slope of a height grid (erosion before/after metric). */
    public fun meanSlope(
        heights: FloatArray,
        width: Int,
        height: Int,
    ): Float {
        var sum = 0f
        var count = 0
        for (y in 0 until height - 1) {
            for (x in 0 until width - 1) {
                val dx = abs(heights[y * width + x + 1] - heights[y * width + x])
                val dy = abs(heights[(y + 1) * width + x] - heights[y * width + x])
                sum += dx + dy
                count++
            }
        }
        return if (count == 0) 0f else sum / count
    }
}
