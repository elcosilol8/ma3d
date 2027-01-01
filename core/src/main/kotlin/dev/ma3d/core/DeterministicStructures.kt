package dev.ma3d.core

import kotlin.math.ln
import kotlin.math.pow

/*
 * Deterministic data structures whose iteration order and behaviour depend
 * only on the sequence of operations, never on identity hashes, addresses or
 * platform hash seeds. Lockstep simulation, replays and snapshot hashing rely
 * on that property, so the engine ships its own containers instead of leaning
 * on `HashMap` where order leaks into gameplay.
 */

/**
 * Open-addressing hash map with Robin Hood insertion: entries that probed
 * farther evict entries that probed less, keeping probe lengths short and
 * variance low. Iteration follows slot order, which is a pure function of the
 * insertion history. Keys hash through [hashOf] so callers control stability;
 * the default uses the key's own `hashCode`, suitable for value types.
 */
public class RobinHoodMap<K, V>(
    initialCapacity: Int = 16,
    private val hashOf: (K) -> Int = { it.hashCode() },
) {
    private var keys: Array<Any?> = arrayOfNulls(capacityFor(initialCapacity))
    private var values: Array<Any?> = arrayOfNulls(keys.size)
    private var distances: IntArray = IntArray(keys.size) { -1 }

    public var size: Int = 0
        private set

    public val capacity: Int get() = keys.size

    public fun isEmpty(): Boolean = size == 0

    private fun home(key: K): Int {
        var hash = hashOf(key)
        hash = hash xor (hash ushr 16)
        hash *= -1640531527
        hash = hash xor (hash ushr 13)
        return hash and (keys.size - 1)
    }

    @Suppress("UNCHECKED_CAST")
    public operator fun get(key: K): V? {
        var slot = home(key)
        var distance = 0
        while (true) {
            val storedDistance = distances[slot]
            if (storedDistance < 0 || storedDistance < distance) return null
            if (keys[slot] == key) return values[slot] as V
            slot = (slot + 1) and (keys.size - 1)
            distance++
        }
    }

    public fun containsKey(key: K): Boolean {
        var slot = home(key)
        var distance = 0
        while (true) {
            val storedDistance = distances[slot]
            if (storedDistance < 0 || storedDistance < distance) return false
            if (keys[slot] == key) return true
            slot = (slot + 1) and (keys.size - 1)
            distance++
        }
    }

    /** Inserts or replaces; returns the previous value or null. */
    public fun put(
        key: K,
        value: V,
    ): V? {
        if ((size + 1) * 10 >= keys.size * 9) grow()
        return insert(key, value)
    }

    @Suppress("UNCHECKED_CAST")
    private fun insert(
        key: K,
        value: V,
    ): V? {
        var currentKey: Any? = key
        var currentValue: Any? = value
        var slot = home(key)
        var distance = 0
        while (true) {
            val storedDistance = distances[slot]
            if (storedDistance < 0) {
                keys[slot] = currentKey
                values[slot] = currentValue
                distances[slot] = distance
                size++
                return null
            }
            if (keys[slot] == currentKey) {
                val previous = values[slot] as V
                values[slot] = currentValue
                return previous
            }
            if (storedDistance < distance) {
                val evictedKey = keys[slot]
                val evictedValue = values[slot]
                val evictedDistance = storedDistance
                keys[slot] = currentKey
                values[slot] = currentValue
                distances[slot] = distance
                currentKey = evictedKey
                currentValue = evictedValue
                distance = evictedDistance
            }
            slot = (slot + 1) and (keys.size - 1)
            distance++
        }
    }

    /** Removes [key] using backward-shift deletion, leaving no tombstones. */
    @Suppress("UNCHECKED_CAST")
    public fun remove(key: K): V? {
        var slot = home(key)
        var distance = 0
        while (true) {
            val storedDistance = distances[slot]
            if (storedDistance < 0 || storedDistance < distance) return null
            if (keys[slot] == key) break
            slot = (slot + 1) and (keys.size - 1)
            distance++
        }
        val removed = values[slot] as V
        var hole = slot
        while (true) {
            val next = (hole + 1) and (keys.size - 1)
            if (distances[next] <= 0) {
                keys[hole] = null
                values[hole] = null
                distances[hole] = -1
                break
            }
            keys[hole] = keys[next]
            values[hole] = values[next]
            distances[hole] = distances[next] - 1
            hole = next
        }
        size--
        return removed
    }

    public fun clear() {
        keys.fill(null)
        values.fill(null)
        distances.fill(-1)
        size = 0
    }

    /** Visits entries in slot order; the order is stable for a given history. */
    @Suppress("UNCHECKED_CAST")
    public fun forEach(action: (K, V) -> Unit) {
        for (slot in keys.indices) {
            if (distances[slot] >= 0) action(keys[slot] as K, values[slot] as V)
        }
    }

    /** Snapshot of keys in slot order. */
    @Suppress("UNCHECKED_CAST")
    public fun keysInOrder(): List<K> {
        val out = ArrayList<K>(size)
        for (slot in keys.indices) if (distances[slot] >= 0) out.add(keys[slot] as K)
        return out
    }

    /** Longest probe distance currently stored; a health metric for tuning. */
    public fun maxProbeDistance(): Int = distances.max()

    private fun grow() {
        val oldKeys = keys
        val oldValues = values
        val oldDistances = distances
        keys = arrayOfNulls(oldKeys.size * 2)
        values = arrayOfNulls(keys.size)
        distances = IntArray(keys.size) { -1 }
        size = 0
        for (slot in oldKeys.indices) {
            if (oldDistances[slot] >= 0) {
                @Suppress("UNCHECKED_CAST")
                insert(oldKeys[slot] as K, oldValues[slot] as V)
            }
        }
    }

    private companion object {
        fun capacityFor(requested: Int): Int {
            var capacity = 8
            while (capacity < requested) capacity = capacity shl 1
            return capacity
        }
    }
}

/**
 * Sorted map backed by a deterministic skip list. Node heights come from a
 * seeded SplitMix64 stream instead of ambient randomness, so two runs that
 * insert the same keys build the identical structure — useful when structure
 * shape feeds diagnostics or replay hashes.
 */
public class DeterministicSkipList<K : Comparable<K>, V>(
    seed: Long = 0x4D413344L,
) {
    private class Node<K, V>(
        val key: K?,
        var value: V?,
        val height: Int,
    ) {
        val forward: Array<Node<K, V>?> = arrayOfNulls(height)
    }

    private val head: Node<K, V> = Node(null, null, MAX_LEVEL)
    private var level: Int = 1
    private var randomState: Long = seed

    public var size: Int = 0
        private set

    public fun isEmpty(): Boolean = size == 0

    private fun nextHeight(): Int {
        var height = 1
        while (height < MAX_LEVEL && nextRandom() and 3L == 0L) height++
        return height
    }

    private fun nextRandom(): Long {
        randomState += -7046029254386353131L
        var z = randomState
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }

    private fun predecessors(key: K): Array<Node<K, V>?> {
        val update = arrayOfNulls<Node<K, V>>(MAX_LEVEL)
        var node = head
        for (lvl in level - 1 downTo 0) {
            var next = node.forward[lvl]
            while (next != null && next.key!! < key) {
                node = next
                next = node.forward[lvl]
            }
            update[lvl] = node
        }
        return update
    }

    public operator fun get(key: K): V? {
        var node = head
        for (lvl in level - 1 downTo 0) {
            var next = node.forward[lvl]
            while (next != null && next.key!! < key) {
                node = next
                next = node.forward[lvl]
            }
        }
        val candidate = node.forward[0]
        return if (candidate != null && candidate.key == key) candidate.value else null
    }

    public fun containsKey(key: K): Boolean = get(key) != null

    /** Inserts or replaces; returns the previous value or null. */
    public fun put(
        key: K,
        value: V,
    ): V? {
        val update = predecessors(key)
        val existing = update[0]?.forward?.get(0)
        if (existing != null && existing.key == key) {
            val previous = existing.value
            existing.value = value
            return previous
        }
        val height = nextHeight()
        if (height > level) {
            for (lvl in level until height) update[lvl] = head
            level = height
        }
        val node = Node<K, V>(key, value, height)
        for (lvl in 0 until height) {
            node.forward[lvl] = update[lvl]?.forward?.get(lvl)
            update[lvl]?.forward?.set(lvl, node)
        }
        size++
        return null
    }

    public fun remove(key: K): V? {
        val update = predecessors(key)
        val target = update[0]?.forward?.get(0) ?: return null
        if (target.key != key) return null
        for (lvl in 0 until target.height) {
            if (update[lvl]?.forward?.get(lvl) === target) {
                update[lvl]?.forward?.set(lvl, target.forward[lvl])
            }
        }
        while (level > 1 && head.forward[level - 1] == null) level--
        size--
        return target.value
    }

    /** Smallest key, or null when empty. */
    public fun firstKey(): K? = head.forward[0]?.key

    /** Largest key, or null when empty. */
    public fun lastKey(): K? {
        var node = head
        for (lvl in level - 1 downTo 0) {
            var next = node.forward[lvl]
            while (next != null) {
                node = next
                next = node.forward[lvl]
            }
        }
        return node.key
    }

    /** Greatest key less than or equal to [key], or null. */
    public fun floorKey(key: K): K? {
        var node = head
        for (lvl in level - 1 downTo 0) {
            var next = node.forward[lvl]
            while (next != null && next.key!! <= key) {
                node = next
                next = node.forward[lvl]
            }
        }
        return node.key
    }

    /** Entries with keys in [[fromInclusive], [toInclusive]], ascending. */
    public fun range(
        fromInclusive: K,
        toInclusive: K,
    ): List<Pair<K, V>> {
        val out = ArrayList<Pair<K, V>>()
        var node = head
        for (lvl in level - 1 downTo 0) {
            var next = node.forward[lvl]
            while (next != null && next.key!! < fromInclusive) {
                node = next
                next = node.forward[lvl]
            }
        }
        var current = node.forward[0]
        while (current != null && current.key!! <= toInclusive) {
            out.add(current.key!! to current.value!!)
            current = current.forward[0]
        }
        return out
    }

    /** All entries ascending by key. */
    public fun entries(): List<Pair<K, V>> {
        val out = ArrayList<Pair<K, V>>(size)
        var current = head.forward[0]
        while (current != null) {
            out.add(current.key!! to current.value!!)
            current = current.forward[0]
        }
        return out
    }

    private companion object {
        const val MAX_LEVEL: Int = 24
    }
}

/**
 * Bounded LRU cache with deterministic eviction (least recently used first,
 * ties broken by insertion order). Used for decoded assets and glyphs where
 * eviction order must not depend on hash seeds.
 */
public class LruCache<K, V>(
    public val maxEntries: Int,
    private val onEvict: ((K, V) -> Unit)? = null,
) {
    private class Entry<K, V>(
        val key: K,
        var value: V,
    ) {
        var previous: Entry<K, V>? = null
        var next: Entry<K, V>? = null
    }

    private val index: RobinHoodMap<K, Entry<K, V>> = RobinHoodMap()
    private var head: Entry<K, V>? = null
    private var tail: Entry<K, V>? = null

    public var hits: Long = 0L
        private set
    public var misses: Long = 0L
        private set
    public var evictions: Long = 0L
        private set

    public val size: Int get() = index.size

    init {
        require(maxEntries >= 1) { "maxEntries must be positive" }
    }

    public operator fun get(key: K): V? {
        val entry = index[key]
        if (entry == null) {
            misses++
            return null
        }
        hits++
        moveToHead(entry)
        return entry.value
    }

    /** Peeks without touching recency or statistics. */
    public fun peek(key: K): V? = index[key]?.value

    public fun put(
        key: K,
        value: V,
    ) {
        val existing = index[key]
        if (existing != null) {
            existing.value = value
            moveToHead(existing)
            return
        }
        val entry = Entry(key, value)
        index.put(key, entry)
        linkHead(entry)
        if (index.size > maxEntries) evictTail()
    }

    public fun remove(key: K): V? {
        val entry = index.remove(key) ?: return null
        unlink(entry)
        return entry.value
    }

    public fun clear() {
        index.clear()
        head = null
        tail = null
    }

    /** Keys from most to least recently used. */
    public fun keysMostRecentFirst(): List<K> {
        val out = ArrayList<K>(size)
        var current = head
        while (current != null) {
            out.add(current.key)
            current = current.next
        }
        return out
    }

    private fun moveToHead(entry: Entry<K, V>) {
        if (head === entry) return
        unlink(entry)
        linkHead(entry)
    }

    private fun linkHead(entry: Entry<K, V>) {
        entry.previous = null
        entry.next = head
        head?.previous = entry
        head = entry
        if (tail == null) tail = entry
    }

    private fun unlink(entry: Entry<K, V>) {
        val previous = entry.previous
        val next = entry.next
        if (previous != null) previous.next = next else head = next
        if (next != null) next.previous = previous else tail = previous
        entry.previous = null
        entry.next = null
    }

    private fun evictTail() {
        val victim = tail ?: return
        unlink(victim)
        index.remove(victim.key)
        evictions++
        onEvict?.invoke(victim.key, victim.value)
    }
}

/**
 * Hashed timing wheel for gameplay timers, cooldowns and network retransmit
 * deadlines. Scheduling and cancellation are O(1); advancing fires every timer
 * whose deadline passed, in deadline order with insertion order breaking ties,
 * which keeps simulation deterministic even when many timers share a tick.
 */
public class TimerWheel<T>(
    private val slots: Int = 512,
    private val tickDuration: Long = 1L,
) {
    public class Handle internal constructor(
        internal val id: Long,
    )

    private class Timer<T>(
        val id: Long,
        val deadline: Long,
        val sequence: Long,
        val payload: T,
    ) {
        var cancelled: Boolean = false
    }

    private val buckets: Array<MutableList<Timer<T>>> = Array(slots) { mutableListOf() }
    private val byId: RobinHoodMap<Long, Timer<T>> = RobinHoodMap()
    private var nextId: Long = 1L
    private var nextSequence: Long = 0L

    public var currentTime: Long = 0L
        private set

    public val pendingCount: Int get() = byId.size

    init {
        require(slots >= 8 && (slots and (slots - 1)) == 0) { "slots must be a power of two >= 8" }
        require(tickDuration >= 1) { "tickDuration must be positive" }
    }

    /** Schedules [payload] to fire at [deadline] (absolute time on the wheel clock). */
    public fun scheduleAt(
        deadline: Long,
        payload: T,
    ): Handle {
        val timer = Timer(nextId++, deadline, nextSequence++, payload)
        byId.put(timer.id, timer)
        buckets[slotFor(maxOf(deadline, currentTime))].add(timer)
        return Handle(timer.id)
    }

    /** Schedules [payload] to fire [delay] time units from now. */
    public fun scheduleAfter(
        delay: Long,
        payload: T,
    ): Handle {
        require(delay >= 0) { "delay must not be negative" }
        return scheduleAt(currentTime + delay, payload)
    }

    /** Cancels a pending timer; returns false when it already fired or was cancelled. */
    public fun cancel(handle: Handle): Boolean {
        val timer = byId.remove(handle.id) ?: return false
        timer.cancelled = true
        return true
    }

    /**
     * Advances the clock to [now] and returns fired payloads ordered by
     * (deadline, insertion sequence). Time must not move backwards.
     */
    public fun advanceTo(now: Long): List<T> {
        require(now >= currentTime) { "timer wheel time must not move backwards" }
        val fired = ArrayList<Timer<T>>()
        if (now - currentTime >= slots.toLong() * tickDuration) {
            for (bucket in buckets) {
                val iterator = bucket.iterator()
                while (iterator.hasNext()) {
                    val timer = iterator.next()
                    if (timer.cancelled) {
                        iterator.remove()
                    } else if (timer.deadline <= now) {
                        iterator.remove()
                        byId.remove(timer.id)
                        fired.add(timer)
                    }
                }
            }
        } else {
            var tick = currentTime / tickDuration
            val lastTick = now / tickDuration
            while (tick <= lastTick) {
                val bucket = buckets[(tick and (slots - 1).toLong()).toInt()]
                val iterator = bucket.iterator()
                while (iterator.hasNext()) {
                    val timer = iterator.next()
                    if (timer.cancelled) {
                        iterator.remove()
                    } else if (timer.deadline <= now) {
                        iterator.remove()
                        byId.remove(timer.id)
                        fired.add(timer)
                    }
                }
                tick++
            }
        }
        currentTime = now
        fired.sortWith(compareBy({ it.deadline }, { it.sequence }))
        return fired.map { it.payload }
    }

    /** Earliest pending deadline, or null when the wheel is empty. */
    public fun nextDeadline(): Long? {
        var best: Long? = null
        byId.forEach { _, timer ->
            if (!timer.cancelled && (best == null || timer.deadline < best!!)) best = timer.deadline
        }
        return best
    }

    private fun slotFor(deadline: Long): Int = ((deadline / tickDuration) and (slots - 1).toLong()).toInt()
}

/**
 * Bloom filter with double hashing derived from a single 64-bit hash, sized
 * from the expected element count and target false-positive rate. Used to
 * skip asset-pack lookups and to deduplicate relayed packets.
 */
public class BloomFilter(
    expectedElements: Int,
    falsePositiveRate: Double = 0.01,
) {
    private val bitCount: Int
    private val hashCount: Int
    private val bits: LongArray

    public var insertedCount: Int = 0
        private set

    init {
        require(expectedElements >= 1) { "expectedElements must be positive" }
        require(falsePositiveRate in 0.0001..0.5) { "falsePositiveRate out of range" }
        val optimalBits = -expectedElements * ln(falsePositiveRate) / (ln(2.0) * ln(2.0))
        bitCount = maxOf(64, optimalBits.toInt())
        hashCount = maxOf(1, (bitCount.toDouble() / expectedElements * ln(2.0)).toInt())
        bits = LongArray((bitCount + 63) / 64)
    }

    public fun add(data: ByteArray) {
        val hash = Checksums.fnv1a64(data)
        val first = (hash and 0xFFFF_FFFFL).toInt()
        val second = ((hash ushr 32) or 1L).toInt()
        for (i in 0 until hashCount) {
            val position = Math.floorMod(first + i * second, bitCount)
            bits[position ushr 6] = bits[position ushr 6] or (1L shl (position and 63))
        }
        insertedCount++
    }

    /** True when [data] may have been added; false is a definite absence. */
    public fun mightContain(data: ByteArray): Boolean {
        val hash = Checksums.fnv1a64(data)
        val first = (hash and 0xFFFF_FFFFL).toInt()
        val second = ((hash ushr 32) or 1L).toInt()
        for (i in 0 until hashCount) {
            val position = Math.floorMod(first + i * second, bitCount)
            if (bits[position ushr 6] and (1L shl (position and 63)) == 0L) return false
        }
        return true
    }

    /** Fraction of bits set; approaching 1.0 means the filter is saturated. */
    public fun fillRatio(): Double {
        var set = 0L
        for (word in bits) set += word.countOneBits()
        return set.toDouble() / bitCount
    }

    /** Estimated false-positive probability at the current fill. */
    public fun estimatedFalsePositiveRate(): Double = fillRatio().pow(hashCount)

    public fun clear() {
        bits.fill(0L)
        insertedCount = 0
    }
}
