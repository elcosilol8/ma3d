package dev.ma3d.gpulwjgl

import dev.ma3d.math.Transform
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.render.Mesh
import dev.ma3d.renderpbr.GpuFormat
import dev.ma3d.renderpbr.MaterialChannel
import dev.ma3d.renderpbr.MaterialFeedback
import dev.ma3d.renderpbr.PbrMaterial
import dev.ma3d.renderpbr.TextureDesc
import dev.ma3d.renderpbr.TextureUsage
import dev.ma3d.renderpbr.VirtualMaterialDesc
import dev.ma3d.renderpbr.VirtualTexturePage
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Wave 9 presenter-wiring tests: velocity prepass shaders + math,
 * VT feedback packing/kernel, CSM cache decisions through the scene
 * resources planner, and device end-to-end (offscreen post capture)
 * when a Vulkan device exists (lavapipe in CI; skipped with the
 * exact reason headless).
 */
public class Wave9WiringTest {
    private fun assertNear(
        expected: Float,
        actual: Float,
        tolerance: Float = 1e-4f,
    ) {
        assertTrue(abs(expected - actual) <= tolerance, "expected $expected, got $actual")
    }

    private fun assertValidSpirv(
        name: String,
        words: IntArray,
    ) {
        val errors = VulkanShaders.validate(words)
        assertTrue(errors.isEmpty(), "$name SPIR-V invalid: ${errors.joinToString("; ")}")
        assertTrue(words.size > 20, "$name suspiciously small: ${words.size} words")
    }

    // -- Velocity prepass ------------------------------------------------

    @Test
    public fun velocityPrepassShadersAreStructurallyValid() {
        for (api in listOf(VulkanVersion(1, 0, 0), VulkanVersion(1, 3, 0))) {
            assertValidSpirv("velocityVertex $api", VelocityPrepassShaders.vertex(api))
            assertValidSpirv("velocityFragment $api", VelocityPrepassShaders.fragment(api))
            assertValidSpirv(
                "depthUnpackMerge $api",
                DepthUnpackShader.unpack(api, mergeObjectVelocity = true),
            )
            assertValidSpirv("vtFeedback $api", MaterialVtFeedbackShader.feedback(api))
        }
    }

    @Test
    public fun velocityPushRoundTrips() {
        assertEquals(0, VelocityPrepassPush.unpackObjectIndex(VelocityPrepassPush.pack(0)))
        assertEquals(417, VelocityPrepassPush.unpackObjectIndex(VelocityPrepassPush.pack(417)))
        assertEquals(VelocityPrepassPush.BYTES, VelocityPrepassPush.pack(3).size)
    }

    @Test
    public fun velocityMathMatchesProjection() {
        val camera = PbrCamera(position = Vec3(0f, 1f, 6f), target = Vec3(0f, 0.5f, 0f))
        val viewProjection = VulkanClipCorrection.viewProjection(camera, 16f / 9f)
        // Static point, static camera: zero velocity.
        val still =
            VelocityPrepassMath.velocityUv(
                viewProjection,
                viewProjection,
                Vec3(0.5f, 1f, 0f),
                Vec3(0.5f, 1f, 0f),
            )
        assertNear(0f, still.x)
        assertNear(0f, still.y)
        // Object moved right: positive u velocity.
        val moved =
            VelocityPrepassMath.velocityUv(
                viewProjection,
                viewProjection,
                Vec3(0.6f, 1f, 0f),
                Vec3(0.5f, 1f, 0f),
            )
        assertTrue(moved.x > 0f, "rightward motion must give +u velocity, got $moved")
        assertNear(0f, moved.y, 1e-3f)
        // Object moved up in world: v decreases (y-down UV).
        val up =
            VelocityPrepassMath.velocityUv(
                viewProjection,
                viewProjection,
                Vec3(0.5f, 1.1f, 0f),
                Vec3(0.5f, 1f, 0f),
            )
        assertTrue(up.y < 0f, "upward motion must give -v velocity, got $up")
        // Background sentinel is distinguishable from any object texel.
        assertTrue(!VelocityPrepassMath.isObjectTexel(VelocityPrepassMath.BACKGROUND_REACTIVE))
        assertTrue(VelocityPrepassMath.isObjectTexel(0f))
        assertTrue(VelocityPrepassMath.isObjectTexel(1f))
    }

    @Test
    public fun sceneVelocityTrackerPlansSpawnThenMotion() {
        val tracker = SceneVelocityTracker()
        val camera = PbrCamera()
        val viewProjection = VulkanClipCorrection.viewProjection(camera, 1.5f)

        fun sceneAt(x: Float): PbrScene =
            PbrScene(
                camera = camera,
                instances =
                    listOf(
                        PbrInstance(
                            mesh = Mesh.cube(1f),
                            material = PbrMaterial(albedo = dev.ma3d.render.Color.WHITE),
                            modelMatrix = Transform(position = Vec3(x, 0.5f, 0f)).toMatrix(),
                            label = "mover",
                        ),
                    ),
            )
        val first = tracker.planFrame(sceneAt(0f), viewProjection, viewProjection)
        assertEquals(1, first.draws.size)
        assertEquals(1, first.draws[0].objectId)
        assertTrue(!first.draws[0].historyValid, "spawn frame must invalidate history")
        assertNear(1f, first.draws[0].reactive)
        val second = tracker.planFrame(sceneAt(0.25f), viewProjection, viewProjection)
        assertTrue(second.draws[0].historyValid, "second frame history must be valid")
        val previous = VelocityUniformPacking.unpackMatrixColumnMajor(second.objectUniforms, 64)
        assertNear(0f, previous[0, 3], 1e-5f)
        val current = VelocityUniformPacking.unpackMatrixColumnMajor(second.objectUniforms, 0)
        assertNear(0.25f, current[0, 3], 1e-5f)
        // Teleport invalidates again.
        val teleported = tracker.planFrame(sceneAt(30f), viewProjection, viewProjection)
        assertTrue(!teleported.draws[0].historyValid, "teleport must invalidate history")
        assertEquals(3L, tracker.framesPlanned)
    }

    @Test
    public fun postStackSettingsDescribeVelocity() {
        val settings = PostStackSettings()
        assertTrue(settings.objectVelocityEnabled)
        assertTrue(settings.describe().contains("objectVelocity=true"))
        assertTrue(settings.anyPassEnabled)
    }

    // -- Virtual texturing ------------------------------------------------

    private fun vtMaterial(): VirtualMaterialDesc =
        VirtualMaterialDesc(
            materialId = 3,
            width = 2048,
            height = 1024,
            channels = listOf(MaterialChannel.ALBEDO, MaterialChannel.NORMAL),
            pageSize = 128,
        )

    @Test
    public fun vtFeedbackPackingRoundTrips() {
        val material = vtMaterial()
        val request =
            VtFeedbackRequest(
                materialId = 3,
                uv = Vec2(0.3f, 0.7f),
                desiredMip = 2.4f,
                coveragePixels = 5000,
            )
        val page = VtFeedbackPacking.resolvePage(request, material)
        assertEquals(2, page.mip)
        assertEquals(material.grid.pageAt(0.3f, 0.7f, 2), page)
        val feedback =
            MaterialFeedback(
                materialId = 3,
                mip = page.mip,
                pageX = page.pageX,
                pageY = page.pageY,
                coveragePixels = 5000,
            )
        val (low, high) = VtFeedbackPacking.keyWords(feedback)
        val bytes = ByteArray(12)
        val buffer =
            java.nio.ByteBuffer
                .wrap(bytes)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(0, low)
        buffer.putInt(4, high)
        buffer.putInt(8, 5000)
        val decoded = VtFeedbackPacking.decodeEntries(bytes, 1)
        assertEquals(1, decoded.size)
        assertEquals(3, decoded[0].materialId)
        assertEquals(page.mip, decoded[0].mip)
        assertEquals(page.pageX, decoded[0].pageX)
        assertEquals(page.pageY, decoded[0].pageY)
        assertEquals(5000, decoded[0].coveragePixels)
        // Request packing carries grid dims for the kernel.
        val packed = VtFeedbackPacking.packRequests(listOf(request), mapOf(3 to material))
        assertEquals(VtFeedbackPacking.REQUEST_BYTES, packed.size)
        val wrapped =
            java.nio.ByteBuffer
                .wrap(packed)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertNear(16f, wrapped.getFloat(16))
        assertNear(8f, wrapped.getFloat(20))
    }

    @Test
    public fun vtFootprintRequestScalesWithDistance() {
        val material = vtMaterial()
        val near =
            VtFeedbackPacking.footprintRequest(
                material,
                instanceCenter = Vec3(0f, 0f, 0f),
                instanceRadius = 1f,
                cameraPosition = Vec3(0f, 0f, 4f),
                viewportHeight = 1080,
                fovYRadians = 0.8f,
            )
        val far =
            VtFeedbackPacking.footprintRequest(
                material,
                instanceCenter = Vec3(0f, 0f, 0f),
                instanceRadius = 1f,
                cameraPosition = Vec3(0f, 0f, 60f),
                viewportHeight = 1080,
                fovYRadians = 0.8f,
            )
        assertTrue(far.desiredMip > near.desiredMip, "farther must want coarser mip")
        assertTrue(near.coveragePixels > far.coveragePixels)
        assertTrue(far.desiredMip <= material.mipLevels - 1)
    }

    @Test
    public fun proceduralPageSourceIsDeterministicAndSized() {
        val material = vtMaterial()
        val source = ProceduralVtPageSource()
        val page = VirtualTexturePage(3, 1, 2, 1)
        val first = source.pageBytes(material, page, MaterialChannel.ALBEDO)
        val second = source.pageBytes(material, page, MaterialChannel.ALBEDO)
        assertNotNull(first)
        assertEquals(128 * 128 * 4, first.size)
        assertTrue(first.contentEquals(second!!))
        val otherChannel = source.pageBytes(material, page, MaterialChannel.NORMAL)
        assertTrue(!first.contentEquals(otherChannel!!))
    }

    @Test
    public fun imagePageSourceOnlyServesAlbedo() {
        val material = vtMaterial()
        val image = RgbaImage.checkerboard(size = 256, cells = 8)
        val source = ImageVtPageSource(image)
        val page = VirtualTexturePage(3, 0, 0, 0)
        assertNotNull(source.pageBytes(material, page, MaterialChannel.ALBEDO))
        assertEquals(null, source.pageBytes(material, page, MaterialChannel.NORMAL))
    }

    @Test
    public fun vtSettingsAtlasGrid() {
        val settings = VtSystemSettings(atlasSlots = 256)
        assertEquals(16, settings.slotsPerRow)
        assertTrue(settings.describe().contains("atlasSlots=256"))
        val demo = VtPresenterConfig.demo()
        assertEquals(1, demo.materials.size)
        assertEquals(0, demo.materials[0].materialId)
    }

    // -- CSM cache planning (CPU side of the device wiring) ---------------

    @Test
    public fun csmPlannerCachesStaticSceneAndRedrawsDynamic() {
        val planner =
            CsmFramePlanner(
                atlasSize = VulkanShaderLayout.SHADOW_ATLAS_SIZE,
                cascadeCount = VulkanShaderLayout.SHADOW_CASCADES,
            )
        val cascadePlanner =
            ShadowCascadePlanner(
                cascadeCount = VulkanShaderLayout.SHADOW_CASCADES,
                atlasSize = VulkanShaderLayout.SHADOW_ATLAS_SIZE,
            )
        val camera = PbrCamera(position = Vec3(0f, 2f, 7f), target = Vec3(0f, 0.5f, 0f))
        val forward = (camera.target - camera.position).normalized()
        val right = forward.cross(camera.up).normalized()
        val up = right.cross(forward)
        val casters = listOf(CasterBounds(Vec3(0f, 0.5f, 0f), 2f))
        val fitted =
            cascadePlanner.plan(
                near = camera.near,
                far = camera.far,
                cameraPosition = camera.position,
                cameraForward = forward,
                cameraRight = right,
                cameraUp = up,
                tanHalfFovY = kotlin.math.tan(camera.fovYRadians * 0.5f),
                aspect = 1.5f,
                lightDirection = Vec3(0.5f, 1f, 0.35f),
                casters = casters,
            )
        val splits = cascadePlanner.splits(camera.near, camera.far)
        val centers =
            fitted.mapIndexed { index, _ ->
                val sliceNear = if (index == 0) camera.near else splits[index - 1]
                val sliceFar = splits.getOrElse(index) { camera.far }
                camera.position + forward * ((sliceNear + sliceFar) * 0.5f)
            }

        fun frame(dynamic: Boolean) =
            planner.plan(
                cascades = fitted.map { it.cascade },
                casters =
                    listOf(
                        dev.ma3d.renderpbr.ShadowCaster(
                            casterId = 0,
                            center = Vec3(0f, 0.5f, 0f),
                            radius = 2f,
                            dynamic = dynamic,
                        ),
                    ),
                cascadeCenters = centers,
                lightDirection = Vec3(-0.5f, -1f, -0.35f),
                sweepDistance = camera.far,
            )
        val first = frame(dynamic = false)
        assertEquals(4, first.redrawCount, "first frame redraws every cascade")
        val second = frame(dynamic = false)
        assertTrue(
            second.redrawCount < 4,
            "static second frame must cache some cascades, redraw=${second.redrawCount}",
        )
        val dynamicFrame = frame(dynamic = true)
        assertTrue(
            dynamicFrame.decisions[0].redraw,
            "dynamic caster must redraw the near cascade",
        )
    }

    @Test
    public fun velocityCaptureAnalysisDecodesReadback() {
        val width = 4
        val height = 2
        val velocity = ByteArray(width * height * 8)
        val ids = ByteArray(width * height * 8)
        // Pixel 0: object 1 moving +0.25 u; pixel 1: object 2 reactive.
        VelocityCaptureAnalysis
            .encodeTexel(0.25f, 0f, 0.5f, 0f)
            .copyInto(velocity, 0)
        VelocityCaptureAnalysis.encodeTexel(1f, 0f, 0f, 1f).copyInto(ids, 0)
        VelocityCaptureAnalysis
            .encodeTexel(0f, -0.5f, 0.25f, 1f)
            .copyInto(velocity, 8)
        VelocityCaptureAnalysis.encodeTexel(2f, 0f, 0f, 1f).copyInto(ids, 8)
        val stats = VelocityCaptureAnalysis.analyze(velocity, ids, width, height)
        assertEquals(2, stats.objectPixels)
        assertEquals(6, stats.backgroundPixels)
        assertEquals(2, stats.distinctObjectIds)
        assertEquals(1, stats.reactivePixels)
        assertNear(1f, stats.maxObjectSpeedPixels, 0.01f)
        assertTrue(stats.describe().contains("velocityCapture 4x2"))
    }

    @Test
    public fun streamerResidentGroupsSnapshot() {
        val material = vtMaterial()
        val streamer =
            dev.ma3d.renderpbr.MaterialStreamer(
                atlasSlots = 64,
                settings =
                    dev.ma3d.renderpbr.MaterialStreamingSettings(
                        uploadLatencyFrames = 0,
                    ),
            )
        streamer.registerMaterial(material)
        val pinned = streamer.pinCoarsestMips()
        assertTrue(pinned.isNotEmpty())
        assertEquals(pinned.size, streamer.sampleableGroups().size)
        val plan =
            streamer.planFrame(
                listOf(
                    MaterialFeedback(
                        materialId = 3,
                        mip = 1,
                        pageX = 2,
                        pageY = 1,
                        coveragePixels = 20000,
                    ),
                ),
            )
        assertTrue(plan.uploads.isNotEmpty(), "feedback must schedule uploads: ${plan.describe()}")
        assertTrue(streamer.residentGroups().size > pinned.size)
        assertTrue(plan.withinBandwidth)
    }

    @Test
    public fun offscreenPostConfigDefaults() {
        val config = OffscreenPostConfig()
        assertEquals(4, config.frames)
        assertTrue(config.postSettings.objectVelocityEnabled)
        assertEquals(null, config.sceneForFrame)
    }

    @Test
    public fun demoSceneCarriesWiringHints() {
        val scene = PbrScene.demo()
        assertTrue(scene.instances.any { it.virtualMaterialId == 0 })
        assertTrue(scene.instances.any { it.dynamicCaster })
        assertTrue(
            scene.instances.any {
                it.velocityKind == dev.ma3d.renderpbr.VelocityObjectKind.STATIC
            },
        )
    }

    @Test
    public fun softwareVelocityPostResolvesMovingScene() {
        val width = 64
        val height = 48
        val post = SoftwareVelocityPost(width, height)

        fun sceneAt(x: Float): PbrScene =
            PbrScene(
                camera = PbrCamera(position = Vec3(0f, 1f, 6f), target = Vec3(0f, 0.5f, 0f)),
                instances =
                    listOf(
                        PbrInstance(
                            mesh = Mesh.cube(1.5f),
                            material =
                                PbrMaterial(albedo = dev.ma3d.render.Color.WHITE),
                            modelMatrix =
                                Transform(position = Vec3(x, 0.75f, 0f)).toMatrix(),
                            label = "mover",
                        ),
                    ),
            )
        val frame = HdrImage(width, height)
        for (index in 0 until width * height) {
            frame.pixels[index * 4] = 0.4f
            frame.pixels[index * 4 + 1] = 0.2f
            frame.pixels[index * 4 + 2] = 0.1f
            frame.pixels[index * 4 + 3] = 1f
        }
        val first = post.process(frame, sceneAt(0f))
        assertEquals(width, first.width)
        val second = post.process(frame, sceneAt(0.2f))
        assertEquals(2L, post.framesProcessed)
        val velocityFrame = post.lastFrame
        assertNotNull(velocityFrame)
        assertTrue(
            velocityFrame.buffer.coveredFraction() > 0.01f,
            "cube must cover pixels: ${velocityFrame.describe()}",
        )
        assertTrue(
            velocityFrame.buffer.meanSpeedPixels() > 0f,
            "moved cube must report velocity: ${velocityFrame.describe()}",
        )
        assertNotNull(post.lastRejectionStats)
        assertTrue(post.describe().contains("softwareVelocityPost"))
        post.notifyCameraCut()
        post.process(frame, sceneAt(0.2f))
        assertEquals(3L, post.framesProcessed)
    }

    @Test
    public fun vtAtlasSamplerReadsResidentPage() {
        val material = vtMaterial()
        val streamer =
            dev.ma3d.renderpbr.MaterialStreamer(
                atlasSlots = 64,
                settings =
                    dev.ma3d.renderpbr.MaterialStreamingSettings(uploadLatencyFrames = 0),
            )
        streamer.registerMaterial(material)
        streamer.pinCoarsestMips()
        val atlasExtent = 8 * 128
        val atlasBytes = ByteArray(atlasExtent * atlasExtent * 4) { 0x7F }
        val result =
            VtAtlasSampler.sample(
                streamer = streamer,
                material = material,
                channel = MaterialChannel.ALBEDO,
                uv = Vec2(0.5f, 0.5f),
                desiredMip = 0,
                atlasBytes = atlasBytes,
                atlasExtentTexels = atlasExtent,
                atlasSlots = 64,
            )
        assertTrue(result.resident, "pinned coarsest mip must resolve: ${result.describe()}")
        assertTrue(result.mipError > 0, "desired mip 0 from coarsest resident is blurry")
        assertNear(0.5f, result.rgba[0], 0.01f)
    }

    @Test
    public fun cascadeAtlasAnalysisCountsOccluders() {
        val layout = ShadowAtlasLayout(cascadeCount = 4, atlasSize = 512)
        val depth = FloatArray(512 * 512) { 1f }
        val rect = layout.rectFor(0)
        for (y in rect.y until rect.y + 10) {
            for (x in rect.x until rect.x + 10) {
                depth[y * 512 + x] = 0.5f
            }
        }
        val stats = CascadeAtlasAnalysis.analyze(depth, layout)
        assertEquals(4, stats.size)
        assertEquals(100, stats[0].occluderTexels)
        assertEquals(0, stats[1].occluderTexels)
        assertNear(0.5f, stats[0].minDepth)
        assertEquals(100, CascadeAtlasAnalysis.changedTexels(FloatArray(512 * 512) { 1f }, depth))
        assertTrue(CascadeAtlasAnalysis.describeAll(depth, layout).contains("cascade0"))
    }

    @Test
    public fun presenterGraphDeclaresWiringPassesWhenEnabled() {
        val plain = VulkanFrameGraphExecutor.presenterGraph(640, 480)
        assertEquals(
            listOf("shadowCascades", "clusterUpload", "opaquePbr", "present"),
            plain.orderedPasses.map { it.name },
        )
        val wired =
            VulkanFrameGraphExecutor.presenterGraph(
                640,
                480,
                vtEnabled = true,
                particlesEnabled = true,
            )
        val names = wired.orderedPasses.map { it.name }
        assertTrue("vtStreaming" in names, "graph passes: $names")
        assertTrue("particleSimulate" in names, "graph passes: $names")
        assertTrue(names.indexOf("vtStreaming") < names.indexOf("opaquePbr"))
        assertTrue(names.indexOf("particleSimulate") < names.indexOf("opaquePbr"))
    }

    @Test
    public fun glVelocityShaderSourcesCarryContract() {
        val vertex =
            GlslShaders.sourceFor(
                BuiltinProgram.VELOCITY_PREPASS,
                dev.ma3d.renderpbr.ShaderStage.VERTEX,
            )
        val fragment =
            GlslShaders.sourceFor(
                BuiltinProgram.VELOCITY_PREPASS,
                dev.ma3d.renderpbr.ShaderStage.FRAGMENT,
            )
        assertTrue(vertex.contains("uPreviousModel"))
        assertTrue(vertex.contains("uPreviousViewProjection"))
        assertTrue(fragment.contains("layout(location = 0) out vec4 outVelocity"))
        assertTrue(fragment.contains("layout(location = 1) out vec4 outObjectId"))
        assertTrue(fragment.contains("historyValid"))
    }

    @Test
    public fun csmPlannerDecisionsAreStableForStaticScene() {
        val planner =
            CsmFramePlanner(
                atlasSize = VulkanShaderLayout.SHADOW_ATLAS_SIZE,
                cascadeCount = VulkanShaderLayout.SHADOW_CASCADES,
            )
        val cascadePlanner =
            ShadowCascadePlanner(
                cascadeCount = VulkanShaderLayout.SHADOW_CASCADES,
                atlasSize = VulkanShaderLayout.SHADOW_ATLAS_SIZE,
            )
        val camera = PbrCamera(position = Vec3(0f, 2f, 7f), target = Vec3(0f, 0.5f, 0f))
        val forward = (camera.target - camera.position).normalized()
        val right = forward.cross(camera.up).normalized()
        val up = right.cross(forward)
        val fitted =
            cascadePlanner.plan(
                near = camera.near,
                far = camera.far,
                cameraPosition = camera.position,
                cameraForward = forward,
                cameraRight = right,
                cameraUp = up,
                tanHalfFovY = kotlin.math.tan(camera.fovYRadians * 0.5f),
                aspect = 1.5f,
                lightDirection = Vec3(0.5f, 1f, 0.35f),
                casters = listOf(CasterBounds(Vec3(0f, 0.5f, 0f), 2f)),
            )
        val splits = cascadePlanner.splits(camera.near, camera.far)
        val centers =
            fitted.mapIndexed { index, _ ->
                val sliceNear = if (index == 0) camera.near else splits[index - 1]
                val sliceFar = splits.getOrElse(index) { camera.far }
                camera.position + forward * ((sliceNear + sliceFar) * 0.5f)
            }

        fun frame() =
            planner.plan(
                cascades = fitted.map { it.cascade },
                casters =
                    listOf(
                        dev.ma3d.renderpbr.ShadowCaster(
                            casterId = 0,
                            center = Vec3(0f, 0.5f, 0f),
                            radius = 2f,
                            dynamic = false,
                        ),
                    ),
                cascadeCenters = centers,
                lightDirection = Vec3(-0.5f, -1f, -0.35f),
                sweepDistance = camera.far,
            )
        val first = frame()
        assertEquals(4, first.redrawCount)
        val second = frame()
        assertTrue(second.decisions.any { !it.redraw }, "static scene must cache: ${second.describe()}")
        for (decision in second.decisions) {
            assertEquals(
                planner.viewportTexels(decision.cascadeIndex).toList(),
                decision.viewport.toList(),
            )
        }
        assertTrue(
            planner.updatePolicy.cacheHitRate() > 0f,
            planner.updatePolicy.describe(),
        )
    }

    @Test
    public fun vtPlanAccountingRespectsBandwidth() {
        val material = vtMaterial()
        val streamer =
            dev.ma3d.renderpbr.MaterialStreamer(
                atlasSlots = 256,
                settings =
                    dev.ma3d.renderpbr.MaterialStreamingSettings(
                        uploadLatencyFrames = 0,
                        bandwidthBytesPerFrame = 512L * 1024L,
                    ),
            )
        streamer.registerMaterial(material)
        streamer.pinCoarsestMips()
        val feedback =
            (0 until 64).map { index ->
                MaterialFeedback(
                    materialId = 3,
                    mip = 0,
                    pageX = index % 16,
                    pageY = index / 16,
                    coveragePixels = 100000,
                )
            }
        val plan = streamer.planFrame(feedback)
        assertTrue(plan.withinBandwidth, plan.describe())
        assertTrue(plan.uploadBytes <= 512L * 1024L, plan.describe())
        assertTrue(plan.uploads.isNotEmpty())
    }

    @Test
    public fun glVelocityPrepassDeviceReadback() {
        val (backend, failure) = GlBackend.createHidden()
        assumeTrue(backend != null, "no GL 3.3 context available: $failure")
        backend!!.use { gl ->
            val renderer = PbrGlRenderer(gl)
            renderer.use {
                val scene = animatedScene(0f)
                val dummyColor =
                    gl.createTexture(
                        TextureDesc(64, 64, GpuFormat.RGBA8_UNORM, setOf(TextureUsage.COLOR_ATTACHMENT), label = "test-color"),
                    )
                val dummyDepth =
                    gl.createTexture(
                        TextureDesc(64, 64, GpuFormat.DEPTH24_STENCIL8, setOf(TextureUsage.DEPTH_ATTACHMENT), label = "test-depth"),
                    )
                val framebuffer =
                    gl.createDefaultFramebuffer(
                        it.sceneRenderPass(),
                        listOf(dummyColor, dummyDepth),
                        64,
                        64,
                    )
                it.render(scene, framebuffer, 64, 64)
                it.render(animatedScene(0.3f), framebuffer, 64, 64)
                assertTrue(
                    it.velocityActive,
                    "GL velocity prepass must be active: ${it.velocityStatsDescribe()}",
                )
                val readback = it.velocityReadback()
                assertNotNull(readback)
                val stats = readback.analyze()
                assertTrue(stats.objectPixels > 0, stats.describe())
                assertTrue(stats.maxObjectSpeedPixels > 0f, stats.describe())
            }
        }
    }

    private fun animatedScene(x: Float): PbrScene =
        PbrScene(
            camera = PbrCamera(position = Vec3(0f, 1f, 6f), target = Vec3(0f, 0.5f, 0f)),
            instances =
                listOf(
                    PbrInstance(
                        mesh = Mesh.cube(1.5f),
                        material = PbrMaterial(albedo = dev.ma3d.render.Color.WHITE),
                        modelMatrix = Transform(position = Vec3(x, 0.75f, 0f)).toMatrix(),
                        label = "mover",
                    ),
                ),
        )

    @Test
    public fun wiringCaptureReportStatesFallbacksHonestly() {
        val active =
            WiringCaptureReport.build(
                deviceName = "llvmpipe",
                dynamicRendering = true,
                postDescribe = "postStack taa=object",
                postFallbackReason = null,
                velocityMode = "OBJECT_VELOCITY",
                velocityStats = "velocity draws=3",
                csmStats = "csm redraw=1 cached=3",
                particleStats = "particles alive=128",
                vtStats = "vt resident=42",
                graphPasses = listOf("vtStreaming", "opaquePbr"),
            )
        assertTrue(WiringCaptureReport.allActive(active))
        assertTrue(active.contains("graph passes=[vtStreaming, opaquePbr]"))
        val degraded =
            WiringCaptureReport.build(
                deviceName = "llvmpipe",
                dynamicRendering = false,
                postDescribe = null,
                postFallbackReason = "post stack unavailable: no storage image",
                velocityMode = "CAMERA_ONLY",
                velocityStats = "velocity fallback: prepass rejected",
                csmStats = "csm redraw=4 cached=0",
                particleStats = "particles inactive",
                vtStats = "vt unavailable: atlas rejected",
                graphPasses = listOf("opaquePbr"),
            )
        assertTrue(!WiringCaptureReport.allActive(degraded))
        assertTrue(degraded.contains("post stack unavailable"))
    }

    @Test
    public fun vtFeedbackAnalysisAggregatesRequests() {
        val empty = VtFeedbackAnalysis.analyze(emptyList())
        assertEquals(0, empty.requests)
        val requests =
            listOf(
                VtFeedbackRequest(0, Vec2(0.25f, 0.25f), 1f, 10000, mipError = 0.5f),
                VtFeedbackRequest(0, Vec2(0.75f, 0.25f), 2f, 20000, mipError = 1.5f),
                VtFeedbackRequest(1, Vec2(0.5f, 0.5f), 0f, 5000),
            )
        val analysis = VtFeedbackAnalysis.analyze(requests)
        assertEquals(3, analysis.requests)
        assertEquals(2, analysis.distinctMaterials)
        assertEquals(35000L, analysis.totalCoveragePixels)
        assertNear(0f, analysis.finestDesiredMip)
        assertNear(2f, analysis.coarsestDesiredMip)
        assertTrue(analysis.describe().contains("vtFeedback"))
        val decoded =
            VtFeedbackAnalysis.analyzeDecoded(
                listOf(
                    MaterialFeedback(0, 1, 2, 3, 10000),
                    MaterialFeedback(0, 1, 2, 3, 10000),
                    MaterialFeedback(0, 0, 4, 1, 20000),
                ),
            )
        assertEquals(2, decoded.distinctPages)
        assertEquals(40000L, decoded.totalCoveragePixels)
    }

    // -- Device end-to-end -------------------------------------------------

    private fun backendOrSkip(testName: String): VulkanBackend {
        val (backend, failure) = VulkanBackend.create()
        if (backend == null) {
            System.err.println("Wave9WiringTest.$testName SKIPPED no usable Vulkan device: $failure")
        }
        assumeTrue(backend != null, "no usable Vulkan device: $failure")
        return backend!!
    }

    @Test
    public fun offscreenPostCaptureRunsFullWiring() {
        val backend = backendOrSkip("offscreenPostCaptureRunsFullWiring")
        backend.use {
            val result =
                VulkanOffscreenPostCapture.captureWithBackend(
                    backend = it,
                    scene = PbrScene.demo(),
                    width = 320,
                    height = 240,
                    config =
                        OffscreenPostConfig(
                            frames = 4,
                            particleConfig = ParticleEmitterConfig(capacity = 1024),
                            vtConfig = VtPresenterConfig.demo(),
                        ),
                )
            System.err.println(result.describe())
            assertEquals(4, result.framesRendered)
            val nonBackground =
                result.image.fractionDifferentFrom(PbrScene.demo().clearColor, epsilon = 0.02f)
            assertTrue(nonBackground > 0.01f, "post capture blank: $nonBackground")
            assertTrue(
                result.reportLines.any { line -> line.contains("csm frames=") },
                "report must carry CSM accounting: ${result.reportLines}",
            )
            assertTrue(
                result.reportLines.any { line -> line.contains("vtSystem") },
                "report must carry VT accounting: ${result.reportLines}",
            )
        }
    }

    @Test
    public fun velocityPrepassDeviceReadback() {
        val backend = backendOrSkip("velocityPrepassDeviceReadback")
        backend.use {
            val (prepass, reason) =
                VulkanVelocityPrepass.createOrNull(it, width = 64, height = 64, slots = 1)
            if (prepass == null) {
                System.err.println("velocity prepass unavailable, declared: $reason")
                assumeTrue(false, "velocity prepass unavailable: $reason")
            }
            prepass!!.use { active ->
                assertTrue(active.describe().contains("velocityPrepass 64x64"))
                val bytes = active.readVelocityBytes()
                assertEquals(64 * 64 * 8, bytes.size)
            }
        }
    }

    @Test
    public fun vtSystemDeviceFeedbackCycle() {
        val backend = backendOrSkip("vtSystemDeviceFeedbackCycle")
        backend.use {
            val (system, reason) =
                VulkanMaterialVtSystem.createOrNull(
                    backend = it,
                    materials = VtPresenterConfig.demo().materials,
                    pageSource = ProceduralVtPageSource(),
                    slots = 1,
                    settings =
                        VtSystemSettings(
                            atlasSlots = 64,
                            streaming =
                                dev.ma3d.renderpbr.MaterialStreamingSettings(
                                    bandwidthBytesPerFrame = 2L * 1024 * 1024,
                                    uploadLatencyFrames = 0,
                                ),
                        ),
                )
            if (system == null) {
                System.err.println("VT system unavailable, declared: $reason")
                assumeTrue(false, "VT system unavailable: $reason")
            }
            system!!.use { active ->
                // Pinned coarsest mip resident from creation.
                assertTrue(active.streamer.residentGroupCount > 0)
                val request =
                    VtFeedbackRequest(
                        materialId = 0,
                        uv = Vec2(0.5f, 0.5f),
                        desiredMip = 1f,
                        coveragePixels = 10000,
                    )
                it.submitAndWait { commandBuffer ->
                    active.recordFrame(commandBuffer, 0, listOf(request))
                }
                it.submitAndWait { commandBuffer ->
                    active.recordFrame(commandBuffer, 0, listOf(request))
                }
                val report = active.lastReport
                assertNotNull(report)
                System.err.println(active.describe() + " " + report.describe())
                assertTrue(
                    report.feedbackEntries >= 1,
                    "feedback kernel must append entries, got ${report.feedbackEntries}",
                )
            }
        }
    }
}
