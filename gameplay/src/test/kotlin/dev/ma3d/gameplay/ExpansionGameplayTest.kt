package dev.ma3d.gameplay

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ExpansionGameplayTest {
    private fun assertClose(
        expected: Float,
        actual: Float,
        epsilon: Float = 1e-4f,
    ) {
        assertTrue(abs(expected - actual) <= epsilon, "expected $expected, got $actual")
    }

    // ---- RNG ----

    @Test
    public fun rngDeterministicAndBounded() {
        val a = DeterministicRng(42L)
        val b = DeterministicRng(42L)
        repeat(1000) {
            assertEquals(a.nextLong(), b.nextLong())
        }
        val rng = DeterministicRng(7L)
        repeat(10000) {
            val value = rng.nextInt(6)
            assertTrue(value in 0..5)
            val f = rng.nextFloat()
            assertTrue(f in 0f..1f)
        }
        val snapshot = rng.stateSnapshot()
        val next = rng.nextLong()
        rng.restoreState(snapshot)
        assertEquals(next, rng.nextLong())
    }

    @Test
    public fun rngDistributionsSane() {
        val rng = DeterministicRng(123L)
        var sum = 0f
        val samples = 20000
        repeat(samples) { sum += rng.nextFloat() }
        assertClose(0.5f, sum / samples, 0.02f)
        var gaussianSum = 0f
        repeat(samples) { gaussianSum += rng.nextGaussian(10f, 2f) }
        assertClose(10f, gaussianSum / samples, 0.1f)
        val shuffled = DeterministicRng(1L).shuffled((1..20).toList())
        assertEquals((1..20).toSet(), shuffled.toSet())
        assertEquals(20, shuffled.size)
        val forkA = DeterministicRng(5L).fork(1L).nextLong()
        val forkB = DeterministicRng(5L).fork(2L).nextLong()
        assertTrue(forkA != forkB)
    }

    @Test
    public fun diceNotation() {
        val rng = DeterministicRng(99L)
        repeat(1000) {
            val roll = Dice.rollNotation(rng, "2d6+3")
            assertTrue(roll in 5..15)
        }
        assertEquals(5..15, Dice.notationRange("2d6+3"))
        assertEquals(1..20, Dice.notationRange("d20"))
        assertFailsWith<IllegalArgumentException> { Dice.rollNotation(rng, "banana") }
    }

    // ---- Pathfinding ----

    private fun mazeGrid(): GridMap =
        GridMap.fromAscii(
            listOf(
                "..........",
                ".####.###.",
                "....#.#...",
                ".##.#.###.",
                ".#....#...",
                ".#.####.#.",
                "...#......",
                "..........",
            ),
        )

    @Test
    public fun aStarFindsOptimalPathAroundWalls() {
        val grid = mazeGrid()
        val result = Pathfinding.aStar(grid, GridCell(0, 0), GridCell(9, 7))
        assertTrue(result.found)
        assertEquals(GridCell(0, 0), result.cells.first())
        assertEquals(GridCell(9, 7), result.cells.last())
        for (cell in result.cells) {
            assertTrue(grid.isWalkable(cell))
        }
        for (i in 1 until result.cells.size) {
            val step = result.cells[i - 1].chebyshevTo(result.cells[i])
            assertEquals(1, step)
        }
        // A* cost equals Dijkstra cost (optimality).
        val dijkstra = Pathfinding.dijkstra(grid, GridCell(0, 0))
        assertClose(dijkstra.getValue(GridCell(9, 7)), result.cost, 0.001f)
    }

    @Test
    public fun aStarUnreachableAndTrivial() {
        val grid =
            GridMap.fromAscii(
                listOf(
                    "...",
                    "###",
                    "...",
                ),
            )
        val blocked = Pathfinding.aStar(grid, GridCell(0, 0), GridCell(0, 2))
        assertFalse(blocked.found)
        val trivial = Pathfinding.aStar(grid, GridCell(1, 0), GridCell(1, 0))
        assertTrue(trivial.found)
        assertEquals(1, trivial.cells.size)
        assertClose(0f, trivial.cost)
        val bfs = Pathfinding.bfs(grid, GridCell(0, 0), GridCell(2, 0))
        assertTrue(bfs.found)
        assertEquals(3, bfs.cells.size)
    }

    @Test
    public fun weightedCostsSteerPath() {
        val grid =
            GridMap.fromAscii(
                listOf(
                    ".999.",
                    ".....",
                ),
            )
        val result =
            Pathfinding.aStar(
                grid,
                GridCell(0, 0),
                GridCell(4, 0),
                allowDiagonals = false,
            )
        assertTrue(result.found)
        // Cheaper to detour through row 1 than cross the 9-cost cells.
        assertTrue(result.cells.any { it.y == 1 })
        assertTrue(result.cost < 10f)
    }

    @Test
    public fun cornerCuttingPrevention() {
        val grid =
            GridMap.fromAscii(
                listOf(
                    ".#",
                    "#.",
                ),
            )
        val strict =
            Pathfinding.aStar(
                grid,
                GridCell(0, 0),
                GridCell(1, 1),
                preventCornerCutting = true,
            )
        assertFalse(strict.found)
        val loose =
            Pathfinding.aStar(
                grid,
                GridCell(0, 0),
                GridCell(1, 1),
                preventCornerCutting = false,
            )
        assertTrue(loose.found)
    }

    @Test
    public fun flowFieldGuidesToGoal() {
        val grid = mazeGrid()
        val field = FlowField(grid)
        field.compute(listOf(GridCell(9, 7)))
        assertClose(0f, field.costAt(GridCell(9, 7)))
        assertTrue(field.isReachable(GridCell(0, 0)))
        val path = field.followPath(GridCell(0, 0))
        assertTrue(path.isNotEmpty())
        assertEquals(GridCell(9, 7), path.last())
        // Cost strictly decreases along the followed path.
        for (i in 1 until path.size) {
            assertTrue(field.costAt(path[i]) < field.costAt(path[i - 1]))
        }
        val direction = field.worldDirectionAt(grid.cellToWorld(GridCell(0, 0)))
        assertTrue(direction.length() > 0f)
    }

    @Test
    public fun lineOfSightAndSmoothing() {
        val grid =
            GridMap.fromAscii(
                listOf(
                    ".....",
                    "..#..",
                    ".....",
                ),
            )
        assertTrue(Pathfinding.hasLineOfSight(grid, GridCell(0, 0), GridCell(4, 0)))
        assertFalse(Pathfinding.hasLineOfSight(grid, GridCell(0, 1), GridCell(4, 1)))
        val open = GridMap(10, 10)
        val result = Pathfinding.aStar(open, GridCell(0, 0), GridCell(9, 9))
        val smoothed = Pathfinding.smoothPath(open, result.cells)
        assertEquals(2, smoothed.size)
        assertEquals(GridCell(0, 0), smoothed.first())
        assertEquals(GridCell(9, 9), smoothed.last())
    }

    @Test
    public fun gridWorldConversionAndNearestWalkable() {
        val grid = GridMap(10, 10, cellSize = 2f)
        grid.setBlocked(GridCell(5, 5))
        val world = grid.cellToWorld(GridCell(5, 5))
        assertEquals(GridCell(5, 5), grid.worldToCell(world))
        val nearest = grid.nearestWalkable(GridCell(5, 5))
        assertNotNull(nearest)
        assertTrue(grid.isWalkable(nearest))
        assertEquals(1, nearest.manhattanTo(GridCell(5, 5)))
    }

    @Test
    public fun navMeshPathAcrossGrid() {
        val grid = mazeGrid()
        val mesh = NavMesh.fromGrid(grid)
        val path =
            mesh.findPath(
                grid.cellToWorld(GridCell(0, 0)),
                grid.cellToWorld(GridCell(9, 7)),
            )
        assertTrue(path.size >= 2)
        assertTrue(Pathfinding.pathLength(path) > 5f)
        val triangle = mesh.triangles.first()
        assertTrue(triangle.area() > 0f)
        assertTrue(triangle.containsXZ(triangle.centroid()))
    }

    @Test
    public fun heuristicsAdmissibleOnOpenGrid() {
        val from = GridCell(0, 0)
        val to = GridCell(3, 4)
        assertClose(7f, Pathfinding.heuristic(Heuristic.MANHATTAN, from, to))
        assertClose(5f, Pathfinding.heuristic(Heuristic.EUCLIDEAN, from, to))
        assertClose(4f, Pathfinding.heuristic(Heuristic.CHEBYSHEV, from, to))
        assertTrue(
            Pathfinding.heuristic(Heuristic.OCTILE, from, to) <=
                Pathfinding.heuristic(Heuristic.MANHATTAN, from, to),
        )
    }

    // ---- Steering ----

    @Test
    public fun seekArrivesAtTarget() {
        val agent = Agent(0, Vec3.ZERO, maxSpeed = 4f)
        val target = Vec3(10f, 0f, 0f)
        repeat(600) {
            agent.applySteering(Steering.arrive(agent, target, slowingRadius = 3f), 1f / 60f)
        }
        assertTrue(agent.position.distanceTo(target) < 0.2f)
        assertTrue(agent.speed() < 0.5f)
    }

    @Test
    public fun fleeAndPursueEvade() {
        val agent = Agent(0, Vec3.ZERO)
        val fleeForce = Steering.flee(agent, Vec3(1f, 0f, 0f))
        assertTrue(fleeForce.x < 0f)
        assertEquals(Vec3.ZERO, Steering.flee(agent, Vec3(100f, 0f, 0f), panicDistance = 5f))
        val pursuer = Agent(1, Vec3.ZERO, maxSpeed = 5f)
        val target = Agent(2, Vec3(5f, 0f, 0f), velocity = Vec3(0f, 0f, 3f))
        repeat(600) {
            pursuer.applySteering(Steering.pursue(pursuer, target), 1f / 60f)
            target.position += target.velocity * (1f / 60f)
        }
        assertTrue(pursuer.position.distanceTo(target.position) < 2f)
    }

    @Test
    public fun flockingKeepsAgentsApartAndTogether() {
        val rng = DeterministicRng(3L)
        val agents =
            (0 until 20).map { id ->
                Agent(
                    id,
                    Vec3(rng.nextFloatInRange(-2f, 2f), 0f, rng.nextFloatInRange(-2f, 2f)),
                    velocity = Vec3(2f, 0f, 0f),
                    maxSpeed = 3f,
                )
            }
        repeat(300) {
            val forces =
                agents.map { agent ->
                    Steering.flock(agent, agents) +
                        Steering.containment(agent, Vec3(-10f, -1f, -10f), Vec3(30f, 1f, 10f))
                }
            agents.forEachIndexed { index, agent ->
                agent.applySteering(forces[index], 1f / 60f)
            }
        }
        // Flock moved +X and stayed roughly together.
        val centreX = agents.sumOf { it.position.x.toDouble() } / agents.size
        assertTrue(centreX > 2f)
        var minPairDistance = Float.MAX_VALUE
        for (i in agents.indices) {
            for (j in i + 1 until agents.size) {
                minPairDistance =
                    minOf(
                        minPairDistance,
                        agents[i].position.distanceTo(agents[j].position),
                    )
            }
        }
        assertTrue(minPairDistance > 0.05f, "agents collapsed: $minPairDistance")
        for (agent in agents) assertTrue(agent.position.isFinite())
    }

    @Test
    public fun obstacleAvoidanceSteersAround() {
        val agent = Agent(0, Vec3.ZERO, velocity = Vec3(3f, 0f, 0f), maxSpeed = 3f)
        val obstacles = listOf(Vec3(2f, 0f, 0.2f) to 0.8f)
        val force = Steering.obstacleAvoidance(agent, obstacles)
        assertTrue(force.length() > 0f)
        assertTrue(force.z < 0f)
        val clear = Steering.obstacleAvoidance(agent, listOf(Vec3(2f, 0f, 5f) to 0.8f))
        assertEquals(Vec3.ZERO, clear)
    }

    @Test
    public fun wanderAndPathFollowing() {
        val agent = Agent(0, Vec3.ZERO, velocity = Vec3(1f, 0f, 0f))
        val wander = WanderBehaviour(seed = 11L)
        repeat(120) { agent.applySteering(wander.update(agent, 1f / 60f), 1f / 60f) }
        assertTrue(agent.position.length() > 0.5f)
        assertTrue(agent.position.isFinite())

        val follower =
            PathFollower(
                listOf(Vec3(5f, 0f, 0f), Vec3(5f, 0f, 5f), Vec3(0f, 0f, 5f)),
            )
        val walker = Agent(1, Vec3.ZERO, maxSpeed = 4f)
        var steps = 0
        while (!follower.finished && steps < 3600) {
            walker.applySteering(follower.update(walker), 1f / 60f)
            steps++
        }
        assertTrue(follower.finished, "path not finished after $steps steps")
        assertTrue(walker.position.distanceTo(Vec3(0f, 0f, 5f)) < 1.5f)
        assertClose(1f, follower.progress())
    }

    @Test
    public fun orbitMaintainsRadius() {
        val agent = Agent(0, Vec3(5f, 0f, 0f), velocity = Vec3(0f, 0f, 3f), maxSpeed = 3f)
        repeat(600) {
            agent.applySteering(Steering.orbit(agent, Vec3.ZERO, 5f), 1f / 60f)
        }
        assertClose(5f, agent.position.length(), 0.6f)
    }

    // ---- Behaviour tree ----

    @Test
    public fun sequenceSelectorAndBlackboard() {
        val blackboard = Blackboard()
        val tree =
            BehaviorTree(
                Bt.selector(
                    "root",
                    Bt.sequence(
                        "attack",
                        Bt.condition("has-target") { it.getBoolean("hasTarget") },
                        Bt.instant("attack") { it.increment("attacks") },
                    ),
                    Bt.instant("idle") { it.increment("idles") },
                ),
                blackboard,
            )
        assertEquals(BtStatus.SUCCESS, tree.tick(0.1f))
        assertEquals(1, blackboard.getInt("idles"))
        blackboard.setBoolean("hasTarget", true)
        assertEquals(BtStatus.SUCCESS, tree.tick(0.1f))
        assertEquals(1, blackboard.getInt("attacks"))
        assertTrue(Bt.nodeCount(tree.root) >= 5)
        assertTrue(Bt.describe(tree.root).contains("attack"))
    }

    @Test
    public fun runningNodesResumeWithMemory() {
        var conditionChecks = 0
        val tree =
            BehaviorTree(
                Bt.sequence(
                    "seq",
                    Bt.condition("once") {
                        conditionChecks++
                        true
                    },
                    BtWait("wait", 0.3f),
                    Bt.instant("done") { it.setBoolean("done", true) },
                ),
            )
        assertEquals(BtStatus.RUNNING, tree.tick(0.1f))
        assertEquals(BtStatus.RUNNING, tree.tick(0.1f))
        assertEquals(BtStatus.SUCCESS, tree.tick(0.1f))
        assertEquals(1, conditionChecks)
        assertTrue(tree.blackboard.getBoolean("done"))
    }

    @Test
    public fun decoratorsBehave() {
        val blackboard = Blackboard()
        val inverter =
            BtInverter(
                child = BtCondition("never") { false },
            )
        assertEquals(BtStatus.SUCCESS, inverter.tick(blackboard, 0.1f))
        var attempts = 0
        val retry =
            BtRetry(
                child =
                    BtAction("flaky") { _, _ ->
                        attempts++
                        if (attempts < 3) BtStatus.FAILURE else BtStatus.SUCCESS
                    },
                maxAttempts = 5,
            )
        assertEquals(BtStatus.SUCCESS, retry.tick(blackboard, 0.1f))
        assertEquals(3, attempts)
        var repeats = 0
        val repeater =
            BtRepeater(
                child =
                    BtAction("count") { _, _ ->
                        repeats++
                        BtStatus.SUCCESS
                    },
                times = 4,
            )
        assertEquals(BtStatus.SUCCESS, repeater.tick(blackboard, 0.1f))
        assertEquals(4, repeats)
    }

    @Test
    public fun cooldownAndTimeout() {
        val blackboard = Blackboard()
        var runs = 0
        val cooldown =
            BtCooldown(
                child =
                    BtAction("act") { _, _ ->
                        runs++
                        BtStatus.SUCCESS
                    },
                cooldownSeconds = 1f,
            )
        assertEquals(BtStatus.SUCCESS, cooldown.tick(blackboard, 0.1f))
        assertEquals(BtStatus.FAILURE, cooldown.tick(blackboard, 0.1f))
        assertEquals(1, runs)
        repeat(8) { cooldown.tick(blackboard, 0.1f) }
        assertEquals(BtStatus.SUCCESS, cooldown.tick(blackboard, 0.1f))
        assertEquals(2, runs)

        val timeout = BtTimeout(child = BtWait("long", 10f), timeoutSeconds = 0.25f)
        assertEquals(BtStatus.RUNNING, timeout.tick(blackboard, 0.1f))
        assertEquals(BtStatus.RUNNING, timeout.tick(blackboard, 0.1f))
        assertEquals(BtStatus.FAILURE, timeout.tick(blackboard, 0.1f))
    }

    @Test
    public fun parallelPolicies() {
        val blackboard = Blackboard()
        val parallel =
            BtParallel(
                children =
                    listOf(
                        BtWait("a", 0.2f),
                        BtAction("instant") { _, _ -> BtStatus.SUCCESS },
                    ),
                successPolicy = ParallelPolicy.REQUIRE_ALL,
                failurePolicy = ParallelPolicy.REQUIRE_ONE,
            )
        assertEquals(BtStatus.RUNNING, parallel.tick(blackboard, 0.1f))
        assertEquals(BtStatus.SUCCESS, parallel.tick(blackboard, 0.1f))
    }

    // ---- GOAP ----

    private fun goapPlanner(): GoapPlanner =
        GoapPlanner(
            listOf(
                GoapAction(
                    "chopWood",
                    effects = mapOf("hasWood" to true),
                    cost = 2f,
                ),
                GoapAction(
                    "makeAxe",
                    preconditions = mapOf("hasWood" to true),
                    effects = mapOf("hasAxe" to true),
                    cost = 1f,
                ),
                GoapAction(
                    "buyAxe",
                    preconditions = mapOf("hasGold" to true),
                    effects = mapOf("hasAxe" to true),
                    cost = 5f,
                ),
                GoapAction(
                    "fightDragon",
                    preconditions = mapOf("hasAxe" to true),
                    effects = mapOf("dragonDead" to true),
                    cost = 3f,
                ),
            ),
        )

    @Test
    public fun goapPlansCheapestPath() {
        val planner = goapPlanner()
        val goal = GoapGoal("slay", mapOf("dragonDead" to true))
        val plan = planner.plan(mapOf("hasGold" to true), goal)
        assertNotNull(plan)
        assertEquals(listOf("chopWood", "makeAxe", "fightDragon"), plan.actionNames())
        assertClose(6f, plan.totalCost)
        val satisfied = planner.plan(mapOf("dragonDead" to true), goal)
        assertNotNull(satisfied)
        assertTrue(satisfied.isEmpty)
        val impossible =
            planner.plan(
                emptyMap(),
                GoapGoal("fly", mapOf("canFly" to true)),
            )
        assertNull(impossible)
    }

    @Test
    public fun goapExecutorInvalidatesOnWorldChange() {
        val planner = goapPlanner()
        val goal = GoapGoal("slay", mapOf("dragonDead" to true))
        val plan = planner.plan(emptyMap(), goal)
        assertNotNull(plan)
        val executor = GoapExecutor(plan)
        assertEquals("chopWood", executor.currentAction()?.name)
        val state = mutableMapOf("hasWood" to true)
        assertEquals(
            GoapExecutor.Status.RUNNING,
            executor.completeCurrentAction(state),
        )
        // Axe material stolen: next precondition breaks after makeAxe step.
        assertEquals(
            GoapExecutor.Status.INVALIDATED,
            executor.completeCurrentAction(emptyMap()),
        )
    }

    @Test
    public fun factStoreNotifies() {
        val store = FactStore()
        var changes = 0
        store.addListener { _, _ -> changes++ }
        store.set("a", true)
        store.set("a", true)
        store.toggle("a")
        assertEquals(2, changes)
        assertFalse(store.get("a"))
    }
}
