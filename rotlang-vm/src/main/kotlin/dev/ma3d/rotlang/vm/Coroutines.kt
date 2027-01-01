package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues

/**
 * Native structured concurrency for Rotlang: `suspend fun`, suspend lambdas
 * and a deterministic, tick-driven scheduler.
 *
 * ```rot
 * suspend fun patrol(id: Int) {
 *     while (true) {
 *         moveTo(id, nextWaypoint(id))
 *         delayTicks(30)
 *     }
 * }
 *
 * fun onSpawn(id: Int) {
 *     launch { patrol(id) }
 * }
 * ```
 *
 * Semantics (one path, no extension system):
 * - A suspend function may only be called from a suspend context (another
 *   suspend function/lambda) or launched as a coroutine. The checker
 *   enforces this; there is no `runBlocking` escape hatch in scripts.
 * - `launch { }` starts a child coroutine and returns its task id (Int).
 *   `async { }` is the same, but its failure is delivered to `await`
 *   instead of cancelling the parent. `supervisorLaunch { }` failures
 *   never propagate to the parent.
 * - Structured: a coroutine does not complete until its children complete.
 *   A failing `launch` child cancels its siblings and fails the parent.
 *   Cancelling a parent cancels its children recursively.
 * - Suspension points: `delayTicks(n)`, `yieldNow()`, `await(id)`,
 *   `awaitResult(id)`, `joinAll(ids)`, `send(channel, value)`,
 *   `receive(channel)`, `coroutineScope { }` and `withTimeout(ticks) { }`.
 * - Determinism: single-threaded, the host advances time explicitly with
 *   [CoroutineScheduler.advance] (one call per game tick). Ready tasks run
 *   in (wake tick, launch order) sequence, so replays are exact. There is
 *   no wall clock anywhere in the scheduler.
 * - Errors are typed data: `await` rethrows the child's thrown value (or a
 *   `{kind, message, task}` map), `awaitResult` returns
 *   `{ok: true, value: ...}` / `{ok: false, error: {...}}` and never
 *   throws for task failure. Cancellation throws a `Cancelled` map that
 *   `try`/`catch` can observe.
 * - Each resume slice gets a fresh [VmLimits] instruction budget, so one
 *   coroutine cannot starve the tick with an infinite loop; it fails with
 *   the usual instruction-limit error instead.
 *
 * The intrinsic names below are contextual: if a script, host function or
 * builtin already provides the name, that definition wins and the intrinsic
 * is not available under it.
 */
public object SuspendIntrinsics {
    /** One intrinsic: script name, arity, whether it needs a suspend context. */
    public data class Intrinsic(
        public val name: String,
        public val minArgs: Int,
        public val maxArgs: Int,
        public val suspendOnly: Boolean,
        public val summary: String,
        public val signature: String,
        /** Declared parameter names; named arguments resolve against them. */
        public val parameterNames: List<String> = emptyList(),
    )

    public val ALL: List<Intrinsic> =
        listOf(
            Intrinsic(
                "launch",
                1,
                1,
                suspendOnly = false,
                "Starts a child coroutine; failure cancels siblings and fails the parent",
                "launch(block: suspend () -> Any) -> Int",
                parameterNames = listOf("block"),
            ),
            Intrinsic(
                "async",
                1,
                1,
                suspendOnly = false,
                "Starts a child coroutine whose result/failure is delivered by await",
                "async(block: suspend () -> Any) -> Int",
                parameterNames = listOf("block"),
            ),
            Intrinsic(
                "supervisorLaunch",
                1,
                1,
                suspendOnly = false,
                "Starts a child coroutine whose failure never propagates to the parent",
                "supervisorLaunch(block: suspend () -> Any) -> Int",
                parameterNames = listOf("block"),
            ),
            Intrinsic(
                "delayTicks",
                1,
                1,
                suspendOnly = true,
                "Suspends for the given number of scheduler ticks (0 yields)",
                "delayTicks(ticks: Int) -> Unit",
                parameterNames = listOf("ticks"),
            ),
            Intrinsic(
                "yieldNow",
                0,
                0,
                suspendOnly = true,
                "Suspends and re-queues behind other ready coroutines",
                "yieldNow() -> Unit",
                parameterNames = listOf(),
            ),
            Intrinsic(
                "await",
                1,
                1,
                suspendOnly = true,
                "Suspends until a task completes; returns its value or rethrows its failure",
                "await(task: Int) -> Any",
                parameterNames = listOf("task"),
            ),
            Intrinsic(
                "awaitResult",
                1,
                1,
                suspendOnly = true,
                "Like await but returns a typed result map and never throws for task failure",
                "awaitResult(task: Int) -> Map<String, Any>",
                parameterNames = listOf("task"),
            ),
            Intrinsic(
                "joinAll",
                1,
                1,
                suspendOnly = true,
                "Suspends until every listed task completes; returns their values in order",
                "joinAll(tasks: List<Int>) -> List<Any>",
                parameterNames = listOf("tasks"),
            ),
            Intrinsic(
                "coroutineScope",
                1,
                1,
                suspendOnly = true,
                "Runs a block as a structured child and suspends until it and its children finish",
                "coroutineScope(block: suspend () -> Any) -> Any",
                parameterNames = listOf("block"),
            ),
            Intrinsic(
                "withTimeout",
                2,
                2,
                suspendOnly = true,
                "Runs a block as a child; returns null (cancelling it) after the tick budget",
                "withTimeout(ticks: Int, block: suspend () -> Any) -> Any",
                parameterNames = listOf("ticks", "block"),
            ),
            Intrinsic(
                "cancelTask",
                1,
                1,
                suspendOnly = false,
                "Cancels a task and its children; true when it was still active",
                "cancelTask(task: Int) -> Bool",
                parameterNames = listOf("task"),
            ),
            Intrinsic(
                "currentTask",
                0,
                0,
                suspendOnly = false,
                "Id of the running coroutine, or 0 outside one",
                "currentTask() -> Int",
                parameterNames = listOf(),
            ),
            Intrinsic(
                "taskState",
                1,
                1,
                suspendOnly = false,
                "Lifecycle state name of a task (ready, waiting, completed, ...)",
                "taskState(task: Int) -> String",
                parameterNames = listOf("task"),
            ),
            Intrinsic(
                "channel",
                1,
                1,
                suspendOnly = false,
                "Creates a channel with the given buffer capacity (0 = rendezvous)",
                "channel(capacity: Int) -> Int",
                parameterNames = listOf("capacity"),
            ),
            Intrinsic(
                "send",
                2,
                2,
                suspendOnly = true,
                "Sends a value, suspending while the channel buffer is full",
                "send(channel: Int, value: Any) -> Unit",
                parameterNames = listOf("channel", "value"),
            ),
            Intrinsic(
                "receive",
                1,
                1,
                suspendOnly = true,
                "Receives a value, suspending while the channel is empty",
                "receive(channel: Int) -> Any",
                parameterNames = listOf("channel"),
            ),
            Intrinsic(
                "trySend",
                2,
                2,
                suspendOnly = false,
                "Sends without suspending; false when the buffer is full or closed",
                "trySend(channel: Int, value: Any) -> Bool",
                parameterNames = listOf("channel", "value"),
            ),
            Intrinsic(
                "tryReceive",
                1,
                1,
                suspendOnly = false,
                "Receives without suspending; {ok, value} typed result map",
                "tryReceive(channel: Int) -> Map<String, Any>",
                parameterNames = listOf("channel"),
            ),
            Intrinsic(
                "closeChannel",
                1,
                1,
                suspendOnly = false,
                "Closes a channel; buffered values remain receivable, then receive throws",
                "closeChannel(channel: Int) -> Bool",
                parameterNames = listOf("channel"),
            ),
        )

    private val byName: Map<String, Intrinsic> = ALL.associateBy { it.name }

    public fun named(name: String): Intrinsic? = byName[name]

    public fun isIntrinsic(name: String): Boolean = name in byName

    /** True when [name] starts a child coroutine from a lambda argument. */
    public fun isSpawner(name: String): Boolean = name == "launch" || name == "async" || name == "supervisorLaunch"

    /** True when [name] takes a suspend lambda as its last argument. */
    public fun takesSuspendLambda(name: String): Boolean = isSpawner(name) || name == "coroutineScope" || name == "withTimeout"
}

/** Lifecycle state of one coroutine task. */
public enum class CoroutineState {
    READY,
    RUNNING,
    WAITING,
    WAITING_CHILDREN,
    COMPLETED,
    FAILED,
    CANCELLED,
    ;

    public val isFinished: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED

    /** Lowercase script-facing name, as returned by `taskState`. */
    public val scriptName: String
        get() = name.lowercase()
}

/** How a task was started; decides failure propagation. */
public enum class CoroutineKind {
    /** Launched by the host (or the module initializer): failure is stored. */
    ROOT,

    /** `launch`: failure cancels siblings and fails the parent. */
    LAUNCH,

    /** `async`: failure is delivered to `await` only. */
    ASYNC,

    /** `supervisorLaunch`: failure never propagates to the parent. */
    SUPERVISOR,
}

/** Immutable view of one task for hosts, tooling and tests. */
public data class CoroutineInfo(
    public val id: Long,
    public val parentId: Long,
    public val kind: CoroutineKind,
    public val name: String,
    public val state: CoroutineState,
    public val launchedTick: Long,
    public val wakeTick: Long,
    public val childCount: Int,
)

/** Scheduler events, delivered in exact execution order (replay/debug). */
public sealed interface CoroutineEvent {
    public val tick: Long
    public val taskId: Long

    public data class Launched(
        override val tick: Long,
        override val taskId: Long,
        public val parentId: Long,
        public val kind: CoroutineKind,
        public val name: String,
    ) : CoroutineEvent

    public data class Suspended(
        override val tick: Long,
        override val taskId: Long,
        public val reason: String,
    ) : CoroutineEvent

    public data class Resumed(
        override val tick: Long,
        override val taskId: Long,
    ) : CoroutineEvent

    public data class Completed(
        override val tick: Long,
        override val taskId: Long,
        public val value: RotValue,
    ) : CoroutineEvent

    public data class Failed(
        override val tick: Long,
        override val taskId: Long,
        public val error: VmError,
    ) : CoroutineEvent

    public data class Cancelled(
        override val tick: Long,
        override val taskId: Long,
        public val reason: String,
    ) : CoroutineEvent
}

/** Outcome of one [CoroutineScheduler.advance] / run call. */
public data class SchedulerReport(
    public val tick: Long,
    public val stepsRun: Int,
    public val activeTasks: Int,
    public val completedTasks: Int,
    public val failedTasks: Int,
    public val cancelledTasks: Int,
    public val budgetExceeded: Boolean,
)

/** What a running coroutine asked the scheduler for when it suspended. */
internal sealed interface SuspensionRequest {
    data class Delay(
        val ticks: Long,
    ) : SuspensionRequest

    data object Yield : SuspensionRequest

    data class Await(
        val taskId: Long,
        val asResult: Boolean,
        val deadlineTicks: Long? = null,
    ) : SuspensionRequest

    data class JoinAll(
        val taskIds: List<Long>,
    ) : SuspensionRequest

    data class Send(
        val channelId: Long,
        val value: RotValue,
    ) : SuspensionRequest

    data class Receive(
        val channelId: Long,
    ) : SuspensionRequest
}

/** Reply for non-suspending scheduler operations invoked from bytecode. */
internal sealed interface SchedulerReply {
    data class Value(
        val value: RotValue,
    ) : SchedulerReply

    data class Error(
        val message: String,
    ) : SchedulerReply
}

/**
 * The deterministic coroutine scheduler bound to one loaded module instance.
 *
 * The host owns time: call [advance] once per game tick (or
 * [runUntilIdle] in tests/tools). Tasks launched from scripts (`launch`)
 * and from the host ([launchFunction]) share the same structured tree,
 * globals and output sink. Hot reload discards the scheduler: every task
 * is cancelled and a fresh scheduler is bound to the new module.
 */
public class CoroutineScheduler internal constructor(
    private val vm: RotVm,
    private val module: CompiledModule,
    private val globals: ScriptGlobals,
    private val output: MutableList<String>,
    private val onEvent: ((CoroutineEvent) -> Unit)? = null,
) {
    private sealed interface Wait {
        data class UntilTick(
            val wakeTick: Long,
        ) : Wait

        data class AwaitTask(
            val taskId: Long,
            val asResult: Boolean,
            val deadlineTick: Long?,
        ) : Wait

        data class JoinAll(
            val taskIds: List<Long>,
        ) : Wait

        data class ChannelSend(
            val channelId: Long,
            val value: RotValue,
        ) : Wait

        data class ChannelReceive(
            val channelId: Long,
        ) : Wait

        data object Children : Wait
    }

    private sealed interface Entry {
        data class Function(
            val name: String,
            val arguments: List<RotValue>,
        ) : Entry

        data class Closure(
            val value: RotValue,
        ) : Entry
    }

    private class Task(
        val id: Long,
        val parentId: Long,
        val kind: CoroutineKind,
        val name: String,
        val launchedTick: Long,
        val entry: Entry,
        val execution: RotVm.Execution,
    ) {
        var state: CoroutineState = CoroutineState.READY
        var wait: Wait? = null
        var wakeTick: Long = launchedTick
        var sequence: Long = id
        var started: Boolean = false
        var result: VmResult? = null
        var pendingResult: VmResult? = null
        var cancelRequested: Boolean = false
        var cancelReason: String = "cancelled"
        val children: MutableSet<Long> = mutableSetOf()
        var resumeValue: RotValue = RotValue.UnitValue
        var resumeThrow: RotValue? = null
        var resumeSpan: SourceSpan? = null
    }

    private class Channel(
        val capacity: Int,
    ) {
        val buffer: ArrayDeque<RotValue> = ArrayDeque()
        val sendWaiters: ArrayDeque<Long> = ArrayDeque()
        val receiveWaiters: ArrayDeque<Long> = ArrayDeque()
        var closed: Boolean = false
    }

    private val tasks: LinkedHashMap<Long, Task> = LinkedHashMap()
    private val channels: LinkedHashMap<Long, Channel> = LinkedHashMap()
    private var nextTaskId: Long = 1
    private var nextChannelId: Long = 1
    private var nextSequence: Long = 1
    private var runningTaskId: Long = 0
    private var stepsThisRun: Int = 0
    private var budgetExceeded: Boolean = false

    /** Current scheduler tick. Time only moves through [advance]. */
    public var tick: Long = 0
        private set

    /**
     * Maximum task slices one [advance]/[runReady] call may run before
     * deferring the rest, so a yield-loop cannot hang the host tick.
     */
    public var maxStepsPerAdvance: Int = 100_000

    public fun activeCount(): Int = tasks.values.count { !it.state.isFinished }

    public fun task(id: Long): CoroutineInfo? = tasks[id]?.let { infoOf(it) }

    public fun tasks(): List<CoroutineInfo> = tasks.values.map { infoOf(it) }

    public fun childrenOf(parentId: Long): List<CoroutineInfo> = tasks.values.filter { it.parentId == parentId }.map { infoOf(it) }

    /** Final result of a finished task, or null while it is still active. */
    public fun result(id: Long): VmResult? = tasks[id]?.result

    private fun infoOf(task: Task): CoroutineInfo =
        CoroutineInfo(
            id = task.id,
            parentId = task.parentId,
            kind = task.kind,
            name = task.name,
            state = task.state,
            launchedTick = task.launchedTick,
            wakeTick = task.wakeTick,
            childCount = task.children.count { tasks[it]?.state?.isFinished == false },
        )

    /**
     * Launches a script function as a root coroutine. Works for suspend
     * and plain functions (a plain one simply completes on its first
     * slice). Returns the task id, or a structured error when the function
     * does not exist or the arity is wrong.
     */
    public fun launchFunction(
        name: String,
        arguments: List<RotValue> = emptyList(),
    ): VmResult {
        val function =
            module.function(name)
                ?: return VmResult.Err(VmError.UnknownFunction(name), null, 0)
        if (arguments.size != function.parameterTypes.size) {
            return VmResult.Err(
                VmError.ArityMismatch(name, function.parameterTypes.size, arguments.size),
                null,
                0,
            )
        }
        val id = spawn(Entry.Function(name, arguments), parentId = 0, CoroutineKind.ROOT, name)
        return VmResult.Ok(RotValue.IntValue(id), 0)
    }

    /** Cancels a task and, recursively, its unfinished children. */
    public fun cancel(
        id: Long,
        reason: String = "cancelled",
    ): Boolean {
        val task = tasks[id] ?: return false
        if (task.state.isFinished) return false
        cancelTask(task, reason)
        return true
    }

    /** Cancels every active task (scene exit, hot reload, shutdown). */
    public fun cancelAll(reason: String = "cancelled"): Int {
        fun countActive(task: Task): Int =
            (if (task.state.isFinished) 0 else 1) +
                task.children.sumOf { childId -> tasks[childId]?.let { countActive(it) } ?: 0 }
        val active = tasks.values.filter { !it.state.isFinished && it.parentId == 0L }
        var count = 0
        for (task in active) {
            if (!task.state.isFinished) {
                count += countActive(task)
                cancelTask(task, reason)
            }
        }
        // Orphans whose parent already finished but which are still active
        // cannot exist under structured concurrency; sweep defensively.
        for (task in tasks.values.filter { !it.state.isFinished }) {
            count++
            cancelTask(task, reason)
        }
        return count
    }

    /**
     * Runs every task that is ready at the current tick, in deterministic
     * order, until none are ready or the step budget is spent.
     */
    public fun runReady(): SchedulerReport {
        stepsThisRun = 0
        budgetExceeded = false
        promoteDue()
        runLoop()
        return report()
    }

    /**
     * Advances time by [ticks] ticks (one per game frame). Ready tasks run
     * first at the current tick; each tick then wakes due delays and
     * expires timeouts before running what became ready.
     */
    public fun advance(ticks: Long = 1): SchedulerReport {
        require(ticks >= 0) { "ticks must not be negative" }
        stepsThisRun = 0
        budgetExceeded = false
        promoteDue()
        runLoop()
        repeat(ticks.toInt()) {
            if (budgetExceeded) return@repeat
            tick++
            expireTimeouts()
            promoteDue()
            runLoop()
        }
        return report()
    }

    /**
     * Advances until no task is active, [maxTicks] elapse, or only tasks
     * blocked on channels/awaits that can never wake remain.
     */
    public fun runUntilIdle(maxTicks: Long = 100_000): SchedulerReport {
        var elapsed = 0L
        var last = advance(0)
        while (activeCount() > 0 && elapsed < maxTicks && !last.budgetExceeded) {
            val nextWake =
                tasks.values
                    .filter { it.state == CoroutineState.WAITING }
                    .mapNotNull { task ->
                        when (val wait = task.wait) {
                            is Wait.UntilTick -> wait.wakeTick
                            is Wait.AwaitTask -> wait.deadlineTick
                            else -> null
                        }
                    }.minOrNull()
            if (nextWake == null) {
                // Blocked forever on a channel/await: report, do not spin.
                if (tasks.values.none { it.state == CoroutineState.READY }) break
                last = advance(0)
                continue
            }
            val jump = minOf(maxOf(1L, nextWake - tick), maxTicks - elapsed)
            last = advance(jump)
            elapsed += jump
        }
        return report()
    }

    private fun report(): SchedulerReport =
        SchedulerReport(
            tick = tick,
            stepsRun = stepsThisRun,
            activeTasks = activeCount(),
            completedTasks = tasks.values.count { it.state == CoroutineState.COMPLETED },
            failedTasks = tasks.values.count { it.state == CoroutineState.FAILED },
            cancelledTasks = tasks.values.count { it.state == CoroutineState.CANCELLED },
            budgetExceeded = budgetExceeded,
        )

    // -- spawning -------------------------------------------------------------

    private fun spawn(
        entry: Entry,
        parentId: Long,
        kind: CoroutineKind,
        name: String,
    ): Long {
        val id = nextTaskId++
        val execution = vm.newExecution(module, globals, output, this, id)
        val task = Task(id, parentId, kind, name, tick, entry, execution)
        task.sequence = nextSequence++
        tasks[id] = task
        tasks[parentId]?.children?.add(id)
        onEvent?.invoke(CoroutineEvent.Launched(tick, id, parentId, kind, name))
        return id
    }

    internal fun spawnClosure(
        closure: RotValue,
        parentId: Long,
        kind: CoroutineKind,
    ): Long {
        val name = (closure as? RotValue.FunctionValue)?.functionName ?: "<closure>"
        return spawn(Entry.Closure(closure), parentId, kind, name)
    }

    // -- bytecode-facing operations -------------------------------------------

    internal fun cancelFromScript(id: Long): Boolean = cancel(id)

    internal fun stateName(id: Long): String {
        val task = tasks[id] ?: return "unknown"
        // Cancellation is delivered at the next suspension point so
        // cleanup can run; until then the task is cancelling, not yet
        // cancelled.
        return if (task.cancelRequested && !task.state.isFinished) {
            "cancelling"
        } else {
            task.state.scriptName
        }
    }

    internal fun newChannel(capacity: Long): SchedulerReply {
        if (capacity < 0 || capacity > 1_000_000) {
            return SchedulerReply.Error("channel capacity must be in 0..1000000, got $capacity")
        }
        val id = nextChannelId++
        channels[id] = Channel(capacity.toInt())
        return SchedulerReply.Value(RotValue.IntValue(id))
    }

    internal fun closeChannel(id: Long): SchedulerReply {
        val channel =
            channels[id]
                ?: return SchedulerReply.Error("unknown channel $id")
        if (channel.closed) return SchedulerReply.Value(RotValue.BoolValue(false))
        channel.closed = true
        // Senders can never deliver now; receivers drain the buffer first
        // and only observe the close once it is empty.
        val senders = channel.sendWaiters.toList()
        channel.sendWaiters.clear()
        for (senderId in senders) {
            tasks[senderId]?.let { wake(it, channelClosedMap(id), throwing = true) }
        }
        if (channel.buffer.isEmpty()) {
            val receivers = channel.receiveWaiters.toList()
            channel.receiveWaiters.clear()
            for (receiverId in receivers) {
                tasks[receiverId]?.let { wake(it, channelClosedMap(id), throwing = true) }
            }
        }
        return SchedulerReply.Value(RotValue.BoolValue(true))
    }

    internal fun trySend(
        id: Long,
        value: RotValue,
    ): SchedulerReply {
        val channel =
            channels[id]
                ?: return SchedulerReply.Error("unknown channel $id")
        if (channel.closed) return SchedulerReply.Value(RotValue.BoolValue(false))
        val receiverId = channel.receiveWaiters.firstOrNull()
        if (receiverId != null) {
            channel.receiveWaiters.removeFirst()
            tasks[receiverId]?.let { wake(it, value) }
            return SchedulerReply.Value(RotValue.BoolValue(true))
        }
        if (channel.buffer.size < channel.capacity) {
            channel.buffer.addLast(value)
            return SchedulerReply.Value(RotValue.BoolValue(true))
        }
        return SchedulerReply.Value(RotValue.BoolValue(false))
    }

    internal fun tryReceive(id: Long): SchedulerReply {
        val channel =
            channels[id]
                ?: return SchedulerReply.Error("unknown channel $id")
        val value = pollChannel(channel)
        return SchedulerReply.Value(
            if (value != null) {
                resultMap(true, value, null)
            } else {
                resultMap(false, null, errorMap("ChannelEmpty", "channel $id has no value ready", 0))
            },
        )
    }

    /** Takes one value from a channel, waking a blocked sender; null if empty. */
    private fun pollChannel(channel: Channel): RotValue? {
        if (channel.buffer.isNotEmpty()) {
            val value = channel.buffer.removeFirst()
            val senderId = channel.sendWaiters.firstOrNull()
            if (senderId != null) {
                channel.sendWaiters.removeFirst()
                val sender = tasks[senderId]
                val wait = sender?.wait as? Wait.ChannelSend
                if (sender != null && wait != null) {
                    channel.buffer.addLast(wait.value)
                    wake(sender, RotValue.UnitValue)
                }
            }
            if (channel.closed && channel.buffer.isEmpty()) {
                val receivers = channel.receiveWaiters.toList()
                channel.receiveWaiters.clear()
                for (receiverId in receivers) {
                    tasks[receiverId]?.let {
                        wake(it, channelClosedMap(channels.entries.firstOrNull { e -> e.value === channel }?.key ?: 0), throwing = true)
                    }
                }
            }
            return value
        }
        val senderId = channel.sendWaiters.firstOrNull() ?: return null
        channel.sendWaiters.removeFirst()
        val sender = tasks[senderId] ?: return null
        val wait = sender.wait as? Wait.ChannelSend ?: return null
        wake(sender, RotValue.UnitValue)
        return wait.value
    }

    // -- execution loop --------------------------------------------------------

    private fun promoteDue() {
        for (task in tasks.values) {
            val wait = task.wait as? Wait.UntilTick ?: continue
            if (task.state == CoroutineState.WAITING && wait.wakeTick <= tick) {
                task.wait = null
                task.state = CoroutineState.READY
                task.resumeValue = RotValue.UnitValue
                task.resumeThrow = null
            }
        }
    }

    private fun expireTimeouts() {
        val expired =
            tasks.values.filter { task ->
                val wait = task.wait as? Wait.AwaitTask
                task.state == CoroutineState.WAITING &&
                    wait?.deadlineTick != null &&
                    wait.deadlineTick <= tick
            }
        for (task in expired) {
            val wait = task.wait as Wait.AwaitTask
            cancel(wait.taskId, "timeout")
            wake(task, RotValue.NullValue)
        }
    }

    private fun runLoop() {
        while (true) {
            val next =
                tasks.values
                    .filter { it.state == CoroutineState.READY }
                    .minWithOrNull(compareBy<Task>({ it.wakeTick }, { it.sequence }))
                    ?: return
            if (stepsThisRun >= maxStepsPerAdvance) {
                budgetExceeded = true
                return
            }
            step(next)
            promoteDue()
        }
    }

    private fun step(task: Task) {
        stepsThisRun++
        task.state = CoroutineState.RUNNING
        runningTaskId = task.id
        val outcome =
            try {
                when {
                    !task.started -> {
                        task.started = true
                        when (val entry = task.entry) {
                            is Entry.Function ->
                                task.execution.startFunction(entry.name, entry.arguments)
                            is Entry.Closure -> task.execution.startClosure(entry.value)
                        }
                    }
                    task.resumeThrow != null -> {
                        val thrown = task.resumeThrow!!
                        val span = task.resumeSpan
                        task.resumeThrow = null
                        task.resumeSpan = null
                        onEvent?.invoke(CoroutineEvent.Resumed(tick, task.id))
                        task.execution.resumeThrowing(thrown, span)
                    }
                    else -> {
                        val value = task.resumeValue
                        task.resumeValue = RotValue.UnitValue
                        onEvent?.invoke(CoroutineEvent.Resumed(tick, task.id))
                        task.execution.resume(value)
                    }
                }
            } finally {
                runningTaskId = 0
            }
        when (outcome) {
            is RotVm.ExecutionOutcome.Completed -> finishFromRun(task, outcome.result)
            is RotVm.ExecutionOutcome.Suspended -> {
                if (task.cancelRequested) {
                    task.cancelRequested = false
                    task.state = CoroutineState.READY
                    task.resumeThrow = cancelledMap(task.id, task.cancelReason)
                    task.sequence = nextSequence++
                } else {
                    suspendTask(task, outcome.request, outcome.span)
                }
            }
        }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod") // exhaustive suspension-request dispatch
    private fun suspendTask(
        task: Task,
        request: SuspensionRequest,
        span: SourceSpan?,
    ) {
        task.resumeSpan = span
        when (request) {
            is SuspensionRequest.Delay -> {
                val wake = tick + maxOf(0L, request.ticks)
                task.wait = Wait.UntilTick(wake)
                task.wakeTick = wake
                task.state = CoroutineState.WAITING
                task.sequence = nextSequence++
                onEvent?.invoke(CoroutineEvent.Suspended(tick, task.id, "delayTicks(${request.ticks})"))
            }
            SuspensionRequest.Yield -> {
                task.wait = Wait.UntilTick(tick)
                task.wakeTick = tick
                task.state = CoroutineState.WAITING
                task.sequence = nextSequence++
                onEvent?.invoke(CoroutineEvent.Suspended(tick, task.id, "yieldNow"))
            }
            is SuspensionRequest.Await -> {
                val target = tasks[request.taskId]
                when {
                    target == null -> {
                        task.state = CoroutineState.READY
                        task.resumeThrow =
                            errorMap("UnknownTask", "await of unknown task ${request.taskId}", request.taskId)
                        task.sequence = nextSequence++
                    }
                    target.state.isFinished ->
                        deliverAwait(task, target, request.asResult)
                    request.taskId == task.id -> {
                        task.state = CoroutineState.READY
                        task.resumeThrow =
                            errorMap("SelfAwait", "a coroutine cannot await itself", task.id)
                        task.sequence = nextSequence++
                    }
                    else -> {
                        task.wait =
                            Wait.AwaitTask(
                                request.taskId,
                                request.asResult,
                                request.deadlineTicks?.let { tick + maxOf(0L, it) },
                            )
                        task.state = CoroutineState.WAITING
                        onEvent?.invoke(CoroutineEvent.Suspended(tick, task.id, "await(${request.taskId})"))
                    }
                }
            }
            is SuspensionRequest.JoinAll -> {
                val unknown = request.taskIds.firstOrNull { it !in tasks }
                when {
                    unknown != null -> {
                        task.state = CoroutineState.READY
                        task.resumeThrow =
                            errorMap("UnknownTask", "joinAll of unknown task $unknown", unknown)
                        task.sequence = nextSequence++
                    }
                    request.taskIds.all { tasks[it]?.state?.isFinished == true } ->
                        deliverJoinAll(task, request.taskIds)
                    else -> {
                        task.wait = Wait.JoinAll(request.taskIds)
                        task.state = CoroutineState.WAITING
                        onEvent?.invoke(CoroutineEvent.Suspended(tick, task.id, "joinAll"))
                    }
                }
            }
            is SuspensionRequest.Send -> {
                val channel = channels[request.channelId]
                when {
                    channel == null -> {
                        task.state = CoroutineState.READY
                        task.resumeThrow =
                            errorMap("UnknownChannel", "send on unknown channel ${request.channelId}", 0)
                        task.sequence = nextSequence++
                    }
                    channel.closed -> {
                        task.state = CoroutineState.READY
                        task.resumeThrow = channelClosedMap(request.channelId)
                        task.sequence = nextSequence++
                    }
                    channel.receiveWaiters.isNotEmpty() -> {
                        val receiverId = channel.receiveWaiters.removeFirst()
                        tasks[receiverId]?.let { wake(it, request.value) }
                        task.state = CoroutineState.READY
                        task.resumeValue = RotValue.UnitValue
                        task.sequence = nextSequence++
                    }
                    channel.buffer.size < channel.capacity -> {
                        channel.buffer.addLast(request.value)
                        task.state = CoroutineState.READY
                        task.resumeValue = RotValue.UnitValue
                        task.sequence = nextSequence++
                    }
                    else -> {
                        task.wait = Wait.ChannelSend(request.channelId, request.value)
                        task.state = CoroutineState.WAITING
                        channel.sendWaiters.addLast(task.id)
                        onEvent?.invoke(
                            CoroutineEvent.Suspended(
                                tick,
                                task.id,
                                "send(channel ${request.channelId})",
                            ),
                        )
                    }
                }
            }
            is SuspensionRequest.Receive -> {
                val channel = channels[request.channelId]
                when {
                    channel == null -> {
                        task.state = CoroutineState.READY
                        task.resumeThrow =
                            errorMap(
                                "UnknownChannel",
                                "receive on unknown channel ${request.channelId}",
                                0,
                            )
                        task.sequence = nextSequence++
                    }
                    else -> {
                        val value = pollChannel(channel)
                        when {
                            value != null -> {
                                task.state = CoroutineState.READY
                                task.resumeValue = value
                                task.sequence = nextSequence++
                            }
                            channel.closed -> {
                                task.state = CoroutineState.READY
                                task.resumeThrow = channelClosedMap(request.channelId)
                                task.sequence = nextSequence++
                            }
                            else -> {
                                task.wait = Wait.ChannelReceive(request.channelId)
                                task.state = CoroutineState.WAITING
                                channel.receiveWaiters.addLast(task.id)
                                onEvent?.invoke(
                                    CoroutineEvent.Suspended(
                                        tick,
                                        task.id,
                                        "receive(channel ${request.channelId})",
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // -- completion, failure propagation, cancellation -------------------------

    private fun finishFromRun(
        task: Task,
        result: VmResult,
    ) {
        // Cancellation delivered at a suspension point and rethrown (or
        // swallowed) ends the task CANCELLED, not FAILED/COMPLETED.
        val rethrewCancellation =
            result is VmResult.Err &&
                (result.error as? VmError.Thrown)?.let { thrown ->
                    (
                        (thrown.value as? RotValue.MapValue)
                            ?.entries
                            ?.get("kind") as? RotValue.StringValue
                    )?.value == "Cancelled"
                } == true
        if (task.cancelRequested && (result is VmResult.Ok || rethrewCancellation)) {
            task.cancelRequested = false
            finishTask(task, null, cancelled = true)
            return
        }
        task.cancelRequested = false
        finishTask(task, result, cancelled = false)
    }

    private fun finishTask(
        task: Task,
        result: VmResult?,
        cancelled: Boolean,
    ) {
        if (task.state.isFinished) return
        val activeChildren =
            task.children.mapNotNull { tasks[it] }.filter { !it.state.isFinished }
        if (activeChildren.isNotEmpty()) {
            // Structured concurrency: the parent finishes only after its
            // children. Failure/cancellation cancels them first.
            task.pendingResult = result
            if (cancelled) task.cancelRequested = true
            task.state = CoroutineState.WAITING_CHILDREN
            task.wait = Wait.Children
            if (cancelled || result is VmResult.Err) {
                for (child in activeChildren) {
                    cancelTask(child, if (cancelled) task.cancelReason else "parent failed")
                }
            }
            if (task.children.all { tasks[it]?.state?.isFinished != false }) {
                finalizeTask(task, task.pendingResult, cancelled)
            }
            return
        }
        finalizeTask(task, result, cancelled)
    }

    private fun finalizeTask(
        task: Task,
        result: VmResult?,
        cancelled: Boolean,
    ) {
        if (task.state.isFinished) return
        task.wait = null
        task.pendingResult = null
        when {
            cancelled -> {
                task.state = CoroutineState.CANCELLED
                task.result =
                    VmResult.Err(
                        VmError.Thrown(cancelledMap(task.id, task.cancelReason)),
                        null,
                        0,
                    )
                onEvent?.invoke(CoroutineEvent.Cancelled(tick, task.id, task.cancelReason))
            }
            result is VmResult.Ok -> {
                task.state = CoroutineState.COMPLETED
                task.result = result
                onEvent?.invoke(CoroutineEvent.Completed(tick, task.id, result.value))
            }
            else -> {
                val error =
                    (result as? VmResult.Err) ?: VmResult.Err(
                        VmError.TypeError("coroutine finished without a result"),
                        null,
                        0,
                    )
                task.state = CoroutineState.FAILED
                task.result = error
                onEvent?.invoke(CoroutineEvent.Failed(tick, task.id, error.error))
            }
        }
        notifyWaiters(task)
        notifyParent(task)
    }

    private fun notifyWaiters(finished: Task) {
        for (task in tasks.values) {
            if (task.state != CoroutineState.WAITING) continue
            when (val wait = task.wait) {
                is Wait.AwaitTask ->
                    if (wait.taskId == finished.id) deliverAwait(task, finished, wait.asResult)
                is Wait.JoinAll ->
                    if (finished.id in wait.taskIds &&
                        wait.taskIds.all { tasks[it]?.state?.isFinished == true }
                    ) {
                        deliverJoinAll(task, wait.taskIds)
                    }
                else -> Unit
            }
        }
    }

    private fun notifyParent(finished: Task) {
        val parent = tasks[finished.parentId] ?: return
        if (parent.state.isFinished) return
        val childFailed = finished.state == CoroutineState.FAILED
        if (childFailed && finished.kind == CoroutineKind.LAUNCH) {
            // Structured failure: siblings are cancelled and the parent
            // fails with the child's error, wherever it is suspended.
            val siblings =
                parent.children
                    .mapNotNull { tasks[it] }
                    .filter { it.id != finished.id && !it.state.isFinished }
            for (sibling in siblings) cancelTask(sibling, "sibling failed")
            if (parent.state == CoroutineState.WAITING_CHILDREN) {
                parent.pendingResult = finished.result
                if (parent.children.all { tasks[it]?.state?.isFinished != false }) {
                    finalizeTask(parent, parent.pendingResult, cancelled = false)
                }
            } else if (parent.id != runningTaskId) {
                removeFromChannelWaiters(parent)
                parent.wait = null
                finishTask(parent, finished.result, cancelled = false)
            } else {
                parent.pendingResult = finished.result
                parent.cancelRequested = false
            }
            return
        }
        if (parent.state == CoroutineState.WAITING_CHILDREN &&
            parent.children.all { tasks[it]?.state?.isFinished != false }
        ) {
            val wasCancelled = parent.cancelRequested
            parent.cancelRequested = false
            finalizeTask(parent, parent.pendingResult, cancelled = wasCancelled)
        }
    }

    private fun cancelTask(
        task: Task,
        reason: String,
    ) {
        if (task.state.isFinished) return
        task.cancelReason = reason
        if (task.id == runningTaskId) {
            // Cooperative self-cancellation: delivered at the next
            // suspension point (or as a cancelled finish).
            task.cancelRequested = true
            return
        }
        val children =
            task.children.mapNotNull { tasks[it] }.filter { !it.state.isFinished }
        for (child in children) cancelTask(child, reason)
        removeFromChannelWaiters(task)
        task.wait = null
        when {
            !task.started ->
                // Never ran: no cleanup to deliver cancellation to.
                finalizeTask(task, null, cancelled = true)
            task.state == CoroutineState.WAITING_CHILDREN -> {
                task.cancelRequested = true
            }
            else -> {
                // Deliver cancellation at the suspension point so
                // try/catch cleanup runs; finishFromRun then ends the
                // task CANCELLED even if the catch swallows it, and the
                // next suspension point rethrows instead of waiting.
                task.state = CoroutineState.READY
                task.wakeTick = tick
                task.resumeThrow = cancelledMap(task.id, reason)
                task.cancelRequested = true
                task.sequence = nextSequence++
            }
        }
    }

    private fun removeFromChannelWaiters(task: Task) {
        when (val wait = task.wait) {
            is Wait.ChannelSend -> channels[wait.channelId]?.sendWaiters?.remove(task.id)
            is Wait.ChannelReceive -> channels[wait.channelId]?.receiveWaiters?.remove(task.id)
            else -> Unit
        }
    }

    // -- wakeups and result maps ------------------------------------------------

    private fun wake(
        task: Task,
        value: RotValue,
        throwing: Boolean = false,
    ) {
        if (task.state.isFinished) return
        task.wait = null
        task.state = CoroutineState.READY
        task.wakeTick = tick
        if (throwing) {
            task.resumeThrow = value
        } else {
            task.resumeValue = value
            task.resumeThrow = null
        }
        task.sequence = nextSequence++
    }

    private fun deliverAwait(
        waiter: Task,
        finished: Task,
        asResult: Boolean,
    ) {
        if (asResult) {
            wake(waiter, awaitResultMap(finished))
            return
        }
        when (finished.state) {
            CoroutineState.COMPLETED ->
                wake(waiter, (finished.result as VmResult.Ok).value)
            CoroutineState.CANCELLED ->
                wake(waiter, cancelledMap(finished.id, finished.cancelReason), throwing = true)
            else -> {
                val error = (finished.result as? VmResult.Err)?.error
                val thrown =
                    (error as? VmError.Thrown)?.value
                        ?: errorMap(
                            error?.let { it::class.simpleName } ?: "TaskFailed",
                            error?.message ?: "task ${finished.id} failed",
                            finished.id,
                        )
                wake(waiter, thrown, throwing = true)
            }
        }
    }

    private fun deliverJoinAll(
        waiter: Task,
        taskIds: List<Long>,
    ) {
        val failed =
            taskIds
                .mapNotNull { tasks[it] }
                .firstOrNull { it.state == CoroutineState.FAILED }
        val cancelled =
            taskIds
                .mapNotNull { tasks[it] }
                .firstOrNull { it.state == CoroutineState.CANCELLED }
        when {
            failed != null -> deliverAwait(waiter, failed, asResult = false)
            cancelled != null -> deliverAwait(waiter, cancelled, asResult = false)
            else ->
                wake(
                    waiter,
                    RotValue.ListValue(
                        taskIds.map { (tasks[it]?.result as VmResult.Ok).value },
                    ),
                )
        }
    }

    private fun awaitResultMap(finished: Task): RotValue =
        when (finished.state) {
            CoroutineState.COMPLETED ->
                resultMap(true, (finished.result as VmResult.Ok).value, null)
            CoroutineState.CANCELLED ->
                resultMap(
                    false,
                    null,
                    errorMap("Cancelled", "task ${finished.id} cancelled", finished.id),
                )
            else -> {
                val error = (finished.result as? VmResult.Err)?.error
                resultMap(
                    false,
                    null,
                    errorMap(
                        error?.let { it::class.simpleName } ?: "TaskFailed",
                        error?.message ?: "task ${finished.id} failed",
                        finished.id,
                    ),
                )
            }
        }

    /** Human-readable task tree for debugging and replay reports. */
    public fun describe(): String {
        val builder = StringBuilder()
        builder
            .append("scheduler tick=")
            .append(tick)
            .append(" active=")
            .append(activeCount())
            .append('\n')
        for (task in tasks.values) {
            builder
                .append("  #")
                .append(task.id)
                .append(" parent=")
                .append(task.parentId)
                .append(' ')
                .append(task.kind.name.lowercase())
                .append(' ')
                .append(task.name)
                .append(' ')
                .append(task.state.scriptName)
            val wait = task.wait
            if (wait != null) builder.append(" wait=").append(wait)
            val result = task.result
            if (result is VmResult.Ok) {
                builder.append(" value=").append(RotValues.render(result.value))
            }
            if (result is VmResult.Err) {
                builder.append(" error=").append(result.error.message)
            }
            builder.append('\n')
        }
        return builder.toString()
    }
}
