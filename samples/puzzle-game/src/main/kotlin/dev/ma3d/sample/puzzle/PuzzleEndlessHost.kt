package dev.ma3d.sample.puzzle

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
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
 * Kotlin shell for Puzzle Endless (`puzzle/endless.rot`).
 *
 * The whole mode — platforming physics, enemy AI, the Star Warden boss,
 * power-ups, combo scoring, achievements, menus, HUD, save data — is
 * Rotlang. This class is the engine side of the Ma3d split: it registers
 * the stdlib + game host functions, feeds one input frame per fixed
 * tick, and exposes the draw list, events, deterministic state hash and
 * snapshot/restore (host world + script globals) for replay/rollback.
 *
 * [PuzzleEndlessAutopilot] steers by the script's own objective marker
 * (`targetX`/`targetY`), the same marker drawn for the player, so the
 * headless solvability proof uses no privileged information.
 */
public class PuzzleEndlessHost(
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

    /** Ticks simulated by this shell (mirrors the host clock). */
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
                    "Puzzle Endless script failed to compile: " +
                        loaded.errors.joinToString("; ") { it.message },
                )
            is LoadResult.RuntimeFailed ->
                error("Puzzle Endless script failed to initialize: ${loaded.error.message}")
        }
        callScript("boot")
    }

    /** Advances the game one fixed tick with [keys] held. */
    public fun tick(keys: Set<String> = emptySet()) {
        host.beginTick(DT, GameInputFrame(keysDown = keys))
        callScript("onTick", RotValue.FloatValue(DT))
    }

    /** Starts a run directly (menu equivalent of pressing Enter). */
    public fun startGame() {
        callScript("startGame")
    }

    /** Current scene name: menu, game, pause or gameover. */
    public fun scene(): String = host.scenes.current

    /** Draw list produced by the script during the last tick, layer-ordered. */
    public fun drawCommands(): List<DrawCommand> = host.render.commands()

    /** Text drawn last tick (menu/HUD assertions in tests). */
    public fun drawnTexts(): List<String> = drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }

    public fun drainEvents(): List<GameEvent> = host.events.drain()

    /** One-line script summary (scene, room, score, stars) for logs/tests. */
    public fun summary(): String = (callScript("summary") as? RotValue.StringValue)?.value ?: ""

    // --- script state accessors (read-only; gameplay stays in Rotlang) ---

    public fun room(): Long = longGlobal("room")

    public fun score(): Long = longGlobal("score")

    public fun bestScore(): Long = longGlobal("bestScore")

    public fun bestRoom(): Long = longGlobal("bestRoom")

    public fun starsInRoom(): Long = longGlobal("starsInRoom")

    public fun starsNeeded(): Long = longGlobal("starsNeeded")

    public fun starsBanked(): Long = longGlobal("starsBanked")

    public fun kills(): Long = longGlobal("kills")

    public fun health(): Double = floatGlobal("health")

    public fun doorOpen(): Boolean = longGlobal("doorOpen") == 1L

    public fun achievementsUnlocked(): Long = longGlobal("achievementsUnlocked")

    public fun language(): Long = longGlobal("language")

    public fun migratedFromVersion(): Long = longGlobal("migratedFromVersion")

    public fun enemiesAlive(): Int = host.entities.count("enemy")

    public fun playerId(): Long = longGlobal("playerId")

    public fun playerPosition(): Pair<Double, Double> = host.entities.snapshot(playerId())?.let { it.x to it.y } ?: (0.0 to 0.0)

    /** Objective marker the script draws (and the autopilot steers by). */
    public fun targetX(): Double = floatGlobal("targetX")

    public fun targetY(): Double = floatGlobal("targetY")

    public fun grounded(): Boolean = longGlobal("grounded") == 1L

    /** Raw script global, or null when unknown. */
    public fun global(name: String): RotValue? = module.global(name)

    /**
     * Writes a mutable script global. For save restore, tooling and tests
     * that need a late-game state; gameplay code never calls this.
     */
    public fun setGlobal(
        name: String,
        value: RotValue,
    ): Boolean = module.setGlobal(name, value)

    /**
     * Calls a script function by name (tooling/tests: spawn a foe, force
     * a power-up). Gameplay is driven by input frames, not by this.
     */
    public fun call(
        name: String,
        vararg args: RotValue,
    ): RotValue = callScript(name, *args)

    private fun longGlobal(name: String): Long = (module.global(name) as? RotValue.IntValue)?.value ?: 0L

    private fun floatGlobal(name: String): Double = (module.global(name) as? RotValue.FloatValue)?.value ?: 0.0

    // --- save / load -----------------------------------------------------

    /** Versioned save text produced by the script. */
    public fun saveGame(): String = (callScript("saveGame") as? RotValue.StringValue)?.value ?: ""

    /** Loads save text into the script; false when rejected. */
    public fun loadGame(text: String): Boolean =
        (callScript("loadGame", RotValue.StringValue(text)) as? RotValue.BoolValue)?.value
            ?: false

    // --- snapshot / restore / hash ---------------------------------------
    // Same contract as Emberfall's shell: host world + deep-copied script
    // globals, which is what replay verification and rollback need.

    public fun snapshot(): PuzzleEndlessSnapshot =
        PuzzleEndlessSnapshot(
            host = host.snapshot(),
            globals = module.globals().mapValues { RotValues.deepCopy(it.value) },
        )

    public fun restore(
        snapshot: PuzzleEndlessSnapshot,
        previousFrame: GameInputFrame = GameInputFrame.NONE,
    ) {
        host.restore(snapshot.host)
        host.input.setFrame(previousFrame)
        for ((name, value) in snapshot.globals) {
            module.setGlobal(name, RotValues.deepCopy(value))
        }
    }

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

    /** Hot-reloads the script; host state and `var` globals are preserved. */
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

    private fun callScript(
        name: String,
        vararg args: RotValue,
    ): RotValue =
        when (val result = module.call(name, args.toList())) {
            is VmResult.Ok -> result.value
            is VmResult.Err -> {
                lastError = "$name: ${result.error.message}"
                error("Puzzle Endless script call '$name' failed: ${result.error.message}")
            }
        }

    public companion object {
        public const val DEFAULT_SEED: Long = 42L

        /** Fixed timestep: 60 ticks per second, replay-deterministic. */
        public const val DT: Double = 1.0 / 60.0

        public const val SCRIPT_RESOURCE: String = "/puzzle/endless.rot"

        /** The game script, shipped as a resource next to the shell. */
        public fun loadScriptResource(): String =
            PuzzleEndlessHost::class.java
                .getResourceAsStream(SCRIPT_RESOURCE)
                ?.readBytes()
                ?.toString(Charsets.UTF_8)
                ?: error("missing Puzzle Endless script resource $SCRIPT_RESOURCE")
    }
}

/** One restorable simulation state: host world + script globals. */
public data class PuzzleEndlessSnapshot(
    public val host: dev.ma3d.rotlang.stdlib.GameHostSnapshot,
    public val globals: Map<String, RotValue>,
)

/**
 * Headless autopilot for Puzzle Endless: steers toward the script's
 * objective marker, jumps when the target is above or progress stalls,
 * and shoots when a foe shares the hero's level. Deterministic: it is a
 * pure function of observable state plus its stuck counter.
 */
public class PuzzleEndlessAutopilot {
    private var stuckTicks: Int = 0
    private var lastX: Double = 0.0
    private var jumpHeldTicks: Int = 0

    /** Keys to hold this tick. */
    public fun keys(game: PuzzleEndlessHost): Set<String> {
        if (game.scene() == "menu" || game.scene() == "gameover") {
            return setOf("enter")
        }
        if (game.scene() != "game") return emptySet()
        val dx = game.targetX() - game.playerPosition().first
        val dy = game.targetY() - game.playerPosition().second
        val keys = mutableSetOf<String>()
        if (dx > 14.0) keys += "right"
        if (dx < -14.0) keys += "left"
        val stalled =
            keys.isNotEmpty() &&
                game.grounded() &&
                abs(game.playerPosition().first - lastX) < 0.4
        stuckTicks = if (stalled) stuckTicks + 1 else 0
        lastX = game.playerPosition().first
        val wantJump =
            (dy < -56.0 && abs(dx) < 260.0) || stuckTicks > 16
        if (wantJump && jumpHeldTicks == 0) {
            jumpHeldTicks = 14
            stuckTicks = 0
        }
        if (jumpHeldTicks > 0) {
            keys += "space"
            jumpHeldTicks--
        }
        // Shoot on a cadence; stars fly toward facing, which tracks dx.
        if (game.tickCount % 9L < 5L) keys += "f"
        return keys
    }

    /** Runs [game] for [ticks] ticks; returns the final summary. */
    public fun run(
        game: PuzzleEndlessHost,
        ticks: Int,
    ): String {
        repeat(ticks) { game.tick(keys(game)) }
        return game.summary()
    }
}
