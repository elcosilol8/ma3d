package dev.ma3d.editor.gui

import dev.ma3d.editor.GizmoMode
import dev.ma3d.editor.KeyChord
import dev.ma3d.editor.PlayState
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * GUI-layer state tests: selection, inspector edits and undo/redo exercised
 * through [EditorGuiState] exactly as the Compose panels drive it.
 */
public class EditorGuiStateTest {
    private fun newState(): EditorGuiState = EditorGuiState()

    @Test
    public fun demoSceneOpensWithPlayerSelected() {
        val state = newState()
        assertEquals("Player", state.primarySelection()?.name)
        assertEquals("Demo Level", state.session.scene.name)
        assertTrue(state.session.scene.nodeCount() >= 25)
        assertFalse(state.session.isSceneDirty())
    }

    @Test
    public fun selectionAndMultiSelection() {
        val state = newState()
        val crate =
            state.session.scene.root
                .findByName("Crate_A")!!
        val barrel =
            state.session.scene.root
                .findByName("Barrel")!!
        state.selectNode(crate)
        assertEquals(listOf("Crate_A"), state.selection().map { it.name })
        state.toggleNode(barrel)
        assertEquals(2, state.selection().size)
        assertTrue(state.isSelected(crate))
        state.toggleNode(crate)
        assertEquals(listOf("Barrel"), state.selection().map { it.name })
        state.clearSelection()
        assertNull(state.primarySelection())
        assertNull(state.inspector())
    }

    @Test
    public fun inspectorEditAppliesAndUndoes() {
        val state = newState()
        val player = state.primarySelection()!!
        val before = player.localTransform.position
        assertTrue(state.editTransformField("position.x", "2.5"))
        assertEquals(2.5f, player.localTransform.position.x)
        assertTrue(state.session.canUndo)
        assertTrue(state.session.isSceneDirty())
        state.undo()
        assertEquals(before.x, player.localTransform.position.x)
        state.redo()
        assertEquals(2.5f, player.localTransform.position.x)
    }

    @Test
    public fun inspectorRejectsInvalidNumbers() {
        val state = newState()
        val player = state.primarySelection()!!
        val before = player.localTransform
        assertFalse(state.editTransformField("position.y", "not-a-number"))
        assertFalse(state.editTransformField("position.y", "NaN"))
        assertFalse(state.editTransformField("position.y", ""))
        assertFalse(state.editTransformField("bogus.field", "1"))
        assertEquals(before, player.localTransform)
        assertFalse(state.session.canUndo)
        val errors = state.console.filter(setOf(LogSeverity.Error))
        assertTrue(errors.isNotEmpty())
    }

    @Test
    public fun rootTransformIsLockedInInspector() {
        val state = newState()
        state.selectNode(state.session.scene.root)
        assertFalse(state.editTransformField("position.x", "5"))
        assertEquals(Vec3.ZERO, state.session.scene.root.localTransform.position)
    }

    @Test
    public fun addDuplicateDeleteFlowThroughUndoStack() {
        val state = newState()
        val countBefore = state.session.scene.nodeCount()
        val added = state.addNode("Turret")
        assertNotNull(added)
        assertEquals("Turret", state.primarySelection()?.name)
        assertEquals(countBefore + 1, state.session.scene.nodeCount())
        state.duplicateSelected()
        assertEquals(countBefore + 2, state.session.scene.nodeCount())
        state.deleteSelected()
        assertEquals(countBefore + 1, state.session.scene.nodeCount())
        state.undo()
        assertEquals(countBefore + 2, state.session.scene.nodeCount())
        state.undo()
        assertEquals(countBefore + 1, state.session.scene.nodeCount())
        state.undo()
        assertEquals(countBefore, state.session.scene.nodeCount())
    }

    @Test
    public fun uniqueNamesAreGenerated() {
        val state = newState()
        val first = state.addNode("Node")!!
        val second = state.addNode("Node")!!
        assertEquals("Node", first.name)
        assertEquals("Node_2", second.name)
    }

    @Test
    public fun renameThroughGuiLayer() {
        val state = newState()
        state.renameSelected("Hero")
        assertEquals("Hero", state.primarySelection()?.name)
        state.undo()
        // Undoing a rename swaps the node instance back; selection is pruned
        // by the session, but the scene must contain the old name again.
        assertNotNull(
            state.session.scene.root
                .findByName("Player"),
        )
        state.redo()
        assertNotNull(
            state.session.scene.root
                .findByName("Hero"),
        )
    }

    @Test
    public fun playStopRestoresScene() {
        val state = newState()
        val player = state.primarySelection()!!
        val before = player.localTransform.position
        state.play()
        assertEquals(PlayState.Playing, state.session.playState)
        state.editTransformField("position.x", "9")
        state.stop()
        assertEquals(PlayState.Stopped, state.session.playState)
        val restored =
            state.session.scene.root
                .findByName("Player")!!
        assertEquals(before.x, restored.localTransform.position.x)
        assertNull(state.primarySelection())
    }

    @Test
    public fun gizmoDragCommitsOneUndoableCommand() {
        val state = newState()
        val player = state.primarySelection()!!
        val start = player.localTransform
        state.setTool(GizmoMode.TRANSLATE)
        state.gizmoDrag(start, dev.ma3d.editor.GizmoAxis.FREE, Vec3(1f, 0.5f, 0f))
        assertEquals(start.position.x + 1f, player.localTransform.position.x)
        assertEquals(1, state.session.commands.undoDepth)
        state.undo()
        assertEquals(start.position, player.localTransform.position)
    }

    @Test
    public fun snapToggleConfiguresGizmo() {
        val state = newState()
        assertFalse(state.snapEnabled)
        state.toggleSnap()
        assertTrue(state.snapEnabled)
        assertEquals(0.25f, state.gizmo.snapStep)
        assertEquals(15f, state.gizmo.angleSnapDegrees)
        state.toggleSnap()
        assertEquals(0f, state.gizmo.snapStep)
    }

    @Test
    public fun hierarchyFilterAndCollapse() {
        val state = newState()
        val all = state.visibleHierarchy().size
        state.setHierarchyFilter("crate")
        val filtered = state.visibleHierarchy()
        assertTrue(filtered.isNotEmpty())
        assertTrue(filtered.all { it.path.lowercase().contains("crate") })
        state.setHierarchyFilter("")
        assertEquals(all, state.visibleHierarchy().size)
        state.collapseAll()
        assertTrue(state.visibleHierarchy().size < all)
        state.expandAll()
        assertEquals(all, state.visibleHierarchy().size)
    }

    @Test
    public fun groupSelectionReparentsUnderGroup() {
        val state = newState()
        val crateA =
            state.session.scene.root
                .findByName("Crate_A")!!
        val crateB =
            state.session.scene.root
                .findByName("Crate_B")!!
        state.session.selectNodes(listOf(crateA, crateB))
        state.groupSelection()
        val group = state.primarySelection()!!
        assertEquals("Group", group.name)
        assertEquals(setOf("Crate_A", "Crate_B"), group.children.map { it.name }.toSet())
    }

    @Test
    public fun actionDispatchAndEnablement() {
        val state = newState()
        assertFalse(state.isEnabled(EditorAction.Undo))
        assertFalse(state.isEnabled(EditorAction.Stop))
        assertTrue(state.isEnabled(EditorAction.Play))
        state.dispatch(EditorAction.AddMesh)
        assertTrue(state.isEnabled(EditorAction.Undo))
        assertEquals("Mesh", state.primarySelection()?.name)
        state.dispatch(EditorAction.Undo)
        assertNull(
            state.session.scene.root
                .findByName("Mesh"),
        )
        state.dispatch(EditorAction.Play)
        assertEquals(PlayState.Playing, state.session.playState)
        assertFalse(state.isEnabled(EditorAction.NewScene))
        state.dispatch(EditorAction.Stop)
        assertEquals(PlayState.Stopped, state.session.playState)
    }

    @Test
    public fun hostActionsAreForwarded() {
        val state = newState()
        assertEquals(EditorGuiState.HOST_ACTION, state.dispatch(EditorAction.Quit))
        assertEquals(EditorGuiState.HOST_ACTION, state.dispatch(EditorAction.OpenScene))
        assertEquals(EditorGuiState.HOST_ACTION, state.dispatch(EditorAction.SaveSceneAs))
        // Save without a file is also a host action (Save As dialog).
        assertEquals(EditorGuiState.HOST_ACTION, state.dispatch(EditorAction.SaveScene))
    }

    @Test
    public fun keyboardChordsDriveActionsAndWorkflow() {
        val state = newState()
        assertTrue(state.handleChord(KeyChord("d", ctrl = true)))
        assertEquals(1, state.session.commands.undoDepth)
        assertTrue(state.handleChord(KeyChord("z", ctrl = true)))
        assertEquals(0, state.session.commands.undoDepth)
        assertTrue(state.handleChord(KeyChord("w")))
        assertEquals(GizmoMode.TRANSLATE, state.tool())
        assertTrue(state.handleChord(KeyChord("e")))
        assertEquals(GizmoMode.ROTATE, state.tool())
        // Arrow keys fall through to the headless keyboard workflow.
        val before = state.primarySelection()?.name
        assertTrue(state.handleChord(KeyChord("arrowdown")))
        assertTrue(state.primarySelection()?.name != before)
        assertFalse(state.handleChord(KeyChord("F9".lowercase())))
    }

    @Test
    public fun consoleCommands() {
        val state = newState()
        val countBefore = state.session.scene.nodeCount()
        state.executeConsoleCommand("add Watchtower")
        assertEquals(countBefore + 1, state.session.scene.nodeCount())
        state.executeConsoleCommand("select Crate_A")
        assertEquals("Crate_A", state.primarySelection()?.name)
        state.executeConsoleCommand("undo")
        state.executeConsoleCommand("bogus-command")
        val errors = state.console.filter(setOf(LogSeverity.Error))
        assertTrue(errors.any { it.text.contains("Unknown command") })
        state.executeConsoleCommand("layout")
        assertTrue(state.console.all().any { it.text.contains("viewport") })
        state.executeConsoleCommand("clear")
        assertEquals(0, state.console.size)
    }

    @Test
    public fun panelTogglingThroughState() {
        val state = newState()
        assertTrue(state.dock.isVisible(EditorPanel.Console))
        state.togglePanel(EditorPanel.Console)
        assertFalse(state.dock.isVisible(EditorPanel.Console))
        state.togglePanel(EditorPanel.Project)
        assertTrue(state.dock.isVisible(EditorPanel.Project))
        state.resetLayout()
        assertTrue(state.dock.isVisible(EditorPanel.Console))
        assertFalse(state.dock.isVisible(EditorPanel.Project))
    }

    @Test
    public fun frameSelectionMovesCameraTarget() {
        val state = newState()
        val player = state.primarySelection()!!
        state.frameSelection()
        val target = state.camera.target
        assertTrue(target.distanceTo(player.worldPosition()) < 2f)
        state.frameAll()
        assertTrue(state.camera.distance > 5f)
    }

    @Test
    public fun revisionBumpsOnEveryMutation() {
        val state = newState()
        var last = state.revision

        fun assertBumped() {
            assertTrue(state.revision > last, "revision should increase")
            last = state.revision
        }
        state.selectNode(state.session.scene.root)
        assertBumped()
        state.toggleGrid()
        assertBumped()
        state.setCamera(state.camera.orbit(5f, 0f))
        assertBumped()
        state.seekTimeline(1.0)
        assertBumped()
        assertEquals(1.0, state.timeline.playheadSeconds)
    }

    @Test
    public fun saveAndLoadRoundTripThroughState() {
        val state = newState()
        state.addNode("SavedNode")
        val text = state.saveSceneText()
        assertFalse(state.session.isSceneDirty())
        val other = newState()
        other.session.loadSceneText(text)
        assertNotNull(
            other.session.scene.root
                .findByName("SavedNode"),
        )
    }

    @Test
    public fun transformResetAndMove() {
        val state = newState()
        val player = state.primarySelection()!!
        state.moveSelected(Vec3(0f, 2f, 0f))
        assertEquals(2f, player.localTransform.position.y)
        state.setSelectedTransform(Transform.IDENTITY)
        assertEquals(Transform.IDENTITY, player.localTransform)
        state.undo()
        assertEquals(2f, player.localTransform.position.y)
    }
}
