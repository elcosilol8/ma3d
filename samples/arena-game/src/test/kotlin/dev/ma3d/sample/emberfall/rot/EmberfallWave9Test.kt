package dev.ma3d.sample.emberfall.rot

import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.stdlib.DrawCommand
import dev.ma3d.sample.emberfall.coop.EmberfallRotAutopilot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Wave-9 Emberfall: Act IV, the Ashen Court — six edicts, favour and
 * rank, champion duels, the third-night siege, greater relics forged
 * from the four lesser ones, the tithe and journal entries 43-54.
 * All of it lives in `emberfall.rot`; these tests prove the systems
 * run in Rotlang and that save v7 round-trips while v6 saves migrate
 * with the Court still travelling.
 */
public class EmberfallWave9Test {
    private fun startedGame(seed: Long = 42L): EmberfallRotHost {
        val game = EmberfallRotHost(seed = seed)
        game.startGame()
        repeat(5) { game.tick() }
        assertEquals("game", game.scene())
        return game
    }

    private fun press(
        game: EmberfallRotHost,
        vararg keys: String,
    ) {
        game.tickKeys(keys.toSet())
        game.tick()
    }

    private fun scriptLong(
        game: EmberfallRotHost,
        name: String,
        vararg args: RotValue,
    ): Long = (game.call(name, *args) as? RotValue.IntValue)?.value ?: -1L

    private fun scriptDouble(
        game: EmberfallRotHost,
        name: String,
        vararg args: RotValue,
    ): Double = (game.call(name, *args) as? RotValue.FloatValue)?.value ?: -1.0

    private fun scriptText(
        game: EmberfallRotHost,
        name: String,
        vararg args: RotValue,
    ): String = (game.call(name, *args) as? RotValue.StringValue)?.value ?: ""

    /** Opens Act IV the honest way: relics held, an echo slain. */
    private fun courtGame(seed: Long = 42L): EmberfallRotHost {
        val game = startedGame(seed)
        assertFalse(game.act4Unlocked())
        assertFalse(game.openAct4(), "the Court does not arrive early")
        assertTrue(game.setGlobal("relicsFound", RotValue.IntValue(4L)))
        assertTrue(game.setGlobal("echoesSlain", RotValue.IntValue(1L)))
        assertTrue(game.act4Unlocked())
        assertTrue(game.openAct4())
        assertEquals(1L, game.courtState())
        assertFalse(game.openAct4(), "the Court arrives once")
        return game
    }

    @Test
    public fun edictTableIsCompleteAndEdictsFeedStats() {
        val game = courtGame()
        for (index in 1L..6L) {
            assertTrue(game.edictName(index).isNotBlank(), "edict $index name")
            assertTrue(game.edictFavour(index).isNotBlank(), "edict $index favour")
            assertTrue(game.edictPrice(index).isNotBlank(), "edict $index price")
            assertTrue(
                scriptText(game, "edictLore", RotValue.IntValue(index)).isNotBlank(),
                "edict $index lore",
            )
        }
        val baseDamage = scriptDouble(game, "damageMultiplier")
        assertTrue(game.issueEdict(3L), "first edict is free")
        assertEquals(3L, game.courtEdict())
        assertTrue(scriptDouble(game, "damageMultiplier") > baseDamage, "Hunt edict raises damage")
        assertTrue(scriptDouble(game, "edictDamageTakenMultiplier") > 1.0, "and its price is real")
        assertFalse(game.issueEdict(3L), "same edict is a no-op")
        assertFalse(game.issueEdict(9L), "no ninth edict")
        val favorBefore = game.courtFavor()
        assertTrue(game.issueEdict(2L), "re-issuing costs favour")
        assertTrue(game.courtFavor() < favorBefore)
        assertTrue(scriptDouble(game, "armorPoints") > 6.0, "Vigil edict armours the party")
        assertTrue(game.summary().contains("edict=2"), game.summary())
        assertTrue(game.summary().contains("court=1:"), game.summary())
    }

    @Test
    public fun courtRankLadderAndFavor() {
        val game = courtGame()
        assertTrue(game.courtFavor() >= 10L, "arrival favour grants the first rank")
        assertTrue(game.courtRank() >= 1L)
        for (rank in 0L..5L) {
            assertTrue(game.courtRankName(rank).isNotBlank(), "rank $rank name")
        }
        assertEquals(120L, scriptLong(game, "courtFavorForRank", RotValue.IntValue(5L)))
        game.call("gainCourtFavor", RotValue.IntValue(200L))
        assertEquals(5L, game.courtRank())
        game.call("gainCourtFavor", RotValue.IntValue(-1_000L))
        assertEquals(0L, game.courtFavor(), "favour never goes negative")
        assertEquals(0L, game.courtRank())
    }

    @Test
    public fun titheTaxesOnlyUnderTheTitheEdict() {
        val game = courtGame()
        assertEquals(0L, scriptLong(game, "courtTaxForNight"), "no edict, no tax")
        assertTrue(game.issueEdict(1L))
        val tax = scriptLong(game, "courtTaxForNight")
        assertTrue(tax > 0L)
        assertTrue(game.setGlobal("gold", RotValue.IntValue(500L)))
        val paid = scriptLong(game, "payCourtTax")
        assertEquals(tax, paid)
        assertEquals(500L - tax, game.gold())
        assertEquals(1L, game.courtTaxesPaid())
        assertEquals(tax, game.courtTaxGold())
        // A short tithe costs favour instead of failing.
        assertTrue(game.setGlobal("gold", RotValue.IntValue(0L)))
        val favorBefore = game.courtFavor()
        assertEquals(0L, scriptLong(game, "payCourtTax"))
        assertTrue(game.courtFavor() < favorBefore)
    }

    @Test
    public fun duelCallsChampionAndPaysOnWin() {
        val game = courtGame()
        assertTrue(game.callDuel())
        assertEquals(1L, game.duelState())
        assertFalse(game.callDuel(), "one duel at a time")
        assertTrue(game.duelChampionName(0L).isNotBlank())
        val champion =
            game.entitiesOfKind("enemy").firstOrNull {
                (it.data["duel"] as? RotValue.IntValue)?.value == 1L
            }
        assertTrue(champion != null, "duel champion should exist: ${game.summary()}")
        val goldBefore = game.gold()
        game.call(
            "damageFoe",
            RotValue.IntValue(champion!!.id),
            RotValue.FloatValue(1000000.0),
            RotValue.IntValue(1L),
            RotValue.BoolValue(false),
        )
        assertEquals(0L, game.duelState())
        assertEquals(1L, game.courtDuelsWon())
        assertTrue(game.gold() > goldBefore, "the Court pays its duellists")
    }

    @Test
    public fun siegeIsDeterministicAndCompletesOnQuota() {
        val game = courtGame()
        for (night in 1L..12L) {
            val quota = scriptLong(game, "siegeQuotaForNight", RotValue.IntValue(night))
            assertTrue(quota > 10L, "night $night quota $quota")
        }
        game.call("startSiege")
        assertEquals(1L, game.siegeState())
        assertTrue(game.siegeQuota() > 0L)
        val goldBefore = game.gold()
        repeat(game.siegeQuota().toInt()) {
            game.call(
                "onFoeKilledWave9",
                RotValue.StringValue("HUSK"),
                RotValue.BoolValue(false),
                RotValue.BoolValue(false),
            )
        }
        assertEquals(game.siegeQuota(), game.siegeKills())
        game.call("updateSiege", RotValue.FloatValue(0.016))
        assertEquals(0L, game.siegeState())
        assertEquals(1L, game.siegesSurvived())
        assertTrue(game.gold() > goldBefore, "a broken siege pays")
        assertTrue(game.summary().contains("sieges=1"), game.summary())
    }

    @Test
    public fun greaterRelicsForgeOnceEachAndFeedStats() {
        val game = courtGame()
        assertFalse(game.forgeGreaterRelic(1L), "no shards or gold yet")
        assertTrue(game.setGlobal("shards", RotValue.IntValue(100L)))
        assertTrue(game.setGlobal("gold", RotValue.IntValue(2_000L)))
        val armorBefore = scriptDouble(game, "armorPoints")
        assertTrue(game.forgeGreaterRelic(1L))
        assertTrue(game.hasGreaterRelic(1L))
        assertFalse(game.forgeGreaterRelic(1L), "each greater relic forges once")
        assertTrue(scriptDouble(game, "armorPoints") > armorBefore)
        assertTrue(game.forgeGreaterRelic(2L))
        assertTrue(game.forgeGreaterRelic(4L))
        assertEquals(3L, game.greaterRelics())
        assertTrue(scriptDouble(game, "critChanceNow") > 0.14)
        for (index in 1L..4L) {
            assertTrue(game.greaterRelicName(index).isNotBlank(), "relic $index")
        }
        assertFalse(game.forgeGreaterRelic(5L))
    }

    @Test
    public fun defyingTheCourtEndsEdicts() {
        val game = courtGame()
        assertTrue(game.issueEdict(6L))
        assertTrue(game.defyCourt())
        assertEquals(2L, game.courtState())
        assertEquals(0L, game.courtEdict(), "defiance voids the edict")
        assertFalse(game.issueEdict(1L), "a defied Court issues nothing")
        assertFalse(game.defyCourt(), "defiance is once")
        assertTrue(game.act4Name().isNotBlank())
        assertTrue(game.courtLine().isNotBlank())
    }

    @Test
    public fun journalWave9EntriesAreComplete() {
        val game = startedGame()
        for (entry in 43L..54L) {
            assertTrue(
                scriptText(game, "journalTitle", RotValue.IntValue(entry)).isNotBlank(),
                "journal $entry title",
            )
            assertTrue(
                scriptText(game, "journalBody", RotValue.IntValue(entry)).isNotBlank(),
                "journal $entry body",
            )
        }
        assertEquals(54L, scriptLong(game, "journalEntryCount"))
    }

    @Test
    public fun inventoryFifthTabShowsTheCourt() {
        val game = courtGame()
        press(game, "v")
        assertEquals("inventory", game.scene())
        repeat(4) { press(game, "x") }
        val texts = game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(texts.any { it.contains("ASHEN COURT") }, texts.toString())
        assertTrue(texts.any { it.contains("Edict of the Tithe") }, texts.toString())
        press(game, "3")
        assertEquals(3L, game.courtEdict(), "edicts issue from the tab")
        press(game, "escape")
        assertEquals("game", game.scene())
    }

    @Test
    public fun saveV7RoundTripsAndMigratesV6() {
        val game = courtGame(seed = 5L)
        assertTrue(game.issueEdict(4L))
        assertTrue(game.setGlobal("courtDuelsWon", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("siegesSurvived", RotValue.IntValue(1L)))
        assertTrue(game.setGlobal("greaterRelicMask", RotValue.IntValue(5L)))
        assertTrue(game.setGlobal("greaterRelics", RotValue.IntValue(2L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":7"), save)

        val restored = EmberfallRotHost(seed = 5L)
        assertTrue(restored.loadGame(save))
        assertEquals(7L, restored.migratedFromVersion())
        assertEquals(1L, restored.courtState())
        assertEquals(4L, restored.courtEdict())
        assertEquals(2L, restored.courtDuelsWon())
        assertEquals(1L, restored.siegesSurvived())
        assertEquals(5L, restored.greaterRelicMask())
        assertTrue(restored.hasGreaterRelic(1L))
        assertTrue(restored.hasGreaterRelic(3L))

        // A v6 save (oath keys, no Court) migrates Court-travelling.
        val v6 =
            """{"data":{"gold":90,"act":2,"oath":3,"relicsFound":4,""" +
                """"echoesSlain":1},"format":"ma3d-save","version":6}"""
        val migrated = EmberfallRotHost(seed = 5L)
        assertTrue(migrated.loadGame(v6))
        assertEquals(6L, migrated.migratedFromVersion())
        assertEquals(90L, migrated.gold())
        assertEquals(0L, migrated.courtState())
        assertTrue(migrated.act4Unlocked(), "the gate survives migration")
    }

    @Test
    public fun autopilotRunStaysDeterministicWithWave9() {
        fun run(seed: Long): Pair<String, String> {
            val game = EmberfallRotHost(seed = seed)
            val autopilot = EmberfallRotAutopilot()
            autopilot.run(game, 60 * 60)
            return game.stateHash() to game.summary()
        }
        val first = run(2027L)
        val second = run(2027L)
        assertEquals(first, second)
        assertNotEquals(first.first, run(2028L).first)
        assertTrue(first.second.contains("court="), first.second)
        assertTrue(first.second.contains("greater="), first.second)
    }
}
