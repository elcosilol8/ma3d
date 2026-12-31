package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Executable material graph, animation timeline model, deterministic
 * play-in-editor simulation and scene HTML export. All pure model code:
 * the graph evaluates on CPU (preview thumbnails, tests) and emits GLSL
 * for the renderer; play mode steps a fixed-timestep world that can be
 * snapshotted, hashed and replayed bit-exactly.
 */
public data class Rgba(
    public val r: Float,
    public val g: Float,
    public val b: Float,
    public val a: Float = 1f,
) {
    public fun clamped(): Rgba = Rgba(r.coerceIn(0f, 1f), g.coerceIn(0f, 1f), b.coerceIn(0f, 1f), a.coerceIn(0f, 1f))

    public operator fun plus(other: Rgba): Rgba = Rgba(r + other.r, g + other.g, b + other.b, a + other.a)

    public operator fun times(scale: Float): Rgba = Rgba(r * scale, g * scale, b * scale, a * scale)

    public fun mix(
        other: Rgba,
        t: Float,
    ): Rgba {
        val k = t.coerceIn(0f, 1f)
        return Rgba(r + (other.r - r) * k, g + (other.g - g) * k, b + (other.b - b) * k, a + (other.a - a) * k)
    }

    public fun luminance(): Float = 0.2126f * r + 0.7152f * g + 0.0722f * b

    public fun toHex(): String {
        fun byte(v: Float): String = (v.coerceIn(0f, 1f) * 255f).toInt().toString(16).padStart(2, '0')
        return "#" + byte(r) + byte(g) + byte(b)
    }

    public companion object {
        public val WHITE: Rgba = Rgba(1f, 1f, 1f)
        public val BLACK: Rgba = Rgba(0f, 0f, 0f)
    }
}

public enum class MaterialNodeKind {
    CONSTANT_COLOR,
    CONSTANT_SCALAR,
    UV,
    TIME,
    TEXTURE_SAMPLE,
    ADD,
    MULTIPLY,
    MIX,
    POWER,
    FRESNEL,
    NOISE,
    NORMAL_MAP,
    PBR_OUTPUT,
}

public data class MaterialNode(
    public val id: String,
    public val kind: MaterialNodeKind,
    public val color: Rgba = Rgba.WHITE,
    public val scalar: Float = 0f,
    public val textureName: String = "",
    public val x: Float = 0f,
    public val y: Float = 0f,
) {
    init {
        require(id.isNotBlank()) { "material node id must not be blank" }
        require(scalar.isFinite()) { "scalar must be finite" }
    }

    /** Input socket names in order; empty for sources. */
    public fun inputs(): List<String> =
        when (kind) {
            MaterialNodeKind.CONSTANT_COLOR, MaterialNodeKind.CONSTANT_SCALAR,
            MaterialNodeKind.UV, MaterialNodeKind.TIME, MaterialNodeKind.TEXTURE_SAMPLE,
            -> emptyList()
            MaterialNodeKind.ADD, MaterialNodeKind.MULTIPLY, MaterialNodeKind.POWER -> listOf("a", "b")
            MaterialNodeKind.MIX -> listOf("a", "b", "t")
            MaterialNodeKind.FRESNEL, MaterialNodeKind.NOISE, MaterialNodeKind.NORMAL_MAP -> listOf("in")
            MaterialNodeKind.PBR_OUTPUT -> listOf("albedo", "metallic", "roughness", "normal", "emission")
        }
}

public data class MaterialLink(
    public val fromNode: String,
    public val toNode: String,
    public val toInput: String,
)

/** Surface shading result of evaluating a graph at one point. */
public data class PbrSurface(
    public val albedo: Rgba,
    public val metallic: Float,
    public val roughness: Float,
    public val normal: Vec3,
    public val emission: Rgba,
)

/** Inputs the CPU evaluator needs; texture sampling is injected. */
public class MaterialEvalContext(
    public val uv: Vec3 = Vec3.ZERO,
    public val timeSeconds: Float = 0f,
    public val viewDotNormal: Float = 1f,
    public val sampler: (String, Float, Float) -> Rgba = { _, _, _ -> Rgba(1f, 0f, 1f) },
)

/**
 * Directed material graph with validation (unknown sockets, duplicate
 * links, cycles, exactly one output), topological CPU evaluation with
 * memoisation, dead-node pruning report and GLSL fragment emission.
 */
public class ExecutableMaterialGraph {
    private val nodes: LinkedHashMap<String, MaterialNode> = LinkedHashMap()
    private val links: MutableList<MaterialLink> = mutableListOf()

    public fun addNode(node: MaterialNode): MaterialNode {
        require(node.id !in nodes) { "duplicate material node: ${node.id}" }
        nodes[node.id] = node
        return node
    }

    public fun removeNode(id: String): Boolean {
        if (nodes.remove(id) == null) return false
        links.removeAll { it.fromNode == id || it.toNode == id }
        return true
    }

    public fun node(id: String): MaterialNode? = nodes[id]

    public fun nodes(): List<MaterialNode> = nodes.values.toList()

    public fun links(): List<MaterialLink> = links.toList()

    public fun connect(
        fromNode: String,
        toNode: String,
        toInput: String,
    ): MaterialLink {
        val from = nodes[fromNode] ?: throw IllegalArgumentException("unknown node: $fromNode")
        val to = nodes[toNode] ?: throw IllegalArgumentException("unknown node: $toNode")
        require(from.kind != MaterialNodeKind.PBR_OUTPUT) { "PBR output has no outgoing socket" }
        require(toInput in to.inputs()) { "node $toNode (${to.kind}) has no input '$toInput'" }
        require(links.none { it.toNode == toNode && it.toInput == toInput }) {
            "input $toNode.$toInput already connected"
        }
        val link = MaterialLink(fromNode, toNode, toInput)
        links.add(link)
        if (hasCycle()) {
            links.remove(link)
            throw IllegalArgumentException("link $fromNode -> $toNode.$toInput would create a cycle")
        }
        return link
    }

    public fun disconnect(
        toNode: String,
        toInput: String,
    ): Boolean = links.removeAll { it.toNode == toNode && it.toInput == toInput }

    public fun outputNode(): MaterialNode? = nodes.values.singleOrNull { it.kind == MaterialNodeKind.PBR_OUTPUT }

    public fun validate(): List<String> {
        val problems = mutableListOf<String>()
        val outputs = nodes.values.count { it.kind == MaterialNodeKind.PBR_OUTPUT }
        if (outputs != 1) problems.add("graph must have exactly one PBR output, has $outputs")
        if (hasCycle()) problems.add("graph contains a cycle")
        for (link in links) {
            if (link.fromNode !in nodes) problems.add("link from missing node ${link.fromNode}")
            if (link.toNode !in nodes) problems.add("link to missing node ${link.toNode}")
        }
        return problems
    }

    public fun hasCycle(): Boolean {
        val state = HashMap<String, Int>()

        fun visit(id: String): Boolean {
            state[id] = 1
            for (link in links.filter { it.fromNode == id }) {
                val s = state[link.toNode] ?: 0
                if (s == 1) return true
                if (s == 0 && visit(link.toNode)) return true
            }
            state[id] = 2
            return false
        }
        return nodes.keys.any { (state[it] ?: 0) == 0 && visit(it) }
    }

    /** Nodes not reachable from the output (candidates for pruning). */
    public fun deadNodes(): List<String> {
        val output = outputNode() ?: return nodes.keys.toList()
        val live = HashSet<String>()

        fun mark(id: String) {
            if (!live.add(id)) return
            for (link in links.filter { it.toNode == id }) mark(link.fromNode)
        }
        mark(output.id)
        return nodes.keys.filter { it !in live }
    }

    /** Topological order (dependencies first), deterministic by insertion. */
    public fun evaluationOrder(): List<MaterialNode> {
        val out = mutableListOf<MaterialNode>()
        val done = HashSet<String>()

        fun visit(id: String) {
            if (!done.add(id)) return
            for (link in links.filter { it.toNode == id }) visit(link.fromNode)
            nodes[id]?.let { out.add(it) }
        }
        for (id in nodes.keys) visit(id)
        return out
    }

    /** Evaluates the surface at one point. Unconnected inputs use defaults. */
    public fun evaluate(context: MaterialEvalContext = MaterialEvalContext()): PbrSurface {
        val problems = validate()
        require(problems.isEmpty()) { "invalid material graph: ${problems.joinToString("; ")}" }
        val values = HashMap<String, Rgba>()

        fun inputValue(
            node: MaterialNode,
            input: String,
            fallback: Rgba,
        ): Rgba {
            val link = links.firstOrNull { it.toNode == node.id && it.toInput == input } ?: return fallback
            return values[link.fromNode] ?: fallback
        }
        var surface = PbrSurface(Rgba.WHITE, 0f, 0.5f, Vec3(0f, 0f, 1f), Rgba.BLACK)
        for (node in evaluationOrder()) {
            val value: Rgba =
                when (node.kind) {
                    MaterialNodeKind.CONSTANT_COLOR -> node.color
                    MaterialNodeKind.CONSTANT_SCALAR -> Rgba(node.scalar, node.scalar, node.scalar)
                    MaterialNodeKind.UV -> Rgba(context.uv.x, context.uv.y, 0f)
                    MaterialNodeKind.TIME -> Rgba(context.timeSeconds, context.timeSeconds, context.timeSeconds)
                    MaterialNodeKind.TEXTURE_SAMPLE -> context.sampler(node.textureName, context.uv.x, context.uv.y)
                    MaterialNodeKind.ADD -> inputValue(node, "a", Rgba.BLACK) + inputValue(node, "b", Rgba.BLACK)
                    MaterialNodeKind.MULTIPLY -> {
                        val a = inputValue(node, "a", Rgba.WHITE)
                        val b = inputValue(node, "b", Rgba.WHITE)
                        Rgba(a.r * b.r, a.g * b.g, a.b * b.b, a.a * b.a)
                    }
                    MaterialNodeKind.MIX ->
                        inputValue(node, "a", Rgba.BLACK)
                            .mix(inputValue(node, "b", Rgba.WHITE), inputValue(node, "t", Rgba(0.5f, 0.5f, 0.5f)).r)
                    MaterialNodeKind.POWER -> {
                        val a = inputValue(node, "a", Rgba.WHITE)
                        val e = max(0f, inputValue(node, "b", Rgba(1f, 1f, 1f)).r)
                        Rgba(
                            max(0f, a.r).pow(e),
                            max(0f, a.g).pow(e),
                            max(0f, a.b).pow(e),
                            a.a,
                        )
                    }
                    MaterialNodeKind.FRESNEL -> {
                        val power = if (node.scalar > 0f) node.scalar else 5f
                        val f = (1f - abs(context.viewDotNormal).coerceIn(0f, 1f)).pow(power)
                        val base = inputValue(node, "in", Rgba.WHITE)
                        Rgba(base.r * f, base.g * f, base.b * f, base.a)
                    }
                    MaterialNodeKind.NOISE -> {
                        val scale = if (node.scalar > 0f) node.scalar else 8f
                        val n = valueNoise(context.uv.x * scale, context.uv.y * scale)
                        Rgba(n, n, n)
                    }
                    MaterialNodeKind.NORMAL_MAP -> inputValue(node, "in", Rgba(0.5f, 0.5f, 1f))
                    MaterialNodeKind.PBR_OUTPUT -> {
                        val albedo = inputValue(node, "albedo", Rgba.WHITE).clamped()
                        val metallic = inputValue(node, "metallic", Rgba.BLACK).r.coerceIn(0f, 1f)
                        val roughness = inputValue(node, "roughness", Rgba(0.5f, 0.5f, 0.5f)).r.coerceIn(0.01f, 1f)
                        val encoded = inputValue(node, "normal", Rgba(0.5f, 0.5f, 1f))
                        val normal = Vec3(encoded.r * 2f - 1f, encoded.g * 2f - 1f, encoded.b * 2f - 1f)
                        val emission = inputValue(node, "emission", Rgba.BLACK)
                        surface =
                            PbrSurface(
                                albedo,
                                metallic,
                                roughness,
                                if (normal.lengthSquared() > 1e-8f) normal.normalized() else Vec3(0f, 0f, 1f),
                                emission,
                            )
                        albedo
                    }
                }
            values[node.id] = value
        }
        return surface
    }

    /** Emits a GLSL ES 3.0 fragment body computing the same surface. */
    public fun toGlsl(): String {
        val problems = validate()
        require(problems.isEmpty()) { "invalid material graph: ${problems.joinToString("; ")}" }
        val sb = StringBuilder()
        sb.appendLine("// Generated by Ma3d material graph; do not edit.")
        sb.appendLine("uniform sampler2D uTextures[8];")
        sb.appendLine("struct Ma3dSurface { vec4 albedo; float metallic; float roughness; vec3 normal; vec3 emission; };")
        sb.appendLine("float ma3dHash(vec2 p) { return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453); }")
        sb.appendLine("Ma3dSurface ma3dEvaluateMaterial(vec2 uv, float time, float viewDotNormal) {")

        fun varOf(id: String): String = "v_" + id.replace(Regex("[^A-Za-z0-9_]"), "_")

        fun inputExpr(
            node: MaterialNode,
            input: String,
            fallback: String,
        ): String {
            val link = links.firstOrNull { it.toNode == node.id && it.toInput == input } ?: return fallback
            return varOf(link.fromNode)
        }
        var textureSlot = 0
        for (node in evaluationOrder()) {
            val v = varOf(node.id)
            val expr =
                when (node.kind) {
                    MaterialNodeKind.CONSTANT_COLOR ->
                        "vec4(${f(node.color.r)}, ${f(node.color.g)}, ${f(node.color.b)}, ${f(node.color.a)})"
                    MaterialNodeKind.CONSTANT_SCALAR -> "vec4(${f(node.scalar)})"
                    MaterialNodeKind.UV -> "vec4(uv, 0.0, 1.0)"
                    MaterialNodeKind.TIME -> "vec4(time)"
                    MaterialNodeKind.TEXTURE_SAMPLE -> "texture(uTextures[${textureSlot++ % 8}], uv) /* ${node.textureName} */"
                    MaterialNodeKind.ADD -> "${inputExpr(node, "a", "vec4(0.0)")} + ${inputExpr(node, "b", "vec4(0.0)")}"
                    MaterialNodeKind.MULTIPLY -> "${inputExpr(node, "a", "vec4(1.0)")} * ${inputExpr(node, "b", "vec4(1.0)")}"
                    MaterialNodeKind.MIX ->
                        "mix(${inputExpr(node, "a", "vec4(0.0)")}, ${inputExpr(node, "b", "vec4(1.0)")}, " +
                            "${inputExpr(node, "t", "vec4(0.5)")}.r)"
                    MaterialNodeKind.POWER ->
                        "vec4(pow(max(${inputExpr(node, "a", "vec4(1.0)")}.rgb, vec3(0.0)), " +
                            "vec3(max(${inputExpr(node, "b", "vec4(1.0)")}.r, 0.0))), ${inputExpr(node, "a", "vec4(1.0)")}.a)"
                    MaterialNodeKind.FRESNEL ->
                        "vec4(${inputExpr(node, "in", "vec4(1.0)")}.rgb * " +
                            "pow(1.0 - clamp(abs(viewDotNormal), 0.0, 1.0), ${f(if (node.scalar > 0f) node.scalar else 5f)}), " +
                            "${inputExpr(node, "in", "vec4(1.0)")}.a)"
                    MaterialNodeKind.NOISE -> {
                        val scale = if (node.scalar > 0f) node.scalar else 8f
                        "vec4(ma3dHash(floor(uv * ${f(scale)})))"
                    }
                    MaterialNodeKind.NORMAL_MAP -> inputExpr(node, "in", "vec4(0.5, 0.5, 1.0, 1.0)")
                    MaterialNodeKind.PBR_OUTPUT -> "vec4(0.0)"
                }
            if (node.kind != MaterialNodeKind.PBR_OUTPUT) sb.appendLine("    vec4 $v = $expr;")
        }
        val output = outputNode()!!
        sb.appendLine("    Ma3dSurface s;")
        sb.appendLine("    s.albedo = clamp(${inputExpr(output, "albedo", "vec4(1.0)")}, 0.0, 1.0);")
        sb.appendLine("    s.metallic = clamp(${inputExpr(output, "metallic", "vec4(0.0)")}.r, 0.0, 1.0);")
        sb.appendLine("    s.roughness = clamp(${inputExpr(output, "roughness", "vec4(0.5)")}.r, 0.01, 1.0);")
        sb.appendLine("    s.normal = normalize(${inputExpr(output, "normal", "vec4(0.5, 0.5, 1.0, 1.0)")}.rgb * 2.0 - 1.0);")
        sb.appendLine("    s.emission = ${inputExpr(output, "emission", "vec4(0.0)")}.rgb;")
        sb.appendLine("    return s;")
        sb.appendLine("}")
        return sb.toString()
    }

    private fun f(v: Float): String {
        val s = "%.6f".format(v).trimEnd('0')
        return if (s.endsWith('.')) s + "0" else s
    }

    /** Line-based text form: `node id KIND r g b a scalar texture x y`, `link from to input`. */
    public fun serialize(): String {
        val sb = StringBuilder()
        for (node in nodes.values) {
            sb.appendLine(
                "node ${node.id} ${node.kind} ${node.color.r} ${node.color.g} ${node.color.b} ${node.color.a} " +
                    "${node.scalar} ${node.textureName.ifEmpty { "-" }} ${node.x} ${node.y}",
            )
        }
        for (link in links) sb.appendLine("link ${link.fromNode} ${link.toNode} ${link.toInput}")
        return sb.toString()
    }

    public companion object {
        public fun deserialize(text: String): ExecutableMaterialGraph {
            val graph = ExecutableMaterialGraph()
            val pendingLinks = mutableListOf<MaterialLink>()
            for ((index, raw) in text.lines().withIndex()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val parts = line.split(Regex("\\s+"))
                when (parts[0]) {
                    "node" -> {
                        require(parts.size == 11) { "line ${index + 1}: malformed node" }
                        graph.addNode(
                            MaterialNode(
                                id = parts[1],
                                kind = MaterialNodeKind.valueOf(parts[2]),
                                color = Rgba(parts[3].toFloat(), parts[4].toFloat(), parts[5].toFloat(), parts[6].toFloat()),
                                scalar = parts[7].toFloat(),
                                textureName = if (parts[8] == "-") "" else parts[8],
                                x = parts[9].toFloat(),
                                y = parts[10].toFloat(),
                            ),
                        )
                    }
                    "link" -> {
                        require(parts.size == 4) { "line ${index + 1}: malformed link" }
                        pendingLinks.add(MaterialLink(parts[1], parts[2], parts[3]))
                    }
                    else -> throw IllegalArgumentException("line ${index + 1}: unknown directive '${parts[0]}'")
                }
            }
            for (link in pendingLinks) graph.connect(link.fromNode, link.toNode, link.toInput)
            return graph
        }

        /** Deterministic value noise in 0..1, smoothstep-interpolated lattice hash. */
        public fun valueNoise(
            x: Float,
            y: Float,
        ): Float {
            fun hash(
                ix: Int,
                iy: Int,
            ): Float {
                var h = ix * 374761393 + iy * 668265263
                h = (h xor (h shr 13)) * 1274126177
                return ((h xor (h shr 16)) and 0xFFFF) / 65535f
            }
            val ix = floor(x).toInt()
            val iy = floor(y).toInt()
            val fx = x - ix
            val fy = y - iy
            val sx = fx * fx * (3f - 2f * fx)
            val sy = fy * fy * (3f - 2f * fy)
            val top = hash(ix, iy) + (hash(ix + 1, iy) - hash(ix, iy)) * sx
            val bottom = hash(ix, iy + 1) + (hash(ix + 1, iy + 1) - hash(ix, iy + 1)) * sx
            return (top + (bottom - top) * sy).coerceIn(0f, 1f)
        }
    }
}

public enum class AnimKeyInterpolation { STEP, LINEAR, SMOOTH, BEZIER }

public data class AnimKey(
    public val time: Float,
    public val value: Float,
    public val interpolation: AnimKeyInterpolation = AnimKeyInterpolation.SMOOTH,
    public val inTangent: Float = 0f,
    public val outTangent: Float = 0f,
) {
    init {
        require(time.isFinite() && value.isFinite()) { "key time/value must be finite" }
    }
}

/** One scalar animation track with key editing and curve sampling. */
public class AnimTrack(
    public val name: String,
    public val targetPath: String,
) {
    private val keys: MutableList<AnimKey> = mutableListOf()

    init {
        require(name.isNotBlank() && targetPath.isNotBlank()) { "track name/target must not be blank" }
    }

    public fun keys(): List<AnimKey> = keys.toList()

    public val duration: Float get() = keys.lastOrNull()?.time ?: 0f

    /** Inserts or replaces the key at [AnimKey.time] (within epsilon). */
    public fun setKey(key: AnimKey) {
        val existing = keys.indexOfFirst { abs(it.time - key.time) < 1e-6f }
        if (existing >= 0) keys[existing] = key else keys.add(key)
        keys.sortBy { it.time }
    }

    public fun removeKeyAt(time: Float): Boolean = keys.removeAll { abs(it.time - time) < 1e-6f }

    public fun moveKey(
        fromTime: Float,
        toTime: Float,
    ): Boolean {
        val key = keys.firstOrNull { abs(it.time - fromTime) < 1e-6f } ?: return false
        removeKeyAt(fromTime)
        setKey(key.copy(time = toTime))
        return true
    }

    /** Scales all key times (retiming a clip) and optionally offsets them. */
    public fun retime(
        scale: Float,
        offset: Float = 0f,
    ) {
        require(scale > 0f) { "retime scale must be positive" }
        val moved = keys.map { it.copy(time = it.time * scale + offset) }
        keys.clear()
        keys.addAll(moved.sortedBy { it.time })
    }

    public fun sample(time: Float): Float {
        if (keys.isEmpty()) return 0f
        if (time <= keys.first().time) return keys.first().value
        if (time >= keys.last().time) return keys.last().value
        val index = keys.indexOfLast { it.time <= time }
        val a = keys[index]
        val b = keys[index + 1]
        val span = b.time - a.time
        val t = if (span > 0f) (time - a.time) / span else 0f
        return when (a.interpolation) {
            AnimKeyInterpolation.STEP -> a.value
            AnimKeyInterpolation.LINEAR -> a.value + (b.value - a.value) * t
            AnimKeyInterpolation.SMOOTH -> {
                val s = t * t * (3f - 2f * t)
                a.value + (b.value - a.value) * s
            }
            AnimKeyInterpolation.BEZIER -> {
                // Cubic Hermite with tangents scaled by segment duration.
                val t2 = t * t
                val t3 = t2 * t
                val h00 = 2f * t3 - 3f * t2 + 1f
                val h10 = t3 - 2f * t2 + t
                val h01 = -2f * t3 + 3f * t2
                val h11 = t3 - t2
                h00 * a.value + h10 * span * a.outTangent + h01 * b.value + h11 * span * b.inTangent
            }
        }
    }

    /** Bakes the curve to [samplesPerSecond] evenly spaced values. */
    public fun bake(samplesPerSecond: Float): FloatArray {
        require(samplesPerSecond > 0f) { "samplesPerSecond must be positive" }
        val count = max(1, (duration * samplesPerSecond).toInt() + 1)
        return FloatArray(count) { i -> sample(i / samplesPerSecond) }
    }
}

public data class TimelineEvent(
    public val time: Float,
    public val name: String,
    public val payload: String = "",
)

/**
 * Multi-track timeline: transport (play/pause/seek/loop), event markers
 * fired exactly once per pass, and weighted blending of two timelines.
 */
public class AnimationTimeline(
    public val name: String = "Timeline",
) {
    private val tracks: LinkedHashMap<String, AnimTrack> = LinkedHashMap()
    private val events: MutableList<TimelineEvent> = mutableListOf()

    public var time: Float = 0f
        private set
    public var playing: Boolean = false
        private set
    public var loop: Boolean = false
    public var speed: Float = 1f

    public val duration: Float
        get() = max(tracks.values.maxOfOrNull { it.duration } ?: 0f, events.maxOfOrNull { it.time } ?: 0f)

    public fun addTrack(track: AnimTrack): AnimTrack {
        require(track.name !in tracks) { "duplicate track: ${track.name}" }
        tracks[track.name] = track
        return track
    }

    public fun track(name: String): AnimTrack? = tracks[name]

    public fun tracks(): List<AnimTrack> = tracks.values.toList()

    public fun removeTrack(name: String): Boolean = tracks.remove(name) != null

    public fun addEvent(event: TimelineEvent) {
        require(event.name.isNotBlank()) { "event name must not be blank" }
        events.add(event)
        events.sortBy { it.time }
    }

    public fun events(): List<TimelineEvent> = events.toList()

    public fun play() {
        playing = true
    }

    public fun pause() {
        playing = false
    }

    public fun stop() {
        playing = false
        time = 0f
    }

    public fun seek(toTime: Float) {
        time = toTime.coerceIn(0f, max(duration, 0f))
    }

    /**
     * Advances the transport by [deltaSeconds] (scaled by [speed]) and
     * returns events crossed, in order. Looping wraps and fires the events
     * of both segments; reaching the end without loop pauses at the end.
     */
    public fun advance(deltaSeconds: Float): List<TimelineEvent> {
        require(deltaSeconds >= 0f) { "deltaSeconds must be >= 0" }
        if (!playing || duration <= 0f) return emptyList()
        val step = deltaSeconds * speed
        val from = time
        var to = time + step
        val fired = mutableListOf<TimelineEvent>()
        if (to >= duration) {
            fired.addAll(events.filter { it.time > from && it.time <= duration })
            if (loop) {
                to %= duration
                fired.addAll(events.filter { it.time <= to })
            } else {
                to = duration
                playing = false
            }
        } else {
            fired.addAll(events.filter { it.time > from && it.time <= to })
        }
        time = to
        return fired
    }

    /** Samples every track at [atTime] (default: playhead), keyed by target path. */
    public fun sampleAll(atTime: Float = time): Map<String, Float> = tracks.values.associate { it.targetPath to it.sample(atTime) }

    public companion object {
        /** Weighted blend of two pose maps; missing keys fall back to the other side. */
        public fun blend(
            a: Map<String, Float>,
            b: Map<String, Float>,
            weightB: Float,
        ): Map<String, Float> {
            val w = weightB.coerceIn(0f, 1f)
            val out = LinkedHashMap<String, Float>()
            for (key in a.keys + b.keys) {
                val va = a[key]
                val vb = b[key]
                out[key] =
                    when {
                        va == null -> vb!!
                        vb == null -> va
                        else -> va + (vb - va) * w
                    }
            }
            return out
        }
    }
}

/** One simulated body in play-in-editor: ballistic point with floor bounce. */
public data class PlayBody(
    public val id: String,
    public var position: Vec3,
    public var velocity: Vec3,
    public val radius: Float = 0.5f,
    public val restitution: Float = 0.6f,
    public val gravityScale: Float = 1f,
)

/**
 * Deterministic play-in-editor: fixed-timestep integration independent of
 * frame rate, input recording, snapshot/restore and a state hash so a
 * recorded session replays bit-exactly. The edited scene is never mutated;
 * bodies are seeded from node world positions on [start].
 */
public class PlayInEditor(
    public val stepSeconds: Double = 1.0 / 120.0,
    public val gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    public val floorY: Float = 0f,
) {
    init {
        require(stepSeconds > 0.0) { "stepSeconds must be positive" }
    }

    private val bodies: LinkedHashMap<String, PlayBody> = LinkedHashMap()
    private var accumulator: Double = 0.0

    public var tick: Long = 0L
        private set
    public var running: Boolean = false
        private set
    public var droppedSeconds: Double = 0.0
        private set

    private val recordedImpulses: MutableList<Pair<Long, Pair<String, Vec3>>> = mutableListOf()

    public fun start(scene: Scene) {
        bodies.clear()
        tick = 0L
        accumulator = 0.0
        droppedSeconds = 0.0
        recordedImpulses.clear()
        scene.root.walk { node, depth ->
            if (depth > 0) {
                val pos = node.worldPosition()
                bodies[nodePath(node)] = PlayBody(nodePath(node), pos, Vec3.ZERO)
            }
        }
        running = true
    }

    public fun startWith(bodiesIn: List<PlayBody>) {
        bodies.clear()
        for (body in bodiesIn) {
            require(body.id !in bodies) { "duplicate body: ${body.id}" }
            bodies[body.id] = body.copy()
        }
        tick = 0L
        accumulator = 0.0
        droppedSeconds = 0.0
        recordedImpulses.clear()
        running = true
    }

    public fun stop() {
        running = false
    }

    public fun bodies(): List<PlayBody> = bodies.values.map { it.copy() }

    public fun body(id: String): PlayBody? = bodies[id]?.copy()

    /** Queues an impulse applied at the next step and recorded for replay. */
    public fun applyImpulse(
        bodyId: String,
        impulse: Vec3,
    ) {
        val body = bodies[bodyId] ?: throw IllegalArgumentException("unknown body: $bodyId")
        require(impulse.isFinite()) { "impulse must be finite" }
        body.velocity += impulse
        recordedImpulses.add(tick to (bodyId to impulse))
    }

    /** Advances by a variable frame time; returns fixed steps executed. */
    public fun advance(frameSeconds: Double): Int {
        require(frameSeconds >= 0.0) { "frameSeconds must be >= 0" }
        if (!running) return 0
        accumulator += frameSeconds
        var steps = 0
        val maxSteps = 32
        while (accumulator >= stepSeconds && steps < maxSteps) {
            stepOnce()
            accumulator -= stepSeconds
            steps++
        }
        if (accumulator >= stepSeconds) {
            droppedSeconds += accumulator
            accumulator = 0.0
        }
        return steps
    }

    public fun stepOnce() {
        check(running) { "play-in-editor is not running" }
        val dt = stepSeconds.toFloat()
        for (body in bodies.values) {
            body.velocity += gravity * (body.gravityScale * dt)
            body.position += body.velocity * dt
            val floor = floorY + body.radius
            if (body.position.y < floor) {
                body.position = Vec3(body.position.x, floor, body.position.z)
                if (body.velocity.y < 0f) {
                    body.velocity =
                        Vec3(
                            body.velocity.x * 0.9f,
                            -body.velocity.y * body.restitution,
                            body.velocity.z * 0.9f,
                        )
                    if (abs(body.velocity.y) < 0.05f) {
                        body.velocity = Vec3(body.velocity.x, 0f, body.velocity.z)
                    }
                }
            }
        }
        tick++
    }

    public fun runSteps(count: Int) {
        require(count >= 0) { "count must be >= 0" }
        repeat(count) { stepOnce() }
    }

    /** FNV-1a hash over tick and every body state; equal runs hash equal. */
    public fun stateHash(): Long {
        var hash = -3750763034362895579L

        fun mix(value: Long) {
            var v = value
            repeat(8) {
                hash = hash xor (v and 0xFF)
                hash *= 1099511628211L
                v = v shr 8
            }
        }
        mix(tick)
        for (body in bodies.values) {
            for (c in body.id) mix(c.code.toLong())
            mix(
                body.position.x
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.position.y
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.position.z
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.velocity.x
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.velocity.y
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.velocity.z
                    .toRawBits()
                    .toLong(),
            )
        }
        return hash
    }

    public data class Snapshot(
        public val tick: Long,
        public val bodies: List<PlayBody>,
    )

    public fun snapshot(): Snapshot = Snapshot(tick, bodies())

    public fun restore(snapshot: Snapshot) {
        bodies.clear()
        for (body in snapshot.bodies) bodies[body.id] = body.copy()
        tick = snapshot.tick
        accumulator = 0.0
        running = true
    }

    /** Recorded impulses as (tick, bodyId, impulse) triples for replay. */
    public fun recording(): List<Triple<Long, String, Vec3>> = recordedImpulses.map { Triple(it.first, it.second.first, it.second.second) }

    /**
     * Replays [recording] from [initial] bodies for [totalTicks] and returns
     * the final hash; compare with the live run's [stateHash].
     */
    public fun replay(
        initial: List<PlayBody>,
        recording: List<Triple<Long, String, Vec3>>,
        totalTicks: Long,
    ): Long {
        val sim = PlayInEditor(stepSeconds, gravity, floorY)
        sim.startWith(initial)
        val byTick = recording.groupBy { it.first }
        var t = 0L
        while (t < totalTicks) {
            for ((_, bodyId, impulse) in byTick[t].orEmpty()) {
                val body = sim.bodies[bodyId]
                if (body != null) body.velocity += impulse
            }
            sim.stepOnce()
            t++
        }
        return sim.stateHash()
    }

    private fun nodePath(node: SceneNode): String {
        val parts = mutableListOf<String>()
        var cursor: SceneNode? = node
        while (cursor != null) {
            parts.add(cursor.name)
            cursor = cursor.parent
        }
        return parts.asReversed().joinToString("/")
    }
}

/** Standalone HTML export of a scene hierarchy for sharing/review. */
public object SceneHtmlExport {
    public fun export(
        scene: Scene,
        title: String = scene.name,
    ): String {
        val sb = StringBuilder()
        sb.appendLine("<!DOCTYPE html>")
        sb.appendLine("<html lang=\"en\"><head><meta charset=\"utf-8\">")
        sb.appendLine("<title>${escape(title)}</title>")
        sb.appendLine(
            "<style>body{font-family:system-ui,sans-serif;margin:2rem;background:#111;color:#eee}" +
                "ul{list-style:none;border-left:1px solid #444;margin-left:.5rem;padding-left:1rem}" +
                ".pos{color:#9cf;font-family:monospace;font-size:.85em}</style></head><body>",
        )
        sb.appendLine("<h1>${escape(title)}</h1>")
        sb.appendLine("<p>${scene.nodeCount()} nodes</p>")
        appendNode(sb, scene.root, isRoot = true)
        sb.appendLine("</body></html>")
        return sb.toString()
    }

    private fun appendNode(
        sb: StringBuilder,
        node: SceneNode,
        isRoot: Boolean = false,
    ) {
        val world: Transform = node.worldTransform()
        val pos = world.position
        sb.appendLine(
            "<ul><li><strong>${escape(node.name)}</strong> " +
                "<span class=\"pos\">(${fmt(pos.x)}, ${fmt(pos.y)}, ${fmt(pos.z)}) " +
                "scale (${fmt(world.scale.x)}, ${fmt(world.scale.y)}, ${fmt(world.scale.z)})</span>",
        )
        if (isRoot && node.children.isEmpty()) sb.appendLine("<em>empty scene</em>")
        for (child in node.children) appendNode(sb, child)
        sb.appendLine("</li></ul>")
    }

    public fun escape(text: String): String =
        text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")

    private fun fmt(v: Float): String = "%.3f".format(v)

    /** Orbit-preview helper: points on a circle, for thumbnail camera paths. */
    public fun orbitPoints(
        center: Vec3,
        radius: Float,
        count: Int,
        height: Float,
    ): List<Vec3> {
        require(count >= 1 && radius >= 0f) { "count >= 1 and radius >= 0 required" }
        return (0 until count).map { i ->
            val angle = (i.toFloat() / count) * 2f * Math.PI.toFloat()
            Vec3(center.x + radius * cos(angle), center.y + height, center.z + radius * sin(angle))
        }
    }

    public fun sceneBounds(scene: Scene): Pair<Vec3, Vec3> {
        var min = Vec3(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)
        var max = Vec3(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY)
        scene.root.walk { node, _ ->
            val p = node.worldPosition()
            min = Vec3(min(min.x, p.x), min(min.y, p.y), min(min.z, p.z))
            max = Vec3(max(max.x, p.x), max(max.y, p.y), max(max.z, p.z))
        }
        val extent = (max - min).length()
        check(extent.isFinite() || scene.nodeCount() == 1) { "scene bounds not finite" }
        return min to max
    }

    public fun boundingSphereRadius(scene: Scene): Float {
        val (min, max) = sceneBounds(scene)
        return sqrt((max - min).lengthSquared()) / 2f
    }
}
