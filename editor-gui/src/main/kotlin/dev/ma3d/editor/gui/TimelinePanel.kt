// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import dev.ma3d.editor.Timeline

/**
 * Timeline panel: tracks, clips, markers, curve preview and a scrubbable
 * playhead over the editor module's [Timeline] model.
 *
 * The ruler/track area is one canvas; clicking or dragging in it seeks the
 * playhead through [EditorGuiState.seekTimeline]. Clip colours cycle through
 * a fixed palette by track index so captures are deterministic.
 */
@Composable
public fun TimelinePanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    EditorPanelChrome(
        title = EditorPanel.Timeline.title,
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            EditorIconButton(
                glyph = if (state.timeline.playing) "❚❚" else "▶",
                onClick = { state.toggleTimelinePlaying() },
                selected = state.timeline.playing,
            )
            EditorIconButton(glyph = "|◀", onClick = { state.seekTimeline(0.0) })
            EditorIconButton(
                glyph = "▶|",
                onClick = { state.seekTimeline(state.timeline.durationSeconds) },
            )
        },
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(26.dp)
                        .background(palette.insetBackground)
                        .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text =
                        "t = ${formatSeconds(state.timeline.playheadSeconds)} / " +
                            formatSeconds(state.timeline.durationSeconds),
                    style = EditorTextStyles.mono,
                    maxLines = 1,
                )
                Spacer(Modifier.width(12.dp))
                val active = activeClipNames(state.timeline)
                BasicText(
                    text = if (active.isEmpty()) "no active clips" else active.joinToString(" · "),
                    style = EditorTextStyles.secondary,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val values = state.timeline.evaluateAtPlayhead()
                if (values.isNotEmpty()) {
                    BasicText(
                        text =
                            values.entries.joinToString("  ") { (path, value) ->
                                "$path=${formatFloat(value.toFloat())}"
                            },
                        style = EditorTextStyles.monoSmall,
                        maxLines = 1,
                    )
                }
            }
            EditorDivider()
            TimelineCanvas(state, modifier = Modifier.weight(1f).fillMaxWidth())
        }
    }
}

@Composable
private fun TimelineCanvas(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    val textMeasurer = rememberTextMeasurer()
    @Suppress("UNUSED_EXPRESSION")
    state.revision
    Canvas(
        modifier =
            modifier
                .background(palette.insetBackground)
                .pointerInput(state) {
                    detectTapGestures { offset ->
                        seekFromX(state, offset.x, size.width.toFloat())
                    }
                }.pointerInput(state) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        seekFromX(state, change.position.x, size.width.toFloat())
                    }
                },
    ) {
        drawTimeline(state, palette, textMeasurer)
    }
}

private fun seekFromX(
    state: EditorGuiState,
    x: Float,
    width: Float,
) {
    val trackLeft = TRACK_LABEL_WIDTH
    val trackWidth = (width - trackLeft - 12f).coerceAtLeast(1f)
    val fraction = ((x - trackLeft) / trackWidth).coerceIn(0f, 1f)
    state.seekTimeline(fraction * state.timeline.durationSeconds)
}

private const val TRACK_LABEL_WIDTH: Float = 150f
private const val RULER_HEIGHT: Float = 22f
private const val TRACK_HEIGHT: Float = 30f
private const val TRACK_GAP: Float = 6f

private fun DrawScope.drawTimeline(
    state: EditorGuiState,
    palette: EditorPalette,
    textMeasurer: TextMeasurer,
) {
    val timeline = state.timeline
    val trackLeft = TRACK_LABEL_WIDTH
    val trackRight = size.width - 12f
    val trackWidth = (trackRight - trackLeft).coerceAtLeast(1f)

    fun xFor(seconds: Double): Float = trackLeft + (seconds / timeline.durationSeconds).toFloat() * trackWidth

    drawRulerAndMarkers(state, palette, textMeasurer, ::xFor)
    // Tracks and clips.
    val clipColors =
        listOf(palette.info, palette.success, palette.accent, palette.warning)
    timeline.tracks().forEachIndexed { trackIndex, track ->
        val top = RULER_HEIGHT + 6f + trackIndex * (TRACK_HEIGHT + TRACK_GAP)
        if (top + TRACK_HEIGHT > size.height + TRACK_HEIGHT) return@forEachIndexed
        drawRect(
            color = palette.panelBackground,
            topLeft = Offset(0f, top),
            size = Size(size.width, TRACK_HEIGHT),
        )
        val labelLayout = textMeasurer.measure(track.propertyPath, EditorTextStyles.bodySmall)
        drawText(
            textLayoutResult = labelLayout,
            topLeft = Offset(8f, top + (TRACK_HEIGHT - labelLayout.size.height) / 2f),
        )
        val color = clipColors[trackIndex % clipColors.size]
        for (clip in track.clips()) {
            val clipLeft = xFor(clip.startSeconds)
            val clipRight = xFor(clip.endSeconds)
            val active = clip.isActiveAt(timeline.playheadSeconds)
            drawRoundRect(
                color = color.copy(alpha = if (active) 0.85f else 0.45f),
                topLeft = Offset(clipLeft, top + 4f),
                size = Size((clipRight - clipLeft).coerceAtLeast(4f), TRACK_HEIGHT - 8f),
                cornerRadius = CornerRadius(4f, 4f),
            )
            if (active) {
                drawRoundRect(
                    color = palette.textPrimary,
                    topLeft = Offset(clipLeft, top + 4f),
                    size = Size((clipRight - clipLeft).coerceAtLeast(4f), TRACK_HEIGHT - 8f),
                    cornerRadius = CornerRadius(4f, 4f),
                    style = Stroke(width = 1.4f),
                )
            }
            val clipLabel =
                textMeasurer.measure(
                    clip.name + if (clip.loop) " ↻" else "",
                    EditorTextStyles.bodySmall.copy(color = palette.accentText),
                )
            if (clipRight - clipLeft > clipLabel.size.width + 10f) {
                drawText(
                    textLayoutResult = clipLabel,
                    topLeft =
                        Offset(
                            clipLeft + 6f,
                            top + (TRACK_HEIGHT - clipLabel.size.height) / 2f,
                        ),
                )
            }
        }
        // Curve preview under the clips of tracks that carry a curve.
        val curve = track.curve
        if (curve != null && curve.keyCount > 1) {
            val samples = curve.bake(96)
            val minValue = samples.min()
            val maxValue = samples.max()
            val range = (maxValue - minValue).coerceAtLeast(0.001)
            val curvePath = Path()
            samples.forEachIndexed { index, value ->
                val fraction = index.toFloat() / (samples.size - 1)
                val x = trackLeft + fraction * trackWidth
                val normalised = ((value - minValue) / range).toFloat()
                val y = top + TRACK_HEIGHT - 3f - normalised * (TRACK_HEIGHT - 8f)
                if (index == 0) curvePath.moveTo(x, y) else curvePath.lineTo(x, y)
            }
            drawPath(
                path = curvePath,
                color = palette.textPrimary.copy(alpha = 0.55f),
                style = Stroke(width = 1.2f),
            )
        }
    }
    // Playhead.
    val playheadX = xFor(timeline.playheadSeconds)
    drawLine(
        color = palette.error,
        start = Offset(playheadX, 0f),
        end = Offset(playheadX, size.height),
        strokeWidth = 2f,
    )
    val headPath =
        Path().apply {
            moveTo(playheadX - 6f, 0f)
            lineTo(playheadX + 6f, 0f)
            lineTo(playheadX, 10f)
            close()
        }
    drawPath(path = headPath, color = palette.error)
}

private fun DrawScope.drawRulerAndMarkers(
    state: EditorGuiState,
    palette: EditorPalette,
    textMeasurer: TextMeasurer,
    xFor: (Double) -> Float,
) {
    val timeline = state.timeline
    drawRect(color = palette.insetBackground)
    // Ruler: one tick per second, labels every second.
    val wholeSeconds = timeline.durationSeconds.toInt()
    for (second in 0..wholeSeconds) {
        val x = xFor(second.toDouble())
        drawLine(
            color = palette.fieldBorder,
            start = Offset(x, RULER_HEIGHT - 8f),
            end = Offset(x, size.height),
            strokeWidth = 1f,
        )
        val label = textMeasurer.measure("${second}s", EditorTextStyles.monoSmall)
        drawText(
            textLayoutResult = label,
            topLeft = Offset(x + 3f, 4f),
        )
    }
    // Markers.
    for ((seconds, label) in timeline.markers()) {
        val x = xFor(seconds)
        val markerPath =
            Path().apply {
                moveTo(x - 5f, 0f)
                lineTo(x + 5f, 0f)
                lineTo(x, 8f)
                close()
            }
        drawPath(path = markerPath, color = palette.warning)
        val layout = textMeasurer.measure(label, EditorTextStyles.monoSmall.copy(color = palette.warning))
        drawText(textLayoutResult = layout, topLeft = Offset(x + 6f, 2f))
    }
}

/** Names of clips active at the playhead, across all tracks. */
public fun activeClipNames(timeline: Timeline): List<String> =
    timeline.tracks().flatMap { track ->
        track.activeClipsAt(timeline.playheadSeconds).map { it.name }
    }

/** Seconds with two decimals and an `s` suffix (`2.40s`). */
public fun formatSeconds(seconds: Double): String {
    val scaled = kotlin.math.round(seconds * 100.0).toLong()
    val whole = scaled / 100
    val fraction = (scaled % 100).toString().padStart(2, '0')
    return "$whole.${fraction}s"
}

/** Small badge used by timeline/material headers. */
@Composable
public fun PanelBadge(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier =
            modifier
                .clip(RoundedCornerShape(3.dp))
                .background(color.copy(alpha = 0.18f))
                .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        BasicText(
            text = text,
            style = EditorTextStyles.monoSmall.copy(color = color),
            maxLines = 1,
        )
    }
}
