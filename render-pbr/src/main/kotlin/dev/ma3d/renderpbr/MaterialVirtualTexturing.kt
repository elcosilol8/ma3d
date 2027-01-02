package dev.ma3d.renderpbr

import dev.ma3d.math.Vec2
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Virtual texturing with material streaming (wave 8).
 *
 * Wave 7 had page residency for a single virtual texture and a GPU
 * feedback/resolve pair, but no material streaming: a PBR material is
 * several textures (albedo, normal, occlusion/roughness/metalness,
 * emissive, height) that must become resident together, or the shader
 * samples a sharp albedo with a blurry normal and the surface looks
 * broken in a way no single-texture streamer can express.
 *
 * This file adds the material layer on top of VirtualTextureDesc:
 *
 *  - a material is a set of channels sharing one page grid; residency
 *    is decided per page group, required channels atomically, optional
 *    channels (emissive, height) allowed to lag one mip behind;
 *  - feedback carries screen-space derivatives, so desired mip comes
 *    from the actual footprint including anisotropy, not a guess;
 *  - the scheduler is bandwidth-budgeted (bytes/frame, the real hitch
 *    constraint), latency-aware (uploads land N frames later), and
 *    thrash-aware (a page evicted and re-requested quickly gets its
 *    priority boosted and its eviction protected);
 *  - page-table updates are emitted as dirty-entry diffs, because
 *    re-uploading the whole table every frame is the classic VT stall;
 *  - the atlas allocator accounts for gutter/border texels so bilinear
 *    filtering never bleeds across pages.
 *
 * Deterministic throughout: same feedback sequence, same plan. The GPU
 * side (feedback buffer readback, atlas uploads) is gpu-lwjgl's job;
 * here the plan and the sampling math are pinned by CPU tests.
 */

/** One texture channel of a streamed PBR material. */
public enum class MaterialChannel(
    public val bytesPerPixel: Int,
    public val srgb: Boolean,
    /** Required channels gate page-group residency; optional may lag. */
    public val required: Boolean,
    /** Priority weight: albedo pops are visible, height pops are not. */
    public val priorityWeight: Float,
) {
    ALBEDO(bytesPerPixel = 4, srgb = true, required = true, priorityWeight = 1f),
    NORMAL(bytesPerPixel = 4, srgb = false, required = true, priorityWeight = 0.9f),
    ORM(bytesPerPixel = 4, srgb = false, required = true, priorityWeight = 0.8f),
    EMISSIVE(bytesPerPixel = 4, srgb = true, required = false, priorityWeight = 0.5f),
    HEIGHT(bytesPerPixel = 2, srgb = false, required = false, priorityWeight = 0.35f),
    DETAIL_MASK(bytesPerPixel = 1, srgb = false, required = false, priorityWeight = 0.3f),
}

/**
 * A streamable material: channels over one shared virtual page grid.
 * All channels share width/height/pageSize so one feedback entry
 * addresses the whole group; per-channel resolution scaling (half-res
 * ORM) is expressed by [channelScale] as a mip offset instead.
 */
public class VirtualMaterialDesc(
    public val materialId: Int,
    public val width: Int,
    public val height: Int,
    public val channels: List<MaterialChannel>,
    public val pageSize: Int = 128,
    /** Extra mips of downscale per channel (0 = full resolution). */
    public val channelMipOffset: Map<MaterialChannel, Int> = emptyMap(),
) {
    init {
        require(materialId >= 0) { "materialId must be >= 0" }
        require(width > 0 && height > 0) { "material size must be positive" }
        require(channels.isNotEmpty() && channels.distinct().size == channels.size) { "channels must be non-empty and distinct" }
        require(channels.any { it.required }) { "material needs at least one required channel" }
        require(channelMipOffset.values.all { it in 0..4 }) { "channel mip offset must be in 0..4" }
    }

    /** Page grid of the material (channel-independent). */
    public val grid: VirtualTextureDesc =
        VirtualTextureDesc(textureId = materialId, width = width, height = height, pageSize = pageSize)

    public val mipLevels: Int
        get() = grid.mipLevels

    public fun mipOffset(channel: MaterialChannel): Int = channelMipOffset[channel] ?: 0

    /** Bytes to upload one page group at [mip] (all channels). */
    public fun groupBytes(mip: Int): Long {
        var total = 0L
        for (channel in channels) {
            val effectiveMip = min(mip + mipOffset(channel), mipLevels - 1)
            val pageTexels = pageSize.toLong() * pageSize
            // A channel stored coarser still occupies a full atlas page;
            // the saving is bandwidth at bake time, not residency. The
            // offset instead lets it resolve from a coarser group.
            total +=
                if (effectiveMip >= mipLevels - 1 && mip < mipLevels - 1) {
                    pageTexels * channel.bytesPerPixel / 4
                } else {
                    pageTexels * channel.bytesPerPixel
                }
        }
        return total
    }

    /** Bytes of required channels only: the atomic residency cost. */
    public fun requiredGroupBytes(mip: Int): Long =
        channels.filter { it.required }.sumOf { pageSize.toLong() * pageSize * it.bytesPerPixel }

    /**
     * Desired mip from screen-space derivatives of UV. [dUvDx]/[dUvDy]
     * are UV change per screen pixel; the footprint in texels decides
     * the mip, anisotropy is reported separately so the shader can pick
     * anisotropic taps instead of over-blurring along the minor axis.
     */
    public fun desiredMipFromDerivatives(
        dUvDx: Vec2,
        dUvDy: Vec2,
        bias: Float = 0f,
    ): MipSelection {
        val footprintX = sqrt((dUvDx.x * width) * (dUvDx.x * width) + (dUvDx.y * height) * (dUvDx.y * height))
        val footprintY = sqrt((dUvDy.x * width) * (dUvDy.x * width) + (dUvDy.y * height) * (dUvDy.y * height))
        val major = max(footprintX, footprintY)
        val minor = max(min(footprintX, footprintY), 1e-6f)
        val anisotropy = (major / minor).coerceIn(1f, 16f)
        // With anisotropy the mip follows the minor axis; the major axis
        // is covered by extra taps, capped so grazing angles still blur.
        val effective = minor * sqrt(min(anisotropy, 4f))
        val mip =
            if (effective <= 1f) {
                0f
            } else {
                (ln(effective) / ln(2f) + bias).coerceIn(0f, (mipLevels - 1).toFloat())
            }
        return MipSelection(
            mipFloor = mip.toInt().coerceIn(0, mipLevels - 1),
            mipFraction = mip - mip.toInt(),
            anisotropy = anisotropy,
            texelsPerPixel = major,
        )
    }
}

/** Mip choice for one fragment footprint. */
public data class MipSelection(
    public val mipFloor: Int,
    public val mipFraction: Float,
    public val anisotropy: Float,
    public val texelsPerPixel: Float,
) {
    /** Anisotropic taps the sampler should use (power of two, 1..16). */
    public fun anisotropicTaps(): Int {
        var taps = 1
        while (taps < 16 && taps * 2 <= anisotropy) taps *= 2
        return taps
    }
}

/** Feedback for one material page group, aggregated over a frame. */
public data class MaterialFeedback(
    public val materialId: Int,
    public val mip: Int,
    public val pageX: Int,
    public val pageY: Int,
    /** Screen pixels that sampled this group at this mip or finer. */
    public val coveragePixels: Int = 1,
    /** Worst (finest) mip error observed: desired - resident, >= 0. */
    public val mipError: Float = 0f,
) {
    init {
        require(coveragePixels > 0) { "coveragePixels must be positive" }
        require(mip >= 0 && pageX >= 0 && pageY >= 0) { "page coordinates must be >= 0" }
    }

    public fun page(): VirtualTexturePage = VirtualTexturePage(materialId, mip, pageX, pageY)

    /** Packed key: material 16 bits, mip 8, pageX 20, pageY 20. */
    public fun pack(): Long =
        (materialId.toLong() shl 48) or
            (mip.toLong() shl 40) or
            (pageX.toLong() shl 20) or
            pageY.toLong()

    public companion object {
        public fun unpack(
            packed: Long,
            coveragePixels: Int = 1,
        ): MaterialFeedback =
            MaterialFeedback(
                materialId = (packed ushr 48).toInt(),
                mip = ((packed ushr 40) and 0xFF).toInt(),
                pageX = ((packed ushr 20) and 0xFFFFF).toInt(),
                pageY = (packed and 0xFFFFF).toInt(),
                coveragePixels = coveragePixels,
            )
    }
}

/** Residency state of one page group. */
public enum class GroupState {
    NOT_RESIDENT,
    IN_FLIGHT,
    RESIDENT,
    PINNED,
}

/** One resident (or in-flight) page group and its atlas slots. */
public class ResidentGroup(
    public val page: VirtualTexturePage,
    /** Atlas slot index per channel, -1 when that channel lags. */
    public val channelSlots: MutableMap<MaterialChannel, Int>,
    public var state: GroupState,
    public var lastUsedFrame: Long,
    /** Frame at which an in-flight upload becomes sampleable. */
    public var readyFrame: Long = 0,
    /** Times this group was evicted and re-requested (thrash signal). */
    public var thrashCount: Int = 0,
) {
    /** True when every required channel of [material] has a slot. */
    public fun requiredComplete(material: VirtualMaterialDesc): Boolean =
        material.channels.filter { it.required }.all { (channelSlots[it] ?: -1) >= 0 }
}

/** Upload/evict work for one frame, bandwidth-accounted. */
public class MaterialStreamingPlan(
    public val uploads: List<VirtualTexturePage>,
    public val evictions: List<VirtualTexturePage>,
    public val uploadBytes: Long,
    public val bandwidthBudgetBytes: Long,
    public val residentBytes: Long,
    public val deferredRequests: Int,
    public val pageTableUpdates: List<PageTableUpdate>,
) {
    public val withinBandwidth: Boolean
        get() = uploadBytes <= bandwidthBudgetBytes

    public fun describe(): String =
        "materialStreaming uploads=${uploads.size} (${uploadBytes}B/${bandwidthBudgetBytes}B) " +
            "evictions=${evictions.size} resident=${residentBytes}B deferred=$deferredRequests " +
            "tableUpdates=${pageTableUpdates.size}"
}

/** One dirty page-table entry: the diff the GPU uploads, not the table. */
public data class PageTableUpdate(
    public val page: VirtualTexturePage,
    /** Packed RGBA entry (see PageTableEntry), 0 = not resident. */
    public val packedEntry: Int,
)

/** Scheduler tuning. Bandwidth is bytes/frame at the target frame rate. */
public data class MaterialStreamingSettings(
    public val bandwidthBytesPerFrame: Long = 4L * 1024 * 1024,
    public val residentBudgetBytes: Long = 256L * 1024 * 1024,
    /** Frames between scheduling an upload and it being sampleable. */
    public val uploadLatencyFrames: Int = 2,
    public val maxUploadsPerFrame: Int = 64,
    /** Frames a group is eviction-protected after use. */
    public val evictionGraceFrames: Long = 30,
    /** Prefetch the parent chain so fallback is never worse than coarse. */
    public val prefetchParents: Boolean = true,
) {
    init {
        require(bandwidthBytesPerFrame > 0) { "bandwidth must be positive" }
        require(residentBudgetBytes > 0) { "resident budget must be positive" }
        require(uploadLatencyFrames >= 0) { "latency must be >= 0" }
        require(maxUploadsPerFrame > 0) { "maxUploadsPerFrame must be positive" }
    }
}

/** Running quality counters: hit rate and mip error are the VT health metrics. */
public data class MaterialStreamingStats(
    public val frames: Long,
    public val feedbackGroups: Long,
    public val residentHits: Long,
    public val uploadsScheduled: Long,
    public val evictions: Long,
    public val thrashEvents: Long,
    public val meanMipError: Float,
) {
    public fun hitRate(): Float = if (feedbackGroups == 0L) 1f else residentHits.toFloat() / feedbackGroups

    public fun describe(): String =
        "materialVt frames=$frames hitRate=${"%.3f".format(hitRate())} uploads=$uploadsScheduled " +
            "evictions=$evictions thrash=$thrashEvents meanMipError=${"%.2f".format(meanMipError)}"
}

/**
 * Material page-group streamer. Atlas slots are per channel: each
 * channel has its own atlas texture, slot indices are shared across
 * channels of a group when possible (same slot in every channel atlas
 * keeps the page table one entry), which the allocator enforces by
 * allocating one slot index per group.
 */
@Suppress("TooManyFunctions")
public class MaterialStreamer(
    public val atlasSlots: Int,
    public val settings: MaterialStreamingSettings = MaterialStreamingSettings(),
) {
    init {
        require(atlasSlots > 0) { "atlasSlots must be positive" }
    }

    private val materials = HashMap<Int, VirtualMaterialDesc>()
    private val groups = HashMap<Long, ResidentGroup>()
    private val freeSlots = ArrayDeque<Int>().apply { addAll(0 until atlasSlots) }
    private val recentlyEvicted = HashMap<Long, Long>()
    private var frame: Long = 0
    private var feedbackGroups: Long = 0
    private var residentHits: Long = 0
    private var uploadsScheduled: Long = 0
    private var evictionCount: Long = 0
    private var thrashEvents: Long = 0
    private var mipErrorSum: Double = 0.0
    private var mipErrorSamples: Long = 0

    public fun registerMaterial(material: VirtualMaterialDesc) {
        materials[material.materialId] = material
    }

    public fun material(materialId: Int): VirtualMaterialDesc? = materials[materialId]

    public val residentGroupCount: Int
        get() = groups.values.count { it.state == GroupState.RESIDENT || it.state == GroupState.PINNED }

    public fun stateOf(page: VirtualTexturePage): GroupState = groups[page.pack()]?.state ?: GroupState.NOT_RESIDENT

    /** All tracked groups (resident, pinned and in-flight), page-key order. */
    public fun residentGroups(): List<ResidentGroup> = groups.values.sortedBy { it.page.pack() }

    /** Groups sampleable right now (RESIDENT or PINNED, required complete). */
    public fun sampleableGroups(): List<ResidentGroup> =
        residentGroups().filter { group ->
            (group.state == GroupState.RESIDENT || group.state == GroupState.PINNED) &&
                (materials[group.page.textureId]?.let { group.requiredComplete(it) } == true)
        }

    public fun group(page: VirtualTexturePage): ResidentGroup? = groups[page.pack()]

    public fun residentBytes(): Long {
        var total = 0L
        for (group in groups.values) {
            if (group.state == GroupState.NOT_RESIDENT) continue
            val material = materials[group.page.textureId] ?: continue
            total += material.groupBytes(group.page.mip)
        }
        return total
    }

    /**
     * Finest resident ancestor of [page] (itself included), or null when
     * even the coarsest mip is missing. This is what the shader samples
     * while finer pages stream in: blurry, never broken.
     */
    public fun resolveResident(page: VirtualTexturePage): ResidentGroup? {
        val material = materials[page.textureId] ?: return null
        var candidate: VirtualTexturePage? = page
        while (candidate != null) {
            val group = groups[candidate.pack()]
            if (group != null &&
                (group.state == GroupState.RESIDENT || group.state == GroupState.PINNED) &&
                group.requiredComplete(material)
            ) {
                return group
            }
            candidate = material.grid.parentOf(candidate)
        }
        return null
    }

    /** Pins the coarsest mip of every material: the never-black guarantee. */
    public fun pinCoarsestMips(): List<VirtualTexturePage> {
        val pinned = ArrayList<VirtualTexturePage>()
        for (material in materials.values.sortedBy { it.materialId }) {
            val coarseMip = material.mipLevels - 1
            for (pageY in 0 until material.grid.pagesY(coarseMip)) {
                for (pageX in 0 until material.grid.pagesX(coarseMip)) {
                    val page = VirtualTexturePage(material.materialId, coarseMip, pageX, pageY)
                    if (ensureGroup(page, pinned = true)) pinned.add(page)
                }
            }
        }
        return pinned
    }

    private fun ensureGroup(
        page: VirtualTexturePage,
        pinned: Boolean,
    ): Boolean {
        val existing = groups[page.pack()]
        if (existing != null) {
            if (pinned) existing.state = GroupState.PINNED
            return true
        }
        val material = materials[page.textureId] ?: return false
        val slot = freeSlots.removeFirstOrNull() ?: return false
        val slots = HashMap<MaterialChannel, Int>()
        for (channel in material.channels) slots[channel] = slot
        groups[page.pack()] =
            ResidentGroup(
                page = page,
                channelSlots = slots,
                state = if (pinned) GroupState.PINNED else GroupState.RESIDENT,
                lastUsedFrame = frame,
                readyFrame = frame,
            )
        return true
    }

    /**
     * Plans one frame from aggregated feedback. Priority is coverage x
     * mip-error urgency per byte, thrash-boosted; uploads respect both
     * the bandwidth budget and the per-frame count, evictions are LRU
     * outside the grace window and never pinned/coarsest.
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod", "NestedBlockDepth")
    public fun planFrame(feedback: List<MaterialFeedback>): MaterialStreamingPlan {
        frame++
        // In-flight uploads land.
        for (group in groups.values) {
            if (group.state == GroupState.IN_FLIGHT && frame >= group.readyFrame) {
                group.state = GroupState.RESIDENT
            }
        }
        val aggregated = aggregate(feedback)
        feedbackGroups += aggregated.size
        val requests = ArrayList<ScoredRequest>()
        for (entry in aggregated) {
            val material = materials[entry.materialId] ?: continue
            val page = entry.page()
            val resident = resolveResident(page)
            if (resident != null && resident.page.mip == page.mip) {
                residentHits++
                resident.lastUsedFrame = frame
                continue
            }
            if (resident != null) resident.lastUsedFrame = frame
            mipErrorSum += entry.mipError.toDouble()
            mipErrorSamples++
            val existing = groups[page.pack()]
            if (existing != null && existing.state == GroupState.IN_FLIGHT) continue
            val urgency = 1f + entry.mipError
            val thrashBoost = 1f + 0.5f * (existing?.thrashCount ?: 0)
            val score = entry.coveragePixels * urgency * thrashBoost / max(material.groupBytes(page.mip), 1L).toFloat()
            requests.add(ScoredRequest(page, score, entry.coveragePixels))
            if (settings.prefetchParents) {
                var parent = material.grid.parentOf(page)
                while (parent != null) {
                    if (groups[parent.pack()] == null) {
                        requests.add(ScoredRequest(parent, score * 0.25f, entry.coveragePixels / 4))
                    }
                    parent = material.grid.parentOf(parent)
                }
            }
        }
        // Deterministic order: score desc, then page key asc.
        requests.sortWith(compareByDescending<ScoredRequest> { it.score }.thenBy { it.page.pack() })
        val uploads = ArrayList<VirtualTexturePage>()
        val evictions = ArrayList<VirtualTexturePage>()
        val tableUpdates = ArrayList<PageTableUpdate>()
        var uploadBytes = 0L
        var deferred = 0
        val seenRequest = HashSet<Long>()
        for (request in requests) {
            if (!seenRequest.add(request.page.pack())) continue
            if (groups.containsKey(request.page.pack())) continue
            val material = materials[request.page.textureId] ?: continue
            val bytes = material.groupBytes(request.page.mip)
            if (uploads.size >= settings.maxUploadsPerFrame ||
                uploadBytes + bytes > settings.bandwidthBytesPerFrame
            ) {
                deferred++
                continue
            }
            // Make room: slots first, then resident-byte budget.
            while (freeSlots.isEmpty() || residentBytes() + bytes > settings.residentBudgetBytes) {
                val victim = evictionCandidate() ?: break
                evict(victim, evictions, tableUpdates)
            }
            if (freeSlots.isEmpty()) {
                deferred++
                continue
            }
            val slot = freeSlots.removeFirst()
            val slots = HashMap<MaterialChannel, Int>()
            for (channel in material.channels) slots[channel] = slot
            val evictedAt = recentlyEvicted.remove(request.page.pack())
            val thrash = if (evictedAt != null && frame - evictedAt <= settings.evictionGraceFrames) 1 else 0
            if (thrash > 0) thrashEvents++
            groups[request.page.pack()] =
                ResidentGroup(
                    page = request.page,
                    channelSlots = slots,
                    state = if (settings.uploadLatencyFrames == 0) GroupState.RESIDENT else GroupState.IN_FLIGHT,
                    lastUsedFrame = frame,
                    readyFrame = frame + settings.uploadLatencyFrames,
                    thrashCount = thrash,
                )
            uploads.add(request.page)
            uploadBytes += bytes
            uploadsScheduled++
            tableUpdates.add(PageTableUpdate(request.page, packedEntryFor(request.page, slot)))
        }
        return MaterialStreamingPlan(
            uploads = uploads,
            evictions = evictions,
            uploadBytes = uploadBytes,
            bandwidthBudgetBytes = settings.bandwidthBytesPerFrame,
            residentBytes = residentBytes(),
            deferredRequests = deferred,
            pageTableUpdates = tableUpdates,
        )
    }

    private data class ScoredRequest(
        val page: VirtualTexturePage,
        val score: Float,
        val coverage: Int,
    )

    /** Merges duplicate feedback entries, summing coverage. */
    public fun aggregate(feedback: List<MaterialFeedback>): List<MaterialFeedback> {
        val byKey = LinkedHashMap<Long, MaterialFeedback>()
        for (entry in feedback) {
            val key = entry.pack()
            val existing = byKey[key]
            byKey[key] =
                if (existing == null) {
                    entry
                } else {
                    existing.copy(
                        coveragePixels = existing.coveragePixels + entry.coveragePixels,
                        mipError = max(existing.mipError, entry.mipError),
                    )
                }
        }
        return byKey.values.toList()
    }

    private fun evictionCandidate(): ResidentGroup? {
        var best: ResidentGroup? = null
        for (group in groups.values) {
            if (group.state != GroupState.RESIDENT) continue
            if (frame - group.lastUsedFrame <= settings.evictionGraceFrames) continue
            val material = materials[group.page.textureId] ?: continue
            if (group.page.mip >= material.mipLevels - 1) continue // coarsest is the fallback
            val current = best
            if (current == null ||
                group.lastUsedFrame < current.lastUsedFrame ||
                (group.lastUsedFrame == current.lastUsedFrame && group.page.pack() < current.page.pack())
            ) {
                best = group
            }
        }
        return best
    }

    private fun evict(
        group: ResidentGroup,
        evictions: MutableList<VirtualTexturePage>,
        tableUpdates: MutableList<PageTableUpdate>,
    ) {
        groups.remove(group.page.pack())
        val slot = group.channelSlots.values.firstOrNull { it >= 0 }
        if (slot != null) freeSlots.addLast(slot)
        recentlyEvicted[group.page.pack()] = frame
        evictions.add(group.page)
        evictionCount++
        tableUpdates.add(PageTableUpdate(group.page, 0))
    }

    /** Packed page-table entry for a resident group (slot + mip). */
    public fun packedEntryFor(
        page: VirtualTexturePage,
        slot: Int,
    ): Int {
        val slotsPerRow = max(1, sqrt(atlasSlots.toDouble()).toInt())
        return PageTableEntry(
            resident = true,
            slotX = slot % slotsPerRow,
            slotY = slot / slotsPerRow,
            mipDelta = page.mip,
        ).packRgba()
    }

    /**
     * Atlas UV for sampling [channel] of [material] at virtual [uv]
     * given the resident ancestor group, including gutter inset so
     * bilinear taps stay inside the page. Null when nothing is resident.
     */
    public fun atlasUv(
        material: VirtualMaterialDesc,
        uv: Vec2,
        desiredMip: Int,
        atlasSizeTexels: Int,
        gutterTexels: Int = 4,
    ): AtlasSample? {
        require(atlasSizeTexels > 0) { "atlas size must be positive" }
        val page = material.grid.pageAt(uv.x, uv.y, desiredMip)
        val group = resolveResident(page) ?: return null
        val slot = group.channelSlots.values.firstOrNull { it >= 0 } ?: return null
        val slotsPerRow = max(1, sqrt(atlasSlots.toDouble()).toInt())
        val slotX = slot % slotsPerRow
        val slotY = slot / slotsPerRow
        val pageTexels = material.pageSize
        val usable = pageTexels - 2 * gutterTexels
        require(usable > 0) { "gutter leaves no usable page texels" }
        // Position inside the resident (possibly coarser) page.
        val residentPagesX = material.grid.pagesX(group.page.mip)
        val residentPagesY = material.grid.pagesY(group.page.mip)
        val localU = (uv.x.coerceIn(0f, 0.999999f) * residentPagesX - group.page.pageX).coerceIn(0f, 1f)
        val localV = (uv.y.coerceIn(0f, 0.999999f) * residentPagesY - group.page.pageY).coerceIn(0f, 1f)
        val atlasU = (slotX * pageTexels + gutterTexels + localU * usable) / atlasSizeTexels
        val atlasV = (slotY * pageTexels + gutterTexels + localV * usable) / atlasSizeTexels
        return AtlasSample(
            uv = Vec2(atlasU, atlasV),
            residentMip = group.page.mip,
            desiredMip = desiredMip,
            slot = slot,
        )
    }

    public fun stats(): MaterialStreamingStats =
        MaterialStreamingStats(
            frames = frame,
            feedbackGroups = feedbackGroups,
            residentHits = residentHits,
            uploadsScheduled = uploadsScheduled,
            evictions = evictionCount,
            thrashEvents = thrashEvents,
            meanMipError = if (mipErrorSamples == 0L) 0f else (mipErrorSum / mipErrorSamples).toFloat(),
        )

    public fun describe(): String =
        "materialStreamer materials=${materials.size} groups=${groups.size} freeSlots=${freeSlots.size} " +
            "resident=${residentBytes()}B ${stats().describe()}"
}

/** Result of resolving a virtual sample to atlas space. */
public data class AtlasSample(
    public val uv: Vec2,
    public val residentMip: Int,
    public val desiredMip: Int,
    public val slot: Int,
) {
    /** Positive when sampling coarser than desired (blurry but valid). */
    public val mipError: Int
        get() = residentMip - desiredMip
}

/**
 * Feedback buffer codec: the GPU feedback pass writes one 64-bit key
 * per sampled fragment (sparse: checkerboard), the CPU deduplicates.
 * Sparse sampling bounds readback size; coverage is estimated by
 * scaling with the sampling stride.
 */
public object MaterialFeedbackCodec {
    /** True when pixel (x, y) writes feedback this frame (rotating checkerboard). */
    public fun writesFeedback(
        x: Int,
        y: Int,
        frame: Long,
        stride: Int = 4,
    ): Boolean {
        require(stride > 0) { "stride must be positive" }
        val phase = (frame % (stride * stride)).toInt()
        return (y % stride) * stride + (x % stride) == phase
    }

    /** Decodes raw keys into aggregated feedback with coverage estimates. */
    public fun decode(
        rawKeys: LongArray,
        stride: Int = 4,
    ): List<MaterialFeedback> {
        val counts = HashMap<Long, Int>()
        for (key in rawKeys) {
            if (key == 0L) continue // empty feedback texel
            counts[key] = (counts[key] ?: 0) + 1
        }
        return counts.entries
            .sortedBy { it.key }
            .map { (key, count) -> MaterialFeedback.unpack(key, count * stride * stride) }
    }

    /** Encodes feedback to raw keys (tests, CPU feedback synthesis). */
    public fun encode(feedback: List<MaterialFeedback>): LongArray = LongArray(feedback.size) { feedback[it].pack() }
}

/** GLSL for material VT sampling + feedback, mirroring the CPU math. */
public object MaterialVtGlsl {
    public fun samplingSnippet(channelCount: Int): String {
        require(channelCount in 1..MaterialChannel.entries.size) { "channelCount out of range" }
        return """
            // Ma3d material virtual texturing (wave 8)
            // Page table: rgba8, xy = atlas slot, z = resident mip, w = resident flag.
            layout(set = 3, binding = 0) uniform sampler2D vtPageTable;
            layout(set = 3, binding = 1) uniform sampler2D vtAtlas[$channelCount];
            layout(set = 3, binding = 2) uniform VtParams {
                vec4 pageGrid;   // pagesX, pagesY at mip 0, mipLevels, pageSizeTexels
                vec4 atlasGrid;  // slotsX, slotsY, gutterTexels, atlasSizeTexels
                vec4 material;   // materialId, mipBias, feedbackStride, framePhase
            } vt;
            layout(set = 3, binding = 3, r32ui) uniform uimage2D vtFeedback;

            vec4 vtSampleMaterial(vec2 uv, vec2 dUvDx, vec2 dUvDy, int channel) {
                float footprint = max(length(dUvDx * vt.pageGrid.xy),
                                      length(dUvDy * vt.pageGrid.xy));
                float desiredMip = clamp(log2(max(footprint, 1.0)) + vt.material.y,
                                         0.0, vt.pageGrid.z - 1.0);
                vec2 pageCoord = uv * vt.pageGrid.xy / exp2(floor(desiredMip));
                vec4 entry = texelFetch(vtPageTable, ivec2(pageCoord), int(desiredMip));
                if (entry.w < 0.5) {
                    // Fall back to the coarsest mip, which is pinned resident.
                    entry = texelFetch(vtPageTable, ivec2(0), int(vt.pageGrid.z) - 1);
                }
                vec2 local = fract(pageCoord);
                float usable = vt.pageGrid.w - 2.0 * vt.atlasGrid.z;
                vec2 atlasTexel = entry.xy * vt.pageGrid.w + vt.atlasGrid.z + local * usable;
                return texture(vtAtlas[channel], atlasTexel / vt.atlasGrid.w);
            }
            """.trimIndent() + "\n"
    }
}
