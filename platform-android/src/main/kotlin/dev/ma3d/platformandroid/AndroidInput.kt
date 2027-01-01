package dev.ma3d.platformandroid

import dev.ma3d.kmp.ActionMap
import dev.ma3d.kmp.AxisProcessing
import dev.ma3d.kmp.InputBinding
import dev.ma3d.kmp.InputDeviceKind
import kotlin.math.hypot
import kotlin.math.sqrt

/*
 * Android input translation layer (pure model, JVM-tested; the GameActivity
 * runtime in android-app feeds it real events on device).
 *
 * Android reports input as KeyEvent keycodes, MotionEvent axes and sources.
 * This file maps those platform constants onto the shared action model in
 * kmp-core (`key.w`, `pad.a`, `touch.button_jump`, `gyro.yaw_rate`), so a
 * binding made on desktop means the same thing on Android and remapping,
 * conflicts and persistence are written once.
 *
 * Constant values below are the public Android platform values
 * (android.view.KeyEvent / MotionEvent / InputDevice), pinned as data so
 * this module needs no SDK to compile or test.
 */

/** KeyEvent keycodes Ma3d understands, with their shared control ids. */
public object AndroidKeyCodes {
    public const val KEYCODE_BACK: Int = 4
    public const val KEYCODE_DPAD_UP: Int = 19
    public const val KEYCODE_DPAD_DOWN: Int = 20
    public const val KEYCODE_DPAD_LEFT: Int = 21
    public const val KEYCODE_DPAD_RIGHT: Int = 22
    public const val KEYCODE_DPAD_CENTER: Int = 23
    public const val KEYCODE_VOLUME_UP: Int = 24
    public const val KEYCODE_VOLUME_DOWN: Int = 25
    public const val KEYCODE_TAB: Int = 61
    public const val KEYCODE_SPACE: Int = 62
    public const val KEYCODE_ENTER: Int = 66
    public const val KEYCODE_ESCAPE: Int = 111
    public const val KEYCODE_SHIFT_LEFT: Int = 59
    public const val KEYCODE_SHIFT_RIGHT: Int = 60
    public const val KEYCODE_ALT_LEFT: Int = 57
    public const val KEYCODE_CTRL_LEFT: Int = 113
    public const val KEYCODE_CTRL_RIGHT: Int = 114
    public const val KEYCODE_BUTTON_A: Int = 96
    public const val KEYCODE_BUTTON_B: Int = 97
    public const val KEYCODE_BUTTON_C: Int = 98
    public const val KEYCODE_BUTTON_X: Int = 99
    public const val KEYCODE_BUTTON_Y: Int = 100
    public const val KEYCODE_BUTTON_Z: Int = 101
    public const val KEYCODE_BUTTON_L1: Int = 102
    public const val KEYCODE_BUTTON_R1: Int = 103
    public const val KEYCODE_BUTTON_L2: Int = 104
    public const val KEYCODE_BUTTON_R2: Int = 105
    public const val KEYCODE_BUTTON_THUMBL: Int = 106
    public const val KEYCODE_BUTTON_THUMBR: Int = 107
    public const val KEYCODE_BUTTON_START: Int = 108
    public const val KEYCODE_BUTTON_SELECT: Int = 109
    public const val KEYCODE_BUTTON_MODE: Int = 110

    private val letters: Map<Int, String> =
        (0 until 26).associate { offset ->
            (29 + offset) to "key." + ('a' + offset)
        }

    private val digits: Map<Int, String> =
        (0..9).associate { digit -> (7 + digit) to "key.$digit" }

    private val named: Map<Int, String> =
        mapOf(
            KEYCODE_BACK to "key.back",
            KEYCODE_DPAD_UP to "pad.dpad_up",
            KEYCODE_DPAD_DOWN to "pad.dpad_down",
            KEYCODE_DPAD_LEFT to "pad.dpad_left",
            KEYCODE_DPAD_RIGHT to "pad.dpad_right",
            KEYCODE_DPAD_CENTER to "pad.dpad_center",
            KEYCODE_TAB to "key.tab",
            KEYCODE_SPACE to "key.space",
            KEYCODE_ENTER to "key.enter",
            KEYCODE_ESCAPE to "key.escape",
            KEYCODE_SHIFT_LEFT to "key.shift_left",
            KEYCODE_SHIFT_RIGHT to "key.shift_right",
            KEYCODE_ALT_LEFT to "key.alt_left",
            KEYCODE_CTRL_LEFT to "key.ctrl_left",
            KEYCODE_CTRL_RIGHT to "key.ctrl_right",
            KEYCODE_BUTTON_A to "pad.a",
            KEYCODE_BUTTON_B to "pad.b",
            KEYCODE_BUTTON_C to "pad.c",
            KEYCODE_BUTTON_X to "pad.x",
            KEYCODE_BUTTON_Y to "pad.y",
            KEYCODE_BUTTON_Z to "pad.z",
            KEYCODE_BUTTON_L1 to "pad.left_bumper",
            KEYCODE_BUTTON_R1 to "pad.right_bumper",
            KEYCODE_BUTTON_L2 to "pad.left_trigger_button",
            KEYCODE_BUTTON_R2 to "pad.right_trigger_button",
            KEYCODE_BUTTON_THUMBL to "pad.left_stick_click",
            KEYCODE_BUTTON_THUMBR to "pad.right_stick_click",
            KEYCODE_BUTTON_START to "pad.start",
            KEYCODE_BUTTON_SELECT to "pad.select",
            KEYCODE_BUTTON_MODE to "pad.guide",
        )

    /** Shared control id for a keycode, or null when Ma3d does not bind it. */
    public fun controlId(keyCode: Int): String? = named[keyCode] ?: letters[keyCode] ?: digits[keyCode]

    /** Device family a keycode belongs to (gamepad buttons vs keyboard keys). */
    public fun deviceKind(keyCode: Int): InputDeviceKind =
        if (keyCode in KEYCODE_DPAD_UP..KEYCODE_DPAD_CENTER || keyCode in KEYCODE_BUTTON_A..KEYCODE_BUTTON_MODE) {
            InputDeviceKind.GAMEPAD
        } else {
            InputDeviceKind.KEYBOARD
        }

    /**
     * Keys the system owns: volume, home, power. Remap capture must refuse
     * them instead of promising a binding Android will never deliver.
     */
    public fun isReserved(keyCode: Int): Boolean =
        keyCode == KEYCODE_VOLUME_UP || keyCode == KEYCODE_VOLUME_DOWN || keyCode == 3 || keyCode == 26

    /** Binding for a captured key press, or null for reserved/unknown keys. */
    public fun bindingFor(keyCode: Int): InputBinding? {
        if (isReserved(keyCode)) return null
        val control = controlId(keyCode) ?: return null
        return InputBinding(deviceKind(keyCode), control)
    }
}

/** MotionEvent axis ids and their shared control ids. */
public object AndroidAxes {
    public const val AXIS_X: Int = 0
    public const val AXIS_Y: Int = 1
    public const val AXIS_Z: Int = 11
    public const val AXIS_RX: Int = 12
    public const val AXIS_RY: Int = 13
    public const val AXIS_RZ: Int = 14
    public const val AXIS_HAT_X: Int = 15
    public const val AXIS_HAT_Y: Int = 16
    public const val AXIS_LTRIGGER: Int = 17
    public const val AXIS_RTRIGGER: Int = 18
    public const val AXIS_GAS: Int = 22
    public const val AXIS_BRAKE: Int = 23

    private val controls: Map<Int, String> =
        mapOf(
            AXIS_X to "pad.left_stick_x",
            AXIS_Y to "pad.left_stick_y",
            AXIS_Z to "pad.right_stick_x",
            AXIS_RZ to "pad.right_stick_y",
            AXIS_RX to "pad.right_stick_x",
            AXIS_RY to "pad.right_stick_y",
            AXIS_HAT_X to "pad.hat_x",
            AXIS_HAT_Y to "pad.hat_y",
            AXIS_LTRIGGER to "pad.left_trigger",
            AXIS_RTRIGGER to "pad.right_trigger",
            AXIS_GAS to "pad.right_trigger",
            AXIS_BRAKE to "pad.left_trigger",
        )

    public fun controlId(axis: Int): String? = controls[axis]

    /** Triggers report [0, 1]; sticks report [-1, 1] with Y down-positive on Android. */
    public fun isTrigger(axis: Int): Boolean = axis == AXIS_LTRIGGER || axis == AXIS_RTRIGGER || axis == AXIS_GAS || axis == AXIS_BRAKE
}

/** InputDevice source flags (android.view.InputDevice), classified for routing. */
public object AndroidInputSources {
    public const val SOURCE_KEYBOARD: Int = 0x00000101
    public const val SOURCE_TOUCHSCREEN: Int = 0x00001002
    public const val SOURCE_MOUSE: Int = 0x00002002
    public const val SOURCE_STYLUS: Int = 0x00004002
    public const val SOURCE_GAMEPAD: Int = 0x00000401
    public const val SOURCE_JOYSTICK: Int = 0x01000010

    public fun isGamepad(source: Int): Boolean =
        source and SOURCE_GAMEPAD == SOURCE_GAMEPAD || source and SOURCE_JOYSTICK == SOURCE_JOYSTICK

    public fun isTouch(source: Int): Boolean = source and 0x00000002 != 0 && source and SOURCE_MOUSE != SOURCE_MOUSE

    public fun deviceKind(source: Int): InputDeviceKind? =
        when {
            isGamepad(source) -> InputDeviceKind.GAMEPAD
            source and SOURCE_MOUSE == SOURCE_MOUSE -> InputDeviceKind.MOUSE
            source and SOURCE_TOUCHSCREEN == SOURCE_TOUCHSCREEN -> InputDeviceKind.TOUCH
            source and SOURCE_KEYBOARD == SOURCE_KEYBOARD -> InputDeviceKind.KEYBOARD
            else -> null
        }
}

/** Gamepad families recognized by USB vendor id; labels differ, layout mostly does not. */
public enum class GamepadFamily {
    XBOX,
    PLAYSTATION,
    NINTENDO,
    GENERIC,
}

public data class GamepadIdentity(
    public val vendorId: Int,
    public val productId: Int,
    public val name: String,
    public val family: GamepadFamily,
    /** Nintendo swaps A/B and X/Y positions relative to Xbox labels. */
    public val swapFaceButtons: Boolean,
    /** PlayStation reports triggers on Z/RZ on some models instead of LTRIGGER/RTRIGGER. */
    public val triggersOnZAxis: Boolean,
)

public object GamepadProfiles {
    public const val VENDOR_MICROSOFT: Int = 0x045E
    public const val VENDOR_SONY: Int = 0x054C
    public const val VENDOR_NINTENDO: Int = 0x057E
    public const val VENDOR_LOGITECH: Int = 0x046D
    public const val VENDOR_RAZER: Int = 0x1532
    public const val VENDOR_8BITDO: Int = 0x2DC8

    public fun identify(
        vendorId: Int,
        productId: Int,
        name: String,
    ): GamepadIdentity =
        when (vendorId) {
            VENDOR_MICROSOFT ->
                GamepadIdentity(vendorId, productId, name, GamepadFamily.XBOX, swapFaceButtons = false, triggersOnZAxis = false)
            VENDOR_SONY ->
                GamepadIdentity(vendorId, productId, name, GamepadFamily.PLAYSTATION, swapFaceButtons = false, triggersOnZAxis = true)
            VENDOR_NINTENDO ->
                GamepadIdentity(vendorId, productId, name, GamepadFamily.NINTENDO, swapFaceButtons = true, triggersOnZAxis = false)
            else ->
                GamepadIdentity(vendorId, productId, name, GamepadFamily.GENERIC, swapFaceButtons = false, triggersOnZAxis = false)
        }

    /**
     * Face-button control after family normalization: bindings always mean
     * the Xbox position (pad.a = bottom), whatever the plastic says, unless
     * the player turned on label-faithful mode in settings.
     */
    public fun normalizeFaceButton(
        identity: GamepadIdentity,
        control: String,
        labelFaithful: Boolean = false,
    ): String {
        if (!identity.swapFaceButtons || labelFaithful) return control
        return when (control) {
            "pad.a" -> "pad.b"
            "pad.b" -> "pad.a"
            "pad.x" -> "pad.y"
            "pad.y" -> "pad.x"
            else -> control
        }
    }

    /** Prompt glyph name for a control on this family (for UI hints, localized elsewhere). */
    public fun promptName(
        identity: GamepadIdentity,
        control: String,
    ): String =
        when (identity.family) {
            GamepadFamily.PLAYSTATION ->
                when (control) {
                    "pad.a" -> "cross"
                    "pad.b" -> "circle"
                    "pad.x" -> "square"
                    "pad.y" -> "triangle"
                    "pad.left_bumper" -> "l1"
                    "pad.right_bumper" -> "r1"
                    "pad.left_trigger" -> "l2"
                    "pad.right_trigger" -> "r2"
                    else -> control.removePrefix("pad.")
                }
            GamepadFamily.NINTENDO ->
                when (control) {
                    "pad.left_bumper" -> "l"
                    "pad.right_bumper" -> "r"
                    "pad.left_trigger" -> "zl"
                    "pad.right_trigger" -> "zr"
                    else -> control.removePrefix("pad.")
                }
            else -> control.removePrefix("pad.")
        }
}

/**
 * Stateful translator: raw Android events in, shared raw-control map out,
 * ready for kmp-core's ActionEvaluator. Handles stick deadzones (radial),
 * Y-axis flip (Android Y is down-positive; Ma3d actions are up-positive),
 * hat-switch dpad, and trigger button/axis duality.
 */
public class AndroidInputTranslator(
    public val stickDeadzone: Float = 0.12f,
    public val triggerDeadzone: Float = 0.05f,
) {
    private val raw = LinkedHashMap<String, Float>()
    private var identity: GamepadIdentity? = null
    public var labelFaithfulFaceButtons: Boolean = false

    public fun setGamepad(identity: GamepadIdentity?) {
        this.identity = identity
    }

    public fun onKey(
        keyCode: Int,
        pressed: Boolean,
    ) {
        val control = AndroidKeyCodes.controlId(keyCode) ?: return
        val normalized =
            identity?.let { GamepadProfiles.normalizeFaceButton(it, control, labelFaithfulFaceButtons) } ?: control
        raw[normalized] = if (pressed) 1f else 0f
    }

    /** One MotionEvent axis sample. Stick pairs are deadzoned together on [snapshot]. */
    public fun onAxis(
        axis: Int,
        value: Float,
    ) {
        val control = AndroidAxes.controlId(axis) ?: return
        val adjusted =
            when {
                AndroidAxes.isTrigger(axis) -> AxisProcessing.axialDeadzone(value.coerceIn(0f, 1f), triggerDeadzone)
                control.endsWith("_y") -> -value
                else -> value
            }
        raw[control] = adjusted.coerceIn(-1f, 1f)
        if (axis == AndroidAxes.AXIS_HAT_X || axis == AndroidAxes.AXIS_HAT_Y) {
            updateHatButtons()
        }
    }

    private fun updateHatButtons() {
        val hatX = raw["pad.hat_x"] ?: 0f
        val hatY = raw["pad.hat_y"] ?: 0f
        raw["pad.dpad_left"] = if (hatX < -0.5f) 1f else 0f
        raw["pad.dpad_right"] = if (hatX > 0.5f) 1f else 0f
        // Hat Y was flipped on the way in, so up is positive here.
        raw["pad.dpad_up"] = if (hatY > 0.5f) 1f else 0f
        raw["pad.dpad_down"] = if (hatY < -0.5f) 1f else 0f
    }

    /** Touch control value from the on-screen controls layer. */
    public fun onTouchControl(
        controlId: String,
        value: Float,
    ) {
        raw[controlId] = value.coerceIn(-1f, 1f)
    }

    /** Gyro rates in rad/s, already bias-corrected by [GyroAim]. */
    public fun onGyro(
        yawRate: Float,
        pitchRate: Float,
    ) {
        raw["gyro.yaw_rate"] = yawRate
        raw["gyro.pitch_rate"] = pitchRate
    }

    /** Current raw map with radial deadzones applied to both sticks. */
    public fun snapshot(): Map<String, Float> {
        val out = LinkedHashMap(raw)
        applyStickDeadzone(out, "pad.left_stick")
        applyStickDeadzone(out, "pad.right_stick")
        return out
    }

    private fun applyStickDeadzone(
        out: MutableMap<String, Float>,
        stick: String,
    ) {
        val x = out[stick + "_x"] ?: return
        val y = out[stick + "_y"] ?: 0f
        val (dx, dy) = AxisProcessing.radialDeadzone(x, y, stickDeadzone)
        out[stick + "_x"] = dx
        out[stick + "_y"] = dy
    }

    /** Clears everything (focus loss, pause): no stuck keys after resume. */
    public fun reset() {
        raw.clear()
    }

    public fun pressedControls(): List<String> =
        raw.entries
            .filter { it.value >= 0.5f }
            .map { it.key }
            .sorted()
}

/** Device rotation quarters, as Surface.ROTATION_* reports them. */
public enum class DisplayRotation(
    public val degrees: Int,
) {
    ROTATION_0(0),
    ROTATION_90(90),
    ROTATION_180(180),
    ROTATION_270(270),
    ;

    public companion object {
        public fun fromSurfaceValue(value: Int): DisplayRotation =
            when (value) {
                1 -> ROTATION_90
                2 -> ROTATION_180
                3 -> ROTATION_270
                else -> ROTATION_0
            }
    }
}

/**
 * Gyroscope aiming: bias calibration, rotation-aware axis mapping,
 * sensitivity in real degrees, smoothing and ratcheting.
 *
 * Gyro aim is first-class on Android (decision: every device). The model:
 * while aiming is engaged (touch held, trigger held, or always-on per
 * settings) device rotation integrates into aim delta; [ratchet] lets the
 * player recenter without moving the aim, like lifting a mouse.
 */
public class GyroAim(
    public val sensitivityDegreesPerTurn: Float = 180f,
    public val invertX: Boolean = false,
    public val invertY: Boolean = false,
    public val smoothingHalfLifeSeconds: Float = 0.03f,
) {
    init {
        require(sensitivityDegreesPerTurn > 0f) { "sensitivity must be positive" }
    }

    private var biasX: Float = 0f
    private var biasY: Float = 0f
    private var biasZ: Float = 0f
    private var calibrationSamples: Int = 0
    private var smoothYawRate: Float = 0f
    private var smoothPitchRate: Float = 0f

    public var engaged: Boolean = true
    public var aimYawDegrees: Float = 0f
        private set
    public var aimPitchDegrees: Float = 0f
        private set

    /** Feeds resting samples; call with the device still on a table. */
    public fun calibrate(sampleRadPerSec: Triple<Float, Float, Float>) {
        calibrationSamples++
        val n = calibrationSamples.toFloat()
        biasX += (sampleRadPerSec.first - biasX) / n
        biasY += (sampleRadPerSec.second - biasY) / n
        biasZ += (sampleRadPerSec.third - biasZ) / n
    }

    public val isCalibrated: Boolean get() = calibrationSamples >= 30

    public fun bias(): Triple<Float, Float, Float> = Triple(biasX, biasY, biasZ)

    /**
     * Integrates one gyro sample. Device axes: x right, y up, z out of
     * screen (Android sensor frame). In landscape (ROTATION_90/270) yaw and
     * pitch swap roles. Returns aim delta in degrees for this sample.
     */
    public fun update(
        dtSeconds: Float,
        gyroRadPerSec: Triple<Float, Float, Float>,
        rotation: DisplayRotation = DisplayRotation.ROTATION_90,
    ): Pair<Float, Float> {
        require(dtSeconds >= 0f) { "dt must not be negative" }
        if (!engaged || dtSeconds == 0f) return 0f to 0f
        val x = gyroRadPerSec.first - biasX
        val y = gyroRadPerSec.second - biasY
        val z = gyroRadPerSec.third - biasZ
        val (yawRate, pitchRate) =
            when (rotation) {
                DisplayRotation.ROTATION_0 -> -y to x
                DisplayRotation.ROTATION_90 -> -z to x
                DisplayRotation.ROTATION_180 -> y to -x
                DisplayRotation.ROTATION_270 -> z to -x
            }
        smoothYawRate = AxisProcessing.smooth(smoothYawRate, yawRate, dtSeconds, smoothingHalfLifeSeconds)
        smoothPitchRate = AxisProcessing.smooth(smoothPitchRate, pitchRate, dtSeconds, smoothingHalfLifeSeconds)
        val scale = 360f / sensitivityDegreesPerTurn
        var deltaYaw = smoothYawRate * RAD_TO_DEGREES * dtSeconds * scale
        var deltaPitch = smoothPitchRate * RAD_TO_DEGREES * dtSeconds * scale
        if (invertX) deltaYaw = -deltaYaw
        if (invertY) deltaPitch = -deltaPitch
        aimYawDegrees += deltaYaw
        aimPitchDegrees = (aimPitchDegrees + deltaPitch).coerceIn(-89f, 89f)
        return deltaYaw to deltaPitch
    }

    /** Ratcheting: freeze aim while the player recenters the device. */
    public fun ratchet(held: Boolean) {
        engaged = !held
        if (held) {
            smoothYawRate = 0f
            smoothPitchRate = 0f
        }
    }

    public fun resetAim() {
        aimYawDegrees = 0f
        aimPitchDegrees = 0f
        smoothYawRate = 0f
        smoothPitchRate = 0f
    }

    private companion object {
        const val RAD_TO_DEGREES: Float = 57.29578f
    }
}

/** Anchor corner for an on-screen control, so layouts survive aspect changes. */
public enum class TouchAnchor {
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_RIGHT,
    CENTER,
}

public enum class TouchControlKind {
    BUTTON,
    JOYSTICK,
    TRIGGER_ZONE,
}

/**
 * One on-screen control in normalized layout space: [offsetX]/[offsetY] are
 * dp from the anchor corner, [sizeDp] is the touch diameter. Layouts are
 * data, editable by the player and persisted with the action map.
 */
public data class TouchControl(
    public val id: String,
    public val kind: TouchControlKind,
    public val anchor: TouchAnchor,
    public val offsetXDp: Float,
    public val offsetYDp: Float,
    public val sizeDp: Float,
    public val opacity: Float = 0.55f,
    public val floating: Boolean = false,
) {
    init {
        require(id.startsWith("touch.")) { "touch control id must start with 'touch.', was '$id'" }
        require(sizeDp >= 24f) { "touch target below WCAG minimum 24dp: $sizeDp" }
        require(opacity in 0.1f..1f) { "opacity must be in [0.1, 1]" }
    }

    /** Center in dp within a [widthDp] x [heightDp] surface, safe insets applied. */
    public fun centerDp(
        widthDp: Float,
        heightDp: Float,
        insetLeftDp: Float = 0f,
        insetTopDp: Float = 0f,
        insetRightDp: Float = 0f,
        insetBottomDp: Float = 0f,
    ): Pair<Float, Float> {
        val left = insetLeftDp
        val top = insetTopDp
        val right = widthDp - insetRightDp
        val bottom = heightDp - insetBottomDp
        val x =
            when (anchor) {
                TouchAnchor.TOP_LEFT, TouchAnchor.BOTTOM_LEFT -> left + offsetXDp
                TouchAnchor.TOP_RIGHT, TouchAnchor.BOTTOM_RIGHT -> right - offsetXDp
                TouchAnchor.CENTER -> (left + right) / 2f + offsetXDp
            }
        val y =
            when (anchor) {
                TouchAnchor.TOP_LEFT, TouchAnchor.TOP_RIGHT -> top + offsetYDp
                TouchAnchor.BOTTOM_LEFT, TouchAnchor.BOTTOM_RIGHT -> bottom - offsetYDp
                TouchAnchor.CENTER -> (top + bottom) / 2f + offsetYDp
            }
        return x to y
    }
}

/**
 * On-screen control layout + multi-touch assignment. Each pointer is owned
 * by at most one control; joysticks report a normalized vector from their
 * (possibly floating) origin; buttons report pressed while any pointer is
 * inside. Layout edits are validated (no overlaps of fixed controls, inside
 * safe area) and persist as text next to the action bindings.
 */
public class TouchControlLayout(
    controls: List<TouchControl>,
) {
    private val controlsById: Map<String, TouchControl> = controls.associateBy { it.id }

    init {
        require(controlsById.size == controls.size) { "duplicate touch control id" }
    }

    public val controls: List<TouchControl> get() = controlsById.values.toList()

    public fun control(id: String): TouchControl? = controlsById[id]

    /** Default twin-stick layout matching [ActionMap.gameplayDefaults] touch bindings. */
    public companion object {
        public fun twinStickDefaults(): TouchControlLayout =
            TouchControlLayout(
                listOf(
                    TouchControl(
                        "touch.joystick_left",
                        TouchControlKind.JOYSTICK,
                        TouchAnchor.BOTTOM_LEFT,
                        110f,
                        110f,
                        140f,
                        floating = true,
                    ),
                    TouchControl(
                        "touch.joystick_right",
                        TouchControlKind.JOYSTICK,
                        TouchAnchor.BOTTOM_RIGHT,
                        110f,
                        110f,
                        140f,
                        floating = true,
                    ),
                    TouchControl("touch.button_jump", TouchControlKind.BUTTON, TouchAnchor.BOTTOM_RIGHT, 90f, 230f, 72f),
                    TouchControl("touch.button_fire", TouchControlKind.BUTTON, TouchAnchor.BOTTOM_RIGHT, 190f, 210f, 72f),
                    TouchControl("touch.button_interact", TouchControlKind.BUTTON, TouchAnchor.BOTTOM_RIGHT, 200f, 110f, 64f),
                    TouchControl("touch.button_sprint", TouchControlKind.BUTTON, TouchAnchor.BOTTOM_LEFT, 220f, 90f, 64f),
                    TouchControl("touch.button_pause", TouchControlKind.BUTTON, TouchAnchor.TOP_RIGHT, 48f, 48f, 56f),
                ),
            )

        /** Parses [encode] output. */
        public fun decode(text: String): TouchControlLayout {
            val controls = mutableListOf<TouchControl>()
            for ((index, raw) in text.split('\n').withIndex()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#") || line == "ma3d-touch-layout 1" || line == "end") continue
                val parts = line.split(' ')
                require(parts.size == 9 && parts[0] == "control") { "line ${index + 1}: malformed touch control" }
                controls.add(
                    TouchControl(
                        id = parts[1],
                        kind = TouchControlKind.valueOf(parts[2].uppercase()),
                        anchor = TouchAnchor.valueOf(parts[3].uppercase()),
                        offsetXDp = parts[4].toFloat(),
                        offsetYDp = parts[5].toFloat(),
                        sizeDp = parts[6].toFloat(),
                        opacity = parts[7].toFloat(),
                        floating = parts[8] == "floating",
                    ),
                )
            }
            return TouchControlLayout(controls)
        }
    }

    /** Overlap problems between fixed controls on a given surface (dp space). */
    public fun overlapProblems(
        widthDp: Float,
        heightDp: Float,
    ): List<Pair<String, String>> {
        val problems = mutableListOf<Pair<String, String>>()
        val fixed = controls.filter { !it.floating }
        for (i in fixed.indices) {
            for (j in i + 1 until fixed.size) {
                val a = fixed[i]
                val b = fixed[j]
                val (ax, ay) = a.centerDp(widthDp, heightDp)
                val (bx, by) = b.centerDp(widthDp, heightDp)
                val minDistance = (a.sizeDp + b.sizeDp) / 2f
                if (hypot(ax - bx, ay - by) < minDistance) {
                    problems.add(a.id to b.id)
                }
            }
        }
        return problems
    }

    /** Controls whose center falls outside the safe area of the surface. */
    public fun outOfBounds(
        widthDp: Float,
        heightDp: Float,
        insetLeftDp: Float = 0f,
        insetTopDp: Float = 0f,
        insetRightDp: Float = 0f,
        insetBottomDp: Float = 0f,
    ): List<String> =
        controls
            .filter { control ->
                val (x, y) = control.centerDp(widthDp, heightDp, insetLeftDp, insetTopDp, insetRightDp, insetBottomDp)
                val radius = control.sizeDp / 2f
                x - radius < insetLeftDp ||
                    y - radius < insetTopDp ||
                    x + radius > widthDp - insetRightDp ||
                    y + radius > heightDp - insetBottomDp
            }.map { it.id }

    /** Moved copy (layout editor drag); the original layout is untouched. */
    public fun moved(
        controlId: String,
        offsetXDp: Float,
        offsetYDp: Float,
    ): TouchControlLayout {
        val target = controlsById[controlId] ?: return this
        val next =
            controls.map {
                if (it.id == controlId) target.copy(offsetXDp = offsetXDp, offsetYDp = offsetYDp) else it
            }
        return TouchControlLayout(next)
    }

    public fun encode(): String {
        val out = StringBuilder("ma3d-touch-layout 1\n")
        for (control in controls.sortedBy { it.id }) {
            out
                .append("control ")
                .append(control.id)
                .append(' ')
                .append(control.kind.name.lowercase())
                .append(' ')
                .append(control.anchor.name.lowercase())
                .append(' ')
                .append(control.offsetXDp)
                .append(' ')
                .append(control.offsetYDp)
                .append(' ')
                .append(control.sizeDp)
                .append(' ')
                .append(control.opacity)
                .append(' ')
                .append(if (control.floating) "floating" else "fixed")
                .append('\n')
        }
        out.append("end\n")
        return out.toString()
    }
}

/**
 * Runtime pointer assignment over a [TouchControlLayout]. Feed pointer
 * down/move/up in dp coordinates; read button states and joystick vectors.
 * A pointer that starts on a control stays owned by it until release, even
 * if it slides outside (standard mobile behavior), except buttons release
 * when the pointer slides beyond 1.5x radius so players can cancel.
 */
public class TouchControlRuntime(
    private val layout: TouchControlLayout,
    private val widthDp: Float,
    private val heightDp: Float,
) {
    private data class OwnedPointer(
        val controlId: String,
        var xDp: Float,
        var yDp: Float,
        val originXDp: Float,
        val originYDp: Float,
    )

    private val pointers = LinkedHashMap<Int, OwnedPointer>()

    /** Returns the control that claimed the pointer, or null for empty space. */
    public fun onPointerDown(
        pointerId: Int,
        xDp: Float,
        yDp: Float,
    ): String? {
        val candidates =
            layout.controls
                .map { control ->
                    val (cx, cy) = control.centerDp(widthDp, heightDp)
                    control to hypot(xDp - cx, yDp - cy)
                }.filter { (control, distance) ->
                    distance <= control.sizeDp / 2f || (control.floating && distance <= control.sizeDp)
                }.sortedBy { it.second }
        val chosen = candidates.firstOrNull()?.first ?: return null
        if (pointers.values.any { it.controlId == chosen.id }) return null
        val (cx, cy) = chosen.centerDp(widthDp, heightDp)
        pointers[pointerId] =
            OwnedPointer(
                controlId = chosen.id,
                xDp = xDp,
                yDp = yDp,
                originXDp = if (chosen.floating) xDp else cx,
                originYDp = if (chosen.floating) yDp else cy,
            )
        return chosen.id
    }

    public fun onPointerMove(
        pointerId: Int,
        xDp: Float,
        yDp: Float,
    ) {
        val pointer = pointers[pointerId] ?: return
        pointer.xDp = xDp
        pointer.yDp = yDp
    }

    public fun onPointerUp(pointerId: Int) {
        pointers.remove(pointerId)
    }

    public fun cancelAll() {
        pointers.clear()
    }

    public fun isPressed(controlId: String): Boolean {
        val control = layout.control(controlId) ?: return false
        val pointer = pointers.values.firstOrNull { it.controlId == controlId } ?: return false
        if (control.kind == TouchControlKind.JOYSTICK) return true
        val (cx, cy) = control.centerDp(widthDp, heightDp)
        return hypot(pointer.xDp - cx, pointer.yDp - cy) <= control.sizeDp * 0.75f
    }

    /** Normalized joystick vector (x right, y up), deadzoned and clamped. */
    public fun joystickVector(
        controlId: String,
        deadzone: Float = 0.12f,
    ): Pair<Float, Float> {
        val control = layout.control(controlId) ?: return 0f to 0f
        val pointer = pointers.values.firstOrNull { it.controlId == controlId } ?: return 0f to 0f
        val radius = control.sizeDp / 2f
        var dx = (pointer.xDp - pointer.originXDp) / radius
        var dy = -(pointer.yDp - pointer.originYDp) / radius
        val magnitude = sqrt(dx * dx + dy * dy)
        if (magnitude > 1f) {
            dx /= magnitude
            dy /= magnitude
        }
        return AxisProcessing.radialDeadzone(dx, dy, deadzone)
    }

    /** All control values in shared raw-map form for the action evaluator. */
    public fun rawValues(): Map<String, Float> {
        val out = LinkedHashMap<String, Float>()
        for (control in layout.controls) {
            when (control.kind) {
                TouchControlKind.BUTTON, TouchControlKind.TRIGGER_ZONE ->
                    out[control.id] = if (isPressed(control.id)) 1f else 0f
                TouchControlKind.JOYSTICK -> {
                    val (x, y) = joystickVector(control.id)
                    out[control.id + "_x"] = x
                    out[control.id + "_y"] = y
                }
            }
        }
        return out
    }

    public val activePointerCount: Int get() = pointers.size

    /** Palm rejection heuristic: huge contact area near an edge is not a finger. */
    public fun isLikelyPalm(
        xDp: Float,
        yDp: Float,
        contactSizeDp: Float,
    ): Boolean {
        val nearEdge = xDp < 24f || yDp < 24f || xDp > widthDp - 24f || yDp > heightDp - 24f
        return contactSizeDp > 90f && nearEdge
    }
}

/** One haptic pulse; amplitude 0 means "device default" (no amplitude control). */
public data class HapticPulse(
    public val delayMillis: Long,
    public val durationMillis: Long,
    public val amplitude: Int = 0,
) {
    init {
        require(delayMillis >= 0 && durationMillis > 0) { "pulse timing must be positive" }
        require(amplitude in 0..255) { "amplitude must be in [0, 255]" }
    }
}

/**
 * Haptics model: named patterns compiled to VibrationEffect waveforms,
 * with a global intensity setting and a cooldown so rapid fire cannot
 * turn the phone into a buzzer. Respects the accessibility toggle: when
 * [enabled] is false every pattern compiles to nothing.
 */
public class HapticsModel(
    public var enabled: Boolean = true,
    public var intensity: Float = 1f,
    public val cooldownMillis: Long = 40L,
) {
    private var lastPlayedAtMillis: Long = Long.MIN_VALUE / 2

    public fun pattern(name: String): List<HapticPulse> =
        when (name) {
            "tap" -> listOf(HapticPulse(0, 15, 120))
            "confirm" -> listOf(HapticPulse(0, 20, 160), HapticPulse(60, 20, 160))
            "damage" -> listOf(HapticPulse(0, 90, 255))
            "explosion" -> listOf(HapticPulse(0, 60, 255), HapticPulse(40, 120, 200), HapticPulse(60, 180, 120))
            "pickup" -> listOf(HapticPulse(0, 12, 90), HapticPulse(50, 18, 140))
            "error" -> listOf(HapticPulse(0, 40, 200), HapticPulse(80, 40, 200), HapticPulse(80, 40, 200))
            else -> emptyList()
        }

    /**
     * Compiles a pattern to (timings, amplitudes) waveform arrays with
     * intensity applied, or null when disabled / cooling down / unknown.
     */
    public fun compile(
        name: String,
        nowMillis: Long,
        hasAmplitudeControl: Boolean = true,
    ): Pair<LongArray, IntArray>? {
        if (!enabled) return null
        if (nowMillis - lastPlayedAtMillis < cooldownMillis) return null
        val pulses = pattern(name)
        if (pulses.isEmpty()) return null
        lastPlayedAtMillis = nowMillis
        val timings = LongArray(pulses.size * 2)
        val amplitudes = IntArray(pulses.size * 2)
        for ((index, pulse) in pulses.withIndex()) {
            timings[index * 2] = pulse.delayMillis
            amplitudes[index * 2] = 0
            timings[index * 2 + 1] = pulse.durationMillis
            amplitudes[index * 2 + 1] =
                if (hasAmplitudeControl) {
                    (pulse.amplitude * intensity.coerceIn(0f, 1f)).toInt().coerceIn(1, 255)
                } else {
                    -1
                }
        }
        return timings to amplitudes
    }

    /** Gamepad rumble approximation on phone vibrator: low/high motor mix. */
    public fun rumblePulse(
        lowFrequency: Float,
        highFrequency: Float,
        durationMillis: Long,
    ): HapticPulse? {
        if (!enabled) return null
        val mix = (lowFrequency.coerceIn(0f, 1f) * 0.7f + highFrequency.coerceIn(0f, 1f) * 0.3f)
        if (mix <= 0.01f) return null
        return HapticPulse(0, durationMillis, (mix * 255f * intensity.coerceIn(0f, 1f)).toInt().coerceIn(1, 255))
    }

    public fun totalDurationMillis(name: String): Long = pattern(name).sumOf { it.delayMillis + it.durationMillis }

    public fun knownPatterns(): List<String> = listOf("tap", "confirm", "damage", "explosion", "pickup", "error")

    /** Sanity: no pattern may vibrate continuously longer than this (battery/annoyance). */
    public fun validatePatterns(maxTotalMillis: Long = 1_000L): List<String> =
        knownPatterns().filter { totalDurationMillis(it) > maxTotalMillis }
}
