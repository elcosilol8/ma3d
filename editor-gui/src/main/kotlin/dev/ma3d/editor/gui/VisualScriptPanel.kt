// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ma3d.editor.GraphAlign
import dev.ma3d.editor.GraphPoint
import dev.ma3d.editor.VisualNodeCatalog
import dev.ma3d.editor.VisualNodeDescriptor
import dev.ma3d.editor.VisualParamKind
import dev.ma3d.editor.VisualTemplates

/**
 * Visual Script panel: node canvas + palette search + generated-Rotlang
 * preview + issue list + selected-node parameter inspector.
 *
 * This is Emanuel's "visual nodes generate Rotlang" decision made visible:
 * every edit regenerates the preview from the same graph value, issues
 * from validation point at their node, and the palette is a ranked search
 * over the catalog (favourites/recents first), filtered by port type when
 * a wire is dropped on empty canvas.
 */
@Composable
public fun VisualScriptPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val visual = state.visualScript
    // Subscribe to visual-state changes.
    val revision = visual.revision
    EditorPanelChrome(
        title = visual.text("panel.visualScript"),
        modifier = modifier,
        showHeader = showHeader,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .focusRequester(FocusRequester())
                    .onPreviewKeyEvent { event -> handleVisualKey(visual, event) },
        ) {
            VisualToolbar(visual)
            EditorDivider()
            Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    VisualScriptCanvas(visual, Modifier.fillMaxSize())
                    if (visual.paletteOpen) {
                        NodePalettePopup(
                            visual,
                            modifier =
                                Modifier
                                    .align(Alignment.TopStart)
                                    .padding(12.dp)
                                    .width(320.dp),
                        )
                    }
                }
                if (visual.showPreview) {
                    Box(
                        modifier =
                            Modifier
                                .width(1.dp)
                                .fillMaxHeight()
                                .background(LocalEditorPalette.current.panelBorder),
                    )
                    Column(
                        modifier =
                            Modifier
                                .width(340.dp)
                                .fillMaxHeight()
                                .background(LocalEditorPalette.current.insetBackground),
                    ) {
                        SelectedNodeInspector(visual)
                        EditorDivider()
                        RotlangPreview(visual, Modifier.weight(1f))
                        EditorDivider()
                        IssueList(visual)
                    }
                }
            }
            EditorDivider()
            VisualStatusBar(visual)
        }
    }
    // Keep the revision read meaningful for the compiler.
    check(revision >= 0)
}

private fun handleVisualKey(
    visual: VisualScriptGuiState,
    event: androidx.compose.ui.input.key.KeyEvent,
): Boolean {
    visual.shiftDown = event.isShiftPressed
    visual.altDown = event.isAltPressed
    visual.ctrlDown = event.isCtrlPressed
    if (event.type != KeyEventType.KeyDown) return false
    if (visual.paletteOpen) {
        val paletteKey =
            when {
                event.key == Key.DirectionDown -> dev.ma3d.editor.PaletteKey.DOWN
                event.key == Key.DirectionUp -> dev.ma3d.editor.PaletteKey.UP
                event.key == Key.PageDown -> dev.ma3d.editor.PaletteKey.PAGE_DOWN
                event.key == Key.PageUp -> dev.ma3d.editor.PaletteKey.PAGE_UP
                event.key == Key.MoveHome -> dev.ma3d.editor.PaletteKey.HOME
                event.key == Key.MoveEnd -> dev.ma3d.editor.PaletteKey.END
                event.key == Key.Enter -> dev.ma3d.editor.PaletteKey.ENTER
                event.key == Key.Escape -> dev.ma3d.editor.PaletteKey.ESCAPE
                event.key == Key.Tab -> dev.ma3d.editor.PaletteKey.TAB
                event.key == Key.F && event.isCtrlPressed ->
                    dev.ma3d.editor.PaletteKey.FAVOURITE
                else -> null
            }
        if (paletteKey != null) return visual.handlePaletteKey(paletteKey)
    }
    return handleVisualCtrlKey(visual, event) ?: handleVisualPlainKey(visual, event)
}

private fun handleVisualCtrlKey(
    visual: VisualScriptGuiState,
    event: androidx.compose.ui.input.key.KeyEvent,
): Boolean? {
    if (!event.isCtrlPressed) return null
    return when {
        event.key == Key.Z && event.isShiftPressed -> {
            visual.redo()
            true
        }
        event.key == Key.Z -> {
            visual.undo()
            true
        }
        event.key == Key.D -> {
            visual.duplicateSelection()
            true
        }
        event.key == Key.C -> {
            visual.copySelection()
            true
        }
        event.key == Key.V -> {
            visual.paste()
            true
        }
        event.key == Key.A -> {
            visual.selectAll()
            true
        }
        event.key == Key.K -> {
            visual.openPalette(GraphPoint(visual.camera.centerX, visual.camera.centerY))
            true
        }
        event.key == Key.L -> {
            visual.autoLayout()
            true
        }
        else -> null
    }
}

private fun handleVisualPlainKey(
    visual: VisualScriptGuiState,
    event: androidx.compose.ui.input.key.KeyEvent,
): Boolean {
    val ctrl = event.isCtrlPressed
    return when {
        event.key == Key.Delete || event.key == Key.Backspace -> {
            visual.deleteSelection()
            true
        }
        event.key == Key.Escape -> {
            if (visual.paletteOpen) visual.closePalette() else visual.cancelWireDrag()
            true
        }
        event.key == Key.F && !ctrl -> {
            visual.frameAll(1200f, 700f)
            true
        }
        event.key == Key.DirectionLeft -> {
            visual.session.nudgeSelection(if (event.isShiftPressed) -20f else -1f, 0f)
            visual.refresh()
            true
        }
        event.key == Key.DirectionRight -> {
            visual.session.nudgeSelection(if (event.isShiftPressed) 20f else 1f, 0f)
            visual.refresh()
            true
        }
        event.key == Key.DirectionUp -> {
            visual.session.nudgeSelection(0f, if (event.isShiftPressed) -20f else -1f)
            visual.refresh()
            true
        }
        event.key == Key.DirectionDown -> {
            visual.session.nudgeSelection(0f, if (event.isShiftPressed) 20f else 1f)
            visual.refresh()
            true
        }
        else -> false
    }
}

@Composable
private fun VisualToolbar(visual: VisualScriptGuiState) {
    val palette = LocalEditorPalette.current
    val graph = visual.session.graph
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(34.dp)
                .background(palette.panelHeader)
                .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EditorButton(
            text = "+ ${visual.text("action.addNode")}",
            onClick = {
                visual.openPalette(GraphPoint(visual.camera.centerX - 90f, visual.camera.centerY - 40f))
            },
            accent = true,
        )
        Spacer(Modifier.width(6.dp))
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
        Spacer(Modifier.width(6.dp))
        EditorButton(text = visual.text("action.autoLayout"), onClick = { visual.autoLayout() })
        Spacer(Modifier.width(4.dp))
        EditorButton(
            text = visual.text("action.frameAll"),
            onClick = { visual.frameAll(1200f, 700f) },
        )
        Spacer(Modifier.width(6.dp))
        EditorChip(
            text = "Snap",
            selected = visual.snapEnabled,
            onClick = { visual.toggleSnap() },
        )
        Spacer(Modifier.width(4.dp))
        EditorChip(
            text = "Rotlang",
            selected = visual.showPreview,
            onClick = { visual.togglePreview() },
        )
        Spacer(Modifier.width(10.dp))
        // Template gallery shortcuts.
        for (template in VisualTemplates.all()) {
            EditorChip(
                text = template.title,
                selected = graph.name == template.graph.name,
                onClick = { visual.loadTemplate(template.id) },
            )
            Spacer(Modifier.width(4.dp))
        }
        Spacer(Modifier.weight(1f))
        PanelBadge(
            text = visual.text("visual.nodes", mapOf("count" to graph.nodes.size)),
            color = palette.info,
        )
        Spacer(Modifier.width(6.dp))
        PanelBadge(
            text = visual.text("visual.links", mapOf("count" to graph.links.size)),
            color = palette.textSecondary,
        )
        Spacer(Modifier.width(6.dp))
        val errors = visual.errorCount()
        PanelBadge(
            text =
                if (errors == 0) {
                    visual.text("visual.noIssues")
                } else {
                    visual.text("visual.issues", mapOf("count" to errors))
                },
            color = if (errors == 0) palette.success else palette.error,
        )
        Spacer(Modifier.width(6.dp))
        PanelBadge(
            text = visual.text("visual.zoom", mapOf("percent" to (visual.camera.zoom * 100).toInt())),
            color = palette.textSecondary,
        )
    }
}

@Composable
private fun VisualStatusBar(visual: VisualScriptGuiState) {
    val palette = LocalEditorPalette.current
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
            text = visual.statusMessage,
            style = EditorTextStyles.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        val selected = visual.session.selection
        BasicText(
            text =
                when {
                    selected.isEmpty() -> visual.session.graph.name + ".rot"
                    selected.size == 1 -> selected.first()
                    else -> "${selected.size} selected"
                },
            style = EditorTextStyles.monoSmall,
            maxLines = 1,
        )
        if (visual.session.dirty) {
            Spacer(Modifier.width(8.dp))
            PanelBadge(text = "unsaved", color = palette.warning)
        }
    }
}

/** Searchable node palette; rows show category colour and port summary. */
@Composable
public fun NodePalettePopup(
    visual: VisualScriptGuiState,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    val results = visual.paletteResults()
    visual.paletteNavigator.setResults(results)
    val highlightedIndex = visual.paletteNavigator.navigator.highlightedIndex
    val windowStart = visual.paletteNavigator.navigator.windowStart(12)
    val window = results.drop(windowStart).take(12)
    Column(
        modifier =
            modifier
                .background(palette.menuBackground, RoundedCornerShape(6.dp))
                .border(1.dp, palette.menuBorder, RoundedCornerShape(6.dp))
                .padding(8.dp)
                .semantics { contentDescription = visual.text("action.searchNodes") },
    ) {
        EditorSearchField(
            value = visual.paletteQuery,
            onValueChange = { visual.setPaletteQuery(it) },
            placeholder = visual.text("action.searchNodes"),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        if (visual.palettePortFilter != null) {
            BasicText(
                text = "Compatible with ${visual.palettePortFilter}",
                style = EditorTextStyles.monoSmall.copy(color = palette.accent),
                maxLines = 1,
            )
            Spacer(Modifier.height(4.dp))
        }
        Column(
            modifier =
                Modifier
                    .height(340.dp)
                    .verticalScroll(rememberScrollState()),
        ) {
            if (results.isEmpty()) {
                BasicText(
                    text = "No nodes match “${visual.paletteQuery}”",
                    style = EditorTextStyles.secondary,
                    modifier = Modifier.padding(8.dp),
                )
            }
            var lastCategory: String? = null
            for ((offset, descriptor) in window.withIndex()) {
                if (visual.paletteQuery.isBlank() && descriptor.category.title != lastCategory) {
                    lastCategory = descriptor.category.title
                    BasicText(
                        text = descriptor.category.title.uppercase(),
                        style = EditorTextStyles.panelTitle,
                        modifier = Modifier.padding(start = 6.dp, top = 8.dp, bottom = 2.dp),
                        maxLines = 1,
                    )
                }
                PaletteRow(visual, descriptor, highlighted = windowStart + offset == highlightedIndex)
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                text =
                    visual.text("palette.hint") + " · Tab category · Ctrl+F favourite · " +
                        visual.paletteNavigator.positionLabel(),
                style = EditorTextStyles.monoSmall,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            EditorButton(text = "Close", onClick = { visual.closePalette() })
        }
    }
}

@Composable
private fun PaletteRow(
    visual: VisualScriptGuiState,
    descriptor: VisualNodeDescriptor,
    highlighted: Boolean = false,
) {
    val palette = LocalEditorPalette.current
    val probe =
        dev.ma3d.editor.VisualNode("probe", descriptor.kind, params = descriptor.defaultParams())
    val inputs =
        dev.ma3d.editor.VisualNodePorts
            .inputs(probe)
            .size
    val outputs =
        dev.ma3d.editor.VisualNodePorts
            .outputs(probe)
            .size
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(
                    if (highlighted) palette.selectionBackground else androidx.compose.ui.graphics.Color.Transparent,
                    RoundedCornerShape(4.dp),
                ).border(
                    1.dp,
                    if (highlighted) palette.selectionBorder else androidx.compose.ui.graphics.Color.Transparent,
                    RoundedCornerShape(4.dp),
                ).clickable { visual.addNodeFromPalette(descriptor.kind) }
                .padding(horizontal = 6.dp, vertical = 4.dp)
                .semantics {
                    contentDescription =
                        "${descriptor.title}. ${descriptor.description} $inputs inputs, $outputs outputs"
                },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier =
                Modifier
                    .width(10.dp)
                    .height(22.dp)
                    .background(categoryColor(palette, descriptor.category), RoundedCornerShape(2.dp)),
        )
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            BasicText(
                text = descriptor.title,
                style =
                    EditorTextStyles.body.copy(
                        color = if (highlighted) palette.accent else palette.textPrimary,
                    ),
                maxLines = 1,
            )
            BasicText(
                text = descriptor.description,
                style = EditorTextStyles.secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (visual.usage.isFavourite(descriptor.kind)) {
            BasicText(text = "★", style = EditorTextStyles.bodySmall.copy(color = palette.accent))
            Spacer(Modifier.width(4.dp))
        }
        BasicText(
            text = "$inputs→$outputs",
            style = EditorTextStyles.monoSmall,
            maxLines = 1,
        )
        Spacer(Modifier.width(6.dp))
        BasicText(
            text = if (visual.usage.isFavourite(descriptor.kind)) "★" else "☆",
            style = EditorTextStyles.bodySmall.copy(color = palette.textSecondary),
            modifier =
                Modifier
                    .clickable {
                        visual.usage.toggleFavourite(descriptor.kind)
                        visual.refresh()
                    }.padding(2.dp),
            maxLines = 1,
        )
    }
}

/** Parameter editor for the single selected node (or a multi summary). */
@Composable
public fun SelectedNodeInspector(visual: VisualScriptGuiState) {
    val palette = LocalEditorPalette.current
    val selection = visual.session.selection
    Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
        BasicText(
            text = visual.text("panel.inspector").uppercase(),
            style = EditorTextStyles.panelTitle,
            maxLines = 1,
        )
        Spacer(Modifier.height(6.dp))
        when {
            selection.isEmpty() -> {
                BasicText(
                    text = "Select a node to edit its parameters.\nDrag from a port to connect; drop on empty canvas for compatible nodes.",
                    style = EditorTextStyles.secondary,
                )
            }
            selection.size > 1 -> MultiSelectionInspector(visual, selection.size)
            else -> {
                val node = visual.session.graph.node(selection.first())
                if (node != null) {
                    val descriptor = VisualNodeCatalog.descriptor(node.kind)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier =
                                Modifier
                                    .width(10.dp)
                                    .height(20.dp)
                                    .background(categoryColor(palette, descriptor.category), RoundedCornerShape(2.dp)),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            BasicText(
                                text = descriptor.titleFor(node),
                                style = EditorTextStyles.title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            BasicText(
                                text = "${node.id} · ${descriptor.category.title}",
                                style = EditorTextStyles.monoSmall,
                                maxLines = 1,
                            )
                        }
                        EditorChip(
                            text = "⚑",
                            selected = visual.debugger.hasBreakpoint(node.id),
                            onClick = {
                                visual.debugger.toggleBreakpoint(node.id)
                                visual.refresh()
                            },
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    BasicText(text = descriptor.description, style = EditorTextStyles.secondary)
                    for (spec in descriptor.params) {
                        Spacer(Modifier.height(8.dp))
                        FieldLabel(spec.label)
                        Spacer(Modifier.height(2.dp))
                        when (spec.kind) {
                            VisualParamKind.BOOLEAN, VisualParamKind.CHOICE -> {
                                Row {
                                    for (choice in spec.choices) {
                                        EditorChip(
                                            text = choice,
                                            selected = node.params[spec.name] == choice,
                                            onClick = { visual.setParam(node.id, spec.name, choice) },
                                        )
                                        Spacer(Modifier.width(4.dp))
                                    }
                                }
                            }
                            else -> {
                                EditorTextField(
                                    value = node.params[spec.name] ?: spec.defaultValue,
                                    onCommit = { visual.setParam(node.id, spec.name, it) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                        if (spec.help.isNotBlank()) {
                            BasicText(text = spec.help, style = EditorTextStyles.monoSmall)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row {
                        EditorButton(
                            text = visual.text("action.duplicate"),
                            onClick = { visual.duplicateSelection() },
                        )
                        Spacer(Modifier.width(4.dp))
                        EditorButton(
                            text = visual.text("action.deleteSelection"),
                            onClick = { visual.deleteSelection() },
                        )
                    }
                }
            }
        }
    }
}

/** Align/duplicate/delete actions for a multi-node selection. */
@Composable
private fun MultiSelectionInspector(
    visual: VisualScriptGuiState,
    count: Int,
) {
    BasicText(
        text = "$count nodes selected",
        style = EditorTextStyles.body,
        maxLines = 1,
    )
    Spacer(Modifier.height(6.dp))
    Row {
        EditorButton(text = "Align left", onClick = { visual.alignSelection(GraphAlign.LEFT) })
        Spacer(Modifier.width(4.dp))
        EditorButton(text = "Align top", onClick = { visual.alignSelection(GraphAlign.TOP) })
        Spacer(Modifier.width(4.dp))
        EditorButton(
            text = "Distribute",
            onClick = { visual.alignSelection(GraphAlign.DISTRIBUTE_X) },
        )
    }
    Spacer(Modifier.height(4.dp))
    Row {
        EditorButton(text = visual.text("action.duplicate"), onClick = { visual.duplicateSelection() })
        Spacer(Modifier.width(4.dp))
        EditorButton(text = visual.text("action.deleteSelection"), onClick = { visual.deleteSelection() })
    }
}
