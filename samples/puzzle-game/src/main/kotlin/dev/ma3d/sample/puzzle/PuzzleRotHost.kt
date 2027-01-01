package dev.ma3d.sample.puzzle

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
 * Kotlin shell for the flagship's Rotlang HUD/menus (`puzzle/puzzle.rot`).
 *
 * The shell owns simulation and screen state; the script owns how every
 * screen looks and how menu keys move. Each tick the shell:
 *
 * 1. writes the current state into script globals ([feedState]),
 * 2. feeds one input frame and calls `onTick`,
 * 3. reads back the draw list and the events the script emitted
 *    (`start-level`, `resume`, `pause`, ...), which the shell acts on.
 *
 * Hot reload preserves script `var` state (level-select cursor, toast),
 * so menu restyles apply mid-session. A broken edit keeps the previous
 * script running and reports through [lastError].
 */
public class PuzzleRotHost(
    seed: Long = 42L,
    scriptSource: String = loadScriptResource(),
) {
    public val host: RotGameHost = RotGameHost(seed)

    private val module: ScriptModule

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
                    "Puzzle UI script failed to compile: " +
                        loaded.errors.joinToString("; ") { it.message },
                )
            is LoadResult.RuntimeFailed ->
                error("Puzzle UI script failed to initialize: ${loaded.error.message}")
        }
        callScript("boot")
    }

    /** Screens the script can draw; ordinal matches the script contract. */
    public enum class Screen {
        TITLE,
        LEVEL_HUD,
        PAUSE,
        RESULTS,
        LEVEL_SELECT,
        SETTINGS,

        // Wave-6 surfaces; appended so existing ordinals keep matching
        // the script contract (0..5 above, 6..9 below).
        WORLD_MAP,
        ACHIEVEMENTS,
        DAILY,
        HELP,
    }

    /**
     * Writes shell state into script globals. Call before [tick] whenever
     * anything changed; writing every tick is also fine and simplest.
     */
    public fun feedState(
        screen: Screen,
        level: PuzzleLevel? = null,
        campaignLevel: CampaignLevel? = null,
        progress: PuzzleProgress? = null,
        settings: PuzzleSettings? = null,
        result: LevelResult? = null,
    ) {
        setInt("screen", screen.ordinal.toLong())
        if (campaignLevel != null) {
            setString("levelName", campaignLevel.name)
            setInt("worldIndex", campaignLevel.world.toLong())
            setString("hint", campaignLevel.hint)
            setInt("parTicks", campaignLevel.definition.parTicks.toLong())
        }
        if (level != null) {
            setInt("stars", level.starsCollected.toLong())
            setInt("starsTotal", level.starsTotal.toLong())
            setInt("keysHeld", level.keysHeld.toLong())
            setInt("deaths", level.deaths.toLong())
            setInt("tickNow", level.tick)
            setInt("doorOpen", if (level.doorsOpen) 1 else 0)
            setInt("bridgeActive", if (level.bridgeActive) 1 else 0)
        }
        if (result != null) {
            setInt("stars", result.starsCollected.toLong())
            setInt("starsTotal", result.starsTotal.toLong())
            setInt("deaths", result.deaths.toLong())
            setInt("tickNow", result.ticks.toLong())
            setInt("completed", if (result.completed) 1 else 0)
            setInt("beatPar", if (result.beatPar) 1 else 0)
        }
        if (progress != null) {
            setInt("totalStars", progress.totalStars().toLong())
            setInt("unlockedLevels", progress.unlockedLevels.toLong())
        }
        setInt("starsAvailable", PuzzleCampaign.totalStarsAvailable().toLong())
        setInt("levelCount", PuzzleCampaign.levelCount().toLong())
        if (settings != null) {
            setFloat("masterVolume", settings.masterVolume.toDouble())
            setFloat("musicVolume", settings.musicVolume.toDouble())
            setInt("highContrast", if (settings.highContrast) 1 else 0)
            setInt("reducedShake", if (settings.reducedShake) 1 else 0)
            setInt("showGhost", if (settings.showGhost) 1 else 0)
        }
    }

    /**
     * Writes meta state (achievements, medals, daily, language) into
     * script globals for the world-map / achievements / daily screens.
     * Call before [tick] when showing those screens; harmless otherwise.
     */
    public fun feedMeta(
        meta: PuzzleMeta? = null,
        daily: DailyChallenge? = null,
        streak: DailyStreak? = null,
        language: Int? = null,
    ) {
        setInt("achievementsTotal", PuzzleAchievements.ALL.size.toLong())
        setInt("worldCount", PuzzleCampaign.worldCount().toLong())
        if (meta != null) {
            setInt("achievementsUnlocked", meta.unlockedAchievements().size.toLong())
            val medals = PuzzleDaily.medalCounts(meta.progress)
            setInt("medalGold", (medals[Medal.GOLD] ?: 0).toLong())
            setInt("medalSilver", (medals[Medal.SILVER] ?: 0).toLong())
            setInt("medalBronze", (medals[Medal.BRONZE] ?: 0).toLong())
            setInt("totalStars", meta.progress.totalStars().toLong())
            setInt("unlockedLevels", meta.progress.unlockedLevels.toLong())
        }
        if (daily != null) {
            setInt("dailyLevelIndex", daily.levelIndex.toLong())
            setInt("dailyModifier", daily.modifier.ordinal.toLong())
        }
        if (streak != null) {
            setInt("dailyStreak", streak.currentStreak.toLong())
            setInt("dailyBestStreak", streak.bestStreak.toLong())
        }
        if (language != null) {
            setInt("language", language.toLong())
        }
        setInt("starsAvailable", PuzzleCampaign.totalStarsAvailable().toLong())
        setInt("levelCount", PuzzleCampaign.levelCount().toLong())
    }

    /** Language the script is currently showing (0 EN, 1 ES). */
    public fun language(): Long = (module.global("language") as? RotValue.IntValue)?.value ?: 0L

    /** World selected on the world-map screen (1-based). */
    public fun selectedWorld(): Long = (module.global("selectedWorld") as? RotValue.IntValue)?.value ?: 1L

    /** Writes a script global (tooling/tests; gameplay stays in Rotlang). */
    public fun setGlobal(
        name: String,
        value: RotValue,
    ): Boolean = module.setGlobal(name, value)

    /** Advances the UI one tick with [keys] held; returns emitted events. */
    public fun tick(keys: Set<String> = emptySet()): List<GameEvent> {
        host.beginTick(DT, GameInputFrame(keysDown = keys))
        callScript("onTick", RotValue.FloatValue(DT))
        return host.events.drain()
    }

    /** Draw list produced during the last tick, layer-ordered. */
    public fun drawCommands(): List<DrawCommand> = host.render.commands()

    /** Text drawn last tick (menu/HUD assertions in tests). */
    public fun drawnTexts(): List<String> = drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }

    public fun drainAudio(): List<AudioEvent> = host.audio.drain()

    /** Level-select cursor owned by the script. */
    public fun selected(): Long = (module.global("selected") as? RotValue.IntValue)?.value ?: 0L

    public fun setSelected(index: Int) {
        setInt("selected", index.toLong())
    }

    public fun summary(): String = (callScript("summary") as? RotValue.StringValue)?.value ?: ""

    /** Hot-reloads the UI script; cursor and toast state are preserved. */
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

    private fun setInt(
        name: String,
        value: Long,
    ) {
        module.setGlobal(name, RotValue.IntValue(value))
    }

    private fun setFloat(
        name: String,
        value: Double,
    ) {
        module.setGlobal(name, RotValue.FloatValue(value))
    }

    private fun setString(
        name: String,
        value: String,
    ) {
        module.setGlobal(name, RotValue.StringValue(value))
    }

    private fun callScript(
        name: String,
        vararg args: RotValue,
    ): RotValue =
        when (val result = module.call(name, args.toList())) {
            is VmResult.Ok -> result.value
            is VmResult.Err -> {
                lastError = "$name: ${result.error.message}"
                error("Puzzle UI script call '$name' failed: ${result.error.message}")
            }
        }

    public companion object {
        public const val DT: Double = 1.0 / 60.0
        public const val SCRIPT_RESOURCE: String = "/puzzle/puzzle.rot"

        public fun loadScriptResource(): String =
            PuzzleRotHost::class.java
                .getResourceAsStream(SCRIPT_RESOURCE)
                ?.readBytes()
                ?.toString(Charsets.UTF_8)
                ?: error("missing Puzzle UI script resource $SCRIPT_RESOURCE")
    }
}
