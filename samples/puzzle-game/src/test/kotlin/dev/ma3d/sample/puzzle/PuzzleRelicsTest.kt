package dev.ma3d.sample.puzzle

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Wave-7 relics/elites/cursed rooms in `puzzle/endless.rot`: a relic
 * draft after the Star Warden, stacking run modifiers, elite foes
 * from room 6, cursed seventh rooms and save v4 migrating v3.
 */
public class PuzzleRelicsTest {
    private fun startedGame(seed: Long = 42L): PuzzleEndlessHost {
        val game = PuzzleEndlessHost(seed = seed)
        game.startGame()
        repeat(5) { game.tick() }
        assertEquals("game", game.scene())
        return game
    }

    private fun press(
        game: PuzzleEndlessHost,
        vararg keys: String,
    ) {
        game.tick(keys.toSet())
        game.tick()
    }

    private fun scriptBool(
        game: PuzzleEndlessHost,
        name: String,
        vararg args: RotValue,
    ): Boolean = (game.call(name, *args) as? RotValue.BoolValue)?.value ?: false

    @Test
    public fun relicDraftOffersThreeAndStacks() {
        val game = startedGame()
        assertFalse(game.draftPending())
        game.call("startRelicDraft")
        assertTrue(game.draftPending())
        press(game, "1")
        assertFalse(game.draftPending())
        assertEquals(1L, game.draftsTaken())
        assertEquals(1L, game.totalRelics())
        assertTrue(game.summary().contains("relics=1"), game.summary())
        // A second draft stacks another relic.
        game.call("startRelicDraft")
        assertTrue(
            scriptBool(game, "takeRelic", RotValue.IntValue(2L)),
        )
        assertEquals(2L, game.totalRelics())
    }

    @Test
    public fun draftChoicesAreDistinct() {
        val game = startedGame()
        val choices =
            (0L..2L).map { slot ->
                (
                    game.call("draftChoice", RotValue.IntValue(slot))
                        as? RotValue.IntValue
                )?.value ?: -1L
            }
        assertEquals(3, choices.toSet().size, choices.toString())
        assertTrue(choices.all { it in 0L..5L }, choices.toString())
    }

    @Test
    public fun cursedRoomMath() {
        val game = startedGame()
        assertTrue(game.setGlobal("room", RotValue.IntValue(7L)))
        assertTrue(scriptBool(game, "isCursedRoom"))
        assertTrue(game.setGlobal("room", RotValue.IntValue(8L)))
        assertFalse(scriptBool(game, "isCursedRoom"))
        // Boss rooms are never cursed, even on a multiple of seven.
        val bossRoom = (1L..60L).first { it % 7L == 0L && it % 5L == 0L }
        assertTrue(game.setGlobal("room", RotValue.IntValue(bossRoom)))
        assertFalse(
            scriptBool(game, "isCursedRoom"),
            "room $bossRoom is a boss room",
        )
    }

    @Test
    public fun greedRelicRaisesScoreMultiplier() {
        val game = startedGame()
        val before =
            (
                game.call("scoreMultiplier")
                    as? RotValue.IntValue
            )?.value ?: -1L
        assertTrue(game.setGlobal("relicGreed", RotValue.IntValue(2L)))
        val after =
            (
                game.call("scoreMultiplier")
                    as? RotValue.IntValue
            )?.value ?: -1L
        assertEquals(before + 2L, after)
    }

    @Test
    public fun dailyDescentReseedsAndDoublesScore() {
        val game = startedGame()
        assertFalse(game.dailyMode())
        val classic =
            (
                game.call("scoreMultiplier")
                    as? RotValue.IntValue
            )?.value ?: -1L
        game.call("startDaily")
        assertTrue(game.dailyMode())
        assertEquals("game", game.scene())
        val daily =
            (
                game.call("scoreMultiplier")
                    as? RotValue.IntValue
            )?.value ?: -1L
        assertEquals(classic * 2L, daily)
        assertTrue(game.summary().contains("daily=1"), game.summary())
        val seedA =
            (
                game.call(
                    "dailySeedFor",
                    RotValue.IntValue(2027L),
                    RotValue.IntValue(1L),
                    RotValue.IntValue(1L),
                ) as? RotValue.IntValue
            )?.value ?: -1L
        val seedB =
            (
                game.call(
                    "dailySeedFor",
                    RotValue.IntValue(2027L),
                    RotValue.IntValue(1L),
                    RotValue.IntValue(2L),
                ) as? RotValue.IntValue
            )?.value ?: -2L
        assertTrue(seedA != seedB && seedA > 0L, "$seedA vs $seedB")
    }

    @Test
    public fun saveV4RoundTripAndV3Migration() {
        val game = startedGame()
        game.call("startRelicDraft")
        press(game, "2")
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":5"), save)
        val restored = PuzzleEndlessHost(seed = 7L)
        assertTrue(restored.loadGame(save))
        assertEquals(5L, restored.migratedFromVersion())
        assertEquals(1L, restored.draftsTaken())
        val v3Save =
            """{"data":{"bestRoom":6,"coins":40},"format":"ma3d-save","version":3}"""
        assertTrue(restored.loadGame(v3Save))
        assertEquals(3L, restored.migratedFromVersion())
        assertEquals(40L, restored.coins())
    }
}

public class PuzzleGhostShopTest {
    @Test
    public fun ghostPaceAndTierTwoUpgrades() {
        val game = PuzzleEndlessHost(seed = 42L)
        game.startGame()
        repeat(5) { game.tick() }
        assertEquals(1L, game.ghostRoom())
        game.call("updateGhost", RotValue.FloatValue(56.0))
        assertTrue(game.ghostRoom() >= 2, game.summary())
        game.call("earnCoinsAtPlayer", RotValue.IntValue(500L))
        val coinsBefore = game.coins()
        game.call("buyUpgrade", RotValue.IntValue(5L))
        assertEquals(1L, game.upgradeRank(5))
        assertTrue(game.coins() < coinsBefore)
        game.call("buyUpgrade", RotValue.IntValue(6L))
        assertEquals(1L, game.upgradeRank(6))
        val before = game.coins()
        game.call("earnCoinsAtPlayer", RotValue.IntValue(10L))
        // 10 + 1 greed (room 1 is not cursed).
        assertEquals(before + 11, game.coins())
    }
}
