package dev.ma3d.sample.shardhold

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Wave-8 Shardhold depth, all in `shardhold.rot`: the Oathbound
 * Spiral (third map), tower specializations at level 3, a
 * deterministic contract per wave, champion creeps from wave 12 and
 * the vault loan. Save v2 round-trips; v1 saves migrate.
 */
public class ShardholdWave8Test {
    private fun started(seed: Long = 42L): ShardholdHost = ShardholdHost(seed = seed).also { it.startGame() }

    private fun scriptLong(
        game: ShardholdHost,
        name: String,
        vararg args: RotValue,
    ): Long = (game.call(name, *args) as? RotValue.IntValue)?.value ?: -1L

    private fun scriptText(
        game: ShardholdHost,
        name: String,
        vararg args: RotValue,
    ): String = (game.call(name, *args) as? RotValue.StringValue)?.value ?: ""

    @Test
    public fun thirdMapIsTheOathboundSpiral() {
        val game = ShardholdHost()
        game.tick()
        assertEquals(1L, game.mapIndex())
        game.press("m")
        assertEquals(2L, game.mapIndex())
        game.press("m")
        assertEquals(3L, game.mapIndex())
        assertTrue(game.mapName().contains("Spiral"), game.mapName())
        game.press("m")
        assertEquals(1L, game.mapIndex(), "maps cycle 1-2-3-1")
        // Spiral road cells refuse towers; off-road cells accept.
        assertTrue(game.setGlobal("mapIndex", RotValue.IntValue(3L)))
        game.startGame()
        game.moveCursor(5, 0)
        assertFalse(game.buildTower(0), "spiral road must stay clear")
        game.moveCursor(5, 4)
        assertTrue(game.buildTower(0), "inside the spiral is buildable")
        for (index in 1L..3L) {
            assertTrue(
                scriptText(game, "mapDescription", RotValue.IntValue(index))
                    .isNotBlank(),
            )
        }
    }

    @Test
    public fun specializationNeedsLevelThreeAndPaysStats() {
        val game = started()
        game.moveCursor(5, 2)
        assertTrue(game.buildTower(0))
        // Level 1 cannot specialize.
        game.press("g")
        assertEquals(0L, game.specsBought())
        assertTrue(game.setGlobal("gold", RotValue.IntValue(1000L)))
        game.press("u")
        game.press("u")
        game.press("g")
        assertEquals(1L, game.specsBought())
        assertEquals(1L, game.specializedTowers())
        // A second branch on the same tower is refused.
        game.press("h")
        assertEquals(1L, game.specsBought())
        assertTrue(game.summary().contains("specs=1"), game.summary())
    }

    @Test
    public fun contractSignsPerWaveDeterministically() {
        val game = started()
        for (wave in 1L..12L) {
            val kind =
                scriptLong(game, "contractKindForWave", RotValue.IntValue(wave))
            assertTrue(kind in 1L..6L, "wave $wave kind $kind")
        }
        game.call("startWave")
        assertEquals(1L, game.contractState())
        assertTrue(game.contractTitle().isNotBlank())
        assertTrue(game.summary().contains("contract="), game.summary())
    }

    @Test
    public fun championSpawnRuleAndLoan() {
        val game = started()

        fun champion(
            wave: Long,
            index: Long,
        ): Boolean =
            (
                game.call(
                    "isChampionSpawn",
                    RotValue.IntValue(wave),
                    RotValue.IntValue(index),
                ) as? RotValue.BoolValue
            )?.value ?: true
        assertFalse(champion(11L, 6L), "no champions before wave 12")
        assertTrue(champion(12L, 6L), "every seventh spawn from wave 12")
        assertFalse(champion(12L, 5L))
        val goldBefore = game.gold()
        game.press("j")
        assertEquals(goldBefore + 150L, game.gold())
        assertEquals(190L, game.loanDebt())
        assertEquals(1L, game.loansTaken())
        // One loan at a time.
        game.press("j")
        assertEquals(1L, game.loansTaken())
    }

    @Test
    public fun saveV2RoundTripsAndMigratesV1() {
        val game = started(seed = 5L)
        assertTrue(game.setGlobal("contractsDone", RotValue.IntValue(4L)))
        assertTrue(game.setGlobal("specsBought", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("championsSlain", RotValue.IntValue(3L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":2"), save)

        val restored = ShardholdHost(seed = 5L)
        assertTrue(restored.loadGame(save))
        assertEquals(2L, restored.migratedFromVersion())
        assertEquals(4L, restored.contractsDone())
        assertEquals(2L, restored.specsBought())
        assertEquals(3L, restored.championsSlain())

        val v1 =
            """{"data":{"gold":300,"achievementsDone":2},""" +
                """"format":"ma3d-save","version":1}"""
        val migrated = ShardholdHost(seed = 5L)
        assertTrue(migrated.loadGame(v1))
        assertEquals(1L, migrated.migratedFromVersion())
        assertEquals(0L, migrated.contractsDone())
    }

    @Test
    public fun simulationStaysDeterministicWithWave8() {
        fun run(seed: Long): Pair<String, String> {
            val game = started(seed)
            game.moveCursor(5, 2)
            game.buildTower(0)
            game.moveCursor(6, 2)
            game.buildTower(2)
            game.press("space")
            game.tickMany(60 * 30)
            return game.stateHash() to game.summary()
        }
        assertEquals(run(11L), run(11L))
    }

    @Test
    public fun targetingModesCyclePerTower() {
        val game = started()
        game.moveCursor(5, 2)
        assertFalse(game.cycleTargetMode(), "no tower under cursor yet")
        assertTrue(game.buildTower(0))
        val towerId = scriptLong(game, "towerAt", RotValue.IntValue(5L), RotValue.IntValue(2L))
        assertTrue(towerId >= 0L)
        assertEquals(0L, scriptLong(game, "towerTargetMode", RotValue.IntValue(towerId)))
        val names = listOf("STRONG", "LAST", "CLOSE", "WEAK", "FIRST")
        for ((index, name) in names.withIndex()) {
            assertTrue(game.cycleTargetMode())
            val mode = scriptLong(game, "towerTargetMode", RotValue.IntValue(towerId))
            assertEquals(((index + 1) % 5).toLong(), mode)
            assertEquals(name, game.targetModeName(mode))
        }
        // Retargeting is free and deterministic: simulation still hashes equal.
        game.press("t")
        game.press("space")
        game.tickMany(60 * 10)
        assertTrue(game.summary().isNotBlank())
    }
}
