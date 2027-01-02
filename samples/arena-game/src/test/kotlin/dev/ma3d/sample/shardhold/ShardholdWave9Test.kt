package dev.ma3d.sample.shardhold

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Wave-9 Shardhold: the Crown over the hold — three court edicts,
 * a siege wave every fifth wave from wave 10, crown shards from
 * champions forged into a permanent crown level, and the tithe on
 * interest. All in `shardhold/shardhold.rot`. Save v3.
 */
public class ShardholdWave9Test {
    private fun startedGame(seed: Long = 42L): ShardholdHost {
        val game = ShardholdHost(seed = seed)
        game.startGame()
        repeat(5) { game.tick() }
        assertEquals("game", game.scene())
        return game
    }

    private fun scriptLong(
        game: ShardholdHost,
        name: String,
        vararg args: RotValue,
    ): Long = (game.call(name, *args) as? RotValue.IntValue)?.value ?: -1L

    private fun scriptDouble(
        game: ShardholdHost,
        name: String,
    ): Double = (game.call(name) as? RotValue.FloatValue)?.value ?: -1.0

    @Test
    public fun edictTableAndIssuing() {
        val game = startedGame()
        for (index in 1L..3L) {
            assertTrue(game.edictName(index).isNotBlank(), "edict $index")
        }
        assertEquals(1.0, scriptDouble(game, "edictDamageMultiplier"))
        assertTrue(game.issueEdict(1L), "first edict is free")
        assertTrue(scriptDouble(game, "edictDamageMultiplier") > 1.0)
        assertTrue(scriptDouble(game, "edictCreepSpeedMultiplier") > 1.0, "the price is real")
        assertFalse(game.issueEdict(1L))
        assertFalse(game.issueEdict(2L), "re-issuing costs favour")
        assertTrue(game.setGlobal("courtFavor", RotValue.IntValue(10L)))
        assertTrue(game.issueEdict(3L))
        assertTrue(scriptDouble(game, "edictRangeMultiplier") > 1.0)
        assertTrue(game.courtLine().isNotBlank())
        assertTrue(game.summary().contains("edict=3"), game.summary())
    }

    @Test
    public fun titheBoostsInterestThenTaxesIt() {
        val game = startedGame()
        val plain = scriptLong(game, "interestFor", RotValue.IntValue(500L))
        assertTrue(plain > 0L)
        assertTrue(game.issueEdict(2L))
        val tithed = scriptLong(game, "interestFor", RotValue.IntValue(500L))
        assertTrue(tithed > plain, "tithe interest beats plain: $tithed vs $plain")
        assertTrue(game.courtTaxGold() > 0L, "the Court took its cut")
    }

    @Test
    public fun crownForgesFromChampionShards() {
        val game = startedGame()
        assertFalse(game.forgeCrown(), "no shards yet")
        repeat(3) { game.call("onChampionKilledWave9") }
        assertEquals(3L, game.crownShards())
        assertTrue(game.courtFavor() >= 9L, "champions earn favour")
        assertTrue(game.forgeCrown())
        assertEquals(1L, game.crownLevel())
        assertEquals(0L, game.crownShards())
        assertTrue(scriptDouble(game, "crownDamageMultiplier") > 1.0)
        assertTrue(game.summary().contains("crown=1"), game.summary())
    }

    @Test
    public fun siegeWaveQuotaAndCompletion() {
        val game = startedGame()
        val siege9 = game.call("siegeWave", RotValue.IntValue(9L)) as? RotValue.BoolValue
        assertEquals(false, siege9?.value)
        val siege10 = game.call("siegeWave", RotValue.IntValue(10L)) as? RotValue.BoolValue
        assertEquals(true, siege10?.value)
        for (wave in listOf(10L, 15L, 20L)) {
            val quota = scriptLong(game, "siegeQuotaForWave", RotValue.IntValue(wave))
            assertEquals(12L + wave, quota)
        }
        assertTrue(game.setGlobal("wave", RotValue.IntValue(10L)))
        game.call("startSiege")
        assertEquals(1L, game.siegeState())
        val goldBefore = game.gold()
        repeat(22) { game.call("onCreepKilledWave9") }
        assertEquals(0L, game.siegeState())
        assertEquals(1L, game.siegesSurvived())
        assertTrue(game.gold() > goldBefore, "a held siege pays")
        assertTrue(game.summary().contains("sieges=1"), game.summary())
    }

    @Test
    public fun saveV3RoundTripsAndMigratesV2() {
        val game = startedGame(seed = 5L)
        assertTrue(game.setGlobal("courtFavor", RotValue.IntValue(7L)))
        assertTrue(game.setGlobal("crownLevel", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("crownShards", RotValue.IntValue(1L)))
        assertTrue(game.setGlobal("siegesSurvived", RotValue.IntValue(1L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":3"), save)

        val restored = ShardholdHost(seed = 5L)
        assertTrue(restored.loadGame(save))
        assertEquals(3L, restored.migratedFromVersion())
        assertEquals(7L, restored.courtFavor())
        assertEquals(2L, restored.crownLevel())
        assertEquals(1L, restored.siegesSurvived())

        val v2 =
            """{"data":{"gold":300,"contractsDone":2,"championsSlain":1},""" +
                """"format":"ma3d-save","version":2}"""
        val migrated = ShardholdHost(seed = 5L)
        assertTrue(migrated.loadGame(v2))
        assertEquals(2L, migrated.migratedFromVersion())
        assertEquals(0L, migrated.crownLevel())
        assertEquals(2L, migrated.contractsDone())
    }
}
