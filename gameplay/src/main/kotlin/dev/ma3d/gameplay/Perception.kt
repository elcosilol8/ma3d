package dev.ma3d.gameplay

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.min

/**
 * AI perception: vision cones with line-of-sight occlusion, hearing with
 * distance attenuation, stimulus memory with decay and alert levels.
 *
 * Occlusion is supplied by the caller as a segment-blocked predicate (the
 * game wires it to physics raycasts), which keeps this module free of a
 * physics dependency while remaining fully testable with synthetic walls.
 */

public enum class SenseKind { SIGHT, HEARING, TOUCH, DAMAGE }

public data class Stimulus(
    public val sourceId: Int,
    public val kind: SenseKind,
    public val position: Vec3,
    /** 0..1 perceived strength at detection time. */
    public val strength: Float,
    /** Simulation time of detection (seconds, caller clock). */
    public val time: Float,
) {
    init {
        require(strength.isFinite() && strength in 0f..1f) {
            "strength must be in [0, 1], got $strength"
        }
        require(position.isFinite()) { "position must be finite" }
    }
}

/** What an agent remembers about one perceived entity. */
public class PerceptionMemory(
    public val sourceId: Int,
) {
    public var lastKnownPosition: Vec3 = Vec3.ZERO
        internal set
    public var lastSeenTime: Float = -Float.MAX_VALUE
        internal set
    public var lastHeardTime: Float = -Float.MAX_VALUE
        internal set
    public var awareness: Float = 0f
        internal set
    public var currentlyVisible: Boolean = false
        internal set

    /** Seconds since the entity was last seen, or +Inf when never. */
    public fun timeSinceSeen(now: Float): Float = if (lastSeenTime == -Float.MAX_VALUE) Float.POSITIVE_INFINITY else now - lastSeenTime

    public fun timeSinceHeard(now: Float): Float =
        if (lastHeardTime == -Float.MAX_VALUE) {
            Float.POSITIVE_INFINITY
        } else {
            now - lastHeardTime
        }

    /** Position uncertainty grows with time since last seen (search radius). */
    public fun searchRadius(
        now: Float,
        targetMaxSpeed: Float,
    ): Float {
        val elapsed = timeSinceSeen(now)
        if (elapsed.isInfinite()) return Float.POSITIVE_INFINITY
        return max(0f, elapsed) * targetMaxSpeed
    }
}

public enum class AlertLevel { UNAWARE, SUSPICIOUS, ALERTED, COMBAT }

public class Perception(
    /** Eye position is supplied per update; these are sensor parameters. */
    public val viewDistance: Float = 30f,
    /** Half-angle of the vision cone in radians. */
    public val viewHalfAngle: Float = 1.0f,
    /** Distance at which targets are seen regardless of cone (proximity). */
    public val proximityRadius: Float = 2f,
    public val hearingRadius: Float = 20f,
    /** Awareness gain per second at full visibility. */
    public val awarenessGainRate: Float = 1.5f,
    /** Awareness decay per second when nothing is perceived. */
    public val awarenessDecayRate: Float = 0.1f,
    /** Seconds a memory is kept after awareness reaches zero. */
    public val memoryDuration: Float = 30f,
) {
    private val memories: MutableMap<Int, PerceptionMemory> = mutableMapOf()

    public var alertLevel: AlertLevel = AlertLevel.UNAWARE
        private set

    /** Highest current awareness across memories, 0..1. */
    public var awareness: Float = 0f
        private set

    init {
        require(viewDistance > 0f && hearingRadius > 0f && proximityRadius >= 0f) {
            "perception radii invalid"
        }
        require(viewHalfAngle in 0f..3.1415927f) {
            "viewHalfAngle must be in [0, pi], got $viewHalfAngle"
        }
        require(awarenessGainRate > 0f && awarenessDecayRate >= 0f) {
            "awareness rates invalid"
        }
        require(memoryDuration > 0f) { "memoryDuration must be > 0" }
    }

    public fun memoryOf(sourceId: Int): PerceptionMemory? = memories[sourceId]

    public fun memories(): List<PerceptionMemory> = memories.values.sortedBy { it.sourceId }

    public fun forget(sourceId: Int): Boolean = memories.remove(sourceId) != null

    public fun forgetAll() {
        memories.clear()
        awareness = 0f
        alertLevel = AlertLevel.UNAWARE
    }

    /**
     * Pure visibility test: range + cone + line of sight.
     * [isBlocked] returns true when the segment eye->target is occluded.
     */
    public fun canSee(
        eye: Vec3,
        facing: Vec3,
        target: Vec3,
        isBlocked: (Vec3, Vec3) -> Boolean = { _, _ -> false },
    ): Boolean {
        val delta = target - eye
        val distance = delta.length()
        if (distance > viewDistance) return false
        if (distance > proximityRadius) {
            if (facing.lengthSquared() < 1e-12f) return false
            val cosAngle = facing.normalized().dot(delta / distance)
            val angle = acos(cosAngle.coerceIn(-1f, 1f))
            if (angle > viewHalfAngle) return false
        }
        if (distance > 1e-9f && isBlocked(eye, target)) return false
        return true
    }

    /** Visibility strength 0..1: closer and more central = stronger. */
    public fun visibilityStrength(
        eye: Vec3,
        facing: Vec3,
        target: Vec3,
    ): Float {
        val delta = target - eye
        val distance = delta.length()
        if (distance > viewDistance) return 0f
        val distanceFactor = 1f - distance / viewDistance
        if (distance <= proximityRadius || facing.lengthSquared() < 1e-12f) {
            return distanceFactor.coerceIn(0f, 1f)
        }
        val cosAngle = facing.normalized().dot(delta / distance)
        val angle = acos(cosAngle.coerceIn(-1f, 1f))
        if (angle > viewHalfAngle) return 0f
        val angleFactor = 1f - angle / viewHalfAngle
        return (0.35f + 0.65f * angleFactor) * (0.3f + 0.7f * distanceFactor)
    }

    /** Hearing strength for a sound of [loudness] (0..1 at source) at [distance]. */
    public fun hearingStrength(
        distance: Float,
        loudness: Float,
    ): Float {
        require(distance >= 0f) { "distance must be >= 0" }
        val effectiveRadius = hearingRadius * loudness.coerceIn(0f, 1f)
        if (effectiveRadius <= 0f || distance >= effectiveRadius) return 0f
        return (1f - distance / effectiveRadius).coerceIn(0f, 1f)
    }

    /**
     * Feeds one stimulus into memory. Sight raises awareness toward 1 at
     * [awarenessGainRate] scaled by strength; hearing raises it partially
     * (capped at suspicious unless very loud/close). Damage maxes awareness.
     */
    public fun perceive(
        stimulus: Stimulus,
        dt: Float,
    ) {
        require(dt >= 0f) { "dt must be >= 0" }
        val memory =
            memories.getOrPut(stimulus.sourceId) {
                PerceptionMemory(stimulus.sourceId)
            }
        memory.lastKnownPosition = stimulus.position
        when (stimulus.kind) {
            SenseKind.SIGHT -> {
                memory.lastSeenTime = stimulus.time
                memory.currentlyVisible = true
                memory.awareness =
                    min(
                        1f,
                        memory.awareness + awarenessGainRate * stimulus.strength * dt,
                    )
                if (stimulus.strength > 0.9f && dt > 0f) {
                    // Point-blank clear sight is effectively instant.
                    memory.awareness = max(memory.awareness, 0.85f)
                }
            }
            SenseKind.HEARING -> {
                memory.lastHeardTime = stimulus.time
                val cap = if (stimulus.strength > 0.8f) 0.75f else 0.45f
                memory.awareness =
                    min(
                        cap,
                        memory.awareness + awarenessGainRate * stimulus.strength * dt,
                    )
            }
            SenseKind.TOUCH -> {
                memory.lastSeenTime = stimulus.time
                memory.currentlyVisible = true
                memory.awareness = 1f
            }
            SenseKind.DAMAGE -> {
                memory.awareness = 1f
            }
        }
        recomputeAlert()
    }

    /**
     * Convenience update: tests every candidate for sight, feeds stimuli,
     * decays awareness of unseen memories and prunes stale ones.
     * Returns the ids currently visible.
     */
    public fun updateVision(
        eye: Vec3,
        facing: Vec3,
        candidates: List<Pair<Int, Vec3>>,
        now: Float,
        dt: Float,
        isBlocked: (Vec3, Vec3) -> Boolean = { _, _ -> false },
    ): List<Int> {
        val visible = mutableListOf<Int>()
        val visibleIds = HashSet<Int>()
        for ((id, position) in candidates) {
            if (canSee(eye, facing, position, isBlocked)) {
                visible.add(id)
                visibleIds.add(id)
                perceive(
                    Stimulus(
                        id,
                        SenseKind.SIGHT,
                        position,
                        visibilityStrength(eye, facing, position),
                        now,
                    ),
                    dt,
                )
            }
        }
        for (memory in memories.values) {
            if (memory.sourceId !in visibleIds) {
                memory.currentlyVisible = false
            }
        }
        decay(now, dt)
        return visible.sorted()
    }

    /** Reports a sound; returns true when it was heard. */
    public fun hearSound(
        sourceId: Int,
        position: Vec3,
        listenerPosition: Vec3,
        loudness: Float,
        now: Float,
        dt: Float,
    ): Boolean {
        val distance = listenerPosition.distanceTo(position)
        val strength = hearingStrength(distance, loudness)
        if (strength <= 0f) return false
        perceive(Stimulus(sourceId, SenseKind.HEARING, position, strength, now), dt)
        return true
    }

    /** Decays awareness and prunes memories older than [memoryDuration]. */
    public fun decay(
        now: Float,
        dt: Float,
    ) {
        require(dt >= 0f) { "dt must be >= 0" }
        val iterator = memories.entries.iterator()
        while (iterator.hasNext()) {
            val memory = iterator.next().value
            if (!memory.currentlyVisible) {
                memory.awareness = max(0f, memory.awareness - awarenessDecayRate * dt)
            }
            val lastContact = max(memory.lastSeenTime, memory.lastHeardTime)
            val age =
                if (lastContact == -Float.MAX_VALUE) {
                    Float.POSITIVE_INFINITY
                } else {
                    now - lastContact
                }
            if (memory.awareness <= 0f && age > memoryDuration) {
                iterator.remove()
            }
        }
        recomputeAlert()
    }

    private fun recomputeAlert() {
        awareness = memories.values.maxOfOrNull { it.awareness } ?: 0f
        val anyVisible = memories.values.any { it.currentlyVisible }
        alertLevel =
            when {
                awareness >= 0.99f && anyVisible -> AlertLevel.COMBAT
                awareness >= 0.7f -> AlertLevel.ALERTED
                awareness >= 0.25f -> AlertLevel.SUSPICIOUS
                else -> AlertLevel.UNAWARE
            }
    }

    /** Most aware memory (the current focus), ties by lowest id. */
    public fun primaryTarget(): PerceptionMemory? =
        memories.values
            .filter { it.awareness > 0f }
            .sortedWith(
                compareByDescending<PerceptionMemory> { it.awareness }
                    .thenBy { it.sourceId },
            ).firstOrNull()

    public fun visibleTargets(): List<PerceptionMemory> = memories.values.filter { it.currentlyVisible }.sortedBy { it.sourceId }
}

/** Segment vs sphere/AABB occlusion helpers for wiring perception to a scene. */
public object Occlusion {
    /** True when segment a-b passes within [radius] of [centre]. */
    public fun segmentBlockedBySphere(
        a: Vec3,
        b: Vec3,
        centre: Vec3,
        radius: Float,
    ): Boolean {
        require(radius >= 0f) { "radius must be >= 0" }
        val ab = b - a
        val lengthSquared = ab.lengthSquared()
        if (lengthSquared < 1e-12f) return a.distanceTo(centre) <= radius
        val t = ((centre - a).dot(ab) / lengthSquared).coerceIn(0f, 1f)
        val closest = a + ab * t
        return closest.distanceTo(centre) <= radius
    }

    /** True when segment a-b intersects the axis-aligned box. */
    public fun segmentBlockedByAabb(
        a: Vec3,
        b: Vec3,
        min: Vec3,
        max: Vec3,
    ): Boolean {
        val direction = b - a
        var tMin = 0f
        var tMax = 1f
        val origins = listOf(a.x, a.y, a.z)
        val dirs = listOf(direction.x, direction.y, direction.z)
        val mins = listOf(min.x, min.y, min.z)
        val maxs = listOf(max.x, max.y, max.z)
        for (axis in 0..2) {
            if (abs(dirs[axis]) < 1e-12f) {
                if (origins[axis] < mins[axis] || origins[axis] > maxs[axis]) {
                    return false
                }
            } else {
                var t1 = (mins[axis] - origins[axis]) / dirs[axis]
                var t2 = (maxs[axis] - origins[axis]) / dirs[axis]
                if (t1 > t2) {
                    val tmp = t1
                    t1 = t2
                    t2 = tmp
                }
                tMin = max(tMin, t1)
                tMax = min(tMax, t2)
                if (tMin > tMax) return false
            }
        }
        return true
    }

    /** Builds an isBlocked predicate from sphere and box occluders. */
    public fun blocker(
        spheres: List<Pair<Vec3, Float>> = emptyList(),
        boxes: List<Pair<Vec3, Vec3>> = emptyList(),
    ): (Vec3, Vec3) -> Boolean =
        { a, b ->
            spheres.any { (centre, radius) -> segmentBlockedBySphere(a, b, centre, radius) } ||
                boxes.any { (min, max) -> segmentBlockedByAabb(a, b, min, max) }
        }
}
