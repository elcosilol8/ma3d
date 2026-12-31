// Compose convention: @Composable functions are PascalCase, like types.
@file:Suppress("ktlint:standard:function-naming")

package dev.ma3d.editor.gui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Ma3d editor dark theme.
 *
 * The GUI deliberately does not use Material3: a game editor wants dense,
 * square, low-chrome panels (Unreal/Unity style), and owning the palette and
 * widgets keeps the dependency surface at Compose UI + Foundation only. All
 * colors live here so panels never hard-code their own shades; the single
 * accent is a warm amber that reads as "selected / active" against the
 * blue-grey panels, with the classic RGB axis colors reserved for gizmos and
 * transform fields.
 */
public data class EditorPalette(
    public val windowBackground: Color,
    public val panelBackground: Color,
    public val panelHeader: Color,
    public val panelBorder: Color,
    public val insetBackground: Color,
    public val fieldBackground: Color,
    public val fieldBorder: Color,
    public val hoverBackground: Color,
    public val pressedBackground: Color,
    public val selectionBackground: Color,
    public val selectionBorder: Color,
    public val textPrimary: Color,
    public val textSecondary: Color,
    public val textDisabled: Color,
    public val accent: Color,
    public val accentText: Color,
    public val success: Color,
    public val warning: Color,
    public val error: Color,
    public val info: Color,
    public val axisX: Color,
    public val axisY: Color,
    public val axisZ: Color,
    public val viewportBackground: Color,
    public val viewportGrid: Color,
    public val viewportGridMajor: Color,
    public val nodeWireframe: Color,
    public val nodeLink: Color,
    public val splitter: Color,
    public val splitterHover: Color,
    public val tabActive: Color,
    public val tabInactive: Color,
    public val menuBackground: Color,
    public val menuBorder: Color,
    public val scrollbarThumb: Color,
    public val playActive: Color,
)

/** The one palette the editor ships with; [EditorTheme] provides it. */
public val Ma3dDarkPalette: EditorPalette =
    EditorPalette(
        windowBackground = Color(0xFF14171C),
        panelBackground = Color(0xFF1C2027),
        panelHeader = Color(0xFF232833),
        panelBorder = Color(0xFF0D0F13),
        insetBackground = Color(0xFF171B21),
        fieldBackground = Color(0xFF101318),
        fieldBorder = Color(0xFF333B49),
        hoverBackground = Color(0xFF2A303C),
        pressedBackground = Color(0xFF343D4D),
        selectionBackground = Color(0xFF3D3423),
        selectionBorder = Color(0xFFF0A840),
        textPrimary = Color(0xFFE6E9EF),
        textSecondary = Color(0xFF9AA5B5),
        textDisabled = Color(0xFF5C6675),
        accent = Color(0xFFF0A840),
        accentText = Color(0xFF1A1408),
        success = Color(0xFF7BC47F),
        warning = Color(0xFFE8C468),
        error = Color(0xFFE06C5F),
        info = Color(0xFF6FA8D8),
        axisX = Color(0xFFE05B4B),
        axisY = Color(0xFF7BC47F),
        axisZ = Color(0xFF5B8DE0),
        viewportBackground = Color(0xFF11151B),
        viewportGrid = Color(0xFF232A35),
        viewportGridMajor = Color(0xFF303A49),
        nodeWireframe = Color(0xFF8FA3BC),
        nodeLink = Color(0xFF46536A),
        splitter = Color(0xFF0D0F13),
        splitterHover = Color(0xFFF0A840),
        tabActive = Color(0xFF1C2027),
        tabInactive = Color(0xFF171B21),
        menuBackground = Color(0xFF232833),
        menuBorder = Color(0xFF3A4356),
        scrollbarThumb = Color(0xFF3A4356),
        playActive = Color(0xFF7BC47F),
    )

/** Dense editor metrics: row heights, paddings and control sizes in dp. */
public object EditorMetrics {
    public val menuBarHeight: Dp = 28.dp
    public val toolbarHeight: Dp = 36.dp
    public val statusBarHeight: Dp = 24.dp
    public val panelHeaderHeight: Dp = 26.dp
    public val tabHeight: Dp = 26.dp
    public val rowHeight: Dp = 22.dp
    public val fieldHeight: Dp = 24.dp
    public val buttonHeight: Dp = 26.dp
    public val splitterThickness: Dp = 5.dp
    public val panelPadding: Dp = 8.dp
    public val smallPadding: Dp = 4.dp
    public val indentPerDepth: Dp = 14.dp
    public val cornerRadius: Dp = 3.dp
    public val iconButtonSize: Dp = 28.dp
    public val hierarchyMinWidth: Dp = 180.dp
    public val inspectorMinWidth: Dp = 240.dp
    public val viewportMinWidth: Dp = 320.dp
    public val bottomPanelMinHeight: Dp = 110.dp
}

/** Text styles for the editor chrome; monospace is used for numbers and logs. */
public object EditorTextStyles {
    public val title: TextStyle =
        TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp,
            color = Ma3dDarkPalette.textPrimary,
        )
    public val panelTitle: TextStyle =
        TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.SemiBold,
            fontSize = 11.sp,
            letterSpacing = 0.8.sp,
            color = Ma3dDarkPalette.textSecondary,
        )
    public val body: TextStyle =
        TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontSize = 12.sp,
            color = Ma3dDarkPalette.textPrimary,
        )
    public val bodySmall: TextStyle =
        TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontSize = 11.sp,
            color = Ma3dDarkPalette.textPrimary,
        )
    public val secondary: TextStyle =
        TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontSize = 11.sp,
            color = Ma3dDarkPalette.textSecondary,
        )
    public val mono: TextStyle =
        TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = Ma3dDarkPalette.textPrimary,
        )
    public val monoSmall: TextStyle =
        TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = Ma3dDarkPalette.textSecondary,
        )
    public val field: TextStyle =
        TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = Ma3dDarkPalette.textPrimary,
        )
    public val button: TextStyle =
        TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.Medium,
            fontSize = 11.sp,
            color = Ma3dDarkPalette.textPrimary,
        )
    public val menuItem: TextStyle =
        TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontSize = 12.sp,
            color = Ma3dDarkPalette.textPrimary,
        )
    public val shortcut: TextStyle =
        TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontSize = 11.sp,
            color = Ma3dDarkPalette.textSecondary,
        )
    public val viewportLabel: TextStyle =
        TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.Medium,
            fontSize = 11.sp,
            color = Ma3dDarkPalette.textPrimary,
        )
    public val error: TextStyle =
        TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontSize = 11.sp,
            color = Ma3dDarkPalette.error,
        )
}

/** Composition local carrying the active [EditorPalette]. */
public val LocalEditorPalette: androidx.compose.runtime.ProvidableCompositionLocal<EditorPalette> =
    staticCompositionLocalOf { Ma3dDarkPalette }

/** Provides the Ma3d dark palette to [content]. */
@Composable
public fun EditorTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalEditorPalette provides Ma3dDarkPalette) {
        content()
    }
}

/** Convenience accessor used by every panel and widget. */
public object EditorThemeAccess {
    /** The palette provided by [EditorTheme], or the dark default. */
    @Composable
    public fun palette(): EditorPalette = LocalEditorPalette.current
}
