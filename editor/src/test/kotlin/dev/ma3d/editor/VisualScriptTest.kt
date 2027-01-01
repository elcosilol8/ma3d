package dev.ma3d.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class VisualScriptTest {
    private fun sampleGraph(): VisualGraph {
        val nodes =
            listOf(
                VisualNode("e1", VisualNodeKind.EVENT_START, 0f, 0f, mapOf("name" to "onStart")),
                VisualNode(
                    "s1",
                    VisualNodeKind.SET_VAR,
                    260f,
                    0f,
                    mapOf("var" to "score", "varType" to "Int", "declared" to "true"),
                ),
                VisualNode("l1", VisualNodeKind.LITERAL_INT, 0f, 120f, mapOf("value" to "0")),
                VisualNode("b1", VisualNodeKind.BRANCH, 520f, 0f),
                VisualNode("c1", VisualNodeKind.COMPARE_GREATER, 260f, 120f),
                VisualNode(
                    "g1",
                    VisualNodeKind.GET_VAR,
                    0f,
                    240f,
                    mapOf("var" to "score", "varType" to "Int"),
                ),
                VisualNode("l2", VisualNodeKind.LITERAL_INT, 120f, 240f, mapOf("value" to "10")),
                VisualNode("p1", VisualNodeKind.PRINT, 780f, 0f),
                VisualNode("l3", VisualNodeKind.LITERAL_STRING, 520f, 120f, mapOf("value" to "win")),
                VisualNode("p2", VisualNodeKind.PRINT, 780f, 140f),
                VisualNode("l4", VisualNodeKind.LITERAL_STRING, 520f, 260f, mapOf("value" to "keep going")),
                VisualNode("f1", VisualNodeKind.FOR_LOOP, 1040f, 0f, mapOf("var" to "i")),
                VisualNode("l5", VisualNodeKind.LITERAL_INT, 780f, 280f, mapOf("value" to "0")),
                VisualNode("l6", VisualNodeKind.LITERAL_INT, 900f, 280f, mapOf("value" to "3")),
                VisualNode(
                    "call1",
                    VisualNodeKind.CALL,
                    1300f,
                    0f,
                    mapOf("function" to "spawnEnemy", "args" to "1"),
                ),
                VisualNode(
                    "g2",
                    VisualNodeKind.GET_VAR,
                    1040f,
                    140f,
                    mapOf("var" to "i", "varType" to "Int"),
                ),
                VisualNode("r1", VisualNodeKind.RETURN, 1560f, 0f),
            )
        val links =
            listOf(
                VisualLink("e1", "then", "s1", "exec"),
                VisualLink("l1", "value", "s1", "value"),
                VisualLink("s1", "then", "b1", "exec"),
                VisualLink("c1", "value", "b1", "cond"),
                VisualLink("g1", "value", "c1", "a"),
                VisualLink("l2", "value", "c1", "b"),
                VisualLink("b1", "then", "p1", "exec"),
                VisualLink("l3", "value", "p1", "value"),
                VisualLink("b1", "else", "p2", "exec"),
                VisualLink("l4", "value", "p2", "value"),
                VisualLink("b1", "done", "f1", "exec"),
                VisualLink("l5", "value", "f1", "from"),
                VisualLink("l6", "value", "f1", "to"),
                VisualLink("f1", "body", "call1", "exec"),
                VisualLink("g2", "value", "call1", "arg0"),
                VisualLink("f1", "done", "r1", "exec"),
            )
        return VisualGraph(nodes, links, name = "Player")
    }

    @Test
    public fun graphValidatesAndGeneratesRotlang() {
        val graph = sampleGraph()
        val issues = graph.validate()
        assertTrue(issues.none { it.isError }, "issues: $issues")
        val code = VisualScriptCodegen.generate(graph)
        assertTrue(code.contains("fun onStart()"))
        assertTrue(code.contains("var score: Int ="))
        assertTrue(code.contains("if ("))
        assertTrue(code.contains("for (i in"))
        assertTrue(code.contains("spawnEnemy("))
    }

    @Test
    public fun roundTripGraphCodeGraphCode() {
        val graph = sampleGraph()
        val code = VisualScriptCodegen.generate(graph)
        val parsed = VisualScriptParser.parse(code, graphName = "Player")
        assertEquals(
            graph.nodes.sortedBy { it.id },
            parsed.nodes.sortedBy { it.id },
        )
        assertEquals(
            graph.links.toSet(),
            parsed.links.toSet(),
        )
        assertEquals(code, VisualScriptCodegen.generate(parsed))
    }

    @Test
    public fun sequenceAndWhileRoundTrip() {
        val nodes =
            listOf(
                VisualNode("e1", VisualNodeKind.EVENT_TICK, 0f, 0f, mapOf("name" to "onTick")),
                VisualNode("seq1", VisualNodeKind.SEQUENCE, 200f, 0f),
                VisualNode("p1", VisualNodeKind.PRINT, 400f, 0f),
                VisualNode("l1", VisualNodeKind.LITERAL_STRING, 200f, 120f, mapOf("value" to "a")),
                VisualNode("p2", VisualNodeKind.PRINT, 400f, 140f),
                VisualNode("l2", VisualNodeKind.LITERAL_STRING, 200f, 260f, mapOf("value" to "b")),
                VisualNode("w1", VisualNodeKind.WHILE_LOOP, 600f, 0f),
                VisualNode("lb", VisualNodeKind.LITERAL_BOOL, 400f, 280f, mapOf("value" to "false")),
                VisualNode("p3", VisualNodeKind.PRINT, 800f, 0f),
                VisualNode("l3", VisualNodeKind.LITERAL_STRING, 600f, 140f, mapOf("value" to "never")),
            )
        val links =
            listOf(
                VisualLink("e1", "then", "seq1", "exec"),
                VisualLink("seq1", "then0", "p1", "exec"),
                VisualLink("l1", "value", "p1", "value"),
                VisualLink("seq1", "then1", "p2", "exec"),
                VisualLink("l2", "value", "p2", "value"),
                VisualLink("seq1", "done", "w1", "exec"),
                VisualLink("lb", "value", "w1", "cond"),
                VisualLink("w1", "body", "p3", "exec"),
                VisualLink("l3", "value", "p3", "value"),
            )
        val graph = VisualGraph(nodes, links, name = "Ticker")
        val code = VisualScriptCodegen.generate(graph)
        val parsed = VisualScriptParser.parse(code, graphName = "Ticker")
        assertEquals(graph.nodes.sortedBy { it.id }, parsed.nodes.sortedBy { it.id })
        assertEquals(graph.links.toSet(), parsed.links.toSet())
        assertEquals(code, VisualScriptCodegen.generate(parsed))
    }

    @Test
    public fun validationCatchesTypeMismatchAndDeadCode() {
        val nodes =
            listOf(
                VisualNode("e1", VisualNodeKind.EVENT_START, 0f, 0f, mapOf("name" to "onStart")),
                VisualNode("b1", VisualNodeKind.BRANCH, 200f, 0f),
                VisualNode("l1", VisualNodeKind.LITERAL_STRING, 0f, 120f, mapOf("value" to "not a bool")),
                VisualNode("orphan", VisualNodeKind.PRINT, 400f, 300f),
                VisualNode("l2", VisualNodeKind.LITERAL_STRING, 200f, 420f, mapOf("value" to "x")),
            )
        val links =
            listOf(
                VisualLink("e1", "then", "b1", "exec"),
                VisualLink("l1", "value", "b1", "cond"),
                VisualLink("l2", "value", "orphan", "value"),
            )
        val graph = VisualGraph(nodes, links)
        val issues = graph.validate()
        assertTrue(issues.any { it.isError && it.problem.contains("type mismatch") }, issues.toString())
        assertTrue(issues.any { !it.isError && it.problem.contains("not reachable") })
        assertFailsWith<IllegalArgumentException> { VisualScriptCodegen.generate(graph) }
    }

    @Test
    public fun parserRejectsHandWrittenCodeOutsideSubset() {
        val error =
            assertFailsWith<VisualScriptParseException> {
                VisualScriptParser.parse("fun onStart() { // @e1 EVENT_START 0.0 0.0 name=onStart\n    val x = computeThing()\n}\n")
            }
        assertEquals(2, error.line)
    }

    @Test
    public fun editingOperationsAndAutoLayout() {
        val graph = sampleGraph()
        val moved = graph.movedNode("p1", 999f, 888f)
        assertEquals(999f, moved.node("p1")!!.x)
        assertEquals(780f, graph.node("p1")!!.x)
        val removed = graph.withoutNode("p1")
        assertTrue(removed.node("p1") == null)
        assertTrue(removed.links.none { it.fromNode == "p1" || it.toNode == "p1" })
        val (pasted, mapping) = graph.pasteSubgraph(graph, setOf("p1", "l3"), idPrefix = "copy")
        assertEquals(2, mapping.size)
        assertTrue(pasted.nodes.size == graph.nodes.size + 2)
        val laidOut = graph.autoLayout()
        assertTrue(laidOut.node("e1")!!.x < laidOut.node("s1")!!.x)
        assertTrue(graph.execReachable().contains("call1"))
        assertTrue(graph.dataDependencies("b1").containsAll(setOf("c1", "g1", "l2")))
    }

    @Test
    public fun expressionKindsGenerate() {
        val nodes =
            listOf(
                VisualNode("e1", VisualNodeKind.EVENT_START, 0f, 0f, mapOf("name" to "onStart")),
                VisualNode(
                    "s1",
                    VisualNodeKind.SET_VAR,
                    200f,
                    0f,
                    mapOf("var" to "label", "varType" to "String", "declared" to "true"),
                ),
                VisualNode("cat", VisualNodeKind.CONCAT, 0f, 120f),
                VisualNode("l1", VisualNodeKind.LITERAL_STRING, 0f, 240f, mapOf("value" to "hp: ")),
                VisualNode(
                    "call",
                    VisualNodeKind.CALL_EXPR,
                    120f,
                    240f,
                    mapOf("function" to "toString", "args" to "1"),
                ),
                VisualNode("add", VisualNodeKind.ADD, 120f, 360f),
                VisualNode("f1", VisualNodeKind.LITERAL_FLOAT, 0f, 480f, mapOf("value" to "1.5")),
                VisualNode("f2", VisualNodeKind.LITERAL_FLOAT, 120f, 480f, mapOf("value" to "2.5")),
            )
        val links =
            listOf(
                VisualLink("e1", "then", "s1", "exec"),
                VisualLink("cat", "value", "s1", "value"),
                VisualLink("l1", "value", "cat", "a"),
                VisualLink("call", "value", "cat", "b"),
                VisualLink("add", "value", "call", "arg0"),
                VisualLink("f1", "value", "add", "a"),
                VisualLink("f2", "value", "add", "b"),
            )
        val graph = VisualGraph(nodes, links, name = "Label")
        val code = VisualScriptCodegen.generate(graph)
        val parsed = VisualScriptParser.parse(code, graphName = "Label")
        assertEquals(code, VisualScriptCodegen.generate(parsed))
        assertEquals(graph.links.toSet(), parsed.links.toSet())
    }
}
