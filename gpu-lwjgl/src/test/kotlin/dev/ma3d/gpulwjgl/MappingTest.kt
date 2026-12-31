package dev.ma3d.gpulwjgl

import dev.ma3d.render.Color
import dev.ma3d.renderpbr.BlendFactor
import dev.ma3d.renderpbr.BlendState
import dev.ma3d.renderpbr.BufferHandle
import dev.ma3d.renderpbr.CullMode
import dev.ma3d.renderpbr.DepthStencilState
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.DescriptorSetHandle
import dev.ma3d.renderpbr.FramebufferHandle
import dev.ma3d.renderpbr.GpuCommand
import dev.ma3d.renderpbr.GpuCommandBuffer
import dev.ma3d.renderpbr.GpuFormat
import dev.ma3d.renderpbr.GpuHandle
import dev.ma3d.renderpbr.IndexType
import dev.ma3d.renderpbr.PipelineHandle
import dev.ma3d.renderpbr.PrimitiveTopology
import dev.ma3d.renderpbr.RasterState
import dev.ma3d.renderpbr.RenderPassHandle
import dev.ma3d.renderpbr.SamplerHandle
import dev.ma3d.renderpbr.ScissorRect
import dev.ma3d.renderpbr.TextureHandle
import dev.ma3d.renderpbr.Viewport
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL14
import org.lwjgl.opengl.GL30
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Fake resolver: deterministic GL names, no driver involved. */
public class FakeResolver : GlResourceResolver {
    override fun bufferName(handle: BufferHandle): Int = 100 + handle.handle.index

    override fun textureName(handle: TextureHandle): Int = 200 + handle.handle.index

    override fun textureTarget(handle: TextureHandle): Int = GL11.GL_TEXTURE_2D

    override fun textureExtent(handle: TextureHandle): Pair<Int, Int> = 256 to 256

    override fun textureFormatInfo(handle: TextureHandle): GlFormatInfo = GlEnums.formatInfo(GpuFormat.RGBA8_UNORM)

    override fun samplerName(handle: SamplerHandle): Int = 300 + handle.handle.index

    override fun programName(pipeline: PipelineHandle): Int = 400 + pipeline.handle.index

    override fun pipelineState(pipeline: PipelineHandle): GlPipelineState =
        if (pipeline.handle.index == 1) {
            GlPipelineState(
                blend = BlendState.ALPHA,
                depthStencil = DepthStencilState(depthTest = true, depthWrite = false),
                raster = RasterState(cullMode = CullMode.NONE),
            )
        } else {
            GlPipelineState.DEFAULT
        }

    override fun pipelineTopology(pipeline: PipelineHandle): PrimitiveTopology = PrimitiveTopology.TRIANGLE_LIST

    override fun isComputePipeline(pipeline: PipelineHandle): Boolean = pipeline.handle.index == 9

    override fun framebufferName(handle: FramebufferHandle): Int = 500 + handle.handle.index

    override fun framebufferExtent(handle: FramebufferHandle): Pair<Int, Int> = 800 to 600

    override fun renderPassInfo(handle: RenderPassHandle): RenderPassGlInfo =
        RenderPassGlInfo(colorAttachmentCount = 1, hasDepth = true, hasStencil = true)

    override fun descriptorBindings(set: DescriptorSetHandle): List<DescriptorGlBinding> =
        listOf(
            DescriptorGlBinding(
                binding = 0,
                kind = DescriptorKind.UNIFORM_BUFFER,
                buffer = 100,
                bufferOffset = 0,
                bufferRange = 256,
            ),
            DescriptorGlBinding(
                binding = 1,
                kind = DescriptorKind.COMBINED_TEXTURE_SAMPLER,
                texture = 200,
                textureTarget = GL11.GL_TEXTURE_2D,
                sampler = 300,
            ),
        )

    override fun vertexArrayFor(
        pipeline: PipelineHandle?,
        vertexBuffers: List<BufferHandle>,
        vertexOffsets: List<Long>,
        indexBuffer: BufferHandle?,
    ): Int = if (vertexBuffers.isEmpty()) 0 else 600 + vertexBuffers.first().handle.index
}

public class MappingTest {
    private fun handle(index: Int): GpuHandle = GpuHandle(index, 1)

    @Test
    public fun formatMapping() {
        val rgba = GlEnums.formatInfo(GpuFormat.RGBA8_UNORM)
        assertEquals(GL11.GL_RGBA8, rgba.internalFormat)
        assertEquals(GL11.GL_RGBA, rgba.format)
        assertEquals(GL11.GL_UNSIGNED_BYTE, rgba.type)
        val depth = GlEnums.formatInfo(GpuFormat.DEPTH24_STENCIL8)
        assertEquals(GL30.GL_DEPTH24_STENCIL8, depth.internalFormat)
        assertEquals(GL30.GL_DEPTH_STENCIL_ATTACHMENT, GlEnums.attachmentPoint(GpuFormat.DEPTH24_STENCIL8, 0))
        assertEquals(GL30.GL_COLOR_ATTACHMENT0 + 2, GlEnums.attachmentPoint(GpuFormat.RGBA8_UNORM, 2))
        // BC7 needs GL 4.2; the 3.3 baseline must say so.
        assertTrue(!GlEnums.isFormatSupported(GpuFormat.BC7_RGBA, GlVersion.GL_3_3))
        assertTrue(GlEnums.isFormatSupported(GpuFormat.BC7_RGBA, GlVersion(4, 6)))
        assertTrue(GlEnums.isFormatSupported(GpuFormat.RGBA16_FLOAT, GlVersion.GL_3_3))
        // Every format maps to something distinct-ish and sane.
        for (format in GpuFormat.entries) {
            val info = GlEnums.formatInfo(format)
            assertTrue(info.internalFormat != 0, "$format internal format")
            assertEquals(format.isCompressed, info.compressed, "$format compressed flag")
        }
    }

    @Test
    public fun enumMapping() {
        assertEquals(GL11.GL_LEQUAL, GlEnums.compareOp(dev.ma3d.renderpbr.CompareOp.LESS_OR_EQUAL))
        assertEquals(GL11.GL_SRC_ALPHA, GlEnums.blendFactor(BlendFactor.SRC_ALPHA))
        assertEquals(GL14.GL_FUNC_REVERSE_SUBTRACT, GlEnums.blendOp(dev.ma3d.renderpbr.BlendOp.REVERSE_SUBTRACT))
        assertEquals(null, GlEnums.cullMode(CullMode.NONE))
        assertEquals(GL11.GL_BACK, GlEnums.cullMode(CullMode.BACK))
        assertEquals(GL11.GL_TRIANGLE_STRIP, GlEnums.topology(PrimitiveTopology.TRIANGLE_STRIP))
        assertEquals(
            GL11.GL_LINEAR_MIPMAP_LINEAR,
            GlEnums.filterMode(dev.ma3d.renderpbr.FilterMode.LINEAR, dev.ma3d.renderpbr.FilterMode.LINEAR),
        )
        assertEquals(
            GL11.GL_NEAREST,
            GlEnums.filterMode(dev.ma3d.renderpbr.FilterMode.NEAREST, null),
        )
        assertEquals(GL11.GL_UNSIGNED_SHORT, GlEnums.indexType(IndexType.UINT16))
        assertEquals("GL_INVALID_OPERATION", GlEnums.errorName(GL11.GL_INVALID_OPERATION))
        assertEquals(
            "GL_FRAMEBUFFER_COMPLETE",
            GlEnums.framebufferStatusName(GL30.GL_FRAMEBUFFER_COMPLETE),
        )
        assertEquals(GlVersion(4, 3), GlEnums.shaderStageMinVersion(dev.ma3d.renderpbr.ShaderStage.COMPUTE))
    }

    @Test
    public fun stateDiffMinimal() {
        val same = GlStateDiff.diff(GlPipelineState.DEFAULT, GlPipelineState.DEFAULT)
        assertTrue(same.isEmpty(), "identical states must diff to nothing: $same")

        val fromScratch = GlStateDiff.diff(null, GlPipelineState.DEFAULT)
        assertTrue(fromScratch.contains(GlCall.Disable(GlStateDiff.GL_BLEND)))
        assertTrue(fromScratch.contains(GlCall.Enable(GlStateDiff.GL_DEPTH_TEST)))
        assertTrue(fromScratch.contains(GlCall.DepthFunc(GL11.GL_LESS)))
        assertTrue(fromScratch.contains(GlCall.Enable(GlStateDiff.GL_CULL_FACE)))
        assertTrue(fromScratch.contains(GlCall.CullFace(GL11.GL_BACK)))

        val alpha =
            GlPipelineState(
                blend = BlendState.ALPHA,
                depthStencil = DepthStencilState(depthWrite = false),
                raster = RasterState(cullMode = CullMode.NONE),
            )
        val diff = GlStateDiff.diff(GlPipelineState.DEFAULT, alpha)
        assertTrue(diff.contains(GlCall.Enable(GlStateDiff.GL_BLEND)))
        assertTrue(
            diff.any {
                it is GlCall.BlendFuncSeparate &&
                    it.srcRgb == GL11.GL_SRC_ALPHA &&
                    it.dstRgb == GL11.GL_ONE_MINUS_SRC_ALPHA
            },
        )
        assertTrue(diff.contains(GlCall.DepthMask(false)))
        assertTrue(diff.contains(GlCall.Disable(GlStateDiff.GL_CULL_FACE)))
        // Depth test stayed on: no redundant enable.
        assertTrue(!diff.contains(GlCall.Enable(GlStateDiff.GL_DEPTH_TEST)))
    }

    @Test
    public fun dynamicStateDiffFlipsY() {
        val from = GlDynamicState()
        val to =
            GlDynamicState(
                viewport = Viewport(0f, 0f, 800f, 300f),
                scissor = ScissorRect(10, 10, 100, 100),
                blendConstants = Color(0.5f, 0.5f, 0.5f, 1f),
            )
        val calls = GlStateDiff.diffDynamic(from, to, framebufferHeight = 600)
        assertTrue(calls.contains(GlCall.ViewportCall(0, 300, 800, 300)))
        assertTrue(calls.contains(GlCall.Enable(GlStateDiff.GL_SCISSOR_TEST)))
        assertTrue(calls.contains(GlCall.ScissorCall(10, 490, 100, 100)))
        assertTrue(calls.any { it is GlCall.BlendColor })
        // No change -> no calls.
        assertTrue(GlStateDiff.diffDynamic(to, to, 600).isEmpty())
    }

    @Test
    public fun commandMappingDrawPath() {
        val commands =
            GpuCommandBuffer(
                listOf(
                    GpuCommand.BeginRenderPass(
                        renderPass = RenderPassHandle(handle(0)),
                        framebuffer = FramebufferHandle(handle(0)),
                        clearColors = listOf(Color(0.1f, 0.2f, 0.3f)),
                        clearDepth = 1f,
                    ),
                    GpuCommand.BindGraphicsPipeline(PipelineHandle(handle(0))),
                    GpuCommand.BindDescriptorSets(0, listOf(DescriptorSetHandle(handle(0)))),
                    GpuCommand.BindVertexBuffers(0, listOf(BufferHandle(handle(0)))),
                    GpuCommand.BindIndexBuffer(BufferHandle(handle(1)), 0, IndexType.UINT16),
                    GpuCommand.DrawIndexed(indexCount = 36),
                    GpuCommand.Draw(vertexCount = 3),
                    GpuCommand.EndRenderPass,
                ),
                label = "test",
            )
        val result = GlCommandMapper(FakeResolver()).map(commands)
        assertTrue(result.isFullySupported, "unsupported: ${result.unsupported}")
        assertEquals(2, result.drawCalls)
        assertTrue(result.calls.contains(GlCall.BindFramebuffer(GlCommandMapper.GL_FRAMEBUFFER, 500)))
        assertTrue(result.calls.any { it is GlCall.ClearColor && it.r == 0.1f })
        assertTrue(
            result.calls.contains(
                GlCall.Clear(GL11.GL_COLOR_BUFFER_BIT or GL11.GL_DEPTH_BUFFER_BIT or GL11.GL_STENCIL_BUFFER_BIT),
            ),
        )
        assertTrue(result.calls.contains(GlCall.BindProgram(400)))
        assertTrue(
            result.calls.contains(
                GlCall.BindBufferRange(GlCommandMapper.GL_UNIFORM_BUFFER, 0, 100, 0, 256),
            ),
        )
        assertTrue(result.calls.contains(GlCall.ActiveTexture(GlCommandMapper.GL_TEXTURE0 + 1)))
        assertTrue(result.calls.contains(GlCall.BindTexture(GL11.GL_TEXTURE_2D, 200)))
        assertTrue(result.calls.contains(GlCall.BindSampler(1, 300)))
        assertTrue(result.calls.contains(GlCall.BindVertexArray(600)))
        assertTrue(
            result.calls.contains(
                GlCall.DrawElements(GL11.GL_TRIANGLES, 36, GL11.GL_UNSIGNED_SHORT, 0),
            ),
        )
        assertTrue(result.calls.contains(GlCall.DrawArrays(GL11.GL_TRIANGLES, 0, 3)))
        assertEquals(GlCall.BindFramebuffer(GlCommandMapper.GL_FRAMEBUFFER, 0), result.calls.last())
    }

    @Test
    public fun commandMappingDeclaresUnsupported() {
        val commands =
            GpuCommandBuffer(
                listOf(
                    GpuCommand.BindComputePipeline(PipelineHandle(handle(9))),
                    GpuCommand.Dispatch(8, 1, 1),
                    GpuCommand.DrawIndirect(BufferHandle(handle(0))),
                    GpuCommand.WriteTimestamp(0, 0),
                    GpuCommand.ClearTexture(TextureHandle(handle(0)), Color.RED),
                ),
            )
        val result = GlCommandMapper(FakeResolver(), GlVersion.GL_3_3).map(commands)
        assertTrue(!result.isFullySupported)
        assertEquals(4, result.unsupported.size)
        assertTrue(result.unsupported.any { it.description.startsWith("Dispatch") })
        assertTrue(result.unsupported.any { it.description == "DrawIndirect" })

        // On a GL 4.6 context dispatch and indirect become real calls.
        val modern = GlCommandMapper(FakeResolver(), GlVersion(4, 6)).map(commands)
        assertTrue(modern.calls.contains(GlCall.DispatchCompute(8, 1, 1)))
        assertTrue(modern.calls.any { it is GlCall.DrawIndirect })
    }

    @Test
    public fun commandMappingCopiesAndBarriers() {
        val commands =
            GpuCommandBuffer(
                listOf(
                    GpuCommand.CopyBuffer(
                        BufferHandle(handle(0)),
                        BufferHandle(handle(1)),
                        listOf(dev.ma3d.renderpbr.BufferCopyRegion(0, 16, 64)),
                    ),
                    GpuCommand.FillBuffer(BufferHandle(handle(0)), 0, 256, 0xDEADBEEF.toInt()),
                    GpuCommand.UpdateBuffer(BufferHandle(handle(0)), 32, byteArrayOf(1, 2, 3, 4)),
                    GpuCommand.GenerateMipmaps(TextureHandle(handle(2))),
                    GpuCommand.MemoryBarrier(
                        srcStages = setOf(dev.ma3d.renderpbr.PipelineStage.COMPUTE_SHADER),
                        dstStages = setOf(dev.ma3d.renderpbr.PipelineStage.FRAGMENT_SHADER),
                        srcAccess = setOf(dev.ma3d.renderpbr.AccessKind.SHADER_WRITE),
                        dstAccess = setOf(dev.ma3d.renderpbr.AccessKind.SHADER_READ),
                    ),
                    GpuCommand.BeginDebugLabel("shadow-pass"),
                    GpuCommand.EndDebugLabel,
                ),
            )
        val result = GlCommandMapper(FakeResolver()).map(commands)
        assertTrue(result.calls.contains(GlCall.CopyBufferSubData(100, 101, 0, 16, 64)))
        assertTrue(result.calls.any { it is GlCall.ClearBufferData && it.value == 0xDEADBEEF.toInt() })
        assertTrue(result.calls.any { it is GlCall.BufferSubData && it.offset == 32L })
        assertTrue(result.calls.contains(GlCall.GenerateMipmaps(GL11.GL_TEXTURE_2D, 202)))
        assertTrue(
            result.calls.contains(
                GlCall.MemoryBarrier(GlCommandMapper.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT),
            ),
        )
        assertTrue(result.calls.contains(GlCall.DebugLabel("shadow-pass")))
    }

    @Test
    public fun pipelineSwitchDiffsState() {
        val commands =
            GpuCommandBuffer(
                listOf(
                    GpuCommand.BindGraphicsPipeline(PipelineHandle(handle(0))),
                    GpuCommand.BindVertexBuffers(0, listOf(BufferHandle(handle(0)))),
                    GpuCommand.Draw(3),
                    GpuCommand.BindGraphicsPipeline(PipelineHandle(handle(1))),
                    GpuCommand.Draw(3),
                ),
            )
        val result = GlCommandMapper(FakeResolver()).map(commands)
        // Second pipeline enables blending and disables culling/depth-write.
        assertTrue(result.calls.contains(GlCall.Enable(GlStateDiff.GL_BLEND)))
        assertTrue(result.calls.contains(GlCall.Disable(GlStateDiff.GL_CULL_FACE)))
        assertTrue(result.calls.contains(GlCall.DepthMask(false)))
        // VAO rebinds after pipeline switch (layout may differ).
        assertEquals(2, result.calls.count { it is GlCall.BindVertexArray })
    }
}
