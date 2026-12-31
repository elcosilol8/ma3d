package dev.ma3d.sample.emberfall

import dev.ma3d.bench.BudgetKind
import dev.ma3d.gameplay.ReplayLog
import dev.ma3d.gameplay.ReplayVerdict
import dev.ma3d.gameplay.SaveDocument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class EmberfallIntegrationTest {
    @Test
    public fun budgetsAndProfilingCoverEverySystem() {
        val game = EmberfallGame(seed = 42L)
        val autopilot = EmberfallAutopilot()
        repeat(60 * 30) {
            game.step(EmberfallInputCodec.quantized(autopilot.input(game)))
        }
        val systems = game.profiler.systemNames().toSet()
        assertEquals(
            setOf("input", "ai", "physics", "combat", "animation", "audio", "net", "render", "script"),
            systems,
        )
        for (system in systems) {
            val stats = game.profiler.stats(system)
            assertTrue(stats != null && stats.frames > 0, system)
        }
        val frame = game.lastFrame!!
        assertTrue(frame.totalMillis > 0.0)
        assertTrue(frame.counter("render", "drawCalls") > 0L)
        assertTrue(game.stats.drawCallsSimulated > 0L)
        assertTrue(game.budgets.framesChecked == 60L * 30L)
        // Enforcement hooks are live: admission respects the entity cap.
        assertTrue(
            !game.budgets.admitGauge(
                "ai",
                "entities",
                game.config.maxEnemiesAlive + 50L,
            ),
        )
        assertTrue(game.report().profilerReport.contains("physics"))
        assertTrue(game.report().budgetReport.contains("budgets"))
    }

    @Test
    public fun tightBudgetsDegradeDeterministically() {
        val config =
            EmberfallConfig(
                drawCallBudget = 40L,
                maxAnimUpdatesPerFrame = 4,
                replicationByteBudget = 96,
            )
        val first = runEmberfall(seed = 42L, ticks = 60 * 40, config = config)
        val second = runEmberfall(seed = 42L, ticks = 60 * 40, config = config)
        assertEquals(first.stateHash, second.stateHash)
        assertTrue(first.stats.budgetViolations > 0, first.budgetReport)
    }

    @Test
    public fun replicationClientTracksServer() {
        val game = EmberfallGame(seed = 42L)
        val autopilot = EmberfallAutopilot()
        repeat(60 * 45) {
            game.step(EmberfallInputCodec.quantized(autopilot.input(game)))
        }
        assertTrue(game.stats.snapshotsSent > 100)
        assertTrue(game.stats.replicationBytes > 0)
        assertTrue(game.replica.snapshotsApplied > 100)
        val divergence = game.replica.divergenceFrom(game.authoritativeSnapshot())
        // Latency + budget deferral mean bounded, not zero, divergence:
        // most entities present, position error within a few metres.
        assertTrue(divergence.comparedEntities >= 2, divergence.toLine())
        assertTrue(divergence.maxPositionError < 12f, divergence.toLine())
        assertTrue(game.report().replicationReport.contains("kbps"))
    }

    @Test
    public fun animationAndAudioModelsRun() {
        val game = EmberfallGame(seed = 42L)
        val autopilot = EmberfallAutopilot()
        repeat(60 * 30) {
            game.step(EmberfallInputCodec.quantized(autopilot.input(game)))
        }
        assertTrue(game.stats.animPoseEvaluations > 100)
        assertTrue(game.stats.audioEventsPlayed > 0)
        assertTrue(game.animScheduler.report().contains("animLod"))
        assertTrue(game.audio.report().contains("audio voices"))
        assertTrue(game.audio.music.current >= 0f)
    }

    @Test
    public fun replayRecordsAndVerifies() {
        val replay = recordEmberfallReplay(seed = 42L, ticks = 60 * 50)
        assertTrue(replay.ticks > 1000)
        val text = replay.serialize()
        val parsed = ReplayLog.parse(text, EmberfallInputCodec)
        assertEquals(replay.chainHash, parsed.chainHash)
        val verdict = verifyEmberfallReplay(parsed)
        assertTrue(verdict is ReplayVerdict.Verified, verdict.toString())
        assertEquals(replay.finalHash, (verdict as ReplayVerdict.Verified).finalHash)
    }

    @Test
    public fun saveLoadContinuesIdentically() {
        val game = EmberfallGame(seed = 42L)
        val autopilot = EmberfallAutopilot()
        repeat(60 * 40) {
            game.step(EmberfallInputCodec.quantized(autopilot.input(game)))
        }
        val savedHash = game.stateHash()
        val text = EmberfallSave.save(game)
        assertTrue(text.startsWith("MA3D_SAVE version=3"))
        val loaded = EmberfallSave.load(text)
        assertEquals(game.tick, loaded.tick)
        assertEquals(savedHash, loaded.stateHash())
        // Continue both with the same autopilot: hashes stay in lockstep.
        val autopilotA = EmberfallAutopilot()
        val autopilotB = EmberfallAutopilot()
        repeat(60 * 20) {
            game.step(EmberfallInputCodec.quantized(autopilotA.input(game)))
            loaded.step(EmberfallInputCodec.quantized(autopilotB.input(loaded)))
        }
        assertEquals(game.stateHash(), loaded.stateHash())
    }

    @Test
    public fun legacyV1SaveMigratesAndLoads() {
        val document = SaveDocument(1)
        document.putLong("meta", "seed", 42L)
        document.putLong("meta", "tick", 1234L)
        document.putInt("hero", "level", 4)
        document.putInt("hero", "gold", 777)
        document.putFloat("hero", "hp", 88f)
        document.putString("hero", "inventory", "potion:3,ember-shard:2")
        val migrated = EmberfallSave.migrateToCurrentText(document.serialize())
        assertTrue(migrated.startsWith("MA3D_SAVE version=3"))
        val game = EmberfallSave.load(document.serialize())
        assertEquals(1234L, game.tick)
        assertEquals(4, game.heroLevel)
        assertEquals(777, game.gold)
        assertEquals(88f, game.heroHealth, 0.01f)
        assertEquals(3, game.inventory.countOf("potion"))
        assertEquals(game.map.heroSpawn.x, game.heroPosition.x, 0.01f)
        // And it keeps simulating.
        game.run(120) { EmberfallInput.IDLE }
        assertEquals(1234L + 120L, game.tick)
    }

    @Test
    public fun corruptAndFutureSavesAreRejected() {
        val game = EmberfallGame(seed = 42L)
        game.run(60) { EmberfallInput.IDLE }
        val text = EmberfallSave.save(game)
        val corrupt = text.replaceFirst("night=", "night=9")
        assertFailsWith<IllegalArgumentException> { EmberfallSave.load(corrupt) }
        val future = SaveDocument(99)
        future.putLong("meta", "seed", 42L)
        assertFailsWith<IllegalArgumentException> { EmberfallSave.load(future.serialize()) }
    }

    @Test
    public fun hotReloadMidRunChangesTuningNotDeterminism() {
        fun runWithReload(): EmberfallReport {
            val game = EmberfallGame(seed = 42L)
            val autopilot = EmberfallAutopilot()
            repeat(60 * 20) {
                game.step(EmberfallInputCodec.quantized(autopilot.input(game)))
            }
            val outcome =
                game.hotReloadScripts(
                    EMBERFALL_TUNING_SCRIPT.replace("var difficulty = 1.0", "var difficulty = 1.0"),
                )
            // Same source: unchanged. Then a real change.
            assertTrue(!outcome.reloaded)
            val changed =
                game.hotReloadScripts(
                    EMBERFALL_TUNING_SCRIPT.replace("var base = 34.0", "var base = 30.0"),
                )
            assertTrue(changed.reloaded)
            repeat(60 * 20) {
                game.step(EmberfallInputCodec.quantized(autopilot.input(game)))
            }
            return game.report()
        }
        val first = runWithReload()
        val second = runWithReload()
        assertEquals(first.stateHash, second.stateHash)
        assertEquals(1, first.stats.scriptReloads)
    }

    @Test
    public fun budgetViolationKindsAreRecorded() {
        val config = EmberfallConfig(drawCallBudget = 10L)
        val game = EmberfallGame(seed = 42L, config = config)
        val autopilot = EmberfallAutopilot()
        repeat(300) {
            game.step(EmberfallInputCodec.quantized(autopilot.input(game)))
        }
        val violations = game.budgets.violations()
        assertTrue(violations.isNotEmpty())
        assertTrue(violations.any { it.kind == BudgetKind.COUNTER && it.system == "render" })
        assertTrue(game.budgets.isDegraded("render"))
    }
}
