package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.renderpbr.AddressMode
import dev.ma3d.renderpbr.AttachmentDesc
import dev.ma3d.renderpbr.CullMode
import dev.ma3d.renderpbr.DepthStencilState
import dev.ma3d.renderpbr.FilterMode
import dev.ma3d.renderpbr.FramebufferHandle
import dev.ma3d.renderpbr.GpuFormat
import dev.ma3d.renderpbr.ObjectMotionState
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
import org.lwjgl.system.MemoryUtil

/*
 * Object-velocity prepass for the OpenGL path (wave 9): the GL twin
 * of VulkanVelocityPrepass. Same tracker states, same UV convention,
 * same background sentinel (reactive = 2), same MRT layout
 * (velocity RGBA16F + object id RGBA16F + depth), so the post merge
 * and the capture analysis read both backends identically.
 *
 * Creation failure (incomplete MRT FBO, shader rejection) is a
 * declared fallback via createOrNull: the GL post path keeps
 * camera-only velocity and reports why, never fakes object motion.
 */

/** Readback of one GL velocity prepass, in capture-analysis layout. */
public class GlVelocityReadback(
    public val width: Int,
    public val height: Int,
    /** RGBA16F texels, top row first (flipped from GL bottom-up). */
    public val velocityBytes: ByteArray,
    public val idBytes: ByteArray,
) {
    public fun analyze(): VelocityCaptureStats = VelocityCaptureAnalysis.analyze(velocityBytes, idBytes, width, height)
}

@Suppress("LongParameterList")
public class GlVelocityPrepass private constructor(
    private val backend: GlBackend,
    public val width: Int,
    public val height: Int,
    private val velocityTexture: TextureHandle,
    private val idTexture: TextureHandle,
    private val depthTexture: TextureHandle,
    private val sampler: SamplerHandle,
    private val renderPass: RenderPassHandle,
    private val framebuffer: FramebufferHandle,
    private val pipeline: PipelineHandle,
) : AutoCloseable {
    private var closed: Boolean = false

    public var framesRendered: Long = 0
        private set

    public var lastDrawCount: Int = 0
        private set

    /**
     * Renders the prepass for [scene] from tracker [states]
     * (objectId = instance index + 1). View-projections are GL-style
     * (camera.viewProjection). Restores the default framebuffer.
     */
    internal fun render(
        scene: PbrScene,
        states: List<ObjectMotionState>,
        currentViewProjection: Mat4,
        previousViewProjection: Mat4,
        meshBuffers: (PbrInstance) -> GpuMeshBuffers,
    ) {
        check(!closed) { "gl velocity prepass closed" }
        val byId = states.associateBy { it.objectId }
        val target = backend.framebufferObject(framebuffer)
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, target.name)
        GL11.glViewport(0, 0, width, height)
        GL11.glDisable(GlStateDiff.GL_SCISSOR_TEST)
        // Background sentinel: velocity 0, depth 1, reactive 2.
        GL20.glDrawBuffers(
            intArrayOf(GL30.GL_COLOR_ATTACHMENT0, GL30.GL_COLOR_ATTACHMENT1),
        )
        GL11.glClearColor(0f, 0f, 1f, VelocityPrepassMath.BACKGROUND_REACTIVE)
        GL11.glClearDepth(1.0)
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT or GL11.GL_DEPTH_BUFFER_BIT)
        // Attachment 1 (ids) needs its own clear value: 0 = background.
        val idClear = MemoryUtil.memAllocFloat(4)
        try {
            idClear
                .put(0, 0f)
                .put(1, 0f)
                .put(2, 0f)
                .put(3, 1f)
            GL30.glClearBufferfv(GL11.GL_COLOR, 1, idClear)
        } finally {
            MemoryUtil.memFree(idClear)
        }
        val pipelineObject = backend.pipelineObject(pipeline)
        GL20.glUseProgram(pipelineObject.program.name)
        val executor = GlCallExecutor(backend)
        GlStateDiff.diff(null, pipelineObject.state).forEach { executor.apply(it) }
        val uniforms = UniformSetter(pipelineObject.program)
        uniforms.setMat4("uCurrentViewProjection", currentViewProjection)
        uniforms.setMat4("uPreviousViewProjection", previousViewProjection)
        var draws = 0
        scene.instances.forEachIndexed { index, instance ->
            val state = byId[index + 1] ?: return@forEachIndexed
            val buffers = meshBuffers(instance)
            val vao =
                backend.vertexArrayFor(
                    pipeline,
                    listOf(buffers.vertexBuffer),
                    listOf(0L),
                    buffers.indexBuffer,
                )
            GL30.glBindVertexArray(vao)
            uniforms.setMat4("uCurrentModel", state.currentModel)
            uniforms.setMat4("uPreviousModel", state.previousModel)
            uniforms.setVec4Raw(
                "uParams",
                state.reactive,
                state.objectId.toFloat(),
                if (state.historyValid) 1f else 0f,
                0f,
            )
            GL11.glDrawElements(
                GL11.GL_TRIANGLES,
                buffers.indexCount,
                GlEnums.indexType(buffers.indexType),
                0L,
            )
            draws++
        }
        GL30.glBindVertexArray(0)
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0)
        backend.checkErrors("GlVelocityPrepass.render")
        lastDrawCount = draws
        framesRendered++
    }

    /** Binds velocity/id textures on [velocityUnit]/[idUnit] for post. */
    public fun bindTextures(
        velocityUnit: Int = VELOCITY_TEXTURE_UNIT,
        idUnit: Int = ID_TEXTURE_UNIT,
    ) {
        bindOne(velocityTexture, velocityUnit)
        bindOne(idTexture, idUnit)
        GL13.glActiveTexture(GL13.GL_TEXTURE0)
    }

    public fun unbindTextures(
        velocityUnit: Int = VELOCITY_TEXTURE_UNIT,
        idUnit: Int = ID_TEXTURE_UNIT,
    ) {
        for (unit in listOf(velocityUnit, idUnit)) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit)
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0)
            GL33.glBindSampler(unit, 0)
        }
        GL13.glActiveTexture(GL13.GL_TEXTURE0)
    }

    private fun bindOne(
        texture: TextureHandle,
        unit: Int,
    ) {
        val objectHandle = backend.textureObject(texture)
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit)
        GL11.glBindTexture(objectHandle.target, objectHandle.name)
        GL33.glBindSampler(unit, backend.samplerNameFor(sampler))
    }

    /**
     * Reads both attachments back as RGBA16F bytes, top row first,
     * matching VulkanVelocityPrepass.readback. Blocking; capture and
     * test evidence only.
     */
    public fun readback(): GlVelocityReadback {
        check(!closed) { "gl velocity prepass closed" }
        val target = backend.framebufferObject(framebuffer)
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, target.name)
        val velocity = readAttachment(GL30.GL_COLOR_ATTACHMENT0)
        val ids = readAttachment(GL30.GL_COLOR_ATTACHMENT1)
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0)
        backend.checkErrors("GlVelocityPrepass.readback")
        return GlVelocityReadback(width, height, velocity, ids)
    }

    private fun readAttachment(attachment: Int): ByteArray {
        GL11.glReadBuffer(attachment)
        val floats = MemoryUtil.memAllocFloat(width * height * 4)
        try {
            GL11.glReadPixels(0, 0, width, height, GL11.GL_RGBA, GL11.GL_FLOAT, floats)
            val bytes = ByteArray(width * height * 8)
            for (row in 0 until height) {
                // GL rows are bottom-up; captures are top-down.
                val sourceRow = height - 1 - row
                for (x in 0 until width) {
                    val source = (sourceRow * width + x) * 4
                    val texel =
                        VelocityCaptureAnalysis.encodeTexel(
                            floats.get(source),
                            floats.get(source + 1),
                            floats.get(source + 2),
                            floats.get(source + 3),
                        )
                    texel.copyInto(bytes, (row * width + x) * 8)
                }
            }
            return bytes
        } finally {
            MemoryUtil.memFree(floats)
        }
    }

    public fun describe(): String = "glVelocityPrepass ${width}x$height frames=$framesRendered draws=$lastDrawCount"

    override fun close() {
        if (closed) return
        closed = true
        backend.destroyPipeline(pipeline)
        backend.destroyFramebuffer(framebuffer)
        backend.destroyRenderPass(renderPass)
        backend.destroySampler(sampler)
        backend.destroyTexture(depthTexture)
        backend.destroyTexture(idTexture)
        backend.destroyTexture(velocityTexture)
    }

    public companion object {
        public const val VELOCITY_TEXTURE_UNIT: Int = 2
        public const val ID_TEXTURE_UNIT: Int = 3

        public fun createOrNull(
            backend: GlBackend,
            width: Int,
            height: Int,
        ): Pair<GlVelocityPrepass?, String?> =
            try {
                create(backend, width, height) to null
            } catch (failure: GlException) {
                null to "GL object-velocity prepass unavailable: ${failure.message}"
            }

        public fun create(
            backend: GlBackend,
            width: Int,
            height: Int,
        ): GlVelocityPrepass {
            require(width > 0 && height > 0) { "extent must be positive" }
            val velocityTexture =
                backend.createTexture(
                    TextureDesc(
                        width = width,
                        height = height,
                        format = GpuFormat.RGBA16_FLOAT,
                        usage = setOf(TextureUsage.SAMPLED, TextureUsage.COLOR_ATTACHMENT),
                        label = "gl-velocity",
                    ),
                )
            var idTexture: TextureHandle? = null
            var depthTexture: TextureHandle? = null
            var sampler: SamplerHandle? = null
            var renderPass: RenderPassHandle? = null
            var framebuffer: FramebufferHandle? = null
            try {
                idTexture =
                    backend.createTexture(
                        TextureDesc(
                            width = width,
                            height = height,
                            format = GpuFormat.RGBA16_FLOAT,
                            usage = setOf(TextureUsage.SAMPLED, TextureUsage.COLOR_ATTACHMENT),
                            label = "gl-velocity-id",
                        ),
                    )
                depthTexture =
                    backend.createTexture(
                        TextureDesc(
                            width = width,
                            height = height,
                            format = GpuFormat.DEPTH32_FLOAT,
                            usage = setOf(TextureUsage.DEPTH_ATTACHMENT),
                            label = "gl-velocity-depth",
                        ),
                    )
                sampler =
                    backend.createSampler(
                        SamplerDesc(
                            minFilter = FilterMode.NEAREST,
                            magFilter = FilterMode.NEAREST,
                            mipFilter = FilterMode.NEAREST,
                            addressU = AddressMode.CLAMP_TO_EDGE,
                            addressV = AddressMode.CLAMP_TO_EDGE,
                            label = "gl-velocity-sampler",
                        ),
                    )
                renderPass =
                    backend.createRenderPass(
                        RenderPassDesc(
                            attachments =
                                listOf(
                                    AttachmentDesc(GpuFormat.RGBA16_FLOAT),
                                    AttachmentDesc(GpuFormat.RGBA16_FLOAT),
                                    AttachmentDesc(GpuFormat.DEPTH32_FLOAT),
                                ),
                            label = "gl-velocity-prepass",
                        ),
                    )
                framebuffer =
                    backend.createFramebuffer(
                        renderPass,
                        listOf(velocityTexture, idTexture, depthTexture),
                        width,
                        height,
                    )
                val pipeline =
                    backend.createBuiltinPipeline(
                        BuiltinProgram.VELOCITY_PREPASS,
                        renderPass,
                        state =
                            GlPipelineState(
                                depthStencil = DepthStencilState(),
                                raster = RasterState(cullMode = CullMode.NONE),
                            ),
                    )
                return GlVelocityPrepass(
                    backend = backend,
                    width = width,
                    height = height,
                    velocityTexture = velocityTexture,
                    idTexture = idTexture,
                    depthTexture = depthTexture,
                    sampler = sampler,
                    renderPass = renderPass,
                    framebuffer = framebuffer,
                    pipeline = pipeline,
                )
            } catch (failure: Throwable) {
                framebuffer?.let { runCatching { backend.destroyFramebuffer(it) } }
                renderPass?.let { runCatching { backend.destroyRenderPass(it) } }
                sampler?.let { runCatching { backend.destroySampler(it) } }
                depthTexture?.let { runCatching { backend.destroyTexture(it) } }
                idTexture?.let { runCatching { backend.destroyTexture(it) } }
                runCatching { backend.destroyTexture(velocityTexture) }
                throw failure
            }
        }
    }
}
