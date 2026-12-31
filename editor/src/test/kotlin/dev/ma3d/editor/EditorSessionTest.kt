package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EditorSessionTest {
    private fun sampleSession(): EditorSession {
        val scene = Scene("Nivel")
        val player = SceneNode("Player", Transform(position = Vec3(1f, 0f, 0f)))
        player.addChild(SceneNode("Arm"))
        scene.root.addChild(player)
        scene.root.addChild(SceneNode("Enemy"))
        return EditorSession("Demo", scene)
    }

    @Test fun `hierarchy is flattened pre-order with depth path and index path`() {
        val session = sampleSession()
        val entries = session.hierarchy()
        assertEquals(listOf("Root", "Player", "Arm", "Enemy"), entries.map { it.node.name })
        assertEquals(listOf(0, 1, 2, 1), entries.map { it.depth })
        assertEquals(
            listOf("Root", "Root/Player", "Root/Player/Arm", "Root/Enemy"),
            entries.map { it.path },
        )
        assertEquals(listOf(0, 0), entries[2].indexPath)
        assertSame(entries[2].node, session.nodeAt(listOf(0, 0)))
        assertNull(session.nodeAt(listOf(9)))
    }

    @Test fun `selection simple multiple toggle and primary`() {
        val session = sampleSession()
        val player = session.scene.root.children[0]
        val enemy = session.scene.root.children[1]

        session.select(player)
        assertEquals(listOf(player), session.selection)
        session.select(enemy, additive = true)
        assertEquals(listOf(player, enemy), session.selection)
        assertSame(enemy, session.primarySelection)
        session.select(player, additive = true)
        assertSame(player, session.primarySelection)
        assertEquals(2, session.selection.size)
        session.toggleSelect(player)
        assertEquals(listOf(enemy), session.selection)
        session.select(player)
        assertEquals(listOf(player), session.selection)
        session.clearSelection()
        assertTrue(session.selection.isEmpty())
        assertNull(session.inspector())
    }

    @Test fun `selecting a foreign node is rejected`() {
        val session = sampleSession()
        assertFailsWith<IllegalArgumentException> { session.select(SceneNode("Ghost")) }
    }

    @Test fun `inspector exposes name path transform and validation rejects bad edits`() {
        val session = sampleSession()
        val player = session.scene.root.children[0]
        session.select(player)
        val state = session.inspector()!!
        assertEquals("Player", state.nodeName)
        assertEquals("Root/Player", state.path)
        assertEquals(1, state.depth)
        assertFalse(state.isRoot)
        assertEquals(1, state.childCount)
        assertEquals(Vec3(1f, 0f, 0f), state.transform.position)

        assertFailsWith<IllegalArgumentException> { session.renameNode(player, "   ") }
        assertFailsWith<IllegalArgumentException> {
            session.setNodeTransform(player, Transform(position = Vec3(Float.NaN, 0f, 0f)))
        }
        assertFailsWith<IllegalArgumentException> {
            session.setNodeTransform(player, Transform(rotation = Quat(0f, 0f, 0f, 0f)))
        }
        assertFailsWith<IllegalArgumentException> {
            session.moveNode(player, Vec3(Float.POSITIVE_INFINITY, 0f, 0f))
        }
        assertFailsWith<IllegalArgumentException> { session.renameNode(session.scene.root, "X") }
        assertFailsWith<IllegalArgumentException> { session.moveNode(session.scene.root, Vec3.ONE) }
        assertFailsWith<IllegalArgumentException> { session.deleteNode(session.scene.root) }
        assertFalse(session.canUndo)
    }

    @Test fun `inspector float fields parse and reject non-finite text`() {
        assertEquals(2.5f, InspectorValidation.parseFloatField(" 2.5 ", "Position X"))
        assertFailsWith<IllegalArgumentException> {
            InspectorValidation.parseFloatField("NaN", "Position X")
        }
        assertFailsWith<IllegalArgumentException> {
            InspectorValidation.parseFloatField("Infinity", "Position X")
        }
        assertFailsWith<IllegalArgumentException> {
            InspectorValidation.parseFloatField("abc", "Position X")
        }
        assertFailsWith<IllegalArgumentException> {
            InspectorValidation.parseFloatField("", "Position X")
        }
    }

    @Test fun `move goes through command stack with undo redo and dirty tracking`() {
        val session = sampleSession()
        val player = session.scene.root.children[0]
        assertFalse(session.isSceneDirty())

        session.moveNode(player, Vec3(2f, 3f, 0f))
        assertEquals(Vec3(3f, 3f, 0f), player.localTransform.position)
        assertTrue(session.isSceneDirty())
        assertEquals("Transform 'Player'", session.undo())
        assertEquals(Vec3(1f, 0f, 0f), player.localTransform.position)
        assertFalse(session.isSceneDirty())
        assertEquals("Transform 'Player'", session.redo())
        assertEquals(Vec3(3f, 3f, 0f), player.localTransform.position)
        session.saveSceneText()
        assertFalse(session.isSceneDirty())
    }

    @Test fun `move selected is one undoable unit and skips root`() {
        val session = sampleSession()
        val player = session.scene.root.children[0]
        val enemy = session.scene.root.children[1]
        session.selectNodes(listOf(session.scene.root, player, enemy))
        assertEquals(2, session.moveSelected(Vec3(0f, 5f, 0f)))
        assertEquals(Vec3(1f, 5f, 0f), player.localTransform.position)
        assertEquals(Vec3(0f, 5f, 0f), enemy.localTransform.position)
        session.undo()
        assertEquals(Vec3(1f, 0f, 0f), player.localTransform.position)
        assertEquals(Vec3.ZERO, enemy.localTransform.position)
        assertFalse(session.canUndo)
    }

    @Test fun `rename remaps selection and undo prunes it`() {
        val session = sampleSession()
        val player = session.scene.root.children[0]
        session.select(player)
        val renamed = session.renameSelected("  Hero  ")!!
        assertEquals("Hero", renamed.name)
        assertSame(renamed, session.primarySelection)
        assertEquals(
            listOf("Hero", "Enemy"),
            session.scene.root.children
                .map { it.name },
        )
        assertEquals(listOf("Arm"), renamed.children.map { it.name })

        session.undo()
        assertEquals(
            listOf("Player", "Enemy"),
            session.scene.root.children
                .map { it.name },
        )
        assertTrue(session.selection.isEmpty())

        val depthBefore = session.commands.undoDepth
        assertSame(session.scene.root.children[0], session.renameNode(session.scene.root.children[0], "Player"))
        assertEquals(depthBefore, session.commands.undoDepth)
    }

    @Test fun `delete restores sibling index on undo`() {
        val session = sampleSession()
        val extra = session.addNode(session.scene.root, "Extra")
        assertSame(extra, session.primarySelection)
        val enemy = session.scene.root.children[1]
        session.deleteNode(enemy)
        assertEquals(
            listOf("Player", "Extra"),
            session.scene.root.children
                .map { it.name },
        )
        session.undo()
        assertEquals(
            listOf("Player", "Enemy", "Extra"),
            session.scene.root.children
                .map { it.name },
        )
    }

    @Test fun `delete selected removes subtrees once and skips root`() {
        val session = sampleSession()
        val player = session.scene.root.children[0]
        val arm = player.children[0]
        session.selectNodes(listOf(session.scene.root, player, arm))
        assertEquals(1, session.deleteSelected())
        assertEquals(
            listOf("Enemy"),
            session.scene.root.children
                .map { it.name },
        )
        assertEquals(listOf(session.scene.root), session.selection)
        session.undo()
        assertEquals(
            listOf("Player", "Enemy"),
            session.scene.root.children
                .map { it.name },
        )
        assertEquals(
            listOf("Arm"),
            session.scene.root.children[0]
                .children
                .map { it.name },
        )
    }

    @Test fun `reparent moves node undo restores and cycles are rejected`() {
        val session = sampleSession()
        val player = session.scene.root.children[0]
        val arm = player.children[0]
        val enemy = session.scene.root.children[1]

        assertTrue(session.reparentNode(arm, enemy))
        assertEquals(listOf("Arm"), enemy.children.map { it.name })
        assertTrue(player.children.isEmpty())
        session.undo()
        assertEquals(listOf("Arm"), player.children.map { it.name })

        assertFailsWith<IllegalArgumentException> { session.reparentNode(player, arm) }
        assertFailsWith<IllegalArgumentException> { session.reparentNode(player, player) }
        assertFalse(session.reparentNode(player, session.scene.root, index = 0))
    }

    @Test fun `open scene clears selection and history`() {
        val session = sampleSession()
        val player = session.scene.root.children[0]
        session.select(player)
        session.moveNode(player, Vec3.ONE)
        session.openProject("Otro", Scene("Nueva"))
        assertEquals("Otro", session.projectName)
        assertEquals("Nueva", session.scene.name)
        assertTrue(session.selection.isEmpty())
        assertFalse(session.canUndo)
        assertFalse(session.isSceneDirty())
    }

    @Test fun `duplicate clones next to source with unique names`() {
        val session = sampleSession()
        val player = session.scene.root.children[0]
        val clone = session.duplicateNode(player)
        assertEquals("Player (2)", clone.name)
        assertEquals(listOf("Arm (2)"), clone.children.map { it.name })
        assertEquals(
            listOf("Player", "Player (2)", "Enemy"),
            session.scene.root.children
                .map { it.name },
        )
        assertSame(clone, session.primarySelection)
        session.undo()
        assertEquals(
            listOf("Player", "Enemy"),
            session.scene.root.children
                .map { it.name },
        )
    }
}
