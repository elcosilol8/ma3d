package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue

/**
 * Persistent (immutable, structurally shared) collections for Rotlang.
 *
 * Game state wants cheap snapshots: undo stacks, rollback netcode, replay
 * checkpoints and save slots all copy state every tick. A persistent
 * vector/map makes each update O(log32 n) with the previous version fully
 * intact, instead of an O(n) deep copy.
 *
 * [PersistentVector] is a 32-way trie with a tail buffer (the Clojure /
 * Scala design): `get`/`assoc` walk at most a handful of nodes, `push`
 * appends through the tail, `pop` is symmetric. [PersistentMap] is a
 * hash-array mapped trie (HAMT) keyed by a spread 32-bit hash; iteration
 * order is hash order, so use [PersistentMap.entriesSorted] when a
 * deterministic presentation order is needed. [PersistentSet] is a thin
 * wrapper over the map.
 *
 * Scripts reach them through opaque Int handles (`pvecNew`, `pmapPut`,
 * ...): every update returns a *new* handle and the old one keeps its
 * version, which is exactly the snapshot semantics above. Handles live in
 * the registering registry's store, so two script instances never share
 * collections accidentally.
 */
public class PersistentVector<T> private constructor(
    private val root: Node<T>?,
    private val tail: List<T>,
    public val size: Int,
    private val shift: Int,
) : Iterable<T> {
    private class Node<T>(
        val children: Array<Any?>,
    )

    public val isEmpty: Boolean
        get() = size == 0

    public val lastIndex: Int
        get() = size - 1

    private fun tailOffset(): Int = size - tail.size

    public operator fun get(index: Int): T {
        require(index in 0 until size) { "index $index out of bounds for size $size" }
        if (index >= tailOffset()) return tail[index - tailOffset()]
        var node = root!!
        var level = shift
        while (level > 0) {
            @Suppress("UNCHECKED_CAST")
            node = node.children[(index ushr level) and MASK] as Node<T>
            level -= BITS
        }
        @Suppress("UNCHECKED_CAST")
        return node.children[index and MASK] as T
    }

    public fun getOrNull(index: Int): T? = if (index in 0 until size) get(index) else null

    public fun firstOrNull(): T? = getOrNull(0)

    public fun lastOrNull(): T? = getOrNull(size - 1)

    /** Appends [value]; the receiver is unchanged. */
    public fun push(value: T): PersistentVector<T> {
        if (tail.size < WIDTH) {
            return PersistentVector(root, tail + value, size + 1, shift)
        }
        // Tail is full: push it into the trie as a new leaf.
        val leaf =
            Node<T>(
                arrayOfNulls<Any?>(WIDTH).also { array ->
                    tail.forEachIndexed { index, item -> array[index] = item }
                },
            )
        val newSize = size + 1
        if (root == null) {
            return PersistentVector(leaf, listOf(value), newSize, 0)
        }
        if (size ushr BITS > (1 shl shift)) {
            // Root overflow: grow one level.
            val newRoot = Node<T>(arrayOfNulls<Any?>(WIDTH))
            newRoot.children[0] = root
            newRoot.children[1] = newPath(shift, leaf)
            return PersistentVector(newRoot, listOf(value), newSize, shift + BITS)
        }
        val newRoot = pushTail(shift, root, leaf)
        return PersistentVector(newRoot, listOf(value), newSize, shift)
    }

    private fun newPath(
        level: Int,
        leaf: Node<T>,
    ): Node<T> {
        if (level == 0) return leaf
        val node = Node<T>(arrayOfNulls<Any?>(WIDTH))
        node.children[0] = newPath(level - BITS, leaf)
        return node
    }

    private fun pushTail(
        level: Int,
        parent: Node<T>,
        leaf: Node<T>,
    ): Node<T> {
        val subIndex = ((size - 1) ushr level) and MASK
        val copy = Node<T>(parent.children.copyOf())
        if (level == BITS) {
            copy.children[subIndex] = leaf
        } else {
            @Suppress("UNCHECKED_CAST")
            val child = parent.children[subIndex] as Node<T>?
            copy.children[subIndex] =
                if (child != null) {
                    pushTail(level - BITS, child, leaf)
                } else {
                    newPath(level - BITS, leaf)
                }
        }
        return copy
    }

    /** Removes the last element; the receiver is unchanged. */
    public fun pop(): PersistentVector<T> {
        require(size > 0) { "pop of empty PersistentVector" }
        if (size == 1) return empty()
        if (tail.size > 1) {
            return PersistentVector(root, tail.dropLast(1), size - 1, shift)
        }
        // Tail exhausted: pull the last trie leaf back into the tail.
        val newTail = leafValues(size - 2)
        val newRoot = popTail(shift, root!!)
        var newShift = shift
        var finalRoot = newRoot
        if (newShift > 0 && newRoot != null && newRoot.children[1] == null) {
            @Suppress("UNCHECKED_CAST")
            finalRoot = newRoot.children[0] as Node<T>?
            newShift -= BITS
        }
        return PersistentVector(finalRoot, newTail, size - 1, newShift)
    }

    private fun leafValues(index: Int): List<T> {
        var node = root!!
        var level = shift
        while (level > 0) {
            @Suppress("UNCHECKED_CAST")
            node = node.children[(index ushr level) and MASK] as Node<T>
            level -= BITS
        }
        // The last trie leaf is full by construction when the tail is
        // exhausted; take all slots so stored nulls survive.
        @Suppress("UNCHECKED_CAST")
        return node.children.map { it as T }
    }

    private fun popTail(
        level: Int,
        node: Node<T>,
    ): Node<T>? {
        if (level == 0) return null // root leaf moved into the tail
        val subIndex = ((size - 2) ushr level) and MASK
        if (level > BITS) {
            @Suppress("UNCHECKED_CAST")
            val child = node.children[subIndex] as Node<T>
            val newChild = popTail(level - BITS, child)
            if (newChild == null && subIndex == 0) return null
            val copy = Node<T>(node.children.copyOf())
            copy.children[subIndex] = newChild
            return copy
        }
        if (subIndex == 0) return null
        val copy = Node<T>(node.children.copyOf())
        copy.children[subIndex] = null
        return copy
    }

    /** Returns a vector with [index] replaced; the receiver is unchanged. */
    public fun assoc(
        index: Int,
        value: T,
    ): PersistentVector<T> {
        require(index in 0 until size) { "index $index out of bounds for size $size" }
        if (index >= tailOffset()) {
            val newTail = tail.toMutableList()
            newTail[index - tailOffset()] = value
            return PersistentVector(root, newTail, size, shift)
        }
        return PersistentVector(assocNode(shift, root!!, index, value), tail, size, shift)
    }

    private fun assocNode(
        level: Int,
        node: Node<T>,
        index: Int,
        value: T,
    ): Node<T> {
        val copy = Node<T>(node.children.copyOf())
        if (level == 0) {
            copy.children[index and MASK] = value
        } else {
            val subIndex = (index ushr level) and MASK

            @Suppress("UNCHECKED_CAST")
            val child = node.children[subIndex] as Node<T>
            copy.children[subIndex] = assocNode(level - BITS, child, index, value)
        }
        return copy
    }

    /** Inserts at [index], shifting right. O(n): built via the builder. */
    public fun insert(
        index: Int,
        value: T,
    ): PersistentVector<T> {
        require(index in 0..size) { "index $index out of bounds for size $size" }
        val builder = Builder<T>()
        for (i in 0 until index) builder.add(get(i))
        builder.add(value)
        for (i in index until size) builder.add(get(i))
        return builder.build()
    }

    /** Removes [index], shifting left. O(n): built via the builder. */
    public fun removeAt(index: Int): PersistentVector<T> {
        require(index in 0 until size) { "index $index out of bounds for size $size" }
        val builder = Builder<T>()
        for (i in 0 until size) {
            if (i != index) builder.add(get(i))
        }
        return builder.build()
    }

    public fun slice(
        from: Int,
        until: Int,
    ): PersistentVector<T> {
        val start = from.coerceIn(0, size)
        val end = until.coerceIn(start, size)
        val builder = Builder<T>()
        for (i in start until end) builder.add(get(i))
        return builder.build()
    }

    public fun <R> map(transform: (T) -> R): PersistentVector<R> {
        val builder = Builder<R>()
        for (value in this) builder.add(transform(value))
        return builder.build()
    }

    public fun filter(predicate: (T) -> Boolean): PersistentVector<T> {
        val builder = Builder<T>()
        for (value in this) {
            if (predicate(value)) builder.add(value)
        }
        return builder.build()
    }

    public fun <R> fold(
        initial: R,
        combine: (R, T) -> R,
    ): R {
        var accumulator = initial
        for (value in this) accumulator = combine(accumulator, value)
        return accumulator
    }

    public fun indexOf(value: T): Int {
        for (index in 0 until size) {
            if (get(index) == value) return index
        }
        return -1
    }

    public operator fun contains(value: T): Boolean = indexOf(value) >= 0

    public fun toList(): List<T> {
        val result = ArrayList<T>(size)
        for (value in this) result += value
        return result
    }

    override fun iterator(): Iterator<T> =
        object : Iterator<T> {
            private var index = 0

            override fun hasNext(): Boolean = index < size

            override fun next(): T {
                if (!hasNext()) throw NoSuchElementException()
                return get(index++)
            }
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PersistentVector<*>) return false
        if (size != other.size) return false
        for (index in 0 until size) {
            if (get(index) != other.get(index)) return false
        }
        return true
    }

    override fun hashCode(): Int {
        var result = 1
        for (value in this) result = 31 * result + (value?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String = toList().joinToString(", ", "PersistentVector[", "]")

    /** Mutable builder for bulk construction; [build] freezes the result. */
    public class Builder<T> {
        private var vector: PersistentVector<T> = empty()

        public fun add(value: T): Builder<T> {
            vector = vector.push(value)
            return this
        }

        public fun addAll(values: Iterable<T>): Builder<T> {
            for (value in values) add(value)
            return this
        }

        public fun build(): PersistentVector<T> = vector
    }

    public companion object {
        private const val BITS: Int = 5
        private const val WIDTH: Int = 32
        private const val MASK: Int = WIDTH - 1

        public fun <T> empty(): PersistentVector<T> = PersistentVector(null, emptyList(), 0, 0)

        public fun <T> of(values: Iterable<T>): PersistentVector<T> = Builder<T>().addAll(values).build()

        public fun <T> of(vararg values: T): PersistentVector<T> = Builder<T>().addAll(values.asIterable()).build()
    }
}

/**
 * Persistent hash-array mapped trie map. Keys hash through a spread
 * function so sequential integer/string keys distribute across the trie.
 */
public class PersistentMap<K, V> private constructor(
    private val root: Node<K, V>?,
    public val size: Int,
) : Iterable<Map.Entry<K, V>> {
    private sealed interface Node<K, V>

    private class Leaf<K, V>(
        val hash: Int,
        val entries: List<Pair<K, V>>,
    ) : Node<K, V>

    private class Branch<K, V>(
        val bitmap: Int,
        val children: Array<Node<K, V>>,
    ) : Node<K, V>

    public val isEmpty: Boolean
        get() = size == 0

    public operator fun get(key: K): V? {
        val hash = spread(key)
        var node = root ?: return null
        var level = 0
        while (true) {
            when (node) {
                is Leaf ->
                    // A leaf reached through the trie either holds this
                    // hash or, at the maximum depth, a collision bucket;
                    // key equality decides either way.
                    return node.entries.firstOrNull { it.first == key }?.second
                is Branch -> {
                    val bit = 1 shl fragment(hash, level)
                    if (node.bitmap and bit == 0) return null
                    node = node.children[indexOfBit(node.bitmap, bit)]
                    level += BITS
                }
            }
        }
    }

    public fun getOrDefault(
        key: K,
        default: V,
    ): V = get(key) ?: default

    public operator fun contains(key: K): Boolean {
        val hash = spread(key)
        var node = root ?: return false
        var level = 0
        while (true) {
            when (node) {
                is Leaf -> return node.entries.any { it.first == key }
                is Branch -> {
                    val bit = 1 shl fragment(hash, level)
                    if (node.bitmap and bit == 0) return false
                    node = node.children[indexOfBit(node.bitmap, bit)]
                    level += BITS
                }
            }
        }
    }

    /** Returns a map with [key] associated to [value]; receiver unchanged. */
    public fun put(
        key: K,
        value: V,
    ): PersistentMap<K, V> {
        val hash = spread(key)
        val existed = contains(key)
        val newRoot = putNode(root, 0, hash, key, value)
        return PersistentMap(newRoot, if (existed) size else size + 1)
    }

    private fun putNode(
        node: Node<K, V>?,
        level: Int,
        hash: Int,
        key: K,
        value: V,
    ): Node<K, V> =
        when (node) {
            null -> Leaf(hash, listOf(key to value))
            is Leaf -> {
                when {
                    node.hash == hash -> {
                        val entries =
                            if (node.entries.any { it.first == key }) {
                                node.entries.map {
                                    if (it.first == key) key to value else it
                                }
                            } else {
                                node.entries + (key to value)
                            }
                        Leaf(hash, entries)
                    }
                    level >= MAX_LEVEL -> {
                        // Hash collision bucket: keep every entry.
                        val entries =
                            if (node.entries.any { it.first == key }) {
                                node.entries.map {
                                    if (it.first == key) key to value else it
                                }
                            } else {
                                node.entries + (key to value)
                            }
                        Leaf(node.hash, entries)
                    }
                    else -> {
                        // Split the leaf into a branch one level deeper.
                        val branch = Branch<K, V>(0, emptyArray())
                        val withOld = putNode(branch, level, node.hash, node.entries[0].first, node.entries[0].second)
                        var result = withOld
                        for ((entryKey, entryValue) in node.entries.drop(1)) {
                            result = putNode(result, level, node.hash, entryKey, entryValue)
                        }
                        putNode(result, level, hash, key, value)
                    }
                }
            }
            is Branch -> {
                val bit = 1 shl fragment(hash, level)
                val index = indexOfBit(node.bitmap, bit)
                if (node.bitmap and bit != 0) {
                    val children = node.children.copyOf()
                    children[index] = putNode(children[index], level + BITS, hash, key, value)
                    Branch(node.bitmap, children)
                } else {
                    val children =
                        Array<Node<K, V>>(node.children.size + 1) { i ->
                            when {
                                i < index -> node.children[i]
                                i == index -> Leaf(hash, listOf(key to value))
                                else -> node.children[i - 1]
                            }
                        }
                    Branch(node.bitmap or bit, children)
                }
            }
        }

    /** Returns a map without [key]; receiver unchanged (same instance if absent). */
    public fun remove(key: K): PersistentMap<K, V> {
        if (!contains(key)) return this
        val newRoot = removeNode(root, 0, spread(key), key)
        return PersistentMap(newRoot, size - 1)
    }

    private fun removeNode(
        node: Node<K, V>?,
        level: Int,
        hash: Int,
        key: K,
    ): Node<K, V>? =
        when (node) {
            null -> null
            is Leaf -> {
                val entries = node.entries.filter { it.first != key }
                if (entries.isEmpty()) null else Leaf(node.hash, entries)
            }
            is Branch -> {
                val bit = 1 shl fragment(hash, level)
                if (node.bitmap and bit == 0) {
                    node
                } else {
                    val index = indexOfBit(node.bitmap, bit)
                    val newChild = removeNode(node.children[index], level + BITS, hash, key)
                    when {
                        newChild != null -> {
                            val children = node.children.copyOf()
                            children[index] = newChild
                            Branch(node.bitmap, children)
                        }
                        node.children.size == 1 -> null
                        else -> {
                            val children =
                                Array<Node<K, V>>(node.children.size - 1) { i ->
                                    if (i < index) node.children[i] else node.children[i + 1]
                                }
                            val branch = Branch(node.bitmap and bit.inv(), children)
                            // Collapse a branch with a single leaf child.
                            val only = children.singleOrNull()
                            if (only is Leaf) only else branch
                        }
                    }
                }
            }
        }

    /** All entries in hash order (deterministic for a given key set). */
    public fun entries(): List<Pair<K, V>> {
        val result = mutableListOf<Pair<K, V>>()
        collect(root, result)
        return result
    }

    private fun collect(
        node: Node<K, V>?,
        out: MutableList<Pair<K, V>>,
    ) {
        when (node) {
            null -> Unit
            is Leaf -> out += node.entries
            is Branch -> node.children.forEach { collect(it, out) }
        }
    }

    public fun keys(): List<K> = entries().map { it.first }

    public fun values(): List<V> = entries().map { it.second }

    /** Entries sorted by rendered key, for deterministic presentation. */
    public fun entriesSorted(): List<Pair<K, V>> = entries().sortedBy { it.first.toString() }

    public fun toMap(): Map<K, V> = entries().toMap()

    public fun merge(other: PersistentMap<K, V>): PersistentMap<K, V> {
        var result = this
        for ((key, value) in other.entries()) result = result.put(key, value)
        return result
    }

    override fun iterator(): Iterator<Map.Entry<K, V>> =
        entries()
            .map { (key, value) ->
                object : Map.Entry<K, V> {
                    override val key: K = key
                    override val value: V = value
                }
            }.iterator()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PersistentMap<*, *>) return false
        if (size != other.size) return false
        @Suppress("UNCHECKED_CAST")
        val otherMap = other as PersistentMap<K, V>
        return entries().all { (key, value) -> otherMap.get(key) == value }
    }

    override fun hashCode(): Int =
        entries().sumOf { (key, value) ->
            (key?.hashCode() ?: 0) xor (value?.hashCode() ?: 0)
        }

    override fun toString(): String = entriesSorted().joinToString(", ", "PersistentMap{", "}") { "${it.first}=${it.second}" }

    public companion object {
        private const val BITS: Int = 5
        private const val MASK: Int = 31
        private const val MAX_LEVEL: Int = 30

        public fun <K, V> empty(): PersistentMap<K, V> = PersistentMap(null, 0)

        public fun <K, V> of(entries: Iterable<Pair<K, V>>): PersistentMap<K, V> {
            var result = empty<K, V>()
            for ((key, value) in entries) result = result.put(key, value)
            return result
        }

        private fun spread(key: Any?): Int {
            var hash = key?.hashCode() ?: 0
            hash = hash xor (hash ushr 16)
            hash *= 0x7feb352d
            hash = hash xor (hash ushr 15)
            return hash
        }

        private fun fragment(
            hash: Int,
            level: Int,
        ): Int = (hash ushr level) and MASK

        private fun indexOfBit(
            bitmap: Int,
            bit: Int,
        ): Int = Integer.bitCount(bitmap and (bit - 1))
    }
}

/** Persistent set backed by [PersistentMap]. */
public class PersistentSet<T> private constructor(
    private val map: PersistentMap<T, Boolean>,
) : Iterable<T> {
    public val size: Int
        get() = map.size

    public val isEmpty: Boolean
        get() = map.isEmpty

    public operator fun contains(value: T): Boolean = value in map

    public fun add(value: T): PersistentSet<T> = PersistentSet(map.put(value, true))

    public fun remove(value: T): PersistentSet<T> = PersistentSet(map.remove(value))

    public fun union(other: PersistentSet<T>): PersistentSet<T> {
        var result = this
        for (value in other) result = result.add(value)
        return result
    }

    public fun intersect(other: PersistentSet<T>): PersistentSet<T> {
        var result = empty<T>()
        for (value in this) {
            if (value in other) result = result.add(value)
        }
        return result
    }

    public fun difference(other: PersistentSet<T>): PersistentSet<T> {
        var result = this
        for (value in other) result = result.remove(value)
        return result
    }

    public fun toList(): List<T> = map.keys()

    override fun iterator(): Iterator<T> = map.keys().iterator()

    override fun equals(other: Any?): Boolean =
        other is PersistentSet<*> &&
            size == other.size &&
            toList().all { it in other }

    override fun hashCode(): Int = toList().sumOf { it?.hashCode() ?: 0 }

    override fun toString(): String = toList().joinToString(", ", "PersistentSet[", "]")

    public companion object {
        public fun <T> empty(): PersistentSet<T> = PersistentSet(PersistentMap.empty())

        public fun <T> of(values: Iterable<T>): PersistentSet<T> {
            var result = empty<T>()
            for (value in values) result = result.add(value)
            return result
        }
    }
}

/**
 * Script-facing persistent collections over opaque handles. Each update
 * returns a new handle; previous handles keep their version (snapshots).
 */
internal fun registerPersistentLib(registry: HostRegistry): List<HostFunctionDoc> = PersistentLibRegistrar(registry).registerAll()

/** Registration state for [registerPersistentLib]: handle tables + docs. */
private class PersistentLibRegistrar(
    private val registry: HostRegistry,
) {
    private val docs = mutableListOf<HostFunctionDoc>()
    val vectors = mutableMapOf<Long, PersistentVector<RotValue>>()
    val maps = mutableMapOf<Long, PersistentMap<String, RotValue>>()
    var nextHandle = 1L
    private val handle = HostParameter("handle", "Int")

    fun storeVector(vector: PersistentVector<RotValue>): RotValue {
        val handle = nextHandle++
        vectors[handle] = vector
        return RotValue.IntValue(handle)
    }

    fun storeMap(map: PersistentMap<String, RotValue>): RotValue {
        val handle = nextHandle++
        maps[handle] = map
        return RotValue.IntValue(handle)
    }

    fun vectorArg(args: List<RotValue>): PersistentVector<RotValue> {
        val handle = (args[0] as RotValue.IntValue).value
        return vectors[handle]
            ?: throw IllegalArgumentException("unknown persistent vector handle $handle")
    }

    fun mapArg(args: List<RotValue>): PersistentMap<String, RotValue> {
        val handle = (args[0] as RotValue.IntValue).value
        return maps[handle]
            ?: throw IllegalArgumentException("unknown persistent map handle $handle")
    }

    fun intArg(
        args: List<RotValue>,
        index: Int,
    ): Int = (args[index] as RotValue.IntValue).value.toInt()

    fun register(
        name: String,
        params: List<HostParameter>,
        returnType: String,
        summary: String,
        signatureText: String,
        body: (List<RotValue>) -> RotValue,
    ) {
        registry.register(HostSignature(name, params, returnType)) { args -> body(args) }
        docs += HostFunctionDoc(name, "persistent", summary, signatureText)
    }

    fun registerAll(): List<HostFunctionDoc> {
        registerVectors()
        registerMaps()
        return docs
    }

    private fun registerVectors() {
        register(
            "pvecNew",
            emptyList(),
            "Int",
            "New empty persistent vector handle",
            "pvecNew() -> Int",
        ) { storeVector(PersistentVector.empty()) }
        register(
            "pvecFromList",
            listOf(HostParameter("values", "List")),
            "Int",
            "Persistent vector from a list",
            "pvecFromList(values: List) -> Int",
        ) { args -> storeVector(PersistentVector.of((args[0] as RotValue.ListValue).values)) }
        register(
            "pvecPush",
            listOf(handle, HostParameter("value", "Any")),
            "Int",
            "New vector handle with value appended; old handle unchanged",
            "pvecPush(handle: Int, value: Any) -> Int",
        ) { args -> storeVector(vectorArg(args).push(args[1])) }
        register(
            "pvecPop",
            listOf(handle),
            "Int",
            "New vector handle without the last element",
            "pvecPop(handle: Int) -> Int",
        ) { args -> storeVector(vectorArg(args).pop()) }
        register(
            "pvecAssoc",
            listOf(handle, HostParameter("index", "Int"), HostParameter("value", "Any")),
            "Int",
            "New vector handle with index replaced",
            "pvecAssoc(handle: Int, index: Int, value: Any) -> Int",
        ) { args -> storeVector(vectorArg(args).assoc(intArg(args, 1), args[2])) }
        register(
            "pvecGet",
            listOf(handle, HostParameter("index", "Int")),
            "Any",
            "Element at index, or null out of bounds",
            "pvecGet(handle: Int, index: Int) -> Any",
        ) { args -> vectorArg(args).getOrNull(intArg(args, 1)) ?: RotValue.NullValue }
        register(
            "pvecSize",
            listOf(handle),
            "Int",
            "Vector size",
            "pvecSize(handle: Int) -> Int",
        ) { args -> RotValue.IntValue(vectorArg(args).size.toLong()) }
        register(
            "pvecToList",
            listOf(handle),
            "List",
            "Materialise the vector as a list",
            "pvecToList(handle: Int) -> List",
        ) { args -> RotValue.ListValue(vectorArg(args).toList()) }
        register(
            "pvecSlice",
            listOf(handle, HostParameter("from", "Int"), HostParameter("until", "Int")),
            "Int",
            "New vector handle with a slice",
            "pvecSlice(handle: Int, from: Int, until: Int) -> Int",
        ) { args -> storeVector(vectorArg(args).slice(intArg(args, 1), intArg(args, 2))) }
    }

    private fun registerMaps() {
        register(
            "pmapNew",
            emptyList(),
            "Int",
            "New empty persistent map handle",
            "pmapNew() -> Int",
        ) { storeMap(PersistentMap.empty()) }
        register(
            "pmapFromMap",
            listOf(HostParameter("values", "Map")),
            "Int",
            "Persistent map from a map",
            "pmapFromMap(values: Map) -> Int",
        ) { args ->
            storeMap(
                PersistentMap.of(
                    (args[0] as RotValue.MapValue).entries.map { it.key to it.value },
                ),
            )
        }
        register(
            "pmapPut",
            listOf(handle, HostParameter("key", "String"), HostParameter("value", "Any")),
            "Int",
            "New map handle with key associated; old handle unchanged",
            "pmapPut(handle: Int, key: String, value: Any) -> Int",
        ) { args ->
            storeMap(mapArg(args).put((args[1] as RotValue.StringValue).value, args[2]))
        }
        register(
            "pmapRemove",
            listOf(handle, HostParameter("key", "String")),
            "Int",
            "New map handle without key",
            "pmapRemove(handle: Int, key: String) -> Int",
        ) { args ->
            storeMap(mapArg(args).remove((args[1] as RotValue.StringValue).value))
        }
        register(
            "pmapGet",
            listOf(handle, HostParameter("key", "String")),
            "Any",
            "Value for key, or null when absent",
            "pmapGet(handle: Int, key: String) -> Any",
        ) { args ->
            mapArg(args).get((args[1] as RotValue.StringValue).value) ?: RotValue.NullValue
        }
        register(
            "pmapHas",
            listOf(handle, HostParameter("key", "String")),
            "Bool",
            "Whether key is present",
            "pmapHas(handle: Int, key: String) -> Bool",
        ) { args ->
            RotValue.BoolValue((args[1] as RotValue.StringValue).value in mapArg(args))
        }
        register(
            "pmapSize",
            listOf(handle),
            "Int",
            "Map size",
            "pmapSize(handle: Int) -> Int",
        ) { args -> RotValue.IntValue(mapArg(args).size.toLong()) }
        register(
            "pmapKeys",
            listOf(handle),
            "List",
            "Keys sorted for deterministic presentation",
            "pmapKeys(handle: Int) -> List",
        ) { args ->
            RotValue.ListValue(
                mapArg(args).entriesSorted().map { RotValue.StringValue(it.first) },
            )
        }
        register(
            "pmapToMap",
            listOf(handle),
            "Map",
            "Materialise the map (keys sorted)",
            "pmapToMap(handle: Int) -> Map",
        ) { args ->
            val entries = LinkedHashMap<String, RotValue>()
            for ((key, value) in mapArg(args).entriesSorted()) entries[key] = value
            RotValue.MapValue(entries)
        }
        register(
            "pmapMerge",
            listOf(handle, HostParameter("other", "Int")),
            "Int",
            "New map handle merging two persistent maps (other wins)",
            "pmapMerge(handle: Int, other: Int) -> Int",
        ) { args ->
            val otherHandle = (args[1] as RotValue.IntValue).value
            val other =
                maps[otherHandle]
                    ?: throw IllegalArgumentException("unknown persistent map handle $otherHandle")
            storeMap(mapArg(args).merge(other))
        }
    }
}
