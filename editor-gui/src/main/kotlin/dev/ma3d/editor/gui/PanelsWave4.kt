// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/*
 * Wave-4 panels: Assets (fuzzy asset browser) and Frame Profiler
 * (budgets, percentiles, hitches, frame-time graph). Both are thin views
 * over the pure models in AssetBrowser.kt / FrameProfiler.kt; every
 * interaction goes through EditorGuiState so captures stay deterministic.
 */

/**
 * Assets panel: fuzzy search, kind facets with counts, favourites,
 * multi-selection and sort modes over [AssetBrowserModel].
 */
@Composable
public fun AssetsPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    val browser = state.assetBrowser
    EditorPanelChrome(
        title = EditorPanel.Assets.title,
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            EditorIconButton(
                glyph = "★",
                onClick = {
                    browser.setFavouritesOnly(!browser.favouritesOnly)
                    state.refresh()
                },
                selected = browser.favouritesOnly,
            )
            EditorIconButton(
                glyph = "⇅",
                onClick = {
                    val modes = AssetSort.entries
                    browser.setSort(modes[(browser.sort.ordinal + 1) % modes.size])
                    state.refresh()
                },
            )
        },
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.padding(6.dp)) {
                EditorSearchField(
                    value = browser.query,
                    onValueChange = { value ->
                        browser.setQuery(value)
                        state.refresh()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "Fuzzy search assets (try grndalb)",
                )
            }
            AssetFacetRow(state)
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = "sort: ${browser.sort.name.lowercase().replace('_', ' ')}",
                    style = EditorTextStyles.monoSmall,
                    maxLines = 1,
                )
                Spacer(Modifier.weight(1f))
                if (browser.favouritesOnly) {
                    BasicText(
                        text = "favourites only",
                        style = EditorTextStyles.monoSmall.copy(color = palette.warning),
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            val visible = browser.visible()
            if (visible.isEmpty()) {
                PanelEmptyState(
                    title = "No assets match",
                    hint = "Clear the search or pick another kind.",
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    items(visible, key = { it.path }) { item ->
                        AssetRow(state, item)
                    }
                }
            }
            AssetFooter(state, visible.size)
        }
    }
}

@Composable
private fun AssetFooter(
    state: EditorGuiState,
    visibleCount: Int,
) {
    val browser = state.assetBrowser
    val palette = LocalEditorPalette.current
    EditorDivider()
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(24.dp)
                .background(palette.insetBackground)
                .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val selectedCount = browser.selectedPaths().size
        BasicText(
            text =
                "$visibleCount of ${browser.totalCount} assets" +
                    if (selectedCount > 0) {
                        " · $selectedCount selected (${formatBytes(browser.selectedBytes())})"
                    } else {
                        ""
                    },
            style = EditorTextStyles.monoSmall,
            maxLines = 1,
        )
        Spacer(Modifier.weight(1f))
        BasicText(
            text = formatBytes(browser.totalBytes),
            style = EditorTextStyles.monoSmall,
            maxLines = 1,
        )
    }
}

@Composable
private fun AssetFacetRow(state: EditorGuiState) {
    val browser = state.assetBrowser
    // Kind facets with counts under the current search.
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EditorChip(
            text = "All ${browser.totalCount}",
            selected = browser.kindFilter == null,
            onClick = {
                browser.setKindFilter(null)
                state.refresh()
            },
        )
        for (facet in browser.facets()) {
            Spacer(Modifier.width(4.dp))
            EditorChip(
                text = "${facet.kind.label} ${facet.count}",
                selected = browser.kindFilter == facet.kind,
                onClick = {
                    browser.setKindFilter(
                        if (browser.kindFilter == facet.kind) null else facet.kind,
                    )
                    state.refresh()
                },
                dotColor = Color(facet.kind.colorArgb),
            )
        }
    }
}

@Composable
private fun AssetRow(
    state: EditorGuiState,
    item: AssetItem,
) {
    val palette = LocalEditorPalette.current
    val browser = state.assetBrowser
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val selected = browser.isSelected(item.path)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(EditorMetrics.rowHeight)
                .background(
                    when {
                        selected -> palette.selectionBackground
                        hovered -> palette.hoverBackground
                        else -> Color.Transparent
                    },
                ).hoverable(interaction)
                .pointerInput(item.path) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull() ?: continue
                            if (change.pressed && !change.previousPressed) {
                                val additive =
                                    event.keyboardModifiers.isCtrlPressed ||
                                        event.keyboardModifiers.isMetaPressed
                                if (additive) {
                                    browser.toggleSelect(item.path)
                                } else {
                                    browser.select(item.path)
                                }
                                state.console.info(
                                    "Asset ${item.path} (${item.kind.label}, " +
                                        "${formatBytes(item.sizeBytes)})",
                                )
                                state.refresh()
                            }
                        }
                    }
                }.padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier =
                Modifier
                    .width(8.dp)
                    .height(8.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Color(item.kind.colorArgb)),
        )
        Spacer(Modifier.width(7.dp))
        BasicText(
            text = item.fileName,
            style =
                EditorTextStyles.body.copy(
                    color = if (selected) palette.accent else palette.textPrimary,
                ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(6.dp))
        BasicText(
            text = item.folder,
            style = EditorTextStyles.monoSmall,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        BasicText(
            text = if (item.favourite) "★" else "☆",
            style =
                EditorTextStyles.body.copy(
                    color = if (item.favourite) palette.warning else palette.textDisabled,
                ),
            modifier =
                Modifier
                    .clickable {
                        browser.toggleFavourite(item.path)
                        state.refresh()
                    }.padding(horizontal = 4.dp),
            maxLines = 1,
        )
        BasicText(
            text = formatBytes(item.sizeBytes),
            style = EditorTextStyles.monoSmall,
            maxLines = 1,
        )
    }
}

/**
 * Frame Profiler panel: frame budget verdict, percentile headline,
 * frame-time graph with budget line, and per-scope budget bars.
 */
@Composable
public fun FrameProfilerPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    val profiler = state.frameProfiler
    EditorPanelChrome(
        title = EditorPanel.FrameProfiler.title,
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            for (fps in listOf(30, 60, 120)) {
                EditorChip(
                    text = "$fps",
                    selected = state.preferences.targetFps == fps.toDouble(),
                    onClick = {
                        state.applyPreferences(
                            state.preferences.copy(targetFps = fps.toDouble()),
                        )
                    },
                )
                Spacer(Modifier.width(4.dp))
            }
        },
    ) {
        val frame = profiler.frameSummary()
        if (frame.count == 0) {
            PanelEmptyState(
                title = "No frames yet",
                hint = "Frame samples appear once the viewport renders.",
                modifier = Modifier.fillMaxWidth(),
            )
            return@EditorPanelChrome
        }
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(8.dp),
        ) {
            FrameHeadline(state)
            FrameTimeGraph(state)
            Spacer(Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth()) {
                FieldLabel(text = "Scope", modifier = Modifier.weight(1f))
                FieldLabel(text = "Mean", modifier = Modifier.width(58.dp))
                FieldLabel(text = "p95", modifier = Modifier.width(58.dp))
                FieldLabel(text = "Budget", modifier = Modifier.width(58.dp))
                FieldLabel(text = "Headroom", modifier = Modifier.width(70.dp))
            }
            Spacer(Modifier.height(4.dp))
            for (report in profiler.reports()) {
                ScopeBudgetRow(state, report)
            }
            Spacer(Modifier.height(8.dp))
            val bridge = state.viewportBridge
            val latest = bridge.mailbox.latest
            BasicText(
                text =
                    if (latest != null) {
                        "viewport: ${bridge.source.name} ${latest.widthPx}x${latest.heightPx} " +
                            "${FrameProfilerModel.formatMillis(latest.stats.renderMillis)} ms " +
                            "${latest.stats.drawCalls} draws ${latest.stats.triangles} tris" +
                            if (bridge.mailbox.droppedStaleFrames > 0) {
                                " · ${bridge.mailbox.droppedStaleFrames} stale dropped"
                            } else {
                                ""
                            }
                    } else {
                        "viewport: no frame rendered yet (${bridge.source.name})"
                    },
                style = EditorTextStyles.monoSmall,
                maxLines = 1,
            )
            bridge.lastError?.let { error ->
                Spacer(Modifier.height(2.dp))
                BasicText(
                    text = "frame source error: $error",
                    style = EditorTextStyles.monoSmall.copy(color = palette.error),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun FrameHeadline(state: EditorGuiState) {
    val profiler = state.frameProfiler
    val palette = LocalEditorPalette.current
    val frame = profiler.frameSummary()
    val verdict = profiler.frameVerdict()
    val verdictColor =
        when (verdict) {
            FrameTimeStats.BudgetVerdict.COMFORTABLE -> palette.success
            FrameTimeStats.BudgetVerdict.WITHIN_BUDGET -> palette.info
            FrameTimeStats.BudgetVerdict.OVER_BUDGET -> palette.warning
            FrameTimeStats.BudgetVerdict.SEVERE -> palette.error
        }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = "${FrameProfilerModel.formatMillis(frame.meanMillis)} ms",
            style = EditorTextStyles.title.copy(color = verdictColor),
            maxLines = 1,
        )
        Spacer(Modifier.width(8.dp))
        BasicText(
            text =
                "budget ${FrameProfilerModel.formatMillis(profiler.frameBudgetMillis())} ms " +
                    "(${formatFloat(state.preferences.targetFps.toFloat())} fps)",
            style = EditorTextStyles.secondary,
            maxLines = 1,
        )
        Spacer(Modifier.weight(1f))
        PanelBadge(text = verdict.name.replace('_', ' '), color = verdictColor)
    }
    Spacer(Modifier.height(4.dp))
    BasicText(
        text =
            "p50 ${FrameProfilerModel.formatMillis(frame.medianMillis)}  " +
                "p95 ${FrameProfilerModel.formatMillis(frame.p95Millis)}  " +
                "p99 ${FrameProfilerModel.formatMillis(frame.p99Millis)}  " +
                "max ${FrameProfilerModel.formatMillis(frame.maxMillis)}  " +
                "fps ${FrameProfilerModel.formatMillis(frame.fpsAtMean)}  " +
                "1% low ${FrameProfilerModel.formatMillis(frame.onePercentLowFps)}",
        style = EditorTextStyles.monoSmall,
        maxLines = 1,
    )
    Spacer(Modifier.height(2.dp))
    val hitchRate = profiler.hitchRate()
    BasicText(
        text =
            "hitches ${profiler.hitchCount()}/${frame.count} " +
                "(${formatFloat((hitchRate * 100).toFloat())}%)  " +
                "unaccounted ${FrameProfilerModel.formatMillis(profiler.unaccountedMillis())} ms",
        style =
            EditorTextStyles.monoSmall.copy(
                color = if (hitchRate > 0.05) palette.warning else palette.textSecondary,
            ),
        maxLines = 1,
    )
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun ScopeBudgetRow(
    state: EditorGuiState,
    report: ScopeReport,
) {
    val palette = LocalEditorPalette.current
    val budget = state.frameProfiler.budgetFor(report.scope)
    val barColor =
        when (report.verdict) {
            FrameTimeStats.BudgetVerdict.COMFORTABLE -> Color(budget.colorArgb)
            FrameTimeStats.BudgetVerdict.WITHIN_BUDGET -> palette.info
            FrameTimeStats.BudgetVerdict.OVER_BUDGET -> palette.warning
            FrameTimeStats.BudgetVerdict.SEVERE -> palette.error
        }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier
                        .width(8.dp)
                        .height(8.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color(budget.colorArgb)),
            )
            Spacer(Modifier.width(6.dp))
            BasicText(
                text = report.scope,
                style =
                    EditorTextStyles.body.copy(
                        color =
                            if (report.scope == FrameProfilerModel.FRAME_SCOPE) {
                                palette.accent
                            } else {
                                palette.textPrimary
                            },
                    ),
                modifier = Modifier.weight(1f),
                maxLines = 1,
            )
            BasicText(
                text = FrameProfilerModel.formatMillis(report.meanMillis),
                style = EditorTextStyles.mono,
                modifier = Modifier.width(58.dp),
                maxLines = 1,
            )
            BasicText(
                text = FrameProfilerModel.formatMillis(report.p95Millis),
                style = EditorTextStyles.mono,
                modifier = Modifier.width(58.dp),
                maxLines = 1,
            )
            BasicText(
                text = FrameProfilerModel.formatMillis(report.budgetMillis),
                style = EditorTextStyles.monoSmall,
                modifier = Modifier.width(58.dp),
                maxLines = 1,
            )
            BasicText(
                text =
                    (if (report.headroomMillis >= 0) "+" else "") +
                        FrameProfilerModel.formatMillis(report.headroomMillis),
                style =
                    EditorTextStyles.mono.copy(
                        color = if (report.headroomMillis >= 0) palette.success else palette.error,
                    ),
                modifier = Modifier.width(70.dp),
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(3.dp))
        // Bar: mean against its own budget, with the budget tick at 100%.
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(palette.insetBackground),
        ) {
            val fraction =
                if (report.budgetMillis > 0.0) {
                    (report.meanMillis / report.budgetMillis).toFloat().coerceIn(0f, 1f)
                } else {
                    0f
                }
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth(fraction)
                        .height(6.dp)
                        .background(barColor),
            )
        }
    }
}

/** Frame-time history graph with the budget line across it. */
@Composable
private fun FrameTimeGraph(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    val profiler = state.frameProfiler
    val history = profiler.history(FrameProfilerModel.FRAME_SCOPE).takeLast(180)
    val budget = profiler.frameBudgetMillis()
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(72.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(palette.insetBackground),
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(4.dp)) {
            if (history.size < 2) return@Canvas
            val maxValue = maxOf(budget * 1.6, history.max())

            fun yFor(millis: Double): Float = size.height - (millis / maxValue).toFloat() * size.height
            // Budget line.
            val budgetY = yFor(budget)
            drawLine(
                color = palette.warning.copy(alpha = 0.8f),
                start = Offset(0f, budgetY),
                end = Offset(size.width, budgetY),
                strokeWidth = 1.2f,
            )
            val path = Path()
            history.forEachIndexed { index, millis ->
                val x = size.width * index / (history.size - 1)
                val y = yFor(millis)
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path = path, color = palette.accent, style = Stroke(width = 1.6f))
            // Hitch markers.
            history.forEachIndexed { index, millis ->
                if (millis > budget) {
                    val x = size.width * index / (history.size - 1)
                    drawCircle(
                        color = palette.error,
                        radius = 2.4f,
                        center = Offset(x, yFor(millis)),
                    )
                }
            }
        }
        BasicText(
            text = "frame ms (budget ${FrameProfilerModel.formatMillis(budget)})",
            style = EditorTextStyles.monoSmall,
            modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
            maxLines = 1,
        )
    }
}
