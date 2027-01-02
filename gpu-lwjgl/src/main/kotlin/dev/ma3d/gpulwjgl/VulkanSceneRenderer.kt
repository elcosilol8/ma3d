package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.CullMode
import dev.ma3d.renderpbr.DescriptorBinding
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.DescriptorSetLayout
import dev.ma3d.renderpbr.FrontFace
import dev.ma3d.renderpbr.IndexType
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.RasterState
import dev.ma3d.renderpbr.SamplerDesc
import dev.ma3d.renderpbr.ShaderStage
import dev.ma3d.renderpbr.ShadowCaster
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer

/**
 * Scene rendering on Vulkan: the same [PbrScene] the GL backend draws,
 * through real pipelines/descriptor sets/push constants.
 *
 * [VulkanSceneResources] owns everything extent-independent (shader
 * modules, layouts, sampler, textures, vertex/index buffers, per-frame
 * uniform buffers and descriptor sets) and is shared by the offscreen
 * capture path and the swapchain presenter, so both render identical
 * frames. Pipelines are created per target format by the caller because
 * swapchain format can change across recreation.
 *
 * Clip-space correction: Ma3d math produces OpenGL clip coordinates
 * (y up, z in [-1, 1]); Vulkan wants y down, z in [0, 1]. The correction
 * matrix is folded into view-projection on the CPU, which flips triangle
 * winding — hence CLOCKWISE front face in [pipelineConfig]. Readback rows
 * are then already top-first, matching [RgbaImage].
 */
public object VulkanClipCorrection {
    /** Row-major correction: y -> -y, z -> 0.5z + 0.5 (before divide). */
    public fun matrix(): Mat4 =
        Mat4.of(
            floatArrayOf(
                1f,
                0f,
                0f,
                0f,
                0f,
                -1f,
                0f,
                0f,
                0f,
                0f,
                0.5f,
                0.5f,
                0f,
                0f,
                0f,
                1f,
            ),
        )

    public fun viewProjection(
        camera: PbrCamera,
        aspect: Float,
    ): Mat4 = matrix() * camera.viewProjection(aspect)
}

/** Cascade plan for one frame, packed into the scene uniform block. */
public class ShadowFrameData(
    public val plans: List<CascadeRenderPlan>,
    public val splits: FloatArray,
    public val enabled: Boolean,
    /** Wave-9 CSM frame plan: per-cascade redraw/cache decisions. */
    public val csmPlan: CsmFramePlan? = null,
) {
    /** Cascades that must rasterize this frame (others keep depth). */
    public val redrawCount: Int
        get() = csmPlan?.redrawCount ?: plans.size

    public fun describe(): String =
        "shadows enabled=$enabled cascades=${plans.size} splits=${splits.toList()} " +
            "redraw=$redrawCount" +
            (csmPlan?.let { " ${it.describe()}" } ?: "")
}

/** CPU packing for the shader blocks; offsets come from [VulkanShaderLayout]. */
public object VulkanUniformPacking {
    /** Depth bias for PCF comparison, in [0,1] depth units. */
    public const val SHADOW_BIAS: Float = 0.0015f

    /** Fraction of each cascade range blended into the next cascade. */
    public const val SHADOW_BLEND_FRACTION: Float = 0.12f

    /** Extra bias multiplier at grazing angles (slope-scaled bias). */
    public const val SHADOW_SLOPE_BIAS_SCALE: Float = 2f

    /**
     * View-projection with a sub-pixel TAA jitter folded in. [jitterNdc]
     * is in GL NDC (y up); the Vulkan clip correction flips y, so the
     * y row subtracts. Jitter shifts rasterization sampling only —
     * velocity reprojection keeps using the unjittered matrix.
     */
    public fun jitteredViewProjection(
        camera: PbrCamera,
        aspect: Float,
        jitterNdc: Vec2,
    ): Mat4 {
        val base = VulkanClipCorrection.viewProjection(camera, aspect)
        if (jitterNdc == Vec2.ZERO) return base
        val elements = base.toFloatArray()
        for (col in 0..3) {
            elements[col] += jitterNdc.x * elements[12 + col]
            elements[4 + col] -= jitterNdc.y * elements[12 + col]
        }
        return Mat4.of(elements)
    }

    public fun packScene(
        scene: PbrScene,
        aspect: Float,
        encodeSrgbInShader: Boolean,
        viewportWidth: Int = 0,
        viewportHeight: Int = 0,
        shadows: ShadowFrameData? = null,
        jitterNdc: Vec2 = Vec2.ZERO,
    ): ByteArray {
        val writer = Std140Writer(VulkanShaderLayout.UNIFORM_BLOCK_BYTES)
        writer.putMat4(
            VulkanShaderLayout.OFFSET_VIEW_PROJECTION,
            jitteredViewProjection(scene.camera, aspect, jitterNdc),
        )
        writer.putVec4(
            VulkanShaderLayout.OFFSET_CAMERA_POSITION,
            scene.camera.position.x,
            scene.camera.position.y,
            scene.camera.position.z,
            scene.exposure,
        )
        for (light in 0 until VulkanShaderLayout.MAX_LIGHTS) {
            val direction = scene.lights.getOrNull(light)?.directionToLight
            writer.putVec4(
                VulkanShaderLayout.OFFSET_LIGHT_DIRECTIONS + light * VulkanShaderLayout.LIGHT_ARRAY_STRIDE,
                direction?.x ?: 0f,
                direction?.y ?: 1f,
                direction?.z ?: 0f,
                0f,
            )
            val radiance = scene.lights.getOrNull(light)?.radiance()
            writer.putVec4(
                VulkanShaderLayout.OFFSET_LIGHT_COLORS + light * VulkanShaderLayout.LIGHT_ARRAY_STRIDE,
                radiance?.x ?: 0f,
                radiance?.y ?: 0f,
                radiance?.z ?: 0f,
                0f,
            )
        }
        writer.putVec4(
            VulkanShaderLayout.OFFSET_AMBIENT_SKY,
            scene.ambient.skyColor.x,
            scene.ambient.skyColor.y,
            scene.ambient.skyColor.z,
            scene.ambient.intensity,
        )
        writer.putVec4(
            VulkanShaderLayout.OFFSET_AMBIENT_GROUND,
            scene.ambient.groundColor.x,
            scene.ambient.groundColor.y,
            scene.ambient.groundColor.z,
            0f,
        )
        writer.putVec4(
            VulkanShaderLayout.OFFSET_MISC,
            scene.lights.size.toFloat(),
            if (shadows?.enabled == true) 1f else 0f,
            if (encodeSrgbInShader) 1f else 0f,
            0f,
        )
        writer.putMat4(VulkanShaderLayout.OFFSET_VIEW_MATRIX, scene.camera.viewMatrix())
        val clusterVec4s = ClusteredPbr.uniformVec4s(scene, viewportWidth, viewportHeight)
        val clusterOffsets =
            listOf(
                VulkanShaderLayout.OFFSET_CLUSTER_GRID,
                VulkanShaderLayout.OFFSET_CLUSTER_DEPTH,
                VulkanShaderLayout.OFFSET_VIEWPORT,
            )
        for ((offset, vec4) in clusterOffsets.zip(clusterVec4s)) {
            writer.putVec4(offset, vec4[0], vec4[1], vec4[2], vec4[3])
        }
        if (shadows != null) {
            shadows.plans.forEachIndexed { index, plan ->
                if (index < VulkanShaderLayout.SHADOW_CASCADES) {
                    writer.putMat4(
                        VulkanShaderLayout.OFFSET_SHADOW_MATRICES + index * 64,
                        plan.cascade.viewProjection,
                    )
                }
            }
            writer.putVec4(
                VulkanShaderLayout.OFFSET_SHADOW_SPLITS,
                shadows.splits.getOrElse(0) { scene.camera.far },
                shadows.splits.getOrElse(1) { scene.camera.far },
                shadows.splits.getOrElse(2) { scene.camera.far },
                shadows.splits.getOrElse(3) { scene.camera.far },
            )
            // shadowParams: (blendFraction, slopeBiasScale, bias,
            // texel). Cascade count/atlas size are compile-time in
            // the shader, so x/y carry the blend/slope terms now.
            writer.putVec4(
                VulkanShaderLayout.OFFSET_SHADOW_PARAMS,
                SHADOW_BLEND_FRACTION,
                SHADOW_SLOPE_BIAS_SCALE,
                SHADOW_BIAS,
                1f / VulkanShaderLayout.SHADOW_ATLAS_SIZE,
            )
        }
        return writer.bytes()
    }

    public fun packPushConstants(
        instance: PbrInstance,
        instanceId: Int = 0,
    ): ByteArray {
        val writer = Std140Writer(VulkanShaderLayout.PUSH_CONSTANT_BYTES)
        writer.putMat4(VulkanShaderLayout.PUSH_OFFSET_MODEL, instance.modelMatrix)
        val material = instance.material
        writer.putVec4(
            VulkanShaderLayout.PUSH_OFFSET_ALBEDO,
            material.albedo.r,
            material.albedo.g,
            material.albedo.b,
            material.albedo.a,
        )
        writer.putVec4(
            VulkanShaderLayout.PUSH_OFFSET_MATERIAL,
            material.metallic,
            material.roughness,
            if (instance.albedoMap != null) 1f else 0f,
            // material.w carries the 1-based instance id for ID picking;
            // the PBR fragment ignores it.
            instanceId.toFloat(),
        )
        writer.putVec4(
            VulkanShaderLayout.PUSH_OFFSET_EMISSIVE,
            material.emissive.x,
            material.emissive.y,
            material.emissive.z,
            0f,
        )
        return writer.bytes()
    }
}

private class InstanceBuffers(
    val vertexBuffer: VulkanBuffer,
    val indexBuffer: VulkanBuffer,
    val indexCount: Int,
    val indexType: IndexType,
    val texture: VulkanImage,
    var pushConstants: ByteArray,
)

@Suppress("LongParameterList")
public class VulkanSceneResources private constructor(
    private val backend: VulkanBackend,
    public val scene: PbrScene,
    public val framesInFlight: Int,
    private val vertexShader: VulkanShaderModule,
    private val fragmentShader: VulkanShaderModule,
    private val setLayout: VulkanDescriptorSetLayout,
    public val pipelineLayout: VulkanPipelineLayout,
    private val sampler: VulkanSampler,
    private val descriptorPool: VulkanDescriptorPool,
    private val uniformBuffers: List<VulkanBuffer>,
    private val clusterLightBuffers: List<VulkanBuffer>,
    private val clusterIndexBuffers: List<VulkanBuffer>,
    private val descriptorSets: List<List<Long>>,
    private val instances: List<InstanceBuffers>,
    public val shadowAtlas: VulkanImage,
    private val shadowSampler: VulkanSampler,
    private val shadowVertexShader: VulkanShaderModule,
    private val depthOnlyShader: VulkanShaderModule,
    private val clusterAssigner: VulkanClusterAssigner? = null,
    /** Exact driver failure when GPU cluster assignment fell back to CPU. */
    public val clusterFallbackReason: String? = null,
) : AutoCloseable {
    private var shadowPipelineDynamic: VulkanGraphicsPipeline? = null
    private val csmPlanner: CsmFramePlanner =
        CsmFramePlanner(
            atlasSize = VulkanShaderLayout.SHADOW_ATLAS_SIZE,
            cascadeCount = VulkanShaderLayout.SHADOW_CASCADES,
        )
    private val frozenCascadePlans: Array<CascadeRenderPlan?> =
        arrayOfNulls(VulkanShaderLayout.SHADOW_CASCADES)
    private var previousInstanceModels: List<dev.ma3d.math.Mat4> = emptyList()
    private var shadowFramesPlanned: Long = 0
    private var shadowCascadesRedrawn: Long = 0
    private var shadowCascadesCached: Long = 0

    /** Last CSM frame plan (redraw/cache decisions), for reports. */
    public var lastCsmPlan: CsmFramePlan? = null
        private set

    /** CSM cache accounting since creation. */
    public fun csmStatsDescribe(): String =
        "csm frames=$shadowFramesPlanned redrawn=$shadowCascadesRedrawn " +
            "cached=$shadowCascadesCached " +
            "hitRate=${"%.3f".format(csmPlanner.updatePolicy.cacheHitRate())} " +
            csmPlanner.updatePolicy.describe()

    private var shadowPipelineRenderPass: VulkanGraphicsPipeline? = null
    private var shadowRenderPass: VulkanRenderPass? = null
    private var shadowFramebuffer: VulkanFramebuffer? = null
    private var closed: Boolean = false

    public val instanceCount: Int
        get() = instances.size

    /** Cluster SSBO handles for [frameSlot], for frame-graph bindings. */
    public fun clusterBufferHandles(frameSlot: Int): Pair<Long, Long> {
        require(frameSlot in clusterLightBuffers.indices) { "frameSlot $frameSlot out of range" }
        return clusterLightBuffers[frameSlot].handle to clusterIndexBuffers[frameSlot].handle
    }

    /** Last clustered assignment uploaded, for diagnostics/tests. */
    public var lastClusteredFrame: ClusteredFrameData? = null
        private set

    /** Last cascade plan packed into uniforms. */
    public var lastShadowFrame: ShadowFrameData? = null
        private set

    /**
     * GPU_COMPUTE when the assignment dispatch fills the index SSBO
     * (wave 7 default), CPU_FALLBACK only when assigner creation was
     * rejected by the driver — see [clusterFallbackReason].
     */
    public val clusterAssignmentMode: ClusterAssignmentMode
        get() =
            if (clusterAssigner != null) {
                ClusterAssignmentMode.GPU_COMPUTE
            } else {
                ClusterAssignmentMode.CPU_FALLBACK
            }

    /** Punctual lights uploaded by the last updateUniforms call. */
    public var lastClusterLightCount: Int = 0
        private set

    private val clusterPushBytes: Array<ByteArray?> = arrayOfNulls(framesInFlight)

    /** Pipeline for one target format set; caller owns and closes it. */
    public fun createPipeline(
        colorFormat: Int,
        depthFormat: Int?,
        dynamicRendering: Boolean,
        renderPass: VulkanRenderPass? = null,
        cache: VulkanPipelineCache? = null,
    ): VulkanGraphicsPipeline =
        VulkanPipelines.createGraphics(
            backend = backend,
            vertexShader = vertexShader,
            fragmentShader = fragmentShader,
            layout = pipelineLayout,
            config = pipelineConfig(colorFormat, depthFormat, dynamicRendering),
            renderPass = renderPass,
            cache = cache,
        )

    /**
     * ID-picking pipeline: same vertex stage and layout as the PBR
     * pipeline, fragment writes instance ids. Caller owns the returned
     * pipeline; the id shader module is owned by it via [idShaderModule]
     * cleanup in the picking renderer.
     */
    public fun createIdPipeline(
        colorFormat: Int,
        depthFormat: Int?,
        dynamicRendering: Boolean,
        renderPass: VulkanRenderPass? = null,
    ): Pair<VulkanGraphicsPipeline, VulkanShaderModule> {
        val idShader =
            VulkanShaderModule.create(
                backend,
                ShaderStage.FRAGMENT,
                VulkanShaders.idFragment(backend.features.apiVersion),
                label = "id-picking-fragment",
            )
        try {
            val pipeline =
                VulkanPipelines.createGraphics(
                    backend = backend,
                    vertexShader = vertexShader,
                    fragmentShader = idShader,
                    layout = pipelineLayout,
                    config = pipelineConfig(colorFormat, depthFormat, dynamicRendering),
                    renderPass = renderPass,
                )
            return pipeline to idShader
        } catch (failure: Throwable) {
            idShader.close()
            throw failure
        }
    }

    public fun pipelineConfig(
        colorFormat: Int,
        depthFormat: Int?,
        dynamicRendering: Boolean,
    ): VulkanGraphicsPipelineConfig =
        VulkanGraphicsPipelineConfig(
            vertexLayout = VertexPacking.STANDARD_LAYOUT,
            raster =
                RasterState(
                    cullMode = CullMode.BACK,
                    // Winding flips under the y-down clip correction.
                    frontFace = FrontFace.CLOCKWISE,
                ),
            colorFormats = listOf(colorFormat),
            depthFormat = depthFormat,
            dynamicRendering = dynamicRendering,
        )

    /** Writes the scene uniforms for [frameSlot]; call after its fence wait. */
    public fun updateUniforms(
        frameSlot: Int,
        aspect: Float,
        encodeSrgbInShader: Boolean,
        viewportWidth: Int = 0,
        viewportHeight: Int = 0,
        shadowsEnabled: Boolean = false,
        jitterNdc: Vec2 = Vec2.ZERO,
    ) {
        updateUniforms(
            frameSlot,
            scene,
            aspect,
            encodeSrgbInShader,
            viewportWidth,
            viewportHeight,
            shadowsEnabled,
            jitterNdc,
        )
    }

    /**
     * Writes uniforms from [currentScene] instead of the upload-time
     * scene: camera, lights, ambient, exposure and clear colour may
     * change every frame (editor orbit) without re-uploading meshes.
     * Instance data still comes from the uploaded scene, so callers must
     * keep the same instances for a given revision.
     */
    public fun updateUniforms(
        frameSlot: Int,
        currentScene: PbrScene,
        aspect: Float,
        encodeSrgbInShader: Boolean,
        viewportWidth: Int = 0,
        viewportHeight: Int = 0,
        shadowsEnabled: Boolean = false,
        jitterNdc: Vec2 = Vec2.ZERO,
    ) {
        require(frameSlot in uniformBuffers.indices) { "frameSlot $frameSlot out of range" }
        val shadowFrame = planShadows(currentScene, aspect, shadowsEnabled)
        lastShadowFrame = shadowFrame
        backend.writeBuffer(
            uniformBuffers[frameSlot],
            0,
            VulkanUniformPacking.packScene(
                currentScene,
                aspect,
                encodeSrgbInShader,
                viewportWidth,
                viewportHeight,
                shadowFrame,
                jitterNdc,
            ),
        )
        // Clustered punctual lights for this frame slot. The slot's
        // fence was waited by the caller, so rewriting its buffers
        // cannot race the GPU. GPU path (wave 7): upload world-space
        // light records only and stash the assignment push constants;
        // recordClusterAssignment dispatches the compute pass that
        // fills the index SSBO. CPU fallback: assign here and upload
        // both buffers, exactly the pre-wave-7 behaviour.
        if (clusterAssigner != null) {
            val lights = currentScene.clusterLights()
            backend.writeBuffer(
                clusterLightBuffers[frameSlot],
                0,
                ClusteredPbr.packLightsWorld(lights),
            )
            clusterPushBytes[frameSlot] =
                ClusteredComputeShader.packPushConstants(
                    config = ClusteredPbrConfig.gridConfig(currentScene.camera),
                    fovYRadians = currentScene.camera.fovYRadians,
                    aspect = aspect,
                    viewMatrix = currentScene.camera.viewMatrix(),
                    lightCount = lights.size,
                )
            lastClusterLightCount = lights.size
            lastClusteredFrame = null
        } else {
            val clustered = ClusteredPbr.prepareFrame(currentScene, aspect)
            backend.writeBuffer(clusterLightBuffers[frameSlot], 0, clustered.lightBytes)
            backend.writeBuffer(clusterIndexBuffers[frameSlot], 0, clustered.indexBytes)
            lastClusterLightCount = clustered.punctualCount
            lastClusteredFrame = clustered
        }
    }

    /** Fits cascades for [currentScene]'s first directional light. */
    public fun planShadows(
        currentScene: PbrScene,
        aspect: Float,
        enabled: Boolean,
    ): ShadowFrameData {
        val camera = currentScene.camera
        val planner =
            ShadowCascadePlanner(
                cascadeCount = VulkanShaderLayout.SHADOW_CASCADES,
                atlasSize = VulkanShaderLayout.SHADOW_ATLAS_SIZE,
            )
        val forward = (camera.target - camera.position).normalized()
        val right = forward.cross(camera.up).normalized()
        val up = right.cross(forward)
        val lightDirection =
            currentScene.lights.firstOrNull()?.directionToLight
                ?: dev.ma3d.math.Vec3(0.5f, 1f, 0.35f)
        val casters =
            currentScene.instances.map { instance ->
                val center =
                    dev.ma3d.math.Vec3(
                        instance.modelMatrix[0, 3],
                        instance.modelMatrix[1, 3],
                        instance.modelMatrix[2, 3],
                    )
                val radius =
                    instance.mesh.vertices.maxOfOrNull { it.position.length() } ?: 1f
                CasterBounds(center, radius * 1.5f)
            }
        val fitted =
            planner.plan(
                near = camera.near,
                far = camera.far,
                cameraPosition = camera.position,
                cameraForward = forward,
                cameraRight = right,
                cameraUp = up,
                tanHalfFovY = kotlin.math.tan(camera.fovYRadians * 0.5f),
                aspect = aspect,
                lightDirection = lightDirection,
                casters = casters,
            )
        val splits = planner.splits(camera.near, camera.far)
        if (!enabled || currentScene.lights.isEmpty()) {
            return ShadowFrameData(plans = fitted, splits = splits, enabled = false)
        }
        // Wave-9 CSM on device: the wave-8 frame planner decides per
        // cascade redraw vs cached atlas depth (staggered refresh,
        // dynamic casters, light rotation, centre movement). Cached
        // cascades keep their frozen view-projection so the sampled
        // matrix always matches the depth actually in the atlas.
        val shadowCasters =
            currentScene.instances.mapIndexed { index, instance ->
                val moved =
                    previousInstanceModels.getOrNull(index)?.let { previous ->
                        !previous.toFloatArray().contentEquals(instance.modelMatrix.toFloatArray())
                    } ?: false
                ShadowCaster(
                    casterId = index,
                    center = casters[index].center,
                    radius = casters[index].radius,
                    dynamic = instance.dynamicCaster || moved,
                )
            }
        previousInstanceModels = currentScene.instances.map { it.modelMatrix }
        val cascadeCenters =
            fitted.mapIndexed { index, plan ->
                val sliceNear = if (index == 0) camera.near else splits[index - 1]
                val sliceFar = splits.getOrElse(index) { camera.far }
                camera.position + forward * ((sliceNear + sliceFar) * 0.5f)
            }
        val csmPlan =
            csmPlanner.plan(
                cascades = fitted.map { it.cascade },
                casters = shadowCasters,
                cascadeCenters = cascadeCenters,
                lightDirection = lightDirection * -1f,
                sweepDistance = camera.far,
            )
        lastCsmPlan = csmPlan
        shadowFramesPlanned++
        val plans =
            fitted.mapIndexed { index, plan ->
                val decision = csmPlan.decisions[index]
                if (decision.redraw) {
                    shadowCascadesRedrawn++
                    val redrawn =
                        CascadeRenderPlan(
                            cascade = plan.cascade,
                            atlasRect = plan.atlasRect,
                            bias = plan.bias,
                            casterIndices = decision.casterIds.toIntArray(),
                        )
                    frozenCascadePlans[index] = redrawn
                    redrawn
                } else {
                    shadowCascadesCached++
                    frozenCascadePlans[index] ?: plan
                }
            }
        return ShadowFrameData(
            plans = plans,
            splits = splits,
            enabled = true,
            csmPlan = csmPlan,
        )
    }

    private fun shadowPipeline(dynamicRendering: Boolean): VulkanGraphicsPipeline {
        if (dynamicRendering) {
            shadowPipelineDynamic?.let { return it }
            val pipeline =
                VulkanPipelines.createGraphics(
                    backend = backend,
                    vertexShader = shadowVertexShader,
                    fragmentShader = depthOnlyShader,
                    layout = pipelineLayout,
                    config =
                        VulkanGraphicsPipelineConfig(
                            vertexLayout = VertexPacking.STANDARD_LAYOUT,
                            raster =
                                RasterState(
                                    cullMode = CullMode.BACK,
                                    frontFace = FrontFace.CLOCKWISE,
                                ),
                            depthStencil =
                                dev.ma3d.renderpbr.DepthStencilState(
                                    depthBiasConstant = ShadowBias.DEFAULT.constantFactor,
                                    depthBiasSlope = ShadowBias.DEFAULT.slopeFactor,
                                ),
                            colorFormats = emptyList(),
                            depthFormat = shadowAtlas.format,
                            dynamicRendering = true,
                        ),
                )
            shadowPipelineDynamic = pipeline
            return pipeline
        }
        shadowPipelineRenderPass?.let { return it }
        val pass =
            VulkanRenderPass.create(
                backend,
                listOf(
                    VulkanAttachmentDesc(
                        format = shadowAtlas.format,
                        loadOp = dev.ma3d.renderpbr.LoadOp.LOAD,
                        initialLayout = VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        finalLayout = VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        storeOp = dev.ma3d.renderpbr.StoreOp.STORE,
                    ),
                ),
            )
        shadowRenderPass = pass
        shadowFramebuffer =
            VulkanFramebuffer.create(
                backend,
                pass,
                listOf(shadowAtlas.view),
                shadowAtlas.width,
                shadowAtlas.height,
            )
        val pipeline =
            VulkanPipelines.createGraphics(
                backend = backend,
                vertexShader = shadowVertexShader,
                fragmentShader = depthOnlyShader,
                layout = pipelineLayout,
                config =
                    VulkanGraphicsPipelineConfig(
                        vertexLayout = VertexPacking.STANDARD_LAYOUT,
                        raster =
                            RasterState(
                                cullMode = CullMode.BACK,
                                frontFace = FrontFace.CLOCKWISE,
                            ),
                        depthStencil =
                            dev.ma3d.renderpbr.DepthStencilState(
                                depthBiasConstant = ShadowBias.DEFAULT.constantFactor,
                                depthBiasSlope = ShadowBias.DEFAULT.slopeFactor,
                            ),
                        colorFormats = emptyList(),
                        depthFormat = shadowAtlas.format,
                        dynamicRendering = false,
                    ),
                renderPass = pass,
            )
        shadowPipelineRenderPass = pipeline
        return pipeline
    }

    /**
     * Records the GPU cluster-assignment dispatch for [frameSlot]
     * (no-op in CPU fallback mode, where updateUniforms already
     * uploaded the indices). Call after updateUniforms and before
     * the opaque pass begins; the dispatch writes the same index
     * SSBO the fragment shader reads, with the compute->fragment
     * barrier recorded by the assigner.
     */
    public fun recordClusterAssignment(
        commandBuffer: VkCommandBuffer,
        frameSlot: Int,
    ) {
        require(frameSlot in clusterLightBuffers.indices) { "frameSlot $frameSlot out of range" }
        val assigner = clusterAssigner ?: return
        val push =
            clusterPushBytes[frameSlot]
                ?: error("updateUniforms must run before recordClusterAssignment (slot $frameSlot)")
        assigner.record(
            commandBuffer,
            frameSlot,
            push,
            clusterLightBuffers[frameSlot],
            clusterIndexBuffers[frameSlot],
        )
    }

    /** Overflow counters from the last completed GPU assignment. */
    public fun clusterOverflow(frameSlot: Int): IntArray? = clusterAssigner?.readOverflow(frameSlot)

    /**
     * Records the cascaded shadow depth pass into the atlas. Call
     * after [updateUniforms] with shadowsEnabled=true and before the
     * opaque pass. [initialTransition]/[finalTransition] let the frame
     * graph executor own those barriers instead (presenter path);
     * standalone callers leave both true.
     */
    @Suppress("LongMethod")
    public fun recordShadowPass(
        commandBuffer: VkCommandBuffer,
        frameSlot: Int,
        dynamicRendering: Boolean,
        initialTransition: Boolean = true,
        finalTransition: Boolean = true,
    ) {
        require(frameSlot in descriptorSets.indices) { "frameSlot $frameSlot out of range" }
        val shadowFrame = lastShadowFrame ?: return
        if (!shadowFrame.enabled) return
        val pipeline = shadowPipeline(dynamicRendering)
        // Wave-9 CSM cache: cached cascades keep their atlas depth.
        // The pass loads the atlas and clears only redrawn quadrants;
        // when every cascade is cached the raster is skipped entirely
        // (the atlas is already in SHADER_READ_ONLY for sampling).
        val decisions = shadowFrame.csmPlan?.decisions
        val redrawPlans =
            shadowFrame.plans.filterIndexed { index, _ ->
                decisions?.getOrNull(index)?.redraw ?: true
            }
        if (redrawPlans.isEmpty()) {
            if (shadowAtlas.layout != VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
                shadowAtlas.transition(
                    commandBuffer,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                )
            }
            return
        }
        val clearRects =
            redrawPlans.map { plan ->
                intArrayOf(plan.atlasRect.x, plan.atlasRect.y, plan.atlasRect.size, plan.atlasRect.size)
            }
        if (dynamicRendering) {
            if (initialTransition) {
                shadowAtlas.transition(
                    commandBuffer,
                    VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                )
            } else {
                shadowAtlas.layout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
            }
            VulkanPipelines.beginDynamicRendering(
                commandBuffer,
                VK10.VK_NULL_HANDLE,
                shadowAtlas.view,
                shadowAtlas.width,
                shadowAtlas.height,
                floatArrayOf(0f, 0f, 0f, 1f),
                clearDepth = 1f,
                depthStoreOp = VK10.VK_ATTACHMENT_STORE_OP_STORE,
                depthLoadOp = VK10.VK_ATTACHMENT_LOAD_OP_LOAD,
            )
        } else {
            shadowAtlas.layout = VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
            shadowRenderPass!!.begin(
                commandBuffer,
                shadowFramebuffer!!.handle,
                shadowAtlas.width,
                shadowAtlas.height,
                floatArrayOf(0f, 0f, 0f, 1f),
            )
        }
        VulkanPipelines.clearDepthRects(commandBuffer, clearRects, clearDepth = 1f)
        pipeline.bind(commandBuffer)
        for (plan in redrawPlans) {
            val rect = plan.atlasRect
            VulkanPipelines.setViewportRect(
                commandBuffer,
                rect.x,
                rect.y,
                rect.size,
                rect.size,
            )
            instances.forEachIndexed { index, instance ->
                if (index !in plan.casterIndices) return@forEachIndexed
                pipeline.bindDescriptorSet(commandBuffer, descriptorSets[frameSlot][index])
                val push = instance.pushConstants.copyOf()
                // emissive.w (offset 108) carries the cascade index.
                java.nio.ByteBuffer
                    .wrap(push)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putFloat(
                        VulkanShaderLayout.PUSH_OFFSET_EMISSIVE + 12,
                        plan.cascade.index.toFloat(),
                    )
                pipeline.pushConstants(
                    commandBuffer,
                    setOf(ShaderStage.VERTEX, ShaderStage.FRAGMENT),
                    0,
                    push,
                )
                MemoryStack.stackPush().use { stack ->
                    val buffers = stack.mallocLong(1)
                    buffers.put(0, instance.vertexBuffer.handle)
                    val offsets = stack.mallocLong(1)
                    offsets.put(0, 0L)
                    VK10.vkCmdBindVertexBuffers(commandBuffer, 0, buffers, offsets)
                }
                VK10.vkCmdBindIndexBuffer(
                    commandBuffer,
                    instance.indexBuffer.handle,
                    0,
                    if (instance.indexType == IndexType.UINT16) {
                        VK10.VK_INDEX_TYPE_UINT16
                    } else {
                        VK10.VK_INDEX_TYPE_UINT32
                    },
                )
                VK10.vkCmdDrawIndexed(commandBuffer, instance.indexCount, 1, 0, 0, 0)
            }
        }
        if (dynamicRendering) {
            VulkanPipelines.endDynamicRendering(commandBuffer)
            if (finalTransition) {
                shadowAtlas.transition(
                    commandBuffer,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                )
            }
        } else {
            shadowRenderPass!!.end(commandBuffer)
            shadowAtlas.layout = VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
        }
    }

    /**
     * Records velocity-prepass draws for [plan] in plan order: each
     * draw pushes its object-block index and binds the instance's
     * vertex/index buffers. The prepass pipeline + descriptor set
     * must already be bound (VulkanVelocityPrepass.record owns that).
     */
    public fun recordVelocityDraws(
        commandBuffer: VkCommandBuffer,
        pipeline: VulkanGraphicsPipeline,
        plan: VelocityPassPlan,
    ) {
        plan.draws.forEachIndexed { drawIndex, draw ->
            val instanceIndex = draw.objectId - 1
            require(instanceIndex in instances.indices) {
                "velocity draw objectId ${draw.objectId} has no instance"
            }
            val instance = instances[instanceIndex]
            pipeline.pushConstants(
                commandBuffer,
                setOf(ShaderStage.VERTEX),
                0,
                VelocityPrepassPush.pack(drawIndex),
            )
            MemoryStack.stackPush().use { stack ->
                val buffers = stack.mallocLong(1)
                buffers.put(0, instance.vertexBuffer.handle)
                val offsets = stack.mallocLong(1)
                offsets.put(0, 0L)
                VK10.vkCmdBindVertexBuffers(commandBuffer, 0, buffers, offsets)
            }
            VK10.vkCmdBindIndexBuffer(
                commandBuffer,
                instance.indexBuffer.handle,
                0,
                if (instance.indexType == IndexType.UINT16) {
                    VK10.VK_INDEX_TYPE_UINT16
                } else {
                    VK10.VK_INDEX_TYPE_UINT32
                },
            )
            VK10.vkCmdDrawIndexed(commandBuffer, instance.indexCount, 1, 0, 0, 0)
        }
    }

    /**
     * Replaces instance model matrices (moving objects) without
     * re-uploading meshes: push constants are repacked from
     * [currentScene] instances, which must match the uploaded scene
     * in count/order. The velocity tracker and CSM dynamic-caster
     * detection read the same matrices, so motion, shadows and TAA
     * stay consistent.
     */
    public fun updateInstanceModels(currentScene: PbrScene) {
        require(currentScene.instances.size == instances.size) {
            "instance count ${currentScene.instances.size} != uploaded ${instances.size}"
        }
        currentScene.instances.forEachIndexed { index, instance ->
            instances[index].pushConstants =
                VulkanUniformPacking.packPushConstants(instance, index + 1)
        }
    }

    /** Records all instance draws; pipeline/viewport must already be set. */
    public fun recordDraws(
        commandBuffer: VkCommandBuffer,
        pipeline: VulkanGraphicsPipeline,
        frameSlot: Int,
    ) {
        require(frameSlot in descriptorSets.indices) { "frameSlot $frameSlot out of range" }
        instances.forEachIndexed { index, instance ->
            pipeline.bindDescriptorSet(commandBuffer, descriptorSets[frameSlot][index])
            pipeline.pushConstants(
                commandBuffer,
                setOf(ShaderStage.VERTEX, ShaderStage.FRAGMENT),
                0,
                instance.pushConstants,
            )
            MemoryStack.stackPush().use { stack ->
                val buffers = stack.mallocLong(1)
                buffers.put(0, instance.vertexBuffer.handle)
                val offsets = stack.mallocLong(1)
                offsets.put(0, 0L)
                VK10.vkCmdBindVertexBuffers(commandBuffer, 0, buffers, offsets)
            }
            VK10.vkCmdBindIndexBuffer(
                commandBuffer,
                instance.indexBuffer.handle,
                0,
                if (instance.indexType == IndexType.UINT16) {
                    VK10.VK_INDEX_TYPE_UINT16
                } else {
                    VK10.VK_INDEX_TYPE_UINT32
                },
            )
            VK10.vkCmdDrawIndexed(commandBuffer, instance.indexCount, 1, 0, 0, 0)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { backend.waitIdle() }
        clusterAssigner?.close()
        shadowPipelineDynamic?.close()
        shadowPipelineRenderPass?.close()
        shadowFramebuffer?.close()
        shadowRenderPass?.close()
        descriptorPool.close()
        for (instance in instances) {
            backend.destroyBuffer(instance.vertexBuffer)
            backend.destroyBuffer(instance.indexBuffer)
            instance.texture.close()
        }
        uniformBuffers.forEach { backend.destroyBuffer(it) }
        clusterLightBuffers.forEach { backend.destroyBuffer(it) }
        clusterIndexBuffers.forEach { backend.destroyBuffer(it) }
        sampler.close()
        pipelineLayout.close()
        setLayout.close()
        vertexShader.close()
        fragmentShader.close()
        shadowVertexShader.close()
        depthOnlyShader.close()
        shadowSampler.close()
        shadowAtlas.close()
    }

    public companion object {
        public fun descriptorLayoutDesc(): DescriptorSetLayout =
            DescriptorSetLayout(
                listOf(
                    DescriptorBinding(
                        binding = VulkanShaderLayout.UNIFORM_BINDING,
                        kind = DescriptorKind.UNIFORM_BUFFER,
                        stages = setOf(ShaderStage.VERTEX, ShaderStage.FRAGMENT),
                    ),
                    DescriptorBinding(
                        binding = VulkanShaderLayout.SAMPLER_BINDING,
                        kind = DescriptorKind.COMBINED_TEXTURE_SAMPLER,
                        stages = setOf(ShaderStage.FRAGMENT),
                    ),
                    DescriptorBinding(
                        binding = VulkanShaderLayout.CLUSTER_LIGHTS_BINDING,
                        kind = DescriptorKind.STORAGE_BUFFER,
                        stages = setOf(ShaderStage.FRAGMENT),
                    ),
                    DescriptorBinding(
                        binding = VulkanShaderLayout.CLUSTER_INDICES_BINDING,
                        kind = DescriptorKind.STORAGE_BUFFER,
                        stages = setOf(ShaderStage.FRAGMENT),
                    ),
                    DescriptorBinding(
                        binding = VulkanShaderLayout.SHADOW_BINDING,
                        kind = DescriptorKind.COMBINED_TEXTURE_SAMPLER,
                        stages = setOf(ShaderStage.FRAGMENT),
                    ),
                ),
            )

        /**
         * Uploads the whole scene. [framesInFlight] uniform buffers and
         * descriptor-set rows are created so the presenter never rewrites
         * uniforms a still-executing frame reads.
         */
        @Suppress("LongMethod")
        public fun create(
            backend: VulkanBackend,
            scene: PbrScene,
            framesInFlight: Int = 1,
        ): VulkanSceneResources {
            require(framesInFlight > 0) { "framesInFlight must be positive" }
            require(scene.instances.isNotEmpty()) { "scene has no instances to upload" }
            val apiVersion = backend.features.apiVersion
            val vertexShader =
                VulkanShaderModule.create(
                    backend,
                    ShaderStage.VERTEX,
                    VulkanShaders.pbrVertex(apiVersion),
                    label = "pbr-vertex",
                )
            val fragmentShader =
                try {
                    VulkanShaderModule.create(
                        backend,
                        ShaderStage.FRAGMENT,
                        VulkanShaders.pbrFragment(apiVersion),
                        label = "pbr-fragment",
                    )
                } catch (failure: Throwable) {
                    vertexShader.close()
                    throw failure
                }
            val setLayoutDesc = descriptorLayoutDesc()
            val setLayout = VulkanDescriptorSetLayout.create(backend, setLayoutDesc)
            val pipelineLayout =
                VulkanPipelineLayout.create(
                    backend,
                    listOf(setLayout),
                    listOf(
                        PushConstantRangeDesc(
                            stages = setOf(ShaderStage.VERTEX, ShaderStage.FRAGMENT),
                            offset = 0,
                            size = VulkanShaderLayout.PUSH_CONSTANT_BYTES,
                        ),
                    ),
                )
            val sampler =
                VulkanImages.createSampler(
                    backend,
                    SamplerDesc(maxAnisotropy = 8f),
                    label = "scene-sampler",
                )
            val shadowAtlas =
                VulkanImages.createShadowAtlas(
                    backend,
                    VulkanShaderLayout.SHADOW_ATLAS_SIZE,
                    label = "shadow-atlas",
                )
            val shadowSampler =
                VulkanImages.createSampler(
                    backend,
                    SamplerDesc(
                        minFilter = dev.ma3d.renderpbr.FilterMode.NEAREST,
                        magFilter = dev.ma3d.renderpbr.FilterMode.NEAREST,
                        addressU = dev.ma3d.renderpbr.AddressMode.CLAMP_TO_EDGE,
                        addressV = dev.ma3d.renderpbr.AddressMode.CLAMP_TO_EDGE,
                        addressW = dev.ma3d.renderpbr.AddressMode.CLAMP_TO_EDGE,
                    ),
                    label = "shadow-sampler",
                )
            val shadowVertexShader =
                VulkanShaderModule.create(
                    backend,
                    ShaderStage.VERTEX,
                    VulkanShaders.shadowVertex(apiVersion),
                    label = "shadow-vertex",
                )
            val depthOnlyShader =
                VulkanShaderModule.create(
                    backend,
                    ShaderStage.FRAGMENT,
                    VulkanShaders.depthOnlyFragment(apiVersion),
                    label = "depth-only-fragment",
                )
            // Atlas starts in SHADER_READ_ONLY so descriptor sampling is
            // legal even on frames without a shadow pass (factor is
            // disabled by uniform then, contents never read).
            backend.submitAndWait { commandBuffer ->
                shadowAtlas.transition(
                    commandBuffer,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                )
            }
            val whiteTexture = RgbaImage(1, 1).apply { fill(dev.ma3d.render.Color.WHITE) }
            val instances = mutableListOf<InstanceBuffers>()
            val uniformBuffers = mutableListOf<VulkanBuffer>()
            val clusterLightBuffers = mutableListOf<VulkanBuffer>()
            val clusterIndexBuffers = mutableListOf<VulkanBuffer>()
            try {
                for (instance in scene.instances) {
                    val vertexBytes = VertexPacking.packVerticesToBytes(instance.mesh.vertices)
                    val indexType = VertexPacking.indexTypeFor(instance.mesh.vertices.size)
                    val indexBytes = VertexPacking.packIndices(instance.mesh.indices, indexType)
                    val vertexBuffer =
                        uploadBuffer(backend, vertexBytes, BufferUsage.VERTEX, "${instance.label}-vertices")
                    val indexBuffer =
                        uploadBuffer(backend, indexBytes, BufferUsage.INDEX, "${instance.label}-indices")
                    val texture =
                        VulkanImages.uploadRgba(
                            backend,
                            instance.albedoMap ?: whiteTexture,
                            label = "${instance.label}-albedo",
                        )
                    instances.add(
                        InstanceBuffers(
                            vertexBuffer = vertexBuffer,
                            indexBuffer = indexBuffer,
                            indexCount = instance.mesh.indices.size,
                            indexType = indexType,
                            texture = texture,
                            pushConstants = VulkanUniformPacking.packPushConstants(instance, instances.size + 1),
                        ),
                    )
                }
                repeat(framesInFlight) { slot ->
                    uniformBuffers.add(
                        backend.createBuffer(
                            VulkanShaderLayout.UNIFORM_BLOCK_BYTES.toLong(),
                            setOf(BufferUsage.UNIFORM),
                            MemoryKind.HOST_COHERENT,
                            "scene-uniforms-$slot",
                        ),
                    )
                    clusterLightBuffers.add(
                        backend.createBuffer(
                            ClusteredPbrConfig.lightBufferBytes,
                            setOf(BufferUsage.STORAGE),
                            MemoryKind.HOST_COHERENT,
                            "cluster-lights-$slot",
                        ),
                    )
                    clusterIndexBuffers.add(
                        backend.createBuffer(
                            ClusteredPbrConfig.indexBufferBytes,
                            setOf(BufferUsage.STORAGE),
                            MemoryKind.HOST_COHERENT,
                            "cluster-indices-$slot",
                        ),
                    )
                }
                // Defined initial contents: count 0 / index 0 in every
                // cluster and zeroed light records. Device memory is
                // uninitialized, the GPU assignment dispatch only
                // writes the slots it fills (it zero-fills the tail,
                // see ClusteredComputeShader), and the fragment shader
                // dereferences every slot's index unconditionally —
                // any draw recorded before the first assignment for a
                // slot must read zeros, not heap garbage (wave-7
                // lavapipe SIGSEGV). Host-coherent, so a plain write
                // before first submit is enough.
                for (slot in 0 until framesInFlight) {
                    backend.writeBuffer(
                        clusterLightBuffers[slot],
                        0,
                        ByteArray(ClusteredPbrConfig.lightBufferBytes.toInt()),
                    )
                    backend.writeBuffer(
                        clusterIndexBuffers[slot],
                        0,
                        ByteArray(ClusteredPbrConfig.indexBufferBytes.toInt()),
                    )
                }
                val descriptorPool =
                    VulkanDescriptorPool.create(
                        backend,
                        listOf(setLayoutDesc),
                        setsPerLayout = framesInFlight * instances.size,
                    )
                val descriptorSets =
                    List(framesInFlight) { slot ->
                        instances.map { instance ->
                            val set = descriptorPool.allocate(setLayout)
                            descriptorPool.writeBuffer(
                                set,
                                VulkanShaderLayout.UNIFORM_BINDING,
                                DescriptorKind.UNIFORM_BUFFER,
                                uniformBuffers[slot].handle,
                                offset = 0,
                                range = VulkanShaderLayout.UNIFORM_BLOCK_BYTES.toLong(),
                            )
                            descriptorPool.writeCombinedImageSampler(
                                set,
                                VulkanShaderLayout.SAMPLER_BINDING,
                                instance.texture.view,
                                sampler.handle,
                            )
                            descriptorPool.writeBuffer(
                                set,
                                VulkanShaderLayout.CLUSTER_LIGHTS_BINDING,
                                DescriptorKind.STORAGE_BUFFER,
                                clusterLightBuffers[slot].handle,
                                offset = 0,
                                range = ClusteredPbrConfig.lightBufferBytes,
                            )
                            descriptorPool.writeCombinedImageSampler(
                                set,
                                VulkanShaderLayout.SHADOW_BINDING,
                                shadowAtlas.view,
                                shadowSampler.handle,
                            )
                            descriptorPool.writeBuffer(
                                set,
                                VulkanShaderLayout.CLUSTER_INDICES_BINDING,
                                DescriptorKind.STORAGE_BUFFER,
                                clusterIndexBuffers[slot].handle,
                                offset = 0,
                                range = ClusteredPbrConfig.indexBufferBytes,
                            )
                            set
                        }
                    }
                // GPU cluster assignment (wave 7): created against the
                // same light/index SSBOs the fragment reads. Only an
                // exact driver rejection at creation falls back to CPU
                // assignment, with the reason kept on the resources.
                val (assigner, assignerFailure) =
                    VulkanClusterAssigner.createOrNull(
                        backend,
                        slots = framesInFlight,
                        clusterCount = VulkanShaderLayout.CLUSTER_COUNT,
                    )
                if (assigner != null) {
                    for (slot in 0 until framesInFlight) {
                        assigner.bindSlot(slot, clusterLightBuffers[slot], clusterIndexBuffers[slot])
                    }
                } else {
                    System.err.println(
                        "VulkanSceneResources: CPU cluster assignment fallback: $assignerFailure",
                    )
                }
                return VulkanSceneResources(
                    backend = backend,
                    scene = scene,
                    framesInFlight = framesInFlight,
                    vertexShader = vertexShader,
                    fragmentShader = fragmentShader,
                    setLayout = setLayout,
                    pipelineLayout = pipelineLayout,
                    sampler = sampler,
                    descriptorPool = descriptorPool,
                    uniformBuffers = uniformBuffers,
                    clusterLightBuffers = clusterLightBuffers,
                    clusterIndexBuffers = clusterIndexBuffers,
                    descriptorSets = descriptorSets,
                    instances = instances,
                    shadowAtlas = shadowAtlas,
                    shadowSampler = shadowSampler,
                    shadowVertexShader = shadowVertexShader,
                    depthOnlyShader = depthOnlyShader,
                    clusterAssigner = assigner,
                    clusterFallbackReason = assignerFailure,
                )
            } catch (failure: Throwable) {
                for (instance in instances) {
                    runCatching { backend.destroyBuffer(instance.vertexBuffer) }
                    runCatching { backend.destroyBuffer(instance.indexBuffer) }
                    runCatching { instance.texture.close() }
                }
                uniformBuffers.forEach { runCatching { backend.destroyBuffer(it) } }
                clusterLightBuffers.forEach { runCatching { backend.destroyBuffer(it) } }
                clusterIndexBuffers.forEach { runCatching { backend.destroyBuffer(it) } }
                runCatching { sampler.close() }
                runCatching { pipelineLayout.close() }
                runCatching { setLayout.close() }
                runCatching { vertexShader.close() }
                runCatching { fragmentShader.close() }
                runCatching { shadowVertexShader.close() }
                runCatching { depthOnlyShader.close() }
                runCatching { shadowSampler.close() }
                runCatching { shadowAtlas.close() }
                throw failure
            }
        }

        /** Device-local buffer filled through a staging copy. */
        internal fun uploadBuffer(
            backend: VulkanBackend,
            bytes: ByteArray,
            usage: BufferUsage,
            label: String,
        ): VulkanBuffer {
            require(bytes.isNotEmpty()) { "cannot upload an empty buffer ('$label')" }
            val target =
                backend.createBuffer(
                    bytes.size.toLong(),
                    setOf(usage, BufferUsage.TRANSFER_DST),
                    MemoryKind.DEVICE_LOCAL,
                    label,
                )
            val staging =
                backend.createBuffer(
                    bytes.size.toLong(),
                    setOf(BufferUsage.TRANSFER_SRC),
                    MemoryKind.HOST_COHERENT,
                    "$label-staging",
                )
            try {
                backend.writeBuffer(staging, 0, bytes)
                backend.submitAndWait { commandBuffer ->
                    MemoryStack.stackPush().use { stack ->
                        val region =
                            VkBufferCopy
                                .calloc(1, stack)
                                .srcOffset(0)
                                .dstOffset(0)
                                .size(bytes.size.toLong())
                        VK10.vkCmdCopyBuffer(commandBuffer, staging.handle, target.handle, region)
                    }
                }
            } catch (failure: Throwable) {
                backend.destroyBuffer(target)
                throw failure
            } finally {
                backend.destroyBuffer(staging)
            }
            return target
        }
    }
}

/** Outcome of an offscreen Vulkan capture attempt. */
public sealed interface VulkanCaptureResult {
    public data class Success(
        public val image: RgbaImage,
        public val deviceName: String,
        public val dynamicRendering: Boolean,
        public val colorFormat: Int,
        public val depthFormat: Int,
    ) : VulkanCaptureResult {
        public fun describe(): String =
            "vulkan offscreen ${image.width}x${image.height} on '$deviceName' " +
                "dynamicRendering=$dynamicRendering colorFormat=$colorFormat depthFormat=$depthFormat " +
                "fingerprint=${image.fingerprint()}"
    }

    /** No usable Vulkan device here; declared, not an error. */
    public data class Unavailable(
        public val reason: String,
    ) : VulkanCaptureResult
}

/**
 * Headless Vulkan rendering to an image with readback: the evidence path
 * for CI lavapipe, where no surface exists. Renders the scene into an
 * sRGB color target + depth, copies to a host buffer and returns pixels.
 * Uses dynamic rendering when the device reports it, render pass +
 * framebuffer otherwise; both paths are exercised by the same code the
 * presenter uses.
 */
public object VulkanOffscreenRenderer {
    public fun capture(
        scene: PbrScene,
        width: Int = 960,
        height: Int = 720,
    ): VulkanCaptureResult {
        require(width > 0 && height > 0) { "capture extent must be positive" }
        val (backend, failure) = VulkanBackend.create()
        if (backend == null) {
            return VulkanCaptureResult.Unavailable(failure ?: "no usable Vulkan device")
        }
        backend.use { return captureWithBackend(it, scene, width, height) }
    }

    @Suppress("LongMethod")
    public fun captureWithBackend(
        backend: VulkanBackend,
        scene: PbrScene,
        width: Int,
        height: Int,
    ): VulkanCaptureResult.Success {
        require(width > 0 && height > 0) { "capture extent must be positive" }
        // Negotiated against the device: sRGB preferred, UNORM/BGRA
        // fallbacks instead of assuming one format is attachable.
        val colorFormat = VulkanImages.supportedColorFormat(backend)
        val colorTarget = VulkanImages.createColorTarget(backend, width, height, colorFormat)
        val depthTarget = VulkanImages.createDepthTarget(backend, width, height)
        val resources = VulkanSceneResources.create(backend, scene, framesInFlight = 1)
        val dynamicRendering = backend.features.dynamicRendering
        var renderPass: VulkanRenderPass? = null
        var framebuffer: VulkanFramebuffer? = null
        var pipeline: VulkanGraphicsPipeline? = null
        val readbackBuffer =
            backend.createBuffer(
                width.toLong() * height.toLong() * 4L,
                setOf(BufferUsage.TRANSFER_DST),
                MemoryKind.HOST_COHERENT,
                "capture-readback",
            )
        try {
            if (!dynamicRendering) {
                renderPass =
                    VulkanRenderPass.create(
                        backend,
                        listOf(
                            VulkanAttachmentDesc(
                                format = colorFormat,
                                finalLayout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            ),
                            VulkanAttachmentDesc(
                                format = depthTarget.format,
                                finalLayout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                                storeOp = dev.ma3d.renderpbr.StoreOp.DONT_CARE,
                            ),
                        ),
                    )
                framebuffer =
                    VulkanFramebuffer.create(
                        backend,
                        renderPass,
                        listOf(colorTarget.view, depthTarget.view),
                        width,
                        height,
                    )
            }
            pipeline =
                resources.createPipeline(
                    colorFormat = colorFormat,
                    depthFormat = depthTarget.format,
                    dynamicRendering = dynamicRendering,
                    renderPass = renderPass,
                )
            resources.updateUniforms(
                frameSlot = 0,
                aspect = width.toFloat() / height.toFloat(),
                encodeSrgbInShader = !ImageBarrierPlanner.isSrgbFormat(colorFormat),
                viewportWidth = width,
                viewportHeight = height,
                shadowsEnabled = true,
            )
            val clear = scene.clearColor
            val clearColor = floatArrayOf(clear.r, clear.g, clear.b, clear.a)
            backend.submitAndWait { commandBuffer ->
                resources.recordShadowPass(commandBuffer, frameSlot = 0, dynamicRendering)
                resources.recordClusterAssignment(commandBuffer, frameSlot = 0)
                if (dynamicRendering) {
                    colorTarget.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                    depthTarget.transition(
                        commandBuffer,
                        VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                    )
                    VulkanPipelines.beginDynamicRendering(
                        commandBuffer,
                        colorTarget.view,
                        depthTarget.view,
                        width,
                        height,
                        clearColor,
                    )
                } else {
                    // Render pass performs the initial/final transitions;
                    // track the resulting layouts for the copy below.
                    colorTarget.layout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
                    depthTarget.layout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
                    renderPass!!.begin(commandBuffer, framebuffer!!.handle, width, height, clearColor)
                }
                VulkanPipelines.setViewportAndScissor(commandBuffer, width, height)
                pipeline.bind(commandBuffer)
                resources.recordDraws(commandBuffer, pipeline, frameSlot = 0)
                if (dynamicRendering) {
                    VulkanPipelines.endDynamicRendering(commandBuffer)
                    colorTarget.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                } else {
                    renderPass!!.end(commandBuffer)
                }
                MemoryStack.stackPush().use { stack ->
                    val region = VkBufferImageCopy.calloc(1, stack)
                    region.bufferOffset(0).bufferRowLength(0).bufferImageHeight(0)
                    region
                        .imageSubresource()
                        .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .mipLevel(0)
                        .baseArrayLayer(0)
                        .layerCount(1)
                    region
                        .imageOffset()
                        .x(0)
                        .y(0)
                        .z(0)
                    region
                        .imageExtent()
                        .width(width)
                        .height(height)
                        .depth(1)
                    VK10.vkCmdCopyImageToBuffer(
                        commandBuffer,
                        colorTarget.handle,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        readbackBuffer.handle,
                        region,
                    )
                }
            }
            val bytes = backend.readBuffer(readbackBuffer, 0, width * height * 4)
            val image =
                VulkanReadback.toRgbaImage(
                    bytes,
                    width,
                    height,
                    bgra = ImageBarrierPlanner.isBgraFormat(colorFormat),
                )
            return VulkanCaptureResult.Success(
                image = image,
                deviceName = backend.deviceInfo.name,
                dynamicRendering = dynamicRendering,
                colorFormat = colorFormat,
                depthFormat = depthTarget.format,
            )
        } finally {
            pipeline?.close()
            framebuffer?.close()
            renderPass?.close()
            backend.destroyBuffer(readbackBuffer)
            resources.close()
            depthTarget.close()
            colorTarget.close()
        }
    }

    /**
     * Minimal triangle through the same pipeline machinery but no scene
     * buffers: the smallest end-to-end proof (shader modules, pipeline,
     * dynamic viewport, readback) for bring-up on a new driver.
     */
    @Suppress("LongMethod")
    public fun captureTriangle(
        backend: VulkanBackend,
        width: Int = 256,
        height: Int = 256,
    ): RgbaImage {
        require(width > 0 && height > 0) { "capture extent must be positive" }
        val colorFormat = VulkanImages.supportedColorFormat(backend)
        val colorTarget = VulkanImages.createColorTarget(backend, width, height, colorFormat, "triangle-target")
        val apiVersion = backend.features.apiVersion
        val vertexShader =
            VulkanShaderModule.create(
                backend,
                ShaderStage.VERTEX,
                VulkanShaders.triangleVertex(apiVersion),
                label = "triangle-vertex",
            )
        val fragmentShader =
            VulkanShaderModule.create(
                backend,
                ShaderStage.FRAGMENT,
                VulkanShaders.triangleFragment(apiVersion),
                label = "triangle-fragment",
            )
        val layout =
            VulkanPipelineLayout.create(
                backend,
                emptyList(),
                listOf(
                    PushConstantRangeDesc(
                        stages = setOf(ShaderStage.FRAGMENT),
                        offset = 0,
                        size = VulkanShaderLayout.PUSH_CONSTANT_BYTES,
                    ),
                ),
            )
        val dynamicRendering = backend.features.dynamicRendering
        var renderPass: VulkanRenderPass? = null
        var framebuffer: VulkanFramebuffer? = null
        val readbackBuffer =
            backend.createBuffer(
                width.toLong() * height.toLong() * 4L,
                setOf(BufferUsage.TRANSFER_DST),
                MemoryKind.HOST_COHERENT,
                "triangle-readback",
            )
        try {
            if (!dynamicRendering) {
                renderPass =
                    VulkanRenderPass.create(
                        backend,
                        listOf(
                            VulkanAttachmentDesc(
                                format = colorFormat,
                                finalLayout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            ),
                        ),
                    )
                framebuffer =
                    VulkanFramebuffer.create(backend, renderPass, listOf(colorTarget.view), width, height)
            }
            val pipeline =
                VulkanPipelines.createGraphics(
                    backend = backend,
                    vertexShader = vertexShader,
                    fragmentShader = fragmentShader,
                    layout = layout,
                    config =
                        VulkanGraphicsPipelineConfig(
                            vertexLayout = null,
                            raster =
                                RasterState(
                                    cullMode = CullMode.NONE,
                                    frontFace = FrontFace.COUNTER_CLOCKWISE,
                                ),
                            depthStencil =
                                dev.ma3d.renderpbr.DepthStencilState(depthTest = false, depthWrite = false),
                            colorFormats = listOf(colorFormat),
                            depthFormat = null,
                            dynamicRendering = dynamicRendering,
                        ),
                    renderPass = renderPass,
                )
            try {
                val push = Std140Writer(VulkanShaderLayout.PUSH_CONSTANT_BYTES)
                push.putVec4(VulkanShaderLayout.PUSH_OFFSET_ALBEDO, 0.9f, 0.35f, 0.15f, 1f)
                backend.submitAndWait { commandBuffer ->
                    if (dynamicRendering) {
                        colorTarget.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        VulkanPipelines.beginDynamicRendering(
                            commandBuffer,
                            colorTarget.view,
                            VK10.VK_NULL_HANDLE,
                            width,
                            height,
                            floatArrayOf(0.05f, 0.07f, 0.10f, 1f),
                        )
                    } else {
                        colorTarget.layout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
                        renderPass!!.begin(
                            commandBuffer,
                            framebuffer!!.handle,
                            width,
                            height,
                            floatArrayOf(0.05f, 0.07f, 0.10f, 1f),
                        )
                    }
                    VulkanPipelines.setViewportAndScissor(commandBuffer, width, height)
                    pipeline.bind(commandBuffer)
                    pipeline.pushConstants(
                        commandBuffer,
                        setOf(ShaderStage.FRAGMENT),
                        0,
                        push.bytes(),
                    )
                    VK10.vkCmdDraw(commandBuffer, 3, 1, 0, 0)
                    if (dynamicRendering) {
                        VulkanPipelines.endDynamicRendering(commandBuffer)
                        colorTarget.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                    } else {
                        renderPass!!.end(commandBuffer)
                    }
                    MemoryStack.stackPush().use { stack ->
                        val region = VkBufferImageCopy.calloc(1, stack)
                        region.bufferOffset(0).bufferRowLength(0).bufferImageHeight(0)
                        region
                            .imageSubresource()
                            .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                            .mipLevel(0)
                            .baseArrayLayer(0)
                            .layerCount(1)
                        region
                            .imageOffset()
                            .x(0)
                            .y(0)
                            .z(0)
                        region
                            .imageExtent()
                            .width(width)
                            .height(height)
                            .depth(1)
                        VK10.vkCmdCopyImageToBuffer(
                            commandBuffer,
                            colorTarget.handle,
                            VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            readbackBuffer.handle,
                            region,
                        )
                    }
                }
            } finally {
                pipeline.close()
            }
            val bytes = backend.readBuffer(readbackBuffer, 0, width * height * 4)
            return VulkanReadback.toRgbaImage(
                bytes,
                width,
                height,
                bgra = ImageBarrierPlanner.isBgraFormat(colorFormat),
            )
        } finally {
            framebuffer?.close()
            renderPass?.close()
            backend.destroyBuffer(readbackBuffer)
            layout.close()
            fragmentShader.close()
            vertexShader.close()
            colorTarget.close()
        }
    }
}
