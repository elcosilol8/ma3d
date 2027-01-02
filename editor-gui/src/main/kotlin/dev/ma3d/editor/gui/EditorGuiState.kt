package dev.ma3d.editor.gui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import dev.ma3d.core.SceneNode
import dev.ma3d.editor.AlignMode
import dev.ma3d.editor.AssetInsights
import dev.ma3d.editor.AssetInsightsReport
import dev.ma3d.editor.AssetPipelineQueue
import dev.ma3d.editor.AssetStudioSession
import dev.ma3d.editor.BudgetAlertTracker
import dev.ma3d.editor.BuildPlatform
import dev.ma3d.editor.BuildReadiness
import dev.ma3d.editor.BuildReadinessHistory
import dev.ma3d.editor.BuildReadinessReport
import dev.ma3d.editor.CommandCatalog
import dev.ma3d.editor.CommandPaletteModel
import dev.ma3d.editor.EditorSession
import dev.ma3d.editor.EntityComponentStore
import dev.ma3d.editor.EntityInspectorBinding
import dev.ma3d.editor.Gizmo
import dev.ma3d.editor.GizmoAxis
import dev.ma3d.editor.GizmoMode
import dev.ma3d.editor.HierarchyEntry
import dev.ma3d.editor.ImportIssueSeverity
import dev.ma3d.editor.ImportValidation
import dev.ma3d.editor.InspectorState
import dev.ma3d.editor.InspectorValidation
import dev.ma3d.editor.KeyChord
import dev.ma3d.editor.KeyboardWorkflow
import dev.ma3d.editor.LayoutPreset
import dev.ma3d.editor.LayoutPresets
import dev.ma3d.editor.LiveProfiler
import dev.ma3d.editor.MaterialGraph
import dev.ma3d.editor.MultiTransform
import dev.ma3d.editor.PaletteContext
import dev.ma3d.editor.PlayState
import dev.ma3d.editor.ProfilerComparison
import dev.ma3d.editor.ProfilerDeep
import dev.ma3d.editor.ProfilerDeepReport
import dev.ma3d.editor.ProfilerExport
import dev.ma3d.editor.ProfilerModel
import dev.ma3d.editor.ProfilerTimeline
import dev.ma3d.editor.ProfilerTimelineReport
import dev.ma3d.editor.ProjectBrowser
import dev.ma3d.editor.ReportBundle
import dev.ma3d.editor.RoundTripResult
import dev.ma3d.editor.SearchKind
import dev.ma3d.editor.SelectionHistory
import dev.ma3d.editor.SelectionSets
import dev.ma3d.editor.SessionDiagnostics
import dev.ma3d.editor.SessionSnapshot
import dev.ma3d.editor.SnapshotDiff
import dev.ma3d.editor.StudioCommand
import dev.ma3d.editor.StudioPreferences
import dev.ma3d.editor.StudioQualityAudit
import dev.ma3d.editor.StudioQualityReport
import dev.ma3d.editor.StudioReportBundle
import dev.ma3d.editor.StudioSearchHit
import dev.ma3d.editor.StudioSearchIndex
import dev.ma3d.editor.StudioSearchModel
import dev.ma3d.editor.StudioThemeId
import dev.ma3d.editor.Timeline
import dev.ma3d.editor.TransformPivot
import dev.ma3d.editor.VisualDebugSession
import dev.ma3d.editor.VisualGraphMetrics
import dev.ma3d.editor.VisualRoundTrip
import dev.ma3d.editor.VisualSyncSession
import dev.ma3d.editor.WorldAxis
import dev.ma3d.editor.compareProfilers
import dev.ma3d.editor.snapshotWindow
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

    /** Frame profiler with per-scope budgets (Frame Profiler panel). */
    public val frameProfiler: FrameProfilerModel = FrameProfilerModel()

    /** Searchable asset browser model (Assets panel). */
    public val assetBrowser: AssetBrowserModel =
        AssetBrowserModel(projectBrowser.all())

    /** Named selection sets + structural selection operations. */
    public val selectionSets: SelectionSets = SelectionSets(session)

    /** Back/forward selection history. */
    public val selectionHistory: SelectionHistory = SelectionHistory(session)

    /** Embedded-viewport frame bridge (software source until GPU connects). */
    public val viewportBridge: ViewportBridge = ViewportBridge()

    /** Viewport gesture controller (orbit/pick/gizmo/marquee/bookmarks). */
    public val viewportController: ViewportController = ViewportController(this)

    /** Console command history (up/down navigation). */
    public val consoleHistory: ConsoleHistory = ConsoleHistory()

    /** Visual-node graph, history, live profiler and deep-inspector state. */
    public val visualScript: VisualScriptGuiState = VisualScriptGuiState()

    /** Components attached to scene entities (deep inspector backing). */
    public val componentStore: EntityComponentStore = EntityComponentStore()

    /** Deep-inspector binding over [componentStore] + session undo stack. */
    public val entityInspector: EntityInspectorBinding =
        EntityInspectorBinding(componentStore, session.commands)

    /** Asset-studio session over source assets (Assets panel backing). */
    public val assetStudio: AssetStudioSession =
        AssetStudioSession(DemoScene.buildSourceAssets())

    /** Studio-wide preferences: theme D2, locale, density, profiler… */
    public val studioPreferences: StudioPreferences = StudioPreferences()

    /** Command palette model (Ctrl+Alt+P). */
    public val commandPalette: CommandPaletteModel = CommandPaletteModel()

    /** Wave-8 command catalogue: availability reasons + frecency + pins. */
    public val commandCatalog: CommandCatalog = CommandCatalog()

    /** Wave-8 global search over the live session (rebuilt on open). */
    public val studioSearch: StudioSearchModel = StudioSearchModel()

    /** Wave-8 visual graph <-> Rotlang sync session (conflict-aware). */
    public val visualSync: VisualSyncSession =
        VisualSyncSession(visualScript.session.graph)

    /** Wave-9 asset pipeline queue (dependency-gated cook jobs). */
    public val pipelineQueue: AssetPipelineQueue = AssetPipelineQueue()

    /** Wave-9 build-readiness audit history, for score trend. */
    public val buildHistory: BuildReadinessHistory = BuildReadinessHistory()

    /** Platform the Build Readiness panel budgets against. */
    public var buildPlatform: BuildPlatform = BuildPlatform.DESKTOP
        private set

    /** Wave-9 visual debugger replay over the live visual graph. */
    public val visualDebugger: VisualDebugSession =
        VisualDebugSession(visualScript.session.graph)

    /** Diagnostics baseline captured by the user, for snapshot diffs. */
    public var diagnosticsBaseline: SessionSnapshot? = null
        private set

    /** Last round-trip verification verdict, shown by Visual Sync. */
    public var lastRoundTrip: RoundTripResult? = null
        private set

    /** Hysteresis budget verdict for the profiler badge. */
    public val budgetAlert: BudgetAlertTracker = BudgetAlertTracker()

    /** Saved profiler baseline for A/B comparison, if any. */
    public var profilerBaseline: LiveProfiler? = null
        private set

    /** Active layout preset id (see [LayoutPresets]). */
    public var layoutPresetId: String = LayoutPresets.DEFAULT_ID
        private set

    /** Console command registry (help/completion stay in sync with dispatch). */
    public val consoleCommands: ConsoleCommandRegistry = buildConsoleRegistry()

    /** User preferences; the single source for grid/labels/snap/camera feel. */
    public var preferences: EditorPreferences = EditorPreferences()
        private set

    /** Recent scene files, most recent first (persisted in the workspace). */
    public var recentScenes: List<String> = emptyList()
        private set

    private val keyboard: KeyboardWorkflow = KeyboardWorkflow(session)

    /** Monotonic change counter; reading it subscribes a composable. */
    public var revision: Int by mutableIntStateOf(0)
        private set

    /** Viewport orbit camera. */
    public var camera: OrbitCamera = OrbitCamera()
        private set

    /** Whether the ground grid is drawn in the viewport. */
    public val showGrid: Boolean
        get() = preferences.showGrid

    /** Whether node name labels are drawn in the viewport. */
    public val showLabels: Boolean
        get() = preferences.showLabels

    /** Whether gizmo dragging snaps (preference step / angle). */
    public val snapEnabled: Boolean
        get() = preferences.snapEnabled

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
        // No seeded profiler window: samples arrive from real viewport
        // renders and play steps through recordViewportFrame /
        // visualScript.profilerRecorder. An idle editor shows an empty
        // profiler, which is the honest state.
        DemoScene.seedEntityComponents(session, componentStore)
        entityInspector.showAdvanced = studioPreferences.inspectorShowAdvanced
        assetStudio.thumbnailSizePx = studioPreferences.assetThumbnailPx
        visualScript.liveProfiler.budgetMs = studioPreferences.profilerBudgetMs
        budgetAlert.budgetMs = studioPreferences.profilerBudgetMs
        refreshCommandPalette()
        expandAll()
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
            selectionHistory.record()
            status("Selected ${node.name}")
        }
        bump()
    }

    /** Toggles [node] in the selection (Ctrl+click on a selected row). */
    public fun toggleNode(node: SceneNode) {
        runGuarded("Toggle selection") {
            session.toggleSelect(node)
            selectionHistory.record()
        }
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
            if (renamed !== node) componentStore.transfer(node, renamed)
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
            noteRecentScene(file)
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
            noteRecentScene(file)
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

    /** Toggles gizmo snapping (preference step / angle). */
    public fun toggleSnap() {
        preferences = preferences.copy(snapEnabled = !preferences.snapEnabled)
        syncGizmoSnap()
        status(
            if (snapEnabled) {
                "Snapping on (${formatFloat(preferences.snapStep)})"
            } else {
                "Snapping off"
            },
        )
        bump()
    }

    /** Toggles the viewport ground grid. */
    public fun toggleGrid() {
        preferences = preferences.copy(showGrid = !preferences.showGrid)
        bump()
    }

    /** Toggles viewport node labels. */
    public fun toggleLabels() {
        preferences = preferences.copy(showLabels = !preferences.showLabels)
        bump()
    }

    /** Replaces preferences wholesale (workspace load, console `set`). */
    public fun applyPreferences(newPreferences: EditorPreferences) {
        preferences = newPreferences
        syncGizmoSnap()
        frameProfiler.setTargetFps(newPreferences.targetFps)
        viewportBridge.invalidate()
        bump()
    }

    private fun syncGizmoSnap() {
        gizmo.snapStep = if (preferences.snapEnabled) preferences.snapStep else 0f
        gizmo.angleSnapDegrees =
            if (preferences.snapEnabled) preferences.angleSnapDegrees else 0f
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
            EditorAction.ToggleProfiler, EditorAction.ToggleAssets,
            EditorAction.ToggleFrameProfiler, EditorAction.ToggleVisualScript,
            EditorAction.ToggleHistory, EditorAction.ToggleDeepInspector,
            EditorAction.TogglePreferences, EditorAction.ToggleDiagnostics,
            EditorAction.ToggleSearch, EditorAction.ToggleProfilerDeep,
            EditorAction.ToggleAssetInsights, EditorAction.ToggleVisualSync,
            -> action.panel?.let { togglePanel(it) }
            EditorAction.OpenCommandPalette -> openCommandPalette()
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
        if (chord.alt && chord.key == "arrowleft") {
            selectionBack()
            return true
        }
        if (chord.alt && chord.key == "arrowright") {
            selectionForward()
            return true
        }
        val digit = chord.key.toIntOrNull()
        if (chord.alt ||
            chord.key == "home" ||
            chord.key == "+" ||
            chord.key == "-" ||
            chord.key == "=" ||
            (digit != null && digit in 1..9)
        ) {
            val consumed =
                viewportController.onCameraKey(
                    chord.key.lowercase(),
                    ViewportModifiers(ctrl = chord.ctrl, shift = chord.shift, alt = chord.alt),
                )
            if (consumed) return true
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
     * Executes one console command line through the registry-backed
     * language (quoting, aliases, help, suggestions). Unknown commands and
     * bad arguments are reported as console errors, never thrown.
     * Run `help` for the full list, `help <cmd>` for one command.
     */
    public fun executeConsoleCommand(raw: String) {
        val parsed =
            try {
                CommandLineParser.parse(raw)
            } catch (e: IllegalArgumentException) {
                console.error(e.message ?: "bad command line")
                bump()
                return
            } ?: return
        console.command("> ${raw.trim()}")
        consoleHistory.record(raw.trim())
        val spec = consoleCommands.find(parsed.verb)
        if (spec == null) {
            console.error(consoleCommands.helpFor(parsed.verb))
            bump()
            return
        }
        try {
            dispatchConsoleCommand(spec.name, parsed)
        } catch (e: IllegalArgumentException) {
            console.error("${spec.name}: ${e.message}")
            console.info("usage: ${spec.usage}")
        } catch (e: IllegalStateException) {
            console.error("${spec.name}: ${e.message}")
        }
        bump()
    }

    /** Tab-completion for the console input box. */
    public fun completeConsole(line: String): ConsoleCompleter.Completion {
        val completer =
            ConsoleCompleter(consoleCommands) { verb ->
                when (verb) {
                    "select", "focus" ->
                        session.hierarchy().map { it.node.name }
                    "panel" -> EditorPanel.entries.map { it.id }
                    "set", "get" -> EditorPreferences.KEYS
                    "view" -> listOf("front", "back", "left", "right", "top", "bottom", "iso")
                    "tool" -> listOf("translate", "rotate", "scale")
                    "set-save", "set-recall", "set-delete" -> selectionSets.names()
                    "align" -> listOf("x", "y", "z", "min", "center", "max")
                    "help" -> consoleCommands.all().map { it.name }
                    else -> emptyList()
                }
            }
        return completer.complete(line)
    }

    private fun dispatchConsoleCommand(
        verb: String,
        parsed: ParsedCommand,
    ) {
        val handled =
            dispatchConsoleScene(verb, parsed) ||
                dispatchConsoleView(verb, parsed) ||
                dispatchConsoleTransform(verb, parsed) ||
                dispatchConsoleSystem(verb, parsed) ||
                dispatchConsoleSets(verb, parsed)
        if (!handled) {
            console.error(consoleCommands.helpFor(verb))
        }
    }

    private fun dispatchConsoleScene(
        verb: String,
        parsed: ParsedCommand,
    ): Boolean {
        val args = parsed.arguments
        when (verb) {
            "help" -> {
                if (args.isEmpty()) {
                    console.info("Editor commands (help <cmd> for details):")
                    for (line in consoleCommands.helpLines()) {
                        console.info("  $line")
                    }
                } else {
                    console.info(consoleCommands.helpFor(args.first()))
                }
            }
            "clear" -> console.clear()
            "echo" -> console.info(parsed.tail())
            "nodes" -> {
                for (entry in session.hierarchy()) {
                    console.info("${"  ".repeat(entry.depth)}${entry.node.name}")
                }
            }
            "select" -> consoleSelect(args, parsed)
            "select-all" -> selectAll()
            "select-none" -> clearSelection()
            "select-similar" -> {
                val count = selectionSets.selectSimilar()
                selectionHistory.record()
                console.info("Selected $count similar node(s)")
                bump()
            }
            "invert" -> {
                val count = selectionSets.invertSelection()
                selectionHistory.record()
                console.info("Inverted selection: $count node(s)")
                bump()
            }
            "add" -> addNode(parsed.tail().ifEmpty { "Node" })
            "delete" -> deleteSelected()
            "duplicate" -> duplicateSelected()
            "array" -> consoleArray(args)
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
            else -> return false
        }
        return true
    }

    private fun dispatchConsoleView(
        verb: String,
        parsed: ParsedCommand,
    ): Boolean {
        val args = parsed.arguments
        when (verb) {
            "frame" -> frameSelection()
            "frame-all" -> frameAll()
            "layout" -> console.info(dock.serialize())
            "layout-reset" -> resetLayout()
            "panel" -> consolePanel(args)
            "tool" -> consoleTool(args)
            "snap" -> toggleSnap()
            "grid" -> toggleGrid()
            "labels" -> toggleLabels()
            "view" -> {
                val name = args.firstOrNull() ?: throw IllegalArgumentException("view needs a name")
                if (!viewportController.presetView(name)) {
                    throw IllegalArgumentException("unknown view '$name'")
                }
                console.info("View: $name")
            }
            "camera" -> consoleCamera(args)
            else -> return false
        }
        return true
    }

    private fun dispatchConsoleTransform(
        verb: String,
        parsed: ParsedCommand,
    ): Boolean {
        val args = parsed.arguments
        when (verb) {
            "move" -> {
                val delta = parseVec3(args, "move")
                moveSelected(delta)
            }
            "rotate" -> {
                val degrees =
                    args.firstOrNull()?.toFloatOrNull()
                        ?: throw IllegalArgumentException("rotate needs degrees")
                rotateSelection(Vec3.UP, degrees)
            }
            "scale" -> {
                val factor =
                    args.firstOrNull()?.toFloatOrNull()
                        ?: throw IllegalArgumentException("scale needs a factor")
                scaleSelection(Vec3(factor, factor, factor))
            }
            "align" -> consoleAlign(args)
            "distribute" -> distributeSelection(parseAxis(args.firstOrNull()))
            "mirror" -> mirrorSelection(parseAxis(args.firstOrNull()))
            "drop" -> dropSelectionToFloor()
            "snap-grid" -> snapSelectionToGrid()
            else -> return false
        }
        return true
    }

    private fun dispatchConsoleSystem(
        verb: String,
        parsed: ParsedCommand,
    ): Boolean {
        val args = parsed.arguments
        when (verb) {
            "set" -> consoleSetPreference(args)
            "get" -> consoleGetPreference(args)
            "stats" -> {
                for (line in frameProfiler.reportText().lines()) {
                    if (line.isNotBlank()) console.info(line)
                }
                val frame = viewportBridge.mailbox.latest
                if (frame != null) {
                    console.info(
                        "viewport frame ${frame.widthPx}x${frame.heightPx} " +
                            "from ${viewportBridge.source.name} " +
                            "(${FrameProfilerModel.formatMillis(frame.stats.renderMillis)} ms, " +
                            "${frame.stats.drawCalls} draws, ${frame.stats.triangles} tris)",
                    )
                }
            }
            "assets" -> consoleAssets(args)
            "theme" -> {
                val name =
                    args.firstOrNull()
                        ?: throw IllegalArgumentException("theme needs d2|classic|contrast")
                val theme =
                    when (name.lowercase()) {
                        "d2", "d2_mono", "mono" -> StudioThemeId.D2_MONO
                        "classic", "classic_dark", "amber" -> StudioThemeId.CLASSIC_DARK
                        "contrast", "high_contrast" -> StudioThemeId.HIGH_CONTRAST
                        else -> throw IllegalArgumentException("unknown theme '$name'")
                    }
                setTheme(theme)
                console.info("Theme: ${theme.displayName}")
            }
            "locale" -> {
                val tag =
                    args.firstOrNull()
                        ?: throw IllegalArgumentException("locale needs en|es")
                setLocale(
                    dev.ma3d.editor.StudioLocale
                        .fromTag(tag),
                )
                console.info("Locale: ${locale().displayName}")
            }
            "layout-preset" -> {
                val id =
                    args.firstOrNull()
                        ?: throw IllegalArgumentException(
                            "layout-preset needs one of " +
                                LayoutPresets.all.joinToString { it.id },
                        )
                val preset =
                    LayoutPresets.byId(id)
                        ?: throw IllegalArgumentException("unknown layout preset '$id'")
                applyLayoutPreset(preset)
                console.info("Layout preset: ${preset.id}")
            }
            "profiler" -> consoleProfiler(args)
            "components" -> {
                val primary = primarySelection()
                if (primary == null) {
                    console.warning("No entity selected")
                } else {
                    console.info(entityInspector.rotlangFor(primary))
                }
            }
            "palette" -> openCommandPalette()
            else -> return false
        }
        return true
    }

    private fun dispatchConsoleSets(
        verb: String,
        parsed: ParsedCommand,
    ): Boolean {
        val args = parsed.arguments
        when (verb) {
            "set-save" -> {
                val name = parsed.tail()
                if (name.isEmpty()) throw IllegalArgumentException("set-save needs a name")
                saveSelectionSet(name)
            }
            "set-recall" -> {
                val name = parsed.tail()
                if (name.isEmpty()) throw IllegalArgumentException("set-recall needs a name")
                recallSelectionSet(name)
            }
            "set-list" -> {
                val lines = selectionSets.describe()
                if (lines.isEmpty()) {
                    console.info("No selection sets saved")
                } else {
                    lines.forEach { console.info(it) }
                }
            }
            "set-delete" -> {
                val name = parsed.tail()
                if (selectionSets.delete(name)) {
                    console.info("Deleted selection set '$name'")
                } else {
                    console.error("No selection set named '$name'")
                }
                bump()
            }
            "history" -> {
                consoleHistory.entries().forEachIndexed { index, line ->
                    console.info("${index + 1}  $line")
                }
            }
            "workspace-save" -> {
                val path = args.firstOrNull()?.let { Path.of(it) } ?: WorkspaceStore.defaultFile()
                saveWorkspaceTo(path)
            }
            "workspace-load" -> {
                val path = args.firstOrNull()?.let { Path.of(it) } ?: WorkspaceStore.defaultFile()
                loadWorkspaceFrom(path)
            }
            "focus" -> {
                val name = parsed.tail()
                val node = session.scene.root.findByName(name)
                if (node == null) {
                    console.error("No node named '$name'")
                } else {
                    selectNode(node)
                    frameSelection()
                }
            }
            else -> return false
        }
        return true
    }

    private fun consoleSelect(
        args: List<String>,
        parsed: ParsedCommand,
    ) {
        if (args.isEmpty()) throw IllegalArgumentException("select needs a name or pattern")
        val pattern = parsed.tail()
        val exact = session.scene.root.findByName(pattern)
        if (exact != null) {
            selectNode(exact)
            selectionHistory.record()
            return
        }
        val count = selectionSets.selectByNamePattern(pattern)
        if (count == 0) {
            console.error("No node matches '$pattern'")
        } else {
            selectionHistory.record()
            console.info("Selected $count node(s) matching '$pattern'")
            status("Selected $count node(s)")
        }
        bump()
    }

    private fun consoleArray(args: List<String>) {
        val count =
            args.getOrNull(0)?.toIntOrNull()
                ?: throw IllegalArgumentException("array needs a count")
        val step =
            if (args.size >= 4) {
                parseVec3(args.drop(1), "array")
            } else {
                Vec3(2f, 0f, 0f)
            }
        duplicateArray(count, step)
    }

    private fun consolePanel(args: List<String>) {
        val id = args.firstOrNull() ?: throw IllegalArgumentException("panel needs a panel id")
        val panel =
            EditorPanel.byId(id.lowercase())
                ?: throw IllegalArgumentException(
                    "unknown panel '$id' (have: ${EditorPanel.entries.joinToString { it.id }})",
                )
        togglePanel(panel)
    }

    private fun consoleTool(args: List<String>) {
        when (args.firstOrNull()?.lowercase()) {
            "translate", "move" -> setTool(GizmoMode.TRANSLATE)
            "rotate" -> setTool(GizmoMode.ROTATE)
            "scale" -> setTool(GizmoMode.SCALE)
            else -> throw IllegalArgumentException("tool needs translate|rotate|scale")
        }
    }

    private fun consoleCamera(args: List<String>) {
        val camera = this.camera
        when (args.firstOrNull()?.lowercase()) {
            null, "show" ->
                console.info(
                    "camera target=${formatVec3(camera.target)} yaw=${formatFloat(camera.yawDegrees)} " +
                        "pitch=${formatFloat(camera.pitchDegrees)} dist=${formatFloat(camera.distance)} " +
                        "fov=${formatFloat(camera.fovDegrees)}",
                )
            "reset" -> setCamera(OrbitCamera())
            "bookmark" -> {
                val slot =
                    args.getOrNull(1)?.toIntOrNull()
                        ?: throw IllegalArgumentException("camera bookmark needs a slot 1..9")
                if (slot !in 1..9) throw IllegalArgumentException("slot must be in 1..9")
                viewportController.bookmarks[slot] = CameraBookmark(slot, camera)
                console.info("Camera bookmark $slot stored")
                bump()
            }
            "recall" -> {
                val slot =
                    args.getOrNull(1)?.toIntOrNull()
                        ?: throw IllegalArgumentException("camera recall needs a slot 1..9")
                val bookmark = viewportController.bookmarks[slot]
                if (bookmark == null) {
                    console.error("No camera bookmark in slot $slot")
                } else {
                    setCamera(bookmark.camera)
                }
            }
            else -> throw IllegalArgumentException("camera show|reset|bookmark <n>|recall <n>")
        }
    }

    private fun consoleAlign(args: List<String>) {
        val axis = parseAxis(args.getOrNull(0))
        val mode =
            when (args.getOrNull(1)?.lowercase()) {
                null, "center" -> AlignMode.CENTER
                "min" -> AlignMode.MIN
                "max" -> AlignMode.MAX
                else -> throw IllegalArgumentException("align mode must be min|center|max")
            }
        alignSelection(axis, mode)
    }

    private fun consoleSetPreference(args: List<String>) {
        if (args.isEmpty()) {
            for (key in EditorPreferences.KEYS) {
                console.info("$key = ${preferences.valueOf(key)}")
            }
            return
        }
        val key = args[0]
        val value =
            args.getOrNull(1)
                ?: throw IllegalArgumentException("set $key needs a value")
        val updated =
            preferences.withKey(key, value)
                ?: throw IllegalArgumentException(
                    "unknown preference '$key' (have: ${EditorPreferences.KEYS.joinToString()})",
                )
        applyPreferences(updated)
        console.success("$key = ${preferences.valueOf(key)}")
    }

    private fun consoleGetPreference(args: List<String>) {
        val key = args.firstOrNull() ?: throw IllegalArgumentException("get needs a key")
        val value =
            preferences.valueOf(key)
                ?: throw IllegalArgumentException("unknown preference '$key'")
        console.info("$key = $value")
    }

    private fun consoleAssets(args: List<String>) {
        val query = args.joinToString(" ")
        assetStudio.setQuery(query)
        assetBrowser.setQuery(query)
        val visible = assetStudio.visibleAssets()
        console.info("${visible.size} asset(s) matching '${query.ifEmpty { "*" }}':")
        for (asset in visible.take(20)) {
            console.info(
                "  ${asset.path} (${asset.kind.name.lowercase()}, " +
                    "${formatBytes(asset.sizeBytes)})",
            )
        }
        if (visible.size > 20) console.info("  … and ${visible.size - 20} more")
        bump()
    }

    private fun consoleProfiler(args: List<String>) {
        when (args.firstOrNull()?.lowercase()) {
            null, "show" -> {
                console.info(visualScript.liveProfiler.summaryLine())
                profilerComparison()?.let { console.info(it.summaryLine()) }
            }
            "record" -> setProfilerRecording(true)
            "pause" -> setProfilerRecording(false)
            "clear" -> clearProfiler()
            "baseline" -> saveProfilerBaseline()
            "frames" -> {
                val count = args.getOrNull(1)?.toIntOrNull() ?: 60
                val recorded = renderRealProfilerFrames(count)
                console.info("Recorded $recorded real viewport frame(s)")
                console.info(visualScript.liveProfiler.summaryLine())
            }
            "export" -> console.info(exportProfilerJson())
            else -> throw IllegalArgumentException(
                "profiler needs show|record|pause|clear|baseline|frames [n]|export",
            )
        }
        bump()
    }

    private fun parseAxis(token: String?): WorldAxis =
        when (token?.lowercase()) {
            null, "x" -> WorldAxis.X
            "y" -> WorldAxis.Y
            "z" -> WorldAxis.Z
            else -> throw IllegalArgumentException("axis must be x|y|z")
        }

    private fun parseVec3(
        args: List<String>,
        verb: String,
    ): Vec3 {
        if (args.size < 3) throw IllegalArgumentException("$verb needs x y z")
        val values =
            args.take(3).map { token ->
                token.toFloatOrNull()
                    ?: throw IllegalArgumentException("$verb: '$token' is not a number")
            }
        return Vec3(values[0], values[1], values[2])
    }

    // ----- multi-selection transforms (wave 4) -----

    /** Selects [nodes] from the UI (marquee/assets), optionally additive. */
    public fun selectNodesUi(
        nodes: List<SceneNode>,
        additive: Boolean = false,
    ) {
        runGuarded("Select") {
            val merged =
                if (additive) {
                    (session.selection + nodes).distinctByIdentity()
                } else {
                    nodes
                }
            session.selectNodes(merged)
            selectionHistory.record()
            status("Selected ${session.selection.size} node(s)")
        }
        bump()
    }

    /**
     * Commits a viewport gizmo drag over [nodes] from their drag-start
     * transforms as ONE undoable command (multi-selection aware).
     * Returns how many nodes moved.
     */
    public fun applyGizmoDragSelection(
        nodes: List<SceneNode>,
        startTransforms: List<Transform>,
        axis: GizmoAxis,
        delta: Vec3,
        pivotWorld: Vec3,
    ): Int {
        var applied = 0
        runGuarded("Gizmo drag") {
            applied =
                MultiTransform.gizmoDragSelection(
                    session = session,
                    nodes = nodes,
                    startTransforms = startTransforms,
                    mode = gizmo.mode,
                    axis = axis,
                    delta = delta,
                    pivotWorld = pivotWorld,
                    snapStep = if (snapEnabled) preferences.snapStep else 0f,
                    angleSnapDegrees =
                        if (snapEnabled) preferences.angleSnapDegrees else 0f,
                )
            if (applied > 0) {
                status("${gizmo.mode.name.lowercase().replaceFirstChar { it.uppercase() }} $applied node(s)")
            }
        }
        bump()
        return applied
    }

    /** Rotates the selection around its centroid (one undo step). */
    public fun rotateSelection(
        axis: Vec3,
        angleDegrees: Float,
    ): Int {
        var applied = 0
        runGuarded("Rotate selection") {
            applied =
                MultiTransform.rotateSelection(
                    session,
                    axis,
                    angleDegrees * OrbitCamera.DEG_TO_RAD,
                    TransformPivot.CENTROID,
                    if (snapEnabled) preferences.angleSnapDegrees else 0f,
                )
            if (applied > 0) status("Rotated $applied node(s)")
        }
        bump()
        return applied
    }

    /** Scales the selection about its centroid (one undo step). */
    public fun scaleSelection(factors: Vec3): Int {
        var applied = 0
        runGuarded("Scale selection") {
            applied = MultiTransform.scaleSelection(session, factors)
            if (applied > 0) status("Scaled $applied node(s)")
        }
        bump()
        return applied
    }

    /** Aligns the selection along [axis] (one undo step). */
    public fun alignSelection(
        axis: WorldAxis,
        mode: AlignMode,
    ): Int {
        var applied = 0
        runGuarded("Align") {
            applied = MultiTransform.alignSelection(session, axis, mode)
            status(if (applied > 0) "Aligned $applied node(s)" else "Nothing to align")
        }
        bump()
        return applied
    }

    /** Distributes the selection evenly along [axis] (one undo step). */
    public fun distributeSelection(axis: WorldAxis): Int {
        var applied = 0
        runGuarded("Distribute") {
            applied = MultiTransform.distributeSelection(session, axis)
            status(if (applied > 0) "Distributed selection" else "Need 3+ nodes to distribute")
        }
        bump()
        return applied
    }

    /** Mirrors the selection across a world plane (one undo step). */
    public fun mirrorSelection(axis: WorldAxis): Int {
        var applied = 0
        runGuarded("Mirror") {
            applied = MultiTransform.mirrorSelection(session, axis)
            if (applied > 0) status("Mirrored $applied node(s)")
        }
        bump()
        return applied
    }

    /** Drops the selection onto the ground plane (one undo step). */
    public fun dropSelectionToFloor(): Int {
        var applied = 0
        runGuarded("Drop to floor") {
            applied = MultiTransform.dropSelectionToFloor(session)
            if (applied > 0) status("Dropped $applied node(s) to floor")
        }
        bump()
        return applied
    }

    /** Snaps selection positions to the preference grid (one undo step). */
    public fun snapSelectionToGrid(): Int {
        var applied = 0
        runGuarded("Snap to grid") {
            applied = MultiTransform.snapSelectionToGrid(session, preferences.snapStep)
            if (applied > 0) status("Snapped $applied node(s)")
        }
        bump()
        return applied
    }

    /** Linear duplicate array of the primary selection (one undo step). */
    public fun duplicateArray(
        count: Int,
        step: Vec3,
    ): Int {
        var created = 0
        runGuarded("Array") {
            created = MultiTransform.duplicateLinearArray(session, count, step).size
            if (created > 0) {
                console.success("Array created $created cop(ies)")
                status("Array x$count")
            }
        }
        bump()
        return created
    }

    // ----- selection sets / history -----

    /** Saves the current selection as a named set. */
    public fun saveSelectionSet(name: String): Boolean {
        val saved = selectionSets.saveCurrent(name)
        if (saved == null) {
            status("Select nodes before saving a set")
        } else {
            console.success("Selection set '${saved.name}' saved (${saved.size} nodes)")
            status("Saved set ${saved.name}")
        }
        bump()
        return saved != null
    }

    /** Recalls a named selection set. */
    public fun recallSelectionSet(
        name: String,
        additive: Boolean = false,
    ): Int {
        val count = selectionSets.recall(name, additive)
        when {
            count < 0 -> console.error("No selection set named '$name'")
            count == 0 -> console.warning("Selection set '$name' is empty now")
            else -> status("Recalled set $name ($count nodes)")
        }
        if (count > 0) selectionHistory.record()
        bump()
        return count
    }

    /** Steps back in selection history. */
    public fun selectionBack(): Int {
        val count = selectionHistory.back()
        if (count >= 0) status("Selection back ($count nodes)")
        bump()
        return count
    }

    /** Steps forward in selection history. */
    public fun selectionForward(): Int {
        val count = selectionHistory.forward()
        if (count >= 0) status("Selection forward ($count nodes)")
        bump()
        return count
    }

    // ----- studio: theme, locale, preferences, layouts -----

    /** Active theme (D2 white-on-black by default). */
    public fun theme(): StudioThemeId = studioPreferences.theme

    public fun setTheme(theme: StudioThemeId) {
        studioPreferences.theme = theme
        status("Theme: ${theme.displayName}")
        bump()
    }

    /** Active Studio locale; EN/ES are first-class. */
    public fun locale(): dev.ma3d.editor.StudioLocale = studioPreferences.locale

    public fun setLocale(locale: dev.ma3d.editor.StudioLocale) {
        studioPreferences.locale = locale
        visualScript.setLocale(locale)
        status("Language: ${locale.displayName}")
        bump()
    }

    /**
     * Applies one studio preference by key with its side effects
     * (theme/locale/profiler budget/thumbnail size/inspector advanced).
     * Returns an error message, or null on success.
     */
    public fun applyStudioPreference(
        key: String,
        rawValue: String,
    ): String? =
        try {
            studioPreferences.set(key, rawValue)
            syncStudioPreferences()
            bump()
            null
        } catch (e: IllegalArgumentException) {
            console.error("Preference $key: ${e.message}")
            e.message
        }

    /** Pushes studio preferences into the models they configure. */
    public fun syncStudioPreferences() {
        visualScript.setAccessibility(studioPreferences.accessibility())
        visualScript.liveProfiler.budgetMs = studioPreferences.profilerBudgetMs
        budgetAlert.budgetMs = studioPreferences.profilerBudgetMs
        visualScript.profilerRecorder.recording = studioPreferences.profilerAutoRecord
        assetStudio.thumbnailSizePx = studioPreferences.assetThumbnailPx
        entityInspector.showAdvanced = studioPreferences.inspectorShowAdvanced
    }

    public fun resetStudioPreferenceCategory(category: String) {
        studioPreferences.resetCategory(category)
        syncStudioPreferences()
        bump()
    }

    /** Applies a layout preset: panel visibility, ratios, active tab. */
    public fun applyLayoutPreset(preset: LayoutPreset) {
        dock.resetToDefault()
        dock.setRatio(emptyList(), preset.bottomRatio)
        dock.setRatio(listOf(0), preset.leftRatio)
        dock.setRatio(listOf(0, 1), preset.rightRatio)
        for (panel in EditorPanel.entries) {
            val wanted = preset.shows(panel.id)
            val visible = dock.isVisible(panel)
            if (wanted && !visible) dock.showPanel(panel)
            if (!wanted && visible && panel != EditorPanel.Viewport) {
                dock.hidePanel(panel)
            }
        }
        EditorPanel.byId(preset.activeBottomTab)?.let { dock.activateTab(it.id) }
        layoutPresetId = preset.id
        studioPreferences.set(
            StudioPreferences.KEY_LAYOUT,
            preset.id,
        )
        status("Layout: ${preset.id}")
        bump()
    }

    public fun applyLayoutPresetById(id: String) {
        applyLayoutPreset(LayoutPresets.resolve(id))
    }

    // ----- studio: real profiler feed -----

    /**
     * Records one real viewport frame into every profiler model: the
     * scope summary, the frame-budget model and the live window. Called
     * by the viewport bridge with the renderer's own measured numbers.
     */
    public fun recordViewportFrame(
        renderMillis: Double,
        drawCalls: Int,
        triangles: Int,
    ) {
        profiler.record("render", renderMillis)
        profiler.record("frame", renderMillis)
        frameProfiler.record("render", renderMillis)
        frameProfiler.recordFrame(renderMillis)
        visualScript.profilerRecorder.recordExternalFrame(
            totalMs = renderMillis,
            scopesMs = mapOf("render" to renderMillis),
            drawCalls = drawCalls,
            triangles = triangles.toLong(),
        )
        budgetAlert.update(visualScript.liveProfiler.stats().p95Ms)
    }

    /**
     * Renders [count] real viewport frames (orbiting slightly between
     * them) so captures and the profiler panel show measured data.
     * Returns how many frames were recorded.
     */
    public fun renderRealProfilerFrames(count: Int = 48): Int {
        require(count > 0) { "frame count must be positive" }
        val before = visualScript.profilerRecorder.framesRecorded
        val originalCamera = camera
        for (index in 0 until count) {
            camera =
                originalCamera.copy(
                    yawDegrees = originalCamera.yawDegrees + index * 1.5f,
                )
            viewportBridge.invalidate()
            viewportBridge.renderIfNeeded(this, 960f, 600f, 1f)
        }
        camera = originalCamera
        viewportBridge.invalidate()
        bump()
        return (visualScript.profilerRecorder.framesRecorded - before).toInt()
    }

    public fun setProfilerRecording(recording: Boolean) {
        visualScript.profilerRecorder.recording = recording
        studioPreferences.setBoolean(
            StudioPreferences.KEY_PROFILER_AUTO,
            recording,
        )
        status(if (recording) "Profiler recording" else "Profiler paused")
        bump()
    }

    public fun clearProfiler() {
        visualScript.profilerRecorder.clear()
        budgetAlert.reset()
        status("Profiler cleared")
        bump()
    }

    /** Saves the current window as the A/B baseline. */
    public fun saveProfilerBaseline() {
        profilerBaseline = visualScript.liveProfiler.snapshotWindow()
        console.info(
            "Profiler baseline saved (${profilerBaseline?.size ?: 0} frames)",
        )
        status("Profiler baseline saved")
        bump()
    }

    /** Current window vs saved baseline, or null without a baseline. */
    public fun profilerComparison(): ProfilerComparison? =
        profilerBaseline?.let { baseline ->
            compareProfilers(baseline, visualScript.liveProfiler)
        }

    /** JSON export of the live window (local bug-report text). */
    public fun exportProfilerJson(): String =
        ProfilerExport.toJson(
            visualScript.liveProfiler,
            visualScript.profilerRecorder.markers(),
        )

    // ----- studio: command palette -----

    /** Rebuilds palette commands from actions, layouts and themes. */
    public fun refreshCommandPalette() {
        val commands = mutableListOf<StudioCommand>()
        for (action in EditorAction.entries) {
            commands.add(
                StudioCommand(
                    id = "action:${action.name}",
                    title = action.label,
                    category = action.menu,
                    shortcutText = action.shortcutText,
                    keywords = listOf(action.menu.lowercase()),
                    enabled = isEnabled(action),
                ),
            )
        }
        for (preset in LayoutPresets.all) {
            commands.add(
                StudioCommand(
                    id = "layout:${preset.id}",
                    title = "Layout: ${preset.id.replace('-', ' ')}",
                    category = "Workspace",
                    keywords = listOf("layout", "workspace", "panels"),
                ),
            )
        }
        for (theme in StudioThemeId.entries) {
            commands.add(
                StudioCommand(
                    id = "theme:${theme.name}",
                    title = "Theme: ${theme.displayName}",
                    category = "Appearance",
                    keywords = listOf("theme", "d2", "colour", "color"),
                ),
            )
        }
        for (panel in EditorPanel.entries) {
            commands.add(
                StudioCommand(
                    id = "panel:${panel.id}",
                    title = "Toggle ${panel.title} Panel",
                    category = "View",
                    keywords = listOf("panel", "show", "hide"),
                ),
            )
        }
        // Wave-8 catalogue commands carry availability measured from the
        // live session, so blocked rows explain themselves in the palette.
        val context = paletteContext()
        for (catalogCommand in commandCatalog.commands()) {
            commands.add(catalogCommand.toStudioCommand(locale(), context))
        }
        commandPalette.setCommands(commands)
    }

    public fun openCommandPalette() {
        refreshCommandPalette()
        commandPalette.open()
        bump()
    }

    public fun closeCommandPalette() {
        commandPalette.close()
        bump()
    }

    public fun setCommandPaletteQuery(query: String) {
        commandPalette.setQuery(query)
        bump()
    }

    /** Executes the highlighted palette command; returns its id. */
    public fun confirmCommandPalette(): String? {
        val command = commandPalette.confirm() ?: return null
        executeStudioCommand(command.id)
        bump()
        return command.id
    }

    /** Executes one palette command id (`action:…`, `layout:…`, …). */
    public fun executeStudioCommand(id: String) {
        when {
            id.startsWith("action:") -> {
                val name = id.removePrefix("action:")
                EditorAction.entries
                    .firstOrNull { it.name == name }
                    ?.let { dispatch(it) }
            }
            id.startsWith("layout:") -> applyLayoutPresetById(id.removePrefix("layout:"))
            id.startsWith("theme:") -> {
                StudioThemeId
                    .fromName(id.removePrefix("theme:"))
                    ?.let { setTheme(it) }
            }
            id.startsWith("panel:") -> {
                EditorPanel
                    .byId(id.removePrefix("panel:"))
                    ?.let { togglePanel(it) }
            }
            id.startsWith("studio:") -> executeCatalogCommand(id)
            else -> console.warning("Unknown command '$id'")
        }
    }

    // ----- studio wave 8: diagnostics / search / profiler+ / assets+ / visual sync -----

    /** Measured palette context from the live models (never assumed). */
    public fun paletteContext(): PaletteContext =
        PaletteContext.fromSession(
            session = session,
            profiler = visualScript.liveProfiler,
            assets = assetStudio,
            visualGraph = visualScript.session.graph,
        )

    /** Live session diagnostics snapshot for the Diagnostics panel. */
    public fun diagnosticsSnapshot(): SessionSnapshot = SessionDiagnostics.snapshot(session, componentStore)

    /** Captures the current snapshot as the diff baseline. */
    public fun captureDiagnosticsBaseline() {
        diagnosticsBaseline = diagnosticsSnapshot()
        console.info(
            "Diagnostics baseline captured (${diagnosticsBaseline?.nodeCount ?: 0} nodes)",
        )
        status("Diagnostics baseline captured")
        bump()
    }

    /** Diff of the live session against the captured baseline, if any. */
    public fun diagnosticsDiff(): SnapshotDiff? =
        diagnosticsBaseline?.let { baseline ->
            SessionDiagnostics.diff(baseline, diagnosticsSnapshot())
        }

    /** Markdown diagnostics report in the active locale. */
    public fun diagnosticsReport(): String = SessionDiagnostics.report(diagnosticsSnapshot(), locale())

    /** Merged studio report bundle over every measured surface. */
    public fun studioReportBundle(): ReportBundle =
        StudioReportBundle.build(
            diagnostics = diagnosticsSnapshot(),
            profiler = profilerDeepReport(),
            assets = assetInsightsReport(),
            visual = visualMetrics(),
            locale = locale(),
        )

    /** Markdown studio report bundle in the active locale. */
    public fun studioReportText(): String = StudioReportBundle.markdown(studioReportBundle(), locale())

    /** Deep profiler report over the real recorded frame window. */
    public fun profilerDeepReport(): ProfilerDeepReport = ProfilerDeep.analyse(visualScript.liveProfiler)

    /** Markdown deep-profiler report in the active locale. */
    public fun profilerDeepReportText(): String = ProfilerDeep.report(profilerDeepReport(), locale())

    /** Asset insights over the live asset-studio set. */
    public fun assetInsightsReport(): AssetInsightsReport = AssetInsights.analyse(assetStudio)

    /** Markdown asset-insights report in the active locale. */
    public fun assetInsightsReportText(): String = AssetInsights.report(assetInsightsReport(), locale())

    // ----- wave 9: build readiness, pipeline, debugger, timeline, quality -----

    /** Build-readiness audit over the live session for [buildPlatform]. */
    public fun buildReadinessReport(): BuildReadinessReport =
        BuildReadiness.audit(
            session = session,
            assets = assetStudio,
            platform = buildPlatform,
            visualGraph = visualScript.session.graph,
            profiler = visualScript.liveProfiler,
            componentStore = componentStore,
        )

    /** Records the current audit in history and returns it. */
    public fun recordBuildReadiness(): BuildReadinessReport {
        val report = buildHistory.record(buildReadinessReport())
        console.info(
            "Build readiness ${report.platform.name}: ${report.score}/100 " +
                "(${report.blockers.size} blockers, ${report.warnings.size} warnings)",
        )
        status("Build readiness ${report.score}/100")
        bump()
        return report
    }

    public fun setBuildPlatform(platform: BuildPlatform) {
        buildPlatform = platform
        bump()
    }

    public fun buildReadinessReportText(): String = buildReadinessReport().markdown(locale())

    /** Enqueues the dirty asset closure; returns jobs added. */
    public fun enqueueDirtyAssets(): Int {
        val added = pipelineQueue.enqueueDirty(assetStudio)
        status(pipelineQueue.summary(locale()))
        bump()
        return added
    }

    public fun enqueueSelectedAssets(): Int {
        val added = pipelineQueue.enqueueSelected(assetStudio)
        status(pipelineQueue.summary(locale()))
        bump()
        return added
    }

    public fun enqueueAllAssets(): Int {
        val added = pipelineQueue.enqueueAll(assetStudio)
        status(pipelineQueue.summary(locale()))
        bump()
        return added
    }

    /**
     * Cooks one ready job for real: validates the asset with the
     * import rules, measures how long that took, and on success marks
     * the asset imported (its fingerprint is stored, so it leaves the
     * dirty set). Validation errors fail the job with the rule text.
     * Returns the cooked path, or null when nothing was ready.
     */
    public fun cookNextPipelineJob(): String? {
        val job = pipelineQueue.startNext() ?: return null
        val asset = assetStudio.asset(job.path)
        if (asset == null) {
            pipelineQueue.fail(job.path, "asset no longer in project", nowMs = 0)
            bump()
            return job.path
        }
        val started = System.nanoTime()
        val issues = ImportValidation.validate(asset)
        val durationMs = (System.nanoTime() - started) / 1_000_000.0
        val error = issues.firstOrNull { it.severity == ImportIssueSeverity.ERROR }
        if (error != null) {
            pipelineQueue.fail(job.path, error.problem, nowMs = 0, durationMs = durationMs)
            console.warning("Pipeline ${job.path}: ${error.problem}")
        } else {
            pipelineQueue.complete(job.path, durationMs)
            val cooked =
                asset.copy(lastImportedFingerprint = asset.currentFingerprint())
            assetStudio.updateAssets(
                assetStudio.allAssets().map { if (it.path == cooked.path) cooked else it },
            )
            console.info("Pipeline cooked ${job.path}")
        }
        status(pipelineQueue.summary(locale()))
        bump()
        return job.path
    }

    /** Cooks every ready job (dependencies unlock as they finish). */
    public fun cookAllPipelineJobs(): Int {
        var cooked = 0
        var guard = pipelineQueue.size * 4 + 4
        while (guard-- > 0) {
            val before = pipelineQueue.progress().doneJobs
            cookNextPipelineJob() ?: break
            if (pipelineQueue.progress().doneJobs > before) cooked++
            if (pipelineQueue.nextReady() == null) break
        }
        bump()
        return cooked
    }

    public fun setPipelinePaused(paused: Boolean) {
        pipelineQueue.setPaused(paused)
        bump()
    }

    public fun cancelPendingPipelineJobs(): Int {
        val count = pipelineQueue.cancelPending()
        bump()
        return count
    }

    public fun retryFailedPipelineJobs(): Int {
        val count = pipelineQueue.retryFailed()
        bump()
        return count
    }

    public fun clearFinishedPipelineJobs(): Int {
        val count = pipelineQueue.clearFinished()
        bump()
        return count
    }

    /** Rebuilds the debugger trace from the current visual graph. */
    public fun rebuildVisualDebugger() {
        visualDebugger.rebuild(visualScript.session.graph)
        status(visualDebugger.status(locale()))
        bump()
    }

    public fun stepVisualDebugger(): Boolean {
        val moved = visualDebugger.step()
        status(visualDebugger.status(locale()))
        bump()
        return moved
    }

    public fun stepBackVisualDebugger(): Boolean {
        val moved = visualDebugger.stepBack()
        status(visualDebugger.status(locale()))
        bump()
        return moved
    }

    public fun runVisualDebuggerToBreakpoint(): String? {
        val hit = visualDebugger.runToBreakpoint()
        status(visualDebugger.status(locale()))
        bump()
        return hit?.nodeId
    }

    public fun resetVisualDebugger() {
        visualDebugger.reset()
        status(visualDebugger.status(locale()))
        bump()
    }

    public fun toggleVisualBreakpoint(nodeId: String): Boolean {
        val active = visualDebugger.toggleBreakpoint(nodeId)
        bump()
        return active
    }

    /** Profiler timeline over the real recorded frame window. */
    public fun profilerTimelineReport(): ProfilerTimelineReport = ProfilerTimeline.analyse(visualScript.liveProfiler)

    public fun profilerTimelineText(): String = profilerTimelineReport().markdown(locale())

    /** Accessibility + localisation audit over real themes/tables. */
    public fun studioQualityReport(): StudioQualityReport =
        StudioQualityAudit.audit(
            activeThemeId = theme(),
            focusNodes = StudioQualityAudit.defaultChromeFocusNodes(locale()),
        )

    public fun studioQualityText(): String = studioQualityReport().markdown(locale())

    /**
     * Rebuilds the global search index from the live session: nodes,
     * assets, scripts, visual nodes, commands and panels as they are
     * right now. Called when the Search panel opens or refreshes.
     */
    public fun rebuildStudioSearch() {
        studioSearch.rebuild(
            StudioSearchIndex.fromSession(
                session = session,
                assets = assetStudio,
                visualGraph = visualScript.session.graph,
                commands =
                    commandCatalog.commands().map { catalogCommand ->
                        catalogCommand.toStudioCommand(locale(), paletteContext())
                    },
                panelIds = EditorPanel.entries.map { it.id },
                locale = locale(),
            ),
        )
        bump()
    }

    public fun setStudioSearchQuery(query: String) {
        studioSearch.setQuery(query)
        bump()
    }

    public fun setStudioSearchKind(kind: SearchKind?) {
        studioSearch.setKindFilter(kind)
        bump()
    }

    /**
     * Activates one search hit against the live models: selects the
     * node, selects the asset, opens the panel, runs the command or
     * focuses the visual node. Returns false when the target vanished
     * since the index was built (stale index, honest failure).
     */
    public fun activateSearchHit(hit: StudioSearchHit): Boolean {
        studioSearch.history.recordQuery(studioSearch.query)
        studioSearch.history.recordTarget(hit.document.targetId)
        val activated =
            when (hit.kind) {
                SearchKind.NODE -> {
                    val entry = session.hierarchy().firstOrNull { it.path == hit.document.targetId }
                    if (entry == null) {
                        false
                    } else {
                        selectNode(entry.node, additive = false)
                        true
                    }
                }
                SearchKind.ASSET -> {
                    if (assetStudio.asset(hit.document.targetId) == null) {
                        false
                    } else {
                        assetStudio.select(hit.document.targetId)
                        if (!dock.isVisible(EditorPanel.Assets)) togglePanel(EditorPanel.Assets)
                        true
                    }
                }
                SearchKind.COMMAND -> {
                    executeStudioCommand(hit.document.targetId)
                    true
                }
                SearchKind.VISUAL_NODE -> {
                    if (visualScript.session.graph.node(hit.document.targetId) == null) {
                        false
                    } else {
                        visualScript.clickNode(hit.document.targetId, additive = false)
                        if (!dock.isVisible(EditorPanel.VisualScript)) {
                            togglePanel(EditorPanel.VisualScript)
                        }
                        true
                    }
                }
                SearchKind.SCRIPT -> {
                    val document = session.script(hit.document.targetId)
                    if (document == null) {
                        false
                    } else {
                        console.info(
                            "Script ${document.path}: ${document.text.length} chars" +
                                if (document.isDirty) " (unsaved)" else "",
                        )
                        true
                    }
                }
                SearchKind.COMPONENT -> {
                    if (!dock.isVisible(EditorPanel.DeepInspector)) {
                        togglePanel(EditorPanel.DeepInspector)
                    }
                    status("Component ${hit.document.title}")
                    true
                }
                SearchKind.PANEL -> {
                    val panel = EditorPanel.byId(hit.document.targetId)
                    if (panel == null) {
                        false
                    } else {
                        if (!dock.isVisible(panel)) togglePanel(panel)
                        true
                    }
                }
            }
        if (!activated) {
            console.warning("Search target '${hit.document.targetId}' no longer exists")
            status("Search target gone — refresh the index")
        }
        bump()
        return activated
    }

    /** Visual graph complexity metrics for the Visual Sync header. */
    public fun visualMetrics(): VisualGraphMetrics = VisualRoundTrip.metrics(visualScript.session.graph)

    /**
     * Runs the generate/parse/generate proof on the live visual graph
     * and stores the verdict for the panel. Also feeds the graph into
     * the sync session so its state reflects the current canvas.
     */
    public fun verifyVisualRoundTrip(): RoundTripResult {
        visualSync.editGraph(visualScript.session.graph)
        val result = VisualRoundTrip.verify(visualScript.session.graph)
        lastRoundTrip = result
        console.info(result.verdict(locale()))
        status(result.verdict(locale()))
        bump()
        return result
    }

    /** Graph -> Rotlang sync; false when conflicted or codegen fails. */
    public fun syncVisualFromGraph(): Boolean {
        visualSync.editGraph(visualScript.session.graph)
        val synced = visualSync.syncFromGraph()
        status(visualSync.statusLine(locale()))
        bump()
        return synced
    }

    /** Rotlang -> graph sync; loads the parsed graph into the canvas. */
    public fun syncVisualFromText(): Boolean {
        val synced = visualSync.syncFromText()
        if (synced) {
            visualScript.session.load(visualSync.graph)
        }
        status(visualSync.statusLine(locale()))
        bump()
        return synced
    }

    /** Records a Rotlang-pane edit into the sync session. */
    public fun editVisualText(text: String) {
        visualSync.editGraph(visualScript.session.graph)
        visualSync.editText(text)
        bump()
    }

    /** Conflict resolution keeping the graph side. */
    public fun resolveVisualKeepingGraph(): Boolean {
        visualSync.editGraph(visualScript.session.graph)
        val resolved = visualSync.resolveKeepingGraph()
        status(visualSync.statusLine(locale()))
        bump()
        return resolved
    }

    /** Conflict resolution keeping the Rotlang side. */
    public fun resolveVisualKeepingText(): Boolean {
        val resolved = visualSync.resolveKeepingText()
        if (resolved) {
            visualScript.session.load(visualSync.graph)
        }
        status(visualSync.statusLine(locale()))
        bump()
        return resolved
    }

    /**
     * Executes one wave-8 catalogue command (`studio:…`), honouring its
     * measured availability: blocked commands explain themselves in the
     * console and status bar instead of silently doing nothing.
     */
    @Suppress("CyclomaticComplexMethod") // catalogue command dispatch
    public fun executeCatalogCommand(id: String): Boolean {
        val command = commandCatalog.command(id)
        if (command == null) {
            console.warning("Unknown command '$id'")
            return false
        }
        val blocker = command.blocker(paletteContext())
        if (blocker != dev.ma3d.editor.CommandBlocker.NONE) {
            val message =
                dev.ma3d.editor.StudioStrings
                    .text(locale(), blocker.messageKey)
            console.warning("${command.title(locale())}: $message")
            status(message)
            bump()
            return false
        }
        commandCatalog.usage.record(id)
        when (id) {
            "studio:saveScene" -> dispatch(EditorAction.SaveScene)
            "studio:undo" -> undo()
            "studio:redo" -> redo()
            "studio:deleteSelection" -> deleteSelected()
            "studio:duplicateSelection" -> duplicateSelected()
            "studio:frameSelection" -> frameSelection()
            "studio:frameAll" -> frameAll()
            "studio:play" -> play()
            "studio:stop" -> stop()
            "studio:stepFrame" -> dispatch(EditorAction.StepFrame)
            "studio:diagnostics" -> showPanelOnce(EditorPanel.Diagnostics)
            "studio:globalSearch" -> {
                rebuildStudioSearch()
                showPanelOnce(EditorPanel.Search)
            }
            "studio:profilerDeep" -> showPanelOnce(EditorPanel.ProfilerDeep)
            "studio:exportProfiler" -> console.info(exportProfilerJson())
            "studio:saveBaseline" -> saveProfilerBaseline()
            "studio:clearProfiler" -> clearProfiler()
            "studio:assetInsights" -> showPanelOnce(EditorPanel.AssetInsights)
            "studio:showBrokenAssets" -> {
                assetStudio.setOnlyBroken(true)
                showPanelOnce(EditorPanel.Assets)
            }
            "studio:reimportDirty" -> {
                val order = assetInsightsReport().reimportOrder
                console.info("Reimport queue (${order.size}): ${order.joinToString()}")
                status("Reimport queue: ${order.size} asset(s)")
            }
            "studio:visualSync" -> showPanelOnce(EditorPanel.VisualSync)
            "studio:verifyRoundTrip" -> verifyVisualRoundTrip()
            "studio:saveScripts" -> {
                var saved = 0
                for (path in session.scriptPaths()) {
                    val document = session.script(path) ?: continue
                    if (document.isDirty) {
                        document.markSaved()
                        saved++
                    }
                }
                console.info("Saved $saved script(s)")
                status("Saved $saved script(s)")
            }
            "studio:preferences" -> showPanelOnce(EditorPanel.Preferences)
            "studio:resetLayout" -> resetLayout()
            "studio:addComponent" -> showPanelOnce(EditorPanel.DeepInspector)
            "studio:commandPalette" -> openCommandPalette()
            else -> console.warning("Unhandled catalogue command '$id'")
        }
        bump()
        return true
    }

    private fun showPanelOnce(panel: EditorPanel) {
        if (!dock.isVisible(panel)) togglePanel(panel)
    }

    /** Copies [text] to the system clipboard when a display exists. */
    public fun copyReportToClipboard(
        label: String,
        text: String,
    ): Boolean {
        val copied =
            try {
                val clipboard =
                    java.awt.Toolkit
                        .getDefaultToolkit()
                        .systemClipboard
                clipboard.setContents(java.awt.datatransfer.StringSelection(text), null)
                true
            } catch (e: Exception) {
                // Headless captures: the report still lands in the console.
                console.info("$label report:\n$text")
                false
            }
        status(if (copied) "$label report copied" else "$label report in console")
        bump()
        return copied
    }

    // ----- workspace persistence -----

    /** Current workspace snapshot (preferences/layout/camera/bookmarks/…). */
    public fun currentWorkspace(): EditorWorkspace =
        EditorWorkspace(
            preferences = preferences,
            layoutText = dock.serialize(),
            camera = camera,
            bookmarks = viewportController.bookmarks.toMap(),
            recentScenes = recentScenes,
            consoleHistory = consoleHistory.entries(),
            extraKeys =
                mapOf(
                    "studio.preferences" to studioPreferences.encode(),
                    "studio.assets" to assetStudio.encodeUserState(),
                    "studio.commandRecents" to commandPalette.encodeRecents(),
                    "studio.layoutPreset" to layoutPresetId,
                    "studio.commandUsage" to commandCatalog.usage.encode(),
                    "studio.searchHistory" to studioSearch.history.encode(),
                ),
        )

    /** Applies a loaded workspace; returns warnings worth showing. */
    public fun applyWorkspace(workspace: EditorWorkspace): List<String> {
        val warnings = mutableListOf<String>()
        applyPreferences(workspace.preferences)
        workspace.layoutText?.let { layout ->
            try {
                dock.restoreFrom(GuiDockLayout.parse(layout))
            } catch (e: IllegalArgumentException) {
                warnings += "ignored invalid saved layout: ${e.message}"
            }
        }
        workspace.camera?.let { saved -> camera = saved }
        viewportController.bookmarks.clear()
        viewportController.bookmarks.putAll(workspace.bookmarks)
        recentScenes = workspace.recentScenes
        workspace.extraKeys["studio.preferences"]?.let { encoded ->
            val (decoded, decodeWarnings) = StudioPreferences.decode(encoded)
            for (descriptor in StudioPreferences.DESCRIPTORS) {
                studioPreferences.set(descriptor.key, decoded.get(descriptor.key))
            }
            warnings += decodeWarnings
            syncStudioPreferences()
        }
        workspace.extraKeys["studio.assets"]?.let { assetStudio.decodeUserState(it) }
        workspace.extraKeys["studio.commandRecents"]?.let {
            refreshCommandPalette()
            commandPalette.decodeRecents(it)
        }
        workspace.extraKeys["studio.layoutPreset"]?.let { layoutPresetId = it }
        workspace.extraKeys["studio.commandUsage"]?.let { commandCatalog.usage.decode(it) }
        workspace.extraKeys["studio.searchHistory"]?.let { studioSearch.history.decode(it) }
        consoleHistory.clear()
        for (line in workspace.consoleHistory) {
            consoleHistory.record(line)
        }
        status("Workspace restored")
        bump()
        return warnings
    }

    /** Saves the workspace to [file] (atomic write via [WorkspaceStore]). */
    public fun saveWorkspaceTo(file: Path) {
        runGuarded("Save workspace") {
            WorkspaceStore.saveToFile(currentWorkspace(), file)
            console.success("Workspace saved to $file")
            status("Workspace saved")
        }
        bump()
    }

    /** Loads and applies the workspace at [file]; warnings go to console. */
    public fun loadWorkspaceFrom(file: Path) {
        runGuarded("Load workspace") {
            val result = WorkspaceStore.loadFromFile(file)
            for (warning in result.warnings) {
                console.warning(warning)
            }
            for (warning in applyWorkspace(result.workspace)) {
                console.warning(warning)
            }
            console.success("Workspace loaded from $file")
        }
        bump()
    }

    /** Notes a scene file in the recents list (persisted with workspace). */
    public fun noteRecentScene(file: Path) {
        recentScenes =
            currentWorkspace().withRecentScene(file.toString()).recentScenes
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

/** Builtin console commands, registered once per editor state. */
public fun buildConsoleRegistry(): ConsoleCommandRegistry {
    val registry = ConsoleCommandRegistry()

    fun spec(
        name: String,
        usage: String,
        description: String,
        aliases: List<String> = emptyList(),
    ) {
        registry.register(ConsoleCommandSpec(name, usage, description, aliases))
    }
    spec("help", "help [cmd]", "List commands or explain one", listOf("?"))
    spec("clear", "clear", "Clear the console")
    spec("echo", "echo <text>", "Print text to the console")
    spec("nodes", "nodes", "List scene nodes")
    spec("select", "select <name|pattern>", "Select by name or wildcard pattern", listOf("sel"))
    spec("select-all", "select-all", "Select every node")
    spec("select-none", "select-none", "Clear the selection")
    spec("select-similar", "select-similar", "Select nodes like the primary selection")
    spec("invert", "invert", "Invert the selection")
    spec("focus", "focus <name>", "Select and frame a node")
    spec("add", "add [name]", "Add a node under the selection")
    spec("delete", "delete", "Delete the selection", listOf("del"))
    spec("duplicate", "duplicate", "Duplicate the primary selection", listOf("dup"))
    spec("array", "array <count> [x y z]", "Duplicate in a linear array")
    spec("undo", "undo", "Undo one step")
    spec("redo", "redo", "Redo one step")
    spec("play", "play", "Enter play mode")
    spec("stop", "stop", "Leave play mode, restoring the scene")
    spec("save", "save", "Save the scene to its file")
    spec("frame", "frame", "Frame the selection in the viewport")
    spec("frame-all", "frame-all", "Frame the whole scene")
    spec("layout", "layout", "Print the dock layout")
    spec("layout-reset", "layout-reset", "Restore the default layout")
    spec("panel", "panel <id>", "Toggle a dock panel")
    spec("tool", "tool <translate|rotate|scale>", "Switch the gizmo tool")
    spec("snap", "snap", "Toggle gizmo snapping")
    spec("grid", "grid", "Toggle the viewport grid")
    spec("labels", "labels", "Toggle viewport labels")
    spec("view", "view <front|back|left|right|top|bottom|iso>", "Preset camera view")
    spec("camera", "camera [show|reset|bookmark n|recall n]", "Inspect/store/recall the camera")
    spec("move", "move <x> <y> <z>", "Move the selection by a delta")
    spec("rotate", "rotate <degrees>", "Rotate the selection around Y")
    spec("scale", "scale <factor>", "Scale the selection about its centroid")
    spec("align", "align <x|y|z> [min|center|max]", "Align the selection")
    spec("distribute", "distribute <x|y|z>", "Distribute the selection evenly")
    spec("mirror", "mirror <x|y|z>", "Mirror the selection across a plane")
    spec("drop", "drop", "Drop the selection onto the floor")
    spec("snap-grid", "snap-grid", "Snap selection positions to the grid")
    spec("set", "set [key value]", "Show or set a preference")
    spec("get", "get <key>", "Show one preference")
    spec("stats", "stats", "Frame profiler + viewport frame statistics")
    spec("assets", "assets [query]", "Search project assets")
    spec("set-save", "set-save <name>", "Save the selection as a named set")
    spec("set-recall", "set-recall <name>", "Recall a named selection set")
    spec("set-list", "set-list", "List selection sets")
    spec("set-delete", "set-delete <name>", "Delete a selection set")
    spec("history", "history", "Show console command history")
    spec("theme", "theme <d2|classic|contrast>", "Switch Studio theme (D2 default)")
    spec("locale", "locale <en|es>", "Switch Studio language")
    spec("layout-preset", "layout-preset <id>", "Apply a workspace layout preset")
    spec(
        "profiler",
        "profiler [show|record|pause|clear|baseline|frames n|export]",
        "Real-frame profiler controls",
    )
    spec("components", "components", "Rotlang for the selected entity's components")
    spec("palette", "palette", "Open the command palette")
    spec("workspace-save", "workspace-save [file]", "Persist layout/preferences/camera")
    spec("workspace-load", "workspace-load [file]", "Restore layout/preferences/camera")
    return registry
}

/** Identity-based de-duplication for node lists (selection merging). */
private fun List<SceneNode>.distinctByIdentity(): List<SceneNode> {
    val result = mutableListOf<SceneNode>()
    for (node in this) {
        if (result.none { it === node }) result.add(node)
    }
    return result
}
