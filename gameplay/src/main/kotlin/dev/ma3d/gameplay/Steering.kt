package dev.ma3d.gameplay

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Steering behaviours (Reynolds): seek, flee, arrive, pursue, evade,
 * wander, obstacle avoidance, separation/alignment/cohesion flocking, path
 * following, leader following, queueing, containment and interpose.
 *
 * Every behaviour returns a steering force (acceleration) for an [Agent];
 * forces combine by weighted sum with truncation to the agent's max force.
 * All behaviours are pure functions of agent state (wander carries its own
 * deterministic state), so AI movement is replayable.
 */

public class Agent(
    public val id: Int,
    position: Vec3,
    velocity: Vec3 = Vec3.ZERO,
    public val maxSpeed: Float = 4f,
    public val maxForce: Float = 20f,
    public val radius: Float = 0.4f,
    public val mass: Float = 1f,
) {
    public var position: Vec3 = position
        set(value) {
            require(value.isFinite()) { "position must be finite, got $value" }
            field = value
        }

    public var velocity: Vec3 = velocity
        set(value) {
            require(value.isFinite()) { "velocity must be finite, got $value" }
            field = value
        }

    init {
        require(id >= 0) { "agent id must >= 0, got $id" }
        require(maxSpeed.isFinite() && maxSpeed > 0f) { "maxSpeed must be > 0" }
        require(maxForce.isFinite() && maxForce > 0f) { "maxForce must be > 0" }
        require(radius.isFinite() && radius > 0f) { "radius must be > 0" }
        require(mass.isFinite() && mass > 0f) { "mass must be > 0" }
    }

    public fun speed(): Float = velocity.length()

    /** Unit heading; falls back to -Z when stationary. */
    public fun heading(): Vec3 {
        val length = velocity.length()
        return if (length > 1e-6f) velocity / length else Vec3.FORWARD
    }

    /** Integrates a steering force (treated as acceleration * mass). */
    public fun applySteering(
        force: Vec3,
        dt: Float,
    ) {
        require(force.isFinite() && dt > 0f) { "force/dt invalid" }
        val truncated = Steering.truncate(force, maxForce)
        velocity += truncated * (dt / mass)
        val speed = velocity.length()
        if (speed > maxSpeed) {
            velocity *= maxSpeed / speed
        }
        position += velocity * dt
    }
}

public object Steering {
    public fun truncate(
        vector: Vec3,
        maxLength: Float,
    ): Vec3 {
        require(maxLength >= 0f) { "maxLength must be >= 0" }
        val length = vector.length()
        return if (length > maxLength && length > 0f) {
            vector * (maxLength / length)
        } else {
            vector
        }
    }

    private fun desiredVelocity(
        agent: Agent,
        direction: Vec3,
        speed: Float,
    ): Vec3 =
        if (direction.lengthSquared() < 1e-12f) {
            Vec3.ZERO
        } else {
            direction.normalized() * speed
        }

    /** Steer toward [target] at full speed. */
    public fun seek(
        agent: Agent,
        target: Vec3,
    ): Vec3 {
        val desired = desiredVelocity(agent, target - agent.position, agent.maxSpeed)
        return desired - agent.velocity
    }

    /** Steer away from [threat]; zero beyond [panicDistance] when given. */
    public fun flee(
        agent: Agent,
        threat: Vec3,
        panicDistance: Float = Float.MAX_VALUE,
    ): Vec3 {
        val delta = agent.position - threat
        if (delta.length() > panicDistance) return Vec3.ZERO
        val desired = desiredVelocity(agent, delta, agent.maxSpeed)
        return desired - agent.velocity
    }

    /**
     * Seek that decelerates inside [slowingRadius] and stops at the target.
     * Returns zero force within [stopRadius].
     */
    public fun arrive(
        agent: Agent,
        target: Vec3,
        slowingRadius: Float = 2f,
        stopRadius: Float = 0.05f,
    ): Vec3 {
        require(slowingRadius > 0f && stopRadius >= 0f) { "invalid arrive radii" }
        val delta = target - agent.position
        val distance = delta.length()
        if (distance <= stopRadius) return -agent.velocity
        val speed =
            if (distance < slowingRadius) {
                agent.maxSpeed * distance / slowingRadius
            } else {
                agent.maxSpeed
            }
        val desired = desiredVelocity(agent, delta, speed)
        return desired - agent.velocity
    }

    /** Intercept a moving target: seek its predicted future position. */
    public fun pursue(
        agent: Agent,
        targetPosition: Vec3,
        targetVelocity: Vec3,
    ): Vec3 {
        val toTarget = targetPosition - agent.position
        val distance = toTarget.length()
        val relativeSpeed = agent.maxSpeed + targetVelocity.length()
        val lookAhead = if (relativeSpeed > 0f) distance / relativeSpeed else 0f
        return seek(agent, targetPosition + targetVelocity * lookAhead)
    }

    public fun pursue(
        agent: Agent,
        target: Agent,
    ): Vec3 = pursue(agent, target.position, target.velocity)

    /** Flee from a moving threat's predicted position. */
    public fun evade(
        agent: Agent,
        threatPosition: Vec3,
        threatVelocity: Vec3,
    ): Vec3 {
        val toThreat = threatPosition - agent.position
        val distance = toThreat.length()
        val relativeSpeed = agent.maxSpeed + threatVelocity.length()
        val lookAhead = if (relativeSpeed > 0f) distance / relativeSpeed else 0f
        return flee(agent, threatPosition + threatVelocity * lookAhead)
    }

    public fun evade(
        agent: Agent,
        threat: Agent,
    ): Vec3 = evade(agent, threat.position, threat.velocity)

    /** Stay between two moving agents (goalie / bodyguard behaviour). */
    public fun interpose(
        agent: Agent,
        a: Agent,
        b: Agent,
    ): Vec3 {
        val midpoint = (a.position + b.position) * 0.5f
        val distance = agent.position.distanceTo(midpoint)
        val timeToReach = distance / agent.maxSpeed
        val futureMidpoint =
            midpoint +
                (a.velocity + b.velocity) * (0.5f * timeToReach)
        return arrive(agent, futureMidpoint, slowingRadius = 1.5f)
    }

    /** Hide behind the nearest obstacle relative to a threat. */
    public fun hide(
        agent: Agent,
        threat: Vec3,
        obstacles: List<Pair<Vec3, Float>>,
        hideDistance: Float = 1f,
    ): Vec3 {
        require(hideDistance >= 0f) { "hideDistance must be >= 0" }
        var bestSpot: Vec3? = null
        var bestDistance = Float.MAX_VALUE
        for ((centre, radius) in obstacles) {
            val away = centre - threat
            if (away.lengthSquared() < 1e-12f) continue
            val spot = centre + away.normalized() * (radius + hideDistance)
            val distance = agent.position.distanceTo(spot)
            if (distance < bestDistance) {
                bestDistance = distance
                bestSpot = spot
            }
        }
        return if (bestSpot == null) evade(agent, threat, Vec3.ZERO) else arrive(agent, bestSpot)
    }

    /**
     * Obstacle avoidance: probes ahead of the agent; when a sphere obstacle
     * intersects the probe corridor, steers laterally away, stronger when
     * closer. Obstacles are (centre, radius) pairs.
     */
    public fun obstacleAvoidance(
        agent: Agent,
        obstacles: List<Pair<Vec3, Float>>,
        probeLength: Float = 3f,
    ): Vec3 {
        require(probeLength > 0f) { "probeLength must be > 0" }
        val heading = agent.heading()
        val speedFactor = (agent.speed() / agent.maxSpeed).coerceIn(0.2f, 1f)
        val probeEnd = agent.position + heading * (probeLength * speedFactor)
        var force = Vec3.ZERO
        for ((centre, radius) in obstacles) {
            val toCentre = centre - agent.position
            val along = toCentre.dot(heading)
            if (along < 0f || along > probeLength) continue
            val closest = agent.position + heading * along
            val lateral = closest - centre
            val lateralDistance = lateral.length()
            val clearance = radius + agent.radius
            if (lateralDistance < clearance) {
                val strength =
                    (1f - lateralDistance / clearance) *
                        agent.maxForce
                val direction =
                    if (lateralDistance > 1e-6f) {
                        lateral / lateralDistance
                    } else {
                        Vec3(-heading.z, 0f, heading.x)
                    }
                force += direction * strength
            }
            check(probeEnd.isFinite())
        }
        return force
    }

    /** Wall avoidance for axis-aligned bounds: push away from near walls. */
    public fun containment(
        agent: Agent,
        min: Vec3,
        max: Vec3,
        margin: Float = 1f,
    ): Vec3 {
        require(margin > 0f) { "margin must be > 0" }
        var force = Vec3.ZERO

        fun axisForce(
            position: Float,
            lo: Float,
            hi: Float,
        ): Float {
            var f = 0f
            val distLo = position - lo
            val distHi = hi - position
            if (distLo < margin) f += (1f - distLo / margin) * agent.maxForce
            if (distHi < margin) f -= (1f - distHi / margin) * agent.maxForce
            return f
        }
        force =
            Vec3(
                axisForce(agent.position.x, min.x, max.x),
                axisForce(agent.position.y, min.y, max.y),
                axisForce(agent.position.z, min.z, max.z),
            )
        return force
    }

    /** Separation: steer away from neighbours inside [radius]. */
    public fun separation(
        agent: Agent,
        neighbours: List<Agent>,
        radius: Float = 1.5f,
    ): Vec3 {
        require(radius > 0f) { "radius must be > 0" }
        var force = Vec3.ZERO
        for (other in neighbours) {
            if (other === agent) continue
            val delta = agent.position - other.position
            val distance = delta.length()
            if (distance > 0f && distance < radius) {
                force += (delta / distance) * ((radius - distance) / radius)
            }
        }
        if (force.lengthSquared() < 1e-12f) return Vec3.ZERO
        return force.normalized() * agent.maxSpeed - agent.velocity
    }

    /** Alignment: match the average heading of neighbours inside [radius]. */
    public fun alignment(
        agent: Agent,
        neighbours: List<Agent>,
        radius: Float = 3f,
    ): Vec3 {
        require(radius > 0f) { "radius must be > 0" }
        var average = Vec3.ZERO
        var count = 0
        for (other in neighbours) {
            if (other === agent) continue
            if (agent.position.distanceTo(other.position) < radius) {
                average += other.velocity
                count++
            }
        }
        if (count == 0) return Vec3.ZERO
        average /= count.toFloat()
        if (average.lengthSquared() < 1e-12f) return Vec3.ZERO
        return average.normalized() * agent.maxSpeed - agent.velocity
    }

    /** Cohesion: steer toward the centre of mass of neighbours. */
    public fun cohesion(
        agent: Agent,
        neighbours: List<Agent>,
        radius: Float = 3f,
    ): Vec3 {
        require(radius > 0f) { "radius must be > 0" }
        var centre = Vec3.ZERO
        var count = 0
        for (other in neighbours) {
            if (other === agent) continue
            if (agent.position.distanceTo(other.position) < radius) {
                centre += other.position
                count++
            }
        }
        if (count == 0) return Vec3.ZERO
        centre /= count.toFloat()
        return seek(agent, centre)
    }

    /** Classic boids flocking with configurable weights. */
    public fun flock(
        agent: Agent,
        neighbours: List<Agent>,
        separationWeight: Float = 1.5f,
        alignmentWeight: Float = 1f,
        cohesionWeight: Float = 1f,
        neighbourRadius: Float = 3f,
        separationRadius: Float = 1.2f,
    ): Vec3 {
        val force =
            separation(agent, neighbours, separationRadius) * separationWeight +
                alignment(agent, neighbours, neighbourRadius) * alignmentWeight +
                cohesion(agent, neighbours, neighbourRadius) * cohesionWeight
        return truncate(force, agent.maxForce)
    }

    /** Follow a leader, staying behind it and out of its way. */
    public fun leaderFollow(
        agent: Agent,
        leader: Agent,
        behindDistance: Float = 2f,
        sightRadius: Float = 3f,
    ): Vec3 {
        require(behindDistance > 0f && sightRadius > 0f) { "invalid leader distances" }
        val leaderHeading = leader.heading()
        val behind = leader.position - leaderHeading * behindDistance
        var force = arrive(agent, behind, slowingRadius = 2f)
        val ahead = leader.position + leaderHeading * behindDistance
        if (agent.position.distanceTo(ahead) < sightRadius ||
            agent.position.distanceTo(leader.position) < sightRadius
        ) {
            force += flee(agent, leader.position) * 1.5f
        }
        return force
    }

    /** Queue behind a neighbour moving in the same direction (traffic). */
    public fun queue(
        agent: Agent,
        neighbours: List<Agent>,
        maxQueueRadius: Float = 2f,
    ): Vec3 {
        require(maxQueueRadius > 0f) { "maxQueueRadius must be > 0" }
        val heading = agent.heading()
        var force = Vec3.ZERO
        for (other in neighbours) {
            if (other === agent) continue
            val toOther = other.position - agent.position
            val distance = toOther.length()
            if (distance < maxQueueRadius && toOther.dot(heading) > 0f) {
                // Brake proportionally to closeness.
                force -= agent.velocity * ((maxQueueRadius - distance) / maxQueueRadius)
            }
        }
        return force
    }

    /** Weighted sum of behaviour forces, truncated to max force. */
    public fun combine(
        agent: Agent,
        weightedForces: List<Pair<Vec3, Float>>,
    ): Vec3 {
        var total = Vec3.ZERO
        for ((force, weight) in weightedForces) {
            require(weight.isFinite()) { "weight must be finite" }
            total += force * weight
        }
        return truncate(total, agent.maxForce)
    }

    /** Velocity matching: steer to exactly [targetVelocity]. */
    public fun velocityMatch(
        agent: Agent,
        targetVelocity: Vec3,
    ): Vec3 = targetVelocity - agent.velocity

    /** Orbit a point at [radius], tangential direction sign = orbit direction. */
    public fun orbit(
        agent: Agent,
        centre: Vec3,
        radius: Float,
        clockwise: Boolean = true,
    ): Vec3 {
        require(radius > 0f) { "radius must be > 0" }
        val radial = agent.position - centre
        val distance = radial.length()
        if (distance < 1e-9f) return seek(agent, centre + Vec3(radius, 0f, 0f))
        val radialDir = radial / distance
        var tangent = Vec3(-radialDir.z, 0f, radialDir.x)
        if (!clockwise) tangent = -tangent
        // Desired velocity: tangential at full speed plus a radial term
        // that closes radius error, plus centripetal feed-forward so the
        // agent actually curves instead of spiralling outward while the
        // velocity-matching term lags the rotating desired direction.
        val radialSpeed =
            ((radius - distance) * 1.0f)
                .coerceIn(-agent.maxSpeed, agent.maxSpeed)
        val desired = tangent * agent.maxSpeed + radialDir * radialSpeed
        val centripetal =
            radialDir *
                (-(agent.maxSpeed * agent.maxSpeed) / radius)
        return desired - agent.velocity + centripetal
    }

    internal fun absMax(
        a: Float,
        b: Float,
    ): Float = max(abs(a), abs(b))

    internal fun clamp01(value: Float): Float = min(1f, max(0f, value))

    internal fun lengthOrZero(v: Vec3): Float = sqrt(v.lengthSquared())
}

/**
 * Wander behaviour with persistent deterministic state: a target point on a
 * circle projected ahead of the agent, jittered each update by the RNG.
 */
public class WanderBehaviour(
    public val circleDistance: Float = 2f,
    public val circleRadius: Float = 1f,
    public val jitter: Float = 0.6f,
    seed: Long = 1L,
) {
    private val rng: DeterministicRng = DeterministicRng(seed)
    private var wanderAngle: Float = 0f

    init {
        require(circleDistance > 0f && circleRadius > 0f && jitter >= 0f) {
            "invalid wander parameters"
        }
    }

    public fun update(
        agent: Agent,
        dt: Float,
    ): Vec3 {
        require(dt > 0f) { "dt must be > 0" }
        wanderAngle += rng.nextFloatInRange(-jitter, jitter) * dt * 10f
        val heading = agent.heading()
        val circleCentre = agent.position + heading * circleDistance
        // Basis perpendicular to heading for the wander offset.
        val side = Vec3(-heading.z, 0f, heading.x)
        val offset =
            side * (kotlin.math.cos(wanderAngle) * circleRadius) +
                Vec3.UP * (kotlin.math.sin(wanderAngle) * circleRadius * 0.25f)
        return Steering.seek(agent, circleCentre + offset)
    }

    public fun reset(seed: Long) {
        rng.reseed(seed)
        wanderAngle = 0f
    }
}

/**
 * Path following over a waypoint list with lookahead: the agent steers to a
 * point [lookahead] metres ahead along the path, which produces smooth
 * corner cutting. Loop mode wraps to the start (patrol routes).
 */
public class PathFollower(
    public val waypoints: List<Vec3>,
    public val loop: Boolean = false,
    public val waypointRadius: Float = 0.6f,
) {
    public var currentIndex: Int = 0
        private set

    public var finished: Boolean = false
        private set

    init {
        require(waypoints.isNotEmpty()) { "path needs at least one waypoint" }
        require(waypointRadius > 0f) { "waypointRadius must be > 0" }
    }

    public fun currentWaypoint(): Vec3 = waypoints[currentIndex]

    public fun reset() {
        currentIndex = 0
        finished = false
    }

    /** Steering force toward the current waypoint (arrive at the final one). */
    public fun update(agent: Agent): Vec3 {
        if (finished) return Steering.arrive(agent, waypoints.last())
        val target = waypoints[currentIndex]
        val distance = agent.position.distanceTo(target)
        if (distance < waypointRadius) {
            advance()
            if (finished) return Steering.arrive(agent, waypoints.last())
        }
        val isLast = !loop && currentIndex == waypoints.lastIndex
        return if (isLast) {
            Steering.arrive(agent, waypoints[currentIndex], slowingRadius = 2f)
        } else {
            Steering.seek(agent, waypoints[currentIndex])
        }
    }

    private fun advance() {
        if (currentIndex >= waypoints.lastIndex) {
            if (loop) {
                currentIndex = 0
            } else {
                finished = true
            }
        } else {
            currentIndex++
        }
    }

    /** Remaining path length from the agent through the remaining waypoints. */
    public fun remainingDistance(agent: Agent): Float {
        var sum = agent.position.distanceTo(waypoints[currentIndex])
        for (i in currentIndex until waypoints.lastIndex) {
            sum += waypoints[i].distanceTo(waypoints[i + 1])
        }
        return sum
    }

    /** Progress fraction by waypoint count (0 at start, 1 when finished). */
    public fun progress(): Float =
        if (finished) {
            1f
        } else {
            currentIndex.toFloat() / max(1, waypoints.size).toFloat()
        }
}
