package dev.ma3d.sample.emberfall.rot

import dev.ma3d.sample.emberfall.coop.CoopSession
import dev.ma3d.sample.emberfall.coop.EmberfallRotAutopilot
import dev.ma3d.sample.emberfall.coop.PlayerInput

/**
 * Headless demo of Emberfall (Rotlang edition) co-op: two autopilot heroes
 * play through a [CoopSession] with simulated remote latency, so the run
 * exercises input delay, prediction and rollback, then verifies the
 * recorded replay offline. Same seed = same hash, always.
 *
 * Usage: `EmberfallRotMainKt [seed] [ticks] [latencyTicks]`
 */
public fun runEmberfallRotDemo(
    seed: Long = EmberfallRotHost.DEFAULT_SEED,
    ticks: Int = 60 * 120,
    latencyTicks: Int = 5,
): EmberfallRotDemoReport {
    val game = EmberfallRotHost(seed = seed)
    val session = CoopSession(game, localPlayer = 1, inputDelay = 2)
    val autopilot = EmberfallRotAutopilot()
    val pendingRemote = ArrayDeque<Pair<Long, PlayerInput>>()
    repeat(ticks) { tick ->
        val (first, second) = autopilot.inputs(game)
        pendingRemote.addLast(tick.toLong() to second)
        if (pendingRemote.size > latencyTicks) {
            val (remoteTick, remoteInput) = pendingRemote.removeFirst()
            session.receiveRemote(remoteTick, remoteInput)
        }
        session.advance(first)
    }
    while (pendingRemote.isNotEmpty()) {
        val (remoteTick, remoteInput) = pendingRemote.removeFirst()
        session.receiveRemote(remoteTick, remoteInput)
    }
    val replay = session.recordedReplay(seed)
    return EmberfallRotDemoReport(
        seed = seed,
        ticks = ticks,
        summary = game.summary(),
        stateHash = game.stateHash(),
        rollbacks = session.stats.rollbacks,
        mispredictions = session.stats.mispredictions,
        maxRollbackDepth = session.stats.maxRollbackDepth,
        replayVerified = replay.verify { EmberfallRotHost(seed = it) },
    )
}

/** Result of [runEmberfallRotDemo], printed by [main]. */
public data class EmberfallRotDemoReport(
    public val seed: Long,
    public val ticks: Int,
    public val summary: String,
    public val stateHash: String,
    public val rollbacks: Int,
    public val mispredictions: Int,
    public val maxRollbackDepth: Int,
    public val replayVerified: Boolean,
) {
    public fun summaryLine(): String =
        "emberfall-rot seed=$seed ticks=$ticks $summary " +
            "rollbacks=$rollbacks mispredictions=$mispredictions " +
            "maxDepth=$maxRollbackDepth replayVerified=$replayVerified " +
            "hash=$stateHash"
}

public fun main(args: Array<String>) {
    val seed = args.getOrNull(0)?.toLongOrNull() ?: EmberfallRotHost.DEFAULT_SEED
    val ticks = args.getOrNull(1)?.toIntOrNull() ?: (60 * 120)
    val latency = args.getOrNull(2)?.toIntOrNull() ?: 5
    val report = runEmberfallRotDemo(seed, ticks, latency)
    println("ma3d emberfall (Rotlang edition, deterministic co-op autopilot)")
    println(report.summaryLine())
}
