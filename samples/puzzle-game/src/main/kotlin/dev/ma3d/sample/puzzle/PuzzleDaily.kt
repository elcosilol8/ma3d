package dev.ma3d.sample.puzzle

/*
 * Daily challenge + medals for the 2D flagship (wave 6).
 *
 * The daily is a pure function of the date key: every player, peer and
 * replay derives the same level and modifier from "YYYY-MM-DD" with no
 * server involved, which keeps the sample's determinism promise. Medals
 * grade a finished attempt against par; the streak tracker persists in
 * its own tiny versioned text so it can migrate independently of the
 * main save.
 */

/** Twist applied to today's level. */
public enum class DailyModifier(
    public val displayName: String,
    public val description: String,
) {
    NONE("Classic", "Finish the level, any way you like."),
    NO_DEATH("Flawless", "Finish without dying."),
    STAR_HUNT("Star Hunt", "Finish holding every star."),
    SPEED("Speedrun", "Finish under par."),
    GHOST_RACE("Ghost Race", "Beat your best time on this level."),
}

/** Medal grade for a finished attempt, best first. */
public enum class Medal(
    public val displayName: String,
) {
    GOLD("Gold"),
    SILVER("Silver"),
    BRONZE("Bronze"),
    NONE("No medal"),
}

/** Today's challenge: which level, which twist, what counts as done. */
public data class DailyChallenge(
    public val dateKey: String,
    public val levelIndex: Int,
    public val modifier: DailyModifier,
    public val seed: Long,
) {
    public val level: CampaignLevel get() = PuzzleCampaign.LEVELS[levelIndex]

    /** Whether [result] satisfies the modifier (ghost needs a best time). */
    public fun isSatisfiedBy(
        result: LevelResult,
        bestTicks: Int?,
    ): Boolean {
        if (!result.completed || result.levelIndex != levelIndex) return false
        return when (modifier) {
            DailyModifier.NONE -> true
            DailyModifier.NO_DEATH -> result.deaths == 0
            DailyModifier.STAR_HUNT -> result.starsCollected >= result.starsTotal
            DailyModifier.SPEED -> result.beatPar
            DailyModifier.GHOST_RACE -> bestTicks == null || result.ticks < bestTicks
        }
    }
}

public object PuzzleDaily {
    /**
     * Derives the challenge for [dateKey] ("YYYY-MM-DD"). The hash is
     * FNV-1a over the key, stable across platforms and runs; the level
     * and modifier come from different hash lanes so consecutive days do
     * not march through the campaign in lockstep.
     */
    public fun forDate(dateKey: String): DailyChallenge {
        require(dateKey.matches(Regex("""\d{4}-\d{2}-\d{2}"""))) {
            "dateKey must be YYYY-MM-DD, was $dateKey"
        }
        var hash = -3750763034362895579L
        for (char in dateKey) {
            hash = hash xor char.code.toLong()
            hash *= 1099511628211L
        }
        val levelIndex =
            ((hash ushr 8) % PuzzleCampaign.levelCount())
                .toInt()
                .let { if (it < 0) it + PuzzleCampaign.levelCount() else it }
        val modifier =
            DailyModifier.entries[
                ((hash ushr 24) % DailyModifier.entries.size)
                    .toInt()
                    .let { if (it < 0) it + DailyModifier.entries.size else it },
            ]
        return DailyChallenge(
            dateKey = dateKey,
            levelIndex = levelIndex,
            modifier = modifier,
            seed = hash,
        )
    }

    /** Challenges for [days] consecutive keys starting at [firstDateKey]. */
    public fun upcoming(
        firstDateKey: String,
        days: Int,
    ): List<DailyChallenge> {
        require(days > 0) { "days must be positive" }
        val parts = firstDateKey.split("-").map { it.toInt() }
        require(parts.size == 3) { "dateKey must be YYYY-MM-DD" }
        return (0 until days).map { offset ->
            forDate(dateKeyPlusDays(parts[0], parts[1], parts[2], offset))
        }
    }

    /**
     * Date arithmetic without java.time (the sample stays portable):
     * proleptic Gregorian month lengths with the leap rule.
     */
    public fun dateKeyPlusDays(
        year: Int,
        month: Int,
        day: Int,
        offset: Int,
    ): String {
        var y = year
        var m = month
        var d = day + offset
        while (true) {
            val monthLength = daysInMonth(y, m)
            if (d <= monthLength) break
            d -= monthLength
            m++
            if (m > 12) {
                m = 1
                y++
            }
        }
        return "%04d-%02d-%02d".format(y, m, d)
    }

    public fun daysInMonth(
        year: Int,
        month: Int,
    ): Int =
        when (month) {
            1, 3, 5, 7, 8, 10, 12 -> 31
            4, 6, 9, 11 -> 30
            else -> if (isLeapYear(year)) 29 else 28
        }

    public fun isLeapYear(year: Int): Boolean = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)

    /**
     * Medal for an attempt: gold needs par + every star + no deaths,
     * silver any two of those, bronze a completion. Deterministic and
     * explainable on the results screen.
     */
    public fun medalFor(result: LevelResult): Medal {
        if (!result.completed) return Medal.NONE
        var points = 0
        if (result.beatPar) points++
        if (result.starsTotal > 0 && result.starsCollected >= result.starsTotal) points++
        if (result.deaths == 0) points++
        return when (points) {
            3 -> Medal.GOLD
            2 -> Medal.SILVER
            else -> Medal.BRONZE
        }
    }

    /** Medal tally across a progress save, for the achievements screen. */
    public fun medalCounts(progress: PuzzleProgress): Map<Medal, Int> {
        val counts = mutableMapOf<Medal, Int>()
        for ((index, level) in PuzzleCampaign.LEVELS.withIndex()) {
            val best = progress.bestTicksFor(index) ?: continue
            val result =
                LevelResult(
                    levelIndex = index,
                    levelName = level.name,
                    completed = true,
                    ticks = best,
                    deaths = 0,
                    starsCollected = progress.starsFor(index),
                    starsTotal =
                        level.definition.rows.sumOf { row -> row.count { it == '*' } },
                    beatPar = best <= level.definition.parTicks,
                )
            val medal = medalFor(result)
            counts[medal] = (counts[medal] ?: 0) + 1
        }
        return counts
    }
}

/**
 * Daily streak state: last completed date, current and best streak,
 * total completions. Serializes as versioned key=value text; unknown
 * future versions are rejected, missing keys default (migration).
 */
public class DailyStreak(
    public var lastCompletedDate: String = "",
    public var currentStreak: Int = 0,
    public var bestStreak: Int = 0,
    public var totalCompleted: Int = 0,
) {
    /**
     * Records a completion on [dateKey]. Returns true when it extended
     * the streak (yesterday or first ever), false for a same-day repeat
     * or a broken streak restart.
     */
    public fun recordCompletion(dateKey: String): Boolean {
        if (dateKey == lastCompletedDate) return false
        val parts = dateKey.split("-").map { it.toInt() }
        val yesterday = previousDateKey(parts[0], parts[1], parts[2])
        val extended = lastCompletedDate.isEmpty() || lastCompletedDate == yesterday
        currentStreak = if (extended) currentStreak + 1 else 1
        if (currentStreak > bestStreak) bestStreak = currentStreak
        lastCompletedDate = dateKey
        totalCompleted++
        return extended
    }

    public fun serialize(): String =
        buildString {
            appendLine("puzzle-daily-streak v$SAVE_VERSION")
            appendLine("lastCompletedDate=$lastCompletedDate")
            appendLine("currentStreak=$currentStreak")
            appendLine("bestStreak=$bestStreak")
            appendLine("totalCompleted=$totalCompleted")
        }

    public companion object {
        public const val SAVE_VERSION: Int = 1

        /** Parses [serialize] output; missing keys default to a fresh streak. */
        public fun parse(text: String): DailyStreak {
            val lines = text.lines().filter { it.isNotBlank() }
            require(lines.isNotEmpty() && lines.first().startsWith("puzzle-daily-streak v")) {
                "not a daily streak save"
            }
            val version =
                lines
                    .first()
                    .substringAfter('v')
                    .trim()
                    .toInt()
            require(version <= SAVE_VERSION) {
                "daily streak version $version is newer than supported $SAVE_VERSION"
            }
            val values =
                lines
                    .drop(1)
                    .mapNotNull { line ->
                        val split = line.indexOf('=')
                        if (split <= 0) {
                            null
                        } else {
                            line.substring(0, split) to line.substring(split + 1)
                        }
                    }.toMap()
            return DailyStreak(
                lastCompletedDate = values["lastCompletedDate"] ?: "",
                currentStreak = values["currentStreak"]?.toIntOrNull() ?: 0,
                bestStreak = values["bestStreak"]?.toIntOrNull() ?: 0,
                totalCompleted = values["totalCompleted"]?.toIntOrNull() ?: 0,
            )
        }

        /** The calendar day before the given date, as a date key. */
        public fun previousDateKey(
            year: Int,
            month: Int,
            day: Int,
        ): String {
            var y = year
            var m = month
            var d = day - 1
            if (d < 1) {
                m--
                if (m < 1) {
                    m = 12
                    y--
                }
                d = PuzzleDaily.daysInMonth(y, m)
            }
            return "%04d-%02d-%02d".format(y, m, d)
        }
    }
}
