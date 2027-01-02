package dev.ma3d.android

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Pure coordination logic between GameActivity callbacks and the engine:
// lifecycle/focus/surface directives, input-device hotplug bookkeeping,
// TalkBack announcement throttling and frame pacing decisions. MainActivity
// feeds real Android callbacks in; unit tests drive the same code on the
// JVM and instrumented tests verify the wiring on the CI emulator.
// No telemetry: counters exist for tests and diagnostics only.

/** Lifecycle phases the coordinator tracks, mirroring the activity. */
public enum class CoordinatorPhase { INITIAL, CREATED, STARTED, RESUMED, PAUSED, STOPPED, DESTROYED }

/** Trim-memory severity mapped from ComponentCallbacks2 levels. */
public enum class TrimSeverity { NONE, MODERATE, CRITICAL }

/** Decisions the activity applies after each callback. */
public data class CoordinatorDirective(
    public val runFrameLoop: Boolean,
    public val acceptInput: Boolean,
    public val clearHeldInput: Boolean,
    public val saveState: Boolean,
    public val shedCaches: Boolean,
    public val refreshAccessibilityTree: Boolean,
)

/**
 * Folds activity callbacks into directives. The frame loop runs only
 * while resumed with a live surface; held input clears on pause and on
 * focus loss (stuck-key guard); state saves on pause/stop and critical
 * trim; the accessibility tree refreshes on resume, config change and
 * surface resize. Events after destroy are counted and ignored.
 */
public class LifecycleCoordinator {
    public var phase: CoordinatorPhase = CoordinatorPhase.INITIAL
        private set
    public var hasWindowFocus: Boolean = false
        private set
    public var surfaceAlive: Boolean = false
        private set
    public var surfaceWidthPx: Int = 0
        private set
    public var surfaceHeightPx: Int = 0
        private set
    public var configChanges: Int = 0
        private set
    public var ignoredAfterDestroy: Int = 0
        private set
    public var pauseCount: Int = 0
        private set
    public var resumeCount: Int = 0
        private set

    private var clearHeld: Boolean = false
    private var save: Boolean = false
    private var shed: Boolean = false
    private var refreshTree: Boolean = false

    private fun begin(): Boolean {
        clearHeld = false
        save = false
        shed = false
        refreshTree = false
        if (phase == CoordinatorPhase.DESTROYED) {
            ignoredAfterDestroy++
            return false
        }
        return true
    }

    private fun directive(): CoordinatorDirective =
        CoordinatorDirective(
            runFrameLoop = phase == CoordinatorPhase.RESUMED && surfaceAlive,
            acceptInput = phase == CoordinatorPhase.RESUMED && hasWindowFocus,
            clearHeldInput = clearHeld,
            saveState = save,
            shedCaches = shed,
            refreshAccessibilityTree = refreshTree,
        )

    public fun onCreate(restoredState: Boolean): CoordinatorDirective {
        if (!begin()) return directive()
        phase = CoordinatorPhase.CREATED
        refreshTree = true
        if (restoredState) refreshTree = true
        return directive()
    }

    public fun onStart(): CoordinatorDirective {
        if (!begin()) return directive()
        phase = CoordinatorPhase.STARTED
        return directive()
    }

    public fun onResume(): CoordinatorDirective {
        if (!begin()) return directive()
        phase = CoordinatorPhase.RESUMED
        resumeCount++
        refreshTree = true
        return directive()
    }

    public fun onPause(): CoordinatorDirective {
        if (!begin()) return directive()
        phase = CoordinatorPhase.PAUSED
        pauseCount++
        clearHeld = true
        save = true
        return directive()
    }

    public fun onStop(): CoordinatorDirective {
        if (!begin()) return directive()
        phase = CoordinatorPhase.STOPPED
        clearHeld = true
        save = true
        return directive()
    }

    public fun onDestroy(): CoordinatorDirective {
        clearHeld = true
        save = false
        shed = true
        refreshTree = false
        phase = CoordinatorPhase.DESTROYED
        surfaceAlive = false
        hasWindowFocus = false
        return directive()
    }

    public fun onWindowFocusChanged(hasFocus: Boolean): CoordinatorDirective {
        if (!begin()) return directive()
        hasWindowFocus = hasFocus
        if (!hasFocus) {
            clearHeld = true
            if (phase == CoordinatorPhase.RESUMED) save = true
        }
        return directive()
    }

    public fun onSurfaceCreated(
        widthPx: Int,
        heightPx: Int,
    ): CoordinatorDirective {
        if (!begin()) return directive()
        surfaceAlive = true
        surfaceWidthPx = max(0, widthPx)
        surfaceHeightPx = max(0, heightPx)
        refreshTree = true
        return directive()
    }

    public fun onSurfaceChanged(
        widthPx: Int,
        heightPx: Int,
    ): CoordinatorDirective {
        if (!begin()) return directive()
        val resized = widthPx != surfaceWidthPx || heightPx != surfaceHeightPx
        surfaceWidthPx = max(0, widthPx)
        surfaceHeightPx = max(0, heightPx)
        if (resized) refreshTree = true
        return directive()
    }

    public fun onSurfaceDestroyed(): CoordinatorDirective {
        if (!begin()) return directive()
        surfaceAlive = false
        return directive()
    }

    public fun onConfigurationChanged(): CoordinatorDirective {
        if (!begin()) return directive()
        configChanges++
        refreshTree = true
        return directive()
    }

    public fun onTrimMemory(severity: TrimSeverity): CoordinatorDirective {
        if (!begin()) return directive()
        when (severity) {
            TrimSeverity.NONE -> Unit
            TrimSeverity.MODERATE -> shed = true
            TrimSeverity.CRITICAL -> {
                shed = true
                save = true
                clearHeld = true
            }
        }
        return directive()
    }

    /** Maps a ComponentCallbacks2 trim level to [TrimSeverity]. */
    public fun severityForTrimLevel(level: Int): TrimSeverity =
        when {
            level >= TRIM_RUNNING_CRITICAL -> TrimSeverity.CRITICAL
            level >= TRIM_RUNNING_MODERATE -> TrimSeverity.MODERATE
            else -> TrimSeverity.NONE
        }

    public val isInteractive: Boolean
        get() = phase == CoordinatorPhase.RESUMED && hasWindowFocus

    public companion object {
        // ComponentCallbacks2 constants, duplicated so this file stays
        // free of Android imports and unit-testable on the JVM.
        public const val TRIM_RUNNING_MODERATE: Int = 5
        public const val TRIM_RUNNING_LOW: Int = 10
        public const val TRIM_RUNNING_CRITICAL: Int = 15
        public const val TRIM_UI_HIDDEN: Int = 20
        public const val TRIM_BACKGROUND: Int = 40
        public const val TRIM_MODERATE: Int = 60
        public const val TRIM_COMPLETE: Int = 80
    }
}

/** Kinds of input device the game distinguishes for glyphs and defaults. */
public enum class InputDeviceKindModel { GAMEPAD, KEYBOARD, MOUSE, TOUCHSCREEN, STYLUS, UNKNOWN }

/** One connected input device as reported by InputManager. */
public data class InputDeviceModel(
    public val deviceId: Int,
    public val name: String,
    public val kind: InputDeviceKindModel,
    public val vendorId: Int = 0,
    public val productId: Int = 0,
)

/**
 * Input-device hotplug registry: tracks connected devices, elects the
 * primary gamepad (first connected wins, promotion on removal) and
 * reports whether touch controls should show (no gamepad connected).
 */
public class InputDeviceRegistryModel {
    private val devices = LinkedHashMap<Int, InputDeviceModel>()

    public var primaryGamepadId: Int = -1
        private set
    public var hotplugEvents: Int = 0
        private set

    public fun onDeviceAdded(device: InputDeviceModel): Boolean {
        val isNew = !devices.containsKey(device.deviceId)
        devices[device.deviceId] = device
        if (isNew) hotplugEvents++
        electPrimary()
        return isNew
    }

    public fun onDeviceRemoved(deviceId: Int): Boolean {
        val removed = devices.remove(deviceId) != null
        if (removed) {
            hotplugEvents++
            electPrimary()
        }
        return removed
    }

    public fun onDeviceChanged(device: InputDeviceModel) {
        if (devices.containsKey(device.deviceId)) {
            devices[device.deviceId] = device
            electPrimary()
        }
    }

    private fun electPrimary() {
        if (primaryGamepadId >= 0 && devices[primaryGamepadId]?.kind == InputDeviceKindModel.GAMEPAD) return
        primaryGamepadId = devices.values.firstOrNull { it.kind == InputDeviceKindModel.GAMEPAD }?.deviceId ?: -1
    }

    public fun connectedCount(): Int = devices.size

    public fun gamepadCount(): Int = devices.values.count { it.kind == InputDeviceKindModel.GAMEPAD }

    public fun shouldShowTouchControls(): Boolean = gamepadCount() == 0

    public fun device(deviceId: Int): InputDeviceModel? = devices[deviceId]

    public fun allDevices(): List<InputDeviceModel> = devices.values.toList()

    public fun clear() {
        devices.clear()
        primaryGamepadId = -1
    }
}

/**
 * TalkBack announcement throttle: identical announcements inside the
 * cooldown are suppressed, assertive ones always pass, and a burst cap
 * keeps the screen reader from drowning in game events.
 */
public class AnnouncementThrottle(
    public val cooldownMs: Long = 1500L,
    public val burstLimit: Int = 6,
    public val burstWindowMs: Long = 5000L,
) {
    private val lastSpokenAt = HashMap<String, Long>()
    private val recentTimestamps = ArrayDeque<Long>()

    public var spokenCount: Long = 0L
        private set
    public var suppressedCount: Long = 0L
        private set

    init {
        require(cooldownMs >= 0) { "cooldownMs must be >= 0" }
        require(burstLimit > 0) { "burstLimit must be > 0" }
        require(burstWindowMs > 0) { "burstWindowMs must be > 0" }
    }

    public fun shouldSpeak(
        message: String,
        assertive: Boolean,
        nowMs: Long,
    ): Boolean {
        if (message.isBlank()) {
            suppressedCount++
            return false
        }
        if (!assertive) {
            val last = lastSpokenAt[message]
            if (last != null && nowMs - last < cooldownMs) {
                suppressedCount++
                return false
            }
            while (recentTimestamps.isNotEmpty() && nowMs - recentTimestamps.first() >= burstWindowMs) {
                recentTimestamps.removeFirst()
            }
            if (recentTimestamps.size >= burstLimit) {
                suppressedCount++
                return false
            }
        }
        lastSpokenAt[message] = nowMs
        if (!assertive) recentTimestamps.addLast(nowMs)
        spokenCount++
        return true
    }

    public fun reset() {
        lastSpokenAt.clear()
        recentTimestamps.clear()
    }
}

/**
 * Frame pacing model for Choreographer callbacks: tracks frame intervals,
 * classifies jank against the display period and suggests a simulation
 * step count that never spirals (clamped catch-up).
 */
public class FramePacingModel(
    public val displayRefreshHz: Double = 60.0,
    public val maxCatchUpSteps: Int = 4,
) {
    private var lastFrameNanos: Long = -1L
    private val intervalsMs = ArrayDeque<Double>()

    public var frameCount: Long = 0L
        private set
    public var jankFrames: Long = 0L
        private set
    public var droppedFrames: Long = 0L
        private set

    init {
        require(displayRefreshHz in 24.0..240.0) { "displayRefreshHz out of range" }
        require(maxCatchUpSteps >= 1) { "maxCatchUpSteps must be >= 1" }
    }

    public val displayPeriodMs: Double
        get() = 1000.0 / displayRefreshHz

    /** Records a frame timestamp; returns simulation steps to run. */
    public fun onFrame(frameTimeNanos: Long): Int {
        frameCount++
        if (lastFrameNanos < 0L) {
            lastFrameNanos = frameTimeNanos
            return 1
        }
        val intervalMs = (frameTimeNanos - lastFrameNanos) / 1_000_000.0
        lastFrameNanos = frameTimeNanos
        if (intervalMs <= 0.0) return 1
        intervalsMs.addLast(intervalMs)
        while (intervalsMs.size > 120) intervalsMs.removeFirst()
        val periods = intervalMs / displayPeriodMs
        if (periods > 1.5) jankFrames++
        if (periods > 2.5) droppedFrames += (periods.toInt() - 1)
        return min(maxCatchUpSteps, max(1, kotlin.math.round(periods).toInt()))
    }

    public fun averageFrameMs(): Double = if (intervalsMs.isEmpty()) 0.0 else intervalsMs.sum() / intervalsMs.size

    public fun percentileFrameMs(percentile: Double): Double {
        if (intervalsMs.isEmpty()) return 0.0
        val sorted = intervalsMs.sorted()
        val index = ((percentile.coerceIn(0.0, 100.0) / 100.0) * (sorted.size - 1)).toInt()
        return sorted[index]
    }

    public fun reset() {
        lastFrameNanos = -1L
        intervalsMs.clear()
        frameCount = 0L
        jankFrames = 0L
        droppedFrames = 0L
    }
}

/**
 * Gyro aim smoothing: complementary filter blending gyroscope rates with
 * a slow drift correction toward rest, plus a deadzone so hand tremor
 * does not move the camera. Pure math; SensorManager feeds samples in.
 */
public class GyroAimModel(
    public val sensitivity: Float = 1.6f,
    public val deadzoneRadPerSecond: Float = 0.02f,
    public val smoothing: Float = 0.35f,
) {
    private var smoothedYawRate: Float = 0f
    private var smoothedPitchRate: Float = 0f

    public var yawDegrees: Float = 0f
        private set
    public var pitchDegrees: Float = 0f
        private set

    init {
        require(sensitivity > 0f) { "sensitivity must be > 0" }
        require(deadzoneRadPerSecond >= 0f) { "deadzoneRadPerSecond must be >= 0" }
        require(smoothing in 0f..1f) { "smoothing must be in 0..1" }
    }

    private fun applyDeadzone(rate: Float): Float =
        if (abs(rate) <= deadzoneRadPerSecond) {
            0f
        } else {
            rate - deadzoneRadPerSecond * if (rate > 0f) 1f else -1f
        }

    /**
     * Integrates one gyro sample. [yawRate]/[pitchRate] in rad/s,
     * [deltaSeconds] since the previous sample. Pitch clamps to +/-85
     * degrees so the camera never flips.
     */
    public fun onSample(
        yawRateRadPerSecond: Float,
        pitchRateRadPerSecond: Float,
        deltaSeconds: Float,
    ) {
        require(deltaSeconds >= 0f) { "deltaSeconds must be >= 0" }
        val clampedDelta = min(deltaSeconds, 0.1f)
        val yaw = applyDeadzone(yawRateRadPerSecond)
        val pitch = applyDeadzone(pitchRateRadPerSecond)
        smoothedYawRate += (yaw - smoothedYawRate) * smoothing
        smoothedPitchRate += (pitch - smoothedPitchRate) * smoothing
        val radiansToDegrees = 57.29578f
        yawDegrees += smoothedYawRate * sensitivity * clampedDelta * radiansToDegrees
        pitchDegrees =
            (pitchDegrees + smoothedPitchRate * sensitivity * clampedDelta * radiansToDegrees)
                .coerceIn(-85f, 85f)
        if (yawDegrees > 180f) yawDegrees -= 360f
        if (yawDegrees < -180f) yawDegrees += 360f
    }

    /** Angular speed currently applied, degrees per second. */
    public fun angularSpeedDegreesPerSecond(): Float =
        sqrt(smoothedYawRate * smoothedYawRate + smoothedPitchRate * smoothedPitchRate) * sensitivity * 57.29578f

    public fun recenter() {
        yawDegrees = 0f
        pitchDegrees = 0f
        smoothedYawRate = 0f
        smoothedPitchRate = 0f
    }
}
