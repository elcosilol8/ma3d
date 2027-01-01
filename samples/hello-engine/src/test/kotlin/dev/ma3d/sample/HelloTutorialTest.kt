package dev.ma3d.sample

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The Rotlang living tutorial (`hello/tutorial.rot`): scenes, orb
 * collection with combo, HUD draw list, EN/ES, hot reload and save
 * migration, driven headlessly through the Kotlin shell.
 */
public class HelloTutorialTest {
    @Test
    public fun menuToGameAndHud() {
        val game = HelloRotTutorial()
        assertEquals("menu", game.scene())
        game.tick()
        assertTrue(
            game.drawnTexts().any { it.contains("HELLO, ROTLANG") },
            game.drawnTexts().toString(),
        )
        game.tick(setOf("enter"))
        assertEquals("game", game.scene())
        repeat(30) { game.tick() }
        assertTrue(
            game.drawnTexts().any { it.contains("SCORE") },
            game.drawnTexts().toString(),
        )
        assertTrue(game.summary().contains("scene=game"), game.summary())
    }

    @Test
    public fun autopilotCollectsOrbsDeterministically() {
        val first = runHelloTutorial(seed = 42L, ticks = 60 * 30)
        val second = runHelloTutorial(seed = 42L, ticks = 60 * 30)
        assertEquals(first.stateHash, second.stateHash)
        assertEquals(first.summary, second.summary)
        assertTrue(first.orbsCollected > 0L, first.summary)
        assertNotEquals(
            first.stateHash,
            runHelloTutorial(seed = 7L, ticks = 60 * 30).stateHash,
        )
    }

    @Test
    public fun pauseAndLanguageSwitch() {
        val game = HelloRotTutorial(seed = 3L)
        game.tick(setOf("l"))
        game.tick()
        assertEquals(1L, game.language())
        assertTrue(
            game.drawnTexts().any { it.contains("tutorial vivo") },
            game.drawnTexts().toString(),
        )
        game.tick(setOf("enter"))
        game.tick()
        game.tick(setOf("p"))
        game.tick()
        assertEquals("pause", game.scene())
        game.tick(setOf("escape"))
        game.tick()
        assertEquals("game", game.scene())
    }

    @Test
    public fun hotReloadPreservesStateAndRetunes() {
        val game = HelloRotTutorial(seed = 11L)
        game.startRound()
        repeat(60) { game.tick(setOf("right")) }
        val scoreBefore = game.score()
        val tuned =
            HelloRotTutorial
                .loadScriptResource()
                .replace("val heroSpeed = 260.0", "val heroSpeed = 340.0")
        assertTrue(game.hotReload(tuned), game.lastError ?: "reload failed")
        assertEquals(1, game.reloadCount)
        assertEquals(scoreBefore, game.score())
        assertEquals("game", game.scene())
        assertFalse(game.hotReload("fun broken( {"))
        assertTrue(game.lastError != null)
    }

    @Test
    public fun saveRoundTripAndV1Migration() {
        val game = HelloRotTutorial(seed = 5L)
        assertTrue(game.setGlobal("bestScore", RotValue.IntValue(1234L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":2"), save)
        val restored = HelloRotTutorial(seed = 6L)
        assertTrue(restored.loadGame(save))
        assertEquals(1234L, restored.bestScore())
        val v1Save =
            """{"data":{"bestScore":555},"format":"ma3d-save","version":1}"""
        assertTrue(restored.loadGame(v1Save))
        assertEquals(1L, restored.migratedFromVersion())
        assertEquals(555L, restored.bestScore())
        assertFalse(restored.loadGame("junk"))
    }
}
