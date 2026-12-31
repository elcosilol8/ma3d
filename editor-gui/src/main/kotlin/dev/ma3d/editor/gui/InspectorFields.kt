// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ma3d.editor.InspectorState

/** One labelled row of three axis fields (position/scale). */
@Composable
internal fun Vec3FieldRow(
    label: String,
    fields: List<Triple<String, Float, Color>>,
    enabled: Boolean,
    onCommit: (String, String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FieldLabel(text = label, modifier = Modifier.width(58.dp))
        fields.forEachIndexed { index, (field, value, color) ->
            if (index > 0) Spacer(Modifier.width(4.dp))
            EditorTextField(
                value = formatFloat(value),
                onCommit = { text -> onCommit(field, text) },
                modifier = Modifier.weight(1f),
                enabled = enabled,
                accentColor = color,
            )
        }
    }
}

/** Quaternion fields plus a derived angle/axis readout. */
@Composable
internal fun RotationFieldRows(
    state: EditorGuiState,
    inspector: InspectorState,
) {
    val palette = LocalEditorPalette.current
    val rotation = inspector.transform.rotation
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FieldLabel(text = "Rotation", modifier = Modifier.width(58.dp))
        val fields =
            listOf(
                Triple("rotation.x", rotation.x, palette.axisX),
                Triple("rotation.y", rotation.y, palette.axisY),
                Triple("rotation.z", rotation.z, palette.axisZ),
            )
        fields.forEachIndexed { index, (field, value, color) ->
            if (index > 0) Spacer(Modifier.width(4.dp))
            EditorTextField(
                value = formatFloat(value),
                onCommit = { text -> state.editTransformField(field, text) },
                modifier = Modifier.weight(1f),
                enabled = !inspector.isRoot,
                accentColor = color,
            )
        }
    }
    Spacer(Modifier.height(4.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FieldLabel(text = "Quat W", modifier = Modifier.width(58.dp))
        EditorTextField(
            value = formatFloat(rotation.w),
            onCommit = { text -> state.editTransformField("rotation.w", text) },
            modifier = Modifier.weight(1f),
            enabled = !inspector.isRoot,
        )
        Spacer(Modifier.width(8.dp))
        BasicText(
            text = rotationReadout(rotation),
            style = EditorTextStyles.monoSmall,
            modifier = Modifier.weight(2f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Read-only label/value row. */
@Composable
internal fun PropertyRow(
    label: String,
    value: String,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(EditorMetrics.rowHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FieldLabel(text = label, modifier = Modifier.width(110.dp))
        BasicText(
            text = value,
            style = EditorTextStyles.mono,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
