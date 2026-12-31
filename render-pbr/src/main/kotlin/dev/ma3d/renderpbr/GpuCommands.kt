package dev.ma3d.renderpbr

import dev.ma3d.math.Vec3
import dev.ma3d.render.Color

/**
 * Recorded GPU command stream shared by every backend.
 *
 * A [GpuCommandBuffer] is immutable data: the Vulkan/OpenGL recorders in
 * platform-jvm translate it to API calls, the CPU executor runs it directly,
 * and the validator replays its state machine to catch the classic mistakes
 * (draw outside a pass, dispatch inside one, unbound index buffer, descriptor
 * set incompatible with the bound pipeline) before any driver sees them.
 */

public enum class IndexType(
    public val bytesPerIndex: Int,
) {
    UINT16(2),
    UINT32(4),
}

public data class Viewport(
    public val x: Float = 0f,
    public val y: Float = 0f,
    public val width: Float,
    public val height: Float,
    public val minDepth: Float = 0f,
    public val maxDepth: Float = 1f,
) {
    init {
        require(width > 0f && height > 0f) { "viewport extent must be positive" }
        require(minDepth in 0f..1f && maxDepth in 0f..1f) { "viewport depth range must be in [0, 1]" }
    }
}

public data class ScissorRect(
    public val x: Int = 0,
    public val y: Int = 0,
    public val width: Int,
    public val height: Int,
) {
    init {
        require(x >= 0 && y >= 0 && width > 0 && height > 0) { "scissor must be positive and inside the framebuffer origin" }
    }

    public fun intersect(other: ScissorRect): ScissorRect? {
        val left = maxOf(x, other.x)
        val top = maxOf(y, other.y)
        val right = minOf(x + width, other.x + other.width)
        val bottom = minOf(y + height, other.y + other.height)
        return if (right > left && bottom > top) ScissorRect(left, top, right - left, bottom - top) else null
    }

    public fun contains(
        px: Int,
        py: Int,
    ): Boolean = px in x until x + width && py in y until y + height
}

public data class BufferCopyRegion(
    public val srcOffset: Long,
    public val dstOffset: Long,
    public val size: Long,
) {
    init {
        require(srcOffset >= 0 && dstOffset >= 0 && size > 0) { "copy region fields must be positive" }
    }
}

public data class TextureCopyRegion(
    public val srcMip: Int = 0,
    public val srcLayer: Int = 0,
    public val dstMip: Int = 0,
    public val dstLayer: Int = 0,
    public val width: Int,
    public val height: Int,
    public val depth: Int = 1,
) {
    init {
        require(width > 0 && height > 0 && depth > 0) { "texture copy extent must be positive" }
        require(srcMip >= 0 && dstMip >= 0 && srcLayer >= 0 && dstLayer >= 0) { "mip/layer must be >= 0" }
    }
}

/** Indirect draw arguments, byte-compatible with VkDrawIndirectCommand. */
public data class IndirectDrawArgs(
    public val vertexCount: Int,
    public val instanceCount: Int = 1,
    public val firstVertex: Int = 0,
    public val firstInstance: Int = 0,
) {
    public fun pack(): ByteArray {
        val out = ByteArray(16)
        writeLe32(out, 0, vertexCount)
        writeLe32(out, 4, instanceCount)
        writeLe32(out, 8, firstVertex)
        writeLe32(out, 12, firstInstance)
        return out
    }

    public companion object {
        public const val STRIDE_BYTES: Int = 16

        public fun unpack(
            bytes: ByteArray,
            offset: Int = 0,
        ): IndirectDrawArgs {
            require(offset + STRIDE_BYTES <= bytes.size) { "indirect args out of range" }
            return IndirectDrawArgs(
                readLe32(bytes, offset),
                readLe32(bytes, offset + 4),
                readLe32(bytes, offset + 8),
                readLe32(bytes, offset + 12),
            )
        }
    }
}

public data class IndirectIndexedArgs(
    public val indexCount: Int,
    public val instanceCount: Int = 1,
    public val firstIndex: Int = 0,
    public val vertexOffset: Int = 0,
    public val firstInstance: Int = 0,
) {
    public fun pack(): ByteArray {
        val out = ByteArray(20)
        writeLe32(out, 0, indexCount)
        writeLe32(out, 4, instanceCount)
        writeLe32(out, 8, firstIndex)
        writeLe32(out, 12, vertexOffset)
        writeLe32(out, 16, firstInstance)
        return out
    }

    public companion object {
        public const val STRIDE_BYTES: Int = 20

        public fun unpack(
            bytes: ByteArray,
            offset: Int = 0,
        ): IndirectIndexedArgs {
            require(offset + STRIDE_BYTES <= bytes.size) { "indirect indexed args out of range" }
            return IndirectIndexedArgs(
                readLe32(bytes, offset),
                readLe32(bytes, offset + 4),
                readLe32(bytes, offset + 8),
                readLe32(bytes, offset + 12),
                readLe32(bytes, offset + 16),
            )
        }
    }
}

private fun writeLe32(
    out: ByteArray,
    offset: Int,
    value: Int,
) {
    out[offset] = (value and 0xFF).toByte()
    out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    out[offset + 2] = ((value ushr 16) and 0xFF).toByte()
    out[offset + 3] = ((value ushr 24) and 0xFF).toByte()
}

private fun readLe32(
    bytes: ByteArray,
    offset: Int,
): Int =
    (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or ((bytes[offset + 3].toInt() and 0xFF) shl 24)

public sealed interface GpuCommand {
    public data class BeginRenderPass(
        public val renderPass: RenderPassHandle,
        public val framebuffer: FramebufferHandle,
        public val clearColors: List<Color> = listOf(Color.BLACK),
        public val clearDepth: Float = 1f,
        public val clearStencil: Int = 0,
        public val renderArea: ScissorRect? = null,
    ) : GpuCommand

    public data object EndRenderPass : GpuCommand

    public data object NextSubpass : GpuCommand

    public data class BindGraphicsPipeline(
        public val pipeline: PipelineHandle,
    ) : GpuCommand

    public data class BindComputePipeline(
        public val pipeline: PipelineHandle,
    ) : GpuCommand

    public data class BindDescriptorSets(
        public val firstSet: Int,
        public val sets: List<DescriptorSetHandle>,
        public val dynamicOffsets: List<Int> = emptyList(),
        public val compute: Boolean = false,
    ) : GpuCommand {
        init {
            require(firstSet >= 0 && sets.isNotEmpty()) { "bind needs firstSet >= 0 and at least one set" }
        }
    }

    public data class BindVertexBuffers(
        public val firstBinding: Int,
        public val buffers: List<BufferHandle>,
        public val offsets: List<Long> = List(buffers.size) { 0L },
    ) : GpuCommand {
        init {
            require(firstBinding >= 0 && buffers.isNotEmpty() && offsets.size == buffers.size) { "vertex buffer bind shape mismatch" }
        }
    }

    public data class BindIndexBuffer(
        public val buffer: BufferHandle,
        public val offset: Long = 0,
        public val indexType: IndexType = IndexType.UINT32,
    ) : GpuCommand

    public data class SetViewport(
        public val viewport: Viewport,
    ) : GpuCommand

    public data class SetScissor(
        public val scissor: ScissorRect,
    ) : GpuCommand

    public data class SetBlendConstants(
        public val color: Color,
    ) : GpuCommand

    public data class SetDepthBias(
        public val constant: Float,
        public val slope: Float,
        public val clamp: Float = 0f,
    ) : GpuCommand

    public data class SetStencilReference(
        public val reference: Int,
    ) : GpuCommand

    public class PushConstants(
        public val stage: ShaderStage,
        public val offset: Int,
        public val data: ByteArray,
    ) : GpuCommand {
        init {
            require(offset >= 0 && offset % 4 == 0 && data.isNotEmpty() && data.size % 4 == 0) {
                "push constants need 4-byte aligned offset and size"
            }
            require(offset + data.size <= 256) { "push constants exceed 256 bytes" }
        }

        override fun equals(other: Any?): Boolean =
            other is PushConstants && stage == other.stage && offset == other.offset && data.contentEquals(other.data)

        override fun hashCode(): Int = 31 * (31 * stage.hashCode() + offset) + data.contentHashCode()

        override fun toString(): String = "PushConstants($stage, offset=$offset, ${data.size}B)"
    }

    public data class Draw(
        public val vertexCount: Int,
        public val instanceCount: Int = 1,
        public val firstVertex: Int = 0,
        public val firstInstance: Int = 0,
    ) : GpuCommand {
        init {
            require(vertexCount > 0 && instanceCount > 0 && firstVertex >= 0 && firstInstance >= 0) { "draw counts must be positive" }
        }
    }

    public data class DrawIndexed(
        public val indexCount: Int,
        public val instanceCount: Int = 1,
        public val firstIndex: Int = 0,
        public val vertexOffset: Int = 0,
        public val firstInstance: Int = 0,
    ) : GpuCommand {
        init {
            require(indexCount > 0 && instanceCount > 0 && firstIndex >= 0 && firstInstance >= 0) { "indexed draw counts must be positive" }
        }
    }

    public data class DrawIndirect(
        public val buffer: BufferHandle,
        public val offset: Long = 0,
        public val drawCount: Int = 1,
        public val stride: Int = IndirectDrawArgs.STRIDE_BYTES,
        public val indexed: Boolean = false,
    ) : GpuCommand {
        init {
            require(offset >= 0 && drawCount > 0 && stride >= 16) { "indirect draw fields out of range" }
        }
    }

    public data class Dispatch(
        public val groupsX: Int,
        public val groupsY: Int = 1,
        public val groupsZ: Int = 1,
    ) : GpuCommand {
        init {
            require(groupsX > 0 && groupsY > 0 && groupsZ > 0) { "dispatch groups must be positive" }
        }
    }

    public data class DispatchIndirect(
        public val buffer: BufferHandle,
        public val offset: Long = 0,
    ) : GpuCommand

    public data class CopyBuffer(
        public val src: BufferHandle,
        public val dst: BufferHandle,
        public val regions: List<BufferCopyRegion>,
    ) : GpuCommand {
        init {
            require(regions.isNotEmpty()) { "copy needs regions" }
        }
    }

    public data class CopyBufferToTexture(
        public val src: BufferHandle,
        public val dst: TextureHandle,
        public val bufferOffset: Long,
        public val region: TextureCopyRegion,
    ) : GpuCommand

    public data class CopyTextureToBuffer(
        public val src: TextureHandle,
        public val dst: BufferHandle,
        public val bufferOffset: Long,
        public val region: TextureCopyRegion,
    ) : GpuCommand

    public data class CopyTexture(
        public val src: TextureHandle,
        public val dst: TextureHandle,
        public val regions: List<TextureCopyRegion>,
    ) : GpuCommand {
        init {
            require(regions.isNotEmpty()) { "copy needs regions" }
        }
    }

    public data class BlitTexture(
        public val src: TextureHandle,
        public val dst: TextureHandle,
        public val srcMip: Int = 0,
        public val dstMip: Int = 0,
        public val filter: FilterMode = FilterMode.LINEAR,
    ) : GpuCommand

    public data class ClearTexture(
        public val texture: TextureHandle,
        public val color: Color,
        public val baseMip: Int = 0,
        public val mipCount: Int = -1,
    ) : GpuCommand

    public data class FillBuffer(
        public val buffer: BufferHandle,
        public val offset: Long,
        public val size: Long,
        public val value: Int,
    ) : GpuCommand {
        init {
            require(offset >= 0 && size > 0 && offset % 4L == 0L && size % 4L == 0L) { "fill needs 4-byte alignment" }
        }
    }

    public class UpdateBuffer(
        public val buffer: BufferHandle,
        public val offset: Long,
        public val data: ByteArray,
    ) : GpuCommand {
        init {
            require(offset >= 0 && data.isNotEmpty()) { "update needs offset >= 0 and data" }
        }

        override fun equals(other: Any?): Boolean =
            other is UpdateBuffer && buffer == other.buffer && offset == other.offset && data.contentEquals(other.data)

        override fun hashCode(): Int = 31 * (31 * buffer.hashCode() + offset.hashCode()) + data.contentHashCode()

        override fun toString(): String = "UpdateBuffer($buffer, offset=$offset, ${data.size}B)"
    }

    public data class PipelineBarrier(
        public val barriers: List<ResourceBarrier>,
    ) : GpuCommand {
        init {
            require(barriers.isNotEmpty()) { "barrier command needs barriers" }
        }
    }

    public data class MemoryBarrier(
        public val srcStages: Set<PipelineStage>,
        public val dstStages: Set<PipelineStage>,
        public val srcAccess: Set<AccessKind>,
        public val dstAccess: Set<AccessKind>,
    ) : GpuCommand

    public data class GenerateMipmaps(
        public val texture: TextureHandle,
    ) : GpuCommand

    public data class BeginDebugLabel(
        public val name: String,
        public val color: Vec3 = Vec3.ONE,
    ) : GpuCommand

    public data object EndDebugLabel : GpuCommand

    public data class InsertDebugMarker(
        public val name: String,
    ) : GpuCommand

    public data class WriteTimestamp(
        public val queryPool: Int,
        public val query: Int,
        public val stage: PipelineStage = PipelineStage.BOTTOM_OF_PIPE,
    ) : GpuCommand

    public data class ResetQueryPool(
        public val queryPool: Int,
        public val firstQuery: Int,
        public val queryCount: Int,
    ) : GpuCommand
}

public data class CommandBufferStats(
    public val commandCount: Int,
    public val drawCalls: Int,
    public val indexedDrawCalls: Int,
    public val indirectDrawCalls: Int,
    public val verticesSubmitted: Long,
    public val indicesSubmitted: Long,
    public val instancesSubmitted: Long,
    public val dispatches: Int,
    public val workgroups: Long,
    public val renderPasses: Int,
    public val pipelineBinds: Int,
    public val descriptorBinds: Int,
    public val barriers: Int,
    public val copyBytes: Long,
    public val debugLabels: Int,
)

/** Immutable recorded command stream plus derived statistics and a stable fingerprint. */
public class GpuCommandBuffer(
    commands: List<GpuCommand>,
    public val label: String = "",
) {
    public val commands: List<GpuCommand> = commands.toList()

    public val size: Int get() = commands.size
    public val isEmpty: Boolean get() = commands.isEmpty()

    public fun stats(): CommandBufferStats {
        var draws = 0
        var indexed = 0
        var indirect = 0
        var vertices = 0L
        var indices = 0L
        var instances = 0L
        var dispatches = 0
        var workgroups = 0L
        var passes = 0
        var pipelineBinds = 0
        var descriptorBinds = 0
        var barriers = 0
        var copyBytes = 0L
        var labels = 0
        for (command in commands) {
            when (command) {
                is GpuCommand.Draw -> {
                    draws++
                    vertices += command.vertexCount.toLong() * command.instanceCount
                    instances += command.instanceCount
                }
                is GpuCommand.DrawIndexed -> {
                    indexed++
                    indices += command.indexCount.toLong() * command.instanceCount
                    instances += command.instanceCount
                }
                is GpuCommand.DrawIndirect -> indirect += command.drawCount
                is GpuCommand.Dispatch -> {
                    dispatches++
                    workgroups += command.groupsX.toLong() * command.groupsY * command.groupsZ
                }
                is GpuCommand.DispatchIndirect -> dispatches++
                is GpuCommand.BeginRenderPass -> passes++
                is GpuCommand.BindGraphicsPipeline, is GpuCommand.BindComputePipeline -> pipelineBinds++
                is GpuCommand.BindDescriptorSets -> descriptorBinds++
                is GpuCommand.PipelineBarrier -> barriers += command.barriers.size
                is GpuCommand.MemoryBarrier -> barriers++
                is GpuCommand.CopyBuffer -> copyBytes += command.regions.sumOf { it.size }
                is GpuCommand.UpdateBuffer -> copyBytes += command.data.size
                is GpuCommand.BeginDebugLabel -> labels++
                else -> Unit
            }
        }
        return CommandBufferStats(
            commands.size,
            draws,
            indexed,
            indirect,
            vertices,
            indices,
            instances,
            dispatches,
            workgroups,
            passes,
            pipelineBinds,
            descriptorBinds,
            barriers,
            copyBytes,
            labels,
        )
    }

    /** FNV-1a over the binary encoding; identical streams hash identically. */
    public fun fingerprint(): String {
        val bytes = GpuCommandCodec.encode(this)
        var hash = -3750763034362895579L
        for (byte in bytes) {
            hash = hash xor (byte.toLong() and 0xFF)
            hash *= 1099511628211L
        }
        return hash.toULong().toString(16).padStart(16, '0')
    }

    /**
     * Drops provably redundant state commands: rebinding the same pipeline or
     * descriptor sets, and re-setting identical viewport/scissor/blend state.
     * Returns the optimized buffer and how many commands were removed.
     */
    public fun optimize(): Pair<GpuCommandBuffer, Int> {
        val out = ArrayList<GpuCommand>(commands.size)
        var lastGraphics: PipelineHandle? = null
        var lastCompute: PipelineHandle? = null
        var lastViewport: Viewport? = null
        var lastScissor: ScissorRect? = null
        var lastBlend: Color? = null
        val lastSets = HashMap<Pair<Boolean, Int>, List<DescriptorSetHandle>>()
        var removed = 0
        for (command in commands) {
            val redundant =
                when (command) {
                    is GpuCommand.BindGraphicsPipeline -> (command.pipeline == lastGraphics).also { lastGraphics = command.pipeline }
                    is GpuCommand.BindComputePipeline -> (command.pipeline == lastCompute).also { lastCompute = command.pipeline }
                    is GpuCommand.SetViewport -> (command.viewport == lastViewport).also { lastViewport = command.viewport }
                    is GpuCommand.SetScissor -> (command.scissor == lastScissor).also { lastScissor = command.scissor }
                    is GpuCommand.SetBlendConstants -> (command.color == lastBlend).also { lastBlend = command.color }
                    is GpuCommand.BindDescriptorSets -> {
                        val key = command.compute to command.firstSet
                        val same = lastSets[key] == command.sets && command.dynamicOffsets.isEmpty()
                        lastSets[key] = command.sets
                        same
                    }
                    is GpuCommand.BeginRenderPass -> {
                        lastViewport = null
                        lastScissor = null
                        false
                    }
                    else -> false
                }
            if (redundant) removed++ else out.add(command)
        }
        return GpuCommandBuffer(out, label) to removed
    }
}
