package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.math.Transform

/**
 * One undoable editor operation. Contract: [execute] and [undo] are exact
 * inverses, and a command instance may be executed, undone and redone in order.
 * Commands mutate the scene model only; no UI toolkit exists in Phase 0.
 */
public interface EditorCommand {
    public val label: String

    public fun execute()

    public fun undo()
}

/**
 * Undo/redo stack. Executing a new command clears the redo history.
 * [undo] and [redo] return the affected command label, or null when empty.
 */
public class CommandStack {
    private val undoStack: MutableList<EditorCommand> = mutableListOf()
    private val redoStack: MutableList<EditorCommand> = mutableListOf()

    public val canUndo: Boolean
        get() = undoStack.isNotEmpty()

    public val canRedo: Boolean
        get() = redoStack.isNotEmpty()

    public val undoDepth: Int
        get() = undoStack.size

    public val redoDepth: Int
        get() = redoStack.size

    public fun execute(command: EditorCommand): String {
        command.execute()
        undoStack.add(command)
        redoStack.clear()
        return command.label
    }

    public fun undo(): String? {
        if (undoStack.isEmpty()) return null
        val command = undoStack.removeAt(undoStack.lastIndex)
        command.undo()
        redoStack.add(command)
        return command.label
    }

    public fun redo(): String? {
        if (redoStack.isEmpty()) return null
        val command = redoStack.removeAt(redoStack.lastIndex)
        command.execute()
        undoStack.add(command)
        return command.label
    }

    /** Labels of the undo history, oldest first, for UI menus. */
    public fun historyLabels(): List<String> = undoStack.map { it.label }

    public fun clear() {
        undoStack.clear()
        redoStack.clear()
    }
}

/** Adds [node] under [parent]; undo detaches it. Redo re-attaches the same node. */
public class AddNodeCommand(
    private val parent: SceneNode,
    private val node: SceneNode,
) : EditorCommand {
    override val label: String = "Add '${node.name}'"

    override fun execute() {
        if (node.parent == null) {
            parent.addChild(node)
        }
    }

    override fun undo() {
        node.detach()
    }
}

/** Removes [node] from its parent; undo restores it under the same parent. */
public class RemoveNodeCommand(
    private val node: SceneNode,
) : EditorCommand {
    override val label: String = "Remove '${node.name}'"

    private var formerParent: SceneNode? = null

    override fun execute() {
        formerParent = node.parent
        node.detach()
    }

    override fun undo() {
        val parent = formerParent
        if (parent != null && node.parent == null) {
            parent.addChild(node)
        }
    }
}

/** Sets a node's local transform; undo restores the previous transform. */
public class SetTransformCommand(
    private val node: SceneNode,
    private val newTransform: Transform,
) : EditorCommand {
    override val label: String = "Transform '${node.name}'"

    private var previous: Transform? = null

    override fun execute() {
        if (previous == null) {
            previous = node.localTransform
        }
        node.localTransform = newTransform
    }

    override fun undo() {
        val prev = previous
        if (prev != null) {
            node.localTransform = prev
        }
    }
}

/** Renames a node by replacing it in its parent, preserving children and order slot. */
public class RenameNodeCommand(
    private val scene: Scene,
    private val node: SceneNode,
    private val newName: String,
) : EditorCommand {
    override val label: String = "Rename '${node.name}' to '$newName'"

    init {
        require(newName.isNotBlank()) { "New node name must not be blank" }
        require(node !== scene.root) { "The scene root cannot be renamed" }
    }

    private var renamed: SceneNode? = null

    override fun execute() {
        val parent = node.parent ?: return
        val replacement =
            renamed ?: SceneNode(
                name = newName,
                localTransform = node.localTransform,
                entity = node.entity,
            ).also { renamed = it }
        val index = parent.children.indexOf(node)
        parent.removeChild(node)
        insertAt(parent, replacement, index)
        moveChildren(node, replacement)
    }

    override fun undo() {
        val replacement = renamed ?: return
        val parent = replacement.parent ?: return
        val index = parent.children.indexOf(replacement)
        parent.removeChild(replacement)
        insertAt(parent, node, index)
        moveChildren(replacement, node)
    }

    private fun moveChildren(
        from: SceneNode,
        to: SceneNode,
    ) {
        for (child in from.children) {
            from.removeChild(child)
            to.addChild(child)
        }
    }

    private fun insertAt(
        parent: SceneNode,
        child: SceneNode,
        index: Int,
    ) {
        // SceneNode appends; rebuild order deterministically around the slot.
        val existing = parent.children
        for (sibling in existing) {
            parent.removeChild(sibling)
        }
        val ordered = existing.toMutableList()
        ordered.add(index.coerceIn(0, ordered.size), child)
        for (sibling in ordered) {
            parent.addChild(sibling)
        }
    }
}

/** Groups several commands into one undoable unit, undone in reverse order. */
public class CompositeCommand(
    override val label: String,
    private val commands: List<EditorCommand>,
) : EditorCommand {
    init {
        require(commands.isNotEmpty()) { "CompositeCommand needs at least one command" }
    }

    override fun execute() {
        for (command in commands) {
            command.execute()
        }
    }

    override fun undo() {
        for (command in commands.asReversed()) {
            command.undo()
        }
    }
}
