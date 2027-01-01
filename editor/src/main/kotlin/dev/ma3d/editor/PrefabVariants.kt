package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3

/**
 * Prefab assets with variants and per-instance overrides, plus the scene
 * DSL model (Emanuel's decisions: resources have their place in the
 * project/Studio; scenes are authored in Studio and as Rotlang DSL, one
 * path).
 *
 * A [PrefabAsset] is data, not a live scene subtree: nodes carry typed
 * component properties, so the inspector, the DSL and the file format all
 * see the same thing. A variant is a prefab whose [PrefabAsset.baseId]
 * points at another prefab plus a set of [PropertyOverride]s; an instance
 * in a scene carries its own overrides on top. Resolution order is
 * base -> variant -> instance, cycles are rejected, and every override can
 * be reverted individually or applied (baked) back into the prefab.
 *
 * Nested prefabs: a node may reference another prefab by id; instantiation
 * expands it, with the referencing node's transform composed on top.
 */

public sealed interface PropertyValue {
    public data class BoolValue(
        public val value: Boolean,
    ) : PropertyValue

    public data class IntValue(
        public val value: Long,
    ) : PropertyValue

    public data class FloatValue(
        public val value: Double,
    ) : PropertyValue

    public data class StringValue(
        public val value: String,
    ) : PropertyValue

    public data class Vec3Value(
        public val x: Float,
        public val y: Float,
        public val z: Float,
    ) : PropertyValue

    /** sRGB color packed 0xRRGGBB. */
    public data class ColorValue(
        public val rgb: Int,
    ) : PropertyValue

    /** Reference to a project asset by path, e.g. "assets/enemy.png". */
    public data class AssetRefValue(
        public val path: String,
    ) : PropertyValue

    public data class EnumValue(
        public val entry: String,
    ) : PropertyValue

    /** Canonical text form used by codecs and the DSL. */
    public fun encode(): String =
        when (this) {
            is BoolValue -> "bool:$value"
            is IntValue -> "int:$value"
            is FloatValue -> "float:$value"
            is StringValue -> "string:" + escape(value)
            is Vec3Value -> "vec3:$x,$y,$z"
            is ColorValue -> "color:" + rgb.toString(16).padStart(6, '0')
            is AssetRefValue -> "asset:" + escape(path)
            is EnumValue -> "enum:$entry"
        }

    public companion object {
        public fun decode(text: String): PropertyValue {
            val colon = text.indexOf(':')
            require(colon > 0) { "property value must be '<type>:<value>', was '$text'" }
            val kind = text.substring(0, colon)
            val rest = text.substring(colon + 1)
            return when (kind) {
                "bool" -> BoolValue(rest.toBooleanStrict())
                "int" -> IntValue(rest.toLong())
                "float" -> FloatValue(rest.toDouble())
                "string" -> StringValue(unescape(rest))
                "vec3" -> {
                    val parts = rest.split(',')
                    require(parts.size == 3) { "vec3 needs 3 components" }
                    Vec3Value(parts[0].toFloat(), parts[1].toFloat(), parts[2].toFloat())
                }
                "color" -> ColorValue(rest.toInt(16))
                "asset" -> AssetRefValue(unescape(rest))
                "enum" -> EnumValue(rest)
                else -> throw IllegalArgumentException("unknown property value type '$kind'")
            }
        }

        internal fun escape(raw: String): String =
            raw
                .replace("\\", "\\\\")
                .replace(" ", "\\s")
                .replace("\n", "\\n")
                .replace(";", "\\;")

        internal fun unescape(raw: String): String {
            val out = StringBuilder()
            var i = 0
            while (i < raw.length) {
                if (raw[i] == '\\' && i + 1 < raw.length) {
                    when (raw[i + 1]) {
                        's' -> out.append(' ')
                        'n' -> out.append('\n')
                        else -> out.append(raw[i + 1])
                    }
                    i += 2
                } else {
                    out.append(raw[i])
                    i++
                }
            }
            return out.toString()
        }
    }
}

public data class ComponentData(
    public val name: String,
    public val properties: Map<String, PropertyValue> = emptyMap(),
) {
    init {
        require(name.isNotBlank()) { "component name must not be blank" }
    }

    public fun withProperty(
        property: String,
        value: PropertyValue,
    ): ComponentData = copy(properties = properties + (property to value))

    public fun withoutProperty(property: String): ComponentData = copy(properties = properties - property)
}

/**
 * One node in a prefab/scene document. [id] is stable inside the document
 * (overrides address nodes by id path, so renaming never breaks them).
 */
public data class PrefabNodeData(
    public val id: String,
    public val name: String,
    public val transform: Transform = Transform.IDENTITY,
    public val components: List<ComponentData> = emptyList(),
    public val children: List<PrefabNodeData> = emptyList(),
    /** When set, this node instantiates another prefab (nested prefab). */
    public val nestedPrefabId: String? = null,
) {
    init {
        require(id.isNotBlank()) { "node id must not be blank" }
        require(name.isNotBlank()) { "node name must not be blank" }
    }

    public fun component(name: String): ComponentData? = components.firstOrNull { it.name == name }

    public fun walk(visitor: (PrefabNodeData, List<String>) -> Unit) {
        fun recurse(
            node: PrefabNodeData,
            path: List<String>,
        ) {
            visitor(node, path)
            for (child in node.children) {
                recurse(child, path + child.id)
            }
        }
        recurse(this, listOf(id))
    }

    public fun findByPath(path: List<String>): PrefabNodeData? {
        if (path.isEmpty() || path.first() != id) return null
        var current = this
        for (segment in path.drop(1)) {
            current = current.children.firstOrNull { it.id == segment } ?: return null
        }
        return current
    }

    public fun nodeCount(): Int {
        var count = 0
        walk { _, _ -> count++ }
        return count
    }

    /** Returns a copy with the node at [path] transformed by [edit]. */
    public fun editedAt(
        path: List<String>,
        edit: (PrefabNodeData) -> PrefabNodeData,
    ): PrefabNodeData {
        if (path.size == 1) {
            require(path.first() == id) { "path does not start at this node" }
            return edit(this)
        }
        require(path.first() == id) { "path does not start at this node" }
        val nextId = path[1]
        return copy(
            children =
                children.map { child ->
                    if (child.id == nextId) child.editedAt(path.drop(1).let { listOf(child.id) + it.drop(1) }, edit) else child
                },
        )
    }
}

/** One overridden property, addressed by node id path + component + property. */
public data class PropertyOverride(
    public val nodePath: List<String>,
    public val component: String,
    public val property: String,
    public val value: PropertyValue,
) {
    public fun address(): String = nodePath.joinToString("/") + ":" + component + "." + property
}

public data class PrefabAsset(
    public val id: String,
    public val name: String,
    public val root: PrefabNodeData,
    /** Variant-of: when set, [root] is ignored and [overrides] apply over the base. */
    public val baseId: String? = null,
    public val overrides: List<PropertyOverride> = emptyList(),
    /** Nodes added by a variant/instance, parented by id path. */
    public val addedNodes: List<Pair<List<String>, PrefabNodeData>> = emptyList(),
    /** Node id paths removed by a variant/instance. */
    public val removedPaths: List<List<String>> = emptyList(),
) {
    init {
        require(id.isNotBlank() && name.isNotBlank()) { "prefab id and name must not be blank" }
        require(baseId != id) { "prefab cannot be its own base" }
    }

    public val isVariant: Boolean get() = baseId != null
}

/** Registry of prefab assets with variant resolution and instantiation. */
public class PrefabRegistry(
    assets: List<PrefabAsset> = emptyList(),
) {
    private val byId = LinkedHashMap<String, PrefabAsset>()

    init {
        for (asset in assets) {
            register(asset)
        }
    }

    public fun register(asset: PrefabAsset) {
        require(asset.id !in byId) { "duplicate prefab id '${asset.id}'" }
        byId[asset.id] = asset
    }

    public fun asset(id: String): PrefabAsset? = byId[id]

    public fun ids(): List<String> = byId.keys.sorted()

    /** Variant chain from root base to [id], e.g. [base, variant, subVariant]. */
    public fun variantChain(id: String): List<PrefabAsset> {
        val chain = mutableListOf<PrefabAsset>()
        val seen = mutableSetOf<String>()
        var current: PrefabAsset? = byId[id] ?: throw IllegalArgumentException("unknown prefab '$id'")
        while (current != null) {
            require(seen.add(current.id)) { "prefab variant cycle involving '${current.id}'" }
            chain.add(current)
            current =
                current.baseId?.let { baseId ->
                    byId[baseId] ?: throw IllegalArgumentException("prefab '${current?.id}' has unknown base '$baseId'")
                }
        }
        return chain.asReversed()
    }

    /**
     * Effective node tree for [id] with variant overrides applied, plus
     * optional [instanceOverrides] on top. Nested prefabs are NOT expanded
     * here (see [instantiate]); the tree keeps their references.
     */
    public fun resolve(
        id: String,
        instanceOverrides: List<PropertyOverride> = emptyList(),
        instanceAdded: List<Pair<List<String>, PrefabNodeData>> = emptyList(),
        instanceRemoved: List<List<String>> = emptyList(),
    ): PrefabNodeData {
        val chain = variantChain(id)
        var tree = chain.first().root
        for (asset in chain.drop(1)) {
            tree = applyEdits(tree, asset.overrides, asset.addedNodes, asset.removedPaths)
        }
        tree = applyEdits(tree, instanceOverrides, instanceAdded, instanceRemoved)
        return tree
    }

    private fun applyEdits(
        tree: PrefabNodeData,
        overrides: List<PropertyOverride>,
        added: List<Pair<List<String>, PrefabNodeData>>,
        removed: List<List<String>>,
    ): PrefabNodeData {
        var result = tree
        for (override in overrides) {
            val target =
                result.findByPath(override.nodePath)
                    ?: throw IllegalArgumentException("override targets missing node ${override.address()}")
            val component =
                target.component(override.component)
                    ?: throw IllegalArgumentException("override targets missing component ${override.address()}")
            result =
                result.editedAt(override.nodePath) { node ->
                    node.copy(
                        components =
                            node.components.map {
                                if (it.name == component.name) it.withProperty(override.property, override.value) else it
                            },
                    )
                }
        }
        for ((parentPath, node) in added) {
            require(result.findByPath(parentPath) != null) { "added node parent missing: $parentPath" }
            result =
                result.editedAt(parentPath) { parent ->
                    parent.copy(children = parent.children + node)
                }
        }
        for (path in removed) {
            require(path.size > 1) { "cannot remove the prefab root" }
            val parentPath = path.dropLast(1)
            result =
                result.editedAt(parentPath) { parent ->
                    parent.copy(children = parent.children.filter { it.id != path.last() })
                }
        }
        return result
    }

    /**
     * Overrides that turn [base] tree into [edited] tree (property-level
     * diff). Added/removed nodes are reported separately by structure, so
     * this covers the common inspector case: tweaked values.
     */
    public fun extractOverrides(
        base: PrefabNodeData,
        edited: PrefabNodeData,
    ): List<PropertyOverride> {
        val result = mutableListOf<PropertyOverride>()

        fun recurse(
            baseNode: PrefabNodeData,
            editedNode: PrefabNodeData,
            path: List<String>,
        ) {
            for (editedComponent in editedNode.components) {
                val baseComponent = baseNode.component(editedComponent.name) ?: continue
                for ((property, value) in editedComponent.properties) {
                    if (baseComponent.properties[property] != value) {
                        result.add(PropertyOverride(path, editedComponent.name, property, value))
                    }
                }
            }
            for (editedChild in editedNode.children) {
                val baseChild = baseNode.children.firstOrNull { it.id == editedChild.id } ?: continue
                recurse(baseChild, editedChild, path + editedChild.id)
            }
        }
        recurse(base, edited, listOf(base.id))
        return result.sortedBy { it.address() }
    }

    /** Bakes overrides into a new base asset (apply-to-prefab in the inspector). */
    public fun applyOverridesToPrefab(
        id: String,
        overrides: List<PropertyOverride>,
    ): PrefabAsset {
        val asset = byId[id] ?: throw IllegalArgumentException("unknown prefab '$id'")
        val resolved = resolve(id, instanceOverrides = overrides)
        return asset.copy(root = resolved, baseId = null, overrides = emptyList(), addedNodes = emptyList(), removedPaths = emptyList())
    }

    /** Validation problems across the whole registry (missing bases, cycles, bad overrides). */
    public fun validate(): List<String> {
        val problems = mutableListOf<String>()
        for (asset in byId.values) {
            try {
                val tree = resolve(asset.id)
                val ids = mutableSetOf<String>()
                tree.walk { node, _ ->
                    if (!ids.add(node.id)) problems.add("prefab '${asset.id}': duplicate node id '${node.id}'")
                    val nested = node.nestedPrefabId
                    if (nested != null && nested !in byId) {
                        problems.add("prefab '${asset.id}': node '${node.id}' nests unknown prefab '$nested'")
                    }
                }
            } catch (e: IllegalArgumentException) {
                problems.add("prefab '${asset.id}': ${e.message}")
            }
        }
        return problems
    }

    /**
     * Expands [id] into live scene nodes, expanding nested prefabs and
     * composing transforms. Component data stays in the document model;
     * the ECS lane attaches real components from the same data.
     */
    public fun instantiate(
        id: String,
        instanceOverrides: List<PropertyOverride> = emptyList(),
        nameOverride: String? = null,
    ): SceneNode {
        val tree = resolve(id, instanceOverrides)
        return expand(tree, mutableSetOf(id), nameOverride)
    }

    private fun expand(
        node: PrefabNodeData,
        expanding: MutableSet<String>,
        nameOverride: String?,
    ): SceneNode {
        val nestedId = node.nestedPrefabId
        if (nestedId != null) {
            require(expanding.add(nestedId)) { "nested prefab cycle involving '$nestedId'" }
            val nestedTree = resolve(nestedId)
            val expanded = expand(nestedTree, expanding, nameOverride ?: node.name)
            expanding.remove(nestedId)
            val composed =
                SceneNode(
                    name = expanded.name,
                    localTransform = node.transform.compose(expanded.localTransform),
                )
            for (child in expanded.children) {
                expanded.removeChild(child)
                composed.addChild(child)
            }
            for (child in node.children) {
                composed.addChild(expand(child, expanding, null))
            }
            return composed
        }
        val sceneNode = SceneNode(name = nameOverride ?: node.name, localTransform = node.transform)
        for (child in node.children) {
            sceneNode.addChild(expand(child, expanding, null))
        }
        return sceneNode
    }
}

/** Text codec for prefab assets (deterministic, diff-friendly). */
public object PrefabCodec {
    public fun encode(asset: PrefabAsset): String {
        val out = StringBuilder()
        out.append("ma3d-prefab 1\n")
        out
            .append("prefab ")
            .append(asset.id)
            .append(' ')
            .append(PropertyValue.escape(asset.name))
        if (asset.baseId != null) out.append(" base ").append(asset.baseId)
        out.append('\n')
        encodeNode(asset.root, depth = 0, out = out)
        for (override in asset.overrides.sortedBy { it.address() }) {
            out
                .append("override ")
                .append(override.nodePath.joinToString("/"))
                .append(' ')
                .append(override.component)
                .append('.')
                .append(override.property)
                .append(' ')
                .append(override.value.encode())
                .append('\n')
        }
        for (path in asset.removedPaths) {
            out.append("removed ").append(path.joinToString("/")).append('\n')
        }
        out.append("end\n")
        return out.toString()
    }

    private fun encodeNode(
        node: PrefabNodeData,
        depth: Int,
        out: StringBuilder,
    ) {
        val t = node.transform
        out
            .append("node ")
            .append(depth)
            .append(' ')
            .append(node.id)
            .append(' ')
            .append(PropertyValue.escape(node.name))
        if (node.nestedPrefabId != null) out.append(" nested ").append(node.nestedPrefabId)
        out
            .append(" pos ")
            .append(t.position.x)
            .append(' ')
            .append(t.position.y)
            .append(' ')
            .append(t.position.z)
        out
            .append(" rot ")
            .append(t.rotation.x)
            .append(' ')
            .append(t.rotation.y)
            .append(' ')
            .append(t.rotation.z)
            .append(' ')
            .append(t.rotation.w)
        out
            .append(" scale ")
            .append(t.scale.x)
            .append(' ')
            .append(t.scale.y)
            .append(' ')
            .append(t.scale.z)
        out.append('\n')
        for (component in node.components) {
            out
                .append("component ")
                .append(depth)
                .append(' ')
                .append(component.name)
            for ((property, value) in component.properties.entries.sortedBy { it.key }) {
                out
                    .append(' ')
                    .append(property)
                    .append('=')
                    .append(value.encode())
            }
            out.append('\n')
        }
        for (child in node.children) {
            encodeNode(child, depth + 1, out)
        }
    }

    public fun decode(text: String): PrefabAsset {
        var prefabId: String? = null
        var prefabName: String? = null
        var baseId: String? = null
        val overrides = mutableListOf<PropertyOverride>()
        val removed = mutableListOf<List<String>>()
        val nodeStack = mutableListOf<MutableNode>()
        var root: MutableNode? = null
        var sawHeader = false
        var sawEnd = false
        for ((index, raw) in text.split('\n').withIndex()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val lineNumber = index + 1
            val parts = line.split(' ')
            when (parts[0]) {
                "ma3d-prefab" -> {
                    require(parts.getOrNull(1) == "1") { "line $lineNumber: unsupported prefab version" }
                    sawHeader = true
                }
                "prefab" -> {
                    prefabId = parts[1]
                    prefabName = PropertyValue.unescape(parts[2])
                    if (parts.size > 4 && parts[3] == "base") baseId = parts[4]
                }
                "node" -> {
                    val parsed = parseNodeLine(parts, lineNumber)
                    while (nodeStack.size > parsed.depth) {
                        nodeStack.removeAt(nodeStack.lastIndex)
                    }
                    if (parsed.depth == 0) {
                        root = parsed.node
                    } else {
                        val parent =
                            nodeStack.lastOrNull()
                                ?: throw IllegalArgumentException("line $lineNumber: node without parent")
                        parent.children.add(parsed.node)
                    }
                    nodeStack.add(parsed.node)
                }
                "component" -> {
                    val owner =
                        nodeStack.lastOrNull()
                            ?: throw IllegalArgumentException("line $lineNumber: component without node")
                    val properties = LinkedHashMap<String, PropertyValue>()
                    for (assignment in parts.drop(3)) {
                        val eq = assignment.indexOf('=')
                        require(eq > 0) { "line $lineNumber: malformed property '$assignment'" }
                        properties[assignment.substring(0, eq)] =
                            PropertyValue.decode(assignment.substring(eq + 1))
                    }
                    owner.components.add(ComponentData(parts[2], properties))
                }
                "override" -> {
                    val path = parts[1].split('/')
                    val dot = parts[2].lastIndexOf('.')
                    require(dot > 0) { "line $lineNumber: malformed override target" }
                    overrides.add(
                        PropertyOverride(
                            nodePath = path,
                            component = parts[2].substring(0, dot),
                            property = parts[2].substring(dot + 1),
                            value = PropertyValue.decode(parts[3]),
                        ),
                    )
                }
                "removed" -> removed.add(parts[1].split('/'))
                "end" -> sawEnd = true
                else -> throw IllegalArgumentException("line $lineNumber: unknown directive '${parts[0]}'")
            }
        }
        require(sawHeader && sawEnd) { "prefab file needs header and 'end'" }
        val id = prefabId ?: throw IllegalArgumentException("prefab file missing 'prefab' line")
        val name = prefabName ?: id
        val rootNode = root?.freeze() ?: throw IllegalArgumentException("prefab file missing root node")
        return PrefabAsset(id, name, rootNode, baseId, overrides, removedPaths = removed)
    }

    private class MutableNode(
        val id: String,
        val name: String,
        val transform: Transform,
        val nestedPrefabId: String?,
    ) {
        val components = mutableListOf<ComponentData>()
        val children = mutableListOf<MutableNode>()

        fun freeze(): PrefabNodeData =
            PrefabNodeData(id, name, transform, components.toList(), children.map { it.freeze() }, nestedPrefabId)
    }

    private class ParsedNodeLine(
        val depth: Int,
        val node: MutableNode,
    )

    private fun parseNodeLine(
        parts: List<String>,
        lineNumber: Int,
    ): ParsedNodeLine {
        // node <depth> <id> <name> [nested <prefabId>] pos x y z rot x y z w scale x y z
        var cursor = 1
        val depth = parts[cursor++].toInt()
        val id = parts[cursor++]
        val name = PropertyValue.unescape(parts[cursor++])
        var nested: String? = null
        if (parts.getOrNull(cursor) == "nested") {
            nested = parts[cursor + 1]
            cursor += 2
        }

        fun expect(keyword: String) {
            require(parts.getOrNull(cursor) == keyword) { "line $lineNumber: expected '$keyword'" }
            cursor++
        }

        fun float(): Float = parts[cursor++].toFloat()
        expect("pos")
        val position = Vec3(float(), float(), float())
        expect("rot")
        val rotation = Quat(float(), float(), float(), float())
        expect("scale")
        val scale = Vec3(float(), float(), float())
        return ParsedNodeLine(depth, MutableNode(id, name, Transform(position, rotation, scale), nested))
    }
}

/** A scene document: authored nodes plus prefab instances with overrides. */
public data class SceneDocument(
    public val name: String,
    public val nodes: List<PrefabNodeData> = emptyList(),
    public val prefabInstances: List<PrefabInstanceData> = emptyList(),
)

public data class PrefabInstanceData(
    public val instanceId: String,
    public val prefabId: String,
    public val name: String,
    public val transform: Transform = Transform.IDENTITY,
    public val overrides: List<PropertyOverride> = emptyList(),
)

/** Builds a live [Scene] from a document + registry (Studio play/export path). */
public object SceneDocumentInstantiator {
    public fun instantiate(
        document: SceneDocument,
        registry: PrefabRegistry,
    ): Scene {
        val scene = Scene(document.name)
        for (node in document.nodes) {
            scene.root.addChild(expandPlain(node, registry))
        }
        for (instance in document.prefabInstances) {
            val expanded = registry.instantiate(instance.prefabId, instance.overrides, instance.name)
            val placed =
                SceneNode(
                    name = expanded.name,
                    localTransform = instance.transform.compose(expanded.localTransform),
                )
            for (child in expanded.children) {
                expanded.removeChild(child)
                placed.addChild(child)
            }
            scene.root.addChild(placed)
        }
        return scene
    }

    private fun expandPlain(
        node: PrefabNodeData,
        registry: PrefabRegistry,
    ): SceneNode {
        val nestedId = node.nestedPrefabId
        if (nestedId != null) {
            val expanded = registry.instantiate(nestedId, nameOverride = node.name)
            val placed = SceneNode(expanded.name, node.transform.compose(expanded.localTransform))
            for (child in expanded.children) {
                expanded.removeChild(child)
                placed.addChild(child)
            }
            for (child in node.children) {
                placed.addChild(expandPlain(child, registry))
            }
            return placed
        }
        val sceneNode = SceneNode(node.name, node.transform)
        for (child in node.children) {
            sceneNode.addChild(expandPlain(child, registry))
        }
        return sceneNode
    }

    /** Document problems: duplicate sibling names, unknown prefabs, bad overrides. */
    public fun validate(
        document: SceneDocument,
        registry: PrefabRegistry,
    ): List<String> {
        val problems = mutableListOf<String>()
        val names = mutableSetOf<String>()
        for (node in document.nodes) {
            if (!names.add(node.name)) problems.add("duplicate top-level node name '${node.name}'")
        }
        for (instance in document.prefabInstances) {
            if (!names.add(instance.name)) problems.add("duplicate top-level node name '${instance.name}'")
            if (registry.asset(instance.prefabId) == null) {
                problems.add("instance '${instance.instanceId}' references unknown prefab '${instance.prefabId}'")
            } else {
                try {
                    registry.resolve(instance.prefabId, instance.overrides)
                } catch (e: IllegalArgumentException) {
                    problems.add("instance '${instance.instanceId}': ${e.message}")
                }
            }
        }
        return problems
    }
}
