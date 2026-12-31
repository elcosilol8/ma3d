// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ma3d.editor.InspectorState
import dev.ma3d.math.Quat
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Inspector panel: editable properties of the primary selection.
 *
 * Every field commits through [EditorGuiState.editTransformField] (or the
 * rename path), so each edit is validated by the editor module and lands on
 * the undo stack as one command. The panel also shows read-only context the
 * model exposes: hierarchy path, depth, child count, ECS entity reference
 * and derived rotation readouts (angle/axis from the quaternion).
 */
@Composable
public fun InspectorPanel(
    state: EditorGuiState,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    EditorPanelChrome(
        title = EditorPanel.Inspector.title,
        modifier = modifier,
        showHeader = showHeader,
    ) {
        val inspector = state.inspector()
        if (inspector == null) {
            PanelEmptyState(
                title = "Nothing selected",
                hint = "Select a node in the hierarchy or viewport to edit its properties.",
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            InspectorBody(state, inspector)
        }
    }
}

@Composable
private fun InspectorBody(
    state: EditorGuiState,
    inspector: InspectorState,
) {
    val node = state.primarySelection()
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
    ) {
        InspectorHeader(state, inspector, node)
        InspectorTransformSection(state, inspector)
        InspectorNodeSection(inspector, node)
        InspectorEntitySection(inspector)
        InspectorActionsSection(state, inspector)
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun InspectorHeader(
    state: EditorGuiState,
    inspector: InspectorState,
    node: dev.ma3d.core.SceneNode?,
) {
    val palette = LocalEditorPalette.current
    run {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier
                        .width(28.dp)
                        .height(28.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(palette.selectionBackground),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = if (node != null) nodeKindName(node) else "■",
                    style = EditorTextStyles.body.copy(color = palette.accent),
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                EditorTextField(
                    value = inspector.nodeName,
                    onCommit = { state.renameSelected(it) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !inspector.isRoot,
                    mono = false,
                    placeholder = "Node name",
                )
                Spacer(Modifier.height(3.dp))
                BasicText(
                    text = inspector.path,
                    style = EditorTextStyles.monoSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun InspectorTransformSection(
    state: EditorGuiState,
    inspector: InspectorState,
) {
    val palette = LocalEditorPalette.current
    InspectorSection(title = "Transform") {
        EditorButton(
            text = "Reset",
            onClick = { state.resetSelectedTransform() },
            enabled = !inspector.isRoot,
        )
    }
    Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
        Vec3FieldRow(
            label = "Position",
            fields =
                listOf(
                    Triple("position.x", inspector.transform.position.x, palette.axisX),
                    Triple("position.y", inspector.transform.position.y, palette.axisY),
                    Triple("position.z", inspector.transform.position.z, palette.axisZ),
                ),
            enabled = !inspector.isRoot,
            onCommit = { field, text -> state.editTransformField(field, text) },
        )
        Spacer(Modifier.height(6.dp))
        RotationFieldRows(state, inspector)
        Spacer(Modifier.height(6.dp))
        Vec3FieldRow(
            label = "Scale",
            fields =
                listOf(
                    Triple("scale.x", inspector.transform.scale.x, palette.axisX),
                    Triple("scale.y", inspector.transform.scale.y, palette.axisY),
                    Triple("scale.z", inspector.transform.scale.z, palette.axisZ),
                ),
            enabled = !inspector.isRoot,
            onCommit = { field, text -> state.editTransformField(field, text) },
        )
        if (inspector.isRoot) {
            Spacer(Modifier.height(6.dp))
            BasicText(
                text = "The scene root transform is locked.",
                style = EditorTextStyles.secondary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun InspectorNodeSection(
    inspector: InspectorState,
    node: dev.ma3d.core.SceneNode?,
) {
    InspectorSection(title = "Node")
    Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
        PropertyRow("Path", inspector.path)
        PropertyRow("Depth", inspector.depth.toString())
        PropertyRow("Children", inspector.childCount.toString())
        PropertyRow("Root", if (inspector.isRoot) "yes" else "no")
        if (node != null) {
            PropertyRow("World position", formatVec3(node.worldPosition()))
            val world = node.worldTransform()
            PropertyRow("World scale", formatVec3(world.scale))
        }
    }
}

@Composable
private fun InspectorEntitySection(inspector: InspectorState) {
    InspectorSection(title = "Entity")
    Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
        if (inspector.entityIndex != null) {
            PropertyRow("Index", inspector.entityIndex.toString())
            PropertyRow("Generation", (inspector.entityGeneration ?: 0).toString())
            Spacer(Modifier.height(4.dp))
            BasicText(
                text = "Gameplay components live in the ECS; the hierarchy owns structure and transforms.",
                style = EditorTextStyles.secondary,
            )
        } else {
            BasicText(
                text = "No ECS entity attached to this node.",
                style = EditorTextStyles.secondary,
            )
        }
    }
}

@Composable
private fun InspectorActionsSection(
    state: EditorGuiState,
    inspector: InspectorState,
) {
    InspectorSection(title = "Actions")
    Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
        Row(modifier = Modifier.fillMaxWidth()) {
            EditorButton(
                text = "Add Child",
                onClick = { state.addNode("Node") },
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            EditorButton(
                text = "Duplicate",
                onClick = { state.duplicateSelected() },
                modifier = Modifier.weight(1f),
                enabled = !inspector.isRoot,
            )
        }
        Spacer(Modifier.height(6.dp))
        Row(modifier = Modifier.fillMaxWidth()) {
            EditorButton(
                text = "Frame",
                onClick = { state.frameSelection() },
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            EditorButton(
                text = "Delete",
                onClick = { state.deleteSelected() },
                modifier = Modifier.weight(1f),
                enabled = !inspector.isRoot,
            )
        }
        val selectionCount = state.selection().size
        if (selectionCount > 1) {
            Spacer(Modifier.height(8.dp))
            BasicText(
                text = "$selectionCount nodes selected; editing applies to '${inspector.nodeName}'.",
                style = EditorTextStyles.secondary,
            )
        }
    }
}

/**
 * Derived rotation readout: angle in degrees and axis, from the quaternion.
 * Identity rotations read as `0°` without a meaningless axis.
 */
public fun rotationReadout(rotation: Quat): String {
    val length = rotation.length()
    if (length <= 0f) return "invalid quaternion"
    val w = (rotation.w / length).coerceIn(-1f, 1f)
    val angleDegrees = 2f * acos(w) * (180f / kotlin.math.PI.toFloat())
    val sinHalf = sqrt((1f - w * w).coerceAtLeast(0f))
    if (sinHalf < 1e-4f || angleDegrees < 0.01f) {
        return "0° (identity)"
    }
    val axisX = rotation.x / length / sinHalf
    val axisY = rotation.y / length / sinHalf
    val axisZ = rotation.z / length / sinHalf
    return "${formatFloat(angleDegrees)}° around (${formatFloat(axisX)}, " +
        "${formatFloat(axisY)}, ${formatFloat(axisZ)})"
}
