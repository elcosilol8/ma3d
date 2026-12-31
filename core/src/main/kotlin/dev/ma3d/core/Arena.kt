package dev.ma3d.core

// Arena allocation for frame-scoped data.
//
// Engines allocate lots of short-lived data per frame (culling lists, draw
// items, scratch buffers). Arenas make that O(1) bump allocation with O(1)
// bulk reset instead of per-object GC pressure, and generational handles
// make use-after-reset detectable instead of silently corrupting.

/** Handle into an [ObjectArena]; stale after reset, which [ObjectArena.get] detects. */
public data class ArenaHandle(
    public val index: Int,
    public val generation: Int,
)

/**
 * Growable arena of objects addressed by generational handles.
 * [reset] invalidates every outstanding handle in O(1).
 */
public class ObjectArena<T>(
    initialCapacity: Int = 64,
) {
    init {
        require(initialCapacity > 0) { "initialCapacity must be > 0" }
    }

    private var storage: Array<Any?> = arrayOfNulls(initialCapacity)

    public var size: Int = 0
        private set

    public var generation: Int = 0
        private set

    public val capacity: Int get() = storage.size
    public val isEmpty: Boolean get() = size == 0

    public fun alloc(value: T): ArenaHandle {
        if (size == storage.size) storage = storage.copyOf(storage.size * 2)
        storage[size] = value
        return ArenaHandle(size++, generation)
    }

    /** Value for [handle], or null when the handle is stale or out of range. */
    public fun get(handle: ArenaHandle): T? {
        if (handle.generation != generation || handle.index !in 0 until size) return null
        @Suppress("UNCHECKED_CAST")
        return storage[handle.index] as T?
    }

    public fun require(handle: ArenaHandle): T =
        get(handle) ?: throw IllegalStateException("stale arena handle $handle (arena generation $generation, size $size)")

    public fun isValid(handle: ArenaHandle): Boolean = handle.generation == generation && handle.index in 0 until size

    /** Replaces the value at a valid handle; returns the previous value. */
    public fun set(
        handle: ArenaHandle,
        value: T,
    ): T {
        val previous = require(handle)
        storage[handle.index] = value
        return previous
    }

    /** Bulk-free: every handle issued so far becomes stale. Capacity is kept. */
    public fun reset() {
        for (i in 0 until size) storage[i] = null
        size = 0
        generation++
    }

    /** Shrinks backing storage to fit current contents (after a huge frame). */
    public fun trimToSize() {
        if (storage.size > maxOf(size, 1)) {
            storage = storage.copyOf(maxOf(size, 1))
        }
    }

    public fun toList(): List<T> =
        List(size) { index ->
            @Suppress("UNCHECKED_CAST")
            storage[index] as T
        }

    public fun forEach(visitor: (ArenaHandle, T) -> Unit) {
        for (i in 0 until size) {
            @Suppress("UNCHECKED_CAST")
            visitor(ArenaHandle(i, generation), storage[i] as T)
        }
    }
}

/**
 * Bump-pointer byte arena with alignment, for scratch buffers and staging
 * uploads. Allocations return offsets into [bytes]; [reset] rewinds.
 */
public class ByteArena(
    initialCapacity: Int = 4096,
) {
    init {
        require(initialCapacity > 0) { "initialCapacity must be > 0" }
    }

    private var buffer: ByteArray = ByteArray(initialCapacity)

    public var used: Int = 0
        private set

    public var highWaterMark: Int = 0
        private set

    public val capacity: Int get() = buffer.size
    public val remaining: Int get() = buffer.size - used

    /** Current backing array; only [0, used) is meaningful. Replaced on growth. */
    public fun bytes(): ByteArray = buffer

    /**
     * Allocates [byteCount] bytes aligned to [alignment] (power of two) and
     * returns the offset. Grows geometrically when needed.
     */
    public fun alloc(
        byteCount: Int,
        alignment: Int = 8,
    ): Int {
        require(byteCount >= 0) { "byteCount must be >= 0" }
        require(alignment > 0 && alignment and (alignment - 1) == 0) { "alignment must be a power of two" }
        val aligned = (used + alignment - 1) and (alignment - 1).inv()
        val end = aligned + byteCount
        if (end > buffer.size) {
            var newSize = buffer.size
            while (newSize < end) newSize *= 2
            buffer = buffer.copyOf(newSize)
        }
        used = end
        if (used > highWaterMark) highWaterMark = used
        return aligned
    }

    public fun allocInts(count: Int): Int = alloc(count * 4, 4)

    public fun allocFloats(count: Int): Int = alloc(count * 4, 4)

    public fun writeInt(
        offset: Int,
        value: Int,
    ) {
        require(offset + 4 <= used) { "writeInt outside allocated range" }
        buffer[offset] = value.toByte()
        buffer[offset + 1] = (value ushr 8).toByte()
        buffer[offset + 2] = (value ushr 16).toByte()
        buffer[offset + 3] = (value ushr 24).toByte()
    }

    public fun readInt(offset: Int): Int {
        require(offset + 4 <= used) { "readInt outside allocated range" }
        return (buffer[offset].toInt() and 0xFF) or
            ((buffer[offset + 1].toInt() and 0xFF) shl 8) or
            ((buffer[offset + 2].toInt() and 0xFF) shl 16) or
            ((buffer[offset + 3].toInt() and 0xFF) shl 24)
    }

    public fun writeFloat(
        offset: Int,
        value: Float,
    ): Unit = writeInt(offset, value.toRawBits())

    public fun readFloat(offset: Int): Float = Float.fromBits(readInt(offset))

    public fun writeBytes(
        offset: Int,
        source: ByteArray,
    ) {
        require(offset + source.size <= used) { "writeBytes outside allocated range" }
        source.copyInto(buffer, offset)
    }

    /** Copy of the allocated region [offset, offset+count). */
    public fun slice(
        offset: Int,
        count: Int,
    ): ByteArray {
        require(offset >= 0 && offset + count <= used) { "slice outside allocated range" }
        return buffer.copyOfRange(offset, offset + count)
    }

    /** Checkpoint/rewind pair for nested scratch usage within a frame. */
    public fun checkpoint(): Int = used

    public fun rewind(checkpoint: Int) {
        require(checkpoint in 0..used) { "checkpoint $checkpoint outside [0, $used]" }
        used = checkpoint
    }

    public fun reset() {
        used = 0
    }

    public fun resetHighWaterMark() {
        highWaterMark = used
    }
}

/**
 * Double-buffered frame arena: the current frame writes into one arena while
 * the previous frame's data stays readable (render thread pattern), then
 * [swap] recycles the older one.
 */
public class DoubleBufferedArena<T>(
    initialCapacity: Int = 64,
) {
    private var currentArena: ObjectArena<T> = ObjectArena(initialCapacity)
    private var previousArena: ObjectArena<T> = ObjectArena(initialCapacity)

    public val current: ObjectArena<T> get() = currentArena
    public val previous: ObjectArena<T> get() = previousArena

    public fun alloc(value: T): ArenaHandle = currentArena.alloc(value)

    /** Ends the frame: previous data is recycled, current becomes previous. */
    public fun swap() {
        val recycled = previousArena
        recycled.reset()
        previousArena = currentArena
        currentArena = recycled
    }
}

/**
 * Free-list pool for reusable objects with reset hooks and usage stats.
 * Deterministic: reuse order is LIFO over release order.
 */
public class FreeListPool<T>(
    private val factory: () -> T,
    private val onRelease: (T) -> Unit = {},
    public val maxPooled: Int = 128,
) {
    init {
        require(maxPooled >= 0) { "maxPooled must be >= 0" }
    }

    private val free: ArrayDeque<T> = ArrayDeque()

    public var createdCount: Int = 0
        private set

    public var reusedCount: Int = 0
        private set

    public var droppedCount: Int = 0
        private set

    public val pooledCount: Int get() = free.size

    public fun acquire(): T {
        if (free.isNotEmpty()) {
            reusedCount++
            return free.removeLast()
        }
        createdCount++
        return factory()
    }

    public fun release(item: T) {
        onRelease(item)
        if (free.size < maxPooled) {
            free.addLast(item)
        } else {
            droppedCount++
        }
    }

    /** Acquires, runs [block], and always releases — the safe borrow pattern. */
    public fun <R> withItem(block: (T) -> R): R {
        val item = acquire()
        try {
            return block(item)
        } finally {
            release(item)
        }
    }

    public fun prewarm(count: Int) {
        require(count >= 0) { "count must be >= 0" }
        repeat(minOf(count, maxPooled - free.size).coerceAtLeast(0)) {
            createdCount++
            free.addLast(factory())
        }
    }

    public fun clear() {
        free.clear()
    }
}
