package dev.ma3d.gameplay

import dev.ma3d.math.DetCurves
import dev.ma3d.math.DetHash64
import dev.ma3d.math.DetRng
import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedTrig
import dev.ma3d.math.FixedVec2
import dev.ma3d.math.maxFixed
import dev.ma3d.math.minFixed

// Wave 8 depth: AI that can live inside the deterministic simulation —
// perception with memory, utility scoring, flow-field navigation, squad
// coordination and influence evaluation, all in Fixed32 with seeded RNG
// streams. The same AI therefore runs on the server, in replays and in
// rollback resimulation and makes the same decisions everywhere.

/** What an agent currently believes about one other entity. */
public data class DetPerceptionMemory(
    public val entityId: Int,
    public var lastKnownPosition: FixedVec2,
    public var lastSeenTick: Long,
    public var stimulus: Fixed32,
    public var visibleNow: Boolean,
) {
    /** Confidence decays linearly to zero over [memoryTicks]. */
    public fun confidence(
        currentTick: Long,
        memoryTicks: Long,
    ): Fixed32 {
        if (visibleNow) return Fixed32.ONE
        val age = currentTick - lastSeenTick
        if (age >= memoryTicks) return Fixed32.ZERO
        return Fixed32.ONE - Fixed32.ofRatio(age.toInt(), memoryTicks.toInt())
    }
}

public data class PerceptionConfig(
    public val sightRange: Fixed32 = Fixed32.ofInt(20),
    public val sightHalfAngle: Fixed32 = Fixed32.ofDouble(1.2),
    public val hearingRange: Fixed32 = Fixed32.ofInt(12),
    public val memoryTicks: Long = 300L,
    public val stimulusThreshold: Fixed32 = Fixed32.ofDouble(0.3),
)

/**
 * Perception with stimulus accumulation: seeing/hearing raises stimulus,
 * time decays it, memory keeps last known positions after line of sight is
 * lost. Line-of-sight itself is injected (physics raycast in the game,
 * a stub in tests) so this stays simulation-pure.
 */
public class DetPerception(
    public val config: PerceptionConfig = PerceptionConfig(),
) {
    private val memories = sortedMapOf<Int, DetPerceptionMemory>()

    public val trackedCount: Int get() = memories.size

    public fun observe(
        observerPosition: FixedVec2,
        observerFacing: Fixed32,
        targetId: Int,
        targetPosition: FixedVec2,
        targetNoise: Fixed32,
        hasLineOfSight: Boolean,
        tick: Long,
    ): DetPerceptionMemory? {
        val delta = targetPosition - observerPosition
        val distance = delta.length()
        val inSightRange = distance <= config.sightRange
        val inCone =
            if (distance.raw == 0) {
                true
            } else {
                val angleTo = FixedTrig.atan2(delta.y, delta.x)
                val difference = FixedTrig.wrapAngle(angleTo - observerFacing)
                (if (difference.raw < 0) -difference else difference) <= config.sightHalfAngle
            }
        val seen = inSightRange && inCone && hasLineOfSight
        val heard = distance <= config.hearingRange && targetNoise.raw > 0
        if (!seen && !heard) {
            memories[targetId]?.visibleNow = false
            return memories[targetId]
        }
        val stimulusGain =
            when {
                seen ->
                    DetCurves.falloff(distance, config.sightRange * Fixed32.HALF, config.sightRange) +
                        Fixed32.HALF
                else -> targetNoise * DetCurves.falloff(distance, Fixed32.ZERO, config.hearingRange)
            }
        val memory =
            memories.getOrPut(targetId) {
                DetPerceptionMemory(targetId, targetPosition, tick, Fixed32.ZERO, false)
            }
        memory.lastKnownPosition = targetPosition
        memory.lastSeenTick = tick
        memory.visibleNow = seen
        memory.stimulus = minFixed(Fixed32.ONE, memory.stimulus + stimulusGain)
        return memory
    }

    /** Per-tick decay + forgetting; call once per simulation tick. */
    public fun tick(currentTick: Long) {
        val decay = Fixed32.ofRatio(1, config.memoryTicks.toInt().coerceAtLeast(1))
        val iterator = memories.entries.iterator()
        while (iterator.hasNext()) {
            val memory = iterator.next().value
            if (!memory.visibleNow) {
                memory.stimulus = maxFixed(Fixed32.ZERO, memory.stimulus - decay)
            }
            if (currentTick - memory.lastSeenTick > config.memoryTicks &&
                memory.stimulus < config.stimulusThreshold
            ) {
                iterator.remove()
            }
        }
    }

    public fun memoryOf(entityId: Int): DetPerceptionMemory? = memories[entityId]

    public fun isAwareOf(entityId: Int): Boolean = (memories[entityId]?.stimulus ?: Fixed32.ZERO) >= config.stimulusThreshold

    /** Most stimulating remembered target; ties break by lowest id. */
    public fun strongestStimulus(): DetPerceptionMemory? =
        memories.values.maxWithOrNull(
            compareBy<DetPerceptionMemory>({ it.stimulus.raw }, { -it.entityId }),
        )

    public fun visibleTargets(): List<DetPerceptionMemory> = memories.values.filter { it.visibleNow }

    public fun forget(entityId: Int) {
        memories.remove(entityId)
    }

    public fun clear() {
        memories.clear()
    }

    public fun hash64(): Long {
        val hash = DetHash64()
        for (memory in memories.values) {
            hash.mixInt(1, memory.entityId)
            hash.mixVec2(2, memory.lastKnownPosition)
            hash.mix(4, memory.lastSeenTick)
            hash.mixFixed(5, memory.stimulus)
            hash.mixBoolean(6, memory.visibleNow)
        }
        return hash.value
    }
}

/** One utility consideration: input value mapped through a response curve. */
public class UtilityConsideration(
    public val name: String,
    public val curve: List<Pair<Fixed32, Fixed32>>,
    public val weight: Fixed32 = Fixed32.ONE,
) {
    init {
        require(curve.isNotEmpty()) { "consideration $name needs a curve" }
        require(weight.raw > 0) { "consideration weight must be > 0" }
    }

    public fun score(input: Fixed32): Fixed32 = DetCurves.piecewise(curve, DetCurves.clamp01(input))
}

public class DetUtilityAction(
    public val name: String,
    public val considerations: List<UtilityConsideration>,
    public val cooldownTicks: Long = 0L,
) {
    public var lastUsedTick: Long = Long.MIN_VALUE / 2
        private set

    init {
        require(considerations.isNotEmpty()) { "action $name needs considerations" }
    }

    /**
     * Geometric-mean utility with compensation for consideration count
     * (the standard fix so actions with more considerations are not
     * systematically penalised). Zero from any consideration vetoes.
     */
    public fun score(inputs: Map<String, Fixed32>): Fixed32 {
        var product = Fixed32.ONE
        var weightSum = Fixed32.ZERO
        for (consideration in considerations) {
            val input = inputs[consideration.name] ?: Fixed32.ZERO
            val value = consideration.score(input)
            if (value.raw <= 0) return Fixed32.ZERO
            product *= value
            weightSum += consideration.weight
        }
        val count = considerations.size
        val compensation = Fixed32.ONE - Fixed32.ofRatio(1, count)
        val makeup = (Fixed32.ONE - product) * compensation
        return DetCurves.clamp01(product + makeup * product)
    }

    public fun isReady(tick: Long): Boolean = tick - lastUsedTick >= cooldownTicks

    public fun markUsed(tick: Long) {
        lastUsedTick = tick
    }
}

/**
 * Utility brain with hysteresis: the current action keeps a bonus so agents
 * do not thrash between near-equal options, and ties resolve by action
 * order. Optional seeded jitter breaks symmetry between identical agents.
 */
public class UtilityBrain(
    public val actions: List<DetUtilityAction>,
    public val hysteresis: Fixed32 = Fixed32.ofDouble(0.05),
    private val rng: DetRng? = null,
    public val jitter: Fixed32 = Fixed32.ZERO,
) {
    init {
        require(actions.isNotEmpty()) { "brain needs actions" }
    }

    public var currentAction: DetUtilityAction? = null
        private set
    public var decisions: Long = 0L
        private set

    public fun decide(
        inputs: Map<String, Fixed32>,
        tick: Long,
    ): DetUtilityAction? {
        var best: DetUtilityAction? = null
        var bestScore = Fixed32.ZERO
        for (action in actions) {
            if (!action.isReady(tick) && action !== currentAction) continue
            var score = action.score(inputs)
            if (action === currentAction) score += hysteresis
            val stream = rng
            if (stream != null && jitter.raw > 0 && score.raw > 0) {
                score += (stream.nextFixed01() - Fixed32.HALF) * jitter
            }
            if (score > bestScore) {
                bestScore = score
                best = action
            }
        }
        if (best != null && best !== currentAction) {
            best.markUsed(tick)
        }
        currentAction = best
        decisions++
        return best
    }

    public fun scores(inputs: Map<String, Fixed32>): Map<String, Fixed32> = actions.associate { it.name to it.score(inputs) }

    public fun reset() {
        currentAction = null
        decisions = 0L
    }
}

/**
 * Flow field over a grid: Dijkstra integration field from one or more goals
 * plus per-cell direction. Hundreds of agents share one field (crowds,
 * RTS move orders) and every step is integer cost, so paths are identical
 * across peers.
 */
public class DetFlowField(
    public val width: Int,
    public val height: Int,
    public val cellSize: Fixed32 = Fixed32.ONE,
) {
    init {
        require(width > 0 && height > 0) { "flow field dimensions must be > 0" }
    }

    private val costs = IntArray(width * height) { 1 }
    private val integration = IntArray(width * height) { UNREACHABLE }

    public var goalCount: Int = 0
        private set

    public fun index(
        x: Int,
        y: Int,
    ): Int = y * width + x

    public fun inBounds(
        x: Int,
        y: Int,
    ): Boolean = x in 0 until width && y in 0 until height

    /** Cost 0 = blocked. Costs are small integers (terrain difficulty). */
    public fun setCost(
        x: Int,
        y: Int,
        cost: Int,
    ) {
        require(inBounds(x, y)) { "cell out of bounds" }
        require(cost >= 0) { "cost must be >= 0" }
        costs[index(x, y)] = cost
    }

    public fun costAt(
        x: Int,
        y: Int,
    ): Int = if (inBounds(x, y)) costs[index(x, y)] else 0

    public fun integrationAt(
        x: Int,
        y: Int,
    ): Int = if (inBounds(x, y)) integration[index(x, y)] else UNREACHABLE

    /** Dijkstra from all goals; diagonal steps cost 14 vs 10 orthogonal. */
    public fun build(goals: List<Pair<Int, Int>>) {
        require(goals.isNotEmpty()) { "flow field needs goals" }
        integration.fill(UNREACHABLE)
        // Simple deterministic priority queue: sorted list of (cost, index).
        val frontier = mutableListOf<Pair<Int, Int>>()
        for ((x, y) in goals) {
            require(inBounds(x, y)) { "goal out of bounds" }
            integration[index(x, y)] = 0
            frontier.add(0 to index(x, y))
        }
        goalCount = goals.size
        while (frontier.isNotEmpty()) {
            var bestIndex = 0
            for (i in 1 until frontier.size) {
                if (frontier[i].first < frontier[bestIndex].first ||
                    (
                        frontier[i].first == frontier[bestIndex].first &&
                            frontier[i].second < frontier[bestIndex].second
                    )
                ) {
                    bestIndex = i
                }
            }
            val (costSoFar, cell) = frontier.removeAt(bestIndex)
            if (costSoFar != integration[cell]) continue
            val cx = cell % width
            val cy = cell / width
            for ((dx, dy, stepCost) in NEIGHBORS) {
                val nx = cx + dx
                val ny = cy + dy
                if (!inBounds(nx, ny)) continue
                val cellCost = costs[index(nx, ny)]
                if (cellCost == 0) continue
                if (dx != 0 && dy != 0 && (costAt(cx + dx, cy) == 0 || costAt(cx, cy + dy) == 0)) {
                    continue // no corner cutting
                }
                val nextCost = costSoFar + stepCost * cellCost
                if (nextCost < integration[index(nx, ny)]) {
                    integration[index(nx, ny)] = nextCost
                    frontier.add(nextCost to index(nx, ny))
                }
            }
        }
    }

    /** Steepest-descent direction at a cell; ZERO at goals/unreachable. */
    public fun directionAt(
        x: Int,
        y: Int,
    ): FixedVec2 {
        if (!inBounds(x, y)) return FixedVec2.ZERO
        val here = integration[index(x, y)]
        if (here == UNREACHABLE || here == 0) return FixedVec2.ZERO
        var bestCost = here
        var bestDirection = FixedVec2.ZERO
        for ((dx, dy, _) in NEIGHBORS) {
            val nx = x + dx
            val ny = y + dy
            if (!inBounds(nx, ny)) continue
            val cost = integration[index(nx, ny)]
            if (cost < bestCost) {
                bestCost = cost
                bestDirection = FixedVec2.of(dx.toDouble(), dy.toDouble()).normalizedOrZero()
            }
        }
        return bestDirection
    }

    /** World-space steering: bilinear-ish sample via nearest cell. */
    public fun directionAtWorld(position: FixedVec2): FixedVec2 {
        val cellX = (position.x / cellSize).floorToInt()
        val cellY = (position.y / cellSize).floorToInt()
        return directionAt(cellX, cellY)
    }

    public fun reachableCells(): Int = integration.count { it != UNREACHABLE }

    public fun hash64(): Long {
        val hash = DetHash64().mixInt(0, width).mixInt(1, height)
        for (value in integration) hash.mixInt(2, value)
        return hash.value
    }

    public companion object {
        public const val UNREACHABLE: Int = Int.MAX_VALUE / 4
        private val NEIGHBORS: List<Triple<Int, Int, Int>> =
            listOf(
                Triple(1, 0, 10),
                Triple(-1, 0, 10),
                Triple(0, 1, 10),
                Triple(0, -1, 10),
                Triple(1, 1, 14),
                Triple(1, -1, 14),
                Triple(-1, 1, 14),
                Triple(-1, -1, 14),
            )
    }
}

/** Formation slot assignment: stable, no two agents share a slot. */
public object FormationAssigner {
    public enum class Shape { LINE, COLUMN, WEDGE, CIRCLE, GRID }

    public fun slots(
        shape: Shape,
        count: Int,
        spacing: Fixed32,
        facing: Fixed32,
    ): List<FixedVec2> {
        require(count > 0) { "formation needs at least one slot" }
        val local =
            when (shape) {
                Shape.LINE ->
                    (0 until count).map { i ->
                        FixedVec2(spacing * Fixed32.ofRatio(2 * i - (count - 1), 2), Fixed32.ZERO)
                    }
                Shape.COLUMN ->
                    (0 until count).map { i ->
                        FixedVec2(Fixed32.ZERO, -spacing * Fixed32.ofInt(i))
                    }
                Shape.WEDGE ->
                    (0 until count).map { i ->
                        val row = wedgeRow(i)
                        val indexInRow = i - row * (row + 1) / 2
                        FixedVec2(
                            spacing * Fixed32.ofRatio(2 * indexInRow - row, 2),
                            -spacing * Fixed32.ofInt(row),
                        )
                    }
                Shape.CIRCLE ->
                    (0 until count).map { i ->
                        val angle = FixedTrig.TWO_PI * Fixed32.ofRatio(i, count)
                        val radius =
                            spacing * Fixed32.ofInt(count) / FixedTrig.TWO_PI +
                                spacing
                        FixedVec2(FixedTrig.cos(angle) * radius, FixedTrig.sin(angle) * radius)
                    }
                Shape.GRID -> {
                    val columns = gridColumns(count)
                    (0 until count).map { i ->
                        FixedVec2(
                            spacing * Fixed32.ofInt(i % columns),
                            -spacing * Fixed32.ofInt(i / columns),
                        )
                    }
                }
            }
        return local.map { it.rotated(facing) }
    }

    private fun wedgeRow(index: Int): Int {
        var row = 0
        while ((row + 1) * (row + 2) / 2 <= index) row++
        return row
    }

    private fun gridColumns(count: Int): Int {
        var columns = 1
        while (columns * columns < count) columns++
        return columns
    }

    /**
     * Greedy nearest assignment in agent order (deterministic): each agent
     * takes the closest free slot. Good enough for squads, stable in replay.
     */
    public fun assign(
        agentPositions: List<FixedVec2>,
        slots: List<FixedVec2>,
    ): List<Int> {
        require(agentPositions.size <= slots.size) { "more agents than slots" }
        val taken = BooleanArray(slots.size)
        val result = mutableListOf<Int>()
        for (position in agentPositions) {
            var bestSlot = -1
            var bestDistance = Fixed32.MAX
            for (slotIndex in slots.indices) {
                if (taken[slotIndex]) continue
                val distance = position.distanceTo(slots[slotIndex])
                if (distance < bestDistance) {
                    bestDistance = distance
                    bestSlot = slotIndex
                }
            }
            taken[bestSlot] = true
            result.add(bestSlot)
        }
        return result
    }
}

/**
 * Squad coordinator: shared target memory (one member sees, all know),
 * role assignment and a simple focus-fire / spread decision. All state is
 * snapshot-friendly value data.
 */
public class DetSquadCoordinator(
    public val squadId: Int,
    memberIds: List<Int>,
) {
    public val members: List<Int> = memberIds.sorted()
    private val roles = sortedMapOf<Int, Role>()
    private val sharedTargets = sortedMapOf<Int, DetPerceptionMemory>()

    public enum class Role { LEADER, ASSAULT, SUPPORT, SNIPER, SCOUT }

    public var rallyPoint: FixedVec2 = FixedVec2.ZERO
    public var morale: Fixed32 = Fixed32.ONE
        private set

    init {
        require(members.isNotEmpty()) { "squad needs members" }
        members.forEachIndexed { index, member ->
            roles[member] =
                when {
                    index == 0 -> Role.LEADER
                    index % 4 == 3 -> Role.SUPPORT
                    index % 4 == 2 -> Role.SNIPER
                    else -> Role.ASSAULT
                }
        }
    }

    public fun roleOf(memberId: Int): Role? = roles[memberId]

    public fun setRole(
        memberId: Int,
        role: Role,
    ) {
        require(memberId in members) { "not a squad member" }
        roles[memberId] = role
    }

    public fun shareTarget(memory: DetPerceptionMemory) {
        val existing = sharedTargets[memory.entityId]
        if (existing == null || memory.lastSeenTick >= existing.lastSeenTick) {
            sharedTargets[memory.entityId] = memory.copy()
        }
    }

    public fun sharedTarget(entityId: Int): DetPerceptionMemory? = sharedTargets[entityId]

    /** Focus target: highest stimulus, lowest id on ties. */
    public fun focusTarget(): DetPerceptionMemory? =
        sharedTargets.values.maxWithOrNull(
            compareBy<DetPerceptionMemory>({ it.stimulus.raw }, { -it.entityId }),
        )

    public fun applyMoraleEvent(delta: Fixed32) {
        morale = DetCurves.clamp01(morale + delta)
    }

    public fun shouldRetreat(threshold: Fixed32 = Fixed32.ofDouble(0.25)): Boolean = morale < threshold

    public fun aliveFraction(aliveMembers: Set<Int>): Fixed32 = Fixed32.ofRatio(members.count { it in aliveMembers }, members.size)

    public fun hash64(): Long {
        val hash = DetHash64().mixInt(0, squadId).mixFixed(1, morale)
        for ((member, role) in roles) {
            hash.mixInt(2, member).mixInt(3, role.ordinal)
        }
        for (target in sharedTargets.values) {
            hash.mixInt(4, target.entityId).mixVec2(5, target.lastKnownPosition)
        }
        return hash.value
    }
}

/**
 * Deterministic steering composition: seek/arrive/flee/wander/separation
 * blended with fixed weights and clamped to max force. Wander uses a
 * seeded stream so crowds do not synchronise and replays match.
 */
public class DetSteering(
    public val maxSpeed: Fixed32,
    public val maxForce: Fixed32,
    private val rng: DetRng,
) {
    public var wanderAngle: Fixed32 = Fixed32.ZERO
        private set

    init {
        require(maxSpeed.raw > 0 && maxForce.raw > 0) { "steering limits must be > 0" }
    }

    public fun seek(
        position: FixedVec2,
        velocity: FixedVec2,
        target: FixedVec2,
    ): FixedVec2 {
        val desired = (target - position).normalizedOrZero() * maxSpeed
        return clampForce(desired - velocity)
    }

    public fun arrive(
        position: FixedVec2,
        velocity: FixedVec2,
        target: FixedVec2,
        slowingRadius: Fixed32,
    ): FixedVec2 {
        val delta = target - position
        val distance = delta.length()
        if (distance.raw == 0) return clampForce(-velocity)
        val speed =
            if (distance < slowingRadius) {
                maxSpeed * (distance / slowingRadius)
            } else {
                maxSpeed
            }
        val desired = delta.normalizedOrZero() * speed
        return clampForce(desired - velocity)
    }

    public fun flee(
        position: FixedVec2,
        velocity: FixedVec2,
        threat: FixedVec2,
        panicRadius: Fixed32,
    ): FixedVec2 {
        val delta = position - threat
        if (delta.length() > panicRadius) return FixedVec2.ZERO
        val desired = delta.normalizedOrZero() * maxSpeed
        return clampForce(desired - velocity)
    }

    public fun wander(
        velocity: FixedVec2,
        jitter: Fixed32 = Fixed32.ofDouble(0.3),
    ): FixedVec2 {
        wanderAngle += (rng.nextFixed01() - Fixed32.HALF) * jitter * Fixed32.ofInt(2)
        val heading =
            if (velocity.lengthSquared().raw == 0) {
                FixedVec2(FixedTrig.cos(wanderAngle), FixedTrig.sin(wanderAngle))
            } else {
                velocity
                    .normalizedOrZero()
                    .rotated((rng.nextFixed01() - Fixed32.HALF) * jitter)
            }
        return clampForce(heading * maxSpeed - velocity)
    }

    public fun separation(
        position: FixedVec2,
        neighbors: List<FixedVec2>,
        radius: Fixed32,
    ): FixedVec2 {
        var force = FixedVec2.ZERO
        var count = 0
        for (neighbor in neighbors) {
            val delta = position - neighbor
            val distance = delta.length()
            if (distance.raw == 0 || distance > radius) continue
            // Bounded falloff weight: 1/distance overflows Fixed32 length
            // when neighbours are very close.
            val weight = Fixed32.ONE - distance / radius
            force += delta.normalizedOrZero() * weight
            count++
        }
        if (count == 0) return FixedVec2.ZERO
        return clampForce(force.normalizedOrZero() * maxSpeed)
    }

    public fun cohesion(
        position: FixedVec2,
        neighbors: List<FixedVec2>,
    ): FixedVec2 {
        if (neighbors.isEmpty()) return FixedVec2.ZERO
        var center = FixedVec2.ZERO
        for (neighbor in neighbors) center += neighbor
        center *= Fixed32.ofRatio(1, neighbors.size)
        return seek(position, FixedVec2.ZERO, center)
    }

    public fun alignment(neighborVelocities: List<FixedVec2>): FixedVec2 {
        if (neighborVelocities.isEmpty()) return FixedVec2.ZERO
        var average = FixedVec2.ZERO
        for (velocity in neighborVelocities) average += velocity
        average *= Fixed32.ofRatio(1, neighborVelocities.size)
        return clampForce(average.normalizedOrZero() * maxSpeed)
    }

    /** Weighted blend, priority-truncated: earlier behaviours win budget. */
    public fun blend(behaviors: List<Pair<FixedVec2, Fixed32>>): FixedVec2 {
        var total = FixedVec2.ZERO
        for ((force, weight) in behaviors) {
            total += force * weight
            if (total.lengthSquared().raw < 0 || total.length() >= maxForce) return clampForce(total)
        }
        return clampForce(total)
    }

    public fun clampForce(force: FixedVec2): FixedVec2 {
        if (force.lengthSquared().raw < 0) {
            // Overflowed length: scale down by the largest component.
            val largest =
                maxFixed(
                    if (force.x.raw < 0) -force.x else force.x,
                    if (force.y.raw < 0) -force.y else force.y,
                )
            return force * (maxForce / largest)
        }
        val length = force.length()
        if (length <= maxForce || length.raw == 0) return force
        return force * (maxForce / length)
    }
}
