// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * Dense editor widgets built on Compose Foundation only.
 *
 * Material3's touch-first sizing fights a desktop editor, so buttons,
 * fields, tabs, menus and splitters are drawn here with the Ma3d palette:
 * 22-28dp rows, 3dp corners, hairline borders. Every widget is stateless
 * apart from hover/press interaction, which keeps headless captures
 * deterministic.
 */

/** Primary/secondary editor button with optional accent fill. */
@Composable
public fun EditorButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    accent: Boolean = false,
    selected: Boolean = false,
) {
    val palette = LocalEditorPalette.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val background =
        when {
            !enabled -> palette.insetBackground
            accent -> palette.accent
            selected -> palette.selectionBackground
            pressed -> palette.pressedBackground
            hovered -> palette.hoverBackground
            else -> palette.panelHeader
        }
    val foreground =
        when {
            !enabled -> palette.textDisabled
            accent -> palette.accentText
            selected -> palette.accent
            else -> palette.textPrimary
        }
    val borderColor = if (selected) palette.selectionBorder else palette.fieldBorder
    Box(
        modifier =
            modifier
                .height(EditorMetrics.buttonHeight)
                .clip(RoundedCornerShape(EditorMetrics.cornerRadius))
                .background(background)
                .border(1.dp, borderColor, RoundedCornerShape(EditorMetrics.cornerRadius))
                .hoverable(interaction, enabled = enabled)
                .clickable(interactionSource = interaction, indication = null, enabled = enabled) { onClick() }
                .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = EditorTextStyles.button.copy(color = foreground),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Square toolbar button showing a short glyph/label. [tooltip] is shown in
 * the status area by callers via [onHover]; the button itself stays simple.
 */
@Composable
public fun EditorIconButton(
    glyph: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean = false,
    accentColor: Color? = null,
) {
    val palette = LocalEditorPalette.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val background =
        when {
            !enabled -> Color.Transparent
            selected -> palette.selectionBackground
            pressed -> palette.pressedBackground
            hovered -> palette.hoverBackground
            else -> Color.Transparent
        }
    val foreground =
        when {
            !enabled -> palette.textDisabled
            selected -> palette.accent
            accentColor != null -> accentColor
            else -> palette.textPrimary
        }
    Box(
        modifier =
            modifier
                .size(EditorMetrics.iconButtonSize)
                .clip(RoundedCornerShape(EditorMetrics.cornerRadius))
                .background(background)
                .border(
                    1.dp,
                    if (selected) palette.selectionBorder else Color.Transparent,
                    RoundedCornerShape(EditorMetrics.cornerRadius),
                ).hoverable(interaction, enabled = enabled)
                .clickable(interactionSource = interaction, indication = null, enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = glyph,
            style = EditorTextStyles.button.copy(color = foreground),
            maxLines = 1,
        )
    }
}

/** Small text label in the secondary colour (field captions). */
@Composable
public fun FieldLabel(
    text: String,
    modifier: Modifier = Modifier,
) {
    BasicText(
        text = text,
        style = EditorTextStyles.secondary,
        modifier = modifier,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * Single-line text field. Commits on Enter or focus loss through
 * [onCommit]; Escape reverts to [value]. The field keeps a local draft so
 * typing never mutates the scene until the edit is committed — inspector
 * edits therefore land on the undo stack once per commit, not per keystroke.
 */
@Composable
public fun EditorTextField(
    value: String,
    onCommit: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    enabled: Boolean = true,
    mono: Boolean = true,
    accentColor: Color? = null,
) {
    val palette = LocalEditorPalette.current
    var draft by remember(value) { mutableStateOf(value) }
    var focused by remember { mutableStateOf(false) }
    val borderColor =
        when {
            !enabled -> palette.panelBorder
            focused -> palette.accent
            else -> palette.fieldBorder
        }
    Box(
        modifier =
            modifier
                .height(EditorMetrics.fieldHeight)
                .clip(RoundedCornerShape(EditorMetrics.cornerRadius))
                .background(if (enabled) palette.fieldBackground else palette.insetBackground)
                .border(1.dp, borderColor, RoundedCornerShape(EditorMetrics.cornerRadius))
                .padding(horizontal = 6.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (draft.isEmpty() && placeholder.isNotEmpty()) {
            BasicText(
                text = placeholder,
                style = EditorTextStyles.secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (accentColor != null) {
                Box(
                    modifier =
                        Modifier
                            .width(3.dp)
                            .height(14.dp)
                            .background(accentColor, RoundedCornerShape(1.dp)),
                )
                Spacer(Modifier.width(5.dp))
            }
            BasicTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .onFocusChanged { focusState ->
                            val wasFocused = focused
                            focused = focusState.isFocused
                            if (wasFocused && !focusState.isFocused && draft != value) {
                                onCommit(draft)
                            }
                        }.onPreviewKeyEvent { event ->
                            when {
                                event.type == KeyEventType.KeyDown && event.key == Key.Enter -> {
                                    if (draft != value) onCommit(draft)
                                    true
                                }
                                event.type == KeyEventType.KeyDown && event.key == Key.Escape -> {
                                    draft = value
                                    true
                                }
                                else -> false
                            }
                        },
                enabled = enabled,
                singleLine = true,
                textStyle =
                    (if (mono) EditorTextStyles.field else EditorTextStyles.body)
                        .copy(color = if (enabled) palette.textPrimary else palette.textDisabled),
                cursorBrush = SolidColor(palette.accent),
            )
        }
    }
}

/**
 * Search field variant: commits on every keystroke (filters are cheap and
 * must feel live), with a clear button when non-empty.
 */
@Composable
public fun EditorSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "Search",
) {
    val palette = LocalEditorPalette.current
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier =
            modifier
                .height(EditorMetrics.fieldHeight)
                .clip(RoundedCornerShape(EditorMetrics.cornerRadius))
                .background(palette.fieldBackground)
                .border(
                    1.dp,
                    if (focused) palette.accent else palette.fieldBorder,
                    RoundedCornerShape(EditorMetrics.cornerRadius),
                ).padding(horizontal = 6.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(text = "⌕", style = EditorTextStyles.secondary, maxLines = 1)
            Spacer(Modifier.width(4.dp))
            Box(modifier = Modifier.weight(1f)) {
                if (value.isEmpty()) {
                    BasicText(text = placeholder, style = EditorTextStyles.secondary, maxLines = 1)
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .onFocusChanged { focused = it.isFocused },
                    singleLine = true,
                    textStyle = EditorTextStyles.body,
                    cursorBrush = SolidColor(palette.accent),
                )
            }
            if (value.isNotEmpty()) {
                BasicText(
                    text = "×",
                    style = EditorTextStyles.secondary,
                    modifier =
                        Modifier
                            .clickable { onValueChange("") }
                            .padding(horizontal = 2.dp),
                    maxLines = 1,
                )
            }
        }
    }
}

/** Checkbox with label, editor-sized. */
@Composable
public fun EditorCheckbox(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val palette = LocalEditorPalette.current
    Row(
        modifier =
            modifier
                .height(EditorMetrics.rowHeight)
                .clickable(enabled = enabled) { onCheckedChange(!checked) }
                .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier =
                Modifier
                    .size(14.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (checked) palette.accent else palette.fieldBackground)
                    .border(1.dp, if (checked) palette.accent else palette.fieldBorder, RoundedCornerShape(2.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) {
                BasicText(
                    text = "✓",
                    style = EditorTextStyles.bodySmall.copy(color = palette.accentText),
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.width(6.dp))
        BasicText(
            text = label,
            style =
                EditorTextStyles.body.copy(
                    color = if (enabled) palette.textPrimary else palette.textDisabled,
                ),
            maxLines = 1,
        )
    }
}

/** Toggle chip used for console severity filters and panel tabs. */
@Composable
public fun EditorChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    dotColor: Color? = null,
) {
    val palette = LocalEditorPalette.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val background =
        when {
            selected -> palette.selectionBackground
            hovered -> palette.hoverBackground
            else -> palette.insetBackground
        }
    Row(
        modifier =
            modifier
                .height(20.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(background)
                .border(
                    1.dp,
                    if (selected) palette.selectionBorder else palette.fieldBorder,
                    RoundedCornerShape(10.dp),
                ).hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null) { onClick() }
                .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (dotColor != null) {
            Box(
                modifier =
                    Modifier
                        .size(7.dp)
                        .background(dotColor, RoundedCornerShape(4.dp)),
            )
            Spacer(Modifier.width(5.dp))
        }
        BasicText(
            text = text,
            style =
                EditorTextStyles.bodySmall.copy(
                    color = if (selected) palette.accent else palette.textSecondary,
                ),
            maxLines = 1,
        )
    }
}

/** Horizontal divider hairline. */
@Composable
public fun EditorDivider(modifier: Modifier = Modifier) {
    val palette = LocalEditorPalette.current
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(palette.panelBorder),
    )
}

/** Vertical divider hairline (toolbar groups). */
@Composable
public fun EditorVerticalDivider(
    modifier: Modifier = Modifier,
    height: Dp = 20.dp,
) {
    val palette = LocalEditorPalette.current
    Box(
        modifier =
            modifier
                .width(1.dp)
                .height(height)
                .background(palette.fieldBorder),
    )
}
