package dev.ma3d.platformandroid

import kotlin.math.abs

/*
 * Device wiring depth for Android: the pure models behind what
 * MainActivity registers with the platform.
 *
 * - InputDevice hotplug: gamepads/keyboards/mice appear and vanish
 *   mid-game (Bluetooth); the registry classifies capabilities from
 *   source masks, tracks players, and tells the game what to clear
 *   when a device leaves so no button stays held forever.
 * - MotionRange normalization: axes are not all [-1, 1]; flat/fuzz
 *   from InputDevice.MotionRange decide real dead zones per device.
 * - Window insets: system bars, cutout and IME shrink the safe
 *   viewport; HUD layout must follow the insets, not the surface.
 * - Saved state: a versioned, checksummed key/value codec for
 *   Bundle/process-death restore that tolerates corruption.
 * - Trim memory / thermal / battery policy: what to shed, in order,
 *   before the system kills the process.
 *
 * Everything is pure Kotlin over platform-shaped values; the activity
 * copies Android objects into these models and obeys the results.
 * Physical properties (rumble strength, gyro bias, stylus curves)
 * remain real-device checks no emulator can verify.
 */

/** Capability flags decoded from an InputDevice source mask. */
public data class DeviceCapabilities(
    public val isGamepad: Boolean = false,
    public val isJoystick: Boolean = false,
    public val isKeyboard: Boolean = false,
    public val isMouse: Boolean = false,
    public val isTouchscreen: Boolean = false,
    public val isStylus: Boolean = false,
    public val isTouchpad: Boolean = false,
    public val hasVibrator: Boolean = false,
) {
    public val isPlayerDevice: Boolean get() = isGamepad || isJoystick

    public companion object {
        // InputDevice.SOURCE_* public SDK values.
        public const val SOURCE_KEYBOARD: Int = 0x00000101
        public const val SOURCE_DPAD: Int = 0x00000201
        public const val SOURCE_GAMEPAD: Int = 0x00000401
        public const val SOURCE_TOUCHSCREEN: Int = 0x00001002
        public const val SOURCE_MOUSE: Int = 0x00002002
        public const val SOURCE_STYLUS: Int = 0x00004002
        public const val SOURCE_JOYSTICK: Int = 0x01000010
        public const val SOURCE_TOUCHPAD: Int = 0x00100008

        public fun fromSourceMask(
            sourceMask: Int,
            hasVibrator: Boolean = false,
        ): DeviceCapabilities =
            DeviceCapabilities(
                isGamepad =
                    sourceMask and SOURCE_GAMEPAD == SOURCE_GAMEPAD ||
                        sourceMask and SOURCE_DPAD == SOURCE_DPAD,
                isJoystick = sourceMask and SOURCE_JOYSTICK == SOURCE_JOYSTICK,
                isKeyboard = sourceMask and SOURCE_KEYBOARD == SOURCE_KEYBOARD,
                isMouse = sourceMask and SOURCE_MOUSE == SOURCE_MOUSE,
                isTouchscreen = sourceMask and SOURCE_TOUCHSCREEN == SOURCE_TOUCHSCREEN,
                isStylus = sourceMask and SOURCE_STYLUS == SOURCE_STYLUS,
                isTouchpad = sourceMask and SOURCE_TOUCHPAD == SOURCE_TOUCHPAD,
                hasVibrator = hasVibrator,
            )
    }
}

/** One connected input device as the platform reports it. */
public data class ConnectedDevice(
    public val deviceId: Int,
    public val name: String,
    public val vendorId: Int = 0,
    public val productId: Int = 0,
    public val capabilities: DeviceCapabilities,
    public val isExternal: Boolean = true,
)

/** What changed when a device event was applied to the registry. */
public data class DeviceChange(
    public val added: ConnectedDevice? = null,
    public val removed: ConnectedDevice? = null,
    /** Player slot freed by a removal, -1 when none. */
    public val freedPlayerSlot: Int = -1,
    /** True when held input from this device must be cleared now. */
    public val mustClearHeldInput: Boolean = false,
)

/**
 * Hotplug registry with player-slot assignment. Gamepads claim the
 * lowest free slot (0..3); removal frees the slot and demands held
 * input be cleared — the Bluetooth-disconnect stuck-button bug.
 * Re-adding the same vendor/product reclaims its old slot when free,
 * so reconnecting mid-match restores the same player.
 */
public class InputDeviceRegistry(
    public val maxPlayers: Int = 4,
) {
    init {
        require(maxPlayers in 1..8) { "maxPlayers must be in [1, 8]" }
    }

    private val devices = LinkedHashMap<Int, ConnectedDevice>()
    private val slotByDeviceId = LinkedHashMap<Int, Int>()
    private val rememberedSlotByIdentity = LinkedHashMap<Pair<Int, Int>, Int>()

    public fun devices(): List<ConnectedDevice> = devices.values.toList()

    public fun gamepads(): List<ConnectedDevice> = devices.values.filter { it.capabilities.isPlayerDevice }

    public fun playerSlot(deviceId: Int): Int? = slotByDeviceId[deviceId]

    public fun deviceForPlayer(slot: Int): ConnectedDevice? =
        slotByDeviceId.entries.firstOrNull { it.value == slot }?.let { devices[it.key] }

    public fun onDeviceAdded(device: ConnectedDevice): DeviceChange {
        val replaced = devices.put(device.deviceId, device)
        if (replaced != null) return DeviceChange(added = device)
        if (!device.capabilities.isPlayerDevice) return DeviceChange(added = device)
        val identity = device.vendorId to device.productId
        val remembered = rememberedSlotByIdentity[identity]
        val slot =
            when {
                remembered != null && remembered !in slotByDeviceId.values -> remembered
                else -> (0 until maxPlayers).firstOrNull { it !in slotByDeviceId.values }
            }
        if (slot != null) {
            slotByDeviceId[device.deviceId] = slot
            rememberedSlotByIdentity[identity] = slot
        }
        return DeviceChange(added = device)
    }

    public fun onDeviceRemoved(deviceId: Int): DeviceChange {
        val removed = devices.remove(deviceId) ?: return DeviceChange()
        val slot = slotByDeviceId.remove(deviceId) ?: -1
        return DeviceChange(
            removed = removed,
            freedPlayerSlot = slot,
            mustClearHeldInput =
                removed.capabilities.isPlayerDevice ||
                    removed.capabilities.isKeyboard ||
                    removed.capabilities.isMouse,
        )
    }

    public fun onDeviceChanged(device: ConnectedDevice): DeviceChange {
        val existed = device.deviceId in devices
        devices[device.deviceId] = device
        return if (existed) DeviceChange() else onDeviceAdded(device)
    }

    /** True when any external keyboard/mouse/gamepad is attached. */
    public fun hasExternalControls(): Boolean =
        devices.values.any {
            it.isExternal &&
                (
                    it.capabilities.isPlayerDevice ||
                        it.capabilities.isKeyboard ||
                        it.capabilities.isMouse
                )
        }

    public fun clear() {
        devices.clear()
        slotByDeviceId.clear()
    }
}

/**
 * One axis range as InputDevice.MotionRange reports it: min/max plus
 * [flat] (center dead zone radius) and [fuzz] (noise) in axis units.
 */
public data class MotionRangeModel(
    public val axis: Int,
    public val min: Float,
    public val max: Float,
    public val flat: Float = 0f,
    public val fuzz: Float = 0f,
    public val resolution: Float = 0f,
) {
    init {
        require(max > min) { "axis range must have max > min" }
        require(flat >= 0f && fuzz >= 0f) { "flat/fuzz must not be negative" }
    }

    public val center: Float get() = (min + max) / 2f
    public val span: Float get() = max - min

    /**
     * Normalizes a raw axis value to [-1, 1] (or [0, 1] for trigger
     * ranges starting at 0), applying the device's own flat zone:
     * values inside flat+fuzz of center read exactly zero.
     */
    public fun normalize(rawValue: Float): Float {
        val clamped = rawValue.coerceIn(min, max)
        val deadRadius = flat + fuzz
        return if (min >= 0f) {
            if (clamped <= deadRadius) 0f else ((clamped - deadRadius) / (max - deadRadius)).coerceIn(0f, 1f)
        } else {
            val offset = clamped - center
            val halfSpan = span / 2f
            when {
                abs(offset) <= deadRadius -> 0f
                offset > 0f -> ((offset - deadRadius) / (halfSpan - deadRadius)).coerceIn(0f, 1f)
                else -> ((offset + deadRadius) / (halfSpan - deadRadius)).coerceIn(-1f, 0f)
            }
        }
    }

    /** Quantizes to the device resolution when it reports one. */
    public fun quantize(rawValue: Float): Float =
        if (resolution <= 0f) {
            rawValue
        } else {
            (rawValue / resolution).toInt() * resolution
        }
}

/** Window insets in pixels, as WindowInsets reports them. */
public data class WindowInsetsModel(
    public val systemLeft: Int = 0,
    public val systemTop: Int = 0,
    public val systemRight: Int = 0,
    public val systemBottom: Int = 0,
    public val cutoutLeft: Int = 0,
    public val cutoutTop: Int = 0,
    public val cutoutRight: Int = 0,
    public val cutoutBottom: Int = 0,
    public val imeBottom: Int = 0,
    public val imeVisible: Boolean = false,
) {
    /** Safe rect inside a surface after bars+cutout (IME excluded). */
    public fun safeRect(
        surfaceWidthPx: Int,
        surfaceHeightPx: Int,
    ): IntArray {
        val left = maxOf(systemLeft, cutoutLeft).coerceIn(0, surfaceWidthPx)
        val top = maxOf(systemTop, cutoutTop).coerceIn(0, surfaceHeightPx)
        val right = (surfaceWidthPx - maxOf(systemRight, cutoutRight)).coerceIn(left, surfaceWidthPx)
        val bottom =
            (surfaceHeightPx - maxOf(systemBottom, cutoutBottom)).coerceIn(top, surfaceHeightPx)
        return intArrayOf(left, top, right, bottom)
    }

    /**
     * Height available above the soft keyboard; text fields and chat
     * UI must live in this band while the IME is up.
     */
    public fun visibleHeightAboveIme(surfaceHeightPx: Int): Int =
        if (imeVisible) (surfaceHeightPx - imeBottom).coerceAtLeast(0) else surfaceHeightPx

    /** True when insets eat more than [fraction] of the surface. */
    public fun isCramped(
        surfaceWidthPx: Int,
        surfaceHeightPx: Int,
        fraction: Float = 0.35f,
    ): Boolean {
        if (surfaceWidthPx <= 0 || surfaceHeightPx <= 0) return true
        val safe = safeRect(surfaceWidthPx, surfaceHeightPx)
        val safeArea = (safe[2] - safe[0]).toLong() * (safe[3] - safe[1]).toLong()
        val totalArea = surfaceWidthPx.toLong() * surfaceHeightPx.toLong()
        return safeArea < totalArea * (1f - fraction)
    }
}

/**
 * Versioned saved-state codec for process death / recreation.
 * Format: `ma3d-state-v1` header, escaped `key=value` lines, FNV-1a
 * checksum trailer. Corruption or a newer version decodes to null
 * (fresh start) instead of crashing restore — Android may hand back
 * state written by an older build after an update.
 */
public object SavedStateCodec {
    public const val HEADER: String = "ma3d-state-v1"

    public fun encode(values: Map<String, String>): String {
        val body =
            values.entries
                .sortedBy { it.key }
                .joinToString("\n") { "${escape(it.key)}=${escape(it.value)}" }
        val payload = if (body.isEmpty()) HEADER else "$HEADER\n$body"
        return payload + "\nchecksum=" + checksum(payload)
    }

    public fun decode(text: String): Map<String, String>? {
        val lines = text.split("\n")
        if (lines.isEmpty() || lines[0] != HEADER) return null
        val checksumLine = lines.lastOrNull() ?: return null
        if (!checksumLine.startsWith("checksum=")) return null
        val payload = lines.dropLast(1).joinToString("\n")
        if (checksumLine.removePrefix("checksum=") != checksum(payload)) return null
        val values = LinkedHashMap<String, String>()
        for (line in lines.subList(1, lines.size - 1)) {
            if (line.isEmpty()) continue
            val separator = line.indexOf('=')
            if (separator <= 0) return null
            values[unescape(line.substring(0, separator))] =
                unescape(line.substring(separator + 1))
        }
        return values
    }

    /** FNV-1a 32-bit, hex. Integrity check, not a security MAC. */
    public fun checksum(payload: String): String {
        var hash = -375076303 // FNV offset basis as signed int
        for (char in payload) {
            hash = hash xor char.code
            hash *= 16777619 // FNV prime
        }
        return (hash.toLong() and 0xFFFFFFFFL).toString(16).padStart(8, '0')
    }

    private fun escape(text: String): String =
        text
            .replace("\\", "\\\\")
            .replace("\n", "\\n")
            .replace("=", "\\=")

    private fun unescape(text: String): String {
        val result = StringBuilder()
        var index = 0
        while (index < text.length) {
            if (text[index] == '\\' && index + 1 < text.length) {
                when (text[index + 1]) {
                    'n' -> result.append('\n')
                    '\\' -> result.append('\\')
                    '=' -> result.append('=')
                    else -> result.append(text[index + 1])
                }
                index += 2
            } else {
                result.append(text[index])
                index++
            }
        }
        return result.toString()
    }
}

/** What to shed at each memory/thermal pressure level, in order. */
public enum class ShedAction {
    CLEAR_INPUT_STATE,
    DROP_TEXTURE_CACHE,
    DROP_AUDIO_CACHE,
    REDUCE_RENDER_SCALE,
    PAUSE_SIMULATION,
    SAVE_AND_EXIT,
}

public object PressurePolicy {
    // ComponentCallbacks2 trim levels (public SDK values).
    public const val TRIM_RUNNING_MODERATE: Int = 5
    public const val TRIM_RUNNING_LOW: Int = 10
    public const val TRIM_RUNNING_CRITICAL: Int = 15
    public const val TRIM_UI_HIDDEN: Int = 20
    public const val TRIM_BACKGROUND: Int = 40
    public const val TRIM_MODERATE: Int = 60
    public const val TRIM_COMPLETE: Int = 80

    /** Ordered shed actions for an onTrimMemory [level]. */
    public fun forTrimLevel(level: Int): List<ShedAction> =
        when {
            level >= TRIM_COMPLETE ->
                listOf(
                    ShedAction.CLEAR_INPUT_STATE,
                    ShedAction.DROP_TEXTURE_CACHE,
                    ShedAction.DROP_AUDIO_CACHE,
                    ShedAction.PAUSE_SIMULATION,
                    ShedAction.SAVE_AND_EXIT,
                )
            level >= TRIM_MODERATE ->
                listOf(
                    ShedAction.DROP_TEXTURE_CACHE,
                    ShedAction.DROP_AUDIO_CACHE,
                    ShedAction.REDUCE_RENDER_SCALE,
                )
            level >= TRIM_BACKGROUND ->
                listOf(ShedAction.DROP_TEXTURE_CACHE, ShedAction.DROP_AUDIO_CACHE)
            level >= TRIM_UI_HIDDEN -> listOf(ShedAction.CLEAR_INPUT_STATE)
            level >= TRIM_RUNNING_CRITICAL ->
                listOf(
                    ShedAction.CLEAR_INPUT_STATE,
                    ShedAction.DROP_TEXTURE_CACHE,
                    ShedAction.REDUCE_RENDER_SCALE,
                )
            level >= TRIM_RUNNING_LOW -> listOf(ShedAction.DROP_TEXTURE_CACHE)
            level >= TRIM_RUNNING_MODERATE -> listOf(ShedAction.DROP_AUDIO_CACHE)
            else -> emptyList()
        }

    /** Render-scale multiplier for a thermal state (PowerManager). */
    public fun renderScaleForThermal(thermalState: ThermalState): Float =
        when (thermalState) {
            ThermalState.NONE, ThermalState.LIGHT -> 1f
            ThermalState.MODERATE -> 0.85f
            ThermalState.SEVERE -> 0.7f
            ThermalState.CRITICAL -> 0.55f
            ThermalState.EMERGENCY, ThermalState.SHUTDOWN -> 0.4f
        }

    /** Frame-rate cap suggestion under thermal + battery pressure. */
    public fun frameCapFor(
        thermalState: ThermalState,
        batteryPercent: Int?,
        isCharging: Boolean,
        displayRefreshHz: Int,
    ): Int {
        var cap = displayRefreshHz
        cap =
            when (thermalState) {
                ThermalState.NONE, ThermalState.LIGHT -> cap
                ThermalState.MODERATE -> minOf(cap, 60)
                ThermalState.SEVERE -> minOf(cap, 45)
                ThermalState.CRITICAL -> minOf(cap, 30)
                ThermalState.EMERGENCY, ThermalState.SHUTDOWN -> minOf(cap, 20)
            }
        if (!isCharging && batteryPercent != null && batteryPercent <= 15) {
            cap = minOf(cap, 30)
        }
        return cap.coerceAtLeast(1)
    }
}

/**
 * Refresh-rate negotiation: pick the display mode that divides the
 * simulation rate evenly (120 Hz display, 60 Hz sim = every frame
 * shown twice, no judder) and never exceed the thermal/battery cap.
 */
public object RefreshRateNegotiation {
    public fun choose(
        supportedHz: List<Float>,
        simulationHz: Int,
        capHz: Int,
    ): Float {
        require(simulationHz > 0 && capHz > 0) { "rates must be positive" }
        val candidates = supportedHz.filter { it > 0f && it <= capHz + 0.5f }
        if (candidates.isEmpty()) {
            return supportedHz.minOrNull() ?: simulationHz.toFloat()
        }
        val exactMultiple =
            candidates.filter { hz ->
                val ratio = hz / simulationHz
                abs(ratio - ratio.toInt()) < 0.02f && ratio >= 1f
            }
        return exactMultiple.maxOrNull() ?: candidates.max()
    }

    /** True when [displayHz] shows each simulation frame equally. */
    public fun isJudderFree(
        displayHz: Float,
        simulationHz: Int,
    ): Boolean {
        if (simulationHz <= 0 || displayHz <= 0f) return false
        val ratio = displayHz / simulationHz
        return ratio >= 1f && abs(ratio - ratio.toInt()) < 0.02f
    }
}
