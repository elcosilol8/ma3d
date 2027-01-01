package dev.ma3d.sample.rotfall

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.stdlib.AudioEvent
import dev.ma3d.rotlang.stdlib.DrawCommand
import dev.ma3d.rotlang.stdlib.GameEvent
import dev.ma3d.rotlang.stdlib.GameInputFrame
import dev.ma3d.rotlang.stdlib.RotGameHost
import dev.ma3d.rotlang.stdlib.RotlangStdlib
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ReloadResult
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult

/**
 * Minimal Kotlin shell for Rotfall. The game itself — player, enemies,
 * pickups, waves, HUD, scenes, save data — is `rotfall/game.rot`, written
 * in Rotlang against the game host API. This class only:
 *
 * 1. registers the stdlib + game host functions,
 * 2. loads the script resource and boots it,
 * 3. feeds one input frame + fixed dt per tick,
 * 4. exposes the resulting draw list / audio events / state hash.
 *
 * That is the Ma3d model: one gameplay path (Rotlang), Kotlin as engine
 * and toolchain. A real app would render [drawCommands] with the GPU
 * backend and play [drainAudio] through the audio backend; tests assert
 * on the same data headlessly.
 */
public class RotfallHost(
    seed: Long = DEFAULT_SEED,
    scriptSource: String = loadScriptResource(),
) {
    public val host: RotGameHost = RotGameHost(seed)

    private val module: ScriptModule

    /** Script failures surfaced instead of crashing the shell. */
    public var lastError: String? = null
        private set

    public var reloadCount: Int = 0
        private set

    init {
        val registry = HostRegistry()
        RotlangStdlib.registerAll(registry, randomSeed = seed)
        host.registerInto(registry)
        module = ScriptModule(registry)
        when (val loaded = module.load(scriptSource)) {
            is LoadResult.Ok -> Unit
            is LoadResult.CompileFailed ->
                error("Rotfall script failed to compile: ${loaded.errors.map { it.message }}")
            is LoadResult.RuntimeFailed ->
                error("Rotfall script failed to initialize: ${loaded.error.message}")
        }
        callScript("boot")
    }

    /** Advances the game one fixed tick with [frame] as player input. */
    public fun tick(frame: GameInputFrame = GameInputFrame.NONE) {
        host.beginTick(DT, frame)
        callScript("onTick", RotValue.FloatValue(DT))
    }

    /** Draw list produced by the script during the last tick. */
    public fun drawCommands(): List<DrawCommand> = host.render.commands()

    /** Audio events the script requested since the last drain. */
    public fun drainAudio(): List<AudioEvent> = host.audio.drain()

    /** Gameplay events the script emitted since the last drain. */
    public fun drainEvents(): List<GameEvent> = host.events.drain()

    /** Deterministic world hash: same seed + input script, same hash. */
    public fun stateHash(): String = host.stateHash()

    public fun scene(): String = host.scenes.current

    public fun score(): Long = (module.global("score") as? RotValue.IntValue)?.value ?: 0L

    public fun wave(): Long = (module.global("wave") as? RotValue.IntValue)?.value ?: 0L

    public fun playerHealth(): Double {
        val playerId = (module.global("playerId") as? RotValue.IntValue)?.value ?: -1L
        return host.components.health(playerId)
    }

    /** Starts a run directly (menu equivalent of pressing Space). */
    public fun startGame() {
        callScript("startGame")
    }

    /** Versioned save text produced by the script. */
    public fun saveGame(): String = (callScript("saveGame") as? RotValue.StringValue)?.value ?: ""

    /** Loads save text into the script; false when rejected. */
    public fun loadGame(text: String): Boolean =
        (callScript("loadGame", RotValue.StringValue(text)) as? RotValue.BoolValue)?.value
            ?: false

    /**
     * Hot-reloads the game script. Host state (entities, scene, timers,
     * RNG) and script `var` globals are preserved; only code and `val`
     * tuning change. A broken edit keeps the previous script running.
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

    internal fun summaryGlobal(name: String): RotValue? = module.global(name)

    internal fun writeGlobal(
        name: String,
        value: RotValue,
    ): Boolean = module.setGlobal(name, value)

    internal fun callScript(
        name: String,
        vararg args: RotValue,
    ): RotValue =
        when (val result = module.call(name, args.toList())) {
            is VmResult.Ok -> result.value
            is VmResult.Err -> {
                lastError = "$name: ${result.error.message}"
                error("Rotfall script call '$name' failed: ${result.error.message}")
            }
        }

    public companion object {
        public const val DEFAULT_SEED: Long = 42L

        /** Fixed timestep: 60 ticks per second, replay-deterministic. */
        public const val DT: Double = 1.0 / 60.0

        public const val SCRIPT_RESOURCE: String = "/rotfall/game.rot"

        /** The game script, shipped as a resource next to the shell. */
        public fun loadScriptResource(): String =
            RotfallHost::class.java
                .getResourceAsStream(SCRIPT_RESOURCE)
                ?.readBytes()
                ?.toString(Charsets.UTF_8)
                ?: error("missing Rotfall script resource $SCRIPT_RESOURCE")
    }
}
