package dev.ma3d.sample.puzzle

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Wave-9 2D flagship: the campaign grows to fifty-two levels in
 * thirteen worlds (Ashen Court, Rotfall Sky, Shardhold Crown), the
 * challenge layer scores medals/mastery/grades deterministically,
 * and Puzzle Endless groups rooms into the same thirteen worlds with
 * court banners, sky mines and crown shards in Rotlang. Save v6
 * carries the new meta; v5 saves migrate with no banners raised.
 */
public class PuzzleWave9Test {
    private fun startedGame(seed: Long = 42L): PuzzleEndlessHost {
        val game = PuzzleEndlessHost(seed = seed)
        game.startGame()
        repeat(5) { game.tick() }
        assertEquals("game", game.scene())
        return game
    }

    private fun scriptLong(
        game: PuzzleEndlessHost,
        name: String,
        vararg args: RotValue,
    ): Long = (game.call(name, *args) as? RotValue.IntValue)?.value ?: -1L

    @Test
    public fun campaignHasThirteenWorldsAndFiftyTwoLevels() {
        assertEquals(52, PuzzleCampaign.levelCount())
        assertEquals(13, PuzzleCampaign.worldCount())
        for (world in 1..13) {
            assertEquals(4, PuzzleCampaign.levelsInWorld(world).size, "world $world")
            assertTrue(PuzzleCampaign.starsAvailableInWorld(world) > 0, "world $world stars")
            assertEquals((world - 1) * 4, PuzzleCampaign.firstLevelOfWorld(world))
        }
        assertEquals(PuzzleTheme.COURT, PuzzleCampaign.themeOfWorld(11))
        assertEquals(PuzzleTheme.ROTFALL, PuzzleCampaign.themeOfWorld(12))
        assertEquals(PuzzleTheme.CROWN, PuzzleCampaign.themeOfWorld(13))
        assertEquals("Two Flames, Crowned", PuzzleCampaign.LEVELS.last().name)
        assertEquals(12, PuzzleCampaignWave9.LEVELS.size)
        for (world in 11..13) {
            assertTrue(PuzzleCampaignWave9.worldName(world).isNotBlank())
            assertTrue(PuzzleCampaignWave9.worldRule(world).isNotBlank())
            assertEquals(4, PuzzleCampaignWave9.levelsInWorld(world).size)
        }
        // D2 identity on the crown worlds: white accent on black sky.
        assertEquals("#ffffff", PuzzleTheme.COURT.accentColor)
        assertEquals("#000000", PuzzleTheme.COURT.skyTop)
        assertEquals("#ffffff", PuzzleTheme.CROWN.accentColor)
        // Star gates keep rising and stay reachable.
        var starsBefore = 0
        var previousGate = 0
        for (level in PuzzleCampaign.LEVELS) {
            assertTrue(level.starGate >= previousGate, "${level.name} gate order")
            assertTrue(
                level.starGate <= starsBefore + 12,
                "${level.name} gate ${level.starGate} vs $starsBefore stars before",
            )
            previousGate = level.starGate
            starsBefore += level.definition.rows.sumOf { row -> row.count { it == '*' } }
        }
    }

    @Test
    public fun newLevelsValidateAndCampaignCompletes() {
        val reports = PuzzleLevelValidator.validateCampaign()
        assertEquals(52, reports.size)
        for (report in reports) {
            assertTrue(report.isValid, report.summary())
        }
        val campaign = runCampaign(seed = 42L)
        assertTrue(campaign.allCompleted, campaign.levels.filter { !it.completed }.toString())
        assertEquals(52, campaign.levels.size)
        assertEquals(campaign.stateHash, runCampaign(seed = 42L).stateHash)
        assertTrue(PuzzleChallenges.campaignGrade(campaign) in setOf("S", "A", "B", "C"))
        assertTrue(PuzzleChallenges.summaryLine(campaign).contains("levels=52/52"))
    }

    @Test
    public fun challengeMedalsScoreDeterministically() {
        val level = PuzzleCampaignWave9.LEVELS.first()
        val stars = PuzzleChallenges.starRoute(level).size
        assertTrue(stars > 0)
        val perfect =
            LevelResult(
                levelIndex = 40,
                levelName = level.name,
                completed = true,
                ticks = level.definition.parTicks - 60,
                deaths = 0,
                starsCollected = stars,
                starsTotal = stars,
                beatPar = true,
            )
        assertEquals(PuzzleMedal.PLATINUM, PuzzleChallenges.medalFor(perfect, level))
        assertEquals(PuzzleChallenges.maxScoreOf(level), PuzzleChallenges.scoreOf(perfect))
        val verdict = PuzzleChallenges.verdict(perfect, level)
        assertTrue(verdict.flawless)
        assertTrue(verdict.allStars)
        assertTrue(verdict.summary.contains("platinum"), verdict.summary)

        val bare =
            perfect.copy(deaths = 3, starsCollected = 0, beatPar = false)
        assertEquals(PuzzleMedal.BRONZE, PuzzleChallenges.medalFor(bare, level))
        val failed = perfect.copy(completed = false)
        assertEquals(PuzzleMedal.NONE, PuzzleChallenges.medalFor(failed, level))
        // Same result, same verdict: no RNG, no clock.
        assertEquals(verdict, PuzzleChallenges.verdict(perfect, level))
    }

    @Test
    public fun starRoutesAndGatesAgreeWithCampaign() {
        for (level in PuzzleCampaignWave9.LEVELS) {
            val route = PuzzleChallenges.starRoute(level)
            val counted = level.definition.rows.sumOf { row -> row.count { it == '*' } }
            assertEquals(counted, route.size, level.name)
            for ((x, y) in route) {
                assertEquals('*', level.definition.rows[y][x])
            }
        }
        val firstWave9 = 40
        assertFalse(PuzzleChallenges.gateMet(firstWave9, 0))
        assertTrue(PuzzleChallenges.gateMet(firstWave9, 1_000))
        assertEquals(0, PuzzleChallenges.starsToNextGate(firstWave9, 1_000))
        assertTrue(PuzzleChallenges.starsToNextGate(firstWave9, 0) > 0)
        assertFalse(PuzzleChallenges.gateMet(999, 1_000))
    }

    @Test
    public fun worldMasteryTracksCompletion() {
        val results =
            PuzzleCampaignWave9.levelsInWorld(11).mapIndexed { index, level ->
                val stars = PuzzleChallenges.starRoute(level).size
                LevelResult(
                    levelIndex = 40 + index,
                    levelName = level.name,
                    completed = true,
                    ticks = level.definition.parTicks,
                    deaths = 0,
                    starsCollected = stars,
                    starsTotal = stars,
                    beatPar = true,
                )
            }
        val mastery = PuzzleChallenges.worldMastery(11, results)
        assertEquals("Ashen Court", mastery.worldName)
        assertEquals(4, mastery.levelsCompleted)
        assertEquals(4, mastery.levelsTotal)
        assertEquals(mastery.starsAvailable, mastery.starsCollected)
        assertEquals(4, mastery.flawlessLevels)
        assertTrue(mastery.mastered)
        val empty = PuzzleChallenges.worldMastery(13, emptyList())
        assertEquals(0, empty.levelsCompleted)
        assertFalse(empty.mastered)
    }

    @Test
    public fun endlessWorldsElevenToThirteenGroupRooms() {
        val game = startedGame()
        for (world in 11L..13L) {
            assertTrue(game.worldName(world).isNotBlank(), "world $world name")
            assertTrue(game.worldRule(world).isNotBlank(), "world $world rule")
            val firstRoom = (world - 1) * 5 + 1
            assertEquals(world, scriptLong(game, "worldForRoom", RotValue.IntValue(firstRoom)))
            assertEquals(world, scriptLong(game, "worldForRoom", RotValue.IntValue(firstRoom + 4)))
        }
        assertEquals(1L, scriptLong(game, "worldForRoom", RotValue.IntValue(66L)))
        assertEquals(1L, scriptLong(game, "depthTierForRoom", RotValue.IntValue(66L)))
        assertTrue(game.worldLine().contains("World 1/13"), game.worldLine())
    }

    @Test
    public fun worldNineFeaturesSpawnPerWorld() {
        val game = startedGame()
        // World 11 (room 51): court banners.
        assertTrue(game.setGlobal("room", RotValue.IntValue(51L)))
        game.call("buildRoom")
        assertEquals(11L, game.currentWorld())
        assertTrue(game.host.entities.count("banner") >= 2, game.summary())
        // World 12 (room 56): sky mines.
        assertTrue(game.setGlobal("room", RotValue.IntValue(56L)))
        game.call("buildRoom")
        assertEquals(12L, game.currentWorld())
        assertTrue(game.host.entities.count("mine") >= 3, game.summary())
        // World 13 (room 61): crown shards.
        assertTrue(game.setGlobal("room", RotValue.IntValue(61L)))
        game.call("buildRoom")
        assertEquals(13L, game.currentWorld())
        assertTrue(game.host.entities.count("crown") >= 2, game.summary())
        repeat(120) { game.tick() }
        assertTrue(game.scene() in setOf("game", "gameover"), game.scene())
        assertTrue(game.summary().contains("banners="), game.summary())
        assertTrue(game.summary().contains("crowns="), game.summary())
    }

    @Test
    public fun saveV6RoundTripsAndMigratesV5() {
        val game = startedGame(seed = 5L)
        assertTrue(game.setGlobal("bannersRaised", RotValue.IntValue(3L)))
        assertTrue(game.setGlobal("crownsClaimed", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("minesDodged", RotValue.IntValue(4L)))
        assertTrue(game.setGlobal("bestWorld", RotValue.IntValue(13L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":6"), save)

        val restored = PuzzleEndlessHost(seed = 5L)
        assertTrue(restored.loadGame(save))
        assertEquals(6L, restored.migratedFromVersion())
        assertEquals(3L, restored.bannersRaised())
        assertEquals(2L, restored.crownsClaimed())
        assertEquals(4L, restored.minesDodged())
        assertEquals(13L, restored.bestWorld())

        // A v5 save (worlds meta, no banners) migrates bannerless.
        val v5 =
            """{"data":{"bestRoom":30,"worldsCleared":4,"bestWorld":9},""" +
                """"format":"ma3d-save","version":5}"""
        val migrated = PuzzleEndlessHost(seed = 5L)
        assertTrue(migrated.loadGame(v5))
        assertEquals(5L, migrated.migratedFromVersion())
        assertEquals(0L, migrated.bannersRaised())
        assertEquals(4L, migrated.worldsCleared())
    }
}
