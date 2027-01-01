package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.RotError
import dev.ma3d.rotlang.RotOutcome
import dev.ma3d.rotlang.RotResult
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import dev.ma3d.rotlang.rotErr
import dev.ma3d.rotlang.rotOk

/*
 * Structured coroutines for Rotlang games (wave 5): a deterministic,
 * tick-driven scheduler for gameplay sequences — "wait 0.5s, dash, wait
 * for the hit event, retreat" — without callback spaghetti and without
 * giving up determinism or the sandbox.
 *
 * How a script coroutine works: the script registers a step function
 * and launches it. Each time the task is due, the host invokes the
 * function with a context map { task, step, entity, scene, wake } and
 * the function returns a suspension map describing what to wait for:
 *
 *   { wait: 0.5 }                  sleep seconds (game time)
 *   { waitTicks: 30 }              sleep ticks
 *   { waitEvent: "bossEnraged" }   sleep until an event is emitted
 *   { waitTask: 7 }                join another task (structured)
 *   { yield: true }                resume next tick
 *   { done: true, value: score }   complete with a value
 *   { fail: "no target" }          complete with a typed failure
 *
 * Returning anything else (including unit/null) completes the task.
 * This generator protocol is what makes script coroutines possible at
 * all: the VM cannot suspend mid-function across a host call, so the
 * suspension point is explicit data — which also makes tasks
 * inspectable, serializable in snapshots and replayable.
 *
 * Structure: tasks form a tree. Cancelling a parent cancels children;
 * a task bound to an entity is cancelled when the entity despawns; a
 * task bound to a scene is cancelled when the scene exits. Failures
 * propagate to joiners as typed results, never exceptions. Scheduling
 * order is total (due tick, then launch order), so replays are exact.
 * Kotlin-side jobs (ECS systems) use the same scheduler through
 * [GameTasks.launchJob] with a plain lambda step function.
 */

/** Lifecycle state of a task. */
public enum class TaskState {
    /** Due to run (or running) on the current/next tick. */
    READY,

    /** Suspended on time, an event or another task. */
    WAITING,

    COMPLETED,
    FAILED,
    CANCELLED,
    ;

    public val isFinished: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED
}

/** Why a task was cancelled. */
public enum class TaskCancelReason {
    EXPLICIT,
    PARENT_CANCELLED,
    ENTITY_DESPAWNED,
    SCENE_EXITED,
    TIMEOUT,
    HOST_RESET,
}

/** What a task is suspended on. */
public sealed interface TaskWait {
    public data class UntilTick(
        public val tick: Long,
    ) : TaskWait

    public data class ForEvent(
        public val name: String,
    ) : TaskWait

    public data class ForTask(
        public val taskId: Long,
    ) : TaskWait

    public data object None : TaskWait
}

/** Immutable view of one task for scripts/tests/tooling. */
public data class TaskSnapshot(
    public val id: Long,
    public val name: String,
    public val functionName: String,
    public val state: TaskState,
    public val entityId: Long,
    public val scene: String,
    public val parentId: Long,
    public val step: Long,
    public val launchedTick: Long,
    public val wakeTick: Long,
    public val result: RotValue,
    public val error: RotError?,
    public val cancelReason: TaskCancelReason?,
    /** Event name when waiting on an event, "" otherwise. */
    public val waitEvent: String = "",
    /** Task id when joining another task, 0 otherwise. */
    public val waitTaskId: Long = 0L,
)

/** Outcome of one scheduler advance. */
public data class TaskAdvanceReport(
    public val tick: Long,
    public val stepsRun: Int,
    public val completed: List<Long>,
    public val failed: List<Long>,
    public val cancelled: List<Long>,
    /** Tasks that exceeded the per-tick step budget and were deferred. */
    public val deferred: Int,
)

/** Restorable copy of task metadata (step functions rebind by name). */
public data class GameTasksSnapshot(
    public val tasks: List<TaskSnapshot>,
    public val nextTaskId: Long,
    public val currentTick: Long,
)

/**
 * The deterministic task scheduler. The host advances it once per tick
 * (in `beginTick`, before the script's tick function, so resumed tasks
 * see a consistent world); [invoker] calls script step functions by
 * name and is wired by the shell to `ScriptModule.call`.
 */
public class GameTasks {
    /** Calls a script function by name; null = no script bound yet. */
    public var invoker: ((String, List<RotValue>) -> RotOutcome<RotValue>)? = null

    /** Called when a task emits via `{ emit: "name", value: ... }`. */
    public var eventSink: ((String, RotValue) -> Unit)? = null

    /** Max task steps per tick; excess defers to the next tick. */
    public var stepBudgetPerTick: Int = DEFAULT_STEP_BUDGET

    public var currentTick: Long = 0L
        private set
    public var timeSeconds: Double = 0.0
        private set

    private class Task(
        val id: Long,
        val name: String,
        val functionName: String,
        val job: ((TaskSnapshot) -> RotValue)?,
        val entityId: Long,
        val scene: String,
        val parentId: Long,
        val launchedTick: Long,
        val timeoutTick: Long,
    ) {
        var state: TaskState = TaskState.READY
        var wait: TaskWait = TaskWait.None
        var step: Long = 0L
        var wakeValue: RotValue = RotValue.NullValue
        var result: RotValue = RotValue.NullValue
        var error: RotError? = null
        var cancelReason: TaskCancelReason? = null
        var launchOrder: Long = id
    }

    private val tasks: LinkedHashMap<Long, Task> = LinkedHashMap()
    private var nextTaskId: Long = 1L
    private var advancing: Boolean = false

    /**
     * Launches a script coroutine: [functionName] is invoked on each
     * resume with a context map and returns a suspension map (see file
     * header). Bind to [entityId] and/or [scene] for automatic
     * cancellation; [parentId] makes it a structured child.
     */
    public fun launch(
        functionName: String,
        name: String = functionName,
        entityId: Long = -1L,
        scene: String = "",
        parentId: Long = 0L,
        delayTicks: Long = 0L,
        timeoutTicks: Long = 0L,
    ): RotOutcome<Long> {
        if (functionName.isBlank()) {
            return rotErr(RotError.invalidArgument("task function", "must not be blank"))
        }
        return launchInternal(functionName, null, name, entityId, scene, parentId, delayTicks, timeoutTicks)
    }

    /** Launches a Kotlin job (ECS system step) on the same scheduler. */
    public fun launchJob(
        name: String,
        entityId: Long = -1L,
        scene: String = "",
        parentId: Long = 0L,
        delayTicks: Long = 0L,
        timeoutTicks: Long = 0L,
        job: (TaskSnapshot) -> RotValue,
    ): RotOutcome<Long> {
        if (name.isBlank()) return rotErr(RotError.invalidArgument("task name", "must not be blank"))
        return launchInternal("", job, name, entityId, scene, parentId, delayTicks, timeoutTicks)
    }

    private fun launchInternal(
        functionName: String,
        job: ((TaskSnapshot) -> RotValue)?,
        name: String,
        entityId: Long,
        scene: String,
        parentId: Long,
        delayTicks: Long,
        timeoutTicks: Long,
    ): RotOutcome<Long> {
        if (parentId != 0L) {
            val parent = tasks[parentId] ?: return rotErr(RotError.notFound("task", parentId.toString()))
            if (parent.state.isFinished) {
                return rotErr("task.parent_finished", "parent task $parentId already finished")
            }
        }
        val id = nextTaskId++
        val task =
            Task(
                id = id,
                name = name.ifBlank { functionName },
                functionName = functionName,
                job = job,
                entityId = entityId,
                scene = scene,
                parentId = parentId,
                launchedTick = currentTick,
                timeoutTick = if (timeoutTicks > 0) currentTick + timeoutTicks else 0L,
            )
        if (delayTicks > 0) {
            task.state = TaskState.WAITING
            task.wait = TaskWait.UntilTick(currentTick + delayTicks)
        }
        tasks[id] = task
        return rotOk(id)
    }

    /** Snapshot of one task, or null when unknown/pruned. */
    public fun task(id: Long): TaskSnapshot? = tasks[id]?.let { snapshotOf(it) }

    public fun tasks(): List<TaskSnapshot> = tasks.values.map { snapshotOf(it) }

    /** Unfinished tasks, optionally filtered by entity/scene. */
    public fun activeTasks(
        entityId: Long = Long.MIN_VALUE,
        scene: String? = null,
    ): List<TaskSnapshot> =
        tasks.values
            .filter { !it.state.isFinished }
            .filter { entityId == Long.MIN_VALUE || it.entityId == entityId }
            .filter { scene == null || it.scene == scene }
            .map { snapshotOf(it) }

    public fun activeCount(): Int = tasks.values.count { !it.state.isFinished }

    /** Children of a task (structured concurrency tree). */
    public fun childrenOf(parentId: Long): List<TaskSnapshot> = tasks.values.filter { it.parentId == parentId }.map { snapshotOf(it) }

    /**
     * Cancels a task and, recursively, its unfinished children.
     * Returns how many tasks were cancelled (0 when already finished).
     */
    public fun cancel(
        id: Long,
        reason: TaskCancelReason = TaskCancelReason.EXPLICIT,
    ): Int {
        val task = tasks[id] ?: return 0
        if (task.state.isFinished) return 0
        var cancelled = 0
        for (child in tasks.values.filter { it.parentId == id && !it.state.isFinished }) {
            cancelled += cancel(child.id, TaskCancelReason.PARENT_CANCELLED)
        }
        task.state = TaskState.CANCELLED
        task.cancelReason = reason
        task.wait = TaskWait.None
        wakeJoiners(task)
        return cancelled + 1
    }

    /** Cancels every task bound to [entityId] (despawn hook). */
    public fun cancelForEntity(entityId: Long): Int =
        tasks.values
            .filter { it.entityId == entityId && !it.state.isFinished }
            .sumOf { cancel(it.id, TaskCancelReason.ENTITY_DESPAWNED) }

    /** Cancels every task bound to [scene] (scene-exit hook). */
    public fun cancelForScene(scene: String): Int =
        tasks.values
            .filter { it.scene == scene && scene.isNotEmpty() && !it.state.isFinished }
            .sumOf { cancel(it.id, TaskCancelReason.SCENE_EXITED) }

    /** Cancels all unfinished tasks; returns how many. */
    public fun cancelAll(reason: TaskCancelReason = TaskCancelReason.EXPLICIT): Int =
        tasks.values.filter { !it.state.isFinished }.sumOf { cancel(it.id, reason) }

    /**
     * Result of a finished task as a typed outcome: Ok(value),
     * Err(task error) for failed, Err(task.cancelled) for cancelled,
     * Err(task.pending) while still running.
     */
    public fun result(id: Long): RotOutcome<RotValue> {
        val task = tasks[id] ?: return rotErr(RotError.notFound("task", id.toString()))
        return when (task.state) {
            TaskState.COMPLETED -> rotOk(RotValues.deepCopy(task.result))
            TaskState.FAILED -> rotErr(task.error ?: RotError("task.failed", "task $id failed"))
            TaskState.CANCELLED ->
                rotErr(
                    RotError(
                        "task.cancelled",
                        "task $id cancelled (${task.cancelReason})",
                        mapOf("reason" to RotValue.StringValue(task.cancelReason?.name ?: "")),
                    ),
                )
            else -> rotErr("task.pending", "task $id is still ${task.state}")
        }
    }

    /**
     * Wakes tasks waiting on [eventName], delivering [payload] as their
     * wake value. Returns how many tasks woke. The host calls this for
     * gameplay events; scripts can also emit through the host API.
     */
    public fun notifyEvent(
        eventName: String,
        payload: RotValue = RotValue.NullValue,
    ): Int {
        var woke = 0
        for (task in tasks.values) {
            val wait = task.wait
            if (task.state == TaskState.WAITING && wait is TaskWait.ForEvent && wait.name == eventName) {
                task.state = TaskState.READY
                task.wait = TaskWait.None
                task.wakeValue = RotValues.deepCopy(payload)
                woke++
            }
        }
        return woke
    }

    /**
     * Advances the scheduler to [tick] with frame [dt]: wakes due
     * sleepers, enforces timeouts, then runs ready tasks in launch
     * order until none are ready or the step budget is spent. Tasks
     * launched during the advance run in the same tick if budget
     * remains (structured children start immediately).
     */
    public fun advance(
        tick: Long,
        dt: Double,
    ): TaskAdvanceReport {
        currentTick = maxOf(currentTick, tick)
        timeSeconds += dt.coerceAtLeast(0.0)
        val completed = mutableListOf<Long>()
        val failed = mutableListOf<Long>()
        val cancelled = mutableListOf<Long>()
        for (task in tasks.values.toList()) {
            if (task.state.isFinished) continue
            if (task.timeoutTick > 0 && currentTick >= task.timeoutTick) {
                cancelled += task.id
                cancel(task.id, TaskCancelReason.TIMEOUT)
                continue
            }
            val wait = task.wait
            if (task.state == TaskState.WAITING && wait is TaskWait.UntilTick && currentTick >= wait.tick) {
                task.state = TaskState.READY
                task.wait = TaskWait.None
            }
        }
        var steps = 0
        var deferred = 0
        if (!advancing) {
            advancing = true
            try {
                while (true) {
                    val ready =
                        tasks.values
                            .filter { it.state == TaskState.READY }
                            .sortedBy { it.launchOrder }
                    if (ready.isEmpty()) break
                    if (steps >= stepBudgetPerTick) {
                        deferred = ready.size
                        break
                    }
                    val task = ready.first()
                    steps++
                    stepTask(task)
                    when (task.state) {
                        TaskState.COMPLETED -> completed += task.id
                        TaskState.FAILED -> failed += task.id
                        TaskState.CANCELLED -> cancelled += task.id
                        else -> Unit
                    }
                }
            } finally {
                advancing = false
            }
        }
        pruneFinished()
        return TaskAdvanceReport(currentTick, steps, completed, failed, cancelled.distinct(), deferred)
    }

    /** Runs ready tasks immediately at the current tick (tests/tools). */
    public fun runReady(): TaskAdvanceReport = advance(currentTick, 0.0)

    public fun snapshot(): GameTasksSnapshot = GameTasksSnapshot(tasks.values.map { snapshotOf(it) }, nextTaskId, currentTick)

    /**
     * Restores task metadata. Script tasks rebind by function name;
     * Kotlin jobs cannot be serialized and come back cancelled with
     * [TaskCancelReason.HOST_RESET] if they were unfinished.
     */
    public fun restore(snapshot: GameTasksSnapshot) {
        tasks.clear()
        for (saved in snapshot.tasks) {
            val task =
                Task(
                    id = saved.id,
                    name = saved.name,
                    functionName = saved.functionName,
                    job = null,
                    entityId = saved.entityId,
                    scene = saved.scene,
                    parentId = saved.parentId,
                    launchedTick = saved.launchedTick,
                    timeoutTick = 0L,
                )
            task.step = saved.step
            task.result = RotValues.deepCopy(saved.result)
            task.error = saved.error
            task.cancelReason = saved.cancelReason
            when {
                saved.state.isFinished -> task.state = saved.state
                saved.functionName.isEmpty() -> {
                    task.state = TaskState.CANCELLED
                    task.cancelReason = TaskCancelReason.HOST_RESET
                }
                saved.waitEvent.isNotEmpty() -> {
                    task.state = TaskState.WAITING
                    task.wait = TaskWait.ForEvent(saved.waitEvent)
                }
                saved.waitTaskId != 0L -> {
                    task.state = TaskState.WAITING
                    task.wait = TaskWait.ForTask(saved.waitTaskId)
                }
                saved.wakeTick > snapshot.currentTick -> {
                    task.state = TaskState.WAITING
                    task.wait = TaskWait.UntilTick(saved.wakeTick)
                }
                else -> task.state = TaskState.READY
            }
            tasks[saved.id] = task
        }
        nextTaskId = snapshot.nextTaskId
        currentTick = snapshot.currentTick
    }

    public fun reset() {
        tasks.clear()
        nextTaskId = 1L
        currentTick = 0L
        timeSeconds = 0.0
    }

    /** Canonical summary folded into `RotGameHost.stateHash`. */
    public fun hashSummary(): String =
        buildString {
            append("tasks:").append(activeCount())
            for (task in tasks.values.sortedBy { it.id }) {
                if (task.state.isFinished) continue
                append(";t").append(task.id).append(',').append(task.name)
                append(',').append(task.state).append(',').append(task.step)
                append(',').append(task.entityId).append(',').append(task.scene)
            }
        }

    // -- Internals ------------------------------------------------------

    private fun snapshotOf(task: Task): TaskSnapshot =
        TaskSnapshot(
            id = task.id,
            name = task.name,
            functionName = task.functionName,
            state = task.state,
            entityId = task.entityId,
            scene = task.scene,
            parentId = task.parentId,
            step = task.step,
            launchedTick = task.launchedTick,
            wakeTick = (task.wait as? TaskWait.UntilTick)?.tick ?: 0L,
            result = RotValues.deepCopy(task.result),
            error = task.error,
            cancelReason = task.cancelReason,
            waitEvent = (task.wait as? TaskWait.ForEvent)?.name ?: "",
            waitTaskId = (task.wait as? TaskWait.ForTask)?.taskId ?: 0L,
        )

    private fun contextOf(task: Task): RotValue =
        RotValue.MapValue(
            linkedMapOf(
                "task" to RotValue.IntValue(task.id),
                "name" to RotValue.StringValue(task.name),
                "step" to RotValue.IntValue(task.step),
                "entity" to RotValue.IntValue(task.entityId),
                "scene" to RotValue.StringValue(task.scene),
                "parent" to RotValue.IntValue(task.parentId),
                "tick" to RotValue.IntValue(currentTick),
                "wake" to RotValues.deepCopy(task.wakeValue),
            ),
        )

    private fun stepTask(task: Task) {
        val outcome: RotOutcome<RotValue> =
            when {
                task.job != null ->
                    try {
                        rotOk(task.job.invoke(snapshotOf(task)))
                    } catch (error: Exception) {
                        rotErr("task.job_threw", error.message ?: "job threw")
                    }
                invoker != null -> invoker!!.invoke(task.functionName, listOf(contextOf(task)))
                else ->
                    rotErr(
                        "task.no_invoker",
                        "no script invoker bound; cannot run '${task.functionName}'",
                    )
            }
        task.step++
        task.wakeValue = RotValue.NullValue
        when (outcome) {
            is RotResult.Err -> failTask(task, outcome.error)
            is RotResult.Ok -> applySuspension(task, outcome.value)
        }
    }

    @Suppress("CyclomaticComplexMethod") // exhaustive suspension-map dispatch
    private fun applySuspension(
        task: Task,
        value: RotValue,
    ) {
        val entries = (value as? RotValue.MapValue)?.entries
        if (entries == null) {
            completeTask(task, value)
            return
        }
        val emitName = (entries["emit"] as? RotValue.StringValue)?.value
        if (emitName != null) {
            val payload = entries["value"] ?: RotValue.NullValue
            eventSink?.invoke(emitName, RotValues.deepCopy(payload))
            notifyEvent(emitName, payload)
        }
        when {
            entries["done"] == RotValue.BoolValue(true) ->
                completeTask(task, entries["value"] ?: RotValue.NullValue)
            entries.containsKey("fail") -> {
                val message =
                    (entries["fail"] as? RotValue.StringValue)?.value ?: "task failed"
                val code = (entries["code"] as? RotValue.StringValue)?.value ?: "task.failed"
                failTask(task, RotError(code, message))
            }
            entries.containsKey("wait") -> {
                val seconds = entries["wait"]?.let { RotValues.asDouble(it) } ?: 0.0
                suspendUntil(task, currentTick + secondsToTicks(seconds))
            }
            entries.containsKey("waitTicks") -> {
                val ticks = entries["waitTicks"]?.let { RotValues.asLong(it) } ?: 0L
                suspendUntil(task, currentTick + maxOf(1L, ticks))
            }
            entries.containsKey("waitEvent") -> {
                val name = (entries["waitEvent"] as? RotValue.StringValue)?.value ?: ""
                task.state = TaskState.WAITING
                task.wait = TaskWait.ForEvent(name)
            }
            entries.containsKey("waitTask") -> {
                val otherId = entries["waitTask"]?.let { RotValues.asLong(it) } ?: 0L
                val other = tasks[otherId]
                when {
                    other == null ->
                        failTask(task, RotError.notFound("task", otherId.toString()))
                    other.state.isFinished -> {
                        task.wakeValue = resultValueOf(other)
                        task.state = TaskState.READY
                        task.wait = TaskWait.None
                    }
                    else -> {
                        task.state = TaskState.WAITING
                        task.wait = TaskWait.ForTask(otherId)
                    }
                }
            }
            entries["yield"] == RotValue.BoolValue(true) ->
                suspendUntil(task, currentTick + 1)
            emitName != null -> {
                // Emitting without an explicit wait yields to next tick,
                // so event ping-pong cannot spin inside one advance.
                suspendUntil(task, currentTick + 1)
            }
            else -> completeTask(task, value)
        }
    }

    private fun secondsToTicks(seconds: Double): Long {
        if (seconds <= 0.0) return 1L
        // Nominal 60 Hz tick; the host advances with real dt, and task
        // wake ticks are the deterministic currency replays record.
        return maxOf(1L, kotlin.math.round(seconds * TICKS_PER_SECOND).toLong())
    }

    private fun suspendUntil(
        task: Task,
        tick: Long,
    ) {
        task.state = TaskState.WAITING
        task.wait = TaskWait.UntilTick(tick)
    }

    private fun completeTask(
        task: Task,
        value: RotValue,
    ) {
        task.state = TaskState.COMPLETED
        task.result = RotValues.deepCopy(value)
        task.wait = TaskWait.None
        wakeJoiners(task)
    }

    private fun failTask(
        task: Task,
        error: RotError,
    ) {
        task.state = TaskState.FAILED
        task.error = error
        task.wait = TaskWait.None
        wakeJoiners(task)
    }

    private fun resultValueOf(task: Task): RotValue =
        when (val outcome = result(task.id)) {
            is RotResult.Ok ->
                RotValue.MapValue(
                    linkedMapOf(
                        "ok" to RotValue.BoolValue(true),
                        "value" to outcome.value,
                        "error" to RotValue.NullValue,
                    ),
                )
            is RotResult.Err ->
                RotValue.MapValue(
                    linkedMapOf(
                        "ok" to RotValue.BoolValue(false),
                        "value" to RotValue.NullValue,
                        "error" to outcome.error.toRotValue(),
                    ),
                )
        }

    private fun wakeJoiners(finished: Task) {
        for (task in tasks.values) {
            val wait = task.wait
            if (task.state == TaskState.WAITING && wait is TaskWait.ForTask && wait.taskId == finished.id) {
                task.state = TaskState.READY
                task.wait = TaskWait.None
                task.wakeValue = resultValueOf(finished)
            }
        }
    }

    private fun pruneFinished() {
        // Keep the most recent finished tasks queryable (results, joins
        // that arrive late) without growing without bound in long runs.
        val finished = tasks.values.filter { it.state.isFinished }
        if (finished.size <= MAX_RETAINED_FINISHED) return
        val excess = finished.sortedBy { it.id }.take(finished.size - MAX_RETAINED_FINISHED)
        for (task in excess) {
            val hasActiveJoiner =
                tasks.values.any {
                    val wait = it.wait
                    !it.state.isFinished && wait is TaskWait.ForTask && wait.taskId == task.id
                }
            if (!hasActiveJoiner) tasks.remove(task.id)
        }
    }

    public companion object {
        public const val TICKS_PER_SECOND: Double = 60.0
        public const val DEFAULT_STEP_BUDGET: Int = 4096
        private const val MAX_RETAINED_FINISHED: Int = 256
    }
}
