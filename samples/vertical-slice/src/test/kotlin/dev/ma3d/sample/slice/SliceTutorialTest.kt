package dev.ma3d.sample.slice

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The vertical-slice Rotlang tutorial (`scripts/game.rot`): the original
 * host contract plus scenes, quest chain, enemy AI waves, HUD, EN/ES,
 * hot reload and save migration, driven headlessly.
 */
public class SliceTutorialTest {
    @Test
    public fun originalHostContractStillWorks() {
        val game = SliceTutorial()
        assertEquals(3.0, game.speed(), 0.0001)
        val angle = game.tickPickup(0.5, touching = true)
        assertTrue(angle > 0.0)
        assertEquals(1L, game.pickups())
        assertTrue(game.hud() > 0L)
        assertEquals(listOf(1L), game.pickupEvents)
    }

    @Test
    public fun menuToGameWithWavesAndHud() {
        val game = SliceTutorial()
        assertEquals("menu", game.scene())
        game.tick()
        assertTrue(
            game.drawnTexts().any { it.contains("VERTICAL SLICE") },
            game.drawnTexts().toString(),
        )
        game.tick(setOf("enter"))
        assertEquals("game", game.scene())
        repeat(180) { game.tick() }
        assertTrue(game.wave() >= 1L, game.summary())
        assertTrue(game.enemiesAlive() > 0, game.summary())
        assertTrue(
            game.drawnTexts().any { it.contains("SCORE") },
            game.drawnTexts().toString(),
        )
    }

    @Test
    public fun questChainAdvancesOnPickups() {
        val game = SliceTutorial()
        game.startGame()
        repeat(5) { game.tickPickup(0.016, touching = true) }
        assertEquals(1L, game.questsCompleted())
        assertTrue(game.summary().contains("quest=slay"), game.summary())
    }

    @Test
    public fun autopilotRunIsDeterministic() {
        val first = runSliceTutorial(seed = 42L, ticks = 60 * 30)
        val second = runSliceTutorial(seed = 42L, ticks = 60 * 30)
        assertEquals(first.stateHash, second.stateHash)
        assertEquals(first.summary, second.summary)
        assertTrue(first.wave >= 1L, first.summary)
        assertNotEquals(
            first.stateHash,
            runSliceTutorial(seed = 7L, ticks = 60 * 30).stateHash,
        )
    }

    @Test
    public fun pauseLanguageAndHotReload() {
        val game = SliceTutorial(seed = 3L)
        game.tick(setOf("l"))
        game.tick()
        assertEquals(1L, game.language())
        assertTrue(
            game.drawnTexts().any { it.contains("Gameplay en Rotlang") },
            game.drawnTexts().toString(),
        )
        game.startGame()
        repeat(60) { game.tick(setOf("right")) }
        val scoreBefore = game.score()
        val tuned =
            SliceTutorial
                .loadScriptFile()
                .replace("val walkSpeed = 3.0", "val walkSpeed = 4.5")
        assertTrue(game.hotReload(tuned), game.lastError ?: "reload failed")
        assertEquals(4.5, game.speed(), 0.0001)
        assertEquals(scoreBefore, game.score())
        game.tick(setOf("p"))
        game.tick()
        assertEquals("pause", game.scene())
        game.tick(setOf("escape"))
        game.tick()
        assertEquals("game", game.scene())
        assertFalse(game.hotReload("fun broken( {"))
    }

    @Test
    public fun saveRoundTripAndV1Migration() {
        val game = SliceTutorial(seed = 5L)
        assertTrue(game.setGlobal("hudScore", RotValue.IntValue(987L)))
        assertTrue(game.setGlobal("questsCompleted", RotValue.IntValue(2L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":3"), save)
        val restored = SliceTutorial(seed = 6L)
        assertTrue(restored.loadGame(save))
        assertEquals(987L, restored.score())
        assertEquals(2L, restored.questsCompleted())
        val v1Save =
            """{"data":{"hudScore":111,"pickups":4},"format":"ma3d-save","version":1}"""
        assertTrue(restored.loadGame(v1Save))
        assertEquals(1L, restored.migratedFromVersion())
        assertEquals(111L, restored.score())
        assertEquals(4L, restored.pickups())
        assertFalse(restored.loadGame("junk"))
    }
}
