package dev.ma3d.gameplay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProceduralQuestsMapsTest {
    @Test
    fun `generated quests scale with level and carry metadata`() {
        val generator = ProceduralQuestGenerator()
        val low = generator.generate(playerLevel = 1, rng = DeterministicRng(1L), kind = ProceduralQuestKind.HUNT)
        val high = generator.generate(playerLevel = 30, rng = DeterministicRng(1L), kind = ProceduralQuestKind.HUNT)
        assertTrue(high.difficulty > low.difficulty)
        assertTrue(high.definition.reward.experience > low.definition.reward.experience)
        assertTrue(high.definition.objectives[0].requiredCount > low.definition.objectives[0].requiredCount)
        assertTrue(low.definition.title.isNotBlank())
        assertTrue(low.giverName.isNotBlank())
        // Every kind generates a valid quest.
        for (kind in ProceduralQuestKind.entries) {
            val quest = generator.generate(10, DeterministicRng(kind.ordinal.toLong()), kind)
            assertEquals(kind, quest.kind)
            assertTrue(quest.definition.objectives.isNotEmpty())
            assertTrue(quest.definition.reward.currency > 0)
        }
    }

    @Test
    fun `quest generation is deterministic per seed`() {
        val a = ProceduralQuestGenerator().generateBoard(5, count = 5, rng = DeterministicRng(42L))
        val b = ProceduralQuestGenerator().generateBoard(5, count = 5, rng = DeterministicRng(42L))
        assertEquals(a.map { it.definition.title }, b.map { it.definition.title })
        assertEquals(a.map { it.kind }, b.map { it.kind })
        assertEquals(5, a.map { it.kind }.distinct().size, "board avoids duplicate kinds")
    }

    @Test
    fun `quest chains link prerequisites and escalate`() {
        val chain = ProceduralQuestGenerator().generateChain(playerLevel = 5, length = 4, rng = DeterministicRng(9L))
        assertEquals(4, chain.size)
        assertTrue(chain[0].definition.prerequisiteQuestIds.isEmpty())
        for (index in 1 until chain.size) {
            assertEquals(listOf(chain[index - 1].definition.id), chain[index].definition.prerequisiteQuestIds)
        }
        assertTrue(chain.last().difficulty >= chain.first().difficulty)
    }

    @Test
    fun `bsp dungeon is connected with entrance exit and loot`() {
        for (seed in listOf(1L, 2L, 3L, 42L, 1234L)) {
            val map = ProceduralMaps.bspDungeon(width = 48, height = 36, seed = seed)
            assertTrue(map.rooms.size >= 4, "seed $seed rooms=${map.rooms.size}")
            assertEquals(1f, map.connectivity(), 0.001f, "seed $seed must be fully connected")
            val path = ProceduralMaps.pathLength(map.grid, map.entrance, map.exit)
            assertTrue(path > 0, "seed $seed entrance->exit path=$path")
            assertTrue(map.lootSpots.isNotEmpty())
            assertTrue(map.grid.isWalkable(map.entrance))
            assertTrue(map.grid.isWalkable(map.exit))
            assertTrue(map.asciiArt().contains('S'))
            assertTrue(map.asciiArt().contains('E'))
        }
        // Same seed, same dungeon.
        val a = ProceduralMaps.bspDungeon(40, 30, seed = 7L)
        val b = ProceduralMaps.bspDungeon(40, 30, seed = 7L)
        assertEquals(a.asciiArt(), b.asciiArt())
        val c = ProceduralMaps.bspDungeon(40, 30, seed = 8L)
        assertTrue(a.asciiArt() != c.asciiArt())
    }

    @Test
    fun `cellular cave keeps one connected cavern`() {
        for (seed in listOf(5L, 17L, 99L)) {
            val cave = ProceduralMaps.cellularCave(width = 44, height = 32, seed = seed)
            assertEquals(1f, cave.connectivity(), 0.001f, "seed $seed connectivity")
            assertTrue(ProceduralMaps.pathLength(cave.grid, cave.entrance, cave.exit) > 0)
            assertTrue(cave.grid.walkableCount() > 100, "cavern too small: ${cave.grid.walkableCount()}")
            // Border stays rock.
            for (x in 0 until cave.grid.width) {
                assertTrue(cave.grid.isBlocked(GridCell(x, 0)))
                assertTrue(cave.grid.isBlocked(GridCell(x, cave.grid.height - 1)))
            }
        }
    }

    @Test
    fun `flood fill and path length handle unreachable targets`() {
        val grid =
            GridMap.fromAscii(
                listOf(
                    "#####",
                    "#...#",
                    "#.###",
                    "#.#.#",
                    "#####",
                ),
            )
        val reached = ProceduralMaps.floodFill(grid, GridCell(1, 1))
        assertTrue(GridCell(3, 1) in reached)
        assertFalse(GridCell(3, 3) in reached)
        assertEquals(2, ProceduralMaps.pathLength(grid, GridCell(1, 1), GridCell(3, 1)))
        assertEquals(-1, ProceduralMaps.pathLength(grid, GridCell(1, 1), GridCell(3, 3)))
        assertTrue(ProceduralMaps.floodFill(grid, GridCell(0, 0)).isEmpty())
    }

    @Test
    fun `heightmap terrain classifies biomes deterministically`() {
        val terrain = HeightmapTerrain(width = 64, height = 64, seed = 123L)
        val again = HeightmapTerrain(width = 64, height = 64, seed = 123L)
        for (y in 0 until 64 step 7) {
            for (x in 0 until 64 step 7) {
                assertEquals(terrain.heightAt(x, y), again.heightAt(x, y), 0f)
                assertEquals(terrain.biomeAt(x, y), again.biomeAt(x, y))
                assertTrue(terrain.heightAt(x, y) in 0f..1f)
            }
        }
        assertTrue(terrain.landFraction() in 0.1f..0.95f, "land=${terrain.landFraction()}")
        val spawn = terrain.findSpawn()
        assertNotNull(spawn)
        val grid = terrain.toGridMap()
        assertTrue(grid.isWalkable(spawn))
        val biomes = (0 until 64).flatMap { y -> (0 until 64).map { x -> terrain.biomeAt(x, y) } }.toSet()
        assertTrue(biomes.size >= 3, "expected varied biomes, got $biomes")
    }

    @Test
    fun `quest board refreshes on timer and rotates variety`() {
        val board = QuestBoard(ProceduralQuestGenerator(), boardSize = 4, refreshSeconds = 60f)
        val rng = DeterministicRng(2L)
        assertTrue(board.update(1f, playerLevel = 5, rng = rng), "empty board fills immediately")
        assertEquals(4, board.quests().size)
        assertFalse(board.update(10f, playerLevel = 5, rng = rng))
        assertTrue(board.update(60f, playerLevel = 5, rng = rng), "timer refresh")
        val taken =
            board.take(
                board
                    .quests()
                    .first()
                    .definition.id,
            )
        assertNotNull(taken)
        assertEquals(3, board.quests().size)
        board.notifyCompleted(taken.kind)
        board.refresh(playerLevel = 5, rng = rng)
        assertTrue(board.quests().first().kind != taken.kind || board.quests().size == 1)
    }
}
