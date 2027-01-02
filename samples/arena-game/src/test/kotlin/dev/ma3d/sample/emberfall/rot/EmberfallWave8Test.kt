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
 * Wave-8 Emberfall: Act III, the Oathbound Deep — six oaths (buff +
 * curse), the shard forge, set bonuses, a deterministic contract per
 * night, ember rifts, the Emberlord echo ladder, companion bond
 * quests and journal entries 31-42. All of it lives in
 * `emberfall.rot`; these tests prove the systems run in Rotlang and
 * that save v6 round-trips while v5 saves migrate oathless.
 */
public class EmberfallWave8Test {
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

    @Test
    public fun oathTableIsCompleteAndSwearingAppliesBuffAndCurse() {
        val game = startedGame()
        for (index in 1L..6L) {
            assertTrue(game.oathName(index).isNotBlank(), "oath $index name")
            assertTrue(
                scriptText(game, "oathBuff", RotValue.IntValue(index)).isNotBlank(),
            )
            assertTrue(
                scriptText(game, "oathCurse", RotValue.IntValue(index)).isNotBlank(),
            )
            assertTrue(
                scriptText(game, "oathLore", RotValue.IntValue(index)).isNotBlank(),
            )
        }
        assertEquals(0L, game.oath())
        val baseDamage = scriptDouble(game, "damageMultiplier")
        assertTrue(game.swearOath(5L), "first oath is free")
        assertEquals(5L, game.oath())
        assertEquals(1L, game.oathsSworn())
        assertTrue(
            scriptDouble(game, "damageMultiplier") > baseDamage,
            "glass oath raises party damage",
        )
        assertTrue(scriptDouble(game, "oathDamageTakenMultiplier") > 1.0)
        assertTrue(scriptDouble(game, "critChanceNow") > 0.14)
        // Re-swearing the same oath is a no-op; a new one costs gold.
        assertFalse(game.swearOath(5L))
        assertFalse(game.swearOath(2L), "no gold to re-swear yet")
        assertTrue(game.setGlobal("gold", RotValue.IntValue(500L)))
        assertTrue(game.swearOath(2L))
        assertEquals(2L, game.oath())
        assertTrue(scriptDouble(game, "armorPoints") > 6.0)
        assertTrue(game.summary().contains("oath=2"), game.summary())
    }

    @Test
    public fun forgeSpendsShardsAndGoldAndFeedsStats() {
        val game = startedGame()
        // Nothing equipped: forging is refused, not a crash.
        assertFalse(game.forgeEquipped(1L))
        game.call(
            "grantGearAt",
            RotValue.IntValue(5L),
            RotValue.IntValue(1L),
            RotValue.FloatValue(200.0),
            RotValue.FloatValue(200.0),
        )
        assertEquals(5L, game.gearWeapon())
        assertTrue(game.setGlobal("shards", RotValue.IntValue(20L)))
        assertTrue(game.setGlobal("gold", RotValue.IntValue(500L)))
        val damageBefore = scriptDouble(game, "swordDamage")
        assertTrue(game.forgeEquipped(1L))
        assertEquals(1L, game.forgeWeapon())
        assertEquals(1L, game.forgeCount())
        assertTrue(game.shards() < 20L, "forge spends shards")
        assertTrue(game.gold() < 500L, "forge spends gold")
        assertTrue(
            scriptDouble(game, "swordDamage") > damageBefore,
            "forged weapon hits harder",
        )
        // Tier cap is respected.
        assertTrue(game.setGlobal("forgeWeapon", RotValue.IntValue(5L)))
        assertFalse(game.forgeEquipped(1L))
    }

    @Test
    public fun setBonusNeedsThreeMatchedPieces() {
        val game = startedGame()
        assertEquals(0L, game.setBonusTier())
        // Legendary weapon + armor + trinket (wave-7 gear table ids).
        for ((gearId, affix) in listOf(5L to 1L, 12L to 2L, 21L to 4L)) {
            game.call(
                "grantGearAt",
                RotValue.IntValue(gearId),
                RotValue.IntValue(affix),
                RotValue.FloatValue(200.0),
                RotValue.FloatValue(200.0),
            )
        }
        assertTrue(game.gearWeapon() > 0L, game.summary())
        assertTrue(game.gearArmor() > 0L, game.summary())
        assertTrue(game.gearTrinket() > 0L, game.summary())
        assertTrue(game.setBonusTier() >= 1L, "matched set pays out")
        assertTrue(scriptText(game, "setBonusName").isNotBlank())
        assertTrue(scriptDouble(game, "setDamageMultiplier") > 1.0)
    }

    @Test
    public fun contractIsDeterministicPerNightAndPaysOut() {
        val first = startedGame(seed = 7L)
        val second = startedGame(seed = 99L)
        // Same night, same contract, whatever the seed: it is signed
        // from the night number alone.
        assertEquals(first.contractKind(), second.contractKind())
        assertEquals(first.contractTarget(), second.contractTarget())
        assertEquals(1L, first.contractState())
        assertTrue(first.contractTitle().isNotBlank())
        for (night in 1L..12L) {
            val kind = scriptLong(first, "contractKindForNight", RotValue.IntValue(night))
            assertTrue(kind in 1L..6L, "night $night kind $kind")
            val target =
                scriptLong(first, "contractTargetForNight", RotValue.IntValue(night))
            assertTrue(target > 0L, "night $night target $target")
        }
        // Force a cull contract and finish it through the kill hook.
        assertTrue(first.setGlobal("contractKind", RotValue.IntValue(1L)))
        assertTrue(first.setGlobal("contractFoe", RotValue.StringValue("HUSK")))
        assertTrue(first.setGlobal("contractTarget", RotValue.IntValue(2L)))
        assertTrue(first.setGlobal("contractProgress", RotValue.IntValue(0L)))
        assertTrue(first.setGlobal("contractState", RotValue.IntValue(1L)))
        val goldBefore = first.gold()
        repeat(2) {
            val id =
                scriptLong(
                    first,
                    "spawnFoeByName",
                    RotValue.StringValue("HUSK"),
                    RotValue.FloatValue(640.0),
                    RotValue.FloatValue(300.0),
                )
            first.call(
                "damageFoe",
                RotValue.IntValue(id),
                RotValue.FloatValue(100000.0),
                RotValue.IntValue(1L),
                RotValue.BoolValue(false),
            )
        }
        assertEquals(2L, first.contractState(), first.summary())
        assertEquals(1L, first.contractsDone())
        assertTrue(first.gold() > goldBefore, "contract pays gold")
    }

    @Test
    public fun riftOpensSpillsAndClosesWithReward() {
        val game = startedGame()
        assertEquals(0L, game.riftState())
        game.call("openRift")
        assertEquals(1L, game.riftState())
        assertEquals(1L, game.riftsOpened())
        assertTrue(game.riftQuota() > 0L)
        // Let the rift spill its whole quota.
        repeat(60 * 20) { game.tick() }
        val riftFoes =
            game.entitiesOfKind("enemy").filter {
                (it.data["rift"] as? RotValue.IntValue)?.value == 1L
            }
        assertTrue(riftFoes.isNotEmpty(), "rift should have spilled foes")
        val goldBefore = game.gold()
        for (foe in riftFoes) {
            game.call(
                "damageFoe",
                RotValue.IntValue(foe.id),
                RotValue.FloatValue(100000.0),
                RotValue.IntValue(1L),
                RotValue.BoolValue(false),
            )
        }
        // Any late spawns get the same treatment until the quota is met.
        repeat(60 * 10) {
            if (game.riftsClosed() == 0L) {
                for (foe in game.entitiesOfKind("enemy")) {
                    val isRift =
                        (foe.data["rift"] as? RotValue.IntValue)?.value == 1L
                    if (isRift) {
                        game.call(
                            "damageFoe",
                            RotValue.IntValue(foe.id),
                            RotValue.FloatValue(100000.0),
                            RotValue.IntValue(1L),
                            RotValue.BoolValue(false),
                        )
                    }
                }
                game.tick()
            }
        }
        assertEquals(1L, game.riftsClosed(), game.summary())
        assertEquals(0L, game.riftState())
        assertTrue(game.gold() > goldBefore, "closing a rift pays")
    }

    @Test
    public fun echoLadderNeedsActTwoAndPaysPerTier() {
        val game = startedGame()
        assertFalse(game.callEcho(), "no echo before Act II")
        assertTrue(game.setGlobal("act", RotValue.IntValue(2L)))
        assertTrue(game.callEcho())
        assertTrue(game.echoActive())
        assertEquals(1L, game.echoTier())
        val boss =
            game.entitiesOfKind("enemy").firstOrNull {
                (it.data["echo"] as? RotValue.IntValue)?.value == 1L
            }
        assertTrue(boss != null, "echo boss should exist: ${game.summary()}")
        val goldBefore = game.gold()
        game.call(
            "damageFoe",
            RotValue.IntValue(boss!!.id),
            RotValue.FloatValue(1000000.0),
            RotValue.IntValue(1L),
            RotValue.BoolValue(false),
        )
        assertFalse(game.echoActive())
        assertEquals(1L, game.echoesSlain())
        assertEquals(1L, game.echoBestTier())
        assertTrue(game.gold() > goldBefore, "echo pays its tier reward")
        // The ladder climbs: next call is tier 2.
        assertTrue(game.callEcho())
        assertEquals(2L, game.echoTier())
    }

    @Test
    public fun bondQuestsAndJournalWave8() {
        val game = startedGame()
        assertEquals(0L, game.bondQuestsDone())
        assertTrue(game.bondLine().isNotBlank())
        assertTrue(game.setGlobal("kills", RotValue.IntValue(25L)))
        game.call("updateBondQuests")
        assertEquals(1L, game.bondQuestsDone())
        for (entry in 31L..42L) {
            assertTrue(
                scriptText(game, "journalTitle", RotValue.IntValue(entry))
                    .isNotBlank(),
                "journal $entry title",
            )
            assertTrue(
                scriptText(game, "journalBody", RotValue.IntValue(entry))
                    .isNotBlank(),
                "journal $entry body",
            )
        }
        assertEquals(54L, scriptLong(game, "journalEntryCount"))
    }

    @Test
    public fun inventoryFourthTabShowsOathsAndForge() {
        val game = startedGame()
        press(game, "v")
        assertEquals("inventory", game.scene())
        // Tab through gear -> factions -> journal -> oaths.
        press(game, "x")
        press(game, "x")
        press(game, "x")
        val texts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(texts.any { it.contains("OATHS") }, texts.toString())
        assertTrue(texts.any { it.contains("Oath of Embers") }, texts.toString())
        // Swear the Ember oath from the tab itself.
        press(game, "1")
        assertEquals(1L, game.oath())
        press(game, "escape")
        assertEquals("game", game.scene())
    }

    @Test
    public fun saveV6RoundTripsAndMigratesV5() {
        val game = startedGame(seed = 5L)
        assertTrue(game.swearOath(3L))
        assertTrue(game.setGlobal("forgeWeapon", RotValue.IntValue(4L)))
        assertTrue(game.setGlobal("contractsDone", RotValue.IntValue(7L)))
        assertTrue(game.setGlobal("riftsClosed", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("echoBestTier", RotValue.IntValue(3L)))
        assertTrue(game.setGlobal("bondQuestsDone", RotValue.IntValue(2L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":7"), save)

        val restored = EmberfallRotHost(seed = 5L)
        assertTrue(restored.loadGame(save))
        assertEquals(7L, restored.migratedFromVersion())
        assertEquals(3L, restored.oath())
        assertEquals(4L, restored.forgeWeapon())
        assertEquals(7L, restored.contractsDone())
        assertEquals(2L, restored.riftsClosed())
        assertEquals(3L, restored.echoBestTier())
        assertEquals(2L, restored.bondQuestsDone())

        // A v5 save (Act II keys, no oath) migrates oathless.
        val v5 =
            """{"data":{"gold":80,"act":2,"gearWeapon":5},""" +
                """"format":"ma3d-save","version":5}"""
        val migrated = EmberfallRotHost(seed = 5L)
        assertTrue(migrated.loadGame(v5))
        assertEquals(5L, migrated.migratedFromVersion())
        assertEquals(80L, migrated.gold())
        assertEquals(0L, migrated.oath())
        assertEquals(0L, migrated.forgeWeapon())
    }

    @Test
    public fun autopilotRunStaysDeterministicWithWave8() {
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
        assertTrue(first.second.contains("contract="), first.second)
        assertTrue(first.second.contains("oath="), first.second)
    }

    @Test
    public fun affixRerollCyclesDeterministicallyForShardsAndGold() {
        val game = startedGame()
        assertFalse(game.rerollAffix(2L), "empty armor slot cannot reroll")
        assertTrue(game.setGlobal("gearWeapon", RotValue.IntValue(5L)))
        assertTrue(game.setGlobal("gearWeaponAffix", RotValue.IntValue(1L)))
        assertTrue(game.setGlobal("shards", RotValue.IntValue(10L)))
        assertTrue(game.setGlobal("gold", RotValue.IntValue(500L)))
        assertTrue(game.rerollAffix(1L))
        assertEquals(1L, game.rerollsDone())
        assertEquals(
            2L,
            scriptLong(game, "equippedAffix", RotValue.IntValue(1L)),
            "affix cycles 1 -> 2, no RNG",
        )
        assertTrue(game.rerollAffix(1L))
        assertEquals(3L, scriptLong(game, "equippedAffix", RotValue.IntValue(1L)))
        // Broke heroes cannot reroll.
        assertTrue(game.setGlobal("shards", RotValue.IntValue(0L)))
        assertFalse(game.rerollAffix(1L))
        assertEquals(2L, game.rerollsDone())
    }
}
