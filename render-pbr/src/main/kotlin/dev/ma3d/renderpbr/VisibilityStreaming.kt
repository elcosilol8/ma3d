package dev.ma3d.renderpbr

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.math.Vec4
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Visibility and streaming systems: hierarchical-Z occlusion, a software
 * occlusion rasterizer for CPU culling, LOD selection with hysteresis, HLOD
 * clustering, texture streaming under a memory budget and virtual-texture
 * page tables. These decide what the command buffer contains each frame.
 */

/**
 * Hierarchical depth pyramid (max reduction: each texel stores the farthest
 * depth of its footprint, so an object nearer than that may be visible).
 * Depth convention: 0 = near, 1 = far.
 */
public class HiZPyramid(
    public val width: Int,
    public val height: Int,
    depth: FloatArray,
) {
    public val levels: List<Pair<Int, Int>>
    private val data: List<FloatArray>

    init {
        require(width > 0 && height > 0 && depth.size == width * height) { "depth buffer size mismatch" }
        val levelDims = ArrayList<Pair<Int, Int>>()
        val levelData = ArrayList<FloatArray>()
        var w = width
        var h = height
        var current = depth.copyOf()
        while (true) {
            levelDims.add(w to h)
            levelData.add(current)
            if (w == 1 && h == 1) break
            val nextW = max(1, (w + 1) / 2)
            val nextH = max(1, (h + 1) / 2)
            val next = FloatArray(nextW * nextH)
            for (y in 0 until nextH) {
                for (x in 0 until nextW) {
                    var farthest = 0f
                    for (dy in 0..1) {
                        for (dx in 0..1) {
                            val sx = min(w - 1, x * 2 + dx)
                            val sy = min(h - 1, y * 2 + dy)
                            farthest = max(farthest, current[sy * w + sx])
                        }
                    }
                    next[y * nextW + x] = farthest
                }
            }
            w = nextW
            h = nextH
            current = next
        }
        levels = levelDims
        data = levelData
    }

    public val levelCount: Int get() = levels.size

    public fun sample(
        level: Int,
        x: Int,
        y: Int,
    ): Float {
        val (w, h) = levels[level]
        return data[level][y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]
    }

    /**
     * Conservative occlusion test: an axis-aligned screen rectangle
     * (UV space) whose nearest depth is [nearestDepth] is occluded when the
     * pyramid level covering the rectangle is entirely nearer.
     */
    public fun isOccluded(
        rectMinUv: Vec2,
        rectMaxUv: Vec2,
        nearestDepth: Float,
    ): Boolean {
        if (rectMaxUv.x < 0f || rectMaxUv.y < 0f || rectMinUv.x > 1f || rectMinUv.y > 1f) return true
        val rectWidth = (rectMaxUv.x - rectMinUv.x) * width
        val rectHeight = (rectMaxUv.y - rectMinUv.y) * height
        val level = floor(log2(max(1f, max(rectWidth, rectHeight)))).toInt().coerceIn(0, levelCount - 1)
        val (levelW, levelH) = levels[level]
        val x0 = floor(rectMinUv.x.coerceIn(0f, 1f) * levelW).toInt().coerceIn(0, levelW - 1)
        val x1 = floor(rectMaxUv.x.coerceIn(0f, 1f) * levelW).toInt().coerceIn(0, levelW - 1)
        val y0 = floor(rectMinUv.y.coerceIn(0f, 1f) * levelH).toInt().coerceIn(0, levelH - 1)
        val y1 = floor(rectMaxUv.y.coerceIn(0f, 1f) * levelH).toInt().coerceIn(0, levelH - 1)
        for (y in y0..y1) {
            for (x in x0..x1) {
                if (nearestDepth <= data[level][y * levelW + x]) return false
            }
        }
        return true
    }
}

public data class OcclusionItem(
    public val id: Int,
    public val center: Vec3,
    public val radius: Float,
    public val isOccluder: Boolean = false,
) {
    init {
        require(radius > 0f) { "radius must be positive" }
    }
}

public data class OcclusionResult(
    public val visibleIds: List<Int>,
    public val culledIds: List<Int>,
    public val testedCount: Int,
)

/**
 * CPU software occlusion culling: occluders are rasterized as screen-space
 * depth rectangles front-to-back, then every other item is tested against
 * the Hi-Z pyramid built from that depth. Conservative: never culls a
 * visible item whose bounds are correct.
 */
public class SoftwareOcclusionCuller(
    public val bufferWidth: Int = 128,
    public val bufferHeight: Int = 72,
) {
    public fun cull(
        items: List<OcclusionItem>,
        viewProjection: Mat4,
        cameraPosition: Vec3,
    ): OcclusionResult {
        data class Projected(
            val item: OcclusionItem,
            val rectMin: Vec2,
            val rectMax: Vec2,
            val nearestDepth: Float,
            val distance: Float,
        )
        val projected = ArrayList<Projected>()
        val culled = ArrayList<Int>()
        for (item in items) {
            val clip = transformVec4(viewProjection, item.center)
            if (clip.w <= 0f) {
                culled.add(item.id)
                continue
            }
            val centerUv = Vec2(clip.x / clip.w * 0.5f + 0.5f, 0.5f - clip.y / clip.w * 0.5f)
            val centerDepth = clip.z / clip.w * 0.5f + 0.5f
            // Screen extent from the projection rows: |row| is the focal
            // scale for that axis, so radius * |row| / w is the NDC radius.
            val rowX =
                sqrt(
                    viewProjection[0, 0] * viewProjection[0, 0] +
                        viewProjection[0, 1] * viewProjection[0, 1] +
                        viewProjection[0, 2] * viewProjection[0, 2],
                )
            val rowY =
                sqrt(
                    viewProjection[1, 0] * viewProjection[1, 0] +
                        viewProjection[1, 1] * viewProjection[1, 1] +
                        viewProjection[1, 2] * viewProjection[1, 2],
                )
            val extentUvX = item.radius * rowX / clip.w * 0.5f
            val extentUvY = item.radius * rowY / clip.w * 0.5f
            val rectMin = Vec2(centerUv.x - extentUvX, centerUv.y - extentUvY)
            val rectMax = Vec2(centerUv.x + extentUvX, centerUv.y + extentUvY)
            if (rectMax.x < 0f || rectMax.y < 0f || rectMin.x > 1f || rectMin.y > 1f || centerDepth > 1f) {
                culled.add(item.id)
                continue
            }
            val nearestDepth = (centerDepth - item.radius / clip.w * 0.5f).coerceIn(0f, 1f)
            projected.add(Projected(item, rectMin, rectMax, nearestDepth, cameraPosition.distanceTo(item.center)))
        }
        val depth = FloatArray(bufferWidth * bufferHeight) { 1f }
        val occluders = projected.filter { it.item.isOccluder }.sortedBy { it.distance }
        for (occluder in occluders) {
            val x0 = floor(occluder.rectMin.x.coerceIn(0f, 1f) * bufferWidth).toInt()
            val x1 = ceil(occluder.rectMax.x.coerceIn(0f, 1f) * bufferWidth).toInt()
            val y0 = floor(occluder.rectMin.y.coerceIn(0f, 1f) * bufferHeight).toInt()
            val y1 = ceil(occluder.rectMax.y.coerceIn(0f, 1f) * bufferHeight).toInt()
            val occluderDepth = min(1f, occluder.nearestDepth + occluder.item.radius * 0.01f)
            for (y in y0 until min(bufferHeight, y1)) {
                for (x in x0 until min(bufferWidth, x1)) {
                    val at = y * bufferWidth + x
                    if (occluderDepth < depth[at]) depth[at] = occluderDepth
                }
            }
        }
        val pyramid = HiZPyramid(bufferWidth, bufferHeight, depth)
        val visible = ArrayList<Int>()
        for (candidate in projected) {
            val occluded =
                !candidate.item.isOccluder &&
                    pyramid.isOccluded(candidate.rectMin, candidate.rectMax, candidate.nearestDepth)
            if (occluded) culled.add(candidate.item.id) else visible.add(candidate.item.id)
        }
        return OcclusionResult(visible.sorted(), culled.sorted(), items.size)
    }

    private fun transformVec4(
        matrix: Mat4,
        point: Vec3,
    ): Vec4 =
        Vec4(
            matrix[0, 0] * point.x + matrix[0, 1] * point.y + matrix[0, 2] * point.z + matrix[0, 3],
            matrix[1, 0] * point.x + matrix[1, 1] * point.y + matrix[1, 2] * point.z + matrix[1, 3],
            matrix[2, 0] * point.x + matrix[2, 1] * point.y + matrix[2, 2] * point.z + matrix[2, 3],
            matrix[3, 0] * point.x + matrix[3, 1] * point.y + matrix[3, 2] * point.z + matrix[3, 3],
        )
}

public data class LodLevel(
    public val index: Int,
    public val screenHeightFraction: Float,
    public val triangleCount: Int,
) {
    init {
        require(screenHeightFraction in 0f..1f) { "screen height fraction must be in [0, 1]" }
        require(triangleCount >= 0) { "triangleCount must be >= 0" }
    }
}

/** LOD chain ordered finest to coarsest by screen-height threshold. */
public class LodChain(
    levels: List<LodLevel>,
) {
    public val levels: List<LodLevel> = levels.sortedByDescending { it.screenHeightFraction }

    init {
        require(this.levels.isNotEmpty()) { "LOD chain needs levels" }
    }

    public fun select(screenHeightFraction: Float): Int {
        for (level in levels) {
            if (screenHeightFraction >= level.screenHeightFraction) return level.index
        }
        return levels.last().index
    }

    /** Crossfade factor toward the next coarser level near a threshold. */
    public fun morphFactor(
        screenHeightFraction: Float,
        fadeBand: Float = 0.02f,
    ): Float {
        val selected = select(screenHeightFraction)
        val position = levels.indexOfFirst { it.index == selected }
        if (position >= levels.size - 1) return 0f
        // Morph as the fraction approaches the selected level's own
        // threshold, where selection would drop to the next coarser level.
        val threshold = levels[position].screenHeightFraction
        val distance = screenHeightFraction - threshold
        return if (distance in 0f..fadeBand) 1f - distance / fadeBand else 0f
    }

    public companion object {
        /** Screen-height fraction of a bounding sphere at [distance]. */
        public fun screenHeightFraction(
            radius: Float,
            distance: Float,
            tanHalfFovY: Float,
        ): Float {
            require(distance > 0f && tanHalfFovY > 0f) { "distance/fov must be positive" }
            return (radius / (distance * tanHalfFovY)).coerceIn(0f, 1f)
        }
    }
}

/** Stateful LOD selection with hysteresis so objects do not flicker at thresholds. */
public class LodSelector(
    public val chain: LodChain,
    public val hysteresis: Float = 0.1f,
) {
    private val current = HashMap<Int, Int>()

    public fun update(
        objectId: Int,
        screenHeightFraction: Float,
    ): Int {
        val desired = chain.select(screenHeightFraction)
        val previous = current[objectId]
        if (previous == null || previous == desired) {
            current[objectId] = desired
            return desired
        }
        val previousLevel =
            chain.levels.firstOrNull { it.index == previous } ?: run {
                current[objectId] = desired
                return desired
            }
        val movingCoarser =
            chain.levels.indexOfFirst { it.index == desired } >
                chain.levels.indexOfFirst { it.index == previous }
        // Leaving a level requires crossing that level's own threshold by
        // the hysteresis margin (coarser: previous level's threshold;
        // finer: the desired level's threshold).
        val threshold =
            if (movingCoarser) {
                previousLevel.screenHeightFraction
            } else {
                chain.levels.first { it.index == desired }.screenHeightFraction
            }
        val crossed =
            if (movingCoarser) {
                screenHeightFraction < threshold * (1f - hysteresis)
            } else {
                screenHeightFraction > threshold * (1f + hysteresis)
            }
        val result = if (crossed) desired else previous
        current[objectId] = result
        return result
    }

    public fun forget(objectId: Int) {
        current.remove(objectId)
    }

    public fun currentLevel(objectId: Int): Int? = current[objectId]
}

public data class HlodItem(
    public val id: Int,
    public val center: Vec3,
    public val radius: Float,
    public val triangleCount: Int,
)

public class HlodCluster(
    public val id: Int,
    public val center: Vec3,
    public val radius: Float,
    public val items: List<HlodItem>,
    public val mergedTriangleCount: Int,
    public val children: List<HlodCluster> = emptyList(),
) {
    public val isLeaf: Boolean get() = children.isEmpty()
    public val totalItemTriangles: Int get() = items.sumOf { it.triangleCount }
    public val triangleSavings: Int get() = totalItemTriangles - mergedTriangleCount
}

/**
 * Hierarchical LOD: items are grouped into grid clusters with merged proxy
 * geometry; at distance a cluster draws as one proxy instead of its items.
 */
public object HlodBuilder {
    public fun build(
        items: List<HlodItem>,
        cellSize: Float,
        mergeRatio: Float = 0.15f,
    ): List<HlodCluster> {
        require(cellSize > 0f && mergeRatio in 0f..1f) { "cellSize/mergeRatio out of range" }
        if (items.isEmpty()) return emptyList()
        val cells =
            items.groupBy { item ->
                Triple(
                    floor(item.center.x / cellSize).toInt(),
                    floor(item.center.y / cellSize).toInt(),
                    floor(item.center.z / cellSize).toInt(),
                )
            }
        return cells.entries
            .sortedBy { it.key.first * 1_000_000 + it.key.second * 1_000 + it.key.third }
            .mapIndexed { index, (_, cellItems) ->
                val center = cellItems.fold(Vec3.ZERO) { acc, item -> acc + item.center } / cellItems.size.toFloat()
                val radius = cellItems.maxOf { it.center.distanceTo(center) + it.radius }
                HlodCluster(
                    id = index,
                    center = center,
                    radius = radius,
                    items = cellItems,
                    mergedTriangleCount = max(12, (cellItems.sumOf { it.triangleCount } * mergeRatio).toInt()),
                )
            }
    }

    /** Two-level hierarchy: coarse clusters containing fine clusters. */
    public fun buildHierarchy(
        items: List<HlodItem>,
        fineCellSize: Float,
        coarseFactor: Float = 4f,
    ): List<HlodCluster> {
        val fine = build(items, fineCellSize)
        if (fine.size <= 1) return fine
        val coarseItems =
            fine.map { cluster ->
                HlodItem(cluster.id, cluster.center, cluster.radius, cluster.mergedTriangleCount)
            }
        val coarse = build(coarseItems, fineCellSize * coarseFactor, mergeRatio = 0.2f)
        return coarse.map { cluster ->
            HlodCluster(
                id = cluster.id,
                center = cluster.center,
                radius = cluster.radius,
                items = cluster.items.flatMap { fine[it.id].items },
                mergedTriangleCount = cluster.mergedTriangleCount,
                children = cluster.items.map { fine[it.id] },
            )
        }
    }

    public data class HlodSelection(
        public val proxyClusters: List<HlodCluster>,
        public val individualItems: List<HlodItem>,
        public val estimatedTriangles: Int,
    )

    /** Chooses proxies vs individual items by cluster screen size. */
    public fun select(
        clusters: List<HlodCluster>,
        cameraPosition: Vec3,
        tanHalfFovY: Float,
        proxyScreenThreshold: Float = 0.08f,
    ): HlodSelection {
        val proxies = ArrayList<HlodCluster>()
        val individuals = ArrayList<HlodItem>()
        var triangles = 0

        fun visit(cluster: HlodCluster) {
            val distance = max(0.01f, cameraPosition.distanceTo(cluster.center))
            val screen = LodChain.screenHeightFraction(cluster.radius, distance, tanHalfFovY)
            when {
                screen < proxyScreenThreshold -> {
                    proxies.add(cluster)
                    triangles += cluster.mergedTriangleCount
                }
                cluster.children.isNotEmpty() -> cluster.children.forEach(::visit)
                else -> {
                    individuals.addAll(cluster.items)
                    triangles += cluster.totalItemTriangles
                }
            }
        }
        clusters.forEach(::visit)
        return HlodSelection(proxies, individuals, triangles)
    }
}

public enum class TextureResidency { NOT_RESIDENT, REQUESTED, RESIDENT, PINNED }

public data class StreamingTexture(
    public val id: Int,
    public val width: Int,
    public val height: Int,
    public val format: GpuFormat,
    public val mipLevels: Int,
) {
    public fun mipBytes(mip: Int): Long = format.imageBytes(max(1, width shr mip), max(1, height shr mip))

    /** Bytes for mips [fromMip]..coarsest (residency is a suffix of the chain). */
    public fun bytesFromMip(fromMip: Int): Long = (fromMip until mipLevels).sumOf { mipBytes(it) }

    public val totalBytes: Long get() = bytesFromMip(0)
}

public data class StreamingRequest(
    public val textureId: Int,
    public val desiredMip: Int,
    public val priority: Float,
)

public data class StreamingStats(
    public val residentBytes: Long,
    public val budgetBytes: Long,
    public val residentTextures: Int,
    public val uploadsThisFrame: Int,
    public val uploadBytesThisFrame: Long,
    public val evictionsThisFrame: Int,
)

/**
 * Texture streaming manager: mip-suffix residency under a byte budget,
 * priority-ordered uploads limited per frame, LRU eviction that respects
 * pinned textures, and graceful degradation when the budget is exceeded.
 */
public class TextureStreamingManager(
    public val budgetBytes: Long,
    public val maxUploadBytesPerFrame: Long = 8L * 1024 * 1024,
) {
    init {
        require(budgetBytes > 0 && maxUploadBytesPerFrame > 0) { "budget/upload limit must be positive" }
    }

    private class Entry(
        val texture: StreamingTexture,
        var residentFromMip: Int,
        var lastUsedFrame: Long,
        var pinned: Boolean = false,
    )

    private val entries = HashMap<Int, Entry>()
    private var frame = 0L

    public val residentBytes: Long
        get() =
            entries.values
                .filter { it.residentFromMip < it.texture.mipLevels }
                .sumOf { it.texture.bytesFromMip(it.residentFromMip) }

    public fun register(
        texture: StreamingTexture,
        pinned: Boolean = false,
    ) {
        entries[texture.id] = Entry(texture, texture.mipLevels, frame, pinned)
    }

    public fun residency(textureId: Int): TextureResidency {
        val entry = entries[textureId] ?: return TextureResidency.NOT_RESIDENT
        return when {
            entry.pinned && entry.residentFromMip < entry.texture.mipLevels -> TextureResidency.PINNED
            entry.residentFromMip < entry.texture.mipLevels -> TextureResidency.RESIDENT
            else -> TextureResidency.NOT_RESIDENT
        }
    }

    /** Finest resident mip, or -1 when nothing is resident. */
    public fun residentMip(textureId: Int): Int {
        val entry = entries[textureId] ?: return -1
        return if (entry.residentFromMip < entry.texture.mipLevels) entry.residentFromMip else -1
    }

    public fun pin(
        textureId: Int,
        pinned: Boolean,
    ) {
        entries[textureId]?.pinned = pinned
    }

    /**
     * One streaming tick: touches requested textures, uploads highest
     * priority missing mips within the per-frame byte limit, then evicts
     * least-recently-used unpinned textures until under budget.
     * Returns the uploads performed as (textureId, fromMip) pairs.
     */
    public fun update(requests: List<StreamingRequest>): Pair<List<Pair<Int, Int>>, StreamingStats> {
        frame++
        val uploads = ArrayList<Pair<Int, Int>>()
        var uploadBytes = 0L
        for (request in requests.sortedByDescending { it.priority }) {
            val entry = entries[request.textureId] ?: continue
            entry.lastUsedFrame = frame
            val desired = request.desiredMip.coerceIn(0, entry.texture.mipLevels - 1)
            if (desired >= entry.residentFromMip) continue
            val neededBytes = (desired until entry.residentFromMip).sumOf { entry.texture.mipBytes(it) }
            if (uploadBytes + neededBytes > maxUploadBytesPerFrame && uploads.isNotEmpty()) continue
            entry.residentFromMip = desired
            uploadBytes += neededBytes
            uploads.add(request.textureId to desired)
        }
        var evictions = 0
        while (residentBytes > budgetBytes) {
            val victim =
                entries.values
                    .filter { !it.pinned && it.residentFromMip < it.texture.mipLevels && it.lastUsedFrame < frame }
                    .minByOrNull { it.lastUsedFrame }
                    ?: entries.values
                        .filter { !it.pinned && it.residentFromMip < it.texture.mipLevels }
                        .minByOrNull { it.lastUsedFrame }
                    ?: break
            // Evict the finest mip first; drop the texture entirely at the end.
            victim.residentFromMip++
            evictions++
        }
        val stats =
            StreamingStats(
                residentBytes = residentBytes,
                budgetBytes = budgetBytes,
                residentTextures = entries.values.count { it.residentFromMip < it.texture.mipLevels },
                uploadsThisFrame = uploads.size,
                uploadBytesThisFrame = uploadBytes,
                evictionsThisFrame = evictions,
            )
        return uploads to stats
    }

    public companion object {
        /**
         * Desired mip from texel density: how many texels cover one screen
         * pixel. [uvFootprint] is the UV area of a pixel, [textureSize] the
         * base resolution.
         */
        public fun desiredMip(
            uvFootprint: Float,
            textureSize: Int,
            mipLevels: Int,
        ): Int {
            require(uvFootprint > 0f && textureSize > 0) { "footprint/size must be positive" }
            val texelsPerPixel = uvFootprint * textureSize
            val mip = floor(log2(max(1f, texelsPerPixel))).toInt()
            return mip.coerceIn(0, mipLevels - 1)
        }
    }
}

public data class VirtualPage(
    public val mip: Int,
    public val x: Int,
    public val y: Int,
)

public data class PhysicalPage(
    public val slot: Int,
    public val page: VirtualPage,
)

/**
 * Virtual texture page table: a huge virtual texture is backed by a small
 * physical page pool. Feedback (pages touched by rendering) drives
 * allocation with LRU eviction; the indirection texture maps virtual pages
 * to physical slots plus mip bias for the shader.
 */
public class VirtualTexture(
    public val virtualWidth: Int,
    public val virtualHeight: Int,
    public val pageSize: Int = 128,
    public val physicalSlots: Int = 256,
    public val borderTexels: Int = 4,
) {
    init {
        require(virtualWidth > 0 && virtualHeight > 0 && pageSize > 0 && physicalSlots > 0) {
            "virtual texture dimensions must be positive"
        }
    }

    public val mipLevels: Int = TextureDesc.maxMipLevels(virtualWidth, virtualHeight)
    private val table = HashMap<VirtualPage, Int>()
    private val slotPages = arrayOfNulls<VirtualPage>(physicalSlots)
    private val slotLastUsed = LongArray(physicalSlots)
    private var clock = 0L

    public val residentPages: Int get() = table.size
    public val physicalPageTexels: Int get() = pageSize + 2 * borderTexels

    public fun pagesAtMip(mip: Int): Pair<Int, Int> {
        val width = max(1, virtualWidth shr mip)
        val height = max(1, virtualHeight shr mip)
        return ceil(width.toFloat() / pageSize).toInt() to ceil(height.toFloat() / pageSize).toInt()
    }

    public fun pageForUv(
        u: Float,
        v: Float,
        mip: Int,
    ): VirtualPage {
        val (pagesX, pagesY) = pagesAtMip(mip)
        return VirtualPage(
            mip,
            floor(u.coerceIn(0f, 0.99999f) * pagesX).toInt(),
            floor(v.coerceIn(0f, 0.99999f) * pagesY).toInt(),
        )
    }

    public fun isResident(page: VirtualPage): Boolean = page in table

    public fun slotOf(page: VirtualPage): Int? = table[page]

    /**
     * Processes feedback pages: resident pages are touched, missing pages
     * are allocated (evicting LRU when the pool is full). Returns the pages
     * that had to be loaded, in request order.
     */
    public fun processFeedback(requested: List<VirtualPage>): List<VirtualPage> {
        val loaded = ArrayList<VirtualPage>()
        for (page in requested.distinct()) {
            clock++
            val existing = table[page]
            if (existing != null) {
                slotLastUsed[existing] = clock
                continue
            }
            val freeSlot = slotPages.indexOfFirst { it == null }
            val slot =
                if (freeSlot >= 0) {
                    freeSlot
                } else {
                    val victim = slotLastUsed.indices.minByOrNull { slotLastUsed[it] } ?: 0
                    slotPages[victim]?.let { table.remove(it) }
                    victim
                }
            slotPages[slot] = page
            slotLastUsed[slot] = clock
            table[page] = slot
            loaded.add(page)
        }
        return loaded
    }

    /**
     * Best resident ancestor of a page: walks to coarser mips until a
     * resident page is found (what the shader samples while loading).
     */
    public fun resolveWithFallback(page: VirtualPage): PhysicalPage? {
        var current = page
        while (true) {
            table[current]?.let { return PhysicalPage(it, current) }
            if (current.mip >= mipLevels - 1) return null
            current = VirtualPage(current.mip + 1, current.x / 2, current.y / 2)
        }
    }

    /**
     * Indirection texture for one mip: each texel packs physical slot and
     * the mip actually resident (for bias), or -1 when nothing is resident.
     */
    public fun indirectionTexture(mip: Int): IntArray {
        val (pagesX, pagesY) = pagesAtMip(mip)
        val out = IntArray(pagesX * pagesY * 2) { -1 }
        for (y in 0 until pagesY) {
            for (x in 0 until pagesX) {
                val resolved = resolveWithFallback(VirtualPage(mip, x, y)) ?: continue
                val at = (y * pagesX + x) * 2
                out[at] = resolved.slot
                out[at + 1] = resolved.page.mip
            }
        }
        return out
    }

    /** Feedback analysis: pages touched by UV samples at a given mip. */
    public fun feedbackPages(
        samples: List<Vec2>,
        mip: Int,
    ): List<VirtualPage> = samples.map { pageForUv(it.x, it.y, mip) }.distinct()

    public fun evictAll() {
        table.clear()
        slotPages.fill(null)
        slotLastUsed.fill(0)
    }
}

/** Screen-space error metric shared by LOD/HLOD decisions. */
public object ScreenSpaceError {
    public fun geometricErrorPixels(
        worldError: Float,
        distance: Float,
        screenHeightPixels: Int,
        tanHalfFovY: Float,
    ): Float {
        require(distance > 0f && tanHalfFovY > 0f) { "distance/fov must be positive" }
        return worldError / (2f * distance * tanHalfFovY) * screenHeightPixels
    }

    public fun boundingSphereRadius(points: List<Vec3>): Pair<Vec3, Float> {
        require(points.isNotEmpty()) { "need points" }
        val center = points.fold(Vec3.ZERO) { acc, point -> acc + point } / points.size.toFloat()
        val radius = points.maxOf { it.distanceTo(center) }
        return center to radius
    }

    public fun sphereScreenAreaFraction(
        radius: Float,
        distance: Float,
        tanHalfFovY: Float,
        aspect: Float,
    ): Float {
        val height = LodChain.screenHeightFraction(radius, distance, tanHalfFovY)
        val width = height / max(0.01f, aspect)
        return min(1f, 3.141593f * height * width)
    }

    public fun distanceForScreenHeight(
        radius: Float,
        fraction: Float,
        tanHalfFovY: Float,
    ): Float {
        require(fraction > 0f) { "fraction must be positive" }
        return radius / (fraction * tanHalfFovY)
    }

    public fun isBehindCamera(
        center: Vec3,
        cameraPosition: Vec3,
        cameraForward: Vec3,
        radius: Float,
    ): Boolean {
        val toCenter = center - cameraPosition
        return toCenter.dot(cameraForward.normalized()) < -radius
    }

    public fun frustumMargin(
        center: Vec3,
        radius: Float,
        viewProjection: Mat4,
    ): Float {
        val clip =
            Vec4(
                viewProjection[0, 0] * center.x + viewProjection[0, 1] * center.y +
                    viewProjection[0, 2] * center.z + viewProjection[0, 3],
                viewProjection[1, 0] * center.x + viewProjection[1, 1] * center.y +
                    viewProjection[1, 2] * center.z + viewProjection[1, 3],
                viewProjection[2, 0] * center.x + viewProjection[2, 1] * center.y +
                    viewProjection[2, 2] * center.z + viewProjection[2, 3],
                viewProjection[3, 0] * center.x + viewProjection[3, 1] * center.y +
                    viewProjection[3, 2] * center.z + viewProjection[3, 3],
            )
        if (clip.w <= 0f) return -1f
        val ndcX = abs(clip.x / clip.w)
        val ndcY = abs(clip.y / clip.w)
        val extent = radius / clip.w
        return 1f - max(ndcX, ndcY) + extent
    }

    public fun sqrtSafe(value: Float): Float = sqrt(max(0f, value))
}
