package dev.ma3d.gpulwjgl

import dev.ma3d.render.Color
import dev.ma3d.renderpbr.AccessKind
import dev.ma3d.renderpbr.BufferCopyRegion
import dev.ma3d.renderpbr.BufferHandle
import dev.ma3d.renderpbr.DescriptorSetHandle
import dev.ma3d.renderpbr.FramebufferHandle
import dev.ma3d.renderpbr.GpuCommand
import dev.ma3d.renderpbr.GpuCommandBuffer
import dev.ma3d.renderpbr.GpuHandle
import dev.ma3d.renderpbr.IndexType
import dev.ma3d.renderpbr.PipelineHandle
import dev.ma3d.renderpbr.PipelineStage
import dev.ma3d.renderpbr.RenderPassHandle
import dev.ma3d.renderpbr.ResourceBarrier
import dev.ma3d.renderpbr.ResourceState
import dev.ma3d.renderpbr.ScissorRect
import dev.ma3d.renderpbr.ShaderStage
import dev.ma3d.renderpbr.TextureCopyRegion
import dev.ma3d.renderpbr.TextureHandle
import dev.ma3d.renderpbr.Viewport
import org.lwjgl.vulkan.VK10
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * GpuCommand → VulkanCall mapping with a fake resolver: exact call
 * sequences, state-machine errors and declared unsupported commands,
 * all without a driver.
 */
public class VulkanCommandMappingTest {
    private class FakeResolver : VulkanResourceResolver {
        override fun bufferHandle(handle: BufferHandle): Long = 1000L + handle.handle.index

        override fun textureHandle(handle: TextureHandle): Long = 2000L + handle.handle.index

        override fun textureFormat(handle: TextureHandle): Int = VK10.VK_FORMAT_R8G8B8A8_SRGB

        override fun textureExtent(handle: TextureHandle): Pair<Int, Int> = 256 to 128

        override fun textureMipLevels(handle: TextureHandle): Int = 4

        override fun pipelineHandle(handle: PipelineHandle): Long = 3000L + handle.handle.index

        override fun pipelineLayout(handle: PipelineHandle): Long = 4000L + handle.handle.index

        override fun descriptorSetHandle(handle: DescriptorSetHandle): Long = 5000L + handle.handle.index

        override fun renderPassHandle(handle: RenderPassHandle): Long = 6000L + handle.handle.index

        override fun framebufferHandle(handle: FramebufferHandle): Long = 7000L + handle.handle.index

        override fun framebufferExtent(handle: FramebufferHandle): Pair<Int, Int> = 800 to 600

        override fun renderPassAttachmentCount(handle: RenderPassHandle): Int = 2

        override fun renderPassHasDepth(handle: RenderPassHandle): Boolean = true
    }

    private fun handle(index: Int): GpuHandle = GpuHandle(index, 1)

    @Test
    public fun graphicsFrameMapping() {
        val commands =
            GpuCommandBuffer(
                listOf(
                    GpuCommand.BeginRenderPass(
                        RenderPassHandle(handle(0)),
                        FramebufferHandle(handle(0)),
                        clearColors = listOf(Color(0.1f, 0.2f, 0.3f)),
                    ),
                    GpuCommand.BindGraphicsPipeline(PipelineHandle(handle(1))),
                    GpuCommand.BindDescriptorSets(0, listOf(DescriptorSetHandle(handle(2)))),
                    GpuCommand.BindVertexBuffers(0, listOf(BufferHandle(handle(3)))),
                    GpuCommand.BindIndexBuffer(BufferHandle(handle(4)), indexType = IndexType.UINT16),
                    GpuCommand.SetViewport(Viewport(width = 800f, height = 600f)),
                    GpuCommand.SetScissor(ScissorRect(width = 800, height = 600)),
                    GpuCommand.PushConstants(ShaderStage.FRAGMENT, 64, ByteArray(16)),
                    GpuCommand.DrawIndexed(indexCount = 36),
                    GpuCommand.Draw(vertexCount = 3),
                    GpuCommand.EndRenderPass,
                ),
            )
        val result = VulkanCommandMapper(FakeResolver()).map(commands)
        assertTrue(result.isValid, "errors=${result.errors} unsupported=${result.unsupported}")
        assertEquals(2, result.drawCalls)
        val begin = result.calls[0] as VulkanCall.BeginRenderPass
        assertEquals(6000L, begin.renderPass)
        assertEquals(7000L, begin.framebuffer)
        assertEquals(800, begin.width)
        assertEquals(2, begin.attachmentCount)
        assertTrue(begin.hasDepth)
        val bindSets = result.calls[2] as VulkanCall.BindDescriptorSets
        assertEquals(VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, bindSets.bindPoint)
        assertEquals(4001L, bindSets.layout)
        assertEquals(listOf(5002L), bindSets.sets)
        val bindIndex = result.calls[4] as VulkanCall.BindIndexBuffer
        assertEquals(VK10.VK_INDEX_TYPE_UINT16, bindIndex.indexType)
        val push = result.calls[7] as VulkanCall.PushConstants
        assertEquals(VK10.VK_SHADER_STAGE_FRAGMENT_BIT, push.stageFlags)
        assertEquals(64, push.offset)
    }

    @Test
    public fun stateMachineErrors() {
        val drawOutside =
            VulkanCommandMapper(FakeResolver()).map(
                GpuCommandBuffer(listOf(GpuCommand.Draw(vertexCount = 3))),
            )
        assertFalse(drawOutside.isValid)
        assertTrue(drawOutside.errors.any { it.contains("outside a render pass") })

        val dispatchInside =
            VulkanCommandMapper(FakeResolver()).map(
                GpuCommandBuffer(
                    listOf(
                        GpuCommand.BeginRenderPass(
                            RenderPassHandle(handle(0)),
                            FramebufferHandle(handle(0)),
                        ),
                        GpuCommand.Dispatch(1),
                        GpuCommand.EndRenderPass,
                    ),
                ),
            )
        assertTrue(dispatchInside.errors.any { it.contains("inside a render pass") })

        val unclosed =
            VulkanCommandMapper(FakeResolver()).map(
                GpuCommandBuffer(
                    listOf(
                        GpuCommand.BeginRenderPass(
                            RenderPassHandle(handle(0)),
                            FramebufferHandle(handle(0)),
                        ),
                    ),
                ),
            )
        assertTrue(unclosed.errors.any { it.contains("missing EndRenderPass") })

        val setsBeforePipeline =
            VulkanCommandMapper(FakeResolver()).map(
                GpuCommandBuffer(
                    listOf(GpuCommand.BindDescriptorSets(0, listOf(DescriptorSetHandle(handle(0))))),
                ),
            )
        assertTrue(setsBeforePipeline.errors.any { it.contains("before any pipeline") })
    }

    @Test
    public fun computeAndCopyMapping() {
        val commands =
            GpuCommandBuffer(
                listOf(
                    GpuCommand.BindComputePipeline(PipelineHandle(handle(5))),
                    GpuCommand.BindDescriptorSets(
                        0,
                        listOf(DescriptorSetHandle(handle(6))),
                        compute = true,
                    ),
                    GpuCommand.Dispatch(8, 4, 1),
                    GpuCommand.DispatchIndirect(BufferHandle(handle(7)), offset = 16),
                    GpuCommand.CopyBuffer(
                        BufferHandle(handle(1)),
                        BufferHandle(handle(2)),
                        listOf(BufferCopyRegion(0, 0, 1024)),
                    ),
                    GpuCommand.CopyBufferToTexture(
                        BufferHandle(handle(1)),
                        TextureHandle(handle(1)),
                        bufferOffset = 0,
                        region = TextureCopyRegion(width = 64, height = 64),
                    ),
                    GpuCommand.FillBuffer(BufferHandle(handle(1)), offset = 0, size = 256, value = 0),
                    GpuCommand.UpdateBuffer(BufferHandle(handle(1)), offset = 0, data = ByteArray(64)),
                ),
            )
        val result = VulkanCommandMapper(FakeResolver()).map(commands)
        assertTrue(result.isValid, "errors=${result.errors}")
        assertEquals(2, result.dispatches)
        val bindSets = result.calls[1] as VulkanCall.BindDescriptorSets
        assertEquals(VK10.VK_PIPELINE_BIND_POINT_COMPUTE, bindSets.bindPoint)
        assertEquals(4005L, bindSets.layout)
        val copy = result.calls[4] as VulkanCall.CopyBuffer
        assertEquals(listOf(Triple(0L, 0L, 1024L)), copy.regions)
    }

    @Test
    public fun barriersAndMipmaps() {
        val barrier =
            ResourceBarrier(
                resource = handle(9),
                isTexture = true,
                oldState = ResourceState.TRANSFER_DST,
                newState = ResourceState.SHADER_READ,
                srcStages = setOf(PipelineStage.TRANSFER),
                dstStages = setOf(PipelineStage.FRAGMENT_SHADER),
                srcAccess = setOf(AccessKind.TRANSFER_WRITE),
                dstAccess = setOf(AccessKind.SHADER_READ),
            )
        val result =
            VulkanCommandMapper(FakeResolver()).map(
                GpuCommandBuffer(
                    listOf(
                        GpuCommand.PipelineBarrier(listOf(barrier)),
                        GpuCommand.GenerateMipmaps(TextureHandle(handle(9))),
                        GpuCommand.MemoryBarrier(
                            srcStages = setOf(PipelineStage.COMPUTE_SHADER),
                            dstStages = setOf(PipelineStage.FRAGMENT_SHADER),
                            srcAccess = setOf(AccessKind.SHADER_WRITE),
                            dstAccess = setOf(AccessKind.SHADER_READ),
                        ),
                    ),
                ),
            )
        assertTrue(result.isValid, "errors=${result.errors}")
        val imageBarrier = result.calls[0] as VulkanCall.ImageBarrier
        assertEquals(2009L, imageBarrier.image)
        assertEquals(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, imageBarrier.oldLayout)
        assertEquals(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, imageBarrier.newLayout)
        assertEquals(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, imageBarrier.srcStageMask)
        // 4 mip levels: 3 blits interleaved with transitions + 2 final barriers.
        val blits = result.calls.filterIsInstance<VulkanCall.BlitImage>()
        assertEquals(3, blits.size)
        assertEquals(256, blits[0].srcWidth)
        assertEquals(128, blits[0].dstWidth)
        assertEquals(32, blits[2].dstWidth)
        assertTrue(result.calls.last() is VulkanCall.MemoryBarrier)
    }

    @Test
    public fun unsupportedIsDeclared() {
        val result =
            VulkanCommandMapper(FakeResolver()).map(
                GpuCommandBuffer(
                    listOf(
                        GpuCommand.WriteTimestamp(queryPool = 0, query = 0),
                        GpuCommand.UpdateBuffer(
                            BufferHandle(handle(1)),
                            offset = 0,
                            data = ByteArray(70000),
                        ),
                        GpuCommand.BeginDebugLabel("frame"),
                        GpuCommand.EndDebugLabel,
                    ),
                ),
            )
        assertEquals(2, result.unsupported.size)
        assertTrue(result.unsupported[0].reason.contains("MA3D-801"))
        assertTrue(result.unsupported[1].reason.contains("65536"))
        assertEquals(2, result.notes.size)
        assertFalse(result.isValid)
    }

    @Test
    public fun computeShaderModule() {
        val words = VulkanComputeShaders.gradient()
        assertEquals(emptyList(), VulkanShaders.validate(words))
        assertEquals(
            emptyList(),
            VulkanShaders.validate(VulkanComputeShaders.gradient(VulkanVersion(1, 3, 0))),
        )
        assertEquals(4 to 3, VulkanComputeShaders.groupsFor(32, 24))
        assertEquals(1 to 1, VulkanComputeShaders.groupsFor(1, 1))
        assertEquals(2 to 2, VulkanComputeShaders.groupsFor(9, 9))
        val layout = VulkanCompute.gradientDescriptorLayout()
        assertEquals(1, layout.bindings.size)
        assertEquals(
            dev.ma3d.renderpbr.DescriptorKind.STORAGE_TEXTURE,
            layout.bindings[0].kind,
        )
    }
}
