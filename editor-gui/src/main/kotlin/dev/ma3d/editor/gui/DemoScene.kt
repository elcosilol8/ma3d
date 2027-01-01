package dev.ma3d.editor.gui

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.editor.AnimationCurve
import dev.ma3d.editor.AssetImportSettings
import dev.ma3d.editor.AssetKind
import dev.ma3d.editor.AssetStudioSession
import dev.ma3d.editor.ComponentSchemas
import dev.ma3d.editor.EditorSession
import dev.ma3d.editor.EntityComponentStore
import dev.ma3d.editor.GraphNode
import dev.ma3d.editor.GraphNodeKind
import dev.ma3d.editor.ImportPresets
import dev.ma3d.editor.Keyframe
import dev.ma3d.editor.MaterialGraph
import dev.ma3d.editor.ProjectEntry
import dev.ma3d.editor.PropertyValue
import dev.ma3d.editor.SourceAsset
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

    /**
     * Demo source assets with real dependency edges (materials need
     * textures, the scene needs prefabs/scripts) for the AssetStudio
     * panel. Most are imported-clean; a few are dirty so the reimport
     * queue and badges show real state.
     */
    public fun buildSourceAssets(): List<SourceAsset> {
        fun asset(
            path: String,
            kind: AssetKind,
            sizeBytes: Long,
            dependencies: List<String> = emptyList(),
            settings: AssetImportSettings = AssetImportSettings(),
            dirty: Boolean = false,
        ): SourceAsset {
            val base =
                SourceAsset(
                    path = path,
                    kind = kind,
                    contentHash = AssetStudioSession.stableHash(path, sizeBytes),
                    sizeBytes = sizeBytes,
                    settings = settings,
                    dependencies = dependencies,
                )
            return if (dirty) {
                base
            } else {
                base.copy(lastImportedFingerprint = base.currentFingerprint())
            }
        }
        return listOf(
            asset("assets/models/player.ma3dmesh", AssetKind.MESH, 482_113),
            asset("assets/models/crate.ma3dmesh", AssetKind.MESH, 18_204),
            asset("assets/models/barrel.ma3dmesh", AssetKind.MESH, 21_877),
            asset("assets/textures/ground_albedo.png", AssetKind.TEXTURE, 2_410_992),
            asset(
                "assets/textures/ground_normal.png",
                AssetKind.TEXTURE,
                1_882_340,
                settings = ImportPresets.forNormalMap(AssetImportSettings()),
            ),
            asset(
                "assets/textures/crate_albedo.png",
                AssetKind.TEXTURE,
                640_118,
                dirty = true,
            ),
            asset("assets/audio/footstep_01.wav", AssetKind.AUDIO, 96_044),
            asset("assets/audio/ambient_wind.ogg", AssetKind.AUDIO, 1_204_551),
            asset(
                "assets/materials/ground.ma3dmat",
                AssetKind.UNKNOWN,
                3_412,
                dependencies =
                    listOf(
                        "assets/textures/ground_albedo.png",
                        "assets/textures/ground_normal.png",
                    ),
            ),
            asset(
                "assets/materials/player.ma3dmat",
                AssetKind.UNKNOWN,
                4_096,
                dependencies = listOf("assets/textures/crate_albedo.png"),
            ),
            asset(
                "assets/materials/crate.ma3dmat",
                AssetKind.UNKNOWN,
                2_980,
                dependencies = listOf("assets/textures/crate_albedo.png"),
                dirty = true,
            ),
            asset(
                "assets/scenes/demo_level.ma3dscene",
                AssetKind.SCENE,
                48_220,
                dependencies =
                    listOf(
                        "assets/prefabs/crate_stack.ma3dprefab",
                        "assets/prefabs/checkpoint.ma3dprefab",
                        "assets/scripts/player_controller.rot",
                    ),
            ),
            asset("assets/scenes/menu.ma3dscene", AssetKind.SCENE, 12_004),
            asset("assets/scripts/player_controller.rot", AssetKind.SCRIPT, 8_731),
            asset("assets/scripts/checkpoint.rot", AssetKind.SCRIPT, 3_205),
            asset("assets/scripts/pickup.rot", AssetKind.SCRIPT, 2_640),
            asset(
                "assets/prefabs/crate_stack.ma3dprefab",
                AssetKind.PREFAB,
                5_512,
                dependencies =
                    listOf(
                        "assets/models/crate.ma3dmesh",
                        "assets/materials/crate.ma3dmat",
                    ),
            ),
            asset(
                "assets/prefabs/checkpoint.ma3dprefab",
                AssetKind.PREFAB,
                4_208,
                dependencies = listOf("assets/scripts/checkpoint.rot"),
            ),
            asset("assets/fonts/ui_font.ttf", AssetKind.FONT, 212_480),
            asset("assets/animations/player_walk.anim", AssetKind.ANIMATION, 88_120),
        )
    }

    /**
     * Attaches real components to demo entities so the deep inspector
     * edits the selected entity (Sun is a Light, Player renders and runs
     * a Rotlang script, crates are rigid bodies, …).
     */
    public fun seedEntityComponents(
        session: EditorSession,
        store: EntityComponentStore,
    ) {
        fun attach(
            nodeName: String,
            componentName: String,
            values: Map<String, PropertyValue> = emptyMap(),
        ) = attachComponent(session, store, nodeName, componentName, values)

        attach(
            "Sun",
            "Light",
            mapOf(
                "intensity" to PropertyValue.FloatValue(2.5),
                "color" to PropertyValue.ColorValue(0xFFE3B3),
            ),
        )
        attach(
            "SkyLight",
            "Light",
            mapOf("intensity" to PropertyValue.FloatValue(0.6)),
        )
        attach(
            "MainCamera",
            "Camera",
            mapOf("fovDegrees" to PropertyValue.FloatValue(55.0)),
        )
        attach(
            "Ground",
            "MeshRenderer",
            mapOf(
                "material" to PropertyValue.AssetRefValue("assets/materials/ground.ma3dmat"),
                "roughness" to PropertyValue.FloatValue(0.9),
            ),
        )
        attach(
            "Ground",
            "Collider",
            mapOf(
                "size" to PropertyValue.Vec3Value(24f, 1f, 24f),
            ),
        )
        attach(
            "Player",
            "MeshRenderer",
            mapOf(
                "mesh" to PropertyValue.AssetRefValue("assets/models/player.ma3dmesh"),
                "material" to PropertyValue.AssetRefValue("assets/materials/player.ma3dmat"),
                "roughness" to PropertyValue.FloatValue(0.42),
            ),
        )
        attach(
            "Player",
            "Script",
            mapOf(
                "source" to PropertyValue.AssetRefValue("assets/scripts/player_controller.rot"),
                "target" to PropertyValue.StringValue("Root/Gameplay/Checkpoint"),
                "speed" to PropertyValue.FloatValue(5.5),
                "health" to PropertyValue.IntValue(120),
            ),
        )
        attach(
            "Player",
            "Collider",
            mapOf("shape" to PropertyValue.EnumValue("Capsule")),
        )
        attach(
            "Player",
            "Animation",
            mapOf(
                "clip" to PropertyValue.AssetRefValue("assets/animations/player_walk.anim"),
            ),
        )
        seedPropComponents(session, store)
        attach(
            "Checkpoint",
            "Script",
            mapOf(
                "source" to PropertyValue.AssetRefValue("assets/scripts/checkpoint.rot"),
            ),
        )
        attach(
            "Checkpoint",
            "Collider",
            mapOf("isTrigger" to PropertyValue.BoolValue(true)),
        )
        attach(
            "Pickup_Health",
            "Script",
            mapOf(
                "source" to PropertyValue.AssetRefValue("assets/scripts/pickup.rot"),
                "health" to PropertyValue.IntValue(25),
            ),
        )
        attach(
            "Trigger_Intro",
            "Collider",
            mapOf(
                "isTrigger" to PropertyValue.BoolValue(true),
                "size" to PropertyValue.Vec3Value(5f, 2.4f, 1.2f),
            ),
        )
    }

    private fun attachComponent(
        session: EditorSession,
        store: EntityComponentStore,
        nodeName: String,
        componentName: String,
        values: Map<String, PropertyValue> = emptyMap(),
    ) {
        val target = session.scene.root.findByName(nodeName) ?: return
        val schema = ComponentSchemas.byName(componentName) ?: return
        store.attach(target, schema.defaultData())
        for ((field, value) in values) {
            store.setProperty(target, componentName, field, value)
        }
    }

    /** Crates and barrels: mesh, rigid body and collider per prop. */
    private fun seedPropComponents(
        session: EditorSession,
        store: EntityComponentStore,
    ) {
        for ((crate, mass) in listOf("Crate_A" to 4.0, "Crate_B" to 4.0, "Crate_C" to 2.5)) {
            attachComponent(
                session,
                store,
                crate,
                "MeshRenderer",
                mapOf(
                    "mesh" to PropertyValue.AssetRefValue("assets/models/crate.ma3dmesh"),
                    "material" to PropertyValue.AssetRefValue("assets/materials/crate.ma3dmat"),
                    "roughness" to PropertyValue.FloatValue(0.7),
                ),
            )
            attachComponent(
                session,
                store,
                crate,
                "RigidBody",
                mapOf("mass" to PropertyValue.FloatValue(mass)),
            )
            attachComponent(session, store, crate, "Collider")
        }
        for (barrel in listOf("Barrel", "Barrel_2")) {
            attachComponent(
                session,
                store,
                barrel,
                "MeshRenderer",
                mapOf(
                    "mesh" to PropertyValue.AssetRefValue("assets/models/barrel.ma3dmesh"),
                    "roughness" to PropertyValue.FloatValue(0.35),
                    "metallic" to PropertyValue.FloatValue(0.8),
                ),
            )
            attachComponent(
                session,
                store,
                barrel,
                "RigidBody",
                mapOf("mass" to PropertyValue.FloatValue(12.0)),
            )
            attachComponent(
                session,
                store,
                barrel,
                "Collider",
                mapOf("shape" to PropertyValue.EnumValue("Capsule")),
            )
        }
    }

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
