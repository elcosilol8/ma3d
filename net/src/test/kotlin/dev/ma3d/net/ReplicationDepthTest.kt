package dev.ma3d.net

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ReplicationDepthTest {
    private fun schema(): List<ReplicatedField> =
        listOf(
            ReplicatedField("x", QuantGrid.positionAxis()),
            ReplicatedField("y", QuantGrid.positionAxis()),
            ReplicatedField("yaw", QuantGrid.angle()),
            ReplicatedField("health", QuantGrid.unitInterval()),
        )

    @Test
    public fun quantGridRoundTripsWithinStep() {
        val grid = QuantGrid.positionAxis()
        for (value in listOf(-512.0, -100.25, 0.0, 3.14159, 511.9)) {
            val decoded = grid.decode(grid.encode(value))
            assertTrue(abs(decoded - value) <= grid.maxError() + 1e-9, "$value -> $decoded")
        }
        assertEquals(grid.min, grid.decode(grid.encode(-9999.0)), 1e-9)
        assertEquals(grid.max, grid.decode(grid.encode(9999.0)), 1e-9)
        assertTrue(QuantGrid.unitInterval().step < 0.001)
        assertFailsWith<IllegalArgumentException> { QuantGrid(1.0, 1.0, 8) }
    }

    @Test
    public fun deltaCodecOnlySendsChangedFields() {
        val codec = DeltaEntityCodec(schema())
        val baseline = codec.quantise(doubleArrayOf(10.0, 20.0, 0.5, 1.0))
        val delta = codec.encodeDelta(7, 100L, baseline, doubleArrayOf(10.0, 20.0, 0.5, 0.75))
        assertEquals(1, delta.changedFields)
        assertTrue(delta.wireBytes(schema()) < 12)
        val applied = codec.applyDelta(baseline, delta)
        val values = codec.dequantise(applied)
        assertEquals(0.75, values[3], 0.001)
        assertEquals(10.0, values[0], 0.01)
        val jitter = codec.encodeDelta(7, 100L, baseline, doubleArrayOf(10.0, 20.0, 0.5, 0.9999))
        assertEquals(0, jitter.changedFields, "sub-step jitter must cost zero fields")
        val full = codec.encodeFull(7, 101L, doubleArrayOf(1.0, 2.0, 0.0, 0.5))
        assertEquals(4, full.changedFields)
        assertFailsWith<IllegalArgumentException> { codec.quantise(doubleArrayOf(1.0)) }
    }

    @Test
    public fun baselineRingTracksAcksAndEviction() {
        val ring = BaselineRing(capacity = 4)
        assertTrue(ring.needsFullResync())
        for (tick in 1L..6L) {
            ring.store(tick, mapOf(1 to intArrayOf(tick.toInt())))
        }
        assertEquals(4, ring.storedTicks)
        assertNull(ring.baselineFor(1L), "oldest snapshot must be evicted")
        assertFalse(ring.acknowledge(1L), "evicted tick cannot be acked")
        assertTrue(ring.acknowledge(5L))
        assertFalse(ring.acknowledge(4L), "stale ack rejected")
        assertEquals(5L, ring.latestAckedTick)
        assertTrue(ring.ackedBaseline()!!.containsKey(1))
        ring.clear()
        assertTrue(ring.needsFullResync())
    }

    @Test
    public fun priorityAccumulatorNeverStarvesFarEntities() {
        val accumulator = PriorityAccumulator(referenceDistanceMeters = 32.0)
        val candidates =
            listOf(
                PriorityCandidate(entityId = 1, distanceMeters = 2.0, changedBytes = 100),
                PriorityCandidate(entityId = 2, distanceMeters = 400.0, changedBytes = 100),
            )
        var farSentAt = -1L
        for (tick in 1L..200L) {
            val chosen = accumulator.schedule(tick, candidates, byteBudget = 100)
            assertEquals(1, chosen.size)
            if (chosen.first() == 2 && farSentAt < 0L) farSentAt = tick
        }
        assertTrue(farSentAt in 1L..60L, "far entity must win within 60 ticks, got $farSentAt")
        assertTrue(accumulator.lastSentTick(1) > 0L)
        accumulator.forget(1)
        assertEquals(0.0, accumulator.bankedPriority(1), 1e-9)
    }

    @Test
    public fun priorityAccumulatorRespectsBudgetButAlwaysProgresses() {
        val accumulator = PriorityAccumulator()
        val candidates = (1..10).map { PriorityCandidate(it, distanceMeters = it * 5.0, changedBytes = 60) }
        val chosen = accumulator.schedule(1L, candidates, byteBudget = 130)
        assertEquals(2, chosen.size, "two 60-byte entities fit a 130 budget")
        val tiny = accumulator.schedule(2L, candidates, byteBudget = 10)
        assertEquals(1, tiny.size, "richest entity sends even over budget")
    }

    @Test
    public fun interestRelevancyHysteresisPreventsFlapping() {
        val interest = InterestRelevancy(enterRadiusMeters = 50.0, exitRadiusMeters = 80.0)
        assertEquals(Relevancy.IRRELEVANT, interest.evaluate(1, 70.0))
        assertEquals(Relevancy.RELEVANT, interest.evaluate(1, 40.0))
        assertEquals(Relevancy.MARGINAL, interest.evaluate(1, 70.0), "inside exit radius stays")
        assertEquals(Relevancy.MARGINAL, interest.evaluate(1, 79.0))
        assertEquals(Relevancy.IRRELEVANT, interest.evaluate(1, 81.0))
        assertFalse(interest.isRelevant(1))
        assertEquals(Relevancy.RELEVANT, interest.evaluate(2, 10_000.0, alwaysRelevant = true))
        assertEquals(1, interest.relevantCount())
    }

    @Test
    public fun tokenBucketRefillsAndDefers() {
        val bucket = BandwidthTokenBucket(bytesPerSecond = 6000.0, burstBytes = 1000)
        assertTrue(bucket.tryConsume(tick = 0L, ticksPerSecond = 60, bytes = 1000))
        assertFalse(bucket.tryConsume(tick = 0L, ticksPerSecond = 60, bytes = 100))
        assertEquals(1L, bucket.totalDeferred)
        assertTrue(bucket.ticksUntilAffordable(0L, 60, 100) in 1L..2L)
        assertTrue(bucket.tryConsume(tick = 60L, ticksPerSecond = 60, bytes = 1000))
        assertEquals(2000L, bucket.totalSentBytes)
        assertTrue(bucket.availableBytes(tick = 6000L, ticksPerSecond = 60) <= 1000, "burst caps refill")
    }

    @Test
    public fun serverInputBufferRepeatsOnUnderrunAndRejectsDuplicates() {
        val buffer = ServerInputJitterBuffer(maxAheadTicks = 12L)
        assertTrue(buffer.offer(BufferedInput(1, 10L, 1.0, 0.0, buttons = 4, receivedAtTick = 8L), serverTick = 8L))
        assertFalse(buffer.offer(BufferedInput(1, 10L, 0.0, 0.0, 0, 8L), serverTick = 8L), "duplicate")
        assertFalse(buffer.offer(BufferedInput(1, 100L, 0.0, 0.0, 0, 8L), serverTick = 8L), "too far ahead")
        assertEquals(2L, buffer.rejected)
        val released = buffer.release(1, 10L)
        assertEquals(4, released!!.buttons)
        val repeated = buffer.release(1, 11L)
        assertEquals(0, repeated!!.buttons, "repeat clears edge-triggered buttons")
        assertEquals(1.0, repeated.moveX, 1e-9)
        assertEquals(1L, buffer.underruns)
        assertNull(buffer.release(99, 11L))
        buffer.offer(BufferedInput(1, 14L, 0.0, 1.0, 0, 11L), serverTick = 11L)
        assertTrue(buffer.meanLeadTicks(1, 11L) > 0.0)
        buffer.forget(1)
        assertEquals(0, buffer.bufferedCount(1))
    }

    @Test
    public fun hostMigrationElectionIsDeterministicAndAvoidsSymmetricNat() {
        val candidates =
            listOf(
                HostCandidate(
                    1,
                    roundTripMillis = 20.0,
                    uplinkKbps = 20000,
                    cpuHeadroom = 0.8,
                    isBehindSymmetricNat = true,
                    joinedAtTick = 0L,
                ),
                HostCandidate(
                    2,
                    roundTripMillis = 45.0,
                    uplinkKbps = 8000,
                    cpuHeadroom = 0.6,
                    isBehindSymmetricNat = false,
                    joinedAtTick = 10L,
                ),
                HostCandidate(
                    3,
                    roundTripMillis = 120.0,
                    uplinkKbps = 2000,
                    cpuHeadroom = 0.3,
                    isBehindSymmetricNat = false,
                    joinedAtTick = 5L,
                ),
            )
        val elected = HostMigrationElection.elect(candidates)
        assertEquals(2, elected!!.peerId, "symmetric NAT host would be unreachable")
        assertEquals(elected, HostMigrationElection.elect(candidates.reversed()), "order must not matter")
        assertEquals(listOf(2, 3, 1), HostMigrationElection.ranking(candidates).map { it.peerId })
        assertNull(HostMigrationElection.elect(emptyList()))
    }

    @Test
    public fun natClassifierDistinguishesBehaviours() {
        assertEquals(NatBehaviour.UNKNOWN, NatClassifier.classify(emptyList()))
        val symmetric =
            listOf(
                StunObservation("a", "203.0.113.7", 5000),
                StunObservation("b", "203.0.113.7", 61000),
            )
        assertEquals(NatBehaviour.SYMMETRIC, NatClassifier.classify(symmetric))
        assertTrue(NatClassifier.needsRelay(NatBehaviour.SYMMETRIC))
        val fullCone =
            listOf(
                StunObservation("a", "203.0.113.7", 5000, receivedFromDifferentIp = true),
                StunObservation("b", "203.0.113.7", 5000),
            )
        assertEquals(NatBehaviour.FULL_CONE, NatClassifier.classify(fullCone))
        assertTrue(NatClassifier.holePunchViable(NatBehaviour.FULL_CONE))
        val portRestricted =
            listOf(
                StunObservation("a", "203.0.113.7", 5000),
                StunObservation("b", "203.0.113.7", 5000),
            )
        assertEquals(NatBehaviour.PORT_RESTRICTED, NatClassifier.classify(portRestricted))
        val restricted =
            listOf(
                StunObservation("a", "203.0.113.7", 5000, receivedFromDifferentPort = true),
                StunObservation("b", "203.0.113.7", 5000),
            )
        assertEquals(NatBehaviour.RESTRICTED_CONE, NatClassifier.classify(restricted))
    }

    @Test
    public fun replayHashChainDetectsDivergence() {
        val a = ReplayHashChain(checkpointIntervalTicks = 10L)
        val b = ReplayHashChain(checkpointIntervalTicks = 10L)
        for (tick in 0L..100L) {
            val input = ReplayHashChain.hashBytes(byteArrayOf(tick.toByte()))
            a.append(tick, input, stateHash = tick * 31L)
            val state = if (tick == 55L) 999L else tick * 31L
            b.append(tick, input, stateHash = state)
        }
        assertTrue(a.head() != b.head())
        assertEquals(60L, a.firstDivergentCheckpoint(b), "divergence at 55 surfaces at checkpoint 60")
        val c = ReplayHashChain(checkpointIntervalTicks = 10L)
        for (tick in 0L..100L) {
            c.append(tick, ReplayHashChain.hashBytes(byteArrayOf(tick.toByte())), tick * 31L)
        }
        assertEquals(a.head(), c.head())
        assertNull(a.firstDivergentCheckpoint(c))
        assertFailsWith<IllegalArgumentException> { a.append(50L, 0L, 0L) }
    }

    @Test
    public fun deadReckoningGateSuppressesQuietEntities() {
        val gate = DeadReckoningGate(thresholdMeters = 0.25, maxStaleTicks = 30L)
        val start = DeadReckonedEntity(1, 0.0, 0.0, 0.0, velocityX = 6.0, velocityY = 0.0, velocityZ = 0.0)
        assertTrue(gate.offer(start, tick = 0L, ticksPerSecond = 60))
        val cruising = start.copy(x = 0.6)
        assertFalse(gate.offer(cruising, tick = 6L, ticksPerSecond = 60), "on-rails motion needs no packet")
        val teleported = start.copy(x = 5.0)
        assertTrue(gate.offer(teleported, tick = 7L, ticksPerSecond = 60))
        val still = teleported.copy(velocityX = 6.0, x = 5.0 + 6.0 * 30.0 / 60.0)
        assertTrue(gate.offer(still, tick = 37L, ticksPerSecond = 60), "stale entities refresh anyway")
        assertTrue(gate.updatesSuppressed >= 1L)
        val extrapolated = start.extrapolate(60L, 60)
        assertEquals(6.0, extrapolated.first, 1e-9)
    }

    @Test
    public fun adaptiveInterpolationClockFollowsJitter() {
        val clock = AdaptiveInterpolationClock(ticksPerSecond = 60, minDelayTicks = 2.0, maxDelayTicks = 12.0)
        var arrival = 0L
        for (snapshot in 0L..60L step 2L) {
            clock.onSnapshotArrived(snapshot, arrival)
            arrival += 2L
        }
        val calmDelay = clock.delayTicks
        assertTrue(calmDelay < 3.0, "steady stream keeps delay low: $calmDelay")
        for (snapshot in 62L..160L step 2L) {
            arrival += if (snapshot % 4L == 0L) 5L else 0L
            clock.onSnapshotArrived(snapshot, arrival)
        }
        assertTrue(clock.delayTicks > calmDelay, "jitter must grow the delay")
        assertTrue(clock.delayTicks <= 12.0)
        assertEquals(0.5, clock.blendFactor(11.0, 10L, 12L), 1e-9)
        assertEquals(1.0, clock.blendFactor(99.0, 10L, 12L), 1e-9)
        val starved = clock.renderTick(arrival + 10_000L)
        assertTrue(clock.underruns >= 1L)
        assertTrue(starved <= 160.0)
    }
}
