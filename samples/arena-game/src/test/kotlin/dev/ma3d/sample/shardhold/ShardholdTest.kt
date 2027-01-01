package dev.ma3d.sample.shardhold

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Shardhold (wave 7): a complete tower-defense game in Rotlang.
 * Building rules, wave simulation, economy, boss waves, saves and
 * determinism are asserted headlessly against the script.
 */
public class ShardholdTest {
    private fun started(seed: Long = 42L): ShardholdHost = ShardholdHost(seed = seed).also { it.startGame() }

    @Test
    public fun menuBootsAndGameStarts() {
        val game = ShardholdHost()
        game.tick()
        assertEquals("menu", game.scene())
        assertTrue(
            game.drawnTexts().any { it.contains("SHARDHOLD") },
            game.drawnTexts().toString(),
        )
        game.press("enter")
        assertEquals("game", game.scene())
        assertEquals(220L, game.gold())
        assertEquals(20L, game.lives())
    }

    @Test
    public fun buildingRulesRoadOccupiedAndGold() {
        val game = started()
        game.moveCursor(5, 1)
        assertFalse(game.buildTower(0), "road cells must refuse towers")
        game.moveCursor(5, 2)
        assertTrue(game.buildTower(0))
        assertEquals(170L, game.gold())
        assertEquals(1, game.towersAlive())
        assertFalse(game.buildTower(1), "occupied cell must refuse")
        game.moveCursor(6, 2)
        assertTrue(game.buildTower(3), "arcane costs 140 of 170")
        assertEquals(30L, game.gold())
        game.moveCursor(7, 2)
        assertFalse(game.buildTower(1), "cannon costs 110, only 30 left")
        assertEquals(1L, game.achievementsDone(), "first tower achievement")
    }

    @Test
    public fun upgradeAndSellEconomy() {
        val game = started()
        game.moveCursor(5, 2)
        assertTrue(game.buildTower(0))
        game.press("u")
        assertEquals(130L, game.gold(), "arrow upgrade costs 40")
        game.press("x")
        assertEquals(193L, game.gold(), "sell refunds 70% of 90 invested")
        assertEquals(0, game.towersAlive())
    }

    @Test
    public fun waveOneIsHeldByThreeTowers() {
        val game = started()
        game.moveCursor(5, 2)
        assertTrue(game.buildTower(0))
        game.moveCursor(8, 2)
        assertTrue(game.buildTower(2))
        game.moveCursor(3, 4)
        assertTrue(game.buildTower(0))
        game.press("space")
        assertEquals(1L, game.wave())
        game.tickMany(60 * 120)
        assertTrue(game.creepsKilled() > 0, game.summary())
        assertTrue(
            game.wave() >= 2L || game.creepsAlive() == 0,
            "wave 1 should resolve: ${game.summary()}",
        )
        assertTrue(game.lives() > 0, game.summary())
    }

    @Test
    public fun undefendedRoadLeaksAndEndsGame() {
        val game = started()
        assertTrue(game.setGlobal("lives", RotValue.IntValue(2L)))
        game.press("space")
        game.tickMany(60 * 180)
        assertTrue(game.creepsLeaked() >= 2, game.summary())
        assertEquals("gameover", game.scene())
    }

    @Test
    public fun bossWaveCompositionIsDeterministic() {
        val game = started()
        val count = game.call("waveCreepCount", RotValue.IntValue(10L))
        assertEquals(6L, (count as RotValue.IntValue).value)
        assertTrue(game.setGlobal("wave", RotValue.IntValue(9L)))
        game.call("startWave")
        assertEquals(10L, game.wave())
        game.tickMany(120)
        assertTrue(game.creepsAlive() >= 1, game.summary())
        assertTrue(
            game.drawnTexts().any { it.contains("Creeps left") },
            game.drawnTexts().toString(),
        )
    }

    @Test
    public fun saveRoundTrip() {
        val game = started()
        game.moveCursor(5, 2)
        assertTrue(game.buildTower(0))
        assertTrue(game.setGlobal("wave", RotValue.IntValue(7L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":1"), save)
        val restored = ShardholdHost(seed = 7L)
        assertTrue(restored.loadGame(save))
        assertEquals(1L, restored.migratedFromVersion())
        assertEquals(170L, restored.gold())
        assertEquals(7L, restored.wave())
        assertFalse(restored.loadGame("junk"))
    }

    @Test
    public fun sameSeedSameMarch() {
        fun run(): Pair<String, String> {
            val game = started(seed = 99L)
            game.moveCursor(5, 2)
            game.buildTower(0)
            game.moveCursor(8, 2)
            game.buildTower(2)
            game.press("space")
            game.tickMany(60 * 45)
            return game.stateHash() to game.summary()
        }
        val (hashA, summaryA) = run()
        val (hashB, summaryB) = run()
        assertEquals(hashA, hashB)
        assertEquals(summaryA, summaryB)
    }

    @Test
    public fun secondMapMarchesVerticallyAndMeteorFires() {
        val game = ShardholdHost()
        game.tick()
        assertEquals(1L, game.mapIndex())
        game.press("m")
        assertEquals(2L, game.mapIndex())
        game.startGame()
        game.moveCursor(2, 3)
        assertTrue(game.buildTower(0), "off-road cell on map 2")
        game.moveCursor(1, 3)
        assertFalse(game.buildTower(0), "map 2 road cell must refuse")
        game.press("space")
        game.tickMany(60 * 20)
        assertTrue(
            game.creepsAlive() > 0 || game.creepsKilled() > 0,
            game.summary(),
        )
        game.moveCursor(1, 3)
        game.press("r")
        assertEquals(1L, game.meteorsCalled())
        game.press("r")
        assertEquals(1L, game.meteorsCalled(), "meteor respects cooldown")
        assertTrue(game.summary().contains("map=2"), game.summary())
    }

    @Test
    public fun codexListsTowersAndCreeps() {
        val game = ShardholdHost()
        game.tick()
        game.press("c")
        game.tick()
        val texts = game.drawnTexts()
        assertTrue(texts.any { it.contains("CODEX") }, texts.toString())
        assertTrue(texts.any { it.contains("Arcane") }, texts.toString())
        assertTrue(texts.any { it.contains("Warden") }, texts.toString())
    }
}

public class ShardholdSynergyTest {
    @Test
    public fun adjacentTowersSynergize() {
        val game = ShardholdHost(seed = 42L).also { it.startGame() }
        game.moveCursor(5, 2)
        assertTrue(game.buildTower(0))
        assertEquals(1.0, game.synergyAtCursor())
        game.moveCursor(6, 2)
        assertTrue(game.buildTower(0))
        // One same-kind neighbour: +15%.
        assertEquals(1.15, game.synergyAtCursor(), 0.001)
    }

    @Test
    public fun endlessMutatorsRotateAfterWave20() {
        val game = ShardholdHost(seed = 42L).also { it.startGame() }
        assertEquals(0L, game.waveMutator(20))
        assertEquals(0L, game.waveMutator(24))
        assertTrue(game.waveMutator(25) in 1L..3L)
        assertTrue(game.waveMutator(30) in 1L..3L)
        assertEquals(0L, game.endlessTier(20))
        assertEquals(1L, game.endlessTier(25))
        assertEquals(2L, game.endlessTier(30))
    }
}
