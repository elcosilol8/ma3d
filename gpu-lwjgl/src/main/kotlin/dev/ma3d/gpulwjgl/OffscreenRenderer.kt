package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import dev.ma3d.render.Mesh
import dev.ma3d.renderpbr.AttachmentDesc
import dev.ma3d.renderpbr.BlendState
import dev.ma3d.renderpbr.BufferDesc
import dev.ma3d.renderpbr.BufferHandle
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.DepthStencilState
import dev.ma3d.renderpbr.FramebufferHandle
import dev.ma3d.renderpbr.GpuFormat
import dev.ma3d.renderpbr.MemoryKind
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
import org.lwjgl.system.MemoryUtil

/** Uniform uploads for one program, with location caching. */
public class UniformSetter internal constructor(
    private val program: GlProgramObject,
) {
    public fun setMat4(
        name: String,
        matrix: Mat4,
    ) {
        val location = program.uniformLocation(name)
        if (location < 0) return
        val direct = directFloats(VertexPacking.matrixColumnMajor(matrix))
        try {
            GL20.glUniformMatrix4fv(location, false, direct)
        } finally {
            MemoryUtil.memFree(direct)
        }
    }

    public fun setMat3(
        name: String,
        columnMajor: FloatArray,
    ) {
        val location = program.uniformLocation(name)
        if (location < 0) return
        val direct = directFloats(columnMajor)
        try {
            GL20.glUniformMatrix3fv(location, false, direct)
        } finally {
            MemoryUtil.memFree(direct)
        }
    }

    public fun setVec3(
        name: String,
        value: Vec3,
    ) {
        val location = program.uniformLocation(name)
        if (location >= 0) GL20.glUniform3f(location, value.x, value.y, value.z)
    }

    public fun setVec4(
        name: String,
        value: Color,
    ) {
        val location = program.uniformLocation(name)
        if (location >= 0) GL20.glUniform4f(location, value.r, value.g, value.b, value.a)
    }

    public fun setVec4Raw(
        name: String,
        x: Float,
        y: Float,
        z: Float,
        w: Float,
    ) {
        val location = program.uniformLocation(name)
        if (location >= 0) GL20.glUniform4f(location, x, y, z, w)
    }

    public fun setFloat(
        name: String,
        value: Float,
    ) {
        val location = program.uniformLocation(name)
        if (location >= 0) GL20.glUniform1f(location, value)
    }

    public fun setInt(
        name: String,
        value: Int,
    ) {
        val location = program.uniformLocation(name)
        if (location >= 0) GL20.glUniform1i(location, value)
    }

    public fun setVec3Array(
        name: String,
        values: FloatArray,
    ) {
        val location = program.uniformLocation(name)
        if (location < 0) return
        val direct = directFloats(values)
        try {
            GL20.glUniform3fv(location, direct)
        } finally {
            MemoryUtil.memFree(direct)
        }
    }

    public fun setVec4Array(
        name: String,
        values: FloatArray,
    ) {
        val location = program.uniformLocation(name)
        if (location < 0) return
        val direct = directFloats(values)
        try {
            GL20.glUniform4fv(location, direct)
        } finally {
            MemoryUtil.memFree(direct)
        }
    }
}

internal class GpuMeshBuffers(
    val mesh: Mesh,
    val vertexBuffer: BufferHandle,
    val indexBuffer: BufferHandle,
    val indexCount: Int,
    val indexType: dev.ma3d.renderpbr.IndexType,
)

/**
 * Draws a [PbrScene] into a framebuffer with the builtin PBR/sky programs.
 * Meshes and albedo textures are uploaded once and cached by identity;
 * per-frame work is uniform uploads + one indexed draw per instance.
 * Shared by the offscreen renderer (FBO + readback) and the window
 * renderer (default framebuffer + present).
 */
public class PbrGlRenderer(
    public val backend: GlBackend,
    /** Cascaded shadows for directional light 0 (wave 7). */
    public val shadowsEnabled: Boolean = true,
    public val shadowConfig: GlShadowConfig = GlShadowConfig(),
    /** Object-velocity prepass for TAA (wave 9). */
    public val velocityEnabled: Boolean = true,
) : AutoCloseable {
    private val renderPass: RenderPassHandle =
        backend.createRenderPass(
            RenderPassDesc(
                attachments =
                    listOf(
                        AttachmentDesc(GpuFormat.RGBA8_UNORM),
                        AttachmentDesc(GpuFormat.DEPTH24_STENCIL8),
                    ),
                label = "pbr-scene",
            ),
        )
    private val pbrPipeline: PipelineHandle = backend.createBuiltinPipeline(BuiltinProgram.PBR, renderPass)
    private val skyPipeline: PipelineHandle =
        backend.createBuiltinPipeline(
            BuiltinProgram.SKY,
            renderPass,
            state =
                GlPipelineState(
                    blend = BlendState.OPAQUE,
                    depthStencil = DepthStencilState(depthTest = false, depthWrite = false),
                    raster = RasterState(cullMode = dev.ma3d.renderpbr.CullMode.NONE),
                ),
        )
    private val sampler: SamplerHandle =
        backend.createSampler(
            SamplerDesc(
                minFilter = dev.ma3d.renderpbr.FilterMode.LINEAR,
                magFilter = dev.ma3d.renderpbr.FilterMode.LINEAR,
                mipFilter = dev.ma3d.renderpbr.FilterMode.LINEAR,
                maxAnisotropy = 4f,
                label = "pbr-albedo",
            ),
        )

    /** Exact GL failure when cascaded shadows fell back to unshadowed. */
    public var shadowFallbackReason: String? = null
        private set

    private val shadows: GlShadowCascades? =
        if (shadowsEnabled) {
            val (created, reason) = GlShadowCascades.createOrNull(backend, shadowConfig)
            shadowFallbackReason = reason
            if (reason != null) {
                System.err.println("ma3d GL renderer: $reason; rendering unshadowed")
            }
            created
        } else {
            null
        }

    /** True when cascaded shadows actually render. */
    public val shadowsActive: Boolean
        get() = shadows != null

    private var velocityPrepass: GlVelocityPrepass? = null
    private var velocityExtent: Pair<Int, Int>? = null
    private val velocityTracker = dev.ma3d.renderpbr.ObjectVelocityTracker()
    private var previousViewProjection: dev.ma3d.math.Mat4? = null

    /** Exact GL failure when the velocity prepass fell back. */
    public var velocityFallbackReason: String? = null
        private set

    /** True when the object-velocity prepass actually renders. */
    public val velocityActive: Boolean
        get() = velocityEnabled && velocityFallbackReason == null

    public fun velocityStatsDescribe(): String =
        velocityPrepass?.describe()
            ?: (velocityFallbackReason ?: "gl velocity prepass not created yet")

    /** Camera cut: next frame's velocity is fully reactive. */
    public fun notifyCameraCut() {
        velocityTracker.notifyCameraCut()
        previousViewProjection = null
    }

    /** Blocking velocity readback for captures/tests, or null. */
    public fun velocityReadback(): GlVelocityReadback? = velocityPrepass?.readback()

    private fun ensureVelocityPrepass(
        width: Int,
        height: Int,
    ): GlVelocityPrepass? {
        if (!velocityEnabled || velocityFallbackReason != null) return null
        val existing = velocityPrepass
        if (existing != null && velocityExtent == (width to height)) return existing
        existing?.close()
        velocityPrepass = null
        val (created, reason) = GlVelocityPrepass.createOrNull(backend, width, height)
        if (reason != null) {
            velocityFallbackReason = reason
            System.err.println("ma3d GL renderer: $reason; camera-only velocity")
            return null
        }
        velocityPrepass = created
        velocityExtent = width to height
        return created
    }

    private fun renderVelocityPrepass(
        scene: PbrScene,
        width: Int,
        height: Int,
        aspect: Float,
    ) {
        val prepass = ensureVelocityPrepass(width, height) ?: return
        val currentViewProjection = scene.camera.viewProjection(aspect)
        val poses =
            scene.instances.mapIndexed { index, instance ->
                dev.ma3d.renderpbr.ObjectPose(
                    objectId = index + 1,
                    model = instance.modelMatrix,
                    kind = instance.velocityKind,
                    reactive = instance.reactive,
                )
            }
        val states = velocityTracker.update(poses)
        prepass.render(
            scene = scene,
            states = states,
            currentViewProjection = currentViewProjection,
            previousViewProjection = previousViewProjection ?: currentViewProjection,
        ) { instance -> meshBuffers(instance.mesh) }
        previousViewProjection = currentViewProjection
    }

    private val meshCache: MutableMap<Int, GpuMeshBuffers> = mutableMapOf()
    private val textureCache: MutableMap<Int, Pair<RgbaImage, TextureHandle>> = mutableMapOf()
    private val emptyVertexArray: Int = GL30.glGenVertexArrays()
    private var closed: Boolean = false

    public val stats: FrameStats = FrameStats()
    private var frameIndex: Long = 0

    public fun sceneRenderPass(): RenderPassHandle = renderPass

    private fun meshBuffers(mesh: Mesh): GpuMeshBuffers {
        val key = System.identityHashCode(mesh)
        meshCache[key]?.let { if (it.mesh === mesh) return it }
        val packed = PackedMesh.of(mesh)
        val vertexBuffer =
            backend.createBuffer(
                BufferDesc(
                    sizeBytes = packed.vertexBytes.size.toLong(),
                    usage = setOf(BufferUsage.VERTEX),
                    memory = MemoryKind.DEVICE_LOCAL,
                    label = "mesh-vertices:${mesh.name}",
                ),
                packed.vertexBytes,
            )
        val indexBuffer =
            backend.createBuffer(
                BufferDesc(
                    sizeBytes = packed.indexBytes.size.toLong(),
                    usage = setOf(BufferUsage.INDEX),
                    memory = MemoryKind.DEVICE_LOCAL,
                    label = "mesh-indices:${mesh.name}",
                ),
                packed.indexBytes,
            )
        val buffers = GpuMeshBuffers(mesh, vertexBuffer, indexBuffer, packed.indexCount, packed.indexType)
        meshCache[key] = buffers
        return buffers
    }

    private fun albedoTexture(image: RgbaImage): TextureHandle {
        val key = System.identityHashCode(image)
        textureCache[key]?.let { if (it.first === image) return it.second }
        val handle =
            backend.createTexture(
                TextureDesc(
                    width = image.width,
                    height = image.height,
                    format = GpuFormat.RGBA8_UNORM,
                    usage = setOf(TextureUsage.SAMPLED, TextureUsage.TRANSFER_DST),
                    mipLevels = TextureDesc.maxMipLevels(image.width, image.height),
                    label = "albedo",
                ),
            )
        backend.uploadTextureImage(handle, image)
        textureCache[key] = image to handle
        return handle
    }

    /**
     * Renders [scene] into [framebuffer] at [width]x[height]. The caller
     * owns the framebuffer (offscreen FBO or window default) and present.
     */
    public fun render(
        scene: PbrScene,
        framebuffer: FramebufferHandle,
        width: Int,
        height: Int,
    ) {
        check(!closed) { "renderer already closed" }
        require(width > 0 && height > 0) { "render extent must be positive" }
        backend.context.checkCurrent("PbrGlRenderer.render")
        val timer = FrameTimer()
        timer.begin()
        val aspect = ViewportMath.aspect(width, height)
        renderVelocityPrepass(scene, width, height, aspect)
        val shadowFrame = shadows?.plan(scene, aspect, enabled = true)
        if (shadows != null && shadowFrame != null) {
            shadows.renderCascades(scene, shadowFrame) { instance -> meshBuffers(instance.mesh) }
        }
        val target = backend.framebufferObject(framebuffer)
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, target.name)
        GL11.glViewport(0, 0, width, height)
        GL11.glDisable(GlStateDiff.GL_SCISSOR_TEST)
        val clear = scene.clearColor
        GL11.glClearColor(clear.r, clear.g, clear.b, clear.a)
        GL11.glClearDepth(1.0)
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT or GL11.GL_DEPTH_BUFFER_BIT or GL11.GL_STENCIL_BUFFER_BIT)

        if (scene.drawSky) drawSky(scene)
        drawInstances(scene, aspect, timer, shadowFrame)

        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0)
        backend.checkErrors("PbrGlRenderer.render")
        stats.record(timer.finish(frameIndex++))
    }

    private fun drawSky(scene: PbrScene) {
        val pipeline = backend.pipelineObject(skyPipeline)
        GL20.glUseProgram(pipeline.program.name)
        GlStateDiff.diff(null, pipeline.state).forEach { call ->
            when (call) {
                is GlCall.Enable -> GL11.glEnable(call.capability)
                is GlCall.Disable -> GL11.glDisable(call.capability)
                is GlCall.DepthMask -> GL11.glDepthMask(call.write)
                is GlCall.ColorMask -> GL11.glColorMask(call.r, call.g, call.b, call.a)
                is GlCall.FrontFaceCall -> GL11.glFrontFace(call.mode)
                is GlCall.PolygonModeCall -> GL11.glPolygonMode(call.face, call.mode)
                is GlCall.LineWidth -> GL11.glLineWidth(call.width)
                else -> Unit
            }
        }
        val uniforms = UniformSetter(pipeline.program)
        uniforms.setVec3("uSkyColor", scene.ambient.skyColor)
        uniforms.setVec3("uGroundColor", scene.ambient.groundColor)
        uniforms.setFloat("uExposure", scene.exposure * scene.ambient.intensity)
        GL30.glBindVertexArray(emptyVertexArray)
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3)
        GL30.glBindVertexArray(0)
    }

    private fun drawInstances(
        scene: PbrScene,
        aspect: Float,
        timer: FrameTimer,
        shadowFrame: ShadowFrameData?,
    ) {
        val pipeline = backend.pipelineObject(pbrPipeline)
        GL20.glUseProgram(pipeline.program.name)
        val executor = GlCallExecutor(backend)
        GlStateDiff.diff(null, pipeline.state).forEach { executor.apply(it) }
        val uniforms = UniformSetter(pipeline.program)
        uniforms.setMat4("uView", scene.camera.viewMatrix())
        uniforms.setMat4("uProjection", scene.camera.projectionMatrix(aspect))
        uniforms.setVec3("uCameraPos", scene.camera.position)
        uniforms.setVec3Array("uLightDir", scene.packedLightDirections())
        uniforms.setVec3Array("uLightColor", scene.packedLightColors())
        uniforms.setInt("uLightCount", scene.lights.size)
        val punctual = scene.packedPunctualArrays()
        uniforms.setVec4Array("uPunctualPosRadius", punctual[0])
        uniforms.setVec4Array("uPunctualColorIntensity", punctual[1])
        uniforms.setVec4Array("uPunctualSpotDir", punctual[2])
        uniforms.setVec4Array("uPunctualParams", punctual[3])
        uniforms.setInt(
            "uPunctualCount",
            minOf(scene.punctualLightCount, PbrScene.GL_MAX_PUNCTUAL_LIGHTS),
        )
        uniforms.setVec3("uSkyColor", scene.ambient.skyColor)
        uniforms.setVec3("uGroundColor", scene.ambient.groundColor)
        uniforms.setFloat("uAmbientIntensity", scene.ambient.intensity)
        uniforms.setFloat("uExposure", scene.exposure)
        uniforms.setInt("uAlbedoMap", 0)
        // Pre-warm the lazy caches before the atlas is bound: creating a
        // mesh buffer or albedo texture mid-loop binds GL objects on the
        // active unit / unbinds the VAO, which must not interleave with
        // the bound-atlas draws (first frame rendered differently from
        // the second when the checker albedo uploaded after bindAtlas).
        for (instance in scene.instances) {
            meshBuffers(instance.mesh)
            instance.albedoMap?.let { albedoTexture(it) }
        }
        if (shadows != null && shadowFrame != null) {
            shadows.bindAtlas()
            shadows.setUniforms(uniforms, scene, shadowFrame)
        } else {
            uniforms.setInt("uShadowEnabled", 0)
        }

        for (instance in scene.instances) {
            val buffers = meshBuffers(instance.mesh)
            val vao =
                backend.vertexArrayFor(
                    pbrPipeline,
                    listOf(buffers.vertexBuffer),
                    listOf(0L),
                    buffers.indexBuffer,
                )
            GL30.glBindVertexArray(vao)
            uniforms.setMat4("uModel", instance.modelMatrix)
            uniforms.setMat3("uNormalMatrix", VertexPacking.normalMatrixColumnMajor(instance.modelMatrix))
            val material = instance.material
            uniforms.setVec4("uAlbedo", material.albedo)
            uniforms.setFloat("uMetallic", material.metallic)
            uniforms.setFloat("uRoughness", material.roughness)
            uniforms.setVec3("uEmissive", material.emissive)
            val albedoMap = instance.albedoMap
            if (albedoMap != null) {
                val texture = backend.textureObject(albedoTexture(albedoMap))
                GL13.glActiveTexture(GL13.GL_TEXTURE0)
                GL11.glBindTexture(texture.target, texture.name)
                org.lwjgl.opengl.GL33
                    .glBindSampler(0, backendSamplerName())
                uniforms.setInt("uUseAlbedoMap", 1)
                timer.onTextureBind()
            } else {
                uniforms.setInt("uUseAlbedoMap", 0)
            }
            GL11.glDrawElements(
                GL11.GL_TRIANGLES,
                buffers.indexCount,
                GlEnums.indexType(buffers.indexType),
                0L,
            )
            timer.onDrawIndexed(buffers.indexCount)
            timer.onPipelineBind()
        }
        GL30.glBindVertexArray(0)
        shadows?.unbindAtlas()
        GL13.glActiveTexture(GL13.GL_TEXTURE0)
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0)
        // Leave no sampler bound: a sampler object bound to a unit with no
        // texture crashes some drivers (Mesa llvmpipe) on the next draw,
        // even when the shader branch that samples is not taken.
        org.lwjgl.opengl.GL33
            .glBindSampler(0, 0)
    }

    private fun backendSamplerName(): Int {
        // Sampler name is resolved through a tiny descriptor-set-free path:
        // the backend exposes it via the resolver only, so keep a direct
        // lookup through reflection-free internal access.
        return backend.samplerNameFor(sampler)
    }

    override fun close() {
        if (closed) return
        closed = true
        GL30.glDeleteVertexArrays(emptyVertexArray)
        meshCache.values.forEach {
            backend.destroyBuffer(it.vertexBuffer)
            backend.destroyBuffer(it.indexBuffer)
        }
        meshCache.clear()
        textureCache.values.forEach { backend.destroyTexture(it.second) }
        textureCache.clear()
        velocityPrepass?.close()
        shadows?.close()
        backend.destroySampler(sampler)
        backend.destroyPipeline(pbrPipeline)
        backend.destroyPipeline(skyPipeline)
        backend.destroyRenderPass(renderPass)
    }
}

/**
 * Offscreen renderer: FBO with color + depth attachments (optionally MSAA
 * with a resolve blit), scene rendering, and pixel readback to [RgbaImage].
 * This is the path CI captures and golden tests use under Xvfb/llvmpipe.
 */
public class OffscreenRenderer(
    public val backend: GlBackend,
    width: Int = 640,
    height: Int = 480,
    public val sampleCount: Int = 1,
) : AutoCloseable {
    init {
        require(sampleCount in intArrayOf(1, 2, 4, 8)) { "sampleCount must be 1/2/4/8" }
    }

    private val sceneRenderer: PbrGlRenderer = PbrGlRenderer(backend)
    private var colorTexture: TextureHandle? = null
    private var depthTexture: TextureHandle? = null
    private var framebuffer: FramebufferHandle? = null
    private var resolveColorTexture: TextureHandle? = null
    private var resolveFramebuffer: FramebufferHandle? = null

    public var width: Int = 0
        private set
    public var height: Int = 0
        private set

    private var closed: Boolean = false

    // Own render passes: attachment sample counts must match the textures,
    // so the MSAA target needs a pass declaring sampleCount, the resolve
    // target one declaring 1.
    private val targetRenderPass: RenderPassHandle =
        backend.createRenderPass(
            RenderPassDesc(
                attachments =
                    listOf(
                        AttachmentDesc(GpuFormat.RGBA8_UNORM, sampleCount = sampleCount),
                        AttachmentDesc(GpuFormat.DEPTH24_STENCIL8, sampleCount = sampleCount),
                    ),
                label = "offscreen-target",
            ),
        )
    private val resolveRenderPass: RenderPassHandle =
        backend.createRenderPass(
            RenderPassDesc(
                attachments =
                    listOf(
                        AttachmentDesc(GpuFormat.RGBA8_UNORM),
                        AttachmentDesc(GpuFormat.DEPTH24_STENCIL8),
                    ),
                label = "offscreen-resolve",
            ),
        )

    init {
        resize(width, height)
    }

    /** Recreates attachments at a new size; no-op when unchanged. */
    public fun resize(
        newWidth: Int,
        newHeight: Int,
    ) {
        require(newWidth > 0 && newHeight > 0) { "offscreen extent must be positive" }
        if (newWidth == width && newHeight == height && framebuffer != null) return
        destroyTargets()
        width = newWidth
        height = newHeight
        val renderPass = targetRenderPass
        val color =
            backend.createTexture(
                TextureDesc(
                    width = newWidth,
                    height = newHeight,
                    format = GpuFormat.RGBA8_UNORM,
                    usage = setOf(TextureUsage.COLOR_ATTACHMENT, TextureUsage.SAMPLED, TextureUsage.TRANSFER_SRC),
                    sampleCount = sampleCount,
                    label = "offscreen-color",
                ),
            )
        val depth =
            backend.createTexture(
                TextureDesc(
                    width = newWidth,
                    height = newHeight,
                    format = GpuFormat.DEPTH24_STENCIL8,
                    usage = setOf(TextureUsage.DEPTH_ATTACHMENT),
                    sampleCount = sampleCount,
                    label = "offscreen-depth",
                ),
            )
        colorTexture = color
        depthTexture = depth
        framebuffer = backend.createFramebuffer(renderPass, listOf(color, depth), newWidth, newHeight)
        if (sampleCount > 1) {
            val resolveColor =
                backend.createTexture(
                    TextureDesc(
                        width = newWidth,
                        height = newHeight,
                        format = GpuFormat.RGBA8_UNORM,
                        usage = setOf(TextureUsage.COLOR_ATTACHMENT, TextureUsage.SAMPLED, TextureUsage.TRANSFER_SRC),
                        label = "offscreen-resolve-color",
                    ),
                )
            val resolveDepth =
                backend.createTexture(
                    TextureDesc(
                        width = newWidth,
                        height = newHeight,
                        format = GpuFormat.DEPTH24_STENCIL8,
                        usage = setOf(TextureUsage.DEPTH_ATTACHMENT),
                        label = "offscreen-resolve-depth",
                    ),
                )
            resolveColorTexture = resolveColor
            resolveFramebuffer =
                backend.createFramebuffer(resolveRenderPass, listOf(resolveColor, resolveDepth), newWidth, newHeight)
            // The resolve depth texture is owned by the framebuffer record;
            // keep it alive by leaking it into the backend registry until
            // close destroys framebuffers first, then textures via registry
            // leak report. Track it explicitly instead:
            resolveDepthTexture = resolveDepth
        }
    }

    private var resolveDepthTexture: TextureHandle? = null

    private fun destroyTargets() {
        resolveFramebuffer?.let { backend.destroyFramebuffer(it) }
        framebuffer?.let { backend.destroyFramebuffer(it) }
        resolveColorTexture?.let { backend.destroyTexture(it) }
        resolveDepthTexture?.let { backend.destroyTexture(it) }
        colorTexture?.let { backend.destroyTexture(it) }
        depthTexture?.let { backend.destroyTexture(it) }
        resolveFramebuffer = null
        framebuffer = null
        resolveColorTexture = null
        resolveDepthTexture = null
        colorTexture = null
        depthTexture = null
    }

    /** Renders and reads back pixels. The image is top-first. */
    public fun render(scene: PbrScene): RgbaImage {
        check(!closed) { "offscreen renderer already closed" }
        val target = framebuffer ?: error("offscreen target not created")
        sceneRenderer.render(scene, target, width, height)
        val readTarget =
            if (sampleCount > 1) {
                resolveMsaa()
                resolveFramebuffer ?: error("resolve target missing")
            } else {
                target
            }
        backend.finish()
        return backend.readFramebuffer(readTarget, width, height)
    }

    private fun resolveMsaa() {
        val src = backend.framebufferObject(framebuffer ?: error("no MSAA framebuffer"))
        val dst = backend.framebufferObject(resolveFramebuffer ?: error("no resolve framebuffer"))
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, src.name)
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, dst.name)
        GL30.glBlitFramebuffer(
            0,
            0,
            width,
            height,
            0,
            0,
            width,
            height,
            GL11.GL_COLOR_BUFFER_BIT,
            GL11.GL_NEAREST,
        )
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, 0)
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, 0)
        backend.checkErrors("MSAA resolve")
    }

    public fun stats(): FrameStatsSummary = sceneRenderer.stats.summary()

    override fun close() {
        if (closed) return
        closed = true
        destroyTargets()
        backend.destroyRenderPass(resolveRenderPass)
        backend.destroyRenderPass(targetRenderPass)
        sceneRenderer.close()
    }

    public companion object {
        /**
         * One-shot capture: hidden context + backend + renderer + PNG-ready
         * image. Returns the image, or null + declared failure reason.
         */
        public fun capture(
            scene: PbrScene,
            width: Int = 960,
            height: Int = 720,
            sampleCount: Int = 4,
        ): Pair<RgbaImage?, String?> {
            val (backend, failure) = GlBackend.createHidden()
            if (backend == null) return null to failure
            return try {
                OffscreenRenderer(backend, width, height, sampleCount).use { renderer ->
                    renderer.render(scene) to null
                }
            } catch (error: Throwable) {
                null to "offscreen capture failed: ${error.javaClass.simpleName}: ${error.message}"
            } finally {
                backend.close()
            }
        }
    }
}

/**
 * Window renderer: scene -> default framebuffer -> present, with resize
 * handling (viewport follows the framebuffer size, minimized frames are
 * skipped by the presenter).
 */
public class WindowSceneRenderer(
    public val window: GlWindow,
) : AutoCloseable {
    public val backend: GlBackend = GlBackend.createForWindow(window)
    private val sceneRenderer: PbrGlRenderer = PbrGlRenderer(backend)
    private val presenter: SwapchainPresenter = SwapchainPresenter(window)
    private var defaultFramebuffer: FramebufferHandle? = null
    private var dummyColor: TextureHandle? = null
    private var dummyDepth: TextureHandle? = null
    private var closed: Boolean = false

    init {
        // The default framebuffer needs registry attachments for validation;
        // 1x1 dummies satisfy the shape, the real target is name 0 and the
        // recorded extent is updated to the window's framebuffer size.
        val width = 1
        val height = 1
        dummyColor =
            backend.createTexture(
                TextureDesc(
                    width,
                    height,
                    GpuFormat.RGBA8_UNORM,
                    setOf(TextureUsage.COLOR_ATTACHMENT),
                    label = "window-default-color",
                ),
            )
        dummyDepth =
            backend.createTexture(
                TextureDesc(
                    width,
                    height,
                    GpuFormat.DEPTH24_STENCIL8,
                    setOf(TextureUsage.DEPTH_ATTACHMENT),
                    label = "window-default-depth",
                ),
            )
        defaultFramebuffer =
            backend.createDefaultFramebuffer(
                sceneRenderer.sceneRenderPass(),
                listOf(dummyColor!!, dummyDepth!!),
                width,
                height,
            )
        backend.updateDefaultFramebufferSize(
            defaultFramebuffer!!,
            maxOf(1, window.framebufferWidth),
            maxOf(1, window.framebufferHeight),
        )
    }

    /** Renders one frame and presents; returns the frame's input events. */
    public fun renderFrame(scene: PbrScene): List<WindowEvent> {
        check(!closed) { "window renderer already closed" }
        presenter.beginFrame()
        val width = window.framebufferWidth
        val height = window.framebufferHeight
        if (width > 0 && height > 0) {
            if (window.resizePending) {
                backend.updateDefaultFramebufferSize(defaultFramebuffer!!, width, height)
                window.acknowledgeResize()
            }
            sceneRenderer.render(scene, defaultFramebuffer!!, width, height)
        }
        return presenter.endFrame()
    }

    public fun stats(): FrameStatsSummary = presenter.summary()

    override fun close() {
        if (closed) return
        closed = true
        defaultFramebuffer?.let { backend.destroyFramebuffer(it) }
        dummyColor?.let { backend.destroyTexture(it) }
        dummyDepth?.let { backend.destroyTexture(it) }
        sceneRenderer.close()
        backend.close()
    }
}
