package dev.ma3d.editor

import dev.ma3d.math.Vec3
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import kotlin.math.max
import kotlin.math.min

/**
 * Headless editor GUI model: docking layout tree, panel registry, a
 * reflection-driven property inspector, transactional undo and global search.
 * Nothing here touches a windowing toolkit; a frontend renders [DockRect]s and
 * [ReflectedProperty] rows and forwards edits back, so every behaviour below
 * is unit-testable and deterministic.
 */
public data class DockRect(
    public val x: Float,
    public val y: Float,
    public val width: Float,
    public val height: Float,
) {
    init {
        require(width >= 0f && height >= 0f) { "dock rect size must be >= 0" }
        require(x.isFinite() && y.isFinite() && width.isFinite() && height.isFinite()) { "dock rect must be finite" }
    }

    public val right: Float get() = x + width
    public val bottom: Float get() = y + height
    public val area: Float get() = width * height

    public fun contains(
        px: Float,
        py: Float,
    ): Boolean = px >= x && px < right && py >= y && py < bottom

    public fun inset(amount: Float): DockRect {
        val a = amount.coerceIn(0f, min(width, height) / 2f)
        return DockRect(x + a, y + a, width - 2f * a, height - 2f * a)
    }

    public fun overlaps(other: DockRect): Boolean = x < other.right && other.x < right && y < other.bottom && other.y < bottom
}

public enum class DockAxis { HORIZONTAL, VERTICAL }

public enum class DockSide { LEFT, RIGHT, TOP, BOTTOM, CENTER }

/** Immutable docking tree. [Leaf] hosts one panel, [Tabs] several, [Split] two children. */
public sealed interface DockNode {
    public fun panelIds(): List<String>

    public data class Leaf(
        public val panelId: String,
        public val minWidth: Float = 120f,
        public val minHeight: Float = 80f,
    ) : DockNode {
        init {
            require(panelId.isNotBlank()) { "panelId must not be blank" }
            require(minWidth >= 0f && minHeight >= 0f) { "minimum sizes must be >= 0" }
        }

        override fun panelIds(): List<String> = listOf(panelId)
    }

    public data class Tabs(
        public val panelIdsList: List<String>,
        public val activeIndex: Int = 0,
        public val minWidth: Float = 160f,
        public val minHeight: Float = 100f,
    ) : DockNode {
        init {
            require(panelIdsList.isNotEmpty()) { "tabs need at least one panel" }
            require(panelIdsList.distinct().size == panelIdsList.size) { "duplicate panel in tabs" }
            require(activeIndex in panelIdsList.indices) { "activeIndex out of range" }
        }

        public val activePanel: String get() = panelIdsList[activeIndex]

        override fun panelIds(): List<String> = panelIdsList
    }

    public data class Split(
        public val axis: DockAxis,
        public val ratio: Float,
        public val first: DockNode,
        public val second: DockNode,
    ) : DockNode {
        init {
            require(ratio in 0.02f..0.98f) { "split ratio must be in 0.02..0.98, was $ratio" }
        }

        override fun panelIds(): List<String> = first.panelIds() + second.panelIds()
    }
}

/**
 * A docking layout with structural edits and a rectangle solver. The solver
 * honours leaf minimum sizes when the window is large enough and degrades
 * proportionally (never negative, never overlapping) when it is not.
 */
public class DockLayout(
    initialRoot: DockNode,
) {
    public var root: DockNode = initialRoot
        private set

    init {
        val ids = initialRoot.panelIds()
        require(ids.distinct().size == ids.size) { "duplicate panels in layout: $ids" }
    }

    public fun panelIds(): List<String> = root.panelIds()

    public fun contains(panelId: String): Boolean = panelId in root.panelIds()

    /** Solves panel rectangles for a window of [width] x [height] at the origin. */
    public fun solve(
        width: Float,
        height: Float,
    ): Map<String, DockRect> {
        require(width > 0f && height > 0f) { "window size must be positive" }
        val out = LinkedHashMap<String, DockRect>()
        solveNode(root, DockRect(0f, 0f, width, height), out)
        return out
    }

    private fun solveNode(
        node: DockNode,
        rect: DockRect,
        out: MutableMap<String, DockRect>,
    ) {
        when (node) {
            is DockNode.Leaf -> out[node.panelId] = rect
            is DockNode.Tabs -> for (id in node.panelIdsList) out[id] = rect
            is DockNode.Split -> {
                val horizontal = node.axis == DockAxis.HORIZONTAL
                val total = if (horizontal) rect.width else rect.height
                val minFirst = minExtent(node.first, horizontal)
                val minSecond = minExtent(node.second, horizontal)
                var firstExtent = total * node.ratio
                if (minFirst + minSecond <= total) {
                    firstExtent = firstExtent.coerceIn(minFirst, total - minSecond)
                } else {
                    // Not enough room for both minima: share proportionally to them.
                    val sum = minFirst + minSecond
                    firstExtent = if (sum > 0f) total * (minFirst / sum) else total * node.ratio
                }
                firstExtent = firstExtent.coerceIn(0f, total)
                val secondExtent = total - firstExtent
                if (horizontal) {
                    solveNode(node.first, DockRect(rect.x, rect.y, firstExtent, rect.height), out)
                    solveNode(node.second, DockRect(rect.x + firstExtent, rect.y, secondExtent, rect.height), out)
                } else {
                    solveNode(node.first, DockRect(rect.x, rect.y, rect.width, firstExtent), out)
                    solveNode(node.second, DockRect(rect.x, rect.y + firstExtent, rect.width, secondExtent), out)
                }
            }
        }
    }

    private fun minExtent(
        node: DockNode,
        horizontal: Boolean,
    ): Float =
        when (node) {
            is DockNode.Leaf -> if (horizontal) node.minWidth else node.minHeight
            is DockNode.Tabs -> if (horizontal) node.minWidth else node.minHeight
            is DockNode.Split -> {
                val splitHorizontal = node.axis == DockAxis.HORIZONTAL
                if (splitHorizontal == horizontal) {
                    minExtent(node.first, horizontal) + minExtent(node.second, horizontal)
                } else {
                    max(minExtent(node.first, horizontal), minExtent(node.second, horizontal))
                }
            }
        }

    /** Docks [newPanelId] beside [targetPanelId] (or as a tab for [DockSide.CENTER]). */
    public fun dock(
        targetPanelId: String,
        newPanelId: String,
        side: DockSide,
        ratio: Float = 0.3f,
    ) {
        require(!contains(newPanelId)) { "panel already docked: $newPanelId" }
        require(contains(targetPanelId)) { "target panel not docked: $targetPanelId" }
        root = dockInto(root, targetPanelId, newPanelId, side, ratio)
    }

    private fun dockInto(
        node: DockNode,
        target: String,
        newPanel: String,
        side: DockSide,
        ratio: Float,
    ): DockNode =
        when (node) {
            is DockNode.Leaf ->
                if (node.panelId != target) {
                    node
                } else if (side == DockSide.CENTER) {
                    DockNode.Tabs(listOf(node.panelId, newPanel), activeIndex = 1, minWidth = node.minWidth, minHeight = node.minHeight)
                } else {
                    splitAround(node, DockNode.Leaf(newPanel), side, ratio)
                }
            is DockNode.Tabs ->
                if (target !in node.panelIdsList) {
                    node
                } else if (side == DockSide.CENTER) {
                    node.copy(panelIdsList = node.panelIdsList + newPanel, activeIndex = node.panelIdsList.size)
                } else {
                    splitAround(node, DockNode.Leaf(newPanel), side, ratio)
                }
            is DockNode.Split ->
                if (target in node.first.panelIds()) {
                    node.copy(first = dockInto(node.first, target, newPanel, side, ratio))
                } else {
                    node.copy(second = dockInto(node.second, target, newPanel, side, ratio))
                }
        }

    private fun splitAround(
        existing: DockNode,
        added: DockNode,
        side: DockSide,
        ratio: Float,
    ): DockNode =
        when (side) {
            DockSide.LEFT -> DockNode.Split(DockAxis.HORIZONTAL, ratio, added, existing)
            DockSide.RIGHT -> DockNode.Split(DockAxis.HORIZONTAL, 1f - ratio, existing, added)
            DockSide.TOP -> DockNode.Split(DockAxis.VERTICAL, ratio, added, existing)
            DockSide.BOTTOM -> DockNode.Split(DockAxis.VERTICAL, 1f - ratio, existing, added)
            DockSide.CENTER -> existing
        }

    /** Removes a panel, collapsing splits/tabs. Returns false if absent or it was the last panel. */
    public fun remove(panelId: String): Boolean {
        if (!contains(panelId) || panelIds().size == 1) return false
        root = removeFrom(root, panelId) ?: return false
        return true
    }

    private fun removeFrom(
        node: DockNode,
        panelId: String,
    ): DockNode? =
        when (node) {
            is DockNode.Leaf -> if (node.panelId == panelId) null else node
            is DockNode.Tabs -> {
                if (panelId !in node.panelIdsList) {
                    node
                } else {
                    val rest = node.panelIdsList - panelId
                    when {
                        rest.isEmpty() -> null
                        rest.size == 1 -> DockNode.Leaf(rest[0], node.minWidth, node.minHeight)
                        else -> node.copy(panelIdsList = rest, activeIndex = min(node.activeIndex, rest.lastIndex))
                    }
                }
            }
            is DockNode.Split -> {
                val first = removeFrom(node.first, panelId)
                val second = removeFrom(node.second, panelId)
                when {
                    first == null -> second
                    second == null -> first
                    else -> node.copy(first = first, second = second)
                }
            }
        }

    public fun setActiveTab(panelId: String): Boolean {
        var changed = false

        fun visit(node: DockNode): DockNode =
            when (node) {
                is DockNode.Tabs ->
                    if (panelId in node.panelIdsList) {
                        changed = true
                        node.copy(activeIndex = node.panelIdsList.indexOf(panelId))
                    } else {
                        node
                    }
                is DockNode.Split -> node.copy(first = visit(node.first), second = visit(node.second))
                is DockNode.Leaf -> node
            }
        root = visit(root)
        return changed
    }

    public fun activePanelInTabs(): List<String> {
        val out = mutableListOf<String>()

        fun visit(node: DockNode) {
            when (node) {
                is DockNode.Tabs -> out.add(node.activePanel)
                is DockNode.Split -> {
                    visit(node.first)
                    visit(node.second)
                }
                is DockNode.Leaf -> Unit
            }
        }
        visit(root)
        return out
    }

    /** Sets the ratio of the [splitIndex]-th split in pre-order; used by splitter dragging. */
    public fun setSplitRatio(
        splitIndex: Int,
        ratio: Float,
    ): Boolean {
        var counter = -1
        var changed = false

        fun visit(node: DockNode): DockNode =
            when (node) {
                is DockNode.Split -> {
                    counter++
                    if (counter == splitIndex) {
                        changed = true
                        node.copy(ratio = ratio.coerceIn(0.02f, 0.98f))
                    } else {
                        node.copy(first = visit(node.first), second = visit(node.second))
                    }
                }
                else -> node
            }
        root = visit(root)
        return changed
    }

    public fun splitCount(): Int {
        fun count(node: DockNode): Int =
            when (node) {
                is DockNode.Split -> 1 + count(node.first) + count(node.second)
                else -> 0
            }
        return count(root)
    }

    /** Compact text form, e.g. `H0.30(L:scene,S:V0.70(L:viewport,T:inspector,console@1))`. */
    public fun serialize(): String {
        fun write(node: DockNode): String =
            when (node) {
                is DockNode.Leaf -> "L:${node.panelId}"
                is DockNode.Tabs -> "T:" + node.panelIdsList.joinToString(",") + "@" + node.activeIndex
                is DockNode.Split -> {
                    val axis = if (node.axis == DockAxis.HORIZONTAL) "H" else "V"
                    "$axis${"%.4f".format(node.ratio)}(${write(node.first)},${write(node.second)})"
                }
            }
        return write(root)
    }

    public companion object {
        public fun deserialize(text: String): DockLayout {
            val parser = DockParser(text.trim())
            val node = parser.parseNode()
            parser.expectEnd()
            return DockLayout(node)
        }

        /** Default editor layout: hierarchy | viewport / timeline, inspector on the right. */
        public fun defaultLayout(): DockLayout =
            DockLayout(
                DockNode.Split(
                    DockAxis.HORIZONTAL,
                    0.18f,
                    DockNode.Leaf("hierarchy"),
                    DockNode.Split(
                        DockAxis.HORIZONTAL,
                        0.72f,
                        DockNode.Split(
                            DockAxis.VERTICAL,
                            0.78f,
                            DockNode.Leaf("viewport", 320f, 240f),
                            DockNode.Tabs(listOf("timeline", "console", "profiler")),
                        ),
                        DockNode.Tabs(listOf("inspector", "material")),
                    ),
                ),
            )
    }
}

private class DockParser(
    private val text: String,
) {
    private var pos: Int = 0

    fun parseNode(): DockNode {
        require(pos < text.length) { "unexpected end of dock layout" }
        return when (text[pos]) {
            'L' -> {
                pos++
                expect(':')
                DockNode.Leaf(readName())
            }
            'T' -> {
                pos++
                expect(':')
                val names = mutableListOf(readName())
                while (peek() == ',') {
                    // A comma inside tabs is ambiguous with split separators; tab
                    // lists are only parsed until '@', handled by lookahead below.
                    if (!tabListContinues()) break
                    pos++
                    names.add(readName())
                }
                expect('@')
                val active = readInt()
                DockNode.Tabs(names, active)
            }
            'H', 'V' -> {
                val axis = if (text[pos] == 'H') DockAxis.HORIZONTAL else DockAxis.VERTICAL
                pos++
                val ratio = readFloat()
                expect('(')
                val first = parseNode()
                expect(',')
                val second = parseNode()
                expect(')')
                DockNode.Split(axis, ratio, first, second)
            }
            else -> throw IllegalArgumentException("bad dock node at $pos: '${text[pos]}'")
        }
    }

    // Tabs serialize as T:a,b,c@active; a following comma belongs to the tab
    // list only if an '@' appears before the next ')' or '(' boundary.
    private fun tabListContinues(): Boolean {
        var i = pos + 1
        while (i < text.length && text[i] != ')' && text[i] != '(') {
            if (text[i] == '@') return true
            i++
        }
        return false
    }

    private fun peek(): Char = if (pos < text.length) text[pos] else ' '

    private fun expect(c: Char) {
        require(peek() == c) { "expected '$c' at $pos in dock layout" }
        pos++
    }

    fun expectEnd() {
        require(pos == text.length) { "trailing characters in dock layout at $pos" }
    }

    private fun readName(): String {
        val start = pos
        while (pos < text.length && (text[pos].isLetterOrDigit() || text[pos] == '_' || text[pos] == '-' || text[pos] == '.')) pos++
        require(pos > start) { "expected panel name at $pos" }
        return text.substring(start, pos)
    }

    private fun readInt(): Int {
        val start = pos
        while (pos < text.length && text[pos].isDigit()) pos++
        require(pos > start) { "expected integer at $pos" }
        return text.substring(start, pos).toInt()
    }

    private fun readFloat(): Float {
        val start = pos
        while (pos < text.length && (text[pos].isDigit() || text[pos] == '.')) pos++
        require(pos > start) { "expected ratio at $pos" }
        return text.substring(start, pos).toFloat()
    }
}

public data class PanelDescriptor(
    public val id: String,
    public val title: String,
    public val category: String = "General",
    public val shortcut: String = "",
    public val closable: Boolean = true,
) {
    init {
        require(id.isNotBlank() && title.isNotBlank()) { "panel id/title must not be blank" }
    }
}

/** Registry of panels a frontend can offer; drives menus and search. */
public class PanelRegistry {
    private val panels: LinkedHashMap<String, PanelDescriptor> = LinkedHashMap()

    public fun register(panel: PanelDescriptor): PanelDescriptor {
        require(panel.id !in panels) { "duplicate panel: ${panel.id}" }
        panels[panel.id] = panel
        return panel
    }

    public fun unregister(id: String): Boolean = panels.remove(id) != null

    public fun get(id: String): PanelDescriptor? = panels[id]

    public fun all(): List<PanelDescriptor> = panels.values.sortedWith(compareBy({ it.category }, { it.title }))

    public fun categories(): List<String> =
        panels.values
            .map { it.category }
            .distinct()
            .sorted()

    public fun byCategory(category: String): List<PanelDescriptor> = all().filter { it.category == category }

    public fun search(query: String): List<PanelDescriptor> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return all()
        return all().filter { q in it.title.lowercase() || q in it.id.lowercase() || q in it.category.lowercase() }
    }

    public companion object {
        public fun withDefaults(): PanelRegistry =
            PanelRegistry().apply {
                register(PanelDescriptor("hierarchy", "Hierarchy", "Scene", "Ctrl+1", closable = false))
                register(PanelDescriptor("viewport", "Viewport", "Scene", "Ctrl+2", closable = false))
                register(PanelDescriptor("inspector", "Inspector", "Scene", "Ctrl+3"))
                register(PanelDescriptor("material", "Material Graph", "Assets", "Ctrl+4"))
                register(PanelDescriptor("timeline", "Animation Timeline", "Animation", "Ctrl+5"))
                register(PanelDescriptor("console", "Console", "Debug", "Ctrl+`"))
                register(PanelDescriptor("profiler", "Profiler", "Debug", "Ctrl+6"))
                register(PanelDescriptor("search", "Global Search", "General", "Ctrl+K"))
            }
    }
}

/** Marks a field for the inspector. Range applies to numeric kinds. */
@Target(AnnotationTarget.FIELD)
@Retention(AnnotationRetention.RUNTIME)
public annotation class Inspectable(
    public val label: String = "",
    public val category: String = "General",
    public val min: Double = Double.NEGATIVE_INFINITY,
    public val max: Double = Double.POSITIVE_INFINITY,
    public val readOnly: Boolean = false,
    public val tooltip: String = "",
)

public enum class PropertyKind { BOOLEAN, INT, LONG, FLOAT, DOUBLE, STRING, ENUM, VEC3, UNSUPPORTED }

public data class ReflectedProperty(
    public val name: String,
    public val label: String,
    public val category: String,
    public val kind: PropertyKind,
    public val valueText: String,
    public val editable: Boolean,
    public val min: Double,
    public val max: Double,
    public val enumValues: List<String> = emptyList(),
    public val tooltip: String = "",
)

public data class PropertyChange(
    public val propertyName: String,
    public val oldText: String,
    public val newText: String,
)

/**
 * Inspector over arbitrary Kotlin objects via Java reflection on backing
 * fields (no kotlin-reflect dependency). Only `@Inspectable` fields are
 * shown; `val` fields and `readOnly` ones render but reject edits. Text
 * edits are parsed strictly: NaN/Infinity, out-of-range numbers and unknown
 * enum constants are errors, never silently coerced.
 */
public object PropertyInspector {
    public fun inspect(target: Any): List<ReflectedProperty> =
        fieldsOf(target.javaClass)
            .map { field ->
                val ann = field.getAnnotation(Inspectable::class.java)
                val kind = kindOf(field.type)
                ReflectedProperty(
                    name = field.name,
                    label = ann.label.ifEmpty { humanize(field.name) },
                    category = ann.category,
                    kind = kind,
                    valueText = formatValue(readField(field, target)),
                    editable = !ann.readOnly && !Modifier.isFinal(field.modifiers) && kind != PropertyKind.UNSUPPORTED,
                    min = ann.min,
                    max = ann.max,
                    enumValues = if (kind == PropertyKind.ENUM) field.type.enumConstants.map { (it as Enum<*>).name } else emptyList(),
                    tooltip = ann.tooltip,
                )
            }.sortedWith(compareBy({ it.category }, { it.label }))

    public fun categories(target: Any): List<String> = inspect(target).map { it.category }.distinct()

    public fun getText(
        target: Any,
        propertyName: String,
    ): String = formatValue(readField(fieldNamed(target, propertyName), target))

    /** Parses [text] into the property; returns the change for undo wiring. */
    public fun setFromText(
        target: Any,
        propertyName: String,
        text: String,
    ): PropertyChange {
        val field = fieldNamed(target, propertyName)
        val ann = field.getAnnotation(Inspectable::class.java)
        require(!ann.readOnly) { "property '$propertyName' is read-only" }
        require(!Modifier.isFinal(field.modifiers)) { "property '$propertyName' is a val" }
        val oldText = formatValue(readField(field, target))
        val parsed = parseValue(field, ann, text.trim())
        field.isAccessible = true
        field.set(target, parsed)
        return PropertyChange(propertyName, oldText, formatValue(parsed))
    }

    /** Restores a previous [PropertyChange.oldText]; the undo path. */
    public fun revert(
        target: Any,
        change: PropertyChange,
    ): PropertyChange = setFromText(target, change.propertyName, change.oldText)

    private fun fieldNamed(
        target: Any,
        name: String,
    ): Field =
        fieldsOf(target.javaClass).firstOrNull { it.name == name }
            ?: throw IllegalArgumentException("no inspectable property '$name' on ${target.javaClass.simpleName}")

    private fun fieldsOf(type: Class<*>): List<Field> {
        val out = mutableListOf<Field>()
        var cursor: Class<*>? = type
        while (cursor != null && cursor != Any::class.java) {
            for (field in cursor.declaredFields) {
                if (field.isSynthetic || Modifier.isStatic(field.modifiers)) continue
                if (field.isAnnotationPresent(Inspectable::class.java)) out.add(field)
            }
            cursor = cursor.superclass
        }
        return out
    }

    private fun readField(
        field: Field,
        target: Any,
    ): Any? {
        field.isAccessible = true
        return field.get(target)
    }

    private fun kindOf(type: Class<*>): PropertyKind =
        when {
            type == Boolean::class.javaPrimitiveType || type == Boolean::class.java -> PropertyKind.BOOLEAN
            type == Int::class.javaPrimitiveType || type == Int::class.java -> PropertyKind.INT
            type == Long::class.javaPrimitiveType || type == Long::class.java -> PropertyKind.LONG
            type == Float::class.javaPrimitiveType || type == Float::class.java -> PropertyKind.FLOAT
            type == Double::class.javaPrimitiveType || type == Double::class.java -> PropertyKind.DOUBLE
            type == String::class.java -> PropertyKind.STRING
            type.isEnum -> PropertyKind.ENUM
            type == Vec3::class.java -> PropertyKind.VEC3
            else -> PropertyKind.UNSUPPORTED
        }

    private fun parseValue(
        field: Field,
        ann: Inspectable,
        text: String,
    ): Any =
        when (kindOf(field.type)) {
            PropertyKind.BOOLEAN ->
                when (text.lowercase()) {
                    "true", "1", "yes", "on" -> true
                    "false", "0", "no", "off" -> false
                    else -> throw IllegalArgumentException("'${field.name}' expects a boolean, was '$text'")
                }
            PropertyKind.INT -> {
                val v = text.toIntOrNull() ?: throw IllegalArgumentException("'${field.name}' expects an int, was '$text'")
                checkRange(field.name, v.toDouble(), ann)
                v
            }
            PropertyKind.LONG -> {
                val v = text.toLongOrNull() ?: throw IllegalArgumentException("'${field.name}' expects a long, was '$text'")
                checkRange(field.name, v.toDouble(), ann)
                v
            }
            PropertyKind.FLOAT -> {
                val v = parseFiniteDouble(field.name, text)
                checkRange(field.name, v, ann)
                v.toFloat()
            }
            PropertyKind.DOUBLE -> {
                val v = parseFiniteDouble(field.name, text)
                checkRange(field.name, v, ann)
                v
            }
            PropertyKind.STRING -> text
            PropertyKind.ENUM -> {
                val constants = field.type.enumConstants.map { it as Enum<*> }
                constants.firstOrNull { it.name.equals(text, ignoreCase = true) }
                    ?: throw IllegalArgumentException(
                        "'${field.name}' expects one of ${constants.map { it.name }}, was '$text'",
                    )
            }
            PropertyKind.VEC3 -> {
                val parts = text.split(",").map { it.trim() }
                require(parts.size == 3) { "'${field.name}' expects 'x,y,z', was '$text'" }
                val nums = parts.map { parseFiniteDouble(field.name, it) }
                Vec3(nums[0].toFloat(), nums[1].toFloat(), nums[2].toFloat())
            }
            PropertyKind.UNSUPPORTED -> throw IllegalArgumentException("property '${field.name}' has unsupported type ${field.type.name}")
        }

    private fun parseFiniteDouble(
        name: String,
        text: String,
    ): Double {
        val v = text.toDoubleOrNull() ?: throw IllegalArgumentException("'$name' expects a number, was '$text'")
        require(v.isFinite()) { "'$name' must be finite, was '$text'" }
        return v
    }

    private fun checkRange(
        name: String,
        value: Double,
        ann: Inspectable,
    ) {
        require(value >= ann.min && value <= ann.max) { "'$name' must be in [${ann.min}, ${ann.max}], was $value" }
    }

    public fun formatValue(value: Any?): String =
        when (value) {
            null -> ""
            is Vec3 -> "${trimFloat(value.x)},${trimFloat(value.y)},${trimFloat(value.z)}"
            is Float -> trimFloat(value)
            is Enum<*> -> value.name
            else -> value.toString()
        }

    private fun trimFloat(v: Float): String = if (v == v.toInt().toFloat() && v.isFinite()) v.toInt().toString() else v.toString()

    private fun humanize(name: String): String {
        val spaced = StringBuilder()
        for ((i, c) in name.withIndex()) {
            if (c.isUpperCase() && i > 0) spaced.append(' ')
            spaced.append(if (i == 0) c.uppercaseChar() else c)
        }
        return spaced.toString()
    }
}

/** One undoable step. [redo] must be idempotent after [undo]. */
public class UndoStep(
    public val label: String,
    public val coalesceKey: String? = null,
    public val redo: () -> Unit,
    public val undo: () -> Unit,
)

/**
 * Transactional undo: steps group into named transactions (nested via
 * savepoints), a failed transaction rolls back every step it applied, and
 * consecutive steps sharing a coalesce key (slider drags) merge into one.
 */
public class TransactionalUndo(
    public val capacity: Int = 200,
) {
    init {
        require(capacity >= 1) { "capacity must be >= 1" }
    }

    private class Transaction(
        val label: String,
        val steps: MutableList<UndoStep> = mutableListOf(),
    )

    private val undoStack: ArrayDeque<Transaction> = ArrayDeque()
    private val redoStack: ArrayDeque<Transaction> = ArrayDeque()
    private val open: ArrayDeque<Transaction> = ArrayDeque()

    public val canUndo: Boolean get() = undoStack.isNotEmpty()
    public val canRedo: Boolean get() = redoStack.isNotEmpty()
    public val undoDepth: Int get() = undoStack.size
    public val redoDepth: Int get() = redoStack.size
    public val inTransaction: Boolean get() = open.isNotEmpty()
    public val transactionDepth: Int get() = open.size

    public fun execute(step: UndoStep): String {
        step.redo()
        record(step)
        return step.label
    }

    public fun execute(
        label: String,
        coalesceKey: String? = null,
        redo: () -> Unit,
        undo: () -> Unit,
    ): String = execute(UndoStep(label, coalesceKey, redo, undo))

    /** Convenience for symmetric steps: [redo] applies, [undo] reverts. */
    public fun execute(
        label: String,
        redo: () -> Unit,
        undo: () -> Unit,
    ): String = execute(UndoStep(label, null, redo, undo))

    private fun record(step: UndoStep) {
        redoStack.clear()
        val current = open.lastOrNull()
        if (current != null) {
            val last = current.steps.lastOrNull()
            if (step.coalesceKey != null && last?.coalesceKey == step.coalesceKey) {
                // Keep the original undo (pre-drag state), adopt the new redo.
                current.steps[current.steps.lastIndex] = UndoStep(step.label, step.coalesceKey, step.redo, last.undo)
            } else {
                current.steps.add(step)
            }
            return
        }
        val top = undoStack.lastOrNull()
        val lastTopStep = top?.steps?.singleOrNull()
        if (top != null && step.coalesceKey != null && lastTopStep?.coalesceKey == step.coalesceKey) {
            undoStack.removeLast()
            undoStack.addLast(
                Transaction(step.label, mutableListOf(UndoStep(step.label, step.coalesceKey, step.redo, lastTopStep.undo))),
            )
            return
        }
        undoStack.addLast(Transaction(step.label, mutableListOf(step)))
        while (undoStack.size > capacity) undoStack.removeFirst()
    }

    public fun beginTransaction(label: String) {
        require(label.isNotBlank()) { "transaction label must not be blank" }
        open.addLast(Transaction(label))
    }

    /** Commits the innermost transaction; nested commits fold into the parent. */
    public fun commitTransaction(): String {
        check(open.isNotEmpty()) { "no open transaction to commit" }
        val done = open.removeLast()
        if (done.steps.isEmpty()) return done.label
        val parent = open.lastOrNull()
        if (parent != null) {
            parent.steps.addAll(done.steps)
        } else {
            redoStack.clear()
            undoStack.addLast(done)
            while (undoStack.size > capacity) undoStack.removeFirst()
        }
        return done.label
    }

    /** Undoes every step of the innermost transaction and discards it. */
    public fun rollbackTransaction(): String {
        check(open.isNotEmpty()) { "no open transaction to roll back" }
        val aborted = open.removeLast()
        for (step in aborted.steps.asReversed()) step.undo()
        return aborted.label
    }

    /** Runs [block] as one transaction; any exception rolls it back and rethrows. */
    public fun <T> transaction(
        label: String,
        block: () -> T,
    ): T {
        beginTransaction(label)
        try {
            val result = block()
            commitTransaction()
            return result
        } catch (e: Exception) {
            rollbackTransaction()
            throw e
        }
    }

    public fun undo(): String? {
        check(open.isEmpty()) { "cannot undo inside an open transaction" }
        val tx = undoStack.removeLastOrNull() ?: return null
        for (step in tx.steps.asReversed()) step.undo()
        redoStack.addLast(tx)
        return tx.label
    }

    public fun redo(): String? {
        check(open.isEmpty()) { "cannot redo inside an open transaction" }
        val tx = redoStack.removeLastOrNull() ?: return null
        for (step in tx.steps) step.redo()
        undoStack.addLast(tx)
        return tx.label
    }

    public fun undoLabels(): List<String> = undoStack.map { it.label }

    public fun redoLabels(): List<String> = redoStack.map { it.label }.asReversed()

    public fun clear() {
        check(open.isEmpty()) { "cannot clear inside an open transaction" }
        undoStack.clear()
        redoStack.clear()
    }
}

public data class SearchEntry(
    public val id: String,
    public val title: String,
    public val path: String = "",
    public val kind: String = "asset",
    public val keywords: List<String> = emptyList(),
) {
    init {
        require(id.isNotBlank() && title.isNotBlank()) { "search entry id/title must not be blank" }
    }
}

public data class SearchHit(
    public val entry: SearchEntry,
    public val score: Double,
    public val matchedRanges: List<IntRange>,
)

/**
 * Global editor search (Ctrl+K): multi-token AND matching over title, path
 * and keywords with exact/prefix/substring/fuzzy-subsequence scoring.
 * Ranking is deterministic: score desc, then shorter title, then id.
 */
public class GlobalSearch {
    private val entries: LinkedHashMap<String, SearchEntry> = LinkedHashMap()

    public val size: Int get() = entries.size

    public fun add(entry: SearchEntry) {
        entries[entry.id] = entry
    }

    public fun addAll(newEntries: Iterable<SearchEntry>) {
        for (entry in newEntries) add(entry)
    }

    public fun remove(id: String): Boolean = entries.remove(id) != null

    public fun clear() {
        entries.clear()
    }

    public fun kinds(): List<String> =
        entries.values
            .map { it.kind }
            .distinct()
            .sorted()

    public fun query(
        text: String,
        kind: String? = null,
        limit: Int = 50,
    ): List<SearchHit> {
        require(limit >= 1) { "limit must be >= 1" }
        val tokens =
            text
                .trim()
                .lowercase()
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
        val pool = entries.values.filter { kind == null || it.kind == kind }
        if (tokens.isEmpty()) {
            return pool.sortedBy { it.title.lowercase() }.take(limit).map { SearchHit(it, 0.0, emptyList()) }
        }
        val hits = mutableListOf<SearchHit>()
        for (entry in pool) {
            var total = 0.0
            var matchedAll = true
            val ranges = mutableListOf<IntRange>()
            for (token in tokens) {
                val scored = scoreToken(entry, token)
                if (scored == null) {
                    matchedAll = false
                    break
                }
                total += scored.first
                scored.second?.let { ranges.add(it) }
            }
            if (matchedAll) hits.add(SearchHit(entry, total, ranges))
        }
        return hits
            .sortedWith(compareByDescending<SearchHit> { it.score }.thenBy { it.entry.title.length }.thenBy { it.entry.id })
            .take(limit)
    }

    private fun scoreToken(
        entry: SearchEntry,
        token: String,
    ): Pair<Double, IntRange?>? {
        val title = entry.title.lowercase()
        val path = entry.path.lowercase()
        val keywords = entry.keywords.map { it.lowercase() }
        var best: Pair<Double, IntRange?>? = null

        fun consider(
            score: Double,
            range: IntRange?,
        ) {
            if (best == null || score > best!!.first) best = score to range
        }
        when {
            title == token -> consider(100.0, title.indices)
            title.startsWith(token) -> consider(80.0, 0 until token.length)
            else -> {
                val idx = title.indexOf(token)
                if (idx >= 0) {
                    val wordStart = idx == 0 || !title[idx - 1].isLetterOrDigit()
                    consider(if (wordStart) 60.0 else 45.0, idx until idx + token.length)
                }
            }
        }
        if (keywords.any { it == token }) consider(55.0, null)
        if (keywords.any { it.startsWith(token) }) consider(40.0, null)
        if (token in path) consider(30.0, null)
        if (best == null) {
            val fuzzy = fuzzyScore(title, token)
            if (fuzzy != null) consider(fuzzy, null)
        }
        return best
    }

    /** Subsequence match; consecutive and word-start hits score higher. */
    private fun fuzzyScore(
        title: String,
        token: String,
    ): Double? {
        var ti = 0
        var score = 0.0
        var previousMatched = false
        for ((i, c) in title.withIndex()) {
            if (ti < token.length && c == token[ti]) {
                score += 4.0
                if (previousMatched) score += 3.0
                if (i == 0 || !title[i - 1].isLetterOrDigit()) score += 2.0
                ti++
                previousMatched = true
            } else {
                previousMatched = false
            }
        }
        return if (ti == token.length) score else null
    }
}
