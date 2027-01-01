package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.RotError
import dev.ma3d.rotlang.RotOutcome
import dev.ma3d.rotlang.RotResult
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.rotErr
import dev.ma3d.rotlang.rotOk

/*
 * Asset streaming for Rotlang games (wave 5): the script declares its
 * asset catalog (sprites, audio, scenes, data), requests loads with
 * priorities, and the host streams them in under a per-tick byte budget
 * with dependency closure, an LRU cache, reference pinning and typed
 * errors. The Kotlin shell supplies real bytes through [GameAssets.loader];
 * without one, loads complete deterministically from the declared sizes
 * alone, which is what makes loading screens and streaming logic
 * testable headless and replayable.
 *
 * Model rules:
 * - Dependencies load before dependents; requesting an asset requests
 *   its whole closure. Cycles are rejected at declaration time.
 * - At most [GameAssets.bytesPerTick] bytes stream per tick, highest
 *   priority first (ties: request order). Partial progress is visible,
 *   so loading bars are honest.
 * - Loaded assets live in a byte-budgeted cache; least-recently-used
 *   unpinned assets evict first. Pinning (refcount) protects assets in
 *   use by live entities/scenes.
 * - Failures are typed results (`asset.*` codes): unknown id, missing
 *   dependency, checksum mismatch, cache too small for a pinned set.
 * - Hot reload: bumping an asset's version invalidates the cached copy
 *   and re-queues it if it was loaded, so Studio edits stream back in.
 */

/** Asset categories the catalog understands. */
public enum class AssetKind {
    TEXTURE,
    SPRITE,
    AUDIO,
    MUSIC,
    SCENE,
    DATA,
    FONT,
    MODEL,
    SHADER,
    OTHER,
    ;

    public companion object {
        public fun parse(name: String): AssetKind? =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: when (name.lowercase()) {
                    "image", "png", "jpg" -> TEXTURE
                    "sound", "sfx", "wav", "ogg" -> AUDIO
                    "level", "map" -> SCENE
                    "json", "text", "csv" -> DATA
                    "mesh" -> MODEL
                    else -> null
                }
    }
}

/** Load lifecycle of one asset. */
public enum class AssetState {
    DECLARED,
    QUEUED,
    LOADING,
    LOADED,
    FAILED,
    EVICTED,
}

/** One catalog entry declared by the script/Studio. */
public data class AssetDecl(
    public val id: String,
    public val kind: AssetKind,
    /** Declared size in bytes; drives streaming time and cache cost. */
    public val sizeBytes: Long,
    public val dependencies: List<String> = emptyList(),
    /** Bundle/group name for preload sets ("level-3", "ui"). */
    public val bundle: String = "",
    /** Expected checksum (any stable string); empty = unchecked. */
    public val checksum: String = "",
    public val version: Int = 1,
)

/** Observable state of one asset. */
public data class AssetSnapshot(
    public val id: String,
    public val kind: AssetKind,
    public val state: AssetState,
    public val sizeBytes: Long,
    public val loadedBytes: Long,
    public val progress: Double,
    public val priority: Int,
    public val refCount: Int,
    public val version: Int,
    public val error: RotError?,
)

/** Aggregate loading progress, for loading screens. */
public data class AssetProgress(
    public val queued: Int,
    public val loading: Int,
    public val loaded: Int,
    public val failed: Int,
    public val bytesLoaded: Long,
    public val bytesTotal: Long,
) {
    /** 0..1 over queued+loading+loaded bytes; 1 when nothing pending. */
    public val fraction: Double
        get() = if (bytesTotal <= 0L) 1.0 else (bytesLoaded.toDouble() / bytesTotal).coerceIn(0.0, 1.0)

    public val isComplete: Boolean
        get() = queued == 0 && loading == 0
}

/** Result of one streaming pump. */
public data class AssetPumpReport(
    public val tick: Long,
    public val bytesStreamed: Long,
    public val completed: List<String>,
    public val failed: List<String>,
    public val evicted: List<String>,
)

/** Restorable copy of [GameAssets] catalog + states. */
public data class GameAssetsSnapshot(
    public val catalog: List<AssetDecl>,
    public val states: Map<String, AssetState>,
    public val refCounts: Map<String, Int>,
    public val cacheBudgetBytes: Long,
    public val bytesPerTick: Long,
)

/**
 * The asset catalog and streamer. [loader] is the shell hook returning
 * an asset's checksum once its bytes are in (or an error); the default
 * loader accepts everything, for headless/deterministic runs.
 */
public class GameAssets {
    public var loader: ((AssetDecl) -> RotOutcome<String>)? = null
    public var bytesPerTick: Long = DEFAULT_BYTES_PER_TICK
        private set
    public var cacheBudgetBytes: Long = DEFAULT_CACHE_BUDGET
        private set
    public var currentTick: Long = 0L
        private set

    private class Entry(
        var decl: AssetDecl,
    ) {
        var state: AssetState = AssetState.DECLARED
        var loadedBytes: Long = 0L
        var priority: Int = 0
        var requestOrder: Long = 0L
        var refCount: Int = 0
        var lastUsedTick: Long = 0L
        var error: RotError? = null
        var data: RotValue = RotValue.NullValue
    }

    private val entries: LinkedHashMap<String, Entry> = LinkedHashMap()
    private var nextRequestOrder: Long = 1L

    /** Sets streaming/cache budgets (clamped to positive values). */
    public fun configure(
        bytesPerTick: Long = this.bytesPerTick,
        cacheBudgetBytes: Long = this.cacheBudgetBytes,
    ) {
        this.bytesPerTick = bytesPerTick.coerceAtLeast(1L)
        this.cacheBudgetBytes = cacheBudgetBytes.coerceAtLeast(1L)
    }

    /**
     * Declares an asset. Dependencies may be declared later (forward
     * references), but a declaration that closes a dependency cycle is
     * rejected with the cycle in the error details.
     */
    public fun declare(decl: AssetDecl): RotOutcome<AssetDecl> {
        if (decl.id.isBlank()) return rotErr(RotError.invalidArgument("asset id", "must not be blank"))
        if (decl.sizeBytes < 0L) return rotErr(RotError.invalidArgument("asset size", "must not be negative"))
        val existing = entries[decl.id]
        if (existing != null && existing.decl != decl) {
            return rotErr(RotError.duplicate("asset", decl.id))
        }
        val cycle = findCycle(decl)
        if (cycle != null) {
            return rotErr(
                RotError(
                    "asset.dependency_cycle",
                    "dependency cycle: ${cycle.joinToString(" -> ")}",
                    mapOf("cycle" to RotValue.ListValue(cycle.map { RotValue.StringValue(it) })),
                ),
            )
        }
        if (existing == null) entries[decl.id] = Entry(decl)
        return rotOk(decl)
    }

    public fun decl(id: String): AssetDecl? = entries[id]?.decl

    public fun catalog(): List<AssetDecl> = entries.values.map { it.decl }

    public fun assetIds(): List<String> = entries.keys.toList()

    /** Dependency closure of [id] in load order (deps first, id last). */
    public fun closure(id: String): RotOutcome<List<String>> {
        if (id !in entries) return rotErr(RotError.notFound("asset", id))
        val ordered = mutableListOf<String>()
        val visited = mutableSetOf<String>()

        fun visit(current: String): RotError? {
            if (!visited.add(current)) return null
            val entry =
                entries[current]
                    ?: return RotError(
                        "asset.missing_dependency",
                        "asset '$id' depends on undeclared '$current'",
                        mapOf("dependency" to RotValue.StringValue(current)),
                    )
            for (dependency in entry.decl.dependencies) {
                visit(dependency)?.let { return it }
            }
            ordered += current
            return null
        }
        visit(id)?.let { return rotErr(it) }
        return rotOk(ordered)
    }

    /**
     * Requests [id] (and its dependency closure) at [priority]; higher
     * streams first. Already-loaded assets are touched (LRU) and stay.
     * Returns the closure that was queued or already present.
     */
    public fun request(
        id: String,
        priority: Int = 0,
    ): RotOutcome<List<String>> {
        val closure =
            when (val result = closure(id)) {
                is RotResult.Ok -> result.value
                is RotResult.Err -> return rotErr(result.error)
            }
        for (assetId in closure) {
            val entry = entries.getValue(assetId)
            when (entry.state) {
                AssetState.LOADED -> entry.lastUsedTick = currentTick
                AssetState.QUEUED, AssetState.LOADING -> {
                    if (priority > entry.priority) entry.priority = priority
                }
                else -> {
                    entry.state = AssetState.QUEUED
                    entry.loadedBytes = 0L
                    entry.priority = priority
                    entry.requestOrder = nextRequestOrder++
                    entry.error = null
                }
            }
        }
        return rotOk(closure)
    }

    /** Requests every asset in a bundle; returns how many were queued. */
    public fun requestBundle(
        bundle: String,
        priority: Int = 0,
    ): RotOutcome<Int> {
        val members = entries.values.filter { it.decl.bundle == bundle }
        if (members.isEmpty()) return rotErr(RotError.notFound("asset bundle", bundle))
        var queued = 0
        for (member in members) {
            when (val result = request(member.decl.id, priority)) {
                is RotResult.Ok -> queued += result.value.size
                is RotResult.Err -> return rotErr(result.error)
            }
        }
        return rotOk(queued)
    }

    /** Cancels a queued/loading request (loaded assets stay cached). */
    public fun cancel(id: String): Boolean {
        val entry = entries[id] ?: return false
        if (entry.state != AssetState.QUEUED && entry.state != AssetState.LOADING) return false
        entry.state = AssetState.DECLARED
        entry.loadedBytes = 0L
        return true
    }

    /** Pins an asset against eviction; returns the new refcount. */
    public fun acquire(id: String): RotOutcome<Int> {
        val entry = entries[id] ?: return rotErr(RotError.notFound("asset", id))
        entry.refCount++
        entry.lastUsedTick = currentTick
        return rotOk(entry.refCount)
    }

    /** Drops a pin; returns the new refcount (never below 0). */
    public fun release(id: String): RotOutcome<Int> {
        val entry = entries[id] ?: return rotErr(RotError.notFound("asset", id))
        entry.refCount = maxOf(0, entry.refCount - 1)
        return rotOk(entry.refCount)
    }

    public fun state(id: String): AssetState? = entries[id]?.state

    public fun isLoaded(id: String): Boolean = entries[id]?.state == AssetState.LOADED

    /** Snapshot of one asset, or null when undeclared. */
    public fun asset(id: String): AssetSnapshot? = entries[id]?.let { snapshotOf(it) }

    public fun assets(): List<AssetSnapshot> = entries.values.map { snapshotOf(it) }

    /** Stores script-visible data for a loaded asset (parsed JSON etc.). */
    public fun setData(
        id: String,
        data: RotValue,
    ): RotOutcome<Unit> {
        val entry = entries[id] ?: return rotErr(RotError.notFound("asset", id))
        entry.data =
            dev.ma3d.rotlang.RotValues
                .deepCopy(data)
        entry.lastUsedTick = currentTick
        return rotOk(Unit)
    }

    /** Data stored with [setData]; null when undeclared. */
    public fun data(id: String): RotValue? =
        entries[id]?.data?.let {
            dev.ma3d.rotlang.RotValues
                .deepCopy(it)
        }

    /** Aggregate progress over everything requested so far. */
    public fun progress(): AssetProgress {
        var queued = 0
        var loading = 0
        var loaded = 0
        var failed = 0
        var bytesLoaded = 0L
        var bytesTotal = 0L
        for (entry in entries.values) {
            when (entry.state) {
                AssetState.QUEUED -> {
                    queued++
                    bytesTotal += entry.decl.sizeBytes
                }
                AssetState.LOADING -> {
                    loading++
                    bytesTotal += entry.decl.sizeBytes
                    bytesLoaded += entry.loadedBytes
                }
                AssetState.LOADED -> {
                    loaded++
                    bytesTotal += entry.decl.sizeBytes
                    bytesLoaded += entry.decl.sizeBytes
                }
                AssetState.FAILED -> failed++
                else -> Unit
            }
        }
        return AssetProgress(queued, loading, loaded, failed, bytesLoaded, bytesTotal)
    }

    /** Bytes currently held by loaded assets in the cache. */
    public fun cacheBytes(): Long = entries.values.filter { it.state == AssetState.LOADED }.sumOf { it.decl.sizeBytes }

    /**
     * Streams up to [bytesPerTick] bytes at host [tick]: dependencies
     * complete before dependents start, priorities order the queue, and
     * finishing an asset verifies its checksum through [loader] and may
     * evict LRU unpinned assets to fit the cache budget.
     */
    public fun pump(tick: Long): AssetPumpReport {
        currentTick = maxOf(currentTick, tick)
        var budget = bytesPerTick
        var streamed = 0L
        val completed = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val evicted = mutableListOf<String>()
        while (budget > 0L) {
            val next = nextStreamable() ?: break
            next.state = AssetState.LOADING
            val remaining = next.decl.sizeBytes - next.loadedBytes
            val chunk = minOf(budget, maxOf(remaining, 1L))
            next.loadedBytes += chunk
            budget -= chunk
            streamed += chunk
            if (next.loadedBytes >= next.decl.sizeBytes) {
                finishLoad(next, completed, failed, evicted)
            }
        }
        return AssetPumpReport(currentTick, streamed, completed, failed, evicted)
    }

    /**
     * Hot-reload invalidation: bumps [id] to a new version, dropping the
     * cached copy and re-queueing it when it was loaded or pinned.
     */
    public fun invalidate(
        id: String,
        newVersion: Int = 0,
        newSizeBytes: Long = -1L,
        newChecksum: String = "",
    ): RotOutcome<AssetDecl> {
        val entry = entries[id] ?: return rotErr(RotError.notFound("asset", id))
        val wasLoaded = entry.state == AssetState.LOADED || entry.refCount > 0
        entry.decl =
            entry.decl.copy(
                version = if (newVersion > 0) newVersion else entry.decl.version + 1,
                sizeBytes = if (newSizeBytes >= 0) newSizeBytes else entry.decl.sizeBytes,
                checksum = newChecksum.ifEmpty { entry.decl.checksum },
            )
        entry.loadedBytes = 0L
        entry.error = null
        entry.state = if (wasLoaded) AssetState.QUEUED else AssetState.DECLARED
        if (wasLoaded) entry.requestOrder = nextRequestOrder++
        return rotOk(entry.decl)
    }

    /** Evicts one loaded, unpinned asset; false otherwise. */
    public fun evict(id: String): Boolean {
        val entry = entries[id] ?: return false
        if (entry.state != AssetState.LOADED || entry.refCount > 0) return false
        entry.state = AssetState.EVICTED
        entry.loadedBytes = 0L
        return true
    }

    public fun snapshot(): GameAssetsSnapshot =
        GameAssetsSnapshot(
            catalog = catalog(),
            states = entries.mapValues { it.value.state },
            refCounts = entries.mapValues { it.value.refCount },
            cacheBudgetBytes = cacheBudgetBytes,
            bytesPerTick = bytesPerTick,
        )

    public fun restore(snapshot: GameAssetsSnapshot) {
        entries.clear()
        for (decl in snapshot.catalog) {
            val entry = Entry(decl)
            entry.state = snapshot.states[decl.id] ?: AssetState.DECLARED
            if (entry.state == AssetState.LOADING) entry.state = AssetState.QUEUED
            if (entry.state == AssetState.LOADED) entry.loadedBytes = decl.sizeBytes
            entry.refCount = snapshot.refCounts[decl.id] ?: 0
            entries[decl.id] = entry
        }
        cacheBudgetBytes = snapshot.cacheBudgetBytes
        bytesPerTick = snapshot.bytesPerTick
    }

    public fun reset() {
        entries.clear()
        nextRequestOrder = 1L
        currentTick = 0L
        bytesPerTick = DEFAULT_BYTES_PER_TICK
        cacheBudgetBytes = DEFAULT_CACHE_BUDGET
    }

    /** Canonical summary folded into `RotGameHost.stateHash`. */
    public fun hashSummary(): String =
        buildString {
            append("assets:").append(entries.size)
            for (entry in entries.values.sortedBy { it.decl.id }) {
                append(";s").append(entry.decl.id).append(',').append(entry.state)
                append(',').append(entry.decl.version).append(',').append(entry.refCount)
            }
        }

    private fun snapshotOf(entry: Entry): AssetSnapshot =
        AssetSnapshot(
            id = entry.decl.id,
            kind = entry.decl.kind,
            state = entry.state,
            sizeBytes = entry.decl.sizeBytes,
            loadedBytes = entry.loadedBytes,
            progress =
                if (entry.decl.sizeBytes <= 0L) {
                    if (entry.state == AssetState.LOADED) 1.0 else 0.0
                } else {
                    (entry.loadedBytes.toDouble() / entry.decl.sizeBytes).coerceIn(0.0, 1.0)
                },
            priority = entry.priority,
            refCount = entry.refCount,
            version = entry.decl.version,
            error = entry.error,
        )

    private fun findCycle(candidate: AssetDecl): List<String>? {
        val graph = entries.mapValues { it.value.decl.dependencies } + (candidate.id to candidate.dependencies)
        val stack = mutableListOf<String>()
        val done = mutableSetOf<String>()

        fun visit(id: String): List<String>? {
            if (id in done) return null
            if (id in stack) return stack.drop(stack.indexOf(id)) + id
            stack += id
            for (dependency in graph[id] ?: emptyList()) {
                visit(dependency)?.let { return it }
            }
            stack.removeAt(stack.size - 1)
            done += id
            return null
        }
        return visit(candidate.id)
    }

    private fun nextStreamable(): Entry? =
        entries.values
            .filter { it.state == AssetState.QUEUED || it.state == AssetState.LOADING }
            .filter { entry ->
                entry.decl.dependencies.all { dependency ->
                    entries[dependency]?.state == AssetState.LOADED
                }
            }.sortedWith(
                compareByDescending<Entry> { it.priority }
                    .thenBy { it.requestOrder }
                    .thenBy { it.decl.id },
            ).firstOrNull()

    private fun finishLoad(
        entry: Entry,
        completed: MutableList<String>,
        failed: MutableList<String>,
        evicted: MutableList<String>,
    ) {
        val loadOutcome = loader?.invoke(entry.decl) ?: rotOk(entry.decl.checksum)
        when (loadOutcome) {
            is RotResult.Err -> {
                entry.state = AssetState.FAILED
                entry.error = loadOutcome.error
                failed += entry.decl.id
                return
            }
            is RotResult.Ok -> {
                if (entry.decl.checksum.isNotEmpty() && loadOutcome.value != entry.decl.checksum) {
                    entry.state = AssetState.FAILED
                    entry.error =
                        RotError(
                            "asset.checksum_mismatch",
                            "asset '${entry.decl.id}' checksum mismatch",
                            mapOf(
                                "expected" to RotValue.StringValue(entry.decl.checksum),
                                "actual" to RotValue.StringValue(loadOutcome.value),
                            ),
                        )
                    failed += entry.decl.id
                    return
                }
            }
        }
        entry.state = AssetState.LOADED
        entry.loadedBytes = entry.decl.sizeBytes
        entry.lastUsedTick = currentTick
        entry.error = null
        completed += entry.decl.id
        evictToFit(entry, evicted)
    }

    private fun evictToFit(
        justLoaded: Entry,
        evicted: MutableList<String>,
    ) {
        while (cacheBytes() > cacheBudgetBytes) {
            val victim =
                entries.values
                    .filter {
                        it.state == AssetState.LOADED &&
                            it.refCount == 0 &&
                            it.decl.id != justLoaded.decl.id
                    }.minWithOrNull(compareBy<Entry> { it.lastUsedTick }.thenBy { it.decl.id })
                    ?: break
            victim.state = AssetState.EVICTED
            victim.loadedBytes = 0L
            evicted += victim.decl.id
        }
    }

    public companion object {
        public const val DEFAULT_BYTES_PER_TICK: Long = 256L * 1024L
        public const val DEFAULT_CACHE_BUDGET: Long = 64L * 1024L * 1024L
    }
}
