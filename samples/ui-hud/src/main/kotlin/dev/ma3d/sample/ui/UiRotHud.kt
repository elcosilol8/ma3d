package dev.ma3d.sample.ui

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

/** Shell state fed into the Rotlang HUD each tick. */
public data class UiHudState(
    public val score: Int = 0,
    public val health: Double = 82.0,
    public val maxHealth: Double = 100.0,
    public val mana: Double = 41.0,
    public val maxMana: Double = 60.0,
    public val gold: Int = 137,
    public val potions: Int = 3,
    public val questName: String = "Ember Shards",
    public val questProgress: Int = 4,
    public val questTarget: Int = 6,
    public val combo: Int = 0,
    public val achievementsUnlocked: Int = 0,
)

/**
 * Kotlin shell for the Rotlang HUD/menus (`ui/hud.rot`).
 *
 * The shell owns game state and screen routing; the script owns how
 * every screen looks, how focus moves, what gets announced to a screen
 * reader, and how accessibility settings change the draw list. Each
 * tick the shell feeds state through globals, forwards one input frame,
 * and drains the events the script emitted (`play`, `resume`,
 * `use-potion`, `announce`, ...).
 */
public class UiRotHud(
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
                    "UiHud script failed to compile: " +
                        loaded.errors.joinToString("; ") { it.message },
                )
            is LoadResult.RuntimeFailed ->
                error("UiHud script failed to initialize: ${loaded.error.message}")
        }
        callScript("boot")
    }

    /** Screens the script can draw; ordinal matches the script contract. */
    public enum class Screen {
        TITLE,
        HUD,
        PAUSE,
        SETTINGS,
        INVENTORY,
        QUESTS,
        SHOP,
        ACHIEVEMENTS,
        DIALOGUE,
        COURT,
    }

    /** Writes shell state into script globals. Call before [tick]. */
    public fun feedState(
        screen: Screen,
        state: UiHudState = UiHudState(),
    ) {
        setInt("screen", screen.ordinal.toLong())
        setInt("score", state.score.toLong())
        setFloat("health", state.health)
        setFloat("maxHealth", state.maxHealth)
        setFloat("mana", state.mana)
        setFloat("maxMana", state.maxMana)
        setInt("gold", state.gold.toLong())
        setInt("potions", state.potions.toLong())
        setString("questName", state.questName)
        setInt("questProgress", state.questProgress.toLong())
        setInt("questTarget", state.questTarget.toLong())
        setInt("combo", state.combo.toLong())
        setInt("achievementsUnlocked", state.achievementsUnlocked.toLong())
    }

    /** Advances the UI one tick with [keys] held; returns emitted events. */
    public fun tick(keys: Set<String> = emptySet()): List<GameEvent> {
        host.beginTick(DT, GameInputFrame(keysDown = keys))
        callScript("onTick", RotValue.FloatValue(DT))
        return host.events.drain()
    }

    public fun drawCommands(): List<DrawCommand> = host.render.commands()

    public fun drawnTexts(): List<String> = drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }

    public fun drainAudio(): List<AudioEvent> = host.audio.drain()

    /** Focused menu index owned by the script. */
    public fun focusIndex(): Long = longGlobal("focusIndex")

    public fun language(): Long = longGlobal("language")

    public fun highContrast(): Boolean = longGlobal("highContrast") == 1L

    public fun reducedMotion(): Boolean = longGlobal("reducedMotion") == 1L

    public fun textScale(): Double = (module.global("textScale") as? RotValue.FloatValue)?.value ?: 1.0

    public fun potions(): Long = longGlobal("potions")

    public fun gold(): Long = longGlobal("gold")

    public fun purchasesMade(): Long = longGlobal("purchasesMade")

    public fun shopCursor(): Long = longGlobal("shopCursor")

    public fun dialogueCursor(): Long = longGlobal("dialogueCursor")

    /** Last screen-reader announcement the script made. */
    public fun courtFavor(): Long = longGlobal("courtFavor")

    public fun courtEdict(): Long = longGlobal("courtEdict")

    public fun courtCursor(): Long = longGlobal("courtCursor")

    public fun edictsIssued(): Long = longGlobal("edictsIssued")

    public fun announcement(): String = (module.global("announcement") as? RotValue.StringValue)?.value ?: ""

    public fun summary(): String = (callScript("summary") as? RotValue.StringValue)?.value ?: ""

    public fun setGlobal(
        name: String,
        value: RotValue,
    ): Boolean = module.setGlobal(name, value)

    /** Hot-reloads the HUD script; focus/settings state is preserved. */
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

    private fun longGlobal(name: String): Long = (module.global(name) as? RotValue.IntValue)?.value ?: 0L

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
                error("UiHud script call '$name' failed: ${result.error.message}")
            }
        }

    public companion object {
        public const val DT: Double = 1.0 / 60.0
        public const val SCRIPT_RESOURCE: String = "/ui/hud.rot"

        public fun loadScriptResource(): String =
            UiRotHud::class.java
                .getResourceAsStream(SCRIPT_RESOURCE)
                ?.readBytes()
                ?.toString(Charsets.UTF_8)
                ?: error("missing UiHud script resource $SCRIPT_RESOURCE")
    }
}

/** Report of one scripted walk through every HUD screen. */
public data class UiRotHudReport(
    public val screensVisited: List<String>,
    public val announcements: List<String>,
    public val finalSummary: String,
    public val drawCommandCount: Int,
)

/**
 * Drives the Rotlang HUD through title -> settings -> inventory ->
 * shop -> achievements -> dialogue -> HUD
 * with scripted keys, the same flow the tests assert on. Deterministic.
 */
public fun runUiRotHudDemo(): UiRotHudReport {
    val hud = UiRotHud()
    val announcements = mutableListOf<String>()

    fun press(keys: Set<String>): List<GameEvent> {
        val events = hud.tick(keys)
        hud.tick()
        announcements +=
            events.filter { it.name == "announce" }.map { it.value.toString() }
        return events
    }
    val visited = mutableListOf<String>()
    hud.feedState(UiRotHud.Screen.TITLE, UiHudState(score = 250))
    press(emptySet())
    visited += "title"
    press(setOf("down"))
    press(setOf("down"))
    press(setOf("down"))
    press(setOf("enter"))
    hud.feedState(UiRotHud.Screen.SETTINGS)
    press(emptySet())
    visited += "settings"
    press(setOf("down"))
    press(setOf("down"))
    press(setOf("right"))
    hud.feedState(UiRotHud.Screen.INVENTORY)
    press(emptySet())
    visited += "inventory"
    press(setOf("enter"))
    hud.feedState(
        UiRotHud.Screen.SHOP,
        UiHudState(gold = 200, potions = 2),
    )
    press(emptySet())
    visited += "shop"
    press(setOf("enter"))
    hud.feedState(
        UiRotHud.Screen.ACHIEVEMENTS,
        UiHudState(achievementsUnlocked = 3),
    )
    press(emptySet())
    visited += "achievements"
    hud.feedState(UiRotHud.Screen.DIALOGUE)
    press(emptySet())
    visited += "dialogue"
    press(setOf("down"))
    press(setOf("enter"))
    hud.feedState(UiRotHud.Screen.HUD, UiHudState(score = 250, combo = 5))
    press(emptySet())
    visited += "hud"
    return UiRotHudReport(
        screensVisited = visited,
        announcements = announcements,
        finalSummary = hud.summary(),
        drawCommandCount = hud.drawCommands().size,
    )
}
