// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Console panel: filtered editor log plus a command line.
 *
 * Lines come from [ConsoleLog] (bounded, severity-tagged); the command line
 * dispatches through [EditorGuiState.executeConsoleCommand], which is the
 * same path tests exercise. Severity chips toggle the filter set; clicking
 * the active chip again restores "all".
 */
@Composable
public fun ConsolePanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    EditorPanelChrome(
        title = EditorPanel.Console.title,
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            EditorIconButton(glyph = "⌫", onClick = { state.clearConsole() })
        },
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(30.dp)
                        .background(palette.insetBackground)
                        .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val counts = state.console.counts()
                SeverityChip(state, null, "All", counts.values.sum(), palette.textSecondary)
                Spacer(Modifier.width(4.dp))
                SeverityChip(state, LogSeverity.Info, "Info", counts.getValue(LogSeverity.Info), palette.info)
                Spacer(Modifier.width(4.dp))
                SeverityChip(
                    state,
                    LogSeverity.Warning,
                    "Warnings",
                    counts.getValue(LogSeverity.Warning),
                    palette.warning,
                )
                Spacer(Modifier.width(4.dp))
                SeverityChip(state, LogSeverity.Error, "Errors", counts.getValue(LogSeverity.Error), palette.error)
                Spacer(Modifier.width(8.dp))
                EditorSearchField(
                    value = state.consoleQuery,
                    onValueChange = { state.setConsoleQuery(it) },
                    modifier = Modifier.width(180.dp),
                    placeholder = "Filter log",
                )
            }
            EditorDivider()
            val entries = state.console.filter(state.consoleSeverities, state.consoleQuery)
            val listState = rememberLazyListState()
            LaunchedEffect(entries.size) {
                if (entries.isNotEmpty()) {
                    listState.scrollToItem(entries.lastIndex)
                }
            }
            if (entries.isEmpty()) {
                PanelEmptyState(
                    title = "No log lines",
                    hint = "Adjust the severity filter or run a command below.",
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .background(palette.insetBackground)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    items(entries, key = { it.sequence }) { entry ->
                        ConsoleRow(entry)
                    }
                }
            }
            EditorDivider()
            ConsoleCommandLine(state)
        }
    }
}

@Composable
private fun SeverityChip(
    state: EditorGuiState,
    severity: LogSeverity?,
    label: String,
    count: Int,
    dotColor: Color,
) {
    val selected =
        if (severity == null) {
            state.consoleSeverities == null
        } else {
            state.consoleSeverities == setOf(severity)
        }
    EditorChip(
        text = "$label $count",
        selected = selected,
        onClick = {
            state.setConsoleSeverities(
                when {
                    severity == null -> null
                    selected -> null
                    else -> setOf(severity)
                },
            )
        },
        dotColor = dotColor,
    )
}

@Composable
private fun ConsoleRow(entry: LogEntry) {
    val palette = LocalEditorPalette.current
    val (tag, color) =
        when (entry.severity) {
            LogSeverity.Info -> "info" to palette.info
            LogSeverity.Success -> " ok " to palette.success
            LogSeverity.Warning -> "warn" to palette.warning
            LogSeverity.Error -> "err " to palette.error
            LogSeverity.Command -> "cmd " to palette.accent
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = tag,
            style = EditorTextStyles.monoSmall.copy(color = color),
            modifier = Modifier.width(34.dp),
            maxLines = 1,
        )
        BasicText(
            text = entry.text,
            style =
                EditorTextStyles.mono.copy(
                    color =
                        when (entry.severity) {
                            LogSeverity.Error -> palette.error
                            LogSeverity.Warning -> palette.warning
                            LogSeverity.Command -> palette.accent
                            else -> palette.textPrimary
                        },
                ),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ConsoleCommandLine(state: EditorGuiState) {
    var draft by remember { mutableStateOf("") }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = ">",
            style = EditorTextStyles.mono.copy(color = LocalEditorPalette.current.accent),
            modifier = Modifier.width(16.dp),
            maxLines = 1,
        )
        val palette = LocalEditorPalette.current
        Box(
            modifier =
                Modifier
                    .weight(1f)
                    .height(EditorMetrics.fieldHeight)
                    .background(palette.fieldBackground, RoundedCornerShape(EditorMetrics.cornerRadius))
                    .border(1.dp, palette.fieldBorder, RoundedCornerShape(EditorMetrics.cornerRadius))
                    .padding(horizontal = 6.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (draft.isEmpty()) {
                BasicText(
                    text = "Editor command — help · ↑ history · Tab complete",
                    style = EditorTextStyles.secondary,
                    maxLines = 1,
                )
            }
            BasicTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) {
                                false
                            } else {
                                when (event.key) {
                                    Key.Enter -> {
                                        if (draft.isNotBlank()) {
                                            state.executeConsoleCommand(draft)
                                            draft = ""
                                        }
                                        true
                                    }
                                    Key.DirectionUp -> {
                                        state.consoleHistory.previous(draft)?.let { draft = it }
                                        true
                                    }
                                    Key.DirectionDown -> {
                                        state.consoleHistory.next()?.let { draft = it }
                                        true
                                    }
                                    Key.Tab -> {
                                        val completion = state.completeConsole(draft)
                                        draft = completion.completedLine
                                        if (completion.candidates.size > 1) {
                                            state.console.info(
                                                completion.candidates.joinToString("  "),
                                            )
                                            state.refresh()
                                        }
                                        true
                                    }
                                    else -> false
                                }
                            }
                        },
                singleLine = true,
                textStyle = EditorTextStyles.mono,
                cursorBrush = SolidColor(palette.accent),
            )
        }
        Spacer(Modifier.width(6.dp))
        EditorButton(
            text = "Run",
            onClick = {
                if (draft.isNotBlank()) {
                    state.executeConsoleCommand(draft)
                    draft = ""
                }
            },
        )
    }
}
