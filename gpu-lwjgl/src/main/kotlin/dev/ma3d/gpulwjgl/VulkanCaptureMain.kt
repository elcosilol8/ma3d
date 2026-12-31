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
 * Usage: VulkanCaptureMain [output.png] [width] [height] [--present frames]
 */
public fun main(args: Array<String>) {
    val positional = args.filter { !it.startsWith("--") }
    val presentFrames =
        args.indexOf("--present").takeIf { it >= 0 }?.let { args.getOrNull(it + 1)?.toIntOrNull() } ?: 0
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
            if (presentFrames > 0) {
                lines.add(presentSmoke(scene, presentFrames))
            }
            reportFile.writeText(lines.joinToString("\n") + "\n")
            println("report written to ${reportFile.path}")
        }
    }
}

private fun presentSmoke(
    scene: PbrScene,
    frames: Int,
): String {
    val (presenter, failure) =
        VulkanPresenter.create(
            scene = scene,
            windowConfig = WindowConfig(width = 960, height = 720, title = "Ma3d Vulkan capture"),
            framesInFlight = 2,
            visible = true,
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
                "recreates=${it.recreates} avgFrameMs=${"%.2f".format(summary.meanCpuMillis)}"
        println(line)
        check(presented > 0) { "Vulkan present smoke presented no frames" }
        return line
    }
}
