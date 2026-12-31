package dev.ma3d.renderpbr

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.math.Vec4
import dev.ma3d.render.Color
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * CPU fallback backend: executes the exact same [GpuCommandBuffer] a Vulkan
 * or OpenGL backend would consume, rasterizing triangles in software.
 *
 * Vertex/fragment shading is supplied as Kotlin callbacks (or evaluated from
 * a [ShaderProgram] graph), which keeps the executor honest: it implements
 * the fixed-function pipeline — vertex fetch, clipping by rejection,
 * rasterization, depth/stencil-less depth test, blending, scissor, copies,
 * mip generation and compute dispatch — not a fake "draw = fill" shortcut.
 */

public class CpuBufferStore(
    private val registry: GpuResourceRegistry,
) {
    private val data = HashMap<GpuHandle, ByteArray>()

    public fun allocate(handle: BufferHandle): ByteArray =
        data.getOrPut(handle.handle) { ByteArray(registry.buffer(handle).sizeBytes.toInt()) }

    public fun bytes(handle: BufferHandle): ByteArray = allocate(handle)

    public fun write(
        handle: BufferHandle,
        offset: Int,
        source: ByteArray,
    ) {
        source.copyInto(allocate(handle), offset)
    }

    public fun writeFloats(
        handle: BufferHandle,
        offsetBytes: Int,
        values: FloatArray,
    ) {
        val target = allocate(handle)
        values.forEachIndexed { i, value ->
            val bits = value.toRawBits()
            val at = offsetBytes + i * 4
            target[at] = (bits and 0xFF).toByte()
            target[at + 1] = ((bits ushr 8) and 0xFF).toByte()
            target[at + 2] = ((bits ushr 16) and 0xFF).toByte()
            target[at + 3] = ((bits ushr 24) and 0xFF).toByte()
        }
    }

    public fun readFloat(
        handle: BufferHandle,
        offsetBytes: Int,
    ): Float {
        val source = allocate(handle)
        val bits =
            (source[offsetBytes].toInt() and 0xFF) or
                ((source[offsetBytes + 1].toInt() and 0xFF) shl 8) or
                ((source[offsetBytes + 2].toInt() and 0xFF) shl 16) or
                ((source[offsetBytes + 3].toInt() and 0xFF) shl 24)
        return Float.fromBits(bits)
    }

    public fun readInt(
        handle: BufferHandle,
        offsetBytes: Int,
    ): Int {
        val source = allocate(handle)
        return (source[offsetBytes].toInt() and 0xFF) or
            ((source[offsetBytes + 1].toInt() and 0xFF) shl 8) or
            ((source[offsetBytes + 2].toInt() and 0xFF) shl 16) or
            ((source[offsetBytes + 3].toInt() and 0xFF) shl 24)
    }

    public fun readShort(
        handle: BufferHandle,
        offsetBytes: Int,
    ): Int {
        val source = allocate(handle)
        return (source[offsetBytes].toInt() and 0xFF) or ((source[offsetBytes + 1].toInt() and 0xFF) shl 8)
    }

    public fun release(handle: BufferHandle) {
        data.remove(handle.handle)
    }
}

/** CPU texture storage: RGBA float texels per mip level and array layer. */
public class CpuTextureStore(
    private val registry: GpuResourceRegistry,
) {
    private val data = HashMap<GpuHandle, Array<FloatArray>>()

    private fun subresources(handle: TextureHandle): Array<FloatArray> =
        data.getOrPut(handle.handle) {
            val desc = registry.texture(handle)
            Array(desc.mipLevels * desc.arrayLayers) { index ->
                val mip = index / desc.arrayLayers
                FloatArray(desc.mipWidth(mip) * desc.mipHeight(mip) * 4)
            }
        }

    public fun texels(
        handle: TextureHandle,
        mip: Int = 0,
        layer: Int = 0,
    ): FloatArray {
        val desc = registry.texture(handle)
        require(mip in 0 until desc.mipLevels && layer in 0 until desc.arrayLayers) { "subresource out of range" }
        return subresources(handle)[mip * desc.arrayLayers + layer]
    }

    public fun setTexel(
        handle: TextureHandle,
        x: Int,
        y: Int,
        color: Color,
        mip: Int = 0,
        layer: Int = 0,
    ) {
        val desc = registry.texture(handle)
        val target = texels(handle, mip, layer)
        val at = (y * desc.mipWidth(mip) + x) * 4
        target[at] = color.r
        target[at + 1] = color.g
        target[at + 2] = color.b
        target[at + 3] = color.a
    }

    public fun texel(
        handle: TextureHandle,
        x: Int,
        y: Int,
        mip: Int = 0,
        layer: Int = 0,
    ): Color {
        val desc = registry.texture(handle)
        val source = texels(handle, mip, layer)
        val cx = x.coerceIn(0, desc.mipWidth(mip) - 1)
        val cy = y.coerceIn(0, desc.mipHeight(mip) - 1)
        val at = (cy * desc.mipWidth(mip) + cx) * 4
        return Color(source[at], source[at + 1], source[at + 2], source[at + 3])
    }

    public fun clear(
        handle: TextureHandle,
        color: Color,
        baseMip: Int = 0,
        mipCount: Int = -1,
    ) {
        val desc = registry.texture(handle)
        val last = if (mipCount < 0) desc.mipLevels else min(desc.mipLevels, baseMip + mipCount)
        for (mip in baseMip until last) {
            for (layer in 0 until desc.arrayLayers) {
                val target = texels(handle, mip, layer)
                for (i in target.indices step 4) {
                    target[i] = color.r
                    target[i + 1] = color.g
                    target[i + 2] = color.b
                    target[i + 3] = color.a
                }
            }
        }
    }

    /** Samples with wrap addressing; [filter] selects nearest or bilinear. */
    public fun sample(
        handle: TextureHandle,
        u: Float,
        v: Float,
        mip: Int = 0,
        filter: FilterMode = FilterMode.LINEAR,
        addressU: AddressMode = AddressMode.REPEAT,
        addressV: AddressMode = AddressMode.REPEAT,
    ): Color {
        val desc = registry.texture(handle)
        val width = desc.mipWidth(mip)
        val height = desc.mipHeight(mip)

        fun wrap(
            value: Float,
            mode: AddressMode,
        ): Float =
            when (mode) {
                AddressMode.REPEAT -> value - floor(value)
                AddressMode.MIRRORED_REPEAT -> {
                    val period = value - 2f * floor(value / 2f)
                    if (period > 1f) 2f - period else period
                }
                AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_BORDER -> value.coerceIn(0f, 1f)
            }
        val x = wrap(u, addressU) * width - 0.5f
        val y = wrap(v, addressV) * height - 0.5f
        if (filter == FilterMode.NEAREST) {
            return texel(handle, floor(x + 0.5f).toInt(), floor(y + 0.5f).toInt(), mip)
        }
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        val fx = x - x0
        val fy = y - y0

        fun wrappedTexel(
            px: Int,
            py: Int,
        ): Color {
            val wx = ((px % width) + width) % width
            val wy = ((py % height) + height) % height
            return texel(handle, wx, wy, mip)
        }
        val top = wrappedTexel(x0, y0).lerp(wrappedTexel(x0 + 1, y0), fx)
        val bottom = wrappedTexel(x0, y0 + 1).lerp(wrappedTexel(x0 + 1, y0 + 1), fx)
        return top.lerp(bottom, fy)
    }

    /** Box-filter mip generation from level 0 down the whole chain. */

    @Suppress("NestedBlockDepth")
    public fun generateMipmaps(handle: TextureHandle) {
        val desc = registry.texture(handle)
        for (layer in 0 until desc.arrayLayers) {
            for (mip in 1 until desc.mipLevels) {
                val srcW = desc.mipWidth(mip - 1)
                val srcH = desc.mipHeight(mip - 1)
                val dstW = desc.mipWidth(mip)
                val dstH = desc.mipHeight(mip)
                for (y in 0 until dstH) {
                    for (x in 0 until dstW) {
                        var r = 0f
                        var g = 0f
                        var b = 0f
                        var a = 0f
                        var count = 0
                        for (dy in 0..1) {
                            for (dx in 0..1) {
                                val sx = min(srcW - 1, x * 2 + dx)
                                val sy = min(srcH - 1, y * 2 + dy)
                                val c = texel(handle, sx, sy, mip - 1, layer)
                                r += c.r
                                g += c.g
                                b += c.b
                                a += c.a
                                count++
                            }
                        }
                        setTexel(handle, x, y, Color(r / count, g / count, b / count, a / count), mip, layer)
                    }
                }
            }
        }
    }

    /** Copies the color attachment into a [Framebuffer] for display/tests. */
    public fun toFramebuffer(
        handle: TextureHandle,
        mip: Int = 0,
    ): Framebuffer {
        val desc = registry.texture(handle)
        val framebuffer = Framebuffer(desc.mipWidth(mip), desc.mipHeight(mip))
        for (y in 0 until framebuffer.height) {
            for (x in 0 until framebuffer.width) {
                val c = texel(handle, x, y, mip)
                framebuffer.setPixel(x, y, Vec3(c.r, c.g, c.b))
            }
        }
        return framebuffer
    }

    public fun release(handle: TextureHandle) {
        data.remove(handle.handle)
    }
}

/** Vertex shader output: clip-space position plus interpolated varyings. */
public class ShadedVertex(
    public val clipPosition: Vec4,
    public val varyings: Map<String, FloatArray> = emptyMap(),
)

public fun interface CpuVertexShader {
    public fun shade(
        attributes: Map<Int, FloatArray>,
        vertexId: Int,
        instanceId: Int,
    ): ShadedVertex
}

public fun interface CpuFragmentShader {
    public fun shade(
        varyings: Map<String, FloatArray>,
        fragCoord: Vec2,
        frontFacing: Boolean,
    ): Color
}

public fun interface CpuComputeKernel {
    public fun invoke(
        x: Int,
        y: Int,
        z: Int,
        buffers: CpuBufferStore,
        textures: CpuTextureStore,
    )
}

public data class ExecutionReport(
    public val drawCalls: Int,
    public val trianglesRasterized: Int,
    public val trianglesCulled: Int,
    public val fragmentsShaded: Long,
    public val fragmentsDepthRejected: Long,
    public val dispatches: Int,
    public val computeInvocations: Long,
    public val barriers: Int,
    public val copyOperations: Int,
    public val timestamps: List<Pair<Int, Long>>,
)

/**
 * Executes command buffers against CPU stores. Shaders are looked up by
 * pipeline label; unregistered pipelines use a pass-through vertex shader
 * (attribute 0 = position, attribute 3 = color) and a varying-color fragment.
 */
public class CpuGpuExecutor(
    public val registry: GpuResourceRegistry,
    public val buffers: CpuBufferStore = CpuBufferStore(registry),
    public val textures: CpuTextureStore = CpuTextureStore(registry),
) {
    private val vertexShaders = HashMap<String, CpuVertexShader>()
    private val fragmentShaders = HashMap<String, CpuFragmentShader>()
    private val computeKernels = HashMap<String, CpuComputeKernel>()

    public fun registerShaders(
        label: String,
        vertex: CpuVertexShader,
        fragment: CpuFragmentShader,
    ) {
        vertexShaders[label] = vertex
        fragmentShaders[label] = fragment
    }

    public fun registerComputeKernel(
        label: String,
        kernel: CpuComputeKernel,
    ) {
        computeKernels[label] = kernel
    }

    private class State {
        var inPass = false
        var framebuffer: FramebufferHandle? = null
        var renderPass: RenderPassHandle? = null
        var graphicsPipeline: PipelineHandle? = null
        var computePipeline: PipelineHandle? = null
        var vertexBuffers: Map<Int, Pair<BufferHandle, Long>> = emptyMap()
        var indexBuffer: Triple<BufferHandle, Long, IndexType>? = null
        var descriptorSets: Map<Int, DescriptorSetHandle> = emptyMap()
        var viewport: Viewport? = null
        var scissor: ScissorRect? = null
        var blendConstants: Color = Color.WHITE
        var pushConstants: ByteArray = ByteArray(256)
        var labelDepth = 0
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    public fun execute(buffer: GpuCommandBuffer): ExecutionReport {
        val errors = GpuCommandValidator.validate(buffer, registry)
        require(errors.isEmpty()) {
            "refusing to execute invalid command buffer: " + errors.joinToString("; ") { "[${it.commandIndex}] ${it.message}" }
        }
        val state = State()
        var drawCalls = 0
        var triangles = 0
        var culled = 0
        var fragments = 0L
        var depthRejected = 0L
        var dispatches = 0
        var invocations = 0L
        var barriers = 0
        var copies = 0
        val timestamps = ArrayList<Pair<Int, Long>>()
        var clock = 0L
        for (command in buffer.commands) {
            clock++
            when (command) {
                is GpuCommand.BeginRenderPass -> {
                    state.inPass = true
                    state.framebuffer = command.framebuffer
                    state.renderPass = command.renderPass
                    val pass = registry.renderPass(command.renderPass)
                    val attachments = registry.framebufferAttachments(command.framebuffer)
                    attachments.forEachIndexed { index, attachment ->
                        val desc = pass.attachments[index]
                        if (desc.loadOp == LoadOp.CLEAR) {
                            if (desc.format.isDepth) {
                                textures.clear(attachment, Color(command.clearDepth, 0f, 0f, 1f))
                            } else {
                                val colorIndex = pass.colorAttachments.indexOf(desc)
                                textures.clear(attachment, command.clearColors.getOrElse(colorIndex) { Color.BLACK })
                            }
                        }
                    }
                    val (width, height, _) = registry.framebufferExtent(command.framebuffer)
                    if (state.viewport == null) state.viewport = Viewport(width = width.toFloat(), height = height.toFloat())
                    if (state.scissor == null) state.scissor = command.renderArea ?: ScissorRect(width = width, height = height)
                }
                is GpuCommand.EndRenderPass -> {
                    state.inPass = false
                    state.framebuffer = null
                    state.renderPass = null
                }
                is GpuCommand.NextSubpass -> Unit
                is GpuCommand.BindGraphicsPipeline -> state.graphicsPipeline = command.pipeline
                is GpuCommand.BindComputePipeline -> state.computePipeline = command.pipeline
                is GpuCommand.BindDescriptorSets -> {
                    val updated = HashMap(state.descriptorSets)
                    command.sets.forEachIndexed { i, set -> updated[command.firstSet + i] = set }
                    state.descriptorSets = updated
                }
                is GpuCommand.BindVertexBuffers -> {
                    val updated = HashMap(state.vertexBuffers)
                    command.buffers.forEachIndexed { i, handle ->
                        updated[command.firstBinding + i] = handle to command.offsets[i]
                    }
                    state.vertexBuffers = updated
                }
                is GpuCommand.BindIndexBuffer ->
                    state.indexBuffer = Triple(command.buffer, command.offset, command.indexType)
                is GpuCommand.SetViewport -> state.viewport = command.viewport
                is GpuCommand.SetScissor -> state.scissor = command.scissor
                is GpuCommand.SetBlendConstants -> state.blendConstants = command.color
                is GpuCommand.SetDepthBias, is GpuCommand.SetStencilReference -> Unit
                is GpuCommand.PushConstants -> command.data.copyInto(state.pushConstants, command.offset)
                is GpuCommand.Draw -> {
                    drawCalls++
                    val result =
                        draw(
                            state,
                            command.firstVertex,
                            command.vertexCount,
                            command.instanceCount,
                            indexed = false,
                            vertexOffset = 0,
                        )
                    triangles += result.first
                    culled += result.second
                    fragments += result.third
                    depthRejected += result.fourth
                }
                is GpuCommand.DrawIndexed -> {
                    drawCalls++
                    val result =
                        draw(
                            state,
                            command.firstIndex,
                            command.indexCount,
                            command.instanceCount,
                            indexed = true,
                            vertexOffset = command.vertexOffset,
                        )
                    triangles += result.first
                    culled += result.second
                    fragments += result.third
                    depthRejected += result.fourth
                }
                is GpuCommand.DrawIndirect -> {
                    val bytes = buffers.bytes(command.buffer)
                    for (i in 0 until command.drawCount) {
                        val at = (command.offset + i.toLong() * command.stride).toInt()
                        drawCalls++
                        val result =
                            if (command.indexed) {
                                val args = IndirectIndexedArgs.unpack(bytes, at)
                                draw(state, args.firstIndex, args.indexCount, args.instanceCount, true, args.vertexOffset)
                            } else {
                                val args = IndirectDrawArgs.unpack(bytes, at)
                                draw(state, args.firstVertex, args.vertexCount, args.instanceCount, false, 0)
                            }
                        triangles += result.first
                        culled += result.second
                        fragments += result.third
                        depthRejected += result.fourth
                    }
                }
                is GpuCommand.Dispatch -> {
                    dispatches++
                    invocations += dispatch(state, command.groupsX, command.groupsY, command.groupsZ)
                }
                is GpuCommand.DispatchIndirect -> {
                    dispatches++
                    val at = command.offset.toInt()
                    invocations +=
                        dispatch(
                            state,
                            buffers.readInt(command.buffer, at),
                            buffers.readInt(command.buffer, at + 4),
                            buffers.readInt(command.buffer, at + 8),
                        )
                }
                is GpuCommand.CopyBuffer -> {
                    copies++
                    val src = buffers.bytes(command.src)
                    val dst = buffers.bytes(command.dst)
                    for (region in command.regions) {
                        src.copyInto(dst, region.dstOffset.toInt(), region.srcOffset.toInt(), (region.srcOffset + region.size).toInt())
                    }
                }
                is GpuCommand.CopyBufferToTexture -> {
                    copies++
                    copyBufferToTexture(command)
                }
                is GpuCommand.CopyTextureToBuffer -> {
                    copies++
                    copyTextureToBuffer(command)
                }
                is GpuCommand.CopyTexture -> {
                    copies++
                    for (region in command.regions) {
                        for (y in 0 until region.height) {
                            for (x in 0 until region.width) {
                                val color = textures.texel(command.src, x, y, region.srcMip, region.srcLayer)
                                textures.setTexel(command.dst, x, y, color, region.dstMip, region.dstLayer)
                            }
                        }
                    }
                }
                is GpuCommand.BlitTexture -> {
                    copies++
                    blit(command)
                }
                is GpuCommand.ClearTexture -> textures.clear(command.texture, command.color, command.baseMip, command.mipCount)
                is GpuCommand.FillBuffer -> {
                    val target = buffers.bytes(command.buffer)
                    var at = command.offset.toInt()
                    while (at < command.offset + command.size) {
                        target[at] = (command.value and 0xFF).toByte()
                        target[at + 1] = ((command.value ushr 8) and 0xFF).toByte()
                        target[at + 2] = ((command.value ushr 16) and 0xFF).toByte()
                        target[at + 3] = ((command.value ushr 24) and 0xFF).toByte()
                        at += 4
                    }
                }
                is GpuCommand.UpdateBuffer -> buffers.write(command.buffer, command.offset.toInt(), command.data)
                is GpuCommand.PipelineBarrier -> barriers += command.barriers.size
                is GpuCommand.MemoryBarrier -> barriers++
                is GpuCommand.GenerateMipmaps -> textures.generateMipmaps(command.texture)
                is GpuCommand.BeginDebugLabel -> state.labelDepth++
                is GpuCommand.EndDebugLabel -> state.labelDepth--
                is GpuCommand.InsertDebugMarker -> Unit
                is GpuCommand.WriteTimestamp -> timestamps.add(command.query to clock)
                is GpuCommand.ResetQueryPool ->
                    timestamps.removeAll {
                        it.first in command.firstQuery until command.firstQuery + command.queryCount
                    }
            }
        }
        return ExecutionReport(
            drawCalls,
            triangles,
            culled,
            fragments,
            depthRejected,
            dispatches,
            invocations,
            barriers,
            copies,
            timestamps,
        )
    }

    private data class DrawResult(
        val first: Int,
        val second: Int,
        val third: Long,
        val fourth: Long,
    )

    private fun fetchVertex(
        state: State,
        layout: VertexLayout?,
        vertexId: Int,
    ): Map<Int, FloatArray> {
        if (layout == null) return emptyMap()
        val attributes = HashMap<Int, FloatArray>()
        for (attribute in layout.attributes) {
            val (buffer, baseOffset) =
                state.vertexBuffers[attribute.binding]
                    ?: throw IllegalStateException("no vertex buffer bound for binding ${attribute.binding}")
            val at = (baseOffset + vertexId.toLong() * layout.stride + attribute.offsetBytes).toInt()
            attributes[attribute.location] =
                FloatArray(attribute.format.components) { component ->
                    buffers.readFloat(buffer, at + component * 4)
                }
        }
        return attributes
    }

    private fun draw(
        state: State,
        first: Int,
        count: Int,
        instanceCount: Int,
        indexed: Boolean,
        vertexOffset: Int,
    ): DrawResult {
        val pipelineHandle = state.graphicsPipeline ?: throw IllegalStateException("draw without pipeline")
        val pipeline = registry.graphicsPipeline(pipelineHandle)
        val framebuffer = state.framebuffer ?: throw IllegalStateException("draw outside pass")
        val attachments = registry.framebufferAttachments(framebuffer)
        val pass = registry.renderPass(state.renderPass!!)
        val colorTargets = attachments.filterIndexed { index, _ -> !pass.attachments[index].format.isDepth }
        val depthTarget = attachments.firstOrNull { registry.texture(it).format.isDepth }
        val viewport = state.viewport ?: throw IllegalStateException("draw without viewport")
        val scissor = state.scissor
        val vertexShader = vertexShaders[pipeline.label] ?: DEFAULT_VERTEX_SHADER
        val fragmentShader = fragmentShaders[pipeline.label] ?: DEFAULT_FRAGMENT_SHADER
        var triangles = 0
        var culled = 0
        var fragments = 0L
        var depthRejected = 0L
        val indices =
            IntArray(count) { i ->
                if (indexed) {
                    val (buffer, offset, type) = state.indexBuffer ?: throw IllegalStateException("indexed draw without index buffer")
                    val at = (offset + (first + i).toLong() * type.bytesPerIndex).toInt()
                    val raw = if (type == IndexType.UINT16) buffers.readShort(buffer, at) else buffers.readInt(buffer, at)
                    raw + vertexOffset
                } else {
                    first + i
                }
            }
        for (instance in 0 until instanceCount) {
            val shaded =
                indices.map { vertexId ->
                    vertexShader.shade(fetchVertex(state, pipeline.vertexLayout, vertexId), vertexId, instance)
                }
            val primitives: List<List<ShadedVertex>> =
                when (pipeline.topology) {
                    PrimitiveTopology.TRIANGLE_LIST -> shaded.chunked(3).filter { it.size == 3 }
                    PrimitiveTopology.TRIANGLE_STRIP ->
                        (0 until shaded.size - 2).map { i ->
                            if (i % 2 == 0) {
                                listOf(shaded[i], shaded[i + 1], shaded[i + 2])
                            } else {
                                listOf(shaded[i + 1], shaded[i], shaded[i + 2])
                            }
                        }
                    PrimitiveTopology.TRIANGLE_FAN ->
                        (1 until shaded.size - 1).map { i -> listOf(shaded[0], shaded[i], shaded[i + 1]) }
                    else -> throw IllegalStateException("CPU executor rasterizes triangle topologies, got ${pipeline.topology}")
                }
            for (triangle in primitives) {
                val result =
                    rasterize(
                        triangle,
                        pipeline,
                        colorTargets,
                        depthTarget,
                        viewport,
                        scissor,
                        fragmentShader,
                    )
                if (result.culled) culled++ else triangles++
                fragments += result.fragments
                depthRejected += result.depthRejected
            }
        }
        return DrawResult(triangles, culled, fragments, depthRejected)
    }

    private class RasterResult(
        val culled: Boolean,
        val fragments: Long,
        val depthRejected: Long,
    )

    @Suppress("CyclomaticComplexMethod")
    private fun rasterize(
        triangle: List<ShadedVertex>,
        pipeline: GraphicsPipelineDesc,
        colorTargets: List<TextureHandle>,
        depthTarget: TextureHandle?,
        viewport: Viewport,
        scissor: ScissorRect?,
        fragmentShader: CpuFragmentShader,
    ): RasterResult {
        if (triangle.any { it.clipPosition.w <= 0f }) return RasterResult(true, 0, 0)
        val ndc =
            triangle.map { vertex ->
                val p = vertex.clipPosition
                Vec3(p.x / p.w, p.y / p.w, p.z / p.w)
            }
        val screen =
            ndc.map { point ->
                Vec2(
                    viewport.x + (point.x * 0.5f + 0.5f) * viewport.width,
                    viewport.y + (0.5f - point.y * 0.5f) * viewport.height,
                )
            }
        val signedArea2 = edge(screen[0], screen[1], screen[2])
        if (abs(signedArea2) < 1e-9f) return RasterResult(true, 0, 0)
        val frontFacing = if (pipeline.raster.frontFace == FrontFace.COUNTER_CLOCKWISE) signedArea2 < 0f else signedArea2 > 0f
        val cull =
            when (pipeline.raster.cullMode) {
                CullMode.NONE -> false
                CullMode.BACK -> !frontFacing
                CullMode.FRONT -> frontFacing
                CullMode.FRONT_AND_BACK -> true
            }
        if (cull) return RasterResult(true, 0, 0)
        val (fbWidth, fbHeight) =
            colorTargets.firstOrNull()?.let {
                val desc = registry.texture(it)
                desc.width to desc.height
            } ?: return RasterResult(true, 0, 0)
        val minX = max(0, floor(minOf(screen[0].x, screen[1].x, screen[2].x)).toInt())
        val maxX = min(fbWidth - 1, ceil(maxOf(screen[0].x, screen[1].x, screen[2].x)).toInt())
        val minY = max(0, floor(minOf(screen[0].y, screen[1].y, screen[2].y)).toInt())
        val maxY = min(fbHeight - 1, ceil(maxOf(screen[0].y, screen[1].y, screen[2].y)).toInt())
        var fragments = 0L
        var depthRejected = 0L
        val invW = triangle.map { 1f / it.clipPosition.w }
        for (py in minY..maxY) {
            for (px in minX..maxX) {
                if (scissor != null && !scissor.contains(px, py)) continue
                val point = Vec2(px + 0.5f, py + 0.5f)
                val w0 = edge(screen[1], screen[2], point) / signedArea2
                val w1 = edge(screen[2], screen[0], point) / signedArea2
                val w2 = edge(screen[0], screen[1], point) / signedArea2
                if (w0 < 0f || w1 < 0f || w2 < 0f) continue
                val depthNdc = w0 * ndc[0].z + w1 * ndc[1].z + w2 * ndc[2].z
                val depth = viewport.minDepth + (depthNdc * 0.5f + 0.5f) * (viewport.maxDepth - viewport.minDepth)
                if (depthTarget != null && pipeline.depthStencil.depthTest) {
                    val stored = textures.texel(depthTarget, px, py).r
                    if (!compareDepth(pipeline.depthStencil.depthCompare, depth, stored)) {
                        depthRejected++
                        continue
                    }
                    if (pipeline.depthStencil.depthWrite) {
                        textures.setTexel(depthTarget, px, py, Color(depth, 0f, 0f, 1f))
                    }
                }
                val perspectiveWeights = floatArrayOf(w0 * invW[0], w1 * invW[1], w2 * invW[2])
                val weightSum = perspectiveWeights.sum()
                val varyings = HashMap<String, FloatArray>()
                for (name in triangle[0].varyings.keys) {
                    val size = triangle[0].varyings.getValue(name).size
                    varyings[name] =
                        FloatArray(size) { component ->
                            (0..2)
                                .sumOf { v ->
                                    (perspectiveWeights[v] / weightSum * triangle[v].varyings.getValue(name)[component]).toDouble()
                                }.toFloat()
                        }
                }
                val color = fragmentShader.shade(varyings, Vec2(px + 0.5f, py + 0.5f), frontFacing)
                for (target in colorTargets) {
                    val destination = textures.texel(target, px, py)
                    val blended = blend(color, destination, pipeline.blend)
                    textures.setTexel(target, px, py, applyWriteMask(blended, destination, pipeline.blend.writeMask))
                }
                fragments++
            }
        }
        return RasterResult(false, fragments, depthRejected)
    }

    private fun edge(
        a: Vec2,
        b: Vec2,
        p: Vec2,
    ): Float = (b.x - a.x) * (p.y - a.y) - (b.y - a.y) * (p.x - a.x)

    private fun compareDepth(
        op: CompareOp,
        incoming: Float,
        stored: Float,
    ): Boolean =
        when (op) {
            CompareOp.NEVER -> false
            CompareOp.LESS -> incoming < stored
            CompareOp.EQUAL -> incoming == stored
            CompareOp.LESS_OR_EQUAL -> incoming <= stored
            CompareOp.GREATER -> incoming > stored
            CompareOp.NOT_EQUAL -> incoming != stored
            CompareOp.GREATER_OR_EQUAL -> incoming >= stored
            CompareOp.ALWAYS -> true
        }

    private fun blendFactorValue(
        factor: BlendFactor,
        src: Color,
        dst: Color,
        component: Int,
    ): Float {
        fun pick(color: Color): Float =
            when (component) {
                0 -> color.r
                1 -> color.g
                2 -> color.b
                else -> color.a
            }
        return when (factor) {
            BlendFactor.ZERO -> 0f
            BlendFactor.ONE -> 1f
            BlendFactor.SRC_COLOR -> pick(src)
            BlendFactor.ONE_MINUS_SRC_COLOR -> 1f - pick(src)
            BlendFactor.DST_COLOR -> pick(dst)
            BlendFactor.ONE_MINUS_DST_COLOR -> 1f - pick(dst)
            BlendFactor.SRC_ALPHA -> src.a
            BlendFactor.ONE_MINUS_SRC_ALPHA -> 1f - src.a
            BlendFactor.DST_ALPHA -> dst.a
            BlendFactor.ONE_MINUS_DST_ALPHA -> 1f - dst.a
        }
    }

    private fun blend(
        src: Color,
        dst: Color,
        state: BlendState,
    ): Color {
        if (!state.enabled) return src

        fun channel(
            component: Int,
            srcValue: Float,
            dstValue: Float,
            op: BlendOp,
        ): Float {
            val s = srcValue * blendFactorValue(if (component == 3) state.srcAlpha else state.srcColor, src, dst, component)
            val d = dstValue * blendFactorValue(if (component == 3) state.dstAlpha else state.dstColor, src, dst, component)
            return when (op) {
                BlendOp.ADD -> s + d
                BlendOp.SUBTRACT -> s - d
                BlendOp.REVERSE_SUBTRACT -> d - s
                BlendOp.MIN -> min(srcValue, dstValue)
                BlendOp.MAX -> max(srcValue, dstValue)
            }
        }
        return Color(
            channel(0, src.r, dst.r, state.colorOp),
            channel(1, src.g, dst.g, state.colorOp),
            channel(2, src.b, dst.b, state.colorOp),
            channel(3, src.a, dst.a, state.alphaOp),
        )
    }

    private fun applyWriteMask(
        blended: Color,
        destination: Color,
        mask: Int,
    ): Color =
        Color(
            if (mask and 1 != 0) blended.r else destination.r,
            if (mask and 2 != 0) blended.g else destination.g,
            if (mask and 4 != 0) blended.b else destination.b,
            if (mask and 8 != 0) blended.a else destination.a,
        )

    private fun dispatch(
        state: State,
        groupsX: Int,
        groupsY: Int,
        groupsZ: Int,
    ): Long {
        val pipelineHandle = state.computePipeline ?: throw IllegalStateException("dispatch without compute pipeline")
        val pipeline = registry.computePipeline(pipelineHandle)
        val kernel =
            computeKernels[pipeline.label]
                ?: throw IllegalStateException("no CPU kernel registered for compute pipeline '${pipeline.label}'")
        val (localX, localY, localZ) = pipeline.workgroupSize
        var invocations = 0L
        for (z in 0 until groupsZ * localZ) {
            for (y in 0 until groupsY * localY) {
                for (x in 0 until groupsX * localX) {
                    kernel.invoke(x, y, z, buffers, textures)
                    invocations++
                }
            }
        }
        return invocations
    }

    private fun copyBufferToTexture(command: GpuCommand.CopyBufferToTexture) {
        val region = command.region
        var at = command.bufferOffset.toInt()
        for (y in 0 until region.height) {
            for (x in 0 until region.width) {
                val color =
                    Color(
                        buffers.readFloat(command.src, at),
                        buffers.readFloat(command.src, at + 4),
                        buffers.readFloat(command.src, at + 8),
                        buffers.readFloat(command.src, at + 12),
                    )
                textures.setTexel(command.dst, x, y, color, region.dstMip, region.dstLayer)
                at += 16
            }
        }
    }

    private fun copyTextureToBuffer(command: GpuCommand.CopyTextureToBuffer) {
        val region = command.region
        val values = FloatArray(region.width * region.height * 4)
        var at = 0
        for (y in 0 until region.height) {
            for (x in 0 until region.width) {
                val color = textures.texel(command.src, x, y, region.srcMip, region.srcLayer)
                values[at++] = color.r
                values[at++] = color.g
                values[at++] = color.b
                values[at++] = color.a
            }
        }
        buffers.writeFloats(command.dst, command.bufferOffset.toInt(), values)
    }

    private fun blit(command: GpuCommand.BlitTexture) {
        val srcDesc = registry.texture(command.src)
        val dstDesc = registry.texture(command.dst)
        val srcW = srcDesc.mipWidth(command.srcMip)
        val srcH = srcDesc.mipHeight(command.srcMip)
        val dstW = dstDesc.mipWidth(command.dstMip)
        val dstH = dstDesc.mipHeight(command.dstMip)
        for (y in 0 until dstH) {
            for (x in 0 until dstW) {
                val u = (x + 0.5f) / dstW
                val v = (y + 0.5f) / dstH
                val color =
                    if (command.filter == FilterMode.NEAREST) {
                        textures.texel(
                            command.src,
                            min(srcW - 1, (u * srcW).toInt()),
                            min(srcH - 1, (v * srcH).toInt()),
                            command.srcMip,
                        )
                    } else {
                        textures.sample(command.src, u, v, command.srcMip, FilterMode.LINEAR)
                    }
                textures.setTexel(command.dst, x, y, color, command.dstMip)
            }
        }
    }

    public companion object {
        /** Attribute 0 position (vec3, NDC), attribute 3 color (vec4) when present. */
        public val DEFAULT_VERTEX_SHADER: CpuVertexShader =
            CpuVertexShader { attributes, _, _ ->
                val position = attributes[0] ?: floatArrayOf(0f, 0f, 0f)
                val color = attributes[3] ?: floatArrayOf(1f, 1f, 1f, 1f)
                val uv = attributes[2] ?: floatArrayOf(0f, 0f)
                ShadedVertex(
                    Vec4(position[0], position[1], position.getOrElse(2) { 0f }, 1f),
                    mapOf("color" to color, "uv" to uv),
                )
            }

        public val DEFAULT_FRAGMENT_SHADER: CpuFragmentShader =
            CpuFragmentShader { varyings, _, _ ->
                val color = varyings["color"] ?: floatArrayOf(1f, 1f, 1f, 1f)
                Color(color[0], color[1], color.getOrElse(2) { 0f }, color.getOrElse(3) { 1f })
            }

        /**
         * Adapts a [ShaderProgram] graph pair to CPU callbacks. Vertex inputs
         * are fed by location order; fragment varyings by name.
         */
        public fun graphShaders(
            vertexProgram: ShaderProgram,
            fragmentProgram: ShaderProgram,
            uniforms: Map<String, FloatArray> = emptyMap(),
            textureSample: (String, Float, Float) -> FloatArray = { _, _, _ -> floatArrayOf(1f, 0f, 1f, 1f) },
        ): Pair<CpuVertexShader, CpuFragmentShader> {
            val vertex =
                CpuVertexShader { attributes, _, _ ->
                    val env = HashMap(uniforms)
                    for (input in vertexProgram.inputs) {
                        attributes[input.location]?.let { env[input.name] = it }
                    }
                    val outputs = ShaderEvaluator.runProgram(vertexProgram, env, textureSample)
                    val clip = outputs["gl_Position"] ?: floatArrayOf(0f, 0f, 0f, 1f)
                    ShadedVertex(Vec4(clip[0], clip[1], clip[2], clip[3]), outputs - "gl_Position")
                }
            val fragment =
                CpuFragmentShader { varyings, fragCoord, _ ->
                    val env = HashMap(uniforms)
                    env.putAll(varyings)
                    env["gl_FragCoord"] = floatArrayOf(fragCoord.x, fragCoord.y, 0f, 1f)
                    val outputs = ShaderEvaluator.runProgram(fragmentProgram, env, textureSample)
                    val color = outputs.values.firstOrNull() ?: floatArrayOf(1f, 0f, 1f, 1f)
                    Color(color[0], color[1], color[2], color.getOrElse(3) { 1f })
                }
            return vertex to fragment
        }
    }
}
