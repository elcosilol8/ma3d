package dev.ma3d.editor.gui

import dev.ma3d.editor.GizmoMode
import dev.ma3d.editor.KeyChord

/**
 * Every command the editor chrome can issue, as data.
 *
 * Menus, the toolbar, keyboard shortcuts and the console all dispatch
 * [EditorAction]s through [EditorGuiState.dispatch], so there is exactly one
 * place that maps a user gesture to an [dev.ma3d.editor.EditorSession]
 * operation (and therefore to the undo stack). Adding a menu entry is adding
 * an enum entry plus one dispatch branch; enablement lives in
 * [EditorGuiState.isEnabled] so menus and toolbar never disagree.
 */
public enum class EditorAction(
    public val label: String,
    public val shortcut: KeyChord?,
    public val menu: String,
) {
    NewScene("New Scene", KeyChord("n", ctrl = true), "File"),
    SaveScene("Save Scene", KeyChord("s", ctrl = true), "File"),
    SaveSceneAs("Save Scene As...", KeyChord("s", ctrl = true, shift = true), "File"),
    OpenScene("Open Scene...", KeyChord("o", ctrl = true), "File"),
    Quit("Quit", KeyChord("q", ctrl = true), "File"),

    Undo("Undo", KeyChord("z", ctrl = true), "Edit"),
    Redo("Redo", KeyChord("y", ctrl = true), "Edit"),
    RedoShift("Redo", KeyChord("z", ctrl = true, shift = true), "Edit"),
    Duplicate("Duplicate", KeyChord("d", ctrl = true), "Edit"),
    Delete("Delete", KeyChord("delete"), "Edit"),
    Rename("Rename...", KeyChord("f2"), "Edit"),
    SelectAll("Select All", KeyChord("a", ctrl = true), "Edit"),
    ClearSelection("Clear Selection", KeyChord("escape"), "Edit"),

    AddNode("Add Node", KeyChord("n", ctrl = true, shift = true), "Scene"),
    AddChildNode("Add Child Node", null, "Scene"),
    AddLight("Add Light", null, "Scene"),
    AddCamera("Add Camera", null, "Scene"),
    AddMesh("Add Mesh", null, "Scene"),
    GroupSelection("Group Selection", KeyChord("g", ctrl = true), "Scene"),
    FrameSelection("Frame Selection", KeyChord("f"), "Scene"),
    FrameAll("Frame All", KeyChord("f", shift = true), "Scene"),

    Play("Play", KeyChord("p", ctrl = true), "Play"),
    Stop("Stop", KeyChord("p", ctrl = true, shift = true), "Play"),
    StepFrame("Step Frame", KeyChord("."), "Play"),

    ToolTranslate("Translate Tool", KeyChord("w"), "Tools"),
    ToolRotate("Rotate Tool", KeyChord("e"), "Tools"),
    ToolScale("Scale Tool", KeyChord("r"), "Tools"),
    ToggleSnap("Toggle Snapping", KeyChord("x"), "Tools"),
    ToggleGrid("Toggle Grid", KeyChord("g"), "Tools"),
    ToggleLabels("Toggle Labels", KeyChord("l"), "Tools"),

    ToggleHierarchy("Hierarchy", null, "View"),
    ToggleInspector("Inspector", null, "View"),
    ToggleConsole("Console", null, "View"),
    ToggleTimeline("Timeline", null, "View"),
    ToggleMaterial("Material Graph", null, "View"),
    ToggleProject("Project", null, "View"),
    ToggleProfiler("Profiler", null, "View"),
    ToggleAssets("Assets", null, "View"),
    ToggleFrameProfiler("Frame Profiler", null, "View"),
    ToggleVisualScript("Visual Script", null, "View"),
    ToggleHistory("History", null, "View"),
    ToggleDeepInspector("Inspector+", null, "View"),
    TogglePreferences("Preferences", KeyChord(",", ctrl = true), "View"),
    ToggleDiagnostics("Diagnostics", null, "View"),
    ToggleSearch("Search", KeyChord("f", ctrl = true, shift = true), "View"),
    ToggleProfilerDeep("Profiler+", null, "View"),
    ToggleAssetInsights("Asset Insights", null, "View"),
    ToggleVisualSync("Visual Sync", null, "View"),
    OpenCommandPalette(
        "Command Palette",
        KeyChord("p", ctrl = true, alt = true),
        "View",
    ),
    ResetLayout("Reset Layout", null, "View"),

    ShowShortcuts("Keyboard Shortcuts", KeyChord("f1"), "Help"),
    About("About Ma3d Editor", null, "Help"),
    ;

    /** Human-readable shortcut, e.g. `Ctrl+Shift+S`, or empty when unbound. */
    public val shortcutText: String
        get() = shortcut?.let { formatChord(it) } ?: ""

    /** Gizmo mode this action selects, for the three tool actions. */
    public val gizmoMode: GizmoMode?
        get() =
            when (this) {
                ToolTranslate -> GizmoMode.TRANSLATE
                ToolRotate -> GizmoMode.ROTATE
                ToolScale -> GizmoMode.SCALE
                else -> null
            }

    /** Panel this action toggles, for the View-menu panel actions. */
    public val panel: EditorPanel?
        get() =
            when (this) {
                ToggleHierarchy -> EditorPanel.Hierarchy
                ToggleInspector -> EditorPanel.Inspector
                ToggleConsole -> EditorPanel.Console
                ToggleTimeline -> EditorPanel.Timeline
                ToggleMaterial -> EditorPanel.Material
                ToggleProject -> EditorPanel.Project
                ToggleProfiler -> EditorPanel.Profiler
                ToggleAssets -> EditorPanel.Assets
                ToggleFrameProfiler -> EditorPanel.FrameProfiler
                ToggleVisualScript -> EditorPanel.VisualScript
                ToggleHistory -> EditorPanel.History
                ToggleDeepInspector -> EditorPanel.DeepInspector
                TogglePreferences -> EditorPanel.Preferences
                ToggleDiagnostics -> EditorPanel.Diagnostics
                ToggleSearch -> EditorPanel.Search
                ToggleProfilerDeep -> EditorPanel.ProfilerDeep
                ToggleAssetInsights -> EditorPanel.AssetInsights
                ToggleVisualSync -> EditorPanel.VisualSync
                else -> null
            }

    public companion object {
        /** Menus in menu-bar order. */
        public val menus: List<String> = listOf("File", "Edit", "Scene", "Play", "Tools", "View", "Help")

        /** Actions belonging to [menu], in declaration order, de-duplicated by label. */
        public fun forMenu(menu: String): List<EditorAction> {
            val seen = mutableSetOf<String>()
            return entries.filter { it.menu == menu && seen.add(it.label) }
        }

        /** Action bound to [chord], or null when the chord is unbound. */
        public fun forChord(chord: KeyChord): EditorAction? = entries.firstOrNull { it.shortcut != null && chordsEqual(it.shortcut, chord) }
    }
}

/** Formats a [KeyChord] as `Ctrl+Shift+Delete` style text. */
public fun formatChord(chord: KeyChord): String {
    val parts = mutableListOf<String>()
    if (chord.ctrl) parts.add("Ctrl")
    if (chord.alt) parts.add("Alt")
    if (chord.shift) parts.add("Shift")
    parts.add(displayKey(chord.key))
    return parts.joinToString("+")
}

/** Display name for one key token (`delete` -> `Delete`, `f2` -> `F2`). */
public fun displayKey(key: String): String =
    when (val lower = key.lowercase()) {
        "delete" -> "Delete"
        "backspace" -> "Backspace"
        "escape" -> "Esc"
        "space", " " -> "Space"
        "enter" -> "Enter"
        "arrowup" -> "Up"
        "arrowdown" -> "Down"
        "arrowleft" -> "Left"
        "arrowright" -> "Right"
        "pageup" -> "PageUp"
        "pagedown" -> "PageDown"
        else -> if (lower.length == 1) lower.uppercase() else lower.replaceFirstChar { it.uppercase() }
    }

/**
 * Parses `Ctrl+Shift+S` style text into a [KeyChord]. Modifier order does
 * not matter; unknown modifiers and empty keys are rejected.
 */
public fun parseChord(text: String): KeyChord {
    val parts = text.split('+').map { it.trim() }.filter { it.isNotEmpty() }
    require(parts.isNotEmpty()) { "empty shortcut" }
    var ctrl = false
    var shift = false
    var alt = false
    var key: String? = null
    for (part in parts) {
        when (part.lowercase()) {
            "ctrl", "control", "cmd", "command" -> ctrl = true
            "shift" -> shift = true
            "alt", "option" -> alt = true
            else -> {
                require(key == null) { "shortcut '$text' has more than one key" }
                key = part.lowercase()
            }
        }
    }
    val rawKey = key ?: throw IllegalArgumentException("shortcut '$text' has no key")
    val resolved =
        when (rawKey) {
            "esc" -> "escape"
            "del" -> "delete"
            "return" -> "enter"
            "up" -> "arrowup"
            "down" -> "arrowdown"
            "left" -> "arrowleft"
            "right" -> "arrowright"
            else -> rawKey
        }
    return KeyChord(resolved, ctrl = ctrl, shift = shift, alt = alt)
}

/** Chord equality with case-insensitive keys. */
public fun chordsEqual(
    a: KeyChord,
    b: KeyChord,
): Boolean = a.key.lowercase() == b.key.lowercase() && a.ctrl == b.ctrl && a.shift == b.shift && a.alt == b.alt

/**
 * Finds shortcut conflicts in [actions]: chords bound to more than one
 * action. The shipped catalogue has none; this guards future additions and
 * is exercised by tests with synthetic catalogues.
 */
public fun shortcutConflicts(actions: List<EditorAction>): Map<KeyChord, List<EditorAction>> {
    val byChord = mutableMapOf<String, MutableList<EditorAction>>()
    val chordByKey = mutableMapOf<String, KeyChord>()
    for (action in actions) {
        val chord = action.shortcut ?: continue
        val key = formatChord(chord)
        byChord.getOrPut(key) { mutableListOf() }.add(action)
        chordByKey[key] = chord
    }
    val conflicts = linkedMapOf<KeyChord, List<EditorAction>>()
    for ((key, bound) in byChord) {
        // Redo and RedoShift intentionally share a label but not a chord;
        // a real conflict is two different labels on one chord.
        if (bound.map { it.label }.distinct().size > 1) {
            conflicts[chordByKey.getValue(key)] = bound
        }
    }
    return conflicts
}

/** Severity of one console line. */
public enum class LogSeverity {
    Info,
    Success,
    Warning,
    Error,
    Command,
}

/** One immutable console line with a monotonic sequence number. */
public data class LogEntry(
    public val sequence: Long,
    public val severity: LogSeverity,
    public val text: String,
)

/**
 * Bounded console log. Old lines fall off the front once [capacity] is
 * exceeded so a long session cannot grow memory without bound; filtering by
 * severity and substring is a pure function over the retained lines.
 */
public class ConsoleLog(
    public val capacity: Int = 1000,
) {
    init {
        require(capacity >= 1) { "console capacity must be >= 1" }
    }

    private val entries: ArrayDeque<LogEntry> = ArrayDeque()
    private var nextSequence: Long = 1L

    /** Number of retained lines. */
    public val size: Int
        get() = entries.size

    /** Appends a line and returns it. */
    public fun log(
        severity: LogSeverity,
        text: String,
    ): LogEntry {
        val entry = LogEntry(nextSequence++, severity, text)
        entries.addLast(entry)
        while (entries.size > capacity) {
            entries.removeFirst()
        }
        return entry
    }

    public fun info(text: String): LogEntry = log(LogSeverity.Info, text)

    public fun success(text: String): LogEntry = log(LogSeverity.Success, text)

    public fun warning(text: String): LogEntry = log(LogSeverity.Warning, text)

    public fun error(text: String): LogEntry = log(LogSeverity.Error, text)

    public fun command(text: String): LogEntry = log(LogSeverity.Command, text)

    /** All retained lines, oldest first. */
    public fun all(): List<LogEntry> = entries.toList()

    /** Lines matching an optional severity set and case-insensitive query. */
    public fun filter(
        severities: Set<LogSeverity>? = null,
        query: String = "",
    ): List<LogEntry> {
        val needle = query.trim().lowercase()
        return entries.filter { entry ->
            (severities == null || entry.severity in severities) &&
                (needle.isEmpty() || entry.text.lowercase().contains(needle))
        }
    }

    /** Count of retained lines per severity (every severity present). */
    public fun counts(): Map<LogSeverity, Int> {
        val result = LogSeverity.entries.associateWith { 0 }.toMutableMap()
        for (entry in entries) {
            result[entry.severity] = result.getValue(entry.severity) + 1
        }
        return result
    }

    public fun clear() {
        entries.clear()
    }
}
