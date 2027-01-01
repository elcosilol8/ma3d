package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.DepthStencilState
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.ShaderStage
import org.lwjgl.vulkan.KHRSwapchain
import org.lwjgl.vulkan.VK10
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pipeline/descriptor/barrier/readback logic that must be right before a
 * driver ever sees it: barrier masks, pool sizing, push-constant limits,
 * config validation and pixel conversion.
 */
public class VulkanPipelineLogicTest {
    @Test
    public fun barrierPlans() {
        val acquireToColor =
            ImageBarrierPlanner.plan(
                VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            )
        assertEquals(VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, acquireToColor.srcStageMask)
        assertEquals(VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, acquireToColor.dstStageMask)
        assertEquals(0, acquireToColor.srcAccessMask)
        assertTrue(acquireToColor.dstAccessMask and VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT != 0)

        val colorToPresent =
            ImageBarrierPlanner.plan(
                VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
            )
        assertEquals(VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, colorToPresent.dstStageMask)
        assertTrue(colorToPresent.srcAccessMask and VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT != 0)

        val colorToTransfer =
            ImageBarrierPlanner.plan(
                VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            )
        assertEquals(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, colorToTransfer.dstStageMask)
        assertEquals(VK10.VK_ACCESS_TRANSFER_READ_BIT, colorToTransfer.dstAccessMask)

        val upload =
            ImageBarrierPlanner.plan(
                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            )
        assertEquals(VK10.VK_ACCESS_TRANSFER_WRITE_BIT, upload.srcAccessMask)
        assertEquals(VK10.VK_ACCESS_SHADER_READ_BIT, upload.dstAccessMask)
        assertEquals(VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, upload.dstStageMask)

        assertFailsWith<IllegalArgumentException> {
            ImageBarrierPlanner.plan(
                VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            )
        }
    }

    @Test
    public fun aspectMasksAndDepthFormats() {
        assertEquals(
            VK10.VK_IMAGE_ASPECT_COLOR_BIT,
            ImageBarrierPlanner.aspectMaskFor(VK10.VK_FORMAT_R8G8B8A8_SRGB),
        )
        assertEquals(
            VK10.VK_IMAGE_ASPECT_DEPTH_BIT,
            ImageBarrierPlanner.aspectMaskFor(VK10.VK_FORMAT_D32_SFLOAT),
        )
        assertEquals(
            VK10.VK_IMAGE_ASPECT_DEPTH_BIT or VK10.VK_IMAGE_ASPECT_STENCIL_BIT,
            ImageBarrierPlanner.aspectMaskFor(VK10.VK_FORMAT_D24_UNORM_S8_UINT),
        )
        assertTrue(ImageBarrierPlanner.isDepthFormat(VK10.VK_FORMAT_D16_UNORM))
        assertFalse(ImageBarrierPlanner.isDepthFormat(VK10.VK_FORMAT_B8G8R8A8_SRGB))
        assertEquals(
            VK10.VK_FORMAT_D32_SFLOAT,
            ImageBarrierPlanner.chooseDepthFormat(
                setOf(VK10.VK_FORMAT_D16_UNORM, VK10.VK_FORMAT_D32_SFLOAT),
            ),
        )
        assertEquals(
            VK10.VK_FORMAT_D24_UNORM_S8_UINT,
            ImageBarrierPlanner.chooseDepthFormat(setOf(VK10.VK_FORMAT_D24_UNORM_S8_UINT)),
        )
        assertNull(ImageBarrierPlanner.chooseDepthFormat(emptySet()))
    }

    @Test
    public fun colorFormatNegotiation() {
        // sRGB preferred, then UNORM, then BGRA variants; none when the
        // device reports nothing attachable.
        assertEquals(
            VK10.VK_FORMAT_R8G8B8A8_SRGB,
            ImageBarrierPlanner.chooseColorFormat(
                setOf(VK10.VK_FORMAT_R8G8B8A8_UNORM, VK10.VK_FORMAT_R8G8B8A8_SRGB),
            ),
        )
        assertEquals(
            VK10.VK_FORMAT_R8G8B8A8_UNORM,
            ImageBarrierPlanner.chooseColorFormat(setOf(VK10.VK_FORMAT_B8G8R8A8_SRGB, VK10.VK_FORMAT_R8G8B8A8_UNORM)),
        )
        assertEquals(
            VK10.VK_FORMAT_B8G8R8A8_UNORM,
            ImageBarrierPlanner.chooseColorFormat(setOf(VK10.VK_FORMAT_B8G8R8A8_UNORM)),
        )
        assertNull(ImageBarrierPlanner.chooseColorFormat(emptySet()))
        assertTrue(ImageBarrierPlanner.isSrgbFormat(VK10.VK_FORMAT_R8G8B8A8_SRGB))
        assertFalse(ImageBarrierPlanner.isSrgbFormat(VK10.VK_FORMAT_R8G8B8A8_UNORM))
        assertTrue(ImageBarrierPlanner.isBgraFormat(VK10.VK_FORMAT_B8G8R8A8_SRGB))
        assertFalse(ImageBarrierPlanner.isBgraFormat(VK10.VK_FORMAT_R8G8B8A8_SRGB))
    }

    @Test
    public fun dynamicRenderingNegotiation() {
        val v13 = VulkanVersion(1, 3, 0)
        val v12 = VulkanVersion(1, 2, 0)
        val v11 = VulkanVersion(1, 1, 0)
        // Only instance 1.3 + device 1.3 + reported feature enables it;
        // every other combination takes the classic render-pass path.
        assertTrue(VulkanFeatureNegotiation.dynamicRendering(v13, v13, reportedByDevice = true))
        assertFalse(VulkanFeatureNegotiation.dynamicRendering(v13, v13, reportedByDevice = false))
        assertFalse(VulkanFeatureNegotiation.dynamicRendering(v11, v13, reportedByDevice = true))
        assertFalse(VulkanFeatureNegotiation.dynamicRendering(v13, v12, reportedByDevice = true))
        assertFalse(VulkanFeatureNegotiation.dynamicRendering(v12, v12, reportedByDevice = true))
    }

    @Test
    public fun descriptorPoolSizing() {
        val layout = VulkanSceneResources.descriptorLayoutDesc()
        val sizes = DescriptorPoolPlan.sizesFor(listOf(layout), setsPerLayout = 10)
        assertEquals(10, sizes[DescriptorKind.UNIFORM_BUFFER])
        // Texture sampler + shadow atlas sampler.
        assertEquals(20, sizes[DescriptorKind.COMBINED_TEXTURE_SAMPLER])
        // Cluster lights + cluster indices SSBOs.
        assertEquals(20, sizes[DescriptorKind.STORAGE_BUFFER])
        assertEquals(50, DescriptorPoolPlan.totalDescriptors(listOf(layout), setsPerLayout = 10))
        // Two layouts share one pool plan.
        val doubled = DescriptorPoolPlan.sizesFor(listOf(layout, layout), setsPerLayout = 3)
        assertEquals(6, doubled[DescriptorKind.UNIFORM_BUFFER])
        assertFailsWith<IllegalArgumentException> {
            DescriptorPoolPlan.sizesFor(listOf(layout), setsPerLayout = 0)
        }
        // The scene layout matches the shader's set/binding declarations.
        assertEquals(5, layout.bindings.size)
        assertEquals(VulkanShaderLayout.UNIFORM_BINDING, layout.bindings[0].binding)
        assertEquals(VulkanShaderLayout.SAMPLER_BINDING, layout.bindings[1].binding)
        assertTrue(ShaderStage.VERTEX in layout.bindings[0].stages)
        assertTrue(ShaderStage.FRAGMENT in layout.bindings[1].stages)
    }

    @Test
    public fun pushConstantRangeValidation() {
        val range =
            PushConstantRangeDesc(
                stages = setOf(ShaderStage.VERTEX, ShaderStage.FRAGMENT),
                offset = 0,
                size = VulkanShaderLayout.PUSH_CONSTANT_BYTES,
            )
        assertEquals(112, range.end)
        assertNull(range.validateAgainst(128))
        assertTrue(range.validateAgainst(64)!!.contains("64"))
        assertFailsWith<IllegalArgumentException> {
            PushConstantRangeDesc(setOf(ShaderStage.VERTEX), offset = 2, size = 16)
        }
        assertFailsWith<IllegalArgumentException> {
            PushConstantRangeDesc(setOf(ShaderStage.VERTEX), offset = 0, size = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            PushConstantRangeDesc(emptySet(), offset = 0, size = 16)
        }
    }

    @Test
    public fun pipelineConfigValidation() {
        val config =
            VulkanGraphicsPipelineConfig(
                vertexLayout = VertexPacking.STANDARD_LAYOUT,
                colorFormats = listOf(VK10.VK_FORMAT_B8G8R8A8_SRGB),
                depthFormat = VK10.VK_FORMAT_D32_SFLOAT,
            )
        assertTrue(config.signature().contains("vkpipe["))
        assertTrue(config.signature().contains("dynamic=false"))
        // Depth test without a depth format is a config error, caught here.
        assertFailsWith<IllegalArgumentException> {
            VulkanGraphicsPipelineConfig(
                colorFormats = listOf(VK10.VK_FORMAT_B8G8R8A8_SRGB),
                depthFormat = null,
                depthStencil = DepthStencilState(depthTest = true),
            )
        }
        // A color format in the depth slot is rejected.
        assertFailsWith<IllegalArgumentException> {
            VulkanGraphicsPipelineConfig(
                colorFormats = listOf(VK10.VK_FORMAT_B8G8R8A8_SRGB),
                depthFormat = VK10.VK_FORMAT_R8G8B8A8_SRGB,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            VulkanGraphicsPipelineConfig(colorFormats = emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            VulkanGraphicsPipelineConfig(
                colorFormats = listOf(VK10.VK_FORMAT_B8G8R8A8_SRGB),
                depthFormat = VK10.VK_FORMAT_D32_SFLOAT,
                sampleCount = 3,
            )
        }
        // No-depth pipeline is legal when the depth test is off.
        val flat =
            VulkanGraphicsPipelineConfig(
                colorFormats = listOf(VK10.VK_FORMAT_R8G8B8A8_SRGB),
                depthFormat = null,
                depthStencil = DepthStencilState(depthTest = false, depthWrite = false),
                dynamicRendering = true,
            )
        assertTrue(flat.dynamicRendering)
    }

    @Test
    public fun attachmentDescriptions() {
        val color = VulkanAttachmentDesc(format = VK10.VK_FORMAT_B8G8R8A8_SRGB)
        assertFalse(color.isDepth)
        assertEquals(KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, color.finalLayout)
        val depth = VulkanAttachmentDesc(format = VK10.VK_FORMAT_D32_SFLOAT)
        assertTrue(depth.isDepth)
        assertEquals(VK10.VK_ATTACHMENT_LOAD_OP_CLEAR, VulkanRenderPass.loadOp(color.loadOp))
        assertEquals(VK10.VK_ATTACHMENT_STORE_OP_STORE, VulkanRenderPass.storeOp(color.storeOp))
        assertEquals(VK10.VK_SAMPLE_COUNT_4_BIT, VulkanRenderPass.sampleCountBit(4))
        assertFailsWith<IllegalArgumentException> { VulkanRenderPass.sampleCountBit(3) }
    }

    @Test
    public fun readbackConversion() {
        // 2x2 BGRA with row padding.
        val pitch = 16
        val bytes = ByteArray(pitch * 2)
        // Row 0: BGRA (10,20,30,255), (40,50,60,255)
        bytes[0] = 10
        bytes[1] = 20
        bytes[2] = 30
        bytes[3] = -1
        bytes[4] = 40
        bytes[5] = 50
        bytes[6] = 60
        bytes[7] = -1
        // Row 1: BGRA (70,80,90,255), (100,110,120,255)
        bytes[pitch] = 70
        bytes[pitch + 1] = 80
        bytes[pitch + 2] = 90
        bytes[pitch + 3] = -1
        bytes[pitch + 4] = 100
        bytes[pitch + 5] = 110
        bytes[pitch + 6] = 120
        bytes[pitch + 7] = -1
        val image = VulkanReadback.toRgbaImage(bytes, 2, 2, rowPitchBytes = pitch, bgra = true)
        assertEquals(30f / 255f, image.pixel(0, 0).r, 0.001f)
        assertEquals(20f / 255f, image.pixel(0, 0).g, 0.001f)
        assertEquals(10f / 255f, image.pixel(0, 0).b, 0.001f)
        assertEquals(90f / 255f, image.pixel(0, 1).r, 0.001f)
        assertEquals(120f / 255f, image.pixel(1, 1).r, 0.001f)
        // RGBA passthrough is identity.
        val rgba = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val passthrough = VulkanReadback.toRgbaImage(rgba, 2, 1)
        assertTrue(rgba.contentEquals(passthrough.pixels))
        assertFailsWith<IllegalArgumentException> {
            VulkanReadback.toRgbaImage(ByteArray(4), 4, 4)
        }
        assertEquals(256, VulkanReadback.alignedRowPitch(10))
        assertEquals(512, VulkanReadback.alignedRowPitch(100))
        assertEquals(256, VulkanReadback.alignedRowPitch(64))
    }

    @Test
    public fun scenePipelineConfigShape() {
        // The config the scene renderer builds: clockwise front face because
        // the clip correction flips winding, standard vertex layout.
        val config =
            VulkanGraphicsPipelineConfig(
                vertexLayout = VertexPacking.STANDARD_LAYOUT,
                raster =
                    dev.ma3d.renderpbr.RasterState(
                        cullMode = dev.ma3d.renderpbr.CullMode.BACK,
                        frontFace = dev.ma3d.renderpbr.FrontFace.CLOCKWISE,
                    ),
                colorFormats = listOf(VK10.VK_FORMAT_R8G8B8A8_SRGB),
                depthFormat = VK10.VK_FORMAT_D32_SFLOAT,
                dynamicRendering = true,
            )
        assertEquals(dev.ma3d.renderpbr.FrontFace.CLOCKWISE, config.raster.frontFace)
        assertEquals(60, config.vertexLayout!!.stride)
        assertEquals(5, config.vertexLayout!!.attributes.size)
    }
}
