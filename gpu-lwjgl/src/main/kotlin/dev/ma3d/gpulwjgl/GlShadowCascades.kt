package dev.ma3d.gpulwjgl

import dev.ma3d.math.Vec3
import dev.ma3d.renderpbr.AddressMode
import dev.ma3d.renderpbr.AttachmentDesc
import dev.ma3d.renderpbr.CullMode
import dev.ma3d.renderpbr.DepthStencilState
import dev.ma3d.renderpbr.FilterMode
import dev.ma3d.renderpbr.FramebufferHandle
import dev.ma3d.renderpbr.GpuFormat
import dev.ma3d.renderpbr.PipelineHandle
import dev.ma3d.renderpbr.RasterState
import dev.ma3d.renderpbr.RenderPassDesc
import dev.ma3d.renderpbr.RenderPassHandle
import dev.ma3d.renderpbr.SamplerDesc
import dev.ma3d.renderpbr.SamplerHandle
import dev.ma3d.renderpbr.TextureDesc
import dev.ma3d.renderpbr.TextureHandle
import dev.ma3d.renderpbr.TextureUsage
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL13
import org.lwjgl.opengl.GL20
import org.lwjgl.opengl.GL30
import org.lwjgl.opengl.GL33
import kotlin.math.tan

/**
 * Cascaded shadow maps for the OpenGL path (wave 7): the GL twin of
 * the Vulkan shadow pass. Same planner ([ShadowCascadePlanner]),
 * same 4 cascades in a 2x2 depth atlas, same PCF/slope-bias/blend
 * math in the PBR fragment — so GL captures and Vulkan frames agree
 * on where shadows fall.
 *
 * The atlas is a depth-only FBO; cascades render into their atlas
 * rects (gutter included, unlike the Vulkan shader's exact-quadrant
 * approximation) with rasterizer polygon offset from
 * [ShadowBias.DEFAULT]. Creation failure (incomplete FBO, shader
 * rejection) is a declared fallback via [createOrNull]: the scene
 * renders unshadowed and the reason is reported, never faked.
 */
public data class GlShadowConfig(
    public val atlasSize: Int = 2048,
    public val cascadeCount: Int = 4,
    public val blendFraction: Float = VulkanUniformPacking.SHADOW_BLEND_FRACTION,
    public val bias: Float = VulkanUniformPacking.SHADOW_BIAS,
    public val slopeBiasScale: Float = VulkanUniformPacking.SHADOW_SLOPE_BIAS_SCALE,
) {
    init {
        require(atlasSize >= 256) { "atlasSize must be >= 256" }
        require(cascadeCount in 1..4) { "GL shadow shader supports 1..4 cascades" }
        require(blendFraction in 0f..0.5f) { "blendFraction must be in [0, 0.5]" }
    }

    public fun describe(): String = "glShadows atlas=$atlasSize cascades=$cascadeCount blend=$blendFraction bias=$bias"
}

@Suppress("LongParameterList")
public class GlShadowCascades private constructor(
    private val backend: GlBackend,
    public val config: GlShadowConfig,
    private val atlasTexture: TextureHandle,
    private val sampler: SamplerHandle,
    private val renderPass: RenderPassHandle,
    private val framebuffer: FramebufferHandle,
    private val pipeline: PipelineHandle,
) : AutoCloseable {
    private var closed: Boolean = false

    public var framesRendered: Long = 0
        private set

    /** Plans cascades for [scene] exactly like the Vulkan path. */
    public fun plan(
        scene: PbrScene,
        aspect: Float,
        enabled: Boolean,
    ): ShadowFrameData {
        val camera = scene.camera
        val planner =
            ShadowCascadePlanner(
                cascadeCount = config.cascadeCount,
                atlasSize = config.atlasSize,
            )
        val forward = (camera.target - camera.position).normalized()
        val right = forward.cross(camera.up).normalized()
        val up = right.cross(forward)
        val lightDirection =
            scene.lights.firstOrNull()?.directionToLight ?: Vec3(0.5f, 1f, 0.35f)
        val casters =
            scene.instances.map { instance ->
                val center =
                    Vec3(
                        instance.modelMatrix[0, 3],
                        instance.modelMatrix[1, 3],
                        instance.modelMatrix[2, 3],
                    )
                val radius =
                    instance.mesh.vertices.maxOfOrNull { it.position.length() } ?: 1f
                CasterBounds(center, radius * 1.5f)
            }
        val plans =
            planner.plan(
                near = camera.near,
                far = camera.far,
                cameraPosition = camera.position,
                cameraForward = forward,
                cameraRight = right,
                cameraUp = up,
                tanHalfFovY = tan(camera.fovYRadians * 0.5f),
                aspect = aspect,
                lightDirection = lightDirection,
                casters = casters,
            )
        return ShadowFrameData(
            plans = plans,
            splits = planner.splits(camera.near, camera.far),
            enabled = enabled && scene.lights.isNotEmpty(),
        )
    }

    /**
     * Renders all cascades into the atlas. [meshBuffers] resolves an
     * instance's uploaded buffers (the renderer's cache). Restores
     * the default framebuffer binding; caller rebinds its target.
     */
    internal fun renderCascades(
        scene: PbrScene,
        frame: ShadowFrameData,
        meshBuffers: (PbrInstance) -> GpuMeshBuffers,
    ) {
        check(!closed) { "gl shadow cascades closed" }
        if (!frame.enabled) return
        val target = backend.framebufferObject(framebuffer)
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, target.name)
        GL11.glViewport(0, 0, config.atlasSize, config.atlasSize)
        GL11.glDisable(GlStateDiff.GL_SCISSOR_TEST)
        GL11.glClearDepth(1.0)
        GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT)
        val pipelineObject = backend.pipelineObject(pipeline)
        GL20.glUseProgram(pipelineObject.program.name)
        val executor = GlCallExecutor(backend)
        GlStateDiff.diff(null, pipelineObject.state).forEach { executor.apply(it) }
        val uniforms = UniformSetter(pipelineObject.program)
        for (plan in frame.plans) {
            val rect = plan.atlasRect
            GL11.glViewport(rect.x, rect.y, rect.size, rect.size)
            uniforms.setMat4("uCascadeViewProjection", plan.cascade.viewProjection)
            scene.instances.forEachIndexed { index, instance ->
                if (index !in plan.casterIndices) return@forEachIndexed
                val buffers = meshBuffers(instance)
                val vao =
                    backend.vertexArrayFor(
                        pipeline,
                        listOf(buffers.vertexBuffer),
                        listOf(0L),
                        buffers.indexBuffer,
                    )
                GL30.glBindVertexArray(vao)
                uniforms.setMat4("uModel", instance.modelMatrix)
                GL11.glDrawElements(
                    GL11.GL_TRIANGLES,
                    buffers.indexCount,
                    GlEnums.indexType(buffers.indexType),
                    0L,
                )
            }
        }
        GL30.glBindVertexArray(0)
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0)
        backend.checkErrors("GlShadowCascades.renderCascades")
        framesRendered++
    }

    /**
     * Binds the atlas on [unit] for the PBR fragment. Leaves unit 0
     * active: callers bind albedo maps (and lazily create textures,
     * which bind on the active unit) after this, and none of that may
     * land on the atlas unit.
     */
    public fun bindAtlas(unit: Int = SHADOW_TEXTURE_UNIT) {
        val texture = backend.textureObject(atlasTexture)
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit)
        GL11.glBindTexture(texture.target, texture.name)
        GL33.glBindSampler(unit, backend.samplerNameFor(sampler))
        GL13.glActiveTexture(GL13.GL_TEXTURE0)
    }

    /**
     * Unbinds [unit] completely: a sampler left bound to a unit with
     * no texture crashes some drivers (Mesa llvmpipe) on the next
     * draw, the same rule the albedo unit follows.
     */
    public fun unbindAtlas(unit: Int = SHADOW_TEXTURE_UNIT) {
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit)
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0)
        GL33.glBindSampler(unit, 0)
        GL13.glActiveTexture(GL13.GL_TEXTURE0)
    }

    /** Uploads the shadow uniforms into the PBR program. */
    public fun setUniforms(
        uniforms: UniformSetter,
        scene: PbrScene,
        frame: ShadowFrameData,
    ) {
        uniforms.setInt("uShadowAtlas", SHADOW_TEXTURE_UNIT)
        uniforms.setInt("uShadowEnabled", if (frame.enabled) 1 else 0)
        uniforms.setMat4("uView", scene.camera.viewMatrix())
        for (cascade in 0 until 4) {
            val plan = frame.plans.getOrNull(cascade)
            if (plan != null) {
                uniforms.setMat4(
                    "uCascadeViewProjection[$cascade]",
                    plan.cascade.viewProjection,
                )
                val rect = plan.atlasRect
                uniforms.setVec4Raw(
                    "uCascadeUvRect[$cascade]",
                    rect.x.toFloat() / config.atlasSize,
                    rect.y.toFloat() / config.atlasSize,
                    rect.size.toFloat() / config.atlasSize,
                    rect.size.toFloat() / config.atlasSize,
                )
            }
        }
        uniforms.setVec4Raw(
            "uCascadeSplits",
            frame.splits.getOrElse(0) { scene.camera.far },
            frame.splits.getOrElse(1) { scene.camera.far },
            frame.splits.getOrElse(2) { scene.camera.far },
            frame.splits.getOrElse(3) { scene.camera.far },
        )
        uniforms.setVec4Raw(
            "uShadowParams",
            config.blendFraction,
            config.bias,
            config.slopeBiasScale,
            1f / config.atlasSize,
        )
        val normalOffset =
            frame.plans.firstOrNull()?.let { plan ->
                plan.bias.normalOffsetWorld(plan.cascade.texelWorldSize)
            } ?: 0f
        uniforms.setFloat("uShadowNormalOffset", normalOffset)
    }

    public fun describe(): String = "${config.describe()} frames=$framesRendered"

    override fun close() {
        if (closed) return
        closed = true
        backend.destroyPipeline(pipeline)
        backend.destroyFramebuffer(framebuffer)
        backend.destroyRenderPass(renderPass)
        backend.destroySampler(sampler)
        backend.destroyTexture(atlasTexture)
    }

    public companion object {
        public const val SHADOW_TEXTURE_UNIT: Int = 1

        /**
         * Creates the atlas, or null + exact GL failure. Only a
         * [GlException] becomes a fallback; anything else propagates.
         */
        public fun createOrNull(
            backend: GlBackend,
            config: GlShadowConfig = GlShadowConfig(),
        ): Pair<GlShadowCascades?, String?> =
            try {
                create(backend, config) to null
            } catch (failure: GlException) {
                null to "GL cascaded shadows unavailable: ${failure.message}"
            }

        public fun create(
            backend: GlBackend,
            config: GlShadowConfig = GlShadowConfig(),
        ): GlShadowCascades {
            val atlasTexture =
                backend.createTexture(
                    TextureDesc(
                        width = config.atlasSize,
                        height = config.atlasSize,
                        format = GpuFormat.DEPTH32_FLOAT,
                        usage = setOf(TextureUsage.SAMPLED, TextureUsage.DEPTH_ATTACHMENT),
                        label = "gl-shadow-atlas",
                    ),
                )
            var sampler: SamplerHandle? = null
            var renderPass: RenderPassHandle? = null
            var framebuffer: FramebufferHandle? = null
            try {
                sampler =
                    backend.createSampler(
                        SamplerDesc(
                            minFilter = FilterMode.NEAREST,
                            magFilter = FilterMode.NEAREST,
                            mipFilter = FilterMode.NEAREST,
                            addressU = AddressMode.CLAMP_TO_EDGE,
                            addressV = AddressMode.CLAMP_TO_EDGE,
                            label = "gl-shadow-sampler",
                        ),
                    )
                renderPass =
                    backend.createRenderPass(
                        RenderPassDesc(
                            attachments = listOf(AttachmentDesc(GpuFormat.DEPTH32_FLOAT)),
                            label = "gl-shadow-cascades",
                        ),
                    )
                framebuffer =
                    backend.createFramebuffer(
                        renderPass,
                        listOf(atlasTexture),
                        config.atlasSize,
                        config.atlasSize,
                    )
                val pipeline =
                    backend.createBuiltinPipeline(
                        BuiltinProgram.SHADOW_DEPTH,
                        renderPass,
                        state =
                            GlPipelineState(
                                depthStencil =
                                    DepthStencilState(
                                        depthBiasConstant = ShadowBias.DEFAULT.constantFactor,
                                        depthBiasSlope = ShadowBias.DEFAULT.slopeFactor,
                                    ),
                                raster = RasterState(cullMode = CullMode.BACK),
                            ),
                    )
                return GlShadowCascades(
                    backend = backend,
                    config = config,
                    atlasTexture = atlasTexture,
                    sampler = sampler,
                    renderPass = renderPass,
                    framebuffer = framebuffer,
                    pipeline = pipeline,
                )
            } catch (failure: Throwable) {
                framebuffer?.let { runCatching { backend.destroyFramebuffer(it) } }
                renderPass?.let { runCatching { backend.destroyRenderPass(it) } }
                sampler?.let { runCatching { backend.destroySampler(it) } }
                runCatching { backend.destroyTexture(atlasTexture) }
                throw failure
            }
        }
    }
}
