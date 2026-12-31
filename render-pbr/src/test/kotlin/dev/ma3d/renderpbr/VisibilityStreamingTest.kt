package dev.ma3d.renderpbr

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VisibilityStreamingTest {
    @Test fun `hiz pyramid reduces and occludes conservatively`() {
        val depth = FloatArray(8 * 8) { 0.5f }
        val pyramid = HiZPyramid(8, 8, depth)
        assertEquals(4, pyramid.levelCount)
        assertTrue(pyramid.isOccluded(Vec2(0.4f, 0.4f), Vec2(0.6f, 0.6f), nearestDepth = 0.8f))
        assertTrue(!pyramid.isOccluded(Vec2(0.4f, 0.4f), Vec2(0.6f, 0.6f), nearestDepth = 0.3f))
        assertTrue(pyramid.isOccluded(Vec2(2f, 2f), Vec2(3f, 3f), nearestDepth = 0.1f))
        // One far texel keeps the whole footprint visible (conservative).
        depth[0] = 1f
        val withHole = HiZPyramid(8, 8, depth)
        assertTrue(!withHole.isOccluded(Vec2(0f, 0f), Vec2(1f, 1f), nearestDepth = 0.8f))
    }

    @Test fun `software occlusion culls behind a wall but not beside it`() {
        val viewProjection = Mat4.perspective(1.0f, 1.7f, 0.1f, 100f)
        val culler = SoftwareOcclusionCuller()
        val items =
            listOf(
                OcclusionItem(1, Vec3(0f, 0f, -5f), radius = 2f, isOccluder = true),
                OcclusionItem(2, Vec3(0f, 0f, -10f), radius = 0.5f),
                OcclusionItem(3, Vec3(5f, 0f, -10f), radius = 0.5f),
                OcclusionItem(4, Vec3(0f, 0f, 5f), radius = 1f),
            )
        val result = culler.cull(items, viewProjection, Vec3.ZERO)
        assertTrue(1 in result.visibleIds, result.toString())
        assertTrue(2 in result.culledIds, result.toString())
        assertTrue(3 in result.visibleIds, result.toString())
        assertTrue(4 in result.culledIds, result.toString())
        assertEquals(4, result.testedCount)
    }

    @Test fun `lod selection hysteresis and morph`() {
        val chain =
            LodChain(
                listOf(
                    LodLevel(0, 0.5f, 10000),
                    LodLevel(1, 0.2f, 4000),
                    LodLevel(2, 0.05f, 1000),
                    LodLevel(3, 0f, 200),
                ),
            )
        assertEquals(0, chain.select(0.9f))
        assertEquals(1, chain.select(0.3f))
        assertEquals(3, chain.select(0.01f))
        val selector = LodSelector(chain, hysteresis = 0.2f)
        assertEquals(0, selector.update(7, 0.9f))
        // Just below the 0.5 threshold: hysteresis keeps the fine level.
        assertEquals(0, selector.update(7, 0.49f))
        assertEquals(1, selector.update(7, 0.3f))
        assertTrue(chain.morphFactor(0.21f) > 0f)
        val fraction = LodChain.screenHeightFraction(radius = 1f, distance = 10f, tanHalfFovY = 0.5f)
        assertEquals(0.2f, fraction, 1e-6f)
    }

    @Test fun `hlod clusters merge and select proxies at distance`() {
        val items =
            (0 until 20).map { i ->
                HlodItem(i, Vec3((i % 5).toFloat(), 0f, (i / 5).toFloat()), radius = 0.5f, triangleCount = 1000)
            }
        val clusters = HlodBuilder.build(items, cellSize = 10f)
        assertEquals(1, clusters.size)
        assertTrue(clusters[0].triangleSavings > 0)
        val far = HlodBuilder.select(clusters, Vec3(0f, 0f, 200f), tanHalfFovY = 0.5f)
        assertEquals(1, far.proxyClusters.size)
        assertTrue(far.estimatedTriangles < 20000)
        val near = HlodBuilder.select(clusters, Vec3(2f, 0f, 2f), tanHalfFovY = 0.5f)
        assertEquals(20, near.individualItems.size)
        val hierarchy = HlodBuilder.buildHierarchy(items, fineCellSize = 2f)
        assertTrue(hierarchy.isNotEmpty())
        assertEquals(20, hierarchy.sumOf { it.items.size })
    }

    @Test fun `texture streaming uploads by priority and evicts under budget`() {
        val texture = StreamingTexture(1, 256, 256, GpuFormat.RGBA8_UNORM, mipLevels = 9)
        val other = StreamingTexture(2, 256, 256, GpuFormat.RGBA8_UNORM, mipLevels = 9)
        val manager =
            TextureStreamingManager(
                budgetBytes = texture.totalBytes,
                maxUploadBytesPerFrame = texture.totalBytes * 2,
            )
        manager.register(texture)
        manager.register(other)
        val (uploads, stats) =
            manager.update(
                listOf(StreamingRequest(1, desiredMip = 0, priority = 1f)),
            )
        assertEquals(listOf(1 to 0), uploads)
        assertEquals(0, manager.residentMip(1))
        assertTrue(stats.residentBytes <= stats.budgetBytes)
        // Second texture forces eviction of the first (LRU, not requested now).
        manager.update(listOf(StreamingRequest(2, desiredMip = 0, priority = 1f)))
        assertTrue(manager.residentBytes <= texture.totalBytes, "resident ${manager.residentBytes}")
        assertTrue(manager.residentMip(1) > 0 || manager.residentMip(1) == -1)
        assertEquals(0, manager.residentMip(2))
        // Pinned textures survive eviction pressure.
        manager.pin(2, true)
        manager.update(listOf(StreamingRequest(1, desiredMip = 0, priority = 1f)))
        assertEquals(0, manager.residentMip(2))
        assertEquals(2, TextureStreamingManager.desiredMip(uvFootprint = 0.02f, textureSize = 256, mipLevels = 9))
        assertEquals(0, TextureStreamingManager.desiredMip(uvFootprint = 0.001f, textureSize = 256, mipLevels = 9))
    }

    @Test fun `virtual texture feedback allocation fallback and indirection`() {
        val vt = VirtualTexture(virtualWidth = 4096, virtualHeight = 4096, pageSize = 128, physicalSlots = 4)
        assertEquals(32 to 32, vt.pagesAtMip(0))
        val page = vt.pageForUv(0.5f, 0.5f, mip = 0)
        assertEquals(VirtualPage(0, 16, 16), page)
        val loaded = vt.processFeedback(listOf(page, VirtualPage(0, 0, 0), VirtualPage(0, 1, 0)))
        assertEquals(3, loaded.size)
        assertTrue(vt.isResident(page))
        assertEquals(emptyList(), vt.processFeedback(listOf(page)))
        // Fill the pool; the least recently used page is evicted.
        vt.processFeedback(listOf(VirtualPage(0, 2, 0), VirtualPage(0, 3, 0)))
        assertEquals(4, vt.residentPages)
        assertTrue(!vt.isResident(VirtualPage(0, 0, 0)) || !vt.isResident(VirtualPage(0, 1, 0)))
        // Fallback: a missing fine page resolves to a resident coarse page.
        val coarse = VirtualPage(2, 4, 4)
        vt.processFeedback(listOf(coarse))
        val resolved = vt.resolveWithFallback(VirtualPage(0, 16, 16))
        assertTrue(resolved != null)
        val indirection = vt.indirectionTexture(mip = 2)
        val (pagesX, pagesY) = vt.pagesAtMip(2)
        assertEquals(pagesX * pagesY * 2, indirection.size)
        val at = (4 * pagesX + 4) * 2
        assertTrue(indirection[at] >= 0)
        assertEquals(2, indirection[at + 1])
        val feedback = vt.feedbackPages(listOf(Vec2(0.5f, 0.5f), Vec2(0.51f, 0.5f), Vec2(0f, 0f)), mip = 0)
        assertTrue(feedback.size in 2..3)
    }

    @Test fun `screen space error helpers are consistent`() {
        val error =
            ScreenSpaceError.geometricErrorPixels(
                worldError = 0.1f,
                distance = 10f,
                screenHeightPixels = 1080,
                tanHalfFovY = 0.5f,
            )
        assertTrue(error in 10f..11f, "error $error")
        val (center, radius) =
            ScreenSpaceError.boundingSphereRadius(
                listOf(Vec3(-1f, 0f, 0f), Vec3(1f, 0f, 0f)),
            )
        assertEquals(Vec3.ZERO, center)
        assertEquals(1f, radius, 1e-6f)
        assertTrue(ScreenSpaceError.isBehindCamera(Vec3(0f, 0f, 5f), Vec3.ZERO, Vec3(0f, 0f, -1f), 1f))
        assertTrue(!ScreenSpaceError.isBehindCamera(Vec3(0f, 0f, -5f), Vec3.ZERO, Vec3(0f, 0f, -1f), 1f))
    }
}
