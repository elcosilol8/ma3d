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
import dev.ma3d.editor.AssetInsights
import dev.ma3d.editor.DiagnosticSeverity
import dev.ma3d.editor.SearchKind
import dev.ma3d.editor.StudioStrings
import dev.ma3d.editor.VisualRoundTrip
import dev.ma3d.editor.VisualSyncState

/*
 * Wave-8 Studio panels: Diagnostics, global Search, Profiler+, Asset
 * Insights and Visual Sync.
 *
 * Every number here is measured from the live session at composition
 * time through the pure models in :editor (SessionDiagnostics,
 * StudioSearchIndex, ProfilerDeep, AssetInsights, VisualRoundTrip).
 * Nothing is seeded: an idle profiler shows its empty state, a clean
 * scene shows zero issues, and search indexes what exists right now.
 * Colours come from the active palette, whose default is the D2
 * identity (white on black); all labels resolve through StudioStrings
 * in the active locale (EN/ES parity is pinned by tests). No AI
 * anywhere: search ranking, diagnostics and codegen are deterministic
 * rules documented in the model files.
 */

private fun wave8Text(
    state: EditorGuiState,
    key: String,
    args: Map<String, Any> = emptyMap(),
): String = StudioStrings.text(state.locale(), key, args)

@Composable
private fun Wave8Section(title: String) {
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
private fun Wave8StatRow(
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
private fun Wave8Bar(
    label: String,
    fraction: Float,
    valueText: String,
    barColor: Color,
) {
    val palette = LocalEditorPalette.current
    Row(
        modifier = Modifier.fillMaxWidth().height(EditorMetrics.rowHeight),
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
        )
    }
}

@Composable
private fun Wave8IssueRow(
    severity: DiagnosticSeverity,
    message: String,
    onClick: (() -> Unit)? = null,
) {
    val palette = LocalEditorPalette.current
    val color =
        when (severity) {
            DiagnosticSeverity.ERROR -> palette.error
            DiagnosticSeverity.WARNING -> palette.warning
            DiagnosticSeverity.INFO -> palette.info
        }
    var rowModifier =
        Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .semantics {
                contentDescription = "${severity.name}: $message"
            }
    if (onClick != null) {
        rowModifier = rowModifier.clickable { onClick() }
    }
    Row(modifier = rowModifier, verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier =
                Modifier
                    .size(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(color),
        )
        Spacer(Modifier.width(8.dp))
        BasicText(
            text = message,
            style = EditorTextStyles.bodySmall,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun Wave8HealthBadge(score: Int) {
    val palette = LocalEditorPalette.current
    val color =
        when {
            score >= 90 -> palette.success
            score >= 70 -> palette.warning
            else -> palette.error
        }
    PanelBadge(text = "$score/100", color = color)
}

private fun formatMs(value: Double): String = "%.2f ms".format(value)

private fun formatPercent(share: Double): String = "%.1f%%".format(share * 100.0)

/**
 * Diagnostics panel: live session health, structure, selection,
 * scripts, undo depth and every measured issue, with snapshot diffing
 * against a user-captured baseline.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod") // declarative Compose panel: sections in one layout
@Composable
public fun DiagnosticsPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    val snapshot = state.diagnosticsSnapshot()
    val diff = state.diagnosticsDiff()
    EditorPanelChrome(
        title = wave8Text(state, "panel.diagnostics"),
        modifier = modifier,
        showHeader = showHeader,
        headerActions = { Wave8HealthBadge(snapshot.healthScore) },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    text = "${snapshot.projectName} / ${snapshot.sceneName}",
                    style = EditorTextStyles.title,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                PanelBadge(
                    text =
                        wave8Text(
                            state,
                            if (snapshot.isDirty) "diag.dirty" else "diag.clean",
                        ),
                    color = if (snapshot.isDirty) palette.warning else palette.success,
                )
                Spacer(Modifier.width(6.dp))
                PanelBadge(
                    text =
                        wave8Text(
                            state,
                            if (snapshot.playState.name == "Playing") {
                                "diag.playing"
                            } else {
                                "diag.stopped"
                            },
                        ),
                    color = palette.info,
                )
            }
            Wave8Section(wave8Text(state, "diag.nodes"))
            Wave8StatRow(wave8Text(state, "diag.nodes"), snapshot.nodeCount.toString())
            Wave8StatRow(wave8Text(state, "diag.leaves"), snapshot.leafCount.toString())
            Wave8StatRow(wave8Text(state, "diag.maxDepth"), snapshot.maxDepth.toString())
            Wave8StatRow(wave8Text(state, "diag.entityNodes"), snapshot.entityNodeCount.toString())
            Wave8StatRow(wave8Text(state, "diag.components"), snapshot.totalComponents.toString())
            Wave8StatRow(
                wave8Text(state, "diag.selection"),
                snapshot.selection.count.toString(),
            )
            snapshot.selection.primaryPath?.let { path ->
                Wave8StatRow(wave8Text(state, "diag.primary"), path)
            }
            Wave8StatRow(
                wave8Text(state, "diag.undo") + " / " + wave8Text(state, "diag.redo"),
                "${snapshot.undoDepth} / ${snapshot.redoDepth}",
            )
            snapshot.nextUndoLabel?.let { label ->
                Wave8StatRow(wave8Text(state, "diag.undo"), label)
            }
            snapshot.bounds?.let { bounds ->
                Wave8StatRow(
                    wave8Text(state, "diag.bounds"),
                    "%.1f x %.1f x %.1f".format(bounds.size.x, bounds.size.y, bounds.size.z),
                )
            }
            Wave8Section(wave8Text(state, "diag.depthHistogram"))
            val maxAtDepth = snapshot.depthHistogram.values.maxOrNull() ?: 1
            for ((depth, count) in snapshot.depthHistogram) {
                Wave8Bar(
                    label = "depth $depth",
                    fraction = count.toFloat() / maxAtDepth,
                    valueText = count.toString(),
                    barColor = palette.accent,
                )
            }
            if (snapshot.duplicateNames.isNotEmpty()) {
                Wave8Section(wave8Text(state, "diag.duplicateNames"))
                for ((name, count) in snapshot.duplicateNames) {
                    Wave8StatRow(name, "x$count", palette.warning)
                }
            }
            if (snapshot.componentsByName.isNotEmpty()) {
                Wave8Section(wave8Text(state, "diag.components"))
                val maxComponents = snapshot.componentsByName.values.maxOrNull() ?: 1
                for ((name, count) in snapshot.componentsByName) {
                    Wave8Bar(
                        label = name,
                        fraction = count.toFloat() / maxComponents,
                        valueText = count.toString(),
                        barColor = palette.info,
                    )
                }
            }
            Wave8Section(wave8Text(state, "diag.largestSubtrees"))
            for (node in snapshot.largestSubtrees(6)) {
                Wave8StatRow(node.path, node.subtreeCount.toString())
            }
            if (snapshot.scripts.isNotEmpty()) {
                Wave8Section(wave8Text(state, "search.kind.script"))
                for (script in snapshot.scripts) {
                    Wave8StatRow(
                        script.path,
                        "${script.lineCount} lines" + if (script.isDirty) " *" else "",
                        if (script.isDirty) palette.warning else null,
                    )
                }
            }
            Wave8Section(
                wave8Text(state, "diag.issues") + " (${snapshot.issues.size})",
            )
            if (snapshot.issues.isEmpty()) {
                BasicText(
                    text = wave8Text(state, "diag.noIssues"),
                    style = EditorTextStyles.bodySmall.copy(color = palette.success),
                )
            } else {
                for (issue in snapshot.issues) {
                    Wave8IssueRow(
                        severity = issue.severity,
                        message = issue.message(state.locale()),
                        onClick =
                            issue.nodePath?.let { path ->
                                {
                                    val entry =
                                        state.session
                                            .hierarchy()
                                            .firstOrNull { it.path == path }
                                    if (entry != null) {
                                        state.selectNode(entry.node, additive = false)
                                    }
                                }
                            },
                    )
                }
            }
            val bundle = state.studioReportBundle()
            Wave8Section(wave8Text(state, "bundle.overall"))
            Wave8StatRow(
                wave8Text(state, "bundle.overall"),
                "${bundle.overallHealth}/100",
            )
            for (surface in bundle.surfaces) {
                Wave8StatRow(
                    wave8Text(state, surface.surfaceKey),
                    surface.healthScore?.let { "$it/100" } ?: "—",
                )
            }
            Wave8Section(wave8Text(state, "bundle.recommendations"))
            if (bundle.recommendations.isEmpty()) {
                BasicText(
                    text = wave8Text(state, "diag.noIssues"),
                    style = EditorTextStyles.bodySmall.copy(color = palette.success),
                )
            } else {
                for (recommendation in bundle.recommendations) {
                    BasicText(
                        text = "• " + recommendation.message(state.locale()),
                        style = EditorTextStyles.bodySmall,
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Row {
                EditorButton(
                    text = wave8Text(state, "diag.snapshot"),
                    onClick = { state.captureDiagnosticsBaseline() },
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave8Text(state, "diag.copyReport"),
                    onClick = {
                        state.copyReportToClipboard("Diagnostics", state.diagnosticsReport())
                    },
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave8Text(state, "bundle.copyReport"),
                    onClick = {
                        state.copyReportToClipboard("Studio", state.studioReportText())
                    },
                )
            }
            if (diff != null) {
                Wave8Section(wave8Text(state, "diag.compareSnapshot"))
                BasicText(
                    text = diff.summary(state.locale()),
                    style = EditorTextStyles.bodySmall,
                )
                for (path in diff.addedPaths.take(12)) {
                    Wave8StatRow("+ $path", "", palette.success)
                }
                for (path in diff.removedPaths.take(12)) {
                    Wave8StatRow("- $path", "", palette.error)
                }
                for (change in diff.changed.take(12)) {
                    Wave8StatRow(
                        "~ ${change.path}",
                        "%.2f".format(change.movedBy),
                        palette.warning,
                    )
                }
            }
        }
    }
}

/**
 * Global search panel: one query over nodes, assets, commands, visual
 * nodes, scripts, components and panels, indexed from the live
 * session. Activating a hit acts on the real model.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod") // declarative Compose panel: sections in one layout
@Composable
public fun GlobalSearchPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    val model = state.studioSearch
    val hits = model.hits()
    EditorPanelChrome(
        title = wave8Text(state, "panel.search"),
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            PanelBadge(
                text =
                    wave8Text(
                        state,
                        "search.indexed",
                        mapOf("count" to model.index.size),
                    ),
                color = palette.info,
            )
        },
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                EditorSearchField(
                    value = model.query,
                    onValueChange = { state.setStudioSearchQuery(it) },
                    modifier = Modifier.weight(1f),
                    placeholder = wave8Text(state, "search.placeholder"),
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave8Text(state, "search.refresh"),
                    onClick = { state.rebuildStudioSearch() },
                )
            }
            Spacer(Modifier.height(6.dp))
            Row {
                EditorChip(
                    text = wave8Text(state, "search.allKinds"),
                    selected = model.kindFilter == null,
                    onClick = { state.setStudioSearchKind(null) },
                )
                for (kind in SearchKind.entries) {
                    val count = model.index.countByKind()[kind] ?: 0
                    if (count == 0) continue
                    Spacer(Modifier.width(4.dp))
                    EditorChip(
                        text = wave8Text(state, kind.titleKey) + " $count",
                        selected = model.kindFilter == kind,
                        onClick = { state.setStudioSearchKind(kind) },
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            BasicText(
                text =
                    if (model.query.isBlank()) {
                        wave8Text(state, "search.recent")
                    } else {
                        wave8Text(state, "search.results", mapOf("count" to hits.size))
                    },
                style = EditorTextStyles.secondary,
                maxLines = 1,
            )
            Spacer(Modifier.height(4.dp))
            if (hits.isEmpty()) {
                BasicText(
                    text =
                        wave8Text(
                            state,
                            "search.noResults",
                            mapOf("query" to model.query),
                        ),
                    style = EditorTextStyles.bodySmall.copy(color = palette.warning),
                )
            }
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
            ) {
                for ((kind, groupHits) in model.groupedHits()) {
                    Wave8Section(wave8Text(state, kind.titleKey))
                    for (hit in groupHits) {
                        val highlighted = model.highlighted() == hit
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(EditorMetrics.cornerRadius))
                                    .background(
                                        if (highlighted) {
                                            palette.selectionBackground
                                        } else {
                                            Color.Transparent
                                        },
                                    ).clickable { state.activateSearchHit(hit) }
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                                    .semantics {
                                        contentDescription =
                                            wave8Text(
                                                state,
                                                "a11y.searchHit",
                                                mapOf(
                                                    "title" to hit.title,
                                                    "kind" to wave8Text(state, kind.titleKey),
                                                ),
                                            )
                                    },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                BasicText(
                                    text = hit.title,
                                    style = EditorTextStyles.body,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (hit.document.subtitle.isNotEmpty()) {
                                    BasicText(
                                        text = hit.document.subtitle,
                                        style = EditorTextStyles.monoSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            PanelBadge(text = hit.score.toString(), color = palette.info)
                        }
                    }
                }
                if (model.history.recentQueries().isNotEmpty()) {
                    Wave8Section(wave8Text(state, "search.recent"))
                    for (query in model.history.recentQueries().take(8)) {
                        BasicText(
                            text = query,
                            style = EditorTextStyles.bodySmall,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { state.setStudioSearchQuery(query) }
                                    .padding(vertical = 2.dp),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Profiler+ panel: distribution, stability, scope rollups,
 * correlations and split-half regression over the real frame window.
 * Empty window renders the honest empty state.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod") // declarative Compose panel: sections in one layout
@Composable
public fun ProfilerDeepPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    val report = state.profilerDeepReport()
    EditorPanelChrome(
        title = wave8Text(state, "panel.profilerDeep"),
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            PanelBadge(
                text = wave8Text(state, report.stability.titleKey),
                color =
                    when (report.stability.name) {
                        "LOCKED", "STABLE" -> palette.success
                        "JITTERY" -> palette.warning
                        "NO_DATA" -> palette.textSecondary
                        else -> palette.error
                    },
            )
        },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(10.dp),
        ) {
            if (!report.hasData) {
                BasicText(
                    text = wave8Text(state, "profiler.empty"),
                    style = EditorTextStyles.bodySmall.copy(color = palette.warning),
                )
                Spacer(Modifier.height(8.dp))
                EditorButton(
                    text = wave8Text(state, "action.play"),
                    onClick = { state.play() },
                    accent = true,
                )
                return@Column
            }
            val stats = report.stats
            Wave8StatRow(wave8Text(state, "profilerDeep.frames"), report.frameCount.toString())
            Wave8StatRow(wave8Text(state, "profilerDeep.mean"), formatMs(stats.meanMs))
            Wave8StatRow("p50 / p95 / p99", "${formatMs(stats.medianMs)} / ${formatMs(stats.p95Ms)} / ${formatMs(stats.p99Ms)}")
            Wave8StatRow(
                wave8Text(state, "profiler.budget", mapOf("ms" to "%.1f".format(report.budgetMs))),
                "${stats.framesOverBudget} (${"%.1f".format(stats.overBudgetPercent)}%)",
                if (stats.framesOverBudget > 0) palette.warning else palette.success,
            )
            Wave8StatRow(
                wave8Text(state, "profilerDeep.suggestedBudget"),
                formatMs(report.suggestedBudgetMs),
            )
            Wave8StatRow(
                wave8Text(state, "profilerDeep.headroom"),
                "%.1f%%".format(report.headroomPercent),
                if (report.headroomPercent >= 0) palette.success else palette.error,
            )
            Wave8StatRow(
                wave8Text(state, "profilerDeep.longestStreak"),
                report.longestStreak.toString(),
            )
            Wave8StatRow(
                wave8Text(state, "profilerDeep.unattributed"),
                formatMs(report.unattributedMeanMs),
            )
            Wave8Section(wave8Text(state, "profilerDeep.histogram"))
            ProfilerHistogramCanvas(state)
            Wave8Section(wave8Text(state, "profilerDeep.scopes"))
            for (scope in report.scopes) {
                Wave8Bar(
                    label = scope.scope,
                    fraction = scope.shareOfMeanFrame.toFloat(),
                    valueText = "${formatMs(scope.meanMs)} ${formatPercent(scope.shareOfMeanFrame)}",
                    barColor =
                        if (scope == report.tailScope) palette.warning else palette.accent,
                )
            }
            report.tailScope?.let { tail ->
                Wave8StatRow(
                    wave8Text(state, "profilerDeep.tailScope"),
                    "${tail.scope} p95 ${formatMs(tail.p95Ms)}",
                    palette.warning,
                )
            }
            Wave8Section(wave8Text(state, "profilerDeep.correlations"))
            for (correlation in report.correlations) {
                Wave8StatRow(
                    correlation.seriesName,
                    (correlation.coefficient?.let { "r=%.2f".format(it) } ?: "r=—") +
                        " " + wave8Text(state, correlation.strengthKey),
                )
            }
            Wave8Section(wave8Text(state, "profilerDeep.memory"))
            Wave8StatRow(
                wave8Text(state, "profilerDeep.memory"),
                "%.1f -> %.1f MB (peak %.1f)".format(
                    report.memoryStartMb,
                    report.memoryEndMb,
                    report.memoryPeakMb,
                ),
            )
            Wave8StatRow(
                wave8Text(state, "profilerDeep.gc"),
                "${formatMs(report.gcTotalMs)} / ${report.gcFrameCount}",
            )
            Wave8StatRow(
                wave8Text(state, "profilerDeep.drawCalls"),
                "%.0f".format(report.meanDrawCalls),
            )
            Wave8StatRow(
                wave8Text(state, "profilerDeep.triangles"),
                "%.0f".format(report.meanTriangles),
            )
            report.splitHalf?.let { split ->
                Wave8Section(wave8Text(state, "profilerDeep.splitHalf"))
                Wave8StatRow(
                    wave8Text(state, "profilerDeep.mean"),
                    "${formatMs(split.firstMeanMs)} -> ${formatMs(split.secondMeanMs)}",
                    when {
                        split.isRegression -> palette.error
                        split.isImprovement -> palette.success
                        else -> null
                    },
                )
                for (delta in split.scopeDeltas.take(6)) {
                    Wave8StatRow(
                        delta.scope,
                        "%+.2f ms (%+.1f%%)".format(delta.deltaMs, delta.deltaPercent),
                        when {
                            delta.isRegression -> palette.error
                            delta.isImprovement -> palette.success
                            else -> null
                        },
                    )
                }
            }
            if (report.streaks.isNotEmpty()) {
                Wave8Section(wave8Text(state, "profilerDeep.longestStreak"))
                for (streak in report.streaks.take(6)) {
                    Wave8StatRow(
                        "frame ${streak.startFrameIndex}",
                        "x${streak.length} worst ${formatMs(streak.worstMs)}",
                        palette.warning,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Row {
                EditorButton(
                    text = wave8Text(state, "action.recordProfiler"),
                    onClick = { state.renderRealProfilerFrames(60) },
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave8Text(state, "action.saveBaseline"),
                    onClick = { state.saveProfilerBaseline() },
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave8Text(state, "profilerDeep.copyReport"),
                    onClick = {
                        state.copyReportToClipboard("Profiler", state.profilerDeepReportText())
                    },
                )
            }
        }
    }
}

@Composable
private fun ProfilerHistogramCanvas(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    val report = state.profilerDeepReport()
    val buckets = report.histogram
    if (buckets.isEmpty()) return
    val maxCount = buckets.maxOf { it.count }.coerceAtLeast(1)
    val accent = palette.accent
    val warning = palette.warning
    val grid = palette.viewportGridMajor
    Canvas(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(90.dp)
                .background(palette.insetBackground)
                .border(1.dp, palette.fieldBorder)
                .semantics {
                    contentDescription =
                        buckets.joinToString("; ") { bucket ->
                            wave8Text(
                                state,
                                "a11y.histogramBucket",
                                mapOf(
                                    "from" to "%.1f".format(bucket.fromMs),
                                    "to" to "%.1f".format(bucket.toMs),
                                    "count" to bucket.count,
                                ),
                            )
                        }
                },
    ) {
        val slotWidth = size.width / buckets.size
        // Budget gridline at the first over-budget bucket edge.
        val budgetIndex = buckets.indexOfFirst { it.overBudget }
        if (budgetIndex > 0) {
            val x = budgetIndex * slotWidth
            drawLine(
                color = warning,
                start = Offset(x, 0f),
                end = Offset(x, size.height),
                strokeWidth = 1.5f,
            )
        }
        for ((index, bucket) in buckets.withIndex()) {
            val barHeight = (bucket.count.toFloat() / maxCount) * (size.height - 8f)
            drawRect(
                color = if (bucket.overBudget) warning else accent,
                topLeft = Offset(index * slotWidth + 2f, size.height - barHeight),
                size = Size(slotWidth - 4f, barHeight),
            )
        }
        drawLine(
            color = grid,
            start = Offset(0f, size.height - 1f),
            end = Offset(size.width, size.height - 1f),
            strokeWidth = 1f,
        )
    }
    Row(modifier = Modifier.fillMaxWidth()) {
        BasicText(text = "0 ms", style = EditorTextStyles.monoSmall, modifier = Modifier.weight(1f))
        BasicText(
            text = "budget ${"%.1f".format(report.budgetMs)} ms",
            style = EditorTextStyles.monoSmall.copy(color = palette.warning),
        )
        Spacer(Modifier.weight(1f))
        BasicText(
            text = "${"%.1f".format(buckets.last().toMs)} ms",
            style = EditorTextStyles.monoSmall,
        )
    }
}

/**
 * Asset Insights panel: bytes by kind/folder, duplicates, orphans,
 * broken chains, dependency depth and the reimport order, all from
 * the live asset set.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod") // declarative Compose panel: sections in one layout
@Composable
public fun AssetInsightsPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    val report = state.assetInsightsReport()
    EditorPanelChrome(
        title = wave8Text(state, "panel.assetInsights"),
        modifier = modifier,
        showHeader = showHeader,
        headerActions = { Wave8HealthBadge(report.healthScore) },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(10.dp),
        ) {
            Wave8StatRow(
                wave8Text(state, "assetsDeep.total"),
                "${report.totalAssets} (${AssetInsights.formatBytes(report.totalBytes)})",
            )
            Wave8StatRow(
                wave8Text(state, "assetsDeep.dirty"),
                report.dirtyCount.toString(),
                if (report.dirtyCount > 0) palette.warning else palette.success,
            )
            Wave8StatRow(
                wave8Text(state, "assetsDeep.broken"),
                report.broken.size.toString(),
                if (report.broken.isNotEmpty()) palette.error else palette.success,
            )
            Wave8StatRow(
                wave8Text(state, "assetsDeep.orphans"),
                report.orphans.size.toString(),
            )
            Wave8StatRow(
                wave8Text(state, "assetsDeep.duplicates"),
                AssetInsights.formatBytes(report.wastedDuplicateBytes),
                if (report.wastedDuplicateBytes > 0) palette.warning else null,
            )
            Wave8Section(wave8Text(state, "assetsDeep.byKind"))
            for (group in report.byKind) {
                Wave8Bar(
                    label = group.group,
                    fraction = group.shareOf(report.totalBytes).toFloat(),
                    valueText = "${group.count} · ${AssetInsights.formatBytes(group.totalBytes)}",
                    barColor = palette.accent,
                )
            }
            Wave8Section(wave8Text(state, "assetsDeep.byFolder"))
            for (group in report.byFolder.take(8)) {
                Wave8Bar(
                    label = group.group.ifEmpty { "/" },
                    fraction = group.shareOf(report.totalBytes).toFloat(),
                    valueText = "${group.count} · ${AssetInsights.formatBytes(group.totalBytes)}",
                    barColor = palette.info,
                )
            }
            Wave8Section(wave8Text(state, "assetsDeep.largest"))
            for (asset in report.largest.take(8)) {
                Wave8StatRow(asset.path, AssetInsights.formatBytes(asset.sizeBytes))
            }
            if (report.duplicates.isNotEmpty()) {
                Wave8Section(wave8Text(state, "assetsDeep.duplicates"))
                for (group in report.duplicates.take(6)) {
                    Wave8StatRow(
                        group.paths.joinToString(" = "),
                        AssetInsights.formatBytes(group.wastedBytes),
                        palette.warning,
                    )
                }
            }
            if (report.orphans.isNotEmpty()) {
                Wave8Section(wave8Text(state, "assetsDeep.orphans"))
                for (orphan in report.orphans.take(10)) {
                    Wave8StatRow(orphan.path, AssetInsights.formatBytes(orphan.sizeBytes))
                }
            }
            Wave8Section(wave8Text(state, "assetsDeep.mostReferenced"))
            for (stat in report.mostReferenced(6)) {
                Wave8StatRow(
                    stat.path,
                    "x${stat.transitiveDependents}",
                )
            }
            Wave8Section(wave8Text(state, "assetsDeep.deepest"))
            for (stat in report.deepestChains(6)) {
                Wave8StatRow(stat.path, "depth ${stat.depth}")
            }
            if (report.reimportOrder.isNotEmpty()) {
                Wave8Section(wave8Text(state, "assetsDeep.reimportOrder"))
                for ((index, path) in report.reimportOrder.withIndex()) {
                    Wave8StatRow("${index + 1}. $path", "")
                }
            }
            Wave8Section(wave8Text(state, "diag.issues") + " (${report.issues.size})")
            if (report.issues.isEmpty()) {
                BasicText(
                    text = wave8Text(state, "diag.noIssues"),
                    style = EditorTextStyles.bodySmall.copy(color = palette.success),
                )
            } else {
                for (issue in report.issues.take(24)) {
                    Wave8IssueRow(
                        severity = issue.severity,
                        message = issue.message(state.locale()),
                        onClick =
                            issue.path?.let { path ->
                                {
                                    state.assetStudio.select(path)
                                    if (!state.dock.isVisible(EditorPanel.Assets)) {
                                        state.togglePanel(EditorPanel.Assets)
                                    }
                                    state.refresh()
                                }
                            },
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            EditorButton(
                text = wave8Text(state, "assetsDeep.copyReport"),
                onClick = {
                    state.copyReportToClipboard("Assets", state.assetInsightsReportText())
                },
            )
        }
    }
}

/**
 * Visual Sync panel: round-trip proof, complexity metrics, variable
 * usage and the conflict-aware graph <-> Rotlang sync controls.
 * Deterministic codegen only — no AI in Studio.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod") // declarative Compose panel: sections in one layout
@Composable
public fun VisualSyncPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    val graph = state.visualScript.session.graph
    val metrics = state.visualMetrics()
    val sync = state.visualSync
    EditorPanelChrome(
        title = wave8Text(state, "panel.visualSync"),
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            PanelBadge(
                text = sync.statusLine(state.locale()),
                color =
                    when (sync.state) {
                        VisualSyncState.IN_SYNC -> palette.success
                        VisualSyncState.CONFLICT, VisualSyncState.TEXT_INVALID -> palette.error
                        else -> palette.warning
                    },
            )
        },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(10.dp),
        ) {
            BasicText(
                text = wave8Text(state, "visualSync.noAi"),
                style = EditorTextStyles.secondary,
                maxLines = 1,
            )
            Wave8Section(wave8Text(state, "visualSync.metrics"))
            Wave8StatRow(wave8Text(state, "visual.nodes", mapOf("count" to metrics.nodeCount)), metrics.nodeCount.toString())
            Wave8StatRow(wave8Text(state, "visual.links", mapOf("count" to metrics.linkCount)), metrics.linkCount.toString())
            Wave8StatRow(wave8Text(state, "visualSync.cyclomatic"), metrics.cyclomaticComplexity.toString())
            Wave8StatRow(wave8Text(state, "visualSync.maxDepth"), metrics.maxExecDepth.toString())
            Wave8StatRow(
                wave8Text(state, "visual.issues", mapOf("count" to metrics.issueCount)),
                "${metrics.errorCount} errors",
                if (metrics.errorCount > 0) palette.error else palette.success,
            )
            Wave8StatRow(
                wave8Text(state, "visualSync.fingerprint"),
                VisualRoundTrip.fingerprint(graph),
            )
            if (metrics.unreachableStatements.isNotEmpty()) {
                Wave8StatRow(
                    wave8Text(state, "visualSync.unreachable"),
                    metrics.unreachableStatements.joinToString(),
                    palette.warning,
                )
            }
            Wave8Section(wave8Text(state, "visualSync.variables"))
            Wave8StatRow(
                wave8Text(state, "visualSync.variables"),
                metrics.variablesDeclared.joinToString().ifEmpty { "—" },
            )
            if (metrics.variablesWrittenNeverRead.isNotEmpty()) {
                Wave8StatRow(
                    "written, never read",
                    metrics.variablesWrittenNeverRead.joinToString(),
                    palette.warning,
                )
            }
            if (metrics.variablesReadNeverWritten.isNotEmpty()) {
                Wave8StatRow(
                    "read, never written",
                    metrics.variablesReadNeverWritten.joinToString(),
                    palette.error,
                )
            }
            Wave8Section(wave8Text(state, "visualSync.verify"))
            state.lastRoundTrip?.let { result ->
                BasicText(
                    text = result.verdict(state.locale()),
                    style =
                        EditorTextStyles.bodySmall.copy(
                            color = if (result.isExact) palette.success else palette.warning,
                        ),
                )
                result.diff?.let { diff ->
                    if (!diff.isEmpty) {
                        BasicText(
                            text = diff.summary(state.locale()),
                            style = EditorTextStyles.monoSmall,
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row {
                EditorButton(
                    text = wave8Text(state, "visualSync.verify"),
                    onClick = { state.verifyVisualRoundTrip() },
                    accent = true,
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave8Text(state, "visualSync.syncFromGraph"),
                    onClick = { state.syncVisualFromGraph() },
                    enabled = sync.state != VisualSyncState.CONFLICT,
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = wave8Text(state, "visualSync.syncFromText"),
                    onClick = { state.syncVisualFromText() },
                    enabled = sync.state != VisualSyncState.CONFLICT,
                )
            }
            if (sync.state == VisualSyncState.CONFLICT) {
                Spacer(Modifier.height(8.dp))
                BasicText(
                    text = wave8Text(state, "visualSync.conflict"),
                    style = EditorTextStyles.bodySmall.copy(color = palette.error),
                )
                Spacer(Modifier.height(4.dp))
                Row {
                    EditorButton(
                        text = wave8Text(state, "visualSync.keepGraph"),
                        onClick = { state.resolveVisualKeepingGraph() },
                    )
                    Spacer(Modifier.width(6.dp))
                    EditorButton(
                        text = wave8Text(state, "visualSync.keepText"),
                        onClick = { state.resolveVisualKeepingText() },
                    )
                }
            }
            Wave8Section(wave8Text(state, "visualSync.editText"))
            EditorTextField(
                value = sync.text.lineSequence().firstOrNull() ?: "",
                onCommit = { firstLine ->
                    // Stage a hand edit of the first line; the full text
                    // stays in the sync session for conflict detection.
                    val rest =
                        sync.text
                            .lineSequence()
                            .drop(1)
                            .joinToString("\n")
                    state.editVisualText(
                        if (rest.isEmpty()) firstLine else firstLine + "\n" + rest,
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Wave8Section(wave8Text(state, "visualSync.generated"))
            val generated =
                state.lastRoundTrip?.generatedText?.takeIf { it.isNotEmpty() }
                    ?: sync.text
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(EditorMetrics.cornerRadius))
                        .background(palette.insetBackground)
                        .border(1.dp, palette.fieldBorder, RoundedCornerShape(EditorMetrics.cornerRadius))
                        .padding(8.dp),
            ) {
                BasicText(
                    text = generated.ifEmpty { "—" },
                    style = EditorTextStyles.monoSmall.copy(color = palette.textPrimary),
                )
            }
            Spacer(Modifier.height(8.dp))
            BasicText(
                text = graph.name,
                style = EditorTextStyles.monoSmall,
                maxLines = 1,
            )
        }
    }
}
