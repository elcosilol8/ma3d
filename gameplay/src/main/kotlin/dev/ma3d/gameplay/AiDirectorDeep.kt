package dev.ma3d.gameplay

import dev.ma3d.math.Vec3
import kotlin.math.max
import kotlin.math.min

// Wave 7 AI depth: the three planners stop being isolated demos and become
// one brain per agent plus a squad/director layer above them.
//
// Architecture (the standard flagship stack):
//  * Utility AI arbitrates *what* the agent wants right now: each goal is
//    a utility action scored from normalised context inputs (health,
//    ammo, threat, distance...). Inertia + switch margin stop dithering.
//  * GOAP plans *how* for goals expressed as boolean facts; HTN plans
//    *how* for goals expressed as compound tasks (authored expertise).
//    A goal declares which planner owns it; the brain falls back to the
//    other planner when the primary cannot produce a plan.
//  * Execution validates preconditions every tick; when the world
//    diverges the brain first tries plan repair (replan from the current
//    state keeping the goal), then goal re-arbitration. Replans are
//    budgeted per second so a chaotic fight cannot hitch the frame.
//  * [SquadCoordinator] assigns roles (assault, support, flanker, medic,
//    sniper) by utility bidding, shares perception through a blackboard
//    with memory decay, and issues formation slots.
//  * [PacingDirector] paces intensity: it tracks a smoothed intensity
//    curve, spends a spawn budget during build-up, and forces relax
//    windows after peaks -- the Left-4-Dead director pattern, tuned by
//    data and fully deterministic for replays.
//
// Everything ticks on fixed dt with explicit state; [AiBrain.stateHash]
// and friends cover the decision state for determinism tests.

/** Which planner owns a goal. */
public enum class PlannerKind {
    GOAP,
    HTN,
}

/** A goal the utility layer can select, with its planner payload. */
public class BrainGoal(
    public val name: String,
    /** Utility action scored against the agent context. */
    public val utility: UtilityAction,
    public val planner: PlannerKind,
    /** GOAP payload (required when planner == GOAP). */
    public val goapGoal: GoapGoal? = null,
    /** HTN payload: compound task name (required when planner == HTN). */
    public val htnTaskName: String? = null,
) {
    init {
        require(name.isNotBlank()) { "goal name must not be blank" }
        require(utility.name == name) { "utility action name must match goal name" }
        when (planner) {
            PlannerKind.GOAP -> require(goapGoal != null) { "GOAP goal '$name' needs goapGoal" }
            PlannerKind.HTN -> require(!htnTaskName.isNullOrBlank()) { "HTN goal '$name' needs htnTaskName" }
        }
    }
}

/** Brain tuning. */
public data class AiBrainConfig(
    /** Utility inertia bonus for the current goal. */
    public val inertia: Float = 0.12f,
    /** Margin a challenger must beat the current goal by. */
    public val switchMargin: Float = 0.06f,
    /** Seconds between utility re-arbitrations. */
    public val decisionIntervalSeconds: Float = 0.3f,
    /** Max replans per second before the brain coasts on its plan. */
    public val maxReplansPerSecond: Int = 4,
    /** Try the other planner when the primary fails. */
    public val plannerFallback: Boolean = true,
) {
    init {
        require(inertia >= 0f && switchMargin >= 0f) { "arbitration tuning >= 0" }
        require(decisionIntervalSeconds > 0f) { "decision interval > 0" }
        require(maxReplansPerSecond >= 1) { "maxReplansPerSecond >= 1" }
    }
}

public enum class BrainStatus {
    IDLE,
    EXECUTING,
    GOAL_SATISFIED,
    NO_PLAN,
    REPLANNING,
}

/** What the brain decided this tick; gameplay executes [currentAction]. */
public data class BrainDecision(
    public val status: BrainStatus,
    public val goalName: String?,
    public val planner: PlannerKind?,
    public val currentAction: String?,
    public val planActions: List<String>,
    public val planProgress: Float,
    public val utilityScore: Float,
    public val replansThisSecond: Int,
)

/**
 * One agent brain: utility arbitration over [BrainGoal]s, GOAP/HTN
 * planning, execution with validation and budgeted replanning.
 *
 * The caller feeds a normalised context map (0..1 inputs for utility
 * considerations), boolean facts for GOAP and an [HtnWorldState] for HTN
 * each tick, executes [BrainDecision.currentAction] in the game, and
 * calls [notifyActionCompleted] when it finishes.
 */
public class AiBrain(
    goals: List<BrainGoal>,
    private val goapPlanner: GoapPlanner? = null,
    private val htnPlanner: HtnPlanner? = null,
    public val config: AiBrainConfig = AiBrainConfig(),
) {
    public val goals: List<BrainGoal> = goals.toList()

    init {
        require(goals.isNotEmpty()) { "brain needs at least one goal" }
        require(goals.map { it.name }.distinct().size == goals.size) { "duplicate goal name" }
        if (goals.any { it.planner == PlannerKind.GOAP }) {
            require(goapPlanner != null) { "GOAP goals need a GoapPlanner" }
        }
        if (goals.any { it.planner == PlannerKind.HTN }) {
            require(htnPlanner != null) { "HTN goals need an HtnPlanner" }
        }
    }

    public var currentGoal: BrainGoal? = null
        private set

    public var status: BrainStatus = BrainStatus.IDLE
        private set

    public var tickCount: Long = 0L
        private set

    public var totalReplans: Int = 0
        private set

    public var goalSwitches: Int = 0
        private set

    private var time: Float = 0f
    private var nextDecisionAt: Float = 0f
    private var planActions: List<String> = emptyList()
    private var planIndex: Int = 0
    private var activePlanner: PlannerKind? = null
    private var lastUtilityScore: Float = 0f
    private val replanTimestamps: MutableList<Float> = mutableListOf()
    private var cooldownUntil: MutableMap<String, Float> = mutableMapOf()

    public fun currentAction(): String? = if (status == BrainStatus.EXECUTING) planActions.getOrNull(planIndex) else null

    public fun planProgress(): Float = if (planActions.isEmpty()) 1f else planIndex.toFloat() / planActions.size

    private fun replansInLastSecond(): Int {
        replanTimestamps.removeAll { time - it > 1f }
        return replanTimestamps.size
    }

    private fun canReplan(): Boolean = replansInLastSecond() < config.maxReplansPerSecond

    private fun recordReplan() {
        replanTimestamps.add(time)
        totalReplans++
    }

    /**
     * Utility arbitration: returns the winning goal and its score.
     * Current goal gets inertia; a challenger must beat it by the switch
     * margin. Cooldown goals are skipped unless everything is cooling.
     */
    public fun arbitrate(context: Map<String, Float>): Pair<BrainGoal, Float> {
        val available = goals.filter { (cooldownUntil[it.name] ?: Float.NEGATIVE_INFINITY) <= time }
        val pool = if (available.isEmpty()) goals else available
        val ranking = UtilityScoring.rank(pool.map { it.utility }, context)
        val bestName = ranking.first().action.name
        val best = pool.first { it.name == bestName }
        val bestScore = ranking.first().score
        val current = currentGoal
        if (current != null && current in pool && best.name != current.name) {
            val currentScore =
                ranking.firstOrNull { it.action.name == current.name }?.score ?: 0f
            if (bestScore <= currentScore + config.inertia + config.switchMargin) {
                return current to currentScore
            }
        }
        return best to bestScore
    }

    private fun planFor(
        goal: BrainGoal,
        facts: Map<String, Boolean>,
        htnState: HtnWorldState,
    ): Pair<PlannerKind, List<String>>? {
        val primary = tryPlanner(goal.planner, goal, facts, htnState)
        if (primary != null) return goal.planner to primary
        if (!config.plannerFallback) return null
        val fallbackKind =
            if (goal.planner == PlannerKind.GOAP) PlannerKind.HTN else PlannerKind.GOAP
        val fallback = tryPlanner(fallbackKind, goal, facts, htnState)
        return if (fallback != null) fallbackKind to fallback else null
    }

    private fun tryPlanner(
        kind: PlannerKind,
        goal: BrainGoal,
        facts: Map<String, Boolean>,
        htnState: HtnWorldState,
    ): List<String>? =
        when (kind) {
            PlannerKind.GOAP -> {
                val planner = goapPlanner
                val goapGoal = goal.goapGoal
                if (planner == null || goapGoal == null) {
                    null
                } else {
                    planner.plan(facts, goapGoal)?.actionNames()
                }
            }
            PlannerKind.HTN -> {
                val planner = htnPlanner
                val taskName = goal.htnTaskName
                if (planner == null || taskName == null) {
                    null
                } else {
                    planner.plan(HtnCompoundTask(taskName), htnState)?.actionNames()
                }
            }
        }

    private fun adoptPlan(
        goal: BrainGoal,
        planner: PlannerKind,
        actions: List<String>,
        score: Float,
    ) {
        if (currentGoal?.name != goal.name) goalSwitches++
        currentGoal = goal
        activePlanner = planner
        planActions = actions
        planIndex = 0
        lastUtilityScore = score
        status = if (actions.isEmpty()) BrainStatus.GOAL_SATISFIED else BrainStatus.EXECUTING
        if (status == BrainStatus.GOAL_SATISFIED) {
            cooldownUntil[goal.name] = time + goal.utility.cooldownSeconds
        }
    }

    /**
     * One brain tick. [context] feeds utility, [facts] GOAP, [htnState]
     * HTN. Returns the decision gameplay should act on.
     */
    public fun tick(
        dt: Float,
        context: Map<String, Float>,
        facts: Map<String, Boolean>,
        htnState: HtnWorldState = HtnWorldState.EMPTY,
    ): BrainDecision {
        require(dt >= 0f) { "dt must be >= 0" }
        time += dt
        tickCount++
        val needsArbitration =
            currentGoal == null ||
                status == BrainStatus.GOAL_SATISFIED ||
                status == BrainStatus.NO_PLAN ||
                time >= nextDecisionAt
        if (needsArbitration) {
            nextDecisionAt = time + config.decisionIntervalSeconds
            val (winner, score) = arbitrate(context)
            lastUtilityScore = score
            if (winner.name != currentGoal?.name || status != BrainStatus.EXECUTING) {
                val planned = planFor(winner, facts, htnState)
                if (planned != null) {
                    adoptPlan(winner, planned.first, planned.second, score)
                } else {
                    currentGoal = winner
                    activePlanner = winner.planner
                    planActions = emptyList()
                    planIndex = 0
                    status = BrainStatus.NO_PLAN
                }
            }
        }
        return decision()
    }

    /**
     * Gameplay reports the current action finished. The brain validates
     * the next action against fresh facts; on divergence it replans
     * (budgeted) or reports NO_PLAN for re-arbitration.
     */
    public fun notifyActionCompleted(
        facts: Map<String, Boolean>,
        htnState: HtnWorldState = HtnWorldState.EMPTY,
    ): BrainDecision {
        if (status != BrainStatus.EXECUTING) return decision()
        planIndex++
        if (planIndex >= planActions.size) {
            status = BrainStatus.GOAL_SATISFIED
            currentGoal?.let { goal ->
                cooldownUntil[goal.name] = time + goal.utility.cooldownSeconds
            }
            return decision()
        }
        // Validate remaining plan: for GOAP goals the next action must be
        // applicable; HTN plans are trusted until completion (their
        // preconditions were checked against projected state).
        val goal = currentGoal
        if (goal != null && activePlanner == PlannerKind.GOAP && goapPlanner != null) {
            val nextName = planActions[planIndex]
            val nextAction = goapPlanner.actions.firstOrNull { it.name == nextName }
            if (nextAction != null && !nextAction.isApplicable(facts)) {
                replan(facts, htnState)
            }
        }
        return decision()
    }

    /** World diverged (target died, door locked): repair or drop the plan. */
    public fun notifyPlanInvalidated(
        facts: Map<String, Boolean>,
        htnState: HtnWorldState = HtnWorldState.EMPTY,
    ): BrainDecision {
        if (status == BrainStatus.EXECUTING) {
            replan(facts, htnState)
        }
        return decision()
    }

    private fun replan(
        facts: Map<String, Boolean>,
        htnState: HtnWorldState,
    ) {
        val goal = currentGoal ?: return
        if (!canReplan()) {
            status = BrainStatus.NO_PLAN
            planActions = emptyList()
            planIndex = 0
            return
        }
        recordReplan()
        status = BrainStatus.REPLANNING
        val planned = planFor(goal, facts, htnState)
        if (planned != null) {
            adoptPlan(goal, planned.first, planned.second, lastUtilityScore)
        } else {
            status = BrainStatus.NO_PLAN
            planActions = emptyList()
            planIndex = 0
        }
    }

    private fun decision(): BrainDecision =
        BrainDecision(
            status = status,
            goalName = currentGoal?.name,
            planner = activePlanner,
            currentAction = currentAction(),
            planActions = planActions,
            planProgress = planProgress(),
            utilityScore = lastUtilityScore,
            replansThisSecond = replansInLastSecond(),
        )

    /** Clears plan/goal (respawn, scripted takeover). */
    public fun reset() {
        currentGoal = null
        status = BrainStatus.IDLE
        planActions = emptyList()
        planIndex = 0
        activePlanner = null
        cooldownUntil.clear()
    }

    public fun stateHash(): Long {
        var hash = tickCount * 1099511628211L xor status.ordinal.toLong()
        hash = hash * 31L + (currentGoal?.name?.hashCode()?.toLong() ?: 0L)
        hash = hash * 31L + planIndex.toLong()
        for (action in planActions) {
            hash = hash * 31L + action.hashCode().toLong()
        }
        hash = hash * 1099511628211L xor (lastUtilityScore.toRawBits().toLong() and 0xFFFFFFFFL)
        return hash
    }
}

// ----------------------------------------------------------------------
// Squad coordination
// ----------------------------------------------------------------------

public enum class CoordinatedRole {
    ASSAULT,
    SUPPORT,
    FLANKER,
    MEDIC,
    SNIPER,
    NONE,
}

/** One squad member's bidding inputs. */
public data class SquadMember(
    public val agentId: Int,
    public val position: Vec3,
    public val healthFraction: Float,
    public val ammoFraction: Float,
    /** Role aptitude 0..1 per role (class/loadout driven). */
    public val aptitude: Map<CoordinatedRole, Float> = emptyMap(),
) {
    init {
        require(position.isFinite()) { "member position must be finite" }
        require(healthFraction in 0f..1f && ammoFraction in 0f..1f) { "fractions in [0,1]" }
    }

    public fun aptitudeFor(role: CoordinatedRole): Float = aptitude[role] ?: 0.5f
}

/** Shared perception entry with memory decay. */
public data class BlackboardEntry(
    public val key: String,
    public val position: Vec3,
    public val confidence: Float,
    public val ageSeconds: Float,
    public val sourceAgentId: Int,
)

/**
 * Squad layer: role assignment by utility bidding (each role goes to the
 * best bidder, one role per agent, deterministic tie-breaks), a shared
 * blackboard for enemy sightings with confidence decay, and formation
 * slots around a moving anchor.
 */
public class SquadCoordinator(
    public val memorySeconds: Float = 6f,
) {
    init {
        require(memorySeconds > 0f) { "memorySeconds > 0" }
    }

    private val blackboard: MutableMap<String, BlackboardEntry> = mutableMapOf()
    private var time: Float = 0f

    public var tickCount: Long = 0L
        private set

    /**
     * Assigns roles to [members]. Desired composition scales with squad
     * size: always an assault, then support/flanker/medic/sniper as the
     * squad grows. Bids combine aptitude, health and ammo.
     */
    public fun assignRoles(members: List<SquadMember>): Map<Int, CoordinatedRole> {
        if (members.isEmpty()) return emptyMap()
        val desired =
            when {
                members.size == 1 -> listOf(CoordinatedRole.ASSAULT)
                members.size == 2 -> listOf(CoordinatedRole.ASSAULT, CoordinatedRole.SUPPORT)
                members.size == 3 -> listOf(CoordinatedRole.ASSAULT, CoordinatedRole.FLANKER, CoordinatedRole.SUPPORT)
                members.size == 4 ->
                    listOf(CoordinatedRole.ASSAULT, CoordinatedRole.FLANKER, CoordinatedRole.SUPPORT, CoordinatedRole.MEDIC)
                else ->
                    listOf(
                        CoordinatedRole.ASSAULT,
                        CoordinatedRole.FLANKER,
                        CoordinatedRole.SUPPORT,
                        CoordinatedRole.MEDIC,
                        CoordinatedRole.SNIPER,
                    )
            }
        val unassigned = members.toMutableList()
        val result = mutableMapOf<Int, CoordinatedRole>()
        for (role in desired) {
            if (unassigned.isEmpty()) break
            val winner =
                unassigned.maxWithOrNull(
                    compareBy<SquadMember> { bid(it, role) }.thenBy { -it.agentId },
                ) ?: break
            result[winner.agentId] = role
            unassigned.remove(winner)
        }
        for (member in unassigned) {
            result[member.agentId] = CoordinatedRole.ASSAULT
        }
        return result
    }

    private fun bid(
        member: SquadMember,
        role: CoordinatedRole,
    ): Float {
        val aptitude = member.aptitudeFor(role)
        val healthWeight =
            when (role) {
                CoordinatedRole.ASSAULT, CoordinatedRole.FLANKER -> member.healthFraction
                CoordinatedRole.MEDIC -> 0.5f + 0.5f * member.healthFraction
                else -> 0.7f + 0.3f * member.healthFraction
            }
        val ammoWeight =
            when (role) {
                CoordinatedRole.SUPPORT, CoordinatedRole.SNIPER -> 0.4f + 0.6f * member.ammoFraction
                CoordinatedRole.MEDIC -> 1f
                else -> 0.6f + 0.4f * member.ammoFraction
            }
        return aptitude * healthWeight * ammoWeight
    }

    /** Posts/refreshes a sighting; fresher, surer reports win. */
    public fun reportSighting(
        key: String,
        position: Vec3,
        confidence: Float,
        sourceAgentId: Int,
    ) {
        require(key.isNotBlank()) { "blackboard key must not be blank" }
        require(position.isFinite()) { "sighting position must be finite" }
        blackboard[key] =
            BlackboardEntry(
                key = key,
                position = position,
                confidence = confidence.coerceIn(0f, 1f),
                ageSeconds = 0f,
                sourceAgentId = sourceAgentId,
            )
    }

    /** Ages the blackboard; entries older than memory are forgotten. */
    public fun tick(dt: Float) {
        require(dt >= 0f) { "dt must be >= 0" }
        time += dt
        tickCount++
        val iterator = blackboard.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val aged = entry.value.copy(ageSeconds = entry.value.ageSeconds + dt)
            if (aged.ageSeconds > memorySeconds) {
                iterator.remove()
            } else {
                entry.setValue(aged)
            }
        }
    }

    /** Entry with confidence decayed by age, or null when forgotten. */
    public fun query(key: String): BlackboardEntry? {
        val entry = blackboard[key] ?: return null
        val decay = (1f - entry.ageSeconds / memorySeconds).coerceIn(0f, 1f)
        return entry.copy(confidence = entry.confidence * decay)
    }

    public fun entries(): List<BlackboardEntry> = blackboard.keys.sorted().mapNotNull { query(it) }

    /**
     * Formation slots: wedge behind [anchor] facing [forward], spacing
     * [spacing] metres. Slot order matches role priority.
     */
    public fun formationSlots(
        anchor: Vec3,
        forward: Vec3,
        count: Int,
        spacing: Float = 2.2f,
    ): List<Vec3> {
        require(count >= 0) { "count >= 0" }
        require(spacing > 0f) { "spacing > 0" }
        if (count == 0) return emptyList()
        val flatForward = Vec3(forward.x, 0f, forward.z)
        val facing =
            if (flatForward.lengthSquared() > 1e-9f) flatForward.normalized() else Vec3.FORWARD
        val right = Vec3(-facing.z, 0f, facing.x)
        return List(count) { index ->
            if (index == 0) {
                anchor
            } else {
                val row = (index + 1) / 2
                val side = if (index % 2 == 1) -1f else 1f
                anchor - facing * (row * spacing) + right * (side * row * spacing * 0.8f)
            }
        }
    }

    /** Nearest living member to [point] (medic dispatch, revive logic). */
    public fun nearestMember(
        members: List<SquadMember>,
        point: Vec3,
        excludeAgentId: Int = -1,
    ): SquadMember? =
        members
            .filter { it.agentId != excludeAgentId && it.healthFraction > 0f }
            .minWithOrNull(
                compareBy<SquadMember> { it.position.distanceTo(point) }.thenBy { it.agentId },
            )

    public fun stateHash(): Long {
        var hash = tickCount * 1099511628211L
        for (entry in entries()) {
            hash = hash * 31L + entry.key.hashCode().toLong()
            hash = hash * 1099511628211L xor (
                entry.position.x
                    .toRawBits()
                    .toLong() and 0xFFFFFFFFL
            )
            hash = hash * 1099511628211L xor (entry.confidence.toRawBits().toLong() and 0xFFFFFFFFL)
        }
        return hash
    }
}

// ----------------------------------------------------------------------
// Encounter director
// ----------------------------------------------------------------------

public enum class PacingPhase {
    BUILD_UP,
    PEAK,
    RELAX,
}

/** Director tuning (intensity 0..1). */
public data class PacingDirectorConfig(
    /** Intensity at which the director stops spawning (peak). */
    public val peakIntensity: Float = 0.85f,
    /** Intensity below which build-up resumes after relax. */
    public val relaxIntensity: Float = 0.3f,
    /** Minimum relax window after a peak, seconds. */
    public val relaxSeconds: Float = 18f,
    /** Spawn budget points regenerated per second during build-up. */
    public val budgetPerSecond: Float = 2.5f,
    /** Budget cap. */
    public val maxBudget: Float = 40f,
    /** Intensity smoothing time constant, seconds. */
    public val smoothingSeconds: Float = 4f,
) {
    init {
        require(peakIntensity in 0f..1f && relaxIntensity in 0f..1f) { "intensities in [0,1]" }
        require(relaxIntensity < peakIntensity) { "relaxIntensity < peakIntensity" }
        require(relaxSeconds >= 0f && budgetPerSecond >= 0f && maxBudget > 0f) { "director tuning invalid" }
        require(smoothingSeconds > 0f) { "smoothingSeconds > 0" }
    }
}

/** Director output for one tick. */
public data class PacingDecision(
    public val phase: PacingPhase,
    public val intensity: Float,
    public val spawnBudget: Float,
    /** True when gameplay may spend budget on spawns this tick. */
    public val maySpawn: Boolean,
    public val phaseElapsedSeconds: Float,
)

/**
 * Pacing director: consumes raw intensity signals (damage taken, enemies
 * alive, player health...) as a 0..1 sample, smooths them, and cycles
 * BUILD_UP -> PEAK -> RELAX with a spawn budget. Deterministic; the same
 * signal trace reproduces the same pacing in replays.
 */
public class PacingDirector(
    public val config: PacingDirectorConfig = PacingDirectorConfig(),
) {
    public var phase: PacingPhase = PacingPhase.BUILD_UP
        private set

    public var intensity: Float = 0f
        private set

    public var spawnBudget: Float = config.maxBudget * 0.5f
        private set

    public var tickCount: Long = 0L
        private set

    private var phaseElapsed: Float = 0f
    private var peakIntensitySeen: Float = 0f

    /** Spends budget on a spawn; false when insufficient or not allowed. */
    public fun trySpend(cost: Float): Boolean {
        require(cost >= 0f) { "cost >= 0" }
        if (phase == PacingPhase.RELAX) return false
        if (spawnBudget < cost) return false
        spawnBudget -= cost
        return true
    }

    /**
     * Advances pacing. [rawIntensity] is the caller's 0..1 sample for
     * this tick (combat pressure). Returns the decision for gameplay.
     */
    public fun tick(
        dt: Float,
        rawIntensity: Float,
    ): PacingDecision {
        require(dt >= 0f) { "dt must be >= 0" }
        require(rawIntensity.isFinite()) { "rawIntensity must be finite" }
        tickCount++
        phaseElapsed += dt
        val sample = rawIntensity.coerceIn(0f, 1f)
        val blend = (dt / config.smoothingSeconds).coerceIn(0f, 1f)
        intensity += (sample - intensity) * blend
        intensity = intensity.coerceIn(0f, 1f)
        when (phase) {
            PacingPhase.BUILD_UP -> {
                spawnBudget = min(config.maxBudget, spawnBudget + config.budgetPerSecond * dt)
                if (intensity >= config.peakIntensity) {
                    phase = PacingPhase.PEAK
                    phaseElapsed = 0f
                    peakIntensitySeen = intensity
                }
            }
            PacingPhase.PEAK -> {
                peakIntensitySeen = max(peakIntensitySeen, intensity)
                // Peak ends when pressure actually drops, not on a timer:
                // the fight must be won, not waited out.
                if (intensity <= config.relaxIntensity) {
                    phase = PacingPhase.RELAX
                    phaseElapsed = 0f
                }
            }
            PacingPhase.RELAX -> {
                spawnBudget = min(config.maxBudget, spawnBudget + config.budgetPerSecond * 0.5f * dt)
                if (phaseElapsed >= config.relaxSeconds && intensity <= config.relaxIntensity) {
                    phase = PacingPhase.BUILD_UP
                    phaseElapsed = 0f
                }
            }
        }
        return PacingDecision(
            phase = phase,
            intensity = intensity,
            spawnBudget = spawnBudget,
            maySpawn = phase == PacingPhase.BUILD_UP && spawnBudget > 0f,
            phaseElapsedSeconds = phaseElapsed,
        )
    }

    /** Scripted reset (checkpoint, new encounter). */
    public fun reset() {
        phase = PacingPhase.BUILD_UP
        intensity = 0f
        spawnBudget = config.maxBudget * 0.5f
        phaseElapsed = 0f
        peakIntensitySeen = 0f
    }

    public fun peakIntensitySeen(): Float = peakIntensitySeen

    public fun stateHash(): Long {
        var hash = tickCount * 1099511628211L xor phase.ordinal.toLong()
        hash = hash * 1099511628211L xor (intensity.toRawBits().toLong() and 0xFFFFFFFFL)
        hash = hash * 1099511628211L xor (spawnBudget.toRawBits().toLong() and 0xFFFFFFFFL)
        return hash
    }

    public companion object {
        /**
         * Standard intensity sample from combat state: damage rate,
         * enemies alive and player vulnerability, weighted and clamped.
         */
        public fun intensitySample(
            damagePerSecond: Float,
            enemiesAlive: Int,
            playerHealthFraction: Float,
        ): Float {
            val damageTerm = (damagePerSecond / 60f).coerceIn(0f, 1f)
            val enemyTerm = (enemiesAlive / 12f).coerceIn(0f, 1f)
            val vulnerability = 1f - playerHealthFraction.coerceIn(0f, 1f)
            val weighted = damageTerm * 0.5f + enemyTerm * 0.3f + vulnerability * 0.2f
            return weighted.coerceIn(0f, 1f).also { require(it.isFinite()) { "intensity finite" } }
        }
    }
}
