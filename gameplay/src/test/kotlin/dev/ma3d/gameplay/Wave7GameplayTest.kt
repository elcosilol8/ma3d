package dev.ma3d.gameplay

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Wave7GameplayTest {
    // --------------------------------------------------------------
    // Navmesh 3D
    // --------------------------------------------------------------

    private fun twoFloorMesh(): NavMesh3D {
        val triangles = mutableListOf<NavTriangle3D>()
        triangles += NavMesh3D.flatRectangle(-6f, -4f, 6f, 4f, height = 0f, layer = 0, subdivisions = 6)
        triangles +=
            NavMesh3D.flatRectangle(
                -6f,
                -4f,
                6f,
                4f,
                height = 3f,
                layer = 1,
                kind = NavSurfaceKind.BRIDGE,
                subdivisions = 6,
            )
        return NavMesh3D(triangles)
    }

    @Test
    fun `locate disambiguates stacked floors by height`() {
        val mesh = twoFloorMesh()
        val groundTriangle = mesh.locate(Vec3(0f, 0.1f, 0f))
        val bridgeTriangle = mesh.locate(Vec3(0f, 2.9f, 0f))
        assertEquals(0, mesh.triangles[groundTriangle].layer)
        assertEquals(1, mesh.triangles[bridgeTriangle].layer)
        assertEquals(3f, mesh.snapToSurface(Vec3(1f, 2.8f, 1f)).y, 0.001f)
        assertEquals(0f, mesh.snapToSurface(Vec3(1f, 0.2f, 1f)).y, 0.001f)
    }

    @Test
    fun `ladder link connects floors and follower traverses it`() {
        val mesh = twoFloorMesh()
        mesh.addLink(Vec3(-5f, 0f, 0f), Vec3(-5f, 3f, 0f), OffMeshLinkKind.LADDER)
        val path = mesh.findPath(Vec3(4f, 0f, 0f), Vec3(4f, 3f, 0f))
        assertTrue(path.found, "path across floors via ladder should exist")
        assertEquals(1, path.linksUsed.size)
        assertEquals(OffMeshLinkKind.LADDER, path.linksUsed[0].kind)
        assertTrue(path.maxHeight() >= 2.9f)
        assertTrue(path.segments.any { it is NavPathSegment.Link })
        val follower = NavPathFollower(path, speed = 4f)
        var sawLink = false
        repeat(600) {
            follower.update(1f / 60f)
            if (follower.state == NavPathFollower.State.TRAVERSING_LINK) sawLink = true
        }
        assertTrue(sawLink)
        assertEquals(NavPathFollower.State.FINISHED, follower.state)
        assertTrue(follower.position.distanceTo(Vec3(4f, 3f, 0f)) < 0.05f)
        // Agent that cannot climb gets no path.
        val noClimb = mesh.findPath(Vec3(4f, 0f, 0f), Vec3(4f, 3f, 0f), NavAgentProfile(canClimbLadders = false))
        assertFalse(noClimb.found)
    }

    @Test
    fun `staircase path climbs and slope profile filters steep ramps`() {
        val triangles = mutableListOf<NavTriangle3D>()
        triangles += NavMesh3D.flatRectangle(-4f, -2f, 0f, 2f, height = 0f, subdivisions = 4)
        triangles += NavMesh3D.staircase(Vec3(0f, 0f, 0f), Vec3(3f, 1.5f, 0f), width = 2f, steps = 6)
        triangles += NavMesh3D.flatRectangle(3f, -2f, 7f, 2f, height = 1.5f, layer = 1, subdivisions = 4)
        val mesh = NavMesh3D(triangles)
        val path = mesh.findPath(Vec3(-3f, 0f, 0f), Vec3(6f, 1.5f, 0f))
        assertTrue(path.found, "stair path should exist")
        assertTrue(path.maxHeight() >= 1.4f)
        assertTrue(path.waypoints.zipWithNext().all { (a, b) -> b.y >= a.y - 0.6f })

        // Steep ramp: height grid rising 3m over 2m cells.
        val steep =
            NavMesh3D.fromHeightGrid(
                heights = listOf(listOf(0f, 3f, 6f), listOf(0f, 3f, 6f)),
                cellSize = 2f,
            )
        val gentleProfile = NavAgentProfile(maxSlopeRadians = 0.4f)
        assertFalse(steep.isReachable(Vec3(0.2f, 0f, 1f), Vec3(3.8f, 6f, 1f), gentleProfile))
        val climber = NavAgentProfile(maxSlopeRadians = 1.2f, maxStepHeight = 4f)
        assertTrue(steep.isReachable(Vec3(0.2f, 0f, 1f), Vec3(3.8f, 6f, 1f), climber))
    }

    @Test
    fun `cost volumes block and reprice routes`() {
        val mesh =
            NavMesh3D(
                NavMesh3D.flatRectangle(-6f, -3f, 6f, 3f, height = 0f, subdivisions = 12),
            )
        val direct = mesh.findPath(Vec3(-5f, 0f, 0f), Vec3(5f, 0f, 0f))
        assertTrue(direct.found)
        mesh.addCostVolume(NavCostVolume(Vec3(0f, 0f, 0f), radius = 1.6f, costMultiplier = 50f))
        val detour = mesh.findPath(Vec3(-5f, 0f, 0f), Vec3(5f, 0f, 0f))
        assertTrue(detour.found)
        assertTrue(detour.length() > direct.length() + 0.2f, "detour ${detour.length()} vs direct ${direct.length()}")
        mesh.clearCostVolumes()
        mesh.addCostVolume(
            NavCostVolume(Vec3(0f, 0f, 0f), radius = 3.5f, costMultiplier = 1f, blocks = true),
        )
        val blocked = mesh.findPath(Vec3(-5f, 0f, 0f), Vec3(5f, 0f, 0f))
        assertFalse(blocked.found)
    }

    @Test
    fun `link traversal profiles have the right shape`() {
        val jump =
            NavLinkTraversal(
                OffMeshLink(0, Vec3(0f, 0f, 0f), Vec3(4f, 0f, 0f), OffMeshLinkKind.JUMP),
            )
        assertTrue(jump.positionAt(0.5f).y > 0.3f, "jump arc apex")
        assertEquals(0f, jump.positionAt(0f).y, 0.001f)
        assertEquals(0f, jump.positionAt(1f).y, 0.001f)
        val zipline =
            NavLinkTraversal(
                OffMeshLink(1, Vec3(0f, 5f, 0f), Vec3(10f, 3f, 0f), OffMeshLinkKind.ZIPLINE),
            )
        assertTrue(zipline.positionAt(0.5f).y < 4f, "zipline sags below chord")
        val drop =
            NavLinkTraversal(
                OffMeshLink(2, Vec3(0f, 4f, 0f), Vec3(1f, 0f, 0f), OffMeshLinkKind.DROP),
            )
        assertTrue(drop.positionAt(0.5f).y > 2f, "drop accelerates late")
        assertTrue(drop.duration() > 0.5f)
        val ladder =
            NavLinkTraversal(
                OffMeshLink(3, Vec3(0f, 0f, 0f), Vec3(0.4f, 3f, 0f), OffMeshLinkKind.LADDER),
            )
        assertTrue(abs(ladder.positionAt(0.5f).y - 1.5f) < 0.4f)
    }

    @Test
    fun `closest point and line of sight respect surface`() {
        val mesh =
            NavMesh3D.fromHeightGrid(
                heights =
                    listOf(
                        listOf(0f, 0f, 0f),
                        listOf(0f, 2f, 0f),
                        listOf(0f, 0f, 0f),
                    ),
                cellSize = 2f,
            )
        val (point, _) = mesh.closestPoint(Vec3(2f, 5f, 2f))
        assertTrue(point.y > 1f)
        assertFalse(mesh.hasLineOfSight(Vec3(0.2f, 0.3f, 2f), Vec3(3.8f, 0.3f, 2f)))
        assertTrue(mesh.hasLineOfSight(Vec3(0.2f, 4f, 2f), Vec3(3.8f, 4f, 2f)))
        assertTrue(mesh.walkableArea() > 10f)
    }

    // --------------------------------------------------------------
    // WFC backtracking
    // --------------------------------------------------------------

    @Test
    fun `backtracking wfc solves terrain with border and validates`() {
        val tiles = WaveFunctionCollapse.terrainTiles()
        val solver = BacktrackingWfc(tiles)
        val constraints = WfcConstraints(borderSocket = 0)
        val result = solver.solve(10, 8, DeterministicRng(42), constraints)
        assertEquals(WfcSolveStatus.SOLVED, result.status, "stats=${result.stats}")
        assertTrue(result.validate(tiles, constraints))
        val again = solver.solve(10, 8, DeterministicRng(42), constraints)
        assertEquals(result.stateHash(), again.stateHash())
    }

    @Test
    fun `backtracking wfc proves unsatisfiable instead of guessing`() {
        // Two tiles that can never sit next to themselves or each other
        // on a 2x1 strip with a border demanding socket 9.
        val tiles =
            listOf(
                WfcTile(0, "a", 1, 1, 1, 1),
                WfcTile(1, "b", 2, 2, 2, 2),
            )
        val solver = BacktrackingWfc(tiles)
        val impossible = solver.solve(2, 1, DeterministicRng(1), WfcConstraints(borderSocket = 9))
        assertEquals(WfcSolveStatus.UNSATISFIABLE, impossible.status)
        // Exact count that cannot fit.
        val badCount =
            solver.solve(
                2,
                2,
                DeterministicRng(1),
                WfcConstraints(exactCounts = mapOf(0 to 5)),
            )
        assertEquals(WfcSolveStatus.UNSATISFIABLE, badCount.status)
    }

    @Test
    fun `backtracking wfc honours exact counts pins and mirror`() {
        val tiles =
            listOf(
                WfcTile(0, "floor", 0, 0, 0, 0, weight = 3f),
                WfcTile(1, "treasure", 0, 0, 0, 0, weight = 0.4f),
                WfcTile(2, "pillar", 0, 0, 0, 0, weight = 1f),
            )
        val solver = BacktrackingWfc(tiles)
        val constraints =
            WfcConstraints(
                fixedCells = mapOf((0 to 0) to 2),
                exactCounts = mapOf(1 to 2),
                minCounts = mapOf(2 to 3),
                mirrorX = true,
            )
        val result = solver.solve(6, 5, DeterministicRng(7), constraints)
        assertEquals(WfcSolveStatus.SOLVED, result.status, "stats=${result.stats}")
        assertTrue(result.validate(tiles, constraints))
        assertEquals(2, result.countOf(1))
        assertEquals(2, result.tileAt(0, 0))
        assertEquals(result.tileAt(0, 0), result.tileAt(5, 0))
    }

    @Test
    fun `backtracking wfc budget exhaustion is reported honestly`() {
        val tiles = WaveFunctionCollapse.terrainTiles()
        val solver = BacktrackingWfc(tiles, WfcSolverConfig(nodeBudget = 1))
        val result = solver.solve(12, 12, DeterministicRng(3))
        assertEquals(WfcSolveStatus.BUDGET_EXHAUSTED, result.status)
        assertFalse(result.solved)
    }

    @Test
    fun `backtracking wfc recovers where greedy collapse fails`() {
        // Checkerboard-forcing sockets: tiles must alternate. Greedy WFC
        // often contradicts; complete search must solve every seed.
        val tiles =
            listOf(
                WfcTile(0, "black", 1, 1, 1, 1),
                WfcTile(1, "white", 0, 0, 0, 0),
            )
        // Sockets: black exposes 1, white exposes 0; adjacency needs
        // equal touching sockets, so use complementary pair instead:
        val alternating =
            listOf(
                WfcTile(0, "even", northSocket = 1, eastSocket = 1, southSocket = 0, westSocket = 0),
                WfcTile(1, "odd", northSocket = 0, eastSocket = 0, southSocket = 1, westSocket = 1),
            )
        assertEquals(2, tiles.size)
        val solver = BacktrackingWfc(alternating)
        for (seed in 1L..8L) {
            val result = solver.solve(7, 6, DeterministicRng(seed))
            assertEquals(WfcSolveStatus.SOLVED, result.status, "seed $seed stats=${result.stats}")
            assertTrue(result.validate(alternating))
        }
    }

    // --------------------------------------------------------------
    // AI director / brain / squad
    // --------------------------------------------------------------

    private fun combatBrain(): AiBrain {
        val goap =
            GoapPlanner(
                listOf(
                    GoapAction("reload", mapOf("hasAmmo" to false), mapOf("hasAmmo" to true), cost = 1f),
                    GoapAction(
                        "shoot",
                        mapOf("hasAmmo" to true, "enemyVisible" to true),
                        mapOf("enemyDown" to true),
                        cost = 1f,
                    ),
                    GoapAction("takeCover", emptyMap(), mapOf("inCover" to true), cost = 1f),
                    GoapAction("heal", mapOf("inCover" to true), mapOf("healthy" to true), cost = 2f),
                ),
            )
        val domain = HtnDomain()
        domain.addMethod(
            "patrolArea",
            HtnMethod(
                name = "walkRoute",
                subtasks =
                    listOf(
                        HtnPrimitiveTask("moveToWaypoint"),
                        HtnPrimitiveTask("lookAround"),
                        HtnPrimitiveTask("moveToWaypoint"),
                    ),
            ),
        )
        val goals =
            listOf(
                BrainGoal(
                    name = "killEnemy",
                    utility =
                        UtilityAction(
                            "killEnemy",
                            listOf(Consideration("threat", "threat")),
                        ),
                    planner = PlannerKind.GOAP,
                    goapGoal = GoapGoal("killEnemy", mapOf("enemyDown" to true)),
                ),
                BrainGoal(
                    name = "recover",
                    utility =
                        UtilityAction(
                            "recover",
                            listOf(Consideration("hurt", "hurt")),
                        ),
                    planner = PlannerKind.GOAP,
                    goapGoal = GoapGoal("recover", mapOf("healthy" to true)),
                ),
                BrainGoal(
                    name = "patrol",
                    utility =
                        UtilityAction(
                            "patrol",
                            listOf(Consideration("calm", "calm")),
                            bias = 0.05f,
                        ),
                    planner = PlannerKind.HTN,
                    htnTaskName = "patrolArea",
                ),
            )
        return AiBrain(goals, goapPlanner = goap, htnPlanner = HtnPlanner(domain))
    }

    @Test
    fun `brain arbitrates by utility and executes goap plan`() {
        val brain = combatBrain()
        val facts = mapOf("hasAmmo" to false, "enemyVisible" to true)
        val decision =
            brain.tick(
                dt = 0.016f,
                context = mapOf("threat" to 0.95f, "hurt" to 0.1f, "calm" to 0.0f),
                facts = facts,
            )
        assertEquals("killEnemy", decision.goalName)
        assertEquals(PlannerKind.GOAP, decision.planner)
        assertEquals(listOf("reload", "shoot"), decision.planActions)
        assertEquals("reload", decision.currentAction)
        val afterReload = brain.notifyActionCompleted(mapOf("hasAmmo" to true, "enemyVisible" to true))
        assertEquals("shoot", afterReload.currentAction)
        val done = brain.notifyActionCompleted(mapOf("enemyDown" to true))
        assertEquals(BrainStatus.GOAL_SATISFIED, done.status)
    }

    @Test
    fun `brain uses htn for patrol and replans when world diverges`() {
        val brain = combatBrain()
        val patrol =
            brain.tick(
                dt = 0.016f,
                context = mapOf("threat" to 0f, "hurt" to 0f, "calm" to 0.9f),
                facts = emptyMap(),
            )
        assertEquals("patrol", patrol.goalName)
        assertEquals(PlannerKind.HTN, patrol.planner)
        assertEquals("moveToWaypoint", patrol.currentAction)
        assertEquals(3, patrol.planActions.size)

        val fighter = combatBrain()
        fighter.tick(
            dt = 0.016f,
            context = mapOf("threat" to 0.9f, "hurt" to 0f, "calm" to 0f),
            facts = mapOf("hasAmmo" to true, "enemyVisible" to true),
        )
        assertEquals("shoot", fighter.currentAction())
        // Enemy vanished and ammo spent: plan invalid, replan to reload+shoot
        // is impossible without visibility, so brain reports no plan.
        val invalidated =
            fighter.notifyPlanInvalidated(mapOf("hasAmmo" to false, "enemyVisible" to false))
        assertTrue(
            invalidated.status == BrainStatus.NO_PLAN ||
                invalidated.currentAction == "reload",
            "unexpected $invalidated",
        )
        assertTrue(fighter.totalReplans >= 1)
    }

    @Test
    fun `squad assigns roles shares perception and forms up`() {
        val squad = SquadCoordinator(memorySeconds = 5f)
        val members =
            listOf(
                SquadMember(1, Vec3(0f, 0f, 0f), 1f, 0.9f, mapOf(CoordinatedRole.ASSAULT to 1f)),
                SquadMember(2, Vec3(1f, 0f, 0f), 0.9f, 0.8f, mapOf(CoordinatedRole.FLANKER to 1f)),
                SquadMember(3, Vec3(2f, 0f, 0f), 0.8f, 1f, mapOf(CoordinatedRole.SUPPORT to 1f)),
                SquadMember(4, Vec3(3f, 0f, 0f), 1f, 0.5f, mapOf(CoordinatedRole.MEDIC to 1f)),
            )
        val roles = squad.assignRoles(members)
        assertEquals(CoordinatedRole.ASSAULT, roles[1])
        assertEquals(CoordinatedRole.MEDIC, roles[4])
        assertEquals(4, roles.values.distinct().size)
        squad.reportSighting("enemy", Vec3(10f, 0f, 0f), confidence = 1f, sourceAgentId = 1)
        val fresh = assertNotNull(squad.query("enemy"))
        assertEquals(1f, fresh.confidence, 0.001f)
        repeat(150) { squad.tick(1f / 60f) }
        val aged = assertNotNull(squad.query("enemy"))
        assertTrue(aged.confidence < 0.6f)
        repeat(200) { squad.tick(1f / 60f) }
        assertEquals(null, squad.query("enemy"))
        val slots = squad.formationSlots(Vec3.ZERO, Vec3.FORWARD, count = 4)
        assertEquals(4, slots.size)
        assertEquals(Vec3.ZERO, slots[0])
        assertTrue(slots[1].z > 0f, "wedge trails behind facing")
        assertEquals(1, squad.nearestMember(members, Vec3(0.2f, 0f, 0f))?.agentId)
    }

    @Test
    fun `encounter director cycles build peak relax with budget`() {
        val director =
            PacingDirector(
                PacingDirectorConfig(relaxSeconds = 2f, smoothingSeconds = 0.5f, budgetPerSecond = 10f),
            )
        var decision = director.tick(0.1f, rawIntensity = 0f)
        assertEquals(PacingPhase.BUILD_UP, decision.phase)
        assertTrue(decision.maySpawn)
        assertTrue(director.trySpend(5f))
        repeat(40) { decision = director.tick(0.1f, rawIntensity = 1f) }
        assertEquals(PacingPhase.PEAK, decision.phase)
        assertFalse(decision.maySpawn)
        repeat(60) { decision = director.tick(0.1f, rawIntensity = 0f) }
        assertTrue(
            decision.phase == PacingPhase.RELAX || decision.phase == PacingPhase.BUILD_UP,
            "phase ${decision.phase}",
        )
        repeat(60) { decision = director.tick(0.1f, rawIntensity = 0f) }
        assertEquals(PacingPhase.BUILD_UP, decision.phase)
        val sample = PacingDirector.intensitySample(60f, 12, 0f)
        assertEquals(1f, sample, 0.001f)
        assertEquals(0f, PacingDirector.intensitySample(0f, 0, 1f), 0.001f)
    }

    @Test
    fun `ai systems are deterministic`() {
        fun runBrain(): Long {
            val brain = combatBrain()
            repeat(60) { step ->
                brain.tick(
                    dt = 1f / 60f,
                    context =
                        mapOf(
                            "threat" to if (step < 30) 0.9f else 0.1f,
                            "hurt" to 0.2f,
                            "calm" to if (step < 30) 0f else 0.8f,
                        ),
                    facts = mapOf("hasAmmo" to true, "enemyVisible" to true),
                )
            }
            return brain.stateHash()
        }
        assertEquals(runBrain(), runBrain())
    }
}
