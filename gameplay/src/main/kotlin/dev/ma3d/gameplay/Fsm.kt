package dev.ma3d.gameplay

/**
 * Finite state machines: flat FSM with guarded transitions, a pushdown
 * automaton (stack of states for menus/interrupts) and timed transitions.
 *
 * States are identified by enum/string keys supplied by the caller; each
 * state has enter/update/exit hooks receiving a context object. Transitions
 * are evaluated in declaration order each update; at most one transition
 * fires per update, which keeps behaviour predictable and replayable.
 */

public class FsmState<C>(
    public val name: String,
    public val onEnter: ((C) -> Unit)? = null,
    public val onUpdate: ((C, Float) -> Unit)? = null,
    public val onExit: ((C) -> Unit)? = null,
) {
    init {
        require(name.isNotBlank()) { "state name must not be blank" }
    }
}

public class FsmTransition<C>(
    public val from: String,
    public val to: String,
    public val guard: (C) -> Boolean,
    /** Optional minimum time in the source state before this can fire. */
    public val minTimeInState: Float = 0f,
) {
    init {
        require(minTimeInState.isFinite() && minTimeInState >= 0f) {
            "minTimeInState must be >= 0, got $minTimeInState"
        }
    }
}

public class FiniteStateMachine<C>(
    states: List<FsmState<C>>,
    transitions: List<FsmTransition<C>> = emptyList(),
    public val initialState: String,
) {
    private val stateMap: Map<String, FsmState<C>>
    private val transitionList: List<FsmTransition<C>> = transitions.toList()
    private val anyTransitions: MutableList<FsmTransition<C>> = mutableListOf()

    public var currentStateName: String = initialState
        private set

    public var timeInState: Float = 0f
        private set

    public var totalTime: Float = 0f
        private set

    public var transitionCount: Int = 0
        private set

    private var started: Boolean = false

    init {
        require(states.isNotEmpty()) { "FSM needs at least one state" }
        require(states.map { it.name }.distinct().size == states.size) {
            "duplicate FSM state names"
        }
        stateMap = states.associateBy { it.name }
        require(initialState in stateMap) { "unknown initial state: $initialState" }
        for (transition in transitionList) {
            require(transition.from in stateMap) {
                "transition from unknown state: ${transition.from}"
            }
            require(transition.to in stateMap) {
                "transition to unknown state: ${transition.to}"
            }
        }
    }

    public fun currentState(): FsmState<C> = stateMap.getValue(currentStateName)

    public fun stateNames(): List<String> = stateMap.keys.sorted()

    /** Adds a transition that can fire from any state (interrupt). */
    public fun addAnyTransition(
        to: String,
        guard: (C) -> Boolean,
        minTimeInState: Float = 0f,
    ) {
        require(to in stateMap) { "transition to unknown state: $to" }
        anyTransitions.add(FsmTransition(ANY, to, guard, minTimeInState))
    }

    /**
     * Advances the machine: enters the initial state on first call, checks
     * transitions (any-state first, then state transitions, declaration
     * order), then updates the (possibly new) current state.
     * Returns true when a transition fired.
     */
    public fun update(
        context: C,
        dt: Float,
    ): Boolean {
        require(dt.isFinite() && dt >= 0f) { "dt must be >= 0, got $dt" }
        totalTime += dt
        if (!started) {
            started = true
            currentState().onEnter?.invoke(context)
        }
        timeInState += dt
        val candidates =
            anyTransitions +
                transitionList.filter {
                    it.from == currentStateName
                }
        for (transition in candidates) {
            if (transition.to == currentStateName) continue
            if (timeInState < transition.minTimeInState) continue
            if (transition.guard(context)) {
                changeState(context, transition.to)
                currentState().onUpdate?.invoke(context, dt)
                return true
            }
        }
        currentState().onUpdate?.invoke(context, dt)
        return false
    }

    /** Forces a transition, running exit/enter hooks. */
    public fun changeState(
        context: C,
        to: String,
    ) {
        require(to in stateMap) { "unknown state: $to" }
        if (!started) {
            started = true
            currentStateName = to
            timeInState = 0f
            currentState().onEnter?.invoke(context)
            return
        }
        if (to == currentStateName) return
        currentState().onExit?.invoke(context)
        currentStateName = to
        timeInState = 0f
        transitionCount++
        currentState().onEnter?.invoke(context)
    }

    /** Restarts the machine at the initial state (exit hook runs if started). */
    public fun reset(context: C) {
        if (started) {
            currentState().onExit?.invoke(context)
        }
        started = false
        currentStateName = initialState
        timeInState = 0f
        totalTime = 0f
        transitionCount = 0
    }

    public fun isIn(stateName: String): Boolean = currentStateName == stateName

    public companion object {
        public const val ANY: String = "*"
    }
}

/**
 * Pushdown automaton: a stack of states. Push for interrupts (stunned,
 * dialogue, pause menu), pop to resume the state underneath. Only the top
 * state updates; enter/exit hooks run on push/pop, pause/resume hooks are
 * modelled by exit/enter of the covered state when [notifyCovered] is set.
 */
public class PushdownAutomaton<C>(
    states: List<FsmState<C>>,
    initialState: String,
    public val notifyCovered: Boolean = false,
) {
    private val stateMap: Map<String, FsmState<C>>
    private val stack: MutableList<String> = mutableListOf(initialState)
    private var started: Boolean = false

    public var timeInTopState: Float = 0f
        private set

    init {
        require(states.isNotEmpty()) { "pushdown automaton needs states" }
        require(states.map { it.name }.distinct().size == states.size) {
            "duplicate state names"
        }
        stateMap = states.associateBy { it.name }
        require(initialState in stateMap) { "unknown initial state: $initialState" }
    }

    public val depth: Int get() = stack.size

    public fun currentStateName(): String = stack.last()

    public fun stackSnapshot(): List<String> = stack.toList()

    public fun contains(stateName: String): Boolean = stateName in stack

    private fun ensureStarted(context: C) {
        if (!started) {
            started = true
            stateMap.getValue(stack.last()).onEnter?.invoke(context)
        }
    }

    public fun push(
        context: C,
        stateName: String,
    ) {
        require(stateName in stateMap) { "unknown state: $stateName" }
        ensureStarted(context)
        if (notifyCovered) {
            stateMap.getValue(stack.last()).onExit?.invoke(context)
        }
        stack.add(stateName)
        timeInTopState = 0f
        stateMap.getValue(stateName).onEnter?.invoke(context)
    }

    /** Pops the top state; returns its name, or null when only the base remains. */
    public fun pop(context: C): String? {
        ensureStarted(context)
        if (stack.size <= 1) return null
        val popped = stack.removeAt(stack.lastIndex)
        stateMap.getValue(popped).onExit?.invoke(context)
        timeInTopState = 0f
        if (notifyCovered) {
            stateMap.getValue(stack.last()).onEnter?.invoke(context)
        }
        return popped
    }

    /** Replaces the top state without growing the stack. */
    public fun replace(
        context: C,
        stateName: String,
    ) {
        require(stateName in stateMap) { "unknown state: $stateName" }
        ensureStarted(context)
        val old = stack.last()
        if (old == stateName) return
        stateMap.getValue(old).onExit?.invoke(context)
        stack[stack.lastIndex] = stateName
        timeInTopState = 0f
        stateMap.getValue(stateName).onEnter?.invoke(context)
    }

    public fun update(
        context: C,
        dt: Float,
    ) {
        require(dt.isFinite() && dt >= 0f) { "dt must be >= 0, got $dt" }
        ensureStarted(context)
        timeInTopState += dt
        stateMap.getValue(stack.last()).onUpdate?.invoke(context, dt)
    }
}

/** Builder DSL for readable FSM construction. */
public class FsmBuilder<C> {
    private val states: MutableList<FsmState<C>> = mutableListOf()
    private val transitions: MutableList<FsmTransition<C>> = mutableListOf()
    private var initial: String? = null

    public fun state(
        name: String,
        onEnter: ((C) -> Unit)? = null,
        onUpdate: ((C, Float) -> Unit)? = null,
        onExit: ((C) -> Unit)? = null,
    ): FsmBuilder<C> {
        states.add(FsmState(name, onEnter, onUpdate, onExit))
        if (initial == null) initial = name
        return this
    }

    public fun initial(name: String): FsmBuilder<C> {
        initial = name
        return this
    }

    public fun transition(
        from: String,
        to: String,
        minTimeInState: Float = 0f,
        guard: (C) -> Boolean,
    ): FsmBuilder<C> {
        transitions.add(FsmTransition(from, to, guard, minTimeInState))
        return this
    }

    /** Timed transition: fires after [seconds] in the source state. */
    public fun after(
        from: String,
        to: String,
        seconds: Float,
    ): FsmBuilder<C> {
        transitions.add(FsmTransition(from, to, { true }, seconds))
        return this
    }

    public fun build(): FiniteStateMachine<C> {
        val initialState =
            initial
                ?: throw IllegalStateException("FSM builder has no states")
        return FiniteStateMachine(states.toList(), transitions.toList(), initialState)
    }
}
