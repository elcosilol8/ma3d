package dev.ma3d.sample.emberfall

import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.stdlib.RotlangStdlib
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ReloadResult
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult

/**
 * Rotlang gameplay scripts for Emberfall: enemy tuning, rewards, loot,
 * boss phases and wave budgets live in script, using the stdlib game
 * library (`damageFalloff`, `waveBudget`, `xpForLevel`, `curveSample`...)
 * so a designer can retune without recompiling.
 *
 * Hot reload is a first-class path: [EmberfallScripts.hotReload] swaps the
 * tuning mid-run while preserving the mutable `difficulty` global, exactly
 * the workflow the script module was built for. Every call is counted and
 * charged to the profiler's script budget by the game; a failing script
 * call falls back to a documented default instead of crashing the run,
 * and the failure is recorded in [EmberfallScripts.lastError].
 */

public val EMBERFALL_TUNING_SCRIPT: String =
    """
    var difficulty = 1.0
    var bossEnrages = 0

    fn enemyHealth(kind: Int, level: Int) -> Float {
        var base = 34.0
        if (kind == 3) { base = 52.0 }
        if (kind == 4) { base = 40.0 }
        if (kind == 5) { base = 150.0 }
        if (kind == 6) { base = 720.0 }
        return base * (1.0 + (level - 1) * 0.24) * difficulty
    }

    fn enemyDamage(kind: Int, level: Int) -> Float {
        var base = 7.0
        if (kind == 3) { base = 9.0 }
        if (kind == 4) { base = 12.0 }
        if (kind == 5) { base = 18.0 }
        if (kind == 6) { base = 26.0 }
        return base * (1.0 + (level - 1) * 0.15) * difficulty
    }

    fn enemySpeed(kind: Int) -> Float {
        var speed = 2.6
        if (kind == 3) { speed = 2.2 }
        if (kind == 4) { speed = 3.9 }
        if (kind == 5) { speed = 1.8 }
        if (kind == 6) { speed = 2.1 }
        return speed
    }

    fn enemyArmor(kind: Int) -> Float {
        var armor = 4.0
        if (kind == 5) { armor = 38.0 }
        if (kind == 6) { armor = 55.0 }
        return armor
    }

    fn xpReward(kind: Int, level: Int) -> Int {
        var base = 14
        if (kind == 3) { base = 20 }
        if (kind == 4) { base = 24 }
        if (kind == 5) { base = 55 }
        if (kind == 6) { base = 400 }
        return base + (level - 1) * 4
    }

    fn goldReward(kind: Int, level: Int) -> Int {
        var base = 4
        if (kind == 5) { base = 30 }
        if (kind == 6) { base = 250 }
        return base + level * 2
    }

    fn lootChance(kind: Int) -> Float {
        var chance = 0.30
        if (kind == 5) { chance = 0.85 }
        if (kind == 6) { chance = 1.0 }
        return chance
    }

    fn questRewardGold(questIndex: Int) -> Int {
        var gold = 40
        if (questIndex == 1) { gold = 70 }
        if (questIndex == 2) { gold = 120 }
        if (questIndex == 3) { gold = 300 }
        return gold
    }

    fn questRewardXp(questIndex: Int) -> Int {
        var xp = 60
        if (questIndex == 1) { xp = 110 }
        if (questIndex == 2) { xp = 180 }
        if (questIndex == 3) { xp = 500 }
        return xp
    }

    fn bossPhase(healthFraction: Float) -> Int {
        if (healthFraction > 0.66) { return 1 }
        if (healthFraction > 0.33) { return 2 }
        return 3
    }

    fn bossSpeedMultiplier(phase: Int) -> Float {
        return curveSample([1.0, 1.0, 2.0, 1.25, 3.0, 1.55], phase * 1.0)
    }

    fn boltDamage(level: Int, distance: Float) -> Float {
        var base = 24.0 + (level - 1) * 3.0
        return base * damageFalloff(distance, 9.0, 28.0, 0.35)
    }

    fn meleeDamage(level: Int, combo: Int) -> Float {
        var base = 17.0 + (level - 1) * 2.2
        return base * comboMultiplier(combo * 1.0, 0.08, 1.8)
    }

    fn heroXpForLevel(level: Int) -> Float {
        return xpForLevel(level * 1.0, 90.0, 1.45)
    }

    fn nightBudget(night: Int) -> Float {
        return waveBudget(night * 1.0, 7.0, 3.0, 3.0, 6.0, 30.0)
    }

    fn threatOf(damageDealt: Float, proximity: Float, healthFraction: Float) -> Float {
        return threatScore(damageDealt, proximity, healthFraction)
    }
    """.trimIndent()

/** Outcome of a hot-reload attempt, for reports and tests. */
public data class ScriptReloadOutcome(
    public val reloaded: Boolean,
    public val preservedGlobals: List<String>,
    public val error: String?,
)

public class EmberfallScripts(
    scriptSource: String = EMBERFALL_TUNING_SCRIPT,
    seed: Long = 42L,
) {
    private val host: HostRegistry = HostRegistry()
    private val module: ScriptModule
    private val logLines: MutableList<String> = mutableListOf()

    public var callCount: Long = 0L
        private set

    public var failureCount: Long = 0L
        private set

    public var lastError: String? = null
        private set

    public var reloadCount: Int = 0
        private set

    init {
        RotlangStdlib.registerAll(host, randomSeed = seed)
        host.register(
            HostSignature(
                "gameLog",
                listOf(HostParameter("message", "String")),
                "Unit",
            ),
        ) { args ->
            logLines.add((args[0] as RotValue.StringValue).value)
            RotValue.UnitValue
        }
        module = ScriptModule(host)
        when (val loaded = module.load(scriptSource)) {
            is LoadResult.Ok -> Unit
            is LoadResult.CompileFailed ->
                error("emberfall tuning script failed to compile: ${loaded.errors}")
            is LoadResult.RuntimeFailed ->
                error("emberfall tuning script failed to initialize: ${loaded.error}")
        }
    }

    public fun logLines(): List<String> = logLines.toList()

    public fun functionNames(): List<String> = module.functionNames()

    /** Current script difficulty multiplier (mutable global, hot-reload safe). */
    public fun difficulty(): Double = (module.global("difficulty") as? RotValue.FloatValue)?.value ?: 1.0

    /** Restores the difficulty global from a save game. */
    public fun setDifficulty(value: Double) {
        module.setGlobal("difficulty", RotValue.FloatValue(value))
    }

    /** Boss enrage counter global, for save games. */
    public fun bossEnrages(): Long = (module.global("bossEnrages") as? RotValue.IntValue)?.value ?: 0L

    /** Restores the boss enrage counter from a save game. */
    public fun setBossEnrages(value: Long) {
        module.setGlobal("bossEnrages", RotValue.IntValue(value))
    }

    /**
     * Hot-reloads tuning from [source]. Mutable globals (difficulty,
     * bossEnrages) survive; a broken script keeps the old tuning running
     * and reports the error instead of taking the game down.
     */
    public fun hotReload(source: String): ScriptReloadOutcome =
        when (val result = module.reloadIfChanged(source)) {
            is ReloadResult.Unchanged ->
                ScriptReloadOutcome(reloaded = false, preservedGlobals = emptyList(), error = null)
            is ReloadResult.Reloaded -> {
                reloadCount++
                ScriptReloadOutcome(true, result.preservedGlobals, null)
            }
            is ReloadResult.CompileFailed -> {
                failureCount++
                val message = result.errors.joinToString("; ") { it.toString() }
                lastError = message
                ScriptReloadOutcome(false, emptyList(), message)
            }
            is ReloadResult.RuntimeFailed -> {
                failureCount++
                val message = result.error.toString()
                lastError = message
                ScriptReloadOutcome(false, emptyList(), message)
            }
        }

    private fun callFloat(
        name: String,
        arguments: List<RotValue>,
        fallback: Double,
    ): Double {
        callCount++
        return when (val result = module.call(name, arguments)) {
            is VmResult.Ok ->
                when (val value = result.value) {
                    is RotValue.FloatValue -> value.value
                    is RotValue.IntValue -> value.value.toDouble()
                    else -> fallback
                }
            is VmResult.Err -> {
                failureCount++
                lastError = "$name: ${result.error}"
                fallback
            }
        }
    }

    private fun callInt(
        name: String,
        arguments: List<RotValue>,
        fallback: Long,
    ): Long {
        callCount++
        return when (val result = module.call(name, arguments)) {
            is VmResult.Ok ->
                when (val value = result.value) {
                    is RotValue.IntValue -> value.value
                    is RotValue.FloatValue -> value.value.toLong()
                    else -> fallback
                }
            is VmResult.Err -> {
                failureCount++
                lastError = "$name: ${result.error}"
                fallback
            }
        }
    }

    private fun ints(vararg values: Int): List<RotValue> = values.map { RotValue.IntValue(it.toLong()) }

    public fun enemyHealth(
        kind: ActorKind,
        level: Int,
    ): Float = callFloat("enemyHealth", ints(kind.scriptIndex, level), 40.0).toFloat()

    public fun enemyDamage(
        kind: ActorKind,
        level: Int,
    ): Float = callFloat("enemyDamage", ints(kind.scriptIndex, level), 8.0).toFloat()

    public fun enemySpeed(kind: ActorKind): Float = callFloat("enemySpeed", ints(kind.scriptIndex), 2.5).toFloat()

    public fun enemyArmor(kind: ActorKind): Float = callFloat("enemyArmor", ints(kind.scriptIndex), 0.0).toFloat()

    public fun xpReward(
        kind: ActorKind,
        level: Int,
    ): Int = callInt("xpReward", ints(kind.scriptIndex, level), 10L).toInt()

    public fun goldReward(
        kind: ActorKind,
        level: Int,
    ): Int = callInt("goldReward", ints(kind.scriptIndex, level), 5L).toInt()

    public fun lootChance(kind: ActorKind): Float = callFloat("lootChance", ints(kind.scriptIndex), 0.25).toFloat()

    public fun questRewardGold(questIndex: Int): Int = callInt("questRewardGold", ints(questIndex), 25L).toInt()

    public fun questRewardXp(questIndex: Int): Int = callInt("questRewardXp", ints(questIndex), 50L).toInt()

    public fun bossPhase(healthFraction: Float): Int =
        callInt(
            "bossPhase",
            listOf(RotValue.FloatValue(healthFraction.toDouble())),
            1L,
        ).toInt().coerceIn(1, 3)

    public fun bossSpeedMultiplier(phase: Int): Float = callFloat("bossSpeedMultiplier", ints(phase), 1.0).toFloat()

    public fun boltDamage(
        heroLevel: Int,
        distance: Float,
    ): Float =
        callFloat(
            "boltDamage",
            listOf(
                RotValue.IntValue(heroLevel.toLong()),
                RotValue.FloatValue(distance.toDouble()),
            ),
            20.0,
        ).toFloat()

    public fun meleeDamage(
        heroLevel: Int,
        combo: Int,
    ): Float = callFloat("meleeDamage", ints(heroLevel, combo), 15.0).toFloat()

    public fun heroXpForLevel(level: Int): Int = callFloat("heroXpForLevel", ints(level), 100.0).toInt().coerceAtLeast(1)

    public fun nightBudget(night: Int): Int = callFloat("nightBudget", ints(night), 8.0).toInt().coerceAtLeast(1)

    public fun threatOf(
        damageDealt: Float,
        proximity01: Float,
        healthFraction: Float,
    ): Float =
        callFloat(
            "threatOf",
            listOf(
                RotValue.FloatValue(damageDealt.toDouble()),
                RotValue.FloatValue(proximity01.toDouble()),
                RotValue.FloatValue(healthFraction.toDouble()),
            ),
            0.0,
        ).toFloat()
}
