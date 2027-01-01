package dev.ma3d.gameplay

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave6GameplayTest {
    @Test
    fun `funnel path cuts corners and is shorter than centroid path`() {
        val pathfinder = FunnelPathfinder.flatRectangle(16f, 16f, cellsX = 8, cellsZ = 8)
        val start = Vec3(1f, 0f, 1f)
        val goal = Vec3(15f, 0f, 15f)
        val path = pathfinder.findPath(start, goal)
        assertTrue(path.found)
        assertEquals(start, path.waypoints.first())
        assertEquals(goal, path.waypoints.last())
        // Straight diagonal is ~19.8; funnel should be near-straight.
        assertTrue(path.length() < 21f, "funnel length ${path.length()}")
        assertTrue(path.waypoints.size <= 6, "waypoints ${path.waypoints}")
        val (point, direction) = path.pointAt(path.length() / 2f)
        assertTrue(point.distanceTo(Vec3(8f, 0f, 8f)) < 2f)
        assertTrue(direction.length() > 0.9f)
        assertTrue(pathfinder.isReachable(start, goal))
        assertTrue(pathfinder.walkableArea() > 200f)
        assertTrue(pathfinder.hasLineOfSight(start, goal, samples = 64))
    }

    @Test
    fun `funnel respects blocked triangles area costs and links`() {
        val pathfinder = FunnelPathfinder.flatRectangle(16f, 16f, cellsX = 8, cellsZ = 8)
        val start = Vec3(1f, 0f, 8f)
        val goal = Vec3(15f, 0f, 8f)
        val direct = pathfinder.findPath(start, goal)
        assertTrue(direct.found)
        // Block a wall of triangles across the middle, leaving a gap at z<4.
        var blocked = 0
        for (index in pathfinder.mesh.triangles.indices) {
            val centroid = pathfinder.mesh.triangles[index].centroid()
            if (centroid.x in 7f..9f && centroid.z > 4f) {
                pathfinder.setBlocked(index, true)
                blocked++
            }
        }
        assertTrue(blocked > 0)
        assertEquals(blocked, pathfinder.blockedCount())
        val detour = pathfinder.findPath(start, goal)
        assertTrue(detour.found)
        assertTrue(detour.length() > direct.length())
        assertTrue(detour.waypoints.any { it.z < 5f }, "detour should use the gap: ${detour.waypoints}")
        // Off-mesh link across the wall restores a short path.
        val link =
            pathfinder.addLink(Vec3(6f, 0f, 8f), Vec3(10f, 0f, 8f), OffMeshLinkKind.JUMP)
        val withLink = pathfinder.findPath(start, goal)
        assertTrue(withLink.found)
        assertTrue(withLink.linksUsed.any { it.id == link.id }, "links ${withLink.linksUsed}")
        assertTrue(pathfinder.setLinkEnabled(link.id, false))
        val withoutLink = pathfinder.findPath(start, goal)
        assertTrue(withoutLink.linksUsed.isEmpty())
        // Area cost makes the corridor avoid expensive triangles when possible.
        pathfinder.setAreaCost(0, 5f)
        assertEquals(5f, pathfinder.areaCost(0))
        val snapped = pathfinder.closestPointOnMesh(Vec3(8f, 5f, 8f))
        assertEquals(0f, snapped.y, 0.01f)
        val random = pathfinder.randomPointAround(Vec3(8f, 0f, 8f), 3f, DeterministicRng(7L))
        assertNotNull(random)
    }

    @Test
    fun `height grid navmesh skips cliffs`() {
        val pathfinder =
            FunnelPathfinder.fromHeightGrid(16, 16, 1f) { x, _ ->
                if (x > 12f) 10f else 0f
            }
        assertTrue(pathfinder.findPath(Vec3(1f, 0f, 8f), Vec3(10f, 0f, 8f)).found)
        assertTrue(pathfinder.walkableArea() < 16f * 16f)
    }

    @Test
    fun `wfc produces valid deterministic tiling`() {
        val tiles =
            listOf(
                WfcTile(0, "floor", 0, 0, 0, 0, weight = 3f),
                WfcTile(1, "wall_north", 1, 0, 0, 0),
                WfcTile(2, "wall_south", 0, 0, 1, 0),
            )
        val wfc = WaveFunctionCollapse(tiles)
        val first = wfc.generate(12, 12, DeterministicRng(99L))
        val second = wfc.generate(12, 12, DeterministicRng(99L))
        assertFalse(first.contradiction)
        assertTrue(first.validate(tiles))
        assertTrue(first.cells.contentEquals(second.cells))
        // Fixed cell honoured.
        val fixed = wfc.generate(8, 8, DeterministicRng(1L), mapOf((0 to 0) to 0))
        assertFalse(fixed.contradiction)
        assertEquals(0, fixed.tileAt(0, 0))
        // Impossible rules report contradiction instead of hanging.
        val impossible =
            WaveFunctionCollapse(
                listOf(
                    WfcTile(0, "a", 1, 1, 1, 1),
                    WfcTile(1, "b", 2, 2, 2, 2),
                ),
            )
        val result =
            impossible.generate(4, 4, DeterministicRng(3L), mapOf((0 to 0) to 0, (1 to 0) to 1))
        assertTrue(result.contradiction)
        val terrain = WaveFunctionCollapse(WaveFunctionCollapse.terrainTiles())
        var successes = 0
        for (seed in 1L..10L) {
            val generated = terrain.generate(10, 10, DeterministicRng(seed))
            if (!generated.contradiction) {
                successes++
                assertTrue(generated.validate(WaveFunctionCollapse.terrainTiles()))
            }
        }
        assertTrue(successes >= 5, "terrain WFC successes $successes/10")
    }

    @Test
    fun `bsp dungeon is connected and deterministic`() {
        val generator = BspDungeonGenerator(minRoomSize = 4, maxDepth = 4)
        val first = generator.generate(48, 36, DeterministicRng(1234L))
        val second = generator.generate(48, 36, DeterministicRng(1234L))
        assertTrue(first.tiles.contentEquals(second.tiles))
        assertTrue(first.rooms.size >= 4, "rooms ${first.rooms.size}")
        assertTrue(first.isReachable(first.entrance, first.exit))
        for (room in first.rooms) {
            assertTrue(first.isReachable(first.entrance, room.centerX to room.centerY))
        }
        assertTrue(first.walkableCount() > 200)
        assertTrue(first.render().contains('E'))
        assertTrue(first.render().contains('X'))
        val other = generator.generate(48, 36, DeterministicRng(777L))
        assertFalse(first.tiles.contentEquals(other.tiles))
    }

    @Test
    fun `cellular cave is one connected cavern`() {
        val cave = CellularCaves.generate(40, 30, DeterministicRng(55L))
        assertTrue(cave.walkableCount() > 100)
        assertTrue(cave.isReachable(cave.entrance, cave.exit))
        // Every open cell reachable from entrance (largest cavern kept).
        var unreachable = 0
        for (y in 0 until cave.height) {
            for (x in 0 until cave.width) {
                if (cave.isWalkable(x, y) && !cave.isReachable(cave.entrance, x to y)) unreachable++
            }
        }
        assertEquals(0, unreachable)
    }

    @Test
    fun `hydraulic erosion carves channels deterministically`() {
        fun buildHeights(): FloatArray = ProceduralMath.fbmHeightGrid(48, 48, DeterministicRng(9L), octaves = 4, amplitude = 12f)
        val first = buildHeights()
        val second = buildHeights()
        assertTrue(first.contentEquals(second))
        val slopeBefore = ProceduralMath.meanSlope(first, 48, 48)
        val config = ErosionConfig(droplets = 6000, maxLifetime = 30)
        HydraulicErosion.erode(first, 48, 48, DeterministicRng(21L), config)
        HydraulicErosion.erode(second, 48, 48, DeterministicRng(21L), config)
        assertTrue(first.contentEquals(second))
        assertTrue(first.all { it.isFinite() })
        val slopeAfter = ProceduralMath.meanSlope(first, 48, 48)
        assertTrue(abs(slopeAfter - slopeBefore) > 0.001f, "erosion should change terrain")
        val range = ProceduralMath.normalizeHeights(first)
        assertTrue(range.second > range.first)
        assertTrue(first.all { it in 0f..1f })
    }

    @Test
    fun `l-system grows deterministic plants and koch curve`() {
        val plant = LSystem.fractalPlant()
        val segments = plant.grow(4, DeterministicRng(1L))
        assertTrue(segments.size > 50, "segments ${segments.size}")
        val again = plant.grow(4, DeterministicRng(1L))
        assertEquals(segments.size, again.size)
        assertEquals(segments.first().start, again.first().start)
        assertTrue(segments.maxOf { it.end.y } > 0.5f)
        val tree = LSystem.stochasticTree()
        val treeA = tree.grow(4, DeterministicRng(8L))
        val treeB = tree.grow(4, DeterministicRng(8L))
        assertEquals(treeA.size, treeB.size)
        val koch = LSystem.kochCurve()
        val expanded = koch.expand(2, DeterministicRng(0L))
        assertEquals(16, expanded.count { it == 'F' })
        val kochSegments = koch.interpret(expanded, initialAngleRadians = 0f)
        assertEquals(16, kochSegments.size)
    }

    @Test
    fun `htn guard plans engage reload cover and patrol`() {
        val planner = HtnPlanner(HtnDomains.guardDomain())
        assertTrue(HtnDomains.guardDomain().validate().isEmpty())
        val combat =
            HtnWorldState.of(
                "enemy_visible" to HtnValue.Bool(true),
                "health" to HtnValue.Num(80f),
                "ammo" to HtnValue.Num(6f),
            )
        val engage = planner.plan(HtnCompoundTask("be_guard"), combat)
        assertNotNull(engage)
        assertEquals(listOf("aim", "shoot"), engage.actionNames())
        assertFalse(engage.expectedFinalState.bool("enemy_visible"))
        assertEquals(5f, engage.expectedFinalState.num("ammo"))
        val dry =
            HtnWorldState.of(
                "enemy_visible" to HtnValue.Bool(true),
                "health" to HtnValue.Num(80f),
                "ammo" to HtnValue.Num(0f),
            )
        val reload = planner.plan(HtnCompoundTask("be_guard"), dry)
        assertNotNull(reload)
        assertEquals(listOf("reload", "aim", "shoot"), reload.actionNames())
        val hurt =
            HtnWorldState.of(
                "enemy_visible" to HtnValue.Bool(true),
                "health" to HtnValue.Num(20f),
                "ammo" to HtnValue.Num(6f),
            )
        val cover = planner.plan(HtnCompoundTask("be_guard"), hurt)
        assertNotNull(cover)
        assertEquals(listOf("move_to_cover", "heal"), cover.actionNames())
        assertEquals(70f, cover.expectedFinalState.num("health"))
        val calm =
            HtnWorldState.of(
                "enemy_visible" to HtnValue.Bool(false),
                "health" to HtnValue.Num(80f),
                "ammo" to HtnValue.Num(6f),
            )
        val patrol = planner.plan(HtnCompoundTask("be_guard"), calm)
        assertNotNull(patrol)
        assertEquals(listOf("patrol_route", "look_around"), patrol.actionNames())
        assertTrue(patrol.trace.isNotEmpty())
        // Executor invalidates when the world changes under the plan.
        val executor = HtnPlanExecutor(engage)
        assertNotNull(executor.nextAction(combat))
        executor.completeCurrent(success = true)
        val changed = combat.with("ammo", HtnValue.Num(0f))
        assertNull(executor.nextAction(changed))
        assertEquals(HtnExecutionStatus.INVALIDATED, executor.status)
        executor.restart(patrol)
        assertEquals(0f, executor.progress())
        executor.completeCurrent(success = true)
        executor.completeCurrent(success = true)
        assertEquals(HtnExecutionStatus.SUCCEEDED, executor.status)
        // Impossible task returns null, budget returns partial.
        assertNull(planner.plan(HtnCompoundTask("nonexistent"), combat))
        val tinyBudget = HtnPlanner(HtnDomains.guardDomain(), HtnPlannerConfig(nodeBudget = 2))
        val partial = tinyBudget.plan(HtnCompoundTask("be_guard"), dry)
        assertTrue(partial == null || partial.partial || partial.actions.isNotEmpty())
    }

    @Test
    fun `combat resolver hit table shields lifesteal and execute`() {
        val resolver = CombatResolver()
        val attacker = CombatEntity(1, maxHealth = 100f)
        attacker.lifestealFraction = 0.2f
        val defender =
            CombatEntity(
                2,
                maxHealth = 100f,
                ratings =
                    CombatRatings(
                        missChance = 0f,
                        dodgeChance = 0f,
                        parryChance = 0f,
                        blockChance = 0f,
                        criticalChance = 0f,
                    ),
            )
        defender.addShield(AbsorbShield("barrier", 30f))
        val rng = DeterministicRng(4L)
        val first = resolver.resolve(attacker, defender, AttackRequest(50f), rng, tick = 1L)
        assertEquals(HitOutcome.NORMAL, first.outcome)
        assertEquals(30f, first.absorbedDamage, 0.01f)
        assertEquals(20f, first.healthDamage, 0.01f)
        assertEquals(80f, defender.health, 0.01f)
        assertEquals(0f, defender.totalShield(), 0.01f)
        // Execute bonus below 25 percent.
        val weak = CombatEntity(3, maxHealth = 100f, health = 20f, ratings = defender.ratings)
        val execute =
            resolver.resolve(
                attacker,
                weak,
                AttackRequest(10f, executeBonusFraction = 1f),
                rng,
                tick = 2L,
            )
        assertEquals(20f, execute.healthDamage, 0.01f)
        assertTrue(execute.killed)
        // Hit table distribution over many rolls.
        val ratings =
            CombatRatings(
                missChance = 0.1f,
                dodgeChance = 0.1f,
                parryChance = 0f,
                blockChance = 0.1f,
                criticalChance = 0.2f,
            )
        val counts = mutableMapOf<HitOutcome, Int>()
        val rollRng = DeterministicRng(123L)
        repeat(10_000) {
            val outcome = resolver.rollHitTable(ratings, rollRng)
            counts[outcome] = (counts[outcome] ?: 0) + 1
        }
        assertTrue(abs((counts[HitOutcome.MISS] ?: 0) - 1000) < 200)
        assertTrue(abs((counts[HitOutcome.CRITICAL] ?: 0) - 2000) < 300)
        assertTrue(ratings.expectedMultiplier() in 0.8f..1.1f)
        assertTrue(resolver.damageDealtBy(1) > 0f)
        assertTrue(resolver.dps(1, 0L, 120L, 60f) > 0f)

        // Deterministic fight replay.
        fun fight(): Float {
            val a = CombatEntity(1, 200f)
            val d = CombatEntity(2, 200f)
            val r = DeterministicRng(999L)
            val res = CombatResolver()
            repeat(20) { res.resolve(a, d, AttackRequest(15f), r) }
            return d.health
        }
        assertEquals(fight(), fight())
    }

    @Test
    fun `threat table hysteresis taunt decay and diminishing returns`() {
        val threat = ThreatTable(switchMarginFraction = 0.1f, decayPerSecond = 0.1f)
        threat.addThreat(1, 100f)
        assertEquals(1, threat.currentTarget)
        threat.addThreat(2, 105f)
        assertEquals(1, threat.currentTarget, "hysteresis keeps current target")
        threat.addThreat(2, 20f)
        assertEquals(2, threat.currentTarget)
        threat.taunt(3)
        assertEquals(3, threat.currentTarget)
        threat.remove(3)
        assertEquals(2, threat.currentTarget)
        threat.addHealingThreat(4, 40f)
        assertEquals(20f, threat.threatOf(4), 0.01f)
        assertEquals(2, threat.ranking().first().first)
        val before = threat.threatOf(2)
        threat.update(1f)
        assertTrue(threat.threatOf(2) < before)
        threat.scaleThreat(2, 0f)
        assertEquals(0f, threat.threatOf(2))

        val dr = DiminishingReturns(resetWindowSeconds = 15f)
        assertEquals(4f, dr.apply(CrowdControlKind.STUN, 4f, nowSeconds = 0f), 0.01f)
        assertEquals(2f, dr.apply(CrowdControlKind.STUN, 4f, nowSeconds = 5f), 0.01f)
        assertEquals(1f, dr.apply(CrowdControlKind.STUN, 4f, nowSeconds = 10f), 0.01f)
        assertEquals(0f, dr.apply(CrowdControlKind.STUN, 4f, nowSeconds = 12f), 0.01f)
        assertTrue(dr.isImmune(CrowdControlKind.STUN, nowSeconds = 12f))
        assertFalse(dr.isImmune(CrowdControlKind.ROOT, nowSeconds = 12f))
        assertEquals(4f, dr.apply(CrowdControlKind.STUN, 4f, nowSeconds = 40f), 0.01f)
        assertTrue(dr.resetIn(CrowdControlKind.STUN, nowSeconds = 40f) > 0f)
    }
}
