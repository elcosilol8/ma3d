package dev.ma3d.sample.rotfall

import dev.ma3d.rotlang.stdlib.DrawCommand
import dev.ma3d.rotlang.stdlib.GameInputFrame
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Rotfall is written in Rotlang (`rotfall/game.rot`); these tests drive it
 * through the minimal Kotlin shell with scripted input and assert on the
 * draw list, audio events, scenes, save data and the deterministic hash.
 */
public class RotfallGameTest {
    private fun scriptedFrame(tick: Int): GameInputFrame =
        when {
            tick % 45 == 0 -> GameInputFrame.keys("space")
            tick % 240 < 60 -> GameInputFrame.keys("right", "space")
            tick % 240 < 120 -> GameInputFrame.keys("down", "space")
            tick % 240 < 180 -> GameInputFrame.keys("left", "space")
            else -> GameInputFrame.keys("up", "space")
        }

    private fun playTicks(
        game: RotfallHost,
        ticks: Int,
        startTick: Int = 0,
    ) {
        repeat(ticks) { offset ->
            game.tick(scriptedFrame(startTick + offset))
        }
    }

    @Test
    public fun menuToGameAndHudDrawList() {
        val game = RotfallHost()
        assertEquals("menu", game.scene())
        game.tick()
        val menuTexts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue("ROTFALL" in menuTexts, menuTexts.toString())

        game.tick(GameInputFrame.keys("space"))
        assertEquals("game", game.scene())
        playTicks(game, 120)
        val commands = game.drawCommands()
        assertTrue(commands.any { it is DrawCommand.Bar }, "HUD health bar expected")
        assertTrue(
            commands.filterIsInstance<DrawCommand.Text>().any { it.text.startsWith("SCORE") },
        )
        assertTrue(game.host.entities.count("enemy") > 0, "first wave should spawn")
        assertEquals("game-theme", game.host.audio.currentMusic)
    }

    @Test
    public fun deterministicHashAfterScriptedTicks() {
        fun run(): String {
            val game = RotfallHost(seed = 1234L)
            game.tick(GameInputFrame.keys("space"))
            playTicks(game, 1800)
            return game.stateHash()
        }
        val first = run()
        val second = run()
        assertEquals(first, second)
        assertEquals(EXPECTED_HASH_1800_TICKS, first)
    }

    @Test
    public fun pauseOverlayAndResume() {
        val game = RotfallHost()
        game.tick(GameInputFrame.keys("space"))
        playTicks(game, 60)
        game.tick(GameInputFrame.keys("escape"))
        assertEquals("pause", game.scene())
        val tickAtPause = game.host.clock.tick
        // No scripted input here: Space also resumes from pause.
        repeat(30) { game.tick() }
        assertEquals("pause", game.scene())
        game.tick(GameInputFrame.keys("escape"))
        assertEquals("game", game.scene())
        assertTrue(game.host.clock.tick > tickAtPause)
    }

    @Test
    public fun hotReloadPreservesRunState() {
        val game = RotfallHost()
        game.tick(GameInputFrame.keys("space"))
        playTicks(game, 300)
        val hashBefore = game.stateHash()
        val scoreBefore = game.score()
        val enemiesBefore = game.host.entities.count("enemy")

        val tuned =
            RotfallHost
                .loadScriptResource()
                .replace("speed = 210.0", "speed = 260.0")
        assertTrue(game.hotReload(tuned), "reload failed: ${game.lastError}")
        assertEquals(1, game.reloadCount)
        assertEquals(hashBefore, game.stateHash())
        assertEquals(scoreBefore, game.score())
        assertEquals(enemiesBefore, game.host.entities.count("enemy"))

        playTicks(game, 120, startTick = 300)
        assertEquals("game", game.scene())

        assertFalse(game.hotReload("fun broken( {"))
        assertTrue(game.lastError != null)
        playTicks(game, 10, startTick = 420)
    }

    @Test
    public fun saveLoadRoundTrip() {
        val game = RotfallHost()
        game.tick(GameInputFrame.keys("space"))
        playTicks(game, 600)
        val saved = game.saveGame()
        assertTrue(saved.contains("\"format\":\"ma3d-save\""), saved)
        assertTrue(saved.contains("\"version\":2"), saved)

        val restored = RotfallHost()
        assertTrue(restored.loadGame(saved))
        assertEquals(
            game.host.save.get("highScore", dev.ma3d.rotlang.RotValue.NullValue),
            restored.host.save.get("highScore", dev.ma3d.rotlang.RotValue.NullValue),
        )
        assertFalse(restored.loadGame("{\"format\":\"other\"}"))
    }

    @Test
    public fun gameOverSceneAfterPlayerFalls() {
        val game = RotfallHost()
        game.tick(GameInputFrame.keys("space"))
        // Stand still and never shoot: the waves eventually take the hero.
        var ticks = 0
        while (game.scene() == "game" && ticks < 60 * 180) {
            game.tick()
            ticks++
        }
        assertEquals("gameover", game.scene(), "player should fall within 3 minutes")
        assertTrue(game.playerHealth() <= 0.0)
        val texts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue("GAME OVER" in texts, texts.toString())
        // Retry from game over.
        game.tick(GameInputFrame.keys("space"))
        assertEquals("game", game.scene())
        assertTrue(game.playerHealth() > 0.0)
    }

    @Test
    public fun scriptIsPredominantlyTheGame() {
        val script = RotfallHost.loadScriptResource()
        val scriptLines = script.lines().count { it.isNotBlank() }
        val hostFile =
            File(
                "src/main/kotlin/dev/ma3d/sample/rotfall/RotfallHost.kt",
            )
        val hostLines =
            if (hostFile.exists()) {
                hostFile.readLines().count { it.isNotBlank() }
            } else {
                0
            }
        assertTrue(
            scriptLines > hostLines * 3,
            "Rotlang should dominate: script=$scriptLines host=$hostLines",
        )
        // The script uses the new syntax and the host API across areas.
        for (marker in listOf(
            "scene menu",
            "scene game",
            "archetype player",
            "enum class Kind",
            "sealed class Effect",
            "data class Vec2",
            "object Palette",
            "by lazy",
            "by observable",
            "infix fun",
            "operator fun",
            "spawnEntity",
            "physicsStep",
            "raycast",
            "drawBar",
            "playMusic",
            "scenePush",
            "saveExport",
            "rngRange",
            "emitEvent",
            "timerSet",
            "cameraFollow",
            "screenShake",
            "axis(",
            "keyPressed",
        )) {
            assertTrue(marker in script, "game.rot should use $marker")
        }
    }

    private companion object {
        // Recorded from the deterministic run: seed 1234, menu Space, then
        // (re-recorded in wave 9: court state joined the hashed summary)
        // 1800 scripted ticks. Any gameplay/host change must update this
        // deliberately, which is the point of the replay contract.
        const val EXPECTED_HASH_1800_TICKS: String = "e1ee52490cc07beeac10d3b3ef18c081a5c5ec1a3b6c186ba4dda5b036a7c521"
    }
}
