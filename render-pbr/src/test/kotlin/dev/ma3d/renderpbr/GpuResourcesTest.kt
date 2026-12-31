package dev.ma3d.renderpbr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GpuResourcesTest {
    @Test fun `format byte sizes including compressed blocks`() {
        assertEquals(4L * 64 * 64, GpuFormat.RGBA8_UNORM.imageBytes(64, 64))
        assertEquals(8L, GpuFormat.BC1_RGBA.imageBytes(3, 3))
        assertEquals(16L * 4, GpuFormat.BC7_RGBA.imageBytes(8, 8))
        assertTrue(GpuFormat.DEPTH32_FLOAT.isDepth)
        assertFailsWith<IllegalArgumentException> { GpuFormat.R8_UNORM.imageBytes(0, 4) }
    }

    @Test fun `texture mip chain bytes and subresource offsets`() {
        val desc = TextureDesc.fullChain(64, 32, GpuFormat.RGBA8_UNORM, setOf(TextureUsage.SAMPLED))
        assertEquals(7, desc.mipLevels)
        assertEquals(64, desc.mipWidth(0))
        assertEquals(1, desc.mipWidth(6))
        var expected = 0L
        for (mip in 0 until desc.mipLevels) expected += desc.format.imageBytes(desc.mipWidth(mip), desc.mipHeight(mip))
        assertEquals(expected, desc.totalBytes())
        assertEquals(64L * 32 * 4, desc.subresourceOffset(1, 0))
        assertFailsWith<IllegalArgumentException> {
            TextureDesc(4, 4, GpuFormat.RGBA8_UNORM, setOf(TextureUsage.SAMPLED), mipLevels = 99)
        }
        assertFailsWith<IllegalArgumentException> {
            TextureDesc(16, 8, GpuFormat.RGBA8_UNORM, setOf(TextureUsage.SAMPLED), dimension = TextureDimension.CUBE, arrayLayers = 6)
        }
        val cube =
            TextureDesc(
                16,
                16,
                GpuFormat.RGBA8_UNORM,
                setOf(TextureUsage.SAMPLED),
                dimension = TextureDimension.CUBE,
                arrayLayers = 6,
            )
        assertEquals(16L * 16 * 4 * 6, cube.totalBytes())
    }

    @Test fun `generational handles detect use after destroy and slot reuse`() {
        val registry = GpuResourceRegistry()
        val first = registry.createBuffer(BufferDesc(256, setOf(BufferUsage.UNIFORM), label = "ubo"))
        assertTrue(registry.isLive(first))
        registry.destroyBuffer(first)
        assertFalse(registry.isLive(first))
        assertFailsWith<IllegalArgumentException> { registry.buffer(first) }
        val second = registry.createBuffer(BufferDesc(128, setOf(BufferUsage.VERTEX)))
        assertEquals(first.handle.index, second.handle.index)
        assertTrue(second.handle.generation > first.handle.generation)
        assertFailsWith<IllegalArgumentException> { registry.buffer(first) }
        assertEquals(GpuHandle(3, 7), GpuHandle.unpack(GpuHandle(3, 7).pack()))
    }

    @Test fun `vertex layout packing overlap and signature`() {
        val layout = VertexLayout.packed(listOf(GpuFormat.RGB32_FLOAT, GpuFormat.RG32_FLOAT, GpuFormat.RGBA8_UNORM))
        assertEquals(24, layout.stride)
        assertEquals(12, layout.attribute(1)?.offsetBytes)
        assertTrue(layout.signature().contains("0:RGB32_FLOAT@0"))
        assertFailsWith<IllegalArgumentException> {
            VertexLayout(listOf(VertexAttribute(0, GpuFormat.RGB32_FLOAT, 0), VertexAttribute(1, GpuFormat.R32_FLOAT, 4)))
        }
        assertFailsWith<IllegalArgumentException> {
            VertexLayout(listOf(VertexAttribute(0, GpuFormat.R32_FLOAT, 0), VertexAttribute(0, GpuFormat.R32_FLOAT, 4)))
        }
    }

    @Test fun `descriptor writes are validated against layout and usage`() {
        val registry = GpuResourceRegistry()
        val layout =
            DescriptorSetLayout(
                listOf(
                    DescriptorBinding(0, DescriptorKind.UNIFORM_BUFFER),
                    DescriptorBinding(1, DescriptorKind.COMBINED_TEXTURE_SAMPLER, count = 2),
                ),
            )
        val set = registry.allocateDescriptorSet(layout)
        assertEquals(listOf(0, 1), registry.unwrittenBindings(set))
        val ubo = registry.createBuffer(BufferDesc(64, setOf(BufferUsage.UNIFORM)))
        val wrong = registry.createBuffer(BufferDesc(64, setOf(BufferUsage.VERTEX)))
        assertFailsWith<IllegalArgumentException> { registry.writeDescriptors(set, listOf(DescriptorWrite(0, buffer = wrong))) }
        assertFailsWith<IllegalArgumentException> {
            registry.writeDescriptors(set, listOf(DescriptorWrite(0, buffer = ubo, bufferOffset = 32, bufferRange = 64)))
        }
        val tex = registry.createTexture(TextureDesc(8, 8, GpuFormat.RGBA8_SRGB, setOf(TextureUsage.SAMPLED)))
        val sampler = registry.createSampler(SamplerDesc())
        registry.writeDescriptors(
            set,
            listOf(
                DescriptorWrite(0, buffer = ubo),
                DescriptorWrite(1, arrayElement = 0, texture = tex, sampler = sampler),
                DescriptorWrite(1, arrayElement = 1, texture = tex, sampler = sampler),
            ),
        )
        assertTrue(registry.unwrittenBindings(set).isEmpty())
        assertFailsWith<IllegalArgumentException> { registry.writeDescriptors(set, listOf(DescriptorWrite(7, buffer = ubo))) }
    }

    @Test fun `framebuffer must match render pass attachments`() {
        val registry = GpuResourceRegistry()
        val pass =
            registry.createRenderPass(
                RenderPassDesc(
                    listOf(
                        AttachmentDesc(GpuFormat.RGBA8_UNORM),
                        AttachmentDesc(GpuFormat.DEPTH32_FLOAT, finalState = ResourceState.DEPTH_READ_ONLY),
                    ),
                ),
            )
        val color = registry.createTexture(TextureDesc(64, 64, GpuFormat.RGBA8_UNORM, setOf(TextureUsage.COLOR_ATTACHMENT)))
        val depth = registry.createTexture(TextureDesc(64, 64, GpuFormat.DEPTH32_FLOAT, setOf(TextureUsage.DEPTH_ATTACHMENT)))
        val fb = registry.createFramebuffer(pass, listOf(color, depth), 64, 64)
        assertEquals(Triple(64, 64, 1), registry.framebufferExtent(fb))
        assertFailsWith<IllegalArgumentException> { registry.createFramebuffer(pass, listOf(depth, color), 64, 64) }
        assertFailsWith<IllegalArgumentException> { registry.createFramebuffer(pass, listOf(color), 64, 64) }
        assertTrue(registry.leakReport().any { it.contains("framebuffer") })
    }

    @Test fun `suballocator best fit alignment coalescing and fragmentation`() {
        val alloc = GpuSuballocator(1024)
        val a = alloc.allocate(100, 16)!!
        val b = alloc.allocate(200, 256)!!
        assertEquals(0L, a.offset)
        assertEquals(256L, b.offset)
        assertEquals(300L, alloc.allocatedBytes)
        alloc.free(a)
        val c = alloc.allocate(50, 16)!!
        assertEquals(0L, c.offset)
        assertNull(alloc.allocate(10_000))
        alloc.free(b)
        alloc.free(c)
        assertEquals(1024L, alloc.largestFreeBlock)
        assertEquals(0f, alloc.fragmentation)
        assertFailsWith<IllegalArgumentException> { alloc.free(c) }
        // Property: random-ish deterministic sequence never overlaps live blocks.
        val rng = kotlin.random.Random(42)
        val live = ArrayList<Suballocation>()
        repeat(200) {
            if (live.isEmpty() || rng.nextBoolean()) {
                alloc.allocate(rng.nextLong(1, 128), 16)?.let { live.add(it) }
            } else {
                alloc.free(live.removeAt(rng.nextInt(live.size)))
            }
            val sorted = live.sortedBy { it.offset }
            for (i in 1 until sorted.size) {
                assertTrue(sorted[i].offset >= sorted[i - 1].offset + sorted[i - 1].size, "overlap at $i")
            }
            assertEquals(1024L, alloc.allocatedBytes + alloc.freeBytes)
        }
    }

    @Test fun `barrier planner emits minimal transitions and write hazards`() {
        val planner = BarrierPlanner()
        val tex = TextureHandle(GpuHandle(0, 1))
        val first = planner.transitionTexture(tex, ResourceState.TRANSFER_DST)!!
        assertEquals(ResourceState.UNDEFINED, first.oldState)
        assertTrue(AccessKind.TRANSFER_WRITE in first.dstAccess)
        val second = planner.transitionTexture(tex, ResourceState.SHADER_READ)!!
        assertTrue(PipelineStage.TRANSFER in second.srcStages)
        assertNull(planner.transitionTexture(tex, ResourceState.SHADER_READ))
        // Write -> write in the same state still needs a dependency.
        planner.transitionTexture(tex, ResourceState.COLOR_ATTACHMENT)
        assertTrue(planner.transitionTexture(tex, ResourceState.COLOR_ATTACHMENT) != null)
        assertEquals(ResourceState.COLOR_ATTACHMENT, planner.textureState(tex))
    }

    @Test fun `memory report budget and timeline semaphore`() {
        val registry = GpuResourceRegistry(budgetBytes = 1000)
        registry.createBuffer(BufferDesc(600, setOf(BufferUsage.STORAGE)))
        registry.createTexture(TextureDesc(10, 10, GpuFormat.RGBA8_UNORM, setOf(TextureUsage.SAMPLED)))
        val report = registry.memoryReport()
        assertEquals(1000L, report.totalBytes)
        assertFalse(report.overBudget)
        registry.createBuffer(BufferDesc(1, setOf(BufferUsage.STORAGE)))
        assertTrue(registry.memoryReport().overBudget)

        val semaphore = TimelineSemaphore()
        assertFalse(semaphore.waitFor(3, "frame"))
        semaphore.signal(2)
        assertEquals(1, semaphore.pendingWaits.size)
        semaphore.signal(3)
        assertTrue(semaphore.pendingWaits.isEmpty())
        assertTrue(semaphore.waitFor(3))
        assertFailsWith<IllegalArgumentException> { semaphore.signal(3) }
    }
}
