package dev.ma3d.editor

/*
 * Catalog of visual-script nodes for Studio's node palette: what the search
 * box shows, what a freshly dropped node starts with, and how the canvas
 * titles it.
 *
 * The catalog is pure data plus ranking, kept out of Compose so the palette
 * ordering is unit-testable and identical on desktop and Android Studio.
 * Every [VisualNodeKind] has exactly one descriptor; the test suite pins
 * that, so adding a kind without palette metadata fails loudly instead of
 * producing an untitled node in the UI.
 *
 * Generation stays deterministic and local: no AI in Studio (Emanuel's
 * decision), so "smart" palette behaviour is ranking by text match, port
 * compatibility with the wire being dragged, and recent/favourite use.
 */

/** Palette grouping; order here is the order groups appear in the palette. */
public enum class VisualNodeCategory(
    public val title: String,
) {
    EVENTS("Events"),
    FLOW("Flow"),
    VARIABLES("Variables"),
    MATH("Math"),
    COMPARISON("Comparison"),
    LOGIC("Logic"),
    TEXT("Text"),
    CALLS("Calls"),
    LITERALS("Literals"),
}

/** How a node parameter is edited in the node inspector. */
public enum class VisualParamKind {
    IDENTIFIER,
    INTEGER,
    FLOAT,
    BOOLEAN,
    TEXT,
    CHOICE,
    COUNT,
}

/** One editable parameter of a node kind. */
public data class VisualParamSpec(
    public val name: String,
    public val label: String,
    public val kind: VisualParamKind,
    public val defaultValue: String,
    public val choices: List<String> = emptyList(),
    public val help: String = "",
) {
    /** Null when [value] is acceptable, otherwise the reason it is not. */
    public fun validate(value: String): String? =
        when (kind) {
            VisualParamKind.IDENTIFIER ->
                if (IDENTIFIER.matches(value.trim())) null else "$label must be an identifier (letters, digits, _)"
            VisualParamKind.INTEGER ->
                if (value.trim().toIntOrNull() != null) null else "$label must be a whole number"
            VisualParamKind.FLOAT ->
                if (value.trim().toFloatOrNull()?.isFinite() == true) null else "$label must be a finite number"
            VisualParamKind.BOOLEAN ->
                if (value.trim() in setOf("true", "false")) null else "$label must be true or false"
            VisualParamKind.TEXT -> if (value.isNotBlank()) null else "$label must not be empty"
            VisualParamKind.CHOICE ->
                if (value.trim() in choices) null else "$label must be one of ${choices.joinToString(", ")}"
            VisualParamKind.COUNT -> {
                val count = value.trim().toIntOrNull()
                if (count != null && count in 0..MAX_ARG_COUNT) null else "$label must be between 0 and $MAX_ARG_COUNT"
            }
        }

    public companion object {
        public const val MAX_ARG_COUNT: Int = 8
        private val IDENTIFIER: Regex = Regex("[a-zA-Z_][a-zA-Z0-9_]*")
    }
}

/** Palette metadata for one [VisualNodeKind]. */
public data class VisualNodeDescriptor(
    public val kind: VisualNodeKind,
    public val title: String,
    public val category: VisualNodeCategory,
    public val description: String,
    public val keywords: List<String>,
    public val params: List<VisualParamSpec> = emptyList(),
) {
    /** Params a new node of this kind starts with. */
    public fun defaultParams(): Map<String, String> = params.associate { it.name to it.defaultValue }

    /** Header line drawn on the canvas for a concrete [node]. */
    public fun titleFor(node: VisualNode): String =
        when (kind) {
            VisualNodeKind.EVENT_START, VisualNodeKind.EVENT_TICK ->
                node.params["name"]?.takeIf { it.isNotBlank() }?.let { "$title · $it" } ?: title
            VisualNodeKind.SET_VAR -> "Set ${node.params["var"] ?: "variable"}"
            VisualNodeKind.GET_VAR -> "Get ${node.params["var"] ?: "variable"}"
            VisualNodeKind.CALL, VisualNodeKind.CALL_EXPR ->
                node.params["function"]?.takeIf { it.isNotBlank() }?.let { "$it()" } ?: title
            VisualNodeKind.FOR_LOOP -> "For ${node.params["var"] ?: "i"}"
            else -> title
        }

    /** Second header line: the literal value, or the category for others. */
    public fun subtitleFor(node: VisualNode): String =
        when (kind) {
            VisualNodeKind.LITERAL_INT, VisualNodeKind.LITERAL_FLOAT, VisualNodeKind.LITERAL_BOOL ->
                node.params["value"] ?: ""
            VisualNodeKind.LITERAL_STRING -> "\"${node.params["value"] ?: ""}\""
            else -> category.title
        }
}

private fun identifierParam(
    name: String,
    label: String,
    default: String,
    help: String = "",
): VisualParamSpec = VisualParamSpec(name, label, VisualParamKind.IDENTIFIER, default, help = help)

private fun argsParam(): VisualParamSpec =
    VisualParamSpec("args", "Arguments", VisualParamKind.COUNT, "0", help = "Number of argument input ports")

/** The full node catalog plus palette search. */
public object VisualNodeCatalog {
    public val descriptors: List<VisualNodeDescriptor> =
        listOf(
            VisualNodeDescriptor(
                VisualNodeKind.EVENT_START,
                "On Start",
                VisualNodeCategory.EVENTS,
                "Runs once when the entity enters the scene.",
                listOf("begin", "init", "spawn", "ready", "awake"),
                listOf(identifierParam("name", "Handler", "onStart")),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.EVENT_TICK,
                "On Tick",
                VisualNodeCategory.EVENTS,
                "Runs every frame while the entity is active.",
                listOf("update", "frame", "loop", "per frame"),
                listOf(identifierParam("name", "Handler", "onTick")),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.BRANCH,
                "Branch",
                VisualNodeCategory.FLOW,
                "Runs the Then chain when the condition is true, Else otherwise.",
                listOf("if", "else", "condition", "choose"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.FOR_LOOP,
                "For Loop",
                VisualNodeCategory.FLOW,
                "Runs the Body chain for each integer from From to To.",
                listOf("repeat", "count", "iterate", "range"),
                listOf(identifierParam("var", "Index variable", "i")),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.WHILE_LOOP,
                "While Loop",
                VisualNodeCategory.FLOW,
                "Repeats the Body chain while the condition stays true.",
                listOf("repeat", "until", "condition"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.SEQUENCE,
                "Sequence",
                VisualNodeCategory.FLOW,
                "Runs Then 0, then Then 1, then Done, in order.",
                listOf("order", "steps", "then"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.RETURN,
                "Return",
                VisualNodeCategory.FLOW,
                "Ends the handler, optionally returning a value.",
                listOf("exit", "stop", "result"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.SET_VAR,
                "Set Variable",
                VisualNodeCategory.VARIABLES,
                "Assigns the incoming value to a variable.",
                listOf("assign", "store", "write"),
                listOf(
                    identifierParam("var", "Variable", "value"),
                    VisualParamSpec(
                        "varType",
                        "Type",
                        VisualParamKind.CHOICE,
                        "Float",
                        choices = listOf("Int", "Float", "Bool", "String"),
                    ),
                    VisualParamSpec(
                        "declared",
                        "Declare here",
                        VisualParamKind.BOOLEAN,
                        "true",
                        choices = listOf("true", "false"),
                        help = "Emit a var declaration instead of a plain assignment",
                    ),
                ),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.GET_VAR,
                "Get Variable",
                VisualNodeCategory.VARIABLES,
                "Reads the current value of a variable.",
                listOf("read", "load", "fetch"),
                listOf(
                    identifierParam("var", "Variable", "value"),
                    VisualParamSpec(
                        "varType",
                        "Type",
                        VisualParamKind.CHOICE,
                        "Float",
                        choices = listOf("Int", "Float", "Bool", "String"),
                    ),
                ),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.ADD,
                "Add",
                VisualNodeCategory.MATH,
                "a + b.",
                listOf("plus", "sum", "+"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.SUBTRACT,
                "Subtract",
                VisualNodeCategory.MATH,
                "a - b.",
                listOf("minus", "difference", "-"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.MULTIPLY,
                "Multiply",
                VisualNodeCategory.MATH,
                "a * b.",
                listOf("times", "product", "*"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.DIVIDE,
                "Divide",
                VisualNodeCategory.MATH,
                "a / b.",
                listOf("quotient", "ratio", "/"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.MODULO,
                "Modulo",
                VisualNodeCategory.MATH,
                "Remainder of a / b.",
                listOf("remainder", "wrap", "%"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.COMPARE_GREATER,
                "Greater Than",
                VisualNodeCategory.COMPARISON,
                "True when a > b.",
                listOf("more", "above", ">"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.COMPARE_LESS,
                "Less Than",
                VisualNodeCategory.COMPARISON,
                "True when a < b.",
                listOf("below", "under", "<"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.COMPARE_GREATER_EQUAL,
                "Greater Or Equal",
                VisualNodeCategory.COMPARISON,
                "True when a >= b.",
                listOf("at least", ">="),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.COMPARE_LESS_EQUAL,
                "Less Or Equal",
                VisualNodeCategory.COMPARISON,
                "True when a <= b.",
                listOf("at most", "<="),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.COMPARE_EQUAL,
                "Equal",
                VisualNodeCategory.COMPARISON,
                "True when a == b.",
                listOf("same", "is", "=="),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.COMPARE_NOT_EQUAL,
                "Not Equal",
                VisualNodeCategory.COMPARISON,
                "True when a != b.",
                listOf("different", "is not", "!="),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.LOGIC_AND,
                "And",
                VisualNodeCategory.LOGIC,
                "True when both inputs are true.",
                listOf("both", "&&"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.LOGIC_OR,
                "Or",
                VisualNodeCategory.LOGIC,
                "True when either input is true.",
                listOf("either", "||"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.LOGIC_NOT,
                "Not",
                VisualNodeCategory.LOGIC,
                "Inverts a boolean.",
                listOf("invert", "negate", "!"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.CONCAT,
                "Join Text",
                VisualNodeCategory.TEXT,
                "Concatenates two strings.",
                listOf("concat", "append", "string"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.PRINT,
                "Print",
                VisualNodeCategory.TEXT,
                "Writes a value to the game console.",
                listOf("log", "debug", "output"),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.CALL,
                "Call Function",
                VisualNodeCategory.CALLS,
                "Calls a Rotlang function as a statement.",
                listOf("invoke", "run", "method"),
                listOf(identifierParam("function", "Function", "doThing"), argsParam()),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.CALL_EXPR,
                "Call For Value",
                VisualNodeCategory.CALLS,
                "Calls a Rotlang function and uses its return value.",
                listOf("invoke", "result", "method"),
                listOf(identifierParam("function", "Function", "compute"), argsParam()),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.LITERAL_INT,
                "Integer",
                VisualNodeCategory.LITERALS,
                "A whole-number constant.",
                listOf("number", "count", "constant"),
                listOf(VisualParamSpec("value", "Value", VisualParamKind.INTEGER, "0")),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.LITERAL_FLOAT,
                "Float",
                VisualNodeCategory.LITERALS,
                "A decimal-number constant.",
                listOf("number", "decimal", "constant"),
                listOf(VisualParamSpec("value", "Value", VisualParamKind.FLOAT, "0.0")),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.LITERAL_BOOL,
                "Boolean",
                VisualNodeCategory.LITERALS,
                "A true/false constant.",
                listOf("true", "false", "flag"),
                listOf(
                    VisualParamSpec(
                        "value",
                        "Value",
                        VisualParamKind.BOOLEAN,
                        "true",
                        choices = listOf("true", "false"),
                    ),
                ),
            ),
            VisualNodeDescriptor(
                VisualNodeKind.LITERAL_STRING,
                "Text",
                VisualNodeCategory.LITERALS,
                "A string constant.",
                listOf("string", "label", "name"),
                listOf(VisualParamSpec("value", "Value", VisualParamKind.TEXT, "text")),
            ),
        )

    private val byKind: Map<VisualNodeKind, VisualNodeDescriptor> = descriptors.associateBy { it.kind }

    public fun descriptor(kind: VisualNodeKind): VisualNodeDescriptor = byKind.getValue(kind)

    /** Descriptors grouped for the palette, empty groups omitted. */
    public fun grouped(): List<Pair<VisualNodeCategory, List<VisualNodeDescriptor>>> =
        VisualNodeCategory.entries.mapNotNull { category ->
            val items = descriptors.filter { it.category == category }
            if (items.isEmpty()) null else category to items
        }

    /**
     * Ranked palette search. Empty query returns the catalog in palette
     * order. Scoring favours title prefixes, then title words, keywords,
     * description, and finally subsequence ("fuzzy") matches, so typing
     * "gt" still finds Greater Than but below exact hits.
     */
    public fun search(
        query: String,
        limit: Int = 40,
    ): List<VisualNodeDescriptor> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return descriptors.take(limit)
        return descriptors
            .mapNotNull { descriptor ->
                val score = score(descriptor, needle)
                if (score <= 0) null else descriptor to score
            }.sortedWith(
                compareByDescending<Pair<VisualNodeDescriptor, Int>> { it.second }
                    .thenBy { it.first.category.ordinal }
                    .thenBy { it.first.title },
            ).take(limit)
            .map { it.first }
    }

    private fun score(
        descriptor: VisualNodeDescriptor,
        needle: String,
    ): Int {
        val title = descriptor.title.lowercase()
        var best = 0
        if (title == needle) best = maxOf(best, 1000)
        if (title.startsWith(needle)) best = maxOf(best, 800)
        if (title.split(' ').any { it.startsWith(needle) }) best = maxOf(best, 650)
        if (descriptor.keywords.any { it.lowercase() == needle }) best = maxOf(best, 600)
        if (title.contains(needle)) best = maxOf(best, 500)
        if (descriptor.keywords.any { it.lowercase().startsWith(needle) }) best = maxOf(best, 450)
        if (descriptor.category.title
                .lowercase()
                .startsWith(needle)
        ) {
            best = maxOf(best, 300)
        }
        if (descriptor.description.lowercase().contains(needle)) best = maxOf(best, 200)
        if (best == 0 && isSubsequence(needle, title.replace(" ", ""))) best = 100 - title.length
        return best
    }

    private fun isSubsequence(
        needle: String,
        haystack: String,
    ): Boolean {
        var index = 0
        for (char in haystack) {
            if (index < needle.length && char == needle[index]) index++
        }
        return index == needle.length
    }

    /**
     * Descriptors that can feed [portType] (dragging a wire out of an output
     * and dropping it on empty canvas offers only nodes with a compatible
     * input), or that can be fed by it when [asInput] is false.
     */
    public fun compatibleWith(
        portType: PortType,
        asInput: Boolean,
    ): List<VisualNodeDescriptor> =
        descriptors.filter { descriptor ->
            val probe = VisualNode("probe", descriptor.kind, params = descriptor.defaultParams())
            val ports = if (asInput) VisualNodePorts.inputs(probe) else VisualNodePorts.outputs(probe)
            ports.any { port ->
                if (asInput) portType.feedsInto(port.type) else port.type.feedsInto(portType)
            }
        }

    /** First unused node id for [kind] inside [graph], e.g. `branch2`. */
    public fun freshId(
        graph: VisualGraph,
        kind: VisualNodeKind,
    ): String {
        val base =
            kind.name
                .lowercase()
                .split('_')
                .joinToString("") { part -> part.replaceFirstChar { it.uppercase() } }
                .replaceFirstChar { it.lowercase() }
        if (graph.node(base) == null) return base
        var counter = 2
        while (graph.node(base + counter) != null) counter++
        return base + counter
    }

    /** A new node of [kind] with catalog defaults, ready to drop at ([x], [y]). */
    public fun newNode(
        graph: VisualGraph,
        kind: VisualNodeKind,
        x: Float,
        y: Float,
    ): VisualNode = VisualNode(freshId(graph, kind), kind, x, y, descriptor(kind).defaultParams())
}

/**
 * Recently used and favourite node kinds, most recent first. Persisted by
 * Studio as a comma list; ranking boosts these in the palette without ever
 * hiding a better text match.
 */
public class VisualNodeUsage(
    private val capacity: Int = 12,
) {
    private val recentKinds = ArrayDeque<VisualNodeKind>()
    private val favouriteKinds = LinkedHashSet<VisualNodeKind>()

    public fun record(kind: VisualNodeKind) {
        recentKinds.remove(kind)
        recentKinds.addFirst(kind)
        while (recentKinds.size > capacity) recentKinds.removeLast()
    }

    public fun toggleFavourite(kind: VisualNodeKind): Boolean =
        if (kind in favouriteKinds) {
            favouriteKinds.remove(kind)
            false
        } else {
            favouriteKinds.add(kind)
            true
        }

    public fun isFavourite(kind: VisualNodeKind): Boolean = kind in favouriteKinds

    public fun recent(): List<VisualNodeKind> = recentKinds.toList()

    public fun favourites(): List<VisualNodeKind> = favouriteKinds.toList()

    /** Palette order for [query]: favourites and recents float within ties. */
    public fun search(
        query: String,
        limit: Int = 40,
    ): List<VisualNodeDescriptor> {
        val base = VisualNodeCatalog.search(query, limit = Int.MAX_VALUE)
        if (query.isBlank()) {
            val pinned =
                (favourites() + recent())
                    .distinct()
                    .map { VisualNodeCatalog.descriptor(it) }
            return (pinned + base.filter { it !in pinned }).take(limit)
        }
        return base
            .sortedByDescending { descriptor ->
                var boost = 0
                if (descriptor.kind in favouriteKinds) boost += 2
                if (descriptor.kind in recentKinds) boost += 1
                boost
            }.take(limit)
    }

    public fun encode(): String =
        "recent=" + recentKinds.joinToString(",") { it.name } +
            ";fav=" + favouriteKinds.joinToString(",") { it.name }

    public companion object {
        /** Parses [encode] output; unknown kinds are skipped, never fatal. */
        public fun decode(text: String): VisualNodeUsage {
            val usage = VisualNodeUsage()
            for (part in text.split(';')) {
                val (key, value) =
                    part.split('=', limit = 2).let {
                        if (it.size == 2) it[0] to it[1] else return@let "" to ""
                    }
                val kinds =
                    value
                        .split(',')
                        .mapNotNull { name -> VisualNodeKind.entries.firstOrNull { it.name == name.trim() } }
                when (key.trim()) {
                    "recent" -> kinds.reversed().forEach { usage.record(it) }
                    "fav" -> kinds.forEach { usage.favouriteKinds.add(it) }
                }
            }
            return usage
        }
    }
}
