package dev.ma3d.editor

/*
 * Wave-9 visual debugger: deterministic replay over the visual graph.
 *
 * The graph is interpreted once, headlessly and without any game
 * runtime: events fire in declaration order, expressions evaluate
 * from literals/variables, branches and loops follow their exec
 * wires, calls and prints are recorded instead of executed. The
 * resulting trace is then stepped through like a debugger — forward,
 * back, run to breakpoint — with variable snapshots per step.
 *
 * Honest limits, stated in the panel: CALL into Rotlang is recorded,
 * not run (its result is unknown); an unconnected input reads as
 * null; loops are capped and truncation is flagged, never hidden.
 * No AI in Studio: this is a small deterministic interpreter.
 */

/** A value in the debugger's variable store. */
public sealed interface DebugValue {
    public fun display(): String

    public data class Num(
        public val value: Double,
    ) : DebugValue {
        override fun display(): String = formatDecimal(value)
    }

    public data class Bool(
        public val value: Boolean,
    ) : DebugValue {
        override fun display(): String = value.toString()
    }

    public data class Str(
        public val value: String,
    ) : DebugValue {
        override fun display(): String = "\"$value\""
    }

    public data object Null : DebugValue {
        override fun display(): String = "null"
    }

    public fun asDouble(): Double? = (this as? Num)?.value

    public fun asBool(): Boolean? =
        when (this) {
            is Bool -> value
            is Num -> value != 0.0
            else -> null
        }

    public companion object {
        /** Parses a literal as written in node params / conditions. */
        public fun parse(raw: String): DebugValue {
            val text = raw.trim()
            return when {
                text.isEmpty() || text == "null" -> Null
                text == "true" -> Bool(true)
                text == "false" -> Bool(false)
                text.length >= 2 && text.startsWith("\"") && text.endsWith("\"") ->
                    Str(text.substring(1, text.length - 1))
                else -> text.toDoubleOrNull()?.let { Num(it) } ?: Str(text)
            }
        }
    }
}

/** One executed event/statement in the replay trace. */
public data class DebugTraceEntry(
    public val index: Int,
    public val nodeId: String,
    public val kind: VisualNodeKind,
    public val note: String,
    public val variables: Map<String, DebugValue>,
    public val outputLine: String? = null,
    public val depth: Int = 0,
)

/** A breakpoint, optionally gated by a `name op literal` condition. */
public data class DebugBreakpoint(
    public val nodeId: String,
    public val condition: String? = null,
    public val enabled: Boolean = true,
) {
    /** True when [variables] satisfy the condition (or there is none). */
    public fun matches(variables: Map<String, DebugValue>): Boolean {
        if (!enabled) return false
        val text = condition?.trim().orEmpty()
        if (text.isEmpty()) return true
        return DebugCondition.evaluate(text, variables) ?: false
    }

    public fun encode(): String = "$nodeId|${if (enabled) 1 else 0}|${condition.orEmpty()}"

    public companion object {
        public fun decode(line: String): DebugBreakpoint? {
            val parts = line.split("|", limit = 3)
            if (parts.isEmpty() || parts[0].isBlank()) return null
            return DebugBreakpoint(
                nodeId = parts[0].trim(),
                condition = parts.getOrNull(2)?.takeIf { it.isNotBlank() },
                enabled = parts.getOrNull(1) != "0",
            )
        }
    }
}

/** Tiny deterministic condition language for breakpoints and watches. */
public object DebugCondition {
    private val operators = listOf(">=", "<=", "==", "!=", ">", "<")

    /**
     * Evaluates `name`, `!name` or `name op literal` against
     * [variables]; null when the text does not parse.
     */
    public fun evaluate(
        text: String,
        variables: Map<String, DebugValue>,
    ): Boolean? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        for (op in operators) {
            val at = trimmed.indexOf(op)
            if (at > 0) {
                val name = trimmed.substring(0, at).trim()
                val literal = DebugValue.parse(trimmed.substring(at + op.length))
                val actual = variables[name] ?: DebugValue.Null
                return compare(actual, op, literal)
            }
        }
        if (trimmed.startsWith("!")) {
            val name = trimmed.substring(1).trim()
            if (!isIdentifier(name)) return null
            return (variables[name] ?: DebugValue.Null).asBool()?.not() ?: false
        }
        if (!isIdentifier(trimmed)) return null
        return (variables[trimmed] ?: DebugValue.Null).asBool() ?: false
    }

    public fun isValid(text: String): Boolean = evaluate(text, emptyMap()) != null

    private fun isIdentifier(text: String): Boolean =
        text.isNotEmpty() &&
            (text[0].isLetter() || text[0] == '_') &&
            text.all { it.isLetterOrDigit() || it == '_' }

    private fun compare(
        actual: DebugValue,
        op: String,
        literal: DebugValue,
    ): Boolean {
        val a = actual.asDouble()
        val b = literal.asDouble()
        if (a != null && b != null) {
            return when (op) {
                ">=" -> a >= b
                "<=" -> a <= b
                "==" -> a == b
                "!=" -> a != b
                ">" -> a > b
                else -> a < b
            }
        }
        return when (op) {
            "==" -> actual == literal
            "!=" -> actual != literal
            else -> false
        }
    }
}

/** Coverage of one replay: which nodes actually executed. */
public data class DebugCoverage(
    public val visitedNodeIds: Set<String>,
    public val totalNodes: Int,
    public val reachableNodes: Int,
    public val unvisitedNodeIds: List<String>,
    public val visitCounts: Map<String, Int>,
) {
    public val percentOfTotal: Double
        get() = if (totalNodes == 0) 0.0 else visitedNodeIds.size * 100.0 / totalNodes
    public val percentOfReachable: Double
        get() = if (reachableNodes == 0) 0.0 else visitedNodeIds.size * 100.0 / reachableNodes

    public fun hottest(limit: Int = 5): List<Pair<String, Int>> =
        visitCounts.entries
            .map { it.key to it.value }
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
            .take(limit)
}

/** A recorded replay: trace plus coverage and truncation honesty. */
public data class DebugReplay(
    public val graphName: String,
    public val trace: List<DebugTraceEntry>,
    public val coverage: DebugCoverage,
    public val truncated: Boolean,
    public val finalVariables: Map<String, DebugValue>,
    public val output: List<String>,
) {
    public val stepCount: Int get() = trace.size
    public val isEmpty: Boolean get() = trace.isEmpty()
}

/**
 * Interprets [graph] into a [DebugReplay]. [initialVariables] seeds
 * the store (e.g. values from a previous play session); [maxSteps]
 * caps statement executions so an infinite while-loop truncates with
 * a flag instead of hanging Studio.
 */
public object VisualDebugger {
    public const val DEFAULT_MAX_STEPS: Int = 2_000
    private const val MAX_EXPRESSION_DEPTH: Int = 64

    public fun replay(
        graph: VisualGraph,
        initialVariables: Map<String, DebugValue> = emptyMap(),
        maxSteps: Int = DEFAULT_MAX_STEPS,
    ): DebugReplay {
        require(maxSteps > 0) { "maxSteps must be positive" }
        val run = Run(graph, initialVariables, maxSteps)
        return run.execute()
    }

    private class Run(
        private val graph: VisualGraph,
        initialVariables: Map<String, DebugValue>,
        private val maxSteps: Int,
    ) {
        private val variables = LinkedHashMap(initialVariables)
        private val trace = mutableListOf<DebugTraceEntry>()
        private val output = mutableListOf<String>()
        private val visited = LinkedHashSet<String>()
        private val visitCounts = HashMap<String, Int>()
        private var truncated = false
        private var halted = false

        fun execute(): DebugReplay {
            for (event in graph.events()) {
                if (halted || truncated) break
                record(event, "event ${event.params["name"] ?: event.kind.name}", depth = 0)
                execTarget(event.id, "then")?.let { execChain(it, stopAt = emptySet(), depth = 0) }
            }
            val reachable = graph.execReachable()
            val reachableWithData =
                reachable + reachable.flatMap { graph.dataDependencies(it) }
            val unvisited =
                graph.nodes
                    .map { it.id }
                    .filter { it !in visited }
                    .sorted()
            return DebugReplay(
                graphName = graph.name,
                trace = trace.toList(),
                coverage =
                    DebugCoverage(
                        visitedNodeIds = visited.toSet(),
                        totalNodes = graph.nodes.size,
                        reachableNodes = reachableWithData.size,
                        unvisitedNodeIds = unvisited,
                        visitCounts = visitCounts.toMap(),
                    ),
                truncated = truncated,
                finalVariables = variables.toMap(),
                output = output.toList(),
            )
        }

        private fun record(
            node: VisualNode,
            note: String,
            depth: Int,
            outputLine: String? = null,
        ) {
            if (trace.size >= maxSteps) {
                truncated = true
                return
            }
            visited.add(node.id)
            visitCounts[node.id] = (visitCounts[node.id] ?: 0) + 1
            trace.add(
                DebugTraceEntry(
                    index = trace.size,
                    nodeId = node.id,
                    kind = node.kind,
                    note = note,
                    variables = variables.toMap(),
                    outputLine = outputLine,
                    depth = depth,
                ),
            )
        }

        private fun execTarget(
            nodeId: String,
            port: String,
        ): String? = graph.linkFrom(nodeId, port)?.toNode

        /**
         * Runs the exec chain starting at [startId] until it ends, hits
         * a node in [stopAt] (a join point owned by the caller), halts
         * or truncates. Returns the stop node reached, if any.
         */
        private fun execChain(
            startId: String,
            stopAt: Set<String>,
            depth: Int,
        ): String? {
            var current: String? = startId
            var guard = 0
            while (current != null && !halted && !truncated) {
                if (current in stopAt) return current
                if (++guard > maxSteps + 1) {
                    truncated = true
                    return null
                }
                val node = graph.node(current) ?: return null
                current = execStatement(node, stopAt, depth)
            }
            return null
        }

        /** Executes one statement; returns the next exec node id. */
        @Suppress("CyclomaticComplexMethod") // exhaustive per-node-kind dispatch
        private fun execStatement(
            node: VisualNode,
            stopAt: Set<String>,
            depth: Int,
        ): String? =
            when (node.kind) {
                VisualNodeKind.SET_VAR -> {
                    val name = node.params["var"] ?: "variable"
                    val value = inputValue(node, "value")
                    variables[name] = value
                    record(node, "$name = ${value.display()}", depth)
                    execTarget(node.id, "then")
                }
                VisualNodeKind.PRINT -> {
                    val value = inputValue(node, "value")
                    val line = value.display().removeSurrounding("\"")
                    output.add(line)
                    record(node, "print $line", depth, outputLine = line)
                    execTarget(node.id, "then")
                }
                VisualNodeKind.CALL -> {
                    val function = node.params["function"] ?: "call"
                    val args = argValues(node).joinToString(", ") { it.display() }
                    record(node, "$function($args) recorded, not executed", depth)
                    execTarget(node.id, "then")
                }
                VisualNodeKind.RETURN -> {
                    val value = inputValue(node, "value")
                    record(node, "return ${value.display()}", depth)
                    halted = true
                    null
                }
                VisualNodeKind.BRANCH -> {
                    val cond = inputValue(node, "cond").asBool() ?: false
                    record(node, "branch ${if (cond) "then" else "else"}", depth)
                    val doneTarget = execTarget(node.id, "done")
                    val chosen = execTarget(node.id, if (cond) "then" else "else")
                    if (chosen != null) {
                        execChain(chosen, stopAt + listOfNotNull(doneTarget), depth + 1)
                    }
                    doneTarget
                }
                VisualNodeKind.SEQUENCE -> {
                    record(node, "sequence", depth)
                    val doneTarget = execTarget(node.id, "done")
                    val first = execTarget(node.id, "then0")
                    val second = execTarget(node.id, "then1")
                    if (first != null && !halted && !truncated) {
                        execChain(
                            first,
                            stopAt + listOfNotNull(second, doneTarget),
                            depth + 1,
                        )
                    }
                    if (second != null && !halted && !truncated) {
                        execChain(second, stopAt + listOfNotNull(doneTarget), depth + 1)
                    }
                    doneTarget
                }
                VisualNodeKind.FOR_LOOP -> {
                    val name = node.params["var"] ?: "i"
                    val from = inputValue(node, "from").asDouble()?.toInt() ?: 0
                    val to = inputValue(node, "to").asDouble()?.toInt() ?: from
                    val doneTarget = execTarget(node.id, "done")
                    val body = execTarget(node.id, "body")
                    var index = from
                    while (index < to && !halted && !truncated) {
                        variables[name] = DebugValue.Num(index.toDouble())
                        record(node, "for $name = $index", depth)
                        if (body != null) {
                            execChain(body, stopAt + listOfNotNull(doneTarget, node.id), depth + 1)
                        }
                        index++
                    }
                    if (from >= to) record(node, "for $name empty range", depth)
                    doneTarget
                }
                VisualNodeKind.WHILE_LOOP -> {
                    val doneTarget = execTarget(node.id, "done")
                    val body = execTarget(node.id, "body")
                    var iteration = 0
                    while (!halted && !truncated) {
                        val cond = inputValue(node, "cond").asBool() ?: false
                        record(node, "while ${if (cond) "body" else "done"} (#$iteration)", depth)
                        if (!cond) break
                        if (body != null) {
                            execChain(body, stopAt + listOfNotNull(doneTarget, node.id), depth + 1)
                        }
                        iteration++
                        if (iteration > maxSteps) {
                            truncated = true
                            break
                        }
                    }
                    doneTarget
                }
                else -> {
                    // Expression wired into exec flow: record and stop.
                    record(node, "unexpected ${node.kind.name} in exec flow", depth)
                    null
                }
            }

        private fun argValues(node: VisualNode): List<DebugValue> {
            val count = node.params["args"]?.toIntOrNull() ?: 0
            return (0 until count).map { inputValue(node, "arg$it") }
        }

        private fun inputValue(
            node: VisualNode,
            port: String,
        ): DebugValue {
            val link = graph.linkInto(node.id, port) ?: return DebugValue.Null
            val source = graph.node(link.fromNode) ?: return DebugValue.Null
            return evalExpression(source, depth = 0)
        }

        @Suppress("CyclomaticComplexMethod") // exhaustive per-node-kind dispatch
        private fun evalExpression(
            node: VisualNode,
            depth: Int,
        ): DebugValue {
            if (depth > MAX_EXPRESSION_DEPTH) return DebugValue.Null
            visited.add(node.id)
            visitCounts[node.id] = (visitCounts[node.id] ?: 0) + 1

            fun input(port: String): DebugValue {
                val link = graph.linkInto(node.id, port) ?: return DebugValue.Null
                val source = graph.node(link.fromNode) ?: return DebugValue.Null
                return evalExpression(source, depth + 1)
            }

            fun num(port: String): Double = input(port).asDouble() ?: 0.0

            fun bool(port: String): Boolean = input(port).asBool() ?: false
            return when (node.kind) {
                VisualNodeKind.LITERAL_INT,
                VisualNodeKind.LITERAL_FLOAT,
                -> DebugValue.Num(node.params["value"]?.toDoubleOrNull() ?: 0.0)
                VisualNodeKind.LITERAL_BOOL ->
                    DebugValue.Bool(node.params["value"] == "true")
                VisualNodeKind.LITERAL_STRING ->
                    DebugValue.Str(node.params["value"] ?: "")
                VisualNodeKind.GET_VAR ->
                    variables[node.params["var"] ?: ""] ?: DebugValue.Null
                VisualNodeKind.ADD -> DebugValue.Num(num("a") + num("b"))
                VisualNodeKind.SUBTRACT -> DebugValue.Num(num("a") - num("b"))
                VisualNodeKind.MULTIPLY -> DebugValue.Num(num("a") * num("b"))
                VisualNodeKind.DIVIDE -> {
                    val dividend = num("a")
                    val divisor = num("b")
                    if (divisor == 0.0) DebugValue.Null else DebugValue.Num(dividend / divisor)
                }
                VisualNodeKind.MODULO -> {
                    val dividend = num("a")
                    val divisor = num("b")
                    if (divisor == 0.0) DebugValue.Null else DebugValue.Num(dividend % divisor)
                }
                VisualNodeKind.COMPARE_GREATER -> DebugValue.Bool(num("a") > num("b"))
                VisualNodeKind.COMPARE_LESS -> DebugValue.Bool(num("a") < num("b"))
                VisualNodeKind.COMPARE_GREATER_EQUAL -> DebugValue.Bool(num("a") >= num("b"))
                VisualNodeKind.COMPARE_LESS_EQUAL -> DebugValue.Bool(num("a") <= num("b"))
                VisualNodeKind.COMPARE_EQUAL -> DebugValue.Bool(input("a") == input("b"))
                VisualNodeKind.COMPARE_NOT_EQUAL -> DebugValue.Bool(input("a") != input("b"))
                VisualNodeKind.LOGIC_AND -> DebugValue.Bool(bool("a") && bool("b"))
                VisualNodeKind.LOGIC_OR -> DebugValue.Bool(bool("a") || bool("b"))
                VisualNodeKind.LOGIC_NOT -> DebugValue.Bool(!bool("a"))
                VisualNodeKind.CONCAT ->
                    DebugValue.Str(
                        input("a").display().removeSurrounding("\"") +
                            input("b").display().removeSurrounding("\""),
                    )
                VisualNodeKind.CALL_EXPR -> DebugValue.Null
                else -> DebugValue.Null
            }
        }
    }
}

/** Watch readout at the current cursor: value plus change history. */
public data class DebugWatch(
    public val name: String,
    public val value: DebugValue,
    public val changeCount: Int,
    public val lastChangedAtStep: Int?,
)

/**
 * Stepping session over one [DebugReplay]: cursor, breakpoints,
 * watches. Rebuilding the replay (graph edited) keeps breakpoints
 * and watches, resets the cursor.
 */
public class VisualDebugSession(
    graph: VisualGraph,
    initialVariables: Map<String, DebugValue> = emptyMap(),
) {
    public var replay: DebugReplay = VisualDebugger.replay(graph, initialVariables)
        private set

    private var initialVariables: Map<String, DebugValue> = initialVariables
    private val breakpoints = LinkedHashMap<String, DebugBreakpoint>()
    private val watchNames = LinkedHashSet<String>()

    /** Index into the trace, -1 = before the first step. */
    public var cursor: Int = -1
        private set

    public val stepCount: Int get() = replay.stepCount
    public val isFinished: Boolean get() = cursor >= replay.trace.lastIndex && replay.trace.isNotEmpty()
    public val current: DebugTraceEntry? get() = replay.trace.getOrNull(cursor)

    public fun rebuild(graph: VisualGraph) {
        replay = VisualDebugger.replay(graph, initialVariables)
        cursor = -1
    }

    public fun setInitialVariables(values: Map<String, DebugValue>) {
        initialVariables = values
    }

    public fun reset() {
        cursor = -1
    }

    /** Advances one step; false when already at the end. */
    public fun step(): Boolean {
        if (cursor >= replay.trace.lastIndex) return false
        cursor++
        return true
    }

    public fun stepBack(): Boolean {
        if (cursor < 0) return false
        cursor--
        return true
    }

    public fun stepTo(index: Int): Boolean {
        if (index < -1 || index > replay.trace.lastIndex) return false
        cursor = index
        return true
    }

    /**
     * Advances until a breakpoint matches (condition checked against
     * the variables at that step) or the trace ends. Returns the
     * breakpoint hit, or null when the replay finished.
     */
    public fun runToBreakpoint(): DebugBreakpoint? {
        while (step()) {
            val entry = current ?: break
            val hit = breakpoints[entry.nodeId]
            if (hit != null && hit.matches(entry.variables)) return hit
        }
        return null
    }

    public fun toggleBreakpoint(nodeId: String): Boolean =
        if (nodeId in breakpoints) {
            breakpoints.remove(nodeId)
            false
        } else {
            breakpoints[nodeId] = DebugBreakpoint(nodeId)
            true
        }

    public fun setBreakpoint(breakpoint: DebugBreakpoint) {
        breakpoints[breakpoint.nodeId] = breakpoint
    }

    public fun removeBreakpoint(nodeId: String): Boolean = breakpoints.remove(nodeId) != null

    public fun clearBreakpoints() {
        breakpoints.clear()
    }

    public fun breakpoints(): List<DebugBreakpoint> = breakpoints.values.sortedBy { it.nodeId }

    public fun hasBreakpoint(nodeId: String): Boolean = nodeId in breakpoints

    /** Total hits of [nodeId] in the whole trace (condition-aware). */
    public fun hitCount(nodeId: String): Int {
        val breakpoint = breakpoints[nodeId] ?: return 0
        return replay.trace.count { it.nodeId == nodeId && breakpoint.matches(it.variables) }
    }

    public fun addWatch(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return false
        return watchNames.add(trimmed)
    }

    public fun removeWatch(name: String): Boolean = watchNames.remove(name.trim())

    public fun watchNames(): List<String> = watchNames.toList()

    /** Variables at the cursor (initial store before the first step). */
    public fun variablesAtCursor(): Map<String, DebugValue> = current?.variables ?: initialVariables

    /** Print output up to and including the cursor. */
    public fun outputAtCursor(): List<String> =
        replay.trace
            .take(cursor + 1)
            .mapNotNull { it.outputLine }

    public fun watches(): List<DebugWatch> =
        watchNames.map { name ->
            var previous: DebugValue = initialVariables[name] ?: DebugValue.Null
            var changes = 0
            var lastChange: Int? = null
            for (entry in replay.trace.take(cursor + 1)) {
                val value = entry.variables[name] ?: DebugValue.Null
                if (value != previous) {
                    changes++
                    lastChange = entry.index
                    previous = value
                }
            }
            DebugWatch(
                name = name,
                value = variablesAtCursor()[name] ?: DebugValue.Null,
                changeCount = changes,
                lastChangedAtStep = lastChange,
            )
        }

    /**
     * Evaluates a watch condition (`name op literal`) at the cursor;
     * null when the text does not parse, so the panel can mark it.
     */
    public fun evaluateWatch(condition: String): Boolean? = DebugCondition.evaluate(condition, variablesAtCursor())

    /** Every distinct value [name] took up to the cursor, in order. */
    public fun variableHistory(name: String): List<Pair<Int, DebugValue>> {
        val history = mutableListOf<Pair<Int, DebugValue>>()
        var previous: DebugValue? = initialVariables[name]
        if (previous != null) history.add(-1 to previous)
        for (entry in replay.trace.take(cursor + 1)) {
            val value = entry.variables[name] ?: continue
            if (value != previous) {
                history.add(entry.index to value)
                previous = value
            }
        }
        return history
    }

    /** Steps where [nodeId] executed, for jump-to-visit navigation. */
    public fun visitsOf(nodeId: String): List<Int> =
        replay.trace
            .filter { it.nodeId == nodeId }
            .map { it.index }

    /** Jumps to the next visit of [nodeId] after the cursor. */
    public fun stepToNextVisit(nodeId: String): Boolean {
        val next = visitsOf(nodeId).firstOrNull { it > cursor } ?: return false
        cursor = next
        return true
    }

    /** Trace window around the cursor for the panel (radius each way). */
    public fun traceWindow(radius: Int = 8): List<DebugTraceEntry> {
        if (replay.trace.isEmpty()) return emptyList()
        val centre = cursor.coerceAtLeast(0)
        val from = (centre - radius).coerceAtLeast(0)
        val to = (centre + radius).coerceAtMost(replay.trace.lastIndex)
        return replay.trace.subList(from, to + 1)
    }

    public fun encodeBreakpoints(): String = breakpoints.values.joinToString("\n") { it.encode() }

    public fun decodeBreakpoints(text: String): Int {
        var count = 0
        for (line in text.lines()) {
            val breakpoint = DebugBreakpoint.decode(line.trim()) ?: continue
            breakpoints[breakpoint.nodeId] = breakpoint
            count++
        }
        return count
    }

    /** Localised status line for the panel header. */
    public fun status(locale: StudioLocale): String =
        when {
            replay.trace.isEmpty() || cursor < 0 ->
                StudioStrings.text(
                    locale,
                    "debugger.notStarted",
                    mapOf("total" to replay.stepCount),
                )
            isFinished ->
                StudioStrings.text(
                    locale,
                    "debugger.finished",
                    mapOf("total" to replay.stepCount),
                )
            else ->
                StudioStrings.text(
                    locale,
                    "debugger.pausedAt",
                    mapOf(
                        "node" to (current?.nodeId ?: ""),
                        "step" to cursor + 1,
                        "total" to replay.stepCount,
                    ),
                )
        }
}
