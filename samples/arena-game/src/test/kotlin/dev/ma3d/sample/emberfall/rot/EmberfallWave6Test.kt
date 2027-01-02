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
 * Wave-6 Emberfall systems, all in `emberfall.rot`: talents, crafting
 * and runes, the bounty board, achievements, weather/events, the
 * companion sprite, new foes (hexer/bomber/warden), settings with
 * EN/ES + accessibility, and save v3 with v2 migration. Driven through
 * the Kotlin shell with scripted input, like the rest of the suite.
 */
public class EmberfallWave6Test {
    private fun startedGame(seed: Long = 42L): EmberfallRotHost {
        val game = EmberfallRotHost(seed = seed)
        game.startGame()
        repeat(5) { game.tick() }
        assertEquals("game", game.scene())
        return game
    }

    private fun press(
        game: EmberfallRotHost,
        vararg keys: String,
    ) {
        game.tickKeys(keys.toSet())
        game.tick()
    }

    @Test
    public fun talentsBuyWithPointsAndApplyEffects() {
        val game = startedGame()
        assertTrue(game.setGlobal("talentPoints", RotValue.IntValue(3L)))
        press(game, "t")
        assertEquals("talents", game.scene())
        val texts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(texts.any { it.contains("TALENTS") }, texts.toString())
        press(game, "1")
        press(game, "5")
        press(game, "8")
        assertEquals(1L, game.talentRank(1))
        assertEquals(1L, game.talentRank(5))
        assertEquals(1L, game.talentRank(8))
        assertEquals(0L, game.talentPoints())
        assertEquals(3L, game.talentRanks())
        // Ward Aegis fills the shield bubble immediately.
        assertTrue(game.shield(1) > 0.0, "aegis shield should be up")
        // No points left: further purchases are refused, not negative.
        press(game, "2")
        assertEquals(0L, game.talentRank(2))
        press(game, "escape")
        assertEquals("game", game.scene())
    }

    @Test
    public fun levelUpGrantsTalentPoint() {
        val game = startedGame()
        val before = game.talentPoints()
        game.call("gainXp", RotValue.IntValue(500L))
        assertTrue(game.heroLevel() > 1L, game.summary())
        assertTrue(game.talentPoints() > before, game.summary())
    }

    @Test
    public fun craftingRunesAndSellingAtTheElder() {
        val game = startedGame()
        // Heroes spawn next to the Elder, so trading keys work at once.
        assertTrue(game.setGlobal("gold", RotValue.IntValue(400L)))
        assertTrue(game.setGlobal("shards", RotValue.IntValue(6L)))
        press(game, "4")
        assertEquals(1L, game.elixir(1))
        assertEquals(5L, game.shards())
        press(game, "7")
        assertEquals(1L, game.runeRank(1))
        assertEquals(3L, game.shards())
        val goldBeforeSell = game.gold()
        press(game, "0")
        assertEquals(2L, game.shards())
        assertTrue(game.gold() > goldBeforeSell, "selling a shard pays gold")
        // Drinking the might elixir starts the party buff.
        press(game, "r")
        assertEquals(0L, game.elixir(1))
        val might =
            (game.global("mightTimer") as? RotValue.FloatValue)?.value ?: 0.0
        assertTrue(might > 0.0, "might elixir should be ticking")
    }

    @Test
    public fun bountyBoardPostsProgressesAndClaims() {
        val game = startedGame()
        assertTrue(game.bountyKind() in 1L..6L, game.summary())
        assertEquals(1L, game.bountyState())
        // Force a slay bounty and satisfy it through the script API the
        // kill path uses, then claim at the Elder with B.
        assertTrue(game.setGlobal("bountyKind", RotValue.IntValue(1L)))
        assertTrue(game.setGlobal("bountyFoe", RotValue.StringValue("HUSK")))
        assertTrue(game.setGlobal("bountyTarget", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("bountyProgress", RotValue.IntValue(0L)))
        assertTrue(game.setGlobal("bountyState", RotValue.IntValue(1L)))
        assertTrue(game.setGlobal("bountyRewardGold", RotValue.IntValue(90L)))
        assertTrue(game.setGlobal("bountyRewardXp", RotValue.IntValue(30L)))
        game.call(
            "advanceBounty",
            RotValue.IntValue(1L),
            RotValue.StringValue("HUSK"),
            RotValue.IntValue(2L),
        )
        assertEquals(2L, game.bountyState())
        val goldBefore = game.gold()
        press(game, "b")
        assertEquals(1L, game.bountiesDone())
        assertTrue(game.gold() >= goldBefore + 90L, game.summary())
        // A fresh contract is posted immediately.
        assertEquals(1L, game.bountyState())
    }

    @Test
    public fun achievementsUnlockAndTitleEvolves() {
        val game = startedGame()
        assertTrue(game.setGlobal("kills", RotValue.IntValue(120L)))
        assertTrue(game.setGlobal("bestCombo", RotValue.IntValue(14L)))
        game.call("checkAchievements")
        assertTrue(game.achievementsUnlocked() >= 3L, game.summary())
        press(game, "c")
        assertEquals("codex", game.scene())
        val texts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(texts.any { it.contains("CODEX") }, texts.toString())
        assertTrue(texts.any { it.contains("BESTIARY") }, texts.toString())
        press(game, "escape")
        assertEquals("game", game.scene())
    }

    @Test
    public fun newFoesSpawnAndBehave() {
        val game = startedGame()
        val warden =
            (
                game.call(
                    "spawnFoeByName",
                    RotValue.StringValue("WARDEN"),
                    RotValue.FloatValue(700.0),
                    RotValue.FloatValue(400.0),
                ) as RotValue.IntValue
            ).value
        val hexer =
            (
                game.call(
                    "spawnFoeByName",
                    RotValue.StringValue("HEXER"),
                    RotValue.FloatValue(760.0),
                    RotValue.FloatValue(400.0),
                ) as RotValue.IntValue
            ).value
        val bomber =
            (
                game.call(
                    "spawnFoeByName",
                    RotValue.StringValue("BOMBER"),
                    RotValue.FloatValue(300.0),
                    RotValue.FloatValue(300.0),
                ) as RotValue.IntValue
            ).value
        assertTrue(warden > 0 && hexer > 0 && bomber > 0)
        val healthBefore = game.entity(warden)?.health ?: 0.0
        // The warden shield absorbs the first hits: health holds while
        // the shield breaks, then the body takes damage.
        repeat(6) {
            game.call(
                "damageFoe",
                RotValue.IntValue(warden),
                RotValue.FloatValue(40.0),
                RotValue.IntValue(1L),
                RotValue.BoolValue(false),
            )
        }
        val wardenAfter = game.entity(warden)
        assertTrue(
            wardenAfter == null || wardenAfter.health < healthBefore,
            "shield should break and health should drop",
        )
        repeat(120) { game.tick() }
        assertEquals("game", game.scene())
    }

    @Test
    public fun bomberExplodesWithFriendlyFire() {
        val game = startedGame()
        val bomber =
            (
                game.call(
                    "spawnFoeByName",
                    RotValue.StringValue("BOMBER"),
                    RotValue.FloatValue(640.0),
                    RotValue.FloatValue(400.0),
                ) as RotValue.IntValue
            ).value
        val killsBefore = game.kills()
        game.call("explodeBomber", RotValue.IntValue(bomber))
        assertTrue(game.kills() > killsBefore, game.summary())
        assertTrue(game.entity(bomber) == null, "bomber should be gone")
    }

    @Test
    public fun weatherAndEventsAreDeterministic() {
        fun run(seed: Long): Pair<String, String> {
            val game = EmberfallRotHost(seed = seed)
            val autopilot = EmberfallRotAutopilot()
            autopilot.run(game, 60 * 60)
            return game.stateHash() to game.summary()
        }
        val first = run(2027L)
        val second = run(2027L)
        assertEquals(first, second)
        assertNotEquals(first.first, run(777L).first)
    }

    @Test
    public fun companionSpriteZapsFoes() {
        val game = startedGame()
        repeat(60 * 20) { game.tick() }
        assertTrue(
            game.companionZaps() > 0L,
            "companion should zap nearby foes: ${game.summary()}",
        )
    }

    @Test
    public fun settingsSceneLocalizesAndPersists() {
        val game = EmberfallRotHost(seed = 5L)
        game.tick()
        press(game, "s")
        assertEquals("settings", game.scene())
        press(game, "l")
        assertEquals(1L, game.language())
        val texts =
            game.drawCommands().filterIsInstance<DrawCommand.Text>().map { it.text }
        assertTrue(texts.any { it.contains("AJUSTES") }, texts.toString())
        press(game, "f")
        press(game, "x")
        press(game, "t")
        press(game, "escape")
        assertEquals("menu", game.scene())
        val save = game.saveGame()
        val restored = EmberfallRotHost(seed = 5L)
        assertTrue(restored.loadGame(save))
        assertEquals(1L, restored.language())
    }

    @Test
    public fun saveV5RoundTripsWave6State() {
        val game = startedGame()
        assertTrue(game.setGlobal("talentPoints", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("tEmberEdge", RotValue.IntValue(3L)))
        assertTrue(game.setGlobal("elixirMight", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("runeFrost", RotValue.IntValue(2L)))
        assertTrue(game.setGlobal("achievementsUnlocked", RotValue.IntValue(4L)))
        assertTrue(game.setGlobal("bountiesDone", RotValue.IntValue(3L)))
        val save = game.saveGame()
        assertTrue(save.contains("\"version\":7"), save)
        val restored = EmberfallRotHost(seed = 99L)
        assertTrue(restored.loadGame(save))
        assertEquals(7L, restored.migratedFromVersion())
        assertEquals(2L, restored.talentPoints())
        assertEquals(3L, restored.talentRank(1))
        assertEquals(2L, restored.elixir(1))
        assertEquals(2L, restored.runeRank(2))
        assertEquals(4L, restored.achievementsUnlocked())
        assertEquals(3L, restored.bountiesDone())
    }

    @Test
    public fun saveV2MigratesWithDefaults() {
        val v2Save =
            """{"data":{"gold":321,"heroLevel":5,"night":4,"questIndex":2,""" +
                """"questState":1,"shards":3},"format":"ma3d-save","version":2}"""
        val game = EmberfallRotHost(seed = 3L)
        assertTrue(game.loadGame(v2Save))
        assertEquals(2L, game.migratedFromVersion())
        assertEquals(321L, game.gold())
        assertEquals(5L, game.heroLevel())
        // Wave-6 fields default instead of failing the load.
        assertEquals(0L, game.talentPoints())
        assertEquals(0L, game.achievementsUnlocked())
        assertFalse(game.loadGame("not a save"))
    }

    @Test
    public fun snapshotRestoreCoversWave6State() {
        val game = startedGame(seed = 11L)
        val autopilot = EmberfallRotAutopilot()
        autopilot.run(game, 60 * 15)
        val snapshot = game.snapshot()
        val hashAtSnapshot = game.stateHash()
        autopilot.run(game, 60 * 10)
        assertNotEquals(hashAtSnapshot, game.stateHash())
        game.restore(snapshot)
        assertEquals(hashAtSnapshot, game.stateHash())
    }
}
