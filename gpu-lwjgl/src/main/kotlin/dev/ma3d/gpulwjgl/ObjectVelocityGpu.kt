package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec3
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.ObjectMotionState
import dev.ma3d.renderpbr.VelocityObjectKind
import java.nio.ByteBuffer
import java.nio.ByteOrder

/*
 * GPU object-velocity pass (wave 8): the device side of
 * render-pbr's ObjectVelocity CPU definition.
 *
 * Wave 7's TAA velocity was camera-only. This pass adds:
 *  - a velocity prepass plan: per-object uniform blocks carrying
 *    current AND previous model matrices (std140, column-major as
 *    GLSL expects), bone palettes for skinned objects, draw ordering
 *    by variant so pipeline switches are minimized;
 *  - a tile-dilation compute kernel (SPIR-V via ComputeShaderBuilder):
 *    foreground velocity wins its 8x8 tile, matching
 *    VelocityBuffer.dilateByTiles on the CPU;
 *  - an object-aware TAA resolve kernel: history is rejected when the
 *    reprojected texel's object id differs, not only on depth, and
 *    the reactive mask from the velocity target forces fresh colour;
 *  - an honest fallback ladder. No velocity target format, no object
 *    id attachment, or no compute each degrade one rung with a stated
 *    reason instead of silently producing camera-only velocity.
 *
 * Verification honesty: kernels assemble to structurally valid SPIR-V
 * in unit tests (API 1.0 and 1.3). Actual dispatch/readback runs on
 * lavapipe in CI; real-GPU performance is unverified, as everywhere.
 */

/** What the device can do for velocity/TAA, probed by the backend. */
public data class VelocityCapabilities(
    public val velocityTargetRg16f: Boolean = true,
    public val objectIdAttachment: Boolean = true,
    public val computeShaders: Boolean = true,
    public val skinnedVelocity: Boolean = true,
)

/** Rungs of the velocity fallback ladder, best first. */
public enum class VelocityMode {
    /** Per-object velocity + object-id rejection + dilation. */
    OBJECT_VELOCITY,

    /** Per-object velocity, depth-only rejection (no id attachment). */
    OBJECT_VELOCITY_NO_ID,

    /** Wave-7 behaviour: camera motion only. Moving objects ghost. */
    CAMERA_ONLY,

    /** No temporal accumulation at all. */
    NO_TAA,
}

/** Chosen mode plus the reason, for logs and the honest-limits report. */
public data class VelocityModeChoice(
    public val mode: VelocityMode,
    public val reason: String,
)

public object VelocityFallback {
    public fun choose(capabilities: VelocityCapabilities): VelocityModeChoice =
        when {
            !capabilities.computeShaders ->
                VelocityModeChoice(VelocityMode.NO_TAA, "no compute shaders: TAA resolve cannot run")
            !capabilities.velocityTargetRg16f ->
                VelocityModeChoice(VelocityMode.CAMERA_ONLY, "no RG16F velocity target: camera motion only")
            !capabilities.objectIdAttachment ->
                VelocityModeChoice(
                    VelocityMode.OBJECT_VELOCITY_NO_ID,
                    "no object-id attachment: depth-only history rejection",
                )
            else ->
                VelocityModeChoice(VelocityMode.OBJECT_VELOCITY, "full object velocity with id rejection")
        }
}

/** One draw of the velocity prepass. */
public data class VelocityDrawItem(
    public val objectId: Int,
    public val kind: VelocityObjectKind,
    /** Byte offset of this object's uniform block in the frame buffer. */
    public val uniformOffset: Int,
    public val reactive: Float,
    public val historyValid: Boolean,
)

/** Frame plan for the velocity prepass: draws + packed uniforms. */
public class VelocityPassPlan(
    public val draws: List<VelocityDrawItem>,
    public val objectUniforms: ByteArray,
    public val frameUniforms: ByteArray,
    public val mode: VelocityMode,
) {
    public fun describe(): String =
        "velocityPass mode=$mode draws=${draws.size} objectUniforms=${objectUniforms.size}B " +
            "frameUniforms=${frameUniforms.size}B invalidHistory=${draws.count { !it.historyValid }}"
}

/**
 * std140 packing for velocity uniforms. Ma3d Mat4 is row-major;
 * GLSL mat4 is column-major, so packing transposes. Getting this
 * wrong produces plausible-looking but wrong motion, which is why
 * unpack helpers exist for round-trip tests.
 */
public object VelocityUniformPacking {
    /** currentModel + previousModel + params vec4. */
    public const val OBJECT_BLOCK_BYTES: Int = 64 + 64 + 16

    /** currentViewProjection + previousViewProjection. */
    public const val FRAME_BLOCK_BYTES: Int = 64 + 64

    /** currentBones[128] + previousBones[128]. */
    public const val MAX_BONES: Int = 128
    public const val BONE_BLOCK_BYTES: Int = MAX_BONES * 64 * 2

    public fun packMatrixColumnMajor(
        buffer: ByteBuffer,
        matrix: Mat4,
    ) {
        for (col in 0..3) {
            for (row in 0..3) {
                buffer.putFloat(matrix[row, col])
            }
        }
    }

    public fun unpackMatrixColumnMajor(
        bytes: ByteArray,
        offset: Int,
    ): Mat4 {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val elements = FloatArray(16)
        for (col in 0..3) {
            for (row in 0..3) {
                elements[row * 4 + col] = buffer.getFloat(offset + (col * 4 + row) * 4)
            }
        }
        return Mat4.of(elements)
    }

    public fun packObjectBlock(
        state: ObjectMotionState,
        timeSeconds: Float = 0f,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(OBJECT_BLOCK_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        packMatrixColumnMajor(buffer, state.currentModel)
        packMatrixColumnMajor(buffer, state.previousModel)
        buffer.putFloat(state.effectiveReactive())
        buffer.putFloat(state.objectId.toFloat())
        buffer.putFloat(if (state.historyValid) 1f else 0f)
        buffer.putFloat(timeSeconds)
        return buffer.array()
    }

    public fun packFrameBlock(
        currentViewProjection: Mat4,
        previousViewProjection: Mat4,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(FRAME_BLOCK_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        packMatrixColumnMajor(buffer, currentViewProjection)
        packMatrixColumnMajor(buffer, previousViewProjection)
        return buffer.array()
    }

    /** Bone palettes padded with identity to MAX_BONES each. */
    public fun packBoneBlock(
        currentBones: List<Mat4>,
        previousBones: List<Mat4>,
    ): ByteArray {
        require(currentBones.size <= MAX_BONES && previousBones.size <= MAX_BONES) {
            "bone palette exceeds $MAX_BONES"
        }
        val buffer = ByteBuffer.allocate(BONE_BLOCK_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until MAX_BONES) {
            packMatrixColumnMajor(buffer, currentBones.getOrElse(i) { Mat4.IDENTITY })
        }
        for (i in 0 until MAX_BONES) {
            packMatrixColumnMajor(buffer, previousBones.getOrElse(i) { Mat4.IDENTITY })
        }
        return buffer.array()
    }
}

/** Builds velocity prepass plans from tracker output. */
public object VelocityPassPlanner {
    /**
     * Draws sorted by variant (pipeline switches minimized), static
     * objects first (they early-z the depth the velocity pass shares
     * with the main pass), transparents last with full reactivity.
     */
    public fun plan(
        states: List<ObjectMotionState>,
        currentViewProjection: Mat4,
        previousViewProjection: Mat4,
        capabilities: VelocityCapabilities = VelocityCapabilities(),
        timeSeconds: Float = 0f,
    ): VelocityPassPlan {
        val choice = VelocityFallback.choose(capabilities)
        val sorted =
            states.sortedWith(
                compareBy<ObjectMotionState> { variantOrder(it.kind) }.thenBy { it.objectId },
            )
        val uniforms =
            ByteBuffer
                .allocate(sorted.size * VelocityUniformPacking.OBJECT_BLOCK_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN)
        val draws =
            sorted.mapIndexed { index, state ->
                val offset = index * VelocityUniformPacking.OBJECT_BLOCK_BYTES
                val block = VelocityUniformPacking.packObjectBlock(state, timeSeconds)
                uniforms.position(offset)
                uniforms.put(block)
                VelocityDrawItem(
                    objectId = state.objectId,
                    kind = state.kind,
                    uniformOffset = offset,
                    reactive = state.effectiveReactive(),
                    historyValid = state.historyValid,
                )
            }
        return VelocityPassPlan(
            draws = draws,
            objectUniforms = uniforms.array(),
            frameUniforms = VelocityUniformPacking.packFrameBlock(currentViewProjection, previousViewProjection),
            mode = choice.mode,
        )
    }

    private fun variantOrder(kind: VelocityObjectKind): Int =
        when (kind) {
            VelocityObjectKind.STATIC -> 0
            VelocityObjectKind.RIGID -> 1
            VelocityObjectKind.SKINNED -> 2
            VelocityObjectKind.MORPH -> 3
            VelocityObjectKind.PROCEDURAL -> 4
            VelocityObjectKind.TRANSPARENT -> 5
        }

    /** Bytes for velocity (RGBA16F) + object id (R32F) targets at extent. */
    public fun targetBytes(
        width: Int,
        height: Int,
        mode: VelocityMode,
    ): Long {
        require(width > 0 && height > 0) { "extent must be positive" }
        val pixels = width.toLong() * height
        return when (mode) {
            VelocityMode.OBJECT_VELOCITY -> pixels * (8 + 4)
            VelocityMode.OBJECT_VELOCITY_NO_ID -> pixels * 8
            VelocityMode.CAMERA_ONLY -> pixels * 8
            VelocityMode.NO_TAA -> 0
        }
    }
}

/**
 * Tile dilation kernel: each pixel takes the velocity/id of the
 * closest-depth pixel in its 8x8 tile. Bindings: 0 velocity in
 * (xy velocity, z depth01, w reactive), 1 id in (r = object id as
 * float), 2 velocity out, 3 id out. Push: width, height, tileSize, 0.
 */
public object VelocityDilationShader {
    public const val VELOCITY_IN_BINDING: Int = 0
    public const val ID_IN_BINDING: Int = 1
    public const val VELOCITY_OUT_BINDING: Int = 2
    public const val ID_OUT_BINDING: Int = 3
    public const val PUSH_CONSTANT_BYTES: Int = 16
    public const val TILE_SIZE: Int = 8

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            VELOCITY_IN_BINDING to DescriptorKind.STORAGE_TEXTURE,
            ID_IN_BINDING to DescriptorKind.STORAGE_TEXTURE,
            VELOCITY_OUT_BINDING to DescriptorKind.STORAGE_TEXTURE,
            ID_OUT_BINDING to DescriptorKind.STORAGE_TEXTURE,
        )

    public fun packPushConstants(
        width: Int,
        height: Int,
    ): ByteArray {
        require(width > 0 && height > 0) { "extent must be positive" }
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(width.toFloat())
        buffer.putFloat(height.toFloat())
        buffer.putFloat(TILE_SIZE.toFloat())
        buffer.putFloat(0f)
        return buffer.array()
    }

    @Suppress("LongMethod")
    public fun dilate(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder = ComputeShaderBuilder(apiVersion, 8, 8)
        val velocityIn = builder.storageImage(VELOCITY_IN_BINDING, "velIn", access = ComputeAccess.READ_ONLY)
        val idIn = builder.storageImage(ID_IN_BINDING, "idIn", access = ComputeAccess.READ_ONLY)
        val velocityOut = builder.storageImage(VELOCITY_OUT_BINDING, "velOut", access = ComputeAccess.WRITE_ONLY)
        val idOut = builder.storageImage(ID_OUT_BINDING, "idOut", access = ComputeAccess.WRITE_ONLY)
        builder.pushConstants(vec4Count = 1)
        builder.beginBody()
        val x = builder.globalIdComponent(0)
        val y = builder.globalIdComponent(1)
        val params = builder.pushVec4(0)
        val width = builder.floatToUint(builder.extract(params, 0))
        val height = builder.floatToUint(builder.extract(params, 1))
        val tile = builder.floatToUint(builder.extract(params, 2))
        builder.ifThen(builder.and(builder.uLess(x, width), builder.uLess(y, height))) {
            val tileOriginX = builder.uSub(x, builder.uMod(x, tile))
            val tileOriginY = builder.uSub(y, builder.uMod(y, tile))
            val maxX = builder.uSub(width, builder.constUint(1))
            val maxY = builder.uSub(height, builder.constUint(1))
            var bestVelocity = builder.imageRead(velocityIn, builder.imageCoordinate(x, y))
            var bestId = builder.imageRead(idIn, builder.imageCoordinate(x, y))
            var bestDepth = builder.extract(bestVelocity, 2)
            // Unrolled 8x8 tile scan, branchless select on depth.
            for (dy in 0 until TILE_SIZE) {
                for (dx in 0 until TILE_SIZE) {
                    if (dx == 0 && dy == 0) continue
                    val candidateXRaw = builder.uAdd(tileOriginX, builder.constUint(dx))
                    val candidateYRaw = builder.uAdd(tileOriginY, builder.constUint(dy))
                    val candidateX =
                        builder.selectUint(builder.uLess(candidateXRaw, width), candidateXRaw, maxX)
                    val candidateY =
                        builder.selectUint(builder.uLess(candidateYRaw, height), candidateYRaw, maxY)
                    val coord = builder.imageCoordinate(candidateX, candidateY)
                    val candidate = builder.imageRead(velocityIn, coord)
                    val candidateDepth = builder.extract(candidate, 2)
                    val closer = builder.fLess(candidateDepth, bestDepth)
                    bestVelocity = builder.selectVec(builder.vec4Type, closer, candidate, bestVelocity)
                    bestId = builder.selectVec(builder.vec4Type, closer, builder.imageRead(idIn, coord), bestId)
                    bestDepth = builder.selectFloat(closer, candidateDepth, bestDepth)
                }
            }
            // Keep this pixel's own depth/reactive; dilate velocity + id only.
            val own = builder.imageRead(velocityIn, builder.imageCoordinate(x, y))
            val result =
                builder.vec4Of(
                    builder.extract(bestVelocity, 0),
                    builder.extract(bestVelocity, 1),
                    builder.extract(own, 2),
                    builder.extract(own, 3),
                )
            builder.imageWrite(velocityOut, builder.imageCoordinate(x, y), result)
            builder.imageWrite(idOut, builder.imageCoordinate(x, y), bestId)
        }
        return builder.finish()
    }
}

/**
 * Object-aware TAA resolve kernel. Bindings: 0 current HDR, 1 history
 * (alpha = depth01), 2 velocity (xy UV, z depth01, w reactive),
 * 3 current id (r), 4 history id (r), 5 resolved out.
 * Push: width, height, historyWeight, reset flag.
 */
public object ObjectTaaResolveShader {
    public const val CURRENT_BINDING: Int = 0
    public const val HISTORY_BINDING: Int = 1
    public const val VELOCITY_BINDING: Int = 2
    public const val CURRENT_ID_BINDING: Int = 3
    public const val HISTORY_ID_BINDING: Int = 4
    public const val OUTPUT_BINDING: Int = 5
    public const val PUSH_CONSTANT_BYTES: Int = 16

    public fun bindings(): List<Pair<Int, DescriptorKind>> = (0..5).map { it to DescriptorKind.STORAGE_TEXTURE }

    public fun packPushConstants(
        width: Int,
        height: Int,
        historyWeight: Float,
        resetHistory: Boolean,
    ): ByteArray {
        require(width > 0 && height > 0) { "extent must be positive" }
        require(historyWeight in 0f..0.99f) { "historyWeight must be in [0, 0.99]" }
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(width.toFloat())
        buffer.putFloat(height.toFloat())
        buffer.putFloat(historyWeight)
        buffer.putFloat(if (resetHistory) 1f else 0f)
        return buffer.array()
    }

    @Suppress("LongMethod", "NestedBlockDepth")
    public fun resolve(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder = ComputeShaderBuilder(apiVersion, 8, 8)
        val current = builder.storageImage(CURRENT_BINDING, "taaCurrent", access = ComputeAccess.READ_ONLY)
        val history = builder.storageImage(HISTORY_BINDING, "taaHistory", access = ComputeAccess.READ_ONLY)
        val velocity = builder.storageImage(VELOCITY_BINDING, "taaVelocity", access = ComputeAccess.READ_ONLY)
        val currentId = builder.storageImage(CURRENT_ID_BINDING, "taaCurrentId", access = ComputeAccess.READ_ONLY)
        val historyId = builder.storageImage(HISTORY_ID_BINDING, "taaHistoryId", access = ComputeAccess.READ_ONLY)
        val output = builder.storageImage(OUTPUT_BINDING, "taaOutput", access = ComputeAccess.WRITE_ONLY)
        builder.pushConstants(vec4Count = 1)
        val resultVar = builder.localVar(builder.vec4Type)
        builder.beginBody()
        val x = builder.globalIdComponent(0)
        val y = builder.globalIdComponent(1)
        val params = builder.pushVec4(0)
        val width = builder.floatToUint(builder.extract(params, 0))
        val height = builder.floatToUint(builder.extract(params, 1))
        val historyWeight = builder.extract(params, 2)
        val reset = builder.extract(params, 3)
        builder.ifThen(builder.and(builder.uLess(x, width), builder.uLess(y, height))) {
            val coord = builder.imageCoordinate(x, y)
            val currentTexel = builder.imageRead(current, coord)
            val velocityTexel = builder.imageRead(velocity, coord)
            val depth = builder.extract(velocityTexel, 2)
            val reactive = builder.extract(velocityTexel, 3)
            builder.fn.store(
                resultVar,
                builder.vec4Of(
                    builder.extract(currentTexel, 0),
                    builder.extract(currentTexel, 1),
                    builder.extract(currentTexel, 2),
                    depth,
                ),
            )
            val widthFloat = builder.uintToFloat(width)
            val heightFloat = builder.uintToFloat(height)
            val historyXFloat =
                builder.fSub(builder.uintToFloat(x), builder.fMul(builder.extract(velocityTexel, 0), widthFloat))
            val historyYFloat =
                builder.fSub(builder.uintToFloat(y), builder.fMul(builder.extract(velocityTexel, 1), heightFloat))
            val historyX = builder.floatToInt(builder.floor(builder.fAdd(historyXFloat, builder.constFloat(0.5f))))
            val historyY = builder.floatToInt(builder.floor(builder.fAdd(historyYFloat, builder.constFloat(0.5f))))
            val insideX =
                builder.and(
                    builder.fn.binary(
                        dev.ma3d.renderpbr.SpirvOp.S_GREATER_THAN_EQUAL,
                        builder.boolType,
                        historyX,
                        builder.constInt(0),
                    ),
                    builder.iLess(historyX, builder.floatToInt(widthFloat)),
                )
            val insideY =
                builder.and(
                    builder.fn.binary(
                        dev.ma3d.renderpbr.SpirvOp.S_GREATER_THAN_EQUAL,
                        builder.boolType,
                        historyY,
                        builder.constInt(0),
                    ),
                    builder.iLess(historyY, builder.floatToInt(heightFloat)),
                )
            val usable =
                builder.and(
                    builder.and(insideX, insideY),
                    builder.and(
                        builder.fLess(reset, builder.constFloat(0.5f)),
                        builder.fLess(reactive, builder.constFloat(0.999f)),
                    ),
                )
            builder.ifThen(usable) {
                val historyCoord = builder.imageCoordinateSigned(historyX, historyY)
                val historyTexel = builder.imageRead(history, historyCoord)
                val historyDepth = builder.extract(historyTexel, 3)
                val depthDelta = builder.ext(GlslStd450Ops.F_ABS, builder.fSub(depth, historyDepth))
                val depthThreshold =
                    builder.fMul(builder.constFloat(0.05f), builder.fMax(builder.constFloat(1f), depth))
                val currentIdValue = builder.extract(builder.imageRead(currentId, coord), 0)
                val historyIdValue = builder.extract(builder.imageRead(historyId, historyCoord), 0)
                val idDelta = builder.ext(GlslStd450Ops.F_ABS, builder.fSub(currentIdValue, historyIdValue))
                val sameObject = builder.fLess(idDelta, builder.constFloat(0.5f))
                builder.ifThen(builder.and(builder.fLessEq(depthDelta, depthThreshold), sameObject)) {
                    val speed =
                        builder.sqrt(
                            builder.fAdd(
                                builder.fMul(builder.extract(velocityTexel, 0), builder.extract(velocityTexel, 0)),
                                builder.fMul(builder.extract(velocityTexel, 1), builder.extract(velocityTexel, 1)),
                            ),
                        )
                    val speedFactor =
                        builder.fClamp(
                            builder.exp(builder.fMul(speed, builder.constFloat(-40f))),
                            builder.constFloat(0.5f),
                            builder.constFloat(1f),
                        )
                    val weight =
                        builder.fMul(
                            builder.fMul(historyWeight, speedFactor),
                            builder.fSub(builder.constFloat(1f), reactive),
                        )
                    val blended =
                        builder.vAdd(
                            builder.vec3Type,
                            builder.vScale(
                                builder.vec3Type,
                                builder.xyz(currentTexel),
                                builder.fSub(builder.constFloat(1f), weight),
                            ),
                            builder.vScale(builder.vec3Type, builder.xyz(historyTexel), weight),
                        )
                    builder.fn.store(
                        resultVar,
                        builder.vec4Of(
                            builder.extract(blended, 0),
                            builder.extract(blended, 1),
                            builder.extract(blended, 2),
                            depth,
                        ),
                    )
                }
            }
            builder.imageWrite(output, coord, builder.fn.load(builder.vec4Type, resultVar))
        }
        return builder.finish()
    }
}

/** Dispatch sizing + history target rotation for the velocity passes. */
public object VelocityDispatch {
    public fun dilationGroups(
        width: Int,
        height: Int,
    ): Pair<Int, Int> = ComputeDispatch.groups2d(width, height, 8, 8)

    public fun resolveGroups(
        width: Int,
        height: Int,
    ): Pair<Int, Int> = ComputeDispatch.groups2d(width, height, 8, 8)

    /** Ping-pong history indices: frame f writes f%2, reads 1-f%2. */
    public fun historyIndices(frame: Long): Pair<Int, Int> {
        val write = (frame % 2).toInt()
        return write to (1 - write)
    }

    /** Camera-only velocity for a static point: the fallback rung's math. */
    public fun cameraOnlyVelocity(
        worldPoint: Vec3,
        currentUv: dev.ma3d.math.Vec2,
        previousViewProjection: Mat4,
    ): dev.ma3d.math.Vec2 {
        val clip =
            dev.ma3d.renderpbr.VelocityProjection
                .clipPosition(previousViewProjection, worldPoint)
        if (clip.w <= 1e-6f) return dev.ma3d.math.Vec2.ZERO
        return currentUv -
            dev.ma3d.renderpbr.VelocityProjection
                .clipToUv(clip)
    }
}
