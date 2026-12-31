package dev.ma3d.editor.gui

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.editor.AnimationCurve
import dev.ma3d.editor.EditorSession
import dev.ma3d.editor.GraphNode
import dev.ma3d.editor.GraphNodeKind
import dev.ma3d.editor.Keyframe
import dev.ma3d.editor.MaterialGraph
import dev.ma3d.editor.ProjectEntry
import dev.ma3d.editor.Timeline
import dev.ma3d.editor.TimelineClip
import dev.ma3d.editor.TimelineTrack
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3

/**
 * Deterministic demo content so the editor opens on something worth looking
 * at (and so headless captures show a real scene instead of an empty grid).
 *
 * The scene is a small third-person level blockout: a player rig, terrain
 * props, lights and a camera. Everything is built through plain model APIs
 * with fixed transforms — no randomness, no clock — so captures are
 * byte-stable across runs and machines up to font rasterization.
 */
public object DemoScene {
    /** Builds the demo scene (not yet attached to a session). */
    public fun buildScene(): Scene {
        val scene = Scene("Demo Level")
        val root = scene.root

        val environment = node("Environment", Vec3(0f, 0f, 0f))
        root.addChild(environment)
        environment.addChild(node("Ground", Vec3(0f, -0.5f, 0f), scale = Vec3(24f, 1f, 24f)))
        environment.addChild(node("SkyLight", Vec3(0f, 8f, 0f)))
        environment.addChild(node("Sun", Vec3(6f, 10f, 4f), rotation = Quat.axisAngle(Vec3.UNIT_X, -0.9f)))
        environment.addChild(node("FogVolume", Vec3(0f, 2f, -6f), scale = Vec3(18f, 4f, 6f)))

        val props = node("Props", Vec3(0f, 0f, 0f))
        root.addChild(props)
        props.addChild(node("Crate_A", Vec3(-3.2f, 0.5f, -1.5f), rotation = Quat.axisAngle(Vec3.UP, 0.4f)))
        props.addChild(node("Crate_B", Vec3(-2.1f, 0.5f, -2.3f), rotation = Quat.axisAngle(Vec3.UP, -0.2f)))
        props.addChild(node("Crate_C", Vec3(-2.7f, 1.5f, -1.9f), rotation = Quat.axisAngle(Vec3.UP, 0.15f)))
        props.addChild(node("Barrel", Vec3(3.4f, 0.6f, -2.8f), scale = Vec3(0.8f, 1.2f, 0.8f)))
        props.addChild(node("Barrel_2", Vec3(4.3f, 0.6f, -2.2f), scale = Vec3(0.8f, 1.2f, 0.8f)))
        props.addChild(
            node(
                "Ramp",
                Vec3(2.6f, 0.4f, 1.8f),
                rotation = Quat.axisAngle(Vec3.UNIT_Z, 0.35f),
                scale = Vec3(3f, 0.3f, 2f),
            ),
        )
        props.addChild(node("Pillar_L", Vec3(-4.5f, 2f, 2.5f), scale = Vec3(0.7f, 4f, 0.7f)))
        props.addChild(node("Pillar_R", Vec3(4.5f, 2f, 2.5f), scale = Vec3(0.7f, 4f, 0.7f)))
        props.addChild(node("Arch", Vec3(0f, 4.2f, 2.5f), scale = Vec3(9.7f, 0.6f, 0.8f)))

        val player = node("Player", Vec3(0f, 0f, 0.5f), rotation = Quat.axisAngle(Vec3.UP, 0.3f))
        root.addChild(player)
        player.addChild(node("Hips", Vec3(0f, 1f, 0f), scale = Vec3(0.5f, 0.35f, 0.35f)))
        val spine = node("Spine", Vec3(0f, 0.45f, 0f), scale = Vec3(0.55f, 0.6f, 0.4f))
        player.children.last().addChild(spine)
        spine.addChild(node("Head", Vec3(0f, 0.65f, 0f), scale = Vec3(0.38f, 0.42f, 0.38f)))
        spine.addChild(
            node(
                "Arm_L",
                Vec3(-0.45f, 0.25f, 0f),
                rotation = Quat.axisAngle(Vec3.UNIT_Z, 0.25f),
                scale = Vec3(0.18f, 0.7f, 0.18f),
            ),
        )
        spine.addChild(
            node(
                "Arm_R",
                Vec3(0.45f, 0.25f, 0f),
                rotation = Quat.axisAngle(Vec3.UNIT_Z, -0.25f),
                scale = Vec3(0.18f, 0.7f, 0.18f),
            ),
        )
        player.addChild(node("Leg_L", Vec3(-0.18f, 0.45f, 0f), scale = Vec3(0.2f, 0.9f, 0.2f)))
        player.addChild(node("Leg_R", Vec3(0.18f, 0.45f, 0f), scale = Vec3(0.2f, 0.9f, 0.2f)))
        player.addChild(node("WeaponMount", Vec3(0.55f, 1.35f, -0.3f), scale = Vec3(0.12f, 0.12f, 0.9f)))

        val cameras = node("Cameras", Vec3(0f, 0f, 0f))
        root.addChild(cameras)
        cameras.addChild(
            node(
                "MainCamera",
                Vec3(0f, 3.2f, 9f),
                rotation = Quat.axisAngle(Vec3.UNIT_X, -0.28f),
                scale = Vec3(0.5f, 0.35f, 0.8f),
            ),
        )
        cameras.addChild(
            node(
                "CutsceneCam",
                Vec3(-7f, 2.4f, 5f),
                rotation = Quat.axisAngle(Vec3.UP, 0.7f),
                scale = Vec3(0.5f, 0.35f, 0.8f),
            ),
        )

        val gameplay = node("Gameplay", Vec3(0f, 0f, 0f))
        root.addChild(gameplay)
        gameplay.addChild(node("SpawnPoint", Vec3(0f, 0.1f, 4f), scale = Vec3(1f, 0.2f, 1f)))
        gameplay.addChild(node("Checkpoint", Vec3(0f, 1f, -4.5f), scale = Vec3(2.4f, 2f, 0.3f)))
        gameplay.addChild(node("Pickup_Health", Vec3(-3.5f, 0.8f, 0.5f), scale = Vec3(0.45f, 0.45f, 0.45f)))
        gameplay.addChild(node("Pickup_Ammo", Vec3(3.6f, 0.8f, 0.8f), scale = Vec3(0.45f, 0.3f, 0.6f)))
        gameplay.addChild(node("Trigger_Intro", Vec3(0f, 1.2f, 2.5f), scale = Vec3(5f, 2.4f, 1.2f)))

        return scene
    }

    private fun node(
        name: String,
        position: Vec3,
        rotation: Quat = Quat.IDENTITY,
        scale: Vec3 = Vec3.ONE,
    ): SceneNode = SceneNode(name, Transform(position, rotation, scale))

    /** A session with the demo scene open and the player selected. */
    public fun buildSession(): EditorSession {
        val session = EditorSession(projectName = "Ma3d Demo", scene = buildScene())
        val player = session.scene.root.findByName("Player")
        if (player != null) {
            session.select(player)
        }
        return session
    }

    /** Demo animation timeline with three tracks and a playhead mid-clip. */
    public fun buildTimeline(): Timeline {
        val timeline = Timeline(durationSeconds = 8.0)
        timeline.seek(2.4)

        val position = TimelineTrack("Player.position")
        position.addClip(TimelineClip("WalkIn", startSeconds = 0.0, durationSeconds = 3.2))
        position.addClip(TimelineClip("Idle", startSeconds = 3.2, durationSeconds = 2.4, loop = true))
        position.addClip(TimelineClip("Jump", startSeconds = 5.6, durationSeconds = 1.1))
        position.curve =
            AnimationCurve().apply {
                addKey(Keyframe(0.0, 4.0))
                addKey(Keyframe(1.6, 2.0))
                addKey(Keyframe(3.2, 0.5))
                addKey(Keyframe(5.6, 0.5))
                addKey(Keyframe(6.15, 1.8))
                addKey(Keyframe(6.7, 0.5))
            }
        timeline.addTrack(position)

        val camera = TimelineTrack("MainCamera.position")
        camera.addClip(TimelineClip("Dolly", startSeconds = 0.4, durationSeconds = 4.0))
        camera.addClip(TimelineClip("Orbit", startSeconds = 4.4, durationSeconds = 3.2, speed = 0.75))
        timeline.addTrack(camera)

        val light = TimelineTrack("Sun.intensity")
        light.addClip(TimelineClip("Sunrise", startSeconds = 0.0, durationSeconds = 8.0, weight = 0.9))
        timeline.addTrack(light)

        timeline.addMarker(0.0, "Start")
        timeline.addMarker(3.2, "Arrive")
        timeline.addMarker(5.6, "Jump")
        return timeline
    }

    /** Demo material graph: base colour mixed with a fresnel-ish term. */
    public fun buildMaterialGraph(): MaterialGraph {
        val graph = MaterialGraph()
        val baseColor = graph.addNode(GraphNodeKind.COLOR, parameters = mapOf("r" to 0.72, "g" to 0.45, "b" to 0.25))
        val roughness = graph.addNode(GraphNodeKind.CONSTANT, parameters = mapOf("value" to 0.55))
        val metallic = graph.addNode(GraphNodeKind.CONSTANT, parameters = mapOf("value" to 0.1))
        val tint = graph.addNode(GraphNodeKind.COLOR, parameters = mapOf("r" to 0.2, "g" to 0.35, "b" to 0.6))
        val mix =
            graph.addNode(
                GraphNodeKind.MIX,
                inputs = listOf(baseColor, tint),
                parameters = mapOf("factor" to 0.35),
            )
        val clamped =
            graph.addNode(
                GraphNodeKind.CLAMP,
                inputs = listOf(mix),
                parameters = mapOf("min" to 0.0, "max" to 1.0),
            )
        graph.addNode(GraphNodeKind.ADD, inputs = listOf(clamped, roughness))
        graph.addNode(GraphNodeKind.MULTIPLY, inputs = listOf(clamped, metallic))
        return graph
    }

    /** Node positions for the material graph canvas, keyed by node id. */
    public fun materialNodePositions(graph: MaterialGraph): Map<Int, Pair<Float, Float>> {
        // Deterministic layered layout: column = longest input chain depth.
        val nodes = graph.evaluationOrder().mapNotNull { graph.node(it) }
        val depth = mutableMapOf<Int, Int>()

        fun depthOf(node: GraphNode): Int {
            depth[node.id]?.let { return it }
            val value =
                if (node.inputs.isEmpty()) {
                    0
                } else {
                    1 +
                        node.inputs.maxOf { inputId ->
                            val input = nodes.firstOrNull { it.id == inputId }
                            if (input == null) 0 else depthOf(input)
                        }
                }
            depth[node.id] = value
            return value
        }
        val rowInColumn = mutableMapOf<Int, Int>()
        val positions = mutableMapOf<Int, Pair<Float, Float>>()
        for (node in nodes) {
            val column = depthOf(node)
            val row = rowInColumn.getOrDefault(column, 0)
            rowInColumn[column] = row + 1
            positions[node.id] = (24f + column * 190f) to (12f + row * 70f)
        }
        return positions
    }

    /** Demo project-browser entries (assets, scenes, scripts, materials). */
    public fun buildProjectEntries(): List<ProjectEntry> =
        listOf(
            ProjectEntry("assets/models/player.ma3dmesh", "mesh", 482_113),
            ProjectEntry("assets/models/crate.ma3dmesh", "mesh", 18_204),
            ProjectEntry("assets/models/barrel.ma3dmesh", "mesh", 21_877),
            ProjectEntry("assets/textures/ground_albedo.png", "texture", 2_410_992),
            ProjectEntry("assets/textures/ground_normal.png", "texture", 1_882_340),
            ProjectEntry("assets/textures/crate_albedo.png", "texture", 640_118),
            ProjectEntry("assets/audio/footstep_01.wav", "audio", 96_044),
            ProjectEntry("assets/audio/ambient_wind.ogg", "audio", 1_204_551),
            ProjectEntry("materials/ground.ma3dmat", "material", 3_412),
            ProjectEntry("materials/player.ma3dmat", "material", 4_096),
            ProjectEntry("materials/crate.ma3dmat", "material", 2_980),
            ProjectEntry("scenes/demo_level.ma3dscene", "scene", 48_220),
            ProjectEntry("scenes/menu.ma3dscene", "scene", 12_004),
            ProjectEntry("scripts/player_controller.rot", "script", 8_731),
            ProjectEntry("scripts/checkpoint.rot", "script", 3_205),
            ProjectEntry("scripts/pickup.rot", "script", 2_640),
            ProjectEntry("prefabs/crate_stack.ma3dprefab", "prefab", 5_512),
            ProjectEntry("prefabs/checkpoint.ma3dprefab", "prefab", 4_208),
        )

    /** Console lines the editor starts with, so the panel is never blank. */
    public fun seedConsole(log: ConsoleLog) {
        log.info("Ma3d Editor — Compose Multiplatform desktop frontend")
        log.info("Opened project 'Ma3d Demo', scene 'Demo Level' (34 nodes)")
        log.success("Scene loaded in 41 ms; no missing assets")
        log.info("Viewport: embedded frame bridge (software rasterizer until GPU connects)")
        log.warning("Ground material has no normal map bound (demo content)")
        log.info("Type 'help' in the console for editor commands")
    }
}
