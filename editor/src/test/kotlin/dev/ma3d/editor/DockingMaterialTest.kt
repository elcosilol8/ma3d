package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

public class DockingMaterialTest {
    @Test
    public fun dockSolveHasNoOverlapsAndHonoursMinimums() {
        val layout = DockLayout.defaultLayout()
        val rects = layout.solve(1600f, 900f)
        assertEquals(layout.panelIds().toSet(), rects.keys)
        val unique = rects.values.distinct()
        for (i in unique.indices) {
            for (j in i + 1 until unique.size) {
                assertFalse(unique[i].overlaps(unique[j]), "rects $i and $j overlap")
            }
            assertTrue(unique[i].width > 0f && unique[i].height > 0f)
            assertTrue(unique[i].right <= 1600f + 0.01f && unique[i].bottom <= 900f + 0.01f)
        }
        assertTrue(rects.getValue("viewport").width >= 320f)
        // Tiny window: still finite, non-negative, inside bounds.
        val tiny = layout.solve(200f, 120f)
        assertTrue(tiny.values.all { it.width >= 0f && it.height >= 0f && it.right <= 200.01f })
    }

    @Test
    public fun dockEditsAndSerializationRoundTrip() {
        val layout = DockLayout.defaultLayout()
        val text = layout.serialize()
        val restored = DockLayout.deserialize(text)
        assertEquals(layout.panelIds().sorted(), restored.panelIds().sorted())
        assertEquals(text, restored.serialize())
        layout.dock("viewport", "assets", DockSide.BOTTOM)
        assertTrue(layout.contains("assets"))
        layout.dock("inspector", "properties", DockSide.CENTER)
        assertTrue(layout.setActiveTab("properties"))
        assertTrue("properties" in layout.activePanelInTabs())
        assertTrue(layout.remove("assets"))
        assertFalse(layout.contains("assets"))
        assertFailsWith<IllegalArgumentException> { layout.dock("viewport", "inspector", DockSide.LEFT) }
        assertTrue(layout.setSplitRatio(0, 0.5f))
        assertFalse(layout.setSplitRatio(99, 0.5f))
        val roundTripped = DockLayout.deserialize(layout.serialize())
        assertEquals(layout.panelIds().sorted(), roundTripped.panelIds().sorted())
    }

    @Test
    public fun panelRegistrySearch() {
        val registry = PanelRegistry.withDefaults()
        assertNotNull(registry.get("inspector"))
        assertTrue(registry.search("material").any { it.id == "material" })
        assertTrue(registry.categories().contains("Scene"))
        assertFailsWith<IllegalArgumentException> {
            registry.register(PanelDescriptor("inspector", "Duplicate"))
        }
    }

    private enum class Quality { LOW, HIGH }

    private class Widget {
        @field:Inspectable(label = "Speed", category = "Motion", min = 0.0, max = 10.0)
        public var speed: Float = 2.5f

        @field:Inspectable(category = "Motion")
        public var enabled: Boolean = true

        @field:Inspectable(category = "Render")
        public var quality: Quality = Quality.LOW

        @field:Inspectable(category = "Render")
        public var tint: Vec3 = Vec3(1f, 0.5f, 0f)

        @field:Inspectable(readOnly = true)
        public var version: Int = 3

        public var hidden: Int = 42
    }

    @Test
    public fun inspectorReflectionEditsAndValidation() {
        val widget = Widget()
        val properties = PropertyInspector.inspect(widget)
        assertEquals(5, properties.size)
        assertTrue(properties.none { it.name == "hidden" })
        assertEquals(listOf("General", "Motion", "Render"), PropertyInspector.categories(widget))
        val change = PropertyInspector.setFromText(widget, "speed", "7.5")
        assertEquals("2.5", change.oldText)
        assertEquals(7.5f, widget.speed)
        PropertyInspector.revert(widget, change)
        assertEquals(2.5f, widget.speed)
        PropertyInspector.setFromText(widget, "quality", "high")
        assertEquals(Quality.HIGH, widget.quality)
        PropertyInspector.setFromText(widget, "tint", "0.1, 0.2, 0.3")
        assertEquals(Vec3(0.1f, 0.2f, 0.3f), widget.tint)
        PropertyInspector.setFromText(widget, "enabled", "off")
        assertFalse(widget.enabled)
        assertFailsWith<IllegalArgumentException> { PropertyInspector.setFromText(widget, "speed", "99") }
        assertFailsWith<IllegalArgumentException> { PropertyInspector.setFromText(widget, "speed", "NaN") }
        assertFailsWith<IllegalArgumentException> { PropertyInspector.setFromText(widget, "version", "4") }
        assertFailsWith<IllegalArgumentException> { PropertyInspector.setFromText(widget, "quality", "ULTRA") }
    }

    @Test
    public fun transactionalUndoGroupsCoalescesAndRollsBack() {
        val undo = TransactionalUndo(capacity = 10)
        var value = 0
        undo.transaction("batch") {
            undo.execute("inc", redo = { value += 1 }, undo = { value -= 1 })
            undo.execute("inc", redo = { value += 1 }, undo = { value -= 1 })
        }
        assertEquals(2, value)
        assertEquals(1, undo.undoDepth)
        assertEquals("batch", undo.undo())
        assertEquals(0, value)
        assertEquals("batch", undo.redo())
        assertEquals(2, value)
        // Coalescing: three slider steps become one undo entry.
        for (step in 1..3) {
            val target = step * 10
            val previous = value
            undo.execute(UndoStep("drag", coalesceKey = "slider", redo = { value = target }, undo = { value = previous }))
        }
        assertEquals(30, value)
        undo.undo()
        assertEquals(2, value)
        // Failed transaction rolls back applied steps.
        assertFailsWith<IllegalStateException> {
            undo.transaction("doomed") {
                undo.execute("inc", redo = { value += 100 }, undo = { value -= 100 })
                error("boom")
            }
        }
        assertEquals(2, value)
        assertFalse(undo.inTransaction)
        // Nested transaction folds into parent.
        undo.transaction("outer") {
            undo.transaction("inner") {
                undo.execute("inc", redo = { value += 1 }, undo = { value -= 1 })
            }
        }
        assertEquals(3, value)
        undo.undo()
        assertEquals(2, value)
    }

    @Test
    public fun globalSearchRankingAndFuzzy() {
        val search = GlobalSearch()
        search.addAll(
            listOf(
                SearchEntry("1", "Player Controller", "Scripts/Player", "script", listOf("movement")),
                SearchEntry("2", "Player", "Prefabs/Player", "prefab"),
                SearchEntry("3", "Enemy AI", "Scripts/Enemy", "script"),
                SearchEntry("4", "Main Menu", "UI/Main", "scene"),
            ),
        )
        assertEquals(
            "2",
            search
                .query("player")
                .first()
                .entry.id,
        )
        assertEquals(
            "1",
            search
                .query("player movement")
                .first()
                .entry.id,
        )
        assertTrue(search.query("plctrl").any { it.entry.id == "1" })
        assertTrue(search.query("player", kind = "script").all { it.entry.kind == "script" })
        assertTrue(search.query("nonexistent").isEmpty())
        assertEquals(4, search.query("").size)
        assertTrue(search.remove("4"))
        assertEquals(3, search.size)
    }

    private fun sampleGraph(): ExecutableMaterialGraph {
        val graph = ExecutableMaterialGraph()
        graph.addNode(MaterialNode("albedo", MaterialNodeKind.CONSTANT_COLOR, color = Rgba(0.8f, 0.2f, 0.1f)))
        graph.addNode(MaterialNode("rough", MaterialNodeKind.CONSTANT_SCALAR, scalar = 0.35f))
        graph.addNode(MaterialNode("metal", MaterialNodeKind.CONSTANT_SCALAR, scalar = 0.9f))
        graph.addNode(MaterialNode("out", MaterialNodeKind.PBR_OUTPUT))
        graph.connect("albedo", "out", "albedo")
        graph.connect("rough", "out", "roughness")
        graph.connect("metal", "out", "metallic")
        return graph
    }

    @Test
    public fun materialGraphEvaluatesEmitsGlslAndSerialises() {
        val graph = sampleGraph()
        val surface = graph.evaluate()
        assertEquals(0.8f, surface.albedo.r, 1e-6f)
        assertEquals(0.35f, surface.roughness, 1e-6f)
        assertEquals(0.9f, surface.metallic, 1e-6f)
        assertEquals(Vec3(0f, 0f, 1f), surface.normal)
        val glsl = graph.toGlsl()
        assertTrue(glsl.contains("ma3dEvaluateMaterial"))
        assertTrue(glsl.contains("s.roughness"))
        val restored = ExecutableMaterialGraph.deserialize(graph.serialize())
        assertEquals(surface, restored.evaluate())
        // Cycle rejection and dead-node detection.
        val cyclic = ExecutableMaterialGraph()
        cyclic.addNode(MaterialNode("a", MaterialNodeKind.ADD))
        cyclic.addNode(MaterialNode("b", MaterialNodeKind.ADD))
        cyclic.connect("a", "b", "a")
        assertFailsWith<IllegalArgumentException> { cyclic.connect("b", "a", "a") }
        graph.addNode(MaterialNode("orphan", MaterialNodeKind.CONSTANT_SCALAR, scalar = 1f))
        assertEquals(listOf("orphan"), graph.deadNodes())
        // Fresnel is stronger at grazing angles; noise is deterministic.
        val fresnel = ExecutableMaterialGraph()
        fresnel.addNode(MaterialNode("f", MaterialNodeKind.FRESNEL, scalar = 5f))
        fresnel.addNode(MaterialNode("out", MaterialNodeKind.PBR_OUTPUT))
        fresnel.connect("f", "out", "albedo")
        val facing = fresnel.evaluate(MaterialEvalContext(viewDotNormal = 1f)).albedo.r
        val grazing = fresnel.evaluate(MaterialEvalContext(viewDotNormal = 0f)).albedo.r
        assertTrue(grazing > facing)
        assertEquals(
            ExecutableMaterialGraph.valueNoise(1.3f, 2.7f),
            ExecutableMaterialGraph.valueNoise(1.3f, 2.7f),
        )
    }

    @Test
    public fun timelineSamplingEventsAndBlending() {
        val track = AnimTrack("posX", "Player/position.x")
        track.setKey(AnimKey(0f, 0f, AnimKeyInterpolation.LINEAR))
        track.setKey(AnimKey(1f, 10f, AnimKeyInterpolation.LINEAR))
        track.setKey(AnimKey(2f, 10f, AnimKeyInterpolation.STEP))
        assertEquals(5f, track.sample(0.5f), 1e-6f)
        assertEquals(10f, track.sample(5f), 1e-6f)
        val timeline = AnimationTimeline()
        timeline.addTrack(track)
        timeline.addEvent(TimelineEvent(0.5f, "footstep"))
        timeline.addEvent(TimelineEvent(1.5f, "jump"))
        timeline.play()
        assertEquals(listOf("footstep"), timeline.advance(0.6f).map { it.name })
        assertEquals(listOf("jump"), timeline.advance(2f).map { it.name })
        assertFalse(timeline.playing)
        val blended = AnimationTimeline.blend(mapOf("a" to 0f), mapOf("a" to 10f, "b" to 4f), 0.25f)
        assertEquals(2.5f, blended["a"])
        assertEquals(4f, blended["b"])
        track.retime(2f)
        assertEquals(4f, track.duration)
        assertEquals(5f, track.sample(1f), 1e-6f)
    }

    @Test
    public fun playInEditorIsDeterministicAndReplayable() {
        val scene = Scene("Level")
        val ball = SceneNode("Ball", Transform(position = Vec3(0f, 5f, 0f)))
        scene.root.addChild(ball)
        val play = PlayInEditor()
        play.start(scene)
        val initial = play.bodies()
        play.applyImpulse("Root/Ball", Vec3(2f, 0f, 0f))
        play.runSteps(240)
        val hash = play.stateHash()
        val replayHash = play.replay(initial, play.recording(), 240)
        assertEquals(hash, replayHash)
        val body = play.body("Root/Ball")
        assertNotNull(body)
        assertTrue(body.position.y >= 0.5f - 1e-6f)
        assertTrue(body.position.x > 0f)
        // Snapshot/restore reproduces the same continuation.
        val snapshot = play.snapshot()
        play.runSteps(60)
        val continued = play.stateHash()
        play.restore(snapshot)
        play.runSteps(60)
        assertEquals(continued, play.stateHash())
        // Edited scene untouched.
        assertEquals(Vec3(0f, 5f, 0f), ball.localTransform.position)
        // Frame-rate independence: 1s in 60 frames == 120 fixed steps.
        val a = PlayInEditor()
        a.startWith(initial)
        repeat(60) { a.advance(1.0 / 60.0) }
        val b = PlayInEditor()
        b.startWith(initial)
        b.runSteps(120)
        assertEquals(b.stateHash(), a.stateHash())
    }

    @Test
    public fun htmlExportEscapesAndBounds() {
        val scene = Scene("Demo <script>")
        val child = SceneNode("A&B", Transform(position = Vec3(3f, 0f, 0f)))
        scene.root.addChild(child)
        val html = SceneHtmlExport.export(scene)
        assertTrue(html.contains("&lt;script&gt;"))
        assertTrue(html.contains("A&amp;B"))
        assertFalse(html.contains("<script>"))
        val (min, max) = SceneHtmlExport.sceneBounds(scene)
        assertEquals(0f, min.x)
        assertEquals(3f, max.x)
        assertTrue(abs(SceneHtmlExport.boundingSphereRadius(scene) - 1.5f) < 1e-6f)
        assertEquals(8, SceneHtmlExport.orbitPoints(Vec3.ZERO, 2f, 8, 1f).size)
    }
}
