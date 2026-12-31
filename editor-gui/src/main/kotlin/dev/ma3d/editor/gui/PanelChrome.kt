// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp

/**
 * Panel chrome: header bar with title and optional header actions, then the
 * panel body. Tab groups render their own header (see EditorApp) and pass
 * [showHeader] = false.
 */
@Composable
public fun EditorPanelChrome(
    title: String,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
    headerActions: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val palette = LocalEditorPalette.current
    Column(
        modifier =
            modifier
                .background(palette.panelBackground)
                .border(1.dp, palette.panelBorder),
    ) {
        if (showHeader) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(EditorMetrics.panelHeaderHeight)
                        .background(palette.panelHeader)
                        .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = title.uppercase(),
                    style = EditorTextStyles.panelTitle,
                    maxLines = 1,
                )
                Spacer(Modifier.weight(1f))
                if (headerActions != null) {
                    headerActions()
                }
            }
            EditorDivider()
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            content()
        }
    }
}

/**
 * Draggable dock splitter. [vertical] splitters divide left/right panels
 * (drag horizontally); horizontal ones divide top/bottom panels.
 * [onDrag] receives the pointer position in the parent's coordinate space
 * through accumulated deltas: callers pass the splitter's current centre as
 * [startPosition] and apply the accumulated offset.
 */
@Composable
public fun DockSplitter(
    vertical: Boolean,
    startPosition: Float,
    onDragTo: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var dragging by remember { mutableStateOf(false) }
    var accumulated by remember(startPosition) { mutableStateOf(0f) }
    val color = if (hovered || dragging) palette.splitterHover else palette.splitter
    Box(
        modifier =
            modifier
                .background(color)
                .hoverable(interaction)
                .pointerHoverIcon(
                    if (vertical) PointerIcon.Hand else PointerIcon.Hand,
                ).pointerInput(vertical, startPosition) {
                    detectDragGestures(
                        onDragStart = {
                            dragging = true
                            accumulated = 0f
                        },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false },
                    ) { change, dragAmount ->
                        change.consume()
                        accumulated += if (vertical) dragAmount.x else dragAmount.y
                        onDragTo(startPosition + accumulated)
                    }
                },
    )
}
