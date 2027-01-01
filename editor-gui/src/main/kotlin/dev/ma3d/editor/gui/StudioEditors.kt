// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ma3d.editor.ColorMath
import dev.ma3d.editor.CurveKey
import dev.ma3d.editor.FloatRangeValue
import dev.ma3d.editor.GradientStop
import dev.ma3d.editor.MultiValue
import dev.ma3d.editor.Rgba

/*
 * Deep-inspector editors (curve, gradient, colour, range, multi-edit),
 * split out of StudioPanels.kt.
 */

/** Curve canvas: grid, sampled curve, draggable keys, click to add. */
@Composable
public fun CurveEditor(
    curve: dev.ma3d.editor.InspectorCurve,
    onChange: (dev.ma3d.editor.InspectorCurve) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    Box(
        modifier =
            modifier
                .background(palette.insetBackground, RoundedCornerShape(4.dp))
                .border(1.dp, palette.fieldBorder, RoundedCornerShape(4.dp))
                .semantics {
                    contentDescription =
                        "Curve editor, ${curve.keys().size} keys"
                },
    ) {
        Canvas(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(10.dp)
                    .pointerInput(curve) {
                        var dragIndex: Int? = null
                        detectDragGestures(
                            onDragStart = { offset ->
                                val x = offset.x / size.width
                                val y = 1f - offset.y / size.height
                                dragIndex = curve.keyNear(x, y, radius = 0.09f)
                                if (dragIndex == null) {
                                    onChange(
                                        curve.withKey(CurveKey(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))),
                                    )
                                }
                            },
                            onDrag = { change, _ ->
                                change.consume()
                                val index = dragIndex ?: return@detectDragGestures
                                val x = (change.position.x / size.width).coerceIn(0f, 1f)
                                val y = (1f - change.position.y / size.height).coerceIn(0f, 1f)
                                onChange(curve.movedKey(index, x, y))
                            },
                            onDragEnd = { dragIndex = null },
                        )
                    },
        ) {
            // Grid quarters.
            for (i in 0..4) {
                val fraction = i / 4f
                drawLine(
                    color = palette.viewportGrid,
                    start = Offset(size.width * fraction, 0f),
                    end = Offset(size.width * fraction, size.height),
                    strokeWidth = 1f,
                )
                drawLine(
                    color = palette.viewportGrid,
                    start = Offset(0f, size.height * fraction),
                    end = Offset(size.width, size.height * fraction),
                    strokeWidth = 1f,
                )
            }
            val samples = curve.sample(96)
            val path = Path()
            samples.forEachIndexed { index, value ->
                val x = size.width * index / (samples.size - 1)
                val y = size.height * (1f - value.coerceIn(0f, 1f))
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            val fill = Path()
            fill.addPath(path)
            fill.lineTo(size.width, size.height)
            fill.lineTo(0f, size.height)
            fill.close()
            drawPath(fill, palette.accent.copy(alpha = 0.14f))
            drawPath(path, palette.accent, style = Stroke(width = 2f))
            for (key in curve.keys()) {
                val center = Offset(size.width * key.x, size.height * (1f - key.y))
                drawCircle(color = palette.panelBackground, radius = 6f, center = center)
                drawCircle(color = palette.accent, radius = 6f, center = center, style = Stroke(width = 2f))
                drawCircle(color = palette.accent, radius = 2.5f, center = center)
            }
        }
    }
}

/** Gradient bar with stop handles; drag a handle, click bar to add. */
@Composable
public fun GradientEditor(
    gradient: dev.ma3d.editor.InspectorGradient,
    onChange: (dev.ma3d.editor.InspectorGradient) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    val stops = gradient.stops()
    val brush =
        Brush.horizontalGradient(
            colorStops =
                stops
                    .map { stop ->
                        stop.position to Color(stop.color.r, stop.color.g, stop.color.b, stop.color.a)
                    }.toTypedArray(),
        )
    Column(modifier = modifier) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(34.dp)
                    .background(brush, RoundedCornerShape(4.dp))
                    .border(1.dp, palette.fieldBorder, RoundedCornerShape(4.dp))
                    .pointerInput(gradient) {
                        detectTapGestures { offset ->
                            val position = (offset.x / size.width).coerceIn(0f, 1f)
                            onChange(
                                gradient.withStop(
                                    GradientStop(position, gradient.colorAt(position)),
                                ),
                            )
                        }
                    }.semantics {
                        contentDescription = "Gradient editor, ${stops.size} stops"
                    },
        )
        Box(modifier = Modifier.fillMaxWidth().height(22.dp)) {
            Canvas(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .pointerInput(gradient) {
                            var dragIndex: Int? = null
                            detectDragGestures(
                                onDragStart = { offset ->
                                    val position = offset.x / size.width
                                    dragIndex =
                                        stops.indices
                                            .minByOrNull {
                                                kotlin.math.abs(stops[it].position - position)
                                            }?.takeIf {
                                                kotlin.math.abs(stops[it].position - position) < 0.06f
                                            }
                                },
                                onDrag = { change, _ ->
                                    change.consume()
                                    val index = dragIndex ?: return@detectDragGestures
                                    val position =
                                        (change.position.x / size.width).coerceIn(0f, 1f)
                                    onChange(gradient.movedStop(index, position))
                                },
                                onDragEnd = { dragIndex = null },
                            )
                        },
            ) {
                for (stop in stops) {
                    val x = size.width * stop.position
                    val color = Color(stop.color.r, stop.color.g, stop.color.b)
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(x - 7f, 3f),
                        size = Size(14f, 16f),
                        cornerRadius = CornerRadius(3f, 3f),
                    )
                    drawRoundRect(
                        color = palette.textPrimary,
                        topLeft = Offset(x - 7f, 3f),
                        size = Size(14f, 16f),
                        cornerRadius = CornerRadius(3f, 3f),
                        style = Stroke(width = 1.5f),
                    )
                }
            }
        }
    }
}

/** HSV sliders + hex field + swatch with contrast readout. */
@Composable
public fun ColorPicker(
    color: Rgba,
    onChange: (Rgba) -> Unit,
) {
    val palette = LocalEditorPalette.current
    val hsv = ColorMath.toHsv(color)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier =
                Modifier
                    .width(52.dp)
                    .height(52.dp)
                    .background(
                        Color(color.r, color.g, color.b, color.a),
                        RoundedCornerShape(4.dp),
                    ).border(1.dp, palette.fieldBorder, RoundedCornerShape(4.dp)),
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            RangeSliderRow(
                label = "Hue",
                value = FloatRangeValue(hsv.hue, 0f, 360f),
                onChange = { onChange(ColorMath.fromHsv(hsv.copy(hue = it.value))) },
            )
            RangeSliderRow(
                label = "Saturation",
                value = FloatRangeValue(hsv.saturation, 0f, 1f),
                onChange = {
                    onChange(ColorMath.fromHsv(hsv.copy(saturation = it.value)))
                },
            )
            RangeSliderRow(
                label = "Value",
                value = FloatRangeValue(hsv.value, 0f, 1f),
                onChange = { onChange(ColorMath.fromHsv(hsv.copy(value = it.value))) },
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.width(120.dp)) {
            FieldLabel("Hex")
            EditorTextField(
                value = color.toHex(),
                onCommit = { text ->
                    runCatching { ColorMath.fromHex(text) }
                        .onSuccess { onChange(it) }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(4.dp))
            val contrast = ColorMath.contrastRatio(color, Rgba(0.08f, 0.09f, 0.11f))
            BasicText(
                text = "contrast ${formatFloat(contrast)}:1",
                style =
                    EditorTextStyles.monoSmall.copy(
                        color = if (contrast >= 4.5f) palette.success else palette.warning,
                    ),
                maxLines = 1,
            )
        }
    }
}

/** Legacy binding over the visual-script demo values. */
@Composable
public fun CurveEditor(
    visual: VisualScriptGuiState,
    modifier: Modifier = Modifier,
) {
    CurveEditor(visual.inspectorCurve, { visual.setCurve(it) }, modifier)
}

/** Legacy binding over the visual-script demo values. */
@Composable
public fun GradientEditor(
    visual: VisualScriptGuiState,
    modifier: Modifier = Modifier,
) {
    GradientEditor(visual.inspectorGradient, { visual.setGradient(it) }, modifier)
}

/** Legacy binding over the visual-script demo values. */
@Composable
public fun ColorPicker(visual: VisualScriptGuiState) {
    ColorPicker(visual.inspectorColor, { visual.setInspectorColor(it) })
}

/** Label + draggable track + numeric field for a [FloatRangeValue]. */
@Composable
public fun RangeSliderRow(
    label: String,
    value: FloatRangeValue,
    onChange: (FloatRangeValue) -> Unit,
) {
    val palette = LocalEditorPalette.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FieldLabel(label, modifier = Modifier.width(84.dp))
        Box(
            modifier =
                Modifier
                    .weight(1f)
                    .height(18.dp)
                    .background(palette.insetBackground, RoundedCornerShape(3.dp))
                    .border(1.dp, palette.fieldBorder, RoundedCornerShape(3.dp))
                    .pointerInput(value) {
                        detectDragGestures(
                            onDragStart = { offset ->
                                onChange(value.withNormalized(offset.x / size.width))
                            },
                            onDrag = { change, _ ->
                                change.consume()
                                onChange(value.withNormalized(change.position.x / size.width))
                            },
                        )
                    }.semantics {
                        contentDescription = "$label ${(value.normalized * 100).toInt()}%"
                    },
        ) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth(value.normalized.coerceAtLeast(0.01f))
                        .fillMaxHeight()
                        .background(palette.accent.copy(alpha = 0.55f), RoundedCornerShape(3.dp)),
            )
        }
        Spacer(Modifier.width(8.dp))
        EditorTextField(
            value = formatFloat(value.value),
            onCommit = { text -> value.parse(text)?.let(onChange) },
            modifier = Modifier.width(72.dp),
        )
    }
}

/** Shows how a multi-selection property reads (single vs mixed). */
@Composable
public fun MultiEditReadout(visual: VisualScriptGuiState) {
    val palette = LocalEditorPalette.current
    val selectedCount = visual.session.selection.size
    val roughnessValues =
        if (selectedCount <= 1) {
            listOf(visual.inspectorRoughness)
        } else {
            List(selectedCount) { index ->
                (visual.inspectorRoughness + index * 0.07f).coerceIn(0f, 1f)
            }
        }
    val multi = MultiValue.ofFloats(roughnessValues)
    Column {
        BasicText(text = "MULTI-EDIT", style = EditorTextStyles.panelTitle, maxLines = 1)
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            FieldLabel("Roughness ×$selectedCount", modifier = Modifier.width(130.dp))
            if (multi.isMixed) {
                PanelBadge(
                    text =
                        visual.text("inspector.mixed") +
                            " (${(multi as MultiValue.Mixed).distinctCount})",
                    color = palette.warning,
                )
            } else {
                BasicText(
                    text = formatFloat(multi.displayValue()),
                    style = EditorTextStyles.mono,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.weight(1f))
            BasicText(
                text = "editing writes to all selected",
                style = EditorTextStyles.monoSmall,
                maxLines = 1,
            )
        }
    }
}
