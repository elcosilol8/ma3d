package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Native structured concurrency: `suspend fun`, suspend lambdas, the
 * deterministic tick scheduler, channels, cancellation and typed results.
 */
class SuspendCoroutinesTest {
    private fun load(source: String): ScriptModule {
        val module = ScriptModule(HostRegistry())
        val result = module.load(source)
        if (result !is LoadResult.Ok) fail("load failed: $result\nsource:\n$source")
        return module
    }

    private fun loadFails(source: String): List<ScriptError> {
        val module = ScriptModule(HostRegistry())
        return when (val result = module.load(source)) {
            is LoadResult.CompileFailed -> result.errors
            else -> fail("expected compile failure, got $result\nsource:\n$source")
        }
    }

    private fun int(value: Long): RotValue = RotValue.IntValue(value)

    private fun str(value: String): RotValue = RotValue.StringValue(value)

    private fun log(module: ScriptModule): List<String> = module.output

    @Test
    fun `suspend fun with delayTicks runs on scheduler ticks`() {
        val module =
            load(
                """
                var log: List<String> = []
                suspend fun patrol(id: Int) {
                    log = log + ["start" + str(id)]
                    delayTicks(2)
                    log = log + ["mid" + str(id)]
                    delayTicks(1)
                    log = log + ["end" + str(id)]
                }
                fun main() {
                    launch { patrol(1) }
                    launch { patrol(2) }
                }
                """.trimIndent(),
            )
        assertTrue(module.call("main") is VmResult.Ok)
        val scheduler = module.coroutines!!
        scheduler.advance(0)
        assertEquals(
            listOf("start1", "start2"),
            (module.global("log") as RotValue.ListValue).values.map { (it as RotValue.StringValue).value },
        )
        scheduler.advance(1)
        assertEquals(2, (module.global("log") as RotValue.ListValue).values.size)
        scheduler.advance(1)
        scheduler.advance(1)
        assertEquals(
            listOf("start1", "start2", "mid1", "mid2", "end1", "end2"),
            (module.global("log") as RotValue.ListValue).values.map { (it as RotValue.StringValue).value },
        )
        assertEquals(0, scheduler.activeCount())
        assertEquals(3L, scheduler.tick)
    }

    @Test
    fun `async await returns value and joinAll preserves order`() {
        val module =
            load(
                """
                suspend fun compute(n: Int): Int {
                    delayTicks(n)
                    return n * 10
                }
                var answer = 0
                var joined: List<Any> = []
                suspend fun main() {
                    val a = async { compute(3) }
                    val b = async { compute(1) }
                    answer = await(b)
                    joined = joinAll([a, b])
                }
                """.trimIndent(),
            )
        val launched = module.coroutines!!.launchFunction("main")
        assertTrue(launched is VmResult.Ok)
        val report = module.coroutines!!.runUntilIdle()
        assertEquals(0, report.activeTasks)
        assertEquals(int(10), module.global("answer"))
        assertEquals(
            RotValue.ListValue(listOf(int(30), int(10))),
            module.global("joined"),
        )
    }

    @Test
    fun `awaitResult is a typed result and await rethrows the thrown value`() {
        val module =
            load(
                """
                suspend fun boom(): Int {
                    delayTicks(1)
                    throw {kind: "GameOver", score: 7}
                }
                var caught = ""
                var okFlag = true
                var errorKind = ""
                suspend fun main() {
                    val task = async { boom() }
                    val result = awaitResult(task)
                    okFlag = result.ok
                    errorKind = result.error.kind
                    try {
                        await(task)
                    } catch (e) {
                        caught = e.kind + str(e.score)
                    }
                }
                """.trimIndent(),
            )
        module.coroutines!!.launchFunction("main")
        module.coroutines!!.runUntilIdle()
        assertEquals(RotValue.BoolValue(false), module.global("okFlag"))
        assertEquals(str("Thrown"), module.global("errorKind"))
        assertEquals(str("GameOver7"), module.global("caught"))
    }

    @Test
    fun `structured concurrency parent waits for children`() {
        val module =
            load(
                """
                var order: List<String> = []
                suspend fun child() {
                    delayTicks(3)
                    order = order + ["child"]
                }
                suspend fun parent(): String {
                    launch { child() }
                    order = order + ["parent-body"]
                    return "done"
                }
                """.trimIndent(),
            )
        val launched = module.coroutines!!.launchFunction("parent")
        val id = ((launched as VmResult.Ok).value as RotValue.IntValue).value
        module.coroutines!!.advance(0)
        assertEquals(CoroutineState.WAITING_CHILDREN, module.coroutines!!.task(id)?.state)
        assertEquals(null, module.coroutines!!.result(id))
        module.coroutines!!.runUntilIdle()
        assertEquals(CoroutineState.COMPLETED, module.coroutines!!.task(id)?.state)
        assertEquals(str("done"), (module.coroutines!!.result(id) as VmResult.Ok).value)
        assertEquals(
            listOf("parent-body", "child"),
            (module.global("order") as RotValue.ListValue).values.map { (it as RotValue.StringValue).value },
        )
    }

    @Test
    fun `failing launch child cancels siblings and fails parent`() {
        val module =
            load(
                """
                var siblingFinished = false
                suspend fun bad() {
                    delayTicks(1)
                    throw "kaput"
                }
                suspend fun sibling() {
                    delayTicks(5)
                    siblingFinished = true
                }
                suspend fun parent() {
                    launch { bad() }
                    launch { sibling() }
                    delayTicks(10)
                }
                """.trimIndent(),
            )
        val launched = module.coroutines!!.launchFunction("parent")
        val id = ((launched as VmResult.Ok).value as RotValue.IntValue).value
        module.coroutines!!.runUntilIdle()
        assertEquals(CoroutineState.FAILED, module.coroutines!!.task(id)?.state)
        assertEquals(RotValue.BoolValue(false), module.global("siblingFinished"))
        val states = module.coroutines!!.tasks().map { it.state }
        assertTrue(CoroutineState.CANCELLED in states)
    }

    @Test
    fun `supervisorLaunch failure does not fail parent`() {
        val module =
            load(
                """
                var parentDone = false
                suspend fun parent() {
                    supervisorLaunch {
                        delayTicks(1)
                        throw "ignored"
                    }
                    delayTicks(2)
                    parentDone = true
                }
                """.trimIndent(),
            )
        val launched = module.coroutines!!.launchFunction("parent")
        val id = ((launched as VmResult.Ok).value as RotValue.IntValue).value
        module.coroutines!!.runUntilIdle()
        assertEquals(CoroutineState.COMPLETED, module.coroutines!!.task(id)?.state)
        assertEquals(RotValue.BoolValue(true), module.global("parentDone"))
    }

    @Test
    fun `cancellation is recursive and catchable at suspension points`() {
        val module =
            load(
                """
                var cleaned = ""
                suspend fun inner() {
                    try {
                        delayTicks(100)
                    } catch (e) {
                        cleaned = e.kind
                        throw e
                    }
                }
                suspend fun outer() {
                    launch { inner() }
                    delayTicks(100)
                }
                """.trimIndent(),
            )
        val launched = module.coroutines!!.launchFunction("outer")
        val id = ((launched as VmResult.Ok).value as RotValue.IntValue).value
        module.coroutines!!.advance(0)
        assertTrue(module.coroutines!!.cancel(id, "scene exit"))
        module.coroutines!!.runUntilIdle()
        assertEquals(CoroutineState.CANCELLED, module.coroutines!!.task(id)?.state)
        assertEquals(str("Cancelled"), module.global("cleaned"))
        assertEquals(0, module.coroutines!!.activeCount())
    }

    @Test
    fun `cancelTask from script and taskState`() {
        val module =
            load(
                """
                var victim = 0
                var stateAfter = ""
                fun main() {
                    victim = launch {
                        delayTicks(50)
                    }
                }
                fun kill() {
                    cancelTask(victim)
                    stateAfter = taskState(victim)
                }
                """.trimIndent(),
            )
        module.call("main")
        module.coroutines!!.advance(0)
        module.call("kill")
        // Cancellation is delivered at the victim's suspension point on
        // the next scheduler step, so cleanup can run first.
        assertEquals(str("cancelling"), module.global("stateAfter"))
        module.coroutines!!.advance(0)
        assertEquals(
            CoroutineState.CANCELLED,
            module.coroutines!!.task((module.global("victim") as RotValue.IntValue).value)?.state,
        )
    }

    @Test
    fun `withTimeout returns value or null and cancels the block`() {
        val module =
            load(
                """
                var fast: Any = "unset"
                var slow: Any = "unset"
                var slowFinished = false
                suspend fun main() {
                    fast = withTimeout(5) {
                        delayTicks(2)
                        42
                    }
                    slow = withTimeout(2) {
                        delayTicks(10)
                        slowFinished = true
                        99
                    }
                }
                """.trimIndent(),
            )
        module.coroutines!!.launchFunction("main")
        module.coroutines!!.runUntilIdle()
        assertEquals(int(42), module.global("fast"))
        assertEquals(RotValue.NullValue, module.global("slow"))
        assertEquals(RotValue.BoolValue(false), module.global("slowFinished"))
    }

    @Test
    fun `coroutineScope waits for its children and propagates failure catchably`() {
        val module =
            load(
                """
                var order: List<String> = []
                var caught = ""
                suspend fun main() {
                    coroutineScope {
                        launch {
                            delayTicks(2)
                            order = order + ["a"]
                        }
                        launch {
                            delayTicks(1)
                            order = order + ["b"]
                        }
                    }
                    order = order + ["scope-done"]
                    try {
                        coroutineScope {
                            launch {
                                delayTicks(1)
                                throw "scope-fail"
                            }
                            delayTicks(5)
                        }
                    } catch (e) {
                        caught = str(e)
                    }
                }
                """.trimIndent(),
            )
        module.coroutines!!.launchFunction("main")
        module.coroutines!!.runUntilIdle()
        assertEquals(
            listOf("b", "a", "scope-done"),
            (module.global("order") as RotValue.ListValue).values.map { (it as RotValue.StringValue).value },
        )
        assertEquals(str("scope-fail"), module.global("caught"))
    }

    @Test
    fun `channels rendezvous buffer close and try operations`() {
        val module =
            load(
                """
                var received: List<Any> = []
                var tryResults: List<Any> = []
                suspend fun producer(ch: Int) {
                    send(ch, "a")
                    send(ch, "b")
                    closeChannel(ch)
                }
                suspend fun main() {
                    val ch = channel(0)
                    launch { producer(ch) }
                    received = received + [receive(ch)]
                    received = received + [receive(ch)]
                    try {
                        receive(ch)
                    } catch (e) {
                        received = received + [e.kind]
                    }
                    val buffered = channel(1)
                    tryResults = tryResults + [trySend(buffered, 1)]
                    tryResults = tryResults + [trySend(buffered, 2)]
                    val first = tryReceive(buffered)
                    tryResults = tryResults + [first.ok, first.value]
                    val empty = tryReceive(buffered)
                    tryResults = tryResults + [empty.ok, empty.error.kind]
                }
                """.trimIndent(),
            )
        module.coroutines!!.launchFunction("main")
        module.coroutines!!.runUntilIdle()
        assertEquals(
            RotValue.ListValue(listOf(str("a"), str("b"), str("ChannelClosed"))),
            module.global("received"),
        )
        assertEquals(
            RotValue.ListValue(
                listOf(
                    RotValue.BoolValue(true),
                    RotValue.BoolValue(false),
                    RotValue.BoolValue(true),
                    int(1),
                    RotValue.BoolValue(false),
                    str("ChannelEmpty"),
                ),
            ),
            module.global("tryResults"),
        )
    }

    @Test
    fun `yieldNow interleaves deterministically`() {
        val module =
            load(
                """
                var order: List<String> = []
                suspend fun worker(name: String) {
                    for (i in 1..3) {
                        order = order + [name + str(i)]
                        yieldNow()
                    }
                }
                fun main() {
                    launch { worker("a") }
                    launch { worker("b") }
                }
                """.trimIndent(),
            )
        module.call("main")
        module.coroutines!!.runUntilIdle()
        assertEquals(
            listOf("a1", "b1", "a2", "b2", "a3", "b3"),
            (module.global("order") as RotValue.ListValue).values.map { (it as RotValue.StringValue).value },
        )
    }

    @Test
    fun `suspend lambda values and suspend function types`() {
        val module =
            load(
                """
                var seen = 0
                val job: suspend () -> Unit = { delayTicks(1); seen = 1 }
                val explicit = suspend { delayTicks(1); seen = seen + 10 }
                suspend fun run(block: suspend () -> Unit) {
                    block()
                }
                suspend fun main() {
                    run(job)
                    run(explicit)
                    launch(job)
                    delayTicks(3)
                }
                """.trimIndent(),
            )
        module.coroutines!!.launchFunction("main")
        module.coroutines!!.runUntilIdle()
        // job (1) + explicit (+10) + launched job (seen = 1 again after +10? no:
        // launch runs after explicit, sets seen = 1) -> final 1.
        assertEquals(int(1), module.global("seen"))
    }

    @Test
    fun `top level launch in initializer and hot reload cancels tasks`() {
        val module =
            load(
                """
                var ticks = 0
                launch {
                    while (true) {
                        delayTicks(1)
                        ticks = ticks + 1
                    }
                }
                """.trimIndent(),
            )
        module.advanceCoroutines(3)
        assertEquals(int(3), module.global("ticks"))
        val oldScheduler = module.coroutines!!
        val reload =
            module.reloadIfChanged(
                """
                var ticks = 100
                """.trimIndent(),
            )
        assertTrue(reload is ReloadResult.Reloaded)
        assertEquals(0, oldScheduler.activeCount())
        // Hot reload preserves globals; the old coroutine is cancelled, so
        // advancing the new scheduler does not tick it further.
        assertEquals(int(3), module.global("ticks"))
        module.advanceCoroutines(5)
        assertEquals(int(3), module.global("ticks"))
    }

    @Test
    fun `checker rejects suspend calls outside suspend context`() {
        val errors =
            loadFails(
                """
                suspend fun work() { delayTicks(1) }
                fun main() { work() }
                """.trimIndent(),
            )
        assertTrue(errors.any { "suspend" in it.message }, errors.toString())
    }

    @Test
    fun `checker rejects delayTicks in plain function and lambda`() {
        val errors =
            loadFails(
                """
                fun main() { delayTicks(1) }
                """.trimIndent(),
            )
        assertTrue(errors.any { "delayTicks" in it.message }, errors.toString())
        val lambdaErrors =
            loadFails(
                """
                fun main() {
                    val f = { delayTicks(1) }
                    f()
                }
                """.trimIndent(),
            )
        assertTrue(lambdaErrors.any { "delayTicks" in it.message }, lambdaErrors.toString())
    }

    @Test
    fun `checker rejects suspend lambda in higher order builtin`() {
        val errors =
            loadFails(
                """
                suspend fun work(x: Int): Int { delayTicks(1); return x }
                fun main(): List<Any> { return map([1, 2], work) }
                """.trimIndent(),
            )
        assertTrue(errors.isNotEmpty(), "expected a checker error")
        val lambdaErrors =
            loadFails(
                """
                fun main(): List<Any> {
                    return map([1, 2], suspend { it })
                }
                """.trimIndent(),
            )
        assertTrue(
            lambdaErrors.any { "suspend lambda" in it.message },
            lambdaErrors.toString(),
        )
    }

    @Test
    fun `checker rejects suspend generator and intrinsic as value`() {
        val errors =
            loadFails(
                """
                suspend fun gen() {
                    yield 1
                }
                """.trimIndent(),
            )
        assertTrue(errors.any { "generator" in it.message }, errors.toString())
        val valueErrors =
            loadFails(
                """
                fun main(): Any { return launch }
                """.trimIndent(),
            )
        assertTrue(valueErrors.any { "cannot be used as a value" in it.message }, valueErrors.toString())
    }

    @Test
    fun `user function shadows intrinsic name`() {
        val module =
            load(
                """
                fun launch(x: Int): Int { return x * 2 }
                fun main(): Int { return launch(21) }
                """.trimIndent(),
            )
        val result = module.call("main")
        assertEquals(int(42), (result as VmResult.Ok).value)
    }

    @Test
    fun `host cannot call suspend function directly`() {
        val module =
            load(
                """
                suspend fun work() { delayTicks(1) }
                """.trimIndent(),
            )
        val result = module.call("work")
        assertTrue(result is VmResult.Err)
        assertTrue("suspend" in (result as VmResult.Err).error.message)
    }

    @Test
    fun `infinite loop in coroutine hits instruction limit not hang`() {
        val module =
            load(
                """
                suspend fun spin() {
                    while (true) { }
                }
                """.trimIndent(),
            )
        val launched = module.coroutines!!.launchFunction("spin")
        val id = ((launched as VmResult.Ok).value as RotValue.IntValue).value
        module.coroutines!!.advance(0)
        assertEquals(CoroutineState.FAILED, module.coroutines!!.task(id)?.state)
    }

    @Test
    fun `events are delivered in execution order`() {
        val events = mutableListOf<CoroutineEvent>()
        val host = HostRegistry()
        val compiled =
            Rotlang.compile(
                """
                suspend fun work() { delayTicks(1) }
                """.trimIndent(),
                host,
            )
        val module = (compiled as CompileResult.Ok).module
        val globals = ScriptGlobals(module.globals.size)
        val output = mutableListOf<String>()
        val vm = RotVm(host)
        assertTrue(vm.runInitializer(module, globals, output) is VmResult.Ok)
        val scheduler =
            CoroutineScheduler(vm, module, globals, output) { events += it }
        scheduler.launchFunction("work")
        scheduler.runUntilIdle()
        assertEquals(
            listOf("Launched", "Suspended", "Resumed", "Completed"),
            events.map { it::class.simpleName },
        )
        assertTrue(log(ScriptModule(host)).isEmpty())
    }

    @Test
    fun `formatter round trips suspend declarations`() {
        val source =
            """
            suspend fun patrol(id: Int) {
                delayTicks(2)
            }

            fun main() {
                launch {
                    patrol(1)
                }
            }
            """.trimIndent()
        val parsed = Rotlang.parse(source)
        val program = (parsed as ParseResult.Ok).program
        val formatted = AstFormatter.format(program)
        assertTrue("suspend fun patrol" in formatted, formatted)
        val reparsed = Rotlang.parse(formatted)
        assertTrue(reparsed is ParseResult.Ok, formatted)
    }
}
