package dev.ma3d.renderpbr

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave6RenderDepthTest {
    private fun input(
        width: Int,
        height: Int,
        color: (Int, Int) -> Vec3,
        depth: Float = 5f,
        motion: Vec2 = Vec2.ZERO,
    ): TemporalInput =
        TemporalInput(
            width = width,
            height = height,
            color = Array(width * height) { color(it % width, it / width) },
            depth = FloatArray(width * height) { depth },
            motion = Array(width * height) { motion },
        )

    @Test
    fun `jitter sequence is centred and covers subpixel cells`() {
        val jitter = JitterSequence(phases = 16)
        val offsets = (0L until 16L).map { jitter.offset(it) }
        assertTrue(offsets.all { it.x in -0.5f..0.5f && it.y in -0.5f..0.5f })
        // Distinct phases land in distinct cells (low discrepancy).
        val cells =
            offsets
                .map {
                    kotlin.math.floor((it.x + 0.5f) * 4f).toInt() to
                        kotlin.math.floor((it.y + 0.5f) * 4f).toInt()
                }.toSet()
        assertTrue(cells.size >= 12, "jitter cells $cells")
        assertEquals(offsets[0], jitter.offset(16))
        assertTrue(JitterSequence.phasesForScale(0.5f) > JitterSequence.phasesForScale(1f))
        assertEquals(1280, UpscaleQuality.PERFORMANCE.renderSize(2560, 1440).first)
    }

    @Test
    fun `temporal upscaler converges on static scene and upscales`() {
        val upscaler =
            TemporalUpscaler(
                displayWidth = 32,
                displayHeight = 32,
                settings = TemporalSettings(sharpening = 0f),
            )
        val frame = input(16, 16, { x, y -> Vec3(x / 16f, y / 16f, 0.5f) })
        var output = upscaler.resolve(frame)
        assertEquals(32 * 32, output.size)
        repeat(20) { output = upscaler.resolve(frame) }
        val stats = assertNotNull(upscaler.lastStats)
        assertTrue(stats.converged, stats.describe())
        assertEquals(0f, stats.historyRejectedFraction, 1e-6f)
        // Centre pixel approximates the source gradient.
        val centre = output[16 * 32 + 16]
        assertTrue(abs(centre.x - 0.5f) < 0.1f, "centre $centre")
        assertTrue(abs(centre.z - 0.5f) < 0.01f, "centre $centre")
    }

    @Test
    fun `temporal rejects history on depth discontinuity and reactive mask`() {
        val upscaler =
            TemporalUpscaler(16, 16, TemporalSettings(sharpening = 0f))
        upscaler.resolve(input(16, 16, { _, _ -> Vec3.ONE }, depth = 5f))
        // Same colour, wildly different depth: history must be rejected.
        val output = upscaler.resolve(input(16, 16, { _, _ -> Vec3.ZERO }, depth = 50f))
        assertTrue(output.all { it == Vec3.ZERO }, "disoccluded pixels must be fresh")
        assertTrue(upscaler.lastStats!!.historyRejectedFraction > 0.9f)
        // Reactive mask forces fresh colour even with matching depth.
        val reactive = input(16, 16, { _, _ -> Vec3(1f, 0f, 0f) }, depth = 50f)
        reactive.reactive.fill(1f)
        val reactiveOut = upscaler.resolve(reactive)
        assertTrue(reactiveOut.all { abs(it.x - 1f) < 0.01f }, "reactive must be fresh")
    }

    @Test
    fun `dynamic resolution governor holds budget with hysteresis`() {
        val governor = DynamicResolutionGovernor(targetFrameMs = 16.67f, initialScale = 0.75f)
        repeat(200) { governor.update(25f) }
        assertTrue(governor.scale < 0.75f, governor.describe())
        assertTrue(governor.scale >= governor.minScale)
        val slowScale = governor.scale
        repeat(400) { governor.update(8f) }
        assertTrue(governor.scale > slowScale, governor.describe())
        assertTrue(governor.scale <= governor.maxScale)
        // Dead band: on-target frames do not change scale.
        val settled = DynamicResolutionGovernor(initialScale = 0.8f)
        repeat(100) { settled.update(16.67f) }
        assertEquals(0.8f, settled.scale, 1e-6f)
        assertEquals(0, settled.scaleChanges)
    }

    @Test
    fun `froxel volumetrics integrate fog with transmittance`() {
        val config =
            FroxelGridConfig(tilesX = 8, tilesY = 8, depthSlices = 16, near = 0.1f, far = 50f)
        val volumetrics = FroxelVolumetrics(config, anisotropyG = 0.2f)
        // Identity inverse view-projection: froxel centres land near the
        // origin where the height fog is densest; integration behaviour
        // (transmittance falloff) is what this test pins.
        val inverse = Mat4.IDENTITY
        volumetrics.inject(
            volumes =
                listOf(
                    DensityVolume.HeightFog(
                        baseDensity = 0.05f,
                        heightFalloff = 0.1f,
                        albedo = Vec3.ONE,
                    ),
                ),
            lights =
                listOf(
                    VolumetricLight.Directional(Vec3(0f, 1f, 0f).normalized(), Vec3.ONE),
                ),
            cameraPosition = Vec3.ZERO,
            inverseViewProjection = inverse,
        )
        assertTrue(volumetrics.meanExtinction() > 0f)
        val integration = volumetrics.integrate()
        val (nearScatter, nearT) = integration.sample(4, 4, depth = 1f)
        val (farScatter, farT) = integration.sample(4, 4, depth = 40f)
        assertTrue(farT < nearT, "transmittance must decrease: $nearT -> $farT")
        assertTrue(farT in 0f..1f)
        assertTrue(farScatter.length() >= nearScatter.length())
        val composited = integration.composite(Vec3.ONE, 4, 4, depth = 40f)
        assertTrue(composited.isFinite())
        assertEquals(config.bufferBytes.toInt(), volumetrics.packBuffer().size)
        // Phase function: forward scattering brighter with g > 0.
        assertTrue(
            PhaseFunction.henyeyGreenstein(1f, 0.5f) >
                PhaseFunction.henyeyGreenstein(-1f, 0.5f),
        )
        assertEquals(1f, PhaseFunction.transmittance(0f, 100f), 1e-6f)
    }

    @Test
    fun `density volumes fall off and shadow callback dims injection`() {
        val sphere =
            DensityVolume.Sphere(Vec3.ZERO, radius = 2f, density = 1f, softness = 0.5f)
        assertEquals(1f, sphere.densityAt(Vec3.ZERO), 1e-6f)
        assertEquals(0f, sphere.densityAt(Vec3(5f, 0f, 0f)), 1e-6f)
        val mid = sphere.densityAt(Vec3(1.5f, 0f, 0f))
        assertTrue(mid in 0.01f..0.99f, "soft edge $mid")
        val box =
            DensityVolume.Box(Vec3(-1f, -1f, -1f), Vec3.ONE, density = 0.5f, softness = 0f)
        assertEquals(0.5f, box.densityAt(Vec3.ZERO), 1e-6f)
        assertEquals(0f, box.densityAt(Vec3(2f, 0f, 0f)), 1e-6f)
    }

    @Test
    fun `projected decals blend by priority angle and edge fade`() {
        val base = DecalMaterial(albedo = Color.WHITE, roughness = 0.9f)
        val scorch =
            ProjectedDecal.facing(
                id = 1,
                center = Vec3.ZERO,
                surfaceNormal = Vec3.UP,
                size = Vec3(2f, 2f, 1f),
                material =
                    DecalMaterial(
                        albedo = Color.BLACK,
                        roughness = 0.4f,
                        opacity = 1f,
                    ),
                priority = 1,
            )
        val paint =
            ProjectedDecal.facing(
                id = 2,
                center = Vec3.ZERO,
                surfaceNormal = Vec3.UP,
                size = Vec3(1f, 1f, 1f),
                material = DecalMaterial(albedo = Color.RED, opacity = 0.5f),
                priority = 2,
            )
        val stack = DecalStack(listOf(paint, scorch))
        assertEquals(listOf(1, 2), stack.decals.map { it.id })
        val centre = stack.evaluate(Vec3.ZERO, Vec3.UP, base)
        assertEquals(listOf(1, 2), centre.appliedDecalIds)
        // Black then 50% red on top.
        assertTrue(abs(centre.albedo.r - 0.5f) < 0.05f, "albedo ${centre.albedo}")
        assertTrue(centre.roughness < base.roughness)
        // Outside both boxes: base unchanged.
        val outside = stack.evaluate(Vec3(10f, 0f, 0f), Vec3.UP, base)
        assertTrue(outside.appliedDecalIds.isEmpty())
        assertEquals(Color.WHITE, outside.albedo)
        // Surface facing away: angle fade kills the decal.
        val backFacing = stack.evaluate(Vec3.ZERO, Vec3(0f, -1f, 0f), base)
        assertTrue(backFacing.appliedDecalIds.isEmpty(), "back-facing must fade out")
        assertNotNull(scorch.uvAt(Vec3.ZERO))
        assertNull(scorch.uvAt(Vec3(10f, 0f, 0f)))
    }

    @Test
    fun `decal atlas packs without overlap and reports full`() {
        val atlas = DecalAtlas(128, 128, padding = 2)
        val placements = mutableListOf<DecalAtlas.Placement>()
        var id = 1
        while (true) {
            val placement = atlas.place(id, 32, 32) ?: break
            placements += placement
            id++
            if (id > 64) break
        }
        assertTrue(placements.size >= 9, "placed ${placements.size}")
        for (i in placements.indices) {
            for (j in i + 1 until placements.size) {
                val a = placements[i]
                val b = placements[j]
                val overlap =
                    a.x < b.x + b.width &&
                        b.x < a.x + a.width &&
                        a.y < b.y + b.height &&
                        b.y < a.y + a.height
                assertTrue(!overlap, "overlap $a $b")
            }
        }
        assertTrue(atlas.occupancy in 0f..1f)
        assertNull(atlas.place(999, 512, 512))
        // Re-placing the same id returns the same placement.
        assertEquals(placements[0], atlas.place(placements[0].decalId, 32, 32))
    }

    @Test
    fun `virtual texturing streams by priority within budget`() {
        val desc = VirtualTextureDesc(textureId = 1, width = 4096, height = 4096, pageSize = 128)
        assertTrue(desc.mipLevels >= 5)
        assertEquals(32, desc.pagesX(0))
        val pageBytes = desc.pageBytes
        val streamer =
            VirtualTextureStreamer(
                atlasSlotsX = 8,
                atlasSlotsY = 8,
                budgetBytes = pageBytes * 16,
                maxUploadsPerFrame = 4,
                evictionGraceFrames = 2,
            )
        streamer.registerTexture(desc)
        val missingCoarsest = streamer.ensureCoarsestMip(1)
        assertTrue(missingCoarsest.isEmpty(), "coarsest mip must fit: $missingCoarsest")
        // Feedback: one hot page, many cold pages.
        val hot = VirtualTexturePage(1, 0, 5, 5)
        val feedback =
            listOf(PageFeedback(hot, coveragePixels = 10000)) +
                (0 until 10).map { PageFeedback(VirtualTexturePage(1, 0, it, 0), 10) }
        val plan = streamer.planFrame(feedback)
        assertTrue(plan.uploads.size <= 4, plan.describe())
        assertTrue(hot in plan.uploads, "hottest page uploads first: ${plan.uploads}")
        assertTrue(plan.withinBudget, plan.describe())
        assertEquals(PageState.RESIDENT, streamer.stateOf(hot))
        // Resolve falls back to coarser resident mip for unloaded pages.
        val unresolved = VirtualTexturePage(1, 0, 20, 20)
        val resolved = streamer.resolve(unresolved)
        assertNotNull(resolved, "coarsest mip fallback must resolve")
        assertTrue(resolved.mipDelta > 0)
        val entry = streamer.pageTableEntry(hot)
        assertTrue(entry.resident)
        assertEquals(entry, PageTableEntry.unpackRgba(entry.packRgba()))
        assertNotNull(streamer.atlasUv(hot, 0.5f, 0.5f))
    }

    @Test
    fun `virtual texturing evicts LRU but never pinned`() {
        val desc = VirtualTextureDesc(textureId = 2, width = 1024, height = 1024, pageSize = 128)
        val streamer =
            VirtualTextureStreamer(
                atlasSlotsX = 4,
                atlasSlotsY = 1,
                budgetBytes = desc.pageBytes * 4,
                maxUploadsPerFrame = 8,
                evictionGraceFrames = 0,
            )
        streamer.registerTexture(desc)
        streamer.ensureCoarsestMip(2)
        val first = (0 until 3).map { VirtualTexturePage(2, 0, it, 0) }
        streamer.planFrame(first.map { PageFeedback(it, 100) })
        assertEquals(4, streamer.residentCount)
        // New pages force eviction of the oldest unpinned.
        val next = (3 until 6).map { VirtualTexturePage(2, 0, it, 0) }
        val plan = streamer.planFrame(next.map { PageFeedback(it, 100) })
        assertTrue(plan.evictions.isNotEmpty(), plan.describe())
        assertTrue(plan.withinBudget, plan.describe())
        // Pinned coarsest mip survives.
        val coarsest = VirtualTexturePage(2, desc.mipLevels - 1, 0, 0)
        assertEquals(PageState.PINNED, streamer.stateOf(coarsest))
        assertTrue(coarsest !in plan.evictions)
    }

    @Test
    fun `feedback analyzer deduplicates and page pack round trips`() {
        val page = VirtualTexturePage(7, 2, 100, 200)
        assertEquals(page, VirtualTexturePage.unpack(page.pack()))
        val raw = longArrayOf(page.pack(), page.pack(), FeedbackAnalyzer.NO_SAMPLE, VirtualTexturePage(7, 2, 1, 1).pack())
        val feedback = FeedbackAnalyzer.analyze(raw)
        assertEquals(2, feedback.size)
        assertEquals(2, feedback.first { it.page == page }.coveragePixels)
    }

    @Test
    fun `id buffer rasterizes with depth and marquee`() {
        val buffer = IdBuffer(64, 64)
        // Far quad id=5, nearer quad id=9 overlapping centre.
        buffer.rasterizeQuad(5, 8f, 8f, 56f, 56f, quadDepth = 10f)
        buffer.rasterizeQuad(9, 24f, 24f, 40f, 40f, quadDepth = 5f)
        assertEquals(9, buffer.pick(32, 32).id)
        assertEquals(5, buffer.pick(12, 12).id)
        assertEquals(PickId.NONE, buffer.pick(2, 2).id)
        assertEquals(setOf(5, 9), buffer.idsInRect(0, 0, 63, 63))
        assertEquals(setOf(9), buffer.idsInRect(28, 28, 36, 36))
        val coverage = buffer.coverage()
        assertTrue(coverage.getValue(9) in 200..300, "coverage $coverage")
        // Radius pick finds the quad from just outside it.
        assertEquals(5, buffer.pickWithRadius(6, 32, radius = 4).id)
        // RGBA round trip (GPU readback shape).
        val bytes = buffer.toRgbaBytes()
        val loaded = IdBuffer(64, 64)
        loaded.loadRgbaBytes(bytes)
        assertEquals(9, loaded.pick(32, 32).id)
        assertEquals(5, loaded.pick(12, 12).id)
        // Encoding round trips at extremes.
        for (id in listOf(1, 255, 256, 65535, PickId.MAX_ID)) {
            assertEquals(id, PickId.decode(PickId.encode(id)))
            val floats = PickId.encodeFloat(id)
            assertEquals(
                id,
                PickId.decodeBytes(
                    (floats[0] * 255f).toInt(),
                    (floats[1] * 255f).toInt(),
                    (floats[2] * 255f).toInt(),
                ),
            )
        }
    }

    @Test
    fun `selection model modes and registry recycling`() {
        val buffer = IdBuffer(32, 32)
        buffer.rasterizeQuad(3, 0f, 0f, 16f, 32f, quadDepth = 1f)
        buffer.rasterizeQuad(4, 16f, 0f, 32f, 32f, quadDepth = 1f)
        val selection = SelectionModel()
        assertTrue(selection.click(buffer.pick(8, 16)))
        assertEquals(setOf(3), selection.selection)
        assertTrue(selection.click(buffer.pick(24, 16), SelectionMode.ADD))
        assertEquals(setOf(3, 4), selection.selection)
        assertTrue(selection.click(buffer.pick(8, 16), SelectionMode.TOGGLE))
        assertEquals(setOf(4), selection.selection)
        assertTrue(selection.marquee(buffer, 0, 0, 31, 31, SelectionMode.REPLACE))
        assertEquals(setOf(3, 4), selection.selection)
        assertTrue(selection.hover(buffer.pick(8, 16)))
        assertEquals(3, selection.hoveredId)
        assertTrue(!selection.hover(buffer.pick(8, 16)))

        val registry = PickRegistry<String>()
        val a = registry.register("a")
        val b = registry.register("b")
        assertTrue(a != b)
        assertEquals(a, registry.register("a"))
        assertTrue(registry.unregister("a"))
        val c = registry.register("c")
        assertEquals(a, c, "ids recycle")
        assertEquals("c", registry.resolve(PickHit(c, 0, 0)))
        assertNull(registry.resolve(PickHit(PickId.NONE, 0, 0)))
    }

    @Test
    fun `ssr reflects a wall into a glossy floor`() {
        // Floor (bottom half, normal up, glossy) reflecting a bright
        // wall (top half, red). View space: floor depth 6, wall depth 8.
        val width = 32
        val height = 32
        val color =
            Array(width * height) { index ->
                if (index / width < height / 2) Vec3(1f, 0f, 0f) else Vec3(0.1f, 0.1f, 0.1f)
            }
        // Floor is a real plane at view y = -1.59 (depth 6 at row 24):
        // depth = 3.18 / (2v - 1) for the bottom half.
        val depth =
            FloatArray(width * height) { index ->
                val row = index / width
                if (row < height / 2) {
                    // Wall where the reflected ray actually reaches it.
                    11.8f
                } else {
                    val v = (row + 0.5f) / height
                    3.18f / (2f * v - 1f)
                }
            }
        val normals =
            Array(width * height) { index ->
                if (index / width < height / 2) Vec3(0f, 0f, 1f) else Vec3.UP
            }
        val roughness = FloatArray(width * height) { 0.1f }
        val ssr =
            ScreenSpaceReflections(
                width,
                height,
                color,
                depth,
                normals,
                roughness,
                tanHalfFovY = 0.5f,
                aspect = 1f,
            )
        val (reflected, hit) = ssr.reflect(16, 24)
        assertTrue(hit.hit, "floor pixel should reflect the wall: $hit")
        assertTrue(reflected.x > reflected.y, "reflection should be reddish: $reflected")
        // Rough surface: no SSR.
        roughness.fill(0.9f)
        val rough =
            ScreenSpaceReflections(
                width,
                height,
                color,
                depth,
                normals,
                roughness,
                tanHalfFovY = 0.5f,
                aspect = 1f,
            )
        assertTrue(!rough.trace(16, 24).hit)
        // Note: roughness was mutated above; restore for the full pass.
        roughness.fill(0.1f)
        val (_, stats) = ssr.render()
        assertTrue(stats.hitFraction > 0f, stats.describe())
        // Hi-Z minimum depth tracks the nearest surface in the cell
        // (floor plane nearer than the wall at the cell's bottom rows).
        val cellMin = ssr.hiZ.minDepthAt(0.5f, 0.5f, level = 3)
        assertTrue(cellMin in 6f..8f, "hi-z min $cellMin")
        // Projection round trip.
        val point = ssr.viewPosition(10, 20)
        val projected = assertNotNull(ssr.project(point))
        assertTrue(abs(projected.first - 10.5f / 32f) < 0.01f)
        assertTrue(abs(projected.third - depth[20 * width + 10]) < 0.01f)
    }
}
