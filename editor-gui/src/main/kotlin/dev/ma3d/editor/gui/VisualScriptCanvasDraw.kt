// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import dev.ma3d.editor.GraphPoint
import dev.ma3d.editor.PortType
import dev.ma3d.editor.VisualGraph
import dev.ma3d.editor.VisualNode
import dev.ma3d.editor.VisualNodeCatalog
import dev.ma3d.editor.VisualNodeGeometry
import dev.ma3d.editor.VisualNodePorts
import dev.ma3d.editor.VisualPort
import dev.ma3d.editor.WireCurve

/*
 * Canvas drawing (grid, wires, nodes, ports) split out of
 * VisualScriptCanvas.kt; gestures and composition stay there.
 */

internal fun DrawScope.drawGraphCanvas(
    state: VisualScriptGuiState,
    palette: EditorPalette,
    textMeasurer: TextMeasurer,
    graph: VisualGraph,
    viewport: Size,
) {
    val camera = state.camera

    fun toScreen(point: GraphPoint): Offset {
        val screen = camera.graphToScreen(point, viewport.width, viewport.height)
        return Offset(screen.x, screen.y)
    }
    drawGrid(state, palette, viewport)
    // Wires under nodes.
    for (link in graph.links) {
        val curve = WireCurve.of(graph, link) ?: continue
        val source = graph.node(link.fromNode) ?: continue
        val port = VisualNodePorts.outputs(source).firstOrNull { it.name == link.fromPort }
        val color = portTypeColor(palette, port?.type ?: PortType.ANY)
        val selected = link.fromNode in state.session.selection || link.toNode in state.session.selection
        drawWire(curve, color, if (selected) 3f else 2f, camera.zoom) { toScreen(it) }
    }
    // Wire being dragged.
    val drag = state.wireDrag
    if (drag != null) {
        val anchor =
            VisualNodeGeometry.portAnchor(graph, drag.fromNode, drag.fromPort, drag.fromIsInput)
        if (anchor != null) {
            val curve =
                if (drag.fromIsInput) {
                    WireCurve(drag.cursor, anchor)
                } else {
                    WireCurve(anchor, drag.cursor)
                }
            drawWire(curve, palette.accent, 2.5f, camera.zoom) { toScreen(it) }
        }
    }
    // Nodes.
    val issueNodeIds =
        state
            .issues()
            .filter { it.isError }
            .mapNotNull { it.nodeId }
            .toSet()
    for (node in graph.nodes) {
        drawNode(
            state,
            palette,
            textMeasurer,
            node,
            selected = node.id in state.session.selection,
            hasError = node.id in issueNodeIds,
            breakpoint = state.debugger.hasBreakpoint(node.id),
        ) { toScreen(it) }
    }
    // Marquee.
    val marquee = state.marquee
    if (marquee != null) {
        val topLeft = toScreen(GraphPoint(marquee.x, marquee.y))
        drawRect(
            color = palette.accent.copy(alpha = 0.12f),
            topLeft = topLeft,
            size = Size(marquee.width * camera.zoom, marquee.height * camera.zoom),
        )
        drawRect(
            color = palette.accent,
            topLeft = topLeft,
            size = Size(marquee.width * camera.zoom, marquee.height * camera.zoom),
            style = Stroke(width = 1f),
        )
    }
}

internal fun DrawScope.drawGrid(
    state: VisualScriptGuiState,
    palette: EditorPalette,
    viewport: Size,
) {
    val camera = state.camera
    val visible = camera.visibleRect(viewport.width, viewport.height)
    val step = 20f
    var x = kotlin.math.floor(visible.x / step) * step
    while (x <= visible.right) {
        val screenX = camera.graphToScreen(GraphPoint(x, 0f), viewport.width, viewport.height).x
        val major = (x / (step * 5f)) == kotlin.math.floor(x / (step * 5f))
        drawLine(
            color = if (major) palette.viewportGridMajor else palette.viewportGrid,
            start = Offset(screenX, 0f),
            end = Offset(screenX, viewport.height),
            strokeWidth = 1f,
        )
        x += step
    }
    var y = kotlin.math.floor(visible.y / step) * step
    while (y <= visible.bottom) {
        val screenY = camera.graphToScreen(GraphPoint(0f, y), viewport.width, viewport.height).y
        val major = (y / (step * 5f)) == kotlin.math.floor(y / (step * 5f))
        drawLine(
            color = if (major) palette.viewportGridMajor else palette.viewportGrid,
            start = Offset(0f, screenY),
            end = Offset(viewport.width, screenY),
            strokeWidth = 1f,
        )
        y += step
    }
}

internal fun DrawScope.drawWire(
    curve: WireCurve,
    color: Color,
    width: Float,
    zoom: Float,
    toScreen: (GraphPoint) -> Offset,
) {
    val path = Path()
    val start = toScreen(curve.from)
    val c1 = toScreen(curve.control1)
    val c2 = toScreen(curve.control2)
    val end = toScreen(curve.to)
    path.moveTo(start.x, start.y)
    path.cubicTo(c1.x, c1.y, c2.x, c2.y, end.x, end.y)
    drawPath(path, color.copy(alpha = 0.35f), style = Stroke(width = width * 2.2f * zoom.coerceAtLeast(0.6f)))
    drawPath(path, color, style = Stroke(width = width * zoom.coerceAtLeast(0.6f)))
}

internal fun DrawScope.drawNode(
    state: VisualScriptGuiState,
    palette: EditorPalette,
    textMeasurer: TextMeasurer,
    node: VisualNode,
    selected: Boolean,
    hasError: Boolean,
    breakpoint: Boolean,
    toScreen: (GraphPoint) -> Offset,
) {
    val zoom = state.camera.zoom
    val rect = VisualNodeGeometry.rect(node)
    val topLeft = toScreen(GraphPoint(rect.x, rect.y))
    val size = Size(rect.width * zoom, rect.height * zoom)
    val descriptor = VisualNodeCatalog.descriptor(node.kind)
    val corner = CornerRadius(6f * zoom, 6f * zoom)
    // Shadow + body.
    drawRoundRect(
        color = Color.Black.copy(alpha = 0.35f),
        topLeft = topLeft + Offset(2f, 3f),
        size = size,
        cornerRadius = corner,
    )
    drawRoundRect(color = palette.panelBackground, topLeft = topLeft, size = size, cornerRadius = corner)
    // Header.
    val headerHeight = VisualNodeGeometry.HEADER_HEIGHT * zoom
    drawRoundRect(
        color = categoryColor(palette, descriptor.category),
        topLeft = topLeft,
        size = Size(size.width, headerHeight),
        cornerRadius = corner,
    )
    drawRect(
        color = categoryColor(palette, descriptor.category),
        topLeft = topLeft + Offset(0f, headerHeight - corner.y),
        size = Size(size.width, corner.y),
    )
    // Border: selection wins, then error, then default.
    val borderColor =
        when {
            selected -> palette.selectionBorder
            hasError -> palette.error
            else -> palette.fieldBorder
        }
    drawRoundRect(
        color = borderColor,
        topLeft = topLeft,
        size = size,
        cornerRadius = corner,
        style = Stroke(width = if (selected) 2f else 1f),
    )
    // Title + subtitle.
    val titleStyle =
        EditorTextStyles.bodySmall.copy(
            color = Color.White,
            fontSize = EditorTextStyles.bodySmall.fontSize * zoom.coerceIn(0.7f, 1.15f),
        )
    val titleLayout = textMeasurer.measure(descriptor.titleFor(node), titleStyle)
    drawText(
        textLayoutResult = titleLayout,
        topLeft = topLeft + Offset(10f * zoom, (headerHeight - titleLayout.size.height) / 2f),
    )
    if (breakpoint) {
        drawCircle(
            color = palette.error,
            radius = 5f * zoom,
            center = topLeft + Offset(size.width - 14f * zoom, headerHeight / 2f),
        )
    }
    // Ports with labels.
    val graph = state.session.graph
    for (port in VisualNodePorts.inputs(node) + VisualNodePorts.outputs(node)) {
        drawPort(state, palette, textMeasurer, node, port, graph, toScreen)
    }
}

internal fun DrawScope.drawPort(
    state: VisualScriptGuiState,
    palette: EditorPalette,
    textMeasurer: TextMeasurer,
    node: VisualNode,
    port: VisualPort,
    graph: VisualGraph,
    toScreen: (GraphPoint) -> Offset,
) {
    val zoom = state.camera.zoom
    val anchor = VisualNodeGeometry.portAnchor(node, port)
    val center = toScreen(anchor)
    val connected =
        if (port.isInput) {
            graph.linkInto(node.id, port.name) != null
        } else {
            graph.linkFrom(node.id, port.name) != null
        }
    val color = portTypeColor(palette, port.type)
    val radius = VisualNodeGeometry.PORT_RADIUS * zoom
    if (port.type == PortType.EXEC) {
        // Exec ports are triangles pointing right (flow direction).
        val path = Path()
        path.moveTo(center.x - radius, center.y - radius)
        path.lineTo(center.x + radius, center.y)
        path.lineTo(center.x - radius, center.y + radius)
        path.close()
        if (connected) {
            drawPath(path, color)
        } else {
            drawPath(path, color, style = Stroke(width = 1.5f))
        }
    } else {
        drawCircle(color = palette.panelBackground, radius = radius, center = center)
        drawCircle(color = color, radius = radius, center = center, style = Stroke(width = 2f))
        if (connected) drawCircle(color = color, radius = radius * 0.45f, center = center)
    }
    val labelStyle =
        EditorTextStyles.monoSmall.copy(
            color = palette.textSecondary,
            fontSize = EditorTextStyles.monoSmall.fontSize * zoom.coerceIn(0.7f, 1.1f),
        )
    val layout = textMeasurer.measure(port.name, labelStyle)
    val labelX =
        if (port.isInput) {
            center.x + radius + 5f * zoom
        } else {
            center.x - radius - 5f * zoom - layout.size.width
        }
    drawText(
        textLayoutResult = layout,
        topLeft = Offset(labelX, center.y - layout.size.height / 2f),
    )
}
