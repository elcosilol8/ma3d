package dev.ma3d.physics

import dev.ma3d.math.MathKit
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CharacterControllerTest {
    private val dt: Float = 1f / 60f
    private val ground: List<StaticCollider> = listOf(StaticPlane(Plane.ground()))

    private fun settledCharacter(
        position: Vec3 = Vec3.ZERO,
        colliders: List<StaticCollider> = ground,
        tuning: CharacterTuning = CharacterTuning(),
    ): CharacterController {
        val character = CharacterController(position, tuning)
        repeat(10) { character.step(CharacterInput.NONE, dt, colliders) }
        assertTrue(character.isGrounded, "character should settle grounded, pos=${character.position}")
        return character
    }

    @Test fun `falls lands and idles on ground plane`() {
        val character = CharacterController(Vec3(0f, 3f, 0f))
        assertEquals(CharacterAnimState.AIRBORNE, character.animState())
        repeat(120) { character.step(CharacterInput.NONE, dt, ground) }
        assertTrue(character.isGrounded)
        assertEquals(0f, character.position.y, 1e-4f)
        assertEquals(Vec3.UP, character.groundNormal)
        assertEquals(CharacterAnimState.IDLE, character.animState())
        assertEquals(0f, character.rigState().horizontalSpeed, 1e-4f)
    }

    @Test fun `wasd movement follows yaw and derives walk and run states`() {
        val character = settledCharacter()
        // W at yaw 0 faces -Z.
        repeat(60) {
            character.step(CharacterInput(move = Vec2(0f, 1f)), dt, ground)
        }
        assertTrue(character.position.z < -3f, "z=${character.position.z}")
        assertEquals(0f, character.position.x, 1e-4f)
        assertEquals(0f, character.position.y, 1e-4f)
        assertEquals(CharacterAnimState.WALK, character.animState())
        assertEquals(4f, character.horizontalSpeed(), 0.05f)

        // Run: speed climbs to runSpeed and state flips to RUN.
        repeat(60) {
            character.step(CharacterInput(move = Vec2(0f, 1f), run = true), dt, ground)
        }
        assertEquals(7f, character.horizontalSpeed(), 0.05f)
        assertEquals(CharacterAnimState.RUN, character.animState())

        // D at yaw 0 strafes +X; releasing input decelerates back to IDLE.
        val beforeStrafe = character.position
        repeat(60) { character.step(CharacterInput(move = Vec2(1f, 0f)), dt, ground) }
        assertTrue(character.position.x > beforeStrafe.x + 2f, "x=${character.position.x}")
        repeat(60) { character.step(CharacterInput.NONE, dt, ground) }
        assertEquals(CharacterAnimState.IDLE, character.animState())

        // Yaw +90 degrees: forward rotates from -Z to -X.
        val turned = settledCharacter()
        repeat(60) {
            turned.step(
                CharacterInput(move = Vec2(0f, 1f), yawRadians = MathKit.PI / 2f),
                dt,
                ground,
            )
        }
        assertTrue(turned.position.x < -3f, "x=${turned.position.x}")
        assertEquals(0f, turned.position.z, 0.05f)
        assertEquals(MathKit.PI / 2f, turned.rigState().facingYawRadians, 1e-6f)
    }

    @Test fun `analog input magnitude scales speed and diagonal is clamped`() {
        val half = settledCharacter()
        repeat(60) { half.step(CharacterInput(move = Vec2(0f, 0.5f)), dt, ground) }
        assertEquals(2f, half.horizontalSpeed(), 0.05f)

        val diagonal = settledCharacter()
        repeat(60) { diagonal.step(CharacterInput(move = Vec2(1f, 1f)), dt, ground) }
        assertEquals(4f, diagonal.horizontalSpeed(), 0.05f)
    }

    @Test fun `jump rises lands and buffered jump fires on landing`() {
        val character = settledCharacter()
        character.step(CharacterInput(jump = true), dt, ground)
        assertTrue(!character.isGrounded)
        assertEquals(CharacterAnimState.AIRBORNE, character.animState())
        var apex = 0f
        var landedAt = -1
        for (step in 1..180) {
            character.step(CharacterInput.NONE, dt, ground)
            if (character.position.y > apex) apex = character.position.y
            if (character.isGrounded && landedAt < 0) landedAt = step
        }
        // Apex of v^2 / 2g with v=5.5: ~1.54 m (discrete step slightly less).
        assertTrue(apex in 1.3f..1.6f, "apex=$apex")
        assertTrue(landedAt in 40..90, "landedAt=$landedAt")
        assertEquals(0f, character.position.y, 1e-4f)

        // Press jump a few steps before touchdown: buffer makes it fire.
        val buffered = settledCharacter()
        buffered.step(CharacterInput(jump = true), dt, ground)
        var pressedBuffer = false
        var jumpedAgain = false
        for (step in 1..200) {
            val fallingClose =
                !buffered.isGrounded &&
                    buffered.velocity.y < 0f &&
                    buffered.position.y < 0.25f
            val input =
                if (fallingClose && !pressedBuffer) {
                    pressedBuffer = true
                    CharacterInput(jump = true)
                } else {
                    CharacterInput.NONE
                }
            buffered.step(input, dt, ground)
            if (pressedBuffer && buffered.velocity.y > 3f) jumpedAgain = true
        }
        assertTrue(pressedBuffer && jumpedAgain, "buffered jump did not fire")
    }

    @Test fun `wall blocks and slides instead of penetrating`() {
        val wall = StaticBox(Aabb(Vec3(1f, 0f, -10f), Vec3(2f, 3f, 10f)))
        val colliders = ground + wall
        val character = settledCharacter(colliders = colliders)
        // Diagonal into the wall: +X blocked at x = 1 - radius, -Z keeps sliding.
        repeat(120) {
            character.step(CharacterInput(move = Vec2(1f, 1f)), dt, colliders)
        }
        assertEquals(1f - 0.35f, character.position.x, 0.02f)
        assertTrue(character.position.z < -3f, "did not slide, z=${character.position.z}")
        assertTrue(character.isGrounded)
    }

    @Test fun `step up climbs a low ledge but not a tall wall`() {
        val ledge = StaticBox(Aabb(Vec3(1f, 0f, -2f), Vec3(8f, 0.35f, 2f)))
        val colliders = ground + ledge
        val character = settledCharacter(colliders = colliders)
        repeat(90) { character.step(CharacterInput(move = Vec2(1f, 0f)), dt, colliders) }
        assertTrue(character.position.x > 2f, "did not climb ledge, pos=${character.position}")
        assertEquals(0.35f, character.position.y, 0.02f)
        assertTrue(character.isGrounded)

        val tall = StaticBox(Aabb(Vec3(1f, 0f, -2f), Vec3(4f, 1.2f, 2f)))
        val blockedColliders = ground + tall
        val blocked = settledCharacter(colliders = blockedColliders)
        repeat(90) { blocked.step(CharacterInput(move = Vec2(1f, 0f)), dt, blockedColliders) }
        assertEquals(1f - 0.35f, blocked.position.x, 0.02f)
        assertEquals(0f, blocked.position.y, 0.02f)
    }

    @Test fun `ground snap keeps character glued walking down a step`() {
        val platform = StaticBox(Aabb(Vec3(-4f, 0f, -2f), Vec3(0f, 0.3f, 2f)))
        val colliders = ground + platform
        val character = settledCharacter(Vec3(-2f, 0.3f, 0f), colliders)
        var airborneSteps = 0
        repeat(120) {
            character.step(CharacterInput(move = Vec2(1f, 0f)), dt, colliders)
            if (!character.isGrounded) airborneSteps++
        }
        assertEquals(0, airborneSteps, "character went airborne stepping down")
        assertEquals(0f, character.position.y, 0.02f)
        assertTrue(character.position.x > 2f)
    }

    @Test fun `walkable slope grounds and climbs steep slope does not ground`() {
        // Plane tilted 30 degrees around Z: normal (sin30, cos30, 0)... walking
        // -X is uphill. Built from a point/normal so it passes through origin.
        val slopeNormal = Vec3(0.5f, 0.8660254f, 0f)
        val slope = listOf(StaticPlane(Plane.fromPointNormal(Vec3.ZERO, slopeNormal)))
        val character = CharacterController(Vec3(2f, 0f, 0f))
        // Settle onto the slope surface: plane height at x=2 is y = -x*tan30.
        character.teleport(Vec3(2f, -2f * 0.5773503f + 0.01f, 0f))
        repeat(30) { character.step(CharacterInput.NONE, dt, slope) }
        assertTrue(character.isGrounded, "30 degree slope should ground")
        assertEquals(slopeNormal.x, character.groundNormal.x, 1e-4f)
        val startY = character.position.y
        // Strafe -X (A key) climbs the slope.
        repeat(120) { character.step(CharacterInput(move = Vec2(-1f, 0f)), dt, slope) }
        assertTrue(character.position.y > startY + 1f, "did not climb, y=${character.position.y}")
        assertTrue(character.isGrounded)

        // 70 degree slope exceeds maxSlopeDegrees=50: never grounded, slides down.
        val steepNormal = Vec3(0.9396926f, 0.3420201f, 0f)
        val steep = listOf(StaticPlane(Plane.fromPointNormal(Vec3.ZERO, steepNormal)))
        val slider = CharacterController(Vec3.ZERO)
        slider.teleport(Vec3(0.1f, -0.1f * 2.7474774f + 0.01f, 0f))
        var everGrounded = false
        repeat(120) {
            slider.step(CharacterInput.NONE, dt, steep)
            if (slider.isGrounded) everGrounded = true
        }
        assertTrue(!everGrounded, "70 degree slope must not ground the character")
        assertTrue(slider.position.y < -1f, "should slide down, y=${slider.position.y}")
        assertTrue(abs(slider.position.x) > 0.5f, "should slide sideways, x=${slider.position.x}")
    }

    @Test fun `ceiling cancels jump velocity`() {
        val ceiling = StaticBox(Aabb(Vec3(-2f, 2.2f, -2f), Vec3(2f, 3f, 2f)))
        val colliders = ground + ceiling
        val character = settledCharacter(colliders = colliders)
        character.step(CharacterInput(jump = true), dt, colliders)
        var apex = 0f
        repeat(120) {
            character.step(CharacterInput.NONE, dt, colliders)
            if (character.position.y > apex) apex = character.position.y
        }
        // Head (feet + 1.8) cannot pass 2.2, so feet apex <= 0.4.
        assertTrue(apex <= 0.41f, "apex=$apex")
        assertTrue(character.isGrounded)
        assertEquals(0f, character.position.y, 1e-3f)
    }

    @Test fun `custom tuning changes speed and jump as rotlang would feed it`() {
        val tuning = CharacterTuning(walkSpeed = 2f, runSpeed = 3f, jumpSpeed = 8f)
        val character = settledCharacter(tuning = tuning)
        repeat(60) { character.step(CharacterInput(move = Vec2(0f, 1f)), dt, ground) }
        assertEquals(2f, character.horizontalSpeed(), 0.05f)
        repeat(30) { character.step(CharacterInput.NONE, dt, ground) }
        character.step(CharacterInput(jump = true), dt, ground)
        var apex = 0f
        repeat(180) {
            character.step(CharacterInput.NONE, dt, ground)
            if (character.position.y > apex) apex = character.position.y
        }
        assertTrue(apex > 2.8f, "apex with jumpSpeed=8 should be ~3.26, got $apex")
    }

    @Test fun `same inputs replay to identical character state`() {
        fun run(): Pair<Vec3, Vec3> {
            val colliders = ground + StaticBox(Aabb(Vec3(1f, 0f, -2f), Vec3(4f, 0.35f, 2f)))
            val character = CharacterController(Vec3(-3f, 0f, 0f))
            for (step in 0 until 600) {
                val input =
                    CharacterInput(
                        move = Vec2(if (step % 200 < 150) 1f else -0.5f, 0.25f),
                        yawRadians = (step % 360) * 0.01f,
                        jump = step % 137 == 0,
                        run = step % 200 in 50..120,
                    )
                character.step(input, dt, colliders)
            }
            return character.position to character.velocity
        }
        assertEquals(run(), run())
    }

    @Test fun `steps against physics world statics at fixed timestep`() {
        val world = PhysicsWorld()
        world.addStaticPlane(Plane.ground())
        world.addStaticBox(Aabb(Vec3(2f, 0f, -2f), Vec3(9f, 0.3f, 2f)))
        val character = CharacterController(Vec3.ZERO)
        repeat(120) { character.step(CharacterInput(move = Vec2(1f, 0f)), world) }
        assertTrue(character.position.x > 3f, "pos=${character.position}")
        assertEquals(0.3f, character.position.y, 0.02f)
    }
}
