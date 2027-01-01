package dev.ma3d.physics

import dev.ma3d.math.Vec3

/**
 * Deterministic rollback session (GGPO-style) over any simulation that can
 * capture/restore its full state and hash it: the 2D world, the 3D world,
 * or an ECS world whose components are plain data.
 *
 * Contract with the simulation (the determinism guarantee):
 * - [DeterministicSimulation.step] is a pure function of the restored state
 *   plus the input frame: no wall-clock, no hash-map iteration order, no
 *   unseeded randomness. Ma3d physics satisfies this by construction.
 * - [DeterministicSimulation.capture] returns an immutable snapshot;
 *   [DeterministicSimulation.restore] makes the live state bit-identical
 *   to the snapshot.
 *
 * The session predicts remote inputs (repeat-last) so the local player
 * never waits, and when the real input for a predicted frame arrives and
 * differs, it restores the snapshot at that frame and re-simulates to the
 * present. Checksums per confirmed frame detect desyncs; a divergence
 * finder bisects two checksum logs to the first differing frame.
 */

public interface DeterministicSimulation<S, I> {
    public fun capture(): S

    public fun restore(snapshot: S)

    /** Advances one fixed step applying one input per player, in player order. */
    public fun step(inputs: List<I>)

    public fun stateHash(): Long
}

/** One player's input for one frame; [encode] must be a stable equality key. */
public interface RollbackInput {
    public fun encode(): Long
}

public data class RollbackConfig(
    public val playerCount: Int,
    public val localPlayer: Int = 0,
    /** Frames of local input delay (trades latency for fewer rollbacks). */
    public val inputDelayFrames: Int = 2,
    /** Ring capacity: how far back a correction can reach. */
    public val maxRollbackFrames: Int = 240,
) {
    init {
        require(playerCount >= 1) { "playerCount must be >= 1" }
        require(localPlayer in 0 until playerCount) { "localPlayer out of range" }
        require(inputDelayFrames >= 0) { "inputDelayFrames must be >= 0" }
        require(maxRollbackFrames >= 8) { "maxRollbackFrames must be >= 8" }
    }
}

public data class RollbackStats(
    public val currentFrame: Long,
    public val confirmedFrame: Long,
    public val predictedFrames: Long,
    public val rollbacks: Int,
    public val framesResimulated: Long,
    public val maxRollbackDepth: Int,
    public val correctPredictions: Int,
    public val wrongPredictions: Int,
)

public sealed interface ConfirmResult {
    /** Input matched the prediction; nothing to redo. */
    public data class PredictionHeld(
        public val frame: Long,
    ) : ConfirmResult

    /** Prediction was wrong; state was rewound and re-simulated. */
    public data class RolledBack(
        public val fromFrame: Long,
        public val framesResimulated: Long,
    ) : ConfirmResult

    /** Frame is older than the ring buffer: caller must full-resync. */
    public data class TooOld(
        public val frame: Long,
        public val oldestAvailable: Long,
    ) : ConfirmResult

    /** Input stored for a frame not simulated yet. */
    public data class Buffered(
        public val frame: Long,
    ) : ConfirmResult
}

public class RollbackSession<S, I : RollbackInput>(
    private val simulation: DeterministicSimulation<S, I>,
    public val config: RollbackConfig,
    private val neutralInput: I,
) {
    private class FrameRecord<S, I>(
        val frame: Long,
        val snapshotBefore: S,
        val inputs: MutableList<I?>,
        val predicted: BooleanArray,
        var checksumAfter: Long,
    )

    private val records = ArrayDeque<FrameRecord<S, I>>()
    private val bufferedRemote = HashMap<Pair<Int, Long>, I>()
    private val pendingLocal = ArrayDeque<I>()
    private var lastConfirmedInputs: List<I> = List(config.playerCount) { neutralInput }

    public var currentFrame: Long = 0L
        private set

    /** Highest frame where every player's input is confirmed. */
    public var confirmedFrame: Long = -1L
        private set

    private var rollbacks: Int = 0
    private var framesResimulated: Long = 0L
    private var maxRollbackDepth: Int = 0
    private var correctPredictions: Int = 0
    private var wrongPredictions: Int = 0

    init {
        repeat(config.inputDelayFrames) { pendingLocal.addLast(neutralInput) }
    }

    /**
     * Queues the local player's input (subject to input delay) and advances
     * one frame, predicting any remote input not yet confirmed.
     */
    public fun advance(localInput: I): Long {
        pendingLocal.addLast(localInput)
        val effectiveLocal = pendingLocal.removeFirst()
        val inputs = MutableList<I?>(config.playerCount) { null }
        val predicted = BooleanArray(config.playerCount)
        inputs[config.localPlayer] = effectiveLocal
        for (player in 0 until config.playerCount) {
            if (player == config.localPlayer) continue
            val buffered = bufferedRemote.remove(player to currentFrame)
            if (buffered != null) {
                inputs[player] = buffered
            } else {
                inputs[player] = lastConfirmedInputs[player]
                predicted[player] = true
            }
        }
        val snapshotBefore = simulation.capture()
        val concrete = inputs.map { it ?: neutralInput }
        simulation.step(concrete)
        records.addLast(
            FrameRecord(currentFrame, snapshotBefore, inputs, predicted, simulation.stateHash()),
        )
        while (records.size > config.maxRollbackFrames) records.removeFirst()
        currentFrame++
        updateConfirmed()
        return currentFrame - 1
    }

    /**
     * Delivers a remote player's real input for [frame]. Triggers rollback
     * + re-simulation when it contradicts the prediction used at the time.
     */
    public fun confirmRemoteInput(
        player: Int,
        frame: Long,
        input: I,
    ): ConfirmResult {
        require(player in 0 until config.playerCount && player != config.localPlayer) {
            "player $player is not a remote player"
        }
        require(frame >= 0L) { "frame must be >= 0" }
        if (frame >= currentFrame) {
            bufferedRemote[player to frame] = input
            return ConfirmResult.Buffered(frame)
        }
        val record =
            records.firstOrNull { it.frame == frame }
                ?: return ConfirmResult.TooOld(frame, records.firstOrNull()?.frame ?: currentFrame)
        val previous = record.inputs[player]
        if (!record.predicted[player]) {
            require(previous?.encode() == input.encode()) {
                "conflicting confirmed input for player $player frame $frame"
            }
            return ConfirmResult.PredictionHeld(frame)
        }
        record.inputs[player] = input
        record.predicted[player] = false
        lastConfirmedInputs =
            lastConfirmedInputs.mapIndexed { index, old -> if (index == player) input else old }
        if (previous != null && previous.encode() == input.encode()) {
            correctPredictions++
            updateConfirmed()
            return ConfirmResult.PredictionHeld(frame)
        }
        wrongPredictions++
        return resimulateFrom(record)
    }

    private fun resimulateFrom(record: FrameRecord<S, I>): ConfirmResult {
        val startIndex = records.indexOf(record)
        simulation.restore(record.snapshotBefore)
        var resimulated = 0L
        for (index in startIndex until records.size) {
            val current = records[index]
            // Refresh the pre-step snapshot: earlier corrections may have
            // changed the state this frame starts from.
            val refreshed =
                FrameRecord(
                    current.frame,
                    simulation.capture(),
                    current.inputs,
                    current.predicted,
                    0L,
                )
            records[index] = refreshed
            val concrete =
                current.inputs.mapIndexed { player, input ->
                    if (input != null && !current.predicted[player]) {
                        input
                    } else if (player == config.localPlayer) {
                        input ?: neutralInput
                    } else {
                        // Still predicted: re-predict from the newest
                        // confirmed input for that player.
                        lastConfirmedInputs[player]
                    }
                }
            for (player in concrete.indices) {
                if (current.predicted[player]) current.inputs[player] = concrete[player]
            }
            simulation.step(concrete)
            refreshed.checksumAfter = simulation.stateHash()
            resimulated++
        }
        rollbacks++
        framesResimulated += resimulated
        val depth = (currentFrame - record.frame).toInt()
        if (depth > maxRollbackDepth) maxRollbackDepth = depth
        updateConfirmed()
        return ConfirmResult.RolledBack(record.frame, resimulated)
    }

    private fun updateConfirmed() {
        var frame = confirmedFrame
        while (true) {
            val next = records.firstOrNull { it.frame == frame + 1 } ?: break
            if (next.predicted.any { it }) break
            frame++
        }
        confirmedFrame = frame
    }

    /** Checksum after [frame], or null when it fell out of the ring. */
    public fun checksumAt(frame: Long): Long? = records.firstOrNull { it.frame == frame }?.checksumAfter

    /** Checksums for every retained frame, ascending (desync exchange). */
    public fun checksumLog(): List<Pair<Long, Long>> = records.map { it.frame to it.checksumAfter }

    public fun isPredicted(frame: Long): Boolean = records.firstOrNull { it.frame == frame }?.predicted?.any { it } ?: false

    public fun stats(): RollbackStats =
        RollbackStats(
            currentFrame = currentFrame,
            confirmedFrame = confirmedFrame,
            predictedFrames = maxOf(0L, currentFrame - 1 - confirmedFrame),
            rollbacks = rollbacks,
            framesResimulated = framesResimulated,
            maxRollbackDepth = maxRollbackDepth,
            correctPredictions = correctPredictions,
            wrongPredictions = wrongPredictions,
        )

    public companion object {
        /**
         * First frame where two checksum logs disagree, by bisection over
         * the common frame range. Null when the logs agree everywhere they
         * overlap. Assumes divergence is persistent (once states differ,
         * checksums keep differing), the standard desync shape.
         */
        public fun firstDivergentFrame(
            local: List<Pair<Long, Long>>,
            remote: List<Pair<Long, Long>>,
        ): Long? {
            val localByFrame = local.toMap()
            val remoteByFrame = remote.toMap()
            val common = localByFrame.keys.intersect(remoteByFrame.keys).sorted()
            if (common.isEmpty()) return null
            if (common.all { localByFrame[it] == remoteByFrame[it] }) return null
            var low = 0
            var high = common.size - 1
            // Invariant: common[high] diverges (or scan finds the first).
            while (low < high) {
                val mid = (low + high) / 2
                if (localByFrame[common[mid]] == remoteByFrame[common[mid]]) {
                    low = mid + 1
                } else {
                    high = mid
                }
            }
            // Bisection assumes monotonic divergence; verify and fall back
            // to a linear scan when checksums reconverge.
            val candidate = common[low]
            val earlierDivergence =
                common.firstOrNull { it < candidate && localByFrame[it] != remoteByFrame[it] }
            return earlierDivergence ?: candidate
        }
    }
}

/** Simple digital/analog input frame used by the flagship games. */
public data class PlayerInputFrame(
    public val moveX: Float = 0f,
    public val moveY: Float = 0f,
    public val buttons: Int = 0,
) : RollbackInput {
    init {
        require(moveX.isFinite() && moveY.isFinite()) { "move axes must be finite" }
    }

    override fun encode(): Long {
        var hash = moveX.toRawBits().toLong()
        hash = hash * 31L + moveY.toRawBits().toLong()
        hash = hash * 31L + buttons.toLong()
        return hash
    }

    public fun buttonPressed(bit: Int): Boolean = (buttons and (1 shl bit)) != 0

    public companion object {
        public val NEUTRAL: PlayerInputFrame = PlayerInputFrame()
        public const val BUTTON_JUMP: Int = 0
        public const val BUTTON_ATTACK: Int = 1
        public const val BUTTON_DASH: Int = 2
        public const val BUTTON_INTERACT: Int = 3
    }
}

/**
 * Adapter: rollback over a [PhysicsWorld2D]. [applyInputs] translates input
 * frames into forces/impulses on controlled bodies before each step.
 */
public class Physics2DRollbackSimulation(
    public val world: PhysicsWorld2D,
    private val applyInputs: (PhysicsWorld2D, List<PlayerInputFrame>) -> Unit,
) : DeterministicSimulation<PhysicsSnapshot2D, PlayerInputFrame> {
    override fun capture(): PhysicsSnapshot2D = world.snapshot()

    override fun restore(snapshot: PhysicsSnapshot2D) {
        world.restore(snapshot)
    }

    override fun step(inputs: List<PlayerInputFrame>) {
        applyInputs(world, inputs)
        world.step()
    }

    override fun stateHash(): Long = world.stateHash()
}

/** Full state of a [PhysicsWorld] body, for rollback capture. */
public data class RigidBodyState(
    public val id: Int,
    public val position: Vec3,
    public val velocity: Vec3,
    public val removed: Boolean,
)

public data class PhysicsWorldState(
    public val step: Long,
    public val bodies: List<RigidBodyState>,
)

/** Adapter: rollback over the 3D [PhysicsWorld] (sphere/AABB bodies). */
public class Physics3DRollbackSimulation(
    public val world: PhysicsWorld,
    private val applyInputs: (PhysicsWorld, List<PlayerInputFrame>) -> Unit,
) : DeterministicSimulation<PhysicsWorldState, PlayerInputFrame> {
    override fun capture(): PhysicsWorldState =
        PhysicsWorldState(
            step = world.stepCount,
            bodies =
                (0 until world.createdBodyCount).map { id ->
                    val body = world.body(id)
                    RigidBodyState(id, body.position, body.velocity, body.isRemoved)
                },
        )

    override fun restore(snapshot: PhysicsWorldState) {
        for (state in snapshot.bodies) {
            val body = world.body(state.id)
            body.position = state.position
            body.velocity = state.velocity
            body.isRemoved = state.removed
        }
    }

    override fun step(inputs: List<PlayerInputFrame>) {
        applyInputs(world, inputs)
        world.step()
    }

    /**
     * Hash over body state only. [PhysicsWorld.stateHash] also mixes the
     * step counter, which keeps advancing across a rollback re-simulation
     * and would make identical states hash differently.
     */
    override fun stateHash(): Long {
        var hash = -3750763034362895579L

        fun mix(value: Long) {
            var v = value
            repeat(8) {
                hash = hash xor (v and 0xffL)
                hash *= 1099511628211L
                v = v ushr 8
            }
        }
        for (id in 0 until world.createdBodyCount) {
            val body = world.body(id)
            mix(id.toLong())
            mix(
                body.position.x
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.position.y
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.position.z
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.velocity.x
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.velocity.y
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.velocity.z
                    .toRawBits()
                    .toLong(),
            )
            mix(if (body.isRemoved) 1L else 0L)
        }
        return hash
    }
}
