package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave 5 end to end: one Rotlang game using network, animation, UI,
 * structured coroutines, asset streaming and typed results through the
 * host API, plus headless simulation/replay/fuzz over the same script.
 */
public class GameWave5ScriptTest {
    private val gameScript =
        """
        var playerId = -1
        var phase = ""
        var messages = 0
        var spriteNow = ""
        var uiClicks = 0
        var taskId = 0
        var assetReady = false

        fun sequence(ctx) {
            if (ctx.step == 0) {
                phase = phase + "a"
                return {waitTicks: 5}
            }
            if (ctx.step == 1) {
                phase = phase + "b"
                return {emit: "dashed", value: 1}
            }
            phase = phase + "c"
            return {done: true, value: 42}
        }

        fun startGame() {
            val hosted = netHost("lobby", "ana", 4, 60)
            if (!hosted.ok) { phase = phase + "!" }
            netAddPeer("bob")
            netRpcDeclare("chat", ["String"], "any", "reliable")
            netRpcCall(2, "chat", ["hola"])
            netReplicateDeclare("player", "hp", "Float", "onChange", 1, "host", false)
            assetConfigure(1000, 100000)
            assetDeclare("atlas", "texture", 300, [], "level1", "")
            assetRequest("atlas", 0)
            animClipFrames("walk", ["w0", "w1", "w2", "w3"], 4.0, "loop")
            playerId = spawnEntity("player", 100.0, 100.0, 24.0, 24.0)
            animPlay(playerId, "walk", 0.0, 1.0)
            netReplicateSet("player", playerId, "hp", 80.0)
            uiViewport(800.0, 600.0)
            uiRoot({
                id: "root", kind: "column", padding: 16.0, gap: 8.0,
                children: [
                    {id: "title", kind: "text", text: "LOBBY"},
                    {id: "play", kind: "button", text: "Play", width: 200.0, height: 48.0}
                ]
            })
            val launched = taskLaunch("sequence", "seq", playerId, "", 0, 0)
            taskId = launched.value
        }

        fun onTick(dt: Float) {
            messages = messages + listLen(netPoll())
            spriteNow = animPoseValue(playerId, "sprite")
            assetReady = assetLoaded("atlas")
            for (event in uiEvents()) {
                if (event.type == "click") { uiClicks = uiClicks + 1 }
            }
            uiDraw(20)
            drawText(20.0, 20.0, "phase " + phase, 16.0, "#ffffff", 10)
        }
        """.trimIndent()

    private fun newGame(seed: Long = 42L): Pair<RotGameHost, ScriptModule> {
        val host = RotGameHost(seed)
        val registry = HostRegistry()
        RotlangStdlib.registerAll(registry, randomSeed = seed)
        val docs = host.registerInto(registry)
        assertTrue(docs.size >= 230, "expected mature host API, got ${docs.size}")
        val categories = docs.map { it.category }.toSet()
        for (category in listOf("net", "anim", "ui", "task", "asset", "result")) {
            assertTrue(category in categories, "missing host category $category")
        }
        val module = ScriptModule(registry)
        host.bindScript(module)
        when (val loaded = module.load(gameScript)) {
            is LoadResult.Ok -> Unit
            is LoadResult.CompileFailed ->
                error("wave5 script failed: ${loaded.errors.map { it.message }}")
            is LoadResult.RuntimeFailed -> error("wave5 init failed: ${loaded.error.message}")
        }
        return host to module
    }

    private fun call(
        module: ScriptModule,
        name: String,
        vararg args: RotValue,
    ): RotValue =
        when (val result = module.call(name, args.toList())) {
            is VmResult.Ok -> result.value
            is VmResult.Err -> error("call $name failed: ${result.error.message}")
        }

    @Test
    public fun scriptDrivesEveryWave5Subsystem() {
        val (host, module) = newGame()
        call(module, "startGame")
        assertEquals(NetRole.HOST, host.net.role)
        assertEquals(2, host.net.peers().size)
        repeat(30) {
            host.beginTick(1.0 / 60.0)
            call(module, "onTick", RotValue.FloatValue(1.0 / 60.0))
        }
        assertEquals(RotValue.StringValue("abc"), module.global("phase"))
        assertEquals(RotValue.IntValue(1), module.global("messages"))
        assertEquals(RotValue.BoolValue(true), module.global("assetReady"))
        val sprite = (module.global("spriteNow") as RotValue.StringValue).value
        assertTrue(sprite.startsWith("w"), "unexpected sprite $sprite")
        assertEquals(
            RotValue.FloatValue(80.0),
            host.net.replicatedValue("player", 1, "hp"),
        )
        val taskId = (module.global("taskId") as RotValue.IntValue).value
        assertEquals(TaskState.COMPLETED, host.tasks.task(taskId)?.state)
        assertEquals(RotValue.IntValue(42), host.tasks.result(taskId).valueOrNull())
        assertTrue(host.events.emitCount("dashed") == 1L)
        assertTrue(host.render.commands().any { it is DrawCommand.Text && it.text == "Play" })

        // UI click flows back into the script on the next tick.
        val play = host.ui.rect("play") ?: error("no play button")
        host.ui.pointer(play.centerX, play.centerY, "down", host.clock.tick)
        host.ui.pointer(play.centerX, play.centerY, "up", host.clock.tick)
        host.beginTick(1.0 / 60.0)
        call(module, "onTick", RotValue.FloatValue(1.0 / 60.0))
        assertEquals(RotValue.IntValue(1), module.global("uiClicks"))
    }

    @Test
    public fun snapshotRestoreCoversWave5State() {
        val (host, module) = newGame()
        call(module, "startGame")
        repeat(10) {
            host.beginTick(1.0 / 60.0)
            call(module, "onTick", RotValue.FloatValue(1.0 / 60.0))
        }
        val snapshot = host.snapshot()
        val hashAtSnapshot = host.stateHash()
        repeat(10) {
            host.beginTick(1.0 / 60.0)
            call(module, "onTick", RotValue.FloatValue(1.0 / 60.0))
        }
        assertTrue(host.stateHash() != hashAtSnapshot)
        host.restore(snapshot)
        assertEquals(hashAtSnapshot, host.stateHash())
        assertEquals(NetRole.HOST, host.net.role)
        assertTrue(host.assets.isLoaded("atlas"))
        assertTrue(host.ui.node("play") != null)
    }

    @Test
    public fun simulationAssertionsReplayAndFuzz() {
        val report =
            GameSimulation.run(
                gameScript,
                SimConfig(
                    seed = 42,
                    ticks = 120,
                    assertions =
                        listOf(
                            SimAssertion.Eventually("sequence completes") { context ->
                                context.global("phase") == RotValue.StringValue("abc")
                            },
                            SimAssertion.Always("one player") { context ->
                                context.entityCount("player") == 1
                            },
                            SimAssertion.AtEnd("asset streamed") { context ->
                                context.host.assets.isLoaded("atlas")
                            },
                            SimAssertion.AtEnd("rpc delivered") { context ->
                                context.global("messages") == RotValue.IntValue(1)
                            },
                        ),
                ),
            )
        assertTrue(report.passed, report.render())

        val replayed = GameSimulation.replay(gameScript, report.inputLog)
        assertTrue(replayed.passed, replayed.render())
        assertEquals(report.finalHash, replayed.finalHash)

        val decoded = InputLog.decode(report.inputLog.encode())
        assertEquals(report.inputLog.seed, decoded?.seed)
        assertEquals(report.finalHash, decoded?.expectedHash)

        val fuzzed =
            GameSimulation.fuzz(
                gameScript,
                seed = 123,
                ticks = 180,
                invariants =
                    listOf(
                        SimAssertion.Always("world stays sane") { context ->
                            context.entityCount() <= 4 && context.host.tasks.activeCount() <= 4
                        },
                    ),
            )
        assertTrue(fuzzed.passed, fuzzed.render())
        val fuzzReplay = GameSimulation.replay(gameScript, fuzzed.inputLog)
        assertEquals(fuzzed.finalHash, fuzzReplay.finalHash)
    }

    @Test
    public fun propertyRunAcrossSeedsIsDeterministic() {
        val reports =
            GameSimulation.forAllSeeds(
                gameScript,
                seeds = 1L..5L,
                ticks = 90,
                assertions =
                    listOf(
                        SimAssertion.AtEnd("phase done") { context ->
                            context.global("phase") == RotValue.StringValue("abc")
                        },
                    ),
            )
        assertTrue(reports.all { it.passed }, reports.joinToString("\n") { it.render() })
        val again =
            GameSimulation.forAllSeeds(gameScript, seeds = 1L..5L, ticks = 90)
        assertEquals(reports.map { it.finalHash }, again.map { it.finalHash })
    }
}
