package dev.ma3d.editor

import java.security.MessageDigest

/*
 * Visual <-> Rotlang round-trip depth (wave 8).
 *
 * Emanuel's rule: visual nodes generate Rotlang, one path, no parallel
 * scripting system and no AI in Studio. Wave 6/7 shipped the generator
 * and the parser for the canonical subset. This file is the trust layer
 * around them:
 *
 * - [VisualRoundTrip.verify] proves generate -> parse -> generate is a
 *   fixed point for a concrete graph and reports exactly where it is
 *   not, instead of the panel claiming "up to date" on faith.
 * - [VisualGraphDiff] names what changed between two graphs (nodes,
 *   params, layout, links) so undo history and hot reload can show a
 *   human diff rather than "graph changed".
 * - [VisualSyncSession] is the two-way editing state machine: graph
 *   edits regenerate the text, text edits re-parse into the graph, and
 *   editing both sides since the last sync is a *conflict* the user
 *   resolves explicitly — never a silent overwrite.
 * - [VisualGraphMetrics] measures complexity (cyclomatic, nesting,
 *   variable usage) from the graph structure for the panel header.
 */

/** One node whose params or layout changed between two graphs. */
public data class VisualNodeChange(
    public val nodeId: String,
    public val kind: VisualNodeKind,
    public val paramChanges: Map<String, Pair<String?, String?>>,
    public val movedBy: Float,
)

/** Structural difference between two visual graphs, keyed by node id. */
public data class VisualGraphDiff(
    public val addedNodeIds: List<String>,
    public val removedNodeIds: List<String>,
    public val changedNodes: List<VisualNodeChange>,
    public val addedLinks: List<VisualLink>,
    public val removedLinks: List<VisualLink>,
) {
    public val isEmpty: Boolean
        get() =
            addedNodeIds.isEmpty() &&
                removedNodeIds.isEmpty() &&
                changedNodes.isEmpty() &&
                addedLinks.isEmpty() &&
                removedLinks.isEmpty()

    /** Total number of individual changes (history badge). */
    public val changeCount: Int
        get() =
            addedNodeIds.size + removedNodeIds.size + changedNodes.size +
                addedLinks.size + removedLinks.size

    /** Localised one-line summary. */
    public fun summary(locale: StudioLocale): String =
        StudioStrings.text(
            locale,
            "visualSync.diffSummary",
            mapOf(
                "added" to addedNodeIds.size,
                "removed" to removedNodeIds.size,
                "changed" to changedNodes.size,
                "links" to addedLinks.size + removedLinks.size,
            ),
        )
}

/** Outcome of proving the round trip for one graph. */
public data class RoundTripResult(
    public val graphName: String,
    public val generatedText: String,
    public val reparsedGraph: VisualGraph?,
    public val regeneratedText: String?,
    public val diff: VisualGraphDiff?,
    public val error: String?,
) {
    /** True when generate/parse/generate is an exact fixed point. */
    public val isExact: Boolean
        get() = error == null && diff != null && diff.isEmpty && generatedText == regeneratedText

    /** Localised verdict for the panel status line. */
    public fun verdict(locale: StudioLocale): String =
        when {
            error != null ->
                StudioStrings.text(locale, "visualSync.roundTripError", mapOf("error" to error))
            isExact -> StudioStrings.text(locale, "visualSync.roundTripExact")
            else ->
                StudioStrings.text(
                    locale,
                    "visualSync.roundTripDrift",
                    mapOf("count" to (diff?.changeCount ?: 0)),
                )
        }
}

/** Complexity and usage measurements over one graph. */
public data class VisualGraphMetrics(
    public val nodeCount: Int,
    public val linkCount: Int,
    public val eventCount: Int,
    public val statementCount: Int,
    public val expressionCount: Int,
    public val branchCount: Int,
    public val loopCount: Int,
    public val cyclomaticComplexity: Int,
    public val maxExecDepth: Int,
    public val unreachableStatements: List<String>,
    public val variablesDeclared: List<String>,
    public val variablesRead: List<String>,
    public val variablesWrittenNeverRead: List<String>,
    public val variablesReadNeverWritten: List<String>,
    public val nodesByKind: Map<VisualNodeKind, Int>,
    public val issueCount: Int,
    public val errorCount: Int,
) {
    /** Deterministic fingerprint of structure + params (not layout). */
    public fun fingerprintOf(graph: VisualGraph): String = VisualRoundTrip.fingerprint(graph)
}

/** Diff, verify, fingerprint and metrics over visual graphs. */
@Suppress("TooManyFunctions") // one round-trip surface
public object VisualRoundTrip {
    /** Structural diff; layout-only moves count as changed nodes. */
    public fun diff(
        before: VisualGraph,
        after: VisualGraph,
    ): VisualGraphDiff {
        val beforeById = before.nodes.associateBy { it.id }
        val afterById = after.nodes.associateBy { it.id }
        val added = (afterById.keys - beforeById.keys).sorted()
        val removed = (beforeById.keys - afterById.keys).sorted()
        val changed = mutableListOf<VisualNodeChange>()
        for (id in (beforeById.keys intersect afterById.keys).sorted()) {
            val old = beforeById.getValue(id)
            val new = afterById.getValue(id)
            val paramChanges = sortedMapOf<String, Pair<String?, String?>>()
            for (key in (old.params.keys + new.params.keys).sorted()) {
                if (old.params[key] != new.params[key]) {
                    paramChanges[key] = old.params[key] to new.params[key]
                }
            }
            val dx = new.x - old.x
            val dy = new.y - old.y
            val movedBy = kotlin.math.sqrt(dx * dx + dy * dy)
            if (paramChanges.isNotEmpty() || movedBy > 0.01f || old.kind != new.kind) {
                changed += VisualNodeChange(id, new.kind, paramChanges, movedBy)
            }
        }
        val beforeLinks = before.links.toSet()
        val afterLinks = after.links.toSet()
        return VisualGraphDiff(
            addedNodeIds = added,
            removedNodeIds = removed,
            changedNodes = changed,
            addedLinks = (afterLinks - beforeLinks).sortedWith(linkComparator),
            removedLinks = (beforeLinks - afterLinks).sortedWith(linkComparator),
        )
    }

    private val linkComparator: Comparator<VisualLink> =
        compareBy<VisualLink> { it.fromNode }
            .thenBy { it.fromPort }
            .thenBy { it.toNode }
            .thenBy { it.toPort }

    /**
     * Generates Rotlang for [graph], parses it back and regenerates.
     * Generation or parse failures are captured in [RoundTripResult.error]
     * rather than thrown, so the panel can show them inline.
     */
    public fun verify(graph: VisualGraph): RoundTripResult {
        val generated =
            try {
                VisualScriptCodegen.generate(graph)
            } catch (e: IllegalArgumentException) {
                return RoundTripResult(graph.name, "", null, null, null, e.message ?: "codegen failed")
            }
        val reparsed =
            try {
                VisualScriptParser.parse(generated, graph.name)
            } catch (e: Exception) {
                return RoundTripResult(graph.name, generated, null, null, null, e.message ?: "parse failed")
            }
        val regenerated =
            try {
                VisualScriptCodegen.generate(reparsed)
            } catch (e: IllegalArgumentException) {
                return RoundTripResult(graph.name, generated, reparsed, null, diff(graph, reparsed), e.message)
            }
        return RoundTripResult(
            graphName = graph.name,
            generatedText = generated,
            reparsedGraph = reparsed,
            regeneratedText = regenerated,
            diff = diff(graph, reparsed),
            error = null,
        )
    }

    /**
     * Verifies hand-edited [text]: parse, regenerate, and diff the
     * regenerated text against the input line by line. Returns the
     * parsed graph plus the first differing line, if any.
     */
    public fun verifyText(
        text: String,
        graphName: String = "VisualScript",
    ): TextRoundTripResult {
        val graph =
            try {
                VisualScriptParser.parse(text, graphName)
            } catch (e: Exception) {
                return TextRoundTripResult(null, null, null, e.message ?: "parse failed")
            }
        val regenerated =
            try {
                VisualScriptCodegen.generate(graph)
            } catch (e: IllegalArgumentException) {
                return TextRoundTripResult(graph, null, null, e.message)
            }
        val inputLines = text.lines()
        val outputLines = regenerated.lines()
        var firstDifference: Int? = null
        for (index in 0 until maxOf(inputLines.size, outputLines.size)) {
            if (inputLines.getOrNull(index) != outputLines.getOrNull(index)) {
                firstDifference = index + 1
                break
            }
        }
        return TextRoundTripResult(graph, regenerated, firstDifference, null)
    }

    /**
     * SHA-256 fingerprint over canonical structure: sorted nodes (id,
     * kind, sorted params) and sorted links. Layout is excluded, so
     * dragging a node does not change the fingerprint; any semantic
     * edit does. This is the hot-reload / dirty check.
     */
    public fun fingerprint(graph: VisualGraph): String {
        val canonical = StringBuilder()
        canonical.append(graph.name).append('\n')
        for (node in graph.nodes.sortedBy { it.id }) {
            canonical.append(node.id).append(':').append(node.kind.name)
            for ((key, value) in node.params.toSortedMap()) {
                canonical
                    .append(' ')
                    .append(key)
                    .append('=')
                    .append(value)
            }
            canonical.append('\n')
        }
        for (link in graph.links.sortedWith(linkComparator)) {
            canonical
                .append(link.fromNode)
                .append('.')
                .append(link.fromPort)
                .append("->")
                .append(link.toNode)
                .append('.')
                .append(link.toPort)
                .append('\n')
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toString().toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /** Complexity/usage metrics; see [VisualGraphMetrics]. */
    public fun metrics(graph: VisualGraph): VisualGraphMetrics {
        val reachable = graph.execReachable()
        val declared = sortedSetOf<String>()
        val read = sortedSetOf<String>()
        val written = sortedSetOf<String>()
        for (node in graph.nodes) {
            when (node.kind) {
                VisualNodeKind.SET_VAR -> {
                    node.params["var"]?.let { name ->
                        written += name
                        if (node.params["declared"] == "true") declared += name
                    }
                }
                VisualNodeKind.GET_VAR -> node.params["var"]?.let { read += it }
                VisualNodeKind.FOR_LOOP ->
                    node.params["var"]?.let {
                        declared += it
                        written += it
                    }
                else -> Unit
            }
        }
        val branches = graph.nodes.count { it.kind == VisualNodeKind.BRANCH }
        val loops =
            graph.nodes.count {
                it.kind == VisualNodeKind.FOR_LOOP || it.kind == VisualNodeKind.WHILE_LOOP
            }
        val issues = graph.validate()
        return VisualGraphMetrics(
            nodeCount = graph.nodes.size,
            linkCount = graph.links.size,
            eventCount = graph.events().size,
            statementCount = graph.nodes.count { it.kind.isStatement },
            expressionCount = graph.nodes.count { it.kind.isExpression },
            branchCount = branches,
            loopCount = loops,
            // McCabe over the exec graph: decisions + 1 per event entry.
            cyclomaticComplexity = branches + loops + maxOf(1, graph.events().size),
            maxExecDepth = maxExecDepth(graph),
            unreachableStatements =
                graph.nodes
                    .filter { it.kind.isStatement && it.id !in reachable }
                    .map { it.id }
                    .sorted(),
            variablesDeclared = declared.toList(),
            variablesRead = read.toList(),
            variablesWrittenNeverRead = (written - read).sorted(),
            variablesReadNeverWritten = (read - written - declared).sorted(),
            nodesByKind =
                graph.nodes
                    .groupingBy { it.kind }
                    .eachCount()
                    .toSortedMap(compareBy { it.ordinal }),
            issueCount = issues.size,
            errorCount = issues.count { it.isError },
        )
    }

    /** Longest exec chain from any event, cycle-safe. */
    public fun maxExecDepth(graph: VisualGraph): Int {
        val memo = HashMap<String, Int>()

        fun depth(
            nodeId: String,
            visiting: Set<String>,
        ): Int {
            memo[nodeId]?.let { return it }
            if (nodeId in visiting) return 0
            val node = graph.node(nodeId) ?: return 0
            val execOutputs =
                VisualNodePorts
                    .outputs(node)
                    .filter { it.type == PortType.EXEC }
                    .mapNotNull { port -> graph.linkFrom(nodeId, port.name)?.toNode }
            val result =
                if (execOutputs.isEmpty()) {
                    1
                } else {
                    1 + execOutputs.maxOf { depth(it, visiting + nodeId) }
                }
            memo[nodeId] = result
            return result
        }
        return graph.events().maxOfOrNull { depth(it.id, emptySet()) } ?: 0
    }

    /**
     * Renames variable [from] to [to] across every node that declares,
     * writes or reads it. Returns the new graph and the touched ids;
     * refuses blank or colliding names by returning the input unchanged
     * with an empty touched list.
     */
    public fun renameVariable(
        graph: VisualGraph,
        from: String,
        to: String,
    ): Pair<VisualGraph, List<String>> {
        val target = to.trim()
        if (target.isEmpty() || from == target) return graph to emptyList()
        val existing =
            graph.nodes
                .mapNotNull { node ->
                    when (node.kind) {
                        VisualNodeKind.SET_VAR, VisualNodeKind.GET_VAR, VisualNodeKind.FOR_LOOP ->
                            node.params["var"]
                        else -> null
                    }
                }.toSet()
        if (target in existing) return graph to emptyList()
        val touched = mutableListOf<String>()
        val nodes =
            graph.nodes.map { node ->
                val usesVariable =
                    node.kind in
                        setOf(
                            VisualNodeKind.SET_VAR,
                            VisualNodeKind.GET_VAR,
                            VisualNodeKind.FOR_LOOP,
                        ) &&
                        node.params["var"] == from
                if (usesVariable) {
                    touched += node.id
                    node.copy(params = node.params + ("var" to target))
                } else {
                    node
                }
            }
        if (touched.isEmpty()) return graph to emptyList()
        return VisualGraph(nodes, graph.links, graph.name) to touched.sorted()
    }
}

/** Outcome of [VisualRoundTrip.verifyText]. */
public data class TextRoundTripResult(
    public val graph: VisualGraph?,
    public val regeneratedText: String?,
    public val firstDifferingLine: Int?,
    public val error: String?,
) {
    public val isCanonical: Boolean get() = error == null && firstDifferingLine == null
}

/** Which side of a [VisualSyncSession] the user edited since last sync. */
public enum class VisualSyncState {
    IN_SYNC,
    GRAPH_DIRTY,
    TEXT_DIRTY,
    CONFLICT,
    TEXT_INVALID,
}

/**
 * Two-way graph/text editing session with explicit conflict handling.
 *
 * Invariant: [syncedText] is the last text both sides agreed on.
 * Graph edits move to GRAPH_DIRTY (text regenerates on demand), text
 * edits move to TEXT_DIRTY (graph re-parses on demand), and editing
 * the other side before syncing is a CONFLICT that only
 * [resolveKeepingGraph] / [resolveKeepingText] can leave. Invalid text
 * is TEXT_INVALID with the parser's message; the graph is untouched.
 */
public class VisualSyncSession(
    initialGraph: VisualGraph,
) {
    public var graph: VisualGraph = initialGraph
        private set

    public var text: String = ""
        private set

    public var state: VisualSyncState = VisualSyncState.IN_SYNC
        private set

    public var lastError: String? = null
        private set

    private var syncedFingerprint: String = VisualRoundTrip.fingerprint(initialGraph)
    private var syncedText: String = ""

    init {
        val result = VisualRoundTrip.verify(initialGraph)
        if (result.error == null) {
            text = result.generatedText
            syncedText = text
        } else {
            lastError = result.error
            state = VisualSyncState.TEXT_INVALID
        }
    }

    /** True when the graph fingerprint differs from the synced one. */
    public val graphChangedSinceSync: Boolean
        get() = VisualRoundTrip.fingerprint(graph) != syncedFingerprint

    /** True when the text differs from the last agreed text. */
    public val textChangedSinceSync: Boolean get() = text != syncedText

    /** Applies a graph edit (canvas operation). */
    public fun editGraph(next: VisualGraph) {
        graph = next
        state =
            when {
                textChangedSinceSync && graphChangedSinceSync -> VisualSyncState.CONFLICT
                graphChangedSinceSync -> VisualSyncState.GRAPH_DIRTY
                textChangedSinceSync -> VisualSyncState.TEXT_DIRTY
                else -> VisualSyncState.IN_SYNC
            }
    }

    /** Applies a text edit (Rotlang pane). Never parses implicitly. */
    public fun editText(next: String) {
        text = next
        state =
            when {
                textChangedSinceSync && graphChangedSinceSync -> VisualSyncState.CONFLICT
                textChangedSinceSync -> VisualSyncState.TEXT_DIRTY
                graphChangedSinceSync -> VisualSyncState.GRAPH_DIRTY
                else -> VisualSyncState.IN_SYNC
            }
    }

    /**
     * Regenerates text from the graph and marks both sides synced.
     * Refuses in CONFLICT (returns false) so an explicit resolution is
     * required; codegen errors land in [lastError] as TEXT_INVALID.
     */
    public fun syncFromGraph(): Boolean {
        if (state == VisualSyncState.CONFLICT) return false
        val result = VisualRoundTrip.verify(graph)
        if (result.error != null) {
            lastError = result.error
            state = VisualSyncState.TEXT_INVALID
            return false
        }
        text = result.generatedText
        syncedText = text
        syncedFingerprint = VisualRoundTrip.fingerprint(graph)
        lastError = null
        state = VisualSyncState.IN_SYNC
        return true
    }

    /**
     * Parses the text into the graph and marks both sides synced.
     * Refuses in CONFLICT; parse errors keep the old graph and report
     * TEXT_INVALID with the parser message.
     */
    public fun syncFromText(): Boolean {
        if (state == VisualSyncState.CONFLICT) return false
        val result = VisualRoundTrip.verifyText(text, graph.name)
        val parsed = result.graph
        if (result.error != null || parsed == null) {
            lastError = result.error ?: "parse failed"
            state = VisualSyncState.TEXT_INVALID
            return false
        }
        graph = parsed
        syncedText = text
        syncedFingerprint = VisualRoundTrip.fingerprint(graph)
        lastError = null
        state = VisualSyncState.IN_SYNC
        return true
    }

    /** Conflict resolution: graph wins, text regenerates. */
    public fun resolveKeepingGraph(): Boolean {
        state = VisualSyncState.GRAPH_DIRTY
        return syncFromGraph()
    }

    /** Conflict resolution: text wins, graph re-parses. */
    public fun resolveKeepingText(): Boolean {
        state = VisualSyncState.TEXT_DIRTY
        return syncFromText()
    }

    /** Localised status line for the panel header. */
    public fun statusLine(locale: StudioLocale): String =
        StudioStrings.text(
            locale,
            when (state) {
                VisualSyncState.IN_SYNC -> "visualSync.inSync"
                VisualSyncState.GRAPH_DIRTY -> "visualSync.graphDirty"
                VisualSyncState.TEXT_DIRTY -> "visualSync.textDirty"
                VisualSyncState.CONFLICT -> "visualSync.conflict"
                VisualSyncState.TEXT_INVALID -> "visualSync.textInvalid"
            },
            mapOf("error" to (lastError ?: "")),
        )
}
