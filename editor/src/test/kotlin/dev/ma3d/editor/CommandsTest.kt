package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommandsTest {
    @Test fun `add undo redo`() {
        val scene = Scene("s")
        val stack = CommandStack()
        val node = SceneNode("cube")
        stack.execute(AddNodeCommand(scene.root, node))
        assertEquals(listOf(node), scene.root.children)
        assertTrue(stack.canUndo)
        assertEquals("Add 'cube'", stack.undo())
        assertTrue(scene.root.children.isEmpty())
        assertTrue(stack.canRedo)
        stack.redo()
        assertEquals(listOf(node), scene.root.children)
    }

    @Test fun `new command clears redo history`() {
        val scene = Scene("s")
        val stack = CommandStack()
        stack.execute(AddNodeCommand(scene.root, SceneNode("a")))
        stack.undo()
        assertTrue(stack.canRedo)
        stack.execute(AddNodeCommand(scene.root, SceneNode("b")))
        assertFalse(stack.canRedo)
        assertNull(stack.redo())
    }

    @Test fun `set transform undo restores previous`() {
        val node = SceneNode("n", Transform(position = Vec3(1f, 0f, 0f)))
        val stack = CommandStack()
        stack.execute(SetTransformCommand(node, Transform(position = Vec3(9f, 0f, 0f))))
        assertEquals(Vec3(9f, 0f, 0f), node.localTransform.position)
        stack.undo()
        assertEquals(Vec3(1f, 0f, 0f), node.localTransform.position)
        stack.redo()
        assertEquals(Vec3(9f, 0f, 0f), node.localTransform.position)
    }

    @Test fun `remove and rename preserve children and order`() {
        val scene = Scene("s")
        val a = SceneNode("a")
        val b = SceneNode("b")
        val child = SceneNode("child")
        b.addChild(child)
        scene.root.addChild(a)
        scene.root.addChild(b)
        val stack = CommandStack()
        stack.execute(RenameNodeCommand(scene, b, "bee"))
        assertEquals(listOf("a", "bee"), scene.root.children.map { it.name })
        assertEquals(
            listOf("child"),
            scene.root.children[1]
                .children
                .map { it.name },
        )
        stack.undo()
        assertEquals(listOf("a", "b"), scene.root.children.map { it.name })
        assertEquals(listOf("child"), b.children.map { it.name })
        stack.execute(RemoveNodeCommand(a))
        assertEquals(listOf("b"), scene.root.children.map { it.name })
        stack.undo()
        assertTrue(scene.root.children.contains(a))
    }

    @Test fun `composite undoes in reverse`() {
        val scene = Scene("s")
        val stack = CommandStack()
        stack.execute(
            CompositeCommand(
                "Add two",
                listOf(
                    AddNodeCommand(scene.root, SceneNode("x")),
                    AddNodeCommand(scene.root, SceneNode("y")),
                ),
            ),
        )
        assertEquals(2, scene.root.children.size)
        assertEquals(listOf("Add two"), stack.historyLabels())
        stack.undo()
        assertTrue(scene.root.children.isEmpty())
    }
}
