package dev.ma3d.sample.slice

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave 7 vertical slice (chapter 6 of `scripts/game.rot`): boss waves
 * with phases, a gold shop, dash and achievements, plus save v3 with
 * migration from v2/v1 by key presence.
 */
public class SliceWave7Test {
    private fun press(
        game: SliceTutorial,
        vararg keys: String,
    ) {
        game.tick(keys.toSet())
        game.tick()
    }

    @Test
    public fun shopSpendsGoldAndRefusesWhenBroke() {
        val game = SliceTutorial(seed = 11L)
        game.startGame()
        assertTrue(game.setGlobal("gold", RotValue.IntValue(100L)))
        press(game, "2")
        assertEquals(75L, game.gold())
        assertEquals(1L, game.shopPurchases())
        assertTrue(game.potions() >= 1L, game.summary())
        assertTrue(game.setGlobal("gold", RotValue.IntValue(5L)))
        press(game, "3")
        assertEquals(5L, game.gold())
        assertEquals(1L, game.shopPurchases())
    }

    @Test
    public fun bossWaveSpawnsBossWithPhase() {
        val game = SliceTutorial(seed = 12L)
        game.startGame()
        assertTrue(game.setGlobal("wave", RotValue.IntValue(3L)))
        game.call("startWave")
        assertEquals(4L, game.wave())
        assertEquals(1L, game.bossPhase())
        assertTrue(game.enemiesAlive() >= 1, game.summary())
        game.tick()
        assertTrue(
            game.drawnTexts().any { it.contains("BOSS") },
            game.drawnTexts().toString(),
        )
    }

    @Test
    public fun dashCountsAndCoolsDown() {
        val game = SliceTutorial(seed = 13L)
        game.startGame()
        press(game, "shift", "right")
        assertEquals(1L, game.dashesUsed())
        press(game, "shift", "right")
        assertEquals(1L, game.dashesUsed(), "dash must respect its cooldown")
    }

    @Test
    public fun questChainReachesBossQuest() {
        val game = SliceTutorial(seed = 14L)
        game.startGame()
        game.call("startQuest", RotValue.StringValue("gold"), RotValue.IntValue(1L))
        game.call("advanceQuest", RotValue.StringValue("gold"), RotValue.IntValue(1L))
        assertTrue(game.summary().contains("quest=boss"), game.summary())
    }

    @Test
    public fun saveV3RoundTripAndV2Migration() {
        val game = SliceTutorial(seed = 15L)
        game.startGame()
        assertTrue(game.setGlobal("bossesSlain", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("achievementsDone", RotValue.IntValue(1L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":3"), save)
        val restored = SliceTutorial(seed = 16L)
        assertTrue(restored.loadGame(save))
        assertEquals(3L, restored.migratedFromVersion())
        assertEquals(2L, restored.bossesSlain())
        assertEquals(1L, restored.achievementsDone())
        val v2Save =
            """{"data":{"hudScore":50,"questsCompleted":1},"format":"ma3d-save","version":2}"""
        assertTrue(restored.loadGame(v2Save))
        assertEquals(2L, restored.migratedFromVersion())
        assertEquals(50L, restored.score())
    }
}

public class SliceShieldTest {
    @Test
    public fun shieldCharmBlocksContact() {
        val game = SliceTutorial(seed = 5L)
        game.startGame()
        repeat(5) { game.tick() }
        game.setGlobal("gold", RotValue.IntValue(100L))
        val bought =
            (
                game.call("buyFromShop", RotValue.IntValue(4L))
                    as? RotValue.BoolValue
            )?.value ?: false
        assertTrue(bought)
        assertEquals(55L, game.gold())
        assertEquals(1L, game.shieldCharges())
        val healthBefore = (game.call("heroHealthNow") as? RotValue.FloatValue)?.value ?: 0.0
        game.call(
            "hurtHeroSlice",
            RotValue.FloatValue(20.0),
            RotValue.FloatValue(0.016),
        )
        val healthAfter = (game.call("heroHealthNow") as? RotValue.FloatValue)?.value ?: 0.0
        assertEquals(healthBefore, healthAfter, 0.001)
    }
}
