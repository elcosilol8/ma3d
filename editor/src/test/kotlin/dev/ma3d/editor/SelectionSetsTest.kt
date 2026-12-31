package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class SelectionSetsTest {
    private fun buildSession(): EditorSession {
        val scene = Scene("Test")
        val props = SceneNode("Props")
        scene.root.addChild(props)
        for (name in listOf("Crate_A", "Crate_B", "Barrel", "Barrel_2")) {
            props.addChild(SceneNode(name, Transform(position = Vec3.ONE)))
        }
        val player = SceneNode("Player")
        scene.root.addChild(player)
        player.addChild(SceneNode("Head"))
        player.addChild(SceneNode("Arm_L"))
        return EditorSession(scene = scene)
    }

    @Test
    public fun saveAndRecallSet() {
        val session = buildSession()
        val sets = SelectionSets(session)
        val crateA = session.scene.root.findByName("Crate_A")!!
        val barrel = session.scene.root.findByName("Barrel")!!
        session.selectNodes(listOf(crateA, barrel))
        val saved = sets.saveCurrent("props")
        assertEquals(2, saved?.size)
        session.clearSelection()
        assertEquals(2, sets.recall("props"))
        assertEquals(listOf(crateA, barrel), session.selection)
        assertEquals(-1, sets.recall("missing"))
        // Additive recall unions.
        val head = session.scene.root.findByName("Head")!!
        session.select(head)
        assertEquals(2, sets.recall("props", additive = true))
        assertEquals(3, session.selection.size)
    }

    @Test
    public fun emptySelectionDoesNotSave() {
        val session = buildSession()
        val sets = SelectionSets(session)
        assertEquals(null, sets.saveCurrent("empty"))
        assertEquals(0, sets.size)
    }

    @Test
    public fun setPrunesDeletedMembers() {
        val session = buildSession()
        val sets = SelectionSets(session)
        val crateA = session.scene.root.findByName("Crate_A")!!
        val crateB = session.scene.root.findByName("Crate_B")!!
        session.selectNodes(listOf(crateA, crateB))
        sets.saveCurrent("crates")
        session.select(crateA)
        session.deleteSelected()
        assertEquals(1, sets.recall("crates"))
        assertEquals(listOf(crateB), session.selection)
    }

    @Test
    public fun renameAndDeleteSet() {
        val session = buildSession()
        val sets = SelectionSets(session)
        session.select(session.scene.root.findByName("Player")!!)
        sets.saveCurrent("hero")
        assertTrue(sets.rename("hero", "player"))
        assertEquals(listOf("player"), sets.names())
        assertFalse(sets.rename("player", "player") && sets.size != 1)
        assertTrue(sets.delete("player"))
        assertFalse(sets.delete("player"))
    }

    @Test
    public fun invertGrowShrink() {
        val session = buildSession()
        val sets = SelectionSets(session)
        val player = session.scene.root.findByName("Player")!!
        session.select(player)
        val grown = sets.growSelection()
        // Player + Head + Arm_L (root never joins).
        assertEquals(3, grown)
        val shrunk = sets.shrinkSelection()
        assertEquals(2, shrunk)
        assertTrue(session.selection.none { it === player })
        val inverted = sets.invertSelection()
        assertTrue(inverted > 0)
        assertTrue(session.selection.none { it.name == "Head" })
        assertTrue(session.selection.any { it.name == "Crate_A" })
    }

    @Test
    public fun selectByPatternAndSimilar() {
        val session = buildSession()
        val sets = SelectionSets(session)
        assertEquals(2, sets.selectByNamePattern("crate*"))
        assertEquals(setOf("Crate_A", "Crate_B"), session.selection.map { it.name }.toSet())
        assertEquals(0, sets.selectByNamePattern("nope*"))
        // Zero matches keep the previous selection by default.
        assertEquals(2, session.selection.size)
        session.select(session.scene.root.findByName("Barrel_2")!!)
        assertEquals(2, sets.selectSimilar())
        assertEquals(setOf("Barrel", "Barrel_2"), session.selection.map { it.name }.toSet())
        assertEquals("barrel", SelectionSets.nameStem("Barrel_2"))
        assertEquals("crate_a", SelectionSets.nameStem("Crate_A"))
        assertEquals("node", SelectionSets.nameStem("Node (3)"))
    }

    @Test
    public fun structuralSelectors() {
        val session = buildSession()
        val sets = SelectionSets(session)
        val head = session.scene.root.findByName("Head")!!
        session.select(head)
        assertEquals(2, sets.selectSiblings())
        assertEquals(1, sets.selectParents())
        assertEquals("Player", session.primarySelection?.name)
        assertEquals(2, sets.selectDescendants())
        val leaves = sets.selectLeaves()
        assertEquals(6, leaves)
        assertEquals(2, sets.selectAtDepth(1))
    }

    @Test
    public fun selectionHistoryBackForward() {
        val session = buildSession()
        val history = SelectionHistory(session)
        val crateA = session.scene.root.findByName("Crate_A")!!
        val barrel = session.scene.root.findByName("Barrel")!!
        val player = session.scene.root.findByName("Player")!!
        session.select(crateA)
        history.record()
        session.select(barrel)
        history.record()
        session.select(player)
        history.record()
        // Duplicate record is a no-op.
        history.record()
        assertEquals(3, history.size)
        assertEquals(1, history.back())
        assertEquals(listOf(barrel), session.selection)
        assertEquals(1, history.back())
        assertEquals(listOf(crateA), session.selection)
        assertEquals(-1, history.back())
        assertEquals(1, history.forward())
        assertEquals(listOf(barrel), session.selection)
        // Recording after going back truncates the forward branch.
        session.select(player)
        history.record()
        assertFalse(history.canGoForward)
        assertEquals(3, history.size)
    }
}
