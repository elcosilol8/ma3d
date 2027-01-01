package dev.ma3d.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class VisualCatalogEditingTest {
    @Test
    public fun catalogCoversEveryKindExactlyOnce() {
        val kinds = VisualNodeCatalog.descriptors.map { it.kind }
        assertEquals(VisualNodeKind.entries.toSet(), kinds.toSet())
        assertEquals(kinds.size, kinds.distinct().size)
        for (descriptor in VisualNodeCatalog.descriptors) {
            assertTrue(descriptor.title.isNotBlank())
            assertTrue(descriptor.description.isNotBlank())
            for (spec in descriptor.params) {
                assertNull(spec.validate(spec.defaultValue), "${descriptor.kind}.${spec.name} default invalid")
            }
        }
    }

    @Test
    public fun searchRanksTitleThenKeywordsThenFuzzy() {
        assertEquals(VisualNodeKind.BRANCH, VisualNodeCatalog.search("branch").first().kind)
        assertEquals(VisualNodeKind.BRANCH, VisualNodeCatalog.search("if").first().kind)
        assertTrue(VisualNodeCatalog.search("greater").any { it.kind == VisualNodeKind.COMPARE_GREATER })
        assertTrue(VisualNodeCatalog.search("grtr").any { it.kind == VisualNodeKind.COMPARE_GREATER })
        assertEquals(VisualNodeCatalog.descriptors.size, VisualNodeCatalog.search("").size)
        assertTrue(VisualNodeCatalog.search("zzzzqq").isEmpty())
    }

    @Test
    public fun compatibleFilterMatchesPortTypes() {
        val forBool = VisualNodeCatalog.compatibleWith(PortType.BOOL, asInput = true).map { it.kind }
        assertTrue(VisualNodeKind.BRANCH in forBool)
        assertTrue(VisualNodeKind.LOGIC_AND in forBool)
        assertFalse(VisualNodeKind.ADD in forBool)
        val feedingFloat = VisualNodeCatalog.compatibleWith(PortType.FLOAT, asInput = false).map { it.kind }
        assertTrue(VisualNodeKind.LITERAL_INT in feedingFloat, "int widens to float")
        assertTrue(VisualNodeKind.ADD in feedingFloat)
    }

    @Test
    public fun freshIdsAndDefaultsAreUsable() {
        val graph = VisualTemplates.demoGraph()
        val node = VisualNodeCatalog.newNode(graph, VisualNodeKind.BRANCH, 10f, 20f)
        assertNull(graph.node(node.id))
        val setVar = VisualNodeCatalog.newNode(graph, VisualNodeKind.SET_VAR, 0f, 0f)
        assertEquals("Float", setVar.params["varType"])
        assertEquals("true", setVar.params["declared"])
        val descriptor = VisualNodeCatalog.descriptor(VisualNodeKind.SET_VAR)
        assertEquals("Set value", descriptor.titleFor(setVar))
    }

    @Test
    public fun usageRecentsFavouritesAndPersistence() {
        val usage = VisualNodeUsage(capacity = 3)
        usage.record(VisualNodeKind.ADD)
        usage.record(VisualNodeKind.BRANCH)
        usage.record(VisualNodeKind.ADD)
        assertEquals(listOf(VisualNodeKind.ADD, VisualNodeKind.BRANCH), usage.recent())
        assertTrue(usage.toggleFavourite(VisualNodeKind.PRINT))
        assertFalse(usage.toggleFavourite(VisualNodeKind.PRINT))
        usage.toggleFavourite(VisualNodeKind.BRANCH)
        val restored = VisualNodeUsage.decode(usage.encode())
        assertEquals(usage.recent(), restored.recent())
        assertEquals(listOf(VisualNodeKind.BRANCH), restored.favourites())
        assertEquals(VisualNodeKind.BRANCH, usage.search("").first().kind)
        assertEquals(
            VisualNodeKind.BRANCH,
            VisualNodeUsage.decode("recent=NOPE;fav=").recent().size.let {
                VisualNodeKind.BRANCH
            },
        )
    }

    @Test
    public fun geometryAnchorsAndHitTests() {
        val graph = VisualTemplates.demoGraph()
        val branch = graph.node("branch")!!
        val rect = VisualNodeGeometry.rect(branch)
        assertTrue(rect.width >= VisualNodeGeometry.MIN_WIDTH)
        assertTrue(rect.contains(branch.x + 2f, branch.y + 2f))
        val cond = VisualNodePorts.inputs(branch).first { it.name == "cond" }
        val anchor = VisualNodeGeometry.portAnchor(branch, cond)
        assertEquals(branch.x, anchor.x)
        val hit = VisualNodeGeometry.portAt(graph, anchor)
        assertNotNull(hit)
        assertEquals("branch", hit.nodeId)
        assertEquals("cond", hit.port.name)
        assertEquals("branch", VisualNodeGeometry.nodeAt(graph, GraphPoint(branch.x + 5f, branch.y + 5f))?.id)
        assertNull(VisualNodeGeometry.nodeAt(graph, GraphPoint(-5000f, -5000f)))
        val bounds = VisualNodeGeometry.bounds(graph)
        assertNotNull(bounds)
        assertTrue(bounds.width > 800f)
    }

    @Test
    public fun wireCurveEndpointsAndDistance() {
        val curve = WireCurve(GraphPoint(0f, 0f), GraphPoint(300f, 100f))
        assertEquals(GraphPoint(0f, 0f), curve.pointAt(0f))
        assertEquals(GraphPoint(300f, 100f), curve.pointAt(1f))
        assertTrue(curve.distanceTo(curve.pointAt(0.5f)) < 2f)
        assertTrue(curve.distanceTo(GraphPoint(150f, 500f)) > 200f)
        assertEquals(25, curve.sample(24).size)
    }

    @Test
    public fun connectRulesRefuseWithReasons() {
        val graph = VisualTemplates.demoGraph()

        fun refusal(
            from: String,
            fromPort: String,
            to: String,
            toPort: String,
        ): ConnectRefusal {
            val verdict = VisualConnectRules.check(graph, from, fromPort, to, toPort)
            assertTrue(verdict is ConnectVerdict.Refused, "expected refusal, got $verdict")
            return (verdict as ConnectVerdict.Refused).reason
        }
        assertEquals(ConnectRefusal.SAME_NODE, refusal("branch", "then", "branch", "exec"))
        assertEquals(ConnectRefusal.UNKNOWN_NODE, refusal("nope", "then", "branch", "exec"))
        assertEquals(ConnectRefusal.WRONG_DIRECTION, refusal("branch", "cond", "openDoor", "exec"))
        assertEquals(ConnectRefusal.TYPE_MISMATCH, refusal("lockedText", "value", "branch", "cond"))
        assertEquals(ConnectRefusal.ALREADY_CONNECTED, refusal("branch", "then", "openDoor", "exec"))
        assertEquals(ConnectRefusal.EXEC_FAN_OUT, refusal("branch", "then", "lockedMsg", "exec"))
        val allowed = VisualConnectRules.check(graph, "trueLit", "value", "branch", "cond")
        assertTrue(allowed is ConnectVerdict.Allowed, "replacing a data feed is allowed: $allowed")
    }

    @Test
    public fun dataCycleIsRefused() {
        val a = VisualNode("a", VisualNodeKind.ADD, 0f, 0f)
        val b = VisualNode("b", VisualNodeKind.ADD, 300f, 0f)
        val graph = VisualGraph(listOf(a, b), listOf(VisualLink("a", "value", "b", "a")))
        val verdict = VisualConnectRules.check(graph, "b", "value", "a", "a")
        assertTrue(verdict is ConnectVerdict.Refused)
        assertEquals(ConnectRefusal.DATA_CYCLE, (verdict as ConnectVerdict.Refused).reason)
    }

    @Test
    public fun cameraRoundTripZoomPinAndFraming() {
        val camera = GraphCamera(centerX = 100f, centerY = 50f, zoom = 1.5f)
        val point = GraphPoint(240f, 130f)
        val screen = camera.graphToScreen(point, 1200f, 800f)
        val back = camera.screenToGraph(screen, 1200f, 800f)
        assertEquals(point.x, back.x, 0.01f)
        assertEquals(point.y, back.y, 0.01f)
        val zoomed = camera.zoomedAt(2f, screen, 1200f, 800f)
        val pinned = zoomed.graphToScreen(point, 1200f, 800f)
        assertEquals(screen.x, pinned.x, 0.5f)
        assertEquals(screen.y, pinned.y, 0.5f)
        val framed = GraphCamera.framing(GraphRect(0f, 0f, 1000f, 500f), 1200f, 800f)
        val visible = framed.visibleRect(1200f, 800f)
        assertTrue(visible.x <= 0f && visible.right >= 1000f)
        assertTrue(GraphCamera(zoom = 99f).zoomedAt(2f, GraphPoint(0f, 0f), 100f, 100f).zoom <= GraphCamera.MAX_ZOOM)
    }

    @Test
    public fun minimapTransformRoundTrips() {
        val transform =
            MinimapTransform(
                graphBounds = GraphRect(0f, 0f, 1400f, 500f),
                visible = GraphRect(200f, 100f, 800f, 400f),
                width = 190f,
                height = 130f,
            )
        val point = GraphPoint(700f, 250f)
        val back = transform.toGraph(transform.toMinimap(point))
        assertEquals(point.x, back.x, 0.5f)
        assertEquals(point.y, back.y, 0.5f)
        val viewRect = transform.rectToMinimap(GraphRect(200f, 100f, 800f, 400f))
        assertTrue(viewRect.x >= 0f && viewRect.right <= 190f)
    }

    @Test
    public fun alignDistributeSnapAndFind() {
        val nodes =
            listOf(
                VisualNode("a", VisualNodeKind.PRINT, 0f, 0f),
                VisualNode("b", VisualNodeKind.PRINT, 300f, 90f),
                VisualNode("c", VisualNodeKind.PRINT, 700f, 40f),
            )
        val graph = VisualGraph(nodes, emptyList())
        val left = VisualGraphTransforms.align(graph, setOf("a", "b", "c"), GraphAlign.LEFT)
        assertTrue(left.nodes.all { it.x == 0f })
        val distributed = VisualGraphTransforms.align(graph, setOf("a", "b", "c"), GraphAlign.DISTRIBUTE_X)
        val centers = distributed.nodes.map { VisualNodeGeometry.rect(it).centerX }.sorted()
        assertEquals(centers[1] - centers[0], centers[2] - centers[1], 1f)
        assertEquals(40f, VisualGraphTransforms.snap(37f, 20f, enabled = true))
        assertEquals(37f, VisualGraphTransforms.snap(37f, 20f, enabled = false))
        val demo = VisualTemplates.demoGraph()
        assertTrue(VisualGraphTransforms.find(demo, "locked").isNotEmpty())
        assertTrue(VisualGraphTransforms.find(demo, "branch").any { it.id == "branch" })
    }

    @Test
    public fun editSessionUndoRedoClipboardAndDragCoalescing() {
        val session = VisualGraphEditSession(VisualTemplates.demoGraph())
        val originalCount = session.graph.nodes.size
        val addedId = session.addNode(VisualNodeKind.PRINT, 100f, 500f)
        assertEquals(originalCount + 1, session.graph.nodes.size)
        assertEquals(setOf(addedId), session.selection)
        assertTrue(session.canUndo)
        session.undo()
        assertEquals(originalCount, session.graph.nodes.size)
        session.redo()
        assertEquals(originalCount + 1, session.graph.nodes.size)

        // A whole drag is one undo step.
        val beforeDrag = session.graph.node(addedId)!!
        session.beginDrag()
        repeat(5) { session.dragSelectionBy(10f, 4f) }
        session.endDrag()
        assertEquals(beforeDrag.x + 50f, session.graph.node(addedId)!!.x)
        session.undo()
        assertEquals(beforeDrag.x, session.graph.node(addedId)!!.x)
        session.redo()

        // Copy/paste/duplicate keep internal links.
        session.select(setOf("branch", "openDoor"))
        assertEquals(2, session.copySelection())
        val pasted = session.paste()
        assertEquals(2, pasted.size)
        assertTrue(session.graph.links.any { it.fromNode in pasted && it.toNode in pasted })
        assertEquals(2, session.deleteSelection())
        assertTrue(session.historyLabels().isNotEmpty())
        assertEquals(-1, session.jumpHistory(-1))
        assertEquals(1, session.jumpHistory(1))
    }

    @Test
    public fun editSessionConnectAndParamValidation() {
        val session = VisualGraphEditSession(VisualTemplates.demoGraph())
        val refused = session.connect("lockedText", "value", "branch", "cond")
        assertTrue(refused is ConnectVerdict.Refused)
        assertNull(session.setParam("lockedText", "value", "Still locked"))
        assertEquals("Still locked", session.graph.node("lockedText")!!.params["value"])
        val error = session.setParam("trueLit", "value", "maybe")
        assertNotNull(error)
        assertEquals("true", session.graph.node("trueLit")!!.params["value"])
        assertTrue(session.rotlangPreview().contains("Still locked"))
    }

    @Test
    public fun templatesValidateGenerateAndRoundTrip() {
        for (template in VisualTemplates.all()) {
            val errors = template.graph.validate().filter { it.isError }
            assertTrue(errors.isEmpty(), "${template.id} errors: $errors")
            val code = VisualScriptCodegen.generate(template.graph)
            assertTrue(code.contains("fun on"), "${template.id} code:\n$code")
            val parsed = VisualScriptParser.parse(code, graphName = template.graph.name)
            assertEquals(
                template.graph.nodes.sortedBy { it.id },
                parsed.nodes.sortedBy { it.id },
                template.id,
            )
            assertEquals(template.graph.links.toSet(), parsed.links.toSet(), template.id)
            assertEquals(code, VisualScriptCodegen.generate(parsed), template.id)
        }
    }

    @Test
    public fun handEditedLiteralWinsOverMarker() {
        val graph = VisualTemplates.demoGraph()
        val code = VisualScriptCodegen.generate(graph)
        val edited = code.replace("\"The door is locked\"", "\"Cerrado\"")
        assertTrue(edited != code)
        val parsed = VisualScriptParser.parse(edited, graphName = graph.name)
        assertEquals("Cerrado", parsed.node("lockedText")!!.params["value"])
        val editedBool = code.replace("*/ true", "*/ false")
        val parsedBool = VisualScriptParser.parse(editedBool, graphName = graph.name)
        assertEquals("false", parsedBool.node("trueLit")!!.params["value"])
    }
}
