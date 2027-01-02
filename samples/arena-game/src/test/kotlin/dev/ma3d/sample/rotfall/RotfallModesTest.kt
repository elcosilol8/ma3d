package dev.ma3d.sample.rotfall

import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.stdlib.GameInputFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave-7 game modes in `rotfall/game.rot`: Boss Rush, Swarm and Glass
 * Cannon, chosen with T in the menu. Classic is the default and every
 * mode branch checks first, so the golden replay hash is untouched.
 */
public class RotfallModesTest {
    private fun press(
        game: RotfallHost,
        vararg keys: String,
    ) {
        game.tick(GameInputFrame(keysDown = keys.toSet()))
        game.tick()
    }

    private fun scriptBool(
        game: RotfallHost,
        name: String,
    ): Boolean = (game.call(name) as? RotValue.BoolValue)?.value ?: false

    private fun scriptDouble(
        game: RotfallHost,
        name: String,
    ): Double = (game.call(name) as? RotValue.FloatValue)?.value ?: -1.0

    @Test
    public fun menuCyclesModesAndClassicIsDefault() {
        val game = RotfallHost()
        game.tick()
        assertEquals(0L, game.gameMode())
        press(game, "t")
        assertEquals(1L, game.gameMode())
        press(game, "t")
        assertEquals(2L, game.gameMode())
        press(game, "t")
        assertEquals(3L, game.gameMode())
        press(game, "t")
        assertEquals(0L, game.gameMode())
    }

    @Test
    public fun bossRushMakesEveryWaveABossWave() {
        val game = RotfallHost()
        game.tick()
        press(game, "t")
        assertTrue(scriptBool(game, "isBossWaveNow"))
        game.startGame()
        repeat(30) { game.tick() }
        assertTrue(game.wave() >= 1L, game.summary())
        assertTrue(game.summary().contains("mode=1"), game.summary())
    }

    @Test
    public fun glassCannonDoublesBoltAndHalvesHealth() {
        val game = RotfallHost()
        game.tick()
        val classicBolt = scriptDouble(game, "boltDamageNow")
        assertEquals(1.0, scriptDouble(game, "modeHealthMultiplier"), 0.0001)
        assertTrue(game.setGlobal("gameMode", RotValue.IntValue(3L)))
        assertEquals(
            classicBolt * 2.0,
            scriptDouble(game, "boltDamageNow"),
            0.0001,
        )
        assertEquals(0.5, scriptDouble(game, "modeHealthMultiplier"), 0.0001)
    }

    @Test
    public fun swarmDoublesBudget() {
        val game = RotfallHost()
        game.tick()
        val classic =
            (
                game.call("modeBudget", RotValue.IntValue(10L))
                    as? RotValue.IntValue
            )?.value ?: -1L
        assertEquals(10L, classic)
        assertTrue(game.setGlobal("gameMode", RotValue.IntValue(2L)))
        val swarm =
            (
                game.call("modeBudget", RotValue.IntValue(10L))
                    as? RotValue.IntValue
            )?.value ?: -1L
        assertEquals(20L, swarm)
    }

    @Test
    public fun modePersistsThroughSaveAfterWaveFour() {
        val game = RotfallHost()
        game.startGame()
        repeat(10) { game.tick() }
        assertTrue(game.setGlobal("gameMode", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("wave", RotValue.IntValue(5L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":2"), save)
        val restored = RotfallHost(seed = 7L)
        assertTrue(restored.loadGame(save))
        assertEquals(2L, restored.gameMode())
    }
}

public class RotfallComboMilestoneTest {
    @Test
    public fun comboMilestonePaysCoresFromWaveFour() {
        val game = RotfallHost()
        game.tick()
        game.tick(GameInputFrame(keysDown = setOf("space")))
        game.tick()
        assertTrue(game.setGlobal("wave", RotValue.IntValue(4L)))
        assertTrue(game.setGlobal("combo", RotValue.IntValue(9L)))
        val coresBefore = game.cores()
        game.call("reportKillByName", RotValue.StringValue("BAT"))
        assertEquals(10L, game.combo())
        // Milestone +5 plus the normal core gain.
        assertTrue(game.cores() >= coresBefore + 6, game.summary())
    }
}
