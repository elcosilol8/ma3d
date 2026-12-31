package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.AccessKind
import dev.ma3d.renderpbr.AddressMode
import dev.ma3d.renderpbr.BlendFactor
import dev.ma3d.renderpbr.BlendOp
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.CompareOp
import dev.ma3d.renderpbr.CullMode
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.FilterMode
import dev.ma3d.renderpbr.FrontFace
import dev.ma3d.renderpbr.GpuFormat
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.PipelineStage
import dev.ma3d.renderpbr.PolygonMode
import dev.ma3d.renderpbr.PrimitiveTopology
import dev.ma3d.renderpbr.ResourceState
import dev.ma3d.renderpbr.ShaderStage
import dev.ma3d.renderpbr.TextureUsage
import org.lwjgl.vulkan.VK10

/**
 * Translation table from the render-pbr vocabulary to Vulkan constants,
 * plus physical-device selection scoring. Pure functions over LWJGL's
 * compile-time constants: fully unit-tested without a Vulkan loader, so
 * the values the real instance/device code passes to the driver are
 * verified even on machines where Vulkan cannot start.
 */
public object VulkanMapping {
    // KHR extension values (Khronos registry); LWJGL puts them on the
    // KHRSurface/KHRSwapchain classes, kept as literals here so the mapping
    // table stays in one place.
    public const val VK_IMAGE_LAYOUT_PRESENT_SRC_KHR: Int = 1000001002
    public const val VK_SUBOPTIMAL_KHR: Int = 1000001003
    public const val VK_ERROR_SURFACE_LOST_KHR: Int = -1000000000
    public const val VK_ERROR_OUT_OF_DATE_KHR: Int = -1000001004

    public fun format(format: GpuFormat): Int =
        when (format) {
            GpuFormat.R8_UNORM -> VK10.VK_FORMAT_R8_UNORM
            GpuFormat.RG8_UNORM -> VK10.VK_FORMAT_R8G8_UNORM
            GpuFormat.RGBA8_UNORM -> VK10.VK_FORMAT_R8G8B8A8_UNORM
            GpuFormat.RGBA8_SRGB -> VK10.VK_FORMAT_R8G8B8A8_SRGB
            GpuFormat.BGRA8_UNORM -> VK10.VK_FORMAT_B8G8R8A8_UNORM
            GpuFormat.R16_FLOAT -> VK10.VK_FORMAT_R16_SFLOAT
            GpuFormat.RG16_FLOAT -> VK10.VK_FORMAT_R16G16_SFLOAT
            GpuFormat.RGBA16_FLOAT -> VK10.VK_FORMAT_R16G16B16A16_SFLOAT
            GpuFormat.R32_FLOAT -> VK10.VK_FORMAT_R32_SFLOAT
            GpuFormat.RG32_FLOAT -> VK10.VK_FORMAT_R32G32_SFLOAT
            GpuFormat.RGB32_FLOAT -> VK10.VK_FORMAT_R32G32B32_SFLOAT
            GpuFormat.RGBA32_FLOAT -> VK10.VK_FORMAT_R32G32B32A32_SFLOAT
            GpuFormat.R32_UINT -> VK10.VK_FORMAT_R32_UINT
            GpuFormat.RGBA32_UINT -> VK10.VK_FORMAT_R32G32B32A32_UINT
            GpuFormat.DEPTH16_UNORM -> VK10.VK_FORMAT_D16_UNORM
            GpuFormat.DEPTH32_FLOAT -> VK10.VK_FORMAT_D32_SFLOAT
            GpuFormat.DEPTH24_STENCIL8 -> VK10.VK_FORMAT_D24_UNORM_S8_UINT
            GpuFormat.BC1_RGBA -> VK10.VK_FORMAT_BC1_RGBA_UNORM_BLOCK
            GpuFormat.BC3_RGBA -> VK10.VK_FORMAT_BC3_UNORM_BLOCK
            GpuFormat.BC7_RGBA -> VK10.VK_FORMAT_BC7_UNORM_BLOCK
        }

    public fun bufferUsage(usage: Set<BufferUsage>): Int {
        var bits = 0
        for (kind in usage) {
            bits = bits or
                when (kind) {
                    BufferUsage.VERTEX -> VK10.VK_BUFFER_USAGE_VERTEX_BUFFER_BIT
                    BufferUsage.INDEX -> VK10.VK_BUFFER_USAGE_INDEX_BUFFER_BIT
                    BufferUsage.UNIFORM -> VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT
                    BufferUsage.STORAGE -> VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                    BufferUsage.INDIRECT -> VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT
                    BufferUsage.TRANSFER_SRC -> VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT
                    BufferUsage.TRANSFER_DST -> VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
                }
        }
        return bits
    }

    public fun imageUsage(usage: Set<TextureUsage>): Int {
        var bits = 0
        for (kind in usage) {
            bits = bits or
                when (kind) {
                    TextureUsage.SAMPLED -> VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                    TextureUsage.STORAGE -> VK10.VK_IMAGE_USAGE_STORAGE_BIT
                    TextureUsage.COLOR_ATTACHMENT -> VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                    TextureUsage.DEPTH_ATTACHMENT -> VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT
                    TextureUsage.TRANSFER_SRC -> VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                    TextureUsage.TRANSFER_DST -> VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT
                    TextureUsage.INPUT_ATTACHMENT -> VK10.VK_IMAGE_USAGE_INPUT_ATTACHMENT_BIT
                }
        }
        return bits
    }

    /** Memory property flags a [MemoryKind] requires (all must be present). */
    public fun memoryProperties(kind: MemoryKind): Int =
        when (kind) {
            MemoryKind.DEVICE_LOCAL -> VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT
            MemoryKind.HOST_VISIBLE ->
                VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
            MemoryKind.HOST_COHERENT ->
                VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
            MemoryKind.LAZILY_ALLOCATED -> VK10.VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT
        }

    public fun shaderStage(stage: ShaderStage): Int =
        when (stage) {
            ShaderStage.VERTEX -> VK10.VK_SHADER_STAGE_VERTEX_BIT
            ShaderStage.FRAGMENT -> VK10.VK_SHADER_STAGE_FRAGMENT_BIT
            ShaderStage.COMPUTE -> VK10.VK_SHADER_STAGE_COMPUTE_BIT
            ShaderStage.GEOMETRY -> VK10.VK_SHADER_STAGE_GEOMETRY_BIT
            ShaderStage.TESSELLATION_CONTROL -> VK10.VK_SHADER_STAGE_TESSELLATION_CONTROL_BIT
            ShaderStage.TESSELLATION_EVALUATION -> VK10.VK_SHADER_STAGE_TESSELLATION_EVALUATION_BIT
        }

    public fun descriptorType(kind: DescriptorKind): Int =
        when (kind) {
            DescriptorKind.UNIFORM_BUFFER -> VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
            DescriptorKind.STORAGE_BUFFER -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
            DescriptorKind.SAMPLED_TEXTURE -> VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE
            DescriptorKind.STORAGE_TEXTURE -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            DescriptorKind.SAMPLER -> VK10.VK_DESCRIPTOR_TYPE_SAMPLER
            DescriptorKind.COMBINED_TEXTURE_SAMPLER -> VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
            DescriptorKind.INPUT_ATTACHMENT -> VK10.VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT
        }

    public fun compareOp(op: CompareOp): Int =
        when (op) {
            CompareOp.NEVER -> VK10.VK_COMPARE_OP_NEVER
            CompareOp.LESS -> VK10.VK_COMPARE_OP_LESS
            CompareOp.EQUAL -> VK10.VK_COMPARE_OP_EQUAL
            CompareOp.LESS_OR_EQUAL -> VK10.VK_COMPARE_OP_LESS_OR_EQUAL
            CompareOp.GREATER -> VK10.VK_COMPARE_OP_GREATER
            CompareOp.NOT_EQUAL -> VK10.VK_COMPARE_OP_NOT_EQUAL
            CompareOp.GREATER_OR_EQUAL -> VK10.VK_COMPARE_OP_GREATER_OR_EQUAL
            CompareOp.ALWAYS -> VK10.VK_COMPARE_OP_ALWAYS
        }

    public fun blendFactor(factor: BlendFactor): Int =
        when (factor) {
            BlendFactor.ZERO -> VK10.VK_BLEND_FACTOR_ZERO
            BlendFactor.ONE -> VK10.VK_BLEND_FACTOR_ONE
            BlendFactor.SRC_COLOR -> VK10.VK_BLEND_FACTOR_SRC_COLOR
            BlendFactor.ONE_MINUS_SRC_COLOR -> VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_COLOR
            BlendFactor.DST_COLOR -> VK10.VK_BLEND_FACTOR_DST_COLOR
            BlendFactor.ONE_MINUS_DST_COLOR -> VK10.VK_BLEND_FACTOR_ONE_MINUS_DST_COLOR
            BlendFactor.SRC_ALPHA -> VK10.VK_BLEND_FACTOR_SRC_ALPHA
            BlendFactor.ONE_MINUS_SRC_ALPHA -> VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA
            BlendFactor.DST_ALPHA -> VK10.VK_BLEND_FACTOR_DST_ALPHA
            BlendFactor.ONE_MINUS_DST_ALPHA -> VK10.VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA
        }

    public fun blendOp(op: BlendOp): Int =
        when (op) {
            BlendOp.ADD -> VK10.VK_BLEND_OP_ADD
            BlendOp.SUBTRACT -> VK10.VK_BLEND_OP_SUBTRACT
            BlendOp.REVERSE_SUBTRACT -> VK10.VK_BLEND_OP_REVERSE_SUBTRACT
            BlendOp.MIN -> VK10.VK_BLEND_OP_MIN
            BlendOp.MAX -> VK10.VK_BLEND_OP_MAX
        }

    public fun cullMode(mode: CullMode): Int =
        when (mode) {
            CullMode.NONE -> VK10.VK_CULL_MODE_NONE
            CullMode.FRONT -> VK10.VK_CULL_MODE_FRONT_BIT
            CullMode.BACK -> VK10.VK_CULL_MODE_BACK_BIT
            CullMode.FRONT_AND_BACK -> VK10.VK_CULL_MODE_FRONT_AND_BACK
        }

    public fun frontFace(face: FrontFace): Int =
        when (face) {
            FrontFace.COUNTER_CLOCKWISE -> VK10.VK_FRONT_FACE_COUNTER_CLOCKWISE
            FrontFace.CLOCKWISE -> VK10.VK_FRONT_FACE_CLOCKWISE
        }

    public fun polygonMode(mode: PolygonMode): Int =
        when (mode) {
            PolygonMode.FILL -> VK10.VK_POLYGON_MODE_FILL
            PolygonMode.LINE -> VK10.VK_POLYGON_MODE_LINE
            PolygonMode.POINT -> VK10.VK_POLYGON_MODE_POINT
        }

    public fun topology(topology: PrimitiveTopology): Int =
        when (topology) {
            PrimitiveTopology.POINT_LIST -> VK10.VK_PRIMITIVE_TOPOLOGY_POINT_LIST
            PrimitiveTopology.LINE_LIST -> VK10.VK_PRIMITIVE_TOPOLOGY_LINE_LIST
            PrimitiveTopology.LINE_STRIP -> VK10.VK_PRIMITIVE_TOPOLOGY_LINE_STRIP
            PrimitiveTopology.TRIANGLE_LIST -> VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST
            PrimitiveTopology.TRIANGLE_STRIP -> VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP
            PrimitiveTopology.TRIANGLE_FAN -> VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_FAN
        }

    public fun filterMode(filter: FilterMode): Int =
        when (filter) {
            FilterMode.NEAREST -> VK10.VK_FILTER_NEAREST
            FilterMode.LINEAR -> VK10.VK_FILTER_LINEAR
        }

    public fun mipmapMode(filter: FilterMode): Int =
        when (filter) {
            FilterMode.NEAREST -> VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST
            FilterMode.LINEAR -> VK10.VK_SAMPLER_MIPMAP_MODE_LINEAR
        }

    public fun addressMode(mode: AddressMode): Int =
        when (mode) {
            AddressMode.REPEAT -> VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT
            AddressMode.MIRRORED_REPEAT -> VK10.VK_SAMPLER_ADDRESS_MODE_MIRRORED_REPEAT
            AddressMode.CLAMP_TO_EDGE -> VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE
            AddressMode.CLAMP_TO_BORDER -> VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_BORDER
        }

    public fun imageLayout(state: ResourceState): Int =
        when (state) {
            ResourceState.UNDEFINED -> VK10.VK_IMAGE_LAYOUT_UNDEFINED
            ResourceState.GENERAL -> VK10.VK_IMAGE_LAYOUT_GENERAL
            ResourceState.COLOR_ATTACHMENT -> VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL
            ResourceState.DEPTH_ATTACHMENT -> VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
            ResourceState.DEPTH_READ_ONLY -> VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL
            ResourceState.SHADER_READ -> VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
            ResourceState.SHADER_WRITE -> VK10.VK_IMAGE_LAYOUT_GENERAL
            ResourceState.TRANSFER_SRC -> VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
            ResourceState.TRANSFER_DST -> VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL
            ResourceState.PRESENT -> VK_IMAGE_LAYOUT_PRESENT_SRC_KHR
            ResourceState.INDIRECT_READ,
            ResourceState.VERTEX_READ,
            ResourceState.INDEX_READ,
            ResourceState.UNIFORM_READ,
            -> VK10.VK_IMAGE_LAYOUT_GENERAL
        }

    public fun pipelineStage(stage: PipelineStage): Int =
        when (stage) {
            PipelineStage.TOP_OF_PIPE -> VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT
            PipelineStage.DRAW_INDIRECT -> VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT
            PipelineStage.VERTEX_INPUT -> VK10.VK_PIPELINE_STAGE_VERTEX_INPUT_BIT
            PipelineStage.VERTEX_SHADER -> VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT
            PipelineStage.TESSELLATION_CONTROL -> VK10.VK_PIPELINE_STAGE_TESSELLATION_CONTROL_SHADER_BIT
            PipelineStage.TESSELLATION_EVALUATION -> VK10.VK_PIPELINE_STAGE_TESSELLATION_EVALUATION_SHADER_BIT
            PipelineStage.GEOMETRY_SHADER -> VK10.VK_PIPELINE_STAGE_GEOMETRY_SHADER_BIT
            PipelineStage.FRAGMENT_SHADER -> VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
            PipelineStage.EARLY_FRAGMENT_TESTS -> VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
            PipelineStage.LATE_FRAGMENT_TESTS -> VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
            PipelineStage.COLOR_ATTACHMENT_OUTPUT -> VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
            PipelineStage.COMPUTE_SHADER -> VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
            PipelineStage.TRANSFER -> VK10.VK_PIPELINE_STAGE_TRANSFER_BIT
            PipelineStage.BOTTOM_OF_PIPE -> VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT
            PipelineStage.ALL_GRAPHICS -> VK10.VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT
            PipelineStage.ALL_COMMANDS -> VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT
        }

    public fun pipelineStages(stages: Set<PipelineStage>): Int = stages.fold(0) { acc, stage -> acc or pipelineStage(stage) }

    public fun accessFlags(access: Set<AccessKind>): Int = access.fold(0) { acc, kind -> acc or accessFlag(kind) }

    public fun accessFlag(kind: AccessKind): Int =
        when (kind) {
            AccessKind.INDIRECT_COMMAND_READ -> VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT
            AccessKind.INDEX_READ -> VK10.VK_ACCESS_INDEX_READ_BIT
            AccessKind.VERTEX_ATTRIBUTE_READ -> VK10.VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT
            AccessKind.UNIFORM_READ -> VK10.VK_ACCESS_UNIFORM_READ_BIT
            AccessKind.INPUT_ATTACHMENT_READ -> VK10.VK_ACCESS_INPUT_ATTACHMENT_READ_BIT
            AccessKind.SHADER_READ -> VK10.VK_ACCESS_SHADER_READ_BIT
            AccessKind.SHADER_WRITE -> VK10.VK_ACCESS_SHADER_WRITE_BIT
            AccessKind.COLOR_ATTACHMENT_READ -> VK10.VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
            AccessKind.COLOR_ATTACHMENT_WRITE -> VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
            AccessKind.DEPTH_STENCIL_READ -> VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
            AccessKind.DEPTH_STENCIL_WRITE -> VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
            AccessKind.TRANSFER_READ -> VK10.VK_ACCESS_TRANSFER_READ_BIT
            AccessKind.TRANSFER_WRITE -> VK10.VK_ACCESS_TRANSFER_WRITE_BIT
            AccessKind.HOST_READ -> VK10.VK_ACCESS_HOST_READ_BIT
            AccessKind.HOST_WRITE -> VK10.VK_ACCESS_HOST_WRITE_BIT
            AccessKind.MEMORY_READ -> VK10.VK_ACCESS_MEMORY_READ_BIT
            AccessKind.MEMORY_WRITE -> VK10.VK_ACCESS_MEMORY_WRITE_BIT
        }

    public fun deviceType(vkType: Int): VulkanDeviceType =
        when (vkType) {
            VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU -> VulkanDeviceType.DISCRETE_GPU
            VK10.VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU -> VulkanDeviceType.INTEGRATED_GPU
            VK10.VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU -> VulkanDeviceType.VIRTUAL_GPU
            VK10.VK_PHYSICAL_DEVICE_TYPE_CPU -> VulkanDeviceType.CPU
            else -> VulkanDeviceType.OTHER
        }

    public fun resultName(result: Int): String =
        when (result) {
            VK10.VK_SUCCESS -> "VK_SUCCESS"
            VK10.VK_NOT_READY -> "VK_NOT_READY"
            VK10.VK_TIMEOUT -> "VK_TIMEOUT"
            VK10.VK_EVENT_SET -> "VK_EVENT_SET"
            VK10.VK_EVENT_RESET -> "VK_EVENT_RESET"
            VK10.VK_INCOMPLETE -> "VK_INCOMPLETE"
            VK10.VK_ERROR_OUT_OF_HOST_MEMORY -> "VK_ERROR_OUT_OF_HOST_MEMORY"
            VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY -> "VK_ERROR_OUT_OF_DEVICE_MEMORY"
            VK10.VK_ERROR_INITIALIZATION_FAILED -> "VK_ERROR_INITIALIZATION_FAILED"
            VK10.VK_ERROR_DEVICE_LOST -> "VK_ERROR_DEVICE_LOST"
            VK10.VK_ERROR_MEMORY_MAP_FAILED -> "VK_ERROR_MEMORY_MAP_FAILED"
            VK10.VK_ERROR_LAYER_NOT_PRESENT -> "VK_ERROR_LAYER_NOT_PRESENT"
            VK10.VK_ERROR_EXTENSION_NOT_PRESENT -> "VK_ERROR_EXTENSION_NOT_PRESENT"
            VK10.VK_ERROR_FEATURE_NOT_PRESENT -> "VK_ERROR_FEATURE_NOT_PRESENT"
            VK10.VK_ERROR_INCOMPATIBLE_DRIVER -> "VK_ERROR_INCOMPATIBLE_DRIVER"
            VK10.VK_ERROR_TOO_MANY_OBJECTS -> "VK_ERROR_TOO_MANY_OBJECTS"
            VK10.VK_ERROR_FORMAT_NOT_SUPPORTED -> "VK_ERROR_FORMAT_NOT_SUPPORTED"
            VK_ERROR_SURFACE_LOST_KHR -> "VK_ERROR_SURFACE_LOST_KHR"
            VK_ERROR_OUT_OF_DATE_KHR -> "VK_ERROR_OUT_OF_DATE_KHR"
            VK_SUBOPTIMAL_KHR -> "VK_SUBOPTIMAL_KHR"
            else -> "VK_RESULT_$result"
        }

    /**
     * Device selection score: discrete GPUs first, then integrated, with
     * device-local memory and a dedicated transfer/compute queue as
     * tiebreakers. CPU devices (lavapipe/SwiftShader) score low but remain
     * selectable, which is exactly what CI software rendering wants.
     * Returns -1 for devices that cannot render at all.
     */
    public fun scoreDevice(device: VulkanDeviceInfo): Int {
        if (!device.isUsable) return -1
        var score =
            when (device.type) {
                VulkanDeviceType.DISCRETE_GPU -> 10_000
                VulkanDeviceType.INTEGRATED_GPU -> 6_000
                VulkanDeviceType.VIRTUAL_GPU -> 4_000
                VulkanDeviceType.OTHER -> 2_000
                VulkanDeviceType.CPU -> 1_000
            }
        score += (device.deviceLocalHeapBytes / (256L * 1024 * 1024)).toInt().coerceAtMost(2_000)
        if (device.queueFamilies.any { it.compute && !it.graphics }) score += 250
        if (device.queueFamilies.any { it.transfer && !it.graphics && !it.compute }) score += 150
        if ("VK_KHR_swapchain" in device.extensions) score += 500
        score += device.apiVersion.major * 100 + device.apiVersion.minor * 10
        return score
    }

    public fun selectDevice(devices: List<VulkanDeviceInfo>): VulkanDeviceInfo? =
        devices.filter { scoreDevice(it) >= 0 }.maxByOrNull { scoreDevice(it) }

    /**
     * Picks a memory type index satisfying [typeFilter] (from
     * VkMemoryRequirements) and all [requiredProperties]; -1 when none.
     * [memoryTypeProperties] is the property flags of each memory type.
     */
    public fun findMemoryType(
        typeFilter: Int,
        requiredProperties: Int,
        memoryTypeProperties: List<Int>,
    ): Int {
        for (index in memoryTypeProperties.indices) {
            val allowed = typeFilter and (1 shl index) != 0
            val hasProperties = memoryTypeProperties[index] and requiredProperties == requiredProperties
            if (allowed && hasProperties) return index
        }
        return -1
    }
}
