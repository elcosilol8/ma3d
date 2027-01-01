package dev.ma3d.editor

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3

/**
 * Scene authoring DSL: the same [SceneDocument] Studio edits, written as
 * Rotlang-flavored text a human can diff in git.
 *
 * ```
 * scene("Nivel 1") {
 *     node("Player") {
 *         position(0.0, 1.0, 0.0)
 *         component("Health") {
 *             hp = 100
 *             regen = 0.5
 *         }
 *         node("Arm") {
 *             position(0.5, 1.4, 0.0)
 *         }
 *     }
 *     prefab("enemy_basic", name = "Enemy1") {
 *         position(5.0, 0.0, 0.0)
 *         override("root/Health.hp", 50)
 *     }
 * }
 * ```
 * [SceneDslEmitter] writes it deterministically; [SceneDslParser] reads the
 * emitted subset back into an identical document (round trip). The Kotlin
 * builder below produces the same document from code, mirroring how the
 * Rotlang DSL will feel (trailing lambdas, receivers).
 */

public class SceneNodeBuilder(
    private val id: String,
    private val name: String,
) {
    private var position: Vec3 = Vec3.ZERO
    private var rotation: Quat = Quat.IDENTITY
    private var scale: Vec3 = Vec3.ONE
    private val components = mutableListOf<ComponentData>()
    private val children = mutableListOf<PrefabNodeData>()
    private var nestedPrefabId: String? = null
    private var childCounter: Int = 0

    public fun position(
        x: Float,
        y: Float,
        z: Float,
    ) {
        position = Vec3(x, y, z)
    }

    public fun rotation(
        x: Float,
        y: Float,
        z: Float,
        w: Float,
    ) {
        rotation = Quat(x, y, z, w).normalized()
    }

    public fun scale(
        x: Float,
        y: Float,
        z: Float,
    ) {
        scale = Vec3(x, y, z)
    }

    public fun uniformScale(value: Float) {
        scale = Vec3(value, value, value)
    }

    public fun nestedPrefab(prefabId: String) {
        nestedPrefabId = prefabId
    }

    public fun component(
        name: String,
        block: ComponentBuilder.() -> Unit,
    ) {
        val builder = ComponentBuilder(name)
        builder.block()
        components.add(builder.build())
    }

    public fun node(
        name: String,
        block: SceneNodeBuilder.() -> Unit = {},
    ) {
        childCounter++
        val child = SceneNodeBuilder(id + "_" + childCounter, name)
        child.block()
        children.add(child.build())
    }

    public fun build(): PrefabNodeData =
        PrefabNodeData(
            id = id,
            name = name,
            transform = Transform(position, rotation, scale),
            components = components.toList(),
            children = children.toList(),
            nestedPrefabId = nestedPrefabId,
        )
}

public class ComponentBuilder(
    private val name: String,
) {
    private val properties = LinkedHashMap<String, PropertyValue>()

    public infix fun String.to(value: Boolean) {
        properties[this] = PropertyValue.BoolValue(value)
    }

    public infix fun String.to(value: Int) {
        properties[this] = PropertyValue.IntValue(value.toLong())
    }

    public infix fun String.to(value: Double) {
        properties[this] = PropertyValue.FloatValue(value)
    }

    public infix fun String.to(value: String) {
        properties[this] = PropertyValue.StringValue(value)
    }

    public fun vec3(
        property: String,
        x: Float,
        y: Float,
        z: Float,
    ) {
        properties[property] = PropertyValue.Vec3Value(x, y, z)
    }

    public fun color(
        property: String,
        rgb: Int,
    ) {
        properties[property] = PropertyValue.ColorValue(rgb)
    }

    public fun asset(
        property: String,
        path: String,
    ) {
        properties[property] = PropertyValue.AssetRefValue(path)
    }

    public fun enum(
        property: String,
        entry: String,
    ) {
        properties[property] = PropertyValue.EnumValue(entry)
    }

    public fun build(): ComponentData = ComponentData(name, properties.toMap())
}

public class PrefabInstanceBuilder(
    private val instanceId: String,
    private val prefabId: String,
    private val name: String,
) {
    private var position: Vec3 = Vec3.ZERO
    private var rotation: Quat = Quat.IDENTITY
    private var scale: Vec3 = Vec3.ONE
    private val overrides = mutableListOf<PropertyOverride>()

    public fun position(
        x: Float,
        y: Float,
        z: Float,
    ) {
        position = Vec3(x, y, z)
    }

    public fun rotation(
        x: Float,
        y: Float,
        z: Float,
        w: Float,
    ) {
        rotation = Quat(x, y, z, w).normalized()
    }

    public fun scale(
        x: Float,
        y: Float,
        z: Float,
    ) {
        scale = Vec3(x, y, z)
    }

    /** Override addressed as "nodePath/Component.property", e.g. "root/Health.hp". */
    public fun override(
        address: String,
        value: PropertyValue,
    ) {
        overrides.add(parseOverrideAddress(address, value))
    }

    public fun override(
        address: String,
        value: Int,
    ) {
        override(address, PropertyValue.IntValue(value.toLong()))
    }

    public fun override(
        address: String,
        value: Double,
    ) {
        override(address, PropertyValue.FloatValue(value))
    }

    public fun override(
        address: String,
        value: String,
    ) {
        override(address, PropertyValue.StringValue(value))
    }

    public fun override(
        address: String,
        value: Boolean,
    ) {
        override(address, PropertyValue.BoolValue(value))
    }

    public fun build(): PrefabInstanceData =
        PrefabInstanceData(instanceId, prefabId, name, Transform(position, rotation, scale), overrides.toList())

    public companion object {
        public fun parseOverrideAddress(
            address: String,
            value: PropertyValue,
        ): PropertyOverride {
            val slash = address.lastIndexOf('/')
            val dot = address.lastIndexOf('.')
            require(slash > 0 && dot > slash) {
                "override address must be 'nodePath/Component.property', was '$address'"
            }
            val nodePath = address.substring(0, slash).split('/')
            val component = address.substring(slash + 1, dot)
            val property = address.substring(dot + 1)
            return PropertyOverride(nodePath, component, property, value)
        }

        public fun formatOverrideAddress(override: PropertyOverride): String =
            override.nodePath.joinToString("/") + "/" + override.component + "." + override.property
    }
}

public class SceneDocumentBuilder(
    private val name: String,
) {
    private val nodes = mutableListOf<PrefabNodeData>()
    private val instances = mutableListOf<PrefabInstanceData>()
    private var nodeCounter: Int = 0
    private var instanceCounter: Int = 0

    public fun node(
        name: String,
        block: SceneNodeBuilder.() -> Unit = {},
    ) {
        nodeCounter++
        val builder = SceneNodeBuilder("n$nodeCounter", name)
        builder.block()
        nodes.add(builder.build())
    }

    public fun prefab(
        prefabId: String,
        name: String,
        block: PrefabInstanceBuilder.() -> Unit = {},
    ) {
        instanceCounter++
        val builder = PrefabInstanceBuilder("i$instanceCounter", prefabId, name)
        builder.block()
        instances.add(builder.build())
    }

    public fun build(): SceneDocument = SceneDocument(name, nodes.toList(), instances.toList())
}

/** Entry point mirroring the Rotlang scene DSL. */
public fun sceneDocument(
    name: String,
    block: SceneDocumentBuilder.() -> Unit,
): SceneDocument {
    val builder = SceneDocumentBuilder(name)
    builder.block()
    return builder.build()
}

/** Deterministic Rotlang-DSL text for a scene document. */
public object SceneDslEmitter {
    public fun emit(document: SceneDocument): String {
        val out = StringBuilder()
        out.append("scene(").append(quote(document.name)).append(") {\n")
        for (node in document.nodes) {
            emitNode(node, indent = 1, out = out)
        }
        for (instance in document.prefabInstances) {
            emitInstance(instance, indent = 1, out = out)
        }
        out.append("}\n")
        return out.toString()
    }

    private fun emitNode(
        node: PrefabNodeData,
        indent: Int,
        out: StringBuilder,
    ) {
        val pad = "    ".repeat(indent)
        out
            .append(pad)
            .append("node(")
            .append(quote(node.name))
            .append(") { // id=")
            .append(node.id)
            .append('\n')
        emitTransform(node.transform, indent + 1, out)
        if (node.nestedPrefabId != null) {
            out
                .append("    ".repeat(indent + 1))
                .append("nestedPrefab(")
                .append(quote(node.nestedPrefabId))
                .append(")\n")
        }
        for (component in node.components) {
            val componentPad = "    ".repeat(indent + 1)
            out
                .append(componentPad)
                .append("component(")
                .append(quote(component.name))
                .append(") {\n")
            for ((property, value) in component.properties.entries.sortedBy { it.key }) {
                out
                    .append("    ".repeat(indent + 2))
                    .append(property)
                    .append(" = ")
                    .append(valueLiteral(value))
                    .append('\n')
            }
            out.append(componentPad).append("}\n")
        }
        for (child in node.children) {
            emitNode(child, indent + 1, out)
        }
        out.append(pad).append("}\n")
    }

    private fun emitInstance(
        instance: PrefabInstanceData,
        indent: Int,
        out: StringBuilder,
    ) {
        val pad = "    ".repeat(indent)
        out
            .append(pad)
            .append("prefab(")
            .append(quote(instance.prefabId))
            .append(", name = ")
            .append(quote(instance.name))
            .append(") { // id=")
            .append(instance.instanceId)
            .append('\n')
        emitTransform(instance.transform, indent + 1, out)
        for (override in instance.overrides.sortedBy { it.address() }) {
            out
                .append("    ".repeat(indent + 1))
                .append("override(")
                .append(quote(PrefabInstanceBuilder.formatOverrideAddress(override)))
                .append(", ")
                .append(valueLiteral(override.value))
                .append(")\n")
        }
        out.append(pad).append("}\n")
    }

    private fun emitTransform(
        transform: Transform,
        indent: Int,
        out: StringBuilder,
    ) {
        val pad = "    ".repeat(indent)
        if (transform.position != Vec3.ZERO) {
            out
                .append(pad)
                .append("position(")
                .append(transform.position.x)
                .append(", ")
                .append(transform.position.y)
                .append(", ")
                .append(transform.position.z)
                .append(")\n")
        }
        if (transform.rotation != Quat.IDENTITY) {
            out
                .append(pad)
                .append("rotation(")
                .append(transform.rotation.x)
                .append(", ")
                .append(transform.rotation.y)
                .append(", ")
                .append(transform.rotation.z)
                .append(", ")
                .append(transform.rotation.w)
                .append(")\n")
        }
        if (transform.scale != Vec3.ONE) {
            out
                .append(pad)
                .append("scale(")
                .append(transform.scale.x)
                .append(", ")
                .append(transform.scale.y)
                .append(", ")
                .append(transform.scale.z)
                .append(")\n")
        }
    }

    internal fun valueLiteral(value: PropertyValue): String =
        when (value) {
            is PropertyValue.BoolValue -> value.value.toString()
            is PropertyValue.IntValue -> value.value.toString()
            is PropertyValue.FloatValue -> floatLiteral(value.value)
            is PropertyValue.StringValue -> quote(value.value)
            is PropertyValue.Vec3Value -> "vec3(${value.x}, ${value.y}, ${value.z})"
            is PropertyValue.ColorValue -> "color(0x" + value.rgb.toString(16).padStart(6, '0') + ")"
            is PropertyValue.AssetRefValue -> "asset(" + quote(value.path) + ")"
            is PropertyValue.EnumValue -> "enum(" + quote(value.entry) + ")"
        }

    private fun floatLiteral(value: Double): String {
        val text = value.toString()
        return if (text.contains('.') || text.contains('E') || text.contains('e')) text else "$text.0"
    }

    internal fun quote(raw: String): String {
        val out = StringBuilder("\"")
        for (char in raw) {
            when (char) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\t' -> out.append("\\t")
                '$' -> out.append("\\$")
                else -> out.append(char)
            }
        }
        return out.append('"').toString()
    }
}

/** Parse failure with 1-based line number. */
public class SceneDslParseException(
    public val line: Int,
    message: String,
) : IllegalArgumentException("line $line: $message")

/**
 * Parser for the emitted scene DSL subset. Inverse of [SceneDslEmitter]:
 * `parse(emit(document)) == document` for documents whose ids follow the
 * emitted `// id=` comments (the emitter always writes them).
 */
public object SceneDslParser {
    public fun parse(text: String): SceneDocument {
        val session = Session()
        session.run(text)
        return session.document()
    }

    private class Session {
        private var sceneName: String? = null
        private val topNodes = mutableListOf<PrefabNodeData>()
        private val instances = mutableListOf<PrefabInstanceData>()

        private sealed interface Frame

        private class NodeFrame(
            val id: String,
            val name: String,
        ) : Frame {
            var position: Vec3 = Vec3.ZERO
            var rotation: Quat = Quat.IDENTITY
            var scale: Vec3 = Vec3.ONE
            var nestedPrefabId: String? = null
            val components = mutableListOf<ComponentData>()
            val children = mutableListOf<PrefabNodeData>()

            fun freeze(): PrefabNodeData =
                PrefabNodeData(id, name, Transform(position, rotation, scale), components, children, nestedPrefabId)
        }

        private class ComponentFrame(
            val name: String,
        ) : Frame {
            val properties = LinkedHashMap<String, PropertyValue>()
        }

        private class InstanceFrame(
            val instanceId: String,
            val prefabId: String,
            val name: String,
        ) : Frame {
            var position: Vec3 = Vec3.ZERO
            var rotation: Quat = Quat.IDENTITY
            var scale: Vec3 = Vec3.ONE
            val overrides = mutableListOf<PropertyOverride>()

            fun freeze(): PrefabInstanceData =
                PrefabInstanceData(instanceId, prefabId, name, Transform(position, rotation, scale), overrides)
        }

        private object SceneFrame : Frame

        private val stack = ArrayDeque<Frame>()

        fun document(): SceneDocument {
            val name = sceneName ?: throw SceneDslParseException(1, "missing scene(...) block")
            return SceneDocument(name, topNodes.toList(), instances.toList())
        }

        fun run(text: String) {
            for ((index, raw) in text.split('\n').withIndex()) {
                val lineNumber = index + 1
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("//")) continue
                parseLine(line, lineNumber)
            }
            if (stack.isNotEmpty()) {
                throw SceneDslParseException(text.split('\n').size, "unclosed block")
            }
        }

        private fun parseLine(
            line: String,
            lineNumber: Int,
        ) {
            when {
                line.startsWith("scene(") -> {
                    if (sceneName != null) throw SceneDslParseException(lineNumber, "duplicate scene block")
                    sceneName = parseStringArg(line, "scene", lineNumber)
                    stack.addLast(SceneFrame)
                }
                line.startsWith("node(") -> {
                    val name = parseStringArg(line, "node", lineNumber)
                    val id = parseIdComment(line) ?: "n" + (topNodes.size + stack.size + 1)
                    stack.addLast(NodeFrame(id, name))
                }
                line.startsWith("prefab(") -> {
                    val args = splitArgs(innerArgs(line, "prefab", lineNumber))
                    if (args.size != 2) throw SceneDslParseException(lineNumber, "prefab needs id and name")
                    val prefabId = parseStringLiteral(args[0].trim(), lineNumber)
                    val namePart = args[1].trim().removePrefix("name =").trim()
                    val name = parseStringLiteral(namePart, lineNumber)
                    val id = parseIdComment(line) ?: "i" + (instances.size + 1)
                    stack.addLast(InstanceFrame(id, prefabId, name))
                }
                line.startsWith("component(") -> {
                    val name = parseStringArg(line, "component", lineNumber)
                    stack.addLast(ComponentFrame(name))
                }
                line == "}" -> closeFrame(lineNumber)
                line.startsWith("position(") -> applyTransform(line, lineNumber, TransformPart.POSITION)
                line.startsWith("rotation(") -> applyTransform(line, lineNumber, TransformPart.ROTATION)
                line.startsWith("scale(") -> applyTransform(line, lineNumber, TransformPart.SCALE)
                line.startsWith("nestedPrefab(") -> {
                    val frame =
                        stack.lastOrNull() as? NodeFrame
                            ?: throw SceneDslParseException(lineNumber, "nestedPrefab outside node")
                    frame.nestedPrefabId = parseStringArg(line, "nestedPrefab", lineNumber)
                }
                line.startsWith("override(") -> {
                    val frame =
                        stack.lastOrNull() as? InstanceFrame
                            ?: throw SceneDslParseException(lineNumber, "override outside prefab instance")
                    val args = splitArgs(innerArgs(line, "override", lineNumber))
                    if (args.size != 2) throw SceneDslParseException(lineNumber, "override needs address and value")
                    val address = parseStringLiteral(args[0].trim(), lineNumber)
                    val value = parseValueLiteral(args[1].trim(), lineNumber)
                    frame.overrides.add(PrefabInstanceBuilder.parseOverrideAddress(address, value))
                }
                line.contains(" = ") -> {
                    val frame =
                        stack.lastOrNull() as? ComponentFrame
                            ?: throw SceneDslParseException(lineNumber, "property assignment outside component")
                    val property = line.substringBefore(" = ").trim()
                    val value = parseValueLiteral(line.substringAfter(" = ").trim(), lineNumber)
                    frame.properties[property] = value
                }
                else -> throw SceneDslParseException(lineNumber, "not in the scene DSL subset: '$line'")
            }
        }

        private enum class TransformPart { POSITION, ROTATION, SCALE }

        private fun applyTransform(
            line: String,
            lineNumber: Int,
            part: TransformPart,
        ) {
            val keyword =
                when (part) {
                    TransformPart.POSITION -> "position"
                    TransformPart.ROTATION -> "rotation"
                    TransformPart.SCALE -> "scale"
                }
            val numbers = splitArgs(innerArgs(line, keyword, lineNumber)).map { it.trim().toFloat() }
            when (val frame = stack.lastOrNull()) {
                is NodeFrame ->
                    when (part) {
                        TransformPart.POSITION -> frame.position = Vec3(numbers[0], numbers[1], numbers[2])
                        TransformPart.ROTATION -> frame.rotation = Quat(numbers[0], numbers[1], numbers[2], numbers[3])
                        TransformPart.SCALE -> frame.scale = Vec3(numbers[0], numbers[1], numbers[2])
                    }
                is InstanceFrame ->
                    when (part) {
                        TransformPart.POSITION -> frame.position = Vec3(numbers[0], numbers[1], numbers[2])
                        TransformPart.ROTATION -> frame.rotation = Quat(numbers[0], numbers[1], numbers[2], numbers[3])
                        TransformPart.SCALE -> frame.scale = Vec3(numbers[0], numbers[1], numbers[2])
                    }
                else -> throw SceneDslParseException(lineNumber, "$keyword outside node/prefab")
            }
        }

        private fun closeFrame(lineNumber: Int) {
            val frame =
                stack.removeLastOrNull()
                    ?: throw SceneDslParseException(lineNumber, "unexpected '}'")
            when (frame) {
                is SceneFrame -> Unit
                is ComponentFrame -> {
                    val parent =
                        stack.lastOrNull() as? NodeFrame
                            ?: throw SceneDslParseException(lineNumber, "component outside node")
                    parent.components.add(ComponentData(frame.name, frame.properties.toMap()))
                }
                is NodeFrame -> {
                    val frozen = frame.freeze()
                    when (val parent = stack.lastOrNull()) {
                        is NodeFrame -> parent.children.add(frozen)
                        is SceneFrame -> topNodes.add(frozen)
                        else -> throw SceneDslParseException(lineNumber, "node in unexpected place")
                    }
                }
                is InstanceFrame -> instances.add(frame.freeze())
            }
        }

        private fun parseIdComment(line: String): String? {
            val marker = "// id="
            val index = line.indexOf(marker)
            if (index < 0) return null
            return line.substring(index + marker.length).trim().split(' ')[0]
        }

        private fun innerArgs(
            line: String,
            keyword: String,
            lineNumber: Int,
        ): String {
            val open = line.indexOf('(')
            if (open < 0 || !line.startsWith(keyword)) {
                throw SceneDslParseException(lineNumber, "expected '$keyword(...)'")
            }
            var depth = 0
            var inString = false
            var i = open
            while (i < line.length) {
                val char = line[i]
                when {
                    inString && char == '\\' -> i++
                    char == '"' -> inString = !inString
                    !inString && char == '(' -> depth++
                    !inString && char == ')' -> {
                        depth--
                        if (depth == 0) return line.substring(open + 1, i)
                    }
                }
                i++
            }
            throw SceneDslParseException(lineNumber, "unbalanced parentheses")
        }

        private fun parseStringArg(
            line: String,
            keyword: String,
            lineNumber: Int,
        ): String = parseStringLiteral(innerArgs(line, keyword, lineNumber).trim(), lineNumber)

        private fun parseStringLiteral(
            text: String,
            lineNumber: Int,
        ): String {
            if (text.length < 2 || text.first() != '"' || text.last() != '"') {
                throw SceneDslParseException(lineNumber, "expected string literal, was '$text'")
            }
            val out = StringBuilder()
            var i = 1
            while (i < text.length - 1) {
                val char = text[i]
                if (char == '\\' && i + 1 < text.length) {
                    when (text[i + 1]) {
                        'n' -> out.append('\n')
                        't' -> out.append('\t')
                        else -> out.append(text[i + 1])
                    }
                    i += 2
                } else {
                    out.append(char)
                    i++
                }
            }
            return out.toString()
        }

        private fun splitArgs(text: String): List<String> {
            if (text.isBlank()) return emptyList()
            val result = mutableListOf<String>()
            var depth = 0
            var inString = false
            var start = 0
            var i = 0
            while (i < text.length) {
                val char = text[i]
                when {
                    inString && char == '\\' -> i++
                    char == '"' -> inString = !inString
                    !inString && char == '(' -> depth++
                    !inString && char == ')' -> depth--
                    !inString && depth == 0 && char == ',' -> {
                        result.add(text.substring(start, i))
                        start = i + 1
                    }
                }
                i++
            }
            result.add(text.substring(start))
            return result
        }

        private fun parseValueLiteral(
            text: String,
            lineNumber: Int,
        ): PropertyValue =
            when {
                text == "true" || text == "false" -> PropertyValue.BoolValue(text.toBoolean())
                text.startsWith("\"") -> PropertyValue.StringValue(parseStringLiteral(text, lineNumber))
                text.startsWith("vec3(") -> {
                    val numbers = splitArgs(innerArgs(text, "vec3", lineNumber)).map { it.trim().toFloat() }
                    PropertyValue.Vec3Value(numbers[0], numbers[1], numbers[2])
                }
                text.startsWith("color(0x") ->
                    PropertyValue.ColorValue(text.removePrefix("color(0x").removeSuffix(")").toInt(16))
                text.startsWith("asset(") ->
                    PropertyValue.AssetRefValue(parseStringLiteral(innerArgs(text, "asset", lineNumber).trim(), lineNumber))
                text.startsWith("enum(") ->
                    PropertyValue.EnumValue(parseStringLiteral(innerArgs(text, "enum", lineNumber).trim(), lineNumber))
                text.contains('.') || text.contains('e') || text.contains('E') ->
                    PropertyValue.FloatValue(text.toDouble())
                else ->
                    text.toLongOrNull()?.let { PropertyValue.IntValue(it) }
                        ?: throw SceneDslParseException(lineNumber, "unknown value literal '$text'")
            }
    }
}
