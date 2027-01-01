package dev.ma3d.gameplay

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Wave5GameplayTest {
    private fun openGrid(size: Int = 20): GridMap = GridMap(size, size)

    @Test
    fun `dstar lite matches astar cost on static grid`() {
        val grid =
            GridMap.fromAscii(
                listOf(
                    "..........",
                    ".####.....",
                    ".#....##..",
                    ".#.##..#..",
                    ".#..#.....",
                    "...##.###.",
                    "..........",
                ),
            )
        val start = GridCell(0, 0)
        val goal = GridCell(9, 6)
        val astar = Pathfinding.aStar(grid, start, goal)
        val dstar = DStarLite(grid, start, goal).plan()
        assertTrue(astar.found && dstar.found)
        assertEquals(astar.cost, dstar.cost, 0.01f)
        assertEquals(start, dstar.cells.first())
        assertEquals(goal, dstar.cells.last())
    }

    @Test
    fun `dstar lite replans around new obstacle cheaper than full search`() {
        val grid = openGrid(30)
        val start = GridCell(1, 15)
        val goal = GridCell(28, 15)
        val planner = DStarLite(grid, start, goal)
        val initial = planner.plan()
        assertTrue(initial.found)
        // Wall appears across the direct route with one gap.
        val changed = mutableListOf<GridCell>()
        for (y in 0 until 30) {
            if (y == 25) continue
            val cell = GridCell(15, y)
            grid.setBlocked(cell)
            changed.add(cell)
        }
        planner.notifyCellsChanged(changed)
        val report = planner.replan(changed.size)
        assertTrue(report.path.found, "replan failed")
        assertTrue(report.path.cells.none { grid.isBlocked(it) })
        assertTrue(report.path.cells.any { it == GridCell(15, 25) }, "must use the gap")
        val astar = Pathfinding.aStar(grid, start, goal)
        assertEquals(astar.cost, report.path.cost, 0.01f)
    }

    @Test
    fun `dstar lite handles goal becoming unreachable and reopening`() {
        val grid = openGrid(12)
        val planner = DStarLite(grid, GridCell(0, 0), GridCell(11, 11))
        assertTrue(planner.plan().found)
        val wall = (0 until 12).map { GridCell(6, it) }
        wall.forEach { grid.setBlocked(it) }
        planner.notifyCellsChanged(wall)
        assertTrue(!planner.replan().path.found)
        grid.setBlocked(GridCell(6, 6), false)
        planner.notifyCellsChanged(listOf(GridCell(6, 6)))
        assertTrue(planner.replan().path.found)
    }

    @Test
    fun `path replanner only replans when path affected`() {
        val grid = openGrid(20)
        val replanner = PathReplanner(grid, GridCell(0, 10), GridCell(19, 10))
        val initial = replanner.initialPlan()
        assertTrue(initial.found)
        // Irrelevant change far from the path.
        grid.setBlocked(GridCell(5, 0))
        replanner.onCellsChanged(listOf(GridCell(5, 0)), GridCell(0, 10), 0)
        assertEquals(0, replanner.replanCount)
        // Block the path itself.
        val onPath = initial.cells[10]
        grid.setBlocked(onPath)
        val updated = replanner.onCellsChanged(listOf(onPath), GridCell(0, 10), 0)
        assertEquals(1, replanner.replanCount)
        assertTrue(updated.found && updated.cells.none { grid.isBlocked(it) })
        assertTrue(replanner.waypoints().isNotEmpty())
    }

    @Test
    fun `theta star cuts corners with any angle path`() {
        val grid = openGrid(20)
        val theta = ThetaStar.findPath(grid, GridCell(0, 0), GridCell(19, 10))
        val astar = Pathfinding.aStar(grid, GridCell(0, 0), GridCell(19, 10))
        assertTrue(theta.found)
        assertTrue(theta.cells.size < astar.cells.size, "theta should have fewer waypoints")
        val straight = kotlin.math.sqrt(19f * 19f + 10f * 10f)
        assertTrue(theta.cost <= straight * 1.05f, "theta cost ${theta.cost} vs straight $straight")
    }

    @Test
    fun `property dstar equals astar on random grids`() {
        val rng = DeterministicRng(99L)
        repeat(25) { trial ->
            val grid = GridMap(16, 16)
            for (y in 0 until 16) {
                for (x in 0 until 16) {
                    if (rng.nextFloat() < 0.22f) grid.setBlocked(GridCell(x, y))
                }
            }
            val start = GridCell(0, 0)
            val goal = GridCell(15, 15)
            grid.setBlocked(start, false)
            grid.setBlocked(goal, false)
            val astar = Pathfinding.aStar(grid, start, goal)
            val dstar = DStarLite(grid, start, goal).plan()
            assertEquals(astar.found, dstar.found, "trial $trial found mismatch")
            if (astar.found) assertEquals(astar.cost, dstar.cost, 0.05f, "trial $trial cost")
        }
    }

    @Test
    fun `orca two agents swap places without colliding`() {
        val a = CrowdAgent(0, Vec2(-4f, 0f), maxSpeed = 2f)
        val b = CrowdAgent(1, Vec2(4f, 0.3f), maxSpeed = 2f)
        val crowd = CrowdSimulator(listOf(a, b))
        crowd.setGoal(0, Vec2(4f, 0f))
        crowd.setGoal(1, Vec2(-4f, 0.3f))
        var minDistance = Float.MAX_VALUE
        repeat(60 * 8) {
            val stats = crowd.step(1f / 60f)
            minDistance = minOf(minDistance, stats.minPairDistance)
        }
        assertTrue(a.position.x > 3f, "a never arrived: ${a.position}")
        assertTrue(b.position.x < -3f, "b never arrived: ${b.position}")
        assertTrue(minDistance > 0.55f, "agents overlapped: min distance $minDistance")
    }

    @Test
    fun `orca crowd crosses plaza deterministically`() {
        fun run(): Long {
            val agents = mutableListOf<CrowdAgent>()
            val rng = DeterministicRng(5L)
            for (i in 0 until 40) {
                val angle = i / 40f * 6.28318f
                val position =
                    Vec2(kotlin.math.cos(angle) * 9f, kotlin.math.sin(angle) * 9f)
                agents.add(
                    CrowdAgent(
                        i,
                        position + Vec2(rng.nextFloat() * 0.2f, rng.nextFloat() * 0.2f),
                        maxSpeed = 2.2f,
                    ),
                )
            }
            val crowd =
                CrowdSimulator(agents, listOf(CrowdObstacle(Vec2(0f, 0f), 1.2f)))
            for (agent in agents) {
                crowd.setGoal(agent.id, agent.position * -1f)
            }
            var overlaps = 0
            repeat(60 * 20) {
                overlaps += crowd.step(1f / 60f).overlappingPairs
            }
            val arrived =
                agents.count { agent ->
                    agent.position.distanceTo(crowd.goalOf(agent.id)!!) < 1.6f
                }
            assertTrue(arrived >= 32, "only $arrived/40 arrived")
            // Residual pair-frames in the dense centre: about one pair per
            // step on average, never a pile-up.
            assertTrue(overlaps < 1600, "too many overlap frames: $overlaps")
            return crowd.stateHash()
        }
        assertEquals(run(), run())
    }

    @Test
    fun `utility scoring curves and veto`() {
        val flee =
            UtilityAction(
                "flee",
                listOf(
                    Consideration("low health", "health", ResponseCurve.Inverse),
                    Consideration("enemy near", "threat", ResponseCurve.Logistic()),
                ),
            )
        val fight =
            UtilityAction(
                "fight",
                listOf(
                    Consideration("health", "health"),
                    Consideration("ammo", "ammo", ResponseCurve.Threshold(0.1f)),
                ),
            )
        val hurt = mapOf("health" to 0.15f, "threat" to 0.9f, "ammo" to 0.8f)
        val ranking = UtilityScoring.rank(listOf(fight, flee), hurt)
        assertEquals("flee", ranking.first().action.name)
        val noAmmo = mapOf("health" to 0.95f, "threat" to 0.1f, "ammo" to 0f)
        val fightScore = UtilityScoring.score(fight, noAmmo)
        assertEquals(0f, fightScore.score, 1e-6f, "threshold consideration must veto")
    }

    @Test
    fun `utility decider commits and respects cooldown`() {
        val heal =
            UtilityAction(
                "heal",
                listOf(Consideration("hurt", "hurt")),
                cooldownSeconds = 5f,
            )
        val attack =
            UtilityAction(
                "attack",
                listOf(Consideration("threat", "threat")),
            )
        val decider = UtilityDecider(listOf(heal, attack), decisionIntervalSeconds = 0.1f)
        val context = mapOf("hurt" to 0.9f, "threat" to 0.85f)
        assertEquals("heal", decider.decide(0.2f, context).name)
        decider.notifyExecuted("heal")
        assertEquals("attack", decider.decide(0.2f, context).name)
        // Slight context wobble must not flip-flop the decision.
        val wobble = mapOf("hurt" to 0.86f, "threat" to 0.87f)
        repeat(10) { decider.decide(0.2f, wobble) }
        assertTrue(decider.switchCount <= 2, "decider dithered: ${decider.switchCount}")
    }

    @Test
    fun `influence map propagation peak safest and contested`() {
        val map = InfluenceMap(20, 20, decayPerStep = 0.8f, propagationSteps = 10)
        map.deposit("enemy", GridCell(3, 3), 10f)
        map.deposit("ally", GridCell(16, 16), 10f)
        map.propagate()
        assertTrue(map.valueAt("enemy", GridCell(3, 3)) >= 10f)
        assertTrue(map.valueAt("enemy", GridCell(5, 3)) > map.valueAt("enemy", GridCell(9, 3)))
        assertTrue(map.valueAt("enemy", GridCell(9, 3)) > 0f)
        val grid = openGrid(20)
        map.setLayerWeight("enemy", 1f)
        map.setLayerWeight("ally", -1f)
        val safest = map.safestCell(grid)
        assertNotNull(safest)
        assertTrue(safest.first.x > 10, "safest should be near allies: ${safest.first}")
        val gradient = map.gradientAt(GridCell(6, 3))
        assertTrue(gradient.x != 0f || gradient.y != 0f)
    }

    @Test
    fun `scent trail decays and can be followed`() {
        val trail = ScentTrail(20, 20, decayPerSecond = 0.05f)
        for (x in 2..12) trail.deposit(GridCell(x, 10), 0.5f + x * 0.04f)
        trail.update(1f)
        assertTrue(trail.strengthAt(GridCell(12, 10)) > trail.strengthAt(GridCell(2, 10)))
        val step = trail.followStep(GridCell(5, 10))
        assertNotNull(step)
        assertTrue(step.x >= 5, "tracker should head toward fresher scent: $step")
        assertEquals(GridCell(12, 10), trail.freshestCell())
        trail.update(200f)
        assertEquals(null, trail.followStep(GridCell(5, 10)))
    }

    @Test
    fun `reputation propagates through relations and decays`() {
        val reputation =
            ReputationSystem(
                listOf(
                    FactionDef("guild", "Guild", mapOf("thieves" to -0.8f, "town" to 0.5f)),
                    FactionDef("thieves", "Thieves", mapOf("guild" to -0.8f)),
                    FactionDef("town", "Town"),
                ),
            )
        val changes = reputation.applyChange("guild", 50f, "saved the caravan")
        assertEquals(50f, reputation.score("guild"), 0.01f)
        assertTrue(reputation.score("thieves") < -10f, "thieves should resent guild help")
        assertTrue(reputation.score("town") > 5f)
        assertTrue(changes.any { it.tierChanged })
        assertEquals(StandingTier.HONOURED, reputation.tier("guild"))
        assertTrue(reputation.priceMultiplier("guild") < 1f)
        reputation.advanceDays(20f)
        assertTrue(reputation.score("guild") < 50f)
        val snapshot = reputation.snapshot()
        val restored =
            ReputationSystem(
                listOf(FactionDef("guild", "Guild"), FactionDef("thieves", "Thieves"), FactionDef("town", "Town")),
            )
        restored.restore(snapshot)
        assertEquals(reputation.score("guild"), restored.score("guild"), 0.01f)
    }

    @Test
    fun `consequence timeline flags as of day and recap`() {
        val timeline = ConsequenceTimeline()
        timeline.record(
            Consequence("spared-bandit", 2f, "quest:bandits", "Spared the bandit leader", setOf("bandit-alive")),
        )
        timeline.record(
            Consequence("bandit-helps", 9f, "quest:siege", "Bandits defended the town", setOf("town-saved")),
        )
        timeline.record(
            Consequence("bandit-dies", 15f, "quest:finale", "Bandit leader fell", flagsCleared = setOf("bandit-alive")),
        )
        assertTrue(!timeline.hasFlag("bandit-alive"))
        assertTrue(timeline.hasFlag("town-saved"))
        assertTrue("bandit-alive" in timeline.flagsAsOf(5f))
        assertEquals(3, timeline.recapLines().size)
        val restored = ConsequenceTimeline()
        restored.restore(timeline.snapshot())
        assertEquals(timeline.flags(), restored.flags())
        assertEquals(3, restored.entries().size)
    }

    @Test
    fun `barks respect cooldown priority and rotation`() {
        val barks =
            BarkSystem(
                listOf(
                    BarkLine(BarkTrigger.SAW_PLAYER, "bark.saw.1", priority = 1, cooldownSeconds = 5f),
                    BarkLine(BarkTrigger.SAW_PLAYER, "bark.saw.2", priority = 1, cooldownSeconds = 5f),
                    BarkLine(BarkTrigger.GRENADE, "bark.grenade", priority = 10, cooldownSeconds = 3f),
                ),
            )
        val rng = DeterministicRng(3L)
        barks.queue(1, BarkTrigger.SAW_PLAYER)
        barks.queue(2, BarkTrigger.GRENADE)
        val first = barks.update(0f, rng)
        assertEquals(1, first.size)
        assertEquals("bark.grenade", first.first().textKey)
        // Global cooldown suppresses immediate follow-up.
        barks.queue(1, BarkTrigger.SAW_PLAYER)
        assertTrue(barks.update(0.5f, rng).isEmpty())
        val later = barks.update(2f, rng)
        assertEquals(1, later.size)
        assertTrue(later.first().textKey.startsWith("bark.saw"))
    }

    @Test
    fun `advanced inventory containers instances audit and search`() {
        val database =
            ItemDatabase(
                listOf(
                    ItemDef("potion", "Health Potion", maxStack = 10, weight = 0.2f, value = 25),
                    ItemDef("sword", "Iron Sword", maxStack = 1, weight = 3f, value = 120, rarity = ItemRarity.RARE),
                    ItemDef("gem", "Ruby", maxStack = 20, weight = 0.05f, value = 200, tags = setOf("treasure")),
                ),
            )
        val bag = AdvancedInventory(database, "bag", slotCapacity = 10)
        val pouch = AdvancedInventory(database, "pouch", slotCapacity = 5)
        pouch.addStack("gem", 7)
        assertTrue(bag.addContainer(pouch))
        assertTrue(!pouch.addContainer(bag), "cycle must be rejected")
        assertEquals(25, bag.addStack("potion", 25))
        assertEquals(25, bag.countOf("potion"))
        assertEquals(7, bag.countOf("gem"))
        val sword = bag.addInstance("sword", condition = 0.3f, identified = false)
        assertNotNull(sword)
        assertTrue(sword.displayName(database.get("sword")).contains("Unidentified"))
        assertEquals(1, bag.identifyAll())
        assertTrue(sword.displayName(database.get("sword")).contains("worn"))
        assertTrue(bag.search("treasure").any { it.contains("Ruby") })
        assertTrue(bag.totalWeight() > 3f)
        val broken = bag.damageAllInstances(0.5f)
        assertEquals(listOf(sword.instanceId), broken)
        bag.sortAndMerge()
        assertTrue(bag.stacks().filter { it.itemId == "potion" }.all { it.count <= 10 })
        assertTrue(bag.transactions().size >= 5, "audit log missing entries")
        assertTrue(abs(bag.totalValue()) > 0)
    }
}
