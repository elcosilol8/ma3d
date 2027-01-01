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
 * Wave-7 Emberfall: the legacy Kotlin edition's unique systems —
 * difficulty director, procedural wings, item database/satchel, save
 * migration — migrated into `emberfall.rot`, plus factions, night
 * mutators, elite affixes and the journal. The Kotlin edition is
 * deleted; these tests prove the systems live in Rotlang now.
 */
public class EmberfallWave7Test {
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
    public fun wingIsSeededAndInRange() {
        val first = startedGame(seed = 99L)
        val second = startedGame(seed = 99L)
        assertTrue(first.wingIndex() in 0L..5L, first.summary())
        assertEquals(first.wingIndex(), second.wingIndex())
        assertTrue(scriptText(first, "wingName").isNotBlank())
        assertTrue(scriptText(first, "wingRoleName").isNotBlank())
        // Wing features exist in the world: torches/chests/traps beyond
        // the hand-laid baseline, and the dungeon still has enemies.
        assertTrue(first.enemiesAlive() > 0, first.summary())
        assertTrue(first.summary().contains("wing="), first.summary())
    }

    @Test
    public fun directorCyclesPhasesAndBudgets() {
        val game = startedGame()
        assertEquals(0L, game.directorPhase())
        assertTrue(game.directorStress() in 0.0..1.0)
        // The budget multiplier is bounded whatever the phase/stress.
        for (phase in 0L..3L) {
            assertTrue(game.setGlobal("directorPhase", RotValue.IntValue(phase)))
            val multiplier = scriptDouble(game, "directorBudgetMultiplier")
            assertTrue(multiplier in 0.45..1.6, "phase=$phase mult=$multiplier")
        }
        assertTrue(game.setGlobal("directorPhase", RotValue.IntValue(0L)))
        // Legacy threat model: closer + healthier + more damage = worse.
        val near =
            scriptDouble(
                game,
                "threatOf",
                RotValue.FloatValue(40.0),
                RotValue.FloatValue(60.0),
                RotValue.FloatValue(1.0),
            )
        val far =
            scriptDouble(
                game,
                "threatOf",
                RotValue.FloatValue(0.0),
                RotValue.FloatValue(500.0),
                RotValue.FloatValue(0.2),
            )
        assertTrue(near > far, "near=$near far=$far")
        // Advancing phases by hand walks the four-beat cycle.
        game.call("directorAdvancePhase")
        assertEquals(1L, game.directorPhase())
        game.call("directorAdvancePhase")
        assertEquals(2L, game.directorPhase())
    }

    @Test
    public fun directorMercyFeedsAStressedParty() {
        val game = startedGame()
        assertTrue(game.setGlobal("directorStress", RotValue.FloatValue(0.9)))
        assertTrue(game.setGlobal("directorPhase", RotValue.IntValue(2L)))
        val pickupsBefore = game.entitiesOfKind("pickup").size
        game.call("directorAdvancePhase") // peak -> relax: mercy beat
        assertEquals(3L, game.directorPhase())
        assertEquals(1L, game.directorMercies())
        assertTrue(
            game.entitiesOfKind("pickup").size > pickupsBefore,
            "mercy should drop supplies",
        )
    }

    @Test
    public fun gearGrantsEquipSatchelAndSalvage() {
        val game = startedGame()
        // Dawnbreaker (legendary weapon) auto-equips into the empty slot.
        game.call(
            "grantGearAt",
            RotValue.IntValue(5L),
            RotValue.IntValue(1L),
            RotValue.FloatValue(200.0),
            RotValue.FloatValue(200.0),
        )
        assertEquals(5L, game.gearWeapon())
        assertEquals(4L, game.bestGearRarity())
        assertTrue(
            scriptDouble(game, "gearDamageBonus") > 0.0,
            "worn gear feeds sword damage",
        )
        // A weaker weapon goes to the satchel instead of replacing it.
        game.call(
            "grantGearAt",
            RotValue.IntValue(6L),
            RotValue.IntValue(0L),
            RotValue.FloatValue(200.0),
            RotValue.FloatValue(200.0),
        )
        assertEquals(5L, game.gearWeapon())
        assertEquals(1L, game.satchelCount())
        // N salvages the weakest satchel piece for gold.
        val goldBefore = game.gold()
        press(game, "n")
        assertEquals(0L, game.satchelCount())
        assertEquals(1L, game.gearSalvaged())
        assertTrue(game.gold() > goldBefore)
        // Armor and trinket slots equip independently.
        game.call(
            "grantGearAt",
            RotValue.IntValue(12L),
            RotValue.IntValue(2L),
            RotValue.FloatValue(200.0),
            RotValue.FloatValue(200.0),
        )
        game.call(
            "grantGearAt",
            RotValue.IntValue(21L),
            RotValue.IntValue(4L),
            RotValue.FloatValue(200.0),
            RotValue.FloatValue(200.0),
        )
        assertEquals(12L, game.gearArmor())
        assertEquals(21L, game.gearTrinket())
        assertTrue(scriptDouble(game, "gearArmorBonus") > 0.0)
        assertTrue(scriptDouble(game, "gearCritBonus") > 0.0)
    }

    @Test
    public fun gearTableIsComplete() {
        val game = startedGame()
        for (gearId in 1L..24L) {
            val name =
                scriptText(game, "gearName", RotValue.IntValue(gearId))
            assertTrue(name.isNotBlank(), "gear $gearId needs a name")
            val slot = scriptLong(game, "gearSlotOf", RotValue.IntValue(gearId))
            assertTrue(slot in 1L..3L, "gear $gearId slot $slot")
            val rarity =
                scriptLong(game, "gearRarityOf", RotValue.IntValue(gearId))
            assertTrue(rarity in 1L..4L, "gear $gearId rarity $rarity")
            val power =
                scriptDouble(game, "gearPowerOf", RotValue.IntValue(gearId))
            assertTrue(power > 0.0, "gear $gearId power $power")
        }
        // Every slot has pieces; legendaries exist.
        assertEquals(1L, scriptLong(game, "gearSlotOf", RotValue.IntValue(5L)))
        assertEquals(4L, scriptLong(game, "gearRarityOf", RotValue.IntValue(5L)))
        assertEquals(2L, scriptLong(game, "gearSlotOf", RotValue.IntValue(12L)))
        assertEquals(3L, scriptLong(game, "gearSlotOf", RotValue.IntValue(21L)))
    }

    @Test
    public fun inventorySceneShowsGearFactionsJournal() {
        val game = startedGame()
        press(game, "v")
        assertEquals("inventory", game.scene())
        var texts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(texts.any { it.contains("PARTY GEAR") }, texts.toString())
        press(game, "x")
        texts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(texts.any { it.contains("FACTIONS") }, texts.toString())
        assertTrue(texts.any { it.contains("Village of Maren") }, texts.toString())
        press(game, "x")
        texts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(texts.any { it.contains("JOURNAL") }, texts.toString())
        press(game, "escape")
        assertEquals("game", game.scene())
    }

    @Test
    public fun factionsRankDiscountAndBlessing() {
        val game = startedGame()
        val priceBefore = scriptDouble(game, "shopPriceMultiplier")
        game.call("gainRep", RotValue.IntValue(1L), RotValue.IntValue(60L))
        assertTrue(game.repVillage() >= 70L, game.summary())
        val priceAfter = scriptDouble(game, "shopPriceMultiplier")
        assertTrue(priceAfter < priceBefore, "kin pay less: $priceBefore -> $priceAfter")
        assertEquals(
            "Kin",
            scriptText(game, "factionRankName", RotValue.IntValue(1L)),
        )
        game.call("gainRep", RotValue.IntValue(2L), RotValue.IntValue(80L))
        val healthBefore = game.heroHealth(1)
        game.host.components.setHealth(game.heroId(1), healthBefore - 40.0)
        game.call("wardenBlessing", RotValue.IntValue(1L))
        assertTrue(game.heroHealth(1) > healthBefore - 40.0)
        assertEquals(1L, game.factionBlessings())
        // Reputation clamps at 100.
        game.call("gainRep", RotValue.IntValue(3L), RotValue.IntValue(500L))
        assertEquals(100L, game.repAshCourt())
        val dread = scriptDouble(game, "courtDreadMultiplier")
        assertTrue(dread < 1.0, "feared party takes softer contact hits")
    }

    @Test
    public fun mutatorRollsFromNightTwo() {
        val game = startedGame()
        assertEquals(0L, game.mutator())
        assertTrue(game.setGlobal("night", RotValue.IntValue(3L)))
        game.call("rollMutator")
        assertTrue(game.mutator() in 1L..6L, game.summary())
        assertEquals(1L, game.mutatorsSeen())
        assertTrue(scriptText(game, "mutatorName").isNotBlank())
        assertTrue(scriptText(game, "mutatorDescription").isNotBlank())
        // Glass dark: fragile foes, harder hits.
        assertTrue(game.setGlobal("mutator", RotValue.IntValue(1L)))
        assertTrue(scriptDouble(game, "mutatorHealthMultiplier") < 1.0)
        assertTrue(scriptDouble(game, "mutatorDamageMultiplier") > 1.0)
        // Quiet night is neutral.
        assertTrue(game.setGlobal("mutator", RotValue.IntValue(0L)))
        assertEquals(1.0, scriptDouble(game, "mutatorHealthMultiplier"), 0.0001)
    }

    @Test
    public fun elitesSpawnAndDieWithRewards() {
        val game = startedGame()
        assertTrue(game.setGlobal("night", RotValue.IntValue(4L)))
        // Spawn foes until the elite roll lands (seeded, so bounded).
        var eliteId = -1L
        repeat(60) {
            if (eliteId < 0L) {
                val id =
                    scriptLong(
                        game,
                        "spawnFoeByName",
                        RotValue.StringValue("HUSK"),
                        RotValue.FloatValue(640.0),
                        RotValue.FloatValue(300.0),
                    )
                val snapshot = game.entity(id)
                val elite =
                    (snapshot?.data?.get("elite") as? RotValue.IntValue)?.value
                        ?: 0L
                if (elite != 0L) {
                    eliteId = id
                }
            }
        }
        assertTrue(game.elitesSpawned() > 0L, "elites should roll at night 4")
        assertTrue(eliteId > 0L, "an elite should exist: ${game.summary()}")
        val goldBefore = game.gold()
        // Lethal script damage through the real damage path.
        game.call(
            "damageFoe",
            RotValue.IntValue(eliteId),
            RotValue.FloatValue(100000.0),
            RotValue.IntValue(1L),
            RotValue.BoolValue(false),
        )
        assertEquals(1L, game.elitesSlain())
        assertTrue(game.gold() > goldBefore, "elites carry triple gold")
        assertTrue(game.repAshCourt() > 0L, "the Court notices")
    }

    @Test
    public fun saveV5RoundTripsAndMigratesV3() {
        val game = startedGame(seed = 5L)
        assertTrue(game.setGlobal("gearWeapon", RotValue.IntValue(5L)))
        assertTrue(game.setGlobal("gearWeaponAffix", RotValue.IntValue(1L)))
        assertTrue(game.setGlobal("repVillage", RotValue.IntValue(77L)))
        assertTrue(game.setGlobal("journalUnlocked", RotValue.IntValue(9L)))
        assertTrue(game.setGlobal("elitesSlain", RotValue.IntValue(4L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":5"), save)

        val restored = EmberfallRotHost(seed = 5L)
        assertTrue(restored.loadGame(save))
        assertEquals(5L, restored.migratedFromVersion())
        assertEquals(5L, restored.gearWeapon())
        assertEquals(77L, restored.repVillage())
        assertEquals(9L, restored.journalUnlocked())
        assertEquals(4L, restored.elitesSlain())

        // A v3 save (wave-6 keys, no gear) migrates with defaults.
        val v3 =
            """{"data":{"gold":50,"tEmberEdge":2,"questState":1},""" +
                """"format":"ma3d-save","version":3}"""
        val migrated = EmberfallRotHost(seed = 5L)
        assertTrue(migrated.loadGame(v3))
        assertEquals(3L, migrated.migratedFromVersion())
        assertEquals(50L, migrated.gold())
        assertEquals(0L, migrated.gearWeapon())
        assertEquals(10L, migrated.repVillage())
    }

    @Test
    public fun journalUnlocksAndPages() {
        val game = startedGame()
        assertTrue(game.journalUnlocked() >= 2L, game.summary())
        game.call("unlockJournalEntry", RotValue.IntValue(18L))
        assertEquals(18L, game.journalUnlocked())
        for (entry in 1L..18L) {
            assertTrue(
                scriptText(game, "journalTitle", RotValue.IntValue(entry))
                    .isNotBlank(),
            )
            assertTrue(
                scriptText(game, "journalBody", RotValue.IntValue(entry))
                    .isNotBlank(),
            )
        }
    }

    @Test
    public fun autopilotRunStaysDeterministicWithWave7() {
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
        assertFalse(first.second.contains("scene=menu"), first.second)
    }

    @Test
    public fun hudShowsDirectorBar() {
        val game = startedGame()
        repeat(30) { game.tick() }
        val texts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(texts.any { it.contains("DIRECTOR") }, texts.toString())
        assertTrue(
            texts.any { it.contains("V gear") },
            "footer should teach the inventory key: $texts",
        )
    }
}
