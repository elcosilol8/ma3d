// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** One menu entry: label, optional shortcut text, checkmark and enablement. */
public data class MenuEntry(
    public val label: String,
    public val shortcutText: String = "",
    public val enabled: Boolean = true,
    public val checked: Boolean = false,
    public val separatorBefore: Boolean = false,
    public val onClick: () -> Unit,
)

/** Drop-down menu surface rendering [entries] (positioned by the caller). */
@Composable
public fun EditorMenu(
    entries: List<MenuEntry>,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    Column(
        modifier =
            modifier
                .width(240.dp)
                .clip(RoundedCornerShape(EditorMetrics.cornerRadius))
                .background(palette.menuBackground)
                .border(1.dp, palette.menuBorder, RoundedCornerShape(EditorMetrics.cornerRadius))
                .padding(vertical = 4.dp),
    ) {
        for (entry in entries) {
            if (entry.separatorBefore) {
                EditorDivider(modifier = Modifier.padding(vertical = 4.dp))
            }
            MenuRow(entry)
        }
    }
}

@Composable
private fun MenuRow(entry: MenuEntry) {
    val palette = LocalEditorPalette.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(24.dp)
                .background(if (hovered && entry.enabled) palette.hoverBackground else Color.Transparent)
                .hoverable(interaction, enabled = entry.enabled)
                .clickable(interactionSource = interaction, indication = null, enabled = entry.enabled) {
                    entry.onClick()
                }.padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = if (entry.checked) "✓" else "",
            style = EditorTextStyles.bodySmall.copy(color = palette.accent),
            modifier = Modifier.width(16.dp),
            maxLines = 1,
        )
        BasicText(
            text = entry.label,
            style =
                EditorTextStyles.menuItem.copy(
                    color = if (entry.enabled) palette.textPrimary else palette.textDisabled,
                ),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (entry.shortcutText.isNotEmpty()) {
            BasicText(
                text = entry.shortcutText,
                style = EditorTextStyles.shortcut,
                maxLines = 1,
            )
        }
    }
}

/** Empty-state placeholder text centred in a panel. */
@Composable
public fun PanelEmptyState(
    title: String,
    hint: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BasicText(text = title, style = EditorTextStyles.title, maxLines = 1)
        Spacer(Modifier.height(4.dp))
        BasicText(text = hint, style = EditorTextStyles.secondary)
    }
}

/** Thin progress-style bar (profiler scope share, timeline weights). */
@Composable
public fun EditorBar(
    fraction: Float,
    modifier: Modifier = Modifier,
    color: Color? = null,
    height: Dp = 6.dp,
) {
    val palette = LocalEditorPalette.current
    val barColor = color ?: palette.accent
    Canvas(
        modifier =
            modifier
                .height(height)
                .clip(RoundedCornerShape(3.dp))
                .background(palette.insetBackground),
    ) {
        val clamped = fraction.coerceIn(0f, 1f)
        if (clamped > 0f) {
            drawRect(
                color = barColor,
                topLeft = Offset.Zero,
                size =
                    androidx.compose.ui.geometry
                        .Size(size.width * clamped, size.height),
            )
        }
    }
}

/** Section header inside the inspector (e.g. "Transform", "Entity"). */
@Composable
public fun InspectorSection(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    val palette = LocalEditorPalette.current
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .height(24.dp)
                .background(palette.panelHeader)
                .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = "▾",
            style = EditorTextStyles.secondary,
            modifier = Modifier.width(14.dp),
            maxLines = 1,
        )
        BasicText(
            text = title,
            style = EditorTextStyles.title.copy(fontSize = EditorTextStyles.body.fontSize),
            modifier = Modifier.weight(1f),
            maxLines = 1,
        )
        if (trailing != null) {
            trailing()
        }
    }
}

/** Full-height scrollable column helper is left to panels (rememberScrollState). */
@Composable
public fun PanelBodyPadding(content: @Composable () -> Unit) {
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .fillMaxHeight()
                .padding(EditorMetrics.panelPadding),
    ) {
        content()
    }
}

/** Text style copy helper keeping call sites short. */
public fun TextStyle.withColor(color: Color): TextStyle = copy(color = color)
