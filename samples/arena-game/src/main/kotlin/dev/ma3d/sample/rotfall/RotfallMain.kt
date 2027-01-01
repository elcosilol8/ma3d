package dev.ma3d.sample.rotfall

import dev.ma3d.rotlang.stdlib.GameInputFrame

/**
 * Headless autopilot demo: boots Rotfall (game logic in
 * `rotfall/game.rot`), plays a scripted input pattern for 30 seconds of
 * game time, and prints the resulting state. The same seed + input
 * pattern always prints the same hash — that is the replay contract.
 */
public fun main() {
    val game = RotfallHost()
    println("Rotfall boot: scene=${game.scene()}")
    game.tick(GameInputFrame.keys("space"))
    println("After menu Space: scene=${game.scene()}")
    repeat(1800) { tick ->
        val frame =
            when {
                tick % 45 == 0 -> GameInputFrame.keys("space")
                tick % 240 < 60 -> GameInputFrame.keys("right", "space")
                tick % 240 < 120 -> GameInputFrame.keys("down", "space")
                tick % 240 < 180 -> GameInputFrame.keys("left", "space")
                else -> GameInputFrame.keys("up", "space")
            }
        game.tick(frame)
        game.drainAudio()
        game.drainEvents()
    }
    println(
        "After 1800 ticks: scene=${game.scene()} wave=${game.wave()} " +
            "score=${game.score()} playerHp=${game.playerHealth()} " +
            "drawCommands=${game.drawCommands().size}",
    )
    println("State hash: ${game.stateHash()}")
    println("Save: ${game.saveGame()}")
}
