package dev.ma3d.sample.slice

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class GamesTest {
    @Test
    public fun platformerRunsJumpsAndCollects() {
        val game = PlatformerGame.demoLevel()
        val dt = 1f / 60f
        // Run right for 1 second (before reaching the patrolling enemy).
        repeat(60) { game.step(dt, moveAxis = 1f, jumpPressed = false, jumpHeldNow = false) }
        assertTrue(game.playerX > 2.5f, "player moved: ${game.playerX}")
        assertTrue(game.coinsCollected >= 1, "coins: ${game.coinsCollected}")

        // Jump: grounded -> airborne -> grounded again.
        val jumper = PlatformerGame.demoLevel()
        repeat(40) { jumper.step(dt, 0f, jumpPressed = false, jumpHeldNow = false) }
        assertTrue(jumper.grounded)
        jumper.step(dt, 0f, jumpPressed = true, jumpHeldNow = true)
        assertTrue(jumper.velocityY > 5f)
        var maxY = jumper.playerY
        repeat(90) {
            jumper.step(dt, 0f, jumpPressed = false, jumpHeldNow = true)
            maxY = maxOf(maxY, jumper.playerY)
        }
        assertTrue(maxY > 1.5f, "jump height: $maxY")
        assertTrue(jumper.grounded, "landed again")
    }

    @Test
    public fun platformerDeathAndDeterminism() {
        fun run(): PlatformerGame {
            val game = PlatformerGame.demoLevel()
            val dt = 1f / 60f
            repeat(600) { tick ->
                game.step(
                    dt,
                    moveAxis = 1f,
                    jumpPressed = tick % 90 == 0,
                    jumpHeldNow = tick % 90 < 20,
                )
            }
            return game
        }
        val a = run()
        val b = run()
        assertEquals(a.stateHash(), b.stateHash())

        // Falling in a pit loses a life and respawns.
        val pit =
            PlatformerGame(
                platforms = listOf(Platform(-2f, -1f, 4f, 1f)),
                coins = emptyList(),
                enemies = emptyList(),
                goalX = 100f,
            )
        repeat(300) { pit.step(1f / 60f, 1f, jumpPressed = false, jumpHeldNow = false) }
        assertTrue(pit.deaths >= 1, "deaths: ${pit.deaths}")
        assertTrue(pit.lives < 3)
    }

    @Test
    public fun platformerWin() {
        val game =
            PlatformerGame(
                platforms = listOf(Platform(-2f, -1f, 30f, 1f)),
                coins = emptyList(),
                enemies = emptyList(),
                goalX = 10f,
            )
        repeat(600) {
            if (!game.won) game.step(1f / 60f, 1f, jumpPressed = false, jumpHeldNow = false)
        }
        assertTrue(game.won)
    }

    @Test
    public fun racerAutopilotCompletesLap() {
        val racer = TopDownRacer.demoTrack()
        val dt = 1f / 60f
        var steps = 0
        while (racer.lap < 2 && steps < 60 * 180) {
            val (throttle, steering) = racer.autopilotInput()
            racer.step(dt, throttle, steering)
            steps++
        }
        assertTrue(racer.lap >= 2, "lap after $steps steps: ${racer.lap}, checkpoint ${racer.nextCheckpoint}")
        assertTrue(racer.bestLapSeconds < Float.POSITIVE_INFINITY)
        assertTrue(racer.bestLapSeconds > 5f)
    }

    @Test
    public fun racerOffTrackAndDrift() {
        val racer = TopDownRacer.demoTrack()
        assertTrue(racer.distanceToTrack(racer.carX, racer.carY) < 1f)
        assertTrue(racer.distanceToTrack(0f, 0f) > racer.trackHalfWidth)
        val dt = 1f / 60f
        repeat(180) { racer.step(dt, throttle = 1f, steering = 0f) }
        assertTrue(racer.speed > 5f)
        repeat(60) { racer.step(dt, throttle = 1f, steering = 1f, handbrake = true) }
        assertTrue(racer.driftFactor > 0.05f, "drift: ${racer.driftFactor}")
    }

    @Test
    public fun towerDefenseEconomyAndCombat() {
        val game = TowerDefenseGame.demoGame()
        assertTrue(game.buildTower(TowerKind.ARROW, 5, 1))
        assertTrue(game.buildTower(TowerKind.CANNON, 8, 3))
        assertTrue(!game.buildTower(TowerKind.ARROW, 5, 1)) // occupied
        assertTrue(!game.buildTower(TowerKind.SNIPER, 0, 0)) // not enough gold or path
        val goldAfterBuild = game.gold
        assertTrue(goldAfterBuild < 250)

        assertTrue(game.startNextWave())
        assertEquals(1, game.wave)
        var steps = 0
        while (game.isWaveActive && steps < 60 * 240) {
            game.step(1f / 60f)
            steps++
        }
        assertTrue(!game.isWaveActive, "wave finished after $steps steps")
        assertTrue(game.kills + game.leaked > 0, "combat happened: kills=${game.kills} leaked=${game.leaked}")
        assertTrue(game.lives <= 20)
    }

    @Test
    public fun towerDefenseDeterminismAndUpgrades() {
        fun run(): TowerDefenseGame {
            val game = TowerDefenseGame.demoGame()
            game.buildTower(TowerKind.ARROW, 5, 1)
            game.buildTower(TowerKind.FROST, 10, 4)
            game.startNextWave()
            repeat(60 * 60) { game.step(1f / 60f) }
            return game
        }
        assertEquals(run().stateHash(), run().stateHash())

        val game = TowerDefenseGame.demoGame()
        assertTrue(game.buildTower(TowerKind.ARROW, 5, 1))
        assertTrue(game.upgradeTower(5, 1))
        assertEquals(2, game.towers().first().level)
        assertTrue(game.sellTower(5, 1))
        assertEquals(0, game.towerCount)
        // Cannot build on the path.
        assertTrue(!game.canBuildAt(5, 2))
    }
}
