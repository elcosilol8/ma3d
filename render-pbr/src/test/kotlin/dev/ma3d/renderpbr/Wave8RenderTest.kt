package dev.ma3d.renderpbr

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.math.Vec4
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Wave 8 CPU/golden tests: per-object TAA velocity, material virtual
 * texturing, depth-tightened clustered + depth post, CSM depth
 * management, and the Rotlang shader front end.
 *
 * Everything here is deterministic CPU math: the GPU kernels in
 * gpu-lwjgl mirror these definitions and are structure-checked there;
 * dispatch/readback is lavapipe CI work, not claimed here.
 */
public class Wave8RenderTest {
    private fun assertNear(
        expected: Float,
        actual: Float,
        tolerance: Float = 1e-4f,
        message: String = "",
    ) {
        assertTrue(abs(expected - actual) <= tolerance, "$message expected $expected, got $actual")
    }

    // -- Object velocity -------------------------------------------------

    @Test
    public fun trackerDetectsSpawnMoveTeleportAndCameraCut() {
        val tracker = ObjectVelocityTracker(VelocityTrackerSettings(teleportDistance = 2f))
        val spawn = tracker.update(listOf(ObjectPose(1, Mat4.translation(Vec3.ZERO))))
        assertEquals(HistoryInvalidReason.SPAWNED, spawn[0].invalidReason)
        assertFalse(spawn[0].historyValid)

        val moved = tracker.update(listOf(ObjectPose(1, Mat4.translation(Vec3(0.5f, 0f, 0f)))))
        assertTrue(moved[0].historyValid)
        assertNear(0.5f, moved[0].translationDelta)
        // Previous model is last frame's current model.
        assertNear(0f, moved[0].previousModel[0, 3])
        assertNear(0.5f, moved[0].currentModel[0, 3])

        val teleported = tracker.update(listOf(ObjectPose(1, Mat4.translation(Vec3(10f, 0f, 0f)))))
        assertEquals(HistoryInvalidReason.TELEPORTED, teleported[0].invalidReason)
        assertNear(1f, teleported[0].effectiveReactive())

        tracker.notifyCameraCut()
        val cut = tracker.update(listOf(ObjectPose(1, Mat4.translation(Vec3(10.1f, 0f, 0f)))))
        assertEquals(HistoryInvalidReason.CAMERA_CUT, cut[0].invalidReason)

        val recovered = tracker.update(listOf(ObjectPose(1, Mat4.translation(Vec3(10.2f, 0f, 0f)))))
        assertTrue(recovered[0].historyValid)
        assertNotNull(tracker.lastStats)
    }

    @Test
    public fun rigidVertexMotionIsObjectMotionNotCameraOnly() {
        // Identity view-projection: clip == world, uv = (x/2+.5, .5-y/2).
        val state =
            ObjectMotionState(
                objectId = 7,
                kind = VelocityObjectKind.RIGID,
                previousModel = Mat4.translation(Vec3.ZERO),
                currentModel = Mat4.translation(Vec3(0.2f, -0.1f, 0f)),
                reactive = 0f,
                invalidReason = HistoryInvalidReason.NONE,
                translationDelta = 0.22f,
                rotationDelta = 0f,
            )
        val motion =
            VelocityProjection.rigidVertexMotion(
                Vec3.ZERO,
                state,
                Mat4.IDENTITY,
                Mat4.IDENTITY,
            )
        assertTrue(motion.valid)
        assertNear(0.1f, motion.velocityUv.x)
        assertNear(0.05f, motion.velocityUv.y)
        // A static object under the same static camera has zero motion:
        // the difference is exactly what wave 7 could not express.
        val staticState = state.copy(currentModel = Mat4.translation(Vec3.ZERO))
        val staticMotion =
            VelocityProjection.rigidVertexMotion(Vec3.ZERO, staticState, Mat4.IDENTITY, Mat4.IDENTITY)
        assertNear(0f, staticMotion.velocityUv.x)
        assertNear(0f, staticMotion.velocityUv.y)
    }

    @Test
    public fun skinnedVertexMotionUsesPreviousBones() {
        val state =
            ObjectMotionState(
                objectId = 3,
                kind = VelocityObjectKind.SKINNED,
                previousModel = Mat4.IDENTITY,
                currentModel = Mat4.IDENTITY,
                reactive = 0f,
                invalidReason = HistoryInvalidReason.NONE,
                translationDelta = 0f,
                rotationDelta = 0f,
            )
        val skin = SkinWeights(intArrayOf(0, 1), floatArrayOf(0.5f, 0.5f))
        val previousBones = listOf(Mat4.IDENTITY, Mat4.IDENTITY)
        val currentBones = listOf(Mat4.IDENTITY, Mat4.translation(Vec3(0.4f, 0f, 0f)))
        val motion =
            VelocityProjection.skinnedVertexMotion(
                Vec3.ZERO,
                skin,
                currentBones,
                previousBones,
                state,
                Mat4.IDENTITY,
                Mat4.IDENTITY,
            )
        // Half-weighted bone moved 0.4 in x -> 0.2 world -> 0.1 uv.
        assertNear(0.1f, motion.velocityUv.x)
    }

    @Test
    public fun velocityCodecRoundTripsWithinHalfPrecision() {
        for (value in listOf(0f, 0.001f, -0.25f, 0.5f, 1f, -2.5f)) {
            val decoded = VelocityCodec.unpackRg16f(VelocityCodec.packRg16f(Vec2(value, -value)))
            assertNear(value, decoded.x, 0.002f, "codec x for $value")
            assertNear(-value, decoded.y, 0.002f, "codec y for $value")
        }
        assertTrue(VelocityCodec.quantizationError(Vec2(0.1f, 0.2f)) < 0.001f)
    }

    @Test
    public fun velocityRasterizerDepthTestsAndDilatesByTile() {
        val buffer = VelocityBuffer(16, 16)

        fun triangle(
            z: Float,
            velocity: Vec2,
            id: Int,
        ): VelocityTriangle =
            VelocityTriangle(
                clipPositions =
                    arrayOf(
                        Vec4(-1f, -1f, z, 1f),
                        Vec4(3f, -1f, z, 1f),
                        Vec4(-1f, 3f, z, 1f),
                    ),
                velocities = arrayOf(velocity, velocity, velocity),
                objectId = id,
            )
        // Far background first, then a nearer foreground triangle.
        buffer.rasterize(listOf(triangle(0.8f, Vec2.ZERO, 1)))
        buffer.rasterize(listOf(triangle(-0.5f, Vec2(0.2f, 0f), 2)))
        val center = buffer.index(8, 8)
        assertEquals(2, buffer.objectIds[center])
        assertNear(0.2f, buffer.velocity[center].x, 1e-5f)
        assertTrue(buffer.coveredFraction() > 0.9f)

        // Dilation: a lone foreground pixel drags its whole tile.
        val sparse = VelocityBuffer(16, 16)
        val at = sparse.index(2, 2)
        sparse.depth[at] = 0.1f
        sparse.velocity[at] = Vec2(0.3f, -0.1f)
        sparse.objectIds[at] = 9
        val dilated = sparse.dilateByTiles(tileSize = 8)
        assertEquals(9, dilated.objectIds[dilated.index(7, 7)])
        assertNear(0.3f, dilated.velocity[dilated.index(0, 0)].x)
        // Neighbouring tile untouched.
        assertEquals(0, dilated.objectIds[dilated.index(15, 15)])
        assertTrue(sparse.tileMaxSpeedPixels(8).max() > 0f)
    }

    @Test
    public fun objectAwareResolveRejectsDifferentObjectAtSameDepth() {
        val width = 8
        val height = 8
        val resolver = ObjectAwareTaaResolver(width, height, historyWeight = 0.9f)

        fun bufferWith(id: Int): VelocityBuffer {
            val buffer = VelocityBuffer(width, height)
            for (i in buffer.objectIds.indices) {
                buffer.objectIds[i] = id
                buffer.depth[i] = 0.5f
            }
            return buffer
        }
        val red = Array(width * height) { Vec3(1f, 0f, 0f) }
        val blue = Array(width * height) { Vec3(0f, 0f, 1f) }
        resolver.resolve(red, bufferWith(1))
        // Same depth, different object: history must be rejected, so the
        // output is pure fresh blue, not a purple ghost.
        val swapped = resolver.resolve(blue, bufferWith(2))
        assertNear(0f, swapped[0].x)
        assertNear(1f, swapped[0].z)
        assertEquals(width * height, resolver.lastStats!!.objectMismatch)
        // Same object again: history blends.
        val blended = resolver.resolve(blue, bufferWith(2))
        assertEquals(width * height, resolver.lastStats!!.accepted)
        assertNear(1f, blended[0].z, 0.01f)
    }

    @Test
    public fun velocityGlslVariantsCarryPreviousFrameInputs() {
        val skinned = VelocityGlsl.vertexShader(VelocityObjectKind.SKINNED)
        assertTrue(skinned.contains("previousBones"))
        assertTrue(skinned.contains("previousModel"))
        val rigid = VelocityGlsl.vertexShader(VelocityObjectKind.RIGID)
        assertTrue(rigid.contains("previousViewProjection"))
        assertFalse(rigid.contains("previousBones"))
        assertTrue(VelocityGlsl.fragmentShader().contains("outVelocity"))
    }

    // -- Material virtual texturing --------------------------------------

    private fun testMaterial(): VirtualMaterialDesc =
        VirtualMaterialDesc(
            materialId = 5,
            width = 4096,
            height = 4096,
            channels =
                listOf(
                    MaterialChannel.ALBEDO,
                    MaterialChannel.NORMAL,
                    MaterialChannel.ORM,
                    MaterialChannel.EMISSIVE,
                ),
            pageSize = 128,
        )

    @Test
    public fun materialMipSelectionFollowsFootprintAndAnisotropy() {
        val material = testMaterial()
        // 1 texel per pixel: mip 0.
        val sharp = material.desiredMipFromDerivatives(Vec2(1f / 4096f, 0f), Vec2(0f, 1f / 4096f))
        assertEquals(0, sharp.mipFloor)
        // 16 texels per pixel isotropically: mip ~4.
        val blurry = material.desiredMipFromDerivatives(Vec2(16f / 4096f, 0f), Vec2(0f, 16f / 4096f))
        assertTrue(blurry.mipFloor in 3..4, "expected mip ~4, got ${blurry.mipFloor}")
        // Grazing angle: minor axis sharp, major axis stretched.
        val grazing = material.desiredMipFromDerivatives(Vec2(1f / 4096f, 0f), Vec2(0f, 32f / 4096f))
        assertTrue(grazing.anisotropy > 8f)
        assertTrue(grazing.anisotropicTaps() >= 8)
        assertTrue(grazing.mipFloor < blurry.mipFloor)
    }

    @Test
    public fun materialStreamerRespectsBandwidthLatencyAndFallback() {
        val material = testMaterial()
        val groupBytes = material.groupBytes(0)
        val streamer =
            MaterialStreamer(
                atlasSlots = 256,
                settings =
                    MaterialStreamingSettings(
                        bandwidthBytesPerFrame = groupBytes * 2,
                        uploadLatencyFrames = 2,
                        maxUploadsPerFrame = 64,
                    ),
            )
        streamer.registerMaterial(material)
        val pinned = streamer.pinCoarsestMips()
        assertTrue(pinned.isNotEmpty())
        // Coarsest mip is resident immediately: fallback never black.
        val coarse = VirtualTexturePage(5, material.mipLevels - 1, 0, 0)
        assertNotNull(streamer.resolveResident(coarse))

        val feedback =
            (0 until 8).map { pageX ->
                MaterialFeedback(materialId = 5, mip = 0, pageX = pageX, pageY = 0, coveragePixels = 1000, mipError = 2f)
            }
        val plan = streamer.planFrame(feedback)
        assertTrue(plan.withinBandwidth, plan.describe())
        assertTrue(plan.uploadBytes <= groupBytes * 2)
        assertTrue(plan.deferredRequests > 0, "bandwidth must defer some uploads")
        assertTrue(plan.pageTableUpdates.isNotEmpty())
        // Uploads are in flight, not yet resident.
        val firstUpload = plan.uploads.first { it.mip == 0 }
        assertEquals(GroupState.IN_FLIGHT, streamer.stateOf(firstUpload))
        // Fallback resolves to a coarser resident ancestor meanwhile.
        val fallback = streamer.resolveResident(firstUpload)
        assertNotNull(fallback)
        assertTrue(fallback.page.mip > 0)
        // Two more frames: latency elapses, group becomes resident.
        streamer.planFrame(emptyList())
        streamer.planFrame(emptyList())
        assertEquals(GroupState.RESIDENT, streamer.stateOf(firstUpload))
        val sample = streamer.atlasUv(material, Vec2(0.01f, 0.01f), desiredMip = 0, atlasSizeTexels = 2048)
        assertNotNull(sample)
        assertTrue(sample.uv.x in 0f..1f && sample.uv.y in 0f..1f)
        assertTrue(streamer.stats().uploadsScheduled > 0)
    }

    @Test
    public fun materialFeedbackCodecAggregatesAndSparseSamplingRotates() {
        val feedback =
            listOf(
                MaterialFeedback(5, 1, 2, 3, coveragePixels = 10),
                MaterialFeedback(5, 1, 2, 3, coveragePixels = 5),
                MaterialFeedback(5, 0, 0, 0, coveragePixels = 7),
            )
        val streamer = MaterialStreamer(atlasSlots = 16)
        val aggregated = streamer.aggregate(feedback)
        assertEquals(2, aggregated.size)
        assertEquals(15, aggregated.first { it.mip == 1 }.coveragePixels)

        val raw = MaterialFeedbackCodec.encode(feedback) + longArrayOf(0L, 0L)
        val decoded = MaterialFeedbackCodec.decode(raw, stride = 2)
        assertEquals(2, decoded.size)
        // Checkerboard: exactly one of 16 phases writes a given pixel.
        var writes = 0
        for (frame in 0L until 16L) {
            if (MaterialFeedbackCodec.writesFeedback(3, 5, frame, stride = 4)) writes++
        }
        assertEquals(1, writes)
        assertTrue(MaterialVtGlsl.samplingSnippet(4).contains("vtSampleMaterial"))
    }

    // -- Depth clustered + post ------------------------------------------

    private fun testCamera(convention: DepthConvention = DepthConvention.REVERSE_Z): DepthCamera =
        DepthCamera(near = 0.1f, far = 100f, fovYRadians = 1.0f, aspect = 16f / 9f, convention = convention)

    @Test
    public fun depthConventionsRoundTripAndReconstruct() {
        for (convention in DepthConvention.entries) {
            val camera = testCamera(convention)
            for (distance in listOf(0.2f, 1f, 5f, 30f, 90f)) {
                val depth01 = camera.depth01FromDistance(distance)
                assertNear(distance, camera.linearizeDepth(depth01), distance * 0.001f + 1e-4f, "$convention $distance")
            }
            val uv = Vec2(0.3f, 0.7f)
            val viewPos = camera.reconstructViewPosition(uv, camera.depth01FromDistance(8f))
            assertNear(-8f, viewPos.z, 1e-3f)
            val back = camera.projectViewPosition(viewPos)
            assertNear(uv.x, back.x, 1e-5f)
            assertNear(uv.y, back.y, 1e-5f)
        }
        // Reverse-Z: near maps to 1, far to 0.
        val reverse = testCamera(DepthConvention.REVERSE_Z)
        assertNear(1f, reverse.depth01FromDistance(0.1f), 1e-5f)
        assertNear(0f, reverse.depth01FromDistance(100f), 1e-5f)
        assertTrue(reverse.isSky(0f))
    }

    @Test
    public fun depthTighteningRemovesLightsBehindGeometry() {
        val camera = testCamera()
        val width = 64
        val height = 64
        // Geometry wall at 10m everywhere except a sky strip on top
        // (one full tile row, so those tiles are genuinely empty).
        val depth =
            FloatArray(width * height) { index ->
                if (index / width < 16) 0f else camera.depth01FromDistance(10f)
            }
        val grid = DepthClusterGrid(tilesX = 4, tilesY = 4, slices = 8)
        val bounds = TileDepthBounds.build(depth, width, height, camera, tileSize = 16)
        assertTrue(bounds.emptyTileFraction() > 0f, "sky strip tiles must be empty")

        val nearLight = DepthClusterLight(Vec3(0f, 0f, -10f), radius = 5f, intensity = 10f)
        val farLight = DepthClusterLight(Vec3(0f, 0f, -60f), radius = 5f, intensity = 10f)
        val lights = listOf(nearLight, farLight)
        val naive = DepthClusterAssigner.assign(lights, grid, camera, null)
        val tightened = DepthClusterAssigner.assign(lights, grid, camera, bounds)
        assertTrue(naive.totalAssignments > 0)
        assertTrue(
            tightened.totalAssignments < naive.totalAssignments,
            "tightening must remove far-light assignments: ${tightened.describe()} vs ${naive.describe()}",
        )
        // The far light (index 1) is assigned nowhere after tightening:
        // geometry at 10m occludes its whole depth range in every tile.
        assertTrue(tightened.lightsPerCluster.none { cluster -> 1 in cluster })
        assertTrue(tightened.lightsPerCluster.any { cluster -> 0 in cluster })
        val savings = DepthClusterAssigner.tighteningSavings(lights, grid, camera, bounds)
        assertTrue(savings > 0.2f, "expected meaningful savings, got $savings")
        // Packed index buffer round-trips counts.
        val packed = DepthClusterAssigner.packIndexBuffer(tightened)
        var counted = 0
        for (cluster in 0 until grid.clusterCount) counted += packed[cluster * 2 + 1]
        assertEquals(tightened.totalAssignments, counted)
    }

    @Test
    public fun clusterCapSpillsLeastImportantLights() {
        val camera = testCamera()
        val grid = DepthClusterGrid(tilesX = 1, tilesY = 1, slices = 1)
        val lights =
            (0 until 10).map { index ->
                DepthClusterLight(Vec3(0f, 0f, -10f), radius = 50f, intensity = (index + 1).toFloat())
            }
        val assignment = DepthClusterAssigner.assign(lights, grid, camera, null, maxLightsPerCluster = 3)
        assertEquals(3, assignment.totalAssignments)
        assertEquals(7, assignment.spilledAssignments)
        // Brightest lights survive the cap.
        assertEquals(listOf(9, 8, 7), assignment.lightsPerCluster[0].toList())
    }

    @Test
    public fun depthPostNormalsAoAndBilateral() {
        val camera = testCamera()
        val width = 32
        val height = 32
        // Flat wall at 10m: normals face the camera, AO fully visible.
        val flat = FloatArray(width * height) { camera.depth01FromDistance(10f) }
        val normals = DepthPost.reconstructNormals(flat, width, height, camera)
        assertTrue(normals[16 * width + 16].z > 0.99f)
        val flatAo = DepthPost.horizonAo(flat, width, height, camera, radiusPixels = 8)
        assertTrue(flatAo[16 * width + 16] > 0.95f, "flat wall AO should be ~1, got ${flatAo[16 * width + 16]}")

        // A closer block occludes its neighbourhood.
        val blocked = flat.copyOf()
        for (y in 12 until 20) {
            for (x in 12 until 20) blocked[y * width + x] = camera.depth01FromDistance(6f)
        }
        val blockedAo = DepthPost.horizonAo(blocked, width, height, camera, radiusPixels = 10)
        assertTrue(blockedAo.min() < 0.95f, "occluder must reduce AO somewhere")

        // Bilateral upsample of a constant field is constant.
        val lowRes = FloatArray(16 * 16) { 0.42f }
        val upsampled =
            DepthPost.jointBilateralUpsample(lowRes, 16, 16, blocked, normals, width, height, camera)
        assertTrue(upsampled.all { abs(it - 0.42f) < 1e-4f })

        // Contact shadow: occluder 1m in front of the wall, between
        // surface and light (within the thickness window).
        val contactDepth = flat.copyOf()
        for (y in 12 until 20) {
            for (x in 12 until 20) contactDepth[y * width + x] = camera.depth01FromDistance(9f)
        }
        val shadowed =
            DepthPost.contactShadows(
                contactDepth,
                width,
                height,
                camera,
                lightDirectionView = Vec3(1f, 0f, 0.15f),
                maxDistance = 3f,
                steps = 24,
                thickness = 2f,
            )
        assertTrue(shadowed.all { it in 0f..1f })
        assertTrue(shadowed.min() < 1f, "contact shadow must darken some pixel")
    }

    // -- Cascade shadow depth --------------------------------------------

    @Test
    public fun frustumPlanesAndCasterCulling() {
        val planes = FrustumPlane.extractFromViewProjection(Mat4.IDENTITY)
        assertEquals(6, planes.size)
        assertTrue(planes.all { it.sphereInside(Vec3.ZERO, 0.1f) })
        assertFalse(planes.all { it.sphereInside(Vec3(5f, 0f, 0f), 0.1f) })

        val cascades =
            listOf(
                ShadowCascade(0, 0.1f, 10f, Mat4.IDENTITY, 0.01f),
                ShadowCascade(1, 10f, 50f, Mat4.scale(Vec3(0.2f, 0.2f, 0.2f)), 0.05f),
            )
        val casters =
            listOf(
                ShadowCaster(1, Vec3.ZERO, 0.2f),
                ShadowCaster(2, Vec3(3f, 0f, 0f), 0.2f),
                ShadowCaster(3, Vec3(50f, 0f, 0f), 0.2f),
            )
        val plan = CascadeCasterCulling.plan(casters, cascades)
        assertTrue(1 in plan.castersPerCascade[0])
        assertFalse(2 in plan.castersPerCascade[0])
        assertTrue(2 in plan.castersPerCascade[1])
        assertTrue(plan.cullingSavings() > 0f)
    }

    @Test
    public fun cascadeUpdatePolicyCachesFarCascades() {
        val policy = CascadeUpdatePolicy(cascadeCount = 4)
        val light = Vec3(0.3f, -1f, 0.2f)
        // First frame: everything renders.
        for (index in 0 until 4) {
            assertEquals(
                CascadeUpdateReason.FIRST_FRAME,
                policy.decide(index, Vec3.ZERO, light, texelWorldSize = 0.05f, hasDynamicCaster = false),
            )
        }
        // Static scene: near cascade refreshes, far cascade caches.
        assertEquals(
            CascadeUpdateReason.STAGGERED_REFRESH,
            policy.decide(0, Vec3.ZERO, light, 0.05f, hasDynamicCaster = false),
        )
        assertEquals(
            CascadeUpdateReason.CACHED,
            policy.decide(3, Vec3.ZERO, light, 0.05f, hasDynamicCaster = false),
        )
        // Light rotation invalidates immediately.
        assertEquals(
            CascadeUpdateReason.LIGHT_ROTATED,
            policy.decide(3, Vec3.ZERO, Vec3(-0.5f, -1f, 0f), 0.05f, hasDynamicCaster = false),
        )
        assertTrue(policy.cacheHitRate() > 0f)
    }

    @Test
    public fun cascadeBlendingWeightsSumToOne() {
        val splits = floatArrayOf(10f, 30f, 80f, 200f)
        for (depth in listOf(1f, 9.5f, 15f, 29f, 100f, 500f)) {
            val weights = CascadeBlending.weights(depth, splits)
            assertNear(1f, weights.sum(), 1e-5f, "weights at $depth")
        }
        val (index, blend) = CascadeBlending.blendForDepth(9.7f, splits, blendFraction = 0.1f)
        assertEquals(0, index)
        assertTrue(blend in 0f..1f)
        assertEquals(3, CascadeBlending.blendForDepth(500f, splits).first)
    }

    @Test
    public fun pcssAndEvsmVisibility() {
        val size = 32
        val empty = FloatArray(size * size) { 1f }
        assertNear(1f, ShadowSampling.samplePcss(empty, size, Vec2(0.5f, 0.5f), 0.6f, 0.001f))
        val occluded = FloatArray(size * size) { 0.4f }
        assertNear(0f, ShadowSampling.samplePcss(occluded, size, Vec2(0.5f, 0.5f), 0.6f, 0.001f))

        val moments = ShadowSampling.evsmMoments(0.4f)
        // Receiver in front of occluder: lit. Behind: shadowed.
        assertTrue(ShadowSampling.evsmVisibility(moments, 0.3f) > 0.9f)
        assertTrue(ShadowSampling.evsmVisibility(moments, 0.7f) < 0.2f)
        assertTrue(ShadowSampling.receiverPlaneBias(Vec2(0.1f, 0f), 1f / 2048f) > 0.0005f)
    }

    @Test
    public fun cascadeRasterizerShadowsReceiverBehindOccluder() {
        val csm = CascadedShadowMaps(cascadeCount = 1, shadowMapSize = 64)
        val cascade = ShadowCascade(0, 0.1f, 10f, Mat4.IDENTITY, 0.01f)
        val rasterizer = CascadeDepthRasterizer(64)
        val occluder =
            arrayOf(Vec3(-0.5f, -0.5f, 0f), Vec3(0.5f, -0.5f, 0f), Vec3(0f, 0.5f, 0f))
        val written = rasterizer.rasterize(cascade, listOf(occluder))
        assertTrue(written > 100)
        val lightDirection = Vec3(0f, 0f, 1f)
        val behind = rasterizer.visibilityOf(cascade, Vec3(0f, 0f, 0.5f), Vec3(0f, 0f, -1f), lightDirection, csm)
        val inFront = rasterizer.visibilityOf(cascade, Vec3(0f, 0f, -0.5f), Vec3(0f, 0f, -1f), lightDirection, csm)
        assertNear(0f, behind, 0.01f)
        assertNear(1f, inFront, 0.01f)
        // Atlas budget: nearer cascade gets at least as much resolution.
        val resolutions =
            CascadeAtlasBudget.allocate(
                splits = floatArrayOf(10f, 40f, 160f),
                coverage = floatArrayOf(0.5f, 0.3f, 0.2f),
                texelBudget = 8_000_000,
            )
        assertTrue(resolutions[0] >= resolutions[2])
        assertTrue(CascadeAtlasBudget.totalTexels(resolutions) > 0)
        assertTrue(CascadeGlsl.samplingSnippet(4).contains("sampleCascade"))
    }

    @Test
    public fun cascadeShimmerIsTexelQuantized() {
        val csm = CascadedShadowMaps(cascadeCount = 4, shadowMapSize = 2048)
        val deviation =
            CascadeShimmer.measure(
                csm = csm,
                worldPoint = Vec3(0f, 0f, -10f),
                cameraBase = Vec3.ZERO,
                cameraForward = Vec3(0f, 0f, -1f),
                cameraRight = Vec3.UNIT_X,
                cameraUp = Vec3.UNIT_Y,
                tanHalfFovY = 0.6f,
                aspect = 1.6f,
                lightDirection = Vec3(0.4f, -1f, 0.2f),
            )
        assertTrue(deviation < 0.51f, "shimmer deviation $deviation texels")
    }

    // -- Rotlang shaders ---------------------------------------------------

    @Test
    public fun rotlangLibraryCompilesToGlslAndSpirv() {
        val results = RotlangShaderLibrary.compileAll()
        assertEquals(4, results.size)
        for ((name, result) in results) {
            assertTrue(result.success, "$name failed: ${result.diagnostics}")
            assertNotNull(result.glsl)
            assertTrue(result.glsl!!.contains("#version 450"), "$name GLSL header")
            assertNotNull(result.spirv)
            assertTrue(result.spirv!!.size > 20, "$name SPIR-V size")
            assertTrue(SpirvValidator.validate(result.spirv!!).isEmpty(), "$name SPIR-V valid")
        }
        val vertex = results.getValue("Transform")
        assertTrue(vertex.glsl!!.contains("gl_Position"))
        val pbr = results.getValue("Pbrish")
        assertTrue(pbr.glsl!!.contains("texture(albedoMap"))
    }

    @Test
    public fun rotlangShaderCpuEvaluationMatchesHandComputed() {
        val result = RotlangShaderCompiler.compile(RotlangShaderLibrary.PBR_FRAGMENT)
        assertTrue(result.success, result.describe())
        val outputs =
            ShaderEvaluator.runProgram(
                result.program!!,
                env =
                    mapOf(
                        "uv" to floatArrayOf(0.5f, 0.5f),
                        "normal" to floatArrayOf(0f, 1f, 0f),
                        "tint" to floatArrayOf(1f, 0.5f, 0.25f),
                        "lightDirection" to floatArrayOf(0f, 1f, 0f),
                    ),
                textureSample = { _, _, _ -> floatArrayOf(0.8f, 0.4f, 0.2f, 1f) },
            )
        val color = outputs.getValue("color")
        // diffuse = 1, ambient = (0.08, 0.09, 0.11)
        assertNear(0.8f * 1f * 1.08f, color[0], 1e-5f)
        assertNear(0.4f * 0.5f * 1.09f, color[1], 1e-5f)
        assertNear(0.2f * 0.25f * 1.11f, color[2], 1e-5f)
        assertNear(1f, color[3], 1e-6f)
    }

    @Test
    public fun rotlangVelocityShaderMatchesCpuVelocityMath() {
        val result = RotlangShaderCompiler.compile(RotlangShaderLibrary.VELOCITY_FRAGMENT)
        assertTrue(result.success, result.describe())
        val outputs =
            ShaderEvaluator.runProgram(
                result.program!!,
                env =
                    mapOf(
                        "currentClip" to floatArrayOf(0.2f, 0f, 0f, 1f),
                        "previousClip" to floatArrayOf(0f, 0f, 0f, 1f),
                        "params" to floatArrayOf(0.25f, 1f),
                    ),
            )
        val velocity = outputs.getValue("velocity")
        assertNear(0.1f, velocity[0], 1e-6f)
        assertNear(0f, velocity[1], 1e-6f)
        assertNear(0.5f, velocity[2], 1e-6f)
        assertNear(0.25f, velocity[3], 1e-6f)
    }

    @Test
    public fun rotlangDiagnosticsAreTypedAndPositioned() {
        val unknownName =
            RotlangShaderCompiler.compile(
                """
                shader fragment Bad {
                    output color: Vec4 @location(0)
                    fn main() { color = vec4(missing, 1.0) }
                }
                """.trimIndent(),
            )
        assertFalse(unknownName.success)
        assertTrue(unknownName.diagnostics.any { it.message.contains("missing") && it.line >= 2 })

        val typeMismatch =
            RotlangShaderCompiler.compile(
                """
                shader fragment Bad {
                    output color: Vec4 @location(0)
                    fn main() { color = vec3(1.0, 0.0, 0.0) }
                }
                """.trimIndent(),
            )
        assertFalse(typeMismatch.success)
        assertTrue(typeMismatch.diagnostics.any { it.message.contains("VEC3") })

        val unknownFunction =
            RotlangShaderCompiler.compile(
                """
                shader fragment Bad {
                    output color: Vec4 @location(0)
                    fn main() { color = vec4(wobble(1.0)) }
                }
                """.trimIndent(),
            )
        assertFalse(unknownFunction.success)
        assertTrue(unknownFunction.diagnostics.any { it.message.contains("wobble") })

        // Loops, branches and compound assignment compile.
        val loopShader =
            RotlangShaderCompiler.compile(
                """
                shader fragment Loop {
                    input uv: Vec2 @location(0)
                    output color: Vec4 @location(0)
                    fn main() {
                        var acc = 0.0
                        for i in 0 until 4 {
                            acc += uv.x * 0.25
                        }
                        if (acc > 0.5) {
                            color = vec4(acc, acc, acc, 1.0)
                        } else {
                            color = vec4(0.0, 0.0, 0.0, 1.0)
                        }
                    }
                }
                """.trimIndent(),
            )
        assertTrue(loopShader.success, loopShader.describe())
        assertNull(loopShader.diagnostics.firstOrNull())
    }
}
