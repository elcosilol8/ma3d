package dev.ma3d.render

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 2D camera: world/screen transforms, follow with deadzone and lookahead,
 * trauma-based screen shake, world bounds, parallax and pixel-perfect
 * snapping. Update is a pure function of (state, dt, target) — no wall
 * clock — so replays and golden tests stay deterministic.
 */
public class Camera2d(
    public var position: Vec2 = Vec2.ZERO,
    public var viewportSize: Vec2 = Vec2(1280f, 720f),
    public var zoom: Float = 1f,
    public var rotation: Float = 0f,
) {
    init {
        require(viewportSize.x > 0f && viewportSize.y > 0f) { "viewport must be positive" }
        require(zoom > 0f) { "zoom must be positive" }
    }

    /** Shake trauma in [0, 1]; shake amplitude scales with trauma squared. */
    public var trauma: Float = 0f
        private set

    private var shakeTime: Float = 0f
    private var followVelocity: Vec2 = Vec2.ZERO

    /** Optional world bounds the view must stay inside (when it fits). */
    public var bounds: RectF? = null

    /** Snap the view origin to whole pixels (pixel-art rendering). */
    public var pixelPerfect: Boolean = false

    public val viewSize: Vec2 get() = Vec2(viewportSize.x / zoom, viewportSize.y / zoom)

    /** World-space rectangle currently visible (rotation ignored: AABB). */
    public fun viewRect(): RectF {
        val size = viewSize
        val origin = effectivePosition() - size * 0.5f
        if (rotation == 0f) return RectF(origin.x, origin.y, size.x, size.y)
        val corners =
            listOf(
                Vec2(-size.x, -size.y),
                Vec2(size.x, -size.y),
                Vec2(size.x, size.y),
                Vec2(-size.x, size.y),
            ).map { rotate(it * 0.5f, rotation) + effectivePosition() }
        var l = Float.POSITIVE_INFINITY
        var t = Float.POSITIVE_INFINITY
        var r = Float.NEGATIVE_INFINITY
        var b = Float.NEGATIVE_INFINITY
        for (c in corners) {
            l = minOf(l, c.x)
            t = minOf(t, c.y)
            r = maxOf(r, c.x)
            b = maxOf(b, c.y)
        }
        return RectF(l, t, r - l, b - t)
    }

    /** Position including shake offset and pixel snapping. */
    public fun effectivePosition(): Vec2 {
        var pos = position + shakeOffset()
        if (pixelPerfect) {
            // Snap so texels land on whole screen pixels at integer zoom.
            val step = 1f / zoom
            pos =
                Vec2(
                    floor(pos.x / step + 0.5f) * step,
                    floor(pos.y / step + 0.5f) * step,
                )
        }
        return pos
    }

    public fun worldToScreen(world: Vec2): Vec2 {
        val relative = rotate(world - effectivePosition(), -rotation)
        return Vec2(
            relative.x * zoom + viewportSize.x * 0.5f,
            relative.y * zoom + viewportSize.y * 0.5f,
        )
    }

    public fun screenToWorld(screen: Vec2): Vec2 {
        val relative =
            Vec2(
                (screen.x - viewportSize.x * 0.5f) / zoom,
                (screen.y - viewportSize.y * 0.5f) / zoom,
            )
        return rotate(relative, rotation) + effectivePosition()
    }

    /** Parallax-adjusted view rect for a layer scrolling at [factor]. */
    public fun parallaxViewRect(factor: Vec2): RectF {
        val view = viewRect()
        val shift =
            Vec2(
                position.x * (1f - factor.x),
                position.y * (1f - factor.y),
            )
        return view.translated(-shift)
    }

    /** Adds shake trauma (clamped to 1). Amplitude ~ trauma^2. */
    public fun addTrauma(amount: Float) {
        require(amount >= 0f) { "trauma amount must be >= 0" }
        trauma = minOf(1f, trauma + amount)
    }

    public fun shakeOffset(): Vec2 {
        if (trauma <= 0f) return Vec2.ZERO
        val amplitude = trauma * trauma * MAX_SHAKE_PIXELS / zoom
        // Deterministic pseudo-noise from layered sines (no RNG state).
        val t = shakeTime
        val x = sin(t * 127.1f) * 0.6f + sin(t * 311.7f + 1.3f) * 0.4f
        val y = cos(t * 149.3f + 4.1f) * 0.6f + sin(t * 271.9f) * 0.4f
        return Vec2(x * amplitude, y * amplitude)
    }

    public fun shakeRotation(): Float {
        if (trauma <= 0f) return 0f
        return sin(shakeTime * 197.3f + 2.0f) * trauma * trauma * MAX_SHAKE_ROTATION
    }

    /**
     * Advances shake decay and, when [target] is given, follow logic.
     * [follow] tunes deadzone/lookahead/smoothing; bounds clamp last.
     */
    public fun update(
        dt: Float,
        target: Vec2? = null,
        targetVelocity: Vec2 = Vec2.ZERO,
        follow: FollowSettings = FollowSettings(),
    ) {
        require(dt >= 0f) { "dt must be >= 0" }
        shakeTime += dt
        trauma = maxOf(0f, trauma - TRAUMA_DECAY * dt)
        if (target != null) updateFollow(dt, target, targetVelocity, follow)
        clampToBounds()
    }

    private fun updateFollow(
        dt: Float,
        target: Vec2,
        targetVelocity: Vec2,
        follow: FollowSettings,
    ) {
        val desired =
            target +
                Vec2(
                    targetVelocity.x * follow.lookaheadTime,
                    targetVelocity.y * follow.lookaheadTime,
                )
        val delta = desired - position
        // Deadzone: only chase the part of the delta outside the box.
        val chase =
            Vec2(
                chaseAxis(delta.x, follow.deadzone.x * 0.5f),
                chaseAxis(delta.y, follow.deadzone.y * 0.5f),
            )
        if (follow.smoothing <= 0f || dt == 0f) {
            position += chase
            followVelocity = Vec2.ZERO
            return
        }
        // Critically damped spring (smooth-damp) per axis.
        val omega = 2f / follow.smoothing
        val x = omega * dt
        val decay = 1f / (1f + x + 0.48f * x * x + 0.235f * x * x * x)
        val goal = position + chase
        val change = position - goal
        val temp = (followVelocity + change * omega) * dt
        followVelocity = (followVelocity - temp * omega) * decay
        position = goal + (change + temp) * decay
    }

    private fun chaseAxis(
        delta: Float,
        halfDeadzone: Float,
    ): Float =
        when {
            delta > halfDeadzone -> delta - halfDeadzone
            delta < -halfDeadzone -> delta + halfDeadzone
            else -> 0f
        }

    /** Keeps the view inside [bounds] on axes where the view fits. */
    public fun clampToBounds() {
        val limit = bounds ?: return
        val size = viewSize
        var x = position.x
        var y = position.y
        if (size.x <= limit.width) {
            x = x.coerceIn(limit.left + size.x * 0.5f, limit.right - size.x * 0.5f)
        } else {
            x = limit.center.x
        }
        if (size.y <= limit.height) {
            y = y.coerceIn(limit.top + size.y * 0.5f, limit.bottom - size.y * 0.5f)
        } else {
            y = limit.center.y
        }
        position = Vec2(x, y)
    }

    /** Zooms keeping the world point under [screenPoint] fixed. */
    public fun zoomAt(
        screenPoint: Vec2,
        newZoom: Float,
    ) {
        require(newZoom > 0f) { "zoom must be positive" }
        val before = screenToWorld(screenPoint)
        zoom = newZoom
        val after = screenToWorld(screenPoint)
        position += before - after
        clampToBounds()
    }

    /** Frames [rect] fully inside the viewport (with margin), centered. */
    public fun frameRect(
        rect: RectF,
        margin: Float = 0f,
    ) {
        require(rect.width > 0f && rect.height > 0f) { "rect must have positive size" }
        val zx = viewportSize.x / (rect.width + margin * 2f)
        val zy = viewportSize.y / (rect.height + margin * 2f)
        zoom = minOf(zx, zy)
        position = rect.center
    }

    public fun copy(): Camera2d {
        val clone = Camera2d(position, viewportSize, zoom, rotation)
        clone.bounds = bounds
        clone.pixelPerfect = pixelPerfect
        clone.trauma = trauma
        return clone
    }

    public companion object {
        public const val MAX_SHAKE_PIXELS: Float = 24f
        public const val MAX_SHAKE_ROTATION: Float = 0.06f
        public const val TRAUMA_DECAY: Float = 1.6f

        internal fun rotate(
            v: Vec2,
            angle: Float,
        ): Vec2 {
            if (angle == 0f) return v
            val c = cos(angle)
            val s = sin(angle)
            return Vec2(v.x * c - v.y * s, v.x * s + v.y * c)
        }
    }
}

/** Follow tuning: deadzone size, velocity lookahead, spring smoothing. */
public data class FollowSettings(
    public val deadzone: Vec2 = Vec2.ZERO,
    public val lookaheadTime: Float = 0f,
    public val smoothing: Float = 0.25f,
)

/**
 * Eased camera move between two states (cutscene pans, room transitions).
 * Sampling is a pure function of normalized time.
 */
public class CameraTween(
    public val fromPosition: Vec2,
    public val toPosition: Vec2,
    public val fromZoom: Float,
    public val toZoom: Float,
    public val duration: Float,
    public val easing: (Float) -> Float = { t -> t * t * (3f - 2f * t) },
) {
    init {
        require(duration > 0f) { "duration must be positive" }
        require(fromZoom > 0f && toZoom > 0f) { "zoom must be positive" }
    }

    public fun sample(time: Float): Pair<Vec2, Float> {
        val t = easing((time / duration).coerceIn(0f, 1f))
        val position = fromPosition.lerp(toPosition, t)
        // Geometric zoom interpolation feels uniform.
        val zoom = fromZoom * (toZoom / fromZoom).pow(t)
        return position to zoom
    }

    public fun applyTo(
        camera: Camera2d,
        time: Float,
    ) {
        val (position, zoom) = sample(time)
        camera.position = position
        camera.zoom = zoom
    }

    public fun isFinished(time: Float): Boolean = time >= duration
}

/** Named parallax layer descriptor used by scene renderers. */
public data class ParallaxLayer(
    public val name: String,
    public val factor: Vec2,
    public val repeatX: Boolean = false,
    public val repeatY: Boolean = false,
    public val layer: Int = 0,
) {
    /**
     * Tile origins needed to cover [view] with a [tileSize] repeating
     * background under this parallax factor. Deterministic order: row-major.
     */
    public fun repeatOrigins(
        view: RectF,
        cameraPosition: Vec2,
        tileSize: Vec2,
    ): List<Vec2> {
        require(tileSize.x > 0f && tileSize.y > 0f) { "tile size must be positive" }
        val shift =
            Vec2(
                cameraPosition.x * (1f - factor.x),
                cameraPosition.y * (1f - factor.y),
            )
        val sampled = view.translated(-shift)
        val startX = if (repeatX) floor(sampled.left / tileSize.x) * tileSize.x else 0f
        val startY = if (repeatY) floor(sampled.top / tileSize.y) * tileSize.y else 0f
        val endX = if (repeatX) sampled.right else startX + tileSize.x
        val endY = if (repeatY) sampled.bottom else startY + tileSize.y
        val origins = mutableListOf<Vec2>()
        var y = startY
        while (y < endY) {
            var x = startX
            while (x < endX) {
                origins.add(Vec2(x + shift.x, y + shift.y))
                x += tileSize.x
            }
            y += tileSize.y
        }
        return origins
    }
}

/** Distance-based zoom helper: fit two points (versus / co-op cameras). */
public object CameraFraming {
    public fun zoomToFit(
        points: List<Vec2>,
        viewportSize: Vec2,
        margin: Float,
        minZoom: Float,
        maxZoom: Float,
    ): Pair<Vec2, Float> {
        require(points.isNotEmpty()) { "need at least one point" }
        require(minZoom > 0f && maxZoom >= minZoom) { "invalid zoom range" }
        var l = Float.POSITIVE_INFINITY
        var t = Float.POSITIVE_INFINITY
        var r = Float.NEGATIVE_INFINITY
        var b = Float.NEGATIVE_INFINITY
        for (p in points) {
            l = minOf(l, p.x)
            t = minOf(t, p.y)
            r = maxOf(r, p.x)
            b = maxOf(b, p.y)
        }
        val center = Vec2((l + r) * 0.5f, (t + b) * 0.5f)
        val width = maxOf(r - l + margin * 2f, 1f)
        val height = maxOf(b - t + margin * 2f, 1f)
        val zoom = minOf(viewportSize.x / width, viewportSize.y / height)
        return center to zoom.coerceIn(minZoom, maxZoom)
    }

    /** Length of the shake-free path between two camera positions. */
    public fun panDistance(
        a: Vec2,
        b: Vec2,
    ): Float = sqrt((b.x - a.x) * (b.x - a.x) + (b.y - a.y) * (b.y - a.y))

    public fun isVisible(
        camera: Camera2d,
        rect: RectF,
        margin: Float = 0f,
    ): Boolean = camera.viewRect().inflated(abs(margin)).intersects(rect)
}
