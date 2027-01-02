package dev.ma3d.editor

import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Wave-9 Studio depth: build readiness, asset pipeline queue, visual
 * debugger replay, profiler timeline and the accessibility/i18n
 * quality audit. Everything is measured from live models built in the
 * test; empty inputs must report honest empty states.
 */
@Suppress("TooManyFunctions") // one test class per wave, grouped by surface
public class StudioWave9Test {
    // ----- build readiness -----

    private fun sessionWithTree(): EditorSession {
        val session = EditorSession("Game", dev.ma3d.core.Scene("Level"))
        val player = session.addNode(session.scene.root, "Player", Transform(Vec3(1f, 0f, 0f)))
        session.addNode(player, "Arm", Transform(Vec3(0f, 1f, 0f)))
        session.addNode(session.scene.root, "Crate", Transform(Vec3(4f, 0f, 0f)))
        return session
    }

    private fun asset(
        path: String,
        kind: AssetKind,
        bytes: Long,
        dependencies: List<String> = emptyList(),
        imported: Boolean = true,
    ): SourceAsset {
        val base = SourceAsset(path, kind, "hash-$path", bytes, dependencies = dependencies)
        return if (imported) {
            base.copy(lastImportedFingerprint = base.currentFingerprint())
        } else {
            base
        }
    }

    private fun cleanStudio(): AssetStudioSession =
        AssetStudioSession(
            listOf(
                asset("assets/tex/ground.png", AssetKind.TEXTURE, 1_000_000),
                asset(
                    "assets/mat/ground.ma3dmat",
                    AssetKind.UNKNOWN,
                    2_000,
                    dependencies = listOf("assets/tex/ground.png"),
                ),
                asset("assets/mesh/crate.glb", AssetKind.MESH, 500_000),
            ),
        )

    @Test
    public fun buildReadinessMeasuresLiveSession() {
        val report =
            BuildReadiness.audit(sessionWithTree(), cleanStudio(), BuildPlatform.DESKTOP)
        assertEquals("Level", report.sceneName)
        assertEquals(4, report.nodeCount)
        assertEquals(3, report.assetCount)
        // Cooked estimate applies the documented per-kind factors.
        assertEquals(500_000L, report.cookedByKind.first { it.kind == AssetKind.TEXTURE }.cookedBytes)
        assertEquals(400_000L, report.cookedByKind.first { it.kind == AssetKind.MESH }.cookedBytes)
        assertTrue(report.packageBytes > report.cookedBytes)
        assertTrue(report.cookedBudgetRatio < 0.01)
        // No profiler handed in: unverified, never invented.
        assertNull(report.profilerP95Ms)
        assertTrue(report.checks.any { it.code == "profiler.empty" })
        assertTrue(report.checks.any { it.code == "assets.unknown" })
        assertEquals(BuildVerdict.WARNINGS, report.verdict)
        assertTrue(report.score in 50..99)
        assertTrue(report.markdown(StudioLocale.EN).contains("Build readiness"))
        assertTrue(report.markdown(StudioLocale.ES).contains("Preparación de build"))
        assertTrue(report.json().contains("\"platform\":\"DESKTOP\""))
        assertTrue(report.recommendations(StudioLocale.EN).isNotEmpty())
    }

    @Test
    public fun buildReadinessBlocksOnBrokenAssetsAndVisualErrors() {
        val studio =
            AssetStudioSession(
                listOf(
                    asset(
                        "assets/mat/broken.ma3dmat",
                        AssetKind.UNKNOWN,
                        100,
                        dependencies = listOf("assets/tex/missing.png"),
                        imported = false,
                    ),
                ),
            )
        val graph =
            VisualGraph(
                listOf(
                    VisualNode("start", VisualNodeKind.EVENT_START),
                    VisualNode("orphan", VisualNodeKind.PRINT),
                ),
                emptyList(),
                name = "Broken",
            )
        val report =
            BuildReadiness.audit(
                sessionWithTree(),
                studio,
                BuildPlatform.ANDROID,
                visualGraph = graph,
            )
        assertEquals(BuildVerdict.BLOCKED, report.verdict)
        assertTrue(report.blockers.any { it.code == "assets.broken" })
        assertTrue(report.warnings.any { it.code == "assets.dirty" })
        assertTrue(report.warnings.any { it.code == "visual.unreachable" })
        assertTrue(report.score < 80)
        // Blockers sort first for the panel.
        assertEquals(BuildCheckSeverity.BLOCKER, report.checksBySeverity().first().severity)
    }

    @Test
    public fun buildReadinessUsesRealProfilerWindow() {
        val profiler = LiveProfiler()
        repeat(30) { profiler.record(8.0, mapOf("render" to 5.0), drawCalls = 120) }
        val fast =
            BuildReadiness.audit(
                sessionWithTree(),
                cleanStudio(),
                BuildPlatform.DESKTOP,
                profiler = profiler,
            )
        assertEquals(30, fast.profilerFrameCount)
        assertEquals(8.0, fast.profilerP95Ms ?: -1.0, 0.001)
        assertTrue(
            fast.checks.any {
                it.code == "profiler.frameBudget" && it.severity == BuildCheckSeverity.PASS
            },
        )
        val slow = LiveProfiler()
        repeat(30) { slow.record(40.0, drawCalls = 5_000) }
        val slowReport =
            BuildReadiness.audit(
                sessionWithTree(),
                cleanStudio(),
                BuildPlatform.WEB,
                profiler = slow,
            )
        assertTrue(
            slowReport.checks.any {
                it.code == "profiler.frameBudget" && it.severity == BuildCheckSeverity.WARNING
            },
        )
        assertTrue(
            slowReport.checks.any {
                it.code == "profiler.drawCalls" && it.severity == BuildCheckSeverity.WARNING
            },
        )
    }

    @Test
    public fun buildReadinessPlatformsAndHistoryCompare() {
        val reports =
            BuildReadiness.auditAllPlatforms(sessionWithTree(), cleanStudio())
        assertEquals(3, reports.size)
        assertEquals(BuildPlatform.DESKTOP, reports.first().platform)
        // Smaller platforms carry smaller budgets and overhead.
        assertTrue(reports[2].packageBytes < reports[0].packageBytes)
        val history = BuildReadinessHistory(capacity = 2)
        history.record(reports[0])
        val improved = reports[0].copy(checks = reports[0].checks.filter { it.severity == BuildCheckSeverity.PASS })
        history.record(improved)
        val delta = history.lastDelta(BuildPlatform.DESKTOP)
        assertNotNull(delta)
        assertTrue(delta.scoreDelta > 0)
        assertTrue(delta.fixedCodes.contains("profiler.empty"))
        assertEquals(listOf(reports[0].score, improved.score), history.scoreSeries(BuildPlatform.DESKTOP))
        assertEquals(BuildPlatform.ANDROID, BuildPlatform.fromName("android"))
        assertNull(BuildPlatform.fromName("console"))
    }

    @Test
    public fun buildReadinessEmptySceneAndNoAssets() {
        val report =
            BuildReadiness.audit(
                EditorSession("Empty", dev.ma3d.core.Scene("Blank")),
                AssetStudioSession(),
            )
        assertTrue(report.checks.any { it.code == "scene.empty" })
        assertTrue(report.checks.any { it.code == "assets.empty" })
        assertEquals(0L, report.cookedBytes)
        assertEquals("0 B", formatBytes(0))
        assertEquals("1.5 KiB", formatBytes(1536))
        assertEquals("2", formatDecimal(2.0))
        assertEquals("2.25", formatDecimal(2.25))
    }

    // ----- asset pipeline queue -----

    private fun pipelineStudio(): AssetStudioSession =
        AssetStudioSession(
            listOf(
                asset("assets/tex/a.png", AssetKind.TEXTURE, 1_000, imported = false),
                asset(
                    "assets/mat/a.ma3dmat",
                    AssetKind.UNKNOWN,
                    100,
                    dependencies = listOf("assets/tex/a.png"),
                    imported = false,
                ),
                asset("assets/mesh/b.glb", AssetKind.MESH, 2_000, imported = false),
                asset("assets/audio/c.wav", AssetKind.AUDIO, 3_000),
            ),
        )

    @Test
    public fun pipelineEnqueuesDirtyClosureAndGatesDependencies() {
        val queue = AssetPipelineQueue()
        val studio = pipelineStudio()
        val added = queue.enqueueDirty(studio)
        assertTrue(added >= 3, "dirty assets plus dependents enqueued, was $added")
        assertNotNull(queue.job("assets/tex/a.png"))
        assertNotNull(queue.job("assets/mat/a.ma3dmat"))
        // The material waits for its texture.
        val material = queue.job("assets/mat/a.ma3dmat")!!
        assertEquals("assets/tex/a.png", queue.blockerFor(material))
        assertTrue(queue.readyJobs().none { it.path == material.path })
        assertTrue(queue.depthOf(material.path) >= 1)
        assertTrue(queue.waves().size >= 2)
        // Re-enqueue is a no-op for paths already in the queue.
        assertEquals(0, queue.enqueueDirty(studio))
    }

    @Test
    public fun pipelineCooksInDependencyOrderWithMeasuredEta() {
        val queue = AssetPipelineQueue()
        queue.enqueueAll(pipelineStudio())
        var clock = 0.0
        val order = mutableListOf<String>()
        val completed =
            queue.runReady(
                clockMs = { clock },
                cook = { job ->
                    order.add(job.path)
                    clock += 100.0
                    null
                },
            )
        assertEquals(4, completed)
        assertTrue(order.indexOf("assets/tex/a.png") < order.indexOf("assets/mat/a.ma3dmat"))
        val progress = queue.progress()
        assertTrue(progress.isComplete)
        assertEquals(4, progress.doneJobs)
        assertEquals(1.0, progress.byteFractionDone, 0.001)
        assertNotNull(progress.bytesPerSecond)
        assertEquals(0.0, progress.etaSeconds ?: -1.0, 0.001)
        assertTrue(queue.kindStats().any { it.kind == AssetKind.TEXTURE && it.done == 1 })
        assertTrue(queue.events().isNotEmpty())
        assertEquals(4, queue.clearFinished())
        assertTrue(queue.isEmpty)
    }

    @Test
    public fun pipelineFailureBackoffRetryAndBlocking() {
        val queue = AssetPipelineQueue()
        queue.enqueueAll(pipelineStudio())
        val texture = queue.start("assets/tex/a.png")!!
        assertEquals(PipelineJobState.RUNNING, texture.state)
        val failed = queue.fail(texture.path, "decode error", nowMs = 1_000)
        assertNotNull(failed)
        // Attempts remain: requeued with backoff, not ready yet.
        assertEquals(PipelineJobState.QUEUED, failed.state)
        assertEquals(1_250L, failed.retryAfterMs)
        assertTrue(queue.readyJobs(nowMs = 1_100).none { it.path == texture.path })
        assertTrue(queue.readyJobs(nowMs = 1_300).any { it.path == texture.path })
        assertEquals(250L, queue.backoffMs(1))
        assertEquals(500L, queue.backoffMs(2))
        assertEquals(8_000L, queue.backoffMs(20))
        // Exhaust attempts: stays failed and blocks dependents.
        repeat(2) {
            val job = queue.start(texture.path) ?: queue.startNext(nowMs = Long.MAX_VALUE)!!
            queue.fail(job.path, "still broken", nowMs = 0)
        }
        val exhausted = queue.job(texture.path)!!
        assertEquals(PipelineJobState.FAILED, exhausted.state)
        assertFalse(exhausted.canRetry)
        assertEquals(
            texture.path,
            queue.blockerFor(queue.job("assets/mat/a.ma3dmat")!!),
        )
        assertTrue(queue.progress().blockedJobs >= 1)
    }

    @Test
    public fun pipelinePauseCancelPriorityAndPersistence() {
        val queue = AssetPipelineQueue()
        val studio = pipelineStudio()
        queue.enqueueAll(studio)
        queue.setPaused(true)
        assertTrue(queue.readyJobs().isEmpty())
        assertNull(queue.startNext())
        queue.setPaused(false)
        assertTrue(queue.setPriority("assets/audio/c.wav", PipelinePriority.CRITICAL))
        assertEquals("assets/audio/c.wav", queue.nextReady()?.path)
        assertTrue(queue.cancel("assets/mesh/b.glb"))
        assertFalse(queue.cancel("assets/mesh/b.glb"))
        val encoded = queue.encodePending()
        assertTrue(encoded.contains("assets/audio/c.wav|CRITICAL"))
        val restored = AssetPipelineQueue()
        val added = restored.decodePending(encoded, studio)
        assertTrue(added >= 2)
        assertEquals(
            PipelinePriority.CRITICAL,
            restored.job("assets/audio/c.wav")?.priority,
        )
        assertTrue(queue.cancelPending() >= 1)
        assertTrue(queue.summary(StudioLocale.ES).isNotBlank())
        assertEquals(
            "En cola",
            PipelineJobState.QUEUED.label(StudioLocale.ES),
        )
    }

    @Test
    public fun pipelineEtaUnknownUntilFirstJobFinishes() {
        val queue = AssetPipelineQueue()
        queue.enqueueAll(pipelineStudio())
        val before = queue.progress()
        assertNull(before.bytesPerSecond)
        assertNull(before.etaSeconds)
        val job = queue.startNext()!!
        queue.complete(job.path, durationMs = 50.0)
        val after = queue.progress()
        assertNotNull(after.bytesPerSecond)
        assertNotNull(after.etaSeconds)
        assertTrue((after.etaSeconds ?: 0.0) > 0.0)
    }

    @Test
    public fun pipelineCriticalPathSearchAndRemaining() {
        val queue = AssetPipelineQueue()
        queue.enqueueAll(pipelineStudio())
        val critical = queue.criticalPath()
        assertEquals(
            listOf("assets/tex/a.png", "assets/mat/a.ma3dmat"),
            critical,
        )
        assertEquals(1, queue.searchJobs("TEX").size)
        assertEquals(4, queue.searchJobs("").size)
        assertEquals(
            4,
            queue.jobsByState(PipelineJobState.QUEUED).size,
        )
        val remaining = queue.remainingBytesByKind()
        assertEquals(1_000L, remaining[AssetKind.TEXTURE])
        assertEquals(3_000L, remaining[AssetKind.AUDIO])
        var clock = 0.0
        queue.runReady(
            clockMs = { clock },
            cook = {
                clock += 10.0
                null
            },
        )
        assertTrue(queue.criticalPath().isEmpty())
        assertTrue(queue.remainingBytesByKind().isEmpty())
        assertEquals(4, queue.slowestJobs().size)
    }

    // ----- visual debugger -----

    @Test
    public fun debuggerReplaysDoorTemplateDeterministically() {
        val graph = VisualTemplates.doorTrigger().graph
        val replay = VisualDebugger.replay(graph)
        assertFalse(replay.truncated)
        assertTrue(replay.stepCount >= 4)
        assertEquals("onStart", replay.trace.first().nodeId)
        assertEquals(DebugValue.Bool(true), replay.finalVariables["unlocked"])
        // Branch taken: openDoor recorded, locked message not printed.
        assertTrue(replay.trace.any { it.nodeId == "openDoor" })
        assertTrue(replay.trace.none { it.nodeId == "lockedMsg" })
        assertEquals(listOf("Door handled"), replay.output)
        assertTrue(replay.coverage.percentOfReachable > 50.0)
        assertTrue("lockedMsg" in replay.coverage.unvisitedNodeIds)
        // Same graph, same trace: deterministic.
        assertEquals(replay.trace, VisualDebugger.replay(graph).trace)
    }

    @Test
    public fun debuggerStepsBreakpointsAndWatches() {
        val session = VisualDebugSession(VisualTemplates.doorTrigger().graph)
        assertEquals(-1, session.cursor)
        assertTrue(session.step())
        assertEquals("onStart", session.current?.nodeId)
        assertTrue(session.stepBack())
        assertNull(session.current)
        assertTrue(session.toggleBreakpoint("branch"))
        val hit = session.runToBreakpoint()
        assertEquals("branch", hit?.nodeId)
        assertEquals(1, session.hitCount("branch"))
        assertEquals(DebugValue.Bool(true), session.variablesAtCursor()["unlocked"])
        session.addWatch("unlocked")
        val watch = session.watches().single()
        assertEquals(DebugValue.Bool(true), watch.value)
        assertEquals(1, watch.changeCount)
        assertTrue(session.status(StudioLocale.EN).contains("Paused at branch"))
        assertTrue(session.status(StudioLocale.ES).contains("Pausado en branch"))
        // Encode/decode round trip keeps the breakpoint.
        val restored = VisualDebugSession(VisualTemplates.doorTrigger().graph)
        assertEquals(1, restored.decodeBreakpoints(session.encodeBreakpoints()))
        assertTrue(restored.hasBreakpoint("branch"))
    }

    @Test
    public fun debuggerConditionalBreakpointAndLoopCoverage() {
        val graph = VisualTemplates.scoreLoop().graph
        val replay = VisualDebugger.replay(graph)
        assertFalse(replay.truncated)
        assertTrue(replay.stepCount > 3)
        val session = VisualDebugSession(graph)
        val loopNode = replay.trace.first { it.kind == VisualNodeKind.FOR_LOOP }
        session.setBreakpoint(DebugBreakpoint(loopNode.nodeId, condition = "i >= 0"))
        assertTrue(session.hitCount(loopNode.nodeId) >= 1)
        session.setBreakpoint(DebugBreakpoint(loopNode.nodeId, condition = "i > 999999"))
        assertEquals(0, session.hitCount(loopNode.nodeId))
        assertTrue(DebugCondition.evaluate("score >= 10", mapOf("score" to DebugValue.Num(12.0))) == true)
        assertTrue(DebugCondition.evaluate("!ready", mapOf("ready" to DebugValue.Bool(false))) == true)
        assertNull(DebugCondition.evaluate("not a condition !!", emptyMap()))
        assertEquals(DebugValue.Num(3.5), DebugValue.parse("3.5"))
        assertEquals(DebugValue.Str("hi"), DebugValue.parse("\"hi\""))
    }

    @Test
    public fun debuggerTruncatesInfiniteWhileLoop() {
        val nodes =
            listOf(
                VisualNode("start", VisualNodeKind.EVENT_START),
                VisualNode("loop", VisualNodeKind.WHILE_LOOP),
                VisualNode("yes", VisualNodeKind.LITERAL_BOOL, params = mapOf("value" to "true")),
                VisualNode("body", VisualNodeKind.PRINT),
                VisualNode("text", VisualNodeKind.LITERAL_STRING, params = mapOf("value" to "x")),
            )
        val links =
            listOf(
                VisualLink("start", "then", "loop", "exec"),
                VisualLink("yes", "value", "loop", "cond"),
                VisualLink("loop", "body", "body", "exec"),
                VisualLink("text", "value", "body", "value"),
            )
        val replay = VisualDebugger.replay(VisualGraph(nodes, links, name = "Loop"), maxSteps = 50)
        assertTrue(replay.truncated)
        assertTrue(replay.stepCount <= 50)
        assertTrue(replay.output.isNotEmpty())
    }

    @Test
    public fun debuggerArithmeticAndDivisionByZero() {
        val nodes =
            listOf(
                VisualNode("start", VisualNodeKind.EVENT_START),
                VisualNode(
                    "setResult",
                    VisualNodeKind.SET_VAR,
                    params = mapOf("var" to "result", "declared" to "true"),
                ),
                VisualNode("div", VisualNodeKind.DIVIDE),
                VisualNode("ten", VisualNodeKind.LITERAL_FLOAT, params = mapOf("value" to "10.0")),
                VisualNode("zero", VisualNodeKind.LITERAL_FLOAT, params = mapOf("value" to "0.0")),
            )
        val links =
            listOf(
                VisualLink("start", "then", "setResult", "exec"),
                VisualLink("div", "value", "setResult", "value"),
                VisualLink("ten", "value", "div", "a"),
                VisualLink("zero", "value", "div", "b"),
            )
        val replay = VisualDebugger.replay(VisualGraph(nodes, links, name = "Math"))
        assertEquals(DebugValue.Null, replay.finalVariables["result"])
        assertTrue(replay.coverage.visitedNodeIds.containsAll(setOf("div", "ten", "zero")))
    }

    @Test
    public fun debuggerVariableHistoryAndVisitNavigation() {
        val session = VisualDebugSession(VisualTemplates.scoreLoop().graph)
        while (session.step()) {
            // Walk to the end of the replay.
        }
        val history = session.variableHistory("i")
        assertEquals(3, history.size)
        assertEquals(DebugValue.Num(2.0), history.last().second)
        assertEquals(3, session.visitsOf("spawn").size)
        session.reset()
        assertTrue(session.stepToNextVisit("spawn"))
        assertEquals("spawn", session.current?.nodeId)
        assertEquals(true, session.evaluateWatch("i >= 0"))
        assertNull(session.evaluateWatch("broken !!"))
    }

    // ----- profiler timeline -----

    private fun samples(
        count: Int,
        frameMs: (Int) -> Double,
    ): List<FrameSample> =
        (0 until count).map { index ->
            FrameSample(
                frameIndex = index.toLong(),
                totalMs = frameMs(index),
                scopes = mapOf("render" to frameMs(index) * 0.6, "physics" to frameMs(index) * 0.2),
                drawCalls = 100 + index,
                triangles = 50_000,
                memoryMb = 200.0 + index * 0.5,
                gcMs = if (index % 10 == 0) 1.0 else 0.0,
            )
        }

    @Test
    public fun timelineTrendsForecastAndFlameShare() {
        val report = ProfilerTimeline.analyse(samples(100) { 10.0 + it * 0.1 })
        assertTrue(report.hasData)
        assertEquals(100, report.frameCount)
        val trend = report.trend(TimelineSeries.FRAME_MS)
        assertEquals(10.0, trend.slopePer100Frames, 0.01)
        assertTrue(trend.rSquared > 0.99)
        assertEquals(TrendDirection.WORSENING, trend.direction())
        assertTrue(report.forecastMeanMs(60) > report.stats.meanMs)
        val memory = report.trend(TimelineSeries.MEMORY_MB)
        assertEquals(50.0, memory.slopePer100Frames, 0.01)
        val render = report.scopeShares.first { it.scope == "render" }
        assertEquals(60.0, render.sharePercent, 0.5)
        assertEquals("render", report.scopeShares.first().scope)
        assertTrue(report.markdown(StudioLocale.EN).contains("Profiler timeline"))
        assertTrue(report.markdown(StudioLocale.ES).contains("Línea de tiempo"))
        assertTrue(report.csv().startsWith("frame,totalMs,drawCalls"))
        assertEquals(101, report.csv().lines().count { it.isNotEmpty() })
    }

    @Test
    public fun timelineEmptyConstantAndBuckets() {
        val empty = ProfilerTimeline.analyse(emptyList())
        assertFalse(empty.hasData)
        assertEquals(0.0, empty.forecastMeanMs(), 0.001)
        assertTrue(empty.markdown(StudioLocale.EN).contains("No frames yet"))
        assertTrue(empty.buckets(10).isEmpty())
        val constant = ProfilerTimeline.analyse(samples(60) { 16.0 })
        val trend = constant.trend(TimelineSeries.FRAME_MS)
        assertEquals(0.0, trend.slopePerFrame, 0.0001)
        assertEquals(TrendDirection.STABLE, trend.direction())
        assertEquals(16.0, trend.forecast(30), 0.001)
        val buckets = ProfilerTimeline.analyse(samples(100) { 10.0 }).buckets(10)
        assertEquals(10, buckets.size)
        assertEquals(10, buckets.first().count)
        assertEquals(0, buckets.sumOf { it.overBudgetCount })
    }

    @Test
    public fun timelineWorstMarkersDroppedAndCompare() {
        val data = samples(60) { if (it == 30) 50.0 else 10.0 }
        val report = ProfilerTimeline.analyse(data)
        assertEquals(
            30L,
            report.worstFrames
                .first()
                .sample.frameIndex,
        )
        assertEquals(10.0, report.worstFrames.first().previousMs ?: -1.0, 0.001)
        assertEquals("render", report.worstFrames.first().dominantScope)
        assertEquals(1, report.markers.size)
        // 50 ms at 60 Hz drops two refresh equivalents.
        assertEquals(2, report.droppedFrameEquivalents(60.0))
        assertTrue(report.pacingSpreadMs >= 0.0)
        assertTrue(report.scopeMarkers("render", 20.0).isNotEmpty())
        val comparison =
            ProfilerTimeline.compare(samples(30) { 20.0 }, samples(30) { 10.0 })
        assertEquals(-10.0, comparison.meanDeltaMs, 0.001)
        assertTrue(comparison.isImprovement(20.0))
        val window = ProfilerTimeline.window(data, 10, 19)
        assertEquals(10, window.size)
    }

    @Test
    public fun timelineSelectionScopeTrendAndRuns() {
        val data =
            samples(60) { index ->
                when {
                    index in 10..14 -> 30.0
                    index in 40..41 -> 25.0
                    else -> 10.0
                }
            }
        val report = ProfilerTimeline.analyse(data)
        assertEquals(5, report.longestOverBudgetRun)
        assertTrue(report.withinBudgetPercent in 85.0..90.0)
        val selection = report.selectionStats(10, 14)
        assertEquals(5, selection.count)
        assertEquals(30.0, selection.meanMs, 0.001)
        val renderTrend = report.scopeTrend("render")
        assertEquals(60, renderTrend.count)
        assertTrue(renderTrend.meanValue > 0.0)
        val missing = report.scopeTrend("does-not-exist")
        assertEquals(0.0, missing.meanValue, 0.001)
    }

    // ----- studio quality audit -----

    @Test
    public fun qualityContrastD2IdentityAndLevels() {
        val report = StudioQualityAudit.audit()
        val d2 = report.themes.first { it.spec.id == StudioThemeId.D2_MONO }
        assertTrue(d2.isD2Identity)
        assertTrue(d2.pairs.isNotEmpty())
        val primary = d2.pairs.first { it.pairName == "textPrimary/panel" }
        assertTrue(primary.ratio > 15.0, "white on near-black, was ${primary.ratio}")
        assertEquals(ContrastLevel.AAA, primary.level)
        assertEquals(ContrastLevel.FAIL, ContrastLevel.of(2.0))
        assertEquals(ContrastLevel.AA_LARGE, ContrastLevel.of(3.5))
        assertEquals(ContrastLevel.AA, ContrastLevel.of(5.0))
        assertEquals(
            21.0,
            StudioQualityAudit.contrastRatio(0xFFFFFFFF.toInt(), 0xFF000000.toInt()),
            0.1,
        )
        assertTrue(report.score in 0..100)
        assertTrue(report.markdown(StudioLocale.ES).contains("Calidad de Studio"))
        assertTrue(report.json().contains("\"i18nKeys\""))
    }

    @Test
    public fun qualityFocusOrderTrapsAndTargets() {
        val clean = StudioQualityAudit.auditFocus(StudioQualityAudit.defaultChromeFocusNodes(StudioLocale.EN))
        assertTrue(clean.order.isNotEmpty())
        assertEquals("menu.file", clean.order.first())
        assertTrue(clean.traps.isEmpty())
        assertTrue(clean.blankLabels.isEmpty())
        val trapped =
            StudioQualityAudit.auditFocus(
                listOf(
                    FocusNode("a", "A", 0f, 0f, 48f, 48f, nextId = "b"),
                    FocusNode("b", "B", 48f, 0f, 48f, 48f, nextId = "a"),
                    FocusNode("tiny", "", 96f, 0f, 12f, 12f),
                    FocusNode("tiny", "dup", 120f, 0f, 48f, 48f),
                ),
            )
        assertTrue(trapped.traps.isNotEmpty())
        assertTrue("tiny" in trapped.smallTargets)
        assertTrue("tiny" in trapped.blankLabels)
        assertTrue("tiny" in trapped.duplicateIds)
        assertFalse(trapped.passes)
    }

    @Test
    public fun qualityI18nParityPlaceholdersAndPseudo() {
        val i18n = StudioQualityAudit.auditI18n()
        assertTrue(i18n.keyCount > 300, "wave-9 keys included, was ${i18n.keyCount}")
        assertTrue(i18n.missingInEs.isEmpty(), "missing ES: ${i18n.missingInEs}")
        assertTrue(i18n.missingInEn.isEmpty(), "missing EN: ${i18n.missingInEn}")
        assertTrue(
            i18n.placeholderIssues.isEmpty(),
            "placeholder mismatches: ${i18n.placeholderIssues}",
        )
        assertTrue(i18n.pluralIssues.isEmpty())
        assertEquals(100.0, i18n.coveragePercent, 0.001)
        assertTrue(i18n.a11yKeyCount >= 10)
        assertTrue(i18n.meanExpansionRatio in 0.7..1.6)
        assertEquals(
            listOf("count", "total"),
            StudioQualityAudit.placeholders("{count} of {total}"),
        )
        val pseudo = StudioQualityAudit.pseudoLocalize("Build {count}")
        assertTrue(pseudo.contains("{count}"))
        assertTrue(pseudo.length > "Build {count}".length)
        assertTrue(StudioQualityAudit.pseudoExpansionRatio("Hierarchy panel") > 1.2)
        val labels =
            StudioQualityAudit.auditPanelLabels(
                listOf("buildReadiness", "assetPipeline", "visualDebugger"),
            )
        assertTrue(labels.all { it.hasTitle })
        assertTrue(labels.all { it.titlesDiffer })
        assertTrue(StudioQualityAudit.expansionOutliers(3.0).isEmpty())
        // Wave-9 panel titles resolve in both languages.
        for (panel in listOf(
            "buildReadiness",
            "assetPipeline",
            "visualDebugger",
            "profilerTimeline",
            "studioQuality",
        )) {
            assertFalse(StudioStrings.panelTitle(StudioLocale.EN, panel).startsWith("panel."))
            assertFalse(StudioStrings.panelTitle(StudioLocale.ES, panel).startsWith("panel."))
        }
    }
}
