package dev.ma3d.renderpbr

import kotlin.math.max

/*
 * Backend-agnostic GPU resource model: the vocabulary a real Vulkan/OpenGL
 * backend, the CPU fallback executor and the trace recorders all share.
 *
 * Nothing here talks to a driver. Descriptors are validated eagerly, handles
 * are generational so use-after-destroy is detectable, and memory accounting
 * is exact, which lets the whole layer be unit-tested headless and offline.
 * A native backend only has to translate these descriptors 1:1.
 */

/** Pixel/vertex formats understood by every backend. [blockSize] > 1 for BC formats. */
public enum class GpuFormat(
    public val bytesPerBlock: Int,
    public val blockSize: Int,
    public val components: Int,
    public val isDepth: Boolean = false,
    public val isStencil: Boolean = false,
) {
    R8_UNORM(1, 1, 1),
    RG8_UNORM(2, 1, 2),
    RGBA8_UNORM(4, 1, 4),
    RGBA8_SRGB(4, 1, 4),
    BGRA8_UNORM(4, 1, 4),
    R16_FLOAT(2, 1, 1),
    RG16_FLOAT(4, 1, 2),
    RGBA16_FLOAT(8, 1, 4),
    R32_FLOAT(4, 1, 1),
    RG32_FLOAT(8, 1, 2),
    RGB32_FLOAT(12, 1, 3),
    RGBA32_FLOAT(16, 1, 4),
    R32_UINT(4, 1, 1),
    RGBA32_UINT(16, 1, 4),
    DEPTH16_UNORM(2, 1, 1, isDepth = true),
    DEPTH32_FLOAT(4, 1, 1, isDepth = true),
    DEPTH24_STENCIL8(4, 1, 2, isDepth = true, isStencil = true),
    BC1_RGBA(8, 4, 4),
    BC3_RGBA(16, 4, 4),
    BC7_RGBA(16, 4, 4),
    ;

    public val isCompressed: Boolean get() = blockSize > 1

    /** Bytes of one 2D image of [width]x[height] texels (one mip, one layer). */
    public fun imageBytes(
        width: Int,
        height: Int,
    ): Long {
        require(width > 0 && height > 0) { "image size must be positive, got ${width}x$height" }
        val blocksX = (width + blockSize - 1) / blockSize
        val blocksY = (height + blockSize - 1) / blockSize
        return blocksX.toLong() * blocksY.toLong() * bytesPerBlock
    }
}

public enum class BufferUsage { VERTEX, INDEX, UNIFORM, STORAGE, INDIRECT, TRANSFER_SRC, TRANSFER_DST }

public enum class TextureUsage { SAMPLED, STORAGE, COLOR_ATTACHMENT, DEPTH_ATTACHMENT, TRANSFER_SRC, TRANSFER_DST, INPUT_ATTACHMENT }

public enum class MemoryKind { DEVICE_LOCAL, HOST_VISIBLE, HOST_COHERENT, LAZILY_ALLOCATED }

public enum class ShaderStage { VERTEX, FRAGMENT, COMPUTE, GEOMETRY, TESSELLATION_CONTROL, TESSELLATION_EVALUATION }

public enum class DescriptorKind {
    UNIFORM_BUFFER,
    STORAGE_BUFFER,
    SAMPLED_TEXTURE,
    STORAGE_TEXTURE,
    SAMPLER,
    COMBINED_TEXTURE_SAMPLER,
    INPUT_ATTACHMENT,
}

public enum class CompareOp { NEVER, LESS, EQUAL, LESS_OR_EQUAL, GREATER, NOT_EQUAL, GREATER_OR_EQUAL, ALWAYS }

public enum class BlendFactor {
    ZERO,
    ONE,
    SRC_COLOR,
    ONE_MINUS_SRC_COLOR,
    DST_COLOR,
    ONE_MINUS_DST_COLOR,
    SRC_ALPHA,
    ONE_MINUS_SRC_ALPHA,
    DST_ALPHA,
    ONE_MINUS_DST_ALPHA,
}

public enum class BlendOp { ADD, SUBTRACT, REVERSE_SUBTRACT, MIN, MAX }

public enum class CullMode { NONE, FRONT, BACK, FRONT_AND_BACK }

public enum class FrontFace { COUNTER_CLOCKWISE, CLOCKWISE }

public enum class PolygonMode { FILL, LINE, POINT }

public enum class PrimitiveTopology { POINT_LIST, LINE_LIST, LINE_STRIP, TRIANGLE_LIST, TRIANGLE_STRIP, TRIANGLE_FAN }

public enum class FilterMode { NEAREST, LINEAR }

public enum class AddressMode { REPEAT, MIRRORED_REPEAT, CLAMP_TO_EDGE, CLAMP_TO_BORDER }

/** Layout/access state a resource is in between barriers (Vulkan-style). */
public enum class ResourceState {
    UNDEFINED,
    GENERAL,
    COLOR_ATTACHMENT,
    DEPTH_ATTACHMENT,
    DEPTH_READ_ONLY,
    SHADER_READ,
    SHADER_WRITE,
    TRANSFER_SRC,
    TRANSFER_DST,
    PRESENT,
    INDIRECT_READ,
    VERTEX_READ,
    INDEX_READ,
    UNIFORM_READ,
    ;

    public val isWrite: Boolean
        get() = this in setOf(GENERAL, COLOR_ATTACHMENT, DEPTH_ATTACHMENT, SHADER_WRITE, TRANSFER_DST)

    /** Pipeline stages that may access a resource in this state. */
    public fun stages(): Set<PipelineStage> =
        when (this) {
            UNDEFINED -> setOf(PipelineStage.TOP_OF_PIPE)
            GENERAL, SHADER_READ, SHADER_WRITE ->
                setOf(PipelineStage.VERTEX_SHADER, PipelineStage.FRAGMENT_SHADER, PipelineStage.COMPUTE_SHADER)
            COLOR_ATTACHMENT -> setOf(PipelineStage.COLOR_ATTACHMENT_OUTPUT)
            DEPTH_ATTACHMENT, DEPTH_READ_ONLY -> setOf(PipelineStage.EARLY_FRAGMENT_TESTS, PipelineStage.LATE_FRAGMENT_TESTS)
            TRANSFER_SRC, TRANSFER_DST -> setOf(PipelineStage.TRANSFER)
            PRESENT -> setOf(PipelineStage.BOTTOM_OF_PIPE)
            INDIRECT_READ -> setOf(PipelineStage.DRAW_INDIRECT)
            VERTEX_READ, INDEX_READ -> setOf(PipelineStage.VERTEX_INPUT)
            UNIFORM_READ -> setOf(PipelineStage.VERTEX_SHADER, PipelineStage.FRAGMENT_SHADER, PipelineStage.COMPUTE_SHADER)
        }
}

public enum class PipelineStage {
    TOP_OF_PIPE,
    DRAW_INDIRECT,
    VERTEX_INPUT,
    VERTEX_SHADER,
    TESSELLATION_CONTROL,
    TESSELLATION_EVALUATION,
    GEOMETRY_SHADER,
    FRAGMENT_SHADER,
    EARLY_FRAGMENT_TESTS,
    LATE_FRAGMENT_TESTS,
    COLOR_ATTACHMENT_OUTPUT,
    COMPUTE_SHADER,
    TRANSFER,
    BOTTOM_OF_PIPE,
    ALL_GRAPHICS,
    ALL_COMMANDS,
}

public enum class AccessKind {
    INDIRECT_COMMAND_READ,
    INDEX_READ,
    VERTEX_ATTRIBUTE_READ,
    UNIFORM_READ,
    INPUT_ATTACHMENT_READ,
    SHADER_READ,
    SHADER_WRITE,
    COLOR_ATTACHMENT_READ,
    COLOR_ATTACHMENT_WRITE,
    DEPTH_STENCIL_READ,
    DEPTH_STENCIL_WRITE,
    TRANSFER_READ,
    TRANSFER_WRITE,
    MEMORY_READ,
    MEMORY_WRITE,
    HOST_READ,
    HOST_WRITE,
}

/** Generational handle: [generation] changes every time the slot is recycled. */
public data class GpuHandle(
    public val index: Int,
    public val generation: Int,
) {
    init {
        require(index >= 0 && generation >= 0) { "handle fields must be >= 0" }
    }

    public fun pack(): Long = (generation.toLong() shl 32) or (index.toLong() and 0xFFFF_FFFFL)

    public companion object {
        public val INVALID: GpuHandle = GpuHandle(0, 0)

        public fun unpack(packed: Long): GpuHandle = GpuHandle((packed and 0xFFFF_FFFFL).toInt(), (packed ushr 32).toInt())
    }
}

public data class BufferHandle(
    public val handle: GpuHandle,
)

public data class TextureHandle(
    public val handle: GpuHandle,
)

public data class SamplerHandle(
    public val handle: GpuHandle,
)

public data class PipelineHandle(
    public val handle: GpuHandle,
)

public data class DescriptorSetHandle(
    public val handle: GpuHandle,
)

public data class RenderPassHandle(
    public val handle: GpuHandle,
)

public data class FramebufferHandle(
    public val handle: GpuHandle,
)

public data class ShaderHandle(
    public val handle: GpuHandle,
)

public data class BufferDesc(
    public val sizeBytes: Long,
    public val usage: Set<BufferUsage>,
    public val memory: MemoryKind = MemoryKind.DEVICE_LOCAL,
    public val label: String = "",
) {
    init {
        require(sizeBytes > 0) { "buffer size must be positive, got $sizeBytes" }
        require(usage.isNotEmpty()) { "buffer needs at least one usage" }
    }

    /** Size rounded up to [alignment] (uniform buffers typically need 256). */
    public fun alignedSize(alignment: Long): Long {
        require(alignment > 0 && (alignment and (alignment - 1)) == 0L) { "alignment must be a power of two" }
        return (sizeBytes + alignment - 1) / alignment * alignment
    }
}

public enum class TextureDimension { TEXTURE_1D, TEXTURE_2D, TEXTURE_3D, CUBE }

public data class TextureDesc(
    public val width: Int,
    public val height: Int,
    public val format: GpuFormat,
    public val usage: Set<TextureUsage>,
    public val mipLevels: Int = 1,
    public val arrayLayers: Int = 1,
    public val depth: Int = 1,
    public val dimension: TextureDimension = TextureDimension.TEXTURE_2D,
    public val sampleCount: Int = 1,
    public val label: String = "",
) {
    init {
        require(width > 0 && height > 0 && depth > 0) { "texture extent must be positive" }
        require(usage.isNotEmpty()) { "texture needs at least one usage" }
        require(arrayLayers > 0) { "arrayLayers must be positive" }
        require(sampleCount in intArrayOf(1, 2, 4, 8, 16)) { "sampleCount must be 1/2/4/8/16, got $sampleCount" }
        require(mipLevels in 1..maxMipLevels(width, height, depth)) {
            "mipLevels $mipLevels exceeds full chain ${maxMipLevels(width, height, depth)} for ${width}x${height}x$depth"
        }
        if (dimension == TextureDimension.CUBE) {
            require(width == height) { "cube faces must be square" }
            require(arrayLayers % 6 == 0) { "cube arrayLayers must be a multiple of 6" }
        }
        if (format.isDepth) {
            require(TextureUsage.DEPTH_ATTACHMENT in usage || TextureUsage.SAMPLED in usage) {
                "depth format needs DEPTH_ATTACHMENT or SAMPLED usage"
            }
        }
        if (sampleCount > 1) {
            require(TextureUsage.COLOR_ATTACHMENT in usage || TextureUsage.DEPTH_ATTACHMENT in usage) {
                "multisampled textures must be attachments"
            }
            require(mipLevels == 1) { "multisampled textures cannot have mips" }
        }
    }

    public fun mipWidth(mip: Int): Int = max(1, width shr mip)

    public fun mipHeight(mip: Int): Int = max(1, height shr mip)

    public fun mipDepth(mip: Int): Int = max(1, depth shr mip)

    /** Total bytes across the whole mip chain, all layers and MSAA samples. */
    public fun totalBytes(): Long {
        var sum = 0L
        for (mip in 0 until mipLevels) {
            sum += format.imageBytes(mipWidth(mip), mipHeight(mip)) * mipDepth(mip)
        }
        return sum * arrayLayers * sampleCount
    }

    /** Byte offset of a subresource inside a tightly packed upload staging buffer. */
    public fun subresourceOffset(
        mip: Int,
        layer: Int,
    ): Long {
        require(mip in 0 until mipLevels && layer in 0 until arrayLayers) { "subresource out of range" }
        var offset = 0L
        for (m in 0 until mip) offset += format.imageBytes(mipWidth(m), mipHeight(m)) * mipDepth(m) * arrayLayers
        offset += format.imageBytes(mipWidth(mip), mipHeight(mip)) * mipDepth(mip) * layer
        return offset
    }

    public companion object {
        public fun maxMipLevels(
            width: Int,
            height: Int,
            depth: Int = 1,
        ): Int {
            var levels = 1
            var extent = max(max(width, height), depth)
            while (extent > 1) {
                extent = extent shr 1
                levels++
            }
            return levels
        }

        public fun fullChain(
            width: Int,
            height: Int,
            format: GpuFormat,
            usage: Set<TextureUsage>,
            label: String = "",
        ): TextureDesc = TextureDesc(width, height, format, usage, mipLevels = maxMipLevels(width, height), label = label)
    }
}

public data class SamplerDesc(
    public val minFilter: FilterMode = FilterMode.LINEAR,
    public val magFilter: FilterMode = FilterMode.LINEAR,
    public val mipFilter: FilterMode = FilterMode.LINEAR,
    public val addressU: AddressMode = AddressMode.REPEAT,
    public val addressV: AddressMode = AddressMode.REPEAT,
    public val addressW: AddressMode = AddressMode.REPEAT,
    public val maxAnisotropy: Float = 1f,
    public val compareOp: CompareOp? = null,
    public val minLod: Float = 0f,
    public val maxLod: Float = 1000f,
    public val label: String = "",
) {
    init {
        require(maxAnisotropy in 1f..16f) { "maxAnisotropy must be in [1, 16]" }
        require(minLod <= maxLod) { "minLod must be <= maxLod" }
    }

    public val isShadowSampler: Boolean get() = compareOp != null
}

public data class VertexAttribute(
    public val location: Int,
    public val format: GpuFormat,
    public val offsetBytes: Int,
    public val binding: Int = 0,
) {
    init {
        require(location >= 0 && binding >= 0 && offsetBytes >= 0) { "attribute fields must be >= 0" }
        require(!format.isCompressed && !format.isDepth) { "vertex attribute format cannot be compressed/depth" }
    }

    public val sizeBytes: Int get() = format.bytesPerBlock
}

/** Interleaved vertex layout; stride/overlaps are validated once at creation. */
public class VertexLayout(
    attributes: List<VertexAttribute>,
    public val strideBytes: Int = 0,
) {
    public val attributes: List<VertexAttribute> = attributes.sortedBy { it.location }
    public val stride: Int

    init {
        require(this.attributes.isNotEmpty()) { "vertex layout needs attributes" }
        require(
            this.attributes
                .map { it.location }
                .distinct()
                .size == this.attributes.size,
        ) { "duplicate attribute location" }
        val computed = this.attributes.maxOf { it.offsetBytes + it.sizeBytes }
        stride = if (strideBytes == 0) computed else strideBytes
        require(stride >= computed) { "stride $stride smaller than attribute extent $computed" }
        val sorted = this.attributes.sortedBy { it.offsetBytes }
        for (i in 1 until sorted.size) {
            require(sorted[i].offsetBytes >= sorted[i - 1].offsetBytes + sorted[i - 1].sizeBytes) {
                "vertex attributes at locations ${sorted[i - 1].location} and ${sorted[i].location} overlap"
            }
        }
    }

    public fun attribute(location: Int): VertexAttribute? = attributes.firstOrNull { it.location == location }

    /** Canonical signature used for pipeline-cache keys and compatibility checks. */
    public fun signature(): String =
        attributes.joinToString(prefix = "v$stride[", postfix = "]") { "${it.location}:${it.format}@${it.offsetBytes}b${it.binding}" }

    public companion object {
        /** Packs attributes sequentially with natural alignment per attribute. */
        public fun packed(formats: List<GpuFormat>): VertexLayout {
            var offset = 0
            val attrs =
                formats.mapIndexed { index, format ->
                    // Natural alignment is per component (4 bytes for float formats),
                    // not per whole vector, matching tightly packed vertex streams.
                    val componentAlignment = maxOf(1, format.bytesPerBlock / format.components)
                    val aligned = (offset + componentAlignment - 1) / componentAlignment * componentAlignment
                    offset = aligned + format.bytesPerBlock
                    VertexAttribute(index, format, aligned)
                }
            return VertexLayout(attrs, offset)
        }
    }
}

public data class DescriptorBinding(
    public val binding: Int,
    public val kind: DescriptorKind,
    public val count: Int = 1,
    public val stages: Set<ShaderStage> = setOf(ShaderStage.FRAGMENT),
) {
    init {
        require(binding >= 0 && count > 0) { "binding >= 0 and count > 0 required" }
        require(stages.isNotEmpty()) { "binding needs at least one visible stage" }
    }
}

public class DescriptorSetLayout(
    bindings: List<DescriptorBinding>,
) {
    public val bindings: List<DescriptorBinding> = bindings.sortedBy { it.binding }

    init {
        require(
            this.bindings
                .map { it.binding }
                .distinct()
                .size == this.bindings.size,
        ) { "duplicate descriptor binding" }
    }

    public fun binding(index: Int): DescriptorBinding? = bindings.firstOrNull { it.binding == index }

    /** Two layouts are compatible when every binding matches in kind and count. */
    public fun compatibleWith(other: DescriptorSetLayout): Boolean =
        bindings.size == other.bindings.size &&
            bindings.zip(other.bindings).all { (a, b) -> a.binding == b.binding && a.kind == b.kind && a.count == b.count }

    public fun signature(): String = bindings.joinToString(prefix = "dsl[", postfix = "]") { "${it.binding}:${it.kind}x${it.count}" }
}

public data class BlendState(
    public val enabled: Boolean = false,
    public val srcColor: BlendFactor = BlendFactor.SRC_ALPHA,
    public val dstColor: BlendFactor = BlendFactor.ONE_MINUS_SRC_ALPHA,
    public val colorOp: BlendOp = BlendOp.ADD,
    public val srcAlpha: BlendFactor = BlendFactor.ONE,
    public val dstAlpha: BlendFactor = BlendFactor.ONE_MINUS_SRC_ALPHA,
    public val alphaOp: BlendOp = BlendOp.ADD,
    public val writeMask: Int = 0xF,
) {
    init {
        require(writeMask in 0..0xF) { "writeMask must fit in 4 bits" }
    }

    public companion object {
        public val OPAQUE: BlendState = BlendState(enabled = false)
        public val ALPHA: BlendState = BlendState(enabled = true)
        public val ADDITIVE: BlendState =
            BlendState(
                enabled = true,
                srcColor = BlendFactor.ONE,
                dstColor = BlendFactor.ONE,
                srcAlpha = BlendFactor.ONE,
                dstAlpha = BlendFactor.ONE,
            )
        public val PREMULTIPLIED: BlendState =
            BlendState(enabled = true, srcColor = BlendFactor.ONE, dstColor = BlendFactor.ONE_MINUS_SRC_ALPHA)
    }
}

public data class DepthStencilState(
    public val depthTest: Boolean = true,
    public val depthWrite: Boolean = true,
    public val depthCompare: CompareOp = CompareOp.LESS,
    public val stencilTest: Boolean = false,
    public val depthBiasConstant: Float = 0f,
    public val depthBiasSlope: Float = 0f,
)

public data class RasterState(
    public val cullMode: CullMode = CullMode.BACK,
    public val frontFace: FrontFace = FrontFace.COUNTER_CLOCKWISE,
    public val polygonMode: PolygonMode = PolygonMode.FILL,
    public val lineWidth: Float = 1f,
) {
    init {
        require(lineWidth > 0f) { "lineWidth must be positive" }
    }
}

public enum class LoadOp { LOAD, CLEAR, DONT_CARE }

public enum class StoreOp { STORE, DONT_CARE }

public data class AttachmentDesc(
    public val format: GpuFormat,
    public val loadOp: LoadOp = LoadOp.CLEAR,
    public val storeOp: StoreOp = StoreOp.STORE,
    public val initialState: ResourceState = ResourceState.UNDEFINED,
    public val finalState: ResourceState = ResourceState.PRESENT,
    public val sampleCount: Int = 1,
)

public data class SubpassDependency(
    public val srcSubpass: Int,
    public val dstSubpass: Int,
    public val srcStage: PipelineStage,
    public val dstStage: PipelineStage,
    public val srcAccess: Set<AccessKind>,
    public val dstAccess: Set<AccessKind>,
)

public class RenderPassDesc(
    attachments: List<AttachmentDesc>,
    public val subpassCount: Int = 1,
    dependencies: List<SubpassDependency> = emptyList(),
    public val label: String = "",
) {
    public val attachments: List<AttachmentDesc> = attachments.toList()
    public val dependencies: List<SubpassDependency> = dependencies.toList()

    init {
        require(this.attachments.isNotEmpty()) { "render pass needs at least one attachment" }
        require(subpassCount > 0) { "subpassCount must be positive" }
        require(this.attachments.count { it.format.isDepth } <= 1) { "at most one depth attachment" }
        for (dep in this.dependencies) {
            require(dep.srcSubpass in -1 until subpassCount && dep.dstSubpass in -1 until subpassCount) {
                "subpass dependency index out of range"
            }
            require(dep.srcSubpass != dep.dstSubpass || dep.srcSubpass >= 0) { "external dependency needs a real subpass on one side" }
        }
    }

    public val colorAttachments: List<AttachmentDesc> get() = attachments.filter { !it.format.isDepth }
    public val depthAttachment: AttachmentDesc? get() = attachments.firstOrNull { it.format.isDepth }

    /** Compatibility in the Vulkan sense: same formats/sample counts/load-store shape. */
    public fun compatibleWith(other: RenderPassDesc): Boolean =
        attachments.size == other.attachments.size &&
            attachments.zip(other.attachments).all { (a, b) -> a.format == b.format && a.sampleCount == b.sampleCount }

    public fun signature(): String =
        attachments.joinToString(prefix = "rp$subpassCount[", postfix = "]") { "${it.format}x${it.sampleCount}:${it.loadOp}/${it.storeOp}" }
}

public data class ShaderModuleDesc(
    public val stage: ShaderStage,
    public val entryPoint: String = "main",
    public val spirvWords: IntArray = IntArray(0),
    public val glslSource: String = "",
    public val label: String = "",
) {
    init {
        require(entryPoint.isNotBlank()) { "entry point must not be blank" }
        require(spirvWords.isNotEmpty() || glslSource.isNotBlank()) { "shader needs SPIR-V words or GLSL source" }
    }

    override fun equals(other: Any?): Boolean =
        other is ShaderModuleDesc &&
            stage == other.stage &&
            entryPoint == other.entryPoint &&
            spirvWords.contentEquals(other.spirvWords) &&
            glslSource == other.glslSource &&
            label == other.label

    override fun hashCode(): Int = 31 * stage.hashCode() + entryPoint.hashCode() + spirvWords.contentHashCode()
}

public class GraphicsPipelineDesc(
    public val shaders: Map<ShaderStage, ShaderHandle>,
    public val vertexLayout: VertexLayout?,
    public val descriptorLayouts: List<DescriptorSetLayout>,
    public val renderPass: RenderPassHandle,
    public val subpass: Int = 0,
    public val topology: PrimitiveTopology = PrimitiveTopology.TRIANGLE_LIST,
    public val blend: BlendState = BlendState.OPAQUE,
    public val depthStencil: DepthStencilState = DepthStencilState(),
    public val raster: RasterState = RasterState(),
    public val pushConstantBytes: Int = 0,
    public val label: String = "",
) {
    init {
        require(ShaderStage.VERTEX in shaders && ShaderStage.FRAGMENT in shaders) { "graphics pipeline needs vertex+fragment shaders" }
        require(ShaderStage.COMPUTE !in shaders) { "compute shader does not belong in a graphics pipeline" }
        require(pushConstantBytes in 0..256 && pushConstantBytes % 4 == 0) { "push constants must be 0..256 bytes, multiple of 4" }
        require(subpass >= 0) { "subpass must be >= 0" }
    }

    public fun signature(): String =
        buildString {
            append("gfx[")
            append(shaders.keys.sortedBy { it.ordinal }.joinToString(","))
            append('|').append(vertexLayout?.signature() ?: "novtx")
            append('|').append(descriptorLayouts.joinToString(",") { it.signature() })
            append('|')
                .append(topology)
                .append('|')
                .append(blend)
                .append('|')
                .append(depthStencil)
                .append('|')
                .append(raster)
            append('|').append(pushConstantBytes).append(']')
        }
}

public class ComputePipelineDesc(
    public val shader: ShaderHandle,
    public val descriptorLayouts: List<DescriptorSetLayout>,
    public val workgroupSize: Triple<Int, Int, Int> = Triple(64, 1, 1),
    public val pushConstantBytes: Int = 0,
    public val label: String = "",
) {
    init {
        require(workgroupSize.first > 0 && workgroupSize.second > 0 && workgroupSize.third > 0) { "workgroup size must be positive" }
        require(workgroupSize.first * workgroupSize.second * workgroupSize.third <= 1024) { "workgroup invocation limit is 1024" }
        require(pushConstantBytes in 0..256 && pushConstantBytes % 4 == 0) { "push constants must be 0..256 bytes, multiple of 4" }
    }

    public fun signature(): String = "cmp[${descriptorLayouts.joinToString(",") { it.signature() }}|$workgroupSize|$pushConstantBytes]"
}

/** One write into a descriptor set; exactly one of the resource fields is set. */
public data class DescriptorWrite(
    public val binding: Int,
    public val arrayElement: Int = 0,
    public val buffer: BufferHandle? = null,
    public val bufferOffset: Long = 0,
    public val bufferRange: Long = -1,
    public val texture: TextureHandle? = null,
    public val sampler: SamplerHandle? = null,
) {
    init {
        require(binding >= 0 && arrayElement >= 0) { "binding/arrayElement must be >= 0" }
        require(buffer != null || texture != null || sampler != null) { "descriptor write needs a resource" }
    }
}

public data class MemoryReport(
    public val bufferBytes: Long,
    public val textureBytes: Long,
    public val liveBuffers: Int,
    public val liveTextures: Int,
    public val budgetBytes: Long,
) {
    public val totalBytes: Long get() = bufferBytes + textureBytes
    public val overBudget: Boolean get() = budgetBytes > 0 && totalBytes > budgetBytes
    public val utilization: Float get() = if (budgetBytes > 0) totalBytes.toFloat() / budgetBytes else 0f
}

/**
 * Validating registry of every live GPU object. This is the object a native
 * backend wraps: creation returns generational handles, every lookup checks
 * liveness, and [leakReport] names whatever was never destroyed.
 */

@Suppress("TooManyFunctions")
public class GpuResourceRegistry(
    public val budgetBytes: Long = 0,
) {
    private class Slot<T>(
        var value: T?,
        var generation: Int,
    )

    private val buffers = ArrayList<Slot<BufferDesc>>()
    private val textures = ArrayList<Slot<TextureDesc>>()
    private val samplers = ArrayList<Slot<SamplerDesc>>()
    private val shaders = ArrayList<Slot<ShaderModuleDesc>>()
    private val renderPasses = ArrayList<Slot<RenderPassDesc>>()
    private val framebuffers = ArrayList<Slot<FramebufferRecord>>()
    private val graphicsPipelines = ArrayList<Slot<GraphicsPipelineDesc>>()
    private val computePipelines = ArrayList<Slot<ComputePipelineDesc>>()
    private val descriptorSets = ArrayList<Slot<DescriptorSetRecord>>()

    private class FramebufferRecord(
        val renderPass: RenderPassHandle,
        val attachments: List<TextureHandle>,
        val width: Int,
        val height: Int,
        val layers: Int,
    )

    private class DescriptorSetRecord(
        val layout: DescriptorSetLayout,
        val writes: MutableMap<Pair<Int, Int>, DescriptorWrite> = HashMap(),
    )

    private fun <T> alloc(
        slots: ArrayList<Slot<T>>,
        value: T,
    ): GpuHandle {
        val free = slots.indexOfFirst { it.value == null }
        if (free >= 0) {
            val slot = slots[free]
            slot.value = value
            slot.generation += 1
            return GpuHandle(free, slot.generation)
        }
        slots.add(Slot(value, 1))
        return GpuHandle(slots.size - 1, 1)
    }

    private fun <T> lookup(
        slots: List<Slot<T>>,
        handle: GpuHandle,
        kind: String,
    ): T {
        require(handle.index in slots.indices) { "$kind handle ${handle.index} never existed" }
        val slot = slots[handle.index]
        require(slot.value != null && slot.generation == handle.generation) {
            "$kind handle ${handle.index} is stale (gen ${handle.generation}, current ${slot.generation})"
        }
        return slot.value!!
    }

    private fun <T> release(
        slots: ArrayList<Slot<T>>,
        handle: GpuHandle,
        kind: String,
    ) {
        lookup(slots, handle, kind)
        slots[handle.index].value = null
    }

    private fun <T> isLive(
        slots: List<Slot<T>>,
        handle: GpuHandle,
    ): Boolean = handle.index in slots.indices && slots[handle.index].value != null && slots[handle.index].generation == handle.generation

    public fun createBuffer(desc: BufferDesc): BufferHandle = BufferHandle(alloc(buffers, desc))

    public fun buffer(handle: BufferHandle): BufferDesc = lookup(buffers, handle.handle, "buffer")

    public fun destroyBuffer(handle: BufferHandle): Unit = release(buffers, handle.handle, "buffer")

    public fun isLive(handle: BufferHandle): Boolean = isLive(buffers, handle.handle)

    public fun createTexture(desc: TextureDesc): TextureHandle = TextureHandle(alloc(textures, desc))

    public fun texture(handle: TextureHandle): TextureDesc = lookup(textures, handle.handle, "texture")

    public fun destroyTexture(handle: TextureHandle): Unit = release(textures, handle.handle, "texture")

    public fun isLive(handle: TextureHandle): Boolean = isLive(textures, handle.handle)

    public fun createSampler(desc: SamplerDesc): SamplerHandle = SamplerHandle(alloc(samplers, desc))

    public fun sampler(handle: SamplerHandle): SamplerDesc = lookup(samplers, handle.handle, "sampler")

    public fun destroySampler(handle: SamplerHandle): Unit = release(samplers, handle.handle, "sampler")

    public fun isLive(handle: SamplerHandle): Boolean = isLive(samplers, handle.handle)

    public fun createShader(desc: ShaderModuleDesc): ShaderHandle = ShaderHandle(alloc(shaders, desc))

    public fun shader(handle: ShaderHandle): ShaderModuleDesc = lookup(shaders, handle.handle, "shader")

    public fun destroyShader(handle: ShaderHandle): Unit = release(shaders, handle.handle, "shader")

    public fun isLive(handle: ShaderHandle): Boolean = isLive(shaders, handle.handle)

    public fun createRenderPass(desc: RenderPassDesc): RenderPassHandle = RenderPassHandle(alloc(renderPasses, desc))

    public fun renderPass(handle: RenderPassHandle): RenderPassDesc = lookup(renderPasses, handle.handle, "renderPass")

    public fun destroyRenderPass(handle: RenderPassHandle): Unit = release(renderPasses, handle.handle, "renderPass")

    public fun isLive(handle: RenderPassHandle): Boolean = isLive(renderPasses, handle.handle)

    public fun createGraphicsPipeline(desc: GraphicsPipelineDesc): PipelineHandle {
        val pass = renderPass(desc.renderPass)
        require(desc.subpass < pass.subpassCount) { "subpass ${desc.subpass} out of range" }
        for ((stage, shaderHandle) in desc.shaders) {
            require(shader(shaderHandle).stage == stage) { "shader stage mismatch for $stage" }
        }
        return PipelineHandle(alloc(graphicsPipelines, desc))
    }

    public fun createComputePipeline(desc: ComputePipelineDesc): PipelineHandle {
        require(shader(desc.shader).stage == ShaderStage.COMPUTE) { "compute pipeline needs a compute shader" }
        return PipelineHandle(alloc(computePipelines, desc))
    }

    public fun graphicsPipeline(handle: PipelineHandle): GraphicsPipelineDesc = lookup(graphicsPipelines, handle.handle, "graphicsPipeline")

    public fun computePipeline(handle: PipelineHandle): ComputePipelineDesc = lookup(computePipelines, handle.handle, "computePipeline")

    public fun isGraphicsPipeline(handle: PipelineHandle): Boolean = isLive(graphicsPipelines, handle.handle)

    public fun isComputePipeline(handle: PipelineHandle): Boolean = isLive(computePipelines, handle.handle)

    public fun destroyPipeline(handle: PipelineHandle) {
        when {
            isGraphicsPipeline(handle) -> release(graphicsPipelines, handle.handle, "graphicsPipeline")
            isComputePipeline(handle) -> release(computePipelines, handle.handle, "computePipeline")
            else -> throw IllegalArgumentException("pipeline handle ${handle.handle.index} is stale or unknown")
        }
    }

    public fun createFramebuffer(
        renderPass: RenderPassHandle,
        attachments: List<TextureHandle>,
        width: Int,
        height: Int,
        layers: Int = 1,
    ): FramebufferHandle {
        val pass = renderPass(renderPass)
        require(attachments.size == pass.attachments.size) {
            "framebuffer has ${attachments.size} attachments, render pass expects ${pass.attachments.size}"
        }
        require(width > 0 && height > 0 && layers > 0) { "framebuffer extent must be positive" }
        attachments.forEachIndexed { i, handle ->
            val desc = texture(handle)
            val expected = pass.attachments[i]
            require(desc.format == expected.format) { "attachment $i format ${desc.format} != render pass ${expected.format}" }
            require(desc.sampleCount == expected.sampleCount) { "attachment $i sample count mismatch" }
            require(desc.width >= width && desc.height >= height) { "attachment $i smaller than framebuffer extent" }
            val usage = if (desc.format.isDepth) TextureUsage.DEPTH_ATTACHMENT else TextureUsage.COLOR_ATTACHMENT
            require(usage in desc.usage) { "attachment $i lacks $usage usage" }
        }
        return FramebufferHandle(alloc(framebuffers, FramebufferRecord(renderPass, attachments.toList(), width, height, layers)))
    }

    public fun framebufferExtent(handle: FramebufferHandle): Triple<Int, Int, Int> {
        val record = lookup(framebuffers, handle.handle, "framebuffer")
        return Triple(record.width, record.height, record.layers)
    }

    public fun framebufferRenderPass(handle: FramebufferHandle): RenderPassHandle =
        lookup(framebuffers, handle.handle, "framebuffer").renderPass

    public fun framebufferAttachments(handle: FramebufferHandle): List<TextureHandle> =
        lookup(framebuffers, handle.handle, "framebuffer").attachments

    public fun destroyFramebuffer(handle: FramebufferHandle): Unit = release(framebuffers, handle.handle, "framebuffer")

    public fun isLive(handle: FramebufferHandle): Boolean = isLive(framebuffers, handle.handle)

    public fun allocateDescriptorSet(layout: DescriptorSetLayout): DescriptorSetHandle =
        DescriptorSetHandle(alloc(descriptorSets, DescriptorSetRecord(layout)))

    public fun descriptorSetLayout(handle: DescriptorSetHandle): DescriptorSetLayout =
        lookup(descriptorSets, handle.handle, "descriptorSet").layout

    public fun freeDescriptorSet(handle: DescriptorSetHandle): Unit = release(descriptorSets, handle.handle, "descriptorSet")

    public fun isLive(handle: DescriptorSetHandle): Boolean = isLive(descriptorSets, handle.handle)

    /** Validates and records descriptor writes against the set's layout. */
    public fun writeDescriptors(
        set: DescriptorSetHandle,
        writes: List<DescriptorWrite>,
    ) {
        val record = lookup(descriptorSets, set.handle, "descriptorSet")
        for (write in writes) {
            val binding =
                record.layout.binding(write.binding)
                    ?: throw IllegalArgumentException("descriptor set has no binding ${write.binding}")
            require(write.arrayElement < binding.count) { "array element ${write.arrayElement} >= count ${binding.count}" }
            when (binding.kind) {
                DescriptorKind.UNIFORM_BUFFER, DescriptorKind.STORAGE_BUFFER -> {
                    val bufferHandle = requireNotNull(write.buffer) { "binding ${write.binding} needs a buffer" }
                    val desc = buffer(bufferHandle)
                    val needed = if (binding.kind == DescriptorKind.UNIFORM_BUFFER) BufferUsage.UNIFORM else BufferUsage.STORAGE
                    require(needed in desc.usage) { "buffer for binding ${write.binding} lacks $needed usage" }
                    val range = if (write.bufferRange < 0) desc.sizeBytes - write.bufferOffset else write.bufferRange
                    require(write.bufferOffset >= 0 && range > 0 && write.bufferOffset + range <= desc.sizeBytes) {
                        "buffer range [${write.bufferOffset}, ${write.bufferOffset + range}) outside ${desc.sizeBytes} bytes"
                    }
                }
                DescriptorKind.SAMPLED_TEXTURE, DescriptorKind.INPUT_ATTACHMENT -> {
                    val tex = texture(requireNotNull(write.texture) { "binding ${write.binding} needs a texture" })
                    require(TextureUsage.SAMPLED in tex.usage || TextureUsage.INPUT_ATTACHMENT in tex.usage) {
                        "texture for binding ${write.binding} is not sampleable"
                    }
                }
                DescriptorKind.STORAGE_TEXTURE -> {
                    val tex = texture(requireNotNull(write.texture) { "binding ${write.binding} needs a texture" })
                    require(TextureUsage.STORAGE in tex.usage) { "storage texture binding ${write.binding} lacks STORAGE usage" }
                }
                DescriptorKind.SAMPLER -> sampler(requireNotNull(write.sampler) { "binding ${write.binding} needs a sampler" })
                DescriptorKind.COMBINED_TEXTURE_SAMPLER -> {
                    texture(requireNotNull(write.texture) { "binding ${write.binding} needs a texture" })
                    sampler(requireNotNull(write.sampler) { "binding ${write.binding} needs a sampler" })
                }
            }
            record.writes[write.binding to write.arrayElement] = write
        }
    }

    /** Bindings that still have unwritten array elements (would be UB on a real GPU). */
    public fun unwrittenBindings(set: DescriptorSetHandle): List<Int> {
        val record = lookup(descriptorSets, set.handle, "descriptorSet")
        return record.layout.bindings
            .filter { binding ->
                (0 until binding.count).any { element -> (binding.binding to element) !in record.writes }
            }.map { it.binding }
    }

    public fun descriptorWrite(
        set: DescriptorSetHandle,
        binding: Int,
        arrayElement: Int = 0,
    ): DescriptorWrite? = lookup(descriptorSets, set.handle, "descriptorSet").writes[binding to arrayElement]

    public fun memoryReport(): MemoryReport {
        val liveBuffers = buffers.mapNotNull { it.value }
        val liveTextures = textures.mapNotNull { it.value }
        return MemoryReport(
            bufferBytes = liveBuffers.sumOf { it.sizeBytes },
            textureBytes = liveTextures.sumOf { it.totalBytes() },
            liveBuffers = liveBuffers.size,
            liveTextures = liveTextures.size,
            budgetBytes = budgetBytes,
        )
    }

    /** Human-readable list of everything still alive; empty means no leaks. */
    public fun leakReport(): List<String> {
        val leaks = ArrayList<String>()
        buffers.forEachIndexed { i, slot -> slot.value?.let { leaks.add("buffer#$i '${it.label}' ${it.sizeBytes}B") } }
        textures.forEachIndexed { i, slot ->
            slot.value?.let { leaks.add("texture#$i '${it.label}' ${it.width}x${it.height} ${it.format}") }
        }
        samplers.forEachIndexed { i, slot -> slot.value?.let { leaks.add("sampler#$i '${it.label}'") } }
        shaders.forEachIndexed { i, slot -> slot.value?.let { leaks.add("shader#$i '${it.label}' ${it.stage}") } }
        renderPasses.forEachIndexed { i, slot -> slot.value?.let { leaks.add("renderPass#$i '${it.label}'") } }
        framebuffers.forEachIndexed { i, slot -> if (slot.value != null) leaks.add("framebuffer#$i") }
        graphicsPipelines.forEachIndexed { i, slot -> slot.value?.let { leaks.add("graphicsPipeline#$i '${it.label}'") } }
        computePipelines.forEachIndexed { i, slot -> slot.value?.let { leaks.add("computePipeline#$i '${it.label}'") } }
        descriptorSets.forEachIndexed { i, slot -> if (slot.value != null) leaks.add("descriptorSet#$i") }
        return leaks
    }
}

/** One suballocation inside a larger device-memory block. */
public data class Suballocation(
    public val id: Long,
    public val offset: Long,
    public val size: Long,
    public val alignment: Long,
)

/**
 * Best-fit free-list suballocator over one memory block, with coalescing.
 * This is the policy a Vulkan backend uses inside each VkDeviceMemory heap.
 */
public class GpuSuballocator(
    public val capacityBytes: Long,
) {
    init {
        require(capacityBytes > 0) { "capacity must be positive" }
    }

    private data class FreeBlock(
        var offset: Long,
        var size: Long,
    )

    private val freeBlocks = arrayListOf(FreeBlock(0, capacityBytes))
    private val live = HashMap<Long, Suballocation>()
    private var nextId = 1L

    public val allocatedBytes: Long get() = live.values.sumOf { it.size }
    public val freeBytes: Long get() = freeBlocks.sumOf { it.size }
    public val largestFreeBlock: Long get() = freeBlocks.maxOfOrNull { it.size } ?: 0

    /** 0 = perfectly packed, approaching 1 = free space shattered into crumbs. */
    public val fragmentation: Float
        get() = if (freeBytes == 0L) 0f else 1f - largestFreeBlock.toFloat() / freeBytes.toFloat()

    public fun allocate(
        size: Long,
        alignment: Long = 16,
    ): Suballocation? {
        require(size > 0) { "allocation size must be positive" }
        require(alignment > 0 && (alignment and (alignment - 1)) == 0L) { "alignment must be a power of two" }
        var best: FreeBlock? = null
        var bestWaste = Long.MAX_VALUE
        for (block in freeBlocks) {
            val alignedStart = (block.offset + alignment - 1) / alignment * alignment
            val waste = alignedStart - block.offset
            if (alignedStart + size <= block.offset + block.size && waste + (block.size - waste - size) < bestWaste) {
                best = block
                bestWaste = waste + (block.size - waste - size)
            }
        }
        val block = best ?: return null
        val alignedStart = (block.offset + alignment - 1) / alignment * alignment
        val end = alignedStart + size
        val blockEnd = block.offset + block.size
        freeBlocks.remove(block)
        if (alignedStart > block.offset) freeBlocks.add(FreeBlock(block.offset, alignedStart - block.offset))
        if (end < blockEnd) freeBlocks.add(FreeBlock(end, blockEnd - end))
        freeBlocks.sortBy { it.offset }
        val allocation = Suballocation(nextId++, alignedStart, size, alignment)
        live[allocation.id] = allocation
        return allocation
    }

    public fun free(allocation: Suballocation) {
        val removed = live.remove(allocation.id)
        require(removed != null && removed.offset == allocation.offset) { "unknown or double-freed allocation ${allocation.id}" }
        freeBlocks.add(FreeBlock(allocation.offset, allocation.size))
        freeBlocks.sortBy { it.offset }
        var i = 0
        while (i < freeBlocks.size - 1) {
            val a = freeBlocks[i]
            val b = freeBlocks[i + 1]
            if (a.offset + a.size == b.offset) {
                a.size += b.size
                freeBlocks.removeAt(i + 1)
            } else {
                i++
            }
        }
    }

    public fun reset() {
        live.clear()
        freeBlocks.clear()
        freeBlocks.add(FreeBlock(0, capacityBytes))
    }
}

/** A single resource-state transition with its synchronization scope. */
public data class ResourceBarrier(
    public val resource: GpuHandle,
    public val isTexture: Boolean,
    public val oldState: ResourceState,
    public val newState: ResourceState,
    public val srcStages: Set<PipelineStage>,
    public val dstStages: Set<PipelineStage>,
    public val srcAccess: Set<AccessKind>,
    public val dstAccess: Set<AccessKind>,
    public val baseMip: Int = 0,
    public val mipCount: Int = -1,
    public val baseLayer: Int = 0,
    public val layerCount: Int = -1,
) {
    public val isHazardFix: Boolean get() = oldState.isWrite || newState.isWrite
}

/**
 * Tracks the current state of every resource and emits the minimal barrier
 * for each requested transition (no barrier when already in the target state,
 * except write->write which always needs an execution/memory dependency).
 */
public class BarrierPlanner {
    private val textureStates = HashMap<GpuHandle, ResourceState>()
    private val bufferStates = HashMap<GpuHandle, ResourceState>()

    public fun textureState(handle: TextureHandle): ResourceState = textureStates[handle.handle] ?: ResourceState.UNDEFINED

    public fun bufferState(handle: BufferHandle): ResourceState = bufferStates[handle.handle] ?: ResourceState.UNDEFINED

    public fun transitionTexture(
        handle: TextureHandle,
        target: ResourceState,
        baseMip: Int = 0,
        mipCount: Int = -1,
        baseLayer: Int = 0,
        layerCount: Int = -1,
    ): ResourceBarrier? {
        val current = textureState(handle)
        textureStates[handle.handle] = target
        if (current == target && !target.isWrite) return null
        return barrier(handle.handle, true, current, target, baseMip, mipCount, baseLayer, layerCount)
    }

    public fun transitionBuffer(
        handle: BufferHandle,
        target: ResourceState,
    ): ResourceBarrier? {
        val current = bufferState(handle)
        bufferStates[handle.handle] = target
        if (current == target && !target.isWrite) return null
        return barrier(handle.handle, false, current, target, 0, -1, 0, -1)
    }

    /** Forgets all tracked states (frame boundary / device reset). */
    public fun reset() {
        textureStates.clear()
        bufferStates.clear()
    }

    private fun barrier(
        resource: GpuHandle,
        isTexture: Boolean,
        old: ResourceState,
        new: ResourceState,
        baseMip: Int,
        mipCount: Int,
        baseLayer: Int,
        layerCount: Int,
    ): ResourceBarrier =
        ResourceBarrier(
            resource = resource,
            isTexture = isTexture,
            oldState = old,
            newState = new,
            srcStages = old.stages(),
            dstStages = new.stages(),
            srcAccess = accessFor(old),
            dstAccess = accessFor(new),
            baseMip = baseMip,
            mipCount = mipCount,
            baseLayer = baseLayer,
            layerCount = layerCount,
        )

    public companion object {
        public fun accessFor(state: ResourceState): Set<AccessKind> =
            when (state) {
                ResourceState.UNDEFINED -> emptySet()
                ResourceState.GENERAL -> setOf(AccessKind.SHADER_READ, AccessKind.SHADER_WRITE)
                ResourceState.COLOR_ATTACHMENT -> setOf(AccessKind.COLOR_ATTACHMENT_READ, AccessKind.COLOR_ATTACHMENT_WRITE)
                ResourceState.DEPTH_ATTACHMENT -> setOf(AccessKind.DEPTH_STENCIL_READ, AccessKind.DEPTH_STENCIL_WRITE)
                ResourceState.DEPTH_READ_ONLY -> setOf(AccessKind.DEPTH_STENCIL_READ)
                ResourceState.SHADER_READ -> setOf(AccessKind.SHADER_READ)
                ResourceState.SHADER_WRITE -> setOf(AccessKind.SHADER_WRITE)
                ResourceState.TRANSFER_SRC -> setOf(AccessKind.TRANSFER_READ)
                ResourceState.TRANSFER_DST -> setOf(AccessKind.TRANSFER_WRITE)
                ResourceState.PRESENT -> setOf(AccessKind.MEMORY_READ)
                ResourceState.INDIRECT_READ -> setOf(AccessKind.INDIRECT_COMMAND_READ)
                ResourceState.VERTEX_READ -> setOf(AccessKind.VERTEX_ATTRIBUTE_READ)
                ResourceState.INDEX_READ -> setOf(AccessKind.INDEX_READ)
                ResourceState.UNIFORM_READ -> setOf(AccessKind.UNIFORM_READ)
            }
    }
}

/** Timeline semaphore model: monotonic counter with wait/signal semantics. */
public class TimelineSemaphore(
    initialValue: Long = 0,
) {
    public var value: Long = initialValue
        private set

    private val waiters = ArrayList<Pair<Long, String>>()

    public fun signal(newValue: Long) {
        require(newValue > value) { "timeline semaphore must increase: $value -> $newValue" }
        value = newValue
        waiters.removeAll { it.first <= value }
    }

    /** True when [target] is already reached; otherwise records a pending wait. */
    public fun waitFor(
        target: Long,
        label: String = "",
    ): Boolean {
        if (value >= target) return true
        waiters.add(target to label)
        return false
    }

    public val pendingWaits: List<Pair<Long, String>> get() = waiters.toList()
}
