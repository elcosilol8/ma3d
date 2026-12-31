package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.AccessKind
import dev.ma3d.renderpbr.BufferHandle
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.DescriptorSetHandle
import dev.ma3d.renderpbr.FramebufferHandle
import dev.ma3d.renderpbr.GpuCommand
import dev.ma3d.renderpbr.GpuCommandBuffer
import dev.ma3d.renderpbr.IndexType
import dev.ma3d.renderpbr.PipelineHandle
import dev.ma3d.renderpbr.PrimitiveTopology
import dev.ma3d.renderpbr.RenderPassHandle
import dev.ma3d.renderpbr.SamplerHandle
import dev.ma3d.renderpbr.TextureHandle

/**
 * Translation of recorded render-pbr [GpuCommand]s to real OpenGL calls.
 *
 * The mapper is pure: it asks a [GlResourceResolver] for driver names and
 * pipeline facts and emits [GlCall] data. The GL backend's resolver returns
 * live names (and creates VAOs on demand); tests use a fake resolver and
 * assert the exact call sequence headless. Anything GL 3.3 cannot express
 * becomes a declared [GlCall.Unsupported] with the reason, never a silent
 * drop: compute dispatch and indirect draws are emitted but flagged as
 * requiring GL 4.3/4.0, query pools and subpasses are reported.
 */
public data class RenderPassGlInfo(
    public val colorAttachmentCount: Int,
    public val hasDepth: Boolean,
    public val hasStencil: Boolean,
)

public data class DescriptorGlBinding(
    public val binding: Int,
    public val kind: DescriptorKind,
    public val buffer: Int = 0,
    public val bufferOffset: Long = 0,
    public val bufferRange: Long = 0,
    public val texture: Int = 0,
    public val textureTarget: Int = 0,
    public val sampler: Int = 0,
)

public interface GlResourceResolver {
    public fun bufferName(handle: BufferHandle): Int

    public fun textureName(handle: TextureHandle): Int

    public fun textureTarget(handle: TextureHandle): Int

    public fun textureExtent(handle: TextureHandle): Pair<Int, Int>

    public fun textureFormatInfo(handle: TextureHandle): GlFormatInfo

    public fun samplerName(handle: SamplerHandle): Int

    public fun programName(pipeline: PipelineHandle): Int

    public fun pipelineState(pipeline: PipelineHandle): GlPipelineState

    public fun pipelineTopology(pipeline: PipelineHandle): PrimitiveTopology

    public fun isComputePipeline(pipeline: PipelineHandle): Boolean

    public fun framebufferName(handle: FramebufferHandle): Int

    public fun framebufferExtent(handle: FramebufferHandle): Pair<Int, Int>

    public fun renderPassInfo(handle: RenderPassHandle): RenderPassGlInfo

    public fun descriptorBindings(set: DescriptorSetHandle): List<DescriptorGlBinding>

    /**
     * VAO capturing [pipeline]'s vertex layout over [vertexBuffers] and
     * [indexBuffer]. The real resolver creates/caches it; fakes return a
     * deterministic id. 0 means "no VAO" (fullscreen-style draws).
     */
    public fun vertexArrayFor(
        pipeline: PipelineHandle?,
        vertexBuffers: List<BufferHandle>,
        vertexOffsets: List<Long>,
        indexBuffer: BufferHandle?,
    ): Int
}

public data class GlMappingResult(
    public val calls: List<GlCall>,
    public val unsupported: List<GlCall.Unsupported>,
    public val notes: List<String>,
    public val drawCalls: Int,
    public val stateChanges: Int,
) {
    public val isFullySupported: Boolean
        get() = unsupported.isEmpty()
}

/** Stateful mapper for one command stream; create one per submission. */
public class GlCommandMapper(
    private val resolver: GlResourceResolver,
    private val glVersion: GlVersion = GlVersion.GL_3_3,
) {
    private val calls: MutableList<GlCall> = mutableListOf()
    private val notes: MutableList<String> = mutableListOf()
    private var currentPipeline: PipelineHandle? = null
    private var currentPipelineState: GlPipelineState? = null
    private var currentTopology: PrimitiveTopology = PrimitiveTopology.TRIANGLE_LIST
    private var dynamicState: GlDynamicState = GlDynamicState()
    private var framebufferHeight: Int = 1
    private var vertexBuffers: List<BufferHandle> = emptyList()
    private var vertexOffsets: List<Long> = emptyList()
    private var indexBuffer: BufferHandle? = null
    private var indexType: IndexType = IndexType.UINT32
    private var boundVertexArray: Int = -1
    private var drawCalls: Int = 0
    private var inRenderPass: Boolean = false

    public fun map(buffer: GpuCommandBuffer): GlMappingResult {
        for (command in buffer.commands) {
            mapCommand(command)
        }
        val unsupported = calls.filterIsInstance<GlCall.Unsupported>()
        val stateChanges = calls.count { it !is GlCall.DrawArrays && it !is GlCall.DrawElements }
        return GlMappingResult(calls.toList(), unsupported, notes.toList(), drawCalls, stateChanges)
    }

    private fun emit(call: GlCall) {
        calls.add(call)
    }

    private fun unsupported(
        description: String,
        reason: String,
    ) {
        emit(GlCall.Unsupported(description, reason))
    }

    // Exhaustive dispatch over the sealed GpuCommand hierarchy: splitting
    // it would scatter the translation table without reducing complexity.
    @Suppress("CyclomaticComplexMethod")
    private fun mapCommand(command: GpuCommand) {
        when (command) {
            is GpuCommand.BeginRenderPass -> beginRenderPass(command)
            is GpuCommand.EndRenderPass -> {
                inRenderPass = false
                emit(GlCall.BindFramebuffer(GL_FRAMEBUFFER, 0))
                boundVertexArray = -1
            }
            is GpuCommand.NextSubpass ->
                notes.add("NextSubpass: GL has no subpasses; attachments stay bound, nothing emitted")
            is GpuCommand.BindGraphicsPipeline -> bindPipeline(command.pipeline)
            is GpuCommand.BindComputePipeline -> bindPipeline(command.pipeline)
            is GpuCommand.BindDescriptorSets -> bindDescriptorSets(command)
            is GpuCommand.BindVertexBuffers -> {
                vertexBuffers = command.buffers
                vertexOffsets = command.offsets
                boundVertexArray = -1
            }
            is GpuCommand.BindIndexBuffer -> {
                indexBuffer = command.buffer
                indexType = command.indexType
                boundVertexArray = -1
            }
            is GpuCommand.SetViewport -> updateDynamic(dynamicState.copy(viewport = command.viewport))
            is GpuCommand.SetScissor -> updateDynamic(dynamicState.copy(scissor = command.scissor))
            is GpuCommand.SetBlendConstants -> updateDynamic(dynamicState.copy(blendConstants = command.color))
            is GpuCommand.SetDepthBias ->
                updateDynamic(
                    dynamicState.copy(
                        depthBiasConstant = command.constant,
                        depthBiasSlope = command.slope,
                    ),
                )
            is GpuCommand.SetStencilReference -> updateDynamic(dynamicState.copy(stencilReference = command.reference))
            is GpuCommand.PushConstants -> pushConstants(command)
            is GpuCommand.Draw -> draw(command)
            is GpuCommand.DrawIndexed -> drawIndexed(command)
            is GpuCommand.DrawIndirect -> drawIndirect(command)
            is GpuCommand.Dispatch -> dispatch(command)
            is GpuCommand.DispatchIndirect ->
                unsupported("DispatchIndirect", "needs GL 4.3 compute + indirect dispatch; not in the 3.3 baseline")
            is GpuCommand.CopyBuffer -> copyBuffer(command)
            is GpuCommand.CopyBufferToTexture -> copyBufferToTexture(command)
            is GpuCommand.CopyTextureToBuffer -> copyTextureToBuffer(command)
            is GpuCommand.CopyTexture -> copyTexture(command)
            is GpuCommand.BlitTexture -> blitTexture(command)
            is GpuCommand.ClearTexture ->
                unsupported(
                    "ClearTexture",
                    "glClearTexImage needs GL 4.4; clear via a framebuffer pass on the 3.3 baseline",
                )
            is GpuCommand.FillBuffer ->
                emit(
                    GlCall.ClearBufferData(
                        resolver.bufferName(command.buffer),
                        command.offset,
                        command.size,
                        command.value,
                    ),
                )
            is GpuCommand.UpdateBuffer ->
                emit(
                    GlCall.BufferSubData(
                        GL_COPY_WRITE_BUFFER,
                        resolver.bufferName(command.buffer),
                        command.offset,
                        command.data.copyOf(),
                    ),
                )
            is GpuCommand.PipelineBarrier -> {
                val bits = command.barriers.fold(0) { acc, barrier -> acc or accessBits(barrier.dstAccess) }
                emit(GlCall.MemoryBarrier(bits))
            }
            is GpuCommand.MemoryBarrier -> emit(GlCall.MemoryBarrier(accessBits(command.dstAccess)))
            is GpuCommand.GenerateMipmaps ->
                emit(
                    GlCall.GenerateMipmaps(
                        resolver.textureTarget(command.texture),
                        resolver.textureName(command.texture),
                    ),
                )
            is GpuCommand.BeginDebugLabel -> emit(GlCall.DebugLabel(command.name))
            is GpuCommand.EndDebugLabel -> emit(GlCall.EndDebugLabel)
            is GpuCommand.InsertDebugMarker -> {
                emit(GlCall.DebugLabel(command.name))
                emit(GlCall.EndDebugLabel)
            }
            is GpuCommand.WriteTimestamp ->
                unsupported("WriteTimestamp", "timer query pools are not exposed by this layer yet")
            is GpuCommand.ResetQueryPool ->
                unsupported("ResetQueryPool", "query pools are not exposed by this layer yet")
        }
    }

    private fun beginRenderPass(command: GpuCommand.BeginRenderPass) {
        val info = resolver.renderPassInfo(command.renderPass)
        val (width, height) = resolver.framebufferExtent(command.framebuffer)
        framebufferHeight = height
        inRenderPass = true
        emit(GlCall.BindFramebuffer(GL_FRAMEBUFFER, resolver.framebufferName(command.framebuffer)))
        val clear = command.clearColors.firstOrNull()
        if (clear != null && info.colorAttachmentCount > 0) {
            emit(GlCall.ClearColor(clear.r, clear.g, clear.b, clear.a))
        }
        if (info.hasDepth) emit(GlCall.ClearDepth(command.clearDepth.toDouble()))
        if (info.hasStencil) emit(GlCall.ClearStencil(command.clearStencil))
        val mask =
            GlEnums.clearMask(
                color = info.colorAttachmentCount > 0,
                depth = info.hasDepth,
                stencil = info.hasStencil,
            )
        if (mask != 0) emit(GlCall.Clear(mask))
        if (command.clearColors.size > 1) {
            notes.add(
                "BeginRenderPass: ${command.clearColors.size} clear colors; GL 3.3 path clears all " +
                    "attachments with the first (per-attachment glClearBufferfv is a follow-up)",
            )
        }
        val area = command.renderArea
        val viewport =
            if (area != null) {
                dev.ma3d.renderpbr.Viewport(
                    area.x.toFloat(),
                    area.y.toFloat(),
                    area.width.toFloat(),
                    area.height.toFloat(),
                )
            } else {
                ViewportMath.fullViewport(width, height)
            }
        dynamicState = GlDynamicState(viewport = viewport, scissor = area)
        val rect = ViewportMath.toGlViewport(viewport, height)
        emit(GlCall.ViewportCall(rect.x, rect.y, rect.width, rect.height))
        if (area != null) {
            emit(GlCall.Enable(GlStateDiff.GL_SCISSOR_TEST))
            val scissor = ViewportMath.toGlScissor(area, height)
            emit(GlCall.ScissorCall(scissor.x, scissor.y, scissor.width, scissor.height))
        } else {
            emit(GlCall.Disable(GlStateDiff.GL_SCISSOR_TEST))
        }
        boundVertexArray = -1
    }

    private fun bindPipeline(pipeline: PipelineHandle) {
        currentPipeline = pipeline
        currentTopology = resolver.pipelineTopology(pipeline)
        emit(GlCall.BindProgram(resolver.programName(pipeline)))
        if (!resolver.isComputePipeline(pipeline)) {
            val target = resolver.pipelineState(pipeline)
            GlStateDiff.diff(currentPipelineState, target).forEach(::emit)
            currentPipelineState = target
        }
        boundVertexArray = -1
    }

    private fun bindDescriptorSets(command: GpuCommand.BindDescriptorSets) {
        var dynamicIndex = 0
        command.sets.forEachIndexed { setOffset, set ->
            val setIndex = command.firstSet + setOffset
            for (binding in resolver.descriptorBindings(set)) {
                val slot = setIndex * DESCRIPTOR_SLOTS_PER_SET + binding.binding
                when (binding.kind) {
                    DescriptorKind.UNIFORM_BUFFER ->
                        emit(
                            GlCall.BindBufferRange(
                                GL_UNIFORM_BUFFER,
                                slot,
                                binding.buffer,
                                binding.bufferOffset + dynamicOffset(command, dynamicIndex++),
                                binding.bufferRange,
                            ),
                        )
                    DescriptorKind.STORAGE_BUFFER ->
                        if (glVersion >= GlVersion(4, 3)) {
                            emit(
                                GlCall.BindBufferRange(
                                    GL_SHADER_STORAGE_BUFFER,
                                    slot,
                                    binding.buffer,
                                    binding.bufferOffset + dynamicOffset(command, dynamicIndex++),
                                    binding.bufferRange,
                                ),
                            )
                        } else {
                            unsupported("BindDescriptorSets(storage)", "storage buffers need GL 4.3, context is $glVersion")
                        }
                    DescriptorKind.SAMPLED_TEXTURE,
                    DescriptorKind.COMBINED_TEXTURE_SAMPLER,
                    DescriptorKind.INPUT_ATTACHMENT,
                    -> {
                        emit(GlCall.ActiveTexture(GL_TEXTURE0 + slot))
                        emit(GlCall.BindTexture(binding.textureTarget, binding.texture))
                        if (binding.sampler != 0) emit(GlCall.BindSampler(slot, binding.sampler))
                    }
                    DescriptorKind.STORAGE_TEXTURE ->
                        unsupported("BindDescriptorSets(storageTexture)", "image units need GL 4.2, context is $glVersion")
                    DescriptorKind.SAMPLER ->
                        emit(GlCall.BindSampler(slot, binding.sampler))
                }
            }
        }
    }

    private fun dynamicOffset(
        command: GpuCommand.BindDescriptorSets,
        index: Int,
    ): Long = command.dynamicOffsets.getOrNull(index)?.toLong() ?: 0L

    private fun updateDynamic(next: GlDynamicState) {
        GlStateDiff.diffDynamic(dynamicState, next, framebufferHeight).forEach(::emit)
        dynamicState = next
    }

    private fun pushConstants(command: GpuCommand.PushConstants) {
        val pipeline = currentPipeline
        if (pipeline == null) {
            unsupported("PushConstants", "no pipeline bound; nowhere to upload the constants")
            return
        }
        emit(
            GlCall.UniformPushConstants(
                resolver.programName(pipeline),
                command.offset,
                command.data.copyOf(),
            ),
        )
        notes.add("PushConstants emulated as uPushConstants vec4-array uniform upload")
    }

    private fun ensureVertexArray() {
        val vao = resolver.vertexArrayFor(currentPipeline, vertexBuffers, vertexOffsets, indexBuffer)
        if (vao != boundVertexArray) {
            emit(GlCall.BindVertexArray(vao))
            boundVertexArray = vao
        }
    }

    private fun draw(command: GpuCommand.Draw) {
        ensureVertexArray()
        drawCalls++
        val mode = GlEnums.topology(currentTopology)
        if (command.instanceCount > 1 || command.firstInstance > 0) {
            if (command.firstInstance > 0) {
                notes.add("Draw firstInstance=${command.firstInstance}: GL 3.3 has no base instance; drawn from 0")
            }
            emit(GlCall.DrawArraysInstanced(mode, command.firstVertex, command.vertexCount, command.instanceCount))
        } else {
            emit(GlCall.DrawArrays(mode, command.firstVertex, command.vertexCount))
        }
    }

    private fun drawIndexed(command: GpuCommand.DrawIndexed) {
        ensureVertexArray()
        drawCalls++
        val mode = GlEnums.topology(currentTopology)
        val offsetBytes = command.firstIndex.toLong() * indexType.bytesPerIndex
        if (command.vertexOffset != 0) {
            emit(
                GlCall.DrawElementsBaseVertex(
                    mode,
                    command.indexCount,
                    GlEnums.indexType(indexType),
                    offsetBytes,
                    command.vertexOffset,
                    command.instanceCount,
                ),
            )
        } else if (command.instanceCount > 1) {
            emit(
                GlCall.DrawElementsInstanced(
                    mode,
                    command.indexCount,
                    GlEnums.indexType(indexType),
                    offsetBytes,
                    command.instanceCount,
                ),
            )
        } else {
            emit(GlCall.DrawElements(mode, command.indexCount, GlEnums.indexType(indexType), offsetBytes))
        }
    }

    private fun drawIndirect(command: GpuCommand.DrawIndirect) {
        if (glVersion < GlVersion(4, 0)) {
            unsupported("DrawIndirect", "indirect draws need GL 4.0, context is $glVersion")
            return
        }
        ensureVertexArray()
        emit(GlCall.BindBuffer(GL_DRAW_INDIRECT_BUFFER, resolver.bufferName(command.buffer)))
        drawCalls += command.drawCount
        for (i in 0 until command.drawCount) {
            emit(
                GlCall.DrawIndirect(
                    GlEnums.topology(currentTopology),
                    command.offset + i.toLong() * command.stride,
                    command.indexed,
                    GlEnums.indexType(indexType),
                ),
            )
        }
    }

    private fun dispatch(command: GpuCommand.Dispatch) {
        if (glVersion < GlVersion(4, 3)) {
            unsupported(
                "Dispatch(${command.groupsX}x${command.groupsY}x${command.groupsZ})",
                "compute shaders need GL 4.3, context is $glVersion",
            )
            return
        }
        emit(GlCall.DispatchCompute(command.groupsX, command.groupsY, command.groupsZ))
    }

    private fun copyBuffer(command: GpuCommand.CopyBuffer) {
        val src = resolver.bufferName(command.src)
        val dst = resolver.bufferName(command.dst)
        for (region in command.regions) {
            emit(GlCall.CopyBufferSubData(src, dst, region.srcOffset, region.dstOffset, region.size))
        }
    }

    private fun copyBufferToTexture(command: GpuCommand.CopyBufferToTexture) {
        val info = resolver.textureFormatInfo(command.dst)
        emit(
            GlCall.TexSubImageFromBuffer(
                texture = resolver.textureName(command.dst),
                target = resolver.textureTarget(command.dst),
                mip = command.region.dstMip,
                width = command.region.width,
                height = command.region.height,
                format = info.format,
                type = info.type,
                buffer = resolver.bufferName(command.src),
                bufferOffset = command.bufferOffset,
            ),
        )
    }

    private fun copyTextureToBuffer(command: GpuCommand.CopyTextureToBuffer) {
        val info = resolver.textureFormatInfo(command.src)
        emit(
            GlCall.GetTexImageToBuffer(
                texture = resolver.textureName(command.src),
                target = resolver.textureTarget(command.src),
                mip = command.region.srcMip,
                format = info.format,
                type = info.type,
                buffer = resolver.bufferName(command.dst),
                bufferOffset = command.bufferOffset,
            ),
        )
    }

    private fun copyTexture(command: GpuCommand.CopyTexture) {
        for (region in command.regions) {
            emit(
                GlCall.CopyTextureCall(
                    srcTexture = resolver.textureName(command.src),
                    srcTarget = resolver.textureTarget(command.src),
                    dstTexture = resolver.textureName(command.dst),
                    dstTarget = resolver.textureTarget(command.dst),
                    width = region.width,
                    height = region.height,
                ),
            )
        }
    }

    private fun blitTexture(command: GpuCommand.BlitTexture) {
        val (srcWidth, srcHeight) = resolver.textureExtent(command.src)
        val (dstWidth, dstHeight) = resolver.textureExtent(command.dst)
        emit(
            GlCall.BlitTextureCall(
                srcTexture = resolver.textureName(command.src),
                srcTarget = resolver.textureTarget(command.src),
                dstTexture = resolver.textureName(command.dst),
                dstTarget = resolver.textureTarget(command.dst),
                srcWidth = srcWidth shr command.srcMip,
                srcHeight = srcHeight shr command.srcMip,
                dstWidth = dstWidth shr command.dstMip,
                dstHeight = dstHeight shr command.dstMip,
                filter = GlEnums.filterMode(command.filter, null),
            ),
        )
    }

    public companion object {
        public const val GL_FRAMEBUFFER: Int = 0x8D40
        public const val GL_UNIFORM_BUFFER: Int = 0x8A11
        public const val GL_SHADER_STORAGE_BUFFER: Int = 0x90D2
        public const val GL_DRAW_INDIRECT_BUFFER: Int = 0x8F3F
        public const val GL_COPY_WRITE_BUFFER: Int = 0x8F37
        public const val GL_TEXTURE0: Int = 0x84C0

        /** Descriptor slots reserved per set when flattening to GL bindings. */
        public const val DESCRIPTOR_SLOTS_PER_SET: Int = 16

        public fun accessBits(access: Set<AccessKind>): Int {
            var bits = 0
            for (kind in access) {
                bits = bits or
                    when (kind) {
                        AccessKind.SHADER_WRITE, AccessKind.SHADER_READ -> GL_SHADER_IMAGE_ACCESS_BARRIER_BIT
                        AccessKind.UNIFORM_READ -> GL_UNIFORM_BARRIER_BIT
                        AccessKind.VERTEX_ATTRIBUTE_READ, AccessKind.INDEX_READ -> GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT
                        AccessKind.COLOR_ATTACHMENT_WRITE, AccessKind.COLOR_ATTACHMENT_READ -> GL_FRAMEBUFFER_BARRIER_BIT
                        AccessKind.TRANSFER_WRITE, AccessKind.TRANSFER_READ -> GL_TEXTURE_UPDATE_BARRIER_BIT
                        AccessKind.INDIRECT_COMMAND_READ -> GL_COMMAND_BARRIER_BIT
                        AccessKind.MEMORY_WRITE, AccessKind.MEMORY_READ -> GL_ALL_BARRIER_BITS
                        else -> 0
                    }
            }
            return bits
        }

        public const val GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT: Int = 0x00000001
        public const val GL_UNIFORM_BARRIER_BIT: Int = 0x00000004
        public const val GL_TEXTURE_UPDATE_BARRIER_BIT: Int = 0x00000100
        public const val GL_FRAMEBUFFER_BARRIER_BIT: Int = 0x00000400
        public const val GL_SHADER_IMAGE_ACCESS_BARRIER_BIT: Int = 0x00000020
        public const val GL_COMMAND_BARRIER_BIT: Int = 0x00000040
        public const val GL_ALL_BARRIER_BITS: Int = 0xFFFFFFFF.toInt()
    }
}
