package dev.ma3d.kmp

// Ordered/deterministic collections missing from the common stdlib. All of
// them iterate in a platform-identical order (no hash-map iteration order is
// ever exposed), which lockstep simulation and replay tooling rely on.

/**
 * Binary heap ordered by [comparator] (smallest first). Unlike
 * [StablePriorityQueue] ties are not FIFO-stable; use this when raw
 * throughput matters (pathfinding open lists, event timers).
 */
public class BinaryHeap<T>(
    private val comparator: Comparator<T>,
    initialCapacity: Int = 16,
) {
    private val items: ArrayList<T> = ArrayList(initialCapacity)

    public val size: Int get() = items.size

    public val isEmpty: Boolean get() = items.isEmpty()

    public fun push(item: T) {
        items.add(item)
        siftUp(items.size - 1)
    }

    public fun peek(): T? = items.firstOrNull()

    public fun pop(): T? {
        if (items.isEmpty()) return null
        val top = items[0]
        val last = items.removeAt(items.size - 1)
        if (items.isNotEmpty()) {
            items[0] = last
            siftDown(0)
        }
        return top
    }

    /** Replaces the top element and restores order; cheaper than pop+push. */
    public fun replaceTop(item: T): T? {
        if (items.isEmpty()) {
            push(item)
            return null
        }
        val top = items[0]
        items[0] = item
        siftDown(0)
        return top
    }

    public fun clear() {
        items.clear()
    }

    /** Drains the heap in sorted order. */
    public fun drainSorted(): List<T> {
        val out = ArrayList<T>(items.size)
        while (true) {
            out.add(pop() ?: break)
        }
        return out
    }

    private fun siftUp(start: Int) {
        var index = start
        while (index > 0) {
            val parent = (index - 1) / 2
            if (comparator.compare(items[index], items[parent]) >= 0) break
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
            if (left < items.size && comparator.compare(items[left], items[smallest]) < 0) smallest = left
            if (right < items.size && comparator.compare(items[right], items[smallest]) < 0) smallest = right
            if (smallest == index) break
            swap(index, smallest)
            index = smallest
        }
    }

    private fun swap(
        a: Int,
        b: Int,
    ) {
        val tmp = items[a]
        items[a] = items[b]
        items[b] = tmp
    }
}

/**
 * Priority queue over integer ids with decrease/increase-key, the classic
 * A-star/Dijkstra open list. Ids are dense-ish ints; priorities are Float costs.
 * Ties break by insertion sequence so expansion order is deterministic.
 */
public class IndexedPriorityQueue(
    initialCapacity: Int = 64,
) {
    private var heap: IntArray = IntArray(maxOf(1, initialCapacity))
    private var position: IntArray = IntArray(maxOf(1, initialCapacity)) { -1 }
    private var priority: FloatArray = FloatArray(maxOf(1, initialCapacity))
    private var sequence: LongArray = LongArray(maxOf(1, initialCapacity))
    private var nextSequence: Long = 0L

    public var size: Int = 0
        private set

    public val isEmpty: Boolean get() = size == 0

    public fun contains(id: Int): Boolean = id >= 0 && id < position.size && position[id] >= 0

    public fun priorityOf(id: Int): Float? = if (contains(id)) priority[id] else null

    /** Inserts [id], or updates its priority when already present (either direction). */
    public fun pushOrUpdate(
        id: Int,
        newPriority: Float,
    ) {
        require(id >= 0) { "id must be >= 0" }
        ensureIdCapacity(id)
        if (position[id] >= 0) {
            val old = priority[id]
            priority[id] = newPriority
            if (newPriority < old) siftUp(position[id]) else siftDown(position[id])
            return
        }
        ensureHeapCapacity(size + 1)
        priority[id] = newPriority
        sequence[id] = nextSequence++
        heap[size] = id
        position[id] = size
        size++
        siftUp(size - 1)
    }

    public fun peekId(): Int? = if (size == 0) null else heap[0]

    public fun popId(): Int? {
        if (size == 0) return null
        val top = heap[0]
        removeAt(0)
        return top
    }

    public fun remove(id: Int): Boolean {
        if (!contains(id)) return false
        removeAt(position[id])
        return true
    }

    public fun clear() {
        for (i in 0 until size) position[heap[i]] = -1
        size = 0
    }

    private fun removeAt(index: Int) {
        val removed = heap[index]
        size--
        if (index < size) {
            val moved = heap[size]
            heap[index] = moved
            position[moved] = index
            siftUp(index)
            siftDown(position[moved])
        }
        position[removed] = -1
    }

    private fun less(
        aId: Int,
        bId: Int,
    ): Boolean {
        val pa = priority[aId]
        val pb = priority[bId]
        if (pa != pb) return pa < pb
        return sequence[aId] < sequence[bId]
    }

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
            if (left < size && less(heap[left], heap[smallest])) smallest = left
            if (right < size && less(heap[right], heap[smallest])) smallest = right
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
        position[heap[a]] = a
        position[heap[b]] = b
    }

    private fun ensureIdCapacity(id: Int) {
        if (id < position.size) return
        var newSize = position.size
        while (newSize <= id) newSize *= 2
        val newPosition = IntArray(newSize) { -1 }
        position.copyInto(newPosition)
        position = newPosition
        priority = priority.copyOf(newSize)
        sequence = sequence.copyOf(newSize)
    }

    private fun ensureHeapCapacity(needed: Int) {
        if (needed <= heap.size) return
        var newSize = heap.size
        while (newSize < needed) newSize *= 2
        heap = heap.copyOf(newSize)
    }
}

/**
 * Bounded LRU cache with deterministic iteration (least-recently-used first).
 * [get] promotes; [peek] does not. Evictions are reported through [onEvict]
 * so asset caches can release GPU/native handles.
 */
public class LruCache<K, V>(
    public val capacity: Int,
    private val onEvict: ((K, V) -> Unit)? = null,
) {
    init {
        require(capacity > 0) { "capacity must be > 0" }
    }

    private class Node<K, V>(
        val key: K,
        var value: V,
    ) {
        var prev: Node<K, V>? = null
        var next: Node<K, V>? = null
    }

    private val map: HashMap<K, Node<K, V>> = HashMap()
    private var head: Node<K, V>? = null // most recently used
    private var tail: Node<K, V>? = null // least recently used

    public val size: Int get() = map.size

    public var hitCount: Long = 0L
        private set

    public var missCount: Long = 0L
        private set

    public var evictionCount: Long = 0L
        private set

    public fun get(key: K): V? {
        val node = map[key]
        if (node == null) {
            missCount++
            return null
        }
        hitCount++
        moveToHead(node)
        return node.value
    }

    public fun peek(key: K): V? = map[key]?.value

    public fun contains(key: K): Boolean = map.containsKey(key)

    /** Inserts or updates; returns the evicted entry when capacity forced one out. */
    public fun put(
        key: K,
        value: V,
    ): Pair<K, V>? {
        val existing = map[key]
        if (existing != null) {
            existing.value = value
            moveToHead(existing)
            return null
        }
        val node = Node(key, value)
        map[key] = node
        linkHead(node)
        if (map.size <= capacity) return null
        val victim = tail ?: return null
        unlink(victim)
        map.remove(victim.key)
        evictionCount++
        onEvict?.invoke(victim.key, victim.value)
        return victim.key to victim.value
    }

    public fun getOrPut(
        key: K,
        factory: () -> V,
    ): V {
        get(key)?.let { return it }
        val value = factory()
        put(key, value)
        return value
    }

    public fun remove(key: K): V? {
        val node = map.remove(key) ?: return null
        unlink(node)
        return node.value
    }

    /** Keys from least to most recently used. */
    public fun keysOldestFirst(): List<K> {
        val out = ArrayList<K>(map.size)
        var node = tail
        while (node != null) {
            out.add(node.key)
            node = node.prev
        }
        return out
    }

    public fun clear() {
        map.clear()
        head = null
        tail = null
    }

    private fun moveToHead(node: Node<K, V>) {
        if (node === head) return
        unlink(node)
        linkHead(node)
    }

    private fun linkHead(node: Node<K, V>) {
        node.prev = null
        node.next = head
        head?.prev = node
        head = node
        if (tail == null) tail = node
    }

    private fun unlink(node: Node<K, V>) {
        node.prev?.next = node.next
        node.next?.prev = node.prev
        if (head === node) head = node.next
        if (tail === node) tail = node.prev
        node.prev = null
        node.next = null
    }
}

/**
 * Set of disjoint, merged, sorted integer intervals [start, endExclusive).
 * Used for free-list ranges, dirty page tracking and id allocation windows.
 */
public class IntervalSet {
    private val starts: ArrayList<Int> = ArrayList()
    private val ends: ArrayList<Int> = ArrayList()

    public val intervalCount: Int get() = starts.size

    public val isEmpty: Boolean get() = starts.isEmpty()

    /** Total number of integers covered. */
    public fun coveredCount(): Long {
        var total = 0L
        for (i in starts.indices) total += (ends[i] - starts[i]).toLong()
        return total
    }

    public fun add(
        start: Int,
        endExclusive: Int,
    ) {
        require(start < endExclusive) { "empty interval [$start, $endExclusive)" }
        // Find first interval that could overlap/touch [start, end).
        var i = 0
        while (i < starts.size && ends[i] < start) i++
        var newStart = start
        var newEnd = endExclusive
        var j = i
        while (j < starts.size && starts[j] <= newEnd) {
            newStart = minOf(newStart, starts[j])
            newEnd = maxOf(newEnd, ends[j])
            j++
        }
        // Replace intervals [i, j) with the merged one.
        repeat(j - i) {
            starts.removeAt(i)
            ends.removeAt(i)
        }
        starts.add(i, newStart)
        ends.add(i, newEnd)
    }

    public fun add(value: Int) {
        add(value, value + 1)
    }

    public fun remove(
        start: Int,
        endExclusive: Int,
    ) {
        require(start < endExclusive) { "empty interval [$start, $endExclusive)" }
        var i = 0
        while (i < starts.size && ends[i] <= start) i++
        while (i < starts.size && starts[i] < endExclusive) {
            val s = starts[i]
            val e = ends[i]
            when {
                s >= start && e <= endExclusive -> {
                    starts.removeAt(i)
                    ends.removeAt(i)
                }
                s < start && e > endExclusive -> {
                    // Split into two.
                    ends[i] = start
                    starts.add(i + 1, endExclusive)
                    ends.add(i + 1, e)
                    return
                }
                s < start -> {
                    ends[i] = start
                    i++
                }
                else -> {
                    starts[i] = endExclusive
                    i++
                }
            }
        }
    }

    public fun contains(value: Int): Boolean {
        var lo = 0
        var hi = starts.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            when {
                value < starts[mid] -> hi = mid - 1
                value >= ends[mid] -> lo = mid + 1
                else -> return true
            }
        }
        return false
    }

    public fun containsRange(
        start: Int,
        endExclusive: Int,
    ): Boolean {
        for (i in starts.indices) {
            if (starts[i] <= start && endExclusive <= ends[i]) return true
            if (starts[i] > start) return false
        }
        return false
    }

    /** First gap of at least [length] inside [rangeStart, rangeEnd), or null. */
    public fun firstGap(
        length: Int,
        rangeStart: Int,
        rangeEnd: Int,
    ): Int? {
        require(length > 0 && rangeStart < rangeEnd) { "invalid gap query" }
        var cursor = rangeStart
        for (i in starts.indices) {
            if (ends[i] <= cursor) continue
            if (starts[i] >= rangeEnd) break
            if (starts[i] - cursor >= length) return cursor
            cursor = maxOf(cursor, ends[i])
            if (cursor >= rangeEnd) return null
        }
        return if (rangeEnd - cursor >= length) cursor else null
    }

    /** Snapshot of intervals as (start, endExclusive) pairs, sorted. */
    public fun intervals(): List<Pair<Int, Int>> = starts.indices.map { starts[it] to ends[it] }

    public fun clear() {
        starts.clear()
        ends.clear()
    }
}

/**
 * Union-find over ids 0 until [size] with path compression and union by rank.
 * Grows on demand via [ensureSize]; component iteration is deterministic.
 */
public class UnionFind(
    initialSize: Int = 0,
) {
    private var parent: IntArray = IntArray(maxOf(0, initialSize)) { it }
    private var rank: IntArray = IntArray(maxOf(0, initialSize))

    public val size: Int get() = parent.size

    public var componentCount: Int = maxOf(0, initialSize)
        private set

    public fun ensureSize(needed: Int) {
        if (needed <= parent.size) return
        val oldSize = parent.size
        parent = parent.copyOf(needed)
        rank = rank.copyOf(needed)
        for (i in oldSize until needed) parent[i] = i
        componentCount += needed - oldSize
    }

    public fun find(id: Int): Int {
        require(id in parent.indices) { "id $id out of range 0 until ${parent.size}" }
        var root = id
        while (parent[root] != root) root = parent[root]
        var current = id
        while (parent[current] != root) {
            val next = parent[current]
            parent[current] = root
            current = next
        }
        return root
    }

    /** Merges the sets of [a] and [b]; returns true when they were separate. */
    public fun union(
        a: Int,
        b: Int,
    ): Boolean {
        val rootA = find(a)
        val rootB = find(b)
        if (rootA == rootB) return false
        val (child, newRoot) =
            when {
                rank[rootA] < rank[rootB] -> rootA to rootB
                rank[rootA] > rank[rootB] -> rootB to rootA
                else -> {
                    rank[rootA]++
                    rootB to rootA
                }
            }
        parent[child] = newRoot
        componentCount--
        return true
    }

    public fun connected(
        a: Int,
        b: Int,
    ): Boolean = find(a) == find(b)

    /** Members grouped by root; groups ordered by their smallest member. */
    public fun groups(): List<List<Int>> {
        val byRoot = HashMap<Int, ArrayList<Int>>()
        for (id in parent.indices) {
            byRoot.getOrPut(find(id)) { ArrayList() }.add(id)
        }
        return byRoot.values.sortedBy { it.first() }
    }
}
