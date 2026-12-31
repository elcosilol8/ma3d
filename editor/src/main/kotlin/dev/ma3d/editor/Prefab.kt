package dev.ma3d.editor

import dev.ma3d.core.SceneNode

/** Deep-clones a subtree. Entity references are kept only when [keepEntity] is true. */
internal fun cloneSubtree(
    node: SceneNode,
    keepEntity: Boolean,
): SceneNode {
    val copy =
        SceneNode(
            name = node.name,
            localTransform = node.localTransform,
            entity = if (keepEntity) node.entity else null,
        )
    for (child in node.children) {
        copy.addChild(cloneSubtree(child, keepEntity))
    }
    return copy
}

/**
 * Returns [desired] if free, otherwise `"<base> (2)"`, `"<base> (3)"`, ... where
 * `<base>` is [desired] without a trailing ` (n)` suffix. The chosen name is added
 * to [taken]. Deterministic for a given [taken] set and call order.
 */
internal fun uniqueName(
    desired: String,
    taken: MutableSet<String>,
): String {
    if (desired !in taken) {
        taken.add(desired)
        return desired
    }
    val base = desired.replace(TRAILING_SUFFIX, "")
    var suffix = 2
    while ("$base ($suffix)" in taken) {
        suffix++
    }
    val result = "$base ($suffix)"
    taken.add(result)
    return result
}

private val TRAILING_SUFFIX: Regex = Regex(""" \(\d+\)$""")

/**
 * A reusable subtree template (basic prefab). Capturing clones the source subtree,
 * so later edits to the source never leak into the prefab, and every instantiation
 * is a fresh clone that shares no node with the template or other instances.
 *
 * Entity references are dropped on capture: an instance must not alias the source
 * node's ECS entity. Assigning fresh entities to instances is the ECS lane's job.
 * There is no prefab file format or variant/override system yet; a prefab lives in
 * memory for the session.
 */
public class Prefab(
    name: String,
    templateRoot: SceneNode,
) {
    public val name: String = InspectorValidation.validateName(name, "Prefab name")

    private val template: SceneNode = cloneSubtree(templateRoot, keepEntity = false)

    public val nodeCount: Int
        get() = template.nodeCount()

    /** Template node names in depth-first pre-order, root first. */
    public fun templateNames(): List<String> {
        val names = mutableListOf<String>()
        template.walk { node, _ -> names.add(node.name) }
        return names
    }

    /**
     * Clones the template, renaming every node so its name is unique against
     * [existingNames] (which is updated with the assigned names). Renaming walks
     * pre-order and uses [uniqueName], so instantiating into the same scene state
     * always produces the same names.
     */
    internal fun instantiateClone(existingNames: MutableSet<String>): SceneNode = cloneRenamed(template, existingNames)

    private fun cloneRenamed(
        node: SceneNode,
        taken: MutableSet<String>,
    ): SceneNode {
        val copy =
            SceneNode(
                name = uniqueName(node.name, taken),
                localTransform = node.localTransform,
                entity = null,
            )
        for (child in node.children) {
            copy.addChild(cloneRenamed(child, taken))
        }
        return copy
    }
}
