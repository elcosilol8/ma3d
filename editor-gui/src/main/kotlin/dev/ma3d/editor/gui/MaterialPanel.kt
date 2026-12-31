// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ma3d.editor.GraphNode
import dev.ma3d.editor.GraphNodeKind
import dev.ma3d.editor.GraphValue
import dev.ma3d.editor.MaterialGraph

/**
 * Material graph panel: node canvas over the editor module's
 * [MaterialGraph], with bezier links, click-to-select and a readout of the
 * evaluated PBR outputs.
 *
 * Node positions come from [DemoScene.materialNodePositions] (deterministic
 * layered layout by input depth). Evaluation uses the graph's own evaluator,
 * so the albedo swatch and roughness/metallic values are the model's real
 * outputs, not a GUI-side approximation.
 */
@Composable
public fun MaterialPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    EditorPanelChrome(
        title = EditorPanel.Material.title,
        modifier = modifier,
        showHeader = showHeader,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            MaterialOutputsBar(state)
            EditorDivider()
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                MaterialCanvas(state)
                val selectedId = state.selectedMaterialNode
                val selected = selectedId?.let { state.materialGraph.node(it) }
                if (selected != null) {
                    MaterialNodeInspector(
                        node = selected,
                        modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun MaterialOutputsBar(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    val outputs = state.materialGraph.evaluate()
    val albedo = outputs.albedo
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(30.dp)
                .background(palette.insetBackground)
                .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier =
                Modifier
                    .width(22.dp)
                    .height(16.dp)
                    .background(
                        Color(
                            red = albedo.x.toFloat().coerceIn(0f, 1f),
                            green = albedo.y.toFloat().coerceIn(0f, 1f),
                            blue = albedo.z.toFloat().coerceIn(0f, 1f),
                        ),
                    ),
        )
        Spacer(Modifier.width(8.dp))
        BasicText(
            text =
                "albedo (${formatFloat(albedo.x.toFloat())}, ${formatFloat(albedo.y.toFloat())}, " +
                    "${formatFloat(albedo.z.toFloat())})",
            style = EditorTextStyles.mono,
            maxLines = 1,
        )
        Spacer(Modifier.width(14.dp))
        BasicText(
            text = "roughness ${formatFloat(outputs.roughness.toFloat())}",
            style = EditorTextStyles.mono,
            maxLines = 1,
        )
        Spacer(Modifier.width(14.dp))
        BasicText(
            text = "metallic ${formatFloat(outputs.metallic.toFloat())}",
            style = EditorTextStyles.mono,
            maxLines = 1,
        )
        Spacer(Modifier.weight(1f))
        PanelBadge(
            text = "${state.materialGraph.nodeCount} nodes",
            color = palette.info,
        )
        Spacer(Modifier.width(6.dp))
        PanelBadge(
            text = if (state.materialGraph.hasCycle()) "cycle!" else "acyclic",
            color = if (state.materialGraph.hasCycle()) palette.error else palette.success,
        )
    }
}

@Composable
private fun MaterialNodeInspector(
    node: GraphNode,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    Column(
        modifier =
            modifier
                .width(190.dp)
                .background(palette.panelBackground.copy(alpha = 0.95f))
                .padding(8.dp),
    ) {
        BasicText(
            text = "#${node.id} ${node.kind.name}",
            style = EditorTextStyles.title,
            maxLines = 1,
        )
        Spacer(Modifier.height(4.dp))
        if (node.inputs.isEmpty()) {
            BasicText(text = "inputs: none", style = EditorTextStyles.secondary, maxLines = 1)
        } else {
            BasicText(
                text = "inputs: ${node.inputs.joinToString(", ") { "#$it" }}",
                style = EditorTextStyles.mono,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        for ((name, value) in node.parameters.entries.sortedBy { it.key }) {
            Row(modifier = Modifier.fillMaxWidth()) {
                FieldLabel(text = name, modifier = Modifier.weight(1f))
                BasicText(
                    text = formatFloat(value.toFloat()),
                    style = EditorTextStyles.mono,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun MaterialCanvas(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    val textMeasurer = rememberTextMeasurer()
    val positions = DemoScene.materialNodePositions(state.materialGraph)
    @Suppress("UNUSED_EXPRESSION")
    state.revision
    Canvas(
        modifier =
            Modifier
                .fillMaxSize()
                .background(palette.insetBackground)
                .pointerInput(state, positions) {
                    detectTapGestures { offset ->
                        val hit =
                            positions.entries.firstOrNull { (_, position) ->
                                offset.x >= position.first &&
                                    offset.x <= position.first + NODE_WIDTH &&
                                    offset.y >= position.second &&
                                    offset.y <= position.second + NODE_HEIGHT
                            }
                        state.selectMaterialNode(hit?.key)
                    }
                },
    ) {
        drawMaterialGraph(state, palette, textMeasurer, positions)
    }
}

private const val NODE_WIDTH: Float = 150f
private const val NODE_HEIGHT: Float = 56f
private const val NODE_HEADER: Float = 20f

private fun DrawScope.drawMaterialGraph(
    state: EditorGuiState,
    palette: EditorPalette,
    textMeasurer: TextMeasurer,
    positions: Map<Int, Pair<Float, Float>>,
) {
    drawRect(color = palette.insetBackground)
    // Dot grid background.
    var gridX = 12f
    while (gridX < size.width) {
        var gridY = 12f
        while (gridY < size.height) {
            drawCircle(
                color = palette.viewportGrid,
                radius = 1.4f,
                center = Offset(gridX, gridY),
            )
            gridY += 24f
        }
        gridX += 24f
    }
    val graph = state.materialGraph
    val nodes = graph.evaluationOrder().mapNotNull { graph.node(it) }
    // Links first, under the nodes.
    for (node in nodes) {
        val target = positions[node.id] ?: continue
        node.inputs.forEachIndexed { slot, inputId ->
            val source = positions[inputId] ?: return@forEachIndexed
            val from = Offset(source.first + NODE_WIDTH, source.second + NODE_HEIGHT / 2f)
            val to =
                Offset(
                    target.first,
                    target.second + NODE_HEADER + 10f + slot * 14f,
                )
            drawBezierLink(from, to, palette.nodeLink)
            drawCircle(color = palette.info, radius = 3.5f, center = from)
            drawCircle(color = palette.info, radius = 3.5f, center = to)
        }
    }
    for (node in nodes) {
        val position = positions[node.id] ?: continue
        drawMaterialNode(state, palette, textMeasurer, node, position)
    }
}

private fun DrawScope.drawBezierLink(
    from: Offset,
    to: Offset,
    color: Color,
) {
    val bend = (kotlin.math.abs(to.x - from.x) * 0.5f).coerceAtLeast(30f)
    val path =
        Path().apply {
            moveTo(from.x, from.y)
            cubicTo(from.x + bend, from.y, to.x - bend, to.y, to.x, to.y)
        }
    drawPath(path = path, color = color, style = Stroke(width = 1.8f))
}

private fun DrawScope.drawMaterialNode(
    state: EditorGuiState,
    palette: EditorPalette,
    textMeasurer: TextMeasurer,
    node: GraphNode,
    position: Pair<Float, Float>,
) {
    val selected = state.selectedMaterialNode == node.id
    val topLeft = Offset(position.first, position.second)
    val headerColor = nodeKindColor(node.kind, palette)
    drawRoundRect(
        color = palette.panelBackground,
        topLeft = topLeft,
        size = Size(NODE_WIDTH, NODE_HEIGHT),
        cornerRadius = CornerRadius(5f, 5f),
    )
    drawRoundRect(
        color = headerColor.copy(alpha = 0.85f),
        topLeft = topLeft,
        size = Size(NODE_WIDTH, NODE_HEADER),
        cornerRadius = CornerRadius(5f, 5f),
    )
    drawRect(
        color = headerColor.copy(alpha = 0.85f),
        topLeft = Offset(topLeft.x, topLeft.y + NODE_HEADER - 5f),
        size = Size(NODE_WIDTH, 5f),
    )
    drawRoundRect(
        color = if (selected) palette.accent else palette.fieldBorder,
        topLeft = topLeft,
        size = Size(NODE_WIDTH, NODE_HEIGHT),
        cornerRadius = CornerRadius(5f, 5f),
        style = Stroke(width = if (selected) 2f else 1f),
    )
    val title =
        textMeasurer.measure(
            "#${node.id} ${node.kind.name}",
            EditorTextStyles.bodySmall.copy(color = palette.accentText),
        )
    drawText(
        textLayoutResult = title,
        topLeft = Offset(topLeft.x + 7f, topLeft.y + (NODE_HEADER - title.size.height) / 2f),
    )
    val summary =
        textMeasurer.measure(
            nodeParameterSummary(node),
            EditorTextStyles.monoSmall,
        )
    drawText(
        textLayoutResult = summary,
        topLeft = Offset(topLeft.x + 7f, topLeft.y + NODE_HEADER + 6f),
    )
    // Colour swatch for COLOR nodes.
    if (node.kind == GraphNodeKind.COLOR) {
        val r = (node.parameters["r"] ?: 0.0).toFloat().coerceIn(0f, 1f)
        val g = (node.parameters["g"] ?: 0.0).toFloat().coerceIn(0f, 1f)
        val b = (node.parameters["b"] ?: 0.0).toFloat().coerceIn(0f, 1f)
        drawRoundRect(
            color = Color(r, g, b),
            topLeft = Offset(topLeft.x + NODE_WIDTH - 30f, topLeft.y + NODE_HEADER + 6f),
            size = Size(22f, 16f),
            cornerRadius = CornerRadius(3f, 3f),
        )
    }
}

private fun nodeKindColor(
    kind: GraphNodeKind,
    palette: EditorPalette,
): Color =
    when (kind) {
        GraphNodeKind.COLOR -> palette.warning
        GraphNodeKind.CONSTANT -> palette.info
        GraphNodeKind.ADD, GraphNodeKind.MULTIPLY -> palette.success
        GraphNodeKind.MIX, GraphNodeKind.CLAMP -> palette.accent
        else -> palette.textSecondary
    }

/** One-line parameter summary drawn inside a material node. */
public fun nodeParameterSummary(node: GraphNode): String {
    if (node.parameters.isEmpty()) {
        return if (node.inputs.isEmpty()) "—" else "${node.inputs.size} input(s)"
    }
    return node.parameters.entries
        .sortedBy { it.key }
        .joinToString("  ") { (name, value) -> "$name=${formatFloat(value.toFloat())}" }
}

/** Human-readable graph value for readouts. */
public fun formatGraphValue(value: GraphValue): String =
    when (value) {
        is GraphValue.Scalar -> formatFloat(value.value.toFloat())
        is GraphValue.Vec3Value ->
            "(${formatFloat(value.x.toFloat())}, ${formatFloat(value.y.toFloat())}, " +
                "${formatFloat(value.z.toFloat())})"
        else -> value.toString()
    }
