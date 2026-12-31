package dev.ma3d.gpulwjgl

import dev.ma3d.render.Color
import dev.ma3d.renderpbr.BufferHandle
import dev.ma3d.renderpbr.DescriptorSetHandle
import dev.ma3d.renderpbr.FramebufferHandle
import dev.ma3d.renderpbr.GpuCommand
import dev.ma3d.renderpbr.GpuCommandBuffer
import dev.ma3d.renderpbr.IndexType
import dev.ma3d.renderpbr.PipelineHandle
import dev.ma3d.renderpbr.RenderPassHandle
import dev.ma3d.renderpbr.ResourceBarrier
import dev.ma3d.renderpbr.ScissorRect
import dev.ma3d.renderpbr.TextureHandle
import dev.ma3d.renderpbr.Viewport
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkClearColorValue
import org.lwjgl.vulkan.VkClearValue
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkImageBlit
import org.lwjgl.vulkan.VkImageCopy
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageSubresourceRange
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkRect2D
import org.lwjgl.vulkan.VkRenderPassBeginInfo
import org.lwjgl.vulkan.VkViewport

/**
 * Translation of recorded render-pbr [GpuCommand]s to Vulkan calls,
 * mirroring the GL mapper's contract: the mapper is pure (a resolver turns
 * handles into native names), emits [VulkanCall] data, validates the
 * command-stream state machine (draws outside a render pass, dispatch
 * inside one, unbalanced passes are collected as errors), and declares
 * anything it cannot express as [VulkanCall.Unsupported] instead of
 * dropping it silently. [VulkanCallExecutor] records the calls into a real
 * VkCommandBuffer.
 *
 * Unlike GL, Vulkan needs no state diffing here: every command maps to the
 * vkCmd* call of the same name, and dynamic state (viewport/scissor/blend
 * constants/depth bias/stencil reference) is recorded verbatim — pipelines
 * created by [VulkanPipelines] declare viewport/scissor dynamic; the other
 * three require the matching dynamic states in the pipeline, which the
 * resolver reports per pipeline.
 */
public interface VulkanResourceResolver {
    public fun bufferHandle(handle: BufferHandle): Long

    public fun textureHandle(handle: TextureHandle): Long

    public fun textureFormat(handle: TextureHandle): Int

    public fun textureExtent(handle: TextureHandle): Pair<Int, Int>

    public fun textureMipLevels(handle: TextureHandle): Int

    public fun pipelineHandle(handle: PipelineHandle): Long

    public fun pipelineLayout(handle: PipelineHandle): Long

    public fun descriptorSetHandle(handle: DescriptorSetHandle): Long

    public fun renderPassHandle(handle: RenderPassHandle): Long

    public fun framebufferHandle(handle: FramebufferHandle): Long

    public fun framebufferExtent(handle: FramebufferHandle): Pair<Int, Int>

    /** Attachment count of the render pass (clear values to emit). */
    public fun renderPassAttachmentCount(handle: RenderPassHandle): Int

    public fun renderPassHasDepth(handle: RenderPassHandle): Boolean
}

public sealed interface VulkanCall {
    public data class BeginRenderPass(
        public val renderPass: Long,
        public val framebuffer: Long,
        public val width: Int,
        public val height: Int,
        public val clearColors: List<Color>,
        public val clearDepth: Float,
        public val clearStencil: Int,
        public val attachmentCount: Int,
        public val hasDepth: Boolean,
    ) : VulkanCall

    public data object EndRenderPass : VulkanCall

    public data object NextSubpass : VulkanCall

    public data class BindPipeline(
        public val bindPoint: Int,
        public val pipeline: Long,
    ) : VulkanCall

    public data class BindDescriptorSets(
        public val bindPoint: Int,
        public val layout: Long,
        public val firstSet: Int,
        public val sets: List<Long>,
        public val dynamicOffsets: List<Int>,
    ) : VulkanCall

    public data class BindVertexBuffers(
        public val firstBinding: Int,
        public val buffers: List<Long>,
        public val offsets: List<Long>,
    ) : VulkanCall

    public data class BindIndexBuffer(
        public val buffer: Long,
        public val offset: Long,
        public val indexType: Int,
    ) : VulkanCall

    public data class SetViewport(
        public val viewport: Viewport,
    ) : VulkanCall

    public data class SetScissor(
        public val scissor: ScissorRect,
    ) : VulkanCall

    public data class SetBlendConstants(
        public val color: Color,
    ) : VulkanCall

    public data class SetDepthBias(
        public val constant: Float,
        public val slope: Float,
        public val clamp: Float,
    ) : VulkanCall

    public data class SetStencilReference(
        public val reference: Int,
    ) : VulkanCall

    public class PushConstants(
        public val layout: Long,
        public val stageFlags: Int,
        public val offset: Int,
        public val data: ByteArray,
    ) : VulkanCall {
        override fun equals(other: Any?): Boolean =
            other is PushConstants &&
                layout == other.layout &&
                stageFlags == other.stageFlags &&
                offset == other.offset &&
                data.contentEquals(other.data)

        override fun hashCode(): Int = 31 * layout.hashCode() + offset
    }

    public data class Draw(
        public val vertexCount: Int,
        public val instanceCount: Int,
        public val firstVertex: Int,
        public val firstInstance: Int,
    ) : VulkanCall

    public data class DrawIndexed(
        public val indexCount: Int,
        public val instanceCount: Int,
        public val firstIndex: Int,
        public val vertexOffset: Int,
        public val firstInstance: Int,
    ) : VulkanCall

    public data class DrawIndirect(
        public val buffer: Long,
        public val offset: Long,
        public val drawCount: Int,
        public val stride: Int,
        public val indexed: Boolean,
    ) : VulkanCall

    public data class Dispatch(
        public val groupsX: Int,
        public val groupsY: Int,
        public val groupsZ: Int,
    ) : VulkanCall

    public data class DispatchIndirect(
        public val buffer: Long,
        public val offset: Long,
    ) : VulkanCall

    public data class CopyBuffer(
        public val src: Long,
        public val dst: Long,
        public val regions: List<Triple<Long, Long, Long>>,
    ) : VulkanCall

    public data class CopyBufferToImage(
        public val src: Long,
        public val dst: Long,
        public val bufferOffset: Long,
        public val mipLevel: Int,
        public val width: Int,
        public val height: Int,
    ) : VulkanCall

    public data class CopyImageToBuffer(
        public val src: Long,
        public val dst: Long,
        public val bufferOffset: Long,
        public val mipLevel: Int,
        public val width: Int,
        public val height: Int,
    ) : VulkanCall

    public data class CopyImage(
        public val src: Long,
        public val dst: Long,
        public val srcMip: Int,
        public val dstMip: Int,
        public val width: Int,
        public val height: Int,
    ) : VulkanCall

    public data class BlitImage(
        public val src: Long,
        public val dst: Long,
        public val srcMip: Int,
        public val dstMip: Int,
        public val srcWidth: Int,
        public val srcHeight: Int,
        public val dstWidth: Int,
        public val dstHeight: Int,
        public val filter: Int,
    ) : VulkanCall

    public data class ClearColorImage(
        public val image: Long,
        public val color: Color,
        public val baseMip: Int,
        public val mipCount: Int,
    ) : VulkanCall

    public data class FillBuffer(
        public val buffer: Long,
        public val offset: Long,
        public val size: Long,
        public val value: Int,
    ) : VulkanCall

    public class UpdateBuffer(
        public val buffer: Long,
        public val offset: Long,
        public val data: ByteArray,
    ) : VulkanCall {
        override fun equals(other: Any?): Boolean =
            other is UpdateBuffer &&
                buffer == other.buffer &&
                offset == other.offset &&
                data.contentEquals(other.data)

        override fun hashCode(): Int = 31 * buffer.hashCode() + offset.hashCode()
    }

    public data class ImageBarrier(
        public val image: Long,
        public val aspectMask: Int,
        public val oldLayout: Int,
        public val newLayout: Int,
        public val srcStageMask: Int,
        public val dstStageMask: Int,
        public val srcAccessMask: Int,
        public val dstAccessMask: Int,
        public val baseMip: Int,
        public val mipCount: Int,
    ) : VulkanCall

    public data class MemoryBarrier(
        public val srcStageMask: Int,
        public val dstStageMask: Int,
        public val srcAccessMask: Int,
        public val dstAccessMask: Int,
    ) : VulkanCall

    public data class Unsupported(
        public val description: String,
        public val reason: String,
    ) : VulkanCall
}

public data class VulkanMappingResult(
    public val calls: List<VulkanCall>,
    public val unsupported: List<VulkanCall.Unsupported>,
    public val errors: List<String>,
    public val notes: List<String>,
    public val drawCalls: Int,
    public val dispatches: Int,
) {
    public val isValid: Boolean
        get() = errors.isEmpty() && unsupported.isEmpty()
}

/** Stateful mapper for one command stream; create one per submission. */
public class VulkanCommandMapper(
    private val resolver: VulkanResourceResolver,
) {
    private val calls: MutableList<VulkanCall> = mutableListOf()
    private val errors: MutableList<String> = mutableListOf()
    private val notes: MutableList<String> = mutableListOf()
    private var inRenderPass: Boolean = false
    private var graphicsPipeline: PipelineHandle? = null
    private var computePipeline: PipelineHandle? = null
    private var drawCalls: Int = 0
    private var dispatches: Int = 0

    public fun map(buffer: GpuCommandBuffer): VulkanMappingResult {
        for (command in buffer.commands) {
            mapCommand(command)
        }
        if (inRenderPass) {
            errors.add("command buffer ends inside a render pass (missing EndRenderPass)")
        }
        return VulkanMappingResult(
            calls = calls.toList(),
            unsupported = calls.filterIsInstance<VulkanCall.Unsupported>(),
            errors = errors.toList(),
            notes = notes.toList(),
            drawCalls = drawCalls,
            dispatches = dispatches,
        )
    }

    private fun emit(call: VulkanCall) {
        calls.add(call)
    }

    private fun unsupported(
        description: String,
        reason: String,
    ) {
        emit(VulkanCall.Unsupported(description, reason))
    }

    private fun requireInRenderPass(command: String) {
        if (!inRenderPass) errors.add("$command recorded outside a render pass")
    }

    private fun requireOutsideRenderPass(command: String) {
        if (inRenderPass) errors.add("$command recorded inside a render pass")
    }

    // Exhaustive dispatch over the sealed GpuCommand hierarchy.
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun mapCommand(command: GpuCommand) {
        when (command) {
            is GpuCommand.BeginRenderPass -> {
                if (inRenderPass) errors.add("BeginRenderPass while already in a render pass")
                inRenderPass = true
                val extent = resolver.framebufferExtent(command.framebuffer)
                emit(
                    VulkanCall.BeginRenderPass(
                        renderPass = resolver.renderPassHandle(command.renderPass),
                        framebuffer = resolver.framebufferHandle(command.framebuffer),
                        width = command.renderArea?.width ?: extent.first,
                        height = command.renderArea?.height ?: extent.second,
                        clearColors = command.clearColors,
                        clearDepth = command.clearDepth,
                        clearStencil = command.clearStencil,
                        attachmentCount = resolver.renderPassAttachmentCount(command.renderPass),
                        hasDepth = resolver.renderPassHasDepth(command.renderPass),
                    ),
                )
            }
            is GpuCommand.EndRenderPass -> {
                if (!inRenderPass) errors.add("EndRenderPass without BeginRenderPass")
                inRenderPass = false
                emit(VulkanCall.EndRenderPass)
            }
            is GpuCommand.NextSubpass -> {
                requireInRenderPass("NextSubpass")
                emit(VulkanCall.NextSubpass)
            }
            is GpuCommand.BindGraphicsPipeline -> {
                graphicsPipeline = command.pipeline
                emit(
                    VulkanCall.BindPipeline(
                        VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                        resolver.pipelineHandle(command.pipeline),
                    ),
                )
            }
            is GpuCommand.BindComputePipeline -> {
                requireOutsideRenderPass("BindComputePipeline")
                computePipeline = command.pipeline
                emit(
                    VulkanCall.BindPipeline(
                        VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                        resolver.pipelineHandle(command.pipeline),
                    ),
                )
            }
            is GpuCommand.BindDescriptorSets -> {
                val pipeline = if (command.compute) computePipeline else graphicsPipeline
                if (pipeline == null) {
                    errors.add("BindDescriptorSets before any pipeline bind")
                    return
                }
                emit(
                    VulkanCall.BindDescriptorSets(
                        bindPoint =
                            if (command.compute) {
                                VK10.VK_PIPELINE_BIND_POINT_COMPUTE
                            } else {
                                VK10.VK_PIPELINE_BIND_POINT_GRAPHICS
                            },
                        layout = resolver.pipelineLayout(pipeline),
                        firstSet = command.firstSet,
                        sets = command.sets.map { resolver.descriptorSetHandle(it) },
                        dynamicOffsets = command.dynamicOffsets,
                    ),
                )
            }
            is GpuCommand.BindVertexBuffers ->
                emit(
                    VulkanCall.BindVertexBuffers(
                        command.firstBinding,
                        command.buffers.map { resolver.bufferHandle(it) },
                        command.offsets,
                    ),
                )
            is GpuCommand.BindIndexBuffer ->
                emit(
                    VulkanCall.BindIndexBuffer(
                        resolver.bufferHandle(command.buffer),
                        command.offset,
                        if (command.indexType == IndexType.UINT16) {
                            VK10.VK_INDEX_TYPE_UINT16
                        } else {
                            VK10.VK_INDEX_TYPE_UINT32
                        },
                    ),
                )
            is GpuCommand.SetViewport -> emit(VulkanCall.SetViewport(command.viewport))
            is GpuCommand.SetScissor -> emit(VulkanCall.SetScissor(command.scissor))
            is GpuCommand.SetBlendConstants -> emit(VulkanCall.SetBlendConstants(command.color))
            is GpuCommand.SetDepthBias ->
                emit(VulkanCall.SetDepthBias(command.constant, command.slope, command.clamp))
            is GpuCommand.SetStencilReference -> emit(VulkanCall.SetStencilReference(command.reference))
            is GpuCommand.PushConstants -> {
                val pipeline = graphicsPipeline ?: computePipeline
                if (pipeline == null) {
                    errors.add("PushConstants before any pipeline bind")
                    return
                }
                emit(
                    VulkanCall.PushConstants(
                        layout = resolver.pipelineLayout(pipeline),
                        stageFlags = VulkanMapping.shaderStage(command.stage),
                        offset = command.offset,
                        data = command.data.copyOf(),
                    ),
                )
            }
            is GpuCommand.Draw -> {
                requireInRenderPass("Draw")
                drawCalls++
                emit(
                    VulkanCall.Draw(
                        command.vertexCount,
                        command.instanceCount,
                        command.firstVertex,
                        command.firstInstance,
                    ),
                )
            }
            is GpuCommand.DrawIndexed -> {
                requireInRenderPass("DrawIndexed")
                drawCalls++
                emit(
                    VulkanCall.DrawIndexed(
                        command.indexCount,
                        command.instanceCount,
                        command.firstIndex,
                        command.vertexOffset,
                        command.firstInstance,
                    ),
                )
            }
            is GpuCommand.DrawIndirect -> {
                requireInRenderPass("DrawIndirect")
                drawCalls += command.drawCount
                emit(
                    VulkanCall.DrawIndirect(
                        resolver.bufferHandle(command.buffer),
                        command.offset,
                        command.drawCount,
                        command.stride,
                        command.indexed,
                    ),
                )
            }
            is GpuCommand.Dispatch -> {
                requireOutsideRenderPass("Dispatch")
                dispatches++
                emit(VulkanCall.Dispatch(command.groupsX, command.groupsY, command.groupsZ))
            }
            is GpuCommand.DispatchIndirect -> {
                requireOutsideRenderPass("DispatchIndirect")
                dispatches++
                emit(
                    VulkanCall.DispatchIndirect(
                        resolver.bufferHandle(command.buffer),
                        command.offset,
                    ),
                )
            }
            is GpuCommand.CopyBuffer -> {
                requireOutsideRenderPass("CopyBuffer")
                emit(
                    VulkanCall.CopyBuffer(
                        resolver.bufferHandle(command.src),
                        resolver.bufferHandle(command.dst),
                        command.regions.map { Triple(it.srcOffset, it.dstOffset, it.size) },
                    ),
                )
            }
            is GpuCommand.CopyBufferToTexture -> {
                requireOutsideRenderPass("CopyBufferToTexture")
                emit(
                    VulkanCall.CopyBufferToImage(
                        resolver.bufferHandle(command.src),
                        resolver.textureHandle(command.dst),
                        command.bufferOffset,
                        command.region.dstMip,
                        command.region.width,
                        command.region.height,
                    ),
                )
            }
            is GpuCommand.CopyTextureToBuffer -> {
                requireOutsideRenderPass("CopyTextureToBuffer")
                emit(
                    VulkanCall.CopyImageToBuffer(
                        resolver.textureHandle(command.src),
                        resolver.bufferHandle(command.dst),
                        command.bufferOffset,
                        command.region.srcMip,
                        command.region.width,
                        command.region.height,
                    ),
                )
            }
            is GpuCommand.CopyTexture -> {
                requireOutsideRenderPass("CopyTexture")
                for (region in command.regions) {
                    emit(
                        VulkanCall.CopyImage(
                            resolver.textureHandle(command.src),
                            resolver.textureHandle(command.dst),
                            region.srcMip,
                            region.dstMip,
                            region.width,
                            region.height,
                        ),
                    )
                }
            }
            is GpuCommand.BlitTexture -> {
                requireOutsideRenderPass("BlitTexture")
                val srcExtent = resolver.textureExtent(command.src)
                val dstExtent = resolver.textureExtent(command.dst)
                emit(
                    VulkanCall.BlitImage(
                        src = resolver.textureHandle(command.src),
                        dst = resolver.textureHandle(command.dst),
                        srcMip = command.srcMip,
                        dstMip = command.dstMip,
                        srcWidth = maxOf(1, srcExtent.first shr command.srcMip),
                        srcHeight = maxOf(1, srcExtent.second shr command.srcMip),
                        dstWidth = maxOf(1, dstExtent.first shr command.dstMip),
                        dstHeight = maxOf(1, dstExtent.second shr command.dstMip),
                        filter = VulkanMapping.filterMode(command.filter),
                    ),
                )
            }
            is GpuCommand.ClearTexture -> {
                requireOutsideRenderPass("ClearTexture")
                emit(
                    VulkanCall.ClearColorImage(
                        resolver.textureHandle(command.texture),
                        command.color,
                        command.baseMip,
                        command.mipCount,
                    ),
                )
            }
            is GpuCommand.FillBuffer -> {
                requireOutsideRenderPass("FillBuffer")
                emit(
                    VulkanCall.FillBuffer(
                        resolver.bufferHandle(command.buffer),
                        command.offset,
                        command.size,
                        command.value,
                    ),
                )
            }
            is GpuCommand.UpdateBuffer -> {
                requireOutsideRenderPass("UpdateBuffer")
                if (command.data.size > 65536) {
                    unsupported(
                        "UpdateBuffer ${command.data.size}B",
                        "vkCmdUpdateBuffer is limited to 65536 bytes; use a staging copy",
                    )
                } else {
                    emit(
                        VulkanCall.UpdateBuffer(
                            resolver.bufferHandle(command.buffer),
                            command.offset,
                            command.data.copyOf(),
                        ),
                    )
                }
            }
            is GpuCommand.PipelineBarrier -> {
                requireOutsideRenderPass("PipelineBarrier")
                for (barrier in command.barriers) {
                    emitBarrier(barrier)
                }
            }
            is GpuCommand.MemoryBarrier -> {
                requireOutsideRenderPass("MemoryBarrier")
                emit(
                    VulkanCall.MemoryBarrier(
                        VulkanMapping.pipelineStages(command.srcStages),
                        VulkanMapping.pipelineStages(command.dstStages),
                        VulkanMapping.accessFlags(command.srcAccess),
                        VulkanMapping.accessFlags(command.dstAccess),
                    ),
                )
            }
            is GpuCommand.GenerateMipmaps -> {
                requireOutsideRenderPass("GenerateMipmaps")
                emitMipmapChain(command.texture)
            }
            is GpuCommand.BeginDebugLabel ->
                notes.add("BeginDebugLabel '${command.name}': VK_EXT_debug_utils not enabled, label dropped")
            is GpuCommand.EndDebugLabel ->
                notes.add("EndDebugLabel: VK_EXT_debug_utils not enabled, label dropped")
            is GpuCommand.InsertDebugMarker ->
                notes.add("InsertDebugMarker '${command.name}': VK_EXT_debug_utils not enabled, marker dropped")
            is GpuCommand.WriteTimestamp ->
                unsupported(
                    "WriteTimestamp pool=${command.queryPool} query=${command.query}",
                    "query pools are not registered with the Vulkan backend yet (MA3D-801)",
                )
            is GpuCommand.ResetQueryPool ->
                unsupported(
                    "ResetQueryPool pool=${command.queryPool}",
                    "query pools are not registered with the Vulkan backend yet (MA3D-801)",
                )
        }
    }

    private fun emitBarrier(barrier: ResourceBarrier) {
        if (!barrier.isTexture) {
            emit(
                VulkanCall.MemoryBarrier(
                    VulkanMapping.pipelineStages(barrier.srcStages),
                    VulkanMapping.pipelineStages(barrier.dstStages),
                    VulkanMapping.accessFlags(barrier.srcAccess),
                    VulkanMapping.accessFlags(barrier.dstAccess),
                ),
            )
            return
        }
        val texture = TextureHandle(barrier.resource)
        emit(
            VulkanCall.ImageBarrier(
                image = resolver.textureHandle(texture),
                aspectMask = ImageBarrierPlanner.aspectMaskFor(resolver.textureFormat(texture)),
                oldLayout = VulkanMapping.imageLayout(barrier.oldState),
                newLayout = VulkanMapping.imageLayout(barrier.newState),
                srcStageMask = VulkanMapping.pipelineStages(barrier.srcStages),
                dstStageMask = VulkanMapping.pipelineStages(barrier.dstStages),
                srcAccessMask = VulkanMapping.accessFlags(barrier.srcAccess),
                dstAccessMask = VulkanMapping.accessFlags(barrier.dstAccess),
                baseMip = barrier.baseMip,
                mipCount = barrier.mipCount,
            ),
        )
    }

    /**
     * Mipmap generation as a blit chain with layout transitions, the
     * standard recipe: each level transitions TRANSFER_DST -> TRANSFER_SRC
     * after being written, the last level ends SHADER_READ_ONLY. Assumes
     * the image starts in TRANSFER_DST_OPTIMAL (fresh upload state).
     */
    private fun emitMipmapChain(texture: TextureHandle) {
        val levels = resolver.textureMipLevels(texture)
        if (levels <= 1) {
            notes.add("GenerateMipmaps: texture has $levels mip level(s), nothing to generate")
            return
        }
        val extent = resolver.textureExtent(texture)
        val image = resolver.textureHandle(texture)
        for (level in 1 until levels) {
            emit(
                VulkanCall.ImageBarrier(
                    image = image,
                    aspectMask = VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                    oldLayout = VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    newLayout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    srcStageMask = VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    dstStageMask = VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    srcAccessMask = VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    dstAccessMask = VK10.VK_ACCESS_TRANSFER_READ_BIT,
                    baseMip = level - 1,
                    mipCount = 1,
                ),
            )
            emit(
                VulkanCall.BlitImage(
                    src = image,
                    dst = image,
                    srcMip = level - 1,
                    dstMip = level,
                    srcWidth = maxOf(1, extent.first shr (level - 1)),
                    srcHeight = maxOf(1, extent.second shr (level - 1)),
                    dstWidth = maxOf(1, extent.first shr level),
                    dstHeight = maxOf(1, extent.second shr level),
                    filter = VK10.VK_FILTER_LINEAR,
                ),
            )
        }
        emit(
            VulkanCall.ImageBarrier(
                image = image,
                aspectMask = VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                oldLayout = VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                newLayout = VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                srcStageMask = VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                dstStageMask = VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                srcAccessMask = VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                dstAccessMask = VK10.VK_ACCESS_SHADER_READ_BIT,
                baseMip = levels - 1,
                mipCount = 1,
            ),
        )
        // Earlier levels are still TRANSFER_SRC; move them to shader read.
        emit(
            VulkanCall.ImageBarrier(
                image = image,
                aspectMask = VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                oldLayout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                newLayout = VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                srcStageMask = VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                dstStageMask = VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                srcAccessMask = VK10.VK_ACCESS_TRANSFER_READ_BIT,
                dstAccessMask = VK10.VK_ACCESS_SHADER_READ_BIT,
                baseMip = 0,
                mipCount = levels - 1,
            ),
        )
    }
}

/** Records mapped [VulkanCall]s into a real command buffer. */
public object VulkanCallExecutor {
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    public fun record(
        commandBuffer: VkCommandBuffer,
        calls: List<VulkanCall>,
    ) {
        for (call in calls) {
            when (call) {
                is VulkanCall.BeginRenderPass -> recordBeginRenderPass(commandBuffer, call)
                is VulkanCall.EndRenderPass -> VK10.vkCmdEndRenderPass(commandBuffer)
                is VulkanCall.NextSubpass ->
                    VK10.vkCmdNextSubpass(commandBuffer, VK10.VK_SUBPASS_CONTENTS_INLINE)
                is VulkanCall.BindPipeline -> VK10.vkCmdBindPipeline(commandBuffer, call.bindPoint, call.pipeline)
                is VulkanCall.BindDescriptorSets ->
                    MemoryStack.stackPush().use { stack ->
                        val sets = stack.mallocLong(call.sets.size)
                        call.sets.forEach { sets.put(it) }
                        sets.flip()
                        val dynamicOffsets =
                            if (call.dynamicOffsets.isEmpty()) {
                                null
                            } else {
                                val offsets = stack.mallocInt(call.dynamicOffsets.size)
                                call.dynamicOffsets.forEach { offsets.put(it) }
                                offsets.flip()
                                offsets
                            }
                        VK10.vkCmdBindDescriptorSets(
                            commandBuffer,
                            call.bindPoint,
                            call.layout,
                            call.firstSet,
                            sets,
                            dynamicOffsets,
                        )
                    }
                is VulkanCall.BindVertexBuffers ->
                    MemoryStack.stackPush().use { stack ->
                        val buffers = stack.mallocLong(call.buffers.size)
                        call.buffers.forEach { buffers.put(it) }
                        buffers.flip()
                        val offsets = stack.mallocLong(call.offsets.size)
                        call.offsets.forEach { offsets.put(it) }
                        offsets.flip()
                        VK10.vkCmdBindVertexBuffers(commandBuffer, call.firstBinding, buffers, offsets)
                    }
                is VulkanCall.BindIndexBuffer ->
                    VK10.vkCmdBindIndexBuffer(commandBuffer, call.buffer, call.offset, call.indexType)
                is VulkanCall.SetViewport ->
                    MemoryStack.stackPush().use { stack ->
                        val viewport =
                            VkViewport
                                .calloc(1, stack)
                                .x(call.viewport.x)
                                .y(call.viewport.y)
                                .width(call.viewport.width)
                                .height(call.viewport.height)
                                .minDepth(call.viewport.minDepth)
                                .maxDepth(call.viewport.maxDepth)
                        VK10.vkCmdSetViewport(commandBuffer, 0, viewport)
                    }
                is VulkanCall.SetScissor ->
                    MemoryStack.stackPush().use { stack ->
                        val scissor = VkRect2D.calloc(1, stack)
                        scissor.offset().x(call.scissor.x).y(call.scissor.y)
                        scissor.extent().width(call.scissor.width).height(call.scissor.height)
                        VK10.vkCmdSetScissor(commandBuffer, 0, scissor)
                    }
                is VulkanCall.SetBlendConstants ->
                    MemoryStack.stackPush().use { stack ->
                        val constants = stack.mallocFloat(4)
                        constants.put(0, call.color.r)
                        constants.put(1, call.color.g)
                        constants.put(2, call.color.b)
                        constants.put(3, call.color.a)
                        VK10.vkCmdSetBlendConstants(commandBuffer, constants)
                    }
                is VulkanCall.SetDepthBias ->
                    VK10.vkCmdSetDepthBias(commandBuffer, call.constant, call.clamp, call.slope)
                is VulkanCall.SetStencilReference ->
                    VK10.vkCmdSetStencilReference(
                        commandBuffer,
                        VK10.VK_STENCIL_FRONT_AND_BACK,
                        call.reference,
                    )
                is VulkanCall.PushConstants ->
                    MemoryStack.stackPush().use { stack ->
                        val buffer = stack.malloc(call.data.size)
                        buffer.put(call.data)
                        buffer.flip()
                        VK10.vkCmdPushConstants(
                            commandBuffer,
                            call.layout,
                            call.stageFlags,
                            call.offset,
                            buffer,
                        )
                    }
                is VulkanCall.Draw ->
                    VK10.vkCmdDraw(
                        commandBuffer,
                        call.vertexCount,
                        call.instanceCount,
                        call.firstVertex,
                        call.firstInstance,
                    )
                is VulkanCall.DrawIndexed ->
                    VK10.vkCmdDrawIndexed(
                        commandBuffer,
                        call.indexCount,
                        call.instanceCount,
                        call.firstIndex,
                        call.vertexOffset,
                        call.firstInstance,
                    )
                is VulkanCall.DrawIndirect ->
                    if (call.indexed) {
                        VK10.vkCmdDrawIndexedIndirect(
                            commandBuffer,
                            call.buffer,
                            call.offset,
                            call.drawCount,
                            call.stride,
                        )
                    } else {
                        VK10.vkCmdDrawIndirect(
                            commandBuffer,
                            call.buffer,
                            call.offset,
                            call.drawCount,
                            call.stride,
                        )
                    }
                is VulkanCall.Dispatch ->
                    VK10.vkCmdDispatch(commandBuffer, call.groupsX, call.groupsY, call.groupsZ)
                is VulkanCall.DispatchIndirect ->
                    VK10.vkCmdDispatchIndirect(commandBuffer, call.buffer, call.offset)
                is VulkanCall.CopyBuffer ->
                    MemoryStack.stackPush().use { stack ->
                        val regions = VkBufferCopy.calloc(call.regions.size, stack)
                        call.regions.forEachIndexed { index, region ->
                            regions[index]
                                .srcOffset(region.first)
                                .dstOffset(region.second)
                                .size(region.third)
                        }
                        VK10.vkCmdCopyBuffer(commandBuffer, call.src, call.dst, regions)
                    }
                is VulkanCall.CopyBufferToImage ->
                    MemoryStack.stackPush().use { stack ->
                        val region = bufferImageRegion(stack, call.bufferOffset, call.mipLevel, call.width, call.height)
                        VK10.vkCmdCopyBufferToImage(
                            commandBuffer,
                            call.src,
                            call.dst,
                            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                            region,
                        )
                    }
                is VulkanCall.CopyImageToBuffer ->
                    MemoryStack.stackPush().use { stack ->
                        val region = bufferImageRegion(stack, call.bufferOffset, call.mipLevel, call.width, call.height)
                        VK10.vkCmdCopyImageToBuffer(
                            commandBuffer,
                            call.src,
                            VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            call.dst,
                            region,
                        )
                    }
                is VulkanCall.CopyImage ->
                    MemoryStack.stackPush().use { stack ->
                        val region = VkImageCopy.calloc(1, stack)
                        region
                            .srcSubresource()
                            .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                            .mipLevel(call.srcMip)
                            .baseArrayLayer(0)
                            .layerCount(1)
                        region
                            .srcOffset()
                            .x(0)
                            .y(0)
                            .z(0)
                        region
                            .dstSubresource()
                            .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                            .mipLevel(call.dstMip)
                            .baseArrayLayer(0)
                            .layerCount(1)
                        region
                            .dstOffset()
                            .x(0)
                            .y(0)
                            .z(0)
                        region
                            .extent()
                            .width(call.width)
                            .height(call.height)
                            .depth(1)
                        VK10.vkCmdCopyImage(
                            commandBuffer,
                            call.src,
                            VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            call.dst,
                            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                            region,
                        )
                    }
                is VulkanCall.BlitImage -> recordBlit(commandBuffer, call)
                is VulkanCall.ClearColorImage ->
                    MemoryStack.stackPush().use { stack ->
                        val clearColor =
                            VkClearColorValue
                                .calloc(stack)
                                .float32(0, call.color.r)
                                .float32(1, call.color.g)
                                .float32(2, call.color.b)
                                .float32(3, call.color.a)
                        val range =
                            VkImageSubresourceRange
                                .calloc(1, stack)
                                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                .baseMipLevel(call.baseMip)
                                .levelCount(call.mipCount)
                                .baseArrayLayer(0)
                                .layerCount(1)
                        VK10.vkCmdClearColorImage(
                            commandBuffer,
                            call.image,
                            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                            clearColor,
                            range,
                        )
                    }
                is VulkanCall.FillBuffer ->
                    VK10.vkCmdFillBuffer(commandBuffer, call.buffer, call.offset, call.size, call.value)
                is VulkanCall.UpdateBuffer ->
                    MemoryStack.stackPush().use { stack ->
                        val buffer = stack.malloc(call.data.size)
                        buffer.put(call.data)
                        buffer.flip()
                        VK10.vkCmdUpdateBuffer(commandBuffer, call.buffer, call.offset, buffer)
                    }
                is VulkanCall.ImageBarrier -> recordImageBarrier(commandBuffer, call)
                is VulkanCall.MemoryBarrier ->
                    MemoryStack.stackPush().use { stack ->
                        val barrier =
                            VkMemoryBarrier
                                .calloc(1, stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                                .srcAccessMask(call.srcAccessMask)
                                .dstAccessMask(call.dstAccessMask)
                        VK10.vkCmdPipelineBarrier(
                            commandBuffer,
                            call.srcStageMask,
                            call.dstStageMask,
                            0,
                            barrier,
                            null,
                            null,
                        )
                    }
                is VulkanCall.Unsupported ->
                    throw IllegalStateException(
                        "cannot record unsupported call ${call.description}: ${call.reason}",
                    )
            }
        }
    }

    private fun bufferImageRegion(
        stack: MemoryStack,
        bufferOffset: Long,
        mipLevel: Int,
        width: Int,
        height: Int,
    ): VkBufferImageCopy.Buffer {
        val region = VkBufferImageCopy.calloc(1, stack)
        region.bufferOffset(bufferOffset).bufferRowLength(0).bufferImageHeight(0)
        region
            .imageSubresource()
            .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
            .mipLevel(mipLevel)
            .baseArrayLayer(0)
            .layerCount(1)
        region
            .imageOffset()
            .x(0)
            .y(0)
            .z(0)
        region
            .imageExtent()
            .width(width)
            .height(height)
            .depth(1)
        return region
    }

    private fun recordBeginRenderPass(
        commandBuffer: VkCommandBuffer,
        call: VulkanCall.BeginRenderPass,
    ) {
        MemoryStack.stackPush().use { stack ->
            val clearValues = VkClearValue.calloc(call.attachmentCount, stack)
            for (index in 0 until call.attachmentCount) {
                val isDepthSlot = call.hasDepth && index == call.attachmentCount - 1
                if (isDepthSlot) {
                    clearValues[index].depthStencil().depth(call.clearDepth).stencil(call.clearStencil)
                } else {
                    val color = call.clearColors.getOrElse(index) { Color.BLACK }
                    clearValues[index].color().float32(0, color.r)
                    clearValues[index].color().float32(1, color.g)
                    clearValues[index].color().float32(2, color.b)
                    clearValues[index].color().float32(3, color.a)
                }
            }
            val beginInfo =
                VkRenderPassBeginInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO)
                    .renderPass(call.renderPass)
                    .framebuffer(call.framebuffer)
                    .pClearValues(clearValues)
            beginInfo
                .renderArea()
                .offset()
                .x(0)
                .y(0)
            beginInfo
                .renderArea()
                .extent()
                .width(call.width)
                .height(call.height)
            VK10.vkCmdBeginRenderPass(commandBuffer, beginInfo, VK10.VK_SUBPASS_CONTENTS_INLINE)
        }
    }

    private fun recordBlit(
        commandBuffer: VkCommandBuffer,
        call: VulkanCall.BlitImage,
    ) {
        MemoryStack.stackPush().use { stack ->
            val region = VkImageBlit.calloc(1, stack)
            region
                .srcSubresource()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .mipLevel(call.srcMip)
                .baseArrayLayer(0)
                .layerCount(1)
            region
                .srcOffsets(0)
                .x(0)
                .y(0)
                .z(0)
            region
                .srcOffsets(1)
                .x(call.srcWidth)
                .y(call.srcHeight)
                .z(1)
            region
                .dstSubresource()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .mipLevel(call.dstMip)
                .baseArrayLayer(0)
                .layerCount(1)
            region
                .dstOffsets(0)
                .x(0)
                .y(0)
                .z(0)
            region
                .dstOffsets(1)
                .x(call.dstWidth)
                .y(call.dstHeight)
                .z(1)
            VK10.vkCmdBlitImage(
                commandBuffer,
                call.src,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                call.dst,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                region,
                call.filter,
            )
        }
    }

    private fun recordImageBarrier(
        commandBuffer: VkCommandBuffer,
        call: VulkanCall.ImageBarrier,
    ) {
        MemoryStack.stackPush().use { stack ->
            val barrier =
                VkImageMemoryBarrier
                    .calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                    .oldLayout(call.oldLayout)
                    .newLayout(call.newLayout)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(call.image)
                    .srcAccessMask(call.srcAccessMask)
                    .dstAccessMask(call.dstAccessMask)
            barrier
                .subresourceRange()
                .aspectMask(call.aspectMask)
                .baseMipLevel(call.baseMip)
                .levelCount(call.mipCount)
                .baseArrayLayer(0)
                .layerCount(1)
            VK10.vkCmdPipelineBarrier(
                commandBuffer,
                call.srcStageMask,
                call.dstStageMask,
                0,
                null,
                null,
                barrier,
            )
        }
    }
}
