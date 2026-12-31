package dev.ma3d.sample.puzzle

/**
 * Puzzle Platforms sample entry point: the autopilot plays all levels
 * headless and prints per-level results plus the final state hash.
 * Same seed = same hash, always.
 */
public fun main(args: Array<String>) {
    val seed = args.getOrNull(0)?.toLongOrNull() ?: 42L
    val report = runPuzzle(seed)
    println("ma3d puzzle-game (headless, deterministic autopilot)")
    for (level in report.levels) {
        println(
            "level ${level.levelIndex + 1} '${level.levelName}': " +
                "completed=${level.completed} ticks=${level.ticks} deaths=${level.deaths} " +
                "stars=${level.starsCollected}/${level.starsTotal} beatPar=${level.beatPar}",
        )
    }
    println(
        "totalTicks=${report.totalTicks} totalDeaths=${report.totalDeaths} " +
            "totalStars=${report.totalStars} allCompleted=${report.allCompleted}",
    )
    println("stateHash=${report.stateHash}")
    println("save:")
    print(report.saveText)
}
