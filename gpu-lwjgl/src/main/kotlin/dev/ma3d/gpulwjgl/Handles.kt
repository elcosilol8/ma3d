package dev.ma3d.gpulwjgl

/**
 * Generational handle table for native GPU objects.
 *
 * The render-pbr registry validates descriptors and hands out generational
 * handles; this table is the native side of the same contract: it maps a
 * slot index to the live driver object (GL name, Vk handle wrapper, shader
 * program, ...) plus the deleter that must run exactly once. Destroying a
 * stale handle is an error, destroying twice is an error, and [disposeAll]
 * tears everything down in reverse creation order so dependents (framebuffer
 * before its attachments, pipeline before its shaders) die first when the
 * caller created them in dependency order.
 *
 * The table is deliberately driver-agnostic: tests drive it with a fake
 * deleter and assert the exact disposal order, the GL/Vulkan backends drive
 * it with real `glDelete*`/`vkDestroy*` calls.
 */
public class NativeHandleTable<T : Any>(
    public val kind: String,
) {
    private class Slot<T : Any>(
        var value: T?,
        var generation: Int,
        var label: String,
        var creationOrder: Long,
        var deleter: ((T) -> Unit)?,
    )

    private val slots: MutableList<Slot<T>> = mutableListOf()
    private var nextCreationOrder: Long = 0
    private var disposed: Boolean = false

    public var totalCreated: Long = 0
        private set

    public var totalDestroyed: Long = 0
        private set

    public val liveCount: Int
        get() = slots.count { it.value != null }

    public val isDisposed: Boolean
        get() = disposed

    /** Registers [value] and returns its generational handle. */
    public fun create(
        value: T,
        label: String = "",
        deleter: (T) -> Unit,
    ): NativeHandle {
        check(!disposed) { "$kind table already disposed" }
        val freeIndex = slots.indexOfFirst { it.value == null }
        val order = nextCreationOrder++
        totalCreated++
        return if (freeIndex >= 0) {
            val slot = slots[freeIndex]
            slot.value = value
            slot.generation += 1
            slot.label = label
            slot.creationOrder = order
            slot.deleter = deleter
            NativeHandle(freeIndex, slot.generation)
        } else {
            slots.add(Slot(value, 1, label, order, deleter))
            NativeHandle(slots.size - 1, 1)
        }
    }

    public fun isLive(handle: NativeHandle): Boolean =
        handle.index in slots.indices &&
            slots[handle.index].value != null &&
            slots[handle.index].generation == handle.generation

    /** Live value for [handle], or throws naming the stale/unknown handle. */
    public fun get(handle: NativeHandle): T {
        require(handle.index in slots.indices) { "$kind handle ${handle.index} never existed" }
        val slot = slots[handle.index]
        require(slot.value != null && slot.generation == handle.generation) {
            "$kind handle ${handle.index} is stale (gen ${handle.generation}, current ${slot.generation}, label '${slot.label}')"
        }
        return slot.value!!
    }

    public fun getOrNull(handle: NativeHandle): T? = if (isLive(handle)) slots[handle.index].value else null

    public fun label(handle: NativeHandle): String = if (isLive(handle)) slots[handle.index].label else ""

    /**
     * Destroys [handle]: runs its deleter exactly once and frees the slot.
     * The slot is freed before the deleter runs so a deleter that (wrongly)
     * looks the handle up sees it as dead instead of recursing.
     */
    public fun destroy(handle: NativeHandle) {
        val value = get(handle)
        val slot = slots[handle.index]
        val deleter = slot.deleter
        slot.value = null
        slot.deleter = null
        slot.label = ""
        totalDestroyed++
        deleter?.invoke(value)
    }

    /** Destroys if live; returns whether anything was destroyed. */
    public fun destroyIfLive(handle: NativeHandle): Boolean {
        if (!isLive(handle)) return false
        destroy(handle)
        return true
    }

    /** Labels of everything still alive, oldest first: the leak report. */
    public fun leakReport(): List<String> =
        slots
            .filter { it.value != null }
            .sortedBy { it.creationOrder }
            .map { if (it.label.isEmpty()) "$kind#${slots.indexOf(it)}" else "$kind '${it.label}'" }

    /**
     * Destroys every live object in reverse creation order. Deleter failures
     * are collected and rethrown as one exception after the rest ran, so one
     * bad delete never leaks the remaining objects.
     */
    public fun disposeAll() {
        if (disposed) return
        disposed = true
        val live =
            slots.indices
                .filter { slots[it].value != null }
                .sortedByDescending { slots[it].creationOrder }
        val failures = mutableListOf<Throwable>()
        for (index in live) {
            val slot = slots[index]
            val value = slot.value ?: continue
            val deleter = slot.deleter
            slot.value = null
            slot.deleter = null
            slot.label = ""
            totalDestroyed++
            try {
                deleter?.invoke(value)
            } catch (failure: Throwable) {
                failures.add(failure)
            }
        }
        if (failures.isNotEmpty()) {
            val combined = IllegalStateException("$kind disposeAll: ${failures.size} deleter(s) failed")
            failures.forEach { combined.addSuppressed(it) }
            throw combined
        }
    }
}

/** Slot index + generation; generation 0 is never issued (INVALID). */
public data class NativeHandle(
    public val index: Int,
    public val generation: Int,
) {
    init {
        require(index >= 0 && generation >= 0) { "handle fields must be >= 0" }
    }

    public val isValid: Boolean
        get() = generation > 0

    public fun pack(): Long = (generation.toLong() shl 32) or (index.toLong() and 0xFFFF_FFFFL)

    public companion object {
        public val INVALID: NativeHandle = NativeHandle(0, 0)

        public fun unpack(packed: Long): NativeHandle = NativeHandle((packed and 0xFFFF_FFFFL).toInt(), (packed ushr 32).toInt())
    }
}

/** Kinds of native object a backend tracks, in teardown-safe order. */
public enum class NativeResourceKind {
    FRAMEBUFFER,
    PIPELINE,
    DESCRIPTOR_SET,
    SHADER,
    SAMPLER,
    TEXTURE,
    BUFFER,
    VERTEX_ARRAY,
    QUERY,
    SYNC,
}

/**
 * One registry for every native object of a backend instance. Tables are
 * disposed in [NativeResourceKind] declaration order (dependents first);
 * within a table, reverse creation order. [leakReport] names whatever the
 * caller forgot, per kind.
 */
public class NativeResourceRegistry {
    private val tables: MutableMap<NativeResourceKind, NativeHandleTable<Any>> = mutableMapOf()
    private var disposed: Boolean = false

    public val isDisposed: Boolean
        get() = disposed

    @Suppress("UNCHECKED_CAST")
    public fun <T : Any> table(kind: NativeResourceKind): NativeHandleTable<T> =
        tables.getOrPut(kind) { NativeHandleTable(kind.name.lowercase()) } as NativeHandleTable<T>

    public fun <T : Any> create(
        kind: NativeResourceKind,
        value: T,
        label: String = "",
        deleter: (T) -> Unit,
    ): NativeHandle {
        check(!disposed) { "native resource registry already disposed" }
        return table<T>(kind).create(value, label, deleter)
    }

    public fun <T : Any> get(
        kind: NativeResourceKind,
        handle: NativeHandle,
    ): T = table<T>(kind).get(handle)

    public fun isLive(
        kind: NativeResourceKind,
        handle: NativeHandle,
    ): Boolean = tables[kind]?.isLive(handle) == true

    public fun destroy(
        kind: NativeResourceKind,
        handle: NativeHandle,
    ) {
        table<Any>(kind).destroy(handle)
    }

    public fun liveCount(kind: NativeResourceKind): Int = tables[kind]?.liveCount ?: 0

    public val totalLive: Int
        get() = tables.values.sumOf { it.liveCount }

    public val totalCreated: Long
        get() = tables.values.sumOf { it.totalCreated }

    public val totalDestroyed: Long
        get() = tables.values.sumOf { it.totalDestroyed }

    /** Every live object, grouped by kind in teardown order. Empty = clean. */
    public fun leakReport(): List<String> = NativeResourceKind.entries.flatMap { kind -> tables[kind]?.leakReport().orEmpty() }

    public fun disposeAll() {
        if (disposed) return
        disposed = true
        val failures = mutableListOf<Throwable>()
        for (kind in NativeResourceKind.entries) {
            try {
                tables[kind]?.disposeAll()
            } catch (failure: Throwable) {
                failures.add(failure)
            }
        }
        if (failures.isNotEmpty()) {
            val combined = IllegalStateException("native registry disposeAll: ${failures.size} table(s) failed")
            failures.forEach { combined.addSuppressed(it) }
            throw combined
        }
    }
}
