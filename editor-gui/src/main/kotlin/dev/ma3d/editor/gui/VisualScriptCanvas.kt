// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import dev.ma3d.editor.AccessibilityLabels
import dev.ma3d.editor.GraphPoint
import dev.ma3d.editor.GraphRect
import dev.ma3d.editor.MinimapTransform
import dev.ma3d.editor.PortType
import dev.ma3d.editor.VisualNodeCatalog
import dev.ma3d.editor.VisualNodeCategory
import dev.ma3d.editor.VisualNodeGeometry
import dev.ma3d.editor.WireCurve

/*
 * The visual-node canvas: grid, wires, nodes with typed ports, marquee,
 * wire-drag preview and minimap, all drawn from the pure geometry in
 * `dev.ma3d.editor` so what is drawn is exactly what hit-tests.
 *
 * Gestures: drag node = move (selection follows), drag port = wire,
 * drag empty canvas = marquee, right/middle-drag or Ctrl-drag = pan,
 * wheel = zoom at cursor, double-click empty = node palette,
 * Alt-click wire = disconnect, Shift-click = additive selection.
 */

/** Colour per port type, shared by ports, wires and the palette. */
public fun portTypeColor(
    palette: EditorPalette,
    type: PortType,
): Color =
    when (type) {
        PortType.EXEC -> palette.textPrimary
        PortType.BOOL -> Color(0xFFE06C5F)
        PortType.INT -> Color(0xFF6FA8D8)
        PortType.FLOAT -> Color(0xFF7BC47F)
        PortType.STRING -> Color(0xFFE8C468)
        PortType.ANY -> palette.textSecondary
    }

/** Header colour per node category (Godot/Blueprint-style colour coding). */
public fun categoryColor(
    palette: EditorPalette,
    category: VisualNodeCategory,
): Color =
    when (category) {
        VisualNodeCategory.EVENTS -> Color(0xFF7A3B2E)
        VisualNodeCategory.FLOW -> Color(0xFF3E4A6B)
        VisualNodeCategory.VARIABLES -> Color(0xFF5B4A2E)
        VisualNodeCategory.MATH -> Color(0xFF2E5B46)
        VisualNodeCategory.COMPARISON -> Color(0xFF4A2E5B)
        VisualNodeCategory.LOGIC -> Color(0xFF5B2E4A)
        VisualNodeCategory.TEXT -> Color(0xFF2E4A5B)
        VisualNodeCategory.CALLS -> Color(0xFF6B3E2E)
        VisualNodeCategory.LITERALS -> Color(0xFF3A3F4A)
    }.let { if (palette == Ma3dDarkPalette) it else it }

@Composable
public fun VisualScriptCanvas(
    state: VisualScriptGuiState,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    val textMeasurer = rememberTextMeasurer()
    // Reading revision subscribes this canvas to every state change.
    val revision = state.revision
    var viewportSize by remember { mutableStateOf(Size(1200f, 700f)) }
    val graph = state.session.graph
    val camera = state.camera

    Box(
        modifier =
            modifier
                .background(palette.viewportBackground)
                .semantics {
                    contentDescription =
                        AccessibilityLabels.panel(state.locale(), "visualScript") +
                        ", ${graph.nodes.size} nodes, ${graph.links.size} links"
                },
    ) {
        Canvas(
            modifier =
                Modifier
                    .fillMaxSize()
                    .onSizeChanged { viewportSize = Size(it.width.toFloat(), it.height.toFloat()) }
                    .visualTapGestures(state, revision)
                    .visualDragGestures(state, revision)
                    .visualScrollZoom(state, revision),
        ) {
            drawGraphCanvas(state, palette, textMeasurer, graph, size)
        }
        VisualMinimap(
            state = state,
            viewportWidth = viewportSize.width,
            viewportHeight = viewportSize.height,
            modifier =
                Modifier
                    .align(androidx.compose.ui.Alignment.BottomEnd)
                    .padding(10.dp),
        )
    }
}

private fun Modifier.visualTapGestures(
    state: VisualScriptGuiState,
    revision: Int,
): Modifier =
    pointerInput(revision) {
        detectTapGestures(
            onDoubleTap = { offset ->
                val point = screenToGraph(state, offset, size.width.toFloat(), size.height.toFloat())
                if (VisualNodeGeometry.nodeAt(state.session.graph, point) == null) {
                    state.openPalette(point)
                }
            },
            onTap = { offset ->
                val point = screenToGraph(state, offset, size.width.toFloat(), size.height.toFloat())
                val additive = state.shiftDown
                val alt = state.altDown
                if (alt) {
                    state.linkNear(point)?.let { state.deleteLink(it) }
                } else {
                    val node = VisualNodeGeometry.nodeAt(state.session.graph, point)
                    state.clickNode(node?.id, additive)
                }
            },
        )
    }

private fun Modifier.visualDragGestures(
    state: VisualScriptGuiState,
    revision: Int,
): Modifier =
    pointerInput(revision) {
        var mode: DragMode? = null
        var last = Offset.Zero
        var marqueeStart: GraphPoint? = null
        detectDragGestures(
            onDragStart = { offset ->
                last = offset
                val point = screenToGraph(state, offset, size.width.toFloat(), size.height.toFloat())
                val portHit =
                    VisualNodeGeometry.portAt(
                        state.session.graph,
                        point,
                        VisualNodeGeometry.PORT_HIT_RADIUS / state.camera.zoom,
                    )
                val node = VisualNodeGeometry.nodeAt(state.session.graph, point)
                mode =
                    when {
                        state.ctrlDown -> DragMode.PAN
                        portHit != null -> {
                            state.beginWireDrag(
                                portHit.nodeId,
                                portHit.port.name,
                                portHit.port.isInput,
                                point,
                            )
                            DragMode.WIRE
                        }
                        node != null -> {
                            if (node.id !in state.session.selection) {
                                state.clickNode(node.id, state.shiftDown)
                            }
                            state.beginNodeDrag()
                            DragMode.NODES
                        }
                        else -> {
                            marqueeStart = point
                            DragMode.MARQUEE
                        }
                    }
            },
            onDrag = { change, dragAmount ->
                change.consume()
                val point =
                    screenToGraph(
                        state,
                        change.position,
                        size.width.toFloat(),
                        size.height.toFloat(),
                    )
                when (mode) {
                    DragMode.PAN -> state.panBy(dragAmount.x, dragAmount.y)
                    DragMode.WIRE -> state.updateWireDrag(point)
                    DragMode.NODES ->
                        state.dragNodesBy(
                            dragAmount.x / state.camera.zoom,
                            dragAmount.y / state.camera.zoom,
                        )
                    DragMode.MARQUEE -> {
                        val start = marqueeStart
                        if (start != null) {
                            state.setMarquee(
                                GraphRect.between(start.x, start.y, point.x, point.y),
                            )
                        }
                    }
                    null -> Unit
                }
                last = change.position
            },
            onDragEnd = {
                when (mode) {
                    DragMode.WIRE -> {
                        val drag = state.wireDrag
                        val target =
                            if (drag == null) {
                                null
                            } else {
                                VisualNodeGeometry
                                    .portAt(
                                        state.session.graph,
                                        drag.cursor,
                                        VisualNodeGeometry.PORT_HIT_RADIUS / state.camera.zoom,
                                    )?.takeIf { it.port.isInput != drag.fromIsInput }
                            }
                        state.endWireDrag(target)
                    }
                    DragMode.NODES -> state.endNodeDrag()
                    DragMode.MARQUEE -> {
                        val rect = state.marquee
                        if (rect != null) {
                            state.marqueeSelect(
                                rect,
                                state.shiftDown,
                            )
                        }
                    }
                    else -> Unit
                }
                mode = null
                marqueeStart = null
            },
            onDragCancel = {
                if (mode == DragMode.WIRE) state.cancelWireDrag()
                if (mode == DragMode.NODES) state.endNodeDrag()
                state.setMarquee(null)
                mode = null
            },
        )
    }

private fun Modifier.visualScrollZoom(
    state: VisualScriptGuiState,
    revision: Int,
): Modifier =
    pointerInput(revision) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                if (event.type == PointerEventType.Scroll) {
                    val change = event.changes.firstOrNull() ?: continue
                    val delta = change.scrollDelta.y
                    if (delta != 0f) {
                        val factor = if (delta < 0f) 1.1f else 1f / 1.1f
                        state.zoomAt(
                            factor,
                            GraphPoint(change.position.x, change.position.y),
                            size.width.toFloat(),
                            size.height.toFloat(),
                        )
                    }
                }
            }
        }
    }

private enum class DragMode { PAN, WIRE, NODES, MARQUEE }

private fun screenToGraph(
    state: VisualScriptGuiState,
    offset: Offset,
    width: Float,
    height: Float,
): GraphPoint = state.camera.screenToGraph(GraphPoint(offset.x, offset.y), width, height)

/** Minimap: whole graph + viewport box; click/drag recentres the camera. */
@Composable
public fun VisualMinimap(
    state: VisualScriptGuiState,
    viewportWidth: Float,
    viewportHeight: Float,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    val graph = state.session.graph
    val bounds = VisualNodeGeometry.bounds(graph) ?: return
    val visible = state.camera.visibleRect(viewportWidth, viewportHeight)
    val mapWidth = 190f
    val mapHeight = 130f
    val transform = MinimapTransform(bounds, visible, mapWidth, mapHeight)
    Box(
        modifier =
            modifier
                .width(mapWidth.dp)
                .height(mapHeight.dp)
                .background(palette.panelBackground.copy(alpha = 0.92f), RoundedCornerShape(4.dp))
                .border(1.dp, palette.fieldBorder, RoundedCornerShape(4.dp))
                .semantics { contentDescription = state.text("visual.minimap") },
    ) {
        Canvas(
            modifier =
                Modifier
                    .fillMaxSize()
                    .pointerInput(state.revision) {
                        detectTapGestures { offset ->
                            val point = transform.toGraph(GraphPoint(offset.x, offset.y))
                            state.panBy(
                                (state.camera.centerX - point.x) * state.camera.zoom,
                                (state.camera.centerY - point.y) * state.camera.zoom,
                            )
                        }
                    },
        ) {
            for (link in graph.links) {
                val curve = WireCurve.of(graph, link) ?: continue
                val from = transform.toMinimap(curve.from)
                val to = transform.toMinimap(curve.to)
                drawLine(
                    color = palette.nodeLink,
                    start = Offset(from.x, from.y),
                    end = Offset(to.x, to.y),
                    strokeWidth = 1f,
                )
            }
            for (node in graph.nodes) {
                val rect = transform.rectToMinimap(VisualNodeGeometry.rect(node))
                val descriptor = VisualNodeCatalog.descriptor(node.kind)
                drawRoundRect(
                    color = categoryColor(palette, descriptor.category),
                    topLeft = Offset(rect.x, rect.y),
                    size = Size(rect.width.coerceAtLeast(3f), rect.height.coerceAtLeast(3f)),
                    cornerRadius = CornerRadius(2f, 2f),
                )
                if (node.id in state.session.selection) {
                    drawRoundRect(
                        color = palette.selectionBorder,
                        topLeft = Offset(rect.x, rect.y),
                        size = Size(rect.width.coerceAtLeast(3f), rect.height.coerceAtLeast(3f)),
                        cornerRadius = CornerRadius(2f, 2f),
                        style = Stroke(width = 1.5f),
                    )
                }
            }
            val viewRect = transform.rectToMinimap(visible)
            drawRect(
                color = palette.accent,
                topLeft = Offset(viewRect.x, viewRect.y),
                size = Size(viewRect.width, viewRect.height),
                style = Stroke(width = 1.5f),
            )
        }
        BasicText(
            text = state.text("visual.minimap"),
            style = EditorTextStyles.monoSmall,
            modifier = Modifier.offset(x = 6.dp, y = 4.dp),
            maxLines = 1,
        )
    }
}
