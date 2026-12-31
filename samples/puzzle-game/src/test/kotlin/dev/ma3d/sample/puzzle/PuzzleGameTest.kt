package dev.ma3d.sample.puzzle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class PuzzleGameTest {
    @Test
    public fun autopilotCompletesAllLevelsDeterministically() {
        val first = runPuzzle(seed = 42L)
        val second = runPuzzle(seed = 42L)
        assertEquals(first.stateHash, second.stateHash)
        assertTrue(
            first.allCompleted,
            "levels: ${first.levels.map { it.levelName to it.completed }}",
        )
        assertEquals(PuzzleLevels.LEVELS.size, first.levels.size)
        for (level in first.levels) {
            assertTrue(level.ticks > 0)
            assertTrue(level.ticks < 60 * 90)
        }
    }

    @Test
    public fun saveRoundTripsProgression() {
        val report = runPuzzle(seed = 42L)
        val progress =
            PuzzleProgress.fromSaveText(report.saveText, PuzzleLevels.LEVELS.size)
        assertEquals(PuzzleLevels.LEVELS.size, progress.unlockedLevels)
        assertEquals(report.totalStars, progress.totalStars())
        assertEquals(report.totalDeaths, progress.totalDeaths)
        for (level in report.levels) {
            assertEquals(level.ticks, progress.bestTicksFor(level.levelIndex))
        }
        // Serialising the restored progress yields the same document.
        assertEquals(report.saveText, progress.serialize())
    }

    @Test
    public fun keyOpensDoorInFirstLevel() {
        val level = PuzzleLevel(PuzzleLevels.LEVELS[0], seed = 1L)
        assertFalse(level.doorsOpen)
        var ticks = 0
        while (!level.doorsOpen && ticks < 60 * 30) {
            level.step(level.autopilotInput())
            ticks++
        }
        assertTrue(level.doorsOpen, "door never opened")
        assertTrue(level.keysHeld >= 1)
    }

    @Test
    public fun switchActivatesBridgeInSecondLevel() {
        val level = PuzzleLevel(PuzzleLevels.LEVELS[1], seed = 1L)
        assertFalse(level.bridgeActive)
        var ticks = 0
        while (!level.completed && ticks < 60 * 60) {
            level.step(level.autopilotInput())
            ticks++
        }
        assertTrue(level.bridgeActive)
        assertTrue(level.completed, "level 2 not completed in $ticks ticks")
    }

    @Test
    public fun spikesKillAndRespawnAtCheckpoint() {
        val definition =
            LevelDef(
                name = "spike-test",
                parTicks = 600,
                rows =
                    listOf(
                        "..........",
                        "..P..C...G",
                        "#####^^^##",
                        "##########",
                    ),
            )
        val level = PuzzleLevel(definition, seed = 1L)
        // Walk right into the spikes.
        var ticks = 0
        while (level.deaths == 0 && ticks < 600) {
            level.step(PuzzleInput(moveX = 1f))
            ticks++
        }
        assertEquals(1, level.deaths)
        // Respawned near start or checkpoint, alive and able to move.
        assertTrue(level.playerPosition.y > 0f)
    }

    @Test
    public fun jumpPhysicsAndCoyoteTime() {
        val definition =
            LevelDef(
                name = "jump-test",
                parTicks = 600,
                rows =
                    listOf(
                        "..........",
                        "..........",
                        "..P......G",
                        "##########",
                    ),
            )
        val level = PuzzleLevel(definition, seed = 1L)
        repeat(10) { level.step(PuzzleInput.IDLE) }
        assertTrue(level.grounded)
        val startY = level.playerPosition.y
        level.step(PuzzleInput(jumpPressed = true, jumpHeld = true))
        var peakY = startY
        repeat(40) {
            level.step(PuzzleInput(jumpHeld = true))
            peakY = maxOf(peakY, level.playerPosition.y)
        }
        // Jump height ~ v^2/2g = 2.6 tiles.
        assertTrue(peakY - startY in 1.8f..3.2f, "jump height ${peakY - startY}")
        repeat(60) { level.step(PuzzleInput.IDLE) }
        assertTrue(level.grounded)
        assertEquals(startY, level.playerPosition.y, 0.05f)
    }

    @Test
    public fun crateCanBePushed() {
        val definition =
            LevelDef(
                name = "crate-test",
                parTicks = 600,
                rows =
                    listOf(
                        "............",
                        "..P..B.....G",
                        "############",
                    ),
            )
        val level = PuzzleLevel(definition, seed = 1L)
        repeat(5) { level.step(PuzzleInput.IDLE) }
        val crateStartX = level.crates[0].position.x
        repeat(90) { level.step(PuzzleInput(moveX = 1f)) }
        assertTrue(
            level.crates[0].position.x > crateStartX + 0.5f,
            "crate moved ${level.crates[0].position.x - crateStartX}",
        )
    }

    @Test
    public fun movingPlatformFollowsPingPong() {
        val platform =
            MovingPlatform(
                start = dev.ma3d.math.Vec2(0f, 0f),
                end = dev.ma3d.math.Vec2(0f, 4f),
                periodTicks = 100,
            )
        platform.update(0)
        assertEquals(0f, platform.position.y, 0.01f)
        platform.update(100)
        assertEquals(4f, platform.position.y, 0.01f)
        platform.update(200)
        assertEquals(0f, platform.position.y, 0.01f)
        platform.update(50)
        assertEquals(2f, platform.position.y, 0.01f)
    }

    @Test
    public fun progressUnlocksSequentially() {
        val progress = PuzzleProgress(levelCount = 3)
        assertTrue(progress.isUnlocked(0))
        assertFalse(progress.isUnlocked(1))
        progress.recordResult(
            LevelResult(0, "a", completed = true, ticks = 500, deaths = 1, starsCollected = 2, starsTotal = 3, beatPar = false),
        )
        assertTrue(progress.isUnlocked(1))
        assertFalse(progress.isUnlocked(2))
        assertEquals(2, progress.starsFor(0))
        // Worse replay does not overwrite best time or stars.
        progress.recordResult(
            LevelResult(0, "a", completed = true, ticks = 900, deaths = 0, starsCollected = 1, starsTotal = 3, beatPar = false),
        )
        assertEquals(500, progress.bestTicksFor(0))
        assertEquals(2, progress.starsFor(0))
    }
}
