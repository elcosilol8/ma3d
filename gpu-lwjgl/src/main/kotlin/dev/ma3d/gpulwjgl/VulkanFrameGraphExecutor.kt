package dev.ma3d.gpulwjgl

import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferMemoryBarrier
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkImageMemoryBarrier

/*
 * Frame-graph execution on Vulkan: turns a CompiledGraph's synthesized
 * barriers into real vkCmdPipelineBarrier calls and runs pass
 * callbacks in compiled order.
 *
 * The presenter builds its frame as a graph (cluster upload -> opaque
 * PBR -> present) and records through this executor, so layout
 * transitions come from the graph compiler — one definition, tested
 * as data — instead of hand-written barrier calls scattered through
 * the presenter. Resources are bound by name to real image/buffer
 * handles each frame (swapchain images change per acquire); a barrier
 * for an unbound resource is an error, never silently dropped.
 */

/** A real GPU resource bound to a graph resource name. */
public sealed interface GraphBinding {
    public data class Image(
        public val handle: Long,
        public val aspectMask: Int,
        /** Tracked-layout sink: updated as barriers are recorded. */
        public val onLayoutChanged: ((Int) -> Unit)? = null,
    ) : GraphBinding

    public data class Buffer(
        public val handle: Long,
        public val sizeBytes: Long,
        public val offsetBytes: Long = 0,
    ) : GraphBinding
}

/** What one graph execution recorded. */
public data class GraphExecutionReport(
    public val passesExecuted: List<String>,
    public val barriersRecorded: Int,
    public val imageBarriers: Int,
    public val bufferBarriers: Int,
    public val estimatedMicros: Int,
) {
    public fun describe(): String =
        "graph executed passes=$passesExecuted barriers=$barriersRecorded " +
            "(image=$imageBarriers buffer=$bufferBarriers) est=${estimatedMicros}us"
}

/** Thrown when a barrier or pass references an unbound resource. */
public class GraphBindingException(
    message: String,
) : RuntimeException(message)

/**
 * Records [CompiledGraph] barriers and pass work into a command
 * buffer. Bindings are supplied per execution because swapchain
 * images rotate; pass callbacks receive the command buffer with all
 * barriers for that pass already recorded.
 */
public class VulkanFrameGraphExecutor(
    public val graph: CompiledGraph,
) {
    /**
     * Records barriers before [passName] only. The presenter uses this
     * form because pass bodies interleave with swapchain acquire /
     * dynamic-rendering begin-end calls it owns.
     */
    public fun recordBarriersBefore(
        commandBuffer: VkCommandBuffer,
        passName: String,
        bindings: Map<String, GraphBinding>,
    ): Int {
        val barriers = graph.barriersBefore(passName)
        if (barriers.isEmpty()) return 0
        recordBarriers(commandBuffer, barriers, bindings)
        return barriers.size
    }

    /**
     * Pure pre-flight check: every pass has work (or is external) and
     * every barrier resource is bound. [execute] runs this first so a
     * misconfigured graph fails before recording anything.
     */
    public fun validateExecution(
        bindings: Map<String, GraphBinding>,
        externalPasses: Set<String> = emptySet(),
        passWork: Map<String, (VkCommandBuffer) -> Unit>,
    ): List<String> {
        val errors = mutableListOf<String>()
        for (pass in graph.orderedPasses) {
            if (pass.name !in passWork && pass.name !in externalPasses) {
                errors +=
                    "frame graph pass '${pass.name}' has no work callback and is not " +
                    "declared external; refusing to skip it silently"
            }
        }
        for (barrier in graph.barriers) {
            if (barrier.resource !in bindings) {
                errors +=
                    "frame graph barrier for '${barrier.resource}' before " +
                    "'${barrier.beforePass}' has no bound GPU resource"
            }
        }
        return errors
    }

    /**
     * Full execution: for each pass in compiled order, record its
     * barriers then invoke its callback. Passes without a callback are
     * an error unless listed in [externalPasses] (work recorded by the
     * caller, e.g. present) — a graph pass must never vanish silently.
     */

    public fun execute(
        commandBuffer: VkCommandBuffer,
        bindings: Map<String, GraphBinding>,
        externalPasses: Set<String> = emptySet(),
        passWork: Map<String, (VkCommandBuffer) -> Unit>,
    ): GraphExecutionReport {
        val errors = validateExecution(bindings, externalPasses, passWork)
        if (errors.isNotEmpty()) {
            throw GraphBindingException(errors.joinToString(separator = "; "))
        }
        val executed = mutableListOf<String>()
        var imageBarriers = 0
        var bufferBarriers = 0
        for (pass in graph.orderedPasses) {
            val barriers = graph.barriersBefore(pass.name)
            val counts = recordBarriers(commandBuffer, barriers, bindings)
            imageBarriers += counts.first
            bufferBarriers += counts.second
            val work = passWork[pass.name]
            when {
                work != null -> {
                    work(commandBuffer)
                    executed += pass.name
                }
                pass.name in externalPasses -> executed += pass.name + " (external)"
                else ->
                    throw GraphBindingException(
                        "frame graph pass '${pass.name}' has no work callback and is not " +
                            "declared external; refusing to skip it silently",
                    )
            }
        }
        return GraphExecutionReport(
            passesExecuted = executed,
            barriersRecorded = imageBarriers + bufferBarriers,
            imageBarriers = imageBarriers,
            bufferBarriers = bufferBarriers,
            estimatedMicros = graph.estimatedMicros,
        )
    }

    /**
     * Records a barrier batch, grouping by stage masks so each group is
     * one vkCmdPipelineBarrier call. Returns (image, buffer) counts.
     */
    public fun recordBarriers(
        commandBuffer: VkCommandBuffer,
        barriers: List<GraphBarrier>,
        bindings: Map<String, GraphBinding>,
    ): Pair<Int, Int> {
        if (barriers.isEmpty()) return 0 to 0
        var imageCount = 0
        var bufferCount = 0
        val groups = barriers.groupBy { it.srcStageMask to it.dstStageMask }
        for ((stages, group) in groups) {
            MemoryStack.stackPush().use { stack ->
                val imageBarriers =
                    VkImageMemoryBarrier.calloc(group.size, stack)
                val bufferBarriers =
                    VkBufferMemoryBarrier.calloc(group.size, stack)
                var imageIndex = 0
                var bufferIndex = 0
                for (barrier in group) {
                    val binding =
                        bindings[barrier.resource]
                            ?: throw GraphBindingException(
                                "frame graph barrier for '${barrier.resource}' before " +
                                    "'${barrier.beforePass}' has no bound GPU resource",
                            )
                    when (binding) {
                        is GraphBinding.Image -> {
                            val target = imageBarriers[imageIndex++]
                            target
                                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                                .oldLayout(barrier.oldLayout)
                                .newLayout(barrier.newLayout)
                                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                                .image(binding.handle)
                                .srcAccessMask(barrier.srcAccessMask)
                                .dstAccessMask(barrier.dstAccessMask)
                            target
                                .subresourceRange()
                                .aspectMask(binding.aspectMask)
                                .baseMipLevel(0)
                                .levelCount(1)
                                .baseArrayLayer(0)
                                .layerCount(1)
                            binding.onLayoutChanged?.invoke(barrier.newLayout)
                        }
                        is GraphBinding.Buffer -> {
                            val target = bufferBarriers[bufferIndex++]
                            target
                                .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
                                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                                .buffer(binding.handle)
                                .offset(binding.offsetBytes)
                                .size(binding.sizeBytes)
                                .srcAccessMask(barrier.srcAccessMask)
                                .dstAccessMask(barrier.dstAccessMask)
                        }
                    }
                }
                imageBarriers.limit(imageIndex)
                bufferBarriers.limit(bufferIndex)
                VK10.vkCmdPipelineBarrier(
                    commandBuffer,
                    stages.first,
                    stages.second,
                    0,
                    null,
                    if (bufferIndex > 0) bufferBarriers else null,
                    if (imageIndex > 0) imageBarriers else null,
                )
                imageCount += imageIndex
                bufferCount += bufferIndex
            }
        }
        return imageCount to bufferCount
    }

    public companion object {
        /**
         * The presenter's real frame graph: clustered-light SSBOs are
         * written on CPU and read in the fragment (transfer->shader
         * hazard), opaque PBR writes swapchain colour + depth, present
         * hands the image to the compositor. Shadow cascades and Hi-Z
         * join this graph when their passes land; until then the graph
         * declares exactly what the presenter records — no phantom
         * passes.
         */
        public fun presenterGraph(
            width: Int,
            height: Int,
            vtEnabled: Boolean = false,
            particlesEnabled: Boolean = false,
        ): CompiledGraph {
            require(width > 0 && height > 0) { "presenter extent must be positive" }
            val graph = RenderGraph()
            graph.resource(
                GraphResource(
                    name = "swapchain",
                    kind = GraphResourceKind.COLOR_IMAGE,
                    width = width,
                    height = height,
                    imported = true,
                    initialLayout = VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                ),
            )
            graph.depthTarget("depth", width, height)
            graph.resource(
                GraphResource(
                    name = "shadowAtlas",
                    kind = GraphResourceKind.DEPTH_IMAGE,
                    width = VulkanShaderLayout.SHADOW_ATLAS_SIZE,
                    height = VulkanShaderLayout.SHADOW_ATLAS_SIZE,
                    imported = true,
                    // Wave-9 CSM cache: the atlas starts (and ends
                    // each frame) in SHADER_READ_ONLY with cached
                    // cascade depth intact; UNDEFINED here would
                    // discard cached quadrants on the barrier.
                    initialLayout = VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                ),
            )
            graph.buffer(
                "clusterLights",
                ClusteredPbrConfig.lightBufferBytes,
                imported = true,
            )
            graph.buffer(
                "clusterIndices",
                ClusteredPbrConfig.indexBufferBytes,
                imported = true,
            )
            if (vtEnabled) {
                graph.buffer("vtPageTable", 64L * 1024L, imported = true)
            }
            if (particlesEnabled) {
                graph.buffer("particleBuffer", 64L * 1024L, imported = true)
            }
            if (vtEnabled) {
                graph.pass(
                    GraphPass(
                        name = "vtStreaming",
                        writes = listOf(GraphUse("vtPageTable", GraphAccess.COMPUTE_WRITE)),
                        estimatedMicros = 500,
                    ),
                )
            }
            graph.pass(
                GraphPass(
                    name = "shadowCascades",
                    writes = listOf(GraphUse("shadowAtlas", GraphAccess.DEPTH_WRITE)),
                    estimatedMicros = 1600,
                ),
            )
            graph.pass(
                GraphPass(
                    name = "clusterUpload",
                    writes =
                        listOf(
                            GraphUse("clusterLights", GraphAccess.TRANSFER_WRITE),
                            GraphUse("clusterIndices", GraphAccess.TRANSFER_WRITE),
                        ),
                    estimatedMicros = 80,
                ),
            )
            if (particlesEnabled) {
                graph.pass(
                    GraphPass(
                        name = "particleSimulate",
                        reads = listOf(GraphUse("particleBuffer", GraphAccess.COMPUTE_READ)),
                        writes = listOf(GraphUse("particleBuffer", GraphAccess.COMPUTE_WRITE)),
                        estimatedMicros = 700,
                    ),
                )
            }
            graph.pass(
                GraphPass(
                    name = "opaquePbr",
                    reads =
                        listOf(
                            GraphUse("clusterLights", GraphAccess.SHADER_READ),
                            GraphUse("clusterIndices", GraphAccess.SHADER_READ),
                            GraphUse("shadowAtlas", GraphAccess.SHADER_READ),
                        ) +
                            if (vtEnabled) {
                                listOf(GraphUse("vtPageTable", GraphAccess.SHADER_READ))
                            } else {
                                emptyList()
                            } +
                            if (particlesEnabled) {
                                listOf(GraphUse("particleBuffer", GraphAccess.SHADER_READ))
                            } else {
                                emptyList()
                            },
                    writes =
                        listOf(
                            GraphUse("swapchain", GraphAccess.COLOR_WRITE),
                            GraphUse("depth", GraphAccess.DEPTH_WRITE),
                        ),
                    estimatedMicros = 2400,
                ),
            )
            graph.pass(
                GraphPass(
                    name = "present",
                    reads = listOf(GraphUse("swapchain", GraphAccess.PRESENT)),
                    hasSideEffects = true,
                    estimatedMicros = 60,
                ),
            )
            val errors = graph.validate()
            check(errors.isEmpty()) { "presenter graph invalid: $errors" }
            return graph.compile()
        }

        /** Offscreen capture graph: opaque PBR then transfer readback. */
        public fun offscreenGraph(
            width: Int,
            height: Int,
        ): CompiledGraph {
            require(width > 0 && height > 0) { "offscreen extent must be positive" }
            val graph = RenderGraph()
            graph.colorTarget("color", width, height)
            graph.depthTarget("depth", width, height)
            graph.buffer(
                "clusterLights",
                ClusteredPbrConfig.lightBufferBytes,
                imported = true,
            )
            graph.buffer(
                "clusterIndices",
                ClusteredPbrConfig.indexBufferBytes,
                imported = true,
            )
            graph.buffer("readback", width.toLong() * height * 4L, imported = true)
            graph.pass(
                GraphPass(
                    name = "clusterUpload",
                    writes =
                        listOf(
                            GraphUse("clusterLights", GraphAccess.TRANSFER_WRITE),
                            GraphUse("clusterIndices", GraphAccess.TRANSFER_WRITE),
                        ),
                    estimatedMicros = 80,
                ),
            )
            graph.pass(
                GraphPass(
                    name = "opaquePbr",
                    reads =
                        listOf(
                            GraphUse("clusterLights", GraphAccess.SHADER_READ),
                            GraphUse("clusterIndices", GraphAccess.SHADER_READ),
                        ),
                    writes =
                        listOf(
                            GraphUse("color", GraphAccess.COLOR_WRITE),
                            GraphUse("depth", GraphAccess.DEPTH_WRITE),
                        ),
                    estimatedMicros = 2400,
                ),
            )
            graph.pass(
                GraphPass(
                    name = "readback",
                    reads = listOf(GraphUse("color", GraphAccess.TRANSFER_READ)),
                    writes = listOf(GraphUse("readback", GraphAccess.TRANSFER_WRITE)),
                    hasSideEffects = true,
                    estimatedMicros = 400,
                ),
            )
            val errors = graph.validate()
            check(errors.isEmpty()) { "offscreen graph invalid: $errors" }
            return graph.compile()
        }
    }
}
