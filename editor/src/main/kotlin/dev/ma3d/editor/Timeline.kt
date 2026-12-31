package dev.ma3d.editor

import kotlin.math.abs
import kotlin.math.max

/** Interpolation mode between keyframes. */
public enum class KeyInterpolation { STEP, LINEAR, SMOOTH, BEZIER }

/** One keyframe: time, value, tangents (for BEZIER) and outgoing interpolation. */
public data class Keyframe(
    public val timeSeconds: Double,
    public val value: Double,
    public val interpolation: KeyInterpolation = KeyInterpolation.SMOOTH,
    public val inTangent: Double = 0.0,
    public val outTangent: Double = 0.0,
)

/**
 * Animation curve over sorted keyframes: step/linear/Catmull-Rom smooth/
 * cubic-Hermite bezier evaluation, plus derivative and key editing operations.
 */
public class AnimationCurve(
    keyframes: List<Keyframe> = emptyList(),
) {
    private val keys: MutableList<Keyframe> = keyframes.sortedBy { it.timeSeconds }.toMutableList()

    public val keyCount: Int get() = keys.size

    public fun keyframes(): List<Keyframe> = keys.toList()

    public val durationSeconds: Double get() = keys.lastOrNull()?.timeSeconds ?: 0.0

    public fun addKey(keyframe: Keyframe) {
        val existing = keys.indexOfFirst { abs(it.timeSeconds - keyframe.timeSeconds) < 1e-9 }
        if (existing >= 0) {
            keys[existing] = keyframe
        } else {
            val insertAt = keys.indexOfFirst { it.timeSeconds > keyframe.timeSeconds }
            if (insertAt < 0) keys.add(keyframe) else keys.add(insertAt, keyframe)
        }
    }

    public fun removeKeyAt(timeSeconds: Double): Boolean {
        val index = keys.indexOfFirst { abs(it.timeSeconds - timeSeconds) < 1e-9 }
        if (index < 0) return false
        keys.removeAt(index)
        return true
    }

    public fun moveKey(
        fromTime: Double,
        toTime: Double,
    ): Boolean {
        val index = keys.indexOfFirst { abs(it.timeSeconds - fromTime) < 1e-9 }
        if (index < 0) return false
        val key = keys.removeAt(index)
        addKey(key.copy(timeSeconds = toTime))
        return true
    }

    public fun evaluate(timeSeconds: Double): Double {
        if (keys.isEmpty()) return 0.0
        if (timeSeconds <= keys.first().timeSeconds) return keys.first().value
        if (timeSeconds >= keys.last().timeSeconds) return keys.last().value
        val index = segmentIndex(timeSeconds)
        val a = keys[index]
        val b = keys[index + 1]
        val span = b.timeSeconds - a.timeSeconds
        val t = (timeSeconds - a.timeSeconds) / span
        return when (a.interpolation) {
            KeyInterpolation.STEP -> a.value
            KeyInterpolation.LINEAR -> a.value + (b.value - a.value) * t
            KeyInterpolation.SMOOTH -> {
                // Catmull-Rom with neighbors (clamped at the ends).
                val p0 = keys.getOrNull(index - 1)?.value ?: a.value
                val p3 = keys.getOrNull(index + 2)?.value ?: b.value
                catmullRom(p0, a.value, b.value, p3, t)
            }
            KeyInterpolation.BEZIER -> {
                // Cubic Hermite with explicit tangents (value/second).
                val m0 = a.outTangent * span
                val m1 = b.inTangent * span
                val t2 = t * t
                val t3 = t2 * t
                val h00 = 2 * t3 - 3 * t2 + 1
                val h10 = t3 - 2 * t2 + t
                val h01 = -2 * t3 + 3 * t2
                val h11 = t3 - t2
                h00 * a.value + h10 * m0 + h01 * b.value + h11 * m1
            }
        }
    }

    /** Numeric derivative (value/second), central difference. */
    public fun derivative(timeSeconds: Double): Double {
        val eps = 1e-4
        return (evaluate(timeSeconds + eps) - evaluate(timeSeconds - eps)) / (2 * eps)
    }

    /** Auto tangents: sets in/out tangents from neighboring keys (finite difference). */
    public fun computeAutoTangents() {
        for (i in keys.indices) {
            val prev = keys.getOrNull(i - 1)
            val next = keys.getOrNull(i + 1)
            val tangent =
                when {
                    prev != null && next != null ->
                        (next.value - prev.value) / (next.timeSeconds - prev.timeSeconds)
                    next != null -> (next.value - keys[i].value) / (next.timeSeconds - keys[i].timeSeconds)
                    prev != null -> (keys[i].value - prev.value) / (keys[i].timeSeconds - prev.timeSeconds)
                    else -> 0.0
                }
            keys[i] = keys[i].copy(inTangent = tangent, outTangent = tangent)
        }
    }

    /** Bakes the curve to [samples] evenly spaced values over its duration. */
    public fun bake(samples: Int): DoubleArray {
        require(samples >= 2) { "samples must be >= 2" }
        val duration = durationSeconds
        return DoubleArray(samples) { i -> evaluate(duration * i / (samples - 1)) }
    }

    /** Simplifies by removing keys whose removal changes the curve by < [epsilon]. */
    public fun simplified(epsilon: Double): AnimationCurve {
        if (keys.size <= 2) return AnimationCurve(keys)
        val result = AnimationCurve(listOf(keys.first(), keys.last()))
        // Greedy refinement: add the key with the worst error until within epsilon.
        val candidates = keys.subList(1, keys.size - 1).toMutableList()
        while (candidates.isNotEmpty()) {
            var worst: Keyframe? = null
            var worstError = 0.0
            for (candidate in candidates) {
                val error = abs(result.evaluate(candidate.timeSeconds) - candidate.value)
                if (error > worstError) {
                    worstError = error
                    worst = candidate
                }
            }
            if (worst == null || worstError <= epsilon) break
            result.addKey(worst)
            candidates.remove(worst)
        }
        return result
    }

    private fun segmentIndex(timeSeconds: Double): Int {
        var lo = 0
        var hi = keys.size - 1
        while (lo < hi - 1) {
            val mid = (lo + hi) / 2
            if (keys[mid].timeSeconds <= timeSeconds) lo = mid else hi = mid
        }
        return lo
    }

    private fun catmullRom(
        p0: Double,
        p1: Double,
        p2: Double,
        p3: Double,
        t: Double,
    ): Double {
        val t2 = t * t
        val t3 = t2 * t
        return 0.5 * (
            2 * p1 +
                (-p0 + p2) * t +
                (2 * p0 - 5 * p1 + 4 * p2 - p3) * t2 +
                (-p0 + 3 * p1 - 3 * p2 + p3) * t3
        )
    }
}

/** Cubic bezier easing curve (CSS-style control points), solved by Newton+bisection. */
public data class CubicBezierEasing(
    public val x1: Double,
    public val y1: Double,
    public val x2: Double,
    public val y2: Double,
) {
    init {
        require(x1 in 0.0..1.0 && x2 in 0.0..1.0) { "x control points must be in [0,1]" }
    }

    private fun sampleX(t: Double): Double {
        val u = 1 - t
        return 3 * u * u * t * x1 + 3 * u * t * t * x2 + t * t * t
    }

    private fun sampleY(t: Double): Double {
        val u = 1 - t
        return 3 * u * u * t * y1 + 3 * u * t * t * y2 + t * t * t
    }

    private fun sampleDerivativeX(t: Double): Double {
        val u = 1 - t
        return 3 * u * u * x1 + 6 * u * t * (x2 - x1) + 3 * t * t * (1 - x2)
    }

    public fun evaluate(x: Double): Double {
        val clamped = x.coerceIn(0.0, 1.0)
        var t = clamped
        repeat(8) {
            val error = sampleX(t) - clamped
            if (abs(error) < 1e-7) return sampleY(t)
            val derivative = sampleDerivativeX(t)
            if (abs(derivative) < 1e-7) return@repeat
            t = (t - error / derivative).coerceIn(0.0, 1.0)
        }
        var lo = 0.0
        var hi = 1.0
        repeat(24) {
            t = (lo + hi) / 2
            if (sampleX(t) < clamped) lo = t else hi = t
        }
        return sampleY((lo + hi) / 2)
    }

    public companion object {
        public val LINEAR: CubicBezierEasing = CubicBezierEasing(0.0, 0.0, 1.0, 1.0)
        public val EASE_IN_OUT: CubicBezierEasing = CubicBezierEasing(0.42, 0.0, 0.58, 1.0)
        public val EASE_OUT_BACK: CubicBezierEasing = CubicBezierEasing(0.34, 1.56, 0.64, 1.0)
    }
}

/** Standard easing functions (Penner) as pure functions of t in [0,1]. */
public object Easings {
    public fun linear(t: Double): Double = t

    public fun quadIn(t: Double): Double = t * t

    public fun quadOut(t: Double): Double = t * (2 - t)

    public fun quadInOut(t: Double): Double = if (t < 0.5) 2 * t * t else -1 + (4 - 2 * t) * t

    public fun cubicIn(t: Double): Double = t * t * t

    public fun cubicOut(t: Double): Double {
        val u = t - 1
        return u * u * u + 1
    }

    public fun sineInOut(t: Double): Double = -(kotlin.math.cos(Math.PI * t) - 1) / 2

    public fun bounceOut(t: Double): Double {
        val n1 = 7.5625
        val d1 = 2.75
        return when {
            t < 1 / d1 -> n1 * t * t
            t < 2 / d1 -> {
                val u = t - 1.5 / d1
                n1 * u * u + 0.75
            }
            t < 2.5 / d1 -> {
                val u = t - 2.25 / d1
                n1 * u * u + 0.9375
            }
            else -> {
                val u = t - 2.625 / d1
                n1 * u * u + 0.984375
            }
        }
    }

    public fun elasticOut(t: Double): Double {
        if (t == 0.0 || t == 1.0) return t
        val c4 = 2 * Math.PI / 3
        return Math.pow(2.0, -10 * t) * kotlin.math.sin((t * 10 - 0.75) * c4) + 1
    }

    public fun backOut(t: Double): Double {
        val c1 = 1.70158
        val c3 = c1 + 1
        val u = t - 1
        return 1 + c3 * u * u * u + c1 * u * u
    }
}

/** Timeline clip on a track: offset, duration, speed, looping, blend weight. */
public data class TimelineClip(
    public val name: String,
    public val startSeconds: Double,
    public val durationSeconds: Double,
    public val speed: Double = 1.0,
    public val loop: Boolean = false,
    public val weight: Double = 1.0,
) {
    init {
        require(durationSeconds > 0 && speed > 0) { "duration/speed must be positive" }
    }

    public val endSeconds: Double get() = startSeconds + durationSeconds

    /** Local clip time at timeline [timeSeconds], or null when inactive. */
    public fun localTimeAt(timeSeconds: Double): Double? {
        val elapsed = timeSeconds - startSeconds
        if (elapsed < 0) return null
        val scaled = elapsed * speed
        return when {
            loop -> scaled % durationSeconds
            scaled <= durationSeconds -> scaled
            else -> null
        }
    }

    public fun isActiveAt(timeSeconds: Double): Boolean = localTimeAt(timeSeconds) != null
}

/** One timeline track binding a property path to clips and/or a curve. */
public class TimelineTrack(
    public val propertyPath: String,
) {
    private val clips = mutableListOf<TimelineClip>()
    public var curve: AnimationCurve? = null

    public fun addClip(clip: TimelineClip) {
        clips.add(clip)
        clips.sortBy { it.startSeconds }
    }

    public fun clips(): List<TimelineClip> = clips.toList()

    public fun activeClipsAt(timeSeconds: Double): List<TimelineClip> = clips.filter { it.isActiveAt(timeSeconds) }

    /** Blended curve value weighted by active clips (curve sampled at local time). */
    public fun evaluate(timeSeconds: Double): Double? {
        val activeCurve = curve ?: return null
        val active = activeClipsAt(timeSeconds)
        if (active.isEmpty()) return null
        var weighted = 0.0
        var totalWeight = 0.0
        for (clip in active) {
            val local = clip.localTimeAt(timeSeconds) ?: continue
            weighted += activeCurve.evaluate(local) * clip.weight
            totalWeight += clip.weight
        }
        return if (totalWeight == 0.0) null else weighted / totalWeight
    }
}

/** Multi-track timeline with playhead, markers, loop region and snapping. */
public class Timeline(
    public var durationSeconds: Double = 10.0,
) {
    private val tracks = mutableListOf<TimelineTrack>()
    private val markers = sortedMapOf<Double, String>()

    public var playheadSeconds: Double = 0.0
        private set
    public var playing: Boolean = false
        private set
    public var loopStartSeconds: Double = 0.0
    public var loopEndSeconds: Double = durationSeconds
    public var loopEnabled: Boolean = false

    public fun addTrack(track: TimelineTrack): TimelineTrack {
        tracks.add(track)
        return track
    }

    public fun tracks(): List<TimelineTrack> = tracks.toList()

    public fun addMarker(
        timeSeconds: Double,
        label: String,
    ) {
        markers[timeSeconds] = label
    }

    public fun markers(): Map<Double, String> = markers.toMap()

    public fun seek(timeSeconds: Double) {
        playheadSeconds = timeSeconds.coerceIn(0.0, durationSeconds)
    }

    public fun play() {
        playing = true
    }

    public fun pause() {
        playing = false
    }

    /** Advances the playhead; wraps in the loop region, stops at the end. */
    public fun advance(dtSeconds: Double) {
        if (!playing) return
        playheadSeconds += dtSeconds
        if (loopEnabled && playheadSeconds >= loopEndSeconds) {
            val span = loopEndSeconds - loopStartSeconds
            playheadSeconds =
                if (span > 0) {
                    loopStartSeconds + (playheadSeconds - loopStartSeconds) % span
                } else {
                    loopStartSeconds
                }
        } else if (playheadSeconds >= durationSeconds) {
            playheadSeconds = durationSeconds
            playing = false
        }
    }

    /** Snaps [timeSeconds] to the nearest marker/clip edge within [threshold]. */
    public fun snap(
        timeSeconds: Double,
        thresholdSeconds: Double = 0.1,
    ): Double {
        var best = timeSeconds
        var bestDistance = thresholdSeconds
        val candidates = markers.keys.toMutableList()
        for (track in tracks) {
            for (clip in track.clips()) {
                candidates.add(clip.startSeconds)
                candidates.add(clip.endSeconds)
            }
        }
        for (candidate in candidates) {
            val distance = abs(candidate - timeSeconds)
            if (distance < bestDistance) {
                bestDistance = distance
                best = candidate
            }
        }
        return best
    }

    /** Evaluates every track at the playhead: property path -> value. */
    public fun evaluateAtPlayhead(): Map<String, Double> {
        val result = mutableMapOf<String, Double>()
        for (track in tracks) {
            track.evaluate(playheadSeconds)?.let { result[track.propertyPath] = it }
        }
        return result
    }

    /** Frame number at [fps] for the playhead, and timecode formatting. */
    public fun playheadFrame(fps: Double): Long = (playheadSeconds * fps).toLong()

    public fun timecode(fps: Double = 30.0): String {
        val totalFrames = playheadFrame(fps)
        val frames = totalFrames % fps.toLong()
        val totalSeconds = totalFrames / fps.toLong()
        val seconds = totalSeconds % 60
        val minutes = (totalSeconds / 60) % 60
        val hours = totalSeconds / 3600
        return "%02d:%02d:%02d:%02d".format(hours, minutes, seconds, frames)
    }
}

/** Value flowing through a material graph node. */
public sealed interface GraphValue {
    public data class Scalar(
        public val value: Double,
    ) : GraphValue

    public data class Vec3Value(
        public val x: Double,
        public val y: Double,
        public val z: Double,
    ) : GraphValue

    public fun asScalar(): Double =
        when (this) {
            is Scalar -> value
            is Vec3Value -> (x + y + z) / 3.0
        }

    public fun asVec3(): Vec3Value =
        when (this) {
            is Scalar -> Vec3Value(value, value, value)
            is Vec3Value -> this
        }
}

public enum class GraphNodeKind {
    CONSTANT,
    COLOR,
    ADD,
    MULTIPLY,
    MIX,
    CLAMP,
    POWER,
    SIN,
    FRESNEL,
    UV,
    NORMAL_Y,
    ROUGHNESS_OUT,
    ALBEDO_OUT,
    METALLIC_OUT,
    EMISSIVE_OUT,
}

/** One node in a material shader graph. Inputs reference other node ids. */
public data class GraphNode(
    public val id: Int,
    public val kind: GraphNodeKind,
    public val inputs: List<Int> = emptyList(),
    public val parameters: Map<String, Double> = emptyMap(),
)

/**
 * Material graph model: DAG validation (cycle detection), topological
 * evaluation against a shading context (uv, fresnel factor, normal), and
 * dead-node elimination. This evaluates on CPU; codegen to GLSL/WGSL is a
 * separate lane and is not claimed here.
 */
public class MaterialGraph {
    private val nodes = sortedMapOf<Int, GraphNode>()
    private var nextId: Int = 1

    public data class ShadingContext(
        public val u: Double = 0.0,
        public val v: Double = 0.0,
        public val fresnel: Double = 0.0,
        public val normalY: Double = 1.0,
    )

    public data class MaterialOutputs(
        public val albedo: GraphValue.Vec3Value,
        public val roughness: Double,
        public val metallic: Double,
        public val emissive: GraphValue.Vec3Value,
    )

    public fun addNode(
        kind: GraphNodeKind,
        inputs: List<Int> = emptyList(),
        parameters: Map<String, Double> = emptyMap(),
    ): Int {
        val id = nextId++
        nodes[id] = GraphNode(id, kind, inputs, parameters)
        return id
    }

    public fun node(id: Int): GraphNode? = nodes[id]

    public val nodeCount: Int get() = nodes.size

    public fun removeNode(id: Int): Boolean = nodes.remove(id) != null

    /** Connects [inputId] as input [slot] of [nodeId]; rejects cycles. */
    public fun connect(
        nodeId: Int,
        slot: Int,
        inputId: Int,
    ): Boolean {
        val node = nodes[nodeId] ?: return false
        if (inputId !in nodes) return false
        val newInputs = node.inputs.toMutableList()
        while (newInputs.size <= slot) newInputs.add(-1)
        newInputs[slot] = inputId
        val updated = node.copy(inputs = newInputs)
        val previous = nodes[nodeId]
        nodes[nodeId] = updated
        if (hasCycle()) {
            nodes[nodeId] = previous!!
            return false
        }
        return true
    }

    public fun hasCycle(): Boolean {
        val visiting = mutableSetOf<Int>()
        val visited = mutableSetOf<Int>()

        fun dfs(id: Int): Boolean {
            if (id in visiting) return true
            if (id in visited) return false
            visiting.add(id)
            val node = nodes[id]
            if (node != null) {
                for (input in node.inputs) {
                    if (input >= 0 && dfs(input)) return true
                }
            }
            visiting.remove(id)
            visited.add(id)
            return false
        }
        return nodes.keys.any { dfs(it) }
    }

    /** Topological order (inputs before dependents); throws on cycle. */
    public fun evaluationOrder(): List<Int> {
        require(!hasCycle()) { "material graph has a cycle" }
        val order = mutableListOf<Int>()
        val visited = mutableSetOf<Int>()

        fun visit(id: Int) {
            if (!visited.add(id)) return
            val node = nodes[id] ?: return
            for (input in node.inputs) {
                if (input >= 0) visit(input)
            }
            order.add(id)
        }
        for (id in nodes.keys) visit(id)
        return order
    }

    /** Nodes reachable from output nodes (the rest are dead and prunable). */
    public fun reachableFromOutputs(): Set<Int> {
        val outputs =
            nodes.values.filter {
                it.kind in
                    setOf(
                        GraphNodeKind.ALBEDO_OUT,
                        GraphNodeKind.ROUGHNESS_OUT,
                        GraphNodeKind.METALLIC_OUT,
                        GraphNodeKind.EMISSIVE_OUT,
                    )
            }
        val reachable = mutableSetOf<Int>()

        fun visit(id: Int) {
            if (!reachable.add(id)) return
            nodes[id]?.inputs?.forEach { if (it >= 0) visit(it) }
        }
        outputs.forEach { visit(it.id) }
        return reachable
    }

    public fun pruneDeadNodes(): Int {
        val reachable = reachableFromOutputs()
        val dead = nodes.keys.filter { it !in reachable }
        dead.forEach { nodes.remove(it) }
        return dead.size
    }

    public fun evaluate(context: ShadingContext = ShadingContext()): MaterialOutputs {
        val values = mutableMapOf<Int, GraphValue>()
        for (id in evaluationOrder()) {
            val node = nodes.getValue(id)

            fun input(slot: Int): GraphValue =
                node.inputs
                    .getOrNull(slot)
                    ?.takeIf { it >= 0 }
                    ?.let { values[it] }
                    ?: GraphValue.Scalar(0.0)
            values[id] =
                when (node.kind) {
                    GraphNodeKind.CONSTANT -> GraphValue.Scalar(node.parameters["value"] ?: 0.0)
                    GraphNodeKind.COLOR ->
                        GraphValue.Vec3Value(
                            node.parameters["r"] ?: 0.0,
                            node.parameters["g"] ?: 0.0,
                            node.parameters["b"] ?: 0.0,
                        )
                    GraphNodeKind.ADD -> {
                        val a = input(0).asVec3()
                        val b = input(1).asVec3()
                        GraphValue.Vec3Value(a.x + b.x, a.y + b.y, a.z + b.z)
                    }
                    GraphNodeKind.MULTIPLY -> {
                        val a = input(0).asVec3()
                        val b = input(1).asVec3()
                        GraphValue.Vec3Value(a.x * b.x, a.y * b.y, a.z * b.z)
                    }
                    GraphNodeKind.MIX -> {
                        val a = input(0).asVec3()
                        val b = input(1).asVec3()
                        val t = input(2).asScalar().coerceIn(0.0, 1.0)
                        GraphValue.Vec3Value(
                            a.x + (b.x - a.x) * t,
                            a.y + (b.y - a.y) * t,
                            a.z + (b.z - a.z) * t,
                        )
                    }
                    GraphNodeKind.CLAMP -> {
                        val lo = node.parameters["min"] ?: 0.0
                        val hi = node.parameters["max"] ?: 1.0
                        val v = input(0).asVec3()
                        GraphValue.Vec3Value(
                            v.x.coerceIn(lo, hi),
                            v.y.coerceIn(lo, hi),
                            v.z.coerceIn(lo, hi),
                        )
                    }
                    GraphNodeKind.POWER -> {
                        val exponent = node.parameters["exponent"] ?: 2.0
                        val v = input(0).asVec3()
                        GraphValue.Vec3Value(
                            Math.pow(max(v.x, 0.0), exponent),
                            Math.pow(max(v.y, 0.0), exponent),
                            Math.pow(max(v.z, 0.0), exponent),
                        )
                    }
                    GraphNodeKind.SIN ->
                        GraphValue.Scalar(
                            kotlin.math.sin(input(0).asScalar() * (node.parameters["frequency"] ?: 1.0)),
                        )
                    GraphNodeKind.FRESNEL -> GraphValue.Scalar(context.fresnel)
                    GraphNodeKind.UV -> GraphValue.Vec3Value(context.u, context.v, 0.0)
                    GraphNodeKind.NORMAL_Y -> GraphValue.Scalar(context.normalY)
                    GraphNodeKind.ALBEDO_OUT, GraphNodeKind.ROUGHNESS_OUT,
                    GraphNodeKind.METALLIC_OUT, GraphNodeKind.EMISSIVE_OUT,
                    -> input(0)
                }
        }

        fun output(kind: GraphNodeKind): GraphValue? = nodes.values.firstOrNull { it.kind == kind }?.let { values[it.id] }
        return MaterialOutputs(
            albedo =
                output(GraphNodeKind.ALBEDO_OUT)?.asVec3()
                    ?: GraphValue.Vec3Value(0.8, 0.8, 0.8),
            roughness = (output(GraphNodeKind.ROUGHNESS_OUT)?.asScalar() ?: 0.5).coerceIn(0.0, 1.0),
            metallic = (output(GraphNodeKind.METALLIC_OUT)?.asScalar() ?: 0.0).coerceIn(0.0, 1.0),
            emissive =
                output(GraphNodeKind.EMISSIVE_OUT)?.asVec3()
                    ?: GraphValue.Vec3Value(0.0, 0.0, 0.0),
        )
    }
}

/**
 * Branching undo tree: undo then a new edit creates a branch instead of
 * destroying the redo path (like Emacs undo-tree). States are snapshots of
 * a generic document value; navigation moves a cursor through the tree.
 */
public class UndoTree<T>(
    initial: T,
) {
    private class Node<T>(
        val state: T,
        val label: String,
        val parent: Node<T>?,
    ) {
        val children: MutableList<Node<T>> = mutableListOf()
        var activeChild: Int = -1
    }

    private val root: Node<T> = Node(initial, "initial", null)
    private var current: Node<T> = root

    public val currentState: T get() = current.state
    public val currentLabel: String get() = current.label
    public val canUndo: Boolean get() = current.parent != null
    public val canRedo: Boolean get() = current.children.isNotEmpty()
    public val branchCount: Int get() = countBranches(root)

    private fun countBranches(node: Node<T>): Int = max(0, node.children.size - 1) + node.children.sumOf { countBranches(it) }

    public fun push(
        state: T,
        label: String,
    ) {
        val node = Node(state, label, current)
        current.children.add(node)
        current.activeChild = current.children.size - 1
        current = node
    }

    public fun undo(): T? {
        val parent = current.parent ?: return null
        current = parent
        return current.state
    }

    /** Redo along the most recently taken branch. */
    public fun redo(): T? {
        if (current.children.isEmpty()) return null
        val index = if (current.activeChild in current.children.indices) current.activeChild else 0
        current = current.children[index]
        return current.state
    }

    /** Switches the active branch at the current node and redoes into it. */
    public fun redoBranch(childIndex: Int): T? {
        if (childIndex !in current.children.indices) return null
        current.activeChild = childIndex
        current = current.children[childIndex]
        return current.state
    }

    public fun childLabels(): List<String> = current.children.map { it.label }

    /** Labels from root to current (the active history path). */
    public fun historyPath(): List<String> {
        val path = mutableListOf<String>()
        var node: Node<T>? = current
        while (node != null) {
            path.add(node.label)
            node = node.parent
        }
        return path.reversed()
    }

    public val depth: Int get() = historyPath().size - 1

    /** Total nodes in the tree (all branches). */
    public fun totalNodes(): Int {
        fun count(node: Node<T>): Int = 1 + node.children.sumOf { count(it) }
        return count(root)
    }
}

/** Transactional editing: group operations, commit as one undo step or roll back. */
public class EditTransaction<T>(
    private val tree: UndoTree<T>,
    private var working: T,
) {
    private var finished: Boolean = false
    private val operationLabels = mutableListOf<String>()

    public val state: T get() = working

    public fun apply(
        label: String,
        transform: (T) -> T,
    ) {
        check(!finished) { "transaction already finished" }
        working = transform(working)
        operationLabels.add(label)
    }

    public fun commit(label: String? = null) {
        check(!finished) { "transaction already finished" }
        finished = true
        tree.push(working, label ?: operationLabels.joinToString(", ").ifEmpty { "edit" })
    }

    public fun rollback() {
        check(!finished) { "transaction already finished" }
        finished = true
        working = tree.currentState
    }
}
