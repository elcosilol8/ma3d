package dev.ma3d.physics

import dev.ma3d.ecs.Component
import dev.ma3d.ecs.World
import dev.ma3d.math.Vec3

/*
 * Minimal ECS bridge: tag an entity with the physics body that drives it, then
 * copy body positions into [PhysicsPositionComponent] after each fixed step.
 * Rendering/gameplay read the component; physics stays the source of truth.
 * Iteration follows the ECS guarantee (ascending entity index), so the sync is
 * deterministic.
 */

/** Links an entity to a [RigidBody] by id within one [PhysicsWorld]. */
public data class PhysicsBodyComponent(
    public val bodyId: Int,
) : Component {
    init {
        require(bodyId >= 0) { "bodyId must be >= 0, got $bodyId" }
    }
}

/** Latest simulated position of the entity's body, written by [syncPhysicsPositions]. */
public data class PhysicsPositionComponent(
    public val position: Vec3,
) : Component

/** Links an entity to the character controller (single-player slice: one). */
public data class CharacterComponent(
    public val actorId: Int = 0,
) : Component {
    init {
        require(actorId >= 0) { "actorId must be >= 0, got $actorId" }
    }
}

/**
 * Writes a [PhysicsPositionComponent] for every entity carrying a
 * [PhysicsBodyComponent] whose body exists in [physics]. Entities pointing at
 * unknown body ids are left untouched (stale links are gameplay's problem,
 * not a crash in the sync pass).
 */
public fun syncPhysicsPositions(
    ecs: World,
    physics: PhysicsWorld,
) {
    val bodies = physics.bodies()
    ecs.forEach<PhysicsBodyComponent> { entity, link ->
        val body = bodies.getOrNull(link.bodyId) ?: return@forEach
        ecs.set(entity, PhysicsPositionComponent(body.position))
    }
}
