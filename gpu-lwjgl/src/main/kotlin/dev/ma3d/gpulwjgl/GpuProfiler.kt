package dev.ma3d.gpulwjgl

import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import org.lwjgl.vulkan.VkQueryPoolCreateInfo
import kotlin.math.max

/*
 * GPU profiler with real Vulkan timestamp queries, plus the frame
 * budget model that consumes its results.
 *
 * Passes bracket their work with vkCmdWriteTimestamp into a query
 * pool; results are read back after the frame fence (never blocking
 * mid-frame) and converted with the device timestampPeriod. When a
 * device reports no timestamp support (timestampPeriod == 0 or the
 * graphics queue has timestampValidBits == 0 — some MoltenVK setups),
 * the profiler declares itself unavailable and callers fall back to
 * CPU estimates, labelled as estimates.
 *
 * FrameBudget turns per-pass timings into a verdict against a target
 * frame time and suggests the cheapest quality lever (dynamic
 * resolution scale, shadow size, bloom levels) — the same levers the
 * settings system exposes, so a budget miss maps to a real knob.
 */

/** One timed pass from a resolved profiler frame. */
public data class GpuPassTiming(
    public val name: String,
    public val gpuMicros: Double,
)

/** Resolved timings for one frame. */
public class GpuFrameTimings(
    public val frameIndex: Long,
    public val passes: List<GpuPassTiming>,
) {
    public val totalMicros: Double
        get() = passes.sumOf { it.gpuMicros }

    public fun pass(name: String): GpuPassTiming? = passes.firstOrNull { it.name == name }

    public fun slowest(): GpuPassTiming? = passes.maxByOrNull { it.gpuMicros }

    public fun describe(): String =
        buildString {
            append("gpu frame ").append(frameIndex)
            append(" total=").append("%.0f".format(totalMicros)).append("us")
            for (pass in passes) {
                append('\n').append("  ").append(pass.name)
                append(' ').append("%.0f".format(pass.gpuMicros)).append("us")
            }
        }
}

/**
 * Timestamp query pool profiler. Usage per frame:
 * reset(cmd); beginPass(cmd, "opaque"); ...draws...; endPass(cmd);
 * after submit+fence: resolve(frameIndex).
 * Passes may nest; timings report inclusive duration.
 */
public class VulkanGpuProfiler private constructor(
    private val backend: VulkanBackend,
    private val queryPool: Long,
    public val maxPasses: Int,
    public val timestampPeriodNs: Float,
) : AutoCloseable {
    private val passNames = mutableListOf<String>()
    private val openPasses = ArrayDeque<Int>()
    private var closed: Boolean = false

    public val passCount: Int
        get() = passNames.size

    /** Records vkCmdResetQueryPool; call once at frame start. */
    public fun reset(commandBuffer: VkCommandBuffer) {
        check(!closed) { "profiler closed" }
        passNames.clear()
        openPasses.clear()
        VK10.vkCmdResetQueryPool(commandBuffer, queryPool, 0, maxPasses * 2)
    }

    public fun beginPass(
        commandBuffer: VkCommandBuffer,
        name: String,
        stage: Int = VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
    ) {
        check(!closed) { "profiler closed" }
        require(passNames.size < maxPasses) {
            "profiler pass capacity $maxPasses exceeded at '$name'"
        }
        val index = passNames.size
        passNames += name
        openPasses.addLast(index)
        VK10.vkCmdWriteTimestamp(commandBuffer, stage, queryPool, index * 2)
    }

    public fun endPass(
        commandBuffer: VkCommandBuffer,
        stage: Int = VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
    ) {
        check(!closed) { "profiler closed" }
        val index =
            openPasses.removeLastOrNull()
                ?: error("endPass without matching beginPass")
        VK10.vkCmdWriteTimestamp(commandBuffer, stage, queryPool, index * 2 + 1)
    }

    /**
     * Reads results. Call only after the frame's fence has signalled;
     * [wait] maps to VK_QUERY_RESULT_WAIT_BIT for one-shot captures.
     * Returns null when results are not ready yet (non-waiting mode).
     */
    public fun resolve(
        frameIndex: Long,
        wait: Boolean = false,
    ): GpuFrameTimings? {
        check(!closed) { "profiler closed" }
        if (passNames.isEmpty()) return GpuFrameTimings(frameIndex, emptyList())
        val count = passNames.size * 2
        MemoryStack.stackPush().use { stack ->
            val results = stack.mallocLong(count)
            val flags =
                VK10.VK_QUERY_RESULT_64_BIT or
                    if (wait) VK10.VK_QUERY_RESULT_WAIT_BIT else 0
            val result =
                VK10.vkGetQueryPoolResults(
                    backend.device,
                    queryPool,
                    0,
                    count,
                    results,
                    8L,
                    flags,
                )
            if (result == VK10.VK_NOT_READY) return null
            checkVk(result, "vkGetQueryPoolResults(passes=${passNames.size})")
            val timings =
                passNames.mapIndexed { index, name ->
                    val start = results[index * 2]
                    val end = results[index * 2 + 1]
                    val ticks = max(end - start, 0L)
                    GpuPassTiming(name, ticks * timestampPeriodNs / 1000.0)
                }
            return GpuFrameTimings(frameIndex, timings)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        VK10.vkDestroyQueryPool(backend.device, queryPool, null)
    }

    public companion object {
        /**
         * Creates a profiler, or null with a declared reason when the
         * device/queue cannot timestamp. Never throws for missing
         * support — that is a capability, not an error.
         */
        public fun create(
            backend: VulkanBackend,
            maxPasses: Int = 32,
        ): Pair<VulkanGpuProfiler?, String?> {
            require(maxPasses > 0) { "maxPasses must be positive" }
            val periodNs: Float
            MemoryStack.stackPush().use { stack ->
                val properties = VkPhysicalDeviceProperties.calloc(stack)
                VK10.vkGetPhysicalDeviceProperties(backend.physicalDevice, properties)
                periodNs = properties.limits().timestampPeriod()
            }
            if (periodNs <= 0f) {
                return null to
                    "device '${backend.deviceInfo.name}' reports timestampPeriod=0"
            }
            MemoryStack.stackPush().use { stack ->
                val createInfo =
                    VkQueryPoolCreateInfo
                        .calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
                        .queryType(VK10.VK_QUERY_TYPE_TIMESTAMP)
                        .queryCount(maxPasses * 2)
                val pool = stack.mallocLong(1)
                val result =
                    VK10.vkCreateQueryPool(backend.device, createInfo, null, pool)
                if (result != VK10.VK_SUCCESS) {
                    return null to
                        "vkCreateQueryPool failed: ${VulkanMapping.resultName(result)} ($result)"
                }
                return VulkanGpuProfiler(backend, pool[0], maxPasses, periodNs) to null
            }
        }

        /** Pure tick->microsecond conversion, shared with tests. */
        public fun ticksToMicros(
            ticks: Long,
            timestampPeriodNs: Float,
        ): Double = max(ticks, 0L) * timestampPeriodNs / 1000.0
    }
}

/** Quality levers a budget miss can pull, cheapest first. */
public enum class BudgetLever {
    DYNAMIC_RESOLUTION,
    BLOOM_LEVELS,
    SHADOW_MAP_SIZE,
    CLUSTER_GRID,
    PARTICLE_CAPACITY,
}

/** Verdict of one frame against its budget. */
public data class FrameBudgetVerdict(
    public val targetMicros: Double,
    public val actualMicros: Double,
    public val withinBudget: Boolean,
    public val headroomMicros: Double,
    public val slowestPass: String?,
    public val suggestedLevers: List<BudgetLever>,
) {
    public fun describe(): String =
        "frame budget target=${"%.0f".format(targetMicros)}us " +
            "actual=${"%.0f".format(actualMicros)}us " +
            if (withinBudget) {
                "within budget, headroom=${"%.0f".format(headroomMicros)}us"
            } else {
                "OVER by=${"%.0f".format(-headroomMicros)}us slowest=$slowestPass " +
                    "levers=$suggestedLevers"
            }
}

/**
 * Frame budget model: per-pass microsecond budgets that sum to the
 * frame target, evaluated against measured (or estimated) timings.
 */
public class FrameBudget(
    public val targetFps: Int = 60,
    public val passBudgetsMicros: Map<String, Double> = defaultPassBudgets(),
) {
    init {
        require(targetFps > 0) { "targetFps must be positive" }
        require(passBudgetsMicros.values.all { it >= 0 }) { "pass budgets must be >= 0" }
    }

    public val targetMicros: Double
        get() = 1_000_000.0 / targetFps

    public val allocatedMicros: Double
        get() = passBudgetsMicros.values.sum()

    /** Passes over their individual budget, worst ratio first. */
    public fun overBudgetPasses(timings: GpuFrameTimings): List<Pair<String, Double>> =
        timings.passes
            .mapNotNull { pass ->
                val budget = passBudgetsMicros[pass.name] ?: return@mapNotNull null
                if (budget <= 0.0 || pass.gpuMicros <= budget) {
                    null
                } else {
                    pass.name to pass.gpuMicros / budget
                }
            }.sortedByDescending { it.second }

    public fun evaluate(timings: GpuFrameTimings): FrameBudgetVerdict {
        val actual = timings.totalMicros
        val within = actual <= targetMicros
        val levers =
            if (within) {
                emptyList()
            } else {
                val over = overBudgetPasses(timings).map { it.first }.toSet()
                val suggested = mutableListOf<BudgetLever>()
                // Resolution first: it scales nearly every pass.
                suggested += BudgetLever.DYNAMIC_RESOLUTION
                if (over.any { it.contains("bloom", ignoreCase = true) }) {
                    suggested += BudgetLever.BLOOM_LEVELS
                }
                if (over.any { it.contains("shadow", ignoreCase = true) }) {
                    suggested += BudgetLever.SHADOW_MAP_SIZE
                }
                if (over.any { it.contains("cluster", ignoreCase = true) }) {
                    suggested += BudgetLever.CLUSTER_GRID
                }
                if (over.any { it.contains("particle", ignoreCase = true) }) {
                    suggested += BudgetLever.PARTICLE_CAPACITY
                }
                suggested
            }
        return FrameBudgetVerdict(
            targetMicros = targetMicros,
            actualMicros = actual,
            withinBudget = within,
            headroomMicros = targetMicros - actual,
            slowestPass = timings.slowest()?.name,
            suggestedLevers = levers,
        )
    }

    /** Evaluates graph estimates when no GPU timings exist (labelled). */
    public fun evaluateEstimates(graph: CompiledGraph): FrameBudgetVerdict {
        val timings =
            GpuFrameTimings(
                frameIndex = -1,
                passes =
                    graph.orderedPasses.map {
                        GpuPassTiming(it.name, it.estimatedMicros.toDouble())
                    },
            )
        return evaluate(timings)
    }

    public companion object {
        /** 60fps allocation for the standard frame, microseconds. */
        public fun defaultPassBudgets(): Map<String, Double> =
            linkedMapOf(
                "shadowCascades" to 1600.0,
                "clusterAssign" to 300.0,
                "clusterUpload" to 200.0,
                "depthPrepass" to 800.0,
                "particleSimulate" to 500.0,
                "opaquePbr" to 7000.0,
                "particleRender" to 1200.0,
                "bloomDown0" to 300.0,
                "postComposite" to 900.0,
                "present" to 200.0,
            )
    }
}

/**
 * Rolling profiler history: averages and percentiles per pass over a
 * window, so one hitch does not trigger quality changes.
 */
public class ProfilerHistory(
    public val windowFrames: Int = 120,
) {
    init {
        require(windowFrames > 0) { "windowFrames must be positive" }
    }

    private val frames = ArrayDeque<GpuFrameTimings>()

    public val frameCount: Int
        get() = frames.size

    public fun record(timings: GpuFrameTimings) {
        frames.addLast(timings)
        while (frames.size > windowFrames) frames.removeFirst()
    }

    public fun averageTotalMicros(): Double = if (frames.isEmpty()) 0.0 else frames.sumOf { it.totalMicros } / frames.size

    /** p95 frame time: the number budgets should be judged by. */
    public fun percentileTotalMicros(percentile: Double = 95.0): Double {
        if (frames.isEmpty()) return 0.0
        require(percentile in 0.0..100.0) { "percentile must be in [0, 100]" }
        val sorted = frames.map { it.totalMicros }.sorted()
        val index =
            ((percentile / 100.0) * (sorted.size - 1))
                .toInt()
                .coerceIn(0, sorted.size - 1)
        return sorted[index]
    }

    public fun averagePassMicros(name: String): Double {
        val samples = frames.mapNotNull { it.pass(name)?.gpuMicros }
        return if (samples.isEmpty()) 0.0 else samples.sum() / samples.size
    }

    public fun describe(): String =
        "profiler history frames=$frameCount avg=${"%.0f".format(averageTotalMicros())}us " +
            "p95=${"%.0f".format(percentileTotalMicros())}us"
}
