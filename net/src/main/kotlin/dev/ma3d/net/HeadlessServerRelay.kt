package dev.ma3d.net

import kotlin.math.abs
import kotlin.math.max

// Headless dedicated server, relay, P2P session setup and input redundancy.
//
// Multiplayer is first-class next to single-player, with two topologies the
// design settled on: a self-hostable dedicated server (authoritative tick,
// delta snapshots against per-client acked baselines) and peer-to-peer with
// a relay fallback when NAT traversal fails. Everything here is a state
// machine over injected ticks/time; sockets live in UdpSocketTransport and
// reliability in ReliableUdpEndpoint, so a whole match — joins, inputs,
// timeouts, host migration — replays deterministically in tests.

public data class DedicatedServerConfig(
    public val maxClients: Int = 32,
    public val tickRateHz: Int = 60,
    public val snapshotEveryTicks: Int = 3,
    public val clientTimeoutTicks: Long = 600L,
    public val maxInputsPerTickPerClient: Int = 4,
    public val maxBaselineAgeTicks: Long = 180L,
    public val inputFutureWindowTicks: Long = 8L,
) {
    init {
        require(maxClients > 0) { "maxClients must be positive" }
        require(tickRateHz > 0) { "tickRateHz must be positive" }
        require(snapshotEveryTicks > 0) { "snapshotEveryTicks must be positive" }
        require(clientTimeoutTicks > 0L) { "clientTimeoutTicks must be positive" }
    }

    public val tickDurationMs: Double get() = 1000.0 / tickRateHz
}

public enum class ClientState { CONNECTING, ACTIVE, TIMED_OUT, DISCONNECTED }

public data class ServerClientInfo(
    public val clientId: Int,
    public val name: String,
    public val state: ClientState,
    public val joinedTick: Long,
    public val lastInputTick: Long,
    public val lastAckedSnapshotTick: Long,
    public val inputsAccepted: Long,
    public val inputsRejected: Long,
)

/** Snapshot bytes for one client: full, or delta against its acked baseline. */
public class ClientSnapshotPacket(
    public val clientId: Int,
    public val tick: Long,
    public val baselineTick: Long,
    public val isFull: Boolean,
    public val payload: ByteArray,
)

public data class ServerTickReport(
    public val tick: Long,
    public val inputsApplied: Int,
    public val snapshotsSent: Int,
    public val snapshotBytes: Int,
    public val timedOutClients: List<Int>,
    public val activeClients: Int,
)

/**
 * Authoritative headless server core.
 *
 * The game supplies [simulate]: given the tick and the latest input frame of
 * every active client, advance the world and return its snapshot. The server
 * owns everything around it — client lifecycle, input validation and rate
 * limiting, snapshot cadence, per-client delta baselines with ack tracking,
 * timeouts — and never touches rendering, audio or wall time. The same class
 * runs a LAN host, a rented dedicated server and the in-process
 * single-player "server" so gameplay code has exactly one path.
 */
public class DedicatedServer(
    public val config: DedicatedServerConfig = DedicatedServerConfig(),
    private val simulate: (tick: Long, inputsByClient: Map<Int, InputFrame>) -> WorldSnapshot,
) {
    private class Client(
        val id: Int,
        val name: String,
        val joinedTick: Long,
    ) {
        var state: ClientState = ClientState.CONNECTING
        var lastSeenTick: Long = joinedTick
        var lastInputTick: Long = -1L
        var lastAckedSnapshotTick: Long = -1L
        var inputsAccepted: Long = 0L
        var inputsRejected: Long = 0L
        var inputsThisTick: Int = 0
        var latestInput: InputFrame? = null
    }

    private val clients: LinkedHashMap<Int, Client> = LinkedHashMap()
    private var nextClientId: Int = 1
    private val snapshotHistory: LinkedHashMap<Long, WorldSnapshot> = LinkedHashMap()
    private val pendingSnapshots: MutableList<ClientSnapshotPacket> = mutableListOf()

    public var tick: Long = 0L
        private set

    public var latestSnapshot: WorldSnapshot? = null
        private set

    public var totalSnapshotBytes: Long = 0L
        private set

    public val clientCount: Int get() = clients.values.count { it.state == ClientState.ACTIVE }

    /** Admits a client; returns its id, or -1 when the server is full. */
    public fun connect(name: String): Int {
        require(name.isNotBlank()) { "client name must not be blank" }
        if (clients.values.count { it.state != ClientState.DISCONNECTED } >= config.maxClients) {
            return -1
        }
        val id = nextClientId++
        val client = Client(id, name, tick)
        client.state = ClientState.ACTIVE
        clients[id] = client
        return id
    }

    public fun disconnect(clientId: Int): Boolean {
        val client = clients[clientId] ?: return false
        if (client.state == ClientState.DISCONNECTED) return false
        client.state = ClientState.DISCONNECTED
        client.latestInput = null
        return true
    }

    public fun clientInfo(clientId: Int): ServerClientInfo? =
        clients[clientId]?.let { client ->
            ServerClientInfo(
                clientId = client.id,
                name = client.name,
                state = client.state,
                joinedTick = client.joinedTick,
                lastInputTick = client.lastInputTick,
                lastAckedSnapshotTick = client.lastAckedSnapshotTick,
                inputsAccepted = client.inputsAccepted,
                inputsRejected = client.inputsRejected,
            )
        }

    public fun clients(): List<ServerClientInfo> = clients.keys.mapNotNull { clientInfo(it) }

    /**
     * Offers one input frame. Rejected (returns false) when the client is
     * unknown/inactive, the frame is from too far in the future, it is not
     * newer than the last accepted frame, or the per-tick rate limit trips.
     * Redundant older frames inside a redundancy packet are expected and
     * simply ignored by the newer-than check.
     */
    public fun offerInput(
        clientId: Int,
        frame: InputFrame,
    ): Boolean {
        val client = clients[clientId]
        if (client == null || client.state != ClientState.ACTIVE) return false
        client.lastSeenTick = tick
        val tooFuture = frame.tick > tick + config.inputFutureWindowTicks
        val notNewer = frame.tick <= client.lastInputTick
        val rateLimited = client.inputsThisTick >= config.maxInputsPerTickPerClient
        if (tooFuture || notNewer || rateLimited) {
            client.inputsRejected++
            return false
        }
        client.inputsThisTick++
        client.inputsAccepted++
        client.lastInputTick = frame.tick
        client.latestInput = frame
        return true
    }

    /** Client acknowledges applying snapshot [snapshotTick]; moves its baseline. */
    public fun acknowledgeSnapshot(
        clientId: Int,
        snapshotTick: Long,
    ): Boolean {
        val client = clients[clientId] ?: return false
        if (snapshotTick !in snapshotHistory) return false
        if (snapshotTick < client.lastAckedSnapshotTick) return false
        client.lastAckedSnapshotTick = snapshotTick
        client.lastSeenTick = tick
        return true
    }

    /** Client reports a desync: force a full snapshot next cadence. */
    public fun requestFullSnapshot(clientId: Int) {
        clients[clientId]?.lastAckedSnapshotTick = -1L
    }

    /**
     * Advances the authoritative simulation one tick: applies latest inputs,
     * times out silent clients, and on snapshot cadence builds per-client
     * full/delta packets retrievable with [drainSnapshots].
     */
    public fun advanceTick(): ServerTickReport {
        tick++
        val timedOut = mutableListOf<Int>()
        for (client in clients.values) {
            client.inputsThisTick = 0
            if (client.state == ClientState.ACTIVE &&
                tick - client.lastSeenTick > config.clientTimeoutTicks
            ) {
                client.state = ClientState.TIMED_OUT
                client.latestInput = null
                timedOut.add(client.id)
            }
        }
        val inputs =
            clients.values
                .filter { it.state == ClientState.ACTIVE && it.latestInput != null }
                .associate { it.id to it.latestInput!! }
        val snapshot = simulate(tick, inputs)
        latestSnapshot = snapshot
        snapshotHistory[tick] = snapshot
        while (snapshotHistory.size > HISTORY_CAPACITY) {
            snapshotHistory.remove(snapshotHistory.keys.first())
        }
        var snapshotsSent = 0
        var snapshotBytes = 0
        if (tick % config.snapshotEveryTicks == 0L) {
            for (client in clients.values) {
                if (client.state != ClientState.ACTIVE) continue
                val packet = buildSnapshotPacket(client, snapshot)
                pendingSnapshots.add(packet)
                snapshotsSent++
                snapshotBytes += packet.payload.size
            }
            totalSnapshotBytes += snapshotBytes
        }
        return ServerTickReport(
            tick = tick,
            inputsApplied = inputs.size,
            snapshotsSent = snapshotsSent,
            snapshotBytes = snapshotBytes,
            timedOutClients = timedOut,
            activeClients = clientCount,
        )
    }

    private fun buildSnapshotPacket(
        client: Client,
        snapshot: WorldSnapshot,
    ): ClientSnapshotPacket {
        val baselineTick = client.lastAckedSnapshotTick
        val baseline = snapshotHistory[baselineTick]
        return if (baseline != null && tick - baselineTick <= config.maxBaselineAgeTicks) {
            val delta = SnapshotCodec.diff(baseline, snapshot)
            ClientSnapshotPacket(
                clientId = client.id,
                tick = tick,
                baselineTick = baselineTick,
                isFull = false,
                payload = BinarySnapshotCodec.encodeDelta(delta),
            )
        } else {
            ClientSnapshotPacket(
                clientId = client.id,
                tick = tick,
                baselineTick = -1L,
                isFull = true,
                payload = BinarySnapshotCodec.encodeFull(snapshot),
            )
        }
    }

    public fun drainSnapshots(): List<ClientSnapshotPacket> {
        val drained = pendingSnapshots.toList()
        pendingSnapshots.clear()
        return drained
    }

    public fun snapshotAt(tick: Long): WorldSnapshot? = snapshotHistory[tick]

    /** Mean snapshot bytes per second across active clients, for budgets. */
    public fun snapshotKilobitsPerSecond(): Double {
        if (tick == 0L) return 0.0
        val seconds = tick.toDouble() / config.tickRateHz
        return totalSnapshotBytes.toDouble() * 8.0 / seconds / 1000.0
    }

    private companion object {
        const val HISTORY_CAPACITY: Int = 512
    }
}

/**
 * Input redundancy: each packet carries the newest frame plus the previous
 * [redundancy] frames, so a single lost datagram does not stall the server
 * waiting for a retransmit. Encoding reuses the bit writer; frames decode in
 * ascending tick order and the server's newer-than rule dedupes them.
 */
public object InputRedundancyCodec {
    public fun encode(frames: List<InputFrame>): ByteArray {
        require(frames.isNotEmpty()) { "redundancy packet needs at least one frame" }
        val sorted = frames.sortedBy { it.tick }
        val writer = BitWriter()
        writer.writeVarUInt(sorted.size.toLong())
        var previousTick = 0L
        for (frame in sorted) {
            writer.writeVarUInt(frame.tick - previousTick)
            previousTick = frame.tick
            writer.writeQuantized(frame.moveX, -1f, 1f, 10)
            writer.writeQuantized(frame.moveZ, -1f, 1f, 10)
            writer.writeQuantized(frame.yawRadians, -3.1415927f, 3.1415927f, 12)
            writer.writeBoolean(frame.jump)
            writer.writeVarUInt(frame.buttons.toLong())
        }
        return writer.toByteArray()
    }

    public fun decode(bytes: ByteArray): List<InputFrame> {
        val reader = BitReader(bytes)
        val count = reader.readVarUInt().toInt()
        require(count in 1..64) { "implausible redundancy frame count $count" }
        val frames = mutableListOf<InputFrame>()
        var tick = 0L
        repeat(count) {
            tick += reader.readVarUInt()
            frames.add(
                InputFrame(
                    tick = tick,
                    moveX = reader.readQuantized(-1f, 1f, 10),
                    moveZ = reader.readQuantized(-1f, 1f, 10),
                    yawRadians = reader.readQuantized(-3.1415927f, 3.1415927f, 12),
                    jump = reader.readBoolean(),
                    buttons = reader.readVarUInt().toInt(),
                ),
            )
        }
        return frames
    }
}

/** Client-side buffer that builds redundancy packets from recent inputs. */
public class InputRedundancyBuffer(
    public val redundancy: Int = 3,
) {
    init {
        require(redundancy >= 0) { "redundancy must not be negative" }
    }

    private val recent: ArrayDeque<InputFrame> = ArrayDeque()

    public fun record(frame: InputFrame) {
        if (recent.lastOrNull()?.tick == frame.tick) {
            recent.removeLast()
        }
        recent.addLast(frame)
        while (recent.size > redundancy + 1) recent.removeFirst()
    }

    public fun packet(): ByteArray {
        check(recent.isNotEmpty()) { "no inputs recorded yet" }
        return InputRedundancyCodec.encode(recent.toList())
    }

    public fun frames(): List<InputFrame> = recent.toList()

    public fun clear() {
        recent.clear()
    }
}

/**
 * Relay server for P2P sessions behind symmetric NAT: peers join a room and
 * the relay forwards datagrams between room members under a per-peer byte
 * quota, so a relayed session degrades predictably instead of saturating.
 * Forwarding decisions are pure; the socket layer transmits the result.
 */
public class RelayServer(
    public val maxPeersPerRoom: Int = 8,
    public val quotaBytesPerSecond: Double = 256_000.0,
) {
    init {
        require(maxPeersPerRoom > 0) { "maxPeersPerRoom must be positive" }
        require(quotaBytesPerSecond > 0.0) { "quota must be positive" }
    }

    public data class Forward(
        public val fromPeer: Int,
        public val toPeer: Int,
        public val payload: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Forward &&
                fromPeer == other.fromPeer &&
                toPeer == other.toPeer &&
                payload.contentEquals(other.payload)

        override fun hashCode(): Int = 31 * (31 * fromPeer + toPeer) + payload.contentHashCode()
    }

    private class Peer(
        val id: Int,
        val room: String,
    ) {
        var tokens: Double = 0.0
        var lastRefillMs: Double = -1.0
        var forwardedBytes: Long = 0L
        var droppedByQuota: Long = 0L
    }

    private val peers: LinkedHashMap<Int, Peer> = LinkedHashMap()
    private var nextPeerId: Int = 1

    public val peerCount: Int get() = peers.size

    public fun roomSize(room: String): Int = peers.values.count { it.room == room }

    public fun rooms(): List<String> =
        peers.values
            .map { it.room }
            .distinct()
            .sorted()

    /** Joins [room]; returns the peer id, or -1 when the room is full. */
    public fun join(room: String): Int {
        require(room.isNotBlank()) { "room must not be blank" }
        if (roomSize(room) >= maxPeersPerRoom) return -1
        val id = nextPeerId++
        peers[id] = Peer(id, room)
        return id
    }

    public fun leave(peerId: Int): Boolean = peers.remove(peerId) != null

    public fun peersInRoom(room: String): List<Int> =
        peers.values
            .filter { it.room == room }
            .map { it.id }
            .sorted()

    /**
     * Forwards [payload] from [fromPeer] to [toPeer] (or broadcasts to the
     * room when [toPeer] is -1), subject to the sender's token quota at
     * [nowMs]. Returns the forwards to transmit; empty when dropped.
     */
    public fun forward(
        fromPeer: Int,
        toPeer: Int,
        payload: ByteArray,
        nowMs: Double,
    ): List<Forward> {
        val sender = peers[fromPeer] ?: return emptyList()
        refill(sender, nowMs)
        val recipients =
            if (toPeer == -1) {
                peersInRoom(sender.room).filter { it != fromPeer }
            } else {
                val target = peers[toPeer] ?: return emptyList()
                if (target.room != sender.room || toPeer == fromPeer) return emptyList()
                listOf(toPeer)
            }
        val cost = payload.size.toDouble() * max(1, recipients.size)
        if (sender.tokens < cost) {
            sender.droppedByQuota++
            return emptyList()
        }
        sender.tokens -= cost
        sender.forwardedBytes += payload.size.toLong() * recipients.size
        return recipients.map { Forward(fromPeer, it, payload) }
    }

    private fun refill(
        peer: Peer,
        nowMs: Double,
    ) {
        if (peer.lastRefillMs < 0.0) {
            peer.tokens = quotaBytesPerSecond
            peer.lastRefillMs = nowMs
            return
        }
        val elapsedSeconds = max(0.0, nowMs - peer.lastRefillMs) / 1000.0
        peer.tokens = minOf(quotaBytesPerSecond, peer.tokens + elapsedSeconds * quotaBytesPerSecond)
        peer.lastRefillMs = nowMs
    }

    public fun forwardedBytes(peerId: Int): Long = peers[peerId]?.forwardedBytes ?: 0L

    public fun droppedByQuota(peerId: Int): Long = peers[peerId]?.droppedByQuota ?: 0L
}

public enum class CandidateKind { HOST, SERVER_REFLEXIVE, RELAY }

public data class IceCandidate(
    public val kind: CandidateKind,
    public val address: String,
    public val port: Int,
    public val priority: Int,
) {
    init {
        require(address.isNotBlank()) { "candidate address must not be blank" }
        require(port in 1..65535) { "candidate port out of range: $port" }
    }

    public companion object {
        /** RFC 8445-style priority: host > reflexive > relay, then local preference. */
        public fun of(
            kind: CandidateKind,
            address: String,
            port: Int,
            localPreference: Int = 65535,
        ): IceCandidate {
            val typePreference =
                when (kind) {
                    CandidateKind.HOST -> 126
                    CandidateKind.SERVER_REFLEXIVE -> 100
                    CandidateKind.RELAY -> 0
                }
            val priority = (typePreference shl 24) or (localPreference.coerceIn(0, 65535) shl 8) or 255
            return IceCandidate(kind, address, port, priority)
        }
    }
}

public enum class IceState { GATHERING, CHECKING, CONNECTED, RELAYED, FAILED }

/**
 * ICE-lite connectivity establishment for P2P: candidate pairs are checked
 * in priority order, the first pair both sides confirm wins, and relay is
 * the explicit fallback rather than a silent failure. Deterministic: given
 * the same check outcomes every peer selects the same pair.
 */
public class IceLiteSession(
    public val isControlling: Boolean,
) {
    private val localCandidates: MutableList<IceCandidate> = mutableListOf()
    private val remoteCandidates: MutableList<IceCandidate> = mutableListOf()
    private val checkResults: MutableMap<Pair<IceCandidate, IceCandidate>, Boolean> = mutableMapOf()

    public var state: IceState = IceState.GATHERING
        private set

    public var selectedPair: Pair<IceCandidate, IceCandidate>? = null
        private set

    public fun addLocalCandidate(candidate: IceCandidate) {
        if (candidate !in localCandidates) localCandidates.add(candidate)
    }

    public fun addRemoteCandidate(candidate: IceCandidate) {
        if (candidate !in remoteCandidates) remoteCandidates.add(candidate)
    }

    public fun localCandidates(): List<IceCandidate> = localCandidates.sortedByDescending { it.priority }

    public fun remoteCandidates(): List<IceCandidate> = remoteCandidates.sortedByDescending { it.priority }

    /** Candidate pairs in check order: controlling side's priority dominates. */
    public fun candidatePairs(): List<Pair<IceCandidate, IceCandidate>> {
        val pairs = mutableListOf<Pair<IceCandidate, IceCandidate>>()
        for (local in localCandidates) {
            for (remote in remoteCandidates) {
                pairs.add(local to remote)
            }
        }
        return pairs.sortedWith(
            compareByDescending<Pair<IceCandidate, IceCandidate>> { pair ->
                val controlling = if (isControlling) pair.first.priority else pair.second.priority
                val controlled = if (isControlling) pair.second.priority else pair.first.priority
                controlling.toLong() shl 32 or (controlled.toLong() and 0xFFFFFFFFL)
            },
        )
    }

    public fun beginChecks() {
        check(state == IceState.GATHERING) { "checks already begun (state $state)" }
        state = IceState.CHECKING
    }

    /**
     * Records a connectivity check outcome. The first successful non-relay
     * pair connects directly; a relay pair connects as [IceState.RELAYED]
     * only once every direct pair has failed, so relay bandwidth is spent
     * only when NAT traversal truly cannot work.
     */
    public fun recordCheck(
        local: IceCandidate,
        remote: IceCandidate,
        success: Boolean,
    ): IceState {
        check(state == IceState.CHECKING) { "not checking (state $state)" }
        checkResults[local to remote] = success
        val pairs = candidatePairs()
        val directPairs = pairs.filter { it.first.kind != CandidateKind.RELAY && it.second.kind != CandidateKind.RELAY }
        val firstDirectSuccess = directPairs.firstOrNull { checkResults[it] == true }
        if (firstDirectSuccess != null) {
            selectedPair = firstDirectSuccess
            state = IceState.CONNECTED
            return state
        }
        val allDirectChecked = directPairs.all { it in checkResults }
        if (allDirectChecked) {
            val relaySuccess = pairs.firstOrNull { checkResults[it] == true }
            if (relaySuccess != null) {
                selectedPair = relaySuccess
                state = IceState.RELAYED
                return state
            }
            val allChecked = pairs.all { it in checkResults }
            if (allChecked) state = IceState.FAILED
        }
        return state
    }

    public val isRelayed: Boolean get() = state == IceState.RELAYED
}

/**
 * Host election and migration for P2P sessions: the peer with the best
 * (lowest) score of ping, packet loss and CPU headroom hosts; when the host
 * leaves, the next peer in the same deterministic order takes over, so all
 * remaining peers agree on the new host without a vote round.
 */
public object HostElection {
    public data class PeerQuality(
        public val peerId: Int,
        public val pingMs: Int,
        public val lossRate: Double,
        public val cpuHeadroom: Double,
        public val isRelayed: Boolean = false,
    ) {
        init {
            require(pingMs >= 0) { "pingMs must not be negative" }
            require(lossRate in 0.0..1.0) { "lossRate must be in [0, 1]" }
            require(cpuHeadroom in 0.0..1.0) { "cpuHeadroom must be in [0, 1]" }
        }

        /** Lower is better; relayed peers host only when nobody direct can. */
        public fun score(): Double {
            var score = pingMs.toDouble() + lossRate * 1000.0 + (1.0 - cpuHeadroom) * 100.0
            if (isRelayed) score += 100_000.0
            return score
        }
    }

    public fun elect(peers: List<PeerQuality>): PeerQuality? = peers.minWithOrNull(compareBy<PeerQuality>({ it.score() }, { it.peerId }))

    public fun successionOrder(peers: List<PeerQuality>): List<PeerQuality> =
        peers.sortedWith(compareBy<PeerQuality>({ it.score() }, { it.peerId }))

    /** Next host after [departedHostId] leaves, or null when nobody remains. */
    public fun migrate(
        peers: List<PeerQuality>,
        departedHostId: Int,
    ): PeerQuality? = elect(peers.filter { it.peerId != departedHostId })
}

/**
 * Match backfill: a running match with empty slots (disconnects) pulls
 * replacements from the queue whose rating is within tolerance of the match
 * average and whose ping fits, oldest first. Keeps matches full without
 * restarting matchmaking for everyone.
 */
public class MatchBackfill(
    public val ratingTolerance: Double = 300.0,
    public val maxPingMs: Int = 150,
) {
    init {
        require(ratingTolerance >= 0.0) { "ratingTolerance must not be negative" }
    }

    public data class OpenSlot(
        public val matchId: Int,
        public val team: Int,
        public val matchAverageRating: Double,
        public val region: String,
        public val openedAtMs: Long,
    )

    private val slots: MutableList<OpenSlot> = mutableListOf()

    public val openSlotCount: Int get() = slots.size

    public fun openSlot(slot: OpenSlot) {
        slots.add(slot)
    }

    public fun closeSlotsForMatch(matchId: Int): Int {
        val before = slots.size
        slots.removeAll { it.matchId == matchId }
        return before - slots.size
    }

    public fun openSlots(): List<OpenSlot> = slots.sortedBy { it.openedAtMs }

    /**
     * Picks queue players for open slots at [nowMs]. Tolerance widens the
     * longer a slot stays open (100 rating per 10 s) so stale slots fill.
     * Returns slot-to-player assignments; assigned players leave [queue]
     * semantics to the caller (they are returned, not mutated here).
     */
    public fun assign(
        queue: List<QueuedPlayer>,
        nowMs: Long,
    ): List<Pair<OpenSlot, QueuedPlayer>> {
        val assignments = mutableListOf<Pair<OpenSlot, QueuedPlayer>>()
        val taken = mutableSetOf<Int>()
        for (slot in openSlots()) {
            val waitedSeconds = max(0L, nowMs - slot.openedAtMs) / 1000.0
            val tolerance = ratingTolerance + waitedSeconds * 10.0
            val candidate =
                queue
                    .filter { player ->
                        player.id !in taken &&
                            player.pingMs <= maxPingMs &&
                            player.region == slot.region &&
                            abs(player.rating - slot.matchAverageRating) <= tolerance
                    }.minWithOrNull(
                        compareBy<QueuedPlayer>(
                            { abs(it.rating - slot.matchAverageRating) },
                            { it.queuedAtMs },
                        ),
                    )
            if (candidate != null) {
                taken.add(candidate.id)
                assignments.add(slot to candidate)
            }
        }
        slots.removeAll(assignments.map { it.first }.toSet())
        return assignments
    }
}
