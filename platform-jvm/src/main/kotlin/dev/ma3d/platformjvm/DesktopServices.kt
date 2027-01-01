package dev.ma3d.platformjvm

import java.io.File
import kotlin.math.abs

/*
 * Desktop platform services: gamepad mapping database, clipboard, file
 * dialogs, audio devices, power state, DPI and window-state persistence.
 *
 * Models are pure and headless-safe; the few places that touch AWT /
 * javax.sound are guarded so loading this file in CI (no display, no audio
 * hardware) never throws. The real GLFW/LWJGL backend feeds the same models
 * on a player's machine.
 */

/** One SDL gamecontrollerdb mapping entry for a physical gamepad. */
public data class GamepadMapping(
    public val guid: String,
    public val name: String,
    public val platform: String,
    /** SDL control name -> raw index, e.g. "a" -> "b0", "leftx" -> "a0". */
    public val bindings: Map<String, String>,
) {
    /** Shared Ma3d control id for an SDL control name, or null. */
    public fun controlIdFor(sdlControl: String): String? =
        when (sdlControl) {
            "a" -> "pad.south"
            "b" -> "pad.east"
            "x" -> "pad.west"
            "y" -> "pad.north"
            "leftshoulder" -> "pad.left_bumper"
            "rightshoulder" -> "pad.right_bumper"
            "lefttrigger" -> "pad.left_trigger"
            "righttrigger" -> "pad.right_trigger"
            "leftstick" -> "pad.left_stick_click"
            "rightstick" -> "pad.right_stick_click"
            "start" -> "pad.start"
            "back" -> "pad.select"
            "dpup" -> "pad.dpad_up"
            "dpdown" -> "pad.dpad_down"
            "dpleft" -> "pad.dpad_left"
            "dpright" -> "pad.dpad_right"
            "leftx" -> "pad.left_stick_x"
            "lefty" -> "pad.left_stick_y"
            "rightx" -> "pad.right_stick_x"
            "righty" -> "pad.right_stick_y"
            else -> null
        }

    /** All Ma3d control ids this mapping can produce. */
    public fun controlIds(): Set<String> = bindings.keys.mapNotNull { controlIdFor(it) }.toSet()

    /** True when both sticks, triggers and face buttons are mapped. */
    public fun isComplete(): Boolean {
        val ids = controlIds()
        return listOf(
            "pad.south",
            "pad.east",
            "pad.west",
            "pad.north",
            "pad.left_stick_x",
            "pad.left_stick_y",
            "pad.right_stick_x",
            "pad.right_stick_y",
            "pad.left_trigger",
            "pad.right_trigger",
        ).all { it in ids }
    }
}

/**
 * Parser for SDL's gamecontrollerdb.txt format, the community database that
 * makes arbitrary gamepads work on desktop. Lines are
 * `guid,name,a:b0,b:b1,...,platform:Linux,`; comments start with `#`.
 */
public object GamepadMappingDb {
    public fun parse(text: String): List<GamepadMapping> =
        text
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { parseLine(it) }
            .toList()

    public fun parseLine(line: String): GamepadMapping? {
        val parts = line.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 3) return null
        val guid = parts[0]
        val name = parts[1]
        if (guid.length < 8 || name.isEmpty()) return null
        val bindings = LinkedHashMap<String, String>()
        var platform = ""
        for (part in parts.drop(2)) {
            val separator = part.indexOf(':')
            if (separator <= 0) continue
            val key = part.substring(0, separator)
            val value = part.substring(separator + 1)
            if (key == "platform") {
                platform = value
            } else {
                bindings[key] = value
            }
        }
        if (bindings.isEmpty()) return null
        return GamepadMapping(guid, name, platform, bindings)
    }

    /** Finds the mapping for a GUID on a platform, preferring exact platform. */
    public fun find(
        mappings: List<GamepadMapping>,
        guid: String,
        platform: String,
    ): GamepadMapping? {
        val byGuid = mappings.filter { it.guid.equals(guid, ignoreCase = true) }
        return byGuid.firstOrNull { it.platform.equals(platform, ignoreCase = true) }
            ?: byGuid.firstOrNull { it.platform.isEmpty() }
            ?: byGuid.firstOrNull()
    }

    /** Built-in mappings for the most common pads, so they work offline. */
    public fun builtIn(): List<GamepadMapping> =
        parse(
            listOf(
                "030000005e0400008e02000010010000,Xbox 360 Controller,a:b0,b:b1,x:b2,y:b3,back:b6,start:b7," +
                    "leftstick:b9,rightstick:b10,leftshoulder:b4,rightshoulder:b5,dpup:h0.1,dpdown:h0.4," +
                    "dpleft:h0.8,dpright:h0.2,leftx:a0,lefty:a1,rightx:a3,righty:a4,lefttrigger:a2," +
                    "righttrigger:a5,platform:Linux,",
                "030000004c050000c405000011010000,PS4 Controller,a:b0,b:b1,x:b3,y:b2,back:b8,start:b9," +
                    "leftstick:b11,rightstick:b12,leftshoulder:b4,rightshoulder:b5,dpup:h0.1,dpdown:h0.4," +
                    "dpleft:h0.8,dpright:h0.2,leftx:a0,lefty:a1,rightx:a3,righty:a4,lefttrigger:a2," +
                    "righttrigger:a5,platform:Linux,",
                "030000007e0500000920000011010000,Nintendo Switch Pro Controller,a:b1,b:b0,x:b3,y:b2," +
                    "back:b8,start:b9,leftstick:b10,rightstick:b11,leftshoulder:b4,rightshoulder:b5," +
                    "dpup:b11,dpdown:b12,dpleft:b13,dpright:b14,leftx:a0,lefty:a1,rightx:a2,righty:a3," +
                    "lefttrigger:b6,righttrigger:b7,platform:Linux,",
            ).joinToString("\n"),
        )
}

/**
 * Polled gamepad state with hat-switch decoding and button edge detection.
 * The GLFW backend fills raw arrays; this model turns them into the shared
 * control values the action system consumes.
 */
public class GamepadPoller(
    public val mapping: GamepadMapping?,
    public val axisDeadzone: Float = 0.12f,
) {
    private val previousButtons = HashSet<String>()
    private val currentButtons = HashSet<String>()
    private val axisValues = LinkedHashMap<String, Float>()

    /** Hat switch bitmask (SDL: up=1, right=2, down=4, left=8) to dpad ids. */
    public fun decodeHat(hatValue: Int): Set<String> {
        val pressed = HashSet<String>()
        if (hatValue and 1 != 0) pressed += "pad.dpad_up"
        if (hatValue and 2 != 0) pressed += "pad.dpad_right"
        if (hatValue and 4 != 0) pressed += "pad.dpad_down"
        if (hatValue and 8 != 0) pressed += "pad.dpad_left"
        return pressed
    }

    /**
     * Applies one poll: raw button indices down, raw axis values, hat value.
     * Returns control ids that changed state this poll (for UI prompts).
     */
    public fun poll(
        buttonsDown: Set<Int>,
        axes: FloatArray,
        hatValue: Int = 0,
    ): Set<String> {
        val map = mapping ?: return emptySet()
        previousButtons.clear()
        previousButtons.addAll(currentButtons)
        currentButtons.clear()
        axisValues.clear()
        for ((sdlControl, raw) in map.bindings) {
            val controlId = map.controlIdFor(sdlControl) ?: continue
            when {
                raw.startsWith("b") -> {
                    val index = raw.drop(1).toIntOrNull() ?: continue
                    if (index in buttonsDown) currentButtons += controlId
                }
                raw.startsWith("a") -> {
                    val index = raw.drop(1).toIntOrNull() ?: continue
                    if (index in axes.indices) {
                        var value = axes[index].coerceIn(-1f, 1f)
                        val isTrigger = controlId.contains("trigger")
                        value =
                            if (isTrigger) {
                                // Triggers rest at -1 on many pads; normalize to [0,1].
                                ((value + 1f) / 2f).coerceIn(0f, 1f)
                            } else if (abs(value) < axisDeadzone) {
                                0f
                            } else {
                                value
                            }
                        axisValues[controlId] = value
                    }
                }
                raw.startsWith("h") -> {
                    currentButtons += decodeHat(hatValue)
                }
            }
        }
        val changed = HashSet<String>()
        changed += currentButtons - previousButtons
        changed += previousButtons - currentButtons
        return changed
    }

    public fun isDown(controlId: String): Boolean = controlId in currentButtons

    public fun justPressed(controlId: String): Boolean = controlId in currentButtons && controlId !in previousButtons

    public fun justReleased(controlId: String): Boolean = controlId !in currentButtons && controlId in previousButtons

    public fun axis(controlId: String): Float = axisValues[controlId] ?: 0f

    /** All current values keyed by control id, for the action evaluator. */
    public fun snapshot(): Map<String, Float> {
        val values = LinkedHashMap<String, Float>()
        for (button in currentButtons) values[button] = 1f
        values.putAll(axisValues)
        return values
    }
}

/** Clipboard content kinds the engine exchanges with the OS. */
public enum class ClipboardKind {
    TEXT,
    FILE_LIST,
    IMAGE_PNG,
    MA3D_SCENE_FRAGMENT,
}

/** One clipboard payload with its kind and origin, for paste validation. */
public data class ClipboardPayload(
    public val kind: ClipboardKind,
    public val text: String? = null,
    public val files: List<String> = emptyList(),
    public val byteSize: Int = 0,
) {
    public fun isPasteableIntoTextField(): Boolean = kind == ClipboardKind.TEXT && !text.isNullOrEmpty()

    /** Files that still exist on disk (clipboards outlive deletions). */
    public fun existingFiles(): List<File> = files.map { File(it) }.filter { it.exists() }
}

/**
 * System clipboard access, headless-safe: in CI or a headless server every
 * call returns null/false instead of throwing HeadlessException.
 */
public object SystemClipboard {
    public val isAvailable: Boolean
        get() =
            try {
                !java.awt.GraphicsEnvironment.isHeadless()
            } catch (e: Exception) {
                false
            }

    public fun readText(): String? {
        if (!isAvailable) return null
        return try {
            val clipboard =
                java.awt.Toolkit
                    .getDefaultToolkit()
                    .systemClipboard
            val data = clipboard.getData(java.awt.datatransfer.DataFlavor.stringFlavor)
            data as? String
        } catch (e: Exception) {
            null
        }
    }

    public fun writeText(text: String): Boolean {
        if (!isAvailable) return false
        return try {
            val clipboard =
                java.awt.Toolkit
                    .getDefaultToolkit()
                    .systemClipboard
            clipboard.setContents(java.awt.datatransfer.StringSelection(text), null)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Classifies clipboard text for paste routing (paths, scene JSON, plain). */
    public fun classify(text: String): ClipboardPayload {
        val trimmed = text.trim()
        return when {
            trimmed.startsWith("{") && trimmed.contains("\"ma3d\"") ->
                ClipboardPayload(ClipboardKind.MA3D_SCENE_FRAGMENT, text = text, byteSize = text.length)
            trimmed.lineSequence().all { it.startsWith("/") || it.matches(Regex("^[A-Za-z]:\\\\.*")) } &&
                trimmed.isNotEmpty() ->
                ClipboardPayload(
                    ClipboardKind.FILE_LIST,
                    files = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() },
                )
            else -> ClipboardPayload(ClipboardKind.TEXT, text = text, byteSize = text.length)
        }
    }
}

/** File-dialog filter, e.g. "Ma3d Scene (*.ma3d, *.json)". */
public data class FileDialogFilter(
    public val description: String,
    public val extensions: List<String>,
) {
    public fun accepts(fileName: String): Boolean {
        if (extensions.isEmpty()) return true
        val lower = fileName.lowercase()
        return extensions.any { ext ->
            val normalized = ext.removePrefix("*.").removePrefix(".").lowercase()
            lower.endsWith(".$normalized")
        }
    }

    public fun label(): String =
        if (extensions.isEmpty()) {
            description
        } else {
            "$description (${extensions.joinToString(", ") { "*." + it.removePrefix("*.").removePrefix(".") }})"
        }

    public companion object {
        public val SCENE: FileDialogFilter =
            FileDialogFilter("Ma3d Scene", listOf("ma3d", "json"))
        public val ROTLANG: FileDialogFilter =
            FileDialogFilter("Rotlang Source", listOf("rot"))
        public val IMAGE: FileDialogFilter =
            FileDialogFilter("Image", listOf("png", "jpg", "jpeg", "webp"))
        public val AUDIO: FileDialogFilter =
            FileDialogFilter("Audio", listOf("wav", "ogg", "mp3", "flac"))
        public val ALL_FILES: FileDialogFilter = FileDialogFilter("All Files", emptyList())
    }
}

/** A file-dialog request and its validation rules (model; UI is platform). */
public data class FileDialogRequest(
    public val title: String,
    public val filters: List<FileDialogFilter> = listOf(FileDialogFilter.ALL_FILES),
    public val allowMultiple: Boolean = false,
    public val initialDirectory: String? = null,
    public val defaultExtension: String? = null,
) {
    /** Adds the default extension when the user typed none (save dialogs). */
    public fun normalizeSaveName(fileName: String): String {
        val ext = defaultExtension ?: return fileName
        val normalized = ext.removePrefix(".")
        return if (fileName.contains('.')) fileName else "$fileName.$normalized"
    }

    /** Filters a directory listing to what the dialog would show. */
    public fun visibleFiles(fileNames: List<String>): List<String> = fileNames.filter { name -> filters.any { it.accepts(name) } }.sorted()
}

/** Audio output device as javax.sound reports it. */
public data class AudioDeviceModel(
    public val name: String,
    public val isDefault: Boolean = false,
    public val maxChannels: Int = 2,
    public val sampleRates: List<Int> = listOf(44_100, 48_000),
) {
    public fun supportsRate(rateHz: Int): Boolean = rateHz in sampleRates

    public fun bestRate(preferred: List<Int> = listOf(48_000, 44_100, 96_000)): Int =
        preferred.firstOrNull { it in sampleRates } ?: sampleRates.firstOrNull() ?: 48_000
}

/** Audio device enumeration, safe on machines without audio hardware. */
public object AudioDevices {
    public fun list(): List<AudioDeviceModel> =
        try {
            javax.sound.sampled.AudioSystem.getMixerInfo().map { info ->
                AudioDeviceModel(name = info.name)
            }
        } catch (e: Exception) {
            emptyList()
        }

    /** Picks the default device, or the first, or a synthetic fallback. */
    public fun choose(devices: List<AudioDeviceModel>): AudioDeviceModel =
        devices.firstOrNull { it.isDefault }
            ?: devices.firstOrNull()
            ?: AudioDeviceModel(name = "Default Output", isDefault = true)
}

/** Power source and battery state for quality scaling on laptops. */
public data class PowerState(
    public val onBattery: Boolean,
    public val batteryPercent: Int? = null,
    public val isCharging: Boolean = false,
    public val estimatedMinutesRemaining: Int? = null,
) {
    /** Suggested frame-rate cap to save battery; null means uncapped. */
    public fun suggestedFpsCap(): Int? =
        when {
            !onBattery -> null
            batteryPercent != null && batteryPercent <= 20 -> 30
            batteryPercent != null && batteryPercent <= 50 -> 60
            else -> null
        }

    public fun shouldReduceQuality(): Boolean = onBattery && batteryPercent != null && batteryPercent <= 30 && !isCharging
}

/** Parses Linux /sys/class/power_supply style values (testable model). */
public object PowerStateParser {
    public fun parse(
        status: String?,
        capacityPercent: String?,
        energyNowMicroWattHours: String? = null,
        powerNowMicroWatts: String? = null,
    ): PowerState {
        val charging = status.equals("Charging", ignoreCase = true)
        val discharging = status.equals("Discharging", ignoreCase = true)
        val percent = capacityPercent?.trim()?.toIntOrNull()?.coerceIn(0, 100)
        val minutes =
            if (discharging) {
                val energy = energyNowMicroWattHours?.trim()?.toLongOrNull()
                val power = powerNowMicroWatts?.trim()?.toLongOrNull()
                if (energy != null && power != null && power > 0L) {
                    (energy * 60L / power).toInt()
                } else {
                    null
                }
            } else {
                null
            }
        return PowerState(
            onBattery = discharging,
            batteryPercent = percent,
            isCharging = charging,
            estimatedMinutesRemaining = minutes,
        )
    }
}

/** DPI scaling: logical (dp) <-> physical pixels per monitor. */
public data class DpiScale(
    public val scaleFactor: Float,
) {
    init {
        require(scaleFactor > 0f) { "scale factor must be positive" }
    }

    public val dpi: Float get() = 96f * scaleFactor

    public fun toPixels(dp: Float): Int = (dp * scaleFactor).toInt()

    public fun toDp(pixels: Int): Float = pixels / scaleFactor

    /** UI scale snapped to common steps so text stays crisp. */
    public fun snappedUiScale(): Float =
        when {
            scaleFactor < 1.125f -> 1f
            scaleFactor < 1.375f -> 1.25f
            scaleFactor < 1.75f -> 1.5f
            scaleFactor < 2.25f -> 2f
            else -> scaleFactor
        }

    public companion object {
        public fun fromDpi(dpi: Float): DpiScale = DpiScale(dpi / 96f)

        /** AWT's per-monitor scale, headless-safe (1.0 without a display). */
        public fun systemDefault(): DpiScale =
            try {
                if (java.awt.GraphicsEnvironment.isHeadless()) {
                    DpiScale(1f)
                } else {
                    val transform =
                        java.awt.GraphicsEnvironment
                            .getLocalGraphicsEnvironment()
                            .defaultScreenDevice.defaultConfiguration.defaultTransform
                    DpiScale(transform.scaleX.toFloat().coerceAtLeast(0.5f))
                }
            } catch (e: Exception) {
                DpiScale(1f)
            }
    }
}

/** Persisted window placement, restored on next launch. */
public data class WindowPlacementState(
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
    public val maximized: Boolean = false,
    public val monitorId: String = "",
) {
    /** One-line encoding for settings files: `x,y,w,h,max,monitor`. */
    public fun encode(): String = "$x,$y,$width,$height,${if (maximized) 1 else 0},$monitorId"

    /**
     * True when the placement is visible on some monitor; a window restored
     * onto a disconnected monitor must be recentered, not lost off-screen.
     */
    public fun isVisibleOn(monitors: List<MonitorModel>): Boolean =
        monitors.any { monitor ->
            val overlapX =
                minOf(x + width, monitor.xOffsetPixels + monitor.widthPixels) - maxOf(x, monitor.xOffsetPixels)
            val overlapY =
                minOf(y + height, monitor.yOffsetPixels + monitor.heightPixels) - maxOf(y, monitor.yOffsetPixels)
            overlapX >= 80 && overlapY >= 40
        }

    public companion object {
        public fun decode(text: String): WindowPlacementState? {
            val parts = text.trim().split(',')
            if (parts.size < 5) return null
            val numbers = parts.take(4).map { it.toIntOrNull() ?: return null }
            if (numbers[2] <= 0 || numbers[3] <= 0) return null
            return WindowPlacementState(
                x = numbers[0],
                y = numbers[1],
                width = numbers[2],
                height = numbers[3],
                maximized = parts[4] == "1",
                monitorId = parts.getOrNull(5) ?: "",
            )
        }

        /** Centered default placement on the primary monitor. */
        public fun centered(
            monitor: MonitorModel,
            width: Int = 1280,
            height: Int = 720,
        ): WindowPlacementState =
            WindowPlacementState(
                x = monitor.xOffsetPixels + (monitor.widthPixels - width) / 2,
                y = monitor.yOffsetPixels + (monitor.heightPixels - height) / 2,
                width = width,
                height = height,
                monitorId = monitor.id,
            )
    }
}

/** Recent-files list for Studio, deduplicated and pruned of missing files. */
public class RecentFiles(
    public val capacity: Int = 12,
) {
    private val entries = ArrayDeque<String>()

    public fun add(path: String) {
        entries.remove(path)
        entries.addFirst(path)
        while (entries.size > capacity) entries.removeLast()
    }

    public fun list(): List<String> = entries.toList()

    /** Drops entries whose files no longer exist; returns how many dropped. */
    public fun pruneMissing(exists: (String) -> Boolean = { File(it).exists() }): Int {
        val before = entries.size
        entries.removeAll { !exists(it) }
        return before - entries.size
    }

    public fun encode(): String = entries.joinToString("\n")

    public companion object {
        public fun decode(
            text: String,
            capacity: Int = 12,
        ): RecentFiles {
            val recent = RecentFiles(capacity)
            text
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .reversed()
                .forEach { recent.add(it) }
            return recent
        }
    }
}

/** Drag-and-drop payload classification for Studio's viewport. */
public object DragDropClassifier {
    public enum class DropKind {
        SCENE,
        ROTLANG_SOURCE,
        IMAGE_TEXTURE,
        AUDIO,
        MODEL,
        UNKNOWN,
    }

    public fun classify(fileName: String): DropKind {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".ma3d") || lower.endsWith(".json") -> DropKind.SCENE
            lower.endsWith(".rot") -> DropKind.ROTLANG_SOURCE
            lower.endsWith(".png") ||
                lower.endsWith(".jpg") ||
                lower.endsWith(".jpeg") ||
                lower.endsWith(".webp") -> DropKind.IMAGE_TEXTURE
            lower.endsWith(".wav") ||
                lower.endsWith(".ogg") ||
                lower.endsWith(".mp3") ||
                lower.endsWith(".flac") -> DropKind.AUDIO
            lower.endsWith(".gltf") ||
                lower.endsWith(".glb") ||
                lower.endsWith(".obj") ||
                lower.endsWith(".fbx") -> DropKind.MODEL
            else -> DropKind.UNKNOWN
        }
    }

    /** Groups dropped files by kind, dropping unknowns. */
    public fun group(fileNames: List<String>): Map<DropKind, List<String>> =
        fileNames.groupBy { classify(it) }.filterKeys { it != DropKind.UNKNOWN }
}
