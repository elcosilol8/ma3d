package dev.ma3d.rotlang.stdlib

import java.util.PriorityQueue
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.random.Random

/*
 * Cooperative concurrency for hosts and game logic: a single-threaded
 * scheduler with a virtual clock, built directly on Kotlin continuations
 * (no coroutines library). Tasks suspend on [CoopScope.delay], channel
 * send/receive, futures, mutexes and semaphores; nothing ever blocks a
 * thread and time only advances when the scheduler runs, so a whole
 * simulation is deterministic and replayable from its inputs.
 *
 * This is host-side machinery: Rotlang scripts cannot suspend inside a host
 * call, so scripts see the results (values, events) rather than the tasks.
 * Deadlock is reported, not hidden: when no task is runnable and no timer
 * is pending but tasks remain, [CoopScheduler.runUntilIdle] returns with
 * `deadlocked = true` in its report.
 */

/** Outcome of one scheduler run. */
public data class CoopRunReport(
    public val stepsExecuted: Int,
    public val nowMillis: Long,
    public val pendingTasks: Int,
    public val deadlocked: Boolean,
)

/** A future completed by a task or by host code; awaitable from tasks. */
public class CoopFuture<T> internal constructor(
    private val scheduler: CoopScheduler,
) {
    private var outcome: Result<T>? = null
    private val waiters: MutableList<Continuation<T>> = mutableListOf()

    public val isDone: Boolean
        get() = outcome != null

    public val isFailed: Boolean
        get() = outcome?.isFailure == true

    /** The value if completed successfully, null while pending or failed. */
    public fun valueOrNull(): T? = outcome?.getOrNull()

    public fun errorOrNull(): Throwable? = outcome?.exceptionOrNull()

    public fun complete(value: T): Boolean = finish(Result.success(value))

    public fun fail(error: Throwable): Boolean = finish(Result.failure(error))

    private fun finish(result: Result<T>): Boolean {
        if (outcome != null) return false
        outcome = result
        val pending = waiters.toList()
        waiters.clear()
        for (waiter in pending) {
            scheduler.enqueue {
                result.fold(
                    onSuccess = { waiter.resume(it) },
                    onFailure = { waiter.resumeWithException(it) },
                )
            }
        }
        return true
    }

    public suspend fun await(): T {
        outcome?.let { return it.getOrThrow() }
        return suspendCoroutine { continuation -> waiters += continuation }
    }

    /** Registers a callback run (on the scheduler) when this future completes. */
    public fun onComplete(callback: (Result<T>) -> Unit) {
        val current = outcome
        if (current != null) {
            scheduler.enqueue { callback(current) }
        } else {
            scheduler.launch {
                val result = runCatching { await() }
                callback(result)
            }
        }
    }
}

/**
 * Bounded channel between tasks. Capacity 0 is a rendezvous channel: a send
 * completes only when a receiver takes the value. Closing wakes blocked
 * senders with failure and lets receivers drain what remains.
 */
public class CoopChannel<T> internal constructor(
    private val scheduler: CoopScheduler,
    public val capacity: Int,
) {
    init {
        require(capacity >= 0) { "Channel capacity must not be negative" }
    }

    private val buffer: ArrayDeque<T> = ArrayDeque()
    private val receivers: ArrayDeque<Continuation<T>> = ArrayDeque()
    private val senders: ArrayDeque<Pair<T, Continuation<Unit>>> = ArrayDeque()

    public var isClosed: Boolean = false
        private set

    public val size: Int
        get() = buffer.size

    public val waitingReceivers: Int
        get() = receivers.size

    public val waitingSenders: Int
        get() = senders.size

    /** Non-blocking send; false when full or closed. */
    public fun trySend(value: T): Boolean {
        if (isClosed) return false
        val receiver = receivers.removeFirstOrNull()
        if (receiver != null) {
            scheduler.enqueue { receiver.resume(value) }
            return true
        }
        if (buffer.size < capacity) {
            buffer.addLast(value)
            return true
        }
        return false
    }

    /** Non-blocking receive; null when empty (use [tryReceiveResult] for nullable T). */
    public fun tryReceive(): T? = tryReceiveResult().getOrNull()

    public fun tryReceiveResult(): Result<T> {
        if (buffer.isNotEmpty()) {
            val value = buffer.removeFirst()
            promoteSender()
            return Result.success(value)
        }
        val sender = senders.removeFirstOrNull()
        if (sender != null) {
            scheduler.enqueue { sender.second.resume(Unit) }
            return Result.success(sender.first)
        }
        return Result.failure(IllegalStateException(if (isClosed) "Channel is closed" else "Channel is empty"))
    }

    public suspend fun send(value: T) {
        if (trySend(value)) return
        if (isClosed) throw IllegalStateException("Cannot send on a closed channel")
        suspendCoroutine<Unit> { continuation -> senders.addLast(value to continuation) }
    }

    public suspend fun receive(): T {
        tryReceiveResult().getOrNull()?.let { return it }
        if (isClosed) throw IllegalStateException("Cannot receive from a closed, drained channel")
        return suspendCoroutine { continuation -> receivers.addLast(continuation) }
    }

    public fun close() {
        if (isClosed) return
        isClosed = true
        while (senders.isNotEmpty()) {
            val sender = senders.removeFirst()
            scheduler.enqueue {
                sender.second.resumeWithException(IllegalStateException("Channel closed while sending"))
            }
        }
        if (buffer.isEmpty()) {
            while (receivers.isNotEmpty()) {
                val receiver = receivers.removeFirst()
                scheduler.enqueue {
                    receiver.resumeWithException(IllegalStateException("Channel closed while receiving"))
                }
            }
        }
    }

    private fun promoteSender() {
        val sender = senders.removeFirstOrNull() ?: return
        buffer.addLast(sender.first)
        scheduler.enqueue { sender.second.resume(Unit) }
    }
}

/** Cooperative mutex: waiters are granted the lock in FIFO order. */
public class CoopMutex internal constructor(
    private val scheduler: CoopScheduler,
) {
    private var locked: Boolean = false
    private val waiters: ArrayDeque<Continuation<Unit>> = ArrayDeque()

    public val isLocked: Boolean
        get() = locked

    public fun tryLock(): Boolean {
        if (locked) return false
        locked = true
        return true
    }

    public suspend fun lock() {
        if (tryLock()) return
        suspendCoroutine<Unit> { continuation -> waiters.addLast(continuation) }
    }

    public fun unlock() {
        check(locked) { "Unlocking an unlocked mutex" }
        val next = waiters.removeFirstOrNull()
        if (next == null) {
            locked = false
        } else {
            // Ownership transfers directly; the mutex stays locked.
            scheduler.enqueue { next.resume(Unit) }
        }
    }

    public suspend fun <T> withLock(block: suspend () -> T): T {
        lock()
        try {
            return block()
        } finally {
            unlock()
        }
    }
}

/** Cooperative counting semaphore with FIFO wakeup. */
public class CoopSemaphore internal constructor(
    private val scheduler: CoopScheduler,
    permits: Int,
) {
    init {
        require(permits >= 0) { "Permits must not be negative" }
    }

    private var available: Int = permits
    private val waiters: ArrayDeque<Continuation<Unit>> = ArrayDeque()

    public val availablePermits: Int
        get() = available

    public fun tryAcquire(): Boolean {
        if (available <= 0) return false
        available--
        return true
    }

    public suspend fun acquire() {
        if (tryAcquire()) return
        suspendCoroutine<Unit> { continuation -> waiters.addLast(continuation) }
    }

    public fun release() {
        val next = waiters.removeFirstOrNull()
        if (next == null) {
            available++
        } else {
            scheduler.enqueue { next.resume(Unit) }
        }
    }
}

/** The receiver tasks run with: delays, yields and primitive factories. */
public class CoopScope internal constructor(
    public val scheduler: CoopScheduler,
) {
    public val nowMillis: Long
        get() = scheduler.nowMillis

    /** Suspends until the virtual clock advances by [millis]. */
    public suspend fun delay(millis: Long) {
        require(millis >= 0) { "Delay must not be negative" }
        if (millis == 0L) {
            yieldNow()
            return
        }
        suspendCoroutine<Unit> { continuation ->
            scheduler.schedule(millis) { continuation.resume(Unit) }
        }
    }

    /** Suspends and re-queues behind other runnable tasks. */
    public suspend fun yieldNow() {
        suspendCoroutine<Unit> { continuation ->
            scheduler.enqueue { continuation.resume(Unit) }
        }
    }

    public fun <T> channel(capacity: Int = 0): CoopChannel<T> = CoopChannel(scheduler, capacity)

    public fun <T> future(): CoopFuture<T> = CoopFuture(scheduler)

    public fun mutex(): CoopMutex = CoopMutex(scheduler)

    public fun semaphore(permits: Int): CoopSemaphore = CoopSemaphore(scheduler, permits)

    public fun <T> launch(block: suspend CoopScope.() -> T): CoopFuture<T> = scheduler.launch(block)

    /**
     * Runs [block], retrying failures with exponential backoff on the
     * virtual clock. The last failure is rethrown when attempts run out.
     */
    public suspend fun <T> retry(
        policy: RetryPolicy,
        block: suspend CoopScope.(attempt: Int) -> T,
    ): T {
        var lastError: Throwable? = null
        var delayMillis = policy.initialDelayMillis
        for (attempt in 1..policy.maxAttempts) {
            try {
                return block(attempt)
            } catch (error: Exception) {
                lastError = error
                if (attempt == policy.maxAttempts) break
                delay(delayMillis)
                delayMillis = minOf(policy.maxDelayMillis, (delayMillis * policy.multiplier).toLong())
            }
        }
        throw lastError ?: IllegalStateException("Retry policy made no attempts")
    }
}

public data class RetryPolicy(
    public val maxAttempts: Int = 3,
    public val initialDelayMillis: Long = 100,
    public val multiplier: Double = 2.0,
    public val maxDelayMillis: Long = 10_000,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be positive" }
        require(initialDelayMillis >= 0 && maxDelayMillis >= initialDelayMillis) { "Bad retry delays" }
        require(multiplier >= 1.0) { "Retry multiplier must be at least 1" }
    }
}

/**
 * Single-threaded deterministic scheduler. Ready tasks run FIFO; when none
 * are ready the virtual clock jumps to the next timer. [advanceBy] runs
 * everything due within a window, which is how a game loop would tick it.
 */
public class CoopScheduler {
    private data class TimerEntry(
        val atMillis: Long,
        val sequence: Long,
        val action: () -> Unit,
    )

    private val ready: ArrayDeque<() -> Unit> = ArrayDeque()
    private val timers: PriorityQueue<TimerEntry> =
        PriorityQueue(compareBy({ it.atMillis }, { it.sequence }))
    private var nextSequence: Long = 0
    private var activeTasks: Int = 0

    public var nowMillis: Long = 0
        private set

    public val pendingTasks: Int
        get() = activeTasks

    public val pendingTimers: Int
        get() = timers.size

    internal fun enqueue(action: () -> Unit) {
        ready.addLast(action)
    }

    internal fun schedule(
        delayMillis: Long,
        action: () -> Unit,
    ) {
        timers += TimerEntry(nowMillis + delayMillis, nextSequence++, action)
    }

    /** Schedules a host callback after [delayMillis] of virtual time. */
    public fun after(
        delayMillis: Long,
        action: () -> Unit,
    ) {
        require(delayMillis >= 0) { "Delay must not be negative" }
        schedule(delayMillis, action)
    }

    public fun <T> future(): CoopFuture<T> = CoopFuture(this)

    public fun <T> channel(capacity: Int = 0): CoopChannel<T> = CoopChannel(this, capacity)

    public fun <T> launch(block: suspend CoopScope.() -> T): CoopFuture<T> {
        val future = CoopFuture<T>(this)
        val scope = CoopScope(this)
        activeTasks++
        enqueue {
            block.startCoroutine(
                scope,
                object : Continuation<T> {
                    override val context: CoroutineContext = EmptyCoroutineContext

                    override fun resumeWith(result: Result<T>) {
                        activeTasks--
                        result.fold(
                            onSuccess = { future.complete(it) },
                            onFailure = { future.fail(it) },
                        )
                    }
                },
            )
        }
        return future
    }

    /**
     * Runs until no task can make progress. [maxSteps] bounds total task
     * steps so a yielding-forever task cannot hang the host; the report says
     * how much is left pending.
     */
    public fun runUntilIdle(maxSteps: Int = 1_000_000): CoopRunReport {
        var steps = 0
        while (steps < maxSteps) {
            if (ready.isEmpty()) {
                val nextTimer = timers.peek() ?: break
                nowMillis = maxOf(nowMillis, nextTimer.atMillis)
                while (timers.isNotEmpty() && timers.peek().atMillis <= nowMillis) {
                    ready.addLast(timers.poll().action)
                }
                continue
            }
            ready.removeFirst().invoke()
            steps++
        }
        return CoopRunReport(
            stepsExecuted = steps,
            nowMillis = nowMillis,
            pendingTasks = activeTasks,
            deadlocked = activeTasks > 0 && ready.isEmpty() && timers.isEmpty(),
        )
    }

    /** Advances the clock by [millis], running everything that becomes due. */
    public fun advanceBy(millis: Long): CoopRunReport {
        require(millis >= 0) { "Cannot advance by a negative amount" }
        val target = nowMillis + millis
        var steps = 0
        while (true) {
            while (timers.isNotEmpty() && timers.peek().atMillis <= nowMillis) {
                ready.addLast(timers.poll().action)
            }
            if (ready.isNotEmpty()) {
                ready.removeFirst().invoke()
                steps++
                continue
            }
            val nextTimer = timers.peek() ?: break
            if (nextTimer.atMillis > target) break
            nowMillis = nextTimer.atMillis
        }
        nowMillis = target
        return CoopRunReport(
            stepsExecuted = steps,
            nowMillis = nowMillis,
            pendingTasks = activeTasks,
            deadlocked = activeTasks > 0 && ready.isEmpty() && timers.isEmpty(),
        )
    }
}

/**
 * An actor: messages are processed one at a time by a dedicated task, so
 * [handler] needs no locking. [tell] is fire-and-forget (suspends only when
 * the mailbox is full); [ask] carries a reply future inside the message.
 */
public class CoopActor<M> internal constructor(
    private val scheduler: CoopScheduler,
    mailboxCapacity: Int,
    handler: suspend CoopScope.(M) -> Unit,
) {
    private val mailbox: CoopChannel<M> = CoopChannel(scheduler, mailboxCapacity)
    private val task: CoopFuture<Unit>

    public val isAlive: Boolean
        get() = !task.isDone

    init {
        task =
            scheduler.launch {
                while (true) {
                    val message =
                        try {
                            mailbox.receive()
                        } catch (closed: IllegalStateException) {
                            break
                        }
                    handler(message)
                }
            }
    }

    public suspend fun tell(message: M) {
        mailbox.send(message)
    }

    public fun tryTell(message: M): Boolean = mailbox.trySend(message)

    public suspend fun <R> ask(makeMessage: (CoopFuture<R>) -> M): R {
        val reply = CoopFuture<R>(scheduler)
        mailbox.send(makeMessage(reply))
        return reply.await()
    }

    /** Stops accepting messages; queued messages are still processed. */
    public fun stop() {
        mailbox.close()
    }
}

public fun <M> CoopScheduler.actor(
    mailboxCapacity: Int = 64,
    handler: suspend CoopScope.(M) -> Unit,
): CoopActor<M> = CoopActor(this, mailboxCapacity, handler)

/** Token-bucket rate limiter driven by the scheduler's virtual clock. */
public class CoopTokenBucket(
    private val scheduler: CoopScheduler,
    public val capacity: Double,
    public val refillPerSecond: Double,
) {
    init {
        require(capacity > 0 && refillPerSecond > 0) { "Bucket capacity and refill must be positive" }
    }

    private var tokens: Double = capacity
    private var lastRefillMillis: Long = scheduler.nowMillis

    public fun availableTokens(): Double {
        refill()
        return tokens
    }

    public fun tryAcquire(cost: Double = 1.0): Boolean {
        require(cost > 0) { "Token cost must be positive" }
        refill()
        if (tokens < cost) return false
        tokens -= cost
        return true
    }

    /** Milliseconds until [cost] tokens will be available (0 if already). */
    public fun millisUntilAvailable(cost: Double = 1.0): Long {
        refill()
        if (tokens >= cost) return 0
        val deficit = cost - tokens
        return kotlin.math.ceil(deficit / refillPerSecond * 1000.0).toLong()
    }

    private fun refill() {
        val now = scheduler.nowMillis
        val elapsed = now - lastRefillMillis
        if (elapsed > 0) {
            tokens = minOf(capacity, tokens + elapsed / 1000.0 * refillPerSecond)
            lastRefillMillis = now
        }
    }
}

public enum class CircuitState {
    CLOSED,
    OPEN,
    HALF_OPEN,
}

public class CircuitOpenException(
    message: String,
) : RuntimeException(message)

/**
 * Circuit breaker over the virtual clock: after [failureThreshold]
 * consecutive failures it opens for [resetMillis], then allows one trial
 * call (half-open); success closes it, failure reopens it.
 */
public class CoopCircuitBreaker(
    private val scheduler: CoopScheduler,
    public val failureThreshold: Int = 5,
    public val resetMillis: Long = 30_000,
) {
    init {
        require(failureThreshold >= 1) { "failureThreshold must be positive" }
        require(resetMillis >= 0) { "resetMillis must not be negative" }
    }

    private var consecutiveFailures: Int = 0
    private var openedAtMillis: Long = -1
    private var trialInFlight: Boolean = false

    public val state: CircuitState
        get() =
            when {
                openedAtMillis < 0 -> CircuitState.CLOSED
                scheduler.nowMillis - openedAtMillis >= resetMillis -> CircuitState.HALF_OPEN
                else -> CircuitState.OPEN
            }

    public fun <T> call(block: () -> T): T {
        when (state) {
            CircuitState.OPEN -> throw CircuitOpenException("Circuit is open")
            CircuitState.HALF_OPEN -> {
                if (trialInFlight) throw CircuitOpenException("Circuit trial already in flight")
                trialInFlight = true
            }
            CircuitState.CLOSED -> Unit
        }
        return try {
            val result = block()
            onSuccess()
            result
        } catch (error: Exception) {
            onFailure()
            throw error
        }
    }

    private fun onSuccess() {
        consecutiveFailures = 0
        openedAtMillis = -1
        trialInFlight = false
    }

    private fun onFailure() {
        trialInFlight = false
        consecutiveFailures++
        if (state == CircuitState.HALF_OPEN || consecutiveFailures >= failureThreshold) {
            openedAtMillis = scheduler.nowMillis
        }
    }
}

/**
 * Property-based testing with shrinking: generate many inputs from a seeded
 * generator, and on failure shrink the counterexample toward a minimal one.
 * Deterministic for a given seed, so failures reproduce exactly.
 */
public object RotPropCheck {
    public interface Gen<T> {
        public fun generate(
            random: Random,
            size: Int,
        ): T

        /** Simpler variants of [value], most-shrunk first. */
        public fun shrink(value: T): List<T>
    }

    public data class CheckResult<T>(
        public val passed: Boolean,
        public val iterationsRun: Int,
        public val seed: Long,
        public val counterexample: T?,
        public val shrinkSteps: Int,
        public val failureMessage: String = "",
    ) {
        public fun render(name: String): String =
            if (passed) {
                "PASS $name ($iterationsRun iterations, seed=$seed)"
            } else {
                "FAIL $name after $iterationsRun iterations (seed=$seed): " +
                    "counterexample=$counterexample shrunk in $shrinkSteps steps" +
                    if (failureMessage.isNotEmpty()) " ($failureMessage)" else ""
            }
    }

    public fun intIn(range: IntRange): Gen<Int> =
        object : Gen<Int> {
            override fun generate(
                random: Random,
                size: Int,
            ): Int = random.nextInt(range.first, range.last + 1)

            override fun shrink(value: Int): List<Int> {
                if (value == range.first) return emptyList()
                val candidates = mutableListOf(range.first)
                var step = (value - range.first) / 2
                while (step > 0) {
                    candidates += value - step
                    step /= 2
                }
                return candidates.distinct().filter { it in range && it != value }
            }
        }

    public fun longIn(range: LongRange): Gen<Long> =
        object : Gen<Long> {
            override fun generate(
                random: Random,
                size: Int,
            ): Long = random.nextLong(range.first, range.last + 1)

            override fun shrink(value: Long): List<Long> {
                if (value == range.first) return emptyList()
                val candidates = mutableListOf(range.first)
                var step = (value - range.first) / 2
                while (step > 0) {
                    candidates += value - step
                    step /= 2
                }
                return candidates.distinct().filter { it in range && it != value }
            }
        }

    public fun bool(): Gen<Boolean> =
        object : Gen<Boolean> {
            override fun generate(
                random: Random,
                size: Int,
            ): Boolean = random.nextBoolean()

            override fun shrink(value: Boolean): List<Boolean> = if (value) listOf(false) else emptyList()
        }

    public fun stringOf(
        alphabet: String = "abcXYZ 09",
        maxLength: Int = 16,
    ): Gen<String> =
        object : Gen<String> {
            override fun generate(
                random: Random,
                size: Int,
            ): String {
                val length = random.nextInt(0, minOf(maxLength, size) + 1)
                return buildString {
                    repeat(length) { append(alphabet[random.nextInt(alphabet.length)]) }
                }
            }

            override fun shrink(value: String): List<String> {
                if (value.isEmpty()) return emptyList()
                val candidates = mutableListOf("")
                candidates += value.substring(0, value.length / 2)
                for (index in value.indices) {
                    candidates += value.removeRange(index, index + 1)
                }
                return candidates.distinct().filter { it != value }
            }
        }

    public fun <T> listOf(
        element: Gen<T>,
        maxSize: Int = 12,
    ): Gen<List<T>> =
        object : Gen<List<T>> {
            override fun generate(
                random: Random,
                size: Int,
            ): List<T> {
                val count = random.nextInt(0, minOf(maxSize, size) + 1)
                return List(count) { element.generate(random, size) }
            }

            override fun shrink(value: List<T>): List<List<T>> {
                if (value.isEmpty()) return emptyList()
                val candidates = mutableListOf<List<T>>(emptyList())
                candidates += value.take(value.size / 2)
                for (index in value.indices) {
                    candidates += value.filterIndexed { i, _ -> i != index }
                }
                for (index in value.indices) {
                    for (smaller in element.shrink(value[index])) {
                        candidates += value.mapIndexed { i, item -> if (i == index) smaller else item }
                    }
                }
                return candidates.distinct().filter { it != value }
            }
        }

    public fun <A, B> pair(
        first: Gen<A>,
        second: Gen<B>,
    ): Gen<Pair<A, B>> =
        object : Gen<Pair<A, B>> {
            override fun generate(
                random: Random,
                size: Int,
            ): Pair<A, B> = first.generate(random, size) to second.generate(random, size)

            override fun shrink(value: Pair<A, B>): List<Pair<A, B>> =
                first.shrink(value.first).map { it to value.second } +
                    second.shrink(value.second).map { value.first to it }
        }

    public fun <T> oneOf(options: List<T>): Gen<T> {
        require(options.isNotEmpty()) { "oneOf needs at least one option" }
        return object : Gen<T> {
            override fun generate(
                random: Random,
                size: Int,
            ): T = options[random.nextInt(options.size)]

            override fun shrink(value: T): List<T> = options.takeWhile { it != value }
        }
    }

    public fun <T, R> map(
        gen: Gen<T>,
        transform: (T) -> R,
    ): Gen<R> =
        object : Gen<R> {
            override fun generate(
                random: Random,
                size: Int,
            ): R = transform(gen.generate(random, size))

            override fun shrink(value: R): List<R> = emptyList()
        }

    /**
     * Runs [property] over generated inputs. A property fails by returning
     * false or throwing. On failure the counterexample is shrunk greedily:
     * the first simpler candidate that still fails becomes the new target.
     */
    public fun <T> check(
        gen: Gen<T>,
        iterations: Int = 200,
        seed: Long = 42,
        property: (T) -> Boolean,
    ): CheckResult<T> {
        require(iterations >= 1) { "iterations must be positive" }
        val random = Random(seed)
        for (iteration in 1..iterations) {
            val size = 1 + (iteration * 32 / iterations)
            val value = gen.generate(random, size)
            val failure = failureOf(value, property)
            if (failure != null) {
                var current = value
                var steps = 0
                var improved = true
                while (improved) {
                    improved = false
                    for (candidate in gen.shrink(current)) {
                        if (failureOf(candidate, property) != null) {
                            current = candidate
                            steps++
                            improved = true
                            break
                        }
                    }
                }
                return CheckResult(
                    passed = false,
                    iterationsRun = iteration,
                    seed = seed,
                    counterexample = current,
                    shrinkSteps = steps,
                    failureMessage = failureOf(current, property) ?: failure,
                )
            }
        }
        return CheckResult(true, iterations, seed, null, 0)
    }

    private fun <T> failureOf(
        value: T,
        property: (T) -> Boolean,
    ): String? =
        try {
            if (property(value)) null else "property returned false"
        } catch (error: Exception) {
            error.message ?: error::class.simpleName ?: "exception"
        }
}
