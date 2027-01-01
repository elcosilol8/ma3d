package dev.ma3d.gameplay

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Reciprocal crowd avoidance (ORCA): each agent picks the velocity closest
 * to its preferred velocity that stays outside every neighbour's velocity
 * obstacle for [CrowdAgent.timeHorizon] seconds, assuming neighbours do
 * half the avoidance work. This is what lets a hundred NPCs cross a plaza
 * without the oscillation and deadlock plain steering separation produces.
 *
 * The velocity selection is solved exactly by candidate enumeration: the
 * optimum of "closest feasible velocity to preferred, inside the speed
 * disc" lies at the preferred velocity, its projection on a constraint
 * line, a line/line intersection, or a line/disc intersection. With the
 * neighbour cap that is a few hundred candidates, all checked against all
 * constraints, ties broken deterministically. When constraints are
 * infeasible (already overlapping), the least-violating candidate wins,
 * which degrades gracefully instead of freezing.
 *
 * Determinism: neighbours are processed in ascending id order and every
 * tie breaks the same way, so crowd movement is replayable.
 */

public data class CrowdAgent(
    public val id: Int,
    public var position: Vec2,
    public var velocity: Vec2 = Vec2.ZERO,
    public val radius: Float = 0.35f,
    public val maxSpeed: Float = 3f,
    public val neighborDistance: Float = 6f,
    public val maxNeighbors: Int = 10,
    public val timeHorizon: Float = 2f,
) {
    init {
        require(id >= 0) { "agent id must be >= 0" }
        require(position.isFinite() && velocity.isFinite()) { "position/velocity must be finite" }
        require(radius > 0f && maxSpeed > 0f) { "radius/maxSpeed must be > 0" }
        require(neighborDistance > 0f && maxNeighbors >= 1) { "neighbour settings invalid" }
        require(timeHorizon > 0f) { "timeHorizon must be > 0" }
    }
}

/** Static circular obstacle (pillar, tree, market stall footprint). */
public data class CrowdObstacle(
    public val centre: Vec2,
    public val radius: Float,
) {
    init {
        require(centre.isFinite() && radius > 0f) { "obstacle invalid" }
    }
}

/** Half-plane constraint: feasible velocities satisfy normal·(v-point) >= 0. */
public data class OrcaLine(
    public val point: Vec2,
    public val normal: Vec2,
) {
    public fun violation(velocity: Vec2): Float = -(velocity - point).dot(normal)

    public fun isSatisfiedBy(
        velocity: Vec2,
        epsilon: Float = 1e-5f,
    ): Boolean = violation(velocity) <= epsilon
}

public object Orca {
    /**
     * ORCA constraint [agent] must respect to avoid [other] reciprocally.
     * Null when the pair cannot collide within the time horizon.
     */
    public fun constraintFor(
        agent: CrowdAgent,
        other: CrowdAgent,
        dt: Float,
    ): OrcaLine? {
        val relativePosition = other.position - agent.position
        val relativeVelocity = agent.velocity - other.velocity
        val distanceSquared = relativePosition.lengthSquared()
        val combinedRadius = agent.radius + other.radius
        val combinedSquared = combinedRadius * combinedRadius
        val u: Vec2
        val normal: Vec2
        if (distanceSquared > combinedSquared) {
            // True truncated velocity obstacle: cone legs tangent to the
            // combined disc plus the time-horizon cap disc. u is the
            // vector from the relative velocity to the closest point on
            // the VO boundary; the constraint normal points outward.
            val invTimeHorizon = 1f / agent.timeHorizon
            val distance = sqrt(distanceSquared)
            val axis = relativePosition / distance
            val perpendicular = Vec2(-axis.y, axis.x)
            val sinAlpha = combinedRadius / distance
            val cosAlpha = sqrt(max(0f, 1f - sinAlpha * sinAlpha))
            val capCentre = relativePosition * invTimeHorizon
            val capRadius = combinedRadius * invTimeHorizon
            val candidates = mutableListOf<Vec2>()
            val w = relativeVelocity - capCentre
            if (w.lengthSquared() > 1e-12f) {
                candidates.add(capCentre + w.normalized() * capRadius)
            }
            val legLength = sqrt(max(0f, distanceSquared - combinedSquared)) * invTimeHorizon
            for (sign in listOf(1f, -1f)) {
                val legDirection = axis * cosAlpha + perpendicular * (sign * sinAlpha)
                val along = relativeVelocity.dot(legDirection).coerceIn(0f, legLength)
                candidates.add(legDirection * along)
            }
            val closest =
                candidates.minByOrNull { it.distanceTo(relativeVelocity) }
                    ?: return null
            u = closest - relativeVelocity
            if (u.lengthSquared() < 1e-12f) return null
            // Inside the VO when the closest approach within the horizon
            // penetrates the combined disc.
            val speedSquared = relativeVelocity.lengthSquared()
            val closestTime =
                if (speedSquared > 1e-12f) {
                    (relativePosition.dot(relativeVelocity) / speedSquared)
                        .coerceIn(0f, agent.timeHorizon)
                } else {
                    0f
                }
            val closestApproach =
                (relativePosition - relativeVelocity * closestTime).length()
            val insideVo = closestApproach <= combinedRadius
            normal = if (insideVo) u.normalized() else -u.normalized()
        } else {
            // Already overlapping: separate within one step.
            val invTimeStep = 1f / dt
            val w = relativeVelocity - relativePosition * invTimeStep
            val wLength = w.length()
            if (wLength < 1e-9f) {
                val away =
                    if (distanceSquared > 1e-12f) {
                        -relativePosition.normalized()
                    } else {
                        Vec2(if (agent.id < other.id) -1f else 1f, 0f)
                    }
                return OrcaLine(agent.velocity + away * 0.5f, away)
            }
            val unitW = w / wLength
            u = unitW * (combinedRadius * invTimeStep - wLength)
            normal = unitW
        }
        return OrcaLine(agent.velocity + u * 0.5f, normal)
    }

    /** Constraint for a static obstacle: the agent does all the avoidance. */
    public fun constraintForObstacle(
        agent: CrowdAgent,
        obstacle: CrowdObstacle,
        dt: Float,
    ): OrcaLine? {
        val ghost =
            CrowdAgent(
                id = Int.MAX_VALUE,
                position = obstacle.centre,
                velocity = Vec2.ZERO,
                radius = obstacle.radius,
                maxSpeed = 0f.coerceAtLeast(0.001f),
                timeHorizon = agent.timeHorizon,
            )
        val line = constraintFor(agent, ghost, dt) ?: return null
        // Reciprocal line assumed the obstacle moves halfway; shift the
        // full correction onto the agent.
        val fullPoint = line.point + line.normal * (line.point - agent.velocity).length()
        return OrcaLine(fullPoint, line.normal)
    }

    /**
     * Velocity closest to [preferred] satisfying [lines] and the speed
     * disc. Exact candidate enumeration; least-violating fallback.
     */
    public fun solveVelocity(
        preferred: Vec2,
        lines: List<OrcaLine>,
        maxSpeed: Float,
    ): Vec2 {
        require(maxSpeed > 0f) { "maxSpeed must be > 0" }
        val candidates = mutableListOf<Vec2>()
        candidates.add(clampSpeed(preferred, maxSpeed))
        candidates.add(Vec2.ZERO)
        for (line in lines) {
            // Projection of preferred onto the line.
            val projected = preferred - line.normal * (preferred - line.point).dot(line.normal)
            candidates.add(clampSpeed(projected, maxSpeed))
            // Line / speed-disc intersections.
            val tangent = Vec2(-line.normal.y, line.normal.x)
            val closestOnLine = line.point - tangent * line.point.dot(tangent)
            val distanceSquared = closestOnLine.lengthSquared()
            val radiusSquared = maxSpeed * maxSpeed
            if (distanceSquared <= radiusSquared) {
                val halfChord = sqrt(radiusSquared - distanceSquared)
                candidates.add(closestOnLine + tangent * halfChord)
                candidates.add(closestOnLine - tangent * halfChord)
            }
        }
        for (i in lines.indices) {
            for (j in i + 1 until lines.size) {
                val intersection = lineIntersection(lines[i], lines[j]) ?: continue
                if (intersection.length() <= maxSpeed + 1e-4f) {
                    candidates.add(clampSpeed(intersection, maxSpeed))
                }
            }
        }
        var best: Vec2? = null
        var bestCost = Float.POSITIVE_INFINITY
        var bestViolation = Float.POSITIVE_INFINITY
        for (candidate in candidates) {
            val violation = lines.maxOfOrNull { max(0f, it.violation(candidate)) } ?: 0f
            val cost = candidate.distanceTo(preferred)
            val better =
                when {
                    violation < bestViolation - 1e-6f -> true
                    abs(violation - bestViolation) <= 1e-6f && cost < bestCost - 1e-9f -> true
                    else -> false
                }
            if (better) {
                best = candidate
                bestCost = cost
                bestViolation = violation
            }
        }
        return best ?: clampSpeed(preferred, maxSpeed)
    }

    private fun lineIntersection(
        a: OrcaLine,
        b: OrcaLine,
    ): Vec2? {
        val determinant = a.normal.x * b.normal.y - a.normal.y * b.normal.x
        if (abs(determinant) < 1e-9f) return null
        val rhsA = a.normal.dot(a.point)
        val rhsB = b.normal.dot(b.point)
        return Vec2(
            (rhsA * b.normal.y - rhsB * a.normal.y) / determinant,
            (a.normal.x * rhsB - b.normal.x * rhsA) / determinant,
        )
    }

    public fun clampSpeed(
        velocity: Vec2,
        maxSpeed: Float,
    ): Vec2 {
        val speed = velocity.length()
        return if (speed > maxSpeed && speed > 0f) velocity * (maxSpeed / speed) else velocity
    }
}

public data class CrowdStepStats(
    public val agents: Int,
    public val constraintsBuilt: Int,
    /** Smallest centre distance between any pair after the step. */
    public val minPairDistance: Float,
    /** Pairs closer than the sum of radii (overlap) after the step. */
    public val overlappingPairs: Int,
)

/**
 * A crowd of ORCA agents with goals and static obstacles. Preferred
 * velocity comes from goal seeking (with arrival slowdown) or a caller
 * supplied flow direction per agent.
 */
public class CrowdSimulator(
    agents: List<CrowdAgent>,
    public val obstacles: List<CrowdObstacle> = emptyList(),
) {
    private val agentsById: List<CrowdAgent> = agents.sortedBy { it.id }
    private val goals = HashMap<Int, Vec2>()

    init {
        require(agentsById.map { it.id }.distinct().size == agentsById.size) {
            "duplicate crowd agent id"
        }
    }

    public fun agents(): List<CrowdAgent> = agentsById

    public fun agent(id: Int): CrowdAgent =
        agentsById.firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("unknown crowd agent $id")

    public fun setGoal(
        agentId: Int,
        goal: Vec2,
    ) {
        require(goal.isFinite()) { "goal must be finite" }
        goals[agentId] = goal
    }

    public fun clearGoal(agentId: Int) {
        goals.remove(agentId)
    }

    public fun goalOf(agentId: Int): Vec2? = goals[agentId]

    /** Preferred velocity: seek goal, decelerate inside the arrival radius. */
    public fun preferredVelocity(
        agent: CrowdAgent,
        arrivalRadius: Float = 1.5f,
    ): Vec2 {
        val goal = goals[agent.id] ?: return Vec2.ZERO
        val toGoal = goal - agent.position
        val distance = toGoal.length()
        if (distance < 1e-6f) return Vec2.ZERO
        val speed = agent.maxSpeed * min(1f, distance / arrivalRadius)
        return toGoal / distance * speed
    }

    public fun step(
        dt: Float,
        preferredOverride: ((CrowdAgent) -> Vec2)? = null,
    ): CrowdStepStats {
        require(dt > 0f && dt.isFinite()) { "dt must be > 0" }
        val newVelocities = HashMap<Int, Vec2>()
        var constraintsBuilt = 0
        for (agent in agentsById) {
            val neighbours =
                agentsById
                    .filter { other ->
                        other.id != agent.id &&
                            other.position.distanceTo(agent.position) <=
                            agent.neighborDistance + agent.radius + other.radius
                    }.sortedWith(
                        compareBy<CrowdAgent> { it.position.distanceTo(agent.position) }
                            .thenBy { it.id },
                    ).take(agent.maxNeighbors)
            val lines = mutableListOf<OrcaLine>()
            for (other in neighbours) {
                Orca.constraintFor(agent, other, dt)?.let { lines.add(it) }
            }
            for (obstacle in obstacles) {
                if (obstacle.centre.distanceTo(agent.position) <=
                    agent.neighborDistance + agent.radius + obstacle.radius
                ) {
                    Orca.constraintForObstacle(agent, obstacle, dt)?.let { lines.add(it) }
                }
            }
            constraintsBuilt += lines.size
            val preferred = preferredOverride?.invoke(agent) ?: preferredVelocity(agent)
            newVelocities[agent.id] = Orca.solveVelocity(preferred, lines, agent.maxSpeed)
        }
        for (agent in agentsById) {
            agent.velocity = newVelocities.getValue(agent.id)
            agent.position += agent.velocity * dt
        }
        resolveOverlaps()
        return stats(constraintsBuilt)
    }

    /**
     * Positional separation so residual overlaps never accumulate. A few
     * relaxation passes: pushing one pair apart can push an agent into a
     * third in dense crowds.
     */
    private fun resolveOverlaps() {
        repeat(OVERLAP_RELAXATION_PASSES) { resolveOverlapsOnce() }
    }

    private fun resolveOverlapsOnce() {
        for (i in agentsById.indices) {
            for (j in i + 1 until agentsById.size) {
                val a = agentsById[i]
                val b = agentsById[j]
                val delta = b.position - a.position
                val distance = delta.length()
                val combined = a.radius + b.radius
                if (distance < combined && distance > 1e-9f) {
                    val push = delta / distance * ((combined - distance) * 0.5f)
                    a.position -= push
                    b.position += push
                } else if (distance <= 1e-9f) {
                    a.position += Vec2(-combined * 0.5f, 0f)
                    b.position += Vec2(combined * 0.5f, 0f)
                }
            }
            val agent = agentsById[i]
            for (obstacle in obstacles) {
                val delta = agent.position - obstacle.centre
                val distance = delta.length()
                val combined = agent.radius + obstacle.radius
                if (distance < combined && distance > 1e-9f) {
                    agent.position = obstacle.centre + delta / distance * combined
                }
            }
        }
    }

    private fun stats(constraintsBuilt: Int): CrowdStepStats {
        var minDistance = Float.POSITIVE_INFINITY
        var overlaps = 0
        for (i in agentsById.indices) {
            for (j in i + 1 until agentsById.size) {
                val a = agentsById[i]
                val b = agentsById[j]
                val distance = a.position.distanceTo(b.position)
                if (distance < minDistance) minDistance = distance
                if (distance < a.radius + b.radius - 1e-4f) overlaps++
            }
        }
        return CrowdStepStats(
            agents = agentsById.size,
            constraintsBuilt = constraintsBuilt,
            minPairDistance = if (minDistance.isInfinite()) -1f else minDistance,
            overlappingPairs = overlaps,
        )
    }

    /** Deterministic state hash (positions/velocities in id order). */
    public fun stateHash(): Long {
        var hash = -3750763034362895579L

        fun mix(value: Long) {
            var v = value
            repeat(8) {
                hash = hash xor (v and 0xffL)
                hash *= 1099511628211L
                v = v ushr 8
            }
        }
        for (agent in agentsById) {
            mix(agent.id.toLong())
            mix(
                agent.position.x
                    .toRawBits()
                    .toLong(),
            )
            mix(
                agent.position.y
                    .toRawBits()
                    .toLong(),
            )
            mix(
                agent.velocity.x
                    .toRawBits()
                    .toLong(),
            )
            mix(
                agent.velocity.y
                    .toRawBits()
                    .toLong(),
            )
        }
        return hash
    }
}

private const val OVERLAP_RELAXATION_PASSES: Int = 1
