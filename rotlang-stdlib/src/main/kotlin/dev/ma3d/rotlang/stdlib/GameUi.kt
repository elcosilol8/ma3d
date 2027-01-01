package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.RotError
import dev.ma3d.rotlang.RotOutcome
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import dev.ma3d.rotlang.rotErr
import dev.ma3d.rotlang.rotOk
import kotlin.math.max
import kotlin.math.min

/*
 * Game UI for Rotlang (wave 5): a retained widget tree with a real
 * layout solver, focus navigation, pointer/keyboard dispatch and an
 * accessibility tree — declared from Rotlang with a DSL-shaped host API,
 * rendered into the same draw list as the rest of the game.
 *
 * Why retained: menus, HUDs, inventories and settings screens need
 * identity across frames (focus, hover, scroll position, text editing),
 * which an immediate-mode redraw-every-frame API makes painful. The
 * script builds the tree once (scene enter), mutates properties as game
 * state changes, and the host lays it out, routes input, tracks focus
 * and emits draw commands. Headless tests assert on layout rectangles,
 * focus order, dispatched events and the a11y tree without a GPU.
 *
 * Layout is a deterministic flexbox subset: row/column containers with
 * gap, padding, alignment, justification, fixed/flex/grow children,
 * min/max sizes, absolute stacking and a grid. Text measurement uses a
 * fixed advance model (documented, monospace-like) so layout is
 * identical on every platform; the real renderer may substitute font
 * metrics through [GameUi.textMeasurer].
 */

/** Widget kinds the tree understands. */
public enum class UiKind {
    BOX,
    ROW,
    COLUMN,
    STACK,
    GRID,
    TEXT,
    BUTTON,
    TOGGLE,
    SLIDER,
    TEXT_INPUT,
    IMAGE,
    SPACER,
    SCROLL,
    PROGRESS,
    ;

    public val isContainer: Boolean
        get() = this in setOf(BOX, ROW, COLUMN, STACK, GRID, SCROLL)

    public val isFocusableByDefault: Boolean
        get() = this in setOf(BUTTON, TOGGLE, SLIDER, TEXT_INPUT)

    public companion object {
        /** Parses "row"/"textInput"/"progress"...; null if unknown. */
        public fun parse(name: String): UiKind? =
            when (name.lowercase().replace("_", "").replace("-", "")) {
                "box", "panel" -> BOX
                "row" -> ROW
                "column", "col" -> COLUMN
                "stack", "overlay" -> STACK
                "grid" -> GRID
                "text", "label" -> TEXT
                "button" -> BUTTON
                "toggle", "checkbox", "switch" -> TOGGLE
                "slider" -> SLIDER
                "textinput", "input", "textfield" -> TEXT_INPUT
                "image", "sprite" -> IMAGE
                "spacer" -> SPACER
                "scroll", "scrollview" -> SCROLL
                "progress", "progressbar", "bar" -> PROGRESS
                else -> null
            }
    }
}

/** Cross-axis alignment inside row/column containers. */
public enum class UiAlign {
    START,
    CENTER,
    END,
    STRETCH,
    ;

    public companion object {
        public fun parse(name: String): UiAlign? =
            when (name.lowercase()) {
                "start", "top", "left" -> START
                "center", "middle" -> CENTER
                "end", "bottom", "right" -> END
                "stretch", "fill" -> STRETCH
                else -> null
            }
    }
}

/** Main-axis distribution inside row/column containers. */
public enum class UiJustify {
    START,
    CENTER,
    END,
    SPACE_BETWEEN,
    SPACE_AROUND,
    ;

    public companion object {
        public fun parse(name: String): UiJustify? =
            when (name.lowercase().replace("_", "").replace("-", "")) {
                "start" -> START
                "center" -> CENTER
                "end" -> END
                "spacebetween", "between" -> SPACE_BETWEEN
                "spacearound", "around" -> SPACE_AROUND
                else -> null
            }
    }
}

/** Accessibility role announced for a widget. */
public enum class UiRole {
    NONE,
    TEXT,
    BUTTON,
    CHECKBOX,
    SLIDER,
    TEXT_FIELD,
    IMAGE,
    PROGRESS,
    GROUP,
    LIST,
    ;

    public companion object {
        /** Default role for a widget kind. */
        public fun forKind(kind: UiKind): UiRole =
            when (kind) {
                UiKind.TEXT -> TEXT
                UiKind.BUTTON -> BUTTON
                UiKind.TOGGLE -> CHECKBOX
                UiKind.SLIDER -> SLIDER
                UiKind.TEXT_INPUT -> TEXT_FIELD
                UiKind.IMAGE -> IMAGE
                UiKind.PROGRESS -> PROGRESS
                UiKind.GRID, UiKind.SCROLL -> LIST
                else -> GROUP
            }

        public fun parse(name: String): UiRole? = entries.firstOrNull { it.name.equals(name.replace("-", "_"), ignoreCase = true) }
    }
}

/** Edge insets (padding/margin), CSS order. */
public data class UiInsets(
    public val left: Double = 0.0,
    public val top: Double = 0.0,
    public val right: Double = 0.0,
    public val bottom: Double = 0.0,
) {
    public val horizontal: Double
        get() = left + right
    public val vertical: Double
        get() = top + bottom

    public companion object {
        public val ZERO: UiInsets = UiInsets()

        public fun all(value: Double): UiInsets = UiInsets(value, value, value, value)

        public fun symmetric(
            horizontal: Double,
            vertical: Double,
        ): UiInsets = UiInsets(horizontal, vertical, horizontal, vertical)
    }
}

/** A laid-out rectangle in UI space (pixels, y down). */
public data class UiRect(
    public val x: Double,
    public val y: Double,
    public val width: Double,
    public val height: Double,
) {
    public val right: Double
        get() = x + width
    public val bottom: Double
        get() = y + height
    public val centerX: Double
        get() = x + width / 2.0
    public val centerY: Double
        get() = y + height / 2.0

    public fun contains(
        px: Double,
        py: Double,
    ): Boolean = px >= x && px < right && py >= y && py < bottom

    public fun inset(insets: UiInsets): UiRect =
        UiRect(
            x + insets.left,
            y + insets.top,
            max(0.0, width - insets.horizontal),
            max(0.0, height - insets.vertical),
        )

    public fun intersects(other: UiRect): Boolean = x < other.right && right > other.x && y < other.bottom && bottom > other.y
}

/**
 * Style of a widget. Every field is optional; resolution cascades
 * widget style -> theme entry for the kind -> built-in defaults, so a
 * game themes its whole UI by setting a handful of theme values.
 */
public data class UiStyle(
    public val background: String = "",
    public val foreground: String = "",
    public val borderColor: String = "",
    public val borderWidth: Double = 0.0,
    public val cornerRadius: Double = 0.0,
    public val fontSize: Double = 0.0,
    public val opacity: Double = 1.0,
)

/** A named theme: per-kind styles plus global defaults. */
public data class UiTheme(
    public val name: String = "default",
    public val background: String = "#1a1a26",
    public val surface: String = "#26263a",
    public val foreground: String = "#f2f2f8",
    public val accent: String = "#5aff8a",
    public val muted: String = "#8a8aa3",
    public val danger: String = "#ff5a6e",
    public val fontSize: Double = 16.0,
    public val cornerRadius: Double = 6.0,
    public val kindStyles: Map<UiKind, UiStyle> = emptyMap(),
)

/**
 * One widget. Scripts create these through host functions; Kotlin code
 * (Studio, tests) can build trees directly. [id] is unique per tree and
 * stable across frames — it is how events, focus and a11y refer to it.
 */
public data class UiNode(
    public val id: String,
    public val kind: UiKind,
    public val text: String = "",
    public val children: List<UiNode> = emptyList(),
    /** Fixed size; 0 means "size to content / flex". */
    public val width: Double = 0.0,
    public val height: Double = 0.0,
    public val minWidth: Double = 0.0,
    public val minHeight: Double = 0.0,
    public val maxWidth: Double = 0.0,
    public val maxHeight: Double = 0.0,
    /** Flex grow factor along the parent's main axis; 0 = fixed. */
    public val grow: Double = 0.0,
    public val padding: UiInsets = UiInsets.ZERO,
    public val margin: UiInsets = UiInsets.ZERO,
    public val gap: Double = 0.0,
    public val align: UiAlign = UiAlign.STRETCH,
    public val justify: UiJustify = UiJustify.START,
    /** Grid columns (GRID only); 0 = single row of children. */
    public val columns: Int = 0,
    public val visible: Boolean = true,
    public val enabled: Boolean = true,
    /** null = default for the kind. */
    public val focusable: Boolean? = null,
    /** Tab order override; lower first, ties broken by tree order. */
    public val tabIndex: Int = 0,
    public val style: UiStyle = UiStyle(),
    /** Image/sprite key for IMAGE widgets. */
    public val image: String = "",
    /** Slider/progress value 0..1; toggle state in [checked]. */
    public val value: Double = 0.0,
    public val checked: Boolean = false,
    /** Accessibility label; defaults to [text]. */
    public val a11yLabel: String = "",
    public val a11yRole: UiRole? = null,
    public val a11yHint: String = "",
    /** Live-region politeness: "", "polite", "assertive". */
    public val a11yLive: String = "",
) {
    public val isFocusable: Boolean
        get() = visible && enabled && (focusable ?: kind.isFocusableByDefault)

    public val role: UiRole
        get() = a11yRole ?: UiRole.forKind(kind)

    public val label: String
        get() = a11yLabel.ifEmpty { text }

    /** Depth-first walk including this node, parents before children. */
    public fun walk(): List<UiNode> {
        val out = mutableListOf<UiNode>()

        fun visit(node: UiNode) {
            out += node
            node.children.forEach(::visit)
        }
        visit(this)
        return out
    }

    public fun find(id: String): UiNode? = walk().firstOrNull { it.id == id }

    /** Returns a copy with the node [id] replaced by [transform] applied. */
    public fun update(
        id: String,
        transform: (UiNode) -> UiNode,
    ): UiNode =
        if (this.id == id) {
            transform(this)
        } else {
            copy(children = children.map { it.update(id, transform) })
        }

    /** Returns a copy with [child] appended under [parentId]. */
    public fun append(
        parentId: String,
        child: UiNode,
    ): UiNode =
        if (id == parentId) {
            copy(children = children + child)
        } else {
            copy(children = children.map { it.append(parentId, child) })
        }

    /** Returns a copy without the subtree rooted at [id]. */
    public fun remove(id: String): UiNode = copy(children = children.filter { it.id != id }.map { it.remove(id) })
}

/** A UI event dispatched to the script (click, change, submit, focus). */
public data class UiEvent(
    public val type: String,
    public val nodeId: String,
    public val value: RotValue = RotValue.NullValue,
    public val tick: Long = 0L,
)

/** One node of the accessibility tree exposed to platform a11y. */
public data class UiA11yNode(
    public val id: String,
    public val role: UiRole,
    public val label: String,
    public val hint: String,
    public val rect: UiRect,
    public val focused: Boolean,
    public val enabled: Boolean,
    public val value: Double,
    public val checked: Boolean,
    public val live: String,
    public val children: List<UiA11yNode>,
)

/** Restorable copy of [GameUi] (tree + interaction state). */
public data class GameUiSnapshot(
    public val root: UiNode?,
    public val theme: UiTheme,
    public val focusedId: String,
    public val viewportWidth: Double,
    public val viewportHeight: Double,
)

/**
 * The UI runtime: owns the widget tree, layout, focus, hover/press
 * state, scroll offsets and the event queue. One instance per game;
 * screens are just different roots (or subtrees toggled visible).
 */
@Suppress("TooManyFunctions") // retained-tree runtime facade: layout+focus+input+a11y
public class GameUi {
    public var root: UiNode? = null
        private set
    public var theme: UiTheme = UiTheme()
        private set
    public var viewportWidth: Double = 800.0
        private set
    public var viewportHeight: Double = 600.0
        private set
    public var focusedId: String = ""
        private set
    public var hoveredId: String = ""
        private set
    public var pressedId: String = ""
        private set

    /**
     * Text measurement hook: (text, fontSize) -> (width, height).
     * Defaults to a deterministic advance model (0.6em per char).
     */
    public var textMeasurer: (String, Double) -> Pair<Double, Double> = { text, size ->
        val longest = text.lines().maxOfOrNull { it.length } ?: 0
        val lines = max(1, text.lines().size)
        (longest * size * 0.6) to (lines * size * 1.25)
    }

    private var layoutRects: Map<String, UiRect> = emptyMap()
    private var layoutDirty: Boolean = true
    private val events: MutableList<UiEvent> = mutableListOf()
    private val scrollOffsets: MutableMap<String, Double> = mutableMapOf()
    private var currentTick: Long = 0L

    /** Sets the viewport the root fills; relayouts on next read. */
    public fun setViewport(
        width: Double,
        height: Double,
    ) {
        viewportWidth = max(0.0, width)
        viewportHeight = max(0.0, height)
        layoutDirty = true
    }

    public fun setTheme(newTheme: UiTheme) {
        theme = newTheme
        layoutDirty = true
    }

    /**
     * Installs a widget tree. Duplicate ids are a typed error (they
     * would make events/focus ambiguous); the previous tree stays.
     */
    public fun setRoot(node: UiNode?): RotOutcome<Unit> {
        if (node != null) {
            val seen = mutableSetOf<String>()
            for (child in node.walk()) {
                if (child.id.isBlank()) {
                    return rotErr(RotError.invalidArgument("widget id", "must not be blank"))
                }
                if (!seen.add(child.id)) return rotErr(RotError.duplicate("widget", child.id))
            }
        }
        root = node
        layoutDirty = true
        if (focusedId.isNotEmpty() && node?.find(focusedId) == null) focusedId = ""
        return rotOk(Unit)
    }

    /** Adds [child] under [parentId]; typed errors for dupes/missing. */
    public fun addChild(
        parentId: String,
        child: UiNode,
    ): RotOutcome<Unit> {
        val current = root ?: return rotErr(RotError.notFound("widget", parentId))
        if (current.find(parentId) == null) return rotErr(RotError.notFound("widget", parentId))
        for (node in child.walk()) {
            if (current.find(node.id) != null) return rotErr(RotError.duplicate("widget", node.id))
        }
        root = current.append(parentId, child)
        layoutDirty = true
        return rotOk(Unit)
    }

    /** Removes a subtree; focus/hover inside it are cleared. */
    public fun removeNode(id: String): Boolean {
        val current = root ?: return false
        if (current.id == id) {
            root = null
            focusedId = ""
            hoveredId = ""
            pressedId = ""
            layoutDirty = true
            return true
        }
        if (current.find(id) == null) return false
        root = current.remove(id)
        if (root?.find(focusedId) == null) focusedId = ""
        if (root?.find(hoveredId) == null) hoveredId = ""
        layoutDirty = true
        return true
    }

    /** Mutates one widget by id; false when unknown. */
    public fun updateNode(
        id: String,
        transform: (UiNode) -> UiNode,
    ): Boolean {
        val current = root ?: return false
        if (current.find(id) == null) return false
        root = current.update(id, transform)
        layoutDirty = true
        return true
    }

    public fun node(id: String): UiNode? = root?.find(id)

    public fun nodeIds(): List<String> = root?.walk()?.map { it.id } ?: emptyList()

    // -- Layout ---------------------------------------------------------

    /** Lays out the tree into the viewport; returns id -> rect. */
    public fun layout(): Map<String, UiRect> {
        if (!layoutDirty) return layoutRects
        val rects = LinkedHashMap<String, UiRect>()
        root?.let { layoutNode(it, UiRect(0.0, 0.0, viewportWidth, viewportHeight), rects) }
        layoutRects = rects
        layoutDirty = false
        return layoutRects
    }

    /** Laid-out rect of one widget, or null when absent/invisible. */
    public fun rect(id: String): UiRect? = layout()[id]

    /** Intrinsic (content) size of a widget at its style font size. */
    public fun measure(node: UiNode): Pair<Double, Double> {
        val fontSize = resolveStyle(node).fontSize
        val content: Pair<Double, Double> =
            when (node.kind) {
                UiKind.TEXT, UiKind.BUTTON, UiKind.TOGGLE -> {
                    val (textWidth, textHeight) = textMeasurer(node.text, fontSize)
                    val chrome = if (node.kind == UiKind.TEXT) 0.0 else fontSize * 1.6
                    (textWidth + chrome) to max(textHeight, fontSize * 1.8)
                }
                UiKind.TEXT_INPUT -> {
                    val (textWidth, textHeight) = textMeasurer(node.text.ifEmpty { " " }, fontSize)
                    max(textWidth + fontSize, fontSize * 8) to max(textHeight, fontSize * 1.8)
                }
                UiKind.SLIDER, UiKind.PROGRESS -> (fontSize * 10) to (fontSize * 1.2)
                UiKind.IMAGE ->
                    (if (node.width > 0) node.width else fontSize * 4) to
                        (if (node.height > 0) node.height else fontSize * 4)
                UiKind.SPACER -> 0.0 to 0.0
                UiKind.ROW, UiKind.GRID -> measureFlow(node, horizontal = true)
                UiKind.COLUMN, UiKind.BOX, UiKind.SCROLL -> measureFlow(node, horizontal = false)
                UiKind.STACK -> {
                    val visible = node.children.filter { it.visible }
                    val width = visible.maxOfOrNull { measure(it).first + it.margin.horizontal } ?: 0.0
                    val height = visible.maxOfOrNull { measure(it).second + it.margin.vertical } ?: 0.0
                    width to height
                }
            }
        val width =
            clampSize(
                if (node.width > 0) node.width else content.first + node.padding.horizontal,
                node.minWidth,
                node.maxWidth,
            )
        val height =
            clampSize(
                if (node.height > 0) node.height else content.second + node.padding.vertical,
                node.minHeight,
                node.maxHeight,
            )
        return width to height
    }

    private fun measureFlow(
        node: UiNode,
        horizontal: Boolean,
    ): Pair<Double, Double> {
        val visible = node.children.filter { it.visible }
        if (visible.isEmpty()) return 0.0 to 0.0
        if (node.kind == UiKind.GRID && node.columns > 0) {
            val rows = visible.chunked(node.columns)
            val width =
                rows.maxOf { row ->
                    row.sumOf { measure(it).first + it.margin.horizontal } + node.gap * (row.size - 1)
                }
            val height =
                rows.sumOf { row -> row.maxOf { measure(it).second + it.margin.vertical } } +
                    node.gap * (rows.size - 1)
            return width to height
        }
        val main =
            visible.sumOf {
                val size = measure(it)
                if (horizontal) size.first + it.margin.horizontal else size.second + it.margin.vertical
            } + node.gap * (visible.size - 1)
        val cross =
            visible.maxOf {
                val size = measure(it)
                if (horizontal) size.second + it.margin.vertical else size.first + it.margin.horizontal
            }
        return if (horizontal) main to cross else cross to main
    }

    private fun clampSize(
        value: Double,
        minSize: Double,
        maxSize: Double,
    ): Double {
        var result = max(value, minSize)
        if (maxSize > 0) result = min(result, maxSize)
        return max(0.0, result)
    }

    private fun layoutNode(
        node: UiNode,
        rect: UiRect,
        out: MutableMap<String, UiRect>,
    ) {
        if (!node.visible) return
        out[node.id] = rect
        val inner = rect.inset(node.padding)
        when (node.kind) {
            UiKind.ROW -> layoutFlow(node, inner, horizontal = true, out = out)
            UiKind.COLUMN, UiKind.BOX, UiKind.SCROLL -> layoutFlow(node, inner, horizontal = false, out = out)
            UiKind.STACK -> {
                for (child in node.children.filter { it.visible }) {
                    val childRect = inner.inset(child.margin)
                    val (childWidth, childHeight) = measure(child)
                    val width = if (child.width > 0 || child.grow > 0) childRect.width else min(childWidth, childRect.width)
                    val height = if (child.height > 0 || child.grow > 0) childRect.height else min(childHeight, childRect.height)
                    layoutNode(child, UiRect(childRect.x, childRect.y, width, height), out)
                }
            }
            UiKind.GRID -> layoutGrid(node, inner, out)
            else -> Unit
        }
    }

    @Suppress("CyclomaticComplexMethod") // flex solver: axis/alignment/justify branches
    private fun layoutFlow(
        node: UiNode,
        inner: UiRect,
        horizontal: Boolean,
        out: MutableMap<String, UiRect>,
    ) {
        val visible = node.children.filter { it.visible }
        if (visible.isEmpty()) return
        val scroll = if (node.kind == UiKind.SCROLL) scrollOffsets[node.id] ?: 0.0 else 0.0
        val availableMain = if (horizontal) inner.width else inner.height
        val availableCross = if (horizontal) inner.height else inner.width
        val measured = visible.map { measure(it) }
        val fixedMain =
            visible.indices.sumOf { index ->
                val child = visible[index]
                if (child.grow > 0) {
                    0.0
                } else if (horizontal) {
                    measured[index].first + child.margin.horizontal
                } else {
                    measured[index].second + child.margin.vertical
                }
            } + node.gap * (visible.size - 1)
        val totalGrow = visible.sumOf { it.grow }
        val freeMain = max(0.0, availableMain - fixedMain)
        val sizes =
            visible.indices.map { index ->
                val child = visible[index]
                val mainSize =
                    if (child.grow > 0 && totalGrow > 0) {
                        val margin = if (horizontal) child.margin.horizontal else child.margin.vertical
                        max(0.0, freeMain * child.grow / totalGrow - margin)
                    } else if (horizontal) {
                        measured[index].first
                    } else {
                        measured[index].second
                    }
                val crossMeasured = if (horizontal) measured[index].second else measured[index].first
                val crossMargin = if (horizontal) child.margin.vertical else child.margin.horizontal
                val crossSize =
                    if (node.align == UiAlign.STRETCH) {
                        max(0.0, availableCross - crossMargin)
                    } else {
                        min(crossMeasured, max(0.0, availableCross - crossMargin))
                    }
                mainSize to crossSize
            }
        val usedMain =
            visible.indices.sumOf { index ->
                val child = visible[index]
                sizes[index].first + if (horizontal) child.margin.horizontal else child.margin.vertical
            } + node.gap * (visible.size - 1)
        val leftover = max(0.0, availableMain - usedMain)
        var cursor =
            when (node.justify) {
                UiJustify.START, UiJustify.SPACE_BETWEEN, UiJustify.SPACE_AROUND -> 0.0
                UiJustify.CENTER -> leftover / 2.0
                UiJustify.END -> leftover
            }
        val extraGap =
            when (node.justify) {
                UiJustify.SPACE_BETWEEN -> if (visible.size > 1) leftover / (visible.size - 1) else 0.0
                UiJustify.SPACE_AROUND -> if (visible.isNotEmpty()) leftover / visible.size else 0.0
                else -> 0.0
            }
        if (node.justify == UiJustify.SPACE_AROUND) cursor += extraGap / 2.0
        for (index in visible.indices) {
            val child = visible[index]
            val (mainSize, crossSize) = sizes[index]
            val mainMarginStart = if (horizontal) child.margin.left else child.margin.top
            val mainMarginEnd = if (horizontal) child.margin.right else child.margin.bottom
            val crossMarginStart = if (horizontal) child.margin.top else child.margin.left
            val crossMarginEnd = if (horizontal) child.margin.bottom else child.margin.right
            val crossFree = max(0.0, availableCross - crossSize - crossMarginStart - crossMarginEnd)
            val crossOffset =
                when (node.align) {
                    UiAlign.START, UiAlign.STRETCH -> 0.0
                    UiAlign.CENTER -> crossFree / 2.0
                    UiAlign.END -> crossFree
                }
            val mainPos = cursor + mainMarginStart - if (horizontal) 0.0 else scroll
            val crossPos = crossMarginStart + crossOffset
            val childRect =
                if (horizontal) {
                    UiRect(inner.x + mainPos, inner.y + crossPos, mainSize, crossSize)
                } else {
                    UiRect(inner.x + crossPos, inner.y + mainPos, crossSize, mainSize)
                }
            layoutNode(child, childRect, out)
            cursor += mainMarginStart + mainSize + mainMarginEnd + node.gap + extraGap
        }
    }

    private fun layoutGrid(
        node: UiNode,
        inner: UiRect,
        out: MutableMap<String, UiRect>,
    ) {
        val visible = node.children.filter { it.visible }
        if (visible.isEmpty()) return
        val columns = if (node.columns > 0) node.columns else visible.size
        val rows = visible.chunked(columns)
        val cellWidth = max(0.0, (inner.width - node.gap * (columns - 1)) / columns)
        val rowHeight =
            if (rows.isEmpty()) {
                0.0
            } else {
                max(0.0, (inner.height - node.gap * (rows.size - 1)) / rows.size)
            }
        for ((rowIndex, row) in rows.withIndex()) {
            for ((columnIndex, child) in row.withIndex()) {
                val cell =
                    UiRect(
                        inner.x + columnIndex * (cellWidth + node.gap),
                        inner.y + rowIndex * (rowHeight + node.gap),
                        cellWidth,
                        rowHeight,
                    ).inset(child.margin)
                layoutNode(child, cell, out)
            }
        }
    }

    // -- Focus ----------------------------------------------------------

    /** Focusable widgets in tab order (tabIndex, then tree order). */
    public fun focusOrder(): List<String> {
        val nodes = root?.walk()?.filter { it.isFocusable } ?: return emptyList()
        return nodes
            .withIndex()
            .sortedWith(compareBy({ it.value.tabIndex }, { it.index }))
            .map { it.value.id }
    }

    /** Focuses [id] when focusable; emits focus/blur events. */
    public fun focus(id: String): Boolean {
        val target = node(id) ?: return false
        if (!target.isFocusable) return false
        if (focusedId == id) return true
        if (focusedId.isNotEmpty()) events += UiEvent("blur", focusedId, tick = currentTick)
        focusedId = id
        events += UiEvent("focus", id, tick = currentTick)
        return true
    }

    public fun blur() {
        if (focusedId.isNotEmpty()) events += UiEvent("blur", focusedId, tick = currentTick)
        focusedId = ""
    }

    /** Moves focus forward/backward in tab order, wrapping around. */
    public fun focusNext(backward: Boolean = false): String {
        val order = focusOrder()
        if (order.isEmpty()) return ""
        val index = order.indexOf(focusedId)
        val next =
            when {
                index < 0 -> if (backward) order.last() else order.first()
                backward -> order[(index - 1 + order.size) % order.size]
                else -> order[(index + 1) % order.size]
            }
        focus(next)
        return next
    }

    /**
     * Spatial focus navigation (gamepad D-pad): nearest focusable widget
     * whose center lies in [direction] ("up"/"down"/"left"/"right").
     */
    public fun focusDirection(direction: String): String {
        val rects = layout()
        val current = rects[focusedId] ?: return focusNext()
        var bestId = ""
        var bestScore = Double.MAX_VALUE
        for (id in focusOrder()) {
            if (id == focusedId) continue
            val rect = rects[id] ?: continue
            val dx = rect.centerX - current.centerX
            val dy = rect.centerY - current.centerY
            val primary =
                when (direction.lowercase()) {
                    "left" -> -dx
                    "right" -> dx
                    "up" -> -dy
                    "down" -> dy
                    else -> return focusedId
                }
            if (primary <= 0.0) continue
            val secondary = if (direction.lowercase() in setOf("left", "right")) kotlin.math.abs(dy) else kotlin.math.abs(dx)
            val score = primary + secondary * 2.0
            if (score < bestScore) {
                bestScore = score
                bestId = id
            }
        }
        if (bestId.isNotEmpty()) focus(bestId)
        return focusedId
    }

    // -- Input ----------------------------------------------------------

    /** Topmost widget at a point (deepest, latest sibling wins). */
    public fun hitTest(
        x: Double,
        y: Double,
    ): String {
        val rects = layout()
        var best = ""
        var bestDepth = -1

        fun visit(
            node: UiNode,
            depth: Int,
        ) {
            if (!node.visible) return
            val rect = rects[node.id]
            if (rect != null && rect.contains(x, y) && depth >= bestDepth) {
                best = node.id
                bestDepth = depth
            }
            node.children.forEach { visit(it, depth + 1) }
        }
        root?.let { visit(it, 0) }
        return best
    }

    /**
     * Routes a pointer event. [phase] is "move", "down" or "up".
     * Clicks fire on up-over-the-same-widget; sliders set value from x;
     * focus follows presses on focusable widgets.
     */
    public fun pointer(
        x: Double,
        y: Double,
        phase: String,
        tick: Long = currentTick,
    ): List<UiEvent> {
        currentTick = tick
        val before = events.size
        val hit = hitTest(x, y)
        when (phase.lowercase()) {
            "move" -> {
                if (hit != hoveredId) {
                    if (hoveredId.isNotEmpty()) events += UiEvent("hoverExit", hoveredId, tick = tick)
                    hoveredId = hit
                    if (hit.isNotEmpty()) events += UiEvent("hoverEnter", hit, tick = tick)
                }
                if (pressedId.isNotEmpty()) dragSlider(pressedId, x, tick)
            }
            "down" -> {
                pressedId = hit
                val target = node(hit)
                if (target != null && target.isFocusable) focus(hit)
                if (target != null && target.enabled) {
                    events += UiEvent("press", hit, tick = tick)
                    dragSlider(hit, x, tick)
                }
            }
            "up" -> {
                val wasPressed = pressedId
                pressedId = ""
                if (wasPressed.isNotEmpty() && wasPressed == hit) {
                    activate(wasPressed, tick)
                }
            }
        }
        return events.drop(before)
    }

    /**
     * Routes a key to the focused widget / focus system. Handles Tab
     * (with [shift]), arrows (spatial focus or slider adjust),
     * Enter/Space activation, Backspace and character input for text
     * fields, Escape blur. Returns events generated.
     */
    public fun key(
        keyName: String,
        shift: Boolean = false,
        tick: Long = currentTick,
    ): List<UiEvent> {
        currentTick = tick
        val before = events.size
        val focused = node(focusedId)
        when (keyName.lowercase()) {
            "tab" -> focusNext(backward = shift)
            "escape" -> blur()
            "enter", "return" -> {
                if (focused != null) {
                    if (focused.kind == UiKind.TEXT_INPUT) {
                        events += UiEvent("submit", focused.id, RotValue.StringValue(focused.text), tick)
                    } else {
                        activate(focused.id, tick)
                    }
                }
            }
            "space" -> {
                if (focused != null && focused.kind != UiKind.TEXT_INPUT) activate(focused.id, tick)
                if (focused?.kind == UiKind.TEXT_INPUT) appendText(focused, " ", tick)
            }
            "backspace" -> {
                if (focused?.kind == UiKind.TEXT_INPUT && focused.text.isNotEmpty()) {
                    updateNode(focused.id) { it.copy(text = it.text.dropLast(1)) }
                    events +=
                        UiEvent(
                            "change",
                            focused.id,
                            RotValue.StringValue(focused.text.dropLast(1)),
                            tick,
                        )
                }
            }
            "left", "right", "up", "down" -> {
                if (focused?.kind == UiKind.SLIDER && keyName.lowercase() in setOf("left", "right")) {
                    val delta = if (keyName.lowercase() == "right") 0.05 else -0.05
                    setSliderValue(focused.id, focused.value + delta, tick)
                } else {
                    focusDirection(keyName.lowercase())
                }
            }
            else -> {
                if (focused?.kind == UiKind.TEXT_INPUT && keyName.length == 1) {
                    appendText(focused, keyName, tick)
                }
            }
        }
        return events.drop(before)
    }

    /** Activates a button/toggle programmatically (script/gamepad). */
    public fun activate(
        id: String,
        tick: Long = currentTick,
    ): Boolean {
        val target = node(id) ?: return false
        if (!target.enabled || !target.visible) return false
        when (target.kind) {
            UiKind.TOGGLE -> {
                val checked = !target.checked
                updateNode(id) { it.copy(checked = checked) }
                events += UiEvent("change", id, RotValue.BoolValue(checked), tick)
                events += UiEvent("click", id, RotValue.BoolValue(checked), tick)
            }
            else -> events += UiEvent("click", id, tick = tick)
        }
        return true
    }

    /** Sets a slider/progress value (clamped 0..1), emitting change. */
    public fun setSliderValue(
        id: String,
        value: Double,
        tick: Long = currentTick,
    ): Boolean {
        val target = node(id) ?: return false
        if (target.kind != UiKind.SLIDER && target.kind != UiKind.PROGRESS) return false
        val clamped = value.coerceIn(0.0, 1.0)
        updateNode(id) { it.copy(value = clamped) }
        if (target.kind == UiKind.SLIDER) {
            events += UiEvent("change", id, RotValue.FloatValue(clamped), tick)
        }
        return true
    }

    /** Scrolls a SCROLL widget by [delta] pixels (clamped at 0). */
    public fun scrollBy(
        id: String,
        delta: Double,
    ): Double {
        val target = node(id) ?: return 0.0
        if (target.kind != UiKind.SCROLL) return 0.0
        val contentHeight = measure(target).second
        val viewport = rect(id)?.height ?: viewportHeight
        val maxOffset = max(0.0, contentHeight - viewport)
        val offset = ((scrollOffsets[id] ?: 0.0) + delta).coerceIn(0.0, maxOffset)
        scrollOffsets[id] = offset
        layoutDirty = true
        return offset
    }

    public fun scrollOffset(id: String): Double = scrollOffsets[id] ?: 0.0

    /** Queued UI events since the last drain, oldest first. */
    public fun drainEvents(): List<UiEvent> {
        val drained = events.toList()
        events.clear()
        return drained
    }

    public fun pendingEventCount(): Int = events.size

    // -- Rendering & a11y ------------------------------------------------

    /** Resolves a widget's effective style through the theme cascade. */
    public fun resolveStyle(node: UiNode): UiStyle {
        val kindStyle = theme.kindStyles[node.kind] ?: UiStyle()
        val own = node.style

        fun pick(
            ownValue: String,
            kindValue: String,
            fallback: String,
        ): String = ownValue.ifEmpty { kindValue.ifEmpty { fallback } }
        val defaultBackground =
            when (node.kind) {
                UiKind.BUTTON, UiKind.TOGGLE, UiKind.TEXT_INPUT -> theme.surface
                UiKind.BOX, UiKind.ROW, UiKind.COLUMN, UiKind.STACK, UiKind.GRID, UiKind.SCROLL -> ""
                else -> ""
            }
        return UiStyle(
            background = pick(own.background, kindStyle.background, defaultBackground),
            foreground = pick(own.foreground, kindStyle.foreground, theme.foreground),
            borderColor = pick(own.borderColor, kindStyle.borderColor, ""),
            borderWidth = if (own.borderWidth > 0) own.borderWidth else kindStyle.borderWidth,
            cornerRadius =
                when {
                    own.cornerRadius > 0 -> own.cornerRadius
                    kindStyle.cornerRadius > 0 -> kindStyle.cornerRadius
                    else -> theme.cornerRadius
                },
            fontSize =
                when {
                    own.fontSize > 0 -> own.fontSize
                    kindStyle.fontSize > 0 -> kindStyle.fontSize
                    else -> theme.fontSize
                },
            opacity = own.opacity.coerceIn(0.0, 1.0),
        )
    }

    /**
     * Renders the tree into draw commands at [layer] (focus ring and
     * hover/press states included), ready for the game draw list.
     */
    public fun render(layer: Int = 20): List<DrawCommand> {
        val rects = layout()
        val commands = mutableListOf<DrawCommand>()

        fun visit(node: UiNode) {
            if (!node.visible) return
            val rect = rects[node.id] ?: return
            renderNode(node, rect, layer, commands)
            node.children.forEach(::visit)
        }
        root?.let(::visit)
        return commands
    }

    private fun renderNode(
        node: UiNode,
        rect: UiRect,
        layer: Int,
        commands: MutableList<DrawCommand>,
    ) {
        val style = resolveStyle(node)
        if (style.background.isNotEmpty()) {
            commands += DrawCommand.Rect(rect.x, rect.y, rect.width, rect.height, style.background, layer)
        }
        if (node.id == hoveredId && node.enabled) {
            commands += DrawCommand.Rect(rect.x, rect.y, rect.width, rect.height, "#ffffff22", layer + 1)
        }
        if (node.id == pressedId && node.enabled) {
            commands += DrawCommand.Rect(rect.x, rect.y, rect.width, rect.height, "#00000033", layer + 1)
        }
        when (node.kind) {
            UiKind.TEXT, UiKind.BUTTON -> {
                if (node.text.isNotEmpty()) {
                    val textWidth = textMeasurer(node.text, style.fontSize).first
                    val textX = if (node.kind == UiKind.BUTTON) rect.centerX - textWidth / 2.0 else rect.x
                    commands +=
                        DrawCommand.Text(
                            textX,
                            rect.centerY - style.fontSize / 2.0,
                            node.text,
                            style.fontSize,
                            if (node.enabled) style.foreground else theme.muted,
                            layer + 2,
                        )
                }
            }
            UiKind.TOGGLE -> {
                val box = min(rect.height, style.fontSize * 1.4)
                commands +=
                    DrawCommand.Rect(
                        rect.x,
                        rect.centerY - box / 2.0,
                        box,
                        box,
                        if (node.checked) theme.accent else theme.surface,
                        layer + 2,
                    )
                if (node.text.isNotEmpty()) {
                    commands +=
                        DrawCommand.Text(
                            rect.x + box + 8.0,
                            rect.centerY - style.fontSize / 2.0,
                            node.text,
                            style.fontSize,
                            style.foreground,
                            layer + 2,
                        )
                }
            }
            UiKind.SLIDER, UiKind.PROGRESS -> {
                commands +=
                    DrawCommand.Bar(
                        rect.x,
                        rect.centerY - 4.0,
                        rect.width,
                        8.0,
                        node.value.coerceIn(0.0, 1.0),
                        theme.accent,
                        theme.surface,
                        layer + 2,
                    )
            }
            UiKind.TEXT_INPUT -> {
                val shown = if (node.id == focusedId) node.text + "|" else node.text
                commands +=
                    DrawCommand.Text(
                        rect.x + 8.0,
                        rect.centerY - style.fontSize / 2.0,
                        shown,
                        style.fontSize,
                        style.foreground,
                        layer + 2,
                    )
            }
            UiKind.IMAGE -> {
                if (node.image.isNotEmpty()) {
                    commands +=
                        DrawCommand.Sprite(node.image, rect.centerX, rect.centerY, rect.width, rect.height, false, layer + 2)
                }
            }
            else -> Unit
        }
        if (node.id == focusedId) {
            commands += DrawCommand.Rect(rect.x, rect.y, rect.width, 2.0, theme.accent, layer + 3)
            commands += DrawCommand.Rect(rect.x, rect.bottom - 2.0, rect.width, 2.0, theme.accent, layer + 3)
            commands += DrawCommand.Rect(rect.x, rect.y, 2.0, rect.height, theme.accent, layer + 3)
            commands += DrawCommand.Rect(rect.right - 2.0, rect.y, 2.0, rect.height, theme.accent, layer + 3)
        }
    }

    /** Accessibility tree mirroring the widget tree and layout. */
    public fun a11yTree(): UiA11yNode? {
        val rects = layout()

        fun build(node: UiNode): UiA11yNode =
            UiA11yNode(
                id = node.id,
                role = node.role,
                label = node.label,
                hint = node.a11yHint,
                rect = rects[node.id] ?: UiRect(0.0, 0.0, 0.0, 0.0),
                focused = node.id == focusedId,
                enabled = node.enabled,
                value = node.value,
                checked = node.checked,
                live = node.a11yLive,
                children = node.children.filter { it.visible }.map(::build),
            )
        return root?.let(::build)
    }

    /** Flat a11y announcements for live regions with text. */
    public fun liveAnnouncements(): List<Pair<String, String>> =
        root
            ?.walk()
            ?.filter { it.visible && it.a11yLive.isNotEmpty() && it.label.isNotEmpty() }
            ?.map { it.a11yLive to it.label }
            ?: emptyList()

    // -- Lifecycle ------------------------------------------------------

    public fun snapshot(): GameUiSnapshot = GameUiSnapshot(root, theme, focusedId, viewportWidth, viewportHeight)

    public fun restore(snapshot: GameUiSnapshot) {
        root = snapshot.root
        theme = snapshot.theme
        focusedId = snapshot.focusedId
        viewportWidth = snapshot.viewportWidth
        viewportHeight = snapshot.viewportHeight
        hoveredId = ""
        pressedId = ""
        events.clear()
        scrollOffsets.clear()
        layoutDirty = true
    }

    public fun reset() {
        root = null
        theme = UiTheme()
        focusedId = ""
        hoveredId = ""
        pressedId = ""
        events.clear()
        scrollOffsets.clear()
        layoutRects = emptyMap()
        layoutDirty = true
        currentTick = 0L
    }

    /** Canonical summary folded into `RotGameHost.stateHash`. */
    public fun hashSummary(): String =
        buildString {
            append("ui:").append(focusedId)
            for (node in root?.walk() ?: emptyList()) {
                append(";w").append(node.id).append(',').append(node.kind)
                append(',').append(node.text).append(',').append(node.visible)
                append(',').append(node.value.toRawBits().toString(16))
                append(',').append(node.checked)
            }
        }

    private fun dragSlider(
        id: String,
        x: Double,
        tick: Long,
    ) {
        val target = node(id) ?: return
        if (target.kind != UiKind.SLIDER || !target.enabled) return
        val rect = rect(id) ?: return
        if (rect.width <= 0.0) return
        setSliderValue(id, (x - rect.x) / rect.width, tick)
    }

    private fun appendText(
        node: UiNode,
        text: String,
        tick: Long,
    ) {
        val updated = node.text + text
        updateNode(node.id) { it.copy(text = updated) }
        events += UiEvent("change", node.id, RotValue.StringValue(updated), tick)
    }

    /** Value map of a widget for script reads (kind/text/value/state). */
    public fun nodeValue(id: String): RotValue? {
        val node = node(id) ?: return null
        val rect = rect(id)
        return RotValue.MapValue(
            linkedMapOf(
                "id" to RotValue.StringValue(node.id),
                "kind" to RotValue.StringValue(node.kind.name.lowercase()),
                "text" to RotValue.StringValue(node.text),
                "value" to RotValue.FloatValue(node.value),
                "checked" to RotValue.BoolValue(node.checked),
                "visible" to RotValue.BoolValue(node.visible),
                "enabled" to RotValue.BoolValue(node.enabled),
                "focused" to RotValue.BoolValue(node.id == focusedId),
                "x" to RotValue.FloatValue(rect?.x ?: 0.0),
                "y" to RotValue.FloatValue(rect?.y ?: 0.0),
                "width" to RotValue.FloatValue(rect?.width ?: 0.0),
                "height" to RotValue.FloatValue(rect?.height ?: 0.0),
                "label" to RotValue.StringValue(node.label),
                "role" to RotValue.StringValue(node.role.name.lowercase()),
            ),
        )
    }

    /** Deep-copied tree value for scripts/tooling. */
    public fun treeValue(): RotValue {
        fun encode(node: UiNode): RotValue =
            RotValue.MapValue(
                linkedMapOf(
                    "id" to RotValue.StringValue(node.id),
                    "kind" to RotValue.StringValue(node.kind.name.lowercase()),
                    "text" to RotValue.StringValue(node.text),
                    "children" to RotValue.ListValue(node.children.map(::encode)),
                ),
            )
        return root?.let(::encode) ?: RotValue.NullValue
    }

    public companion object {
        /** Deterministic default text advance, in em per character. */
        public const val CHAR_ADVANCE_EM: Double = 0.6

        /** Builds a node from a script map (the UI DSL encoding). */
        public fun nodeFromValue(value: RotValue): RotOutcome<UiNode> {
            val entries =
                (value as? RotValue.MapValue)?.entries
                    ?: return rotErr(RotError.typeMismatch("Map", value.typeName, "ui node"))
            val id = (entries["id"] as? RotValue.StringValue)?.value ?: ""
            val kindName = (entries["kind"] as? RotValue.StringValue)?.value ?: "box"
            val kind =
                UiKind.parse(kindName)
                    ?: return rotErr(RotError.invalidArgument("widget kind", "unknown kind '$kindName'"))
            if (id.isBlank()) return rotErr(RotError.invalidArgument("widget id", "must not be blank"))

            fun text(key: String): String = (entries[key] as? RotValue.StringValue)?.value ?: ""

            fun number(key: String): Double = entries[key]?.let { RotValues.asDouble(it) } ?: 0.0

            fun bool(
                key: String,
                fallback: Boolean,
            ): Boolean = (entries[key] as? RotValue.BoolValue)?.value ?: fallback
            val children = mutableListOf<UiNode>()
            val childValues = (entries["children"] as? RotValue.ListValue)?.values ?: emptyList()
            for (childValue in childValues) {
                when (val child = nodeFromValue(childValue)) {
                    is dev.ma3d.rotlang.RotResult.Ok -> children += child.value
                    is dev.ma3d.rotlang.RotResult.Err -> return rotErr(child.error)
                }
            }
            val paddingValue = number("padding")
            return rotOk(
                UiNode(
                    id = id,
                    kind = kind,
                    text = text("text"),
                    children = children,
                    width = number("width"),
                    height = number("height"),
                    minWidth = number("minWidth"),
                    minHeight = number("minHeight"),
                    maxWidth = number("maxWidth"),
                    maxHeight = number("maxHeight"),
                    grow = number("grow"),
                    padding = UiInsets.all(paddingValue),
                    gap = number("gap"),
                    align = UiAlign.parse(text("align")) ?: UiAlign.STRETCH,
                    justify = UiJustify.parse(text("justify")) ?: UiJustify.START,
                    columns = number("columns").toInt(),
                    visible = bool("visible", true),
                    enabled = bool("enabled", true),
                    tabIndex = number("tabIndex").toInt(),
                    image = text("image"),
                    value = number("value"),
                    checked = bool("checked", false),
                    a11yLabel = text("label"),
                    a11yHint = text("hint"),
                    a11yLive = text("live"),
                    style =
                        UiStyle(
                            background = text("background"),
                            foreground = text("foreground"),
                            fontSize = number("fontSize"),
                        ),
                ),
            )
        }
    }
}
