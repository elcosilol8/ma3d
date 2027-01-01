package dev.ma3d.kmp

import kotlin.math.abs
import kotlin.math.sqrt

/*
 * XR-ready architecture (Emanuel's decision: VR/AR later with OpenXR, but
 * the architecture must be ready now).
 *
 * Nothing here talks to a headset. These are the platform-neutral models the
 * future OpenXR backend will implement against: the session lifecycle state
 * machine (mirroring XrSessionState), reference spaces, view configuration
 * and swapchain negotiation, pose prediction for late latching, action sets
 * with suggested bindings per interaction profile, and comfort systems
 * (vignette, snap turn, seated/standing). Keeping them in common code means
 * gameplay and Studio can already author XR content and tests can verify
 * the rules on desktop CI long before a headset is attached.
 */

/** Form factor of an XR device. */
public enum class XrFormFactor {
    HEAD_MOUNTED_DISPLAY,
    HANDHELD_AR,
}

/** Session states, mirroring OpenXR's XrSessionState transitions. */
public enum class XrSessionState {
    IDLE,
    READY,
    SYNCHRONIZED,
    VISIBLE,
    FOCUSED,
    STOPPING,
    EXITING,
    LOSS_PENDING,
}

/** Events a runtime delivers to the session. */
public enum class XrSessionEvent {
    RUNTIME_READY,
    BEGIN,
    SYNCHRONIZED,
    VISIBLE,
    FOCUSED,
    UNFOCUSED,
    HIDDEN,
    STOP,
    EXIT,
    INSTANCE_LOSS,
    RESET,
}

/**
 * Session lifecycle machine. Rendering is allowed from SYNCHRONIZED on,
 * input only while FOCUSED; invalid transitions are rejected (return false)
 * instead of crashing, because runtimes do deliver racy event orders.
 */
public class XrSessionMachine {
    public var state: XrSessionState = XrSessionState.IDLE
        private set
    public var transitionCount: Int = 0
        private set
    public var rejectedCount: Int = 0
        private set

    public val canRender: Boolean
        get() =
            state == XrSessionState.SYNCHRONIZED ||
                state == XrSessionState.VISIBLE ||
                state == XrSessionState.FOCUSED

    public val canReceiveInput: Boolean get() = state == XrSessionState.FOCUSED

    public val isRunning: Boolean
        get() = state != XrSessionState.IDLE && state != XrSessionState.EXITING

    /** Applies [event]; returns true when the transition was legal. */
    public fun onEvent(event: XrSessionEvent): Boolean {
        val next: XrSessionState? =
            when (state to event) {
                XrSessionState.IDLE to XrSessionEvent.RUNTIME_READY -> XrSessionState.READY
                XrSessionState.READY to XrSessionEvent.BEGIN -> XrSessionState.SYNCHRONIZED
                XrSessionState.SYNCHRONIZED to XrSessionEvent.VISIBLE -> XrSessionState.VISIBLE
                XrSessionState.VISIBLE to XrSessionEvent.FOCUSED -> XrSessionState.FOCUSED
                XrSessionState.FOCUSED to XrSessionEvent.UNFOCUSED -> XrSessionState.VISIBLE
                XrSessionState.VISIBLE to XrSessionEvent.HIDDEN -> XrSessionState.SYNCHRONIZED
                XrSessionState.SYNCHRONIZED to XrSessionEvent.STOP -> XrSessionState.STOPPING
                XrSessionState.VISIBLE to XrSessionEvent.STOP -> XrSessionState.STOPPING
                XrSessionState.FOCUSED to XrSessionEvent.STOP -> XrSessionState.STOPPING
                XrSessionState.STOPPING to XrSessionEvent.EXIT -> XrSessionState.EXITING
                XrSessionState.EXITING to XrSessionEvent.RESET -> XrSessionState.IDLE
                else ->
                    if (event == XrSessionEvent.INSTANCE_LOSS && state != XrSessionState.IDLE) {
                        XrSessionState.LOSS_PENDING
                    } else if (state == XrSessionState.LOSS_PENDING && event == XrSessionEvent.RESET) {
                        XrSessionState.IDLE
                    } else {
                        null
                    }
            }
        if (next == null) {
            rejectedCount++
            return false
        }
        state = next
        transitionCount++
        return true
    }
}

/** Reference space kinds, mirroring OpenXR reference space types. */
public enum class XrReferenceSpace {
    /** Head-locked; origin follows the HMD. HUDs only. */
    VIEW,

    /** Origin at the head's starting pose, gravity-aligned. Seated play. */
    LOCAL,

    /** Origin on the floor at the center of the play area. Room-scale. */
    STAGE,

    /** Unbounded world-locked space for AR. */
    UNBOUNDED,
}

/** Play-area bounds in meters (STAGE space), rectangle approximation. */
public data class XrPlayArea(
    public val widthMeters: Float,
    public val depthMeters: Float,
) {
    init {
        require(widthMeters > 0f && depthMeters > 0f) { "play area must be positive" }
    }

    public val areaSquareMeters: Float get() = widthMeters * depthMeters

    /** True when a point (stage coords, origin center) is inside with margin. */
    public fun contains(
        xMeters: Float,
        zMeters: Float,
        marginMeters: Float = 0f,
    ): Boolean =
        abs(xMeters) <= widthMeters / 2f - marginMeters &&
            abs(zMeters) <= depthMeters / 2f - marginMeters

    /** Distance to the nearest boundary; negative when outside. */
    public fun distanceToBoundary(
        xMeters: Float,
        zMeters: Float,
    ): Float =
        minOf(
            widthMeters / 2f - abs(xMeters),
            depthMeters / 2f - abs(zMeters),
        )

    /**
     * Guardian warning intensity in [0, 1]: 0 far from the boundary, ramping
     * to 1 at [warningDistanceMeters] from it (or beyond).
     */
    public fun guardianIntensity(
        xMeters: Float,
        zMeters: Float,
        warningDistanceMeters: Float = 0.5f,
    ): Float {
        require(warningDistanceMeters > 0f) { "warning distance must be positive" }
        val distance = distanceToBoundary(xMeters, zMeters)
        if (distance >= warningDistanceMeters) return 0f
        if (distance <= 0f) return 1f
        return 1f - distance / warningDistanceMeters
    }
}

/** One eye view: pose offset from head center plus field of view. */
public data class XrView(
    public val eyeIndex: Int,
    public val offsetMeters: Vec3f,
    public val fovLeftDegrees: Float,
    public val fovRightDegrees: Float,
    public val fovUpDegrees: Float,
    public val fovDownDegrees: Float,
) {
    public val horizontalFovDegrees: Float get() = fovLeftDegrees + fovRightDegrees
    public val verticalFovDegrees: Float get() = fovUpDegrees + fovDownDegrees

    /** Projection aspect implied by the FOV tangents (asymmetric frustum). */
    public fun aspectRatio(): Float {
        val tanH = tanDegrees(fovLeftDegrees) + tanDegrees(fovRightDegrees)
        val tanV = tanDegrees(fovUpDegrees) + tanDegrees(fovDownDegrees)
        return if (tanV == 0f) 1f else tanH / tanV
    }
}

private fun tanDegrees(degrees: Float): Float {
    // Deterministic-enough tangent via sin/cos; used for layout, not simulation.
    val radians = degrees * 3.1415927f / 180f
    val cos = kotlin.math.cos(radians)
    return if (cos == 0f) 0f else kotlin.math.sin(radians) / cos
}

/** View configuration a runtime offers (mono, stereo, quad views...). */
public data class XrViewConfiguration(
    public val views: List<XrView>,
    public val recommendedWidth: Int,
    public val recommendedHeight: Int,
    public val maxWidth: Int,
    public val maxHeight: Int,
    public val recommendedSamples: Int = 1,
) {
    init {
        require(views.isNotEmpty()) { "view configuration needs at least one view" }
        require(recommendedWidth > 0 && recommendedHeight > 0) { "recommended size must be positive" }
    }

    public val isStereo: Boolean get() = views.size == 2

    /** Total recommended pixels across all views. */
    public val totalRecommendedPixels: Long
        get() = recommendedWidth.toLong() * recommendedHeight * views.size

    /** Render size for a resolution scale, clamped to the runtime maximum. */
    public fun scaledSize(scale: Float): Pair<Int, Int> {
        require(scale > 0f) { "resolution scale must be positive" }
        val width = (recommendedWidth * scale).toInt().coerceIn(1, maxWidth)
        val height = (recommendedHeight * scale).toInt().coerceIn(1, maxHeight)
        return width to height
    }
}

/** Swapchain formats the engine can render into, best first. */
public enum class XrSwapchainFormat {
    SRGB8_ALPHA8,
    RGBA16F,
    RGB10_A2,
    RGBA8,
    DEPTH32F,
    DEPTH24_STENCIL8,
}

/** Result of negotiating a swapchain against what the runtime supports. */
public data class XrSwapchainChoice(
    public val colorFormat: XrSwapchainFormat,
    public val depthFormat: XrSwapchainFormat?,
    public val sampleCount: Int,
    public val imageCount: Int,
)

/** Swapchain negotiation: preferred format the runtime actually offers. */
public object XrSwapchainNegotiation {
    private val colorPreference: List<XrSwapchainFormat> =
        listOf(
            XrSwapchainFormat.SRGB8_ALPHA8,
            XrSwapchainFormat.RGBA16F,
            XrSwapchainFormat.RGB10_A2,
            XrSwapchainFormat.RGBA8,
        )

    private val depthPreference: List<XrSwapchainFormat> =
        listOf(XrSwapchainFormat.DEPTH32F, XrSwapchainFormat.DEPTH24_STENCIL8)

    /**
     * Chooses formats from [supported]; null when no color format matches,
     * which the caller must surface as "device unsupported", never crash.
     * Sample count is clamped to what the runtime allows and image count
     * follows the triple-buffering convention for low latency.
     */
    public fun negotiate(
        supported: Set<XrSwapchainFormat>,
        requestedSamples: Int = 4,
        maxSamples: Int = 4,
        wantsDepth: Boolean = true,
    ): XrSwapchainChoice? {
        val color = colorPreference.firstOrNull { it in supported } ?: return null
        val depth = if (wantsDepth) depthPreference.firstOrNull { it in supported } else null
        return XrSwapchainChoice(
            colorFormat = color,
            depthFormat = depth,
            sampleCount = requestedSamples.coerceIn(1, maxOf(1, maxSamples)),
            imageCount = 3,
        )
    }
}

/** A tracked pose with velocities, as runtimes report per eye/hand. */
public data class XrPose(
    public val position: Vec3f,
    public val orientation: QuatF,
    public val linearVelocity: Vec3f = Vec3f.ZERO,
    public val angularVelocityRadPerSec: Vec3f = Vec3f.ZERO,
    public val isTracked: Boolean = true,
    public val timestampNanos: Long = 0L,
) {
    /**
     * Predicts the pose [dtSeconds] ahead (late latching / timewarp input).
     * Prediction is capped: beyond [maxPredictionSeconds] the runtime's own
     * extrapolation is more trustworthy than ours.
     */
    public fun predicted(
        dtSeconds: Float,
        maxPredictionSeconds: Float = 0.05f,
    ): XrPose {
        val dt = dtSeconds.coerceIn(0f, maxPredictionSeconds)
        if (dt == 0f || !isTracked) return this
        val newPosition =
            Vec3f(
                position.x + linearVelocity.x * dt,
                position.y + linearVelocity.y * dt,
                position.z + linearVelocity.z * dt,
            )
        val speed = angularVelocityRadPerSec.length()
        val newOrientation =
            if (speed < 1e-6f) {
                orientation
            } else {
                val axis = angularVelocityRadPerSec * (1f / speed)
                val halfAngle = speed * dt / 2f
                val sinHalf = kotlin.math.sin(halfAngle)
                val delta =
                    QuatF(
                        axis.x * sinHalf,
                        axis.y * sinHalf,
                        axis.z * sinHalf,
                        kotlin.math.cos(halfAngle),
                    )
                (delta * orientation).normalizedOrIdentity()
            }
        return copy(
            position = newPosition,
            orientation = newOrientation,
            timestampNanos = timestampNanos + (dt * 1_000_000_000f).toLong(),
        )
    }
}

/** Frame timing model: predict display time from vsync cadence. */
public class XrFrameTimer(
    public val refreshRateHz: Float = 90f,
) {
    init {
        require(refreshRateHz > 0f) { "refresh rate must be positive" }
    }

    public val frameIntervalNanos: Long get() = (1_000_000_000f / refreshRateHz).toLong()

    private var lastVsyncNanos: Long = 0L
    private var framesSeen: Long = 0L

    /** Records a vsync and returns the predicted display time of next frame. */
    public fun onVsync(vsyncNanos: Long): Long {
        lastVsyncNanos = vsyncNanos
        framesSeen++
        return vsyncNanos + frameIntervalNanos
    }

    /**
     * How many frames of latency a submission finishing at [finishNanos]
     * will have: 1 when it makes the next vsync, more when it slips.
     */
    public fun latencyFrames(finishNanos: Long): Int {
        if (framesSeen == 0L) return 1
        val deadline = lastVsyncNanos + frameIntervalNanos
        if (finishNanos <= deadline) return 1
        val slipped = (finishNanos - deadline + frameIntervalNanos - 1) / frameIntervalNanos
        return 1 + slipped.toInt()
    }

    /** Motion-to-photon budget left after render, in milliseconds. */
    public fun motionToPhotonBudgetMillis(renderMillis: Float): Float {
        val frameMillis = 1000f / refreshRateHz
        // Scanout + persistence typically add about half a frame.
        return (frameMillis * 1.5f - renderMillis).coerceAtLeast(0f)
    }
}

/** An XR action (pose, boolean, float, vibration) inside an action set. */
public data class XrAction(
    public val id: String,
    public val kind: XrActionKind,
    public val localizedName: String,
)

public enum class XrActionKind {
    POSE,
    BOOLEAN,
    FLOAT,
    VECTOR2,
    VIBRATION,
}

/** Suggested binding of an action to a path of an interaction profile. */
public data class XrSuggestedBinding(
    public val actionId: String,
    public val interactionProfile: String,
    public val bindingPath: String,
)

/**
 * Action set with suggested bindings per interaction profile (Quest Touch,
 * Valve Index, Vive wand, generic simple controller). Unknown profiles fall
 * back to the simple controller profile every runtime must support.
 */
public class XrActionSet(
    public val id: String,
    actions: List<XrAction>,
    bindings: List<XrSuggestedBinding>,
) {
    private val actionsById: Map<String, XrAction>
    private val bindingsByProfile: Map<String, List<XrSuggestedBinding>>

    init {
        require(actions.map { it.id }.distinct().size == actions.size) { "duplicate XR action ids" }
        val known = actions.map { it.id }.toSet()
        require(bindings.all { it.actionId in known }) { "binding for unknown XR action" }
        actionsById = actions.associateBy { it.id }
        bindingsByProfile = bindings.groupBy { it.interactionProfile }
    }

    public val actions: List<XrAction> get() = actionsById.values.toList()

    public fun profiles(): List<String> = bindingsByProfile.keys.sorted()

    /** Bindings for [profile], falling back to the simple controller. */
    public fun bindingsFor(profile: String): List<XrSuggestedBinding> =
        bindingsByProfile[profile]
            ?: bindingsByProfile[SIMPLE_CONTROLLER_PROFILE]
            ?: emptyList()

    /** Actions with no binding in [profile] (settings UI must flag them). */
    public fun unboundActions(profile: String): List<String> {
        val bound = bindingsFor(profile).map { it.actionId }.toSet()
        return actionsById.keys.filter { it !in bound }.sorted()
    }

    public companion object {
        public const val SIMPLE_CONTROLLER_PROFILE: String = "/interaction_profiles/khr/simple_controller"
        public const val TOUCH_PROFILE: String = "/interaction_profiles/oculus/touch_controller"
        public const val INDEX_PROFILE: String = "/interaction_profiles/valve/index_controller"
        public const val VIVE_PROFILE: String = "/interaction_profiles/htc/vive_controller"

        /** Default gameplay set: aim/grip poses, trigger, squeeze, thumbstick. */
        public fun gameplayDefaults(): XrActionSet {
            val actions =
                listOf(
                    XrAction("aim_pose", XrActionKind.POSE, "Aim pose"),
                    XrAction("grip_pose", XrActionKind.POSE, "Grip pose"),
                    XrAction("trigger", XrActionKind.FLOAT, "Trigger"),
                    XrAction("squeeze", XrActionKind.FLOAT, "Squeeze"),
                    XrAction("thumbstick", XrActionKind.VECTOR2, "Thumbstick"),
                    XrAction("menu", XrActionKind.BOOLEAN, "Menu"),
                    XrAction("haptic", XrActionKind.VIBRATION, "Haptic"),
                )
            val bindings = mutableListOf<XrSuggestedBinding>()
            for (hand in listOf("left", "right")) {
                bindings += XrSuggestedBinding("aim_pose", TOUCH_PROFILE, "/user/hand/$hand/input/aim/pose")
                bindings += XrSuggestedBinding("grip_pose", TOUCH_PROFILE, "/user/hand/$hand/input/grip/pose")
                bindings += XrSuggestedBinding("trigger", TOUCH_PROFILE, "/user/hand/$hand/input/trigger/value")
                bindings += XrSuggestedBinding("squeeze", TOUCH_PROFILE, "/user/hand/$hand/input/squeeze/value")
                bindings += XrSuggestedBinding("thumbstick", TOUCH_PROFILE, "/user/hand/$hand/input/thumbstick")
                bindings += XrSuggestedBinding("haptic", TOUCH_PROFILE, "/user/hand/$hand/output/haptic")
                bindings += XrSuggestedBinding("aim_pose", SIMPLE_CONTROLLER_PROFILE, "/user/hand/$hand/input/aim/pose")
                bindings += XrSuggestedBinding("grip_pose", SIMPLE_CONTROLLER_PROFILE, "/user/hand/$hand/input/grip/pose")
                bindings += XrSuggestedBinding("trigger", SIMPLE_CONTROLLER_PROFILE, "/user/hand/$hand/input/select/click")
                bindings += XrSuggestedBinding("menu", SIMPLE_CONTROLLER_PROFILE, "/user/hand/$hand/input/menu/click")
                bindings += XrSuggestedBinding("haptic", SIMPLE_CONTROLLER_PROFILE, "/user/hand/$hand/output/haptic")
            }
            return XrActionSet("gameplay", actions, bindings)
        }
    }
}

/** Comfort options; defaults are the conservative, sickness-avoiding ones. */
public data class XrComfortSettings(
    public val vignetteStrength: Float = 0.6f,
    public val snapTurnDegrees: Float = 30f,
    public val smoothTurnDegreesPerSecond: Float = 0f,
    public val seatedMode: Boolean = false,
    public val seatedEyeHeightMeters: Float = 1.2f,
    public val teleportMovement: Boolean = true,
) {
    init {
        require(vignetteStrength in 0f..1f) { "vignetteStrength out of range" }
        require(snapTurnDegrees in 0f..90f) { "snapTurnDegrees out of range" }
    }

    public val usesSnapTurn: Boolean get() = snapTurnDegrees > 0f && smoothTurnDegreesPerSecond == 0f
}

/**
 * Comfort vignette: narrows the visible field while the player accelerates
 * virtually, the single most effective anti-sickness measure. Intensity
 * follows virtual speed with attack/release smoothing.
 */
public class XrComfortVignette(
    public val settings: XrComfortSettings = XrComfortSettings(),
    public val attackPerSecond: Float = 3f,
    public val releasePerSecond: Float = 1.5f,
) {
    public var intensity: Float = 0f
        private set

    /**
     * Updates from virtual velocity; returns the vignette radius factor in
     * [0.45, 1] to multiply the projection FOV by (1 = no vignette).
     */
    public fun update(
        virtualSpeedMetersPerSecond: Float,
        angularSpeedDegreesPerSecond: Float,
        dtSeconds: Float,
    ): Float {
        val speedFactor = (virtualSpeedMetersPerSecond / 4f).coerceIn(0f, 1f)
        val turnFactor = (abs(angularSpeedDegreesPerSecond) / 90f).coerceIn(0f, 1f)
        val target = maxOf(speedFactor, turnFactor) * settings.vignetteStrength
        val rate = if (target > intensity) attackPerSecond else releasePerSecond
        val step = rate * dtSeconds.coerceAtLeast(0f)
        intensity =
            when {
                intensity < target -> minOf(target, intensity + step)
                intensity > target -> maxOf(target, intensity - step)
                else -> intensity
            }
        return 1f - intensity * 0.55f
    }

    public fun reset() {
        intensity = 0f
    }
}

/** Snap-turn accumulator: stick flicks rotate in fixed, comfortable steps. */
public class XrSnapTurner(
    public val stepDegrees: Float = 30f,
    public val engageThreshold: Float = 0.7f,
    public val releaseThreshold: Float = 0.3f,
) {
    private var engaged: Boolean = false
    public var totalTurnedDegrees: Float = 0f
        private set

    /** Feeds the turn stick x; returns degrees to rotate this frame. */
    public fun update(stickX: Float): Float {
        if (!engaged && abs(stickX) >= engageThreshold) {
            engaged = true
            val turn = if (stickX > 0f) stepDegrees else -stepDegrees
            totalTurnedDegrees += turn
            return turn
        }
        if (engaged && abs(stickX) <= releaseThreshold) {
            engaged = false
        }
        return 0f
    }
}

/** Foveated rendering levels and the tile-density policy behind them. */
public enum class XrFoveationLevel {
    NONE,
    LOW,
    MEDIUM,
    HIGH,
}

/** Chooses foveation from GPU headroom; eye-tracked when available. */
public object XrFoveationPolicy {
    public fun choose(
        gpuUtilization: Float,
        eyeTracked: Boolean,
        dynamicEnabled: Boolean = true,
    ): XrFoveationLevel {
        if (!dynamicEnabled) return if (eyeTracked) XrFoveationLevel.MEDIUM else XrFoveationLevel.LOW
        return when {
            gpuUtilization >= 0.95f -> XrFoveationLevel.HIGH
            gpuUtilization >= 0.85f -> XrFoveationLevel.MEDIUM
            gpuUtilization >= 0.7f -> XrFoveationLevel.LOW
            else -> XrFoveationLevel.NONE
        }
    }

    /** Approximate fragment-shading savings of a level, for budget planning. */
    public fun estimatedSavings(level: XrFoveationLevel): Float =
        when (level) {
            XrFoveationLevel.NONE -> 0f
            XrFoveationLevel.LOW -> 0.15f
            XrFoveationLevel.MEDIUM -> 0.3f
            XrFoveationLevel.HIGH -> 0.45f
        }
}

/** Hand-tracking joint set (OpenXR hand tracking extension, 26 joints). */
public enum class XrHandJoint {
    PALM,
    WRIST,
    THUMB_METACARPAL,
    THUMB_PROXIMAL,
    THUMB_DISTAL,
    THUMB_TIP,
    INDEX_METACARPAL,
    INDEX_PROXIMAL,
    INDEX_INTERMEDIATE,
    INDEX_DISTAL,
    INDEX_TIP,
    MIDDLE_METACARPAL,
    MIDDLE_PROXIMAL,
    MIDDLE_INTERMEDIATE,
    MIDDLE_DISTAL,
    MIDDLE_TIP,
    RING_METACARPAL,
    RING_PROXIMAL,
    RING_INTERMEDIATE,
    RING_DISTAL,
    RING_TIP,
    LITTLE_METACARPAL,
    LITTLE_PROXIMAL,
    LITTLE_INTERMEDIATE,
    LITTLE_DISTAL,
    LITTLE_TIP,
}

/** Pinch/grab gesture detection from hand joint positions. */
public object XrHandGestures {
    /** Pinch strength in [0, 1]: 1 when thumb and index tips touch. */
    public fun pinchStrength(
        thumbTip: Vec3f,
        indexTip: Vec3f,
        touchDistanceMeters: Float = 0.02f,
        releaseDistanceMeters: Float = 0.06f,
    ): Float {
        require(releaseDistanceMeters > touchDistanceMeters) { "release must exceed touch distance" }
        val distance = (thumbTip - indexTip).length()
        if (distance <= touchDistanceMeters) return 1f
        if (distance >= releaseDistanceMeters) return 0f
        return 1f - (distance - touchDistanceMeters) / (releaseDistanceMeters - touchDistanceMeters)
    }

    /**
     * Curl of one finger in [0, 1] from its joint chain: compares the
     * fingertip distance to the knuckle against the fully extended length.
     */
    public fun fingerCurl(joints: List<Vec3f>): Float {
        require(joints.size >= 3) { "finger curl needs at least 3 joints" }
        var chainLength = 0f
        for (i in 1 until joints.size) {
            chainLength += (joints[i] - joints[i - 1]).length()
        }
        if (chainLength == 0f) return 0f
        val straightDistance = (joints.last() - joints.first()).length()
        return (1f - straightDistance / chainLength).coerceIn(0f, 1f)
    }

    /** Grab strength: mean curl of index..little fingers. */
    public fun grabStrength(fingerCurls: List<Float>): Float {
        if (fingerCurls.isEmpty()) return 0f
        return (fingerCurls.sum() / fingerCurls.size).coerceIn(0f, 1f)
    }
}

/** Passthrough/AR blend modes and the policy for choosing one. */
public enum class XrBlendMode {
    OPAQUE,
    ADDITIVE,
    ALPHA_BLEND,
}

public object XrBlendPolicy {
    /** Picks the blend mode for a form factor and content type. */
    public fun choose(
        formFactor: XrFormFactor,
        supported: Set<XrBlendMode>,
        wantsPassthrough: Boolean,
    ): XrBlendMode {
        if (!wantsPassthrough || formFactor == XrFormFactor.HEAD_MOUNTED_DISPLAY) {
            if (XrBlendMode.OPAQUE in supported) return XrBlendMode.OPAQUE
        }
        return when {
            XrBlendMode.ALPHA_BLEND in supported -> XrBlendMode.ALPHA_BLEND
            XrBlendMode.ADDITIVE in supported -> XrBlendMode.ADDITIVE
            else -> XrBlendMode.OPAQUE
        }
    }

    /** Whether virtual content must avoid pure black (additive displays). */
    public fun requiresNonBlackContent(mode: XrBlendMode): Boolean = mode == XrBlendMode.ADDITIVE

    /** Square root helper kept for pose math callers. */
    public fun distanceMeters(
        a: Vec3f,
        b: Vec3f,
    ): Float = sqrt((a - b).lengthSquared())
}
