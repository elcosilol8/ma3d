package dev.ma3d.animation

import kotlin.math.min

/**
 * Animation level-of-detail scheduling under a per-frame update budget.
 *
 * Distant or unimportant actors do not need a fresh pose every tick: their
 * [Animator] updates at half or quarter rate with accumulated delta time, so
 * clip timing stays correct while pose evaluation cost drops. Frozen actors
 * keep their last pose (off-screen crowds, culled rooms).
 *
 * Scheduling is deterministic: tier assignment is a pure function of
 * distance/importance, phase offsets derive from the actor id, and budget
 * admission sorts by (priority desc, id asc). A replay therefore evaluates
 * exactly the same poses on the same ticks as the original run, which is
 * what allows animation state to participate in state hashes.
 */

public enum class AnimLodTier(
    public val updateDivisor: Int,
) {
    FULL(1),
    HALF(2),
    QUARTER(4),
    FROZEN(Int.MAX_VALUE),
    ;

    public fun updatesOn(
        frameIndex: Long,
        phaseOffset: Int,
    ): Boolean {
        if (this == FROZEN) return false
        if (updateDivisor == 1) return true
        return (frameIndex + phaseOffset) % updateDivisor == 0L
    }
}

/** Distance/importance thresholds mapping an actor to a tier. */
public data class AnimLodPolicy(
    public val fullRateDistance: Float = 18f,
    public val halfRateDistance: Float = 36f,
    public val quarterRateDistance: Float = 64f,
    /** Importance at/above which an actor always updates at full rate. */
    public val heroImportance: Float = 0.9f,
) {
    init {
        require(fullRateDistance > 0f) { "fullRateDistance must be > 0" }
        require(halfRateDistance > fullRateDistance) { "halfRateDistance must exceed fullRateDistance" }
        require(quarterRateDistance > halfRateDistance) {
            "quarterRateDistance must exceed halfRateDistance"
        }
        require(heroImportance in 0f..1f) { "heroImportance must be in [0, 1]" }
    }

    public fun tierFor(
        distance: Float,
        importance: Float,
    ): AnimLodTier {
        require(distance.isFinite() && distance >= 0f) { "distance must be >= 0, got $distance" }
        require(importance.isFinite()) { "importance must be finite" }
        if (importance >= heroImportance) return AnimLodTier.FULL
        // Important actors get one tier of grace at each boundary.
        val grace = if (importance >= 0.5f) 1.5f else 1.0f
        return when {
            distance <= fullRateDistance * grace -> AnimLodTier.FULL
            distance <= halfRateDistance * grace -> AnimLodTier.HALF
            distance <= quarterRateDistance * grace -> AnimLodTier.QUARTER
            else -> AnimLodTier.FROZEN
        }
    }
}

/** One scheduled actor: its animator, tier, accumulated time and last pose. */
public class LodAnimator(
    public val id: Int,
    public val animator: Animator,
    public var importance: Float = 0f,
) {
    init {
        require(id >= 0) { "actor id must be >= 0" }
        require(importance.isFinite()) { "importance must be finite" }
    }

    public var tier: AnimLodTier = AnimLodTier.FULL
        internal set

    /** Deterministic phase so quarter-rate actors spread across frames. */
    public val phaseOffset: Int = id % 4

    public var accumulatedSeconds: Float = 0f
        private set

    public var lastPose: Pose? = null
        private set

    public var updateCount: Long = 0L
        private set

    public var skippedCount: Long = 0L
        private set

    public var lastUpdateFrame: Long = -1L
        private set

    /**
     * Priority for budget admission: importance dominates, then tier
     * (full-rate actors first), then staleness. Higher wins.
     */
    public fun priority(frameIndex: Long): Double {
        val tierWeight =
            when (tier) {
                AnimLodTier.FULL -> 3.0
                AnimLodTier.HALF -> 2.0
                AnimLodTier.QUARTER -> 1.0
                AnimLodTier.FROZEN -> 0.0
            }
        val staleness = if (lastUpdateFrame < 0L) 100.0 else (frameIndex - lastUpdateFrame).toDouble()
        return importance * 100.0 + tierWeight * 10.0 + min(staleness, 50.0)
    }

    internal fun accumulate(dt: Float) {
        accumulatedSeconds += dt
    }

    internal fun evaluate(frameIndex: Long): Pose {
        // Cap catch-up so a long-frozen actor does not fast-forward through
        // a whole clip in one pose when it comes back into range.
        val dt = min(accumulatedSeconds, MAX_CATCH_UP_SECONDS)
        accumulatedSeconds = 0f
        val pose = animator.update(dt)
        lastPose = pose
        updateCount++
        lastUpdateFrame = frameIndex
        return pose
    }

    internal fun noteSkipped() {
        skippedCount++
    }

    public companion object {
        public const val MAX_CATCH_UP_SECONDS: Float = 0.25f
    }
}

/** Per-frame outcome of [AnimLodScheduler.update]. */
public data class AnimLodFrameStats(
    public val frameIndex: Long,
    public val registered: Int,
    public val updated: Int,
    public val deferredByTier: Int,
    public val deferredByBudget: Int,
    public val frozen: Int,
) {
    public fun toLine(): String =
        "animLod frame=$frameIndex registered=$registered updated=$updated " +
            "deferredTier=$deferredByTier deferredBudget=$deferredByBudget frozen=$frozen"
}

/**
 * Owns the set of scheduled animators and enforces [maxUpdatesPerFrame].
 * The game reports each actor's distance to the camera (or hero) per frame
 * via [setDistance]; [update] then evaluates the admitted subset and
 * returns fresh poses by actor id. Actors not evaluated keep
 * [LodAnimator.lastPose].
 */
public class AnimLodScheduler(
    public val policy: AnimLodPolicy = AnimLodPolicy(),
    public val maxUpdatesPerFrame: Int = Int.MAX_VALUE,
) {
    init {
        require(maxUpdatesPerFrame > 0) { "maxUpdatesPerFrame must be positive" }
    }

    private val actors: MutableMap<Int, LodAnimator> = mutableMapOf()
    private val distances: MutableMap<Int, Float> = mutableMapOf()

    public var framesUpdated: Long = 0L
        private set

    public var totalPoseEvaluations: Long = 0L
        private set

    public var totalDeferredByBudget: Long = 0L
        private set

    public val registeredCount: Int get() = actors.size

    public fun register(
        id: Int,
        animator: Animator,
        importance: Float = 0f,
    ): LodAnimator {
        require(id !in actors) { "animator id $id already registered" }
        val lod = LodAnimator(id, animator, importance)
        actors[id] = lod
        distances[id] = 0f
        return lod
    }

    public fun unregister(id: Int): Boolean {
        distances.remove(id)
        return actors.remove(id) != null
    }

    public fun actor(id: Int): LodAnimator = actors[id] ?: throw IllegalArgumentException("unknown animator id $id")

    public fun setDistance(
        id: Int,
        distance: Float,
    ) {
        require(id in actors) { "unknown animator id $id" }
        require(distance.isFinite() && distance >= 0f) { "distance must be >= 0, got $distance" }
        distances[id] = distance
    }

    public fun setImportance(
        id: Int,
        importance: Float,
    ) {
        actor(id).importance = importance
    }

    /** Tier an actor would get at its current distance/importance. */
    public fun tierOf(id: Int): AnimLodTier {
        val lod = actor(id)
        return policy.tierFor(distances[id] ?: 0f, lod.importance)
    }

    /**
     * Advances scheduling by one frame of [dtSeconds]. Returns fresh poses
     * for actors evaluated this frame, keyed by id in ascending order.
     */
    public fun update(
        frameIndex: Long,
        dtSeconds: Float,
    ): Map<Int, Pose> {
        require(frameIndex >= 0L) { "frameIndex must be >= 0" }
        require(dtSeconds.isFinite() && dtSeconds >= 0f) { "dtSeconds must be >= 0" }
        framesUpdated++
        var frozen = 0
        var deferredByTier = 0
        val candidates = mutableListOf<LodAnimator>()
        for (lod in actors.values.sortedBy { it.id }) {
            lod.tier = policy.tierFor(distances[lod.id] ?: 0f, lod.importance)
            if (lod.tier == AnimLodTier.FROZEN && lod.lastPose != null) {
                frozen++
                lod.noteSkipped()
                continue
            }
            lod.accumulate(dtSeconds)
            // An actor with no pose yet always evaluates once, even frozen:
            // rendering needs a pose before it can cull by bounds.
            val due = lod.lastPose == null || lod.tier.updatesOn(frameIndex, lod.phaseOffset)
            if (due) {
                candidates.add(lod)
            } else {
                deferredByTier++
                lod.noteSkipped()
            }
        }
        val admitted =
            if (candidates.size <= maxUpdatesPerFrame) {
                candidates
            } else {
                candidates
                    .sortedWith(
                        compareByDescending<LodAnimator> { it.priority(frameIndex) }
                            .thenBy { it.id },
                    ).take(maxUpdatesPerFrame)
            }
        val admittedIds = admitted.map { it.id }.toSet()
        var deferredByBudget = 0
        for (candidate in candidates) {
            if (candidate.id !in admittedIds) {
                deferredByBudget++
                candidate.noteSkipped()
            }
        }
        totalDeferredByBudget += deferredByBudget
        val poses = sortedMapOf<Int, Pose>()
        for (lod in admitted.sortedBy { it.id }) {
            poses[lod.id] = lod.evaluate(frameIndex)
            totalPoseEvaluations++
        }
        lastStats =
            AnimLodFrameStats(
                frameIndex = frameIndex,
                registered = actors.size,
                updated = admitted.size,
                deferredByTier = deferredByTier,
                deferredByBudget = deferredByBudget,
                frozen = frozen,
            )
        return poses
    }

    public var lastStats: AnimLodFrameStats? = null
        private set

    /** Tier histogram at current distances, for budget reports. */
    public fun tierHistogram(): Map<AnimLodTier, Int> {
        val histogram = mutableMapOf<AnimLodTier, Int>()
        for (lod in actors.values) {
            val tier = policy.tierFor(distances[lod.id] ?: 0f, lod.importance)
            histogram[tier] = (histogram[tier] ?: 0) + 1
        }
        return histogram
    }

    public fun report(): String {
        val histogram = tierHistogram()
        val tiers =
            AnimLodTier.entries.joinToString(" ") { tier -> "$tier=${histogram[tier] ?: 0}" }
        return "animLod registered=$registeredCount frames=$framesUpdated " +
            "evaluations=$totalPoseEvaluations deferredByBudget=$totalDeferredByBudget $tiers"
    }
}
