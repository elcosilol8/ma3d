// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

/**
 * Root composable of the editor window.
 *
 * Layout: menu bar, toolbar, dock area, status bar. The dock area is solved
 * by [GuiDockLayout] for the available size and panels/splitters/tab groups
 * are placed absolutely from the solved rectangles, so the same code path
 * renders the live window and the headless [androidx.compose.ui.ImageComposeScene]
 * captures at any size.
 */
@Composable
public fun EditorApp(
    state: EditorGuiState,
    host: EditorHost = NoOpEditorHost,
    modifier: Modifier = Modifier,
) {
    EditorTheme(theme = state.theme()) {
        val palette = LocalEditorPalette.current
        var openMenu by remember { mutableStateOf<String?>(null) }
        val focusRequester = remember { FocusRequester() }
        LaunchedEffect(Unit) {
            runCatching { focusRequester.requestFocus() }
        }
        // Reading revision subscribes the whole chrome to state changes.
        @Suppress("UNUSED_EXPRESSION")
        state.revision
        Column(
            modifier =
                modifier
                    .fillMaxSize()
                    .background(palette.windowBackground)
                    .focusRequester(focusRequester)
                    .focusable()
                    .onKeyEvent { event -> handleKeyEvent(state, host, event) },
        ) {
            EditorMenuBar(
                state = state,
                host = host,
                openMenu = openMenu,
                onOpenMenuChange = { openMenu = it },
                modifier = Modifier.zIndex(5f),
            )
            EditorDivider()
            EditorToolbar(state = state, host = host)
            EditorDivider()
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth(),
            ) {
                DockArea(state)
                if (state.showShortcuts) {
                    ShortcutsOverlay(state)
                }
                if (state.showAbout) {
                    AboutOverlay(state)
                }
                if (state.renameTarget != null) {
                    RenameOverlay(state)
                }
                if (state.commandPalette.isOpen) {
                    CommandPaletteOverlay(state)
                }
            }
            EditorDivider()
            EditorStatusBar(state = state)
        }
    }
}

/** Dock area: solved panels, tab groups and draggable splitters. */
@Composable
private fun DockArea(state: EditorGuiState) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val width = maxWidth.value
        val height = maxHeight.value
        if (width <= 0f || height <= 0f) return@BoxWithConstraints
        val solved = state.dock.solve(width, height)
        val tabbedPanelIds = solved.tabGroups.flatMap { it.panelIds }.toSet()
        // Standalone panels.
        for ((panelId, rect) in solved.panels) {
            if (panelId in tabbedPanelIds) continue
            val panel = EditorPanel.byId(panelId) ?: continue
            Box(
                modifier =
                    Modifier
                        .offset(x = rect.x.dp, y = rect.y.dp)
                        .size(width = rect.width.dp, height = rect.height.dp),
            ) {
                PanelContent(state, panel, showHeader = true)
            }
        }
        // Tab groups: tab strip + active panel.
        for (group in solved.tabGroups) {
            val rect = group.rect
            Box(
                modifier =
                    Modifier
                        .offset(x = rect.x.dp, y = rect.y.dp)
                        .size(width = rect.width.dp, height = rect.height.dp),
            ) {
                TabGroupContent(state, group)
            }
        }
        // Splitters on top so they receive drags at panel boundaries.
        for (splitter in solved.splitters) {
            val vertical = splitter.axis == dev.ma3d.editor.DockAxis.HORIZONTAL
            val startPosition =
                if (vertical) {
                    splitter.rect.x + splitter.rect.width / 2f
                } else {
                    splitter.rect.y + splitter.rect.height / 2f
                }
            DockSplitter(
                vertical = vertical,
                startPosition = startPosition,
                onDragTo = { position -> state.dragSplitter(splitter, position) },
                modifier =
                    Modifier
                        .offset(x = splitter.rect.x.dp, y = splitter.rect.y.dp)
                        .size(width = splitter.rect.width.dp, height = splitter.rect.height.dp)
                        .zIndex(4f),
            )
        }
    }
}

@Composable
private fun TabGroupContent(
    state: EditorGuiState,
    group: TabGroup,
) {
    val palette = LocalEditorPalette.current
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(palette.panelBackground)
                .border(1.dp, palette.panelBorder),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(EditorMetrics.tabHeight)
                    .background(palette.tabInactive)
                    .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            for (panelId in group.panelIds) {
                val panel = EditorPanel.byId(panelId) ?: continue
                val active = panelId == group.activePanelId
                Box(
                    modifier =
                        Modifier
                            .height(EditorMetrics.tabHeight - 3.dp)
                            .clip(
                                RoundedCornerShape(
                                    topStart = EditorMetrics.cornerRadius,
                                    topEnd = EditorMetrics.cornerRadius,
                                ),
                            ).background(if (active) palette.tabActive else palette.tabInactive)
                            .clickable { state.activatePanelTab(panel) }
                            .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = panel.title,
                        style =
                            EditorTextStyles.bodySmall.copy(
                                color = if (active) palette.accent else palette.textSecondary,
                            ),
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.width(2.dp))
            }
        }
        EditorDivider()
        val activePanel = EditorPanel.byId(group.activePanelId)
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (activePanel != null) {
                PanelContent(state, activePanel, showHeader = false)
            }
        }
    }
}

/** Renders one panel by catalogue entry. */
@Suppress("CyclomaticComplexMethod") // exhaustive panel dispatch: one branch per panel
@Composable
private fun PanelContent(
    state: EditorGuiState,
    panel: EditorPanel,
    showHeader: Boolean,
) {
    when (panel) {
        EditorPanel.Hierarchy -> HierarchyPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.Viewport -> ViewportPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.Inspector -> InspectorPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.Console -> ConsolePanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.Timeline -> TimelinePanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.Material -> MaterialPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.Project -> ProjectPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.Profiler -> LiveProfilerPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.Assets -> AssetStudioPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.FrameProfiler -> FrameProfilerPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.VisualScript -> VisualScriptPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.History -> HistoryPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.DeepInspector -> DeepInspectorPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.Preferences -> PreferencesPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.Diagnostics -> DiagnosticsPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.Search -> GlobalSearchPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.ProfilerDeep -> ProfilerDeepPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.AssetInsights -> AssetInsightsPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.VisualSync -> VisualSyncPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.BuildReadiness -> BuildReadinessPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.AssetPipeline -> AssetPipelinePanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.VisualDebugger -> VisualDebuggerPanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.ProfilerTimeline -> ProfilerTimelinePanel(state, Modifier.fillMaxSize(), showHeader)
        EditorPanel.StudioQuality -> StudioQualityPanel(state, Modifier.fillMaxSize(), showHeader)
    }
}

// ----- overlays -----

@Composable
private fun OverlayCard(
    title: String,
    onClose: () -> Unit,
    content: @Composable () -> Unit,
) {
    val palette = LocalEditorPalette.current
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(palette.windowBackground.copy(alpha = 0.72f))
                .clickable { onClose() }
                .zIndex(20f),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier =
                Modifier
                    .width(520.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(palette.panelBackground)
                    .border(1.dp, palette.menuBorder, RoundedCornerShape(6.dp))
                    .clickable(
                        interactionSource =
                            remember {
                                androidx.compose.foundation.interaction
                                    .MutableInteractionSource()
                            },
                        indication = null,
                    ) { }
                    .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(text = title, style = EditorTextStyles.title, modifier = Modifier.weight(1f))
                EditorIconButton(glyph = "×", onClick = onClose)
            }
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun ShortcutsOverlay(state: EditorGuiState) {
    OverlayCard(title = "Keyboard Shortcuts", onClose = { state.closeOverlays() }) {
        Column(
            modifier =
                Modifier
                    .height(420.dp)
                    .verticalScroll(rememberScrollState()),
        ) {
            for (menu in EditorAction.menus) {
                BasicText(
                    text = menu.uppercase(),
                    style = EditorTextStyles.panelTitle,
                    modifier = Modifier.padding(top = 10.dp, bottom = 4.dp),
                )
                for (action in EditorAction.forMenu(menu)) {
                    if (action.shortcut == null) continue
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .height(22.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            text = action.label,
                            style = EditorTextStyles.body,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                        )
                        BasicText(
                            text = action.shortcutText,
                            style = EditorTextStyles.mono,
                            maxLines = 1,
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            BasicText(
                text = "Arrow keys move the hierarchy selection; Left/Right/PageUp/PageDown nudge nodes.",
                style = EditorTextStyles.secondary,
            )
        }
    }
}

@Composable
private fun AboutOverlay(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    OverlayCard(title = "About Ma3d Editor", onClose = { state.closeOverlays() }) {
        BasicText(
            text = "Ma3d is an Unreal-lite game engine in Kotlin with the Rotlang scripting language.",
            style = EditorTextStyles.body,
        )
        Spacer(Modifier.height(8.dp))
        BasicText(
            text =
                "This editor is a Compose Multiplatform desktop frontend over the headless " +
                    "editor models (docking, inspector, material graph, timeline, undoable commands). " +
                    "The viewport embeds rendered frames through a frame-source bridge; " +
                    "the GPU renderer connects through the same interface.",
            style = EditorTextStyles.secondary,
        )
        Spacer(Modifier.height(12.dp))
        Row(modifier = Modifier.fillMaxWidth()) {
            PanelBadge(text = "Kotlin 2.0.21", color = palette.info)
            Spacer(Modifier.width(6.dp))
            PanelBadge(text = "Compose Multiplatform 1.7.3", color = palette.accent)
            Spacer(Modifier.width(6.dp))
            PanelBadge(text = "Skiko 0.8.18", color = palette.success)
        }
        Spacer(Modifier.height(14.dp))
        EditorButton(
            text = "Close",
            onClick = { state.closeOverlays() },
            accent = true,
        )
    }
}

@Composable
private fun RenameOverlay(state: EditorGuiState) {
    val target = state.renameTarget ?: return
    var draft by remember(target) { mutableStateOf(target.name) }
    OverlayCard(title = "Rename Node", onClose = { state.cancelRename() }) {
        BasicText(
            text = "Rename '${target.name}' (undoable):",
            style = EditorTextStyles.secondary,
        )
        Spacer(Modifier.height(8.dp))
        EditorTextField(
            value = draft,
            onCommit = { draft = it },
            modifier = Modifier.fillMaxWidth(),
            mono = false,
            placeholder = "New name",
        )
        Spacer(Modifier.height(12.dp))
        Row(modifier = Modifier.fillMaxWidth()) {
            Spacer(Modifier.weight(1f))
            EditorButton(text = "Cancel", onClick = { state.cancelRename() })
            Spacer(Modifier.width(6.dp))
            EditorButton(
                text = "Rename",
                onClick = { state.renameSelected(draft) },
                accent = true,
                enabled = draft.isNotBlank(),
            )
        }
    }
}
