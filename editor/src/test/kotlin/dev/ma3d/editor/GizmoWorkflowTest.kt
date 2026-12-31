package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GizmoWorkflowTest {
    @Test fun `gizmo translate snaps and masks axes`() {
        val gizmo = Gizmo(snapStep = 0.5f)
        val moved = gizmo.drag(Transform.IDENTITY, GizmoAxis.X, Vec3(1.3f, 9f, 9f))
        assertEquals(Vec3(1.5f, 0f, 0f), moved.position)
        gizmo.mode = GizmoMode.SCALE
        val scaled = gizmo.drag(Transform.IDENTITY, GizmoAxis.FREE, Vec3(0.5f, 0f, -2f))
        assertEquals(1.5f, scaled.scale.x)
        assertTrue(scaled.scale.z >= 0.001f)
        gizmo.mode = GizmoMode.ROTATE
        gizmo.angleSnapDegrees = 45f
        val rotated = gizmo.drag(Transform.IDENTITY, GizmoAxis.Y, Vec3(0f, 0.9f, 0f))
        assertTrue(rotated.rotation != Transform.IDENTITY.rotation)
    }

    @Test fun `keyboard only workflow edits scene end to end`() {
        val scene = Scene("Keys")
        val a = SceneNode("A", Transform(position = Vec3.ZERO))
        val b = SceneNode("B", Transform(position = Vec3(2f, 0f, 0f)))
        scene.root.addChild(a)
        scene.root.addChild(b)
        val session = EditorSession()
        session.openProject("keys", scene)
        val keys = KeyboardWorkflow(session)
        assertNotNull(keys.handle(KeyChord("ArrowDown")))
        assertNotNull(keys.handle(KeyChord("ArrowDown")))
        assertEquals("A", session.primarySelection?.name)
        assertEquals("nudge", keys.handle(KeyChord("ArrowRight")))
        assertEquals(0.25f, a.localTransform.position.x)
        assertNotNull(keys.handle(KeyChord("z", ctrl = true)))
        assertEquals(0f, a.localTransform.position.x)
        assertNotNull(keys.handle(KeyChord("y", ctrl = true)))
        assertEquals(0.25f, a.localTransform.position.x)
        assertEquals("play", keys.handle(KeyChord("p", ctrl = true)))
        assertEquals("stop", keys.handle(KeyChord("p", ctrl = true)))
        assertNull(keys.handle(KeyChord("F13")))
    }

    @Test fun `profiler browser and material models`() {
        val profiler = ProfilerModel()
        profiler.record("render", 4.0)
        profiler.record("render", 6.0)
        profiler.record("physics", 1.0)
        assertEquals(5.0, profiler.mean("render"))
        assertTrue(profiler.report().contains("physics"))
        val browser =
            ProjectBrowser(
                listOf(
                    ProjectEntry("scripts/main.rot", "script", 100),
                    ProjectEntry("assets/hero.obj", "mesh", 5000),
                ),
            )
        assertEquals(1, browser.byKind("script").size)
        assertEquals(1, browser.search("HERO").size)
        assertEquals(5100L, browser.totalBytes())
        val material = MaterialEditorModel(metallic = 2f, roughness = 0f)
        assertEquals(1f, material.metallic)
        assertTrue(material.roughness >= 0.01f)
        val roundTrip = MaterialEditorModel.fromText(material.toText())
        assertEquals(material.metallic, roundTrip.metallic)
    }
}
