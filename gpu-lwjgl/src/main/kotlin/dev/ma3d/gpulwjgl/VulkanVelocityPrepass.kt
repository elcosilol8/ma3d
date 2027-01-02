package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.renderpbr.CullMode
import dev.ma3d.renderpbr.DepthStencilState
import dev.ma3d.renderpbr.DescriptorBinding
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.DescriptorSetLayout
import dev.ma3d.renderpbr.FrontFace
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.ObjectMotionState
import dev.ma3d.renderpbr.ObjectPose
import dev.ma3d.renderpbr.ObjectVelocityTracker
import dev.ma3d.renderpbr.RasterState
import dev.ma3d.renderpbr.ShaderStage
import dev.ma3d.renderpbr.SpirvEnum
import dev.ma3d.renderpbr.SpirvOp
import dev.ma3d.renderpbr.StoreOp
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/*
 * Object-velocity prepass on device (wave 9 wiring of the wave-8 plan).
 *
 * Wave 8 produced the plan (VelocityPassPlanner), the dilation kernel
 * and the object-aware TAA resolve, but nothing recorded them: the
 * presenter still ran camera-only velocity. This file is the missing
 * device half:
 *
 *  - a raster prepass (MRT) that draws every instance once into a
 *    velocity target (xy = UV velocity current-minus-previous,
 *    z = depth01, w = reactive weight) and an object-id target
 *    (r = 1-based instance id, 0 = background), depth-tested against
 *    its own depth buffer so occlusion matches the opaque pass;
 *  - per-slot SSBOs carrying exactly the bytes VelocityPassPlanner
 *    packed (frame block: current/previous view-projection; object
 *    blocks: current/previous model + params), so the CPU plan and
 *    the GPU draw cannot drift apart;
 *  - the presenter/post-stack merge contract: background clears to
 *    the sentinel w = BACKGROUND_REACTIVE (2), object texels carry
 *    w in [0, 1]. The depth-unpack merge kernel in VulkanPostStack
 *    keeps object velocity where w <= 1 and writes camera-motion
 *    velocity (w = 0) elsewhere, then dilation + object-aware TAA
 *    resolve consume the result.
 *
 * Previous poses come from render-pbr's ObjectVelocityTracker fed by
 * the presenter each frame (instance index + 1 is the object id), so
 * teleports/spawns/camera cuts invalidate history exactly as the CPU
 * definition says. Creation failure is a declared fallback: the post
 * stack keeps camera-only velocity and reports the exact reason.
 */

/** Push constants of one velocity draw: object block index + padding. */
public object VelocityPrepassPush {
    public const val BYTES: Int = 16
    public const val OFFSET_OBJECT_INDEX: Int = 0

    public fun pack(objectIndex: Int): ByteArray {
        require(objectIndex >= 0) { "objectIndex must be >= 0" }
        val buffer = ByteBuffer.allocate(BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(objectIndex)
        buffer.putInt(0)
        buffer.putInt(0)
        buffer.putInt(0)
        return buffer.array()
    }

    public fun unpackObjectIndex(bytes: ByteArray): Int {
        require(bytes.size >= BYTES) { "velocity push bytes ${bytes.size}, expected $BYTES" }
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(OFFSET_OBJECT_INDEX)
    }
}

/**
 * CPU oracle for the prepass fragment math: project one world point
 * through the current and previous view-projection (both already
 * Vulkan-corrected, y down) and return UV velocity. The device
 * fragment shader implements the same formula; tests pin both.
 */
public object VelocityPrepassMath {
    /** Background sentinel in velocity.w: no object wrote this texel. */
    public const val BACKGROUND_REACTIVE: Float = 2f

    /** Clear colour of the velocity target (sentinel background). */
    public val VELOCITY_CLEAR: FloatArray = floatArrayOf(0f, 0f, 1f, BACKGROUND_REACTIVE)

    /** Clear colour of the object-id target (0 = background). */
    public val ID_CLEAR: FloatArray = floatArrayOf(0f, 0f, 0f, 1f)

    /** True when [reactive] marks an object texel (not background). */
    public fun isObjectTexel(reactive: Float): Boolean = reactive <= 1f

    /** Vulkan clip position -> UV (y down, origin top-left). */
    public fun clipToUv(clip: FloatArray): Vec2 {
        require(clip.size == 4) { "clip position needs 4 components" }
        val w = clip[3]
        if (w <= 1e-6f) return Vec2(0.5f, 0.5f)
        return Vec2(0.5f + 0.5f * clip[0] / w, 0.5f + 0.5f * clip[1] / w)
    }

    /** Clip position of [world] under a row-major [viewProjection]. */
    public fun clipPosition(
        viewProjection: Mat4,
        world: Vec3,
    ): FloatArray =
        FloatArray(4) { row ->
            viewProjection[row, 0] * world.x +
                viewProjection[row, 1] * world.y +
                viewProjection[row, 2] * world.z +
                viewProjection[row, 3]
        }

    /**
     * UV velocity of a surface point that was at [previousWorld] last
     * frame and is at [currentWorld] now. Zero with reactive forced
     * by the caller when either projection is behind the camera.
     */
    public fun velocityUv(
        currentViewProjection: Mat4,
        previousViewProjection: Mat4,
        currentWorld: Vec3,
        previousWorld: Vec3,
    ): Vec2 {
        val currentClip = clipPosition(currentViewProjection, currentWorld)
        val previousClip = clipPosition(previousViewProjection, previousWorld)
        if (currentClip[3] <= 1e-6f || previousClip[3] <= 1e-6f) return Vec2.ZERO
        return clipToUv(currentClip) - clipToUv(previousClip)
    }

    /** Velocity of one object-space vertex under both model matrices. */
    public fun vertexVelocityUv(
        currentViewProjection: Mat4,
        previousViewProjection: Mat4,
        state: ObjectMotionState,
        localPosition: Vec3,
    ): Vec2 =
        velocityUv(
            currentViewProjection,
            previousViewProjection,
            state.currentModel.transformPoint(localPosition),
            state.previousModel.transformPoint(localPosition),
        )

    /** Depth01 of a clip position, clamped to the attachment range. */
    public fun depth01(clip: FloatArray): Float {
        require(clip.size == 4) { "clip position needs 4 components" }
        if (clip[3] <= 1e-6f) return 1f
        return (clip[2] / clip[3]).coerceIn(0f, 1f)
    }
}

/**
 * Builds the per-frame velocity plan for a scene: tracker update from
 * instance poses, then the wave-8 planner. Owned by the presenter (and
 * the offscreen post capture) so previous poses survive across frames
 * and swapchain recreations; a resize does not reset object history,
 * a camera cut does (notifyCameraCut).
 */
public class SceneVelocityTracker(
    private val tracker: ObjectVelocityTracker = ObjectVelocityTracker(),
) {
    public var lastPlan: VelocityPassPlan? = null
        private set

    public var framesPlanned: Long = 0
        private set

    public val trackedCount: Int
        get() = tracker.trackedCount

    public fun notifyCameraCut(): Unit = tracker.notifyCameraCut()

    public fun reset(): Unit = tracker.reset()

    /**
     * Plans one frame. [currentViewProjection]/[previousViewProjection]
     * are Vulkan-corrected (the same matrices the opaque pass uses,
     * without TAA jitter: jitter shifts sampling, not motion).
     */
    public fun planFrame(
        scene: PbrScene,
        currentViewProjection: Mat4,
        previousViewProjection: Mat4,
        capabilities: VelocityCapabilities = VelocityCapabilities(),
    ): VelocityPassPlan {
        val poses =
            scene.instances.mapIndexed { index, instance ->
                ObjectPose(
                    objectId = index + 1,
                    model = instance.modelMatrix,
                    kind = instance.velocityKind,
                    reactive = instance.reactive,
                )
            }
        val states = tracker.update(poses)
        val plan =
            VelocityPassPlanner.plan(
                states = states,
                currentViewProjection = currentViewProjection,
                previousViewProjection = previousViewProjection,
                capabilities = capabilities,
            )
        lastPlan = plan
        framesPlanned++
        return plan
    }

    public fun describe(): String =
        "sceneVelocity frames=$framesPlanned tracked=$trackedCount " +
            (lastPlan?.describe() ?: "no plan yet") +
            " tracker=${tracker.lastStats?.describe() ?: "idle"}"
}

/**
 * Velocity prepass shaders. Vertex inputs match
 * [VertexPacking.STANDARD_LAYOUT] locations 0..4 (only position is
 * read; the rest are declared so the same vertex buffers bind).
 * Bindings: 0 = frame block SSBO (8 vec4: current VP columns then
 * previous VP columns), 1 = object blocks SSBO (9 vec4 per object:
 * current model columns, previous model columns, params). Push:
 * object index. Varyings: current clip, previous clip, params
 * (reactive, objectId, historyValid, 0), flat by construction (the
 * params are per-object constants; interpolation of a constant is
 * the constant).
 */
public object VelocityPrepassShaders {
    public const val FRAME_BINDING: Int = 0
    public const val OBJECTS_BINDING: Int = 1
    public const val VEC4_PER_OBJECT: Int = VelocityUniformPacking.OBJECT_BLOCK_BYTES / 16
    public const val VEC4_PER_FRAME: Int = VelocityUniformPacking.FRAME_BLOCK_BYTES / 16

    public fun descriptorLayout(): DescriptorSetLayout =
        DescriptorSetLayout(
            listOf(
                DescriptorBinding(
                    binding = FRAME_BINDING,
                    kind = DescriptorKind.STORAGE_BUFFER,
                    stages = setOf(ShaderStage.VERTEX),
                ),
                DescriptorBinding(
                    binding = OBJECTS_BINDING,
                    kind = DescriptorKind.STORAGE_BUFFER,
                    stages = setOf(ShaderStage.VERTEX),
                ),
            ),
        )

    private fun declareBuffer(
        module: SpirvAssembler,
        binding: Int,
        name: String,
    ): Int {
        val vec4Type = module.typeVector(module.typeFloat(), 4)
        val arrayType = module.typeRuntimeArray(vec4Type)
        module.decorate(arrayType, SpirvDecoration.ARRAY_STRIDE, 16)
        val structType = module.typeStruct(listOf(arrayType))
        module.decorate(structType, SpirvEnum.DECORATION_BLOCK)
        module.memberDecorate(structType, 0, SpirvEnum.DECORATION_OFFSET, 0)
        val variable = module.globalVariable(SpirvEnum.STORAGE_BUFFER, structType, name)
        module.decorate(variable, SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(variable, SpirvEnum.DECORATION_BINDING, binding)
        return variable
    }

    @Suppress("LongMethod")
    public fun vertex(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        module.capability(SpirvEnum.CAPABILITY_MATRIX)
        val floatType = module.typeFloat()
        val uintType = module.typeInt(signed = false)
        val vec2Type = module.typeVector(floatType, 2)
        val vec3Type = module.typeVector(floatType, 3)
        val vec4Type = module.typeVector(floatType, 4)
        val mat4Type = module.typeMatrix(vec4Type, 4)

        val frameBuffer = declareBuffer(module, FRAME_BINDING, "velocityFrame")
        val objectBuffer = declareBuffer(module, OBJECTS_BINDING, "velocityObjects")

        val pushStruct = module.typeStruct(listOf(uintType, uintType, uintType, uintType))
        module.decorate(pushStruct, SpirvEnum.DECORATION_BLOCK)
        for (member in 0..3) {
            module.memberDecorate(pushStruct, member, SpirvEnum.DECORATION_OFFSET, member * 4)
        }
        val pushVariable = module.globalVariable(SpirvEnum.STORAGE_PUSH_CONSTANT, pushStruct, "velocityPush")

        fun input(
            type: Int,
            location: Int,
            name: String,
        ): Int {
            val id = module.globalVariable(SpirvEnum.STORAGE_INPUT, type, name)
            module.decorate(id, SpirvEnum.DECORATION_LOCATION, location)
            return id
        }

        fun output(
            location: Int,
            name: String,
        ): Int {
            val id = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4Type, name)
            module.decorate(id, SpirvEnum.DECORATION_LOCATION, location)
            return id
        }

        val inPosition = input(vec3Type, 0, "aPosition")
        val inNormal = input(vec3Type, 1, "aNormal")
        val inUv = input(vec2Type, 2, "aUv")
        val inTangent = input(vec3Type, 3, "aTangent")
        val inColor = input(vec4Type, 4, "aColor")
        val outCurrentClip = output(0, "vCurrentClip")
        val outPreviousClip = output(1, "vPreviousClip")
        val outParams = output(2, "vParams")
        val glPosition = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4Type, "gl_Position")
        module.decorate(glPosition, SpirvEnum.DECORATION_BUILT_IN, SpirvEnum.BUILT_IN_POSITION)

        val function = module.function(VulkanShaders.ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_VERTEX,
            function.functionId,
            VulkanShaders.ENTRY_POINT,
            listOf(
                frameBuffer,
                objectBuffer,
                pushVariable,
                inPosition,
                inNormal,
                inUv,
                inTangent,
                inColor,
                outCurrentClip,
                outPreviousClip,
                outParams,
                glPosition,
            ),
        )
        function.label()

        val vec4Pointer = module.typePointer(SpirvEnum.STORAGE_BUFFER, vec4Type)
        val uintPushPointer = module.typePointer(SpirvEnum.STORAGE_PUSH_CONSTANT, uintType)

        fun loadBufferVec4(
            buffer: Int,
            index: Int,
        ): Int {
            val chain =
                function.accessChain(
                    vec4Pointer,
                    buffer,
                    listOf(module.constantInt(0), index),
                )
            return function.load(vec4Type, chain)
        }

        fun loadMatrix(
            buffer: Int,
            baseIndex: Int,
        ): Int {
            val columns =
                (0 until 4).map { column ->
                    val index =
                        if (column == 0) {
                            baseIndex
                        } else {
                            function.binary(
                                SpirvOp.I_ADD,
                                uintType,
                                baseIndex,
                                module.constantUint(column),
                            )
                        }
                    loadBufferVec4(buffer, index)
                }
            return function.construct(mat4Type, columns)
        }

        val objectIndexChain =
            function.accessChain(uintPushPointer, pushVariable, listOf(module.constantInt(0)))
        val objectIndex = function.load(uintType, objectIndexChain)
        val objectBase =
            function.binary(
                SpirvOp.I_MUL,
                uintType,
                objectIndex,
                module.constantUint(VEC4_PER_OBJECT),
            )
        val previousModelBase =
            function.binary(SpirvOp.I_ADD, uintType, objectBase, module.constantUint(4))
        val paramsIndex =
            function.binary(SpirvOp.I_ADD, uintType, objectBase, module.constantUint(8))

        val currentViewProjection = loadMatrix(frameBuffer, module.constantUint(0))
        val previousViewProjection = loadMatrix(frameBuffer, module.constantUint(4))
        val currentModel = loadMatrix(objectBuffer, objectBase)
        val previousModel = loadMatrix(objectBuffer, previousModelBase)
        val params = loadBufferVec4(objectBuffer, paramsIndex)

        val position = function.load(vec3Type, inPosition)
        val localPosition =
            function.construct(
                vec4Type,
                listOf(
                    function.extract(floatType, position, 0),
                    function.extract(floatType, position, 1),
                    function.extract(floatType, position, 2),
                    module.constantFloat(1f),
                ),
            )
        val currentWorld = function.matrixTimesVector(vec4Type, currentModel, localPosition)
        val previousWorld = function.matrixTimesVector(vec4Type, previousModel, localPosition)
        val currentClip = function.matrixTimesVector(vec4Type, currentViewProjection, currentWorld)
        val previousClip = function.matrixTimesVector(vec4Type, previousViewProjection, previousWorld)
        function.store(glPosition, currentClip)
        function.store(outCurrentClip, currentClip)
        function.store(outPreviousClip, previousClip)
        function.store(outParams, params)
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
        val vec4Type = module.typeVector(floatType, 4)

        fun input(
            location: Int,
            name: String,
        ): Int {
            val id = module.globalVariable(SpirvEnum.STORAGE_INPUT, vec4Type, name)
            module.decorate(id, SpirvEnum.DECORATION_LOCATION, location)
            return id
        }

        fun output(
            location: Int,
            name: String,
        ): Int {
            val id = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4Type, name)
            module.decorate(id, SpirvEnum.DECORATION_LOCATION, location)
            return id
        }

        val inCurrentClip = input(0, "vCurrentClip")
        val inPreviousClip = input(1, "vPreviousClip")
        val inParams = input(2, "vParams")
        val outVelocity = output(0, "fragVelocity")
        val outId = output(1, "fragObjectId")

        val function = module.function(VulkanShaders.ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_FRAGMENT,
            function.functionId,
            VulkanShaders.ENTRY_POINT,
            listOf(inCurrentClip, inPreviousClip, inParams, outVelocity, outId),
        )
        module.executionMode(function.functionId, SpirvEnum.MODE_ORIGIN_UPPER_LEFT)
        function.label()

        val currentClip = function.load(vec4Type, inCurrentClip)
        val previousClip = function.load(vec4Type, inPreviousClip)
        val params = function.load(vec4Type, inParams)
        val half = module.constantFloat(0.5f)
        val zero = module.constantFloat(0f)
        val one = module.constantFloat(1f)

        fun uvOf(clip: Int): Pair<Int, Int> {
            val w = function.extract(floatType, clip, 3)
            val safeW =
                function.select(
                    floatType,
                    function.fOrdGreaterThan(boolType, w, module.constantFloat(1e-6f)),
                    w,
                    one,
                )
            val u =
                function.fAdd(
                    floatType,
                    half,
                    function.fMul(
                        floatType,
                        half,
                        function.fDiv(floatType, function.extract(floatType, clip, 0), safeW),
                    ),
                )
            val v =
                function.fAdd(
                    floatType,
                    half,
                    function.fMul(
                        floatType,
                        half,
                        function.fDiv(floatType, function.extract(floatType, clip, 1), safeW),
                    ),
                )
            return u to v
        }

        val (currentU, currentV) = uvOf(currentClip)
        val (previousU, previousV) = uvOf(previousClip)
        val previousW = function.extract(floatType, previousClip, 3)
        val previousValid =
            function.fOrdGreaterThan(boolType, previousW, module.constantFloat(1e-6f))
        val historyValid =
            function.fOrdGreaterThan(boolType, function.extract(floatType, params, 2), half)
        val usable = function.binary(SpirvOp.LOGICAL_AND, boolType, previousValid, historyValid)
        val velocityX =
            function.select(
                floatType,
                usable,
                function.fSub(floatType, currentU, previousU),
                zero,
            )
        val velocityY =
            function.select(
                floatType,
                usable,
                function.fSub(floatType, currentV, previousV),
                zero,
            )
        val currentW = function.extract(floatType, currentClip, 3)
        val safeCurrentW =
            function.select(
                floatType,
                function.fOrdGreaterThan(boolType, currentW, module.constantFloat(1e-6f)),
                currentW,
                one,
            )
        val depth =
            function.fDiv(floatType, function.extract(floatType, currentClip, 2), safeCurrentW)
        val reactive =
            function.select(
                floatType,
                usable,
                function.extract(floatType, params, 0),
                one,
            )
        function.store(
            outVelocity,
            function.construct(vec4Type, listOf(velocityX, velocityY, depth, reactive)),
        )
        function.store(
            outId,
            function.construct(
                vec4Type,
                listOf(function.extract(floatType, params, 1), zero, zero, one),
            ),
        )
        function.returnVoid()
        function.finish()
        return module.build()
    }
}

/** Statistics of recorded velocity prepasses, for HUD/report lines. */
public data class VelocityPrepassStats(
    public val framesRecorded: Long,
    public val drawsRecorded: Long,
    public val invalidHistoryDraws: Long,
    public val lastMode: VelocityMode?,
) {
    public fun describe(): String =
        "velocityPrepass frames=$framesRecorded draws=$drawsRecorded " +
            "invalidHistory=$invalidHistoryDraws mode=$lastMode"
}

/**
 * Device velocity prepass: MRT targets + per-slot uniform SSBOs +
 * pipelines for both rendering paths. Owned by [VulkanPostStack]
 * (extent-sized, recreated with the swapchain); the presenter feeds
 * it a [VelocityPassPlan] and a draw callback that records instance
 * draws with [VelocityPrepassPush] indices (see
 * VulkanSceneResources.recordVelocityDraws).
 *
 * After [record], velocity/id are in GENERAL layout ready for the
 * merge/dilation compute kernels. The depth target is private to the
 * prepass: sharing the opaque depth would force load/store dance
 * around the HDR pass for no benefit at these extents.
 */
@Suppress("LongParameterList")
public class VulkanVelocityPrepass private constructor(
    private val backend: VulkanBackend,
    public val width: Int,
    public val height: Int,
    public val slots: Int,
    public val maxObjects: Int,
    public val velocityImage: VulkanImage,
    public val idImage: VulkanImage,
    private val depthImage: VulkanImage,
    private val frameBuffers: List<VulkanBuffer>,
    private val objectBuffers: List<VulkanBuffer>,
    private val vertexShader: VulkanShaderModule,
    private val fragmentShader: VulkanShaderModule,
    private val setLayout: VulkanDescriptorSetLayout,
    public val pipelineLayout: VulkanPipelineLayout,
    private val pool: VulkanDescriptorPool,
    private val descriptorSets: List<Long>,
) : AutoCloseable {
    private var closed: Boolean = false
    private var dynamicPipeline: VulkanGraphicsPipeline? = null
    private var renderPassPipeline: VulkanGraphicsPipeline? = null
    private var renderPass: VulkanRenderPass? = null
    private var framebuffer: VulkanFramebuffer? = null
    private var framesRecorded: Long = 0
    private var drawsRecorded: Long = 0
    private var invalidHistoryDraws: Long = 0
    private var lastMode: VelocityMode? = null

    public val stats: VelocityPrepassStats
        get() = VelocityPrepassStats(framesRecorded, drawsRecorded, invalidHistoryDraws, lastMode)

    public fun describe(): String = "velocityPrepass ${width}x$height slots=$slots maxObjects=$maxObjects ${stats.describe()}"

    private fun pipeline(dynamicRendering: Boolean): VulkanGraphicsPipeline {
        val config =
            VulkanGraphicsPipelineConfig(
                vertexLayout = VertexPacking.STANDARD_LAYOUT,
                raster =
                    RasterState(
                        cullMode = CullMode.BACK,
                        frontFace = FrontFace.CLOCKWISE,
                    ),
                depthStencil = DepthStencilState(depthTest = true, depthWrite = true),
                colorFormats = listOf(VELOCITY_FORMAT, ID_FORMAT),
                depthFormat = depthImage.format,
                dynamicRendering = dynamicRendering,
            )
        if (dynamicRendering) {
            dynamicPipeline?.let { return it }
            val created =
                VulkanPipelines.createGraphics(
                    backend = backend,
                    vertexShader = vertexShader,
                    fragmentShader = fragmentShader,
                    layout = pipelineLayout,
                    config = config,
                )
            dynamicPipeline = created
            return created
        }
        renderPassPipeline?.let { return it }
        val pass =
            VulkanRenderPass.create(
                backend,
                listOf(
                    VulkanAttachmentDesc(
                        format = VELOCITY_FORMAT,
                        finalLayout = VK10.VK_IMAGE_LAYOUT_GENERAL,
                        storeOp = StoreOp.STORE,
                    ),
                    VulkanAttachmentDesc(
                        format = ID_FORMAT,
                        finalLayout = VK10.VK_IMAGE_LAYOUT_GENERAL,
                        storeOp = StoreOp.STORE,
                    ),
                    VulkanAttachmentDesc(
                        format = depthImage.format,
                        finalLayout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                        storeOp = StoreOp.DONT_CARE,
                    ),
                ),
            )
        renderPass = pass
        framebuffer =
            VulkanFramebuffer.create(
                backend,
                pass,
                listOf(velocityImage.view, idImage.view, depthImage.view),
                width,
                height,
            )
        val created =
            VulkanPipelines.createGraphics(
                backend = backend,
                vertexShader = vertexShader,
                fragmentShader = fragmentShader,
                layout = pipelineLayout,
                config = config,
                renderPass = pass,
            )
        renderPassPipeline = created
        return created
    }

    /**
     * Uploads [plan] uniforms for [slot] and records the MRT prepass.
     * [drawInstances] records the indexed draws; it receives the bound
     * pipeline and must push [VelocityPrepassPush] per draw in plan
     * order. Call after the slot fence wait, outside any rendering
     * scope, before the opaque pass.
     */
    public fun record(
        commandBuffer: VkCommandBuffer,
        slot: Int,
        plan: VelocityPassPlan,
        dynamicRendering: Boolean,
        drawInstances: (VulkanGraphicsPipeline) -> Unit,
    ) {
        check(!closed) { "velocity prepass closed" }
        require(slot in 0 until slots) { "slot $slot out of range" }
        require(plan.draws.size <= maxObjects) {
            "velocity plan has ${plan.draws.size} draws, prepass capacity is $maxObjects"
        }
        backend.writeBuffer(frameBuffers[slot], 0, plan.frameUniforms)
        if (plan.objectUniforms.isNotEmpty()) {
            backend.writeBuffer(objectBuffers[slot], 0, plan.objectUniforms)
        }
        for (buffer in listOf(frameBuffers[slot], objectBuffers[slot])) {
            ComputeSync.bufferBarrier(
                commandBuffer,
                buffer,
                VK10.VK_PIPELINE_STAGE_HOST_BIT,
                VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT,
                VK10.VK_ACCESS_HOST_WRITE_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT,
            )
        }
        val activePipeline = pipeline(dynamicRendering)
        if (dynamicRendering) {
            velocityImage.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
            idImage.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
            depthImage.transition(
                commandBuffer,
                VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
            )
            VulkanPipelines.beginDynamicRenderingMrt(
                commandBuffer = commandBuffer,
                colorViews = listOf(velocityImage.view, idImage.view),
                clearColors =
                    listOf(
                        VelocityPrepassMath.VELOCITY_CLEAR,
                        VelocityPrepassMath.ID_CLEAR,
                    ),
                depthView = depthImage.view,
                width = width,
                height = height,
                depthStoreOp = VK10.VK_ATTACHMENT_STORE_OP_DONT_CARE,
            )
        } else {
            velocityImage.layout = VK10.VK_IMAGE_LAYOUT_GENERAL
            idImage.layout = VK10.VK_IMAGE_LAYOUT_GENERAL
            depthImage.layout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
            renderPass!!.beginWithClears(
                commandBuffer,
                framebuffer!!.handle,
                width,
                height,
                listOf(
                    VelocityPrepassMath.VELOCITY_CLEAR,
                    VelocityPrepassMath.ID_CLEAR,
                    floatArrayOf(0f, 0f, 0f, 1f),
                ),
            )
        }
        VulkanPipelines.setViewportAndScissor(commandBuffer, width, height)
        activePipeline.bind(commandBuffer)
        activePipeline.bindDescriptorSet(commandBuffer, descriptorSets[slot])
        drawInstances(activePipeline)
        if (dynamicRendering) {
            VulkanPipelines.endDynamicRendering(commandBuffer)
            velocityImage.layout = VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL
            idImage.layout = VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL
            velocityImage.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
            idImage.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
        } else {
            renderPass!!.end(commandBuffer)
        }
        ComputeSync.memoryBarrier(
            commandBuffer,
            VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
        framesRecorded++
        drawsRecorded += plan.draws.size
        invalidHistoryDraws += plan.draws.count { !it.historyValid }
        lastMode = plan.mode
    }

    /** Reads the velocity target back (RGBA16F bytes); capture/tests. */
    public fun readVelocityBytes(): ByteArray = ComputeSync.readImageBytes(backend, velocityImage, width * height * 8)

    /** Reads the object-id target back (RGBA16F bytes); capture/tests. */
    public fun readIdBytes(): ByteArray = ComputeSync.readImageBytes(backend, idImage, width * height * 8)

    override fun close() {
        if (closed) return
        closed = true
        dynamicPipeline?.close()
        renderPassPipeline?.close()
        framebuffer?.close()
        renderPass?.close()
        pool.close()
        pipelineLayout.close()
        setLayout.close()
        fragmentShader.close()
        vertexShader.close()
        objectBuffers.forEach { backend.destroyBuffer(it) }
        frameBuffers.forEach { backend.destroyBuffer(it) }
        depthImage.close()
        idImage.close()
        velocityImage.close()
    }

    public companion object {
        /** Velocity target: RGBA16F (xy velocity, z depth01, w reactive). */
        public const val VELOCITY_FORMAT: Int = VK10.VK_FORMAT_R16G16B16A16_SFLOAT

        /** Object-id target: RGBA16F, r = id (exact for ids < 2048). */
        public const val ID_FORMAT: Int = VK10.VK_FORMAT_R16G16B16A16_SFLOAT

        public const val DEFAULT_MAX_OBJECTS: Int = 1024

        /**
         * Capability probe for the fallback ladder: both targets must
         * be color-attachable and storage-readable on this device.
         */
        public fun capabilities(backend: VulkanBackend): VelocityCapabilities {
            val velocityOk =
                VulkanImages.formatSupportsColorAttachment(backend, VELOCITY_FORMAT) &&
                    VulkanImages.formatSupportsStorageImage(backend, VELOCITY_FORMAT)
            val idOk =
                VulkanImages.formatSupportsColorAttachment(backend, ID_FORMAT) &&
                    VulkanImages.formatSupportsStorageImage(backend, ID_FORMAT)
            return VelocityCapabilities(
                velocityTargetRg16f = velocityOk,
                objectIdAttachment = idOk,
                computeShaders = true,
                skinnedVelocity = false,
            )
        }

        /** Creates the prepass, or null + exact driver failure. */
        public fun createOrNull(
            backend: VulkanBackend,
            width: Int,
            height: Int,
            slots: Int,
            maxObjects: Int = DEFAULT_MAX_OBJECTS,
        ): Pair<VulkanVelocityPrepass?, String?> =
            try {
                create(backend, width, height, slots, maxObjects) to null
            } catch (failure: VulkanCallException) {
                null to
                    "object velocity unavailable: ${failure.operation} " +
                    "result=${failure.result} (${VulkanMapping.resultName(failure.result)}) " +
                    "on '${backend.deviceInfo.name}'; camera-only velocity"
            }

        @Suppress("LongMethod")
        public fun create(
            backend: VulkanBackend,
            width: Int,
            height: Int,
            slots: Int,
            maxObjects: Int = DEFAULT_MAX_OBJECTS,
        ): VulkanVelocityPrepass {
            require(width > 0 && height > 0) { "extent must be positive" }
            require(slots > 0) { "slots must be positive" }
            require(maxObjects > 0) { "maxObjects must be positive" }
            val caps = capabilities(backend)
            if (!caps.velocityTargetRg16f || !caps.objectIdAttachment) {
                throw VulkanCallException(
                    "velocity/id format RGBA16F lacks color-attachment+storage on " +
                        "'${backend.deviceInfo.name}'",
                    VK10.VK_ERROR_FORMAT_NOT_SUPPORTED,
                )
            }
            val apiVersion = backend.features.apiVersion
            val created = mutableListOf<AutoCloseable>()
            val buffers = mutableListOf<VulkanBuffer>()

            fun <T : AutoCloseable> track(resource: T): T {
                created += resource
                return resource
            }
            try {
                val usage =
                    VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT or
                        VK10.VK_IMAGE_USAGE_STORAGE_BIT or
                        VK10.VK_IMAGE_USAGE_SAMPLED_BIT or
                        VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                val velocity =
                    track(
                        VulkanImages.create(
                            backend,
                            width,
                            height,
                            VELOCITY_FORMAT,
                            usage,
                            "velocity-prepass-velocity",
                        ),
                    )
                val id =
                    track(
                        VulkanImages.create(
                            backend,
                            width,
                            height,
                            ID_FORMAT,
                            usage,
                            "velocity-prepass-id",
                        ),
                    )
                val depth =
                    track(
                        VulkanImages.createDepthTarget(
                            backend,
                            width,
                            height,
                            "velocity-prepass-depth",
                        ),
                    )
                val frameBuffers =
                    List(slots) { slot ->
                        backend
                            .createBuffer(
                                VelocityUniformPacking.FRAME_BLOCK_BYTES.toLong(),
                                setOf(dev.ma3d.renderpbr.BufferUsage.STORAGE),
                                MemoryKind.HOST_COHERENT,
                                "velocity-frame-$slot",
                            ).also { buffers += it }
                    }
                val objectBuffers =
                    List(slots) { slot ->
                        backend
                            .createBuffer(
                                maxObjects.toLong() * VelocityUniformPacking.OBJECT_BLOCK_BYTES,
                                setOf(dev.ma3d.renderpbr.BufferUsage.STORAGE),
                                MemoryKind.HOST_COHERENT,
                                "velocity-objects-$slot",
                            ).also { buffers += it }
                    }
                val vertexShader =
                    track(
                        VulkanShaderModule.create(
                            backend,
                            ShaderStage.VERTEX,
                            VelocityPrepassShaders.vertex(apiVersion),
                            label = "velocity-prepass-vertex",
                        ),
                    )
                val fragmentShader =
                    track(
                        VulkanShaderModule.create(
                            backend,
                            ShaderStage.FRAGMENT,
                            VelocityPrepassShaders.fragment(apiVersion),
                            label = "velocity-prepass-fragment",
                        ),
                    )
                val desc = VelocityPrepassShaders.descriptorLayout()
                val setLayout = track(VulkanDescriptorSetLayout.create(backend, desc))
                val pipelineLayout =
                    track(
                        VulkanPipelineLayout.create(
                            backend,
                            listOf(setLayout),
                            listOf(
                                PushConstantRangeDesc(
                                    stages = setOf(ShaderStage.VERTEX),
                                    offset = 0,
                                    size = VelocityPrepassPush.BYTES,
                                ),
                            ),
                        ),
                    )
                val pool =
                    track(
                        VulkanDescriptorPool.create(backend, listOf(desc), setsPerLayout = slots),
                    )
                val sets =
                    List(slots) { slot ->
                        val set = pool.allocate(setLayout)
                        pool.writeBuffer(
                            set,
                            VelocityPrepassShaders.FRAME_BINDING,
                            DescriptorKind.STORAGE_BUFFER,
                            frameBuffers[slot].handle,
                            offset = 0,
                            range = VelocityUniformPacking.FRAME_BLOCK_BYTES.toLong(),
                        )
                        pool.writeBuffer(
                            set,
                            VelocityPrepassShaders.OBJECTS_BINDING,
                            DescriptorKind.STORAGE_BUFFER,
                            objectBuffers[slot].handle,
                            offset = 0,
                            range = VK10.VK_WHOLE_SIZE,
                        )
                        set
                    }
                backend.submitAndWait { commandBuffer ->
                    velocity.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
                    id.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
                }
                return VulkanVelocityPrepass(
                    backend = backend,
                    width = width,
                    height = height,
                    slots = slots,
                    maxObjects = maxObjects,
                    velocityImage = velocity,
                    idImage = id,
                    depthImage = depth,
                    frameBuffers = frameBuffers,
                    objectBuffers = objectBuffers,
                    vertexShader = vertexShader,
                    fragmentShader = fragmentShader,
                    setLayout = setLayout,
                    pipelineLayout = pipelineLayout,
                    pool = pool,
                    descriptorSets = sets,
                )
            } catch (failure: Throwable) {
                buffers.forEach { runCatching { backend.destroyBuffer(it) } }
                created.asReversed().forEach { runCatching { it.close() } }
                throw failure
            }
        }
    }
}

/** Decoded statistics of a velocity/id readback (capture evidence). */
public data class VelocityCaptureStats(
    public val width: Int,
    public val height: Int,
    public val objectPixels: Int,
    public val backgroundPixels: Int,
    public val distinctObjectIds: Int,
    public val meanObjectSpeedPixels: Float,
    public val maxObjectSpeedPixels: Float,
    public val reactivePixels: Int,
) {
    public val objectCoverage: Float
        get() = if (width * height == 0) 0f else objectPixels.toFloat() / (width * height)

    public fun describe(): String =
        "velocityCapture ${width}x$height object=$objectPixels " +
            "(${"%.3f".format(objectCoverage)}) background=$backgroundPixels " +
            "ids=$distinctObjectIds meanSpeedPx=${"%.3f".format(meanObjectSpeedPixels)} " +
            "maxSpeedPx=${"%.3f".format(maxObjectSpeedPixels)} reactive=$reactivePixels"
}

/**
 * Decodes RGBA16F velocity + id readbacks into statistics. This is
 * how captures/tests prove the prepass wrote real object motion
 * (coverage > 0, ids match instances, speed > 0 for moved objects)
 * instead of trusting that a dispatch was recorded.
 */
public object VelocityCaptureAnalysis {
    public fun analyze(
        velocityBytes: ByteArray,
        idBytes: ByteArray,
        width: Int,
        height: Int,
    ): VelocityCaptureStats {
        require(width > 0 && height > 0) { "extent must be positive" }
        val expected = width * height * 8
        require(velocityBytes.size >= expected && idBytes.size >= expected) {
            "readback too small: velocity=${velocityBytes.size} id=${idBytes.size} expected $expected"
        }
        var objectPixels = 0
        var reactivePixels = 0
        var speedSum = 0.0
        var maxSpeed = 0f
        val ids = HashSet<Int>()
        for (pixel in 0 until width * height) {
            val offset = pixel * 8
            val id = VulkanReadback.halfToFloat(readHalf(idBytes, offset))
            if (id < 0.5f) continue
            objectPixels++
            ids += id.toInt()
            val velocityX = VulkanReadback.halfToFloat(readHalf(velocityBytes, offset))
            val velocityY = VulkanReadback.halfToFloat(readHalf(velocityBytes, offset + 2))
            val reactive = VulkanReadback.halfToFloat(readHalf(velocityBytes, offset + 6))
            if (reactive >= 0.999f) reactivePixels++
            val speedX = velocityX * width
            val speedY = velocityY * height
            val speed = kotlin.math.sqrt(speedX * speedX + speedY * speedY)
            speedSum += speed
            if (speed > maxSpeed) maxSpeed = speed
        }
        return VelocityCaptureStats(
            width = width,
            height = height,
            objectPixels = objectPixels,
            backgroundPixels = width * height - objectPixels,
            distinctObjectIds = ids.size,
            meanObjectSpeedPixels =
                if (objectPixels == 0) 0f else (speedSum / objectPixels).toFloat(),
            maxObjectSpeedPixels = maxSpeed,
            reactivePixels = reactivePixels,
        )
    }

    private fun readHalf(
        bytes: ByteArray,
        offset: Int,
    ): Int = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    /** Encodes one RGBA16F texel; test/capture fixture helper. */
    public fun encodeTexel(
        r: Float,
        g: Float,
        b: Float,
        a: Float,
    ): ByteArray {
        val bytes = ByteArray(8)
        val values = floatArrayOf(r, g, b, a)
        for (channel in 0..3) {
            val half = HalfFloat.floatToHalf(values[channel])
            bytes[channel * 2] = (half and 0xFF).toByte()
            bytes[channel * 2 + 1] = ((half ushr 8) and 0xFF).toByte()
        }
        return bytes
    }
}
