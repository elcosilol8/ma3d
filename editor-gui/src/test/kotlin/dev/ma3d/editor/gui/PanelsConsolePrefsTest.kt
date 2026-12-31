package dev.ma3d.editor.gui

import dev.ma3d.editor.ProjectEntry
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class PanelsConsolePrefsTest {
    // ----- frame profiler -----

    @Test
    public fun frameProfilerBudgetsAndHitches() {
        val profiler = FrameProfilerModel()
        repeat(90) { profiler.recordFrame(10.0, mapOf("render" to 5.0, "physics" to 2.0)) }
        repeat(10) { profiler.recordFrame(30.0, mapOf("render" to 18.0, "physics" to 6.0)) }
        val frame = profiler.frameSummary()
        assertEquals(100, frame.count)
        assertEquals(12.0, frame.meanMillis, 0.001)
        assertEquals(10, profiler.hitchCount())
        assertEquals(0.1, profiler.hitchRate(), 0.001)
        assertEquals(30.0, profiler.worstFrames(1).single(), 0.001)
        val render = profiler.reports().first { it.scope == "render" }
        assertEquals(8.0, render.budgetMillis, 0.001)
        assertTrue(render.headroomMillis > 0.0)
        assertTrue(profiler.unaccountedMillis() > 0.0)
        assertTrue(profiler.reportText().contains("hitches 10/100"))
        assertTrue(profiler.reportCsv().startsWith("scope,samples"))
        assertEquals(100, profiler.sparkline("frame", maxPoints = 200).size)
        profiler.setTargetFps(120.0)
        assertEquals(1000.0 / 120.0, profiler.frameBudgetMillis(), 0.001)
        // At 120 Hz budget almost every frame is a hitch.
        assertTrue(profiler.hitchCount() > 90)
    }

    // ----- asset browser -----

    private fun browser(): AssetBrowserModel =
        AssetBrowserModel(
            listOf(
                ProjectEntry("assets/textures/ground_albedo.png", "texture", 2_000_000),
                ProjectEntry("assets/textures/ground_normal.png", "texture", 1_500_000),
                ProjectEntry("assets/models/crate.ma3dmesh", "mesh", 18_000),
                ProjectEntry("assets/models/barrel.obj", "mesh", 21_000),
                ProjectEntry("scripts/player_controller.rot", "script", 8_000),
                ProjectEntry("scenes/demo_level.ma3dscene", "scene", 48_000),
                ProjectEntry("materials/ground.ma3dmat", "material", 3_000),
                ProjectEntry("misc/readme.xyz", "other", 100),
            ),
        )

    @Test
    public fun assetKindInference() {
        assertEquals(AssetKind.TEXTURE, AssetKind.forPath("a/b.png"))
        assertEquals(AssetKind.MESH, AssetKind.forPath("a/b.glb"))
        assertEquals(AssetKind.SCRIPT, AssetKind.forPath("a/b.rot"))
        assertEquals(AssetKind.OTHER, AssetKind.forPath("a/b.xyz"))
        assertEquals(AssetKind.MESH, AssetKind.forName("mesh"))
        assertNull(AssetKind.forName("nonsense"))
    }

    @Test
    public fun fuzzySearchRanks() {
        val browser = browser()
        browser.setQuery("grndalb")
        val visible = browser.visible()
        assertTrue(visible.isNotEmpty())
        assertEquals("ground_albedo.png", visible.first().fileName)
        browser.setQuery("crate")
        assertEquals("crate.ma3dmesh", browser.visible().first().fileName)
        browser.setQuery("zzzznope")
        assertTrue(browser.visible().isEmpty())
        assertTrue(AssetBrowserModel.fuzzyScore("grnd", "ground.png") > 0)
        assertEquals(0, AssetBrowserModel.fuzzyScore("xyz", "ground.png"))
    }

    @Test
    public fun facetsFiltersFavouritesRecents() {
        val browser = browser()
        val facets = browser.facets()
        assertEquals(2, facets.first { it.kind == AssetKind.TEXTURE }.count)
        assertEquals(2, facets.first { it.kind == AssetKind.MESH }.count)
        browser.setKindFilter(AssetKind.TEXTURE)
        assertEquals(2, browser.visible().size)
        browser.setKindFilter(null)
        browser.toggleFavourite("assets/models/crate.ma3dmesh")
        browser.setFavouritesOnly(true)
        assertEquals(1, browser.visible().size)
        browser.setFavouritesOnly(false)
        browser.select("assets/models/crate.ma3dmesh")
        browser.select("assets/models/barrel.obj", additive = true)
        assertEquals(2, browser.selectedPaths().size)
        assertEquals(39_000L, browser.selectedBytes())
        assertEquals("assets/models/barrel.obj", browser.recentPaths().first())
        browser.setFolder("assets")
        assertEquals(listOf("assets"), browser.breadcrumbs())
        assertEquals(listOf("models", "textures"), browser.subfolders())
        assertTrue(browser.visible().all { it.path.startsWith("assets/") })
    }

    @Test
    public fun assetSortModes() {
        val browser = browser()
        browser.setSort(AssetSort.SIZE_DESCENDING)
        assertEquals("ground_albedo.png", browser.visible().first().fileName)
        browser.setSort(AssetSort.NAME)
        assertEquals("assets/models/barrel.obj", browser.visible().first().path)
    }

    // ----- console language -----

    @Test
    public fun commandLineParserQuoting() {
        val parsed = CommandLineParser.parse("""select "Player Rig" extra""")
        assertNotNull(parsed)
        assertEquals("select", parsed.verb)
        assertEquals(listOf("Player Rig", "extra"), parsed.arguments)
        val escaped = CommandLineParser.parse("""echo a\ b "c\"d"""")
        assertEquals(listOf("a b", "c\"d"), escaped?.arguments)
        assertNull(CommandLineParser.parse("   "))
        assertNull(CommandLineParser.parse("# comment"))
        var threw = false
        try {
            CommandLineParser.parse("""select "unterminated""")
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals("\"a b\"", CommandLineParser.quote("a b"))
        assertEquals("plain", CommandLineParser.quote("plain"))
    }

    @Test
    public fun registryAliasesAndSuggestions() {
        val registry = buildConsoleRegistry()
        assertTrue(registry.size > 30)
        assertEquals("select", registry.canonicalName("sel"))
        assertEquals("delete", registry.canonicalName("del"))
        assertNull(registry.find("frobnicate"))
        assertEquals("select", registry.suggest("selet"))
        assertTrue(registry.helpFor("selet").contains("Did you mean"))
        assertTrue(registry.helpFor("select").contains("select <name|pattern>"))
        assertTrue(registry.completeVerb("sel").contains("select"))
    }

    @Test
    public fun consoleHistoryNavigation() {
        val history = ConsoleHistory(capacity = 3)
        history.record("one")
        history.record("two")
        history.record("two")
        history.record("three")
        history.record("four")
        assertEquals(listOf("two", "three", "four"), history.entries())
        assertEquals("four", history.previous("draft"))
        assertEquals("three", history.previous("draft"))
        assertEquals("four", history.next())
        assertEquals("draft", history.next())
        assertNull(history.next())
        assertEquals(listOf("four"), history.search("fou"))
    }

    @Test
    public fun consoleCompletion() {
        val state = EditorGuiState()
        val verbCompletion = state.completeConsole("sel")
        assertTrue(verbCompletion.candidates.contains("select"))
        val argumentCompletion = state.completeConsole("select Cra")
        assertTrue(
            argumentCompletion.candidates.any { it.startsWith("Crate") },
            "${argumentCompletion.candidates}",
        )
        val panelCompletion = state.completeConsole("panel ass")
        assertEquals(listOf("assets"), panelCompletion.candidates)
        assertEquals("panel assets", panelCompletion.completedLine)
    }

    @Test
    public fun consoleCommandsEndToEnd() {
        val state = EditorGuiState()
        state.executeConsoleCommand("select Crate*")
        assertEquals(3, state.selection().size)
        state.executeConsoleCommand("align y min")
        state.executeConsoleCommand("move 1 0 0")
        state.executeConsoleCommand("set renderscale 0.5")
        assertEquals(0.5f, state.preferences.renderScale, 0.001f)
        state.executeConsoleCommand("get renderscale")
        state.executeConsoleCommand("view top")
        assertEquals(89f, state.camera.pitchDegrees, 0.001f)
        state.executeConsoleCommand("camera bookmark 3")
        state.executeConsoleCommand("view front")
        state.executeConsoleCommand("camera recall 3")
        assertEquals(89f, state.camera.pitchDegrees, 0.001f)
        state.executeConsoleCommand("set-save crates")
        state.executeConsoleCommand("select-none")
        assertEquals(0, state.selection().size)
        state.executeConsoleCommand("set-recall crates")
        assertEquals(3, state.selection().size)
        state.executeConsoleCommand("stats")
        state.executeConsoleCommand("assets ground")
        assertEquals("ground", state.assetBrowser.query)
        state.executeConsoleCommand("panel assets")
        assertTrue(state.dock.isVisible(EditorPanel.Assets))
        state.executeConsoleCommand("frobnicate")
        val errors =
            state.console.filter(setOf(LogSeverity.Error), "frobnicate")
        assertTrue(errors.isNotEmpty())
        assertTrue(state.consoleHistory.entries().contains("select Crate*"))
    }

    // ----- preferences / workspace -----

    @Test
    public fun preferencesByKey() {
        val prefs = EditorPreferences()
        val updated = prefs.withKey("targetfps", "120")
        assertNotNull(updated)
        assertEquals(120.0, updated.targetFps, 0.001)
        assertEquals("120.0", updated.valueOf("targetfps"))
        assertNull(prefs.withKey("nonsense", "1"))
        var threw = false
        try {
            prefs.withKey("renderscale", "banana")
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(EditorPreferences.KEYS.sorted(), EditorPreferences.KEYS)
    }

    @Test
    public fun workspaceRoundTrip() {
        val state = EditorGuiState()
        state.togglePanel(EditorPanel.Assets)
        state.applyPreferences(
            state.preferences.copy(renderScale = 0.75f, targetFps = 120.0, snapEnabled = true),
        )
        state.viewportController.bookmarks[2] =
            CameraBookmark(2, OrbitCamera(yawDegrees = 12f), label = "overview")
        state.executeConsoleCommand("nodes")
        val workspace = state.currentWorkspace()
        val text = WorkspaceStore.serialize(workspace)
        val parsed = WorkspaceStore.parse(text)
        assertTrue(parsed.warnings.isEmpty(), "${parsed.warnings}")
        assertEquals(0.75f, parsed.workspace.preferences.renderScale, 0.001f)
        assertEquals(120.0, parsed.workspace.preferences.targetFps, 0.001)
        assertTrue(parsed.workspace.preferences.snapEnabled)
        assertEquals(workspace.layoutText, parsed.workspace.layoutText)
        assertEquals("overview", parsed.workspace.bookmarks[2]?.label)
        assertEquals(
            12f,
            parsed.workspace.bookmarks[2]
                ?.camera
                ?.yawDegrees,
        )
        assertTrue(parsed.workspace.consoleHistory.contains("nodes"))

        // Applying to a fresh state restores layout + preferences.
        val restored = EditorGuiState()
        val warnings = restored.applyWorkspace(parsed.workspace)
        assertTrue(warnings.isEmpty(), "$warnings")
        assertTrue(restored.dock.isVisible(EditorPanel.Assets))
        assertEquals(0.75f, restored.preferences.renderScale, 0.001f)
        assertTrue(restored.snapEnabled)
    }

    @Test
    public fun workspaceParseToleratesGarbageAndFutureKeys() {
        val result =
            WorkspaceStore.parse(
                """
                # ma3d editor workspace
                version=99
                pref.renderscale=banana
                pref.futurething=on
                this is not a setting
                layout=H(0.5,viewport,inspector)
                unknown.key=preserved
                """.trimIndent(),
            )
        assertTrue(result.warnings.isNotEmpty())
        assertEquals(1f, result.workspace.preferences.renderScale, 0.001f)
        assertEquals("preserved", result.workspace.extraKeys["unknown.key"])
        assertEquals("on", result.workspace.extraKeys["pref.futurething"])
        // Round-trip preserves unknown keys.
        val reserialized = WorkspaceStore.serialize(result.workspace)
        assertTrue(reserialized.contains("unknown.key=preserved"))
    }

    @Test
    public fun workspaceFileAtomicSaveLoad() {
        val directory = Files.createTempDirectory("ma3d-workspace-test")
        val file = directory.resolve("editor.workspace")
        val workspace =
            EditorWorkspace(
                preferences = EditorPreferences(showGrid = false),
                recentScenes = listOf("/tmp/demo.ma3dscene"),
            )
        WorkspaceStore.saveToFile(workspace, file)
        assertTrue(Files.exists(file))
        assertFalse(Files.exists(directory.resolve("editor.workspace.tmp")))
        val loaded = WorkspaceStore.loadFromFile(file)
        assertFalse(loaded.workspace.preferences.showGrid)
        assertEquals(listOf("/tmp/demo.ma3dscene"), loaded.workspace.recentScenes)
        val missing = WorkspaceStore.loadFromFile(directory.resolve("nope.workspace"))
        assertTrue(missing.warnings.isEmpty())
        Files.deleteIfExists(file)
        Files.deleteIfExists(directory)
    }
}
