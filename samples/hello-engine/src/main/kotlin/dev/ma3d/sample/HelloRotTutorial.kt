package dev.ma3d.sample

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.stdlib.DrawCommand
import dev.ma3d.rotlang.stdlib.GameEvent
import dev.ma3d.rotlang.stdlib.GameInputFrame
import dev.ma3d.rotlang.stdlib.RotGameHost
import dev.ma3d.rotlang.stdlib.RotlangStdlib
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ReloadResult
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult
import java.security.MessageDigest
import kotlin.math.abs

/**
 * Kotlin shell for the Rotlang living tutorial (`hello/tutorial.rot`).
 *
 * This is the smallest complete example of the Ma3d split: the game is
 * Rotlang (scenes, orbs, combo, HUD, save data), Kotlin only registers
 * the host API, feeds one input frame per fixed tick and reads back the
 * draw list / events / hash. Compare with [HelloEngine], which shows
 * the engine core from the Kotlin side.
 */
public class HelloRotTutorial(
    seed: Long = DEFAULT_SEED,
    scriptSource: String = loadScriptResource(),
) {
    /** Engine systems the script drives; exposed for rendering and tests. */
    public val host: RotGameHost = RotGameHost(seed)

    private val module: ScriptModule

    /** Last script failure, surfaced instead of crashing the shell. */
    public var lastError: String? = null
        private set

    /** Successful hot reloads applied to this instance. */
    public var reloadCount: Int = 0
        private set

    public val tickCount: Long get() = host.clock.tick

    init {
        val registry = HostRegistry()
        RotlangStdlib.registerAll(registry, randomSeed = seed)
        host.registerInto(registry)
        module = ScriptModule(registry)
        when (val loaded = module.load(scriptSource)) {
            is LoadResult.Ok -> Unit
            is LoadResult.CompileFailed ->
                error(
                    "Hello tutorial script failed to compile: " +
                        loaded.errors.joinToString("; ") { it.message },
                )
            is LoadResult.RuntimeFailed ->
                error("Hello tutorial script failed to initialize: ${loaded.error.message}")
        }
        callScript("boot")
    }

    /** Advances the tutorial one fixed tick with [keys] held. */
    public fun tick(keys: Set<String> = emptySet()) {
        host.beginTick(DT, GameInputFrame(keysDown = keys))
        callScript("onTick", RotValue.FloatValue(DT))
    }

    /** Starts a round directly (menu equivalent of pressing Enter). */
    public fun startRound() {
        callScript("startRound")
    }

    public fun scene(): String = host.scenes.current

    public fun drawCommands(): List<DrawCommand> = host.render.commands()

    public fun drawnTexts(): List<String> = drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }

    public fun drainEvents(): List<GameEvent> = host.events.drain()

    public fun summary(): String = (callScript("summary") as? RotValue.StringValue)?.value ?: ""

    public fun score(): Long = longGlobal("score")

    public fun orbsCollected(): Long = longGlobal("orbsCollected")

    public fun bestScore(): Long = longGlobal("bestScore")

    public fun language(): Long = longGlobal("language")

    public fun migratedFromVersion(): Long = longGlobal("migratedFromVersion")

    public fun heroId(): Long = longGlobal("heroId")

    public fun heroX(): Double = host.entities.snapshot(heroId())?.x ?: 0.0

    public fun heroY(): Double = host.entities.snapshot(heroId())?.y ?: 0.0

    /** Nearest non-void orb position, for the autopilot and tooling. */
    public fun nearestOrb(): Pair<Double, Double>? {
        val hero = host.entities.snapshot(heroId()) ?: return null
        return host.entities
            .all()
            .filter { it.kind == "orb" && it.tag != "VOID" }
            .minByOrNull { orb ->
                val dx = orb.x - hero.x
                val dy = orb.y - hero.y
                dx * dx + dy * dy
            }?.let { it.x to it.y }
    }

    public fun setGlobal(
        name: String,
        value: RotValue,
    ): Boolean = module.setGlobal(name, value)

    public fun saveGame(): String = (callScript("saveGame") as? RotValue.StringValue)?.value ?: ""

    public fun loadGame(text: String): Boolean =
        (callScript("loadGame", RotValue.StringValue(text)) as? RotValue.BoolValue)?.value
            ?: false

    /** Deterministic hash: host state + canonical script globals. */
    public fun stateHash(): String {
        val out = StringBuilder()
        out.append(host.stateHash())
        for ((name, value) in module.globals().toSortedMap()) {
            out.append(';').append(name).append('=')
            appendCanonical(out, value)
        }
        val digest =
            MessageDigest
                .getInstance("SHA-256")
                .digest(out.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun appendCanonical(
        out: StringBuilder,
        value: RotValue,
    ) {
        when (value) {
            is RotValue.IntValue -> out.append('i').append(value.value)
            is RotValue.FloatValue ->
                out.append('f').append(value.value.toRawBits().toString(16))
            is RotValue.BoolValue -> out.append('b').append(value.value)
            is RotValue.StringValue ->
                out
                    .append('s')
                    .append(value.value.length)
                    .append(':')
                    .append(value.value)
            is RotValue.ListValue -> {
                out.append('[')
                value.values.forEachIndexed { index, element ->
                    if (index > 0) out.append(',')
                    appendCanonical(out, element)
                }
                out.append(']')
            }
            is RotValue.MapValue -> {
                out.append('{')
                for ((index, entry) in value.entries
                    .toSortedMap()
                    .entries
                    .withIndex()) {
                    if (index > 0) out.append(',')
                    out.append(entry.key).append('=')
                    appendCanonical(out, entry.value)
                }
                out.append('}')
            }
            RotValue.NullValue -> out.append("null")
            RotValue.UnitValue -> out.append("unit")
            is RotValue.FunctionValue -> out.append("fn:").append(value.functionName)
        }
    }

    /** Hot-reloads the tutorial; `var` state and host entities survive. */
    public fun hotReload(newSource: String): Boolean =
        when (val result = module.reloadIfChanged(newSource)) {
            is ReloadResult.Reloaded -> {
                reloadCount++
                lastError = null
                true
            }
            is ReloadResult.Unchanged -> true
            is ReloadResult.CompileFailed -> {
                lastError = result.errors.joinToString("; ") { it.message }
                false
            }
            is ReloadResult.RuntimeFailed -> {
                lastError = result.error.message
                false
            }
        }

    internal fun longGlobal(name: String): Long = (module.global(name) as? RotValue.IntValue)?.value ?: 0L

    internal fun callScript(
        name: String,
        vararg args: RotValue,
    ): RotValue =
        when (val result = module.call(name, args.toList())) {
            is VmResult.Ok -> result.value
            is VmResult.Err -> {
                lastError = "$name: ${result.error.message}"
                error("Hello tutorial script call '$name' failed: ${result.error.message}")
            }
        }

    public companion object {
        public const val DEFAULT_SEED: Long = 42L
        public const val DT: Double = 1.0 / 60.0
        public const val SCRIPT_RESOURCE: String = "/hello/tutorial.rot"

        public fun loadScriptResource(): String =
            HelloRotTutorial::class.java
                .getResourceAsStream(SCRIPT_RESOURCE)
                ?.readBytes()
                ?.toString(Charsets.UTF_8)
                ?: error("missing Hello tutorial script resource $SCRIPT_RESOURCE")
    }
}

/** Report of one deterministic autopilot run of the tutorial. */
public data class HelloTutorialReport(
    public val seed: Long,
    public val ticks: Int,
    public val score: Long,
    public val orbsCollected: Long,
    public val scene: String,
    public val stateHash: String,
    public val summary: String,
)

/**
 * Plays the tutorial headlessly: steers to the nearest non-void orb and
 * bursts when several orbs cluster. Same seed, same report, every run.
 */
public fun runHelloTutorial(
    seed: Long = HelloRotTutorial.DEFAULT_SEED,
    ticks: Int = 60 * 30,
): HelloTutorialReport {
    val game = HelloRotTutorial(seed = seed)
    game.tick(setOf("enter"))
    repeat(ticks) {
        val keys = mutableSetOf<String>()
        val target = game.nearestOrb()
        if (target != null && game.scene() == "game") {
            val dx = target.first - game.heroX()
            val dy = target.second - game.heroY()
            if (dx > 10.0) keys += "right"
            if (dx < -10.0) keys += "left"
            if (dy > 10.0) keys += "down"
            if (dy < -10.0) keys += "up"
            if (abs(dx) < 90.0 && abs(dy) < 90.0 && game.tickCount % 70L == 0L) {
                keys += "space"
            }
        }
        game.tick(keys)
    }
    return HelloTutorialReport(
        seed = seed,
        ticks = ticks,
        score = game.score(),
        orbsCollected = game.orbsCollected(),
        scene = game.scene(),
        stateHash = game.stateHash(),
        summary = game.summary(),
    )
}
