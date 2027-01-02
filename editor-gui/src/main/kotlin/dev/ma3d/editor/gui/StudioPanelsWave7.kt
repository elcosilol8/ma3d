// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming", "TooManyFunctions") // one cohesive Studio panel file

package dev.ma3d.editor.gui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.ma3d.editor.AssetKind
import dev.ma3d.editor.AssetViewMode
import dev.ma3d.editor.ImportPresets
import dev.ma3d.editor.LayoutPresets
import dev.ma3d.editor.PaletteKey
import dev.ma3d.editor.PreferenceDescriptor
import dev.ma3d.editor.PreferenceKind
import dev.ma3d.editor.ShortcutAudit
import dev.ma3d.editor.SourceAsset
import dev.ma3d.editor.StudioLocale
import dev.ma3d.editor.StudioPreferences
import dev.ma3d.editor.StudioStrings
import dev.ma3d.editor.StudioThemeId
import androidx.compose.foundation.lazy.grid.items as gridItems

/*
 * Wave-7 Studio panels: Preferences (descriptor-driven, D2 theme,
 * EN/ES, layouts, shortcuts), the command palette overlay, and the
 * Assets panel rewritten over the AssetStudio session model
 * (grid/list/tree, dependency detail, import-settings editing).
 * Every control writes through EditorGuiState / pure models, so
 * captures exercise the same paths as interactive use.
 */

private fun studioText(
    state: EditorGuiState,
    key: String,
    args: Map<String, Any> = emptyMap(),
): String = StudioStrings.text(state.locale(), key, args)

/** Preferences panel: appearance, workspace, profiler, assets, a11y. */
@Composable
public fun PreferencesPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    val prefs = state.studioPreferences
    EditorPanelChrome(
        title = studioText(state, "panel.preferences"),
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            PanelBadge(
                text =
                    studioText(
                        state,
                        "prefs.modified",
                        mapOf("count" to prefs.modifiedKeys().size),
                    ),
                color = palette.info,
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
            for (category in StudioPreferences.categories()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        text = category.uppercase(),
                        style = EditorTextStyles.panelTitle,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                    )
                    EditorButton(
                        text = studioText(state, "prefs.resetCategory"),
                        onClick = { state.resetStudioPreferenceCategory(category) },
                    )
                }
                Spacer(Modifier.height(6.dp))
                for (descriptor in StudioPreferences.descriptorsIn(category)) {
                    PreferenceRow(state, descriptor)
                    Spacer(Modifier.height(6.dp))
                }
                Spacer(Modifier.height(10.dp))
            }
            LayoutPresetSection(state)
            Spacer(Modifier.height(14.dp))
            ShortcutsSection(state)
        }
    }
}

@Composable
private fun PreferenceRow(
    state: EditorGuiState,
    descriptor: PreferenceDescriptor,
) {
    val palette = LocalEditorPalette.current
    val prefs = state.studioPreferences
    val value = prefs.get(descriptor.key)
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                text = studioText(state, descriptor.labelKey),
                style = EditorTextStyles.body,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (prefs.isModified(descriptor.key)) {
                PanelBadge(text = "●", color = palette.warning)
                Spacer(Modifier.width(6.dp))
            }
            when (descriptor.kind) {
                PreferenceKind.BOOLEAN ->
                    EditorCheckbox(
                        label = "",
                        checked = value == "true",
                        onCheckedChange = { checked ->
                            state.applyStudioPreference(descriptor.key, checked.toString())
                        },
                    )
                PreferenceKind.CHOICE ->
                    Row {
                        for (choice in descriptor.choices) {
                            EditorChip(
                                text = choiceLabel(descriptor.key, choice),
                                selected = value == choice,
                                onClick = {
                                    state.applyStudioPreference(descriptor.key, choice)
                                },
                            )
                            Spacer(Modifier.width(4.dp))
                        }
                    }
                PreferenceKind.FLOAT, PreferenceKind.INT, PreferenceKind.TEXT ->
                    EditorTextField(
                        value = value,
                        onCommit = { text ->
                            state.applyStudioPreference(descriptor.key, text)
                        },
                        modifier = Modifier.width(110.dp),
                    )
            }
        }
        if (descriptor.helpKey.isNotEmpty()) {
            BasicText(
                text = studioText(state, descriptor.helpKey),
                style = EditorTextStyles.monoSmall,
                maxLines = 2,
            )
        }
    }
}

private fun choiceLabel(
    key: String,
    choice: String,
): String =
    when (key) {
        StudioPreferences.KEY_THEME ->
            StudioThemeId.fromName(choice)?.displayName ?: choice
        StudioPreferences.KEY_LOCALE ->
            StudioLocale.fromTag(choice).displayName
        else -> choice.lowercase().replace('_', ' ')
    }

@Composable
private fun LayoutPresetSection(state: EditorGuiState) {
    BasicText(
        text = studioText(state, "prefs.layout").uppercase(),
        style = EditorTextStyles.panelTitle,
        maxLines = 1,
    )
    Spacer(Modifier.height(6.dp))
    for (preset in LayoutPresets.all) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = studioText(state, preset.titleKey),
                style = EditorTextStyles.body,
                modifier = Modifier.weight(1f),
                maxLines = 1,
            )
            BasicText(
                text = "${preset.visiblePanels.size} panels",
                style = EditorTextStyles.monoSmall,
                maxLines = 1,
            )
            Spacer(Modifier.width(8.dp))
            EditorButton(
                text = studioText(state, "action.applyLayout"),
                onClick = { state.applyLayoutPreset(preset) },
                selected = state.layoutPresetId == preset.id,
            )
        }
    }
}

@Composable
private fun ShortcutsSection(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    val catalog = state.visualScript.shortcuts
    val conflicts = ShortcutAudit.conflicts(catalog)
    BasicText(
        text = studioText(state, "prefs.shortcuts").uppercase(),
        style = EditorTextStyles.panelTitle,
        maxLines = 1,
    )
    Spacer(Modifier.height(6.dp))
    if (conflicts.isEmpty()) {
        PanelBadge(text = "no conflicts", color = palette.success)
        Spacer(Modifier.height(6.dp))
    } else {
        for (conflict in conflicts) {
            BasicText(
                text = "${conflict.chordText}: ${conflict.actionIds.joinToString()}",
                style = EditorTextStyles.bodySmall.copy(color = palette.error),
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(6.dp))
    }
    for ((context, bindings) in ShortcutAudit.byContext(catalog)) {
        BasicText(
            text = context.uppercase(),
            style = EditorTextStyles.monoSmall.copy(color = palette.info),
            maxLines = 1,
        )
        for (binding in bindings) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = studioText(state, binding.labelKey),
                    style = EditorTextStyles.bodySmall,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = binding.chordText(),
                    style = EditorTextStyles.monoSmall,
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
    }
    EditorButton(
        text = "Reset Shortcuts",
        onClick = {
            catalog.resetToDefaults()
            state.refresh()
        },
    )
}

/**
 * Command palette overlay (Ctrl+Alt+P): ranked search over every Studio
 * command, arrows/Enter/Escape navigation, recents first when empty.
 */
@Suppress("LongMethod") // declarative Compose overlay: search field, results and key handling in one layout
@Composable
public fun CommandPaletteOverlay(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    val model = state.commandPalette
    val results = model.results()
    val highlighted = model.navigator.highlightedIndex
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(palette.windowBackground.copy(alpha = 0.72f))
                .clickable { state.closeCommandPalette() }
                .zIndex(30f),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier =
                Modifier
                    .padding(top = 72.dp)
                    .width(560.dp)
                    .background(palette.menuBackground, RoundedCornerShape(8.dp))
                    .border(1.dp, palette.menuBorder, RoundedCornerShape(8.dp))
                    .clickable(
                        interactionSource =
                            remember {
                                androidx.compose.foundation.interaction
                                    .MutableInteractionSource()
                            },
                        indication = null,
                    ) { }
                    .focusRequester(focusRequester)
                    .focusable()
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) {
                            false
                        } else {
                            val key =
                                when (event.key) {
                                    Key.DirectionDown -> PaletteKey.DOWN
                                    Key.DirectionUp -> PaletteKey.UP
                                    Key.PageDown -> PaletteKey.PAGE_DOWN
                                    Key.PageUp -> PaletteKey.PAGE_UP
                                    Key.MoveHome -> PaletteKey.HOME
                                    Key.MoveEnd -> PaletteKey.END
                                    Key.Enter -> PaletteKey.ENTER
                                    Key.Escape -> PaletteKey.ESCAPE
                                    Key.Tab -> PaletteKey.TAB
                                    else -> null
                                }
                            if (key == null) {
                                false
                            } else {
                                if (key == PaletteKey.ENTER) {
                                    state.confirmCommandPalette()
                                } else {
                                    model.handleKey(key)
                                    state.refresh()
                                }
                                true
                            }
                        }
                    }.padding(10.dp)
                    .semantics {
                        contentDescription = studioText(state, "panel.commandPalette")
                    },
        ) {
            EditorSearchField(
                value = model.query,
                onValueChange = { state.setCommandPaletteQuery(it) },
                placeholder = studioText(state, "command.search"),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            if (results.isEmpty()) {
                BasicText(
                    text =
                        studioText(
                            state,
                            "palette.noMatches",
                            mapOf("query" to model.query),
                        ),
                    style = EditorTextStyles.secondary,
                    modifier = Modifier.padding(8.dp),
                )
            } else {
                LazyColumn(modifier = Modifier.fillMaxWidth().height(360.dp)) {
                    itemsIndexed(results.take(64), key = { _, command -> command.id }) { index, command ->
                        val isHighlighted = index == highlighted
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .background(
                                        if (isHighlighted) {
                                            palette.selectionBackground
                                        } else {
                                            Color.Transparent
                                        },
                                        RoundedCornerShape(4.dp),
                                    ).border(
                                        1.dp,
                                        if (isHighlighted) {
                                            palette.selectionBorder
                                        } else {
                                            Color.Transparent
                                        },
                                        RoundedCornerShape(4.dp),
                                    ).clickable {
                                        model.navigator.highlight(index)
                                        state.confirmCommandPalette()
                                    }.padding(horizontal = 8.dp, vertical = 5.dp)
                                    .semantics {
                                        contentDescription =
                                            studioText(
                                                state,
                                                "a11y.paletteRow",
                                                mapOf(
                                                    "title" to command.title,
                                                    "position" to index + 1,
                                                    "total" to results.size,
                                                ),
                                            )
                                    },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BasicText(
                                text = command.category.uppercase(),
                                style =
                                    EditorTextStyles.monoSmall.copy(
                                        color = palette.info,
                                    ),
                                modifier = Modifier.width(92.dp),
                                maxLines = 1,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                BasicText(
                                    text =
                                        (
                                            if (state.commandCatalog.usage.isPinned(command.id)) {
                                                "★ "
                                            } else {
                                                ""
                                            }
                                        ) + command.title,
                                    style =
                                        EditorTextStyles.body.copy(
                                            color =
                                                when {
                                                    !command.enabled -> palette.textDisabled
                                                    isHighlighted -> palette.accent
                                                    else -> palette.textPrimary
                                                },
                                        ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                // Blocked catalogue commands explain why,
                                // measured from the live session context.
                                val catalogCommand =
                                    state.commandCatalog.command(command.id)
                                if (catalogCommand != null && !command.enabled) {
                                    BasicText(
                                        text =
                                            studioText(
                                                state,
                                                catalogCommand
                                                    .blocker(state.paletteContext())
                                                    .messageKey,
                                            ),
                                        style =
                                            EditorTextStyles.monoSmall.copy(
                                                color = palette.warning,
                                            ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (command.shortcutText.isNotEmpty()) {
                                BasicText(
                                    text = command.shortcutText,
                                    style = EditorTextStyles.monoSmall,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    text = studioText(state, "palette.hint"),
                    style = EditorTextStyles.monoSmall,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                BasicText(
                    text =
                        studioText(
                            state,
                            "palette.position",
                            mapOf(
                                "position" to (highlighted + 1).coerceAtLeast(0),
                                "total" to results.size,
                            ),
                        ),
                    style = EditorTextStyles.monoSmall,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * Assets panel over [dev.ma3d.editor.AssetStudioSession]: grid/list/tree
 * views, kind facets, folder breadcrumbs, dependency-aware detail pane
 * with import-settings editing, rename/delete planning.
 */
@Composable
public fun AssetStudioPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    val studio = state.assetStudio
    val stats = studio.stats()
    EditorPanelChrome(
        title = studioText(state, "panel.assets"),
        modifier = modifier,
        showHeader = showHeader,
        headerActions = {
            for (mode in AssetViewMode.entries) {
                EditorChip(
                    text =
                        studioText(
                            state,
                            when (mode) {
                                AssetViewMode.GRID -> "assets.grid"
                                AssetViewMode.LIST -> "assets.list"
                                AssetViewMode.TREE -> "assets.tree"
                            },
                        ),
                    selected = studio.viewMode == mode,
                    onClick = {
                        studio.viewMode = mode
                        state.refresh()
                    },
                )
                Spacer(Modifier.width(4.dp))
            }
            EditorIconButton(
                glyph = "⇅",
                onClick = {
                    studio.cycleSortOrder()
                    state.refresh()
                },
            )
        },
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.padding(6.dp)) {
                EditorSearchField(
                    value = studio.query,
                    onValueChange = { value ->
                        studio.setQuery(value)
                        state.refresh()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = studioText(state, "action.searchAssets"),
                )
            }
            AssetKindFacetRow(state)
            AssetFolderBar(state)
            Spacer(Modifier.height(4.dp))
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (studio.viewMode) {
                    AssetViewMode.GRID -> AssetGrid(state)
                    AssetViewMode.LIST -> AssetList(state)
                    AssetViewMode.TREE -> AssetTree(state)
                }
            }
            AssetDetailPane(state)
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
                    text =
                        "${stats.visibleAssets} / ${stats.totalAssets} · " +
                            "sort ${studio.sortOrder.name.lowercase().replace('_', ' ')}" +
                            if (stats.selectedCount > 0) {
                                " · ${stats.selectedCount} selected " +
                                    "(${formatBytes(stats.selectedBytes)})"
                            } else {
                                ""
                            },
                    style = EditorTextStyles.monoSmall,
                    maxLines = 1,
                )
                Spacer(Modifier.weight(1f))
                if (stats.brokenCount > 0) {
                    PanelBadge(
                        text = "${stats.brokenCount} broken",
                        color = palette.error,
                    )
                    Spacer(Modifier.width(6.dp))
                }
                if (stats.dirtyCount > 0) {
                    PanelBadge(
                        text = "${stats.dirtyCount} dirty",
                        color = palette.warning,
                    )
                    Spacer(Modifier.width(6.dp))
                }
                BasicText(
                    text = formatBytes(stats.totalBytes),
                    style = EditorTextStyles.monoSmall,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun AssetKindFacetRow(state: EditorGuiState) {
    val studio = state.assetStudio
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EditorChip(
            text = studioText(state, "assets.allKinds"),
            selected = studio.kindFilter.isEmpty(),
            onClick = {
                studio.clearKindFilter()
                state.refresh()
            },
        )
        Spacer(Modifier.width(4.dp))
        for ((kind, count) in studio.kindCounts().entries.sortedBy { it.key.ordinal }) {
            EditorChip(
                text = "${kind.name.lowercase()} $count",
                selected = kind in studio.kindFilter,
                onClick = {
                    studio.toggleKindFilter(kind)
                    state.refresh()
                },
            )
            Spacer(Modifier.width(4.dp))
        }
        EditorChip(
            text = studioText(state, "assets.broken"),
            selected = studio.onlyBroken,
            onClick = {
                studio.setOnlyBroken(!studio.onlyBroken)
                state.refresh()
            },
        )
    }
}

@Composable
private fun AssetFolderBar(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    val studio = state.assetStudio
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = "assets",
            style =
                EditorTextStyles.bodySmall.copy(
                    color = if (studio.folder.isEmpty()) palette.accent else palette.info,
                ),
            modifier =
                Modifier
                    .clickable {
                        studio.setFolder("")
                        state.refresh()
                    }.padding(horizontal = 2.dp),
            maxLines = 1,
        )
        var accumulated = ""
        for (segment in studio.breadcrumbs()) {
            accumulated = if (accumulated.isEmpty()) segment else "$accumulated/$segment"
            val target = accumulated
            BasicText(text = " / ", style = EditorTextStyles.monoSmall, maxLines = 1)
            BasicText(
                text = segment,
                style = EditorTextStyles.bodySmall.copy(color = palette.info),
                modifier =
                    Modifier
                        .clickable {
                            studio.setFolder(target)
                            state.refresh()
                        }.padding(horizontal = 2.dp),
                maxLines = 1,
            )
        }
        Spacer(Modifier.weight(1f))
        for ((name, count) in studio.subfolders().take(4)) {
            EditorChip(
                text = "$name ($count)",
                selected = false,
                onClick = {
                    val next =
                        if (studio.folder.isEmpty()) {
                            name
                        } else {
                            "${studio.folder}/$name"
                        }
                    studio.setFolder(next)
                    state.refresh()
                },
            )
            Spacer(Modifier.width(4.dp))
        }
    }
}

@Composable
private fun AssetGrid(state: EditorGuiState) {
    val studio = state.assetStudio
    val visible = studio.visibleAssets()
    if (visible.isEmpty()) {
        PanelEmptyState(
            title = studioText(state, "palette.noMatches", mapOf("query" to studio.query)),
            hint = studioText(state, "assets.noSelection"),
            modifier = Modifier.fillMaxWidth(),
        )
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 104.dp),
        modifier = Modifier.fillMaxSize().padding(6.dp),
    ) {
        gridItems(visible, key = { it.path }) { asset ->
            AssetTile(state, asset)
        }
    }
}

@Composable
private fun AssetTile(
    state: EditorGuiState,
    asset: SourceAsset,
) {
    val palette = LocalEditorPalette.current
    val studio = state.assetStudio
    val placeholder = studio.thumbnailFor(asset)
    val selected = studio.isSelected(asset.path)
    Column(
        modifier =
            Modifier
                .padding(4.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(
                    if (selected) palette.selectionBackground else palette.insetBackground,
                ).border(
                    1.dp,
                    if (selected) palette.selectionBorder else palette.fieldBorder,
                    RoundedCornerShape(6.dp),
                ).clickable {
                    studio.select(asset.path)
                    state.refresh()
                }.padding(6.dp)
                .semantics {
                    contentDescription =
                        studioText(
                            state,
                            "a11y.assetTile",
                            mapOf(
                                "name" to asset.path.substringAfterLast('/'),
                                "kind" to asset.kind.name.lowercase(),
                                "size" to formatBytes(asset.sizeBytes),
                            ),
                        )
                },
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(
                        Color(
                            placeholder.color.r,
                            placeholder.color.g,
                            placeholder.color.b,
                        ),
                    ),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = placeholder.glyph,
                style = EditorTextStyles.title.copy(color = Color.White),
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                text = asset.path.substringAfterLast('/'),
                style =
                    EditorTextStyles.bodySmall.copy(
                        color = if (selected) palette.accent else palette.textPrimary,
                    ),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = if (studio.isFavourite(asset.path)) "★" else "☆",
                style =
                    EditorTextStyles.bodySmall.copy(
                        color =
                            if (studio.isFavourite(asset.path)) {
                                palette.warning
                            } else {
                                palette.textDisabled
                            },
                    ),
                modifier =
                    Modifier
                        .clickable {
                            studio.toggleFavourite(asset.path)
                            state.refresh()
                        }.padding(horizontal = 2.dp),
                maxLines = 1,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                text = "${asset.kind.name.lowercase()} · ${formatBytes(asset.sizeBytes)}",
                style = EditorTextStyles.monoSmall,
                modifier = Modifier.weight(1f),
                maxLines = 1,
            )
            if (studio.isBroken(asset.path)) {
                PanelBadge(text = "broken", color = palette.error)
            } else if (asset.isDirty) {
                PanelBadge(
                    text = studioText(state, "assets.dirty"),
                    color = palette.warning,
                )
            }
        }
    }
}

@Composable
private fun AssetList(state: EditorGuiState) {
    val studio = state.assetStudio
    val visible = studio.visibleAssets()
    if (visible.isEmpty()) {
        PanelEmptyState(
            title = studioText(state, "palette.noMatches", mapOf("query" to studio.query)),
            hint = studioText(state, "assets.noSelection"),
            modifier = Modifier.fillMaxWidth(),
        )
        return
    }
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        items(visible, key = { it.path }) { asset ->
            AssetListRow(state, asset)
        }
    }
}

@Composable
private fun AssetListRow(
    state: EditorGuiState,
    asset: SourceAsset,
) {
    val palette = LocalEditorPalette.current
    val studio = state.assetStudio
    val placeholder = studio.thumbnailFor(asset)
    val selected = studio.isSelected(asset.path)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(EditorMetrics.rowHeight)
                .background(
                    if (selected) palette.selectionBackground else Color.Transparent,
                ).clickable {
                    studio.select(asset.path)
                    state.refresh()
                }.padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier =
                Modifier
                    .size(10.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(
                        Color(
                            placeholder.color.r,
                            placeholder.color.g,
                            placeholder.color.b,
                        ),
                    ),
        )
        Spacer(Modifier.width(7.dp))
        BasicText(
            text = asset.path.substringAfterLast('/'),
            style =
                EditorTextStyles.body.copy(
                    color = if (selected) palette.accent else palette.textPrimary,
                ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(6.dp))
        BasicText(
            text = asset.path.substringBeforeLast('/', ""),
            style = EditorTextStyles.monoSmall,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (studio.isBroken(asset.path)) {
            PanelBadge(text = "broken", color = palette.error)
            Spacer(Modifier.width(6.dp))
        }
        BasicText(
            text = formatBytes(asset.sizeBytes),
            style = EditorTextStyles.monoSmall,
            maxLines = 1,
        )
    }
}

@Composable
private fun AssetTree(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    val studio = state.assetStudio
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(6.dp),
    ) {
        @Composable
        fun renderFolder(node: dev.ma3d.editor.AssetFolderNode) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            studio.setFolder(node.path)
                            studio.viewMode = AssetViewMode.GRID
                            state.refresh()
                        }.padding(
                            start = (node.depth * 14).dp,
                            top = 2.dp,
                            bottom = 2.dp,
                        ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = "▸ ${node.name}",
                    style = EditorTextStyles.body.copy(color = palette.info),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                BasicText(
                    text = "${node.assetCount} · ${formatBytes(node.totalBytes)}",
                    style = EditorTextStyles.monoSmall,
                    maxLines = 1,
                )
            }
        }
        // Flatten the tree depth-first for rendering.
        val flat = mutableListOf<dev.ma3d.editor.AssetFolderNode>()

        fun collect(nodes: List<dev.ma3d.editor.AssetFolderNode>) {
            for (node in nodes) {
                flat.add(node)
                collect(node.children)
            }
        }
        collect(studio.folderTree())
        for (node in flat) {
            renderFolder(node)
        }
        Spacer(Modifier.height(8.dp))
        BasicText(
            text = studioText(state, "assets.recents").uppercase(),
            style = EditorTextStyles.panelTitle,
            maxLines = 1,
        )
        for (asset in studio.recentAssets().take(6)) {
            AssetListRow(state, asset)
        }
        Spacer(Modifier.height(8.dp))
        BasicText(
            text = studioText(state, "assets.favourites").uppercase(),
            style = EditorTextStyles.panelTitle,
            maxLines = 1,
        )
        for (asset in studio.favouriteAssets()) {
            AssetListRow(state, asset)
        }
    }
}

@Suppress("LongMethod") // declarative Compose pane: preview, metadata and actions in one layout
@Composable
private fun AssetDetailPane(state: EditorGuiState) {
    val palette = LocalEditorPalette.current
    val studio = state.assetStudio
    val asset = studio.primarySelection()
    EditorDivider()
    if (asset == null) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .background(palette.insetBackground)
                    .padding(horizontal = 10.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicText(
                text = studioText(state, "assets.noSelection"),
                style = EditorTextStyles.secondary,
                maxLines = 1,
            )
        }
        return
    }
    var renameDraft by remember(asset.path) { mutableStateOf(asset.path) }
    val editor = studio.importEditor()
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(196.dp)
                .background(palette.insetBackground)
                .verticalScroll(rememberScrollState())
                .padding(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                text = asset.path,
                style = EditorTextStyles.body.copy(color = palette.accent),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            PanelBadge(
                text = asset.kind.name.lowercase(),
                color = palette.info,
            )
            Spacer(Modifier.width(6.dp))
            PanelBadge(
                text = formatBytes(asset.sizeBytes),
                color = palette.textSecondary,
            )
            if (asset.isDirty) {
                Spacer(Modifier.width(6.dp))
                PanelBadge(
                    text = studioText(state, "assets.dirty"),
                    color = palette.warning,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        val dependencies = studio.dependenciesOf(asset.path)
        val dependents = studio.dependentsOf(asset.path)
        val missing = studio.missingDependenciesOf(asset.path)
        BasicText(
            text =
                "${studioText(state, "assets.dependencies")}: " +
                    if (dependencies.isEmpty()) {
                        "—"
                    } else {
                        dependencies.joinToString { it.path.substringAfterLast('/') }
                    },
            style = EditorTextStyles.monoSmall,
            maxLines = 2,
        )
        BasicText(
            text =
                "${studioText(state, "assets.dependents")}: " +
                    if (dependents.isEmpty()) {
                        "—"
                    } else {
                        dependents.joinToString { it.path.substringAfterLast('/') }
                    },
            style = EditorTextStyles.monoSmall,
            maxLines = 2,
        )
        for (path in missing) {
            BasicText(
                text = "missing: $path",
                style = EditorTextStyles.bodySmall.copy(color = palette.error),
                maxLines = 1,
            )
        }
        for (issue in studio.issuesFor(asset.path).take(3)) {
            BasicText(
                text = "${issue.severity.name.lowercase()}: ${issue.problem}",
                style =
                    EditorTextStyles.bodySmall.copy(
                        color =
                            when (issue.severity) {
                                dev.ma3d.editor.ImportIssueSeverity.ERROR -> palette.error
                                dev.ma3d.editor.ImportIssueSeverity.WARNING -> palette.warning
                                dev.ma3d.editor.ImportIssueSeverity.INFO -> palette.info
                            },
                    ),
                maxLines = 2,
            )
        }
        Spacer(Modifier.height(8.dp))
        BasicText(
            text = studioText(state, "assets.importSettings").uppercase(),
            style = EditorTextStyles.panelTitle,
            maxLines = 1,
        )
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            for (preset in ImportPresets.names) {
                EditorChip(
                    text = preset,
                    selected = false,
                    onClick = {
                        studio.applyImportPreset(preset)
                        state.refresh()
                    },
                )
                Spacer(Modifier.width(4.dp))
            }
        }
        if (editor != null) {
            Spacer(Modifier.height(6.dp))
            ImportSettingsSummary(state, asset.kind, editor.draft)
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                EditorButton(
                    text = studioText(state, "assets.applyImport"),
                    onClick = {
                        val result = studio.applyImportSettings()
                        if (result != null) {
                            state.console.info(
                                "Import settings applied to ${result.updated.path}" +
                                    if (result.needsReimport) {
                                        "; reimport ${result.reimportPaths.size} asset(s)"
                                    } else {
                                        ""
                                    },
                            )
                        }
                        state.refresh()
                    },
                    accent = editor.isDirty,
                    enabled = editor.isDirty,
                )
                Spacer(Modifier.width(6.dp))
                EditorButton(
                    text = studioText(state, "assets.revertImport"),
                    onClick = {
                        studio.revertImportSettings()
                        state.refresh()
                    },
                    enabled = editor.isDirty,
                )
                if (editor.isDirty) {
                    Spacer(Modifier.width(8.dp))
                    PanelBadge(
                        text = editor.dirtyGroups().joinToString(", "),
                        color = palette.warning,
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            EditorTextField(
                value = renameDraft,
                onCommit = { renameDraft = it },
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            EditorButton(
                text = studioText(state, "assets.rename"),
                onClick = {
                    val plan = studio.planRename(asset.path, renameDraft)
                    if (plan.isValid) {
                        studio.applyRename(asset.path, renameDraft)
                        state.console.success(
                            "Renamed ${plan.fromPath} -> ${plan.toPath} " +
                                "(${plan.referencingAssets.size} reference(s) updated)",
                        )
                    } else {
                        state.console.error("Rename: ${plan.problem}")
                    }
                    state.refresh()
                },
            )
            Spacer(Modifier.width(6.dp))
            EditorButton(
                text = studioText(state, "assets.delete"),
                onClick = {
                    val plan = studio.planDelete(listOf(asset.path))
                    if (plan.isValid) {
                        studio.applyDelete(listOf(asset.path))
                        state.console.warning(
                            "Deleted ${asset.path} (${formatBytes(plan.freedBytes)} freed" +
                                if (plan.breaksReferences) {
                                    ", breaks ${plan.dependentPaths.size} reference(s))"
                                } else {
                                    ")"
                                },
                        )
                    }
                    state.refresh()
                },
            )
        }
    }
}

@Suppress("LongMethod") // exhaustive per-asset-kind Compose settings dispatch
@Composable
private fun ImportSettingsSummary(
    state: EditorGuiState,
    kind: AssetKind,
    settings: dev.ma3d.editor.AssetImportSettings,
) {
    val studio = state.assetStudio
    when (kind) {
        AssetKind.TEXTURE -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                EditorChip(
                    text =
                        settings.texture.compression.name
                            .lowercase(),
                    selected = false,
                    onClick = {
                        val modes = dev.ma3d.editor.TextureCompression.entries
                        val next =
                            modes[
                                (settings.texture.compression.ordinal + 1) % modes.size,
                            ]
                        studio.editImportSettings { current ->
                            current.copy(
                                texture = current.texture.copy(compression = next),
                            )
                        }
                        state.refresh()
                    },
                )
                Spacer(Modifier.width(4.dp))
                EditorChip(
                    text = "max ${settings.texture.maxSize}",
                    selected = false,
                    onClick = {
                        val sizes = listOf(256, 512, 1024, 2048, 4096, 8192)
                        val index = sizes.indexOf(settings.texture.maxSize)
                        val next = sizes[(index + 1) % sizes.size]
                        studio.editImportSettings { current ->
                            current.copy(texture = current.texture.copy(maxSize = next))
                        }
                        state.refresh()
                    },
                )
                Spacer(Modifier.width(4.dp))
                EditorCheckbox(
                    label = "mipmaps",
                    checked = settings.texture.generateMipmaps,
                    onCheckedChange = { checked ->
                        studio.editImportSettings { current ->
                            current.copy(
                                texture =
                                    current.texture.copy(
                                        generateMipmaps = checked,
                                    ),
                            )
                        }
                        state.refresh()
                    },
                )
                Spacer(Modifier.width(4.dp))
                PanelBadge(
                    text =
                        settings.texture.colorSpace.name
                            .lowercase(),
                    color = LocalEditorPalette.current.info,
                )
            }
        }
        AssetKind.MESH -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                EditorChip(
                    text = "LOD ${settings.mesh.lodLevels}",
                    selected = false,
                    onClick = {
                        studio.editImportSettings { current ->
                            current.copy(
                                mesh =
                                    current.mesh.copy(
                                        lodLevels = (current.mesh.lodLevels + 1) % 7,
                                    ),
                            )
                        }
                        state.refresh()
                    },
                )
                Spacer(Modifier.width(4.dp))
                EditorCheckbox(
                    label = "tangents",
                    checked = settings.mesh.generateTangents,
                    onCheckedChange = { checked ->
                        studio.editImportSettings { current ->
                            current.copy(
                                mesh = current.mesh.copy(generateTangents = checked),
                            )
                        }
                        state.refresh()
                    },
                )
                EditorCheckbox(
                    label = "weld",
                    checked = settings.mesh.weldVertices,
                    onCheckedChange = { checked ->
                        studio.editImportSettings { current ->
                            current.copy(
                                mesh = current.mesh.copy(weldVertices = checked),
                            )
                        }
                        state.refresh()
                    },
                )
            }
        }
        AssetKind.AUDIO -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                EditorChip(
                    text =
                        settings.audio.compression.name
                            .lowercase(),
                    selected = false,
                    onClick = {
                        val modes = dev.ma3d.editor.AudioCompression.entries
                        val next =
                            modes[
                                (settings.audio.compression.ordinal + 1) % modes.size,
                            ]
                        studio.editImportSettings { current ->
                            current.copy(
                                audio = current.audio.copy(compression = next),
                            )
                        }
                        state.refresh()
                    },
                )
                Spacer(Modifier.width(4.dp))
                EditorCheckbox(
                    label = "stream",
                    checked = settings.audio.streamFromDisk,
                    onCheckedChange = { checked ->
                        studio.editImportSettings { current ->
                            current.copy(
                                audio = current.audio.copy(streamFromDisk = checked),
                            )
                        }
                        state.refresh()
                    },
                )
                EditorCheckbox(
                    label = "mono",
                    checked = settings.audio.forceMono,
                    onCheckedChange = { checked ->
                        studio.editImportSettings { current ->
                            current.copy(
                                audio = current.audio.copy(forceMono = checked),
                            )
                        }
                        state.refresh()
                    },
                )
            }
        }
        else -> {
            BasicText(
                text = "fingerprint ${settings.fingerprint().take(48)}…",
                style = EditorTextStyles.monoSmall,
                maxLines = 1,
            )
        }
    }
}
