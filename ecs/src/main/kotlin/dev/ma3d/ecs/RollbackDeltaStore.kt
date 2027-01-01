package dev.ma3d.ecs

/*
 * Rollback snapshot ring and field-level delta encoding for deterministic
 * simulation state.
 *
 * The simulation state is modelled as a flat map from field id to 64-bit
 * value (quantised positions, health, flags — whatever the game registers).
 * [FieldState] is immutable and content-addressed by a checksum, so two peers
 * can compare states with one integer. [DeltaEncoder] diffs two states into a
 * compact byte stream (only changed fields, zigzag-varint values), and
 * [RollbackRing] keeps the last N tick states so a late input can rewind,
 * resimulate and verify that the corrected timeline matches expectations.
 * This is the substrate both P2P rollback and replay verification build on.
 */

/** Immutable snapshot of simulation fields at one tick. */
public class FieldState(
    public val tick: Long,
    fields: Map<Int, Long>,
) {
    /** Fields sorted by id; iteration order is part of the format. */
    public val fields: Map<Int, Long> = fields.toSortedMap()

    /** FNV-1a checksum over tick and sorted fields; equal states hash equally. */
    public val checksum: Long = computeChecksum(tick, this.fields)

    public operator fun get(fieldId: Int): Long? = fields[fieldId]

    public fun withField(
        fieldId: Int,
        value: Long,
    ): FieldState = FieldState(tick, fields + (fieldId to value))

    public fun withoutField(fieldId: Int): FieldState = FieldState(tick, fields - fieldId)

    public fun atTick(newTick: Long): FieldState = FieldState(newTick, fields)

    /** Field ids whose value differs from [other] (added, removed or changed), sorted. */
    public fun changedFields(other: FieldState): List<Int> {
        val changed = sortedSetOf<Int>()
        for ((id, value) in fields) {
            if (other.fields[id] != value) changed.add(id)
        }
        for (id in other.fields.keys) {
            if (id !in fields) changed.add(id)
        }
        return changed.toList()
    }

    override fun equals(other: Any?): Boolean = other is FieldState && tick == other.tick && fields == other.fields

    override fun hashCode(): Int = 31 * tick.hashCode() + fields.hashCode()

    override fun toString(): String = "FieldState(tick=$tick, fields=${fields.size}, checksum=$checksum)"

    private companion object {
        fun computeChecksum(
            tick: Long,
            fields: Map<Int, Long>,
        ): Long {
            var hash = -3750763034362895579L

            fun mix(value: Long) {
                var remaining = value
                repeat(8) {
                    hash = hash xor (remaining and 0xFF)
                    hash *= 1099511628211L
                    remaining = remaining ushr 8
                }
            }
            mix(tick)
            mix(fields.size.toLong())
            for ((id, value) in fields) {
                mix(id.toLong())
                mix(value)
            }
            return hash
        }
    }
}

/** Mutable builder for assembling a [FieldState] during a tick. */
public class FieldStateBuilder(
    public val tick: Long,
) {
    private val fields: MutableMap<Int, Long> = sortedMapOf()

    public fun set(
        fieldId: Int,
        value: Long,
    ): FieldStateBuilder {
        fields[fieldId] = value
        return this
    }

    /** Stores a float field by its raw bits, preserving exact replay equality. */
    public fun setFloat(
        fieldId: Int,
        value: Float,
    ): FieldStateBuilder = set(fieldId, value.toRawBits().toLong() and 0xFFFF_FFFFL)

    public fun setBoolean(
        fieldId: Int,
        value: Boolean,
    ): FieldStateBuilder = set(fieldId, if (value) 1L else 0L)

    public fun remove(fieldId: Int): FieldStateBuilder {
        fields.remove(fieldId)
        return this
    }

    public fun build(): FieldState = FieldState(tick, fields)
}

/**
 * Delta encoding between two [FieldState]s.
 *
 * Wire format: base tick (zigzag varint), target tick delta (unsigned
 * varint), changed-field count (unsigned varint), then per change a field id
 * delta (unsigned varint, ids ascending) and a tagged value: tag 0 means
 * removed, tag 1 means a zigzag-varint value follows. The base checksum is
 * appended so a receiver can reject a delta applied to the wrong base instead
 * of silently corrupting the world.
 */
public object DeltaEncoder {
    public class DeltaException(
        message: String,
    ) : Exception(message)

    /** Encodes the transition [base] -> [target]. */
    public fun encode(
        base: FieldState,
        target: FieldState,
    ): ByteArray {
        require(target.tick >= base.tick) { "target tick must not precede base tick" }
        val changed = base.changedFields(target)
        val out = ArrayList<Byte>()
        writeZigzag(out, base.tick)
        writeUleb128(out, target.tick - base.tick)
        writeUleb128(out, changed.size.toLong())
        var previousId = 0
        for ((index, fieldId) in changed.withIndex()) {
            val idDelta = if (index == 0) fieldId.toLong() else (fieldId - previousId).toLong()
            require(idDelta >= 0) { "field ids must be non-negative" }
            writeUleb128(out, idDelta)
            previousId = fieldId
            val value = target.fields[fieldId]
            if (value == null) {
                out.add(0)
            } else {
                out.add(1)
                writeZigzag(out, value)
            }
        }
        writeFixedLong(out, base.checksum)
        return ByteArray(out.size) { out[it] }
    }

    /**
     * Applies a delta to [base], verifying tick and checksum. Throws
     * [DeltaException] on any mismatch or truncation.
     */
    public fun decode(
        base: FieldState,
        delta: ByteArray,
    ): FieldState {
        val cursor = intArrayOf(0)
        val baseTick = readZigzag(delta, cursor)
        if (baseTick != base.tick) {
            throw DeltaException("delta base tick $baseTick does not match state tick ${base.tick}")
        }
        val tickDelta = readUleb128(delta, cursor)
        val changeCount = readUleb128(delta, cursor)
        if (changeCount < 0 || changeCount > 10_000_000) throw DeltaException("implausible change count $changeCount")
        val fields = base.fields.toMutableMap()
        var fieldId = 0
        for (index in 0 until changeCount.toInt()) {
            val idDelta = readUleb128(delta, cursor)
            fieldId = if (index == 0) idDelta.toInt() else fieldId + idDelta.toInt()
            if (cursor[0] >= delta.size) throw DeltaException("truncated delta")
            when (val tag = delta[cursor[0]++].toInt()) {
                0 -> fields.remove(fieldId)
                1 -> fields[fieldId] = readZigzag(delta, cursor)
                else -> throw DeltaException("unknown delta tag $tag")
            }
        }
        if (cursor[0] + 8 > delta.size) throw DeltaException("truncated delta checksum")
        var checksum = 0L
        for (i in 0 until 8) {
            checksum = checksum or ((delta[cursor[0] + i].toLong() and 0xFF) shl (i * 8))
        }
        if (checksum != base.checksum) {
            throw DeltaException("delta base checksum mismatch: peer state diverged")
        }
        return FieldState(base.tick + tickDelta, fields)
    }

    /** Full-state encoding (delta against the empty state at the same tick). */
    public fun encodeFull(state: FieldState): ByteArray = encode(FieldState(state.tick, emptyMap()), state)

    /** Inverse of [encodeFull]. */
    public fun decodeFull(data: ByteArray): FieldState {
        val cursor = intArrayOf(0)
        val tick = readZigzag(data, cursor)
        return decode(FieldState(tick, emptyMap()), data)
    }

    private fun writeUleb128(
        out: MutableList<Byte>,
        value: Long,
    ) {
        var remaining = value
        while (true) {
            val low = (remaining and 0x7F).toInt()
            remaining = remaining ushr 7
            if (remaining == 0L) {
                out.add(low.toByte())
                return
            }
            out.add((low or 0x80).toByte())
        }
    }

    private fun writeZigzag(
        out: MutableList<Byte>,
        value: Long,
    ) {
        writeUleb128(out, (value shl 1) xor (value shr 63))
    }

    private fun writeFixedLong(
        out: MutableList<Byte>,
        value: Long,
    ) {
        for (i in 0 until 8) out.add(((value ushr (i * 8)) and 0xFF).toByte())
    }

    private fun readUleb128(
        data: ByteArray,
        cursor: IntArray,
    ): Long {
        var result = 0L
        var shift = 0
        while (true) {
            if (cursor[0] >= data.size) throw DeltaException("truncated varint")
            val byte = data[cursor[0]++].toInt() and 0xFF
            result = result or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) return result
            shift += 7
            if (shift > 63) throw DeltaException("varint too large")
        }
    }

    private fun readZigzag(
        data: ByteArray,
        cursor: IntArray,
    ): Long {
        val encoded = readUleb128(data, cursor)
        return (encoded ushr 1) xor -(encoded and 1)
    }
}

/**
 * Ring of recent tick states for rollback. Saving a state for a tick that is
 * already present replaces it (resimulation overwrites the predicted future);
 * saving a newer tick evicts the oldest beyond [capacity]. All operations are
 * O(1) amortised and allocation-light.
 */
public class RollbackRing(
    public val capacity: Int,
) {
    private val states: Array<FieldState?> = arrayOfNulls(capacity)
    private var newestTick: Long = Long.MIN_VALUE
    private var stored: Int = 0

    init {
        require(capacity >= 2) { "capacity must be at least 2" }
    }

    public val size: Int get() = stored

    public val latestTick: Long? get() = if (stored == 0) null else newestTick

    public val oldestTick: Long?
        get() {
            if (stored == 0) return null
            var oldest = Long.MAX_VALUE
            for (state in states) {
                if (state != null && state.tick < oldest) oldest = state.tick
            }
            return oldest
        }

    private fun slot(tick: Long): Int = Math.floorMod(tick, capacity.toLong()).toInt()

    /** Stores [state]; returns the evicted state when one was overwritten. */
    public fun save(state: FieldState): FieldState? {
        val index = slot(state.tick)
        val previous = states[index]
        states[index] = state
        if (previous == null) {
            stored++
        }
        if (state.tick > newestTick) newestTick = state.tick
        return if (previous != null && previous.tick != state.tick) previous else null
    }

    /** State at [tick], or null when it was evicted or never saved. */
    public fun stateAt(tick: Long): FieldState? {
        val state = states[slot(tick)]
        return if (state != null && state.tick == tick) state else null
    }

    public fun latest(): FieldState? = if (stored == 0) null else stateAt(newestTick)

    public fun contains(tick: Long): Boolean = stateAt(tick) != null

    /** Ticks currently retained, ascending. */
    public fun ticks(): List<Long> = states.filterNotNull().map { it.tick }.sorted()

    /** Drops every state strictly after [tick] (the predicted future being rewritten). */
    public fun truncateAfter(tick: Long): Int {
        var dropped = 0
        for (i in states.indices) {
            val state = states[i]
            if (state != null && state.tick > tick) {
                states[i] = null
                stored--
                dropped++
            }
        }
        if (newestTick > tick) {
            newestTick = states.filterNotNull().maxOfOrNull { it.tick } ?: Long.MIN_VALUE
        }
        return dropped
    }

    public fun clear() {
        states.fill(null)
        stored = 0
        newestTick = Long.MIN_VALUE
    }

    /**
     * Verifies a resimulated timeline: for each tick present in both this ring
     * and [expected], checksums must match. Returns the first diverging tick,
     * or null when every common tick agrees.
     */
    public fun firstDivergence(expected: RollbackRing): Long? {
        val common = ticks().intersect(expected.ticks().toSet()).sorted()
        for (tick in common) {
            if (stateAt(tick)?.checksum != expected.stateAt(tick)?.checksum) return tick
        }
        return null
    }
}
