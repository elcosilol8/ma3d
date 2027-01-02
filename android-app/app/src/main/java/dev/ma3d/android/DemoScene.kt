package dev.ma3d.android

import kotlin.math.cos
import kotlin.math.sin

/** One drawable primitive; the renderer only interprets this list. */
public sealed interface DrawCommand {
    public data class Circle(
        public val center: Vec2,
        public val radius: Float,
        public val argb: Int,
    ) : DrawCommand

    public data class Line(
        public val from: Vec2,
        public val to: Vec2,
        public val argb: Int,
        public val strokeWidth: Float,
    ) : DrawCommand

    public data class Text(
        public val text: String,
        public val position: Vec2,
        public val argb: Int,
        public val textSizePx: Float,
    ) : DrawCommand

    public data class Clear(
        public val argb: Int,
    ) : DrawCommand
}

/**
 * Deterministic demo scene for the Android runtime: orbiting bodies
 * with a touch attractor, proving the GameActivity surface, fixed-
 * timestep simulation and gesture input end to end before the full
 * renderer lands. Simulation is pure and seeded — the same steps and
 * inputs always produce the same draw list, on device and in JVM
 * tests. This is the Android counterpart of the desktop samples.
 */
public class DemoScene(
    public val bodyCount: Int = DEFAULT_BODIES,
    seed: Long = DEFAULT_SEED,
) {
    private class Body(
        var position: Vec2,
        var velocity: Vec2,
        val radius: Float,
        val hue: Float,
    )

    private val bodies: MutableList<Body> = mutableListOf()
    private var randomState: Long = seed

    public var width: Float = 0f
        private set
    public var height: Float = 0f
        private set
    public var stepCount: Long = 0
        private set
    public var zoom: Float = 1f
        private set
    public var attractor: Vec2? = null
        private set
    public var tapCount: Int = 0
        private set

    /** Camera pan from gyroscope aim, in surface pixels. */
    public var gyroPan: Vec2 = Vec2.ZERO
        private set

    /** Camera pan from consumed control input (keys/sticks/virtual stick). */
    public var controlPan: Vec2 = Vec2.ZERO
        private set

    /** Paused by start/escape/TalkBack toggle: simulation holds still. */
    public var paused: Boolean = false
        private set

    /** How hard the touch attractor pulls (stylus/touch pressure). */
    public var attractorStrength: Float = 1f
        private set

    /** Bursts fired through any input path (tap, key, pad, TalkBack). */
    public var burstCount: Int = 0
        private set

    init {
        require(bodyCount > 0) { "bodyCount must be positive" }
        repeat(bodyCount) { index ->
            val angle = index * GOLDEN_ANGLE
            val ring = 40f + index * 14f
            bodies +=
                Body(
                    position = Vec2(cos(angle) * ring, sin(angle) * ring * 0.6f),
                    velocity = Vec2(-sin(angle) * ORBIT_SPEED, cos(angle) * ORBIT_SPEED * 0.6f),
                    radius = 10f + nextRandom() * 14f,
                    hue = (index * 15f) % 360f,
                )
        }
    }

    public fun resize(
        newWidth: Int,
        newHeight: Int,
    ) {
        width = newWidth.toFloat()
        height = newHeight.toFloat()
    }

    /** Touch attractor follows the primary pointer; null releases it. */
    public fun setAttractor(position: Vec2?) {
        attractor = position?.let { Vec2(it.x - width / 2f, it.y - height / 2f) }
    }

    public fun onGesture(gesture: Gesture) {
        when (gesture) {
            is Gesture.Tap -> {
                tapCount++
                burstCount++
                burst(gesture.position)
            }
            is Gesture.Pinch -> zoom = (zoom * gesture.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
            is Gesture.Swipe -> impulse(gesture)
            is Gesture.Drag, is Gesture.LongPress -> Unit
        }
    }

    /** Gyro aim pans the camera; degrees map to pixels at a fixed rate. */
    public fun applyGyroAim(deltaDegrees: Vec2) {
        val maxPanX = width / 2f
        val maxPanY = height / 2f
        gyroPan =
            Vec2(
                (gyroPan.x + deltaDegrees.x * GYRO_PIXELS_PER_DEGREE).coerceIn(-maxPanX, maxPanX),
                (gyroPan.y - deltaDegrees.y * GYRO_PIXELS_PER_DEGREE).coerceIn(-maxPanY, maxPanY),
            )
    }

    public fun setPaused(value: Boolean) {
        paused = value
    }

    /** Pans the camera by consumed input, clamped to half the surface. */
    public fun panCamera(
        deltaX: Float,
        deltaY: Float,
    ) {
        val maxPanX = (width / 2f).coerceAtLeast(0f)
        val maxPanY = (height / 2f).coerceAtLeast(0f)
        controlPan =
            Vec2(
                (controlPan.x + deltaX).coerceIn(-maxPanX, maxPanX),
                (controlPan.y + deltaY).coerceIn(-maxPanY, maxPanY),
            )
    }

    /** Multiplicative zoom from triggers/wheel/bumpers/TalkBack slider. */
    public fun zoomBy(factor: Float) {
        require(factor > 0f) { "zoom factor must be positive" }
        zoom = (zoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM)
    }

    /** Absolute zoom as a percentage of the slider range, for TalkBack. */
    public fun setZoomPercent(percent: Float) {
        val fraction = (percent / 100f).coerceIn(0f, 1f)
        zoom = MIN_ZOOM + fraction * (MAX_ZOOM - MIN_ZOOM)
    }

    /** Zoom as a percentage of the slider range, for TalkBack. */
    public fun zoomPercent(): Float = (zoom - MIN_ZOOM) / (MAX_ZOOM - MIN_ZOOM) * 100f

    public fun resetCamera() {
        controlPan = Vec2.ZERO
        gyroPan = Vec2.ZERO
        zoom = 1f
    }

    public fun setAttractorStrength(strength: Float) {
        attractorStrength = strength.coerceIn(0f, 2f)
    }

    /** Burst from the surface centre: space/pad A/mouse/TalkBack click. */
    public fun burstAtCenter(strength: Float = 1f) {
        burstCount++
        burst(Vec2(width / 2f, height / 2f), strength.coerceIn(0.1f, 3f))
    }

    /** Serializable scene state for activity recreation (rotation). */
    public fun snapshotState(): DemoSceneState =
        DemoSceneState(
            stepCount = stepCount,
            zoom = zoom,
            tapCount = tapCount,
            burstCount = burstCount,
            paused = paused,
            controlPanX = controlPan.x,
            controlPanY = controlPan.y,
        )

    public fun restoreState(state: DemoSceneState) {
        stepCount = state.stepCount.coerceAtLeast(0L)
        zoom = state.zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        tapCount = state.tapCount.coerceAtLeast(0)
        burstCount = state.burstCount.coerceAtLeast(0)
        paused = state.paused
        controlPan = Vec2(state.controlPanX, state.controlPanY)
    }

    /** One fixed simulation step. Paused scenes hold still. */
    public fun step(dtSeconds: Double) {
        if (paused) return
        stepCount++
        val dt = dtSeconds.toFloat()
        val centerPull = CENTER_GRAVITY
        for (body in bodies) {
            val toCenter = Vec2(-body.position.x, -body.position.y)
            val distance = toCenter.length().coerceAtLeast(1f)
            var acceleration =
                Vec2(
                    toCenter.x / distance * centerPull,
                    toCenter.y / distance * centerPull,
                )
            val target = attractor
            if (target != null) {
                val toTarget = target - body.position
                val targetDistance = toTarget.length().coerceAtLeast(1f)
                acceleration +=
                    Vec2(
                        toTarget.x / targetDistance * ATTRACTOR_GRAVITY * attractorStrength,
                        toTarget.y / targetDistance * ATTRACTOR_GRAVITY * attractorStrength,
                    )
            }
            body.velocity =
                Vec2(
                    (body.velocity.x + acceleration.x * dt) * DAMPING,
                    (body.velocity.y + acceleration.y * dt) * DAMPING,
                )
            body.position += Vec2(body.velocity.x * dt, body.velocity.y * dt)
            bounce(body)
        }
    }

    /** Draw list for the current state, in surface pixel coordinates. */
    public fun drawList(): List<DrawCommand> {
        val commands = mutableListOf<DrawCommand>()
        commands += DrawCommand.Clear(BACKGROUND_ARGB)
        val centerX = width / 2f + gyroPan.x + controlPan.x
        val centerY = height / 2f + gyroPan.y + controlPan.y
        for (body in bodies) {
            val screen =
                Vec2(
                    centerX + body.position.x * zoom,
                    centerY + body.position.y * zoom,
                )
            commands +=
                DrawCommand.Line(
                    from = Vec2(centerX, centerY),
                    to = screen,
                    argb = TRAIL_ARGB,
                    strokeWidth = 1.5f,
                )
            commands +=
                DrawCommand.Circle(
                    center = screen,
                    radius = body.radius * zoom,
                    argb = hsvToArgb(body.hue, 0.7f, 0.95f),
                )
        }
        val target = attractor
        if (target != null) {
            commands +=
                DrawCommand.Circle(
                    center = Vec2(centerX + target.x, centerY + target.y),
                    radius = 26f,
                    argb = ATTRACTOR_ARGB,
                )
        }
        commands +=
            DrawCommand.Text(
                text = "Ma3d",
                position = Vec2(centerX, centerY),
                argb = TEXT_ARGB,
                textSizePx = 64f,
            )
        commands +=
            DrawCommand.Text(
                text = if (paused) "Paused — start or escape to resume" else "GameActivity runtime — touch, pinch, swipe",
                position = Vec2(centerX, height - 48f),
                argb = HINT_ARGB,
                textSizePx = 32f,
            )
        return commands
    }

    private fun burst(
        at: Vec2,
        strengthScale: Float = 1f,
    ) {
        val origin = Vec2(at.x - width / 2f, at.y - height / 2f)
        for (body in bodies) {
            val away = body.position - origin
            val distance = away.length().coerceAtLeast(1f)
            val strength = BURST_STRENGTH * strengthScale / distance
            body.velocity += Vec2(away.x / distance * strength, away.y / distance * strength)
        }
    }

    private fun impulse(swipe: Gesture.Swipe) {
        val direction =
            when (swipe.direction) {
                SwipeDirection.LEFT -> Vec2(-1f, 0f)
                SwipeDirection.RIGHT -> Vec2(1f, 0f)
                SwipeDirection.UP -> Vec2(0f, -1f)
                SwipeDirection.DOWN -> Vec2(0f, 1f)
            }
        val strength = swipe.velocityPxPerSecond * 0.25f
        for (body in bodies) {
            body.velocity += Vec2(direction.x * strength, direction.y * strength)
        }
    }

    private fun bounce(body: Body) {
        val limitX = width / 2f - body.radius
        val limitY = height / 2f - body.radius
        if (limitX <= 0f || limitY <= 0f) return
        if (body.position.x > limitX || body.position.x < -limitX) {
            body.position = Vec2(body.position.x.coerceIn(-limitX, limitX), body.position.y)
            body.velocity = Vec2(-body.velocity.x * BOUNCE_RESTITUTION, body.velocity.y)
        }
        if (body.position.y > limitY || body.position.y < -limitY) {
            body.position = Vec2(body.position.x, body.position.y.coerceIn(-limitY, limitY))
            body.velocity = Vec2(body.velocity.x, -body.velocity.y * BOUNCE_RESTITUTION)
        }
    }

    /** SplitMix64: deterministic across platforms, no java.util.Random. */
    private fun nextRandom(): Float {
        randomState += GOLDEN_GAMMA
        var z = randomState
        z = (z xor (z ushr 30)) * MIX_A
        z = (z xor (z ushr 27)) * MIX_B
        z = z xor (z ushr 31)
        return ((z ushr 40).toFloat() / (1 shl 24).toFloat())
    }

    public companion object {
        public const val DEFAULT_BODIES: Int = 24
        public const val DEFAULT_SEED: Long = 0x4D613364L // "Ma3d"
        public const val BACKGROUND_ARGB: Int = 0xFF10141C.toInt()
        public const val TEXT_ARGB: Int = 0xFFFFFFFF.toInt()
        public const val HINT_ARGB: Int = 0xFF9FB4C8.toInt()
        public const val TRAIL_ARGB: Int = 0x334A6FA5
        public const val ATTRACTOR_ARGB: Int = 0x66FFCC66

        private const val GOLDEN_ANGLE: Float = 2.399963f
        private const val ORBIT_SPEED: Float = 60f
        private const val CENTER_GRAVITY: Float = 140f
        private const val ATTRACTOR_GRAVITY: Float = 900f
        private const val BURST_STRENGTH: Float = 26000f
        private const val DAMPING: Float = 0.999f
        private const val BOUNCE_RESTITUTION: Float = 0.82f
        private const val MIN_ZOOM: Float = 0.4f
        private const val MAX_ZOOM: Float = 3f
        private const val GYRO_PIXELS_PER_DEGREE: Float = 6f
        private const val GOLDEN_GAMMA: Long = -7046029254386353131L
        private const val MIX_A: Long = -4658895280553007687L
        private const val MIX_B: Long = -7723592293110705685L

        /** HSV to packed ARGB without android.graphics.Color (pure). */
        public fun hsvToArgb(
            hueDegrees: Float,
            saturation: Float,
            value: Float,
        ): Int {
            val hue = ((hueDegrees % 360f) + 360f) % 360f
            val chroma = value * saturation
            val x = chroma * (1f - kotlin.math.abs((hue / 60f) % 2f - 1f))
            val m = value - chroma
            val (r, g, b) =
                when {
                    hue < 60f -> Triple(chroma, x, 0f)
                    hue < 120f -> Triple(x, chroma, 0f)
                    hue < 180f -> Triple(0f, chroma, x)
                    hue < 240f -> Triple(0f, x, chroma)
                    hue < 300f -> Triple(x, 0f, chroma)
                    else -> Triple(chroma, 0f, x)
                }
            val red = ((r + m) * 255f).toInt().coerceIn(0, 255)
            val green = ((g + m) * 255f).toInt().coerceIn(0, 255)
            val blue = ((b + m) * 255f).toInt().coerceIn(0, 255)
            return (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
        }
    }
}

/** Saved-instance-state payload for [DemoScene] across recreation. */
public data class DemoSceneState(
    public val stepCount: Long = 0L,
    public val zoom: Float = 1f,
    public val tapCount: Int = 0,
    public val burstCount: Int = 0,
    public val paused: Boolean = false,
    public val controlPanX: Float = 0f,
    public val controlPanY: Float = 0f,
) {
    /** Flat key/value encoding for a Bundle or a save file. */
    public fun encode(): Map<String, String> =
        mapOf(
            "stepCount" to stepCount.toString(),
            "zoom" to zoom.toString(),
            "tapCount" to tapCount.toString(),
            "burstCount" to burstCount.toString(),
            "paused" to paused.toString(),
            "controlPanX" to controlPanX.toString(),
            "controlPanY" to controlPanY.toString(),
        )

    public companion object {
        /** Tolerant decode: missing/corrupt fields fall back to defaults. */
        public fun decode(values: Map<String, String>): DemoSceneState =
            DemoSceneState(
                stepCount = values["stepCount"]?.toLongOrNull() ?: 0L,
                zoom = values["zoom"]?.toFloatOrNull() ?: 1f,
                tapCount = values["tapCount"]?.toIntOrNull() ?: 0,
                burstCount = values["burstCount"]?.toIntOrNull() ?: 0,
                paused = values["paused"]?.toBooleanStrictOrNull() ?: false,
                controlPanX = values["controlPanX"]?.toFloatOrNull() ?: 0f,
                controlPanY = values["controlPanY"]?.toFloatOrNull() ?: 0f,
            )
    }
}
