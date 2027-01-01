package dev.ma3d.gpulwjgl

import org.lwjgl.vulkan.VK10

/*
 * Frame graph for the GPU renderer: passes declare the resources they
 * read and write, the graph orders them, culls passes whose outputs
 * nobody consumes, synthesizes the layout barriers between passes and
 * plans transient-memory aliasing.
 *
 * This is the piece that lets shadow cascades, clustered-light
 * assignment, the post chain and particle simulation compose without
 * each pass hand-writing barriers against every other pass — the exact
 * class of bug behind the compute storage-image trouble. The graph is
 * pure planning: it emits [GraphBarrier]s (image layout + stage/access
 * masks) that the Vulkan recorder turns into vkCmdPipelineBarrier calls
 * and the GL recorder maps to glMemoryBarrier bits, so both backends
 * share one synchronization definition.
 */

/** How a pass touches a resource. */
public enum class GraphAccess {
    /** Sampled / uniform read in a shader stage. */
    SHADER_READ,

    /** Storage image/buffer read in compute. */
    COMPUTE_READ,

    /** Storage image/buffer write in compute. */
    COMPUTE_WRITE,

    /** Color attachment write (rendering). */
    COLOR_WRITE,

    /** Depth attachment write (shadow maps, depth prepass). */
    DEPTH_WRITE,

    /** Depth attachment read (depth test without write). */
    DEPTH_READ,

    /** Transfer source (readback, blit source). */
    TRANSFER_READ,

    /** Transfer destination (upload, blit destination). */
    TRANSFER_WRITE,

    /** Presentation (swapchain image handed to the compositor). */
    PRESENT,
}

/** Resource flavour; drives layout choice and aliasing compatibility. */
public enum class GraphResourceKind {
    COLOR_IMAGE,
    DEPTH_IMAGE,
    STORAGE_IMAGE,
    BUFFER,
}

/** One transient or imported resource in the graph. */
public data class GraphResource(
    public val name: String,
    public val kind: GraphResourceKind,
    public val width: Int = 0,
    public val height: Int = 0,
    /** Bytes the resource occupies; aliasing never overlaps live ranges. */
    public val sizeBytes: Long = 0L,
    /** Imported resources (swapchain, history) are never culled/aliased. */
    public val imported: Boolean = false,
    /** Layout the resource starts the frame in. */
    public val initialLayout: Int = VK10.VK_IMAGE_LAYOUT_UNDEFINED,
) {
    init {
        require(name.isNotBlank()) { "resource name must not be blank" }
        require(sizeBytes >= 0L) { "sizeBytes must be >= 0" }
    }

    public val isImage: Boolean
        get() = kind != GraphResourceKind.BUFFER
}

/** One use of a resource by a pass. */
public data class GraphUse(
    public val resource: String,
    public val access: GraphAccess,
)

/** One render/compute/transfer pass. */
public data class GraphPass(
    public val name: String,
    public val reads: List<GraphUse> = emptyList(),
    public val writes: List<GraphUse> = emptyList(),
    /** Side-effect passes (present, readback) survive culling. */
    public val hasSideEffects: Boolean = false,
    /** Estimated GPU cost, for the frame budget report. */
    public val estimatedMicros: Int = 0,
) {
    init {
        require(name.isNotBlank()) { "pass name must not be blank" }
        require(estimatedMicros >= 0) { "estimatedMicros must be >= 0" }
    }

    public val uses: List<GraphUse>
        get() = reads + writes

    public fun writesResource(resource: String): Boolean = writes.any { it.resource == resource }

    public fun readsResource(resource: String): Boolean = reads.any { it.resource == resource }
}

/** A synthesized barrier to record before a pass. */
public data class GraphBarrier(
    public val resource: String,
    public val beforePass: String,
    public val oldLayout: Int,
    public val newLayout: Int,
    public val srcStageMask: Int,
    public val dstStageMask: Int,
    public val srcAccessMask: Int,
    public val dstAccessMask: Int,
) {
    public fun toImageBarrierPlan(): ImageBarrierPlan =
        ImageBarrierPlan(oldLayout, newLayout, srcStageMask, dstStageMask, srcAccessMask, dstAccessMask)

    public fun describe(): String =
        "barrier $resource before '$beforePass': layout $oldLayout->$newLayout " +
            "stage 0x${srcStageMask.toString(16)}->0x${dstStageMask.toString(16)} " +
            "access 0x${srcAccessMask.toString(16)}->0x${dstAccessMask.toString(16)}"
}

/** Live range of a transient resource in pass-index space. */
public data class ResourceLifetime(
    public val resource: String,
    public val firstUsePass: Int,
    public val lastUsePass: Int,
    public val sizeBytes: Long,
) {
    public fun overlaps(other: ResourceLifetime): Boolean = firstUsePass <= other.lastUsePass && other.firstUsePass <= lastUsePass
}

/** Aliasing assignment: transient resources sharing one memory block. */
public data class AliasBlock(
    public val blockIndex: Int,
    public val resources: List<String>,
    public val sizeBytes: Long,
)

/** Compiled graph: execution order, barriers, lifetimes, aliasing. */
public data class CompiledGraph(
    public val orderedPasses: List<GraphPass>,
    public val culledPasses: List<String>,
    public val barriers: List<GraphBarrier>,
    public val lifetimes: List<ResourceLifetime>,
    public val aliasBlocks: List<AliasBlock>,
    /** Peak transient bytes with aliasing applied. */
    public val peakTransientBytes: Long,
    /** Sum of transient sizes without aliasing (the saving baseline). */
    public val unaliasedTransientBytes: Long,
    public val estimatedMicros: Int,
) {
    public fun barriersBefore(passName: String): List<GraphBarrier> = barriers.filter { it.beforePass == passName }

    public fun describe(): String =
        buildString {
            append("frame graph: ").append(orderedPasses.size).append(" passes")
            if (culledPasses.isNotEmpty()) append(", culled ").append(culledPasses)
            append(", ").append(barriers.size).append(" barriers")
            append(", transient peak ").append(peakTransientBytes).append("B")
            append(" (unaliased ").append(unaliasedTransientBytes).append("B)")
            append(", est ").append(estimatedMicros).append("us")
            for (pass in orderedPasses) {
                append('\n').append("  ").append(pass.name)
                for (barrier in barriersBefore(pass.name)) {
                    append('\n').append("    ").append(barrier.describe())
                }
            }
        }
}

/** Layout/stage/access mapping for one access kind. Pure and shared. */
public object GraphAccessMapping {
    public fun layoutFor(
        kind: GraphResourceKind,
        access: GraphAccess,
    ): Int =
        when (access) {
            GraphAccess.COLOR_WRITE -> VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL
            GraphAccess.DEPTH_WRITE -> VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
            GraphAccess.DEPTH_READ -> VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL
            GraphAccess.SHADER_READ -> VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
            GraphAccess.COMPUTE_READ, GraphAccess.COMPUTE_WRITE -> VK10.VK_IMAGE_LAYOUT_GENERAL
            GraphAccess.TRANSFER_READ -> VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
            GraphAccess.TRANSFER_WRITE -> VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL
            GraphAccess.PRESENT -> VulkanMapping.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR
        }.let { layout ->
            // Buffers have no layout; keep GENERAL as the neutral marker.
            if (kind == GraphResourceKind.BUFFER) VK10.VK_IMAGE_LAYOUT_GENERAL else layout
        }

    public fun stageFor(access: GraphAccess): Int =
        when (access) {
            GraphAccess.SHADER_READ -> VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
            GraphAccess.COMPUTE_READ, GraphAccess.COMPUTE_WRITE ->
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
            GraphAccess.COLOR_WRITE -> VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
            GraphAccess.DEPTH_WRITE, GraphAccess.DEPTH_READ ->
                VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT or
                    VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
            GraphAccess.TRANSFER_READ, GraphAccess.TRANSFER_WRITE ->
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT
            GraphAccess.PRESENT -> VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT
        }

    public fun accessMaskFor(access: GraphAccess): Int =
        when (access) {
            GraphAccess.SHADER_READ, GraphAccess.COMPUTE_READ -> VK10.VK_ACCESS_SHADER_READ_BIT
            GraphAccess.COMPUTE_WRITE -> VK10.VK_ACCESS_SHADER_WRITE_BIT
            GraphAccess.COLOR_WRITE ->
                VK10.VK_ACCESS_COLOR_ATTACHMENT_READ_BIT or
                    VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
            GraphAccess.DEPTH_WRITE ->
                VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT or
                    VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
            GraphAccess.DEPTH_READ -> VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
            GraphAccess.TRANSFER_READ -> VK10.VK_ACCESS_TRANSFER_READ_BIT
            GraphAccess.TRANSFER_WRITE -> VK10.VK_ACCESS_TRANSFER_WRITE_BIT
            GraphAccess.PRESENT -> 0
        }

    public fun isWrite(access: GraphAccess): Boolean =
        access in
            setOf(
                GraphAccess.COMPUTE_WRITE,
                GraphAccess.COLOR_WRITE,
                GraphAccess.DEPTH_WRITE,
                GraphAccess.TRANSFER_WRITE,
            )

    /**
     * Whether moving from [from] to [to] needs a barrier at all.
     * Read-after-read in the same layout is free; anything involving a
     * write or a layout change is not.
     */
    public fun needsBarrier(
        kind: GraphResourceKind,
        from: GraphAccess?,
        to: GraphAccess,
    ): Boolean {
        if (from == null) return true
        if (layoutFor(kind, from) != layoutFor(kind, to)) return true
        return isWrite(from) || isWrite(to)
    }
}

/**
 * Builder + compiler. Passes are added in declaration order; the
 * compiler topologically sorts by resource dependencies (stable for
 * equal ranks, so declaration order breaks ties deterministically),
 * culls passes that feed nothing, then walks the order tracking each
 * resource's current access to synthesize barriers.
 */
public class RenderGraph {
    private val resources: LinkedHashMap<String, GraphResource> = linkedMapOf()
    private val passes: MutableList<GraphPass> = mutableListOf()

    public fun resource(resource: GraphResource): RenderGraph {
        require(resource.name !in resources) { "duplicate graph resource '${resource.name}'" }
        resources[resource.name] = resource
        return this
    }

    public fun pass(pass: GraphPass): RenderGraph {
        require(passes.none { it.name == pass.name }) { "duplicate graph pass '${pass.name}'" }
        passes += pass
        return this
    }

    /** Convenience: declares a transient color image sized to the frame. */
    public fun colorTarget(
        name: String,
        width: Int,
        height: Int,
        bytesPerPixel: Int = 4,
    ): RenderGraph =
        resource(
            GraphResource(
                name = name,
                kind = GraphResourceKind.COLOR_IMAGE,
                width = width,
                height = height,
                sizeBytes = width.toLong() * height.toLong() * bytesPerPixel.toLong(),
            ),
        )

    public fun depthTarget(
        name: String,
        width: Int,
        height: Int,
    ): RenderGraph =
        resource(
            GraphResource(
                name = name,
                kind = GraphResourceKind.DEPTH_IMAGE,
                width = width,
                height = height,
                sizeBytes = width.toLong() * height.toLong() * 4L,
            ),
        )

    public fun storageImage(
        name: String,
        width: Int,
        height: Int,
        bytesPerPixel: Int = 8,
    ): RenderGraph =
        resource(
            GraphResource(
                name = name,
                kind = GraphResourceKind.STORAGE_IMAGE,
                width = width,
                height = height,
                sizeBytes = width.toLong() * height.toLong() * bytesPerPixel.toLong(),
            ),
        )

    public fun buffer(
        name: String,
        sizeBytes: Long,
        imported: Boolean = false,
    ): RenderGraph =
        resource(
            GraphResource(
                name = name,
                kind = GraphResourceKind.BUFFER,
                sizeBytes = sizeBytes,
                imported = imported,
            ),
        )

    /** Structural validation errors; empty means the graph can compile. */
    public fun validate(): List<String> {
        val errors = mutableListOf<String>()
        for (pass in passes) {
            for (use in pass.uses) {
                val resource = resources[use.resource]
                if (resource == null) {
                    errors += "pass '${pass.name}' uses undeclared resource '${use.resource}'"
                    continue
                }
                if (use.access == GraphAccess.COLOR_WRITE &&
                    resource.kind != GraphResourceKind.COLOR_IMAGE &&
                    resource.kind != GraphResourceKind.STORAGE_IMAGE
                ) {
                    errors += "pass '${pass.name}' color-writes ${resource.kind} '${use.resource}'"
                }
                if ((use.access == GraphAccess.DEPTH_WRITE || use.access == GraphAccess.DEPTH_READ) &&
                    resource.kind != GraphResourceKind.DEPTH_IMAGE
                ) {
                    errors += "pass '${pass.name}' depth-accesses ${resource.kind} '${use.resource}'"
                }
                if (use.access == GraphAccess.PRESENT && !resource.imported) {
                    errors += "pass '${pass.name}' presents transient '${use.resource}'"
                }
            }
            val readNames = pass.reads.map { it.resource }.toSet()
            val writeNames = pass.writes.map { it.resource }.toSet()
            val feedback = readNames intersect writeNames
            // Storage read+write in one compute pass is legal (particles);
            // attachment feedback is not.
            for (name in feedback) {
                val kind = resources[name]?.kind
                if (kind == GraphResourceKind.COLOR_IMAGE || kind == GraphResourceKind.DEPTH_IMAGE) {
                    errors += "pass '${pass.name}' has attachment feedback on '$name'"
                }
            }
        }
        // Every read of a transient must have a writer somewhere.
        val written = passes.flatMap { it.writes.map { use -> use.resource } }.toSet()
        for (pass in passes) {
            for (use in pass.reads) {
                val resource = resources[use.resource] ?: continue
                if (!resource.imported && use.resource !in written) {
                    errors += "pass '${pass.name}' reads '${use.resource}' but no pass writes it"
                }
            }
        }
        return errors
    }

    public fun compile(): CompiledGraph {
        val errors = validate()
        require(errors.isEmpty()) { "invalid frame graph: ${errors.joinToString("; ")}" }
        val live = cullPasses()
        val ordered = topologicalOrder(live)
        val barriers = synthesizeBarriers(ordered)
        val lifetimes = lifetimes(ordered)
        val aliasBlocks = planAliasing(lifetimes)
        val transientBytes =
            lifetimes.sumOf { lifetime ->
                if (resources[lifetime.resource]?.imported == true) 0L else lifetime.sizeBytes
            }
        return CompiledGraph(
            orderedPasses = ordered,
            culledPasses = passes.filter { it !in live }.map { it.name },
            barriers = barriers,
            lifetimes = lifetimes,
            aliasBlocks = aliasBlocks,
            peakTransientBytes = aliasBlocks.sumOf { it.sizeBytes },
            unaliasedTransientBytes = transientBytes,
            estimatedMicros = ordered.sumOf { it.estimatedMicros },
        )
    }

    /**
     * Backward reachability from side-effect passes and passes writing
     * imported resources: a pass survives only if something live reads
     * what it writes (transitively).
     */
    private fun cullPasses(): List<GraphPass> {
        val live = mutableSetOf<GraphPass>()
        val neededResources = mutableSetOf<String>()
        // Seed: side effects + writers of imported resources.
        for (pass in passes) {
            val writesImported =
                pass.writes.any { resources[it.resource]?.imported == true }
            if (pass.hasSideEffects || writesImported) {
                live += pass
                neededResources += pass.reads.map { it.resource }
            }
        }
        var changed = true
        while (changed) {
            changed = false
            for (pass in passes) {
                if (pass in live) continue
                if (pass.writes.any { it.resource in neededResources }) {
                    live += pass
                    neededResources += pass.reads.map { it.resource }
                    changed = true
                }
            }
        }
        return passes.filter { it in live }
    }

    /**
     * Stable Kahn sort: an edge writer -> reader for every resource, and
     * writer -> writer in declaration order (last writer wins semantics
     * stay deterministic).
     */
    private fun topologicalOrder(live: List<GraphPass>): List<GraphPass> {
        val edges = mutableMapOf<GraphPass, MutableSet<GraphPass>>()
        val indegree = live.associateWith { 0 }.toMutableMap()

        fun addEdge(
            from: GraphPass,
            to: GraphPass,
        ) {
            if (from === to) return
            val targets = edges.getOrPut(from) { mutableSetOf() }
            if (targets.add(to)) indegree[to] = (indegree[to] ?: 0) + 1
        }
        for (resource in resources.keys) {
            val writers = live.filter { it.writesResource(resource) }
            val readers = live.filter { it.readsResource(resource) }
            for (writer in writers) {
                for (reader in readers) addEdge(writer, reader)
            }
            for (i in 0 until writers.size - 1) addEdge(writers[i], writers[i + 1])
        }
        val ready = ArrayDeque(live.filter { (indegree[it] ?: 0) == 0 })
        val ordered = mutableListOf<GraphPass>()
        while (ready.isNotEmpty()) {
            val pass = ready.removeFirst()
            ordered += pass
            for (target in edges[pass].orEmpty().sortedBy { live.indexOf(it) }) {
                val remaining = (indegree[target] ?: 0) - 1
                indegree[target] = remaining
                if (remaining == 0) ready.addLast(target)
            }
        }
        require(ordered.size == live.size) {
            val stuck = live.filter { it !in ordered }.map { it.name }
            "frame graph has a dependency cycle involving $stuck"
        }
        return ordered
    }

    private fun synthesizeBarriers(ordered: List<GraphPass>): List<GraphBarrier> {
        val barriers = mutableListOf<GraphBarrier>()
        val currentAccess = mutableMapOf<String, GraphAccess>()
        val currentLayout = mutableMapOf<String, Int>()
        for (pass in ordered) {
            // Reads first, then writes: a pass that samples a resource it
            // also overwrites in compute sees the read barrier first.
            for (use in pass.reads + pass.writes) {
                val resource = resources.getValue(use.resource)
                val previous = currentAccess[use.resource]
                if (!GraphAccessMapping.needsBarrier(resource.kind, previous, use.access)) {
                    currentAccess[use.resource] = use.access
                    continue
                }
                val oldLayout =
                    currentLayout[use.resource]
                        ?: if (resource.imported) {
                            resource.initialLayout
                        } else {
                            VK10.VK_IMAGE_LAYOUT_UNDEFINED
                        }
                val newLayout = GraphAccessMapping.layoutFor(resource.kind, use.access)
                barriers +=
                    GraphBarrier(
                        resource = use.resource,
                        beforePass = pass.name,
                        oldLayout = oldLayout,
                        newLayout = newLayout,
                        srcStageMask =
                            previous?.let { GraphAccessMapping.stageFor(it) }
                                ?: VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                        dstStageMask = GraphAccessMapping.stageFor(use.access),
                        srcAccessMask =
                            if (oldLayout == VK10.VK_IMAGE_LAYOUT_UNDEFINED) {
                                0
                            } else {
                                previous?.let { GraphAccessMapping.accessMaskFor(it) } ?: 0
                            },
                        dstAccessMask = GraphAccessMapping.accessMaskFor(use.access),
                    )
                currentAccess[use.resource] = use.access
                currentLayout[use.resource] = newLayout
            }
        }
        return barriers
    }

    private fun lifetimes(ordered: List<GraphPass>): List<ResourceLifetime> {
        val first = mutableMapOf<String, Int>()
        val last = mutableMapOf<String, Int>()
        ordered.forEachIndexed { index, pass ->
            for (use in pass.uses) {
                if (use.resource !in first) first[use.resource] = index
                last[use.resource] = index
            }
        }
        return first.keys
            .map { name ->
                ResourceLifetime(
                    resource = name,
                    firstUsePass = first.getValue(name),
                    lastUsePass = last.getValue(name),
                    sizeBytes = resources.getValue(name).sizeBytes,
                )
            }.sortedBy { it.firstUsePass }
    }

    /**
     * Greedy interval-graph coloring over transient lifetimes: a resource
     * joins the first block whose current occupants are all dead by its
     * first use and whose kind matches (images never alias buffers, depth
     * never aliases color — different memory-type requirements).
     */
    private fun planAliasing(lifetimes: List<ResourceLifetime>): List<AliasBlock> {
        val blocks = mutableListOf<MutableList<ResourceLifetime>>()
        val blockKinds = mutableListOf<GraphResourceKind>()
        val transients =
            lifetimes
                .filter { resources[it.resource]?.imported != true && it.sizeBytes > 0L }
                .sortedByDescending { it.sizeBytes }
        for (lifetime in transients) {
            val kind = resources.getValue(lifetime.resource).kind
            var placed = false
            for (index in blocks.indices) {
                if (blockKinds[index] != kind) continue
                if (blocks[index].none { it.overlaps(lifetime) }) {
                    blocks[index] += lifetime
                    placed = true
                    break
                }
            }
            if (!placed) {
                blocks += mutableListOf(lifetime)
                blockKinds += kind
            }
        }
        return blocks.mapIndexed { index, occupants ->
            AliasBlock(
                blockIndex = index,
                resources = occupants.map { it.resource },
                sizeBytes = occupants.maxOf { it.sizeBytes },
            )
        }
    }
}

/**
 * The standard Ma3d frame: shadow cascades -> clustered light assignment
 * -> depth prepass -> opaque PBR -> particles -> post chain -> present.
 * One definition shared by the Vulkan presenter, the editor viewport and
 * the budget tests, so the pass order cannot drift between them.
 */
public object StandardFrameGraph {
    @Suppress("LongParameterList")
    private fun declareResources(
        graph: RenderGraph,
        width: Int,
        height: Int,
        shadowMapSize: Int,
        clusterCount: Int,
        maxLightsPerCluster: Int,
        particleCapacity: Int,
        bloomLevels: Int,
    ) {
        graph.resource(
            GraphResource(
                name = "swapchain",
                kind = GraphResourceKind.COLOR_IMAGE,
                width = width,
                height = height,
                imported = true,
                initialLayout = VulkanMapping.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
            ),
        )
        graph.depthTarget("shadowAtlas", shadowMapSize * 2, shadowMapSize * 2)
        graph.buffer("clusterLights", clusterCount.toLong() * (maxLightsPerCluster + 1) * 4L)
        graph.buffer("lightData", 4096L, imported = true)
        graph.depthTarget("depth", width, height)
        graph.storageImage("hdrColor", width, height, bytesPerPixel = 8)
        graph.buffer("particles", particleCapacity.toLong() * 32L)
        graph.buffer("particleIndirect", 64L)
        var bloomWidth = width / 2
        var bloomHeight = height / 2
        for (level in 0 until bloomLevels) {
            graph.storageImage("bloom$level", maxOf(1, bloomWidth), maxOf(1, bloomHeight))
            bloomWidth = maxOf(1, bloomWidth / 2)
            bloomHeight = maxOf(1, bloomHeight / 2)
        }
        graph.colorTarget("ldrColor", width, height)
    }

    @Suppress("LongParameterList")
    public fun build(
        width: Int,
        height: Int,
        cascadeCount: Int = 4,
        shadowMapSize: Int = 2048,
        clusterCount: Int = 16 * 9 * 24,
        maxLightsPerCluster: Int = 64,
        particleCapacity: Int = 65_536,
        bloomLevels: Int = 5,
        present: Boolean = true,
    ): RenderGraph {
        require(width > 0 && height > 0) { "frame extent must be positive" }
        val graph = RenderGraph()
        declareResources(
            graph,
            width,
            height,
            shadowMapSize,
            clusterCount,
            maxLightsPerCluster,
            particleCapacity,
            bloomLevels,
        )
        graph.pass(
            GraphPass(
                name = "shadowCascades",
                writes = listOf(GraphUse("shadowAtlas", GraphAccess.DEPTH_WRITE)),
                estimatedMicros = 400 * cascadeCount,
            ),
        )
        graph.pass(
            GraphPass(
                name = "clusterAssign",
                reads = listOf(GraphUse("lightData", GraphAccess.COMPUTE_READ)),
                writes = listOf(GraphUse("clusterLights", GraphAccess.COMPUTE_WRITE)),
                estimatedMicros = 120,
            ),
        )
        graph.pass(
            GraphPass(
                name = "depthPrepass",
                writes = listOf(GraphUse("depth", GraphAccess.DEPTH_WRITE)),
                estimatedMicros = 300,
            ),
        )
        graph.pass(
            GraphPass(
                name = "particleSimulate",
                reads = listOf(GraphUse("particles", GraphAccess.COMPUTE_READ)),
                writes =
                    listOf(
                        GraphUse("particles", GraphAccess.COMPUTE_WRITE),
                        GraphUse("particleIndirect", GraphAccess.COMPUTE_WRITE),
                    ),
                estimatedMicros = 200,
            ),
        )
        graph.pass(
            GraphPass(
                name = "opaquePbr",
                reads =
                    listOf(
                        GraphUse("shadowAtlas", GraphAccess.SHADER_READ),
                        GraphUse("clusterLights", GraphAccess.SHADER_READ),
                        GraphUse("depth", GraphAccess.DEPTH_READ),
                    ),
                writes = listOf(GraphUse("hdrColor", GraphAccess.COLOR_WRITE)),
                estimatedMicros = 2400,
            ),
        )
        graph.pass(
            GraphPass(
                name = "particleRender",
                reads =
                    listOf(
                        GraphUse("particles", GraphAccess.SHADER_READ),
                        GraphUse("particleIndirect", GraphAccess.TRANSFER_READ),
                        GraphUse("depth", GraphAccess.DEPTH_READ),
                    ),
                writes = listOf(GraphUse("hdrColor", GraphAccess.COLOR_WRITE)),
                estimatedMicros = 500,
            ),
        )
        var previousBloom = "hdrColor"
        for (level in 0 until bloomLevels) {
            graph.pass(
                GraphPass(
                    name = "bloomDown$level",
                    reads = listOf(GraphUse(previousBloom, GraphAccess.COMPUTE_READ)),
                    writes = listOf(GraphUse("bloom$level", GraphAccess.COMPUTE_WRITE)),
                    estimatedMicros = 90,
                ),
            )
            previousBloom = "bloom$level"
        }
        graph.pass(
            GraphPass(
                name = "postComposite",
                reads =
                    listOf(
                        GraphUse("hdrColor", GraphAccess.COMPUTE_READ),
                        GraphUse(previousBloom, GraphAccess.COMPUTE_READ),
                    ),
                writes = listOf(GraphUse("ldrColor", GraphAccess.COMPUTE_WRITE)),
                estimatedMicros = 350,
            ),
        )
        if (present) {
            graph.pass(
                GraphPass(
                    name = "present",
                    reads = listOf(GraphUse("ldrColor", GraphAccess.TRANSFER_READ)),
                    writes = listOf(GraphUse("swapchain", GraphAccess.PRESENT)),
                    hasSideEffects = true,
                    estimatedMicros = 60,
                ),
            )
        } else {
            graph.pass(
                GraphPass(
                    name = "readback",
                    reads = listOf(GraphUse("ldrColor", GraphAccess.TRANSFER_READ)),
                    hasSideEffects = true,
                    estimatedMicros = 400,
                ),
            )
        }
        return graph
    }
}
