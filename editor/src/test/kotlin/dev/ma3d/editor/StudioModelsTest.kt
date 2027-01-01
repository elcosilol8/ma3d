package dev.ma3d.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class StudioModelsTest {
    @Test
    public fun curveEvaluatesEditsAndRoundTrips() {
        val curve = InspectorCurve.easeInOut()
        assertEquals(0f, curve.evaluate(0f), 0.001f)
        assertEquals(1f, curve.evaluate(1f), 0.001f)
        assertEquals(0.5f, curve.evaluate(0.5f), 0.01f)
        assertTrue(curve.evaluate(0.25f) < 0.25f, "ease-in starts slow")
        val edited = curve.withKey(CurveKey(0.5f, 0.8f))
        assertEquals(3, edited.keys().size)
        assertEquals(0.8f, edited.evaluate(0.5f), 0.001f)
        val moved = edited.movedKey(1, 0.6f, 0.7f)
        assertTrue(moved.keys().any { it.x == 0.6f })
        assertEquals(2, edited.withoutKey(1).keys().size)
        assertFailsWith<IllegalArgumentException> { InspectorCurve.constant().withoutKey(0).withoutKey(0) }
        val decoded = InspectorCurve.decode(edited.encode())
        assertEquals(edited.keys(), decoded.keys())
        assertEquals(16, curve.sample(16).size)
        assertNotNull(curve.keyNear(0.02f, 0.02f, radius = 0.1f))
        assertNull(curve.keyNear(0.5f, 0.1f, radius = 0.05f))
        val auto =
            InspectorCurve(listOf(CurveKey(0f, 0f), CurveKey(0.5f, 1f), CurveKey(1f, 0f)))
                .withAutoTangents()
        assertEquals(0f, auto.keys()[1].outTangent, 0.001f)
    }

    @Test
    public fun gradientInterpolatesInLinearSpaceAndRoundTrips() {
        val gradient =
            InspectorGradient(
                listOf(
                    GradientStop(0f, Rgba.BLACK),
                    GradientStop(1f, Rgba.WHITE),
                ),
            )
        val mid = gradient.colorAt(0.5f)
        assertTrue(mid.r > 0.7f, "linear midpoint is brighter than 0.5 sRGB, was ${mid.r}")
        assertEquals(Rgba.BLACK, gradient.colorAt(-1f))
        assertEquals(Rgba.WHITE, gradient.colorAt(2f))
        assertEquals(8, gradient.bake(8).size)
        val sunset = InspectorGradient.sunset()
        val decoded = InspectorGradient.decode(sunset.encode())
        assertEquals(sunset.stops().size, decoded.stops().size)
        assertEquals(sunset.stops().first().position, decoded.stops().first().position)
        val reversed = sunset.reversed()
        assertEquals(0f, reversed.stops().first().position)
        assertEquals(
            sunset
                .stops()
                .last()
                .color
                .toHex(),
            reversed
                .stops()
                .first()
                .color
                .toHex(),
        )
        val moved = sunset.movedStop(0, 0.2f)
        assertTrue(moved.stops().any { it.position == 0.2f })
    }

    @Test
    public fun colorMathConversionsAndContrast() {
        val amber = ColorMath.fromHex("#F0A840")
        assertEquals(0xF0 / 255f, amber.r, 0.01f)
        assertEquals(amber.toHex().lowercase(), "#f0a840")
        assertEquals(Rgba(1f, 0f, 0f), ColorMath.fromHex("#f00"))
        assertFailsWith<IllegalArgumentException> { ColorMath.fromHex("#xyz") }
        val hsv = ColorMath.toHsv(Rgba(1f, 0f, 0f))
        assertEquals(0f, hsv.hue, 0.1f)
        assertEquals(1f, hsv.saturation, 0.001f)
        val roundTrip = ColorMath.fromHsv(ColorMath.toHsv(amber))
        assertEquals(amber.r, roundTrip.r, 0.01f)
        assertEquals(amber.g, roundTrip.g, 0.01f)
        assertEquals(amber.b, roundTrip.b, 0.01f)
        assertEquals(21f, ColorMath.contrastRatio(Rgba.BLACK, Rgba.WHITE), 0.5f)
        assertEquals(Rgba.BLACK, ColorMath.readableOn(Rgba.WHITE))
        assertEquals(Rgba.WHITE, ColorMath.readableOn(Rgba.BLACK))
        assertEquals(0.5f, ColorMath.linearToSrgb(ColorMath.srgbToLinear(0.5f)), 0.01f)
    }

    @Test
    public fun rangeMultiValueFlagsAndRefs() {
        val range = FloatRangeValue(0.42f, 0f, 1f, step = 0.05f)
        assertEquals(0.45f, range.withValue(0.43f).value, 0.001f)
        assertEquals(1f, range.withNormalized(2f).value)
        assertEquals(0.5f, range.parse("0.5")!!.value, 0.001f)
        assertNull(range.parse("abc"))
        val single = MultiValue.of(listOf(1, 1, 1))
        assertFalse(single.isMixed)
        val mixed = MultiValue.of(listOf(1, 2, 2))
        assertTrue(mixed.isMixed)
        assertEquals(2, (mixed as MultiValue.Mixed).distinctCount)
        assertFalse(MultiValue.ofFloats(listOf(0.3f, 0.300001f)).isMixed)
        assertTrue(MultiValue.ofFloats(listOf(0.3f, 0.4f)).isMixed)
        val flags = FlagSet(listOf("World", "Player", "Enemy"), setOf("World", "Enemy"))
        assertEquals(0b101, flags.mask())
        assertEquals(flags.selected(), FlagSet.fromMask(flags.options, flags.mask()).selected())
        assertEquals("World, Enemy", flags.summary())
        assertEquals("All", flags.withAll(true).summary())
        assertEquals("None", flags.withAll(false).summary())
        assertEquals("Player", EntityReference("Root/Player").displayName)
        assertTrue(EntityReference.NONE.isNone)
        assertNull(AssetReference("assets/crate.png", "png").validate(setOf("assets/crate.png")))
        assertNotNull(AssetReference("assets/missing.png").validate(emptySet()))
    }

    @Test
    public fun inspectorFieldSetFiltersAndGroups() {
        val fields =
            InspectorFieldSet(
                listOf(
                    InspectorField("roughness", "Roughness", InspectorFieldKind.RANGE, group = "Surface"),
                    InspectorField("curve", "Falloff Curve", InspectorFieldKind.CURVE, group = "Surface"),
                    InspectorField(
                        "debug",
                        "Debug Draw",
                        InspectorFieldKind.BOOL,
                        group = "Advanced",
                        advanced = true,
                    ),
                ),
            )
        assertEquals(1, fields.visible().size)
        assertEquals(2, fields.visible(showAdvanced = true).size)
        assertEquals(
            listOf("Falloff Curve"),
            fields.visible(query = "curve").flatMap { it.second }.map { it.label },
        )
        assertFailsWith<IllegalArgumentException> {
            InspectorFieldSet(
                listOf(
                    InspectorField("a", "A", InspectorFieldKind.BOOL),
                    InspectorField("a", "A2", InspectorFieldKind.BOOL),
                ),
            )
        }
    }

    @Test
    public fun stringsParityPluralsAndFallback() {
        assertEquals(StudioStrings.keysFor(StudioLocale.EN), StudioStrings.keysFor(StudioLocale.ES))
        assertEquals("Visual Script", StudioStrings.panelTitle(StudioLocale.EN, "visualScript"))
        assertEquals("Script visual", StudioStrings.panelTitle(StudioLocale.ES, "visualScript"))
        assertEquals("1 node", StudioStrings.plural(StudioLocale.EN, "plural.node", 1))
        assertEquals("3 nodos", StudioStrings.plural(StudioLocale.ES, "plural.node", 3))
        assertEquals("Zoom 72%", StudioStrings.text(StudioLocale.EN, "visual.zoom", mapOf("percent" to 72)))
        assertEquals("missing.key", StudioStrings.text(StudioLocale.ES, "missing.key"))
        assertEquals(StudioLocale.ES, StudioLocale.fromTag("es-AR"))
        assertEquals(StudioLocale.EN, StudioLocale.fromTag("fr-FR"))
        val label =
            AccessibilityLabels.node(
                StudioLocale.ES,
                VisualTemplates.demoGraph().node("branch")!!,
                selected = true,
            )
        assertTrue(label.contains("Nodo"))
        assertTrue(label.contains("selected"))
    }

    @Test
    public fun shortcutCatalogConflictsRemapAndPersistence() {
        val catalog = ShortcutCatalog()
        assertEquals("edit.undo", catalog.actionFor(KeyChord("z", ctrl = true)))
        assertEquals("graph.delete", catalog.actionFor(KeyChord("delete"), context = "visual"))
        assertNull(catalog.actionFor(KeyChord("delete"), context = "viewport"))
        // Stealing Ctrl+Z conflicts and changes nothing without force.
        val clashes = catalog.remap("graph.copy", KeyChord("z", ctrl = true))
        assertEquals(listOf("edit.undo"), clashes)
        assertEquals(KeyChord("c", ctrl = true), catalog.binding("graph.copy")!!.chord)
        assertTrue(catalog.remap("graph.copy", KeyChord("j", ctrl = true)).isEmpty())
        val encoded = catalog.encodeOverrides()
        assertTrue(encoded.contains("graph.copy=ctrl+j"))
        val restored = ShortcutCatalog.decodeOverrides(encoded)
        assertEquals(KeyChord("j", ctrl = true), restored.binding("graph.copy")!!.chord)
        assertEquals("Ctrl+Shift+Z", catalog.binding("edit.redo")!!.chordText())
        catalog.resetToDefaults()
        assertEquals(KeyChord("c", ctrl = true), catalog.binding("graph.copy")!!.chord)
    }

    @Test
    public fun accessibilitySettingsRoundTrip() {
        val settings =
            AccessibilitySettings(
                reducedMotion = true,
                largeTargets = true,
                textScale = 1.25f,
                highContrast = true,
                locale = StudioLocale.ES,
            )
        assertEquals(0, settings.animationMillis(200))
        assertEquals(40f, settings.minTargetDp(24f))
        assertEquals(settings, AccessibilitySettings.decode(settings.encode()))
        assertEquals(AccessibilitySettings(), AccessibilitySettings.decode("garbage"))
    }

    @Test
    public fun liveProfilerStatsHitchesAndExport() {
        val profiler = LiveProfiler(capacity = 10, budgetMs = 16.7)
        repeat(8) { profiler.record(totalMs = 10.0, drawCalls = 100, memoryMb = 400.0) }
        profiler.record(totalMs = 40.0, scopes = mapOf("render" to 30.0), drawCalls = 300, memoryMb = 500.0)
        profiler.record(totalMs = 12.0, scopes = mapOf("render" to 6.0))
        val stats = profiler.stats()
        assertEquals(10, stats.count)
        assertEquals(40.0, stats.maxMs)
        assertEquals(1, stats.framesOverBudget)
        assertTrue(stats.p95Ms >= 12.0)
        val hitches = profiler.hitches()
        assertEquals(1, hitches.size)
        assertEquals("render", hitches.first().dominantScope)
        assertEquals(500.0, profiler.peakMemoryMb())
        assertTrue(profiler.summaryLine().contains("draw calls"))
        val csv = profiler.toCsv()
        assertTrue(csv.startsWith("frame,total_ms"))
        assertEquals(11, csv.lines().count { it.isNotBlank() })
        // Capacity evicts oldest.
        profiler.record(totalMs = 9.0)
        assertEquals(10, profiler.size)
        assertEquals(10, profiler.normalizedBars(20).size)
        val seeded = LiveProfiler.seeded(120)
        assertEquals(120, seeded.size)
        assertTrue(seeded.hitches().isNotEmpty())
        assertTrue(seeded.scopesByCost().first().first == "render")
    }

    @Test
    public fun playSessionFixedStepsPauseAndTimeScale() {
        val play = PlaySession(fixedStepSeconds = 0.01, maxStepsPerFrame = 8)
        assertEquals(0, play.advance(1.0), "stopped session does not advance")
        play.play()
        assertEquals(3, play.advance(0.035))
        assertEquals(3, play.frame)
        assertTrue(play.interpolationAlpha in 0.4..0.6)
        play.pause()
        assertEquals(0, play.advance(1.0))
        play.stepOnce()
        play.stepOnce()
        assertEquals(2, play.advance(0.0))
        assertEquals(5, play.frame)
        play.play()
        play.setTimeScale(2.0)
        assertEquals(4, play.advance(0.02))
        // Backlog beyond max steps is dropped, not spiralled.
        assertEquals(8, play.advance(10.0))
        play.stop()
        assertEquals(0, play.frame)
        assertFailsWith<IllegalArgumentException> { play.setTimeScale(99.0) }
    }

    @Test
    public fun hotReloadDiffAndDebugger() {
        val tracker = HotReloadTracker()
        val before =
            listOf(
                EntitySnapshot("Root/Player", mapOf("health" to "100", "speed" to "5")),
                EntitySnapshot("Root/Door", mapOf("locked" to "true")),
            )
        tracker.begin(before)
        val after =
            listOf(
                EntitySnapshot("Root/Player", mapOf("health" to "80", "speed" to "5")),
                EntitySnapshot("Root/Chest", mapOf("loot" to "gold")),
            )
        val diff = tracker.diff(after)
        assertEquals(listOf("Root/Chest"), diff.added)
        assertEquals(listOf("Root/Door"), diff.removed)
        assertEquals(listOf("health"), diff.changed["Root/Player"])
        assertEquals(3, diff.changeCount)
        tracker.apply(after)
        assertEquals(1, tracker.reloadCount)
        assertTrue(tracker.diff(after).isEmpty)

        val debugger = PlayDebugger()
        debugger.addWatch("health")
        val first = debugger.refresh(mapOf("health" to "100"))
        assertFalse(first.first().changed)
        val second = debugger.refresh(mapOf("health" to "80"))
        assertTrue(second.first().changed)
        assertTrue(debugger.toggleBreakpoint("branch"))
        assertTrue(debugger.onNodeExecuted("branch"))
        assertFalse(debugger.onNodeExecuted("branch"), "stepping over does not re-trigger")
        assertFalse(debugger.onNodeExecuted("other"))
        assertTrue(debugger.onNodeExecuted("branch"))
    }

    @Test
    public fun thumbnailCacheEvictsByBytes() {
        val cache = ThumbnailCache(maxBytes = 1000)
        val a = ThumbnailKey("assets/a.png", "hasha", 128)
        val b = ThumbnailKey("assets/b.png", "hashb", 128)
        val c = ThumbnailKey("assets/c.png", "hashc", 128)
        cache.put(a, 400)
        cache.put(b, 400)
        assertTrue(cache.contains(a)) // refresh a; b is now eldest
        cache.put(c, 400)
        assertFalse(cache.contains(b))
        assertTrue(cache.contains(a))
        assertTrue(cache.contains(c))
        assertEquals(1, cache.evictions)
        assertTrue(cache.hitRate() > 0.5)
        assertEquals(1, cache.invalidate("assets/a.png"))
        assertTrue(a.cacheFileName().endsWith("-128.png"))
        val placeholder =
            ThumbnailPlaceholder.forAsset(
                SourceAsset("assets/crate.png", AssetKind.TEXTURE, "abc123", 1024),
            )
        assertEquals("▦", placeholder.glyph)
        assertEquals("crate.png", placeholder.label)
        val again =
            ThumbnailPlaceholder.forAsset(
                SourceAsset("assets/crate.png", AssetKind.TEXTURE, "abc123", 1024),
            )
        assertEquals(placeholder.color, again.color, "placeholder colour is deterministic")
    }

    @Test
    public fun assetGraphRenameAndQuery() {
        val assets =
            listOf(
                SourceAsset("assets/tex/wood.png", AssetKind.TEXTURE, "h1", 2048),
                SourceAsset(
                    "assets/mat/wood.mat",
                    AssetKind.UNKNOWN,
                    "h2",
                    512,
                    dependencies = listOf("assets/tex/wood.png", "assets/tex/missing.png"),
                ),
                SourceAsset(
                    "assets/scenes/level.scene",
                    AssetKind.SCENE,
                    "h3",
                    4096,
                    dependencies = listOf("assets/mat/wood.mat"),
                ),
            )
        val graph = AssetDependencyGraph(assets)
        assertEquals(listOf("assets/mat/wood.mat"), graph.dependentsOf("assets/tex/wood.png"))
        assertEquals(
            setOf("assets/mat/wood.mat", "assets/scenes/level.scene"),
            graph.transitiveDependents("assets/tex/wood.png"),
        )
        assertEquals(
            listOf("assets/tex/missing.png"),
            graph.missingDependencies()["assets/mat/wood.mat"],
        )
        assertNull(graph.findCycle())
        val cyclic =
            AssetDependencyGraph(
                listOf(
                    SourceAsset("assets/a.png", AssetKind.TEXTURE, "h", 1, dependencies = listOf("assets/b.png")),
                    SourceAsset("assets/b.png", AssetKind.TEXTURE, "h", 1, dependencies = listOf("assets/a.png")),
                ),
            )
        assertNotNull(cyclic.findCycle())
        assertEquals(
            setOf("assets/tex/wood.png", "assets/mat/wood.mat", "assets/scenes/level.scene"),
            graph.reimportSet(setOf("assets/tex/wood.png")),
        )
        val plan = AssetRenamePlanner.plan(graph, "assets/tex/wood.png", "assets/tex/oak.png")
        assertTrue(plan.isValid)
        assertEquals(listOf("assets/mat/wood.mat"), plan.referencingAssets)
        assertNotNull(AssetRenamePlanner.plan(graph, "assets/tex/wood.png", "assets/tex/wood.jpg").problem)
        assertNotNull(AssetRenamePlanner.plan(graph, "assets/tex/wood.png", "elsewhere/wood.png").problem)

        val query = AssetQueryModel(assets)
        query.query = "wood"
        assertEquals(2, query.results().size)
        query.query = ""
        query.onlyBroken = true
        assertEquals(listOf("assets/mat/wood.mat"), query.results().map { it.path })
        query.onlyBroken = false
        query.sortOrder = AssetSortOrder.SIZE_DESC
        assertEquals("assets/scenes/level.scene", query.results().first().path)
        assertEquals(1, query.kindCounts()[AssetKind.TEXTURE])
        assertTrue(query.groupedByFolder().isNotEmpty())
    }

    @Test
    public fun importSettingsEditorTracksDirtyGroups() {
        val asset = SourceAsset("assets/tex/wood.png", AssetKind.TEXTURE, "h1", 2048)
        val editor = ImportSettingsEditor(asset)
        assertFalse(editor.isDirty)
        editor.edit { settings ->
            settings.copy(texture = settings.texture.copy(maxSize = 512))
        }
        assertTrue(editor.isDirty)
        assertEquals(listOf("texture"), editor.dirtyGroups())
        val (updated, needsReimport) = editor.apply()
        assertTrue(needsReimport)
        assertEquals(512, updated.settings.texture.maxSize)
        assertFalse(editor.isDirty)
        editor.edit { it }
        val (_, again) = editor.apply()
        assertFalse(again)
        editor.select(asset)
        assertFalse(editor.isDirty)
    }
}
