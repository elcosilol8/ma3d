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
 * Wave-8 Studio depth: session diagnostics, global search, deep
 * profiler analysis, asset insights, visual round-trip/sync and the
 * command catalogue. Everything is measured from live models built in
 * the test; empty inputs must report honest empty states.
 */
@Suppress("TooManyFunctions") // one test class per wave, grouped by surface
public class StudioWave8Test {
    // ----- session diagnostics -----

    private fun sessionWithTree(): EditorSession {
        val session = EditorSession("Game", dev.ma3d.core.Scene("Level"))
        val player = session.addNode(session.scene.root, "Player", Transform(Vec3(1f, 0f, 0f)))
        session.addNode(player, "Arm", Transform(Vec3(0f, 1f, 0f)))
        session.addNode(session.scene.root, "Crate", Transform(Vec3(4f, 0f, 0f)))
        session.addNode(session.scene.root, "Crate", Transform(Vec3(6f, 0f, 0f)))
        return session
    }

    @Test
    public fun diagnosticsMeasureLiveSession() {
        val session = sessionWithTree()
        val snapshot = SessionDiagnostics.snapshot(session)
        // Root + Player + Arm + 2 crates.
        assertEquals(5, snapshot.nodeCount)
        assertEquals(3, snapshot.leafCount)
        assertEquals(2, snapshot.maxDepth)
        assertEquals(mapOf("Crate" to 2), snapshot.duplicateNames)
        assertEquals(1, snapshot.depthHistogram[0])
        assertEquals(3, snapshot.depthHistogram[1])
        assertEquals(1, snapshot.depthHistogram[2])
        assertNotNull(snapshot.bounds)
        assertEquals(6f, snapshot.bounds!!.max.x, 0.001f)
        assertTrue(snapshot.issues.any { it.code == "node.duplicateName" })
        assertTrue(snapshot.healthScore in 1..100)
        assertEquals("Root/Player", snapshot.largestSubtrees(2)[1].path)
        assertEquals("Root/Player/Arm", snapshot.deepestNodes(1).single().path)
        assertEquals(2, snapshot.searchNodes("crate").size)
        assertEquals("Player", snapshot.searchNodes("play").first().name)
    }

    @Test
    public fun diagnosticsFlagTransformProblems() {
        val session = EditorSession()
        session.addNode(
            session.scene.root,
            "Flat",
            Transform(Vec3.ZERO, scale = Vec3(0f, 1f, 1f)),
        )
        session.addNode(
            session.scene.root,
            "Far",
            Transform(Vec3(50_000f, 0f, 0f)),
        )
        session.addNode(
            session.scene.root,
            "Mirror",
            Transform(Vec3.ZERO, scale = Vec3(-1f, 1f, 1f)),
        )
        val snapshot = SessionDiagnostics.snapshot(session)
        val codes = snapshot.issues.map { it.code }.toSet()
        assertTrue("transform.zeroScale" in codes)
        assertTrue("transform.farFromOrigin" in codes)
        assertTrue("transform.negativeScale" in codes)
        assertEquals(1, snapshot.errorCount)
        // Issue messages localise in both languages.
        val issue = snapshot.issues.first { it.code == "transform.zeroScale" }
        assertTrue(issue.message(StudioLocale.EN).contains("zero scale"))
        assertTrue(issue.message(StudioLocale.ES).contains("escala cero"))
    }

    @Test
    public fun diagnosticsSelectionAndComponents() {
        val session = sessionWithTree()
        val store = EntityComponentStore()
        val player = session.scene.root.findByName("Player")!!
        val crate =
            session.scene.root.children
                .first { it.name == "Crate" }
        store.attach(player, ComponentSchemas.light.defaultData())
        store.attach(crate, ComponentSchemas.light.defaultData())
        store.attach(crate, ComponentSchemas.meshRenderer.defaultData())
        session.selectNodes(listOf(player, crate))
        val snapshot = SessionDiagnostics.snapshot(session, store)
        assertEquals(3, snapshot.totalComponents)
        assertEquals(2, snapshot.componentNodeCount)
        assertEquals(2, snapshot.componentsByName["Light"])
        assertEquals(2, snapshot.selection.count)
        assertEquals(listOf("Light"), snapshot.selection.commonComponentNames)
        assertNotNull(snapshot.selection.centroid)
        assertTrue(snapshot.selection.spread > 0f)
    }

    @Test
    public fun diagnosticsDiffNamesChanges() {
        val session = sessionWithTree()
        val before = SessionDiagnostics.snapshot(session)
        val added = session.addNode(session.scene.root, "Barrel", Transform(Vec3(2f, 0f, 0f)))
        val crate =
            session.scene.root.children
                .first { it.name == "Crate" }
        session.moveNode(crate, Vec3(0f, 3f, 0f))
        session.deleteNode(added)
        session.addNode(session.scene.root, "Lamp")
        val after = SessionDiagnostics.snapshot(session)
        val diff = SessionDiagnostics.diff(before, after)
        assertEquals(listOf("Root/Lamp"), diff.addedPaths)
        assertTrue(diff.removedPaths.isEmpty())
        assertTrue(diff.changed.any { it.path == "Root/Crate" && it.movedBy > 2.9f })
        assertEquals(1, diff.nodeDelta)
        assertTrue(diff.summary(StudioLocale.ES).contains("agregados"))
        assertTrue(SessionDiagnostics.diff(after, after).isEmpty)
    }

    @Test
    public fun diagnosticsReportAndJson() {
        val snapshot = SessionDiagnostics.snapshot(sessionWithTree())
        val reportEn = SessionDiagnostics.report(snapshot, StudioLocale.EN)
        val reportEs = SessionDiagnostics.report(snapshot, StudioLocale.ES)
        assertTrue(reportEn.contains("Session diagnostics"))
        assertTrue(reportEs.contains("Diagnóstico de sesión"))
        val json = SessionDiagnostics.toJson(snapshot)
        assertTrue(json.contains("\"nodes\":5"))
        assertTrue(json.contains("\"health\":${snapshot.healthScore}"))
    }

    @Test
    public fun diagnosticsEmptySceneIsHonest() {
        val snapshot = SessionDiagnostics.snapshot(EditorSession())
        assertEquals(1, snapshot.nodeCount) // the root alone
        assertEquals(0, snapshot.totalComponents)
        assertTrue(snapshot.scripts.isEmpty())
        assertEquals(0, snapshot.selection.count)
        assertNull(snapshot.selection.centroid)
    }

    // ----- global search -----

    @Test
    public fun searchFindsAcrossLiveModels() {
        val session = sessionWithTree()
        session.openScript("scripts/player.rot", "fun onStart() {}")
        val assets =
            AssetStudioSession(
                listOf(
                    SourceAsset("assets/models/crate.ma3dmesh", AssetKind.MESH, "h1", 100),
                    SourceAsset("assets/textures/ground.png", AssetKind.TEXTURE, "h2", 200),
                ),
            )
        val index =
            StudioSearchIndex.fromSession(
                session = session,
                assets = assets,
                visualGraph = VisualTemplates.demoGraph(),
                panelIds = listOf("diagnostics", "search"),
                locale = StudioLocale.ES,
            )
        assertTrue(index.size > 10)
        val crateHits = index.search("crate")
        assertTrue(crateHits.any { it.kind == SearchKind.NODE })
        assertTrue(crateHits.any { it.kind == SearchKind.ASSET })
        // Accent folding: the Spanish panel title is findable unaccented.
        assertTrue(index.search("diagnostico").any { it.kind == SearchKind.PANEL })
        assertTrue(index.search("player.rot").any { it.kind == SearchKind.SCRIPT })
        // Kind filter narrows without breaking ranking.
        val onlyAssets = index.search("crate", SearchOptions(kinds = setOf(SearchKind.ASSET)))
        assertTrue(onlyAssets.all { it.kind == SearchKind.ASSET })
        // Multi-token: every token must match.
        assertTrue(index.search("crate zzz").isEmpty())
        // Grouped view keeps kind priority order.
        val grouped = index.searchGrouped("crate")
        assertEquals(SearchKind.NODE, grouped.first().first)
    }

    @Test
    public fun searchRankingAndRecents() {
        val index =
            StudioSearchIndex(
                listOf(
                    SearchDocument(SearchKind.NODE, "Root/CrateRed", "CrateRed"),
                    SearchDocument(SearchKind.NODE, "Root/Crate", "Crate"),
                    SearchDocument(SearchKind.ASSET, "a/crate.png", "crate.png"),
                ),
            )
        val hits = index.search("crate")
        assertEquals("Crate", hits.first().title) // exact beats prefix
        val empty = index.search("", SearchOptions(recentTargetIds = listOf("a/crate.png")))
        assertEquals("a/crate.png", empty.first().document.targetId)
        assertEquals("jerarquia", StudioSearchIndex.fold("Jerarquía"))
        assertTrue(StudioSearchIndex.isSubsequence("crt", "crate"))
        assertFalse(StudioSearchIndex.isSubsequence("ctz", "crate"))
    }

    @Test
    public fun searchModelAndHistory() {
        val model = StudioSearchModel()
        model.rebuild(
            StudioSearchIndex(
                listOf(
                    SearchDocument(SearchKind.NODE, "Root/Player", "Player"),
                    SearchDocument(SearchKind.NODE, "Root/Plank", "Plank"),
                ),
            ),
        )
        model.setQuery("pla")
        assertEquals(2, model.hits().size)
        model.navigator.moveDown()
        val confirmed = model.confirm()
        assertNotNull(confirmed)
        assertEquals(listOf("pla"), model.history.recentQueries())
        assertEquals(1, model.history.recentTargets().size)
        val encoded = model.history.encode()
        val restored = SearchHistory()
        restored.decode(encoded)
        assertEquals(model.history.recentQueries(), restored.recentQueries())
        assertEquals(model.history.recentTargets(), restored.recentTargets())
        model.handleKey(PaletteKey.ESCAPE)
        assertEquals("", model.query)
        assertNull(model.kindFilter)
    }

    // ----- deep profiler -----

    private fun frame(
        index: Long,
        totalMs: Double,
        renderMs: Double = totalMs * 0.6,
        drawCalls: Int = 100,
    ): FrameSample =
        FrameSample(
            frameIndex = index,
            totalMs = totalMs,
            scopes = mapOf("render" to renderMs, "update" to totalMs * 0.3),
            drawCalls = drawCalls,
            triangles = 50_000,
            memoryMb = 200.0 + index,
            gcMs = if (index % 10L == 0L) 1.0 else 0.0,
        )

    @Test
    public fun profilerDeepEmptyIsHonest() {
        val report = ProfilerDeep.analyse(LiveProfiler())
        assertFalse(report.hasData)
        assertEquals(FrameStability.NO_DATA, report.stability)
        assertTrue(report.histogram.isEmpty())
        assertNull(report.splitHalf)
        val text = ProfilerDeep.report(report, StudioLocale.ES)
        assertTrue(text.contains("Todavía no hay frames"))
    }

    @Test
    public fun profilerDeepAnalysesRealWindow() {
        val profiler = LiveProfiler(budgetMs = 16.7)
        // 40 stable frames, then a 5-frame over-budget streak.
        for (i in 0 until 40) profiler.record(frame(i.toLong(), 10.0, drawCalls = 100 + i))
        for (i in 40 until 45) profiler.record(frame(i.toLong(), 25.0, drawCalls = 400))
        val report = ProfilerDeep.analyse(profiler)
        assertTrue(report.hasData)
        assertEquals(45, report.frameCount)
        assertEquals(5, report.longestStreak)
        assertEquals(1, report.streaks.size)
        assertEquals("render", report.hottestScope?.scope)
        assertTrue(report.histogram.any { it.overBudget && it.count == 5 })
        assertTrue(report.suggestedBudgetMs >= report.stats.p95Ms)
        // Draw calls jump with the slow frames: strong correlation.
        val drawCalls = report.correlations.first { it.seriesName == "drawCalls" }
        assertNotNull(drawCalls.coefficient)
        assertTrue(drawCalls.coefficient!! > 0.7)
        assertEquals("profilerDeep.corrStrong", drawCalls.strengthKey)
        // Triangles are constant: correlation undefined, not fake zero.
        val triangles = report.correlations.first { it.seriesName == "triangles" }
        assertNull(triangles.coefficient)
        assertTrue(report.memoryDeltaMb > 0)
        assertTrue(report.gcFrameCount > 0)
        val text = ProfilerDeep.report(report, StudioLocale.EN)
        assertTrue(text.contains("Profiler deep report"))
        assertTrue(text.contains("render"))
    }

    @Test
    public fun profilerDeepSplitHalfRegression() {
        val samples =
            (0 until 20).map { frame(it.toLong(), 8.0) } +
                (20 until 40).map { frame(it.toLong(), 14.0) }
        val report = ProfilerDeep.analyse(samples, 16.7)
        val split = report.splitHalf
        assertNotNull(split)
        assertTrue(split.isRegression)
        assertTrue(split.meanDeltaPercent > 50.0)
        assertTrue(split.regressions.any { it.scope == "render" })
        // Too few frames: no verdict instead of a guess.
        assertNull(ProfilerDeep.splitHalf(samples.take(6)))
    }

    @Test
    public fun profilerDeepStabilityAndDownsample() {
        val locked = ProfilerDeep.analyse((0 until 30).map { frame(it.toLong(), 10.0) }, 16.7)
        assertEquals(FrameStability.LOCKED, locked.stability)
        val over = ProfilerDeep.analyse((0 until 30).map { frame(it.toLong(), 30.0) }, 16.7)
        assertEquals(FrameStability.OVER_BUDGET, over.stability)
        val peaks = ProfilerDeep.downsamplePeaks(listOf(1.0, 9.0, 2.0, 3.0, 8.0, 1.0), 3)
        assertEquals(listOf(9.0, 3.0, 8.0), peaks) // peaks survive
        assertEquals(1.0, ProfilerDeep.pearson(listOf(1.0, 2.0, 3.0), listOf(2.0, 4.0, 6.0))!!, 0.001)
        assertNull(ProfilerDeep.pearson(listOf(1.0, 1.0), listOf(1.0, 2.0)))
    }

    // ----- asset insights -----

    private fun assetSet(): List<SourceAsset> =
        listOf(
            SourceAsset(
                "assets/scenes/main.ma3dscene",
                AssetKind.SCENE,
                "scene",
                1_000,
                dependencies = listOf("assets/models/crate.ma3dmesh", "assets/missing.png"),
            ),
            SourceAsset(
                "assets/models/crate.ma3dmesh",
                AssetKind.MESH,
                "crate",
                5_000,
                dependencies = listOf("assets/textures/wood.png"),
            ),
            SourceAsset("assets/textures/wood.png", AssetKind.TEXTURE, "wood", 2_000),
            SourceAsset("assets/textures/wood-copy.png", AssetKind.TEXTURE, "wood", 2_000),
            SourceAsset("assets/textures/orphan.png", AssetKind.TEXTURE, "orphan", 500),
            SourceAsset("assets/scripts/player.rot", AssetKind.SCRIPT, "script", 300),
        )

    @Test
    public fun assetInsightsMeasureSet() {
        val report = AssetInsights.analyse(assetSet())
        assertEquals(6, report.totalAssets)
        assertEquals(10_800, report.totalBytes)
        assertEquals(1, report.broken.size)
        assertEquals("assets/scenes/main.ma3dscene", report.broken.single().path)
        assertEquals(1, report.duplicates.size)
        assertEquals(2_000, report.wastedDuplicateBytes)
        // Orphans: unreferenced textures; scene/script are entry points.
        val orphanPaths = report.orphans.map { it.path }
        assertTrue("assets/textures/orphan.png" in orphanPaths)
        assertTrue("assets/scripts/player.rot" !in orphanPaths)
        assertTrue("assets/scenes/main.ma3dscene" !in orphanPaths)
        assertEquals(2, report.maxDependencyDepth)
        assertEquals("assets/models/crate.ma3dmesh", report.largest.first().path)
        assertTrue(report.byKind.first().group == "MESH")
        assertTrue(report.issues.any { it.code == "asset.broken" })
        assertTrue(report.healthScore < 100)
        val text = AssetInsights.report(report, StudioLocale.ES)
        assertTrue(text.contains("Recursos en detalle"))
    }

    @Test
    public fun assetReimportOrderIsDependenciesFirst() {
        val dirtyWood =
            assetSet().map { asset ->
                if (asset.path == "assets/textures/wood.png") {
                    asset.copy(lastImportedFingerprint = "stale")
                } else {
                    // Mark everything else clean.
                    asset.copy(lastImportedFingerprint = asset.currentFingerprint())
                }
            }
        val order = AssetInsights.reimportOrder(dirtyWood)
        // Wood first, then the mesh that uses it, then the scene.
        assertEquals(
            listOf(
                "assets/textures/wood.png",
                "assets/models/crate.ma3dmesh",
                "assets/scenes/main.ma3dscene",
            ),
            order,
        )
    }

    @Test
    public fun assetRenameImpactAndBytes() {
        val impact =
            AssetInsights.renameImpact(
                assetSet(),
                "assets/textures/wood.png",
                "assets/textures/oak.png",
            )
        assertTrue(impact.isSafe)
        assertTrue(impact.breaksReferences)
        assertEquals(2, impact.dependentPaths.size)
        val colliding =
            AssetInsights.renameImpact(
                assetSet(),
                "assets/textures/wood.png",
                "assets/textures/orphan.png",
            )
        assertFalse(colliding.isSafe)
        assertTrue("exists" in colliding.problems)
        assertEquals("512 B", AssetInsights.formatBytes(512))
        assertEquals("2.0 KB", AssetInsights.formatBytes(2048))
        assertTrue(AssetInsights.analyse(emptyList()).issues.isEmpty())
    }

    // ----- visual round trip / sync -----

    @Test
    public fun roundTripExactForAllTemplates() {
        for (template in VisualTemplates.all()) {
            val result = VisualRoundTrip.verify(template.graph)
            assertTrue(
                result.isExact,
                "template ${template.id}: ${result.error} diff=${result.diff}",
            )
            assertEquals(result.generatedText, result.regeneratedText)
        }
    }

    @Test
    public fun graphDiffAndFingerprint() {
        val graph = VisualTemplates.demoGraph()
        val fingerprint = VisualRoundTrip.fingerprint(graph)
        // Layout moves do not change the semantic fingerprint.
        val moved = graph.movedNode(graph.nodes.first().id, 999f, 999f)
        assertEquals(fingerprint, VisualRoundTrip.fingerprint(moved))
        val diff = VisualRoundTrip.diff(graph, moved)
        assertEquals(1, diff.changedNodes.size)
        assertTrue(diff.changedNodes.single().movedBy > 100f)
        // Removing a node shows up with its links.
        val victim = graph.nodes.last()
        val removed = VisualRoundTrip.diff(graph, graph.withoutNode(victim.id))
        assertEquals(listOf(victim.id), removed.removedNodeIds)
        assertTrue(VisualRoundTrip.diff(graph, graph).isEmpty)
    }

    @Test
    public fun visualMetricsAndRenameVariable() {
        val graph = VisualTemplates.scoreLoop().graph
        val metrics = VisualRoundTrip.metrics(graph)
        assertTrue(metrics.nodeCount > 0)
        assertTrue(metrics.cyclomaticComplexity >= 2)
        assertTrue(metrics.maxExecDepth >= 2)
        val variable = metrics.variablesDeclared.firstOrNull()
        assertNotNull(variable)
        val (renamed, touched) = VisualRoundTrip.renameVariable(graph, variable, "renamedVar")
        assertTrue(touched.isNotEmpty())
        assertTrue(
            VisualRoundTrip.metrics(renamed).variablesDeclared.contains("renamedVar"),
        )
        // Colliding rename is refused, graph untouched.
        val (refused, refusedTouched) =
            VisualRoundTrip.renameVariable(graph, variable, variable)
        assertTrue(refusedTouched.isEmpty())
        assertEquals(graph.nodes.size, refused.nodes.size)
    }

    @Test
    public fun visualSyncConflictFlow() {
        val graph = VisualTemplates.demoGraph()
        val sync = VisualSyncSession(graph)
        assertEquals(VisualSyncState.IN_SYNC, sync.state)
        assertTrue(sync.text.contains("fun "))
        // Graph edit only -> GRAPH_DIRTY, sync regenerates.
        val edited = graph.movedNode(graph.nodes.first().id, 10f, 10f)
        // Layout-only move keeps fingerprint: use a param edit instead.
        val paramNode = graph.nodes.first { it.params.isNotEmpty() }
        val paramEdited =
            graph.withNode(
                paramNode.copy(params = paramNode.params + ("name" to "onRenamed")),
            )
        sync.editGraph(paramEdited)
        assertEquals(VisualSyncState.GRAPH_DIRTY, sync.state)
        assertTrue(sync.syncFromGraph())
        assertEquals(VisualSyncState.IN_SYNC, sync.state)
        assertTrue(sync.text.contains("onRenamed"))
        // Text edit only -> TEXT_DIRTY; invalid text keeps the graph.
        sync.editText("this is not rotlang")
        assertEquals(VisualSyncState.TEXT_DIRTY, sync.state)
        assertFalse(sync.syncFromText())
        assertEquals(VisualSyncState.TEXT_INVALID, sync.state)
        assertNotNull(sync.lastError)
        // Both sides edited -> CONFLICT, explicit resolution required.
        val sync2 = VisualSyncSession(graph)
        sync2.editText(sync2.text.replace("onStart", "onBegin"))
        sync2.editGraph(paramEdited)
        assertEquals(VisualSyncState.CONFLICT, sync2.state)
        assertFalse(sync2.syncFromGraph())
        assertFalse(sync2.syncFromText())
        assertTrue(sync2.resolveKeepingGraph())
        assertEquals(VisualSyncState.IN_SYNC, sync2.state)
        assertTrue(sync2.statusLine(StudioLocale.ES).contains("sync"))
        assertEquals(edited.nodes.size, graph.nodes.size)
    }

    @Test
    public fun verifyTextDetectsNonCanonical() {
        val graph = VisualTemplates.demoGraph()
        val generated = VisualScriptCodegen.generate(graph)
        val canonical = VisualRoundTrip.verifyText(generated, graph.name)
        assertTrue(canonical.isCanonical)
        val tweaked = generated.replaceFirst("fun ", "fun  ")
        val drift = VisualRoundTrip.verifyText(tweaked, graph.name)
        // Either it still parses with a differing line, or it errors;
        // it must never claim canonical.
        assertFalse(drift.isCanonical)
    }

    // ----- command catalogue -----

    @Test
    public fun catalogAvailabilityReasons() {
        val catalog = CommandCatalog()
        val empty = PaletteContext()
        val delete = catalog.command("studio:deleteSelection")!!
        assertEquals(CommandBlocker.NO_SELECTION, delete.blocker(empty))
        assertFalse(delete.isAvailable(empty))
        val ready = PaletteContext(hasSelection = true, selectionCount = 1)
        assertTrue(delete.isAvailable(ready))
        val play = catalog.command("studio:play")!!
        assertEquals(
            CommandBlocker.ALREADY_PLAYING,
            play.blocker(PaletteContext(isPlaying = true)),
        )
        val export = catalog.command("studio:exportProfiler")!!
        assertEquals(CommandBlocker.NO_PROFILER_FRAMES, export.blocker(empty))
        assertTrue(export.isAvailable(PaletteContext(profilerFrameCount = 12)))
        // Blocker messages localise.
        assertTrue(
            StudioStrings
                .text(StudioLocale.ES, CommandBlocker.NO_SELECTION.messageKey)
                .contains("Seleccioná"),
        )
    }

    @Test
    public fun catalogBilingualSearch() {
        val catalog = CommandCatalog()
        val context = PaletteContext(isSceneDirty = true, canUndo = true)
        // Spanish query finds Save in the English locale and vice versa.
        val guardar = catalog.search("guardar", StudioLocale.EN, context)
        assertTrue(guardar.any { it.command.id == "studio:saveScene" })
        val undoEs = catalog.search("deshacer", StudioLocale.ES, context)
        assertEquals("studio:undo", undoEs.first().command.id)
        val playEs = catalog.search("reproducir", StudioLocale.ES, context)
        assertTrue(playEs.any { it.command.id == "studio:play" })
        // Unavailable commands are demoted but visible with their reason.
        val deleteHits = catalog.search("delete", StudioLocale.EN, PaletteContext())
        val deleteHit = deleteHits.first { it.command.id == "studio:deleteSelection" }
        assertFalse(deleteHit.isAvailable)
        assertTrue(deleteHit.blockerMessage(StudioLocale.EN).contains("Select"))
        val availableOnly =
            catalog.search("delete", StudioLocale.EN, PaletteContext(), includeUnavailable = false)
        assertTrue(availableOnly.none { it.command.id == "studio:deleteSelection" })
    }

    @Test
    public fun usageFrecencyPinsAndPersistence() {
        var now = 1_000_000L
        val tracker = CommandUsageTracker(clockMs = { now }, halfLifeMs = 10_000)
        repeat(5) { tracker.record("studio:play") }
        now += 1_000
        tracker.record("studio:undo")
        assertTrue(tracker.frecency("studio:play") > tracker.frecency("studio:undo"))
        // After many half-lives the old favourite decays away.
        now += 200_000
        tracker.record("studio:undo")
        assertTrue(tracker.frecency("studio:undo") > tracker.frecency("studio:play"))
        tracker.togglePin("studio:diagnostics")
        assertEquals("studio:diagnostics", tracker.rankedIds().first())
        val encoded = tracker.encode()
        val restored = CommandUsageTracker(clockMs = { now })
        restored.decode(encoded)
        assertTrue(restored.isPinned("studio:diagnostics"))
        assertEquals(5, restored.usageOf("studio:play")?.count)
    }

    @Test
    public fun paletteContextMeasuresSession() {
        val session = sessionWithTree()
        val profiler = LiveProfiler()
        profiler.record(frame(0, 10.0))
        val context =
            PaletteContext.fromSession(
                session = session,
                profiler = profiler,
                visualGraph = VisualTemplates.demoGraph(),
            )
        assertTrue(context.hasSelection) // addNode selects
        assertEquals(1, context.profilerFrameCount)
        assertFalse(context.isPlaying)
    }

    // ----- report bundle -----

    @Test
    public fun reportBundleAggregatesSurfaces() {
        val diagnostics = SessionDiagnostics.snapshot(sessionWithTree())
        val assets = AssetInsights.analyse(assetSet())
        val visual = VisualRoundTrip.metrics(VisualTemplates.demoGraph())
        val bundle =
            StudioReportBundle.build(
                diagnostics,
                ProfilerDeepReport.EMPTY,
                assets,
                visual,
                StudioLocale.EN,
            )
        // Empty profiler is excluded, not scored zero.
        val profilerSurface = bundle.surfaces.first { it.surfaceKey == "panel.profilerDeep" }
        assertNull(profilerSurface.healthScore)
        assertTrue(bundle.overallHealth in 1..100)
        assertTrue(bundle.issues.isNotEmpty())
        assertEquals(
            bundle.issues.sortedBy { it.severity.ordinal }.map { it.code },
            bundle.issues.map { it.code },
        )
        // Broken assets are the top recommendation.
        assertEquals(
            "bundle.rec.fixBrokenAssets",
            bundle.recommendations.first().messageKey,
        )
        assertTrue(
            bundle.recommendations.any { it.messageKey == "bundle.rec.recordProfiler" },
        )
        val markdown = StudioReportBundle.markdown(bundle, StudioLocale.ES)
        assertTrue(markdown.contains("Reporte de Studio"))
        assertTrue(markdown.contains("Recomendaciones"))
        val json = StudioReportBundle.toJson(bundle)
        assertTrue(json.contains("\"health\":${bundle.overallHealth}"))
        assertTrue(json.contains("\"health\":null"))
    }

    @Test
    public fun reportBundleProfilerHealth() {
        val profiler = LiveProfiler(budgetMs = 16.7)
        for (i in 0 until 30) profiler.record(frame(i.toLong(), 10.0))
        val healthy = ProfilerDeep.analyse(profiler)
        assertEquals(100, StudioReportBundle.profilerHealth(healthy))
        val slow = LiveProfiler(budgetMs = 16.7)
        for (i in 0 until 30) slow.record(frame(i.toLong(), 40.0))
        val unhealthy = ProfilerDeep.analyse(slow)
        val health = StudioReportBundle.profilerHealth(unhealthy)
        assertNotNull(health)
        assertTrue(health < 50)
        assertNull(StudioReportBundle.profilerHealth(ProfilerDeepReport.EMPTY))
    }

    // ----- strings parity / layouts -----

    @Test
    public fun wave8StringsHaveEnEsParity() {
        assertEquals(StudioStrings.keysFor(StudioLocale.EN), StudioStrings.keysFor(StudioLocale.ES))
        for (panelId in listOf("diagnostics", "search", "profilerDeep", "assetInsights", "visualSync")) {
            assertFalse(StudioStrings.panelTitle(StudioLocale.EN, panelId).startsWith("panel."))
            assertFalse(StudioStrings.panelTitle(StudioLocale.ES, panelId).startsWith("panel."))
        }
        // Every catalogue title/category key resolves in both locales.
        for (command in CommandCatalog.builtInCommands()) {
            for (locale in StudioLocale.entries) {
                assertFalse(command.title(locale).contains("."), command.id)
                assertFalse(command.category(locale).contains("."), command.id)
            }
        }
    }

    @Test
    public fun layoutsIncludeWave8Panels() {
        assertTrue("profilerDeep" in LayoutPresets.profiling.visiblePanels)
        assertTrue("diagnostics" in LayoutPresets.levelDesign.visiblePanels)
        assertTrue("assetInsights" in LayoutPresets.levelDesign.visiblePanels)
        assertTrue("visualSync" in LayoutPresets.visualScript.visiblePanels)
    }
}
