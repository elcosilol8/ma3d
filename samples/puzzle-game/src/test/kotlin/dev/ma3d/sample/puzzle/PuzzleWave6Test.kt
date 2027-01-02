package dev.ma3d.sample.puzzle

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Wave-6 2D flagship: campaign (32 levels in wave 7, 40 in wave 8), daily challenge
 * + medals + streaks, seeded procedural levels with solvability proof,
 * the Rotlang endless mode, and the new Rotlang menu surfaces
 * (world map / achievements / daily / help, EN/ES).
 */
public class PuzzleWave6Test {
    @Test
    public fun campaignHasTenWorldsAndFortyLevels() {
        assertEquals(52, PuzzleCampaign.levelCount())
        assertEquals(13, PuzzleCampaign.worldCount())
        for (world in 1..10) {
            assertEquals(4, PuzzleCampaign.levelsInWorld(world).size, "world $world")
            assertTrue(PuzzleCampaign.starsAvailableInWorld(world) > 0)
            assertEquals((world - 1) * 4, PuzzleCampaign.firstLevelOfWorld(world))
        }
        assertEquals(PuzzleTheme.FROST, PuzzleCampaign.themeOfWorld(4))
        assertEquals(PuzzleTheme.SKY, PuzzleCampaign.themeOfWorld(5))
        assertEquals("Two Flames, Crowned", PuzzleCampaign.LEVELS.last().name)
    }

    @Test
    public fun wholeCampaignIsAutopilotSolvableAndDeterministic() {
        val first = runCampaign(seed = 42L)
        val second = runCampaign(seed = 42L)
        assertTrue(first.allCompleted, first.levels.toString())
        assertEquals(52, first.levels.size)
        assertEquals(first.stateHash, second.stateHash)
        assertEquals(first.totalTicks, second.totalTicks)
    }

    @Test
    public fun everyCampaignLevelValidates() {
        val reports = PuzzleLevelValidator.validateCampaign()
        assertEquals(52, reports.size)
        for (report in reports) {
            assertTrue(report.isValid, report.summary())
        }
    }

    @Test
    public fun dailyChallengeIsPureFunctionOfDate() {
        val first = PuzzleDaily.forDate("2027-01-01")
        val second = PuzzleDaily.forDate("2027-01-01")
        assertEquals(first, second)
        assertTrue(first.levelIndex in 0 until PuzzleCampaign.levelCount())
        val week = PuzzleDaily.upcoming("2027-01-30", 5)
        assertEquals(
            listOf(
                "2027-01-30",
                "2027-01-31",
                "2027-02-01",
                "2027-02-02",
                "2027-02-03",
            ),
            week.map { it.dateKey },
        )
        // Leap years: 2028 is a leap year, 2027 is not.
        assertEquals("2028-02-29", PuzzleDaily.dateKeyPlusDays(2028, 2, 28, 1))
        assertEquals("2027-03-01", PuzzleDaily.dateKeyPlusDays(2027, 2, 28, 1))
        assertEquals("2026-12-31", DailyStreak.previousDateKey(2027, 1, 1))
    }

    @Test
    public fun dailyModifiersAndMedalsGradeAttempts() {
        val challenge = PuzzleDaily.forDate("2027-06-15")
        val perfect =
            LevelResult(
                levelIndex = challenge.levelIndex,
                levelName = challenge.level.name,
                completed = true,
                ticks = 1000,
                deaths = 0,
                starsCollected = 3,
                starsTotal = 3,
                beatPar = true,
            )
        assertTrue(challenge.isSatisfiedBy(perfect, bestTicks = 2000))
        assertEquals(Medal.GOLD, PuzzleDaily.medalFor(perfect))
        val sloppy = perfect.copy(deaths = 2, starsCollected = 1, beatPar = false)
        assertEquals(Medal.BRONZE, PuzzleDaily.medalFor(sloppy))
        assertEquals(
            Medal.NONE,
            PuzzleDaily.medalFor(perfect.copy(completed = false)),
        )
        val flawlessDaily =
            challenge.copy(modifier = DailyModifier.NO_DEATH)
        assertFalse(flawlessDaily.isSatisfiedBy(sloppy, bestTicks = null))
        assertTrue(flawlessDaily.isSatisfiedBy(perfect, bestTicks = null))
    }

    @Test
    public fun dailyStreakExtendsBreaksAndRoundTrips() {
        val streak = DailyStreak()
        assertTrue(streak.recordCompletion("2027-01-01"))
        assertTrue(streak.recordCompletion("2027-01-02"))
        assertFalse(streak.recordCompletion("2027-01-02"))
        assertEquals(2, streak.currentStreak)
        assertFalse(streak.recordCompletion("2027-01-05"))
        assertEquals(1, streak.currentStreak)
        assertEquals(2, streak.bestStreak)
        assertEquals(3, streak.totalCompleted)
        val restored = DailyStreak.parse(streak.serialize())
        assertEquals(streak.lastCompletedDate, restored.lastCompletedDate)
        assertEquals(streak.currentStreak, restored.currentStreak)
        assertEquals(streak.bestStreak, restored.bestStreak)
        assertEquals(streak.totalCompleted, restored.totalCompleted)
    }

    @Test
    public fun generatedLevelsAreProvenSolvable() {
        for (difficulty in 1..5) {
            val generated = PuzzleGenerator.generate(seed = 1234L, difficulty = difficulty)
            assertTrue(generated.validation.isValid, generated.validation.summary())
            assertTrue(generated.autopilotTicks > 0)
            assertTrue(generated.attempts >= 1)
        }
        val pack = PuzzleGenerator.generatePack(seed = 99L, count = 4, difficulty = 3)
        assertEquals(4, pack.size)
        assertTrue(pack.all { it.validation.isValid })
        // Pure function of the seed: regenerating yields the same level.
        val again = PuzzleGenerator.generate(seed = 1234L, difficulty = 3)
        val first = PuzzleGenerator.generate(seed = 1234L, difficulty = 3)
        assertEquals(first.definition.rows, again.definition.rows)
        assertEquals(first.usedSeed, again.usedSeed)
    }

    @Test
    public fun endlessMenuToGameAndHud() {
        val game = PuzzleEndlessHost()
        assertEquals("menu", game.scene())
        game.tick()
        assertTrue(
            game.drawnTexts().any { it.contains("PUZZLE ENDLESS") },
            game.drawnTexts().toString(),
        )
        game.tick(setOf("enter"))
        assertEquals("game", game.scene())
        repeat(30) { game.tick() }
        assertTrue(
            game.drawnTexts().any { it.contains("ROOM 1") },
            game.drawnTexts().toString(),
        )
        assertTrue(game.enemiesAlive() > 0, game.summary())
        assertTrue(game.summary().contains("scene=game"), game.summary())
    }

    @Test
    public fun endlessAutopilotBanksStarsDeterministically() {
        fun run(seed: Long): Pair<String, String> {
            val game = PuzzleEndlessHost(seed = seed)
            val autopilot = PuzzleEndlessAutopilot()
            autopilot.run(game, 60 * 90)
            return game.stateHash() to game.summary()
        }
        val first = run(42L)
        val second = run(42L)
        assertEquals(first, second)
        assertNotEquals(first.first, run(7L).first)
        val game = PuzzleEndlessHost(seed = 42L)
        PuzzleEndlessAutopilot().run(game, 60 * 90)
        assertTrue(
            game.starsBanked() > 0L || game.room() > 1L,
            "autopilot should make progress: ${game.summary()}",
        )
    }

    @Test
    public fun endlessBossRoomAndPowerUps() {
        val game = PuzzleEndlessHost(seed = 5L)
        game.startGame()
        assertTrue(game.setGlobal("room", RotValue.IntValue(5L)))
        game.call("buildRoom")
        repeat(10) { game.tick() }
        assertTrue(
            game.drawnTexts().any { it.contains("STAR WARDEN") },
            game.drawnTexts().toString(),
        )
        // Power-ups apply through the sealed hierarchy in Rotlang.
        val healthBefore = game.health()
        assertTrue(game.setGlobal("health", RotValue.FloatValue(40.0)))
        game.call("applyPowerByName", RotValue.StringValue("heart"))
        assertTrue(game.health() > 40.0, "heart should heal: ${game.summary()}")
        assertTrue(healthBefore > 0.0)
    }

    @Test
    public fun endlessSaveMigrationAndSnapshot() {
        val game = PuzzleEndlessHost(seed = 9L)
        game.startGame()
        assertTrue(game.setGlobal("bestScore", RotValue.IntValue(4321L)))
        assertTrue(game.setGlobal("achievementsUnlocked", RotValue.IntValue(3L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":6"), save)
        val restored = PuzzleEndlessHost(seed = 1L)
        assertTrue(restored.loadGame(save))
        assertEquals(4321L, restored.bestScore())
        assertEquals(3L, restored.achievementsUnlocked())
        val v1Save =
            """{"data":{"bestScore":777,"bestRoom":4},"format":"ma3d-save","version":1}"""
        assertTrue(restored.loadGame(v1Save))
        assertEquals(1L, restored.migratedFromVersion())
        assertEquals(777L, restored.bestScore())
        assertFalse(restored.loadGame("junk"))
        // Snapshot/restore covers script globals + host world.
        val snapshot = game.snapshot()
        val hash = game.stateHash()
        repeat(120) { game.tick(setOf("right")) }
        assertNotEquals(hash, game.stateHash())
        game.restore(snapshot)
        assertEquals(hash, game.stateHash())
    }

    @Test
    public fun rotlangNewScreensDrawAndNavigate() {
        val ui = PuzzleRotHost()
        val meta = PuzzleMeta.fresh()
        val daily = PuzzleDaily.forDate("2027-01-01")
        val streak = DailyStreak(currentStreak = 3, bestStreak = 7)
        ui.feedState(PuzzleRotHost.Screen.TITLE, progress = meta.progress)
        ui.feedMeta(meta = meta, daily = daily, streak = streak, language = 0)
        ui.tick()
        assertTrue(
            ui.drawnTexts().any { it.contains("fifty-two levels, thirteen worlds") },
            ui.drawnTexts().toString(),
        )
        // Title -> world map event, then draw it.
        val events = ui.tick(setOf("w"))
        ui.tick()
        assertTrue(events.any { it.name == "world-map" }, events.toString())
        ui.feedState(PuzzleRotHost.Screen.WORLD_MAP, progress = meta.progress)
        ui.feedMeta(meta = meta, daily = daily, streak = streak)
        ui.tick()
        assertTrue(
            ui.drawnTexts().any { it.contains("WORLD MAP") },
            ui.drawnTexts().toString(),
        )
        assertTrue(
            ui.drawnTexts().any { it.contains("Frostveil") },
            ui.drawnTexts().toString(),
        )
        val moveEvents = ui.tick(setOf("right"))
        ui.tick()
        assertEquals(2L, ui.selectedWorld())
        assertTrue(moveEvents.isEmpty() || moveEvents.all { it.name != "back" })
        // Achievements + daily + help screens.
        ui.feedState(PuzzleRotHost.Screen.ACHIEVEMENTS, progress = meta.progress)
        ui.feedMeta(meta = meta, daily = daily, streak = streak)
        ui.tick()
        assertTrue(
            ui.drawnTexts().any { it.contains("ACHIEVEMENTS") },
            ui.drawnTexts().toString(),
        )
        ui.feedState(PuzzleRotHost.Screen.DAILY, progress = meta.progress)
        ui.feedMeta(meta = meta, daily = daily, streak = streak)
        ui.tick()
        assertTrue(
            ui.drawnTexts().any { it.contains("DAILY CHALLENGE") },
            ui.drawnTexts().toString(),
        )
        ui.feedState(PuzzleRotHost.Screen.HELP, progress = meta.progress)
        ui.tick()
        assertTrue(
            ui.drawnTexts().any { it.contains("HOW TO PLAY") },
            ui.drawnTexts().toString(),
        )
        // Language switch localizes the title.
        ui.feedState(PuzzleRotHost.Screen.TITLE, progress = meta.progress)
        ui.tick(setOf("i"))
        ui.tick()
        assertEquals(1L, ui.language())
        assertTrue(
            ui.drawnTexts().any { it.contains("cincuenta y dos niveles") },
            ui.drawnTexts().toString(),
        )
    }

    @Test
    public fun newAchievementsUnlockFromProgress() {
        val meta = PuzzleMeta.fresh()
        assertEquals(24, PuzzleAchievements.ALL.size)
        for (index in 0 until 17) {
            meta.recordResult(
                LevelResult(index, "x", true, 1000, 0, 3, 3, true),
            )
        }
        assertTrue(meta.isUnlocked("frostwalker"))
        assertTrue(meta.isUnlocked("skyfaller"))
        assertTrue(meta.isUnlocked("star-hoard"))
    }
}
