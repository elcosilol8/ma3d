package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Mat4Ops
import dev.ma3d.math.Vec2
import dev.ma3d.renderpbr.BlendState
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.CullMode
import dev.ma3d.renderpbr.DecalStack
import dev.ma3d.renderpbr.DensityVolume
import dev.ma3d.renderpbr.DepthStencilState
import dev.ma3d.renderpbr.DescriptorBinding
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.DescriptorSetLayout
import dev.ma3d.renderpbr.FilterMode
import dev.ma3d.renderpbr.FroxelGridConfig
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.RasterState
import dev.ma3d.renderpbr.SamplerDesc
import dev.ma3d.renderpbr.ShaderStage
import dev.ma3d.renderpbr.SpirvEnum
import dev.ma3d.renderpbr.SpirvOp
import dev.ma3d.renderpbr.SsrSettings
import dev.ma3d.renderpbr.VolumetricLight
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.tan

/*
 * Persistent Vulkan post-processing stack (wave 7).
 *
 * The presenter renders the scene into this stack's HDR target
 * instead of directly into the swapchain, then record() runs the
 * enabled compute passes and recordCompositeDraw() presents the
 * result through a fullscreen triangle (ACES tonemap + optional
 * sRGB encode, matching what the direct path's fragment shader did
 * inline). Everything extent-sized is allocated once per swapchain
 * extent and reused every frame: HDR, two scratch images, TAA
 * history ping-pong, velocity, SSR output, normal buffer, depth
 * SSBO and the Hi-Z pyramid.
 *
 * Pass order: velocity prepass (object motion, wave 9) -> opaque ->
 * depth unpack/merge (view depth + camera velocity for background,
 * object velocity kept where the prepass wrote) -> velocity dilation
 * -> decals -> froxel volumetrics -> SSR (from HDR + reconstructed
 * normals) -> object-aware TAA resolve into history -> composite.
 * When the prepass cannot be created on the device, the stack keeps
 * the wave-7 camera-only velocity + depth-rejection TAA and reports
 * the exact reason in velocityFallbackReason — never a silent fake.
 *
 * Creation failure is a declared fallback: createOrNull returns the
 * exact driver rejection and the presenter keeps the direct path.
 */

/** Post stack configuration; defaults are the presenter defaults. */
public data class PostStackSettings(
    public val taaEnabled: Boolean = true,
    public val historyWeight: Float = TaaSettings.HISTORY_WEIGHT,
    public val jitterEnabled: Boolean = true,
    public val ssrEnabled: Boolean = false,
    public val ssrSettings: SsrSettings = SsrSettings(),
    public val ssrStrength: Float = 1f,
    public val ssrRoughness: Float = 0.25f,
    public val volumetricsEnabled: Boolean = false,
    public val froxelConfig: FroxelGridConfig =
        FroxelGridConfig(tilesX = 80, tilesY = 45, depthSlices = 32, near = 0.1f, far = 120f),
    public val froxelAnisotropyG: Float = 0.3f,
    public val volumetricIntensity: Float = 1f,
    public val densityVolumes: List<DensityVolume> = emptyList(),
    public val volumetricLights: List<VolumetricLight> = emptyList(),
    public val decalsEnabled: Boolean = false,
    public val decalStack: DecalStack = DecalStack(emptyList()),
    /** Object-velocity prepass + dilation + object-aware TAA (wave 9). */
    public val objectVelocityEnabled: Boolean = true,
    /** Tile-dilate velocity/id before the TAA resolve. */
    public val velocityDilationEnabled: Boolean = true,
    /** Prepass object-block capacity (instances per frame). */
    public val maxVelocityObjects: Int = VulkanVelocityPrepass.DEFAULT_MAX_OBJECTS,
) {
    init {
        require(historyWeight in 0f..0.99f) { "historyWeight must be in [0, 0.99]" }
        require(ssrStrength >= 0f) { "ssrStrength must be >= 0" }
        require(ssrRoughness in 0f..1f) { "ssrRoughness must be in [0, 1]" }
        require(froxelAnisotropyG > -1f && froxelAnisotropyG < 1f) {
            "froxelAnisotropyG must be in (-1, 1)"
        }
        require(maxVelocityObjects > 0) { "maxVelocityObjects must be positive" }
    }

    /** True when any pass needs the HDR intermediate at all. */
    public val anyPassEnabled: Boolean
        get() = taaEnabled || ssrEnabled || volumetricsEnabled || decalsEnabled

    public fun describe(): String =
        "post taa=$taaEnabled ssr=$ssrEnabled volumetrics=$volumetricsEnabled " +
            "decals=$decalsEnabled jitter=$jitterEnabled " +
            "objectVelocity=$objectVelocityEnabled dilation=$velocityDilationEnabled"
}

/** Per-frame inputs the presenter hands to the post stack. */
public data class PostFrameParams(
    public val camera: PbrCamera,
    public val aspect: Float,
    public val exposure: Float = 1f,
    /** Encode sRGB in the composite (UNORM swapchain targets). */
    public val encodeSrgb: Boolean = false,
)

/**
 * Depth unpack kernel: sampled hardware depth -> view-depth SSBO +
 * velocity image (xy camera-motion UV velocity, z view depth).
 * Bindings: 0 sampled depth, 1 depth SSBO (write), 2 velocity image
 * (write), 3 matrices SSBO (read: inverse current VP, previous VP,
 * GL-style NDC, column-major vec4 columns). Push: (width, height,
 * near, far).
 */
public object DepthUnpackShader {
    public const val DEPTH_IMAGE_BINDING: Int = 0
    public const val DEPTH_BUFFER_BINDING: Int = 1
    public const val VELOCITY_BINDING: Int = 2
    public const val MATRICES_BINDING: Int = 3
    public const val PUSH_CONSTANT_BYTES: Int = 16
    public const val MATRICES_BYTES: Int = 128

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            DEPTH_IMAGE_BINDING to DescriptorKind.COMBINED_TEXTURE_SAMPLER,
            DEPTH_BUFFER_BINDING to DescriptorKind.STORAGE_BUFFER,
            VELOCITY_BINDING to DescriptorKind.STORAGE_TEXTURE,
            MATRICES_BINDING to DescriptorKind.STORAGE_BUFFER,
        )

    public fun packPushConstants(
        width: Int,
        height: Int,
        near: Float,
        far: Float,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(width.toFloat())
        buffer.putFloat(height.toFloat())
        buffer.putFloat(near)
        buffer.putFloat(far)
        return buffer.array()
    }

    /** Matrices SSBO payload: inverse current VP then previous VP. */
    public fun packMatrices(
        inverseCurrentViewProjection: Mat4,
        previousViewProjection: Mat4,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(MATRICES_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (value in VertexPacking.matrixColumnMajor(inverseCurrentViewProjection)) {
            buffer.putFloat(value)
        }
        for (value in VertexPacking.matrixColumnMajor(previousViewProjection)) {
            buffer.putFloat(value)
        }
        return buffer.array()
    }

    @Suppress("LongMethod")
    public fun unpack(
        apiVersion: VulkanVersion = VulkanVersion(1, 0, 0),
        mergeObjectVelocity: Boolean = false,
    ): IntArray {
        val builder =
            ComputeShaderBuilder(apiVersion, PostKernelShape.LOCAL_X, PostKernelShape.LOCAL_Y)
        val depthImage = builder.sampledImage(DEPTH_IMAGE_BINDING, "depthImage")
        val depthBuffer =
            builder.bufferFloat(DEPTH_BUFFER_BINDING, "viewDepth", ComputeAccess.WRITE_ONLY)
        val velocity =
            builder.storageImage(
                VELOCITY_BINDING,
                "velocity",
                access = if (mergeObjectVelocity) ComputeAccess.READ_WRITE else ComputeAccess.WRITE_ONLY,
            )
        val matrices =
            builder.bufferStructVec4(
                MATRICES_BINDING,
                "matrices",
                fieldCount = 8,
                access = ComputeAccess.READ_ONLY,
            )
        builder.pushConstants(vec4Count = 1)
        builder.beginBody()
        val x = builder.globalIdComponent(0)
        val y = builder.globalIdComponent(1)
        val params = builder.pushVec4(0)
        val width = builder.floatToUint(builder.extract(params, 0))
        val height = builder.floatToUint(builder.extract(params, 1))
        val near = builder.extract(params, 2)
        val far = builder.extract(params, 3)
        builder.ifThen(builder.and(builder.uLess(x, width), builder.uLess(y, height))) {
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
            val uv = builder.fn.construct(builder.vec2Type, listOf(u, v))
            val hardwareDepth =
                builder.extract(builder.sampleImage(depthImage, uv), 0)
            val ndcZ =
                builder.fSub(
                    builder.fMul(hardwareDepth, builder.constFloat(2f)),
                    builder.constFloat(1f),
                )
            val viewDepth =
                builder.fDiv(
                    builder.fMul(builder.fMul(builder.constFloat(2f), near), far),
                    builder.fSub(
                        builder.fAdd(far, near),
                        builder.fMul(ndcZ, builder.fSub(far, near)),
                    ),
                )
            val index = builder.uAdd(builder.uMul(y, width), x)
            builder.storeElement(depthBuffer, index, viewDepth)

            // Reconstruct world, project with the previous VP.
            fun loadMatrix(firstField: Int): Int {
                val columns =
                    (0 until 4).map { column ->
                        builder.loadField(matrices, builder.constUint(0), firstField + column)
                    }
                return builder.fn.construct(builder.mat4Type, columns)
            }
            val inverseCurrent = loadMatrix(0)
            val previous = loadMatrix(4)
            val ndc =
                builder.vec4Of(
                    builder.fSub(builder.fMul(u, builder.constFloat(2f)), builder.constFloat(1f)),
                    builder.fSub(builder.constFloat(1f), builder.fMul(v, builder.constFloat(2f))),
                    ndcZ,
                    builder.constFloat(1f),
                )
            val world4 =
                builder.fn.matrixTimesVector(builder.vec4Type, inverseCurrent, ndc)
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
            val world =
                builder.vec4Of(
                    builder.fMul(builder.extract(world4, 0), invW),
                    builder.fMul(builder.extract(world4, 1), invW),
                    builder.fMul(builder.extract(world4, 2), invW),
                    builder.constFloat(1f),
                )
            val previousClip =
                builder.fn.matrixTimesVector(builder.vec4Type, previous, world)
            val previousW = builder.extract(previousClip, 3)
            val previousU =
                builder.fAdd(
                    builder.constFloat(0.5f),
                    builder.fMul(
                        builder.constFloat(0.5f),
                        builder.fDiv(builder.extract(previousClip, 0), previousW),
                    ),
                )
            val previousV =
                builder.fSub(
                    builder.constFloat(0.5f),
                    builder.fMul(
                        builder.constFloat(0.5f),
                        builder.fDiv(builder.extract(previousClip, 1), previousW),
                    ),
                )
            val valid = builder.fGreater(previousW, builder.constFloat(0.0001f))
            val velocityX =
                builder.selectFloat(valid, builder.fSub(u, previousU), builder.constFloat(0f))
            val velocityY =
                builder.selectFloat(valid, builder.fSub(v, previousV), builder.constFloat(0f))
            if (mergeObjectVelocity) {
                // Wave-9 merge: the velocity prepass already wrote
                // object texels (w in [0, 1]); background cleared to
                // the sentinel w = 2. Keep object xy/reactive, stamp
                // view depth into z for dilation/resolve; background
                // gets camera-motion velocity with reactive 0 so sky
                // still accumulates through camera moves.
                val existing = builder.imageRead(velocity, builder.imageCoordinate(x, y))
                val existingReactive = builder.extract(existing, 3)
                val isObject =
                    builder.fn.binary(
                        SpirvOp.F_ORD_LESS_THAN_EQUAL,
                        builder.boolType,
                        existingReactive,
                        builder.constFloat(1f),
                    )
                builder.imageWrite(
                    velocity,
                    builder.imageCoordinate(x, y),
                    builder.vec4Of(
                        builder.selectFloat(isObject, builder.extract(existing, 0), velocityX),
                        builder.selectFloat(isObject, builder.extract(existing, 1), velocityY),
                        viewDepth,
                        builder.selectFloat(isObject, existingReactive, builder.constFloat(0f)),
                    ),
                )
            } else {
                builder.imageWrite(
                    velocity,
                    builder.imageCoordinate(x, y),
                    builder.vec4Of(velocityX, velocityY, viewDepth, builder.constFloat(0f)),
                )
            }
        }
        return builder.finish()
    }
}

/**
 * Normal reconstruction from view depth (for SSR): cross of the
 * right/down neighbour tangents in view space, roughness from push.
 * Bindings: 0 depth SSBO (read), 1 normal image (write).
 * Push: (width, height, tanHalfFovY, aspect), (roughness, 0, 0, 0).
 */
public object NormalReconstructShader {
    public const val DEPTH_BINDING: Int = 0
    public const val NORMAL_BINDING: Int = 1
    public const val PUSH_CONSTANT_BYTES: Int = 32

    public fun bindings(): List<Pair<Int, DescriptorKind>> =
        listOf(
            DEPTH_BINDING to DescriptorKind.STORAGE_BUFFER,
            NORMAL_BINDING to DescriptorKind.STORAGE_TEXTURE,
        )

    @Suppress("LongParameterList")
    public fun packPushConstants(
        width: Int,
        height: Int,
        tanHalfFovY: Float,
        aspect: Float,
        roughness: Float,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(width.toFloat())
        buffer.putFloat(height.toFloat())
        buffer.putFloat(tanHalfFovY)
        buffer.putFloat(aspect)
        buffer.putFloat(roughness)
        buffer.putFloat(0f)
        buffer.putFloat(0f)
        buffer.putFloat(0f)
        return buffer.array()
    }

    public fun reconstruct(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val builder =
            ComputeShaderBuilder(apiVersion, PostKernelShape.LOCAL_X, PostKernelShape.LOCAL_Y)
        val depthBuffer = builder.bufferFloat(DEPTH_BINDING, "viewDepth", ComputeAccess.READ_ONLY)
        val normalImage =
            builder.storageImage(NORMAL_BINDING, "normals", access = ComputeAccess.WRITE_ONLY)
        builder.pushConstants(vec4Count = 2)
        builder.beginBody()
        val x = builder.globalIdComponent(0)
        val y = builder.globalIdComponent(1)
        val extent = builder.pushVec4(0)
        val params = builder.pushVec4(1)
        val width = builder.floatToUint(builder.extract(extent, 0))
        val height = builder.floatToUint(builder.extract(extent, 1))
        val tanHalfFovY = builder.extract(extent, 2)
        val aspect = builder.extract(extent, 3)
        val roughness = builder.extract(params, 0)
        builder.ifThen(builder.and(builder.uLess(x, width), builder.uLess(y, height))) {
            val widthFloat = builder.uintToFloat(width)
            val heightFloat = builder.uintToFloat(height)
            val tanHalfFovX = builder.fMul(tanHalfFovY, aspect)

            fun viewAt(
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
                return builder.vec3Of(
                    builder.fMul(
                        builder.fMul(
                            builder.fSub(builder.fMul(u, builder.constFloat(2f)), builder.constFloat(1f)),
                            tanHalfFovX,
                        ),
                        depth,
                    ),
                    builder.fMul(
                        builder.fMul(
                            builder.fSub(
                                builder.constFloat(1f),
                                builder.fMul(v, builder.constFloat(2f)),
                            ),
                            tanHalfFovY,
                        ),
                        depth,
                    ),
                    builder.fNeg(depth),
                )
            }
            val center = viewAt(x, y)
            val right = viewAt(builder.uAdd(x, builder.constUint(1)), y)
            val down = viewAt(x, builder.uAdd(y, builder.constUint(1)))
            val tangentRight = builder.vSub(builder.vec3Type, right, center)
            val tangentDown = builder.vSub(builder.vec3Type, down, center)
            val normal =
                builder.normalize3(
                    builder.extVec(builder.vec3Type, GlslStd450Ops.CROSS, tangentDown, tangentRight),
                )
            builder.imageWrite(
                normalImage,
                builder.imageCoordinate(x, y),
                builder.vec4Of(
                    builder.extract(normal, 0),
                    builder.extract(normal, 1),
                    builder.extract(normal, 2),
                    roughness,
                ),
            )
        }
        return builder.finish()
    }
}

/**
 * Fullscreen composite shaders: sample resolved HDR (+ SSR), ACES
 * tonemap, optional sRGB encode. Push: (exposure, encodeSrgb,
 * ssrStrength, 0). Bindings: 0 resolved, 1 SSR contribution.
 */
public object PostCompositeGraphics {
    public const val RESOLVED_BINDING: Int = 0
    public const val SSR_BINDING: Int = 1
    public const val PUSH_CONSTANT_BYTES: Int = 16

    public fun descriptorLayout(): DescriptorSetLayout =
        DescriptorSetLayout(
            listOf(
                DescriptorBinding(
                    RESOLVED_BINDING,
                    DescriptorKind.COMBINED_TEXTURE_SAMPLER,
                    stages = setOf(ShaderStage.FRAGMENT),
                ),
                DescriptorBinding(
                    SSR_BINDING,
                    DescriptorKind.COMBINED_TEXTURE_SAMPLER,
                    stages = setOf(ShaderStage.FRAGMENT),
                ),
            ),
        )

    public fun packPushConstants(
        exposure: Float,
        encodeSrgb: Boolean,
        ssrStrength: Float,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putFloat(exposure)
        buffer.putFloat(if (encodeSrgb) 1f else 0f)
        buffer.putFloat(ssrStrength)
        buffer.putFloat(0f)
        return buffer.array()
    }

    /** Clip = pos * scale - 1, pos in {0, 2}^2: overshoots to 3. */
    public const val FULLSCREEN_CLIP_SCALE: Float = 2f

    /**
     * CPU mirror of [vertex]: (clip, uv) for gl_VertexIndex 0..2.
     * The triangle must overshoot the viewport — clip corners
     * (-1, -1), (3, -1), (-1, 3) — so the viewport is fully
     * covered and uv interpolates over [0, 1] across it (vertex uv
     * reaches 2 at the overshoot corners). Clip = pos - 1 instead
     * would cover only the top-left half of the target: exactly
     * 2016 of 4096 pixel centers at 64x64 under Vulkan's top-left
     * fill rule (the diagonal is a bottom-right edge), which is
     * what the lavapipe native test caught.
     */
    public fun fullscreenVertex(index: Int): Pair<Vec2, Vec2> {
        require(index in 0..2) { "fullscreen triangle index $index out of range" }
        val posX = ((index shl 1) and 2).toFloat()
        val posY = (index and 2).toFloat()
        val clip =
            Vec2(posX * FULLSCREEN_CLIP_SCALE - 1f, posY * FULLSCREEN_CLIP_SCALE - 1f)
        // Vulkan clip y is down: uv (0, 0) at the top-left corner.
        return clip to Vec2(posX, posY)
    }

    /** Fullscreen triangle from gl_VertexIndex; uv in [0, 1] top-left. */
    public fun vertex(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        val floatType = module.typeFloat()
        val intType = module.typeInt()
        val vec2Type = module.typeVector(floatType, 2)
        val vec4Type = module.typeVector(floatType, 4)
        val vertexIndex = module.globalVariable(SpirvEnum.STORAGE_INPUT, intType, "gl_VertexIndex")
        module.decorate(vertexIndex, SpirvEnum.DECORATION_BUILT_IN, 42)
        val glPosition = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4Type, "gl_Position")
        module.decorate(glPosition, SpirvEnum.DECORATION_BUILT_IN, SpirvEnum.BUILT_IN_POSITION)
        val uvOut = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec2Type, "vUv")
        module.decorate(uvOut, SpirvEnum.DECORATION_LOCATION, 0)
        val function = module.function(VulkanShaders.ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_VERTEX,
            function.functionId,
            VulkanShaders.ENTRY_POINT,
            listOf(vertexIndex, glPosition, uvOut),
        )
        function.label()
        val index = function.load(intType, vertexIndex)
        // pos = ((index << 1) & 2, index & 2) in {0, 2}^2.
        val shifted = function.binary(SpirvOp.SHIFT_LEFT_LOGICAL, intType, index, module.constantInt(1))
        val posXInt = function.binary(SpirvOp.BITWISE_AND, intType, shifted, module.constantInt(2))
        val posYInt = function.binary(SpirvOp.BITWISE_AND, intType, index, module.constantInt(2))
        val posX = function.result(SpirvOp.CONVERT_S_TO_F, floatType, posXInt)
        val posY = function.result(SpirvOp.CONVERT_S_TO_F, floatType, posYInt)
        // Overshoot: clip = pos * 2 - 1 in {-1, 3} (see
        // fullscreenVertex); pos - 1 would cover half the target.
        val clipX =
            function.fSub(
                floatType,
                function.fMul(floatType, posX, module.constantFloat(FULLSCREEN_CLIP_SCALE)),
                module.constantFloat(1f),
            )
        val clipY =
            function.fSub(
                floatType,
                function.fMul(floatType, posY, module.constantFloat(FULLSCREEN_CLIP_SCALE)),
                module.constantFloat(1f),
            )
        function.store(
            glPosition,
            function.construct(
                vec4Type,
                listOf(clipX, clipY, module.constantFloat(0f), module.constantFloat(1f)),
            ),
        )
        // uv = pos: interpolates over [0, 1] across the viewport,
        // (0, 0) top-left (Vulkan clip y is down).
        function.store(uvOut, function.construct(vec2Type, listOf(posX, posY)))
        function.returnVoid()
        function.finish()
        return module.build()
    }

    @Suppress("LongMethod")
    public fun fragment(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        val floatType = module.typeFloat()
        val boolType = module.typeBool()
        val vec2Type = module.typeVector(floatType, 2)
        val vec3Type = module.typeVector(floatType, 3)
        val vec4Type = module.typeVector(floatType, 4)
        val uvIn = module.globalVariable(SpirvEnum.STORAGE_INPUT, vec2Type, "vUv")
        module.decorate(uvIn, SpirvEnum.DECORATION_LOCATION, 0)
        val resolved =
            module.globalVariable(
                SpirvEnum.STORAGE_UNIFORM_CONSTANT,
                module.typeSampledImage2D(),
                "resolved",
            )
        module.decorate(resolved, SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(resolved, SpirvEnum.DECORATION_BINDING, RESOLVED_BINDING)
        val ssr =
            module.globalVariable(
                SpirvEnum.STORAGE_UNIFORM_CONSTANT,
                module.typeSampledImage2D(),
                "ssr",
            )
        module.decorate(ssr, SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(ssr, SpirvEnum.DECORATION_BINDING, SSR_BINDING)
        val pushArray = module.typeArray(vec4Type, module.constantInt(1))
        module.decorate(pushArray, ComputeDecorations.ARRAY_STRIDE, 16)
        val pushStruct = module.typeStruct(listOf(pushArray))
        module.decorate(pushStruct, SpirvEnum.DECORATION_BLOCK)
        module.memberDecorate(pushStruct, 0, SpirvEnum.DECORATION_OFFSET, 0)
        val push = module.globalVariable(SpirvEnum.STORAGE_PUSH_CONSTANT, pushStruct, "push")
        val outColor = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4Type, "fragColor")
        module.decorate(outColor, SpirvEnum.DECORATION_LOCATION, 0)
        val function = module.function(VulkanShaders.ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_FRAGMENT,
            function.functionId,
            VulkanShaders.ENTRY_POINT,
            listOf(uvIn, resolved, ssr, push, outColor),
        )
        module.executionMode(function.functionId, SpirvEnum.MODE_ORIGIN_UPPER_LEFT)
        function.label()
        val uv = function.load(vec2Type, uvIn)
        val pushPointerType = module.typePointer(SpirvEnum.STORAGE_PUSH_CONSTANT, vec4Type)
        val pushPointer =
            function.accessChain(
                pushPointerType,
                push,
                listOf(module.constantInt(0), module.constantInt(0)),
            )
        val params = function.load(vec4Type, pushPointer)
        val exposure = function.extract(floatType, params, 0)
        val encodeSrgb = function.extract(floatType, params, 1)
        val ssrStrength = function.extract(floatType, params, 2)
        val resolvedTexel =
            function.sampleImplicitLod(vec4Type, function.load(module.typeSampledImage2D(), resolved), uv)
        val ssrTexel =
            function.sampleImplicitLod(vec4Type, function.load(module.typeSampledImage2D(), ssr), uv)

        fun component(
            vector: Int,
            index: Int,
        ): Int = function.extract(floatType, vector, index)
        var color =
            function.construct(
                vec3Type,
                listOf(component(resolvedTexel, 0), component(resolvedTexel, 1), component(resolvedTexel, 2)),
            )
        val ssrColor =
            function.construct(
                vec3Type,
                listOf(component(ssrTexel, 0), component(ssrTexel, 1), component(ssrTexel, 2)),
            )
        color =
            function.fAdd(
                vec3Type,
                color,
                function.vectorTimesScalar(vec3Type, ssrColor, ssrStrength),
            )
        color = function.vectorTimesScalar(vec3Type, color, exposure)
        // ACES approximation, same curve as the GL PBR fragment.
        val glsl = module.importGlslStd450()

        fun acesChannel(value: Int): Int {
            val numerator =
                function.fMul(
                    floatType,
                    value,
                    function.fAdd(
                        floatType,
                        function.fMul(floatType, module.constantFloat(2.51f), value),
                        module.constantFloat(0.03f),
                    ),
                )
            val denominator =
                function.fAdd(
                    floatType,
                    function.fMul(
                        floatType,
                        value,
                        function.fAdd(
                            floatType,
                            function.fMul(floatType, module.constantFloat(2.43f), value),
                            module.constantFloat(0.59f),
                        ),
                    ),
                    module.constantFloat(0.14f),
                )
            return function.extInst(
                floatType,
                glsl,
                GlslStd450Ops.F_CLAMP,
                function.fDiv(floatType, numerator, denominator),
                module.constantFloat(0f),
                module.constantFloat(1f),
            )
        }
        val tonemapped =
            function.construct(
                vec3Type,
                listOf(
                    acesChannel(component(color, 0)),
                    acesChannel(component(color, 1)),
                    acesChannel(component(color, 2)),
                ),
            )

        fun srgbChannel(value: Int): Int {
            val linear = function.fMul(floatType, value, module.constantFloat(12.92f))
            val gamma =
                function.fSub(
                    floatType,
                    function.fMul(
                        floatType,
                        module.constantFloat(1.055f),
                        function.extInst(
                            floatType,
                            glsl,
                            GlslStd450Ops.POW,
                            value,
                            module.constantFloat(1f / 2.4f),
                        ),
                    ),
                    module.constantFloat(0.055f),
                )
            val above =
                function.fOrdGreaterThan(boolType, value, module.constantFloat(0.0031308f))
            return function.select(floatType, above, gamma, linear)
        }
        val encoded =
            function.construct(
                vec3Type,
                listOf(
                    srgbChannel(component(tonemapped, 0)),
                    srgbChannel(component(tonemapped, 1)),
                    srgbChannel(component(tonemapped, 2)),
                ),
            )
        val shouldEncode =
            function.fOrdGreaterThan(boolType, encodeSrgb, module.constantFloat(0.5f))
        val finalColor = function.select(vec3Type, shouldEncode, encoded, tonemapped)
        function.store(
            outColor,
            function.construct(
                vec4Type,
                listOf(
                    component(finalColor, 0),
                    component(finalColor, 1),
                    component(finalColor, 2),
                    module.constantFloat(1f),
                ),
            ),
        )
        function.returnVoid()
        function.finish()
        return module.build()
    }
}

/**
 * Owned post stack for one extent. The presenter renders into
 * [hdrTarget], calls [record] with the frame's depth target, then
 * begins rendering into the swapchain and calls
 * [recordCompositeDraw]. Recreate on resize (the presenter already
 * waits idle there).
 */
@Suppress("LongParameterList", "TooManyFunctions")
public class VulkanPostStack private constructor(
    private val backend: VulkanBackend,
    public val width: Int,
    public val height: Int,
    public val settings: PostStackSettings,
    public val slots: Int,
    public val hdrTarget: VulkanImage,
    private val scratch: List<VulkanImage>,
    private val history: List<VulkanImage>,
    private val velocityImage: VulkanImage,
    private val ssrImage: VulkanImage,
    private val normalImage: VulkanImage,
    private val depthBuffer: VulkanBuffer,
    private val hiZBuffer: VulkanBuffer,
    private val hiZLayout: HiZPyramidLayout,
    private val froxelBuffer: VulkanBuffer?,
    private val froxelIntegratedBuffer: VulkanBuffer?,
    private val volumeBuffer: VulkanBuffer?,
    private val volumetricLightBuffer: VulkanBuffer?,
    private val decalBuffer: VulkanBuffer?,
    private val matricesBuffers: List<VulkanBuffer>,
    private val sampler: VulkanSampler,
    private val depthSampler: VulkanSampler,
    private val depthUnpackPass: VulkanComputePass,
    private val normalPass: VulkanComputePass?,
    private val taaPass: VulkanComputePass?,
    private val ssrPass: VulkanComputePass?,
    private val hiZPass: VulkanComputePass?,
    private val froxelInjectPass: VulkanComputePass?,
    private val froxelIntegratePass: VulkanComputePass?,
    private val froxelCompositePass: VulkanComputePass?,
    private val decalPass: VulkanComputePass?,
    private val compositeVertex: VulkanShaderModule,
    private val compositeFragment: VulkanShaderModule,
    private val compositeSetLayout: VulkanDescriptorSetLayout,
    private val compositeLayout: VulkanPipelineLayout,
    private val compositePool: VulkanDescriptorPool,
    private val compositeSets: List<Long>,
    /** Object-velocity prepass, null when disabled or rejected. */
    public val velocityPrepass: VulkanVelocityPrepass? = null,
    /** Exact reason object velocity fell back to camera-only. */
    public val velocityFallbackReason: String? = null,
    private val dilatedVelocityImage: VulkanImage? = null,
    private val dilatedIdImage: VulkanImage? = null,
    private val historyIdImages: List<VulkanImage> = emptyList(),
    private val dilationPass: VulkanComputePass? = null,
    private val objectTaaPass: VulkanComputePass? = null,
    private val mergeUnpackPass: VulkanComputePass? = null,
) : AutoCloseable {
    private var closed: Boolean = false
    private var historyParity: Int = 0
    private var historyValid: Boolean = false
    private var previousViewProjection: Mat4? = null
    private var resolvedImage: VulkanImage = hdrTarget
    private var velocityRecordedThisFrame: Boolean = false

    /** True when object velocity + object-aware TAA will run. */
    public val objectVelocityActive: Boolean
        get() = velocityPrepass != null && objectTaaPass != null && mergeUnpackPass != null

    /** Velocity mode actually in use this stack, for honest reports. */
    public val velocityMode: VelocityMode
        get() =
            when {
                !settings.taaEnabled -> VelocityMode.NO_TAA
                objectVelocityActive -> VelocityMode.OBJECT_VELOCITY
                else -> VelocityMode.CAMERA_ONLY
            }
    private val compositePipelines: MutableMap<String, VulkanGraphicsPipeline> = mutableMapOf()

    public var framesRecorded: Long = 0
        private set

    /** Image the composite samples after the last [record]. */
    public val currentResolvedImage: VulkanImage
        get() = resolvedImage

    /** Jitter offset in pixels for [frameIndex] (Halton 2,3). */
    public fun jitterPixels(frameIndex: Long): Vec2 {
        if (!settings.taaEnabled || !settings.jitterEnabled) return Vec2.ZERO
        val (x, y) = TaaSettings.jitterOffset(frameIndex.toInt())
        return Vec2(x, y)
    }

    /** Jitter in GL NDC for the scene view-projection. */
    public fun jitterNdc(frameIndex: Long): Vec2 {
        val pixels = jitterPixels(frameIndex)
        return Vec2(pixels.x * 2f / width, pixels.y * 2f / height)
    }

    /**
     * Records the object-velocity prepass for [slot] from [plan].
     * Call before the opaque pass (outside any rendering scope);
     * [drawInstances] records instance draws in plan order. Returns
     * false when object velocity is inactive (camera-only fallback),
     * in which case nothing was recorded and the caller just renders
     * opaque as before.
     */
    public fun recordVelocityPrepass(
        commandBuffer: VkCommandBuffer,
        slot: Int,
        plan: VelocityPassPlan,
        dynamicRendering: Boolean,
        drawInstances: (VulkanGraphicsPipeline) -> Unit,
    ): Boolean {
        check(!closed) { "post stack closed" }
        val prepass = velocityPrepass ?: return false
        if (!objectVelocityActive) return false
        prepass.record(commandBuffer, slot, plan, dynamicRendering, drawInstances)
        velocityRecordedThisFrame = true
        return true
    }

    /**
     * Records the enabled passes. On entry [hdrTarget] is in
     * COLOR_ATTACHMENT_OPTIMAL and [depthTarget] in
     * DEPTH_STENCIL_ATTACHMENT_OPTIMAL; on exit depth is in
     * SHADER_READ_ONLY_OPTIMAL and the resolved image is ready to
     * sample. [slot] is the presenter's frame-in-flight slot.
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    public fun record(
        commandBuffer: VkCommandBuffer,
        slot: Int,
        depthTarget: VulkanImage,
        params: PostFrameParams,
    ) {
        check(!closed) { "post stack closed" }
        require(slot in 0 until slots) { "slot $slot out of range" }
        val camera = params.camera
        val viewProjection = camera.viewProjection(params.aspect)
        val inverseViewProjection = Mat4Ops.inverse(viewProjection)
        backend.writeBuffer(
            matricesBuffers[slot],
            0,
            DepthUnpackShader.packMatrices(
                inverseViewProjection,
                previousViewProjection ?: viewProjection,
            ),
        )
        val (groupsX, groupsY) = PostKernelShape.groups(width, height)
        // Depth -> view depth SSBO + velocity.
        // Depth is sampled by the compute unpack, so the barrier's
        // destination stage is compute, not fragment.
        depthTarget.transitionPlanned(
            commandBuffer,
            ImageBarrierPlan(
                oldLayout = depthTarget.layout,
                newLayout = VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                srcStageMask =
                    VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT or
                        VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                dstStageMask = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                srcAccessMask = VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                dstAccessMask = VK10.VK_ACCESS_SHADER_READ_BIT,
            ),
        )
        val useObjectVelocity = objectVelocityActive && velocityRecordedThisFrame
        velocityRecordedThisFrame = false
        val unpackPass = if (useObjectVelocity) mergeUnpackPass!! else depthUnpackPass
        val activeVelocityImage =
            if (useObjectVelocity) velocityPrepass!!.velocityImage else velocityImage
        unpackPass.writeSampledImage(
            slot,
            DepthUnpackShader.DEPTH_IMAGE_BINDING,
            depthTarget,
            depthSampler,
        )
        unpackPass.writeBuffer(slot, DepthUnpackShader.DEPTH_BUFFER_BINDING, depthBuffer)
        unpackPass.writeStorageImage(slot, DepthUnpackShader.VELOCITY_BINDING, activeVelocityImage)
        unpackPass.writeBuffer(slot, DepthUnpackShader.MATRICES_BINDING, matricesBuffers[slot])
        activeVelocityImage.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
        unpackPass.recordDispatch(
            commandBuffer,
            slot,
            groupsX,
            groupsY,
            pushBytes =
                DepthUnpackShader.packPushConstants(width, height, camera.near, camera.far),
        )
        ComputeSync.computeToCompute(commandBuffer)
        // Tile dilation: foreground velocity/id wins its 8x8 tile so
        // disoccluded background pixels reproject with the occluder.
        var resolveVelocityImage = activeVelocityImage
        var resolveIdImage: VulkanImage? = if (useObjectVelocity) velocityPrepass!!.idImage else null
        if (useObjectVelocity &&
            settings.velocityDilationEnabled &&
            dilationPass != null &&
            dilatedVelocityImage != null &&
            dilatedIdImage != null
        ) {
            dilatedVelocityImage.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
            dilatedIdImage.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
            velocityPrepass!!.idImage.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
            dilationPass.writeStorageImage(
                slot,
                VelocityDilationShader.VELOCITY_IN_BINDING,
                activeVelocityImage,
            )
            dilationPass.writeStorageImage(
                slot,
                VelocityDilationShader.ID_IN_BINDING,
                velocityPrepass!!.idImage,
            )
            dilationPass.writeStorageImage(
                slot,
                VelocityDilationShader.VELOCITY_OUT_BINDING,
                dilatedVelocityImage,
            )
            dilationPass.writeStorageImage(
                slot,
                VelocityDilationShader.ID_OUT_BINDING,
                dilatedIdImage,
            )
            val (dilateGroupsX, dilateGroupsY) = VelocityDispatch.dilationGroups(width, height)
            dilationPass.recordDispatch(
                commandBuffer,
                slot,
                dilateGroupsX,
                dilateGroupsY,
                pushBytes = VelocityDilationShader.packPushConstants(width, height),
            )
            ComputeSync.computeToCompute(commandBuffer)
            resolveVelocityImage = dilatedVelocityImage
            resolveIdImage = dilatedIdImage
        }
        hdrTarget.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
        var current = hdrTarget
        var scratchIndex = 0
        // Decals.
        if (settings.decalsEnabled && decalPass != null && decalBuffer != null) {
            val target = scratch[scratchIndex % scratch.size]
            scratchIndex++
            target.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
            decalPass.writeStorageImage(slot, DecalShader.COLOR_BINDING, current)
            decalPass.writeBuffer(slot, DecalShader.DEPTH_BINDING, depthBuffer)
            decalPass.writeBuffer(slot, DecalShader.DECALS_BINDING, decalBuffer)
            decalPass.writeStorageImage(slot, DecalShader.OUTPUT_BINDING, target)
            decalPass.recordDispatch(
                commandBuffer,
                slot,
                groupsX,
                groupsY,
                pushBytes =
                    DecalShader.packPushConstants(
                        width,
                        height,
                        settings.decalStack.size,
                        camera.near,
                        camera.far,
                        inverseViewProjection,
                    ),
            )
            ComputeSync.computeToCompute(commandBuffer)
            current = target
        }
        // Froxel volumetrics.
        if (settings.volumetricsEnabled &&
            froxelInjectPass != null &&
            froxelIntegratePass != null &&
            froxelCompositePass != null &&
            froxelBuffer != null &&
            froxelIntegratedBuffer != null &&
            volumeBuffer != null &&
            volumetricLightBuffer != null
        ) {
            val config = settings.froxelConfig
            froxelInjectPass.writeBuffer(slot, FroxelInjectShader.VOLUMES_BINDING, volumeBuffer)
            froxelInjectPass.writeBuffer(
                slot,
                FroxelInjectShader.LIGHTS_BINDING,
                volumetricLightBuffer,
            )
            froxelInjectPass.writeBuffer(slot, FroxelInjectShader.FROXELS_BINDING, froxelBuffer)
            froxelInjectPass.recordDispatch(
                commandBuffer,
                slot,
                groupsX = ComputeDispatch.groups1d(config.froxelCount, FroxelInjectShader.LOCAL_SIZE),
                pushBytes =
                    FroxelInjectShader.packPushConstants(
                        config = config,
                        anisotropyG = settings.froxelAnisotropyG,
                        volumeCount = settings.densityVolumes.size,
                        lightCount = settings.volumetricLights.size,
                        cameraPosition = camera.position,
                        inverseViewProjection = inverseViewProjection,
                    ),
            )
            ComputeSync.computeWriteToComputeRead(commandBuffer, froxelBuffer)
            froxelIntegratePass.writeBuffer(
                slot,
                FroxelIntegrateShader.FROXELS_BINDING,
                froxelBuffer,
            )
            froxelIntegratePass.writeBuffer(
                slot,
                FroxelIntegrateShader.INTEGRATED_BINDING,
                froxelIntegratedBuffer,
            )
            froxelIntegratePass.recordDispatch(
                commandBuffer,
                slot,
                groupsX =
                    ComputeDispatch.groups1d(
                        config.tilesX * config.tilesY,
                        FroxelIntegrateShader.LOCAL_SIZE,
                    ),
                pushBytes = FroxelIntegrateShader.packPushConstants(config),
            )
            ComputeSync.computeWriteToComputeRead(commandBuffer, froxelIntegratedBuffer)
            val target = scratch[scratchIndex % scratch.size]
            scratchIndex++
            target.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
            froxelCompositePass.writeStorageImage(slot, FroxelCompositeShader.COLOR_BINDING, current)
            froxelCompositePass.writeBuffer(slot, FroxelCompositeShader.DEPTH_BINDING, depthBuffer)
            froxelCompositePass.writeBuffer(
                slot,
                FroxelCompositeShader.INTEGRATED_BINDING,
                froxelIntegratedBuffer,
            )
            froxelCompositePass.writeStorageImage(
                slot,
                FroxelCompositeShader.OUTPUT_BINDING,
                target,
            )
            froxelCompositePass.recordDispatch(
                commandBuffer,
                slot,
                groupsX,
                groupsY,
                pushBytes =
                    FroxelCompositeShader.packPushConstants(
                        width,
                        height,
                        config,
                        settings.volumetricIntensity,
                    ),
            )
            ComputeSync.computeToCompute(commandBuffer)
            current = target
        }
        // SSR from the lit HDR (pre-TAA) + reconstructed normals + Hi-Z.
        if (settings.ssrEnabled && ssrPass != null && hiZPass != null && normalPass != null) {
            // Seed pyramid level 0 from the depth SSBO.
            recordBufferCopy(commandBuffer, depthBuffer, hiZBuffer, width.toLong() * height * 4L)
            ComputeSync.bufferBarrier(
                commandBuffer,
                hiZBuffer,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            )
            hiZPass.writeBuffer(slot, HiZBuildShader.PYRAMID_BINDING, hiZBuffer)
            for (level in 1 until hiZLayout.levelCount) {
                val destination = hiZLayout.levels[level]
                val (levelGroupsX, levelGroupsY) =
                    PostKernelShape.groups(destination.width, destination.height)
                hiZPass.recordDispatch(
                    commandBuffer,
                    slot,
                    levelGroupsX,
                    levelGroupsY,
                    pushBytes =
                        HiZBuildShader.packPushConstants(
                            hiZLayout.levels[level - 1],
                            destination,
                        ),
                )
                ComputeSync.computeWriteToComputeRead(commandBuffer, hiZBuffer)
            }
            normalImage.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
            normalPass.writeBuffer(slot, NormalReconstructShader.DEPTH_BINDING, depthBuffer)
            normalPass.writeStorageImage(slot, NormalReconstructShader.NORMAL_BINDING, normalImage)
            normalPass.recordDispatch(
                commandBuffer,
                slot,
                groupsX,
                groupsY,
                pushBytes =
                    NormalReconstructShader.packPushConstants(
                        width,
                        height,
                        tan(camera.fovYRadians * 0.5f),
                        params.aspect,
                        settings.ssrRoughness,
                    ),
            )
            ComputeSync.computeToCompute(commandBuffer)
            ssrImage.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
            ssrPass.writeStorageImage(slot, SsrShader.COLOR_BINDING, current)
            ssrPass.writeBuffer(slot, SsrShader.DEPTH_BINDING, depthBuffer)
            ssrPass.writeStorageImage(slot, SsrShader.NORMAL_BINDING, normalImage)
            ssrPass.writeBuffer(slot, SsrShader.HIZ_BINDING, hiZBuffer)
            ssrPass.writeStorageImage(slot, SsrShader.OUTPUT_BINDING, ssrImage)
            ssrPass.recordDispatch(
                commandBuffer,
                slot,
                groupsX,
                groupsY,
                pushBytes =
                    SsrShader.packPushConstants(
                        width = width,
                        height = height,
                        tanHalfFovY = tan(camera.fovYRadians * 0.5f),
                        aspect = params.aspect,
                        settings = settings.ssrSettings,
                        hiZCoarse = hiZLayout.coarseLevel(2),
                    ),
            )
            ssrImage.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
            ComputeSync.memoryBarrier(
                commandBuffer,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT,
            )
        }
        // TAA resolve into the next history image. Object-aware when
        // the prepass ran: history texels whose object id differs are
        // rejected outright, and the id history ping-pongs alongside
        // the colour history.
        if (settings.taaEnabled && taaPass != null) {
            val historyIn = history[historyParity]
            val historyOut = history[1 - historyParity]
            historyIn.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
            historyOut.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
            if (useObjectVelocity &&
                objectTaaPass != null &&
                resolveIdImage != null &&
                historyIdImages.size == 2
            ) {
                val historyIdIn = historyIdImages[historyParity]
                val historyIdOut = historyIdImages[1 - historyParity]
                historyIdIn.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
                historyIdOut.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
                objectTaaPass.writeStorageImage(
                    slot,
                    ObjectTaaResolveShader.CURRENT_BINDING,
                    current,
                )
                objectTaaPass.writeStorageImage(
                    slot,
                    ObjectTaaResolveShader.HISTORY_BINDING,
                    historyIn,
                )
                objectTaaPass.writeStorageImage(
                    slot,
                    ObjectTaaResolveShader.VELOCITY_BINDING,
                    resolveVelocityImage,
                )
                objectTaaPass.writeStorageImage(
                    slot,
                    ObjectTaaResolveShader.CURRENT_ID_BINDING,
                    resolveIdImage,
                )
                objectTaaPass.writeStorageImage(
                    slot,
                    ObjectTaaResolveShader.HISTORY_ID_BINDING,
                    historyIdIn,
                )
                objectTaaPass.writeStorageImage(
                    slot,
                    ObjectTaaResolveShader.OUTPUT_BINDING,
                    historyOut,
                )
                objectTaaPass.recordDispatch(
                    commandBuffer,
                    slot,
                    groupsX,
                    groupsY,
                    pushBytes =
                        ObjectTaaResolveShader.packPushConstants(
                            width,
                            height,
                            settings.historyWeight,
                            resetHistory = !historyValid,
                        ),
                )
                // The resolve does not write id history; copy the
                // current (dilated) id into the history slot so the
                // next frame compares against this frame's objects.
                recordImageCopy(commandBuffer, resolveIdImage, historyIdOut)
            } else {
                taaPass.writeStorageImage(slot, TaaResolveShader.CURRENT_BINDING, current)
                taaPass.writeStorageImage(slot, TaaResolveShader.HISTORY_BINDING, historyIn)
                taaPass.writeStorageImage(
                    slot,
                    TaaResolveShader.VELOCITY_BINDING,
                    resolveVelocityImage,
                )
                taaPass.writeStorageImage(slot, TaaResolveShader.OUTPUT_BINDING, historyOut)
                taaPass.recordDispatch(
                    commandBuffer,
                    slot,
                    groupsX,
                    groupsY,
                    pushBytes =
                        TaaResolveShader.packPushConstants(
                            width,
                            height,
                            settings.historyWeight,
                            resetHistory = !historyValid,
                        ),
                )
            }
            historyOut.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
            ComputeSync.memoryBarrier(
                commandBuffer,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT,
            )
            resolvedImage = historyOut
            historyParity = 1 - historyParity
            historyValid = true
        } else {
            current.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
            resolvedImage = current
        }
        if (!settings.ssrEnabled) {
            ssrImage.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
        }
        previousViewProjection = viewProjection
        framesRecorded++
    }

    /** Copies one extent-sized RGBA16F image into another (id history). */
    private fun recordImageCopy(
        commandBuffer: VkCommandBuffer,
        source: VulkanImage,
        destination: VulkanImage,
    ) {
        source.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
        destination.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
        org.lwjgl.system.MemoryStack.stackPush().use { stack ->
            val region =
                org.lwjgl.vulkan.VkImageCopy
                    .calloc(1, stack)
            region
                .srcSubresource()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .mipLevel(0)
                .baseArrayLayer(0)
                .layerCount(1)
            region
                .dstSubresource()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .mipLevel(0)
                .baseArrayLayer(0)
                .layerCount(1)
            region
                .extent()
                .width(width)
                .height(height)
                .depth(1)
            VK10.vkCmdCopyImage(
                commandBuffer,
                source.handle,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                destination.handle,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                region,
            )
        }
        destination.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
        source.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
    }

    private fun recordBufferCopy(
        commandBuffer: VkCommandBuffer,
        source: VulkanBuffer,
        destination: VulkanBuffer,
        sizeBytes: Long,
    ) {
        org.lwjgl.system.MemoryStack.stackPush().use { stack ->
            val region =
                org.lwjgl.vulkan.VkBufferCopy
                    .calloc(1, stack)
                    .srcOffset(0)
                    .dstOffset(0)
                    .size(sizeBytes)
            VK10.vkCmdCopyBuffer(commandBuffer, source.handle, destination.handle, region)
        }
    }

    /**
     * Composite pipeline for one swapchain target shape; cached.
     * Caller owns the begin/end rendering around
     * [recordCompositeDraw].
     */
    public fun compositePipeline(
        colorFormat: Int,
        dynamicRendering: Boolean,
        renderPass: VulkanRenderPass? = null,
    ): VulkanGraphicsPipeline {
        val key = "$colorFormat/$dynamicRendering/${renderPass?.handle ?: 0}"
        return compositePipelines.getOrPut(key) {
            VulkanPipelines.createGraphics(
                backend = backend,
                vertexShader = compositeVertex,
                fragmentShader = compositeFragment,
                layout = compositeLayout,
                config =
                    VulkanGraphicsPipelineConfig(
                        vertexLayout = null,
                        raster = RasterState(cullMode = CullMode.NONE),
                        depthStencil =
                            DepthStencilState(depthTest = false, depthWrite = false),
                        blend = BlendState.OPAQUE,
                        colorFormats = listOf(colorFormat),
                        depthFormat = null,
                        dynamicRendering = dynamicRendering,
                    ),
                renderPass = renderPass,
            )
        }
    }

    /** Binds composite pipeline + descriptors and draws the triangle. */
    public fun recordCompositeDraw(
        commandBuffer: VkCommandBuffer,
        slot: Int,
        pipeline: VulkanGraphicsPipeline,
        params: PostFrameParams,
    ) {
        check(!closed) { "post stack closed" }
        require(slot in 0 until slots) { "slot $slot out of range" }
        val set = compositeSets[slot]
        compositePool.writeCombinedImageSampler(
            set,
            PostCompositeGraphics.RESOLVED_BINDING,
            resolvedImage.view,
            sampler.handle,
        )
        compositePool.writeCombinedImageSampler(
            set,
            PostCompositeGraphics.SSR_BINDING,
            ssrImage.view,
            sampler.handle,
        )
        pipeline.bind(commandBuffer)
        pipeline.bindDescriptorSet(commandBuffer, set)
        pipeline.pushConstants(
            commandBuffer,
            setOf(ShaderStage.FRAGMENT),
            0,
            PostCompositeGraphics.packPushConstants(
                exposure = params.exposure,
                encodeSrgb = params.encodeSrgb,
                ssrStrength = if (settings.ssrEnabled) settings.ssrStrength else 0f,
            ),
        )
        VK10.vkCmdDraw(commandBuffer, 3, 1, 0, 0)
    }

    /** Invalidates TAA history (scene cut, teleport, resize). */
    public fun resetHistory() {
        historyValid = false
        previousViewProjection = null
    }

    public fun describe(): String =
        "postStack ${width}x$height slots=$slots frames=$framesRecorded ${settings.describe()} " +
            "velocityMode=$velocityMode" +
            (velocityFallbackReason?.let { " velocityFallback=$it" } ?: "") +
            (velocityPrepass?.let { " ${it.describe()}" } ?: "")

    override fun close() {
        if (closed) return
        closed = true
        compositePipelines.values.forEach { it.close() }
        compositePool.close()
        compositeLayout.close()
        compositeSetLayout.close()
        compositeFragment.close()
        compositeVertex.close()
        listOfNotNull(
            depthUnpackPass,
            mergeUnpackPass,
            dilationPass,
            objectTaaPass,
            normalPass,
            taaPass,
            ssrPass,
            hiZPass,
            froxelInjectPass,
            froxelIntegratePass,
            froxelCompositePass,
            decalPass,
        ).forEach { it.close() }
        sampler.close()
        depthSampler.close()
        matricesBuffers.forEach { backend.destroyBuffer(it) }
        listOfNotNull(
            decalBuffer,
            volumetricLightBuffer,
            volumeBuffer,
            froxelIntegratedBuffer,
            froxelBuffer,
        ).forEach { backend.destroyBuffer(it) }
        backend.destroyBuffer(hiZBuffer)
        backend.destroyBuffer(depthBuffer)
        velocityPrepass?.close()
        historyIdImages.forEach { it.close() }
        dilatedIdImage?.close()
        dilatedVelocityImage?.close()
        normalImage.close()
        ssrImage.close()
        velocityImage.close()
        history.forEach { it.close() }
        scratch.forEach { it.close() }
        hdrTarget.close()
    }

    public companion object {
        public const val HDR_FORMAT: Int = VK10.VK_FORMAT_R16G16B16A16_SFLOAT

        /**
         * Creates the stack, or null + exact driver failure. Only a
         * VulkanCallException becomes a fallback; anything else is a
         * programming error and propagates.
         */
        public fun createOrNull(
            backend: VulkanBackend,
            width: Int,
            height: Int,
            settings: PostStackSettings,
            slots: Int,
        ): Pair<VulkanPostStack?, String?> =
            try {
                create(backend, width, height, settings, slots) to null
            } catch (failure: VulkanCallException) {
                null to
                    "post stack unavailable: ${failure.operation} " +
                    "result=${failure.result} (${VulkanMapping.resultName(failure.result)}) " +
                    "on '${backend.deviceInfo.name}'"
            }

        @Suppress("LongMethod", "CyclomaticComplexMethod")
        public fun create(
            backend: VulkanBackend,
            width: Int,
            height: Int,
            settings: PostStackSettings,
            slots: Int,
        ): VulkanPostStack {
            require(width > 0 && height > 0) { "extent must be positive" }
            require(slots > 0) { "slots must be positive" }
            val apiVersion = backend.features.apiVersion
            val created = mutableListOf<AutoCloseable>()
            val buffers = mutableListOf<VulkanBuffer>()

            fun <T : AutoCloseable> track(resource: T): T {
                created += resource
                return resource
            }

            fun buffer(
                sizeBytes: Long,
                usage: Set<BufferUsage>,
                label: String,
            ): VulkanBuffer {
                val createdBuffer =
                    backend.createBuffer(
                        maxOf(sizeBytes, 16L),
                        usage,
                        MemoryKind.HOST_COHERENT,
                        label,
                    )
                buffers += createdBuffer
                return createdBuffer
            }

            fun image(
                label: String,
                usage: Int,
            ): VulkanImage = track(VulkanImages.create(backend, width, height, HDR_FORMAT, usage, label))
            try {
                val hdr =
                    image(
                        "post-hdr",
                        VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT or
                            VK10.VK_IMAGE_USAGE_STORAGE_BIT or
                            VK10.VK_IMAGE_USAGE_SAMPLED_BIT or
                            VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                    )
                val scratch =
                    List(2) { index ->
                        image(
                            "post-scratch-$index",
                            VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
                        )
                    }
                val history =
                    List(2) { index ->
                        image(
                            "post-history-$index",
                            VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
                        )
                    }
                val velocity = image("post-velocity", VK10.VK_IMAGE_USAGE_STORAGE_BIT)
                val ssr =
                    image(
                        "post-ssr",
                        VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
                    )
                val normal = image("post-normal", VK10.VK_IMAGE_USAGE_STORAGE_BIT)
                // Wave-9 object velocity: prepass + dilated targets +
                // id history. A rejected prepass is a declared
                // camera-only fallback, not a stack failure.
                val wantObjectVelocity = settings.taaEnabled && settings.objectVelocityEnabled
                val (velocityPrepass, velocityReason) =
                    if (wantObjectVelocity) {
                        VulkanVelocityPrepass.createOrNull(
                            backend,
                            width,
                            height,
                            slots,
                            settings.maxVelocityObjects,
                        )
                    } else {
                        null to null
                    }
                if (velocityPrepass != null) track(velocityPrepass)
                if (velocityReason != null) {
                    System.err.println("ma3d post stack: $velocityReason")
                }
                val transferUsage =
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT or
                        VK10.VK_IMAGE_USAGE_SAMPLED_BIT or
                        VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT or
                        VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT
                val dilatedVelocity =
                    if (velocityPrepass != null) {
                        image("post-velocity-dilated", transferUsage)
                    } else {
                        null
                    }
                val dilatedId =
                    if (velocityPrepass != null) {
                        image("post-id-dilated", transferUsage)
                    } else {
                        null
                    }
                val historyIds =
                    if (velocityPrepass != null) {
                        List(2) { index -> image("post-history-id-$index", transferUsage) }
                    } else {
                        emptyList()
                    }
                val depthBuffer =
                    buffer(
                        width.toLong() * height * 4L,
                        setOf(BufferUsage.STORAGE, BufferUsage.TRANSFER_SRC),
                        "post-depth",
                    )
                val hiZLayout = HiZPyramidLayout(width, height)
                val hiZBuffer =
                    buffer(
                        hiZLayout.bufferBytes,
                        setOf(BufferUsage.STORAGE, BufferUsage.TRANSFER_DST),
                        "post-hiz",
                    )
                val froxelBuffer =
                    if (settings.volumetricsEnabled) {
                        buffer(
                            settings.froxelConfig.bufferBytes,
                            setOf(BufferUsage.STORAGE),
                            "post-froxels",
                        )
                    } else {
                        null
                    }
                val froxelIntegratedBuffer =
                    if (settings.volumetricsEnabled) {
                        buffer(
                            settings.froxelConfig.bufferBytes,
                            setOf(BufferUsage.STORAGE),
                            "post-froxels-integrated",
                        )
                    } else {
                        null
                    }
                val volumeBuffer =
                    if (settings.volumetricsEnabled) {
                        buffer(
                            settings.densityVolumes.size.toLong() *
                                FroxelPacking.VOLUME_FIELDS * 16L,
                            setOf(BufferUsage.STORAGE),
                            "post-volumes",
                        ).also {
                            if (settings.densityVolumes.isNotEmpty()) {
                                backend.writeBuffer(it, 0, FroxelPacking.packVolumes(settings.densityVolumes))
                            }
                        }
                    } else {
                        null
                    }
                val volumetricLightBuffer =
                    if (settings.volumetricsEnabled) {
                        buffer(
                            settings.volumetricLights.size.toLong() *
                                FroxelPacking.LIGHT_FIELDS * 16L,
                            setOf(BufferUsage.STORAGE),
                            "post-volumetric-lights",
                        ).also {
                            if (settings.volumetricLights.isNotEmpty()) {
                                backend.writeBuffer(
                                    it,
                                    0,
                                    FroxelPacking.packLights(settings.volumetricLights),
                                )
                            }
                        }
                    } else {
                        null
                    }
                val decalBuffer =
                    if (settings.decalsEnabled) {
                        buffer(
                            settings.decalStack.size.toLong() * DecalPacking.DECAL_FIELDS * 16L,
                            setOf(BufferUsage.STORAGE),
                            "post-decals",
                        ).also {
                            if (settings.decalStack.size > 0) {
                                backend.writeBuffer(it, 0, DecalPacking.packDecals(settings.decalStack))
                            }
                        }
                    } else {
                        null
                    }
                val matricesBuffers =
                    List(slots) { slot ->
                        buffer(
                            DepthUnpackShader.MATRICES_BYTES.toLong(),
                            setOf(BufferUsage.STORAGE),
                            "post-matrices-$slot",
                        )
                    }
                val sampler =
                    track(
                        VulkanImages.createSampler(
                            backend,
                            SamplerDesc(
                                minFilter = FilterMode.LINEAR,
                                magFilter = FilterMode.LINEAR,
                                label = "post-sampler",
                            ),
                            label = "post-sampler",
                        ),
                    )
                val depthSampler =
                    track(
                        VulkanImages.createSampler(
                            backend,
                            SamplerDesc(
                                minFilter = FilterMode.NEAREST,
                                magFilter = FilterMode.NEAREST,
                                label = "post-depth-sampler",
                            ),
                            label = "post-depth-sampler",
                        ),
                    )

                fun pass(
                    label: String,
                    words: IntArray,
                    bindings: List<Pair<Int, DescriptorKind>>,
                    pushBytes: Int,
                ): VulkanComputePass =
                    track(
                        VulkanComputePass.create(
                            backend,
                            label,
                            words,
                            bindings,
                            pushConstantBytes = pushBytes,
                            slots = slots,
                        ),
                    )
                val depthUnpackPass =
                    pass(
                        "post-depth-unpack",
                        DepthUnpackShader.unpack(apiVersion),
                        DepthUnpackShader.bindings(),
                        DepthUnpackShader.PUSH_CONSTANT_BYTES,
                    )
                val normalPass =
                    if (settings.ssrEnabled) {
                        pass(
                            "post-normal-reconstruct",
                            NormalReconstructShader.reconstruct(apiVersion),
                            NormalReconstructShader.bindings(),
                            NormalReconstructShader.PUSH_CONSTANT_BYTES,
                        )
                    } else {
                        null
                    }
                val taaPass =
                    if (settings.taaEnabled) {
                        pass(
                            "post-taa",
                            TaaResolveShader.resolve(apiVersion),
                            TaaResolveShader.bindings(),
                            TaaResolveShader.PUSH_CONSTANT_BYTES,
                        )
                    } else {
                        null
                    }
                val ssrPass =
                    if (settings.ssrEnabled) {
                        pass(
                            "post-ssr",
                            SsrShader.trace(apiVersion),
                            SsrShader.bindings(),
                            SsrShader.PUSH_CONSTANT_BYTES,
                        )
                    } else {
                        null
                    }
                val hiZPass =
                    if (settings.ssrEnabled) {
                        pass(
                            "post-hiz",
                            HiZBuildShader.buildLevel(apiVersion),
                            HiZBuildShader.bindings(),
                            HiZBuildShader.PUSH_CONSTANT_BYTES,
                        )
                    } else {
                        null
                    }
                val froxelInjectPass =
                    if (settings.volumetricsEnabled) {
                        pass(
                            "post-froxel-inject",
                            FroxelInjectShader.inject(apiVersion),
                            FroxelInjectShader.bindings(),
                            FroxelInjectShader.PUSH_CONSTANT_BYTES,
                        )
                    } else {
                        null
                    }
                val froxelIntegratePass =
                    if (settings.volumetricsEnabled) {
                        pass(
                            "post-froxel-integrate",
                            FroxelIntegrateShader.integrate(apiVersion),
                            FroxelIntegrateShader.bindings(),
                            FroxelIntegrateShader.PUSH_CONSTANT_BYTES,
                        )
                    } else {
                        null
                    }
                val froxelCompositePass =
                    if (settings.volumetricsEnabled) {
                        pass(
                            "post-froxel-composite",
                            FroxelCompositeShader.composite(apiVersion),
                            FroxelCompositeShader.bindings(),
                            FroxelCompositeShader.PUSH_CONSTANT_BYTES,
                        )
                    } else {
                        null
                    }
                val decalPass =
                    if (settings.decalsEnabled) {
                        pass(
                            "post-decals",
                            DecalShader.apply(apiVersion),
                            DecalShader.bindings(),
                            DecalShader.PUSH_CONSTANT_BYTES,
                        )
                    } else {
                        null
                    }
                val mergeUnpackPass =
                    if (velocityPrepass != null) {
                        pass(
                            "post-depth-unpack-merge",
                            DepthUnpackShader.unpack(apiVersion, mergeObjectVelocity = true),
                            DepthUnpackShader.bindings(),
                            DepthUnpackShader.PUSH_CONSTANT_BYTES,
                        )
                    } else {
                        null
                    }
                val dilationPass =
                    if (velocityPrepass != null && settings.velocityDilationEnabled) {
                        pass(
                            "post-velocity-dilation",
                            VelocityDilationShader.dilate(apiVersion),
                            VelocityDilationShader.bindings(),
                            VelocityDilationShader.PUSH_CONSTANT_BYTES,
                        )
                    } else {
                        null
                    }
                val objectTaaPass =
                    if (velocityPrepass != null) {
                        pass(
                            "post-taa-object",
                            ObjectTaaResolveShader.resolve(apiVersion),
                            ObjectTaaResolveShader.bindings(),
                            ObjectTaaResolveShader.PUSH_CONSTANT_BYTES,
                        )
                    } else {
                        null
                    }
                val compositeVertex =
                    track(
                        VulkanShaderModule.create(
                            backend,
                            ShaderStage.VERTEX,
                            PostCompositeGraphics.vertex(apiVersion),
                            label = "post-composite-vertex",
                        ),
                    )
                val compositeFragment =
                    track(
                        VulkanShaderModule.create(
                            backend,
                            ShaderStage.FRAGMENT,
                            PostCompositeGraphics.fragment(apiVersion),
                            label = "post-composite-fragment",
                        ),
                    )
                val compositeDesc = PostCompositeGraphics.descriptorLayout()
                val compositeSetLayout =
                    track(VulkanDescriptorSetLayout.create(backend, compositeDesc))
                val compositeLayout =
                    track(
                        VulkanPipelineLayout.create(
                            backend,
                            listOf(compositeSetLayout),
                            listOf(
                                PushConstantRangeDesc(
                                    stages = setOf(ShaderStage.FRAGMENT),
                                    offset = 0,
                                    size = PostCompositeGraphics.PUSH_CONSTANT_BYTES,
                                ),
                            ),
                        ),
                    )
                val compositePool =
                    track(
                        VulkanDescriptorPool.create(
                            backend,
                            listOf(compositeDesc),
                            setsPerLayout = slots,
                        ),
                    )
                val compositeSets = List(slots) { compositePool.allocate(compositeSetLayout) }
                // Defined initial layouts for images sampled before
                // any pass writes them (SSR when disabled, history).
                backend.submitAndWait { commandBuffer ->
                    ssr.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    history.forEach {
                        it.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
                    }
                    velocity.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
                    dilatedVelocity?.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
                    dilatedId?.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
                    historyIds.forEach {
                        it.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
                    }
                }
                return VulkanPostStack(
                    backend = backend,
                    width = width,
                    height = height,
                    settings = settings,
                    slots = slots,
                    hdrTarget = hdr,
                    scratch = scratch,
                    history = history,
                    velocityImage = velocity,
                    ssrImage = ssr,
                    normalImage = normal,
                    depthBuffer = depthBuffer,
                    hiZBuffer = hiZBuffer,
                    hiZLayout = hiZLayout,
                    froxelBuffer = froxelBuffer,
                    froxelIntegratedBuffer = froxelIntegratedBuffer,
                    volumeBuffer = volumeBuffer,
                    volumetricLightBuffer = volumetricLightBuffer,
                    decalBuffer = decalBuffer,
                    matricesBuffers = matricesBuffers,
                    sampler = sampler,
                    depthSampler = depthSampler,
                    depthUnpackPass = depthUnpackPass,
                    normalPass = normalPass,
                    taaPass = taaPass,
                    ssrPass = ssrPass,
                    hiZPass = hiZPass,
                    froxelInjectPass = froxelInjectPass,
                    froxelIntegratePass = froxelIntegratePass,
                    froxelCompositePass = froxelCompositePass,
                    decalPass = decalPass,
                    compositeVertex = compositeVertex,
                    compositeFragment = compositeFragment,
                    compositeSetLayout = compositeSetLayout,
                    compositeLayout = compositeLayout,
                    compositePool = compositePool,
                    compositeSets = compositeSets,
                    velocityPrepass = velocityPrepass,
                    velocityFallbackReason = velocityReason,
                    dilatedVelocityImage = dilatedVelocity,
                    dilatedIdImage = dilatedId,
                    historyIdImages = historyIds,
                    dilationPass = dilationPass,
                    objectTaaPass = objectTaaPass,
                    mergeUnpackPass = mergeUnpackPass,
                )
            } catch (failure: Throwable) {
                buffers.forEach { runCatching { backend.destroyBuffer(it) } }
                created.asReversed().forEach { runCatching { it.close() } }
                throw failure
            }
        }
    }
}
