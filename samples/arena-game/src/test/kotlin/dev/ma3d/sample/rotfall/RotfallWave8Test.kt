package dev.ma3d.sample.rotfall

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Wave-8 Rotfall depth, all in `rotfall/game.rot`: a deterministic
 * contract per wave from wave 4, three arena pylons that pay buffs
 * for holding a ring, and core-bought weapon mods (pierce/nova/
 * magnet). Everything gates behind wave 4+ / purchases, so the
 * recorded replay window stays untouched.
 */
public class RotfallWave8Test {
    private fun startedGame(seed: Long = 42L): RotfallHost {
        val game = RotfallHost(seed = seed)
        game.startGame()
        repeat(10) { game.tick() }
        assertEquals("game", game.scene())
        return game
    }

    private fun scriptLong(
        game: RotfallHost,
        name: String,
        vararg args: RotValue,
    ): Long = (game.call(name, *args) as? RotValue.IntValue)?.value ?: -1L

    @Test
    public fun contractSignsFromWaveFourDeterministically() {
        val game = startedGame()
        for (wave in 1L..12L) {
            val kind =
                scriptLong(game, "contractKindForWave", RotValue.IntValue(wave))
            assertTrue(kind in 1L..6L, "wave $wave kind $kind")
            val target =
                scriptLong(game, "contractTargetForWave", RotValue.IntValue(wave))
            assertTrue(target > 0L, "wave $wave target $target")
        }
        // Waves 1-3 sign nothing (replay window).
        assertTrue(game.setGlobal("wave", RotValue.IntValue(2L)))
        game.call("signContract")
        assertEquals(0L, game.contractState())
        assertTrue(game.setGlobal("wave", RotValue.IntValue(4L)))
        game.call("signContract")
        assertEquals(1L, game.contractState())
        assertTrue(game.contractTitle().isNotBlank())
        assertTrue(game.summary().contains("contract="), game.summary())
    }

    @Test
    public fun cullContractPaysCoresThroughKillHook() {
        val game = startedGame()
        assertTrue(game.setGlobal("wave", RotValue.IntValue(4L)))
        game.call("signContract")
        // Force a cull contract with a reachable target.
        assertTrue(game.setGlobal("contractKind", RotValue.IntValue(1L)))
        assertTrue(game.setGlobal("contractTarget", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("contractProgress", RotValue.IntValue(0L)))
        val killsAtStart =
            (game.global("kills") as? RotValue.IntValue)?.value ?: 0L
        assertTrue(
            game.setGlobal(
                "contractKillsAtStart",
                RotValue.IntValue(killsAtStart),
            ),
        )
        val coresBefore = game.cores()
        repeat(2) {
            val id =
                scriptLong(
                    game,
                    "spawnEnemyByName",
                    RotValue.StringValue("BAT"),
                )
            assertTrue(id > 0L, "bat should spawn")
            game.call(
                "damageEnemy",
                RotValue.IntValue(id),
                RotValue.FloatValue(100000.0),
            )
        }
        assertEquals(2L, game.contractState(), game.summary())
        assertEquals(1L, game.contractsDone())
        assertTrue(game.cores() > coresBefore, "contract pays cores")
    }

    @Test
    public fun pylonsWakeAtWaveFourAndCapture() {
        val game = startedGame()
        assertEquals(0L, game.pylonsCaptured())
        assertTrue(game.setGlobal("wave", RotValue.IntValue(4L)))
        game.call("spawnPylons")
        assertEquals(3, game.host.entities.count("pylon"))
        // Stand in the ward pylon ring (480,500) via script globals:
        // move the player entity there through the host.
        val playerId =
            (game.global("playerId") as? RotValue.IntValue)?.value ?: -1L
        assertTrue(playerId > 0L)
        game.host.components.setPosition(playerId, 480.0, 500.0)
        repeat(10) { game.tick() }
        assertTrue(game.pylonsCaptured() >= 1L, game.summary())
        assertEquals(3L, game.activePylon())
    }

    @Test
    public fun weaponModsBuyWithCoresAndCapAtThree() {
        val game = startedGame()
        assertFalse(game.buyMod(4L), "no cores yet")
        assertTrue(game.setGlobal("cores", RotValue.IntValue(500L)))
        assertTrue(game.buyMod(4L))
        assertEquals(1L, game.modPierce())
        assertTrue(game.buyMod(5L))
        assertEquals(1L, game.modNova())
        assertTrue(game.buyMod(6L))
        assertEquals(1L, game.modMagnet())
        assertEquals(3L, game.modsBought())
        assertTrue(game.summary().contains("mods=3"), game.summary())
        // Cap: rank 3 refuses further purchases.
        assertTrue(game.setGlobal("modPierce", RotValue.IntValue(3L)))
        assertFalse(game.buyMod(4L))
    }

    @Test
    public fun saveCarriesWave8Meta() {
        val game = startedGame(seed = 5L)
        assertTrue(game.setGlobal("wave", RotValue.IntValue(6L)))
        assertTrue(game.setGlobal("contractsDone", RotValue.IntValue(3L)))
        assertTrue(game.setGlobal("pylonsCaptured", RotValue.IntValue(5L)))
        assertTrue(game.setGlobal("modsBought", RotValue.IntValue(2L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"contractsDone\":3"), save)

        val restored = RotfallHost(seed = 5L)
        assertTrue(restored.loadGame(save))
        assertEquals(3L, restored.contractsDone())
        assertEquals(5L, restored.pylonsCaptured())
        assertEquals(2L, restored.modsBought())
    }

    @Test
    public fun holdingAllThreePylonsOvercharges() {
        val game = startedGame()
        assertTrue(game.setGlobal("wave", RotValue.IntValue(4L)))
        game.call("spawnPylons")
        val playerId =
            (game.global("playerId") as? RotValue.IntValue)?.value ?: -1L
        assertTrue(playerId > 0L)
        val spots = listOf(180.0 to 150.0, 780.0 to 150.0, 480.0 to 500.0)
        for ((x, y) in spots) {
            game.host.components.setPosition(playerId, x, y)
            repeat(5) { game.tick() }
        }
        assertEquals(7L, game.pylonMask(), game.summary())
        assertTrue(game.overchargesEarned() >= 1L, game.summary())
    }
}
