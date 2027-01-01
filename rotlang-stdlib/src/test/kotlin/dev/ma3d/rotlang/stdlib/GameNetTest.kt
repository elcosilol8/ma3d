package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.RotResult
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Sessions, typed RPC, declared replication, transport sim, rollback. */
public class GameNetTest {
    private fun hostedNet(): GameNet {
        val net = GameNet(seed = 7)
        assertTrue(net.hostSession("lobby", "ana", maxPlayers = 4, tickRate = 60) is RotResult.Ok)
        return net
    }

    @Test
    public fun sessionLifecycleAndLobby() {
        val net = GameNet()
        assertEquals(NetRole.OFFLINE, net.role)
        assertTrue(net.addPeer("bob") is RotResult.Err)
        val session = net.hostSession("lobby", "ana", maxPlayers = 2, tickRate = 60)
        assertTrue(session is RotResult.Ok)
        assertEquals(6, (session as RotResult.Ok).value.code.length)
        assertTrue(net.hostSession("again", "ana") is RotResult.Err)
        val bob = net.addPeer("bob")
        assertTrue(bob is RotResult.Ok)
        val full = net.addPeer("cid")
        assertEquals("validation.limit_exceeded", (full as RotResult.Err).error.code)
        assertFalse(net.allReady())
        net.setReady(net.localPeerId, true)
        net.setReady((bob as RotResult.Ok).value.id, true)
        assertTrue(net.allReady())
        assertTrue(net.leaveSession())
        assertEquals(NetRole.OFFLINE, net.role)
        assertEquals(0, net.peers().size)
    }

    @Test
    public fun typedRpcValidatesTypesAndAuthority() {
        val net = hostedNet()
        val bob = (net.addPeer("bob") as RotResult.Ok).value
        assertTrue(
            net.declareRpc(
                RpcDecl("damage", listOf("Int", "Float"), NetAuthority.HOST),
            ) is RotResult.Ok,
        )
        assertTrue(net.declareRpc(RpcDecl("damage", listOf("String"))) is RotResult.Err)
        val badType = net.callRpc(bob.id, "damage", listOf(RotValue.StringValue("x"), RotValue.FloatValue(1.0)))
        assertTrue(badType is RotResult.Err)
        val unknown = net.callRpc(bob.id, "heal", emptyList())
        assertEquals("validation.not_found", (unknown as RotResult.Err).error.code)
        val sent =
            net.callRpc(bob.id, "damage", listOf(RotValue.IntValue(3), RotValue.IntValue(20)))
        assertTrue(sent is RotResult.Ok)
        net.advance(10)
        val inbox = net.drainInbox()
        assertEquals(1, inbox.size)
        assertEquals("damage", inbox[0].name)
        assertEquals(NetPacketKind.RPC, inbox[0].kind)

        val client = GameNet()
        client.joinSession("lobby", "bob")
        client.declareRpc(RpcDecl("damage", listOf("Int"), NetAuthority.HOST))
        val hostPeer = (client.addPeer("ana", NetRole.HOST) as RotResult.Ok).value
        val denied = client.callRpc(hostPeer.id, "damage", listOf(RotValue.IntValue(1)))
        assertEquals("net.authority", (denied as RotResult.Err).error.code)
    }

    @Test
    public fun replicationDeltaOnlySendsChanges() {
        val net = hostedNet()
        val bob = (net.addPeer("bob") as RotResult.Ok).value
        net.declareReplication(ReplicationField("player", "hp", "Float"))
        net.declareReplication(
            ReplicationField("player", "x", "Float", ReplicationMode.EVERY_TICK, interpolate = true),
        )
        assertTrue(net.setReplicated("player", 1, "hp", RotValue.FloatValue(80.0)) is RotResult.Ok)
        assertTrue(net.setReplicated("player", 1, "x", RotValue.FloatValue(10.0)) is RotResult.Ok)
        val typeError = net.setReplicated("player", 1, "hp", RotValue.StringValue("full"))
        assertTrue(typeError is RotResult.Err)
        val first = (net.sendReplication(bob.id) as RotResult.Ok).value
        assertEquals(2, first.size)
        net.advance(5)
        net.drainInbox()
        // hp unchanged, x is every-tick: delta has only x.
        val second = (net.sendReplication(bob.id) as RotResult.Ok).value
        assertEquals(setOf("player#1.x"), second.keys)
        net.setReplicated("player", 1, "hp", RotValue.FloatValue(55.0))
        val third = (net.sendReplication(bob.id) as RotResult.Ok).value
        assertEquals(setOf("player#1.hp", "player#1.x"), third.keys)
    }

    @Test
    public fun replicationAppliesAndInterpolatesOnReceiver() {
        val receiver = GameNet()
        receiver.joinSession("lobby", "bob")
        receiver.declareReplication(
            ReplicationField("player", "x", "Float", ReplicationMode.EVERY_TICK, interpolate = true),
        )
        receiver.advance(10)
        receiver.applyReplication(mapOf("player#1.x" to RotValue.FloatValue(0.0)))
        receiver.advance(20)
        receiver.applyReplication(mapOf("player#1.x" to RotValue.FloatValue(100.0)))
        assertEquals(0.0, receiver.interpolatedValue("player", 1, "x", 10.0))
        assertEquals(50.0, receiver.interpolatedValue("player", 1, "x", 15.0))
        assertEquals(100.0, receiver.interpolatedValue("player", 1, "x", 99.0))
        assertNull(receiver.interpolatedValue("player", 2, "x", 15.0))
        val ignored = receiver.applyReplication(mapOf("ghost#1.x" to RotValue.FloatValue(1.0)))
        assertEquals(1, ignored)
    }

    @Test
    public fun reliableOrderedSurvivesLossAndReordering() {
        val net = hostedNet()
        val bob = (net.addPeer("bob") as RotResult.Ok).value
        net.setTransport(
            NetTransportProfile(latencyTicks = 2, jitterTicks = 3, lossRate = 0.5, retransmitAfterTicks = 4),
        )
        net.declareRpc(RpcDecl("seq", listOf("Int")))
        repeat(20) { index ->
            net.callRpc(bob.id, "seq", listOf(RotValue.IntValue(index.toLong())))
        }
        val received = mutableListOf<Long>()
        for (tick in 1L..200L) {
            net.advance(tick)
            for (message in net.drainInbox()) {
                val args = (message.payload as RotValue.ListValue).values
                received += (args[0] as RotValue.IntValue).value
            }
            if (received.size == 20) break
        }
        assertEquals((0L until 20L).toList(), received)
    }

    @Test
    public fun unreliableLossIsDeterministicPerSeed() {
        fun runOnce(): Int {
            val net = GameNet(seed = 99)
            net.hostSession("lobby", "ana")
            val bob = (net.addPeer("bob") as RotResult.Ok).value
            net.setTransport(NetTransportProfile(latencyTicks = 1, lossRate = 0.5))
            repeat(100) { index ->
                net.sendEvent(bob.id, "tick", RotValue.IntValue(index.toLong()), NetChannel.UNRELIABLE)
            }
            net.advance(10)
            return net.drainInbox().size
        }
        assertEquals(runOnce(), runOnce())
        assertTrue(runOnce() in 20..80)
    }

    @Test
    public fun pingMeasuresRttAndTimeoutsAreReported() {
        val net = hostedNet()
        val bob = (net.addPeer("bob") as RotResult.Ok).value
        net.setTransport(NetTransportProfile(latencyTicks = 3, timeoutTicks = 50))
        net.ping(bob.id)
        for (tick in 1L..20L) net.advance(tick)
        val rtt = net.peer(bob.id)?.rttTicks ?: 0.0
        assertTrue(rtt > 0.0, "expected measured rtt, got $rtt")
        assertTrue(net.timedOutPeers(30).isEmpty())
        assertEquals(listOf(bob.id), net.timedOutPeers(200))
    }

    @Test
    public fun rollbackDetectsMisprediction() {
        val net = hostedNet()
        val bob = (net.addPeer("bob") as RotResult.Ok).value
        for (tick in 1L..10L) {
            net.recordFrame(
                tick,
                mapOf(net.localPeerId to RotValue.IntValue(1), bob.id to RotValue.IntValue(0)),
                predictedPeers = setOf(bob.id),
                stateHash = "h$tick",
            )
        }
        val matching = net.confirmInput(bob.id, 9, RotValue.IntValue(0))
        assertTrue(matching is RotResult.Ok)
        assertNull((matching as RotResult.Ok).value)
        val mispredicted = net.confirmInput(bob.id, 8, RotValue.IntValue(1))
        val request = (mispredicted as RotResult.Ok).value
        assertNotNull(request)
        assertEquals(8L, request.fromTick)
        assertEquals(10L, request.toTick)
        assertEquals(1, net.pendingResimulations().size)
        val outside = net.confirmInput(bob.id, 999, RotValue.IntValue(1))
        assertEquals("net.rollback_window", (outside as RotResult.Err).error.code)
        // Most recent confirmed input by tick is tick 9's 0.
        assertEquals(RotValue.IntValue(0), net.predictInput(bob.id))
    }

    @Test
    public fun codecRoundTripsEveryValueKind() {
        val values =
            listOf(
                RotValue.NullValue,
                RotValue.UnitValue,
                RotValue.BoolValue(true),
                RotValue.IntValue(-1234567890123L),
                RotValue.FloatValue(-0.0),
                RotValue.FloatValue(Double.NaN),
                RotValue.StringValue("héllo 🎮"),
                RotValue.ListValue(listOf(RotValue.IntValue(1), RotValue.StringValue("a"))),
                RotValue.MapValue(
                    linkedMapOf(
                        "hp" to RotValue.FloatValue(9.5),
                        "tags" to RotValue.ListValue(listOf(RotValue.BoolValue(false))),
                    ),
                ),
            )
        for (value in values) {
            val decoded = NetCodec.decode(NetCodec.encode(value))
            assertTrue(decoded is RotResult.Ok, "decode failed for $value")
            val roundTripped = (decoded as RotResult.Ok).value
            if (value is RotValue.FloatValue && value.value.isNaN()) {
                assertTrue((roundTripped as RotValue.FloatValue).value.isNaN())
            } else {
                assertTrue(RotValues.deepEquals(value, roundTripped), "$value != $roundTripped")
            }
        }
    }

    @Test
    public fun codecRejectsGarbageWithoutCrashing() {
        val random = Random(1234)
        repeat(500) {
            val bytes = ByteArray(random.nextInt(0, 64)) { random.nextInt(256).toByte() }
            // Must return a typed outcome, never throw.
            NetCodec.decode(bytes)
        }
        assertTrue(NetCodec.decode(byteArrayOf(99)) is RotResult.Err)
        assertTrue(NetCodec.decode(byteArrayOf(0, 0)) is RotResult.Err)
        assertTrue(NetCodec.decode(ByteArray(0)) is RotResult.Err)
    }

    @Test
    public fun snapshotRestorePreservesSessionAndSchema() {
        val net = hostedNet()
        net.addPeer("bob")
        net.declareRpc(RpcDecl("chat", listOf("String"), NetAuthority.ANY))
        net.declareReplication(ReplicationField("player", "hp", "Float"))
        net.setReplicated("player", 1, "hp", RotValue.FloatValue(42.0))
        val hash = net.hashSummary()
        val restored = GameNet()
        restored.restore(net.snapshot())
        assertEquals(hash, restored.hashSummary())
        assertEquals(NetRole.HOST, restored.role)
        assertNotNull(restored.rpcDecl("chat"))
        assertEquals(RotValue.FloatValue(42.0), restored.replicatedValue("player", 1, "hp"))
    }

    @Test
    public fun ownerAuthorityUsesEntityOwnership() {
        val client = GameNet()
        client.joinSession("lobby", "bob")
        client.addPeer("ana", NetRole.HOST)
        client.declareReplication(
            ReplicationField("player", "aim", "Float", authority = NetAuthority.OWNER),
        )
        val denied = client.setReplicated("player", 5, "aim", RotValue.FloatValue(1.0))
        assertEquals("net.authority", (denied as RotResult.Err).error.code)
        client.setEntityOwner(5, client.localPeerId)
        assertTrue(client.setReplicated("player", 5, "aim", RotValue.FloatValue(1.0)) is RotResult.Ok)
    }
}
