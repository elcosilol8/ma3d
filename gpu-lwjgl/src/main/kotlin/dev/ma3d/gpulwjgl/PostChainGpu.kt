package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.DescriptorBinding
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.DescriptorSetLayout
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.ShaderStage
import dev.ma3d.renderpbr.SpirvEnum
import dev.ma3d.renderpbr.SpirvOp
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDescriptorImageInfo
import org.lwjgl.vulkan.VkWriteDescriptorSet
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/*
 * GPU post-processing chain: HDR bloom (mip chain), exposure/ACES
 * tonemapping, FXAA/TAA parameters, vignette, grain and chromatic
 * aberration — as a plan (pass sizes, weights, packed parameters), a
 * CPU reference over float HDR buffers, and the compute shader for the
 * final composite.
 *
 * The CPU reference is not a fallback renderer; it is the definition
 * the GPU passes are verified against, and what headless captures use
 * when no device exists. All math is in linear HDR until the final
 * tonemap + sRGB encode, matching the PBR shader's output contract.
 */

/** Post chain settings (authored per scene/camera in Studio). */
public data class PostChainSettings(
    public val exposure: Float = 1f,
    public val bloomThreshold: Float = 1f,
    public val bloomSoftKnee: Float = 0.5f,
    public val bloomIntensity: Float = 0.6f,
    public val bloomLevels: Int = 5,
    public val vignetteStrength: Float = 0.25f,
    public val vignetteRadius: Float = 0.85f,
    public val grainStrength: Float = 0.015f,
    public val chromaticAberration: Float = 0.0015f,
    public val saturation: Float = 1f,
    public val contrast: Float = 1f,
    public val temperature: Float = 0f,
) {
    init {
        require(exposure > 0f) { "exposure must be positive" }
        require(bloomThreshold >= 0f) { "bloomThreshold must be >= 0" }
        require(bloomSoftKnee in 0f..1f) { "bloomSoftKnee must be in [0, 1]" }
        require(bloomIntensity >= 0f) { "bloomIntensity must be >= 0" }
        require(bloomLevels in 0..8) { "bloomLevels must be in 0..8" }
        require(vignetteStrength in 0f..1f) { "vignetteStrength must be in [0, 1]" }
        require(saturation >= 0f && contrast >= 0f) { "saturation/contrast must be >= 0" }
    }

    public companion object {
        public val IDENTITY: PostChainSettings =
            PostChainSettings(
                bloomIntensity = 0f,
                vignetteStrength = 0f,
                grainStrength = 0f,
                chromaticAberration = 0f,
            )
    }
}

/** One bloom mip level: size and composite weight. */
public data class BloomLevel(
    public val index: Int,
    public val width: Int,
    public val height: Int,
    public val weight: Float,
) {
    public val texels: Long
        get() = width.toLong() * height.toLong()

    /** RGBA16F bytes for this level. */
    public val bytesRgba16f: Long
        get() = texels * 8L
}

/**
 * Bloom mip-chain plan: halving sizes from half resolution down,
 * weights normalized so the composite energy is intensity-scaled, and
 * the downsample filter taps (13-tap COD-style) the shader uses.
 */
public object BloomPlan {
    public fun levels(
        width: Int,
        height: Int,
        count: Int,
    ): List<BloomLevel> {
        require(width > 0 && height > 0) { "extent must be positive" }
        require(count in 0..8) { "bloom level count must be in 0..8" }
        val result = mutableListOf<BloomLevel>()
        var levelWidth = max(1, width / 2)
        var levelHeight = max(1, height / 2)
        // Weights decay geometrically; normalized at composite time.
        var weight = 1f
        for (index in 0 until count) {
            result += BloomLevel(index, levelWidth, levelHeight, weight)
            weight *= 0.72f
            if (levelWidth == 1 && levelHeight == 1) break
            levelWidth = max(1, levelWidth / 2)
            levelHeight = max(1, levelHeight / 2)
        }
        val totalWeight = result.sumOf { it.weight.toDouble() }.toFloat()
        return if (totalWeight > 0f) {
            result.map { it.copy(weight = it.weight / totalWeight) }
        } else {
            result
        }
    }

    public fun totalBytes(levels: List<BloomLevel>): Long = levels.sumOf { it.bytesRgba16f }

    /**
     * Soft-threshold (knee) prefilter: how much of a pixel's luminance
     * passes into bloom. Quadratic knee avoids hard clipping shimmer.
     */
    public fun prefilterWeight(
        luminance: Float,
        threshold: Float,
        softKnee: Float,
    ): Float {
        val knee = threshold * softKnee + 1e-5f
        val soft = (luminance - threshold + knee).coerceIn(0f, 2f * knee)
        val quadratic = soft * soft / (4f * knee)
        val contribution = max(quadratic, luminance - threshold)
        return (contribution / max(luminance, 1e-5f)).coerceIn(0f, 1f)
    }

    /** Karis average weight: suppresses fireflies in the first downsample. */
    public fun karisWeight(luminance: Float): Float = 1f / (1f + luminance)

    /**
     * 13-tap downsample offsets (in texels) with weights, the
     * Call-of-Duty/Unity progressive downsample filter. Weights sum to 1.
     */
    public val DOWNSAMPLE_TAPS: List<Triple<Float, Float, Float>> =
        listOf(
            Triple(-2f, -2f, 0.03125f),
            Triple(0f, -2f, 0.0625f),
            Triple(2f, -2f, 0.03125f),
            Triple(-2f, 0f, 0.0625f),
            Triple(0f, 0f, 0.125f),
            Triple(2f, 0f, 0.0625f),
            Triple(-2f, 2f, 0.03125f),
            Triple(0f, 2f, 0.0625f),
            Triple(2f, 2f, 0.03125f),
            Triple(-1f, -1f, 0.125f),
            Triple(1f, -1f, 0.125f),
            Triple(-1f, 1f, 0.125f),
            Triple(1f, 1f, 0.125f),
        )

    /** Tent upsample radius per level (texels), growing with mip size. */
    public fun upsampleRadius(level: Int): Float = 1f + level * 0.35f
}

/** Float HDR image (RGBA, linear), the post chain's working format. */
public class HdrImage(
    public val width: Int,
    public val height: Int,
    public val pixels: FloatArray = FloatArray(width * height * 4),
) {
    init {
        require(width > 0 && height > 0) { "extent must be positive" }
        require(pixels.size == width * height * 4) { "pixel buffer size mismatch" }
    }

    public fun get(
        x: Int,
        y: Int,
        channel: Int,
    ): Float = pixels[(y * width + x) * 4 + channel]

    public fun set(
        x: Int,
        y: Int,
        r: Float,
        g: Float,
        b: Float,
        a: Float = 1f,
    ) {
        val offset = (y * width + x) * 4
        pixels[offset] = r
        pixels[offset + 1] = g
        pixels[offset + 2] = b
        pixels[offset + 3] = a
    }

    public fun luminanceAt(
        x: Int,
        y: Int,
    ): Float = 0.2126f * get(x, y, 0) + 0.7152f * get(x, y, 1) + 0.0722f * get(x, y, 2)

    public fun averageLuminance(): Float {
        var sum = 0.0
        for (index in pixels.indices step 4) {
            sum += 0.2126 * pixels[index] + 0.7152 * pixels[index + 1] + 0.0722 * pixels[index + 2]
        }
        return (sum / (width * height)).toFloat()
    }

    /** Log-average luminance (geometric mean) for auto-exposure. */
    public fun logAverageLuminance(epsilon: Float = 1e-4f): Float {
        var sum = 0.0
        for (index in pixels.indices step 4) {
            val luminance =
                0.2126f * pixels[index] + 0.7152f * pixels[index + 1] + 0.0722f * pixels[index + 2]
            sum += ln(max(luminance, 0f) + epsilon)
        }
        return exp((sum / (width * height)).toFloat())
    }

    public fun copy(): HdrImage = HdrImage(width, height, pixels.copyOf())

    /** Bilinear sample at normalized UV (clamped edges). */
    public fun sampleBilinear(
        u: Float,
        v: Float,
    ): FloatArray {
        val fx = (u.coerceIn(0f, 1f) * width - 0.5f).coerceIn(0f, (width - 1).toFloat())
        val fy = (v.coerceIn(0f, 1f) * height - 0.5f).coerceIn(0f, (height - 1).toFloat())
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val x1 = min(x0 + 1, width - 1)
        val y1 = min(y0 + 1, height - 1)
        val tx = fx - x0
        val ty = fy - y0
        return FloatArray(4) { channel ->
            val top = get(x0, y0, channel) * (1f - tx) + get(x1, y0, channel) * tx
            val bottom = get(x0, y1, channel) * (1f - tx) + get(x1, y1, channel) * tx
            top * (1f - ty) + bottom * ty
        }
    }

    public companion object {
        /** Upsamples [source] to [width]x[height] bilinearly (bloom composite). */
        public fun upsample(
            source: HdrImage,
            width: Int,
            height: Int,
        ): HdrImage {
            val out = HdrImage(width, height)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val sample =
                        source.sampleBilinear(
                            (x + 0.5f) / width,
                            (y + 0.5f) / height,
                        )
                    out.set(x, y, sample[0], sample[1], sample[2], sample[3])
                }
            }
            return out
        }

        /** From RGBA8 bytes (linear values 0..1, no sRGB decode). */
        public fun fromRgba8(image: RgbaImage): HdrImage {
            val out = HdrImage(image.width, image.height)
            for (index in image.pixels.indices) {
                out.pixels[index] = (image.pixels[index].toInt() and 0xFF) / 255f
            }
            return out
        }
    }
}

/**
 * CPU reference of the whole chain. Order matches the GPU passes:
 * bloom prefilter+downsample chain, composite, exposure, ACES,
 * colour grade (temperature/saturation/contrast), vignette, grain,
 * sRGB encode.
 */
public object PostChainCpu {
    /** Bloom extraction + downsample chain; returns levels finest-first. */
    public fun bloomChain(
        source: HdrImage,
        settings: PostChainSettings,
    ): List<HdrImage> {
        if (settings.bloomLevels == 0 || settings.bloomIntensity == 0f) return emptyList()
        val plan = BloomPlan.levels(source.width, source.height, settings.bloomLevels)
        val chain = mutableListOf<HdrImage>()
        var previous: HdrImage? = null
        for (level in plan) {
            val input = previous ?: source
            val down = downsample(input, level.width, level.height, prefilter = previous == null, settings)
            chain += down
            previous = down
        }
        return chain
    }

    private fun downsample(
        input: HdrImage,
        width: Int,
        height: Int,
        prefilter: Boolean,
        settings: PostChainSettings,
    ): HdrImage {
        val out = HdrImage(width, height)
        val texelU = 1f / input.width
        val texelV = 1f / input.height
        for (y in 0 until height) {
            for (x in 0 until width) {
                val u = (x + 0.5f) / width
                val v = (y + 0.5f) / height
                var r = 0f
                var g = 0f
                var b = 0f
                var weightSum = 0f
                for ((offsetX, offsetY, tapWeight) in BloomPlan.DOWNSAMPLE_TAPS) {
                    val sample =
                        input.sampleBilinear(u + offsetX * texelU, v + offsetY * texelV)
                    var weight = tapWeight
                    if (prefilter) {
                        val luminance =
                            0.2126f * sample[0] + 0.7152f * sample[1] + 0.0722f * sample[2]
                        weight *=
                            BloomPlan.prefilterWeight(
                                luminance,
                                settings.bloomThreshold,
                                settings.bloomSoftKnee,
                            ) * BloomPlan.karisWeight(luminance)
                    }
                    r += sample[0] * weight
                    g += sample[1] * weight
                    b += sample[2] * weight
                    weightSum += weight
                }
                if (weightSum > 0f) {
                    // Karis/prefilter weights are relative; renormalize so
                    // a uniformly bright area keeps its energy.
                    val scale = if (prefilter) 1f / max(weightSum, 1e-5f) else 1f
                    out.set(x, y, r * scale, g * scale, b * scale, 1f)
                }
            }
        }
        return out
    }

    /** Full chain: HDR in, display-ready RGBA8 out. */
    public fun process(
        source: HdrImage,
        settings: PostChainSettings,
        frameIndex: Int = 0,
    ): RgbaImage {
        val plan = BloomPlan.levels(source.width, source.height, settings.bloomLevels)
        val chain = bloomChain(source, settings)
        val out = RgbaImage(source.width, source.height)
        val random = DeterministicRandom(0x51F15EED + frameIndex * 7919)
        for (y in 0 until source.height) {
            for (x in 0 until source.width) {
                val u = (x + 0.5f) / source.width
                val v = (y + 0.5f) / source.height
                // Chromatic aberration: radial channel offset.
                val centeredU = u - 0.5f
                val centeredV = v - 0.5f
                val aberration = settings.chromaticAberration
                val redSample =
                    source.sampleBilinear(u + centeredU * aberration, v + centeredV * aberration)
                val greenSample = source.sampleBilinear(u, v)
                val blueSample =
                    source.sampleBilinear(u - centeredU * aberration, v - centeredV * aberration)
                var r = redSample[0]
                var g = greenSample[1]
                var b = blueSample[2]
                // Bloom composite (upsampled levels, weighted).
                if (chain.isNotEmpty() && settings.bloomIntensity > 0f) {
                    var bloomR = 0f
                    var bloomG = 0f
                    var bloomB = 0f
                    chain.forEachIndexed { index, level ->
                        val sample = level.sampleBilinear(u, v)
                        val weight = plan[index].weight
                        bloomR += sample[0] * weight
                        bloomG += sample[1] * weight
                        bloomB += sample[2] * weight
                    }
                    r += bloomR * settings.bloomIntensity
                    g += bloomG * settings.bloomIntensity
                    b += bloomB * settings.bloomIntensity
                }
                // Exposure + ACES filmic.
                r = ColorTransfer.acesToneMap(r * settings.exposure)
                g = ColorTransfer.acesToneMap(g * settings.exposure)
                b = ColorTransfer.acesToneMap(b * settings.exposure)
                // Temperature: warm shifts R up / B down, cool the reverse.
                r *= 1f + settings.temperature * 0.12f
                b *= 1f - settings.temperature * 0.12f
                // Saturation around luminance.
                val luminance = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = luminance + (r - luminance) * settings.saturation
                g = luminance + (g - luminance) * settings.saturation
                b = luminance + (b - luminance) * settings.saturation
                // Contrast around mid grey.
                r = (r - 0.5f) * settings.contrast + 0.5f
                g = (g - 0.5f) * settings.contrast + 0.5f
                b = (b - 0.5f) * settings.contrast + 0.5f
                // Vignette (smooth radial falloff).
                val distance = sqrt(centeredU * centeredU + centeredV * centeredV) * 1.4142f
                val vignette =
                    1f - settings.vignetteStrength *
                        smoothstep(settings.vignetteRadius, 1.25f, distance)
                r *= vignette
                g *= vignette
                b *= vignette
                // Film grain (deterministic per frame).
                if (settings.grainStrength > 0f) {
                    val grain = (random.nextFloat() - 0.5f) * 2f * settings.grainStrength
                    r += grain
                    g += grain
                    b += grain
                }
                val offset = (y * source.width + x) * 4
                out.pixels[offset] = encodeChannel(r)
                out.pixels[offset + 1] = encodeChannel(g)
                out.pixels[offset + 2] = encodeChannel(b)
                out.pixels[offset + 3] = 255.toByte()
            }
        }
        return out
    }

    private fun encodeChannel(linear: Float): Byte {
        val srgb = ColorTransfer.linearToSrgb(linear.coerceIn(0f, 1f))
        return (srgb * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
    }

    public fun smoothstep(
        edge0: Float,
        edge1: Float,
        value: Float,
    ): Float {
        val t = ((value - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * Auto-exposure: exposure that maps log-average luminance to middle
     * grey, clamped to a sane EV range, smoothed against the previous
     * value so it does not pump frame to frame.
     */
    public fun autoExposure(
        image: HdrImage,
        previousExposure: Float,
        adaptationSpeed: Float = 0.08f,
        targetLuminance: Float = 0.18f,
    ): Float {
        require(previousExposure > 0f) { "previousExposure must be positive" }
        val average = max(image.logAverageLuminance(), 1e-5f)
        val target = (targetLuminance / average).coerceIn(0.05f, 32f)
        val adapted = previousExposure + (target - previousExposure) * adaptationSpeed
        return adapted.coerceIn(0.05f, 32f)
    }
}

/** FXAA quality parameters (the shader's edge-search configuration). */
public data class FxaaSettings(
    public val edgeThreshold: Float = 0.125f,
    public val edgeThresholdMin: Float = 0.0312f,
    public val searchSteps: Int = 12,
    public val subpixelQuality: Float = 0.75f,
) {
    init {
        require(edgeThreshold > 0f) { "edgeThreshold must be positive" }
        require(searchSteps in 1..32) { "searchSteps must be in 1..32" }
        require(subpixelQuality in 0f..1f) { "subpixelQuality must be in [0, 1]" }
    }

    public companion object {
        public val QUALITY: FxaaSettings = FxaaSettings()
        public val PERFORMANCE: FxaaSettings =
            FxaaSettings(edgeThreshold = 0.2f, searchSteps = 6, subpixelQuality = 0.5f)
    }
}

/**
 * TAA resolve parameters + jitter sequence. Halton(2,3) sub-pixel
 * jitter, history rejection by neighbourhood clamping (the CPU clamp
 * below is the reference for the shader's variance clipping).
 */
public object TaaSettings {
    public const val HISTORY_WEIGHT: Float = 0.9f
    public const val JITTER_PERIOD: Int = 8

    /** Halton jitter offset in pixels for [frameIndex], in [-0.5, 0.5]. */
    public fun jitterOffset(frameIndex: Int): Pair<Float, Float> {
        val index = (frameIndex % JITTER_PERIOD) + 1
        return radicalInverse(index, 2) - 0.5f to radicalInverse(index, 3) - 0.5f
    }

    public fun radicalInverse(
        index: Int,
        base: Int,
    ): Float {
        var result = 0f
        var fraction = 1f / base
        var remaining = index
        while (remaining > 0) {
            result += fraction * (remaining % base)
            remaining /= base
            fraction /= base
        }
        return result
    }

    /**
     * Neighbourhood clamp: history colour pulled into the min/max box of
     * the current 3x3 neighbourhood, then blended. This is what stops
     * ghosting when geometry moves.
     */
    public fun resolvePixel(
        current: FloatArray,
        history: FloatArray,
        neighbourhoodMin: FloatArray,
        neighbourhoodMax: FloatArray,
        historyWeight: Float = HISTORY_WEIGHT,
    ): FloatArray =
        FloatArray(3) { channel ->
            val clamped =
                history[channel].coerceIn(neighbourhoodMin[channel], neighbourhoodMax[channel])
            current[channel] * (1f - historyWeight) + clamped * historyWeight
        }

    /** Motion-vector reprojection UV: current UV minus velocity (UV space). */
    public fun reprojectUv(
        u: Float,
        v: Float,
        velocityU: Float,
        velocityV: Float,
    ): Pair<Float, Float> = (u - velocityU) to (v - velocityV)

    /** True when a reprojected UV is usable history (inside, finite). */
    public fun historyValid(
        u: Float,
        v: Float,
    ): Boolean = u.isFinite() && v.isFinite() && u in 0f..1f && v in 0f..1f
}

/**
 * Packed post parameters for the composite shader, std140:
 * vec4 exposureBloom (exposure, bloomIntensity, threshold, knee),
 * vec4 vignetteGrain (strength, radius, grain, aberration),
 * vec4 grade (saturation, contrast, temperature, frameIndex).
 */
public object PostUniformPacking {
    public const val BLOCK_BYTES: Int = 48

    public fun pack(
        settings: PostChainSettings,
        frameIndex: Int,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(BLOCK_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(settings.exposure)
        buffer.putFloat(settings.bloomIntensity)
        buffer.putFloat(settings.bloomThreshold)
        buffer.putFloat(settings.bloomSoftKnee)
        buffer.putFloat(settings.vignetteStrength)
        buffer.putFloat(settings.vignetteRadius)
        buffer.putFloat(settings.grainStrength)
        buffer.putFloat(settings.chromaticAberration)
        buffer.putFloat(settings.saturation)
        buffer.putFloat(settings.contrast)
        buffer.putFloat(settings.temperature)
        buffer.putFloat(frameIndex.toFloat())
        return buffer.array()
    }
}

/**
 * Composite compute shader: reads the HDR storage image, applies
 * exposure + ACES + vignette, writes the LDR storage image. This is the
 * storage-image read+write shape the post chain needs; the read side
 * declares NonWritable, the write side NonReadable, so drivers do not
 * have to assume read-write access on either image.
 */
public object PostCompositeShader {
    public const val INPUT_BINDING: Int = 0
    public const val OUTPUT_BINDING: Int = 1
    public const val WORKGROUP_X: Int = 8
    public const val WORKGROUP_Y: Int = 8

    @Suppress("LongMethod")
    public fun composite(
        apiVersion: VulkanVersion = VulkanVersion(1, 0, 0),
        inputFormat: Int = VulkanComputeShaders.IMAGE_FORMAT_RGBA16F,
        outputFormat: Int = VulkanComputeShaders.IMAGE_FORMAT_RGBA8,
        extentWidth: Float = 64f,
        extentHeight: Float = 48f,
        exposure: Float = 1f,
    ): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        if (inputFormat == VulkanComputeShaders.IMAGE_FORMAT_RGBA8 ||
            outputFormat == VulkanComputeShaders.IMAGE_FORMAT_RGBA8
        ) {
            module.capability(VulkanComputeShaders.CAPABILITY_STORAGE_IMAGE_EXTENDED_FORMATS)
        }
        val floatType = module.typeFloat()
        val intType = module.typeInt()
        val uintType = module.typeInt(signed = false)
        val vec4Type = module.typeVector(floatType, 4)
        val ivec2Type = module.typeVector(intType, 2)
        val uvec3Type = module.typeVector(uintType, 3)
        val inputType = module.typeStorageImage(inputFormat)
        val outputType = module.typeStorageImage(outputFormat)
        val inputVariable =
            module.globalVariable(SpirvEnum.STORAGE_UNIFORM_CONSTANT, inputType, "hdrInput")
        module.decorate(inputVariable, SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(inputVariable, SpirvEnum.DECORATION_BINDING, INPUT_BINDING)
        module.decorate(inputVariable, VulkanComputeShaders.DECORATION_NON_WRITABLE)
        val outputVariable =
            module.globalVariable(SpirvEnum.STORAGE_UNIFORM_CONSTANT, outputType, "ldrOutput")
        module.decorate(outputVariable, SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(outputVariable, SpirvEnum.DECORATION_BINDING, OUTPUT_BINDING)
        module.decorate(outputVariable, VulkanComputeShaders.DECORATION_NON_READABLE)
        val globalId = module.globalVariable(SpirvEnum.STORAGE_INPUT, uvec3Type, "gl_GlobalInvocationID")
        module.decorate(globalId, SpirvEnum.DECORATION_BUILT_IN, 28)
        val function = module.function(VulkanShaders.ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_GL_COMPUTE,
            function.functionId,
            VulkanShaders.ENTRY_POINT,
            listOf(inputVariable, outputVariable, globalId),
        )
        module.executionMode(
            function.functionId,
            SpirvEnum.MODE_LOCAL_SIZE,
            WORKGROUP_X,
            WORKGROUP_Y,
            1,
        )
        function.label()
        val id = function.load(uvec3Type, globalId)
        val xFloat = function.result(SpirvOp.CONVERT_U_TO_F, floatType, function.extract(uintType, id, 0))
        val yFloat = function.result(SpirvOp.CONVERT_U_TO_F, floatType, function.extract(uintType, id, 1))
        val coordinate =
            function.construct(
                ivec2Type,
                listOf(
                    function.result(SpirvOp.CONVERT_F_TO_S, intType, xFloat),
                    function.result(SpirvOp.CONVERT_F_TO_S, intType, yFloat),
                ),
            )
        val inputImage = function.load(inputType, inputVariable)
        val hdr = function.result(SpirvAssembler.OP_IMAGE_READ, vec4Type, inputImage, coordinate)
        // ACES approximation per channel: x*(2.51x+0.03)/(x*(2.43x+0.59)+0.14)
        val exposureConstant = module.constantFloat(exposure)

        fun aces(channel: Int): Int {
            val value = function.extract(floatType, hdr, channel)
            val exposed = function.fMul(floatType, value, exposureConstant)
            val numerator =
                function.fMul(
                    floatType,
                    exposed,
                    function.fAdd(
                        floatType,
                        function.fMul(floatType, exposed, module.constantFloat(2.51f)),
                        module.constantFloat(0.03f),
                    ),
                )
            val denominator =
                function.fAdd(
                    floatType,
                    function.fMul(
                        floatType,
                        exposed,
                        function.fAdd(
                            floatType,
                            function.fMul(floatType, exposed, module.constantFloat(2.43f)),
                            module.constantFloat(0.59f),
                        ),
                    ),
                    module.constantFloat(0.14f),
                )
            return function.fDiv(floatType, numerator, denominator)
        }
        // Vignette from normalized coordinates.
        val u = function.fDiv(floatType, xFloat, module.constantFloat(extentWidth))
        val v = function.fDiv(floatType, yFloat, module.constantFloat(extentHeight))
        val centeredU = function.fSub(floatType, u, module.constantFloat(0.5f))
        val centeredV = function.fSub(floatType, v, module.constantFloat(0.5f))
        val distanceSquared =
            function.fAdd(
                floatType,
                function.fMul(floatType, centeredU, centeredU),
                function.fMul(floatType, centeredV, centeredV),
            )
        val vignette =
            function.fSub(
                floatType,
                module.constantFloat(1f),
                function.fMul(floatType, distanceSquared, module.constantFloat(0.35f)),
            )

        fun shaded(channel: Int): Int = function.fMul(floatType, aces(channel), vignette)
        val color =
            function.construct(
                vec4Type,
                listOf(shaded(0), shaded(1), shaded(2), module.constantFloat(1f)),
            )
        val outputImage = function.load(outputType, outputVariable)
        function.emit(SpirvAssembler.OP_IMAGE_WRITE, outputImage, coordinate, color)
        function.returnVoid()
        function.finish()
        return module.build()
    }

    /** Sanity: ACES curve value the shader computes, for CPU comparison. */
    public fun acesShaderValue(
        value: Float,
        exposure: Float,
    ): Float {
        val exposed = value * exposure
        val result =
            exposed * (2.51f * exposed + 0.03f) /
                (exposed * (2.43f * exposed + 0.59f) + 0.14f)
        return result.coerceIn(0f, 1f)
    }

    /** Exposure value (EV) conversions for camera authoring. */
    public fun exposureFromEv(ev: Float): Float = 2f.pow(-ev)

    public fun evFromExposure(exposure: Float): Float {
        require(exposure > 0f) { "exposure must be positive" }
        return -ln(exposure) / ln(2f)
    }

    /** Absolute difference helper for CPU/GPU comparison tests. */
    public fun maxChannelDifference(
        a: RgbaImage,
        b: RgbaImage,
    ): Int {
        require(a.width == b.width && a.height == b.height) { "image sizes differ" }
        var worst = 0
        for (index in a.pixels.indices) {
            val diff = abs((a.pixels[index].toInt() and 0xFF) - (b.pixels[index].toInt() and 0xFF))
            if (diff > worst) worst = diff
        }
        return worst
    }
}

/** Half-float packing for RGBA16F uploads (inverse of VulkanReadback). */
public object HalfFloat {
    public fun floatToHalf(value: Float): Int {
        val bits = value.toRawBits()
        val sign = (bits ushr 16) and 0x8000
        val exponent = ((bits ushr 23) and 0xFF) - 112
        val mantissa = bits and 0x7FFFFF
        return when {
            exponent >= 31 -> sign or 0x7C00 // inf / overflow
            exponent <= 0 -> {
                if (exponent < -10) {
                    sign // underflow to zero
                } else {
                    val shifted = (mantissa or 0x800000) shr (14 - exponent)
                    sign or shifted
                }
            }
            else -> sign or (exponent shl 10) or (mantissa shr 13)
        }
    }

    /** Inverse of [floatToHalf] (normal/subnormal/inf/nan aware). */
    public fun halfToFloat(half: Int): Float {
        val sign = (half shr 15) and 1
        val exponent = (half shr 10) and 0x1F
        val mantissa = half and 0x3FF
        val value =
            when {
                exponent == 0 -> (mantissa / 1024f) * 0.00006097555f // 2^-14 subnormal scale
                exponent == 31 -> if (mantissa == 0) Float.POSITIVE_INFINITY else Float.NaN
                else -> {
                    val scale = Math.pow(2.0, (exponent - 15).toDouble()).toFloat()
                    (1f + mantissa / 1024f) * scale
                }
            }
        return if (sign == 1) -value else value
    }

    /** Unpacks little-endian RGBA16F bytes to float texels. */
    public fun unpackRgba16f(bytes: ByteArray): FloatArray {
        require(bytes.size % 2 == 0) { "RGBA16F byte count must be even" }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 2) { halfToFloat(buffer.short.toInt() and 0xFFFF) }
    }

    /** Packs an HDR image as little-endian RGBA16F bytes. */
    public fun packRgba16f(image: HdrImage): ByteArray {
        val buffer =
            ByteBuffer
                .allocate(image.width * image.height * 8)
                .order(ByteOrder.LITTLE_ENDIAN)
        for (value in image.pixels) {
            buffer.putShort(floatToHalf(value).toShort())
        }
        return buffer.array()
    }
}

/**
 * Native composite dispatch: uploads an HDR image into an RGBA16F
 * storage image, runs [PostCompositeShader], reads the RGBA8 result
 * back. The read side is NonWritable, the write side NonReadable, and
 * barriers are the precise compute plans — the same shape the frame
 * graph's postComposite pass records.
 */
public object VulkanPostComposite {
    public fun descriptorLayout(): DescriptorSetLayout =
        DescriptorSetLayout(
            listOf(
                DescriptorBinding(
                    binding = PostCompositeShader.INPUT_BINDING,
                    kind = DescriptorKind.STORAGE_TEXTURE,
                    stages = setOf(ShaderStage.COMPUTE),
                ),
                DescriptorBinding(
                    binding = PostCompositeShader.OUTPUT_BINDING,
                    kind = DescriptorKind.STORAGE_TEXTURE,
                    stages = setOf(ShaderStage.COMPUTE),
                ),
            ),
        )

    @Suppress("LongMethod")
    public fun compositeOnce(
        backend: VulkanBackend,
        source: HdrImage,
        exposure: Float = 1f,
    ): RgbaImage {
        val width = source.width
        val height = source.height
        val (groupsX, groupsY) = VulkanComputeShaders.groupsFor(width, height)
        val paddedWidth = groupsX * VulkanComputeShaders.WORKGROUP_X
        val paddedHeight = groupsY * VulkanComputeShaders.WORKGROUP_Y
        val input =
            VulkanImages.create(
                backend,
                paddedWidth,
                paddedHeight,
                VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT or
                    VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                "post-hdr-input",
            )
        var output: VulkanImage? = null
        var shader: VulkanShaderModule? = null
        var setLayout: VulkanDescriptorSetLayout? = null
        var layout: VulkanPipelineLayout? = null
        var pool: VulkanDescriptorPool? = null
        var staging: VulkanBuffer? = null
        var readback: VulkanBuffer? = null
        try {
            output =
                VulkanImages.create(
                    backend,
                    paddedWidth,
                    paddedHeight,
                    VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT or
                        VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                    "post-ldr-output",
                )
            // Upload HDR through a staging buffer (padded rows are zero).
            val padded = HdrImage(paddedWidth, paddedHeight)
            for (y in 0 until height) {
                System.arraycopy(
                    source.pixels,
                    y * width * 4,
                    padded.pixels,
                    y * paddedWidth * 4,
                    width * 4,
                )
            }
            val uploadBytes = HalfFloat.packRgba16f(padded)
            staging =
                backend.createBuffer(
                    uploadBytes.size.toLong(),
                    setOf(
                        BufferUsage.TRANSFER_SRC,
                    ),
                    MemoryKind.HOST_COHERENT,
                    "post-upload",
                )
            backend.writeBuffer(staging, 0, uploadBytes)
            readback =
                backend.createBuffer(
                    paddedWidth.toLong() * paddedHeight.toLong() * 4L,
                    setOf(BufferUsage.TRANSFER_DST),
                    MemoryKind.HOST_COHERENT,
                    "post-readback",
                )
            shader =
                VulkanShaderModule.create(
                    backend,
                    ShaderStage.COMPUTE,
                    PostCompositeShader.composite(
                        apiVersion = backend.features.apiVersion,
                        extentWidth = paddedWidth.toFloat(),
                        extentHeight = paddedHeight.toFloat(),
                        exposure = exposure,
                    ),
                    label = "post-composite",
                )
            val desc = descriptorLayout()
            setLayout = VulkanDescriptorSetLayout.create(backend, desc)
            layout = VulkanPipelineLayout.create(backend, listOf(setLayout), emptyList())
            pool = VulkanDescriptorPool.create(backend, listOf(desc), setsPerLayout = 1)
            val pipeline = VulkanComputePipeline.create(backend, shader, layout)
            try {
                val set = pool.allocate(setLayout)
                writeStorageImage(backend, set, PostCompositeShader.INPUT_BINDING, input.view)
                writeStorageImage(backend, set, PostCompositeShader.OUTPUT_BINDING, output.view)
                backend.submitAndWait { commandBuffer ->
                    input.transition(
                        commandBuffer,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    )
                    recordBufferToImage(commandBuffer, staging, input, paddedWidth, paddedHeight)
                    input.transitionPlanned(
                        commandBuffer,
                        ImageBarrierPlan(
                            oldLayout = VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                            newLayout = VK10.VK_IMAGE_LAYOUT_GENERAL,
                            srcStageMask = VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                            dstStageMask = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                            srcAccessMask = VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                            dstAccessMask = VK10.VK_ACCESS_SHADER_READ_BIT,
                        ),
                    )
                    output.transitionPlanned(commandBuffer, ComputeBarriers.beforeDispatch())
                    pipeline.bind(commandBuffer)
                    pipeline.bindDescriptorSet(commandBuffer, set)
                    VK10
                        .vkCmdDispatch(commandBuffer, groupsX, groupsY, 1)
                    output.transitionPlanned(commandBuffer, ComputeBarriers.beforeReadback())
                    recordImageToBuffer(commandBuffer, output, readback, paddedWidth, paddedHeight)
                }
            } finally {
                pipeline.close()
            }
            val bytes = backend.readBuffer(readback, 0, paddedWidth * paddedHeight * 4)
            val paddedImage =
                VulkanReadback.toRgbaImage(bytes, paddedWidth, paddedHeight)
            if (paddedWidth == width && paddedHeight == height) return paddedImage
            val cropped = RgbaImage(width, height)
            for (y in 0 until height) {
                System.arraycopy(
                    paddedImage.pixels,
                    y * paddedWidth * 4,
                    cropped.pixels,
                    y * width * 4,
                    width * 4,
                )
            }
            return cropped
        } finally {
            readback?.let { backend.destroyBuffer(it) }
            staging?.let { backend.destroyBuffer(it) }
            pool?.close()
            layout?.close()
            setLayout?.close()
            shader?.close()
            output?.close()
            input.close()
        }
    }

    private fun writeStorageImage(
        backend: VulkanBackend,
        set: Long,
        binding: Int,
        imageView: Long,
    ) {
        MemoryStack.stackPush().use { stack ->
            val imageInfo =
                VkDescriptorImageInfo
                    .calloc(1, stack)
                    .imageView(imageView)
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
            val write =
                VkWriteDescriptorSet
                    .calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(set)
                    .dstBinding(binding)
                    .dstArrayElement(0)
                    .descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(imageInfo)
            VK10
                .vkUpdateDescriptorSets(backend.device, write, null)
        }
    }

    private fun recordBufferToImage(
        commandBuffer: VkCommandBuffer,
        buffer: VulkanBuffer,
        image: VulkanImage,
        width: Int,
        height: Int,
    ) {
        MemoryStack.stackPush().use { stack ->
            val region =
                VkBufferImageCopy
                    .calloc(1, stack)
            region.bufferOffset(0).bufferRowLength(0).bufferImageHeight(0)
            region
                .imageSubresource()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .mipLevel(0)
                .baseArrayLayer(0)
                .layerCount(1)
            region
                .imageExtent()
                .width(width)
                .height(height)
                .depth(1)
            VK10.vkCmdCopyBufferToImage(
                commandBuffer,
                buffer.handle,
                image.handle,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                region,
            )
        }
    }

    private fun recordImageToBuffer(
        commandBuffer: VkCommandBuffer,
        image: VulkanImage,
        buffer: VulkanBuffer,
        width: Int,
        height: Int,
    ) {
        MemoryStack.stackPush().use { stack ->
            val region =
                VkBufferImageCopy
                    .calloc(1, stack)
            region.bufferOffset(0).bufferRowLength(0).bufferImageHeight(0)
            region
                .imageSubresource()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .mipLevel(0)
                .baseArrayLayer(0)
                .layerCount(1)
            region
                .imageExtent()
                .width(width)
                .height(height)
                .depth(1)
            VK10.vkCmdCopyImageToBuffer(
                commandBuffer,
                image.handle,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                buffer.handle,
                region,
            )
        }
    }
}
