// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import dev.ma3d.editor.PlayState
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Bitmap as SkiaBitmap

/**
 * Viewport panel: embedded rendered frame + editor overlay.
 *
 * The scene image comes from [ViewportBridge]'s frame source — the GPU
 * renderer once the integrator connects it, the deterministic software
 * rasterizer until then (and in headless captures). Editor chrome is
 * projected OVER the frame: selection/hover outlines, the three-axis
 * gizmo with plane handles, node labels, marquee rectangle and a frame
 * statistics readout with budget verdict.
 *
 * Input is real editor behaviour through [ViewportController]: raycast
 * click-pick (Ctrl toggle / Shift add), gizmo handle dragging with
 * multi-selection transforms as one undo step, Ctrl+drag marquee,
 * orbit/pan/dolly camera, hover highlighting.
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
            EditorIconButton(
                glyph = "◈",
                onClick = {
                    state.applyPreferences(
                        state.preferences.copy(showGizmos = !state.preferences.showGizmos),
                    )
                },
                selected = state.preferences.showGizmos,
            )
            EditorIconButton(glyph = "⌖", onClick = { state.frameSelection() })
        },
    ) {
        Box(modifier = Modifier.fillMaxSize().background(palette.viewportBackground)) {
            EmbeddedViewport(state)
            ViewportOverlay(state)
        }
    }
}

@Composable
private fun EmbeddedViewport(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    val density = LocalDensity.current.density
    val textMeasurer = rememberTextMeasurer()
    // Reading revision subscribes this viewport to every state change.
    @Suppress("UNUSED_EXPRESSION")
    state.revision
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val widthDp = maxWidth.value
        val heightDp = maxHeight.value
        if (widthDp <= 0f || heightDp <= 0f) return@BoxWithConstraints
        // Demand-driven frame render, keyed on size/camera/scene inside
        // the bridge. Synchronous so headless captures (ImageComposeScene)
        // always contain the embedded frame, never a blank first paint.
        state.viewportBridge.renderIfNeeded(state, widthDp, heightDp, density)
        val frame = state.viewportBridge.mailbox.latest
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .pointerInput(state) {
                        viewportPointerEvents(state)
                    },
        ) {
            if (frame != null) {
                val bitmap =
                    remember(frame.sequence, frame.widthPx, frame.heightPx) {
                        frame.toImageBitmap()
                    }
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = "Rendered viewport frame",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.FillBounds,
                    )
                }
            } else {
                // No frame yet (source failed): wireframe fallback so the
                // editor stays usable and the failure is visible in stats.
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawViewport(
                        state,
                        palette,
                        textMeasurer,
                        state.viewportController.previewOffset(),
                    )
                }
            }
            // Editor overlay projected over the frame.
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawViewportOverlay(state, palette, textMeasurer)
            }
            // Frame stats live here, after renderIfNeeded, so the first
            // composition already reports the frame it just rendered
            // (BoxWithConstraints subcomposes after sibling overlays).
            if (state.preferences.showFrameStats) {
                FrameStatsOverlay(
                    state = state,
                    modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
                )
            }
        }
    }
}

/**
 * Converts a rendered frame to a Compose bitmap through Skia raster
 * memory (BGRA premultiplied, the N32 layout). Null on conversion
 * failure — the caller keeps the previous visual instead of crashing.
 */
internal fun RenderedFrame.toImageBitmap(): ImageBitmap? {
    return try {
        val rgba = toRgbaBytes()
        val bgra = ByteArray(rgba.size)
        var offset = 0
        while (offset < rgba.size) {
            val r = rgba[offset].toInt() and 0xFF
            val g = rgba[offset + 1].toInt() and 0xFF
            val b = rgba[offset + 2].toInt() and 0xFF
            val a = rgba[offset + 3].toInt() and 0xFF
            bgra[offset] = (b * a / 255).toByte()
            bgra[offset + 1] = (g * a / 255).toByte()
            bgra[offset + 2] = (r * a / 255).toByte()
            bgra[offset + 3] = a.toByte()
            offset += 4
        }
        val bitmap = SkiaBitmap()
        bitmap.allocPixels(ImageInfo.makeN32Premul(widthPx, heightPx))
        if (!bitmap.installPixels(bgra)) return null
        bitmap.asComposeImageBitmap()
    } catch (e: RuntimeException) {
        null
    } catch (e: LinkageError) {
        null
    }
}

/** Raw pointer translation into [ViewportController] gestures. */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.viewportPointerEvents(state: EditorGuiState) {
    val controller = state.viewportController
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull() ?: continue
            val modifiers =
                ViewportModifiers(
                    ctrl =
                        event.keyboardModifiers.isCtrlPressed ||
                            event.keyboardModifiers.isMetaPressed,
                    shift = event.keyboardModifiers.isShiftPressed,
                    alt = event.keyboardModifiers.isAltPressed,
                )
            val width = size.width.toFloat()
            val height = size.height.toFloat()
            when (event.type) {
                PointerEventType.Scroll -> {
                    val delta = change.scrollDelta.y
                    if (delta != 0f) {
                        controller.onWheel(delta, modifiers)
                        change.consume()
                    }
                }
                PointerEventType.Press -> {
                    val button =
                        when {
                            event.buttons.isSecondaryPressed -> ViewportButton.SECONDARY
                            event.buttons.isTertiaryPressed -> ViewportButton.MIDDLE
                            else -> ViewportButton.PRIMARY
                        }
                    controller.onPointerDown(
                        change.position.x,
                        change.position.y,
                        button,
                        modifiers,
                        width,
                        height,
                    )
                    change.consume()
                }
                PointerEventType.Move -> {
                    if (change.pressed) {
                        controller.onPointerMove(change.position.x, change.position.y, width, height)
                        change.consume()
                    } else {
                        controller.updateHover(change.position.x, change.position.y, width, height)
                    }
                }
                PointerEventType.Release -> {
                    controller.onPointerUp(change.position.x, change.position.y, width, height)
                    change.consume()
                }
                else -> Unit
            }
        }
    }
}

/** Selection/hover outlines, gizmo, labels and marquee over the frame. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawViewportOverlay(
    state: EditorGuiState,
    palette: EditorPalette,
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
) {
    val projector = Projector(state.camera, size.width, size.height)
    val controller = state.viewportController
    val preview = controller.previewOffset()
    controller.hoverNode?.let { hover ->
        if (!state.isSelected(hover)) {
            drawNodeOutline(projector, hover, palette.info.copy(alpha = 0.8f), 1.2f, dashed = true)
        }
    }
    val primary = state.primarySelection()
    for (node in state.selection()) {
        if (node === state.session.scene.root) continue
        val isPrimary = node === primary
        drawNodeOutline(
            projector,
            node,
            if (isPrimary) palette.accent else palette.warning,
            if (isPrimary) 2f else 1.4f,
            dashed = !isPrimary,
            previewOffset = if (isPrimary) preview else null,
        )
    }
    val rig = controller.gizmoRig()
    if (rig != null) {
        drawGizmoRig(state, projector, rig, palette)
    }
    if (state.showLabels) {
        val positions = sceneWorldPositions(state.session.scene.root)
        drawNodeLabels(state, projector, palette, textMeasurer, positions, preview)
    }
    controller.marquee?.let { rect ->
        val topLeft = Offset(rect.left, rect.top)
        val rectSize = Size(rect.width, rect.height)
        drawRect(
            color = palette.accent.copy(alpha = 0.12f),
            topLeft = topLeft,
            size = rectSize,
        )
        drawRect(
            color = palette.accent,
            topLeft = topLeft,
            size = rectSize,
            style =
                Stroke(
                    width = 1.2f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f)),
                ),
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawNodeOutline(
    projector: Projector,
    node: dev.ma3d.core.SceneNode,
    color: Color,
    strokeWidth: Float,
    dashed: Boolean,
    previewOffset: dev.ma3d.math.Vec3? = null,
) {
    val offset = previewOffset ?: dev.ma3d.math.Vec3.ZERO
    val corners = nodeBoxCorners(node).map { projector.project(it + offset) }
    if (corners.none { it.inFront }) return
    val dash = if (dashed) PathEffect.dashPathEffect(floatArrayOf(6f, 4f)) else null
    for ((a, b) in cubeEdges) {
        val from = corners[a]
        val to = corners[b]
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

@Composable
private fun ViewportOverlay(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    Box(modifier = Modifier.fillMaxSize().padding(8.dp)) {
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
            BasicText(
                text = "Perspective ${formatFloat(state.camera.fovDegrees)}°",
                style = EditorTextStyles.bodySmall,
                maxLines = 1,
            )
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
            val selectionCount = state.selection().size
            if (selectionCount > 0) {
                Spacer(Modifier.width(8.dp))
                BasicText(
                    text =
                        if (selectionCount == 1) {
                            state.primarySelection()?.name ?: ""
                        } else {
                            "$selectionCount selected"
                        },
                    style = EditorTextStyles.bodySmall.copy(color = palette.warning),
                    maxLines = 1,
                )
            }
            if (state.snapEnabled) {
                Spacer(Modifier.width(8.dp))
                BasicText(
                    text = "snap ${formatFloat(state.preferences.snapStep)}",
                    style = EditorTextStyles.monoSmall.copy(color = palette.warning),
                    maxLines = 1,
                )
            }
            state.viewportController.dragDelta?.let { delta ->
                Spacer(Modifier.width(8.dp))
                BasicText(
                    text = "Δ ${formatVec3(delta)}",
                    style = EditorTextStyles.monoSmall.copy(color = palette.info),
                    maxLines = 1,
                )
            }
        }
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
private fun FrameStatsOverlay(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    val bridge = state.viewportBridge
    val frame = bridge.mailbox.latest
    val summary = FrameTimeStats.summarize(bridge.mailbox.frameTimes())
    val verdict =
        FrameTimeStats.verdict(summary.meanMillis, state.preferences.frameBudgetMillis)
    val verdictColor =
        when (verdict) {
            FrameTimeStats.BudgetVerdict.COMFORTABLE -> palette.success
            FrameTimeStats.BudgetVerdict.WITHIN_BUDGET -> palette.info
            FrameTimeStats.BudgetVerdict.OVER_BUDGET -> palette.warning
            FrameTimeStats.BudgetVerdict.SEVERE -> palette.error
        }
    Box(
        modifier =
            modifier
                .clip(RoundedCornerShape(3.dp))
                .background(palette.panelBackground.copy(alpha = 0.85f))
                .border(1.dp, palette.panelBorder, RoundedCornerShape(3.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        val text =
            when {
                bridge.lastError != null -> "frame error: ${bridge.lastError}"
                frame == null -> "no frame yet · ${bridge.source.name}"
                else ->
                    "${bridge.source.name} ${frame.widthPx}x${frame.heightPx} · " +
                        "${FrameProfilerModel.formatMillis(frame.stats.renderMillis)} ms · " +
                        "mean ${FrameProfilerModel.formatMillis(summary.meanMillis)} ms · " +
                        "${formatFloat(summary.fpsAtMean.toFloat())} fps · " +
                        "${frame.stats.drawCalls} draws · ${frame.stats.triangles} tris" +
                        if (bridge.mailbox.isStaleSize) " · resizing…" else ""
            }
        BasicText(
            text = text,
            style =
                EditorTextStyles.monoSmall.copy(
                    color = if (bridge.lastError != null) palette.error else verdictColor,
                ),
            maxLines = 1,
        )
    }
}
