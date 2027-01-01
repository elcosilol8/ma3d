package dev.ma3d.sample

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave-7 living tutorial: eight lessons that watch real play
 * (chapter 9 of `hello/tutorial.rot`), a lesson-board scene, and
 * save v3 migrating v2/v1.
 */
public class HelloWave7Test {
    @Test
    public fun lessonBoardOpensFromMenu() {
        val game = HelloRotTutorial(seed = 4L)
        game.tick()
        assertEquals("menu", game.scene())
        game.tick(setOf("h"))
        game.tick()
        assertEquals("lessons", game.scene())
        val texts = game.drawnTexts()
        assertTrue(texts.any { it.contains("LESSONS") }, texts.toString())
        assertTrue(texts.any { it.contains("First Steps") }, texts.toString())
        assertTrue(texts.any { it.contains("Void Discipline") }, texts.toString())
        game.tick(setOf("escape"))
        game.tick()
        assertEquals("menu", game.scene())
    }

    @Test
    public fun movementAndBurstLessonsCompleteFromPlay() {
        val game = HelloRotTutorial(seed = 6L)
        game.startRound()
        // Run right for ~3 seconds: well over 600px of movement.
        repeat(60 * 3) { game.tick(setOf("right")) }
        assertTrue(game.lessonsDone() >= 1L, game.summary())
        // Three bursts (cooldown 1.1s) complete the burst lesson.
        repeat(3) {
            game.tick(setOf("space"))
            repeat(75) { game.tick() }
        }
        assertEquals(3L, game.burstsUsed())
        assertTrue(game.lessonsDone() >= 2L, game.summary())
        assertTrue(game.summary().contains("lessons="), game.summary())
    }

    @Test
    public fun lessonTableIsCompleteAndLocalized() {
        val game = HelloRotTutorial(seed = 8L)
        for (index in 1L..8L) {
            val title =
                (game.call("lessonTitle", RotValue.IntValue(index)) as? RotValue.StringValue)
                    ?.value ?: ""
            val goal =
                (game.call("lessonGoal", RotValue.IntValue(index)) as? RotValue.StringValue)
                    ?.value ?: ""
            assertTrue(title.isNotBlank(), "lesson $index title")
            assertTrue(goal.isNotBlank(), "lesson $index goal")
        }
        assertTrue(game.setGlobal("language", RotValue.IntValue(1L)))
        val spanish =
            (game.call("lessonTitle", RotValue.IntValue(1L)) as? RotValue.StringValue)
                ?.value ?: ""
        assertEquals("Primeros pasos", spanish)
    }

    @Test
    public fun saveV3RoundTripsLessonsAndMigratesV2() {
        val game = HelloRotTutorial(seed = 10L)
        game.startRound()
        assertTrue(game.setGlobal("lessonsDone", RotValue.IntValue(5L)))
        assertTrue(game.setGlobal("lessonMove", RotValue.IntValue(1L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":4"), save)
        val restored = HelloRotTutorial(seed = 1L)
        assertTrue(restored.loadGame(save))
        assertEquals(4L, restored.migratedFromVersion())
        assertEquals(5L, restored.lessonsDone())
        val v2Save =
            """{"data":{"bestScore":888,"roundsPlayed":3},""" +
                """"format":"ma3d-save","version":2}"""
        assertTrue(restored.loadGame(v2Save))
        assertEquals(2L, restored.migratedFromVersion())
        assertEquals(888L, restored.bestScore())
        assertEquals(0L, restored.lessonsDone())
    }
}
