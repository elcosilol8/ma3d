package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** Play mode state. The only legal transitions are Stopped -> Playing -> Stopped. */
public enum class PlayState {
    Stopped,
    Playing,
}

/**
 * One row of the flattened hierarchy: depth-first pre-order, root at depth 0.
 * [path] joins names (`Root/Player/Arm`); [indexPath] is the child-index route
 * from the root and stays unambiguous even when sibling names repeat.
 */
public data class HierarchyEntry(
    public val node: SceneNode,
    public val depth: Int,
    public val path: String,
    public val indexPath: List<Int>,
)

/**
 * Headless editor model: one project, one open scene, selection, inspector edits,
 * undo/redo through [CommandStack], play/stop with snapshot restore, scene
 * save/load through [SceneCodec], script documents and prefab instantiation.
 * The Swing window (another lane) is a view over this class; everything here is
 * testable without a display.
 *
 * Semantics worth knowing:
 * - The session owns the scene. [scene] is replaced (new instance) on open, load
 *   and stop-restore, so callers must re-read it instead of caching nodes across
 *   those operations. Selection is cleared on open/load/stop.
 * - The synthetic root can be selected and inspected but not renamed, moved,
 *   deleted or reparented.
 * - Undo history does not cross a play boundary: [play] and [stop] clear it,
 *   because restored nodes are fresh instances and stale commands would mutate
 *   detached nodes. Edits made while Playing are undoable until [stop].
 * - Renaming replaces the node instance (core names are immutable). The session
 *   remaps the selection to the replacement; undoing/redoing a rename swaps the
 *   instance again and the selection entry for that node is pruned.
 * - [isSceneDirty] compares the canonical encoding against the last saved text,
 *   so undoing back to the saved state reports clean again.
 */
public class EditorSession(
    projectName: String = "Untitled Project",
    scene: Scene = Scene("Untitled Scene"),
) {
    public var projectName: String =
        InspectorValidation.validateName(projectName, "Project name")
        private set

    public var scene: Scene = scene
        private set

    public val commands: CommandStack = CommandStack()

    public var playState: PlayState = PlayState.Stopped
        private set

    private var playSnapshot: Scene? = null
    private val mutableSelection: MutableList<SceneNode> = mutableListOf()
    private var savedText: String? = encodeOrNull(scene)
    private val scripts: MutableMap<String, ScriptDocument> = mutableMapOf()

    // ----- project / scene lifecycle -----

    public fun openProject(
        name: String,
        scene: Scene,
    ) {
        requireStopped("open a project")
        projectName = InspectorValidation.validateName(name, "Project name")
        installScene(scene)
    }

    public fun openScene(scene: Scene) {
        requireStopped("open a scene")
        installScene(scene)
    }

    public fun newScene(name: String): Scene {
        requireStopped("create a scene")
        val created = Scene(InspectorValidation.validateName(name, "Scene name"))
        installScene(created)
        return created
    }

    /**
     * Decodes and opens a scene. On a format error the current scene, selection
     * and undo history are left untouched.
     */
    public fun loadSceneText(text: String): Scene {
        requireStopped("load a scene")
        val decoded = SceneCodec.decode(text)
        installScene(decoded)
        return decoded
    }

    public fun loadSceneFromFile(file: Path): Scene = loadSceneText(Files.readString(file, StandardCharsets.UTF_8))

    /** Encodes the scene and marks it clean. Allowed while Playing (explicit save). */
    public fun saveSceneText(): String {
        val text = SceneCodec.encode(scene)
        savedText = text
        return text
    }

    public fun saveSceneToFile(file: Path) {
        val text = saveSceneText()
        val parent = file.toAbsolutePath().parent
        if (parent != null) {
            Files.createDirectories(parent)
        }
        Files.writeString(file, text, StandardCharsets.UTF_8)
    }

    public fun isSceneDirty(): Boolean = encodeOrNull(scene) != savedText

    private fun installScene(newScene: Scene) {
        scene = newScene
        commands.clear()
        mutableSelection.clear()
        savedText = encodeOrNull(newScene)
    }

    // ----- hierarchy / lookup -----

    /** Flattened hierarchy in depth-first pre-order, root first at depth 0. */
    public fun hierarchy(): List<HierarchyEntry> {
        val entries = mutableListOf<HierarchyEntry>()

        fun recurse(
            node: SceneNode,
            depth: Int,
            path: String,
            indexPath: List<Int>,
        ) {
            entries.add(HierarchyEntry(node, depth, path, indexPath))
            node.children.forEachIndexed { index, child ->
                recurse(child, depth + 1, "$path/${child.name}", indexPath + index)
            }
        }
        recurse(scene.root, 0, scene.root.name, emptyList())
        return entries
    }

    /** True if [node] is part of the open scene (identity, not name equality). */
    public fun containsNode(node: SceneNode): Boolean {
        var found = false
        scene.root.walk { candidate, _ ->
            if (candidate === node) found = true
        }
        return found
    }

    /** Resolves an [HierarchyEntry.indexPath]; null if the route no longer exists. */
    public fun nodeAt(indexPath: List<Int>): SceneNode? {
        var current = scene.root
        for (index in indexPath) {
            current = current.children.getOrNull(index) ?: return null
        }
        return current
    }

    // ----- selection -----

    /** Selected nodes in selection order; the last one is the primary selection. */
    public val selection: List<SceneNode>
        get() = mutableSelection.toList()

    public val primarySelection: SceneNode?
        get() = mutableSelection.lastOrNull()

    /**
     * Selects [node]. Without [additive] the selection becomes just [node];
     * with it, [node] is added (or moved to the end, becoming primary).
     */
    public fun select(
        node: SceneNode,
        additive: Boolean = false,
    ) {
        requireInScene(node)
        if (!additive) {
            mutableSelection.clear()
        }
        mutableSelection.removeAll { it === node }
        mutableSelection.add(node)
    }

    public fun toggleSelect(node: SceneNode) {
        requireInScene(node)
        if (!mutableSelection.removeAll { it === node }) {
            mutableSelection.add(node)
        }
    }

    public fun selectNodes(nodes: List<SceneNode>) {
        for (node in nodes) {
            requireInScene(node)
        }
        mutableSelection.clear()
        for (node in nodes) {
            if (mutableSelection.none { it === node }) {
                mutableSelection.add(node)
            }
        }
    }

    public fun clearSelection() {
        mutableSelection.clear()
    }

    // ----- inspector -----

    /** Inspector read model for the primary selection, or null if none. */
    public fun inspector(): InspectorState? = primarySelection?.let { inspectorFor(it) }

    public fun inspectorFor(node: SceneNode): InspectorState {
        requireInScene(node)
        val names = mutableListOf<String>()
        var cursor: SceneNode? = node
        while (cursor != null) {
            names.add(cursor.name)
            cursor = cursor.parent
        }
        names.reverse()
        return InspectorState(
            nodeName = node.name,
            path = names.joinToString("/"),
            depth = names.size - 1,
            isRoot = node === scene.root,
            childCount = node.children.size,
            transform = node.localTransform,
            entityIndex = node.entity?.index,
            entityGeneration = node.entity?.generation,
        )
    }

    // ----- edits (all undoable through the command stack) -----

    /** Creates a node under [parent], selects it and returns it. */
    public fun addNode(
        parent: SceneNode,
        name: String,
        transform: Transform = Transform.IDENTITY,
    ): SceneNode {
        requireInScene(parent)
        InspectorValidation.validateTransform(transform)
        val node = SceneNode(InspectorValidation.validateName(name, "Node name"), transform)
        commands.execute(AddNodeCommand(parent, node))
        select(node)
        return node
    }

    /**
     * Renames [node] and returns the replacement instance now in the scene
     * (core node names are immutable, so rename swaps the node). Renaming to the
     * current name is a no-op that returns [node] without touching history.
     */
    public fun renameNode(
        node: SceneNode,
        newName: String,
    ): SceneNode {
        requireInScene(node)
        require(node !== scene.root) { "The scene root cannot be renamed" }
        val validated = InspectorValidation.validateName(newName, "Node name")
        if (validated == node.name) return node
        val parent = checkNotNull(node.parent) { "Node '${node.name}' has no parent" }
        val index = parent.children.indexOf(node)
        commands.execute(RenameNodeCommand(scene, node, validated))
        val replacement = parent.children[index]
        for (i in mutableSelection.indices) {
            if (mutableSelection[i] === node) {
                mutableSelection[i] = replacement
            }
        }
        return replacement
    }

    /** Renames the primary selection; null when nothing is selected. */
    public fun renameSelected(newName: String): SceneNode? = primarySelection?.let { renameNode(it, newName) }

    public fun setNodeTransform(
        node: SceneNode,
        transform: Transform,
    ) {
        requireInScene(node)
        require(node !== scene.root) { "The scene root transform is locked" }
        InspectorValidation.validateTransform(transform)
        commands.execute(SetTransformCommand(node, transform))
    }

    /** Applies [transform] to the primary selection; false when nothing selected. */
    public fun setSelectedTransform(transform: Transform): Boolean {
        val node = primarySelection ?: return false
        setNodeTransform(node, transform)
        return true
    }

    /** Translates [node] by [delta] as one undoable command. */
    public fun moveNode(
        node: SceneNode,
        delta: Vec3,
    ) {
        requireInScene(node)
        require(node !== scene.root) { "The scene root cannot be moved" }
        InspectorValidation.validateDelta(delta)
        val current = node.localTransform
        val moved = current.copy(position = current.position + delta)
        InspectorValidation.validateTransform(moved)
        commands.execute(SetTransformCommand(node, moved))
    }

    /**
     * Translates every selected non-root node by [delta] as one undoable unit.
     * Returns how many nodes moved (0 when the selection is empty or root-only).
     */
    public fun moveSelected(delta: Vec3): Int {
        InspectorValidation.validateDelta(delta)
        val targets = mutableSelection.filter { it !== scene.root }
        if (targets.isEmpty()) return 0
        val moves =
            targets.map { node ->
                val moved = node.localTransform.copy(position = node.localTransform.position + delta)
                InspectorValidation.validateTransform(moved)
                SetTransformCommand(node, moved)
            }
        if (moves.size == 1) {
            commands.execute(moves.single())
        } else {
            commands.execute(CompositeCommand("Move ${moves.size} nodes", moves))
        }
        return targets.size
    }

    /**
     * Moves [node] under [newParent] at final sibling [index] (default: append).
     * Returns false without touching history when [node] is already there.
     */
    public fun reparentNode(
        node: SceneNode,
        newParent: SceneNode,
        index: Int = Int.MAX_VALUE,
    ): Boolean {
        requireInScene(node)
        requireInScene(newParent)
        require(node !== scene.root) { "The scene root cannot be reparented" }
        require(node !== newParent) { "A node cannot be its own parent" }
        require(!node.isAncestorOf(newParent)) {
            "Moving '${node.name}' under '${newParent.name}' would create a cycle"
        }
        val currentParent = checkNotNull(node.parent) { "Node '${node.name}' has no parent" }
        if (currentParent === newParent) {
            val currentIndex = currentParent.children.indexOf(node)
            val targetIndex = index.coerceIn(0, currentParent.children.size - 1)
            if (targetIndex == currentIndex) return false
        }
        commands.execute(ReparentNodeCommand(node, newParent, index))
        return true
    }

    /** Deletes [node] and its subtree. Undo restores it at its sibling index. */
    public fun deleteNode(node: SceneNode) {
        requireInScene(node)
        require(node !== scene.root) { "The scene root cannot be deleted" }
        commands.execute(RemoveNodeAtCommand(node))
        pruneSelection()
    }

    /**
     * Deletes the selected subtrees as one undoable unit. The root is skipped
     * (and stays selected), and a selected descendant of another selected node
     * is deleted with its ancestor. Returns the number of subtrees deleted.
     */
    public fun deleteSelected(): Int {
        val selected = mutableSelection.filter { it !== scene.root }
        val targets =
            selected.filter { node ->
                selected.none { other -> other !== node && other.isAncestorOf(node) }
            }
        if (targets.isEmpty()) return 0
        val removals = targets.map { RemoveNodeAtCommand(it) }
        if (removals.size == 1) {
            commands.execute(removals.single())
        } else {
            commands.execute(CompositeCommand("Remove ${removals.size} nodes", removals))
        }
        pruneSelection()
        return targets.size
    }

    // ----- undo / redo -----

    public val canUndo: Boolean
        get() = commands.canUndo

    public val canRedo: Boolean
        get() = commands.canRedo

    /** Undoes one command; returns its label or null when history is empty. */
    public fun undo(): String? {
        val label = commands.undo()
        pruneSelection()
        return label
    }

    /** Redoes one command; returns its label or null when nothing to redo. */
    public fun redo(): String? {
        val label = commands.redo()
        pruneSelection()
        return label
    }

    // ----- play / stop -----

    /**
     * Enters Play: deep-snapshots the scene (hierarchy, transforms, entity
     * references) so [stop] can restore it exactly. Throws if already Playing.
     */
    public fun play() {
        check(playState == PlayState.Stopped) { "Cannot play: already Playing" }
        playSnapshot = cloneScene(scene)
        commands.clear()
        playState = PlayState.Playing
    }

    /**
     * Leaves Play and restores the snapshot taken by [play], discarding every
     * change made while Playing. Throws if not Playing.
     */
    public fun stop() {
        check(playState == PlayState.Playing) { "Cannot stop: not Playing" }
        scene = checkNotNull(playSnapshot) { "Playing without a snapshot" }
        playSnapshot = null
        playState = PlayState.Stopped
        commands.clear()
        mutableSelection.clear()
    }

    private fun cloneScene(source: Scene): Scene {
        val copy = Scene(source.name)
        copy.root.localTransform = source.root.localTransform
        for (child in source.root.children) {
            copy.root.addChild(cloneSubtree(child, keepEntity = true))
        }
        return copy
    }

    // ----- prefabs -----

    /** Captures [node]'s subtree as a [Prefab] template (see [Prefab] limits). */
    public fun createPrefab(
        node: SceneNode,
        name: String = node.name,
    ): Prefab {
        requireInScene(node)
        require(node !== scene.root) { "The scene root cannot become a prefab" }
        return Prefab(name, node)
    }

    /**
     * Instantiates [prefab] under [parent] with scene-unique deterministic names,
     * as one undoable command. The instance root becomes the selection.
     */
    public fun instantiatePrefab(
        prefab: Prefab,
        parent: SceneNode = scene.root,
    ): SceneNode {
        requireInScene(parent)
        val existingNames = mutableSetOf<String>()
        scene.root.walk { node, _ -> existingNames.add(node.name) }
        val instance = prefab.instantiateClone(existingNames)
        commands.execute(AddNodeCommand(parent, instance))
        select(instance)
        return instance
    }

    /**
     * Clones [node]'s subtree next to it (same parent, next sibling slot) with
     * scene-unique deterministic names. The clone becomes the selection.
     */
    public fun duplicateNode(node: SceneNode): SceneNode {
        requireInScene(node)
        require(node !== scene.root) { "The scene root cannot be duplicated" }
        val parent = checkNotNull(node.parent) { "Node '${node.name}' has no parent" }
        val existingNames = mutableSetOf<String>()
        scene.root.walk { candidate, _ -> existingNames.add(candidate.name) }
        val clone = Prefab(node.name, node).instantiateClone(existingNames)
        val index = parent.children.indexOf(node) + 1
        commands.execute(AddNodeAtCommand(parent, clone, index))
        select(clone)
        return clone
    }

    // ----- scripts -----

    /**
     * Opens the script at [path], or returns the already-open document for that
     * path (its current text wins over [initialText]).
     */
    public fun openScript(
        path: String,
        initialText: String = "",
    ): ScriptDocument {
        val key = path.trim()
        require(key.isNotEmpty()) { "Script path must not be blank" }
        return scripts.getOrPut(key) { ScriptDocument(key, initialText) }
    }

    public fun script(path: String): ScriptDocument? = scripts[path.trim()]

    /** Open script paths, sorted for deterministic UI lists. */
    public fun scriptPaths(): List<String> = scripts.keys.sorted()

    /**
     * Closes a script. Returns false when it is not open, or when it has unsaved
     * changes and [force] is false.
     */
    public fun closeScript(
        path: String,
        force: Boolean = false,
    ): Boolean {
        val key = path.trim()
        val document = scripts[key] ?: return false
        if (document.isDirty && !force) return false
        scripts.remove(key)
        return true
    }

    // ----- internals -----

    private fun requireInScene(node: SceneNode) {
        require(containsNode(node)) { "Node '${node.name}' is not part of the open scene" }
    }

    private fun requireStopped(action: String) {
        check(playState == PlayState.Stopped) { "Cannot $action while Playing; stop first" }
    }

    private fun pruneSelection() {
        mutableSelection.retainAll { containsNode(it) }
    }

    private fun encodeOrNull(candidate: Scene): String? =
        try {
            SceneCodec.encode(candidate)
        } catch (e: IllegalArgumentException) {
            null
        }
}
