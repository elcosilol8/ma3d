package dev.ma3d.physics

import dev.ma3d.ecs.World
import dev.ma3d.math.MathKit
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RaycastTriggerTest {
    private fun assertVec(
        expected: Vec3,
        actual: Vec3,
        eps: Float = 1e-5f,
    ) {
        assertTrue(MathKit.approxEquals(expected, actual, eps), "expected $expected got $actual")
    }

    @Test fun `ray sphere hit miss max distance and inside origin`() {
        val sphere = Sphere(Vec3(0f, 0f, -5f), 1f)
        val ray = Ray(Vec3.ZERO, Vec3(0f, 0f, -2f)) // direction is normalized
        assertVec(Vec3(0f, 0f, -1f), ray.direction)
        val hit = assertNotNull(Raycasts.raySphere(ray, sphere, 100f))
        assertEquals(4f, hit.distance, 1e-5f)
        assertVec(Vec3(0f, 0f, -4f), hit.point)
        assertVec(Vec3(0f, 0f, 1f), hit.normal)
        assertNull(Raycasts.raySphere(ray, sphere, 3f))
        assertNull(Raycasts.raySphere(Ray(Vec3.ZERO, Vec3.UNIT_X), sphere, 100f))
        assertNull(Raycasts.raySphere(Ray(Vec3.ZERO, Vec3(0f, 0f, 1f)), sphere, 100f))

        val inside =
            assertNotNull(
                Raycasts.raySphere(Ray(Vec3(0f, 0f, -5f), Vec3.UNIT_X), sphere, 100f),
            )
        assertEquals(0f, inside.distance, 0f)
        assertVec(Vec3(-1f, 0f, 0f), inside.normal)
    }

    @Test fun `ray aabb slab hits normals and parallel miss`() {
        val box = Aabb(Vec3(2f, -1f, -1f), Vec3(4f, 1f, 1f))
        val hit = assertNotNull(Raycasts.rayAabb(Ray(Vec3.ZERO, Vec3.UNIT_X), box, 100f))
        assertEquals(2f, hit.distance, 1e-5f)
        assertVec(Vec3(-1f, 0f, 0f), hit.normal)
        assertVec(Vec3(2f, 0f, 0f), hit.point)

        val fromAbove =
            assertNotNull(
                Raycasts.rayAabb(Ray(Vec3(3f, 5f, 0f), Vec3(0f, -1f, 0f)), box, 100f),
            )
        assertEquals(4f, fromAbove.distance, 1e-5f)
        assertVec(Vec3.UP, fromAbove.normal)

        // Parallel to X faces and outside the Y slab: miss.
        assertNull(Raycasts.rayAabb(Ray(Vec3(0f, 5f, 0f), Vec3.UNIT_X), box, 100f))
        // Origin inside: documented distance-0 hit.
        val inside =
            assertNotNull(
                Raycasts.rayAabb(Ray(Vec3(3f, 0f, 0f), Vec3.UNIT_Z), box, 100f),
            )
        assertEquals(0f, inside.distance, 0f)
    }

    @Test fun `ray plane is double sided and parallel rays miss`() {
        val ground = Plane.ground()
        val down =
            assertNotNull(
                Raycasts.rayPlane(Ray(Vec3(1f, 3f, 2f), Vec3(0f, -1f, 0f)), ground, 100f),
            )
        assertEquals(3f, down.distance, 1e-5f)
        assertVec(Vec3(1f, 0f, 2f), down.point)
        assertVec(Vec3.UP, down.normal)

        val up =
            assertNotNull(
                Raycasts.rayPlane(Ray(Vec3(0f, -2f, 0f), Vec3.UP), ground, 100f),
            )
        assertEquals(2f, up.distance, 1e-5f)
        assertVec(Vec3(0f, -1f, 0f), up.normal)

        assertNull(Raycasts.rayPlane(Ray(Vec3(0f, 1f, 0f), Vec3.UNIT_X), ground, 100f))
        assertFailsWith<IllegalArgumentException> { Ray(Vec3.ZERO, Vec3.ZERO) }
    }

    @Test fun `world raycast returns nearest of statics and bodies with ids`() {
        val world = PhysicsWorld()
        world.addStaticPlane(Plane.ground())
        val wallIndex = world.addStaticBox(Aabb(Vec3(5f, 0f, -1f), Vec3(6f, 3f, 1f)))
        val ball = world.addSphere(Vec3(3f, 1f, 0f), radius = 0.5f)
        val ray = Ray(Vec3(0f, 1f, 0f), Vec3.UNIT_X)

        val nearest = assertNotNull(world.raycast(ray))
        assertEquals(ball.id, nearest.bodyId)
        assertNull(nearest.staticIndex)
        assertEquals(2.5f, nearest.distance, 1e-5f)

        // Move the ball away: the wall becomes the nearest hit.
        ball.position = Vec3(3f, 5f, 0f)
        val wallHit = assertNotNull(world.raycast(ray))
        assertEquals(wallIndex, wallHit.staticIndex)
        assertNull(wallHit.bodyId)
        assertEquals(5f, wallHit.distance, 1e-5f)

        assertNull(world.raycast(Ray(Vec3(0f, 1f, 0f), Vec3.UP), maxDistance = 10f))
    }

    @Test fun `trigger enter exit events for a pickup volume`() {
        val triggers = TriggerSystem()
        triggers.addVolume(
            SphereTrigger(id = 7, sphere = Sphere(Vec3(2f, 1f, 0f), radius = 0.6f)),
        )

        fun actorAt(x: Float): List<TriggerActor> = listOf(TriggerActor(0, Capsule.vertical(Vec3(x, 0f, 0f), 0.35f, 1.8f)))

        assertTrue(triggers.update(step = 1, actors = actorAt(0f)).isEmpty())
        assertFalse(triggers.isInside(7, 0))

        val enter = triggers.update(step = 2, actors = actorAt(1.5f))
        assertEquals(
            listOf(TriggerEvent(TriggerEventType.ENTER, volumeId = 7, actorId = 0, step = 2)),
            enter,
        )
        assertTrue(triggers.isInside(7, 0))
        // Staying inside emits nothing.
        assertTrue(triggers.update(step = 3, actors = actorAt(2f)).isEmpty())

        val exit = triggers.update(step = 4, actors = actorAt(4f))
        assertEquals(
            listOf(TriggerEvent(TriggerEventType.EXIT, volumeId = 7, actorId = 0, step = 4)),
            exit,
        )
        assertFalse(triggers.isInside(7, 0))
    }

    @Test fun `trigger events are sorted and removal emits exit`() {
        val triggers = TriggerSystem()
        // Registered out of id order on purpose.
        triggers.addVolume(AabbTrigger(3, Aabb(Vec3(-1f, 0f, -1f), Vec3(1f, 2f, 1f))))
        triggers.addVolume(SphereTrigger(1, Sphere(Vec3(0f, 1f, 0f), 1f)))
        assertEquals(listOf(1, 3), triggers.volumes().map { it.id })

        val actors =
            listOf(
                TriggerActor(9, Capsule.vertical(Vec3.ZERO, 0.35f, 1.8f)),
                TriggerActor(2, Capsule.vertical(Vec3(0.5f, 0f, 0f), 0.35f, 1.8f)),
            )
        val events = triggers.update(step = 10, actors = actors)
        assertEquals(
            listOf(1 to 2, 1 to 9, 3 to 2, 3 to 9),
            events.map { it.volumeId to it.actorId },
        )
        assertTrue(events.all { it.type == TriggerEventType.ENTER && it.step == 10L })

        // Removing a volume and an actor both produce EXITs, still sorted.
        assertTrue(triggers.removeVolume(1))
        val exits = triggers.update(step = 11, actors = actors.take(1))
        assertEquals(
            listOf(1 to 2, 1 to 9, 3 to 2),
            exits.map { it.volumeId to it.actorId },
        )
        assertTrue(exits.all { it.type == TriggerEventType.EXIT })

        assertFailsWith<IllegalArgumentException> {
            triggers.addVolume(AabbTrigger(3, Aabb(Vec3.ZERO, Vec3.ONE)))
        }
        assertFailsWith<IllegalArgumentException> {
            triggers.update(12, listOf(actors[0], actors[0]))
        }
    }

    @Test fun `character walking into pickup trigger fires enter once`() {
        val world = PhysicsWorld()
        world.addStaticPlane(Plane.ground())
        val character = CharacterController(Vec3.ZERO)
        val triggers = TriggerSystem()
        triggers.addVolume(
            AabbTrigger(0, Aabb(Vec3(2f, 0f, -0.5f), Vec3(3f, 2f, 0.5f))),
        )
        val seen = mutableListOf<TriggerEvent>()
        for (step in 1..180) {
            character.step(CharacterInput(move = Vec2(1f, 0f)), world)
            seen +=
                triggers.update(
                    step.toLong(),
                    listOf(TriggerActor(0, character.capsule())),
                )
        }
        assertEquals(
            listOf(TriggerEventType.ENTER, TriggerEventType.EXIT),
            seen.map { it.type },
        )
        assertTrue(seen[0].step < seen[1].step)
    }

    @Test fun `ecs sync copies body positions to linked entities`() {
        val world = PhysicsWorld()
        world.addStaticPlane(Plane.ground())
        val ball = world.addSphere(Vec3(0f, 2f, 0f), radius = 0.5f)
        val ecs = World()
        val entity = ecs.createEntity()
        ecs.set(entity, PhysicsBodyComponent(ball.id))
        ecs.set(entity, CharacterComponent(actorId = 0))
        val unlinked = ecs.createEntity()

        repeat(120) { world.step() }
        syncPhysicsPositions(ecs, world)

        val synced = assertNotNull(ecs.get<PhysicsPositionComponent>(entity))
        assertEquals(ball.position, synced.position)
        assertEquals(0.5f, synced.position.y, 1e-3f)
        assertNull(ecs.get<PhysicsPositionComponent>(unlinked))
    }
}
