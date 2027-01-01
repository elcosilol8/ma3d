package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.RotResult
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Structured coroutines (deterministic scheduler) and asset streaming. */
public class GameTasksAssetsTest {
    /** Script step functions simulated in Kotlin for scheduler tests. */
    private fun tasksWithScript(script: Map<String, (Map<String, RotValue>) -> RotValue>): GameTasks {
        val tasks = GameTasks()
        tasks.invoker = { name, args ->
            val context = (args[0] as RotValue.MapValue).entries
            val fn = script[name]
            if (fn == null) {
                dev.ma3d.rotlang.rotErr("host.script_error", "unknown $name")
            } else {
                dev.ma3d.rotlang.rotOk(fn(context))
            }
        }
        return tasks
    }

    private fun suspension(vararg entries: Pair<String, RotValue>): RotValue = RotValue.MapValue(linkedMapOf(*entries))

    @Test
    public fun waitTicksAndCompletionValue() {
        val tasks =
            tasksWithScript(
                mapOf(
                    "dash" to { context ->
                        val step = (context["step"] as RotValue.IntValue).value
                        if (step == 0L) {
                            suspension("waitTicks" to RotValue.IntValue(10))
                        } else {
                            suspension(
                                "done" to RotValue.BoolValue(true),
                                "value" to RotValue.StringValue("dashed"),
                            )
                        }
                    },
                ),
            )
        val id = (tasks.launch("dash") as RotResult.Ok).value
        tasks.advance(1, 1.0 / 60.0)
        assertEquals(TaskState.WAITING, tasks.task(id)?.state)
        tasks.advance(5, 1.0 / 60.0)
        assertEquals(TaskState.WAITING, tasks.task(id)?.state)
        tasks.advance(11, 1.0 / 60.0)
        assertEquals(TaskState.COMPLETED, tasks.task(id)?.state)
        assertEquals(RotValue.StringValue("dashed"), tasks.result(id).valueOrNull())
    }

    @Test
    public fun waitEventAndEmitWakeOtherTasks() {
        val tasks =
            tasksWithScript(
                mapOf(
                    "waiter" to { context ->
                        val step = (context["step"] as RotValue.IntValue).value
                        if (step == 0L) {
                            suspension("waitEvent" to RotValue.StringValue("bossEnraged"))
                        } else {
                            suspension(
                                "done" to RotValue.BoolValue(true),
                                "value" to (context["wake"] ?: RotValue.NullValue),
                            )
                        }
                    },
                ),
            )
        val id = (tasks.launch("waiter") as RotResult.Ok).value
        tasks.advance(1, 0.0)
        assertEquals(0, tasks.notifyEvent("other"))
        assertEquals(1, tasks.notifyEvent("bossEnraged", RotValue.IntValue(3)))
        tasks.advance(2, 0.0)
        assertEquals(RotValue.IntValue(3), tasks.result(id).valueOrNull())
    }

    @Test
    public fun structuredChildrenCancelWithParentAndJoin() {
        val tasks =
            tasksWithScript(
                mapOf(
                    "parent" to { context ->
                        val step = (context["step"] as RotValue.IntValue).value
                        if (step == 0L) {
                            suspension("waitTicks" to RotValue.IntValue(100))
                        } else {
                            suspension("done" to RotValue.BoolValue(true))
                        }
                    },
                    "child" to { suspension("waitTicks" to RotValue.IntValue(100)) },
                    "joiner" to { context ->
                        val step = (context["step"] as RotValue.IntValue).value
                        if (step == 0L) {
                            suspension("waitTask" to RotValue.IntValue(1))
                        } else {
                            suspension(
                                "done" to RotValue.BoolValue(true),
                                "value" to (context["wake"] ?: RotValue.NullValue),
                            )
                        }
                    },
                ),
            )
        val parent = (tasks.launch("parent") as RotResult.Ok).value
        val child = (tasks.launch("child", parentId = parent) as RotResult.Ok).value
        val joiner = (tasks.launch("joiner") as RotResult.Ok).value
        tasks.advance(1, 0.0)
        assertEquals(2, tasks.cancel(parent))
        assertEquals(TaskState.CANCELLED, tasks.task(child)?.state)
        assertEquals(TaskCancelReason.PARENT_CANCELLED, tasks.task(child)?.cancelReason)
        tasks.advance(2, 0.0)
        assertEquals(TaskState.COMPLETED, tasks.task(joiner)?.state)
        val wake = tasks.result(joiner).valueOrNull() as RotValue.MapValue
        assertEquals(RotValue.BoolValue(false), wake.entries["ok"])
    }

    @Test
    public fun entityAndSceneBindingAutoCancel() {
        val tasks =
            tasksWithScript(
                mapOf("loop" to { suspension("waitTicks" to RotValue.IntValue(1000)) }),
            )
        val byEntity = (tasks.launch("loop", entityId = 42) as RotResult.Ok).value
        val byScene = (tasks.launch("loop", scene = "menu") as RotResult.Ok).value
        val free = (tasks.launch("loop") as RotResult.Ok).value
        tasks.advance(1, 0.0)
        assertEquals(1, tasks.cancelForEntity(42))
        assertEquals(TaskCancelReason.ENTITY_DESPAWNED, tasks.task(byEntity)?.cancelReason)
        assertEquals(1, tasks.cancelForScene("menu"))
        assertEquals(TaskState.CANCELLED, tasks.task(byScene)?.state)
        assertEquals(TaskState.WAITING, tasks.task(free)?.state)
        assertEquals(1, tasks.activeCount())
    }

    @Test
    public fun failureTimeoutAndBudgetAreTyped() {
        val tasks =
            tasksWithScript(
                mapOf(
                    "boom" to {
                        suspension(
                            "fail" to RotValue.StringValue("no target"),
                            "code" to RotValue.StringValue("ai.no_target"),
                        )
                    },
                    "spin" to { suspension("yield" to RotValue.BoolValue(true)) },
                ),
            )
        val boom = (tasks.launch("boom") as RotResult.Ok).value
        val timed = (tasks.launch("spin", timeoutTicks = 5) as RotResult.Ok).value
        tasks.advance(1, 0.0)
        assertEquals(TaskState.FAILED, tasks.task(boom)?.state)
        assertEquals("ai.no_target", tasks.result(boom).errorOrNull()?.code)
        for (tick in 2L..6L) tasks.advance(tick, 0.0)
        assertEquals(TaskState.CANCELLED, tasks.task(timed)?.state)
        assertEquals(TaskCancelReason.TIMEOUT, tasks.task(timed)?.cancelReason)

        val budgeted = GameTasks()
        budgeted.stepBudgetPerTick = 3
        repeat(10) {
            budgeted.launchJob("job$it") { RotValue.NullValue }
        }
        val report = budgeted.advance(1, 0.0)
        assertEquals(3, report.stepsRun)
        assertEquals(7, report.deferred)
    }

    @Test
    public fun kotlinJobsShareTheScheduler() {
        val tasks = GameTasks()
        var steps = 0
        val id =
            (
                tasks.launchJob("ecs-system") {
                    steps++
                    if (steps < 3) {
                        suspension("yield" to RotValue.BoolValue(true))
                    } else {
                        suspension("done" to RotValue.BoolValue(true), "value" to RotValue.IntValue(steps.toLong()))
                    }
                } as RotResult.Ok
            ).value
        for (tick in 1L..5L) tasks.advance(tick, 0.0)
        assertEquals(TaskState.COMPLETED, tasks.task(id)?.state)
        assertEquals(RotValue.IntValue(3), tasks.result(id).valueOrNull())
    }

    // -- Assets -----------------------------------------------------------

    private fun catalog(): GameAssets {
        val assets = GameAssets()
        assets.configure(bytesPerTick = 100, cacheBudgetBytes = 10_000)
        assets.declare(AssetDecl("atlas", AssetKind.TEXTURE, 300, bundle = "level1"))
        assets.declare(
            AssetDecl("hero", AssetKind.SPRITE, 200, dependencies = listOf("atlas"), bundle = "level1"),
        )
        assets.declare(AssetDecl("theme", AssetKind.MUSIC, 500, bundle = "level1"))
        return assets
    }

    @Test
    public fun dependenciesStreamFirstUnderBudget() {
        val assets = catalog()
        val closure = assets.request("hero")
        assertEquals(listOf("atlas", "hero"), (closure as RotResult.Ok).value)
        var report = assets.pump(1)
        assertEquals(100L, report.bytesStreamed)
        assertEquals(AssetState.LOADING, assets.state("atlas"))
        assertEquals(AssetState.QUEUED, assets.state("hero"))
        assets.pump(2)
        report = assets.pump(3)
        assertEquals(listOf("atlas"), report.completed)
        assets.pump(4)
        report = assets.pump(5)
        assertEquals(listOf("hero"), report.completed)
        assertTrue(assets.isLoaded("hero"))
        assertTrue(assets.progress().isComplete)
        assertEquals(1.0, assets.progress().fraction, 1e-9)
    }

    @Test
    public fun priorityOrdersTheQueueAndBundlesLoad() {
        val assets = catalog()
        assets.request("theme", priority = 1)
        assets.request("atlas", priority = 10)
        val report = assets.pump(1)
        assertEquals(AssetState.LOADING, assets.state("atlas"))
        assertEquals(AssetState.QUEUED, assets.state("theme"))
        assertEquals(100L, report.bytesStreamed)

        val bundled = catalog()
        assertTrue(bundled.requestBundle("level1") is RotResult.Ok)
        assertTrue(bundled.requestBundle("nope") is RotResult.Err)
        for (tick in 1L..20L) bundled.pump(tick)
        assertTrue(bundled.progress().isComplete)
        assertEquals(3, bundled.progress().loaded)
    }

    @Test
    public fun cyclesMissingDepsAndChecksumFailuresAreTyped() {
        val assets = GameAssets()
        assets.declare(AssetDecl("a", AssetKind.DATA, 10, dependencies = listOf("b")))
        val cycle = assets.declare(AssetDecl("b", AssetKind.DATA, 10, dependencies = listOf("a")))
        assertEquals("asset.dependency_cycle", (cycle as RotResult.Err).error.code)

        val missing = GameAssets()
        missing.declare(AssetDecl("level", AssetKind.SCENE, 10, dependencies = listOf("ghost")))
        val request = missing.request("level")
        assertEquals("asset.missing_dependency", (request as RotResult.Err).error.code)

        val checked = GameAssets()
        checked.configure(bytesPerTick = 1000)
        checked.declare(AssetDecl("save", AssetKind.DATA, 10, checksum = "expected"))
        checked.loader = { dev.ma3d.rotlang.rotOk("different") }
        checked.request("save")
        val report = checked.pump(1)
        assertEquals(listOf("save"), report.failed)
        assertEquals("asset.checksum_mismatch", checked.asset("save")?.error?.code)
    }

    @Test
    public fun cacheEvictsLruButRespectsPins() {
        val assets = GameAssets()
        assets.configure(bytesPerTick = 10_000, cacheBudgetBytes = 250)
        assets.declare(AssetDecl("a", AssetKind.TEXTURE, 100))
        assets.declare(AssetDecl("b", AssetKind.TEXTURE, 100))
        assets.declare(AssetDecl("c", AssetKind.TEXTURE, 100))
        assets.request("a")
        assets.pump(1)
        assets.acquire("a")
        assets.request("b")
        assets.pump(2)
        assets.request("c")
        val report = assets.pump(3)
        // a is pinned, so b (LRU unpinned) evicts to fit c.
        assertEquals(listOf("b"), report.evicted)
        assertTrue(assets.isLoaded("a"))
        assertFalse(assets.isLoaded("b"))
        assertTrue(assets.isLoaded("c"))
        assertFalse(assets.evict("a"))
        assets.release("a")
        assertTrue(assets.evict("a"))
    }

    @Test
    public fun hotReloadInvalidationRestreams() {
        val assets = catalog()
        assets.request("atlas")
        for (tick in 1L..3L) assets.pump(tick)
        assertTrue(assets.isLoaded("atlas"))
        val invalidated = assets.invalidate("atlas")
        assertEquals(2, (invalidated as RotResult.Ok).value.version)
        assertEquals(AssetState.QUEUED, assets.state("atlas"))
        for (tick in 4L..6L) assets.pump(tick)
        assertTrue(assets.isLoaded("atlas"))
        assertEquals(2, assets.asset("atlas")?.version)
    }
}
