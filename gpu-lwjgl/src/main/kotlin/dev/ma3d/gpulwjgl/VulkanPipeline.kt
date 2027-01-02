package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.BlendState
import dev.ma3d.renderpbr.DepthStencilState
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.DescriptorSetLayout
import dev.ma3d.renderpbr.LoadOp
import dev.ma3d.renderpbr.PrimitiveTopology
import dev.ma3d.renderpbr.RasterState
import dev.ma3d.renderpbr.ShaderStage
import dev.ma3d.renderpbr.StoreOp
import dev.ma3d.renderpbr.VertexLayout
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRSwapchain
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK13
import org.lwjgl.vulkan.VkAttachmentDescription
import org.lwjgl.vulkan.VkAttachmentReference
import org.lwjgl.vulkan.VkClearAttachment
import org.lwjgl.vulkan.VkClearRect
import org.lwjgl.vulkan.VkClearValue
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDescriptorBufferInfo
import org.lwjgl.vulkan.VkDescriptorImageInfo
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo
import org.lwjgl.vulkan.VkDescriptorPoolSize
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo
import org.lwjgl.vulkan.VkFramebufferCreateInfo
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo
import org.lwjgl.vulkan.VkPipelineColorBlendAttachmentState
import org.lwjgl.vulkan.VkPipelineColorBlendStateCreateInfo
import org.lwjgl.vulkan.VkPipelineDepthStencilStateCreateInfo
import org.lwjgl.vulkan.VkPipelineDynamicStateCreateInfo
import org.lwjgl.vulkan.VkPipelineInputAssemblyStateCreateInfo
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPipelineMultisampleStateCreateInfo
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo
import org.lwjgl.vulkan.VkPipelineRenderingCreateInfo
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo
import org.lwjgl.vulkan.VkPipelineVertexInputStateCreateInfo
import org.lwjgl.vulkan.VkPipelineViewportStateCreateInfo
import org.lwjgl.vulkan.VkPushConstantRange
import org.lwjgl.vulkan.VkRect2D
import org.lwjgl.vulkan.VkRenderPassBeginInfo
import org.lwjgl.vulkan.VkRenderPassCreateInfo
import org.lwjgl.vulkan.VkRenderingAttachmentInfo
import org.lwjgl.vulkan.VkRenderingInfo
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import org.lwjgl.vulkan.VkSubpassDependency
import org.lwjgl.vulkan.VkSubpassDescription
import org.lwjgl.vulkan.VkVertexInputAttributeDescription
import org.lwjgl.vulkan.VkVertexInputBindingDescription
import org.lwjgl.vulkan.VkViewport
import org.lwjgl.vulkan.VkWriteDescriptorSet

/**
 * Shader modules, descriptor sets, render passes / dynamic rendering and
 * graphics pipelines.
 *
 * Two rendering paths share one pipeline builder: classic render pass +
 * framebuffer (Vulkan 1.0+, always available) and dynamic rendering
 * (core 1.3 feature, negotiated in [VulkanDeviceFeatures]). The pipeline
 * config declares which one it targets and creation fails loudly when the
 * device feature is missing, instead of producing a pipeline the driver
 * rejects with an opaque error. Viewport and scissor are always dynamic
 * state, so one pipeline serves every swapchain extent across resizes.
 */
public class VulkanShaderModule internal constructor(
    private val backend: VulkanBackend,
    public val handle: Long,
    public val stage: ShaderStage,
    public val entryPoint: String,
    public val wordCount: Int,
    public val label: String,
) : AutoCloseable {
    private var closed: Boolean = false

    override fun close() {
        if (closed) return
        closed = true
        VK10.vkDestroyShaderModule(backend.device, handle, null)
    }

    public companion object {
        /**
         * Creates a module from SPIR-V words after structural validation;
         * invalid words are rejected here with the validator's reasons
         * rather than handed to the driver.
         */
        public fun create(
            backend: VulkanBackend,
            stage: ShaderStage,
            spirvWords: IntArray,
            entryPoint: String = VulkanShaders.ENTRY_POINT,
            label: String = "",
        ): VulkanShaderModule {
            val errors = VulkanShaders.validate(spirvWords)
            require(errors.isEmpty()) { "invalid SPIR-V for '$label': ${errors.joinToString("; ")}" }
            MemoryStack.stackPush().use { stack ->
                val code = stack.malloc(spirvWords.size * 4)
                code.asIntBuffer().put(spirvWords)
                val createInfo =
                    VkShaderModuleCreateInfo
                        .calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
                        .pCode(code)
                val modulePointer = stack.mallocLong(1)
                checkVk(
                    VK10.vkCreateShaderModule(backend.device, createInfo, null, modulePointer),
                    "vkCreateShaderModule(label='$label', stage=$stage, words=${spirvWords.size}, " +
                        "spirvVersion=0x${spirvWords[1].toString(16)}, device='${backend.deviceInfo.name}')",
                )
                return VulkanShaderModule(backend, modulePointer[0], stage, entryPoint, spirvWords.size, label)
            }
        }
    }
}

public class VulkanDescriptorSetLayout internal constructor(
    private val backend: VulkanBackend,
    public val handle: Long,
    public val desc: DescriptorSetLayout,
) : AutoCloseable {
    private var closed: Boolean = false

    override fun close() {
        if (closed) return
        closed = true
        VK10.vkDestroyDescriptorSetLayout(backend.device, handle, null)
    }

    public companion object {
        public fun create(
            backend: VulkanBackend,
            desc: DescriptorSetLayout,
        ): VulkanDescriptorSetLayout {
            MemoryStack.stackPush().use { stack ->
                val bindings = VkDescriptorSetLayoutBinding.calloc(desc.bindings.size, stack)
                desc.bindings.forEachIndexed { index, binding ->
                    bindings[index]
                        .binding(binding.binding)
                        .descriptorType(VulkanMapping.descriptorType(binding.kind))
                        .descriptorCount(binding.count)
                        .stageFlags(binding.stages.fold(0) { acc, stage -> acc or VulkanMapping.shaderStage(stage) })
                }
                val createInfo =
                    VkDescriptorSetLayoutCreateInfo
                        .calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                        .pBindings(bindings)
                val layoutPointer = stack.mallocLong(1)
                checkVk(
                    VK10.vkCreateDescriptorSetLayout(backend.device, createInfo, null, layoutPointer),
                    "vkCreateDescriptorSetLayout(bindings=${desc.bindings.map { it.binding to it.kind }})",
                )
                return VulkanDescriptorSetLayout(backend, layoutPointer[0], desc)
            }
        }
    }
}

/** Pool sizing math, pure: how many descriptors of each kind a pool needs. */
public object DescriptorPoolPlan {
    public fun sizesFor(
        layouts: List<DescriptorSetLayout>,
        setsPerLayout: Int,
    ): Map<DescriptorKind, Int> {
        require(setsPerLayout > 0) { "setsPerLayout must be positive" }
        val sizes = mutableMapOf<DescriptorKind, Int>()
        for (layout in layouts) {
            for (binding in layout.bindings) {
                sizes[binding.kind] = (sizes[binding.kind] ?: 0) + binding.count * setsPerLayout
            }
        }
        return sizes
    }

    public fun totalDescriptors(
        layouts: List<DescriptorSetLayout>,
        setsPerLayout: Int,
    ): Int = sizesFor(layouts, setsPerLayout).values.sum()
}

public class VulkanDescriptorPool internal constructor(
    private val backend: VulkanBackend,
    public val handle: Long,
    public val maxSets: Int,
) : AutoCloseable {
    private var allocatedSets: Int = 0
    private var closed: Boolean = false

    public val remainingSets: Int
        get() = maxSets - allocatedSets

    public fun allocate(layout: VulkanDescriptorSetLayout): Long {
        check(!closed) { "descriptor pool already closed" }
        check(allocatedSets < maxSets) { "descriptor pool exhausted ($maxSets sets)" }
        MemoryStack.stackPush().use { stack ->
            val layouts = stack.mallocLong(1)
            layouts.put(0, layout.handle)
            val allocateInfo =
                VkDescriptorSetAllocateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(handle)
                    .pSetLayouts(layouts)
            val setPointer = stack.mallocLong(1)
            checkVk(
                VK10.vkAllocateDescriptorSets(backend.device, allocateInfo, setPointer),
                "vkAllocateDescriptorSets(pool=$handle, allocated=$allocatedSets/$maxSets)",
            )
            allocatedSets++
            return setPointer[0]
        }
    }

    public fun writeBuffer(
        set: Long,
        binding: Int,
        kind: DescriptorKind,
        buffer: Long,
        offset: Long = 0,
        range: Long = VK10.VK_WHOLE_SIZE,
    ) {
        MemoryStack.stackPush().use { stack ->
            val bufferInfo =
                VkDescriptorBufferInfo
                    .calloc(1, stack)
                    .buffer(buffer)
                    .offset(offset)
                    .range(range)
            val write =
                VkWriteDescriptorSet
                    .calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(set)
                    .dstBinding(binding)
                    .dstArrayElement(0)
                    .descriptorCount(1)
                    .descriptorType(VulkanMapping.descriptorType(kind))
                    .pBufferInfo(bufferInfo)
            VK10.vkUpdateDescriptorSets(backend.device, write, null)
        }
    }

    /** Writes a storage-image descriptor (GENERAL layout) into [set]. */
    public fun writeStorageImage(
        set: Long,
        binding: Int,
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
                    .dstBinding(binding)
                    .dstArrayElement(0)
                    .descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(imageInfo)
            VK10.vkUpdateDescriptorSets(backend.device, write, null)
        }
    }

    public fun writeCombinedImageSampler(
        set: Long,
        binding: Int,
        imageView: Long,
        sampler: Long,
        layout: Int = VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
    ) {
        MemoryStack.stackPush().use { stack ->
            val imageInfo =
                VkDescriptorImageInfo
                    .calloc(1, stack)
                    .sampler(sampler)
                    .imageView(imageView)
                    .imageLayout(layout)
            val write =
                VkWriteDescriptorSet
                    .calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(set)
                    .dstBinding(binding)
                    .dstArrayElement(0)
                    .descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(imageInfo)
            VK10.vkUpdateDescriptorSets(backend.device, write, null)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        VK10.vkDestroyDescriptorPool(backend.device, handle, null)
    }

    public companion object {
        public fun create(
            backend: VulkanBackend,
            layouts: List<DescriptorSetLayout>,
            setsPerLayout: Int,
        ): VulkanDescriptorPool {
            val sizes = DescriptorPoolPlan.sizesFor(layouts, setsPerLayout)
            require(sizes.isNotEmpty()) { "descriptor pool needs at least one binding" }
            MemoryStack.stackPush().use { stack ->
                val poolSizes = VkDescriptorPoolSize.calloc(sizes.size, stack)
                sizes.entries.forEachIndexed { index, (kind, count) ->
                    poolSizes[index]
                        .type(VulkanMapping.descriptorType(kind))
                        .descriptorCount(count)
                }
                val maxSets = layouts.size * setsPerLayout
                val createInfo =
                    VkDescriptorPoolCreateInfo
                        .calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                        .maxSets(maxSets)
                        .pPoolSizes(poolSizes)
                val poolPointer = stack.mallocLong(1)
                checkVk(
                    VK10.vkCreateDescriptorPool(backend.device, createInfo, null, poolPointer),
                    "vkCreateDescriptorPool(maxSets=$maxSets, sizes=$sizes)",
                )
                return VulkanDescriptorPool(backend, poolPointer[0], maxSets)
            }
        }
    }
}

public data class PushConstantRangeDesc(
    public val stages: Set<ShaderStage>,
    public val offset: Int = 0,
    public val size: Int,
) {
    init {
        require(stages.isNotEmpty()) { "push constant range needs stages" }
        require(offset >= 0 && offset % 4 == 0) { "push constant offset must be a multiple of 4" }
        require(size > 0 && size % 4 == 0) { "push constant size must be a positive multiple of 4" }
    }

    public val end: Int
        get() = offset + size

    public fun validateAgainst(maxPushConstantsSize: Int): String? =
        if (end > maxPushConstantsSize) {
            "push constants end at $end bytes, device limit is $maxPushConstantsSize"
        } else {
            null
        }
}

public class VulkanPipelineLayout internal constructor(
    private val backend: VulkanBackend,
    public val handle: Long,
    public val setLayouts: List<VulkanDescriptorSetLayout>,
    public val pushRanges: List<PushConstantRangeDesc>,
) : AutoCloseable {
    private var closed: Boolean = false

    override fun close() {
        if (closed) return
        closed = true
        VK10.vkDestroyPipelineLayout(backend.device, handle, null)
    }

    public companion object {
        public fun create(
            backend: VulkanBackend,
            setLayouts: List<VulkanDescriptorSetLayout>,
            pushRanges: List<PushConstantRangeDesc> = emptyList(),
        ): VulkanPipelineLayout {
            for (range in pushRanges) {
                val error = range.validateAgainst(backend.features.maxPushConstantsSize)
                require(error == null) { error ?: "" }
            }
            MemoryStack.stackPush().use { stack ->
                val createInfo =
                    VkPipelineLayoutCreateInfo
                        .calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                if (setLayouts.isNotEmpty()) {
                    val layouts = stack.mallocLong(setLayouts.size)
                    setLayouts.forEach { layouts.put(it.handle) }
                    layouts.flip()
                    createInfo.pSetLayouts(layouts)
                }
                if (pushRanges.isNotEmpty()) {
                    val ranges = VkPushConstantRange.calloc(pushRanges.size, stack)
                    pushRanges.forEachIndexed { index, range ->
                        ranges[index]
                            .stageFlags(
                                range.stages.fold(0) { acc, stage -> acc or VulkanMapping.shaderStage(stage) },
                            ).offset(range.offset)
                            .size(range.size)
                    }
                    createInfo.pPushConstantRanges(ranges)
                }
                val layoutPointer = stack.mallocLong(1)
                checkVk(
                    VK10.vkCreatePipelineLayout(backend.device, createInfo, null, layoutPointer),
                    "vkCreatePipelineLayout(sets=${setLayouts.size}, pushRanges=" +
                        "${pushRanges.map { it.offset to it.size }}, " +
                        "maxPushConstantsSize=${backend.features.maxPushConstantsSize})",
                )
                return VulkanPipelineLayout(backend, layoutPointer[0], setLayouts, pushRanges)
            }
        }
    }
}

/** One attachment of a render pass / dynamic-rendering target set. */
public data class VulkanAttachmentDesc(
    public val format: Int,
    public val loadOp: LoadOp = LoadOp.CLEAR,
    public val storeOp: StoreOp = StoreOp.STORE,
    public val initialLayout: Int = VK10.VK_IMAGE_LAYOUT_UNDEFINED,
    public val finalLayout: Int = KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
    public val sampleCount: Int = 1,
) {
    public val isDepth: Boolean
        get() = ImageBarrierPlanner.isDepthFormat(format)
}

public class VulkanRenderPass internal constructor(
    private val backend: VulkanBackend,
    public val handle: Long,
    public val attachments: List<VulkanAttachmentDesc>,
) : AutoCloseable {
    private var closed: Boolean = false

    override fun close() {
        if (closed) return
        closed = true
        VK10.vkDestroyRenderPass(backend.device, handle, null)
    }

    public fun begin(
        commandBuffer: VkCommandBuffer,
        framebuffer: Long,
        width: Int,
        height: Int,
        clearColor: FloatArray,
        clearDepth: Float = 1f,
    ) {
        require(clearColor.size == 4) { "clearColor must be RGBA" }
        MemoryStack.stackPush().use { stack ->
            val clearValues = VkClearValue.calloc(attachments.size, stack)
            attachments.forEachIndexed { index, attachment ->
                if (attachment.isDepth) {
                    clearValues[index].depthStencil().depth(clearDepth).stencil(0)
                } else {
                    clearValues[index].color().float32(0, clearColor[0])
                    clearValues[index].color().float32(1, clearColor[1])
                    clearValues[index].color().float32(2, clearColor[2])
                    clearValues[index].color().float32(3, clearColor[3])
                }
            }
            val beginInfo =
                VkRenderPassBeginInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO)
                    .renderPass(handle)
                    .framebuffer(framebuffer)
                    .pClearValues(clearValues)
            beginInfo
                .renderArea()
                .offset()
                .x(0)
                .y(0)
            beginInfo
                .renderArea()
                .extent()
                .width(width)
                .height(height)
            VK10.vkCmdBeginRenderPass(commandBuffer, beginInfo, VK10.VK_SUBPASS_CONTENTS_INLINE)
        }
    }

    /**
     * Begins the render pass with a distinct clear colour per color
     * attachment (MRT velocity/id prepass on the render-pass path:
     * velocity clears to the background sentinel, id clears to 0).
     * [clearColors] is indexed by attachment order; depth attachments
     * ignore their entry and clear to [clearDepth].
     */
    public fun beginWithClears(
        commandBuffer: VkCommandBuffer,
        framebuffer: Long,
        width: Int,
        height: Int,
        clearColors: List<FloatArray>,
        clearDepth: Float = 1f,
    ) {
        require(clearColors.size == attachments.size) {
            "clear colours ${clearColors.size} != attachments ${attachments.size}"
        }
        MemoryStack.stackPush().use { stack ->
            val clearValues = VkClearValue.calloc(attachments.size, stack)
            attachments.forEachIndexed { index, attachment ->
                if (attachment.isDepth) {
                    clearValues[index].depthStencil().depth(clearDepth).stencil(0)
                } else {
                    val clear = clearColors[index]
                    require(clear.size == 4) { "clear colour $index must be RGBA" }
                    for (channel in 0..3) {
                        clearValues[index].color().float32(channel, clear[channel])
                    }
                }
            }
            val beginInfo =
                VkRenderPassBeginInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO)
                    .renderPass(handle)
                    .framebuffer(framebuffer)
                    .pClearValues(clearValues)
            beginInfo
                .renderArea()
                .offset()
                .x(0)
                .y(0)
            beginInfo
                .renderArea()
                .extent()
                .width(width)
                .height(height)
            VK10.vkCmdBeginRenderPass(commandBuffer, beginInfo, VK10.VK_SUBPASS_CONTENTS_INLINE)
        }
    }

    public fun end(commandBuffer: VkCommandBuffer) {
        VK10.vkCmdEndRenderPass(commandBuffer)
    }

    public companion object {
        public fun loadOp(op: LoadOp): Int =
            when (op) {
                LoadOp.LOAD -> VK10.VK_ATTACHMENT_LOAD_OP_LOAD
                LoadOp.CLEAR -> VK10.VK_ATTACHMENT_LOAD_OP_CLEAR
                LoadOp.DONT_CARE -> VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE
            }

        public fun storeOp(op: StoreOp): Int =
            when (op) {
                StoreOp.STORE -> VK10.VK_ATTACHMENT_STORE_OP_STORE
                StoreOp.DONT_CARE -> VK10.VK_ATTACHMENT_STORE_OP_DONT_CARE
            }

        public fun sampleCountBit(count: Int): Int =
            when (count) {
                1 -> VK10.VK_SAMPLE_COUNT_1_BIT
                2 -> VK10.VK_SAMPLE_COUNT_2_BIT
                4 -> VK10.VK_SAMPLE_COUNT_4_BIT
                8 -> VK10.VK_SAMPLE_COUNT_8_BIT
                16 -> VK10.VK_SAMPLE_COUNT_16_BIT
                32 -> VK10.VK_SAMPLE_COUNT_32_BIT
                64 -> VK10.VK_SAMPLE_COUNT_64_BIT
                else -> throw IllegalArgumentException("unsupported sample count $count")
            }

        /**
         * Single-subpass render pass: color attachments in order, optional
         * depth last, with the standard external dependencies (color output
         * waits for the acquire semaphore stage; depth waits for early
         * fragment tests) so no extra barriers are needed around it.
         */
        public fun create(
            backend: VulkanBackend,
            attachments: List<VulkanAttachmentDesc>,
        ): VulkanRenderPass {
            require(attachments.isNotEmpty()) { "render pass needs attachments" }
            require(attachments.count { it.isDepth } <= 1) { "at most one depth attachment" }
            // Depth-only passes are legal (shadow cascades): zero color
            // attachments with a single depth attachment.
            MemoryStack.stackPush().use { stack ->
                val descriptions = VkAttachmentDescription.calloc(attachments.size, stack)
                attachments.forEachIndexed { index, attachment ->
                    descriptions[index]
                        .format(attachment.format)
                        .samples(sampleCountBit(attachment.sampleCount))
                        .loadOp(loadOp(attachment.loadOp))
                        .storeOp(storeOp(attachment.storeOp))
                        .stencilLoadOp(VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .stencilStoreOp(VK10.VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(attachment.initialLayout)
                        .finalLayout(attachment.finalLayout)
                }
                val colorIndices = attachments.indices.filter { !attachments[it].isDepth }
                val depthIndex = attachments.indexOfFirst { it.isDepth }
                val colorReferences = VkAttachmentReference.calloc(colorIndices.size, stack)
                colorIndices.forEachIndexed { slot, attachmentIndex ->
                    colorReferences[slot]
                        .attachment(attachmentIndex)
                        .layout(VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                }
                val subpass =
                    VkSubpassDescription
                        .calloc(1, stack)
                        .pipelineBindPoint(VK10.VK_PIPELINE_BIND_POINT_GRAPHICS)
                        .colorAttachmentCount(colorIndices.size)
                        .pColorAttachments(colorReferences)
                if (depthIndex >= 0) {
                    val depthReference =
                        VkAttachmentReference
                            .calloc(stack)
                            .attachment(depthIndex)
                            .layout(VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                    subpass.pDepthStencilAttachment(depthReference)
                }
                val dependencies = VkSubpassDependency.calloc(2, stack)
                dependencies[0]
                    .srcSubpass(VK10.VK_SUBPASS_EXTERNAL)
                    .dstSubpass(0)
                    .srcStageMask(
                        VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT or
                            VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT,
                    ).dstStageMask(
                        VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT or
                            VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT,
                    ).srcAccessMask(0)
                    .dstAccessMask(
                        VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT or
                            VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                    )
                dependencies[1]
                    .srcSubpass(0)
                    .dstSubpass(VK10.VK_SUBPASS_EXTERNAL)
                    .srcStageMask(
                        VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT or
                            VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                    ).dstStageMask(VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT)
                    .srcAccessMask(
                        VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT or
                            VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                    ).dstAccessMask(0)
                val createInfo =
                    VkRenderPassCreateInfo
                        .calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO)
                        .pAttachments(descriptions)
                        .pSubpasses(subpass)
                        .pDependencies(dependencies)
                val passPointer = stack.mallocLong(1)
                checkVk(
                    VK10.vkCreateRenderPass(backend.device, createInfo, null, passPointer),
                    "vkCreateRenderPass(attachments=${attachments.map { it.format }})",
                )
                return VulkanRenderPass(backend, passPointer[0], attachments)
            }
        }
    }
}

public class VulkanFramebuffer internal constructor(
    private val backend: VulkanBackend,
    public val handle: Long,
    public val width: Int,
    public val height: Int,
) : AutoCloseable {
    private var closed: Boolean = false

    override fun close() {
        if (closed) return
        closed = true
        VK10.vkDestroyFramebuffer(backend.device, handle, null)
    }

    public companion object {
        public fun create(
            backend: VulkanBackend,
            renderPass: VulkanRenderPass,
            attachmentViews: List<Long>,
            width: Int,
            height: Int,
        ): VulkanFramebuffer {
            require(attachmentViews.size == renderPass.attachments.size) {
                "framebuffer views ${attachmentViews.size} != render pass attachments ${renderPass.attachments.size}"
            }
            require(width > 0 && height > 0) { "framebuffer extent must be positive" }
            MemoryStack.stackPush().use { stack ->
                val views = stack.mallocLong(attachmentViews.size)
                attachmentViews.forEach { views.put(it) }
                views.flip()
                val createInfo =
                    VkFramebufferCreateInfo
                        .calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO)
                        .renderPass(renderPass.handle)
                        .pAttachments(views)
                        .width(width)
                        .height(height)
                        .layers(1)
                val framebufferPointer = stack.mallocLong(1)
                checkVk(
                    VK10.vkCreateFramebuffer(backend.device, createInfo, null, framebufferPointer),
                    "vkCreateFramebuffer(${width}x$height, views=${attachmentViews.size})",
                )
                return VulkanFramebuffer(backend, framebufferPointer[0], width, height)
            }
        }
    }
}

/**
 * Graphics pipeline description in render-pbr vocabulary. Exactly one of
 * [renderPass] / [dynamicRendering] selects the target path; color/depth
 * formats must match the attachments the pipeline will render into.
 */
public data class VulkanGraphicsPipelineConfig(
    public val vertexLayout: VertexLayout? = null,
    public val topology: PrimitiveTopology = PrimitiveTopology.TRIANGLE_LIST,
    public val raster: RasterState = RasterState(),
    public val depthStencil: DepthStencilState = DepthStencilState(),
    public val blend: BlendState = BlendState.OPAQUE,
    public val colorFormats: List<Int>,
    public val depthFormat: Int? = null,
    public val sampleCount: Int = 1,
    public val dynamicRendering: Boolean = false,
) {
    init {
        require(colorFormats.isNotEmpty() || depthFormat != null) {
            "pipeline needs a color format or a depth format (depth-only)"
        }
        require(sampleCount in setOf(1, 2, 4, 8, 16, 32, 64)) { "unsupported sample count $sampleCount" }
        if (depthStencil.depthTest) {
            require(depthFormat != null) { "depth test enabled but no depth format declared" }
        }
        if (depthFormat != null) {
            require(ImageBarrierPlanner.isDepthFormat(depthFormat)) { "depthFormat $depthFormat is not a depth format" }
        }
    }

    public fun signature(): String =
        buildString {
            append("vkpipe[")
            append(vertexLayout?.signature() ?: "novtx")
            append('|').append(topology)
            append('|').append(raster)
            append('|').append(depthStencil)
            append('|').append(blend)
            append("|color=").append(colorFormats.joinToString(","))
            append("|depth=").append(depthFormat)
            append("|samples=").append(sampleCount)
            append("|dynamic=").append(dynamicRendering)
            append(']')
        }
}

public class VulkanPipelineCache internal constructor(
    private val backend: VulkanBackend,
    public val handle: Long,
) : AutoCloseable {
    private var closed: Boolean = false

    override fun close() {
        if (closed) return
        closed = true
        VK10.vkDestroyPipelineCache(backend.device, handle, null)
    }

    public companion object {
        public fun create(backend: VulkanBackend): VulkanPipelineCache {
            MemoryStack.stackPush().use { stack ->
                val createInfo =
                    VkPipelineCacheCreateInfo
                        .calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO)
                val cachePointer = stack.mallocLong(1)
                checkVk(
                    VK10.vkCreatePipelineCache(backend.device, createInfo, null, cachePointer),
                    "vkCreatePipelineCache",
                )
                return VulkanPipelineCache(backend, cachePointer[0])
            }
        }
    }
}

public class VulkanGraphicsPipeline internal constructor(
    private val backend: VulkanBackend,
    public val handle: Long,
    public val layout: VulkanPipelineLayout,
    public val config: VulkanGraphicsPipelineConfig,
) : AutoCloseable {
    private var closed: Boolean = false

    public fun bind(commandBuffer: VkCommandBuffer) {
        VK10.vkCmdBindPipeline(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, handle)
    }

    public fun bindDescriptorSet(
        commandBuffer: VkCommandBuffer,
        set: Long,
        firstSet: Int = 0,
    ) {
        MemoryStack.stackPush().use { stack ->
            val sets = stack.mallocLong(1)
            sets.put(0, set)
            VK10.vkCmdBindDescriptorSets(
                commandBuffer,
                VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                layout.handle,
                firstSet,
                sets,
                null,
            )
        }
    }

    public fun pushConstants(
        commandBuffer: VkCommandBuffer,
        stages: Set<ShaderStage>,
        offset: Int,
        bytes: ByteArray,
    ) {
        require(bytes.size % 4 == 0) { "push constant bytes must be a multiple of 4" }
        MemoryStack.stackPush().use { stack ->
            val buffer = stack.malloc(bytes.size)
            buffer.put(bytes)
            buffer.flip()
            VK10.vkCmdPushConstants(
                commandBuffer,
                layout.handle,
                stages.fold(0) { acc, stage -> acc or VulkanMapping.shaderStage(stage) },
                offset,
                buffer,
            )
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        VK10.vkDestroyPipeline(backend.device, handle, null)
    }
}

public object VulkanPipelines {
    /**
     * Creates a graphics pipeline from vertex+fragment modules. When
     * [config].dynamicRendering is set the device must report the feature
     * and [renderPass] must be null; otherwise a render pass is required.
     */
    @Suppress("LongMethod")
    public fun createGraphics(
        backend: VulkanBackend,
        vertexShader: VulkanShaderModule,
        fragmentShader: VulkanShaderModule,
        layout: VulkanPipelineLayout,
        config: VulkanGraphicsPipelineConfig,
        renderPass: VulkanRenderPass? = null,
        cache: VulkanPipelineCache? = null,
    ): VulkanGraphicsPipeline {
        require(vertexShader.stage == ShaderStage.VERTEX) { "vertex shader stage mismatch" }
        require(fragmentShader.stage == ShaderStage.FRAGMENT) { "fragment shader stage mismatch" }
        if (config.dynamicRendering) {
            require(renderPass == null) { "dynamic rendering pipeline must not declare a render pass" }
            require(backend.features.dynamicRendering) {
                "dynamic rendering requested but device '${backend.deviceInfo.name}' " +
                    "does not report the Vulkan 1.3 dynamicRendering feature"
            }
        } else {
            require(renderPass != null) { "render-pass pipeline needs a render pass" }
            val passColorFormats = renderPass.attachments.filter { !it.isDepth }.map { it.format }
            require(passColorFormats == config.colorFormats) {
                "pipeline color formats ${config.colorFormats} != render pass $passColorFormats"
            }
            val passDepthFormat = renderPass.attachments.firstOrNull { it.isDepth }?.format
            require(passDepthFormat == config.depthFormat) {
                "pipeline depth format ${config.depthFormat} != render pass $passDepthFormat"
            }
        }
        if (config.raster.polygonMode != dev.ma3d.renderpbr.PolygonMode.FILL) {
            require(backend.features.fillModeNonSolid) {
                "polygon mode ${config.raster.polygonMode} needs fillModeNonSolid, not reported by this device"
            }
        }
        MemoryStack.stackPush().use { stack ->
            val stages = VkPipelineShaderStageCreateInfo.calloc(2, stack)
            stages[0]
                .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                .stage(VK10.VK_SHADER_STAGE_VERTEX_BIT)
                .module(vertexShader.handle)
                .pName(stack.UTF8(vertexShader.entryPoint))
            stages[1]
                .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                .stage(VK10.VK_SHADER_STAGE_FRAGMENT_BIT)
                .module(fragmentShader.handle)
                .pName(stack.UTF8(fragmentShader.entryPoint))

            val vertexInput =
                VkPipelineVertexInputStateCreateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO)
            val vertexLayout = config.vertexLayout
            if (vertexLayout != null) {
                val bindingIndices =
                    vertexLayout.attributes
                        .map { it.binding }
                        .distinct()
                        .sorted()
                val bindings = VkVertexInputBindingDescription.calloc(bindingIndices.size, stack)
                bindingIndices.forEachIndexed { slot, bindingIndex ->
                    bindings[slot]
                        .binding(bindingIndex)
                        .stride(vertexLayout.stride)
                        .inputRate(VK10.VK_VERTEX_INPUT_RATE_VERTEX)
                }
                val attributes = VkVertexInputAttributeDescription.calloc(vertexLayout.attributes.size, stack)
                vertexLayout.attributes.forEachIndexed { slot, attribute ->
                    attributes[slot]
                        .location(attribute.location)
                        .binding(attribute.binding)
                        .format(VulkanMapping.format(attribute.format))
                        .offset(attribute.offsetBytes)
                }
                vertexInput.pVertexBindingDescriptions(bindings)
                vertexInput.pVertexAttributeDescriptions(attributes)
            }

            val inputAssembly =
                VkPipelineInputAssemblyStateCreateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO)
                    .topology(VulkanMapping.topology(config.topology))
                    .primitiveRestartEnable(false)

            val viewportState =
                VkPipelineViewportStateCreateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO)
                    .viewportCount(1)
                    .scissorCount(1)

            val rasterization =
                VkPipelineRasterizationStateCreateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO)
                    .depthClampEnable(false)
                    .rasterizerDiscardEnable(false)
                    .polygonMode(VulkanMapping.polygonMode(config.raster.polygonMode))
                    .cullMode(VulkanMapping.cullMode(config.raster.cullMode))
                    .frontFace(VulkanMapping.frontFace(config.raster.frontFace))
                    .depthBiasEnable(
                        config.depthStencil.depthBiasConstant != 0f || config.depthStencil.depthBiasSlope != 0f,
                    ).depthBiasConstantFactor(config.depthStencil.depthBiasConstant)
                    .depthBiasSlopeFactor(config.depthStencil.depthBiasSlope)
                    .lineWidth(config.raster.lineWidth)

            val multisample =
                VkPipelineMultisampleStateCreateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO)
                    .rasterizationSamples(VulkanRenderPass.sampleCountBit(config.sampleCount))
                    .sampleShadingEnable(false)

            val depthStencil =
                VkPipelineDepthStencilStateCreateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO)
                    .depthTestEnable(config.depthStencil.depthTest && config.depthFormat != null)
                    .depthWriteEnable(config.depthStencil.depthWrite && config.depthFormat != null)
                    .depthCompareOp(VulkanMapping.compareOp(config.depthStencil.depthCompare))
                    .depthBoundsTestEnable(false)
                    .stencilTestEnable(config.depthStencil.stencilTest)
                    .minDepthBounds(0f)
                    .maxDepthBounds(1f)

            val blendAttachments = VkPipelineColorBlendAttachmentState.calloc(config.colorFormats.size, stack)
            for (slot in config.colorFormats.indices) {
                blendAttachments[slot]
                    .blendEnable(config.blend.enabled)
                    .srcColorBlendFactor(VulkanMapping.blendFactor(config.blend.srcColor))
                    .dstColorBlendFactor(VulkanMapping.blendFactor(config.blend.dstColor))
                    .colorBlendOp(VulkanMapping.blendOp(config.blend.colorOp))
                    .srcAlphaBlendFactor(VulkanMapping.blendFactor(config.blend.srcAlpha))
                    .dstAlphaBlendFactor(VulkanMapping.blendFactor(config.blend.dstAlpha))
                    .alphaBlendOp(VulkanMapping.blendOp(config.blend.alphaOp))
                    .colorWriteMask(config.blend.writeMask)
            }
            val colorBlend =
                VkPipelineColorBlendStateCreateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO)
                    .logicOpEnable(false)
                    .pAttachments(blendAttachments)

            val dynamicStates = stack.mallocInt(2)
            dynamicStates.put(0, VK10.VK_DYNAMIC_STATE_VIEWPORT)
            dynamicStates.put(1, VK10.VK_DYNAMIC_STATE_SCISSOR)
            val dynamicState =
                VkPipelineDynamicStateCreateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO)
                    .pDynamicStates(dynamicStates)

            val createInfo =
                VkGraphicsPipelineCreateInfo
                    .calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO)
                    .pStages(stages)
                    .pVertexInputState(vertexInput)
                    .pInputAssemblyState(inputAssembly)
                    .pViewportState(viewportState)
                    .pRasterizationState(rasterization)
                    .pMultisampleState(multisample)
                    .pDepthStencilState(depthStencil)
                    .pColorBlendState(colorBlend)
                    .pDynamicState(dynamicState)
                    .layout(layout.handle)
                    .subpass(0)
            if (config.dynamicRendering) {
                val colorFormats = stack.mallocInt(config.colorFormats.size)
                config.colorFormats.forEach { colorFormats.put(it) }
                colorFormats.flip()
                val renderingInfo =
                    VkPipelineRenderingCreateInfo
                        .calloc(stack)
                        .sType(VK13.VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO)
                        .pColorAttachmentFormats(colorFormats)
                        .depthAttachmentFormat(config.depthFormat ?: VK10.VK_FORMAT_UNDEFINED)
                        .stencilAttachmentFormat(VK10.VK_FORMAT_UNDEFINED)
                createInfo.pNext(renderingInfo.address())
                createInfo.renderPass(VK10.VK_NULL_HANDLE)
            } else {
                createInfo.renderPass(renderPass!!.handle)
            }
            val pipelinePointer = stack.mallocLong(1)
            checkVk(
                VK10.vkCreateGraphicsPipelines(
                    backend.device,
                    cache?.handle ?: VK10.VK_NULL_HANDLE,
                    createInfo,
                    null,
                    pipelinePointer,
                ),
                "vkCreateGraphicsPipelines(colorFormats=${config.colorFormats}, " +
                    "depthFormat=${config.depthFormat}, dynamicRendering=${config.dynamicRendering}, " +
                    "device='${backend.deviceInfo.name}')",
            )
            return VulkanGraphicsPipeline(backend, pipelinePointer[0], layout, config)
        }
    }

    /** Records dynamic viewport + scissor for the full extent. */
    public fun setViewportAndScissor(
        commandBuffer: VkCommandBuffer,
        width: Int,
        height: Int,
    ) {
        setViewportRect(commandBuffer, 0, 0, width, height)
    }

    /** Viewport+scissor at an offset (shadow atlas cascade rects). */
    public fun setViewportRect(
        commandBuffer: VkCommandBuffer,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
    ) {
        require(width > 0 && height > 0) { "viewport extent must be positive" }
        MemoryStack.stackPush().use { stack ->
            val viewport =
                VkViewport
                    .calloc(1, stack)
                    .x(x.toFloat())
                    .y(y.toFloat())
                    .width(width.toFloat())
                    .height(height.toFloat())
                    .minDepth(0f)
                    .maxDepth(1f)
            VK10.vkCmdSetViewport(commandBuffer, 0, viewport)
            val scissor = VkRect2D.calloc(1, stack)
            scissor.offset().x(x).y(y)
            scissor.extent().width(width).height(height)
            VK10.vkCmdSetScissor(commandBuffer, 0, scissor)
        }
    }

    /**
     * Begins dynamic rendering into [colorView] (+ optional [depthView]).
     * The caller owns layout transitions: color must be in
     * COLOR_ATTACHMENT_OPTIMAL, depth in DEPTH_STENCIL_ATTACHMENT_OPTIMAL.
     */
    public fun beginDynamicRendering(
        commandBuffer: VkCommandBuffer,
        colorView: Long,
        depthView: Long,
        width: Int,
        height: Int,
        clearColor: FloatArray,
        clearDepth: Float = 1f,
        depthStoreOp: Int = VK10.VK_ATTACHMENT_STORE_OP_DONT_CARE,
        depthLoadOp: Int = VK10.VK_ATTACHMENT_LOAD_OP_CLEAR,
    ) {
        require(clearColor.size == 4) { "clearColor must be RGBA" }
        MemoryStack.stackPush().use { stack ->
            // colorView == VK_NULL_HANDLE means depth-only rendering
            // (shadow cascades): no color attachments at all.
            val colorAttachment =
                if (colorView == VK10.VK_NULL_HANDLE) {
                    null
                } else {
                    VkRenderingAttachmentInfo
                        .calloc(1, stack)
                        .sType(VK13.VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO)
                        .imageView(colorView)
                        .imageLayout(VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_CLEAR)
                        .storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE)
                        .also { attachment ->
                            attachment.clearValue().color().float32(0, clearColor[0])
                            attachment.clearValue().color().float32(1, clearColor[1])
                            attachment.clearValue().color().float32(2, clearColor[2])
                            attachment.clearValue().color().float32(3, clearColor[3])
                        }
                }
            val renderingInfo =
                VkRenderingInfo
                    .calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_RENDERING_INFO)
                    .layerCount(1)
            if (colorAttachment != null) {
                renderingInfo.pColorAttachments(colorAttachment)
            }
            renderingInfo
                .renderArea()
                .offset()
                .x(0)
                .y(0)
            renderingInfo
                .renderArea()
                .extent()
                .width(width)
                .height(height)
            if (depthView != VK10.VK_NULL_HANDLE) {
                val depthAttachment =
                    VkRenderingAttachmentInfo
                        .calloc(stack)
                        .sType(VK13.VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO)
                        .imageView(depthView)
                        .imageLayout(VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                        .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_CLEAR)
                        .storeOp(depthStoreOp)
                depthAttachment
                    .clearValue()
                    .depthStencil()
                    .depth(clearDepth)
                    .stencil(0)
                renderingInfo.pDepthAttachment(depthAttachment)
            }
            VK13.vkCmdBeginRendering(commandBuffer, renderingInfo)
        }
    }

    /**
     * Begins dynamic rendering into several color attachments (MRT:
     * velocity + object id in the wave-9 prepass) with a per-attachment
     * clear colour, plus optional depth. Attachments must already be in
     * COLOR_ATTACHMENT_OPTIMAL / DEPTH_STENCIL_ATTACHMENT_OPTIMAL.
     */
    @Suppress("LongParameterList")
    public fun beginDynamicRenderingMrt(
        commandBuffer: VkCommandBuffer,
        colorViews: List<Long>,
        clearColors: List<FloatArray>,
        depthView: Long,
        width: Int,
        height: Int,
        clearDepth: Float = 1f,
        depthStoreOp: Int = VK10.VK_ATTACHMENT_STORE_OP_DONT_CARE,
        depthLoadOp: Int = VK10.VK_ATTACHMENT_LOAD_OP_CLEAR,
    ) {
        require(colorViews.isNotEmpty()) { "MRT needs at least one color attachment" }
        require(colorViews.size == clearColors.size) {
            "MRT views ${colorViews.size} != clear colours ${clearColors.size}"
        }
        require(clearColors.all { it.size == 4 }) { "clear colours must be RGBA" }
        MemoryStack.stackPush().use { stack ->
            val colorAttachments = VkRenderingAttachmentInfo.calloc(colorViews.size, stack)
            colorViews.forEachIndexed { index, view ->
                val attachment =
                    colorAttachments[index]
                        .sType(VK13.VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO)
                        .imageView(view)
                        .imageLayout(VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_CLEAR)
                        .storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE)
                for (channel in 0..3) {
                    attachment.clearValue().color().float32(channel, clearColors[index][channel])
                }
            }
            val renderingInfo =
                VkRenderingInfo
                    .calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_RENDERING_INFO)
                    .layerCount(1)
                    .pColorAttachments(colorAttachments)
            renderingInfo
                .renderArea()
                .offset()
                .x(0)
                .y(0)
            renderingInfo
                .renderArea()
                .extent()
                .width(width)
                .height(height)
            if (depthView != VK10.VK_NULL_HANDLE) {
                val depthAttachment =
                    VkRenderingAttachmentInfo
                        .calloc(stack)
                        .sType(VK13.VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO)
                        .imageView(depthView)
                        .imageLayout(VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                        .loadOp(depthLoadOp)
                        .storeOp(depthStoreOp)
                depthAttachment
                    .clearValue()
                    .depthStencil()
                    .depth(clearDepth)
                    .stencil(0)
                renderingInfo.pDepthAttachment(depthAttachment)
            }
            VK13.vkCmdBeginRendering(commandBuffer, renderingInfo)
        }
    }

    /**
     * Clears the depth attachment inside [rects] (x, y, width, height
     * texels) of the active rendering scope. This is what lets cached
     * shadow cascades keep their atlas quadrant while redrawn cascades
     * clear only their own rect (wave-9 CSM cache on device).
     */
    public fun clearDepthRects(
        commandBuffer: VkCommandBuffer,
        rects: List<IntArray>,
        clearDepth: Float = 1f,
    ) {
        if (rects.isEmpty()) return
        require(rects.all { it.size == 4 }) { "clear rects must be x/y/width/height" }
        MemoryStack.stackPush().use { stack ->
            val attachment =
                VkClearAttachment
                    .calloc(1, stack)
                    .aspectMask(VK10.VK_IMAGE_ASPECT_DEPTH_BIT)
            attachment
                .clearValue()
                .depthStencil()
                .depth(clearDepth)
                .stencil(0)
            val clearRects = VkClearRect.calloc(rects.size, stack)
            rects.forEachIndexed { index, rect ->
                clearRects[index]
                    .baseArrayLayer(0)
                    .layerCount(1)
                clearRects[index]
                    .rect()
                    .offset()
                    .x(rect[0])
                    .y(rect[1])
                clearRects[index]
                    .rect()
                    .extent()
                    .width(rect[2])
                    .height(rect[3])
            }
            VK10.vkCmdClearAttachments(commandBuffer, attachment, clearRects)
        }
    }

    /** Clears one color attachment inside [rects] of the active scope. */
    public fun clearColorRects(
        commandBuffer: VkCommandBuffer,
        attachmentIndex: Int,
        rects: List<IntArray>,
        clearColor: FloatArray,
    ) {
        if (rects.isEmpty()) return
        require(clearColor.size == 4) { "clearColor must be RGBA" }
        require(rects.all { it.size == 4 }) { "clear rects must be x/y/width/height" }
        MemoryStack.stackPush().use { stack ->
            val attachment =
                VkClearAttachment
                    .calloc(1, stack)
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .colorAttachment(attachmentIndex)
            for (channel in 0..3) {
                attachment.clearValue().color().float32(channel, clearColor[channel])
            }
            val clearRects = VkClearRect.calloc(rects.size, stack)
            rects.forEachIndexed { index, rect ->
                clearRects[index]
                    .baseArrayLayer(0)
                    .layerCount(1)
                clearRects[index]
                    .rect()
                    .offset()
                    .x(rect[0])
                    .y(rect[1])
                clearRects[index]
                    .rect()
                    .extent()
                    .width(rect[2])
                    .height(rect[3])
            }
            VK10.vkCmdClearAttachments(commandBuffer, attachment, clearRects)
        }
    }

    public fun endDynamicRendering(commandBuffer: VkCommandBuffer) {
        VK13.vkCmdEndRendering(commandBuffer)
    }
}
