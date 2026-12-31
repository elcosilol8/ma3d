package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.DescriptorBinding
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.DescriptorSetLayout
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.ShaderStage
import dev.ma3d.renderpbr.SpirvEnum
import dev.ma3d.renderpbr.SpirvOp
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
import org.lwjgl.vulkan.VkDescriptorImageInfo
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo
import org.lwjgl.vulkan.VkWriteDescriptorSet

/**
 * Compute pipelines and a storage-image dispatch proof.
 *
 * The gradient shader writes a storage image from gl_GlobalInvocationID;
 * dispatching it and reading the image back verifies compute queue
 * submission, storage-image descriptors and layout transitions end to end
 * on lavapipe, independent of the graphics path. It is also the shape
 * post-processing passes will take.
 */
public object VulkanComputeShaders {
    public const val WORKGROUP_X: Int = 8
    public const val WORKGROUP_Y: Int = 8
    public const val IMAGE_BINDING: Int = 0

    /** Workgroups needed to cover [width]x[height] with the local size. */
    public fun groupsFor(
        width: Int,
        height: Int,
    ): Pair<Int, Int> {
        require(width > 0 && height > 0) { "extent must be positive" }
        return (width + WORKGROUP_X - 1) / WORKGROUP_X to (height + WORKGROUP_Y - 1) / WORKGROUP_Y
    }

    /**
     * layout(local_size 8x8) main: imageStore(gradient, ivec2(id.xy),
     * vec4(id.x / width, id.y / height, 0.25, 1)). Extent arrives via push
     * constants (two floats at offset 0) so one module serves any size;
     * invocations outside the extent still store, so the image extent must
     * be a multiple of the workgroup or the caller pads — [dispatchGradient]
     * rounds the image up and crops on readback.
     */
    public fun gradient(
        apiVersion: VulkanVersion = VulkanVersion(1, 0, 0),
        imageFormat: Int = IMAGE_FORMAT_RGBA8,
        extentWidth: Float = 64f,
        extentHeight: Float = 48f,
    ): IntArray {
        require(imageFormat == IMAGE_FORMAT_RGBA8 || imageFormat == IMAGE_FORMAT_RGBA16F) {
            "gradient storage image format must be Rgba8 or Rgba16f, got $imageFormat"
        }
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        if (imageFormat == IMAGE_FORMAT_RGBA8) {
            // Rgba8 is not one of the three mandatory storage-image
            // formats (R32F/Rgba16f/Rgba32f): declaring it requires the
            // StorageImageExtendedFormats capability in the module *and*
            // the matching device feature enabled (VulkanBackend does
            // that when reported). Omitting the capability is what
            // strict drivers rejected at vkCreateComputePipelines in
            // wave-4 CI, even though the format properties reported
            // STORAGE_IMAGE support. Rgba16f needs no capability.
            module.capability(CAPABILITY_STORAGE_IMAGE_EXTENDED_FORMATS)
        }
        val floatType = module.typeFloat()
        val intType = module.typeInt()
        // gl_GlobalInvocationID is a uvec3 in SPIR-V; declaring it ivec3
        // is a type mismatch a strict driver rejects at module creation.
        val uintType = module.typeInt(signed = false)
        val vec4Type = module.typeVector(floatType, 4)
        val ivec2Type = module.typeVector(intType, 2)
        val uvec3Type = module.typeVector(uintType, 3)

        // Storage image type: sampled=2, declared format matching the
        // image the dispatch helper negotiated (Rgba8 = 4, Rgba16f = 2
        // in SPIR-V ImageFormat).
        val imageType =
            module.typeStorageImage(imageFormat)
        val imageVariable =
            module.globalVariable(SpirvEnum.STORAGE_UNIFORM_CONSTANT, imageType, "gradientImage")
        module.decorate(imageVariable, SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(imageVariable, SpirvEnum.DECORATION_BINDING, IMAGE_BINDING)
        // No NonReadable/NonWritable decoration: NonWritable (24) means
        // read-only in SPIR-V and made OpImageWrite invalid (lavapipe
        // rejected the module at vkCreateComputePipelines, VK_ERROR_UNKNOWN).

        val globalId = module.globalVariable(SpirvEnum.STORAGE_INPUT, uvec3Type, "gl_GlobalInvocationID")
        module.decorate(globalId, SpirvEnum.DECORATION_BUILT_IN, 28)

        val function = module.function(VulkanShaders.ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_GL_COMPUTE,
            function.functionId,
            VulkanShaders.ENTRY_POINT,
            listOf(imageVariable, globalId),
        )
        module.executionMode(
            function.functionId,
            SpirvEnum.MODE_LOCAL_SIZE,
            WORKGROUP_X,
            WORKGROUP_Y,
            1,
        )
        function.label()
        val id = function.load(uvec3Type, globalId)
        val xFloat =
            function.result(
                SpirvOp.CONVERT_U_TO_F,
                floatType,
                function.extract(uintType, id, 0),
            )
        val yFloat =
            function.result(
                SpirvOp.CONVERT_U_TO_F,
                floatType,
                function.extract(uintType, id, 1),
            )
        // OpImageWrite takes a signed ivec2 coordinate; invocation ids
        // are small non-negative integers, exact through float.
        val coordinate =
            function.construct(
                ivec2Type,
                listOf(
                    function.result(SpirvOp.CONVERT_F_TO_S, intType, xFloat),
                    function.result(SpirvOp.CONVERT_F_TO_S, intType, yFloat),
                ),
            )
        val red = function.fDiv(floatType, xFloat, module.constantFloat(extentWidth))
        val green = function.fDiv(floatType, yFloat, module.constantFloat(extentHeight))
        val color =
            function.construct(
                vec4Type,
                listOf(red, green, module.constantFloat(0.25f), module.constantFloat(1f)),
            )
        val image = function.load(imageType, imageVariable)
        function.emit(SpirvOp.IMAGE_WRITE, image, coordinate, color)
        function.returnVoid()
        function.finish()
        return module.build()
    }

    public const val IMAGE_FORMAT_RGBA8: Int = 4
    public const val IMAGE_FORMAT_RGBA16F: Int = 2

    /** SPIR-V Capability StorageImageExtendedFormats. */
    public const val CAPABILITY_STORAGE_IMAGE_EXTENDED_FORMATS: Int = 49

    public const val PUSH_CONSTANT_BYTES: Int = 16
}

public class VulkanComputePipeline internal constructor(
    private val backend: VulkanBackend,
    public val handle: Long,
    public val layout: VulkanPipelineLayout,
) : AutoCloseable {
    private var closed: Boolean = false

    public fun bind(commandBuffer: VkCommandBuffer) {
        VK10.vkCmdBindPipeline(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, handle)
    }

    public fun bindDescriptorSet(
        commandBuffer: VkCommandBuffer,
        set: Long,
    ) {
        MemoryStack.stackPush().use { stack ->
            val sets = stack.mallocLong(1)
            sets.put(0, set)
            VK10.vkCmdBindDescriptorSets(
                commandBuffer,
                VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                layout.handle,
                0,
                sets,
                null,
            )
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        VK10.vkDestroyPipeline(backend.device, handle, null)
    }

    public companion object {
        public fun create(
            backend: VulkanBackend,
            shader: VulkanShaderModule,
            layout: VulkanPipelineLayout,
            cache: VulkanPipelineCache? = null,
        ): VulkanComputePipeline {
            require(shader.stage == ShaderStage.COMPUTE) { "compute pipeline needs a compute shader" }
            MemoryStack.stackPush().use { stack ->
                val stage =
                    VkPipelineShaderStageCreateInfo
                        .calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                        .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                        .module(shader.handle)
                        .pName(stack.UTF8(shader.entryPoint))
                val createInfo =
                    VkComputePipelineCreateInfo
                        .calloc(1, stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO)
                        .stage(stage)
                        .layout(layout.handle)
                val pipelinePointer = stack.mallocLong(1)
                checkVk(
                    VK10.vkCreateComputePipelines(
                        backend.device,
                        cache?.handle ?: VK10.VK_NULL_HANDLE,
                        createInfo,
                        null,
                        pipelinePointer,
                    ),
                    "vkCreateComputePipelines(device='${backend.deviceInfo.name}')",
                )
                return VulkanComputePipeline(backend, pipelinePointer[0], layout)
            }
        }
    }
}

public object VulkanCompute {
    public fun gradientDescriptorLayout(): DescriptorSetLayout =
        DescriptorSetLayout(
            listOf(
                DescriptorBinding(
                    binding = VulkanComputeShaders.IMAGE_BINDING,
                    kind = DescriptorKind.STORAGE_TEXTURE,
                    stages = setOf(ShaderStage.COMPUTE),
                ),
            ),
        )

    /**
     * Storage format negotiation, pure: R8G8B8A8_UNORM only when the
     * format is storage+transfer capable *and* the extended-formats
     * feature was enabled (Rgba8 is not a mandatory storage format);
     * otherwise R16G16B16A16_SFLOAT, which every Vulkan device must
     * support as a storage image. Null when neither is usable.
     */
    public fun chooseStorageFormat(
        rgba8StorageAndTransfer: Boolean,
        extendedFormatsEnabled: Boolean,
        rgba16fStorageAndTransfer: Boolean,
    ): Int? =
        when {
            rgba16fStorageAndTransfer -> VK10.VK_FORMAT_R16G16B16A16_SFLOAT
            rgba8StorageAndTransfer && extendedFormatsEnabled -> VK10.VK_FORMAT_R8G8B8A8_UNORM
            else -> null
        }

    /**
     * Dispatches the gradient compute shader into a storage image and
     * reads it back. The image is rounded up to workgroup multiples and
     * cropped to [width]x[height] in the returned pixels.
     */
    @Suppress("LongMethod")
    public fun dispatchGradient(
        backend: VulkanBackend,
        width: Int,
        height: Int,
    ): RgbaImage {
        require(width > 0 && height > 0) { "extent must be positive" }

        fun storageAndTransfer(format: Int): Boolean =
            VulkanImages.formatSupportsStorageImage(backend, format) &&
                VulkanImages.formatSupportsTransferSource(backend, format)
        val storageFormat =
            chooseStorageFormat(
                rgba8StorageAndTransfer = storageAndTransfer(VK10.VK_FORMAT_R8G8B8A8_UNORM),
                extendedFormatsEnabled = backend.features.shaderStorageImageExtendedFormats,
                rgba16fStorageAndTransfer = storageAndTransfer(VK10.VK_FORMAT_R16G16B16A16_SFLOAT),
            ) ?: throw VulkanCallException(
                "no storage-image format (R8G8B8A8_UNORM extended=" +
                    "${backend.features.shaderStorageImageExtendedFormats}, " +
                    "R16G16B16A16_SFLOAT fallback) on device '${backend.deviceInfo.name}'",
                VK10.VK_ERROR_FORMAT_NOT_SUPPORTED,
            )
        val spirvImageFormat =
            if (storageFormat == VK10.VK_FORMAT_R8G8B8A8_UNORM) {
                VulkanComputeShaders.IMAGE_FORMAT_RGBA8
            } else {
                VulkanComputeShaders.IMAGE_FORMAT_RGBA16F
            }
        val bytesPerPixel = if (storageFormat == VK10.VK_FORMAT_R8G8B8A8_UNORM) 4 else 8
        val (groupsX, groupsY) = VulkanComputeShaders.groupsFor(width, height)
        val paddedWidth = groupsX * VulkanComputeShaders.WORKGROUP_X
        val paddedHeight = groupsY * VulkanComputeShaders.WORKGROUP_Y
        val image =
            VulkanImages.create(
                backend,
                paddedWidth,
                paddedHeight,
                storageFormat,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                "compute-gradient",
            )
        val shader =
            VulkanShaderModule.create(
                backend,
                ShaderStage.COMPUTE,
                // SPIR-V 1.0 module: compute needs no 1.3 features, and lavapipe
                // rejected the 1.6 compute module at pipeline creation in CI.
                VulkanComputeShaders.gradient(VulkanVersion(1, 0, 0), spirvImageFormat, paddedWidth.toFloat(), paddedHeight.toFloat()),
                label = "compute-gradient",
            )
        val setLayoutDesc = gradientDescriptorLayout()
        val setLayout = VulkanDescriptorSetLayout.create(backend, setLayoutDesc)
        val layout =
            VulkanPipelineLayout.create(
                backend,
                listOf(setLayout),
                emptyList(),
            )
        val pool = VulkanDescriptorPool.create(backend, listOf(setLayoutDesc), setsPerLayout = 1)
        val readback =
            backend.createBuffer(
                paddedWidth.toLong() * paddedHeight.toLong() * bytesPerPixel.toLong(),
                setOf(BufferUsage.TRANSFER_DST),
                MemoryKind.HOST_COHERENT,
                "compute-readback",
            )
        try {
            val pipeline = VulkanComputePipeline.create(backend, shader, layout)
            try {
                val set = pool.allocate(setLayout)
                writeStorageImage(backend, set, image.view)
                backend.submitAndWait { commandBuffer ->
                    image.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
                    pipeline.bind(commandBuffer)
                    pipeline.bindDescriptorSet(commandBuffer, set)
                    VK10.vkCmdDispatch(commandBuffer, groupsX, groupsY, 1)
                    image.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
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
                            .width(paddedWidth)
                            .height(paddedHeight)
                            .depth(1)
                        VK10.vkCmdCopyImageToBuffer(
                            commandBuffer,
                            image.handle,
                            VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            readback.handle,
                            region,
                        )
                    }
                }
            } finally {
                pipeline.close()
            }
            val bytes = backend.readBuffer(readback, 0, paddedWidth * paddedHeight * bytesPerPixel)
            val padded =
                if (bytesPerPixel == 4) {
                    VulkanReadback.toRgbaImage(
                        bytes,
                        paddedWidth,
                        paddedHeight,
                        rowPitchBytes = paddedWidth * 4,
                    )
                } else {
                    VulkanReadback.fromRgba16f(bytes, paddedWidth, paddedHeight)
                }
            if (paddedWidth == width && paddedHeight == height) return padded
            val cropped = RgbaImage(width, height)
            for (y in 0 until height) {
                System.arraycopy(
                    padded.pixels,
                    y * paddedWidth * 4,
                    cropped.pixels,
                    y * width * 4,
                    width * 4,
                )
            }
            return cropped
        } finally {
            backend.destroyBuffer(readback)
            pool.close()
            layout.close()
            setLayout.close()
            shader.close()
            image.close()
        }
    }

    private fun writeStorageImage(
        backend: VulkanBackend,
        set: Long,
        imageView: Long,
    ) {
        MemoryStack.stackPush().use { stack ->
            val imageInfo =
                VkDescriptorImageInfo
                    .calloc(1, stack)
                    .imageView(imageView)
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
            val write =
                VkWriteDescriptorSet
                    .calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(set)
                    .dstBinding(VulkanComputeShaders.IMAGE_BINDING)
                    .dstArrayElement(0)
                    .descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(imageInfo)
            VK10.vkUpdateDescriptorSets(backend.device, write, null)
        }
    }
}
