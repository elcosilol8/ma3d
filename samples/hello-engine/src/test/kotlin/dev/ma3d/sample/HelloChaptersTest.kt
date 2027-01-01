package dev.ma3d.sample

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave-7 chapters 12-14 of `hello/tutorial.rot`: difficulty as data,
 * authored orb patterns, and a profile scene with a grade. Save v4
 * migrates v3.
 */
public class HelloChaptersTest {
    private fun press(
        game: HelloRotTutorial,
        vararg keys: String,
    ) {
        game.tick(keys.toSet())
        game.tick()
    }

    private fun scriptLong(
        game: HelloRotTutorial,
        name: String,
    ): Long = (game.call(name) as? RotValue.IntValue)?.value ?: -1L

    private fun scriptText(
        game: HelloRotTutorial,
        name: String,
    ): String = (game.call(name) as? RotValue.StringValue)?.value ?: ""

    @Test
    public fun difficultyCyclesAndNormalIsChapterOne() {
        val game = HelloRotTutorial(seed = 3L)
        game.tick()
        assertEquals(1L, game.difficulty())
        assertEquals(8L, scriptLong(game, "difficultyOrbCount"))
        press(game, "d")
        assertEquals(2L, game.difficulty())
        assertEquals(11L, scriptLong(game, "difficultyOrbCount"))
        assertEquals(2L, scriptLong(game, "difficultyScoreMultiplier"))
        press(game, "d")
        assertEquals(0L, game.difficulty())
        assertEquals(6L, scriptLong(game, "difficultyOrbCount"))
    }

    @Test
    public fun patternsSpawnFormations() {
        val game = HelloRotTutorial(seed = 5L)
        game.startRound()
        repeat(5) { game.tick() }
        val before = game.summary()
        game.call("spawnPattern", RotValue.IntValue(0L))
        assertEquals(1L, game.patternsSeen())
        game.call("spawnPattern", RotValue.IntValue(2L))
        assertEquals(2L, game.patternsSeen())
        assertTrue(before.contains("difficulty=1"), before)
    }

    @Test
    public fun profileSceneAndGrade() {
        val game = HelloRotTutorial(seed = 7L)
        game.tick()
        press(game, "g")
        assertEquals("profile", game.scene())
        val texts = game.drawnTexts()
        assertTrue(texts.any { it.contains("PROFILE") }, texts.toString())
        assertTrue(texts.any { it.contains("Grade") }, texts.toString())
        assertEquals("D", scriptText(game, "profileGrade"))
        assertTrue(game.setGlobal("lessonsDone", RotValue.IntValue(8L)))
        assertTrue(game.setGlobal("bestScore", RotValue.IntValue(900L)))
        assertEquals("S", scriptText(game, "profileGrade"))
        press(game, "escape")
        assertEquals("menu", game.scene())
    }

    @Test
    public fun saveV4RoundTripAndV3Migration() {
        val game = HelloRotTutorial(seed = 9L)
        game.tick()
        press(game, "d")
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":4"), save)
        val restored = HelloRotTutorial(seed = 10L)
        assertTrue(restored.loadGame(save))
        assertEquals(4L, restored.migratedFromVersion())
        assertEquals(2L, restored.difficulty())
        val v3Save =
            """{"data":{"bestScore":300,"lessonsDone":3},"format":"ma3d-save","version":3}"""
        assertTrue(restored.loadGame(v3Save))
        assertEquals(3L, restored.migratedFromVersion())
        assertEquals(1L, restored.difficulty(), "v3 saves default to Normal")
    }
}

public class HelloSlotsHeartTest {
    @Test
    public fun saveSlotsSwitchProfiles() {
        val game = HelloRotTutorial(seed = 3L)
        game.tick()
        assertEquals(1L, game.activeSlot())
        game.tick(setOf("2"))
        game.tick()
        assertEquals(2L, game.activeSlot())
        game.tick(setOf("1"))
        game.tick()
        assertEquals(1L, game.activeSlot())
    }

    @Test
    public fun heartPatternIsAuthoredData() {
        val game = HelloRotTutorial(seed = 3L)
        game.tick()
        val name =
            (
                game.call(
                    "patternName",
                    RotValue.IntValue(3L),
                ) as? RotValue.StringValue
            )?.value ?: ""
        assertTrue(name.isNotEmpty())
        val mask =
            (
                game.call(
                    "heartRowMask",
                    RotValue.IntValue(2L),
                ) as? RotValue.IntValue
            )?.value ?: 0L
        assertEquals(511L, mask)
    }
}
