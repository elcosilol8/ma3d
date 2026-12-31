package dev.ma3d.editor

import dev.ma3d.core.SceneNode

/**
 * Inserts [child] into [parent] at [index] (clamped to the child list bounds).
 * [SceneNode] only appends, so the sibling order is rebuilt deterministically
 * around the slot, the same approach [RenameNodeCommand] uses.
 */
internal fun insertChildAt(
    parent: SceneNode,
    child: SceneNode,
    index: Int,
) {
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

/**
 * Adds [node] under [parent] at a fixed sibling [index]; undo detaches it and
 * redo re-inserts it at the same index. Unlike [AddNodeCommand] (append-only),
 * this preserves placement for duplicate/paste style operations.
 */
public class AddNodeAtCommand(
    private val parent: SceneNode,
    private val node: SceneNode,
    private val index: Int,
) : EditorCommand {
    override val label: String = "Add '${node.name}'"

    override fun execute() {
        if (node.parent == null) {
            insertChildAt(parent, node, index)
        }
    }

    override fun undo() {
        node.detach()
    }
}

/**
 * Removes [node] from its parent; undo restores it under the same parent at its
 * original sibling index. (The Phase 0 [RemoveNodeCommand] restores by appending,
 * which changes sibling order; this command is the order-preserving variant the
 * editor session uses for delete.)
 */
public class RemoveNodeAtCommand(
    private val node: SceneNode,
) : EditorCommand {
    override val label: String = "Remove '${node.name}'"

    private var formerParent: SceneNode? = null
    private var formerIndex: Int = -1

    override fun execute() {
        val parent = node.parent ?: return
        formerParent = parent
        formerIndex = parent.children.indexOf(node)
        parent.removeChild(node)
    }

    override fun undo() {
        val parent = formerParent ?: return
        if (node.parent == null) {
            insertChildAt(parent, node, formerIndex)
        }
    }
}

/**
 * Moves [node] under [newParent] so it ends at sibling position [index]
 * (clamped; the default appends). Undo restores the original parent and index.
 * Cycles and self-parenting are rejected at construction.
 */
public class ReparentNodeCommand(
    private val node: SceneNode,
    private val newParent: SceneNode,
    private val index: Int = Int.MAX_VALUE,
) : EditorCommand {
    override val label: String = "Move '${node.name}' under '${newParent.name}'"

    init {
        require(node !== newParent) { "A node cannot be its own parent" }
        require(!node.isAncestorOf(newParent)) {
            "Moving '${node.name}' under '${newParent.name}' would create a cycle"
        }
        require(node.parent != null) { "The scene root cannot be reparented" }
    }

    private var formerParent: SceneNode? = null
    private var formerIndex: Int = -1

    override fun execute() {
        val parent = node.parent ?: return
        formerParent = parent
        formerIndex = parent.children.indexOf(node)
        parent.removeChild(node)
        insertChildAt(newParent, node, index)
    }

    override fun undo() {
        val parent = formerParent ?: return
        node.detach()
        insertChildAt(parent, node, formerIndex)
    }
}
