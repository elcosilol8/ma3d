package dev.ma3d.gpulwjgl

import dev.ma3d.render.Color
import dev.ma3d.render.Mesh
import dev.ma3d.renderpbr.AttachmentDesc
import dev.ma3d.renderpbr.BufferDesc
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.DescriptorBinding
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.DescriptorSetLayout
import dev.ma3d.renderpbr.DescriptorWrite
import dev.ma3d.renderpbr.GpuCommand
import dev.ma3d.renderpbr.GpuCommandBuffer
import dev.ma3d.renderpbr.GpuFormat
import dev.ma3d.renderpbr.IndexType
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.RenderPassDesc
import dev.ma3d.renderpbr.SamplerDesc
import dev.ma3d.renderpbr.ShaderModuleDesc
import dev.ma3d.renderpbr.ShaderStage
import dev.ma3d.renderpbr.TextureDesc
import dev.ma3d.renderpbr.TextureUsage
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Real-driver tests. Every test first probes for a GL 3.3 context and
 * skips cleanly (assumeTrue) when the machine has no display/GPU, so the
 * suite is green on headless CI and meaningful under Xvfb/llvmpipe or a
 * real desktop. Nothing here mocks the driver.
 */
public class GlBackendTest {
    private fun backendOrSkip(): GlBackend {
        val (backend, failure) = GlBackend.createHidden()
        assumeTrue(backend != null, "no GL 3.3 context available: $failure")
        return backend!!
    }

    @Test
    public fun contextCapabilitiesAreReal() {
        val backend = backendOrSkip()
        backend.use {
            val caps = it.capabilities
            assertTrue(caps.version >= GlVersion.GL_3_3, "version ${caps.version}")
            assertTrue(caps.renderer.isNotBlank())
            assertTrue(caps.maxTextureSize >= 4096)
            assertTrue(caps.maxVertexAttribs >= 16)
            println("GL: ${caps.describe()}")
        }
    }

    @Test
    public fun bufferRoundTripAndLifecycle() {
        val backend = backendOrSkip()
        backend.use {
            val data = ByteArray(256) { index -> (index * 7 % 256).toByte() }
            val buffer =
                it.createBuffer(
                    BufferDesc(256, setOf(BufferUsage.UNIFORM), MemoryKind.HOST_COHERENT, "test-ubo"),
                    data,
                )
            assertEquals(data.toList(), it.readBuffer(buffer, 0, 256).toList())
            it.updateBuffer(buffer, 16, byteArrayOf(1, 2, 3, 4))
            assertEquals(listOf<Byte>(1, 2, 3, 4), it.readBuffer(buffer, 16, 4).toList())
            it.destroyBuffer(buffer)
            // Use-after-destroy is caught by the generational registry.
            assertFailsWith<IllegalArgumentException> { it.readBuffer(buffer, 0, 4) }
            assertFailsWith<IllegalArgumentException> { it.destroyBuffer(buffer) }
        }
    }

    @Test
    public fun textureAndSamplerCreation() {
        val backend = backendOrSkip()
        backend.use {
            val texture =
                it.createTexture(
                    TextureDesc(
                        width = 64,
                        height = 64,
                        format = GpuFormat.RGBA8_UNORM,
                        usage = setOf(TextureUsage.SAMPLED, TextureUsage.TRANSFER_DST),
                        mipLevels = TextureDesc.maxMipLevels(64, 64),
                        label = "test-albedo",
                    ),
                )
            it.uploadTextureImage(texture, RgbaImage.checkerboard(64, 8))
            it.generateMipmaps(texture)
            val sampler = it.createSampler(SamplerDesc(label = "test-sampler"))
            it.destroySampler(sampler)
            it.destroyTexture(texture)
            assertTrue(it.leakReport().isEmpty(), "leaks: ${it.leakReport()}")
        }
    }

    @Test
    public fun shaderCompileErrorsAreReported() {
        val backend = backendOrSkip()
        backend.use {
            val failure =
                assertFailsWith<GlShaderException> {
                    it.createShader(
                        ShaderModuleDesc(
                            stage = ShaderStage.FRAGMENT,
                            glslSource = "#version 330 core\nvoid main() { this is not glsl }",
                            label = "broken",
                        ),
                    )
                }
            assertTrue(failure.infoLog.isNotBlank())
            // SPIR-V-only modules are rejected with a declared reason.
            assertFailsWith<IllegalArgumentException> {
                it.createShader(
                    ShaderModuleDesc(
                        stage = ShaderStage.VERTEX,
                        spirvWords = intArrayOf(0x07230203),
                        label = "spirv-only",
                    ),
                )
            }
        }
    }

    @Test
    public fun offscreenDemoSceneRenders() {
        val backend = backendOrSkip()
        backend.use {
            OffscreenRenderer(it, width = 480, height = 360, sampleCount = 4).use { renderer ->
                val scene = PbrScene.demo()
                val image = renderer.render(scene)
                assertEquals(480, image.width)
                assertEquals(360, image.height)
                val nonBackground = image.fractionDifferentFrom(scene.clearColor, epsilon = 0.02f)
                println(
                    "offscreen demo: fingerprint=${image.fingerprint()} " +
                        "nonBackground=$nonBackground mean=${image.meanColor()}",
                )
                assertTrue(nonBackground > 0.15f, "scene should cover a good part of the frame: $nonBackground")
                val bounds = image.contentBounds(scene.clearColor, epsilon = 0.02f)
                assertNotNull(bounds)
                // Deterministic: same scene, same pixels.
                val again = renderer.render(scene)
                assertEquals(image.fingerprint(), again.fingerprint())
                val stats = renderer.stats()
                assertEquals(2, stats.sampleCount)
                assertTrue(stats.meanDrawCalls >= 0.0)
            }
        }
    }

    @Test
    public fun offscreenResizeAndSingleSample() {
        val backend = backendOrSkip()
        backend.use {
            OffscreenRenderer(it, width = 320, height = 240, sampleCount = 1).use { renderer ->
                val first = renderer.render(PbrScene.demo())
                assertEquals(320, first.width)
                renderer.resize(200, 200)
                val second = renderer.render(PbrScene.demo())
                assertEquals(200, second.width)
                assertEquals(200, second.height)
                assertTrue(second.fractionDifferentFrom(PbrScene.demo().clearColor, 0.02f) > 0.1f)
            }
        }
    }

    @Test
    @Suppress("LongMethod") // End-to-end scenario: setup + record + execute + readback.
    public fun commandBufferExecutionDrawsTriangle() {
        val backend = backendOrSkip()
        backend.use {
            val width = 256
            val height = 256
            val renderPass =
                it.createRenderPass(
                    RenderPassDesc(
                        attachments =
                            listOf(
                                AttachmentDesc(GpuFormat.RGBA8_UNORM),
                                AttachmentDesc(GpuFormat.DEPTH24_STENCIL8),
                            ),
                        label = "cmd-test",
                    ),
                )
            val color =
                it.createTexture(
                    TextureDesc(
                        width,
                        height,
                        GpuFormat.RGBA8_UNORM,
                        setOf(TextureUsage.COLOR_ATTACHMENT, TextureUsage.SAMPLED),
                        label = "cmd-color",
                    ),
                )
            val depth =
                it.createTexture(
                    TextureDesc(
                        width,
                        height,
                        GpuFormat.DEPTH24_STENCIL8,
                        setOf(TextureUsage.DEPTH_ATTACHMENT),
                        label = "cmd-depth",
                    ),
                )
            val framebuffer = it.createFramebuffer(renderPass, listOf(color, depth), width, height)
            // Custom shader with no uniforms: positions are already clip-ish,
            // so the recorded command stream alone determines the image.
            val vertexShader =
                it.createShader(
                    ShaderModuleDesc(
                        stage = ShaderStage.VERTEX,
                        glslSource =
                            """
                            #version 330 core
                            layout(location = 0) in vec3 aPosition;
                            layout(location = 1) in vec3 aNormal;
                            layout(location = 2) in vec2 aUv;
                            layout(location = 3) in vec3 aTangent;
                            layout(location = 4) in vec4 aColor;
                            void main() {
                                gl_Position = vec4(aPosition.xy * 0.8, aPosition.z * 0.5, 1.0);
                            }
                            """.trimIndent(),
                        label = "cmd-vertex",
                    ),
                )
            val fragmentShader =
                it.createShader(
                    ShaderModuleDesc(
                        stage = ShaderStage.FRAGMENT,
                        glslSource =
                            """
                            #version 330 core
                            layout(location = 0) out vec4 fragColor;
                            void main() { fragColor = vec4(1.0, 0.85, 0.2, 1.0); }
                            """.trimIndent(),
                        label = "cmd-fragment",
                    ),
                )
            val pipeline =
                it.createGraphicsPipeline(
                    dev.ma3d.renderpbr.GraphicsPipelineDesc(
                        shaders =
                            mapOf(
                                ShaderStage.VERTEX to vertexShader,
                                ShaderStage.FRAGMENT to fragmentShader,
                            ),
                        vertexLayout = VertexPacking.STANDARD_LAYOUT,
                        descriptorLayouts = emptyList(),
                        renderPass = renderPass,
                        label = "cmd-pipeline",
                    ),
                )

            val mesh = Mesh.cube(size = 1.6f)
            val packed = PackedMesh.of(mesh)
            val vertexBuffer =
                it.createBuffer(
                    BufferDesc(
                        packed.vertexBytes.size.toLong(),
                        setOf(BufferUsage.VERTEX),
                        label = "cmd-vb",
                    ),
                    packed.vertexBytes,
                )
            val indexBuffer =
                it.createBuffer(
                    BufferDesc(
                        packed.indexBytes.size.toLong(),
                        setOf(BufferUsage.INDEX),
                        label = "cmd-ib",
                    ),
                    packed.indexBytes,
                )
            val uniformBuffer =
                it.createBuffer(
                    BufferDesc(256, setOf(BufferUsage.UNIFORM), MemoryKind.HOST_COHERENT, "cmd-ubo"),
                )
            val layout =
                DescriptorSetLayout(
                    listOf(
                        DescriptorBinding(0, DescriptorKind.UNIFORM_BUFFER, 1, setOf(ShaderStage.VERTEX)),
                    ),
                )
            val descriptorSet = it.allocateDescriptorSet(layout)
            it.writeDescriptors(
                descriptorSet,
                listOf(DescriptorWrite(binding = 0, buffer = uniformBuffer)),
            )

            val commands =
                GpuCommandBuffer(
                    listOf(
                        GpuCommand.BeginDebugLabel("cmd-frame"),
                        GpuCommand.BeginRenderPass(
                            renderPass,
                            framebuffer,
                            clearColors = listOf(Color(0f, 0f, 0.25f)),
                        ),
                        GpuCommand.BindGraphicsPipeline(pipeline),
                        GpuCommand.BindDescriptorSets(0, listOf(descriptorSet)),
                        GpuCommand.BindVertexBuffers(0, listOf(vertexBuffer)),
                        GpuCommand.BindIndexBuffer(indexBuffer, 0, IndexType.UINT16),
                        GpuCommand.DrawIndexed(packed.indexCount),
                        GpuCommand.EndRenderPass,
                        GpuCommand.EndDebugLabel,
                    ),
                    label = "cmd-frame",
                )
            val result = it.execute(commands)
            assertTrue(result.isFullySupported, "unsupported: ${result.unsupported}")
            assertEquals(1, result.drawCalls)
            it.finish()
            val image = it.readFramebuffer(framebuffer, width, height)
            // The unlit cube is white-ish on a dark blue clear: center pixel
            // must differ from the clear color. (No model/view uniforms are
            // set, so this also proves the identity-transform path draws.)
            val center = image.pixel(width / 2, height / 2)
            println("command-buffer center pixel: $center fingerprint=${image.fingerprint()}")
            assertTrue(
                image.fractionDifferentFrom(Color(0f, 0f, 0.25f), epsilon = 0.02f) > 0.05f,
                "cube should cover part of the frame",
            )

            it.freeDescriptorSet(descriptorSet)
            it.destroyBuffer(uniformBuffer)
            it.destroyBuffer(indexBuffer)
            it.destroyBuffer(vertexBuffer)
            it.destroyPipeline(pipeline)
            it.destroyShader(fragmentShader)
            it.destroyShader(vertexShader)
            it.destroyFramebuffer(framebuffer)
            it.destroyTexture(depth)
            it.destroyTexture(color)
            it.destroyRenderPass(renderPass)
        }
    }

    @Test
    public fun captureOneShot() {
        val (image, failure) = OffscreenRenderer.capture(PbrScene.demo(), 320, 240, sampleCount = 1)
        assumeTrue(image != null, "capture unavailable: $failure")
        assertEquals(320, image!!.width)
        assertTrue(image.fractionDifferentFrom(PbrScene.demo().clearColor, 0.02f) > 0.1f)
    }

    @Test
    public fun backendCloseDisposesEverything() {
        val backend = backendOrSkip()
        // Create objects and deliberately do not destroy them: close() must
        // delete them in dependency order without crashing.
        val buffer =
            backend.createBuffer(BufferDesc(1024, setOf(BufferUsage.VERTEX), label = "leaked-vb"))
        val texture =
            backend.createTexture(
                TextureDesc(
                    32,
                    32,
                    GpuFormat.RGBA8_UNORM,
                    setOf(TextureUsage.SAMPLED),
                    label = "leaked-tex",
                ),
            )
        assertTrue(backend.leakReport().isNotEmpty())
        assertTrue(backend.registry.isLive(buffer))
        assertTrue(backend.registry.isLive(texture))
        backend.close()
        assertTrue(backend.isClosed)
        backend.close() // idempotent
    }
}

public class VulkanBackendTest {
    @Test
    public fun probeIsGraceful() {
        val attempt = VulkanBackend.probeCapabilities()
        val capabilities = attempt.capabilities
        if (capabilities == null) {
            assertNotNull(attempt.failure, "Vulkan failure must be declared")
            println("Vulkan unavailable (declared): ${attempt.failure}")
        } else {
            println("Vulkan: ${capabilities.describe()}")
            for (device in capabilities.devices) {
                assertTrue(device.queueFamilies.isNotEmpty())
            }
        }
    }

    @Test
    public fun deviceBringUpAndBufferRoundTrip() {
        val (backend, failure) = VulkanBackend.create()
        assumeTrue(backend != null, "no usable Vulkan device: $failure")
        backend!!.use {
            println("Vulkan device: ${it.deviceInfo.describe()}")
            assertTrue(it.graphicsQueueFamily >= 0)
            val pool = it.commandPool()
            assertTrue(pool != 0L)
            val commandBuffers = it.allocateCommandBuffers(2)
            assertEquals(2, commandBuffers.size)
            it.freeCommandBuffers(commandBuffers)

            val data = ByteArray(512) { index -> (index % 251).toByte() }
            val buffer =
                it.createBuffer(
                    sizeBytes = 512,
                    usage = setOf(BufferUsage.UNIFORM, BufferUsage.TRANSFER_DST),
                    memory = MemoryKind.HOST_COHERENT,
                    label = "test-ubo",
                )
            it.writeBuffer(buffer, 0, data)
            assertEquals(data.toList(), it.readBuffer(buffer, 0, 512).toList())
            it.destroyBuffer(buffer)

            val fence = it.createFence(signaled = true)
            assertTrue(it.waitForFence(fence, timeoutNanos = 1_000_000_000))
            it.destroySyncObject(fence)
            val semaphore = it.createSemaphore()
            it.destroySyncObject(semaphore)

            // Empty one-time submission through the real queue + fence.
            it.submitAndWait { }
            it.waitIdle()
        }
    }
}
