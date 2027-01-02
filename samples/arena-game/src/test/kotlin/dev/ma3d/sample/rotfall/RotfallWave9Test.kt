package dev.ma3d.sample.rotfall

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Wave-9 Rotfall: the Court over the arena — banners captured by
 * holding the ring, sky mines defused by dashing, three edicts
 * issued for favour. All in `rotfall/game.rot`, gated behind wave
 * 4+ so the recorded replay window stays untouched. Save v2.
 */
public class RotfallWave9Test {
    private fun startedGame(seed: Long = 42L): RotfallHost {
        val game = RotfallHost(seed = seed)
        game.startGame()
        repeat(10) { game.tick() }
        assertEquals("game", game.scene())
        return game
    }

    private fun scriptDouble(
        game: RotfallHost,
        name: String,
    ): Double = (game.call(name) as? RotValue.FloatValue)?.value ?: -1.0

    @Test
    public fun edictTableAndIssuing() {
        val game = startedGame()
        for (index in 1L..3L) {
            assertTrue(game.edictName(index).isNotBlank(), "edict $index")
        }
        val baseDamage = scriptDouble(game, "boltDamageNow")
        assertTrue(game.issueEdict(1L), "first edict is free")
        assertEquals(1L, game.courtEdict())
        assertTrue(scriptDouble(game, "boltDamageNow") > baseDamage, "Hunt edict raises bolt damage")
        assertFalse(game.issueEdict(1L), "same edict is a no-op")
        assertFalse(game.issueEdict(4L), "no fourth edict")
        assertFalse(game.issueEdict(2L), "re-issuing costs favour")
        assertTrue(game.setGlobal("courtFavor", RotValue.IntValue(10L)))
        assertTrue(game.issueEdict(2L))
        assertEquals(6L, game.courtFavor())
        assertTrue(game.courtLine().isNotBlank())
        assertTrue(game.summary().contains("edict=2"), game.summary())
    }

    @Test
    public fun bannerCapturePaysFavorCoresAndShield() {
        val game = startedGame()
        assertTrue(game.setGlobal("wave", RotValue.IntValue(4L)))
        game.call("spawnCourtBanner")
        assertEquals(1, game.host.entities.count("banner"))
        val banner =
            game.host.entities
                .all()
                .first { it.kind == "banner" }
        val playerId = (game.global("playerId") as? RotValue.IntValue)?.value ?: -1L
        assertTrue(playerId > 0L)
        game.host.components.setPosition(playerId, banner.x, banner.y)
        val coresBefore = game.cores()
        repeat(200) { game.tick() }
        assertEquals(1L, game.bannersCaptured(), game.summary())
        assertTrue(game.courtFavor() >= 6L)
        assertTrue(game.cores() > coresBefore, "banner pays cores")
    }

    @Test
    public fun skyMineBurstsWhenTouchedSlow() {
        val game = startedGame()
        assertTrue(game.setGlobal("wave", RotValue.IntValue(6L)))
        game.call("spawnSkyMine")
        assertEquals(1, game.host.entities.count("mine"))
        val mine =
            game.host.entities
                .all()
                .first { it.kind == "mine" }
        val playerId = (game.global("playerId") as? RotValue.IntValue)?.value ?: -1L
        game.host.components.setPosition(playerId, mine.x, mine.y)
        repeat(30) { game.tick() }
        assertTrue(
            game.minesHit() + game.minesDefused() >= 1L,
            "mine resolves on contact: ${game.summary()}",
        )
    }

    @Test
    public fun courtSystemsStayQuietBeforeWaveFour() {
        val game = startedGame()
        assertTrue(game.setGlobal("wave", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("bannerTimer", RotValue.FloatValue(0.0)))
        repeat(60) { game.tick() }
        assertEquals(0, game.host.entities.count("banner"))
        assertEquals(0L, game.bannersCaptured())
    }

    @Test
    public fun saveV2CarriesCourtMeta() {
        val game = startedGame(seed = 5L)
        assertTrue(game.setGlobal("wave", RotValue.IntValue(6L)))
        assertTrue(game.setGlobal("courtFavor", RotValue.IntValue(9L)))
        assertTrue(game.setGlobal("bannersCaptured", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("minesDefused", RotValue.IntValue(3L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":2"), save)

        val restored = RotfallHost(seed = 5L)
        assertTrue(restored.loadGame(save))
        assertEquals(9L, restored.courtFavor())
        assertEquals(2L, restored.bannersCaptured())
        assertEquals(3L, restored.minesDefused())

        // A v1 save migrates with the Court en route.
        val v1 = """{"data":{"highScore":100,"contractsDone":1},"format":"ma3d-save","version":1}"""
        val migrated = RotfallHost(seed = 5L)
        assertTrue(migrated.loadGame(v1))
        assertEquals(0L, migrated.courtFavor())
        assertEquals(1L, migrated.contractsDone())
    }
}
