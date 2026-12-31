package dev.ma3d.net

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/*
 * MMR matchmaking (solo/party queue, region ping caps, widening skill
 * tolerance, balanced team assignment, Elo/Glicko-style rating updates)
 * and deterministic replay recording with hash chaining, snapshot seeking
 * and tamper/desync detection.
 */

public data class QueuedPlayer(
    public val id: Int,
    public val rating: Double,
    public val ratingDeviation: Double = 200.0,
    public val region: String = "sa-east",
    public val pingMs: Int = 30,
    public val partyId: Int = -1,
    public val queuedAtMs: Long = 0L,
    public val preferredMode: String = "ranked",
) {
    init {
        require(rating.isFinite() && pingMs >= 0) { "invalid queued player" }
    }
}

public data class Match(
    public val id: Int,
    public val mode: String,
    public val region: String,
    public val teamA: List<QueuedPlayer>,
    public val teamB: List<QueuedPlayer>,
    public val formedAtMs: Long,
) {
    public fun averageRatingA(): Double = teamA.map { it.rating }.average()

    public fun averageRatingB(): Double = teamB.map { it.rating }.average()

    public fun ratingSpread(): Double {
        val all = teamA + teamB
        return (all.maxOfOrNull { it.rating } ?: 0.0) - (all.minOfOrNull { it.rating } ?: 0.0)
    }

    public fun allPlayers(): List<QueuedPlayer> = teamA + teamB
}

public data class MatchmakingConfig(
    public val teamSize: Int = 5,
    public val baseRatingTolerance: Double = 150.0,
    public val toleranceGrowthPerSecond: Double = 10.0,
    public val maxRatingTolerance: Double = 800.0,
    public val maxPingMs: Int = 150,
    public val allowCrossRegionAfterMs: Long = 60000L,
) {
    init {
        require(teamSize >= 1) { "teamSize must be >= 1" }
    }
}

/**
 * Queue-based matchmaker. Tolerance widens with the longest-waiting
 * player's queue time; parties are kept together (a party larger than a
 * team is rejected at enqueue); teams are balanced by snake draft on
 * rating after selecting the closest-rated pool.
 */
public class Matchmaker(
    public val config: MatchmakingConfig = MatchmakingConfig(),
) {
    private val queue: LinkedHashMap<Int, QueuedPlayer> = LinkedHashMap()
    private var nextMatchId: Int = 1

    public val queueSize: Int get() = queue.size

    public fun enqueue(player: QueuedPlayer) {
        require(player.id !in queue) { "player ${player.id} already queued" }
        if (player.partyId >= 0) {
            val partySize = queue.values.count { it.partyId == player.partyId } + 1
            require(partySize <= config.teamSize) { "party larger than team size" }
        }
        queue[player.id] = player
    }

    public fun dequeue(playerId: Int): Boolean = queue.remove(playerId) != null

    public fun queuedPlayers(): List<QueuedPlayer> = queue.values.toList()

    public fun waitTimeMs(
        playerId: Int,
        nowMs: Long,
    ): Long = queue[playerId]?.let { nowMs - it.queuedAtMs } ?: -1L

    /** Current rating tolerance for a player queued since [queuedAtMs]. */
    public fun toleranceAt(
        queuedAtMs: Long,
        nowMs: Long,
    ): Double {
        val waitedSeconds = max(0L, nowMs - queuedAtMs) / 1000.0
        return min(
            config.maxRatingTolerance,
            config.baseRatingTolerance + waitedSeconds * config.toleranceGrowthPerSecond,
        )
    }

    /**
     * Forms as many matches as possible at [nowMs] for [mode], oldest
     * players first. Returns formed matches; matched players leave the queue.
     */
    public fun formMatches(
        nowMs: Long,
        mode: String = "ranked",
    ): List<Match> {
        val matches = mutableListOf<Match>()
        while (true) {
            val match = tryFormOne(nowMs, mode) ?: break
            matches.add(match)
        }
        return matches
    }

    private fun tryFormOne(
        nowMs: Long,
        mode: String,
    ): Match? {
        val needed = config.teamSize * 2
        val candidates = queue.values.filter { it.preferredMode == mode && it.pingMs <= config.maxPingMs }
        if (candidates.size < needed) return null
        val seed = candidates.minByOrNull { it.queuedAtMs } ?: return null
        val tolerance = toleranceAt(seed.queuedAtMs, nowMs)
        val crossRegion = nowMs - seed.queuedAtMs >= config.allowCrossRegionAfterMs
        val pool =
            candidates
                .filter { player ->
                    abs(player.rating - seed.rating) <= tolerance &&
                        (crossRegion || player.region == seed.region)
                }.sortedWith(compareBy({ abs(it.rating - seed.rating) }, { it.queuedAtMs }))
        if (pool.size < needed) return null
        val selected = selectRespectingParties(pool, needed) ?: return null
        val (teamA, teamB) = balanceTeams(selected)
        if (teamA.size != config.teamSize || teamB.size != config.teamSize) return null
        for (player in selected) queue.remove(player.id)
        return Match(nextMatchId++, mode, seed.region, teamA, teamB, nowMs)
    }

    private fun selectRespectingParties(
        pool: List<QueuedPlayer>,
        needed: Int,
    ): List<QueuedPlayer>? {
        val selected = mutableListOf<QueuedPlayer>()
        val seenParties = mutableSetOf<Int>()
        for (player in pool) {
            if (selected.size >= needed) break
            if (player.partyId >= 0 && player.partyId !in seenParties) {
                val party = pool.filter { it.partyId == player.partyId }
                if (selected.size + party.size > needed) continue
                seenParties.add(player.partyId)
                selected.addAll(party)
            } else if (player.partyId < 0) {
                selected.add(player)
            }
        }
        return if (selected.size == needed) selected else null
    }

    /** Snake draft by rating, parties assigned as a unit when possible. */
    public fun balanceTeams(players: List<QueuedPlayer>): Pair<List<QueuedPlayer>, List<QueuedPlayer>> {
        val teamA = mutableListOf<QueuedPlayer>()
        val teamB = mutableListOf<QueuedPlayer>()
        val units = mutableListOf<List<QueuedPlayer>>()
        val grouped = players.groupBy { if (it.partyId >= 0) it.partyId else -it.id - 1 }
        for (unit in grouped.values) units.add(unit)
        val sortedUnits =
            units.sortedWith(
                compareByDescending<List<QueuedPlayer>> { it.size }
                    .thenByDescending { unit -> unit.map { it.rating }.average() },
            )
        for (unit in sortedUnits) {
            val sumA = teamA.sumOf { it.rating }
            val sumB = teamB.sumOf { it.rating }
            val fitsA = teamA.size + unit.size <= config.teamSize
            val fitsB = teamB.size + unit.size <= config.teamSize
            when {
                fitsA && (!fitsB || sumA <= sumB) -> teamA.addAll(unit)
                fitsB -> teamB.addAll(unit)
                else -> {
                    // Split the unit as a last resort to fill both teams.
                    for (player in unit) {
                        if (teamA.size < config.teamSize) teamA.add(player) else teamB.add(player)
                    }
                }
            }
        }
        return teamA to teamB
    }
}

/** Elo and Glicko-1 style rating updates. */
public object RatingSystem {
    public fun expectedScore(
        ratingA: Double,
        ratingB: Double,
    ): Double = 1.0 / (1.0 + 10.0.pow((ratingB - ratingA) / 400.0))

    /** Returns (newA, newB) for scoreA in {0, 0.5, 1}. */
    public fun eloUpdate(
        ratingA: Double,
        ratingB: Double,
        scoreA: Double,
        kFactor: Double = 32.0,
    ): Pair<Double, Double> {
        require(scoreA in 0.0..1.0) { "score must be in 0..1" }
        val expectedA = expectedScore(ratingA, ratingB)
        val delta = kFactor * (scoreA - expectedA)
        return (ratingA + delta) to (ratingB - delta)
    }

    public data class GlickoRating(
        public val rating: Double = 1500.0,
        public val deviation: Double = 350.0,
    )

    /** One Glicko-1 update against a single opponent. */
    public fun glickoUpdate(
        player: GlickoRating,
        opponent: GlickoRating,
        score: Double,
    ): GlickoRating {
        val q = kotlin.math.ln(10.0) / 400.0

        fun g(deviation: Double): Double = 1.0 / sqrt(1.0 + 3.0 * q * q * deviation * deviation / (Math.PI * Math.PI))
        val gOpp = g(opponent.deviation)
        val expected = 1.0 / (1.0 + 10.0.pow(-gOpp * (player.rating - opponent.rating) / 400.0))
        val dSquared = 1.0 / (q * q * gOpp * gOpp * expected * (1.0 - expected))
        val denominator = 1.0 / (player.deviation * player.deviation) + 1.0 / dSquared
        val newDeviation = sqrt(1.0 / denominator)
        val newRating = player.rating + (q / denominator) * gOpp * (score - expected)
        return GlickoRating(newRating, newDeviation.coerceIn(30.0, 350.0))
    }

    /** Deviation grows with inactivity (rating periods elapsed). */
    public fun glickoDecay(
        player: GlickoRating,
        periods: Int,
        c: Double = 34.6,
    ): GlickoRating {
        require(periods >= 0) { "periods must be >= 0" }
        val grown = sqrt(player.deviation * player.deviation + c * c * periods)
        return player.copy(deviation = min(350.0, grown))
    }

    public fun winProbability(
        teamA: List<QueuedPlayer>,
        teamB: List<QueuedPlayer>,
    ): Double {
        if (teamA.isEmpty() || teamB.isEmpty()) return 0.5
        return expectedScore(teamA.map { it.rating }.average(), teamB.map { it.rating }.average())
    }
}

// ------------------------------------------------------------------- replay

public data class ReplayFrame(
    public val tick: Long,
    public val inputs: List<InputFrame>,
    public val stateHash: Long,
)

public data class ReplayHeader(
    public val version: Int = 1,
    public val tickRate: Int = 60,
    public val seed: Long = 0L,
    public val playerIds: List<Int> = emptyList(),
    public val mapName: String = "",
)

/**
 * Deterministic replay: records per-tick inputs plus a hash chain over
 * (previous hash, tick, inputs, state hash). Verification re-simulates via
 * a caller-supplied step function and reports the first divergent tick;
 * snapshots allow seeking without replaying from zero.
 */
public class ReplayRecorder(
    public val header: ReplayHeader = ReplayHeader(),
    public val snapshotIntervalTicks: Long = 600L,
) {
    private val frames: MutableList<ReplayFrame> = mutableListOf()
    private val snapshots: LinkedHashMap<Long, ByteArray> = LinkedHashMap()
    private var chainHash: Long = FNV_OFFSET

    public val frameCount: Int get() = frames.size
    public val lastTick: Long get() = frames.lastOrNull()?.tick ?: -1L
    public val finalChainHash: Long get() = chainHash

    public fun record(
        tick: Long,
        inputs: List<InputFrame>,
        stateHash: Long,
        snapshot: ByteArray? = null,
    ) {
        require(tick > lastTick) { "replay ticks must increase (last=$lastTick, got $tick)" }
        frames.add(ReplayFrame(tick, inputs.toList(), stateHash))
        chainHash = mixFrame(chainHash, tick, inputs, stateHash)
        if (snapshot != null && (snapshotIntervalTicks <= 0L || tick % snapshotIntervalTicks == 0L)) {
            snapshots[tick] = snapshot.copyOf()
        }
    }

    public fun frames(): List<ReplayFrame> = frames.toList()

    public fun snapshotTicks(): List<Long> = snapshots.keys.sorted()

    /** Latest snapshot at or before [tick], for seek-then-simulate. */
    public fun snapshotAtOrBefore(tick: Long): Pair<Long, ByteArray>? {
        val candidate = snapshots.keys.filter { it <= tick }.maxOrNull() ?: return null
        return candidate to snapshots[candidate]!!.copyOf()
    }

    public fun inputsBetween(
        fromTick: Long,
        toTick: Long,
    ): List<ReplayFrame> = frames.filter { it.tick in fromTick..toTick }

    /** Serialises header + frames + chain hash to a compact binary form. */
    public fun serialize(): ByteArray {
        val writer = BitWriter()
        writer.writeVarUInt(header.version.toLong())
        writer.writeVarUInt(header.tickRate.toLong())
        writer.writeBits(header.seed, 64)
        writer.writeString(header.mapName)
        writer.writeVarUInt(header.playerIds.size.toLong())
        for (id in header.playerIds) writer.writeVarInt(id.toLong())
        writer.writeVarUInt(frames.size.toLong())
        for (frame in frames) {
            writer.writeVarUInt(frame.tick)
            writer.writeBits(frame.stateHash, 64)
            writer.writeVarUInt(frame.inputs.size.toLong())
            for (input in frame.inputs) {
                writer.writeVarUInt(input.tick)
                writer.writeFloat(input.moveX)
                writer.writeFloat(input.moveZ)
                writer.writeFloat(input.yawRadians)
                writer.writeBoolean(input.jump)
                writer.writeVarInt(input.buttons.toLong())
            }
        }
        writer.writeBits(chainHash, 64)
        return writer.toByteArray()
    }

    public companion object {
        internal const val FNV_OFFSET: Long = -3750763034362895579L
        internal const val FNV_PRIME: Long = 1099511628211L

        public fun mixFrame(
            chain: Long,
            tick: Long,
            inputs: List<InputFrame>,
            stateHash: Long,
        ): Long {
            var hash = chain

            fun mix(value: Long) {
                var v = value
                repeat(8) {
                    hash = hash xor (v and 0xFF)
                    hash *= FNV_PRIME
                    v = v shr 8
                }
            }
            mix(tick)
            mix(stateHash)
            for (input in inputs) {
                mix(input.tick)
                mix(input.moveX.toRawBits().toLong())
                mix(input.moveZ.toRawBits().toLong())
                mix(input.yawRadians.toRawBits().toLong())
                mix(if (input.jump) 1L else 0L)
                mix(input.buttons.toLong())
            }
            return hash
        }

        public fun deserialize(data: ByteArray): ReplayRecorder {
            val reader = BitReader(data)
            val version = reader.readVarUInt().toInt()
            val tickRate = reader.readVarUInt().toInt()
            val seed = reader.readBits(64)
            val mapName = reader.readString()
            val playerCount = reader.readVarUInt().toInt()
            val playerIds = (0 until playerCount).map { reader.readVarInt().toInt() }
            val recorder = ReplayRecorder(ReplayHeader(version, tickRate, seed, playerIds, mapName))
            val frameCount = reader.readVarUInt().toInt()
            repeat(frameCount) {
                val tick = reader.readVarUInt()
                val stateHash = reader.readBits(64)
                val inputCount = reader.readVarUInt().toInt()
                val inputs =
                    (0 until inputCount).map {
                        InputFrame(
                            tick = reader.readVarUInt(),
                            moveX = reader.readFloat(),
                            moveZ = reader.readFloat(),
                            yawRadians = reader.readFloat(),
                            jump = reader.readBoolean(),
                            buttons = reader.readVarInt().toInt(),
                        )
                    }
                recorder.record(tick, inputs, stateHash)
            }
            val storedChain = reader.readBits(64)
            require(storedChain == recorder.finalChainHash) {
                "replay hash chain mismatch: stored $storedChain, computed ${recorder.finalChainHash}"
            }
            return recorder
        }
    }
}

public data class ReplayVerification(
    public val ok: Boolean,
    public val firstDivergentTick: Long,
    public val framesChecked: Int,
)

/**
 * Re-simulates a replay: [step] applies one frame's inputs and returns the
 * resulting state hash. Divergence pinpoints desync/tampering.
 */
public object ReplayVerifier {
    public fun verify(
        replay: ReplayRecorder,
        step: (Long, List<InputFrame>) -> Long,
    ): ReplayVerification {
        var checked = 0
        for (frame in replay.frames()) {
            val hash = step(frame.tick, frame.inputs)
            checked++
            if (hash != frame.stateHash) {
                return ReplayVerification(false, frame.tick, checked)
            }
        }
        return ReplayVerification(true, -1L, checked)
    }

    /** Spectator delay: frames safe to show given a delay in ticks. */
    public fun spectatorFrames(
        replay: ReplayRecorder,
        currentTick: Long,
        delayTicks: Long,
    ): List<ReplayFrame> {
        require(delayTicks >= 0) { "delayTicks must be >= 0" }
        return replay.frames().filter { it.tick <= currentTick - delayTicks }
    }
}
