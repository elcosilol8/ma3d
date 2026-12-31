package dev.ma3d.physics

import dev.ma3d.math.Vec3

/**
 * Trigger volumes with deterministic enter/exit events, for pickups and zones
 * in the vertical slice.
 *
 * Determinism contract: volumes and actors are always processed in ascending
 * id order, and each [TriggerSystem.update] returns its events sorted by
 * (volumeId, actorId). Removing an actor or a volume while an overlap is
 * active produces the matching EXIT on the next update. No hash-map iteration
 * is involved; the previous-overlap set is a sorted list.
 */

public enum class TriggerEventType {
    ENTER,
    EXIT,
}

public data class TriggerEvent(
    public val type: TriggerEventType,
    public val volumeId: Int,
    public val actorId: Int,
    /** Simulation step the caller passed to [TriggerSystem.update]. */
    public val step: Long,
)

/** A trigger volume: an AABB or a sphere, identified by a caller-chosen id. */
public sealed interface TriggerVolume {
    public val id: Int

    /** True when [capsule] overlaps the volume (touching counts as inside). */
    public fun overlaps(capsule: Capsule): Boolean

    /** True when [point] is inside the volume (boundary counts as inside). */
    public fun contains(point: Vec3): Boolean
}

public data class AabbTrigger(
    public override val id: Int,
    public val aabb: Aabb,
) : TriggerVolume {
    init {
        require(id >= 0) { "trigger id must be >= 0, got $id" }
    }

    public override fun overlaps(capsule: Capsule): Boolean = Geom.segmentAabbDistance(capsule.start, capsule.end, aabb) <= capsule.radius

    public override fun contains(point: Vec3): Boolean = aabb.contains(point)
}

public data class SphereTrigger(
    public override val id: Int,
    public val sphere: Sphere,
) : TriggerVolume {
    init {
        require(id >= 0) { "trigger id must be >= 0, got $id" }
    }

    public override fun overlaps(capsule: Capsule): Boolean {
        val axisPoint = capsule.closestPointOnAxis(sphere.center)
        return axisPoint.distanceTo(sphere.center) <= capsule.radius + sphere.radius
    }

    public override fun contains(point: Vec3): Boolean = point.distanceTo(sphere.center) <= sphere.radius
}

/** An actor tested against trigger volumes each update (e.g. the character). */
public data class TriggerActor(
    public val id: Int,
    public val capsule: Capsule,
) {
    init {
        require(id >= 0) { "actor id must be >= 0, got $id" }
    }
}

/**
 * Tracks overlaps between registered volumes and the actors supplied to each
 * [update]. Typical slice usage: after the character's fixed step, call
 * update(stepCount, listOf(TriggerActor(0, character.capsule()))) and react to
 * ENTER events (collect pickup, open door, ...).
 */
public class TriggerSystem {
    private val volumes: MutableList<TriggerVolume> = mutableListOf()
    private var previousOverlaps: List<Pair<Int, Int>> = emptyList()

    public fun addVolume(volume: TriggerVolume) {
        require(volumes.none { it.id == volume.id }) { "duplicate trigger id ${volume.id}" }
        volumes.add(volume)
        volumes.sortBy { it.id }
    }

    /** Removes a volume; an active overlap emits EXIT on the next update. */
    public fun removeVolume(id: Int): Boolean = volumes.removeAll { it.id == id }

    /** Registered volumes, ascending by id (snapshot copy). */
    public fun volumes(): List<TriggerVolume> = volumes.toList()

    /** True when (volumeId, actorId) overlapped at the last update. */
    public fun isInside(
        volumeId: Int,
        actorId: Int,
    ): Boolean = previousOverlaps.any { it.first == volumeId && it.second == actorId }

    /**
     * Recomputes overlaps for [actors] at simulation [step] and returns the
     * ENTER/EXIT events since the previous update, sorted by
     * (volumeId, actorId). Actor ids must be unique within one update.
     */
    public fun update(
        step: Long,
        actors: List<TriggerActor>,
    ): List<TriggerEvent> {
        val sortedActors = actors.sortedBy { it.id }
        for (i in 1 until sortedActors.size) {
            require(sortedActors[i].id != sortedActors[i - 1].id) {
                "duplicate actor id ${sortedActors[i].id} in one update"
            }
        }
        val current = mutableListOf<Pair<Int, Int>>()
        for (volume in volumes) {
            for (actor in sortedActors) {
                if (volume.overlaps(actor.capsule)) {
                    current.add(volume.id to actor.id)
                }
            }
        }
        val events = mutableListOf<TriggerEvent>()
        for (pair in current) {
            if (pair !in previousOverlaps) {
                events.add(TriggerEvent(TriggerEventType.ENTER, pair.first, pair.second, step))
            }
        }
        for (pair in previousOverlaps) {
            if (pair !in current) {
                events.add(TriggerEvent(TriggerEventType.EXIT, pair.first, pair.second, step))
            }
        }
        events.sortWith(compareBy({ it.volumeId }, { it.actorId }, { it.type.ordinal }))
        previousOverlaps = current
        return events
    }
}
