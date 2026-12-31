package dev.ma3d.gameplay

/**
 * Behaviour trees with a typed blackboard.
 *
 * Nodes return SUCCESS / FAILURE / RUNNING. Composites: sequence, selector,
 * parallel (success/failure policies), random selector/sequence with a
 * deterministic RNG. Decorators: inverter, succeeder, failer, repeater,
 * retry, cooldown, timeout, conditional guard. Leaves: condition and action
 * lambdas. The tree is ticked with a delta time; RUNNING nodes resume where
 * they left off (memory composites) unless built as reactive variants that
 * re-evaluate from the first child every tick.
 *
 * Everything is deterministic given the same blackboard evolution and RNG
 * seed: no wall clock, cooldowns/timeouts accumulate tick dt.
 */

public enum class BtStatus { SUCCESS, FAILURE, RUNNING }

/** Typed key-value store shared by tree nodes. */
public class Blackboard {
    private val values: MutableMap<String, Any> = mutableMapOf()

    public fun set(
        key: String,
        value: Any,
    ) {
        require(key.isNotBlank()) { "blackboard key must not be blank" }
        values[key] = value
    }

    public fun setFloat(
        key: String,
        value: Float,
    ) {
        set(key, value)
    }

    public fun setInt(
        key: String,
        value: Int,
    ) {
        set(key, value)
    }

    public fun setBoolean(
        key: String,
        value: Boolean,
    ) {
        set(key, value)
    }

    public fun setString(
        key: String,
        value: String,
    ) {
        set(key, value)
    }

    @Suppress("UNCHECKED_CAST")
    public fun <T : Any> get(key: String): T? = values[key] as T?

    public fun getFloat(
        key: String,
        default: Float = 0f,
    ): Float = (values[key] as? Number)?.toFloat() ?: default

    public fun getInt(
        key: String,
        default: Int = 0,
    ): Int = (values[key] as? Number)?.toInt() ?: default

    public fun getBoolean(
        key: String,
        default: Boolean = false,
    ): Boolean = (values[key] as? Boolean) ?: default

    public fun getString(
        key: String,
        default: String = "",
    ): String = (values[key] as? String) ?: default

    public fun has(key: String): Boolean = key in values

    public fun remove(key: String): Boolean = values.remove(key) != null

    public fun clear() {
        values.clear()
    }

    public fun keys(): List<String> = values.keys.sorted()

    public fun increment(
        key: String,
        delta: Int = 1,
    ): Int {
        val next = getInt(key) + delta
        setInt(key, next)
        return next
    }
}

public interface BtNode {
    public val name: String

    /** Advances the node by [dt] seconds; returns its status. */
    public fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus

    /** Resets internal state (running child index, timers, counters). */
    public fun reset() {
        // Stateless nodes need nothing.
    }
}

public abstract class BtComposite(
    public override val name: String,
    public val children: List<BtNode>,
) : BtNode {
    init {
        require(children.isNotEmpty()) { "composite '$name' needs children" }
    }

    public override fun reset() {
        for (child in children) child.reset()
    }
}

/**
 * Sequence: ticks children in order; fails on first FAILURE, succeeds when
 * all succeed. With [memory] (default) a RUNNING child resumes next tick
 * without re-ticking earlier children; reactive mode restarts each tick.
 */
public class BtSequence(
    name: String = "sequence",
    children: List<BtNode>,
    public val memory: Boolean = true,
) : BtComposite(name, children) {
    private var runningIndex: Int = 0

    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus {
        var index = if (memory) runningIndex else 0
        while (index < children.size) {
            when (children[index].tick(blackboard, dt)) {
                BtStatus.FAILURE -> {
                    runningIndex = 0
                    return BtStatus.FAILURE
                }
                BtStatus.RUNNING -> {
                    runningIndex = index
                    return BtStatus.RUNNING
                }
                BtStatus.SUCCESS -> index++
            }
        }
        runningIndex = 0
        return BtStatus.SUCCESS
    }

    public override fun reset() {
        super.reset()
        runningIndex = 0
    }
}

/** Selector (fallback): succeeds on first SUCCESS, fails when all fail. */
public class BtSelector(
    name: String = "selector",
    children: List<BtNode>,
    public val memory: Boolean = true,
) : BtComposite(name, children) {
    private var runningIndex: Int = 0

    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus {
        var index = if (memory) runningIndex else 0
        while (index < children.size) {
            when (children[index].tick(blackboard, dt)) {
                BtStatus.SUCCESS -> {
                    runningIndex = 0
                    return BtStatus.SUCCESS
                }
                BtStatus.RUNNING -> {
                    runningIndex = index
                    return BtStatus.RUNNING
                }
                BtStatus.FAILURE -> index++
            }
        }
        runningIndex = 0
        return BtStatus.FAILURE
    }

    public override fun reset() {
        super.reset()
        runningIndex = 0
    }
}

public enum class ParallelPolicy { REQUIRE_ALL, REQUIRE_ONE }

/**
 * Parallel: ticks every child each update. Succeeds/fails according to the
 * policies once enough children have finished; RUNNING otherwise.
 */
public class BtParallel(
    name: String = "parallel",
    children: List<BtNode>,
    public val successPolicy: ParallelPolicy = ParallelPolicy.REQUIRE_ALL,
    public val failurePolicy: ParallelPolicy = ParallelPolicy.REQUIRE_ONE,
) : BtComposite(name, children) {
    private val finished: MutableMap<Int, BtStatus> = mutableMapOf()

    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus {
        var successes = 0
        var failures = 0
        children.forEachIndexed { index, child ->
            val status = finished[index] ?: child.tick(blackboard, dt)
            when (status) {
                BtStatus.SUCCESS -> {
                    successes++
                    finished[index] = status
                }
                BtStatus.FAILURE -> {
                    failures++
                    finished[index] = status
                }
                BtStatus.RUNNING -> Unit
            }
        }
        val total = children.size
        val successMet =
            when (successPolicy) {
                ParallelPolicy.REQUIRE_ALL -> successes == total
                ParallelPolicy.REQUIRE_ONE -> successes >= 1
            }
        val failureMet =
            when (failurePolicy) {
                ParallelPolicy.REQUIRE_ALL -> failures == total
                ParallelPolicy.REQUIRE_ONE -> failures >= 1
            }
        return when {
            failureMet -> {
                finished.clear()
                BtStatus.FAILURE
            }
            successMet -> {
                finished.clear()
                BtStatus.SUCCESS
            }
            successes + failures == total -> {
                finished.clear()
                BtStatus.FAILURE
            }
            else -> BtStatus.RUNNING
        }
    }

    public override fun reset() {
        super.reset()
        finished.clear()
    }
}

/** Selector that tries children in a shuffled (seeded) order each activation. */
public class BtRandomSelector(
    name: String = "random-selector",
    children: List<BtNode>,
    seed: Long = 1L,
) : BtComposite(name, children) {
    private val rng: DeterministicRng = DeterministicRng(seed)
    private var order: List<Int> = emptyList()
    private var position: Int = 0

    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus {
        if (order.isEmpty()) {
            order = rng.shuffled(children.indices.toList())
            position = 0
        }
        while (position < order.size) {
            when (children[order[position]].tick(blackboard, dt)) {
                BtStatus.SUCCESS -> {
                    order = emptyList()
                    return BtStatus.SUCCESS
                }
                BtStatus.RUNNING -> return BtStatus.RUNNING
                BtStatus.FAILURE -> position++
            }
        }
        order = emptyList()
        return BtStatus.FAILURE
    }

    public override fun reset() {
        super.reset()
        order = emptyList()
        position = 0
    }
}

public abstract class BtDecorator(
    public override val name: String,
    public val child: BtNode,
) : BtNode {
    public override fun reset() {
        child.reset()
    }
}

public class BtInverter(
    name: String = "inverter",
    child: BtNode,
) : BtDecorator(name, child) {
    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus =
        when (child.tick(blackboard, dt)) {
            BtStatus.SUCCESS -> BtStatus.FAILURE
            BtStatus.FAILURE -> BtStatus.SUCCESS
            BtStatus.RUNNING -> BtStatus.RUNNING
        }
}

/** Always succeeds unless the child is still running. */
public class BtSucceeder(
    name: String = "succeeder",
    child: BtNode,
) : BtDecorator(name, child) {
    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus =
        if (child.tick(blackboard, dt) == BtStatus.RUNNING) {
            BtStatus.RUNNING
        } else {
            BtStatus.SUCCESS
        }
}

/** Always fails unless the child is still running. */
public class BtFailer(
    name: String = "failer",
    child: BtNode,
) : BtDecorator(name, child) {
    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus =
        if (child.tick(blackboard, dt) == BtStatus.RUNNING) {
            BtStatus.RUNNING
        } else {
            BtStatus.FAILURE
        }
}

/**
 * Repeats the child [times] times (or forever when [times] < 0). Fails fast
 * when [failOnChildFailure] and the child fails.
 */
public class BtRepeater(
    name: String = "repeater",
    child: BtNode,
    public val times: Int = -1,
    public val failOnChildFailure: Boolean = true,
) : BtDecorator(name, child) {
    private var completed: Int = 0

    init {
        require(times != 0) { "repeater times must be -1 (forever) or > 0" }
    }

    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus {
        while (times < 0 || completed < times) {
            when (child.tick(blackboard, dt)) {
                BtStatus.RUNNING -> return BtStatus.RUNNING
                BtStatus.FAILURE -> {
                    if (failOnChildFailure) {
                        completed = 0
                        return BtStatus.FAILURE
                    }
                    completed++
                    child.reset()
                }
                BtStatus.SUCCESS -> {
                    completed++
                    child.reset()
                }
            }
            if (times < 0) {
                // One completion per tick in forever mode, so the tree
                // never busy-loops inside a single tick.
                return BtStatus.RUNNING
            }
        }
        completed = 0
        return BtStatus.SUCCESS
    }

    public override fun reset() {
        super.reset()
        completed = 0
    }
}

/** Retries the child on failure up to [maxAttempts] total attempts. */
public class BtRetry(
    name: String = "retry",
    child: BtNode,
    public val maxAttempts: Int,
) : BtDecorator(name, child) {
    private var attempts: Int = 0

    init {
        require(maxAttempts > 0) { "maxAttempts must be > 0, got $maxAttempts" }
    }

    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus {
        while (true) {
            when (child.tick(blackboard, dt)) {
                BtStatus.SUCCESS -> {
                    attempts = 0
                    return BtStatus.SUCCESS
                }
                BtStatus.RUNNING -> return BtStatus.RUNNING
                BtStatus.FAILURE -> {
                    attempts++
                    child.reset()
                    if (attempts >= maxAttempts) {
                        attempts = 0
                        return BtStatus.FAILURE
                    }
                }
            }
        }
    }

    public override fun reset() {
        super.reset()
        attempts = 0
    }
}

/**
 * Cooldown: after the child finishes (any status), blocks re-entry for
 * [cooldownSeconds] of tick time, returning FAILURE while cooling down.
 */
public class BtCooldown(
    name: String = "cooldown",
    child: BtNode,
    public val cooldownSeconds: Float,
) : BtDecorator(name, child) {
    private var remaining: Float = 0f

    init {
        require(cooldownSeconds.isFinite() && cooldownSeconds >= 0f) {
            "cooldownSeconds must be >= 0, got $cooldownSeconds"
        }
    }

    public fun remainingCooldown(): Float = remaining

    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus {
        if (remaining > 0f) {
            remaining -= dt
            if (remaining > 0f) return BtStatus.FAILURE
            remaining = 0f
        }
        val status = child.tick(blackboard, dt)
        if (status != BtStatus.RUNNING) {
            remaining = cooldownSeconds
            child.reset()
        }
        return status
    }

    public override fun reset() {
        super.reset()
        remaining = 0f
    }
}

/** Timeout: fails the child if it runs longer than [timeoutSeconds]. */
public class BtTimeout(
    name: String = "timeout",
    child: BtNode,
    public val timeoutSeconds: Float,
) : BtDecorator(name, child) {
    private var elapsed: Float = 0f

    init {
        require(timeoutSeconds.isFinite() && timeoutSeconds > 0f) {
            "timeoutSeconds must be > 0, got $timeoutSeconds"
        }
    }

    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus {
        elapsed += dt
        if (elapsed > timeoutSeconds) {
            elapsed = 0f
            child.reset()
            return BtStatus.FAILURE
        }
        val status = child.tick(blackboard, dt)
        if (status != BtStatus.RUNNING) elapsed = 0f
        return status
    }

    public override fun reset() {
        super.reset()
        elapsed = 0f
    }
}

/** Guard: only ticks the child while [condition] holds, else FAILURE. */
public class BtGuard(
    name: String = "guard",
    child: BtNode,
    public val condition: (Blackboard) -> Boolean,
) : BtDecorator(name, child) {
    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus {
        if (!condition(blackboard)) {
            child.reset()
            return BtStatus.FAILURE
        }
        return child.tick(blackboard, dt)
    }
}

/** Leaf condition: SUCCESS when [predicate] holds. */
public class BtCondition(
    public override val name: String,
    public val predicate: (Blackboard) -> Boolean,
) : BtNode {
    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus = if (predicate(blackboard)) BtStatus.SUCCESS else BtStatus.FAILURE
}

/** Leaf action: arbitrary logic returning a status. */
public class BtAction(
    public override val name: String,
    public val action: (Blackboard, Float) -> BtStatus,
) : BtNode {
    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus = action(blackboard, dt)
}

/** Waits [seconds] of tick time, then succeeds. */
public class BtWait(
    public override val name: String = "wait",
    public val seconds: Float,
) : BtNode {
    private var elapsed: Float = 0f

    init {
        require(seconds.isFinite() && seconds >= 0f) { "seconds must be >= 0, got $seconds" }
    }

    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus {
        elapsed += dt
        return if (elapsed >= seconds) {
            elapsed = 0f
            BtStatus.SUCCESS
        } else {
            BtStatus.RUNNING
        }
    }

    public override fun reset() {
        elapsed = 0f
    }
}

/** Sets a blackboard value and succeeds (tree glue). */
public class BtSetValue(
    public override val name: String,
    public val key: String,
    public val value: Any,
) : BtNode {
    public override fun tick(
        blackboard: Blackboard,
        dt: Float,
    ): BtStatus {
        blackboard.set(key, value)
        return BtStatus.SUCCESS
    }
}

/** Fluent builder helpers so trees read declaratively. */
public object Bt {
    public fun sequence(
        name: String = "sequence",
        vararg children: BtNode,
    ): BtSequence = BtSequence(name, children.toList())

    public fun reactiveSequence(
        name: String = "reactive-sequence",
        vararg children: BtNode,
    ): BtSequence = BtSequence(name, children.toList(), memory = false)

    public fun selector(
        name: String = "selector",
        vararg children: BtNode,
    ): BtSelector = BtSelector(name, children.toList())

    public fun reactiveSelector(
        name: String = "reactive-selector",
        vararg children: BtNode,
    ): BtSelector = BtSelector(name, children.toList(), memory = false)

    public fun condition(
        name: String,
        predicate: (Blackboard) -> Boolean,
    ): BtCondition = BtCondition(name, predicate)

    public fun action(
        name: String,
        action: (Blackboard, Float) -> BtStatus,
    ): BtAction = BtAction(name, action)

    public fun instant(
        name: String,
        effect: (Blackboard) -> Unit,
    ): BtAction =
        BtAction(name) { blackboard, _ ->
            effect(blackboard)
            BtStatus.SUCCESS
        }

    /** Counts nodes in the tree (diagnostics). */
    public fun nodeCount(node: BtNode): Int =
        when (node) {
            is BtComposite -> 1 + node.children.sumOf { nodeCount(it) }
            is BtDecorator -> 1 + nodeCount(node.child)
            else -> 1
        }

    /** Indented text rendering of the tree structure. */
    public fun describe(
        node: BtNode,
        indent: String = "",
    ): String {
        val builder = StringBuilder()
        builder
            .append(indent)
            .append(node.name)
            .append(" (")
            .append(node::class.simpleName)
            .append(")\n")
        when (node) {
            is BtComposite -> for (child in node.children) {
                builder.append(describe(child, "$indent  "))
            }
            is BtDecorator -> builder.append(describe(node.child, "$indent  "))
            else -> Unit
        }
        return builder.toString()
    }
}

/** A running behaviour tree instance bound to a blackboard. */
public class BehaviorTree(
    public val root: BtNode,
    public val blackboard: Blackboard = Blackboard(),
) {
    public var lastStatus: BtStatus? = null
        private set

    public var tickCount: Long = 0L
        private set

    public fun tick(dt: Float): BtStatus {
        require(dt.isFinite() && dt >= 0f) { "dt must be >= 0, got $dt" }
        tickCount++
        val status = root.tick(blackboard, dt)
        lastStatus = status
        return status
    }

    public fun reset() {
        root.reset()
        lastStatus = null
    }
}
