package dev.ma3d.kmp

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class CollectionsTest {
    @Test
    public fun ringBufferEvictsOldest() {
        val ring = RingBuffer<Int>(3)
        assertNull(ring.push(1))
        ring.push(2)
        ring.push(3)
        assertEquals(1, ring.push(4))
        assertEquals(listOf(2, 3, 4), ring.toList())
        assertEquals(2, ring.poll())
        assertEquals(3, ring.peekOldest())
        assertEquals(4, ring.peekNewest())
        assertEquals(listOf(3, 4), ring.toList())
        ring.clear()
        assertTrue(ring.isEmpty)
        assertNull(ring.poll())
    }

    @Test
    public fun ringBufferMatchesModelUnderRandomOps() {
        val rng = SplitMix64(1L)
        val ring = RingBuffer<Int>(7)
        val model = ArrayDeque<Int>()
        repeat(2000) {
            if (rng.nextBoolean()) {
                val value = rng.nextInt(1000)
                ring.push(value)
                model.addLast(value)
                if (model.size > 7) model.removeFirst()
            } else if (model.isNotEmpty()) {
                assertEquals(model.removeFirst(), ring.poll())
            }
            assertEquals(model.toList(), ring.toList())
        }
    }

    @Test
    public fun priorityQueuePopsInStableOrder() {
        val queue = StablePriorityQueue<String> { it.length.toLong() }
        queue.push("ccc")
        queue.push("a")
        queue.push("bb")
        queue.push("d")
        queue.push("ee")
        assertEquals(listOf("a", "d", "bb", "ee", "ccc"), queue.drain())
        assertTrue(queue.isEmpty)
        assertNull(queue.pop())
    }

    @Test
    public fun priorityQueueMatchesSortedModel() {
        val rng = Xoshiro256StarStar(6L)
        val queue = StablePriorityQueue<Int> { (it % 17).toLong() }
        val items = List(500) { rng.nextInt(10000) }
        items.forEach(queue::push)
        val expected = items.withIndex().sortedWith(compareBy({ it.value % 17 }, { it.index })).map { it.value }
        assertEquals(expected, queue.drain())
    }

    @Test
    public fun priorityQueueRemoveAll() {
        val queue = StablePriorityQueue<Int> { it.toLong() }
        listOf(5, 1, 4, 2, 3).forEach(queue::push)
        assertEquals(2, queue.removeAll { it % 2 == 0 })
        assertEquals(listOf(1, 3, 5), queue.drain())
    }

    @Test
    public fun sparseSetAddRemoveContains() {
        val set = IntSparseSet()
        assertTrue(set.add(10))
        assertTrue(set.add(100000))
        assertFalse(set.add(10))
        assertTrue(10 in set)
        assertTrue(set.remove(10))
        assertFalse(10 in set)
        assertTrue(100000 in set)
        assertEquals(1, set.size)
        assertEquals(listOf(100000), set.toIntArray().toList())
    }

    @Test
    public fun sparseSetMatchesModelUnderRandomOps() {
        val rng = SplitMix64(2L)
        val set = IntSparseSet()
        val model = mutableSetOf<Int>()
        repeat(3000) {
            val id = rng.nextInt(200)
            if (rng.nextBoolean()) {
                assertEquals(model.add(id), set.add(id))
            } else {
                assertEquals(model.remove(id), set.remove(id))
            }
            assertEquals(model.size, set.size)
            assertEquals(model, set.toIntArray().toSet())
        }
    }

    @Test
    public fun sparseMapRoundTrips() {
        val map = IntSparseMap<String>()
        assertNull(map.set(3, "three"))
        map[7] = "seven"
        assertEquals("three", map[3])
        assertEquals("three", map.set(3, "THREE"))
        assertEquals("THREE", map[3])
        assertEquals("seven", map.remove(7))
        assertNull(map[7])
        val seen = mutableMapOf<Int, String>()
        map.forEach { id, value -> seen[id] = value }
        assertEquals(mapOf(3 to "THREE"), seen)
    }

    @Test
    public fun bitWordsOperations() {
        val a = BitWords()
        a.set(0)
        a.set(63)
        a.set(64)
        a.set(1000)
        assertEquals(4, a.cardinality())
        assertTrue(a[64])
        assertFalse(a[65])
        assertEquals(0, a.firstSetBit())
        assertEquals(63, a.nextSetBit(1))
        assertEquals(1000, a.nextSetBit(65))
        assertEquals(-1, a.nextSetBit(1001))
        val b = BitWords()
        b.set(64)
        b.set(65)
        assertEquals(listOf(64), a.and(b).toIntArray().toList())
        assertEquals(listOf(0, 63, 1000), a.andNot(b).toIntArray().toList())
        assertTrue(a.intersects(b))
        assertTrue(a.containsAll(b.and(a)))
        assertEquals(a, a.copy())
        a.flip(64)
        assertFalse(a[64])
    }

    @Test
    public fun intHashMapMatchesModelUnderRandomOps() {
        val rng = SplitMix64(4L)
        val map = IntHashMap<Int>()
        val model = mutableMapOf<Int, Int>()
        repeat(5000) {
            val key = rng.nextInt(300) - 150
            when (rng.nextInt(3)) {
                0 -> assertEquals(model.put(key, it), map.set(key, it))
                1 -> assertEquals(model.remove(key), map.remove(key))
                else -> assertEquals(model[key], map[key])
            }
            assertEquals(model.size, map.size)
        }
        val seen = mutableMapOf<Int, Int>()
        map.forEach { key, value -> seen[key] = value }
        assertEquals(model, seen)
    }

    @Test
    public fun intHashMapIterationIsDeterministic() {
        fun build(): IntArray {
            val map = IntHashMap<String>()
            for (key in listOf(9, -3, 42, 7, 1000, 0)) map[key] = "v$key"
            map.remove(42)
            return map.keysInSlotOrder()
        }
        assertContentEquals(build(), build())
    }
}

public class BinaryAndHashTest {
    @Test
    public fun writerReaderRoundTripLittleEndian() {
        val writer = ByteWriter()
        writer.writeByte(0xAB)
        writer.writeBoolean(true)
        writer.writeShort(-12345)
        writer.writeInt(0x12345678)
        writer.writeLong(-9876543210123L)
        writer.writeFloat(1.5f)
        writer.writeDouble(-2.25)
        writer.writeFixed(Fixed.fromRatio(7, 3))
        writer.writeString("héllo ✓")
        writer.writeBlob(byteArrayOf(1, 2, 3))
        val reader = ByteReader(writer.toByteArray())
        assertEquals(0xAB, reader.readByte())
        assertTrue(reader.readBoolean())
        assertEquals(-12345, reader.readShort())
        assertEquals(0x12345678, reader.readInt())
        assertEquals(-9876543210123L, reader.readLong())
        assertEquals(1.5f, reader.readFloat())
        assertEquals(-2.25, reader.readDouble())
        assertEquals(Fixed.fromRatio(7, 3), reader.readFixed())
        assertEquals("héllo ✓", reader.readString())
        assertContentEquals(byteArrayOf(1, 2, 3), reader.readBlob())
        reader.requireExhausted()
    }

    @Test
    public fun bigEndianLayoutIsExplicit() {
        val writer = ByteWriter(ByteOrder.BIG_ENDIAN)
        writer.writeInt(0x01020304)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), writer.toByteArray())
        val little = ByteWriter(ByteOrder.LITTLE_ENDIAN)
        little.writeInt(0x01020304)
        assertContentEquals(byteArrayOf(4, 3, 2, 1), little.toByteArray())
        assertEquals(0x01020304, ByteReader(writer.toByteArray(), ByteOrder.BIG_ENDIAN).readInt())
    }

    @Test
    public fun varintsRoundTripAndStayShort() {
        val values = listOf(0L, 1L, 63L, 64L, 300L, 16384L, 1L shl 35, Long.MAX_VALUE, -1L, Long.MIN_VALUE)
        for (value in values) {
            val writer = ByteWriter()
            writer.writeVarInt(value)
            assertEquals(value, ByteReader(writer.toByteArray()).readVarInt(), "varint $value")
        }
        val small = ByteWriter()
        small.writeVarUInt(63L)
        assertEquals(1, small.size)
        val negative = ByteWriter()
        negative.writeVarInt(-1L)
        assertEquals(1, negative.size)
    }

    @Test
    public fun truncatedStreamFailsLoudly() {
        val reader = ByteReader(byteArrayOf(1, 2))
        assertFailsWith<BinaryFormatException> { reader.readInt() }
        assertFailsWith<BinaryFormatException> { ByteReader(byteArrayOf(2)).readBoolean() }
        assertFailsWith<BinaryFormatException> { ByteReader(byteArrayOf(9, 1)).readString() }
    }

    @Test
    public fun frameDetectsCorruption() {
        val payload = "state".encodeToByteArray()
        val frame = BinaryFrame.encode(payload, version = 3L)
        val decoded = BinaryFrame.decode(frame)
        assertEquals(3L, decoded.version)
        assertContentEquals(payload, decoded.payload)
        val corrupt = frame.copyOf()
        corrupt[corrupt.size - 6] = (corrupt[corrupt.size - 6].toInt() xor 0xFF).toByte()
        assertFailsWith<BinaryFormatException> { BinaryFrame.decode(corrupt) }
        assertFailsWith<BinaryFormatException> { BinaryFrame.decode(byteArrayOf(1, 2, 3)) }
    }

    @Test
    public fun bitPackingAndQuantization() {
        val writer = BitWriter()
        writer.writeBit(true)
        writer.writeBits(0b101101L, 6)
        writer.writeQuantized(Fixed.HALF, Fixed.ZERO, Fixed.ONE, 10)
        val reader = BitReader(writer.toByteArray())
        assertTrue(reader.readBit())
        assertEquals(0b101101L, reader.readBits(6))
        val value = reader.readQuantized(Fixed.ZERO, Fixed.ONE, 10)
        assertTrue(kotlin.math.abs(value.toDouble() - 0.5) < 0.002)
    }

    @Test
    public fun knownHashVectors() {
        // Published FNV-1a 64 test vectors.
        assertEquals(-3750763034362895579L, StableHash.fnv1a64(ByteArray(0)))
        assertEquals(0xaf63dc4c8601ec8cUL.toLong(), StableHash.fnv1a64("a"))
        assertEquals(0x85944171f73967e8UL.toLong(), StableHash.fnv1a64("foobar"))
        // CRC-32 check value for "123456789".
        assertEquals(0xCBF43926.toInt(), StableHash.crc32("123456789".encodeToByteArray()))
        assertEquals(0x11E60398, StableHash.adler32("Wikipedia".encodeToByteArray()))
    }

    @Test
    public fun stateHasherIsOrderSensitiveAndStable() {
        fun hashOf(values: List<Int>): Long {
            val hasher = StateHasher()
            values.forEach { hasher.addInt(it) }
            return hasher.result()
        }
        assertEquals(hashOf(listOf(1, 2, 3)), hashOf(listOf(1, 2, 3)))
        assertTrue(hashOf(listOf(1, 2, 3)) != hashOf(listOf(3, 2, 1)))
        val hasher = StateHasher()
        hasher.addString("player").addFixedVec3(FixedVec3.ONE).addBoolean(true)
        assertEquals(3L, hasher.fieldCount)
    }

    @Test
    public fun fixedStepAccumulatorPacing() {
        val accumulator = FixedStepAccumulator(ticksPerSecond = 60, maxTicksPerFrame = 5)
        assertEquals(0, accumulator.advance(1_000_000L))
        assertEquals(1, accumulator.advance(16_000_000L))
        assertEquals(3, accumulator.advance(50_000_000L))
        assertEquals(5, accumulator.advance(1_000_000_000L))
        assertTrue(accumulator.droppedNanos > 0)
        assertEquals(9L, accumulator.totalTicks)
        assertTrue(accumulator.alpha() in 0.0..1.0)
    }

    @Test
    public fun tickTimerAndDuration() {
        val timer = TickTimer(10L)
        assertFalse(timer.advance(9L))
        assertTrue(timer.advance(1L))
        assertTrue(timer.isFinished)
        assertEquals(Fixed.ONE, timer.progress())
        timer.restart()
        assertEquals(10L, timer.remainingTicks)
        assertEquals(2000L, TickDuration.ofSeconds(2L, 60).toMillis(60))
        assertEquals(TickDuration(120L), TickDuration.ofMillis(2000L, 60))
    }

    @Test
    public fun platformExpectationsAreSane() {
        assertTrue(platformName().isNotEmpty())
        val first = monotonicNanos()
        val second = monotonicNanos()
        assertTrue(second >= first)
    }
}
