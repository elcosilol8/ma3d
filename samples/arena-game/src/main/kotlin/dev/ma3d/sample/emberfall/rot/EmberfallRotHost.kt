package dev.ma3d.sample.emberfall.rot

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import dev.ma3d.rotlang.stdlib.AudioEvent
import dev.ma3d.rotlang.stdlib.DrawCommand
import dev.ma3d.rotlang.stdlib.EntitySnapshot
import dev.ma3d.rotlang.stdlib.GameEvent
import dev.ma3d.rotlang.stdlib.GameHostSnapshot
import dev.ma3d.rotlang.stdlib.GameInputFrame
import dev.ma3d.rotlang.stdlib.RotGameHost
import dev.ma3d.rotlang.stdlib.RotlangStdlib
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ReloadResult
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult
import java.security.MessageDigest

/**
 * Kotlin shell for Emberfall (Rotlang edition).
 *
 * The game — two-hero co-op, dungeon, quest chain, enemy AI, boss, HUD,
 * scenes, save data — is `emberfall/emberfall.rot`, written in Rotlang
 * against the game host API. This class is the engine side of the Ma3d
 * split: it registers the stdlib + game host functions, loads the script,
 * feeds one input frame per fixed tick, and exposes the draw list, audio
 * events, gameplay events and deterministic state hash.
 *
 * Two capabilities exist specifically for the co-op layer and for tests:
 *
 * - [snapshot]/[restore] capture the *whole* simulation: the host world
 *   (entities, RNG streams, timers, scene, saves) **and** the script
 *   globals, deep-copied. That pair is what rollback netcode needs; the
 *   host alone is not enough because run state (quest, gold, cooldowns)
 *   lives in script `var` globals by design.
 * - [stateHash] hashes host state plus a canonical rendering of the
 *   script globals, so two peers (or a replay) can prove they simulated
 *   the same game, bit for bit.
 *
 * Hot reload preserves host state and script `var` globals; only code and
 * `val` tuning change. A broken edit keeps the previous script running and
 * surfaces the error in [lastError] instead of crashing the shell.
 */
public class EmberfallRotHost(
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
                    "Emberfall script failed to compile: " +
                        loaded.errors.joinToString("; ") { it.message },
                )
            is LoadResult.RuntimeFailed ->
                error("Emberfall script failed to initialize: ${loaded.error.message}")
        }
        callScript("boot")
    }

    /** Advances the game one fixed tick with [frame] as both heroes' input. */
    public fun tick(frame: GameInputFrame = GameInputFrame.NONE) {
        host.beginTick(DT, frame)
        callScript("onTick", RotValue.FloatValue(DT))
    }

    /** Convenience: one tick with only [keys] held (autopilot/tests). */
    public fun tickKeys(keys: Set<String>) {
        tick(GameInputFrame(keysDown = keys))
    }

    /** Starts a run directly (menu equivalent of pressing Enter). */
    public fun startGame() {
        callScript("startGame")
    }

    /** Current scene name: menu, help, game, pause, victory or defeat. */
    public fun scene(): String = host.scenes.current

    /** Draw list produced by the script during the last tick, layer-ordered. */
    public fun drawCommands(): List<DrawCommand> = host.render.commands()

    /** Audio events the script requested since the last drain. */
    public fun drainAudio(): List<AudioEvent> = host.audio.drain()

    /** Gameplay events the script emitted since the last drain. */
    public fun drainEvents(): List<GameEvent> = host.events.drain()

    /** One-line script summary (scene, quest, heroes) for logs and tests. */
    public fun summary(): String = (callScript("summary") as? RotValue.StringValue)?.value ?: ""

    // --- script state accessors -------------------------------------------
    // Read-only views over script globals. Gameplay decisions stay in the
    // script; the shell only reports.

    public fun gold(): Long = longGlobal("gold")

    public fun shards(): Long = longGlobal("shards")

    public fun kills(): Long = longGlobal("kills")

    public fun night(): Long = longGlobal("night")

    public fun heroLevel(): Long = longGlobal("heroLevel")

    public fun questIndex(): Long = longGlobal("questIndex")

    public fun questState(): Long = longGlobal("questState")

    public fun questProgress(): Long = longGlobal("questProgress")

    public fun questsTurnedIn(): Long = longGlobal("questsTurnedIn")

    public fun potions(): Long = longGlobal("potions")

    public fun revives(): Long = longGlobal("revives")

    public fun deaths(): Long = longGlobal("deaths")

    public fun bossPhase(): Long = longGlobal("bossPhase")

    public fun isDowned(player: Int): Boolean = longGlobal(if (player == 1) "downed1" else "downed2") == 1L

    public fun heroId(player: Int): Long = longGlobal(if (player == 1) "hero1Id" else "hero2Id")

    public fun heroHealth(player: Int): Double = host.components.health(heroId(player))

    public fun heroMaxHealth(player: Int): Double = host.components.maxHealth(heroId(player))

    public fun enemiesAlive(): Int = host.entities.count("enemy")

    public fun entity(id: Long): EntitySnapshot? = host.entities.snapshot(id)

    public fun entitiesOfKind(kind: String): List<EntitySnapshot> = host.entities.all().filter { it.kind == kind }

    /** Raw script global, or null when unknown. */
    public fun global(name: String): RotValue? = module.global(name)

    /**
     * Writes a mutable script global. Intended for save restore, tooling
     * and tests that need to reach a late-game state without playing the
     * whole chain; gameplay code never calls this.
     */
    public fun setGlobal(
        name: String,
        value: RotValue,
    ): Boolean = module.setGlobal(name, value)

    private fun longGlobal(name: String): Long = (module.global(name) as? RotValue.IntValue)?.value ?: 0L

    // --- save / load --------------------------------------------------------

    /** Versioned save text produced by the script. */
    public fun saveGame(): String = (callScript("saveGame") as? RotValue.StringValue)?.value ?: ""

    /** Loads save text into the script; false when rejected. */
    public fun loadGame(text: String): Boolean =
        (callScript("loadGame", RotValue.StringValue(text)) as? RotValue.BoolValue)?.value
            ?: false

    // --- snapshot / restore / hash -----------------------------------------

    /**
     * Full restorable copy of the simulation: host world plus deep-copied
     * script globals. The co-op rollback layer keeps a ring of these.
     */
    public fun snapshot(): EmberfallRotSnapshot =
        EmberfallRotSnapshot(
            host = host.snapshot(),
            globals = module.globals().mapValues { RotValues.deepCopy(it.value) },
        )

    /**
     * Restores a [snapshot]; draw/audio/event queues are cleared.
     *
     * [previousFrame] primes the input edge detector: the host snapshot
     * does not carry input state (missing host API, documented in the
     * lane report), so without priming, `keyPressed` edges during
     * rollback re-simulation would be computed against a future frame
     * and diverge from lockstep. Pass the frame simulated just before
     * the snapshot tick.
     */
    public fun restore(
        snapshot: EmberfallRotSnapshot,
        previousFrame: GameInputFrame = GameInputFrame.NONE,
    ) {
        host.restore(snapshot.host)
        host.input.setFrame(previousFrame)
        for ((name, value) in snapshot.globals) {
            // Deep copy again so the stored snapshot stays immutable even
            // if the script later mutates a list/map global in place.
            module.setGlobal(name, RotValues.deepCopy(value))
        }
    }

    /**
     * Deterministic simulation hash: SHA-256 over the host state hash and
     * a canonical, key-sorted rendering of every script global (floats by
     * raw bits). Same seed + same input script => same hash, on any peer.
     */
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

    // --- hot reload ----------------------------------------------------------

    /**
     * Hot-reloads the game script mid-run. Host state (entities, scene,
     * timers, RNG) and script `var` globals are preserved; only code and
     * `val` tuning change. Returns false and keeps the old script when the
     * new source does not compile or fails to initialize.
     */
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

    internal fun callScript(
        name: String,
        vararg args: RotValue,
    ): RotValue =
        when (val result = module.call(name, args.toList())) {
            is VmResult.Ok -> result.value
            is VmResult.Err -> {
                lastError = "$name: ${result.error.message}"
                error("Emberfall script call '$name' failed: ${result.error.message}")
            }
        }

    public companion object {
        public const val DEFAULT_SEED: Long = 42L

        /** Fixed timestep: 60 ticks per second, replay-deterministic. */
        public const val DT: Double = 1.0 / 60.0

        public const val SCRIPT_RESOURCE: String = "/emberfall/emberfall.rot"

        /** The game script, shipped as a resource next to the shell. */
        public fun loadScriptResource(): String =
            EmberfallRotHost::class.java
                .getResourceAsStream(SCRIPT_RESOURCE)
                ?.readBytes()
                ?.toString(Charsets.UTF_8)
                ?: error("missing Emberfall script resource $SCRIPT_RESOURCE")
    }
}

/**
 * One restorable simulation state: host world + script globals. Produced
 * by [EmberfallRotHost.snapshot]; treat as immutable.
 */
public data class EmberfallRotSnapshot(
    public val host: GameHostSnapshot,
    public val globals: Map<String, RotValue>,
)
