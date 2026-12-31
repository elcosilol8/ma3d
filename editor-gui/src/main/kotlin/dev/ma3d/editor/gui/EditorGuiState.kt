package dev.ma3d.editor.gui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import dev.ma3d.core.SceneNode
import dev.ma3d.editor.EditorSession
import dev.ma3d.editor.Gizmo
import dev.ma3d.editor.GizmoAxis
import dev.ma3d.editor.GizmoMode
import dev.ma3d.editor.HierarchyEntry
import dev.ma3d.editor.InspectorState
import dev.ma3d.editor.InspectorValidation
import dev.ma3d.editor.KeyChord
import dev.ma3d.editor.KeyboardWorkflow
import dev.ma3d.editor.MaterialGraph
import dev.ma3d.editor.PlayState
import dev.ma3d.editor.ProfilerModel
import dev.ma3d.editor.ProjectBrowser
import dev.ma3d.editor.Timeline
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import java.nio.file.Path

/**
 * Observable state for the editor window: the single bridge between Compose
 * and the headless editor models.
 *
 * Design rules:
 * - The [EditorSession] owns the scene, selection and undo history. This
 *   class never mutates scene nodes directly; every edit goes through the
 *   session so it lands on the command stack and is undoable.
 * - Compose recomposition is driven by [revision]: every mutating operation
 *   bumps it, and the root composable reads it. Panels are pure functions of
 *   this state, which keeps the whole GUI deterministic for headless
 *   captures (no hidden `remember` state that differs between runs).
 * - Failures are reported to the console log instead of throwing through
 *   the UI: a bad inspector value or an illegal edit (renaming the root)
 *   becomes a red console line and leaves the scene untouched.
 */
@Suppress("TooManyFunctions") // one facade over session/dock/console/camera by design
public class EditorGuiState(
    public val session: EditorSession = DemoScene.buildSession(),
    public val timeline: Timeline = DemoScene.buildTimeline(),
    public val materialGraph: MaterialGraph = DemoScene.buildMaterialGraph(),
    public val projectBrowser: ProjectBrowser = ProjectBrowser(DemoScene.buildProjectEntries()),
) {
    /** Docking arrangement of the window. */
    public val dock: GuiDockLayout = GuiDockLayout()

    /** Console lines shown in the console panel. */
    public val console: ConsoleLog = ConsoleLog()

    /** Gizmo model shared by toolbar and viewport dragging. */
    public val gizmo: Gizmo = Gizmo()

    /** Profiler samples shown in the profiler panel. */
    public val profiler: ProfilerModel = ProfilerModel()

    private val keyboard: KeyboardWorkflow = KeyboardWorkflow(session)

    /** Monotonic change counter; reading it subscribes a composable. */
    public var revision: Int by mutableIntStateOf(0)
        private set

    /** Viewport orbit camera. */
    public var camera: OrbitCamera = OrbitCamera()
        private set

    /** Whether the ground grid is drawn in the viewport. */
    public var showGrid: Boolean = true
        private set

    /** Whether node name labels are drawn in the viewport. */
    public var showLabels: Boolean = true
        private set

    /** Whether gizmo dragging snaps (0.25 world units / 15 degrees). */
    public var snapEnabled: Boolean = false
        private set

    /** Hierarchy search text (empty shows the whole tree). */
    public var hierarchyFilter: String = ""
        private set

    /** Console severity filter; null shows every severity. */
    public var consoleSeverities: Set<LogSeverity>? = null
        private set

    /** Console substring filter. */
    public var consoleQuery: String = ""
        private set

    /** Project browser search text. */
    public var projectQuery: String = ""
        private set

    /** Selected material graph node id, if any. */
    public var selectedMaterialNode: Int? = null
        private set

    /** Last status-bar message (most recent action result). */
    public var statusMessage: String = "Ready"
        private set

    /** True while the shortcuts overlay is open. */
    public var showShortcuts: Boolean = false
        private set

    /** True while the about overlay is open. */
    public var showAbout: Boolean = false
        private set

    /** Node being renamed through the rename dialog, if any. */
    public var renameTarget: SceneNode? = null
        private set

    /** File the scene was last saved to / loaded from, if any. */
    public var sceneFile: Path? = null
        private set

    /** Hierarchy rows collapsed by the user, keyed by index path. */
    private val collapsedPaths: MutableSet<List<Int>> = mutableSetOf()

    init {
        DemoScene.seedConsole(console)
        seedProfiler()
        expandAll()
    }

    private fun seedProfiler() {
        // Deterministic synthetic samples so the profiler panel and captures
        // show realistic rolling stats without a running engine loop.
        val scopes =
            listOf(
                "frame" to 8.4,
                "update" to 2.1,
                "physics" to 1.6,
                "render" to 4.2,
                "rotlang-vm" to 0.7,
                "audio" to 0.3,
            )
        for ((scope, base) in scopes) {
            for (i in 0 until 60) {
                val wave = kotlin.math.sin(i * 0.35 + base) * base * 0.12
                profiler.record(scope, base + wave)
            }
        }
    }

    private fun bump() {
        revision++
    }

    /** Forces a recomposition after an external model change (e.g. a log line). */
    public fun refresh() {
        bump()
    }

    private fun status(message: String) {
        statusMessage = message
    }

    // ----- read models for panels -----

    /** Flattened hierarchy rows honouring collapse state and the filter. */
    public fun visibleHierarchy(): List<HierarchyEntry> {
        val entries = session.hierarchy()
        val filter = hierarchyFilter.trim().lowercase()
        if (filter.isNotEmpty()) {
            return entries.filter { entry ->
                entry.node.name
                    .lowercase()
                    .contains(filter) ||
                    entry.path.lowercase().contains(filter)
            }
        }
        return entries.filter { entry -> !isHiddenByCollapse(entry) }
    }

    private fun isHiddenByCollapse(entry: HierarchyEntry): Boolean {
        // A row is hidden when any ancestor index path is collapsed.
        for (length in 0 until entry.indexPath.size) {
            if (entry.indexPath.subList(0, length) in collapsedPaths) return true
        }
        return false
    }

    /** True when the row at [indexPath] is collapsed. */
    public fun isCollapsed(indexPath: List<Int>): Boolean = indexPath in collapsedPaths

    /** True when [node] has children that can be collapsed/expanded. */
    public fun hasChildren(node: SceneNode): Boolean = node.children.isNotEmpty()

    /** Inspector read model for the primary selection. */
    public fun inspector(): InspectorState? = session.inspector()

    /** Primary selected node, if any. */
    public fun primarySelection(): SceneNode? = session.primarySelection

    /** All selected nodes in selection order. */
    public fun selection(): List<SceneNode> = session.selection

    /** True when [node] is part of the selection (identity). */
    public fun isSelected(node: SceneNode): Boolean = session.selection.any { it === node }

    /** Scene display name with a dirty marker, for title/status bars. */
    public fun sceneTitle(): String = session.scene.name + if (session.isSceneDirty()) " *" else ""

    /** Window title: project, scene and play state. */
    public fun windowTitle(): String {
        val play = if (session.playState == PlayState.Playing) " [Playing]" else ""
        return "Ma3d Editor — ${session.projectName} / ${sceneTitle()}$play"
    }

    // ----- selection and hierarchy -----

    /** Selects [node]; [additive] extends the selection (Ctrl+click). */
    public fun selectNode(
        node: SceneNode,
        additive: Boolean = false,
    ) {
        runGuarded("Select") {
            session.select(node, additive)
            status("Selected ${node.name}")
        }
        bump()
    }

    /** Toggles [node] in the selection (Ctrl+click on a selected row). */
    public fun toggleNode(node: SceneNode) {
        runGuarded("Toggle selection") { session.toggleSelect(node) }
        bump()
    }

    /** Clears the selection. */
    public fun clearSelection() {
        session.clearSelection()
        status("Selection cleared")
        bump()
    }

    /** Collapses or expands the hierarchy row at [indexPath]. */
    public fun toggleCollapsed(indexPath: List<Int>) {
        if (!collapsedPaths.remove(indexPath)) {
            collapsedPaths.add(indexPath)
        }
        bump()
    }

    /** Expands every hierarchy row. */
    public fun expandAll() {
        collapsedPaths.clear()
        bump()
    }

    /** Collapses every row below the root's children. */
    public fun collapseAll() {
        collapsedPaths.clear()
        for (entry in session.hierarchy()) {
            if (entry.depth >= 1 && entry.node.children.isNotEmpty()) {
                collapsedPaths.add(entry.indexPath)
            }
        }
        bump()
    }

    /** Sets the hierarchy search filter. */
    public fun setHierarchyFilter(filter: String) {
        hierarchyFilter = filter
        bump()
    }

    // ----- scene edits (all undoable through the session) -----

    /** Adds a node under the primary selection (or the root) and selects it. */
    public fun addNode(name: String = "Node"): SceneNode? {
        val parent = session.primarySelection ?: session.scene.root
        return addNodeUnder(parent, name)
    }

    /** Adds a node under [parent] with a scene-unique name. */
    public fun addNodeUnder(
        parent: SceneNode,
        name: String,
        transform: Transform = Transform.IDENTITY,
    ): SceneNode? {
        var created: SceneNode? = null
        runGuarded("Add node") {
            created = session.addNode(parent, uniqueName(name), transform)
            console.success("Added '${created?.name}' under '${parent.name}'")
            status("Added ${created?.name}")
        }
        bump()
        return created
    }

    /** Adds a preset node kind (light/camera/mesh) with sensible defaults. */
    public fun addPreset(kind: String): SceneNode? {
        val parent = session.primarySelection ?: session.scene.root
        val (name, transform) =
            when (kind.lowercase()) {
                "light" -> "PointLight" to Transform(position = Vec3(0f, 3f, 0f))
                "camera" ->
                    "Camera" to
                        Transform(
                            position = Vec3(0f, 2f, 6f),
                            rotation = Quat.axisAngle(Vec3.UNIT_X, -0.2f),
                            scale = Vec3(0.5f, 0.35f, 0.8f),
                        )
                "mesh" -> "Mesh" to Transform(position = Vec3(0f, 0.5f, 0f))
                else -> "Node" to Transform.IDENTITY
            }
        return addNodeUnder(parent, name, transform)
    }

    /** Deletes the selected subtrees as one undoable unit. */
    public fun deleteSelected() {
        runGuarded("Delete") {
            val deleted = session.deleteSelected()
            if (deleted > 0) {
                console.info("Deleted $deleted node subtree(s)")
                status("Deleted $deleted node(s)")
            } else {
                status("Nothing to delete")
            }
        }
        bump()
    }

    /** Duplicates the primary selection next to itself. */
    public fun duplicateSelected() {
        val node = session.primarySelection
        if (node == null) {
            status("Nothing selected to duplicate")
            bump()
            return
        }
        runGuarded("Duplicate") {
            val clone = session.duplicateNode(node)
            console.success("Duplicated '${node.name}' as '${clone.name}'")
            status("Duplicated ${node.name}")
        }
        bump()
    }

    /** Renames the primary selection; blank/root renames are reported, not thrown. */
    public fun renameSelected(newName: String) {
        val node = session.primarySelection ?: return
        runGuarded("Rename") {
            val renamed = session.renameNode(node, newName)
            console.info("Renamed '${node.name}' to '${renamed.name}'")
            status("Renamed to ${renamed.name}")
        }
        renameTarget = null
        bump()
    }

    /** Opens the rename dialog for the primary selection. */
    public fun beginRename() {
        val node = session.primarySelection
        if (node == null || node === session.scene.root) {
            status("Select a non-root node to rename")
        } else {
            renameTarget = node
        }
        bump()
    }

    /** Closes the rename dialog without changes. */
    public fun cancelRename() {
        renameTarget = null
        bump()
    }

    /**
     * Applies one inspector field edit. [field] is one of
     * `position.x|y|z`, `rotation.x|y|z|w`, `scale.x|y|z`; [text] is the raw
     * field content. Invalid numbers are rejected with a console error and
     * leave the transform untouched. Returns true when the edit applied.
     */
    public fun editTransformField(
        field: String,
        text: String,
    ): Boolean {
        val node = session.primarySelection ?: return false
        if (node === session.scene.root) {
            console.warning("The scene root transform is locked")
            bump()
            return false
        }
        val value =
            try {
                InspectorValidation.parseFloatField(text, field)
            } catch (e: IllegalArgumentException) {
                console.error(e.message ?: "Invalid value for $field")
                status("Invalid $field")
                bump()
                return false
            }
        val current = node.localTransform
        val updated =
            when (field) {
                "position.x" -> current.copy(position = current.position.copy(x = value))
                "position.y" -> current.copy(position = current.position.copy(y = value))
                "position.z" -> current.copy(position = current.position.copy(z = value))
                "rotation.x" -> current.copy(rotation = current.rotation.copy(x = value))
                "rotation.y" -> current.copy(rotation = current.rotation.copy(y = value))
                "rotation.z" -> current.copy(rotation = current.rotation.copy(z = value))
                "rotation.w" -> current.copy(rotation = current.rotation.copy(w = value))
                "scale.x" -> current.copy(scale = current.scale.copy(x = value))
                "scale.y" -> current.copy(scale = current.scale.copy(y = value))
                "scale.z" -> current.copy(scale = current.scale.copy(z = value))
                else -> {
                    console.error("Unknown inspector field '$field'")
                    bump()
                    return false
                }
            }
        var applied = false
        runGuarded("Edit $field") {
            session.setNodeTransform(node, updated)
            status("${node.name} $field = ${formatFloat(value)}")
            applied = true
        }
        bump()
        return applied
    }

    /** Sets the whole local transform of the primary selection (one command). */
    public fun setSelectedTransform(transform: Transform) {
        runGuarded("Set transform") {
            if (session.setSelectedTransform(transform)) {
                status("Transform updated")
            }
        }
        bump()
    }

    /** Resets the primary selection's transform to identity. */
    public fun resetSelectedTransform() {
        setSelectedTransform(Transform.IDENTITY)
    }

    /** Moves the selection by [delta] as one undoable unit. */
    public fun moveSelected(delta: Vec3) {
        runGuarded("Move") {
            val moved = session.moveSelected(delta)
            if (moved > 0) status("Moved $moved node(s)")
        }
        bump()
    }

    /**
     * Applies a viewport gizmo drag to the primary selection: the [Gizmo]
     * model converts the world-space [delta] according to the active tool,
     * axis and snapping, and the result lands on the undo stack as a single
     * transform command. Drags are committed on release by the viewport, so
     * one drag is one undo step.
     */
    public fun gizmoDrag(
        start: Transform,
        axis: GizmoAxis,
        delta: Vec3,
    ) {
        val node = session.primarySelection ?: return
        if (node === session.scene.root) return
        val updated = gizmo.drag(start, axis, delta)
        runGuarded("Gizmo drag") {
            session.setNodeTransform(node, updated)
            status("${gizmo.mode.name.lowercase().replaceFirstChar { it.uppercase() }} ${node.name}")
        }
        bump()
    }

    /** Groups the selection under a new parent node (one undoable composite). */
    public fun groupSelection() {
        val selected = session.selection.filter { it !== session.scene.root }
        if (selected.isEmpty()) {
            status("Select nodes to group")
            bump()
            return
        }
        runGuarded("Group") {
            val parent = selected.first().parent ?: session.scene.root
            val group = session.addNode(parent, uniqueName("Group"))
            for (node in selected) {
                if (node !== group) {
                    session.reparentNode(node, group)
                }
            }
            session.select(group)
            console.success("Grouped ${selected.size} node(s) under '${group.name}'")
            status("Grouped ${selected.size} node(s)")
        }
        bump()
    }

    /** Reparents [node] under [newParent] (hierarchy drag-and-drop target). */
    public fun reparent(
        node: SceneNode,
        newParent: SceneNode,
    ) {
        runGuarded("Reparent") {
            if (session.reparentNode(node, newParent)) {
                console.info("Moved '${node.name}' under '${newParent.name}'")
                status("Reparented ${node.name}")
            }
        }
        bump()
    }

    // ----- undo / redo / play -----

    /** Undoes one command; returns its label or null. */
    public fun undo(): String? {
        val label = session.undo()
        if (label != null) {
            console.info("Undo: $label")
            status("Undo $label")
        } else {
            status("Nothing to undo")
        }
        bump()
        return label
    }

    /** Redoes one command; returns its label or null. */
    public fun redo(): String? {
        val label = session.redo()
        if (label != null) {
            console.info("Redo: $label")
            status("Redo $label")
        } else {
            status("Nothing to redo")
        }
        bump()
        return label
    }

    /** Enters play mode (scene snapshot is taken by the session). */
    public fun play() {
        runGuarded("Play") {
            session.play()
            console.success("Playing '${session.scene.name}' (edits are discarded on Stop)")
            status("Playing")
        }
        bump()
    }

    /** Leaves play mode, restoring the pre-play scene snapshot. */
    public fun stop() {
        runGuarded("Stop") {
            session.stop()
            console.info("Stopped; scene restored to pre-play state")
            status("Stopped")
        }
        bump()
    }

    /** Toggles play/stop. */
    public fun togglePlay() {
        if (session.playState == PlayState.Playing) stop() else play()
    }

    // ----- scene lifecycle -----

    /** Creates a fresh empty scene (stopped mode only). */
    public fun newScene(name: String = "Untitled Scene") {
        runGuarded("New scene") {
            session.newScene(name)
            sceneFile = null
            expandAll()
            console.info("Created scene '${session.scene.name}'")
            status("New scene")
        }
        bump()
    }

    /** Saves the scene to [file] through the session codec. */
    public fun saveSceneTo(file: Path) {
        runGuarded("Save scene") {
            session.saveSceneToFile(file)
            sceneFile = file
            console.success("Saved '${session.scene.name}' to $file")
            status("Saved ${file.fileName}")
        }
        bump()
    }

    /** Loads a scene from [file]; format errors leave the scene untouched. */
    public fun loadSceneFrom(file: Path) {
        runGuarded("Open scene") {
            session.loadSceneFromFile(file)
            sceneFile = file
            expandAll()
            console.success("Opened '${session.scene.name}' from $file")
            status("Opened ${file.fileName}")
        }
        bump()
    }

    /** Encoded scene text (marks the scene clean, like an explicit save). */
    public fun saveSceneText(): String {
        val text = session.saveSceneText()
        bump()
        return text
    }

    // ----- tools, camera, panels -----

    /** Selects the active gizmo tool. */
    public fun setTool(mode: GizmoMode) {
        gizmo.mode = mode
        status("${mode.name.lowercase().replaceFirstChar { it.uppercase() }} tool")
        bump()
    }

    /** Active gizmo tool. */
    public fun tool(): GizmoMode = gizmo.mode

    /** Toggles gizmo snapping (0.25 units, 15 degrees). */
    public fun toggleSnap() {
        snapEnabled = !snapEnabled
        gizmo.snapStep = if (snapEnabled) 0.25f else 0f
        gizmo.angleSnapDegrees = if (snapEnabled) 15f else 0f
        status(if (snapEnabled) "Snapping on (0.25)" else "Snapping off")
        bump()
    }

    /** Toggles the viewport ground grid. */
    public fun toggleGrid() {
        showGrid = !showGrid
        bump()
    }

    /** Toggles viewport node labels. */
    public fun toggleLabels() {
        showLabels = !showLabels
        bump()
    }

    /** Replaces the viewport camera (orbit/pan/dolly gestures). */
    public fun setCamera(newCamera: OrbitCamera) {
        camera = newCamera
        bump()
    }

    /** Frames the primary selection in the viewport. */
    public fun frameSelection() {
        val node = session.primarySelection
        if (node == null) {
            frameAll()
            return
        }
        val sphere = boundingSphere(sceneWorldPositions(node).map { it.second })
        camera = camera.frame(sphere.center, sphere.radius + 1.2f)
        status("Framed ${node.name}")
        bump()
    }

    /** Frames the whole scene in the viewport. */
    public fun frameAll() {
        val sphere = boundingSphere(sceneWorldPositions(session.scene.root).map { it.second })
        camera = camera.frame(sphere.center, sphere.radius)
        status("Framed scene")
        bump()
    }

    /** Shows/hides a dock panel (viewport always stays). */
    public fun togglePanel(panel: EditorPanel) {
        val visible = dock.togglePanel(panel)
        status("${panel.title} ${if (visible) "shown" else "hidden"}")
        bump()
    }

    /** Activates a tab in the bottom tab group. */
    public fun activatePanelTab(panel: EditorPanel) {
        if (dock.activateTab(panel.id)) {
            bump()
        }
    }

    /** Restores the default docking arrangement. */
    public fun resetLayout() {
        dock.resetToDefault()
        status("Layout reset")
        bump()
    }

    /** Drags a dock splitter to a window coordinate (see [GuiDockLayout]). */
    public fun dragSplitter(
        splitter: Splitter,
        position: Float,
    ) {
        dock.dragSplitter(splitter.path, splitter.splitRect, position)
        bump()
    }

    // ----- console / project / material / timeline -----

    /** Sets the console severity filter (null = all). */
    public fun setConsoleSeverities(severities: Set<LogSeverity>?) {
        consoleSeverities = severities
        bump()
    }

    /** Sets the console substring filter. */
    public fun setConsoleQuery(query: String) {
        consoleQuery = query
        bump()
    }

    /** Clears the console. */
    public fun clearConsole() {
        console.clear()
        bump()
    }

    /** Sets the project browser search text. */
    public fun setProjectQuery(query: String) {
        projectQuery = query
        bump()
    }

    /** Selects a material graph node by id. */
    public fun selectMaterialNode(id: Int?) {
        selectedMaterialNode = id
        bump()
    }

    /** Moves the timeline playhead (clamped by the timeline model). */
    public fun seekTimeline(seconds: Double) {
        timeline.seek(seconds)
        bump()
    }

    /** Toggles timeline playback flag (preview only; no engine loop here). */
    public fun toggleTimelinePlaying() {
        if (timeline.playing) timeline.pause() else timeline.play()
        bump()
    }

    // ----- action dispatch -----

    /** Whether [action] is currently available (menus/toolbar enablement). */
    public fun isEnabled(action: EditorAction): Boolean {
        val hasSelection = session.primarySelection != null
        val hasNonRootSelection =
            session.selection.any { it !== session.scene.root }
        val playing = session.playState == PlayState.Playing
        return when (action) {
            EditorAction.Undo -> session.canUndo
            EditorAction.Redo, EditorAction.RedoShift -> session.canRedo
            EditorAction.Duplicate, EditorAction.Delete, EditorAction.Rename,
            EditorAction.GroupSelection,
            -> hasNonRootSelection
            EditorAction.ClearSelection, EditorAction.FrameSelection -> hasSelection
            EditorAction.Play -> !playing
            EditorAction.Stop, EditorAction.StepFrame -> playing
            EditorAction.NewScene, EditorAction.OpenScene -> !playing
            else -> true
        }
    }

    /**
     * Dispatches one chrome action. Returns a short result token (also used
     * as the status message) or null when the action needs host handling
     * (file dialogs, quit) — the window layer intercepts those first.
     */
    public fun dispatch(action: EditorAction): String? {
        if (!isEnabled(action)) {
            status("${action.label} is not available right now")
            bump()
            return null
        }
        val hostAction =
            when (action.menu) {
                "File" -> dispatchFileAction(action)
                "Edit", "Scene" -> dispatchEditSceneAction(action)
                "Play", "Tools" -> dispatchPlayToolsAction(action)
                else -> dispatchViewHelpAction(action)
            }
        return if (hostAction) HOST_ACTION else statusMessage
    }

    /** File-menu actions; true when the window host must handle the action. */
    private fun dispatchFileAction(action: EditorAction): Boolean =
        when (action) {
            EditorAction.NewScene -> {
                newScene()
                false
            }
            EditorAction.SaveScene -> {
                val file = sceneFile
                if (file != null) {
                    saveSceneTo(file)
                    false
                } else {
                    true
                }
            }
            else -> true
        }

    /** Edit/Scene-menu actions (never host actions). */
    private fun dispatchEditSceneAction(action: EditorAction): Boolean {
        when (action) {
            EditorAction.Undo -> undo()
            EditorAction.Redo, EditorAction.RedoShift -> redo()
            EditorAction.Duplicate -> duplicateSelected()
            EditorAction.Delete -> deleteSelected()
            EditorAction.Rename -> beginRename()
            EditorAction.SelectAll -> selectAll()
            EditorAction.ClearSelection -> clearSelection()
            EditorAction.AddNode, EditorAction.AddChildNode -> addNode("Node")
            EditorAction.AddLight -> addPreset("light")
            EditorAction.AddCamera -> addPreset("camera")
            EditorAction.AddMesh -> addPreset("mesh")
            EditorAction.GroupSelection -> groupSelection()
            EditorAction.FrameSelection -> frameSelection()
            EditorAction.FrameAll -> frameAll()
            else -> Unit
        }
        return false
    }

    /** Play/Tools-menu actions (never host actions). */
    private fun dispatchPlayToolsAction(action: EditorAction): Boolean {
        when (action) {
            EditorAction.Play -> play()
            EditorAction.Stop -> stop()
            EditorAction.StepFrame -> {
                console.info("Stepped one frame (preview)")
                status("Stepped frame")
                bump()
            }
            EditorAction.ToolTranslate, EditorAction.ToolRotate, EditorAction.ToolScale ->
                action.gizmoMode?.let { setTool(it) }
            EditorAction.ToggleSnap -> toggleSnap()
            EditorAction.ToggleGrid -> toggleGrid()
            EditorAction.ToggleLabels -> toggleLabels()
            else -> Unit
        }
        return false
    }

    /** View/Help-menu actions (never host actions). */
    private fun dispatchViewHelpAction(action: EditorAction): Boolean {
        when (action) {
            EditorAction.ToggleHierarchy, EditorAction.ToggleInspector, EditorAction.ToggleConsole,
            EditorAction.ToggleTimeline, EditorAction.ToggleMaterial, EditorAction.ToggleProject,
            EditorAction.ToggleProfiler,
            -> action.panel?.let { togglePanel(it) }
            EditorAction.ResetLayout -> resetLayout()
            EditorAction.ShowShortcuts -> {
                showShortcuts = !showShortcuts
                showAbout = false
                bump()
            }
            EditorAction.About -> {
                showAbout = !showAbout
                showShortcuts = false
                bump()
            }
            else -> Unit
        }
        return false
    }

    /** Selects every node in the scene. */
    public fun selectAll() {
        session.selectNodes(session.hierarchy().map { it.node })
        status("Selected ${session.selection.size} node(s)")
        bump()
    }

    /** Closes modal overlays (shortcuts/about). */
    public fun closeOverlays() {
        showShortcuts = false
        showAbout = false
        bump()
    }

    /**
     * Handles one keyboard chord. Editor actions win first; remaining chords
     * fall through to the headless [KeyboardWorkflow] (arrow-key selection,
     * nudging) so GUI and model share one definition of those behaviours.
     * Returns true when the chord was consumed.
     */
    public fun handleChord(chord: KeyChord): Boolean {
        val action = EditorAction.forChord(chord)
        if (action != null) {
            dispatch(action)
            return true
        }
        val result = keyboard.handle(chord)
        if (result != null) {
            status(result)
            bump()
            return true
        }
        return false
    }

    // ----- console commands -----

    /**
     * Executes one console command line. Supported: `help`, `clear`,
     * `nodes`, `select <name>`, `add <name>`, `delete`, `duplicate`,
     * `undo`, `redo`, `play`, `stop`, `save`, `frame`, `layout`.
     * Unknown commands are reported as errors, never thrown.
     */
    public fun executeConsoleCommand(raw: String) {
        val line = raw.trim()
        if (line.isEmpty()) return
        console.command("> $line")
        val parts = line.split(Regex("\\s+"), limit = 2)
        val verb = parts[0].lowercase()
        val argument = parts.getOrNull(1)?.trim().orEmpty()
        when (verb) {
            "help" -> {
                console.info("Commands: help, clear, nodes, select <name>, add <name>,")
                console.info("  delete, duplicate, undo, redo, play, stop, save, frame, layout")
            }
            "clear" -> console.clear()
            "nodes" -> {
                for (entry in session.hierarchy()) {
                    console.info("${"  ".repeat(entry.depth)}${entry.node.name}")
                }
            }
            "select" -> {
                val node = session.scene.root.findByName(argument)
                if (node == null) {
                    console.error("No node named '$argument'")
                } else {
                    selectNode(node)
                }
            }
            "add" -> addNode(argument.ifEmpty { "Node" })
            "delete" -> deleteSelected()
            "duplicate" -> duplicateSelected()
            "undo" -> undo()
            "redo" -> redo()
            "play" -> play()
            "stop" -> stop()
            "save" -> {
                val file = sceneFile
                if (file != null) {
                    saveSceneTo(file)
                } else {
                    console.warning("Scene has no file yet; use File > Save Scene As")
                }
            }
            "frame" -> frameSelection()
            "layout" -> console.info(dock.serialize())
            else -> console.error("Unknown command '$verb' (try 'help')")
        }
        bump()
    }

    // ----- helpers -----

    /** Scene-unique variant of [base] (`Node`, `Node_2`, `Node_3`, ...). */
    public fun uniqueName(base: String): String {
        val existing = mutableSetOf<String>()
        session.scene.root.walk { node, _ -> existing.add(node.name) }
        if (base !in existing) return base
        var suffix = 2
        while ("${base}_$suffix" in existing) suffix++
        return "${base}_$suffix"
    }

    private inline fun runGuarded(
        what: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (e: IllegalArgumentException) {
            console.error("$what failed: ${e.message}")
            status("$what failed")
        } catch (e: IllegalStateException) {
            console.error("$what failed: ${e.message}")
            status("$what failed")
        }
    }

    public companion object {
        /** Dispatch result meaning "the window host must handle this". */
        public const val HOST_ACTION: String = "host-action"
    }
}

/** Compact float formatting for inspector fields (`1.5`, `-0.25`, `3`). */
public fun formatFloat(value: Float): String {
    if (value == 0f) return "0"
    val rounded = kotlin.math.round(value * 10000f) / 10000f
    val text = rounded.toString()
    return if (text.endsWith(".0")) text.dropLast(2) else text
}

/** Formats a [Vec3] as `(x, y, z)` with [formatFloat] components. */
public fun formatVec3(value: Vec3): String = "(${formatFloat(value.x)}, ${formatFloat(value.y)}, ${formatFloat(value.z)})"
