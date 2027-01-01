package dev.ma3d.renderpbr

import dev.ma3d.math.Vec2
import kotlin.math.max
import kotlin.math.min

/*
 * Virtual texturing: page-table residency, feedback analysis and a
 * streaming scheduler.
 *
 * A virtual texture is divided into fixed-size pages per mip level.
 * The shader samples through an indirection (page table) texture that
 * maps virtual page -> physical atlas slot, falling back to the
 * coarsest resident mip. A feedback pass reports which pages were
 * actually needed; the scheduler requests missing pages by priority
 * (mip level, then screen coverage), evicts least-recently-used pages
 * under a byte budget, and produces the upload/evict plan the GPU
 * streamer executes. Everything here is deterministic: same feedback
 * sequence, same plan — which is what makes streaming testable.
 */

/** One virtual page address. */
public data class VirtualTexturePage(
    public val textureId: Int,
    public val mip: Int,
    public val pageX: Int,
    public val pageY: Int,
) {
    init {
        require(mip >= 0 && pageX >= 0 && pageY >= 0) { "page coordinates must be >= 0" }
    }

    /** Packed 64-bit key for hash maps / feedback buffers. */
    public fun pack(): Long =
        (textureId.toLong() shl 40) or
            (mip.toLong() shl 32) or
            (pageX.toLong() shl 16) or
            pageY.toLong()

    public companion object {
        public fun unpack(packed: Long): VirtualTexturePage =
            VirtualTexturePage(
                textureId = (packed ushr 40).toInt(),
                mip = ((packed ushr 32) and 0xFF).toInt(),
                pageX = ((packed ushr 16) and 0xFFFF).toInt(),
                pageY = (packed and 0xFFFF).toInt(),
            )
    }
}

/** Geometry of one virtual texture. */
public class VirtualTextureDesc(
    public val textureId: Int,
    public val width: Int,
    public val height: Int,
    public val pageSize: Int = 128,
    public val bytesPerPixel: Int = 4,
) {
    init {
        require(width > 0 && height > 0) { "virtual texture size must be positive" }
        require(pageSize > 0 && pageSize and (pageSize - 1) == 0) {
            "pageSize must be a power of two"
        }
        require(bytesPerPixel > 0) { "bytesPerPixel must be positive" }
    }

    public val mipLevels: Int
        get() {
            var levels = 1
            var size = max(width, height)
            while (size > pageSize) {
                size = max(1, size / 2)
                levels++
            }
            return levels
        }

    public fun mipWidth(mip: Int): Int = max(1, width shr mip)

    public fun mipHeight(mip: Int): Int = max(1, height shr mip)

    public fun pagesX(mip: Int): Int = (mipWidth(mip) + pageSize - 1) / pageSize

    public fun pagesY(mip: Int): Int = (mipHeight(mip) + pageSize - 1) / pageSize

    public fun pageCount(mip: Int): Int = pagesX(mip) * pagesY(mip)

    public val totalPages: Int
        get() = (0 until mipLevels).sumOf { pageCount(it) }

    public val pageBytes: Long
        get() = pageSize.toLong() * pageSize * bytesPerPixel

    /** Page containing virtual UV at [mip], clamped to the texture. */
    public fun pageAt(
        u: Float,
        v: Float,
        mip: Int,
    ): VirtualTexturePage {
        val clampedMip = mip.coerceIn(0, mipLevels - 1)
        val pageX =
            (u.coerceIn(0f, 0.999999f) * pagesX(clampedMip)).toInt()
        val pageY =
            (v.coerceIn(0f, 0.999999f) * pagesY(clampedMip)).toInt()
        return VirtualTexturePage(textureId, clampedMip, pageX, pageY)
    }

    /** Parent page one mip coarser (the fallback chain). */
    public fun parentOf(page: VirtualTexturePage): VirtualTexturePage? {
        if (page.mip >= mipLevels - 1) return null
        return VirtualTexturePage(textureId, page.mip + 1, page.pageX / 2, page.pageY / 2)
    }

    /** The four child pages one mip finer. */
    public fun childrenOf(page: VirtualTexturePage): List<VirtualTexturePage> {
        if (page.mip == 0) return emptyList()
        val childMip = page.mip - 1
        return (0..1)
            .flatMap { dy ->
                (0..1).map { dx ->
                    VirtualTexturePage(
                        textureId,
                        childMip,
                        min(page.pageX * 2 + dx, pagesX(childMip) - 1),
                        min(page.pageY * 2 + dy, pagesY(childMip) - 1),
                    )
                }
            }.distinct()
    }

    /**
     * Desired mip for a screen-space footprint: [texelsPerPixel] > 1
     * means minification. Rounded toward finer detail (floor) with a
     * bias, clamped to available mips.
     */
    public fun desiredMip(
        texelsPerPixel: Float,
        bias: Float = 0f,
    ): Int {
        if (texelsPerPixel <= 1f) return 0
        val mip = (kotlin.math.ln(texelsPerPixel) / kotlin.math.ln(2f) + bias).toInt()
        return mip.coerceIn(0, mipLevels - 1)
    }
}

public enum class PageState {
    NOT_RESIDENT,
    REQUESTED,
    RESIDENT,
    PINNED,
}

/** A resident page and its physical atlas slot. */
public data class ResidentPage(
    public val page: VirtualTexturePage,
    public val slotX: Int,
    public val slotY: Int,
    public var lastUsedFrame: Long,
    public var state: PageState = PageState.RESIDENT,
)

/** One feedback sample: a page was needed, with screen coverage. */
public data class PageFeedback(
    public val page: VirtualTexturePage,
    /** Approximate pixels that sampled this page this frame. */
    public val coveragePixels: Int = 1,
)

/** Upload/evict work produced by the scheduler for one frame. */
public class StreamingPlan(
    public val uploads: List<VirtualTexturePage>,
    public val evictions: List<VirtualTexturePage>,
    public val residentBytes: Long,
    public val budgetBytes: Long,
    public val missingRequested: Int,
) {
    public val withinBudget: Boolean
        get() = residentBytes <= budgetBytes

    public fun describe(): String =
        "streaming uploads=${uploads.size} evictions=${evictions.size} " +
            "resident=${residentBytes}B budget=${budgetBytes}B missing=$missingRequested"
}

/**
 * Page residency + streaming scheduler over a physical atlas.
 *
 * The atlas holds [atlasSlotsX] x [atlasSlotsY] pages. Feedback marks
 * pages used; [planFrame] requests missing pages in priority order
 * (finer mips first only when coverage justifies it — priority is
 * coverage per byte, ties broken deterministically), evicting LRU
 * pages that were not used recently and are not pinned, until the
 * byte budget and atlas capacity allow the uploads. Uploads are
 * capped per frame ([maxUploadsPerFrame]) to bound hitches; the rest
 * stay requested for the next frame.
 */
public class VirtualTextureStreamer(
    public val atlasSlotsX: Int,
    public val atlasSlotsY: Int,
    public val budgetBytes: Long,
    public val maxUploadsPerFrame: Int = 32,
    /** Frames a page must be unused before it can be evicted. */
    public val evictionGraceFrames: Long = 30,
) {
    init {
        require(atlasSlotsX > 0 && atlasSlotsY > 0) { "atlas must have slots" }
        require(budgetBytes > 0) { "budgetBytes must be positive" }
        require(maxUploadsPerFrame > 0) { "maxUploadsPerFrame must be positive" }
        require(evictionGraceFrames >= 0) { "evictionGraceFrames must be >= 0" }
    }

    private val textures = mutableMapOf<Int, VirtualTextureDesc>()
    private val resident = mutableMapOf<Long, ResidentPage>()
    private val requested = mutableSetOf<Long>()
    private val freeSlots = ArrayDeque<Pair<Int, Int>>()

    public var currentFrame: Long = 0
        private set

    init {
        for (y in 0 until atlasSlotsY) {
            for (x in 0 until atlasSlotsX) {
                freeSlots.addLast(x to y)
            }
        }
    }

    public val atlasCapacity: Int
        get() = atlasSlotsX * atlasSlotsY

    public val residentCount: Int
        get() = resident.size

    public val residentBytes: Long
        get() =
            resident.values.sumOf { page ->
                textures[page.page.textureId]?.pageBytes ?: 0L
            }

    public fun registerTexture(desc: VirtualTextureDesc) {
        textures[desc.textureId] = desc
    }

    public fun textureDesc(textureId: Int): VirtualTextureDesc? = textures[textureId]

    public fun stateOf(page: VirtualTexturePage): PageState =
        resident[page.pack()]?.state
            ?: if (page.pack() in requested) PageState.REQUESTED else PageState.NOT_RESIDENT

    public fun residentPage(page: VirtualTexturePage): ResidentPage? = resident[page.pack()]

    /**
     * Resolves a sample to the finest resident page at or coarser than
     * [page] (walking parents), or null when nothing is resident — the
     * shader then uses the coarsest-mip fallback colour. Also returns
     * the UV transform into the physical atlas.
     */
    public fun resolve(page: VirtualTexturePage): ResolvedPage? {
        val desc = textures[page.textureId] ?: return null
        var current: VirtualTexturePage? = page
        while (current != null) {
            val found = resident[current.pack()]
            if (found != null) {
                val scale = 1 shl (current.mip - page.mip)
                return ResolvedPage(
                    requested = page,
                    resident = current,
                    slotX = found.slotX,
                    slotY = found.slotY,
                    mipDelta = current.mip - page.mip,
                    pageScale = scale,
                )
            }
            current = desc.parentOf(current)
        }
        return null
    }

    /** Pins a page (coarsest mips are pinned so fallback always works). */
    public fun pin(page: VirtualTexturePage): Boolean {
        val found = resident[page.pack()] ?: return false
        found.state = PageState.PINNED
        return true
    }

    /**
     * Ensures the coarsest mip of [textureId] is resident and pinned.
     * Returns pages that still need uploading (usually 0 or 1).
     */
    public fun ensureCoarsestMip(textureId: Int): List<VirtualTexturePage> {
        val desc = textures[textureId] ?: return emptyList()
        val coarsest = desc.mipLevels - 1
        val needed = mutableListOf<VirtualTexturePage>()
        for (y in 0 until desc.pagesY(coarsest)) {
            for (x in 0 until desc.pagesX(coarsest)) {
                val page = VirtualTexturePage(textureId, coarsest, x, y)
                if (resident[page.pack()] == null) {
                    if (uploadNow(page)) {
                        pin(page)
                    } else {
                        needed += page
                    }
                } else {
                    pin(page)
                }
            }
        }
        return needed
    }

    private fun uploadNow(page: VirtualTexturePage): Boolean {
        val desc = textures[page.textureId] ?: return false
        if (residentBytes + desc.pageBytes > budgetBytes) return false
        val slot = freeSlots.removeFirstOrNull() ?: return false
        resident[page.pack()] =
            ResidentPage(page, slot.first, slot.second, currentFrame)
        requested.remove(page.pack())
        return true
    }

    /**
     * One streaming step: ingest [feedback], evict, upload by priority.
     * Priority = coveragePixels, but a page whose parent is also
     * missing is deprioritised below its parent (fallback first).
     */
    @Suppress("LongMethod")
    public fun planFrame(feedback: List<PageFeedback>): StreamingPlan {
        currentFrame++
        val coverage = mutableMapOf<Long, Int>()
        val pagesByKey = mutableMapOf<Long, VirtualTexturePage>()
        for (sample in feedback) {
            val key = sample.page.pack()
            coverage[key] = (coverage[key] ?: 0) + max(sample.coveragePixels, 1)
            pagesByKey[key] = sample.page
            resident[key]?.lastUsedFrame = currentFrame
        }
        val missing =
            coverage.keys
                .filter { it !in resident }
                .map { pagesByKey.getValue(it) }
        missing.forEach { requested += it.pack() }
        val prioritised =
            missing.sortedWith(
                compareByDescending<VirtualTexturePage> { page ->
                    val desc = textures[page.textureId]
                    val parentMissing =
                        desc?.parentOf(page)?.let { it.pack() !in resident } ?: false
                    // Parent-missing pages sort after their parents.
                    (coverage[page.pack()] ?: 0) - if (parentMissing) Int.MAX_VALUE / 2 else 0
                }.thenBy { it.textureId }
                    .thenBy { it.mip }
                    .thenBy { it.pageY }
                    .thenBy { it.pageX },
            )
        val evictions = mutableListOf<VirtualTexturePage>()
        val uploads = mutableListOf<VirtualTexturePage>()
        for (page in prioritised) {
            if (uploads.size >= maxUploadsPerFrame) break
            val desc = textures[page.textureId] ?: continue
            // Make room: evict LRU unpinned, grace-expired pages.
            while (residentBytes + desc.pageBytes > budgetBytes || freeSlots.isEmpty()) {
                val victim =
                    resident.values
                        .filter {
                            it.state != PageState.PINNED &&
                                currentFrame - it.lastUsedFrame > evictionGraceFrames &&
                                it.page.pack() !in coverage
                        }.minWithOrNull(
                            compareBy({ it.lastUsedFrame }, { it.page.textureId }, { it.page.mip }),
                        )
                        ?: break
                resident.remove(victim.page.pack())
                freeSlots.addLast(victim.slotX to victim.slotY)
                evictions += victim.page
            }
            if (uploadNow(page)) {
                uploads += page
            }
        }
        return StreamingPlan(
            uploads = uploads,
            evictions = evictions,
            residentBytes = residentBytes,
            budgetBytes = budgetBytes,
            missingRequested = requested.count { it !in resident },
        )
    }

    /** Page-table entry for the indirection texture: slot + mip delta. */
    public fun pageTableEntry(page: VirtualTexturePage): PageTableEntry {
        val resolved = resolve(page)
        return if (resolved == null) {
            PageTableEntry(resident = false, slotX = 0, slotY = 0, mipDelta = 0)
        } else {
            PageTableEntry(
                resident = true,
                slotX = resolved.slotX,
                slotY = resolved.slotY,
                mipDelta = resolved.mipDelta,
            )
        }
    }

    /** UV into the physical atlas for a virtual UV sample. */
    public fun atlasUv(
        page: VirtualTexturePage,
        localU: Float,
        localV: Float,
    ): Vec2? {
        val resolved = resolve(page) ?: return null
        val desc = textures[page.textureId] ?: return null
        // Position inside the resident (possibly coarser) page.
        val scale = resolved.pageScale.toFloat()
        val offsetX = (page.pageX % resolved.pageScale) / scale
        val offsetY = (page.pageY % resolved.pageScale) / scale
        val inPageU = offsetX + localU.coerceIn(0f, 1f) / scale
        val inPageV = offsetY + localV.coerceIn(0f, 1f) / scale
        val slotU = (resolved.slotX + inPageU) / atlasSlotsX
        val slotV = (resolved.slotY + inPageV) / atlasSlotsY
        // Border inset so linear filtering does not bleed across slots.
        val inset = 0.5f / (atlasSlotsX * desc.pageSize)
        return Vec2(
            slotU.coerceIn(inset, 1f - inset),
            slotV.coerceIn(inset, 1f - inset),
        )
    }

    public fun describe(): String =
        "virtualTexturing resident=$residentCount/$atlasCapacity " +
            "bytes=$residentBytes/$budgetBytes requested=${requested.size} frame=$currentFrame"
}

/** A sample resolved to a resident page. */
public data class ResolvedPage(
    public val requested: VirtualTexturePage,
    public val resident: VirtualTexturePage,
    public val slotX: Int,
    public val slotY: Int,
    public val mipDelta: Int,
    public val pageScale: Int,
)

/** Indirection-texture entry (RGBA8-encodable). */
public data class PageTableEntry(
    public val resident: Boolean,
    public val slotX: Int,
    public val slotY: Int,
    public val mipDelta: Int,
) {
    /** Packs into one texel: R=slotX, G=slotY, B=mipDelta, A=resident. */
    public fun packRgba(): Int =
        (slotX and 0xFF) or
            ((slotY and 0xFF) shl 8) or
            ((mipDelta and 0xFF) shl 16) or
            ((if (resident) 255 else 0) shl 24)

    public companion object {
        public fun unpackRgba(packed: Int): PageTableEntry =
            PageTableEntry(
                resident = (packed ushr 24) != 0,
                slotX = packed and 0xFF,
                slotY = (packed ushr 8) and 0xFF,
                mipDelta = (packed ushr 16) and 0xFF,
            )
    }
}

/**
 * Feedback buffer analysis: deduplicates raw per-pixel page requests
 * (as read back from a feedback render target) into coverage-weighted
 * [PageFeedback], dropping the sentinel "no sample" value.
 */
public object FeedbackAnalyzer {
    public const val NO_SAMPLE: Long = -1L

    public fun analyze(rawRequests: LongArray): List<PageFeedback> {
        val coverage = mutableMapOf<Long, Int>()
        for (raw in rawRequests) {
            if (raw == NO_SAMPLE) continue
            coverage[raw] = (coverage[raw] ?: 0) + 1
        }
        return coverage.entries
            .sortedBy { it.key }
            .map { (packed, count) -> PageFeedback(VirtualTexturePage.unpack(packed), count) }
    }

    /** Feedback a camera would generate for a grid of UV samples. */
    public fun synthesize(
        desc: VirtualTextureDesc,
        samples: List<Triple<Float, Float, Int>>,
    ): List<PageFeedback> {
        val coverage = mutableMapOf<Long, Int>()
        val pages = mutableMapOf<Long, VirtualTexturePage>()
        for ((u, v, mip) in samples) {
            val page = desc.pageAt(u, v, mip)
            coverage[page.pack()] = (coverage[page.pack()] ?: 0) + 1
            pages[page.pack()] = page
        }
        return coverage.entries
            .sortedBy { it.key }
            .map { (packed, count) -> PageFeedback(pages.getValue(packed), count) }
    }
}
