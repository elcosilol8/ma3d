package dev.ma3d.editor

/**
 * Visual scripting model: node graphs that generate Rotlang and parse back
 * (Emanuel's decision: visual nodes generate Rotlang — one path, no parallel
 * scripting system; no AI in Studio, so generation is a deterministic
 * compiler, not a model).
 *
 * The graph is the editing view; the Rotlang text is the source of truth a
 * game ships. [VisualScriptCodegen] emits readable Rotlang in the canonical
 * subset documented there, with node identity preserved in comments
 * (`// @id KIND x y params` for statements, `/*@id KIND x y params*/`
 * before data expressions). [VisualScriptParser] reads that subset back
 * into the identical graph — same nodes, links, layout and parameters — so
 * a designer can open the generated file, tweak a literal by hand, and the
 * graph view reflects it. Hand-written Rotlang outside the subset is
 * rejected with a line-numbered error instead of being silently mangled;
 * such code belongs in a plain `.rot` file, which is always available.
 */

public enum class PortType {
    EXEC,
    BOOL,
    INT,
    FLOAT,
    STRING,
    ANY,
    ;

    /** True when a value of this type may feed a port expecting [other]. */
    public fun feedsInto(other: PortType): Boolean = this == other || other == ANY || this == ANY || (this == INT && other == FLOAT)
}

public enum class VisualNodeKind {
    EVENT_START,
    EVENT_TICK,
    SET_VAR,
    GET_VAR,
    LITERAL_INT,
    LITERAL_FLOAT,
    LITERAL_BOOL,
    LITERAL_STRING,
    ADD,
    SUBTRACT,
    MULTIPLY,
    DIVIDE,
    MODULO,
    COMPARE_GREATER,
    COMPARE_LESS,
    COMPARE_GREATER_EQUAL,
    COMPARE_LESS_EQUAL,
    COMPARE_EQUAL,
    COMPARE_NOT_EQUAL,
    LOGIC_AND,
    LOGIC_OR,
    LOGIC_NOT,
    CONCAT,
    CALL_EXPR,
    BRANCH,
    FOR_LOOP,
    WHILE_LOOP,
    SEQUENCE,
    CALL,
    PRINT,
    RETURN,
    ;

    public val isEvent: Boolean get() = this == EVENT_START || this == EVENT_TICK
    public val isStatement: Boolean
        get() =
            this in
                setOf(
                    SET_VAR,
                    BRANCH,
                    FOR_LOOP,
                    WHILE_LOOP,
                    SEQUENCE,
                    CALL,
                    PRINT,
                    RETURN,
                )
    public val isExpression: Boolean get() = !isEvent && !isStatement
}

public data class VisualPort(
    public val name: String,
    public val type: PortType,
    public val isInput: Boolean,
)

/** Port layout per node kind; CALL/CALL_EXPR grow arg ports from their `args` param. */
public object VisualNodePorts {
    public fun inputs(node: VisualNode): List<VisualPort> =
        when (node.kind) {
            VisualNodeKind.EVENT_START, VisualNodeKind.EVENT_TICK,
            VisualNodeKind.GET_VAR,
            VisualNodeKind.LITERAL_INT, VisualNodeKind.LITERAL_FLOAT,
            VisualNodeKind.LITERAL_BOOL, VisualNodeKind.LITERAL_STRING,
            -> emptyList()
            VisualNodeKind.SET_VAR ->
                listOf(VisualPort("exec", PortType.EXEC, true), VisualPort("value", PortType.ANY, true))
            VisualNodeKind.ADD, VisualNodeKind.SUBTRACT, VisualNodeKind.MULTIPLY,
            VisualNodeKind.DIVIDE, VisualNodeKind.MODULO,
            ->
                listOf(VisualPort("a", PortType.FLOAT, true), VisualPort("b", PortType.FLOAT, true))
            VisualNodeKind.COMPARE_GREATER, VisualNodeKind.COMPARE_LESS,
            VisualNodeKind.COMPARE_GREATER_EQUAL, VisualNodeKind.COMPARE_LESS_EQUAL,
            VisualNodeKind.COMPARE_EQUAL, VisualNodeKind.COMPARE_NOT_EQUAL,
            ->
                listOf(VisualPort("a", PortType.ANY, true), VisualPort("b", PortType.ANY, true))
            VisualNodeKind.LOGIC_AND, VisualNodeKind.LOGIC_OR ->
                listOf(VisualPort("a", PortType.BOOL, true), VisualPort("b", PortType.BOOL, true))
            VisualNodeKind.LOGIC_NOT -> listOf(VisualPort("a", PortType.BOOL, true))
            VisualNodeKind.CONCAT ->
                listOf(VisualPort("a", PortType.STRING, true), VisualPort("b", PortType.STRING, true))
            VisualNodeKind.CALL_EXPR -> argPorts(node)
            VisualNodeKind.BRANCH ->
                listOf(VisualPort("exec", PortType.EXEC, true), VisualPort("cond", PortType.BOOL, true))
            VisualNodeKind.FOR_LOOP ->
                listOf(
                    VisualPort("exec", PortType.EXEC, true),
                    VisualPort("from", PortType.INT, true),
                    VisualPort("to", PortType.INT, true),
                )
            VisualNodeKind.WHILE_LOOP ->
                listOf(VisualPort("exec", PortType.EXEC, true), VisualPort("cond", PortType.BOOL, true))
            VisualNodeKind.SEQUENCE -> listOf(VisualPort("exec", PortType.EXEC, true))
            VisualNodeKind.CALL -> listOf(VisualPort("exec", PortType.EXEC, true)) + argPorts(node)
            VisualNodeKind.PRINT ->
                listOf(VisualPort("exec", PortType.EXEC, true), VisualPort("value", PortType.ANY, true))
            VisualNodeKind.RETURN ->
                listOf(VisualPort("exec", PortType.EXEC, true), VisualPort("value", PortType.ANY, true))
        }

    public fun outputs(node: VisualNode): List<VisualPort> =
        when (node.kind) {
            VisualNodeKind.EVENT_START, VisualNodeKind.EVENT_TICK ->
                listOf(VisualPort("then", PortType.EXEC, false))
            VisualNodeKind.GET_VAR -> listOf(VisualPort("value", varType(node), false))
            VisualNodeKind.LITERAL_INT -> listOf(VisualPort("value", PortType.INT, false))
            VisualNodeKind.LITERAL_FLOAT -> listOf(VisualPort("value", PortType.FLOAT, false))
            VisualNodeKind.LITERAL_BOOL -> listOf(VisualPort("value", PortType.BOOL, false))
            VisualNodeKind.LITERAL_STRING -> listOf(VisualPort("value", PortType.STRING, false))
            VisualNodeKind.ADD, VisualNodeKind.SUBTRACT, VisualNodeKind.MULTIPLY,
            VisualNodeKind.DIVIDE, VisualNodeKind.MODULO,
            -> listOf(VisualPort("value", PortType.FLOAT, false))
            VisualNodeKind.COMPARE_GREATER, VisualNodeKind.COMPARE_LESS,
            VisualNodeKind.COMPARE_GREATER_EQUAL, VisualNodeKind.COMPARE_LESS_EQUAL,
            VisualNodeKind.COMPARE_EQUAL, VisualNodeKind.COMPARE_NOT_EQUAL,
            VisualNodeKind.LOGIC_AND, VisualNodeKind.LOGIC_OR, VisualNodeKind.LOGIC_NOT,
            -> listOf(VisualPort("value", PortType.BOOL, false))
            VisualNodeKind.CONCAT -> listOf(VisualPort("value", PortType.STRING, false))
            VisualNodeKind.CALL_EXPR -> listOf(VisualPort("value", PortType.ANY, false))
            VisualNodeKind.SET_VAR, VisualNodeKind.CALL, VisualNodeKind.PRINT ->
                listOf(VisualPort("then", PortType.EXEC, false))
            VisualNodeKind.BRANCH ->
                listOf(
                    VisualPort("then", PortType.EXEC, false),
                    VisualPort("else", PortType.EXEC, false),
                    VisualPort("done", PortType.EXEC, false),
                )
            VisualNodeKind.FOR_LOOP, VisualNodeKind.WHILE_LOOP ->
                listOf(VisualPort("body", PortType.EXEC, false), VisualPort("done", PortType.EXEC, false))
            VisualNodeKind.SEQUENCE ->
                listOf(
                    VisualPort("then0", PortType.EXEC, false),
                    VisualPort("then1", PortType.EXEC, false),
                    VisualPort("done", PortType.EXEC, false),
                )
            VisualNodeKind.RETURN -> emptyList()
        }

    private fun argPorts(node: VisualNode): List<VisualPort> {
        val count = node.params["args"]?.toIntOrNull() ?: 0
        return (0 until count).map { VisualPort("arg$it", PortType.ANY, true) }
    }

    private fun varType(node: VisualNode): PortType =
        when (node.params["varType"]?.uppercase()) {
            "INT" -> PortType.INT
            "FLOAT" -> PortType.FLOAT
            "BOOL" -> PortType.BOOL
            "STRING" -> PortType.STRING
            else -> PortType.ANY
        }
}

public data class VisualNode(
    public val id: String,
    public val kind: VisualNodeKind,
    public val x: Float = 0f,
    public val y: Float = 0f,
    public val params: Map<String, String> = emptyMap(),
) {
    init {
        require(ID_PATTERN.matches(id)) { "node id must be [a-zA-Z][a-zA-Z0-9_]*, was '$id'" }
    }

    public fun param(name: String): String? = params[name]

    public companion object {
        private val ID_PATTERN: Regex = Regex("[a-zA-Z][a-zA-Z0-9_]*")
    }
}

public data class VisualLink(
    public val fromNode: String,
    public val fromPort: String,
    public val toNode: String,
    public val toPort: String,
)

public data class VisualGraphIssue(
    public val nodeId: String?,
    public val problem: String,
    public val isError: Boolean = true,
)

/**
 * An immutable visual graph. Editing operations return new graphs (undo in
 * the editor is then just keeping the old value), and [validate] reports
 * every problem at once instead of failing on the first.
 */
public class VisualGraph(
    nodes: List<VisualNode>,
    links: List<VisualLink>,
    public val name: String = "VisualScript",
) {
    private val nodesById: Map<String, VisualNode>
    public val links: List<VisualLink> = links.distinct()

    init {
        val byId = LinkedHashMap<String, VisualNode>()
        for (node in nodes) {
            require(node.id !in byId) { "duplicate node id '${node.id}'" }
            byId[node.id] = node
        }
        nodesById = byId
    }

    public val nodes: List<VisualNode> get() = nodesById.values.toList()

    public fun node(id: String): VisualNode? = nodesById[id]

    public fun linksFrom(nodeId: String): List<VisualLink> = links.filter { it.fromNode == nodeId }

    public fun linksInto(nodeId: String): List<VisualLink> = links.filter { it.toNode == nodeId }

    public fun linkInto(
        nodeId: String,
        port: String,
    ): VisualLink? = links.firstOrNull { it.toNode == nodeId && it.toPort == port }

    public fun linkFrom(
        nodeId: String,
        port: String,
    ): VisualLink? = links.firstOrNull { it.fromNode == nodeId && it.fromPort == port }

    public fun events(): List<VisualNode> = nodes.filter { it.kind.isEvent }

    public fun withNode(node: VisualNode): VisualGraph = VisualGraph(nodes.filter { it.id != node.id } + node, links, name)

    public fun withoutNode(nodeId: String): VisualGraph =
        VisualGraph(
            nodes.filter { it.id != nodeId },
            links.filter { it.fromNode != nodeId && it.toNode != nodeId },
            name,
        )

    public fun withLink(link: VisualLink): VisualGraph {
        // One link per input port: connecting replaces the previous feed.
        val kept = links.filter { !(it.toNode == link.toNode && it.toPort == link.toPort) }
        return VisualGraph(nodes, kept + link, name)
    }

    public fun withoutLink(link: VisualLink): VisualGraph = VisualGraph(nodes, links - link, name)

    public fun movedNode(
        nodeId: String,
        x: Float,
        y: Float,
    ): VisualGraph {
        val target = nodesById[nodeId] ?: return this
        return withNode(target.copy(x = x, y = y))
    }

    /**
     * Copies the given nodes (and links between them) with fresh ids from
     * [idPrefix], offset in layout space. Returns the new graph and the
     * old->new id mapping (paste keeps the mapping for selection).
     */
    public fun pasteSubgraph(
        source: VisualGraph,
        nodeIds: Set<String>,
        idPrefix: String,
        offsetX: Float = 40f,
        offsetY: Float = 40f,
    ): Pair<VisualGraph, Map<String, String>> {
        val mapping = LinkedHashMap<String, String>()
        var counter = 1
        for (node in source.nodes) {
            if (node.id !in nodeIds) continue
            var candidate = idPrefix + counter
            while (candidate in nodesById || candidate in mapping.values) {
                counter++
                candidate = idPrefix + counter
            }
            mapping[node.id] = candidate
            counter++
        }
        val pastedNodes =
            source.nodes
                .filter { it.id in mapping }
                .map { it.copy(id = mapping.getValue(it.id), x = it.x + offsetX, y = it.y + offsetY) }
        val pastedLinks =
            source.links
                .filter { it.fromNode in mapping && it.toNode in mapping }
                .map {
                    VisualLink(mapping.getValue(it.fromNode), it.fromPort, mapping.getValue(it.toNode), it.toPort)
                }
        return VisualGraph(nodes + pastedNodes, links + pastedLinks, name) to mapping
    }

    /** Nodes reachable by exec flow from any event (dead-code detection). */
    public fun execReachable(): Set<String> {
        val reached = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        for (event in events()) {
            reached.add(event.id)
            queue.add(event.id)
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (link in linksFrom(current)) {
                val from = nodesById[current] ?: continue
                val port = VisualNodePorts.outputs(from).firstOrNull { it.name == link.fromPort }
                if (port?.type == PortType.EXEC && reached.add(link.toNode)) {
                    queue.add(link.toNode)
                }
            }
        }
        return reached
    }

    /** Expression nodes feeding [nodeId] transitively through data ports. */
    public fun dataDependencies(nodeId: String): Set<String> {
        val result = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        queue.add(nodeId)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (link in linksInto(current)) {
                val target = nodesById[current] ?: continue
                val port = VisualNodePorts.inputs(target).firstOrNull { it.name == link.toPort }
                if (port != null && port.type != PortType.EXEC && result.add(link.fromNode)) {
                    queue.add(link.fromNode)
                }
            }
        }
        return result
    }

    /** Full validation: structure, port types, cycles, dead code, params. */
    public fun validate(): List<VisualGraphIssue> {
        val issues = mutableListOf<VisualGraphIssue>()
        if (events().isEmpty()) {
            issues.add(VisualGraphIssue(null, "graph has no event node"))
        }
        for (link in links) {
            val from = nodesById[link.fromNode]
            val to = nodesById[link.toNode]
            if (from == null || to == null) {
                issues.add(VisualGraphIssue(link.fromNode, "link references unknown node"))
                continue
            }
            val outPort = VisualNodePorts.outputs(from).firstOrNull { it.name == link.fromPort }
            val inPort = VisualNodePorts.inputs(to).firstOrNull { it.name == link.toPort }
            if (outPort == null) {
                issues.add(VisualGraphIssue(from.id, "node '${from.id}' has no output port '${link.fromPort}'"))
            }
            if (inPort == null) {
                issues.add(VisualGraphIssue(to.id, "node '${to.id}' has no input port '${link.toPort}'"))
            }
            if (outPort != null && inPort != null && !outPort.type.feedsInto(inPort.type)) {
                issues.add(
                    VisualGraphIssue(
                        to.id,
                        "type mismatch: ${outPort.type} from '${from.id}' cannot feed ${inPort.type} port '${link.toPort}'",
                    ),
                )
            }
        }
        val inputClaims = links.groupBy { it.toNode to it.toPort }
        for ((target, claims) in inputClaims) {
            if (claims.size > 1) {
                issues.add(VisualGraphIssue(target.first, "input port '${target.second}' has ${claims.size} links"))
            }
        }
        for (node in nodes) {
            validateNodeParams(node, issues)
            for (input in VisualNodePorts.inputs(node)) {
                if (input.type != PortType.EXEC && linkInto(node.id, input.name) == null && !isOptionalInput(node, input)) {
                    issues.add(VisualGraphIssue(node.id, "input '${input.name}' of '${node.id}' is not connected"))
                }
            }
        }
        detectDataCycles(issues)
        val reachable = execReachable()
        for (node in nodes) {
            if (node.kind.isStatement && node.id !in reachable) {
                issues.add(VisualGraphIssue(node.id, "statement '${node.id}' is not reachable from any event", isError = false))
            }
        }
        return issues
    }

    private fun isOptionalInput(
        node: VisualNode,
        input: VisualPort,
    ): Boolean = node.kind == VisualNodeKind.RETURN && input.name == "value"

    private fun validateNodeParams(
        node: VisualNode,
        issues: MutableList<VisualGraphIssue>,
    ) {
        fun requireParam(name: String) {
            if (node.params[name].isNullOrBlank()) {
                issues.add(VisualGraphIssue(node.id, "node '${node.id}' (${node.kind}) needs param '$name'"))
            }
        }
        when (node.kind) {
            VisualNodeKind.EVENT_START, VisualNodeKind.EVENT_TICK -> requireParam("name")
            VisualNodeKind.SET_VAR, VisualNodeKind.GET_VAR, VisualNodeKind.FOR_LOOP -> requireParam("var")
            VisualNodeKind.LITERAL_INT -> {
                requireParam("value")
                if (node.params["value"]?.toIntOrNull() == null) {
                    issues.add(VisualGraphIssue(node.id, "literal int '${node.params["value"]}' is not an integer"))
                }
            }
            VisualNodeKind.LITERAL_FLOAT -> {
                requireParam("value")
                if (node.params["value"]?.toFloatOrNull() == null) {
                    issues.add(VisualGraphIssue(node.id, "literal float '${node.params["value"]}' is not a number"))
                }
            }
            VisualNodeKind.LITERAL_BOOL -> {
                if (node.params["value"] !in setOf("true", "false")) {
                    issues.add(VisualGraphIssue(node.id, "literal bool must be true/false"))
                }
            }
            VisualNodeKind.LITERAL_STRING -> requireParam("value")
            VisualNodeKind.CALL, VisualNodeKind.CALL_EXPR -> requireParam("function")
            else -> Unit
        }
    }

    private fun detectDataCycles(issues: MutableList<VisualGraphIssue>) {
        // Data flow must be a DAG; exec flow may loop only through loop nodes,
        // which codegen handles structurally, so only data edges are checked.
        val state = HashMap<String, Int>()

        fun visit(nodeId: String): Boolean {
            state[nodeId] = 1
            for (dependency in dataDependenciesDirect(nodeId)) {
                val mark = state[dependency] ?: 0
                if (mark == 1) return true
                if (mark == 0 && visit(dependency)) return true
            }
            state[nodeId] = 2
            return false
        }
        for (node in nodes) {
            if ((state[node.id] ?: 0) == 0 && visit(node.id)) {
                issues.add(VisualGraphIssue(node.id, "data cycle involving '${node.id}'"))
                return
            }
        }
    }

    private fun dataDependenciesDirect(nodeId: String): List<String> {
        val target = nodesById[nodeId] ?: return emptyList()
        return linksInto(nodeId)
            .filter { link ->
                val port = VisualNodePorts.inputs(target).firstOrNull { it.name == link.toPort }
                port != null && port.type != PortType.EXEC
            }.map { it.fromNode }
    }

    public fun hasErrors(): Boolean = validate().any { it.isError }

    /**
     * Deterministic auto-layout: exec chain left-to-right, data nodes above
     * their consumer. Returns a new graph; manual layout is preserved by
     * simply not calling this.
     */
    public fun autoLayout(
        columnWidth: Float = 260f,
        rowHeight: Float = 140f,
    ): VisualGraph {
        val depth = HashMap<String, Int>()
        val queue = ArrayDeque<String>()
        for (event in events()) {
            depth[event.id] = 0
            queue.add(event.id)
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (link in linksFrom(current)) {
                val next = (depth[current] ?: 0) + 1
                if (next > (depth[link.toNode] ?: -1)) {
                    depth[link.toNode] = next
                    queue.add(link.toNode)
                }
            }
        }
        val rowsPerColumn = HashMap<Int, Int>()
        val laidOut =
            nodes.map { node ->
                val column = depth[node.id] ?: 0
                val row = rowsPerColumn.getOrPut(column) { 0 }
                rowsPerColumn[column] = row + 1
                node.copy(x = column * columnWidth, y = row * rowHeight)
            }
        return VisualGraph(laidOut, links, name)
    }
}
