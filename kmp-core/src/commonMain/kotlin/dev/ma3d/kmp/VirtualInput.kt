package dev.ma3d.kmp

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Portable virtual-input layer: on-screen touch controls, control glyphs,
 * stick shaping and radial menus, shared by Android, desktop (for Studio's
 * device preview and accessibility overlays) and later web/iOS.
 *
 * This complements [ActionMap]: gameplay binds actions to control ids such
 * as `touch.button_jump` or `pad.a`; this file decides where the touch
 * controls sit on any screen (safe areas, cutouts, foldables), what glyph a
 * prompt shows for the device the player last touched, and how raw stick
 * values are shaped before they reach an action. Everything is pure common
 * code with caller-supplied timestamps, so layouts and shaping are identical
 * on every target and unit-testable without a device.
 */

/** Glyph family shown in prompts; follows the last device the player used. */
public enum class GlyphFamily {
    XBOX,
    PLAYSTATION,
    NINTENDO,
    KEYBOARD_MOUSE,
    TOUCH,
    GENERIC_GAMEPAD,
}

/** One prompt glyph: a short label plus the asset key Studio ships art for. */
public data class ControlGlyph(
    public val controlId: String,
    public val family: GlyphFamily,
    public val label: String,
    public val assetKey: String,
    /** True when [label] is a text fallback because the family has no art. */
    public val isFallback: Boolean = false,
)

/**
 * Maps stable control ids (`pad.a`, `key.space`, `touch.button_jump`) to the
 * glyph of a device family. Face buttons are the classic trap: the physical
 * south button is A on Xbox, Cross on PlayStation and B on Nintendo, so the
 * catalog is keyed by position (`pad.south` aliases `pad.a`) and each family
 * labels the position its own way. Unknown controls fall back to a readable
 * text label instead of an empty prompt.
 */
public object GlyphCatalog {
    private val faceLabels: Map<GlyphFamily, Map<String, String>> =
        mapOf(
            GlyphFamily.XBOX to
                mapOf("south" to "A", "east" to "B", "west" to "X", "north" to "Y"),
            GlyphFamily.PLAYSTATION to
                mapOf("south" to "Cross", "east" to "Circle", "west" to "Square", "north" to "Triangle"),
            GlyphFamily.NINTENDO to
                mapOf("south" to "B", "east" to "A", "west" to "Y", "north" to "X"),
            GlyphFamily.GENERIC_GAMEPAD to
                mapOf("south" to "Button 1", "east" to "Button 2", "west" to "Button 3", "north" to "Button 4"),
        )

    private val padLabels: Map<GlyphFamily, Map<String, String>> =
        mapOf(
            GlyphFamily.XBOX to
                mapOf(
                    "left_bumper" to "LB",
                    "right_bumper" to "RB",
                    "left_trigger" to "LT",
                    "right_trigger" to "RT",
                    "left_stick" to "LS",
                    "right_stick" to "RS",
                    "start" to "Menu",
                    "select" to "View",
                    "dpad_up" to "D-pad Up",
                    "dpad_down" to "D-pad Down",
                    "dpad_left" to "D-pad Left",
                    "dpad_right" to "D-pad Right",
                ),
            GlyphFamily.PLAYSTATION to
                mapOf(
                    "left_bumper" to "L1",
                    "right_bumper" to "R1",
                    "left_trigger" to "L2",
                    "right_trigger" to "R2",
                    "left_stick" to "L3",
                    "right_stick" to "R3",
                    "start" to "Options",
                    "select" to "Create",
                    "dpad_up" to "D-pad Up",
                    "dpad_down" to "D-pad Down",
                    "dpad_left" to "D-pad Left",
                    "dpad_right" to "D-pad Right",
                ),
            GlyphFamily.NINTENDO to
                mapOf(
                    "left_bumper" to "L",
                    "right_bumper" to "R",
                    "left_trigger" to "ZL",
                    "right_trigger" to "ZR",
                    "left_stick" to "LS",
                    "right_stick" to "RS",
                    "start" to "+",
                    "select" to "-",
                    "dpad_up" to "D-pad Up",
                    "dpad_down" to "D-pad Down",
                    "dpad_left" to "D-pad Left",
                    "dpad_right" to "D-pad Right",
                ),
        )

    /** Position alias for legacy letter ids: `pad.a` is the south button. */
    public fun canonicalControlId(controlId: String): String =
        when (controlId) {
            "pad.a" -> "pad.south"
            "pad.b" -> "pad.east"
            "pad.x" -> "pad.west"
            "pad.y" -> "pad.north"
            "pad.l1" -> "pad.left_bumper"
            "pad.r1" -> "pad.right_bumper"
            "pad.l2" -> "pad.left_trigger"
            "pad.r2" -> "pad.right_trigger"
            else -> controlId
        }

    /** Glyph for [controlId] in [family]; never null, falls back to text. */
    public fun glyphFor(
        controlId: String,
        family: GlyphFamily,
    ): ControlGlyph {
        val canonical = canonicalControlId(controlId)
        val suffix = canonical.substringAfter('.', canonical)
        val label: String? =
            when {
                canonical.startsWith("pad.") ->
                    faceLabels[family]?.get(suffix)
                        ?: padLabels[family]?.get(suffix)
                        ?: padLabels[GlyphFamily.XBOX]?.get(suffix)
                canonical.startsWith("key.") -> keyLabel(suffix)
                canonical.startsWith("mouse.") -> mouseLabel(suffix)
                canonical.startsWith("touch.") -> touchLabel(suffix)
                canonical.startsWith("gyro.") -> "Gyro"
                else -> null
            }
        return if (label != null) {
            ControlGlyph(
                controlId = canonical,
                family = family,
                label = label,
                assetKey = "glyph/${family.name.lowercase()}/$suffix",
            )
        } else {
            ControlGlyph(
                controlId = canonical,
                family = family,
                label = humanize(suffix),
                assetKey = "glyph/text/$suffix",
                isFallback = true,
            )
        }
    }

    private fun keyLabel(suffix: String): String =
        when (suffix) {
            "space" -> "Space"
            "shift_left", "shift_right" -> "Shift"
            "ctrl_left", "ctrl_right" -> "Ctrl"
            "alt_left", "alt_right" -> "Alt"
            "escape" -> "Esc"
            "enter" -> "Enter"
            "tab" -> "Tab"
            else -> suffix.uppercase()
        }

    private fun mouseLabel(suffix: String): String =
        when (suffix) {
            "left" -> "Left Click"
            "right" -> "Right Click"
            "middle" -> "Middle Click"
            "wheel_y" -> "Mouse Wheel"
            else -> "Mouse"
        }

    private fun touchLabel(suffix: String): String =
        when {
            suffix.startsWith("button_") -> humanize(suffix.removePrefix("button_"))
            suffix.startsWith("joystick") -> "Joystick"
            else -> humanize(suffix)
        }

    private fun humanize(suffix: String): String =
        suffix.split('_').joinToString(" ") { word ->
            word.replaceFirstChar { it.uppercaseChar() }
        }

    /**
     * Picks the prompt for an action from its bindings: the binding whose
     * device matches [family] wins, otherwise the first binding, so a prompt
     * never disappears when the player switches device mid-game.
     */
    public fun promptFor(
        bindings: List<InputBinding>,
        family: GlyphFamily,
    ): ControlGlyph? {
        if (bindings.isEmpty()) return null
        val wantedKind =
            when (family) {
                GlyphFamily.KEYBOARD_MOUSE -> null
                GlyphFamily.TOUCH -> InputDeviceKind.TOUCH
                else -> InputDeviceKind.GAMEPAD
            }
        val chosen =
            bindings.firstOrNull { binding ->
                if (family == GlyphFamily.KEYBOARD_MOUSE) {
                    binding.device == InputDeviceKind.KEYBOARD || binding.device == InputDeviceKind.MOUSE
                } else {
                    binding.device == wantedKind
                }
            } ?: bindings.first()
        return glyphFor(chosen.control, family)
    }
}

/**
 * Tracks which device the player used last so prompts switch glyph family
 * the moment they grab a gamepad or tap the screen, with a small hysteresis
 * so gyro noise does not steal prompts from the gamepad.
 */
public class LastDeviceTracker(
    public val gyroStealThreshold: Float = 0.35f,
) {
    public var family: GlyphFamily = GlyphFamily.TOUCH
        private set
    public var lastSwitchMillis: Long = 0L
        private set
    public var switchCount: Int = 0
        private set

    /** Records activity; returns true when the glyph family changed. */
    public fun onActivity(
        kind: InputDeviceKind,
        magnitude: Float,
        nowMillis: Long,
        gamepadFamily: GlyphFamily = GlyphFamily.GENERIC_GAMEPAD,
    ): Boolean {
        if (magnitude < 0.05f) return false
        val next =
            when (kind) {
                InputDeviceKind.KEYBOARD, InputDeviceKind.MOUSE -> GlyphFamily.KEYBOARD_MOUSE
                InputDeviceKind.GAMEPAD -> gamepadFamily
                InputDeviceKind.TOUCH -> GlyphFamily.TOUCH
                InputDeviceKind.GYRO -> {
                    if (magnitude < gyroStealThreshold) return false
                    GlyphFamily.TOUCH
                }
            }
        if (next == family) return false
        family = next
        lastSwitchMillis = nowMillis
        switchCount++
        return true
    }
}

/** How a stick's dead zone is applied. */
public enum class DeadzoneMode {
    /** Per-axis dead zone; simple, but diagonals feel square. */
    AXIAL,

    /** Magnitude dead zone preserving direction; the modern default. */
    RADIAL,

    /** Radial with the output rescaled so full deflection still reaches 1. */
    SCALED_RADIAL,

    /** Axial inner zone plus radial outer shaping for worn sticks. */
    HYBRID,
}

/** Response curve applied after the dead zone. */
public enum class ResponseCurve {
    LINEAR,
    QUADRATIC,
    CUBIC,

    /** Fine control near center, fast at the edge (aim sticks). */
    PRECISION,

    /** Fast initial response for movement sticks. */
    AGGRESSIVE,
}

/** Stick shaping configuration, persisted per player profile. */
public data class StickShapingConfig(
    public val innerDeadzone: Float = 0.12f,
    public val outerDeadzone: Float = 0.95f,
    public val mode: DeadzoneMode = DeadzoneMode.SCALED_RADIAL,
    public val curve: ResponseCurve = ResponseCurve.LINEAR,
    public val curveStrength: Float = 1f,
    public val invertX: Boolean = false,
    public val invertY: Boolean = false,
    public val sensitivity: Float = 1f,
) {
    init {
        require(innerDeadzone in 0f..0.9f) { "innerDeadzone out of range: $innerDeadzone" }
        require(outerDeadzone > innerDeadzone && outerDeadzone <= 1f) {
            "outerDeadzone must exceed innerDeadzone: $outerDeadzone"
        }
        require(sensitivity > 0f) { "sensitivity must be positive" }
    }
}

/** Pure stick/trigger shaping: dead zones, curves, anti-deadzone for games. */
public object StickShaping {
    /** Shapes a raw stick value; output magnitude never exceeds 1. */
    public fun shape(
        raw: Vec2f,
        config: StickShapingConfig,
    ): Vec2f {
        var x = if (config.invertX) -raw.x else raw.x
        var y = if (config.invertY) -raw.y else raw.y
        x = x.coerceIn(-1f, 1f)
        y = y.coerceIn(-1f, 1f)
        val shaped =
            when (config.mode) {
                DeadzoneMode.AXIAL ->
                    Vec2f(
                        axial(x, config.innerDeadzone),
                        axial(y, config.innerDeadzone),
                    )
                DeadzoneMode.RADIAL -> radial(Vec2f(x, y), config, rescale = false)
                DeadzoneMode.SCALED_RADIAL -> radial(Vec2f(x, y), config, rescale = true)
                DeadzoneMode.HYBRID -> {
                    val axialApplied =
                        Vec2f(
                            axial(x, config.innerDeadzone * 0.5f),
                            axial(y, config.innerDeadzone * 0.5f),
                        )
                    radial(axialApplied, config, rescale = true)
                }
            }
        val magnitude = shaped.length()
        if (magnitude == 0f) return Vec2f.ZERO
        val curved = applyCurve(magnitude, config.curve, config.curveStrength)
        val scaled = (curved * config.sensitivity).coerceAtMost(1f)
        return shaped * (scaled / magnitude)
    }

    private fun axial(
        value: Float,
        deadzone: Float,
    ): Float {
        val magnitude = abs(value)
        if (magnitude <= deadzone) return 0f
        val rescaled = (magnitude - deadzone) / (1f - deadzone)
        return if (value < 0f) -rescaled else rescaled
    }

    private fun radial(
        value: Vec2f,
        config: StickShapingConfig,
        rescale: Boolean,
    ): Vec2f {
        val magnitude = value.length()
        if (magnitude <= config.innerDeadzone) return Vec2f.ZERO
        val clamped = magnitude.coerceAtMost(config.outerDeadzone)
        val outMagnitude =
            if (rescale) {
                (clamped - config.innerDeadzone) / (config.outerDeadzone - config.innerDeadzone)
            } else {
                clamped
            }
        return value * (outMagnitude / magnitude)
    }

    /** Applies [curve] to a magnitude in [0, 1]; endpoints stay fixed. */
    public fun applyCurve(
        magnitude: Float,
        curve: ResponseCurve,
        strength: Float = 1f,
    ): Float {
        val m = magnitude.coerceIn(0f, 1f)
        val curved =
            when (curve) {
                ResponseCurve.LINEAR -> m
                ResponseCurve.QUADRATIC -> m * m
                ResponseCurve.CUBIC -> m * m * m
                ResponseCurve.PRECISION -> m.pow(1f + strength)
                ResponseCurve.AGGRESSIVE -> sqrt(m)
            }
        // Blend by strength for the fixed curves so profiles can soften them.
        return if (curve == ResponseCurve.PRECISION || curve == ResponseCurve.LINEAR) {
            curved
        } else {
            m + (curved - m) * strength.coerceIn(0f, 1f)
        }
    }

    /**
     * Anti-deadzone: lifts small outputs above a game's own dead zone so a
     * shaped stick still moves characters in titles with large inner zones.
     */
    public fun antiDeadzone(
        value: Vec2f,
        antiDeadzone: Float,
    ): Vec2f {
        require(antiDeadzone in 0f..0.9f) { "antiDeadzone out of range" }
        val magnitude = value.length()
        if (magnitude == 0f) return Vec2f.ZERO
        val lifted = antiDeadzone + magnitude * (1f - antiDeadzone)
        return value * (lifted.coerceAtMost(1f) / magnitude)
    }

    /** Shapes an analog trigger in [0, 1] with its own dead zone and curve. */
    public fun shapeTrigger(
        raw: Float,
        deadzone: Float = 0.05f,
        curve: ResponseCurve = ResponseCurve.LINEAR,
    ): Float {
        val value = raw.coerceIn(0f, 1f)
        if (value <= deadzone) return 0f
        val rescaled = (value - deadzone) / (1f - deadzone)
        return applyCurve(rescaled, curve)
    }

    /** Digital press threshold with hysteresis, so triggers do not chatter. */
    public fun triggerPressed(
        value: Float,
        wasPressed: Boolean,
        pressThreshold: Float = 0.6f,
        releaseThreshold: Float = 0.4f,
    ): Boolean = if (wasPressed) value > releaseThreshold else value >= pressThreshold
}

/** Screen rectangle in density-independent pixels. */
public data class RectDp(
    public val left: Float,
    public val top: Float,
    public val width: Float,
    public val height: Float,
) {
    public val right: Float get() = left + width
    public val bottom: Float get() = top + height
    public val center: Vec2f get() = Vec2f(left + width / 2f, top + height / 2f)

    public fun contains(point: Vec2f): Boolean = point.x >= left && point.x <= right && point.y >= top && point.y <= bottom

    public fun overlaps(other: RectDp): Boolean = left < other.right && right > other.left && top < other.bottom && bottom > other.top

    public fun inset(
        horizontal: Float,
        vertical: Float,
    ): RectDp =
        RectDp(
            left + horizontal,
            top + vertical,
            (width - 2f * horizontal).coerceAtLeast(0f),
            (height - 2f * vertical).coerceAtLeast(0f),
        )

    public fun clampInside(bounds: RectDp): RectDp =
        RectDp(
            left.coerceIn(bounds.left, maxOf(bounds.left, bounds.right - width)),
            top.coerceIn(bounds.top, maxOf(bounds.top, bounds.bottom - height)),
            width,
            height,
        )
}

/** Safe-area insets (cutout, gesture bar, rounded corners) in dp. */
public data class SafeAreaInsets(
    public val left: Float = 0f,
    public val top: Float = 0f,
    public val right: Float = 0f,
    public val bottom: Float = 0f,
) {
    public fun applyTo(screen: RectDp): RectDp =
        RectDp(
            screen.left + left,
            screen.top + top,
            (screen.width - left - right).coerceAtLeast(0f),
            (screen.height - top - bottom).coerceAtLeast(0f),
        )

    public companion object {
        public val ZERO: SafeAreaInsets = SafeAreaInsets()
    }
}

/** Anchor corner/edge a virtual control is positioned relative to. */
public enum class VirtualAnchor {
    TOP_LEFT,
    TOP_CENTER,
    TOP_RIGHT,
    CENTER_LEFT,
    CENTER,
    CENTER_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_CENTER,
    BOTTOM_RIGHT,
}

/** Kind of on-screen control. */
public enum class VirtualControlKind {
    BUTTON,
    JOYSTICK,
    DPAD,
    SLIDER,
    TOUCHPAD,
}

/**
 * One on-screen control definition. Positions are offsets in dp from the
 * anchor point of the safe area, so one layout survives rotation, cutouts
 * and foldable posture changes; [minTouchDp] enforces the 48dp accessibility
 * target even when the drawn art is smaller.
 */
public data class VirtualControl(
    public val id: String,
    public val kind: VirtualControlKind,
    public val anchor: VirtualAnchor,
    public val offsetXDp: Float,
    public val offsetYDp: Float,
    public val sizeDp: Float,
    public val opacity: Float = 0.55f,
    public val floating: Boolean = false,
    public val minTouchDp: Float = 48f,
) {
    init {
        require(id.isNotBlank()) { "virtual control id must not be blank" }
        require(sizeDp > 0f) { "sizeDp must be positive" }
        require(opacity in 0f..1f) { "opacity out of range" }
    }

    /** Drawn rectangle inside [safeArea]. */
    public fun rectIn(safeArea: RectDp): RectDp {
        val anchorPoint =
            when (anchor) {
                VirtualAnchor.TOP_LEFT -> Vec2f(safeArea.left, safeArea.top)
                VirtualAnchor.TOP_CENTER -> Vec2f(safeArea.center.x, safeArea.top)
                VirtualAnchor.TOP_RIGHT -> Vec2f(safeArea.right, safeArea.top)
                VirtualAnchor.CENTER_LEFT -> Vec2f(safeArea.left, safeArea.center.y)
                VirtualAnchor.CENTER -> safeArea.center
                VirtualAnchor.CENTER_RIGHT -> Vec2f(safeArea.right, safeArea.center.y)
                VirtualAnchor.BOTTOM_LEFT -> Vec2f(safeArea.left, safeArea.bottom)
                VirtualAnchor.BOTTOM_CENTER -> Vec2f(safeArea.center.x, safeArea.bottom)
                VirtualAnchor.BOTTOM_RIGHT -> Vec2f(safeArea.right, safeArea.bottom)
            }
        val center = Vec2f(anchorPoint.x + offsetXDp, anchorPoint.y + offsetYDp)
        return RectDp(center.x - sizeDp / 2f, center.y - sizeDp / 2f, sizeDp, sizeDp)
            .clampInside(safeArea)
    }

    /** Hit rectangle: drawn rect grown to at least [minTouchDp]. */
    public fun hitRectIn(safeArea: RectDp): RectDp {
        val rect = rectIn(safeArea)
        val touchSize = maxOf(sizeDp, minTouchDp)
        val center = rect.center
        return RectDp(center.x - touchSize / 2f, center.y - touchSize / 2f, touchSize, touchSize)
    }
}

/** A named set of virtual controls plus layout validation. */
public class VirtualLayout(
    controls: List<VirtualControl>,
) {
    private val byId: Map<String, VirtualControl>

    init {
        require(controls.map { it.id }.distinct().size == controls.size) {
            "duplicate virtual control ids"
        }
        byId = controls.associateBy { it.id }
    }

    public val controls: List<VirtualControl> get() = byId.values.toList()

    public fun control(id: String): VirtualControl? = byId[id]

    /** Problems a layout would have on a screen: overlaps and tiny targets. */
    public fun problems(
        screen: RectDp,
        insets: SafeAreaInsets = SafeAreaInsets.ZERO,
    ): List<String> {
        val safe = insets.applyTo(screen)
        val issues = mutableListOf<String>()
        val rects = controls.map { it to it.hitRectIn(safe) }
        for (i in rects.indices) {
            for (j in i + 1 until rects.size) {
                if (rects[i].second.overlaps(rects[j].second)) {
                    issues += "controls '${rects[i].first.id}' and '${rects[j].first.id}' overlap"
                }
            }
        }
        for (control in controls) {
            if (control.sizeDp < 32f) {
                issues += "control '${control.id}' is ${control.sizeDp}dp, below the 32dp visual minimum"
            }
        }
        return issues
    }

    /** Topmost control whose hit rect contains [point], or null. */
    public fun hitTest(
        point: Vec2f,
        screen: RectDp,
        insets: SafeAreaInsets = SafeAreaInsets.ZERO,
    ): VirtualControl? {
        val safe = insets.applyTo(screen)
        return controls.lastOrNull { it.hitRectIn(safe).contains(point) }
    }

    public companion object {
        /** Twin-stick shooter default: move left, aim right, jump/fire buttons. */
        public fun twinStickDefaults(): VirtualLayout =
            VirtualLayout(
                listOf(
                    VirtualControl(
                        "touch.joystick_left",
                        VirtualControlKind.JOYSTICK,
                        VirtualAnchor.BOTTOM_LEFT,
                        96f,
                        -96f,
                        128f,
                        floating = true,
                    ),
                    VirtualControl(
                        "touch.joystick_right",
                        VirtualControlKind.JOYSTICK,
                        VirtualAnchor.BOTTOM_RIGHT,
                        -96f,
                        -96f,
                        128f,
                        floating = true,
                    ),
                    VirtualControl(
                        "touch.button_jump",
                        VirtualControlKind.BUTTON,
                        VirtualAnchor.BOTTOM_RIGHT,
                        -64f,
                        -208f,
                        64f,
                    ),
                    VirtualControl(
                        "touch.button_fire",
                        VirtualControlKind.BUTTON,
                        VirtualAnchor.BOTTOM_RIGHT,
                        -160f,
                        -208f,
                        64f,
                    ),
                    VirtualControl(
                        "touch.button_pause",
                        VirtualControlKind.BUTTON,
                        VirtualAnchor.TOP_RIGHT,
                        -40f,
                        40f,
                        48f,
                    ),
                ),
            )
    }
}

/**
 * Runtime state of virtual controls fed by multitouch pointers. Each pointer
 * owns at most one control; floating joysticks recenter where the thumb
 * lands. Values are exposed as raw control values keyed by control id, ready
 * for [ActionEvaluator].
 */
public class VirtualControlRuntime(
    public val layout: VirtualLayout,
    public val shaping: StickShapingConfig = StickShapingConfig(),
) {
    private class PointerState(
        val controlId: String,
        var origin: Vec2f,
        var current: Vec2f,
    )

    private val pointers = LinkedHashMap<Int, PointerState>()
    private val buttonValues = LinkedHashMap<String, Float>()

    public val activePointerCount: Int get() = pointers.size

    /** Assigns a pointer to the control under it; returns the control id. */
    public fun onPointerDown(
        pointerId: Int,
        point: Vec2f,
        screen: RectDp,
        insets: SafeAreaInsets = SafeAreaInsets.ZERO,
    ): String? {
        val control = layout.hitTest(point, screen, insets) ?: return null
        val safe = insets.applyTo(screen)
        val origin = if (control.floating) point else control.rectIn(safe).center
        pointers[pointerId] = PointerState(control.id, origin, point)
        if (control.kind == VirtualControlKind.BUTTON) {
            buttonValues[control.id] = 1f
        }
        return control.id
    }

    public fun onPointerMove(
        pointerId: Int,
        point: Vec2f,
    ) {
        pointers[pointerId]?.current = point
    }

    public fun onPointerUp(pointerId: Int) {
        val state = pointers.remove(pointerId) ?: return
        if (pointers.values.none { it.controlId == state.controlId }) {
            buttonValues.remove(state.controlId)
        }
    }

    public fun cancelAll() {
        pointers.clear()
        buttonValues.clear()
    }

    public fun isPressed(controlId: String): Boolean = (buttonValues[controlId] ?: 0f) > 0f

    /** Shaped joystick vector for [controlId], zero when untouched. */
    public fun joystickVector(controlId: String): Vec2f {
        val control = layout.control(controlId) ?: return Vec2f.ZERO
        val state = pointers.values.firstOrNull { it.controlId == controlId } ?: return Vec2f.ZERO
        val radius = control.sizeDp / 2f
        if (radius <= 0f) return Vec2f.ZERO
        val raw =
            Vec2f(
                ((state.current.x - state.origin.x) / radius).coerceIn(-1f, 1f),
                ((state.current.y - state.origin.y) / radius).coerceIn(-1f, 1f),
            )
        return StickShaping.shape(raw, shaping)
    }

    /** Slider value in [0, 1] from the pointer's horizontal position. */
    public fun sliderValue(
        controlId: String,
        screen: RectDp,
        insets: SafeAreaInsets = SafeAreaInsets.ZERO,
    ): Float {
        val control = layout.control(controlId) ?: return 0f
        val state = pointers.values.firstOrNull { it.controlId == controlId } ?: return 0f
        val rect = control.rectIn(insets.applyTo(screen))
        if (rect.width <= 0f) return 0f
        return ((state.current.x - rect.left) / rect.width).coerceIn(0f, 1f)
    }

    /** All current raw values keyed by control id (buttons and stick axes). */
    public fun rawValues(): Map<String, Float> {
        val values = LinkedHashMap<String, Float>()
        values.putAll(buttonValues)
        for (control in layout.controls) {
            if (control.kind == VirtualControlKind.JOYSTICK) {
                val vector = joystickVector(control.id)
                values[control.id + "_x"] = vector.x
                values[control.id + "_y"] = vector.y
            }
        }
        return values
    }
}

/**
 * Radial (pie) menu selection: angle sectors with a center dead zone, used
 * for weapon wheels on gamepad stick, touch drag and gyro aim alike.
 */
public class RadialMenu(
    public val itemIds: List<String>,
    public val deadzone: Float = 0.35f,
    /** Angle of the first sector center, degrees, 0 = up, clockwise. */
    public val startAngleDegrees: Float = 0f,
) {
    init {
        require(itemIds.isNotEmpty()) { "radial menu needs at least one item" }
        require(deadzone in 0f..0.95f) { "deadzone out of range" }
    }

    public val sectorDegrees: Float get() = 360f / itemIds.size

    /** Selected index for a stick/drag vector, or -1 inside the dead zone. */
    public fun select(vector: Vec2f): Int {
        if (vector.length() < deadzone) return -1
        // Screen coords: y down. Angle 0 = up, increasing clockwise.
        var degrees = atan2(vector.x, -vector.y) * 180f / PI_F
        degrees -= startAngleDegrees
        degrees = ((degrees % 360f) + 360f) % 360f
        val index = ((degrees + sectorDegrees / 2f) / sectorDegrees).toInt() % itemIds.size
        return index
    }

    public fun selectedId(vector: Vec2f): String? = itemIds.getOrNull(select(vector))

    /** Center direction of sector [index] as a unit vector (screen coords). */
    public fun sectorDirection(index: Int): Vec2f {
        require(index in itemIds.indices) { "sector index out of range" }
        val radians = (startAngleDegrees + index * sectorDegrees) * PI_F / 180f
        return Vec2f(sin(radians), -cos(radians))
    }

    private companion object {
        public const val PI_F: Float = 3.1415927f
    }
}

/** One segment of a haptic pattern, platform-neutral. */
public data class HapticSegment(
    public val delayMillis: Long,
    public val durationMillis: Long,
    /** Intensity in [0, 1]; 0 means a silent gap segment. */
    public val intensity: Float,
    /** Sharpness in [0, 1] for devices with transient/continuous distinction. */
    public val sharpness: Float = 0.5f,
) {
    init {
        require(delayMillis >= 0L && durationMillis >= 0L) { "haptic times must not be negative" }
        require(intensity in 0f..1f && sharpness in 0f..1f) { "haptic intensity/sharpness out of range" }
    }
}

/**
 * Compiles named haptic patterns to the timing/amplitude arrays Android's
 * VibrationEffect and gamepad rumble consume, applying the player's global
 * intensity, a cooldown so damage spam does not buzz continuously, and a
 * hard duration cap for accessibility.
 */
public class HapticPatternCompiler(
    public var enabled: Boolean = true,
    public var intensityScale: Float = 1f,
    public val maxTotalMillis: Long = 1_000L,
    public val cooldownMillis: Long = 40L,
) {
    private var lastPlayedMillis: Long = Long.MIN_VALUE / 2

    /** Built-in patterns; games may register their own via [register]. */
    private val patterns: LinkedHashMap<String, List<HapticSegment>> =
        linkedMapOf(
            "tap" to listOf(HapticSegment(0L, 12L, 0.4f, 0.8f)),
            "confirm" to
                listOf(
                    HapticSegment(0L, 15L, 0.5f, 0.7f),
                    HapticSegment(40L, 25L, 0.7f, 0.7f),
                ),
            "damage" to listOf(HapticSegment(0L, 90L, 1f, 0.3f)),
            "explosion" to
                listOf(
                    HapticSegment(0L, 180L, 1f, 0.1f),
                    HapticSegment(30L, 240L, 0.6f, 0.1f),
                ),
            "pickup" to listOf(HapticSegment(0L, 20L, 0.35f, 0.9f)),
            "error" to
                listOf(
                    HapticSegment(0L, 40L, 0.8f, 0.5f),
                    HapticSegment(60L, 40L, 0.8f, 0.5f),
                ),
            "heartbeat" to
                listOf(
                    HapticSegment(0L, 60L, 0.7f, 0.2f),
                    HapticSegment(120L, 45L, 0.5f, 0.2f),
                ),
        )

    public fun register(
        name: String,
        segments: List<HapticSegment>,
    ) {
        require(name.isNotBlank() && segments.isNotEmpty()) { "haptic pattern needs a name and segments" }
        patterns[name] = segments
    }

    public fun knownPatterns(): List<String> = patterns.keys.toList()

    public fun totalDurationMillis(name: String): Long = patterns[name]?.sumOf { it.delayMillis + it.durationMillis } ?: 0L

    /**
     * Compiles [name] to parallel timing/amplitude arrays (amplitude 0..255),
     * or null when disabled, unknown, or inside the cooldown window.
     */
    public fun compile(
        name: String,
        nowMillis: Long,
    ): Pair<LongArray, IntArray>? {
        if (!enabled) return null
        val segments = patterns[name] ?: return null
        if (nowMillis - lastPlayedMillis < cooldownMillis) return null
        val timings = mutableListOf<Long>()
        val amplitudes = mutableListOf<Int>()
        var total = 0L
        for (segment in segments) {
            if (total >= maxTotalMillis) break
            if (segment.delayMillis > 0L) {
                timings += segment.delayMillis
                amplitudes += 0
                total += segment.delayMillis
            }
            val duration = minOf(segment.durationMillis, maxTotalMillis - total)
            if (duration <= 0L) break
            timings += duration
            amplitudes +=
                (segment.intensity * intensityScale.coerceIn(0f, 1f) * 255f)
                    .toInt()
                    .coerceIn(0, 255)
            total += duration
        }
        if (timings.isEmpty()) return null
        lastPlayedMillis = nowMillis
        return timings.toLongArray() to amplitudes.toIntArray()
    }

    /** Stereo rumble motors (low/high frequency) for a pattern's peak. */
    public fun rumbleMotors(name: String): Pair<Float, Float> {
        val segments = patterns[name] ?: return 0f to 0f
        if (!enabled) return 0f to 0f
        var low = 0f
        var high = 0f
        for (segment in segments) {
            val scaled = segment.intensity * intensityScale.coerceIn(0f, 1f)
            low = maxOf(low, scaled * (1f - segment.sharpness))
            high = maxOf(high, scaled * segment.sharpness)
        }
        return low to high
    }
}
