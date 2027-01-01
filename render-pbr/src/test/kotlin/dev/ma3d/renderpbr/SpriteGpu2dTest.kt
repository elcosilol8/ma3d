package dev.ma3d.renderpbr

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.render.BlendMode
import dev.ma3d.render.Camera2d
import dev.ma3d.render.Color
import dev.ma3d.render.FilterMode
import dev.ma3d.render.RectI
import dev.ma3d.render.SpriteBatchBuilder
import dev.ma3d.render.SpriteDraw
import dev.ma3d.render.SpriteRegion
import dev.ma3d.render.TextureId
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpriteGpu2dTest {
    private fun batch(): dev.ma3d.render.SpriteBatch {
        val region = SpriteRegion(TextureId(3), RectI(0, 0, 16, 16), 64, 64)
        val builder = SpriteBatchBuilder()
        builder.draw(SpriteDraw(region, Vec2(10f, 10f)))
        builder.draw(SpriteDraw(region, Vec2(30f, 10f)))
        builder.draw(
            SpriteDraw(region, Vec2(50f, 10f), blend = BlendMode.ADDITIVE),
        )
        return builder.build()
    }

    private class FakeResources : SpriteGpuResources {
        override fun pipelineFor(key: SpritePipelineKey): PipelineHandle = PipelineHandle(GpuHandle(100 + key.id, 0))

        override fun descriptorSetFor(texture: TextureId): DescriptorSetHandle = DescriptorSetHandle(GpuHandle(200 + texture.value, 0))

        override val vertexBuffer: BufferHandle = BufferHandle(GpuHandle(1, 0))
        override val indexBuffer: BufferHandle = BufferHandle(GpuHandle(2, 0))
        override val renderPass: RenderPassHandle = RenderPassHandle(GpuHandle(3, 0))
        override val framebuffer: FramebufferHandle = FramebufferHandle(GpuHandle(4, 0))
    }

    @Test
    fun `vertex packing layout and index width`() {
        val upload = SpriteVertexPacker.pack(batch())
        assertEquals(12, upload.vertexCount)
        assertEquals(18, upload.indexCount)
        assertEquals(12 * 20, upload.vertexBytes.size)
        assertEquals(IndexType.UINT16, upload.indexType)
        assertEquals(36, upload.indexBytes.size)
        val packed = SpriteVertexPacker.packTint(1f, 0.5f, 0f, 1f)
        val unpacked = SpriteVertexPacker.unpackTint(packed)
        assertEquals(1f, unpacked[0], 0.01f)
        assertEquals(0.5f, unpacked[1], 0.01f)
        assertEquals(1f, unpacked[3], 0.01f)
    }

    @Test
    fun `camera uniforms map center to ndc origin`() {
        val camera = Camera2d(Vec2(100f, 50f), Vec2(800f, 600f), zoom = 2f)
        val matrix = Camera2dUniforms.viewProjection(camera)
        val center = Camera2dUniforms.transform(matrix, Vec2(100f, 50f))
        assertTrue(abs(center.x) < 0.001f && abs(center.y) < 0.001f, "center=$center")
        val right = Camera2dUniforms.transform(matrix, Vec2(300f, 50f))
        assertTrue(abs(right.x - 1f) < 0.001f, "right=$right")
        val up = Camera2dUniforms.transform(matrix, Vec2(100f, -100f))
        assertTrue(abs(up.y - 1f) < 0.001f, "up=$up")
        assertEquals(
            Camera2dUniforms.PUSH_CONSTANT_BYTES,
            Camera2dUniforms.pushConstants(camera, 1.5f).size,
        )
    }

    @Test
    fun `command recording binds state once per run`() {
        val camera = Camera2d(Vec2.ZERO, Vec2(640f, 480f))
        val commands =
            SpriteCommandRecorder.record(
                batch(),
                camera,
                FakeResources(),
                Color.BLACK,
            )
        assertTrue(commands.first() is GpuCommand.BeginRenderPass)
        assertTrue(commands.last() is GpuCommand.EndRenderPass)
        val stats = SpriteCommandRecorder.statistics(commands)
        assertEquals(2, stats.drawCalls)
        assertEquals(2, stats.pipelineBinds)
        assertEquals(1, stats.descriptorBinds)
        assertEquals(6, stats.triangles)
    }

    @Test
    fun `ring buffer wraps and rejects oversize`() {
        val ring = SpriteRingBuffer(capacityBytes = 1024, framesInFlight = 2)
        ring.beginFrame()
        val first = ring.allocate(600)
        assertNotNull(first)
        assertEquals(0, first.offset)
        val second = ring.allocate(600)
        assertNotNull(second)
        assertTrue(second.wrapped)
        assertEquals(0, second.offset)
        assertNull(ring.allocate(4096))
        ring.reset()
        assertEquals(0, ring.usedThisFrame())
    }

    @Test
    fun `post fx vignette scanlines palette pixelate`() {
        val framebuffer = Framebuffer(32, 32)
        framebuffer.clear(Vec3(1f, 1f, 1f))
        PostFx2d.vignette(framebuffer, strength = 0.8f)
        assertTrue(framebuffer.pixel(0, 0).x < framebuffer.pixel(16, 16).x)

        val scanned = Framebuffer(16, 16)
        scanned.clear(Vec3(1f, 1f, 1f))
        PostFx2d.scanlines(scanned, strength = 0.5f, lineHeight = 4)
        assertTrue(scanned.pixel(0, 0).x < 1f)

        val palette = listOf(Vec3.ZERO, Vec3(1f, 0f, 0f), Vec3(1f, 1f, 1f))
        val quantized = Framebuffer(8, 8)
        quantized.clear(Vec3(0.9f, 0.1f, 0.1f))
        PostFx2d.quantizeToPalette(quantized, palette, ditherAmount = 0.05f)
        assertEquals(Vec3(1f, 0f, 0f), quantized.pixel(4, 4))

        val pixelated = Framebuffer(16, 16)
        pixelated.clear(Vec3.ZERO)
        pixelated.setPixel(0, 0, Vec3(1f, 1f, 1f))
        PostFx2d.pixelate(pixelated, blockSize = 4)
        assertTrue(pixelated.pixel(3, 3).x > 0f)
        assertEquals(0f, pixelated.pixel(15, 15).x)

        val aberrated = Framebuffer(16, 16)
        aberrated.clear(Vec3(0.5f, 0.5f, 0.5f))
        PostFx2d.chromaticAberration(aberrated, amountPixels = 2f)
        assertEquals(0.5f, aberrated.pixel(8, 8).x, 0.001f)
    }

    @Test
    fun `pipeline keys are distinct per state`() {
        val ids =
            BlendMode.entries.flatMap { blend ->
                FilterMode.entries.map { filter -> SpritePipelineKey(blend, filter).id }
            }
        assertEquals(ids.size, ids.distinct().size)
    }
}
