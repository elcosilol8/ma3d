package dev.ma3d.content

import dev.ma3d.assets.Checksums

/*
 * Content-addressed cook cache and deterministic cook execution.
 *
 * The incremental cooker decides *what* to rebuild; this store decides
 * *where results live*: blobs keyed by their content hash, a manifest
 * mapping asset ids to hashes, LRU eviction under a byte budget, and a
 * level-parallel executor whose report is byte-identical regardless of
 * worker count (results are collected per level and sorted). Storage is
 * an interface so tests run in memory and the toolchain binds it to disk.
 */

/** Minimal blob storage the cache needs. Keys are opaque strings. */
public interface BlobStore {
    public fun get(key: String): ByteArray?

    public fun put(
        key: String,
        bytes: ByteArray,
    )

    public fun remove(key: String): Boolean

    public fun keys(): Set<String>

    public fun totalBytes(): Long
}

/** In-memory [BlobStore] (tests, editor sessions). */
public class MemoryBlobStore : BlobStore {
    private val blobs: HashMap<String, ByteArray> = hashMapOf()

    override fun get(key: String): ByteArray? = blobs[key]?.copyOf()

    override fun put(
        key: String,
        bytes: ByteArray,
    ) {
        blobs[key] = bytes.copyOf()
    }

    override fun remove(key: String): Boolean = blobs.remove(key) != null

    override fun keys(): Set<String> = blobs.keys.toSet()

    override fun totalBytes(): Long = blobs.values.sumOf { it.size.toLong() }
}

/** One manifest row: asset id -> cooked blob hash + provenance. */
public data class CookManifestEntry(
    public val assetId: String,
    public val inputHash: Long,
    public val outputHash: String,
    public val outputSize: Int,
    public val cookerVersion: Int,
)

/**
 * Content-addressed cache: identical cooked outputs are stored once,
 * manifest lookups answer "is this asset already cooked from these
 * inputs?" without touching the cooker.
 */
public class CookCacheStore(
    public val store: BlobStore,
    public val maxBytes: Long = 512L * 1024 * 1024,
) {
    private val manifest: LinkedHashMap<String, CookManifestEntry> = linkedMapOf()
    private val lastAccess: HashMap<String, Long> = hashMapOf()
    private var clock: Long = 0L

    public var hits: Int = 0
        private set
    public var misses: Int = 0
        private set
    public var evictions: Int = 0
        private set

    public val manifestSize: Int get() = manifest.size

    public fun hashOf(bytes: ByteArray): String =
        Checksums
            .fnv1a64(bytes)
            .toULong()
            .toString(16)
            .padStart(16, '0') +
            "-" + bytes.size

    /**
     * Returns the cooked blob for [assetId] when the manifest proves it was
     * cooked from [inputHash] by [cookerVersion]; null on any mismatch.
     */
    public fun lookup(
        assetId: String,
        inputHash: Long,
        cookerVersion: Int,
    ): ByteArray? {
        val entry = manifest[assetId]
        if (entry == null ||
            entry.inputHash != inputHash ||
            entry.cookerVersion != cookerVersion
        ) {
            misses++
            return null
        }
        val blob = store.get(entry.outputHash)
        if (blob == null) {
            manifest.remove(assetId)
            misses++
            return null
        }
        hits++
        lastAccess[entry.outputHash] = ++clock
        return blob
    }

    /** Stores a freshly cooked blob and records it in the manifest. */
    public fun store(
        assetId: String,
        inputHash: Long,
        cookerVersion: Int,
        cooked: ByteArray,
    ): CookManifestEntry {
        val outputHash = hashOf(cooked)
        if (store.get(outputHash) == null) {
            store.put(outputHash, cooked)
        }
        lastAccess[outputHash] = ++clock
        val entry =
            CookManifestEntry(assetId, inputHash, outputHash, cooked.size, cookerVersion)
        manifest[assetId] = entry
        evictIfNeeded(protectedHash = outputHash)
        return entry
    }

    public fun entry(assetId: String): CookManifestEntry? = manifest[assetId]

    public fun manifestEntries(): List<CookManifestEntry> = manifest.values.sortedBy { it.assetId }

    /** Drops manifest rows (and unreferenced blobs) for removed assets. */
    public fun prune(validAssetIds: Set<String>): Int {
        val removed = manifest.keys.filter { it !in validAssetIds }
        for (assetId in removed) manifest.remove(assetId)
        collectGarbage()
        return removed.size
    }

    /** Removes blobs no manifest entry references. Returns bytes freed. */
    public fun collectGarbage(): Long {
        val referenced = manifest.values.map { it.outputHash }.toSet()
        var freed = 0L
        for (key in store.keys()) {
            if (key !in referenced) {
                freed += store.get(key)?.size?.toLong() ?: 0L
                store.remove(key)
                lastAccess.remove(key)
            }
        }
        return freed
    }

    private fun evictIfNeeded(protectedHash: String) {
        while (store.totalBytes() > maxBytes) {
            val referenced = manifest.values.map { it.outputHash }.toSet()
            val candidates =
                store.keys().filter { it != protectedHash }
            if (candidates.isEmpty()) return
            // Prefer unreferenced blobs, then least recently accessed.
            val victim =
                candidates.minWithOrNull(
                    compareBy(
                        { if (it in referenced) 1 else 0 },
                        { lastAccess[it] ?: 0L },
                    ),
                ) ?: return
            store.remove(victim)
            lastAccess.remove(victim)
            evictions++
            val stale = manifest.entries.filter { it.value.outputHash == victim }
            for ((assetId, _) in stale) manifest.remove(assetId)
        }
    }

    /** Serializes the manifest as stable, diff-friendly text. */
    public fun manifestText(): String =
        manifestEntries().joinToString("\n") { entry ->
            "${entry.assetId}\t${ContentHash.hex(entry.inputHash)}\t" +
                "${entry.outputHash}\t${entry.outputSize}\t${entry.cookerVersion}"
        }

    public fun loadManifestText(text: String) {
        manifest.clear()
        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split('\t')
            require(parts.size == 5) { "bad manifest line: $line" }
            val entry =
                CookManifestEntry(
                    assetId = parts[0],
                    inputHash = parts[1].toULong(16).toLong(),
                    outputHash = parts[2],
                    outputSize = parts[3].toInt(),
                    cookerVersion = parts[4].toInt(),
                )
            manifest[entry.assetId] = entry
        }
    }
}

/** One unit of cook work for the executor. */
public class CookJob(
    public val assetId: String,
    public val inputHash: Long,
    public val cookerVersion: Int,
    public val dependencies: List<String> = emptyList(),
    public val cook: () -> ByteArray,
)

/** Per-asset outcome of a cook run. */
public enum class CookOutcome { COOKED, CACHE_HIT, FAILED, SKIPPED_DEPENDENCY_FAILED }

public data class CookJobResult(
    public val assetId: String,
    public val outcome: CookOutcome,
    public val outputSize: Int,
    public val error: String? = null,
)

/** Whole-run report; [toText] is stable across worker counts. */
public class CookRunReport(
    public val results: List<CookJobResult>,
) {
    public val cookedCount: Int get() = results.count { it.outcome == CookOutcome.COOKED }
    public val cacheHitCount: Int get() = results.count { it.outcome == CookOutcome.CACHE_HIT }
    public val failedCount: Int get() = results.count { it.outcome == CookOutcome.FAILED }
    public val succeeded: Boolean get() =
        failedCount == 0 &&
            results.none { it.outcome == CookOutcome.SKIPPED_DEPENDENCY_FAILED }

    public fun toText(): String =
        results.sortedBy { it.assetId }.joinToString("\n") { result ->
            "${result.assetId}\t${result.outcome}\t${result.outputSize}" +
                (result.error?.let { "\t$it" } ?: "")
        }
}

/**
 * Executes cook jobs level by level (dependencies first). Within a level
 * jobs are independent and may run on [workers] threads; results merge in
 * asset-id order so the report and manifest are deterministic. Failures
 * skip their dependents but never abort independent branches.
 */
public class CookExecutor(
    public val cache: CookCacheStore,
    public val workers: Int = 1,
) {
    init {
        require(workers >= 1) { "workers must be >= 1" }
    }

    public fun run(jobs: List<CookJob>): CookRunReport {
        val byId = jobs.associateBy { it.assetId }
        require(byId.size == jobs.size) { "duplicate cook job ids" }
        val levels = computeLevels(jobs, byId)
        val results = mutableListOf<CookJobResult>()
        val failed = mutableSetOf<String>()
        for (level in levels) {
            val levelResults = runLevel(level, failed)
            for (result in levelResults) {
                if (result.outcome == CookOutcome.FAILED ||
                    result.outcome == CookOutcome.SKIPPED_DEPENDENCY_FAILED
                ) {
                    failed.add(result.assetId)
                }
            }
            results.addAll(levelResults)
        }
        return CookRunReport(results.sortedBy { it.assetId })
    }

    private fun computeLevels(
        jobs: List<CookJob>,
        byId: Map<String, CookJob>,
    ): List<List<CookJob>> {
        val depth = HashMap<String, Int>()

        fun depthOf(
            job: CookJob,
            visiting: MutableSet<String>,
        ): Int {
            depth[job.assetId]?.let { return it }
            require(job.assetId !in visiting) { "cook dependency cycle at ${job.assetId}" }
            visiting.add(job.assetId)
            var max = -1
            for (dependency in job.dependencies) {
                val depJob =
                    byId[dependency]
                        ?: throw IllegalArgumentException(
                            "cook job ${job.assetId} depends on unknown $dependency",
                        )
                max = maxOf(max, depthOf(depJob, visiting))
            }
            visiting.remove(job.assetId)
            val result = max + 1
            depth[job.assetId] = result
            return result
        }
        for (job in jobs) depthOf(job, mutableSetOf())
        val maxDepth = depth.values.maxOrNull() ?: -1
        return (0..maxDepth).map { level ->
            jobs.filter { depth[it.assetId] == level }.sortedBy { it.assetId }
        }
    }

    private fun runLevel(
        level: List<CookJob>,
        failed: Set<String>,
    ): List<CookJobResult> {
        if (workers == 1 || level.size == 1) {
            return level.map { runJob(it, failed) }
        }
        val results = arrayOfNulls<CookJobResult>(level.size)
        val threads =
            (0 until minOf(workers, level.size)).map { workerIndex ->
                Thread {
                    var i = workerIndex
                    while (i < level.size) {
                        results[i] = runJob(level[i], failed)
                        i += workers
                    }
                }
            }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        return results.map { it!! }
    }

    private fun runJob(
        job: CookJob,
        failed: Set<String>,
    ): CookJobResult {
        if (job.dependencies.any { it in failed }) {
            return CookJobResult(
                job.assetId,
                CookOutcome.SKIPPED_DEPENDENCY_FAILED,
                0,
            )
        }
        val cached =
            synchronized(cache) {
                cache.lookup(job.assetId, job.inputHash, job.cookerVersion)
            }
        if (cached != null) {
            return CookJobResult(job.assetId, CookOutcome.CACHE_HIT, cached.size)
        }
        return try {
            val cooked = job.cook()
            synchronized(cache) {
                cache.store(job.assetId, job.inputHash, job.cookerVersion, cooked)
            }
            CookJobResult(job.assetId, CookOutcome.COOKED, cooked.size)
        } catch (e: Exception) {
            CookJobResult(job.assetId, CookOutcome.FAILED, 0, e.message ?: e.toString())
        }
    }
}

/**
 * Dependency-aware invalidation on top of the cache: given changed source
 * ids, returns every asset that must recook (transitive dependents),
 * in deterministic topological order.
 */
public object CookInvalidation {
    public fun affected(
        changed: Set<String>,
        dependencies: Map<String, List<String>>,
    ): List<String> {
        val dependents = HashMap<String, MutableList<String>>()
        for ((asset, deps) in dependencies) {
            for (dep in deps) {
                dependents.getOrPut(dep) { mutableListOf() }.add(asset)
            }
        }
        val affected = linkedSetOf<String>()
        val queue = ArrayDeque<String>()
        for (id in changed.sorted()) {
            if (affected.add(id)) queue.add(id)
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (dependent in dependents[current].orEmpty().sorted()) {
                if (affected.add(dependent)) queue.add(dependent)
            }
        }
        // Topological order: dependencies before dependents.
        val ordered = mutableListOf<String>()
        val visited = mutableSetOf<String>()

        fun visit(id: String) {
            if (!visited.add(id)) return
            for (dep in dependencies[id].orEmpty().sorted()) {
                if (dep in affected) visit(dep)
            }
            ordered.add(id)
        }
        for (id in affected.sorted()) visit(id)
        return ordered
    }
}
