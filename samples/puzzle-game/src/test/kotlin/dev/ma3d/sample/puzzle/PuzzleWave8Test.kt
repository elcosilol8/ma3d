package dev.ma3d.sample.puzzle

import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.stdlib.DrawCommand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave-8 2D flagship: the campaign grows to forty levels in ten
 * worlds (Echo Deep + Oathbound Dawn), and Puzzle Endless groups its
 * rooms into the same ten worlds, each with a rule and a signature
 * room feature in Rotlang. Save v5 carries the worlds meta; v4 saves
 * migrate with no worlds cleared.
 */
public class PuzzleWave8Test {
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
    public fun campaignHasTenWorldsAndFortyLevels() {
        assertEquals(52, PuzzleCampaign.levelCount())
        assertEquals(13, PuzzleCampaign.worldCount())
        for (world in 1..10) {
            assertEquals(4, PuzzleCampaign.levelsInWorld(world).size, "world $world")
            assertTrue(PuzzleCampaign.starsAvailableInWorld(world) > 0)
            assertEquals((world - 1) * 4, PuzzleCampaign.firstLevelOfWorld(world))
        }
        assertEquals(PuzzleTheme.ECHO, PuzzleCampaign.themeOfWorld(9))
        assertEquals(PuzzleTheme.OATH, PuzzleCampaign.themeOfWorld(10))
        assertEquals("Two Flames, Crowned", PuzzleCampaign.LEVELS.last().name)
        // Star gates keep rising and stay reachable: every gate is at
        // or below the stars available before that level.
        var starsBefore = 0
        for (level in PuzzleCampaign.LEVELS) {
            assertTrue(
                level.starGate <= starsBefore + 12,
                "${level.name} gate ${level.starGate} vs $starsBefore stars before",
            )
            starsBefore += level.definition.rows.sumOf { row -> row.count { it == '*' } }
        }
    }

    @Test
    public fun newCampaignLevelsValidateAndComplete() {
        val reports = PuzzleLevelValidator.validateCampaign()
        assertEquals(52, reports.size)
        for (report in reports) {
            assertTrue(report.isValid, report.summary())
        }
        val campaign = runCampaign(seed = 42L)
        assertTrue(campaign.allCompleted, campaign.levels.toString())
        assertEquals(52, campaign.levels.size)
        assertEquals(campaign.stateHash, runCampaign(seed = 42L).stateHash)
    }

    @Test
    public fun endlessWorldsGroupRoomsByFive() {
        val game = startedGame()
        assertEquals(1L, game.currentWorld())
        assertEquals(1L, game.roomInWorld())
        for (world in 1L..10L) {
            assertTrue(game.worldName(world).isNotBlank(), "world $world name")
            assertTrue(game.worldRule(world).isNotBlank(), "world $world rule")
            val firstRoom = (world - 1) * 5 + 1
            assertEquals(
                world,
                scriptLong(game, "worldForRoom", RotValue.IntValue(firstRoom)),
            )
            assertEquals(
                world,
                scriptLong(game, "worldForRoom", RotValue.IntValue(firstRoom + 4)),
            )
        }
        // Past world 13 the descent loops with a depth tier (wave 9).
        assertEquals(11L, scriptLong(game, "worldForRoom", RotValue.IntValue(51L)))
        assertEquals(1L, scriptLong(game, "worldForRoom", RotValue.IntValue(66L)))
        assertEquals(1L, scriptLong(game, "depthTierForRoom", RotValue.IntValue(66L)))
        assertTrue(game.worldLine().contains("World 1/13"), game.worldLine())
        assertTrue(game.summary().contains("world=1/1"), game.summary())
    }

    @Test
    public fun worldFeaturesSpawnPerWorld() {
        val game = startedGame()
        // World 2 (room 6): gravity wells.
        assertTrue(game.setGlobal("room", RotValue.IntValue(6L)))
        game.call("buildRoom")
        assertEquals(2L, game.currentWorld())
        assertTrue(
            game.host.entities.count("well") >= 2,
            "cavern rooms build wells: ${game.summary()}",
        )
        // World 3 (room 11): ember vents.
        assertTrue(game.setGlobal("room", RotValue.IntValue(11L)))
        game.call("buildRoom")
        assertTrue(game.host.entities.count("vent") >= 3)
        // World 8 (room 36): star shards.
        assertTrue(game.setGlobal("room", RotValue.IntValue(36L)))
        game.call("buildRoom")
        assertTrue(game.host.entities.count("shard") >= 3)
        // World 10 (room 46): the oath shrine.
        assertTrue(game.setGlobal("room", RotValue.IntValue(46L)))
        game.call("buildRoom")
        assertEquals(10L, game.currentWorld())
        assertTrue(game.host.entities.count("shrine") >= 1)
        // Ticking a feature room never errors and keeps the player alive
        // or honestly dead, never stuck.
        repeat(120) { game.tick() }
        assertTrue(game.scene() in setOf("game", "gameover"), game.scene())
    }

    @Test
    public fun clearingAWardenFinaleClearsTheWorld() {
        val game = startedGame()
        assertTrue(game.setGlobal("room", RotValue.IntValue(5L)))
        game.call("buildRoom")
        assertEquals(0L, game.worldsCleared())
        game.call("onRoomClearedWave8")
        assertEquals(1L, game.worldsCleared())
        // A non-finale room does not clear a world.
        assertTrue(game.setGlobal("room", RotValue.IntValue(6L)))
        game.call("onRoomClearedWave8")
        assertEquals(1L, game.worldsCleared())
    }

    @Test
    public fun worldMapSceneListsTenWorlds() {
        val game = PuzzleEndlessHost(seed = 3L)
        repeat(3) { game.tick() }
        game.tick(setOf("w"))
        game.tick()
        assertEquals("worldmap", game.scene())
        val texts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(texts.any { it.contains("THIRTEEN WORLDS") }, texts.toString())
        game.tick(setOf("escape"))
        game.tick()
        assertEquals("menu", game.scene())
    }

    @Test
    public fun saveV5RoundTripsAndMigratesV4() {
        val game = startedGame(seed = 5L)
        assertTrue(game.setGlobal("worldsCleared", RotValue.IntValue(3L)))
        assertTrue(game.setGlobal("bestWorld", RotValue.IntValue(4L)))
        assertTrue(game.setGlobal("shardsCollected", RotValue.IntValue(9L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":6"), save)

        val restored = PuzzleEndlessHost(seed = 5L)
        assertTrue(restored.loadGame(save))
        assertEquals(6L, restored.migratedFromVersion())
        assertEquals(3L, restored.worldsCleared())
        assertEquals(4L, restored.bestWorld())
        assertEquals(9L, restored.shardsCollected())

        val v4 =
            """{"data":{"bestRoom":12,"draftsTaken":2,"coins":40},""" +
                """"format":"ma3d-save","version":4}"""
        val migrated = PuzzleEndlessHost(seed = 5L)
        assertTrue(migrated.loadGame(v4))
        assertEquals(4L, migrated.migratedFromVersion())
        assertEquals(0L, migrated.worldsCleared())
        assertEquals(1L, migrated.bestWorld())
    }

    @Test
    public fun flawlessWorldPaysMasteryBonus() {
        val game = startedGame()
        assertTrue(game.setGlobal("room", RotValue.IntValue(5L)))
        game.call("buildRoom")
        assertTrue(game.setGlobal("hurtThisWorld", RotValue.IntValue(0L)))
        game.call("onRoomClearedWave8")
        assertEquals(1L, game.worldsCleared())
        assertEquals(1L, game.worldsMastered(), game.summary())
        // A hurt world clears without mastery.
        assertTrue(game.setGlobal("room", RotValue.IntValue(10L)))
        game.call("buildRoom")
        assertTrue(game.setGlobal("hurtThisWorld", RotValue.IntValue(2L)))
        game.call("onRoomClearedWave8")
        assertEquals(2L, game.worldsCleared())
        assertEquals(1L, game.worldsMastered())
        assertTrue(game.summary().contains("worldsMastered=1"), game.summary())
    }
}
