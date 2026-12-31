package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.AddressMode
import dev.ma3d.renderpbr.BlendFactor
import dev.ma3d.renderpbr.BlendOp
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.CompareOp
import dev.ma3d.renderpbr.CullMode
import dev.ma3d.renderpbr.FilterMode
import dev.ma3d.renderpbr.FrontFace
import dev.ma3d.renderpbr.GpuFormat
import dev.ma3d.renderpbr.IndexType
import dev.ma3d.renderpbr.PolygonMode
import dev.ma3d.renderpbr.PrimitiveTopology
import dev.ma3d.renderpbr.ShaderStage
import dev.ma3d.renderpbr.TextureDimension
import org.lwjgl.opengl.EXTTextureCompressionS3TC
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL12
import org.lwjgl.opengl.GL13
import org.lwjgl.opengl.GL14
import org.lwjgl.opengl.GL15
import org.lwjgl.opengl.GL20
import org.lwjgl.opengl.GL21
import org.lwjgl.opengl.GL30
import org.lwjgl.opengl.GL31
import org.lwjgl.opengl.GL32
import org.lwjgl.opengl.GL42
import org.lwjgl.opengl.GL43

/**
 * Translation table from the backend-agnostic render-pbr vocabulary to
 * OpenGL 3.3 core constants. Every function is pure (constants only, no
 * driver call), so the whole table is unit-tested headless and a wrong
 * constant fails a test instead of corrupting a frame on a real GPU.
 *
 * Where GL 3.3 has no equivalent (BC7 needs GL 4.2/BPTC, storage buffers
 * need 4.3) the mapping says so explicitly via [GlFormatSupport] instead
 * of silently substituting something else.
 */
public data class GlFormatInfo(
    public val internalFormat: Int,
    public val format: Int,
    public val type: Int,
    public val minGlVersion: GlVersion,
    public val compressed: Boolean = false,
)

public data class GlVersion(
    public val major: Int,
    public val minor: Int,
) : Comparable<GlVersion> {
    init {
        require(major >= 0 && minor >= 0) { "version fields must be >= 0" }
    }

    override fun compareTo(other: GlVersion): Int = if (major != other.major) major - other.major else minor - other.minor

    override fun toString(): String = "$major.$minor"

    public companion object {
        public val GL_3_3: GlVersion = GlVersion(3, 3)

        /** Parses the leading "4.6" / "3.3" of a GL_VERSION string. */
        public fun parse(versionString: String?): GlVersion? {
            if (versionString.isNullOrBlank()) return null
            val match = Regex("""^(\d+)\.(\d+)""").find(versionString.trim()) ?: return null
            return GlVersion(match.groupValues[1].toInt(), match.groupValues[2].toInt())
        }
    }
}

public object GlEnums {
    public fun formatInfo(format: GpuFormat): GlFormatInfo =
        when (format) {
            GpuFormat.R8_UNORM -> GlFormatInfo(GL30.GL_R8, GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, GlVersion(3, 0))
            GpuFormat.RG8_UNORM -> GlFormatInfo(GL30.GL_RG8, GL30.GL_RG, GL11.GL_UNSIGNED_BYTE, GlVersion(3, 0))
            GpuFormat.RGBA8_UNORM -> GlFormatInfo(GL11.GL_RGBA8, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, GlVersion(2, 1))
            GpuFormat.RGBA8_SRGB -> GlFormatInfo(GL21.GL_SRGB8_ALPHA8, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, GlVersion(2, 1))
            GpuFormat.BGRA8_UNORM -> GlFormatInfo(GL11.GL_RGBA8, GL12.GL_BGRA, GL11.GL_UNSIGNED_BYTE, GlVersion(1, 2))
            GpuFormat.R16_FLOAT -> GlFormatInfo(GL30.GL_R16F, GL11.GL_RED, GL30.GL_HALF_FLOAT, GlVersion(3, 0))
            GpuFormat.RG16_FLOAT -> GlFormatInfo(GL30.GL_RG16F, GL30.GL_RG, GL30.GL_HALF_FLOAT, GlVersion(3, 0))
            GpuFormat.RGBA16_FLOAT -> GlFormatInfo(GL30.GL_RGBA16F, GL11.GL_RGBA, GL30.GL_HALF_FLOAT, GlVersion(3, 0))
            GpuFormat.R32_FLOAT -> GlFormatInfo(GL30.GL_R32F, GL11.GL_RED, GL11.GL_FLOAT, GlVersion(3, 0))
            GpuFormat.RG32_FLOAT -> GlFormatInfo(GL30.GL_RG32F, GL30.GL_RG, GL11.GL_FLOAT, GlVersion(3, 0))
            GpuFormat.RGB32_FLOAT -> GlFormatInfo(GL30.GL_RGB32F, GL11.GL_RGB, GL11.GL_FLOAT, GlVersion(3, 0))
            GpuFormat.RGBA32_FLOAT -> GlFormatInfo(GL30.GL_RGBA32F, GL11.GL_RGBA, GL11.GL_FLOAT, GlVersion(3, 0))
            GpuFormat.R32_UINT -> GlFormatInfo(GL30.GL_R32UI, GL30.GL_RED_INTEGER, GL11.GL_UNSIGNED_INT, GlVersion(3, 0))
            GpuFormat.RGBA32_UINT -> GlFormatInfo(GL30.GL_RGBA32UI, GL30.GL_RGBA_INTEGER, GL11.GL_UNSIGNED_INT, GlVersion(3, 0))
            GpuFormat.DEPTH16_UNORM ->
                GlFormatInfo(GL14.GL_DEPTH_COMPONENT16, GL11.GL_DEPTH_COMPONENT, GL11.GL_UNSIGNED_SHORT, GlVersion(1, 4))
            GpuFormat.DEPTH32_FLOAT ->
                GlFormatInfo(GL30.GL_DEPTH_COMPONENT32F, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, GlVersion(3, 0))
            GpuFormat.DEPTH24_STENCIL8 ->
                GlFormatInfo(GL30.GL_DEPTH24_STENCIL8, GL30.GL_DEPTH_STENCIL, GL30.GL_UNSIGNED_INT_24_8, GlVersion(3, 0))
            GpuFormat.BC1_RGBA ->
                GlFormatInfo(
                    EXTTextureCompressionS3TC.GL_COMPRESSED_RGBA_S3TC_DXT1_EXT,
                    GL11.GL_RGBA,
                    GL11.GL_UNSIGNED_BYTE,
                    GlVersion(1, 3),
                    compressed = true,
                )
            GpuFormat.BC3_RGBA ->
                GlFormatInfo(
                    EXTTextureCompressionS3TC.GL_COMPRESSED_RGBA_S3TC_DXT5_EXT,
                    GL11.GL_RGBA,
                    GL11.GL_UNSIGNED_BYTE,
                    GlVersion(1, 3),
                    compressed = true,
                )
            GpuFormat.BC7_RGBA ->
                GlFormatInfo(GL42.GL_COMPRESSED_RGBA_BPTC_UNORM, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, GlVersion(4, 2), compressed = true)
        }

    public fun isFormatSupported(
        format: GpuFormat,
        version: GlVersion,
    ): Boolean = formatInfo(format).minGlVersion <= version

    /** Vertex attribute component count + GL type for a (non-compressed) format. */
    public fun vertexAttributeType(format: GpuFormat): Pair<Int, Int> {
        require(!format.isCompressed && !format.isDepth) { "format $format cannot be a vertex attribute" }
        val type =
            when (format) {
                GpuFormat.R8_UNORM, GpuFormat.RG8_UNORM, GpuFormat.RGBA8_UNORM, GpuFormat.RGBA8_SRGB, GpuFormat.BGRA8_UNORM ->
                    GL11.GL_UNSIGNED_BYTE
                GpuFormat.R16_FLOAT, GpuFormat.RG16_FLOAT, GpuFormat.RGBA16_FLOAT -> GL30.GL_HALF_FLOAT
                GpuFormat.R32_UINT, GpuFormat.RGBA32_UINT -> GL11.GL_UNSIGNED_INT
                else -> GL11.GL_FLOAT
            }
        return format.components to type
    }

    /** Normalized integer attributes (UNORM) must be flagged as such to GL. */
    public fun vertexAttributeNormalized(format: GpuFormat): Boolean =
        format in
            setOf(
                GpuFormat.R8_UNORM,
                GpuFormat.RG8_UNORM,
                GpuFormat.RGBA8_UNORM,
                GpuFormat.RGBA8_SRGB,
                GpuFormat.BGRA8_UNORM,
            )

    public fun compareOp(op: CompareOp): Int =
        when (op) {
            CompareOp.NEVER -> GL11.GL_NEVER
            CompareOp.LESS -> GL11.GL_LESS
            CompareOp.EQUAL -> GL11.GL_EQUAL
            CompareOp.LESS_OR_EQUAL -> GL11.GL_LEQUAL
            CompareOp.GREATER -> GL11.GL_GREATER
            CompareOp.NOT_EQUAL -> GL11.GL_NOTEQUAL
            CompareOp.GREATER_OR_EQUAL -> GL11.GL_GEQUAL
            CompareOp.ALWAYS -> GL11.GL_ALWAYS
        }

    public fun blendFactor(factor: BlendFactor): Int =
        when (factor) {
            BlendFactor.ZERO -> GL11.GL_ZERO
            BlendFactor.ONE -> GL11.GL_ONE
            BlendFactor.SRC_COLOR -> GL11.GL_SRC_COLOR
            BlendFactor.ONE_MINUS_SRC_COLOR -> GL11.GL_ONE_MINUS_SRC_COLOR
            BlendFactor.DST_COLOR -> GL11.GL_DST_COLOR
            BlendFactor.ONE_MINUS_DST_COLOR -> GL11.GL_ONE_MINUS_DST_COLOR
            BlendFactor.SRC_ALPHA -> GL11.GL_SRC_ALPHA
            BlendFactor.ONE_MINUS_SRC_ALPHA -> GL11.GL_ONE_MINUS_SRC_ALPHA
            BlendFactor.DST_ALPHA -> GL11.GL_DST_ALPHA
            BlendFactor.ONE_MINUS_DST_ALPHA -> GL11.GL_ONE_MINUS_DST_ALPHA
        }

    public fun blendOp(op: BlendOp): Int =
        when (op) {
            BlendOp.ADD -> GL14.GL_FUNC_ADD
            BlendOp.SUBTRACT -> GL14.GL_FUNC_SUBTRACT
            BlendOp.REVERSE_SUBTRACT -> GL14.GL_FUNC_REVERSE_SUBTRACT
            BlendOp.MIN -> GL14.GL_MIN
            BlendOp.MAX -> GL14.GL_MAX
        }

    public fun cullMode(mode: CullMode): Int? =
        when (mode) {
            CullMode.NONE -> null
            CullMode.FRONT -> GL11.GL_FRONT
            CullMode.BACK -> GL11.GL_BACK
            CullMode.FRONT_AND_BACK -> GL11.GL_FRONT_AND_BACK
        }

    public fun frontFace(face: FrontFace): Int =
        when (face) {
            FrontFace.COUNTER_CLOCKWISE -> GL11.GL_CCW
            FrontFace.CLOCKWISE -> GL11.GL_CW
        }

    public fun polygonMode(mode: PolygonMode): Int =
        when (mode) {
            PolygonMode.FILL -> GL11.GL_FILL
            PolygonMode.LINE -> GL11.GL_LINE
            PolygonMode.POINT -> GL11.GL_POINT
        }

    public fun topology(topology: PrimitiveTopology): Int =
        when (topology) {
            PrimitiveTopology.POINT_LIST -> GL11.GL_POINTS
            PrimitiveTopology.LINE_LIST -> GL11.GL_LINES
            PrimitiveTopology.LINE_STRIP -> GL11.GL_LINE_STRIP
            PrimitiveTopology.TRIANGLE_LIST -> GL11.GL_TRIANGLES
            PrimitiveTopology.TRIANGLE_STRIP -> GL11.GL_TRIANGLE_STRIP
            PrimitiveTopology.TRIANGLE_FAN -> GL11.GL_TRIANGLE_FAN
        }

    public fun filterMode(
        filter: FilterMode,
        mipFilter: FilterMode?,
    ): Int =
        when {
            mipFilter == null -> if (filter == FilterMode.NEAREST) GL11.GL_NEAREST else GL11.GL_LINEAR
            filter == FilterMode.NEAREST && mipFilter == FilterMode.NEAREST -> GL11.GL_NEAREST_MIPMAP_NEAREST
            filter == FilterMode.NEAREST -> GL11.GL_NEAREST_MIPMAP_LINEAR
            mipFilter == FilterMode.NEAREST -> GL11.GL_LINEAR_MIPMAP_NEAREST
            else -> GL11.GL_LINEAR_MIPMAP_LINEAR
        }

    public fun addressMode(mode: AddressMode): Int =
        when (mode) {
            AddressMode.REPEAT -> GL11.GL_REPEAT
            AddressMode.MIRRORED_REPEAT -> GL14.GL_MIRRORED_REPEAT
            AddressMode.CLAMP_TO_EDGE -> GL12.GL_CLAMP_TO_EDGE
            AddressMode.CLAMP_TO_BORDER -> GL13.GL_CLAMP_TO_BORDER
        }

    public fun shaderStage(stage: ShaderStage): Int =
        when (stage) {
            ShaderStage.VERTEX -> GL20.GL_VERTEX_SHADER
            ShaderStage.FRAGMENT -> GL20.GL_FRAGMENT_SHADER
            ShaderStage.COMPUTE -> GL43.GL_COMPUTE_SHADER
            ShaderStage.GEOMETRY -> GL32.GL_GEOMETRY_SHADER
            ShaderStage.TESSELLATION_CONTROL -> GL40_TESS_CONTROL
            ShaderStage.TESSELLATION_EVALUATION -> GL40_TESS_EVALUATION
        }

    /** Minimum GL version that can compile [stage] at all. */
    public fun shaderStageMinVersion(stage: ShaderStage): GlVersion =
        when (stage) {
            ShaderStage.VERTEX, ShaderStage.FRAGMENT -> GlVersion(2, 0)
            ShaderStage.GEOMETRY -> GlVersion(3, 2)
            ShaderStage.TESSELLATION_CONTROL, ShaderStage.TESSELLATION_EVALUATION -> GlVersion(4, 0)
            ShaderStage.COMPUTE -> GlVersion(4, 3)
        }

    public fun indexType(type: IndexType): Int =
        when (type) {
            IndexType.UINT16 -> GL11.GL_UNSIGNED_SHORT
            IndexType.UINT32 -> GL11.GL_UNSIGNED_INT
        }

    /**
     * GL buffer target for a usage set. A buffer gets one primary target in
     * GL (unlike Vulkan usage flags); the most specific usage wins and the
     * rest still work because targets are mostly binding points, not types.
     */
    public fun bufferTarget(usage: Set<BufferUsage>): Int =
        when {
            BufferUsage.VERTEX in usage -> GL15.GL_ARRAY_BUFFER
            BufferUsage.INDEX in usage -> GL15.GL_ELEMENT_ARRAY_BUFFER
            BufferUsage.UNIFORM in usage -> GL31.GL_UNIFORM_BUFFER
            BufferUsage.STORAGE in usage -> GL43.GL_SHADER_STORAGE_BUFFER
            BufferUsage.INDIRECT in usage -> GL40_DRAW_INDIRECT
            BufferUsage.TRANSFER_SRC in usage -> GL31.GL_COPY_READ_BUFFER
            else -> GL31.GL_COPY_WRITE_BUFFER
        }

    public fun textureTarget(
        dimension: TextureDimension,
        arrayLayers: Int,
        sampleCount: Int,
    ): Int =
        when (dimension) {
            TextureDimension.TEXTURE_1D -> if (arrayLayers > 1) GL30.GL_TEXTURE_1D_ARRAY else GL11.GL_TEXTURE_1D
            TextureDimension.TEXTURE_2D ->
                when {
                    sampleCount > 1 && arrayLayers > 1 -> GL32.GL_TEXTURE_2D_MULTISAMPLE_ARRAY
                    sampleCount > 1 -> GL32.GL_TEXTURE_2D_MULTISAMPLE
                    arrayLayers > 1 -> GL30.GL_TEXTURE_2D_ARRAY
                    else -> GL11.GL_TEXTURE_2D
                }
            TextureDimension.TEXTURE_3D -> GL12.GL_TEXTURE_3D
            TextureDimension.CUBE -> if (arrayLayers > 6) GL40_TEXTURE_CUBE_MAP_ARRAY else GL13.GL_TEXTURE_CUBE_MAP
        }

    /** GL usage hint from how the CPU will touch the buffer. */
    public fun bufferUsageHint(
        hostVisible: Boolean,
        dynamic: Boolean,
    ): Int =
        when {
            hostVisible && dynamic -> GL15.GL_DYNAMIC_DRAW
            hostVisible -> GL15.GL_STREAM_DRAW
            else -> GL15.GL_STATIC_DRAW
        }

    /** Attachment point for the [index]-th color attachment, or depth/stencil. */
    public fun attachmentPoint(
        format: GpuFormat,
        colorIndex: Int,
    ): Int =
        when {
            format.isDepth && format.isStencil -> GL30.GL_DEPTH_STENCIL_ATTACHMENT
            format.isDepth -> GL30.GL_DEPTH_ATTACHMENT
            else -> {
                require(colorIndex in 0 until 8) { "color attachment index $colorIndex out of GL 3.3 range" }
                GL30.GL_COLOR_ATTACHMENT0 + colorIndex
            }
        }

    public fun clearMask(
        color: Boolean,
        depth: Boolean,
        stencil: Boolean,
    ): Int {
        var mask = 0
        if (color) mask = mask or GL11.GL_COLOR_BUFFER_BIT
        if (depth) mask = mask or GL11.GL_DEPTH_BUFFER_BIT
        if (stencil) mask = mask or GL11.GL_STENCIL_BUFFER_BIT
        return mask
    }

    /** Human-readable name for the common GL errors, for diagnostics. */
    public fun errorName(error: Int): String =
        when (error) {
            GL11.GL_NO_ERROR -> "GL_NO_ERROR"
            GL11.GL_INVALID_ENUM -> "GL_INVALID_ENUM"
            GL11.GL_INVALID_VALUE -> "GL_INVALID_VALUE"
            GL11.GL_INVALID_OPERATION -> "GL_INVALID_OPERATION"
            GL30.GL_INVALID_FRAMEBUFFER_OPERATION -> "GL_INVALID_FRAMEBUFFER_OPERATION"
            GL11.GL_OUT_OF_MEMORY -> "GL_OUT_OF_MEMORY"
            GL31.GL_INVALID_INDEX -> "GL_INVALID_INDEX"
            else -> "GL_ERROR_0x${error.toString(16)}"
        }

    public fun framebufferStatusName(status: Int): String =
        when (status) {
            GL30.GL_FRAMEBUFFER_COMPLETE -> "GL_FRAMEBUFFER_COMPLETE"
            GL30.GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT -> "GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT"
            GL30.GL_FRAMEBUFFER_INCOMPLETE_MISSING_ATTACHMENT -> "GL_FRAMEBUFFER_INCOMPLETE_MISSING_ATTACHMENT"
            GL30.GL_FRAMEBUFFER_INCOMPLETE_DRAW_BUFFER -> "GL_FRAMEBUFFER_INCOMPLETE_DRAW_BUFFER"
            GL30.GL_FRAMEBUFFER_INCOMPLETE_READ_BUFFER -> "GL_FRAMEBUFFER_INCOMPLETE_READ_BUFFER"
            GL30.GL_FRAMEBUFFER_UNSUPPORTED -> "GL_FRAMEBUFFER_UNSUPPORTED"
            GL30.GL_FRAMEBUFFER_INCOMPLETE_MULTISAMPLE -> "GL_FRAMEBUFFER_INCOMPLETE_MULTISAMPLE"
            GL32.GL_FRAMEBUFFER_INCOMPLETE_LAYER_TARGETS -> "GL_FRAMEBUFFER_INCOMPLETE_LAYER_TARGETS"
            else -> "GL_FRAMEBUFFER_STATUS_0x${status.toString(16)}"
        }

    // Constants from GL 4.0+ that LWJGL exposes on classes this module does
    // not otherwise need; values are from the Khronos registry.
    public const val GL40_TESS_CONTROL: Int = 0x8E88
    public const val GL40_TESS_EVALUATION: Int = 0x8E87
    public const val GL40_DRAW_INDIRECT: Int = 0x8F3F
    public const val GL40_TEXTURE_CUBE_MAP_ARRAY: Int = 0x9009

    /** Sampler uniform binding point ceiling guaranteed by GL 3.3. */
    public const val GL33_MAX_TEXTURE_UNITS: Int = 16

    public const val GL33_MAX_COLOR_ATTACHMENTS: Int = 8
    public const val GL33_MAX_VERTEX_ATTRIBS: Int = 16
    public const val GL33_MAX_UNIFORM_BLOCK_SIZE: Int = 16384
}
