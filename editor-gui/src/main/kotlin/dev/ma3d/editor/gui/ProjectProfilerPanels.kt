// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ma3d.editor.ProjectEntry

/**
 * Project browser panel over the editor module's [dev.ma3d.editor.ProjectBrowser]
 * model: kind filter chips, substring search and a file list with sizes.
 * Double-purpose rows: clicking a scene entry reports it in the status bar
 * (actual file opening goes through the File menu / host dialogs).
 */
@Composable
public fun ProjectPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    var kindFilter by remember { mutableStateOf<String?>(null) }
    EditorPanelChrome(
        title = EditorPanel.Project.title,
        modifier = modifier,
        showHeader = showHeader,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.padding(6.dp)) {
                EditorSearchField(
                    value = state.projectQuery,
                    onValueChange = { state.setProjectQuery(it) },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "Search assets",
                )
            }
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                EditorChip(
                    text = "All",
                    selected = kindFilter == null,
                    onClick = { kindFilter = null },
                )
                for (kind in state.projectBrowser.kinds()) {
                    Spacer(Modifier.width(4.dp))
                    EditorChip(
                        text = kind,
                        selected = kindFilter == kind,
                        onClick = { kindFilter = if (kindFilter == kind) null else kind },
                        dotColor = kindColor(kind, palette),
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            val entries =
                state.projectBrowser
                    .search(state.projectQuery)
                    .filter { kindFilter == null || it.kind == kindFilter }
            if (entries.isEmpty()) {
                PanelEmptyState(
                    title = "No assets match",
                    hint = "Clear the search or pick another kind.",
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    items(entries, key = { it.path }) { entry ->
                        ProjectRow(state, entry)
                    }
                }
            }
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
                BasicText(
                    text = "${entries.size} of ${state.projectBrowser.all().size} assets",
                    style = EditorTextStyles.monoSmall,
                    maxLines = 1,
                )
                Spacer(Modifier.weight(1f))
                BasicText(
                    text = formatBytes(state.projectBrowser.totalBytes()),
                    style = EditorTextStyles.monoSmall,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun ProjectRow(
    state: EditorGuiState,
    entry: ProjectEntry,
) {
    val palette = LocalEditorPalette.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val fileName = entry.path.substringAfterLast('/')
    val directory = entry.path.substringBeforeLast('/', "")
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(EditorMetrics.rowHeight)
                .background(if (hovered) palette.hoverBackground else Color.Transparent)
                .hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null) {
                    state.console.info("Selected asset ${entry.path} (${entry.kind}, ${formatBytes(entry.sizeBytes)})")
                    state.refresh()
                }.padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier =
                Modifier
                    .width(8.dp)
                    .height(8.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(kindColor(entry.kind, palette)),
        )
        Spacer(Modifier.width(7.dp))
        BasicText(
            text = fileName,
            style = EditorTextStyles.body,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(6.dp))
        BasicText(
            text = directory,
            style = EditorTextStyles.monoSmall,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        BasicText(
            text = formatBytes(entry.sizeBytes),
            style = EditorTextStyles.monoSmall,
            maxLines = 1,
        )
    }
}

private fun kindColor(
    kind: String,
    palette: EditorPalette,
): Color =
    when (kind.lowercase()) {
        "mesh" -> palette.info
        "texture" -> palette.success
        "material" -> palette.warning
        "scene" -> palette.accent
        "script" -> palette.error
        "audio" -> palette.axisZ
        "prefab" -> palette.axisY
        else -> palette.textSecondary
    }

/** Human-readable byte size (`512 B`, `18.2 KB`, `2.4 MB`). */
public fun formatBytes(bytes: Long): String {
    require(bytes >= 0) { "bytes must be >= 0" }
    return when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${formatFloat(bytes / 1024f)} KB"
        bytes < 1024 * 1024 * 1024 -> "${formatFloat(bytes / (1024f * 1024f))} MB"
        else -> "${formatFloat(bytes / (1024f * 1024f * 1024f))} GB"
    }
}

/**
 * Profiler panel over [dev.ma3d.editor.ProfilerModel]: per-scope mean/max
 * with share bars relative to the frame scope. Legacy summary view: the
 * dock shows LiveProfilerPanel (wave 7); this model is fed by the same
 * real viewport frames through [EditorGuiState.recordViewportFrame].
 */
@Composable
public fun ProfilerPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    EditorPanelChrome(
        title = EditorPanel.Profiler.title,
        modifier = modifier,
        showHeader = showHeader,
    ) {
        val scopes = state.profiler.scopes()
        if (scopes.isEmpty()) {
            PanelEmptyState(
                title = "No samples yet",
                hint = "Profiler scopes appear once the engine loop records frames.",
                modifier = Modifier.fillMaxWidth(),
            )
            return@EditorPanelChrome
        }
        val frameMean =
            state.profiler.mean("frame").takeIf { it > 0.0 }
                ?: scopes.maxOf { state.profiler.mean(it) }
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(8.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth()) {
                FieldLabel(text = "Scope", modifier = Modifier.weight(1f))
                FieldLabel(text = "Mean", modifier = Modifier.width(64.dp))
                FieldLabel(text = "Max", modifier = Modifier.width(64.dp))
            }
            Spacer(Modifier.height(4.dp))
            for (scope in scopes) {
                val mean = state.profiler.mean(scope)
                val max = state.profiler.max(scope)
                val share = if (frameMean > 0.0) (mean / frameMean).toFloat() else 0f
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            text = scope,
                            style =
                                EditorTextStyles.body.copy(
                                    color = if (scope == "frame") palette.accent else palette.textPrimary,
                                ),
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                        )
                        BasicText(
                            text = "${formatFloat(mean.toFloat())} ms",
                            style = EditorTextStyles.mono,
                            modifier = Modifier.width(64.dp),
                            maxLines = 1,
                        )
                        BasicText(
                            text = "${formatFloat(max.toFloat())} ms",
                            style = EditorTextStyles.mono,
                            modifier = Modifier.width(64.dp),
                            maxLines = 1,
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    EditorBar(
                        fraction = share,
                        modifier = Modifier.fillMaxWidth(),
                        color = if (scope == "frame") palette.accent else palette.info,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            val frameMs = state.profiler.mean("frame")
            if (frameMs > 0.0) {
                BasicText(
                    text = "≈ ${formatFloat((1000.0 / frameMs).toFloat())} fps at mean frame time",
                    style = EditorTextStyles.secondary,
                    maxLines = 1,
                )
            }
        }
    }
}
