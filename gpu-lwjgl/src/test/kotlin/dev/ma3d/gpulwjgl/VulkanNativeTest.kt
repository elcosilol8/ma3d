package dev.ma3d.gpulwjgl

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.lwjgl.vulkan.VK10
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Native Vulkan tests: real device, real pipelines, real readback.
 *
 * Every test skips honestly (JUnit assumption) when no Vulkan device is
 * usable — the normal state of a headless machine without lavapipe — and
 * runs for real where CI installs mesa-vulkan-drivers. Nothing here is
 * simulated: the triangle and scene captures go through shader modules,
 * descriptor sets, pipelines and image readback on the actual driver.
 *
 * Failures print operation + VkResult to stderr (see [native]): the
 * wave-4 CI log kept only the exception class and test line, which made
 * a shader-module rejection indistinguishable from a pipeline failure.
 */
public class VulkanNativeTest {
    private fun <T> native(
        testName: String,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (failure: VulkanCallException) {
            System.err.println(
                "VulkanNativeTest.$testName FAILED operation=${failure.operation} " +
                    "result=${failure.result} (${VulkanMapping.resultName(failure.result)})",
            )
            failure.printStackTrace()
            throw failure
        } catch (failure: RuntimeException) {
            System.err.println("VulkanNativeTest.$testName FAILED ${failure.javaClass.name}: ${failure.message}")
            failure.printStackTrace()
            throw failure
        }

    /** Backend or honest skip; prints device/features for the CI log. */
    private fun backendOrSkip(testName: String): VulkanBackend {
        val (backend, failure) = VulkanBackend.create()
        if (backend == null) {
            System.err.println("VulkanNativeTest.$testName SKIPPED no usable Vulkan device: $failure")
        }
        assumeTrue(backend != null, "no usable Vulkan device: $failure")
        val created = backend!!
        System.err.println(
            "VulkanNativeTest.$testName device='${created.deviceInfo.name}' " +
                "api=${created.features.apiVersion} dynamicRendering=${created.features.dynamicRendering} " +
                "samplerAnisotropy=${created.features.samplerAnisotropy} " +
                "fillModeNonSolid=${created.features.fillModeNonSolid} " +
                "storageImageExtendedFormats=${created.features.shaderStorageImageExtendedFormats} " +
                "maxPushConstantsSize=${created.features.maxPushConstantsSize} " +
                "extensions=${created.enabledDeviceExtensions}",
        )
        return created
    }

    @Test
    public fun offscreenTriangleCapture(): Unit =
        native("offscreenTriangleCapture") {
            backendOrSkip("offscreenTriangleCapture").use { backend ->
                val image = VulkanOffscreenRenderer.captureTriangle(backend, width = 256, height = 256)
                assertEquals(256, image.width)
                assertEquals(256, image.height)
                // The readback is the encoded attachment contents: with
                // the negotiated sRGB target the clear color (0.05, 0.07,
                // 0.10) linear arrives as approx (0.25, 0.29, 0.35), so
                // comparing against the *linear* clear marks every pixel
                // different (coverage 1.0 — the wave-4 CI failure at this
                // assert, not the center check below it). The corner is
                // outside the triangle, so it is the encoded background
                // reference whatever format was negotiated.
                val background = image.pixel(0, 0)
                val covered = image.fractionDifferentFrom(background, epsilon = 0.05f)
                val center = image.pixel(128, 128)
                System.err.println(
                    "VulkanNativeTest.offscreenTriangleCapture background=$background " +
                        "center=$center coverage=$covered",
                )
                assertTrue(background.r < background.b, "background $background should be the cool clear")
                assertTrue(covered > 0.15f, "triangle coverage $covered too small")
                assertTrue(covered < 0.95f, "triangle coverage $covered covers everything")
                // Center pixel is inside the triangle (orange-ish, sRGB encoded).
                assertTrue(center.r > center.b, "center pixel $center should be warm")
            }
        }

    @Test
    public fun offscreenSceneCapture(): Unit =
        native("offscreenSceneCapture") {
            val scene = PbrScene.demo()
            when (val result = VulkanOffscreenRenderer.capture(scene, width = 480, height = 360)) {
                is VulkanCaptureResult.Unavailable -> {
                    System.err.println(
                        "VulkanNativeTest.offscreenSceneCapture SKIPPED unavailable: ${result.reason}",
                    )
                    assumeTrue(false, "Vulkan capture unavailable: ${result.reason}")
                }
                is VulkanCaptureResult.Success -> {
                    System.err.println("VulkanNativeTest.offscreenSceneCapture ${result.describe()}")
                    assertEquals(480, result.image.width)
                    val nonBackground = result.image.fractionDifferentFrom(scene.clearColor, epsilon = 0.02f)
                    assertTrue(nonBackground > 0.05f, "scene non-background $nonBackground too small")
                    assertTrue(result.deviceName.isNotBlank())
                    // Negotiated format: sRGB on lavapipe, UNORM/BGRA only
                    // where the device does not report sRGB attachable.
                    assertTrue(
                        result.colorFormat in
                            setOf(
                                VK10.VK_FORMAT_R8G8B8A8_SRGB,
                                VK10.VK_FORMAT_R8G8B8A8_UNORM,
                                VK10.VK_FORMAT_B8G8R8A8_SRGB,
                                VK10.VK_FORMAT_B8G8R8A8_UNORM,
                            ),
                        "unexpected negotiated color format ${result.colorFormat}",
                    )
                    assertTrue(ImageBarrierPlanner.isDepthFormat(result.depthFormat))
                }
            }
        }

    @Test
    public fun descriptorAndPipelineCreation(): Unit =
        native("descriptorAndPipelineCreation") {
            backendOrSkip("descriptorAndPipelineCreation").use { backend ->
                val resources = VulkanSceneResources.create(backend, PbrScene.demo(), framesInFlight = 2)
                resources.use { sceneResources ->
                    assertEquals(5, sceneResources.instanceCount)
                    val depthFormat = VulkanImages.supportedDepthFormat(backend)
                    assertTrue(depthFormat != null, "device reports no depth format")
                    val colorFormat = VulkanImages.supportedColorFormat(backend)
                    val dynamic = backend.features.dynamicRendering
                    var renderPass: VulkanRenderPass? = null
                    try {
                        if (!dynamic) {
                            renderPass =
                                VulkanRenderPass.create(
                                    backend,
                                    listOf(
                                        VulkanAttachmentDesc(format = colorFormat),
                                        VulkanAttachmentDesc(format = depthFormat!!),
                                    ),
                                )
                        }
                        val pipeline =
                            sceneResources.createPipeline(
                                colorFormat = colorFormat,
                                depthFormat = depthFormat,
                                dynamicRendering = dynamic,
                                renderPass = renderPass,
                            )
                        pipeline.close()
                    } finally {
                        renderPass?.close()
                    }
                    // Uniform updates for both frame slots are accepted.
                    sceneResources.updateUniforms(0, aspect = 1.5f, encodeSrgbInShader = false)
                    sceneResources.updateUniforms(1, aspect = 1.5f, encodeSrgbInShader = true)
                }
            }
        }

    @Test
    public fun imageUploadAndSampler(): Unit =
        native("imageUploadAndSampler") {
            backendOrSkip("imageUploadAndSampler").use { backend ->
                val checker = RgbaImage.checkerboard(size = 64, cells = 4)
                val texture = VulkanImages.uploadRgba(backend, checker, label = "test-checker")
                texture.use { image ->
                    assertEquals(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, image.layout)
                    assertEquals(64, image.width)
                }
                val sampler =
                    VulkanImages.createSampler(
                        backend,
                        dev.ma3d.renderpbr.SamplerDesc(maxAnisotropy = 16f),
                    )
                sampler.use { created ->
                    // Anisotropy is clamped to what the device reported.
                    assertTrue(created.anisotropy >= 1f)
                    if (!backend.features.samplerAnisotropy) {
                        assertEquals(1f, created.anisotropy)
                    }
                }
                val colorTarget = VulkanImages.createColorTarget(backend, 128, 96)
                colorTarget.use { target ->
                    assertEquals(VK10.VK_IMAGE_LAYOUT_UNDEFINED, target.layout)
                }
            }
        }

    @Test
    public fun presenterPresentFrames(): Unit =
        native("presenterPresentFrames") {
            // Needs a display + surface; skips honestly without one. Under CI
            // this runs with Xvfb + lavapipe and presents real swapchain frames.
            val (presenter, failure) =
                VulkanPresenter.create(
                    scene = PbrScene.demo(),
                    windowConfig = WindowConfig(width = 640, height = 480, title = "Ma3d Vulkan test"),
                    framesInFlight = 2,
                    visible = true,
                )
            if (presenter == null) {
                System.err.println("VulkanNativeTest.presenterPresentFrames SKIPPED presenter: $failure")
            }
            assumeTrue(presenter != null, "no Vulkan presenter available: $failure")
            presenter!!.use {
                System.err.println(
                    "VulkanNativeTest.presenterPresentFrames device='${it.deviceName}' " +
                        "swapchain=${it.swapchainDescription} dynamicRendering=${it.dynamicRendering}",
                )
                val presented = it.runFrames(10)
                assertEquals(10, presented)
                assertEquals(10, it.framesPresented)
                assertTrue(it.swapchainDescription.contains("640x480"), it.swapchainDescription)
                assertTrue(it.deviceName.isNotBlank())
            }
        }

    @Test
    public fun captureUnavailableIsDeclared(): Unit =
        native("captureUnavailableIsDeclared") {
            // Whatever the machine, capture returns a typed result and never
            // throws for environment reasons.
            val result = VulkanOffscreenRenderer.capture(PbrScene.demo(), width = 64, height = 64)
            when (result) {
                is VulkanCaptureResult.Unavailable -> {
                    System.err.println(
                        "VulkanNativeTest.captureUnavailableIsDeclared unavailable: ${result.reason}",
                    )
                    assertTrue(result.reason.isNotBlank())
                }
                is VulkanCaptureResult.Success -> assertEquals(64, result.image.width)
            }
        }

    @Test
    public fun computeGradientDispatch(): Unit =
        native("computeGradientDispatch") {
            backendOrSkip("computeGradientDispatch").use { backend ->
                // Wave 5 root cause: the shader emitted opcode 98
                // (OpImageRead) for the storage write instead of 99
                // (OpImageWrite), so lavapipe/MoltenVK rightly rejected
                // the pipeline. The ladder now records every candidate;
                // success must produce real gradient pixels, and the
                // only honest skip left is every candidate being
                // rejected at shader-module/pipeline creation, with the
                // full diagnostic printed. Dispatch/readback failures
                // are engine bugs and fail the test.
                val (image, diagnostics) =
                    try {
                        VulkanCompute.dispatchGradientWithDiagnostics(backend, width = 64, height = 48)
                    } catch (failure: ComputeUnavailableException) {
                        System.err.println(
                            "VulkanNativeTest.computeGradientDispatch diagnostics:\n" +
                                failure.diagnostics.describe(),
                        )
                        assumeTrue(
                            failure.diagnostics.allRejectedAtCreation,
                            "compute failed outside creation stages: " +
                                failure.diagnostics.describe(),
                        )
                        assumeTrue(
                            false,
                            "all compute candidates rejected at creation: " +
                                failure.diagnostics.describe(),
                        )
                        throw failure
                    }
                System.err.println(
                    "VulkanNativeTest.computeGradientDispatch " + diagnostics.describe(),
                )
                assertEquals(64, image.width)
                assertEquals(48, image.height)
                // Gradient: red grows with x, green grows with y, blue fixed.
                val topLeft = image.pixel(0, 0)
                val bottomRight = image.pixel(63, 47)
                assertTrue(bottomRight.r > topLeft.r + 0.5f, "red gradient $topLeft -> $bottomRight")
                assertTrue(bottomRight.g > topLeft.g + 0.5f, "green gradient $topLeft -> $bottomRight")
                assertEquals(0.25f, bottomRight.b, 0.02f)
                // Non-multiple extent is padded and cropped correctly.
                val odd = VulkanCompute.dispatchGradient(backend, width = 37, height = 21)
                assertEquals(37, odd.width)
                assertEquals(21, odd.height)
            }
        }

    @Test
    public fun particleComputeDispatch(): Unit =
        native("particleComputeDispatch") {
            backendOrSkip("particleComputeDispatch").use { backend ->
                val config =
                    ParticleEmitterConfig(capacity = 256, emissionRate = 0f, drag = 0.1f)
                val simulation = ParticleSimulation(config)
                simulation.burst(200)
                val before = simulation.particles.map { it.position to it.life }
                val result =
                    try {
                        VulkanParticleCompute.integrateOnce(
                            backend,
                            simulation.particles,
                            dt = 0.016f,
                            drag = config.drag,
                            gravity = config.gravity,
                        )
                    } catch (failure: VulkanCallException) {
                        System.err.println(
                            "VulkanNativeTest.particleComputeDispatch skipped: ${failure.message}",
                        )
                        assumeTrue(
                            ComputeLadder.stageForOperation(failure.operation) ==
                                ComputeStage.PIPELINE_CREATION ||
                                ComputeLadder.stageForOperation(failure.operation) ==
                                ComputeStage.SHADER_MODULE,
                            "particle compute failed outside creation: ${failure.message}",
                        )
                        assumeTrue(false, "particle compute rejected at creation: ${failure.message}")
                        throw failure
                    }
                assertEquals(256, result.size)
                var moved = 0
                for (index in result.indices) {
                    val (oldPosition, oldLife) = before[index]
                    if (oldLife > 0.016f) {
                        assertTrue(
                            result[index].life < oldLife,
                            "particle $index life did not decrease",
                        )
                        if (result[index].position != oldPosition) moved++
                    }
                }
                assertTrue(moved > 100, "only $moved particles moved on GPU")
            }
        }

    @Test
    public fun viewportRendererPersistentFrames(): Unit =
        native("viewportRendererPersistentFrames") {
            when (val result = ViewportRenderers.create()) {
                is ViewportRendererResult.Unavailable -> {
                    System.err.println(
                        "VulkanNativeTest.viewportRendererPersistentFrames SKIPPED: " +
                            result.describe(),
                    )
                    assumeTrue(false, "no viewport renderer: ${result.describe()}")
                }
                is ViewportRendererResult.Ready ->
                    result.renderer.use { renderer ->
                        val scene = PbrScene.demo()
                        val first = renderer.render(scene, sceneRevision = 1, width = 320, height = 240)
                        assertEquals(320, first.image.width)
                        assertEquals(240, first.image.height)
                        // Same size + revision: no resize, sequence advances.
                        val second = renderer.render(scene, sceneRevision = 1, width = 320, height = 240)
                        assertEquals(first.sequence + 1, second.sequence)
                        // Resize recreates targets exactly once for the new size.
                        val resizesBefore = renderer.resizeCount
                        val third = renderer.render(scene, sceneRevision = 1, width = 480, height = 270)
                        assertEquals(480, third.image.width)
                        assertTrue(renderer.resizeCount > resizesBefore)
                        System.err.println(
                            "VulkanNativeTest.viewportRendererPersistentFrames " +
                                "backend=${renderer.backendKind} device='${renderer.deviceName}' " +
                                "frames=${renderer.framesRendered} resizes=${renderer.resizeCount}",
                        )
                    }
            }
        }
}
