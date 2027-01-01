package dev.ma3d.gpulwjgl

import org.lwjgl.vulkan.VK10

/*
 * Compute storage-image diagnosis and fallback ladder.
 *
 * Wave 4 found lavapipe (llvmpipe) and MoltenVK rejecting the gradient
 * compute pipeline at creation with VK_ERROR_UNKNOWN /
 * VK_ERROR_INVALID_SHADER_NV while the graphics paths on the same drivers
 * passed, and the test skipped on any exception.
 *
 * Root cause (wave 5): the shader emitted opcode 98 for the storage
 * write, because render-pbr's SpirvOp table labels 98 IMAGE_WRITE. The
 * SPIR-V specification assigns 98 to OpImageRead and 99 to
 * OpImageWrite, so the module contained a malformed read (missing the
 * result type/id OpImageRead requires) where the write belonged. No
 * format, layout or barrier choice could have fixed that; both drivers
 * were right to reject it. The gradient now emits 99 (see
 * SpirvAssembler.OP_IMAGE_WRITE) and VulkanShaders.validate rejects the
 * old encoding in unit tests.
 *
 * The ladder below remains as the honest fallback for drivers that
 * reject a candidate for other reasons. Reviewing the module against
 * the Vulkan/SPIR-V rules also found these secondary suspects, in order:
 *
 * 1. The storage image was declared with neither NonReadable nor
 *    NonWritable, so drivers must assume read+write access. The shader
 *    only writes. SPIRV-Cross (MoltenVK) then asks Metal for a
 *    read-write texture, and Mesa's NIR image handling takes the
 *    read-write path for a format that was only negotiated for storage
 *    writes. Declaring NonWritable instead would be wrong (it means
 *    "the shader does not write"); the write-only decoration is
 *    NonReadable (25). The ladder tries write-only first.
 * 2. The module was pinned to SPIR-V 1.0 after an earlier 1.6 rejection
 *    that predated the entry-point-interface and extended-formats fixes.
 *    A module at the device's own SPIR-V level is what glslang emits and
 *    what drivers test most; the ladder tries it before 1.0.
 * 3. Rgba8 needs the StorageImageExtendedFormats capability *and* the
 *    device feature; Rgba16f is one of the three mandatory storage
 *    formats and needs neither. Rgba16f therefore leads, Rgba8 follows
 *    only when both the format properties and the feature allow it.
 *
 * Every candidate is a complete attempt (image, shader module, pipeline,
 * dispatch, readback). Failures are recorded with the stage that failed
 * and the VkResult, so a machine where compute genuinely cannot run
 * reports exactly which combinations were rejected and why, instead of
 * one opaque exception. Nothing here simulates success: a candidate only
 * counts when its readback pixels came back from the device.
 */

/** One storage-image compute configuration worth attempting. */
public data class ComputeCandidate(
    /** Vulkan format of the storage image. */
    public val vkFormat: Int,
    /** SPIR-V ImageFormat operand matching [vkFormat]. */
    public val spirvImageFormat: Int,
    /** API version whose SPIR-V level the module is assembled at. */
    public val apiVersion: VulkanVersion,
    /** True when the image variable carries the NonReadable decoration. */
    public val writeOnly: Boolean,
) {
    /** Bytes per texel in the readback buffer for this format. */
    public val bytesPerPixel: Int
        get() = if (vkFormat == VK10.VK_FORMAT_R8G8B8A8_UNORM) 4 else 8

    /** Short stable label for logs and diagnostics. */
    public fun label(): String {
        val format =
            when (vkFormat) {
                VK10.VK_FORMAT_R16G16B16A16_SFLOAT -> "R16G16B16A16_SFLOAT"
                VK10.VK_FORMAT_R8G8B8A8_UNORM -> "R8G8B8A8_UNORM"
                else -> "vkFormat=$vkFormat"
            }
        val access = if (writeOnly) "write-only(NonReadable)" else "read-write(no decoration)"
        return "$format spirvApi=$apiVersion $access"
    }
}

/** Stage of a compute attempt at which it failed (or succeeded). */
public enum class ComputeStage {
    FORMAT_NEGOTIATION,
    IMAGE_CREATION,
    SHADER_MODULE,
    PIPELINE_CREATION,
    DISPATCH,
    READBACK,
    SUCCEEDED,
}

/** Outcome of one ladder candidate. */
public data class ComputeAttempt(
    public val candidate: ComputeCandidate,
    public val stage: ComputeStage,
    /** VkResult of the failing call, or VK_SUCCESS. */
    public val result: Int,
    /** Human-readable detail (operation + driver message). */
    public val detail: String,
) {
    public val succeeded: Boolean
        get() = stage == ComputeStage.SUCCEEDED

    public fun describe(): String = "[${candidate.label()}] stage=$stage result=${VulkanMapping.resultName(result)}($result) $detail"
}

/**
 * Full record of a ladder run: every attempt, in order, plus the device
 * facts the negotiation was based on. This is what a failure reports, so
 * CI logs name the exact combinations a driver rejected.
 */
public data class ComputeDiagnostics(
    public val deviceName: String,
    public val deviceApiVersion: VulkanVersion,
    public val extendedFormatsEnabled: Boolean,
    public val rgba16fStorageAndTransfer: Boolean,
    public val rgba8StorageAndTransfer: Boolean,
    public val attempts: List<ComputeAttempt>,
) {
    /** The candidate that produced pixels, or null when all failed. */
    public val succeededCandidate: ComputeCandidate?
        get() = attempts.firstOrNull { it.succeeded }?.candidate

    public val succeeded: Boolean
        get() = succeededCandidate != null

    /**
     * True when every candidate died at shader-module or pipeline
     * creation: the driver rejects the compute program itself, as opposed
     * to dispatch/readback trouble, which would be an engine bug and must
     * never be skipped over.
     */
    public val allRejectedAtCreation: Boolean
        get() =
            attempts.isNotEmpty() &&
                attempts.all {
                    it.stage == ComputeStage.SHADER_MODULE ||
                        it.stage == ComputeStage.PIPELINE_CREATION ||
                        it.stage == ComputeStage.FORMAT_NEGOTIATION
                }

    public fun describe(): String =
        buildString {
            append("compute storage-image on '").append(deviceName).append('\'')
            append(" api=").append(deviceApiVersion)
            append(" extendedFormats=").append(extendedFormatsEnabled)
            append(" rgba16fStorage+Transfer=").append(rgba16fStorageAndTransfer)
            append(" rgba8Storage+Transfer=").append(rgba8StorageAndTransfer)
            append(" attempts=").append(attempts.size)
            for (attempt in attempts) {
                append('\n').append("  ").append(attempt.describe())
            }
            val winner = succeededCandidate
            if (winner != null) {
                append('\n').append("  succeeded with ").append(winner.label())
            }
        }
}

/** Thrown when every ladder candidate failed; carries the full record. */
public class ComputeUnavailableException(
    public val diagnostics: ComputeDiagnostics,
) : RuntimeException("no compute storage-image candidate succeeded:\n" + diagnostics.describe())

/**
 * Pure ladder planning: which candidates to try, in which order, given
 * the negotiated device facts. Unit-tested without a driver.
 */
public object ComputeLadder {
    /**
     * Ordered candidates. Mandatory-format Rgba16f leads at the device's
     * SPIR-V level with the write-only decoration, then SPIR-V 1.0, then
     * Rgba8 (only when format properties *and* the extended-formats
     * feature allow declaring it), and finally the legacy undecorated
     * variants in case a driver mishandles NonReadable. Duplicates (a
     * 1.0 device, where device level == 1.0) are removed, order kept.
     */
    public fun candidates(
        deviceApiVersion: VulkanVersion,
        extendedFormatsEnabled: Boolean,
        rgba16fStorageAndTransfer: Boolean,
        rgba8StorageAndTransfer: Boolean,
    ): List<ComputeCandidate> {
        val plans = mutableListOf<ComputeCandidate>()
        val legacy = VulkanVersion(1, 0, 0)
        if (rgba16fStorageAndTransfer) {
            plans +=
                ComputeCandidate(
                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    VulkanComputeShaders.IMAGE_FORMAT_RGBA16F,
                    deviceApiVersion,
                    writeOnly = true,
                )
            plans +=
                ComputeCandidate(
                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    VulkanComputeShaders.IMAGE_FORMAT_RGBA16F,
                    legacy,
                    writeOnly = true,
                )
        }
        if (rgba8StorageAndTransfer && extendedFormatsEnabled) {
            plans +=
                ComputeCandidate(
                    VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    VulkanComputeShaders.IMAGE_FORMAT_RGBA8,
                    deviceApiVersion,
                    writeOnly = true,
                )
            plans +=
                ComputeCandidate(
                    VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    VulkanComputeShaders.IMAGE_FORMAT_RGBA8,
                    legacy,
                    writeOnly = true,
                )
        }
        if (rgba16fStorageAndTransfer) {
            plans +=
                ComputeCandidate(
                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    VulkanComputeShaders.IMAGE_FORMAT_RGBA16F,
                    deviceApiVersion,
                    writeOnly = false,
                )
        }
        if (rgba8StorageAndTransfer && extendedFormatsEnabled) {
            plans +=
                ComputeCandidate(
                    VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    VulkanComputeShaders.IMAGE_FORMAT_RGBA8,
                    legacy,
                    writeOnly = false,
                )
        }
        return plans.distinct()
    }

    /**
     * Classifies a failure by the operation string [checkVk] recorded, so
     * diagnostics (and the honest-skip rule) can tell a driver rejecting
     * the program from an engine-side dispatch bug.
     */
    public fun stageForOperation(operation: String): ComputeStage =
        when {
            operation.startsWith("vkCreateComputePipelines") -> ComputeStage.PIPELINE_CREATION
            operation.startsWith("vkCreateShaderModule") -> ComputeStage.SHADER_MODULE
            operation.startsWith("vkCreateImage") ||
                operation.startsWith("vkCreateImageView") ||
                operation.startsWith("vkBindImageMemory") -> ComputeStage.IMAGE_CREATION
            operation.contains("readback", ignoreCase = true) -> ComputeStage.READBACK
            else -> ComputeStage.DISPATCH
        }
}

/**
 * Precise barriers for the compute storage-image path. The generic
 * planner maps GENERAL to ALL_COMMANDS / MEMORY_READ|WRITE, which is
 * legal but hides the actual hazard and, on tile-based drivers
 * (MoltenVK), forces a full flush. These plans name the real stages:
 * compute-shader writes, then transfer reads.
 */
public object ComputeBarriers {
    /** UNDEFINED -> GENERAL before the dispatch writes the image. */
    public fun beforeDispatch(): ImageBarrierPlan =
        ImageBarrierPlan(
            oldLayout = VK10.VK_IMAGE_LAYOUT_UNDEFINED,
            newLayout = VK10.VK_IMAGE_LAYOUT_GENERAL,
            srcStageMask = VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
            dstStageMask = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            srcAccessMask = 0,
            dstAccessMask = VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )

    /** GENERAL -> TRANSFER_SRC_OPTIMAL between dispatch and copy-out. */
    public fun beforeReadback(): ImageBarrierPlan =
        ImageBarrierPlan(
            oldLayout = VK10.VK_IMAGE_LAYOUT_GENERAL,
            newLayout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            srcStageMask = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            dstStageMask = VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            srcAccessMask = VK10.VK_ACCESS_SHADER_WRITE_BIT,
            dstAccessMask = VK10.VK_ACCESS_TRANSFER_READ_BIT,
        )

    /**
     * GENERAL -> SHADER_READ_ONLY_OPTIMAL when a later graphics pass
     * samples what compute wrote (post chain output feeding the viewport).
     */
    public fun beforeSampling(): ImageBarrierPlan =
        ImageBarrierPlan(
            oldLayout = VK10.VK_IMAGE_LAYOUT_GENERAL,
            newLayout = VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            srcStageMask = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            dstStageMask = VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
            srcAccessMask = VK10.VK_ACCESS_SHADER_WRITE_BIT,
            dstAccessMask = VK10.VK_ACCESS_SHADER_READ_BIT,
        )

    /**
     * Back-to-back dispatches writing then reading the same storage image
     * (bloom mip chain): same layout, so this is a memory barrier plan
     * with GENERAL on both sides; recorded as an image barrier it is
     * still legal and keeps the layout tracker honest.
     */
    public fun betweenDispatches(): ImageBarrierPlan =
        ImageBarrierPlan(
            oldLayout = VK10.VK_IMAGE_LAYOUT_GENERAL,
            newLayout = VK10.VK_IMAGE_LAYOUT_GENERAL,
            srcStageMask = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            dstStageMask = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            srcAccessMask = VK10.VK_ACCESS_SHADER_WRITE_BIT,
            dstAccessMask = VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )

    /** Validates a plan's masks against the stage/access compatibility rules. */
    public fun validate(plan: ImageBarrierPlan): List<String> {
        val errors = mutableListOf<String>()
        if (plan.srcStageMask == 0) errors += "srcStageMask must not be 0"
        if (plan.dstStageMask == 0) errors += "dstStageMask must not be 0"
        val shaderAccess = VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT
        if (plan.dstAccessMask and shaderAccess != 0 &&
            plan.dstStageMask and
            (
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
                    VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT or
                    VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT
            ) == 0
        ) {
            errors += "shader access in dstAccessMask without a shader dst stage"
        }
        if (plan.dstAccessMask and VK10.VK_ACCESS_TRANSFER_READ_BIT != 0 &&
            plan.dstStageMask and
            (VK10.VK_PIPELINE_STAGE_TRANSFER_BIT or VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT) == 0
        ) {
            errors += "transfer access in dstAccessMask without transfer dst stage"
        }
        if (plan.oldLayout == VK10.VK_IMAGE_LAYOUT_UNDEFINED && plan.srcAccessMask != 0) {
            errors += "transition from UNDEFINED must have srcAccessMask 0"
        }
        return errors
    }
}
