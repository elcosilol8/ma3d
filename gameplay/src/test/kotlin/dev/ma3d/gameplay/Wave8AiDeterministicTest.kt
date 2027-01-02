package dev.ma3d.gameplay

import dev.ma3d.math.DetRng
import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedVec2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Wave8AiDeterministicTest {
    @Test fun `perception sees in cone hears noise and remembers`() {
        val perception = DetPerception()
        val seen =
            perception.observe(
                FixedVec2.ZERO,
                Fixed32.ZERO,
                targetId = 7,
                targetPosition = FixedVec2.of(5.0, 0.0),
                targetNoise = Fixed32.ZERO,
                hasLineOfSight = true,
                tick = 0L,
            )
        assertNotNull(seen)
        assertTrue(seen.visibleNow)
        assertTrue(perception.isAwareOf(7))
        // Behind the observer: not seen, but loud noise is heard.
        val heard =
            perception.observe(
                FixedVec2.ZERO,
                Fixed32.ZERO,
                targetId = 8,
                targetPosition = FixedVec2.of(-3.0, 0.0),
                targetNoise = Fixed32.ONE,
                hasLineOfSight = false,
                tick = 0L,
            )
        assertNotNull(heard)
        assertTrue(!heard.visibleNow)
        // Memory decays and eventually forgets.
        perception.observe(
            FixedVec2.ZERO,
            Fixed32.ZERO,
            7,
            FixedVec2.of(50.0, 0.0),
            Fixed32.ZERO,
            hasLineOfSight = false,
            tick = 10L,
        )
        repeat(400) { perception.tick(10L + it) }
        assertEquals(null, perception.memoryOf(7))
    }

    @Test fun `utility brain picks best with hysteresis and veto`() {
        val curve = listOf(Fixed32.ZERO to Fixed32.ZERO, Fixed32.ONE to Fixed32.ONE)
        val attack = DetUtilityAction("attack", listOf(UtilityConsideration("enemyVisible", curve)))
        val flee =
            DetUtilityAction(
                "flee",
                listOf(
                    UtilityConsideration("danger", curve),
                    UtilityConsideration("escapeRoute", curve),
                ),
            )
        val brain = UtilityBrain(listOf(attack, flee))
        val inputs =
            mapOf(
                "enemyVisible" to Fixed32.ofDouble(0.9),
                "danger" to Fixed32.ofDouble(0.9),
                "escapeRoute" to Fixed32.ZERO,
            )
        assertEquals("attack", brain.decide(inputs, 0L)!!.name)
        assertEquals(Fixed32.ZERO, flee.score(inputs))
        val fleeInputs = inputs + ("escapeRoute" to Fixed32.ONE) + ("enemyVisible" to Fixed32.ofDouble(0.1))
        assertEquals("flee", brain.decide(fleeInputs, 1L)!!.name)
    }

    @Test fun `flow field routes around walls`() {
        val field = DetFlowField(10, 10)
        for (y in 0 until 9) field.setCost(5, y, 0)
        field.build(listOf(9 to 5))
        assertTrue(field.integrationAt(0, 5) < DetFlowField.UNREACHABLE)
        assertEquals(FixedVec2.ZERO, field.directionAt(9, 5))
        // Walk the field from the left edge; must reach the goal.
        var x = 0
        var y = 5
        var steps = 0
        while (!(x == 9 && y == 5) && steps < 100) {
            val direction = field.directionAt(x, y)
            assertTrue(direction.lengthSquared().raw > 0, "stuck at $x,$y")
            x +=
                direction.x.toDouble().let {
                    if (it > 0.3) {
                        1
                    } else if (it < -0.3) {
                        -1
                    } else {
                        0
                    }
                }
            y +=
                direction.y.toDouble().let {
                    if (it > 0.3) {
                        1
                    } else if (it < -0.3) {
                        -1
                    } else {
                        0
                    }
                }
            steps++
        }
        assertEquals(9 to 5, x to y)
        assertTrue(field.reachableCells() > 50)
        assertEquals(field.hash64(), field.hash64())
    }

    @Test fun `formations assign unique slots`() {
        for (shape in FormationAssigner.Shape.entries) {
            val slots = FormationAssigner.slots(shape, 12, Fixed32.ofInt(2), Fixed32.ZERO)
            assertEquals(12, slots.size)
            val agents = List(12) { FixedVec2.of(it.toDouble(), 0.0) }
            val assignment = FormationAssigner.assign(agents, slots)
            assertEquals(12, assignment.toSet().size)
        }
    }

    @Test fun `squad shares targets and tracks morale`() {
        val squad = DetSquadCoordinator(1, listOf(3, 1, 2))
        assertEquals(DetSquadCoordinator.Role.LEADER, squad.roleOf(1))
        squad.shareTarget(DetPerceptionMemory(9, FixedVec2.of(1.0, 1.0), 10L, Fixed32.HALF, true))
        squad.shareTarget(DetPerceptionMemory(8, FixedVec2.of(2.0, 2.0), 10L, Fixed32.ONE, true))
        assertEquals(8, squad.focusTarget()!!.entityId)
        squad.applyMoraleEvent(Fixed32.ofDouble(-0.9))
        assertTrue(squad.shouldRetreat())
        assertEquals(Fixed32.ofRatio(2, 3), squad.aliveFraction(setOf(1, 2)))
    }

    @Test fun `steering behaviours are bounded and deterministic`() {
        fun run(): FixedVec2 {
            val steering = DetSteering(Fixed32.ofInt(5), Fixed32.ofInt(10), DetRng(5L))
            var position = FixedVec2.ZERO
            var velocity = FixedVec2.ZERO
            val dt = Fixed32.ofRatio(1, 60)
            repeat(300) {
                val force =
                    steering.blend(
                        listOf(
                            steering.arrive(position, velocity, FixedVec2.of(10.0, 0.0), Fixed32.ofInt(3)) to Fixed32.ONE,
                            steering.wander(velocity) to Fixed32.ofDouble(0.1),
                            steering.separation(position, listOf(FixedVec2.of(1.0, 0.0)), Fixed32.ofInt(2)) to Fixed32.HALF,
                        ),
                    )
                assertTrue(force.length() <= Fixed32.ofInt(10) + Fixed32.ofDouble(0.01))
                velocity += force * dt
                position += velocity * dt
            }
            return position
        }
        assertEquals(run(), run())
        assertTrue(run().x.toDouble() > 5.0)
    }
}
