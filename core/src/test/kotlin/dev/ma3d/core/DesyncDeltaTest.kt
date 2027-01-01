package dev.ma3d.core

import dev.ma3d.math.Pcg32
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class DesyncDeltaTest {
    private fun fingerprint(
        tick: Long,
        physics: Long,
        ai: Long = 7L,
    ): StateFingerprint =
        StateFingerprint
            .builder(tick)
            .field("physics", physics)
            .field("ai", ai)
            .field("rng", tick * 31)
            .build()

    @Test
    public fun fingerprintFieldOrderIndependentAndDivergenceNamed() {
        val a =
            StateFingerprint
                .builder(10)
                .field("physics", 1)
                .field("ai", 2)
                .build()
        val b =
            StateFingerprint
                .builder(10)
                .field("ai", 2)
                .field("physics", 1)
                .build()
        assertEquals(a.combined, b.combined)
        val c =
            StateFingerprint
                .builder(10)
                .field("physics", 99)
                .field("ai", 2)
                .build()
        assertEquals(listOf("physics"), a.divergentFields(c))
        assertTrue(!a.matches(c))
    }

    @Test
    public fun chainAuthenticatesPrefixAndRejectsGaps() {
        val chain = TickHashChain(capacity = 64)
        for (tick in 0L until 50L) {
            chain.append(fingerprint(tick, physics = tick * 3))
        }
        assertEquals(49L, chain.latestTick)
        assertTrue(chain.chainAt(25) != null)
        assertFailsWith<IllegalArgumentException> {
            chain.append(fingerprint(51, physics = 0))
        }
        // Same history rebuilt independently gives identical chain values.
        val rebuilt = TickHashChain(capacity = 64)
        for (tick in 0L until 50L) {
            rebuilt.append(fingerprint(tick, physics = tick * 3))
        }
        assertEquals(chain.latestChain, rebuilt.latestChain)
        assertEquals(chain.export(), rebuilt.export())
    }

    @Test
    public fun chainEvictionKeepsCheckpoint() {
        val chain = TickHashChain(capacity = 16)
        for (tick in 0L until 100L) {
            chain.append(fingerprint(tick, physics = tick))
        }
        assertEquals(16, chain.retainedCount)
        assertEquals(99L, chain.latestTick)
        assertEquals(84L, chain.oldestRetainedTick)
        assertEquals(83L, chain.checkpointTick)
        assertTrue(chain.chainAt(83) != null, "checkpoint tick stays queryable")
        assertEquals(null, chain.chainAt(10))
        // Checkpoint chain equals a full-history chain's value at that tick.
        val full = TickHashChain(capacity = 4096)
        for (tick in 0L until 100L) {
            full.append(fingerprint(tick, physics = tick))
        }
        assertEquals(full.chainAt(83), chain.checkpointChain)
        assertEquals(full.latestChain, chain.latestChain)
    }

    @Test
    public fun divergenceFinderBisectsFirstBadTick() {
        val local = TickHashChain(capacity = 4096)
        val remote = TickHashChain(capacity = 4096)
        for (tick in 0L until 1000L) {
            local.append(fingerprint(tick, physics = tick * 3))
            // Remote physics diverges from tick 417 onward.
            val physics = if (tick < 417) tick * 3 else tick * 3 + 1
            remote.append(fingerprint(tick, physics = physics))
        }
        val report = DivergenceFinder.compare(local, remote)
        assertTrue(report is DivergenceReport.Diverged)
        assertEquals(417L, report.firstDivergentTick)
        assertEquals(416L, report.lastAgreeingTick)
        // Identical chains report in-sync.
        val sync = DivergenceFinder.compare(local, local)
        assertTrue(sync is DivergenceReport.InSync)
        assertEquals(1000L, sync.comparedTicks)
        // Bisection depth is logarithmic.
        val probes = DivergenceFinder.bisectionProbes(0, 1000)
        assertTrue(probes.size <= 10)
    }

    @Test
    public fun hashChainCodecRoundTripAndCorruption() {
        val chain = TickHashChain(capacity = 256)
        for (tick in 100L until 300L) {
            chain.append(fingerprint(tick, physics = tick * 7))
        }
        val encoded = HashChainCodec.encode(chain)
        // 9 bytes/tick payload + header/trailer.
        assertTrue(encoded.size <= 200 * 9 + 16, "encoded size ${encoded.size}")
        assertEquals(chain.export(), HashChainCodec.decode(encoded))
        val corrupted = encoded.copyOf()
        corrupted[10] = (corrupted[10] + 1).toByte()
        assertFailsWith<IllegalArgumentException> { HashChainCodec.decode(corrupted) }
    }

    @Test
    public fun binaryDeltaRoundTripsVariousShapes() {
        val random = Pcg32(123)

        fun randomBytes(size: Int): ByteArray = ByteArray(size) { random.nextInt(256).toByte() }
        val cases = mutableListOf<Pair<ByteArray, ByteArray>>()
        val base = randomBytes(8192)
        cases.add(base to base.copyOf())
        cases.add(base to randomBytes(8192))
        cases.add(ByteArray(0) to randomBytes(100))
        cases.add(randomBytes(100) to ByteArray(0))
        cases.add(ByteArray(0) to ByteArray(0))
        // Small edits in a large blob.
        val edited = base.copyOf()
        for (i in 1000 until 1010) edited[i] = 0x55
        for (i in 7000 until 7050) edited[i] = 0x2A
        cases.add(base to edited)
        // Insertion shifting everything.
        val inserted = base.copyOfRange(0, 4000) + randomBytes(500) + base.copyOfRange(4000, base.size)
        cases.add(base to inserted)
        // Repetitive data (pathological for matchers).
        cases.add(ByteArray(4096) { 0 } to ByteArray(4096) { if (it == 2048) 1 else 0 })
        // Moved block.
        val moved = base.copyOfRange(4096, 8192) + base.copyOfRange(0, 4096)
        cases.add(base to moved)

        for ((index, pair) in cases.withIndex()) {
            val (source, target) = pair
            val patch = BinaryDelta.diff(source, target)
            assertTrue(BinaryDelta.apply(source, patch).contentEquals(target), "case $index apply")
            val encoded = BinaryDelta.encode(patch)
            val decoded = BinaryDelta.decode(encoded)
            assertTrue(BinaryDelta.apply(source, decoded).contentEquals(target), "case $index codec")
            assertTrue(BinaryDelta.applyEncoded(source, encoded).contentEquals(target), "case $index e2e")
        }
        // Small edits produce small patches.
        val editPatch = BinaryDelta.diff(base, edited)
        assertTrue(editPatch.copyRatio > 0.98, "copyRatio ${editPatch.copyRatio}")
        assertTrue(BinaryDelta.encode(editPatch).size < 512)
        // Identical blobs: one copy op.
        val identical = BinaryDelta.diff(base, base.copyOf())
        assertEquals(1, identical.ops.size)
        assertEquals(1.0, identical.copyRatio)
    }

    @Test
    public fun binaryDeltaRejectsWrongBaseAndCorruption() {
        val random = Pcg32(7)
        val source = ByteArray(2048) { random.nextInt(256).toByte() }
        val target = source.copyOf().also { it[10] = 1 }
        val encoded = BinaryDelta.diffEncoded(source, target)
        val wrongBase = ByteArray(2048) { random.nextInt(256).toByte() }
        assertFailsWith<IllegalArgumentException> { BinaryDelta.applyEncoded(wrongBase, encoded) }
        val corrupted = encoded.copyOf()
        corrupted[corrupted.size - 6] = (corrupted[corrupted.size - 6] + 1).toByte()
        assertFailsWith<IllegalArgumentException> { BinaryDelta.applyEncoded(source, corrupted) }
    }

    @Test
    public fun fingerprintMixGoldenVectors() {
        // Golden vectors: the equivalence contract for the future Rust
        // core. If these change, every peer's desync detection breaks, so
        // changing them must be a deliberate, versioned decision.
        assertEquals(GOLDEN_MIX_1, FingerprintMix.mix(0L, 0L))
        assertEquals(GOLDEN_MIX_2, FingerprintMix.mix(123456789L, -987654321L))
        assertEquals(GOLDEN_BYTES, FingerprintMix.ofBytes(42L, "ma3d".encodeToByteArray()))
        val chain = TickHashChain(capacity = 64)
        for (tick in 0L until 10L) {
            chain.append(fingerprint(tick, physics = tick * 3))
        }
        assertEquals(GOLDEN_CHAIN_10, chain.latestChain)
    }

    private companion object {
        // Filled from the reference implementation; see test above.
        const val GOLDEN_MIX_1: Long = -2152535657050944081L
        const val GOLDEN_MIX_2: Long = -1026495750304820629L
        const val GOLDEN_BYTES: Long = 7838516541055619566L
        const val GOLDEN_CHAIN_10: Long = 3104479170920061002L
    }
}
