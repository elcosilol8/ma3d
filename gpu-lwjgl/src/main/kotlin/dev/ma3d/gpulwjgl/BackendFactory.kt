package dev.ma3d.gpulwjgl

import java.io.File

/**
 * Backend selection: probe first, then bring up what the machine supports,
 * with the fallback chain declared in the result instead of hidden.
 *
 * Today the presenting/offscreen renderer is OpenGL; Vulkan bring-up
 * (instance/device/queues/command submission) is available when preferred
 * or when GL is missing, and the software fallback is reported as such so
 * callers route to the render-pbr CPU executor instead of pretending.
 */
public data class BackendSelection(
    public val report: ProbeReport,
    public val glBackend: GlBackend?,
    public val vulkanBackend: VulkanBackend?,
    public val failure: String?,
) : AutoCloseable {
    public val kind: BackendKind
        get() =
            when {
                glBackend != null -> BackendKind.OPENGL
                vulkanBackend != null -> BackendKind.VULKAN
                else -> BackendKind.SOFTWARE_FALLBACK
            }

    override fun close() {
        glBackend?.close()
        vulkanBackend?.close()
    }
}

public object BackendFactory {
    /**
     * Probes and creates the recommended backend. With [preferVulkan] a
     * usable Vulkan device wins; if its bring-up still fails, GL is tried
     * next and the failure is reported. Never throws for environment
     * reasons.
     */
    public fun create(
        preferVulkan: Boolean = false,
        platform: NativePlatform = NativePlatform.detect(),
    ): BackendSelection {
        val report = GpuProbe.probe(platform = platform, preferVulkan = preferVulkan)
        val failures = mutableListOf<String>()
        val order =
            if (preferVulkan) {
                listOf(BackendKind.VULKAN, BackendKind.OPENGL)
            } else {
                listOf(BackendKind.OPENGL, BackendKind.VULKAN)
            }
        for (kind in order) {
            when (kind) {
                BackendKind.OPENGL -> {
                    if (report.gl == null || !report.gl.meetsBaseline) {
                        failures.add("opengl: ${report.glFailure ?: "below 3.3 baseline"}")
                        continue
                    }
                    val (backend, failure) = GlBackend.createHidden()
                    if (backend != null) {
                        return BackendSelection(report, backend, null, failures.joinToString("; ").ifEmpty { null })
                    }
                    failures.add("opengl: $failure")
                }
                BackendKind.VULKAN -> {
                    if (report.vulkan == null || report.vulkan.usableDevices.isEmpty()) {
                        failures.add("vulkan: ${report.vulkanFailure ?: "no usable device"}")
                        continue
                    }
                    val (backend, failure) = VulkanBackend.create()
                    if (backend != null) {
                        return BackendSelection(report, null, backend, failures.joinToString("; ").ifEmpty { null })
                    }
                    failures.add("vulkan: $failure")
                }
                BackendKind.SOFTWARE_FALLBACK -> Unit
            }
        }
        return BackendSelection(report, null, null, failures.joinToString("; "))
    }
}

/**
 * Capture entry point used by the `captureOffscreen` Gradle task and CI:
 * renders the demo PBR scene offscreen and writes a PNG. When no GL
 * context can be created (headless runner without Xvfb/GPU), it writes a
 * `<name>.fallback.txt` report with the probe result and still exits 0,
 * so CI distinguishes "no GPU here" from "renderer broken". A render that
 * starts but fails exits non-zero.
 *
 * Usage: CaptureMain [output.png] [width] [height] [samples]
 */
public fun main(args: Array<String>) {
    val output = File(args.getOrNull(0) ?: "captures/gpu-lwjgl-demo.png")
    val width = args.getOrNull(1)?.toIntOrNull() ?: 960
    val height = args.getOrNull(2)?.toIntOrNull() ?: 720
    val samples = args.getOrNull(3)?.toIntOrNull() ?: 4

    val report = GpuProbe.probe()
    println(report.describe())

    val (image, failure) = OffscreenRenderer.capture(PbrScene.demo(), width, height, samples)
    if (image == null) {
        val fallback = File(output.path.removeSuffix(".png") + ".fallback.txt")
        fallback.parentFile?.mkdirs()
        fallback.writeText(
            "gpu-lwjgl offscreen capture unavailable\n" +
                "reason: $failure\n\n" +
                report.describe() + "\n",
        )
        println("capture unavailable: $failure")
        println("fallback report written to ${fallback.path}")
        return
    }
    image.writePng(output)
    val nonBackground = image.fractionDifferentFrom(PbrScene.demo().clearColor, epsilon = 0.02f)
    println(
        "wrote ${output.path} (${image.width}x${image.height}, fingerprint=${image.fingerprint()}, " +
            "non-background=${"%.3f".format(nonBackground)})",
    )
    check(nonBackground > 0.01f) { "capture looks blank: non-background fraction $nonBackground" }
}
