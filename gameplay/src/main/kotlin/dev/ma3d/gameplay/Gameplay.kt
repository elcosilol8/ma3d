package dev.ma3d.gameplay

import dev.ma3d.math.Vec3

/** Locomotion states for the placeholder character rig. */
public enum class LocomotionState { IDLE, WALK, RUN, AIRBORNE }

/**
 * Animation state machine driven by speed and grounded flag, with blend
 * weights that move deterministically toward the active state.
 */
public class LocomotionAnimator(
    public val walkSpeed: Float = 1.5f,
    public val runSpeed: Float = 4.5f,
    public val blendRate: Float = 6f,
) {
    public var state: LocomotionState = LocomotionState.IDLE
        private set

    private val weights =
        mutableMapOf<LocomotionState, Float>(
            LocomotionState.IDLE to 1f,
            LocomotionState.WALK to 0f,
            LocomotionState.RUN to 0f,
            LocomotionState.AIRBORNE to 0f,
        )

    public fun update(
        horizontalSpeed: Float,
        grounded: Boolean,
        dtSeconds: Float,
    ) {
        state =
            when {
                !grounded -> LocomotionState.AIRBORNE
                horizontalSpeed >= runSpeed -> LocomotionState.RUN
                horizontalSpeed >= walkSpeed * 0.25f -> LocomotionState.WALK
                else -> LocomotionState.IDLE
            }
        val step = (blendRate * dtSeconds).coerceIn(0f, 1f)
        for (key in weights.keys.toList()) {
            val target = if (key == state) 1f else 0f
            weights[key] = weights.getValue(key) + (target - weights.getValue(key)) * step
        }
    }

    public fun weightOf(state: LocomotionState): Float = weights.getValue(state)
}

/** A rotating pickup with a trigger radius; collected once, then respawns on a timer. */
public class Pickup(
    public var position: Vec3,
    public val radius: Float = 0.75f,
    public val respawnSeconds: Float = 5f,
    public val value: Int = 1,
) {
    public var collected: Boolean = false
        private set

    public var rotationRadians: Float = 0f
        private set

    private var respawnTimer: Float = 0f

    /** Advances rotation/respawn. Returns true on the tick it respawns. */
    public fun update(dtSeconds: Float): Boolean {
        rotationRadians += dtSeconds * 2.5f
        if (collected) {
            respawnTimer -= dtSeconds
            if (respawnTimer <= 0f) {
                collected = false
                return true
            }
        }
        return false
    }

    /** Attempts collection by a character at [characterPosition]. */
    public fun tryCollect(characterPosition: Vec3): Boolean {
        if (collected) return false
        if (characterPosition.distanceTo(position) > radius) return false
        collected = true
        respawnTimer = respawnSeconds
        return true
    }
}

/** HUD counter model: score, message queue with expiry, deterministic. */
public class HudModel {
    public var score: Int = 0
        private set

    private data class Message(
        val text: String,
        var remainingSeconds: Float,
    )

    private val messages = mutableListOf<Message>()

    public fun addScore(points: Int) {
        score += points
    }

    public fun showMessage(
        text: String,
        seconds: Float = 2.5f,
    ) {
        messages.add(Message(text, seconds))
    }

    public fun update(dtSeconds: Float) {
        val iterator = messages.iterator()
        while (iterator.hasNext()) {
            val message = iterator.next()
            message.remainingSeconds -= dtSeconds
            if (message.remainingSeconds <= 0f) iterator.remove()
        }
    }

    public fun visibleMessages(): List<String> = messages.map { it.text }

    public fun scoreLine(): String = "Score: $score"
}
