package dev.ma3d.sample.arena

import dev.ma3d.math.Vec2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class ArenaGameTest {
    @Test
    public fun autopilotRunIsDeterministic() {
        val first = runArena(seed = 42L, ticks = 60 * 60)
        val second = runArena(seed = 42L, ticks = 60 * 60)
        assertEquals(first.stateHash, second.stateHash)
        assertEquals(first.score, second.score)
        assertEquals(first.stats.kills, second.stats.kills)
        val different = runArena(seed = 43L, ticks = 60 * 60)
        assertTrue(first.stateHash != different.stateHash)
    }

    @Test
    public fun autopilotSurvivesAndScores() {
        val report = runArena(seed = 42L, ticks = 60 * 90)
        assertTrue(report.wave >= 3, "wave=${report.wave}")
        assertTrue(report.stats.kills > 20, "kills=${report.stats.kills}")
        assertTrue(report.score > 0)
        assertTrue(report.stats.accuracy > 0.25f, "accuracy=${report.stats.accuracy}")
        assertFalse(report.phase == ArenaPhase.GAME_OVER, "autopilot died: $report")
    }

    @Test
    public fun wavesProgressAndClear() {
        val game = ArenaGame(seed = 7L, waveTuner = rotlangWaveTuner())
        var ticks = 0
        while (game.stats().wavesCleared < 1 && ticks < 60 * 120 && !game.isGameOver) {
            game.step(game.autopilotInput())
            ticks++
        }
        assertTrue(game.stats().wavesCleared >= 1, "no wave cleared in $ticks ticks")
        assertTrue(game.wave >= 2 || game.phase == ArenaPhase.INTERMISSION)
    }

    @Test
    public fun rotlangTuningCurves() {
        val tuner = rotlangWaveTuner()
        assertEquals(10, tuner.tuningForWave(1).budget)
        assertEquals(1f, tuner.tuningForWave(1).healthScale, 0.001f)
        // Boss wave every 5: budget bonus.
        assertTrue(tuner.tuningForWave(5).budget > tuner.tuningForWave(4).budget + 4)
        assertTrue(tuner.tuningForWave(20).speedScale <= 1.45f)
        assertTrue(tuner.tuningForWave(10).healthScale > tuner.tuningForWave(2).healthScale)
    }

    @Test
    public fun idlePlayerEventuallyDiesAndRestartResets() {
        val game = ArenaGame(seed = 3L)
        var ticks = 0
        while (!game.isGameOver && ticks < 60 * 300) {
            game.step(ArenaInput.IDLE)
            ticks++
        }
        assertTrue(game.isGameOver, "idle player survived $ticks ticks")
        assertEquals(0f, game.playerHealth)
        game.restart()
        assertFalse(game.isGameOver)
        assertEquals(0, game.wave)
        assertEquals(0, game.score)
        assertEquals(game.config.playerMaxHealth, game.playerHealth)
        assertTrue(game.enemies.isEmpty())
    }

    @Test
    public fun dashGrantsIFramesAndMovesFast() {
        val game = ArenaGame(seed = 5L)
        // Skip intermission by stepping with dash input later; first check
        // dash mechanics directly in intermission (player can move).
        val start = game.playerPosition
        game.step(
            ArenaInput(move = Vec2(1f, 0f), aim = Vec2(1f, 0f), dash = true),
        )
        repeat(10) { game.step(ArenaInput(move = Vec2(1f, 0f))) }
        val dashed = game.playerPosition.x - start.x
        assertTrue(dashed > 2f, "dashed only $dashed")
        assertEquals(1, game.stats().dashesUsed)
        assertFalse(game.dashReady)
    }

    @Test
    public fun playerStaysInsideArena() {
        val game = ArenaGame(seed = 9L)
        repeat(60 * 20) {
            game.step(ArenaInput(move = Vec2(1f, 1f), aim = Vec2(1f, 0f), firing = true))
            assertTrue(game.playerPosition.x <= game.config.halfWidth)
            assertTrue(game.playerPosition.y <= game.config.halfHeight)
            for (enemy in game.enemies) {
                assertTrue(enemy.position.x in -game.config.halfWidth..game.config.halfWidth)
                assertTrue(enemy.position.y in -game.config.halfHeight..game.config.halfHeight)
            }
        }
    }

    @Test
    public fun comboMultiplierScales() {
        val game = ArenaGame(seed = 11L)
        assertEquals(1, game.comboMultiplier)
        var ticks = 0
        while (game.stats().highestCombo < 4 && ticks < 60 * 120 && !game.isGameOver) {
            game.step(game.autopilotInput())
            ticks++
        }
        assertTrue(game.stats().highestCombo >= 4, "combo=${game.stats().highestCombo}")
    }
}
