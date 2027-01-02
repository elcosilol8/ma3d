package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec3
import dev.ma3d.renderpbr.CascadeUpdateReason
import dev.ma3d.renderpbr.DepthCamera
import dev.ma3d.renderpbr.DepthClusterGrid
import dev.ma3d.renderpbr.DepthClusterLight
import dev.ma3d.renderpbr.HistoryInvalidReason
import dev.ma3d.renderpbr.ObjectMotionState
import dev.ma3d.renderpbr.ShadowCascade
import dev.ma3d.renderpbr.ShadowCaster
import dev.ma3d.renderpbr.VelocityObjectKind
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave 8 GPU-side tests: object-velocity pass plans + kernels,
 * particle forces/depth collision/sorting/trails, clustered depth
 * tightening and CSM frame plans.
 *
 * Kernels are assembled and structure-validated at Vulkan 1.0 and 1.3;
 * dispatch/readback on lavapipe is CI's job and real-GPU performance
 * is unverified — these tests pin the contract, not the timing.
 */
public class Wave8GpuTest {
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

    private fun motionState(
        id: Int,
        kind: VelocityObjectKind = VelocityObjectKind.RIGID,
        valid: Boolean = true,
    ): ObjectMotionState =
        ObjectMotionState(
            objectId = id,
            kind = kind,
            previousModel = Mat4.translation(Vec3(id.toFloat(), 0f, 0f)),
            currentModel = Mat4.translation(Vec3(id + 0.5f, 0f, 0f)),
            reactive = 0f,
            invalidReason = if (valid) HistoryInvalidReason.NONE else HistoryInvalidReason.TELEPORTED,
            translationDelta = 0.5f,
            rotationDelta = 0f,
        )

    // -- Object velocity GPU ---------------------------------------------

    @Test
    public fun velocityFallbackLadderIsHonest() {
        assertEquals(VelocityMode.OBJECT_VELOCITY, VelocityFallback.choose(VelocityCapabilities()).mode)
        assertEquals(
            VelocityMode.OBJECT_VELOCITY_NO_ID,
            VelocityFallback.choose(VelocityCapabilities(objectIdAttachment = false)).mode,
        )
        assertEquals(
            VelocityMode.CAMERA_ONLY,
            VelocityFallback.choose(VelocityCapabilities(velocityTargetRg16f = false)).mode,
        )
        assertEquals(
            VelocityMode.NO_TAA,
            VelocityFallback.choose(VelocityCapabilities(computeShaders = false)).mode,
        )
        assertTrue(VelocityFallback.choose(VelocityCapabilities()).reason.isNotBlank())
    }

    @Test
    public fun velocityUniformPackingRoundTripsColumnMajor() {
        val state = motionState(4)
        val block = VelocityUniformPacking.packObjectBlock(state, timeSeconds = 1.5f)
        assertEquals(VelocityUniformPacking.OBJECT_BLOCK_BYTES, block.size)
        val current = VelocityUniformPacking.unpackMatrixColumnMajor(block, 0)
        val previous = VelocityUniformPacking.unpackMatrixColumnMajor(block, 64)
        assertNear(4.5f, current[0, 3])
        assertNear(4f, previous[0, 3])
        // Non-symmetric matrix: transpose errors must show up here.
        val skewed = Mat4.of(FloatArray(16) { it.toFloat() })
        val buffer =
            java.nio.ByteBuffer
                .allocate(64)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        VelocityUniformPacking.packMatrixColumnMajor(buffer, skewed)
        val roundTripped = VelocityUniformPacking.unpackMatrixColumnMajor(buffer.array(), 0)
        for (row in 0..3) {
            for (col in 0..3) {
                assertNear(skewed[row, col], roundTripped[row, col], 1e-6f)
            }
        }
        val bones = VelocityUniformPacking.packBoneBlock(listOf(Mat4.IDENTITY), emptyList())
        assertEquals(VelocityUniformPacking.BONE_BLOCK_BYTES, bones.size)
    }

    @Test
    public fun velocityPassPlanSortsByVariantAndPacksUniforms() {
        val states =
            listOf(
                motionState(9, VelocityObjectKind.TRANSPARENT),
                motionState(2, VelocityObjectKind.SKINNED),
                motionState(1, VelocityObjectKind.STATIC),
                motionState(3, VelocityObjectKind.RIGID, valid = false),
            )
        val plan =
            VelocityPassPlanner.plan(states, Mat4.IDENTITY, Mat4.IDENTITY)
        assertEquals(listOf(1, 3, 2, 9), plan.draws.map { it.objectId })
        assertEquals(4 * VelocityUniformPacking.OBJECT_BLOCK_BYTES, plan.objectUniforms.size)
        assertEquals(VelocityUniformPacking.FRAME_BLOCK_BYTES, plan.frameUniforms.size)
        // Teleported object is fully reactive in its draw item.
        assertNear(1f, plan.draws.first { it.objectId == 3 }.reactive)
        assertTrue(plan.describe().contains("velocityPass"))
        assertTrue(
            VelocityPassPlanner.targetBytes(1920, 1080, VelocityMode.OBJECT_VELOCITY) >
                VelocityPassPlanner.targetBytes(1920, 1080, VelocityMode.CAMERA_ONLY),
        )
        val (write, read) = VelocityDispatch.historyIndices(7)
        assertEquals(1, write)
        assertEquals(0, read)
    }

    @Test
    public fun velocityKernelsAssembleToValidSpirv() {
        for (api in listOf(VulkanVersion(1, 0, 0), VulkanVersion(1, 3, 0))) {
            assertValidSpirv("velocityDilation", VelocityDilationShader.dilate(api))
            assertValidSpirv("objectTaaResolve", ObjectTaaResolveShader.resolve(api))
            assertValidSpirv("tileDepthBounds", TileDepthBoundsShader.reduce(api))
            assertValidSpirv("particleSort", ParticleSortShader.compareExchange(api))
            assertValidSpirv("particleForce", ParticleForceShader.integrate(api))
        }
        assertEquals(16, VelocityDilationShader.packPushConstants(1920, 1080).size)
        assertEquals(16, ObjectTaaResolveShader.packPushConstants(1920, 1080, 0.9f, false).size)
        assertEquals(4, VelocityDilationShader.bindings().size)
        assertEquals(6, ObjectTaaResolveShader.bindings().size)
    }

    // -- Particles: forces, collision, sorting, trails -------------------

    @Test
    public fun forceFieldsMoveParticlesDeterministically() {
        fun particleAt(position: Vec3): Particle =
            Particle(position = position, life = 10f, velocity = Vec3.ZERO, size = 0.1f, totalLife = 10f)

        // Vortex: particle on +X of centre gains tangential (+Z or -Z) velocity.
        val vortexParticles = arrayOf(particleAt(Vec3(2f, 0f, 0f)))
        ParticleForceIntegrator.step(
            vortexParticles,
            listOf(ParticleForceField.Vortex(center = Vec3.ZERO, strength = 6f)),
            dt = 0.1f,
            timeSeconds = 0f,
        )
        assertTrue(abs(vortexParticles[0].velocity.z) > 0.01f, "vortex must swirl: ${vortexParticles[0].velocity}")

        // Attractor pulls toward centre; repulsor pushes away.
        val attracted = arrayOf(particleAt(Vec3(3f, 0f, 0f)))
        ParticleForceIntegrator.step(
            attracted,
            listOf(ParticleForceField.Attractor(center = Vec3.ZERO, strength = 20f)),
            dt = 0.1f,
            timeSeconds = 0f,
        )
        assertTrue(attracted[0].velocity.x < 0f)
        val repelled = arrayOf(particleAt(Vec3(3f, 0f, 0f)))
        ParticleForceIntegrator.step(
            repelled,
            listOf(ParticleForceField.Attractor(center = Vec3.ZERO, strength = -20f)),
            dt = 0.1f,
            timeSeconds = 0f,
        )
        assertTrue(repelled[0].velocity.x > 0f)

        // Curl noise is deterministic and non-zero; drag decays velocity.
        val curl = ParticleForceField.CurlNoise()
        val first = curl.acceleration(Vec3(1f, 2f, 3f), Vec3.ZERO, 0.5f)
        val second = curl.acceleration(Vec3(1f, 2f, 3f), Vec3.ZERO, 0.5f)
        assertEquals(first, second)
        assertTrue(first.length() > 0.01f)
        val dragged = arrayOf(Particle(position = Vec3.ZERO, life = 10f, velocity = Vec3(10f, 0f, 0f), totalLife = 10f))
        ParticleForceIntegrator.step(
            dragged,
            listOf(ParticleForceField.Drag(coefficient = 1f)),
            dt = 0.5f,
            timeSeconds = 0f,
            substeps = 10,
        )
        assertTrue(dragged[0].velocity.x < 10f && dragged[0].velocity.x > 0f)
        assertTrue(ParticleForceShader.curlNoiseGlsl().contains("curlNoise"))
    }

    @Test
    public fun depthCollisionBouncesAndKills() {
        val camera = DepthCamera(near = 0.1f, far = 100f, fovYRadians = 1f, aspect = 1f)
        val width = 16
        val height = 16
        val depth = FloatArray(width * height) { camera.depth01FromDistance(10f) }
        val normals = Array(width * height) { Vec3(0f, 0f, 1f) }

        // Particle just behind the wall surface, moving into it (+away
        // from camera is -Z in view space).
        val particle = Particle(position = Vec3.ZERO, life = 5f, velocity = Vec3.ZERO, totalLife = 5f)
        val particles = arrayOf(particle)
        val viewPositions = arrayOf(Vec3(0f, 0f, -10.05f))
        val viewVelocities = arrayOf(Vec3(0f, 0f, -4f))
        val result =
            ParticleDepthCollision.collide(
                particles,
                viewPositions,
                viewVelocities,
                depth,
                normals,
                width,
                height,
                camera,
                DepthCollisionSettings(mode = DepthCollisionMode.BOUNCE, restitution = 0.5f, radius = 0.05f),
            )
        assertEquals(1, result.collided)
        assertEquals(1, result.impactPoints.size)
        // Reflected toward camera at half speed.
        assertNear(2f, viewVelocities[0].z, 0.01f)
        // Pushed out of the surface.
        assertTrue(-viewPositions[0].z <= 10.05f)

        val killParticle = Particle(position = Vec3.ZERO, life = 5f, totalLife = 5f)
        val killResult =
            ParticleDepthCollision.collide(
                arrayOf(killParticle),
                arrayOf(Vec3(0f, 0f, -10.05f)),
                arrayOf(Vec3(0f, 0f, -4f)),
                depth,
                normals,
                width,
                height,
                camera,
                DepthCollisionSettings(mode = DepthCollisionMode.KILL, radius = 0.05f),
            )
        assertEquals(1, killResult.killed)
        assertTrue(!killParticle.alive)
    }

    @Test
    public fun bitonicAndRadixSortsAgreeFarFirst() {
        val random = DeterministicRandom(42)
        for (count in listOf(1, 2, 3, 17, 100, 257)) {
            val keys = FloatArray(count) { random.nextFloat() * 100f }
            val bitonic = ParticleSort.bitonicSortDescending(keys)
            val radix = ParticleSort.radixSortDescending(keys)
            assertEquals(count, bitonic.size)
            // Both far-first: keys non-increasing along the order.
            for (order in listOf(bitonic, radix)) {
                for (i in 1 until count) {
                    assertTrue(keys[order[i - 1]] >= keys[order[i]], "sort order broken at $i for count $count")
                }
                assertEquals((0 until count).toSet(), order.toSet())
            }
            assertEquals(keys.max(), keys[bitonic[0]])
        }
        assertEquals(256, ParticleSort.paddedSize(200))
        assertEquals(36, ParticleSort.bitonicStages(256).size)
        // Indirect draw args round-trip.
        val args = ParticleIndirectDraw.pack(aliveCount = 1234)
        assertEquals(ParticleIndirectDraw.BYTES, args.size)
        assertEquals(1234, ParticleIndirectDraw.unpackInstanceCount(args))
    }

    @Test
    public fun trailsBuildRibbonsAndSubEmittersCap() {
        val history = ParticleTrailHistory(capacity = 4, historyLength = 8)
        for (step in 0 until 6) {
            history.record(0, Vec3(step.toFloat(), 0f, 0f))
        }
        val points = history.history(0)
        assertEquals(6, points.size)
        assertNear(5f, points[0].x) // newest first
        val ribbon = ParticleTrails.buildRibbon(points, cameraPosition = Vec3(2f, 5f, 10f), width = 0.2f)
        assertEquals(6, ribbon.pointCount)
        assertEquals(6 * 2 * 6, ribbon.vertices.size)
        assertEquals(5 * 6, ribbon.indices.size)
        // Alpha fades toward the tail (vertex layout: xyz, uv, alpha).
        assertTrue(ribbon.vertices[5] > ribbon.vertices[(5 * 2) * 6 + 5])

        val queue = SubEmitterQueue(maxRequestsPerFrame = 10, spawnsPerEvent = 4)
        queue.onEvents(listOf(Vec3.ZERO, Vec3.ONE, Vec3(2f, 0f, 0f)))
        assertEquals(10, queue.pendingCount)
        assertTrue(queue.droppedEvents > 0)
        assertEquals(10, queue.drain().size)
        assertEquals(0, queue.pendingCount)
    }

    // -- Clustered depth + CSM plans --------------------------------------

    @Test
    public fun clusteredFramePlanTightensAndPacks() {
        val camera = DepthCamera(near = 0.1f, far = 100f, fovYRadians = 1f, aspect = 1f)
        val width = 64
        val height = 64
        val depth = FloatArray(width * height) { camera.depth01FromDistance(10f) }
        val lights =
            listOf(
                DepthClusterLight(Vec3(0f, 0f, -10f), radius = 5f, intensity = 10f),
                DepthClusterLight(Vec3(0f, 0f, -60f), radius = 5f, intensity = 10f),
            )
        val grid = DepthClusterGrid(tilesX = 4, tilesY = 4, slices = 8)
        val plan = ClusteredFramePlanner.plan(lights, depth, width, height, camera, grid)
        assertEquals(ClusteredMode.CLUSTERED_DEPTH, plan.mode)
        assertTrue(plan.tighteningSavings > 0f, plan.describe())
        assertEquals(2 * ClusteredLightPacking.LIGHT_BYTES, plan.lightBuffer.size)
        val (position, radius) = ClusteredLightPacking.unpackPositionRadius(plan.lightBuffer, 1)
        assertNear(-60f, position.z)
        assertNear(5f, radius)
        assertTrue(plan.totalBufferBytes > 0)
        assertTrue(plan.describe().contains("clusteredFrame"))

        // No depth prepass: declared superset mode, zero savings.
        val superset =
            ClusteredFramePlanner.plan(
                lights,
                depth,
                width,
                height,
                camera,
                grid,
                capabilities = ClusteredCapabilities(depthPrepass = false),
            )
        assertEquals(ClusteredMode.CLUSTERED, superset.mode)
        assertNear(0f, superset.tighteningSavings)
        assertEquals(
            ClusteredMode.FORWARD,
            ClusteredFallback.choose(ClusteredCapabilities(storageBuffers = false)).mode,
        )
        assertTrue(ClusteredDepthGlsl.shadingSnippet(16, 9, 24).contains("tileIsSky"))
        assertEquals(32, TileDepthBoundsShader.packPushConstants(64, 64, 4, 16, camera).size)
    }

    @Test
    public fun csmFramePlanCachesAndPacksUniforms() {
        val cascades =
            (0 until 4).map { index ->
                val scale = 1f / (index + 1)
                ShadowCascade(
                    index = index,
                    splitNear = index * 10f,
                    splitFar = (index + 1) * 10f,
                    viewProjection = Mat4.scale(Vec3(scale, scale, scale)),
                    texelWorldSize = 0.01f * (index + 1),
                )
            }
        val casters =
            listOf(
                ShadowCaster(1, Vec3.ZERO, 0.2f, dynamic = true),
                ShadowCaster(2, Vec3(0.5f, 0f, 0f), 0.2f),
                ShadowCaster(3, Vec3(100f, 0f, 0f), 0.2f),
            )
        val planner = CsmFramePlanner(atlasSize = 4096, cascadeCount = 4)
        val centers = List(4) { Vec3.ZERO }
        val light = Vec3(0.3f, -1f, 0.2f)
        val first = planner.plan(cascades, casters, centers, light)
        assertEquals(4, first.redrawCount)
        assertEquals(CascadeUniformPacking.BLOCK_BYTES, first.uniformBlock.size)
        val splits = CascadeUniformPacking.unpackSplits(first.uniformBlock)
        assertNear(10f, splits[0])
        assertNear(40f, splits[3])
        val vp = CascadeUniformPacking.unpackViewProjection(first.uniformBlock, 1)
        assertNear(0.5f, vp[0, 0])
        // Viewports tile the atlas in a 2x2 grid.
        assertEquals(listOf(0, 0, 2048, 2048), first.decisions[0].viewport.toList())
        assertEquals(listOf(2048, 2048, 2048, 2048), first.decisions[3].viewport.toList())

        // Second frame, static light/camera: far cascade caches, near
        // cascade redraws (dynamic caster inside it).
        val second = planner.plan(cascades, casters, centers, light)
        assertEquals(CascadeUpdateReason.CACHED, second.decisions[3].reason)
        assertTrue(second.decisions[0].redraw)
        assertTrue(second.totalCasterDraws <= first.totalCasterDraws)
        assertTrue(second.describe().contains("csmFrame"))
    }
}
