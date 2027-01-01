package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.BufferDesc
import dev.ma3d.renderpbr.BufferHandle
import dev.ma3d.renderpbr.ComputePipelineDesc
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.DescriptorSetHandle
import dev.ma3d.renderpbr.DescriptorSetLayout
import dev.ma3d.renderpbr.DescriptorWrite
import dev.ma3d.renderpbr.FramebufferHandle
import dev.ma3d.renderpbr.GpuCommandBuffer
import dev.ma3d.renderpbr.GpuResourceRegistry
import dev.ma3d.renderpbr.GraphicsPipelineDesc
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.PipelineHandle
import dev.ma3d.renderpbr.PrimitiveTopology
import dev.ma3d.renderpbr.RenderPassDesc
import dev.ma3d.renderpbr.RenderPassHandle
import dev.ma3d.renderpbr.SamplerDesc
import dev.ma3d.renderpbr.SamplerHandle
import dev.ma3d.renderpbr.ShaderHandle
import dev.ma3d.renderpbr.ShaderModuleDesc
import dev.ma3d.renderpbr.TextureDesc
import dev.ma3d.renderpbr.TextureDimension
import dev.ma3d.renderpbr.TextureHandle
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL12
import org.lwjgl.opengl.GL13
import org.lwjgl.opengl.GL14
import org.lwjgl.opengl.GL15
import org.lwjgl.opengl.GL20
import org.lwjgl.opengl.GL30
import org.lwjgl.opengl.GL31
import org.lwjgl.opengl.GL32
import org.lwjgl.opengl.GL33
import org.lwjgl.opengl.GL40
import org.lwjgl.system.MemoryUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The real OpenGL backend: owns a [GlContext], creates driver objects for
 * every render-pbr descriptor, and executes recorded [GpuCommandBuffer]s by
 * mapping them to [GlCall]s (see [GlCommandMapper]) and issuing them.
 *
 * Handle discipline mirrors the CPU layer: descriptors are validated by
 * [GpuResourceRegistry] (generational handles, leak report), native objects
 * live in [NativeResourceRegistry] tables and are deleted exactly once, in
 * dependency order, on [close]. Using a destroyed handle throws naming the
 * handle instead of feeding a recycled GL name to the driver.
 */
public class GlException(
    message: String,
) : RuntimeException(message)

public class GlShaderException(
    public val stage: String,
    public val infoLog: String,
) : RuntimeException("shader compile failed ($stage): $infoLog")

internal class GlBufferObject(
    val name: Int,
    val desc: BufferDesc,
    val target: Int,
)

internal class GlTextureObject(
    val name: Int,
    val desc: TextureDesc,
    val target: Int,
)

internal class GlSamplerObject(
    val name: Int,
    val desc: SamplerDesc,
)

internal class GlShaderObject(
    val name: Int,
    val desc: ShaderModuleDesc,
)

internal class GlProgramObject(
    val name: Int,
    val reflection: GlslReflection,
) {
    val uniformLocations: MutableMap<String, Int> = mutableMapOf()

    fun uniformLocation(uniform: String): Int = uniformLocations.getOrPut(uniform) { GL20.glGetUniformLocation(name, uniform) }
}

internal class GlPipelineObject(
    val program: GlProgramObject,
    val state: GlPipelineState,
    val topology: PrimitiveTopology,
    val vertexLayout: dev.ma3d.renderpbr.VertexLayout?,
    val compute: Boolean,
    val label: String,
)

internal class GlFramebufferObject(
    val name: Int,
    val width: Int,
    val height: Int,
    val attachments: List<TextureHandle>,
    val isDefault: Boolean = false,
)

@Suppress("TooManyFunctions")
public class GlBackend private constructor(
    public val context: GlContext,
    private val ownsContext: Boolean,
) : AutoCloseable {
    public val capabilities: GlCapabilities
        get() = context.capabilities

    public val registry: GpuResourceRegistry = GpuResourceRegistry()
    public val nativeRegistry: NativeResourceRegistry = NativeResourceRegistry()
    public val frameStats: FrameStats = FrameStats()

    private val buffers: MutableMap<Long, GlBufferObject> = mutableMapOf()
    private val textures: MutableMap<Long, GlTextureObject> = mutableMapOf()
    private val samplers: MutableMap<Long, GlSamplerObject> = mutableMapOf()
    private val shaders: MutableMap<Long, GlShaderObject> = mutableMapOf()
    private val pipelines: MutableMap<Long, GlPipelineObject> = mutableMapOf()
    private val framebuffers: MutableMap<Long, GlFramebufferObject> = mutableMapOf()
    private val vaoCache: MutableMap<String, Int> = mutableMapOf()
    private val nativeHandles: MutableMap<String, NativeHandle> = mutableMapOf()
    private var frameIndex: Long = 0
    private var closed: Boolean = false

    public val isClosed: Boolean
        get() = closed

    init {
        context.makeCurrent()
        // Deterministic starting state: sRGB framebuffer writes are handled
        // in-shader (linearToSrgb), so GL_FRAMEBUFFER_SRGB stays off.
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1)
        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1)
        checkErrors("backend init")
    }

    // ------------------------------------------------------------------
    // Buffers
    // ------------------------------------------------------------------

    public fun createBuffer(
        desc: BufferDesc,
        initialData: ByteArray? = null,
    ): BufferHandle {
        checkOpen()
        context.checkCurrent("createBuffer")
        if (initialData != null) {
            require(initialData.size.toLong() <= desc.sizeBytes) {
                "initial data ${initialData.size}B exceeds buffer ${desc.sizeBytes}B"
            }
        }
        val handle = registry.createBuffer(desc)
        val name = GL15.glGenBuffers()
        val target = GlEnums.bufferTarget(desc.usage)
        // GL_ELEMENT_ARRAY_BUFFER binding is VAO state: binding a fresh
        // index buffer while a VAO is bound would silently retarget that
        // VAO's indices (observed as a Mesa crash on the next frame).
        // Always create buffers with no VAO bound.
        GL30.glBindVertexArray(0)
        GL15.glBindBuffer(target, name)
        val hint =
            GlEnums.bufferUsageHint(
                hostVisible = desc.memory != MemoryKind.DEVICE_LOCAL,
                dynamic = desc.memory == MemoryKind.HOST_VISIBLE || desc.memory == MemoryKind.HOST_COHERENT,
            )
        if (initialData != null && initialData.size.toLong() == desc.sizeBytes) {
            val direct = directBytes(initialData)
            try {
                GL15.glBufferData(target, direct, hint)
            } finally {
                MemoryUtil.memFree(direct)
            }
        } else {
            GL15.glBufferData(target, desc.sizeBytes, hint)
            if (initialData != null) {
                val direct = directBytes(initialData)
                try {
                    GL15.glBufferSubData(target, 0, direct)
                } finally {
                    MemoryUtil.memFree(direct)
                }
            }
        }
        GL15.glBindBuffer(target, 0)
        buffers[handle.handle.pack()] = GlBufferObject(name, desc, target)
        registerNative(NativeResourceKind.BUFFER, name, desc.label) { GL15.glDeleteBuffers(it) }
        checkErrors("createBuffer '${desc.label}'")
        return handle
    }

    public fun updateBuffer(
        handle: BufferHandle,
        offset: Long,
        data: ByteArray,
    ) {
        val buffer = bufferObject(handle)
        require(offset >= 0 && offset + data.size <= buffer.desc.sizeBytes) {
            "update [$offset, ${offset + data.size}) outside buffer of ${buffer.desc.sizeBytes}B"
        }
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, buffer.name)
        val direct = directBytes(data)
        try {
            GL15.glBufferSubData(GL31.GL_COPY_WRITE_BUFFER, offset, direct)
        } finally {
            MemoryUtil.memFree(direct)
        }
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, 0)
        checkErrors("updateBuffer")
    }

    public fun readBuffer(
        handle: BufferHandle,
        offset: Long,
        size: Int,
    ): ByteArray {
        val buffer = bufferObject(handle)
        require(offset >= 0 && size >= 0 && offset + size <= buffer.desc.sizeBytes) {
            "read [$offset, ${offset + size}) outside buffer of ${buffer.desc.sizeBytes}B"
        }
        val direct = MemoryUtil.memAlloc(size)
        try {
            GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, buffer.name)
            GL15.glGetBufferSubData(GL31.GL_COPY_READ_BUFFER, offset, direct)
            GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, 0)
            val out = ByteArray(size)
            direct.get(out)
            return out
        } finally {
            MemoryUtil.memFree(direct)
        }
    }

    public fun destroyBuffer(handle: BufferHandle) {
        val buffer = bufferObject(handle)
        buffers.remove(handle.handle.pack())
        invalidateVaoCache()
        unregisterNative(NativeResourceKind.BUFFER, buffer.name)
        registry.destroyBuffer(handle)
    }

    internal fun bufferObject(handle: BufferHandle): GlBufferObject {
        registry.buffer(handle)
        return buffers[handle.handle.pack()]
            ?: throw IllegalStateException("buffer handle ${handle.handle.index} has no GL object")
    }

    // ------------------------------------------------------------------
    // Textures and samplers
    // ------------------------------------------------------------------

    public fun createTexture(
        desc: TextureDesc,
        initialPixels: ByteArray? = null,
    ): TextureHandle {
        checkOpen()
        context.checkCurrent("createTexture")
        val formatInfo = GlEnums.formatInfo(desc.format)
        require(formatInfo.minGlVersion <= capabilities.version) {
            "format ${desc.format} needs GL ${formatInfo.minGlVersion}, context is ${capabilities.version}"
        }
        val handle = registry.createTexture(desc)
        val name = GL11.glGenTextures()
        val target = GlEnums.textureTarget(desc.dimension, desc.arrayLayers, desc.sampleCount)
        withTextureBound(target, name) {
            allocateTextureStorage(desc, target, formatInfo, initialPixels)
            applyDefaultTextureParameters(desc, target)
        }
        textures[handle.handle.pack()] = GlTextureObject(name, desc, target)
        registerNative(NativeResourceKind.TEXTURE, name, desc.label) { GL11.glDeleteTextures(it) }
        checkErrors("createTexture '${desc.label}'")
        return handle
    }

    private fun allocateTextureStorage(
        desc: TextureDesc,
        target: Int,
        formatInfo: GlFormatInfo,
        initialPixels: ByteArray?,
    ) {
        when (desc.dimension) {
            TextureDimension.TEXTURE_2D -> {
                if (desc.sampleCount > 1) {
                    GL32.glTexImage2DMultisample(
                        target,
                        desc.sampleCount,
                        formatInfo.internalFormat,
                        desc.width,
                        desc.height,
                        true,
                    )
                } else {
                    for (mip in 0 until desc.mipLevels) {
                        val data =
                            if (mip == 0 && initialPixels != null) directBytes(initialPixels) else null
                        try {
                            GL11.glTexImage2D(
                                target,
                                mip,
                                formatInfo.internalFormat,
                                desc.mipWidth(mip),
                                desc.mipHeight(mip),
                                0,
                                formatInfo.format,
                                formatInfo.type,
                                data,
                            )
                        } finally {
                            if (data != null) MemoryUtil.memFree(data)
                        }
                    }
                }
            }
            TextureDimension.CUBE -> {
                for (face in 0 until 6) {
                    for (mip in 0 until desc.mipLevels) {
                        GL11.glTexImage2D(
                            GL13.GL_TEXTURE_CUBE_MAP_POSITIVE_X + face,
                            mip,
                            formatInfo.internalFormat,
                            desc.mipWidth(mip),
                            desc.mipHeight(mip),
                            0,
                            formatInfo.format,
                            formatInfo.type,
                            null as ByteBuffer?,
                        )
                    }
                }
            }
            TextureDimension.TEXTURE_1D -> {
                for (mip in 0 until desc.mipLevels) {
                    GL11.glTexImage1D(
                        target,
                        mip,
                        formatInfo.internalFormat,
                        desc.mipWidth(mip),
                        0,
                        formatInfo.format,
                        formatInfo.type,
                        null as ByteBuffer?,
                    )
                }
            }
            TextureDimension.TEXTURE_3D -> {
                for (mip in 0 until desc.mipLevels) {
                    texImage3D(
                        target,
                        mip,
                        formatInfo.internalFormat,
                        desc.mipWidth(mip),
                        desc.mipHeight(mip),
                        desc.mipDepth(mip),
                        formatInfo.format,
                        formatInfo.type,
                    )
                }
            }
        }
        if (desc.mipLevels > 1 && initialPixels != null && desc.dimension == TextureDimension.TEXTURE_2D) {
            GL30.glGenerateMipmap(target)
        }
    }

    private fun applyDefaultTextureParameters(
        desc: TextureDesc,
        target: Int,
    ) {
        // Multisample textures take no sampler state; setting it is
        // GL_INVALID_ENUM.
        if (desc.sampleCount > 1) return
        val minFilter =
            if (desc.mipLevels > 1) GL11.GL_LINEAR_MIPMAP_LINEAR else GL11.GL_LINEAR
        GL11.glTexParameteri(target, GL11.GL_TEXTURE_MIN_FILTER, minFilter)
        GL11.glTexParameteri(target, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR)
        GL11.glTexParameteri(target, GL11.GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        GL11.glTexParameteri(target, GL11.GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        GL11.glTexParameteri(target, GL30.GL_TEXTURE_MAX_LEVEL, desc.mipLevels - 1)
        if (desc.format.isDepth) {
            GL11.glTexParameteri(target, GL14.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE)
        }
    }

    /** Uploads an RGBA8 image into mip 0 of a 2D texture and regenerates mips. */
    public fun uploadTextureImage(
        handle: TextureHandle,
        image: RgbaImage,
    ) {
        val texture = textureObject(handle)
        require(texture.desc.width == image.width && texture.desc.height == image.height) {
            "image ${image.width}x${image.height} does not match texture ${texture.desc.width}x${texture.desc.height}"
        }
        val formatInfo = GlEnums.formatInfo(texture.desc.format)
        withTextureBound(texture.target, texture.name) {
            // Image rows are top-first, GL texture rows bottom-first: flip so
            // UV (0,0) samples the image's bottom-left as authored.
            val direct = directBytes(image.flippedVertically().pixels)
            try {
                GL11.glTexSubImage2D(
                    texture.target,
                    0,
                    0,
                    0,
                    image.width,
                    image.height,
                    formatInfo.format,
                    formatInfo.type,
                    direct,
                )
            } finally {
                MemoryUtil.memFree(direct)
            }
            if (texture.desc.mipLevels > 1) GL30.glGenerateMipmap(texture.target)
        }
        checkErrors("uploadTextureImage")
    }

    public fun generateMipmaps(handle: TextureHandle) {
        val texture = textureObject(handle)
        withTextureBound(texture.target, texture.name) {
            GL30.glGenerateMipmap(texture.target)
        }
    }

    /**
     * Binds [name] on the active texture unit for [block], then restores
     * whatever texture that unit had bound before. Texture creation and
     * upload must never clobber a caller's binding: the PBR renderer
     * keeps the shadow atlas bound on unit 1 while lazily uploading a
     * first-frame albedo map, and unbinding to 0 there left the atlas
     * unit textureless (sampled depth 0, fully shadowed light 0) for
     * the rest of that frame only — frame 1 differed from frame 2.
     */
    private inline fun <T> withTextureBound(
        target: Int,
        name: Int,
        block: () -> T,
    ): T {
        val query = textureBindingQuery(target)
        val previous = if (query != 0) GL11.glGetInteger(query) else 0
        GL11.glBindTexture(target, name)
        try {
            return block()
        } finally {
            GL11.glBindTexture(target, previous)
        }
    }

    private fun textureBindingQuery(target: Int): Int =
        when (target) {
            GL11.GL_TEXTURE_1D -> GL11.GL_TEXTURE_BINDING_1D
            GL11.GL_TEXTURE_2D -> GL11.GL_TEXTURE_BINDING_2D
            GL12.GL_TEXTURE_3D -> GL12.GL_TEXTURE_BINDING_3D
            GL13.GL_TEXTURE_CUBE_MAP -> GL13.GL_TEXTURE_BINDING_CUBE_MAP
            GL30.GL_TEXTURE_1D_ARRAY -> GL30.GL_TEXTURE_BINDING_1D_ARRAY
            GL30.GL_TEXTURE_2D_ARRAY -> GL30.GL_TEXTURE_BINDING_2D_ARRAY
            GL32.GL_TEXTURE_2D_MULTISAMPLE -> GL32.GL_TEXTURE_BINDING_2D_MULTISAMPLE
            GL32.GL_TEXTURE_2D_MULTISAMPLE_ARRAY -> GL32.GL_TEXTURE_BINDING_2D_MULTISAMPLE_ARRAY
            GL40.GL_TEXTURE_CUBE_MAP_ARRAY -> GL40.GL_TEXTURE_BINDING_CUBE_MAP_ARRAY
            else -> 0
        }

    public fun destroyTexture(handle: TextureHandle) {
        val texture = textureObject(handle)
        textures.remove(handle.handle.pack())
        unregisterNative(NativeResourceKind.TEXTURE, texture.name)
        registry.destroyTexture(handle)
    }

    internal fun textureObject(handle: TextureHandle): GlTextureObject {
        registry.texture(handle)
        return textures[handle.handle.pack()]
            ?: throw IllegalStateException("texture handle ${handle.handle.index} has no GL object")
    }

    public fun createSampler(desc: SamplerDesc): SamplerHandle {
        checkOpen()
        context.checkCurrent("createSampler")
        val handle = registry.createSampler(desc)
        val name = GL33.glGenSamplers()
        GL33.glSamplerParameteri(
            name,
            GL11.GL_TEXTURE_MIN_FILTER,
            GlEnums.filterMode(desc.minFilter, desc.mipFilter),
        )
        GL33.glSamplerParameteri(name, GL11.GL_TEXTURE_MAG_FILTER, GlEnums.filterMode(desc.magFilter, null))
        GL33.glSamplerParameteri(name, GL11.GL_TEXTURE_WRAP_S, GlEnums.addressMode(desc.addressU))
        GL33.glSamplerParameteri(name, GL11.GL_TEXTURE_WRAP_T, GlEnums.addressMode(desc.addressV))
        GL33.glSamplerParameteri(name, GL_TEXTURE_WRAP_R, GlEnums.addressMode(desc.addressW))
        GL33.glSamplerParameterf(name, GL14.GL_TEXTURE_MIN_LOD, desc.minLod)
        GL33.glSamplerParameterf(name, GL14.GL_TEXTURE_MAX_LOD, desc.maxLod)
        if (desc.maxAnisotropy > 1f && capabilities.hasExtension("GL_EXT_texture_filter_anisotropic")) {
            GL33.glSamplerParameterf(name, GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT, desc.maxAnisotropy)
        }
        if (desc.compareOp != null) {
            GL33.glSamplerParameteri(name, GL14.GL_TEXTURE_COMPARE_MODE, GL30.GL_COMPARE_REF_TO_TEXTURE)
            GL33.glSamplerParameteri(name, GL14.GL_TEXTURE_COMPARE_FUNC, GlEnums.compareOp(desc.compareOp!!))
        }
        samplers[handle.handle.pack()] = GlSamplerObject(name, desc)
        registerNative(NativeResourceKind.SAMPLER, name, desc.label) { GL33.glDeleteSamplers(it) }
        checkErrors("createSampler")
        return handle
    }

    internal fun samplerNameFor(handle: SamplerHandle): Int =
        samplers[handle.handle.pack()]?.name
            ?: throw IllegalStateException("sampler handle ${handle.handle.index} has no GL object")

    public fun destroySampler(handle: SamplerHandle) {
        registry.sampler(handle)
        val sampler =
            samplers.remove(handle.handle.pack())
                ?: throw IllegalStateException("sampler handle ${handle.handle.index} has no GL object")
        unregisterNative(NativeResourceKind.SAMPLER, sampler.name)
        registry.destroySampler(handle)
    }

    // ------------------------------------------------------------------
    // Shaders and pipelines
    // ------------------------------------------------------------------

    public fun createShader(desc: ShaderModuleDesc): ShaderHandle {
        checkOpen()
        context.checkCurrent("createShader")
        val minVersion = GlEnums.shaderStageMinVersion(desc.stage)
        require(minVersion <= capabilities.version) {
            "shader stage ${desc.stage} needs GL $minVersion, context is ${capabilities.version}"
        }
        require(desc.glslSource.isNotBlank()) {
            "GL backend needs GLSL source; SPIR-V-only modules belong to the Vulkan path " +
                "(label '${desc.label}')"
        }
        val handle = registry.createShader(desc)
        val name = GL20.glCreateShader(GlEnums.shaderStage(desc.stage))
        GL20.glShaderSource(name, GlslPreprocessor.ensureVersion(desc.glslSource))
        GL20.glCompileShader(name)
        if (GL20.glGetShaderi(name, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            val log = GL20.glGetShaderInfoLog(name)
            GL20.glDeleteShader(name)
            registry.destroyShader(handle)
            throw GlShaderException(desc.stage.name, log)
        }
        shaders[handle.handle.pack()] = GlShaderObject(name, desc)
        registerNative(NativeResourceKind.SHADER, name, desc.label) { GL20.glDeleteShader(it) }
        return handle
    }

    public fun destroyShader(handle: ShaderHandle) {
        registry.shader(handle)
        val shader =
            shaders.remove(handle.handle.pack())
                ?: throw IllegalStateException("shader handle ${handle.handle.index} has no GL object")
        unregisterNative(NativeResourceKind.SHADER, shader.name)
        registry.destroyShader(handle)
    }

    public fun createRenderPass(desc: RenderPassDesc): RenderPassHandle {
        checkOpen()
        // GL has no render-pass object; the descriptor is validated and
        // remembered so BeginRenderPass knows what to clear.
        return registry.createRenderPass(desc)
    }

    public fun destroyRenderPass(handle: RenderPassHandle) {
        registry.destroyRenderPass(handle)
    }

    public fun createGraphicsPipeline(desc: GraphicsPipelineDesc): PipelineHandle {
        checkOpen()
        context.checkCurrent("createGraphicsPipeline")
        val handle = registry.createGraphicsPipeline(desc)
        val program = linkProgram(desc.shaders.values.toList(), desc.label)
        val pipeline =
            GlPipelineObject(
                program = program,
                state = GlPipelineState(desc.blend, desc.depthStencil, desc.raster),
                topology = desc.topology,
                vertexLayout = desc.vertexLayout,
                compute = false,
                label = desc.label,
            )
        pipelines[handle.handle.pack()] = pipeline
        registerNative(NativeResourceKind.PIPELINE, program.name, desc.label) { GL20.glDeleteProgram(it) }
        checkErrors("createGraphicsPipeline '${desc.label}'")
        return handle
    }

    public fun createComputePipeline(desc: ComputePipelineDesc): PipelineHandle {
        checkOpen()
        context.checkCurrent("createComputePipeline")
        require(capabilities.version >= GlVersion(4, 3)) {
            "compute pipelines need GL 4.3, context is ${capabilities.version}"
        }
        val handle = registry.createComputePipeline(desc)
        val program = linkProgram(listOf(desc.shader), desc.label)
        pipelines[handle.handle.pack()] =
            GlPipelineObject(
                program = program,
                state = GlPipelineState.DEFAULT,
                topology = PrimitiveTopology.TRIANGLE_LIST,
                vertexLayout = null,
                compute = true,
                label = desc.label,
            )
        registerNative(NativeResourceKind.PIPELINE, program.name, desc.label) { GL20.glDeleteProgram(it) }
        return handle
    }

    private fun linkProgram(
        shaderHandles: List<ShaderHandle>,
        label: String,
    ): GlProgramObject {
        val programName = GL20.glCreateProgram()
        var vertexSource = ""
        var fragmentSource = ""
        for (shaderHandle in shaderHandles) {
            val shader =
                shaders[shaderHandle.handle.pack()]
                    ?: throw IllegalStateException("shader handle ${shaderHandle.handle.index} has no GL object")
            GL20.glAttachShader(programName, shader.name)
            when (shader.desc.stage) {
                dev.ma3d.renderpbr.ShaderStage.VERTEX -> vertexSource = shader.desc.glslSource
                dev.ma3d.renderpbr.ShaderStage.FRAGMENT -> fragmentSource = shader.desc.glslSource
                else -> Unit
            }
        }
        GL20.glLinkProgram(programName)
        if (GL20.glGetProgrami(programName, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
            val log = GL20.glGetProgramInfoLog(programName)
            GL20.glDeleteProgram(programName)
            throw GlShaderException("link '$label'", log)
        }
        val reflection =
            if (vertexSource.isNotEmpty() || fragmentSource.isNotEmpty()) {
                GlslReflector.reflectProgram(vertexSource, fragmentSource)
            } else {
                GlslReflection(emptyList(), emptyList(), emptyList())
            }
        return GlProgramObject(programName, reflection)
    }

    public fun destroyPipeline(handle: PipelineHandle) {
        val pipeline = pipelineObject(handle)
        pipelines.remove(handle.handle.pack())
        invalidateVaoCache()
        unregisterNative(NativeResourceKind.PIPELINE, pipeline.program.name)
        registry.destroyPipeline(handle)
    }

    internal fun pipelineObject(handle: PipelineHandle): GlPipelineObject =
        pipelines[handle.handle.pack()]
            ?: throw IllegalStateException("pipeline handle ${handle.handle.index} has no GL object")

    /** Convenience: compile+link a builtin program as a pipeline. */
    public fun createBuiltinPipeline(
        program: BuiltinProgram,
        renderPass: RenderPassHandle,
        state: GlPipelineState = GlPipelineState.DEFAULT,
        topology: PrimitiveTopology = PrimitiveTopology.TRIANGLE_LIST,
    ): PipelineHandle {
        val vertex =
            createShader(
                ShaderModuleDesc(
                    stage = dev.ma3d.renderpbr.ShaderStage.VERTEX,
                    glslSource = GlslShaders.sourceFor(program, dev.ma3d.renderpbr.ShaderStage.VERTEX),
                    label = "$program-vertex",
                ),
            )
        val fragment =
            createShader(
                ShaderModuleDesc(
                    stage = dev.ma3d.renderpbr.ShaderStage.FRAGMENT,
                    glslSource = GlslShaders.sourceFor(program, dev.ma3d.renderpbr.ShaderStage.FRAGMENT),
                    label = "$program-fragment",
                ),
            )
        val layout =
            if (program == BuiltinProgram.SKY || program == BuiltinProgram.DEPTH_DEBUG) {
                null
            } else {
                VertexPacking.STANDARD_LAYOUT
            }
        return createGraphicsPipeline(
            GraphicsPipelineDesc(
                shaders =
                    mapOf(
                        dev.ma3d.renderpbr.ShaderStage.VERTEX to vertex,
                        dev.ma3d.renderpbr.ShaderStage.FRAGMENT to fragment,
                    ),
                vertexLayout = layout,
                descriptorLayouts = emptyList(),
                renderPass = renderPass,
                topology = topology,
                blend = state.blend,
                depthStencil = state.depthStencil,
                raster = state.raster,
                label = program.name.lowercase(),
            ),
        )
    }

    // ------------------------------------------------------------------
    // Framebuffers and descriptor sets
    // ------------------------------------------------------------------

    public fun createFramebuffer(
        renderPass: RenderPassHandle,
        attachments: List<TextureHandle>,
        width: Int,
        height: Int,
        layers: Int = 1,
    ): FramebufferHandle {
        checkOpen()
        context.checkCurrent("createFramebuffer")
        val handle = registry.createFramebuffer(renderPass, attachments, width, height, layers)
        val name = GL30.glGenFramebuffers()
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, name)
        val passDesc = registry.renderPass(renderPass)
        var colorIndex = 0
        val drawBuffers = mutableListOf<Int>()
        attachments.forEachIndexed { index, attachment ->
            val texture = textureObject(attachment)
            val point = GlEnums.attachmentPoint(passDesc.attachments[index].format, colorIndex)
            if (!passDesc.attachments[index].format.isDepth) {
                drawBuffers.add(point)
                colorIndex++
            }
            if (texture.desc.arrayLayers > 1 || texture.desc.dimension == TextureDimension.CUBE) {
                GL30.glFramebufferTextureLayer(GL30.GL_FRAMEBUFFER, point, texture.name, 0, 0)
            } else {
                GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, point, texture.target, texture.name, 0)
            }
        }
        if (drawBuffers.isNotEmpty()) {
            val buffer = MemoryUtil.memAllocInt(drawBuffers.size)
            try {
                drawBuffers.forEach { buffer.put(it) }
                buffer.flip()
                GL20.glDrawBuffers(buffer)
            } finally {
                MemoryUtil.memFree(buffer)
            }
        } else {
            GL11.glDrawBuffer(GL11.GL_NONE)
            GL11.glReadBuffer(GL11.GL_NONE)
        }
        val status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER)
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0)
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            GL30.glDeleteFramebuffers(name)
            registry.destroyFramebuffer(handle)
            throw GlException("framebuffer incomplete: ${GlEnums.framebufferStatusName(status)}")
        }
        framebuffers[handle.handle.pack()] = GlFramebufferObject(name, width, height, attachments)
        registerNative(NativeResourceKind.FRAMEBUFFER, name, "framebuffer") {
            GL30.glDeleteFramebuffers(it)
        }
        checkErrors("createFramebuffer")
        return handle
    }

    /** Framebuffer handle wrapping the window's default framebuffer (name 0). */
    public fun createDefaultFramebuffer(
        renderPass: RenderPassHandle,
        attachments: List<TextureHandle>,
        width: Int,
        height: Int,
    ): FramebufferHandle {
        val handle = registry.createFramebuffer(renderPass, attachments, width, height)
        framebuffers[handle.handle.pack()] =
            GlFramebufferObject(0, width, height, attachments, isDefault = true)
        return handle
    }

    public fun updateDefaultFramebufferSize(
        handle: FramebufferHandle,
        width: Int,
        height: Int,
    ) {
        val existing = framebufferObject(handle)
        require(existing.isDefault) { "only the default framebuffer can be resized in place" }
        framebuffers[handle.handle.pack()] =
            GlFramebufferObject(0, width, height, existing.attachments, isDefault = true)
    }

    public fun destroyFramebuffer(handle: FramebufferHandle) {
        val framebuffer = framebufferObject(handle)
        framebuffers.remove(handle.handle.pack())
        if (!framebuffer.isDefault) unregisterNative(NativeResourceKind.FRAMEBUFFER, framebuffer.name)
        registry.destroyFramebuffer(handle)
    }

    internal fun framebufferObject(handle: FramebufferHandle): GlFramebufferObject {
        registry.framebufferExtent(handle)
        return framebuffers[handle.handle.pack()]
            ?: throw IllegalStateException("framebuffer handle ${handle.handle.index} has no GL object")
    }

    public fun allocateDescriptorSet(layout: DescriptorSetLayout): DescriptorSetHandle {
        checkOpen()
        return registry.allocateDescriptorSet(layout)
    }

    public fun writeDescriptors(
        set: DescriptorSetHandle,
        writes: List<DescriptorWrite>,
    ) {
        registry.writeDescriptors(set, writes)
    }

    public fun freeDescriptorSet(set: DescriptorSetHandle) {
        registry.freeDescriptorSet(set)
    }

    // ------------------------------------------------------------------
    // Execution
    // ------------------------------------------------------------------

    /**
     * Maps and executes a recorded command buffer on the current context.
     * Returns the mapping (including declared unsupported commands) and
     * records a frame sample. GL errors after execution throw [GlException]
     * naming the operation, instead of surfacing three frames later.
     */
    public fun execute(
        commandBuffer: GpuCommandBuffer,
        recordStats: Boolean = true,
    ): GlMappingResult {
        checkOpen()
        context.checkCurrent("execute")
        val timer = FrameTimer()
        timer.begin()
        val mapper = GlCommandMapper(Resolver(), capabilities.version)
        val result = mapper.map(commandBuffer)
        val executor = GlCallExecutor(this)
        for (call in result.calls) {
            executor.apply(call)
        }
        checkErrors("execute '${commandBuffer.label}'")
        if (recordStats) {
            val stats = commandBuffer.stats()
            frameStats.record(
                FrameSample(
                    frameIndex = frameIndex++,
                    cpuNanos = timer.elapsedNanos(),
                    drawCalls = stats.drawCalls,
                    indexedDrawCalls = stats.indexedDrawCalls,
                    indirectDrawCalls = stats.indirectDrawCalls,
                    dispatches = stats.dispatches,
                    verticesSubmitted = stats.verticesSubmitted,
                    indicesSubmitted = stats.indicesSubmitted,
                    instancesSubmitted = stats.instancesSubmitted,
                    pipelineBinds = stats.pipelineBinds,
                    stateChanges = result.stateChanges,
                ),
            )
        }
        return result
    }

    /** Reads RGBA8 pixels from a framebuffer (top-first image rows). */
    public fun readFramebuffer(
        framebuffer: FramebufferHandle,
        width: Int,
        height: Int,
    ): RgbaImage {
        val target = framebufferObject(framebuffer)
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, target.name)
        val direct = MemoryUtil.memAlloc(width * height * 4)
        try {
            GL11.glReadPixels(0, 0, width, height, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, direct)
            checkErrors("readFramebuffer")
            val bytes = ByteArray(width * height * 4)
            direct.get(bytes)
            return RgbaImage.fromGlReadback(width, height, bytes)
        } finally {
            MemoryUtil.memFree(direct)
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, 0)
        }
    }

    public fun finish() {
        GL11.glFinish()
    }

    public fun flush() {
        GL11.glFlush()
    }

    /** Drains glGetError; throws with every pending error named. */
    public fun checkErrors(operation: String) {
        var error = GL11.glGetError()
        if (error == GL11.GL_NO_ERROR) return
        val names = mutableListOf<String>()
        while (error != GL11.GL_NO_ERROR && names.size < 16) {
            names.add(GlEnums.errorName(error))
            error = GL11.glGetError()
        }
        throw GlException("$operation produced GL errors: ${names.joinToString(", ")}")
    }

    public fun leakReport(): List<String> = registry.leakReport() + nativeRegistry.leakReport()

    override fun close() {
        if (closed) return
        closed = true
        try {
            context.makeCurrent()
            // Remaining native objects die in dependency order
            // (framebuffers, pipelines, shaders, samplers, textures,
            // buffers, VAOs); individually destroyed ones are already gone
            // from the registry, so nothing is double-deleted.
            nativeRegistry.disposeAll()
            nativeHandles.clear()
            vaoCache.clear()
            framebuffers.clear()
            pipelines.clear()
            shaders.clear()
            samplers.clear()
            textures.clear()
            buffers.clear()
        } catch (ignored: Throwable) {
            // Teardown continues to context close regardless.
        }
        if (ownsContext) context.close() else context.releaseCurrent()
    }

    private fun checkOpen() {
        check(!closed) { "GL backend already closed" }
    }

    internal fun invalidateVaoCache() {
        if (vaoCache.isEmpty()) return
        val names = vaoCache.values.toList()
        vaoCache.clear()
        names.forEach { unregisterNative(NativeResourceKind.VERTEX_ARRAY, it) }
    }

    private fun registerNative(
        kind: NativeResourceKind,
        name: Int,
        label: String,
        deleter: (Int) -> Unit,
    ) {
        nativeHandles["$kind:$name"] = nativeRegistry.create(kind, name, label, deleter)
    }

    /** Runs the registered deleter for [name] exactly once. */
    private fun unregisterNative(
        kind: NativeResourceKind,
        name: Int,
    ) {
        val handle = nativeHandles.remove("$kind:$name")
        if (handle != null && nativeRegistry.isLive(kind, handle)) {
            nativeRegistry.destroy(kind, handle)
        }
    }

    internal fun vertexArrayFor(
        pipeline: PipelineHandle?,
        vertexBuffers: List<BufferHandle>,
        vertexOffsets: List<Long>,
        indexBuffer: BufferHandle?,
    ): Int {
        if (pipeline == null || vertexBuffers.isEmpty()) return 0
        val pipelineObject = pipelineObject(pipeline)
        val layout = pipelineObject.vertexLayout ?: return 0
        val key =
            buildString {
                append(pipeline.handle.pack())
                vertexBuffers.forEachIndexed { index, buffer ->
                    append(':').append(buffer.handle.pack()).append('@').append(vertexOffsets.getOrElse(index) { 0L })
                }
                append(":idx=").append(indexBuffer?.handle?.pack() ?: -1)
            }
        vaoCache[key]?.let { return it }
        val vao = GL30.glGenVertexArrays()
        GL30.glBindVertexArray(vao)
        for (attribute in layout.attributes) {
            val bufferHandle =
                vertexBuffers.getOrNull(attribute.binding)
                    ?: throw IllegalStateException(
                        "vertex attribute ${attribute.location} needs binding ${attribute.binding}, " +
                            "only ${vertexBuffers.size} buffer(s) bound",
                    )
            val buffer = bufferObject(bufferHandle)
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, buffer.name)
            val (components, type) = GlEnums.vertexAttributeType(attribute.format)
            val offset = attribute.offsetBytes + vertexOffsets.getOrElse(attribute.binding) { 0L }
            if (type == GL11.GL_UNSIGNED_INT) {
                GL30.glVertexAttribIPointer(attribute.location, components, type, layout.stride, offset)
            } else {
                GL20.glVertexAttribPointer(
                    attribute.location,
                    components,
                    type,
                    GlEnums.vertexAttributeNormalized(attribute.format),
                    layout.stride,
                    offset,
                )
            }
            GL20.glEnableVertexAttribArray(attribute.location)
        }
        if (indexBuffer != null) {
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, bufferObject(indexBuffer).name)
        }
        GL30.glBindVertexArray(0)
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0)
        vaoCache[key] = vao
        registerNative(NativeResourceKind.VERTEX_ARRAY, vao, "vao") { GL30.glDeleteVertexArrays(it) }
        checkErrors("vertexArrayFor")
        return vao
    }

    private inner class Resolver : GlResourceResolver {
        override fun bufferName(handle: BufferHandle): Int = bufferObject(handle).name

        override fun textureName(handle: TextureHandle): Int = textureObject(handle).name

        override fun textureTarget(handle: TextureHandle): Int = textureObject(handle).target

        override fun textureExtent(handle: TextureHandle): Pair<Int, Int> {
            val desc = textureObject(handle).desc
            return desc.width to desc.height
        }

        override fun textureFormatInfo(handle: TextureHandle): GlFormatInfo = GlEnums.formatInfo(textureObject(handle).desc.format)

        override fun samplerName(handle: SamplerHandle): Int =
            samplers[handle.handle.pack()]?.name
                ?: throw IllegalStateException("sampler handle ${handle.handle.index} has no GL object")

        override fun programName(pipeline: PipelineHandle): Int = pipelineObject(pipeline).program.name

        override fun pipelineState(pipeline: PipelineHandle): GlPipelineState = pipelineObject(pipeline).state

        override fun pipelineTopology(pipeline: PipelineHandle): PrimitiveTopology = pipelineObject(pipeline).topology

        override fun isComputePipeline(pipeline: PipelineHandle): Boolean = pipelineObject(pipeline).compute

        override fun framebufferName(handle: FramebufferHandle): Int = framebufferObject(handle).name

        override fun framebufferExtent(handle: FramebufferHandle): Pair<Int, Int> {
            val framebuffer = framebufferObject(handle)
            return framebuffer.width to framebuffer.height
        }

        override fun renderPassInfo(handle: RenderPassHandle): RenderPassGlInfo {
            val desc = registry.renderPass(handle)
            return RenderPassGlInfo(
                colorAttachmentCount = desc.colorAttachments.size,
                hasDepth = desc.depthAttachment != null,
                hasStencil = desc.depthAttachment?.format?.isStencil == true,
            )
        }

        override fun descriptorBindings(set: DescriptorSetHandle): List<DescriptorGlBinding> {
            val layout = registry.descriptorSetLayout(set)
            val bindings = mutableListOf<DescriptorGlBinding>()
            for (binding in layout.bindings) {
                for (element in 0 until binding.count) {
                    val write = registry.descriptorWrite(set, binding.binding, element) ?: continue
                    bindings.add(descriptorBinding(binding.binding + element, binding.kind, write))
                }
            }
            return bindings
        }

        private fun descriptorBinding(
            slot: Int,
            kind: DescriptorKind,
            write: DescriptorWrite,
        ): DescriptorGlBinding {
            val buffer = write.buffer?.let { bufferObject(it) }
            val texture = write.texture?.let { textureObject(it) }
            val range =
                when {
                    buffer == null -> 0L
                    write.bufferRange >= 0 -> write.bufferRange
                    else -> buffer.desc.sizeBytes - write.bufferOffset
                }
            return DescriptorGlBinding(
                binding = slot,
                kind = kind,
                buffer = buffer?.name ?: 0,
                bufferOffset = write.bufferOffset,
                bufferRange = range,
                texture = texture?.name ?: 0,
                textureTarget = texture?.target ?: GL11.GL_TEXTURE_2D,
                sampler = write.sampler?.let { samplerName(it) } ?: 0,
            )
        }

        override fun vertexArrayFor(
            pipeline: PipelineHandle?,
            vertexBuffers: List<BufferHandle>,
            vertexOffsets: List<Long>,
            indexBuffer: BufferHandle?,
        ): Int = this@GlBackend.vertexArrayFor(pipeline, vertexBuffers, vertexOffsets, indexBuffer)
    }

    public companion object {
        /** Hidden-context backend for offscreen rendering; declared failure. */
        public fun createHidden(): Pair<GlBackend?, String?> {
            val attempt = GlContext.createHidden()
            val context = attempt.context ?: return null to attempt.failure
            if (!context.capabilities.meetsBaseline) {
                val version = context.capabilities.version
                context.close()
                return null to "OpenGL $version is below the 3.3 baseline"
            }
            return try {
                GlBackend(context, ownsContext = true) to null
            } catch (failure: Throwable) {
                context.close()
                null to "GL backend init failed: ${failure.message}"
            }
        }

        /** Backend over an existing window's context (present path). */
        public fun createForWindow(window: GlWindow): GlBackend = GlBackend(window.context, ownsContext = false)
    }
}

internal fun directBytes(bytes: ByteArray): ByteBuffer {
    val buffer = MemoryUtil.memAlloc(bytes.size)
    buffer.order(ByteOrder.nativeOrder())
    buffer.put(bytes)
    buffer.position(0)
    return buffer
}

internal fun directFloats(values: FloatArray): java.nio.FloatBuffer {
    val buffer = MemoryUtil.memAllocFloat(values.size)
    buffer.put(values)
    buffer.position(0)
    return buffer
}

// GL12 constants/functions referenced without importing the whole class into
// the public surface of this file's logic.
internal const val GL_CLAMP_TO_EDGE: Int = 0x812F
internal const val GL_TEXTURE_WRAP_R: Int = 0x8072
internal const val GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT: Int = 0x84FE

internal fun texImage3D(
    target: Int,
    level: Int,
    internalFormat: Int,
    width: Int,
    height: Int,
    depth: Int,
    format: Int,
    type: Int,
) {
    org.lwjgl.opengl.GL12
        .glTexImage3D(target, level, internalFormat, width, height, depth, 0, format, type, null as ByteBuffer?)
}
