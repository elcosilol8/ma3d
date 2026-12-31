package dev.ma3d.net

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Authority, client prediction reconciliation and lag-compensated hit
 * validation.
 *
 * [ClientPredictor]/[LagCompensator] cover the primitives; this file is the
 * game-level policy layer: who owns which entity (server, a client, or
 * transferable), how a client replays unacknowledged inputs on top of the
 * authoritative state and measures correction error, how the server rewinds
 * entity history to validate a shot at the time the shooter saw it, and how
 * input commands are buffered/sequenced with redundancy against loss.
 * Everything is tick-based and deterministic: no wall clock anywhere.
 */

public enum class AuthorityMode {
    /** Only the server simulates; clients send inputs/requests. */
    SERVER,

    /** Owning client simulates, server validates and relays. */
    OWNER_CLIENT,

    /** Server simulates but ownership can migrate (vehicles, props). */
    TRANSFERABLE,
}

public data class EntityAuthority(
    public val entityId: Int,
    public val mode: AuthorityMode,
    public val ownerClientId: Int = SERVER_ID,
    public val version: Int = 1,
) {
    public companion object {
        public const val SERVER_ID: Int = 0
    }
}

public sealed interface AuthorityResult {
    public data class Granted(
        public val authority: EntityAuthority,
    ) : AuthorityResult

    public data class Denied(
        public val reason: String,
    ) : AuthorityResult
}

/**
 * Registry of entity ownership. Transfers bump a version so stale owners
 * (packets in flight from the previous owner) are rejected by version.
 */
public class AuthorityRegistry {
    private val entities: MutableMap<Int, EntityAuthority> = mutableMapOf()

    public fun register(
        entityId: Int,
        mode: AuthorityMode,
        ownerClientId: Int = EntityAuthority.SERVER_ID,
    ): EntityAuthority {
        require(entityId !in entities) { "entity $entityId already registered" }
        require(mode != AuthorityMode.OWNER_CLIENT || ownerClientId != EntityAuthority.SERVER_ID) {
            "OWNER_CLIENT entity needs a client owner"
        }
        val authority = EntityAuthority(entityId, mode, ownerClientId)
        entities[entityId] = authority
        return authority
    }

    public fun unregister(entityId: Int): Boolean = entities.remove(entityId) != null

    public fun authorityOf(entityId: Int): EntityAuthority? = entities[entityId]

    public fun entitiesOwnedBy(clientId: Int): List<Int> =
        entities.values
            .filter { it.ownerClientId == clientId }
            .map { it.entityId }
            .sorted()

    /** May [clientId] write state for this entity at [version]? */
    public fun canWrite(
        entityId: Int,
        clientId: Int,
        version: Int,
    ): Boolean {
        val authority = entities[entityId] ?: return false
        if (version != authority.version) return false
        return when (authority.mode) {
            AuthorityMode.SERVER -> clientId == EntityAuthority.SERVER_ID
            AuthorityMode.OWNER_CLIENT, AuthorityMode.TRANSFERABLE ->
                clientId == authority.ownerClientId ||
                    clientId == EntityAuthority.SERVER_ID
        }
    }

    /**
     * Transfers ownership. Only TRANSFERABLE entities, or OWNER_CLIENT
     * entities when the server forces it (owner disconnected).
     */
    public fun transfer(
        entityId: Int,
        newOwnerClientId: Int,
        requestedBy: Int = EntityAuthority.SERVER_ID,
    ): AuthorityResult {
        val current =
            entities[entityId]
                ?: return AuthorityResult.Denied("unknown entity $entityId")
        if (current.ownerClientId == newOwnerClientId) {
            return AuthorityResult.Granted(current)
        }
        val allowed =
            when (current.mode) {
                AuthorityMode.SERVER -> false
                AuthorityMode.TRANSFERABLE ->
                    requestedBy == EntityAuthority.SERVER_ID ||
                        requestedBy == current.ownerClientId
                AuthorityMode.OWNER_CLIENT ->
                    requestedBy == EntityAuthority.SERVER_ID
            }
        if (!allowed) {
            return AuthorityResult.Denied(
                "transfer of entity $entityId not allowed for client $requestedBy",
            )
        }
        val updated =
            current.copy(ownerClientId = newOwnerClientId, version = current.version + 1)
        entities[entityId] = updated
        return AuthorityResult.Granted(updated)
    }

    /** On disconnect: owned entities revert to server or are removed. */
    public fun handleDisconnect(
        clientId: Int,
        removeOwned: Boolean = false,
    ): List<Int> {
        val affected = entitiesOwnedBy(clientId).filter { it != EntityAuthority.SERVER_ID }
        for (entityId in affected) {
            val current = entities.getValue(entityId)
            if (removeOwned && current.mode == AuthorityMode.OWNER_CLIENT) {
                entities.remove(entityId)
            } else {
                entities[entityId] =
                    current.copy(
                        ownerClientId = EntityAuthority.SERVER_ID,
                        version = current.version + 1,
                    )
            }
        }
        return affected
    }
}

/** One tick of player input, sequenced for prediction/reconciliation. */
public data class InputCommand(
    public val sequence: Int,
    public val tick: Long,
    public val moveX: Float,
    public val moveZ: Float,
    public val yawRadians: Float,
    public val buttons: Int = 0,
) {
    init {
        require(moveX in -1f..1f && moveZ in -1f..1f) { "move axes must be in [-1,1]" }
    }

    public fun hasButton(bit: Int): Boolean = buttons and (1 shl bit) != 0

    public companion object {
        public const val BUTTON_JUMP: Int = 0
        public const val BUTTON_FIRE: Int = 1
        public const val BUTTON_CROUCH: Int = 2
        public const val BUTTON_SPRINT: Int = 3
    }
}

/** Kinematic character state used by prediction (position + velocity). */
public data class PredictedState(
    public val position: Vec3,
    public val velocity: Vec3,
    public val grounded: Boolean = true,
) {
    public fun distanceTo(other: PredictedState): Float = position.distanceTo(other.position)
}

/**
 * The shared movement simulation. Server and client run the exact same
 * function, which is what makes reconciliation converge: identical inputs
 * from identical state produce identical results.
 */
public object MovementSimulation {
    public const val WALK_SPEED: Float = 4.5f
    public const val SPRINT_MULTIPLIER: Float = 1.6f
    public const val CROUCH_MULTIPLIER: Float = 0.45f
    public const val JUMP_VELOCITY: Float = 5.2f
    public const val GRAVITY: Float = 14f
    public const val GROUND_ACCELERATION: Float = 40f
    public const val AIR_ACCELERATION: Float = 8f

    public fun step(
        state: PredictedState,
        input: InputCommand,
        dtSeconds: Float,
    ): PredictedState {
        require(dtSeconds > 0f && dtSeconds.isFinite()) { "dt must be > 0" }
        val sinYaw = kotlin.math.sin(input.yawRadians)
        val cosYaw = kotlin.math.cos(input.yawRadians)
        // Forward is -Z at yaw 0; right is +X.
        val wishX = input.moveX * cosYaw - input.moveZ * sinYaw
        val wishZ = -input.moveX * sinYaw - input.moveZ * cosYaw
        var speed = WALK_SPEED
        if (input.hasButton(InputCommand.BUTTON_SPRINT)) speed *= SPRINT_MULTIPLIER
        if (input.hasButton(InputCommand.BUTTON_CROUCH)) speed *= CROUCH_MULTIPLIER
        val wishLength = kotlin.math.sqrt(wishX * wishX + wishZ * wishZ)
        val scale = if (wishLength > 1f) 1f / wishLength else 1f
        val targetVx = wishX * scale * speed
        val targetVz = wishZ * scale * speed
        val acceleration = if (state.grounded) GROUND_ACCELERATION else AIR_ACCELERATION
        val blend = min(1f, acceleration * dtSeconds / max(speed, 0.001f))
        var vx = state.velocity.x + (targetVx - state.velocity.x) * blend
        var vz = state.velocity.z + (targetVz - state.velocity.z) * blend
        var vy = state.velocity.y
        var grounded = state.grounded
        if (grounded && input.hasButton(InputCommand.BUTTON_JUMP)) {
            vy = JUMP_VELOCITY
            grounded = false
        }
        if (!grounded) {
            vy -= GRAVITY * dtSeconds
        }
        var position =
            Vec3(
                state.position.x + vx * dtSeconds,
                state.position.y + vy * dtSeconds,
                state.position.z + vz * dtSeconds,
            )
        if (position.y <= 0f) {
            position = Vec3(position.x, 0f, position.z)
            vy = 0f
            grounded = true
        }
        if (abs(vx) < 1e-6f) vx = 0f
        if (abs(vz) < 1e-6f) vz = 0f
        return PredictedState(position, Vec3(vx, vy, vz), grounded)
    }
}

public data class ReconciliationReport(
    public val acknowledgedSequence: Int,
    public val replayedInputs: Int,
    public val correctionDistance: Float,
    public val snapped: Boolean,
    public val state: PredictedState,
)

/**
 * Client-side prediction: apply inputs immediately, keep them until the
 * server acknowledges, then rewind to the authoritative state and replay
 * the rest. Small corrections are smoothed by the caller; huge ones snap
 * (teleport/respawn) instead of sliding across the map.
 */
public class PredictionReconciler(
    initialState: PredictedState,
    public val dtSeconds: Float = 1f / 60f,
    public val snapThreshold: Float = 2f,
    public val maxPendingInputs: Int = 256,
) {
    private val pending: MutableList<InputCommand> = mutableListOf()
    private var nextSequence: Int = 1

    public var predictedState: PredictedState = initialState
        private set
    public var lastAcknowledgedSequence: Int = 0
        private set
    public var totalCorrections: Int = 0
        private set
    public var largestCorrection: Float = 0f
        private set

    init {
        require(dtSeconds > 0f) { "dt must be > 0" }
        require(snapThreshold > 0f) { "snapThreshold must be > 0" }
        require(maxPendingInputs > 0) { "maxPendingInputs must be > 0" }
    }

    public val pendingCount: Int get() = pending.size

    /** Creates, applies and buffers the next input command. */
    public fun applyLocalInput(
        tick: Long,
        moveX: Float,
        moveZ: Float,
        yawRadians: Float,
        buttons: Int = 0,
    ): InputCommand {
        val command = InputCommand(nextSequence++, tick, moveX, moveZ, yawRadians, buttons)
        predictedState = MovementSimulation.step(predictedState, command, dtSeconds)
        pending += command
        while (pending.size > maxPendingInputs) pending.removeAt(0)
        return command
    }

    /** Pending inputs to (re)send; redundancy survives packet loss. */
    public fun inputsToSend(redundancy: Int = 3): List<InputCommand> {
        require(redundancy > 0) { "redundancy must be > 0" }
        return pending.takeLast(redundancy)
    }

    /**
     * Server snapshot arrived: it processed inputs up to
     * [acknowledgedSequence] and ended at [authoritativeState]. Replay the
     * unacknowledged tail on top.
     */
    public fun reconcile(
        acknowledgedSequence: Int,
        authoritativeState: PredictedState,
    ): ReconciliationReport {
        if (acknowledgedSequence <= lastAcknowledgedSequence) {
            return ReconciliationReport(
                acknowledgedSequence = lastAcknowledgedSequence,
                replayedInputs = 0,
                correctionDistance = 0f,
                snapped = false,
                state = predictedState,
            )
        }
        val before = predictedState
        pending.removeAll { it.sequence <= acknowledgedSequence }
        var state = authoritativeState
        for (command in pending) {
            state = MovementSimulation.step(state, command, dtSeconds)
        }
        val correction = before.distanceTo(state)
        lastAcknowledgedSequence = acknowledgedSequence
        if (correction > 0.001f) {
            totalCorrections++
            largestCorrection = max(largestCorrection, correction)
        }
        predictedState = state
        return ReconciliationReport(
            acknowledgedSequence = acknowledgedSequence,
            replayedInputs = pending.size,
            correctionDistance = correction,
            snapped = correction > snapThreshold,
            state = state,
        )
    }

    /** Hard reset (respawn, level load). */
    public fun reset(state: PredictedState) {
        predictedState = state
        pending.clear()
        lastAcknowledgedSequence = nextSequence - 1
    }
}

/**
 * Server-side input buffer for one client: accepts out-of-order/redundant
 * commands, yields them in sequence, and repeats the last input when a
 * packet is lost so the simulation never stalls.
 */
public class ServerInputBuffer(
    public val maxBuffered: Int = 128,
) {
    private val buffered: MutableMap<Int, InputCommand> = mutableMapOf()
    private var nextExpected: Int = 1
    private var lastConsumed: InputCommand? = null

    public var duplicatesDropped: Int = 0
        private set
    public var starvedTicks: Int = 0
        private set

    init {
        require(maxBuffered > 0) { "maxBuffered must be > 0" }
    }

    public val lastAcknowledgedSequence: Int get() = nextExpected - 1
    public val bufferedCount: Int get() = buffered.size

    /** Returns how many commands were newly accepted. */
    public fun receive(commands: List<InputCommand>): Int {
        var accepted = 0
        for (command in commands) {
            when {
                command.sequence < nextExpected -> duplicatesDropped++
                buffered.containsKey(command.sequence) -> duplicatesDropped++
                buffered.size >= maxBuffered -> Unit
                else -> {
                    buffered[command.sequence] = command
                    accepted++
                }
            }
        }
        return accepted
    }

    /**
     * Next command to simulate. When the expected sequence is missing but
     * later ones exist (loss), the last consumed input repeats and the
     * missing sequence is skipped after [skipAfterStarved] starved ticks.
     */
    public fun consumeForTick(skipAfterStarved: Int = 3): InputCommand? {
        val next = buffered.remove(nextExpected)
        if (next != null) {
            nextExpected++
            lastConsumed = next
            starvedTicks = 0
            return next
        }
        if (buffered.isEmpty()) return lastConsumed
        starvedTicks++
        if (starvedTicks >= skipAfterStarved) {
            // Give up on the lost sequence; jump to the oldest buffered.
            nextExpected = buffered.keys.min()
            starvedTicks = 0
            return consumeForTick(skipAfterStarved)
        }
        return lastConsumed
    }
}

/** One historical entity transform for lag compensation. */
public data class HistorySample(
    public val tick: Long,
    public val position: Vec3,
    public val radius: Float,
)

/**
 * Ring buffer of entity positions by tick. The server records every tick;
 * when a shot arrives it rewinds targets to the tick the shooter was
 * rendering (their view time), tests the shot there, then restores.
 */
public class EntityHistory(
    public val capacityTicks: Int = 128,
) {
    private val samples: MutableMap<Int, ArrayDeque<HistorySample>> = mutableMapOf()

    init {
        require(capacityTicks > 0) { "capacity must be > 0" }
    }

    public fun record(
        entityId: Int,
        tick: Long,
        position: Vec3,
        radius: Float,
    ) {
        require(radius > 0f) { "radius must be > 0" }
        val deque = samples.getOrPut(entityId) { ArrayDeque() }
        if (deque.isNotEmpty() && tick <= deque.last().tick) return
        deque.addLast(HistorySample(tick, position, radius))
        while (deque.size > capacityTicks) deque.removeFirst()
    }

    public fun forget(entityId: Int) {
        samples.remove(entityId)
    }

    public fun entityIds(): List<Int> = samples.keys.sorted()

    /** Interpolated position at [tick], clamped to the recorded range. */
    public fun positionAt(
        entityId: Int,
        tick: Long,
    ): HistorySample? {
        val deque = samples[entityId] ?: return null
        if (deque.isEmpty()) return null
        if (tick <= deque.first().tick) return deque.first()
        if (tick >= deque.last().tick) return deque.last()
        var previous = deque.first()
        for (sample in deque) {
            if (sample.tick >= tick) {
                val span = (sample.tick - previous.tick).toFloat()
                val fraction = if (span <= 0f) 0f else (tick - previous.tick) / span
                return HistorySample(
                    tick = tick,
                    position = previous.position.lerp(sample.position, fraction),
                    radius = previous.radius + (sample.radius - previous.radius) * fraction,
                )
            }
            previous = sample
        }
        return deque.last()
    }

    public fun oldestTick(entityId: Int): Long? = samples[entityId]?.firstOrNull()?.tick

    public fun newestTick(entityId: Int): Long? = samples[entityId]?.lastOrNull()?.tick
}

public data class ShotValidation(
    public val hit: Boolean,
    public val entityId: Int?,
    public val distanceAlongRay: Float,
    public val rewoundTicks: Long,
    public val clampedRewind: Boolean,
)

/**
 * Validates hitscan shots against rewound history. Rewind is clamped to
 * [maxRewindTicks] so high-ping players cannot shoot far into the past.
 */
public class LagCompensatedHitscan(
    public val history: EntityHistory,
    public val maxRewindTicks: Long = 30,
) {
    init {
        require(maxRewindTicks >= 0) { "maxRewindTicks must be >= 0" }
    }

    public fun validateShot(
        shooterEntityId: Int,
        origin: Vec3,
        direction: Vec3,
        maxDistance: Float,
        shooterViewTick: Long,
        serverTick: Long,
    ): ShotValidation {
        require(direction.lengthSquared() > 1e-9f) { "shot direction must be non-zero" }
        require(maxDistance > 0f) { "maxDistance must be > 0" }
        val requestedRewind = max(0L, serverTick - shooterViewTick)
        val rewind = min(requestedRewind, maxRewindTicks)
        val effectiveTick = serverTick - rewind
        val rayDirection = direction.normalized()
        var bestEntity: Int? = null
        var bestDistance = Float.MAX_VALUE
        for (entityId in history.entityIds()) {
            if (entityId == shooterEntityId) continue
            val sample = history.positionAt(entityId, effectiveTick) ?: continue
            val distance =
                raySphereDistance(origin, rayDirection, sample.position, sample.radius)
                    ?: continue
            if (distance in 0f..maxDistance && distance < bestDistance) {
                bestDistance = distance
                bestEntity = entityId
            }
        }
        return ShotValidation(
            hit = bestEntity != null,
            entityId = bestEntity,
            distanceAlongRay = if (bestEntity == null) -1f else bestDistance,
            rewoundTicks = rewind,
            clampedRewind = requestedRewind > maxRewindTicks,
        )
    }

    /** Nearest ray/sphere intersection distance, or null. */
    public fun raySphereDistance(
        origin: Vec3,
        direction: Vec3,
        center: Vec3,
        radius: Float,
    ): Float? {
        val toCenter = center - origin
        val projection = toCenter.dot(direction)
        val distanceSquared = toCenter.lengthSquared() - projection * projection
        val radiusSquared = radius * radius
        if (distanceSquared > radiusSquared) return null
        val halfChord = kotlin.math.sqrt(radiusSquared - distanceSquared)
        val near = projection - halfChord
        if (near >= 0f) return near
        val far = projection + halfChord
        return if (far >= 0f) 0f else null
    }
}

/**
 * Snapshot interpolation for remote entities: render them slightly in the
 * past, interpolating between the two snapshots bracketing render time;
 * extrapolate briefly (capped) when packets stall.
 */
public class SnapshotInterpolator(
    public val interpolationDelayTicks: Long = 6,
    public val maxExtrapolationTicks: Long = 12,
) {
    private val snapshots: MutableMap<Int, ArrayDeque<HistorySample>> = mutableMapOf()

    init {
        require(interpolationDelayTicks >= 0) { "delay must be >= 0" }
        require(maxExtrapolationTicks >= 0) { "extrapolation cap must be >= 0" }
    }

    public fun addSnapshot(
        entityId: Int,
        tick: Long,
        position: Vec3,
    ) {
        val deque = snapshots.getOrPut(entityId) { ArrayDeque() }
        if (deque.isNotEmpty() && tick <= deque.last().tick) return
        deque.addLast(HistorySample(tick, position, 0f))
        while (deque.size > 64) deque.removeFirst()
    }

    public fun remove(entityId: Int) {
        snapshots.remove(entityId)
    }

    /** Render position at [serverTickNow] (minus the interpolation delay). */
    public fun sample(
        entityId: Int,
        serverTickNow: Long,
    ): Vec3? {
        val deque = snapshots[entityId] ?: return null
        if (deque.isEmpty()) return null
        val renderTick = serverTickNow - interpolationDelayTicks
        if (renderTick <= deque.first().tick) return deque.first().position
        if (renderTick >= deque.last().tick) {
            // Extrapolate from the last two snapshots, capped.
            if (deque.size < 2) return deque.last().position
            val last = deque.last()
            val previous = deque[deque.size - 2]
            val span = (last.tick - previous.tick).toFloat()
            if (span <= 0f) return last.position
            val ahead = min(renderTick - last.tick, maxExtrapolationTicks).toFloat()
            val velocity = (last.position - previous.position) * (1f / span)
            return last.position + velocity * ahead
        }
        var previous = deque.first()
        for (sample in deque) {
            if (sample.tick >= renderTick) {
                val span = (sample.tick - previous.tick).toFloat()
                val fraction = if (span <= 0f) 0f else (renderTick - previous.tick) / span
                return previous.position.lerp(sample.position, fraction)
            }
            previous = sample
        }
        return deque.last().position
    }

    /** How far behind the newest snapshot rendering currently is, in ticks. */
    public fun renderLagTicks(
        entityId: Int,
        serverTickNow: Long,
    ): Long? {
        val newest = snapshots[entityId]?.lastOrNull()?.tick ?: return null
        return newest - (serverTickNow - interpolationDelayTicks)
    }
}
