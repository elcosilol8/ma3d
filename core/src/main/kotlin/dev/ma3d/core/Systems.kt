package dev.ma3d.core

/**
 * Synchronous typed event bus. Handlers run in subscription order on the
 * publisher's thread; unsubscribing during dispatch is safe. Deterministic
 * by construction: no queues, no threads, no timing dependence.
 */
public class EventBus {
    public class Subscription internal constructor(
        private val unsubscribeAction: () -> Unit,
    ) {
        private var active: Boolean = true

        public fun unsubscribe() {
            if (!active) return
            active = false
            unsubscribeAction()
        }
    }

    private val handlers: MutableMap<Class<*>, MutableList<(Any) -> Unit>> = mutableMapOf()
    private val wildcardHandlers: MutableList<(Any) -> Unit> = mutableListOf()

    public inline fun <reified T : Any> subscribe(noinline handler: (T) -> Unit): Subscription = subscribe(T::class.java, handler)

    public fun <T : Any> subscribe(
        eventType: Class<T>,
        handler: (T) -> Unit,
    ): Subscription {
        @Suppress("UNCHECKED_CAST")
        val erased = handler as (Any) -> Unit
        val list = handlers.getOrPut(eventType) { mutableListOf() }
        list.add(erased)
        return Subscription { list.remove(erased) }
    }

    public fun subscribeAll(handler: (Any) -> Unit): Subscription {
        wildcardHandlers.add(handler)
        return Subscription { wildcardHandlers.remove(handler) }
    }

    /** Publishes to handlers of the exact type, its supertypes, then wildcards. */
    public fun publish(event: Any) {
        var type: Class<*>? = event.javaClass
        while (type != null) {
            val list = handlers[type]
            if (list != null) {
                for (handler in list.toList()) handler(event)
            }
            type = type.superclass
        }
        for (handler in wildcardHandlers.toList()) handler(event)
    }

    public fun handlerCount(): Int = handlers.values.sumOf { it.size } + wildcardHandlers.size

    public fun clear() {
        handlers.clear()
        wildcardHandlers.clear()
    }
}

/** Deferred event queue: publish now, dispatch at a deterministic point. */
public class EventQueue(
    private val bus: EventBus,
) {
    private val queue: ArrayDeque<Any> = ArrayDeque()

    public val pendingCount: Int get() = queue.size

    public fun enqueue(event: Any) {
        queue.add(event)
    }

    /** Dispatches all queued events in FIFO order; returns how many ran. */
    public fun dispatchAll(): Int {
        var dispatched = 0
        while (queue.isNotEmpty()) {
            bus.publish(queue.removeFirst())
            dispatched++
        }
        return dispatched
    }

    public fun clear() {
        queue.clear()
    }
}

/** Finite state machine with entry/exit/update hooks and guarded transitions. */
public class StateMachine<S>(
    initialState: S,
) {
    public class StateDefinition<S> internal constructor(
        public val state: S,
        internal val onEnter: ((S?) -> Unit)?,
        internal val onExit: ((S) -> Unit)?,
        internal val onUpdate: ((Double) -> Unit)?,
    )

    private val definitions: MutableMap<S, StateDefinition<S>> = mutableMapOf()
    private val transitions: MutableMap<Pair<S, String>, Pair<S, (() -> Boolean)?>> = mutableMapOf()

    public var currentState: S = initialState
        private set
    public var previousState: S? = null
        private set
    public var timeInState: Double = 0.0
        private set
    public var transitionCount: Int = 0
        private set

    public fun defineState(
        state: S,
        onEnter: ((S?) -> Unit)? = null,
        onExit: ((S) -> Unit)? = null,
        onUpdate: ((Double) -> Unit)? = null,
    ): StateMachine<S> {
        definitions[state] = StateDefinition(state, onEnter, onExit, onUpdate)
        return this
    }

    public fun addTransition(
        from: S,
        event: String,
        to: S,
        guard: (() -> Boolean)? = null,
    ): StateMachine<S> {
        transitions[from to event] = to to guard
        return this
    }

    /** Fires an event; returns true when a transition happened. */
    public fun fire(event: String): Boolean {
        val (target, guard) = transitions[currentState to event] ?: return false
        if (guard != null && !guard()) return false
        transitionTo(target)
        return true
    }

    public fun transitionTo(target: S) {
        val from = currentState
        definitions[from]?.onExit?.invoke(target)
        previousState = from
        currentState = target
        timeInState = 0.0
        transitionCount++
        definitions[target]?.onEnter?.invoke(from)
    }

    public fun update(dt: Double) {
        timeInState += dt
        definitions[currentState]?.onUpdate?.invoke(dt)
    }

    public fun canFire(event: String): Boolean {
        val (_, guard) = transitions[currentState to event] ?: return false
        return guard?.invoke() ?: true
    }
}

public enum class BehaviorStatus { SUCCESS, FAILURE, RUNNING }

/** Behavior tree node; tick returns its status for this frame. */
public fun interface BehaviorNode {
    public fun tick(dt: Double): BehaviorStatus
}

public class BehaviorSequence(
    private val children: List<BehaviorNode>,
) : BehaviorNode {
    private var currentIndex: Int = 0

    override fun tick(dt: Double): BehaviorStatus {
        while (currentIndex < children.size) {
            when (children[currentIndex].tick(dt)) {
                BehaviorStatus.SUCCESS -> currentIndex++
                BehaviorStatus.FAILURE -> {
                    currentIndex = 0
                    return BehaviorStatus.FAILURE
                }
                BehaviorStatus.RUNNING -> return BehaviorStatus.RUNNING
            }
        }
        currentIndex = 0
        return BehaviorStatus.SUCCESS
    }

    public fun reset() {
        currentIndex = 0
    }
}

public class BehaviorSelector(
    private val children: List<BehaviorNode>,
) : BehaviorNode {
    private var currentIndex: Int = 0

    override fun tick(dt: Double): BehaviorStatus {
        while (currentIndex < children.size) {
            when (children[currentIndex].tick(dt)) {
                BehaviorStatus.FAILURE -> currentIndex++
                BehaviorStatus.SUCCESS -> {
                    currentIndex = 0
                    return BehaviorStatus.SUCCESS
                }
                BehaviorStatus.RUNNING -> return BehaviorStatus.RUNNING
            }
        }
        currentIndex = 0
        return BehaviorStatus.FAILURE
    }

    public fun reset() {
        currentIndex = 0
    }
}

public class BehaviorParallel(
    private val children: List<BehaviorNode>,
    private val successThreshold: Int = children.size,
) : BehaviorNode {
    override fun tick(dt: Double): BehaviorStatus {
        var successes = 0
        var failures = 0
        for (child in children) {
            when (child.tick(dt)) {
                BehaviorStatus.SUCCESS -> successes++
                BehaviorStatus.FAILURE -> failures++
                BehaviorStatus.RUNNING -> Unit
            }
        }
        return when {
            successes >= successThreshold -> BehaviorStatus.SUCCESS
            failures > children.size - successThreshold -> BehaviorStatus.FAILURE
            else -> BehaviorStatus.RUNNING
        }
    }
}

public class BehaviorInverter(
    private val child: BehaviorNode,
) : BehaviorNode {
    override fun tick(dt: Double): BehaviorStatus =
        when (child.tick(dt)) {
            BehaviorStatus.SUCCESS -> BehaviorStatus.FAILURE
            BehaviorStatus.FAILURE -> BehaviorStatus.SUCCESS
            BehaviorStatus.RUNNING -> BehaviorStatus.RUNNING
        }
}

public class BehaviorRepeat(
    private val child: BehaviorNode,
    private val times: Int,
) : BehaviorNode {
    private var completed: Int = 0

    init {
        require(times >= 1) { "times must be >= 1" }
    }

    override fun tick(dt: Double): BehaviorStatus {
        while (completed < times) {
            when (child.tick(dt)) {
                BehaviorStatus.RUNNING -> return BehaviorStatus.RUNNING
                BehaviorStatus.FAILURE -> {
                    completed = 0
                    return BehaviorStatus.FAILURE
                }
                BehaviorStatus.SUCCESS -> completed++
            }
        }
        completed = 0
        return BehaviorStatus.SUCCESS
    }
}

public class BehaviorCooldown(
    private val child: BehaviorNode,
    private val cooldownSeconds: Double,
) : BehaviorNode {
    private var remaining: Double = 0.0

    override fun tick(dt: Double): BehaviorStatus {
        if (remaining > 0.0) {
            remaining -= dt
            return BehaviorStatus.FAILURE
        }
        val result = child.tick(dt)
        if (result == BehaviorStatus.SUCCESS) {
            remaining = cooldownSeconds
        }
        return result
    }
}

public class BehaviorCondition(
    private val condition: () -> Boolean,
) : BehaviorNode {
    override fun tick(dt: Double): BehaviorStatus = if (condition()) BehaviorStatus.SUCCESS else BehaviorStatus.FAILURE
}

public class BehaviorAction(
    private val action: (Double) -> BehaviorStatus,
) : BehaviorNode {
    override fun tick(dt: Double): BehaviorStatus = action(dt)
}

public class BehaviorWait(
    private val durationSeconds: Double,
) : BehaviorNode {
    private var elapsed: Double = 0.0

    override fun tick(dt: Double): BehaviorStatus {
        elapsed += dt
        return if (elapsed >= durationSeconds) {
            elapsed = 0.0
            BehaviorStatus.SUCCESS
        } else {
            BehaviorStatus.RUNNING
        }
    }
}

/** Typed key-value blackboard shared by AI/gameplay systems. */
public class Blackboard {
    private val values: MutableMap<String, Any> = mutableMapOf()

    public fun set(
        key: String,
        value: Any,
    ) {
        values[key] = value
    }

    @Suppress("UNCHECKED_CAST")
    public fun <T> get(key: String): T? = values[key] as? T

    public fun <T> getOrDefault(
        key: String,
        default: T,
    ): T = get(key) ?: default

    public fun has(key: String): Boolean = key in values

    public fun remove(key: String): Boolean = values.remove(key) != null

    public fun keys(): List<String> = values.keys.sorted()

    public fun clear() {
        values.clear()
    }

    public val size: Int get() = values.size
}

/** Undo/redo command stack with bounded history and transaction grouping. */
public class CommandStack(
    public val maxHistory: Int = 100,
) {
    public interface Command {
        public val label: String

        public fun execute()

        public fun undo()
    }

    private class CompositeCommand(
        override val label: String,
        private val commands: List<Command>,
    ) : Command {
        override fun execute() {
            for (command in commands) command.execute()
        }

        override fun undo() {
            for (command in commands.asReversed()) command.undo()
        }
    }

    private val undoStack: ArrayDeque<Command> = ArrayDeque()
    private val redoStack: ArrayDeque<Command> = ArrayDeque()
    private var transaction: MutableList<Command>? = null
    private var transactionLabel: String = ""

    public val canUndo: Boolean get() = undoStack.isNotEmpty()
    public val canRedo: Boolean get() = redoStack.isNotEmpty()
    public val undoDepth: Int get() = undoStack.size
    public val redoDepth: Int get() = redoStack.size
    public val nextUndoLabel: String? get() = undoStack.lastOrNull()?.label
    public val nextRedoLabel: String? get() = redoStack.lastOrNull()?.label

    public fun execute(command: Command) {
        command.execute()
        val openTransaction = transaction
        if (openTransaction != null) {
            openTransaction.add(command)
        } else {
            pushUndo(command)
        }
        redoStack.clear()
    }

    public fun execute(
        label: String,
        action: () -> Unit,
        undoAction: () -> Unit,
    ) {
        execute(
            object : Command {
                override val label: String = label

                override fun execute() = action()

                override fun undo() = undoAction()
            },
        )
    }

    private fun pushUndo(command: Command) {
        undoStack.add(command)
        while (undoStack.size > maxHistory) {
            undoStack.removeFirst()
        }
    }

    public fun beginTransaction(label: String) {
        check(transaction == null) { "transaction already open" }
        transaction = mutableListOf()
        transactionLabel = label
    }

    public fun endTransaction() {
        val commands = transaction ?: error("no open transaction")
        transaction = null
        if (commands.isNotEmpty()) {
            pushUndo(CompositeCommand(transactionLabel, commands.toList()))
        }
    }

    public fun undo(): Boolean {
        val command = undoStack.removeLastOrNull() ?: return false
        command.undo()
        redoStack.add(command)
        return true
    }

    public fun redo(): Boolean {
        val command = redoStack.removeLastOrNull() ?: return false
        command.execute()
        undoStack.add(command)
        return true
    }

    public fun clear() {
        undoStack.clear()
        redoStack.clear()
        transaction = null
    }
}

/** Deterministic timer scheduler driven by explicit dt (no wall clock). */
public class TimerScheduler {
    private class Timer(
        val id: Long,
        var remaining: Double,
        val interval: Double?,
        val callback: () -> Unit,
        var cancelled: Boolean = false,
    )

    private val timers: MutableList<Timer> = mutableListOf()
    private var nextId: Long = 0L
    public var elapsedSeconds: Double = 0.0
        private set

    public val activeCount: Int get() = timers.count { !it.cancelled }

    public fun after(
        delaySeconds: Double,
        callback: () -> Unit,
    ): Long {
        require(delaySeconds >= 0.0) { "delay must be >= 0" }
        val id = ++nextId
        timers.add(Timer(id, delaySeconds, null, callback))
        return id
    }

    public fun every(
        intervalSeconds: Double,
        callback: () -> Unit,
    ): Long {
        require(intervalSeconds > 0.0) { "interval must be positive" }
        val id = ++nextId
        timers.add(Timer(id, intervalSeconds, intervalSeconds, callback))
        return id
    }

    public fun cancel(id: Long): Boolean {
        val timer = timers.firstOrNull { it.id == id } ?: return false
        timer.cancelled = true
        return true
    }

    /** Advances time; fires due timers in scheduling order. Returns fire count. */
    public fun update(dt: Double): Int {
        require(dt >= 0.0) { "dt must be >= 0" }
        elapsedSeconds += dt
        var fired = 0
        val snapshot = timers.toList()
        for (timer in snapshot) {
            if (timer.cancelled) continue
            timer.remaining -= dt
            while (timer.remaining <= 0.0 && !timer.cancelled) {
                timer.callback()
                fired++
                val interval = timer.interval
                if (interval == null) {
                    timer.cancelled = true
                    break
                }
                timer.remaining += interval
            }
        }
        timers.removeAll { it.cancelled }
        return fired
    }

    public fun clear() {
        timers.clear()
    }
}

/** Coroutine-free task scheduler: generators stepped once per update. */
public class TaskScheduler {
    public enum class TaskStatus { RUNNING, COMPLETED, FAILED, CANCELLED }

    public class Task internal constructor(
        public val name: String,
        private val steps: Iterator<Unit>,
    ) {
        public var status: TaskStatus = TaskStatus.RUNNING
            private set
        public var error: Throwable? = null
            private set
        public var stepCount: Int = 0
            private set

        internal fun step() {
            if (status != TaskStatus.RUNNING) return
            try {
                if (steps.hasNext()) {
                    steps.next()
                    stepCount++
                } else {
                    status = TaskStatus.COMPLETED
                }
            } catch (e: Throwable) {
                status = TaskStatus.FAILED
                error = e
            }
        }

        public fun cancel() {
            if (status == TaskStatus.RUNNING) status = TaskStatus.CANCELLED
        }
    }

    private val tasks: MutableList<Task> = mutableListOf()

    public val activeCount: Int get() = tasks.count { it.status == TaskStatus.RUNNING }

    /** Starts a task from a sequence builder; each yield is one frame step. */
    public fun start(
        name: String,
        body: suspend SequenceScope<Unit>.() -> Unit,
    ): Task {
        val iterator = sequence(body).iterator()
        val task = Task(name, iterator)
        tasks.add(task)
        return task
    }

    /** Steps every running task once, in start order. */
    public fun update() {
        for (task in tasks.toList()) task.step()
        tasks.removeAll { it.status != TaskStatus.RUNNING }
    }

    public fun cancelAll() {
        for (task in tasks) task.cancel()
        tasks.clear()
    }
}

/** Wait helpers expressed as sequence yields for [TaskScheduler]. */
public object TaskWaits {
    public suspend fun SequenceScope<Unit>.waitFrames(frames: Int) {
        repeat(frames) { yield(Unit) }
    }

    public suspend fun SequenceScope<Unit>.waitUntil(condition: () -> Boolean) {
        while (!condition()) yield(Unit)
    }
}
