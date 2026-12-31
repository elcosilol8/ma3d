package dev.ma3d.sample.arena

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult

/**
 * Arena sample entry point: runs the autopilot for N ticks with a seed and
 * prints the final state hash. Same seed + ticks = same hash, always.
 *
 * Wave tuning lives in a Rotlang script (budget/health/speed curves), the
 * same way a designer would tweak it without recompiling the game.
 */
public val ARENA_TUNING_SCRIPT: String =
    """
    fn waveBudget(wave: Int) -> Int {
        var budget = 6 + wave * 4
        if (wave % 5 == 0) { budget += 10 }
        return budget
    }
    fn healthScale(wave: Int) -> Float {
        return 1.0 + (wave - 1) * 0.16
    }
    fn speedScale(wave: Int) -> Float {
        var scale = 1.0 + (wave - 1) * 0.03
        if (scale > 1.45) { scale = 1.45 }
        return scale
    }
    """.trimIndent()

/** Builds a [WaveTuner] backed by the Rotlang tuning script. */
public fun rotlangWaveTuner(scriptSource: String = ARENA_TUNING_SCRIPT): WaveTuner {
    val script = ScriptModule(HostRegistry())
    val loaded = script.load(scriptSource)
    check(loaded is LoadResult.Ok) { "arena tuning script failed to load: $loaded" }

    fun callInt(
        name: String,
        wave: Int,
    ): Long =
        when (val result = script.call(name, listOf(RotValue.IntValue(wave.toLong())))) {
            is VmResult.Ok -> (result.value as RotValue.IntValue).value
            is VmResult.Err -> error("tuning script $name failed: ${result.error.message}")
        }

    fun callFloat(
        name: String,
        wave: Int,
    ): Double =
        when (val result = script.call(name, listOf(RotValue.IntValue(wave.toLong())))) {
            is VmResult.Ok -> (result.value as RotValue.FloatValue).value
            is VmResult.Err -> error("tuning script $name failed: ${result.error.message}")
        }
    return WaveTuner { wave ->
        WaveTuning(
            budget = callInt("waveBudget", wave).toInt(),
            healthScale = callFloat("healthScale", wave).toFloat(),
            speedScale = callFloat("speedScale", wave).toFloat(),
        )
    }
}

/** Runs the autopilot headless; the reproducible core of the sample. */
public fun runArena(
    seed: Long = 42L,
    ticks: Int = 60 * 90,
): ArenaReport {
    require(ticks >= 0) { "ticks must be >= 0" }
    val game = ArenaGame(seed = seed, waveTuner = rotlangWaveTuner())
    var run = 0
    while (run < ticks && !game.isGameOver) {
        game.step(game.autopilotInput())
        run++
    }
    return game.report(run)
}

public fun main(args: Array<String>) {
    val seed = args.getOrNull(0)?.toLongOrNull() ?: 42L
    val ticks = args.getOrNull(1)?.toIntOrNull() ?: (60 * 90)
    val report = runArena(seed, ticks)
    println("ma3d arena-game (headless, deterministic autopilot)")
    println("seed=${report.seed} ticks=${report.ticksRun} wave=${report.wave} phase=${report.phase}")
    println("score=${report.score} playerHealth=${report.playerHealth} enemiesAlive=${report.enemiesAlive}")
    println(
        "kills=${report.stats.kills} accuracy=${report.stats.accuracy} " +
            "pickups=${report.stats.pickupsCollected} dashes=${report.stats.dashesUsed} " +
            "highestCombo=${report.stats.highestCombo} wavesCleared=${report.stats.wavesCleared}",
    )
    println("hud: ${report.hudLine}")
    println("stateHash=${report.stateHash}")
}
