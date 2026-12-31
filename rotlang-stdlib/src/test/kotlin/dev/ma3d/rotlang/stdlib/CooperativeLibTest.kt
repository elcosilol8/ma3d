package dev.ma3d.rotlang.stdlib

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class CooperativeLibTest {
    @Test
    public fun delayAndVirtualClock() {
        val scheduler = CoopScheduler()
        val events = mutableListOf<String>()
        scheduler.launch {
            events += "a-start"
            delay(100)
            events += "a-end@$nowMillis"
        }
        scheduler.launch {
            delay(50)
            events += "b@$nowMillis"
        }
        val report = scheduler.runUntilIdle()
        assertEquals(listOf("a-start", "b@50", "a-end@100"), events)
        assertEquals(100L, report.nowMillis)
        assertEquals(0, report.pendingTasks)
        assertTrue(!report.deadlocked)
    }

    @Test
    public fun advanceByTicksPartially() {
        val scheduler = CoopScheduler()
        var ticks = 0
        scheduler.launch {
            repeat(10) {
                delay(16)
                ticks++
            }
        }
        scheduler.advanceBy(50)
        assertEquals(3, ticks)
        assertEquals(50L, scheduler.nowMillis)
        scheduler.advanceBy(200)
        assertEquals(10, ticks)
    }

    @Test
    public fun channelProducerConsumer() {
        val scheduler = CoopScheduler()
        val received = mutableListOf<Int>()
        scheduler.launch {
            val channel = channel<Int>(capacity = 2)
            launch {
                for (value in 1..5) channel.send(value)
                channel.close()
            }
            while (true) {
                try {
                    received += channel.receive()
                } catch (closed: IllegalStateException) {
                    break
                }
            }
        }
        scheduler.runUntilIdle()
        assertEquals(listOf(1, 2, 3, 4, 5), received)
    }

    @Test
    public fun rendezvousChannelBlocksSender() {
        val scheduler = CoopScheduler()
        val channel = scheduler.channel<String>(capacity = 0)
        assertTrue(!channel.trySend("x"))
        val sent =
            scheduler.launch {
                channel.send("hello")
                "sent"
            }
        scheduler.advanceBy(0)
        assertTrue(!sent.isDone)
        assertEquals("hello", channel.tryReceive())
        scheduler.runUntilIdle()
        assertEquals("sent", sent.valueOrNull())
    }

    @Test
    public fun futureAwaitAndFailure() {
        val scheduler = CoopScheduler()
        val future = scheduler.future<Int>()
        val waiter = scheduler.launch { future.await() * 2 }
        scheduler.advanceBy(0)
        assertTrue(!waiter.isDone)
        future.complete(21)
        scheduler.runUntilIdle()
        assertEquals(42, waiter.valueOrNull())

        val failing = scheduler.launch<Int> { throw IllegalStateException("boom") }
        scheduler.runUntilIdle()
        assertTrue(failing.isFailed)
        assertEquals("boom", failing.errorOrNull()?.message)
    }

    @Test
    public fun mutexSerializesCriticalSections() {
        val scheduler = CoopScheduler()
        val log = mutableListOf<String>()
        scheduler.launch {
            val mutex = mutex()
            val jobs =
                (1..3).map { id ->
                    launch {
                        mutex.withLock {
                            log += "enter$id"
                            delay(10)
                            log += "exit$id"
                        }
                    }
                }
            jobs.forEach { it.await() }
        }
        scheduler.runUntilIdle()
        assertEquals(
            listOf("enter1", "exit1", "enter2", "exit2", "enter3", "exit3"),
            log,
        )
    }

    @Test
    public fun semaphoreLimitsConcurrency() {
        val scheduler = CoopScheduler()
        var concurrent = 0
        var peak = 0
        scheduler.launch {
            val semaphore = semaphore(2)
            val jobs =
                (1..5).map {
                    launch {
                        semaphore.acquire()
                        concurrent++
                        peak = maxOf(peak, concurrent)
                        delay(10)
                        concurrent--
                        semaphore.release()
                    }
                }
            jobs.forEach { it.await() }
        }
        scheduler.runUntilIdle()
        assertEquals(2, peak)
    }

    @Test
    public fun deadlockIsReported() {
        val scheduler = CoopScheduler()
        scheduler.launch {
            val channel = channel<Int>()
            channel.receive()
        }
        val report = scheduler.runUntilIdle()
        assertTrue(report.deadlocked)
        assertEquals(1, report.pendingTasks)
    }

    @Test
    public fun actorProcessesSequentiallyAndAsks() {
        val scheduler = CoopScheduler()

        var total = 0
        val actor =
            scheduler.actor<CoopCounterMessage> { message ->
                when (message) {
                    is CoopCounterMessage.Add -> total += message.amount
                    is CoopCounterMessage.Get -> message.reply.complete(total)
                }
            }
        val result =
            scheduler.launch {
                actor.tell(CoopCounterMessage.Add(5))
                actor.tell(CoopCounterMessage.Add(7))
                actor.ask { reply -> CoopCounterMessage.Get(reply) }
            }
        scheduler.runUntilIdle()
        assertEquals(12, result.valueOrNull())
        actor.stop()
        scheduler.runUntilIdle()
        assertTrue(!actor.isAlive)
    }

    @Test
    public fun retryWithBackoffOnVirtualClock() {
        val scheduler = CoopScheduler()
        var attempts = 0
        val result =
            scheduler.launch {
                retry(RetryPolicy(maxAttempts = 4, initialDelayMillis = 100, multiplier = 2.0)) {
                    attempts++
                    if (attempts < 3) throw IllegalStateException("flaky")
                    "ok"
                }
            }
        scheduler.runUntilIdle()
        assertEquals("ok", result.valueOrNull())
        assertEquals(3, attempts)
        assertEquals(300L, scheduler.nowMillis)

        val exhausted =
            scheduler.launch {
                retry(RetryPolicy(maxAttempts = 2, initialDelayMillis = 10)) {
                    throw IllegalStateException("always")
                }
            }
        scheduler.runUntilIdle()
        assertTrue(exhausted.isFailed)
    }

    @Test
    public fun tokenBucketRefillsWithVirtualTime() {
        val scheduler = CoopScheduler()
        val bucket = CoopTokenBucket(scheduler, capacity = 2.0, refillPerSecond = 1.0)
        assertTrue(bucket.tryAcquire())
        assertTrue(bucket.tryAcquire())
        assertTrue(!bucket.tryAcquire())
        assertEquals(1000L, bucket.millisUntilAvailable())
        scheduler.advanceBy(500)
        assertTrue(!bucket.tryAcquire())
        scheduler.advanceBy(500)
        assertTrue(bucket.tryAcquire())
    }

    @Test
    public fun circuitBreakerOpensAndRecovers() {
        val scheduler = CoopScheduler()
        val breaker = CoopCircuitBreaker(scheduler, failureThreshold = 2, resetMillis = 1000)
        assertEquals(CircuitState.CLOSED, breaker.state)
        assertFailsWith<IllegalStateException> {
            breaker.call<Unit> { throw IllegalStateException("down") }
        }
        assertFailsWith<IllegalStateException> {
            breaker.call<Unit> { throw IllegalStateException("down") }
        }
        assertEquals(CircuitState.OPEN, breaker.state)
        assertFailsWith<CircuitOpenException> { breaker.call { "never" } }
        scheduler.advanceBy(1000)
        assertEquals(CircuitState.HALF_OPEN, breaker.state)
        assertEquals("back", breaker.call { "back" })
        assertEquals(CircuitState.CLOSED, breaker.state)
    }

    @Test
    public fun propertyCheckPassesAndShrinks() {
        val passing =
            RotPropCheck.check(RotPropCheck.listOf(RotPropCheck.intIn(0..100))) { list ->
                list.sorted() == list.sorted().sorted()
            }
        assertTrue(passing.passed)
        assertEquals(200, passing.iterationsRun)

        val failing = RotPropCheck.check(RotPropCheck.intIn(0..1000), seed = 1) { value -> value < 10 }
        assertTrue(!failing.passed)
        assertEquals(10, failing.counterexample)
        assertTrue(failing.render("small").startsWith("FAIL small"))

        val listFailing =
            RotPropCheck.check(
                RotPropCheck.listOf(RotPropCheck.intIn(0..50)),
                seed = 5,
            ) { list -> list.sum() < 20 }
        assertTrue(!listFailing.passed)
        val counterexample = listFailing.counterexample!!
        assertTrue(counterexample.sum() >= 20)
        // Minimal-ish: removing any element or shrinking breaks the failure.
        assertTrue(counterexample.size <= 3, "counterexample=$counterexample")
    }

    @Test
    public fun propertyCheckIsDeterministicPerSeed() {
        val first = RotPropCheck.check(RotPropCheck.stringOf(), seed = 99) { it.length < 3 }
        val second = RotPropCheck.check(RotPropCheck.stringOf(), seed = 99) { it.length < 3 }
        assertEquals(first.counterexample, second.counterexample)
        assertEquals(3, first.counterexample!!.length)
    }
}

public sealed interface CoopCounterMessage {
    public data class Add(
        public val amount: Int,
    ) : CoopCounterMessage

    public data class Get(
        public val reply: CoopFuture<Int>,
    ) : CoopCounterMessage
}
