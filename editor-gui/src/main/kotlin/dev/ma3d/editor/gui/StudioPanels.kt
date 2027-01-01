// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming", "TooManyFunctions") // one cohesive Studio panel file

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
 * Live profiler fed by real measured frames (viewport renders and play
 * steps through [dev.ma3d.editor.ProfilerRecorder]): frame-graph bars
 * against the budget line, scope costs, memory/draw-call series, hitch
 * list, worst-frame capture, pacing and A/B baseline comparison. An
 * idle editor shows the empty state — no seeded window.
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
            ProfilerControlRow(state)
            Spacer(Modifier.height(8.dp))
            if (profiler.isEmpty) {
                PanelEmptyState(
                    title = visual.text("panel.profiler"),
                    hint = visual.text("profiler.empty"),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
            }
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
            ProfilerInsightLines(state)
            BasicText(
                text = profiler.summaryLine(),
                style = EditorTextStyles.monoSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Record/pause, clear, baseline and export controls for the profiler. */
@Composable
private fun ProfilerControlRow(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    val visual = state.visualScript
    val recorder = visual.profilerRecorder
    Row(verticalAlignment = Alignment.CenterVertically) {
        EditorButton(
            text =
                if (recorder.recording) {
                    visual.text("action.pauseProfiler")
                } else {
                    visual.text("action.recordProfiler")
                },
            onClick = { state.setProfilerRecording(!recorder.recording) },
            accent = recorder.recording,
        )
        Spacer(Modifier.width(6.dp))
        EditorButton(
            text = visual.text("action.clearProfiler"),
            onClick = { state.clearProfiler() },
        )
        Spacer(Modifier.width(6.dp))
        EditorButton(
            text = visual.text("action.saveBaseline"),
            onClick = { state.saveProfilerBaseline() },
            enabled = !visual.liveProfiler.isEmpty,
        )
        Spacer(Modifier.width(6.dp))
        EditorButton(
            text = visual.text("action.exportProfiler"),
            onClick = {
                state.console.info(state.exportProfilerJson())
                state.refresh()
            },
            enabled = !visual.liveProfiler.isEmpty,
        )
        Spacer(Modifier.weight(1f))
        PanelBadge(
            text =
                if (recorder.recording) {
                    visual.text("profiler.recording")
                } else {
                    visual.text("profiler.paused")
                },
            color = if (recorder.recording) palette.success else palette.warning,
        )
        Spacer(Modifier.width(6.dp))
        PanelBadge(
            text =
                state.budgetAlert.state.name
                    .lowercase(),
            color =
                when (state.budgetAlert.state) {
                    dev.ma3d.editor.BudgetAlert.WITHIN -> palette.success
                    dev.ma3d.editor.BudgetAlert.NEAR -> palette.warning
                    dev.ma3d.editor.BudgetAlert.OVER -> palette.error
                },
        )
    }
}

/** Worst-frame, pacing and baseline-comparison readouts. */
@Composable
private fun ProfilerInsightLines(state: EditorGuiState) {
    val visual = state.visualScript
    val recorder = visual.profilerRecorder
    val worst = recorder.worstFrame()
    if (worst != null) {
        BasicText(
            text =
                visual.text(
                    "profiler.worstFrame",
                    mapOf("ms" to formatFloat(worst.sample.totalMs.toFloat())),
                ) + (
                    worst.hottestScope()?.let { hottest ->
                        " · " +
                            visual.text(
                                "profiler.hottestScope",
                                mapOf("scope" to hottest.name),
                            )
                    } ?: ""
                ),
            style = EditorTextStyles.monoSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    val intervals = recorder.pacingIntervalsMs()
    if (intervals.size >= 2) {
        val jitter =
            dev.ma3d.editor.ProfilerAnalysis
                .pacingJitterMs(intervals)
        BasicText(
            text =
                visual.text(
                    "profiler.pacing",
                    mapOf("ms" to formatFloat(jitter.toFloat())),
                ),
            style = EditorTextStyles.monoSmall,
            maxLines = 1,
        )
    }
    val comparison = state.profilerComparison()
    BasicText(
        text =
            if (comparison == null) {
                visual.text("profiler.noBaseline")
            } else {
                visual.text(
                    "profiler.baseline",
                    mapOf("summary" to comparison.summaryLine()),
                )
            },
        style = EditorTextStyles.monoSmall,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
    Spacer(Modifier.height(4.dp))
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
                // Minimum visible tick: a very fast frame must still draw
                // a bar instead of a sub-pixel sliver that disappears.
                val barHeight =
                    (size.height * heightFraction).coerceIn(
                        minOf(2f, size.height),
                        size.height,
                    )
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

// ----- deep inspector (entity-bound) -----

/**
 * Deep inspector bound to the real selected entity: header readout,
 * component sections from the entity's component store, field editors
 * per schema kind (curve/gradient/colour/range/enum/flags/refs), mixed
 * multi-edit across the selection, add/remove component, and the
 * Rotlang snippet that reproduces the entity. Every edit is an
 * undoable session command.
 */
@Suppress("LongMethod") // declarative Compose panel: header, sections and field rows in one layout
@Composable
public fun DeepInspectorPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val visual = state.visualScript
    val revision = visual.revision
    check(revision >= 0)
    val palette = LocalEditorPalette.current
    val selection = state.selection()
    val primary = state.primarySelection()
    val binding = state.entityInspector
    EditorPanelChrome(
        title = visual.text("panel.deepInspector"),
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            if (primary != null) {
                PanelBadge(text = primary.name, color = palette.accent)
            }
        },
    ) {
        if (primary == null) {
            PanelEmptyState(
                title = visual.text("panel.deepInspector"),
                hint = visual.text("inspector.noSelection"),
                modifier = Modifier.fillMaxWidth(),
            )
            return@EditorPanelChrome
        }
        val inspectorState = state.session.inspectorFor(primary)
        val readout =
            dev.ma3d.editor.EntityReadout.of(
                primary,
                inspectorState.path,
                state.componentStore,
            )
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(10.dp),
        ) {
            BasicText(
                text = readout.name,
                style = EditorTextStyles.title.copy(color = palette.accent),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = readout.path,
                style = EditorTextStyles.monoSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                PanelBadge(
                    text =
                        visual.text(
                            "inspector.components",
                            mapOf("count" to readout.componentCount),
                        ),
                    color = palette.info,
                )
                Spacer(Modifier.width(6.dp))
                PanelBadge(
                    text =
                        visual.text(
                            "inspector.overridden",
                            mapOf("count" to readout.overriddenFieldCount),
                        ),
                    color = palette.warning,
                )
                Spacer(Modifier.width(6.dp))
                PanelBadge(text = readout.entityLabel, color = palette.textSecondary)
            }
            Spacer(Modifier.height(4.dp))
            BasicText(
                text =
                    "world ${readout.worldPositionText} · scale ${readout.localScaleText} · " +
                        "${readout.childCount} children · ${readout.descendantCount} descendants",
                style = EditorTextStyles.monoSmall,
                maxLines = 2,
            )
            if (selection.size > 1) {
                BasicText(
                    text =
                        visual.text(
                            "inspector.presentOn",
                            mapOf("present" to selection.size, "total" to selection.size),
                        ) + " · " + visual.text("inspector.mixed"),
                    style = EditorTextStyles.bodySmall.copy(color = palette.warning),
                    maxLines = 1,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(modifier = Modifier.weight(1f)) {
                    EditorSearchField(
                        value = binding.query,
                        onValueChange = { value ->
                            binding.query = value
                            state.refresh()
                        },
                        placeholder = visual.text("inspector.searchFields"),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.width(8.dp))
                EditorCheckbox(
                    label = visual.text("inspector.showAdvanced"),
                    checked = binding.showAdvanced,
                    onCheckedChange = { checked ->
                        binding.showAdvanced = checked
                        state.refresh()
                    },
                )
            }
            Spacer(Modifier.height(10.dp))
            val sections = binding.sections(selection)
            if (sections.isEmpty()) {
                BasicText(
                    text = visual.text("inspector.noComponents"),
                    style = EditorTextStyles.secondary,
                )
                Spacer(Modifier.height(8.dp))
            }
            for (section in sections) {
                BoundComponentSection(state, section)
                Spacer(Modifier.height(14.dp))
            }
            AddComponentSection(state)
            Spacer(Modifier.height(14.dp))
            BasicText(
                text = visual.text("inspector.rotlang").uppercase(),
                style = EditorTextStyles.panelTitle,
                maxLines = 1,
            )
            Spacer(Modifier.height(4.dp))
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .background(palette.insetBackground, RoundedCornerShape(4.dp))
                        .border(1.dp, palette.fieldBorder, RoundedCornerShape(4.dp))
                        .padding(8.dp),
            ) {
                BasicText(
                    text = binding.rotlangFor(primary),
                    style = EditorTextStyles.monoSmall.copy(color = palette.textPrimary),
                )
            }
        }
    }
}

@Composable
private fun BoundComponentSection(
    state: EditorGuiState,
    section: dev.ma3d.editor.BoundComponent,
) {
    val palette = LocalEditorPalette.current
    val visual = state.visualScript
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(palette.insetBackground, RoundedCornerShape(6.dp))
                .border(1.dp, palette.fieldBorder, RoundedCornerShape(6.dp))
                .padding(10.dp)
                .semantics {
                    contentDescription =
                        visual.text(
                            "a11y.component",
                            mapOf(
                                "title" to section.schema.title,
                                "fields" to section.fields.size,
                            ),
                        )
                },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                text = section.schema.title.uppercase(),
                style = EditorTextStyles.panelTitle.copy(color = palette.accent),
                modifier = Modifier.weight(1f),
                maxLines = 1,
            )
            if (!section.presentOnAll) {
                PanelBadge(
                    text =
                        visual.text(
                            "inspector.presentOn",
                            mapOf(
                                "present" to section.presentCount,
                                "total" to section.selectionCount,
                            ),
                        ),
                    color = palette.warning,
                )
                Spacer(Modifier.width(6.dp))
            }
            if (section.overriddenCount > 0) {
                PanelBadge(
                    text = "${section.overriddenCount} ●",
                    color = palette.warning,
                )
                Spacer(Modifier.width(6.dp))
            }
            EditorIconButton(
                glyph = "×",
                onClick = {
                    runCatching {
                        state.entityInspector.removeComponent(
                            state.selection(),
                            section.schema.name,
                        )
                    }.onFailure { error ->
                        state.console.error("Remove component: ${error.message}")
                    }
                    state.refresh()
                },
            )
        }
        BasicText(
            text = section.schema.description,
            style = EditorTextStyles.monoSmall,
            maxLines = 2,
        )
        Spacer(Modifier.height(8.dp))
        for (field in section.fields) {
            BoundFieldRow(state, field)
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Suppress("LongMethod") // exhaustive per-field-kind Compose editor dispatch
@Composable
private fun BoundFieldRow(
    state: EditorGuiState,
    field: dev.ma3d.editor.BoundField,
) {
    val palette = LocalEditorPalette.current
    val visual = state.visualScript
    val selection = state.selection()
    val primary = state.primarySelection() ?: return
    val binding = state.entityInspector
    val schema = field.schema

    fun apply(value: dev.ma3d.editor.PropertyValue) {
        runCatching {
            binding.setField(selection, field.componentName, schema.name, value)
        }.onFailure { error ->
            state.console.error("${schema.label}: ${error.message}")
        }
        state.refresh()
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                text = schema.label,
                style = EditorTextStyles.bodySmall,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (field.mixed) {
                PanelBadge(
                    text = visual.text("inspector.mixed"),
                    color = palette.warning,
                )
                Spacer(Modifier.width(6.dp))
            }
            if (field.isOverridden) {
                BasicText(
                    text = "●",
                    style = EditorTextStyles.bodySmall.copy(color = palette.warning),
                    maxLines = 1,
                )
                Spacer(Modifier.width(4.dp))
                EditorButton(
                    text = visual.text("action.resetField"),
                    onClick = {
                        runCatching {
                            binding.resetField(
                                selection,
                                field.componentName,
                                schema.name,
                            )
                        }
                        state.refresh()
                    },
                )
            }
        }
        Spacer(Modifier.height(3.dp))
        when (schema.kind) {
            dev.ma3d.editor.InspectorFieldKind.CURVE -> {
                val curve = binding.curveField(primary, field.componentName, schema.name)
                CurveEditor(
                    curve = curve,
                    onChange = { next ->
                        apply(
                            dev.ma3d.editor.PropertyValue
                                .StringValue(next.encode()),
                        )
                    },
                    modifier = Modifier.fillMaxWidth().height(130.dp),
                )
                Spacer(Modifier.height(4.dp))
                Row {
                    EditorButton(
                        text = "Linear",
                        onClick = {
                            apply(
                                dev.ma3d.editor.PropertyValue.StringValue(
                                    dev.ma3d.editor.InspectorCurve
                                        .linear()
                                        .encode(),
                                ),
                            )
                        },
                    )
                    Spacer(Modifier.width(4.dp))
                    EditorButton(
                        text = "Ease in-out",
                        onClick = {
                            apply(
                                dev.ma3d.editor.PropertyValue.StringValue(
                                    dev.ma3d.editor.InspectorCurve
                                        .easeInOut()
                                        .encode(),
                                ),
                            )
                        },
                    )
                    Spacer(Modifier.width(4.dp))
                    EditorButton(
                        text = "Auto tangents",
                        onClick = {
                            apply(
                                dev.ma3d.editor.PropertyValue.StringValue(
                                    curve.withAutoTangents().encode(),
                                ),
                            )
                        },
                    )
                    Spacer(Modifier.weight(1f))
                    PanelBadge(
                        text = "${curve.keys().size} keys",
                        color = palette.info,
                    )
                }
            }
            dev.ma3d.editor.InspectorFieldKind.GRADIENT -> {
                val gradient =
                    binding.gradientField(
                        primary,
                        field.componentName,
                        schema.name,
                    )
                GradientEditor(
                    gradient = gradient,
                    onChange = { next ->
                        apply(
                            dev.ma3d.editor.PropertyValue
                                .StringValue(next.encode()),
                        )
                    },
                    modifier = Modifier.fillMaxWidth().height(64.dp),
                )
                Spacer(Modifier.height(4.dp))
                Row {
                    EditorButton(
                        text = "Reverse",
                        onClick = {
                            apply(
                                dev.ma3d.editor.PropertyValue.StringValue(
                                    gradient.reversed().encode(),
                                ),
                            )
                        },
                    )
                    Spacer(Modifier.width(4.dp))
                    EditorButton(
                        text = "Add stop",
                        onClick = {
                            apply(
                                dev.ma3d.editor.PropertyValue.StringValue(
                                    gradient
                                        .withStop(
                                            dev.ma3d.editor.GradientStop(
                                                0.5f,
                                                gradient.colorAt(0.5f),
                                            ),
                                        ).encode(),
                                ),
                            )
                        },
                    )
                    Spacer(Modifier.weight(1f))
                    PanelBadge(
                        text = "${gradient.stops().size} stops",
                        color = palette.info,
                    )
                }
            }
            dev.ma3d.editor.InspectorFieldKind.COLOR -> {
                val color = binding.colorField(primary, field.componentName, schema.name)
                ColorPicker(
                    color = color,
                    onChange = { next ->
                        val rgb =
                            ((next.r.coerceIn(0f, 1f) * 255f).toInt() shl 16) or
                                ((next.g.coerceIn(0f, 1f) * 255f).toInt() shl 8) or
                                (next.b.coerceIn(0f, 1f) * 255f).toInt()
                        apply(
                            dev.ma3d.editor.PropertyValue
                                .ColorValue(rgb),
                        )
                    },
                )
            }
            dev.ma3d.editor.InspectorFieldKind.RANGE -> {
                val numeric =
                    (field.value as? dev.ma3d.editor.PropertyValue.FloatValue)
                        ?.value
                        ?.toFloat() ?: schema.rangeMin
                RangeSliderRow(
                    label = schema.label,
                    value =
                        FloatRangeValue(
                            numeric,
                            schema.rangeMin,
                            schema.rangeMax,
                            step = schema.step,
                        ),
                    onChange = { next ->
                        apply(
                            dev.ma3d.editor.PropertyValue.FloatValue(
                                next.value.toDouble(),
                            ),
                        )
                    },
                )
            }
            dev.ma3d.editor.InspectorFieldKind.BOOL -> {
                val checked =
                    (field.value as? dev.ma3d.editor.PropertyValue.BoolValue)
                        ?.value ?: false
                EditorCheckbox(
                    label = schema.label,
                    checked = checked,
                    onCheckedChange = { next ->
                        apply(
                            dev.ma3d.editor.PropertyValue
                                .BoolValue(next),
                        )
                    },
                )
            }
            dev.ma3d.editor.InspectorFieldKind.ENUM -> {
                Row {
                    for (option in schema.enumOptions) {
                        EditorChip(
                            text = option,
                            selected = field.displayValue == option && !field.mixed,
                            onClick = {
                                apply(
                                    dev.ma3d.editor.PropertyValue
                                        .EnumValue(option),
                                )
                            },
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                }
            }
            dev.ma3d.editor.InspectorFieldKind.FLAGS -> {
                val mask =
                    (field.value as? dev.ma3d.editor.PropertyValue.IntValue)
                        ?.value
                        ?.toInt() ?: 0
                val flags =
                    dev.ma3d.editor.FlagSet
                        .fromMask(schema.enumOptions, mask)
                Row {
                    for (option in schema.enumOptions) {
                        EditorChip(
                            text = option,
                            selected = flags.isOn(option),
                            onClick = {
                                apply(
                                    dev.ma3d.editor.PropertyValue.IntValue(
                                        flags.toggled(option).mask().toLong(),
                                    ),
                                )
                            },
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                }
            }
            else -> {
                EditorTextField(
                    value = if (field.mixed) "" else field.displayValue,
                    onCommit = { text ->
                        runCatching {
                            binding.setFieldFromText(
                                selection,
                                field.componentName,
                                schema.name,
                                text,
                            )
                        }.onFailure { error ->
                            state.console.error("${schema.label}: ${error.message}")
                        }
                        state.refresh()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder =
                        if (field.mixed) {
                            visual.text("inspector.mixed")
                        } else {
                            schema.label
                        },
                )
            }
        }
    }
}

@Composable
private fun AddComponentSection(state: EditorGuiState) {
    val visual = state.visualScript
    val addable = state.entityInspector.addableComponents(state.selection())
    BasicText(
        text = visual.text("action.addComponent").uppercase(),
        style = EditorTextStyles.panelTitle,
        maxLines = 1,
    )
    Spacer(Modifier.height(6.dp))
    if (addable.isEmpty()) {
        BasicText(
            text = "All components attached.",
            style = EditorTextStyles.secondary,
            maxLines = 1,
        )
        return
    }
    for ((category, schemas) in dev.ma3d.editor.ComponentSchemas
        .byCategory()) {
        val available = schemas.filter { it in addable }
        if (available.isEmpty()) continue
        BasicText(
            text = category,
            style =
                EditorTextStyles.monoSmall.copy(
                    color = LocalEditorPalette.current.info,
                ),
            maxLines = 1,
        )
        Spacer(Modifier.height(3.dp))
        Row {
            for (schema in available) {
                EditorButton(
                    text = "+ ${schema.title}",
                    onClick = {
                        runCatching {
                            state.entityInspector.addComponent(
                                state.selection(),
                                schema.name,
                            )
                        }.onFailure { error ->
                            state.console.error("Add component: ${error.message}")
                        }
                        state.refresh()
                    },
                )
                Spacer(Modifier.width(4.dp))
            }
        }
        Spacer(Modifier.height(6.dp))
    }
}
