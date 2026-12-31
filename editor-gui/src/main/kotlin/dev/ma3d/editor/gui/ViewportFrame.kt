package dev.ma3d.editor.gui

import dev.ma3d.core.SceneNode
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Embedded-viewport frame bridge.
 *
 * The editor viewport used to draw a software wireframe directly on a
 * Compose Canvas. Wave 4 turns it into a real embedded renderer surface:
 * the viewport asks a [ViewportFrameSource] for rendered frames and blits
 * the returned RGBA pixels, then draws editor chrome (gizmos, selection
 * outlines, labels, stats) projected OVER the frame.
 *
 * The source is an interface on purpose. This module must not depend on
 * the LWJGL GPU backend (that lane owns gpu-lwjgl and its natives), so the
 * integrator connects the real GPU renderer by implementing
 * [ViewportFrameSource] over the offscreen renderer + readback and handing
 * it to [EditorGuiState]. Until then — and in headless captures/tests —
 * [SoftwareFrameSource] renders the same scene snapshot with a small
 * deterministic CPU rasterizer (filled, depth-tested, flat-shaded boxes on
 * a ground grid), which is also the fallback when no GPU is present.
 *
 * Contract for implementers:
 * - [ViewportFrameSource.render] receives an immutable snapshot request
 *   (camera, physical pixel size, DPI scale, node boxes) and returns one
 *   complete frame. It may be called on the UI thread; keep it bounded.
 * - Pixels are tightly packed RGBA8, top row first, [RenderedFrame.stride]
 *   bytes per row (>= width*4; padding is allowed for GPU readback rows).
 * - Frames carry a monotonically increasing sequence and the request id
 *   they answer, so the mailbox can drop stale frames after a resize.
 */

/** Pixel layout of a rendered frame. RGBA is the bridge's canonical form. */
public enum class FramePixelFormat(
    public val bytesPerPixel: Int,
) {
    RGBA8(4),
    BGRA8(4),
    RGB8(3),
}

/** One node box in a frame request: everything a renderer needs, no scene refs. */
public data class FrameNodeBox(
    public val name: String,
    public val worldTransform: Transform,
    public val selected: Boolean,
    public val primary: Boolean,
    public val depth: Int,
    /** Base colour hint as packed ARGB; renderers may shade from it. */
    public val colorArgb: Int,
    /** True for fog/trigger volumes: render translucent, after opaques. */
    public val isVolume: Boolean = false,
)

/**
 * Immutable render request: one viewport state at one physical size.
 * [requestId] increases per request; [sceneRevision] lets a source skip
 * re-uploading unchanged scene data.
 */
public data class ViewportFrameRequest(
    public val requestId: Long,
    public val sceneRevision: Int,
    public val camera: OrbitCamera,
    public val widthPx: Int,
    public val heightPx: Int,
    public val densityScale: Float,
    public val nodes: List<FrameNodeBox>,
    public val showGrid: Boolean,
    public val playing: Boolean,
) {
    init {
        require(widthPx > 0 && heightPx > 0) { "frame size must be positive" }
        require(densityScale > 0f) { "density scale must be positive" }
    }

    /** Logical (dp) width the physical pixels correspond to. */
    public val widthDp: Float
        get() = widthPx / densityScale

    /** Logical (dp) height the physical pixels correspond to. */
    public val heightDp: Float
        get() = heightPx / densityScale
}

/** Timing/counts a frame source reports with each frame. */
public data class FrameRenderStats(
    public val renderMillis: Double,
    public val drawCalls: Int = 0,
    public val triangles: Int = 0,
    public val sourceName: String = "unknown",
) {
    init {
        require(renderMillis >= 0.0) { "renderMillis must be >= 0" }
    }
}

/**
 * One rendered frame: RGBA8 pixels plus provenance. The pixel array is
 * owned by the frame; sources must not reuse/mutate it after returning.
 */
public class RenderedFrame(
    public val requestId: Long,
    public val sequence: Long,
    public val widthPx: Int,
    public val heightPx: Int,
    public val pixels: ByteArray,
    public val stride: Int = widthPx * 4,
    public val format: FramePixelFormat = FramePixelFormat.RGBA8,
    public val stats: FrameRenderStats = FrameRenderStats(0.0),
) {
    init {
        require(widthPx > 0 && heightPx > 0) { "frame size must be positive" }
        require(stride >= widthPx * format.bytesPerPixel) { "stride smaller than one row" }
        require(pixels.size >= stride * (heightPx - 1) + widthPx * format.bytesPerPixel) {
            "pixel buffer too small for ${widthPx}x$heightPx stride $stride"
        }
    }

    /** Packed ARGB at ([x], [y]), converting from the frame's format. */
    public fun argbAt(
        x: Int,
        y: Int,
    ): Int {
        require(x in 0 until widthPx && y in 0 until heightPx) {
            "pixel ($x,$y) outside ${widthPx}x$heightPx"
        }
        val offset = y * stride + x * format.bytesPerPixel
        val first = pixels[offset].toInt() and 0xFF
        val second = pixels[offset + 1].toInt() and 0xFF
        val third = pixels[offset + 2].toInt() and 0xFF
        val alpha =
            if (format.bytesPerPixel == 4) pixels[offset + 3].toInt() and 0xFF else 255
        val (r, g, b) =
            when (format) {
                FramePixelFormat.RGBA8, FramePixelFormat.RGB8 -> Triple(first, second, third)
                FramePixelFormat.BGRA8 -> Triple(third, second, first)
            }
        return (alpha shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** Tightly packed RGBA8 copy (converts format, strips stride padding). */
    public fun toRgbaBytes(): ByteArray {
        if (format == FramePixelFormat.RGBA8 && stride == widthPx * 4) {
            return pixels.copyOf(widthPx * heightPx * 4)
        }
        val out = ByteArray(widthPx * heightPx * 4)
        for (y in 0 until heightPx) {
            for (x in 0 until widthPx) {
                val argb = argbAt(x, y)
                val offset = (y * widthPx + x) * 4
                out[offset] = (argb shr 16).toByte()
                out[offset + 1] = (argb shr 8).toByte()
                out[offset + 2] = argb.toByte()
                out[offset + 3] = (argb shr 24).toByte()
            }
        }
        return out
    }

    /** FNV-1a checksum over the visible pixels (stride padding excluded). */
    public fun checksum(): Long {
        var hash = -3750763034362895579L
        val rowBytes = widthPx * format.bytesPerPixel
        for (y in 0 until heightPx) {
            val rowStart = y * stride
            for (i in 0 until rowBytes) {
                hash = hash xor (pixels[rowStart + i].toLong() and 0xFF)
                hash *= 1099511628211L
            }
        }
        return hash
    }

    /** Fraction of pixels that differ from [other] (same size), 0..1. */
    public fun differenceRatio(other: RenderedFrame): Float {
        require(other.widthPx == widthPx && other.heightPx == heightPx) {
            "cannot diff ${widthPx}x$heightPx against ${other.widthPx}x${other.heightPx}"
        }
        var different = 0
        for (y in 0 until heightPx) {
            for (x in 0 until widthPx) {
                if (argbAt(x, y) != other.argbAt(x, y)) different++
            }
        }
        return different.toFloat() / (widthPx * heightPx)
    }
}

/**
 * Source of rendered viewport frames. The GPU lane implements this over
 * the LWJGL offscreen renderer; [SoftwareFrameSource] is the deterministic
 * CPU fallback used by captures, tests and GPU-less machines.
 */
public interface ViewportFrameSource {
    /** Human-readable source name for the stats overlay (`gpu-lwjgl`, …). */
    public val name: String

    /** True when frames come from a real GPU renderer. */
    public val isGpu: Boolean

    /** Renders one frame answering [request]. */
    public fun render(request: ViewportFrameRequest): RenderedFrame

    /** Releases renderer resources. Default: nothing to release. */
    public fun close() {
        // Most sources hold no native resources.
    }
}

/**
 * Logical-to-physical viewport sizing: DPI scaling, render-scale quality
 * factor, and hard caps so a 5K window does not allocate unbounded frames.
 */
public object ViewportSizing {
    public const val MAX_FRAME_WIDTH: Int = 3840
    public const val MAX_FRAME_HEIGHT: Int = 2160
    public const val MIN_FRAME_WIDTH: Int = 64
    public const val MIN_FRAME_HEIGHT: Int = 48

    /** Physical frame size for a logical viewport of [widthDp]x[heightDp]. */
    public data class PhysicalSize(
        public val widthPx: Int,
        public val heightPx: Int,
        public val effectiveScale: Float,
    )

    /**
     * Computes the frame size: logical size × density × renderScale,
     * clamped to the caps while preserving aspect ratio.
     */
    public fun physicalSize(
        widthDp: Float,
        heightDp: Float,
        densityScale: Float,
        renderScale: Float = 1f,
    ): PhysicalSize {
        require(widthDp > 0f && heightDp > 0f) { "viewport logical size must be positive" }
        require(densityScale > 0f && renderScale > 0f) { "scales must be positive" }
        var scale = densityScale * renderScale
        var width = (widthDp * scale).roundToInt()
        var height = (heightDp * scale).roundToInt()
        if (width > MAX_FRAME_WIDTH || height > MAX_FRAME_HEIGHT) {
            val shrink =
                min(
                    MAX_FRAME_WIDTH.toFloat() / width,
                    MAX_FRAME_HEIGHT.toFloat() / height,
                )
            width = (width * shrink).roundToInt()
            height = (height * shrink).roundToInt()
            scale *= shrink
        }
        width = width.coerceAtLeast(MIN_FRAME_WIDTH)
        height = height.coerceAtLeast(MIN_FRAME_HEIGHT)
        return PhysicalSize(width, height, scale)
    }

    /**
     * Rectangle (in logical dp) where a frame of [frameWidthPx]x[frameHeightPx]
     * is drawn inside a [widthDp]x[heightDp] viewport, preserving aspect
     * (letterbox). Returns (x, y, width, height).
     */
    public fun fitRect(
        widthDp: Float,
        heightDp: Float,
        frameWidthPx: Int,
        frameHeightPx: Int,
    ): FloatArray {
        require(widthDp > 0f && heightDp > 0f) { "viewport size must be positive" }
        require(frameWidthPx > 0 && frameHeightPx > 0) { "frame size must be positive" }
        val frameAspect = frameWidthPx.toFloat() / frameHeightPx
        val viewAspect = widthDp / heightDp
        return if (frameAspect > viewAspect) {
            val height = widthDp / frameAspect
            floatArrayOf(0f, (heightDp - height) / 2f, widthDp, height)
        } else {
            val width = heightDp * frameAspect
            floatArrayOf((widthDp - width) / 2f, 0f, width, heightDp)
        }
    }
}

/**
 * Latest-frame mailbox between the frame source and the composable.
 * Resize/DPI changes mark the current frame stale (it is still drawn,
 * stretched, until the replacement arrives — no black flash), frames
 * answering superseded requests are dropped and counted, and frame-time
 * history feeds the stats overlay and the frame profiler panel.
 */
public class FrameMailbox(
    public val historyCapacity: Int = 240,
) {
    private val frameTimes: ArrayDeque<Double> = ArrayDeque()

    /** Most recent accepted frame, or null before the first render. */
    public var latest: RenderedFrame? = null
        private set

    /** Request id the viewport is currently waiting on. */
    public var pendingRequestId: Long = 0L
        private set

    /** Physical size the viewport currently wants. */
    public var wantedWidthPx: Int = 0
        private set
    public var wantedHeightPx: Int = 0
        private set

    /** Frames dropped because a newer request superseded them. */
    public var droppedStaleFrames: Int = 0
        private set

    /** Total accepted frames. */
    public var acceptedFrames: Long = 0L
        private set

    private var nextRequestId: Long = 1L

    init {
        require(historyCapacity >= 8) { "history capacity must be >= 8" }
    }

    /**
     * Registers a new wanted size and returns the request id to render.
     * Same-size requests still get a fresh id (scene may have changed).
     */
    public fun beginRequest(
        widthPx: Int,
        heightPx: Int,
    ): Long {
        require(widthPx > 0 && heightPx > 0) { "wanted size must be positive" }
        wantedWidthPx = widthPx
        wantedHeightPx = heightPx
        pendingRequestId = nextRequestId++
        return pendingRequestId
    }

    /**
     * Offers a rendered frame. Accepted when it answers the pending
     * request (or any request when nothing is pending); older frames are
     * dropped as stale. Returns true when accepted.
     */
    public fun offer(frame: RenderedFrame): Boolean {
        if (pendingRequestId != 0L && frame.requestId < pendingRequestId) {
            droppedStaleFrames++
            return false
        }
        latest = frame
        acceptedFrames++
        frameTimes.addLast(frame.stats.renderMillis)
        while (frameTimes.size > historyCapacity) frameTimes.removeFirst()
        if (frame.requestId == pendingRequestId) {
            pendingRequestId = 0L
        }
        return true
    }

    /** True when the latest frame no longer matches the wanted size. */
    public val isStaleSize: Boolean
        get() {
            val frame = latest ?: return wantedWidthPx > 0
            return frame.widthPx != wantedWidthPx || frame.heightPx != wantedHeightPx
        }

    /** True while a request is outstanding. */
    public val isWaiting: Boolean
        get() = pendingRequestId != 0L

    /** Recorded render times, oldest first. */
    public fun frameTimes(): List<Double> = frameTimes.toList()

    /** Clears frame and history (source switch, scene close). */
    public fun reset() {
        latest = null
        pendingRequestId = 0L
        wantedWidthPx = 0
        wantedHeightPx = 0
        droppedStaleFrames = 0
        acceptedFrames = 0L
        frameTimes.clear()
    }
}

/** Rolling frame-time statistics with budget verdicts. */
public object FrameTimeStats {
    /** Summary of a frame-time window. */
    public data class Summary(
        public val count: Int,
        public val meanMillis: Double,
        public val medianMillis: Double,
        public val p95Millis: Double,
        public val p99Millis: Double,
        public val maxMillis: Double,
        public val fpsAtMean: Double,
        public val onePercentLowFps: Double,
    )

    /** Summarises [timesMillis]; empty input gives zeros. */
    public fun summarize(timesMillis: List<Double>): Summary {
        if (timesMillis.isEmpty()) {
            return Summary(0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        }
        val sorted = timesMillis.sorted()
        val mean = timesMillis.average()

        fun percentile(fraction: Double): Double {
            val index = (fraction * (sorted.size - 1)).roundToInt().coerceIn(0, sorted.lastIndex)
            return sorted[index]
        }
        val p99 = percentile(0.99)
        return Summary(
            count = timesMillis.size,
            meanMillis = mean,
            medianMillis = percentile(0.5),
            p95Millis = percentile(0.95),
            p99Millis = p99,
            maxMillis = sorted.last(),
            fpsAtMean = if (mean > 0.0) 1000.0 / mean else 0.0,
            onePercentLowFps = if (p99 > 0.0) 1000.0 / p99 else 0.0,
        )
    }

    /** How a frame time sits against a budget (16.7 ms = 60 fps default). */
    public enum class BudgetVerdict {
        COMFORTABLE,
        WITHIN_BUDGET,
        OVER_BUDGET,
        SEVERE,
    }

    /** Verdict for [millis] against [budgetMillis]. */
    public fun verdict(
        millis: Double,
        budgetMillis: Double = 1000.0 / 60.0,
    ): BudgetVerdict {
        require(budgetMillis > 0.0) { "budget must be positive" }
        return when {
            millis <= budgetMillis * 0.6 -> BudgetVerdict.COMFORTABLE
            millis <= budgetMillis -> BudgetVerdict.WITHIN_BUDGET
            millis <= budgetMillis * 2.0 -> BudgetVerdict.OVER_BUDGET
            else -> BudgetVerdict.SEVERE
        }
    }

    /** Frames in [timesMillis] that exceeded [budgetMillis] (hitches). */
    public fun hitchCount(
        timesMillis: List<Double>,
        budgetMillis: Double = 1000.0 / 60.0,
    ): Int = timesMillis.count { it > budgetMillis }
}

/**
 * Builds the node-box snapshot for a frame request from the live scene.
 * Colours are a stable hash of the node name (same node, same colour,
 * every run) with selection overrides, so the software renderer and a GPU
 * debug view agree on identity colours.
 */
public fun frameNodeBoxes(
    root: SceneNode,
    selection: List<SceneNode>,
): List<FrameNodeBox> {
    val primary = selection.lastOrNull()
    val boxes = mutableListOf<FrameNodeBox>()
    root.walk { node, depth ->
        if (node === root) return@walk
        val isPrimary = node === primary
        val isSelected = selection.any { it === node }
        boxes +=
            FrameNodeBox(
                name = node.name,
                worldTransform = node.worldTransform(),
                selected = isSelected,
                primary = isPrimary,
                depth = depth,
                colorArgb = nodeColorArgb(node.name, isSelected, isPrimary),
                isVolume = node.name.contains("Volume"),
            )
    }
    return boxes
}

/** Stable identity colour for a node name, selection-tinted. */
public fun nodeColorArgb(
    name: String,
    selected: Boolean = false,
    primary: Boolean = false,
): Int {
    if (primary) return 0xFFF0A840.toInt()
    if (selected) return 0xFFE8C468.toInt()
    var hash = 0
    for (char in name) {
        hash = hash * 31 + char.code
    }
    // Muted, varied hues: keep channels in a readable mid range.
    val r = 90 + abs(hash % 110)
    val g = 90 + abs((hash / 7) % 110)
    val b = 110 + abs((hash / 13) % 110)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

/**
 * Deterministic CPU frame source: rasterizes node boxes as flat-shaded,
 * depth-tested solids over a gradient sky and ground grid. This is the
 * fallback renderer (no GPU) and the capture/test source — same request,
 * same pixels, every run. It is intentionally a real rasterizer (triangle
 * fill with barycentric depth), not a placeholder gradient, so embedded
 * viewport captures prove the whole bridge end to end.
 */
private class RasterTarget(
    val width: Int,
    val height: Int,
) {
    val pixels: ByteArray = ByteArray(width * height * 4)
    val depth: FloatArray = FloatArray(width * height) { Float.POSITIVE_INFINITY }
}

public class SoftwareFrameSource : ViewportFrameSource {
    override val name: String = "software-rasterizer"
    override val isGpu: Boolean = false

    private var sequence: Long = 0L

    override fun render(request: ViewportFrameRequest): RenderedFrame {
        val started = System.nanoTime()
        val width = request.widthPx
        val height = request.heightPx
        val target = RasterTarget(width, height)
        val pixels = target.pixels
        paintSky(pixels, width, height, request.playing)
        val projector = Projector(request.camera, width.toFloat(), height.toFloat())
        var triangles = 0
        if (request.showGrid) {
            triangles += rasterizeGround(projector, target)
        }
        // Far-to-near is unnecessary with a depth buffer, but stable order
        // keeps equal-depth ties deterministic.
        val ordered =
            request.nodes.sortedByDescending { box ->
                projector.project(box.worldTransform.position).depth
            }
        for (box in ordered.filter { !it.isVolume }) {
            triangles += rasterizeBox(projector, box, target, blend = 1f)
        }
        for (box in ordered.filter { it.isVolume }) {
            triangles += rasterizeBox(projector, box, target, blend = 0.22f)
        }
        sequence++
        val millis = (System.nanoTime() - started) / 1_000_000.0
        return RenderedFrame(
            requestId = request.requestId,
            sequence = sequence,
            widthPx = width,
            heightPx = height,
            pixels = pixels,
            stats =
                FrameRenderStats(
                    renderMillis = millis,
                    drawCalls = ordered.size + if (request.showGrid) 1 else 0,
                    triangles = triangles,
                    sourceName = name,
                ),
        )
    }

    private fun paintSky(
        pixels: ByteArray,
        width: Int,
        height: Int,
        playing: Boolean,
    ) {
        val topR = if (playing) 24 else 18
        val topG = if (playing) 42 else 26
        val topB = if (playing) 38 else 40
        val bottomR = 10
        val bottomG = 13
        val bottomB = 18
        for (y in 0 until height) {
            val t = if (height <= 1) 0f else y.toFloat() / (height - 1)
            val r = (topR + (bottomR - topR) * t).roundToInt()
            val g = (topG + (bottomG - topG) * t).roundToInt()
            val b = (topB + (bottomB - topB) * t).roundToInt()
            var offset = y * width * 4
            for (x in 0 until width) {
                pixels[offset] = r.toByte()
                pixels[offset + 1] = g.toByte()
                pixels[offset + 2] = b.toByte()
                pixels[offset + 3] = 255.toByte()
                offset += 4
            }
        }
    }

    private fun rasterizeGround(
        projector: Projector,
        target: RasterTarget,
    ): Int {
        // Ground plane as two big triangles, then grid lines darkened into
        // the shaded pixels by world-space fract — a shader in miniature.
        val extent = 14f
        val corners =
            listOf(
                Vec3(-extent, 0f, -extent),
                Vec3(extent, 0f, -extent),
                Vec3(extent, 0f, extent),
                Vec3(-extent, 0f, extent),
            )
        var drawn = 0
        for ((a, b, c) in listOf(Triple(0, 2, 1), Triple(0, 3, 2))) {
            drawn +=
                rasterizeTriangle(
                    projector,
                    corners[a],
                    corners[b],
                    corners[c],
                    target,
                    worldShade = true,
                ) { world ->
                    val gridX = abs(world.x - kotlin.math.round(world.x))
                    val gridZ = abs(world.z - kotlin.math.round(world.z))
                    val onLine = min(gridX, gridZ) < 0.035f
                    val major =
                        abs(world.x % 4f) < 0.05f || abs(world.z % 4f) < 0.05f
                    when {
                        onLine && major -> 0xFF3A4658.toInt()
                        onLine -> 0xFF27303E.toInt()
                        else -> 0xFF1B222D.toInt()
                    }
                }
        }
        return drawn
    }

    private fun rasterizeBox(
        projector: Projector,
        box: FrameNodeBox,
        target: RasterTarget,
        blend: Float,
    ): Int {
        val corners = cubeCorners().map { corner -> box.worldTransform.transformPoint(corner) }
        val lightDirection = Vec3(0.45f, 0.8f, 0.35f).normalized()
        var drawn = 0
        for ((indices, normal) in BOX_FACES) {
            val worldNormal =
                box.worldTransform.rotation
                    .rotate(normal)
                    .normalized()
            val diffuse = max(0f, worldNormal.dot(lightDirection))
            val shade = 0.35f + 0.65f * diffuse
            val argb = shadeArgb(box.colorArgb, shade)
            val (a, b, c, d) = indices
            drawn +=
                rasterizeTriangle(
                    projector,
                    corners[a],
                    corners[b],
                    corners[c],
                    target,
                    blend,
                ) { argb }
            drawn +=
                rasterizeTriangle(
                    projector,
                    corners[a],
                    corners[c],
                    corners[d],
                    target,
                    blend,
                ) { argb }
        }
        return drawn
    }

    /**
     * Fills one world-space triangle with depth testing. [shade] receives
     * the barycentrically interpolated world position per pixel.
     */
    private fun rasterizeTriangle(
        projector: Projector,
        a: Vec3,
        b: Vec3,
        c: Vec3,
        target: RasterTarget,
        blend: Float = 1f,
        worldShade: Boolean = false,
        shade: (Vec3) -> Int,
    ): Int {
        val pixels = target.pixels
        val depth = target.depth
        val width = target.width
        val height = target.height
        val pa = projector.project(a)
        val pb = projector.project(b)
        val pc = projector.project(c)
        if (!pa.inFront || !pb.inFront || !pc.inFront) return 0
        val minX = max(0, min(pa.x, min(pb.x, pc.x)).toInt())
        val maxX = min(width - 1, max(pa.x, max(pb.x, pc.x)).toInt())
        val minY = max(0, min(pa.y, min(pb.y, pc.y)).toInt())
        val maxY = min(height - 1, max(pa.y, max(pb.y, pc.y)).toInt())
        if (minX > maxX || minY > maxY) return 0
        val denominator =
            (pb.y - pc.y) * (pa.x - pc.x) + (pc.x - pb.x) * (pa.y - pc.y)
        if (abs(denominator) < 1e-9f) return 0
        for (y in minY..maxY) {
            for (x in minX..maxX) {
                val px = x + 0.5f
                val py = y + 0.5f
                val w0 = ((pb.y - pc.y) * (px - pc.x) + (pc.x - pb.x) * (py - pc.y)) / denominator
                val w1 = ((pc.y - pa.y) * (px - pc.x) + (pa.x - pc.x) * (py - pc.y)) / denominator
                val w2 = 1f - w0 - w1
                if (w0 < 0f || w1 < 0f || w2 < 0f) continue
                // Perspective-correct interpolation via 1/depth weights.
                val invDepth = w0 / pa.depth + w1 / pb.depth + w2 / pc.depth
                if (invDepth <= 0f) continue
                val pixelDepth = 1f / invDepth
                val index = y * width + x
                if (pixelDepth >= depth[index]) continue
                if (blend >= 1f) depth[index] = pixelDepth
                // Only the ground shader needs the interpolated world
                // position; flat-shaded boxes skip the allocation.
                val world =
                    if (worldShade) {
                        Vec3(
                            (w0 * a.x / pa.depth + w1 * b.x / pb.depth + w2 * c.x / pc.depth) / invDepth,
                            (w0 * a.y / pa.depth + w1 * b.y / pb.depth + w2 * c.y / pc.depth) / invDepth,
                            (w0 * a.z / pa.depth + w1 * b.z / pb.depth + w2 * c.z / pc.depth) / invDepth,
                        )
                    } else {
                        Vec3.ZERO
                    }
                val argb = shade(world)
                val offset = index * 4
                if (blend >= 1f) {
                    pixels[offset] = (argb shr 16).toByte()
                    pixels[offset + 1] = (argb shr 8).toByte()
                    pixels[offset + 2] = argb.toByte()
                    pixels[offset + 3] = (argb shr 24).toByte()
                } else {
                    val keep = 1f - blend
                    pixels[offset] =
                        (
                            ((argb shr 16) and 0xFF) * blend +
                                (pixels[offset].toInt() and 0xFF) * keep
                        ).roundToInt().toByte()
                    pixels[offset + 1] =
                        (
                            ((argb shr 8) and 0xFF) * blend +
                                (pixels[offset + 1].toInt() and 0xFF) * keep
                        ).roundToInt().toByte()
                    pixels[offset + 2] =
                        (
                            (argb and 0xFF) * blend +
                                (pixels[offset + 2].toInt() and 0xFF) * keep
                        ).roundToInt().toByte()
                    pixels[offset + 3] = 255.toByte()
                }
            }
        }
        return 1
    }

    private fun shadeArgb(
        argb: Int,
        shade: Float,
    ): Int {
        val r = (((argb shr 16) and 0xFF) * shade).roundToInt().coerceIn(0, 255)
        val g = (((argb shr 8) and 0xFF) * shade).roundToInt().coerceIn(0, 255)
        val b = ((argb and 0xFF) * shade).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private companion object {
        // Cube faces over cubeCorners() indices with outward normals.
        val BOX_FACES: List<Pair<IntArray, Vec3>> =
            listOf(
                intArrayOf(0, 1, 2, 3) to Vec3(0f, 0f, -1f),
                intArrayOf(5, 4, 7, 6) to Vec3(0f, 0f, 1f),
                intArrayOf(4, 0, 3, 7) to Vec3(-1f, 0f, 0f),
                intArrayOf(1, 5, 6, 2) to Vec3(1f, 0f, 0f),
                intArrayOf(3, 2, 6, 7) to Vec3(0f, 1f, 0f),
                intArrayOf(4, 5, 1, 0) to Vec3(0f, -1f, 0f),
            )
    }
}
