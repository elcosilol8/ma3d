package dev.ma3d.kmp

// Deterministic collections for common code.
//
// Iteration order never depends on hash seeds or platform map internals:
// everything here iterates in insertion, index or priority order. That makes
// these safe inside simulation state that gets hashed or replayed.

/** Fixed-capacity ring buffer; when full, [push] overwrites the oldest item. */
public class RingBuffer<T>(
    public val capacity: Int,
) : Iterable<T> {
    init {
        require(capacity > 0) { "capacity must be > 0" }
    }

    private val storage: Array<Any?> = arrayOfNulls(capacity)
    private var head: Int = 0

    public var size: Int = 0
        private set

    public val isEmpty: Boolean get() = size == 0
    public val isFull: Boolean get() = size == capacity

    /** Appends [item]; returns the evicted oldest item when the buffer was full. */
    public fun push(item: T): T? {
        val evicted: T?
        if (size == capacity) {
            @Suppress("UNCHECKED_CAST")
            evicted = storage[head] as T?
            storage[head] = item
            head = (head + 1) % capacity
        } else {
            evicted = null
            storage[(head + size) % capacity] = item
            size++
        }
        return evicted
    }

    /** Removes and returns the oldest item, or null when empty. */
    public fun poll(): T? {
        if (size == 0) return null
        @Suppress("UNCHECKED_CAST")
        val item = storage[head] as T?
        storage[head] = null
        head = (head + 1) % capacity
        size--
        return item
    }

    /** Oldest item without removing it. */
    public fun peekOldest(): T? {
        if (size == 0) return null
        @Suppress("UNCHECKED_CAST")
        return storage[head] as T?
    }

    /** Newest item without removing it. */
    public fun peekNewest(): T? {
        if (size == 0) return null
        @Suppress("UNCHECKED_CAST")
        return storage[(head + size - 1) % capacity] as T?
    }

    /** Index 0 is the oldest item. */
    public operator fun get(index: Int): T {
        require(index in 0 until size) { "index $index out of bounds for size $size" }
        @Suppress("UNCHECKED_CAST")
        return storage[(head + index) % capacity] as T
    }

    public fun clear() {
        storage.fill(null)
        head = 0
        size = 0
    }

    public fun toList(): List<T> = List(size) { get(it) }

    override fun iterator(): Iterator<T> =
        object : Iterator<T> {
            private var index: Int = 0

            override fun hasNext(): Boolean = index < size

            override fun next(): T {
                if (!hasNext()) throw NoSuchElementException()
                return get(index++)
            }
        }
}

/**
 * Binary-heap priority queue with stable tie-breaking: equal priorities pop
 * in insertion order, so scheduling decisions are reproducible.
 */
public class StablePriorityQueue<T>(
    private val priorityOf: (T) -> Long,
) {
    private class Entry<T>(
        val item: T,
        val priority: Long,
        val sequence: Long,
    )

    private val heap: MutableList<Entry<T>> = mutableListOf()
    private var nextSequence: Long = 0L

    public val size: Int get() = heap.size
    public val isEmpty: Boolean get() = heap.isEmpty()

    public fun push(item: T) {
        heap.add(Entry(item, priorityOf(item), nextSequence++))
        siftUp(heap.size - 1)
    }

    public fun peek(): T? = heap.firstOrNull()?.item

    public fun pop(): T? {
        if (heap.isEmpty()) return null
        val top = heap[0]
        val last = heap.removeAt(heap.size - 1)
        if (heap.isNotEmpty()) {
            heap[0] = last
            siftDown(0)
        }
        return top.item
    }

    /** Removes every element matching [predicate]; returns how many were removed. */
    public fun removeAll(predicate: (T) -> Boolean): Int {
        val before = heap.size
        heap.retainAll { !predicate(it.item) }
        if (heap.size != before) {
            for (i in heap.size / 2 - 1 downTo 0) siftDown(i)
        }
        return before - heap.size
    }

    /** Pops everything in priority order. */
    public fun drain(): List<T> {
        val out = ArrayList<T>(heap.size)
        while (true) {
            out.add(pop() ?: break)
        }
        return out
    }

    public fun clear() {
        heap.clear()
    }

    private fun less(
        a: Entry<T>,
        b: Entry<T>,
    ): Boolean = a.priority < b.priority || (a.priority == b.priority && a.sequence < b.sequence)

    private fun siftUp(start: Int) {
        var index = start
        while (index > 0) {
            val parent = (index - 1) / 2
            if (!less(heap[index], heap[parent])) break
            swap(index, parent)
            index = parent
        }
    }

    private fun siftDown(start: Int) {
        var index = start
        while (true) {
            val left = index * 2 + 1
            val right = left + 1
            var smallest = index
            if (left < heap.size && less(heap[left], heap[smallest])) smallest = left
            if (right < heap.size && less(heap[right], heap[smallest])) smallest = right
            if (smallest == index) break
            swap(index, smallest)
            index = smallest
        }
    }

    private fun swap(
        a: Int,
        b: Int,
    ) {
        val tmp = heap[a]
        heap[a] = heap[b]
        heap[b] = tmp
    }
}

/**
 * Sparse set over non-negative int ids: O(1) add/remove/contains and dense
 * iteration in insertion order (removal swaps the last element in).
 */
public class IntSparseSet(
    initialCapacity: Int = 64,
) : Iterable<Int> {
    init {
        require(initialCapacity > 0) { "initialCapacity must be > 0" }
    }

    private var sparse: IntArray = IntArray(initialCapacity) { -1 }
    private var dense: IntArray = IntArray(initialCapacity)

    public var size: Int = 0
        private set

    public val isEmpty: Boolean get() = size == 0

    public operator fun contains(id: Int): Boolean = id in sparse.indices && sparse[id] in 0 until size && dense[sparse[id]] == id

    /** Returns true when [id] was newly added. */
    public fun add(id: Int): Boolean {
        require(id >= 0) { "id must be >= 0" }
        if (id in this) return false
        ensureSparse(id)
        if (size == dense.size) dense = dense.copyOf(dense.size * 2)
        sparse[id] = size
        dense[size] = id
        size++
        return true
    }

    /** Returns true when [id] was present. The last element fills the hole. */
    public fun remove(id: Int): Boolean {
        if (id !in this) return false
        val index = sparse[id]
        val last = dense[size - 1]
        dense[index] = last
        sparse[last] = index
        sparse[id] = -1
        size--
        return true
    }

    /** Dense index of [id], or -1 when absent. */
    public fun indexOf(id: Int): Int = if (id in this) sparse[id] else -1

    public fun clear() {
        for (i in 0 until size) sparse[dense[i]] = -1
        size = 0
    }

    /** Dense-order snapshot; mutating the set does not affect the copy. */
    public fun toIntArray(): IntArray = dense.copyOf(size)

    public fun sorted(): IntArray = toIntArray().also { it.sort() }

    override fun iterator(): Iterator<Int> =
        object : Iterator<Int> {
            private var index: Int = 0

            override fun hasNext(): Boolean = index < size

            override fun next(): Int {
                if (!hasNext()) throw NoSuchElementException()
                return dense[index++]
            }
        }

    private fun ensureSparse(id: Int) {
        if (id < sparse.size) return
        var newSize = sparse.size
        while (newSize <= id) newSize *= 2
        val grown = IntArray(newSize) { -1 }
        sparse.copyInto(grown)
        sparse = grown
    }
}

/** Sparse map from int ids to values, backed by [IntSparseSet] ordering. */
public class IntSparseMap<T>(
    initialCapacity: Int = 64,
) {
    private val set: IntSparseSet = IntSparseSet(initialCapacity)
    private var values: Array<Any?> = arrayOfNulls(initialCapacity)

    public val size: Int get() = set.size

    public operator fun contains(id: Int): Boolean = id in set

    public operator fun get(id: Int): T? {
        if (id !in set) return null
        @Suppress("UNCHECKED_CAST")
        return values[denseIndexOf(id)] as T?
    }

    /** Inserts or replaces; returns the previous value if any. */
    public operator fun set(
        id: Int,
        value: T,
    ): T? {
        val previous = get(id)
        if (set.add(id)) {
            ensureValues(set.size)
        }
        values[denseIndexOf(id)] = value
        return previous
    }

    public fun remove(id: Int): T? {
        if (id !in set) return null
        val index = denseIndexOf(id)

        @Suppress("UNCHECKED_CAST")
        val previous = values[index] as T?
        val lastIndex = set.size - 1
        values[index] = values[lastIndex]
        values[lastIndex] = null
        set.remove(id)
        return previous
    }

    public fun clear() {
        values.fill(null)
        set.clear()
    }

    public fun keys(): IntArray = set.toIntArray()

    /** Visits entries in dense (insertion, modulo removals) order. */
    public fun forEach(visitor: (Int, T) -> Unit) {
        val ids = set.toIntArray()
        for (i in ids.indices) {
            @Suppress("UNCHECKED_CAST")
            visitor(ids[i], values[i] as T)
        }
    }

    private fun denseIndexOf(id: Int): Int = set.indexOf(id)

    private fun ensureValues(needed: Int) {
        if (needed <= values.size) return
        var newSize = values.size
        while (newSize < needed) newSize *= 2
        values = values.copyOf(newSize)
    }
}

/** Growable bitset over 64-bit words; set operations are word-parallel. */
public class BitWords(
    bitCapacity: Int = 128,
) {
    init {
        require(bitCapacity > 0) { "bitCapacity must be > 0" }
    }

    private var words: LongArray = LongArray((bitCapacity + 63) / 64)

    public val wordCount: Int get() = words.size

    public operator fun get(index: Int): Boolean {
        require(index >= 0) { "index must be >= 0" }
        val word = index / 64
        if (word >= words.size) return false
        return words[word] and (1L shl (index % 64)) != 0L
    }

    public operator fun set(
        index: Int,
        value: Boolean,
    ) {
        require(index >= 0) { "index must be >= 0" }
        ensure(index)
        val word = index / 64
        val mask = 1L shl (index % 64)
        words[word] = if (value) words[word] or mask else words[word] and mask.inv()
    }

    public fun set(index: Int): Unit = set(index, true)

    public fun clear(index: Int): Unit = set(index, false)

    public fun flip(index: Int) {
        set(index, !get(index))
    }

    public fun clearAll() {
        words.fill(0L)
    }

    public fun cardinality(): Int = words.sumOf { it.countOneBits() }

    public fun isEmpty(): Boolean = words.all { it == 0L }

    /** Lowest set bit index, or -1 when empty. */
    public fun firstSetBit(): Int {
        for (i in words.indices) {
            if (words[i] != 0L) return i * 64 + words[i].countTrailingZeroBits()
        }
        return -1
    }

    /** Lowest set bit at or after [from], or -1. */
    public fun nextSetBit(from: Int): Int {
        require(from >= 0) { "from must be >= 0" }
        var word = from / 64
        if (word >= words.size) return -1
        var masked = words[word] and (-1L shl (from % 64))
        while (true) {
            if (masked != 0L) return word * 64 + masked.countTrailingZeroBits()
            word++
            if (word >= words.size) return -1
            masked = words[word]
        }
    }

    public fun forEachSetBit(visitor: (Int) -> Unit) {
        var bit = firstSetBit()
        while (bit >= 0) {
            visitor(bit)
            bit = nextSetBit(bit + 1)
        }
    }

    public fun toIntArray(): IntArray {
        val out = IntArray(cardinality())
        var i = 0
        forEachSetBit { out[i++] = it }
        return out
    }

    public fun and(other: BitWords): BitWords = combine(other) { a, b -> a and b }

    public fun or(other: BitWords): BitWords = combine(other) { a, b -> a or b }

    public fun xor(other: BitWords): BitWords = combine(other) { a, b -> a xor b }

    /** Bits set in this but not in [other]. */
    public fun andNot(other: BitWords): BitWords = combine(other) { a, b -> a and b.inv() }

    public fun intersects(other: BitWords): Boolean {
        val limit = minOf(words.size, other.words.size)
        for (i in 0 until limit) {
            if (words[i] and other.words[i] != 0L) return true
        }
        return false
    }

    public fun containsAll(other: BitWords): Boolean {
        for (i in other.words.indices) {
            val mine = if (i < words.size) words[i] else 0L
            if (mine and other.words[i] != other.words[i]) return false
        }
        return true
    }

    public fun copy(): BitWords {
        val out = BitWords(words.size * 64)
        words.copyInto(out.words)
        return out
    }

    override fun equals(other: Any?): Boolean {
        if (other !is BitWords) return false
        val limit = maxOf(words.size, other.words.size)
        for (i in 0 until limit) {
            val a = if (i < words.size) words[i] else 0L
            val b = if (i < other.words.size) other.words[i] else 0L
            if (a != b) return false
        }
        return true
    }

    override fun hashCode(): Int {
        var result = 1
        for (word in words) {
            if (word != 0L) result = 31 * result + word.hashCode()
        }
        return result
    }

    private fun combine(
        other: BitWords,
        op: (Long, Long) -> Long,
    ): BitWords {
        val out = BitWords(maxOf(words.size, other.words.size) * 64)
        for (i in out.words.indices) {
            val a = if (i < words.size) words[i] else 0L
            val b = if (i < other.words.size) other.words[i] else 0L
            out.words[i] = op(a, b)
        }
        return out
    }

    private fun ensure(index: Int) {
        val needed = index / 64 + 1
        if (needed <= words.size) return
        var newSize = words.size
        while (newSize < needed) newSize *= 2
        words = words.copyOf(newSize)
    }
}

/**
 * Open-addressing int->value map with linear probing.
 *
 * Iteration follows slot order, which is a pure function of the inserted keys
 * (the hash is a fixed integer mix), so it is reproducible across platforms —
 * unlike the platform hash maps. No deletions tombstone leak: removal uses
 * backward-shift deletion.
 */
public class IntHashMap<T>(
    initialCapacity: Int = 64,
) {
    init {
        require(initialCapacity > 0) { "initialCapacity must be > 0" }
    }

    private var capacity: Int = 1
    private var keys: IntArray
    private var values: Array<Any?>
    private var occupied: BooleanArray

    public var size: Int = 0
        private set

    init {
        while (capacity < initialCapacity) capacity *= 2
        keys = IntArray(capacity)
        values = arrayOfNulls(capacity)
        occupied = BooleanArray(capacity)
    }

    public operator fun contains(key: Int): Boolean = findSlot(key) >= 0

    public operator fun get(key: Int): T? {
        val slot = findSlot(key)
        if (slot < 0) return null
        @Suppress("UNCHECKED_CAST")
        return values[slot] as T?
    }

    public fun getOrPut(
        key: Int,
        defaultValue: () -> T,
    ): T {
        val existing = get(key)
        if (existing != null) return existing
        val created = defaultValue()
        set(key, created)
        return created
    }

    /** Inserts or replaces; returns the previous value if any. */
    public operator fun set(
        key: Int,
        value: T,
    ): T? {
        if ((size + 1) * 4 > capacity * 3) grow()
        var slot = hash(key) and (capacity - 1)
        while (occupied[slot]) {
            if (keys[slot] == key) {
                @Suppress("UNCHECKED_CAST")
                val previous = values[slot] as T?
                values[slot] = value
                return previous
            }
            slot = (slot + 1) and (capacity - 1)
        }
        occupied[slot] = true
        keys[slot] = key
        values[slot] = value
        size++
        return null
    }

    public fun remove(key: Int): T? {
        var slot = findSlot(key)
        if (slot < 0) return null
        @Suppress("UNCHECKED_CAST")
        val previous = values[slot] as T?
        // Backward-shift deletion keeps probe chains intact without tombstones.
        var next = (slot + 1) and (capacity - 1)
        while (occupied[next]) {
            val home = hash(keys[next]) and (capacity - 1)
            val movable = if (slot < next) home !in (slot + 1)..next else home !in (slot + 1) until capacity && home !in 0..next
            if (movable) {
                keys[slot] = keys[next]
                values[slot] = values[next]
                occupied[slot] = true
                slot = next
            }
            next = (next + 1) and (capacity - 1)
        }
        occupied[slot] = false
        values[slot] = null
        size--
        return previous
    }

    public fun clear() {
        occupied.fill(false)
        values.fill(null)
        size = 0
    }

    /** Keys in deterministic slot order. */
    public fun keysInSlotOrder(): IntArray {
        val out = IntArray(size)
        var i = 0
        for (slot in 0 until capacity) {
            if (occupied[slot]) out[i++] = keys[slot]
        }
        return out
    }

    public fun forEach(visitor: (Int, T) -> Unit) {
        for (slot in 0 until capacity) {
            if (occupied[slot]) {
                @Suppress("UNCHECKED_CAST")
                visitor(keys[slot], values[slot] as T)
            }
        }
    }

    private fun findSlot(key: Int): Int {
        var slot = hash(key) and (capacity - 1)
        while (occupied[slot]) {
            if (keys[slot] == key) return slot
            slot = (slot + 1) and (capacity - 1)
        }
        return -1
    }

    private fun grow() {
        val oldKeys = keys
        val oldValues = values
        val oldOccupied = occupied
        capacity *= 2
        keys = IntArray(capacity)
        values = arrayOfNulls(capacity)
        occupied = BooleanArray(capacity)
        size = 0
        for (slot in oldKeys.indices) {
            if (oldOccupied[slot]) {
                @Suppress("UNCHECKED_CAST")
                set(oldKeys[slot], oldValues[slot] as T)
            }
        }
    }

    private fun hash(key: Int): Int {
        var z = key * -1640531527 // Knuth multiplicative hash, fixed constant
        z = z xor (z ushr 13)
        z *= -2048144789
        return z xor (z ushr 16)
    }
}
