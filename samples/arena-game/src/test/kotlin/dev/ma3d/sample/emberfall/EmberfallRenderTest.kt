package dev.ma3d.sample.emberfall

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class EmberfallRenderTest {
    @Test
    public fun renderListCullsAndBatches() {
        val game = EmberfallGame(seed = 42L)
        val near =
            EmberfallRenderer.buildRenderList(
                game,
                game.heroPosition,
                yawRadians = 0f,
                viewDistance = 18f,
            )
        val far =
            EmberfallRenderer.buildRenderList(
                game,
                game.heroPosition,
                yawRadians = 0f,
                viewDistance = 90f,
            )
        assertTrue(far.items.size > near.items.size)
        assertTrue(near.culledCount > 0)
        assertTrue(near.drawCalls > 0)
        assertTrue(near.drawCalls < near.items.size, near.toLine())
        // Opaque items come before transparent ones.
        val firstTransparent = near.items.indexOfFirst { it.material.transparent }
        if (firstTransparent >= 0) {
            assertTrue(
                near.items.drop(firstTransparent).all { it.material.transparent },
            )
        }
        assertTrue(near.batches.any { it.material == RenderMaterial.WALL })
        assertTrue(near.toLine().contains("drawCalls="))
    }

    @Test
    public fun hudModelReflectsGameState() {
        val game = EmberfallGame(seed = 42L)
        val autopilot = EmberfallAutopilot()
        repeat(600) {
            game.step(EmberfallInputCodec.quantized(autopilot.input(game)))
        }
        val hud = EmberfallHudBuilder.build(game)
        assertTrue(hud.healthBar.startsWith("["))
        assertTrue(hud.statusLine.contains("night="))
        assertTrue(hud.minimap.contains("@"))
        assertEquals(19, hud.minimap.lines().size)
        assertTrue(hud.render().contains("HP"))
        assertTrue(EmberfallHudBuilder.threatIndicator(game).contains("threat="))
        assertEquals("[#####-----]", EmberfallHudBuilder.bar(0.5f, width = 10))
        assertEquals("[----------]", EmberfallHudBuilder.bar(0f, width = 10))
    }

    @Test
    public fun directorPacesSpawnsInGame() {
        val game = EmberfallGame(seed = 42L)
        val autopilot = EmberfallAutopilot()
        repeat(60 * 60) {
            game.step(EmberfallInputCodec.quantized(autopilot.input(game)))
        }
        assertTrue(game.stats.enemiesSpawned > 8)
        assertTrue(game.director.intensity >= 0f)
    }
}
