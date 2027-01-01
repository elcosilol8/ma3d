package dev.ma3d.sample.rotfall

import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.stdlib.DrawCommand
import dev.ma3d.rotlang.stdlib.GameInputFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Wave-7 Rotfall depth, all in `rotfall/game.rot`: combo + cores,
 * boss upgrade drafts, wave mutators (wave 6+), elites (wave 7+),
 * dasher/splitter foes, shield/bomb pickups, achievements, EN/ES and
 * a codex scene. Entity-spawning systems gate behind wave 4+ so the
 * recorded 1800-tick replay hash in [RotfallGameTest] is untouched.
 */
public class RotfallWave7Test {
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

    private fun scriptText(
        game: RotfallHost,
        name: String,
        vararg args: RotValue,
    ): String = (game.call(name, *args) as? RotValue.StringValue)?.value ?: ""

    @Test
    public fun comboAndCoresAccumulateOnKills() {
        val game = startedGame()
        // Spawn a bat in bolt range and kill it through damageEnemy.
        repeat(3) {
            val id =
                scriptLong(
                    game,
                    "spawnEnemyByName",
                    RotValue.StringValue("BAT"),
                )
            if (id > 0L) {
                game.call(
                    "damageEnemy",
                    RotValue.IntValue(id),
                    RotValue.FloatValue(100000.0),
                )
            }
        }
        assertTrue(game.combo() >= 1L, game.summary())
        assertTrue(game.cores() >= 1L, game.summary())
        assertTrue(game.summary().contains("cores="), game.summary())
    }

    @Test
    public fun mutatorsGateBehindWaveSix() {
        val game = startedGame()
        assertEquals(0L, game.waveMutator())
        game.call("rollWaveMutator")
        assertEquals(0L, game.waveMutator(), "no mutator before wave 6")
        assertTrue(game.setGlobal("wave", RotValue.IntValue(7L)))
        game.call("rollWaveMutator")
        assertTrue(game.waveMutator() in 1L..4L, game.summary())
        assertTrue(scriptText(game, "mutatorName").isNotBlank())
        assertTrue(scriptText(game, "mutatorDescription").isNotBlank())
    }

    @Test
    public fun bossDraftOffersUpgrades() {
        val game = startedGame()
        // No draft, no choice.
        val refused =
            (game.call("chooseUpgrade", RotValue.IntValue(1L)) as? RotValue.BoolValue)
                ?.value ?: true
        assertFalse(refused)
        assertTrue(game.setGlobal("draftPending", RotValue.IntValue(1L)))
        game.tick(GameInputFrame.keys("1"))
        game.tick()
        assertFalse(game.draftPending())
        assertEquals(1L, game.draftsTaken())
        assertEquals(1L, game.upgrades())
        assertEquals(1L, game.achievementsUnlocked())
        // Draft HUD draws while pending.
        assertTrue(game.setGlobal("draftPending", RotValue.IntValue(1L)))
        game.tick()
        val texts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(texts.any { it.contains("CHOOSE") }, texts.toString())
    }

    @Test
    public fun shieldAbsorbsOneHit() {
        val game = startedGame()
        val healthBefore = game.playerHealth()
        assertTrue(game.setGlobal("shieldCharges", RotValue.IntValue(1L)))
        game.call("hurtPlayer", RotValue.FloatValue(30.0))
        assertEquals(healthBefore, game.playerHealth(), 0.001)
        assertEquals(0L, game.shieldCharges())
        game.call("hurtPlayer", RotValue.FloatValue(30.0))
        assertTrue(game.playerHealth() < healthBefore)
    }

    @Test
    public fun codexAndLanguageFromMenu() {
        val game = RotfallHost(seed = 3L)
        game.tick()
        assertEquals("menu", game.scene())
        game.tick(GameInputFrame.keys("c"))
        game.tick()
        assertEquals("codex", game.scene())
        val texts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(texts.any { it.contains("CODEX") }, texts.toString())
        assertTrue(texts.any { it.contains("DASHER") }, texts.toString())
        game.tick(GameInputFrame.keys("escape"))
        game.tick()
        assertEquals("menu", game.scene())
        game.tick(GameInputFrame.keys("l"))
        game.tick()
        assertEquals(1L, game.language())
        val spanish =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(
            spanish.any { it.contains("idioma") },
            spanish.toString(),
        )
    }

    @Test
    public fun saveKeepsVersionOneWithWave7Keys() {
        val game = startedGame(seed = 9L)
        assertTrue(game.setGlobal("wave", RotValue.IntValue(8L)))
        assertTrue(game.setGlobal("cores", RotValue.IntValue(77L)))
        assertTrue(game.setGlobal("bestCombo", RotValue.IntValue(15L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":1"), save)
        val restored = RotfallHost(seed = 1L)
        assertTrue(restored.loadGame(save))
        assertEquals(77L, restored.cores())
        assertEquals(15L, restored.bestCombo())
    }

    @Test
    public fun splitterAndDasherCodexLinesExist() {
        val game = startedGame()
        for (kind in listOf("BAT", "BRUTE", "SPITTER", "DASHER", "SPLITTER", "BOSS")) {
            assertTrue(
                scriptText(game, "foeCodexLine", RotValue.StringValue(kind))
                    .isNotBlank(),
                kind,
            )
        }
    }
}
