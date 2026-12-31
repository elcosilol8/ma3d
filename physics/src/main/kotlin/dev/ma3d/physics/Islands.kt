package dev.ma3d.physics

import dev.ma3d.math.Vec3

/**
 * Simulation islands and island-level sleeping.
 *
 * Bodies connected by contacts or joints form an island; islands are the
 * unit of sleeping (a stack of boxes sleeps as one, and waking one member
 * wakes the stack) and of parallel solving. Construction is union-find over
 * body ids with deterministic output: islands sorted by their smallest body
 * id, members ascending.
 */

public data class Island(
    public val id: Int,
    public val bodyIds: List<Int>,
) {
    init {
        require(bodyIds.isNotEmpty()) { "island must contain at least one body" }
        require(bodyIds == bodyIds.sorted()) { "island bodyIds must be ascending" }
    }

    public val size: Int get() = bodyIds.size

    public fun contains(bodyId: Int): Boolean = bodyId in bodyIds
}

/** A connection between two bodies (contact pair or joint endpoints). */
public data class BodyLink(
    public val a: Int,
    public val b: Int,
) {
    init {
        require(a >= 0 && b >= 0 && a != b) { "link endpoints invalid: $a, $b" }
    }
}

public object IslandBuilder {
    /**
     * Builds islands from [bodyIds] and [links]. Bodies with no links form
     * singleton islands. Links referencing unknown bodies are rejected so
     * stale contact data fails loudly instead of silently splitting islands.
     */
    public fun build(
        bodyIds: List<Int>,
        links: List<BodyLink>,
    ): List<Island> {
        val known = bodyIds.toSet()
        require(known.size == bodyIds.size) { "duplicate body ids" }
        val parent = HashMap<Int, Int>()
        for (id in bodyIds) parent[id] = id

        fun find(x: Int): Int {
            var root = x
            while (parent.getValue(root) != root) root = parent.getValue(root)
            var current = x
            while (parent.getValue(current) != root) {
                val next = parent.getValue(current)
                parent[current] = root
                current = next
            }
            return root
        }

        for (link in links) {
            require(link.a in known && link.b in known) {
                "link references unknown body: $link"
            }
            val ra = find(link.a)
            val rb = find(link.b)
            if (ra != rb) {
                // Union by smaller root keeps roots deterministic.
                if (ra < rb) parent[rb] = ra else parent[ra] = rb
            }
        }
        val groups = HashMap<Int, MutableList<Int>>()
        for (id in bodyIds.sorted()) {
            groups.getOrPut(find(id)) { mutableListOf() }.add(id)
        }
        return groups.values
            .map { it.sorted() }
            .sortedBy { it.first() }
            .mapIndexed { index, members -> Island(index, members) }
    }

    /** Islands from joints alone (contact links can be merged by the caller). */
    public fun fromJoints(
        bodies: List<RigidBody3D>,
        joints: List<Joint>,
    ): List<Island> {
        val links =
            joints
                .filter { it.enabled }
                .map { BodyLink(it.bodyA.id, it.bodyB.id) }
        return build(bodies.map { it.id }, links)
    }

    /** Islands from broadphase pairs (candidate contacts). */
    public fun fromPairs(
        bodyIds: List<Int>,
        pairs: List<BroadphasePair>,
    ): List<Island> = build(bodyIds, pairs.map { BodyLink(it.first, it.second) })
}

/**
 * Tracks per-island sleep state. An island sleeps when every dynamic member
 * has been below the speed thresholds for [sleepDelaySeconds]; it wakes as a
 * whole when any member is woken externally or a fast body joins it.
 */
public class IslandSleepManager(
    public val linearThreshold: Float = 0.08f,
    public val angularThreshold: Float = 0.08f,
    public val sleepDelaySeconds: Float = 0.6f,
) {
    private val quietTime: MutableMap<Int, Float> = mutableMapOf()

    init {
        require(linearThreshold >= 0f && angularThreshold >= 0f) {
            "sleep thresholds must be >= 0"
        }
        require(sleepDelaySeconds >= 0f) { "sleepDelaySeconds must be >= 0" }
    }

    /**
     * Updates sleep timers for [islands] over [bodies] (looked up by id) and
     * puts quiet islands to sleep. Returns ids of islands that fell asleep
     * this call. Islands containing a non-sleeping fast body reset their
     * timer and wake any sleeping members (impact propagation).
     */
    public fun update(
        islands: List<Island>,
        bodies: Map<Int, RigidBody3D>,
        dt: Float,
    ): List<Int> {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite, got $dt" }
        val fellAsleep = mutableListOf<Int>()
        val liveIslandIds = islands.map { it.id }.toSet()
        quietTime.keys.retainAll(liveIslandIds)
        for (island in islands) {
            val members =
                island.bodyIds
                    .mapNotNull { bodies[it] }
                    .filter { it.isDynamic }
            if (members.isEmpty()) continue
            val allQuiet =
                members.all { body ->
                    !body.canSleep ||
                        body.isSleeping ||
                        (
                            body.speed() < linearThreshold &&
                                body.angularSpeed() < angularThreshold
                        )
                }
            val anyAwakeFast =
                members.any { body ->
                    !body.isSleeping &&
                        (
                            body.speed() >= linearThreshold ||
                                body.angularSpeed() >= angularThreshold
                        )
                }
            if (anyAwakeFast) {
                // A moving member wakes the whole island.
                for (body in members) {
                    if (body.isSleeping) body.wakeUp()
                }
                quietTime[island.id] = 0f
                continue
            }
            if (!allQuiet) {
                quietTime[island.id] = 0f
                continue
            }
            val elapsed = (quietTime[island.id] ?: 0f) + dt
            quietTime[island.id] = elapsed
            if (elapsed >= sleepDelaySeconds) {
                var changed = false
                for (body in members) {
                    if (!body.isSleeping && body.canSleep) {
                        body.sleep()
                        changed = true
                    }
                }
                if (changed) fellAsleep.add(island.id)
            }
        }
        return fellAsleep
    }

    /** Wakes every member of the island containing [bodyId], if any. */
    public fun wakeIslandOf(
        bodyId: Int,
        islands: List<Island>,
        bodies: Map<Int, RigidBody3D>,
    ): Boolean {
        val island = islands.firstOrNull { it.contains(bodyId) } ?: return false
        for (id in island.bodyIds) {
            bodies[id]?.wakeUp()
        }
        quietTime[island.id] = 0f
        return true
    }

    public fun quietTimeOf(islandId: Int): Float = quietTime[islandId] ?: 0f

    public fun reset() {
        quietTime.clear()
    }
}

/** Aggregate diagnostics over a set of bodies/islands for tools and tests. */
public object BodyDiagnostics {
    public fun sleepingCount(bodies: List<RigidBody3D>): Int = bodies.count { it.isSleeping }

    public fun awakeDynamicCount(bodies: List<RigidBody3D>): Int = bodies.count { it.isDynamic && !it.isSleeping }

    public fun fastestBody(bodies: List<RigidBody3D>): RigidBody3D? = bodies.maxByOrNull { it.speed() }

    /** Axis-aligned bounds enclosing body positions, padded by [padding]. */
    public fun boundsOf(
        bodies: List<RigidBody3D>,
        padding: Float = 0f,
    ): Aabb? {
        if (bodies.isEmpty()) return null
        require(padding >= 0f) { "padding must be >= 0" }
        var min = bodies.first().position
        var max = bodies.first().position
        for (body in bodies) {
            min = min.componentMin(body.position)
            max = max.componentMax(body.position)
        }
        val pad = Vec3(padding, padding, padding)
        return Aabb(min - pad, max + pad)
    }

    /** True when every body state is finite (NaN guard for long simulations). */
    public fun allFinite(bodies: List<RigidBody3D>): Boolean =
        bodies.all { body ->
            body.position.isFinite() &&
                body.velocity.isFinite() &&
                body.angularVelocity.isFinite() &&
                body.orientation.isFinite()
        }
}
