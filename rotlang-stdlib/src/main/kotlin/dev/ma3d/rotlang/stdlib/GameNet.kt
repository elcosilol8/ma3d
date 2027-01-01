package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.RotError
import dev.ma3d.rotlang.RotOutcome
import dev.ma3d.rotlang.RotResult
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import dev.ma3d.rotlang.checkRotTypes
import dev.ma3d.rotlang.rotErr
import dev.ma3d.rotlang.rotOk
import kotlin.math.abs

/*
 * Multiplayer for Rotlang games (wave 5): sessions and peers, declared
 * replication, typed RPC, deterministic transport simulation and rollback
 * bookkeeping — the whole model a script drives, with the actual socket
 * left to the Kotlin shell.
 *
 * Design, following Emanuel's direction:
 * - One path: a game declares its replicated fields and RPCs from
 *   Rotlang (`netReplicate`, `netRpcDeclare`) and the host enforces the
 *   schema — types, authority, send modes — on every write and call.
 * - Errors are typed results ([RotOutcome] / [RotError] codes `net.*`),
 *   never exceptions across the boundary.
 * - Deterministic: transport latency/jitter/loss are simulated from a
 *   seeded stream, packet order is total, and time is the host tick.
 *   The same script and seed produce the same deliveries, so multiplayer
 *   logic is testable headless and replays stay exact. A real transport
 *   plugs in by draining [GameNet.outgoing] and feeding [GameNet.receive]
 *   instead of letting [GameNet.advance] deliver locally.
 * - Rollback: inputs are recorded per tick with the state hash; when a
 *   confirmed remote input differs from the prediction, the host queues
 *   a resimulation request the script/shell executes from its snapshot
 *   ring (see `RotGameHost.snapshot`).
 */

/** Role of this instance / a peer in a session. */
public enum class NetRole {
    OFFLINE,
    HOST,
    CLIENT,
    ;

    public companion object {
        /** Parses "host"/"client"/"offline" (case-insensitive); null if unknown. */
        public fun parse(name: String): NetRole? =
            when (name.lowercase()) {
                "host", "server" -> HOST
                "client", "guest" -> CLIENT
                "offline", "single", "singleplayer" -> OFFLINE
                else -> null
            }
    }
}

/** Delivery guarantees of a packet channel. */
public enum class NetChannel {
    /** Guaranteed, in send order. RPCs and session control. */
    RELIABLE_ORDERED,

    /** Guaranteed, any order. One-shot events that must arrive. */
    RELIABLE_UNORDERED,

    /** Fire and forget. High-frequency state that supersedes itself. */
    UNRELIABLE,

    /** Fire and forget, but stale packets are dropped on arrival. */
    UNRELIABLE_SEQUENCED,
    ;

    public val reliable: Boolean
        get() = this == RELIABLE_ORDERED || this == RELIABLE_UNORDERED

    public companion object {
        /** Parses channel names like "reliable", "unreliable-sequenced". */
        public fun parse(name: String): NetChannel? =
            when (name.lowercase().replace('-', '_')) {
                "reliable", "reliable_ordered", "ordered" -> RELIABLE_ORDERED
                "reliable_unordered" -> RELIABLE_UNORDERED
                "unreliable" -> UNRELIABLE
                "unreliable_sequenced", "sequenced" -> UNRELIABLE_SEQUENCED
                else -> null
            }
    }
}

/** Who may write a replicated field or invoke an RPC. */
public enum class NetAuthority {
    /** Only the session host. The default for gameplay state. */
    HOST,

    /** Only the peer that owns the entity (see [GameNet.setEntityOwner]). */
    OWNER,

    /** Any peer. Chat, emotes, cosmetic state. */
    ANY,
    ;

    public companion object {
        /** Parses "host"/"owner"/"any" (case-insensitive); null if unknown. */
        public fun parse(name: String): NetAuthority? =
            when (name.lowercase()) {
                "host", "server" -> HOST
                "owner" -> OWNER
                "any", "everyone" -> ANY
                else -> null
            }
    }
}

/** When a replicated field is included in outgoing deltas. */
public enum class ReplicationMode {
    /** Only when the value changed since the last delta to that peer. */
    ON_CHANGE,

    /** Every replication tick, changed or not (positions under prediction). */
    EVERY_TICK,

    /** At most once per [ReplicationField.intervalTicks] ticks. */
    INTERVAL,
    ;

    public companion object {
        /** Parses "onChange"/"everyTick"/"interval"; null if unknown. */
        public fun parse(name: String): ReplicationMode? =
            when (name.lowercase().replace("_", "").replace("-", "")) {
                "onchange", "change" -> ON_CHANGE
                "everytick", "always" -> EVERY_TICK
                "interval", "periodic" -> INTERVAL
                else -> null
            }
    }
}

/** One connected player. Id 0 is reserved for "no peer / broadcast". */
public data class NetPeer(
    public val id: Long,
    public val name: String,
    public val role: NetRole,
    public val isLocal: Boolean,
    public val connectedTick: Long,
    public val ready: Boolean = false,
    /** Smoothed round-trip estimate in ticks, from ping/pong. */
    public val rttTicks: Double = 0.0,
    public val lastSeenTick: Long = connectedTick,
)

/** The session this instance hosts or joined. */
public data class NetSession(
    public val name: String,
    /** Join code players type/share; empty for offline. */
    public val code: String,
    public val maxPlayers: Int,
    /** Simulation ticks per second the session agreed on. */
    public val tickRate: Int,
    public val startedTick: Long,
    public val isPrivate: Boolean = false,
)

/** A typed RPC declaration: name, parameter types, authority, channel. */
public data class RpcDecl(
    public val name: String,
    public val parameterTypes: List<String>,
    public val authority: NetAuthority = NetAuthority.ANY,
    public val channel: NetChannel = NetChannel.RELIABLE_ORDERED,
)

/** One declared replicated field of an entity kind. */
public data class ReplicationField(
    public val entityKind: String,
    public val field: String,
    public val typeName: String,
    public val mode: ReplicationMode = ReplicationMode.ON_CHANGE,
    public val intervalTicks: Long = 1L,
    public val authority: NetAuthority = NetAuthority.HOST,
    /** Receivers keep samples and can interpolate between ticks. */
    public val interpolate: Boolean = false,
) {
    /** Schema key: "kind.field". */
    public val key: String = "$entityKind.$field"
}

/** Kinds of packet the model moves around. */
public enum class NetPacketKind {
    RPC,
    REPLICATION,
    EVENT,
    INPUT,
    ACK,
    PING,
    PONG,
}

/** One packet in flight (or delivered). Payloads are plain Rotlang values. */
public data class NetPacket(
    public val sequence: Long,
    public val fromPeer: Long,
    /** Destination peer id; 0 means broadcast to every other peer. */
    public val toPeer: Long,
    public val channel: NetChannel,
    public val kind: NetPacketKind,
    /** RPC name / event name / "" for replication and control packets. */
    public val name: String,
    public val payload: RotValue,
    public val sentTick: Long,
    public val deliverTick: Long,
    /** Encoded size in bytes (see [NetCodec]); drives bandwidth stats. */
    public val byteSize: Int,
    public val retransmissions: Int = 0,
    /** Per-channel sequence for ordered/sequenced delivery checks. */
    public val channelSequence: Long = 0L,
)

/** A delivered message waiting in the inbox for the script to consume. */
public data class NetMessage(
    public val fromPeer: Long,
    public val kind: NetPacketKind,
    public val name: String,
    public val payload: RotValue,
    public val sentTick: Long,
    public val deliveredTick: Long,
    public val channel: NetChannel,
)

/** Simulated transport conditions; all deterministic given the seed. */
public data class NetTransportProfile(
    /** One-way latency in ticks. */
    public val latencyTicks: Long = 1L,
    /** Extra uniform jitter in ticks, 0..jitterTicks. */
    public val jitterTicks: Long = 0L,
    /** Packet loss probability 0..1 (reliable packets retransmit). */
    public val lossRate: Double = 0.0,
    /** Reliable packets unacked for this many ticks are retransmitted. */
    public val retransmitAfterTicks: Long = 8L,
    /** Peers silent for this many ticks are reported timed out. */
    public val timeoutTicks: Long = 600L,
)

/** Per-peer traffic counters. */
public data class NetPeerStats(
    public val peerId: Long,
    public val packetsSent: Long,
    public val packetsReceived: Long,
    public val bytesSent: Long,
    public val bytesReceived: Long,
    public val packetsDropped: Long,
    public val retransmissions: Long,
)

/** One tick of recorded inputs for rollback, with its state hash. */
public data class RollbackFrame(
    public val tick: Long,
    /** Confirmed input per peer; predicted peers hold their prediction. */
    public val inputs: Map<Long, RotValue>,
    /** Peers whose input is still a prediction, not confirmed. */
    public val predictedPeers: Set<Long>,
    public val stateHash: String,
)

/** A queued request to resimulate from [fromTick] after a misprediction. */
public data class ResimulationRequest(
    public val fromTick: Long,
    public val toTick: Long,
    public val peerId: Long,
    public val predicted: RotValue,
    public val confirmed: RotValue,
)

/** Restorable copy of [GameNet] (see [GameNet.snapshot]). */
public data class GameNetSnapshot(
    public val role: NetRole,
    public val session: NetSession?,
    public val localPeerId: Long,
    public val peers: List<NetPeer>,
    public val rpcs: List<RpcDecl>,
    public val replication: List<ReplicationField>,
    public val replicatedValues: Map<String, RotValue>,
    public val entityOwners: Map<Long, Long>,
    public val nextPeerId: Long,
    public val nextSequence: Long,
    public val transport: NetTransportProfile,
    public val currentTick: Long,
)

/**
 * Deterministic binary codec for Rotlang values on the wire. Fixed tag
 * bytes, big-endian numbers, length-prefixed strings/collections; floats
 * by raw bits so NaN payloads and -0.0 survive. Decoding malformed input
 * is a typed error, never a crash — the fuzz tests lean on that.
 */
public object NetCodec {
    private const val TAG_NULL: Int = 0
    private const val TAG_UNIT: Int = 1
    private const val TAG_BOOL: Int = 2
    private const val TAG_INT: Int = 3
    private const val TAG_FLOAT: Int = 4
    private const val TAG_STRING: Int = 5
    private const val TAG_LIST: Int = 6
    private const val TAG_MAP: Int = 7
    private const val MAX_DEPTH: Int = 64
    private const val MAX_ELEMENTS: Int = 1_000_000

    /** Encodes [value]; function values encode as their name (not callable). */
    public fun encode(value: RotValue): ByteArray {
        val out = mutableListOf<Byte>()
        writeValue(out, value, 0)
        return out.toByteArray()
    }

    /** Encoded size without materializing the bytes. */
    public fun encodedSize(value: RotValue): Int = encode(value).size

    /** Decodes bytes produced by [encode]; trailing bytes are an error. */
    public fun decode(bytes: ByteArray): RotOutcome<RotValue> {
        val reader = Reader(bytes)
        val value = reader.readValue(0) ?: return rotErr(reader.error())
        if (!reader.exhausted()) {
            return rotErr("net.codec_trailing", "trailing bytes after value at ${reader.position}")
        }
        return rotOk(value)
    }

    private fun writeValue(
        out: MutableList<Byte>,
        value: RotValue,
        depth: Int,
    ) {
        if (depth > MAX_DEPTH) {
            out += TAG_NULL.toByte()
            return
        }
        when (value) {
            RotValue.NullValue -> out += TAG_NULL.toByte()
            RotValue.UnitValue -> out += TAG_UNIT.toByte()
            is RotValue.BoolValue -> {
                out += TAG_BOOL.toByte()
                out += if (value.value) 1 else 0
            }
            is RotValue.IntValue -> {
                out += TAG_INT.toByte()
                writeLong(out, value.value)
            }
            is RotValue.FloatValue -> {
                out += TAG_FLOAT.toByte()
                writeLong(out, value.value.toRawBits())
            }
            is RotValue.StringValue -> {
                out += TAG_STRING.toByte()
                writeBytes(out, value.value.toByteArray(Charsets.UTF_8))
            }
            is RotValue.ListValue -> {
                out += TAG_LIST.toByte()
                writeInt(out, value.values.size)
                for (element in value.values) writeValue(out, element, depth + 1)
            }
            is RotValue.MapValue -> {
                out += TAG_MAP.toByte()
                writeInt(out, value.entries.size)
                for ((key, entry) in value.entries) {
                    writeBytes(out, key.toByteArray(Charsets.UTF_8))
                    writeValue(out, entry, depth + 1)
                }
            }
            is RotValue.FunctionValue -> {
                out += TAG_STRING.toByte()
                writeBytes(out, value.functionName.toByteArray(Charsets.UTF_8))
            }
        }
    }

    private fun writeLong(
        out: MutableList<Byte>,
        value: Long,
    ) {
        for (shift in 56 downTo 0 step 8) out += (value ushr shift).toByte()
    }

    private fun writeInt(
        out: MutableList<Byte>,
        value: Int,
    ) {
        for (shift in 24 downTo 0 step 8) out += (value ushr shift).toByte()
    }

    private fun writeBytes(
        out: MutableList<Byte>,
        bytes: ByteArray,
    ) {
        writeInt(out, bytes.size)
        for (byte in bytes) out += byte
    }

    private class Reader(
        private val bytes: ByteArray,
    ) {
        var position: Int = 0
            private set
        private var failure: String = "unexpected end of packet"

        fun exhausted(): Boolean = position >= bytes.size

        fun error(): RotError = RotError("net.codec_invalid", failure)

        private fun fail(reason: String): Nothing? {
            failure = reason
            return null
        }

        private fun readByte(): Int? = if (position < bytes.size) bytes[position++].toInt() and 0xFF else fail("unexpected end of packet")

        private fun readLong(): Long? {
            var result = 0L
            repeat(8) {
                val byte = readByte() ?: return null
                result = (result shl 8) or byte.toLong()
            }
            return result
        }

        private fun readInt(): Int? {
            var result = 0
            repeat(4) {
                val byte = readByte() ?: return null
                result = (result shl 8) or byte
            }
            return result
        }

        private fun readBytes(): ByteArray? {
            val length = readInt() ?: return null
            if (length < 0 || length > MAX_ELEMENTS) return fail("invalid byte length $length")
            if (position + length > bytes.size) return fail("truncated bytes")
            val slice = bytes.copyOfRange(position, position + length)
            position += length
            return slice
        }

        fun readValue(depth: Int): RotValue? {
            if (depth > MAX_DEPTH) return fail("value nested too deeply")
            return when (val tag = readByte() ?: return null) {
                TAG_NULL -> RotValue.NullValue
                TAG_UNIT -> RotValue.UnitValue
                TAG_BOOL -> {
                    val byte = readByte() ?: return null
                    if (byte > 1) fail("invalid bool byte $byte") else RotValue.BoolValue(byte == 1)
                }
                TAG_INT -> readLong()?.let { RotValue.IntValue(it) }
                TAG_FLOAT -> readLong()?.let { RotValue.FloatValue(Double.fromBits(it)) }
                TAG_STRING -> readBytes()?.let { RotValue.StringValue(it.toString(Charsets.UTF_8)) }
                TAG_LIST -> readList(depth)
                TAG_MAP -> readMap(depth)
                else -> fail("unknown tag $tag")
            }
        }

        private fun readList(depth: Int): RotValue? {
            val count = readInt() ?: return null
            if (count < 0 || count > MAX_ELEMENTS) return fail("invalid list length $count")
            val values = mutableListOf<RotValue>()
            repeat(count) {
                values += readValue(depth + 1) ?: return null
            }
            return RotValue.ListValue(values)
        }

        private fun readMap(depth: Int): RotValue? {
            val count = readInt() ?: return null
            if (count < 0 || count > MAX_ELEMENTS) return fail("invalid map length $count")
            val entries = LinkedHashMap<String, RotValue>()
            repeat(count) {
                val keyBytes = readBytes() ?: return null
                val entry = readValue(depth + 1) ?: return null
                entries[keyBytes.toString(Charsets.UTF_8)] = entry
            }
            return RotValue.MapValue(entries)
        }
    }
}

/**
 * The multiplayer model. One instance per game instance; in tests several
 * [GameNet]s can be wired peer-to-peer through [outgoing]/[receive], or a
 * single instance simulates remote peers added with [addPeer] and the
 * local transport delivers their packets after simulated latency.
 */
@Suppress("TooManyFunctions") // session+rpc+replication+rollback facade, one model
public class GameNet(
    seed: Long = DEFAULT_SEED,
) {
    public var role: NetRole = NetRole.OFFLINE
        private set
    public var session: NetSession? = null
        private set
    public var localPeerId: Long = 0L
        private set
    public var currentTick: Long = 0L
        private set
    public var transport: NetTransportProfile = NetTransportProfile()
        private set

    private val peers: LinkedHashMap<Long, NetPeer> = LinkedHashMap()
    private val rpcs: LinkedHashMap<String, RpcDecl> = LinkedHashMap()
    private val replication: LinkedHashMap<String, ReplicationField> = LinkedHashMap()
    private val replicatedValues: LinkedHashMap<String, RotValue> = LinkedHashMap()
    private val lastSentToPeer: MutableMap<Long, MutableMap<String, RotValue>> = mutableMapOf()
    private val lastSentTick: MutableMap<String, Long> = mutableMapOf()
    private val entityOwners: MutableMap<Long, Long> = mutableMapOf()
    private val inFlight: MutableList<NetPacket> = mutableListOf()
    private val heldOrdered: MutableMap<Long, MutableMap<Long, NetPacket>> = mutableMapOf()
    private val nextExpectedOrdered: MutableMap<Long, Long> = mutableMapOf()
    private val lastSequencedSeen: MutableMap<Long, Long> = mutableMapOf()
    private val unacked: LinkedHashMap<Long, NetPacket> = LinkedHashMap()
    private val inbox: MutableList<NetMessage> = mutableListOf()
    private val samples: MutableMap<String, MutableList<Pair<Long, Double>>> = mutableMapOf()
    private val rollbackFrames: ArrayDeque<RollbackFrame> = ArrayDeque()
    private val resimulations: MutableList<ResimulationRequest> = mutableListOf()
    private val statsByPeer: MutableMap<Long, NetPeerStats> = mutableMapOf()
    private var nextPeerId: Long = 1L
    private var nextSequence: Long = 1L
    private val nextChannelSequence: MutableMap<NetChannel, Long> = mutableMapOf()
    private var rngState: Long = seed
    private val initialSeed: Long = seed

    /** True when hosting or joined (not offline single-player). */
    public val isOnline: Boolean
        get() = role != NetRole.OFFLINE

    public val isHost: Boolean
        get() = role == NetRole.HOST

    /** Starts hosting a session; the local peer becomes peer 1 (host). */
    public fun hostSession(
        name: String,
        localName: String,
        maxPlayers: Int = 8,
        tickRate: Int = 60,
        code: String = "",
        isPrivate: Boolean = false,
    ): RotOutcome<NetSession> {
        if (isOnline) return rotErr("net.already_online", "leave the current session before hosting")
        if (name.isBlank()) return rotErr(RotError.invalidArgument("session name", "must not be blank"))
        if (maxPlayers < 1) return rotErr(RotError.invalidArgument("maxPlayers", "must be at least 1"))
        if (tickRate < 1) return rotErr(RotError.invalidArgument("tickRate", "must be at least 1"))
        role = NetRole.HOST
        val created =
            NetSession(
                name = name,
                code = code.ifEmpty { generateCode(name) },
                maxPlayers = maxPlayers,
                tickRate = tickRate,
                startedTick = currentTick,
                isPrivate = isPrivate,
            )
        session = created
        localPeerId = allocatePeer(localName.ifBlank { "host" }, NetRole.HOST, isLocal = true)
        return rotOk(created)
    }

    /** Joins a session as a client; remote peers arrive via [addPeer]. */
    public fun joinSession(
        name: String,
        localName: String,
        code: String = "",
        tickRate: Int = 60,
    ): RotOutcome<NetSession> {
        if (isOnline) return rotErr("net.already_online", "leave the current session before joining")
        if (name.isBlank()) return rotErr(RotError.invalidArgument("session name", "must not be blank"))
        role = NetRole.CLIENT
        val created =
            NetSession(
                name = name,
                code = code,
                maxPlayers = 0,
                tickRate = tickRate.coerceAtLeast(1),
                startedTick = currentTick,
            )
        session = created
        localPeerId = allocatePeer(localName.ifBlank { "player" }, NetRole.CLIENT, isLocal = true)
        return rotOk(created)
    }

    /** Leaves the session, dropping peers and in-flight packets. */
    public fun leaveSession(): Boolean {
        if (!isOnline) return false
        role = NetRole.OFFLINE
        session = null
        localPeerId = 0L
        peers.clear()
        inFlight.clear()
        unacked.clear()
        heldOrdered.clear()
        nextExpectedOrdered.clear()
        lastSequencedSeen.clear()
        lastSentToPeer.clear()
        return true
    }

    /** Adds a remote peer (shell accepted a connection, or a test peer). */
    public fun addPeer(
        name: String,
        peerRole: NetRole = NetRole.CLIENT,
    ): RotOutcome<NetPeer> {
        val current = session ?: return rotErr("net.offline", "no session to add a peer to")
        if (current.maxPlayers > 0 && peers.size >= current.maxPlayers) {
            return rotErr(RotError.limitExceeded("session players", current.maxPlayers.toLong()))
        }
        if (name.isBlank()) return rotErr(RotError.invalidArgument("peer name", "must not be blank"))
        val id = allocatePeer(name, peerRole, isLocal = false)
        return rotOk(peers.getValue(id))
    }

    /** Removes a peer and its queued traffic; false when unknown/local. */
    public fun removePeer(peerId: Long): Boolean {
        if (peerId == localPeerId) return false
        if (peers.remove(peerId) == null) return false
        inFlight.removeAll { it.fromPeer == peerId || it.toPeer == peerId }
        heldOrdered.remove(peerId)
        lastSentToPeer.remove(peerId)
        return true
    }

    public fun peers(): List<NetPeer> = peers.values.toList()

    public fun peer(peerId: Long): NetPeer? = peers[peerId]

    public fun localPeer(): NetPeer? = peers[localPeerId]

    /** Marks a peer ready (lobby flow); false when unknown. */
    public fun setReady(
        peerId: Long,
        ready: Boolean,
    ): Boolean {
        val peer = peers[peerId] ?: return false
        peers[peerId] = peer.copy(ready = ready)
        return true
    }

    /** True when every peer (including local) is ready and someone is in. */
    public fun allReady(): Boolean = peers.isNotEmpty() && peers.values.all { it.ready }

    /** Sets simulated transport conditions (clamped to sane ranges). */
    public fun setTransport(profile: NetTransportProfile) {
        transport =
            profile.copy(
                latencyTicks = profile.latencyTicks.coerceAtLeast(0L),
                jitterTicks = profile.jitterTicks.coerceAtLeast(0L),
                lossRate = profile.lossRate.coerceIn(0.0, 1.0),
                retransmitAfterTicks = profile.retransmitAfterTicks.coerceAtLeast(1L),
                timeoutTicks = profile.timeoutTicks.coerceAtLeast(1L),
            )
    }

    /** Declares (or re-declares identically) a typed RPC. */
    public fun declareRpc(decl: RpcDecl): RotOutcome<RpcDecl> {
        if (decl.name.isBlank()) return rotErr(RotError.invalidArgument("rpc name", "must not be blank"))
        val existing = rpcs[decl.name]
        if (existing != null && existing != decl) {
            return rotErr(RotError.duplicate("rpc", decl.name))
        }
        rpcs[decl.name] = decl
        return rotOk(decl)
    }

    public fun rpcDecl(name: String): RpcDecl? = rpcs[name]

    public fun rpcDecls(): List<RpcDecl> = rpcs.values.toList()

    /**
     * Calls a declared RPC on [toPeer] (0 = broadcast). Arguments are
     * type-checked against the declaration and authority is enforced
     * before anything is queued; failures are typed results.
     */
    public fun callRpc(
        toPeer: Long,
        name: String,
        args: List<RotValue>,
    ): RotOutcome<Long> {
        val decl = rpcs[name] ?: return rotErr(RotError.notFound("rpc", name))
        if (!isOnline) return rotErr("net.offline", "cannot call RPC '$name' while offline")
        if (toPeer != 0L && toPeer !in peers) return rotErr(RotError.notFound("peer", toPeer.toString()))
        val authorityError = checkAuthority(decl.authority, entityId = -1L, what = "rpc '$name'")
        if (authorityError != null) return rotErr(authorityError)
        val checked = checkRotTypes(args, decl.parameterTypes, "rpc '$name'")
        if (checked is RotResult.Err) return rotErr(checked.error)
        val packet =
            enqueue(
                toPeer = toPeer,
                channel = decl.channel,
                kind = NetPacketKind.RPC,
                name = name,
                payload = RotValue.ListValue(args.map { RotValues.deepCopy(it) }),
            )
        return rotOk(packet.sequence)
    }

    /** Declares a replicated field; identical re-declaration is a no-op. */
    public fun declareReplication(field: ReplicationField): RotOutcome<ReplicationField> {
        if (field.entityKind.isBlank() || field.field.isBlank()) {
            return rotErr(RotError.invalidArgument("replication field", "kind and field must not be blank"))
        }
        if (field.intervalTicks < 1L) {
            return rotErr(RotError.invalidArgument("intervalTicks", "must be at least 1"))
        }
        val existing = replication[field.key]
        if (existing != null && existing != field) {
            return rotErr(RotError.duplicate("replicated field", field.key))
        }
        replication[field.key] = field
        return rotOk(field)
    }

    public fun replicationSchema(): List<ReplicationField> = replication.values.toList()

    /** Assigns entity ownership (for [NetAuthority.OWNER] fields/RPCs). */
    public fun setEntityOwner(
        entityId: Long,
        peerId: Long,
    ): RotOutcome<Unit> {
        if (peerId != 0L && peerId !in peers) return rotErr(RotError.notFound("peer", peerId.toString()))
        if (peerId == 0L) entityOwners.remove(entityId) else entityOwners[entityId] = peerId
        return rotOk(Unit)
    }

    public fun entityOwner(entityId: Long): Long = entityOwners[entityId] ?: 0L

    /**
     * Writes a replicated value for one entity instance. The storage key
     * is "kind#entityId.field"; the schema is looked up by kind+field, so
     * every entity of a kind shares the declaration. Type and authority
     * are enforced; the value joins the next delta to each peer.
     */
    public fun setReplicated(
        entityKind: String,
        entityId: Long,
        field: String,
        value: RotValue,
    ): RotOutcome<Unit> {
        val decl =
            replication["$entityKind.$field"]
                ?: return rotErr(RotError.notFound("replicated field", "$entityKind.$field"))
        val checked = checkRotTypes(listOf(value), listOf(decl.typeName), "field '${decl.key}'")
        if (checked is RotResult.Err) return rotErr(checked.error)
        val authorityError = checkAuthority(decl.authority, entityId, "field '${decl.key}'")
        if (authorityError != null) return rotErr(authorityError)
        replicatedValues[instanceKey(entityKind, entityId, field)] = RotValues.deepCopy(value)
        return rotOk(Unit)
    }

    /** Current replicated value (local or received), null when unset. */
    public fun replicatedValue(
        entityKind: String,
        entityId: Long,
        field: String,
    ): RotValue? = replicatedValues[instanceKey(entityKind, entityId, field)]?.let { RotValues.deepCopy(it) }

    /**
     * Builds the replication delta for [toPeer] and queues it as an
     * unreliable-sequenced packet (state supersedes itself). Returns the
     * delta map (instance key -> value); empty when nothing is due, in
     * which case no packet is queued.
     */
    public fun sendReplication(toPeer: Long): RotOutcome<Map<String, RotValue>> {
        if (!isOnline) return rotErr("net.offline", "cannot replicate while offline")
        if (toPeer !in peers) return rotErr(RotError.notFound("peer", toPeer.toString()))
        val delta = buildDelta(toPeer)
        if (delta.isEmpty()) return rotOk(delta)
        enqueue(
            toPeer = toPeer,
            channel = NetChannel.UNRELIABLE_SEQUENCED,
            kind = NetPacketKind.REPLICATION,
            name = "",
            payload = RotValue.MapValue(delta),
        )
        val sent = lastSentToPeer.getOrPut(toPeer) { mutableMapOf() }
        for ((key, value) in delta) {
            sent[key] = RotValues.deepCopy(value)
            lastSentTick[key] = currentTick
        }
        return rotOk(delta)
    }

    /** Sends replication deltas to every remote peer; returns peer count. */
    public fun broadcastReplication(): Int {
        var sent = 0
        for (peer in peers.values) {
            if (!peer.isLocal && sendReplication(peer.id) is RotResult.Ok) sent++
        }
        return sent
    }

    /**
     * Applies a received replication delta to the local replica store,
     * recording interpolation samples for numeric interpolated fields.
     * Unknown fields are ignored (schema may be newer than this build)
     * and counted in the return value's second component via [applyDelta].
     */
    public fun applyReplication(delta: Map<String, RotValue>): Int = applyDelta(delta, currentTick)

    /** Queues a named event to a peer (0 = broadcast) on [channel]. */
    public fun sendEvent(
        toPeer: Long,
        name: String,
        payload: RotValue,
        channel: NetChannel = NetChannel.RELIABLE_UNORDERED,
    ): RotOutcome<Long> {
        if (!isOnline) return rotErr("net.offline", "cannot send events while offline")
        if (name.isBlank()) return rotErr(RotError.invalidArgument("event name", "must not be blank"))
        if (toPeer != 0L && toPeer !in peers) return rotErr(RotError.notFound("peer", toPeer.toString()))
        val packet = enqueue(toPeer, channel, NetPacketKind.EVENT, name, RotValues.deepCopy(payload))
        return rotOk(packet.sequence)
    }

    /** Sends a ping; the pong updates the peer's RTT estimate on arrival. */
    public fun ping(peerId: Long): RotOutcome<Long> {
        if (peerId !in peers) return rotErr(RotError.notFound("peer", peerId.toString()))
        val packet =
            enqueue(
                peerId,
                NetChannel.UNRELIABLE,
                NetPacketKind.PING,
                "",
                RotValue.IntValue(currentTick),
            )
        return rotOk(packet.sequence)
    }

    /** Packets the shell should transmit (real transport integration). */
    public fun outgoing(): List<NetPacket> = inFlight.toList()

    /**
     * Feeds a packet received from a real transport. Ordering, duplicate
     * suppression, acks and inbox delivery behave exactly as with the
     * simulated transport in [advance].
     */
    public fun receive(packet: NetPacket) {
        deliver(packet, currentTick)
    }

    /**
     * Advances the simulated transport to [tick]: retransmits unacked
     * reliable packets, delivers due packets to the inbox (applying
     * replication and answering pings), and returns what was delivered.
     */
    public fun advance(tick: Long): List<NetMessage> {
        currentTick = maxOf(currentTick, tick)
        retransmitDue()
        val due = inFlight.filter { it.deliverTick <= currentTick }.sortedBy { it.sequence }
        inFlight.removeAll(due.toSet())
        val delivered = mutableListOf<NetMessage>()
        for (packet in due) {
            // Local loopback simulation delivers one copy to the inbox
            // (broadcast included) so a single script can prototype both
            // sides; a real transport fans out per peer instead.
            deliverTo(packet, delivered)
        }
        return delivered
    }

    /** Delivered messages waiting for the script, oldest first. */
    public fun inbox(): List<NetMessage> = inbox.toList()

    /** Removes and returns all inbox messages. */
    public fun drainInbox(): List<NetMessage> {
        val drained = inbox.toList()
        inbox.clear()
        return drained
    }

    /** Peers silent longer than the transport timeout at [tick]. */
    public fun timedOutPeers(tick: Long): List<Long> =
        peers.values
            .filter { !it.isLocal && tick - it.lastSeenTick > transport.timeoutTicks }
            .map { it.id }

    public fun stats(peerId: Long): NetPeerStats = statsByPeer[peerId] ?: NetPeerStats(peerId, 0, 0, 0, 0, 0, 0)

    public fun allStats(): List<NetPeerStats> = peers.keys.map { stats(it) }

    /**
     * Interpolated numeric value of a replicated field at fractional
     * [tick], from received samples; null when no samples exist. Outside
     * the sample range the nearest sample is returned (no extrapolation,
     * which keeps remote entities from overshooting on packet loss).
     */
    public fun interpolatedValue(
        entityKind: String,
        entityId: Long,
        field: String,
        tick: Double,
    ): Double? {
        val buffer = samples[instanceKey(entityKind, entityId, field)] ?: return null
        if (buffer.isEmpty()) return null
        if (tick <= buffer.first().first) return buffer.first().second
        if (tick >= buffer.last().first) return buffer.last().second
        for (index in 1 until buffer.size) {
            val (t1, v1) = buffer[index]
            if (tick <= t1) {
                val (t0, v0) = buffer[index - 1]
                if (t1 == t0) return v1
                val fraction = (tick - t0.toDouble()) / (t1 - t0).toDouble()
                return v0 + (v1 - v0) * fraction
            }
        }
        return buffer.last().second
    }

    // -- Rollback -------------------------------------------------------

    /**
     * Records one simulated tick: the inputs used (confirmed or
     * predicted) and the resulting state hash. The ring keeps the last
     * [ROLLBACK_WINDOW] frames; older ticks can no longer roll back.
     */
    public fun recordFrame(
        tick: Long,
        inputs: Map<Long, RotValue>,
        predictedPeers: Set<Long>,
        stateHash: String,
    ) {
        rollbackFrames.removeAll { it.tick == tick }
        rollbackFrames +=
            RollbackFrame(
                tick,
                inputs.mapValues { RotValues.deepCopy(it.value) },
                predictedPeers.toSet(),
                stateHash,
            )
        rollbackFrames.sortBy { it.tick }
        while (rollbackFrames.size > ROLLBACK_WINDOW) rollbackFrames.removeFirst()
    }

    /**
     * Confirms a remote peer's real input for [tick]. When it differs
     * from the prediction used, a [ResimulationRequest] is queued and
     * returned; matching predictions (the common case) return null.
     * Unknown ticks (outside the ring) are a typed error: the session
     * must resync from a full snapshot instead of rolling back.
     */
    public fun confirmInput(
        peerId: Long,
        tick: Long,
        input: RotValue,
    ): RotOutcome<ResimulationRequest?> {
        val index = rollbackFrames.indexOfFirst { it.tick == tick }
        if (index < 0) {
            return rotErr(
                RotError(
                    "net.rollback_window",
                    "tick $tick is outside the rollback window; resync required",
                    mapOf("tick" to RotValue.IntValue(tick)),
                ),
            )
        }
        val frame = rollbackFrames[index]
        val predicted = frame.inputs[peerId]
        val updatedInputs = frame.inputs + (peerId to RotValues.deepCopy(input))
        rollbackFrames[index] =
            frame.copy(
                inputs = updatedInputs,
                predictedPeers = frame.predictedPeers - peerId,
            )
        if (predicted == null || RotValues.deepEquals(predicted, input)) return rotOk(null)
        val request =
            ResimulationRequest(
                fromTick = tick,
                toTick = rollbackFrames.last().tick,
                peerId = peerId,
                predicted = RotValues.deepCopy(predicted),
                confirmed = RotValues.deepCopy(input),
            )
        resimulations += request
        return rotOk(request)
    }

    /** Queued resimulation requests, oldest first (drained by the shell). */
    public fun pendingResimulations(): List<ResimulationRequest> = resimulations.toList()

    public fun drainResimulations(): List<ResimulationRequest> {
        val drained = resimulations.toList()
        resimulations.clear()
        return drained
    }

    public fun rollbackFrame(tick: Long): RollbackFrame? = rollbackFrames.firstOrNull { it.tick == tick }

    /** Oldest tick still inside the rollback window, or -1 when empty. */
    public fun rollbackWindowStart(): Long = rollbackFrames.firstOrNull()?.tick ?: -1L

    /**
     * Predicts a peer's next input by repeating its last confirmed one —
     * the standard rollback prediction for movement-style inputs.
     */
    public fun predictInput(peerId: Long): RotValue? {
        for (frame in rollbackFrames.asReversed()) {
            if (peerId !in frame.predictedPeers) {
                frame.inputs[peerId]?.let { return RotValues.deepCopy(it) }
            }
        }
        return rollbackFrames
            .lastOrNull()
            ?.inputs
            ?.get(peerId)
            ?.let { RotValues.deepCopy(it) }
    }

    // -- Lifecycle ------------------------------------------------------

    public fun snapshot(): GameNetSnapshot =
        GameNetSnapshot(
            role = role,
            session = session,
            localPeerId = localPeerId,
            peers = peers.values.toList(),
            rpcs = rpcs.values.toList(),
            replication = replication.values.toList(),
            replicatedValues = replicatedValues.mapValues { RotValues.deepCopy(it.value) },
            entityOwners = entityOwners.toMap(),
            nextPeerId = nextPeerId,
            nextSequence = nextSequence,
            transport = transport,
            currentTick = currentTick,
        )

    public fun restore(snapshot: GameNetSnapshot) {
        role = snapshot.role
        session = snapshot.session
        localPeerId = snapshot.localPeerId
        peers.clear()
        snapshot.peers.forEach { peers[it.id] = it }
        rpcs.clear()
        snapshot.rpcs.forEach { rpcs[it.name] = it }
        replication.clear()
        snapshot.replication.forEach { replication[it.key] = it }
        replicatedValues.clear()
        snapshot.replicatedValues.forEach { (key, value) -> replicatedValues[key] = RotValues.deepCopy(value) }
        entityOwners.clear()
        entityOwners.putAll(snapshot.entityOwners)
        nextPeerId = snapshot.nextPeerId
        nextSequence = snapshot.nextSequence
        transport = snapshot.transport
        currentTick = snapshot.currentTick
        inFlight.clear()
        unacked.clear()
        inbox.clear()
        heldOrdered.clear()
        lastSentToPeer.clear()
        samples.clear()
        rollbackFrames.clear()
        resimulations.clear()
    }

    public fun reset() {
        role = NetRole.OFFLINE
        session = null
        localPeerId = 0L
        currentTick = 0L
        transport = NetTransportProfile()
        peers.clear()
        rpcs.clear()
        replication.clear()
        replicatedValues.clear()
        lastSentToPeer.clear()
        lastSentTick.clear()
        entityOwners.clear()
        inFlight.clear()
        heldOrdered.clear()
        nextExpectedOrdered.clear()
        lastSequencedSeen.clear()
        unacked.clear()
        inbox.clear()
        samples.clear()
        rollbackFrames.clear()
        resimulations.clear()
        statsByPeer.clear()
        nextPeerId = 1L
        nextSequence = 1L
        nextChannelSequence.clear()
        rngState = initialSeed
    }

    /** Canonical summary folded into `RotGameHost.stateHash`. */
    public fun hashSummary(): String =
        buildString {
            append("net:").append(role).append(':').append(localPeerId)
            append(':').append(session?.name ?: "")
            for (peer in peers.values.sortedBy { it.id }) {
                append(";p")
                    .append(peer.id)
                    .append(',')
                    .append(peer.name)
                    .append(',')
                    .append(peer.ready)
            }
            for (key in replicatedValues.keys.sorted()) {
                append(";r").append(key).append('=').append(RotValues.render(replicatedValues.getValue(key)))
            }
        }

    // -- Internals ------------------------------------------------------

    private fun allocatePeer(
        name: String,
        peerRole: NetRole,
        isLocal: Boolean,
    ): Long {
        val id = nextPeerId++
        peers[id] =
            NetPeer(
                id = id,
                name = name,
                role = peerRole,
                isLocal = isLocal,
                connectedTick = currentTick,
            )
        return id
    }

    private fun generateCode(name: String): String {
        var hash = 0L
        for (char in name) hash = hash * 31 + char.code
        val alphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        val builder = StringBuilder()
        var state = hash xor (currentTick * -7046029254386353131L)
        repeat(6) {
            state = state * -4658895280553007687L + 1
            builder.append(alphabet[((state ushr 33) % alphabet.length).toInt()])
        }
        return builder.toString()
    }

    private fun checkAuthority(
        authority: NetAuthority,
        entityId: Long,
        what: String,
    ): RotError? =
        when (authority) {
            NetAuthority.ANY -> null
            NetAuthority.HOST ->
                if (isHost) {
                    null
                } else {
                    RotError(
                        "net.authority",
                        "$what is host-authoritative; this peer is $role",
                        mapOf("authority" to RotValue.StringValue("host")),
                    )
                }
            NetAuthority.OWNER -> {
                val owner = entityOwners[entityId] ?: 0L
                if (owner == localPeerId || isHost) {
                    null
                } else {
                    RotError(
                        "net.authority",
                        "$what belongs to peer $owner, not $localPeerId",
                        mapOf("owner" to RotValue.IntValue(owner)),
                    )
                }
            }
        }

    private fun instanceKey(
        entityKind: String,
        entityId: Long,
        field: String,
    ): String = "$entityKind#$entityId.$field"

    private fun buildDelta(toPeer: Long): Map<String, RotValue> {
        val sent = lastSentToPeer[toPeer] ?: emptyMap()
        val delta = LinkedHashMap<String, RotValue>()
        for ((key, value) in replicatedValues) {
            val decl = declForInstanceKey(key) ?: continue
            val due =
                when (decl.mode) {
                    ReplicationMode.EVERY_TICK -> true
                    ReplicationMode.ON_CHANGE -> {
                        val previous = sent[key]
                        previous == null || !RotValues.deepEquals(previous, value)
                    }
                    ReplicationMode.INTERVAL -> {
                        val last = lastSentTick[key]
                        (last == null || currentTick - last >= decl.intervalTicks) &&
                            (sent[key] == null || !RotValues.deepEquals(sent.getValue(key), value))
                    }
                }
            if (due) delta[key] = RotValues.deepCopy(value)
        }
        return delta
    }

    private fun declForInstanceKey(key: String): ReplicationField? {
        val hash = key.indexOf('#')
        val dot = key.lastIndexOf('.')
        if (hash <= 0 || dot <= hash) return null
        val kind = key.substring(0, hash)
        val field = key.substring(dot + 1)
        return replication["$kind.$field"]
    }

    private fun applyDelta(
        delta: Map<String, RotValue>,
        tick: Long,
    ): Int {
        var ignored = 0
        for ((key, value) in delta) {
            val decl = declForInstanceKey(key)
            if (decl == null) {
                ignored++
                continue
            }
            replicatedValues[key] = RotValues.deepCopy(value)
            if (decl.interpolate) {
                val numeric = RotValues.asDouble(value)
                if (numeric != null) {
                    val buffer = samples.getOrPut(key) { mutableListOf() }
                    buffer.removeAll { it.first == tick }
                    buffer += tick to numeric
                    buffer.sortBy { it.first }
                    while (buffer.size > MAX_SAMPLES) buffer.removeAt(0)
                }
            }
        }
        return ignored
    }

    private fun nextRandom(): Double {
        rngState += -7046029254386353131L
        var z = rngState
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        val bits = z xor (z ushr 31)
        return (bits ushr 11).toDouble() / (1L shl 53).toDouble()
    }

    private fun enqueue(
        toPeer: Long,
        channel: NetChannel,
        kind: NetPacketKind,
        name: String,
        payload: RotValue,
    ): NetPacket {
        val jitter =
            if (transport.jitterTicks > 0) {
                (nextRandom() * (transport.jitterTicks + 1)).toLong()
            } else {
                0L
            }
        val lost = transport.lossRate > 0.0 && nextRandom() < transport.lossRate
        val packet =
            NetPacket(
                sequence = nextSequence++,
                fromPeer = localPeerId,
                toPeer = toPeer,
                channel = channel,
                kind = kind,
                name = name,
                payload = payload,
                sentTick = currentTick,
                deliverTick = currentTick + transport.latencyTicks + jitter,
                byteSize = NetCodec.encodedSize(payload) + HEADER_BYTES,
                channelSequence = nextChannelSequence.merge(channel, 1L) { a, b -> a + b } ?: 1L,
            )
        bumpStats(localPeerId) { it.copy(packetsSent = it.packetsSent + 1, bytesSent = it.bytesSent + packet.byteSize) }
        if (lost && !channel.reliable) {
            bumpStats(localPeerId) { it.copy(packetsDropped = it.packetsDropped + 1) }
            return packet
        }
        if (channel.reliable) unacked[packet.sequence] = packet
        if (!lost) inFlight += packet
        return packet
    }

    private fun retransmitDue() {
        val due =
            unacked.values.filter {
                currentTick - it.sentTick >= transport.retransmitAfterTicks &&
                    inFlight.none { queued -> queued.sequence == it.sequence }
            }
        for (packet in due) {
            val resent =
                packet.copy(
                    sentTick = currentTick,
                    deliverTick = currentTick + transport.latencyTicks,
                    retransmissions = packet.retransmissions + 1,
                )
            unacked[packet.sequence] = resent
            inFlight += resent
            bumpStats(localPeerId) { it.copy(retransmissions = it.retransmissions + 1) }
        }
    }

    private fun deliver(
        packet: NetPacket,
        tick: Long,
    ) {
        val delivered = mutableListOf<NetMessage>()
        deliverTo(packet, delivered, tick)
    }

    private fun deliverTo(
        packet: NetPacket,
        delivered: MutableList<NetMessage>,
        tick: Long = currentTick,
    ) {
        // Local simulation: packets addressed to a remote peer are looped
        // back as if that peer received them and (for control kinds)
        // answered; script-visible messages are those addressed to local
        // or broadcast, plus RPC/event traffic the host peer must run.
        if (handleControl(packet, tick)) return
        if (packet.channel == NetChannel.UNRELIABLE_SEQUENCED) {
            val last = lastSequencedSeen[packet.fromPeer] ?: 0L
            if (packet.channelSequence <= last) return
            lastSequencedSeen[packet.fromPeer] = packet.channelSequence
        }
        if (packet.channel == NetChannel.RELIABLE_ORDERED) {
            val expected = nextExpectedOrdered[packet.fromPeer] ?: 1L
            if (packet.channelSequence > expected) {
                heldOrdered.getOrPut(packet.fromPeer) { mutableMapOf() }[packet.channelSequence] = packet
                return
            }
            if (packet.channelSequence < expected) return
            nextExpectedOrdered[packet.fromPeer] = packet.channelSequence + 1
        }
        accept(packet, delivered, tick)
        if (packet.channel.reliable) {
            if (packet.toPeer == 0L) {
                unacked.remove(packet.sequence)
            } else {
                enqueueControl(packet.toPeer, NetPacketKind.ACK, RotValue.IntValue(packet.sequence), tick)
            }
        }
        if (packet.channel == NetChannel.RELIABLE_ORDERED) {
            val held = heldOrdered[packet.fromPeer] ?: return
            var next = nextExpectedOrdered[packet.fromPeer] ?: return
            while (held.containsKey(next)) {
                val packetNext = held.remove(next) ?: break
                nextExpectedOrdered[packet.fromPeer] = next + 1
                accept(packetNext, delivered, tick)
                if (packetNext.toPeer == 0L) {
                    unacked.remove(packetNext.sequence)
                } else {
                    enqueueControl(packetNext.toPeer, NetPacketKind.ACK, RotValue.IntValue(packetNext.sequence), tick)
                }
                next++
            }
        }
    }

    /** Acks and ping/pong; true when the packet was fully handled. */
    private fun handleControl(
        packet: NetPacket,
        tick: Long,
    ): Boolean {
        when (packet.kind) {
            NetPacketKind.ACK -> {
                val acked = (packet.payload as? RotValue.IntValue)?.value ?: -1L
                unacked.remove(acked)
            }
            NetPacketKind.PING -> enqueueControl(packet.toPeer, NetPacketKind.PONG, packet.payload, tick)
            NetPacketKind.PONG -> {
                val sentAt = (packet.payload as? RotValue.IntValue)?.value ?: tick
                val peer = peers[packet.fromPeer] ?: return true
                val sample = (tick - sentAt).toDouble().coerceAtLeast(0.0)
                val smoothed = if (peer.rttTicks == 0.0) sample else peer.rttTicks * 0.8 + sample * 0.2
                peers[packet.fromPeer] = peer.copy(rttTicks = smoothed, lastSeenTick = tick)
            }
            else -> return false
        }
        return true
    }

    private fun accept(
        packet: NetPacket,
        delivered: MutableList<NetMessage>,
        tick: Long,
    ) {
        peers[packet.fromPeer]?.let { peers[packet.fromPeer] = it.copy(lastSeenTick = tick) }
        bumpStats(packet.fromPeer) {
            it.copy(packetsReceived = it.packetsReceived + 1, bytesReceived = it.bytesReceived + packet.byteSize)
        }
        if (packet.kind == NetPacketKind.REPLICATION) {
            val delta = (packet.payload as? RotValue.MapValue)?.entries ?: emptyMap()
            applyDelta(delta, tick)
        }
        val message =
            NetMessage(
                fromPeer = packet.fromPeer,
                kind = packet.kind,
                name = packet.name,
                payload = RotValues.deepCopy(packet.payload),
                sentTick = packet.sentTick,
                deliveredTick = tick,
                channel = packet.channel,
            )
        inbox += message
        delivered += message
    }

    private fun enqueueControl(
        toPeer: Long,
        kind: NetPacketKind,
        payload: RotValue,
        tick: Long,
    ) {
        // Control answers travel back through the same simulated latency;
        // when the "remote" peer is simulated locally they still exercise
        // the ack/RTT paths exactly as a real transport would.
        inFlight +=
            NetPacket(
                sequence = nextSequence++,
                fromPeer = toPeer,
                toPeer = localPeerId,
                channel = NetChannel.UNRELIABLE,
                kind = kind,
                name = "",
                payload = payload,
                sentTick = tick,
                deliverTick = tick + transport.latencyTicks,
                byteSize = NetCodec.encodedSize(payload) + HEADER_BYTES,
            )
    }

    private fun bumpStats(
        peerId: Long,
        update: (NetPeerStats) -> NetPeerStats,
    ) {
        val current = statsByPeer[peerId] ?: NetPeerStats(peerId, 0, 0, 0, 0, 0, 0)
        statsByPeer[peerId] = update(current)
    }

    public companion object {
        public const val DEFAULT_SEED: Long = 0x4E4554L
        public const val ROLLBACK_WINDOW: Int = 128
        private const val HEADER_BYTES: Int = 16
        private const val MAX_SAMPLES: Int = 64

        /** Absolute difference helper kept for interpolation tests/tools. */
        public fun tickDistance(
            a: Long,
            b: Long,
        ): Long = abs(a - b)
    }
}
