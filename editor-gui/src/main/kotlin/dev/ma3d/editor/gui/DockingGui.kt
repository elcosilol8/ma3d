package dev.ma3d.editor.gui

import dev.ma3d.editor.DockAxis
import dev.ma3d.editor.DockLayout
import dev.ma3d.editor.DockNode
import dev.ma3d.editor.DockRect
import dev.ma3d.editor.DockSide

/*
 * Docking model for the Compose frontend, built on the headless
 * [DockLayout]/[DockNode] tree from the editor module.
 *
 * The editor module owns the tree structure and the rectangle solver; this
 * layer adds what a real window needs on top of it:
 * - a fixed panel catalogue ([EditorPanel]) with titles and minimum sizes,
 * - splitter descriptors so the UI can draw drag handles between panels and
 *   turn pointer drags into new split ratios ([GuiDockLayout.dragSplitter]),
 * - tab activation, panel show/hide (hide remembers where the panel was so
 *   showing it again restores the previous arrangement),
 * - a compact text serialization of the whole layout so a user's workspace
 *   can be persisted and restored deterministically.
 *
 * Everything here is pure math over [DockRect]s: no Compose types, so the
 * layout behaviour is unit-testable without a display or Skiko.
 */

/** Panels the editor window can host. [id] is the docking-tree panel id. */
public enum class EditorPanel(
    public val id: String,
    public val title: String,
    public val minWidth: Float,
    public val minHeight: Float,
) {
    Hierarchy("hierarchy", "Hierarchy", 180f, 160f),
    Viewport("viewport", "Viewport", 320f, 220f),
    Inspector("inspector", "Inspector", 240f, 200f),
    Console("console", "Console", 260f, 110f),
    Timeline("timeline", "Timeline", 260f, 110f),
    Material("material", "Material Graph", 260f, 110f),
    Project("project", "Project", 200f, 140f),
    Profiler("profiler", "Profiler", 220f, 120f),
    Assets("assets", "Assets", 220f, 160f),
    FrameProfiler("frame-profiler", "Frame Profiler", 300f, 140f),
    VisualScript("visualScript", "Visual Script", 420f, 260f),
    History("history", "History", 240f, 160f),
    DeepInspector("deepInspector", "Inspector+", 280f, 240f),
    Preferences("preferences", "Preferences", 300f, 260f),
    Diagnostics("diagnostics", "Diagnostics", 300f, 260f),
    Search("search", "Search", 320f, 260f),
    ProfilerDeep("profilerDeep", "Profiler+", 340f, 260f),
    AssetInsights("assetInsights", "Asset Insights", 340f, 260f),
    VisualSync("visualSync", "Visual Sync", 420f, 280f),
    BuildReadiness("buildReadiness", "Build Readiness", 340f, 280f),
    AssetPipeline("assetPipeline", "Asset Pipeline", 340f, 280f),
    VisualDebugger("visualDebugger", "Visual Debugger", 420f, 300f),
    ProfilerTimeline("profilerTimeline", "Profiler Timeline", 360f, 280f),
    StudioQuality("studioQuality", "Studio Quality", 340f, 280f),
    ;

    public companion object {
        /** Panel for a docking [id], or null when the id is unknown. */
        public fun byId(id: String): EditorPanel? = entries.firstOrNull { it.id == id }
    }
}

/**
 * One draggable divider between two dock areas. [path] addresses the split
 * node in the tree (0 = first child, 1 = second child, from the root);
 * [rect] is the splitter's own rectangle in window coordinates and
 * [splitRect] is the rectangle of the whole split, which the drag math
 * needs to convert a pointer position into a ratio.
 */
public data class Splitter(
    public val path: List<Int>,
    public val axis: DockAxis,
    public val rect: DockRect,
    public val splitRect: DockRect,
    public val ratio: Float,
)

/** Result of solving a layout for one window size. */
public data class SolvedLayout(
    public val panels: Map<String, DockRect>,
    public val splitters: List<Splitter>,
    public val tabGroups: List<TabGroup>,
)

/** A tab group as solved: its rectangle, member panels and active panel. */
public data class TabGroup(
    public val path: List<Int>,
    public val rect: DockRect,
    public val panelIds: List<String>,
    public val activePanelId: String,
)

/**
 * Mutable docking state for one editor window.
 *
 * Ratios are edited by rebuilding the immutable [DockNode] tree along the
 * splitter's path; the underlying [DockLayout] is re-created from the new
 * root so its structural operations (dock/remove) stay available.
 */
public class GuiDockLayout(
    initialRoot: DockNode = defaultDockTree(),
) {
    private var layout: DockLayout = DockLayout(initialRoot)

    /** Panels hidden through [hidePanel], with the tree they were removed from. */
    private val hiddenPanels: MutableSet<String> = mutableSetOf()

    /** Current docking tree root. */
    public val root: DockNode
        get() = layout.root

    /** Ids of panels currently present in the tree, in tree order. */
    public fun visiblePanelIds(): List<String> = layout.panelIds()

    /** Ids of panels hidden through [hidePanel]. */
    public fun hiddenPanelIds(): List<String> = hiddenPanels.sorted()

    /** True when [panel] is present in the docking tree. */
    public fun isVisible(panel: EditorPanel): Boolean = layout.contains(panel.id)

    /**
     * Solves panel rectangles, splitter rectangles and tab groups for a
     * window content area of [width] x [height] (dp, origin at top-left).
     * Splitter rectangles are [splitterThickness] wide and centred on the
     * boundary between the two children of each split.
     */
    public fun solve(
        width: Float,
        height: Float,
        splitterThickness: Float = DEFAULT_SPLITTER_THICKNESS,
    ): SolvedLayout {
        require(width > 0f && height > 0f) { "window size must be positive, was ${width}x$height" }
        require(splitterThickness >= 0f) { "splitter thickness must be >= 0" }
        val panels = layout.solve(width, height)
        val splitters = mutableListOf<Splitter>()
        val tabGroups = mutableListOf<TabGroup>()
        collect(root, DockRect(0f, 0f, width, height), emptyList(), splitterThickness, splitters, tabGroups)
        return SolvedLayout(panels, splitters, tabGroups)
    }

    private fun collect(
        node: DockNode,
        rect: DockRect,
        path: List<Int>,
        splitterThickness: Float,
        splitters: MutableList<Splitter>,
        tabGroups: MutableList<TabGroup>,
    ) {
        when (node) {
            is DockNode.Leaf -> Unit
            is DockNode.Tabs -> tabGroups.add(TabGroup(path, rect, node.panelIdsList, node.activePanel))
            is DockNode.Split -> {
                val horizontal = node.axis == DockAxis.HORIZONTAL
                val total = if (horizontal) rect.width else rect.height
                // Mirror DockLayout.solveNode's extent choice so the splitter
                // sits exactly on the boundary the solver produced. The first
                // child's solved extent is recovered from its panel rects.
                val firstExtent = firstChildExtent(node, rect)
                val half = splitterThickness / 2f
                val splitterRect =
                    if (horizontal) {
                        DockRect(rect.x + firstExtent - half, rect.y, splitterThickness, rect.height)
                    } else {
                        DockRect(rect.x, rect.y + firstExtent - half, rect.width, splitterThickness)
                    }
                splitters.add(Splitter(path, node.axis, splitterRect, rect, node.ratio))
                val firstRect =
                    if (horizontal) {
                        DockRect(rect.x, rect.y, firstExtent, rect.height)
                    } else {
                        DockRect(rect.x, rect.y, rect.width, firstExtent)
                    }
                val secondRect =
                    if (horizontal) {
                        DockRect(rect.x + firstExtent, rect.y, total - firstExtent, rect.height)
                    } else {
                        DockRect(rect.x, rect.y + firstExtent, rect.width, total - firstExtent)
                    }
                collect(node.first, firstRect, path + 0, splitterThickness, splitters, tabGroups)
                collect(node.second, secondRect, path + 1, splitterThickness, splitters, tabGroups)
            }
        }
    }

    private fun firstChildExtent(
        split: DockNode.Split,
        rect: DockRect,
    ): Float {
        // Solve just this subtree at the split's size and read the extent of
        // the first child's area from the union of its panel rectangles.
        val probe = DockLayout(split).solve(rect.width, rect.height)
        val horizontal = split.axis == DockAxis.HORIZONTAL
        var extent = 0f
        for (id in split.first.panelIds()) {
            val panelRect = probe[id] ?: continue
            extent = maxOf(extent, if (horizontal) panelRect.right else panelRect.bottom)
        }
        return extent
    }

    /**
     * Moves the splitter at [path] so its boundary sits at window coordinate
     * [position] (x for horizontal splits, y for vertical ones), given the
     * [splitRect] from the last solve. The ratio is clamped so both children
     * keep at least their minimum extent when the window is large enough,
     * and to the tree's legal ratio range otherwise. Returns the new ratio.
     */
    public fun dragSplitter(
        path: List<Int>,
        splitRect: DockRect,
        position: Float,
    ): Float {
        val split =
            nodeAt(path) as? DockNode.Split
                ?: throw IllegalArgumentException("no split at path $path")
        val horizontal = split.axis == DockAxis.HORIZONTAL
        val total = if (horizontal) splitRect.width else splitRect.height
        require(total > 0f) { "split extent must be positive" }
        val origin = if (horizontal) splitRect.x else splitRect.y
        val minFirst = minExtent(split.first, horizontal)
        val minSecond = minExtent(split.second, horizontal)
        var extent = position - origin
        extent =
            if (minFirst + minSecond <= total) {
                extent.coerceIn(minFirst, total - minSecond)
            } else {
                extent.coerceIn(0f, total)
            }
        val ratio = (extent / total).coerceIn(MIN_RATIO, MAX_RATIO)
        layout = DockLayout(replaceAt(root, path, split.copy(ratio = ratio)))
        return ratio
    }

    /** Sets the ratio of the split at [path] directly (clamped to legal range). */
    public fun setRatio(
        path: List<Int>,
        ratio: Float,
    ): Float {
        val split =
            nodeAt(path) as? DockNode.Split
                ?: throw IllegalArgumentException("no split at path $path")
        val clamped = ratio.coerceIn(MIN_RATIO, MAX_RATIO)
        layout = DockLayout(replaceAt(root, path, split.copy(ratio = clamped)))
        return clamped
    }

    /** Ratio of the split at [path], or null when the path is not a split. */
    public fun ratioAt(path: List<Int>): Float? = (nodeAt(path) as? DockNode.Split)?.ratio

    /** Activates [panelId] in its tab group. Returns false when not tabbed. */
    public fun activateTab(panelId: String): Boolean {
        val path = findTabsPath(root, panelId, emptyList()) ?: return false
        val tabs = nodeAt(path) as DockNode.Tabs
        val index = tabs.panelIdsList.indexOf(panelId)
        if (index == tabs.activeIndex) return true
        layout = DockLayout(replaceAt(root, path, tabs.copy(activeIndex = index)))
        return true
    }

    /** Active panel of the tab group containing [panelId], or [panelId] itself. */
    public fun activePanelFor(panelId: String): String {
        val path = findTabsPath(root, panelId, emptyList()) ?: return panelId
        return (nodeAt(path) as DockNode.Tabs).activePanel
    }

    /**
     * Hides [panel] by removing it from the tree. The viewport cannot be
     * hidden (the editor always shows the scene) and the last remaining
     * panel cannot be hidden either. Returns true when the panel was hidden.
     */
    public fun hidePanel(panel: EditorPanel): Boolean {
        if (panel == EditorPanel.Viewport) return false
        if (!layout.contains(panel.id)) return false
        if (!layout.remove(panel.id)) return false
        hiddenPanels.add(panel.id)
        return true
    }

    /**
     * Shows a previously hidden [panel], docking it back at its default
     * side relative to the viewport (or as a bottom tab for bottom panels).
     * Returns true when the panel became visible.
     */
    public fun showPanel(panel: EditorPanel): Boolean {
        if (layout.contains(panel.id)) return false
        val anchor =
            when {
                layout.contains(EditorPanel.Viewport.id) -> EditorPanel.Viewport.id
                else -> layout.panelIds().first()
            }
        val side =
            when (panel) {
                EditorPanel.Hierarchy, EditorPanel.Project, EditorPanel.Assets -> DockSide.LEFT
                EditorPanel.Inspector, EditorPanel.Profiler, EditorPanel.DeepInspector,
                EditorPanel.Preferences, EditorPanel.Diagnostics,
                EditorPanel.BuildReadiness, EditorPanel.StudioQuality,
                -> DockSide.RIGHT
                EditorPanel.Console, EditorPanel.Timeline, EditorPanel.Material,
                EditorPanel.FrameProfiler, EditorPanel.VisualScript, EditorPanel.History,
                EditorPanel.Search, EditorPanel.ProfilerDeep, EditorPanel.AssetInsights,
                EditorPanel.VisualSync, EditorPanel.AssetPipeline,
                EditorPanel.VisualDebugger, EditorPanel.ProfilerTimeline,
                -> DockSide.BOTTOM
                EditorPanel.Viewport -> DockSide.CENTER
            }
        val ratio =
            when (side) {
                DockSide.LEFT, DockSide.RIGHT -> 0.22f
                DockSide.BOTTOM -> 0.28f
                else -> 0.3f
            }
        layout.dock(anchor, panel.id, side, ratio)
        hiddenPanels.remove(panel.id)
        return true
    }

    /** Toggles [panel] visibility; returns the new visibility. */
    public fun togglePanel(panel: EditorPanel): Boolean =
        if (isVisible(panel)) {
            hidePanel(panel)
            false
        } else {
            showPanel(panel)
            true
        }

    /** Adopts another layout's tree (workspace restore). */
    public fun restoreFrom(other: GuiDockLayout) {
        layout = DockLayout(other.root)
        hiddenPanels.clear()
        hiddenPanels.addAll(other.hiddenPanels)
    }

    /** Restores the default workspace arrangement and unhides every panel. */
    public fun resetToDefault() {
        layout = DockLayout(defaultDockTree())
        hiddenPanels.clear()
    }

    /**
     * Serializes the layout to a compact deterministic text form, e.g.
     * `V(0.78,H(0.18,hierarchy,H(0.72,viewport,inspector)),T(console*,timeline,material))`.
     * `H`/`V` are horizontal/vertical splits with their ratio, `T` is a tab
     * group (`*` marks the active tab) and bare ids are leaves.
     */
    public fun serialize(): String {
        val out = StringBuilder()
        writeNode(root, out)
        return out.toString()
    }

    private fun writeNode(
        node: DockNode,
        out: StringBuilder,
    ) {
        when (node) {
            is DockNode.Leaf -> out.append(node.panelId)
            is DockNode.Tabs -> {
                out.append("T(")
                node.panelIdsList.forEachIndexed { index, id ->
                    if (index > 0) out.append(',')
                    out.append(id)
                    if (index == node.activeIndex) out.append('*')
                }
                out.append(')')
            }
            is DockNode.Split -> {
                out.append(if (node.axis == DockAxis.HORIZONTAL) "H(" else "V(")
                out.append(formatRatio(node.ratio))
                out.append(',')
                writeNode(node.first, out)
                out.append(',')
                writeNode(node.second, out)
                out.append(')')
            }
        }
    }

    /** Node at [path] (0 = first child, 1 = second), or null when absent. */
    public fun nodeAt(path: List<Int>): DockNode? {
        var node: DockNode = root
        for (step in path) {
            val split = node as? DockNode.Split ?: return null
            node =
                when (step) {
                    0 -> split.first
                    1 -> split.second
                    else -> return null
                }
        }
        return node
    }

    private fun replaceAt(
        node: DockNode,
        path: List<Int>,
        replacement: DockNode,
    ): DockNode {
        if (path.isEmpty()) return replacement
        val split = node as DockNode.Split
        return if (path.first() == 0) {
            split.copy(first = replaceAt(split.first, path.drop(1), replacement))
        } else {
            split.copy(second = replaceAt(split.second, path.drop(1), replacement))
        }
    }

    private fun findTabsPath(
        node: DockNode,
        panelId: String,
        path: List<Int>,
    ): List<Int>? =
        when (node) {
            is DockNode.Leaf -> null
            is DockNode.Tabs -> if (panelId in node.panelIdsList) path else null
            is DockNode.Split ->
                findTabsPath(node.first, panelId, path + 0)
                    ?: findTabsPath(node.second, panelId, path + 1)
        }

    private fun minExtent(
        node: DockNode,
        horizontal: Boolean,
    ): Float =
        when (node) {
            is DockNode.Leaf -> if (horizontal) node.minWidth else node.minHeight
            is DockNode.Tabs -> if (horizontal) node.minWidth else node.minHeight
            is DockNode.Split -> {
                val sameAxis = (node.axis == DockAxis.HORIZONTAL) == horizontal
                if (sameAxis) {
                    minExtent(node.first, horizontal) + minExtent(node.second, horizontal)
                } else {
                    maxOf(minExtent(node.first, horizontal), minExtent(node.second, horizontal))
                }
            }
        }

    public companion object {
        public const val DEFAULT_SPLITTER_THICKNESS: Float = 5f
        public const val MIN_RATIO: Float = 0.02f
        public const val MAX_RATIO: Float = 0.98f

        /**
         * Parses [serialize] output back into a layout. Unknown panel ids
         * are kept as generic leaves (forward compatibility), duplicate ids
         * and malformed input are rejected with [IllegalArgumentException].
         */
        public fun parse(text: String): GuiDockLayout {
            val parser = DockTextParser(text.trim())
            val root = parser.parseNode()
            parser.expectEnd()
            return GuiDockLayout(root)
        }
    }
}

/** Leaf for [panel] carrying the panel catalogue's minimum sizes. */
public fun panelLeaf(panel: EditorPanel): DockNode.Leaf = DockNode.Leaf(panel.id, minWidth = panel.minWidth, minHeight = panel.minHeight)

/**
 * Default workspace: hierarchy left, viewport centre, inspector right, and a
 * bottom tab group with console / timeline / material graph. Project and
 * profiler start hidden and can be shown from the View menu.
 */
public fun defaultDockTree(): DockNode {
    val centre =
        DockNode.Split(
            axis = DockAxis.HORIZONTAL,
            ratio = 0.72f,
            first = panelLeaf(EditorPanel.Viewport),
            second = panelLeaf(EditorPanel.Inspector),
        )
    val top =
        DockNode.Split(
            axis = DockAxis.HORIZONTAL,
            ratio = 0.17f,
            first = panelLeaf(EditorPanel.Hierarchy),
            second = centre,
        )
    val bottom =
        DockNode.Tabs(
            panelIdsList =
                listOf(
                    EditorPanel.Console.id,
                    EditorPanel.Timeline.id,
                    EditorPanel.Material.id,
                    EditorPanel.VisualScript.id,
                    EditorPanel.History.id,
                ),
            activeIndex = 0,
            minWidth = EditorPanel.Console.minWidth,
            minHeight = EditorPanel.Console.minHeight,
        )
    return DockNode.Split(
        axis = DockAxis.VERTICAL,
        ratio = 0.76f,
        first = top,
        second = bottom,
    )
}

private fun formatRatio(ratio: Float): String {
    // Deterministic, locale-independent ratio formatting with 4 decimals.
    val scaled = (ratio * 10000f).toInt()
    val whole = scaled / 10000
    val fraction = (scaled % 10000).toString().padStart(4, '0')
    return "$whole.$fraction"
}

/** Recursive-descent parser for [GuiDockLayout.serialize] output. */
private class DockTextParser(
    private val text: String,
) {
    private var pos: Int = 0

    fun parseNode(): DockNode {
        skipSpaces()
        if (pos >= text.length) fail("unexpected end of layout")
        return when (val ch = text[pos]) {
            'H', 'V' -> parseSplit(if (ch == 'H') DockAxis.HORIZONTAL else DockAxis.VERTICAL)
            'T' -> parseTabs()
            else -> parseLeaf()
        }
    }

    private fun parseSplit(axis: DockAxis): DockNode {
        pos++ // axis letter
        expect('(')
        val ratio = parseRatio()
        expect(',')
        val first = parseNode()
        expect(',')
        val second = parseNode()
        expect(')')
        return DockNode.Split(axis, ratio, first, second)
    }

    private fun parseTabs(): DockNode {
        pos++ // 'T'
        expect('(')
        val ids = mutableListOf<String>()
        var active = 0
        while (true) {
            val id = parseId()
            if (pos < text.length && text[pos] == '*') {
                active = ids.size
                pos++
            }
            ids.add(id)
            skipSpaces()
            if (pos < text.length && text[pos] == ',') {
                pos++
            } else {
                break
            }
        }
        expect(')')
        val first = EditorPanel.byId(ids.first())
        return DockNode.Tabs(
            panelIdsList = ids,
            activeIndex = active,
            minWidth = first?.minWidth ?: 160f,
            minHeight = first?.minHeight ?: 100f,
        )
    }

    private fun parseLeaf(): DockNode {
        val id = parseId()
        val panel = EditorPanel.byId(id)
        return if (panel != null) {
            panelLeaf(panel)
        } else {
            DockNode.Leaf(id)
        }
    }

    private fun parseId(): String {
        skipSpaces()
        val start = pos
        while (pos < text.length && (text[pos].isLetterOrDigit() || text[pos] == '-' || text[pos] == '_')) {
            pos++
        }
        if (pos == start) fail("expected panel id at $pos")
        return text.substring(start, pos)
    }

    private fun parseRatio(): Float {
        skipSpaces()
        val start = pos
        while (pos < text.length && (text[pos].isDigit() || text[pos] == '.')) {
            pos++
        }
        val raw = text.substring(start, pos)
        return raw.toFloatOrNull() ?: fail("expected ratio at $start")
    }

    private fun expect(ch: Char) {
        skipSpaces()
        if (pos >= text.length || text[pos] != ch) fail("expected '$ch' at $pos")
        pos++
    }

    fun expectEnd() {
        skipSpaces()
        if (pos != text.length) fail("trailing characters at $pos")
    }

    private fun skipSpaces() {
        while (pos < text.length && text[pos] == ' ') pos++
    }

    private fun fail(message: String): Nothing = throw IllegalArgumentException("invalid dock layout '$text': $message")
}
