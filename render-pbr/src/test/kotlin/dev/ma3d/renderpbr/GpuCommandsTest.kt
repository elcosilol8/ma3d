package dev.ma3d.renderpbr

import dev.ma3d.render.Color
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Minimal valid device setup shared by the command tests. */
internal class GpuFixture {
    val registry = GpuResourceRegistry()
    val color = registry.createTexture(TextureDesc(64, 64, GpuFormat.RGBA8_UNORM, setOf(TextureUsage.COLOR_ATTACHMENT)))
    val depth = registry.createTexture(TextureDesc(64, 64, GpuFormat.DEPTH32_FLOAT, setOf(TextureUsage.DEPTH_ATTACHMENT)))
    val pass =
        registry.createRenderPass(
            RenderPassDesc(listOf(AttachmentDesc(GpuFormat.RGBA8_UNORM), AttachmentDesc(GpuFormat.DEPTH32_FLOAT))),
        )
    val framebuffer = registry.createFramebuffer(pass, listOf(color, depth), 64, 64)
    val vertexShader = registry.createShader(ShaderModuleDesc(ShaderStage.VERTEX, glslSource = "void main(){}"))
    val fragmentShader = registry.createShader(ShaderModuleDesc(ShaderStage.FRAGMENT, glslSource = "void main(){}"))
    val computeShader = registry.createShader(ShaderModuleDesc(ShaderStage.COMPUTE, glslSource = "void main(){}"))
    val layout = DescriptorSetLayout(listOf(DescriptorBinding(0, DescriptorKind.UNIFORM_BUFFER)))
    val pipeline =
        registry.createGraphicsPipeline(
            GraphicsPipelineDesc(
                shaders = mapOf(ShaderStage.VERTEX to vertexShader, ShaderStage.FRAGMENT to fragmentShader),
                vertexLayout = VertexLayout.packed(listOf(GpuFormat.RGB32_FLOAT)),
                descriptorLayouts = listOf(layout),
                renderPass = pass,
            ),
        )
    val computePipeline = registry.createComputePipeline(ComputePipelineDesc(computeShader, listOf(layout)))
    val ubo = registry.createBuffer(BufferDesc(256, setOf(BufferUsage.UNIFORM)))
    val set =
        registry.allocateDescriptorSet(layout).also {
            registry.writeDescriptors(it, listOf(DescriptorWrite(0, buffer = ubo)))
        }
    val vertices = registry.createBuffer(BufferDesc(4096, setOf(BufferUsage.VERTEX)))
    val indices = registry.createBuffer(BufferDesc(1024, setOf(BufferUsage.INDEX)))

    fun validFrame(): GpuCommandBuffer =
        GpuCommandBuilder("frame")
            .debugLabel("main")
            .beginPass(pass, framebuffer, listOf(Color(0.1f, 0.2f, 0.3f)))
            .bindPipeline(pipeline)
            .bindSets(0, set)
            .add(GpuCommand.BindVertexBuffers(0, listOf(vertices)))
            .add(GpuCommand.BindIndexBuffer(indices))
            .viewport(64f, 64f)
            .scissor(64, 64)
            .drawIndexed(36, instanceCount = 4)
            .draw(3)
            .endPass()
            .endDebugLabel()
            .bindCompute(computePipeline)
            .add(GpuCommand.BindDescriptorSets(0, listOf(set), compute = true))
            .dispatch(8, 2)
            .build()
}

class GpuCommandsTest {
    @Test fun `valid frame passes validation and reports stats`() {
        val fixture = GpuFixture()
        val frame = fixture.validFrame()
        assertTrue(GpuCommandValidator.validate(frame, fixture.registry).isEmpty())
        val stats = frame.stats()
        assertEquals(1, stats.drawCalls)
        assertEquals(1, stats.indexedDrawCalls)
        assertEquals(36L * 4, stats.indicesSubmitted)
        assertEquals(1, stats.dispatches)
        assertEquals(16L, stats.workgroups)
        assertEquals(1, stats.renderPasses)
    }

    @Test fun `builder fails fast on state machine mistakes`() {
        val fixture = GpuFixture()
        assertFailsWith<IllegalStateException> { GpuCommandBuilder().draw(3) }
        assertFailsWith<IllegalStateException> { GpuCommandBuilder().endPass() }
        val builder = GpuCommandBuilder().beginPass(fixture.pass, fixture.framebuffer)
        assertFailsWith<IllegalStateException> { builder.beginPass(fixture.pass, fixture.framebuffer) }
        assertFailsWith<IllegalStateException> { builder.build() }
        assertFailsWith<IllegalStateException> { builder.dispatch(1) }
    }

    @Test fun `validator collects every violation in a broken stream`() {
        val fixture = GpuFixture()
        val broken =
            GpuCommandBuffer(
                listOf(
                    GpuCommand.Draw(3),
                    GpuCommand.BeginRenderPass(fixture.pass, fixture.framebuffer),
                    GpuCommand.Dispatch(1),
                    GpuCommand.CopyBuffer(fixture.vertices, fixture.indices, listOf(BufferCopyRegion(0, 0, 16))),
                    GpuCommand.DrawIndexed(3),
                    GpuCommand.EndDebugLabel,
                ),
            )
        val errors = GpuCommandValidator.validate(broken, fixture.registry)
        val messages = errors.joinToString("\n") { it.message }
        assertTrue("draw outside" in messages, messages)
        assertTrue("dispatch inside" in messages, messages)
        assertTrue("inside a render pass" in messages, messages)
        assertTrue("without an index buffer" in messages, messages)
        assertTrue("never ended" in messages, messages)
        assertTrue(errors.size >= 6, messages)
    }

    @Test fun `validator catches unwritten descriptor bindings`() {
        val fixture = GpuFixture()
        val emptySet = fixture.registry.allocateDescriptorSet(fixture.layout)
        val frame =
            GpuCommandBuilder()
                .beginPass(fixture.pass, fixture.framebuffer)
                .bindPipeline(fixture.pipeline)
                .bindSets(0, emptySet)
                .add(GpuCommand.BindVertexBuffers(0, listOf(fixture.vertices)))
                .viewport(64f, 64f)
                .draw(3)
                .endPass()
                .build()
        val errors = GpuCommandValidator.validate(frame, fixture.registry)
        assertTrue(errors.any { "unwritten" in it.message }, errors.toString())
    }

    @Test fun `codec round trips every command kind and fingerprint is stable`() {
        val fixture = GpuFixture()
        val planner = BarrierPlanner()
        val barrier = planner.transitionTexture(fixture.color, ResourceState.SHADER_READ)!!
        val original =
            GpuCommandBuffer(
                fixture.validFrame().commands +
                    listOf(
                        GpuCommand.PipelineBarrier(listOf(barrier)),
                        GpuCommand.PushConstants(ShaderStage.FRAGMENT, 0, byteArrayOf(1, 2, 3, 4)),
                        GpuCommand.UpdateBuffer(fixture.ubo, 16, byteArrayOf(9, 8, 7)),
                        GpuCommand.CopyBuffer(fixture.vertices, fixture.indices, listOf(BufferCopyRegion(0, 4, 64))),
                        GpuCommand.SetBlendConstants(Color(0.5f, 0.25f, 0f)),
                        GpuCommand.InsertDebugMarker("checkpoint"),
                        GpuCommand.WriteTimestamp(0, 3),
                        GpuCommand.MemoryBarrier(
                            setOf(PipelineStage.COMPUTE_SHADER),
                            setOf(PipelineStage.FRAGMENT_SHADER),
                            setOf(AccessKind.SHADER_WRITE),
                            setOf(AccessKind.SHADER_READ),
                        ),
                    ),
                label = "capture",
            )
        val decoded = GpuCommandCodec.decode(GpuCommandCodec.encode(original))
        assertEquals("capture", decoded.label)
        assertEquals(original.commands, decoded.commands)
        assertEquals(original.fingerprint(), decoded.fingerprint())
        assertEquals(16, original.fingerprint().length)
        assertFailsWith<IllegalArgumentException> { GpuCommandCodec.decode(byteArrayOf(1, 2, 3, 4, 5)) }
    }

    @Test fun `optimizer removes redundant state but keeps draws`() {
        val fixture = GpuFixture()
        val frame =
            GpuCommandBuilder()
                .beginPass(fixture.pass, fixture.framebuffer)
                .bindPipeline(fixture.pipeline)
                .bindPipeline(fixture.pipeline)
                .viewport(64f, 64f)
                .viewport(64f, 64f)
                .scissor(64, 64)
                .scissor(64, 64)
                .bindSets(0, fixture.set)
                .bindSets(0, fixture.set)
                .add(GpuCommand.BindVertexBuffers(0, listOf(fixture.vertices)))
                .draw(3)
                .viewport(32f, 32f)
                .draw(3)
                .endPass()
                .build()
        val (optimized, removed) = frame.optimize()
        assertEquals(4, removed)
        assertEquals(2, optimized.stats().drawCalls)
        assertTrue(GpuCommandValidator.validate(optimized, fixture.registry).isEmpty())
    }

    @Test fun `indirect args pack unpack and scissor intersection`() {
        val args = IndirectDrawArgs(36, 4, 2, 1)
        assertEquals(args, IndirectDrawArgs.unpack(args.pack()))
        val indexed = IndirectIndexedArgs(99, 2, 3, -5, 7)
        assertEquals(indexed, IndirectIndexedArgs.unpack(byteArrayOf(0, 0) + indexed.pack(), offset = 2))
        assertEquals(ScissorRect(10, 10, 20, 20), ScissorRect(0, 0, 30, 30).intersect(ScissorRect(10, 10, 40, 40)))
        assertEquals(null, ScissorRect(0, 0, 5, 5).intersect(ScissorRect(10, 10, 5, 5)))
        assertTrue(ScissorRect(0, 0, 10, 10).contains(9, 9))
    }
}
