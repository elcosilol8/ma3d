package dev.ma3d.sample.slice

import dev.ma3d.audio.AudioClip
import dev.ma3d.audio.Mixer
import dev.ma3d.audio.Spatializer
import dev.ma3d.bench.FrameTimes
import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.editor.EditorSession
import dev.ma3d.gameplay.HudModel
import dev.ma3d.gameplay.LocomotionAnimator
import dev.ma3d.gameplay.Pickup
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.physics.CharacterController
import dev.ma3d.physics.CharacterInput
import dev.ma3d.physics.CharacterTuning
import dev.ma3d.physics.PhysicsWorld
import dev.ma3d.physics.Plane
import dev.ma3d.renderpbr.DemoScenes
import dev.ma3d.renderpbr.RenderSettings
import dev.ma3d.renderpbr.SoftwarePbrRenderer
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ReloadResult
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs

/**
 * Ma3d vertical slice (Phase 1): one deterministic headless run that wires
 * together the software PBR renderer, the capsule character controller,
 * a real Rotlang script with hot reload, the editor session model,
 * gameplay models, spatial audio mixing and frame-time reporting.
 *
 * Honest limits: rendering is a CPU raycast reference (no GPU in the VM),
 * the editor flow runs at the command/model layer (no GUI), and input is
 * scripted. Everything printed is reproducible: same code, same numbers.
 */
public data class SliceReport(
    public val ticks: Int,
    public val characterEnd: Vec3,
    public val pickups: Long,
    public val hudScore: Long,
    public val hotReloadPreserved: List<String>,
    public val speedBeforeReload: Double,
    public val speedAfterReload: Double,
    public val frameHash: String,
    public val frameMeanLuminance: Float,
    public val editorRoundTripExact: Boolean,
    public val audioPeak: Float,
    public val frameP95Millis: Double,
    public val animState: String,
)

public fun scriptSource(walkSpeed: Double): String =
    """
    let walkSpeed = $walkSpeed
    let spinSpeed = 120.0
    var pickupAngle = 0.0
    var pickups = 0
    var hudScore = 0
    fn speed() -> Float { return walkSpeed }
    fn tickPickup(dt: Float, touching: Bool) -> Float {
        pickupAngle = (pickupAngle + spinSpeed * dt) % 360.0
        if (touching) {
            pickups += 1
            hudScore += 100
            emitPickup(pickups)
        }
        return pickupAngle
    }
    fn hud() -> Int { return hudScore }
    """.trimIndent()

private fun floatValue(result: VmResult): Double =
    when (result) {
        is VmResult.Ok -> (result.value as RotValue.FloatValue).value
        is VmResult.Err -> error("script call failed: ${result.error.message}")
    }

private fun longValue(result: VmResult): Long =
    when (result) {
        is VmResult.Ok -> (result.value as RotValue.IntValue).value
        is VmResult.Err -> error("script call failed: ${result.error.message}")
    }

/** Runs the whole slice; optionally writes PNG frames into [frameDir]. */
public fun runSlice(
    frameDir: Path? = null,
    ticks: Int = 600,
): SliceReport {
    val pickupEvents = mutableListOf<Long>()
    val host = HostRegistry()
    host.register(
        HostSignature("emitPickup", listOf(HostParameter("count", "Int")), "Unit"),
    ) { args ->
        pickupEvents += (args[0] as RotValue.IntValue).value
        RotValue.UnitValue
    }
    val script = ScriptModule(host)
    check(script.load(scriptSource(3.0)) is LoadResult.Ok) { "slice script failed to load" }
    val speedBefore = floatValue(script.call("speed"))

    val world = PhysicsWorld()
    world.addStaticPlane(Plane(Vec3.UP, 0f), restitution = 0f, friction = 1f)
    var character =
        CharacterController(
            position = Vec3(0f, 0.1f, 0f),
            tuning = CharacterTuning(walkSpeed = speedBefore.toFloat()),
        )
    val pickup = Pickup(position = Vec3(0f, 1f, -6f), radius = 1.2f)
    val hud = HudModel()
    val animator = LocomotionAnimator()
    val recorder = FrameTimes(budgetMillis = 16.7)
    val dt = 1f / 60f
    var preserved: List<String> = emptyList()
    var speedAfter = speedBefore
    var collected = false

    for (tick in 0 until ticks) {
        val started = System.nanoTime()
        if (tick == ticks / 2) {
            // Hot reload mid-run: tuning changes, var state must survive.
            val result = script.reloadIfChanged(scriptSource(6.0))
            check(result is ReloadResult.Reloaded) { "hot reload failed: $result" }
            preserved = result.preservedGlobals
            speedAfter = floatValue(script.call("speed"))
        }
        // Script tuning drives the controller: on hot reload the controller
        // is rebuilt with the new walk speed at the same position (velocity
        // resets; ground acceleration reconverges within a few ticks).
        val speed = floatValue(script.call("speed")).toFloat()
        if (speed != character.tuning.walkSpeed) {
            character =
                CharacterController(
                    character.position,
                    CharacterTuning(walkSpeed = speed),
                )
        }
        character.step(CharacterInput(move = Vec2(0f, 1f), yawRadians = 0f), world)
        world.step()
        val touching =
            !collected &&
                (character.position + Vec3(0f, 1f, 0f) - pickup.position).length() <= pickup.radius
        floatValue(
            script.call(
                "tickPickup",
                listOf(RotValue.FloatValue(dt.toDouble()), RotValue.BoolValue(touching)),
            ),
        )
        if (touching) {
            collected = pickup.tryCollect(character.position + Vec3(0f, 1f, 0f))
            hud.addScore(100)
            hud.showMessage("Pickup!", 2f)
        }
        pickup.update(dt)
        hud.update(dt)
        animator.update(character.horizontalSpeed(), character.isGrounded, dt)
        recorder.record((System.nanoTime() - started) / 1_000_000.0)
    }
    check(pickupEvents.isNotEmpty()) { "character never reached the pickup" }

    // Render three deterministic frames of the PBR showcase.
    val renderer = SoftwarePbrRenderer()
    val scene = DemoScenes.materialShowcase()
    val camera = DemoScenes.showcaseCamera()
    var frameHash = ""
    var luminance = 0f
    for (frame in 0 until 3) {
        val image =
            renderer.render(
                scene,
                camera,
                width = 160,
                height = 90,
                settings = RenderSettings(samplesPerPixel = 2, seed = 42L + frame),
            )
        check(image.allFinite()) { "non-finite pixel in slice frame $frame" }
        frameHash = image.hashHex()
        luminance = image.meanLuminance()
        if (frameDir != null) {
            Files.createDirectories(frameDir)
            image.writePng(frameDir.resolve("slice-frame-$frame.png").toFile())
        }
    }

    // Editor flow at the command layer: select, move, play, mutate, stop,
    // save, reload, compare byte-for-byte.
    val editorScene = Scene("SliceScene")
    val hero = SceneNode("Hero", Transform(position = character.position))
    val coin = SceneNode("Coin", Transform(position = pickup.position))
    editorScene.root.addChild(hero)
    editorScene.root.addChild(coin)
    val session = EditorSession()
    session.openProject("vertical-slice", editorScene)
    session.select(hero)
    session.moveSelected(Vec3(0.5f, 0f, 0f))
    session.undo()
    session.redo()
    val savedBeforePlay = session.saveSceneText()
    session.play()
    hero.localTransform = Transform(position = Vec3(99f, 99f, 99f))
    session.stop()
    val restored = session.saveSceneText()
    val reloaded = EditorSession()
    reloaded.loadSceneText(restored)
    val roundTripExact =
        restored == savedBeforePlay &&
            reloaded.saveSceneText() == restored

    // Spatial audio: pickup chime mixed to stereo, peak reported.
    val chime = AudioClip.sine(frequencyHz = 880.0, seconds = 0.25)
    val placement =
        Spatializer.gainFor(
            source = pickup.position,
            listener = character.position,
            listenerRight = Vec3(1f, 0f, 0f),
        )
    val mixer = Mixer(sampleRate = chime.sampleRate)
    mixer.add(chime, gain = placement.gain, pan = placement.pan)
    val mix = mixer.render(chime.samples.size)
    val peak = mix.maxOfOrNull { abs(it) } ?: 0f

    return SliceReport(
        ticks = ticks,
        characterEnd = character.position,
        pickups = (script.global("pickups") as RotValue.IntValue).value,
        hudScore = longValue(script.call("hud")),
        hotReloadPreserved = preserved,
        speedBeforeReload = speedBefore,
        speedAfterReload = speedAfter,
        frameHash = frameHash,
        frameMeanLuminance = luminance,
        editorRoundTripExact = roundTripExact,
        audioPeak = peak,
        frameP95Millis = recorder.p95(),
        animState = animator.state.name,
    )
}

public fun main(args: Array<String>) {
    val frameDir = args.firstOrNull()?.let { Path.of(it) }
    val report = runSlice(frameDir)
    println("ma3d vertical slice (software PBR reference, headless)")
    println("ticks=${report.ticks} characterEnd=${report.characterEnd}")
    println("pickups=${report.pickups} hudScore=${report.hudScore} anim=${report.animState}")
    println(
        "hotReload speed ${report.speedBeforeReload} -> ${report.speedAfterReload} " +
            "preserved=${report.hotReloadPreserved}",
    )
    println("frameHash=${report.frameHash} meanLuminance=${report.frameMeanLuminance}")
    println("editorRoundTripExact=${report.editorRoundTripExact}")
    println("audioPeak=${report.audioPeak} frameP95Millis=${report.frameP95Millis}")
}
