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

    // ---- FSM ----

    @Test
    public fun fsmTransitionsAndHooks() {
        data class Ctx(
            var health: Float = 100f,
            var enemyNear: Boolean = false,
        )
        val log = mutableListOf<String>()
        val fsm =
            FsmBuilder<Ctx>()
                .state("patrol", onEnter = { log.add("enter-patrol") })
                .state("combat", onEnter = { log.add("enter-combat") })
                .state("flee", onEnter = { log.add("enter-flee") })
                .transition("patrol", "combat") { it.enemyNear }
                .transition("combat", "flee") { it.health < 25f }
                .transition("flee", "patrol", minTimeInState = 2f) { it.health > 80f }
                .build()
        val ctx = Ctx()
        fsm.update(ctx, 0.1f)
        assertEquals("patrol", fsm.currentStateName)
        ctx.enemyNear = true
        assertTrue(fsm.update(ctx, 0.1f))
        assertEquals("combat", fsm.currentStateName)
        ctx.health = 10f
        fsm.update(ctx, 0.1f)
        assertEquals("flee", fsm.currentStateName)
        ctx.health = 90f
        fsm.update(ctx, 0.5f)
        assertEquals("flee", fsm.currentStateName)
        fsm.update(ctx, 2f)
        assertEquals("patrol", fsm.currentStateName)
        assertEquals(3, fsm.transitionCount)
        assertTrue(log.contains("enter-combat"))
    }

    @Test
    public fun pushdownAutomatonStacks() {
        val log = mutableListOf<String>()
        val automaton =
            PushdownAutomaton(
                listOf(
                    FsmState<Unit>("game", onEnter = { log.add("game") }),
                    FsmState<Unit>("pause", onEnter = { log.add("pause") }),
                    FsmState<Unit>("settings", onEnter = { log.add("settings") }),
                ),
                initialState = "game",
            )
        automaton.update(Unit, 0.1f)
        automaton.push(Unit, "pause")
        automaton.push(Unit, "settings")
        assertEquals(3, automaton.depth)
        assertEquals("settings", automaton.pop(Unit))
        assertEquals("pause", automaton.currentStateName())
        assertEquals("pause", automaton.pop(Unit))
        assertNull(automaton.pop(Unit))
        assertEquals("game", automaton.currentStateName())
    }

    // ---- Perception ----

    @Test
    public fun visionConeAndOcclusion() {
        val perception = Perception(viewDistance = 20f, viewHalfAngle = 0.6f)
        val eye = Vec3.ZERO
        val facing = Vec3(0f, 0f, -1f)
        assertTrue(perception.canSee(eye, facing, Vec3(0f, 0f, -10f)))
        assertFalse(perception.canSee(eye, facing, Vec3(0f, 0f, 10f)))
        assertFalse(perception.canSee(eye, facing, Vec3(0f, 0f, -30f)))
        assertTrue(perception.canSee(eye, facing, Vec3(0f, 0f, 1f)))
        val wall =
            Occlusion.blocker(
                boxes = listOf(Vec3(-2f, -2f, -6f) to Vec3(2f, 2f, -5f)),
            )
        assertFalse(perception.canSee(eye, facing, Vec3(0f, 0f, -10f), wall))
        assertTrue(
            perception.visibilityStrength(eye, facing, Vec3(0f, 0f, -3f)) >
                perception.visibilityStrength(eye, facing, Vec3(0f, 0f, -15f)),
        )
    }

    @Test
    public fun awarenessBuildsDecaysAndAlerts() {
        val perception = Perception(awarenessGainRate = 2f, awarenessDecayRate = 0.5f)
        val eye = Vec3.ZERO
        val facing = Vec3(0f, 0f, -1f)
        var now = 0f
        repeat(30) {
            now += 1f / 30f
            perception.updateVision(
                eye,
                facing,
                listOf(1 to Vec3(0f, 0f, -5f)),
                now,
                1f / 30f,
            )
        }
        assertTrue(perception.awareness > 0.7f, "awareness ${perception.awareness}")
        assertTrue(
            perception.alertLevel == AlertLevel.ALERTED ||
                perception.alertLevel == AlertLevel.COMBAT,
        )
        assertNotNull(perception.primaryTarget())
        repeat(300) {
            now += 1f / 30f
            perception.updateVision(eye, facing, emptyList(), now, 1f / 30f)
        }
        assertClose(0f, perception.awareness, 0.01f)
        assertEquals(AlertLevel.UNAWARE, perception.alertLevel)
    }

    @Test
    public fun hearingAttenuatesWithDistance() {
        val perception = Perception(hearingRadius = 20f)
        assertTrue(perception.hearingStrength(2f, 1f) > 0.8f)
        assertClose(0f, perception.hearingStrength(25f, 1f))
        assertClose(0f, perception.hearingStrength(15f, 0.5f))
        val heard =
            perception.hearSound(
                sourceId = 9,
                position = Vec3(3f, 0f, 0f),
                listenerPosition = Vec3.ZERO,
                loudness = 1f,
                now = 0f,
                dt = 0.5f,
            )
        assertTrue(heard)
        assertNotNull(perception.memoryOf(9))
        assertTrue(perception.awareness > 0f)
        assertTrue(perception.awareness <= 0.75f)
    }

    // ---- Inventory ----

    private fun itemDatabase(): ItemDatabase =
        ItemDatabase(
            listOf(
                ItemDef("potion", "Potion", maxStack = 10, weight = 0.5f, value = 25),
                ItemDef(
                    "sword",
                    "Sword",
                    maxStack = 1,
                    weight = 3f,
                    value = 100,
                    equipSlot = EquipSlot.MAIN_HAND,
                ),
                ItemDef(
                    "shield",
                    "Shield",
                    maxStack = 1,
                    weight = 4f,
                    value = 80,
                    equipSlot = EquipSlot.OFF_HAND,
                ),
                ItemDef(
                    "gem",
                    "Gem",
                    maxStack = 99,
                    weight = 0.1f,
                    value = 200,
                    rarity = ItemRarity.RARE,
                    tags = setOf("treasure"),
                ),
            ),
        )

    @Test
    public fun inventoryStackingAndCapacity() {
        val inventory = Inventory(itemDatabase(), slotCapacity = 3)
        assertEquals(25, inventory.add("potion", 25))
        assertEquals(25, inventory.countOf("potion"))
        assertEquals(3, inventory.usedSlots())
        assertEquals(0, inventory.add("gem", 5))
        assertEquals(10, inventory.remove("potion", 10))
        assertEquals(15, inventory.countOf("potion"))
        assertEquals(5, inventory.add("gem", 5))
        assertTrue(inventory.has("gem", 5))
        assertFalse(inventory.removeExact("gem", 99))
        assertTrue(inventory.removeExact("gem", 5))
    }

    @Test
    public fun inventoryWeightLimitAndTransfer() {
        val database = itemDatabase()
        val bag = Inventory(database, slotCapacity = 10, weightCapacity = 5f)
        assertEquals(1, bag.add("sword", 5))
        val other = Inventory(database, slotCapacity = 10)
        other.add("potion", 10)
        val moved = other.transferTo(bag, "potion", 4)
        assertEquals(4, moved)
        assertEquals(6, other.countOf("potion"))
        assertEquals(4, bag.countOf("potion"))
    }

    @Test
    public fun equipUnequipAndSplit() {
        val inventory = Inventory(itemDatabase(), slotCapacity = 5)
        inventory.add("sword", 1)
        inventory.add("potion", 8)
        assertTrue(inventory.equip("sword"))
        assertEquals(0, inventory.stacks().count { it.itemId == "sword" })
        assertEquals(1, inventory.countOf("sword"))
        assertNotNull(inventory.equippedIn(EquipSlot.MAIN_HAND))
        assertTrue(inventory.unequip(EquipSlot.MAIN_HAND))
        assertNull(inventory.equippedIn(EquipSlot.MAIN_HAND))
        val potionSlot = inventory.stacks().indexOfFirst { it.itemId == "potion" }
        val slotIndex = (0 until 5).first { inventory.slot(it)?.itemId == "potion" }
        assertTrue(potionSlot >= 0)
        assertTrue(inventory.splitStack(slotIndex, 3))
        assertEquals(8, inventory.countOf("potion"))
        inventory.sortAndCompact()
        assertEquals(8, inventory.countOf("potion"))
        val serialized = inventory.serialize()
        val restored = Inventory.deserialize(itemDatabase(), serialized, slotCapacity = 5)
        assertEquals(inventory.countOf("potion"), restored.countOf("potion"))
        assertEquals(inventory.countOf("sword"), restored.countOf("sword"))
    }

    @Test
    public fun lootTableDeterministicAndExpected() {
        val table =
            LootTable(
                listOf(
                    LootEntry("potion", weight = 3f, minCount = 1, maxCount = 2),
                    LootEntry("gem", weight = 1f),
                    LootEntry("sword", chance = 0.1f),
                ),
                rolls = 2,
            )
        val first = table.roll(DeterministicRng(42L))
        val second = table.roll(DeterministicRng(42L))
        assertEquals(first, second)
        assertTrue(first.isNotEmpty())
        assertClose(0.5f, table.expectedCount("gem"), 0.001f)
        assertClose(0.1f, table.expectedCount("sword"), 0.001f)
        var gemTotal = 0
        val rng = DeterministicRng(8L)
        repeat(4000) {
            gemTotal +=
                table
                    .roll(rng)
                    .filter { it.itemId == "gem" }
                    .sumOf { it.count }
        }
        assertClose(0.5f, gemTotal / 4000f, 0.05f)
    }

    // ---- Quests ----

    private fun questLog(): QuestLog =
        QuestLog(
            listOf(
                QuestDef(
                    id = "rats",
                    title = "Rat Problem",
                    objectives =
                        listOf(
                            QuestObjective("kill-rats", "Kill rats", "kill:rat", requiredCount = 3),
                            QuestObjective("bonus", "Find cheese", "collect:cheese", optional = true),
                        ),
                    reward = QuestReward(experience = 50, currency = 20),
                ),
                QuestDef(
                    id = "boss",
                    title = "Rat King",
                    objectives =
                        listOf(
                            QuestObjective("kill-king", "Kill the Rat King", "kill:rat-king"),
                        ),
                    prerequisiteQuestIds = listOf("rats"),
                    reward = QuestReward(experience = 200),
                ),
            ),
        )

    @Test
    public fun questLifecycleAndPrerequisites() {
        val log = questLog()
        assertEquals(QuestState.AVAILABLE, log.stateOf("rats"))
        assertEquals(QuestState.LOCKED, log.stateOf("boss"))
        assertFalse(log.accept("boss"))
        assertTrue(log.accept("rats"))
        log.reportEvent("kill:rat", 2)
        assertEquals(QuestState.ACTIVE, log.stateOf("rats"))
        val completed = log.reportEvent("kill:rat", 1)
        assertEquals(listOf("rats"), completed)
        assertEquals(QuestState.COMPLETED, log.stateOf("rats"))
        assertEquals(QuestState.AVAILABLE, log.stateOf("boss"))
        val reward = log.turnIn("rats")
        assertNotNull(reward)
        assertEquals(50, reward.experience)
        assertEquals(QuestState.TURNED_IN, log.stateOf("rats"))
    }

    @Test
    public fun sequentialObjectivesAndJournal() {
        val log =
            QuestLog(
                listOf(
                    QuestDef(
                        id = "story",
                        title = "Story",
                        objectives =
                            listOf(
                                QuestObjective("talk", "Talk to elder", "talk:elder"),
                                QuestObjective("go", "Go to cave", "reach:cave"),
                            ),
                        sequential = true,
                    ),
                ),
            )
        log.accept("story")
        log.reportEvent("reach:cave")
        assertEquals(0, log.progress("story").countOf("go"))
        log.reportEvent("talk:elder")
        log.reportEvent("reach:cave")
        assertEquals(QuestState.COMPLETED, log.stateOf("story"))
        val serialized = log.serialize()
        val restored =
            QuestLog(
                listOf(
                    QuestDef(
                        id = "story",
                        title = "Story",
                        objectives =
                            listOf(
                                QuestObjective("talk", "Talk to elder", "talk:elder"),
                                QuestObjective("go", "Go to cave", "reach:cave"),
                            ),
                        sequential = true,
                    ),
                ),
            )
        restored.deserialize(serialized)
        assertEquals(QuestState.COMPLETED, restored.stateOf("story"))
    }

    @Test
    public fun questEventsEmitted() {
        val log = questLog()
        val events = mutableListOf<QuestEvent>()
        log.addListener { events.add(it) }
        log.accept("rats")
        log.reportEvent("kill:rat", 3)
        assertTrue(events.any { it is QuestEvent.ObjectiveCompleted })
        assertTrue(
            events.any {
                it is QuestEvent.StateChanged && it.to == QuestState.COMPLETED
            },
        )
        assertTrue(log.journalLines().isEmpty())
    }

    // ---- Stats ----

    @Test
    public fun attributeModifierStackingOrder() {
        val stats = StatBlock()
        val strength = stats.define("strength", 10f)
        strength.addModifier(StatModifier("gear", ModifierKind.FLAT, 5f))
        strength.addModifier(StatModifier("buff", ModifierKind.PERCENT_ADD, 0.2f))
        strength.addModifier(StatModifier("buff2", ModifierKind.PERCENT_ADD, 0.3f))
        strength.addModifier(StatModifier("curse", ModifierKind.PERCENT_MULTIPLY, -0.5f))
        // (10 + 5) * 1.5 * 0.5 = 11.25
        assertClose(11.25f, strength.value(), 0.001f)
        stats.removeModifiersFrom("curse")
        assertClose(22.5f, strength.value(), 0.001f)
    }

    @Test
    public fun resourcePoolBehaviour() {
        val health = ResourcePool("health", 100f, regenPerSecond = 5f)
        assertTrue(health.isFull)
        assertClose(30f, health.damage(30f))
        assertClose(0.7f, health.fraction)
        health.update(2f)
        assertClose(80f, health.current)
        assertFalse(health.spend(100f))
        assertTrue(health.spend(80f))
        assertTrue(health.isEmpty)
        assertClose(50f, health.restore(50f))
        assertClose(50f, health.restore(100f))
        assertTrue(health.isFull)
    }

    @Test
    public fun resistancesMitigate() {
        val resistances = Resistances()
        resistances.setResistance(DamageType.FIRE, 0.5f)
        resistances.flatArmour = 100f
        assertClose(
            50f,
            resistances.mitigate(DamagePacket(100f, DamageType.FIRE)),
        )
        assertClose(
            50f,
            resistances.mitigate(DamagePacket(100f, DamageType.PHYSICAL)),
        )
        assertClose(
            100f,
            resistances.mitigate(DamagePacket(100f, DamageType.TRUE)),
        )
        resistances.setResistance(DamageType.FROST, 0.99f)
        assertClose(0.75f, resistances.resistance(DamageType.FROST))
        assertClose(2f, Resistances.effectiveHealthMultiplier(0.5f))
    }

    @Test
    public fun statusEffectsStackTickAndExpire() {
        val stats = StatBlock()
        stats.define("speed", 10f)
        val effects = StatusEffects(stats)
        val slow =
            StatusEffectDef(
                id = "slow",
                name = "Slow",
                durationSeconds = 3f,
                stacking = EffectStacking.STACK,
                maxStacks = 3,
                modifiers =
                    mapOf(
                        "speed" to listOf(StatModifier("x", ModifierKind.PERCENT_ADD, -0.1f)),
                    ),
            )
        effects.apply(slow)
        effects.apply(slow)
        assertEquals(2, effects.stacksOf("slow"))
        assertClose(8f, stats.value("speed"), 0.001f)
        val poison =
            StatusEffectDef(
                id = "poison",
                name = "Poison",
                durationSeconds = 3f,
                damagePerSecond = 5f,
                tickIntervalSeconds = 1f,
            )
        effects.apply(poison)
        var totalDamage = 0f
        repeat(3) {
            val packets = effects.update(1f)
            totalDamage += packets.sumOf { it.amount.toDouble() }.toFloat()
        }
        assertClose(15f, totalDamage)
        assertFalse(effects.has("poison"))
        assertFalse(effects.has("slow"))
        assertClose(10f, stats.value("speed"), 0.001f)
    }

    @Test
    public fun experienceCurveAndLevels() {
        val curve = ExperienceCurve(baseExperience = 100, growthFactor = 1.5f)
        assertEquals(100, curve.experienceForNextLevel(1))
        assertEquals(150, curve.experienceForNextLevel(2))
        assertEquals(250, curve.totalExperienceForLevel(3))
        assertEquals(3, curve.levelForTotalExperience(250))
        val tracker = LevelTracker(curve)
        assertEquals(2, tracker.addExperience(250))
        assertEquals(3, tracker.level)
        assertClose(0f, tracker.progressFraction())
    }

    // ---- Dialogue ----

    @Test
    public fun dialogueBranchingAndConditions() {
        val graph =
            DialogueGraph(
                listOf(
                    DialogueNode(
                        id = "start",
                        speaker = "Elder",
                        text = "Help us, {name}.",
                        choices =
                            listOf(
                                DialogueChoice(
                                    "I will help",
                                    "accept",
                                    effects = listOf(DialogueEffect.SetFlag("accepted")),
                                ),
                                DialogueChoice(
                                    "Show me the reward",
                                    "reward",
                                    condition = DialogueCondition.IntAtLeast("gold", 10),
                                ),
                                DialogueChoice("Goodbye", "bye"),
                            ),
                    ),
                    DialogueNode("accept", "Elder", "Thank you!", nextNodeId = "bye"),
                    DialogueNode("reward", "Elder", "Here is gold.", nextNodeId = "bye"),
                    DialogueNode("bye", "Elder", "Farewell."),
                    DialogueNode("orphan", "Nobody", "Unreachable"),
                ),
                startNodeId = "start",
            )
        assertEquals(listOf("orphan"), graph.unreachableNodeIds())
        val variables = DialogueVariables()
        variables.setString("name", "Emanuel")
        val runner = DialogueRunner(graph, variables)
        assertEquals("Help us, Emanuel.", runner.renderedText())
        assertEquals(2, runner.availableChoices().size)
        assertTrue(runner.chooseByText("I will help"))
        assertTrue(variables.getBoolean("accepted"))
        assertEquals("accept", runner.currentNodeId)
        assertTrue(runner.advance())
        assertEquals("bye", runner.currentNodeId)
        assertTrue(runner.advance())
        assertTrue(runner.isFinished)
        val richVariables = DialogueVariables()
        richVariables.setInt("gold", 50)
        val richRunner = DialogueRunner(graph, richVariables)
        assertEquals(3, richRunner.availableChoices().size)
    }

    // ---- Spawners ----

    @Test
    public fun waveSpawnerEmitsAndAdvances() {
        val spawner =
            WaveSpawner(
                waves =
                    listOf(
                        WaveDef(
                            entries =
                                listOf(
                                    SpawnEntry("goblin", count = 3, intervalSeconds = 0.5f),
                                ),
                            restSeconds = 1f,
                        ),
                        WaveDef(
                            entries = listOf(SpawnEntry("orc", count = 2, intervalSeconds = 0f)),
                        ),
                    ),
                spawnPoints = listOf(Vec3.ZERO, Vec3(5f, 0f, 0f)),
                seed = 5L,
            )
        var spawned = 0
        var guard = 0
        while (!spawner.finished && guard < 1000) {
            val requests = spawner.update(0.25f)
            spawned += requests.size
            if (requests.isNotEmpty()) {
                spawner.notifyDeath(requests.size)
            }
            guard++
        }
        assertTrue(spawner.finished)
        assertEquals(5, spawned)
        assertEquals(5, spawner.totalSpawned)
    }

    @Test
    public fun budgetWaveGeneratorSpendsBudget() {
        val catalogue =
            listOf(
                BudgetWaveGenerator.CatalogueEntry("goblin", cost = 1, weight = 3f),
                BudgetWaveGenerator.CatalogueEntry("orc", cost = 3, weight = 2f),
                BudgetWaveGenerator.CatalogueEntry(
                    "troll",
                    cost = 10,
                    maxPerWave = 1,
                    weight = 1f,
                    minWave = 2,
                ),
            )
        val wave = BudgetWaveGenerator.generate(catalogue, 30, waveIndex = 3, DeterministicRng(2L))
        assertTrue(wave.totalCost() <= 30)
        assertTrue(wave.totalCost() >= 27)
        assertTrue(wave.entries.none { it.archetypeId == "troll" && it.count > 1 })
        val early = BudgetWaveGenerator.generate(catalogue, 30, waveIndex = 0, DeterministicRng(2L))
        assertTrue(early.entries.none { it.archetypeId == "troll" })
    }

    @Test
    public fun difficultyScalingCurves() {
        assertClose(20f, DifficultyScaling.linear(10f, 2f, 5))
        assertTrue(
            DifficultyScaling.exponential(10f, 1.1f, 10) >
                DifficultyScaling.linear(10f, 1f, 10),
        )
        assertTrue(DifficultyScaling.waveBudget(5) > DifficultyScaling.waveBudget(1))
        assertClose(1f, DifficultyScaling.levelMultiplier(0))
        assertTrue(DifficultyScaling.levelMultiplier(5) > 1f)
        assertTrue(DifficultyScaling.levelMultiplier(-20) >= 0.25f)
    }

    @Test
    public fun encounterDirectorPacing() {
        val director =
            EncounterDirector(
                archetypes = listOf("goblin", "orc"),
                spawnPoints = listOf(Vec3.ZERO),
                baseTargetAlive = 6,
                spawnCooldownSeconds = 1f,
                seed = 3L,
            )
        assertClose(0f, director.intensityAt(0f))
        assertClose(1f, director.intensityAt(director.cycleSeconds * 0.5f))
        var spawned = 0
        repeat(200) {
            spawned += director.update(0.5f).size
            if (it % 3 == 0) director.notifyDeath(1)
        }
        assertTrue(spawned > 5)
        assertTrue(director.aliveCount <= director.baseTargetAlive + 3)
    }
}
