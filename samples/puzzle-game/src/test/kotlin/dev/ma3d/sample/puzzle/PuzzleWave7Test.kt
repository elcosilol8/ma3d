package dev.ma3d.sample.puzzle

import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Wave-7 2D flagship depth, all in `puzzle/endless.rot`: dash, room
 * mutators, key + star cache, portals, saw hazards, dasher/splitter/
 * sniper foes, star coins and a meta-upgrade shop scene, plus save v3
 * migrating v2. Driven through the Kotlin shell like the rest.
 */
public class PuzzleWave7Test {
    private fun startedGame(seed: Long = 42L): PuzzleEndlessHost {
        val game = PuzzleEndlessHost(seed = seed)
        game.startGame()
        repeat(5) { game.tick() }
        assertEquals("game", game.scene())
        return game
    }

    private fun press(
        game: PuzzleEndlessHost,
        vararg keys: String,
    ) {
        game.tick(keys.toSet())
        game.tick()
    }

    private fun scriptLong(
        game: PuzzleEndlessHost,
        name: String,
        vararg args: RotValue,
    ): Long = (game.call(name, *args) as? RotValue.IntValue)?.value ?: -1L

    private fun scriptDouble(
        game: PuzzleEndlessHost,
        name: String,
        vararg args: RotValue,
    ): Double = (game.call(name, *args) as? RotValue.FloatValue)?.value ?: -1.0

    private fun scriptText(
        game: PuzzleEndlessHost,
        name: String,
        vararg args: RotValue,
    ): String = (game.call(name, *args) as? RotValue.StringValue)?.value ?: ""

    @Test
    public fun dashMovesAndCoolsDown() {
        val game = startedGame()
        val xBefore = game.playerPosition().first
        press(game, "right")
        press(game, "shift")
        repeat(20) { game.tick(setOf("right")) }
        assertEquals(1L, game.dashesUsed())
        assertTrue(
            game.playerPosition().first > xBefore + 40.0,
            "dash should cover ground: ${game.summary()}",
        )
        // Immediate re-dash is refused by the cooldown.
        press(game, "shift")
        assertEquals(1L, game.dashesUsed())
    }

    @Test
    public fun mutatorsRotateDeterministicallyFromRoomThree() {
        val game = startedGame()
        assertEquals(0L, scriptLong(game, "mutatorForRoom", RotValue.IntValue(1L)))
        assertEquals(0L, scriptLong(game, "mutatorForRoom", RotValue.IntValue(2L)))
        val seen = mutableSetOf<Long>()
        for (room in 3L..14L) {
            val mutator =
                scriptLong(game, "mutatorForRoom", RotValue.IntValue(room))
            assertTrue(mutator in 1L..6L, "room $room mutator $mutator")
            seen += mutator
        }
        assertTrue(seen.size >= 4, "rotation should vary: $seen")
        // Building a mutator room applies it and banners it.
        assertTrue(game.setGlobal("room", RotValue.IntValue(4L)))
        game.call("buildRoom")
        repeat(5) { game.tick() }
        assertTrue(game.roomMutator() in 1L..6L, game.summary())
        assertTrue(scriptText(game, "mutatorName").isNotBlank())
        assertTrue(scriptText(game, "mutatorDescription").isNotBlank())
        // Fragile mutator doubles damage taken and score.
        assertTrue(game.setGlobal("roomMutator", RotValue.IntValue(2L)))
        assertEquals(2.0, scriptDouble(game, "damageTakenMultiplier"), 0.0001)
        assertEquals(2L, scriptLong(game, "scoreMultiplier"))
        // Low gravity really lowers gravity.
        assertTrue(game.setGlobal("roomMutator", RotValue.IntValue(1L)))
        assertTrue(scriptDouble(game, "gravityNow") < 1560.0)
    }

    @Test
    public fun keyOpensStarCache() {
        val game = startedGame()
        assertTrue(game.setGlobal("room", RotValue.IntValue(2L)))
        game.call("buildRoom")
        repeat(5) { game.tick() }
        assertEquals(1, game.host.entities.count("key"))
        assertEquals(1, game.host.entities.count("cache"))
        assertEquals(2, game.host.entities.count("portal"))
        // Walk onto the key (teleport is the test's legs; pickup logic
        // is the script's).
        val key =
            game.host.entities
                .all()
                .first { it.kind == "key" }
        game.host.components.setPosition(game.playerId(), key.x, key.y)
        repeat(5) { game.tick() }
        assertTrue(game.keyHeld(), game.summary())
        val cache =
            game.host.entities
                .all()
                .first { it.kind == "cache" }
        val coinsBefore = game.coins()
        game.host.components.setPosition(game.playerId(), cache.x, cache.y)
        repeat(5) { game.tick() }
        assertEquals(1L, game.cachesOpened())
        assertFalse(game.keyHeld())
        assertTrue(game.coins() > coinsBefore, "cache pays coins")
    }

    @Test
    public fun portalsPairTheCorners() {
        val game = startedGame()
        assertTrue(game.setGlobal("room", RotValue.IntValue(2L)))
        game.call("buildRoom")
        repeat(5) { game.tick() }
        val portal =
            game.host.entities
                .all()
                .first { it.kind == "portal" }
        game.host.components.setPosition(game.playerId(), portal.x, portal.y)
        repeat(5) { game.tick() }
        assertEquals(1L, game.portalsUsed())
        val xAfter = game.playerPosition().first
        assertTrue(
            kotlin.math.abs(xAfter - portal.x) > 600.0,
            "portal should cross the room: $xAfter vs ${portal.x}",
        )
    }

    @Test
    public fun sawsPatrolFromRoomThree() {
        val game = startedGame()
        assertTrue(game.setGlobal("room", RotValue.IntValue(3L)))
        game.call("buildRoom")
        repeat(5) { game.tick() }
        assertTrue(game.host.entities.count("saw") >= 1, game.summary())
        val sawBefore =
            game.host.entities
                .all()
                .first { it.kind == "saw" }
        repeat(60) { game.tick() }
        val sawAfter =
            game.host.entities.snapshot(sawBefore.id) ?: sawBefore
        assertNotEquals(sawBefore.x, sawAfter.x, "saw should patrol")
    }

    @Test
    public fun newFoesSpawnFightAndSplit() {
        val game = startedGame()
        assertTrue(game.setGlobal("room", RotValue.IntValue(8L)))
        for (kind in listOf("DASHER", "SPLITTER", "SNIPER")) {
            val id =
                scriptLong(
                    game,
                    "spawnFoeByName",
                    RotValue.StringValue(kind),
                    RotValue.FloatValue(640.0),
                    RotValue.FloatValue(300.0),
                )
            assertTrue(id > 0L, "$kind should spawn")
            assertTrue(
                scriptText(game, "foeCodexLine", RotValue.StringValue(kind))
                    .isNotBlank(),
            )
        }
        repeat(120) { game.tick(setOf("right")) }
        assertEquals("game", game.scene())
        // Killing a splitter bursts it into two walkers.
        val splitterId =
            scriptLong(
                game,
                "spawnFoeByName",
                RotValue.StringValue("SPLITTER"),
                RotValue.FloatValue(700.0),
                RotValue.FloatValue(300.0),
            )
        val enemiesBefore = game.enemiesAlive()
        game.call(
            "damageFoe",
            RotValue.IntValue(splitterId),
            RotValue.FloatValue(100000.0),
        )
        assertEquals(1L, game.splittersSlain())
        assertTrue(
            game.enemiesAlive() >= enemiesBefore + 1,
            "splitter should leave walkers behind: ${game.summary()}",
        )
        assertTrue(game.coins() > 0L, "kills pay star coins")
    }

    @Test
    public fun shopSellsMetaUpgrades() {
        val game = startedGame()
        assertTrue(game.setGlobal("coins", RotValue.IntValue(500L)))
        press(game, "b")
        assertEquals("shop", game.scene())
        assertTrue(
            game.drawnTexts().any { it.contains("STAR SHOP") },
            game.drawnTexts().toString(),
        )
        press(game, "1")
        press(game, "2")
        press(game, "3")
        press(game, "4")
        assertEquals(1L, game.upgradeRank(1))
        assertEquals(1L, game.upgradeRank(2))
        assertEquals(1L, game.upgradeRank(3))
        assertEquals(1L, game.upgradeRank(4))
        assertEquals(4L, game.upgradesBought())
        assertTrue(game.coins() < 500L, "upgrades cost coins")
        press(game, "escape")
        assertEquals("game", game.scene())
        // Broke players are refused, not put in debt.
        assertTrue(game.setGlobal("coins", RotValue.IntValue(0L)))
        val bought =
            (game.call("buyUpgrade", RotValue.IntValue(1L)) as? RotValue.BoolValue)
                ?.value ?: true
        assertFalse(bought)
        assertEquals(0L, game.coins())
    }

    @Test
    public fun codexSceneListsNewFoes() {
        val game = PuzzleEndlessHost(seed = 3L)
        game.tick()
        assertEquals("menu", game.scene())
        press(game, "c")
        assertEquals("codex", game.scene())
        val texts = game.drawnTexts()
        assertTrue(texts.any { it.contains("CODEX") }, texts.toString())
        assertTrue(texts.any { it.contains("DASHER") }, texts.toString())
        assertTrue(texts.any { it.contains("SNIPER") }, texts.toString())
        press(game, "escape")
        assertEquals("menu", game.scene())
    }

    @Test
    public fun saveV3RoundTripsAndMigratesV2() {
        val game = startedGame(seed = 9L)
        assertTrue(game.setGlobal("coins", RotValue.IntValue(321L)))
        assertTrue(game.setGlobal("upDamage", RotValue.IntValue(3L)))
        assertTrue(game.setGlobal("cachesOpened", RotValue.IntValue(2L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":4"), save)
        val restored = PuzzleEndlessHost(seed = 1L)
        assertTrue(restored.loadGame(save))
        assertEquals(4L, restored.migratedFromVersion())
        assertEquals(321L, restored.coins())
        assertEquals(3L, restored.upgradeRank(1))
        assertEquals(2L, restored.cachesOpened())
        val v2Save =
            """{"data":{"bestScore":999,"achievementsUnlocked":2},""" +
                """"format":"ma3d-save","version":2}"""
        assertTrue(restored.loadGame(v2Save))
        assertEquals(2L, restored.migratedFromVersion())
        assertEquals(999L, restored.bestScore())
        assertEquals(0L, restored.coins())
    }

    @Test
    public fun autopilotStillProgressesWithWave7() {
        fun run(seed: Long): Pair<String, String> {
            val game = PuzzleEndlessHost(seed = seed)
            PuzzleEndlessAutopilot().run(game, 60 * 90)
            return game.stateHash() to game.summary()
        }
        val first = run(42L)
        assertEquals(first, run(42L))
        assertNotEquals(first.first, run(7L).first)
    }
}
