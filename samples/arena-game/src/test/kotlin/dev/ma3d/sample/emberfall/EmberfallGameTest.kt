package dev.ma3d.sample.emberfall

import dev.ma3d.gameplay.QuestState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class EmberfallGameTest {
    @Test
    public fun mapGenerationIsDeterministicAndConnected() {
        val a = EmberfallMap.generate(42L)
        val b = EmberfallMap.generate(42L)
        assertEquals(a.rooms.size, b.rooms.size)
        assertEquals(a.heroSpawn, b.heroSpawn)
        assertEquals(a.shrinePosition, b.shrinePosition)
        assertEquals(a.bossPosition, b.bossPosition)
        assertEquals(a.wallBoxes.size, b.wallBoxes.size)
        assertTrue(a.allRoomsReachable())
        assertTrue(a.rooms.size >= 8)
        assertEquals(
            setOf(
                RoomRole.SPAWN,
                RoomRole.ELDER,
                RoomRole.SHRINE,
                RoomRole.BOSS,
            ),
            a.rooms.map { it.role }.toSet().intersect(
                setOf(RoomRole.SPAWN, RoomRole.ELDER, RoomRole.SHRINE, RoomRole.BOSS),
            ),
        )
        val other = EmberfallMap.generate(7L)
        assertTrue(other.allRoomsReachable())
        assertTrue(a.renderAscii(a.heroSpawn).contains("@"))
    }

    @Test
    public fun scriptsTuneEnemiesAndHotReloadPreservesDifficulty() {
        val scripts = EmberfallScripts(seed = 1L)
        assertTrue(scripts.enemyHealth(ActorKind.BOSS, 3) > scripts.enemyHealth(ActorKind.HUSK, 1))
        assertTrue(scripts.enemySpeed(ActorKind.STALKER) > scripts.enemySpeed(ActorKind.BRUTE))
        assertEquals(1, scripts.bossPhase(0.9f))
        assertEquals(2, scripts.bossPhase(0.5f))
        assertEquals(3, scripts.bossPhase(0.1f))
        assertTrue(scripts.nightBudget(3) > scripts.nightBudget(1))
        assertTrue(scripts.boltDamage(3, 5f) > scripts.boltDamage(3, 25f))
        assertEquals(1.0, scripts.difficulty(), 0.0001)

        // Hot reload with doubled husk health: tuning changes, globals stay.
        val modified =
            EMBERFALL_TUNING_SCRIPT.replace("var base = 34.0", "var base = 68.0")
        val before = scripts.enemyHealth(ActorKind.HUSK, 1)
        val outcome = scripts.hotReload(modified)
        assertTrue(outcome.reloaded, outcome.error ?: "")
        assertTrue("difficulty" in outcome.preservedGlobals)
        assertEquals(before * 2f, scripts.enemyHealth(ActorKind.HUSK, 1), 0.01f)
        // Unchanged source is a no-op; broken source keeps old tuning.
        assertTrue(!scripts.hotReload(modified).reloaded)
        val broken = scripts.hotReload("fn broken( -> {")
        assertTrue(!broken.reloaded)
        assertTrue(broken.error != null)
        assertEquals(before * 2f, scripts.enemyHealth(ActorKind.HUSK, 1), 0.01f)
    }

    @Test
    public fun shortRunIsDeterministic() {
        val first = runEmberfall(seed = 42L, ticks = 60 * 45)
        val second = runEmberfall(seed = 42L, ticks = 60 * 45)
        assertEquals(first.stateHash, second.stateHash)
        assertEquals(first.summaryLine(), second.summaryLine())
        assertTrue(first.ticksRun > 0)
        // The autopilot accepts the first quest and makes progress.
        assertTrue(
            first.activeQuestId != null || first.questsTurnedIn > 0,
            first.summaryLine(),
        )
    }

    @Test
    public fun differentSeedsDiverge() {
        val a = runEmberfall(seed = 42L, ticks = 60 * 30)
        val b = runEmberfall(seed = 99L, ticks = 60 * 30)
        assertTrue(a.stateHash != b.stateHash)
    }

    @Test
    public fun frameRateDoesNotChangeOutcome() {
        val direct = runEmberfall(seed = 42L, ticks = 60 * 60)
        val at30 = runEmberfallAtFrameRate(seed = 42L, simulatedSeconds = 60.0, framesPerSecond = 30.0)
        val at144 = runEmberfallAtFrameRate(seed = 42L, simulatedSeconds = 60.0, framesPerSecond = 144.0)
        assertEquals(direct.ticksRun, at30.ticksRun)
        assertEquals(direct.stateHash, at30.stateHash)
        assertEquals(direct.stateHash, at144.stateHash)
    }

    @Test
    public fun questChainProgressesInOrder() {
        val game = EmberfallGame(seed = 42L)
        assertEquals(QuestState.AVAILABLE, game.questLog.stateOf("ember-shards"))
        assertEquals(QuestState.LOCKED, game.questLog.stateOf("cull-the-dark"))
        val autopilot = EmberfallAutopilot()
        var guard = 0
        while (game.questsTurnedIn() < 1 && guard < 60 * 180 && !game.isFinished) {
            game.step(EmberfallInputCodec.quantized(autopilot.input(game)))
            guard++
        }
        assertTrue(
            game.questsTurnedIn() >= 1,
            "first quest not turned in after $guard ticks: ${game.report().summaryLine()}",
        )
        assertTrue(game.stats.shardsCollected >= 5)
        assertTrue(game.gold > 0)
    }

    @Test
    public fun fullPlaythroughReachesVictory() {
        val report = runEmberfall(seed = 42L, ticks = 60 * 420)
        assertEquals(
            EmberfallPhase.VICTORY,
            report.phase,
            "expected victory: ${report.summaryLine()} journal=${report.journal}",
        )
        assertEquals(4, report.questsTurnedIn)
        assertEquals(1, report.stats.bossKills)
        assertTrue(report.stats.kills >= 9)
        assertTrue(report.heroLevel >= 3)
    }

    @Test
    public fun idleHeroEventuallyTakesDamageOrStaysSafe() {
        // Sanity: stepping with idle input never crashes and hash evolves.
        val game = EmberfallGame(seed = 5L)
        val initialHash = game.stateHash()
        game.run(600) { EmberfallInput.IDLE }
        assertEquals(600L, game.tick)
        assertTrue(game.stateHash() != initialHash)
        assertTrue(game.profiler.framesCompleted == 600L)
    }
}
