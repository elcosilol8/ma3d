package dev.ma3d.sample.puzzle

import dev.ma3d.gameplay.SaveDocument

/*
 * Meta-game for the 2D flagship: versioned save (v2) with migration from
 * the original progression-only format, player settings with remappable
 * bindings, lifetime stats, and achievements.
 *
 * Save format history:
 * - v1 ([PuzzleProgress]): unlocked levels, best ticks, stars, deaths.
 * - v2 (this file): v1 progression + settings + stats + achievements +
 *   per-level ghost availability, in one [SaveDocument].
 *
 * Loading a v1 text migrates it: progression is preserved exactly,
 * settings/stats/achievements start at defaults derived from the
 * progression (so a veteran player does not lose earned achievements).
 * Unknown future versions are rejected loudly instead of half-loaded.
 */

/** Player settings; persisted in the v2 save. */
public data class PuzzleSettings(
    public val masterVolume: Float = 0.8f,
    public val musicVolume: Float = 0.6f,
    public val highContrast: Boolean = false,
    public val reducedShake: Boolean = false,
    public val showGhost: Boolean = true,
    public val bindings: Map<String, String> = DEFAULT_BINDINGS,
) {
    init {
        require(masterVolume in 0f..1f) { "masterVolume must be in 0..1" }
        require(musicVolume in 0f..1f) { "musicVolume must be in 0..1" }
    }

    /** Shake scale the renderer applies (accessibility). */
    public val shakeScale: Float get() = if (reducedShake) 0.25f else 1f

    /**
     * Remaps [action] to [key]. Returns the new settings, or null when
     * the key is already bound to another action (the shell shows a
     * conflict prompt instead of silently stealing the key).
     */
    public fun remap(
        action: String,
        key: String,
    ): PuzzleSettings? {
        val normalized = key.lowercase()
        val conflict =
            bindings.entries.any { (otherAction, boundKey) ->
                otherAction != action && boundKey == normalized
            }
        if (conflict) return null
        return copy(bindings = bindings + (action to normalized))
    }

    /** Input for one tick from the set of currently held keys. */
    public fun inputFor(heldKeys: Set<String>): PuzzleInput {
        val held = heldKeys.map { it.lowercase() }.toSet()
        var moveX = 0f
        if (bindings["left"] in held) moveX -= 1f
        if (bindings["right"] in held) moveX += 1f
        val jump = bindings["jump"] in held
        return PuzzleInput(moveX = moveX, jumpPressed = jump, jumpHeld = jump)
    }

    public companion object {
        public val DEFAULT_BINDINGS: Map<String, String> =
            mapOf(
                "left" to "left",
                "right" to "right",
                "jump" to "space",
                "pause" to "escape",
                "restart" to "r",
            )
    }
}

/** Lifetime stats across all sessions; persisted in the v2 save. */
public data class PuzzleStats(
    public var levelsCompleted: Int = 0,
    public var totalTicksPlayed: Long = 0L,
    public var totalDeaths: Int = 0,
    public var totalStarsCollected: Int = 0,
    public var flawlessLevels: Int = 0,
    public var parBeats: Int = 0,
    public var campaignCompletions: Int = 0,
    public var ghostsRecorded: Int = 0,
) {
    /** Folds one finished level attempt into the lifetime totals. */
    public fun record(result: LevelResult) {
        totalTicksPlayed += result.ticks
        totalDeaths += result.deaths
        if (result.completed) {
            levelsCompleted++
            totalStarsCollected += result.starsCollected
            if (result.deaths == 0) flawlessLevels++
            if (result.beatPar) parBeats++
        }
    }

    public fun snapshot(): PuzzleStats = copy()
}

/** One achievement definition: id, presentation, unlock predicate. */
public data class Achievement(
    public val id: String,
    public val name: String,
    public val description: String,
    public val check: (PuzzleStats, PuzzleProgress) -> Boolean,
)

/** The flagship achievement set, in display order. */
public object PuzzleAchievements {
    public val ALL: List<Achievement> =
        listOf(
            Achievement("first-steps", "First Steps", "Complete any level") { stats, _ ->
                stats.levelsCompleted >= 1
            },
            Achievement("star-collector", "Star Collector", "Hold 10 stars") { _, progress ->
                progress.totalStars() >= 10
            },
            Achievement("star-master", "Star Master", "Hold every star") { _, progress ->
                progress.totalStars() >= PuzzleCampaign.totalStarsAvailable()
            },
            Achievement("flawless", "Flawless", "Finish a level without dying") { stats, _ ->
                stats.flawlessLevels >= 1
            },
            Achievement("flawless-five", "Untouchable", "Five flawless levels") { stats, _ ->
                stats.flawlessLevels >= 5
            },
            Achievement("speedrunner", "Speedrunner", "Beat par on any level") { stats, _ ->
                stats.parBeats >= 1
            },
            Achievement("speed-demon", "Speed Demon", "Beat par on six levels") { stats, _ ->
                stats.parBeats >= 6
            },
            Achievement("world-traveller", "World Traveller", "Unlock world 3") { _, progress ->
                progress.unlockedLevels > 8
            },
            Achievement("campaign", "Dawn Gate", "Complete the campaign") { stats, _ ->
                stats.campaignCompletions >= 1
            },
            Achievement("ghost-racer", "Ghost Racer", "Record a ghost run") { stats, _ ->
                stats.ghostsRecorded >= 1
            },
            Achievement("persistent", "Persistent", "Die 50 times and keep going") { stats, _ ->
                stats.totalDeaths >= 50
            },
            Achievement("marathon", "Marathon", "Play for one hour") { stats, _ ->
                stats.totalTicksPlayed >= 60L * 60L * 60L
            },
            Achievement("frostwalker", "Frostwalker", "Unlock Frostveil (world 4)") { _, progress ->
                progress.unlockedLevels > 12
            },
            Achievement("skyfaller", "Skyfaller", "Unlock Skyfall (world 5)") { _, progress ->
                progress.unlockedLevels > 16
            },
            Achievement("star-hoard", "Star Hoard", "Hold 30 stars") { _, progress ->
                progress.totalStars() >= 30
            },
            Achievement("constellation", "Constellation", "Hold 45 stars") { _, progress ->
                progress.totalStars() >= 45
            },
            Achievement("ghostless", "Ghostless", "Ten flawless levels") { stats, _ ->
                stats.flawlessLevels >= 10
            },
            Achievement("paragon", "Paragon", "Beat par on twelve levels") { stats, _ ->
                stats.parBeats >= 12
            },
            Achievement("depthwalker", "Depthwalker", "Unlock Emberfall Depths (world 6)") { _, progress ->
                progress.unlockedLevels > 20
            },
            Achievement("roadkeeper", "Roadkeeper", "Unlock Shardhold Road (world 7)") { _, progress ->
                progress.unlockedLevels > 24
            },
            Achievement("dawn-eternal", "Dawn Eternal", "Complete all 32 levels") { stats, _ ->
                stats.levelsCompleted >= PuzzleCampaign.levelCount()
            },
            Achievement("star-banker", "Star Banker", "Hold 60 stars") { _, progress ->
                progress.totalStars() >= 60
            },
            Achievement("flawless-twenty", "Relic Bearer", "Twenty flawless levels") { stats, _ ->
                stats.flawlessLevels >= 20
            },
            Achievement("paragon-plus", "Curse Walker", "Beat par on twenty levels") { stats, _ ->
                stats.parBeats >= 20
            },
        )

    public fun byId(id: String): Achievement? = ALL.firstOrNull { it.id == id }
}

/**
 * The full meta state: progression + settings + stats + achievements.
 * Serializes as save v2; loads v1 by migration.
 */
public class PuzzleMeta(
    public val progress: PuzzleProgress,
    public var settings: PuzzleSettings = PuzzleSettings(),
    public val stats: PuzzleStats = PuzzleStats(),
    unlockedAchievements: Set<String> = emptySet(),
) {
    private val unlocked: MutableSet<String> = unlockedAchievements.toMutableSet()

    public fun unlockedAchievements(): Set<String> = unlocked.toSet()

    public fun isUnlocked(achievementId: String): Boolean = achievementId in unlocked

    /**
     * Records a level result everywhere it belongs and returns the
     * achievements unlocked by it (empty when none), so the shell can
     * toast them.
     */
    public fun recordResult(result: LevelResult): List<Achievement> {
        progress.recordResult(result)
        stats.record(result)
        if (result.completed &&
            result.levelIndex == PuzzleCampaign.levelCount() - 1
        ) {
            stats.campaignCompletions++
        }
        return evaluateAchievements()
    }

    /** Unlocks every achievement whose predicate now holds. */
    public fun evaluateAchievements(): List<Achievement> {
        val newly = mutableListOf<Achievement>()
        for (achievement in PuzzleAchievements.ALL) {
            if (achievement.id !in unlocked &&
                achievement.check(stats, progress)
            ) {
                unlocked += achievement.id
                newly += achievement
            }
        }
        return newly
    }

    public fun toSaveDocument(): SaveDocument {
        val document = progress.toSaveDocument()
        document.version = SAVE_VERSION
        document.putFloat("settings", "masterVolume", settings.masterVolume)
        document.putFloat("settings", "musicVolume", settings.musicVolume)
        document.putBool("settings", "highContrast", settings.highContrast)
        document.putBool("settings", "reducedShake", settings.reducedShake)
        document.putBool("settings", "showGhost", settings.showGhost)
        for ((action, key) in settings.bindings) {
            document.putString("bindings", action, key)
        }
        document.putInt("stats", "levelsCompleted", stats.levelsCompleted)
        document.putLong("stats", "totalTicksPlayed", stats.totalTicksPlayed)
        document.putInt("stats", "totalDeaths", stats.totalDeaths)
        document.putInt("stats", "totalStarsCollected", stats.totalStarsCollected)
        document.putInt("stats", "flawlessLevels", stats.flawlessLevels)
        document.putInt("stats", "parBeats", stats.parBeats)
        document.putInt("stats", "campaignCompletions", stats.campaignCompletions)
        document.putInt("stats", "ghostsRecorded", stats.ghostsRecorded)
        for (id in unlocked) {
            document.putBool("achievements", id, true)
        }
        return document
    }

    public fun serialize(): String = toSaveDocument().serialize()

    public companion object {
        public const val SAVE_VERSION: Int = 2

        /** Fresh meta state for a new player. */
        public fun fresh(levelCount: Int = PuzzleCampaign.levelCount()): PuzzleMeta = PuzzleMeta(PuzzleProgress(levelCount))

        /**
         * Loads v2, migrates v1, rejects anything newer. Migration keeps
         * progression exact and derives stats/achievements from it.
         */
        public fun fromSaveText(
            text: String,
            levelCount: Int = PuzzleCampaign.levelCount(),
        ): PuzzleMeta {
            val document = SaveDocument.parse(text)
            require(document.version <= SAVE_VERSION) {
                "save version ${document.version} is newer than supported $SAVE_VERSION"
            }
            val progress = PuzzleProgress.fromSaveText(text, levelCount)
            if (document.version == PuzzleProgress.SAVE_VERSION) {
                val meta = PuzzleMeta(progress)
                meta.stats.totalDeaths = progress.totalDeaths
                meta.stats.totalStarsCollected = progress.totalStars()
                meta.stats.levelsCompleted =
                    (0 until levelCount).count { progress.bestTicksFor(it) != null }
                meta.evaluateAchievements()
                return meta
            }
            val bindings =
                PuzzleSettings.DEFAULT_BINDINGS.keys.associateWith { action ->
                    document.getString(
                        "bindings",
                        action,
                        PuzzleSettings.DEFAULT_BINDINGS.getValue(action),
                    )
                }
            val settings =
                PuzzleSettings(
                    masterVolume = document.getFloat("settings", "masterVolume", 0.8f),
                    musicVolume = document.getFloat("settings", "musicVolume", 0.6f),
                    highContrast = document.getBool("settings", "highContrast", false),
                    reducedShake = document.getBool("settings", "reducedShake", false),
                    showGhost = document.getBool("settings", "showGhost", true),
                    bindings = bindings,
                )
            val stats =
                PuzzleStats(
                    levelsCompleted = document.getInt("stats", "levelsCompleted", 0),
                    totalTicksPlayed = document.getLong("stats", "totalTicksPlayed", 0L),
                    totalDeaths = document.getInt("stats", "totalDeaths", 0),
                    totalStarsCollected =
                        document.getInt("stats", "totalStarsCollected", 0),
                    flawlessLevels = document.getInt("stats", "flawlessLevels", 0),
                    parBeats = document.getInt("stats", "parBeats", 0),
                    campaignCompletions =
                        document.getInt("stats", "campaignCompletions", 0),
                    ghostsRecorded = document.getInt("stats", "ghostsRecorded", 0),
                )
            val achievements =
                PuzzleAchievements.ALL
                    .filter { document.getBool("achievements", it.id, false) }
                    .map { it.id }
                    .toSet()
            return PuzzleMeta(progress, settings, stats, achievements)
        }
    }
}
