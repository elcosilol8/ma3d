package dev.ma3d.gameplay

/**
 * Goal-oriented action planning (GOAP).
 *
 * World state is a set of boolean facts. Actions declare preconditions,
 * effects and a cost; the planner runs A* over fact sets from the current
 * state to any state satisfying the goal, minimising total cost. The
 * heuristic counts unsatisfied goal facts (admissible when every action
 * costs at least 1... costs below 1 still plan correctly, just with a weaker
 * bound; the search remains complete because it explores by f = g + h with
 * g exact and revisits states when a cheaper path appears).
 *
 * Deterministic: actions are expanded in declaration order and priority ties
 * break by insertion order.
 */

public data class GoapAction(
    public val name: String,
    public val preconditions: Map<String, Boolean> = emptyMap(),
    public val effects: Map<String, Boolean> = emptyMap(),
    public val cost: Float = 1f,
) {
    init {
        require(name.isNotBlank()) { "action name must not be blank" }
        require(cost.isFinite() && cost > 0f) { "action cost must be > 0, got $cost" }
    }

    public fun isApplicable(state: Map<String, Boolean>): Boolean = preconditions.all { (key, value) -> (state[key] ?: false) == value }

    /** State after applying effects (new map; input untouched). */
    public fun applyTo(state: Map<String, Boolean>): Map<String, Boolean> = state + effects
}

public data class GoapGoal(
    public val name: String,
    public val conditions: Map<String, Boolean>,
    /** Higher priority goals are preferred by [GoapPlanner.planForGoals]. */
    public val priority: Int = 0,
) {
    init {
        require(name.isNotBlank()) { "goal name must not be blank" }
        require(conditions.isNotEmpty()) { "goal '$name' needs conditions" }
    }

    public fun isSatisfiedBy(state: Map<String, Boolean>): Boolean = conditions.all { (key, value) -> (state[key] ?: false) == value }

    /** Number of goal conditions not yet satisfied (heuristic input). */
    public fun unsatisfiedCount(state: Map<String, Boolean>): Int = conditions.count { (key, value) -> (state[key] ?: false) != value }
}

public data class GoapPlan(
    public val goal: GoapGoal,
    public val actions: List<GoapAction>,
    public val totalCost: Float,
    public val expandedNodes: Int,
) {
    public val isEmpty: Boolean get() = actions.isEmpty()

    public fun actionNames(): List<String> = actions.map { it.name }
}

public class GoapPlanner(
    public val actions: List<GoapAction>,
) {
    init {
        require(actions.map { it.name }.distinct().size == actions.size) {
            "duplicate GOAP action names"
        }
    }

    private data class SearchNode(
        val state: Map<String, Boolean>,
        val g: Float,
        val f: Float,
        val order: Int,
        val path: List<GoapAction>,
    )

    /**
     * Plans from [initialState] to [goal], or null when unreachable.
     * An already-satisfied goal yields an empty plan with cost 0.
     */
    public fun plan(
        initialState: Map<String, Boolean>,
        goal: GoapGoal,
        maxExpanded: Int = 10000,
    ): GoapPlan? {
        if (goal.isSatisfiedBy(initialState)) {
            return GoapPlan(goal, emptyList(), 0f, 0)
        }
        val open =
            java.util.PriorityQueue<SearchNode>(
                compareBy<SearchNode> { it.f }.thenBy { it.order },
            )
        val bestG = HashMap<Map<String, Boolean>, Float>()
        var order = 0
        var expanded = 0
        open.add(
            SearchNode(
                initialState,
                0f,
                goal.unsatisfiedCount(initialState).toFloat(),
                order++,
                emptyList(),
            ),
        )
        bestG[initialState] = 0f
        while (open.isNotEmpty()) {
            val node = open.poll()
            if (node.g > (bestG[node.state] ?: Float.POSITIVE_INFINITY)) continue
            expanded++
            if (expanded > maxExpanded) return null
            if (goal.isSatisfiedBy(node.state)) {
                return GoapPlan(goal, node.path, node.g, expanded)
            }
            for (action in actions) {
                if (!action.isApplicable(node.state)) continue
                val nextState = action.applyTo(node.state)
                if (nextState == node.state) continue
                val nextG = node.g + action.cost
                if (nextG < (bestG[nextState] ?: Float.POSITIVE_INFINITY)) {
                    bestG[nextState] = nextG
                    val h = goal.unsatisfiedCount(nextState).toFloat()
                    open.add(
                        SearchNode(
                            nextState,
                            nextG,
                            nextG + h,
                            order++,
                            node.path + action,
                        ),
                    )
                }
            }
        }
        return null
    }

    /**
     * Tries goals in priority order (highest first, declaration order for
     * ties) and returns the first achievable plan. Goals already satisfied
     * are skipped unless [includeSatisfied] is set.
     */
    public fun planForGoals(
        initialState: Map<String, Boolean>,
        goals: List<GoapGoal>,
        includeSatisfied: Boolean = false,
    ): GoapPlan? {
        val ordered =
            goals
                .withIndex()
                .sortedWith(
                    compareByDescending<IndexedValue<GoapGoal>> { it.value.priority }
                        .thenBy { it.index },
                ).map { it.value }
        for (goal in ordered) {
            if (!includeSatisfied && goal.isSatisfiedBy(initialState)) continue
            val plan = plan(initialState, goal)
            if (plan != null) return plan
        }
        return null
    }

    /** Actions whose preconditions hold in [state], declaration order. */
    public fun applicableActions(state: Map<String, Boolean>): List<GoapAction> = actions.filter { it.isApplicable(state) }
}

/**
 * Executes a plan step by step against a live world-state provider. The
 * executor validates preconditions before each action; when the world
 * diverges (precondition broken) it reports [Status.INVALIDATED] so the
 * agent can replan, which is the standard GOAP runtime loop.
 */
public class GoapExecutor(
    public var plan: GoapPlan,
) {
    public enum class Status { RUNNING, COMPLETED, INVALIDATED }

    public var currentIndex: Int = 0
        private set

    public var status: Status = if (plan.isEmpty) Status.COMPLETED else Status.RUNNING
        private set

    public fun currentAction(): GoapAction? = if (status == Status.RUNNING) plan.actions.getOrNull(currentIndex) else null

    /**
     * Marks the current action done. [worldState] is the state after the
     * action's effects were applied by the game; the next action's
     * preconditions are checked against it.
     */
    public fun completeCurrentAction(worldState: Map<String, Boolean>): Status {
        if (status != Status.RUNNING) return status
        currentIndex++
        if (currentIndex >= plan.actions.size) {
            status =
                if (plan.goal.isSatisfiedBy(worldState)) {
                    Status.COMPLETED
                } else {
                    Status.INVALIDATED
                }
            return status
        }
        val next = plan.actions[currentIndex]
        if (!next.isApplicable(worldState)) {
            status = Status.INVALIDATED
        }
        return status
    }

    /** Checks the current action is still applicable; invalidates if not. */
    public fun validate(worldState: Map<String, Boolean>): Status {
        if (status != Status.RUNNING) return status
        val current = currentAction() ?: return status
        if (!current.isApplicable(worldState)) {
            status = Status.INVALIDATED
        }
        return status
    }

    public fun restart(newPlan: GoapPlan) {
        plan = newPlan
        currentIndex = 0
        status = if (newPlan.isEmpty) Status.COMPLETED else Status.RUNNING
    }

    public fun progress(): Float =
        if (plan.actions.isEmpty()) {
            1f
        } else {
            currentIndex.toFloat() / plan.actions.size.toFloat()
        }
}

/** Mutable fact store with change listeners, the usual GOAP world model. */
public class FactStore(
    initial: Map<String, Boolean> = emptyMap(),
) {
    private val facts: MutableMap<String, Boolean> = initial.toMutableMap()
    private val listeners: MutableList<(String, Boolean) -> Unit> = mutableListOf()

    public fun get(key: String): Boolean = facts[key] ?: false

    public fun set(
        key: String,
        value: Boolean,
    ) {
        val previous = facts[key]
        if (previous == value) return
        facts[key] = value
        for (listener in listeners.toList()) listener(key, value)
    }

    public fun toggle(key: String): Boolean {
        val next = !get(key)
        set(key, next)
        return next
    }

    public fun snapshot(): Map<String, Boolean> = facts.toMap()

    public fun applyEffects(effects: Map<String, Boolean>) {
        for ((key, value) in effects) set(key, value)
    }

    public fun addListener(listener: (String, Boolean) -> Unit) {
        listeners.add(listener)
    }

    public fun keys(): List<String> = facts.keys.sorted()
}
