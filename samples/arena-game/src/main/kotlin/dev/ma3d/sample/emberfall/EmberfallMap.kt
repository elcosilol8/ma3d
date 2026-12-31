package dev.ma3d.sample.emberfall

import dev.ma3d.gameplay.DeterministicRng
import dev.ma3d.gameplay.GridCell
import dev.ma3d.gameplay.GridMap
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.physics.Aabb
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Deterministic dungeon generation: seeded room placement, L-corridors
 * chaining every room (plus a few loops), and role assignment by distance
 * from the hero spawn — elder near the start, shrine and boss arena in the
 * far rooms. The same seed always generates the same dungeon, which the
 * save format relies on: saves store the seed, not the map.
 *
 * The grid is the single source of truth shared by pathfinding (GridMap),
 * line-of-sight, physics statics (merged wall boxes) and the simulated
 * draw-call counter (visible wall runs + actors).
 */

public enum class RoomRole { SPAWN, ELDER, SHRINE, BOSS, TREASURE, NORMAL }

public data class DungeonRoom(
    public val index: Int,
    public val minCell: GridCell,
    public val maxCell: GridCell,
    public var role: RoomRole = RoomRole.NORMAL,
) {
    public val centerCell: GridCell
        get() = GridCell((minCell.x + maxCell.x) / 2, (minCell.y + maxCell.y) / 2)

    public val widthCells: Int get() = maxCell.x - minCell.x + 1
    public val heightCells: Int get() = maxCell.y - minCell.y + 1
    public val areaCells: Int get() = widthCells * heightCells

    public fun contains(cell: GridCell): Boolean = cell.x in minCell.x..maxCell.x && cell.y in minCell.y..maxCell.y
}

public class EmberfallMap(
    public val seed: Long,
    public val grid: GridMap,
    public val rooms: List<DungeonRoom>,
    public val heroSpawn: Vec3,
    public val elderPosition: Vec3,
    public val shrinePosition: Vec3,
    public val bossPosition: Vec3,
    public val treasurePositions: List<Vec3>,
    public val shardPositions: List<Vec3>,
    public val enemySpawnPoints: List<Vec3>,
    public val wallBoxes: List<Aabb>,
) {
    public val walkableCells: Int get() = grid.walkableCount()

    public fun room(role: RoomRole): DungeonRoom = rooms.first { it.role == role }

    public fun cellOf(position: Vec3): GridCell = grid.worldToCell(position)

    public fun worldOf(cell: GridCell): Vec3 = grid.cellToWorld(cell)

    public fun isWalkableAt(position: Vec3): Boolean = grid.isWalkable(cellOf(position))

    /** Nearest walkable world position to [position] (spawn safety). */
    public fun snapToWalkable(position: Vec3): Vec3 {
        val cell = cellOf(position)
        if (grid.isWalkable(cell)) return Vec3(position.x, 0f, position.z)
        val nearest = grid.nearestWalkable(cell, maxRadius = 24) ?: return heroSpawn
        return worldOf(nearest)
    }

    /**
     * Simulated visible draw calls from [viewer]: wall runs within
     * [viewDistance] plus a fixed sky/ground cost. This is the render
     * budget input; a real renderer would cull the same boxes.
     */
    public fun simulatedWallDrawCalls(
        viewer: Vec3,
        viewDistance: Float = 42f,
    ): Int {
        var calls = 2 // ground + sky
        val limitSquared = viewDistance * viewDistance
        for (box in wallBoxes) {
            val center = box.center()
            val dx = center.x - viewer.x
            val dz = center.z - viewer.z
            if (dx * dx + dz * dz <= limitSquared) calls++
        }
        return calls
    }

    /** ASCII rendering for reports and debugging (`#` wall, letters = roles). */
    public fun renderAscii(heroPosition: Vec3? = null): String {
        val heroCell = heroPosition?.let { cellOf(it) }
        val builder = StringBuilder()
        for (y in 0 until grid.height) {
            for (x in 0 until grid.width) {
                val cell = GridCell(x, y)
                val char =
                    when {
                        heroCell == cell -> '@'
                        grid.isBlocked(cell) -> '#'
                        else -> {
                            val room = rooms.firstOrNull { it.contains(cell) && it.centerCell == cell }
                            when (room?.role) {
                                RoomRole.SPAWN -> 'S'
                                RoomRole.ELDER -> 'E'
                                RoomRole.SHRINE -> '*'
                                RoomRole.BOSS -> 'B'
                                RoomRole.TREASURE -> 'T'
                                else -> '.'
                            }
                        }
                    }
                builder.append(char)
            }
            if (y < grid.height - 1) builder.append('\n')
        }
        return builder.toString()
    }

    public companion object {
        public fun generate(
            seed: Long,
            config: EmberfallConfig = EmberfallConfig(),
        ): EmberfallMap {
            val rng = DeterministicRng(seed xor 0xE3B3_5EEDL)
            val width = config.mapWidthCells
            val height = config.mapHeightCells
            val grid = GridMap(width, height, config.cellSize, Vec2.ZERO)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    grid.setBlocked(GridCell(x, y), true)
                }
            }
            val rooms = placeRooms(rng, width, height)
            for (room in rooms) {
                grid.blockRect(room.minCell, room.maxCell, isBlocked = false)
            }
            // Chain corridors so every room is reachable, then add loops.
            for (i in 1 until rooms.size) {
                carveCorridor(grid, rooms[i - 1].centerCell, rooms[i].centerCell, rng)
            }
            repeat(3) {
                val a = rooms[rng.nextInt(rooms.size)]
                val b = rooms[rng.nextInt(rooms.size)]
                if (a !== b) carveCorridor(grid, a.centerCell, b.centerCell, rng)
            }
            assignRoles(rooms)

            fun world(cell: GridCell): Vec3 = grid.cellToWorld(cell)
            val heroSpawn = world(rooms.first { it.role == RoomRole.SPAWN }.centerCell)
            val elder = world(rooms.first { it.role == RoomRole.ELDER }.centerCell)
            val shrine = world(rooms.first { it.role == RoomRole.SHRINE }.centerCell)
            val boss = world(rooms.first { it.role == RoomRole.BOSS }.centerCell)
            val treasures =
                rooms.filter { it.role == RoomRole.TREASURE }.map { world(it.centerCell) }
            val shards = mutableListOf<Vec3>()
            val enemySpawns = mutableListOf<Vec3>()
            for (room in rooms) {
                if (room.role == RoomRole.SPAWN || room.role == RoomRole.ELDER) continue
                val center = world(room.centerCell)
                enemySpawns.add(center)
                // Two shard spots per non-safe room, offset inside the room.
                repeat(2) {
                    val cell =
                        GridCell(
                            rng.nextIntInRange(room.minCell.x, room.maxCell.x),
                            rng.nextIntInRange(room.minCell.y, room.maxCell.y),
                        )
                    if (grid.isWalkable(cell)) shards.add(world(cell))
                }
            }
            val wallBoxes = buildWallBoxes(grid, config.cellSize)
            val map =
                EmberfallMap(
                    seed = seed,
                    grid = grid,
                    rooms = rooms,
                    heroSpawn = heroSpawn,
                    elderPosition = elder,
                    shrinePosition = shrine,
                    bossPosition = boss,
                    treasurePositions = treasures,
                    shardPositions = shards,
                    enemySpawnPoints = enemySpawns,
                    wallBoxes = wallBoxes,
                )
            check(map.allRoomsReachable()) { "generated dungeon has unreachable rooms (seed=$seed)" }
            return map
        }

        private fun placeRooms(
            rng: DeterministicRng,
            width: Int,
            height: Int,
        ): List<DungeonRoom> {
            val rooms = mutableListOf<DungeonRoom>()
            var attempts = 0
            while (rooms.size < 11 && attempts < 400) {
                attempts++
                val roomWidth = rng.nextIntInRange(4, 8)
                val roomHeight = rng.nextIntInRange(4, 7)
                val minX = rng.nextIntInRange(1, max(2, width - roomWidth - 2))
                val minY = rng.nextIntInRange(1, max(2, height - roomHeight - 2))
                val candidate =
                    DungeonRoom(
                        index = rooms.size,
                        minCell = GridCell(minX, minY),
                        maxCell = GridCell(minX + roomWidth - 1, minY + roomHeight - 1),
                    )
                val overlaps =
                    rooms.any { other ->
                        candidate.minCell.x - 1 <= other.maxCell.x &&
                            candidate.maxCell.x + 1 >= other.minCell.x &&
                            candidate.minCell.y - 1 <= other.maxCell.y &&
                            candidate.maxCell.y + 1 >= other.minCell.y
                    }
                if (!overlaps) rooms.add(candidate)
            }
            check(rooms.size >= 6) { "dungeon generation placed only ${rooms.size} rooms" }
            return rooms
        }

        private fun carveCorridor(
            grid: GridMap,
            from: GridCell,
            to: GridCell,
            rng: DeterministicRng,
        ) {
            var x = from.x
            var y = from.y
            val horizontalFirst = rng.nextBoolean()

            fun carve() {
                grid.setBlocked(GridCell(x, y), false)
                // Two-wide corridors keep sphere bodies from scraping.
                if (x + 1 < grid.width) grid.setBlocked(GridCell(x + 1, y), false)
            }

            fun walkX() {
                while (x != to.x) {
                    carve()
                    x += if (to.x > x) 1 else -1
                }
            }

            fun walkY() {
                while (y != to.y) {
                    carve()
                    y += if (to.y > y) 1 else -1
                }
            }
            if (horizontalFirst) {
                walkX()
                walkY()
            } else {
                walkY()
                walkX()
            }
            carve()
        }

        private fun assignRoles(rooms: List<DungeonRoom>) {
            val spawn = rooms.minByOrNull { it.centerCell.x + it.centerCell.y }!!
            spawn.role = RoomRole.SPAWN

            fun distanceFromSpawn(room: DungeonRoom): Int =
                abs(room.centerCell.x - spawn.centerCell.x) +
                    abs(room.centerCell.y - spawn.centerCell.y)
            val byDistance = rooms.filter { it !== spawn }.sortedBy { distanceFromSpawn(it) }
            byDistance.first().role = RoomRole.ELDER
            val farthest = byDistance.last()
            farthest.role = RoomRole.BOSS
            val secondFarthest = byDistance[byDistance.size - 2]
            secondFarthest.role = RoomRole.SHRINE
            var treasures = 0
            for (room in byDistance) {
                if (room.role == RoomRole.NORMAL && treasures < 2) {
                    room.role = RoomRole.TREASURE
                    treasures++
                }
            }
        }

        /**
         * Merges blocked cells that border walkable space into horizontal
         * runs: far fewer static boxes than one per cell, same collision.
         */
        private fun buildWallBoxes(
            grid: GridMap,
            cellSize: Float,
        ): List<Aabb> {
            fun bordersWalkable(cell: GridCell): Boolean {
                val neighbours =
                    listOf(
                        GridCell(cell.x + 1, cell.y),
                        GridCell(cell.x - 1, cell.y),
                        GridCell(cell.x, cell.y + 1),
                        GridCell(cell.x, cell.y - 1),
                    )
                return neighbours.any { grid.isWalkable(it) }
            }
            val boxes = mutableListOf<Aabb>()
            for (y in 0 until grid.height) {
                var runStart: Int? = null
                for (x in 0..grid.width) {
                    val isWall =
                        x < grid.width &&
                            grid.isBlocked(GridCell(x, y)) &&
                            bordersWalkable(GridCell(x, y))
                    if (isWall && runStart == null) {
                        runStart = x
                    } else if (!isWall && runStart != null) {
                        boxes.add(
                            Aabb(
                                Vec3(runStart * cellSize, 0f, y * cellSize),
                                Vec3(x * cellSize, 3f, (y + 1) * cellSize),
                            ),
                        )
                        runStart = null
                    }
                }
            }
            return boxes
        }
    }

    /** Flood-fill reachability of every room center from the hero spawn. */
    public fun allRoomsReachable(): Boolean {
        val start = cellOf(heroSpawn)
        val visited = mutableSetOf<GridCell>()
        val queue = ArrayDeque<GridCell>()
        queue.addLast(start)
        visited.add(start)
        while (queue.isNotEmpty()) {
            val cell = queue.removeFirst()
            for ((dx, dy) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                val next = GridCell(cell.x + dx, cell.y + dy)
                if (grid.isWalkable(next) && next !in visited) {
                    visited.add(next)
                    queue.addLast(next)
                }
            }
        }
        return rooms.all { it.centerCell in visited }
    }

    /** Distance in cells between two world positions (Manhattan, for AI). */
    public fun cellDistance(
        a: Vec3,
        b: Vec3,
    ): Int = cellOf(a).manhattanTo(cellOf(b))

    public fun clampToMap(position: Vec3): Vec3 =
        Vec3(
            position.x.coerceIn(0f, grid.width * grid.cellSize),
            max(0f, position.y),
            position.z.coerceIn(0f, grid.height * grid.cellSize),
        )

    public fun mapSizeWorld(): Vec2 = Vec2(grid.width * grid.cellSize, grid.height * grid.cellSize)

    public fun roomAt(position: Vec3): DungeonRoom? {
        val cell = cellOf(position)
        return rooms.firstOrNull { it.contains(cell) }
    }

    public fun nearestEnemySpawn(from: Vec3): Vec3 = enemySpawnPoints.minByOrNull { it.distanceTo(from) } ?: heroSpawn

    public fun farthestEnemySpawn(from: Vec3): Vec3 = enemySpawnPoints.maxByOrNull { it.distanceTo(from) } ?: heroSpawn

    internal fun minCellDistanceToSpawn(): Int = min(rooms.size, enemySpawnPoints.size)
}
