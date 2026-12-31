package dev.ma3d.sample

import dev.ma3d.core.FixedStepClock
import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.core.StateHasher
import dev.ma3d.ecs.Component
import dev.ma3d.ecs.World
import dev.ma3d.math.Mat4
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import dev.ma3d.render.Camera
import dev.ma3d.render.Color
import dev.ma3d.render.FrameSubmission
import dev.ma3d.render.HeadlessRenderer
import dev.ma3d.render.MaterialId
import dev.ma3d.render.MeshId
import dev.ma3d.render.SceneExtractor
import dev.ma3d.testkit.SeededRng

/** Position component for the sample simulation. */
public data class Position(
    public val value: Vec3,
) : Component

/** Velocity component, units per second. */
public data class Velocity(
    public val value: Vec3,
) : Component

/** Result of one deterministic sample run. */
public data class SampleResult(
    public val seed: Long,
    public val ticks: Long,
    public val entityCount: Int,
    public val framesSubmitted: Int,
    public val drawCommands: Int,
    public val stateHash: String,
)

/**
 * Headless deterministic simulation: fixed 60 Hz ticks move ECS entities with a
 * seeded RNG stream, mirror them into a scene hierarchy, and submit one recorded
 * frame per simulated second to the headless renderer. Same seed, same hash.
 */
public object HelloEngine {
    public const val DEFAULT_SEED: Long = 42L
    public const val DEFAULT_TICKS: Int = 600
    public const val ENTITY_COUNT: Int = 32

    public fun run(
        seed: Long = DEFAULT_SEED,
        ticks: Int = DEFAULT_TICKS,
    ): SampleResult {
        require(ticks > 0) { "ticks must be positive" }
        val rng = SeededRng(seed).stream("hello-engine/spawn")
        val world = World()
        val scene = Scene("HelloEngine")
        val nodes = mutableMapOf<Int, SceneNode>()

        repeat(ENTITY_COUNT) { i ->
            val entity = world.createEntity()
            val start = Vec3(rng.nextFloat() * 10f - 5f, rng.nextFloat() * 4f, rng.nextFloat() * 10f - 5f)
            val velocity = Vec3(rng.nextFloat() - 0.5f, rng.nextFloat() * 0.5f, rng.nextFloat() - 0.5f)
            world.set(entity, Position(start))
            world.set(entity, Velocity(velocity))
            val node =
                SceneNode(
                    name = "entity-$i",
                    localTransform = Transform(position = start),
                    entity = entity,
                )
            scene.root.addChild(node)
            nodes[entity.index] = node
        }

        val clock = FixedStepClock(stepSeconds = 1.0 / 60.0)
        val renderer = HeadlessRenderer()
        val meshByNode = nodes.values.associate { it.name to MeshId(1) }
        var frameIndex = 0L

        repeat(ticks) {
            clock.stepOnce()
            val dt = clock.stepSeconds.toFloat()
            world.query2<Position, Velocity> { entity, position, velocity ->
                var next = position.value + velocity.value * dt
                var nextVelocity = velocity.value
                // Bounce inside a 12x6x12 box so the state stays bounded forever.
                if (next.x < -6f || next.x > 6f) {
                    nextVelocity = Vec3(-nextVelocity.x, nextVelocity.y, nextVelocity.z)
                    next = Vec3(next.x.coerceIn(-6f, 6f), next.y, next.z)
                }
                if (next.y < 0f || next.y > 6f) {
                    nextVelocity = Vec3(nextVelocity.x, -nextVelocity.y, nextVelocity.z)
                    next = Vec3(next.x, next.y.coerceIn(0f, 6f), next.z)
                }
                if (next.z < -6f || next.z > 6f) {
                    nextVelocity = Vec3(nextVelocity.x, nextVelocity.y, -nextVelocity.z)
                    next = Vec3(next.x, next.y, next.z.coerceIn(-6f, 6f))
                }
                world.set(entity, Position(next))
                world.set(entity, Velocity(nextVelocity))
                val node = nodes.getValue(entity.index)
                val spin = Quat.axisAngle(Vec3.UNIT_Y, clock.tick.toFloat() * 0.01f)
                node.localTransform = Transform(position = next, rotation = spin)
            }
            if (clock.tick % 60L == 0L) {
                val camera =
                    Camera(
                        position = Vec3(0f, 4f, 14f),
                        viewMatrix = Mat4.translation(Vec3(0f, -4f, -14f)),
                        projectionMatrix = Mat4.perspective(1.0471976f, 16f / 9f, 0.1f, 100f),
                    )
                renderer.submit(
                    FrameSubmission(
                        frameIndex = frameIndex++,
                        camera = camera,
                        clearColor = Color(0.05f, 0.07f, 0.10f),
                        drawList = SceneExtractor.extract(scene, meshByNode, MaterialId(1)).sorted(),
                    ),
                )
            }
        }

        val hasher = StateHasher()
        hasher.addLong(seed)
        hasher.addLong(clock.tick)
        world.query2<Position, Velocity> { entity, position, velocity ->
            hasher.addInt(entity.index)
            hasher.addVec3(position.value)
            hasher.addVec3(velocity.value)
        }
        hasher.addInt(renderer.totalDrawCommands)

        return SampleResult(
            seed = seed,
            ticks = clock.tick,
            entityCount = world.entityCount,
            framesSubmitted = renderer.submittedFrameCount,
            drawCommands = renderer.totalDrawCommands,
            stateHash = hasher.resultHex(),
        )
    }
}

public fun main(args: Array<String>) {
    var seed = HelloEngine.DEFAULT_SEED
    var ticks = HelloEngine.DEFAULT_TICKS
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--seed" -> {
                require(i + 1 < args.size) { "--seed needs a value" }
                seed = args[++i].toLong()
            }
            "--ticks" -> {
                require(i + 1 < args.size) { "--ticks needs a value" }
                ticks = args[++i].toInt()
            }
            "--help" -> {
                println("Usage: hello-engine [--seed N] [--ticks N]")
                return
            }
            else -> throw IllegalArgumentException("Unknown argument: ${args[i]}")
        }
        i++
    }
    val result = HelloEngine.run(seed, ticks)
    println("Ma3d hello-engine (headless, deterministic)")
    println("seed=${result.seed} ticks=${result.ticks} entities=${result.entityCount}")
    println("frames=${result.framesSubmitted} drawCommands=${result.drawCommands}")
    println("stateHash=${result.stateHash}")
}
