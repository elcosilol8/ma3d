package dev.ma3d.sample.emberfall.coop

import dev.ma3d.rotlang.stdlib.GameInputFrame
import dev.ma3d.sample.emberfall.rot.EmberfallRotHost
import dev.ma3d.sample.emberfall.rot.EmberfallRotSnapshot

/*
 * Deterministic two-player co-op session for Emberfall (Rotlang edition):
 * GGPO-style input delay + prediction + rollback over the script simulation.
 *
 * Why this lives in Kotlin: transport and session management are engine
 * concerns, not gameplay. The game itself stays 100% Rotlang; this layer
 * only decides *which* input frame each tick simulates, and proves the
 * simulation is deterministic by comparing state hashes.
 *
 * Model:
 * - Each peer owns one hero. Local input is scheduled [inputDelay] ticks
 *   ahead, which hides small network jitter without prediction.
 * - Remote input that has not arrived yet is *predicted* as "same as the
 *   last known remote input". When the real input arrives and differs,
 *   the session restores the snapshot taken before that tick and
 *   re-simulates forward — a rollback. Because snapshots capture host
 *   state **and** script globals, re-simulation is exact.
 * - Inputs older than [rollbackWindow] ticks are rejected: the peer is
 *   too far behind and must resync from a snapshot instead (the caller
 *   decides; this sample reports it).
 * - Every simulated tick records its post-tick state hash. Two peers that
 *   have confirmed the same tick must agree on its hash; [hashAt] is the
 *   desync detector, and [recordedReplay] exports the confirmed input
 *   stream for offline verification.
 *
 * The class is transport-agnostic and single-threaded: a real build feeds
 * [receiveRemote] from its socket loop and calls [advance] once per fixed
 * tick. Tests drive both peers in-process with artificial latency.
 */

/** One hero's input for one tick: the set of keys held, normalized. */
public data class PlayerInput(
    public val keys: Set<String> = emptySet(),
) {
    init {
        require(keys.all { it in KNOWN_KEYS }) {
            "unknown keys: ${keys - KNOWN_KEYS}"
        }
    }

    /** Bitmask encoding for the wire/replay format (stable key table). */
    public fun encode(): Long {
        var bits = 0L
        for ((index, key) in KEY_TABLE.withIndex()) {
            if (key in keys) bits = bits or (1L shl index)
        }
        return bits
    }

    public companion object {
        public val NONE: PlayerInput = PlayerInput()

        /** Every key the Emberfall script reads, in stable wire order. */
        public val KEY_TABLE: List<String> =
            listOf(
                "w",
                "a",
                "s",
                "d",
                "f",
                "g",
                "shift",
                "q",
                "e",
                "up",
                "left",
                "down",
                "right",
                "k",
                "l",
                "j",
                "u",
                "i",
                "enter",
                "space",
                "escape",
                "p",
                "m",
                "h",
                "1",
                "2",
                "3",
            )

        public val KNOWN_KEYS: Set<String> = KEY_TABLE.toSet()

        public fun of(vararg keys: String): PlayerInput = PlayerInput(keys.map { it.lowercase() }.toSet())

        public fun decode(bits: Long): PlayerInput {
            val keys = mutableSetOf<String>()
            for ((index, key) in KEY_TABLE.withIndex()) {
                if (bits and (1L shl index) != 0L) keys += key
            }
            return PlayerInput(keys)
        }
    }
}

/** Both heroes' inputs for one tick, as finally simulated. */
public data class CoopFrame(
    public val tick: Long,
    public val player1: PlayerInput,
    public val player2: PlayerInput,
) {
    /** Merged keyboard frame the script reads (both heroes, one frame). */
    public fun toInputFrame(): GameInputFrame = GameInputFrame(keysDown = player1.keys + player2.keys)
}

/** Counters that make session quality observable in tests and logs. */
public data class CoopStats(
    public var ticksSimulated: Long = 0L,
    public var rollbacks: Int = 0,
    public var resimulatedTicks: Long = 0L,
    public var maxRollbackDepth: Int = 0,
    public var predictions: Long = 0L,
    public var mispredictions: Int = 0,
    public var lateInputsRejected: Int = 0,
)

/** What one [CoopSession.advance] call did. */
public data class CoopTickReport(
    public val tick: Long,
    public val confirmedTick: Long,
    public val predictedRemote: Boolean,
    public val stateHash: String,
)

/**
 * One peer's view of a co-op run. [game] must already be booted (menu
 * scene); the session drives it tick by tick from tick 0.
 */
public class CoopSession(
    public val game: EmberfallRotHost,
    public val localPlayer: Int = 1,
    public val inputDelay: Int = 2,
    public val rollbackWindow: Int = 240,
) {
    init {
        require(localPlayer == 1 || localPlayer == 2) { "localPlayer must be 1 or 2" }
        require(inputDelay >= 0) { "inputDelay must be >= 0" }
        require(rollbackWindow > inputDelay) { "rollbackWindow must exceed inputDelay" }
    }

    public val stats: CoopStats = CoopStats()

    /** Next tick to simulate. Ticks [0, currentTick) have been simulated. */
    public var currentTick: Long = 0L
        private set

    private val localInputs: MutableMap<Long, PlayerInput> = mutableMapOf()
    private val remoteKnown: MutableMap<Long, PlayerInput> = mutableMapOf()
    private val remoteUsed: MutableMap<Long, PlayerInput> = mutableMapOf()
    private val snapshotsBefore: MutableMap<Long, EmberfallRotSnapshot> = mutableMapOf()
    private val framesUsed: MutableMap<Long, CoopFrame> = mutableMapOf()
    private val hashesAfter: MutableMap<Long, String> = mutableMapOf()

    init {
        // The delay window starts neutral so both peers agree on tick 0..delay.
        for (tick in 0 until inputDelay) {
            localInputs[tick.toLong()] = PlayerInput.NONE
        }
    }

    /**
     * Highest tick whose remote input is known (and therefore final).
     * -1 when nothing is confirmed yet.
     */
    public val confirmedTick: Long
        get() {
            var tick = -1L
            while (remoteKnown.containsKey(tick + 1) && tick + 1 < currentTick) {
                tick++
            }
            return tick
        }

    /** Post-tick hash for [tick] as currently simulated, if available. */
    public fun hashAt(tick: Long): String? = hashesAfter[tick]

    /** True when [tick]'s remote input arrived and the hash is final. */
    public fun isConfirmed(tick: Long): Boolean = tick <= confirmedTick

    /**
     * Schedules [localInput] at `currentTick + inputDelay` and simulates
     * one tick. Call once per fixed tick; remote inputs may arrive at any
     * time via [receiveRemote], before or after the tick they belong to.
     */
    public fun advance(localInput: PlayerInput): CoopTickReport {
        localInputs[currentTick + inputDelay] = localInput
        val tick = currentTick
        val predicted = simulateTick(tick)
        currentTick++
        prune()
        return CoopTickReport(
            tick = tick,
            confirmedTick = confirmedTick,
            predictedRemote = predicted,
            stateHash = hashesAfter.getValue(tick),
        )
    }

    /**
     * Delivers the remote peer's input for [tick]. When the tick was
     * already simulated with a different prediction, rolls back and
     * re-simulates to the present. Returns false when the input is older
     * than the rollback window (peer must resync instead).
     */
    public fun receiveRemote(
        tick: Long,
        input: PlayerInput,
    ): Boolean {
        if (tick < currentTick - rollbackWindow) {
            stats.lateInputsRejected++
            return false
        }
        val previous = remoteKnown.put(tick, input)
        if (previous == input) return true
        if (tick >= currentTick) return true
        if (remoteUsed[tick] == input) return true

        // Misprediction: restore the state before [tick] and re-simulate.
        val snapshot = snapshotsBefore[tick]
        if (snapshot == null) {
            stats.lateInputsRejected++
            return false
        }
        stats.mispredictions++
        stats.rollbacks++
        val depth = (currentTick - tick).toInt()
        stats.maxRollbackDepth = maxOf(stats.maxRollbackDepth, depth)
        val previousFrame = framesUsed[tick - 1]?.toInputFrame() ?: GameInputFrame.NONE
        game.restore(snapshot, previousFrame)
        for (resimTick in tick until currentTick) {
            simulateTick(resimTick)
            stats.resimulatedTicks++
        }
        return true
    }

    /**
     * The confirmed input stream as a replay: re-simulating it on a fresh
     * host with the same seed must reproduce [CoopReplay.finalHash].
     */
    public fun recordedReplay(seed: Long): CoopReplay {
        val confirmed = confirmedTick
        require(confirmed >= 0) { "nothing confirmed yet" }
        val frames =
            (0..confirmed).map { tick ->
                val local = localInputs[tick] ?: PlayerInput.NONE
                val remote = remoteKnown.getValue(tick)
                if (localPlayer == 1) {
                    CoopFrame(tick, local, remote)
                } else {
                    CoopFrame(tick, remote, local)
                }
            }
        return CoopReplay(
            seed = seed,
            frames = frames,
            finalHash = hashesAfter.getValue(confirmed),
        )
    }

    /** Simulates [tick] from the current game state; true if predicted. */
    private fun simulateTick(tick: Long): Boolean {
        snapshotsBefore[tick] = game.snapshot()
        val local = localInputs[tick] ?: PlayerInput.NONE
        val known = remoteKnown[tick]
        val remote: PlayerInput
        val predicted: Boolean
        if (known != null) {
            remote = known
            predicted = false
        } else {
            remote = predictedRemoteInput(tick)
            predicted = true
            stats.predictions++
        }
        remoteUsed[tick] = remote
        framesUsed[tick] =
            if (localPlayer == 1) {
                CoopFrame(tick, local, remote)
            } else {
                CoopFrame(tick, remote, local)
            }
        game.tick(framesUsed.getValue(tick).toInputFrame())
        stats.ticksSimulated++
        hashesAfter[tick] = game.stateHash()
        return predicted
    }

    /** Prediction: repeat the most recent known remote input before [tick]. */
    private fun predictedRemoteInput(tick: Long): PlayerInput {
        var probe = tick - 1
        while (probe >= 0) {
            remoteKnown[probe]?.let { return it }
            probe--
        }
        return PlayerInput.NONE
    }

    /** Drops snapshots/hashes too old to roll back to. */
    private fun prune() {
        val oldestKept = currentTick - rollbackWindow
        if (oldestKept <= 0) return
        snapshotsBefore.keys.removeAll { it < oldestKept }
        hashesAfter.keys.removeAll { it < oldestKept - 1 }
        remoteUsed.keys.removeAll { it < oldestKept }
        framesUsed.keys.removeAll { it < oldestKept - 1 }
    }
}

/**
 * A recorded co-op run: seed + confirmed frames + expected final hash.
 * Serializes to a compact text form (one line per tick, bitmask inputs)
 * that a bug report can carry and [verify] can replay headlessly.
 */
public data class CoopReplay(
    public val seed: Long,
    public val frames: List<CoopFrame>,
    public val finalHash: String,
) {
    public fun serialize(): String {
        val out = StringBuilder()
        out
            .append("emberfall-coop-replay v1 seed=")
            .append(seed)
            .append(" ticks=")
            .append(frames.size)
            .append(" hash=")
            .append(finalHash)
            .append('\n')
        for (frame in frames) {
            out
                .append(frame.tick)
                .append(' ')
                .append(frame.player1.encode())
                .append(' ')
                .append(frame.player2.encode())
                .append('\n')
        }
        return out.toString()
    }

    /**
     * Replays on a fresh host from [hostFactory] and compares the final
     * hash. Returns the replayed hash; equality with [finalHash] is the
     * determinism proof.
     */
    public fun replayHash(hostFactory: (Long) -> EmberfallRotHost): String {
        val game = hostFactory(seed)
        for (frame in frames) {
            game.tick(frame.toInputFrame())
        }
        return game.stateHash()
    }

    public fun verify(hostFactory: (Long) -> EmberfallRotHost): Boolean = replayHash(hostFactory) == finalHash

    public companion object {
        public fun parse(text: String): CoopReplay {
            val lines = text.trim().lines()
            require(lines.isNotEmpty()) { "empty replay" }
            val header = lines.first()
            require(header.startsWith("emberfall-coop-replay v1")) {
                "bad replay header: $header"
            }
            val fields =
                header.split(' ').drop(2).associate { field ->
                    val parts = field.split('=', limit = 2)
                    parts[0] to parts[1]
                }
            val seed = fields.getValue("seed").toLong()
            val hash = fields.getValue("hash")
            val frames =
                lines.drop(1).filter { it.isNotBlank() }.map { line ->
                    val parts = line.split(' ')
                    require(parts.size == 3) { "bad replay line: $line" }
                    CoopFrame(
                        tick = parts[0].toLong(),
                        player1 = PlayerInput.decode(parts[1].toLong()),
                        player2 = PlayerInput.decode(parts[2].toLong()),
                    )
                }
            require(frames.size == fields.getValue("ticks").toInt()) {
                "replay tick count mismatch"
            }
            frames.forEachIndexed { index, frame ->
                require(frame.tick == index.toLong()) { "replay ticks must be dense" }
            }
            return CoopReplay(seed, frames, hash)
        }
    }
}
