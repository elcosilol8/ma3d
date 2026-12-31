package dev.ma3d.net

import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class NetTest {
    private fun snapshot(
        tick: Long,
        vararg entities: EntitySnapshot,
    ): WorldSnapshot = WorldSnapshot(tick, entities.toList())

    @Test
    public fun deltaRoundTrip() {
        val a =
            snapshot(
                10,
                EntitySnapshot(1, Vec3(0f, 0f, 0f), 0f, 100),
                EntitySnapshot(2, Vec3(1f, 0f, 0f), 0f, 50),
            )
        val b =
            snapshot(
                11,
                EntitySnapshot(1, Vec3(0.5f, 0f, 0f), 0.1f, 90),
                EntitySnapshot(3, Vec3(2f, 0f, 0f), 0f, 100),
            )
        val delta = SnapshotCodec.diff(a, b)
        assertEquals(listOf(2), delta.removed)
        assertEquals(listOf(1, 3), delta.changed.map { it.entityIndex })
        assertEquals(b, SnapshotCodec.apply(a, delta))
    }

    @Test
    public fun textEncodingRoundTrip() {
        val snapshot = snapshot(42, EntitySnapshot(7, Vec3(1.5f, -2f, 3.25f), 1.25f, 80))
        assertEquals(snapshot, SnapshotCodec.decode(SnapshotCodec.encode(snapshot)))
    }

    @Test
    public fun loopbackRespectsLatencyAndOrder() {
        val transport = LoopbackTransport<String>(latencyTicks = 3)
        transport.send(nowTick = 0, payload = "a")
        transport.send(nowTick = 1, payload = "b")
        assertEquals(emptyList(), transport.poll(2))
        assertEquals(listOf("a"), transport.poll(3))
        assertEquals(listOf("b"), transport.poll(4))
        assertEquals(0, transport.pendingCount)
    }

    @Test
    public fun inputBufferReportsGapsAndDuplicates() {
        val buffer = InputBuffer()
        assertTrue(buffer.offer(InputFrame(0, 0f, 1f, 0f, jump = false)))
        assertFalse(buffer.offer(InputFrame(0, 0f, 0f, 0f, jump = true)))
        assertTrue(buffer.offer(InputFrame(2, 0f, 1f, 0f, jump = true)))
        assertEquals(listOf(1L), buffer.missingTicks(0, 2))
    }
}
