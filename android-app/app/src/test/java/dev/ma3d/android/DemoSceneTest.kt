package dev.ma3d.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

public class DemoSceneTest {
    private fun scene(): DemoScene = DemoScene().apply { resize(1920, 1080) }

    @Test
    public fun drawListShape() {
        val commands = scene().drawList()
        assertTrue(commands.first() is DrawCommand.Clear)
        val circles = commands.filterIsInstance<DrawCommand.Circle>()
        assertEquals(DemoScene.DEFAULT_BODIES, circles.size)
        val texts = commands.filterIsInstance<DrawCommand.Text>()
        assertTrue(texts.any { it.text == "Ma3d" })
    }

    @Test
    public fun simulationIsDeterministic() {
        val first = scene()
        val second = scene()
        repeat(600) {
            first.step(1.0 / 60.0)
            second.step(1.0 / 60.0)
        }
        assertEquals(first.drawList(), second.drawList())
        assertEquals(600L, first.stepCount)
    }

    @Test
    public fun bodiesStayInBounds() {
        val scene = scene()
        scene.setAttractor(Vec2(100f, 100f))
        repeat(3600) { scene.step(1.0 / 60.0) }
        for (circle in scene.drawList().filterIsInstance<DrawCommand.Circle>()) {
            assertTrue(circle.center.x >= -100f && circle.center.x <= 2020f)
            assertTrue(circle.center.y >= -100f && circle.center.y <= 1180f)
        }
    }

    @Test
    public fun gesturesAffectScene() {
        val scene = scene()
        scene.onGesture(Gesture.Tap(Vec2(960f, 540f)))
        assertEquals(1, scene.tapCount)
        scene.onGesture(Gesture.Pinch(Vec2(960f, 540f), scaleFactor = 2f, rotationDeltaRadians = 0f))
        assertEquals(2f, scene.zoom, 0.001f)
        scene.onGesture(Gesture.Pinch(Vec2(960f, 540f), scaleFactor = 10f, rotationDeltaRadians = 0f))
        assertEquals(3f, scene.zoom, 0.001f)
        val before = scene.drawList()
        scene.onGesture(Gesture.Swipe(SwipeDirection.RIGHT, 1000f))
        repeat(30) { scene.step(1.0 / 60.0) }
        assertTrue(scene.drawList() != before)
    }

    @Test
    public fun hsvConversion() {
        assertEquals(0xFFFF0000.toInt(), DemoScene.hsvToArgb(0f, 1f, 1f))
        assertEquals(0xFF00FF00.toInt(), DemoScene.hsvToArgb(120f, 1f, 1f))
        assertEquals(0xFF0000FF.toInt(), DemoScene.hsvToArgb(240f, 1f, 1f))
        assertEquals(0xFFFFFFFF.toInt(), DemoScene.hsvToArgb(0f, 0f, 1f))
        assertEquals(
            DemoScene.hsvToArgb(30f, 0.5f, 0.5f),
            DemoScene.hsvToArgb(390f, 0.5f, 0.5f),
        )
    }
}
