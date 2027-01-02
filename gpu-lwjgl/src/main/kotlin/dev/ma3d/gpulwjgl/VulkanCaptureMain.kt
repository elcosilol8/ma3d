package dev.ma3d.gpulwjgl

import java.io.File

/**
 * Vulkan capture entry point used by the `captureVulkan` Gradle task and
 * CI (lavapipe): renders the demo PBR scene offscreen through the Vulkan
 * pipeline and writes a PNG plus a machine-readable report. When no Vulkan
 * device exists it writes a `<name>.fallback.txt` and exits 0, matching
 * the GL capture contract; a render that starts but fails, or a blank
 * image, exits non-zero so CI cannot confuse "no GPU" with "broken".
 *
 * With `--present <frames>` it additionally opens a window and presents
 * that many frames through a real swapchain (needs a display; under CI
 * that means Xvfb + lavapipe), recording the outcome in the report. A
 * present failure there is reported but does not fail the capture, since
 * offscreen evidence is the primary artifact.
 *
 * With `--post` it additionally renders the full presenter frame
 * structure offscreen (wave 9: velocity prepass, VT streaming,
 * particles, CSM cache, object-aware TAA) for several frames and
 * writes `<name>-post.png` plus the wiring accounting into the
 * report; the present smoke then also enables VT + particles.
 *
 * Usage: VulkanCaptureMain [output.png] [width] [height] [--present frames] [--post]
 */
public fun main(args: Array<String>) {
    val positional = args.filter { !it.startsWith("--") }
    val presentFrames =
        args.indexOf("--present").takeIf { it >= 0 }?.let { args.getOrNull(it + 1)?.toIntOrNull() } ?: 0
    val postCapture = "--post" in args
    val output = File(positional.getOrNull(0) ?: "captures/gpu-lwjgl-vulkan.png")
    val width = positional.getOrNull(1)?.toIntOrNull() ?: 960
    val height = positional.getOrNull(2)?.toIntOrNull() ?: 720

    val report = GpuProbe.probe(attemptGl = false, attemptVulkan = true, preferVulkan = true)
    println(report.describe())

    val scene = PbrScene.demo()
    when (val result = VulkanOffscreenRenderer.capture(scene, width, height)) {
        is VulkanCaptureResult.Unavailable -> {
            val fallback = File(output.path.removeSuffix(".png") + ".fallback.txt")
            fallback.parentFile?.mkdirs()
            fallback.writeText(
                "gpu-lwjgl Vulkan capture unavailable\n" +
                    "reason: ${result.reason}\n\n" +
                    report.describe() + "\n",
            )
            println("vulkan capture unavailable: ${result.reason}")
            println("fallback report written to ${fallback.path}")
        }
        is VulkanCaptureResult.Success -> {
            result.image.writePng(output)
            val nonBackground = result.image.fractionDifferentFrom(scene.clearColor, epsilon = 0.02f)
            println(result.describe())
            println(
                "wrote ${output.path} (${result.image.width}x${result.image.height}, " +
                    "non-background=${"%.3f".format(nonBackground)})",
            )
            check(nonBackground > 0.01f) {
                "Vulkan capture looks blank: non-background fraction $nonBackground"
            }
            val reportFile = File(output.path.removeSuffix(".png") + ".report.txt")
            val lines = mutableListOf(result.describe(), "non-background=$nonBackground")
            if (postCapture) {
                lines.add(postSmoke(scene, output, width, height))
            }
            if (presentFrames > 0) {
                lines.add(presentSmoke(scene, presentFrames, postCapture))
            }
            reportFile.writeText(lines.joinToString("\n") + "\n")
            println("report written to ${reportFile.path}")
        }
    }
}

private fun postSmoke(
    scene: PbrScene,
    output: File,
    width: Int,
    height: Int,
): String {
    val (result, failure) =
        VulkanOffscreenPostCapture.capture(
            scene = scene,
            width = width,
            height = height,
            config =
                OffscreenPostConfig(
                    frames = 6,
                    particleConfig = ParticleEmitterConfig(capacity = 2048),
                    vtConfig = VtPresenterConfig.demo(),
                    sceneForFrame = { frame -> animatedDemoScene(scene, frame) },
                ),
        )
    if (result == null) {
        println("vulkan post capture unavailable: $failure")
        return "post: unavailable ($failure)"
    }
    val postOutput = File(output.path.removeSuffix(".png") + "-post.png")
    result.image.writePng(postOutput)
    val nonBackground = result.image.fractionDifferentFrom(scene.clearColor, epsilon = 0.02f)
    println(result.describe())
    println("wrote ${postOutput.path} (non-background=${"%.3f".format(nonBackground)})")
    check(nonBackground > 0.01f) { "Vulkan post capture looks blank" }
    return "post: ${result.describe()}\npost-non-background=$nonBackground"
}

/** Demo scene with the sphere/cube moving: real object velocity. */
private fun animatedDemoScene(
    base: PbrScene,
    frame: Int,
): PbrScene {
    val t = frame * 0.12f
    val moved =
        base.instances.mapIndexed { index, instance ->
            val model =
                when (index) {
                    0 ->
                        dev.ma3d.math
                            .Transform(
                                position = dev.ma3d.math.Vec3(-1.35f + t, 1.0f, 0f),
                            ).toMatrix()
                    1 ->
                        dev.ma3d.math
                            .Transform(
                                position = dev.ma3d.math.Vec3(1.25f, 0.75f, -0.3f),
                                rotation =
                                    dev.ma3d.math.Quat.axisAngle(
                                        dev.ma3d.math.Vec3.UP,
                                        0.6f + t,
                                    ),
                            ).toMatrix()
                    else -> instance.modelMatrix
                }
            PbrInstance(
                mesh = instance.mesh,
                material = instance.material,
                modelMatrix = model,
                albedoMap = instance.albedoMap,
                label = instance.label,
                velocityKind = instance.velocityKind,
                reactive = instance.reactive,
                dynamicCaster = instance.dynamicCaster,
                virtualMaterialId = instance.virtualMaterialId,
            )
        }
    return PbrScene(
        camera = base.camera,
        lights = base.lights,
        ambient = base.ambient,
        instances = moved,
        clearColor = base.clearColor,
        exposure = base.exposure,
        drawSky = base.drawSky,
        pointLights = base.pointLights,
        spotLights = base.spotLights,
    )
}

private fun presentSmoke(
    scene: PbrScene,
    frames: Int,
    withWiring: Boolean = false,
): String {
    val (presenter, failure) =
        VulkanPresenter.create(
            scene = scene,
            windowConfig = WindowConfig(width = 960, height = 720, title = "Ma3d Vulkan capture"),
            framesInFlight = 2,
            visible = true,
            particleConfig = if (withWiring) ParticleEmitterConfig(capacity = 2048) else null,
            vtConfig = if (withWiring) VtPresenterConfig.demo() else null,
        )
    if (presenter == null) {
        println("vulkan present smoke unavailable: $failure")
        return "present: unavailable ($failure)"
    }
    presenter.use {
        val presented = it.runFrames(frames)
        val summary = it.stats.summary()
        val line =
            "present: $presented/$frames frames on '${it.deviceName}' " +
                "swapchain=${it.swapchainDescription} dynamicRendering=${it.dynamicRendering} " +
                "recreates=${it.recreates} avgFrameMs=${"%.2f".format(summary.meanCpuMillis)} " +
                "velocityMode=${it.velocityMode} postActive=${it.postActive} " +
                "particlesActive=${it.particlesActive} vtActive=${it.vtActive}\n" +
                "present-velocity: ${it.velocityStatsDescribe()}\n" +
                "present-csm: ${it.csmStatsDescribe()}\n" +
                "present-vt: ${it.vtStatsDescribe()}\n" +
                "present-particles: ${it.particleStatsDescribe()}\n" +
                it.wiringReport()
        println(line)
        check(presented > 0) { "Vulkan present smoke presented no frames" }
        return line
    }
}
