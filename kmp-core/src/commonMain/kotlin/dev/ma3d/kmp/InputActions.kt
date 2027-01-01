package dev.ma3d.kmp

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/*
 * Action-based input model shared by every platform (Emanuel's decision:
 * input by actions, every device, full remapping).
 *
 * Gameplay code never reads raw keys, buttons or axes. It declares
 * [ActionDefinition]s ("jump", "move", "aim") and the platform layer feeds
 * raw control values into [ActionEvaluator]; bindings decide which physical
 * control drives which action. The same [ActionMap] therefore works on
 * desktop (keyboard/mouse/gamepad), Android (touch controls, gamepad,
 * gyroscope) and later web/iOS without gameplay changes.
 *
 * Control naming convention (stable across platforms, persisted in saves):
 * - keyboard: `key.w`, `key.space`, `key.shift_left` (physical position ids)
 * - mouse: `mouse.left`, `mouse.axis_x`, `mouse.wheel_y`
 * - gamepad: `pad.a`, `pad.left_stick_x`, `pad.right_trigger`
 * - touch: `touch.joystick_left`, `touch.button_jump` (on-screen controls)
 * - gyro: `gyro.yaw_rate`, `gyro.pitch_rate`
 *
 * Everything here is deterministic pure common code: no platform APIs, no
 * clocks except timestamps handed in by the caller.
 */

/** Physical device family a binding belongs to. */
public enum class InputDeviceKind {
    KEYBOARD,
    MOUSE,
    GAMEPAD,
    TOUCH,
    GYRO,
}

/** Shape of value an action produces. */
public enum class ActionKind {
    /** Digital: pressed or not. */
    BUTTON,

    /** One analog axis in [-1, 1] (triggers use [0, 1]). */
    AXIS_1D,

    /** Two analog axes, magnitude clamped to 1 (sticks, WASD, touch joystick). */
    AXIS_2D,
}

/**
 * One gameplay action. [context] groups actions that are live together
 * ("gameplay", "menu", "vehicle"); bindings only conflict inside one context,
 * so "jump" and "menu_confirm" may share the same physical button.
 */
public data class ActionDefinition(
    public val id: String,
    public val kind: ActionKind,
    public val context: String = DEFAULT_CONTEXT,
    public val displayNameKey: String = id,
) {
    init {
        require(ID_PATTERN.matches(id)) { "action id must be [a-z][a-z0-9_]*, was '$id'" }
        require(context.isNotBlank()) { "action context must not be blank" }
    }

    public companion object {
        public const val DEFAULT_CONTEXT: String = "gameplay"
        private val ID_PATTERN: Regex = Regex("[a-z][a-z0-9_]*")
    }
}

/**
 * One physical control bound to an action.
 *
 * [control] follows the naming convention in the file header. [modifiers]
 * are extra controls that must be held for the binding to fire (chords such
 * as Shift+W). [scale] flips or attenuates analog contribution (S key feeds
 * the Y axis with scale -1). [part] selects which component of an
 * [ActionKind.AXIS_2D] action this binding feeds: 0 = x, 1 = y; button and
 * 1D bindings always use part 0. A 2D stick binding uses control
 * `pad.left_stick` with part 0 and reads both components from the raw
 * `<control>_x` / `<control>_y` values.
 */
public data class InputBinding(
    public val device: InputDeviceKind,
    public val control: String,
    public val modifiers: Set<String> = emptySet(),
    public val scale: Float = 1f,
    public val part: Int = 0,
) {
    init {
        require(control.isNotBlank() && control == control.lowercase()) {
            "control id must be lowercase and non-blank, was '$control'"
        }
        require(scale.isFinite() && scale != 0f) { "binding scale must be finite and non-zero" }
        require(part == 0 || part == 1) { "binding part must be 0 (x) or 1 (y)" }
        require(control !in modifiers) { "a control cannot modify itself" }
    }

    /** True when this binding needs other controls held (a chord). */
    public val isChord: Boolean get() = modifiers.isNotEmpty()

    /**
     * Canonical one-line encoding, e.g. `keyboard:key.w`, `keyboard:key.w+key.shift_left`,
     * `gamepad:pad.left_stick_y@-1`, `keyboard:key.s#1@-1`. Round-trips via [parse].
     */
    public fun encode(): String {
        val out = StringBuilder()
        out.append(device.name.lowercase()).append(':').append(control)
        for (modifier in modifiers.sorted()) {
            out.append('+').append(modifier)
        }
        if (part != 0) out.append('#').append(part)
        if (scale != 1f) out.append('@').append(formatScale(scale))
        return out.toString()
    }

    public companion object {
        /** Parses [encode] output; throws [IllegalArgumentException] on malformed text. */
        public fun parse(text: String): InputBinding {
            val trimmed = text.trim()
            val colon = trimmed.indexOf(':')
            require(colon > 0) { "binding must start with '<device>:', was '$text'" }
            val deviceName = trimmed.substring(0, colon).uppercase()
            val device =
                InputDeviceKind.entries.firstOrNull { it.name == deviceName }
                    ?: throw IllegalArgumentException("unknown input device '$deviceName'")
            var rest = trimmed.substring(colon + 1)
            var scale = 1f
            val at = rest.indexOf('@')
            if (at >= 0) {
                scale =
                    rest.substring(at + 1).toFloatOrNull()
                        ?: throw IllegalArgumentException("bad binding scale in '$text'")
                rest = rest.substring(0, at)
            }
            var part = 0
            val hash = rest.indexOf('#')
            if (hash >= 0) {
                part =
                    rest.substring(hash + 1).toIntOrNull()
                        ?: throw IllegalArgumentException("bad binding part in '$text'")
                rest = rest.substring(0, hash)
            }
            val pieces = rest.split('+')
            require(pieces.all { it.isNotBlank() }) { "empty control in binding '$text'" }
            return InputBinding(
                device = device,
                control = pieces[0],
                modifiers = pieces.drop(1).toSet(),
                scale = scale,
                part = part,
            )
        }

        private fun formatScale(scale: Float): String {
            // Float.toString is platform-stable in Kotlin for these values and
            // round-trips exactly, which is all persistence needs.
            return scale.toString()
        }
    }
}

/** Two actions in one context claiming the same physical control. */
public data class BindingConflict(
    public val context: String,
    public val binding: InputBinding,
    public val actionIds: List<String>,
)

/** Outcome of a remap attempt; remapping never throws for user-level conflicts. */
public sealed interface RemapResult {
    /** Binding applied. [displaced] lists actions that lost the control (replace/swap policies). */
    public data class Applied(
        public val displaced: List<String> = emptyList(),
    ) : RemapResult

    /** Another action owns the control and the policy forbids stealing it. */
    public data class Conflict(
        public val conflicts: List<BindingConflict>,
    ) : RemapResult

    /** The request itself is invalid (unknown action, wrong device for the action kind...). */
    public data class Rejected(
        public val reason: String,
    ) : RemapResult
}

/** What happens when a remap targets a control another action already owns. */
public enum class RemapPolicy {
    /** Refuse; the UI shows the conflict and lets the player decide. */
    REJECT_ON_CONFLICT,

    /** Steal the control; the previous owner loses that binding. */
    REPLACE,

    /** Trade: the previous owner receives this action's old binding for the slot. */
    SWAP,

    /** Allow both actions to share the control (accessibility / co-op on one pad). */
    ALLOW_SHARED,
}

/**
 * A complete, remappable set of action bindings.
 *
 * Immutable from the outside: every edit returns a new map, which makes
 * undo/redo in the settings UI and deterministic save files trivial.
 * Serialization ([encode]/[decode]) is a stable line format:
 * ```
 * ma3d-actions 1
 * action jump button gameplay
 * bind jump keyboard:key.space
 * bind jump gamepad:pad.a
 * ```
 */
public class ActionMap(
    definitions: List<ActionDefinition>,
    bindings: Map<String, List<InputBinding>> = emptyMap(),
) {
    private val definitionsById: Map<String, ActionDefinition>
    private val bindingsByAction: Map<String, List<InputBinding>>

    init {
        val byId = LinkedHashMap<String, ActionDefinition>()
        for (definition in definitions) {
            require(definition.id !in byId) { "duplicate action id '${definition.id}'" }
            byId[definition.id] = definition
        }
        definitionsById = byId
        val cleaned = LinkedHashMap<String, List<InputBinding>>()
        for ((actionId, list) in bindings) {
            require(actionId in byId) { "bindings for unknown action '$actionId'" }
            cleaned[actionId] = list.distinct()
        }
        bindingsByAction = cleaned
    }

    public val definitions: List<ActionDefinition> get() = definitionsById.values.toList()

    public fun definition(actionId: String): ActionDefinition? = definitionsById[actionId]

    public fun bindingsFor(actionId: String): List<InputBinding> = bindingsByAction[actionId] ?: emptyList()

    public fun contexts(): List<String> = definitions.map { it.context }.distinct().sorted()

    /** Actions with no binding at all — the settings UI must flag these. */
    public fun unboundActions(): List<String> = definitions.filter { bindingsFor(it.id).isEmpty() }.map { it.id }

    /**
     * All same-context conflicts: identical binding (device, control,
     * modifiers, part) claimed by two or more actions. A plain binding and a
     * chord containing it do not conflict (the chord wins while held; see
     * [ActionEvaluator]), but they are reported by [shadowedBindings].
     */
    public fun conflicts(): List<BindingConflict> {
        val claims = LinkedHashMap<Pair<String, InputBinding>, MutableList<String>>()
        for (definition in definitions) {
            for (binding in bindingsFor(definition.id)) {
                val key = definition.context to binding.copy(scale = 1f)
                claims.getOrPut(key) { mutableListOf() }.add(definition.id)
            }
        }
        return claims.entries
            .filter { it.value.size > 1 }
            .map { (key, actions) -> BindingConflict(key.first, key.second, actions.sorted()) }
            .sortedWith(compareBy({ it.context }, { it.binding.encode() }))
    }

    /**
     * Plain bindings that a chord in the same context shadows: while the
     * chord's modifiers are held, the plain binding's action does not fire.
     * Not an error — reported so the remap UI can warn the player.
     */
    public fun shadowedBindings(): List<BindingConflict> {
        val result = mutableListOf<BindingConflict>()
        for (definition in definitions) {
            for (binding in bindingsFor(definition.id)) {
                if (binding.isChord) continue
                val shadowers =
                    definitions
                        .filter { it.context == definition.context && it.id != definition.id }
                        .filter { other ->
                            bindingsFor(other.id).any { chord ->
                                chord.isChord && chord.control == binding.control && chord.device == binding.device
                            }
                        }.map { it.id }
                if (shadowers.isNotEmpty()) {
                    result.add(BindingConflict(definition.context, binding, listOf(definition.id) + shadowers.sorted()))
                }
            }
        }
        return result
    }

    /**
     * Returns a new map with [binding] added to [actionId], applying
     * [policy] when another action in the same context owns the control.
     * [slotIndex] replaces the binding at that position instead of appending
     * (the usual "click a binding, press a key" settings flow).
     */
    public fun remap(
        actionId: String,
        binding: InputBinding,
        policy: RemapPolicy = RemapPolicy.REJECT_ON_CONFLICT,
        slotIndex: Int? = null,
    ): Pair<ActionMap, RemapResult> {
        val definition =
            definitionsById[actionId]
                ?: return this to RemapResult.Rejected("unknown action '$actionId'")
        if (definition.kind != ActionKind.AXIS_2D && binding.part != 0) {
            return this to RemapResult.Rejected("action '$actionId' is not 2D; part must be 0")
        }
        val owners =
            definitions
                .filter { it.context == definition.context && it.id != actionId }
                .filter { other ->
                    bindingsFor(other.id).any { it.copy(scale = 1f) == binding.copy(scale = 1f) }
                }.map { it.id }
        if (owners.isNotEmpty() && policy == RemapPolicy.REJECT_ON_CONFLICT) {
            val conflict = BindingConflict(definition.context, binding.copy(scale = 1f), (owners + actionId).sorted())
            return this to RemapResult.Conflict(listOf(conflict))
        }
        val next = LinkedHashMap<String, List<InputBinding>>()
        for (def in definitions) {
            next[def.id] = bindingsFor(def.id).toMutableList()
        }
        val displaced = mutableListOf<String>()
        if (owners.isNotEmpty() && policy != RemapPolicy.ALLOW_SHARED) {
            val oldSlot = slotIndex?.let { bindingsFor(actionId).getOrNull(it) }
            for (owner in owners) {
                val ownerBindings = next.getValue(owner).toMutableList()
                ownerBindings.removeAll { it.copy(scale = 1f) == binding.copy(scale = 1f) }
                if (policy == RemapPolicy.SWAP && oldSlot != null) {
                    ownerBindings.add(oldSlot)
                }
                next[owner] = ownerBindings
                displaced.add(owner)
            }
        }
        val mine = next.getValue(actionId).toMutableList()
        if (slotIndex != null && slotIndex in mine.indices) {
            mine[slotIndex] = binding
        } else if (binding !in mine) {
            mine.add(binding)
        }
        next[actionId] = mine
        return ActionMap(definitions, next) to RemapResult.Applied(displaced.sorted())
    }

    /** New map without one binding; unknown action/binding is a no-op copy. */
    public fun unbind(
        actionId: String,
        binding: InputBinding,
    ): ActionMap {
        if (actionId !in definitionsById) return this
        val next = LinkedHashMap<String, List<InputBinding>>()
        for (def in definitions) {
            next[def.id] = bindingsFor(def.id).filter { it != binding }
        }
        return ActionMap(definitions, next)
    }

    /** New map keeping definitions but restoring [defaults] bindings for every action. */
    public fun resetToDefaults(defaults: ActionMap): ActionMap {
        val next = LinkedHashMap<String, List<InputBinding>>()
        for (def in definitions) {
            next[def.id] = defaults.bindingsFor(def.id)
        }
        return ActionMap(definitions, next)
    }

    /** Binding-level difference against [other], for "modified" markers in settings. */
    public fun diff(other: ActionMap): Map<String, Pair<List<InputBinding>, List<InputBinding>>> {
        val result = LinkedHashMap<String, Pair<List<InputBinding>, List<InputBinding>>>()
        for (def in definitions) {
            val mine = bindingsFor(def.id).toSet()
            val theirs = other.bindingsFor(def.id).toSet()
            if (mine != theirs) {
                result[def.id] = (mine - theirs).toList() to (theirs - mine).toList()
            }
        }
        return result
    }

    /** Stable text encoding; [decode] is its exact inverse. */
    public fun encode(): String {
        val out = StringBuilder()
        out.append("ma3d-actions 1\n")
        for (definition in definitions) {
            out
                .append("action ")
                .append(definition.id)
                .append(' ')
                .append(definition.kind.name.lowercase())
                .append(' ')
                .append(definition.context)
                .append('\n')
        }
        for (definition in definitions) {
            for (binding in bindingsFor(definition.id)) {
                out
                    .append("bind ")
                    .append(definition.id)
                    .append(' ')
                    .append(binding.encode())
                    .append('\n')
            }
        }
        out.append("end\n")
        return out.toString()
    }

    public companion object {
        /** Parses [encode] output. Throws [IllegalArgumentException] naming the bad line. */
        public fun decode(text: String): ActionMap {
            val definitions = mutableListOf<ActionDefinition>()
            val bindings = LinkedHashMap<String, MutableList<InputBinding>>()
            var sawHeader = false
            var sawEnd = false
            val lines = text.split('\n')
            for ((index, raw) in lines.withIndex()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val lineNumber = index + 1
                when {
                    !sawHeader -> {
                        require(line == "ma3d-actions 1") { "line $lineNumber: expected 'ma3d-actions 1'" }
                        sawHeader = true
                    }
                    line == "end" -> sawEnd = true
                    sawEnd -> throw IllegalArgumentException("line $lineNumber: content after 'end'")
                    line.startsWith("action ") -> {
                        val parts = line.split(' ')
                        require(parts.size == 4) { "line $lineNumber: action needs id, kind, context" }
                        val kind =
                            ActionKind.entries.firstOrNull { it.name.lowercase() == parts[2] }
                                ?: throw IllegalArgumentException("line $lineNumber: unknown action kind '${parts[2]}'")
                        definitions.add(ActionDefinition(parts[1], kind, parts[3]))
                    }
                    line.startsWith("bind ") -> {
                        val parts = line.split(' ', limit = 3)
                        require(parts.size == 3) { "line $lineNumber: bind needs action and binding" }
                        val binding =
                            try {
                                InputBinding.parse(parts[2])
                            } catch (e: IllegalArgumentException) {
                                throw IllegalArgumentException("line $lineNumber: ${e.message}")
                            }
                        bindings.getOrPut(parts[1]) { mutableListOf() }.add(binding)
                    }
                    else -> throw IllegalArgumentException("line $lineNumber: unknown directive")
                }
            }
            require(sawHeader) { "empty action map: missing 'ma3d-actions 1' header" }
            require(sawEnd) { "action map missing 'end'" }
            return ActionMap(definitions, bindings)
        }

        /**
         * Built-in gameplay defaults covering desktop + Android from one map:
         * WASD/stick/touch-joystick move, Space/pad-A/touch button jump,
         * mouse/right-stick/gyro aim. Games replace or extend this.
         */
        public fun gameplayDefaults(): ActionMap {
            val definitions =
                listOf(
                    ActionDefinition("move", ActionKind.AXIS_2D),
                    ActionDefinition("aim", ActionKind.AXIS_2D),
                    ActionDefinition("jump", ActionKind.BUTTON),
                    ActionDefinition("fire", ActionKind.BUTTON),
                    ActionDefinition("sprint", ActionKind.BUTTON),
                    ActionDefinition("interact", ActionKind.BUTTON),
                    ActionDefinition("pause", ActionKind.BUTTON),
                    ActionDefinition("confirm", ActionKind.BUTTON, context = "menu"),
                    ActionDefinition("cancel", ActionKind.BUTTON, context = "menu"),
                )

            fun key(
                control: String,
                part: Int = 0,
                scale: Float = 1f,
            ): InputBinding = InputBinding(InputDeviceKind.KEYBOARD, control, part = part, scale = scale)
            val bindings =
                mapOf(
                    "move" to
                        listOf(
                            key("key.d", part = 0),
                            key("key.a", part = 0, scale = -1f),
                            key("key.w", part = 1),
                            key("key.s", part = 1, scale = -1f),
                            InputBinding(InputDeviceKind.GAMEPAD, "pad.left_stick"),
                            InputBinding(InputDeviceKind.TOUCH, "touch.joystick_left"),
                        ),
                    "aim" to
                        listOf(
                            InputBinding(InputDeviceKind.MOUSE, "mouse.axis_x", part = 0),
                            InputBinding(InputDeviceKind.MOUSE, "mouse.axis_y", part = 1, scale = -1f),
                            InputBinding(InputDeviceKind.GAMEPAD, "pad.right_stick"),
                            InputBinding(InputDeviceKind.TOUCH, "touch.joystick_right"),
                            InputBinding(InputDeviceKind.GYRO, "gyro.yaw_rate", part = 0, scale = -1f),
                            InputBinding(InputDeviceKind.GYRO, "gyro.pitch_rate", part = 1),
                        ),
                    "jump" to
                        listOf(
                            key("key.space"),
                            InputBinding(InputDeviceKind.GAMEPAD, "pad.a"),
                            InputBinding(InputDeviceKind.TOUCH, "touch.button_jump"),
                        ),
                    "fire" to
                        listOf(
                            InputBinding(InputDeviceKind.MOUSE, "mouse.left"),
                            InputBinding(InputDeviceKind.GAMEPAD, "pad.right_trigger"),
                            InputBinding(InputDeviceKind.TOUCH, "touch.button_fire"),
                        ),
                    "sprint" to
                        listOf(
                            key("key.shift_left"),
                            InputBinding(InputDeviceKind.GAMEPAD, "pad.left_stick_click"),
                            InputBinding(InputDeviceKind.TOUCH, "touch.button_sprint"),
                        ),
                    "interact" to
                        listOf(
                            key("key.e"),
                            InputBinding(InputDeviceKind.GAMEPAD, "pad.x"),
                            InputBinding(InputDeviceKind.TOUCH, "touch.button_interact"),
                        ),
                    "pause" to
                        listOf(
                            key("key.escape"),
                            InputBinding(InputDeviceKind.GAMEPAD, "pad.start"),
                            InputBinding(InputDeviceKind.TOUCH, "touch.button_pause"),
                        ),
                    "confirm" to
                        listOf(
                            key("key.enter"),
                            key("key.space"),
                            InputBinding(InputDeviceKind.GAMEPAD, "pad.a"),
                        ),
                    "cancel" to
                        listOf(
                            key("key.escape"),
                            InputBinding(InputDeviceKind.GAMEPAD, "pad.b"),
                        ),
                )
            return ActionMap(definitions, bindings)
        }
    }
}

/** Analog shaping: deadzones, response curves, smoothing, calibration. */
public object AxisProcessing {
    /** Axial deadzone with rescaling so the remaining range still reaches 1. */
    public fun axialDeadzone(
        value: Float,
        deadzone: Float,
    ): Float {
        require(deadzone in 0f..0.95f) { "deadzone must be in [0, 0.95]" }
        val magnitude = abs(value)
        if (magnitude <= deadzone) return 0f
        val scaled = (magnitude - deadzone) / (1f - deadzone)
        return (if (value > 0f) scaled else -scaled).coerceIn(-1f, 1f)
    }

    /** Radial (circular) deadzone for sticks: direction preserved, magnitude rescaled. */
    public fun radialDeadzone(
        x: Float,
        y: Float,
        deadzone: Float,
    ): Pair<Float, Float> {
        require(deadzone in 0f..0.95f) { "deadzone must be in [0, 0.95]" }
        val magnitude = sqrt(x * x + y * y)
        if (magnitude <= deadzone || magnitude == 0f) return 0f to 0f
        val scaled = ((magnitude - deadzone) / (1f - deadzone)).coerceAtMost(1f)
        return (x / magnitude * scaled) to (y / magnitude * scaled)
    }

    /** Response curve: exponent > 1 gives finer low-end control (aim), < 1 snappier. */
    public fun responseCurve(
        value: Float,
        exponent: Float,
    ): Float {
        require(exponent > 0f) { "curve exponent must be positive" }
        val magnitude = abs(value).coerceAtMost(1f)
        val curved = magnitude.toDouble().pow(exponent.toDouble()).toFloat()
        return if (value < 0f) -curved else curved
    }

    /** Anti-deadzone: lifts small outputs so games with big built-in deadzones still respond. */
    public fun antiDeadzone(
        value: Float,
        amount: Float,
    ): Float {
        require(amount in 0f..0.9f) { "anti-deadzone must be in [0, 0.9]" }
        if (value == 0f) return 0f
        val magnitude = amount + abs(value).coerceAtMost(1f) * (1f - amount)
        return if (value < 0f) -magnitude else magnitude
    }

    /** Trigger as button with hysteresis, so a resting finger near the threshold cannot flicker. */
    public fun triggerPressed(
        value: Float,
        wasPressed: Boolean,
        pressThreshold: Float = 0.55f,
        releaseThreshold: Float = 0.35f,
    ): Boolean {
        require(releaseThreshold < pressThreshold) { "release threshold must be below press threshold" }
        return if (wasPressed) value > releaseThreshold else value >= pressThreshold
    }

    /** Frame-rate independent exponential smoothing factor for [halfLifeSeconds]. */
    public fun smoothingAlpha(
        dtSeconds: Float,
        halfLifeSeconds: Float,
    ): Float {
        require(dtSeconds >= 0f && halfLifeSeconds > 0f) { "dt >= 0 and half-life > 0 required" }
        if (dtSeconds == 0f) return 0f
        return 1f - 0.5.toDouble().pow((dtSeconds / halfLifeSeconds).toDouble()).toFloat()
    }

    public fun smooth(
        current: Float,
        target: Float,
        dtSeconds: Float,
        halfLifeSeconds: Float,
    ): Float = current + (target - current) * smoothingAlpha(dtSeconds, halfLifeSeconds)
}

/** Per-stick calibration captured from a resting + full-deflection sample set. */
public data class StickCalibration(
    public val centerX: Float = 0f,
    public val centerY: Float = 0f,
    public val rangeX: Float = 1f,
    public val rangeY: Float = 1f,
) {
    init {
        require(rangeX > 0.2f && rangeY > 0.2f) { "calibration range too small to be a real stick" }
    }

    /** Applies center/range correction, clamped to the unit circle. */
    public fun apply(
        x: Float,
        y: Float,
    ): Pair<Float, Float> {
        var cx = ((x - centerX) / rangeX).coerceIn(-1f, 1f)
        var cy = ((y - centerY) / rangeY).coerceIn(-1f, 1f)
        val magnitude = sqrt(cx * cx + cy * cy)
        if (magnitude > 1f) {
            cx /= magnitude
            cy /= magnitude
        }
        return cx to cy
    }

    public companion object {
        /** Builds calibration from resting samples (mean = center) and observed extremes. */
        public fun fromSamples(
            resting: List<Pair<Float, Float>>,
            extremes: List<Pair<Float, Float>>,
        ): StickCalibration {
            require(resting.isNotEmpty()) { "need at least one resting sample" }
            val centerX = resting.sumOf { it.first.toDouble() }.toFloat() / resting.size
            val centerY = resting.sumOf { it.second.toDouble() }.toFloat() / resting.size
            val rangeX = extremes.maxOfOrNull { abs(it.first - centerX) } ?: 1f
            val rangeY = extremes.maxOfOrNull { abs(it.second - centerY) } ?: 1f
            return StickCalibration(centerX, centerY, rangeX.coerceAtLeast(0.21f), rangeY.coerceAtLeast(0.21f))
        }
    }
}

/** Snapshot of one action after evaluation. */
public data class ActionValue(
    public val pressed: Boolean = false,
    public val justPressed: Boolean = false,
    public val justReleased: Boolean = false,
    public val axis1: Float = 0f,
    public val axisX: Float = 0f,
    public val axisY: Float = 0f,
    /** Seconds the button has been held (0 when not pressed); caller supplies dt. */
    public val heldSeconds: Float = 0f,
)

/**
 * Turns raw control values into action values, once per frame/tick.
 *
 * Raw values are keyed by control id (`key.w` -> 1f, `pad.left_stick_x` ->
 * 0.4f). Digital controls use >= 0.5 as pressed, except gamepad triggers
 * which use hysteresis via [AxisProcessing.triggerPressed]. Chord bindings
 * shadow plain bindings of the same control while their modifiers are held.
 * Only actions whose context is in the active set evaluate; switching
 * context releases everything cleanly (justReleased fires once).
 */
public class ActionEvaluator(
    private var map: ActionMap,
) {
    private val previous = LinkedHashMap<String, ActionValue>()
    private var activeContexts: Set<String> = setOf(ActionDefinition.DEFAULT_CONTEXT)

    public fun setMap(newMap: ActionMap) {
        map = newMap
    }

    public fun setActiveContexts(contexts: Set<String>) {
        activeContexts = contexts
    }

    public fun activeContexts(): Set<String> = activeContexts

    /** Evaluates every action; [dtSeconds] advances held-time accounting. */
    public fun evaluate(
        raw: Map<String, Float>,
        dtSeconds: Float = 0f,
    ): Map<String, ActionValue> {
        val result = LinkedHashMap<String, ActionValue>()
        val shadowedControls = shadowedPlainControls(raw)
        for (definition in map.definitions) {
            val value =
                if (definition.context !in activeContexts) {
                    releasedValue(definition.id)
                } else {
                    evaluateAction(definition, raw, shadowedControls, dtSeconds)
                }
            result[definition.id] = value
            previous[definition.id] = value
        }
        return result
    }

    private fun releasedValue(actionId: String): ActionValue {
        val was = previous[actionId]
        return ActionValue(justReleased = was?.pressed == true)
    }

    /** Controls whose plain bindings are currently shadowed by a held chord. */
    private fun shadowedPlainControls(raw: Map<String, Float>): Set<String> {
        val shadowed = mutableSetOf<String>()
        for (definition in map.definitions) {
            if (definition.context !in activeContexts) continue
            for (binding in map.bindingsFor(definition.id)) {
                if (binding.isChord && binding.modifiers.all { (raw[it] ?: 0f) >= 0.5f }) {
                    shadowed.add(binding.control)
                }
            }
        }
        return shadowed
    }

    private class Accumulator {
        var pressed: Boolean = false
        var axis1: Float = 0f
        var axisX: Float = 0f
        var axisY: Float = 0f
    }

    private fun evaluateAction(
        definition: ActionDefinition,
        raw: Map<String, Float>,
        shadowedControls: Set<String>,
        dtSeconds: Float,
    ): ActionValue {
        val acc = Accumulator()
        for (binding in map.bindingsFor(definition.id)) {
            if (!binding.isChord && binding.control in shadowedControls) continue
            if (binding.isChord && !binding.modifiers.all { (raw[it] ?: 0f) >= 0.5f }) continue
            accumulate(definition, binding, raw, acc)
        }
        val axis1 = acc.axis1.coerceIn(-1f, 1f)
        var axisX = acc.axisX
        var axisY = acc.axisY
        val magnitude = sqrt(axisX * axisX + axisY * axisY)
        if (magnitude > 1f) {
            axisX /= magnitude
            axisY /= magnitude
        }
        val pressed =
            if (definition.kind == ActionKind.BUTTON) {
                acc.pressed
            } else {
                abs(axis1) >= 0.5f || magnitude >= 0.5f
            }
        val was = previous[definition.id]
        val held = if (pressed) (was?.heldSeconds ?: 0f) + dtSeconds else 0f
        return ActionValue(
            pressed = pressed,
            justPressed = pressed && was?.pressed != true,
            justReleased = !pressed && was?.pressed == true,
            axis1 = axis1,
            axisX = axisX,
            axisY = axisY,
            heldSeconds = held,
        )
    }

    private fun accumulate(
        definition: ActionDefinition,
        binding: InputBinding,
        raw: Map<String, Float>,
        acc: Accumulator,
    ) {
        when (definition.kind) {
            ActionKind.BUTTON -> {
                if (buttonDown(definition, binding, raw)) acc.pressed = true
            }
            ActionKind.AXIS_1D -> {
                val contribution = (raw[binding.control] ?: 0f) * binding.scale
                if (abs(contribution) > abs(acc.axis1)) acc.axis1 = contribution
            }
            ActionKind.AXIS_2D -> accumulate2d(binding, raw, acc)
        }
    }

    private fun buttonDown(
        definition: ActionDefinition,
        binding: InputBinding,
        raw: Map<String, Float>,
    ): Boolean {
        val rawValue = raw[binding.control] ?: 0f
        return if (binding.control.contains("trigger")) {
            AxisProcessing.triggerPressed(rawValue, previous[definition.id]?.pressed == true)
        } else {
            rawValue >= 0.5f
        }
    }

    private fun accumulate2d(
        binding: InputBinding,
        raw: Map<String, Float>,
        acc: Accumulator,
    ) {
        if (isStickControl(binding.control)) {
            val sx = (raw[binding.control + "_x"] ?: 0f) * binding.scale
            val sy = (raw[binding.control + "_y"] ?: 0f) * binding.scale
            val candidate = sqrt(sx * sx + sy * sy)
            val current = sqrt(acc.axisX * acc.axisX + acc.axisY * acc.axisY)
            if (candidate > current) {
                acc.axisX = sx
                acc.axisY = sy
            }
        } else {
            val contribution = (raw[binding.control] ?: 0f) * binding.scale
            if (binding.part == 0) acc.axisX += contribution else acc.axisY += contribution
        }
    }

    private fun isStickControl(control: String): Boolean =
        control.endsWith("_stick") || control.endsWith("joystick_left") || control.endsWith("joystick_right")
}

/** State of a "press any key/button" remap capture in the settings UI. */
public sealed interface CaptureState {
    public data object Idle : CaptureState

    public data class Listening(
        public val actionId: String,
        public val slotIndex: Int?,
        public val startedAtMillis: Long,
    ) : CaptureState

    public data class Captured(
        public val actionId: String,
        public val binding: InputBinding,
    ) : CaptureState

    public data class Cancelled(
        public val reason: String,
    ) : CaptureState
}

/**
 * Remap capture session: listens for the next meaningful input, ignoring
 * axis noise below [axisCaptureThreshold], treating Escape/Back as cancel
 * (unless the action being remapped is itself cancel/pause), and timing out
 * so a forgotten listening state cannot eat gameplay input forever.
 */
public class RemapCaptureSession(
    public val axisCaptureThreshold: Float = 0.7f,
    public val timeoutMillis: Long = 10_000L,
) {
    public var state: CaptureState = CaptureState.Idle
        private set

    public fun begin(
        actionId: String,
        slotIndex: Int?,
        nowMillis: Long,
    ) {
        state = CaptureState.Listening(actionId, slotIndex, nowMillis)
    }

    public fun cancel(reason: String = "cancelled by user") {
        state = CaptureState.Cancelled(reason)
    }

    /**
     * Feeds one raw control change. Returns the captured binding when the
     * session completes, null while still listening (or not listening).
     */
    public fun onRawInput(
        device: InputDeviceKind,
        control: String,
        value: Float,
        nowMillis: Long,
    ): InputBinding? {
        val listening = state as? CaptureState.Listening ?: return null
        if (nowMillis - listening.startedAtMillis > timeoutMillis) {
            state = CaptureState.Cancelled("timed out")
            return null
        }
        val isCancelControl = control == "key.escape" || control == "pad.b"
        val remappingCancel = listening.actionId == "cancel" || listening.actionId == "pause"
        if (isCancelControl && !remappingCancel && value >= 0.5f) {
            state = CaptureState.Cancelled("cancel control pressed")
            return null
        }
        val isAxis = control.contains("_x") || control.contains("_y") || control.contains("trigger")
        val threshold = if (isAxis) axisCaptureThreshold else 0.5f
        if (abs(value) < threshold) return null
        val binding =
            InputBinding(
                device = device,
                control = control,
                scale = if (value < 0f) -1f else 1f,
            )
        state = CaptureState.Captured(listening.actionId, binding)
        return binding
    }

    /** Poll-based timeout check for UIs that render a countdown. */
    public fun tick(nowMillis: Long): CaptureState {
        val listening = state as? CaptureState.Listening
        if (listening != null && nowMillis - listening.startedAtMillis > timeoutMillis) {
            state = CaptureState.Cancelled("timed out")
        }
        return state
    }

    public fun reset() {
        state = CaptureState.Idle
    }
}
