package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Swept projectile queries: a fast projectile moves further in one tick
 * than its own radius, so discrete overlap tests tunnel through thin walls
 * and small targets. These helpers sweep the projectile sphere along its
 * tick segment and report hits in travel order, which is what piercing,
 * first-hit-wins and wall-occlusion rules need.
 *
 * All queries are pure and deterministic: ties break by target id, never by
 * container iteration order.
 *
 * [SweepTarget] is a spherical target a projectile can hit (actor, barrel,
 * crystal); [SweepHit] is one ordered hit along the segment.
 */
public data class SweepTarget(
    public val id: Int,
    public val center: Vec3,
    public val radius: Float,
) {
    init {
        require(radius > 0f) { "target radius must be > 0" }
        require(center.isFinite()) { "target center must be finite" }
    }
}

/** One swept hit. [fraction] is travel distance / segment length, 0..1. */
public data class SweepHit(
    public val targetId: Int,
    public val fraction: Float,
    public val distance: Float,
    public val point: Vec3,
    public val normal: Vec3,
    public val isWall: Boolean,
)

public object ProjectileSweep {
    /**
     * Sweeps a sphere of [radius] from [from] to [to] against spherical
     * [targets], returning every hit sorted by travel fraction (then id).
     * [maxHits] caps the list for piercing projectiles.
     */
    public fun sweepTargets(
        from: Vec3,
        to: Vec3,
        radius: Float,
        targets: List<SweepTarget>,
        maxHits: Int = Int.MAX_VALUE,
    ): List<SweepHit> {
        require(radius >= 0f) { "projectile radius must be >= 0" }
        require(maxHits > 0) { "maxHits must be positive" }
        val hits = mutableListOf<SweepHit>()
        for (target in targets) {
            val hit = sweepSphere(from, to, radius, target) ?: continue
            hits.add(hit)
        }
        return hits
            .sortedWith(compareBy<SweepHit> { it.fraction }.thenBy { it.targetId })
            .take(maxHits)
    }

    /** Sweeps against one spherical target; null when the segment misses. */
    public fun sweepSphere(
        from: Vec3,
        to: Vec3,
        radius: Float,
        target: SweepTarget,
    ): SweepHit? {
        val segment = to - from
        val segmentLength = segment.length()
        val combinedRadius = radius + target.radius
        val toCenter = target.center - from
        if (segmentLength < EPSILON) {
            return if (toCenter.length() <= combinedRadius) {
                SweepHit(target.id, 0f, 0f, from, -segment.normalizedOrUp(), isWall = false)
            } else {
                null
            }
        }
        val direction = segment / segmentLength
        // Solve |from + t*dir - center| = combinedRadius for smallest t >= 0.
        val projection = toCenter.dot(direction)
        val closestDistanceSquared =
            toCenter.lengthSquared() - projection * projection
        val radiusSquared = combinedRadius * combinedRadius
        if (closestDistanceSquared > radiusSquared) return null
        val halfChord = sqrt(max(0f, radiusSquared - closestDistanceSquared))
        var travel = projection - halfChord
        if (travel < 0f) {
            // Started inside (or touching) the target.
            if (toCenter.length() > combinedRadius) return null
            travel = 0f
        }
        if (travel > segmentLength) return null
        val point = from + direction * travel
        val normal = (point - target.center).normalizedOrUp()
        return SweepHit(
            targetId = target.id,
            fraction = travel / segmentLength,
            distance = travel,
            point = point,
            normal = normal,
            isWall = false,
        )
    }

    /**
     * Sweeps against static wall boxes (expanded by projectile radius),
     * returning the nearest wall hit. Uses the existing [Sweeps] collider
     * query per box; wall counts in a dungeon are modest and this runs
     * once per projectile per tick.
     */
    public fun sweepWalls(
        from: Vec3,
        to: Vec3,
        radius: Float,
        walls: List<Aabb>,
    ): SweepHit? {
        val displacement = to - from
        val segmentLength = displacement.length()
        if (segmentLength < EPSILON) return null
        var best: SweepHit? = null
        for ((index, wall) in walls.withIndex()) {
            // Cheap reject: segment AABB vs expanded wall.
            if (!segmentIntersectsAabb(from, to, wall.expanded(radius))) continue
            val collider = QueryCollider.ofAabb(index, wall)
            val hit = Sweeps.sphereVsCollider(from, radius, displacement, collider) ?: continue
            val candidate =
                SweepHit(
                    targetId = index,
                    fraction = (hit.distance / segmentLength).coerceIn(0f, 1f),
                    distance = hit.distance,
                    point = hit.point,
                    normal = hit.normal,
                    isWall = true,
                )
            if (best == null ||
                candidate.fraction < best.fraction ||
                (candidate.fraction == best.fraction && candidate.targetId < best.targetId)
            ) {
                best = candidate
            }
        }
        return best
    }

    /**
     * Full projectile step resolution: targets and walls together, in
     * travel order, stopping at the first wall (targets behind it are
     * occluded) and after [pierceCount] target hits.
     */
    public fun resolveStep(
        from: Vec3,
        to: Vec3,
        radius: Float,
        targets: List<SweepTarget>,
        walls: List<Aabb>,
        pierceCount: Int = 0,
    ): List<SweepHit> {
        require(pierceCount >= 0) { "pierceCount must be >= 0" }
        val wallHit = sweepWalls(from, to, radius, walls)
        val targetHits =
            sweepTargets(from, to, radius, targets)
                .filter { wallHit == null || it.fraction <= wallHit.fraction }
        val allowedTargets = targetHits.take(pierceCount + 1)
        val result = mutableListOf<SweepHit>()
        result.addAll(allowedTargets)
        // The wall is only reached if the projectile was not stopped by a
        // target first (piercing exhausted before the wall).
        val stoppedByTarget =
            allowedTargets.isNotEmpty() &&
                allowedTargets.size == pierceCount + 1 &&
                targetHits.size > pierceCount
        if (wallHit != null && !stoppedByTarget) {
            result.add(wallHit)
        }
        return result.sortedWith(
            compareBy<SweepHit> { it.fraction }.thenBy { it.isWall }.thenBy { it.targetId },
        )
    }

    /** Segment vs AABB slab test, for broadphase rejection. */
    public fun segmentIntersectsAabb(
        from: Vec3,
        to: Vec3,
        box: Aabb,
    ): Boolean {
        var tMin = 0f
        var tMax = 1f
        val direction = to - from
        val axes =
            listOf(
                Triple(from.x, direction.x, box.min.x to box.max.x),
                Triple(from.y, direction.y, box.min.y to box.max.y),
                Triple(from.z, direction.z, box.min.z to box.max.z),
            )
        for ((origin, delta, range) in axes) {
            val (low, high) = range
            if (kotlin.math.abs(delta) < EPSILON) {
                if (origin < low || origin > high) return false
            } else {
                var t1 = (low - origin) / delta
                var t2 = (high - origin) / delta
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

    private const val EPSILON: Float = 1e-9f
}

internal fun Vec3.normalizedOrUp(): Vec3 {
    val length = length()
    return if (length < 1e-9f) Vec3.UP else this / length
}
