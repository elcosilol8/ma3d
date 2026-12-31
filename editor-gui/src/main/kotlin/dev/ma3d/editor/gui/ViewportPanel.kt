// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import dev.ma3d.editor.GizmoAxis
import dev.ma3d.editor.GizmoMode
import dev.ma3d.editor.PlayState
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs

/**
 * Viewport panel: software-projected scene view on a Compose [Canvas].
 *
 * This is the placeholder renderer until the GPU viewport lands: it draws
 * the ground grid, world axes, every node as a wireframe box under its world
 * transform, parent/child links, selection highlight and a three-axis
 * gizmo. Interaction is real editor behaviour:
 * - click picks the nearest node centre,
 * - dragging empty space orbits, Shift+drag pans, wheel dollies,
 * - dragging the selected node applies the active gizmo tool and commits
 *   as a single undoable command on release.
 */
@Composable
public fun ViewportPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    EditorPanelChrome(
        title = EditorPanel.Viewport.title,
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            EditorIconButton(glyph = "▦", onClick = { state.toggleGrid() }, selected = state.showGrid)
            EditorIconButton(glyph = "Aa", onClick = { state.toggleLabels() }, selected = state.showLabels)
            EditorIconButton(glyph = "⌖", onClick = { state.frameSelection() })
        },
    ) {
        Box(modifier = Modifier.fillMaxSize().background(palette.viewportBackground)) {
            ViewportCanvas(state)
            ViewportOverlay(state)
        }
    }
}

@Composable
private fun ViewportOverlay(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    Box(modifier = Modifier.fillMaxSize().padding(8.dp)) {
        // Top-left: view + tool readout.
        Row(
            modifier =
                Modifier
                    .align(Alignment.TopStart)
                    .clip(RoundedCornerShape(3.dp))
                    .background(palette.panelBackground.copy(alpha = 0.85f))
                    .border(1.dp, palette.panelBorder, RoundedCornerShape(3.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(text = "Perspective", style = EditorTextStyles.bodySmall, maxLines = 1)
            Spacer(Modifier.width(8.dp))
            BasicText(
                text =
                    state
                        .tool()
                        .name
                        .lowercase()
                        .replaceFirstChar { it.uppercase() },
                style = EditorTextStyles.bodySmall.copy(color = palette.accent),
                maxLines = 1,
            )
            if (state.snapEnabled) {
                Spacer(Modifier.width(8.dp))
                BasicText(
                    text = "snap 0.25",
                    style = EditorTextStyles.monoSmall.copy(color = palette.warning),
                    maxLines = 1,
                )
            }
        }
        // Top-right: play state badge.
        val playing = state.session.playState == PlayState.Playing
        Row(
            modifier =
                Modifier
                    .align(Alignment.TopEnd)
                    .clip(RoundedCornerShape(3.dp))
                    .background(
                        if (playing) {
                            palette.playActive.copy(alpha = 0.2f)
                        } else {
                            palette.panelBackground.copy(alpha = 0.85f)
                        },
                    ).border(
                        1.dp,
                        if (playing) palette.playActive else palette.panelBorder,
                        RoundedCornerShape(3.dp),
                    ).padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = if (playing) "▶ Playing" else "■ Edit mode",
                style =
                    EditorTextStyles.bodySmall.copy(
                        color = if (playing) palette.playActive else palette.textSecondary,
                    ),
                maxLines = 1,
            )
        }
        // Bottom-left: gesture hints.
        BasicText(
            text = "drag: orbit · shift+drag: pan · wheel: dolly · drag node: move · F: frame",
            style = EditorTextStyles.monoSmall,
            modifier = Modifier.align(Alignment.BottomStart),
            maxLines = 1,
        )
        // Bottom-right: camera readout.
        val camera = state.camera
        BasicText(
            text =
                "yaw ${formatFloat(camera.yawDegrees)}°  pitch ${formatFloat(camera.pitchDegrees)}°  " +
                    "dist ${formatFloat(camera.distance)}",
            style = EditorTextStyles.monoSmall,
            modifier = Modifier.align(Alignment.BottomEnd),
            maxLines = 1,
        )
    }
}

@Composable
private fun ViewportCanvas(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    val textMeasurer = rememberTextMeasurer()
    var dragPreview by remember { mutableStateOf<Vec3?>(null) }
    // Reading revision subscribes this canvas to every state change.
    @Suppress("UNUSED_EXPRESSION")
    state.revision
    Canvas(
        modifier =
            Modifier
                .fillMaxSize()
                .pointerInput(state) {
                    viewportGestures(state) { preview -> dragPreview = preview }
                },
    ) {
        drawViewport(state, palette, textMeasurer, dragPreview)
    }
}

/**
 * Pointer handling for the viewport, written against the raw pointer-event
 * scope so click-pick, orbit, pan, dolly and gizmo drag share one state
 * machine with a movement threshold separating clicks from drags.
 */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.viewportGestures(
    state: EditorGuiState,
    onPreview: (Vec3?) -> Unit,
) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent()
            if (handleViewportScroll(state, event)) continue
            val down = event.changes.firstOrNull() ?: continue
            if (!down.pressed || down.previousPressed) continue
            val startPosition = down.position
            val shift = event.keyboardModifiers.isShiftPressed
            val projector = Projector(state.camera, size.width.toFloat(), size.height.toFloat())
            val nodes = sceneWorldPositions(state.session.scene.root)
            val picked = pickNode(projector, nodes, startPosition.x, startPosition.y)
            val selected = state.primarySelection()
            val draggingNode =
                !shift && picked != null && picked === selected && picked !== state.session.scene.root
            val startTransform: Transform? = if (draggingNode) selected?.localTransform else null
            val selectedDepth =
                selected?.let { projector.project(it.worldPosition()).depth } ?: state.camera.distance
            var lastPosition = startPosition
            var totalDelta = Offset.Zero
            var moved = false
            var released = false
            while (!released) {
                val moveEvent = awaitPointerEvent()
                val change = moveEvent.changes.firstOrNull() ?: break
                if (!change.pressed) {
                    released = true
                    break
                }
                val delta = change.position - lastPosition
                lastPosition = change.position
                totalDelta += delta
                if (abs(totalDelta.x) + abs(totalDelta.y) > CLICK_THRESHOLD_PX) {
                    moved = true
                }
                if (!moved) continue
                applyViewportDrag(
                    state,
                    projector,
                    selectedDepth,
                    delta,
                    totalDelta,
                    draggingNode && startTransform != null,
                    shift,
                    onPreview,
                )
                change.consume()
            }
            finishViewportGesture(
                state,
                projector,
                selectedDepth,
                totalDelta,
                moved,
                draggingNode,
                startTransform,
                picked,
            )
            onPreview(null)
        }
    }
}

/** Wheel dolly; returns true when [event] was a scroll event. */
private fun handleViewportScroll(
    state: EditorGuiState,
    event: androidx.compose.ui.input.pointer.PointerEvent,
): Boolean {
    if (event.type != PointerEventType.Scroll) return false
    val delta =
        event.changes
            .firstOrNull()
            ?.scrollDelta
            ?.y ?: 0f
    if (delta != 0f) {
        state.setCamera(state.camera.dolly(if (delta > 0f) 1.12f else 0.89f))
        event.changes.forEach { it.consume() }
    }
    return true
}

/** Applies one drag step: node preview, camera pan, or camera orbit. */
private fun applyViewportDrag(
    state: EditorGuiState,
    projector: Projector,
    selectedDepth: Float,
    delta: Offset,
    totalDelta: Offset,
    draggingNode: Boolean,
    shift: Boolean,
    onPreview: (Vec3?) -> Unit,
) {
    when {
        draggingNode ->
            onPreview(
                screenDragToWorld(projector, selectedDepth, totalDelta.x, totalDelta.y),
            )
        shift -> {
            val scale = projector.worldPerPixel(state.camera.distance)
            state.setCamera(state.camera.pan(-delta.x * scale, delta.y * scale))
        }
        else ->
            state.setCamera(
                state.camera.orbit(-delta.x * ORBIT_DEGREES_PER_PX, delta.y * ORBIT_DEGREES_PER_PX),
            )
    }
}

/** Commits a finished gesture: click-pick, or one gizmo command per drag. */
private fun finishViewportGesture(
    state: EditorGuiState,
    projector: Projector,
    selectedDepth: Float,
    totalDelta: Offset,
    moved: Boolean,
    draggingNode: Boolean,
    startTransform: Transform?,
    picked: dev.ma3d.core.SceneNode?,
) {
    if (!moved) {
        if (picked != null) {
            state.selectNode(picked)
        } else {
            state.clearSelection()
        }
        return
    }
    if (!draggingNode || startTransform == null) return
    val worldDelta = screenDragToWorld(projector, selectedDepth, totalDelta.x, totalDelta.y)
    val gizmoDelta =
        when (state.tool()) {
            GizmoMode.TRANSLATE -> worldDelta
            GizmoMode.ROTATE -> Vec3(0f, -totalDelta.x * 0.01f, 0f)
            GizmoMode.SCALE ->
                Vec3(
                    -totalDelta.y * 0.005f,
                    -totalDelta.y * 0.005f,
                    -totalDelta.y * 0.005f,
                )
        }
    state.gizmoDrag(startTransform, GizmoAxis.FREE, gizmoDelta)
}

private const val CLICK_THRESHOLD_PX: Float = 4f
private const val ORBIT_DEGREES_PER_PX: Float = 0.35f
