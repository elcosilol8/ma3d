package dev.ma3d.gpulwjgl

import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Per-frame statistics for the native backend: CPU frame time, draw/dispatch
 * counts and submitted geometry, kept in a fixed-size ring so a long session
 * costs no allocation. Percentiles are computed over the retained window on
 * demand (sorted copy), which is the number that matters for frame pacing:
 * the average hides hitches, p95/p99 do not.
 */
public data class FrameSample(
    public val frameIndex: Long,
    public val cpuNanos: Long,
    public val gpuNanos: Long = -1,
    public val drawCalls: Int = 0,
    public val indexedDrawCalls: Int = 0,
    public val indirectDrawCalls: Int = 0,
    public val dispatches: Int = 0,
    public val verticesSubmitted: Long = 0,
    public val indicesSubmitted: Long = 0,
    public val instancesSubmitted: Long = 0,
    public val pipelineBinds: Int = 0,
    public val stateChanges: Int = 0,
    public val textureBinds: Int = 0,
    public val bufferUploadBytes: Long = 0,
    public val presentWaitNanos: Long = 0,
) {
    init {
        require(frameIndex >= 0) { "frameIndex must be >= 0" }
        require(cpuNanos >= 0) { "cpuNanos must be >= 0" }
        require(drawCalls >= 0 && dispatches >= 0) { "counts must be >= 0" }
    }

    public val cpuMillis: Double
        get() = cpuNanos / 1_000_000.0

    public val totalDrawCalls: Int
        get() = drawCalls + indexedDrawCalls + indirectDrawCalls

    /** Triangles actually submitted, counting instances. */
    public val trianglesSubmitted: Long
        get() {
            val fromIndices = indicesSubmitted / 3
            val fromVertices = if (indicesSubmitted == 0L) verticesSubmitted / 3 else 0L
            return fromIndices + fromVertices
        }
}

public data class FrameStatsSummary(
    public val sampleCount: Int,
    public val meanCpuMillis: Double,
    public val minCpuMillis: Double,
    public val maxCpuMillis: Double,
    public val p50CpuMillis: Double,
    public val p95CpuMillis: Double,
    public val p99CpuMillis: Double,
    public val stdDevCpuMillis: Double,
    public val meanDrawCalls: Double,
    public val maxDrawCalls: Int,
    public val meanTriangles: Double,
    public val framesOverBudget: Int,
    public val budgetMillis: Double,
) {
    /** Frames per second implied by the mean CPU time; 0 when no samples. */
    public val meanFps: Double
        get() = if (meanCpuMillis > 0.0) 1000.0 / meanCpuMillis else 0.0

    public fun describe(): String =
        "frames=$sampleCount mean=%.3fms p50=%.3f p95=%.3f p99=%.3f max=%.3f fps=%.1f draws=%.1f overBudget=%d/%.2fms"
            .format(
                meanCpuMillis,
                p50CpuMillis,
                p95CpuMillis,
                p99CpuMillis,
                maxCpuMillis,
                meanFps,
                meanDrawCalls,
                framesOverBudget,
                budgetMillis,
            )
}

/** Fixed-capacity ring of [FrameSample]s with percentile summaries. */
public class FrameStats(
    public val capacity: Int = 240,
) {
    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val ring: Array<FrameSample?> = arrayOfNulls(capacity)
    private var head: Int = 0

    public var totalRecorded: Long = 0
        private set

    public val size: Int
        get() = minOf(totalRecorded, capacity.toLong()).toInt()

    public fun record(sample: FrameSample) {
        ring[head] = sample
        head = (head + 1) % capacity
        totalRecorded++
    }

    /** Retained samples, oldest first. */
    public fun samples(): List<FrameSample> {
        val count = size
        if (count == 0) return emptyList()
        val start = if (totalRecorded <= capacity) 0 else head
        return List(count) { i -> ring[(start + i) % capacity]!! }
    }

    public fun last(): FrameSample? = samples().lastOrNull()

    public fun clear() {
        ring.fill(null)
        head = 0
        totalRecorded = 0
    }

    public fun summary(budgetMillis: Double = 1000.0 / 60.0): FrameStatsSummary {
        val retained = samples()
        if (retained.isEmpty()) {
            return FrameStatsSummary(0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0.0, 0, budgetMillis)
        }
        val times = retained.map { it.cpuMillis }.sorted()
        val mean = times.average()
        val variance = times.sumOf { (it - mean) * (it - mean) } / times.size
        return FrameStatsSummary(
            sampleCount = retained.size,
            meanCpuMillis = mean,
            minCpuMillis = times.first(),
            maxCpuMillis = times.last(),
            p50CpuMillis = percentile(times, 50.0),
            p95CpuMillis = percentile(times, 95.0),
            p99CpuMillis = percentile(times, 99.0),
            stdDevCpuMillis = sqrt(variance),
            meanDrawCalls = retained.map { it.totalDrawCalls }.average(),
            maxDrawCalls = retained.maxOf { it.totalDrawCalls },
            meanTriangles = retained.map { it.trianglesSubmitted.toDouble() }.average(),
            framesOverBudget = retained.count { it.cpuMillis > budgetMillis },
            budgetMillis = budgetMillis,
        )
    }

    public companion object {
        /** Nearest-rank percentile over an already-sorted list. */
        public fun percentile(
            sorted: List<Double>,
            percent: Double,
        ): Double {
            require(sorted.isNotEmpty()) { "percentile needs samples" }
            require(percent in 0.0..100.0) { "percent must be in [0, 100]" }
            if (percent == 0.0) return sorted.first()
            val rank = ceil(percent / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }
    }
}

/**
 * Mutable accumulator for one frame in progress. The GL executor increments
 * counters as it issues calls; [finish] freezes them into a [FrameSample].
 * The clock is injectable so pacing logic is testable without sleeping.
 */
public class FrameTimer(
    private val clockNanos: () -> Long = System::nanoTime,
) {
    private var startNanos: Long = 0
    private var running: Boolean = false

    public var drawCalls: Int = 0
        private set
    public var indexedDrawCalls: Int = 0
        private set
    public var indirectDrawCalls: Int = 0
        private set
    public var dispatches: Int = 0
        private set
    public var verticesSubmitted: Long = 0
        private set
    public var indicesSubmitted: Long = 0
        private set
    public var instancesSubmitted: Long = 0
        private set
    public var pipelineBinds: Int = 0
        private set
    public var stateChanges: Int = 0
        private set
    public var textureBinds: Int = 0
        private set
    public var bufferUploadBytes: Long = 0
        private set

    public fun begin() {
        startNanos = clockNanos()
        running = true
        drawCalls = 0
        indexedDrawCalls = 0
        indirectDrawCalls = 0
        dispatches = 0
        verticesSubmitted = 0
        indicesSubmitted = 0
        instancesSubmitted = 0
        pipelineBinds = 0
        stateChanges = 0
        textureBinds = 0
        bufferUploadBytes = 0
    }

    public fun onDraw(
        vertexCount: Int,
        instanceCount: Int = 1,
    ) {
        drawCalls++
        verticesSubmitted += vertexCount.toLong() * instanceCount
        instancesSubmitted += instanceCount
    }

    public fun onDrawIndexed(
        indexCount: Int,
        instanceCount: Int = 1,
    ) {
        indexedDrawCalls++
        indicesSubmitted += indexCount.toLong() * instanceCount
        instancesSubmitted += instanceCount
    }

    public fun onDrawIndirect(drawCount: Int) {
        indirectDrawCalls += drawCount
    }

    public fun onDispatch() {
        dispatches++
    }

    public fun onPipelineBind() {
        pipelineBinds++
    }

    public fun onStateChange(count: Int = 1) {
        stateChanges += count
    }

    public fun onTextureBind() {
        textureBinds++
    }

    public fun onUpload(bytes: Long) {
        bufferUploadBytes += bytes
    }

    public fun elapsedNanos(): Long = if (running) clockNanos() - startNanos else 0

    public fun finish(
        frameIndex: Long,
        gpuNanos: Long = -1,
        presentWaitNanos: Long = 0,
    ): FrameSample {
        check(running) { "finish() without begin()" }
        running = false
        return FrameSample(
            frameIndex = frameIndex,
            cpuNanos = clockNanos() - startNanos,
            gpuNanos = gpuNanos,
            drawCalls = drawCalls,
            indexedDrawCalls = indexedDrawCalls,
            indirectDrawCalls = indirectDrawCalls,
            dispatches = dispatches,
            verticesSubmitted = verticesSubmitted,
            indicesSubmitted = indicesSubmitted,
            instancesSubmitted = instancesSubmitted,
            pipelineBinds = pipelineBinds,
            stateChanges = stateChanges,
            textureBinds = textureBinds,
            bufferUploadBytes = bufferUploadBytes,
            presentWaitNanos = presentWaitNanos,
        )
    }
}
