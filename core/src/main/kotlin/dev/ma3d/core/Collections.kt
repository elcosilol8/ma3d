package dev.ma3d.core

/**
 * Deterministic data structures for engine code: ring buffer, object pool,
 * sparse set, bit set, priority queue, small-vector, free list and an
 * insertion-ordered hash map wrapper with stable iteration.
 */
public class RingBuffer<T>(
    public val capacity: Int,
) {
    private val storage: Array<Any?> = arrayOfNulls(capacity)
    private var head: Int = 0
    public var size: Int = 0
        private set

    init {
        require(capacity >= 1) { "capacity must be >= 1" }
    }

    public val isEmpty: Boolean get() = size == 0
    public val isFull: Boolean get() = size == capacity

    /** Adds an element, overwriting the oldest when full. Returns the evicted element. */
    public fun push(value: T): T? {
        val index = (head + size) % capacity

        @Suppress("UNCHECKED_CAST")
        val evicted = if (isFull) storage[head] as T else null
        storage[index] = value
        if (isFull) {
            head = (head + 1) % capacity
        } else {
            size++
        }
        return evicted
    }

    public fun popOldest(): T? {
        if (isEmpty) return null
        @Suppress("UNCHECKED_CAST")
        val value = storage[head] as T
        storage[head] = null
        head = (head + 1) % capacity
        size--
        return value
    }

    public fun peekOldest(): T? {
        if (isEmpty) return null
        @Suppress("UNCHECKED_CAST")
        return storage[head] as T
    }

    public fun peekNewest(): T? {
        if (isEmpty) return null
        @Suppress("UNCHECKED_CAST")
        return storage[(head + size - 1) % capacity] as T
    }

    public operator fun get(index: Int): T {
        require(index in 0 until size) { "ring buffer index out of range" }
        @Suppress("UNCHECKED_CAST")
        return storage[(head + index) % capacity] as T
    }

    public fun toList(): List<T> = List(size) { get(it) }

    public fun clear() {
        storage.fill(null)
        head = 0
        size = 0
    }
}

/** Fixed-capacity object pool with reset hook; avoids per-frame allocation. */
public class ObjectPool<T>(
    public val capacity: Int,
    private val factory: () -> T,
    private val reset: (T) -> Unit = {},
) {
    private val free: ArrayDeque<T> = ArrayDeque()
    public var createdCount: Int = 0
        private set
    public var inUseCount: Int = 0
        private set

    init {
        require(capacity >= 1) { "capacity must be >= 1" }
    }

    /** Returns a pooled object, or null when the pool is exhausted. */
    public fun acquire(): T? {
        val value =
            when {
                free.isNotEmpty() -> free.removeLast()
                createdCount < capacity -> {
                    createdCount++
                    factory()
                }
                else -> return null
            }
        inUseCount++
        return value
    }

    public fun release(value: T) {
        check(inUseCount > 0) { "release without acquire" }
        reset(value)
        free.add(value)
        inUseCount--
    }

    public inline fun <R> withObject(block: (T) -> R): R? {
        val value = acquire() ?: return null
        try {
            return block(value)
        } finally {
            release(value)
        }
    }

    public fun prewarm(count: Int) {
        val toCreate = minOf(count, capacity - createdCount)
        repeat(toCreate) {
            free.add(factory())
            createdCount++
        }
    }
}

/** Sparse set mapping entity ids to dense indices with O(1) insert/remove/lookup. */
public class SparseSet {
    private var sparse: IntArray = IntArray(64) { -1 }
    private val dense: MutableList<Int> = mutableListOf()

    public val size: Int get() = dense.size
    public val isEmpty: Boolean get() = dense.isEmpty()

    public operator fun contains(id: Int): Boolean = id in sparse.indices && sparse[id] >= 0 && dense[sparse[id]] == id

    public fun add(id: Int): Boolean {
        require(id >= 0) { "id must be >= 0" }
        if (id >= sparse.size) {
            val newSize = maxOf(id + 1, sparse.size * 2)
            val newSparse = IntArray(newSize) { -1 }
            sparse.copyInto(newSparse)
            sparse = newSparse
        }
        if (contains(id)) return false
        sparse[id] = dense.size
        dense.add(id)
        return true
    }

    public fun remove(id: Int): Boolean {
        if (!contains(id)) return false
        val index = sparse[id]
        val last = dense[dense.size - 1]
        dense[index] = last
        sparse[last] = index
        dense.removeAt(dense.size - 1)
        sparse[id] = -1
        return true
    }

    public fun indexOf(id: Int): Int = if (contains(id)) sparse[id] else -1

    public fun idAt(index: Int): Int = dense[index]

    public fun ids(): List<Int> = dense.toList()

    public fun clear() {
        for (id in dense) sparse[id] = -1
        dense.clear()
    }
}

/** Dense component storage keyed by entity id, backed by a [SparseSet]. */
public class SparseMap<T> {
    private val set: SparseSet = SparseSet()
    private val values: MutableList<T> = mutableListOf()

    public val size: Int get() = set.size

    public operator fun contains(id: Int): Boolean = id in set

    public operator fun get(id: Int): T? {
        val index = set.indexOf(id)
        return if (index >= 0) values[index] else null
    }

    public fun put(
        id: Int,
        value: T,
    ): T? {
        val index = set.indexOf(id)
        if (index >= 0) {
            val previous = values[index]
            values[index] = value
            return previous
        }
        set.add(id)
        values.add(value)
        return null
    }

    public fun remove(id: Int): T? {
        val index = set.indexOf(id)
        if (index < 0) return null
        val removed = values[index]
        val lastIndex = values.size - 1
        values[index] = values[lastIndex]
        values.removeAt(lastIndex)
        set.remove(id)
        return removed
    }

    public fun forEach(action: (Int, T) -> Unit) {
        for (index in 0 until set.size) {
            action(set.idAt(index), values[index])
        }
    }

    public fun ids(): List<Int> = set.ids()

    public fun clear() {
        set.clear()
        values.clear()
    }
}

/** Growable bit set with set algebra. */
public class BitSet(
    initialCapacityBits: Int = 64,
) {
    private var words: LongArray = LongArray(maxOf(1, (initialCapacityBits + 63) / 64))
    public var size: Int = 0
        private set

    private fun ensureCapacity(bitIndex: Int) {
        val wordIndex = bitIndex / 64
        if (wordIndex >= words.size) {
            words = words.copyOf(maxOf(wordIndex + 1, words.size * 2))
        }
    }

    public fun set(bitIndex: Int) {
        require(bitIndex >= 0) { "bit index must be >= 0" }
        ensureCapacity(bitIndex)
        val mask = 1L shl (bitIndex % 64)
        if (words[bitIndex / 64] and mask == 0L) {
            words[bitIndex / 64] = words[bitIndex / 64] or mask
            size++
        }
    }

    public fun clear(bitIndex: Int) {
        if (bitIndex < 0 || bitIndex / 64 >= words.size) return
        val mask = 1L shl (bitIndex % 64)
        if (words[bitIndex / 64] and mask != 0L) {
            words[bitIndex / 64] = words[bitIndex / 64] and mask.inv()
            size--
        }
    }

    public operator fun get(bitIndex: Int): Boolean {
        if (bitIndex < 0 || bitIndex / 64 >= words.size) return false
        return words[bitIndex / 64] and (1L shl (bitIndex % 64)) != 0L
    }

    public fun toggle(bitIndex: Int) {
        if (get(bitIndex)) clear(bitIndex) else set(bitIndex)
    }

    public fun and(other: BitSet): BitSet {
        val result = BitSet()
        result.words = LongArray(maxOf(words.size, other.words.size))
        for (i in result.words.indices) {
            val a = if (i < words.size) words[i] else 0L
            val b = if (i < other.words.size) other.words[i] else 0L
            result.words[i] = a and b
        }
        result.recount()
        return result
    }

    public fun or(other: BitSet): BitSet {
        val result = BitSet()
        result.words = LongArray(maxOf(words.size, other.words.size))
        for (i in result.words.indices) {
            val a = if (i < words.size) words[i] else 0L
            val b = if (i < other.words.size) other.words[i] else 0L
            result.words[i] = a or b
        }
        result.recount()
        return result
    }

    public fun xor(other: BitSet): BitSet {
        val result = BitSet()
        result.words = LongArray(maxOf(words.size, other.words.size))
        for (i in result.words.indices) {
            val a = if (i < words.size) words[i] else 0L
            val b = if (i < other.words.size) other.words[i] else 0L
            result.words[i] = a xor b
        }
        result.recount()
        return result
    }

    public fun andNot(other: BitSet): BitSet {
        val result = BitSet()
        result.words = LongArray(words.size)
        for (i in words.indices) {
            val b = if (i < other.words.size) other.words[i] else 0L
            result.words[i] = words[i] and b.inv()
        }
        result.recount()
        return result
    }

    public fun intersects(other: BitSet): Boolean {
        for (i in 0 until minOf(words.size, other.words.size)) {
            if (words[i] and other.words[i] != 0L) return true
        }
        return false
    }

    public fun isSubsetOf(other: BitSet): Boolean {
        for (i in words.indices) {
            val b = if (i < other.words.size) other.words[i] else 0L
            if (words[i] and b.inv() != 0L) return false
        }
        return true
    }

    public fun nextSetBit(fromIndex: Int): Int {
        var wordIndex = fromIndex / 64
        if (wordIndex >= words.size) return -1
        var word = words[wordIndex] and (-1L shl (fromIndex % 64))
        while (true) {
            if (word != 0L) {
                return wordIndex * 64 + java.lang.Long.numberOfTrailingZeros(word)
            }
            wordIndex++
            if (wordIndex >= words.size) return -1
            word = words[wordIndex]
        }
    }

    public fun toList(): List<Int> {
        val result = mutableListOf<Int>()
        var bit = nextSetBit(0)
        while (bit >= 0) {
            result.add(bit)
            bit = nextSetBit(bit + 1)
        }
        return result
    }

    public fun copy(): BitSet {
        val result = BitSet()
        result.words = words.copyOf()
        result.size = size
        return result
    }

    private fun recount() {
        size = words.sumOf { java.lang.Long.bitCount(it) }
    }

    override fun equals(other: Any?): Boolean {
        if (other !is BitSet) return false
        if (size != other.size) return false
        for (i in 0 until maxOf(words.size, other.words.size)) {
            val a = if (i < words.size) words[i] else 0L
            val b = if (i < other.words.size) other.words[i] else 0L
            if (a != b) return false
        }
        return true
    }

    override fun hashCode(): Int = toList().hashCode()
}

/** Binary heap priority queue (min-heap by priority, FIFO among equals). */
public class PriorityQueue<T> {
    private data class Entry<T>(
        val value: T,
        val priority: Double,
        val sequence: Long,
    )

    private val heap: MutableList<Entry<T>> = mutableListOf()
    private var nextSequence: Long = 0L

    public val size: Int get() = heap.size
    public val isEmpty: Boolean get() = heap.isEmpty()

    public fun push(
        value: T,
        priority: Double,
    ) {
        heap.add(Entry(value, priority, nextSequence++))
        var index = heap.size - 1
        while (index > 0) {
            val parent = (index - 1) / 2
            if (!less(heap[index], heap[parent])) break
            swap(index, parent)
            index = parent
        }
    }

    public fun pop(): T? {
        if (heap.isEmpty()) return null
        val top = heap[0].value
        val last = heap.removeAt(heap.size - 1)
        if (heap.isNotEmpty()) {
            heap[0] = last
            var index = 0
            while (true) {
                val left = 2 * index + 1
                val right = 2 * index + 2
                var smallest = index
                if (left < heap.size && less(heap[left], heap[smallest])) smallest = left
                if (right < heap.size && less(heap[right], heap[smallest])) smallest = right
                if (smallest == index) break
                swap(index, smallest)
                index = smallest
            }
        }
        return top
    }

    public fun peek(): T? = heap.firstOrNull()?.value

    public fun clear() {
        heap.clear()
    }

    private fun less(
        a: Entry<T>,
        b: Entry<T>,
    ): Boolean =
        a.priority < b.priority ||
            (a.priority == b.priority && a.sequence < b.sequence)

    private fun swap(
        a: Int,
        b: Int,
    ) {
        val tmp = heap[a]
        heap[a] = heap[b]
        heap[b] = tmp
    }
}

/** Free-list allocator over integer slots with generation counters. */
public class SlotAllocator {
    private val generations: MutableList<Int> = mutableListOf()
    private val freeSlots: ArrayDeque<Int> = ArrayDeque()
    public var liveCount: Int = 0
        private set

    public data class SlotHandle(
        public val index: Int,
        public val generation: Int,
    )

    public fun allocate(): SlotHandle {
        val index =
            if (freeSlots.isNotEmpty()) {
                freeSlots.removeLast()
            } else {
                generations.add(0)
                generations.size - 1
            }
        liveCount++
        return SlotHandle(index, generations[index])
    }

    public fun isAlive(handle: SlotHandle): Boolean =
        handle.index in generations.indices &&
            generations[handle.index] == handle.generation &&
            handle.index !in freeSlots

    public fun release(handle: SlotHandle): Boolean {
        if (!isAlive(handle)) return false
        generations[handle.index]++
        freeSlots.add(handle.index)
        liveCount--
        return true
    }

    public val capacity: Int get() = generations.size
}

/** Fixed-capacity float history with statistics (frame times, telemetry). */
public class FloatHistory(
    public val capacity: Int,
) {
    private val buffer: RingBuffer<Float> = RingBuffer(capacity)

    public val size: Int get() = buffer.size

    public fun add(value: Float) {
        buffer.push(value)
    }

    public fun values(): List<Float> = buffer.toList()

    public fun mean(): Float {
        if (buffer.size == 0) return 0f
        return buffer.toList().sum() / buffer.size
    }

    public fun min(): Float = buffer.toList().minOrNull() ?: 0f

    public fun max(): Float = buffer.toList().maxOrNull() ?: 0f

    public fun percentile(p: Double): Float {
        val sorted = buffer.toList().sorted()
        if (sorted.isEmpty()) return 0f
        val rank = (p / 100.0 * (sorted.size - 1)).coerceIn(0.0, (sorted.size - 1).toDouble())
        val low = kotlin.math.floor(rank).toInt()
        val high = minOf(low + 1, sorted.size - 1)
        val fraction = (rank - low).toFloat()
        return sorted[low] + (sorted[high] - sorted[low]) * fraction
    }

    public fun clear() {
        buffer.clear()
    }
}
