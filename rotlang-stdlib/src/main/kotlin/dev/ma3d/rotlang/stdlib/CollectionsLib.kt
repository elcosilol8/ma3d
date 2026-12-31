package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues

/**
 * Collection algorithms and data structures: sorting/searching variants,
 * heap, deque, trie, union-find, LRU cache, graph algorithms and a small
 * state machine / event bus for game scripts.
 */
public object RotCollections {
    /** Binary search in a sorted list; index or -(insertionPoint + 1). */
    public fun <T : Comparable<T>> binarySearch(
        sorted: List<T>,
        target: T,
    ): Int {
        var low = 0
        var high = sorted.size - 1
        while (low <= high) {
            val middle = (low + high) / 2
            val comparison = sorted[middle].compareTo(target)
            when {
                comparison < 0 -> low = middle + 1
                comparison > 0 -> high = middle - 1
                else -> return middle
            }
        }
        return -(low + 1)
    }

    public fun <T> chunked(
        values: List<T>,
        size: Int,
    ): List<List<T>> {
        require(size > 0) { "chunk size must be positive" }
        return values.chunked(size)
    }

    public fun <T> windowed(
        values: List<T>,
        size: Int,
        step: Int = 1,
    ): List<List<T>> {
        require(size > 0 && step > 0) { "window size/step must be positive" }
        if (values.size < size) return emptyList()
        val result = mutableListOf<List<T>>()
        var start = 0
        while (start + size <= values.size) {
            result += values.subList(start, start + size)
            start += step
        }
        return result
    }

    public fun <T, K> groupBy(
        values: List<T>,
        key: (T) -> K,
    ): Map<K, List<T>> = values.groupBy(key)

    public fun <T> frequencies(values: List<T>): Map<T, Int> = values.groupingBy { it }.eachCount()

    public fun <T> permutations(values: List<T>): List<List<T>> {
        if (values.size <= 1) return listOf(values)
        val result = mutableListOf<List<T>>()
        for (index in values.indices) {
            val rest = values.filterIndexed { i, _ -> i != index }
            for (permutation in permutations(rest)) {
                result += listOf(values[index]) + permutation
            }
        }
        return result
    }

    public fun <T> combinations(
        values: List<T>,
        size: Int,
    ): List<List<T>> {
        if (size == 0) return listOf(emptyList())
        if (values.isEmpty() || size > values.size) return emptyList()
        val head = values.first()
        val tail = values.drop(1)
        return combinations(tail, size - 1).map { listOf(head) + it } +
            combinations(tail, size)
    }

    public fun <T> powerSet(values: List<T>): List<List<T>> {
        if (values.isEmpty()) return listOf(emptyList())
        val rest = powerSet(values.drop(1))
        return rest + rest.map { listOf(values.first()) + it }
    }

    /** Cartesian product of two lists. */
    public fun <A, B> cartesian(
        left: List<A>,
        right: List<B>,
    ): List<Pair<A, B>> = left.flatMap { a -> right.map { b -> a to b } }

    /** Merge sort, stable, with an explicit comparator. */
    public fun <T> mergeSort(
        values: List<T>,
        comparator: Comparator<T>,
    ): List<T> {
        if (values.size <= 1) return values
        val middle = values.size / 2
        val left = mergeSort(values.subList(0, middle), comparator)
        val right = mergeSort(values.subList(middle, values.size), comparator)
        val result = mutableListOf<T>()
        var i = 0
        var j = 0
        while (i < left.size && j < right.size) {
            if (comparator.compare(left[i], right[j]) <= 0) {
                result += left[i++]
            } else {
                result += right[j++]
            }
        }
        result += left.drop(i)
        result += right.drop(j)
        return result
    }

    /** In-place style quicksort returning a new list. */
    public fun <T : Comparable<T>> quickSort(values: List<T>): List<T> {
        if (values.size <= 1) return values
        val pivot = values[values.size / 2]
        val smaller = values.filter { it < pivot }
        val equal = values.filter { it == pivot }
        val bigger = values.filter { it > pivot }
        return quickSort(smaller) + equal + quickSort(bigger)
    }

    /** K smallest elements, in ascending order. */
    public fun <T : Comparable<T>> smallest(
        values: List<T>,
        count: Int,
    ): List<T> {
        if (count <= 0) return emptyList()
        val heap = RotHeap<T>(reverseOrder())
        for (value in values) {
            heap.push(value)
            if (heap.size > count) heap.pop()
        }
        return heap.toList().sorted()
    }

    /** K largest elements, in descending order. */
    public fun <T : Comparable<T>> largest(
        values: List<T>,
        count: Int,
    ): List<T> {
        if (count <= 0) return emptyList()
        val heap = RotHeap<T>(naturalOrder())
        for (value in values) {
            heap.push(value)
            if (heap.size > count) heap.pop()
        }
        return heap.toList().sortedDescending()
    }

    public fun <T> rotate(
        values: List<T>,
        distance: Int,
    ): List<T> {
        if (values.isEmpty()) return values
        val shift = ((distance % values.size) + values.size) % values.size
        return values.drop(shift) + values.take(shift)
    }

    public fun <T> transpose(matrix: List<List<T>>): List<List<T>> {
        if (matrix.isEmpty()) return emptyList()
        val columns = matrix.maxOf { it.size }
        return (0 until columns).map { column ->
            matrix.mapNotNull { row -> row.getOrNull(column) }
        }
    }
}

/** Binary heap; [comparator] decides priority (smallest first by default). */
public class RotHeap<T>(
    private val comparator: Comparator<T>,
) {
    private val elements: MutableList<T> = mutableListOf()

    public val size: Int
        get() = elements.size
    public val isEmpty: Boolean
        get() = elements.isEmpty()

    public fun push(value: T) {
        elements += value
        var index = elements.size - 1
        while (index > 0) {
            val parent = (index - 1) / 2
            if (comparator.compare(elements[index], elements[parent]) < 0) {
                val swap = elements[index]
                elements[index] = elements[parent]
                elements[parent] = swap
                index = parent
            } else {
                break
            }
        }
    }

    public fun peek(): T? = elements.firstOrNull()

    public fun pop(): T? {
        if (elements.isEmpty()) return null
        val top = elements[0]
        val last = elements.removeAt(elements.size - 1)
        if (elements.isNotEmpty()) {
            elements[0] = last
            var index = 0
            while (true) {
                val left = index * 2 + 1
                val right = left + 1
                var smallest = index
                if (left < elements.size &&
                    comparator.compare(elements[left], elements[smallest]) < 0
                ) {
                    smallest = left
                }
                if (right < elements.size &&
                    comparator.compare(elements[right], elements[smallest]) < 0
                ) {
                    smallest = right
                }
                if (smallest == index) break
                val swap = elements[index]
                elements[index] = elements[smallest]
                elements[smallest] = swap
                index = smallest
            }
        }
        return top
    }

    public fun drainSorted(): List<T> {
        val result = mutableListOf<T>()
        while (true) {
            result += pop() ?: break
        }
        return result
    }

    public fun toList(): List<T> = elements.toList()
}

/** Priority queue with FIFO tie-breaking. */
public class RotPriorityQueue<T> {
    private data class Entry<T>(
        val priority: Double,
        val order: Long,
        val value: T,
    )

    private val heap =
        RotHeap<Entry<T>>(
            compareBy<Entry<T>> { it.priority }.thenBy { it.order },
        )
    private var counter: Long = 0

    public val size: Int
        get() = heap.size

    public fun push(
        value: T,
        priority: Double,
    ) {
        heap.push(Entry(priority, counter++, value))
    }

    public fun pop(): T? = heap.pop()?.value

    public fun peek(): T? = heap.peek()?.value
}

/** Double-ended queue over a ring buffer. */
public class RotDeque<T>(
    initialCapacity: Int = 16,
) {
    private var buffer: Array<Any?> = arrayOfNulls(maxOf(initialCapacity, 4))
    private var head: Int = 0
    public var size: Int = 0
        private set

    public val isEmpty: Boolean
        get() = size == 0

    private fun ensureCapacity() {
        if (size < buffer.size) return
        val grown = arrayOfNulls<Any>(buffer.size * 2)
        for (i in 0 until size) grown[i] = buffer[(head + i) % buffer.size]
        buffer = grown
        head = 0
    }

    public fun pushBack(value: T) {
        ensureCapacity()
        buffer[(head + size) % buffer.size] = value
        size++
    }

    public fun pushFront(value: T) {
        ensureCapacity()
        head = (head - 1 + buffer.size) % buffer.size
        buffer[head] = value
        size++
    }

    @Suppress("UNCHECKED_CAST")
    public fun popFront(): T? {
        if (size == 0) return null
        val value = buffer[head] as T
        buffer[head] = null
        head = (head + 1) % buffer.size
        size--
        return value
    }

    @Suppress("UNCHECKED_CAST")
    public fun popBack(): T? {
        if (size == 0) return null
        val index = (head + size - 1) % buffer.size
        val value = buffer[index] as T
        buffer[index] = null
        size--
        return value
    }

    @Suppress("UNCHECKED_CAST")
    public fun peekFront(): T? = if (size == 0) null else buffer[head] as T

    @Suppress("UNCHECKED_CAST")
    public fun peekBack(): T? = if (size == 0) null else buffer[(head + size - 1) % buffer.size] as T

    @Suppress("UNCHECKED_CAST")
    public fun toList(): List<T> = (0 until size).map { buffer[(head + it) % buffer.size] as T }
}

/** Prefix trie for autocomplete and dictionary lookups. */
public class RotTrie {
    private class Node {
        val children: MutableMap<Char, Node> = mutableMapOf()
        var isWord: Boolean = false
    }

    private val root = Node()
    public var size: Int = 0
        private set

    public fun insert(word: String) {
        var node = root
        for (ch in word) {
            node = node.children.getOrPut(ch) { Node() }
        }
        if (!node.isWord) {
            node.isWord = true
            size++
        }
    }

    public fun contains(word: String): Boolean {
        var node = root
        for (ch in word) {
            node = node.children[ch] ?: return false
        }
        return node.isWord
    }

    public fun hasPrefix(prefix: String): Boolean {
        var node = root
        for (ch in prefix) {
            node = node.children[ch] ?: return false
        }
        return true
    }

    /** All words with [prefix], sorted, capped at [limit]. */
    public fun completions(
        prefix: String,
        limit: Int = 20,
    ): List<String> {
        var node = root
        for (ch in prefix) {
            node = node.children[ch] ?: return emptyList()
        }
        val result = mutableListOf<String>()

        fun walk(
            current: Node,
            built: String,
        ) {
            if (result.size >= limit) return
            if (current.isWord) result += built
            for ((ch, child) in current.children.toSortedMap()) {
                walk(child, built + ch)
                if (result.size >= limit) return
            }
        }
        walk(node, prefix)
        return result
    }

    public fun remove(word: String): Boolean {
        fun removeFrom(
            node: Node,
            index: Int,
        ): Boolean {
            if (index == word.length) {
                if (!node.isWord) return false
                node.isWord = false
                size--
                return node.children.isEmpty()
            }
            val child = node.children[word[index]] ?: return false
            if (removeFrom(child, index + 1)) {
                node.children.remove(word[index])
                return !node.isWord && node.children.isEmpty()
            }
            return false
        }
        val before = size
        removeFrom(root, 0)
        return size < before
    }
}

/** Disjoint-set union with path compression and union by rank. */
public class RotUnionFind(
    size: Int,
) {
    private val parent: IntArray = IntArray(size) { it }
    private val rank: IntArray = IntArray(size)
    public var components: Int = size
        private set

    public fun find(value: Int): Int {
        require(value in parent.indices) { "union-find index out of range" }
        var root = value
        while (parent[root] != root) root = parent[root]
        var current = value
        while (parent[current] != root) {
            val next = parent[current]
            parent[current] = root
            current = next
        }
        return root
    }

    /** Merges the sets of [a] and [b]; true when they were separate. */
    public fun union(
        a: Int,
        b: Int,
    ): Boolean {
        val rootA = find(a)
        val rootB = find(b)
        if (rootA == rootB) return false
        when {
            rank[rootA] < rank[rootB] -> parent[rootA] = rootB
            rank[rootA] > rank[rootB] -> parent[rootB] = rootA
            else -> {
                parent[rootB] = rootA
                rank[rootA]++
            }
        }
        components--
        return true
    }

    public fun connected(
        a: Int,
        b: Int,
    ): Boolean = find(a) == find(b)

    public fun groups(): Map<Int, List<Int>> = parent.indices.groupBy { find(it) }
}

/** Least-recently-used cache with a fixed capacity. */
public class RotLruCache<K, V>(
    public val capacity: Int,
) {
    init {
        require(capacity > 0) { "LRU capacity must be positive" }
    }

    private val entries =
        object : LinkedHashMap<K, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean = size > capacity
        }

    public val size: Int
        get() = entries.size

    public fun get(key: K): V? = entries[key]

    public fun put(
        key: K,
        value: V,
    ) {
        entries[key] = value
    }

    public fun getOrPut(
        key: K,
        create: () -> V,
    ): V {
        entries[key]?.let { return it }
        val value = create()
        entries[key] = value
        return value
    }

    public fun contains(key: K): Boolean = key in entries

    public fun remove(key: K): V? = entries.remove(key)

    public fun clear() {
        entries.clear()
    }

    /** Keys from least to most recently used. */
    public fun keysOldestFirst(): List<K> = entries.keys.toList()
}

/** Directed/undirected weighted graph with BFS, DFS, Dijkstra and topo sort. */
public class RotGraph<T>(
    public val directed: Boolean = false,
) {
    private val adjacency: MutableMap<T, MutableList<Pair<T, Double>>> = mutableMapOf()

    public fun addNode(node: T) {
        adjacency.getOrPut(node) { mutableListOf() }
    }

    public fun addEdge(
        from: T,
        to: T,
        weight: Double = 1.0,
    ) {
        addNode(from)
        addNode(to)
        adjacency.getValue(from) += to to weight
        if (!directed) adjacency.getValue(to) += from to weight
    }

    public fun nodes(): Set<T> = adjacency.keys

    public fun neighbours(node: T): List<Pair<T, Double>> = adjacency[node] ?: emptyList()

    public fun bfs(start: T): List<T> {
        val visited = mutableSetOf(start)
        val queue = RotDeque<T>()
        queue.pushBack(start)
        val order = mutableListOf<T>()
        while (!queue.isEmpty) {
            val node = queue.popFront()!!
            order += node
            for ((next, _) in neighbours(node)) {
                if (visited.add(next)) queue.pushBack(next)
            }
        }
        return order
    }

    public fun dfs(start: T): List<T> {
        val visited = mutableSetOf<T>()
        val order = mutableListOf<T>()

        fun visit(node: T) {
            if (!visited.add(node)) return
            order += node
            for ((next, _) in neighbours(node)) visit(next)
        }
        visit(start)
        return order
    }

    /** Shortest path by weight; empty when unreachable. */
    public fun dijkstra(
        start: T,
        goal: T,
    ): List<T> {
        val distances = mutableMapOf(start to 0.0)
        val previous = mutableMapOf<T, T>()
        val queue = RotPriorityQueue<T>()
        queue.push(start, 0.0)
        val settled = mutableSetOf<T>()
        while (queue.size > 0) {
            val node = queue.pop()!!
            if (!settled.add(node)) continue
            if (node == goal) break
            val base = distances.getValue(node)
            for ((next, weight) in neighbours(node)) {
                val candidate = base + weight
                if (candidate < (distances[next] ?: Double.POSITIVE_INFINITY)) {
                    distances[next] = candidate
                    previous[next] = node
                    queue.push(next, candidate)
                }
            }
        }
        if (goal !in distances) return emptyList()
        val path = mutableListOf<T>()
        var current: T? = goal
        while (current != null) {
            path += current
            if (current == start) break
            current = previous[current]
        }
        return path.reversed()
    }

    public fun shortestDistance(
        start: T,
        goal: T,
    ): Double? {
        val path = dijkstra(start, goal)
        if (path.isEmpty()) return null
        var total = 0.0
        for (index in 0 until path.size - 1) {
            total += neighbours(path[index])
                .firstOrNull { it.first == path[index + 1] }
                ?.second ?: 0.0
        }
        return total
    }

    /** Topological order for directed graphs; null when a cycle exists. */
    public fun topologicalSort(): List<T>? {
        val indegree = adjacency.keys.associateWith { 0 }.toMutableMap()
        for ((_, edges) in adjacency) {
            for ((to, _) in edges) indegree[to] = (indegree[to] ?: 0) + 1
        }
        val queue = RotDeque<T>()
        indegree
            .filter { it.value == 0 }
            .keys
            .sortedBy { it.toString() }
            .forEach { queue.pushBack(it) }
        val result = mutableListOf<T>()
        while (!queue.isEmpty) {
            val node = queue.popFront()!!
            result += node
            for ((next, _) in neighbours(node)) {
                val remaining = (indegree[next] ?: 0) - 1
                indegree[next] = remaining
                if (remaining == 0) queue.pushBack(next)
            }
        }
        return if (result.size == adjacency.size) result else null
    }

    public fun hasCycle(): Boolean = if (directed) topologicalSort() == null else undirectedHasCycle()

    private fun undirectedHasCycle(): Boolean {
        val visited = mutableSetOf<T>()

        fun visit(
            node: T,
            parent: T?,
        ): Boolean {
            visited += node
            for ((next, _) in neighbours(node)) {
                if (next == parent) continue
                if (next in visited) return true
                if (visit(next, node)) return true
            }
            return false
        }
        return adjacency.keys.any { it !in visited && visit(it, null) }
    }

    /** Connected components (undirected interpretation). */
    public fun components(): List<Set<T>> {
        val visited = mutableSetOf<T>()
        val result = mutableListOf<Set<T>>()
        for (node in adjacency.keys) {
            if (node in visited) continue
            val component = bfs(node).toSet()
            visited += component
            result += component
        }
        return result
    }
}

/** Tiny deterministic state machine for game/script logic. */
public class RotStateMachine<S, E>(
    initial: S,
) {
    public var state: S = initial
        private set
    private val transitions: MutableMap<Pair<S, E>, S> = mutableMapOf()
    private val listeners: MutableList<(S, E, S) -> Unit> = mutableListOf()
    public val history: MutableList<S> = mutableListOf(initial)

    public fun on(
        from: S,
        event: E,
        to: S,
    ): RotStateMachine<S, E> {
        transitions[from to event] = to
        return this
    }

    public fun addListener(listener: (from: S, event: E, to: S) -> Unit) {
        listeners += listener
    }

    /** Fires [event]; returns the new state, or null when no transition exists. */
    public fun fire(event: E): S? {
        val next = transitions[state to event] ?: return null
        val previous = state
        state = next
        history += next
        listeners.forEach { it(previous, event, next) }
        return next
    }

    public fun canFire(event: E): Boolean = (state to event) in transitions

    public fun reset(to: S) {
        state = to
        history.clear()
        history += to
    }
}

/** Synchronous event bus with typed topics. */
public class RotEventBus {
    private val listeners: MutableMap<String, MutableList<(RotValue) -> Unit>> = mutableMapOf()
    private val onceListeners: MutableMap<String, MutableList<(RotValue) -> Unit>> =
        mutableMapOf()

    public fun on(
        topic: String,
        listener: (RotValue) -> Unit,
    ) {
        listeners.getOrPut(topic) { mutableListOf() } += listener
    }

    public fun once(
        topic: String,
        listener: (RotValue) -> Unit,
    ) {
        onceListeners.getOrPut(topic) { mutableListOf() } += listener
    }

    public fun off(topic: String) {
        listeners.remove(topic)
        onceListeners.remove(topic)
    }

    /** Emits to [topic]; returns how many listeners ran. */
    public fun emit(
        topic: String,
        payload: RotValue = RotValue.UnitValue,
    ): Int {
        var count = 0
        listeners[topic]?.toList()?.forEach { listener ->
            listener(payload)
            count++
        }
        onceListeners.remove(topic)?.forEach { listener ->
            listener(payload)
            count++
        }
        return count
    }

    public fun topics(): List<String> = (listeners.keys + onceListeners.keys).distinct().sorted()
}

internal fun registerCollectionsLib(registry: HostRegistry): List<HostFunctionDoc> {
    val docs = mutableListOf<HostFunctionDoc>()

    fun listFn(
        name: String,
        params: List<HostParameter>,
        returnType: String,
        summary: String,
        signatureText: String,
        body: (List<RotValue>) -> RotValue,
    ) {
        registry.register(HostSignature(name, params, returnType)) { args -> body(args) }
        docs += HostFunctionDoc(name, "collections", summary, signatureText)
    }

    fun values(
        args: List<RotValue>,
        index: Int,
    ): List<RotValue> = (args[index] as RotValue.ListValue).values
    listFn(
        "chunked",
        listOf(HostParameter("values", "List"), HostParameter("size", "Int")),
        "List",
        "Split into chunks",
        "chunked(values: List, size: Int) -> List",
    ) { args ->
        RotValue.ListValue(
            RotCollections
                .chunked(values(args, 0), (args[1] as RotValue.IntValue).value.toInt())
                .map { RotValue.ListValue(it) },
        )
    }
    listFn(
        "frequencies",
        listOf(HostParameter("values", "List")),
        "Map",
        "Count occurrences by rendered value",
        "frequencies(values: List) -> Map",
    ) { args ->
        val counts = LinkedHashMap<String, RotValue>()
        for ((value, count) in RotCollections.frequencies(values(args, 0))) {
            counts[RotValues.render(value)] = RotValue.IntValue(count.toLong())
        }
        RotValue.MapValue(counts)
    }
    listFn(
        "smallest",
        listOf(HostParameter("values", "List"), HostParameter("count", "Int")),
        "List",
        "K smallest elements",
        "smallest(values: List, count: Int) -> List",
    ) { args ->
        val sorted = values(args, 0).sortedWith { a, b -> RotValues.compare(a, b) }
        RotValue.ListValue(sorted.take((args[1] as RotValue.IntValue).value.toInt()))
    }
    listFn(
        "largest",
        listOf(HostParameter("values", "List"), HostParameter("count", "Int")),
        "List",
        "K largest elements",
        "largest(values: List, count: Int) -> List",
    ) { args ->
        val sorted = values(args, 0).sortedWith { a, b -> RotValues.compare(b, a) }
        RotValue.ListValue(sorted.take((args[1] as RotValue.IntValue).value.toInt()))
    }
    listFn(
        "rotate",
        listOf(HostParameter("values", "List"), HostParameter("distance", "Int")),
        "List",
        "Rotate a list",
        "rotate(values: List, distance: Int) -> List",
    ) { args ->
        RotValue.ListValue(
            RotCollections.rotate(values(args, 0), (args[1] as RotValue.IntValue).value.toInt()),
        )
    }
    listFn(
        "transpose",
        listOf(HostParameter("matrix", "List")),
        "List",
        "Transpose a matrix",
        "transpose(matrix: List) -> List",
    ) { args ->
        val matrix =
            values(args, 0).map {
                (it as? RotValue.ListValue)?.values
                    ?: throw IllegalArgumentException("transpose needs a list of lists")
            }
        RotValue.ListValue(
            RotCollections.transpose(matrix).map { RotValue.ListValue(it) },
        )
    }
    listFn(
        "windowed",
        listOf(HostParameter("values", "List"), HostParameter("size", "Int")),
        "List",
        "Sliding windows",
        "windowed(values: List, size: Int) -> List",
    ) { args ->
        RotValue.ListValue(
            RotCollections
                .windowed(values(args, 0), (args[1] as RotValue.IntValue).value.toInt())
                .map { RotValue.ListValue(it) },
        )
    }
    return docs
}
