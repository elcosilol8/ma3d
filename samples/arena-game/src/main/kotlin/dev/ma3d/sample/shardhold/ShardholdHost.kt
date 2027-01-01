package dev.ma3d.sample.shardhold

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
 * Minimal Kotlin shell for Shardhold, the wave-7 tower-defense sample.
 * The game itself — road pathing, four tower kinds with upgrades and
 * selling, six creep kinds plus a boss, wave composition, economy with
 * interest and early-call bonuses, achievements, EN/ES, codex and
 * versioned saves — is `shardhold/shardhold.rot`, written in Rotlang
 * against the game host API. This class only registers the stdlib +
 * game host functions, loads the script, feeds one input frame per
 * tick, and exposes the draw list / events / state hash. One gameplay
 * path: if it is gameplay, it lives in Rotlang.
 */
public class ShardholdHost(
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
                error(
                    "Shardhold script failed to compile: " +
                        loaded.errors.map { it.message },
                )
            is LoadResult.RuntimeFailed ->
                error("Shardhold script failed to initialize: ${loaded.error.message}")
        }
        callScript("boot")
    }

    /** Advances the game one fixed tick with [frame] as player input. */
    public fun tick(frame: GameInputFrame = GameInputFrame.NONE) {
        host.beginTick(DT, frame)
        callScript("onTick", RotValue.FloatValue(DT))
    }

    /** Advances [ticks] fixed ticks with no input (test/tooling helper). */
    public fun tickMany(ticks: Int) {
        repeat(ticks) { tick() }
    }

    /** Presses [keys] for one tick, then releases them for one tick. */
    public fun press(vararg keys: String) {
        tick(GameInputFrame(keysDown = keys.toSet()))
        tick()
    }

    public fun drawCommands(): List<DrawCommand> = host.render.commands()

    public fun drawnTexts(): List<String> = drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }

    public fun drainAudio(): List<AudioEvent> = host.audio.drain()

    public fun drainEvents(): List<GameEvent> = host.events.drain()

    /** Deterministic world hash: same seed + input script, same hash. */
    public fun stateHash(): String = host.stateHash()

    public fun scene(): String = host.scenes.current

    public fun summary(): String = (callScript("summary") as? RotValue.StringValue)?.value ?: ""

    /** Starts a run directly (menu equivalent of pressing Enter). */
    public fun startGame() {
        callScript("startGame")
    }

    public fun saveGame(): String = (callScript("saveGame") as? RotValue.StringValue)?.value ?: ""

    public fun loadGame(text: String): Boolean =
        (callScript("loadGame", RotValue.StringValue(text)) as? RotValue.BoolValue)?.value
            ?: false

    public fun setGlobal(
        name: String,
        value: RotValue,
    ): Boolean = module.setGlobal(name, value)

    public fun call(
        name: String,
        vararg args: RotValue,
    ): RotValue = callScript(name, *args)

    internal fun longGlobal(name: String): Long = (module.global(name) as? RotValue.IntValue)?.value ?: 0L

    /**
     * Hot-reloads the game script. Host state and script `var` globals
     * are preserved; a broken edit keeps the previous script running.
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
                error("Shardhold script call '$name' failed: ${result.error.message}")
            }
        }

    public companion object {
        public const val DEFAULT_SEED: Long = 42L

        /** Fixed timestep: 60 ticks per second, replay-deterministic. */
        public const val DT: Double = 1.0 / 60.0

        public const val SCRIPT_RESOURCE: String = "/shardhold/shardhold.rot"

        /** The game script, shipped as a resource next to the shell. */
        public fun loadScriptResource(): String =
            ShardholdHost::class.java
                .getResourceAsStream(SCRIPT_RESOURCE)
                ?.readBytes()
                ?.toString(Charsets.UTF_8)
                ?: error("missing Shardhold script resource $SCRIPT_RESOURCE")
    }
}
