package dev.ma3d.editor

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Editing model behind Studio's visual-node canvas: node geometry, port
 * anchors, wire curves, hit testing, camera/minimap transforms, selection,
 * clipboard, alignment and an undoable edit session.
 *
 * Everything here is pure math over [VisualGraph] values — no Compose — so
 * the same hit tests drive desktop mouse, Android touch and the headless
 * capture tests. Coordinates are graph units; the GUI multiplies by zoom.
 * The graph itself stays the round-trip model: editing never invents a
 * parallel runtime representation, it only produces new [VisualGraph]s
 * whose Rotlang preview is regenerated from the same value.
 */

/** Axis-aligned rectangle in graph units. */
public data class GraphRect(
    public val x: Float,
    public val y: Float,
    public val width: Float,
    public val height: Float,
) {
    public val right: Float get() = x + width
    public val bottom: Float get() = y + height
    public val centerX: Float get() = x + width / 2f
    public val centerY: Float get() = y + height / 2f

    public fun contains(
        px: Float,
        py: Float,
    ): Boolean = px >= x && px <= right && py >= y && py <= bottom

    public fun intersects(other: GraphRect): Boolean = x < other.right && right > other.x && y < other.bottom && bottom > other.y

    public fun union(other: GraphRect): GraphRect {
        val left = min(x, other.x)
        val top = min(y, other.y)
        return GraphRect(left, top, max(right, other.right) - left, max(bottom, other.bottom) - top)
    }

    public fun inflated(margin: Float): GraphRect = GraphRect(x - margin, y - margin, width + margin * 2f, height + margin * 2f)

    public companion object {
        /** Normalises a drag between two corners into a rectangle. */
        public fun between(
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
        ): GraphRect = GraphRect(min(x1, x2), min(y1, y2), abs(x2 - x1), abs(y2 - y1))
    }
}

/** A point in graph units. */
public data class GraphPoint(
    public val x: Float,
    public val y: Float,
) {
    public fun distanceTo(other: GraphPoint): Float {
        val dx = x - other.x
        val dy = y - other.y
        return sqrt(dx * dx + dy * dy)
    }

    public operator fun plus(other: GraphPoint): GraphPoint = GraphPoint(x + other.x, y + other.y)

    public operator fun minus(other: GraphPoint): GraphPoint = GraphPoint(x - other.x, y - other.y)
}

/**
 * Fixed node metrics shared by drawing and hit testing. Width grows with
 * the longest port label so `greaterOrEqual`-style names never clip, but is
 * clamped so one long function name cannot stretch the canvas.
 */
public object VisualNodeGeometry {
    public const val HEADER_HEIGHT: Float = 30f
    public const val PORT_ROW_HEIGHT: Float = 20f
    public const val MIN_WIDTH: Float = 168f
    public const val MAX_WIDTH: Float = 280f
    public const val PORT_RADIUS: Float = 6f
    public const val PORT_HIT_RADIUS: Float = 12f
    private const val CHAR_WIDTH: Float = 7.2f
    private const val SIDE_PADDING: Float = 34f

    public fun width(node: VisualNode): Float {
        val descriptor = VisualNodeCatalog.descriptor(node.kind)
        val labels =
            listOf(descriptor.titleFor(node)) +
                VisualNodePorts.inputs(node).map { it.name } +
                VisualNodePorts.outputs(node).map { it.name }
        val longest = labels.maxOfOrNull { it.length } ?: 0
        return (longest * CHAR_WIDTH + SIDE_PADDING).coerceIn(MIN_WIDTH, MAX_WIDTH)
    }

    public fun height(node: VisualNode): Float {
        val rows = max(VisualNodePorts.inputs(node).size, VisualNodePorts.outputs(node).size)
        return HEADER_HEIGHT + max(rows, 1) * PORT_ROW_HEIGHT + 8f
    }

    public fun rect(node: VisualNode): GraphRect = GraphRect(node.x, node.y, width(node), height(node))

    /** Anchor point of one port on the node edge. */
    public fun portAnchor(
        node: VisualNode,
        port: VisualPort,
    ): GraphPoint {
        val ports = if (port.isInput) VisualNodePorts.inputs(node) else VisualNodePorts.outputs(node)
        val index = ports.indexOfFirst { it.name == port.name }.coerceAtLeast(0)
        val y = node.y + HEADER_HEIGHT + index * PORT_ROW_HEIGHT + PORT_ROW_HEIGHT / 2f
        val x = if (port.isInput) node.x else node.x + width(node)
        return GraphPoint(x, y)
    }

    public fun portAnchor(
        graph: VisualGraph,
        nodeId: String,
        portName: String,
        isInput: Boolean,
    ): GraphPoint? {
        val node = graph.node(nodeId) ?: return null
        val ports = if (isInput) VisualNodePorts.inputs(node) else VisualNodePorts.outputs(node)
        val port = ports.firstOrNull { it.name == portName } ?: return null
        return portAnchor(node, port)
    }

    /** Bounds of every node, or null for an empty graph. */
    public fun bounds(graph: VisualGraph): GraphRect? = graph.nodes.map { rect(it) }.reduceOrNull { acc, next -> acc.union(next) }

    /** Topmost node under a point (later nodes draw on top). */
    public fun nodeAt(
        graph: VisualGraph,
        point: GraphPoint,
    ): VisualNode? = graph.nodes.lastOrNull { rect(it).contains(point.x, point.y) }

    /** Nodes fully or partly inside a marquee rectangle. */
    public fun nodesIn(
        graph: VisualGraph,
        marquee: GraphRect,
    ): List<VisualNode> = graph.nodes.filter { rect(it).intersects(marquee) }

    /** Port within hit radius of [point], nearest first; inputs win ties. */
    public fun portAt(
        graph: VisualGraph,
        point: GraphPoint,
        radius: Float = PORT_HIT_RADIUS,
    ): PortHit? {
        var best: PortHit? = null
        for (node in graph.nodes) {
            for (port in VisualNodePorts.inputs(node) + VisualNodePorts.outputs(node)) {
                val anchor = portAnchor(node, port)
                val distance = anchor.distanceTo(point)
                if (distance <= radius && (best == null || distance < best.distance)) {
                    best = PortHit(node.id, port, anchor, distance)
                }
            }
        }
        return best
    }
}

/** Result of a port hit test. */
public data class PortHit(
    public val nodeId: String,
    public val port: VisualPort,
    public val anchor: GraphPoint,
    public val distance: Float,
)

/**
 * Cubic wire curve between two anchors. Control points push horizontally
 * by at least [MIN_HANDLE] so wires leaving a node always bow outward,
 * including the backwards wires of a loop body.
 */
public data class WireCurve(
    public val from: GraphPoint,
    public val to: GraphPoint,
) {
    public val control1: GraphPoint
        get() = GraphPoint(from.x + handleLength(), from.y)
    public val control2: GraphPoint
        get() = GraphPoint(to.x - handleLength(), to.y)

    private fun handleLength(): Float = max(MIN_HANDLE, abs(to.x - from.x) * 0.45f)

    /** Point on the curve at [t] in 0..1 (cubic Bézier). */
    public fun pointAt(t: Float): GraphPoint {
        val u = 1f - t
        val a = u * u * u
        val b = 3f * u * u * t
        val c = 3f * u * t * t
        val d = t * t * t
        return GraphPoint(
            a * from.x + b * control1.x + c * control2.x + d * to.x,
            a * from.y + b * control1.y + c * control2.y + d * to.y,
        )
    }

    /** Sampled polyline for drawing and distance tests. */
    public fun sample(segments: Int = 24): List<GraphPoint> = (0..segments).map { pointAt(it.toFloat() / segments) }

    /** Approximate distance from [point] to the curve. */
    public fun distanceTo(point: GraphPoint): Float = sample(32).minOf { it.distanceTo(point) }

    public companion object {
        public const val MIN_HANDLE: Float = 48f

        public fun of(
            graph: VisualGraph,
            link: VisualLink,
        ): WireCurve? {
            val from = VisualNodeGeometry.portAnchor(graph, link.fromNode, link.fromPort, isInput = false)
            val to = VisualNodeGeometry.portAnchor(graph, link.toNode, link.toPort, isInput = true)
            return if (from != null && to != null) WireCurve(from, to) else null
        }
    }
}

/** Why a connection attempt was refused; shown verbatim in the status bar. */
public enum class ConnectRefusal {
    UNKNOWN_NODE,
    UNKNOWN_PORT,
    SAME_NODE,
    WRONG_DIRECTION,
    TYPE_MISMATCH,
    EXEC_FAN_OUT,
    DATA_CYCLE,
    ALREADY_CONNECTED,
}

/** Outcome of asking whether two ports may connect. */
public sealed interface ConnectVerdict {
    public data object Allowed : ConnectVerdict

    public data class Refused(
        public val reason: ConnectRefusal,
        public val message: String,
    ) : ConnectVerdict
}

/** Connection rules shared by drag-to-connect and programmatic edits. */
public object VisualConnectRules {
    /**
     * Validates connecting output ([fromNode].[fromPort]) to input
     * ([toNode].[toPort]). Exec outputs fan out to exactly one chain (the
     * generated Rotlang is structured), data inputs accept one feed which a
     * new connection replaces, and data cycles are refused because the
     * expression tree could not be emitted.
     */
    public fun check(
        graph: VisualGraph,
        fromNode: String,
        fromPort: String,
        toNode: String,
        toPort: String,
    ): ConnectVerdict {
        val from =
            graph.node(fromNode)
                ?: return refused(ConnectRefusal.UNKNOWN_NODE, "Unknown node '$fromNode'")
        val to =
            graph.node(toNode)
                ?: return refused(ConnectRefusal.UNKNOWN_NODE, "Unknown node '$toNode'")
        if (fromNode == toNode) {
            return refused(ConnectRefusal.SAME_NODE, "A node cannot connect to itself")
        }
        val out =
            VisualNodePorts.outputs(from).firstOrNull { it.name == fromPort }
                ?: return if (VisualNodePorts.inputs(from).any { it.name == fromPort }) {
                    refused(ConnectRefusal.WRONG_DIRECTION, "'$fromPort' is an input; drag from an output")
                } else {
                    refused(ConnectRefusal.UNKNOWN_PORT, "'${from.id}' has no port '$fromPort'")
                }
        val input =
            VisualNodePorts.inputs(to).firstOrNull { it.name == toPort }
                ?: return if (VisualNodePorts.outputs(to).any { it.name == toPort }) {
                    refused(ConnectRefusal.WRONG_DIRECTION, "'$toPort' is an output; drop on an input")
                } else {
                    refused(ConnectRefusal.UNKNOWN_PORT, "'${to.id}' has no port '$toPort'")
                }
        if (!out.type.feedsInto(input.type)) {
            return refused(
                ConnectRefusal.TYPE_MISMATCH,
                "${out.type} cannot feed ${input.type} port '$toPort' of '${to.id}'",
            )
        }
        val existing = graph.linkFrom(fromNode, fromPort)
        if (existing != null && existing.toNode == toNode && existing.toPort == toPort) {
            return refused(ConnectRefusal.ALREADY_CONNECTED, "Already connected")
        }
        if (out.type == PortType.EXEC && existing != null) {
            return refused(
                ConnectRefusal.EXEC_FAN_OUT,
                "Exec output '$fromPort' already runs '${existing.toNode}'; use a Sequence to split flow",
            )
        }
        if (out.type != PortType.EXEC && createsDataCycle(graph, fromNode, toNode)) {
            return refused(ConnectRefusal.DATA_CYCLE, "That wire would create a data cycle")
        }
        return ConnectVerdict.Allowed
    }

    private fun refused(
        reason: ConnectRefusal,
        message: String,
    ): ConnectVerdict = ConnectVerdict.Refused(reason, message)

    /** True when [toNode] already feeds [fromNode] through data wires. */
    public fun createsDataCycle(
        graph: VisualGraph,
        fromNode: String,
        toNode: String,
    ): Boolean = toNode in graph.dataDependencies(fromNode)
}

/** Canvas camera: graph point at the viewport centre plus zoom. */
public data class GraphCamera(
    public val centerX: Float = 0f,
    public val centerY: Float = 0f,
    public val zoom: Float = 1f,
) {
    public fun graphToScreen(
        point: GraphPoint,
        viewportWidth: Float,
        viewportHeight: Float,
    ): GraphPoint =
        GraphPoint(
            (point.x - centerX) * zoom + viewportWidth / 2f,
            (point.y - centerY) * zoom + viewportHeight / 2f,
        )

    public fun screenToGraph(
        point: GraphPoint,
        viewportWidth: Float,
        viewportHeight: Float,
    ): GraphPoint =
        GraphPoint(
            (point.x - viewportWidth / 2f) / zoom + centerX,
            (point.y - viewportHeight / 2f) / zoom + centerY,
        )

    /** Visible graph rectangle for culling and the minimap viewport box. */
    public fun visibleRect(
        viewportWidth: Float,
        viewportHeight: Float,
    ): GraphRect {
        val topLeft = screenToGraph(GraphPoint(0f, 0f), viewportWidth, viewportHeight)
        return GraphRect(topLeft.x, topLeft.y, viewportWidth / zoom, viewportHeight / zoom)
    }

    public fun pannedBy(
        screenDx: Float,
        screenDy: Float,
    ): GraphCamera = copy(centerX = centerX - screenDx / zoom, centerY = centerY - screenDy / zoom)

    /** Zooms keeping the graph point under [screenFocus] pinned. */
    public fun zoomedAt(
        factor: Float,
        screenFocus: GraphPoint,
        viewportWidth: Float,
        viewportHeight: Float,
    ): GraphCamera {
        val newZoom = (zoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val before = screenToGraph(screenFocus, viewportWidth, viewportHeight)
        val after = copy(zoom = newZoom).screenToGraph(screenFocus, viewportWidth, viewportHeight)
        return GraphCamera(
            centerX = centerX + (before.x - after.x),
            centerY = centerY + (before.y - after.y),
            zoom = newZoom,
        )
    }

    public companion object {
        public const val MIN_ZOOM: Float = 0.2f
        public const val MAX_ZOOM: Float = 2.5f

        /** Camera framing [bounds] inside a viewport with [padding]. */
        public fun framing(
            bounds: GraphRect,
            viewportWidth: Float,
            viewportHeight: Float,
            padding: Float = 60f,
        ): GraphCamera {
            val zoomX = viewportWidth / (bounds.width + padding * 2f)
            val zoomY = viewportHeight / (bounds.height + padding * 2f)
            return GraphCamera(
                centerX = bounds.centerX,
                centerY = bounds.centerY,
                zoom = min(zoomX, zoomY).coerceIn(MIN_ZOOM, 1f),
            )
        }
    }
}

/**
 * Minimap transform: graph bounds (union with the visible rect, so the
 * viewport box is always inside) mapped into a fixed-size minimap.
 */
public class MinimapTransform(
    graphBounds: GraphRect,
    visible: GraphRect,
    public val width: Float,
    public val height: Float,
    padding: Float = 8f,
) {
    public val world: GraphRect = graphBounds.union(visible).inflated(40f)
    private val scale: Float =
        min((width - padding * 2f) / world.width, (height - padding * 2f) / world.height)
    private val offsetX: Float = (width - world.width * scale) / 2f
    private val offsetY: Float = (height - world.height * scale) / 2f

    public fun toMinimap(point: GraphPoint): GraphPoint =
        GraphPoint(offsetX + (point.x - world.x) * scale, offsetY + (point.y - world.y) * scale)

    public fun toGraph(point: GraphPoint): GraphPoint =
        GraphPoint(world.x + (point.x - offsetX) / scale, world.y + (point.y - offsetY) / scale)

    public fun rectToMinimap(rect: GraphRect): GraphRect {
        val topLeft = toMinimap(GraphPoint(rect.x, rect.y))
        return GraphRect(topLeft.x, topLeft.y, rect.width * scale, rect.height * scale)
    }
}

/** Alignment operations for a multi-selection. */
public enum class GraphAlign {
    LEFT,
    CENTER_X,
    RIGHT,
    TOP,
    CENTER_Y,
    BOTTOM,
    DISTRIBUTE_X,
    DISTRIBUTE_Y,
}

/** Pure graph transforms used by the edit session (also directly testable). */
public object VisualGraphTransforms {
    public fun align(
        graph: VisualGraph,
        nodeIds: Set<String>,
        align: GraphAlign,
    ): VisualGraph {
        val nodes = graph.nodes.filter { it.id in nodeIds }
        if (nodes.size < 2) return graph
        val rects = nodes.associate { it.id to VisualNodeGeometry.rect(it) }
        val bounds = rects.values.reduce { acc, next -> acc.union(next) }
        val moved =
            when (align) {
                GraphAlign.LEFT -> nodes.map { it.copy(x = bounds.x) }
                GraphAlign.RIGHT -> nodes.map { it.copy(x = bounds.right - rects.getValue(it.id).width) }
                GraphAlign.CENTER_X -> nodes.map { it.copy(x = bounds.centerX - rects.getValue(it.id).width / 2f) }
                GraphAlign.TOP -> nodes.map { it.copy(y = bounds.y) }
                GraphAlign.BOTTOM -> nodes.map { it.copy(y = bounds.bottom - rects.getValue(it.id).height) }
                GraphAlign.CENTER_Y -> nodes.map { it.copy(y = bounds.centerY - rects.getValue(it.id).height / 2f) }
                GraphAlign.DISTRIBUTE_X -> distribute(nodes, rects, bounds, horizontal = true)
                GraphAlign.DISTRIBUTE_Y -> distribute(nodes, rects, bounds, horizontal = false)
            }
        var result = graph
        for (node in moved) result = result.withNode(node)
        return result
    }

    private fun distribute(
        nodes: List<VisualNode>,
        rects: Map<String, GraphRect>,
        bounds: GraphRect,
        horizontal: Boolean,
    ): List<VisualNode> {
        if (nodes.size < 3) return nodes
        val sorted =
            if (horizontal) {
                nodes.sortedBy { rects.getValue(it.id).centerX }
            } else {
                nodes.sortedBy { rects.getValue(it.id).centerY }
            }
        val first = rects.getValue(sorted.first().id)
        val last = rects.getValue(sorted.last().id)
        val start = if (horizontal) first.centerX else first.centerY
        val end = if (horizontal) last.centerX else last.centerY
        val step = (end - start) / (sorted.size - 1)
        return sorted.mapIndexed { index, node ->
            val rect = rects.getValue(node.id)
            if (index == 0 || index == sorted.lastIndex) {
                node
            } else if (horizontal) {
                node.copy(x = start + step * index - rect.width / 2f)
            } else {
                node.copy(y = start + step * index - rect.height / 2f)
            }
        }
    }

    /** Snaps a coordinate to the grid when snapping is on. */
    public fun snap(
        value: Float,
        grid: Float,
        enabled: Boolean,
    ): Float = if (!enabled || grid <= 0f) value else kotlin.math.round(value / grid) * grid

    /** Nodes whose title, id, params or kind match [query] (find-in-graph). */
    public fun find(
        graph: VisualGraph,
        query: String,
    ): List<VisualNode> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return emptyList()
        return graph.nodes.filter { node ->
            val descriptor = VisualNodeCatalog.descriptor(node.kind)
            needle in node.id.lowercase() ||
                needle in descriptor.titleFor(node).lowercase() ||
                node.params.values.any { needle in it.lowercase() }
        }
    }
}

/** One undoable step: the graph before the edit plus its label. */
public data class GraphHistoryEntry(
    public val label: String,
    public val graph: VisualGraph,
    public val selection: Set<String>,
)

/**
 * Undoable editing session over one visual graph: selection, clipboard,
 * drag coalescing (a whole drag is one undo step) and labelled history for
 * the visual history panel. The GUI owns one of these per open graph.
 */
public class VisualGraphEditSession(
    initial: VisualGraph,
    private val historyLimit: Int = 100,
) {
    public var graph: VisualGraph = initial
        private set
    public var selection: Set<String> = emptySet()
        private set
    public var dirty: Boolean = false
        private set

    private val undoStack = ArrayDeque<GraphHistoryEntry>()
    private val redoStack = ArrayDeque<GraphHistoryEntry>()
    private var clipboard: Pair<VisualGraph, Set<String>>? = null
    private var dragSnapshot: GraphHistoryEntry? = null

    public val canUndo: Boolean get() = undoStack.isNotEmpty()
    public val canRedo: Boolean get() = redoStack.isNotEmpty()
    public val hasClipboard: Boolean get() = clipboard != null

    /** History oldest-first for the history panel (labels + current marker). */
    public fun historyLabels(): List<String> = undoStack.map { it.label }

    public fun redoLabels(): List<String> = redoStack.map { it.label }

    private fun pushUndo(label: String) {
        undoStack.addLast(GraphHistoryEntry(label, graph, selection))
        while (undoStack.size > historyLimit) undoStack.removeFirst()
        redoStack.clear()
    }

    private fun apply(
        label: String,
        next: VisualGraph,
        nextSelection: Set<String> = selection,
    ) {
        if (next === graph) return
        pushUndo(label)
        graph = next
        selection = nextSelection.filter { graph.node(it) != null }.toSet()
        dirty = true
    }

    public fun markSaved() {
        dirty = false
    }

    /** Replaces the whole graph (open file / parse Rotlang back). */
    public fun load(next: VisualGraph) {
        graph = next
        selection = emptySet()
        undoStack.clear()
        redoStack.clear()
        dirty = false
    }

    public fun select(
        nodeIds: Set<String>,
        additive: Boolean = false,
    ) {
        val valid = nodeIds.filter { graph.node(it) != null }.toSet()
        selection = if (additive) selection + valid else valid
    }

    public fun toggleSelect(nodeId: String) {
        selection = if (nodeId in selection) selection - nodeId else selection + nodeId
    }

    public fun selectAll() {
        selection = graph.nodes.map { it.id }.toSet()
    }

    public fun clearSelection() {
        selection = emptySet()
    }

    /** Adds a catalog node at ([x], [y]) and selects it. Returns its id. */
    public fun addNode(
        kind: VisualNodeKind,
        x: Float,
        y: Float,
    ): String {
        val node = VisualNodeCatalog.newNode(graph, kind, x, y)
        apply("Add ${VisualNodeCatalog.descriptor(kind).title}", graph.withNode(node), setOf(node.id))
        return node.id
    }

    public fun deleteSelection(): Int {
        if (selection.isEmpty()) return 0
        var next = graph
        for (id in selection) next = next.withoutNode(id)
        val count = selection.size
        apply(if (count == 1) "Delete node" else "Delete $count nodes", next, emptySet())
        return count
    }

    public fun deleteLink(link: VisualLink) {
        apply("Disconnect ${link.fromNode}.${link.fromPort}", graph.withoutLink(link))
    }

    /** Connects when the rules allow it; returns the verdict either way. */
    public fun connect(
        fromNode: String,
        fromPort: String,
        toNode: String,
        toPort: String,
    ): ConnectVerdict {
        val verdict = VisualConnectRules.check(graph, fromNode, fromPort, toNode, toPort)
        if (verdict is ConnectVerdict.Allowed) {
            apply(
                "Connect $fromNode.$fromPort → $toNode.$toPort",
                graph.withLink(VisualLink(fromNode, fromPort, toNode, toPort)),
            )
        }
        return verdict
    }

    /** Sets one parameter after catalog validation; returns error or null. */
    public fun setParam(
        nodeId: String,
        name: String,
        value: String,
    ): String? {
        val node = graph.node(nodeId) ?: return "Unknown node '$nodeId'"
        val spec = VisualNodeCatalog.descriptor(node.kind).params.firstOrNull { it.name == name }
        val error = spec?.validate(value)
        if (error != null) return error
        if (node.params[name] == value) return null
        apply(
            "Set ${spec?.label ?: name} of $nodeId",
            graph.withNode(node.copy(params = node.params + (name to value.trim()))),
        )
        return null
    }

    /** Begins a drag: moves until [endDrag] coalesce into one undo step. */
    public fun beginDrag() {
        dragSnapshot = GraphHistoryEntry("Move nodes", graph, selection)
    }

    public fun dragSelectionBy(
        dx: Float,
        dy: Float,
        snapGrid: Float = 0f,
    ) {
        if (selection.isEmpty()) return
        var next = graph
        for (id in selection) {
            val node = next.node(id) ?: continue
            val nx = VisualGraphTransforms.snap(node.x + dx, snapGrid, snapGrid > 0f)
            val ny = VisualGraphTransforms.snap(node.y + dy, snapGrid, snapGrid > 0f)
            next = next.movedNode(id, nx, ny)
        }
        graph = next
        dirty = true
    }

    public fun endDrag() {
        val snapshot = dragSnapshot ?: return
        dragSnapshot = null
        if (snapshot.graph !== graph) {
            undoStack.addLast(snapshot)
            while (undoStack.size > historyLimit) undoStack.removeFirst()
            redoStack.clear()
        }
    }

    public fun nudgeSelection(
        dx: Float,
        dy: Float,
    ) {
        if (selection.isEmpty()) return
        var next = graph
        for (id in selection) {
            val node = next.node(id) ?: continue
            next = next.movedNode(id, node.x + dx, node.y + dy)
        }
        apply("Nudge nodes", next)
    }

    public fun alignSelection(align: GraphAlign) {
        apply(
            "Align ${align.name.lowercase().replace('_', ' ')}",
            VisualGraphTransforms.align(graph, selection, align),
        )
    }

    public fun autoLayout() {
        apply("Auto-layout graph", graph.autoLayout())
    }

    public fun copySelection(): Int {
        if (selection.isEmpty()) return 0
        clipboard = graph to selection
        return selection.size
    }

    public fun cutSelection(): Int {
        val count = copySelection()
        if (count > 0) deleteSelection()
        return count
    }

    /** Pastes the clipboard offset from the original; selects the copies. */
    public fun paste(
        offsetX: Float = 48f,
        offsetY: Float = 48f,
    ): Set<String> {
        val (source, ids) = clipboard ?: return emptySet()
        val (next, mapping) = graph.pasteSubgraph(source, ids, "paste", offsetX, offsetY)
        val pasted = mapping.values.toSet()
        apply("Paste ${pasted.size} nodes", next, pasted)
        return pasted
    }

    public fun duplicateSelection(): Set<String> {
        if (copySelection() == 0) return emptySet()
        return paste()
    }

    public fun undo(): String? {
        val entry = undoStack.removeLastOrNull() ?: return null
        redoStack.addLast(GraphHistoryEntry(entry.label, graph, selection))
        graph = entry.graph
        selection = entry.selection.filter { graph.node(it) != null }.toSet()
        dirty = true
        return entry.label
    }

    public fun redo(): String? {
        val entry = redoStack.removeLastOrNull() ?: return null
        undoStack.addLast(GraphHistoryEntry(entry.label, graph, selection))
        graph = entry.graph
        selection = entry.selection.filter { graph.node(it) != null }.toSet()
        dirty = true
        return entry.label
    }

    /** Jumps [steps] back (negative) or forward (positive) in history. */
    public fun jumpHistory(steps: Int): Int {
        var done = 0
        if (steps < 0) {
            repeat(-steps) { if (undo() != null) done-- }
        } else {
            repeat(steps) { if (redo() != null) done++ }
        }
        return done
    }

    /** Generated Rotlang for the current graph (the preview's source). */
    public fun rotlangPreview(): String = VisualScriptCodegen.generate(graph)

    public fun issues(): List<VisualGraphIssue> = graph.validate()
}
