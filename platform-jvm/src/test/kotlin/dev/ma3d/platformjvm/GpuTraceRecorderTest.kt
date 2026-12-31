package dev.ma3d.platformjvm

import dev.ma3d.render.Color
import dev.ma3d.renderpbr.AttachmentDesc
import dev.ma3d.renderpbr.BarrierPlanner
import dev.ma3d.renderpbr.BufferDesc
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.DescriptorBinding
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.DescriptorSetLayout
import dev.ma3d.renderpbr.DescriptorWrite
import dev.ma3d.renderpbr.GpuCommand
import dev.ma3d.renderpbr.GpuCommandBuilder
import dev.ma3d.renderpbr.GpuFormat
import dev.ma3d.renderpbr.GpuResourceRegistry
import dev.ma3d.renderpbr.GraphicsPipelineDesc
import dev.ma3d.renderpbr.RenderPassDesc
import dev.ma3d.renderpbr.ResourceState
import dev.ma3d.renderpbr.ShaderModuleDesc
import dev.ma3d.renderpbr.ShaderStage
import dev.ma3d.renderpbr.TextureDesc
import dev.ma3d.renderpbr.TextureUsage
import dev.ma3d.renderpbr.VertexLayout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GpuTraceRecorderTest {
    private class Fixture {
        val registry = GpuResourceRegistry()
        val color =
            registry.createTexture(
                TextureDesc(64, 64, GpuFormat.RGBA8_UNORM, setOf(TextureUsage.COLOR_ATTACHMENT, TextureUsage.SAMPLED)),
            )
        val pass = registry.createRenderPass(RenderPassDesc(listOf(AttachmentDesc(GpuFormat.RGBA8_UNORM))))
        val framebuffer = registry.createFramebuffer(pass, listOf(color), 64, 64)
        val vs = registry.createShader(ShaderModuleDesc(ShaderStage.VERTEX, glslSource = "void main(){}"))
        val fs = registry.createShader(ShaderModuleDesc(ShaderStage.FRAGMENT, glslSource = "void main(){}"))
        val layout = DescriptorSetLayout(listOf(DescriptorBinding(0, DescriptorKind.UNIFORM_BUFFER)))
        val pipeline =
            registry.createGraphicsPipeline(
                GraphicsPipelineDesc(
                    shaders = mapOf(ShaderStage.VERTEX to vs, ShaderStage.FRAGMENT to fs),
                    vertexLayout = VertexLayout.packed(listOf(GpuFormat.RGB32_FLOAT)),
                    descriptorLayouts = listOf(layout),
                    renderPass = pass,
                ),
            )
        val ubo = registry.createBuffer(BufferDesc(256, setOf(BufferUsage.UNIFORM)))
        val set =
            registry.allocateDescriptorSet(layout).also {
                registry.writeDescriptors(it, listOf(DescriptorWrite(0, buffer = ubo)))
            }
        val vertices = registry.createBuffer(BufferDesc(4096, setOf(BufferUsage.VERTEX)))

        fun frame(drawCount: Int = 3): dev.ma3d.renderpbr.GpuCommandBuffer {
            val planner = BarrierPlanner()
            val barrier = planner.transitionTexture(color, ResourceState.COLOR_ATTACHMENT)!!
            return GpuCommandBuilder("frame")
                .add(GpuCommand.PipelineBarrier(listOf(barrier)))
                .beginPass(pass, framebuffer, listOf(Color(0.1f, 0.1f, 0.1f)))
                .bindPipeline(pipeline)
                .bindPipeline(pipeline)
                .bindSets(0, set)
                .add(GpuCommand.BindVertexBuffers(0, listOf(vertices)))
                .viewport(64f, 64f)
                .viewport(64f, 64f)
                .scissor(64, 64)
                .draw(drawCount)
                .endPass()
                .build()
        }
    }

    @Test fun `vulkan trace has explicit barriers and negative viewport height`() {
        val fixture = Fixture()
        val trace = VulkanRecorder(fixture.registry).record(fixture.frame())
        val text = trace.render()
        assertTrue("vkBeginCommandBuffer" in text, text)
        assertTrue("VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL" in text, text)
        assertTrue("vkCmdBeginRenderPass" in text, text)
        assertTrue("vkCmdBindDescriptorSets" in text, text)
        assertTrue("h=-64.0" in text, text)
        assertTrue("vkCmdDraw(cmd, vertexCount=3" in text, text)
        assertTrue("vkEndCommandBuffer" in text, text)
        assertTrue(trace.warnings.isEmpty(), trace.warnings.toString())
    }

    @Test fun `opengl trace elides redundant state`() {
        val fixture = Fixture()
        val trace = OpenGlRecorder().record(fixture.frame())
        val text = trace.render()
        assertTrue("glBindFramebuffer" in text, text)
        assertTrue("glClear(GL_COLOR_BUFFER_BIT" in text, text)
        assertEquals(1, trace.countCalls("glUseProgram"))
        assertEquals(1, trace.countCalls("glViewport"))
        assertTrue(trace.elidedStateChanges >= 2, "elided ${trace.elidedStateChanges}")
        assertTrue("glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT)" in text, text)
        assertTrue("glDrawArraysInstancedBaseInstance" in text, text)
    }

    @Test fun `trace diff finds first divergence and similarity`() {
        val fixture = Fixture()
        val a = VulkanRecorder(fixture.registry).record(fixture.frame(3))
        val b = VulkanRecorder(fixture.registry).record(fixture.frame(6))
        val diff = TraceReplay.diff(a, b)
        assertTrue(!diff.identical)
        assertTrue(diff.expectedLine!!.contains("vertexCount=3"), diff.describe())
        assertTrue(diff.actualLine!!.contains("vertexCount=6"), diff.describe())
        assertTrue(diff.similarity > 0.9f, "similarity ${diff.similarity}")
        assertTrue(TraceReplay.diff(a, a).identical)
        val empty = TraceReplay.diff(emptyList(), emptyList())
        assertTrue(empty.identical && empty.similarity == 1f)
    }

    @Test fun `frame capture round trips and verifies`() {
        val fixture = Fixture()
        val capture = FrameCapture.capture(fixture.frame(), fixture.registry)
        val replayed = FrameCapture.capture(capture.decodeCommands(), fixture.registry)
        assertTrue(capture.verifyAgainst(replayed).isEmpty(), capture.verifyAgainst(replayed).toString())
        val changed = FrameCapture.capture(fixture.frame(9), fixture.registry)
        val problems = capture.verifyAgainst(changed)
        assertTrue(problems.any { "fingerprint" in it }, problems.toString())
        assertTrue(problems.any { "vulkan trace" in it }, problems.toString())
    }

    @Test fun `replay ring buffer bounds memory and diffs consecutive frames`() {
        val fixture = Fixture()
        val ring = ReplayRingBuffer(capacity = 2)
        ring.push(FrameCapture.capture(fixture.frame(3), fixture.registry))
        ring.push(FrameCapture.capture(fixture.frame(3), fixture.registry))
        ring.push(FrameCapture.capture(fixture.frame(6), fixture.registry))
        assertEquals(2, ring.size)
        val diffs = ring.consecutiveDiffs()
        assertEquals(2, diffs.size)
        assertTrue(diffs[0].identical)
        assertTrue(!diffs[1].identical)
    }
}
