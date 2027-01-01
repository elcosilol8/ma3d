// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ma3d.editor.FloatRangeValue
import dev.ma3d.editor.GradientStop

/*
 * Studio panels beyond the node canvas: visual undo history, live
 * profiler with frame graph, and the deep inspector (curve, gradient,
 * colour, range, multi-edit). Each renders a pure model from
 * `dev.ma3d.editor` and writes back through [VisualScriptGuiState], so
 * captures exercise the same code paths as interactive use.
 */

/**
 * Visual undo history: every labelled step, current state marked, click
 * to jump. Redo steps render dimmed below the current marker.
 */
@Composable
public fun HistoryPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val visual = state.visualScript
    val revision = visual.revision
    check(revision >= 0)
    val palette = LocalEditorPalette.current
    val undoLabels = visual.session.historyLabels()
    val redoLabels = visual.session.redoLabels()
    EditorPanelChrome(
        title = visual.text("panel.history"),
        modifier = modifier,
        showHeader = showHeader,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(32.dp)
                        .background(palette.panelHeader)
                        .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                EditorButton(
                    text = visual.text("action.undo"),
                    onClick = { visual.undo() },
                    enabled = visual.session.canUndo,
                )
                Spacer(Modifier.width(4.dp))
                EditorButton(
                    text = visual.text("action.redo"),
                    onClick = { visual.redo() },
                    enabled = visual.session.canRedo,
                )
                Spacer(Modifier.weight(1f))
                PanelBadge(
                    text = "${undoLabels.size} steps",
                    color = palette.info,
                )
            }
            EditorDivider()
            Column(
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(8.dp),
            ) {
                if (undoLabels.isEmpty() && redoLabels.isEmpty()) {
                    BasicText(
                        text = "No edits yet — add or move a node in the Visual Script panel.",
                        style = EditorTextStyles.secondary,
                    )
                }
                undoLabels.forEachIndexed { index, label ->
                    val stepsBack = undoLabels.size - index
                    HistoryRow(
                        label = label,
                        marker = "●",
                        color = palette.textSecondary,
                        current = false,
                        onClick = { visual.jumpHistory(-stepsBack) },
                    )
                }
                HistoryRow(
                    label = visual.text("history.current"),
                    marker = "▶",
                    color = palette.accent,
                    current = true,
                    onClick = { },
                )
                // Redo stack is stored newest-first; show in redo order.
                redoLabels.reversed().forEachIndexed { index, label ->
                    HistoryRow(
                        label = label,
                        marker = "○",
                        color = palette.textDisabled,
                        current = false,
                        onClick = { visual.jumpHistory(index + 1) },
                    )
                }
            }
            EditorDivider()
            PlayTransportBar(visual)
        }
    }
}

@Composable
private fun HistoryRow(
    label: String,
    marker: String,
    color: Color,
    current: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalEditorPalette.current
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(
                    if (current) palette.selectionBackground else Color.Transparent,
                    RoundedCornerShape(3.dp),
                ).clickable(enabled = !current) { onClick() }
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .semantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(text = marker, style = EditorTextStyles.bodySmall.copy(color = color), maxLines = 1)
        Spacer(Modifier.width(8.dp))
        BasicText(
            text = label,
            style =
                EditorTextStyles.bodySmall.copy(
                    color = if (current) palette.accent else color,
                ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/** Play / pause / step / stop transport with frame readout. */
@Composable
public fun PlayTransportBar(visual: VisualScriptGuiState) {
    val palette = LocalEditorPalette.current
    val play = visual.playSession
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(38.dp)
                .background(palette.insetBackground)
                .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EditorButton(
            text = if (play.isPlaying) "❚❚ ${visual.text("action.pause")}" else "▶ ${visual.text("action.play")}",
            onClick = { visual.togglePlay() },
            accent = play.isPlaying,
        )
        Spacer(Modifier.width(4.dp))
        EditorButton(
            text = "⏭ ${visual.text("action.stepFrame")}",
            onClick = { visual.stepFrame() },
        )
        Spacer(Modifier.width(4.dp))
        EditorButton(
            text = "■ ${visual.text("action.stop")}",
            onClick = { visual.stopPlay() },
            enabled = play.state != dev.ma3d.editor.PlaySessionState.STOPPED,
        )
        Spacer(Modifier.width(10.dp))
        for (scale in listOf(0.25, 0.5, 1.0, 2.0)) {
            EditorChip(
                text = "$scale×",
                selected = play.timeScale == scale,
                onClick = {
                    play.setTimeScale(scale)
                    visual.refresh()
                },
            )
            Spacer(Modifier.width(4.dp))
        }
        Spacer(Modifier.weight(1f))
        PanelBadge(
            text = "frame ${play.frame} · ${formatSeconds(play.simulatedSeconds)}",
            color = if (play.isPlaying) palette.playActive else palette.textSecondary,
        )
    }
}

// ----- live profiler -----

/**
 * Live profiler: frame-graph bars against the budget line, scope costs,
 * memory/draw-call series and the hitch list.
 */
@Composable
public fun LiveProfilerPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val visual = state.visualScript
    val revision = visual.revision
    check(revision >= 0)
    val palette = LocalEditorPalette.current
    val profiler = visual.liveProfiler
    val stats = profiler.stats()
    EditorPanelChrome(
        title = visual.text("panel.profiler"),
        modifier = modifier,
        showHeader = showHeader,
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(10.dp)) {
            ProfilerBadgeRow(visual)
            Spacer(Modifier.height(8.dp))
            FrameGraph(visual, Modifier.fillMaxWidth().height(120.dp))
            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    BasicText(text = "SCOPES", style = EditorTextStyles.panelTitle, maxLines = 1)
                    Spacer(Modifier.height(4.dp))
                    val scopes = profiler.scopesByCost()
                    val maxScope = scopes.maxOfOrNull { it.second } ?: 1.0
                    for ((scope, meanMs) in scopes) {
                        ScopeBar(scope, meanMs, maxScope)
                    }
                }
                Spacer(Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    BasicText(text = "HITCHES", style = EditorTextStyles.panelTitle, maxLines = 1)
                    Spacer(Modifier.height(4.dp))
                    val hitches = profiler.hitches()
                    if (hitches.isEmpty()) {
                        BasicText(
                            text = "No frames over 2× budget in the window.",
                            style = EditorTextStyles.secondary,
                        )
                    }
                    for (hitch in hitches.take(6)) {
                        BasicText(
                            text =
                                visual.text(
                                    "profiler.hitch",
                                    mapOf(
                                        "ms" to formatFloat(hitch.totalMs.toFloat()),
                                        "frame" to hitch.frameIndex,
                                    ),
                                ) + (hitch.dominantScope?.let { " · $it" } ?: ""),
                            style = EditorTextStyles.bodySmall.copy(color = palette.error),
                            maxLines = 1,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    BasicText(text = "MEMORY", style = EditorTextStyles.panelTitle, maxLines = 1)
                    Spacer(Modifier.height(4.dp))
                    SeriesSparkline(
                        values = profiler.memorySeries().map { it.toFloat() },
                        color = palette.info,
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                    )
                    Spacer(Modifier.height(6.dp))
                    BasicText(text = "DRAW CALLS", style = EditorTextStyles.panelTitle, maxLines = 1)
                    Spacer(Modifier.height(4.dp))
                    SeriesSparkline(
                        values = profiler.drawCallSeries().map { it.toFloat() },
                        color = palette.accent,
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                    )
                }
            }
            BasicText(
                text = profiler.summaryLine(),
                style = EditorTextStyles.monoSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Frame-time / draw-call / memory badges plus budget selector. */
@Composable
private fun ProfilerBadgeRow(visual: VisualScriptGuiState) {
    val palette = LocalEditorPalette.current
    val profiler = visual.liveProfiler
    val stats = profiler.stats()
    Row(verticalAlignment = Alignment.CenterVertically) {
        PanelBadge(
            text = visual.text("profiler.frameTime", mapOf("ms" to formatFloat(stats.meanMs.toFloat()))),
            color = palette.info,
        )
        Spacer(Modifier.width(6.dp))
        PanelBadge(
            text = "p95 ${formatFloat(stats.p95Ms.toFloat())} ms",
            color = if (stats.p95Ms > profiler.budgetMs) palette.warning else palette.success,
        )
        Spacer(Modifier.width(6.dp))
        PanelBadge(
            text = "worst ${formatFloat(stats.maxMs.toFloat())} ms",
            color = if (stats.maxMs > profiler.budgetMs * 2) palette.error else palette.textSecondary,
        )
        Spacer(Modifier.width(6.dp))
        PanelBadge(
            text =
                visual.text(
                    "profiler.drawCalls",
                    mapOf("count" to profiler.meanDrawCalls().toInt()),
                ),
            color = palette.textSecondary,
        )
        Spacer(Modifier.width(6.dp))
        PanelBadge(
            text = visual.text("profiler.memory", mapOf("mb" to profiler.peakMemoryMb().toInt())),
            color = palette.textSecondary,
        )
        Spacer(Modifier.weight(1f))
        for (budget in listOf(8.3, 16.7, 33.3)) {
            EditorChip(
                text = "${budget}ms",
                selected = profiler.budgetMs == budget,
                onClick = {
                    profiler.budgetMs = budget
                    visual.refresh()
                },
            )
            Spacer(Modifier.width(4.dp))
        }
    }
}

/** Frame-time bars with budget line; over-budget bars turn warning/error. */
@Composable
public fun FrameGraph(
    visual: VisualScriptGuiState,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    val profiler = visual.liveProfiler
    val samples = profiler.recent(160)
    val ceiling = profiler.budgetMs * 2.5
    Box(
        modifier =
            modifier
                .background(palette.insetBackground, RoundedCornerShape(4.dp))
                .border(1.dp, palette.fieldBorder, RoundedCornerShape(4.dp))
                .semantics {
                    contentDescription =
                        "Frame graph, ${samples.size} frames, budget ${profiler.budgetMs} ms"
                },
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(6.dp)) {
            if (samples.isEmpty()) return@Canvas
            val barWidth = size.width / samples.size
            samples.forEachIndexed { index, sample ->
                val heightFraction = (sample.totalMs / ceiling).coerceIn(0.0, 1.0).toFloat()
                val barHeight = size.height * heightFraction
                val color =
                    when {
                        sample.totalMs > profiler.budgetMs * 2 -> palette.error
                        sample.totalMs > profiler.budgetMs -> palette.warning
                        else -> palette.success
                    }
                drawRect(
                    color = color,
                    topLeft = Offset(index * barWidth, size.height - barHeight),
                    size = Size((barWidth - 1f).coerceAtLeast(1f), barHeight),
                )
            }
            val budgetY = size.height * (1f - (profiler.budgetMs / ceiling).toFloat())
            drawLine(
                color = palette.accent,
                start = Offset(0f, budgetY),
                end = Offset(size.width, budgetY),
                strokeWidth = 1.5f,
            )
        }
        BasicText(
            text = visual.text("profiler.budget", mapOf("ms" to profiler.budgetMs)),
            style = EditorTextStyles.monoSmall.copy(color = palette.accent),
            modifier = Modifier.padding(start = 8.dp, top = 4.dp),
            maxLines = 1,
        )
    }
}

@Composable
private fun ScopeBar(
    scope: String,
    meanMs: Double,
    maxMs: Double,
) {
    val palette = LocalEditorPalette.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = scope,
            style = EditorTextStyles.bodySmall,
            modifier = Modifier.width(96.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier =
                Modifier
                    .weight(1f)
                    .height(12.dp)
                    .background(palette.insetBackground, RoundedCornerShape(2.dp)),
        ) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth((meanMs / maxMs).toFloat().coerceIn(0.02f, 1f))
                        .fillMaxHeight()
                        .background(palette.info, RoundedCornerShape(2.dp)),
            )
        }
        Spacer(Modifier.width(8.dp))
        BasicText(
            text = "${formatFloat(meanMs.toFloat())} ms",
            style = EditorTextStyles.monoSmall,
            modifier = Modifier.width(64.dp),
            maxLines = 1,
        )
    }
}

/** Filled sparkline for a numeric series. */
@Composable
public fun SeriesSparkline(
    values: List<Float>,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    Box(
        modifier =
            modifier
                .background(palette.insetBackground, RoundedCornerShape(4.dp))
                .border(1.dp, palette.fieldBorder, RoundedCornerShape(4.dp)),
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(4.dp)) {
            if (values.size < 2) return@Canvas
            val minValue = values.min()
            val maxValue = values.max()
            val span = (maxValue - minValue).coerceAtLeast(0.001f)
            val path = Path()
            values.forEachIndexed { index, value ->
                val x = size.width * index / (values.size - 1)
                val y = size.height * (1f - (value - minValue) / span)
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            val fill = Path()
            fill.addPath(path)
            fill.lineTo(size.width, size.height)
            fill.lineTo(0f, size.height)
            fill.close()
            drawPath(fill, color.copy(alpha = 0.18f))
            drawPath(path, color, style = Stroke(width = 1.5f))
        }
    }
}

// ----- deep inspector -----

/**
 * Deep inspector panel: curve editor, gradient editor, HSV colour picker,
 * range slider and a multi-edit readout, all editing real models.
 */
@Composable
public fun DeepInspectorPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val visual = state.visualScript
    val revision = visual.revision
    check(revision >= 0)
    EditorPanelChrome(
        title = visual.text("panel.deepInspector"),
        modifier = modifier,
        showHeader = showHeader,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(10.dp),
        ) {
            BasicText(
                text = visual.text("inspector.curve").uppercase(),
                style = EditorTextStyles.panelTitle,
                maxLines = 1,
            )
            Spacer(Modifier.height(4.dp))
            CurveEditor(visual, Modifier.fillMaxWidth().height(150.dp))
            Spacer(Modifier.height(4.dp))
            Row {
                EditorButton(
                    text = "Linear",
                    onClick = {
                        visual.setCurve(
                            dev.ma3d.editor.InspectorCurve
                                .linear(),
                        )
                    },
                )
                Spacer(Modifier.width(4.dp))
                EditorButton(
                    text = "Ease in-out",
                    onClick = {
                        visual.setCurve(
                            dev.ma3d.editor.InspectorCurve
                                .easeInOut(),
                        )
                    },
                )
                Spacer(Modifier.width(4.dp))
                EditorButton(
                    text = "Auto tangents",
                    onClick = { visual.setCurve(visual.inspectorCurve.withAutoTangents()) },
                )
                Spacer(Modifier.weight(1f))
                PanelBadge(
                    text = "${visual.inspectorCurve.keys().size} keys",
                    color = LocalEditorPalette.current.info,
                )
            }
            Spacer(Modifier.height(14.dp))
            BasicText(
                text = visual.text("inspector.gradient").uppercase(),
                style = EditorTextStyles.panelTitle,
                maxLines = 1,
            )
            Spacer(Modifier.height(4.dp))
            GradientEditor(visual, Modifier.fillMaxWidth().height(64.dp))
            Spacer(Modifier.height(4.dp))
            Row {
                EditorButton(
                    text = "Reverse",
                    onClick = { visual.setGradient(visual.inspectorGradient.reversed()) },
                )
                Spacer(Modifier.width(4.dp))
                EditorButton(
                    text = "Add stop",
                    onClick = {
                        visual.setGradient(
                            visual.inspectorGradient.withStop(
                                GradientStop(0.5f, visual.inspectorColor),
                            ),
                        )
                    },
                )
                Spacer(Modifier.weight(1f))
                PanelBadge(
                    text = "${visual.inspectorGradient.stops().size} stops",
                    color = LocalEditorPalette.current.info,
                )
            }
            Spacer(Modifier.height(14.dp))
            BasicText(
                text = visual.text("inspector.color").uppercase(),
                style = EditorTextStyles.panelTitle,
                maxLines = 1,
            )
            Spacer(Modifier.height(4.dp))
            ColorPicker(visual)
            Spacer(Modifier.height(14.dp))
            RangeSliderRow(
                label = "Roughness",
                value = FloatRangeValue(visual.inspectorRoughness, 0f, 1f, step = 0.01f),
                onChange = { visual.setInspectorRoughness(it.value) },
            )
            Spacer(Modifier.height(10.dp))
            MultiEditReadout(visual)
        }
    }
}
