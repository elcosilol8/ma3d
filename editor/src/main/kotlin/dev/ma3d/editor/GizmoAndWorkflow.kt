package dev.ma3d.editor

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.round

/**
 * Editor depth models (Phase 3), all headless and command-layer testable:
 * transform gizmo drag math with snapping, a keyboard-only workflow over
 * [EditorSession], a profiler sample model and a project browser model.
 * No GUI exists in this VM; these are the models a GUI would bind to.
 */
public enum class GizmoMode { TRANSLATE, ROTATE, SCALE }

public enum class GizmoAxis { X, Y, Z, FREE }

public class Gizmo(
    public var mode: GizmoMode = GizmoMode.TRANSLATE,
    public var snapStep: Float = 0f,
    public var angleSnapDegrees: Float = 0f,
) {
    /** Applies a drag delta along [axis] to [start]; returns the new transform. */
    public fun drag(
        start: Transform,
        axis: GizmoAxis,
        delta: Vec3,
    ): Transform =
        when (mode) {
            GizmoMode.TRANSLATE -> {
                val masked = mask(delta, axis)
                val moved = start.position + masked
                start.copy(position = if (snapStep > 0f) snap(moved, snapStep) else moved)
            }
            GizmoMode.SCALE -> {
                val factor =
                    Vec3(
                        1f + if (axis == GizmoAxis.X || axis == GizmoAxis.FREE) delta.x else 0f,
                        1f + if (axis == GizmoAxis.Y || axis == GizmoAxis.FREE) delta.y else 0f,
                        1f + if (axis == GizmoAxis.Z || axis == GizmoAxis.FREE) delta.z else 0f,
                    )
                start.copy(
                    scale =
                        Vec3(
                            (start.scale.x * factor.x).coerceAtLeast(0.001f),
                            (start.scale.y * factor.y).coerceAtLeast(0.001f),
                            (start.scale.z * factor.z).coerceAtLeast(0.001f),
                        ),
                )
            }
            GizmoMode.ROTATE -> {
                val axisVector =
                    when (axis) {
                        GizmoAxis.X -> Vec3.UNIT_X
                        GizmoAxis.Y, GizmoAxis.FREE -> Vec3.UP
                        GizmoAxis.Z -> Vec3.UNIT_Z
                    }
                var angle =
                    when (axis) {
                        GizmoAxis.X -> delta.x
                        GizmoAxis.Y, GizmoAxis.FREE -> delta.y
                        GizmoAxis.Z -> delta.z
                    }
                if (angleSnapDegrees > 0f) {
                    val step = angleSnapDegrees * (kotlin.math.PI.toFloat() / 180f)
                    angle = round(angle / step) * step
                }
                start.copy(rotation = Quat.axisAngle(axisVector, angle) * start.rotation)
            }
        }

    private fun mask(
        delta: Vec3,
        axis: GizmoAxis,
    ): Vec3 =
        when (axis) {
            GizmoAxis.X -> Vec3(delta.x, 0f, 0f)
            GizmoAxis.Y -> Vec3(0f, delta.y, 0f)
            GizmoAxis.Z -> Vec3(0f, 0f, delta.z)
            GizmoAxis.FREE -> delta
        }

    private fun snap(
        v: Vec3,
        step: Float,
    ): Vec3 =
        Vec3(
            round(v.x / step) * step,
            round(v.y / step) * step,
            round(v.z / step) * step,
        )
}

/** One keyboard chord in the editor workflow, e.g. Ctrl+Z. */
public data class KeyChord(
    public val key: String,
    public val ctrl: Boolean = false,
    public val shift: Boolean = false,
    public val alt: Boolean = false,
)

/**
 * Keyboard-only editor workflow: hierarchy navigation, selection, nudge,
 * undo/redo, play/stop, duplicate, delete. Returns a description of what
 * happened, or null for an unbound chord. This is the exact command layer
 * a GUI key handler would call.
 */
public class KeyboardWorkflow(
    private val session: EditorSession,
) {
    public var nudgeStep: Float = 0.25f

    public fun handle(chord: KeyChord): String? {
        val key = chord.key.lowercase()
        return handleCtrl(chord, key) ?: handlePlain(key)
    }

    private fun handleCtrl(
        chord: KeyChord,
        key: String,
    ): String? {
        if (!chord.ctrl) return null
        return when {
            key == "z" && !chord.shift -> session.undo()?.let { "undo:$it" }
            key == "y" || (key == "z" && chord.shift) ->
                session.redo()?.let { "redo:$it" }
            key == "d" ->
                session.primarySelection?.let {
                    "duplicate:${session.duplicateNode(it).name}"
                }
            key == "p" -> {
                if (session.playState == PlayState.Playing) {
                    session.stop()
                    "stop"
                } else {
                    session.play()
                    "play"
                }
            }
            else -> null
        }
    }

    private fun handlePlain(key: String): String? =
        when {
            key == "delete" || key == "backspace" ->
                if (session.deleteSelected() > 0) "delete" else null
            key == "arrowdown" -> moveSelection(1)
            key == "arrowup" -> moveSelection(-1)
            key == " " || key == "space" -> togglePrimary()
            key == "arrowleft" -> nudge(Vec3(-nudgeStep, 0f, 0f))
            key == "arrowright" -> nudge(Vec3(nudgeStep, 0f, 0f))
            key == "pageup" -> nudge(Vec3(0f, nudgeStep, 0f))
            key == "pagedown" -> nudge(Vec3(0f, -nudgeStep, 0f))
            key == "escape" -> {
                session.clearSelection()
                "clear-selection"
            }
            else -> null
        }

    private fun moveSelection(delta: Int): String? {
        val entries = session.hierarchy()
        if (entries.isEmpty()) return null
        val current = session.primarySelection
        val index = entries.indexOfFirst { it.node === current }
        val next =
            when {
                index < 0 -> if (delta > 0) 0 else entries.lastIndex
                else -> (index + delta).coerceIn(0, entries.lastIndex)
            }
        session.select(entries[next].node)
        return "select:${entries[next].path}"
    }

    private fun togglePrimary(): String? {
        val node = session.primarySelection ?: return null
        session.toggleSelect(node)
        return "toggle:${node.name}"
    }

    private fun nudge(delta: Vec3): String? = if (session.moveSelected(delta) > 0) "nudge" else null
}

/** Profiler model: named scope samples with rolling stats (Phase 3). */
public class ProfilerModel(
    private val capacityPerScope: Int = 240,
) {
    private val samples: MutableMap<String, ArrayDeque<Double>> = mutableMapOf()

    public fun record(
        scope: String,
        millis: Double,
    ) {
        require(millis >= 0.0 && millis.isFinite()) { "millis must be finite and >= 0" }
        val deque = samples.getOrPut(scope) { ArrayDeque() }
        deque.addLast(millis)
        while (deque.size > capacityPerScope) deque.removeFirst()
    }

    public fun scopes(): List<String> = samples.keys.sorted()

    public fun mean(scope: String): Double = samples[scope]?.average() ?: 0.0

    public fun max(scope: String): Double = samples[scope]?.maxOrNull() ?: 0.0

    public fun report(): String =
        scopes().joinToString("\n") { scope ->
            val count = samples.getValue(scope).size
            "$scope count=$count meanMs=${"%.3f".format(mean(scope))} maxMs=${"%.3f".format(max(scope))}"
        }
}

/** Project browser model: asset entries with kind filter and search. */
public data class ProjectEntry(
    public val path: String,
    public val kind: String,
    public val sizeBytes: Long,
)

public class ProjectBrowser(
    entries: List<ProjectEntry>,
) {
    private val entries: List<ProjectEntry> = entries.sortedBy { it.path }

    public fun all(): List<ProjectEntry> = entries

    public fun byKind(kind: String): List<ProjectEntry> = entries.filter { it.kind.equals(kind, ignoreCase = true) }

    public fun search(query: String): List<ProjectEntry> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return entries
        return entries.filter { it.path.lowercase().contains(q) }
    }

    public fun kinds(): List<String> = entries.map { it.kind }.distinct().sorted()

    public fun totalBytes(): Long = entries.sumOf { it.sizeBytes }
}

/** Material editor model: validated PBR parameters with dirty tracking. */
public class MaterialEditorModel(
    albedoR: Float = 0.8f,
    albedoG: Float = 0.8f,
    albedoB: Float = 0.8f,
    metallic: Float = 0f,
    roughness: Float = 0.5f,
) {
    public var albedoR: Float = albedoR.coerceIn(0f, 1f)
        set(value) {
            field = value.coerceIn(0f, 1f)
            dirty = true
        }
    public var albedoG: Float = albedoG.coerceIn(0f, 1f)
        set(value) {
            field = value.coerceIn(0f, 1f)
            dirty = true
        }
    public var albedoB: Float = albedoB.coerceIn(0f, 1f)
        set(value) {
            field = value.coerceIn(0f, 1f)
            dirty = true
        }
    public var metallic: Float = metallic.coerceIn(0f, 1f)
        set(value) {
            field = value.coerceIn(0f, 1f)
            dirty = true
        }
    public var roughness: Float = roughness.coerceIn(0.01f, 1f)
        set(value) {
            field = value.coerceIn(0.01f, 1f)
            dirty = true
        }
    public var dirty: Boolean = false
        private set

    public fun markSaved() {
        dirty = false
    }

    public fun toText(): String = "albedo=$albedoR,$albedoG,$albedoB metallic=$metallic roughness=$roughness"

    public companion object {
        public fun fromText(text: String): MaterialEditorModel {
            val fields =
                text.split(' ').associate {
                    val parts = it.split('=', limit = 2)
                    require(parts.size == 2) { "bad material field: $it" }
                    parts[0] to parts[1]
                }
            val albedo = fields.getValue("albedo").split(',').map { it.toFloat() }
            require(albedo.size == 3) { "albedo needs 3 components" }
            val model =
                MaterialEditorModel(
                    albedo[0],
                    albedo[1],
                    albedo[2],
                    fields.getValue("metallic").toFloat(),
                    fields.getValue("roughness").toFloat(),
                )
            model.markSaved()
            return model
        }
    }
}

internal fun approxEqual(
    a: Float,
    b: Float,
    eps: Float = 1e-5f,
): Boolean = abs(a - b) <= eps
