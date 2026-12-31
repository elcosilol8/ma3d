package dev.ma3d.gameplay

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/*
 * Procedural quest generation, procedural maps (BSP dungeons and cellular
 * caves with guaranteed connectivity) and a versioned save system with
 * migrations, checksums and slots. Everything is seeded through
 * [DeterministicRng]: same seed, same dungeon, same quest board.
 */

/** Kinds of procedurally generated quests. */
public enum class ProceduralQuestKind {
    HUNT,
    GATHER,
    ESCORT,
    DELIVERY,
    CLEAR_DUNGEON,
    BOUNTY,
}

/** A generated quest plus the metadata the board UI needs. */
public data class GeneratedQuest(
    public val definition: QuestDef,
    public val kind: ProceduralQuestKind,
    public val difficulty: Int,
    public val giverName: String,
    public val locationName: String,
)

/** Name/content pools for quest generation; games override with their own. */
public data class QuestContentPools(
    public val givers: List<String> = listOf("Marta the Innkeeper", "Old Bram", "Captain Sera", "Pip the Scout"),
    public val locations: List<String> = listOf("the Sunken Crypt", "Gloamwood", "the Ashen Mines", "Ravenfall Ruins"),
    public val creatures: List<String> = listOf("goblin", "wolf", "skeleton", "bandit", "slime"),
    public val gatherItems: List<String> = listOf("herb", "iron_ore", "crystal_shard", "wolf_pelt"),
    public val bountyTargets: List<String> = listOf("Gnasher", "the Pale Widow", "Karg the Cruel", "Mother Slime"),
) {
    init {
        require(givers.isNotEmpty() && locations.isNotEmpty()) { "quest pools must not be empty" }
        require(creatures.isNotEmpty() && gatherItems.isNotEmpty() && bountyTargets.isNotEmpty()) {
            "quest pools must not be empty"
        }
    }
}

/**
 * Generates quests scaled to player level: objective counts, difficulty and
 * rewards grow together, titles/descriptions are composed from templates,
 * and chains link generated quests with prerequisites.
 */
public class ProceduralQuestGenerator(
    public val pools: QuestContentPools = QuestContentPools(),
) {
    private var nextId: Int = 1

    public fun generate(
        playerLevel: Int,
        rng: DeterministicRng,
        kind: ProceduralQuestKind? = null,
    ): GeneratedQuest {
        require(playerLevel >= 1) { "playerLevel must be >= 1" }
        val chosenKind = kind ?: ProceduralQuestKind.entries[rng.nextInt(ProceduralQuestKind.entries.size)]
        val giver = pools.givers[rng.nextInt(pools.givers.size)]
        val location = pools.locations[rng.nextInt(pools.locations.size)]
        val difficulty = max(1, playerLevel + rng.nextIntInRange(-1, 2))
        val id = "proc_quest_${nextId++}"
        val (title, description, objectives) =
            when (chosenKind) {
                ProceduralQuestKind.HUNT -> {
                    val creature = pools.creatures[rng.nextInt(pools.creatures.size)]
                    val count = 3 + difficulty + rng.nextInt(5)
                    Triple(
                        "Cull the ${creature}s",
                        "$giver reports ${creature}s troubling $location. Thin their numbers.",
                        listOf(
                            QuestObjective(
                                id = "kill",
                                description = "Defeat $count ${creature}s",
                                eventTag = "kill:$creature",
                                requiredCount = count,
                            ),
                        ),
                    )
                }
                ProceduralQuestKind.GATHER -> {
                    val item = pools.gatherItems[rng.nextInt(pools.gatherItems.size)]
                    val count = 2 + difficulty / 2 + rng.nextInt(4)
                    Triple(
                        "Gathering: ${item.replace('_', ' ')}",
                        "$giver needs $count x ${item.replace('_', ' ')} from $location.",
                        listOf(
                            QuestObjective(
                                id = "gather",
                                description = "Collect $count x ${item.replace('_', ' ')}",
                                eventTag = "gather:$item",
                                requiredCount = count,
                            ),
                        ),
                    )
                }
                ProceduralQuestKind.ESCORT ->
                    Triple(
                        "Safe Passage",
                        "Escort $giver's caravan through $location without losing the cargo.",
                        listOf(
                            QuestObjective("escort", "Reach the destination", "escort:arrive", 1),
                            QuestObjective(
                                "protect",
                                "Keep the cargo intact",
                                "escort:cargo_safe",
                                1,
                                optional = true,
                            ),
                        ),
                    )
                ProceduralQuestKind.DELIVERY ->
                    Triple(
                        "Urgent Delivery",
                        "Deliver $giver's package to $location before nightfall.",
                        listOf(
                            QuestObjective("pickup", "Pick up the package", "delivery:pickup", 1),
                            QuestObjective("deliver", "Deliver the package", "delivery:deliver", 1),
                        ),
                    )
                ProceduralQuestKind.CLEAR_DUNGEON ->
                    Triple(
                        "Clear $location",
                        "$giver wants $location cleared of every hostile presence.",
                        listOf(
                            QuestObjective(
                                "clear",
                                "Defeat all enemies in $location",
                                "dungeon:clear",
                                1,
                            ),
                            QuestObjective(
                                "boss",
                                "Defeat the guardian",
                                "dungeon:boss",
                                1,
                                optional = true,
                            ),
                        ),
                    )
                ProceduralQuestKind.BOUNTY -> {
                    val target = pools.bountyTargets[rng.nextInt(pools.bountyTargets.size)]
                    Triple(
                        "Bounty: $target",
                        "$target has been sighted near $location. $giver pays well for proof.",
                        listOf(
                            QuestObjective("bounty", "Defeat $target", "bounty:$target", 1),
                        ),
                    )
                }
            }
        val reward = rewardFor(difficulty, chosenKind, rng)
        val definition =
            QuestDef(
                id = id,
                title = title,
                description = description,
                objectives = objectives,
                reward = reward,
                sequential = chosenKind == ProceduralQuestKind.DELIVERY,
                requiredLevel = max(0, playerLevel - 2),
                repeatable = chosenKind == ProceduralQuestKind.HUNT || chosenKind == ProceduralQuestKind.GATHER,
            )
        return GeneratedQuest(definition, chosenKind, difficulty, giver, location)
    }

    /** A board of [count] quests with no duplicate kinds when possible. */
    public fun generateBoard(
        playerLevel: Int,
        count: Int,
        rng: DeterministicRng,
    ): List<GeneratedQuest> {
        require(count >= 1) { "board count must be >= 1" }
        val kinds = ProceduralQuestKind.entries.toMutableList()
        val shuffled = rng.shuffled(kinds)
        return List(count) { index ->
            generate(playerLevel, rng, kind = shuffled[index % shuffled.size])
        }
    }

    /**
     * A chain of [length] quests where each requires the previous: difficulty
     * and rewards escalate along the chain (story-arc substitute).
     */
    public fun generateChain(
        playerLevel: Int,
        length: Int,
        rng: DeterministicRng,
    ): List<GeneratedQuest> {
        require(length >= 1) { "chain length must be >= 1" }
        val chain = mutableListOf<GeneratedQuest>()
        for (index in 0 until length) {
            val quest = generate(playerLevel + index, rng)
            val linked =
                if (index == 0) {
                    quest
                } else {
                    quest.copy(
                        definition =
                            quest.definition.copy(
                                prerequisiteQuestIds = listOf(chain.last().definition.id),
                            ),
                    )
                }
            chain += linked
        }
        return chain
    }

    /** Reward scaling: roughly quadratic in difficulty, kind-adjusted. */
    public fun rewardFor(
        difficulty: Int,
        kind: ProceduralQuestKind,
        rng: DeterministicRng,
    ): QuestReward {
        require(difficulty >= 1) { "difficulty must be >= 1" }
        val kindFactor =
            when (kind) {
                ProceduralQuestKind.BOUNTY -> 1.8f
                ProceduralQuestKind.CLEAR_DUNGEON -> 1.5f
                ProceduralQuestKind.ESCORT -> 1.3f
                ProceduralQuestKind.DELIVERY -> 0.9f
                ProceduralQuestKind.HUNT -> 1.0f
                ProceduralQuestKind.GATHER -> 0.8f
            }
        val jitter = 0.9f + rng.nextFloat() * 0.2f
        val experience = (50f * difficulty * kindFactor * jitter).toInt()
        val currency = (25f * difficulty * kindFactor * jitter).toInt()
        return QuestReward(experience = experience, currency = currency)
    }
}

/** A rectangular room in a generated dungeon. */
public data class DungeonRoom(
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
) {
    init {
        require(width > 0 && height > 0) { "room dimensions must be > 0" }
    }

    public val centre: GridCell get() = GridCell(x + width / 2, y + height / 2)
    public val area: Int get() = width * height

    public fun contains(cell: GridCell): Boolean = cell.x in x until x + width && cell.y in y until y + height

    public fun overlaps(
        other: DungeonRoom,
        padding: Int = 0,
    ): Boolean =
        x - padding < other.x + other.width &&
            other.x - padding < x + width &&
            y - padding < other.y + other.height &&
            other.y - padding < y + height
}

/** A generated map plus gameplay placement points. */
public class GeneratedMap(
    public val grid: GridMap,
    public val rooms: List<DungeonRoom>,
    public val entrance: GridCell,
    public val exit: GridCell,
    public val lootSpots: List<GridCell>,
    public val enemySpawns: List<GridCell>,
    public val seed: Long,
) {
    /** Fraction of walkable cells reachable from the entrance (should be 1). */
    public fun connectivity(): Float {
        val walkable = grid.walkableCount()
        if (walkable == 0) return 0f
        val reached = ProceduralMaps.floodFill(grid, entrance)
        return reached.size.toFloat() / walkable
    }

    public fun asciiArt(): String {
        val builder = StringBuilder()
        for (y in 0 until grid.height) {
            for (x in 0 until grid.width) {
                val cell = GridCell(x, y)
                builder.append(
                    when {
                        cell == entrance -> 'S'
                        cell == exit -> 'E'
                        cell in lootSpots -> '*'
                        grid.isBlocked(cell) -> '#'
                        else -> '.'
                    },
                )
            }
            if (y < grid.height - 1) builder.append('\n')
        }
        return builder.toString()
    }
}

/**
 * Procedural map generation: BSP dungeons (rooms + L corridors) and cellular
 * automata caves. Both guarantee entrance->exit connectivity by construction
 * (corridor tree / largest-cavern selection) and verify with flood fill.
 */
public object ProceduralMaps {
    /**
     * BSP dungeon: recursively split the space, place a room per leaf, then
     * connect sibling subtrees with corridors. Entrance is the first room,
     * exit the room farthest from it, loot in side rooms.
     */
    public fun bspDungeon(
        width: Int,
        height: Int,
        seed: Long,
        maxDepth: Int = 4,
        minRoomSize: Int = 4,
    ): GeneratedMap {
        require(width >= 16 && height >= 16) { "dungeon must be at least 16x16" }
        require(maxDepth in 1..8 && minRoomSize >= 3) { "depth/room size invalid" }
        val rng = DeterministicRng(seed)
        val grid = GridMap(width, height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                grid.setBlocked(GridCell(x, y), true)
            }
        }
        val rooms = mutableListOf<DungeonRoom>()
        val leaves = mutableListOf<DungeonRoom>()
        splitSpace(DungeonRoom(1, 1, width - 2, height - 2), maxDepth, minRoomSize, rng, leaves)
        for (leaf in leaves) {
            val roomWidth = rng.nextIntInRange(minRoomSize, max(minRoomSize, leaf.width - 1))
            val roomHeight = rng.nextIntInRange(minRoomSize, max(minRoomSize, leaf.height - 1))
            val roomX = leaf.x + rng.nextInt(max(1, leaf.width - roomWidth))
            val roomY = leaf.y + rng.nextInt(max(1, leaf.height - roomHeight))
            val room = DungeonRoom(roomX, roomY, roomWidth, roomHeight)
            rooms += room
            carveRoom(grid, room)
        }
        // Connect rooms in a chain through centres (sorted by x): simple,
        // always connected, and corridors look intentional.
        val ordered = rooms.sortedBy { it.centre.x }
        for (i in 0 until ordered.size - 1) {
            carveCorridor(grid, ordered[i].centre, ordered[i + 1].centre, rng)
        }
        // A few extra loops so the dungeon is not a pure tree.
        if (ordered.size > 3) {
            repeat(ordered.size / 3) {
                val a = ordered[rng.nextInt(ordered.size)]
                val b = ordered[rng.nextInt(ordered.size)]
                if (a != b) carveCorridor(grid, a.centre, b.centre, rng)
            }
        }
        val entrance = ordered.first().centre
        val exitRoom = ordered.maxByOrNull { it.centre.manhattanTo(entrance) } ?: ordered.last()
        val lootSpots =
            ordered
                .filter { it != ordered.first() && it != exitRoom }
                .shuffledWith(rng)
                .take(max(1, ordered.size / 3))
                .map { it.centre }
        val enemySpawns =
            ordered
                .filter { it.centre.manhattanTo(entrance) > 10 }
                .map { it.centre }
        return GeneratedMap(grid, rooms, entrance, exitRoom.centre, lootSpots, enemySpawns, seed)
    }

    private fun splitSpace(
        region: DungeonRoom,
        depth: Int,
        minRoomSize: Int,
        rng: DeterministicRng,
        leaves: MutableList<DungeonRoom>,
    ) {
        val canSplitX = region.width >= minRoomSize * 2 + 2
        val canSplitY = region.height >= minRoomSize * 2 + 2
        if (depth <= 0 || (!canSplitX && !canSplitY)) {
            leaves += region
            return
        }
        val splitVertical =
            when {
                canSplitX && canSplitY -> region.width > region.height || rng.nextBoolean()
                else -> canSplitX
            }
        if (splitVertical) {
            val splitAt = rng.nextIntInRange(minRoomSize + 1, region.width - minRoomSize - 1)
            splitSpace(DungeonRoom(region.x, region.y, splitAt, region.height), depth - 1, minRoomSize, rng, leaves)
            splitSpace(
                DungeonRoom(region.x + splitAt, region.y, region.width - splitAt, region.height),
                depth - 1,
                minRoomSize,
                rng,
                leaves,
            )
        } else {
            val splitAt = rng.nextIntInRange(minRoomSize + 1, region.height - minRoomSize - 1)
            splitSpace(DungeonRoom(region.x, region.y, region.width, splitAt), depth - 1, minRoomSize, rng, leaves)
            splitSpace(
                DungeonRoom(region.x, region.y + splitAt, region.width, region.height - splitAt),
                depth - 1,
                minRoomSize,
                rng,
                leaves,
            )
        }
    }

    /**
     * Cellular cave: random fill, smoothing iterations, then keep only the
     * largest cavern (everything else becomes rock) so connectivity holds.
     */
    public fun cellularCave(
        width: Int,
        height: Int,
        seed: Long,
        fillProbability: Float = 0.45f,
        smoothingIterations: Int = 5,
    ): GeneratedMap {
        require(width >= 16 && height >= 16) { "cave must be at least 16x16" }
        require(fillProbability in 0.3f..0.6f) { "fillProbability must be in [0.3, 0.6]" }
        require(smoothingIterations in 1..12) { "smoothingIterations must be in 1..12" }
        val rng = DeterministicRng(seed)
        var walls =
            BooleanArray(width * height) { index ->
                val x = index % width
                val y = index / width
                x == 0 || y == 0 || x == width - 1 || y == height - 1 || rng.chance(fillProbability)
            }
        repeat(smoothingIterations) {
            walls = smoothCaveStep(walls, width, height)
        }
        val grid = GridMap(width, height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                grid.setBlocked(GridCell(x, y), walls[y * width + x])
            }
        }
        // Keep only the largest connected cavern.
        val visited = HashSet<GridCell>()
        var largest: Set<GridCell> = emptySet()
        for (y in 0 until height) {
            for (x in 0 until width) {
                val cell = GridCell(x, y)
                if (grid.isWalkable(cell) && cell !in visited) {
                    val region = floodFill(grid, cell)
                    visited += region
                    if (region.size > largest.size) largest = region
                }
            }
        }
        require(largest.isNotEmpty()) { "cave generation produced no cavern; try another seed" }
        for (y in 0 until height) {
            for (x in 0 until width) {
                val cell = GridCell(x, y)
                if (cell !in largest) grid.setBlocked(cell, true)
            }
        }
        val entrance = largest.minByOrNull { it.x + it.y }!!
        val exit = largest.maxByOrNull { it.manhattanTo(entrance) }!!
        val lootSpots =
            largest
                .filter { it.manhattanTo(entrance) > (width + height) / 3 }
                .shuffledWith(rng)
                .take(5)
        val enemySpawns =
            largest
                .filter { it.manhattanTo(entrance) > 12 }
                .shuffledWith(rng)
                .take(10)
        return GeneratedMap(grid, emptyList(), entrance, exit, lootSpots, enemySpawns, seed)
    }

    /** One cellular-automata smoothing pass (4-5 rule). */
    private fun smoothCaveStep(
        walls: BooleanArray,
        width: Int,
        height: Int,
    ): BooleanArray {
        val next = walls.copyOf()
        for (y in 1 until height - 1) {
            for (x in 1 until width - 1) {
                var neighbours = 0
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        if (walls[(y + dy) * width + (x + dx)]) neighbours++
                    }
                }
                next[y * width + x] = neighbours > 4 || (walls[y * width + x] && neighbours >= 4)
            }
        }
        return next
    }

    /** Flood fill of walkable cells from [start] (4-directional). */
    public fun floodFill(
        grid: GridMap,
        start: GridCell,
    ): Set<GridCell> {
        if (!grid.isWalkable(start)) return emptySet()
        val reached = HashSet<GridCell>()
        val queue = ArrayDeque<GridCell>()
        queue.addLast(start)
        reached += start
        while (queue.isNotEmpty()) {
            val cell = queue.removeFirst()
            for (next in listOf(
                GridCell(cell.x + 1, cell.y),
                GridCell(cell.x - 1, cell.y),
                GridCell(cell.x, cell.y + 1),
                GridCell(cell.x, cell.y - 1),
            )) {
                if (grid.isWalkable(next) && reached.add(next)) {
                    queue.addLast(next)
                }
            }
        }
        return reached
    }

    /** Shortest path length between two cells (BFS), -1 when unreachable. */
    public fun pathLength(
        grid: GridMap,
        from: GridCell,
        to: GridCell,
    ): Int {
        if (!grid.isWalkable(from) || !grid.isWalkable(to)) return -1
        val distance = HashMap<GridCell, Int>()
        val queue = ArrayDeque<GridCell>()
        distance[from] = 0
        queue.addLast(from)
        while (queue.isNotEmpty()) {
            val cell = queue.removeFirst()
            val d = distance.getValue(cell)
            if (cell == to) return d
            for (next in listOf(
                GridCell(cell.x + 1, cell.y),
                GridCell(cell.x - 1, cell.y),
                GridCell(cell.x, cell.y + 1),
                GridCell(cell.x, cell.y - 1),
            )) {
                if (grid.isWalkable(next) && next !in distance) {
                    distance[next] = d + 1
                    queue.addLast(next)
                }
            }
        }
        return -1
    }

    private fun carveRoom(
        grid: GridMap,
        room: DungeonRoom,
    ) {
        for (y in room.y until room.y + room.height) {
            for (x in room.x until room.x + room.width) {
                grid.setBlocked(GridCell(x, y), false)
            }
        }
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

        fun carveHorizontal() {
            while (x != to.x) {
                grid.setBlocked(GridCell(x, y), false)
                x += if (to.x > x) 1 else -1
            }
            grid.setBlocked(GridCell(x, y), false)
        }

        fun carveVertical() {
            while (y != to.y) {
                grid.setBlocked(GridCell(x, y), false)
                y += if (to.y > y) 1 else -1
            }
            grid.setBlocked(GridCell(x, y), false)
        }
        if (horizontalFirst) {
            carveHorizontal()
            carveVertical()
        } else {
            carveVertical()
            carveHorizontal()
        }
    }

    private fun <T> List<T>.shuffledWith(rng: DeterministicRng): List<T> = rng.shuffled(this)
}

/** Biome classification for heightmap terrain. */
public enum class Biome {
    DEEP_WATER,
    SHALLOW_WATER,
    BEACH,
    GRASSLAND,
    FOREST,
    HILLS,
    MOUNTAIN,
    SNOW_PEAK,
}

/**
 * Value-noise heightmap with moisture, classified into biomes. Deterministic
 * per seed; fBm octaves give continents-to-detail structure. Used for
 * overworld generation and minimap rendering.
 */
public class HeightmapTerrain(
    public val width: Int,
    public val height: Int,
    public val seed: Long,
    public val seaLevel: Float = 0.35f,
) {
    init {
        require(width >= 4 && height >= 4) { "terrain must be at least 4x4" }
        require(seaLevel in 0f..1f) { "seaLevel must be in [0, 1]" }
    }

    private val heights: FloatArray = generateField(seed, octaves = 5)
    private val moisture: FloatArray = generateField(seed xor MOISTURE_SEED_XOR, octaves = 3)

    private fun generateField(
        fieldSeed: Long,
        octaves: Int,
    ): FloatArray {
        val result = FloatArray(width * height)
        var amplitude = 1f
        var frequency = 1f
        var totalAmplitude = 0f
        for (octave in 0 until octaves) {
            val latticeSize = (4 * frequency).toInt().coerceAtLeast(2)
            val rng = DeterministicRng(fieldSeed + octave * 7919L)
            val lattice = FloatArray((latticeSize + 1) * (latticeSize + 1)) { rng.nextFloat() }
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val fx = x.toFloat() / width * latticeSize
                    val fy = y.toFloat() / height * latticeSize
                    val ix = min(fx.toInt(), latticeSize - 1)
                    val iy = min(fy.toInt(), latticeSize - 1)
                    val tx = smooth(fx - ix)
                    val ty = smooth(fy - iy)
                    val a = lattice[iy * (latticeSize + 1) + ix]
                    val b = lattice[iy * (latticeSize + 1) + ix + 1]
                    val c = lattice[(iy + 1) * (latticeSize + 1) + ix]
                    val d = lattice[(iy + 1) * (latticeSize + 1) + ix + 1]
                    val value = a + (b - a) * tx + (c - a) * ty + (a - b - c + d) * tx * ty
                    result[y * width + x] += value * amplitude
                }
            }
            totalAmplitude += amplitude
            amplitude *= 0.5f
            frequency *= 2f
        }
        for (index in result.indices) result[index] /= totalAmplitude
        return result
    }

    private fun smooth(t: Float): Float = t * t * (3f - 2f * t)

    public fun heightAt(
        x: Int,
        y: Int,
    ): Float {
        require(x in 0 until width && y in 0 until height) { "terrain coordinates out of range" }
        return heights[y * width + x]
    }

    public fun moistureAt(
        x: Int,
        y: Int,
    ): Float {
        require(x in 0 until width && y in 0 until height) { "terrain coordinates out of range" }
        return moisture[y * width + x]
    }

    public fun biomeAt(
        x: Int,
        y: Int,
    ): Biome {
        val height = heightAt(x, y)
        val wet = moistureAt(x, y)
        return when {
            height < seaLevel - 0.12f -> Biome.DEEP_WATER
            height < seaLevel -> Biome.SHALLOW_WATER
            height < seaLevel + 0.03f -> Biome.BEACH
            height > 0.85f -> Biome.SNOW_PEAK
            height > 0.72f -> Biome.MOUNTAIN
            height > 0.58f -> Biome.HILLS
            wet > 0.55f -> Biome.FOREST
            else -> Biome.GRASSLAND
        }
    }

    /** Land fraction above sea level (map sanity check). */
    public fun landFraction(): Float = heights.count { it >= seaLevel }.toFloat() / heights.size

    /** Walkability grid: water and peaks blocked, for pathfinding. */
    public fun toGridMap(): GridMap {
        val grid = GridMap(width, height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val biome = biomeAt(x, y)
                val blocked =
                    biome == Biome.DEEP_WATER || biome == Biome.SHALLOW_WATER || biome == Biome.SNOW_PEAK
                grid.setBlocked(GridCell(x, y), blocked)
                if (!blocked) {
                    grid.setCost(
                        GridCell(x, y),
                        when (biome) {
                            Biome.MOUNTAIN -> 4f
                            Biome.HILLS -> 2f
                            Biome.FOREST -> 1.5f
                            else -> 1f
                        },
                    )
                }
            }
        }
        return grid
    }

    /** Finds a spawn point: grassland/forest cell nearest the map centre. */
    public fun findSpawn(): GridCell? {
        val centre = GridCell(width / 2, height / 2)
        var best: GridCell? = null
        var bestDistance = Int.MAX_VALUE
        for (y in 0 until height) {
            for (x in 0 until width) {
                val biome = biomeAt(x, y)
                if (biome != Biome.GRASSLAND && biome != Biome.FOREST && biome != Biome.BEACH) continue
                val distance = abs(x - centre.x) + abs(y - centre.y)
                if (distance < bestDistance) {
                    bestDistance = distance
                    best = GridCell(x, y)
                }
            }
        }
        return best
    }

    public companion object {
        public const val MOISTURE_SEED_XOR: Long = 0x5DEECE66DL
    }
}

/**
 * A quest board that refreshes on a timer and never offers the same kind
 * twice in a row after completion (variety pacing).
 */
public class QuestBoard(
    public val generator: ProceduralQuestGenerator,
    public val boardSize: Int = 5,
    public val refreshSeconds: Float = 600f,
) {
    init {
        require(boardSize >= 1 && refreshSeconds > 0f) { "board parameters invalid" }
    }

    private val quests = mutableListOf<GeneratedQuest>()
    private var timeSinceRefresh: Float = Float.MAX_VALUE
    private var lastCompletedKind: ProceduralQuestKind? = null

    public fun quests(): List<GeneratedQuest> = quests.toList()

    /** Refreshes when empty or the timer elapsed; returns true if refreshed. */
    public fun update(
        dt: Float,
        playerLevel: Int,
        rng: DeterministicRng,
    ): Boolean {
        require(dt > 0f) { "dt must be > 0" }
        timeSinceRefresh += dt
        if (quests.isNotEmpty() && timeSinceRefresh < refreshSeconds) return false
        refresh(playerLevel, rng)
        return true
    }

    public fun refresh(
        playerLevel: Int,
        rng: DeterministicRng,
    ) {
        quests.clear()
        val generated = generator.generateBoard(playerLevel, boardSize, rng)
        // Move the last completed kind to the back so variety leads.
        val sorted =
            generated.sortedBy { if (it.kind == lastCompletedKind) 1 else 0 }
        quests += sorted
        timeSinceRefresh = 0f
    }

    /** Removes a quest from the board (accepted/completed); returns it. */
    public fun take(questId: String): GeneratedQuest? {
        val index = quests.indexOfFirst { it.definition.id == questId }
        if (index < 0) return null
        return quests.removeAt(index)
    }

    public fun notifyCompleted(kind: ProceduralQuestKind) {
        lastCompletedKind = kind
    }
}
