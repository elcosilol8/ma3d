package dev.ma3d.platformandroid

import dev.ma3d.kmp.AndroidApiCapabilities
import dev.ma3d.kmp.SaveSlotPolicy

/*
 * Android platform services model: display modes, frame pacing, scoped
 * storage, permissions flow, foldables and lifecycle save/restore.
 *
 * Pure Kotlin model (no SDK in the build VM); android-app wires the real
 * GameActivity/Choreographer/WindowManager calls to these decisions on
 * device. Zero telemetry applies here too: nothing in this file reports
 * anything anywhere; logs stay on the device unless the user exports them.
 */

/** One display mode as Display.Mode reports it. */
public data class DisplayModeModel(
    public val modeId: Int,
    public val widthPixels: Int,
    public val heightPixels: Int,
    public val refreshRateHz: Float,
) {
    init {
        require(widthPixels > 0 && heightPixels > 0) { "display mode size must be positive" }
        require(refreshRateHz > 0f) { "refresh rate must be positive" }
    }

    public val megapixels: Float get() = widthPixels.toFloat() * heightPixels / 1_000_000f
}

public enum class RefreshRatePreference {
    /** Highest refresh the panel offers (competitive / flagship default). */
    MAXIMUM,

    /** 60 Hz cap: battery and thermals win. */
    BATTERY_SAVER,

    /** Match the game's fixed simulation rate multiple (60 sim -> 60/120). */
    MATCH_SIMULATION,
}

public object DisplayModeSelection {
    /**
     * Chooses the mode to request via preferredDisplayModeId. Resolution is
     * never traded away silently: among modes at the native (largest)
     * resolution, refresh preference decides. Returns null when the device
     * offers a single mode (nothing to request).
     */
    public fun choose(
        modes: List<DisplayModeModel>,
        preference: RefreshRatePreference,
        simulationHz: Int = 60,
    ): DisplayModeModel? {
        if (modes.size <= 1) return null
        val maxPixels = modes.maxOf { it.widthPixels.toLong() * it.heightPixels }
        val native = modes.filter { it.widthPixels.toLong() * it.heightPixels == maxPixels }
        return when (preference) {
            RefreshRatePreference.MAXIMUM -> native.maxByOrNull { it.refreshRateHz }
            RefreshRatePreference.BATTERY_SAVER ->
                native.filter { it.refreshRateHz <= 61f }.maxByOrNull { it.refreshRateHz }
                    ?: native.minByOrNull { it.refreshRateHz }
            RefreshRatePreference.MATCH_SIMULATION -> {
                val multiples =
                    native.filter { mode ->
                        val ratio = mode.refreshRateHz / simulationHz
                        ratio >= 1f && kotlin.math.abs(ratio - kotlin.math.round(ratio)) < 0.05f
                    }
                multiples.maxByOrNull { it.refreshRateHz } ?: native.maxByOrNull { it.refreshRateHz }
            }
        }
    }

    /** Frame interval for a refresh rate, nanoseconds. */
    public fun frameIntervalNanos(refreshRateHz: Float): Long = (1_000_000_000f / refreshRateHz).toLong()
}

/** Classification of one presented frame against its vsync deadline. */
public enum class FramePacingVerdict {
    ON_TIME,
    LATE_ONE_VSYNC,
    JANK,
    SEVERE_JANK,
}

/**
 * Frame pacing model over Choreographer timestamps. The renderer gets a
 * deadline (next vsync minus a safety margin); frames that miss it are
 * classified so adaptive quality and the profiler can react with data
 * instead of vibes. All local: pacing stats never leave the device.
 */
public class FramePacingModel(
    public val refreshRateHz: Float = 60f,
    public val safetyMarginNanos: Long = 1_500_000L,
) {
    private var lastVsyncNanos: Long = -1L
    private var frames: Long = 0
    private var jankFrames: Long = 0
    private var severeFrames: Long = 0
    private var worstFrameNanos: Long = 0

    public val frameIntervalNanos: Long get() = DisplayModeSelection.frameIntervalNanos(refreshRateHz)

    /** Deadline by which CPU+GPU work must be submitted for the next vsync. */
    public fun submissionDeadlineNanos(vsyncNanos: Long): Long = vsyncNanos + frameIntervalNanos - safetyMarginNanos

    /**
     * Records a presented frame. [vsyncNanos] is the Choreographer frame
     * time, [presentedNanos] when the frame actually reached the display.
     */
    public fun recordFrame(
        vsyncNanos: Long,
        presentedNanos: Long,
    ): FramePacingVerdict {
        frames++
        val frameTime = if (lastVsyncNanos >= 0) vsyncNanos - lastVsyncNanos else frameIntervalNanos
        lastVsyncNanos = vsyncNanos
        if (frameTime > worstFrameNanos) worstFrameNanos = frameTime
        val intervalsLate = (presentedNanos - vsyncNanos).toDouble() / frameIntervalNanos
        val verdict =
            when {
                intervalsLate <= 1.0 -> FramePacingVerdict.ON_TIME
                intervalsLate <= 2.0 -> FramePacingVerdict.LATE_ONE_VSYNC
                intervalsLate <= 4.0 -> FramePacingVerdict.JANK
                else -> FramePacingVerdict.SEVERE_JANK
            }
        if (verdict == FramePacingVerdict.JANK) jankFrames++
        if (verdict == FramePacingVerdict.SEVERE_JANK) severeFrames++
        return verdict
    }

    public val totalFrames: Long get() = frames
    public val jankPercent: Double get() = if (frames == 0L) 0.0 else (jankFrames + severeFrames) * 100.0 / frames
    public val worstFrameMillis: Double get() = worstFrameNanos / 1_000_000.0

    /** True when pacing says adaptive quality should step down a tier. */
    public fun shouldReduceQuality(): Boolean = frames >= 120 && jankPercent > 5.0

    public fun reset() {
        lastVsyncNanos = -1L
        frames = 0
        jankFrames = 0
        severeFrames = 0
        worstFrameNanos = 0
    }
}

/** Where a file lives under Android scoped storage. */
public enum class StorageArea {
    /** App-private internal storage: saves, settings. Survives until uninstall. */
    INTERNAL_PRIVATE,

    /** App-private external storage: large cooked assets, user-visible via file manager. */
    EXTERNAL_PRIVATE,

    /** Cache: shader cache, thumbnails. System may delete at any time. */
    CACHE,

    /** User-picked document (SAF): project import/export, save backup. */
    USER_DOCUMENT,
}

public data class StorageLayout(
    public val packageName: String,
    public val apiLevel: Int,
) {
    init {
        require(packageName.isNotBlank()) { "package name must not be blank" }
    }

    /** Relative path template per area; the runtime substitutes real roots. */
    public fun relativePath(
        area: StorageArea,
        fileName: String,
    ): String {
        require(fileName.isNotBlank() && !fileName.contains('/') && !fileName.contains("..")) {
            "file name must be a plain name, was '$fileName'"
        }
        return when (area) {
            StorageArea.INTERNAL_PRIVATE -> "files/$fileName"
            StorageArea.EXTERNAL_PRIVATE -> "Android/data/$packageName/files/$fileName"
            StorageArea.CACHE -> "cache/$fileName"
            StorageArea.USER_DOCUMENT -> "document/$fileName"
        }
    }

    /** Scoped storage is enforced from API 30; broad storage permission is never requested. */
    public val scopedStorageEnforced: Boolean
        get() = AndroidApiCapabilities.forApiLevel(apiLevel).scopedStorageEnforced

    public fun areaForSaveSlots(): StorageArea = StorageArea.INTERNAL_PRIVATE

    public fun areaForShaderCache(): StorageArea = StorageArea.CACHE

    public fun areaForCookedAssets(): StorageArea = StorageArea.EXTERNAL_PRIVATE
}

/** Ordered steps of the atomic save protocol; a crash between steps never corrupts the slot. */
public enum class AtomicSaveStep {
    WRITE_TEMP,
    FSYNC_TEMP,
    RENAME_OVER_SLOT,
    FSYNC_DIRECTORY,
    DELETE_STALE_TEMP,
}

public object AtomicSaveProtocol {
    public fun steps(policy: SaveSlotPolicy): List<AtomicSaveStep> =
        if (policy.atomicWrites) {
            listOf(
                AtomicSaveStep.WRITE_TEMP,
                AtomicSaveStep.FSYNC_TEMP,
                AtomicSaveStep.RENAME_OVER_SLOT,
                AtomicSaveStep.FSYNC_DIRECTORY,
            )
        } else {
            listOf(AtomicSaveStep.WRITE_TEMP)
        }

    /**
     * Recovery decision on startup: a leftover temp file means a crash
     * mid-save; the slot file is authoritative and the temp is deleted.
     * A temp with no slot means the first save crashed; it is discarded too
     * (never half a save presented as real).
     */
    public fun recoveryAction(
        slotExists: Boolean,
        tempExists: Boolean,
    ): String =
        when {
            tempExists && slotExists -> "delete-temp-keep-slot"
            tempExists && !slotExists -> "delete-temp-no-save"
            else -> "none"
        }

    /** Validates a save payload size against policy before writing. */
    public fun fitsPolicy(
        policy: SaveSlotPolicy,
        payloadBytes: Long,
    ): Boolean = payloadBytes in 1..(policy.maxSlotMegabytes.toLong() * 1024L * 1024L)
}

/** Runtime permissions Ma3d may ask for, with the API level that introduced them. */
public enum class AndroidPermission(
    public val permissionName: String,
    public val introducedApi: Int,
    public val rationaleKey: String,
) {
    POST_NOTIFICATIONS("android.permission.POST_NOTIFICATIONS", 33, "permission.notifications.rationale"),
    BLUETOOTH_CONNECT("android.permission.BLUETOOTH_CONNECT", 31, "permission.bluetooth.rationale"),
    VIBRATE("android.permission.VIBRATE", 1, "permission.vibrate.rationale"),
    RECORD_AUDIO("android.permission.RECORD_AUDIO", 1, "permission.microphone.rationale"),
    ;

    /** Normal (install-time) permissions never show a runtime dialog. */
    public val isRuntimePermission: Boolean get() = this != VIBRATE

    public fun neededAtApi(apiLevel: Int): Boolean = isRuntimePermission && apiLevel >= introducedApi
}

/**
 * Permission request flow: ask in context, explain first when Android says
 * rationale should show, never nag after permanent denial — link to
 * settings instead. Microphone is only for voice chat, off by default.
 */
public class PermissionFlow(
    private val model: PermissionModel = PermissionModel(),
) {
    public enum class NextStep {
        ALREADY_GRANTED,
        NOT_NEEDED_AT_THIS_API,
        SHOW_RATIONALE_THEN_ASK,
        ASK_DIRECTLY,
        OPEN_SETTINGS,
    }

    public fun record(
        permission: AndroidPermission,
        state: PermissionState,
    ) {
        model.record(permission.permissionName, state)
    }

    public fun nextStep(
        permission: AndroidPermission,
        apiLevel: Int,
        shouldShowRationale: Boolean,
    ): NextStep {
        if (!permission.neededAtApi(apiLevel)) return NextStep.NOT_NEEDED_AT_THIS_API
        return when (model.stateOf(permission.permissionName)) {
            PermissionState.GRANTED -> NextStep.ALREADY_GRANTED
            PermissionState.DENIED_PERMANENTLY -> NextStep.OPEN_SETTINGS
            PermissionState.DENIED -> if (shouldShowRationale) NextStep.SHOW_RATIONALE_THEN_ASK else NextStep.ASK_DIRECTLY
            PermissionState.UNKNOWN -> NextStep.ASK_DIRECTLY
        }
    }

    /** Features that must degrade gracefully without the permission. */
    public fun degradedFeature(permission: AndroidPermission): String =
        when (permission) {
            AndroidPermission.POST_NOTIFICATIONS -> "no download-finished notifications"
            AndroidPermission.BLUETOOTH_CONNECT -> "bluetooth gamepads need system pairing UI"
            AndroidPermission.VIBRATE -> "haptics disabled"
            AndroidPermission.RECORD_AUDIO -> "voice chat disabled"
        }
}

/** Foldable posture, from WindowManager folding-feature state. */
public enum class FoldPosture {
    FLAT,
    HALF_OPENED_TABLETOP,
    HALF_OPENED_BOOK,
    CLOSED,
}

public data class FoldableLayout(
    public val posture: FoldPosture,
    public val hingeWidthDp: Float = 0f,
    public val isSeparating: Boolean = false,
) {
    /** Game viewport fraction: tabletop mode puts the game on the top half. */
    public fun gameViewportFraction(): Float =
        when (posture) {
            FoldPosture.HALF_OPENED_TABLETOP -> 0.5f
            else -> 1f
        }

    /** Touch controls move to the bottom half in tabletop posture. */
    public fun controlsOnLowerHalf(): Boolean = posture == FoldPosture.HALF_OPENED_TABLETOP

    /** Avoid placing HUD under the hinge when it separates the display. */
    public fun hudAvoidsHinge(): Boolean = isSeparating && hingeWidthDp > 0f
}

/**
 * Lifecycle save/restore model: what goes into the instance-state bundle
 * (small, must survive process death) vs the save slot (the real game
 * state) vs nothing (recomputed). Rotation and multi-window must never
 * restart gameplay.
 */
public object LifecycleStatePolicy {
    /** Keys allowed in the instance-state bundle; kept tiny by design. */
    public val bundleKeys: List<String> =
        listOf("scene-id", "camera-yaw", "camera-pitch", "menu-open", "input-context")

    /** Bundle budget: Android kills transactions around 1 MB; Ma3d stays far below. */
    public const val MAX_BUNDLE_BYTES: Int = 64 * 1024

    public fun validateBundle(entries: Map<String, String>): List<String> {
        val problems = mutableListOf<String>()
        for (key in entries.keys) {
            if (key !in bundleKeys) problems.add("unexpected bundle key '$key'")
        }
        val size = entries.entries.sumOf { it.key.length + it.value.length }
        if (size > MAX_BUNDLE_BYTES) problems.add("bundle too large: $size bytes")
        return problems
    }

    /** On pause: autosave gameplay, release input, keep rendering stopped. */
    public fun onPauseActions(): List<String> = listOf("autosave", "release-input", "stop-frame-loop", "persist-bindings")

    /** On resume: reacquire surface, reset clocks so dt does not explode. */
    public fun onResumeActions(): List<String> = listOf("await-surface", "reset-frame-clock", "restore-input-context")

    /** Config changes handled without activity recreation (manifest configChanges). */
    public val handledConfigChanges: List<String> =
        listOf("orientation", "screenSize", "keyboardHidden", "density", "uiMode", "fontScale")
}

/** Orientation policy per game type; Studio follows the device, games lock landscape by default. */
public enum class OrientationPolicy {
    LANDSCAPE_LOCKED,
    PORTRAIT_LOCKED,
    SENSOR,
    SENSOR_LANDSCAPE,
}

public object OrientationSelection {
    public fun forGame(
        isPortraitGame: Boolean,
        allowRotation: Boolean,
    ): OrientationPolicy =
        when {
            isPortraitGame && allowRotation -> OrientationPolicy.SENSOR
            isPortraitGame -> OrientationPolicy.PORTRAIT_LOCKED
            allowRotation -> OrientationPolicy.SENSOR_LANDSCAPE
            else -> OrientationPolicy.LANDSCAPE_LOCKED
        }

    /** Studio on Android is a tool: follow the device, foldables included. */
    public fun forStudio(): OrientationPolicy = OrientationPolicy.SENSOR
}

/**
 * Thermal/battery guardrails beyond adaptive quality: when to warn the
 * player, cap refresh rate, or suggest a break. Advisory only — the game
 * never exits on its own for thermals below SHUTDOWN.
 */
public object ThermalGuardrails {
    public fun advice(
        battery: BatteryState,
        locale: String = "en",
    ): String? =
        when {
            battery.thermalState >= ThermalState.EMERGENCY ->
                if (locale == "es") "El dispositivo está muy caliente; guardando partida." else "Device is very hot; saving game."
            battery.thermalState >= ThermalState.SEVERE ->
                if (locale == "es") "Rendimiento reducido por temperatura." else "Performance reduced due to temperature."
            battery.levelPercent < 10 && !battery.charging ->
                if (locale == "es") "Batería baja; se recomienda guardar." else "Low battery; saving recommended."
            else -> null
        }

    public fun shouldAutosave(battery: BatteryState): Boolean =
        battery.thermalState >= ThermalState.EMERGENCY ||
            (battery.levelPercent < 5 && !battery.charging)

    public fun refreshCapHz(battery: BatteryState): Int =
        when {
            battery.thermalState >= ThermalState.SEVERE -> 30
            battery.powerSaveMode -> 60
            else -> Int.MAX_VALUE
        }
}
