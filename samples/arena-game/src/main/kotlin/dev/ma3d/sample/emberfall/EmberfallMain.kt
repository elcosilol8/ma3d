package dev.ma3d.sample.emberfall

import dev.ma3d.gameplay.FixedStepLoop
import dev.ma3d.gameplay.ReplayLog
import dev.ma3d.gameplay.ReplayRecorder
import dev.ma3d.gameplay.ReplayVerdict
import dev.ma3d.gameplay.ReplayVerifier

/**
 * Emberfall entry points: headless autopilot run, replay recording and
 * verification, and a frame-sliced run proving the fixed-step loop makes
 * refresh rate irrelevant to simulation outcome.
 *
 * Run with: `java -cp <arena-game classes> dev.ma3d.sample.emberfall.EmberfallMainKt [seed] [ticks]`
 * (the module's application main remains the Arena sample; splitting
 * Emberfall into its own sample module is an integrator task).
 *
 * [runEmberfall] is the reproducible core: autopilot, headless, fixed tick.
 */
public fun runEmberfall(
    seed: Long = 42L,
    ticks: Int = 60 * 240,
    config: EmberfallConfig = EmberfallConfig(),
): EmberfallReport {
    require(ticks >= 0) { "ticks must be >= 0" }
    val game = EmberfallGame(seed = seed, config = config)
    val autopilot = EmberfallAutopilot()
    var run = 0L
    while (run < ticks && !game.isFinished) {
        game.step(EmberfallInputCodec.quantized(autopilot.input(game)))
        run++
    }
    return game.report(run)
}

/** Records an autopilot run as a replay (inputs + per-tick state hashes). */
public fun recordEmberfallReplay(
    seed: Long = 42L,
    ticks: Int = 60 * 240,
    config: EmberfallConfig = EmberfallConfig(),
): ReplayLog<EmberfallInput> {
    require(ticks >= 0) { "ticks must be >= 0" }
    val game = EmberfallGame(seed = seed, config = config)
    val autopilot = EmberfallAutopilot()
    val recorder = ReplayRecorder(seed, EmberfallInputCodec)
    var run = 0
    while (run < ticks && !game.isFinished) {
        val input = EmberfallInputCodec.quantized(autopilot.input(game))
        game.step(input)
        recorder.record(input, game.stateHash())
        run++
    }
    return recorder.finish()
}

/** Re-runs a recorded replay from its seed and verifies every tick hash. */
public fun verifyEmberfallReplay(
    replay: ReplayLog<EmberfallInput>,
    config: EmberfallConfig = EmberfallConfig(),
): ReplayVerdict {
    val game = EmberfallGame(seed = replay.seed, config = config)
    return ReplayVerifier.verify(replay) { _, input ->
        game.step(input)
        game.stateHash()
    }
}

/**
 * Runs the same simulation presented at [framesPerSecond] render frames:
 * the fixed-step loop converts frame time to whole ticks, so the final
 * hash must match the direct tick run for the same simulated duration.
 */
public fun runEmberfallAtFrameRate(
    seed: Long = 42L,
    simulatedSeconds: Double = 60.0,
    framesPerSecond: Double = 30.0,
    config: EmberfallConfig = EmberfallConfig(),
): EmberfallReport {
    require(simulatedSeconds > 0.0) { "simulatedSeconds must be > 0" }
    require(framesPerSecond > 0.0) { "framesPerSecond must be > 0" }
    val game = EmberfallGame(seed = seed, config = config)
    val autopilot = EmberfallAutopilot()
    val loop = FixedStepLoop(stepSeconds = 1.0 / 60.0, maxStepsPerFrame = 8)
    val frameSeconds = 1.0 / framesPerSecond
    var elapsed = 0.0
    while (elapsed < simulatedSeconds - 1e-9 && !game.isFinished) {
        loop.advance(frameSeconds) {
            game.step(EmberfallInputCodec.quantized(autopilot.input(game)))
        }
        elapsed += frameSeconds
    }
    return game.report(game.tick)
}

public fun main(args: Array<String>) {
    val seed = args.getOrNull(0)?.toLongOrNull() ?: 42L
    val ticks = args.getOrNull(1)?.toIntOrNull() ?: (60 * 240)
    val game = EmberfallGame(seed = seed)
    println("ma3d emberfall (headless, deterministic autopilot)")
    println(game.map.renderAscii(game.heroPosition))
    val autopilot = EmberfallAutopilot()
    var run = 0L
    while (run < ticks && !game.isFinished) {
        game.step(EmberfallInputCodec.quantized(autopilot.input(game)))
        run++
    }
    val report = game.report(run)
    println(report.summaryLine())
    println(
        "kills=${report.stats.kills} quests=${report.questsTurnedIn}/4 " +
            "shards=${report.stats.shardsCollected} swings=${report.stats.swings} " +
            "hit=${report.stats.swingsHit} bolts=${report.stats.boltsCast} " +
            "potions=${report.stats.potionsUsed}",
    )
    println("journal: ${report.journal}")
    println(report.profilerReport)
    println(report.budgetReport)
    println(report.replicationReport)
    println(report.replicaDivergence)
    println(report.animReport)
    println("stateHash=${report.stateHashHex}")
}
