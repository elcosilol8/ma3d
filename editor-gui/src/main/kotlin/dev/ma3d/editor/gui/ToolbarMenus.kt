// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.ma3d.editor.GizmoMode
import dev.ma3d.editor.PlayState

/*
 * Menu bar, toolbar and status bar.
 *
 * All three are pure renderings of [EditorGuiState] plus the [EditorAction]
 * catalogue: menu entries, enablement, checkmarks (visible panels, active
 * tool) and shortcut text all derive from the same data, so the chrome can
 * never disagree with the keyboard handling.
 */

/** Host callbacks for actions the window layer must perform (dialogs, quit). */
public interface EditorHost {
    /** Performs a host action (Save As / Open / Quit / Save without file). */
    public fun onHostAction(action: EditorAction)
}

/** No-op host used by headless captures and tests. */
public object NoOpEditorHost : EditorHost {
    override fun onHostAction(action: EditorAction): Unit = Unit
}

/**
 * Dispatches [action] through the state, forwarding host actions to [host].
 * Shared by menus, toolbar and keyboard handling in the window layer.
 */
public fun dispatchAction(
    state: EditorGuiState,
    host: EditorHost,
    action: EditorAction,
) {
    val result = state.dispatch(action)
    if (result == EditorGuiState.HOST_ACTION) {
        host.onHostAction(action)
    }
}

/** Top menu bar with drop-down menus. [openMenu] is hoisted by the caller. */
@Composable
public fun EditorMenuBar(
    state: EditorGuiState,
    host: EditorHost,
    openMenu: String?,
    onOpenMenuChange: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .height(EditorMetrics.menuBarHeight)
                .background(palette.panelHeader)
                .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = "Ma3d",
            style = EditorTextStyles.title.copy(color = palette.accent),
            modifier = Modifier.padding(horizontal = 6.dp),
            maxLines = 1,
        )
        for (menu in EditorAction.menus) {
            MenuBarItem(
                state = state,
                host = host,
                menu = menu,
                open = openMenu == menu,
                anyOpen = openMenu != null,
                onOpenMenuChange = onOpenMenuChange,
            )
        }
        Spacer(Modifier.weight(1f))
        BasicText(
            text = state.windowTitle(),
            style = EditorTextStyles.secondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun MenuBarItem(
    state: EditorGuiState,
    host: EditorHost,
    menu: String,
    open: Boolean,
    anyOpen: Boolean,
    onOpenMenuChange: (String?) -> Unit,
) {
    val palette = LocalEditorPalette.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box {
        Box(
            modifier =
                Modifier
                    .height(EditorMetrics.menuBarHeight - 4.dp)
                    .background(
                        when {
                            open -> palette.hoverBackground
                            hovered -> palette.hoverBackground.copy(alpha = 0.6f)
                            else -> Color.Transparent
                        },
                    ).hoverable(interaction)
                    .clickable(interactionSource = interaction, indication = null) {
                        onOpenMenuChange(if (open) null else menu)
                    }.padding(horizontal = 9.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(text = menu, style = EditorTextStyles.body, maxLines = 1)
        }
        if (open) {
            EditorMenu(
                entries = menuEntries(state, host, menu) { onOpenMenuChange(null) },
                modifier =
                    Modifier
                        .offset(y = EditorMetrics.menuBarHeight - 2.dp)
                        .zIndex(10f),
            )
        } else if (anyOpen && hovered) {
            // Hover-switching between open menus, like native menu bars.
            onOpenMenuChange(menu)
        }
    }
}

/** Builds the drop-down entries for [menu] from the action catalogue. */
public fun menuEntries(
    state: EditorGuiState,
    host: EditorHost,
    menu: String,
    closeMenu: () -> Unit,
): List<MenuEntry> {
    val actions = EditorAction.forMenu(menu)
    return actions.mapIndexed { index, action ->
        MenuEntry(
            label = action.label,
            shortcutText = action.shortcutText,
            enabled = state.isEnabled(action),
            checked = isChecked(state, action),
            separatorBefore = needsSeparatorBefore(actions, index),
            onClick = {
                closeMenu()
                dispatchAction(state, host, action)
            },
        )
    }
}

private fun isChecked(
    state: EditorGuiState,
    action: EditorAction,
): Boolean =
    when {
        action.panel != null -> action.panel?.let { state.dock.isVisible(it) } ?: false
        action.gizmoMode != null -> state.tool() == action.gizmoMode
        action == EditorAction.ToggleSnap -> state.snapEnabled
        action == EditorAction.ToggleGrid -> state.showGrid
        action == EditorAction.ToggleLabels -> state.showLabels
        action == EditorAction.Play -> state.session.playState == PlayState.Playing
        else -> false
    }

private fun needsSeparatorBefore(
    actions: List<EditorAction>,
    index: Int,
): Boolean {
    if (index == 0) return false
    val separators =
        setOf(
            EditorAction.Quit,
            EditorAction.Duplicate,
            EditorAction.SelectAll,
            EditorAction.GroupSelection,
            EditorAction.FrameSelection,
            EditorAction.ResetLayout,
            EditorAction.About,
        )
    return actions[index] in separators
}

/** Main toolbar: file/edit shortcuts, play controls and gizmo tools. */
@Composable
public fun EditorToolbar(
    state: EditorGuiState,
    host: EditorHost,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    val playing = state.session.playState == PlayState.Playing
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .height(EditorMetrics.toolbarHeight)
                .background(palette.panelBackground)
                .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EditorIconButton(
            glyph = "＋",
            onClick = { dispatchAction(state, host, EditorAction.AddNode) },
        )
        EditorIconButton(
            glyph = "⧉",
            onClick = { dispatchAction(state, host, EditorAction.Duplicate) },
            enabled = state.isEnabled(EditorAction.Duplicate),
        )
        EditorIconButton(
            glyph = "🗑",
            onClick = { dispatchAction(state, host, EditorAction.Delete) },
            enabled = state.isEnabled(EditorAction.Delete),
        )
        ToolbarDivider()
        EditorIconButton(
            glyph = "↩",
            onClick = { dispatchAction(state, host, EditorAction.Undo) },
            enabled = state.isEnabled(EditorAction.Undo),
        )
        EditorIconButton(
            glyph = "↪",
            onClick = { dispatchAction(state, host, EditorAction.Redo) },
            enabled = state.isEnabled(EditorAction.Redo),
        )
        ToolbarDivider()
        // Play controls, centred like Unreal/Unity.
        Spacer(Modifier.weight(1f))
        EditorButton(
            text = if (playing) "▶ Playing" else "▶ Play",
            onClick = { dispatchAction(state, host, EditorAction.Play) },
            enabled = !playing,
            accent = playing,
        )
        Spacer(Modifier.width(4.dp))
        EditorButton(
            text = "■ Stop",
            onClick = { dispatchAction(state, host, EditorAction.Stop) },
            enabled = playing,
        )
        Spacer(Modifier.width(4.dp))
        EditorButton(
            text = "Step",
            onClick = { dispatchAction(state, host, EditorAction.StepFrame) },
            enabled = playing,
        )
        Spacer(Modifier.weight(1f))
        ToolbarDivider()
        EditorIconButton(
            glyph = "✥",
            onClick = { state.setTool(GizmoMode.TRANSLATE) },
            selected = state.tool() == GizmoMode.TRANSLATE,
        )
        EditorIconButton(
            glyph = "⟳",
            onClick = { state.setTool(GizmoMode.ROTATE) },
            selected = state.tool() == GizmoMode.ROTATE,
        )
        EditorIconButton(
            glyph = "⤡",
            onClick = { state.setTool(GizmoMode.SCALE) },
            selected = state.tool() == GizmoMode.SCALE,
        )
        ToolbarDivider()
        EditorButton(
            text = "Snap",
            onClick = { state.toggleSnap() },
            selected = state.snapEnabled,
        )
        Spacer(Modifier.width(4.dp))
        EditorButton(
            text = "Grid",
            onClick = { state.toggleGrid() },
            selected = state.showGrid,
        )
        Spacer(Modifier.width(4.dp))
        EditorButton(
            text = "Frame",
            onClick = { state.frameSelection() },
        )
    }
}

@Composable
private fun ToolbarDivider() {
    Spacer(Modifier.width(6.dp))
    EditorVerticalDivider()
    Spacer(Modifier.width(6.dp))
}

/** Bottom status bar: last action, scene/selection summary, history depth. */
@Composable
public fun EditorStatusBar(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    val playing = state.session.playState == PlayState.Playing
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .height(EditorMetrics.statusBarHeight)
                .background(palette.panelHeader)
                .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = if (playing) "●" else "○",
            style =
                EditorTextStyles.bodySmall.copy(
                    color = if (playing) palette.playActive else palette.textDisabled,
                ),
            maxLines = 1,
        )
        Spacer(Modifier.width(6.dp))
        BasicText(
            text = state.statusMessage,
            style = EditorTextStyles.bodySmall,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val selection = state.primarySelection()
        BasicText(
            text = if (selection == null) "no selection" else "selected: ${selection.name}",
            style = EditorTextStyles.monoSmall,
            maxLines = 1,
        )
        Spacer(Modifier.width(14.dp))
        BasicText(
            text = "${state.session.scene.nodeCount()} nodes",
            style = EditorTextStyles.monoSmall,
            maxLines = 1,
        )
        Spacer(Modifier.width(14.dp))
        BasicText(
            text = "undo ${state.session.commands.undoDepth} · redo ${state.session.commands.redoDepth}",
            style = EditorTextStyles.monoSmall,
            maxLines = 1,
        )
        Spacer(Modifier.width(14.dp))
        BasicText(
            text = if (state.session.isSceneDirty()) "unsaved changes" else "saved",
            style =
                EditorTextStyles.monoSmall.copy(
                    color = if (state.session.isSceneDirty()) palette.warning else palette.success,
                ),
            maxLines = 1,
        )
    }
}
