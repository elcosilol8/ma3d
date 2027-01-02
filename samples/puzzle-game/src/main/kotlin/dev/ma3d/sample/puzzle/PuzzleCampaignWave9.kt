package dev.ma3d.sample.puzzle

/*
 * Wave-9 campaign extension: worlds 11-13 — the Ashen Court (the
 * Emberfall Act IV court, in 2D), Rotfall Sky (the arena flagship's
 * sky) and Shardhold Crown (the tower-defense crown road, D2 white
 * on black). Twelve hand-built levels appended to the forty of
 * waves 1-8, plus the challenge layer the campaign always lacked:
 * medals per level, star routes, world mastery and campaign grades.
 * Same design rules as [PuzzleCampaign]: key before door, switch
 * before bridge, stars are detours, and every level is completable
 * by the deterministic autopilot — a level it cannot finish does
 * not ship.
 */

public object PuzzleCampaignWave9 {
    /** Worlds 11-13, four levels each, in play order. */
    public val LEVELS: List<CampaignLevel> =
        listOf(
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "The Court Arrives",
                        parTicks = 60 * 60,
                        rows =
                            listOf(
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....K...........C..........D........",
                                "#################..##############D...G..",
                                "#################^^##############D######",
                                "#################################D######",
                            ),
                    ),
                world = 11,
                theme = PuzzleTheme.COURT,
                hint = "Banners up. Key first, opinions later.",
                starGate = 68,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Edict Bridge",
                        parTicks = 60 * 65,
                        rows =
                            listOf(
                                "........................................",
                                "...............*...........*............",
                                "..............###.........###...........",
                                "........................................",
                                "..P......S..........B.............G.....",
                                "##########================##############",
                                "##########^^^^^^^^^^^^^^^^##############",
                            ),
                    ),
                world = 11,
                theme = PuzzleTheme.COURT,
                hint = "The switch signs; the bridge obeys.",
                starGate = 70,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Tithe Vault",
                        parTicks = 60 * 70,
                        rows =
                            listOf(
                                "........................................",
                                ".........................*..............",
                                "........................###.............",
                                "........................................",
                                "..P......B..........K.............D.....",
                                "#################..##############D...G..",
                                "#################..#####################",
                            ),
                    ),
                world = 11,
                theme = PuzzleTheme.COURT,
                hint = "Crates are stairs; the Court counts stars.",
                starGate = 72,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Duel Platform",
                        parTicks = 60 * 75,
                        rows =
                            listOf(
                                "........................................",
                                ".....**...........*...........**........",
                                "....####.........###.........####.......",
                                "........................................",
                                "..P..K.S.............C....B.......D.....",
                                "#########=====###################D...G..",
                                "#########^^^^^###################D######",
                                "#################################D######",
                            ),
                    ),
                world = 11,
                theme = PuzzleTheme.COURT,
                hint = "One champion, one clock, no hiding.",
                starGate = 74,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Rotfall Ascent",
                        parTicks = 60 * 65,
                        rows =
                            listOf(
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....K...........C..........D........",
                                "#################..##############D...G..",
                                "#################^^##############D######",
                                "#################################D######",
                            ),
                    ),
                world = 12,
                theme = PuzzleTheme.ROTFALL,
                hint = "The sky fell here. Climb the pieces.",
                starGate = 76,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Pylon Road",
                        parTicks = 60 * 70,
                        rows =
                            listOf(
                                "........................................",
                                "...............*...........*............",
                                "..............###.........###...........",
                                "........................................",
                                "..P......S..........B.............G.....",
                                "##########================##############",
                                "##########^^^^^^^^^^^^^^^^##############",
                            ),
                    ),
                world = 12,
                theme = PuzzleTheme.ROTFALL,
                hint = "Stand in the light; cross on the bridge.",
                starGate = 78,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Contract Vault",
                        parTicks = 60 * 75,
                        rows =
                            listOf(
                                "........................................",
                                ".........................*..............",
                                "........................###.............",
                                "........................................",
                                "..P......B..........K.............D.....",
                                "#################..##############D...G..",
                                "#################..#####################",
                            ),
                    ),
                world = 12,
                theme = PuzzleTheme.ROTFALL,
                hint = "Same vault, same contract, every run.",
                starGate = 80,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Echo Arena",
                        parTicks = 60 * 80,
                        rows =
                            listOf(
                                "........................................",
                                ".....**...........*...........**........",
                                "....####.........###.........####.......",
                                "........................................",
                                "..P..K.S.............C....B.......D.....",
                                "#########=====###################D...G..",
                                "#########^^^^^###################D######",
                                "#################################D######",
                            ),
                    ),
                world = 12,
                theme = PuzzleTheme.ROTFALL,
                hint = "The arena echoes. Answer once, cleanly.",
                starGate = 82,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Shardhold Crown",
                        parTicks = 60 * 70,
                        rows =
                            listOf(
                                "........................................",
                                "..........*.................*...........",
                                ".........###...............###..........",
                                "........................................",
                                "..P.....K...........C..........D........",
                                "#################..##############D...G..",
                                "#################^^##############D######",
                                "#################################D######",
                            ),
                    ),
                world = 13,
                theme = PuzzleTheme.CROWN,
                hint = "White on black: the D2 crown road.",
                starGate = 84,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Champion Bridge",
                        parTicks = 60 * 75,
                        rows =
                            listOf(
                                "........................................",
                                "...............*...........*............",
                                "..............###.........###...........",
                                "........................................",
                                "..P......S..........B.............G.....",
                                "##########================##############",
                                "##########^^^^^^^^^^^^^^^^##############",
                            ),
                    ),
                world = 13,
                theme = PuzzleTheme.CROWN,
                hint = "Champions cross here. So do you.",
                starGate = 86,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Vault Loan",
                        parTicks = 60 * 80,
                        rows =
                            listOf(
                                "........................................",
                                ".........................*..............",
                                "........................###.............",
                                "........................................",
                                "..P......B..........K.............D.....",
                                "#################..##############D...G..",
                                "#################..#####################",
                            ),
                    ),
                world = 13,
                theme = PuzzleTheme.CROWN,
                hint = "Borrow the key. Repay in stars.",
                starGate = 88,
            ),
            CampaignLevel(
                definition =
                    LevelDef(
                        name = "Two Flames, Crowned",
                        parTicks = 60 * 90,
                        rows =
                            listOf(
                                "........................................",
                                ".....**...........*...........**........",
                                "....####.........###.........####.......",
                                "........................................",
                                "..P..K.S.............C....B.......D.....",
                                "#########=====###################D...G..",
                                "#########^^^^^###################D######",
                                "#################################D######",
                            ),
                    ),
                world = 13,
                theme = PuzzleTheme.CROWN,
                hint = "The last door knows both flames.",
                starGate = 90,
            ),
        )

    public fun worldName(world: Int): String =
        when (world) {
            11 -> "Ashen Court"
            12 -> "Rotfall Sky"
            13 -> "Shardhold Crown"
            else -> PuzzleCampaign.themeOfWorld(world).displayName
        }

    public fun worldRule(world: Int): String =
        when (world) {
            11 -> "Edicts: favour and price, in platform form."
            12 -> "Pylons and contracts under a fallen sky."
            13 -> "The crown road: champions, loans, white on black."
            else -> ""
        }

    public fun levelsInWorld(world: Int): List<CampaignLevel> = LEVELS.filter { it.world == world }
}

/** Medal a completed level earns; [NONE] until it is completed. */
public enum class PuzzleMedal {
    NONE,
    BRONZE,
    SILVER,
    GOLD,
    PLATINUM,
}

/** Challenge verdict for one level result. */
public data class ChallengeVerdict(
    public val levelName: String,
    public val medal: PuzzleMedal,
    public val score: Int,
    public val beatPar: Boolean,
    public val flawless: Boolean,
    public val allStars: Boolean,
    public val summary: String,
)

/** Mastery of one world: levels done, stars, medals, flawless runs. */
public data class WorldMastery(
    public val world: Int,
    public val worldName: String,
    public val levelsCompleted: Int,
    public val levelsTotal: Int,
    public val starsCollected: Int,
    public val starsAvailable: Int,
    public val goldOrBetter: Int,
    public val flawlessLevels: Int,
    public val mastered: Boolean,
)

/**
 * The challenge layer: deterministic scoring over [LevelResult]s.
 * No RNG, no wall clock — the same result always earns the same
 * medal, so replays and CI agree on what "good" means.
 */
public object PuzzleChallenges {
    public const val POINTS_COMPLETION: Int = 100
    public const val POINTS_PAR: Int = 40
    public const val POINTS_FLAWLESS: Int = 30
    public const val POINTS_PER_STAR: Int = 10
    public const val POINTS_ALL_STARS: Int = 20

    public fun scoreOf(result: LevelResult): Int {
        if (!result.completed) return result.starsCollected * POINTS_PER_STAR
        var score = POINTS_COMPLETION
        if (result.beatPar) score += POINTS_PAR
        if (result.deaths == 0) score += POINTS_FLAWLESS
        score += result.starsCollected * POINTS_PER_STAR
        if (result.starsTotal > 0 && result.starsCollected >= result.starsTotal) {
            score += POINTS_ALL_STARS
        }
        return score
    }

    public fun maxScoreOf(level: CampaignLevel): Int {
        val stars = level.definition.rows.sumOf { row -> row.count { it == '*' } }
        return POINTS_COMPLETION + POINTS_PAR + POINTS_FLAWLESS +
            stars * POINTS_PER_STAR + if (stars > 0) POINTS_ALL_STARS else 0
    }

    public fun medalFor(
        result: LevelResult,
        level: CampaignLevel,
    ): PuzzleMedal {
        if (!result.completed) return PuzzleMedal.NONE
        val fraction = scoreOf(result).toDouble() / maxScoreOf(level)
        return when {
            fraction >= 0.95 -> PuzzleMedal.PLATINUM
            fraction >= 0.80 -> PuzzleMedal.GOLD
            fraction >= 0.60 -> PuzzleMedal.SILVER
            else -> PuzzleMedal.BRONZE
        }
    }

    public fun verdict(
        result: LevelResult,
        level: CampaignLevel,
    ): ChallengeVerdict {
        val medal = medalFor(result, level)
        val flawless = result.completed && result.deaths == 0
        val allStars = result.starsTotal > 0 && result.starsCollected >= result.starsTotal
        val summary =
            buildString {
                append(level.name)
                append(": ")
                append(medal.name.lowercase())
                append(" (")
                append(scoreOf(result))
                append("/")
                append(maxScoreOf(level))
                append(")")
                if (result.beatPar) append(" par")
                if (flawless) append(" flawless")
                if (allStars) append(" all-stars")
            }
        return ChallengeVerdict(
            levelName = level.name,
            medal = medal,
            score = scoreOf(result),
            beatPar = result.beatPar,
            flawless = flawless,
            allStars = allStars,
            summary = summary,
        )
    }

    /** Star tile positions (x, y) in reading order: the star route. */
    public fun starRoute(level: CampaignLevel): List<Pair<Int, Int>> {
        val route = mutableListOf<Pair<Int, Int>>()
        for ((y, row) in level.definition.rows.withIndex()) {
            for ((x, tile) in row.withIndex()) {
                if (tile == '*') route += x to y
            }
        }
        return route
    }

    /** Whether the star gate of [levelIndex] is met by [totalStars]. */
    public fun gateMet(
        levelIndex: Int,
        totalStars: Int,
    ): Boolean {
        if (levelIndex !in PuzzleCampaign.LEVELS.indices) return false
        return totalStars >= PuzzleCampaign.LEVELS[levelIndex].starGate
    }

    /** Stars still needed for the next locked gate, or 0 when open. */
    public fun starsToNextGate(
        fromLevelIndex: Int,
        totalStars: Int,
    ): Int {
        for (index in fromLevelIndex until PuzzleCampaign.LEVELS.size) {
            val gate = PuzzleCampaign.LEVELS[index].starGate
            if (totalStars < gate) return gate - totalStars
        }
        return 0
    }

    public fun worldMastery(
        world: Int,
        results: List<LevelResult>,
    ): WorldMastery {
        val levels = PuzzleCampaign.levelsInWorld(world)
        val byName = results.associateBy { it.levelName }
        var completed = 0
        var stars = 0
        var goldOrBetter = 0
        var flawless = 0
        for (level in levels) {
            val result = byName[level.name] ?: continue
            if (result.completed) completed++
            stars += result.starsCollected
            val medal = medalFor(result, level)
            if (medal == PuzzleMedal.GOLD || medal == PuzzleMedal.PLATINUM) goldOrBetter++
            if (result.completed && result.deaths == 0) flawless++
        }
        val available = PuzzleCampaign.starsAvailableInWorld(world)
        return WorldMastery(
            world = world,
            worldName = PuzzleCampaignWave9.worldName(world),
            levelsCompleted = completed,
            levelsTotal = levels.size,
            starsCollected = stars,
            starsAvailable = available,
            goldOrBetter = goldOrBetter,
            flawlessLevels = flawless,
            mastered = levels.isNotEmpty() && completed == levels.size && stars >= available,
        )
    }

    /**
     * Campaign grade letter from a full report: S/A/B/C/D. Finishing
     * every level is at least a C — stars raise the grade, they do
     * not gate it — and D means the campaign was not completed.
     */
    public fun campaignGrade(report: CampaignReport): String {
        if (!report.allCompleted) return "D"
        val fraction =
            if (report.starsAvailable == 0) {
                1.0
            } else {
                report.totalStars.toDouble() / report.starsAvailable
            }
        return when {
            fraction >= 0.90 && report.totalDeaths == 0 -> "S"
            fraction >= 0.75 -> "A"
            fraction >= 0.50 -> "B"
            else -> "C"
        }
    }

    /** One-line challenge summary for HUD, Studio and CI logs. */
    public fun summaryLine(report: CampaignReport): String =
        "campaign grade=" + campaignGrade(report) +
            " levels=" + report.levels.count { it.completed } + "/" + report.levels.size +
            " stars=" + report.totalStars + "/" + report.starsAvailable +
            " deaths=" + report.totalDeaths +
            " hash=" + report.stateHash
}
