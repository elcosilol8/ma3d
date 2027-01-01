package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Wave-7 Studio models: real profiler feed, entity-bound deep inspector,
 * asset-studio session, palette navigation, preferences/layouts/themes.
 */
public class StudioWave7Test {
    // ----- profiler feed -----

    @Test
    public fun recorderTimesNestedScopesWithManualClock() {
        val clock = ManualProfilerClock()
        val recorder =
            ProfilerRecorder(
                profiler = LiveProfiler(),
                clock = clock,
                memoryProbe = FixedMemoryProbe(256.0),
            )
        recorder.beginFrame()
        recorder.beginScope("update")
        clock.advanceMillis(2.0)
        recorder.beginScope("physics")
        clock.advanceMillis(3.0)
        recorder.endScope("physics")
        clock.advanceMillis(1.0)
        recorder.endScope("update")
        recorder.beginScope("render")
        clock.advanceMillis(4.0)
        recorder.endScope("render")
        val sample = recorder.endFrame(drawCalls = 120, triangles = 50_000)
        assertNotNull(sample)
        assertEquals(10.0, sample.totalMs, 0.001)
        assertEquals(6.0, sample.scopes["update"] ?: -1.0, 0.001)
        assertEquals(3.0, sample.scopes["physics"] ?: -1.0, 0.001)
        assertEquals(120, sample.drawCalls)
        assertEquals(256.0, sample.memoryMb, 0.001)
        val latest = recorder.latestFrame()
        assertNotNull(latest)
        assertEquals("render", latest.hottestScope()?.name)
        val update = latest.scopes.first { it.name == "update" }
        assertEquals(3.0, update.selfMs, 0.001)
        assertEquals(1, recorder.framesRecorded)
    }

    @Test
    public fun recorderRejectsImbalancedScopes() {
        val recorder = ProfilerRecorder(clock = ManualProfilerClock())
        assertFailsWith<IllegalStateException> { recorder.beginScope("x") }
        recorder.beginFrame()
        recorder.beginScope("a")
        assertFailsWith<IllegalArgumentException> { recorder.endScope("b") }
        recorder.endScope("a")
        recorder.endFrame()
        assertFailsWith<IllegalStateException> { recorder.endFrame() }
    }

    @Test
    public fun recorderMergesRepeatedScopesAndCountsCalls() {
        val clock = ManualProfilerClock()
        val recorder = ProfilerRecorder(clock = clock, memoryProbe = FixedMemoryProbe(1.0))
        recorder.beginFrame()
        repeat(3) {
            recorder.measure("draw") { clock.advanceMillis(1.0) }
        }
        val sample = recorder.endFrame()
        assertNotNull(sample)
        assertEquals(3.0, sample.scopes["draw"] ?: -1.0, 0.001)
        val node = recorder.latestFrame()?.scopes?.first()
        assertEquals(3, node?.calls)
    }

    @Test
    public fun externalFramesPauseStrideAndMarkers() {
        val recorder =
            ProfilerRecorder(
                clock = ManualProfilerClock(),
                memoryProbe = FixedMemoryProbe(10.0),
            )
        recorder.mark("scene loaded")
        val first =
            recorder.recordExternalFrame(
                totalMs = 12.0,
                scopesMs = mapOf("render" to 8.0, "update" to 3.0),
                drawCalls = 90,
            )
        assertNotNull(first)
        assertEquals(listOf("scene loaded"), recorder.markers().map { it.label })
        recorder.recording = false
        assertNull(recorder.recordExternalFrame(totalMs = 9.0))
        assertEquals(1, recorder.droppedFrames)
        recorder.recording = true
        recorder.sampleStride = 2
        // framesOffered is 2; stride keeps offered #3, drops #4.
        assertNotNull(recorder.recordExternalFrame(totalMs = 9.0))
        assertNull(recorder.recordExternalFrame(totalMs = 9.0))
        assertEquals(2, recorder.profiler.size)
    }

    @Test
    public fun worstFrameAndPacingAreRetained() {
        val clock = ManualProfilerClock()
        val recorder = ProfilerRecorder(clock = clock, memoryProbe = FixedMemoryProbe(1.0))
        for (total in listOf(10.0, 40.0, 12.0)) {
            clock.advanceMillis(16.7)
            recorder.recordExternalFrame(
                totalMs = total,
                scopesMs = mapOf("render" to total * 0.8),
            )
        }
        val worst = recorder.worstFrame()
        assertNotNull(worst)
        assertEquals(40.0, worst.sample.totalMs, 0.001)
        assertEquals("render", worst.hottestScope()?.name)
        assertEquals(2, recorder.pacingIntervalsMs().size)
        assertTrue(recorder.pacingStats().meanMs > 16.0)
        recorder.clear()
        assertNull(recorder.worstFrame())
        assertTrue(recorder.profiler.isEmpty)
    }

    @Test
    public fun budgetAlertHasHysteresis() {
        val tracker = BudgetAlertTracker(budgetMs = 16.7)
        assertEquals(BudgetAlert.WITHIN, tracker.update(10.0))
        assertEquals(BudgetAlert.NEAR, tracker.update(15.0))
        assertEquals(BudgetAlert.NEAR, tracker.update(13.5))
        assertEquals(BudgetAlert.OVER, tracker.update(20.0))
        assertEquals(BudgetAlert.OVER, tracker.update(16.0))
        assertEquals(BudgetAlert.NEAR, tracker.update(14.0))
        assertEquals(BudgetAlert.WITHIN, tracker.update(11.0))
        assertTrue(tracker.transitions >= 4)
    }

    @Test
    public fun downsampleKeepsExtremesAndPacingMath() {
        val values = (0 until 100).map { if (it == 57) 50.0 else 10.0 }
        val buckets = ProfilerAnalysis.downsample(values, buckets = 10)
        assertEquals(10, buckets.size)
        assertEquals(50.0, buckets.maxOf { it.max }, 0.001)
        assertEquals(100, buckets.sumOf { it.count })
        assertTrue(ProfilerAnalysis.downsample(emptyList(), 4).isEmpty())
        assertEquals(3, ProfilerAnalysis.downsample(listOf(1.0, 2.0, 3.0), 10).size)
        val jitter = ProfilerAnalysis.pacingJitterMs(listOf(16.7, 16.7, 33.4, 16.7))
        assertTrue(jitter > 0.0)
        assertEquals(
            1,
            ProfilerAnalysis.droppedFrameEstimate(listOf(16.7, 33.4, 16.7), 16.7),
        )
    }

    @Test
    public fun profilerComparisonFlagsRegressions() {
        val baseline = LiveProfiler()
        repeat(20) {
            baseline.record(10.0, mapOf("render" to 5.0, "physics" to 2.0))
        }
        val current = baseline.snapshotWindow()
        repeat(20) {
            current.record(14.0, mapOf("render" to 8.0, "physics" to 1.0))
        }
        val comparison = compareProfilers(baseline, current)
        assertTrue(comparison.meanDeltaMs > 0.0)
        assertTrue(comparison.regressions.any { it.scope == "render" })
        assertTrue(comparison.summaryLine().contains("regression"))
        val json = ProfilerExport.toJson(current)
        assertTrue(json.contains("\"budgetMs\""))
        assertTrue(json.contains("\"render\""))
    }

    // ----- entity inspector -----

    private fun sceneWithNodes(): Triple<Scene, SceneNode, SceneNode> {
        val scene = Scene("Test")
        val player = SceneNode("Player", Transform(position = Vec3(1f, 0f, 0f)))
        val crate = SceneNode("Crate", Transform(position = Vec3(-2f, 0.5f, 0f)))
        scene.root.addChild(player)
        scene.root.addChild(crate)
        return Triple(scene, player, crate)
    }

    @Test
    public fun componentSchemasCoverDeepFieldKinds() {
        val kinds =
            ComponentSchemas.all
                .flatMap { it.fields }
                .map { it.kind }
                .toSet()
        assertTrue(InspectorFieldKind.CURVE in kinds)
        assertTrue(InspectorFieldKind.GRADIENT in kinds)
        assertTrue(InspectorFieldKind.COLOR in kinds)
        assertTrue(InspectorFieldKind.RANGE in kinds)
        assertTrue(InspectorFieldKind.FLAGS in kinds)
        assertTrue(InspectorFieldKind.ASSET_REF in kinds)
        assertTrue(InspectorFieldKind.ENTITY_REF in kinds)
        assertNotNull(ComponentSchemas.byName("light"))
        assertTrue(ComponentSchemas.search("rough").isNotEmpty())
        assertTrue(ComponentSchemas.byCategory().isNotEmpty())
    }

    @Test
    public fun fieldCoercionClampsAndRejects() {
        val roughness = ComponentSchemas.meshRenderer.field("roughness")!!
        val coerced = roughness.coerce(PropertyValue.FloatValue(2.5))
        assertEquals(1.0, (coerced as PropertyValue.FloatValue).value, 0.001)
        assertFailsWith<IllegalArgumentException> {
            roughness.coerce(PropertyValue.BoolValue(true))
        }
        val kind = ComponentSchemas.light.field("kind")!!
        assertFailsWith<IllegalArgumentException> {
            kind.coerce(PropertyValue.EnumValue("Laser"))
        }
        val curve = ComponentSchemas.light.field("falloffCurve")!!
        assertFailsWith<IllegalArgumentException> {
            curve.coerce(PropertyValue.StringValue("not a curve"))
        }
        assertEquals(
            PropertyValue.FloatValue(0.5),
            roughness.parseText("0.5"),
        )
        assertEquals(
            "#FF0000",
            ComponentSchemas.light
                .field("color")!!
                .display(PropertyValue.ColorValue(0xFF0000)),
        )
    }

    @Test
    public fun storeAttachSetTransferAndEncodeRoundTrip() {
        val (_, player, crate) = sceneWithNodes()
        val store = EntityComponentStore()
        store.attach(player, ComponentSchemas.script.defaultData())
        store.setProperty(player, "Script", "speed", PropertyValue.FloatValue(7.5))
        assertEquals(
            7.5,
            (store.property(player, "Script", "speed") as PropertyValue.FloatValue).value,
            0.001,
        )
        val renamed = SceneNode("Hero")
        store.transfer(player, renamed)
        assertTrue(store.hasComponent(renamed, "Script"))
        assertFalse(store.hasComponent(player, "Script"))
        val paths = mapOf(renamed to "Root/Hero", crate to "Root/Crate")
        val encoded = store.encode(paths)
        assertTrue(encoded.contains("Root/Hero|Script|speed=float:7.5"))
        val restored = EntityComponentStore()
        val warnings =
            restored.decode(encoded) { path ->
                paths.entries.firstOrNull { it.value == path }?.key
            }
        assertTrue(warnings.isEmpty(), warnings.toString())
        assertEquals(
            7.5,
            (restored.property(renamed, "Script", "speed") as PropertyValue.FloatValue).value,
            0.001,
        )
        assertEquals(1, restored.retainNodes(listOf(crate)))
    }

    @Test
    public fun bindingEditsAreUndoableAndMultiEditMixed() {
        val (_, player, crate) = sceneWithNodes()
        val store = EntityComponentStore()
        val commands = CommandStack()
        val binding = EntityInspectorBinding(store, commands)
        binding.addComponent(listOf(player, crate), "MeshRenderer")
        assertTrue(store.hasComponent(player, "MeshRenderer"))
        assertTrue(store.hasComponent(crate, "MeshRenderer"))
        binding.setField(
            listOf(player),
            "MeshRenderer",
            "roughness",
            PropertyValue.FloatValue(0.2),
        )
        binding.setField(
            listOf(crate),
            "MeshRenderer",
            "roughness",
            PropertyValue.FloatValue(0.9),
        )
        val sections = binding.sections(listOf(player, crate))
        val roughness = sections.first().fields.first { it.schema.name == "roughness" }
        assertTrue(roughness.mixed)
        assertEquals("Mixed", roughness.displayValue)
        binding.setField(
            listOf(player, crate),
            "MeshRenderer",
            "roughness",
            PropertyValue.FloatValue(0.5),
        )
        val after =
            binding
                .sections(listOf(player, crate))
                .first()
                .fields
                .first { it.schema.name == "roughness" }
        assertFalse(after.mixed)
        commands.undo()
        val undone =
            binding
                .sections(listOf(player, crate))
                .first()
                .fields
                .first { it.schema.name == "roughness" }
        assertTrue(undone.mixed)
        binding.removeComponent(listOf(player, crate), "MeshRenderer")
        assertFalse(store.hasComponent(player, "MeshRenderer"))
        commands.undo()
        assertTrue(store.hasComponent(player, "MeshRenderer"))
    }

    @Test
    public fun bindingCurveGradientColorAndRotlang() {
        val (_, player, _) = sceneWithNodes()
        val store = EntityComponentStore()
        val binding = EntityInspectorBinding(store, CommandStack())
        binding.addComponent(listOf(player), "Light")
        binding.setField(
            listOf(player),
            "Light",
            "intensity",
            PropertyValue.FloatValue(2.5),
        )
        val curve = binding.curveField(player, "Light", "falloffCurve")
        assertEquals(2, curve.keys().size)
        binding.setField(
            listOf(player),
            "Light",
            "falloffCurve",
            PropertyValue.StringValue(
                curve.withKey(CurveKey(0.5f, 0.25f)).encode(),
            ),
        )
        assertEquals(
            3,
            binding.curveField(player, "Light", "falloffCurve").keys().size,
        )
        binding.addComponent(listOf(player), "MeshRenderer")
        val gradient = binding.gradientField(player, "MeshRenderer", "tintGradient")
        assertTrue(gradient.stops().isNotEmpty())
        val color = binding.colorField(player, "Light", "color")
        assertTrue(color.r > 0.9f)
        val rotlang = binding.rotlangFor(player)
        assertTrue(rotlang.contains("entity(\"Player\").light"))
        assertTrue(rotlang.contains("intensity = 2.5"))
        val readout = EntityReadout.of(player, "Root/Player", store)
        assertEquals(2, readout.componentCount)
        assertTrue(readout.overriddenFieldCount >= 2)
    }

    @Test
    public fun bindingSearchAdvancedAndReset() {
        val (_, player, _) = sceneWithNodes()
        val store = EntityComponentStore()
        val binding = EntityInspectorBinding(store, CommandStack())
        binding.addComponent(listOf(player), "MeshRenderer")
        val allFields = binding.sections(listOf(player)).first().fields
        assertTrue(allFields.none { it.schema.name == "renderLayer" })
        binding.showAdvanced = true
        assertTrue(
            binding
                .sections(listOf(player))
                .first()
                .fields
                .any { it.schema.name == "renderLayer" },
        )
        binding.query = "rough"
        val filtered = binding.sections(listOf(player)).first().fields
        assertEquals(listOf("roughness"), filtered.map { it.schema.name })
        binding.query = ""
        binding.setFieldFromText(listOf(player), "MeshRenderer", "roughness", "0.11")
        binding.resetField(listOf(player), "MeshRenderer", "roughness")
        val value = store.property(player, "MeshRenderer", "roughness")
        assertEquals(0.55, (value as PropertyValue.FloatValue).value, 0.001)
        assertFailsWith<IllegalArgumentException> {
            binding.setFieldFromText(listOf(player), "MeshRenderer", "roughness", "abc")
        }
    }

    // ----- asset studio session -----

    private fun demoAssets(): List<SourceAsset> {
        fun asset(
            path: String,
            kind: AssetKind,
            size: Long,
            deps: List<String> = emptyList(),
            dirty: Boolean = false,
        ): SourceAsset {
            val base =
                SourceAsset(
                    path = path,
                    kind = kind,
                    contentHash = AssetStudioSession.stableHash(path, size),
                    sizeBytes = size,
                    dependencies = deps,
                )
            return if (dirty) {
                base
            } else {
                base.copy(lastImportedFingerprint = base.currentFingerprint())
            }
        }
        return listOf(
            asset("assets/textures/ground_albedo.png", AssetKind.TEXTURE, 2000),
            asset("assets/textures/ground_normal.png", AssetKind.TEXTURE, 1500),
            asset(
                "assets/materials/ground.ma3dmat",
                AssetKind.UNKNOWN,
                300,
                deps =
                    listOf(
                        "assets/textures/ground_albedo.png",
                        "assets/textures/ground_normal.png",
                    ),
            ),
            asset("assets/models/crate.ma3dmesh", AssetKind.MESH, 900, dirty = true),
            asset(
                "assets/scenes/demo.ma3dscene",
                AssetKind.SCENE,
                500,
                deps = listOf("assets/materials/ground.ma3dmat", "assets/missing.png"),
            ),
            asset("assets/scripts/player.rot", AssetKind.SCRIPT, 400),
        )
    }

    @Test
    public fun assetSessionFiltersFoldersAndSelection() {
        val session = AssetStudioSession(demoAssets())
        assertEquals(6, session.visibleAssets().size)
        session.setQuery("ground")
        assertEquals(3, session.visibleAssets().size)
        session.setQuery("")
        session.toggleKindFilter(AssetKind.TEXTURE)
        assertEquals(2, session.visibleAssets().size)
        session.clearKindFilter()
        session.setFolder("assets/textures")
        assertEquals(2, session.visibleAssets().size)
        assertEquals(listOf("assets", "textures"), session.breadcrumbs())
        session.setFolder("")
        assertTrue(session.subfolders().isNotEmpty())
        session.select("assets/models/crate.ma3dmesh")
        assertEquals(
            "assets/models/crate.ma3dmesh",
            session.primarySelection()?.path,
        )
        assertEquals(1, session.recentAssets().size)
        session.toggleFavourite("assets/models/crate.ma3dmesh")
        assertEquals(1, session.favouriteAssets().size)
        val encoded = session.encodeUserState()
        val restored = AssetStudioSession(demoAssets())
        restored.decodeUserState(encoded)
        assertEquals(1, restored.favouriteAssets().size)
        assertTrue(session.folderTree().isNotEmpty())
        assertEquals(6, session.selectVisible())
    }

    @Test
    public fun assetSessionDependenciesBrokenAndStats() {
        val session = AssetStudioSession(demoAssets())
        assertEquals(
            2,
            session.dependenciesOf("assets/materials/ground.ma3dmat").size,
        )
        assertEquals(
            1,
            session.dependentsOf("assets/textures/ground_albedo.png").size,
        )
        assertTrue(session.isBroken("assets/scenes/demo.ma3dscene"))
        assertEquals(1, session.brokenAssets().size)
        session.setOnlyBroken(true)
        assertEquals(1, session.visibleAssets().size)
        session.setOnlyBroken(false)
        val stats = session.stats()
        assertEquals(6, stats.totalAssets)
        assertEquals(1, stats.brokenCount)
        assertEquals(1, stats.dirtyCount)
        assertTrue(session.reimportQueue().contains("assets/models/crate.ma3dmesh"))
        assertTrue(session.issuesFor("assets/scenes/demo.ma3dscene").isNotEmpty())
        assertNull(session.dependencyCycle())
    }

    @Test
    public fun assetSessionImportSettingsApplyAndReimport() {
        val session = AssetStudioSession(demoAssets())
        session.select("assets/textures/ground_albedo.png")
        val editor = session.importEditor()
        assertNotNull(editor)
        assertFalse(editor.isDirty)
        session.editImportSettings { current ->
            current.copy(texture = current.texture.copy(maxSize = 1024))
        }
        assertTrue(editor.isDirty)
        assertEquals(listOf("texture"), editor.dirtyGroups())
        val result = session.applyImportSettings()
        assertNotNull(result)
        assertTrue(result.needsReimport)
        assertTrue(result.reimportPaths.contains("assets/materials/ground.ma3dmat"))
        assertEquals(1024, result.updated.settings.texture.maxSize)
        session.applyImportPreset("pixel-art")
        assertTrue(session.importEditor()?.isDirty == true)
        session.revertImportSettings()
        assertFalse(session.importEditor()?.isDirty ?: true)
    }

    @Test
    public fun assetSessionRenameRewritesReferencesAndDeletePlans() {
        val session = AssetStudioSession(demoAssets())
        val bad =
            session.planRename(
                "assets/textures/ground_albedo.png",
                "assets/textures/ground_albedo.jpg",
            )
        assertFalse(bad.isValid)
        val plan =
            session.applyRename(
                "assets/textures/ground_albedo.png",
                "assets/textures/ground_diffuse.png",
            )
        assertTrue(plan.isValid)
        assertNull(session.asset("assets/textures/ground_albedo.png"))
        val material = session.asset("assets/materials/ground.ma3dmat")
        assertNotNull(material)
        assertTrue("assets/textures/ground_diffuse.png" in material.dependencies)
        val deletePlan =
            session.planDelete(
                listOf("assets/textures/ground_diffuse.png"),
            )
        assertTrue(deletePlan.breaksReferences)
        assertTrue(deletePlan.freedBytes > 0)
        session.applyDelete(listOf("assets/scripts/player.rot"))
        assertNull(session.asset("assets/scripts/player.rot"))
        assertFalse(session.planDelete(emptyList()).isValid)
    }

    @Test
    public fun assetSessionThumbnailsAndRangeSelect() {
        val session = AssetStudioSession(demoAssets())
        val asset = session.allAssets().first()
        val placeholder = session.thumbnailFor(asset)
        assertTrue(placeholder.glyph.isNotEmpty())
        session.thumbnailFor(asset)
        assertTrue(session.thumbnails.hits >= 1)
        assertEquals(1, session.invalidateThumbnail(asset.path))
        val visible = session.visibleAssets()
        session.select(visible.first().path)
        session.selectRange(visible[2].path)
        assertEquals(3, session.selectedPaths().size)
        val fromEntries =
            AssetStudioSession.fromProjectEntries(
                listOf(ProjectEntry("assets/a.png", "texture", 10)),
            )
        assertEquals(AssetKind.TEXTURE, fromEntries.allAssets().first().kind)
    }

    // ----- palette navigation -----

    @Test
    public fun listNavigatorWrapsPagesAndWindows() {
        val navigator = ListNavigator(pageSize = 5)
        navigator.setItemCount(20)
        assertEquals(0, navigator.highlightedIndex)
        assertEquals(19, navigator.moveUp())
        assertEquals(0, navigator.moveDown())
        assertEquals(5, navigator.pageDown())
        assertEquals(0, navigator.pageUp())
        assertEquals(19, navigator.end())
        assertEquals(0, navigator.home())
        navigator.setItemCount(3)
        navigator.highlight(2)
        navigator.setItemCount(2)
        assertEquals(1, navigator.highlightedIndex)
        navigator.setItemCount(0)
        assertEquals(-1, navigator.highlightedIndex)
        navigator.setItemCount(30)
        navigator.highlight(25)
        val start = navigator.windowStart(windowSize = 10, previousStart = 0)
        assertTrue(navigator.isVisible(25, start, 10))
        assertTrue(navigator.handleKey(PaletteKey.DOWN))
        assertFalse(navigator.handleKey(PaletteKey.ENTER))
    }

    @Test
    public fun nodePaletteNavigatorCategoriesAndPosition() {
        val navigator = NodePaletteNavigator()
        val results = VisualNodeCatalog.search("")
        navigator.onQueryChanged(results)
        assertEquals(0, navigator.navigator.highlightedIndex)
        assertNotNull(navigator.highlightedKind())
        val firstCategory = navigator.highlightedCategoryTitle()
        navigator.jumpToNextCategory()
        assertTrue(navigator.highlightedCategoryTitle() != firstCategory)
        navigator.jumpToPreviousCategory()
        assertTrue(navigator.positionLabel().contains("/"))
        navigator.navigator.handleKey(PaletteKey.END)
        assertEquals(results.last().kind, navigator.highlightedKind())
    }

    @Test
    public fun commandPaletteRanksRecentsAndConfirms() {
        val model =
            CommandPaletteModel(
                listOf(
                    StudioCommand("layout:default", "Layout: default", "Workspace"),
                    StudioCommand("theme:d2", "Theme: Ma3d D2", "Appearance"),
                    StudioCommand("action:Play", "Play", "Play", keywords = listOf("run")),
                    StudioCommand("action:Stop", "Stop", "Play"),
                ),
            )
        model.open()
        assertEquals(4, model.results().size)
        model.setQuery("layout")
        assertEquals("layout:default", model.highlighted()?.id)
        val confirmed = model.confirm()
        assertEquals("layout:default", confirmed?.id)
        assertFalse(model.isOpen)
        model.open()
        assertEquals("layout:default", model.results().first().id)
        model.setQuery("run")
        assertEquals("action:Play", model.highlighted()?.id)
        model.setQuery("zzzz")
        assertTrue(model.results().isEmpty())
        assertNull(model.confirm())
        val encoded = model.encodeRecents()
        val restored = CommandPaletteModel(model.results())
        restored.setCommands(
            listOf(StudioCommand("layout:default", "Layout: default", "Workspace")),
        )
        restored.decodeRecents(encoded)
        assertEquals(listOf("layout:default"), restored.recentIds())
    }

    @Test
    public fun gridNavigatorMovesByCell() {
        val grid = GridNavigator(columns = 4)
        grid.setItemCount(10)
        assertEquals(1, grid.moveRight())
        assertEquals(5, grid.moveDown())
        assertEquals(9, grid.moveDown())
        assertEquals(9, grid.moveDown())
        assertEquals(5, grid.moveUp())
        assertEquals(4, grid.moveLeft())
        assertEquals(1, grid.rowOf(5))
        assertEquals(1, grid.columnOf(5))
        assertEquals(4, GridNavigator.columnsForWidth(440f, 104f, 8f))
        assertEquals(1, GridNavigator.columnsForWidth(10f, 104f))
    }

    // ----- preferences / layouts / themes -----

    @Test
    public fun studioPreferencesDefaultsAreD2AndEnglish() {
        val prefs = StudioPreferences()
        assertEquals(StudioThemeId.D2_MONO, prefs.theme)
        assertEquals(StudioLocale.EN, prefs.locale)
        assertTrue(prefs.modifiedKeys().isEmpty())
        prefs.theme = StudioThemeId.CLASSIC_DARK
        prefs.locale = StudioLocale.ES
        assertEquals(
            setOf(StudioPreferences.KEY_THEME, StudioPreferences.KEY_LOCALE),
            prefs.modifiedKeys().toSet(),
        )
        val encoded = prefs.encode()
        val (decoded, warnings) = StudioPreferences.decode(encoded)
        assertTrue(warnings.isEmpty())
        assertEquals(StudioThemeId.CLASSIC_DARK, decoded.theme)
        assertEquals(StudioLocale.ES, decoded.locale)
        val (_, badWarnings) =
            StudioPreferences.decode(
                "studio.theme=NOPE\nunknown.key=1\nbroken line",
            )
        assertEquals(3, badWarnings.size)
    }

    @Test
    public fun studioPreferencesValidateRangesAndReset() {
        val prefs = StudioPreferences()
        assertFailsWith<IllegalArgumentException> {
            prefs.set(StudioPreferences.KEY_UI_SCALE, "3.0")
        }
        assertFailsWith<IllegalArgumentException> {
            prefs.set("no.such.key", "1")
        }
        prefs.setFloat(StudioPreferences.KEY_UI_SCALE, 1.25f)
        assertEquals(1.25f, prefs.uiScale)
        prefs.setBoolean(StudioPreferences.KEY_REDUCED_MOTION, true)
        assertTrue(prefs.accessibility().reducedMotion)
        prefs.resetCategory("Appearance")
        assertEquals(1.0f, prefs.uiScale)
        assertTrue(prefs.reducedMotion)
        prefs.resetAll()
        assertTrue(prefs.modifiedKeys().isEmpty())
        assertTrue(StudioPreferences.categories().contains("Profiler"))
        assertTrue(
            StudioPreferences.descriptorsIn("Appearance").isNotEmpty(),
        )
    }

    @Test
    public fun themesPassContrastAndD2IsWhiteOnBlack() {
        for (spec in StudioThemes.all) {
            assertTrue(
                spec.contrastProblems().isEmpty(),
                "${spec.id}: ${spec.contrastProblems()}",
            )
            assertTrue(spec.primaryTextContrast() >= 7f)
        }
        val d2 = StudioThemes.d2Mono
        assertTrue(d2.isD2)
        assertEquals(0xFF000000.toInt(), d2.windowBackground)
        assertEquals(0xFFFFFFFF.toInt(), d2.textPrimary)
        assertEquals(0xFFFFFFFF.toInt(), d2.accent)
        assertEquals(StudioThemeId.D2_MONO, StudioThemes.default.id)
    }

    @Test
    public fun layoutPresetsAreValidAndResolve() {
        assertTrue(LayoutPresets.all.size >= 6)
        for (preset in LayoutPresets.all) {
            assertTrue(preset.shows("viewport"), preset.id)
            assertTrue(preset.visiblePanels.isNotEmpty())
        }
        assertEquals(
            LayoutPresets.profiling,
            LayoutPresets.resolve("profiling"),
        )
        assertEquals(
            LayoutPresets.default,
            LayoutPresets.resolve("does-not-exist"),
        )
        assertTrue(LayoutPresets.levelDesign.shows("deepInspector"))
        assertTrue(LayoutPresets.visualScript.shows("visualScript"))
    }

    @Test
    public fun shortcutAuditFindsConflictsAndMissingLabels() {
        val catalog =
            ShortcutCatalog(
                listOf(
                    ShortcutBinding("a.one", "action.play", KeyChord("x", ctrl = true)),
                    ShortcutBinding("a.two", "action.stop", KeyChord("x", ctrl = true)),
                    ShortcutBinding(
                        "a.three",
                        "missing.label.key",
                        KeyChord("y", ctrl = true),
                        context = "visual",
                    ),
                ),
            )
        val conflicts = ShortcutAudit.conflicts(catalog)
        assertEquals(1, conflicts.size)
        assertEquals(listOf("a.one", "a.two"), conflicts.first().actionIds)
        assertEquals(listOf("a.three"), ShortcutAudit.missingLabels(catalog))
        assertEquals(2, ShortcutAudit.byContext(catalog).size)
        assertTrue(ShortcutAudit.conflicts(ShortcutCatalog()).isEmpty())
    }

    @Test
    public fun stringParityIncludesWave7Keys() {
        assertEquals(
            StudioStrings.keysFor(StudioLocale.EN),
            StudioStrings.keysFor(StudioLocale.ES),
        )
        for (key in listOf(
            "panel.preferences",
            "profiler.empty",
            "inspector.noSelection",
            "assets.grid",
            "palette.hint",
            "prefs.theme",
            "layout.levelDesign",
        )) {
            assertTrue(key in StudioStrings.keys(), key)
            assertTrue(
                StudioStrings.text(StudioLocale.ES, key) != key,
                "missing ES for $key",
            )
        }
        assertEquals(
            "1 recurso",
            StudioStrings.plural(StudioLocale.ES, "plural.asset", 1),
        )
    }
}
