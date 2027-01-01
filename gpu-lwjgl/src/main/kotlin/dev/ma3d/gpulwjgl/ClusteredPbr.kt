package dev.ma3d.gpulwjgl

import dev.ma3d.math.Vec3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln
import kotlin.math.max

/*
 * Clustered punctual lighting, wired into the Vulkan PBR fragment.
 *
 * Per frame the CPU assigns point/spot lights to froxel clusters
 * (ClusteredLighting.assign, exact AABB/sphere tests) and uploads two
 * SSBOs: the light records and the per-cluster index lists. The
 * fragment shader recomputes its cluster from gl_FragCoord and view
 * depth and shades only that cluster's lights through the same GGX
 * BRDF as the directional path. Assignment on CPU is the honest
 * current state — it is O(lights x overlapped clusters), runs in well
 * under a millisecond for Emberfall-scale scenes, and the buffer
 * layout is exactly what a compute assignment pass would write, so
 * moving assignment to GPU later changes no shader or layout.
 *
 * Light records are packed in world space (unlike
 * ClusteredLighting.packLights, which packs view space for the CPU
 * reference): the fragment already has world position/normal, so no
 * per-light transform is needed on device.
 */

/** Grid shape shared by CPU assignment and the fragment shader. */
public object ClusteredPbrConfig {
    public fun gridConfig(camera: PbrCamera): ClusterGridConfig =
        ClusterGridConfig(
            tilesX = VulkanShaderLayout.CLUSTER_TILES_X,
            tilesY = VulkanShaderLayout.CLUSTER_TILES_Y,
            depthSlices = VulkanShaderLayout.CLUSTER_DEPTH_SLICES,
            near = camera.near,
            far = camera.far,
            maxLightsPerCluster = VulkanShaderLayout.CLUSTER_MAX_PER_CLUSTER,
        )

    /** Bytes of the light SSBO at maximum capacity (always allocated). */
    public val lightBufferBytes: Long
        get() = VulkanShaderLayout.MAX_PUNCTUAL_LIGHTS.toLong() * ClusteredLighting.LIGHT_STRIDE_BYTES

    /** Bytes of the cluster index SSBO (fixed by the grid shape). */
    public val indexBufferBytes: Long
        get() =
            VulkanShaderLayout.CLUSTER_COUNT.toLong() *
                (VulkanShaderLayout.CLUSTER_MAX_PER_CLUSTER + 1) * 4L
}

/** One frame of clustered-light data, ready to upload. */
public class ClusteredFrameData(
    public val assignment: ClusterAssignment,
    /** World-space light records, padded to MAX_PUNCTUAL_LIGHTS. */
    public val lightBytes: ByteArray,
    /** Per-cluster count + indices, fixed grid size. */
    public val indexBytes: ByteArray,
    public val punctualCount: Int,
) {
    public fun describe(): String =
        "clustered punctual=$punctualCount ${assignment.describe()} " +
            "lightBytes=${lightBytes.size} indexBytes=${indexBytes.size}"
}

public object ClusteredPbr {
    /**
     * Assigns [scene]'s punctual lights for a viewport of [aspect] and
     * packs both SSBO payloads. Deterministic: same scene/camera/aspect
     * gives byte-identical buffers.
     */
    public fun prepareFrame(
        scene: PbrScene,
        aspect: Float,
    ): ClusteredFrameData {
        require(aspect > 0f) { "aspect must be positive" }
        val camera = scene.camera
        val config = ClusteredPbrConfig.gridConfig(camera)
        val grid = ClusterGrid(config, camera.fovYRadians, aspect)
        val lights = scene.clusterLights()
        val assignment = ClusteredLighting.assign(grid, lights, camera.viewMatrix())
        return ClusteredFrameData(
            assignment = assignment,
            lightBytes = packLightsWorld(lights),
            indexBytes = ClusteredLighting.packClusterIndices(assignment),
            punctualCount = lights.size,
        )
    }

    /**
     * std430 light records in world space, padded with zeroed records
     * to [VulkanShaderLayout.MAX_PUNCTUAL_LIGHTS] so shader loads for
     * inactive slots are always in bounds:
     * vec4 positionRadius, vec4 colorIntensity, vec4 spotDirCosOuter,
     * vec4 spotCosInnerPad — 64 bytes, matching the fragment layout.
     */
    public fun packLightsWorld(lights: List<ClusterLight>): ByteArray {
        require(lights.size <= VulkanShaderLayout.MAX_PUNCTUAL_LIGHTS) {
            "at most ${VulkanShaderLayout.MAX_PUNCTUAL_LIGHTS} punctual lights, got ${lights.size}"
        }
        val buffer =
            ByteBuffer
                .allocate(ClusteredPbrConfig.lightBufferBytes.toInt())
                .order(ByteOrder.LITTLE_ENDIAN)
        for (light in lights) {
            buffer.putFloat(light.position.x)
            buffer.putFloat(light.position.y)
            buffer.putFloat(light.position.z)
            buffer.putFloat(light.radius)
            buffer.putFloat(light.color.r)
            buffer.putFloat(light.color.g)
            buffer.putFloat(light.color.b)
            buffer.putFloat(light.intensity)
            val spot = if (light.isSpot) light.spotDirection.normalized() else Vec3.ZERO
            buffer.putFloat(spot.x)
            buffer.putFloat(spot.y)
            buffer.putFloat(spot.z)
            buffer.putFloat(light.cosOuterCone)
            buffer.putFloat(light.cosInnerCone)
            buffer.putFloat(0f)
            buffer.putFloat(0f)
            buffer.putFloat(0f)
        }
        return buffer.array()
    }

    /** Inverse of [packLightsWorld] for the first [count] records. */
    public fun unpackLightsWorld(
        bytes: ByteArray,
        count: Int,
    ): List<ClusterLight> {
        require(bytes.size.toLong() == ClusteredPbrConfig.lightBufferBytes) {
            "light buffer ${bytes.size} bytes, expected ${ClusteredPbrConfig.lightBufferBytes}"
        }
        require(count in 0..VulkanShaderLayout.MAX_PUNCTUAL_LIGHTS) { "count $count out of range" }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return List(count) {
            val position = Vec3(buffer.float, buffer.float, buffer.float)
            val radius = buffer.float
            val color =
                dev.ma3d.render.Color(buffer.float, buffer.float, buffer.float)
            val intensity = buffer.float
            val spot = Vec3(buffer.float, buffer.float, buffer.float)
            val cosOuter = buffer.float
            val cosInner = buffer.float
            repeat(3) { buffer.float }
            ClusterLight(
                position = position,
                color = color,
                intensity = intensity,
                radius = max(radius, 0.01f),
                spotDirection = spot,
                cosInnerCone = cosInner,
                cosOuterCone = cosOuter,
            )
        }
    }

    /**
     * Uniform values the fragment needs, in block order: clusterGrid
     * (tilesX, tilesY, slices, maxPerCluster), clusterDepth (near, far,
     * ln(far/near), punctualCount), viewport (w, h, 1/w, 1/h). A zero
     * viewport (callers that only know aspect) falls back to a square
     * 1024x1024 tile mapping, which is still correct per-tile because
     * tiles are defined in normalized screen space.
     */
    public fun uniformVec4s(
        scene: PbrScene,
        viewportWidth: Int,
        viewportHeight: Int,
    ): List<FloatArray> {
        val width = if (viewportWidth > 0) viewportWidth else 1024
        val height = if (viewportHeight > 0) viewportHeight else 1024
        val camera = scene.camera
        return listOf(
            floatArrayOf(
                VulkanShaderLayout.CLUSTER_TILES_X.toFloat(),
                VulkanShaderLayout.CLUSTER_TILES_Y.toFloat(),
                VulkanShaderLayout.CLUSTER_DEPTH_SLICES.toFloat(),
                VulkanShaderLayout.CLUSTER_MAX_PER_CLUSTER.toFloat(),
            ),
            floatArrayOf(
                camera.near,
                camera.far,
                ln(camera.far / camera.near),
                scene.punctualLightCount.toFloat(),
            ),
            floatArrayOf(
                width.toFloat(),
                height.toFloat(),
                1f / width,
                1f / height,
            ),
        )
    }

    /**
     * CPU reference for the fragment's clustered term at a world point:
     * incident radiance (before BRDF) from the lights of the cluster
     * containing ([u], [v], view [depth]). Tests compare this against
     * evaluating every light, which is the assignment invariant.
     */
    public fun incidentRadianceAt(
        scene: PbrScene,
        aspect: Float,
        u: Float,
        v: Float,
        depth: Float,
        worldPoint: Vec3,
        normal: Vec3,
    ): Vec3 {
        val frame = prepareFrame(scene, aspect)
        val config = frame.assignment.config
        val cluster = config.clusterForFragment(u, v, depth)
        val indices = frame.assignment.clusterLights[cluster]
        return ClusteredLighting.radianceFromCluster(
            scene.clusterLights(),
            indices,
            worldPoint,
            normal,
        )
    }
}
