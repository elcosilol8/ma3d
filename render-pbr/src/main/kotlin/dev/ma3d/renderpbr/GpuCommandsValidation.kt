package dev.ma3d.renderpbr

import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

public data class ValidationError(
    public val commandIndex: Int,
    public val message: String,
)

/**
 * Replays the command state machine and reports every violation instead of
 * throwing on the first, so a broken frame can be debugged in one pass.
 */
public object GpuCommandValidator {
    // detekt: exhaustive command dispatch; splitting would scatter one dispatch table.
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    public fun validate(
        buffer: GpuCommandBuffer,
        registry: GpuResourceRegistry? = null,
    ): List<ValidationError> {
        val errors = ArrayList<ValidationError>()
        var inPass = false
        var passHandle: RenderPassHandle? = null
        var subpass = 0
        var graphicsPipeline: PipelineHandle? = null
        var computePipeline: PipelineHandle? = null
        var indexBound = false
        var vertexBound = false
        var viewportSet = false
        var labelDepth = 0

        fun error(
            index: Int,
            message: String,
        ) {
            errors.add(ValidationError(index, message))
        }
        buffer.commands.forEachIndexed { index, command ->
            when (command) {
                is GpuCommand.BeginRenderPass -> {
                    if (inPass) error(index, "beginRenderPass inside a render pass")
                    inPass = true
                    passHandle = command.renderPass
                    subpass = 0
                    viewportSet = false
                    if (registry != null) {
                        runCatching {
                            val pass = registry.renderPass(command.renderPass)
                            val fbPass = registry.framebufferRenderPass(command.framebuffer)
                            if (!pass.compatibleWith(registry.renderPass(fbPass))) {
                                error(index, "framebuffer render pass incompatible with begun pass")
                            }
                            if (command.clearColors.size < pass.colorAttachments.size) {
                                error(
                                    index,
                                    "only ${command.clearColors.size} clear colors for ${pass.colorAttachments.size} attachments",
                                )
                            }
                        }.onFailure { error(index, "beginRenderPass: ${it.message}") }
                    }
                }
                is GpuCommand.EndRenderPass -> {
                    if (!inPass) error(index, "endRenderPass without a pass")
                    inPass = false
                    passHandle = null
                }
                is GpuCommand.NextSubpass -> {
                    if (!inPass) error(index, "nextSubpass outside a pass")
                    subpass++
                    if (registry != null && passHandle != null) {
                        runCatching {
                            if (subpass >= registry.renderPass(passHandle!!).subpassCount) error(index, "subpass $subpass out of range")
                        }.onFailure { error(index, "nextSubpass: ${it.message}") }
                    }
                }
                is GpuCommand.BindGraphicsPipeline -> {
                    graphicsPipeline = command.pipeline
                    if (registry != null) {
                        runCatching {
                            val desc = registry.graphicsPipeline(command.pipeline)
                            val passOk =
                                !inPass ||
                                    passHandle == null ||
                                    registry.renderPass(desc.renderPass).compatibleWith(registry.renderPass(passHandle!!))
                            if (!passOk) {
                                error(index, "pipeline render pass incompatible with current pass")
                            }
                        }.onFailure { error(index, "bindGraphicsPipeline: ${it.message}") }
                    }
                }
                is GpuCommand.BindComputePipeline -> {
                    computePipeline = command.pipeline
                    if (registry != null) {
                        runCatching { registry.computePipeline(command.pipeline) }
                            .onFailure { error(index, "bindComputePipeline: ${it.message}") }
                    }
                }
                is GpuCommand.BindDescriptorSets -> {
                    val pipeline = if (command.compute) computePipeline else graphicsPipeline
                    if (pipeline == null) {
                        error(index, "descriptor bind without a ${if (command.compute) "compute" else "graphics"} pipeline")
                    }
                    if (registry != null && pipeline != null) {
                        runCatching {
                            val layouts =
                                if (command.compute) {
                                    registry.computePipeline(pipeline).descriptorLayouts
                                } else {
                                    registry.graphicsPipeline(pipeline).descriptorLayouts
                                }
                            command.sets.forEachIndexed { i, set ->
                                val slot = command.firstSet + i
                                if (slot !in layouts.indices) {
                                    error(index, "descriptor set slot $slot beyond pipeline layout count ${layouts.size}")
                                } else if (!registry.descriptorSetLayout(set).compatibleWith(layouts[slot])) {
                                    error(index, "descriptor set $slot layout incompatible with pipeline")
                                }
                                val unwritten = registry.unwrittenBindings(set)
                                if (unwritten.isNotEmpty()) error(index, "descriptor set $slot has unwritten bindings $unwritten")
                            }
                        }.onFailure { error(index, "bindDescriptorSets: ${it.message}") }
                    }
                }
                is GpuCommand.BindVertexBuffers -> {
                    vertexBound = true
                    if (registry != null) {
                        command.buffers.forEach { handle ->
                            runCatching {
                                if (BufferUsage.VERTEX !in registry.buffer(handle).usage) error(index, "vertex buffer lacks VERTEX usage")
                            }.onFailure { error(index, "bindVertexBuffers: ${it.message}") }
                        }
                    }
                }
                is GpuCommand.BindIndexBuffer -> {
                    indexBound = true
                    if (registry != null) {
                        runCatching {
                            val desc = registry.buffer(command.buffer)
                            if (BufferUsage.INDEX !in desc.usage) error(index, "index buffer lacks INDEX usage")
                            if (command.offset >= desc.sizeBytes) error(index, "index buffer offset beyond size")
                        }.onFailure { error(index, "bindIndexBuffer: ${it.message}") }
                    }
                }
                is GpuCommand.SetViewport -> viewportSet = true
                is GpuCommand.Draw, is GpuCommand.DrawIndexed, is GpuCommand.DrawIndirect -> {
                    if (!inPass) error(index, "draw outside a render pass")
                    if (graphicsPipeline == null) error(index, "draw without a graphics pipeline")
                    if (!viewportSet) error(index, "draw without a viewport")
                    if (command is GpuCommand.DrawIndexed && !indexBound) error(index, "indexed draw without an index buffer")
                    if (registry != null && graphicsPipeline != null) {
                        runCatching {
                            if (registry.graphicsPipeline(graphicsPipeline!!).vertexLayout != null && !vertexBound) {
                                error(index, "draw with vertex layout but no vertex buffer bound")
                            }
                        }.onFailure { error(index, "draw: ${it.message}") }
                    }
                }
                is GpuCommand.Dispatch, is GpuCommand.DispatchIndirect -> {
                    if (inPass) error(index, "dispatch inside a render pass")
                    if (computePipeline == null) error(index, "dispatch without a compute pipeline")
                }
                is GpuCommand.CopyBuffer, is GpuCommand.CopyBufferToTexture, is GpuCommand.CopyTextureToBuffer,
                is GpuCommand.CopyTexture, is GpuCommand.BlitTexture, is GpuCommand.ClearTexture,
                is GpuCommand.FillBuffer, is GpuCommand.UpdateBuffer, is GpuCommand.GenerateMipmaps,
                -> if (inPass) error(index, "transfer/clear command inside a render pass")
                is GpuCommand.BeginDebugLabel -> labelDepth++
                is GpuCommand.EndDebugLabel -> {
                    labelDepth--
                    if (labelDepth < 0) error(index, "endDebugLabel without begin")
                }
                else -> Unit
            }
        }
        if (inPass) error(buffer.size, "render pass never ended")
        if (labelDepth > 0) error(buffer.size, "$labelDepth debug label(s) never closed")
        return errors
    }
}

/**
 * Fluent recorder that fails fast on state-machine mistakes while recording,
 * so invalid streams are caught at the call site instead of at submit time.
 */
public class GpuCommandBuilder(
    public val label: String = "",
) {
    private val commands = ArrayList<GpuCommand>()
    private var inPass = false
    private var graphicsPipeline: PipelineHandle? = null
    private var computePipeline: PipelineHandle? = null
    private var indexBound = false

    public val size: Int get() = commands.size

    public fun add(command: GpuCommand): GpuCommandBuilder {
        when (command) {
            is GpuCommand.BeginRenderPass -> {
                check(!inPass) { "already inside a render pass" }
                inPass = true
            }
            is GpuCommand.EndRenderPass -> {
                check(inPass) { "endRenderPass without begin" }
                inPass = false
            }
            is GpuCommand.BindGraphicsPipeline -> graphicsPipeline = command.pipeline
            is GpuCommand.BindComputePipeline -> computePipeline = command.pipeline
            is GpuCommand.BindIndexBuffer -> indexBound = true
            is GpuCommand.Draw, is GpuCommand.DrawIndirect -> {
                check(inPass) { "draw outside a render pass" }
                check(graphicsPipeline != null) { "draw without a graphics pipeline" }
            }
            is GpuCommand.DrawIndexed -> {
                check(inPass && graphicsPipeline != null) { "indexed draw needs pass + pipeline" }
                check(indexBound) { "indexed draw without an index buffer" }
            }
            is GpuCommand.Dispatch, is GpuCommand.DispatchIndirect -> {
                check(!inPass) { "dispatch inside a render pass" }
                check(computePipeline != null) { "dispatch without a compute pipeline" }
            }
            else -> Unit
        }
        commands.add(command)
        return this
    }

    public fun beginPass(
        pass: RenderPassHandle,
        framebuffer: FramebufferHandle,
        clearColors: List<Color> = listOf(Color.BLACK),
        clearDepth: Float = 1f,
    ): GpuCommandBuilder = add(GpuCommand.BeginRenderPass(pass, framebuffer, clearColors, clearDepth))

    public fun endPass(): GpuCommandBuilder = add(GpuCommand.EndRenderPass)

    public fun bindPipeline(pipeline: PipelineHandle): GpuCommandBuilder = add(GpuCommand.BindGraphicsPipeline(pipeline))

    public fun bindCompute(pipeline: PipelineHandle): GpuCommandBuilder = add(GpuCommand.BindComputePipeline(pipeline))

    public fun bindSets(
        firstSet: Int,
        vararg sets: DescriptorSetHandle,
    ): GpuCommandBuilder = add(GpuCommand.BindDescriptorSets(firstSet, sets.toList()))

    public fun viewport(
        width: Float,
        height: Float,
    ): GpuCommandBuilder = add(GpuCommand.SetViewport(Viewport(width = width, height = height)))

    public fun scissor(
        width: Int,
        height: Int,
    ): GpuCommandBuilder = add(GpuCommand.SetScissor(ScissorRect(width = width, height = height)))

    public fun draw(
        vertexCount: Int,
        instanceCount: Int = 1,
    ): GpuCommandBuilder = add(GpuCommand.Draw(vertexCount, instanceCount))

    public fun drawIndexed(
        indexCount: Int,
        instanceCount: Int = 1,
    ): GpuCommandBuilder = add(GpuCommand.DrawIndexed(indexCount, instanceCount))

    public fun dispatch(
        x: Int,
        y: Int = 1,
        z: Int = 1,
    ): GpuCommandBuilder = add(GpuCommand.Dispatch(x, y, z))

    public fun barrier(barrier: ResourceBarrier): GpuCommandBuilder = add(GpuCommand.PipelineBarrier(listOf(barrier)))

    public fun debugLabel(name: String): GpuCommandBuilder = add(GpuCommand.BeginDebugLabel(name))

    public fun endDebugLabel(): GpuCommandBuilder = add(GpuCommand.EndDebugLabel)

    public fun build(): GpuCommandBuffer {
        check(!inPass) { "cannot build with an open render pass" }
        return GpuCommandBuffer(commands, label)
    }

    public fun reset(): GpuCommandBuilder {
        commands.clear()
        inPass = false
        graphicsPipeline = null
        computePipeline = null
        indexBound = false
        return this
    }
}

/**
 * Deterministic binary encoding of a command stream (magic "M3CB", version 1).
 * Used for fingerprints, golden-file diffs and replay captures on disk.
 */
public object GpuCommandCodec {
    public const val MAGIC: Int = 0x4D334342
    public const val VERSION: Int = 1

    public fun encode(buffer: GpuCommandBuffer): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        out.writeInt(MAGIC)
        out.writeInt(VERSION)
        out.writeUTF(buffer.label)
        out.writeInt(buffer.commands.size)
        for (command in buffer.commands) writeCommand(out, command)
        out.flush()
        return bytes.toByteArray()
    }

    public fun decode(bytes: ByteArray): GpuCommandBuffer {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        require(input.readInt() == MAGIC) { "bad command buffer magic" }
        val version = input.readInt()
        require(version == VERSION) { "unsupported command buffer version $version" }
        val label = input.readUTF()
        val count = input.readInt()
        require(count >= 0) { "negative command count" }
        val commands = ArrayList<GpuCommand>(count)
        repeat(count) { commands.add(readCommand(input)) }
        require(input.available() == 0) { "trailing bytes in command buffer" }
        return GpuCommandBuffer(commands, label)
    }

    private fun writeHandle(
        out: DataOutputStream,
        handle: GpuHandle,
    ) {
        out.writeInt(handle.index)
        out.writeInt(handle.generation)
    }

    private fun readHandle(input: DataInputStream): GpuHandle = GpuHandle(input.readInt(), input.readInt())

    private fun writeColor(
        out: DataOutputStream,
        color: Color,
    ) {
        out.writeFloat(color.r)
        out.writeFloat(color.g)
        out.writeFloat(color.b)
        out.writeFloat(color.a)
    }

    private fun readColor(input: DataInputStream): Color = Color(input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat())

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private fun writeCommand(
        out: DataOutputStream,
        command: GpuCommand,
    ) {
        when (command) {
            is GpuCommand.BeginRenderPass -> {
                out.writeByte(1)
                writeHandle(out, command.renderPass.handle)
                writeHandle(out, command.framebuffer.handle)
                out.writeInt(command.clearColors.size)
                command.clearColors.forEach { writeColor(out, it) }
                out.writeFloat(command.clearDepth)
                out.writeInt(command.clearStencil)
                out.writeBoolean(command.renderArea != null)
                command.renderArea?.let {
                    out.writeInt(it.x)
                    out.writeInt(it.y)
                    out.writeInt(it.width)
                    out.writeInt(it.height)
                }
            }
            is GpuCommand.EndRenderPass -> out.writeByte(2)
            is GpuCommand.NextSubpass -> out.writeByte(3)
            is GpuCommand.BindGraphicsPipeline -> {
                out.writeByte(4)
                writeHandle(out, command.pipeline.handle)
            }
            is GpuCommand.BindComputePipeline -> {
                out.writeByte(5)
                writeHandle(out, command.pipeline.handle)
            }
            is GpuCommand.BindDescriptorSets -> {
                out.writeByte(6)
                out.writeInt(command.firstSet)
                out.writeBoolean(command.compute)
                out.writeInt(command.sets.size)
                command.sets.forEach { writeHandle(out, it.handle) }
                out.writeInt(command.dynamicOffsets.size)
                command.dynamicOffsets.forEach { out.writeInt(it) }
            }
            is GpuCommand.BindVertexBuffers -> {
                out.writeByte(7)
                out.writeInt(command.firstBinding)
                out.writeInt(command.buffers.size)
                command.buffers.forEachIndexed { i, handle ->
                    writeHandle(out, handle.handle)
                    out.writeLong(command.offsets[i])
                }
            }
            is GpuCommand.BindIndexBuffer -> {
                out.writeByte(8)
                writeHandle(out, command.buffer.handle)
                out.writeLong(command.offset)
                out.writeInt(command.indexType.ordinal)
            }
            is GpuCommand.SetViewport -> {
                out.writeByte(9)
                val v = command.viewport
                out.writeFloat(v.x)
                out.writeFloat(v.y)
                out.writeFloat(v.width)
                out.writeFloat(v.height)
                out.writeFloat(v.minDepth)
                out.writeFloat(v.maxDepth)
            }
            is GpuCommand.SetScissor -> {
                out.writeByte(10)
                val s = command.scissor
                out.writeInt(s.x)
                out.writeInt(s.y)
                out.writeInt(s.width)
                out.writeInt(s.height)
            }
            is GpuCommand.SetBlendConstants -> {
                out.writeByte(11)
                writeColor(out, command.color)
            }
            is GpuCommand.SetDepthBias -> {
                out.writeByte(12)
                out.writeFloat(command.constant)
                out.writeFloat(command.slope)
                out.writeFloat(command.clamp)
            }
            is GpuCommand.SetStencilReference -> {
                out.writeByte(13)
                out.writeInt(command.reference)
            }
            is GpuCommand.PushConstants -> {
                out.writeByte(14)
                out.writeInt(command.stage.ordinal)
                out.writeInt(command.offset)
                out.writeInt(command.data.size)
                out.write(command.data)
            }
            is GpuCommand.Draw -> {
                out.writeByte(15)
                out.writeInt(command.vertexCount)
                out.writeInt(command.instanceCount)
                out.writeInt(command.firstVertex)
                out.writeInt(command.firstInstance)
            }
            is GpuCommand.DrawIndexed -> {
                out.writeByte(16)
                out.writeInt(command.indexCount)
                out.writeInt(command.instanceCount)
                out.writeInt(command.firstIndex)
                out.writeInt(command.vertexOffset)
                out.writeInt(command.firstInstance)
            }
            is GpuCommand.DrawIndirect -> {
                out.writeByte(17)
                writeHandle(out, command.buffer.handle)
                out.writeLong(command.offset)
                out.writeInt(command.drawCount)
                out.writeInt(command.stride)
                out.writeBoolean(command.indexed)
            }
            is GpuCommand.Dispatch -> {
                out.writeByte(18)
                out.writeInt(command.groupsX)
                out.writeInt(command.groupsY)
                out.writeInt(command.groupsZ)
            }
            is GpuCommand.DispatchIndirect -> {
                out.writeByte(19)
                writeHandle(out, command.buffer.handle)
                out.writeLong(command.offset)
            }
            is GpuCommand.CopyBuffer -> {
                out.writeByte(20)
                writeHandle(out, command.src.handle)
                writeHandle(out, command.dst.handle)
                out.writeInt(command.regions.size)
                command.regions.forEach {
                    out.writeLong(it.srcOffset)
                    out.writeLong(it.dstOffset)
                    out.writeLong(it.size)
                }
            }
            is GpuCommand.CopyBufferToTexture -> {
                out.writeByte(21)
                writeHandle(out, command.src.handle)
                writeHandle(out, command.dst.handle)
                out.writeLong(command.bufferOffset)
                writeTextureRegion(out, command.region)
            }
            is GpuCommand.CopyTextureToBuffer -> {
                out.writeByte(22)
                writeHandle(out, command.src.handle)
                writeHandle(out, command.dst.handle)
                out.writeLong(command.bufferOffset)
                writeTextureRegion(out, command.region)
            }
            is GpuCommand.CopyTexture -> {
                out.writeByte(23)
                writeHandle(out, command.src.handle)
                writeHandle(out, command.dst.handle)
                out.writeInt(command.regions.size)
                command.regions.forEach { writeTextureRegion(out, it) }
            }
            is GpuCommand.BlitTexture -> {
                out.writeByte(24)
                writeHandle(out, command.src.handle)
                writeHandle(out, command.dst.handle)
                out.writeInt(command.srcMip)
                out.writeInt(command.dstMip)
                out.writeInt(command.filter.ordinal)
            }
            is GpuCommand.ClearTexture -> {
                out.writeByte(25)
                writeHandle(out, command.texture.handle)
                writeColor(out, command.color)
                out.writeInt(command.baseMip)
                out.writeInt(command.mipCount)
            }
            is GpuCommand.FillBuffer -> {
                out.writeByte(26)
                writeHandle(out, command.buffer.handle)
                out.writeLong(command.offset)
                out.writeLong(command.size)
                out.writeInt(command.value)
            }
            is GpuCommand.UpdateBuffer -> {
                out.writeByte(27)
                writeHandle(out, command.buffer.handle)
                out.writeLong(command.offset)
                out.writeInt(command.data.size)
                out.write(command.data)
            }
            is GpuCommand.PipelineBarrier -> {
                out.writeByte(28)
                out.writeInt(command.barriers.size)
                command.barriers.forEach { barrier ->
                    writeHandle(out, barrier.resource)
                    out.writeBoolean(barrier.isTexture)
                    out.writeInt(barrier.oldState.ordinal)
                    out.writeInt(barrier.newState.ordinal)
                    out.writeInt(barrier.baseMip)
                    out.writeInt(barrier.mipCount)
                    out.writeInt(barrier.baseLayer)
                    out.writeInt(barrier.layerCount)
                }
            }
            is GpuCommand.MemoryBarrier -> {
                out.writeByte(29)
                writeOrdinals(out, command.srcStages.map { it.ordinal })
                writeOrdinals(out, command.dstStages.map { it.ordinal })
                writeOrdinals(out, command.srcAccess.map { it.ordinal })
                writeOrdinals(out, command.dstAccess.map { it.ordinal })
            }
            is GpuCommand.GenerateMipmaps -> {
                out.writeByte(30)
                writeHandle(out, command.texture.handle)
            }
            is GpuCommand.BeginDebugLabel -> {
                out.writeByte(31)
                out.writeUTF(command.name)
                out.writeFloat(command.color.x)
                out.writeFloat(command.color.y)
                out.writeFloat(command.color.z)
            }
            is GpuCommand.EndDebugLabel -> out.writeByte(32)
            is GpuCommand.InsertDebugMarker -> {
                out.writeByte(33)
                out.writeUTF(command.name)
            }
            is GpuCommand.WriteTimestamp -> {
                out.writeByte(34)
                out.writeInt(command.queryPool)
                out.writeInt(command.query)
                out.writeInt(command.stage.ordinal)
            }
            is GpuCommand.ResetQueryPool -> {
                out.writeByte(35)
                out.writeInt(command.queryPool)
                out.writeInt(command.firstQuery)
                out.writeInt(command.queryCount)
            }
        }
    }

    private fun writeTextureRegion(
        out: DataOutputStream,
        region: TextureCopyRegion,
    ) {
        out.writeInt(region.srcMip)
        out.writeInt(region.srcLayer)
        out.writeInt(region.dstMip)
        out.writeInt(region.dstLayer)
        out.writeInt(region.width)
        out.writeInt(region.height)
        out.writeInt(region.depth)
    }

    private fun readTextureRegion(input: DataInputStream): TextureCopyRegion =
        TextureCopyRegion(
            input.readInt(),
            input.readInt(),
            input.readInt(),
            input.readInt(),
            input.readInt(),
            input.readInt(),
            input.readInt(),
        )

    private fun writeOrdinals(
        out: DataOutputStream,
        ordinals: List<Int>,
    ) {
        out.writeInt(ordinals.size)
        ordinals.forEach { out.writeInt(it) }
    }

    private fun readOrdinals(input: DataInputStream): List<Int> = List(input.readInt()) { input.readInt() }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private fun readCommand(input: DataInputStream): GpuCommand =
        when (val tag = input.readByte().toInt()) {
            1 -> {
                val pass = RenderPassHandle(readHandle(input))
                val fb = FramebufferHandle(readHandle(input))
                val colors = List(input.readInt()) { readColor(input) }
                val depth = input.readFloat()
                val stencil = input.readInt()
                val area =
                    if (input.readBoolean()) {
                        ScissorRect(input.readInt(), input.readInt(), input.readInt(), input.readInt())
                    } else {
                        null
                    }
                GpuCommand.BeginRenderPass(pass, fb, colors, depth, stencil, area)
            }
            2 -> GpuCommand.EndRenderPass
            3 -> GpuCommand.NextSubpass
            4 -> GpuCommand.BindGraphicsPipeline(PipelineHandle(readHandle(input)))
            5 -> GpuCommand.BindComputePipeline(PipelineHandle(readHandle(input)))
            6 -> {
                val first = input.readInt()
                val compute = input.readBoolean()
                val sets = List(input.readInt()) { DescriptorSetHandle(readHandle(input)) }
                val offsets = List(input.readInt()) { input.readInt() }
                GpuCommand.BindDescriptorSets(first, sets, offsets, compute)
            }
            7 -> {
                val first = input.readInt()
                val count = input.readInt()
                val buffers = ArrayList<BufferHandle>()
                val offsets = ArrayList<Long>()
                repeat(count) {
                    buffers.add(BufferHandle(readHandle(input)))
                    offsets.add(input.readLong())
                }
                GpuCommand.BindVertexBuffers(first, buffers, offsets)
            }
            8 -> GpuCommand.BindIndexBuffer(BufferHandle(readHandle(input)), input.readLong(), IndexType.entries[input.readInt()])
            9 ->
                GpuCommand.SetViewport(
                    Viewport(
                        input.readFloat(),
                        input.readFloat(),
                        input.readFloat(),
                        input.readFloat(),
                        input.readFloat(),
                        input.readFloat(),
                    ),
                )
            10 -> GpuCommand.SetScissor(ScissorRect(input.readInt(), input.readInt(), input.readInt(), input.readInt()))
            11 -> GpuCommand.SetBlendConstants(readColor(input))
            12 -> GpuCommand.SetDepthBias(input.readFloat(), input.readFloat(), input.readFloat())
            13 -> GpuCommand.SetStencilReference(input.readInt())
            14 -> {
                val stage = ShaderStage.entries[input.readInt()]
                val offset = input.readInt()
                val data = ByteArray(input.readInt())
                input.readFully(data)
                GpuCommand.PushConstants(stage, offset, data)
            }
            15 -> GpuCommand.Draw(input.readInt(), input.readInt(), input.readInt(), input.readInt())
            16 -> GpuCommand.DrawIndexed(input.readInt(), input.readInt(), input.readInt(), input.readInt(), input.readInt())
            17 ->
                GpuCommand.DrawIndirect(
                    BufferHandle(readHandle(input)),
                    input.readLong(),
                    input.readInt(),
                    input.readInt(),
                    input.readBoolean(),
                )
            18 -> GpuCommand.Dispatch(input.readInt(), input.readInt(), input.readInt())
            19 -> GpuCommand.DispatchIndirect(BufferHandle(readHandle(input)), input.readLong())
            20 -> {
                val src = BufferHandle(readHandle(input))
                val dst = BufferHandle(readHandle(input))
                val regions = List(input.readInt()) { BufferCopyRegion(input.readLong(), input.readLong(), input.readLong()) }
                GpuCommand.CopyBuffer(src, dst, regions)
            }
            21 ->
                GpuCommand.CopyBufferToTexture(
                    BufferHandle(readHandle(input)),
                    TextureHandle(readHandle(input)),
                    input.readLong(),
                    readTextureRegion(input),
                )
            22 ->
                GpuCommand.CopyTextureToBuffer(
                    TextureHandle(readHandle(input)),
                    BufferHandle(readHandle(input)),
                    input.readLong(),
                    readTextureRegion(input),
                )
            23 -> {
                val src = TextureHandle(readHandle(input))
                val dst = TextureHandle(readHandle(input))
                GpuCommand.CopyTexture(src, dst, List(input.readInt()) { readTextureRegion(input) })
            }
            24 ->
                GpuCommand.BlitTexture(
                    TextureHandle(readHandle(input)),
                    TextureHandle(readHandle(input)),
                    input.readInt(),
                    input.readInt(),
                    FilterMode.entries[input.readInt()],
                )
            25 -> GpuCommand.ClearTexture(TextureHandle(readHandle(input)), readColor(input), input.readInt(), input.readInt())
            26 -> GpuCommand.FillBuffer(BufferHandle(readHandle(input)), input.readLong(), input.readLong(), input.readInt())
            27 -> {
                val buffer = BufferHandle(readHandle(input))
                val offset = input.readLong()
                val data = ByteArray(input.readInt())
                input.readFully(data)
                GpuCommand.UpdateBuffer(buffer, offset, data)
            }
            28 -> {
                val barriers =
                    List(input.readInt()) {
                        val resource = readHandle(input)
                        val isTexture = input.readBoolean()
                        val old = ResourceState.entries[input.readInt()]
                        val new = ResourceState.entries[input.readInt()]
                        val baseMip = input.readInt()
                        val mipCount = input.readInt()
                        val baseLayer = input.readInt()
                        val layerCount = input.readInt()
                        ResourceBarrier(
                            resource,
                            isTexture,
                            old,
                            new,
                            old.stages(),
                            new.stages(),
                            BarrierPlanner.accessFor(old),
                            BarrierPlanner.accessFor(new),
                            baseMip,
                            mipCount,
                            baseLayer,
                            layerCount,
                        )
                    }
                GpuCommand.PipelineBarrier(barriers)
            }
            29 ->
                GpuCommand.MemoryBarrier(
                    readOrdinals(input).map { PipelineStage.entries[it] }.toSet(),
                    readOrdinals(input).map { PipelineStage.entries[it] }.toSet(),
                    readOrdinals(input).map { AccessKind.entries[it] }.toSet(),
                    readOrdinals(input).map { AccessKind.entries[it] }.toSet(),
                )
            30 -> GpuCommand.GenerateMipmaps(TextureHandle(readHandle(input)))
            31 -> GpuCommand.BeginDebugLabel(input.readUTF(), Vec3(input.readFloat(), input.readFloat(), input.readFloat()))
            32 -> GpuCommand.EndDebugLabel
            33 -> GpuCommand.InsertDebugMarker(input.readUTF())
            34 -> GpuCommand.WriteTimestamp(input.readInt(), input.readInt(), PipelineStage.entries[input.readInt()])
            35 -> GpuCommand.ResetQueryPool(input.readInt(), input.readInt(), input.readInt())
            else -> throw IllegalArgumentException("unknown command tag $tag")
        }
}
