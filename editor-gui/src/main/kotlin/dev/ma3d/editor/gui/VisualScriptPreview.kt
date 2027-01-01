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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/*
 * Generated-Rotlang preview, token colouring and validation issue list,
 * split out of VisualScriptPanel.kt.
 */

/** Generated Rotlang with lightweight syntax colouring and line numbers. */
@Composable
public fun RotlangPreview(
    visual: VisualScriptGuiState,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEditorPalette.current
    val code = visual.rotlangPreview()
    Column(modifier = modifier.fillMaxWidth().padding(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                text = visual.text("visual.preview").uppercase(),
                style = EditorTextStyles.panelTitle,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            PanelBadge(text = "${code.lines().size} lines", color = palette.textSecondary)
        }
        Spacer(Modifier.height(6.dp))
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(palette.fieldBackground, RoundedCornerShape(4.dp))
                    .border(1.dp, palette.fieldBorder, RoundedCornerShape(4.dp))
                    .padding(8.dp)
                    .semantics { contentDescription = visual.text("visual.preview") },
        ) {
            BasicText(
                text = highlightRotlang(code, palette),
                style = EditorTextStyles.mono,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
            )
        }
    }
}

private val ROTLANG_KEYWORDS: Set<String> =
    setOf(
        "fun",
        "var",
        "val",
        "if",
        "else",
        "for",
        "in",
        "while",
        "return",
        "true",
        "false",
        "class",
        "object",
        "when",
        "import",
        "package",
    )

/** Deterministic token colouring for the preview (comments, strings, keywords, numbers). */
public fun highlightRotlang(
    code: String,
    palette: EditorPalette,
): androidx.compose.ui.text.AnnotatedString =
    buildAnnotatedString {
        var index = 0
        while (index < code.length) {
            val (end, style) = rotlangToken(code, index, palette)
            if (style == null) {
                append(code[index])
                index++
            } else {
                withStyle(style) { append(code.substring(index, end)) }
                index = end
            }
        }
    }

/** End index + style of the token at [index]; style null = single plain char. */
private fun rotlangToken(
    code: String,
    index: Int,
    palette: EditorPalette,
): Pair<Int, SpanStyle?> =
    when {
        code.startsWith("//", index) -> {
            val end = code.indexOf('\n', index).let { if (it < 0) code.length else it }
            end to SpanStyle(color = palette.textDisabled)
        }
        code.startsWith("/*", index) -> {
            val end = code.indexOf("*/", index).let { if (it < 0) code.length else it + 2 }
            end to SpanStyle(color = palette.textDisabled)
        }
        code[index] == '"' -> rotlangStringToken(code, index, palette)
        code[index].isDigit() -> {
            var end = index
            while (end < code.length && (code[end].isDigit() || code[end] == '.')) end++
            end to SpanStyle(color = palette.info)
        }
        code[index].isLetter() || code[index] == '_' -> rotlangWordToken(code, index, palette)
        else -> index + 1 to null
    }

private fun rotlangStringToken(
    code: String,
    index: Int,
    palette: EditorPalette,
): Pair<Int, SpanStyle?> {
    var end = index + 1
    while (end < code.length && code[end] != '"' && code[end] != '\n') {
        if (code[end] == '\\') end++
        end++
    }
    return minOf(end + 1, code.length) to SpanStyle(color = palette.warning)
}

private fun rotlangWordToken(
    code: String,
    index: Int,
    palette: EditorPalette,
): Pair<Int, SpanStyle?> {
    var end = index
    while (end < code.length && (code[end].isLetterOrDigit() || code[end] == '_')) end++
    val word = code.substring(index, end)
    val style =
        when {
            word in ROTLANG_KEYWORDS ->
                SpanStyle(color = palette.accent, fontWeight = FontWeight.Bold)
            word.first().isUpperCase() -> SpanStyle(color = Color(0xFF9EC8E8))
            else -> SpanStyle(color = palette.textPrimary)
        }
    return end to style
}

/** Validation issues; clicking one focuses its node. */
@Composable
public fun IssueList(visual: VisualScriptGuiState) {
    val palette = LocalEditorPalette.current
    val issues = visual.issues()
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(118.dp)
                .padding(10.dp),
    ) {
        BasicText(
            text = visual.text("visual.issues", mapOf("count" to issues.size)).uppercase(),
            style = EditorTextStyles.panelTitle,
            maxLines = 1,
        )
        Spacer(Modifier.height(4.dp))
        if (issues.isEmpty()) {
            BasicText(
                text = "✓ " + visual.text("visual.noIssues"),
                style = EditorTextStyles.bodySmall.copy(color = palette.success),
            )
        } else {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                for (issue in issues) {
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clickable(enabled = issue.nodeId != null) {
                                    issue.nodeId?.let { visual.focusNode(it) }
                                }.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            text = if (issue.isError) "✕" else "!",
                            style =
                                EditorTextStyles.bodySmall.copy(
                                    color = if (issue.isError) palette.error else palette.warning,
                                ),
                            maxLines = 1,
                        )
                        Spacer(Modifier.width(6.dp))
                        BasicText(
                            text = issue.problem,
                            style = EditorTextStyles.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}
