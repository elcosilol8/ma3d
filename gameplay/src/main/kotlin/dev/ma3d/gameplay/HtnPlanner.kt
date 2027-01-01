package dev.ma3d.gameplay

// Hierarchical Task Network (HTN) planning for NPC behaviour.
//
// Where GOAP searches action space from a goal and behaviour trees encode
// reactions, HTN encodes *expertise*: compound tasks ("clear the room",
// "patrol the village") decompose through methods into primitive actions
// ("move to", "shoot", "reload"), with preconditions and effects tracked on
// a symbolic world state. Designers author the decomposition; the planner
// searches method orderings with backtracking until a full primitive plan
// whose preconditions hold in sequence is found.
//
// The planner is a total-order forward decomposition search: it maintains a
// task stack and a working copy of the world state, applies primitive
// effects as it commits to them, and backtracks over method choices when a
// branch dead-ends. Deterministic: methods are tried in authored order
// (optionally sorted by a caller-supplied score), no hash iteration affects
// the result, and a node budget bounds worst-case planning time per tick --
// when the budget runs out the planner returns the best partial plan found
// instead of hitching the frame.

/** A symbolic fact value in the planning world state. */
public sealed interface HtnValue {
    public data class Bool(
        public val value: Boolean,
    ) : HtnValue

    public data class Num(
        public val value: Float,
    ) : HtnValue

    public data class Text(
        public val value: String,
    ) : HtnValue

    public data class Entity(
        public val id: Int,
    ) : HtnValue
}

/**
 * Immutable symbolic world state: fact name -> value. Planning works on
 * copies; the live game state is never mutated by the planner.
 */
public class HtnWorldState(
    facts: Map<String, HtnValue> = emptyMap(),
) {
    private val facts: Map<String, HtnValue> = facts.toMap()

    public fun get(name: String): HtnValue? = facts[name]

    public fun bool(
        name: String,
        default: Boolean = false,
    ): Boolean = (facts[name] as? HtnValue.Bool)?.value ?: default

    public fun num(
        name: String,
        default: Float = 0f,
    ): Float = (facts[name] as? HtnValue.Num)?.value ?: default

    public fun text(name: String): String? = (facts[name] as? HtnValue.Text)?.value

    public fun entity(name: String): Int? = (facts[name] as? HtnValue.Entity)?.id

    public fun has(name: String): Boolean = facts.containsKey(name)

    public fun with(
        name: String,
        value: HtnValue,
    ): HtnWorldState = HtnWorldState(facts + (name to value))

    public fun without(name: String): HtnWorldState = HtnWorldState(facts - name)

    public fun applyAll(effects: List<HtnEffect>): HtnWorldState {
        var state = this
        for (effect in effects) {
            state =
                when (effect) {
                    is HtnEffect.Set -> state.with(effect.name, effect.value)
                    is HtnEffect.Clear -> state.without(effect.name)
                    is HtnEffect.AddNum ->
                        state.with(effect.name, HtnValue.Num(state.num(effect.name) + effect.delta))
                }
        }
        return state
    }

    public fun factNames(): Set<String> = facts.keys

    public fun snapshot(): Map<String, HtnValue> = facts.toMap()

    override fun equals(other: Any?): Boolean = other is HtnWorldState && facts == other.facts

    override fun hashCode(): Int = facts.hashCode()

    override fun toString(): String = "HtnWorldState$facts"

    public companion object {
        public val EMPTY: HtnWorldState = HtnWorldState()

        public fun of(vararg facts: Pair<String, HtnValue>): HtnWorldState = HtnWorldState(mapOf(*facts))
    }
}

/** A precondition over the world state. */
public sealed interface HtnCondition {
    public fun test(state: HtnWorldState): Boolean

    public fun describe(): String

    public data class IsTrue(
        public val name: String,
    ) : HtnCondition {
        override fun test(state: HtnWorldState): Boolean = state.bool(name)

        override fun describe(): String = "$name == true"
    }

    public data class IsFalse(
        public val name: String,
    ) : HtnCondition {
        override fun test(state: HtnWorldState): Boolean = !state.bool(name)

        override fun describe(): String = "$name == false"
    }

    public data class NumAtLeast(
        public val name: String,
        public val threshold: Float,
    ) : HtnCondition {
        override fun test(state: HtnWorldState): Boolean = state.num(name) >= threshold

        override fun describe(): String = "$name >= $threshold"
    }

    public data class NumAtMost(
        public val name: String,
        public val threshold: Float,
    ) : HtnCondition {
        override fun test(state: HtnWorldState): Boolean = state.num(name) <= threshold

        override fun describe(): String = "$name <= $threshold"
    }

    public data class Equals(
        public val name: String,
        public val value: HtnValue,
    ) : HtnCondition {
        override fun test(state: HtnWorldState): Boolean = state.get(name) == value

        override fun describe(): String = "$name == $value"
    }

    public data class Exists(
        public val name: String,
    ) : HtnCondition {
        override fun test(state: HtnWorldState): Boolean = state.has(name)

        override fun describe(): String = "exists($name)"
    }

    public data class Not(
        public val inner: HtnCondition,
    ) : HtnCondition {
        override fun test(state: HtnWorldState): Boolean = !inner.test(state)

        override fun describe(): String = "not(${inner.describe()})"
    }

    public data class All(
        public val conditions: List<HtnCondition>,
    ) : HtnCondition {
        override fun test(state: HtnWorldState): Boolean = conditions.all { it.test(state) }

        override fun describe(): String = conditions.joinToString(" && ") { it.describe() }
    }

    public data class Any(
        public val conditions: List<HtnCondition>,
    ) : HtnCondition {
        override fun test(state: HtnWorldState): Boolean = conditions.any { it.test(state) }

        override fun describe(): String = conditions.joinToString(" || ") { it.describe() }
    }
}

/** A world-state mutation a primitive action is expected to cause. */
public sealed interface HtnEffect {
    public data class Set(
        public val name: String,
        public val value: HtnValue,
    ) : HtnEffect

    public data class Clear(
        public val name: String,
    ) : HtnEffect

    public data class AddNum(
        public val name: String,
        public val delta: Float,
    ) : HtnEffect
}

/** A task in the network: primitive (executable) or compound (decomposable). */
public sealed interface HtnTask {
    public val name: String

    /** Parameters bound at authoring time (target id, position name, ...). */
    public val parameters: Map<String, HtnValue>
}

/** An executable action with preconditions, effects and a planning cost. */
public data class HtnPrimitiveTask(
    override val name: String,
    public val preconditions: List<HtnCondition> = emptyList(),
    public val effects: List<HtnEffect> = emptyList(),
    public val cost: Float = 1f,
    override val parameters: Map<String, HtnValue> = emptyMap(),
) : HtnTask {
    init {
        require(name.isNotBlank()) { "task name must not be blank" }
        require(cost.isFinite() && cost >= 0f) { "task cost must be >= 0" }
    }

    public fun canRun(state: HtnWorldState): Boolean = preconditions.all { it.test(state) }

    public fun unmetConditions(state: HtnWorldState): List<HtnCondition> = preconditions.filter { !it.test(state) }
}

/** A compound task decomposed by one of its methods. */
public data class HtnCompoundTask(
    override val name: String,
    override val parameters: Map<String, HtnValue> = emptyMap(),
) : HtnTask {
    init {
        require(name.isNotBlank()) { "task name must not be blank" }
    }
}

/**
 * One decomposition method for a compound task: when [conditions] hold, the
 * task expands into [subtasks] (in order). [score] lets utility scoring
 * reorder methods at plan time; higher is tried first when the planner is
 * configured to sort by score.
 */
public data class HtnMethod(
    public val name: String,
    public val conditions: List<HtnCondition> = emptyList(),
    public val subtasks: List<HtnTask>,
    public val score: Float = 0f,
) {
    init {
        require(name.isNotBlank()) { "method name must not be blank" }
    }

    public fun applicable(state: HtnWorldState): Boolean = conditions.all { it.test(state) }
}

/** The task network: compound task name -> its methods, in authored order. */
public class HtnDomain {
    private val methodsByTask: MutableMap<String, MutableList<HtnMethod>> = mutableMapOf()

    public fun addMethod(
        compoundTaskName: String,
        method: HtnMethod,
    ): HtnDomain {
        require(compoundTaskName.isNotBlank()) { "compound task name must not be blank" }
        methodsByTask.getOrPut(compoundTaskName) { mutableListOf() }.add(method)
        return this
    }

    public fun methodsFor(compoundTaskName: String): List<HtnMethod> = methodsByTask[compoundTaskName]?.toList() ?: emptyList()

    public fun compoundTaskNames(): Set<String> = methodsByTask.keys.toSet()

    public fun methodCount(): Int = methodsByTask.values.sumOf { it.size }

    /**
     * Static validation: every compound task referenced by a method exists,
     * no method is empty, and there are no immediate self-recursion cycles
     * without an intervening primitive (a common authoring mistake that
     * would make the planner spin until its budget dies).
     */
    public fun validate(): List<String> {
        val problems = mutableListOf<String>()
        for ((taskName, methods) in methodsByTask) {
            for (method in methods) {
                if (method.subtasks.isEmpty()) {
                    problems.add("method ${method.name} of $taskName has no subtasks")
                }
                for (subtask in method.subtasks) {
                    if (subtask is HtnCompoundTask && subtask.name !in methodsByTask) {
                        problems.add(
                            "method ${method.name} references unknown compound task ${subtask.name}",
                        )
                    }
                }
                val firstSubtask = method.subtasks.firstOrNull()
                if (firstSubtask is HtnCompoundTask && firstSubtask.name == taskName) {
                    problems.add("method ${method.name} of $taskName recurses immediately")
                }
            }
        }
        return problems
    }
}

/** A found plan: primitive actions in execution order. */
public class HtnPlan(
    public val actions: List<HtnPrimitiveTask>,
    public val totalCost: Float,
    /** World state expected after the whole plan executes. */
    public val expectedFinalState: HtnWorldState,
    /** Decomposition trace ("task via method") for debug overlays. */
    public val trace: List<String>,
    /** True when the node budget cut the search and this plan is partial. */
    public val partial: Boolean,
) {
    public val isEmpty: Boolean
        get() = actions.isEmpty()

    public fun actionNames(): List<String> = actions.map { it.name }

    public companion object {
        public fun empty(state: HtnWorldState): HtnPlan = HtnPlan(emptyList(), 0f, state, emptyList(), partial = false)
    }
}

/** Planner configuration. */
public data class HtnPlannerConfig(
    /** Maximum decomposition steps before returning a partial plan. */
    public val nodeBudget: Int = 2000,
    /** Maximum compound-task nesting depth. */
    public val maxDepth: Int = 32,
    /** Try higher-scored methods first instead of authored order. */
    public val sortMethodsByScore: Boolean = false,
) {
    init {
        require(nodeBudget >= 1) { "nodeBudget must be >= 1" }
        require(maxDepth >= 1) { "maxDepth must be >= 1" }
    }
}

/**
 * Total-order HTN planner with backtracking over method choices.
 *
 * The search state is (task stack, world state, plan so far). Primitive
 * tasks check preconditions and apply effects; compound tasks branch over
 * applicable methods. Because effects are applied during planning, later
 * preconditions see the consequences of earlier actions -- the property
 * that makes HTN plans executable without a separate validator.
 */
public class HtnPlanner(
    public val domain: HtnDomain,
    public val config: HtnPlannerConfig = HtnPlannerConfig(),
) {
    private var nodesExpanded: Int = 0
    private var budgetExhausted: Boolean = false
    private var bestPartial: HtnPlan? = null

    /** Nodes expanded by the most recent [plan] call (profiling). */
    public var lastNodesExpanded: Int = 0
        private set

    /**
     * Plans for [rootTask] from [initialState]. Returns null when no
     * decomposition satisfies all preconditions; returns a partial plan
     * (flagged) when the node budget runs out mid-search.
     */
    public fun plan(
        rootTask: HtnTask,
        initialState: HtnWorldState,
    ): HtnPlan? {
        nodesExpanded = 0
        budgetExhausted = false
        bestPartial = null
        val result =
            search(
                taskStack = listOf(rootTask),
                state = initialState,
                actions = emptyList(),
                trace = emptyList(),
                depth = 0,
            )
        lastNodesExpanded = nodesExpanded
        return result ?: bestPartial
    }

    private fun search(
        taskStack: List<HtnTask>,
        state: HtnWorldState,
        actions: List<HtnPrimitiveTask>,
        trace: List<String>,
        depth: Int,
    ): HtnPlan? {
        if (taskStack.isEmpty()) {
            return HtnPlan(
                actions = actions,
                totalCost = actions.sumOf { it.cost.toDouble() }.toFloat(),
                expectedFinalState = state,
                trace = trace,
                partial = false,
            )
        }
        if (budgetExhausted) return null
        nodesExpanded++
        if (nodesExpanded > config.nodeBudget) {
            budgetExhausted = true
            if (actions.isNotEmpty()) {
                bestPartial =
                    HtnPlan(
                        actions = actions,
                        totalCost = actions.sumOf { it.cost.toDouble() }.toFloat(),
                        expectedFinalState = state,
                        trace = trace,
                        partial = true,
                    )
            }
            return null
        }
        val head = taskStack.first()
        val rest = taskStack.drop(1)
        return when (head) {
            is HtnPrimitiveTask -> {
                if (!head.canRun(state)) {
                    null
                } else {
                    search(
                        taskStack = rest,
                        state = state.applyAll(head.effects),
                        actions = actions + head,
                        trace = trace,
                        depth = depth,
                    )
                }
            }
            is HtnCompoundTask -> {
                if (depth >= config.maxDepth) {
                    null
                } else {
                    val methods = domain.methodsFor(head.name)
                    val ordered =
                        if (config.sortMethodsByScore) {
                            methods.sortedByDescending { it.score }
                        } else {
                            methods
                        }
                    var result: HtnPlan? = null
                    for (method in ordered) {
                        if (budgetExhausted) break
                        if (!method.applicable(state)) continue
                        result =
                            search(
                                taskStack = method.subtasks + rest,
                                state = state,
                                actions = actions,
                                trace = trace + "${head.name} via ${method.name}",
                                depth = depth + 1,
                            )
                        if (result != null) break
                    }
                    result
                }
            }
        }
    }
}

/** Execution status of a running plan. */
public enum class HtnExecutionStatus {
    RUNNING,
    SUCCEEDED,
    FAILED,
    INVALIDATED,
}

/**
 * Runs an [HtnPlan] one primitive at a time against the live world. Before
 * each action its preconditions are re-checked against fresh state; if the
 * world changed under the plan (target died, door locked), execution stops
 * with [HtnExecutionStatus.INVALIDATED] and the caller replans -- the
 * standard HTN runtime loop.
 */
public class HtnPlanExecutor(
    public var plan: HtnPlan,
) {
    public var currentIndex: Int = 0
        private set

    public var status: HtnExecutionStatus =
        if (plan.isEmpty) HtnExecutionStatus.SUCCEEDED else HtnExecutionStatus.RUNNING
        private set

    public fun currentAction(): HtnPrimitiveTask? = if (status == HtnExecutionStatus.RUNNING) plan.actions.getOrNull(currentIndex) else null

    public fun remainingActions(): List<HtnPrimitiveTask> =
        if (currentIndex >= plan.actions.size) {
            emptyList()
        } else {
            plan.actions.subList(currentIndex, plan.actions.size)
        }

    /**
     * Validates the current action against [liveState]. Returns the action
     * to execute now, or null when the plan finished/invalidated.
     */
    public fun nextAction(liveState: HtnWorldState): HtnPrimitiveTask? {
        if (status != HtnExecutionStatus.RUNNING) return null
        val action = plan.actions.getOrNull(currentIndex)
        if (action == null) {
            status = HtnExecutionStatus.SUCCEEDED
            return null
        }
        if (!action.canRun(liveState)) {
            status = HtnExecutionStatus.INVALIDATED
            return null
        }
        return action
    }

    /** Marks the current action done (success) or failed. */
    public fun completeCurrent(success: Boolean) {
        if (status != HtnExecutionStatus.RUNNING) return
        if (!success) {
            status = HtnExecutionStatus.FAILED
            return
        }
        currentIndex++
        if (currentIndex >= plan.actions.size) {
            status = HtnExecutionStatus.SUCCEEDED
        }
    }

    /** Replaces the plan (after replan) and restarts execution. */
    public fun restart(newPlan: HtnPlan) {
        plan = newPlan
        currentIndex = 0
        status = if (newPlan.isEmpty) HtnExecutionStatus.SUCCEEDED else HtnExecutionStatus.RUNNING
    }

    public fun progress(): Float = if (plan.actions.isEmpty()) 1f else currentIndex.toFloat() / plan.actions.size
}

/**
 * Convenience builder for common NPC domains. The combat domain here is the
 * flagship guard behaviour: engage when armed and healthy, reload when dry,
 * take cover when hurt, flee when hopeless -- expressed as decomposition
 * expertise rather than a reaction tree.
 */
public object HtnDomains {
    public fun guardDomain(): HtnDomain {
        val domain = HtnDomain()
        domain.addMethod(
            "be_guard",
            HtnMethod(
                name = "engage_when_able",
                conditions =
                    listOf(
                        HtnCondition.IsTrue("enemy_visible"),
                        HtnCondition.NumAtLeast("health", 30f),
                    ),
                subtasks = listOf(HtnCompoundTask("engage_enemy")),
            ),
        )
        domain.addMethod(
            "be_guard",
            HtnMethod(
                name = "take_cover_when_hurt",
                conditions =
                    listOf(
                        HtnCondition.IsTrue("enemy_visible"),
                        HtnCondition.NumAtMost("health", 30f),
                    ),
                subtasks =
                    listOf(
                        HtnPrimitiveTask(
                            "move_to_cover",
                            effects = listOf(HtnEffect.Set("in_cover", HtnValue.Bool(true))),
                        ),
                        HtnPrimitiveTask(
                            "heal",
                            preconditions = listOf(HtnCondition.IsTrue("in_cover")),
                            effects = listOf(HtnEffect.AddNum("health", 50f)),
                        ),
                    ),
            ),
        )
        domain.addMethod(
            "be_guard",
            HtnMethod(
                name = "patrol_when_calm",
                conditions = listOf(HtnCondition.IsFalse("enemy_visible")),
                subtasks =
                    listOf(
                        HtnPrimitiveTask("patrol_route"),
                        HtnPrimitiveTask("look_around"),
                    ),
            ),
        )
        domain.addMethod(
            "engage_enemy",
            HtnMethod(
                name = "shoot_when_loaded",
                conditions = listOf(HtnCondition.NumAtLeast("ammo", 1f)),
                subtasks =
                    listOf(
                        HtnPrimitiveTask(
                            "aim",
                            effects = listOf(HtnEffect.Set("aiming", HtnValue.Bool(true))),
                        ),
                        HtnPrimitiveTask(
                            "shoot",
                            preconditions =
                                listOf(
                                    HtnCondition.IsTrue("aiming"),
                                    HtnCondition.NumAtLeast("ammo", 1f),
                                ),
                            effects =
                                listOf(
                                    HtnEffect.AddNum("ammo", -1f),
                                    HtnEffect.Set("enemy_visible", HtnValue.Bool(false)),
                                ),
                        ),
                    ),
            ),
        )
        domain.addMethod(
            "engage_enemy",
            HtnMethod(
                name = "reload_then_shoot",
                conditions = listOf(HtnCondition.NumAtMost("ammo", 0f)),
                subtasks =
                    listOf(
                        HtnPrimitiveTask(
                            "reload",
                            effects = listOf(HtnEffect.Set("ammo", HtnValue.Num(12f))),
                        ),
                        HtnCompoundTask("engage_enemy"),
                    ),
            ),
        )
        return domain
    }
}
