package dev.ma3d.android

import kotlin.math.abs

/*
 * Complete Android input translation: every event family GameActivity can
 * deliver, turned into the engine's control-value model.
 *
 * MainActivity converts MotionEvent/KeyEvent into the raw models here
 * (historical batches included); [CompleteInputTranslator] owns the state
 * that makes input correct rather than merely present:
 *
 * - pointer identity across batches (ids, not indices — indices shuffle
 *   when a finger lifts),
 * - historical samples replayed in timestamp order so velocity and
 *   gesture recognition see the real path, not just frame endpoints,
 * - cancel/focus-loss clearing every held control (the stuck-key bug),
 * - key repeat suppression for action edges (holding jump must not
 *   re-trigger jump), while text input still sees repeats,
 * - gamepad triggers as buttons with hysteresis, hat axes as dpad,
 * - stylus pressure/tilt/hover and mouse wheel/buttons as controls.
 *
 * Control ids follow the kmp-core naming convention (`key.w`, `pad.a`,
 * `touch.pointer_0_x`, `stylus.pressure`, `mouse.wheel_y`) so the same
 * ActionMap bindings work on desktop and Android. Pure Kotlin: unit
 * tests cover the state machine; instrumented tests feed real
 * MotionEvent/KeyEvent objects through the activity on an emulator.
 * Physical stylus tilt, gyro bias and haptic strength remain
 * real-device properties no emulator can verify.
 */

/** Raw pointer tool, mirroring MotionEvent tool types. */
public enum class RawTool {
    FINGER,
    STYLUS,
    ERASER,
    MOUSE,
    UNKNOWN,
}

/** One pointer inside a (possibly historical) motion batch. */
public data class RawPointer(
    public val pointerId: Int,
    public val position: Vec2,
    public val tool: RawTool = RawTool.FINGER,
    public val pressure: Float = 1f,
    public val tiltRadians: Float = 0f,
    public val orientationRadians: Float = 0f,
    public val hoverDistance: Float = 0f,
    public val buttonState: Int = 0,
)

/** One motion sample: an action plus every pointer it carries. */
public data class RawMotionBatch(
    public val action: MotionAction,
    public val actionPointerId: Int,
    public val pointers: List<RawPointer>,
    public val eventTimeMillis: Long,
    public val sourceMask: Int = 0,
    public val axisValues: Map<String, Float> = emptyMap(),
)

public enum class MotionAction {
    DOWN,
    POINTER_DOWN,
    MOVE,
    POINTER_UP,
    UP,
    CANCEL,
    HOVER_MOVE,
    HOVER_ENTER,
    HOVER_EXIT,
    SCROLL,
    BUTTON_PRESS,
    BUTTON_RELEASE,
}

/** One key event, hardware keyboard or gamepad button. */
public data class RawKeyEvent(
    public val keyCode: Int,
    public val isDown: Boolean,
    public val repeatCount: Int = 0,
    public val metaState: Int = 0,
    public val sourceMask: Int = 0,
    public val eventTimeMillis: Long = 0L,
    public val unicodeChar: Int = 0,
)

/** Control values after one event, plus the edges it produced. */
public data class InputSnapshot(
    public val values: Map<String, Float>,
    public val pressedEdges: Set<String>,
    public val releasedEdges: Set<String>,
    public val activePointerIds: Set<Int>,
    public val lastTool: RawTool,
) {
    public fun value(controlId: String): Float = values[controlId] ?: 0f

    public fun isPressed(controlId: String): Boolean = value(controlId) > 0.5f
}

/**
 * Stateful translator from raw Android events to control values.
 * Not thread-safe: feed it from the UI thread, like the events arrive.
 */
public class CompleteInputTranslator(
    surfaceWidthPx: Float = 0f,
    surfaceHeightPx: Float = 0f,
) {
    public var surfaceWidthPx: Float = surfaceWidthPx
        private set
    public var surfaceHeightPx: Float = surfaceHeightPx
        private set

    /** Surface resized/rotated: normalized touch follows the new size. */
    public fun resize(
        widthPx: Float,
        heightPx: Float,
    ) {
        require(widthPx >= 0f && heightPx >= 0f) { "surface size must not be negative" }
        surfaceWidthPx = widthPx
        surfaceHeightPx = heightPx
    }

    private val values = LinkedHashMap<String, Float>()
    private val pointers = LinkedHashMap<Int, RawPointer>()
    private val heldKeys = LinkedHashSet<Int>()
    private var leftTriggerPressed: Boolean = false
    private var rightTriggerPressed: Boolean = false
    private var lastTool: RawTool = RawTool.UNKNOWN
    private var lastEventTimeMillis: Long = Long.MIN_VALUE

    /** Events dropped because their timestamp went backwards (driver bug). */
    public var droppedOutOfOrderEvents: Int = 0
        private set

    public fun snapshot(
        pressedEdges: Set<String> = emptySet(),
        releasedEdges: Set<String> = emptySet(),
    ): InputSnapshot =
        InputSnapshot(
            values = values.toMap(),
            pressedEdges = pressedEdges,
            releasedEdges = releasedEdges,
            activePointerIds = pointers.keys.toSet(),
            lastTool = lastTool,
        )

    /**
     * Feeds one motion batch (call once per historical sample, oldest
     * first, then the current sample — [expandHistorical] does that).
     */
    public fun onMotion(batch: RawMotionBatch): InputSnapshot {
        if (batch.eventTimeMillis < lastEventTimeMillis) {
            droppedOutOfOrderEvents++
            return snapshot()
        }
        lastEventTimeMillis = batch.eventTimeMillis
        val pressed = LinkedHashSet<String>()
        val released = LinkedHashSet<String>()
        when (batch.action) {
            MotionAction.DOWN, MotionAction.POINTER_DOWN -> {
                for (pointer in batch.pointers) {
                    pointers[pointer.pointerId] = pointer
                    lastTool = pointer.tool
                }
                setControl("touch.count", pointers.size.toFloat(), pressed, released)
                updatePointerControls(pressed, released)
            }
            MotionAction.MOVE, MotionAction.HOVER_MOVE -> {
                for (pointer in batch.pointers) {
                    if (pointer.pointerId in pointers || batch.action == MotionAction.HOVER_MOVE) {
                        pointers[pointer.pointerId] = pointer
                        lastTool = pointer.tool
                    }
                }
                updatePointerControls(pressed, released)
            }
            MotionAction.HOVER_ENTER -> {
                for (pointer in batch.pointers) {
                    pointers[pointer.pointerId] = pointer
                    lastTool = pointer.tool
                }
                updatePointerControls(pressed, released)
            }
            MotionAction.POINTER_UP, MotionAction.UP, MotionAction.HOVER_EXIT -> {
                pointers.remove(batch.actionPointerId)
                if (batch.action == MotionAction.UP) pointers.clear()
                setControl("touch.count", pointers.size.toFloat(), pressed, released)
                updatePointerControls(pressed, released)
            }
            MotionAction.CANCEL -> {
                pointers.clear()
                setControl("touch.count", 0f, pressed, released)
                updatePointerControls(pressed, released)
            }
            MotionAction.SCROLL -> {
                val wheelX = batch.axisValues["mouse.wheel_x"] ?: 0f
                val wheelY = batch.axisValues["mouse.wheel_y"] ?: 0f
                // Wheel is a delta control: accumulate, gameplay drains it.
                values["mouse.wheel_x"] = (values["mouse.wheel_x"] ?: 0f) + wheelX
                values["mouse.wheel_y"] = (values["mouse.wheel_y"] ?: 0f) + wheelY
            }
            MotionAction.BUTTON_PRESS, MotionAction.BUTTON_RELEASE -> {
                for (pointer in batch.pointers) updateMouseButtons(pointer.buttonState, pressed, released)
            }
        }
        for ((axis, rawValue) in batch.axisValues) {
            if (axis.startsWith("pad.")) updateGamepadAxis(axis, rawValue, pressed, released)
        }
        return snapshot(pressed, released)
    }

    /** Feeds one key event; repeat downs produce no new pressed edge. */
    public fun onKey(event: RawKeyEvent): InputSnapshot {
        val pressed = LinkedHashSet<String>()
        val released = LinkedHashSet<String>()
        val controlId = AndroidKeyNames.controlIdFor(event.keyCode, event.sourceMask)
        if (event.isDown) {
            if (heldKeys.add(event.keyCode)) {
                setControl(controlId, 1f, pressed, released)
            }
            if (event.unicodeChar > 0) {
                values["key.last_unicode"] = event.unicodeChar.toFloat()
            }
        } else {
            if (heldKeys.remove(event.keyCode)) {
                setControl(controlId, 0f, pressed, released)
            }
        }
        updateModifiers(event.metaState, pressed, released)
        return snapshot(pressed, released)
    }

    /**
     * Focus loss / pause: release everything. Without this, alt-tabbing
     * with W held leaves the character running forever on return.
     */
    public fun onFocusLost(): InputSnapshot {
        val released = LinkedHashSet<String>()
        for ((controlId, value) in values.toMap()) {
            if (value != 0f && !controlId.startsWith("mouse.wheel")) {
                values[controlId] = 0f
                released += controlId
            }
        }
        pointers.clear()
        heldKeys.clear()
        leftTriggerPressed = false
        rightTriggerPressed = false
        values["touch.count"] = 0f
        return snapshot(releasedEdges = released)
    }

    /** Drains accumulated wheel deltas (call once per frame). */
    public fun drainWheel(): Pair<Float, Float> {
        val wheelX = values["mouse.wheel_x"] ?: 0f
        val wheelY = values["mouse.wheel_y"] ?: 0f
        values["mouse.wheel_x"] = 0f
        values["mouse.wheel_y"] = 0f
        return wheelX to wheelY
    }

    private fun setControl(
        controlId: String,
        value: Float,
        pressed: MutableSet<String>,
        released: MutableSet<String>,
    ) {
        val previous = values[controlId] ?: 0f
        values[controlId] = value
        if (previous <= 0.5f && value > 0.5f) pressed += controlId
        if (previous > 0.5f && value <= 0.5f) released += controlId
    }

    private fun updatePointerControls(
        pressed: MutableSet<String>,
        released: MutableSet<String>,
    ) {
        val primary = pointers.values.firstOrNull()
        if (primary == null) {
            for (controlId in listOf("touch.primary_x", "touch.primary_y", "touch.primary_down")) {
                setControl(controlId, 0f, pressed, released)
            }
            setControl("stylus.pressure", 0f, pressed, released)
            setControl("stylus.hover", 0f, pressed, released)
            for (slot in 0 until MAX_POINTER_SLOTS) {
                setControl("touch.pointer_$slot" + "_down", 0f, pressed, released)
            }
            return
        }
        val normalizedX =
            if (surfaceWidthPx > 0f) (primary.position.x / surfaceWidthPx).coerceIn(0f, 1f) else primary.position.x
        val normalizedY =
            if (surfaceHeightPx > 0f) (primary.position.y / surfaceHeightPx).coerceIn(0f, 1f) else primary.position.y
        values["touch.primary_x"] = normalizedX
        values["touch.primary_y"] = normalizedY
        setControl("touch.primary_down", if (primary.pressure > 0f) 1f else 0f, pressed, released)
        values["touch.primary_pressure"] = primary.pressure.coerceIn(0f, 1f)
        if (primary.tool == RawTool.STYLUS || primary.tool == RawTool.ERASER) {
            values["stylus.pressure"] = primary.pressure.coerceIn(0f, 1f)
            values["stylus.tilt"] = primary.tiltRadians
            values["stylus.orientation"] = primary.orientationRadians
            values["stylus.eraser"] = if (primary.tool == RawTool.ERASER) 1f else 0f
            setControl(
                "stylus.hover",
                if (primary.hoverDistance > 0f && primary.pressure == 0f) 1f else 0f,
                pressed,
                released,
            )
        }
        if (primary.tool == RawTool.MOUSE) {
            updateMouseButtons(primary.buttonState, pressed, released)
        }
        // Every active pointer gets stable slot controls in touch order,
        // so two-finger gameplay reads pointer_0/pointer_1 without
        // caring which Android pointer ids the driver assigned.
        pointers.values.forEachIndexed { slot, pointer ->
            val prefix = "touch.pointer_$slot"
            values[prefix + "_x"] =
                if (surfaceWidthPx > 0f) {
                    (pointer.position.x / surfaceWidthPx).coerceIn(0f, 1f)
                } else {
                    pointer.position.x
                }
            values[prefix + "_y"] =
                if (surfaceHeightPx > 0f) {
                    (pointer.position.y / surfaceHeightPx).coerceIn(0f, 1f)
                } else {
                    pointer.position.y
                }
            setControl(prefix + "_down", if (pointer.pressure > 0f) 1f else 0f, pressed, released)
            values[prefix + "_pressure"] = pointer.pressure.coerceIn(0f, 1f)
        }
        for (slot in pointers.size until MAX_POINTER_SLOTS) {
            setControl("touch.pointer_$slot" + "_down", 0f, pressed, released)
        }
    }

    private fun updateMouseButtons(
        buttonState: Int,
        pressed: MutableSet<String>,
        released: MutableSet<String>,
    ) {
        // MotionEvent BUTTON_PRIMARY/SECONDARY/TERTIARY/BACK/FORWARD bits.
        setControl("mouse.left", if (buttonState and 0x1 != 0) 1f else 0f, pressed, released)
        setControl("mouse.right", if (buttonState and 0x2 != 0) 1f else 0f, pressed, released)
        setControl("mouse.middle", if (buttonState and 0x4 != 0) 1f else 0f, pressed, released)
        setControl("mouse.back", if (buttonState and 0x8 != 0) 1f else 0f, pressed, released)
        setControl("mouse.forward", if (buttonState and 0x10 != 0) 1f else 0f, pressed, released)
    }

    private fun updateGamepadAxis(
        axis: String,
        rawValue: Float,
        pressed: MutableSet<String>,
        released: MutableSet<String>,
    ) {
        when (axis) {
            "pad.left_trigger", "pad.right_trigger" -> {
                val clamped = rawValue.coerceIn(0f, 1f)
                values[axis] = clamped
                val isLeft = axis == "pad.left_trigger"
                val wasPressed = if (isLeft) leftTriggerPressed else rightTriggerPressed
                val nowPressed =
                    when {
                        !wasPressed && clamped >= TRIGGER_PRESS -> true
                        wasPressed && clamped <= TRIGGER_RELEASE -> false
                        else -> wasPressed
                    }
                if (isLeft) leftTriggerPressed = nowPressed else rightTriggerPressed = nowPressed
                setControl("$axis" + "_button", if (nowPressed) 1f else 0f, pressed, released)
            }
            "pad.hat_x" -> {
                setControl("pad.dpad_left", if (rawValue < -0.5f) 1f else 0f, pressed, released)
                setControl("pad.dpad_right", if (rawValue > 0.5f) 1f else 0f, pressed, released)
            }
            "pad.hat_y" -> {
                setControl("pad.dpad_up", if (rawValue < -0.5f) 1f else 0f, pressed, released)
                setControl("pad.dpad_down", if (rawValue > 0.5f) 1f else 0f, pressed, released)
            }
            else -> values[axis] = rawValue.coerceIn(-1f, 1f)
        }
    }

    private fun updateModifiers(
        metaState: Int,
        pressed: MutableSet<String>,
        released: MutableSet<String>,
    ) {
        setControl("key.shift", if (metaState and 0x1 != 0) 1f else 0f, pressed, released)
        setControl("key.alt", if (metaState and 0x2 != 0) 1f else 0f, pressed, released)
        setControl("key.ctrl", if (metaState and 0x1000 != 0) 1f else 0f, pressed, released)
        setControl("key.meta", if (metaState and 0x10000 != 0) 1f else 0f, pressed, released)
    }

    public companion object {
        public const val MAX_POINTER_SLOTS: Int = 4
        public const val TRIGGER_PRESS: Float = 0.55f
        public const val TRIGGER_RELEASE: Float = 0.35f

        /**
         * Orders historical + current batches for replay: oldest first,
         * stable for equal timestamps, duplicates (same time, action and
         * pointer set) collapsed — some drivers repeat the last
         * historical sample as the current one.
         */
        public fun expandHistorical(batches: List<RawMotionBatch>): List<RawMotionBatch> {
            val sorted = batches.sortedBy { it.eventTimeMillis }
            val result = mutableListOf<RawMotionBatch>()
            for (batch in sorted) {
                val previous = result.lastOrNull()
                val duplicate =
                    previous != null &&
                        previous.eventTimeMillis == batch.eventTimeMillis &&
                        previous.action == batch.action &&
                        previous.pointers == batch.pointers
                if (!duplicate) result += batch
            }
            return result
        }
    }
}

/** Android keycode -> engine control id (`key.w`, `pad.a`, ...). */
public object AndroidKeyNames {
    // KeyEvent keycodes (public SDK values) for the controls games bind.
    private val keyboardNames: Map<Int, String> =
        mapOf(
            19 to "key.up",
            20 to "key.down",
            21 to "key.left",
            22 to "key.right",
            29 to "key.a",
            30 to "key.b",
            31 to "key.c",
            32 to "key.d",
            33 to "key.e",
            34 to "key.f",
            35 to "key.g",
            36 to "key.h",
            37 to "key.i",
            38 to "key.j",
            39 to "key.k",
            40 to "key.l",
            41 to "key.m",
            42 to "key.n",
            43 to "key.o",
            44 to "key.p",
            45 to "key.q",
            46 to "key.r",
            47 to "key.s",
            48 to "key.t",
            49 to "key.u",
            50 to "key.v",
            51 to "key.w",
            52 to "key.x",
            53 to "key.y",
            54 to "key.z",
            62 to "key.space",
            66 to "key.enter",
            67 to "key.backspace",
            61 to "key.tab",
            111 to "key.escape",
            59 to "key.shift_left",
            60 to "key.shift_right",
            113 to "key.ctrl_left",
            114 to "key.ctrl_right",
            57 to "key.alt_left",
            58 to "key.alt_right",
            4 to "key.back",
            82 to "key.menu",
            7 to "key.0",
            8 to "key.1",
            9 to "key.2",
            10 to "key.3",
            11 to "key.4",
            12 to "key.5",
            13 to "key.6",
            14 to "key.7",
            15 to "key.8",
            16 to "key.9",
            131 to "key.f1",
            132 to "key.f2",
            133 to "key.f3",
            134 to "key.f4",
            135 to "key.f5",
            136 to "key.f6",
            137 to "key.f7",
            138 to "key.f8",
            139 to "key.f9",
            140 to "key.f10",
            141 to "key.f11",
            142 to "key.f12",
            92 to "key.page_up",
            93 to "key.page_down",
            122 to "key.home",
            123 to "key.end",
            124 to "key.insert",
            112 to "key.delete",
            115 to "key.caps_lock",
            144 to "key.numpad_0",
            145 to "key.numpad_1",
            146 to "key.numpad_2",
            147 to "key.numpad_3",
            148 to "key.numpad_4",
            149 to "key.numpad_5",
            150 to "key.numpad_6",
            151 to "key.numpad_7",
            152 to "key.numpad_8",
            153 to "key.numpad_9",
            160 to "key.numpad_enter",
            68 to "key.grave",
            69 to "key.minus",
            70 to "key.equals",
            71 to "key.left_bracket",
            72 to "key.right_bracket",
            73 to "key.backslash",
            74 to "key.semicolon",
            75 to "key.apostrophe",
            76 to "key.slash",
            55 to "key.comma",
            56 to "key.period",
        )

    private val gamepadNames: Map<Int, String> =
        mapOf(
            96 to "pad.a",
            97 to "pad.b",
            99 to "pad.x",
            100 to "pad.y",
            102 to "pad.left_bumper",
            103 to "pad.right_bumper",
            104 to "pad.left_trigger_button",
            105 to "pad.right_trigger_button",
            106 to "pad.left_stick_button",
            107 to "pad.right_stick_button",
            108 to "pad.start",
            109 to "pad.select",
            110 to "pad.mode",
            19 to "pad.dpad_up",
            20 to "pad.dpad_down",
            21 to "pad.dpad_left",
            22 to "pad.dpad_right",
        )

    public const val SOURCE_GAMEPAD: Int = 0x00000401
    public const val SOURCE_JOYSTICK: Int = 0x01000010

    /**
     * Control id for [keyCode]. Dpad keycodes double as keyboard arrows,
     * so the source mask decides whether they are `pad.dpad_*` or
     * `key.up` etc. Unknown codes keep a stable `key.code_<n>` id so
     * remapping can still bind them.
     */
    public fun controlIdFor(
        keyCode: Int,
        sourceMask: Int,
    ): String {
        val fromGamepad =
            sourceMask and SOURCE_GAMEPAD == SOURCE_GAMEPAD ||
                sourceMask and SOURCE_JOYSTICK == SOURCE_JOYSTICK ||
                keyCode in 96..110
        if (fromGamepad) {
            gamepadNames[keyCode]?.let { return it }
        }
        return keyboardNames[keyCode] ?: "key.code_$keyCode"
    }
}

/** Semantics node as the TalkBack bridge consumes it (pure model). */
public data class TalkBackNode(
    public val id: String,
    public val label: String,
    public val role: String,
    public val hint: String? = null,
    public val stateDescription: String? = null,
    public val enabled: Boolean = true,
    public val focusable: Boolean = true,
    public val clickable: Boolean = false,
    public val valuePercent: Float? = null,
    public val bounds: IntArray = intArrayOf(0, 0, 0, 0),
    public val children: List<TalkBackNode> = emptyList(),
) {
    init {
        require(id.isNotBlank()) { "node id must not be blank" }
        require(bounds.size == 4) { "bounds must be left, top, right, bottom" }
        require(valuePercent == null || valuePercent in 0f..100f) { "valuePercent must be in [0, 100]" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TalkBackNode) return false
        return id == other.id &&
            label == other.label &&
            role == other.role &&
            hint == other.hint &&
            stateDescription == other.stateDescription &&
            enabled == other.enabled &&
            focusable == other.focusable &&
            clickable == other.clickable &&
            valuePercent == other.valuePercent &&
            bounds.contentEquals(other.bounds) &&
            children == other.children
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + bounds.contentHashCode()
        result = 31 * result + children.hashCode()
        return result
    }
}

/**
 * Fields MainActivity copies into a real `AccessibilityNodeInfo`.
 * Keeping the mapping pure lets unit tests verify TalkBack semantics
 * (class name, content description, actions, range info) without an
 * emulator, and instrumented tests verify the real node accepts them.
 */
public data class AccessibilityNodeFields(
    public val className: String,
    public val contentDescription: String,
    public val hintText: String?,
    public val stateDescription: String?,
    public val isEnabled: Boolean,
    public val isFocusable: Boolean,
    public val isClickable: Boolean,
    public val actions: List<String>,
    public val rangeMin: Float?,
    public val rangeMax: Float?,
    public val rangeCurrent: Float?,
)

public object TalkBackBridge {
    private val classNames: Map<String, String> =
        mapOf(
            "button" to "android.widget.Button",
            "toggle" to "android.widget.Switch",
            "checkbox" to "android.widget.CheckBox",
            "radio" to "android.widget.RadioButton",
            "slider" to "android.widget.SeekBar",
            "text_field" to "android.widget.EditText",
            "heading" to "android.widget.TextView",
            "text" to "android.widget.TextView",
            "image" to "android.widget.ImageView",
            "list" to "android.widget.ListView",
            "progress" to "android.widget.ProgressBar",
            "tab" to "android.app.ActionBar\$Tab",
            "dialog" to "android.app.Dialog",
        )

    public fun fieldsFor(node: TalkBackNode): AccessibilityNodeFields {
        val actions = mutableListOf<String>()
        if (node.clickable && node.enabled) actions += "click"
        if (node.role == "slider" && node.enabled) {
            actions += "scroll_forward"
            actions += "scroll_backward"
        }
        if (node.focusable) actions += "accessibility_focus"
        val isRange = node.role == "slider" || node.role == "progress"
        return AccessibilityNodeFields(
            className = classNames[node.role] ?: "android.view.View",
            contentDescription = node.label,
            hintText = node.hint,
            stateDescription = node.stateDescription,
            isEnabled = node.enabled,
            isFocusable = node.focusable,
            isClickable = node.clickable,
            actions = actions,
            rangeMin = if (isRange) 0f else null,
            rangeMax = if (isRange) 100f else null,
            rangeCurrent = if (isRange) node.valuePercent ?: 0f else null,
        )
    }

    /** Depth-first focus order TalkBack will traverse. */
    public fun focusOrder(root: TalkBackNode): List<TalkBackNode> {
        val order = mutableListOf<TalkBackNode>()

        fun visit(node: TalkBackNode) {
            if (node.focusable && node.enabled && node.label.isNotBlank()) order += node
            node.children.forEach(::visit)
        }
        visit(root)
        return order
    }

    /**
     * Audit findings that would make TalkBack unusable: unlabelled
     * focusable nodes, tiny touch targets (< 48dp at [density]),
     * duplicate ids, sliders without values.
     */
    public fun audit(
        root: TalkBackNode,
        density: Float,
    ): List<String> {
        require(density > 0f) { "density must be positive" }
        val issues = mutableListOf<String>()
        val seenIds = mutableSetOf<String>()

        fun visit(node: TalkBackNode) {
            if (!seenIds.add(node.id)) issues += "duplicate semantics id '${node.id}'"
            if (node.focusable && node.label.isBlank()) {
                issues += "focusable node '${node.id}' has no label for TalkBack"
            }
            if (node.clickable) {
                val widthDp = abs(node.bounds[2] - node.bounds[0]) / density
                val heightDp = abs(node.bounds[3] - node.bounds[1]) / density
                if (widthDp < 48f || heightDp < 48f) {
                    issues += "touch target '${node.id}' is ${widthDp.toInt()}x${heightDp.toInt()}dp, below 48dp"
                }
            }
            if ((node.role == "slider" || node.role == "progress") && node.valuePercent == null) {
                issues += "range node '${node.id}' has no value for TalkBack"
            }
            node.children.forEach(::visit)
        }
        visit(root)
        return issues
    }
}
