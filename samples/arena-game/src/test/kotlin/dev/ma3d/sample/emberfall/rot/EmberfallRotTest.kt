package dev.ma3d.sample.emberfall.rot

import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.stdlib.DrawCommand
import dev.ma3d.sample.emberfall.coop.EmberfallRotAutopilot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Emberfall (Rotlang edition): the whole game is `emberfall/emberfall.rot`;
 * these tests drive it through the Kotlin shell with autopilot/scripted
 * input and assert on scenes, HUD draw list, quest state, save data, hot
 * reload preservation and the deterministic hash.
 */
public class EmberfallRotTest {
    @Test
    public fun menuToGameAndHudDrawList() {
        val game = EmberfallRotHost()
        assertEquals("menu", game.scene())
        game.tick()
        val menuTexts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue("EMBERFALL" in menuTexts, menuTexts.toString())

        game.tickKeys(setOf("enter"))
        assertEquals("game", game.scene())
        repeat(30) { game.tick() }
        val commands = game.drawCommands()
        val texts = commands.filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(texts.any { it.contains("HERO 1") }, texts.toString())
        assertTrue(texts.any { it.contains("HERO 2") }, texts.toString())
        assertTrue(texts.any { it.contains("Ember Shards") }, texts.toString())
        assertTrue(commands.any { it is DrawCommand.Bar }, "HUD bars expected")
        assertTrue(game.enemiesAlive() > 0, "dungeon should be populated")
        assertTrue(game.summary().contains("scene=game"), game.summary())
        assertEquals("dungeon-theme", game.host.audio.currentMusic)
    }

    @Test
    public fun autopilotRunIsDeterministic() {
        fun run(seed: Long): Pair<String, String> {
            val game = EmberfallRotHost(seed = seed)
            val autopilot = EmberfallRotAutopilot()
            autopilot.run(game, 60 * 45)
            return game.stateHash() to game.summary()
        }
        val first = run(1234L)
        val second = run(1234L)
        assertEquals(first, second)
        val otherSeed = run(999L)
        assertNotEquals(first.first, otherSeed.first)
    }

    @Test
    public fun autopilotMakesQuestProgress() {
        val game = EmberfallRotHost(seed = 42L)
        val autopilot = EmberfallRotAutopilot()
        autopilot.run(game, 60 * 150)
        // The pair accepts the first quest, fights, and banks progress:
        // kills, shards, a turn-in, or some combination must have happened.
        val progressed =
            game.kills() > 0 ||
                game.shards() > 0 ||
                game.questsTurnedIn() > 0 ||
                game.questProgress() > 0
        assertTrue(progressed, "no progress: ${game.summary()}")
        assertTrue(
            game.scene() == "game" || game.scene() == "victory",
            "unexpected scene ${game.scene()}: ${game.summary()}",
        )
    }

    @Test
    public fun hotReloadPreservesRunState() {
        val game = EmberfallRotHost(seed = 7L)
        val autopilot = EmberfallRotAutopilot()
        autopilot.run(game, 60 * 20)
        val goldBefore = game.gold()
        val killsBefore = game.kills()
        val tickBefore = game.tickCount
        val heroHealthBefore = game.heroHealth(1)

        val tuned =
            EmberfallRotHost
                .loadScriptResource()
                .replace("val heroSpeed = 235.0", "val heroSpeed = 265.0")
        assertTrue(game.hotReload(tuned), game.lastError ?: "reload failed")
        assertEquals(1, game.reloadCount)
        assertEquals(goldBefore, game.gold())
        assertEquals(killsBefore, game.kills())
        assertEquals(tickBefore, game.tickCount)
        assertEquals(heroHealthBefore, game.heroHealth(1), 0.001)
        assertEquals("game", game.scene())

        // A broken edit keeps the previous script running.
        assertFalse(game.hotReload("fun broken( {"))
        assertTrue(game.lastError != null)
        autopilot.run(game, 120)
        assertEquals("game", game.scene())
    }

    @Test
    public fun saveAndLoadRoundTrips() {
        val game = EmberfallRotHost(seed = 3L)
        game.startGame()
        assertTrue(game.setGlobal("gold", RotValue.IntValue(321L)))
        assertTrue(game.setGlobal("heroLevel", RotValue.IntValue(5L)))
        assertTrue(game.setGlobal("questIndex", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("night", RotValue.IntValue(4L)))
        val save = game.saveGame()
        assertTrue(save.isNotBlank())

        val restored = EmberfallRotHost(seed = 3L)
        assertTrue(restored.loadGame(save))
        assertEquals(321L, restored.gold())
        assertEquals(5L, restored.heroLevel())
        assertEquals(2L, restored.questIndex())
        assertEquals(4L, restored.night())
        assertFalse(restored.loadGame("not a save"))
    }

    @Test
    public fun snapshotRestoreReplaysExactly() {
        fun scriptedKeys(tick: Int): Set<String> =
            when {
                tick == 0 -> setOf("enter")
                tick % 90 < 30 -> setOf("d", "right", "f")
                tick % 90 < 60 -> setOf("s", "down", "g", "l")
                else -> setOf("a", "left", "k")
            }
        val game = EmberfallRotHost(seed = 55L)
        repeat(300) { game.tickKeys(scriptedKeys(it)) }
        val snapshot = game.snapshot()
        repeat(300) { game.tickKeys(scriptedKeys(300 + it)) }
        val hashAfter = game.stateHash()
        val summaryAfter = game.summary()

        game.restore(snapshot)
        repeat(300) { game.tickKeys(scriptedKeys(300 + it)) }
        assertEquals(hashAfter, game.stateHash())
        assertEquals(summaryAfter, game.summary())
    }

    @Test
    public fun partnerReviveChannel() {
        val game = EmberfallRotHost(seed = 11L)
        game.startGame()
        repeat(10) { game.tick() }
        // Hero 1 falls; hero 2 stands next to them and channels with I.
        val hero1 = game.entity(game.heroId(1))!!
        game.host.components.setPosition(game.heroId(2), hero1.x + 30.0, hero1.y)
        assertTrue(game.setGlobal("downed1", RotValue.IntValue(1L)))
        assertTrue(game.setGlobal("bleedTimer1", RotValue.FloatValue(24.0)))
        game.host.components.setHealth(game.heroId(1), 0.0)
        assertTrue(game.isDowned(1))

        repeat(60 * 4) { game.tickKeys(setOf("i")) }
        assertFalse(game.isDowned(1), "hero 1 should be revived: ${game.summary()}")
        assertEquals(1L, game.revives())
        assertTrue(game.heroHealth(1) > 0.0)
    }

    @Test
    public fun bossQuestSpawnsEmberlord() {
        val game = EmberfallRotHost(seed = 13L)
        game.startGame()
        repeat(10) { game.tick() }
        assertTrue(game.setGlobal("questIndex", RotValue.IntValue(3L)))
        assertTrue(game.setGlobal("questState", RotValue.IntValue(0L)))
        // Heroes spawn next to the Elder; E accepts the boss quest.
        game.tickKeys(setOf("e"))
        repeat(5) { game.tick() }
        assertEquals(1L, game.questState())
        assertEquals(1L, game.bossPhase())
        val boss = game.entitiesOfKind("enemy").firstOrNull { it.tag == "boss" }
        assertTrue(boss != null, "boss should exist: ${game.summary()}")
        assertEquals("boss-theme", game.host.audio.currentMusic)
        val texts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(texts.any { it.contains("EMBERLORD") }, texts.toString())
    }

    @Test
    public fun elderShopSellsPotions() {
        val game = EmberfallRotHost(seed = 17L)
        game.startGame()
        repeat(10) { game.tick() }
        assertTrue(game.setGlobal("gold", RotValue.IntValue(100L)))
        val potionsBefore = game.potions()
        game.tickKeys(setOf("1"))
        assertEquals(potionsBefore + 1, game.potions())
        assertEquals(75L, game.gold())
    }

    @Test
    public fun pauseAndResume() {
        val game = EmberfallRotHost(seed = 19L)
        game.startGame()
        repeat(30) { game.tick() }
        game.tickKeys(setOf("p"))
        assertEquals("pause", game.scene())
        val texts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue("PAUSED" in texts, texts.toString())
        game.tickKeys(setOf("escape"))
        assertEquals("game", game.scene())
    }
}
