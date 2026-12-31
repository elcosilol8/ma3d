package dev.ma3d.editor.gui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import dev.ma3d.core.SceneNode
import dev.ma3d.editor.GizmoMode
import dev.ma3d.math.Vec3

/** Draws the whole viewport scene for the current state. */
internal fun DrawScope.drawViewport(
    state: EditorGuiState,
    palette: EditorPalette,
    textMeasurer: TextMeasurer,
    dragPreview: Vec3?,
) {
    drawRect(color = palette.viewportBackground)
    val projector = Projector(state.camera, size.width, size.height)
    if (state.showGrid) {
        drawGroundGrid(projector, palette)
    }
    drawWorldAxes(projector, palette)

    val positions = sceneWorldPositions(state.session.scene.root)
    val selected = state.primarySelection()
    // Painter's algorithm: far nodes first so near boxes overlap correctly.
    val sorted =
        positions.sortedByDescending { (_, position) -> projector.project(position).depth }
    for ((node, position) in sorted) {
        val parent = node.parent
        if (parent != null) {
            drawProjectedLine(
                projector,
                parent.worldPosition(),
                position,
                palette.nodeLink,
                strokeWidth = 1f,
            )
        }
    }
    for ((node, position) in sorted) {
        val isSelected = state.isSelected(node)
        val isPrimary = node === selected
        val previewOffset = if (isPrimary && dragPreview != null) dragPreview else Vec3.ZERO
        drawNodeBox(projector, node, palette, isSelected, isPrimary, previewOffset)
        val projected = projector.project(position + previewOffset)
        if (projected.inFront) {
            drawCircle(
                color = if (isPrimary) palette.accent else palette.nodeWireframe,
                radius = if (isPrimary) 4f else 2.5f,
                center = Offset(projected.x, projected.y),
            )
        }
    }
    if (selected != null && selected !== state.session.scene.root) {
        val centre = selected.worldPosition() + (dragPreview ?: Vec3.ZERO)
        drawGizmo(projector, centre, state.tool(), palette)
    }
    if (state.showLabels) {
        drawNodeLabels(state, projector, palette, textMeasurer, positions, dragPreview)
    }
}

internal fun DrawScope.drawGroundGrid(
    projector: Projector,
    palette: EditorPalette,
) {
    for ((from, to, major) in groundGridSegments(extent = 12f, step = 1f, majorEvery = 4)) {
        drawProjectedLine(
            projector,
            from,
            to,
            if (major) palette.viewportGridMajor else palette.viewportGrid,
            strokeWidth = if (major) 1.2f else 0.7f,
        )
    }
}

internal fun DrawScope.drawWorldAxes(
    projector: Projector,
    palette: EditorPalette,
) {
    val length = 3f
    drawProjectedLine(projector, Vec3.ZERO, Vec3(length, 0f, 0f), palette.axisX, strokeWidth = 2f)
    drawProjectedLine(projector, Vec3.ZERO, Vec3(0f, length, 0f), palette.axisY, strokeWidth = 2f)
    drawProjectedLine(projector, Vec3.ZERO, Vec3(0f, 0f, length), palette.axisZ, strokeWidth = 2f)
}

internal fun DrawScope.drawNodeBox(
    projector: Projector,
    node: SceneNode,
    palette: EditorPalette,
    isSelected: Boolean,
    isPrimary: Boolean,
    previewOffset: Vec3,
) {
    if (node.parent == null) return // root has no meaningful box
    val corners = nodeBoxCorners(node).map { it + previewOffset }
    val projected = corners.map { projector.project(it) }
    if (projected.none { it.inFront }) return
    val worldScale = node.worldTransform().scale
    val isVolume = maxOf(worldScale.x, worldScale.y, worldScale.z) > 8f
    val color =
        when {
            isPrimary -> palette.accent
            isSelected -> palette.warning
            // Ground/fog volumes would dominate the view at full strength.
            isVolume -> palette.nodeWireframe.copy(alpha = 0.22f)
            else -> palette.nodeWireframe.copy(alpha = 0.75f)
        }
    val strokeWidth = if (isPrimary) 2f else 1.1f
    val dash =
        if (isSelected && !isPrimary) {
            PathEffect.dashPathEffect(floatArrayOf(6f, 4f))
        } else {
            null
        }
    for ((a, b) in cubeEdges) {
        val from = projected[a]
        val to = projected[b]
        if (!from.inFront || !to.inFront) continue
        drawLine(
            color = color,
            start = Offset(from.x, from.y),
            end = Offset(to.x, to.y),
            strokeWidth = strokeWidth,
            pathEffect = dash,
        )
    }
}

/** Three-axis gizmo at [centre], sized to stay readable at any depth. */
internal fun DrawScope.drawGizmo(
    projector: Projector,
    centre: Vec3,
    mode: GizmoMode,
    palette: EditorPalette,
) {
    val depth = projector.project(centre).depth
    val length = projector.worldPerPixel(depth) * 72f
    val axes =
        listOf(
            Triple(Vec3.UNIT_X, palette.axisX, "X"),
            Triple(Vec3.UNIT_Y, palette.axisY, "Y"),
            Triple(Vec3.UNIT_Z, palette.axisZ, "Z"),
        )
    for ((axis, color, _) in axes) {
        val tip = centre + axis * length
        drawProjectedLine(projector, centre, tip, color, strokeWidth = 2.4f)
        val projectedTip = projector.project(tip)
        if (projectedTip.inFront) {
            when (mode) {
                GizmoMode.TRANSLATE ->
                    drawCircle(
                        color = color,
                        radius = 4f,
                        center = Offset(projectedTip.x, projectedTip.y),
                    )
                GizmoMode.SCALE ->
                    drawRect(
                        color = color,
                        topLeft = Offset(projectedTip.x - 4f, projectedTip.y - 4f),
                        size =
                            androidx.compose.ui.geometry
                                .Size(8f, 8f),
                    )
                GizmoMode.ROTATE ->
                    drawCircle(
                        color = color,
                        radius = 5f,
                        center = Offset(projectedTip.x, projectedTip.y),
                        style = Stroke(width = 2f),
                    )
            }
        }
    }
}

internal fun DrawScope.drawNodeLabels(
    state: EditorGuiState,
    projector: Projector,
    palette: EditorPalette,
    textMeasurer: TextMeasurer,
    positions: List<Pair<SceneNode, Vec3>>,
    dragPreview: Vec3?,
) {
    val selected = state.primarySelection()
    for ((node, position) in positions) {
        if (node.parent == null) continue
        val depth = hierarchyDepth(node)
        val isPrimary = node === selected
        if (depth > 2 && !isPrimary) continue
        val offset = if (isPrimary && dragPreview != null) dragPreview else Vec3.ZERO
        val projected = projector.project(position + offset)
        if (!projected.inFront) continue
        if (projected.x < -40f || projected.x > size.width + 40f) continue
        if (projected.y < -20f || projected.y > size.height + 20f) continue
        val style =
            EditorTextStyles.viewportLabel.copy(
                color = if (isPrimary) palette.accent else palette.textSecondary,
            )
        val layout = textMeasurer.measure(node.name, style)
        val topLeft = Offset(projected.x + 7f, projected.y - layout.size.height - 4f)
        drawRect(
            color = palette.viewportBackground.copy(alpha = 0.72f),
            topLeft = Offset(topLeft.x - 3f, topLeft.y - 1f),
            size =
                androidx.compose.ui.geometry.Size(
                    layout.size.width + 6f,
                    layout.size.height + 2f,
                ),
        )
        drawText(
            textLayoutResult = layout,
            topLeft = topLeft,
        )
    }
}

private fun hierarchyDepth(node: SceneNode): Int {
    var depth = 0
    var cursor = node.parent
    while (cursor != null) {
        depth++
        cursor = cursor.parent
    }
    return depth
}

/** Draws one world-space segment, skipping segments behind the camera. */
internal fun DrawScope.drawProjectedLine(
    projector: Projector,
    from: Vec3,
    to: Vec3,
    color: Color,
    strokeWidth: Float,
) {
    val a = projector.project(from)
    val b = projector.project(to)
    if (!a.inFront || !b.inFront) return
    drawLine(
        color = color,
        start = Offset(a.x, a.y),
        end = Offset(b.x, b.y),
        strokeWidth = strokeWidth,
    )
}
