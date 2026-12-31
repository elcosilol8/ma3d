package dev.ma3d.core

import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreTest {
    @Test fun `world transform composes ancestors`() {
        val scene = Scene("s")
        val parent = SceneNode("parent", Transform(position = Vec3(10f, 0f, 0f)))
        val child = SceneNode("child", Transform(position = Vec3(0f, 2f, 0f)))
        scene.root.addChild(parent)
        parent.addChild(child)
        assertEquals(Vec3(10f, 2f, 0f), child.worldPosition())
        assertEquals(3, scene.nodeCount())
        assertEquals(child, scene.root.findByName("child"))
        assertNull(scene.root.findByName("missing"))
    }

    @Test fun `hierarchy rejects cycles and double parenting`() {
        val a = SceneNode("a")
        val b = SceneNode("b")
        val c = SceneNode("c")
        a.addChild(b)
        assertFailsWith<IllegalArgumentException> { c.addChild(b) }
        assertFailsWith<IllegalArgumentException> { b.addChild(a) }
        assertTrue(a.isAncestorOf(b))
        assertTrue(b.detach())
        c.addChild(b)
        assertEquals(c, b.parent)
    }

    @Test fun `walk is deterministic pre-order`() {
        val root = SceneNode("root")
        val a = root.addChild(SceneNode("a"))
        a.addChild(SceneNode("a1"))
        root.addChild(SceneNode("b"))
        val names = mutableListOf<String>()
        root.walk { node, _ -> names.add(node.name) }
        assertEquals(listOf("root", "a", "a1", "b"), names)
    }

    @Test fun `fixed step clock emits whole steps and carries remainder`() {
        val clock = FixedStepClock(stepSeconds = 0.1, maxStepsPerFrame = 5)
        assertEquals(0, clock.advance(0.05))
        assertEquals(1, clock.advance(0.06))
        assertEquals(2, clock.advance(0.25))
        assertEquals(3L, clock.tick)
        assertTrue(clock.alpha in 0.0..1.0)
    }

    @Test fun `fixed step clock drops excess beyond max steps`() {
        val clock = FixedStepClock(stepSeconds = 0.1, maxStepsPerFrame = 2)
        assertEquals(2, clock.advance(10.0))
        assertTrue(clock.droppedSeconds > 9.0)
        assertEquals(0.0, clock.accumulatorSeconds)
    }

    @Test fun `state hasher is stable and sensitive`() {
        val h1 =
            StateHasher.hashOf {
                addLong(42)
                addVec3(Vec3(1f, 2f, 3f))
                addString("ma3d")
            }
        val h2 =
            StateHasher.hashOf {
                addLong(42)
                addVec3(Vec3(1f, 2f, 3f))
                addString("ma3d")
            }
        val h3 =
            StateHasher.hashOf {
                addLong(43)
                addVec3(Vec3(1f, 2f, 3f))
                addString("ma3d")
            }
        assertEquals(h1, h2)
        assertTrue(h1 != h3)
        assertEquals(16, h1.length)
    }
}
