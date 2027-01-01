package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult

/*
 * First-class Rotlang testing (wave 5): simulate a whole game headless
 * from its script, drive it with a scripted input timeline, assert on
 * the world (entities, events, draw list, UI, tasks, network) and get a
 * structured report. Determinism is the foundation: same seed + same
 * inputs => same state hash, so tests can assert exact hashes, record
 * an input log from a play session and replay it as a regression test,
 * and fuzz random input timelines checking invariants every tick.
 *
 * The entry points:
 * - [GameSimulation.run] one deterministic run with assertions.
 * - [GameSimulation.replay] re-run a recorded [InputLog] and compare.
 * - [GameSimulation.fuzz] seeded random inputs + invariant checks.
 * - [GameSimulation.forAllSeeds] property-style runs over many seeds.
 *
 * Script convention (the same one samples use): the script defines
 * `startGame()` (optional) and `onTick(dt)`. Assertions are Kotlin
 * lambdas receiving a [SimContext] with the live host/module, checked
 * after the run, at a tick, or on every tick.
 */

/** One tick of recorded input, replayable exactly. */
public data class InputFrameRecord(
    public val tick: Long,
    public val keysDown: List<String>,
    public val axes: Map<String, Double>,
    public val mouseX: Double,
    public val mouseY: Double,
    public val mouseButtons: List<Int>,
) {
    public fun toFrame(): GameInputFrame = GameInputFrame(keysDown.toSet(), axes, mouseX, mouseY, mouseButtons.toSet())

    public companion object {
        public fun of(
            tick: Long,
            frame: GameInputFrame,
        ): InputFrameRecord =
            InputFrameRecord(
                tick,
                frame.keysDown.sorted(),
                frame.axes.toSortedMap(),
                frame.mouseX,
                frame.mouseY,
                frame.mouseButtons.sorted(),
            )
    }
}

/** A recorded play session: seed + sparse input timeline + final hash. */
public data class InputLog(
    public val seed: Long,
    public val ticks: Long,
    public val dt: Double,
    public val frames: List<InputFrameRecord>,
    public val expectedHash: String = "",
) {
    /** Input frame at [tick] (last recorded at or before it, else none). */
    public fun frameAt(tick: Long): GameInputFrame {
        var current = GameInputFrame.NONE
        for (record in frames) {
            if (record.tick <= tick) current = record.toFrame() else break
        }
        return current
    }

    /** Compact text form for golden files / bug reports. */
    public fun encode(): String =
        buildString {
            append("ma3d-input-log v1 seed=").append(seed)
            append(" ticks=").append(ticks).append(" dt=").append(dt)
            if (expectedHash.isNotEmpty()) append(" hash=").append(expectedHash)
            append('\n')
            for (frame in frames) {
                append(frame.tick)
                if (frame.keysDown.isNotEmpty()) append(" keys=").append(frame.keysDown.joinToString(","))
                for ((axis, value) in frame.axes) append(' ').append(axis).append('=').append(value)
                if (frame.mouseButtons.isNotEmpty()) {
                    append(" mouse=").append(frame.mouseX).append(',').append(frame.mouseY)
                    append(':').append(frame.mouseButtons.joinToString(","))
                }
                append('\n')
            }
        }

    public companion object {
        /** Parses [encode] output; null when malformed. */
        public fun decode(text: String): InputLog? {
            val lines = text.lines().filter { it.isNotBlank() }
            if (lines.isEmpty()) return null
            val header = lines.first()
            if (!header.startsWith("ma3d-input-log v1")) return null

            fun field(name: String): String? = header.split(' ').firstOrNull { it.startsWith("$name=") }?.substringAfter('=')
            val seed = field("seed")?.toLongOrNull() ?: return null
            val ticks = field("ticks")?.toLongOrNull() ?: return null
            val dt = field("dt")?.toDoubleOrNull() ?: return null
            val frames = mutableListOf<InputFrameRecord>()
            for (line in lines.drop(1)) {
                val parts = line.split(' ')
                val tick = parts.firstOrNull()?.toLongOrNull() ?: return null
                var keys = emptyList<String>()
                val axes = mutableMapOf<String, Double>()
                var mouseX = 0.0
                var mouseY = 0.0
                var buttons = emptyList<Int>()
                for (part in parts.drop(1)) {
                    when {
                        part.startsWith("keys=") ->
                            keys = part.removePrefix("keys=").split(',').filter { it.isNotEmpty() }
                        part.startsWith("mouse=") -> {
                            val spec = part.removePrefix("mouse=")
                            val coords = spec.substringBefore(':').split(',')
                            mouseX = coords.getOrNull(0)?.toDoubleOrNull() ?: 0.0
                            mouseY = coords.getOrNull(1)?.toDoubleOrNull() ?: 0.0
                            buttons =
                                spec
                                    .substringAfter(':', "")
                                    .split(',')
                                    .mapNotNull { it.toIntOrNull() }
                        }
                        part.contains('=') -> {
                            val axis = part.substringBefore('=')
                            val value = part.substringAfter('=').toDoubleOrNull() ?: return null
                            axes[axis] = value
                        }
                    }
                }
                frames += InputFrameRecord(tick, keys, axes, mouseX, mouseY, buttons)
            }
            return InputLog(seed, ticks, dt, frames, field("hash") ?: "")
        }
    }
}

/** Live view handed to assertion lambdas. */
public class SimContext internal constructor(
    public val host: RotGameHost,
    public val module: ScriptModule,
    public val tick: Long,
) {
    /** Calls a script function, returning its value or null on error. */
    public fun call(
        name: String,
        vararg args: RotValue,
    ): RotValue? =
        when (val result = module.call(name, args.toList())) {
            is VmResult.Ok -> result.value
            is VmResult.Err -> null
        }

    public fun global(name: String): RotValue? = module.global(name)

    public fun entityCount(kind: String? = null): Int = host.entities.count(kind)

    public fun hasEntityKind(kind: String): Boolean = host.entities.count(kind) > 0

    public fun eventEmitted(name: String): Boolean = host.events.emitCount(name) > 0

    public fun drawContainsText(fragment: String): Boolean = host.render.commands().any { it is DrawCommand.Text && fragment in it.text }

    public fun drawCommandCount(): Int = host.render.commandCount()

    public fun stateHash(): String = host.stateHash()
}

/** One assertion in a simulation run. */
public sealed interface SimAssertion {
    public val name: String

    /** Checked once after the final tick. */
    public data class AtEnd(
        override val name: String,
        public val check: (SimContext) -> Boolean,
    ) : SimAssertion

    /** Checked after tick [tick] (1-based). */
    public data class AtTick(
        override val name: String,
        public val tick: Long,
        public val check: (SimContext) -> Boolean,
    ) : SimAssertion

    /** Must hold on every tick (invariants). */
    public data class Always(
        override val name: String,
        public val check: (SimContext) -> Boolean,
    ) : SimAssertion

    /** Must become true at least once within the run. */
    public data class Eventually(
        override val name: String,
        public val check: (SimContext) -> Boolean,
    ) : SimAssertion
}

/** Outcome of one assertion. */
public data class SimAssertionResult(
    public val name: String,
    public val passed: Boolean,
    public val message: String = "",
    /** First tick where it failed/was satisfied, -1 when n/a. */
    public val tick: Long = -1L,
)

/** Structured outcome of a simulation run. */
public data class SimReport(
    public val seed: Long,
    public val ticksRun: Long,
    public val finalHash: String,
    public val assertions: List<SimAssertionResult>,
    public val scriptErrors: List<String>,
    public val output: List<String>,
    public val inputLog: InputLog,
) {
    public val passed: Boolean
        get() = scriptErrors.isEmpty() && assertions.all { it.passed }

    public fun render(): String =
        buildString {
            append("simulation seed=").append(seed).append(" ticks=").append(ticksRun)
            append(" hash=").append(finalHash.take(12)).append('\n')
            for (assertion in assertions) {
                append(if (assertion.passed) "PASS " else "FAIL ").append(assertion.name)
                if (assertion.message.isNotEmpty()) append(": ").append(assertion.message)
                append('\n')
            }
            for (error in scriptErrors) append("ERROR ").append(error).append('\n')
            append(if (passed) "simulation passed" else "simulation FAILED")
        }
}

/** Configuration of one simulation run. */
public data class SimConfig(
    public val seed: Long = 42L,
    public val ticks: Long = 600L,
    public val dt: Double = 1.0 / 60.0,
    /** Script function called once before ticking; "" = none. */
    public val startFunction: String = "startGame",
    public val tickFunction: String = "onTick",
    /** Input per tick (1-based); default is no input. */
    public val inputAt: (Long) -> GameInputFrame = { GameInputFrame.NONE },
    public val assertions: List<SimAssertion> = emptyList(),
    /** Extra host registration (game-specific functions), if any. */
    public val extraHost: ((HostRegistry, RotGameHost) -> Unit)? = null,
)

/** Headless simulation, replay, fuzz and property runs for Rotlang games. */
public object GameSimulation {
    /**
     * Runs [source] as a game for [SimConfig.ticks] ticks. Compile or
     * runtime failures land in [SimReport.scriptErrors]; assertion
     * failures are reported per assertion with the tick involved.
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod") // one deterministic run loop
    public fun run(
        source: String,
        config: SimConfig = SimConfig(),
    ): SimReport {
        val host = RotGameHost(config.seed)
        val registry = HostRegistry()
        RotlangStdlib.registerAll(registry, randomSeed = config.seed)
        host.registerInto(registry)
        config.extraHost?.invoke(registry, host)
        val module = ScriptModule(registry)
        host.bindScript(module)
        val errors = mutableListOf<String>()
        when (val load = module.load(source)) {
            is LoadResult.CompileFailed ->
                errors += load.errors.map { "compile: ${it.message}" }
            is LoadResult.RuntimeFailed -> errors += "init: ${load.error.message}"
            is LoadResult.Ok -> Unit
        }
        val results = LinkedHashMap<String, SimAssertionResult>()
        val eventuallySeen = mutableSetOf<String>()
        val recorded = mutableListOf<InputFrameRecord>()
        var lastFrame = GameInputFrame.NONE
        var ticksRun = 0L
        if (errors.isEmpty() &&
            config.startFunction.isNotEmpty() &&
            config.startFunction in module.functionNames()
        ) {
            when (val started = module.call(config.startFunction)) {
                is VmResult.Err -> errors += "start: ${started.error.message}"
                is VmResult.Ok -> Unit
            }
        }
        if (errors.isEmpty()) {
            for (tick in 1..config.ticks) {
                val frame = config.inputAt(tick)
                if (frame != lastFrame) {
                    recorded += InputFrameRecord.of(tick, frame)
                    lastFrame = frame
                }
                host.beginTick(config.dt, frame)
                when (val result = module.call(config.tickFunction, listOf(RotValue.FloatValue(config.dt)))) {
                    is VmResult.Err -> {
                        errors += "tick $tick: ${result.error.message}"
                        break
                    }
                    is VmResult.Ok -> Unit
                }
                ticksRun = tick
                val context = SimContext(host, module, tick)
                for (assertion in config.assertions) {
                    when (assertion) {
                        is SimAssertion.Always -> {
                            if (assertion.name !in results && !safeCheck(assertion, context)) {
                                results[assertion.name] =
                                    SimAssertionResult(
                                        assertion.name,
                                        false,
                                        "invariant broke at tick $tick",
                                        tick,
                                    )
                            }
                        }
                        is SimAssertion.Eventually -> {
                            if (assertion.name !in eventuallySeen && safeCheck(assertion, context)) {
                                eventuallySeen += assertion.name
                                results[assertion.name] =
                                    SimAssertionResult(assertion.name, true, "satisfied at tick $tick", tick)
                            }
                        }
                        is SimAssertion.AtTick -> {
                            if (tick == assertion.tick) {
                                val ok = safeCheck(assertion, context)
                                results[assertion.name] =
                                    SimAssertionResult(
                                        assertion.name,
                                        ok,
                                        if (ok) "" else "failed at tick $tick",
                                        tick,
                                    )
                            }
                        }
                        is SimAssertion.AtEnd -> Unit
                    }
                }
            }
        }
        val endContext = SimContext(host, module, ticksRun)
        for (assertion in config.assertions) {
            when (assertion) {
                is SimAssertion.AtEnd -> {
                    val ok = errors.isEmpty() && safeCheck(assertion, endContext)
                    results[assertion.name] =
                        SimAssertionResult(assertion.name, ok, if (ok) "" else "failed at end", ticksRun)
                }
                is SimAssertion.Always -> {
                    if (assertion.name !in results) {
                        results[assertion.name] =
                            SimAssertionResult(assertion.name, errors.isEmpty(), "held for $ticksRun ticks")
                    }
                }
                is SimAssertion.Eventually -> {
                    if (assertion.name !in results) {
                        results[assertion.name] =
                            SimAssertionResult(
                                assertion.name,
                                false,
                                "never satisfied in $ticksRun ticks",
                            )
                    }
                }
                is SimAssertion.AtTick -> {
                    if (assertion.name !in results) {
                        results[assertion.name] =
                            SimAssertionResult(
                                assertion.name,
                                false,
                                "tick ${assertion.tick} never reached",
                            )
                    }
                }
            }
        }
        val finalHash = host.stateHash()
        return SimReport(
            seed = config.seed,
            ticksRun = ticksRun,
            finalHash = finalHash,
            assertions = config.assertions.mapNotNull { results[it.name] },
            scriptErrors = errors,
            output = module.output,
            inputLog =
                InputLog(
                    seed = config.seed,
                    ticks = config.ticks,
                    dt = config.dt,
                    frames = recorded,
                    expectedHash = finalHash,
                ),
        )
    }

    /**
     * Replays a recorded [log] against [source] and checks the final
     * hash matches the recorded one (when present).
     */
    public fun replay(
        source: String,
        log: InputLog,
        assertions: List<SimAssertion> = emptyList(),
    ): SimReport {
        val hashAssertion =
            if (log.expectedHash.isNotEmpty()) {
                listOf(
                    SimAssertion.AtEnd("replay hash matches") { context ->
                        context.stateHash() == log.expectedHash
                    },
                )
            } else {
                emptyList()
            }
        return run(
            source,
            SimConfig(
                seed = log.seed,
                ticks = log.ticks,
                dt = log.dt,
                inputAt = { tick -> log.frameAt(tick) },
                assertions = assertions + hashAssertion,
            ),
        )
    }

    /**
     * Fuzz run: seeded random input (keys from [keyPool], axes jitter)
     * for [ticks], checking [invariants] every tick. The report's input
     * log reproduces the exact run when fed to [replay].
     */
    public fun fuzz(
        source: String,
        seed: Long,
        ticks: Long = 600L,
        keyPool: List<String> = listOf("left", "right", "up", "down", "space"),
        invariants: List<SimAssertion.Always> = emptyList(),
    ): SimReport {
        val rng = GameRng(seed)
        var currentKeys = emptySet<String>()
        return run(
            source,
            SimConfig(
                seed = seed,
                ticks = ticks,
                inputAt = {
                    // Change inputs a few times per second, like a player.
                    if (rng.nextFloat("fuzz") < 0.08) {
                        currentKeys =
                            keyPool.filter { rng.nextFloat("fuzz") < 0.35 }.toSet()
                    }
                    GameInputFrame(
                        keysDown = currentKeys,
                        axes =
                            mapOf(
                                "moveX" to (rng.nextFloat("fuzz") * 2.0 - 1.0),
                                "moveY" to (rng.nextFloat("fuzz") * 2.0 - 1.0),
                            ),
                    )
                },
                assertions = invariants,
            ),
        )
    }

    /**
     * Property run: the same scenario across [seeds]; returns every
     * report so failures can be inspected (and replayed) per seed.
     */
    public fun forAllSeeds(
        source: String,
        seeds: LongRange,
        ticks: Long = 300L,
        assertions: List<SimAssertion> = emptyList(),
        inputAt: (Long) -> GameInputFrame = { GameInputFrame.NONE },
    ): List<SimReport> =
        seeds.map { seed ->
            run(
                source,
                SimConfig(seed = seed, ticks = ticks, assertions = assertions, inputAt = inputAt),
            )
        }

    private fun safeCheck(
        assertion: SimAssertion,
        context: SimContext,
    ): Boolean {
        val check =
            when (assertion) {
                is SimAssertion.AtEnd -> assertion.check
                is SimAssertion.AtTick -> assertion.check
                is SimAssertion.Always -> assertion.check
                is SimAssertion.Eventually -> assertion.check
            }
        return try {
            check(context)
        } catch (error: Exception) {
            false
        }
    }
}
