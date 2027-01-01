package dev.ma3d.platformjvm

import dev.ma3d.kmp.ActionMap
import dev.ma3d.kmp.InputBinding
import dev.ma3d.kmp.InputDeviceKind
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Desktop input depth: physical keyboard layouts (bindings by position,
 * labels by layout), mouse sensitivity/acceleration model, multi-monitor
 * and window-mode model, and translation into the shared action model.
 *
 * Bindings use physical position ids (`key.w` = the key in the W position
 * on a US board), so WASD stays under the left hand on AZERTY/QWERTZ;
 * only the displayed label changes. That is the whole point of position
 * ids in kmp-core's naming convention.
 */

public enum class KeyboardLayout {
    QWERTY_US,
    QWERTY_ES,
    AZERTY_FR,
    QWERTZ_DE,
    DVORAK,
}

/** Physical key positions Ma3d binds, in US-QWERTY naming. */
public object KeyboardPositions {
    public val letterPositions: List<String> =
        listOf(
            "key.q",
            "key.w",
            "key.e",
            "key.r",
            "key.t",
            "key.y",
            "key.u",
            "key.i",
            "key.o",
            "key.p",
            "key.a",
            "key.s",
            "key.d",
            "key.f",
            "key.g",
            "key.h",
            "key.j",
            "key.k",
            "key.l",
            "key.z",
            "key.x",
            "key.c",
            "key.v",
            "key.b",
            "key.n",
            "key.m",
        )

    private val labels: Map<KeyboardLayout, Map<String, String>> =
        mapOf(
            KeyboardLayout.AZERTY_FR to
                mapOf(
                    "key.q" to "A",
                    "key.w" to "Z",
                    "key.a" to "Q",
                    "key.z" to "W",
                    "key.m" to ",",
                    "key.semicolon" to "M",
                ),
            KeyboardLayout.QWERTZ_DE to
                mapOf("key.y" to "Z", "key.z" to "Y"),
            KeyboardLayout.QWERTY_ES to
                mapOf("key.semicolon" to "Ñ"),
            KeyboardLayout.DVORAK to
                mapOf(
                    "key.q" to "'",
                    "key.w" to ",",
                    "key.e" to ".",
                    "key.r" to "P",
                    "key.t" to "Y",
                    "key.y" to "F",
                    "key.u" to "G",
                    "key.i" to "C",
                    "key.o" to "R",
                    "key.p" to "L",
                    "key.a" to "A",
                    "key.s" to "O",
                    "key.d" to "E",
                    "key.f" to "U",
                    "key.g" to "I",
                    "key.h" to "D",
                    "key.j" to "H",
                    "key.k" to "T",
                    "key.l" to "N",
                    "key.z" to ";",
                    "key.x" to "Q",
                    "key.c" to "J",
                    "key.v" to "K",
                    "key.b" to "X",
                    "key.n" to "B",
                    "key.m" to "M",
                ),
        )

    private val specialLabels: Map<String, String> =
        mapOf(
            "key.space" to "Space",
            "key.shift_left" to "Shift",
            "key.shift_right" to "Shift",
            "key.ctrl_left" to "Ctrl",
            "key.ctrl_right" to "Ctrl",
            "key.alt_left" to "Alt",
            "key.escape" to "Esc",
            "key.enter" to "Enter",
            "key.tab" to "Tab",
            "key.backspace" to "Backspace",
        )

    /** Display label for a physical position under [layout]. */
    public fun label(
        controlId: String,
        layout: KeyboardLayout,
    ): String {
        labels[layout]?.get(controlId)?.let { return it }
        specialLabels[controlId]?.let { return it }
        val suffix = controlId.removePrefix("key.")
        return suffix.uppercase()
    }

    /** Human-readable binding, e.g. "Shift + W" (layout-aware). */
    public fun describeBinding(
        binding: InputBinding,
        layout: KeyboardLayout,
    ): String {
        val parts = binding.modifiers.sorted().map { label(it, layout) } + label(binding.control, layout)
        return parts.joinToString(" + ")
    }

    /** True when a position exists on every layout (safe default binding). */
    public fun isUniversalPosition(controlId: String): Boolean = controlId in letterPositions || controlId in specialLabels
}

/**
 * Mouse model: DPI-aware sensitivity (cm per 360° turn), optional
 * acceleration curve, angle snapping off by default, raw-input note.
 * Sensitivity is expressed the way players compare across games.
 */
public data class MouseSettings(
    public val dpi: Int = 800,
    public val sensitivity: Float = 1f,
    public val accelerationEnabled: Boolean = false,
    public val accelerationExponent: Float = 1.2f,
    public val invertY: Boolean = false,
    public val rawInput: Boolean = true,
) {
    init {
        require(dpi in 100..32_000) { "dpi must be in [100, 32000]" }
        require(sensitivity > 0f) { "sensitivity must be positive" }
        require(accelerationExponent in 1f..2f) { "acceleration exponent must be in [1, 2]" }
    }

    /** Degrees of turn per mouse count at current settings. */
    public fun degreesPerCount(): Double = BASE_DEGREES_PER_COUNT * sensitivity

    /** Centimeters of mouse travel for a full 360° turn. */
    public fun cmPer360(): Double {
        val countsPer360 = 360.0 / degreesPerCount()
        val inches = countsPer360 / dpi
        return inches * 2.54
    }

    /** Sensitivity value that yields a target cm/360 at this DPI. */
    public fun sensitivityForCmPer360(targetCm: Double): Float {
        require(targetCm > 0) { "target cm/360 must be positive" }
        val countsPer360 = targetCm / 2.54 * dpi
        return (360.0 / countsPer360 / BASE_DEGREES_PER_COUNT).toFloat()
    }

    /**
     * Applies settings to a raw delta (counts), returning aim delta in
     * degrees. Acceleration scales with speed when enabled.
     */
    public fun aimDeltaDegrees(
        dxCounts: Float,
        dyCounts: Float,
    ): Pair<Float, Float> {
        var scale = degreesPerCount().toFloat()
        if (accelerationEnabled) {
            val speed = sqrt(dxCounts * dxCounts + dyCounts * dyCounts)
            if (speed > 1f) {
                scale *= speed.toDouble().pow((accelerationExponent - 1f).toDouble()).toFloat()
            }
        }
        val yaw = dxCounts * scale
        val pitch = (if (invertY) dyCounts else -dyCounts) * scale
        return yaw to pitch
    }

    public companion object {
        /** Ma3d base: 0.022°/count at sensitivity 1 (common FPS convention). */
        public const val BASE_DEGREES_PER_COUNT: Double = 0.022
    }
}

/** One physical monitor as the OS reports it. */
public data class MonitorModel(
    public val id: String,
    public val widthPixels: Int,
    public val heightPixels: Int,
    public val refreshRateHz: Float = 60f,
    public val scaleFactor: Float = 1f,
    public val isPrimary: Boolean = false,
    public val xOffsetPixels: Int = 0,
    public val yOffsetPixels: Int = 0,
) {
    init {
        require(widthPixels > 0 && heightPixels > 0) { "monitor size must be positive" }
        require(scaleFactor > 0f) { "scaleFactor must be positive" }
    }

    /** Logical (DPI-scaled) size the UI lays out in. */
    public val logicalWidth: Int get() = (widthPixels / scaleFactor).toInt()
    public val logicalHeight: Int get() = (heightPixels / scaleFactor).toInt()
    public val aspectRatio: Float get() = widthPixels.toFloat() / heightPixels
}

public enum class WindowMode {
    WINDOWED,
    BORDERLESS_FULLSCREEN,
    EXCLUSIVE_FULLSCREEN,
}

public data class WindowPlacement(
    public val mode: WindowMode,
    public val monitorId: String,
    public val widthPixels: Int,
    public val heightPixels: Int,
    public val xPixels: Int = 0,
    public val yPixels: Int = 0,
)

public object WindowPlacementPlanner {
    /**
     * Placement for a mode on a monitor. Borderless uses the monitor's
     * native size (fast alt-tab, recommended); exclusive may use a lower
     * resolution for performance; windowed centers at 80% of the monitor.
     */
    public fun plan(
        mode: WindowMode,
        monitor: MonitorModel,
        requestedWidth: Int? = null,
        requestedHeight: Int? = null,
    ): WindowPlacement =
        when (mode) {
            WindowMode.BORDERLESS_FULLSCREEN ->
                WindowPlacement(mode, monitor.id, monitor.widthPixels, monitor.heightPixels, monitor.xOffsetPixels, monitor.yOffsetPixels)
            WindowMode.EXCLUSIVE_FULLSCREEN ->
                WindowPlacement(
                    mode,
                    monitor.id,
                    requestedWidth ?: monitor.widthPixels,
                    requestedHeight ?: monitor.heightPixels,
                    monitor.xOffsetPixels,
                    monitor.yOffsetPixels,
                )
            WindowMode.WINDOWED -> {
                val width = requestedWidth ?: (monitor.widthPixels * 0.8f).toInt()
                val height = requestedHeight ?: (monitor.heightPixels * 0.8f).toInt()
                WindowPlacement(
                    mode,
                    monitor.id,
                    width,
                    height,
                    monitor.xOffsetPixels + (monitor.widthPixels - width) / 2,
                    monitor.yOffsetPixels + (monitor.heightPixels - height) / 2,
                )
            }
        }

    /** Monitor containing a point (for "open on the monitor the cursor is on"). */
    public fun monitorAt(
        monitors: List<MonitorModel>,
        xPixels: Int,
        yPixels: Int,
    ): MonitorModel? =
        monitors.firstOrNull { monitor ->
            xPixels in monitor.xOffsetPixels until monitor.xOffsetPixels + monitor.widthPixels &&
                yPixels in monitor.yOffsetPixels until monitor.yOffsetPixels + monitor.heightPixels
        } ?: monitors.firstOrNull { it.isPrimary } ?: monitors.firstOrNull()

    /** Render resolution for a window at a render scale, at least 320x180. */
    public fun renderResolution(
        placement: WindowPlacement,
        renderScale: Float,
    ): Pair<Int, Int> {
        require(renderScale in 0.25f..2f) { "renderScale must be in [0.25, 2]" }
        return maxOf(320, (placement.widthPixels * renderScale).toInt()) to
            maxOf(180, (placement.heightPixels * renderScale).toInt())
    }
}

/**
 * Desktop raw-input translator into the shared action model: keyboard
 * positions, mouse buttons/axes/wheel, and focus-loss clearing.
 */
public class DesktopInputTranslator {
    private val raw = LinkedHashMap<String, Float>()
    private var mouseAxisX: Float = 0f
    private var mouseAxisY: Float = 0f
    private var wheelAccumulator: Float = 0f

    public fun onKey(
        controlId: String,
        pressed: Boolean,
    ) {
        require(controlId.startsWith("key.")) { "keyboard control ids start with 'key.'" }
        raw[controlId] = if (pressed) 1f else 0f
    }

    public fun onMouseButton(
        button: Int,
        pressed: Boolean,
    ) {
        val control =
            when (button) {
                1 -> "mouse.left"
                2 -> "mouse.middle"
                3 -> "mouse.right"
                4 -> "mouse.side_back"
                5 -> "mouse.side_forward"
                else -> "mouse.button$button"
            }
        raw[control] = if (pressed) 1f else 0f
    }

    /** Mouse movement this frame, normalized so 100 counts = full deflection. */
    public fun onMouseMove(
        dxCounts: Float,
        dyCounts: Float,
    ) {
        mouseAxisX = (dxCounts / 100f).coerceIn(-1f, 1f)
        mouseAxisY = (-dyCounts / 100f).coerceIn(-1f, 1f)
    }

    public fun onWheel(notches: Float) {
        wheelAccumulator += notches
    }

    /** Snapshot for the action evaluator; mouse axes/wheel are per-frame. */
    public fun snapshot(): Map<String, Float> {
        val out = LinkedHashMap(raw)
        out["mouse.axis_x"] = mouseAxisX
        out["mouse.axis_y"] = mouseAxisY
        out["mouse.wheel_y"] = wheelAccumulator.coerceIn(-1f, 1f)
        return out
    }

    /** Call after each evaluation: axes and wheel reset, held keys persist. */
    public fun endFrame() {
        mouseAxisX = 0f
        mouseAxisY = 0f
        wheelAccumulator = 0f
    }

    /** Focus loss: nothing may stay stuck. */
    public fun reset() {
        raw.clear()
        endFrame()
    }

    public fun pressedControls(): List<String> =
        raw.entries
            .filter { it.value >= 0.5f }
            .map { it.key }
            .sorted()

    /** Binding captured from a desktop key press, for remap UI. */
    public fun bindingFor(controlId: String): InputBinding =
        InputBinding(
            device = if (controlId.startsWith("mouse.")) InputDeviceKind.MOUSE else InputDeviceKind.KEYBOARD,
            control = controlId,
        )

    /** Default desktop map is the shared gameplay map (one path, every platform). */
    public fun defaultActionMap(): ActionMap = ActionMap.gameplayDefaults()
}
