package dev.ma3d.renderpbr

import kotlin.math.max
import kotlin.math.min

/*
 * ID-buffer picking: the primary picking path for editor and gameplay.
 *
 * Every pickable object renders its 24-bit id into an offscreen target
 * (depth-tested, no lighting); picking reads the pixel under the cursor
 * — exact, occlusion-correct, and O(1) regardless of scene size, unlike
 * ray-vs-mesh tests. This file is the backend-independent core: id
 * encoding, the CPU ID buffer (reference + fallback), region/marquee
 * queries, and selection state. The Vulkan renderer in gpu-lwjgl
 * produces the same buffer on GPU; both decode through here.
 */

/** 24-bit object id; 0 is "nothing". Encoded RGB, alpha always 255. */
public object PickId {
    public const val NONE: Int = 0
    public const val MAX_ID: Int = 0xFFFFFF

    public fun encode(id: Int): Int {
        require(id in 0..MAX_ID) { "pick id $id outside 24-bit range" }
        return (0xFF shl 24) or id
    }

    public fun decode(rgba: Int): Int = rgba and MAX_ID

    /** Float colour for shaders that write ids through a colour target. */
    public fun encodeFloat(id: Int): FloatArray {
        require(id in 0..MAX_ID) { "pick id $id outside 24-bit range" }
        return floatArrayOf(
            ((id shr 16) and 0xFF) / 255f,
            ((id shr 8) and 0xFF) / 255f,
            (id and 0xFF) / 255f,
            1f,
        )
    }

    /** Inverse of [encodeFloat] for readback bytes (0..255 channels). */
    public fun decodeBytes(
        r: Int,
        g: Int,
        b: Int,
    ): Int = ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    public fun isValid(id: Int): Boolean = id in 1..MAX_ID
}

/** One pick result: id plus the depth at that pixel. */
public data class PickHit(
    public val id: Int,
    public val x: Int,
    public val y: Int,
    /** View depth, or +infinity when the backend provides none. */
    public val depth: Float = Float.POSITIVE_INFINITY,
) {
    public val isNone: Boolean
        get() = id == PickId.NONE
}

/**
 * CPU ID buffer: ids + depth, filled by rasterizing triangles with the
 * same depth rule as the GPU (nearest wins). Serves as the reference
 * implementation, the headless fallback, and the marquee-query source
 * when a GPU readback is already on CPU.
 */
public class IdBuffer(
    public val width: Int,
    public val height: Int,
) {
    init {
        require(width > 0 && height > 0) { "id buffer size must be positive" }
    }

    public val ids: IntArray = IntArray(width * height)
    public val depth: FloatArray = FloatArray(width * height) { Float.POSITIVE_INFINITY }

    public fun clear() {
        ids.fill(PickId.NONE)
        depth.fill(Float.POSITIVE_INFINITY)
    }

    /** Writes one pixel if [pixelDepth] is nearer than the stored one. */
    public fun plot(
        x: Int,
        y: Int,
        id: Int,
        pixelDepth: Float,
    ): Boolean {
        if (x !in 0 until width || y !in 0 until height) return false
        val index = y * width + x
        if (pixelDepth >= depth[index]) return false
        depth[index] = pixelDepth
        ids[index] = id
        return true
    }

    /**
     * Rasterizes a screen-space triangle (pixel coordinates, depth per
     * vertex interpolated barycentrically). Winding-independent.
     */
    @Suppress("LongParameterList") // vertex triple (x, y, depth) x3, mirrors the GPU vertex layout
    public fun rasterizeTriangle(
        id: Int,
        x0: Float,
        y0: Float,
        d0: Float,
        x1: Float,
        y1: Float,
        d1: Float,
        x2: Float,
        y2: Float,
        d2: Float,
    ): Int {
        require(PickId.isValid(id)) { "pick id must be in 1..${PickId.MAX_ID}" }
        val minX = max(0, minOf(x0, x1, x2).toInt())
        val maxX = min(width - 1, maxOf(x0, x1, x2).toInt())
        val minY = max(0, minOf(y0, y1, y2).toInt())
        val maxY = min(height - 1, maxOf(y0, y1, y2).toInt())
        val area = (x1 - x0) * (y2 - y0) - (x2 - x0) * (y1 - y0)
        if (area == 0f) return 0
        var plotted = 0
        for (y in minY..maxY) {
            for (x in minX..maxX) {
                val px = x + 0.5f
                val py = y + 0.5f
                val w0 = ((x1 - px) * (y2 - py) - (x2 - px) * (y1 - py)) / area
                val w1 = ((x2 - px) * (y0 - py) - (x0 - px) * (y2 - py)) / area
                val w2 = 1f - w0 - w1
                if (w0 < 0f || w1 < 0f || w2 < 0f) continue
                val pixelDepth = w0 * d0 + w1 * d1 + w2 * d2
                if (plot(x, y, id, pixelDepth)) plotted++
            }
        }
        return plotted
    }

    /** Axis-aligned quad shortcut (sprites, UI, 2D picking). */
    public fun rasterizeQuad(
        id: Int,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        quadDepth: Float,
    ): Int =
        rasterizeTriangle(id, left, top, quadDepth, right, top, quadDepth, right, bottom, quadDepth) +
            rasterizeTriangle(id, left, top, quadDepth, right, bottom, quadDepth, left, bottom, quadDepth)

    public fun pick(
        x: Int,
        y: Int,
    ): PickHit {
        if (x !in 0 until width || y !in 0 until height) {
            return PickHit(PickId.NONE, x, y)
        }
        val index = y * width + x
        return PickHit(ids[index], x, y, depth[index])
    }

    /**
     * Picks with a small search radius: the nearest non-empty pixel
     * within [radius] (Manhattan rings), for forgiving cursor picking
     * on thin objects. Exact pixel wins first.
     */
    public fun pickWithRadius(
        x: Int,
        y: Int,
        radius: Int,
    ): PickHit {
        require(radius >= 0) { "radius must be >= 0" }
        val exact = pick(x, y)
        if (!exact.isNone || radius == 0) return exact
        var best: PickHit? = null
        var bestDistance = Int.MAX_VALUE
        for (dy in -radius..radius) {
            for (dx in -radius..radius) {
                val distance = kotlin.math.abs(dx) + kotlin.math.abs(dy)
                if (distance == 0 || distance >= bestDistance) continue
                val hit = pick(x + dx, y + dy)
                if (!hit.isNone) {
                    best = hit
                    bestDistance = distance
                }
            }
        }
        return best ?: exact
    }

    /** All distinct ids inside a rectangle (marquee selection). */
    public fun idsInRect(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ): Set<Int> {
        val x0 = min(left, right).coerceIn(0, width - 1)
        val x1 = max(left, right).coerceIn(0, width - 1)
        val y0 = min(top, bottom).coerceIn(0, height - 1)
        val y1 = max(top, bottom).coerceIn(0, height - 1)
        val found = sortedSetOf<Int>()
        for (y in y0..y1) {
            for (x in x0..x1) {
                val id = ids[y * width + x]
                if (id != PickId.NONE) found += id
            }
        }
        return found
    }

    /** Pixel coverage per id (visibility / occlusion queries). */
    public fun coverage(): Map<Int, Int> {
        val counts = mutableMapOf<Int, Int>()
        for (id in ids) {
            if (id != PickId.NONE) counts[id] = (counts[id] ?: 0) + 1
        }
        return counts.toSortedMap()
    }

    public fun coverageFraction(id: Int): Float = coverage()[id]?.toFloat()?.div(width * height) ?: 0f

    /** Loads GPU readback RGBA bytes into this buffer (ids only). */
    public fun loadRgbaBytes(bytes: ByteArray) {
        require(bytes.size == width * height * 4) {
            "readback ${bytes.size} bytes, expected ${width * height * 4}"
        }
        for (index in ids.indices) {
            val offset = index * 4
            ids[index] =
                PickId.decodeBytes(
                    bytes[offset].toInt() and 0xFF,
                    bytes[offset + 1].toInt() and 0xFF,
                    bytes[offset + 2].toInt() and 0xFF,
                )
        }
    }

    public fun toRgbaBytes(): ByteArray {
        val bytes = ByteArray(width * height * 4)
        for (index in ids.indices) {
            val offset = index * 4
            val id = ids[index]
            bytes[offset] = ((id shr 16) and 0xFF).toByte()
            bytes[offset + 1] = ((id shr 8) and 0xFF).toByte()
            bytes[offset + 2] = (id and 0xFF).toByte()
            bytes[offset + 3] = 0xFF.toByte()
        }
        return bytes
    }
}

/** Selection modes mirroring editor conventions. */
public enum class SelectionMode {
    REPLACE,
    ADD,
    SUBTRACT,
    TOGGLE,
}

/**
 * Selection state driven by ID picks: click, shift-add, marquee,
 * hover. Emits change descriptions so the editor can log/undo.
 */
public class SelectionModel {
    private val selected = sortedSetOf<Int>()

    public var hoveredId: Int = PickId.NONE
        private set

    public val selection: Set<Int>
        get() = selected.toSet()

    public val isEmpty: Boolean
        get() = selected.isEmpty()

    public fun isSelected(id: Int): Boolean = id in selected

    /** Applies one click pick; returns true when selection changed. */
    public fun click(
        hit: PickHit,
        mode: SelectionMode = SelectionMode.REPLACE,
    ): Boolean {
        val before = selected.toSet()
        when (mode) {
            SelectionMode.REPLACE -> {
                selected.clear()
                if (!hit.isNone) selected += hit.id
            }
            SelectionMode.ADD -> if (!hit.isNone) selected += hit.id
            SelectionMode.SUBTRACT -> selected.remove(hit.id)
            SelectionMode.TOGGLE ->
                if (!hit.isNone) {
                    if (!selected.remove(hit.id)) selected += hit.id
                }
        }
        return selected != before
    }

    /** Applies a marquee rectangle from an [IdBuffer]. */
    public fun marquee(
        buffer: IdBuffer,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        mode: SelectionMode = SelectionMode.REPLACE,
    ): Boolean {
        val ids = buffer.idsInRect(left, top, right, bottom)
        val before = selected.toSet()
        when (mode) {
            SelectionMode.REPLACE -> {
                selected.clear()
                selected += ids
            }
            SelectionMode.ADD -> selected += ids
            SelectionMode.SUBTRACT -> selected -= ids
            SelectionMode.TOGGLE -> {
                for (id in ids) {
                    if (!selected.remove(id)) selected += id
                }
            }
        }
        return selected != before
    }

    /** Updates hover; returns true when the hovered id changed. */
    public fun hover(hit: PickHit): Boolean {
        val changed = hoveredId != hit.id
        hoveredId = hit.id
        return changed
    }

    public fun clear(): Boolean {
        val changed = selected.isNotEmpty()
        selected.clear()
        return changed
    }

    public fun describe(): String = "selection=${selected.toList()} hovered=$hoveredId"
}

/**
 * Maps between pick ids and scene objects: ids are assigned densely
 * (1-based) in registration order and recycled on removal, so the
 * 24-bit space is never the practical limit.
 */
public class PickRegistry<T : Any> {
    private val byId = mutableMapOf<Int, T>()
    private val byObject = mutableMapOf<T, Int>()
    private val freeIds = ArrayDeque<Int>()
    private var nextId: Int = 1

    public val size: Int
        get() = byId.size

    public fun register(item: T): Int {
        byObject[item]?.let { return it }
        val id = freeIds.removeFirstOrNull() ?: nextId++
        require(id <= PickId.MAX_ID) { "pick id space exhausted" }
        byId[id] = item
        byObject[item] = id
        return id
    }

    public fun unregister(item: T): Boolean {
        val id = byObject.remove(item) ?: return false
        byId.remove(id)
        freeIds.addLast(id)
        return true
    }

    public fun idOf(item: T): Int = byObject[item] ?: PickId.NONE

    public fun itemOf(id: Int): T? = byId[id]

    public fun resolve(hit: PickHit): T? = if (hit.isNone) null else byId[hit.id]
}
