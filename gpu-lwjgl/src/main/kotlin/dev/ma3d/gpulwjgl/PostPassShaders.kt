package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.renderpbr.DecalStack
import dev.ma3d.renderpbr.DensityVolume
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.FroxelGridConfig
import dev.ma3d.renderpbr.PhaseFunction
import dev.ma3d.renderpbr.ProjectedDecal
import dev.ma3d.renderpbr.SsrSettings
import dev.ma3d.renderpbr.VirtualTextureDesc
import dev.ma3d.renderpbr.VolumetricLight
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/*
 * GPU post-processing kernels (wave 7): TAA resolve, Hi-Z pyramid
 * build, Hi-Z SSR, froxel volumetric inject/integrate/composite,
 * projected decals and virtual-texture feedback/resolve.
 *
 * Each kernel mirrors a CPU definition that already exists in
 * render-pbr (TaaResolver, SsrHiZ/ScreenSpaceReflections,
 * FroxelVolumetrics, DecalStack, VirtualTextureStreamer) and ships
 * with a Kotlin mirror of the shader algorithm in this file, so the
 * equivalence is testable without a driver and the native readback
 * tests compare device output against the same reference.
 *
 * Input contracts are deliberately explicit about what a forward
 * renderer can actually provide: HDR colour and view depth are real
 * presenter targets; normals for SSR/decals come from a normal
 * buffer when one exists and from depth derivatives otherwise (the
 * decal kernel reconstructs them); velocity is an RG image the
 * caller fills (zero velocity + jitter is the static-camera case,
 * which is still correct TAA).
 */

/** Shared 8x8 image-kernel shape. */
public object PostKernelShape {
    public const val LOCAL_X: Int = 8
    public const val LOCAL_Y: Int = 8

    public fun groups(
        width: Int,
        height: Int,
    ): Pair<Int, Int> = ComputeDispatch.groups2d(width, height, LOCAL_X, LOCAL_Y)
}

// ---------------------------------------------------------------------
// TAA resolve
// ---------------------------------------------------------------------

/**
 * Temporal resolve mirroring render-pbr's TaaResolver: reproject
 * history by velocity (nearest texel), reject on depth
 * disocclusion, clamp history to the current 3x3 neighbourhood,
 * blend with a speed-dependent weight. History alpha carries the
 * resolved frame's view depth for the next frame's rejection test.
 *
 * Bindings: 0 current HDR (read), 1 history (read), 2 velocity+depth
 * (read: xy = UV velocity, z = current view depth), 3 resolved
 * (write). Push: (width, height, historyWeight, resetHistory).
 */
public object TaaResolveShader {
    public const val CURRENT_BINDING: Int = 0
    public const val HISTORY_BINDING: Int = 1
    public const val VELOCITY_BINDING: Int = 2
    public const val OUTPUT_BINDING: Int = 3
    public const val PUSH_CONSTANT_BYTES: Int = 16

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            CURRENT_BINDING to DescriptorKind.STORAGE_TEXTURE,
            HISTORY_BINDING to DescriptorKind.STORAGE_TEXTURE,
            VELOCITY_BINDING to DescriptorKind.STORAGE_TEXTURE,
            OUTPUT_BINDING to DescriptorKind.STORAGE_TEXTURE,
        )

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

    @Suppress("LongMethod")
    public fun resolve(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder =
            ComputeShaderBuilder(apiVersion, PostKernelShape.LOCAL_X, PostKernelShape.LOCAL_Y)
        val current =
            builder.storageImage(CURRENT_BINDING, "taaCurrent", access = ComputeAccess.READ_ONLY)
        val history =
            builder.storageImage(HISTORY_BINDING, "taaHistory", access = ComputeAccess.READ_ONLY)
        val velocity =
            builder.storageImage(VELOCITY_BINDING, "taaVelocity", access = ComputeAccess.READ_ONLY)
        val output =
            builder.storageImage(OUTPUT_BINDING, "taaOutput", access = ComputeAccess.WRITE_ONLY)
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
            // Default result: current colour, current depth in alpha.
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
                builder.fSub(
                    builder.uintToFloat(x),
                    builder.fMul(builder.extract(velocityTexel, 0), widthFloat),
                )
            val historyYFloat =
                builder.fSub(
                    builder.uintToFloat(y),
                    builder.fMul(builder.extract(velocityTexel, 1), heightFloat),
                )
            val historyX =
                builder.floatToInt(builder.floor(builder.fAdd(historyXFloat, builder.constFloat(0.5f))))
            val historyY =
                builder.floatToInt(builder.floor(builder.fAdd(historyYFloat, builder.constFloat(0.5f))))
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
                    builder.fLess(reset, builder.constFloat(0.5f)),
                )
            builder.ifThen(usable) {
                val historyTexel =
                    builder.imageRead(history, builder.imageCoordinateSigned(historyX, historyY))
                val historyDepth = builder.extract(historyTexel, 3)
                val depthDelta =
                    builder.ext(
                        GlslStd450Ops.F_ABS,
                        builder.fSub(depth, historyDepth),
                    )
                val depthThreshold =
                    builder.fMul(
                        builder.constFloat(0.05f),
                        builder.fMax(builder.constFloat(1f), depth),
                    )
                builder.ifThen(builder.fLessEq(depthDelta, depthThreshold)) {
                    // 3x3 neighbourhood clamp of the history colour.
                    var neighbourhoodMin = builder.xyz(currentTexel)
                    var neighbourhoodMax = builder.xyz(currentTexel)
                    for (dy in -1..1) {
                        for (dx in -1..1) {
                            if (dx == 0 && dy == 0) continue
                            val sampleX =
                                builder.fClamp(
                                    builder.fAdd(
                                        builder.uintToFloat(x),
                                        builder.constFloat(dx.toFloat()),
                                    ),
                                    builder.constFloat(0f),
                                    builder.fSub(widthFloat, builder.constFloat(1f)),
                                )
                            val sampleY =
                                builder.fClamp(
                                    builder.fAdd(
                                        builder.uintToFloat(y),
                                        builder.constFloat(dy.toFloat()),
                                    ),
                                    builder.constFloat(0f),
                                    builder.fSub(heightFloat, builder.constFloat(1f)),
                                )
                            val neighbour =
                                builder.xyz(
                                    builder.imageRead(
                                        current,
                                        builder.imageCoordinateSigned(
                                            builder.floatToInt(sampleX),
                                            builder.floatToInt(sampleY),
                                        ),
                                    ),
                                )
                            neighbourhoodMin =
                                builder.vMin(builder.vec3Type, neighbourhoodMin, neighbour)
                            neighbourhoodMax =
                                builder.vMax(builder.vec3Type, neighbourhoodMax, neighbour)
                        }
                    }
                    val clampedHistory =
                        builder.vClamp(
                            builder.vec3Type,
                            builder.xyz(historyTexel),
                            neighbourhoodMin,
                            neighbourhoodMax,
                        )
                    val speed =
                        builder.sqrt(
                            builder.fAdd(
                                builder.fMul(
                                    builder.extract(velocityTexel, 0),
                                    builder.extract(velocityTexel, 0),
                                ),
                                builder.fMul(
                                    builder.extract(velocityTexel, 1),
                                    builder.extract(velocityTexel, 1),
                                ),
                            ),
                        )
                    val speedFactor =
                        builder.fClamp(
                            builder.exp(builder.fMul(speed, builder.constFloat(-40f))),
                            builder.constFloat(0.5f),
                            builder.constFloat(1f),
                        )
                    val weight = builder.fMul(historyWeight, speedFactor)
                    val blended =
                        builder.vAdd(
                            builder.vec3Type,
                            builder.vScale(
                                builder.vec3Type,
                                builder.xyz(currentTexel),
                                builder.fSub(builder.constFloat(1f), weight),
                            ),
                            builder.vScale(builder.vec3Type, clampedHistory, weight),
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

/**
 * CPU mirror of [TaaResolveShader] over packed RGBA float arrays
 * (history alpha = depth), matching TaaResolver's math.
 */
public object TaaResolveReference {
    @Suppress("LongParameterList", "NestedBlockDepth")
    public fun resolve(
        width: Int,
        height: Int,
        current: FloatArray,
        history: FloatArray,
        velocityDepth: FloatArray,
        historyWeight: Float,
        resetHistory: Boolean,
    ): FloatArray {
        require(current.size == width * height * 4) { "current size mismatch" }
        require(history.size == width * height * 4) { "history size mismatch" }
        require(velocityDepth.size == width * height * 4) { "velocity size mismatch" }
        val out = FloatArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val at = (y * width + x) * 4
                val depth = velocityDepth[at + 2]
                var red = current[at]
                var green = current[at + 1]
                var blue = current[at + 2]
                if (!resetHistory) {
                    val historyX = floor(x - velocityDepth[at] * width + 0.5f).toInt()
                    val historyY = floor(y - velocityDepth[at + 1] * height + 0.5f).toInt()
                    if (historyX in 0 until width && historyY in 0 until height) {
                        val historyAt = (historyY * width + historyX) * 4
                        val depthDelta = abs(depth - history[historyAt + 3])
                        if (depthDelta <= 0.05f * max(1f, depth)) {
                            var minR = Float.MAX_VALUE
                            var minG = Float.MAX_VALUE
                            var minB = Float.MAX_VALUE
                            var maxR = -Float.MAX_VALUE
                            var maxG = -Float.MAX_VALUE
                            var maxB = -Float.MAX_VALUE
                            for (dy in -1..1) {
                                for (dx in -1..1) {
                                    val nx = (x + dx).coerceIn(0, width - 1)
                                    val ny = (y + dy).coerceIn(0, height - 1)
                                    val neighbour = (ny * width + nx) * 4
                                    minR = min(minR, current[neighbour])
                                    minG = min(minG, current[neighbour + 1])
                                    minB = min(minB, current[neighbour + 2])
                                    maxR = max(maxR, current[neighbour])
                                    maxG = max(maxG, current[neighbour + 1])
                                    maxB = max(maxB, current[neighbour + 2])
                                }
                            }
                            val speed =
                                sqrt(
                                    velocityDepth[at] * velocityDepth[at] +
                                        velocityDepth[at + 1] * velocityDepth[at + 1],
                                )
                            val weight =
                                historyWeight * exp(-speed * 40f).coerceIn(0.5f, 1f)
                            red =
                                red * (1f - weight) +
                                history[historyAt].coerceIn(minR, maxR) * weight
                            green =
                                green * (1f - weight) +
                                history[historyAt + 1].coerceIn(minG, maxG) * weight
                            blue =
                                blue * (1f - weight) +
                                history[historyAt + 2].coerceIn(minB, maxB) * weight
                        }
                    }
                }
                out[at] = red
                out[at + 1] = green
                out[at + 2] = blue
                out[at + 3] = depth
            }
        }
        return out
    }
}

// ---------------------------------------------------------------------
// Hi-Z pyramid
// ---------------------------------------------------------------------

/** Level layout of a min-depth pyramid stored in one SSBO. */
public class HiZPyramidLayout(
    public val width: Int,
    public val height: Int,
) {
    init {
        require(width > 0 && height > 0) { "size must be positive" }
    }

    public class Level(
        public val width: Int,
        public val height: Int,
        public val offset: Int,
    ) {
        public val texelCount: Int
            get() = width * height
    }

    public val levels: List<Level> = buildLevels()

    public val levelCount: Int
        get() = levels.size

    public val totalTexels: Int
        get() = levels.sumOf { it.texelCount }

    public val bufferBytes: Long
        get() = totalTexels.toLong() * 4L

    private fun buildLevels(): List<Level> {
        val result = mutableListOf<Level>()
        var levelWidth = width
        var levelHeight = height
        var offset = 0
        while (true) {
            result += Level(levelWidth, levelHeight, offset)
            offset += levelWidth * levelHeight
            if (levelWidth == 1 && levelHeight == 1) break
            levelWidth = max(1, levelWidth / 2)
            levelHeight = max(1, levelHeight / 2)
        }
        return result
    }

    /** Level used for SSR coarse rejection (clamped to the pyramid). */
    public fun coarseLevel(requested: Int = 2): Level = levels[requested.coerceIn(0, levels.size - 1)]
}

/**
 * Hi-Z build kernel: one dispatch per level, min of the 2x2 source
 * texels (clamped at edges), exactly SsrHiZ's CPU construction.
 * Bindings: 0 pyramid SSBO (float, read/write). Push:
 * (srcWidth, srcHeight, srcOffset, dstOffset),
 * (dstWidth, dstHeight, 0, 0).
 */
public object HiZBuildShader {
    public const val PYRAMID_BINDING: Int = 0
    public const val PUSH_CONSTANT_BYTES: Int = 32

    public fun bindings(): List<Pair<Int, DescriptorKind>> = listOf(PYRAMID_BINDING to DescriptorKind.STORAGE_BUFFER)

    public fun packPushConstants(
        source: HiZPyramidLayout.Level,
        destination: HiZPyramidLayout.Level,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(source.width.toFloat())
        buffer.putFloat(source.height.toFloat())
        buffer.putFloat(source.offset.toFloat())
        buffer.putFloat(destination.offset.toFloat())
        buffer.putFloat(destination.width.toFloat())
        buffer.putFloat(destination.height.toFloat())
        buffer.putFloat(0f)
        buffer.putFloat(0f)
        return buffer.array()
    }

    public fun buildLevel(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder =
            ComputeShaderBuilder(apiVersion, PostKernelShape.LOCAL_X, PostKernelShape.LOCAL_Y)
        val pyramid = builder.bufferFloat(PYRAMID_BINDING, "hiZPyramid")
        builder.pushConstants(vec4Count = 2)
        builder.beginBody()
        val x = builder.globalIdComponent(0)
        val y = builder.globalIdComponent(1)
        val src = builder.pushVec4(0)
        val dst = builder.pushVec4(1)
        val srcWidth = builder.floatToUint(builder.extract(src, 0))
        val srcHeight = builder.floatToUint(builder.extract(src, 1))
        val srcOffset = builder.floatToUint(builder.extract(src, 2))
        val dstOffset = builder.floatToUint(builder.extract(src, 3))
        val dstWidth = builder.floatToUint(builder.extract(dst, 0))
        val dstHeight = builder.floatToUint(builder.extract(dst, 1))
        builder.ifThen(builder.and(builder.uLess(x, dstWidth), builder.uLess(y, dstHeight))) {
            val two = builder.constUint(2)
            val one = builder.constUint(1)
            val srcX0 = builder.uMul(x, two)
            val srcY0 = builder.uMul(y, two)
            // Clamp the second tap to the source edge (odd sizes).
            val srcX1 =
                builder.selectUint(
                    builder.uLess(builder.uAdd(srcX0, one), srcWidth),
                    builder.uAdd(srcX0, one),
                    builder.uSub(srcWidth, one),
                )
            val srcY1 =
                builder.selectUint(
                    builder.uLess(builder.uAdd(srcY0, one), srcHeight),
                    builder.uAdd(srcY0, one),
                    builder.uSub(srcHeight, one),
                )

            fun loadAt(
                sampleX: Int,
                sampleY: Int,
            ): Int =
                builder.loadElement(
                    pyramid,
                    builder.uAdd(srcOffset, builder.uAdd(builder.uMul(sampleY, srcWidth), sampleX)),
                )
            val minimum =
                builder.fMin(
                    builder.fMin(loadAt(srcX0, srcY0), loadAt(srcX1, srcY0)),
                    builder.fMin(loadAt(srcX0, srcY1), loadAt(srcX1, srcY1)),
                )
            builder.storeElement(
                pyramid,
                builder.uAdd(dstOffset, builder.uAdd(builder.uMul(y, dstWidth), x)),
                minimum,
            )
        }
        return builder.finish()
    }
}

/** CPU mirror of the Hi-Z build over a packed pyramid array. */
public object HiZBuildReference {
    /** Builds every level from level-0 [depth]; returns the pyramid. */
    public fun buildPyramid(
        layout: HiZPyramidLayout,
        depth: FloatArray,
    ): FloatArray {
        require(depth.size == layout.width * layout.height) { "depth size mismatch" }
        val pyramid = FloatArray(layout.totalTexels)
        depth.copyInto(pyramid, 0)
        for (level in 1 until layout.levelCount) {
            buildLevel(layout, pyramid, level)
        }
        return pyramid
    }

    public fun buildLevel(
        layout: HiZPyramidLayout,
        pyramid: FloatArray,
        level: Int,
    ) {
        require(level in 1 until layout.levelCount) { "level $level has no source" }
        val source = layout.levels[level - 1]
        val destination = layout.levels[level]
        for (y in 0 until destination.height) {
            for (x in 0 until destination.width) {
                var minimum = Float.POSITIVE_INFINITY
                for (dy in 0..1) {
                    for (dx in 0..1) {
                        val sx = min(x * 2 + dx, source.width - 1)
                        val sy = min(y * 2 + dy, source.height - 1)
                        minimum =
                            min(minimum, pyramid[source.offset + sy * source.width + sx])
                    }
                }
                pyramid[destination.offset + y * destination.width + x] = minimum
            }
        }
    }
}

// ---------------------------------------------------------------------
// Screen-space reflections (Hi-Z accelerated)
// ---------------------------------------------------------------------

/**
 * SSR compute kernel mirroring ScreenSpaceReflections.trace: march
 * the reflected ray in UV space with inverse-depth interpolation,
 * skip segments the Hi-Z coarse level proves empty, binary-refine
 * the crossing, fade by edge/roughness/distance/facing. The output
 * is the reflection contribution (hit colour x Fresnel x
 * confidence), ready to add into HDR. Colour fetch is nearest-texel
 * where the CPU reference bilinear-filters; hit UV and confidence
 * match the reference exactly.
 *
 * Bindings: 0 HDR colour (read), 1 view depth SSBO (read),
 * 2 normal+roughness image (read: xyz view normal, w roughness),
 * 3 Hi-Z pyramid SSBO (read), 4 output (write).
 * Push: (width, height, tanHalfFovY, aspect),
 * (maxSteps, maxDistance, thickness, maxRoughness),
 * (edgeFadeUv, minStrength, hiZOffset, hiZWidth),
 * (hiZHeight, binaryRefineSteps, f0, 0).
 */
public object SsrShader {
    public const val COLOR_BINDING: Int = 0
    public const val DEPTH_BINDING: Int = 1
    public const val NORMAL_BINDING: Int = 2
    public const val HIZ_BINDING: Int = 3
    public const val OUTPUT_BINDING: Int = 4
    public const val PUSH_CONSTANT_BYTES: Int = 64

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            COLOR_BINDING to DescriptorKind.STORAGE_TEXTURE,
            DEPTH_BINDING to DescriptorKind.STORAGE_BUFFER,
            NORMAL_BINDING to DescriptorKind.STORAGE_TEXTURE,
            HIZ_BINDING to DescriptorKind.STORAGE_BUFFER,
            OUTPUT_BINDING to DescriptorKind.STORAGE_TEXTURE,
        )

    @Suppress("LongParameterList")
    public fun packPushConstants(
        width: Int,
        height: Int,
        tanHalfFovY: Float,
        aspect: Float,
        settings: SsrSettings,
        hiZCoarse: HiZPyramidLayout.Level,
        f0: Float = 0.04f,
    ): ByteArray {
        require(width > 0 && height > 0) { "extent must be positive" }
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(width.toFloat())
        buffer.putFloat(height.toFloat())
        buffer.putFloat(tanHalfFovY)
        buffer.putFloat(aspect)
        buffer.putFloat(settings.maxSteps.toFloat())
        buffer.putFloat(settings.maxDistance)
        buffer.putFloat(settings.thickness)
        buffer.putFloat(settings.maxRoughness)
        buffer.putFloat(settings.edgeFadeUv)
        buffer.putFloat(settings.minStrength)
        buffer.putFloat(hiZCoarse.offset.toFloat())
        buffer.putFloat(hiZCoarse.width.toFloat())
        buffer.putFloat(hiZCoarse.height.toFloat())
        buffer.putFloat(settings.binaryRefineSteps.toFloat())
        buffer.putFloat(f0)
        buffer.putFloat(0f)
        return buffer.array()
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    public fun trace(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder =
            ComputeShaderBuilder(apiVersion, PostKernelShape.LOCAL_X, PostKernelShape.LOCAL_Y)
        val color =
            builder.storageImage(COLOR_BINDING, "ssrColor", access = ComputeAccess.READ_ONLY)
        val depthBuffer = builder.bufferFloat(DEPTH_BINDING, "ssrDepth", ComputeAccess.READ_ONLY)
        val normalImage =
            builder.storageImage(NORMAL_BINDING, "ssrNormal", access = ComputeAccess.READ_ONLY)
        val hiZ = builder.bufferFloat(HIZ_BINDING, "ssrHiZ", ComputeAccess.READ_ONLY)
        val output =
            builder.storageImage(OUTPUT_BINDING, "ssrOutput", access = ComputeAccess.WRITE_ONLY)
        builder.pushConstants(vec4Count = 4)
        val hitFlag = builder.localVar(builder.uintType)
        val hitU = builder.localVar(builder.floatType)
        val hitV = builder.localVar(builder.floatType)
        val hitConfidence = builder.localVar(builder.floatType)
        val previousDelta = builder.localVar(builder.floatType)
        val hasPrevious = builder.localVar(builder.uintType)
        val stepVar = builder.localVar(builder.uintType)
        val refineVar = builder.localVar(builder.uintType)
        val lowT = builder.localVar(builder.floatType)
        val highT = builder.localVar(builder.floatType)
        builder.beginBody()
        val x = builder.globalIdComponent(0)
        val y = builder.globalIdComponent(1)
        val extent = builder.pushVec4(0)
        val march = builder.pushVec4(1)
        val fade = builder.pushVec4(2)
        val extra = builder.pushVec4(3)
        val width = builder.floatToUint(builder.extract(extent, 0))
        val height = builder.floatToUint(builder.extract(extent, 1))
        val tanHalfFovY = builder.extract(extent, 2)
        val aspect = builder.extract(extent, 3)
        val maxSteps = builder.floatToUint(builder.extract(march, 0))
        val maxDistance = builder.extract(march, 1)
        val thickness = builder.extract(march, 2)
        val maxRoughness = builder.extract(march, 3)
        val edgeFadeUv = builder.extract(fade, 0)
        val minStrength = builder.extract(fade, 1)
        val hiZOffset = builder.floatToUint(builder.extract(fade, 2))
        val hiZWidth = builder.floatToUint(builder.extract(fade, 3))
        val hiZHeight = builder.floatToUint(builder.extract(extra, 0))
        val refineSteps = builder.floatToUint(builder.extract(extra, 1))
        val f0 = builder.extract(extra, 2)
        builder.ifThen(builder.and(builder.uLess(x, width), builder.uLess(y, height))) {
            val coord = builder.imageCoordinate(x, y)
            val index = builder.uAdd(builder.uMul(y, width), x)
            val depth = builder.loadElement(depthBuffer, index)
            val normalTexel = builder.imageRead(normalImage, coord)
            val roughness = builder.extract(normalTexel, 3)
            builder.fn.store(hitFlag, builder.constUint(0))
            builder.fn.store(hitConfidence, builder.constFloat(0f))
            builder.fn.store(hasPrevious, builder.constUint(0))
            val widthFloat = builder.uintToFloat(width)
            val heightFloat = builder.uintToFloat(height)
            val u =
                builder.fDiv(
                    builder.fAdd(builder.uintToFloat(x), builder.constFloat(0.5f)),
                    widthFloat,
                )
            val v =
                builder.fDiv(
                    builder.fAdd(builder.uintToFloat(y), builder.constFloat(0.5f)),
                    heightFloat,
                )
            val tanHalfFovX = builder.fMul(tanHalfFovY, aspect)

            fun viewPosition(
                sampleU: Int,
                sampleV: Int,
                viewDepth: Int,
            ): Int =
                builder.vec3Of(
                    builder.fMul(
                        builder.fMul(
                            builder.fSub(builder.fMul(sampleU, builder.constFloat(2f)), builder.constFloat(1f)),
                            tanHalfFovX,
                        ),
                        viewDepth,
                    ),
                    builder.fMul(
                        builder.fMul(
                            builder.fSub(builder.constFloat(1f), builder.fMul(sampleV, builder.constFloat(2f))),
                            tanHalfFovY,
                        ),
                        viewDepth,
                    ),
                    builder.fNeg(viewDepth),
                )
            val origin = viewPosition(u, v, depth)
            val normal = builder.normalize3(builder.xyz(normalTexel))
            val viewDir = builder.normalize3(origin)
            val reflectDir =
                builder.vSub(
                    builder.vec3Type,
                    viewDir,
                    builder.vScale(
                        builder.vec3Type,
                        normal,
                        builder.fMul(builder.constFloat(2f), builder.dot3(viewDir, normal)),
                    ),
                )
            val marchable =
                builder.and(
                    builder.fLessEq(roughness, maxRoughness),
                    builder.fLessEq(builder.extract(reflectDir, 2), builder.constFloat(0.99f)),
                )
            builder.ifThen(marchable) {
                val start =
                    builder.vAdd(
                        builder.vec3Type,
                        origin,
                        builder.vScale(builder.vec3Type, normal, builder.constFloat(0.02f)),
                    )
                val endRaw =
                    builder.vAdd(
                        builder.vec3Type,
                        start,
                        builder.vScale(builder.vec3Type, reflectDir, maxDistance),
                    )
                // Clip the end point to the near plane (z = -0.1).
                val clipT =
                    builder.fClamp(
                        builder.fDiv(
                            builder.fSub(builder.constFloat(-0.1f), builder.extract(start, 2)),
                            builder.fSub(builder.extract(endRaw, 2), builder.extract(start, 2)),
                        ),
                        builder.constFloat(0f),
                        builder.constFloat(1f),
                    )
                val needsClip =
                    builder.fGreater(builder.extract(endRaw, 2), builder.constFloat(-0.1f))
                val endDistance =
                    builder.selectFloat(
                        needsClip,
                        builder.fMul(maxDistance, clipT),
                        maxDistance,
                    )
                val end =
                    builder.vAdd(
                        builder.vec3Type,
                        start,
                        builder.vScale(builder.vec3Type, reflectDir, endDistance),
                    )

                fun projectU(point: Int): Int =
                    builder.fAdd(
                        builder.constFloat(0.5f),
                        builder.fMul(
                            builder.constFloat(0.5f),
                            builder.fDiv(
                                builder.extract(point, 0),
                                builder.fMul(tanHalfFovX, builder.fNeg(builder.extract(point, 2))),
                            ),
                        ),
                    )

                fun projectV(point: Int): Int =
                    builder.fSub(
                        builder.constFloat(0.5f),
                        builder.fMul(
                            builder.constFloat(0.5f),
                            builder.fDiv(
                                builder.extract(point, 1),
                                builder.fMul(tanHalfFovY, builder.fNeg(builder.extract(point, 2))),
                            ),
                        ),
                    )
                val startU = projectU(start)
                val startV = projectV(start)
                val startDepth = builder.fNeg(builder.extract(start, 2))
                val endU = projectU(end)
                val endV = projectV(end)
                val endDepth = builder.fNeg(builder.extract(end, 2))
                val startInvDepth =
                    builder.fDiv(
                        builder.constFloat(1f),
                        builder.fMax(startDepth, builder.constFloat(0.0001f)),
                    )
                val endInvDepth =
                    builder.fDiv(
                        builder.constFloat(1f),
                        builder.fMax(endDepth, builder.constFloat(0.0001f)),
                    )

                fun rayAt(t: Int): Triple<Int, Int, Int> {
                    val sampleU =
                        builder.fAdd(startU, builder.fMul(builder.fSub(endU, startU), t))
                    val sampleV =
                        builder.fAdd(startV, builder.fMul(builder.fSub(endV, startV), t))
                    val invDepth =
                        builder.fAdd(
                            startInvDepth,
                            builder.fMul(builder.fSub(endInvDepth, startInvDepth), t),
                        )
                    val rayDepth =
                        builder.fDiv(
                            builder.constFloat(1f),
                            builder.fMax(invDepth, builder.constFloat(0.000001f)),
                        )
                    return Triple(sampleU, sampleV, rayDepth)
                }

                fun depthAtUv(
                    sampleU: Int,
                    sampleV: Int,
                ): Int {
                    val texelX =
                        builder.floatToUint(
                            builder.fClamp(
                                builder.fMul(sampleU, widthFloat),
                                builder.constFloat(0f),
                                builder.fSub(widthFloat, builder.constFloat(1f)),
                            ),
                        )
                    val texelY =
                        builder.floatToUint(
                            builder.fClamp(
                                builder.fMul(sampleV, heightFloat),
                                builder.constFloat(0f),
                                builder.fSub(heightFloat, builder.constFloat(1f)),
                            ),
                        )
                    return builder.loadElement(
                        depthBuffer,
                        builder.uAdd(builder.uMul(texelY, width), texelX),
                    )
                }
                builder.forLoopUint(stepVar, builder.constUint(0), maxSteps) { stepIndex ->
                    val stillSearching =
                        builder.fn.binary(
                            dev.ma3d.renderpbr.SpirvOp.I_EQUAL,
                            builder.boolType,
                            builder.fn.load(builder.uintType, hitFlag),
                            builder.constUint(0),
                        )
                    builder.ifThen(stillSearching) {
                        val step = builder.uAdd(stepIndex, builder.constUint(1))
                        val t =
                            builder.fDiv(
                                builder.uintToFloat(step),
                                builder.uintToFloat(maxSteps),
                            )
                        val (sampleU, sampleV, rayDepth) = rayAt(t)
                        val inside =
                            builder.and(
                                builder.and(
                                    builder.fGreaterEq(sampleU, builder.constFloat(0f)),
                                    builder.fLessEq(sampleU, builder.constFloat(1f)),
                                ),
                                builder.and(
                                    builder.fGreaterEq(sampleV, builder.constFloat(0f)),
                                    builder.fLessEq(sampleV, builder.constFloat(1f)),
                                ),
                            )
                        builder.ifThen(inside) {
                            // Hi-Z coarse rejection.
                            val cellX =
                                builder.floatToUint(
                                    builder.fClamp(
                                        builder.fMul(sampleU, builder.uintToFloat(hiZWidth)),
                                        builder.constFloat(0f),
                                        builder.fSub(
                                            builder.uintToFloat(hiZWidth),
                                            builder.constFloat(1f),
                                        ),
                                    ),
                                )
                            val cellY =
                                builder.floatToUint(
                                    builder.fClamp(
                                        builder.fMul(sampleV, builder.uintToFloat(hiZHeight)),
                                        builder.constFloat(0f),
                                        builder.fSub(
                                            builder.uintToFloat(hiZHeight),
                                            builder.constFloat(1f),
                                        ),
                                    ),
                                )
                            val cellMin =
                                builder.loadElement(
                                    hiZ,
                                    builder.uAdd(
                                        hiZOffset,
                                        builder.uAdd(builder.uMul(cellY, hiZWidth), cellX),
                                    ),
                                )
                            val possiblyHit =
                                builder.fGreaterEq(
                                    rayDepth,
                                    builder.fSub(cellMin, thickness),
                                )
                            builder.ifThen(possiblyHit) {
                                val surfaceDepth = depthAtUv(sampleU, sampleV)
                                val delta = builder.fSub(rayDepth, surfaceDepth)
                                val crossed =
                                    builder.and(
                                        builder.fn.binary(
                                            dev.ma3d.renderpbr.SpirvOp.I_EQUAL,
                                            builder.boolType,
                                            builder.fn.load(builder.uintType, hasPrevious),
                                            builder.constUint(1),
                                        ),
                                        builder.and(
                                            builder.fLessEq(
                                                builder.fn.load(builder.floatType, previousDelta),
                                                builder.constFloat(0f),
                                            ),
                                            builder.fGreater(delta, builder.constFloat(0f)),
                                        ),
                                    )
                                builder.fn.store(previousDelta, delta)
                                builder.fn.store(hasPrevious, builder.constUint(1))
                                val bounded =
                                    builder.fLess(
                                        delta,
                                        builder.fAdd(
                                            thickness,
                                            builder.fMul(rayDepth, builder.constFloat(0.02f)),
                                        ),
                                    )
                                builder.ifThen(builder.and(crossed, bounded)) {
                                    builder.fn.store(
                                        lowT,
                                        builder.fDiv(
                                            builder.uintToFloat(stepIndex),
                                            builder.uintToFloat(maxSteps),
                                        ),
                                    )
                                    builder.fn.store(highT, t)
                                    builder.fn.store(hitU, sampleU)
                                    builder.fn.store(hitV, sampleV)
                                    builder.forLoopUint(
                                        refineVar,
                                        builder.constUint(0),
                                        refineSteps,
                                    ) {
                                        val midT =
                                            builder.fMul(
                                                builder.fAdd(
                                                    builder.fn.load(builder.floatType, lowT),
                                                    builder.fn.load(builder.floatType, highT),
                                                ),
                                                builder.constFloat(0.5f),
                                            )
                                        val (midU, midV, midDepth) = rayAt(midT)
                                        val behind =
                                            builder.fGreater(midDepth, depthAtUv(midU, midV))
                                        builder.ifElse(behind, {
                                            builder.fn.store(highT, midT)
                                            builder.fn.store(hitU, midU)
                                            builder.fn.store(hitV, midV)
                                        }, {
                                            builder.fn.store(lowT, midT)
                                        })
                                    }
                                    val distance =
                                        builder.fMul(
                                            maxDistance,
                                            builder.fn.load(builder.floatType, highT),
                                        )
                                    val finalU = builder.fn.load(builder.floatType, hitU)
                                    val finalV = builder.fn.load(builder.floatType, hitV)
                                    val edgeDistance =
                                        builder.fMin(
                                            builder.fMin(
                                                finalU,
                                                builder.fSub(builder.constFloat(1f), finalU),
                                            ),
                                            builder.fMin(
                                                finalV,
                                                builder.fSub(builder.constFloat(1f), finalV),
                                            ),
                                        )
                                    val edgeFade =
                                        builder.selectFloat(
                                            builder.fLessEq(edgeFadeUv, builder.constFloat(0f)),
                                            builder.constFloat(1f),
                                            builder.fClamp(
                                                builder.fDiv(edgeDistance, edgeFadeUv),
                                                builder.constFloat(0f),
                                                builder.constFloat(1f),
                                            ),
                                        )
                                    val roughnessFade =
                                        builder.fClamp(
                                            builder.fSub(
                                                builder.constFloat(1f),
                                                builder.fDiv(roughness, maxRoughness),
                                            ),
                                            builder.constFloat(0f),
                                            builder.constFloat(1f),
                                        )
                                    val distanceFade =
                                        builder.fClamp(
                                            builder.fSub(
                                                builder.constFloat(1f),
                                                builder.fDiv(distance, maxDistance),
                                            ),
                                            builder.constFloat(0f),
                                            builder.constFloat(1f),
                                        )
                                    val facingFade =
                                        builder.fClamp(
                                            builder.fSub(
                                                builder.constFloat(1f),
                                                builder.fMax(
                                                    builder.extract(reflectDir, 2),
                                                    builder.constFloat(0f),
                                                ),
                                            ),
                                            builder.constFloat(0f),
                                            builder.constFloat(1f),
                                        )
                                    val confidence =
                                        builder.fMul(
                                            builder.fMul(edgeFade, roughnessFade),
                                            builder.fMul(
                                                builder.fAdd(
                                                    builder.constFloat(0.35f),
                                                    builder.fMul(
                                                        builder.constFloat(0.65f),
                                                        distanceFade,
                                                    ),
                                                ),
                                                facingFade,
                                            ),
                                        )
                                    builder.ifThen(
                                        builder.fGreaterEq(confidence, minStrength),
                                    ) {
                                        builder.fn.store(hitFlag, builder.constUint(1))
                                        builder.fn.store(hitConfidence, confidence)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val hit =
                builder.fn.binary(
                    dev.ma3d.renderpbr.SpirvOp.I_EQUAL,
                    builder.boolType,
                    builder.fn.load(builder.uintType, hitFlag),
                    builder.constUint(1),
                )
            val hitTexelX =
                builder.floatToInt(
                    builder.fClamp(
                        builder.fMul(builder.fn.load(builder.floatType, hitU), widthFloat),
                        builder.constFloat(0f),
                        builder.fSub(widthFloat, builder.constFloat(1f)),
                    ),
                )
            val hitTexelY =
                builder.floatToInt(
                    builder.fClamp(
                        builder.fMul(builder.fn.load(builder.floatType, hitV), heightFloat),
                        builder.constFloat(0f),
                        builder.fSub(heightFloat, builder.constFloat(1f)),
                    ),
                )
            val hitColor =
                builder.xyz(
                    builder.imageRead(
                        color,
                        builder.imageCoordinateSigned(hitTexelX, hitTexelY),
                    ),
                )
            val toCamera = builder.normalize3(builder.vScale(builder.vec3Type, origin, builder.constFloat(-1f)))
            val cosTheta =
                builder.fMax(builder.dot3(normal, toCamera), builder.constFloat(0f))
            val fresnel =
                builder.fAdd(
                    f0,
                    builder.fMul(
                        builder.fSub(builder.constFloat(1f), f0),
                        builder.pow(
                            builder.fSub(builder.constFloat(1f), cosTheta),
                            builder.constFloat(5f),
                        ),
                    ),
                )
            val contribution =
                builder.vScale(
                    builder.vec3Type,
                    hitColor,
                    builder.fMul(
                        fresnel,
                        builder.fn.load(builder.floatType, hitConfidence),
                    ),
                )
            val result =
                builder.selectVec(
                    builder.vec3Type,
                    hit,
                    contribution,
                    builder.constVec3(0f, 0f, 0f),
                )
            builder.imageWrite(
                output,
                coord,
                builder.vec4Of(
                    builder.extract(result, 0),
                    builder.extract(result, 1),
                    builder.extract(result, 2),
                    builder.fn.load(builder.floatType, hitConfidence),
                ),
            )
        }
        return builder.finish()
    }
}

/**
 * CPU mirror of [SsrShader] (nearest colour fetch, same march).
 * Returns RGBA float array: rgb contribution, a confidence.
 */
public object SsrReference {
    @Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
    public fun render(
        width: Int,
        height: Int,
        color: FloatArray,
        depth: FloatArray,
        normals: Array<Vec3>,
        roughness: FloatArray,
        tanHalfFovY: Float,
        aspect: Float,
        settings: SsrSettings = SsrSettings(),
        f0: Float = 0.04f,
    ): FloatArray {
        require(color.size == width * height * 4) { "color size mismatch" }
        require(depth.size == width * height) { "depth size mismatch" }
        val layout = HiZPyramidLayout(width, height)
        val pyramid = HiZBuildReference.buildPyramid(layout, depth)
        val coarse = layout.coarseLevel(2)
        val out = FloatArray(width * height * 4)
        val tanHalfFovX = tanHalfFovY * aspect

        fun viewPosition(
            u: Float,
            v: Float,
            viewDepth: Float,
        ): Vec3 =
            Vec3(
                (u * 2f - 1f) * tanHalfFovX * viewDepth,
                (1f - v * 2f) * tanHalfFovY * viewDepth,
                -viewDepth,
            )

        fun project(point: Vec3): Triple<Float, Float, Float> {
            val viewDepth = -point.z
            return Triple(
                0.5f + 0.5f * point.x / (tanHalfFovX * viewDepth),
                0.5f - 0.5f * point.y / (tanHalfFovY * viewDepth),
                viewDepth,
            )
        }

        fun depthAtUv(
            u: Float,
            v: Float,
        ): Float {
            val texelX = (u.coerceIn(0f, 0.999999f) * width).toInt()
            val texelY = (v.coerceIn(0f, 0.999999f) * height).toInt()
            return depth[texelY * width + texelX]
        }
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = y * width + x
                val pixelRoughness = roughness[index]
                if (pixelRoughness > settings.maxRoughness) continue
                val u = (x + 0.5f) / width
                val v = (y + 0.5f) / height
                val origin = viewPosition(u, v, depth[index])
                val normal = normals[index].normalized()
                val viewDir = origin.normalized()
                val reflectDir = viewDir - normal * (2f * viewDir.dot(normal))
                if (reflectDir.z > 0.99f) continue
                val start = origin + normal * 0.02f
                val endRaw = start + reflectDir * settings.maxDistance
                val end =
                    if (endRaw.z > -0.1f) {
                        val t =
                            ((-0.1f - start.z) / (endRaw.z - start.z)).coerceIn(0f, 1f)
                        start + reflectDir * (settings.maxDistance * t)
                    } else {
                        endRaw
                    }
                val startProjected = project(start)
                val endProjected = project(end)
                var previousDelta = Float.NaN
                var hitU = 0f
                var hitV = 0f
                var confidence = 0f
                var found = false
                for (step in 1..settings.maxSteps) {
                    if (found) break
                    val t = step.toFloat() / settings.maxSteps
                    val sampleU =
                        startProjected.first + (endProjected.first - startProjected.first) * t
                    val sampleV =
                        startProjected.second + (endProjected.second - startProjected.second) * t
                    if (sampleU !in 0f..1f || sampleV !in 0f..1f) continue
                    val invDepth =
                        1f / max(startProjected.third, 1e-4f) +
                            (
                                1f / max(endProjected.third, 1e-4f) -
                                    1f / max(startProjected.third, 1e-4f)
                            ) * t
                    val rayDepth = 1f / max(invDepth, 1e-6f)
                    val cellX =
                        (sampleU.coerceIn(0f, 0.999999f) * coarse.width).toInt()
                    val cellY =
                        (sampleV.coerceIn(0f, 0.999999f) * coarse.height).toInt()
                    val cellMin = pyramid[coarse.offset + cellY * coarse.width + cellX]
                    if (rayDepth < cellMin - settings.thickness) continue
                    val delta = rayDepth - depthAtUv(sampleU, sampleV)
                    val crossed =
                        previousDelta.isFinite() && previousDelta <= 0f && delta > 0f
                    previousDelta = delta
                    if (crossed && delta < settings.thickness + rayDepth * 0.02f) {
                        var lowT = (step - 1).toFloat() / settings.maxSteps
                        var highT = t
                        hitU = sampleU
                        hitV = sampleV
                        repeat(settings.binaryRefineSteps) {
                            val midT = (lowT + highT) * 0.5f
                            val midU =
                                startProjected.first +
                                    (endProjected.first - startProjected.first) * midT
                            val midV =
                                startProjected.second +
                                    (endProjected.second - startProjected.second) * midT
                            val midInvDepth =
                                1f / max(startProjected.third, 1e-4f) +
                                    (
                                        1f / max(endProjected.third, 1e-4f) -
                                            1f / max(startProjected.third, 1e-4f)
                                    ) * midT
                            val midRayDepth = 1f / max(midInvDepth, 1e-6f)
                            if (midRayDepth > depthAtUv(midU, midV)) {
                                highT = midT
                                hitU = midU
                                hitV = midV
                            } else {
                                lowT = midT
                            }
                        }
                        val distance = settings.maxDistance * highT
                        val edgeDistance = min(min(hitU, 1f - hitU), min(hitV, 1f - hitV))
                        val edgeFade =
                            if (settings.edgeFadeUv <= 0f) {
                                1f
                            } else {
                                (edgeDistance / settings.edgeFadeUv).coerceIn(0f, 1f)
                            }
                        val roughnessFade =
                            (1f - pixelRoughness / settings.maxRoughness).coerceIn(0f, 1f)
                        val distanceFade =
                            (1f - distance / settings.maxDistance).coerceIn(0f, 1f)
                        val facingFade = (1f - max(reflectDir.z, 0f)).coerceIn(0f, 1f)
                        confidence =
                            edgeFade * roughnessFade *
                            (0.35f + 0.65f * distanceFade) * facingFade
                        if (confidence >= settings.minStrength) found = true
                    }
                }
                if (!found) continue
                val hitX = (hitU.coerceIn(0f, 0.999999f) * width).toInt()
                val hitY = (hitV.coerceIn(0f, 0.999999f) * height).toInt()
                val hitAt = (hitY * width + hitX) * 4
                val cosTheta = max(normal.dot(origin.normalized() * -1f), 0f)
                val fresnel = f0 + (1f - f0) * (1f - cosTheta).pow(5)
                val scale = fresnel * confidence
                out[index * 4] = color[hitAt] * scale
                out[index * 4 + 1] = color[hitAt + 1] * scale
                out[index * 4 + 2] = color[hitAt + 2] * scale
                out[index * 4 + 3] = confidence
            }
        }
        return out
    }
}

// ---------------------------------------------------------------------
// Froxel volumetrics
// ---------------------------------------------------------------------

/**
 * Froxel volumetric kernels mirroring FroxelVolumetrics: inject
 * evaluates analytic density volumes and lights at froxel centres
 * (Henyey-Greenstein phase), integrate marches each tile column
 * front-to-back, composite applies scattering/transmittance by view
 * depth. Records are packed by [FroxelPacking] from the render-pbr
 * model types, so Studio-authored volumes feed GPU and CPU alike.
 */
public object FroxelPacking {
    /** vec4 fields per density volume record. */
    public const val VOLUME_FIELDS: Int = 5

    /** vec4 fields per volumetric light record. */
    public const val LIGHT_FIELDS: Int = 3

    public const val VOLUME_HEIGHT_FOG: Float = 0f
    public const val VOLUME_SPHERE: Float = 1f
    public const val VOLUME_BOX: Float = 2f
    public const val LIGHT_DIRECTIONAL: Float = 0f
    public const val LIGHT_POINT: Float = 1f

    /** Packs volumes as VOLUME_FIELDS vec4s each (std430). */
    public fun packVolumes(volumes: List<DensityVolume>): ByteArray {
        val buffer =
            ByteBuffer
                .allocate(volumes.size * VOLUME_FIELDS * 16)
                .order(ByteOrder.LITTLE_ENDIAN)
        for (volume in volumes) {
            when (volume) {
                is DensityVolume.HeightFog -> {
                    buffer.putFloat(VOLUME_HEIGHT_FOG)
                    buffer.putFloat(volume.baseDensity)
                    buffer.putFloat(volume.heightFalloff)
                    buffer.putFloat(volume.baseHeight)
                    putVec4(buffer, volume.albedo, 0f)
                    putVec4(buffer, volume.emission, 0f)
                    putVec4(buffer, Vec3.ZERO, 0f)
                    putVec4(buffer, Vec3.ZERO, 0f)
                }
                is DensityVolume.Sphere -> {
                    buffer.putFloat(VOLUME_SPHERE)
                    buffer.putFloat(volume.density)
                    buffer.putFloat(volume.radius)
                    buffer.putFloat(volume.softness)
                    putVec4(buffer, volume.albedo, 0f)
                    putVec4(buffer, volume.emission, 0f)
                    putVec4(buffer, volume.center, 0f)
                    putVec4(buffer, Vec3.ZERO, 0f)
                }
                is DensityVolume.Box -> {
                    buffer.putFloat(VOLUME_BOX)
                    buffer.putFloat(volume.density)
                    buffer.putFloat(volume.softness)
                    buffer.putFloat(0f)
                    putVec4(buffer, volume.albedo, 0f)
                    putVec4(buffer, volume.emission, 0f)
                    putVec4(buffer, volume.min, 0f)
                    putVec4(buffer, volume.max, 0f)
                }
            }
        }
        return buffer.array()
    }

    /** Packs lights as LIGHT_FIELDS vec4s each (std430). */
    public fun packLights(lights: List<VolumetricLight>): ByteArray {
        val buffer =
            ByteBuffer
                .allocate(lights.size * LIGHT_FIELDS * 16)
                .order(ByteOrder.LITTLE_ENDIAN)
        for (light in lights) {
            when (light) {
                is VolumetricLight.Directional -> {
                    buffer.putFloat(LIGHT_DIRECTIONAL)
                    buffer.putFloat(0f)
                    buffer.putFloat(0f)
                    buffer.putFloat(0f)
                    putVec4(buffer, light.directionToLight.normalized(), 0f)
                    putVec4(buffer, light.radiance, 0f)
                }
                is VolumetricLight.Point -> {
                    buffer.putFloat(LIGHT_POINT)
                    buffer.putFloat(light.range)
                    buffer.putFloat(0f)
                    buffer.putFloat(0f)
                    putVec4(buffer, light.position, 0f)
                    putVec4(buffer, light.radiance, 0f)
                }
            }
        }
        return buffer.array()
    }

    private fun putVec4(
        buffer: ByteBuffer,
        value: Vec3,
        w: Float,
    ) {
        buffer.putFloat(value.x)
        buffer.putFloat(value.y)
        buffer.putFloat(value.z)
        buffer.putFloat(w)
    }
}

/**
 * Inject kernel. Bindings: 0 volumes SSBO (read), 1 lights SSBO
 * (read), 2 froxel SSBO (write: scattering rgb, extinction).
 * Push: mat4 inverseViewProjection + (tilesX, tilesY, slices, near)
 * + (far, anisotropyG, volumeCount, lightCount) + cameraPosition.
 * One invocation per froxel.
 */
public object FroxelInjectShader {
    public const val VOLUMES_BINDING: Int = 0
    public const val LIGHTS_BINDING: Int = 1
    public const val FROXELS_BINDING: Int = 2
    public const val LOCAL_SIZE: Int = 64
    public const val PUSH_CONSTANT_BYTES: Int = 112

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            VOLUMES_BINDING to DescriptorKind.STORAGE_BUFFER,
            LIGHTS_BINDING to DescriptorKind.STORAGE_BUFFER,
            FROXELS_BINDING to DescriptorKind.STORAGE_BUFFER,
        )

    @Suppress("LongParameterList")
    public fun packPushConstants(
        config: FroxelGridConfig,
        anisotropyG: Float,
        volumeCount: Int,
        lightCount: Int,
        cameraPosition: Vec3,
        inverseViewProjection: Mat4,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (value in VertexPacking.matrixColumnMajor(inverseViewProjection)) {
            buffer.putFloat(value)
        }
        buffer.putFloat(config.tilesX.toFloat())
        buffer.putFloat(config.tilesY.toFloat())
        buffer.putFloat(config.depthSlices.toFloat())
        buffer.putFloat(config.near)
        buffer.putFloat(config.far)
        buffer.putFloat(anisotropyG)
        buffer.putFloat(volumeCount.toFloat())
        buffer.putFloat(lightCount.toFloat())
        buffer.putFloat(cameraPosition.x)
        buffer.putFloat(cameraPosition.y)
        buffer.putFloat(cameraPosition.z)
        buffer.putFloat(0f)
        return buffer.array()
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    public fun inject(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder = ComputeShaderBuilder(apiVersion, localSizeX = LOCAL_SIZE)
        val volumes =
            builder.bufferStructVec4(
                VOLUMES_BINDING,
                "densityVolumes",
                FroxelPacking.VOLUME_FIELDS,
                ComputeAccess.READ_ONLY,
            )
        val lights =
            builder.bufferStructVec4(
                LIGHTS_BINDING,
                "volumetricLights",
                FroxelPacking.LIGHT_FIELDS,
                ComputeAccess.READ_ONLY,
            )
        val froxels =
            builder.bufferVec4(FROXELS_BINDING, "froxels", ComputeAccess.WRITE_ONLY)
        builder.pushConstants(vec4Count = 3, withMatrix = true)
        val extinctionVar = builder.localVar(builder.floatType)
        val weightedAlbedoVar = builder.localVar(builder.vec3Type)
        val emissionVar = builder.localVar(builder.vec3Type)
        val incidentVar = builder.localVar(builder.vec3Type)
        val volumeVar = builder.localVar(builder.uintType)
        val lightVar = builder.localVar(builder.uintType)
        builder.beginBody()
        val froxelIndex = builder.globalIdComponent(0)
        val grid = builder.pushVec4(0)
        val params = builder.pushVec4(1)
        val camera = builder.pushVec4(2)
        val tilesX = builder.floatToUint(builder.extract(grid, 0))
        val tilesY = builder.floatToUint(builder.extract(grid, 1))
        val slices = builder.floatToUint(builder.extract(grid, 2))
        val near = builder.extract(grid, 3)
        val far = builder.extract(params, 0)
        val anisotropyG = builder.extract(params, 1)
        val volumeCount = builder.floatToUint(builder.extract(params, 2))
        val lightCount = builder.floatToUint(builder.extract(params, 3))
        val froxelCount = builder.uMul(builder.uMul(tilesX, tilesY), slices)
        builder.ifThen(builder.uLess(froxelIndex, froxelCount)) {
            val tileX = builder.uMod(froxelIndex, tilesX)
            val rest = builder.uDiv(froxelIndex, tilesX)
            val tileY = builder.uMod(rest, tilesY)
            val slice = builder.uDiv(rest, tilesY)
            val ratio = builder.fDiv(far, near)
            val slicesFloat = builder.uintToFloat(slices)
            val depthNear =
                builder.fMul(
                    near,
                    builder.pow(ratio, builder.fDiv(builder.uintToFloat(slice), slicesFloat)),
                )
            val depthFar =
                builder.fMul(
                    near,
                    builder.pow(
                        ratio,
                        builder.fDiv(
                            builder.uintToFloat(builder.uAdd(slice, builder.constUint(1))),
                            slicesFloat,
                        ),
                    ),
                )
            val centerDepth = builder.sqrt(builder.fMul(depthNear, depthFar))
            val u =
                builder.fDiv(
                    builder.fAdd(builder.uintToFloat(tileX), builder.constFloat(0.5f)),
                    builder.uintToFloat(tilesX),
                )
            val v =
                builder.fDiv(
                    builder.fAdd(builder.uintToFloat(tileY), builder.constFloat(0.5f)),
                    builder.uintToFloat(tilesY),
                )
            val ndcZ =
                builder.fSub(
                    builder.fDiv(
                        builder.fAdd(far, near),
                        builder.fSub(far, near),
                    ),
                    builder.fDiv(
                        builder.fMul(
                            builder.fMul(builder.constFloat(2f), far),
                            near,
                        ),
                        builder.fMul(builder.fSub(far, near), centerDepth),
                    ),
                )
            val ndc =
                builder.vec4Of(
                    builder.fSub(builder.fMul(u, builder.constFloat(2f)), builder.constFloat(1f)),
                    builder.fSub(builder.constFloat(1f), builder.fMul(v, builder.constFloat(2f))),
                    ndcZ,
                    builder.constFloat(1f),
                )
            val world4 =
                builder.fn.matrixTimesVector(builder.vec4Type, builder.pushMatrix(), ndc)
            val invW =
                builder.fDiv(
                    builder.constFloat(1f),
                    builder.selectFloat(
                        builder.fGreater(
                            builder.ext(GlslStd450Ops.F_ABS, builder.extract(world4, 3)),
                            builder.constFloat(0.000001f),
                        ),
                        builder.extract(world4, 3),
                        builder.constFloat(1f),
                    ),
                )
            val center = builder.vScale(builder.vec3Type, builder.xyz(world4), invW)
            builder.fn.store(extinctionVar, builder.constFloat(0f))
            builder.fn.store(weightedAlbedoVar, builder.constVec3(0f, 0f, 0f))
            builder.fn.store(emissionVar, builder.constVec3(0f, 0f, 0f))
            builder.forLoopUint(volumeVar, builder.constUint(0), volumeCount) { volumeIndex ->
                val header = builder.loadField(volumes, volumeIndex, 0)
                val type = builder.extract(header, 0)
                val densityScale = builder.extract(header, 1)
                val paramA = builder.extract(header, 2)
                val paramB = builder.extract(header, 3)
                val albedo = builder.xyz(builder.loadField(volumes, volumeIndex, 1))
                val emission = builder.xyz(builder.loadField(volumes, volumeIndex, 2))
                val centerOrMin = builder.xyz(builder.loadField(volumes, volumeIndex, 3))
                val boxMax = builder.xyz(builder.loadField(volumes, volumeIndex, 4))
                // Height fog density.
                val heightDensity =
                    builder.fMul(
                        densityScale,
                        builder.exp(
                            builder.fMul(
                                builder.fNeg(paramA),
                                builder.fMax(
                                    builder.fSub(builder.extract(center, 1), paramB),
                                    builder.constFloat(0f),
                                ),
                            ),
                        ),
                    )
                // Sphere density with smooth edge.
                val sphereDistance =
                    builder.length3(builder.vSub(builder.vec3Type, center, centerOrMin))
                val sphereInner =
                    builder.fMul(paramA, builder.fSub(builder.constFloat(1f), paramB))
                val sphereT =
                    builder.fClamp(
                        builder.fDiv(
                            builder.fSub(sphereDistance, sphereInner),
                            builder.fMax(
                                builder.fSub(paramA, sphereInner),
                                builder.constFloat(0.00001f),
                            ),
                        ),
                        builder.constFloat(0f),
                        builder.constFloat(1f),
                    )
                val sphereSmooth =
                    builder.fSub(
                        builder.constFloat(1f),
                        builder.fMul(
                            builder.fMul(sphereT, sphereT),
                            builder.fSub(
                                builder.constFloat(3f),
                                builder.fMul(builder.constFloat(2f), sphereT),
                            ),
                        ),
                    )
                val sphereDensity =
                    builder.selectFloat(
                        builder.fGreaterEq(sphereDistance, paramA),
                        builder.constFloat(0f),
                        builder.selectFloat(
                            builder.fLessEq(sphereDistance, sphereInner),
                            densityScale,
                            builder.fMul(densityScale, sphereSmooth),
                        ),
                    )

                // Box density with soft edges.
                fun axisFade(
                    value: Int,
                    low: Int,
                    high: Int,
                ): Int {
                    val fadeIn =
                        builder.fClamp(
                            builder.fDiv(
                                builder.fSub(value, builder.fSub(low, paramA)),
                                builder.fMax(paramA, builder.constFloat(0.00001f)),
                            ),
                            builder.constFloat(0f),
                            builder.constFloat(1f),
                        )
                    val fadeOut =
                        builder.fClamp(
                            builder.fDiv(
                                builder.fSub(builder.fAdd(high, paramA), value),
                                builder.fMax(paramA, builder.constFloat(0.00001f)),
                            ),
                            builder.constFloat(0f),
                            builder.constFloat(1f),
                        )
                    return builder.selectFloat(
                        builder.fLessEq(paramA, builder.constFloat(0f)),
                        builder.selectFloat(
                            builder.and(
                                builder.fGreaterEq(value, low),
                                builder.fLessEq(value, high),
                            ),
                            builder.constFloat(1f),
                            builder.constFloat(0f),
                        ),
                        builder.fMin(fadeIn, fadeOut),
                    )
                }
                val boxDensity =
                    builder.fMul(
                        densityScale,
                        builder.fMul(
                            builder.fMul(
                                axisFade(
                                    builder.extract(center, 0),
                                    builder.extract(centerOrMin, 0),
                                    builder.extract(boxMax, 0),
                                ),
                                axisFade(
                                    builder.extract(center, 1),
                                    builder.extract(centerOrMin, 1),
                                    builder.extract(boxMax, 1),
                                ),
                            ),
                            axisFade(
                                builder.extract(center, 2),
                                builder.extract(centerOrMin, 2),
                                builder.extract(boxMax, 2),
                            ),
                        ),
                    )
                val density =
                    builder.selectFloat(
                        builder.fLess(type, builder.constFloat(0.5f)),
                        heightDensity,
                        builder.selectFloat(
                            builder.fLess(type, builder.constFloat(1.5f)),
                            sphereDensity,
                            boxDensity,
                        ),
                    )
                builder.ifThen(builder.fGreater(density, builder.constFloat(0f))) {
                    builder.fn.store(
                        extinctionVar,
                        builder.fAdd(builder.fn.load(builder.floatType, extinctionVar), density),
                    )
                    builder.fn.store(
                        weightedAlbedoVar,
                        builder.vAdd(
                            builder.vec3Type,
                            builder.fn.load(builder.vec3Type, weightedAlbedoVar),
                            builder.vScale(builder.vec3Type, albedo, density),
                        ),
                    )
                    builder.fn.store(
                        emissionVar,
                        builder.vAdd(
                            builder.vec3Type,
                            builder.fn.load(builder.vec3Type, emissionVar),
                            builder.vScale(builder.vec3Type, emission, density),
                        ),
                    )
                }
            }
            val extinction = builder.fn.load(builder.floatType, extinctionVar)
            builder.fn.store(incidentVar, builder.fn.load(builder.vec3Type, emissionVar))
            builder.ifThen(builder.fGreater(extinction, builder.constFloat(0f))) {
                val viewDir =
                    builder.normalize3(
                        builder.vSub(builder.vec3Type, center, builder.xyz(camera)),
                    )
                builder.forLoopUint(lightVar, builder.constUint(0), lightCount) { lightIndex ->
                    val header = builder.loadField(lights, lightIndex, 0)
                    val type = builder.extract(header, 0)
                    val range = builder.extract(header, 1)
                    val directionOrPosition =
                        builder.xyz(builder.loadField(lights, lightIndex, 1))
                    val radiance = builder.xyz(builder.loadField(lights, lightIndex, 2))
                    val delta = builder.vSub(builder.vec3Type, directionOrPosition, center)
                    val distance =
                        builder.fMax(builder.length3(delta), builder.constFloat(0.01f))
                    val pointDirection =
                        builder.vScale(
                            builder.vec3Type,
                            delta,
                            builder.fDiv(builder.constFloat(1f), distance),
                        )
                    val windowRatio =
                        builder.fClamp(
                            builder.fDiv(
                                distance,
                                builder.fMax(range, builder.constFloat(0.0001f)),
                            ),
                            builder.constFloat(0f),
                            builder.constFloat(1f),
                        )
                    val window =
                        builder.fSub(
                            builder.constFloat(1f),
                            builder.pow(windowRatio, builder.constFloat(4f)),
                        )
                    val pointAttenuation =
                        builder.fMul(
                            builder.fDiv(
                                builder.constFloat(1f),
                                builder.fMul(distance, distance),
                            ),
                            builder.selectFloat(
                                builder.fGreater(range, builder.constFloat(0f)),
                                builder.fMul(window, window),
                                builder.constFloat(1f),
                            ),
                        )
                    val isPoint = builder.fGreater(type, builder.constFloat(0.5f))
                    val directionToLight =
                        builder.selectVec(
                            builder.vec3Type,
                            isPoint,
                            pointDirection,
                            builder.normalize3(directionOrPosition),
                        )
                    val effectiveRadiance =
                        builder.vScale(
                            builder.vec3Type,
                            radiance,
                            builder.selectFloat(
                                isPoint,
                                pointAttenuation,
                                builder.constFloat(1f),
                            ),
                        )
                    val cosTheta = builder.dot3(viewDir, directionToLight)
                    val g2 = builder.fMul(anisotropyG, anisotropyG)
                    val phaseDenominator =
                        builder.pow(
                            builder.fMax(
                                builder.fSub(
                                    builder.fAdd(builder.constFloat(1f), g2),
                                    builder.fMul(
                                        builder.fMul(builder.constFloat(2f), anisotropyG),
                                        cosTheta,
                                    ),
                                ),
                                builder.constFloat(0.000001f),
                            ),
                            builder.constFloat(1.5f),
                        )
                    val phase =
                        builder.fDiv(
                            builder.fSub(builder.constFloat(1f), g2),
                            builder.fMul(
                                builder.fMul(
                                    builder.constFloat(4f),
                                    builder.constFloat(Math.PI.toFloat()),
                                ),
                                phaseDenominator,
                            ),
                        )
                    builder.fn.store(
                        incidentVar,
                        builder.vAdd(
                            builder.vec3Type,
                            builder.fn.load(builder.vec3Type, incidentVar),
                            builder.vScale(builder.vec3Type, effectiveRadiance, phase),
                        ),
                    )
                }
            }
            val albedo =
                builder.vScale(
                    builder.vec3Type,
                    builder.fn.load(builder.vec3Type, weightedAlbedoVar),
                    builder.fDiv(
                        builder.constFloat(1f),
                        builder.fMax(extinction, builder.constFloat(0.000001f)),
                    ),
                )
            val incident = builder.fn.load(builder.vec3Type, incidentVar)
            val scattering =
                builder.vScale(
                    builder.vec3Type,
                    builder.vMul(builder.vec3Type, albedo, incident),
                    extinction,
                )
            val result =
                builder.selectVec(
                    builder.vec4Type,
                    builder.fGreater(extinction, builder.constFloat(0f)),
                    builder.vec4Of(
                        builder.extract(scattering, 0),
                        builder.extract(scattering, 1),
                        builder.extract(scattering, 2),
                        extinction,
                    ),
                    builder.constVec4(0f, 0f, 0f, 0f),
                )
            builder.storeElement(froxels, froxelIndex, result)
        }
        return builder.finish()
    }
}

/**
 * Integrate kernel: one invocation per tile column marches slices
 * front-to-back. Bindings: 0 froxels (read), 1 integrated (write:
 * accumulated scattering rgb, transmittance). Push:
 * (tilesX, tilesY, slices, near), (far, 0, 0, 0).
 */
public object FroxelIntegrateShader {
    public const val FROXELS_BINDING: Int = 0
    public const val INTEGRATED_BINDING: Int = 1
    public const val LOCAL_SIZE: Int = 64
    public const val PUSH_CONSTANT_BYTES: Int = 32

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            FROXELS_BINDING to DescriptorKind.STORAGE_BUFFER,
            INTEGRATED_BINDING to DescriptorKind.STORAGE_BUFFER,
        )

    public fun packPushConstants(config: FroxelGridConfig): ByteArray {
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(config.tilesX.toFloat())
        buffer.putFloat(config.tilesY.toFloat())
        buffer.putFloat(config.depthSlices.toFloat())
        buffer.putFloat(config.near)
        buffer.putFloat(config.far)
        buffer.putFloat(0f)
        buffer.putFloat(0f)
        buffer.putFloat(0f)
        return buffer.array()
    }

    public fun integrate(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder = ComputeShaderBuilder(apiVersion, localSizeX = LOCAL_SIZE)
        val froxels = builder.bufferVec4(FROXELS_BINDING, "froxels", ComputeAccess.READ_ONLY)
        val integrated =
            builder.bufferVec4(INTEGRATED_BINDING, "froxelIntegrated", ComputeAccess.WRITE_ONLY)
        builder.pushConstants(vec4Count = 2)
        val transmittanceVar = builder.localVar(builder.floatType)
        val scatteringVar = builder.localVar(builder.vec3Type)
        val sliceVar = builder.localVar(builder.uintType)
        builder.beginBody()
        val column = builder.globalIdComponent(0)
        val grid = builder.pushVec4(0)
        val params = builder.pushVec4(1)
        val tilesX = builder.floatToUint(builder.extract(grid, 0))
        val tilesY = builder.floatToUint(builder.extract(grid, 1))
        val slices = builder.floatToUint(builder.extract(grid, 2))
        val near = builder.extract(grid, 3)
        val far = builder.extract(params, 0)
        builder.ifThen(builder.uLess(column, builder.uMul(tilesX, tilesY))) {
            val tileX = builder.uMod(column, tilesX)
            val tileY = builder.uDiv(column, tilesX)
            val ratio = builder.fDiv(far, near)
            val slicesFloat = builder.uintToFloat(slices)
            builder.fn.store(transmittanceVar, builder.constFloat(1f))
            builder.fn.store(scatteringVar, builder.constVec3(0f, 0f, 0f))
            builder.forLoopUint(sliceVar, builder.constUint(0), slices) { slice ->
                val depthNear =
                    builder.fMul(
                        near,
                        builder.pow(ratio, builder.fDiv(builder.uintToFloat(slice), slicesFloat)),
                    )
                val depthFar =
                    builder.fMul(
                        near,
                        builder.pow(
                            ratio,
                            builder.fDiv(
                                builder.uintToFloat(builder.uAdd(slice, builder.constUint(1))),
                                slicesFloat,
                            ),
                        ),
                    )
                val thickness = builder.fSub(depthFar, depthNear)
                val index =
                    builder.uAdd(
                        builder.uMul(builder.uMul(slice, tilesY), tilesX),
                        builder.uAdd(builder.uMul(tileY, tilesX), tileX),
                    )
                val froxel = builder.loadElement(froxels, index)
                val extinction = builder.extract(froxel, 3)
                val sliceTransmittance =
                    builder.exp(
                        builder.fMul(
                            builder.fNeg(builder.fMax(extinction, builder.constFloat(0f))),
                            thickness,
                        ),
                    )
                val sliceScattering =
                    builder.vScale(
                        builder.vec3Type,
                        builder.xyz(froxel),
                        builder.fDiv(
                            builder.fSub(builder.constFloat(1f), sliceTransmittance),
                            builder.fMax(extinction, builder.constFloat(0.00001f)),
                        ),
                    )
                val runningTransmittance = builder.fn.load(builder.floatType, transmittanceVar)
                val runningScattering =
                    builder.vAdd(
                        builder.vec3Type,
                        builder.fn.load(builder.vec3Type, scatteringVar),
                        builder.vScale(builder.vec3Type, sliceScattering, runningTransmittance),
                    )
                val newTransmittance = builder.fMul(runningTransmittance, sliceTransmittance)
                builder.fn.store(scatteringVar, runningScattering)
                builder.fn.store(transmittanceVar, newTransmittance)
                builder.storeElement(
                    integrated,
                    index,
                    builder.vec4Of(
                        builder.extract(runningScattering, 0),
                        builder.extract(runningScattering, 1),
                        builder.extract(runningScattering, 2),
                        newTransmittance,
                    ),
                )
            }
        }
        return builder.finish()
    }
}

/**
 * Composite kernel: colour * transmittance + in-scattering, sampled
 * from the integrated froxel grid by view depth. Bindings:
 * 0 HDR colour (read), 1 view depth SSBO (read), 2 integrated
 * froxels (read), 3 output (write). Push: (width, height, tilesX,
 * tilesY), (slices, near, far, intensity).
 */
public object FroxelCompositeShader {
    public const val COLOR_BINDING: Int = 0
    public const val DEPTH_BINDING: Int = 1
    public const val INTEGRATED_BINDING: Int = 2
    public const val OUTPUT_BINDING: Int = 3
    public const val PUSH_CONSTANT_BYTES: Int = 32

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            COLOR_BINDING to DescriptorKind.STORAGE_TEXTURE,
            DEPTH_BINDING to DescriptorKind.STORAGE_BUFFER,
            INTEGRATED_BINDING to DescriptorKind.STORAGE_BUFFER,
            OUTPUT_BINDING to DescriptorKind.STORAGE_TEXTURE,
        )

    @Suppress("LongParameterList")
    public fun packPushConstants(
        width: Int,
        height: Int,
        config: FroxelGridConfig,
        intensity: Float = 1f,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(width.toFloat())
        buffer.putFloat(height.toFloat())
        buffer.putFloat(config.tilesX.toFloat())
        buffer.putFloat(config.tilesY.toFloat())
        buffer.putFloat(config.depthSlices.toFloat())
        buffer.putFloat(config.near)
        buffer.putFloat(config.far)
        buffer.putFloat(intensity)
        return buffer.array()
    }

    public fun composite(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder =
            ComputeShaderBuilder(apiVersion, PostKernelShape.LOCAL_X, PostKernelShape.LOCAL_Y)
        val color =
            builder.storageImage(COLOR_BINDING, "froxelColor", access = ComputeAccess.READ_ONLY)
        val depthBuffer = builder.bufferFloat(DEPTH_BINDING, "froxelDepth", ComputeAccess.READ_ONLY)
        val integrated =
            builder.bufferVec4(INTEGRATED_BINDING, "froxelIntegrated", ComputeAccess.READ_ONLY)
        val output =
            builder.storageImage(OUTPUT_BINDING, "froxelOutput", access = ComputeAccess.WRITE_ONLY)
        builder.pushConstants(vec4Count = 2)
        builder.beginBody()
        val x = builder.globalIdComponent(0)
        val y = builder.globalIdComponent(1)
        val extent = builder.pushVec4(0)
        val params = builder.pushVec4(1)
        val width = builder.floatToUint(builder.extract(extent, 0))
        val height = builder.floatToUint(builder.extract(extent, 1))
        val tilesX = builder.floatToUint(builder.extract(extent, 2))
        val tilesY = builder.floatToUint(builder.extract(extent, 3))
        val slices = builder.floatToUint(builder.extract(params, 0))
        val near = builder.extract(params, 1)
        val far = builder.extract(params, 2)
        val intensity = builder.extract(params, 3)
        builder.ifThen(builder.and(builder.uLess(x, width), builder.uLess(y, height))) {
            val coord = builder.imageCoordinate(x, y)
            val colorTexel = builder.imageRead(color, coord)
            val depth =
                builder.loadElement(depthBuffer, builder.uAdd(builder.uMul(y, width), x))
            val tileX =
                builder.uDiv(builder.uMul(x, tilesX), width)
            val tileY =
                builder.uDiv(builder.uMul(y, tilesY), height)
            val sliceFloat =
                builder.fClamp(
                    builder.fMul(
                        builder.fDiv(
                            builder.log(
                                builder.fDiv(
                                    builder.fMax(depth, near),
                                    near,
                                ),
                            ),
                            builder.log(builder.fDiv(far, near)),
                        ),
                        builder.uintToFloat(slices),
                    ),
                    builder.constFloat(0f),
                    builder.fSub(builder.uintToFloat(slices), builder.constFloat(1f)),
                )
            val slice = builder.floatToUint(builder.floor(sliceFloat))
            val index =
                builder.uAdd(
                    builder.uMul(builder.uMul(slice, tilesY), tilesX),
                    builder.uAdd(builder.uMul(tileY, tilesX), tileX),
                )
            val froxel = builder.loadElement(integrated, index)
            val result =
                builder.vAdd(
                    builder.vec3Type,
                    builder.vScale(
                        builder.vec3Type,
                        builder.xyz(colorTexel),
                        builder.extract(froxel, 3),
                    ),
                    builder.vScale(builder.vec3Type, builder.xyz(froxel), intensity),
                )
            builder.imageWrite(
                output,
                coord,
                builder.vec4Of(
                    builder.extract(result, 0),
                    builder.extract(result, 1),
                    builder.extract(result, 2),
                    builder.extract(colorTexel, 3),
                ),
            )
        }
        return builder.finish()
    }
}

/** CPU mirrors for the froxel kernels (inject via render-pbr model). */
public object FroxelReference {
    /** Slice index for [depth], mirroring the composite kernel. */
    public fun sliceForDepth(
        config: FroxelGridConfig,
        depth: Float,
    ): Int {
        if (depth <= config.near) return 0
        if (depth >= config.far) return config.depthSlices - 1
        val fraction = ln(depth / config.near) / ln(config.far / config.near)
        return floor(fraction * config.depthSlices)
            .toInt()
            .coerceIn(0, config.depthSlices - 1)
    }

    /** Composite one pixel: colour * T + scattering * intensity. */
    public fun compositePixel(
        color: Vec3,
        scattering: Vec3,
        transmittance: Float,
        intensity: Float = 1f,
    ): Vec3 = color * transmittance + scattering * intensity

    /** Henyey-Greenstein phase, same formula as the inject kernel. */
    public fun phase(
        cosTheta: Float,
        anisotropyG: Float,
    ): Float = PhaseFunction.henyeyGreenstein(cosTheta, anisotropyG)
}

// ---------------------------------------------------------------------
// Projected decals
// ---------------------------------------------------------------------

/**
 * Decal record packing: 7 vec4 fields per decal, in DecalStack
 * blend order (priority, then id). The kernel blends albedo and
 * emissive into the lit HDR colour — the forward-renderer form of
 * the render-pbr DecalStack material evaluation, whose weight math
 * (box edge fade x angle fade x opacity) is mirrored exactly.
 */
public object DecalPacking {
    public const val DECAL_FIELDS: Int = 7

    public fun packDecals(stack: DecalStack): ByteArray = packDecals(stack.decals)

    public fun packDecals(decals: List<ProjectedDecal>): ByteArray {
        val sorted = decals.sortedWith(compareBy({ it.priority }, { it.id }))
        val buffer =
            ByteBuffer
                .allocate(sorted.size * DECAL_FIELDS * 16)
                .order(ByteOrder.LITTLE_ENDIAN)
        for (decal in sorted) {
            putVec4(buffer, decal.center, decal.material.opacity)
            putVec4(buffer, decal.right.normalized(), decal.angleFadeCos)
            putVec4(buffer, decal.up.normalized(), decal.edgeFade)
            putVec4(buffer, decal.forward.normalized(), decal.priority.toFloat())
            putVec4(buffer, decal.halfExtents, decal.material.roughness)
            buffer.putFloat(decal.material.albedo.r)
            buffer.putFloat(decal.material.albedo.g)
            buffer.putFloat(decal.material.albedo.b)
            buffer.putFloat(decal.material.metallic)
            putVec4(buffer, decal.material.emissive, decal.material.normalStrength)
        }
        return buffer.array()
    }

    private fun putVec4(
        buffer: ByteBuffer,
        value: Vec3,
        w: Float,
    ) {
        buffer.putFloat(value.x)
        buffer.putFloat(value.y)
        buffer.putFloat(value.z)
        buffer.putFloat(w)
    }
}

/**
 * Decal apply kernel. World position is reconstructed from view
 * depth through the inverse view-projection; the surface normal
 * comes from depth derivatives (cross of neighbour reconstructions),
 * so the pass works on the forward presenter's targets without a
 * G-buffer. Bindings: 0 HDR colour (read), 1 view depth SSBO
 * (read), 2 decal records SSBO (read), 3 output (write).
 * Push: mat4 inverseViewProjection + (width, height, decalCount,
 * near) + (far, 0, 0, 0). The inverse must map GL-style NDC
 * (x right, y up, z in [-1, 1]) to world.
 */
public object DecalShader {
    public const val COLOR_BINDING: Int = 0
    public const val DEPTH_BINDING: Int = 1
    public const val DECALS_BINDING: Int = 2
    public const val OUTPUT_BINDING: Int = 3
    public const val PUSH_CONSTANT_BYTES: Int = 96

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            COLOR_BINDING to DescriptorKind.STORAGE_TEXTURE,
            DEPTH_BINDING to DescriptorKind.STORAGE_BUFFER,
            DECALS_BINDING to DescriptorKind.STORAGE_BUFFER,
            OUTPUT_BINDING to DescriptorKind.STORAGE_TEXTURE,
        )

    @Suppress("LongParameterList")
    public fun packPushConstants(
        width: Int,
        height: Int,
        decalCount: Int,
        near: Float,
        far: Float,
        inverseViewProjection: Mat4,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (value in VertexPacking.matrixColumnMajor(inverseViewProjection)) {
            buffer.putFloat(value)
        }
        buffer.putFloat(width.toFloat())
        buffer.putFloat(height.toFloat())
        buffer.putFloat(decalCount.toFloat())
        buffer.putFloat(near)
        buffer.putFloat(far)
        buffer.putFloat(0f)
        buffer.putFloat(0f)
        buffer.putFloat(0f)
        return buffer.array()
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    public fun apply(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder =
            ComputeShaderBuilder(apiVersion, PostKernelShape.LOCAL_X, PostKernelShape.LOCAL_Y)
        val color =
            builder.storageImage(COLOR_BINDING, "decalColor", access = ComputeAccess.READ_ONLY)
        val depthBuffer = builder.bufferFloat(DEPTH_BINDING, "decalDepth", ComputeAccess.READ_ONLY)
        val decals =
            builder.bufferStructVec4(
                DECALS_BINDING,
                "decals",
                DecalPacking.DECAL_FIELDS,
                ComputeAccess.READ_ONLY,
            )
        val output =
            builder.storageImage(OUTPUT_BINDING, "decalOutput", access = ComputeAccess.WRITE_ONLY)
        builder.pushConstants(vec4Count = 2, withMatrix = true)
        val colorVar = builder.localVar(builder.vec3Type)
        val decalVar = builder.localVar(builder.uintType)
        builder.beginBody()
        val x = builder.globalIdComponent(0)
        val y = builder.globalIdComponent(1)
        val extent = builder.pushVec4(0)
        val params = builder.pushVec4(1)
        val width = builder.floatToUint(builder.extract(extent, 0))
        val height = builder.floatToUint(builder.extract(extent, 1))
        val decalCount = builder.floatToUint(builder.extract(extent, 2))
        val near = builder.extract(extent, 3)
        val far = builder.extract(params, 0)
        builder.ifThen(builder.and(builder.uLess(x, width), builder.uLess(y, height))) {
            val coord = builder.imageCoordinate(x, y)
            val colorTexel = builder.imageRead(color, coord)
            builder.fn.store(colorVar, builder.xyz(colorTexel))
            val widthFloat = builder.uintToFloat(width)
            val heightFloat = builder.uintToFloat(height)
            val inverseViewProjection = builder.pushMatrix()

            fun worldAt(
                sampleX: Int,
                sampleY: Int,
            ): Int {
                val clampedX =
                    builder.selectUint(
                        builder.uLess(sampleX, width),
                        sampleX,
                        builder.uSub(width, builder.constUint(1)),
                    )
                val clampedY =
                    builder.selectUint(
                        builder.uLess(sampleY, height),
                        sampleY,
                        builder.uSub(height, builder.constUint(1)),
                    )
                val depth =
                    builder.loadElement(
                        depthBuffer,
                        builder.uAdd(builder.uMul(clampedY, width), clampedX),
                    )
                val u =
                    builder.fDiv(
                        builder.fAdd(builder.uintToFloat(clampedX), builder.constFloat(0.5f)),
                        widthFloat,
                    )
                val v =
                    builder.fDiv(
                        builder.fAdd(builder.uintToFloat(clampedY), builder.constFloat(0.5f)),
                        heightFloat,
                    )
                val ndcZ =
                    builder.fSub(
                        builder.fDiv(builder.fAdd(far, near), builder.fSub(far, near)),
                        builder.fDiv(
                            builder.fMul(builder.fMul(builder.constFloat(2f), far), near),
                            builder.fMul(
                                builder.fSub(far, near),
                                builder.fMax(depth, builder.constFloat(0.0001f)),
                            ),
                        ),
                    )
                val ndc =
                    builder.vec4Of(
                        builder.fSub(builder.fMul(u, builder.constFloat(2f)), builder.constFloat(1f)),
                        builder.fSub(
                            builder.constFloat(1f),
                            builder.fMul(v, builder.constFloat(2f)),
                        ),
                        ndcZ,
                        builder.constFloat(1f),
                    )
                val world4 =
                    builder.fn.matrixTimesVector(
                        builder.vec4Type,
                        inverseViewProjection,
                        ndc,
                    )
                val invW =
                    builder.fDiv(
                        builder.constFloat(1f),
                        builder.selectFloat(
                            builder.fGreater(
                                builder.ext(GlslStd450Ops.F_ABS, builder.extract(world4, 3)),
                                builder.constFloat(0.000001f),
                            ),
                            builder.extract(world4, 3),
                            builder.constFloat(1f),
                        ),
                    )
                return builder.vScale(builder.vec3Type, builder.xyz(world4), invW)
            }
            val world = worldAt(x, y)
            val worldRight = worldAt(builder.uAdd(x, builder.constUint(1)), y)
            val worldDown = worldAt(x, builder.uAdd(y, builder.constUint(1)))
            val tangentX = builder.vSub(builder.vec3Type, worldRight, world)
            val tangentY = builder.vSub(builder.vec3Type, worldDown, world)
            val normalRaw =
                builder.extVec(builder.vec3Type, GlslStd450Ops.CROSS, tangentY, tangentX)
            val normal = builder.normalize3(normalRaw)
            builder.forLoopUint(decalVar, builder.constUint(0), decalCount) { decalIndex ->
                val centerOpacity = builder.loadField(decals, decalIndex, 0)
                val rightFade = builder.loadField(decals, decalIndex, 1)
                val upFade = builder.loadField(decals, decalIndex, 2)
                val forwardField = builder.loadField(decals, decalIndex, 3)
                val halfExtents = builder.loadField(decals, decalIndex, 4)
                val albedoField = builder.loadField(decals, decalIndex, 5)
                val emissiveField = builder.loadField(decals, decalIndex, 6)
                val delta = builder.vSub(builder.vec3Type, world, builder.xyz(centerOpacity))
                val localX =
                    builder.fDiv(
                        builder.dot3(delta, builder.xyz(rightFade)),
                        builder.extract(halfExtents, 0),
                    )
                val localY =
                    builder.fDiv(
                        builder.dot3(delta, builder.xyz(upFade)),
                        builder.extract(halfExtents, 1),
                    )
                val localZ =
                    builder.fDiv(
                        builder.dot3(delta, builder.xyz(forwardField)),
                        builder.extract(halfExtents, 2),
                    )
                val inside =
                    builder.and(
                        builder.and(
                            builder.fLessEq(
                                builder.ext(GlslStd450Ops.F_ABS, localX),
                                builder.constFloat(1f),
                            ),
                            builder.fLessEq(
                                builder.ext(GlslStd450Ops.F_ABS, localY),
                                builder.constFloat(1f),
                            ),
                        ),
                        builder.fLessEq(
                            builder.ext(GlslStd450Ops.F_ABS, localZ),
                            builder.constFloat(1f),
                        ),
                    )
                builder.ifThen(inside) {
                    val edgeFade = builder.extract(upFade, 3)

                    fun edge(component: Int): Int {
                        val distance =
                            builder.fSub(
                                builder.constFloat(1f),
                                builder.ext(GlslStd450Ops.F_ABS, component),
                            )
                        return builder.selectFloat(
                            builder.fLessEq(edgeFade, builder.constFloat(0f)),
                            builder.constFloat(1f),
                            builder.fClamp(
                                builder.fDiv(distance, edgeFade),
                                builder.constFloat(0f),
                                builder.constFloat(1f),
                            ),
                        )
                    }
                    val edgeWeight =
                        builder.fMul(
                            builder.fMul(edge(localX), edge(localY)),
                            edge(localZ),
                        )
                    val angleFadeCos = builder.extract(rightFade, 3)
                    val facing =
                        builder.dot3(
                            normal,
                            builder.vScale(
                                builder.vec3Type,
                                builder.xyz(forwardField),
                                builder.constFloat(-1f),
                            ),
                        )
                    val angleWeight =
                        builder.fClamp(
                            builder.fDiv(
                                builder.fSub(facing, angleFadeCos),
                                builder.fMax(
                                    builder.fSub(builder.constFloat(1f), angleFadeCos),
                                    builder.constFloat(0.00001f),
                                ),
                            ),
                            builder.constFloat(0f),
                            builder.constFloat(1f),
                        )
                    val weight =
                        builder.fMul(
                            builder.fMul(edgeWeight, angleWeight),
                            builder.extract(centerOpacity, 3),
                        )
                    builder.ifThen(builder.fGreater(weight, builder.constFloat(0f))) {
                        val current = builder.fn.load(builder.vec3Type, colorVar)
                        val blended =
                            builder.vAdd(
                                builder.vec3Type,
                                builder.vScale(
                                    builder.vec3Type,
                                    current,
                                    builder.fSub(builder.constFloat(1f), weight),
                                ),
                                builder.vScale(
                                    builder.vec3Type,
                                    builder.xyz(albedoField),
                                    weight,
                                ),
                            )
                        val withEmissive =
                            builder.vAdd(
                                builder.vec3Type,
                                blended,
                                builder.vScale(
                                    builder.vec3Type,
                                    builder.xyz(emissiveField),
                                    weight,
                                ),
                            )
                        builder.fn.store(colorVar, withEmissive)
                    }
                }
            }
            val result = builder.fn.load(builder.vec3Type, colorVar)
            builder.imageWrite(
                output,
                coord,
                builder.vec4Of(
                    builder.extract(result, 0),
                    builder.extract(result, 1),
                    builder.extract(result, 2),
                    builder.extract(colorTexel, 3),
                ),
            )
        }
        return builder.finish()
    }
}

/** CPU mirror of the decal kernel's per-pixel blend. */
public object DecalReference {
    public fun applyPixel(
        color: Vec3,
        world: Vec3,
        normal: Vec3,
        stack: DecalStack,
    ): Vec3 {
        var result = color
        for (decal in stack.decals) {
            val weight = decal.weightAt(world, normal)
            if (weight <= 0f) continue
            val albedo =
                Vec3(decal.material.albedo.r, decal.material.albedo.g, decal.material.albedo.b)
            result = result.lerp(albedo, weight) + decal.material.emissive * weight
        }
        return result
    }

    /** Decal UV for a surface point, for atlas sampling callers. */
    public fun uvAt(
        decal: ProjectedDecal,
        world: Vec3,
    ): Vec2? = decal.uvAt(world)
}

// ---------------------------------------------------------------------
// Virtual texturing feedback + resolve
// ---------------------------------------------------------------------

/**
 * Page-table layout shared by the VT kernels: one uint per virtual
 * page across all mips (0 = not resident, else physical slot + 1),
 * plus a per-mip offset table. Built from VirtualTextureDesc and
 * the streamer's resident set.
 */
public class VtPageTableLayout(
    public val desc: VirtualTextureDesc,
) {
    public val mipOffsets: IntArray = IntArray(desc.mipLevels)

    public val totalPages: Int

    init {
        var offset = 0
        for (mip in 0 until desc.mipLevels) {
            mipOffsets[mip] = offset
            offset += desc.pageCount(mip)
        }
        totalPages = offset
    }

    public fun pageIndex(
        mip: Int,
        pageX: Int,
        pageY: Int,
    ): Int {
        require(mip in 0 until desc.mipLevels) { "mip $mip out of range" }
        require(pageX in 0 until desc.pagesX(mip)) { "pageX $pageX out of range" }
        require(pageY in 0 until desc.pagesY(mip)) { "pageY $pageY out of range" }
        return mipOffsets[mip] + pageY * desc.pagesX(mip) + pageX
    }

    /** Page index for a virtual UV at [mip] (clamped). */
    public fun pageIndexAtUv(
        u: Float,
        v: Float,
        mip: Int,
    ): Int {
        val page = desc.pageAt(u, v, mip)
        return pageIndex(page.mip, page.pageX, page.pageY)
    }

    public fun packOffsets(): ByteArray {
        val buffer = ByteBuffer.allocate(mipOffsets.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (offset in mipOffsets) buffer.putInt(offset)
        return buffer.array()
    }

    /** Page table entries (slot + 1, 0 = not resident) from a slot map. */
    public fun pageTable(residentSlots: Map<Int, Int>): IntArray =
        IntArray(totalPages) { index ->
            val slot = residentSlots[index]
            if (slot == null) 0 else slot + 1
        }

    /** Page table bytes from a resident-slot map (page index -> slot). */
    public fun packPageTable(residentSlots: Map<Int, Int>): ByteArray {
        val buffer = ByteBuffer.allocate(totalPages * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (entry in pageTable(residentSlots)) buffer.putInt(entry)
        return buffer.array()
    }
}

/**
 * Feedback kernel: each sample (u, v, desiredMip, valid) atomically
 * increments its page's coverage counter, and the missing counter
 * when the page is not resident. The CPU scheduler
 * (VirtualTextureStreamer) consumes exactly these counters. The
 * caller must clear both counter buffers before dispatch (device
 * memory is uninitialized; the kernel only increments).
 * Bindings: 0 samples SSBO vec4 (read), 1 page table SSBO uint
 * (read), 2 mip offsets SSBO uint (read), 3 coverage SSBO uint
 * (atomic), 4 missing SSBO uint (atomic).
 * Push: (sampleCount, pagesX0, pagesY0, mipLevels).
 */
public object VtFeedbackShader {
    public const val SAMPLES_BINDING: Int = 0
    public const val PAGE_TABLE_BINDING: Int = 1
    public const val OFFSETS_BINDING: Int = 2
    public const val COVERAGE_BINDING: Int = 3
    public const val MISSING_BINDING: Int = 4
    public const val LOCAL_SIZE: Int = 64
    public const val PUSH_CONSTANT_BYTES: Int = 16

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            SAMPLES_BINDING to DescriptorKind.STORAGE_BUFFER,
            PAGE_TABLE_BINDING to DescriptorKind.STORAGE_BUFFER,
            OFFSETS_BINDING to DescriptorKind.STORAGE_BUFFER,
            COVERAGE_BINDING to DescriptorKind.STORAGE_BUFFER,
            MISSING_BINDING to DescriptorKind.STORAGE_BUFFER,
        )

    public fun packPushConstants(
        sampleCount: Int,
        desc: VirtualTextureDesc,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(sampleCount.toFloat())
        buffer.putFloat(desc.pagesX(0).toFloat())
        buffer.putFloat(desc.pagesY(0).toFloat())
        buffer.putFloat(desc.mipLevels.toFloat())
        return buffer.array()
    }

    /** Packs feedback samples as vec4(u, v, desiredMip, valid). */
    public fun packSamples(samples: List<FloatArray>): ByteArray {
        val buffer = ByteBuffer.allocate(samples.size * 16).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) {
            require(sample.size == 4) { "feedback sample must be vec4" }
            for (value in sample) buffer.putFloat(value)
        }
        return buffer.array()
    }

    public fun analyze(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder = ComputeShaderBuilder(apiVersion, localSizeX = LOCAL_SIZE)
        val samples = builder.bufferVec4(SAMPLES_BINDING, "vtSamples", ComputeAccess.READ_ONLY)
        val pageTable =
            builder.bufferUint(PAGE_TABLE_BINDING, "vtPageTable", ComputeAccess.READ_ONLY)
        val offsets = builder.bufferUint(OFFSETS_BINDING, "vtOffsets", ComputeAccess.READ_ONLY)
        val coverage = builder.bufferUint(COVERAGE_BINDING, "vtCoverage")
        val missing = builder.bufferUint(MISSING_BINDING, "vtMissing")
        builder.pushConstants(vec4Count = 1)
        builder.beginBody()
        val sampleIndex = builder.globalIdComponent(0)
        val params = builder.pushVec4(0)
        val sampleCount = builder.floatToUint(builder.extract(params, 0))
        val pagesX0 = builder.floatToUint(builder.extract(params, 1))
        val pagesY0 = builder.floatToUint(builder.extract(params, 2))
        val mipLevels = builder.floatToUint(builder.extract(params, 3))
        builder.ifThen(builder.uLess(sampleIndex, sampleCount)) {
            val sample = builder.loadElement(samples, sampleIndex)
            val valid = builder.fGreater(builder.extract(sample, 3), builder.constFloat(0.5f))
            builder.ifThen(valid) {
                val mipRaw = builder.floatToUint(builder.floor(builder.extract(sample, 2)))
                val mip =
                    builder.selectUint(
                        builder.uLess(mipRaw, mipLevels),
                        mipRaw,
                        builder.uSub(mipLevels, builder.constUint(1)),
                    )
                // ceil(pages0 / 2^mip), matching VirtualTextureDesc.pagesX.
                val mipDivisor = builder.shiftLeft(builder.constUint(1), mip)
                val pagesX =
                    builder.shiftRight(
                        builder.uAdd(
                            pagesX0,
                            builder.uSub(mipDivisor, builder.constUint(1)),
                        ),
                        mip,
                    )
                val pagesY =
                    builder.shiftRight(
                        builder.uAdd(
                            pagesY0,
                            builder.uSub(mipDivisor, builder.constUint(1)),
                        ),
                        mip,
                    )
                val pageX =
                    builder.floatToUint(
                        builder.fClamp(
                            builder.fMul(
                                builder.fClamp(
                                    builder.extract(sample, 0),
                                    builder.constFloat(0f),
                                    builder.constFloat(0.999999f),
                                ),
                                builder.uintToFloat(pagesX),
                            ),
                            builder.constFloat(0f),
                            builder.fSub(builder.uintToFloat(pagesX), builder.constFloat(1f)),
                        ),
                    )
                val pageY =
                    builder.floatToUint(
                        builder.fClamp(
                            builder.fMul(
                                builder.fClamp(
                                    builder.extract(sample, 1),
                                    builder.constFloat(0f),
                                    builder.constFloat(0.999999f),
                                ),
                                builder.uintToFloat(pagesY),
                            ),
                            builder.constFloat(0f),
                            builder.fSub(builder.uintToFloat(pagesY), builder.constFloat(1f)),
                        ),
                    )
                val offset = builder.loadElement(offsets, mip)
                val pageIndex =
                    builder.uAdd(
                        offset,
                        builder.uAdd(builder.uMul(pageY, pagesX), pageX),
                    )
                builder.atomicAddUint(coverage, pageIndex, builder.constUint(1))
                val resident = builder.loadElement(pageTable, pageIndex)
                val isMissing =
                    builder.fn.binary(
                        dev.ma3d.renderpbr.SpirvOp.I_EQUAL,
                        builder.boolType,
                        resident,
                        builder.constUint(0),
                    )
                builder.ifThen(isMissing) {
                    builder.atomicAddUint(missing, pageIndex, builder.constUint(1))
                }
            }
        }
        return builder.finish()
    }
}

/**
 * Resolve kernel: for each sample, walk from the desired mip toward
 * coarser mips until a resident page is found (the fallback chain),
 * and write (physicalSlot, resolvedMip, pageX, pageY) or slot -1
 * when nothing is resident. Bindings: 0 samples, 1 page table,
 * 2 offsets, 3 output vec4 SSBO. Push as feedback.
 */
public object VtResolveShader {
    public const val SAMPLES_BINDING: Int = 0
    public const val PAGE_TABLE_BINDING: Int = 1
    public const val OFFSETS_BINDING: Int = 2
    public const val OUTPUT_BINDING: Int = 3
    public const val LOCAL_SIZE: Int = 64
    public const val PUSH_CONSTANT_BYTES: Int = 16

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            SAMPLES_BINDING to DescriptorKind.STORAGE_BUFFER,
            PAGE_TABLE_BINDING to DescriptorKind.STORAGE_BUFFER,
            OFFSETS_BINDING to DescriptorKind.STORAGE_BUFFER,
            OUTPUT_BINDING to DescriptorKind.STORAGE_BUFFER,
        )

    /** Same push layout as feedback: count, pagesX0, pagesY0, mipLevels. */
    public fun packPushConstants(
        sampleCount: Int,
        desc: VirtualTextureDesc,
    ): ByteArray = VtFeedbackShader.packPushConstants(sampleCount, desc)

    @Suppress("LongMethod")
    public fun resolve(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder = ComputeShaderBuilder(apiVersion, localSizeX = LOCAL_SIZE)
        val samples = builder.bufferVec4(SAMPLES_BINDING, "vtSamples", ComputeAccess.READ_ONLY)
        val pageTable =
            builder.bufferUint(PAGE_TABLE_BINDING, "vtPageTable", ComputeAccess.READ_ONLY)
        val offsets = builder.bufferUint(OFFSETS_BINDING, "vtOffsets", ComputeAccess.READ_ONLY)
        val output = builder.bufferVec4(OUTPUT_BINDING, "vtResolved", ComputeAccess.WRITE_ONLY)
        builder.pushConstants(vec4Count = 1)
        val resultVar = builder.localVar(builder.vec4Type)
        val mipVar = builder.localVar(builder.uintType)
        builder.beginBody()
        val sampleIndex = builder.globalIdComponent(0)
        val params = builder.pushVec4(0)
        val sampleCount = builder.floatToUint(builder.extract(params, 0))
        val pagesX0 = builder.floatToUint(builder.extract(params, 1))
        val pagesY0 = builder.floatToUint(builder.extract(params, 2))
        val mipLevels = builder.floatToUint(builder.extract(params, 3))
        builder.ifThen(builder.uLess(sampleIndex, sampleCount)) {
            val sample = builder.loadElement(samples, sampleIndex)
            builder.fn.store(resultVar, builder.constVec4(-1f, -1f, 0f, 0f))
            val valid = builder.fGreater(builder.extract(sample, 3), builder.constFloat(0.5f))
            builder.ifThen(valid) {
                val mipRaw = builder.floatToUint(builder.floor(builder.extract(sample, 2)))
                val startMip =
                    builder.selectUint(
                        builder.uLess(mipRaw, mipLevels),
                        mipRaw,
                        builder.uSub(mipLevels, builder.constUint(1)),
                    )
                builder.forLoopUint(
                    mipVar,
                    startMip,
                    mipLevels,
                ) { mip ->
                    val unresolved =
                        builder.fLess(
                            builder.extract(builder.fn.load(builder.vec4Type, resultVar), 0),
                            builder.constFloat(0f),
                        )
                    builder.ifThen(unresolved) {
                        val mipDivisor = builder.shiftLeft(builder.constUint(1), mip)
                        val pagesX =
                            builder.shiftRight(
                                builder.uAdd(
                                    pagesX0,
                                    builder.uSub(mipDivisor, builder.constUint(1)),
                                ),
                                mip,
                            )
                        val pagesY =
                            builder.shiftRight(
                                builder.uAdd(
                                    pagesY0,
                                    builder.uSub(mipDivisor, builder.constUint(1)),
                                ),
                                mip,
                            )
                        val pageX =
                            builder.floatToUint(
                                builder.fClamp(
                                    builder.fMul(
                                        builder.fClamp(
                                            builder.extract(sample, 0),
                                            builder.constFloat(0f),
                                            builder.constFloat(0.999999f),
                                        ),
                                        builder.uintToFloat(pagesX),
                                    ),
                                    builder.constFloat(0f),
                                    builder.fSub(
                                        builder.uintToFloat(pagesX),
                                        builder.constFloat(1f),
                                    ),
                                ),
                            )
                        val pageY =
                            builder.floatToUint(
                                builder.fClamp(
                                    builder.fMul(
                                        builder.fClamp(
                                            builder.extract(sample, 1),
                                            builder.constFloat(0f),
                                            builder.constFloat(0.999999f),
                                        ),
                                        builder.uintToFloat(pagesY),
                                    ),
                                    builder.constFloat(0f),
                                    builder.fSub(
                                        builder.uintToFloat(pagesY),
                                        builder.constFloat(1f),
                                    ),
                                ),
                            )
                        val offset = builder.loadElement(offsets, mip)
                        val pageIndex =
                            builder.uAdd(
                                offset,
                                builder.uAdd(builder.uMul(pageY, pagesX), pageX),
                            )
                        val resident = builder.loadElement(pageTable, pageIndex)
                        val isResident =
                            builder.fn.binary(
                                dev.ma3d.renderpbr.SpirvOp.I_NOT_EQUAL,
                                builder.boolType,
                                resident,
                                builder.constUint(0),
                            )
                        builder.ifThen(isResident) {
                            builder.fn.store(
                                resultVar,
                                builder.vec4Of(
                                    builder.uintToFloat(
                                        builder.uSub(resident, builder.constUint(1)),
                                    ),
                                    builder.uintToFloat(mip),
                                    builder.uintToFloat(pageX),
                                    builder.uintToFloat(pageY),
                                ),
                            )
                        }
                    }
                }
            }
            builder.storeElement(output, sampleIndex, builder.fn.load(builder.vec4Type, resultVar))
        }
        return builder.finish()
    }
}

/** CPU mirrors for the VT kernels. */
public object VtReference {
    /** Coverage + missing counters for [samples] (vec4 u,v,mip,valid). */
    public fun analyzeFeedback(
        layout: VtPageTableLayout,
        pageTable: IntArray,
        samples: List<FloatArray>,
    ): Pair<IntArray, IntArray> {
        require(pageTable.size == layout.totalPages) { "page table size mismatch" }
        val coverage = IntArray(layout.totalPages)
        val missing = IntArray(layout.totalPages)
        for (sample in samples) {
            if (sample[3] <= 0.5f) continue
            val mip = floor(sample[2]).toInt().coerceIn(0, layout.desc.mipLevels - 1)
            val index = layout.pageIndexAtUv(sample[0], sample[1], mip)
            coverage[index]++
            if (pageTable[index] == 0) missing[index]++
        }
        return coverage to missing
    }

    /**
     * Resolves one sample through the fallback chain; returns
     * (slot, mip, pageX, pageY) or slot -1 when nothing resident.
     */
    public fun resolveSample(
        layout: VtPageTableLayout,
        pageTable: IntArray,
        sample: FloatArray,
    ): FloatArray {
        if (sample[3] <= 0.5f) return floatArrayOf(-1f, -1f, 0f, 0f)
        val startMip = floor(sample[2]).toInt().coerceIn(0, layout.desc.mipLevels - 1)
        for (mip in startMip until layout.desc.mipLevels) {
            val page = layout.desc.pageAt(sample[0], sample[1], mip)
            val index = layout.pageIndex(mip, page.pageX, page.pageY)
            val resident = pageTable[index]
            if (resident != 0) {
                return floatArrayOf(
                    (resident - 1).toFloat(),
                    mip.toFloat(),
                    page.pageX.toFloat(),
                    page.pageY.toFloat(),
                )
            }
        }
        return floatArrayOf(-1f, -1f, 0f, 0f)
    }
}
