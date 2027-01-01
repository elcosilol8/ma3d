package dev.ma3d.sample.slice

import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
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
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * Kotlin shell for the vertical-slice Rotlang tutorial (`scripts/game.rot`).
 *
 * [runSlice] shows the engine wiring with an inline script; this host
 * loads the real file from disk — the same file a designer edits — and
 * drives its scenes, quest chain, enemy AI and wave director headlessly.
 * The script's host contract is unchanged: it may call `emitPickup(n)`,
 * and the shell may call `speed()` / `tickPickup(dt, touching)` /
 * `hud()`. Everything beyond that contract is Rotlang gameplay.
 */
public class SliceTutorial(
    seed: Long = DEFAULT_SEED,
    scriptSource: String = loadScriptFile(),
) {
    public val host: RotGameHost = RotGameHost(seed)

    private val module: ScriptModule

    /** Pickup counts the script reported through the host contract. */
    public val pickupEvents: MutableList<Long> = mutableListOf()

    public var lastError: String? = null
        private set

    public var reloadCount: Int = 0
        private set

    public val tickCount: Long get() = host.clock.tick

    init {
        val registry = HostRegistry()
        RotlangStdlib.registerAll(registry, randomSeed = seed)
        host.registerInto(registry)
        registry.register(
            HostSignature("emitPickup", listOf(HostParameter("count", "Int")), "Unit"),
        ) { args ->
            pickupEvents += (args[0] as RotValue.IntValue).value
            RotValue.UnitValue
        }
        module = ScriptModule(registry)
        when (val loaded = module.load(scriptSource)) {
            is LoadResult.Ok -> Unit
            is LoadResult.CompileFailed ->
                error(
                    "Slice tutorial script failed to compile: " +
                        loaded.errors.joinToString("; ") { it.message },
                )
            is LoadResult.RuntimeFailed ->
                error("Slice tutorial script failed to initialize: ${loaded.error.message}")
        }
        callScript("boot")
    }

    /** Advances the tutorial one fixed tick with [keys] held. */
    public fun tick(keys: Set<String> = emptySet()) {
        host.beginTick(DT, GameInputFrame(keysDown = keys))
        callScript("onTick", RotValue.FloatValue(DT))
    }

    public fun startGame() {
        callScript("startGame")
    }

    public fun scene(): String = host.scenes.current

    public fun drawCommands(): List<DrawCommand> = host.render.commands()

    public fun drawnTexts(): List<String> = drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }

    public fun drainEvents(): List<GameEvent> = host.events.drain()

    public fun summary(): String = (callScript("summary") as? RotValue.StringValue)?.value ?: ""

    // The original host contract, still honoured by the tutorial script.

    public fun speed(): Double = (callScript("speed") as? RotValue.FloatValue)?.value ?: 0.0

    public fun hud(): Long = (callScript("hud") as? RotValue.IntValue)?.value ?: 0L

    public fun tickPickup(
        dt: Double,
        touching: Boolean,
    ): Double =
        (
            callScript(
                "tickPickup",
                RotValue.FloatValue(dt),
                RotValue.BoolValue(touching),
            ) as? RotValue.FloatValue
        )?.value ?: 0.0

    // Script state accessors (read-only; gameplay stays in Rotlang).

    public fun score(): Long = longGlobal("hudScore")

    public fun pickups(): Long = longGlobal("pickups")

    public fun wave(): Long = longGlobal("wave")

    public fun kills(): Long = longGlobal("kills")

    public fun questsCompleted(): Long = longGlobal("questsCompleted")

    public fun language(): Long = longGlobal("language")

    public fun migratedFromVersion(): Long = longGlobal("migratedFromVersion")

    public fun enemiesAlive(): Int = host.entities.count("enemy")

    public fun setGlobal(
        name: String,
        value: RotValue,
    ): Boolean = module.setGlobal(name, value)

    public fun call(
        name: String,
        vararg args: RotValue,
    ): RotValue = callScript(name, *args)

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

    /** Hot-reloads the tutorial; quest/wave state is preserved. */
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

    private fun callScript(
        name: String,
        vararg args: RotValue,
    ): RotValue =
        when (val result = module.call(name, args.toList())) {
            is VmResult.Ok -> result.value
            is VmResult.Err -> {
                lastError = "$name: ${result.error.message}"
                error("Slice tutorial script call '$name' failed: ${result.error.message}")
            }
        }

    public companion object {
        public const val DEFAULT_SEED: Long = 42L
        public const val DT: Double = 1.0 / 60.0

        /**
         * Reads `scripts/game.rot`, searching upward from the working
         * directory so tests (module dir) and the app (repo root) both
         * find the designer's file.
         */
        public fun loadScriptFile(): String {
            var dir: Path? = Path.of("").toAbsolutePath()
            while (dir != null) {
                val candidates =
                    listOf(
                        dir.resolve("scripts/game.rot"),
                        dir.resolve("samples/vertical-slice/scripts/game.rot"),
                    )
                for (candidate in candidates) {
                    if (Files.isRegularFile(candidate)) {
                        return Files.readString(candidate)
                    }
                }
                dir = dir.parent
            }
            error("scripts/game.rot not found above ${Path.of("").toAbsolutePath()}")
        }
    }
}

/** Report of one deterministic autopilot run of the slice tutorial. */
public data class SliceTutorialReport(
    public val seed: Long,
    public val ticks: Int,
    public val score: Long,
    public val wave: Long,
    public val kills: Long,
    public val scene: String,
    public val stateHash: String,
    public val summary: String,
)

/**
 * Plays the tutorial headlessly: walks a deterministic patrol pattern
 * and swings whenever foes are near. Same seed, same report.
 */
public fun runSliceTutorial(
    seed: Long = SliceTutorial.DEFAULT_SEED,
    ticks: Int = 60 * 30,
): SliceTutorialReport {
    val game = SliceTutorial(seed = seed)
    game.tick(setOf("enter"))
    repeat(ticks) { tick ->
        val keys = mutableSetOf<String>()
        when ((tick / 90) % 4) {
            0 -> keys += "right"
            1 -> keys += "down"
            2 -> keys += "left"
            else -> keys += "up"
        }
        if (tick % 24 == 0) keys += "f"
        game.tick(keys)
    }
    return SliceTutorialReport(
        seed = seed,
        ticks = ticks,
        score = game.score(),
        wave = game.wave(),
        kills = game.kills(),
        scene = game.scene(),
        stateHash = game.stateHash(),
        summary = game.summary(),
    )
}
