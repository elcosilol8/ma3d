package dev.ma3d.editor

/*
 * Wave-9 asset pipeline queue: the executable side of the import
 * pipeline model. Jobs are enqueued from the live asset studio (dirty,
 * selected or all assets), gated on their dependencies, cooked one by
 * one or in ready waves, and measured with caller-supplied durations
 * so throughput and ETA come from real finished jobs, never estimates
 * dressed up as measurements.
 *
 * The queue itself does no IO and reads no clock: the GUI cooks (today:
 * validates and fingerprints the asset, which is the real incremental
 * check) and reports how long it took. Deterministic rules only — no
 * AI in Studio, zero telemetry.
 */

/** Lifecycle of one pipeline job. */
public enum class PipelineJobState(
    public val labelKey: String,
) {
    QUEUED("pipeline.state.queued"),
    RUNNING("pipeline.state.running"),
    DONE("pipeline.state.done"),
    FAILED("pipeline.state.failed"),
    CANCELLED("pipeline.state.cancelled"),
    ;

    public val isFinished: Boolean get() = this == DONE || this == FAILED || this == CANCELLED

    public fun label(locale: StudioLocale): String = StudioStrings.text(locale, labelKey)
}

/** Scheduling priority; higher cooks earlier within a dependency wave. */
public enum class PipelinePriority(
    public val weight: Int,
) {
    LOW(0),
    NORMAL(1),
    HIGH(2),
    CRITICAL(3),
}

/** One queued cook job for one asset path. */
public data class PipelineJob(
    public val path: String,
    public val kind: AssetKind,
    public val sizeBytes: Long,
    public val dependencies: List<String> = emptyList(),
    public val priority: PipelinePriority = PipelinePriority.NORMAL,
    public val state: PipelineJobState = PipelineJobState.QUEUED,
    public val attempts: Int = 0,
    public val maxAttempts: Int = 3,
    public val lastError: String? = null,
    public val durationMs: Double? = null,
    public val enqueuedOrder: Long = 0,
    public val retryAfterMs: Long = 0,
) {
    init {
        require(path.isNotBlank()) { "job path must not be blank" }
        require(sizeBytes >= 0) { "job size must not be negative" }
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
    }

    public val canRetry: Boolean get() = state == PipelineJobState.FAILED && attempts < maxAttempts

    public fun stateLabel(locale: StudioLocale): String = state.label(locale)
}

/** One line in the bounded pipeline event log. */
public data class PipelineEvent(
    public val sequence: Long,
    public val path: String?,
    public val message: String,
)

/** Per-kind rollup of the queue, for the panel breakdown. */
public data class PipelineKindStat(
    public val kind: AssetKind,
    public val total: Int,
    public val done: Int,
    public val failed: Int,
    public val pendingBytes: Long,
    public val doneBytes: Long,
) {
    public val fractionDone: Double get() = if (total == 0) 0.0 else done.toDouble() / total
}

/** Progress snapshot; ETA is null until a job has really finished. */
public data class PipelineProgress(
    public val totalJobs: Int,
    public val doneJobs: Int,
    public val failedJobs: Int,
    public val cancelledJobs: Int,
    public val runningJobs: Int,
    public val queuedJobs: Int,
    public val blockedJobs: Int,
    public val totalBytes: Long,
    public val doneBytes: Long,
    public val bytesPerSecond: Double?,
    public val etaSeconds: Double?,
) {
    public val finishedJobs: Int get() = doneJobs + failedJobs + cancelledJobs
    public val fractionDone: Double get() = if (totalJobs == 0) 0.0 else finishedJobs.toDouble() / totalJobs
    public val byteFractionDone: Double get() = if (totalBytes == 0L) 0.0 else doneBytes.toDouble() / totalBytes
    public val isComplete: Boolean get() = totalJobs > 0 && finishedJobs == totalJobs
    public val isIdle: Boolean get() = runningJobs == 0 && queuedJobs == 0
}

/**
 * Dependency-aware cook queue.
 *
 * A job is ready when it is queued, the queue is not paused, its retry
 * backoff has elapsed, and every dependency that is also in the queue
 * is done. Dependencies outside the queue are assumed already cooked
 * (the enqueue helpers pull the dirty closure in, so this only happens
 * for hand-picked selections). A failed or cancelled dependency blocks
 * its dependents until it is retried and succeeds.
 */
public class AssetPipelineQueue(
    public val logCapacity: Int = 200,
) {
    private val jobs = LinkedHashMap<String, PipelineJob>()
    private val events = ArrayDeque<PipelineEvent>()
    private var nextOrder: Long = 0
    private var nextEvent: Long = 0

    public var paused: Boolean = false
        private set

    init {
        require(logCapacity > 0) { "log capacity must be positive" }
    }

    public val size: Int get() = jobs.size
    public val isEmpty: Boolean get() = jobs.isEmpty()

    public fun jobs(): List<PipelineJob> = jobs.values.sortedBy { it.enqueuedOrder }

    public fun job(path: String): PipelineJob? = jobs[path]

    public fun events(): List<PipelineEvent> = events.toList()

    private fun log(
        path: String?,
        message: String,
    ) {
        events.addLast(PipelineEvent(nextEvent++, path, message))
        while (events.size > logCapacity) events.removeFirst()
    }

    /**
     * Enqueues [assets]; paths already queued/running/done are skipped
     * (re-enqueue after clearing finished). Returns jobs added.
     */
    public fun enqueue(
        assets: List<SourceAsset>,
        priority: PipelinePriority = PipelinePriority.NORMAL,
    ): Int {
        var added = 0
        for (asset in assets.sortedBy { it.path }) {
            val existing = jobs[asset.path]
            if (existing != null && existing.state != PipelineJobState.CANCELLED) continue
            jobs[asset.path] =
                PipelineJob(
                    path = asset.path,
                    kind = asset.kind,
                    sizeBytes = asset.sizeBytes,
                    dependencies = asset.dependencies,
                    priority = priority,
                    enqueuedOrder = nextOrder++,
                )
            added++
        }
        if (added > 0) log(null, "enqueued $added job(s)")
        return added
    }

    /** Enqueues the dirty closure (dirty assets plus their dependents). */
    public fun enqueueDirty(studio: AssetStudioSession): Int {
        val wanted = studio.reimportQueue()
        return enqueue(studio.allAssets().filter { it.path in wanted })
    }

    public fun enqueueSelected(studio: AssetStudioSession): Int = enqueue(studio.selectedAssets(), PipelinePriority.HIGH)

    public fun enqueueAll(studio: AssetStudioSession): Int = enqueue(studio.allAssets())

    /** First dependency keeping [job] from running, or null when ready. */
    public fun blockerFor(job: PipelineJob): String? {
        if (job.state != PipelineJobState.QUEUED) return null
        return job.dependencies.firstOrNull { dependency ->
            val depJob = jobs[dependency]
            depJob != null && depJob.state != PipelineJobState.DONE
        }
    }

    public fun isBlocked(job: PipelineJob): Boolean = blockerFor(job) != null

    /** Dependency depth inside the queue (0 = no queued dependencies). */
    public fun depthOf(path: String): Int {
        val memo = HashMap<String, Int>()

        fun depth(
            current: String,
            visiting: Set<String>,
        ): Int {
            memo[current]?.let { return it }
            if (current in visiting) return 0
            val job = jobs[current] ?: return 0
            val queuedDeps = job.dependencies.filter { it in jobs }
            val value =
                if (queuedDeps.isEmpty()) {
                    0
                } else {
                    1 + queuedDeps.maxOf { depth(it, visiting + current) }
                }
            memo[current] = value
            return value
        }
        return depth(path, emptySet())
    }

    /**
     * Topological waves of queued jobs: wave 0 cooks first, each later
     * wave only depends on earlier waves. Cycles land in a final wave
     * so they stay visible instead of vanishing.
     */
    public fun waves(): List<List<PipelineJob>> {
        val queued = jobs.values.filter { it.state == PipelineJobState.QUEUED }
        if (queued.isEmpty()) return emptyList()
        val byDepth = queued.groupBy { depthOf(it.path) }
        return byDepth.keys.sorted().map { depth ->
            byDepth.getValue(depth).sortedWith(jobOrder)
        }
    }

    private val jobOrder: Comparator<PipelineJob> =
        compareByDescending<PipelineJob> { it.priority.weight }
            .thenBy { it.enqueuedOrder }
            .thenBy { it.path }

    /** Ready jobs in cook order at logical time [nowMs]. */
    public fun readyJobs(nowMs: Long = Long.MAX_VALUE): List<PipelineJob> {
        if (paused) return emptyList()
        return jobs.values
            .filter { it.state == PipelineJobState.QUEUED }
            .filter { it.retryAfterMs <= nowMs }
            .filter { blockerFor(it) == null }
            .sortedWith(compareBy<PipelineJob> { depthOf(it.path) }.then(jobOrder))
    }

    /** Next job to cook, or null when nothing is ready. */
    public fun nextReady(nowMs: Long = Long.MAX_VALUE): PipelineJob? = readyJobs(nowMs).firstOrNull()

    /** Marks [path] running; returns the updated job or null. */
    public fun start(path: String): PipelineJob? {
        val job = jobs[path] ?: return null
        if (job.state != PipelineJobState.QUEUED || paused) return null
        val updated =
            job.copy(
                state = PipelineJobState.RUNNING,
                attempts = job.attempts + 1,
                lastError = null,
            )
        jobs[path] = updated
        log(path, "cooking $path (attempt ${updated.attempts})")
        return updated
    }

    /** Starts the next ready job; the GUI then cooks and reports back. */
    public fun startNext(nowMs: Long = Long.MAX_VALUE): PipelineJob? = nextReady(nowMs)?.let { start(it.path) }

    /** Completes a running job with its measured [durationMs]. */
    public fun complete(
        path: String,
        durationMs: Double,
    ): PipelineJob? {
        require(durationMs >= 0.0 && durationMs.isFinite()) { "duration must be finite and non-negative" }
        val job = jobs[path] ?: return null
        if (job.state != PipelineJobState.RUNNING) return null
        val updated = job.copy(state = PipelineJobState.DONE, durationMs = durationMs)
        jobs[path] = updated
        log(path, "done $path in ${formatDecimal(durationMs)} ms")
        return updated
    }

    /**
     * Fails a running job. When attempts remain it requeues itself
     * after an exponential backoff from [nowMs] (250 ms, 500 ms, ...);
     * otherwise it stays failed and blocks its dependents.
     */
    public fun fail(
        path: String,
        error: String,
        nowMs: Long = 0,
        durationMs: Double? = null,
    ): PipelineJob? {
        val job = jobs[path] ?: return null
        if (job.state != PipelineJobState.RUNNING) return null
        val willRetry = job.attempts < job.maxAttempts
        val updated =
            if (willRetry) {
                job.copy(
                    state = PipelineJobState.QUEUED,
                    lastError = error,
                    durationMs = durationMs,
                    retryAfterMs = nowMs + backoffMs(job.attempts),
                )
            } else {
                job.copy(
                    state = PipelineJobState.FAILED,
                    lastError = error,
                    durationMs = durationMs,
                )
            }
        jobs[path] = updated
        log(path, if (willRetry) "retry $path: $error" else "failed $path: $error")
        return updated
    }

    /** Backoff before attempt [attempts]+1: 250 ms doubling, capped. */
    public fun backoffMs(attempts: Int): Long {
        var value = 250L
        repeat((attempts - 1).coerceAtLeast(0)) { value = minOf(value * 2, 8_000L) }
        return value
    }

    /** Requeues failed jobs that still have attempts; returns count. */
    public fun retryFailed(nowMs: Long = 0): Int {
        var count = 0
        for (job in jobs.values.toList()) {
            if (job.state == PipelineJobState.FAILED && job.attempts < job.maxAttempts) {
                jobs[job.path] =
                    job.copy(
                        state = PipelineJobState.QUEUED,
                        retryAfterMs = nowMs,
                        lastError = null,
                    )
                count++
            }
        }
        if (count > 0) log(null, "requeued $count failed job(s)")
        return count
    }

    /** Cancels one queued job; running jobs finish their cook first. */
    public fun cancel(path: String): Boolean {
        val job = jobs[path] ?: return false
        if (job.state != PipelineJobState.QUEUED) return false
        jobs[path] = job.copy(state = PipelineJobState.CANCELLED)
        log(path, "cancelled $path")
        return true
    }

    public fun cancelPending(): Int {
        var count = 0
        for (job in jobs.values.toList()) {
            if (job.state == PipelineJobState.QUEUED) {
                jobs[job.path] = job.copy(state = PipelineJobState.CANCELLED)
                count++
            }
        }
        if (count > 0) log(null, "cancelled $count pending job(s)")
        return count
    }

    public fun setPaused(value: Boolean) {
        if (paused == value) return
        paused = value
        log(null, if (value) "queue paused" else "queue resumed")
    }

    /** Removes finished jobs; returns how many were cleared. */
    public fun clearFinished(): Int {
        val finished = jobs.values.filter { it.state.isFinished }.map { it.path }
        for (path in finished) jobs.remove(path)
        if (finished.isNotEmpty()) log(null, "cleared ${finished.size} finished job(s)")
        return finished.size
    }

    public fun clear() {
        jobs.clear()
        log(null, "queue cleared")
    }

    /** Raises/lowers a queued job's priority; returns success. */
    public fun setPriority(
        path: String,
        priority: PipelinePriority,
    ): Boolean {
        val job = jobs[path] ?: return false
        if (job.state != PipelineJobState.QUEUED) return false
        jobs[path] = job.copy(priority = priority)
        return true
    }

    public fun kindStats(): List<PipelineKindStat> =
        jobs.values
            .groupBy { it.kind }
            .entries
            .map { (kind, group) ->
                PipelineKindStat(
                    kind = kind,
                    total = group.size,
                    done = group.count { it.state == PipelineJobState.DONE },
                    failed = group.count { it.state == PipelineJobState.FAILED },
                    pendingBytes =
                        group
                            .filter { !it.state.isFinished }
                            .sumOf { it.sizeBytes },
                    doneBytes =
                        group
                            .filter { it.state == PipelineJobState.DONE }
                            .sumOf { it.sizeBytes },
                )
            }.sortedByDescending { it.total }

    /**
     * Progress with measured throughput: bytes of done jobs over their
     * summed measured durations. ETA covers queued+running bytes and
     * stays null until at least one job finished with a duration.
     */
    public fun progress(): PipelineProgress {
        val all = jobs.values
        val done = all.filter { it.state == PipelineJobState.DONE }
        val doneBytes = done.sumOf { it.sizeBytes }
        val measuredMs = done.mapNotNull { it.durationMs }.sum()
        val rate =
            if (done.isNotEmpty() && measuredMs > 0.0) {
                doneBytes.toDouble() / (measuredMs / 1000.0)
            } else {
                null
            }
        val remainingBytes =
            all
                .filter {
                    it.state == PipelineJobState.QUEUED || it.state == PipelineJobState.RUNNING
                }.sumOf { it.sizeBytes }
        val eta =
            if (rate != null && rate > 0.0) {
                remainingBytes.toDouble() / rate
            } else {
                null
            }
        return PipelineProgress(
            totalJobs = all.size,
            doneJobs = done.size,
            failedJobs = all.count { it.state == PipelineJobState.FAILED },
            cancelledJobs = all.count { it.state == PipelineJobState.CANCELLED },
            runningJobs = all.count { it.state == PipelineJobState.RUNNING },
            queuedJobs = all.count { it.state == PipelineJobState.QUEUED },
            blockedJobs = all.count { isBlocked(it) },
            totalBytes = all.sumOf { it.sizeBytes },
            doneBytes = doneBytes,
            bytesPerSecond = rate,
            etaSeconds = eta,
        )
    }

    /**
     * Cooks every ready job through [cook] (path -> error or null),
     * measuring each with [clockMs]. Stops when nothing is ready;
     * returns jobs completed in this run. This is the synchronous
     * driver the panel's "cook all ready" and the tests share.
     */
    public fun runReady(
        clockMs: () -> Double,
        cook: (PipelineJob) -> String?,
        nowMs: Long = Long.MAX_VALUE,
        maxJobs: Int = Int.MAX_VALUE,
    ): Int {
        var completed = 0
        var guard = 0
        val maxIterations = minOf(maxJobs.toLong(), jobs.size.toLong() * 8 + 8)
        while (completed < maxJobs && guard < maxIterations) {
            guard++
            val job = startNext(nowMs) ?: break
            val started = clockMs()
            val error = cook(job)
            val duration = (clockMs() - started).coerceAtLeast(0.0)
            if (error == null) {
                complete(job.path, duration)
                completed++
            } else {
                // Failures requeue with backoff beyond nowMs when nowMs
                // is finite; with an unbounded clock they would loop,
                // so cap retries by attempts through fail() itself.
                fail(job.path, error, nowMs = if (nowMs == Long.MAX_VALUE) 0 else nowMs, durationMs = duration)
                if (nowMs == Long.MAX_VALUE && job.attempts >= job.maxAttempts) break
            }
        }
        return completed
    }

    /** Serialises pending jobs (path|priority lines) for workspace save. */
    public fun encodePending(): String =
        jobs.values
            .filter { it.state == PipelineJobState.QUEUED }
            .sortedBy { it.enqueuedOrder }
            .joinToString("\n") { "${it.path}|${it.priority.name}" }

    /** Restores pending jobs against the live studio; returns added. */
    public fun decodePending(
        text: String,
        studio: AssetStudioSession,
    ): Int {
        var added = 0
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val path = trimmed.substringBefore('|')
            val priority =
                PipelinePriority.entries.firstOrNull {
                    it.name == trimmed.substringAfter('|', "NORMAL")
                } ?: PipelinePriority.NORMAL
            val asset = studio.asset(path) ?: continue
            added += enqueue(listOf(asset), priority)
        }
        return added
    }

    /** Jobs in one state, in enqueue order (panel filter chips). */
    public fun jobsByState(state: PipelineJobState): List<PipelineJob> = jobs().filter { it.state == state }

    /** Accent-insensitive substring search over queued job paths. */
    public fun searchJobs(
        query: String,
        state: PipelineJobState? = null,
    ): List<PipelineJob> {
        val needle = foldAccents(query.trim().lowercase())
        return jobs().filter { job ->
            (state == null || job.state == state) &&
                (needle.isEmpty() || foldAccents(job.path.lowercase()).contains(needle))
        }
    }

    /**
     * Longest dependency chain among unfinished jobs — the critical
     * path that bounds how fast the queue can drain even with perfect
     * parallelism. Empty when everything finished.
     */
    public fun criticalPath(): List<String> {
        val unfinished = jobs.values.filter { !it.state.isFinished }
        if (unfinished.isEmpty()) return emptyList()
        val memo = HashMap<String, List<String>>()

        fun chain(
            path: String,
            visiting: Set<String>,
        ): List<String> {
            memo[path]?.let { return it }
            if (path in visiting) return listOf(path)
            val job = jobs[path] ?: return listOf(path)
            val deps =
                job.dependencies
                    .filter { dependency ->
                        jobs[dependency]?.let { !it.state.isFinished } == true
                    }
            val best =
                deps
                    .map { chain(it, visiting + path) }
                    .maxByOrNull { it.size }
                    .orEmpty()
            val result = best + path
            memo[path] = result
            return result
        }
        return unfinished
            .map { chain(it.path, emptySet()) }
            .maxByOrNull { it.size }
            .orEmpty()
    }

    /** Bytes still to cook per kind (queued + running only). */
    public fun remainingBytesByKind(): Map<AssetKind, Long> =
        jobs.values
            .filter {
                it.state == PipelineJobState.QUEUED || it.state == PipelineJobState.RUNNING
            }.groupBy { it.kind }
            .mapValues { (_, group) -> group.sumOf { it.sizeBytes } }

    /** Slowest finished jobs by measured duration, for the log view. */
    public fun slowestJobs(limit: Int = 5): List<PipelineJob> =
        jobs.values
            .filter { it.durationMs != null }
            .sortedByDescending { it.durationMs }
            .take(limit)

    private fun foldAccents(text: String): String =
        text
            .replace('á', 'a')
            .replace('é', 'e')
            .replace('í', 'i')
            .replace('ó', 'o')
            .replace('ú', 'u')
            .replace('ñ', 'n')

    /** Localised one-line summary for the status bar. */
    public fun summary(locale: StudioLocale): String {
        val progress = progress()
        if (progress.totalJobs == 0) return StudioStrings.text(locale, "pipeline.empty")
        return StudioStrings.text(
            locale,
            "pipeline.progress",
            mapOf("done" to progress.finishedJobs, "total" to progress.totalJobs),
        )
    }
}
