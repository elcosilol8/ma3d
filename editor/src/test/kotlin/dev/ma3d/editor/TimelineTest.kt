package dev.ma3d.editor

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class TimelineTest {
    @Test
    public fun curveInterpolationModes() {
        val linear =
            AnimationCurve(
                listOf(
                    Keyframe(0.0, 0.0, KeyInterpolation.LINEAR),
                    Keyframe(2.0, 10.0, KeyInterpolation.LINEAR),
                ),
            )
        assertEquals(5.0, linear.evaluate(1.0), 1e-9)
        assertEquals(0.0, linear.evaluate(-1.0), 1e-9)
        assertEquals(10.0, linear.evaluate(99.0), 1e-9)
        assertEquals(5.0, linear.derivative(1.0), 1e-3)

        val step =
            AnimationCurve(
                listOf(
                    Keyframe(0.0, 1.0, KeyInterpolation.STEP),
                    Keyframe(1.0, 2.0, KeyInterpolation.STEP),
                ),
            )
        assertEquals(1.0, step.evaluate(0.99), 1e-9)
        assertEquals(2.0, step.evaluate(1.0), 1e-9)

        val smooth =
            AnimationCurve(
                listOf(
                    Keyframe(0.0, 0.0),
                    Keyframe(1.0, 1.0),
                    Keyframe(2.0, 0.0),
                    Keyframe(3.0, 1.0),
                ),
            )
        assertEquals(1.0, smooth.evaluate(1.0), 1e-9)
        val baked = smooth.bake(31)
        assertEquals(31, baked.size)

        val bezier =
            AnimationCurve(
                listOf(
                    Keyframe(0.0, 0.0, KeyInterpolation.BEZIER, outTangent = 0.0),
                    Keyframe(1.0, 1.0, KeyInterpolation.BEZIER, inTangent = 0.0),
                ),
            )
        assertEquals(0.5, bezier.evaluate(0.5), 1e-9)
        assertTrue(bezier.evaluate(0.25) < 0.25, "ease-in shape")
    }

    @Test
    public fun curveEditingAndSimplification() {
        val curve = AnimationCurve()
        for (i in 0..20) {
            curve.addKey(Keyframe(i * 0.5, kotlin.math.sin(i * 0.5), KeyInterpolation.LINEAR))
        }
        assertEquals(21, curve.keyCount)
        val simplified = curve.simplified(0.05)
        assertTrue(simplified.keyCount < 21, "simplified: ${simplified.keyCount}")
        for (i in 0..40) {
            val t = i * 0.25
            assertTrue(abs(simplified.evaluate(t) - curve.evaluate(t)) < 0.15)
        }
        assertTrue(curve.removeKeyAt(5.0))
        assertTrue(curve.moveKey(4.5, 4.6))
    }

    @Test
    public fun easingFunctions() {
        assertEquals(0.5, CubicBezierEasing.EASE_IN_OUT.evaluate(0.5), 1e-6)
        assertEquals(0.0, CubicBezierEasing.EASE_IN_OUT.evaluate(0.0), 1e-9)
        assertEquals(1.0, CubicBezierEasing.EASE_IN_OUT.evaluate(1.0), 1e-9)
        assertTrue(CubicBezierEasing.EASE_OUT_BACK.evaluate(0.7) > 1.0)
        assertEquals(1.0, Easings.bounceOut(1.0), 1e-9)
        assertEquals(0.0, Easings.elasticOut(0.0), 1e-9)
        assertEquals(1.0, Easings.backOut(1.0), 1e-9)
        assertEquals(0.5, Easings.sineInOut(0.5), 1e-9)
    }

    @Test
    public fun timelinePlaybackLoopAndSnap() {
        val timeline = Timeline(durationSeconds = 10.0)
        val track = timeline.addTrack(TimelineTrack("player.position.y"))
        track.curve =
            AnimationCurve(
                listOf(Keyframe(0.0, 0.0, KeyInterpolation.LINEAR), Keyframe(2.0, 4.0)),
            )
        track.addClip(TimelineClip("jump", startSeconds = 1.0, durationSeconds = 2.0))
        timeline.addMarker(5.0, "midpoint")
        assertEquals(5.0, timeline.snap(5.05, 0.1), 1e-9)
        assertEquals(1.0, timeline.snap(0.95, 0.1), 1e-9)

        timeline.seek(2.0)
        val values = timeline.evaluateAtPlayhead()
        assertEquals(2.0, values.getValue("player.position.y"), 1e-9)

        timeline.loopEnabled = true
        timeline.loopStartSeconds = 0.0
        timeline.loopEndSeconds = 4.0
        timeline.seek(3.9)
        timeline.play()
        timeline.advance(0.3)
        assertTrue(timeline.playheadSeconds < 0.3, "wrapped: ${timeline.playheadSeconds}")
        assertTrue(timeline.timecode(30.0).startsWith("00:00:00:"))
    }

    @Test
    public fun materialGraphEvaluation() {
        val graph = MaterialGraph()
        val red = graph.addNode(GraphNodeKind.COLOR, parameters = mapOf("r" to 1.0, "g" to 0.0, "b" to 0.0))
        val blue = graph.addNode(GraphNodeKind.COLOR, parameters = mapOf("r" to 0.0, "g" to 0.0, "b" to 1.0))
        val fresnel = graph.addNode(GraphNodeKind.FRESNEL)
        val mix = graph.addNode(GraphNodeKind.MIX, inputs = listOf(red, blue, fresnel))
        val albedoOut = graph.addNode(GraphNodeKind.ALBEDO_OUT, inputs = listOf(mix))
        val roughConst = graph.addNode(GraphNodeKind.CONSTANT, parameters = mapOf("value" to 0.35))
        graph.addNode(GraphNodeKind.ROUGHNESS_OUT, inputs = listOf(roughConst))
        val dead = graph.addNode(GraphNodeKind.CONSTANT, parameters = mapOf("value" to 9.0))

        val outputs = graph.evaluate(MaterialGraph.ShadingContext(fresnel = 0.25))
        assertEquals(0.75, outputs.albedo.x, 1e-9)
        assertEquals(0.25, outputs.albedo.z, 1e-9)
        assertEquals(0.35, outputs.roughness, 1e-9)
        assertEquals(1, graph.pruneDeadNodes())
        assertTrue(graph.node(dead) == null)
        assertTrue(graph.node(albedoOut) != null)

        // Cycle rejection.
        val a = graph.addNode(GraphNodeKind.ADD)
        val b = graph.addNode(GraphNodeKind.ADD, inputs = listOf(a))
        assertTrue(!graph.connect(a, 0, b))
        assertTrue(!graph.hasCycle())
    }

    @Test
    public fun undoTreeBranching() {
        val tree = UndoTree("v0")
        tree.push("v1", "edit1")
        tree.push("v2", "edit2")
        assertEquals("v2", tree.currentState)
        assertEquals("v1", tree.undo())
        // New edit after undo creates a branch instead of destroying v2.
        tree.push("v2-alt", "edit2-alt")
        assertEquals(1, tree.branchCount)
        assertEquals("v1", tree.undo())
        assertEquals(listOf("edit2", "edit2-alt"), tree.childLabels())
        assertEquals("v2", tree.redoBranch(0))
        assertEquals("v1", tree.undo())
        assertEquals("v2-alt", tree.redoBranch(1))
        assertEquals(listOf("initial", "edit1", "edit2-alt"), tree.historyPath())
        assertTrue(tree.totalNodes() >= 4)
    }

    @Test
    public fun editTransactionCommitRollback() {
        val tree = UndoTree(listOf(1, 2))
        val transaction = EditTransaction(tree, tree.currentState)
        transaction.apply("add 3") { it + 3 }
        transaction.apply("add 4") { it + 4 }
        transaction.commit()
        assertEquals(listOf(1, 2, 3, 4), tree.currentState)
        assertEquals(listOf(1, 2), tree.undo())

        val aborted = EditTransaction(tree, tree.currentState)
        aborted.apply("add 99") { it + 99 }
        aborted.rollback()
        assertEquals(listOf(1, 2), tree.currentState)
    }
}
