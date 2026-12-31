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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ma3d.core.SceneNode
import dev.ma3d.editor.HierarchyEntry

/**
 * Scene hierarchy panel: searchable tree of nodes with collapse toggles,
 * multi-selection (Ctrl+click), kind glyphs and a footer with scene stats.
 *
 * Rows come from [EditorGuiState.visibleHierarchy], which already applied
 * collapse state and the search filter; this file only renders them and
 * forwards gestures back to the state.
 */
@Composable
public fun HierarchyPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    EditorPanelChrome(
        title = EditorPanel.Hierarchy.title,
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            EditorIconButton(glyph = "+", onClick = { state.addNode("Node") })
            EditorIconButton(glyph = "⤢", onClick = { state.expandAll() })
            EditorIconButton(glyph = "⤡", onClick = { state.collapseAll() })
        },
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.padding(6.dp)) {
                EditorSearchField(
                    value = state.hierarchyFilter,
                    onValueChange = { state.setHierarchyFilter(it) },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "Search nodes",
                )
            }
            val rows = state.visibleHierarchy()
            if (rows.isEmpty()) {
                PanelEmptyState(
                    title = "No nodes match",
                    hint = "Clear the search to see the whole scene.",
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    items(rows, key = { entry -> entry.indexPath.joinToString("/") + ":" + entry.node.name }) { entry ->
                        HierarchyRow(state, entry)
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
                    text = "${state.session.scene.nodeCount()} nodes",
                    style = EditorTextStyles.monoSmall,
                    maxLines = 1,
                )
                Spacer(Modifier.weight(1f))
                val selectedCount = state.selection().size
                BasicText(
                    text = if (selectedCount == 0) "no selection" else "$selectedCount selected",
                    style = EditorTextStyles.monoSmall,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun HierarchyRow(
    state: EditorGuiState,
    entry: HierarchyEntry,
) {
    val palette = LocalEditorPalette.current
    val node = entry.node
    val selected = state.isSelected(node)
    val primary = state.primarySelection() === node
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val background =
        when {
            primary -> palette.selectionBackground
            selected -> palette.hoverBackground
            hovered -> palette.hoverBackground.copy(alpha = 0.55f)
            else -> Color.Transparent
        }
    val indent = EditorMetrics.indentPerDepth * entry.depth
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(EditorMetrics.rowHeight)
                .background(background)
                .hoverable(interaction)
                .pointerInput(node) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull() ?: continue
                            if (change.pressed && !change.previousPressed) {
                                if (event.keyboardModifiers.isCtrlPressed) {
                                    state.toggleNode(node)
                                } else {
                                    state.selectNode(node)
                                }
                                change.consume()
                            }
                        }
                    }
                }.padding(start = 4.dp + indent, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Collapse toggle (or spacer for leaves) keeps names aligned.
        if (node.children.isNotEmpty() && state.hierarchyFilter.isBlank()) {
            val collapsed = state.isCollapsed(entry.indexPath)
            BasicText(
                text = if (collapsed) "▸" else "▾",
                style = EditorTextStyles.secondary,
                modifier =
                    Modifier
                        .width(14.dp)
                        .clickable { state.toggleCollapsed(entry.indexPath) },
                maxLines = 1,
            )
        } else {
            Spacer(Modifier.width(14.dp))
        }
        NodeKindGlyph(node)
        Spacer(Modifier.width(5.dp))
        BasicText(
            text = node.name,
            style =
                EditorTextStyles.body.copy(
                    color = if (primary) palette.accent else palette.textPrimary,
                ),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (node.children.isNotEmpty()) {
            BasicText(
                text = node.children.size.toString(),
                style = EditorTextStyles.monoSmall,
                maxLines = 1,
            )
        }
        if (node.entity != null) {
            Spacer(Modifier.width(4.dp))
            Box(
                modifier =
                    Modifier
                        .size(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(palette.info),
            )
        }
    }
}

/** Coloured kind glyph inferred from the node name (light/camera/mesh/...). */
@Composable
private fun NodeKindGlyph(node: SceneNode) {
    val palette = LocalEditorPalette.current
    val (glyph, color) = nodeKind(node)
    val tint =
        when (color) {
            NodeKindColor.Accent -> palette.accent
            NodeKindColor.Info -> palette.info
            NodeKindColor.Success -> palette.success
            NodeKindColor.Warning -> palette.warning
            NodeKindColor.Secondary -> palette.textSecondary
        }
    Box(
        modifier =
            Modifier
                .size(15.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(palette.insetBackground),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = glyph,
            style = EditorTextStyles.monoSmall.copy(color = tint),
            maxLines = 1,
        )
    }
}

private enum class NodeKindColor {
    Accent,
    Info,
    Success,
    Warning,
    Secondary,
}

/**
 * Heuristic node-kind classification for hierarchy/viewport glyphs. The
 * engine model has no component tags yet, so the GUI infers kind from the
 * conventional names the editor itself creates (Light/Camera/Mesh/...).
 */
public fun nodeKindName(node: SceneNode): String = nodeKind(node).first

private fun nodeKind(node: SceneNode): Pair<String, NodeKindColor> {
    val name = node.name.lowercase()
    return when {
        node.parent == null -> "◆" to NodeKindColor.Accent
        "light" in name || "sun" in name -> "☀" to NodeKindColor.Warning
        "camera" in name || "cam" in name -> "▣" to NodeKindColor.Info
        "player" in name ||
            "hips" in name ||
            "spine" in name ||
            "head" in name ||
            "arm" in name ||
            "leg" in name -> "♟" to NodeKindColor.Success
        "trigger" in name || "checkpoint" in name || "spawn" in name -> "◎" to NodeKindColor.Info
        "pickup" in name -> "✦" to NodeKindColor.Warning
        node.children.isNotEmpty() -> "▸" to NodeKindColor.Secondary
        else -> "■" to NodeKindColor.Secondary
    }
}
