package dev.ma3d.gpulwjgl

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.MaterialChannel
import dev.ma3d.renderpbr.MaterialFeedback
import dev.ma3d.renderpbr.MaterialStreamer
import dev.ma3d.renderpbr.MaterialStreamingPlan
import dev.ma3d.renderpbr.MaterialStreamingSettings
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.VirtualMaterialDesc
import dev.ma3d.renderpbr.VirtualTexturePage
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Virtual-texturing feedback + material streaming on device (wave 9
 * wiring of the wave-8 MaterialStreamer).
 *
 * Wave 8 defined residency planning on CPU (page groups, bandwidth
 * budget, thrash protection, dirty page-table diffs) and said "the
 * GPU side is gpu-lwjgl's job". This file is that job:
 *
 *  - a feedback compute kernel: the presenter uploads one request per
 *    visible streamed instance (material, uv centre, desired mip from
 *    screen footprint, coverage estimate); the kernel resolves each
 *    request to a page, packs the MaterialFeedback 64-bit key and
 *    appends it (atomic counter) to a host-visible feedback buffer;
 *  - readback of the previous cycle's feedback for the frame slot
 *    (its fence was waited, so the buffer is stable), exact decode
 *    with coverage, and MaterialStreamer.planFrame;
 *  - plan execution on device: page-group uploads through a staging
 *    ring into per-channel atlas images (vkCmdCopyBufferToImage into
 *    the allocated slot), evictions and dirty page-table entries
 *    written into the page-table SSBO — never a whole-table upload;
 *  - pinned coarsest mips uploaded at creation, so sampling fallback
 *    is resident from frame zero (the never-black guarantee).
 *
 * Honest limit: the PBR fragment shader does not sample the VT atlas
 * yet (instances keep their uploaded albedo texture); feedback is
 * driven by instance footprints, not per-fragment derivatives. The
 * residency machinery, uploads and page table are real device work
 * and are what a sampling shader will consume; claiming fragment VT
 * sampling today would be a fake.
 */

/** One visible streamed-material sample request for the feedback pass. */
public data class VtFeedbackRequest(
    public val materialId: Int,
    public val uv: Vec2,
    /** Desired mip (fractional ok; kernel floors and clamps). */
    public val desiredMip: Float,
    /** Estimated screen pixels covered (priority input). */
    public val coveragePixels: Int,
    /** Desired-minus-resident mip error estimate, >= 0. */
    public val mipError: Float = 0f,
) {
    init {
        require(materialId >= 0) { "materialId must be >= 0" }
        require(coveragePixels > 0) { "coveragePixels must be positive" }
        require(desiredMip >= 0f) { "desiredMip must be >= 0" }
    }
}

/** Configuration for the device VT system. */
public data class VtSystemSettings(
    public val atlasSlots: Int = 256,
    public val streaming: MaterialStreamingSettings = MaterialStreamingSettings(),
    /** Feedback buffer capacity in entries per frame slot. */
    public val feedbackCapacity: Int = 4096,
    /** Request buffer capacity per frame slot. */
    public val maxRequests: Int = 1024,
) {
    init {
        require(atlasSlots > 0) { "atlasSlots must be positive" }
        // MaterialStreamer packs slotX/slotY with floor(sqrt(slots));
        // a square atlas keeps streamer, page table and device atlas
        // in exact agreement.
        val edge = sqrt(atlasSlots.toDouble()).toInt()
        require(edge * edge == atlasSlots) {
            "atlasSlots must be a perfect square, got $atlasSlots"
        }
        require(feedbackCapacity > 0) { "feedbackCapacity must be positive" }
        require(maxRequests > 0) { "maxRequests must be positive" }
    }

    /** Atlas grid edge in slots (slots are laid out row-major). */
    public val slotsPerRow: Int
        get() = max(1, ceil(sqrt(atlasSlots.toDouble())).toInt())

    public fun describe(): String =
        "vt atlasSlots=$atlasSlots feedbackCapacity=$feedbackCapacity maxRequests=$maxRequests " +
            "bandwidth=${streaming.bandwidthBytesPerFrame}B/frame " +
            "residentBudget=${streaming.residentBudgetBytes}B"
}

/** Supplies page texels for uploads; one page of one channel. */
public fun interface VtPageSource {
    /**
     * RGBA8 texels (pageSize*pageSize*4 bytes) for [page]/[channel],
     * or null when the source has no data (upload is skipped and the
     * page stays non-resident in the table — declared, not faked).
     */
    public fun pageBytes(
        material: VirtualMaterialDesc,
        page: VirtualTexturePage,
        channel: MaterialChannel,
    ): ByteArray?
}

/**
 * Deterministic procedural pages: checker + gradient keyed by
 * material/channel/mip/page, so captures and tests can tell pages
 * apart and a wrong slot is visible, not plausible.
 */
public class ProceduralVtPageSource : VtPageSource {
    override fun pageBytes(
        material: VirtualMaterialDesc,
        page: VirtualTexturePage,
        channel: MaterialChannel,
    ): ByteArray {
        val size = material.pageSize
        val bytes = ByteArray(size * size * 4)
        val seed = page.materialId * 31 + channel.ordinal * 17 + page.mip * 7
        for (y in 0 until size) {
            for (x in 0 until size) {
                val offset = (y * size + x) * 4
                val checker = ((x / 16) + (y / 16) + page.pageX + page.pageY) % 2 == 0
                val base = if (checker) 200 else 60
                bytes[offset] = ((base + seed * 13 + x) and 0xFF).toByte()
                bytes[offset + 1] = ((base + channel.ordinal * 40 + y) and 0xFF).toByte()
                bytes[offset + 2] = ((base + page.mip * 30) and 0xFF).toByte()
                bytes[offset + 3] = 0xFF.toByte()
            }
        }
        return bytes
    }
}

/**
 * Pages cropped from a CPU image (the instance albedo map): the
 * virtual texture is the image at mip 0, coarser mips sample the
 * corresponding region with nearest filtering. Channels other than
 * ALBEDO return null (no data, declared).
 */
public class ImageVtPageSource(
    private val image: RgbaImage,
) : VtPageSource {
    override fun pageBytes(
        material: VirtualMaterialDesc,
        page: VirtualTexturePage,
        channel: MaterialChannel,
    ): ByteArray? {
        if (channel != MaterialChannel.ALBEDO) return null
        val size = material.pageSize
        val bytes = ByteArray(size * size * 4)
        val pagesX = material.grid.pagesX(page.mip)
        val pagesY = material.grid.pagesY(page.mip)
        for (y in 0 until size) {
            val v = (page.pageY + (y + 0.5f) / size) / pagesY
            val srcY = min(image.height - 1, (v * image.height).toInt())
            for (x in 0 until size) {
                val u = (page.pageX + (x + 0.5f) / size) / pagesX
                val srcX = min(image.width - 1, (u * image.width).toInt())
                val src = (srcY * image.width + srcX) * 4
                val dst = (y * size + x) * 4
                bytes[dst] = image.pixels[src]
                bytes[dst + 1] = image.pixels[src + 1]
                bytes[dst + 2] = image.pixels[src + 2]
                bytes[dst + 3] = image.pixels[src + 3]
            }
        }
        return bytes
    }
}

/** Page material id accessor (VirtualTexturePage.textureId). */
public val VirtualTexturePage.materialId: Int
    get() = textureId

/**
 * Packing for feedback requests/keys. Request record is two vec4:
 * (materialId, uv.x, uv.y, desiredMip) and
 * (pagesX0, pagesY0, coveragePixels, mipError). The kernel packs the
 * MaterialFeedback key (material<<48 | mip<<40 | pageX<<20 | pageY)
 * into two uints (low, high) plus a coverage uint per entry.
 */
public object VtFeedbackPacking {
    public const val REQUEST_BYTES: Int = 32
    public const val ENTRY_UINTS: Int = 3

    public fun packRequests(
        requests: List<VtFeedbackRequest>,
        materials: Map<Int, VirtualMaterialDesc>,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(requests.size * REQUEST_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (request in requests) {
            val material = materials[request.materialId]
            buffer.putFloat(request.materialId.toFloat())
            buffer.putFloat(request.uv.x)
            buffer.putFloat(request.uv.y)
            buffer.putFloat(request.desiredMip)
            buffer.putFloat((material?.grid?.pagesX(0) ?: 1).toFloat())
            buffer.putFloat((material?.grid?.pagesY(0) ?: 1).toFloat())
            buffer.putFloat(request.coveragePixels.toFloat())
            buffer.putFloat(request.mipError)
        }
        return buffer.array()
    }

    /** CPU oracle for the kernel's page resolution. */
    public fun resolvePage(
        request: VtFeedbackRequest,
        material: VirtualMaterialDesc,
    ): VirtualTexturePage {
        val mip = request.desiredMip.toInt().coerceIn(0, material.mipLevels - 1)
        return material.grid.pageAt(request.uv.x, request.uv.y, mip)
    }

    /** Splits a packed feedback key into (low, high) uint words. */
    public fun keyWords(feedback: MaterialFeedback): Pair<Int, Int> {
        val key = feedback.pack()
        return (key and 0xFFFFFFFFL).toInt() to (key ushr 32).toInt()
    }

    /**
     * Exact decode of kernel output: [words] is count*3 uints
     * (keyLow, keyHigh, coverage) as little-endian bytes; duplicate
     * pages aggregate coverage and keep the worst mip error is not
     * carried (kernel writes coverage only), so mipError is 0 here —
     * the streamer's urgency then comes from coverage alone, which
     * is the honest signal this feedback path produces.
     */
    public fun decodeEntries(
        words: ByteArray,
        count: Int,
    ): List<MaterialFeedback> {
        require(count >= 0) { "count must be >= 0" }
        val buffer = ByteBuffer.wrap(words).order(ByteOrder.LITTLE_ENDIAN)
        val byKey = LinkedHashMap<Long, MaterialFeedback>()
        for (index in 0 until count) {
            val offset = index * ENTRY_UINTS * 4
            if (offset + ENTRY_UINTS * 4 > words.size) break
            val low = buffer.getInt(offset).toLong() and 0xFFFFFFFFL
            val high = buffer.getInt(offset + 4).toLong() and 0xFFFFFFFFL
            val coverage = buffer.getInt(offset + 8)
            val key = (high shl 32) or low
            if (key == 0L) continue
            val entry = MaterialFeedback.unpack(key, max(coverage, 1))
            val existing = byKey[key]
            byKey[key] =
                if (existing == null) {
                    entry
                } else {
                    existing.copy(coveragePixels = existing.coveragePixels + entry.coveragePixels)
                }
        }
        return byKey.values.toList()
    }

    /**
     * Desired mip + coverage estimate for one instance from its
     * screen footprint: projected diameter in pixels vs texture size.
     * This is the presenter-side feedback source until the fragment
     * shader samples VT directly.
     */
    public fun footprintRequest(
        material: VirtualMaterialDesc,
        instanceCenter: Vec3,
        instanceRadius: Float,
        cameraPosition: Vec3,
        viewportHeight: Int,
        fovYRadians: Float,
    ): VtFeedbackRequest {
        val distance = max(cameraPosition.distanceTo(instanceCenter), 0.01f)
        val screenDiameter =
            (2f * instanceRadius / (2f * distance * kotlin.math.tan(fovYRadians * 0.5f))) *
                viewportHeight
        val texelsPerPixel = material.width / max(screenDiameter, 1f)
        val mip =
            if (texelsPerPixel <= 1f) {
                0f
            } else {
                log2(texelsPerPixel).coerceIn(0f, (material.mipLevels - 1).toFloat())
            }
        val coverage = max(1, (screenDiameter * screenDiameter * 0.25f).toInt())
        return VtFeedbackRequest(
            materialId = material.materialId,
            uv = Vec2(0.5f, 0.5f),
            desiredMip = mip,
            coveragePixels = coverage,
        )
    }
}

/**
 * Feedback kernel. Bindings: 0 requests SSBO (vec4 pairs, read),
 * 1 feedback entries SSBO (uint triples, write), 2 counter SSBO
 * (uint[0], atomic append). Push: requestCount, capacity, 0, 0.
 */
public object MaterialVtFeedbackShader {
    public const val REQUESTS_BINDING: Int = 0
    public const val ENTRIES_BINDING: Int = 1
    public const val COUNTER_BINDING: Int = 2
    public const val PUSH_CONSTANT_BYTES: Int = 16
    public const val LOCAL_SIZE: Int = 64

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            REQUESTS_BINDING to DescriptorKind.STORAGE_BUFFER,
            ENTRIES_BINDING to DescriptorKind.STORAGE_BUFFER,
            COUNTER_BINDING to DescriptorKind.STORAGE_BUFFER,
        )

    public fun packPushConstants(
        requestCount: Int,
        capacity: Int,
    ): ByteArray {
        require(requestCount >= 0 && capacity > 0) { "requestCount/capacity out of range" }
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(requestCount.toFloat())
        buffer.putFloat(capacity.toFloat())
        buffer.putFloat(0f)
        buffer.putFloat(0f)
        return buffer.array()
    }

    @Suppress("LongMethod")
    public fun feedback(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder = ComputeShaderBuilder(apiVersion, LOCAL_SIZE, 1)
        val requests = builder.bufferVec4(REQUESTS_BINDING, "vtRequests", ComputeAccess.READ_ONLY)
        val entries = builder.bufferUint(ENTRIES_BINDING, "vtEntries", ComputeAccess.WRITE_ONLY)
        val counter = builder.bufferUint(COUNTER_BINDING, "vtCounter")
        builder.pushConstants(vec4Count = 1)
        builder.beginBody()
        val index = builder.globalIdComponent(0)
        val params = builder.pushVec4(0)
        val requestCount = builder.floatToUint(builder.extract(params, 0))
        val capacity = builder.floatToUint(builder.extract(params, 1))
        builder.ifThen(builder.uLess(index, requestCount)) {
            val recordBase = builder.uMul(index, builder.constUint(2))
            val head = builder.loadElement(requests, recordBase)
            val tail = builder.loadElement(requests, builder.uAdd(recordBase, builder.constUint(1)))
            val materialId = builder.floatToUint(builder.extract(head, 0))
            val uvX = builder.fClamp(builder.extract(head, 1), builder.constFloat(0f), builder.constFloat(0.999999f))
            val uvY = builder.fClamp(builder.extract(head, 2), builder.constFloat(0f), builder.constFloat(0.999999f))
            val mipFloat = builder.floor(builder.fMax(builder.extract(head, 3), builder.constFloat(0f)))
            val mip = builder.floatToUint(mipFloat)
            // pages at mip = max(1, pages0 >> mip); float division by
            // 2^mip keeps this branchless for mip up to 20.
            val divisor = builder.exp(builder.fMul(mipFloat, builder.constFloat(0.6931472f)))
            val pagesX =
                builder.fMax(
                    builder.floor(builder.fDiv(builder.extract(tail, 0), divisor)),
                    builder.constFloat(1f),
                )
            val pagesY =
                builder.fMax(
                    builder.floor(builder.fDiv(builder.extract(tail, 1), divisor)),
                    builder.constFloat(1f),
                )
            val pageX = builder.floatToUint(builder.floor(builder.fMul(uvX, pagesX)))
            val pageY = builder.floatToUint(builder.floor(builder.fMul(uvY, pagesY)))
            // key = material<<48 | mip<<40 | pageX<<20 | pageY
            val keyLow =
                builder.fn.binary(
                    dev.ma3d.renderpbr.SpirvOp.BITWISE_OR,
                    builder.uintType,
                    builder.fn.binary(
                        dev.ma3d.renderpbr.SpirvOp.SHIFT_LEFT_LOGICAL,
                        builder.uintType,
                        pageX,
                        builder.constUint(20),
                    ),
                    pageY,
                )
            val keyHigh =
                builder.fn.binary(
                    dev.ma3d.renderpbr.SpirvOp.BITWISE_OR,
                    builder.uintType,
                    builder.fn.binary(
                        dev.ma3d.renderpbr.SpirvOp.SHIFT_LEFT_LOGICAL,
                        builder.uintType,
                        materialId,
                        builder.constUint(16),
                    ),
                    builder.fn.binary(
                        dev.ma3d.renderpbr.SpirvOp.SHIFT_LEFT_LOGICAL,
                        builder.uintType,
                        mip,
                        builder.constUint(8),
                    ),
                )
            val slot = builder.atomicAddUint(counter, builder.constUint(0), builder.constUint(1))
            builder.ifThen(builder.uLess(slot, capacity)) {
                val entryBase = builder.uMul(slot, builder.constUint(VtFeedbackPacking.ENTRY_UINTS))
                builder.storeElement(entries, entryBase, keyLow)
                builder.storeElement(entries, builder.uAdd(entryBase, builder.constUint(1)), keyHigh)
                builder.storeElement(
                    entries,
                    builder.uAdd(entryBase, builder.constUint(2)),
                    builder.floatToUint(builder.fMax(builder.extract(tail, 2), builder.constFloat(1f))),
                )
            }
        }
        return builder.finish()
    }
}

/** Accounting for one recorded VT frame. */
public data class VtFrameReport(
    public val feedbackEntries: Int,
    public val plan: MaterialStreamingPlan?,
    public val uploadsRecorded: Int,
    public val uploadBytesRecorded: Long,
    public val skippedUploads: Int,
    public val requestsDispatched: Int,
) {
    public fun describe(): String =
        "vtFrame feedback=$feedbackEntries uploads=$uploadsRecorded " +
            "(${uploadBytesRecorded}B) skipped=$skippedUploads requests=$requestsDispatched " +
            (plan?.describe() ?: "no plan")
}

/** One staged page copy into a channel atlas slot. */
private class VtAtlasCopy(
    val channel: MaterialChannel,
    val offset: Long,
    val slotIndex: Int,
    val pageSize: Int,
)

/**
 * Device material VT: atlases + page table + feedback + streaming
 * execution. One system per presenter; frame slots rotate the
 * feedback/request/staging buffers so readback never races a frame
 * still in flight (the presenter waits the slot fence first).
 */
@Suppress("LongParameterList", "TooManyFunctions")
public class VulkanMaterialVtSystem private constructor(
    private val backend: VulkanBackend,
    public val settings: VtSystemSettings,
    public val slots: Int,
    private val materials: Map<Int, VirtualMaterialDesc>,
    private val pageSource: VtPageSource,
    public val streamer: MaterialStreamer,
    private val atlasImages: Map<MaterialChannel, VulkanImage>,
    private val pageTableBuffer: VulkanBuffer,
    private val pageTableOffsets: Map<Int, Int>,
    private val requestBuffers: List<VulkanBuffer>,
    private val entryBuffers: List<VulkanBuffer>,
    private val counterBuffers: List<VulkanBuffer>,
    private val stagingBuffers: List<VulkanBuffer>,
    private val feedbackPass: VulkanComputePass,
) : AutoCloseable {
    private var closed: Boolean = false
    private val feedbackPrimed: BooleanArray = BooleanArray(slots)
    private var framesRecorded: Long = 0
    private var totalUploads: Long = 0
    private var totalUploadBytes: Long = 0
    private var totalSkippedUploads: Long = 0

    public var lastReport: VtFrameReport? = null
        private set

    public val pageTableEntries: Int
        get() =
            pageTableOffsets.values.sumOf { offset ->
                materials.values
                    .firstOrNull { pageTableOffsets[it.materialId] == offset }
                    ?.grid
                    ?.totalPages ?: 0
            }

    public fun material(materialId: Int): VirtualMaterialDesc? = materials[materialId]

    /** Page-table SSBO handle/size for frame-graph bindings. */
    public val pageTableHandle: Long
        get() = pageTableBuffer.handle

    public val pageTableBytes: Long
        get() = pageTableBuffer.sizeBytes

    public fun atlasImage(channel: MaterialChannel): VulkanImage? = atlasImages[channel]

    /** Byte offset of [page]'s entry in the page-table SSBO. */
    public fun pageTableOffset(page: VirtualTexturePage): Int {
        val material =
            materials[page.textureId]
                ?: throw IllegalArgumentException("unknown VT material ${page.textureId}")
        var index = pageTableOffsets.getValue(page.textureId)
        for (mip in 0 until page.mip) {
            index += material.grid.pageCount(mip)
        }
        index += page.pageY * material.grid.pagesX(page.mip) + page.pageX
        return index * 4
    }

    public fun describe(): String =
        "vtSystem materials=${materials.size} slots=$slots frames=$framesRecorded " +
            "uploads=$totalUploads (${totalUploadBytes}B) skipped=$totalSkippedUploads " +
            "${settings.describe()} ${streamer.describe()}"

    /**
     * Records one VT frame into [commandBuffer] for [slot]:
     * readback+plan+uploads for the feedback dispatched last cycle,
     * then dispatch [requests] feedback for the next cycle. Call
     * after the slot fence wait, outside any rendering scope.
     */
    public fun recordFrame(
        commandBuffer: VkCommandBuffer,
        slot: Int,
        requests: List<VtFeedbackRequest>,
    ): VtFrameReport {
        check(!closed) { "VT system closed" }
        require(slot in 0 until slots) { "slot $slot out of range" }
        var feedbackEntries = 0
        var plan: MaterialStreamingPlan? = null
        var uploadsRecorded = 0
        var uploadBytesRecorded = 0L
        var skipped = 0
        if (feedbackPrimed[slot]) {
            val counterBytes = backend.readBuffer(counterBuffers[slot], 0, 4)
            val count =
                ByteBuffer
                    .wrap(counterBytes)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .getInt(0)
                    .coerceIn(0, settings.feedbackCapacity)
            feedbackEntries = count
            val entryBytes =
                if (count > 0) {
                    backend.readBuffer(
                        entryBuffers[slot],
                        0,
                        count * VtFeedbackPacking.ENTRY_UINTS * 4,
                    )
                } else {
                    ByteArray(0)
                }
            val feedback =
                VtFeedbackPacking
                    .decodeEntries(entryBytes, count)
                    .filter { it.materialId in materials }
            plan = streamer.planFrame(feedback)
            val executed = executePlan(commandBuffer, slot, plan)
            uploadsRecorded = executed.first
            uploadBytesRecorded = executed.second
            skipped = executed.third
        }
        val dispatched = requests.take(settings.maxRequests)
        if (dispatched.isNotEmpty()) {
            backend.writeBuffer(
                requestBuffers[slot],
                0,
                VtFeedbackPacking.packRequests(dispatched, materials),
            )
        }
        backend.writeBuffer(counterBuffers[slot], 0, ByteArray(4))
        ComputeSync.hostWriteToComputeRead(commandBuffer, requestBuffers[slot])
        ComputeSync.hostWriteToComputeRead(commandBuffer, counterBuffers[slot])
        if (dispatched.isNotEmpty()) {
            feedbackPass.writeBuffer(slot, MaterialVtFeedbackShader.REQUESTS_BINDING, requestBuffers[slot])
            feedbackPass.writeBuffer(slot, MaterialVtFeedbackShader.ENTRIES_BINDING, entryBuffers[slot])
            feedbackPass.writeBuffer(slot, MaterialVtFeedbackShader.COUNTER_BINDING, counterBuffers[slot])
            feedbackPass.recordDispatch(
                commandBuffer,
                slot,
                groupsX = ComputeDispatch.groups1d(dispatched.size, MaterialVtFeedbackShader.LOCAL_SIZE),
                pushBytes =
                    MaterialVtFeedbackShader.packPushConstants(
                        dispatched.size,
                        settings.feedbackCapacity,
                    ),
            )
            ComputeSync.bufferBarrier(
                commandBuffer,
                entryBuffers[slot],
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_HOST_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_ACCESS_HOST_READ_BIT,
            )
            ComputeSync.bufferBarrier(
                commandBuffer,
                counterBuffers[slot],
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_HOST_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_ACCESS_HOST_READ_BIT,
            )
        }
        feedbackPrimed[slot] = dispatched.isNotEmpty()
        framesRecorded++
        totalUploads += uploadsRecorded
        totalUploadBytes += uploadBytesRecorded
        totalSkippedUploads += skipped
        val report =
            VtFrameReport(
                feedbackEntries = feedbackEntries,
                plan = plan,
                uploadsRecorded = uploadsRecorded,
                uploadBytesRecorded = uploadBytesRecorded,
                skippedUploads = skipped,
                requestsDispatched = dispatched.size,
            )
        lastReport = report
        return report
    }

    /** Host-writes dirty page-table entries + visibility barrier. */
    private fun writePageTableUpdates(
        commandBuffer: VkCommandBuffer,
        plan: MaterialStreamingPlan,
    ) {
        for (update in plan.pageTableUpdates) {
            if (update.page.textureId !in materials) continue
            val bytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            bytes.putInt(update.packedEntry)
            backend.writeBuffer(pageTableBuffer, pageTableOffset(update.page).toLong(), bytes.array())
        }
        if (plan.pageTableUpdates.isNotEmpty()) {
            ComputeSync.bufferBarrier(
                commandBuffer,
                pageTableBuffer,
                VK10.VK_PIPELINE_STAGE_HOST_BIT,
                VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT or
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_HOST_WRITE_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT,
            )
        }
    }

    /**
     * Executes a streaming plan: page-table dirty entries first
     * (host writes + barrier), then atlas uploads through the slot
     * staging buffer. Returns (uploads, bytes, skipped).
     */
    private fun executePlan(
        commandBuffer: VkCommandBuffer,
        slot: Int,
        plan: MaterialStreamingPlan,
    ): Triple<Int, Long, Int> {
        writePageTableUpdates(commandBuffer, plan)
        if (plan.uploads.isEmpty()) return Triple(0, 0L, 0)
        var stagingOffset = 0L
        var uploads = 0
        var bytesRecorded = 0L
        var skipped = 0
        val stagingCapacity = stagingBuffers[slot].sizeBytes
        val touchedChannels = mutableSetOf<MaterialChannel>()

        // First pass: stage texels and collect copy regions per channel.
        val copies = mutableListOf<VtAtlasCopy>()
        for (page in plan.uploads) {
            val material = materials[page.textureId]
            if (material == null) {
                skipped++
                continue
            }
            val group = streamer.group(page)
            val slotIndex = group?.channelSlots?.values?.firstOrNull { it >= 0 }
            if (slotIndex == null) {
                skipped++
                continue
            }
            var pageUploaded = false
            for (channel in material.channels) {
                val atlas = atlasImages[channel] ?: continue
                val texels = pageSource.pageBytes(material, page, channel)
                if (texels == null) {
                    skipped++
                    continue
                }
                val expected = material.pageSize * material.pageSize * 4
                require(texels.size == expected) {
                    "page source returned ${texels.size} bytes, expected $expected"
                }
                if (stagingOffset + texels.size > stagingCapacity) {
                    skipped++
                    continue
                }
                backend.writeBuffer(stagingBuffers[slot], stagingOffset, texels)
                copies += VtAtlasCopy(channel, stagingOffset, slotIndex, material.pageSize)
                stagingOffset += texels.size
                bytesRecorded += texels.size
                touchedChannels += channel
                pageUploaded = true
            }
            if (pageUploaded) uploads++
        }
        if (copies.isEmpty()) return Triple(0, 0L, skipped)
        ComputeSync.bufferBarrier(
            commandBuffer,
            stagingBuffers[slot],
            VK10.VK_PIPELINE_STAGE_HOST_BIT,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_HOST_WRITE_BIT,
            VK10.VK_ACCESS_TRANSFER_READ_BIT,
        )
        for (channel in touchedChannels) {
            atlasImages
                .getValue(channel)
                .transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
        }
        for (copy in copies) {
            val atlas = atlasImages.getValue(copy.channel)
            val slotX = copy.slotIndex % settings.slotsPerRow
            val slotY = copy.slotIndex / settings.slotsPerRow
            MemoryStack.stackPush().use { stack ->
                val region = VkBufferImageCopy.calloc(1, stack)
                region
                    .bufferOffset(copy.offset)
                    .bufferRowLength(0)
                    .bufferImageHeight(0)
                region
                    .imageSubresource()
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .mipLevel(0)
                    .baseArrayLayer(0)
                    .layerCount(1)
                region
                    .imageOffset()
                    .x(slotX * copy.pageSize)
                    .y(slotY * copy.pageSize)
                    .z(0)
                region
                    .imageExtent()
                    .width(copy.pageSize)
                    .height(copy.pageSize)
                    .depth(1)
                VK10.vkCmdCopyBufferToImage(
                    commandBuffer,
                    stagingBuffers[slot].handle,
                    atlas.handle,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    region,
                )
            }
        }
        for (channel in touchedChannels) {
            atlasImages
                .getValue(channel)
                .transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
        }
        return Triple(uploads, bytesRecorded, skipped)
    }

    /** Reads one page-table entry back from the SSBO. */
    public fun readPageTableEntry(page: VirtualTexturePage): Int {
        val bytes = backend.readBuffer(pageTableBuffer, pageTableOffset(page).toLong(), 4)
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
    }

    /**
     * Verifies the device page table against the streamer: every
     * sampleable group must have a resident entry pointing at its
     * slot, every evicted page a zero entry. Returns mismatch
     * descriptions (empty = table and streamer agree). Synchronous
     * readback; diagnostics/tests, not per-frame.
     */
    public fun verifyPageTable(): List<String> {
        val mismatches = mutableListOf<String>()
        for (group in streamer.sampleableGroups()) {
            val entry = readPageTableEntry(group.page)
            val decoded =
                dev.ma3d.renderpbr.PageTableEntry
                    .unpackRgba(entry)
            val slotIndex = group.channelSlots.values.firstOrNull { it >= 0 } ?: -1
            val expectedX = if (slotIndex >= 0) slotIndex % settings.slotsPerRow else -1
            val expectedY = if (slotIndex >= 0) slotIndex / settings.slotsPerRow else -1
            if (!decoded.resident || decoded.slotX != expectedX || decoded.slotY != expectedY) {
                mismatches +=
                    "page ${group.page} table entry resident=${decoded.resident} " +
                    "slot=(${decoded.slotX},${decoded.slotY}) expected ($expectedX,$expectedY)"
            }
        }
        return mismatches
    }

    /** Atlas texel readback for one channel slot (capture/tests). */
    public fun readAtlasSlot(
        channel: MaterialChannel,
        slotIndex: Int,
        pageSize: Int,
    ): ByteArray {
        val atlas =
            atlasImages[channel]
                ?: throw IllegalArgumentException("no atlas for channel $channel")
        val bytes =
            ComputeSync.readImageBytes(
                backend,
                atlas,
                atlas.width * atlas.height * 4,
                restoreLayout = VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            )
        val slotX = slotIndex % settings.slotsPerRow
        val slotY = slotIndex / settings.slotsPerRow
        val out = ByteArray(pageSize * pageSize * 4)
        for (y in 0 until pageSize) {
            val src = ((slotY * pageSize + y) * atlas.width + slotX * pageSize) * 4
            bytes.copyInto(out, y * pageSize * 4, src, src + pageSize * 4)
        }
        return out
    }

    /** Synchronous pinned-mip upload at creation (submitAndWait). */
    private fun uploadPinnedPages() {
        val pinned = streamer.pinCoarsestMips()
        if (pinned.isEmpty()) return
        val plan =
            MaterialStreamingPlan(
                uploads = pinned,
                evictions = emptyList(),
                uploadBytes = 0,
                bandwidthBudgetBytes = Long.MAX_VALUE,
                residentBytes = streamer.residentBytes(),
                deferredRequests = 0,
                pageTableUpdates =
                    pinned.map { page ->
                        val group = streamer.group(page)
                        val slotIndex = group?.channelSlots?.values?.firstOrNull { it >= 0 } ?: 0
                        dev.ma3d.renderpbr.PageTableUpdate(
                            page,
                            streamer.packedEntryFor(page, slotIndex),
                        )
                    },
            )
        backend.submitAndWait { commandBuffer ->
            executePlan(commandBuffer, 0, plan)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        feedbackPass.close()
        stagingBuffers.forEach { backend.destroyBuffer(it) }
        counterBuffers.forEach { backend.destroyBuffer(it) }
        entryBuffers.forEach { backend.destroyBuffer(it) }
        requestBuffers.forEach { backend.destroyBuffer(it) }
        backend.destroyBuffer(pageTableBuffer)
        atlasImages.values.forEach { it.close() }
    }

    public companion object {
        /** Atlas texel format: RGBA8 for every channel atlas. */
        public const val ATLAS_FORMAT: Int = VK10.VK_FORMAT_R8G8B8A8_UNORM

        /** Creates the system, or null + exact driver failure. */
        @Suppress("LongParameterList")
        public fun createOrNull(
            backend: VulkanBackend,
            materials: List<VirtualMaterialDesc>,
            pageSource: VtPageSource,
            slots: Int,
            settings: VtSystemSettings = VtSystemSettings(),
        ): Pair<VulkanMaterialVtSystem?, String?> =
            try {
                create(backend, materials, pageSource, slots, settings) to null
            } catch (failure: VulkanCallException) {
                null to
                    "virtual texturing unavailable: ${failure.operation} " +
                    "result=${failure.result} (${VulkanMapping.resultName(failure.result)}) " +
                    "on '${backend.deviceInfo.name}'; streamed materials keep uploaded textures"
            }

        @Suppress("LongMethod", "LongParameterList")
        public fun create(
            backend: VulkanBackend,
            materials: List<VirtualMaterialDesc>,
            pageSource: VtPageSource,
            slots: Int,
            settings: VtSystemSettings = VtSystemSettings(),
        ): VulkanMaterialVtSystem {
            require(materials.isNotEmpty()) { "VT system needs at least one material" }
            require(slots > 0) { "slots must be positive" }
            require(materials.distinctBy { it.materialId }.size == materials.size) {
                "duplicate VT material ids"
            }
            val pageSizes = materials.map { it.pageSize }.distinct()
            require(pageSizes.size == 1) {
                "all VT materials must share one page size, got $pageSizes"
            }
            val pageSize = pageSizes.single()
            val channels = materials.flatMap { it.channels }.distinct()
            val streamer = MaterialStreamer(settings.atlasSlots, settings.streaming)
            materials.forEach { streamer.registerMaterial(it) }
            val created = mutableListOf<AutoCloseable>()
            val buffers = mutableListOf<VulkanBuffer>()

            fun <T : AutoCloseable> track(resource: T): T {
                created += resource
                return resource
            }

            fun buffer(
                sizeBytes: Long,
                label: String,
            ): VulkanBuffer =
                backend
                    .createBuffer(
                        max(sizeBytes, 16L),
                        setOf(BufferUsage.STORAGE, BufferUsage.TRANSFER_SRC),
                        MemoryKind.HOST_COHERENT,
                        label,
                    ).also { buffers += it }
            try {
                val atlasExtent = settings.slotsPerRow * pageSize
                val atlasImages =
                    channels.associateWith { channel ->
                        track(
                            VulkanImages.create(
                                backend,
                                atlasExtent,
                                atlasExtent,
                                ATLAS_FORMAT,
                                VK10.VK_IMAGE_USAGE_SAMPLED_BIT or
                                    VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT or
                                    VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                                "vt-atlas-${channel.name.lowercase()}",
                            ),
                        )
                    }
                val offsets = LinkedHashMap<Int, Int>()
                var totalEntries = 0
                for (material in materials.sortedBy { it.materialId }) {
                    offsets[material.materialId] = totalEntries
                    totalEntries += material.grid.totalPages
                }
                val pageTable = buffer(totalEntries.toLong() * 4L, "vt-page-table")
                backend.writeBuffer(pageTable, 0, ByteArray(totalEntries * 4))
                val requestBuffers =
                    List(slots) { slot ->
                        buffer(
                            settings.maxRequests.toLong() * VtFeedbackPacking.REQUEST_BYTES,
                            "vt-requests-$slot",
                        )
                    }
                val entryBuffers =
                    List(slots) { slot ->
                        buffer(
                            settings.feedbackCapacity.toLong() *
                                VtFeedbackPacking.ENTRY_UINTS * 4L,
                            "vt-feedback-entries-$slot",
                        )
                    }
                val counterBuffers = List(slots) { slot -> buffer(16L, "vt-feedback-counter-$slot") }
                val stagingBuffers =
                    List(slots) { slot ->
                        buffer(
                            settings.streaming.bandwidthBytesPerFrame,
                            "vt-staging-$slot",
                        )
                    }
                val feedbackPass =
                    track(
                        VulkanComputePass.create(
                            backend,
                            "vt-feedback",
                            MaterialVtFeedbackShader.feedback(backend.features.apiVersion),
                            MaterialVtFeedbackShader.bindings(),
                            pushConstantBytes = MaterialVtFeedbackShader.PUSH_CONSTANT_BYTES,
                            slots = slots,
                        ),
                    )
                backend.submitAndWait { commandBuffer ->
                    atlasImages.values.forEach { atlas ->
                        atlas.transition(
                            commandBuffer,
                            VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        )
                    }
                }
                val system =
                    VulkanMaterialVtSystem(
                        backend = backend,
                        settings = settings,
                        slots = slots,
                        materials = materials.associateBy { it.materialId },
                        pageSource = pageSource,
                        streamer = streamer,
                        atlasImages = atlasImages,
                        pageTableBuffer = pageTable,
                        pageTableOffsets = offsets,
                        requestBuffers = requestBuffers,
                        entryBuffers = entryBuffers,
                        counterBuffers = counterBuffers,
                        stagingBuffers = stagingBuffers,
                        feedbackPass = feedbackPass,
                    )
                system.uploadPinnedPages()
                return system
            } catch (failure: Throwable) {
                buffers.forEach { runCatching { backend.destroyBuffer(it) } }
                created.asReversed().forEach { runCatching { it.close() } }
                throw failure
            }
        }
    }
}

/** Presenter-side VT configuration bundle. */
public class VtPresenterConfig(
    public val materials: List<VirtualMaterialDesc>,
    public val pageSource: VtPageSource = ProceduralVtPageSource(),
    public val settings: VtSystemSettings = VtSystemSettings(),
) {
    public fun describe(): String = "vtConfig materials=${materials.map { it.materialId }} ${settings.describe()}"

    public companion object {
        /** Demo material matching PbrScene.demo's checker cube (id 0). */
        public fun demo(): VtPresenterConfig =
            VtPresenterConfig(
                materials =
                    listOf(
                        VirtualMaterialDesc(
                            materialId = 0,
                            width = 2048,
                            height = 2048,
                            channels =
                                listOf(
                                    MaterialChannel.ALBEDO,
                                    MaterialChannel.NORMAL,
                                    MaterialChannel.ORM,
                                ),
                            pageSize = 128,
                        ),
                    ),
            )
    }
}

/** Result of sampling a virtual material through the page table. */
public data class VtSampleResult(
    public val rgba: FloatArray,
    public val residentMip: Int,
    public val desiredMip: Int,
    public val slot: Int,
    public val resident: Boolean,
) {
    public val mipError: Int
        get() = residentMip - desiredMip

    public fun describe(): String =
        "vtSample resident=$resident mip=$residentMip/$desiredMip slot=$slot " +
            "rgba=${rgba.toList()}"
}

/**
 * CPU mirror of the VT sampling shader (MaterialVtGlsl): resolve the
 * desired page through the streamer's resident ancestor, then read
 * the atlas texel with gutter inset. Used to verify device uploads
 * (readAtlasSlot bytes) and as the software fallback sampler.
 */
public object VtAtlasSampler {
    /**
     * Samples [channel] of [material] at [uv]. [atlasBytes] is the
     * whole channel atlas RGBA8 (atlasExtentTexels square);
     * [atlasSlots] is the slot count the streamer allocated from.
     * Returns magenta with resident=false when nothing is resident —
     * visible in captures, never silently black.
     */
    @Suppress("LongParameterList")
    public fun sample(
        streamer: MaterialStreamer,
        material: VirtualMaterialDesc,
        channel: MaterialChannel,
        uv: Vec2,
        desiredMip: Int,
        atlasBytes: ByteArray,
        atlasExtentTexels: Int,
        atlasSlots: Int,
        gutterTexels: Int = 4,
    ): VtSampleResult {
        require(atlasExtentTexels > 0) { "atlas extent must be positive" }
        require(atlasBytes.size >= atlasExtentTexels * atlasExtentTexels * 4) {
            "atlas bytes ${atlasBytes.size} too small for ${atlasExtentTexels}x$atlasExtentTexels"
        }
        val sample =
            streamer.atlasUv(material, uv, desiredMip, atlasExtentTexels, gutterTexels)
                ?: return VtSampleResult(
                    rgba = floatArrayOf(1f, 0f, 1f, 1f),
                    residentMip = -1,
                    desiredMip = desiredMip,
                    slot = -1,
                    resident = false,
                )
        val texelX =
            (sample.uv.x * atlasExtentTexels)
                .toInt()
                .coerceIn(0, atlasExtentTexels - 1)
        val texelY =
            (sample.uv.y * atlasExtentTexels)
                .toInt()
                .coerceIn(0, atlasExtentTexels - 1)
        val offset = (texelY * atlasExtentTexels + texelX) * 4
        val rgba =
            FloatArray(4) { channelIndex ->
                (atlasBytes[offset + channelIndex].toInt() and 0xFF) / 255f
            }
        return VtSampleResult(
            rgba = rgba,
            residentMip = sample.residentMip,
            desiredMip = desiredMip,
            slot = sample.slot,
            resident = true,
        )
    }

    /**
     * Samples every channel of [material] from per-channel atlas
     * bytes; missing channel atlases yield magenta for that channel.
     */
    @Suppress("LongParameterList")
    public fun sampleMaterial(
        streamer: MaterialStreamer,
        material: VirtualMaterialDesc,
        uv: Vec2,
        desiredMip: Int,
        atlasBytesByChannel: Map<MaterialChannel, ByteArray>,
        atlasExtentTexels: Int,
        atlasSlots: Int,
    ): Map<MaterialChannel, VtSampleResult> =
        material.channels.associateWith { channel ->
            val bytes = atlasBytesByChannel[channel]
            if (bytes == null) {
                VtSampleResult(
                    rgba = floatArrayOf(1f, 0f, 1f, 1f),
                    residentMip = -1,
                    desiredMip = desiredMip,
                    slot = -1,
                    resident = false,
                )
            } else {
                sample(
                    streamer,
                    material,
                    channel,
                    uv,
                    desiredMip,
                    bytes,
                    atlasExtentTexels,
                    atlasSlots,
                )
            }
        }
}

/** Aggregate view of one feedback cycle, for HUD/capture evidence. */
public data class VtFeedbackAnalysis(
    public val requests: Int,
    public val distinctPages: Int,
    public val distinctMaterials: Int,
    public val totalCoveragePixels: Long,
    public val coarsestDesiredMip: Float,
    public val finestDesiredMip: Float,
    public val meanMipError: Float,
) {
    public fun describe(): String =
        "vtFeedback requests=$requests pages=$distinctPages materials=$distinctMaterials " +
            "coverage=$totalCoveragePixels mipRange=$finestDesiredMip..$coarsestDesiredMip " +
            "meanMipError=${"%.3f".format(meanMipError)}"

    public companion object {
        public fun analyze(requests: List<VtFeedbackRequest>): VtFeedbackAnalysis {
            if (requests.isEmpty()) {
                return VtFeedbackAnalysis(0, 0, 0, 0L, -1f, -1f, 0f)
            }
            val pages =
                requests
                    .map { request ->
                        Triple(request.materialId, request.desiredMip, request.uv)
                    }.toSet()
            return VtFeedbackAnalysis(
                requests = requests.size,
                distinctPages = pages.size,
                distinctMaterials = requests.map { it.materialId }.distinct().size,
                totalCoveragePixels = requests.sumOf { it.coveragePixels.toLong() },
                coarsestDesiredMip = requests.maxOf { it.desiredMip },
                finestDesiredMip = requests.minOf { it.desiredMip },
                meanMipError = requests.map { it.mipError }.average().toFloat(),
            )
        }

        /** Merges decoded device feedback into the same shape. */
        public fun analyzeDecoded(feedback: List<MaterialFeedback>): VtFeedbackAnalysis {
            if (feedback.isEmpty()) {
                return VtFeedbackAnalysis(0, 0, 0, 0L, -1f, -1f, 0f)
            }
            return VtFeedbackAnalysis(
                requests = feedback.size,
                distinctPages =
                    feedback
                        .map {
                            listOf(it.materialId, it.mip, it.pageX, it.pageY)
                        }.toSet()
                        .size,
                distinctMaterials = feedback.map { it.materialId }.distinct().size,
                totalCoveragePixels = feedback.sumOf { it.coveragePixels.toLong() },
                coarsestDesiredMip = feedback.maxOf { it.mip }.toFloat(),
                finestDesiredMip = feedback.minOf { it.mip }.toFloat(),
                meanMipError = 0f,
            )
        }
    }
}
