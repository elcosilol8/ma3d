package dev.ma3d.gameplay

import dev.ma3d.math.Fixed32
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave9AiDeterministicTest {
    private fun walledGrid(): DetGrid {
        val grid = DetGrid(10, 10)
        for (y in 0 until 8) grid.setBlocked(5, y)
        return grid
    }

    @Test
    fun `astar finds deterministic path around wall`() {
        val grid = walledGrid()
        val first = DetAStar.findPath(grid, 0, 0, 9, 0)
        val second = DetAStar.findPath(grid, 0, 0, 9, 0)
        assertTrue(first.found)
        assertEquals(first, second)
        assertEquals(0 to 0, first.cells.first())
        assertEquals(9 to 0, first.cells.last())
        assertTrue(first.cells.all { (x, y) -> grid.isWalkable(x, y) })
        assertTrue(first.cells.any { it.second >= 8 }, "must go around wall end")
        val smoothed = DetPathSmoothing.shortcut(grid, first.cells)
        assertTrue(smoothed.size <= first.cells.size)
        assertEquals(first.cells.first(), smoothed.first())
        assertEquals(first.cells.last(), smoothed.last())
    }

    @Test
    fun `astar unreachable blocked and nearest walkable`() {
        val grid = DetGrid(5, 5)
        for (y in 0 until 5) grid.setBlocked(2, y)
        val result = DetAStar.findPath(grid, 0, 0, 4, 0)
        assertFalse(result.found)
        assertFalse(DetAStar.findPath(grid, 2, 0, 4, 0).found)
        val nearest = DetAStar.nearestWalkable(grid, 2, 2)
        assertNotNull(nearest)
        assertTrue(grid.isWalkable(nearest.first, nearest.second))
        assertTrue(grid.hasLineOfSight(0, 0, 1, 0))
        assertFalse(grid.hasLineOfSight(0, 0, 4, 0))
    }

    @Test
    fun `astar respects terrain costs`() {
        val grid = DetGrid(5, 3)
        for (x in 1 until 4) grid.setCost(x, 1, 100)
        val result = DetAStar.findPath(grid, 0, 1, 4, 1, allowDiagonal = false)
        assertTrue(result.found)
        assertTrue(result.cells.none { it.second == 1 && it.first in 1 until 4 }, "path=${result.cells}")
    }

    @Test
    fun `behavior tree sequence selector cooldown wait`() {
        var actions = 0
        val tree =
            DetBehaviorTree(
                DetBtSelector(
                    1,
                    listOf(
                        DetBtSequence(
                            2,
                            listOf(
                                DetBtCondition(3) { it.getBool("seesEnemy") },
                                DetBtCooldown(
                                    4,
                                    DetBtAction(5) {
                                        actions++
                                        DetBtStatus.SUCCESS
                                    },
                                    cooldownTicks = 10,
                                ),
                            ),
                        ),
                        DetBtAction(6) { DetBtStatus.SUCCESS },
                    ),
                ),
                seed = 42,
            )
        assertEquals(DetBtStatus.SUCCESS, tree.tick(0))
        assertEquals(0, actions)
        tree.blackboard.setBool("seesEnemy", true)
        assertEquals(DetBtStatus.SUCCESS, tree.tick(1))
        assertEquals(1, actions)
        tree.tick(2)
        assertEquals(1, actions, "cooldown blocks repeat")
        tree.tick(12)
        assertEquals(2, actions)

        val waiting = DetBehaviorTree(DetBtWait(1, ticks = 5), seed = 1)
        assertEquals(DetBtStatus.RUNNING, waiting.tick(100))
        assertEquals(DetBtStatus.RUNNING, waiting.tick(103))
        assertEquals(DetBtStatus.SUCCESS, waiting.tick(105))
    }

    @Test
    fun `behavior tree snapshot restore hash`() {
        fun build(): DetBehaviorTree =
            DetBehaviorTree(
                DetBtSequence(
                    1,
                    listOf(
                        DetBtWait(2, ticks = 3),
                        DetBtAction(3) { context ->
                            val count = context.blackboard.getInt("count") + 1
                            context.blackboard.setInt("count", count)
                            DetBtStatus.SUCCESS
                        },
                    ),
                ),
                seed = 7,
            )
        val tree = build()
        tree.tick(0)
        tree.tick(1)
        val snapshot = tree.snapshot()
        tree.tick(3)
        val expectedHash = tree.hash64()
        assertEquals(1, tree.blackboard.getInt("count"))
        tree.restore(snapshot)
        tree.tick(3)
        assertEquals(expectedHash, tree.hash64())
        assertEquals(1, tree.blackboard.getInt("count"))
    }

    @Test
    fun `influence map propagates decays and finds safest`() {
        val map = DetInfluenceMap(9, 9)
        map.addSource(4, 4, Fixed32.ONE)
        map.propagate(3)
        assertTrue(map.valueAt(4, 4).toDouble() > 0.5)
        assertTrue(map.valueAt(4, 5).toDouble() > 0.0)
        assertTrue(map.valueAt(0, 0).toDouble() < map.valueAt(4, 4).toDouble())
        val safest = map.safestCell(0, 0, 8, 8)
        assertNotNull(safest)
        assertTrue(safest.first in listOf(0, 8) || safest.second in listOf(0, 8))
        val hash = map.hash64()
        map.clear()
        assertTrue(map.hash64() != hash)
        assertEquals(Fixed32.ZERO, map.valueAt(4, 4))
    }

    @Test
    fun `cover scorer prefers hidden cells`() {
        val grid = DetGrid(10, 10)
        for (y in 0 until 10) grid.setBlocked(5, y)
        grid.setBlocked(5, 5, blocked = false)
        val candidates = DetCoverScorer.coverCandidatesAround(grid, 6, 5, radius = 3)
        assertTrue(candidates.isNotEmpty())
        val best =
            DetCoverScorer.bestCover(
                grid,
                listOf(
                    DetCoverScorer.CoverCandidate(6, 5),
                    DetCoverScorer.CoverCandidate(6, 1),
                ),
                agentCell = 6 to 5,
                threatCells = listOf(0 to 5),
            )
        assertNotNull(best)
        assertEquals(1, best.cellY, "hidden cell beats exposed cell")
    }

    @Test
    fun `decision scheduler slices round robin`() {
        val scheduler = DetDecisionScheduler(budgetPerTick = 3)
        for (id in 1..7) scheduler.register(id)
        assertEquals(3, scheduler.cycleTicks())
        val first = scheduler.dueAgents()
        val second = scheduler.dueAgents()
        val third = scheduler.dueAgents()
        assertEquals(3, first.size)
        assertEquals(3, second.size)
        assertEquals((1..7).toSet(), (first + second + third).toSet())
        val snapshot = scheduler.snapshot()
        val expected = scheduler.dueAgents()
        scheduler.restore(snapshot)
        assertEquals(expected, scheduler.dueAgents())
        scheduler.unregister(1)
        assertFalse(scheduler.isRegistered(1))
    }

    @Test
    fun `target selector hysteresis prevents flip flop`() {
        val selector = DetTargetSelector(hysteresisBonus = Fixed32.ofDouble(0.2))
        assertEquals(
            1,
            selector.select(listOf(1 to Fixed32.ofDouble(0.9), 2 to Fixed32.ofDouble(0.8))),
        )
        assertEquals(
            1,
            selector.select(listOf(1 to Fixed32.ofDouble(0.85), 2 to Fixed32.ofDouble(0.95))),
            "incumbent bonus keeps target",
        )
        assertEquals(
            2,
            selector.select(listOf(1 to Fixed32.ofDouble(0.5), 2 to Fixed32.ofDouble(0.95))),
        )
        assertEquals(-1, selector.select(emptyList()))
        assertNull(null)
    }
}
