package dev.ma3d.render

import dev.ma3d.math.Aabb2
import dev.ma3d.math.Vec2
import kotlin.math.cos
import kotlin.math.sin

/*
 * First-class 2D pipeline core: sprites, dynamic texture atlas, batching.
 *
 * Coordinate convention for the whole 2D stack: world space is Y-down
 * (screen-like), units are world units (typically pixels at zoom 1), angles
 * are radians clockwise-positive because Y points down. Everything here is
 * CPU-side and deterministic: the same sequence of draws always produces the
 * same vertex/index buffers, so a GPU backend (or the software rasterizer in
 * [SoftwareRenderer2d]) can consume them unchanged and golden tests can hash
 * them.
 */

/** Axis-aligned rectangle in float space (x, y = top-left corner). */
public data class RectF(
    public val x: Float,
    public val y: Float,
    public val width: Float,
    public val height: Float,
) {
    init {
        require(width >= 0f && height >= 0f) { "RectF size must be >= 0, got ${width}x$height" }
        require(x.isFinite() && y.isFinite() && width.isFinite() && height.isFinite()) {
            "RectF components must be finite"
        }
    }

    public val left: Float get() = x
    public val top: Float get() = y
    public val right: Float get() = x + width
    public val bottom: Float get() = y + height
    public val center: Vec2 get() = Vec2(x + width * 0.5f, y + height * 0.5f)
    public val size: Vec2 get() = Vec2(width, height)
    public val isEmpty: Boolean get() = width == 0f || height == 0f

    public fun contains(point: Vec2): Boolean = point.x >= left && point.x < right && point.y >= top && point.y < bottom

    public fun intersects(other: RectF): Boolean = left < other.right && right > other.left && top < other.bottom && bottom > other.top

    public fun intersection(other: RectF): RectF? {
        val l = maxOf(left, other.left)
        val t = maxOf(top, other.top)
        val r = minOf(right, other.right)
        val b = minOf(bottom, other.bottom)
        return if (r <= l || b <= t) null else RectF(l, t, r - l, b - t)
    }

    public fun union(other: RectF): RectF {
        val l = minOf(left, other.left)
        val t = minOf(top, other.top)
        return RectF(l, t, maxOf(right, other.right) - l, maxOf(bottom, other.bottom) - t)
    }

    public fun inflated(amount: Float): RectF = RectF(x - amount, y - amount, width + amount * 2f, height + amount * 2f)

    public fun translated(delta: Vec2): RectF = RectF(x + delta.x, y + delta.y, width, height)

    public fun toAabb(): Aabb2 = Aabb2(Vec2(left, top), Vec2(right, bottom))

    public companion object {
        public val EMPTY: RectF = RectF(0f, 0f, 0f, 0f)

        public fun fromCorners(
            a: Vec2,
            b: Vec2,
        ): RectF =
            RectF(
                minOf(a.x, b.x),
                minOf(a.y, b.y),
                kotlin.math.abs(b.x - a.x),
                kotlin.math.abs(b.y - a.y),
            )
    }
}

/** Integer pixel rectangle (atlas regions, tile cells). */
public data class RectI(
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
) {
    init {
        require(width >= 0 && height >= 0) { "RectI size must be >= 0, got ${width}x$height" }
    }

    public val right: Int get() = x + width
    public val bottom: Int get() = y + height
    public val area: Int get() = width * height
    public val isEmpty: Boolean get() = width == 0 || height == 0

    public fun contains(
        px: Int,
        py: Int,
    ): Boolean = px in x until right && py in y until bottom

    public fun intersects(other: RectI): Boolean = x < other.right && right > other.x && y < other.bottom && bottom > other.y

    public fun inflated(amount: Int): RectI = RectI(x - amount, y - amount, width + amount * 2, height + amount * 2)

    public fun toRectF(): RectF = RectF(x.toFloat(), y.toFloat(), width.toFloat(), height.toFloat())
}

/** Opaque texture handle for the 2D pipeline. Id 0 is reserved for "white pixel". */
public data class TextureId(
    public val value: Int,
) {
    init {
        require(value >= 0) { "TextureId must be >= 0" }
    }

    public companion object {
        public val WHITE: TextureId = TextureId(0)
    }
}

/** How a sprite's pixels combine with the framebuffer. */
public enum class BlendMode {
    /** src.rgb * src.a + dst.rgb * (1 - src.a); the default. */
    ALPHA,

    /** src.rgb * src.a + dst.rgb; glows, fire, light shafts. */
    ADDITIVE,

    /** src.rgb * dst.rgb; shadows, tinted overlays. */
    MULTIPLY,

    /** 1 - (1 - src)(1 - dst); soft glow. */
    SCREEN,

    /** Replace destination outright (opaque, ignores alpha). */
    OPAQUE,

    /** Erase: dst.a *= (1 - src.a), color untouched. */
    ERASE,
}

/** Texture filtering requested for a draw. Pixel-art games use [NEAREST]. */
public enum class FilterMode { NEAREST, LINEAR }

/**
 * A rectangular region of a texture, in pixels, with normalized UVs derived
 * from the owning texture size. [trimOffset]/[sourceSize] carry atlas
 * trimming metadata so a trimmed sprite still anchors like the original.
 */
public data class SpriteRegion(
    public val texture: TextureId,
    public val rect: RectI,
    public val textureWidth: Int,
    public val textureHeight: Int,
    public val trimOffset: Vec2 = Vec2.ZERO,
    public val sourceSize: Vec2 = Vec2(rect.width.toFloat(), rect.height.toFloat()),
) {
    init {
        require(textureWidth > 0 && textureHeight > 0) { "texture size must be positive" }
        require(rect.right <= textureWidth && rect.bottom <= textureHeight) {
            "region $rect escapes ${textureWidth}x$textureHeight texture"
        }
    }

    public val uvMin: Vec2
        get() = Vec2(rect.x.toFloat() / textureWidth, rect.y.toFloat() / textureHeight)
    public val uvMax: Vec2
        get() = Vec2(rect.right.toFloat() / textureWidth, rect.bottom.toFloat() / textureHeight)
    public val pixelSize: Vec2 get() = Vec2(rect.width.toFloat(), rect.height.toFloat())
}

/**
 * One sprite draw request. [position] is where [pivot] (normalized 0..1 over
 * the source sprite) lands in world space; rotation is around the pivot.
 * [layer] + [orderInLayer] define painter order; [ySort] optionally folds
 * the world Y into the order for top-down games.
 */
public data class SpriteDraw(
    public val region: SpriteRegion,
    public val position: Vec2,
    public val size: Vec2 = region.sourceSize,
    public val pivot: Vec2 = Vec2(0.5f, 0.5f),
    public val rotation: Float = 0f,
    public val tint: Color = Color.WHITE,
    public val flipX: Boolean = false,
    public val flipY: Boolean = false,
    public val layer: Int = 0,
    public val orderInLayer: Int = 0,
    public val ySort: Boolean = false,
    public val blend: BlendMode = BlendMode.ALPHA,
    public val filter: FilterMode = FilterMode.NEAREST,
) {
    init {
        require(size.x >= 0f && size.y >= 0f) { "sprite size must be >= 0" }
        require(position.isFinite() && size.isFinite() && rotation.isFinite()) {
            "sprite transform must be finite"
        }
    }

    /** Effective sort depth: layer dominates, then order, then optional Y. */
    public fun sortDepth(): Float {
        val base = layer * 1_000_000f + orderInLayer
        return if (ySort) base + position.y.coerceIn(-9999f, 9999f) * 0.01f else base
    }

    /** World-space corners in TL, TR, BR, BL order, rotation applied. */
    public fun corners(): List<Vec2> {
        val scaleX = if (sourceWidth() == 0f) 0f else size.x / sourceWidth()
        val scaleY = if (sourceHeight() == 0f) 0f else size.y / sourceHeight()
        val ox = region.trimOffset.x * scaleX
        val oy = region.trimOffset.y * scaleY
        val w = region.rect.width * scaleX
        val h = region.rect.height * scaleY
        val px = pivot.x * size.x
        val py = pivot.y * size.y
        val local =
            listOf(
                Vec2(ox - px, oy - py),
                Vec2(ox + w - px, oy - py),
                Vec2(ox + w - px, oy + h - py),
                Vec2(ox - px, oy + h - py),
            )
        if (rotation == 0f) return local.map { it + position }
        val c = cos(rotation)
        val s = sin(rotation)
        return local.map { p ->
            position + Vec2(p.x * c - p.y * s, p.x * s + p.y * c)
        }
    }

    public fun bounds(): RectF {
        val cs = corners()
        var l = Float.POSITIVE_INFINITY
        var t = Float.POSITIVE_INFINITY
        var r = Float.NEGATIVE_INFINITY
        var b = Float.NEGATIVE_INFINITY
        for (c in cs) {
            l = minOf(l, c.x)
            t = minOf(t, c.y)
            r = maxOf(r, c.x)
            b = maxOf(b, c.y)
        }
        return RectF(l, t, r - l, b - t)
    }

    private fun sourceWidth(): Float = region.sourceSize.x

    private fun sourceHeight(): Float = region.sourceSize.y
}

/** One interleaved sprite vertex: position, uv, packed tint. */
public data class SpriteVertex(
    public val x: Float,
    public val y: Float,
    public val u: Float,
    public val v: Float,
    public val tint: Color,
)

/** A run of indices sharing texture/blend/filter: one GPU draw call. */
public data class SpriteBatchRun(
    public val texture: TextureId,
    public val blend: BlendMode,
    public val filter: FilterMode,
    public val indexStart: Int,
    public val indexCount: Int,
    public val spriteCount: Int,
)

/** Frozen batch output: vertices, indices and draw runs. */
public class SpriteBatch(
    public val vertices: List<SpriteVertex>,
    public val indices: IntArray,
    public val runs: List<SpriteBatchRun>,
    public val submittedSprites: Int,
    public val culledSprites: Int,
) {
    public val drawCalls: Int get() = runs.size
    public val triangleCount: Int get() = indices.size / 3

    /** FNV-1a over every vertex component and index; golden-test friendly. */
    public fun hashHex(): String {
        var hash = -3750763034362895579L

        fun mix(value: Long) {
            var v = value
            repeat(8) {
                hash = hash xor (v and 0xFF)
                hash *= 1099511628211L
                v = v ushr 8
            }
        }
        mix(vertices.size.toLong())
        for (vertex in vertices) {
            mix(vertex.x.toRawBits().toLong())
            mix(vertex.y.toRawBits().toLong())
            mix(vertex.u.toRawBits().toLong())
            mix(vertex.v.toRawBits().toLong())
            mix(
                vertex.tint.r
                    .toRawBits()
                    .toLong(),
            )
            mix(
                vertex.tint.a
                    .toRawBits()
                    .toLong(),
            )
        }
        for (index in indices) mix(index.toLong())
        return hash.toULong().toString(16).padStart(16, '0')
    }
}

/**
 * Collects [SpriteDraw]s and bakes them into one [SpriteBatch].
 *
 * Ordering: painter order by (sortDepth, submission index) — stable and
 * deterministic. Consecutive sprites sharing texture/blend/filter merge into
 * one run, so a well-layered scene costs a handful of draw calls. An
 * optional cull rectangle drops off-screen sprites before tessellation.
 */
public class SpriteBatchBuilder(
    private val cullRect: RectF? = null,
) {
    private val draws: MutableList<SpriteDraw> = mutableListOf()

    public val pendingCount: Int get() = draws.size

    public fun draw(sprite: SpriteDraw): SpriteBatchBuilder {
        draws.add(sprite)
        return this
    }

    public fun drawAll(sprites: Iterable<SpriteDraw>): SpriteBatchBuilder {
        for (sprite in sprites) draws.add(sprite)
        return this
    }

    /** Nine-slice (9-patch) draw: corners keep size, edges/center stretch. */
    public fun drawNineSlice(
        region: SpriteRegion,
        destination: RectF,
        border: RectI,
        tint: Color = Color.WHITE,
        layer: Int = 0,
        blend: BlendMode = BlendMode.ALPHA,
    ): SpriteBatchBuilder {
        require(border.width * 2 <= region.rect.width && border.height * 2 <= region.rect.height) {
            "nine-slice border larger than region"
        }
        val srcX = intArrayOf(region.rect.x, region.rect.x + border.width, region.rect.right - border.width)
        val srcW = intArrayOf(border.width, region.rect.width - border.width * 2, border.width)
        val srcY = intArrayOf(region.rect.y, region.rect.y + border.height, region.rect.bottom - border.height)
        val srcH = intArrayOf(border.height, region.rect.height - border.height * 2, border.height)
        val dstX =
            floatArrayOf(
                destination.x,
                destination.x + border.width,
                destination.right - border.width,
            )
        val dstW =
            floatArrayOf(
                border.width.toFloat(),
                destination.width - border.width * 2f,
                border.width.toFloat(),
            )
        val dstY =
            floatArrayOf(
                destination.y,
                destination.y + border.height,
                destination.bottom - border.height,
            )
        val dstH =
            floatArrayOf(
                border.height.toFloat(),
                destination.height - border.height * 2f,
                border.height.toFloat(),
            )
        for (row in 0..2) {
            for (col in 0..2) {
                if (srcW[col] <= 0 || srcH[row] <= 0 || dstW[col] <= 0f || dstH[row] <= 0f) continue
                val sub =
                    SpriteRegion(
                        region.texture,
                        RectI(srcX[col], srcY[row], srcW[col], srcH[row]),
                        region.textureWidth,
                        region.textureHeight,
                    )
                draw(
                    SpriteDraw(
                        region = sub,
                        position = Vec2(dstX[col], dstY[row]),
                        size = Vec2(dstW[col], dstH[row]),
                        pivot = Vec2.ZERO,
                        tint = tint,
                        layer = layer,
                        blend = blend,
                    ),
                )
            }
        }
        return this
    }

    public fun clear() {
        draws.clear()
    }

    public fun build(): SpriteBatch {
        val ordered =
            draws
                .withIndex()
                .sortedWith(compareBy({ it.value.sortDepth() }, { it.index }))
                .map { it.value }
        val vertices = ArrayList<SpriteVertex>(ordered.size * 4)
        val indices = ArrayList<Int>(ordered.size * 6)
        val runs = mutableListOf<SpriteBatchRun>()
        var culled = 0
        var runTexture: TextureId? = null
        var runBlend: BlendMode? = null
        var runFilter: FilterMode? = null
        var runStart = 0
        var runSprites = 0

        fun flushRun() {
            if (runSprites > 0) {
                runs.add(
                    SpriteBatchRun(
                        runTexture!!,
                        runBlend!!,
                        runFilter!!,
                        runStart,
                        indices.size - runStart,
                        runSprites,
                    ),
                )
            }
        }
        for (sprite in ordered) {
            if (cullRect != null && !sprite.bounds().intersects(cullRect)) {
                culled++
                continue
            }
            if (sprite.region.texture != runTexture ||
                sprite.blend != runBlend ||
                sprite.filter != runFilter
            ) {
                flushRun()
                runTexture = sprite.region.texture
                runBlend = sprite.blend
                runFilter = sprite.filter
                runStart = indices.size
                runSprites = 0
            }
            val base = vertices.size
            val corners = sprite.corners()
            var uvMin = sprite.region.uvMin
            var uvMax = sprite.region.uvMax
            if (sprite.flipX) uvMin = Vec2(uvMax.x, uvMin.y).also { uvMax = Vec2(uvMin.x, uvMax.y) }
            if (sprite.flipY) {
                val tmp = uvMin.y
                uvMin = Vec2(uvMin.x, uvMax.y)
                uvMax = Vec2(uvMax.x, tmp)
            }
            val uvs =
                listOf(
                    uvMin,
                    Vec2(uvMax.x, uvMin.y),
                    uvMax,
                    Vec2(uvMin.x, uvMax.y),
                )
            for (i in 0..3) {
                vertices.add(
                    SpriteVertex(corners[i].x, corners[i].y, uvs[i].x, uvs[i].y, sprite.tint),
                )
            }
            indices.add(base)
            indices.add(base + 1)
            indices.add(base + 2)
            indices.add(base)
            indices.add(base + 2)
            indices.add(base + 3)
            runSprites++
        }
        flushRun()
        return SpriteBatch(
            vertices,
            indices.toIntArray(),
            runs,
            draws.size,
            culled,
        )
    }
}

/** One frame of a sprite animation. [duration] in seconds. */
public data class SpriteFrame(
    public val region: SpriteRegion,
    public val duration: Float,
    public val event: String? = null,
) {
    init {
        require(duration > 0f) { "frame duration must be positive" }
    }
}

public enum class AnimationLoopMode { ONCE, LOOP, PING_PONG }

/** A named frame sequence with per-frame durations and events. */
public class SpriteClip(
    public val name: String,
    public val frames: List<SpriteFrame>,
    public val loopMode: AnimationLoopMode = AnimationLoopMode.LOOP,
) {
    init {
        require(frames.isNotEmpty()) { "clip $name needs at least one frame" }
    }

    public val totalDuration: Float = frames.sumOf { it.duration.toDouble() }.toFloat()

    /** Frame index at [time] seconds from clip start, honoring loop mode. */
    public fun frameIndexAt(time: Float): Int {
        require(time >= 0f) { "time must be >= 0" }
        val t =
            when (loopMode) {
                AnimationLoopMode.ONCE -> minOf(time, totalDuration - 1e-6f)
                AnimationLoopMode.LOOP -> time % totalDuration
                AnimationLoopMode.PING_PONG -> {
                    val cycle = totalDuration * 2f
                    val m = time % cycle
                    if (m <= totalDuration) m else cycle - m
                }
            }
        var acc = 0f
        for ((index, frame) in frames.withIndex()) {
            acc += frame.duration
            if (t < acc) return index
        }
        return frames.lastIndex
    }

    public fun regionAt(time: Float): SpriteRegion = frames[frameIndexAt(time)].region

    public fun isFinished(time: Float): Boolean = loopMode == AnimationLoopMode.ONCE && time >= totalDuration
}

/**
 * Stateful clip player. Deterministic: advancing by the same dt sequence
 * always fires the same frame events in the same order.
 */
public class SpriteAnimator(
    clip: SpriteClip,
) {
    public var clip: SpriteClip = clip
        private set
    public var time: Float = 0f
        private set
    public var playing: Boolean = true
    public var speed: Float = 1f

    private var lastFrameIndex: Int = 0

    public val currentFrame: SpriteFrame get() = clip.frames[clip.frameIndexAt(time)]
    public val currentRegion: SpriteRegion get() = currentFrame.region
    public val finished: Boolean get() = clip.isFinished(time)

    public fun play(newClip: SpriteClip) {
        clip = newClip
        time = 0f
        lastFrameIndex = 0
        playing = true
    }

    public fun restart() {
        time = 0f
        lastFrameIndex = 0
        playing = true
    }

    /** Advances and returns events of frames entered during this step. */
    public fun advance(dt: Float): List<String> {
        require(dt >= 0f) { "dt must be >= 0" }
        if (!playing || finished) return emptyList()
        time += dt * speed
        val index = clip.frameIndexAt(time)
        val events = mutableListOf<String>()
        if (index != lastFrameIndex) {
            // Walk entered frames in playback order, wrapping at most once
            // per advance for sane dt; huge dt still reports the landing frame.
            var cursor = lastFrameIndex
            var guard = 0
            while (cursor != index && guard <= clip.frames.size) {
                cursor = (cursor + 1) % clip.frames.size
                clip.frames[cursor].event?.let { events.add(it) }
                guard++
            }
            lastFrameIndex = index
        }
        return events
    }
}

/**
 * Dynamic texture atlas: guillotine free-rectangle packing with padding,
 * named regions, removal with free-rect merging, LRU eviction when full and
 * occupancy statistics. This is the runtime atlas (glyphs, streamed sprites);
 * cooked atlases are packed offline by the content pipeline.
 */
public class DynamicAtlas(
    public val width: Int,
    public val height: Int,
    public val texture: TextureId = TextureId(1),
    public val padding: Int = 1,
) {
    init {
        require(width > 0 && height > 0) { "atlas size must be positive" }
        require(padding >= 0) { "padding must be >= 0" }
    }

    private class Entry(
        val rect: RectI,
        var lastUsed: Long,
    )

    private val entries: LinkedHashMap<String, Entry> = linkedMapOf()
    private val freeRects: MutableList<RectI> = mutableListOf(RectI(0, 0, width, height))
    private var clock: Long = 0L

    public val regionCount: Int get() = entries.size

    public fun usedArea(): Int = entries.values.sumOf { it.rect.area }

    public fun occupancy(): Float = usedArea().toFloat() / (width * height).toFloat()

    public fun region(name: String): SpriteRegion? {
        val entry = entries[name] ?: return null
        entry.lastUsed = ++clock
        return SpriteRegion(texture, entry.rect, width, height)
    }

    public fun contains(name: String): Boolean = name in entries

    /**
     * Allocates [w]x[h] for [name]. Returns null when it cannot fit even
     * after evicting least-recently-used regions (only when [evict] is true).
     * Re-allocating an existing name replaces it.
     */
    public fun allocate(
        name: String,
        w: Int,
        h: Int,
        evict: Boolean = false,
    ): SpriteRegion? {
        require(w > 0 && h > 0) { "allocation size must be positive" }
        require(name.isNotBlank()) { "region name must not be blank" }
        remove(name)
        val paddedW = w + padding * 2
        val paddedH = h + padding * 2
        var placed = tryPlace(paddedW, paddedH)
        while (placed == null && evict && entries.isNotEmpty()) {
            val victim = entries.entries.minByOrNull { it.value.lastUsed }!!.key
            remove(victim)
            placed = tryPlace(paddedW, paddedH)
        }
        if (placed == null) return null
        val inner = RectI(placed.x + padding, placed.y + padding, w, h)
        entries[name] = Entry(inner, ++clock)
        return SpriteRegion(texture, inner, width, height)
    }

    /** Frees a region and merges the hole back into the free list. */
    public fun remove(name: String): Boolean {
        val entry = entries.remove(name) ?: return false
        freeRects.add(entry.rect.inflated(padding))
        mergeFreeRects()
        return true
    }

    public fun clear() {
        entries.clear()
        freeRects.clear()
        freeRects.add(RectI(0, 0, width, height))
    }

    public fun names(): List<String> = entries.keys.toList()

    private fun tryPlace(
        w: Int,
        h: Int,
    ): RectI? {
        // Best-area-fit: smallest free rect that can hold the request.
        var bestIndex = -1
        var bestWaste = Int.MAX_VALUE
        for ((index, free) in freeRects.withIndex()) {
            if (free.width >= w && free.height >= h) {
                val waste = free.area - w * h
                if (waste < bestWaste) {
                    bestWaste = waste
                    bestIndex = index
                }
            }
        }
        if (bestIndex < 0) return null
        val free = freeRects.removeAt(bestIndex)
        val placed = RectI(free.x, free.y, w, h)
        // Guillotine split along the longer leftover axis.
        val rightW = free.width - w
        val bottomH = free.height - h
        if (rightW > bottomH) {
            if (rightW > 0) freeRects.add(RectI(free.x + w, free.y, rightW, h))
            if (bottomH > 0) freeRects.add(RectI(free.x, free.y + h, free.width, bottomH))
        } else {
            if (bottomH > 0) freeRects.add(RectI(free.x, free.y + h, w, bottomH))
            if (rightW > 0) freeRects.add(RectI(free.x + w, free.y, rightW, free.height))
        }
        pruneContained()
        return placed
    }

    private fun pruneContained() {
        var i = 0
        while (i < freeRects.size) {
            var contained = false
            for (j in freeRects.indices) {
                if (i == j) continue
                val a = freeRects[i]
                val b = freeRects[j]
                if (a.x >= b.x && a.y >= b.y && a.right <= b.right && a.bottom <= b.bottom) {
                    contained = true
                    break
                }
            }
            if (contained) freeRects.removeAt(i) else i++
        }
    }

    private fun mergeFreeRects() {
        var merged = true
        while (merged) {
            merged = false
            outer@ for (i in freeRects.indices) {
                for (j in i + 1 until freeRects.size) {
                    val combined = tryMerge(freeRects[i], freeRects[j])
                    if (combined != null) {
                        freeRects[i] = combined
                        freeRects.removeAt(j)
                        merged = true
                        break@outer
                    }
                }
            }
        }
        pruneContained()
    }

    private fun tryMerge(
        a: RectI,
        b: RectI,
    ): RectI? {
        if (a.x == b.x && a.width == b.width) {
            if (a.bottom == b.y) return RectI(a.x, a.y, a.width, a.height + b.height)
            if (b.bottom == a.y) return RectI(b.x, b.y, b.width, b.height + a.height)
        }
        if (a.y == b.y && a.height == b.height) {
            if (a.right == b.x) return RectI(a.x, a.y, a.width + b.width, a.height)
            if (b.right == a.x) return RectI(b.x, b.y, b.width + a.width, b.height)
        }
        return null
    }
}
