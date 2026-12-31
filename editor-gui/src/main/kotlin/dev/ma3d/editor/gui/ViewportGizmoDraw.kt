package dev.ma3d.editor.gui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import dev.ma3d.editor.GizmoMode

/**
 * Gizmo chrome drawn over the embedded viewport frame: axis lines with
 * mode-specific tips (translate dots, scale squares, rotate rings),
 * plane handles and the centre handle. Screen-space size comes from
 * [GizmoRig], so handles stay grabbable at any zoom.
 */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawGizmoRig(
    state: EditorGuiState,
    projector: Projector,
    rig: GizmoRig,
    palette: EditorPalette,
) {
    val active = state.viewportController.activeHandle
    val centreProjected = projector.project(rig.centre)
    if (!centreProjected.inFront) return
    drawGizmoPlaneHandles(projector, rig, palette, active)
    drawGizmoAxisHandles(projector, rig, palette, active)
    drawCircle(
        color = if (active == GizmoHandle.CENTER) palette.textPrimary else palette.accent,
        radius = if (active == GizmoHandle.CENTER) 6f else 4.5f,
        center = Offset(centreProjected.x, centreProjected.y),
    )
    drawCircle(
        color = palette.viewportBackground,
        radius = 2f,
        center = Offset(centreProjected.x, centreProjected.y),
    )
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawGizmoPlaneHandles(
    projector: Projector,
    rig: GizmoRig,
    palette: EditorPalette,
    active: GizmoHandle,
) {
    val planeColors =
        listOf(
            GizmoHandle.PLANE_XY to palette.axisZ,
            GizmoHandle.PLANE_XZ to palette.axisY,
            GizmoHandle.PLANE_YZ to palette.axisX,
        )
    for ((handle, color) in planeColors) {
        val planeCentre = rig.planeCentre(handle, projector) ?: continue
        val projected = projector.project(planeCentre)
        if (!projected.inFront) continue
        val half = if (handle == active) 8f else 6f
        drawRect(
            color = color.copy(alpha = if (handle == active) 0.85f else 0.45f),
            topLeft = Offset(projected.x - half, projected.y - half),
            size = Size(half * 2, half * 2),
        )
        drawRect(
            color = color,
            topLeft = Offset(projected.x - half, projected.y - half),
            size = Size(half * 2, half * 2),
            style = Stroke(width = if (handle == active) 2f else 1.2f),
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawGizmoAxisHandles(
    projector: Projector,
    rig: GizmoRig,
    palette: EditorPalette,
    active: GizmoHandle,
) {
    val axisColors =
        listOf(
            GizmoHandle.AXIS_X to palette.axisX,
            GizmoHandle.AXIS_Y to palette.axisY,
            GizmoHandle.AXIS_Z to palette.axisZ,
        )
    for ((handle, color) in axisColors) {
        val tip = rig.axisTip(handle, projector) ?: continue
        val isActive = handle == active
        drawProjectedLine(
            projector,
            rig.centre,
            tip,
            if (isActive) palette.textPrimary else color,
            strokeWidth = if (isActive) 3.6f else 2.4f,
        )
        val projectedTip = projector.project(tip)
        if (!projectedTip.inFront) continue
        when (rig.mode) {
            dev.ma3d.editor.GizmoMode.TRANSLATE ->
                drawCircle(
                    color = if (isActive) palette.textPrimary else color,
                    radius = if (isActive) 6f else 4.5f,
                    center = Offset(projectedTip.x, projectedTip.y),
                )
            dev.ma3d.editor.GizmoMode.SCALE ->
                drawRect(
                    color = if (isActive) palette.textPrimary else color,
                    topLeft = Offset(projectedTip.x - 5f, projectedTip.y - 5f),
                    size = Size(10f, 10f),
                )
            dev.ma3d.editor.GizmoMode.ROTATE ->
                drawCircle(
                    color = if (isActive) palette.textPrimary else color,
                    radius = if (isActive) 7f else 5.5f,
                    center = Offset(projectedTip.x, projectedTip.y),
                    style = Stroke(width = 2.2f),
                )
        }
    }
}
