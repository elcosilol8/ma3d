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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ma3d.editor.BuildCheckSeverity
import dev.ma3d.editor.BuildPlatform
import dev.ma3d.editor.PipelineJobState
import dev.ma3d.editor.StudioStrings
import dev.ma3d.editor.TimelineSeries
import dev.ma3d.editor.TrendDirection
import dev.ma3d.editor.formatBytes
import dev.ma3d.editor.formatDecimal

/*
 * Wave-9 Studio panels: Build Readiness, Asset Pipeline, Visual
 * Debugger, Profiler Timeline and Studio Quality.
 *
 * Every number is measured from the live session at composition time
 * through the pure models in :editor. Nothing is seeded: an empty
 * profiler shows its empty state, an empty queue says so, and the
 * debugger trace is the deterministic replay of the current graph.
 * Colours come from the active palette whose default is the D2
 * identity (white on black); labels resolve through StudioStrings in
 * EN/ES. Compose lives only in Studio; no AI anywhere — audits,
 * scheduling and replay are documented deterministic rules.
 */

private fun wave9Text(
    state: EditorGuiState,
    key: String,
    args: Map<String, Any> = emptyMap(),
): String = StudioStrings.text(state.locale(), key, args)

@Composable
private fun Wave9Section(title: String) {
    val palette = LocalEditorPalette.current
    Spacer(Modifier.height(10.dp))
    BasicText(
        text = title.uppercase(),
        style = EditorTextStyles.panelTitle.copy(color = palette.textSecondary),
        maxLines = 1,
    )
    Spacer(Modifier.height(4.dp))
    EditorDivider()
    Spacer(Modifier.height(4.dp))
}

@Composable
private fun Wave9StatRow(
    label: String,
    value: String,
    valueColor: Color? = null,
) {
    val palette = LocalEditorPalette.current
    Row(
        modifier = Modifier.fillMaxWidth().height(EditorMetrics.rowHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = label,
            style = EditorTextStyles.secondary,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        BasicText(
            text = value,
            style = EditorTextStyles.mono.copy(color = valueColor ?: palette.textPrimary),
            maxLines = 1,
        )
    }
}

@Composable
private fun Wave9Bar(
    label: String,
    fraction: Float,
    valueText: String,
    barColor: Color,
    description: String = "$label $valueText",
) {
    val palette = LocalEditorPalette.current
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(EditorMetrics.rowHeight)
                .semantics { contentDescription = description },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = label,
            style = EditorTextStyles.bodySmall,
            modifier = Modifier.width(150.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier =
                Modifier
                    .weight(1f)
                    .height(10.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(palette.insetBackground)
                    .border(1.dp, palette.fieldBorder, RoundedCornerShape(2.dp)),
        ) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth(fraction.coerceIn(0f, 1f))
                        .height(10.dp)
                        .background(barColor),
            )
        }
        Spacer(Modifier.width(8.dp))
        BasicText(
            text = valueText,
            style = EditorTextStyles.monoSmall,
            modifier = Modifier.width(110.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun Wave9ScoreBadge(score: Int) {
    val palette = LocalEditorPalette.current
    val color =
        when {
            score >= 85 -> palette.success
            score >= 60 -> palette.warning
            else -> palette.error
        }
    PanelBadge(text = "$score/100", color = color)
}

@Composable
private fun Wave9PanelBody(content: @Composable () -> Unit) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(10.dp),
    ) {
        content()
        Spacer(Modifier.height(8.dp))
    }
}

// ----- Build Readiness -----

@Suppress("LongMethod", "CyclomaticComplexMethod") // declarative Compose panel: sections in one layout
@Composable
public fun BuildReadinessPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    val report = state.buildReadinessReport()
    val locale = state.locale()
    EditorPanelChrome(
        title = wave9Text(state, "panel.buildReadiness"),
        modifier = modifier,
        showHeader = showHeader,
        headerActions = { Wave9ScoreBadge(report.score) },
    ) {
        Wave9PanelBody {
            Row(verticalAlignment = Alignment.CenterVertically) {
                for (platform in BuildPlatform.entries) {
                    EditorChip(
                        text = platform.label(locale),
                        selected = state.buildPlatform == platform,
                        onClick = { state.setBuildPlatform(platform) },
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Spacer(Modifier.weight(1f))
                PanelBadge(
                    text = report.verdict.label(locale),
                    color =
                        when (report.verdict.name) {
                            "READY" -> palette.success
                            "WARNINGS" -> palette.warning
                            else -> palette.error
                        },
                )
            }
            Wave9Section(wave9Text(state, "build.score"))
            Wave9Bar(
                label = report.sceneName,
                fraction = report.score / 100f,
                valueText = "${report.score}/100",
                barColor = palette.accent,
            )
            Wave9StatRow(
                wave9Text(state, "build.passed", mapOf("count" to report.passed.size)),
                wave9Text(state, "build.blockers", mapOf("count" to report.blockers.size)),
                if (report.blockers.isEmpty()) palette.success else palette.error,
            )
            Wave9StatRow(
                wave9Text(state, "diag.nodes"),
                "${report.nodeCount} / ${report.platform.maxNodes}",
            )
            Wave9StatRow(
                wave9Text(state, "build.cookedEstimate"),
                formatBytes(report.cookedBytes),
            )
            Wave9StatRow(
                wave9Text(state, "build.packageEstimate"),
                formatBytes(report.packageBytes),
            )
            Wave9StatRow(
                wave9Text(state, "profilerDeep.frames"),
                if (report.profilerP95Ms != null) {
                    "${report.profilerFrameCount} · p95 ${formatDecimal(report.profilerP95Ms ?: 0.0)} ms"
                } else {
                    wave9Text(state, "build.noProfiler")
                },
                if (report.profilerP95Ms == null) palette.warning else null,
            )
            if (report.cookedByKind.isNotEmpty()) {
                Wave9Section(wave9Text(state, "assetsDeep.byKind"))
                val maxCooked = report.cookedByKind.maxOf { it.cookedBytes }.coerceAtLeast(1)
                for (estimate in report.cookedByKind) {
                    Wave9Bar(
                        label = estimate.kind.name.lowercase(),
                        fraction = estimate.cookedBytes.toFloat() / maxCooked,
                        valueText = formatBytes(estimate.cookedBytes),
                        barColor = palette.info,
                    )
                }
            }
            Wave9Section(wave9Text(state, "build.checks"))
            for (check in report.checksBySeverity()) {
                val color =
                    when (check.severity) {
                        BuildCheckSeverity.BLOCKER -> palette.error
                        BuildCheckSeverity.WARNING -> palette.warning
                        BuildCheckSeverity.INFO -> palette.info
                        BuildCheckSeverity.PASS -> palette.success
                    }
                val mark =
                    when (check.severity) {
                        BuildCheckSeverity.BLOCKER -> "✗"
                        BuildCheckSeverity.WARNING -> "!"
                        BuildCheckSeverity.INFO -> "i"
                        BuildCheckSeverity.PASS -> "✓"
                    }
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                            .semantics {
                                contentDescription =
                                    wave9Text(
                                        state,
                                        "a11y.buildCheck",
                                        mapOf(
                                            "severity" to check.severity.name,
                                            "message" to check.message(locale),
                                        ),
                                    )
                            },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = mark,
                        style = EditorTextStyles.mono.copy(color = color),
                        modifier = Modifier.width(18.dp),
                        maxLines = 1,
                    )
                    BasicText(
                        text = check.message(locale),
                        style = EditorTextStyles.bodySmall,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (check.budgetRatio != null) {
                        BasicText(
                            text = "${formatDecimal((check.budgetRatio ?: 0.0) * 100)}%",
                            style = EditorTextStyles.monoSmall.copy(color = color),
                            maxLines = 1,
                        )
                    }
                }
            }
            val recommendations = report.recommendations(locale)
            if (recommendations.isNotEmpty()) {
                Wave9Section(wave9Text(state, "bundle.recommendations"))
                for (recommendation in recommendations) {
                    BasicText(
                        text = "• $recommendation",
                        style = EditorTextStyles.bodySmall,
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                }
            }
            val history = state.buildHistory.scoreSeries(state.buildPlatform)
            if (history.size > 1) {
                Wave9Section(wave9Text(state, "build.score"))
                Canvas(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                            .background(palette.insetBackground)
                            .border(1.dp, palette.fieldBorder),
                ) {
                    val stepX = size.width / (history.size - 1).coerceAtLeast(1)
                    for (index in 1 until history.size) {
                        drawLine(
                            color = palette.accent,
                            start =
                                Offset(
                                    (index - 1) * stepX,
                                    size.height * (1f - history[index - 1] / 100f),
                                ),
                            end =
                                Offset(
                                    index * stepX,
                                    size.height * (1f - history[index] / 100f),
                                ),
                            strokeWidth = 2f,
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row {
                EditorButton(
                    text = wave9Text(state, "diag.snapshot"),
                    onClick = { state.recordBuildReadiness() },
                )
                Spacer(Modifier.width(8.dp))
                EditorButton(
                    text = wave9Text(state, "build.copyReport"),
                    onClick = {
                        state.copyReportToClipboard(
                            "Build readiness",
                            state.buildReadinessReportText(),
                        )
                    },
                )
            }
        }
    }
}

// ----- Asset Pipeline -----

@Suppress("LongMethod", "CyclomaticComplexMethod") // declarative Compose panel: sections in one layout
@Composable
public fun AssetPipelinePanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    val queue = state.pipelineQueue
    val progress = queue.progress()
    val locale = state.locale()
    EditorPanelChrome(
        title = wave9Text(state, "panel.assetPipeline"),
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            PanelBadge(
                text =
                    wave9Text(
                        state,
                        "pipeline.progress",
                        mapOf(
                            "done" to progress.finishedJobs,
                            "total" to progress.totalJobs,
                        ),
                    ),
                color = if (progress.failedJobs > 0) palette.error else palette.accent,
            )
        },
    ) {
        Wave9PanelBody {
            Row {
                EditorButton(
                    text = wave9Text(state, "pipeline.enqueueDirty"),
                    onClick = { state.enqueueDirtyAssets() },
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave9Text(state, "pipeline.enqueueSelected"),
                    onClick = { state.enqueueSelectedAssets() },
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave9Text(state, "pipeline.enqueueAll"),
                    onClick = { state.enqueueAllAssets() },
                )
            }
            Spacer(Modifier.height(6.dp))
            Row {
                EditorButton(
                    text = wave9Text(state, "pipeline.runNext"),
                    onClick = { state.cookNextPipelineJob() },
                    enabled = queue.nextReady() != null,
                    accent = true,
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave9Text(state, "pipeline.runAll"),
                    onClick = { state.cookAllPipelineJobs() },
                    enabled = queue.nextReady() != null,
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text =
                        wave9Text(
                            state,
                            if (queue.paused) "pipeline.resume" else "pipeline.pause",
                        ),
                    onClick = { state.setPipelinePaused(!queue.paused) },
                )
            }
            Spacer(Modifier.height(6.dp))
            Row {
                EditorButton(
                    text = wave9Text(state, "pipeline.retryFailed"),
                    onClick = { state.retryFailedPipelineJobs() },
                    enabled = progress.failedJobs > 0,
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave9Text(state, "pipeline.cancelPending"),
                    onClick = { state.cancelPendingPipelineJobs() },
                    enabled = progress.queuedJobs > 0,
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave9Text(state, "pipeline.clearFinished"),
                    onClick = { state.clearFinishedPipelineJobs() },
                    enabled = progress.finishedJobs > 0,
                )
            }
            if (queue.isEmpty) {
                Spacer(Modifier.height(12.dp))
                BasicText(
                    text = wave9Text(state, "pipeline.empty"),
                    style = EditorTextStyles.secondary,
                )
            } else {
                Wave9Section(wave9Text(state, "pipeline.title"))
                Wave9Bar(
                    label =
                        wave9Text(
                            state,
                            "pipeline.progress",
                            mapOf(
                                "done" to progress.finishedJobs,
                                "total" to progress.totalJobs,
                            ),
                        ),
                    fraction = progress.byteFractionDone.toFloat(),
                    valueText =
                        "${formatBytes(progress.doneBytes)} / " +
                            formatBytes(progress.totalBytes),
                    barColor = palette.accent,
                )
                Wave9StatRow(
                    wave9Text(state, "pipeline.waves", mapOf("count" to queue.waves().size)),
                    if (progress.etaSeconds != null) {
                        wave9Text(
                            state,
                            "pipeline.eta",
                            mapOf(
                                "seconds" to formatDecimal(progress.etaSeconds ?: 0.0),
                                "rate" to
                                    "${formatBytes((progress.bytesPerSecond ?: 0.0).toLong())}/s",
                            ),
                        )
                    } else {
                        wave9Text(state, "pipeline.noEta")
                    },
                )
                Wave9StatRow(
                    wave9Text(state, "pipeline.state.blocked", mapOf("path" to "…")),
                    progress.blockedJobs.toString(),
                    if (progress.blockedJobs > 0) palette.warning else null,
                )
                val kindStats = queue.kindStats()
                if (kindStats.isNotEmpty()) {
                    Wave9Section(wave9Text(state, "pipeline.byKind"))
                    for (stat in kindStats) {
                        Wave9Bar(
                            label = stat.kind.name.lowercase(),
                            fraction = stat.fractionDone.toFloat(),
                            valueText = "${stat.done}/${stat.total}",
                            barColor = if (stat.failed > 0) palette.error else palette.info,
                        )
                    }
                }
                Wave9Section(wave9Text(state, "pipeline.title"))
                for (job in queue.jobs().take(60)) {
                    val blocker = queue.blockerFor(job)
                    val color =
                        when (job.state) {
                            PipelineJobState.DONE -> palette.success
                            PipelineJobState.FAILED -> palette.error
                            PipelineJobState.RUNNING -> palette.accent
                            PipelineJobState.CANCELLED -> palette.textDisabled
                            PipelineJobState.QUEUED ->
                                if (blocker != null) palette.warning else palette.textSecondary
                        }
                    val stateText =
                        if (blocker != null && job.state == PipelineJobState.QUEUED) {
                            wave9Text(
                                state,
                                "pipeline.state.blocked",
                                mapOf("path" to blocker.substringAfterLast('/')),
                            )
                        } else {
                            job.stateLabel(locale)
                        }
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .height(EditorMetrics.rowHeight)
                                .semantics {
                                    contentDescription =
                                        wave9Text(
                                            state,
                                            "a11y.pipelineJob",
                                            mapOf(
                                                "path" to job.path,
                                                "state" to stateText,
                                                "percent" to
                                                    if (progress.totalBytes > 0) {
                                                        (
                                                            job.sizeBytes * 100 /
                                                                progress.totalBytes
                                                        ).toInt()
                                                    } else {
                                                        0
                                                    },
                                            ),
                                        )
                                },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier =
                                Modifier
                                    .size(8.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(color),
                        )
                        Spacer(Modifier.width(8.dp))
                        BasicText(
                            text = job.path,
                            style = EditorTextStyles.monoSmall.copy(color = palette.textPrimary),
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        BasicText(
                            text =
                                buildString {
                                    append(stateText)
                                    if (job.attempts > 0) {
                                        append(
                                            " · " +
                                                wave9Text(
                                                    state,
                                                    "pipeline.attempts",
                                                    mapOf("count" to job.attempts),
                                                ),
                                        )
                                    }
                                    if (job.durationMs != null) {
                                        append(" · ${formatDecimal(job.durationMs ?: 0.0)} ms")
                                    }
                                },
                            style = EditorTextStyles.monoSmall.copy(color = color),
                            maxLines = 1,
                        )
                    }
                    if (job.lastError != null) {
                        BasicText(
                            text = job.lastError ?: "",
                            style = EditorTextStyles.secondary.copy(color = palette.error),
                            modifier = Modifier.padding(start = 16.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                val events = queue.events().takeLast(8)
                if (events.isNotEmpty()) {
                    Wave9Section(wave9Text(state, "pipeline.log"))
                    for (event in events) {
                        BasicText(
                            text = event.message,
                            style = EditorTextStyles.monoSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

// ----- Visual Debugger -----

@Suppress("LongMethod", "CyclomaticComplexMethod") // declarative Compose panel: sections in one layout
@Composable
public fun VisualDebuggerPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    val debugger = state.visualDebugger
    val replay = debugger.replay
    val locale = state.locale()
    EditorPanelChrome(
        title = wave9Text(state, "panel.visualDebugger"),
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            PanelBadge(
                text = "${formatDecimal(replay.coverage.percentOfReachable)}%",
                color = palette.accent,
            )
        },
    ) {
        Wave9PanelBody {
            BasicText(
                text = debugger.status(locale),
                style = EditorTextStyles.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            Row {
                EditorButton(
                    text = wave9Text(state, "debugger.stepBack"),
                    onClick = { state.stepBackVisualDebugger() },
                    enabled = debugger.cursor >= 0,
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave9Text(state, "debugger.step"),
                    onClick = { state.stepVisualDebugger() },
                    enabled = !debugger.isFinished,
                    accent = true,
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave9Text(state, "debugger.runToBreakpoint"),
                    onClick = { state.runVisualDebuggerToBreakpoint() },
                    enabled = debugger.breakpoints().isNotEmpty(),
                )
            }
            Spacer(Modifier.height(6.dp))
            Row {
                EditorButton(
                    text = wave9Text(state, "debugger.reset"),
                    onClick = { state.resetVisualDebugger() },
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave9Text(state, "debugger.rebuild"),
                    onClick = { state.rebuildVisualDebugger() },
                )
            }
            Wave9Bar(
                label =
                    wave9Text(
                        state,
                        "debugger.coverage",
                        mapOf(
                            "percent" to formatDecimal(replay.coverage.percentOfReachable),
                            "visited" to replay.coverage.visitedNodeIds.size,
                            "total" to replay.coverage.reachableNodes,
                        ),
                    ),
                fraction = (replay.coverage.percentOfReachable / 100.0).toFloat(),
                valueText = "${replay.stepCount} steps",
                barColor = palette.accent,
            )
            if (replay.truncated) {
                BasicText(
                    text = wave9Text(state, "debugger.truncated"),
                    style = EditorTextStyles.bodySmall.copy(color = palette.warning),
                )
            }
            Wave9Section(wave9Text(state, "debugger.trace"))
            for (entry in debugger.traceWindow(radius = 10)) {
                val isCurrent = entry.index == debugger.cursor
                val hasBreakpoint = debugger.hasBreakpoint(entry.nodeId)
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(EditorMetrics.rowHeight)
                            .background(
                                if (isCurrent) {
                                    palette.selectionBackground
                                } else {
                                    Color.Transparent
                                },
                            ).clickable {
                                debugger.stepTo(entry.index)
                                state.refresh()
                            }.padding(start = (8 + entry.depth * 12).dp, end = 4.dp)
                            .semantics {
                                contentDescription =
                                    "${entry.index + 1}. ${entry.nodeId}: ${entry.note}"
                            },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = if (hasBreakpoint) "●" else "·",
                        style =
                            EditorTextStyles.mono.copy(
                                color = if (hasBreakpoint) palette.error else palette.textDisabled,
                            ),
                        modifier = Modifier.width(16.dp),
                        maxLines = 1,
                    )
                    BasicText(
                        text = "${entry.index + 1}. ${entry.nodeId}",
                        style =
                            EditorTextStyles.monoSmall.copy(
                                color =
                                    if (isCurrent) palette.accent else palette.textPrimary,
                            ),
                        modifier = Modifier.width(170.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    BasicText(
                        text = entry.note,
                        style = EditorTextStyles.secondary,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Wave9Section(wave9Text(state, "debugger.variables"))
            val variables = debugger.variablesAtCursor()
            if (variables.isEmpty()) {
                BasicText(
                    text = "—",
                    style = EditorTextStyles.secondary,
                )
            } else {
                for ((name, value) in variables.entries.sortedBy { it.key }) {
                    Wave9StatRow(name, value.display())
                }
            }
            val watches = debugger.watches()
            if (watches.isNotEmpty()) {
                Wave9Section(wave9Text(state, "debugger.watches"))
                for (watch in watches) {
                    Wave9StatRow(
                        watch.name,
                        "${watch.value.display()} (${watch.changeCount})",
                    )
                }
            }
            val output = debugger.outputAtCursor()
            if (output.isNotEmpty()) {
                Wave9Section(wave9Text(state, "debugger.output"))
                for (line in output.takeLast(10)) {
                    BasicText(
                        text = line,
                        style = EditorTextStyles.monoSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Wave9Section(wave9Text(state, "debugger.breakpoints"))
            val breakpoints = debugger.breakpoints()
            if (breakpoints.isEmpty()) {
                BasicText(
                    text = wave9Text(state, "debugger.noBreakpoints"),
                    style = EditorTextStyles.secondary,
                )
            } else {
                for (breakpoint in breakpoints) {
                    Wave9StatRow(
                        breakpoint.nodeId +
                            if (breakpoint.condition != null) {
                                " " +
                                    wave9Text(
                                        state,
                                        "debugger.condition",
                                        mapOf("condition" to (breakpoint.condition ?: "")),
                                    )
                            } else {
                                ""
                            },
                        wave9Text(
                            state,
                            "debugger.hits",
                            mapOf("count" to debugger.hitCount(breakpoint.nodeId)),
                        ),
                        palette.error,
                    )
                }
            }
            Wave9Section(wave9Text(state, "debugger.breakpoints"))
            val statementNodes =
                state.visualScript.session.graph.nodes
                    .filter { it.kind.isStatement || it.kind.isEvent }
                    .sortedBy { it.id }
            for (node in statementNodes.take(40)) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(EditorMetrics.rowHeight)
                            .clickable { state.toggleVisualBreakpoint(node.id) }
                            .semantics {
                                contentDescription =
                                    wave9Text(
                                        state,
                                        "a11y.breakpoint",
                                        mapOf(
                                            "node" to node.id,
                                            "count" to debugger.hitCount(node.id),
                                        ),
                                    )
                            },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = if (debugger.hasBreakpoint(node.id)) "●" else "○",
                        style =
                            EditorTextStyles.mono.copy(
                                color =
                                    if (debugger.hasBreakpoint(node.id)) {
                                        palette.error
                                    } else {
                                        palette.textDisabled
                                    },
                            ),
                        modifier = Modifier.width(20.dp),
                        maxLines = 1,
                    )
                    BasicText(
                        text = "${node.id} · ${node.kind.name.lowercase()}",
                        style = EditorTextStyles.monoSmall.copy(color = palette.textPrimary),
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    BasicText(
                        text =
                            wave9Text(
                                state,
                                "debugger.hits",
                                mapOf("count" to debugger.hitCount(node.id)),
                            ),
                        style = EditorTextStyles.monoSmall,
                        maxLines = 1,
                    )
                }
            }
            if (replay.coverage.unvisitedNodeIds.isNotEmpty()) {
                Wave9Section(wave9Text(state, "debugger.unvisited"))
                BasicText(
                    text = replay.coverage.unvisitedNodeIds.joinToString(", "),
                    style = EditorTextStyles.monoSmall,
                )
            }
        }
    }
}

// ----- Profiler Timeline -----

@Suppress("LongMethod", "CyclomaticComplexMethod") // declarative Compose panel: sections in one layout
@Composable
public fun ProfilerTimelinePanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    val report = state.profilerTimelineReport()
    val locale = state.locale()
    EditorPanelChrome(
        title = wave9Text(state, "panel.profilerTimeline"),
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            PanelBadge(
                text = "${report.frameCount}",
                color = if (report.hasData) palette.accent else palette.textDisabled,
            )
        },
    ) {
        Wave9PanelBody {
            if (!report.hasData) {
                BasicText(
                    text = wave9Text(state, "timeline.empty"),
                    style = EditorTextStyles.secondary,
                )
                Spacer(Modifier.height(8.dp))
                EditorButton(
                    text = wave9Text(state, "action.recordProfiler"),
                    onClick = { state.renderRealProfilerFrames(60) },
                    accent = true,
                )
            } else {
                BasicText(
                    text =
                        wave9Text(
                            state,
                            "timeline.window",
                            mapOf(
                                "count" to report.frameCount,
                                "from" to (report.fromFrame ?: 0),
                                "to" to (report.toFrame ?: 0),
                            ),
                        ),
                    style = EditorTextStyles.title,
                    maxLines = 1,
                )
                Spacer(Modifier.height(6.dp))
                val buckets = report.buckets(maxBuckets = 90)
                val ceiling = maxOf(report.budgetMs * 2, report.stats.maxMs)
                Canvas(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(90.dp)
                            .background(palette.insetBackground)
                            .border(1.dp, palette.fieldBorder)
                            .semantics {
                                contentDescription =
                                    wave9Text(
                                        state,
                                        "a11y.frameBar",
                                        mapOf(
                                            "frame" to (report.toFrame ?: 0),
                                            "ms" to formatDecimal(report.stats.maxMs),
                                        ),
                                    )
                            },
                ) {
                    val barWidth = size.width / buckets.size.coerceAtLeast(1)
                    val budgetY =
                        size.height * (1f - (report.budgetMs / ceiling).toFloat())
                    drawLine(
                        color = palette.warning,
                        start = Offset(0f, budgetY),
                        end = Offset(size.width, budgetY),
                        strokeWidth = 1.5f,
                    )
                    for ((index, bucket) in buckets.withIndex()) {
                        val height =
                            size.height * (bucket.maxMs / ceiling).toFloat()
                        val meanHeight =
                            size.height * (bucket.meanMs / ceiling).toFloat()
                        val over = bucket.maxMs > report.budgetMs
                        drawRect(
                            color = if (over) palette.error else palette.accent,
                            topLeft =
                                Offset(
                                    index * barWidth,
                                    size.height - height,
                                ),
                            size = Size(barWidth.coerceAtLeast(1f), height),
                        )
                        drawRect(
                            color = palette.textPrimary,
                            topLeft =
                                Offset(
                                    index * barWidth,
                                    size.height - meanHeight,
                                ),
                            size = Size(barWidth.coerceAtLeast(1f), 2f),
                        )
                    }
                }
                Wave9StatRow(
                    "mean / p50 / p95 / max",
                    "${formatDecimal(report.stats.meanMs)} / " +
                        "${formatDecimal(report.stats.medianMs)} / " +
                        "${formatDecimal(report.stats.p95Ms)} / " +
                        "${formatDecimal(report.stats.maxMs)} ms",
                )
                Wave9StatRow(
                    wave9Text(
                        state,
                        "timeline.pacing",
                        mapOf("ms" to formatDecimal(report.pacingSpreadMs)),
                    ),
                    wave9Text(
                        state,
                        "timeline.dropped",
                        mapOf("count" to report.droppedFrameEquivalents(), "hz" to 60),
                    ),
                )
                Wave9StatRow(
                    wave9Text(
                        state,
                        "timeline.forecast",
                        mapOf(
                            "count" to 60,
                            "ms" to formatDecimal(report.forecastMeanMs(60)),
                        ),
                    ),
                    "${formatDecimal(report.stats.meanFps)} fps",
                )
                Wave9Section(wave9Text(state, "timeline.flame"))
                val maxShare =
                    report.scopeShares.maxOfOrNull { it.sharePercent } ?: 1.0
                for (share in report.scopeShares) {
                    Wave9Bar(
                        label = share.scope,
                        fraction = (share.sharePercent / maxShare).toFloat(),
                        valueText =
                            "${formatDecimal(share.meanMs)} ms · " +
                                "${formatDecimal(share.sharePercent)}%",
                        barColor = palette.info,
                    )
                }
                Wave9Section(wave9Text(state, "timeline.title"))
                for (series in TimelineSeries.entries) {
                    val trend = report.trend(series)
                    val direction = trend.direction()
                    Wave9StatRow(
                        series.label(locale),
                        wave9Text(
                            state,
                            "timeline.slope",
                            mapOf(
                                "slope" to formatDecimal(trend.slopePer100Frames),
                                "r2" to formatDecimal(trend.rSquared),
                            ),
                        ) + " · " + direction.label(locale),
                        when (direction) {
                            TrendDirection.IMPROVING -> palette.success
                            TrendDirection.WORSENING -> palette.error
                            TrendDirection.STABLE -> null
                        },
                    )
                }
                Wave9Section(wave9Text(state, "timeline.worst"))
                for (worst in report.worstFrames) {
                    Wave9StatRow(
                        "#${worst.sample.frameIndex} ${worst.dominantScope ?: "—"}",
                        "${formatDecimal(worst.sample.totalMs)} ms " +
                            "(+${formatDecimal(worst.overBudgetByMs)})",
                        if (worst.overBudgetByMs > 0) palette.error else null,
                    )
                }
                if (report.markers.isNotEmpty()) {
                    Wave9Section(wave9Text(state, "timeline.markers"))
                    BasicText(
                        text =
                            report.markers.joinToString("  ") {
                                "#${it.frameIndex}:${formatDecimal(it.totalMs)}"
                            },
                        style = EditorTextStyles.monoSmall.copy(color = palette.warning),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row {
                    EditorButton(
                        text = wave9Text(state, "action.recordProfiler"),
                        onClick = { state.renderRealProfilerFrames(60) },
                    )
                    Spacer(Modifier.width(8.dp))
                    EditorButton(
                        text = wave9Text(state, "timeline.copyCsv"),
                        onClick = {
                            state.copyReportToClipboard(
                                "Profiler timeline",
                                report.csv(),
                            )
                        },
                    )
                }
            }
        }
    }
}

// ----- Studio Quality -----

@Suppress("LongMethod", "CyclomaticComplexMethod") // declarative Compose panel: sections in one layout
@Composable
public fun StudioQualityPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    val report = state.studioQualityReport()
    val locale = state.locale()
    EditorPanelChrome(
        title = wave9Text(state, "panel.studioQuality"),
        modifier = modifier,
        showHeader = showHeader,
        headerActions = { Wave9ScoreBadge(report.score) },
    ) {
        Wave9PanelBody {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    text = wave9Text(state, "quality.title"),
                    style = EditorTextStyles.title,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                PanelBadge(
                    text = state.theme().displayName,
                    color = palette.accent,
                )
            }
            Wave9Bar(
                label = wave9Text(state, "quality.score"),
                fraction = report.score / 100f,
                valueText = "${report.score}/100",
                barColor = palette.accent,
            )
            Wave9StatRow(
                wave9Text(state, "quality.d2"),
                wave9Text(
                    state,
                    if (report.themes.any { it.isD2Identity }) {
                        "quality.pass"
                    } else {
                        "quality.fail"
                    },
                ),
                if (report.themes.any { it.isD2Identity }) {
                    palette.success
                } else {
                    palette.error
                },
            )
            Wave9Section(wave9Text(state, "quality.contrast"))
            for (theme in report.themes) {
                Wave9StatRow(
                    theme.spec.id.displayName,
                    wave9Text(
                        state,
                        "quality.ratio",
                        mapOf("ratio" to formatDecimal(theme.worstRatio)),
                    ) +
                        " · " +
                        wave9Text(
                            state,
                            if (theme.passes) "quality.pass" else "quality.fail",
                        ),
                    if (theme.passes) palette.success else palette.error,
                )
                if (theme.spec.id == report.activeThemeId) {
                    for (pair in theme.pairs) {
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .height(EditorMetrics.rowHeight)
                                    .semantics {
                                        contentDescription = pair.label(locale)
                                    },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier =
                                    Modifier
                                        .size(14.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(Color(pair.backgroundArgb))
                                        .border(1.dp, palette.fieldBorder, RoundedCornerShape(2.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                BasicText(
                                    text = "A",
                                    style =
                                        EditorTextStyles.monoSmall.copy(
                                            color = Color(pair.foregroundArgb),
                                        ),
                                    maxLines = 1,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            BasicText(
                                text = pair.pairName,
                                style =
                                    EditorTextStyles.monoSmall.copy(
                                        color = palette.textPrimary,
                                    ),
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            BasicText(
                                text =
                                    "${formatDecimal(pair.ratio)}:1 ${pair.level.name}",
                                style =
                                    EditorTextStyles.monoSmall.copy(
                                        color =
                                            if (pair.passes) {
                                                palette.success
                                            } else {
                                                palette.error
                                            },
                                    ),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            Wave9Section(wave9Text(state, "quality.focus"))
            Wave9StatRow(
                wave9Text(state, "quality.traps", mapOf("count" to report.focus.traps.size)),
                wave9Text(
                    state,
                    "quality.smallTargets",
                    mapOf("count" to report.focus.smallTargets.size),
                ),
                if (report.focus.passes) palette.success else palette.error,
            )
            BasicText(
                text = report.focus.order.joinToString(" → "),
                style = EditorTextStyles.monoSmall,
            )
            Wave9StatRow(
                wave9Text(state, "quality.targets"),
                "${formatDecimal(report.focus.largeTargetFraction * 100)}% ≥40dp",
            )
            Wave9Section(wave9Text(state, "quality.i18n"))
            Wave9StatRow(
                wave9Text(state, "quality.keys", mapOf("count" to report.i18n.keyCount)),
                "${formatDecimal(report.i18n.coveragePercent)}% ES",
                if (report.i18n.passes) palette.success else palette.error,
            )
            Wave9StatRow(
                wave9Text(
                    state,
                    "quality.placeholderIssues",
                    mapOf("count" to report.i18n.placeholderIssues.size),
                ),
                wave9Text(
                    state,
                    "quality.untranslated",
                    mapOf("count" to report.i18n.untranslatedCandidates.size),
                ),
            )
            Wave9StatRow(
                wave9Text(
                    state,
                    "quality.expansion",
                    mapOf("ratio" to formatDecimal(report.i18n.meanExpansionRatio)),
                ),
                "a11y ${report.i18n.a11yKeyCount}",
            )
            if (report.i18n.untranslatedCandidates.isNotEmpty()) {
                BasicText(
                    text =
                        report.i18n.untranslatedCandidates
                            .take(12)
                            .joinToString(", "),
                    style = EditorTextStyles.monoSmall.copy(color = palette.warning),
                )
            }
            Wave9Section(wave9Text(state, "quality.pseudo"))
            BasicText(
                text =
                    dev.ma3d.editor.StudioQualityAudit.pseudoLocalize(
                        wave9Text(state, "panel.buildReadiness"),
                    ),
                style = EditorTextStyles.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(10.dp))
            EditorButton(
                text = wave9Text(state, "quality.copyReport"),
                onClick = {
                    state.copyReportToClipboard(
                        "Studio quality",
                        state.studioQualityText(),
                    )
                },
            )
        }
    }
}
