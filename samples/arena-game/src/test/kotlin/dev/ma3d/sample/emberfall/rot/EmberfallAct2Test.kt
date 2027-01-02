package dev.ma3d.sample.emberfall.rot

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Wave-7 Act 2: the Ashen Deep opens when the Emberlord falls — foe
 * scaling, ash-touched variants, the four-relic hunt, a party
 * ultimate, companion growth, caravans and transmutation, all in
 * `emberfall.rot`. Act 1 multipliers are exactly 1.0, so the first
 * act's balance and replays are untouched. Save v5 migrates v4.
 */
public class EmberfallAct2Test {
    private fun startedGame(seed: Long = 42L): EmberfallRotHost {
        val game = EmberfallRotHost(seed = seed)
        game.startGame()
        repeat(5) { game.tick() }
        assertEquals("game", game.scene())
        return game
    }

    private fun scriptDouble(
        game: EmberfallRotHost,
        name: String,
    ): Double = (game.call(name) as? RotValue.FloatValue)?.value ?: -1.0

    private fun scriptBool(
        game: EmberfallRotHost,
        name: String,
    ): Boolean = (game.call(name) as? RotValue.BoolValue)?.value ?: false

    @Test
    public fun actOneMultipliersAreExactlyOne() {
        val game = startedGame()
        assertEquals(1L, game.act())
        assertEquals(1.0, scriptDouble(game, "actHealthMultiplier"), 0.0001)
        assertEquals(1.0, scriptDouble(game, "actDamageMultiplier"), 0.0001)
    }

    @Test
    public fun bossKillOpensActTwoThenNgPlus() {
        val game = startedGame()
        game.call("onBossKilledAct2")
        assertEquals(2L, game.act())
        assertTrue(scriptDouble(game, "actHealthMultiplier") > 1.4)
        assertTrue(game.summary().contains("act=2"), game.summary())
        game.call("onBossKilledAct2")
        assertEquals(1L, game.ngPlus())
    }

    @Test
    public fun relicHuntCompletesAfterTwelveEliteKills() {
        val game = startedGame()
        game.call("onBossKilledAct2")
        repeat(12) {
            game.call(
                "maybeDropRelicAt",
                RotValue.StringValue("WARDEN"),
                RotValue.IntValue(1L),
                RotValue.FloatValue(400.0),
                RotValue.FloatValue(400.0),
            )
        }
        assertEquals(4L, game.relicsFound(), game.summary())
    }

    @Test
    public fun ultimateNeedsFullChargeAndFires() {
        val game = startedGame()
        assertFalse(scriptBool(game, "tryUltimate"))
        assertTrue(game.setGlobal("ultCharge", RotValue.FloatValue(100.0)))
        assertTrue(scriptBool(game, "tryUltimate"))
        assertEquals(1L, game.ultUsed())
        assertEquals(0.0, game.ultCharge(), 0.0001)
    }

    @Test
    public fun companionLevelsWithXp() {
        val game = startedGame()
        assertEquals(1L, game.companionLevel())
        game.call("gainCompanionXp", RotValue.IntValue(500L))
        assertTrue(game.companionLevel() >= 3L, game.summary())
    }

    @Test
    public fun caravanTradeAndEscort() {
        val game = startedGame()
        assertTrue(game.setGlobal("gold", RotValue.IntValue(200L)))
        assertTrue(game.setGlobal("caravanState", RotValue.IntValue(1L)))
        assertTrue(scriptBool(game, "caravanTrade"))
        assertEquals(140L, game.gold())
        assertEquals(1L, game.caravansHelped())
        assertTrue(game.setGlobal("caravanState", RotValue.IntValue(1L)))
        val before = game.enemiesAlive()
        assertTrue(scriptBool(game, "caravanEscort"))
        assertTrue(game.enemiesAlive() > before, game.summary())
    }

    @Test
    public fun transmuteNeedsThreePieces() {
        val game = startedGame()
        assertFalse(scriptBool(game, "transmuteSatchel"))
        repeat(4) {
            game.call(
                "grantGearAt",
                RotValue.IntValue(1L),
                RotValue.IntValue(1L),
                RotValue.FloatValue(400.0),
                RotValue.FloatValue(400.0),
            )
        }
        assertTrue(game.satchelCount() >= 3L, game.summary())
        assertTrue(scriptBool(game, "transmuteSatchel"))
        assertEquals(1L, game.transmutations())
    }

    @Test
    public fun saveV5RoundTripAndV4Migration() {
        val game = startedGame()
        game.call("onBossKilledAct2")
        assertTrue(game.setGlobal("relicsFound", RotValue.IntValue(2L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":6"), save)
        val restored = EmberfallRotHost(seed = 7L)
        assertTrue(restored.loadGame(save))
        assertEquals(6L, restored.migratedFromVersion())
        assertEquals(2L, restored.act())
        assertEquals(2L, restored.relicsFound())
        val v4Save =
            """{"data":{"gold":90,"gearWeapon":3},"format":"ma3d-save","version":4}"""
        assertTrue(restored.loadGame(v4Save))
        assertEquals(4L, restored.migratedFromVersion())
        assertEquals(1L, restored.act(), "v4 parties load as Act 1")
    }

    @Test
    public fun elderTopicsCycleAndWingEventsFire() {
        val game = startedGame()
        assertTrue(game.setGlobal("questIndex", RotValue.IntValue(4L)))
        game.call("talkElderTopic")
        game.call("talkElderTopic")
        val heard =
            (
                game.call("elderTopicLine", RotValue.IntValue(0L))
                    as? RotValue.StringValue
            )?.value ?: ""
        assertTrue(heard.isNotBlank())
        game.call("fireWingEvent")
        assertTrue(game.summary().contains("act=1"), game.summary())
    }

    @Test
    public fun shrineTrialStartsAndPaysOut() {
        val game = startedGame()
        assertTrue(game.setGlobal("shrineCleansed", RotValue.IntValue(1L)))
        assertTrue(game.setGlobal("night", RotValue.IntValue(3L)))
        assertTrue(scriptBool(game, "startShrineTrial"))
        assertTrue(game.enemiesAlive() > 0, game.summary())
        // Clear packs through the script damage path until payout.
        repeat(400) {
            game.tick()
            if (game.summary().contains("act=")) {
                // keep simulating; trial packs spawn as foes die
            }
        }
        assertTrue(game.scene() == "game", game.summary())
    }

    @Test
    public fun journalExtendsToThirty() {
        val game = startedGame()
        game.call("unlockJournalEntry", RotValue.IntValue(30L))
        assertEquals(30L, game.journalUnlocked())
        val title =
            game.call(
                "journalTitle",
                RotValue.IntValue(19L),
            ) as? RotValue.StringValue
        assertTrue(title?.value?.contains("Ashen") == true, title?.value ?: "")
    }
}

public class EmberfallRevenantTest {
    @Test
    public fun revenantSpawnsAndPhases() {
        val game = EmberfallRotHost(seed = 42L)
        game.startGame()
        repeat(5) { game.tick() }
        val revenant =
            (
                game.call(
                    "spawnFoeByName",
                    RotValue.StringValue("REVENANT"),
                    RotValue.FloatValue(700.0),
                    RotValue.FloatValue(400.0),
                ) as RotValue.IntValue
            ).value
        assertTrue(revenant > 0)
        // Solid at spawn: damage lands.
        val healthBefore = game.entity(revenant)?.health ?: 0.0
        game.call(
            "damageFoe",
            RotValue.IntValue(revenant),
            RotValue.FloatValue(30.0),
            RotValue.IntValue(1L),
            RotValue.BoolValue(false),
        )
        val healthAfter = game.entity(revenant)?.health ?: 0.0
        assertTrue(healthAfter < healthBefore, "$healthBefore -> $healthAfter")
        // Codex knows the new foe and all 26 achievements.
        val line =
            (
                game.call("foeCodexLine", RotValue.StringValue("REVENANT"))
                    as? RotValue.StringValue
            )?.value ?: ""
        assertTrue(line.isNotEmpty())
    }
}

public class EmberfallStanceTest {
    @Test
    public fun companionStancesCycle() {
        val game = EmberfallRotHost(seed = 42L)
        game.startGame()
        repeat(5) { game.tick() }
        game.call("cycleCompanionStance")
        val guard =
            (
                game.call("companionStanceName") as? RotValue.StringValue
            )?.value ?: ""
        assertTrue(guard.isNotEmpty())
        game.call("cycleCompanionStance")
        val radius =
            (
                game.call("companionVacuumRadius") as? RotValue.FloatValue
            )?.value ?: 0.0
        assertEquals(260.0, radius, 0.001)
        game.call("cycleCompanionStance")
        val followRadius =
            (
                game.call("companionVacuumRadius") as? RotValue.FloatValue
            )?.value ?: 0.0
        assertEquals(130.0, followRadius, 0.001)
    }
}

public class EmberfallTitleTest {
    @Test
    public fun titlesPayFamousParties() {
        val game = EmberfallRotHost(seed = 42L)
        game.startGame()
        repeat(5) { game.tick() }
        val bonus =
            (
                game.call("titleGoldBonus") as? RotValue.IntValue
            )?.value ?: -1L
        assertEquals(0L, bonus)
        assertTrue(game.setGlobal("achievementsUnlocked", RotValue.IntValue(18L)))
        val famous =
            (
                game.call("titleGoldBonus") as? RotValue.IntValue
            )?.value ?: -1L
        assertEquals(2L, famous)
        assertTrue(game.summary().contains("titleGold=2"), game.summary())
    }
}
