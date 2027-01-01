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

/*
 * Shared compute-pass infrastructure for wave 7.
 *
 * Every GPU pass in this wave (clustered light assignment, TAA, Hi-Z,
 * SSR, froxel volumetrics, decals, virtual-texture feedback, particle
 * emission) is a hand-assembled SPIR-V compute module over SSBOs and
 * storage images. Writing each one directly against SpirvAssembler
 * repeats the same declaration boilerplate and the same structured
 * control-flow shapes, and the wave-4/6 driver rejections all came
 * from getting one of those details subtly wrong (nested Block
 * structs, missing ArrayStride, write encoded as read, entry-point
 * interface omissions). ComputeShaderBuilder centralises the shapes
 * that are known to be accepted by lavapipe and MoltenVK:
 *
 *  - SSBOs are `struct { runtimeArray<T> data; }` with Block on the
 *    outer struct only, ArrayStride on the array, Offset 0 on the
 *    member. T is vec4/uint/float or a plain (non-Block) struct of
 *    vec4s, so no nested Block ever appears.
 *  - Storage images declare NonReadable when write-only and
 *    NonWritable when read-only, and Rgba8 declares the
 *    StorageImageExtendedFormats capability.
 *  - Push constants are one Block struct of vec4s (optionally led by
 *    a mat4), members at explicit offsets.
 *  - Loops and selections use function-scope variables instead of
 *    OpPhi: header block loads the induction variable, OpLoopMerge
 *    names merge/continue, the continue block increments. This is
 *    the shape glslang emits for simple loops and every driver in CI
 *    accepts it.
 *
 * VulkanComputePass is the matching runtime: shader module, set
 * layout, pipeline layout, descriptor pool and compute pipeline as
 * one owned bundle, with per-slot descriptor sets so frames in
 * flight never rewrite a set the GPU may still be reading.
 */

/** Workgroup-count math shared by every dispatch in this wave. */
public object ComputeDispatch {
    /** Vulkan guarantees at least 65535 workgroups per dimension. */
    public const val MAX_GROUPS_PER_DIMENSION: Int = 65535

    public fun groups1d(
        invocations: Int,
        localSize: Int,
    ): Int {
        require(invocations >= 0) { "invocations must be >= 0" }
        require(localSize > 0) { "localSize must be positive" }
        if (invocations == 0) return 0
        val groups = (invocations + localSize - 1) / localSize
        require(groups <= MAX_GROUPS_PER_DIMENSION) {
            "$invocations invocations at local size $localSize needs $groups workgroups, " +
                "above the guaranteed $MAX_GROUPS_PER_DIMENSION"
        }
        return groups
    }

    public fun groups2d(
        width: Int,
        height: Int,
        localX: Int,
        localY: Int,
    ): Pair<Int, Int> = groups1d(width, localX) to groups1d(height, localY)

    /** True when a 1D dispatch of [invocations] fits one dispatch. */
    public fun fitsSingleDispatch(
        invocations: Int,
        localSize: Int,
    ): Boolean = invocations >= 0 && (invocations + localSize - 1) / localSize <= MAX_GROUPS_PER_DIMENSION
}

/** Access pattern of a storage image / SSBO declaration. */
public enum class ComputeAccess {
    READ_ONLY,
    WRITE_ONLY,
    READ_WRITE,
}

/**
 * One declared SSBO: `struct { T data[]; }` at [binding]. Element
 * addressing goes through [elementPointer]/[fieldPointer] so call
 * sites never rebuild access chains by hand.
 */
public class ComputeBufferDecl internal constructor(
    public val binding: Int,
    public val variableId: Int,
    public val elementType: Int,
    public val elementStrideBytes: Int,
    internal val fieldTypes: List<Int>,
) {
    /** True when elements are structs of vec4 fields. */
    public val isStructElement: Boolean
        get() = fieldTypes.isNotEmpty()
}

/** One declared storage image at [binding]. */
public class ComputeImageDecl internal constructor(
    public val binding: Int,
    public val variableId: Int,
    public val imageType: Int,
    public val spirvFormat: Int,
)

/**
 * Builder for one compute module. Declare buffers/images/push
 * constants first, then [beginBody], emit code through the helpers,
 * then [finish]. The entry point interface lists every global, as
 * SPIR-V 1.4 requires; the assembler filters it for older versions.
 */
@Suppress("TooManyFunctions")
public class ComputeShaderBuilder(
    public val apiVersion: VulkanVersion = VulkanVersion(1, 0, 0),
    public val localSizeX: Int = 64,
    public val localSizeY: Int = 1,
    public val localSizeZ: Int = 1,
) {
    public val module: SpirvAssembler = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))

    private val globals: MutableList<Int> = mutableListOf()
    private val locals: MutableList<Pair<Int, Int>> = mutableListOf()
    private var function: SpirvFunction? = null
    private var globalIdVariable: Int = 0
    private var pushVariable: Int = 0
    private var pushVec4Count: Int = 0
    private var pushHasMatrix: Boolean = false
    private var bodyStarted: Boolean = false

    init {
        require(localSizeX > 0 && localSizeY > 0 && localSizeZ > 0) { "local size must be positive" }
        require(localSizeX * localSizeY * localSizeZ <= 1024) {
            "local size ${localSizeX}x${localSizeY}x$localSizeZ exceeds 1024 invocations"
        }
        module.capability(SpirvEnum.CAPABILITY_SHADER)
    }

    // -- types -------------------------------------------------------

    public val floatType: Int get() = module.typeFloat()
    public val intType: Int get() = module.typeInt()
    public val uintType: Int get() = module.typeInt(signed = false)
    public val boolType: Int get() = module.typeBool()
    public val vec2Type: Int get() = module.typeVector(floatType, 2)
    public val vec3Type: Int get() = module.typeVector(floatType, 3)
    public val vec4Type: Int get() = module.typeVector(floatType, 4)
    public val ivec2Type: Int get() = module.typeVector(intType, 2)
    public val uvec3Type: Int get() = module.typeVector(uintType, 3)
    public val mat4Type: Int get() = module.typeMatrix(vec4Type, 4)

    public fun constFloat(value: Float): Int = module.constantFloat(value)

    public fun constInt(value: Int): Int = module.constantInt(value)

    public fun constUint(value: Int): Int = module.constantUint(value)

    public fun constVec4(
        x: Float,
        y: Float,
        z: Float,
        w: Float,
    ): Int =
        module.constantComposite(
            vec4Type,
            listOf(constFloat(x), constFloat(y), constFloat(z), constFloat(w)),
        )

    public fun constVec3(
        x: Float,
        y: Float,
        z: Float,
    ): Int = module.constantComposite(vec3Type, listOf(constFloat(x), constFloat(y), constFloat(z)))

    // -- declarations ------------------------------------------------

    /**
     * Declares an SSBO of vec4 elements (16-byte stride): the shape
     * most passes want (lights, froxels, decal records, particles).
     */
    public fun bufferVec4(
        binding: Int,
        name: String,
        access: ComputeAccess = ComputeAccess.READ_WRITE,
    ): ComputeBufferDecl = declareBuffer(binding, name, vec4Type, 16, emptyList(), access)

    /** SSBO of uint elements (4-byte stride): index lists, counters. */
    public fun bufferUint(
        binding: Int,
        name: String,
        access: ComputeAccess = ComputeAccess.READ_WRITE,
    ): ComputeBufferDecl = declareBuffer(binding, name, uintType, 4, emptyList(), access)

    /** SSBO of float elements (4-byte stride): depth pyramids. */
    public fun bufferFloat(
        binding: Int,
        name: String,
        access: ComputeAccess = ComputeAccess.READ_WRITE,
    ): ComputeBufferDecl = declareBuffer(binding, name, floatType, 4, emptyList(), access)

    /**
     * SSBO whose elements are structs of [fieldCount] vec4 fields
     * (stride 16*fieldCount, fields at 16-byte offsets). The inner
     * struct is deliberately not Block-decorated: nested Block is
     * what lavapipe rejected in wave 6.
     */
    public fun bufferStructVec4(
        binding: Int,
        name: String,
        fieldCount: Int,
        access: ComputeAccess = ComputeAccess.READ_WRITE,
    ): ComputeBufferDecl {
        require(fieldCount > 0) { "fieldCount must be positive" }
        val structType = module.typeStruct(List(fieldCount) { vec4Type })
        for (field in 0 until fieldCount) {
            module.memberDecorate(structType, field, SpirvEnum.DECORATION_OFFSET, field * 16)
        }
        return declareBuffer(
            binding,
            name,
            structType,
            fieldCount * 16,
            List(fieldCount) { vec4Type },
            access,
        )
    }

    private fun declareBuffer(
        binding: Int,
        name: String,
        elementType: Int,
        strideBytes: Int,
        fieldTypes: List<Int>,
        access: ComputeAccess,
    ): ComputeBufferDecl {
        check(!bodyStarted) { "declare buffers before beginBody()" }
        val arrayType = module.typeRuntimeArray(elementType)
        module.decorate(arrayType, ComputeDecorations.ARRAY_STRIDE, strideBytes)
        val structType = module.typeStruct(listOf(arrayType))
        module.decorate(structType, SpirvEnum.DECORATION_BLOCK)
        module.memberDecorate(structType, 0, SpirvEnum.DECORATION_OFFSET, 0)
        val variable = module.globalVariable(SpirvEnum.STORAGE_BUFFER, structType, name)
        module.decorate(variable, SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(variable, SpirvEnum.DECORATION_BINDING, binding)
        when (access) {
            ComputeAccess.READ_ONLY -> module.decorate(variable, VulkanComputeShaders.DECORATION_NON_WRITABLE)
            ComputeAccess.WRITE_ONLY -> module.decorate(variable, VulkanComputeShaders.DECORATION_NON_READABLE)
            ComputeAccess.READ_WRITE -> Unit
        }
        globals += variable
        return ComputeBufferDecl(binding, variable, elementType, strideBytes, fieldTypes)
    }

    /**
     * Declares a storage image. [spirvFormat] is the SPIR-V
     * ImageFormat enumerant (Rgba16f=2, Rgba8=4, R32f=3); Rgba8 also
     * pulls in the extended-formats capability.
     */
    public fun storageImage(
        binding: Int,
        name: String,
        spirvFormat: Int = VulkanComputeShaders.IMAGE_FORMAT_RGBA16F,
        access: ComputeAccess = ComputeAccess.READ_WRITE,
    ): ComputeImageDecl {
        check(!bodyStarted) { "declare images before beginBody()" }
        if (spirvFormat == VulkanComputeShaders.IMAGE_FORMAT_RGBA8) {
            module.capability(VulkanComputeShaders.CAPABILITY_STORAGE_IMAGE_EXTENDED_FORMATS)
        }
        val imageType = module.typeStorageImage(spirvFormat)
        val variable = module.globalVariable(SpirvEnum.STORAGE_UNIFORM_CONSTANT, imageType, name)
        module.decorate(variable, SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(variable, SpirvEnum.DECORATION_BINDING, binding)
        when (access) {
            ComputeAccess.READ_ONLY -> module.decorate(variable, VulkanComputeShaders.DECORATION_NON_WRITABLE)
            ComputeAccess.WRITE_ONLY -> module.decorate(variable, VulkanComputeShaders.DECORATION_NON_READABLE)
            ComputeAccess.READ_WRITE -> Unit
        }
        globals += variable
        return ComputeImageDecl(binding, variable, imageType, spirvFormat)
    }

    /** Combined image sampler (sampled texture) at [binding]. */
    public fun sampledImage(
        binding: Int,
        name: String,
    ): Int {
        check(!bodyStarted) { "declare images before beginBody()" }
        val variable =
            module.globalVariable(SpirvEnum.STORAGE_UNIFORM_CONSTANT, module.typeSampledImage2D(), name)
        module.decorate(variable, SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(variable, SpirvEnum.DECORATION_BINDING, binding)
        globals += variable
        return variable
    }

    /**
     * Push-constant block of [vec4Count] vec4s, optionally led by a
     * mat4 at offset 0 (vec4s then start at byte 64). Total size is
     * (vec4Count + if matrix 4 else 0) * 16 bytes and must fit the
     * 128 bytes every Vulkan device guarantees.
     */
    public fun pushConstants(
        vec4Count: Int,
        withMatrix: Boolean = false,
    ): Int {
        check(!bodyStarted) { "declare push constants before beginBody()" }
        check(pushVariable == 0) { "push constants already declared" }
        require(vec4Count >= 0) { "vec4Count must be >= 0" }
        require(vec4Count > 0 || withMatrix) { "push block must not be empty" }
        val totalBytes = (vec4Count + if (withMatrix) 4 else 0) * 16
        require(totalBytes <= 128) {
            "push block $totalBytes bytes exceeds the 128-byte Vulkan guarantee"
        }
        val members = mutableListOf<Int>()
        if (withMatrix) members += mat4Type
        if (vec4Count > 0) {
            val arrayType = module.typeArray(vec4Type, module.constantInt(vec4Count))
            module.decorate(arrayType, ComputeDecorations.ARRAY_STRIDE, 16)
            members += arrayType
        }
        val structType = module.typeStruct(members)
        module.decorate(structType, SpirvEnum.DECORATION_BLOCK)
        var memberIndex = 0
        if (withMatrix) {
            module.memberDecorate(structType, memberIndex, SpirvEnum.DECORATION_OFFSET, 0)
            module.memberDecorate(structType, memberIndex, ComputeDecorations.COL_MAJOR)
            module.memberDecorate(structType, memberIndex, ComputeDecorations.MATRIX_STRIDE, 16)
            memberIndex++
        }
        if (vec4Count > 0) {
            module.memberDecorate(
                structType,
                memberIndex,
                SpirvEnum.DECORATION_OFFSET,
                if (withMatrix) 64 else 0,
            )
        }
        pushVariable = module.globalVariable(SpirvEnum.STORAGE_PUSH_CONSTANT, structType, "push")
        pushVec4Count = vec4Count
        pushHasMatrix = withMatrix
        globals += pushVariable
        return totalBytes
    }

    public val pushConstantBytes: Int
        get() = (pushVec4Count + if (pushHasMatrix) 4 else 0) * 16

    /**
     * Function-scope variable. Declare before [beginBody]; the
     * OpVariable is emitted in the entry block as SPIR-V requires.
     * Returns the variable id for load/store.
     */
    public fun localVar(type: Int): Int {
        check(!bodyStarted) { "declare locals before beginBody()" }
        val id = module.newId()
        locals += id to type
        return id
    }

    // -- body --------------------------------------------------------

    public val fn: SpirvFunction
        get() = function ?: error("beginBody() not called")

    /** Opens the function, declares gl_GlobalInvocationID, entry block. */
    public fun beginBody(): ComputeShaderBuilder {
        check(!bodyStarted) { "body already started" }
        bodyStarted = true
        globalIdVariable =
            module.globalVariable(SpirvEnum.STORAGE_INPUT, uvec3Type, "gl_GlobalInvocationID")
        module.decorate(globalIdVariable, SpirvEnum.DECORATION_BUILT_IN, 28)
        globals += globalIdVariable
        val created = module.function(VulkanShaders.ENTRY_POINT)
        function = created
        module.entryPoint(
            SpirvEnum.EXEC_GL_COMPUTE,
            created.functionId,
            VulkanShaders.ENTRY_POINT,
            globals.toList(),
        )
        module.executionMode(
            created.functionId,
            SpirvEnum.MODE_LOCAL_SIZE,
            localSizeX,
            localSizeY,
            localSizeZ,
        )
        created.label()
        for ((id, type) in locals) {
            val pointerType = module.typePointer(SpirvEnum.STORAGE_FUNCTION, type)
            created.emit(SpirvOp.VARIABLE, pointerType, id, SpirvEnum.STORAGE_FUNCTION)
        }
        return this
    }

    /** Closes the function and returns the module words. */
    public fun finish(): IntArray {
        fn.returnVoid()
        fn.finish()
        return module.build()
    }

    /** gl_GlobalInvocationID as uvec3. */
    public fun globalId(): Int = fn.load(uvec3Type, globalIdVariable)

    /** One component of gl_GlobalInvocationID (0=x, 1=y, 2=z). */
    public fun globalIdComponent(component: Int): Int {
        require(component in 0..2) { "component must be 0..2" }
        return fn.extract(uintType, globalId(), component)
    }

    // -- push constant loads ------------------------------------------

    /** Push vec4 [index] (0-based among the vec4s, after any matrix). */
    public fun pushVec4(index: Int): Int {
        require(index in 0 until pushVec4Count) { "push vec4 $index out of range" }
        val member = if (pushHasMatrix) 1 else 0
        val pointerType = module.typePointer(SpirvEnum.STORAGE_PUSH_CONSTANT, vec4Type)
        val pointer =
            fn.accessChain(pointerType, pushVariable, listOf(constInt(member), constInt(index)))
        return fn.load(vec4Type, pointer)
    }

    /** One component of push vec4 [index]. */
    public fun pushComponent(
        index: Int,
        component: Int,
    ): Int = fn.extract(floatType, pushVec4(index), component)

    /** The leading push mat4 (requires pushConstants(withMatrix=true)). */
    public fun pushMatrix(): Int {
        check(pushHasMatrix) { "push block has no matrix" }
        val pointerType = module.typePointer(SpirvEnum.STORAGE_PUSH_CONSTANT, mat4Type)
        val pointer = fn.accessChain(pointerType, pushVariable, listOf(constInt(0)))
        return fn.load(mat4Type, pointer)
    }

    // -- buffer access --------------------------------------------------

    /** Pointer to element [index] (uint id) of [buffer]. */
    public fun elementPointer(
        buffer: ComputeBufferDecl,
        index: Int,
    ): Int {
        val pointerType = module.typePointer(SpirvEnum.STORAGE_BUFFER, buffer.elementType)
        return fn.accessChain(pointerType, buffer.variableId, listOf(constInt(0), index))
    }

    /** Pointer to vec4 field [field] of struct element [index]. */
    public fun fieldPointer(
        buffer: ComputeBufferDecl,
        index: Int,
        field: Int,
    ): Int {
        require(buffer.isStructElement) { "buffer at binding ${buffer.binding} has no struct fields" }
        require(field in buffer.fieldTypes.indices) { "field $field out of range" }
        val pointerType = module.typePointer(SpirvEnum.STORAGE_BUFFER, vec4Type)
        return fn.accessChain(
            pointerType,
            buffer.variableId,
            listOf(constInt(0), index, constInt(field)),
        )
    }

    public fun loadElement(
        buffer: ComputeBufferDecl,
        index: Int,
    ): Int = fn.load(buffer.elementType, elementPointer(buffer, index))

    public fun storeElement(
        buffer: ComputeBufferDecl,
        index: Int,
        value: Int,
    ) {
        fn.store(elementPointer(buffer, index), value)
    }

    public fun loadField(
        buffer: ComputeBufferDecl,
        index: Int,
        field: Int,
    ): Int = fn.load(vec4Type, fieldPointer(buffer, index, field))

    public fun storeField(
        buffer: ComputeBufferDecl,
        index: Int,
        field: Int,
        value: Int,
    ) {
        fn.store(fieldPointer(buffer, index, field), value)
    }

    /** atomicAdd on a uint element; returns the previous value. */
    public fun atomicAddUint(
        buffer: ComputeBufferDecl,
        index: Int,
        value: Int,
    ): Int =
        fn.result(
            ParticleCountShader.OP_ATOMIC_I_ADD,
            uintType,
            elementPointer(buffer, index),
            constUint(1), // scope: Device
            constUint(0), // semantics: None (barrier orders the consumer)
            value,
        )

    // -- image access ---------------------------------------------------

    /** ivec2 coordinate from uint invocation components. */
    public fun imageCoordinate(
        x: Int,
        y: Int,
    ): Int =
        fn.construct(
            ivec2Type,
            listOf(
                fn.result(SpirvOp.CONVERT_U_TO_F, floatType, x).let {
                    fn.result(SpirvOp.CONVERT_F_TO_S, intType, it)
                },
                fn.result(SpirvOp.CONVERT_U_TO_F, floatType, y).let {
                    fn.result(SpirvOp.CONVERT_F_TO_S, intType, it)
                },
            ),
        )

    /** ivec2 coordinate from signed int ids. */
    public fun imageCoordinateSigned(
        x: Int,
        y: Int,
    ): Int = fn.construct(ivec2Type, listOf(x, y))

    public fun imageRead(
        image: ComputeImageDecl,
        coordinate: Int,
    ): Int {
        val loaded = fn.load(image.imageType, image.variableId)
        return fn.result(SpirvAssembler.OP_IMAGE_READ, vec4Type, loaded, coordinate)
    }

    public fun imageWrite(
        image: ComputeImageDecl,
        coordinate: Int,
        texel: Int,
    ) {
        val loaded = fn.load(image.imageType, image.variableId)
        fn.emit(SpirvAssembler.OP_IMAGE_WRITE, loaded, coordinate, texel)
    }

    /** Samples a combined image sampler at [uv] (vec2 id). */
    public fun sampleImage(
        sampledVariable: Int,
        uv: Int,
    ): Int {
        val loaded = fn.load(module.typeSampledImage2D(), sampledVariable)
        return fn.sampleImplicitLod(vec4Type, loaded, uv)
    }

    // -- arithmetic helpers ----------------------------------------------

    public fun fAdd(
        a: Int,
        b: Int,
    ): Int = fn.fAdd(floatType, a, b)

    public fun fSub(
        a: Int,
        b: Int,
    ): Int = fn.fSub(floatType, a, b)

    public fun fMul(
        a: Int,
        b: Int,
    ): Int = fn.fMul(floatType, a, b)

    public fun fDiv(
        a: Int,
        b: Int,
    ): Int = fn.fDiv(floatType, a, b)

    public fun fNeg(a: Int): Int = fn.fNegate(floatType, a)

    public fun vAdd(
        type: Int,
        a: Int,
        b: Int,
    ): Int = fn.fAdd(type, a, b)

    public fun vSub(
        type: Int,
        a: Int,
        b: Int,
    ): Int = fn.fSub(type, a, b)

    public fun vMul(
        type: Int,
        a: Int,
        b: Int,
    ): Int = fn.fMul(type, a, b)

    public fun vScale(
        type: Int,
        vector: Int,
        scalar: Int,
    ): Int = fn.vectorTimesScalar(type, vector, scalar)

    public fun dot3(
        a: Int,
        b: Int,
    ): Int = fn.dot(floatType, a, b)

    public fun extract(
        vector: Int,
        component: Int,
    ): Int = fn.extract(floatType, vector, component)

    public fun vec3Of(
        x: Int,
        y: Int,
        z: Int,
    ): Int = fn.construct(vec3Type, listOf(x, y, z))

    public fun vec4Of(
        x: Int,
        y: Int,
        z: Int,
        w: Int,
    ): Int = fn.construct(vec4Type, listOf(x, y, z, w))

    public fun xyz(vector: Int): Int = fn.shuffle(vec3Type, vector, vector, listOf(0, 1, 2))

    public fun ext(
        instruction: Int,
        vararg operands: Int,
    ): Int = fn.extInst(floatType, module.importGlslStd450(), instruction, *operands)

    public fun extVec(
        type: Int,
        instruction: Int,
        vararg operands: Int,
    ): Int = fn.extInst(type, module.importGlslStd450(), instruction, *operands)

    public fun fMin(
        a: Int,
        b: Int,
    ): Int = ext(GlslStd450Ops.F_MIN, a, b)

    public fun fMax(
        a: Int,
        b: Int,
    ): Int = ext(GlslStd450Ops.F_MAX, a, b)

    public fun fClamp(
        value: Int,
        low: Int,
        high: Int,
    ): Int = ext(GlslStd450Ops.F_CLAMP, value, low, high)

    public fun fMix(
        a: Int,
        b: Int,
        t: Int,
    ): Int = ext(GlslStd450Ops.F_MIX, a, b, t)

    public fun vMin(
        type: Int,
        a: Int,
        b: Int,
    ): Int = extVec(type, GlslStd450Ops.F_MIN, a, b)

    public fun vMax(
        type: Int,
        a: Int,
        b: Int,
    ): Int = extVec(type, GlslStd450Ops.F_MAX, a, b)

    public fun vClamp(
        type: Int,
        value: Int,
        low: Int,
        high: Int,
    ): Int = extVec(type, GlslStd450Ops.F_CLAMP, value, low, high)

    public fun sqrt(value: Int): Int = ext(GlslStd450Ops.SQRT, value)

    public fun sin(value: Int): Int = ext(GlslStd450Ops.SIN, value)

    public fun cos(value: Int): Int = ext(GlslStd450Ops.COS, value)

    public fun exp(value: Int): Int = ext(GlslStd450Ops.EXP, value)

    public fun log(value: Int): Int = ext(GlslStd450Ops.LOG, value)

    public fun pow(
        base: Int,
        exponent: Int,
    ): Int = ext(GlslStd450Ops.POW, base, exponent)

    public fun floor(value: Int): Int = ext(GlslStd450Ops.FLOOR, value)

    public fun length3(vector: Int): Int = ext(GlslStd450Ops.LENGTH, vector)

    public fun normalize3(vector: Int): Int = extVec(vec3Type, GlslStd450Ops.NORMALIZE, vector)

    public fun fLess(
        a: Int,
        b: Int,
    ): Int = fn.fOrdLessThan(boolType, a, b)

    public fun fGreater(
        a: Int,
        b: Int,
    ): Int = fn.fOrdGreaterThan(boolType, a, b)

    public fun fLessEq(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.F_ORD_LESS_THAN_EQUAL, boolType, a, b)

    public fun fGreaterEq(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.F_ORD_GREATER_THAN_EQUAL, boolType, a, b)

    public fun uLess(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.U_LESS_THAN, boolType, a, b)

    public fun uGreaterEq(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.U_GREATER_THAN_EQUAL, boolType, a, b)

    public fun iLess(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.S_LESS_THAN, boolType, a, b)

    public fun and(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.LOGICAL_AND, boolType, a, b)

    public fun or(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.LOGICAL_OR, boolType, a, b)

    public fun not(a: Int): Int = fn.result(SpirvOp.LOGICAL_NOT, boolType, a)

    public fun selectFloat(
        condition: Int,
        trueValue: Int,
        falseValue: Int,
    ): Int = fn.select(floatType, condition, trueValue, falseValue)

    public fun selectUint(
        condition: Int,
        trueValue: Int,
        falseValue: Int,
    ): Int = fn.select(uintType, condition, trueValue, falseValue)

    public fun selectInt(
        condition: Int,
        trueValue: Int,
        falseValue: Int,
    ): Int = fn.select(intType, condition, trueValue, falseValue)

    public fun selectVec(
        type: Int,
        condition: Int,
        trueValue: Int,
        falseValue: Int,
    ): Int = fn.select(type, condition, trueValue, falseValue)

    public fun uintToFloat(value: Int): Int = fn.result(SpirvOp.CONVERT_U_TO_F, floatType, value)

    public fun intToFloat(value: Int): Int = fn.result(SpirvOp.CONVERT_S_TO_F, floatType, value)

    public fun floatToUint(value: Int): Int = fn.result(SpirvOp.CONVERT_F_TO_U, uintType, value)

    public fun floatToInt(value: Int): Int = fn.result(SpirvOp.CONVERT_F_TO_S, intType, value)

    public fun uAdd(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.I_ADD, uintType, a, b)

    public fun uSub(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.I_SUB, uintType, a, b)

    public fun uMul(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.I_MUL, uintType, a, b)

    public fun uDiv(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.U_DIV, uintType, a, b)

    public fun uMod(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.U_MOD, uintType, a, b)

    public fun iAdd(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.I_ADD, intType, a, b)

    public fun iSub(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.I_SUB, intType, a, b)

    public fun iMul(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.I_MUL, intType, a, b)

    public fun bitAnd(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.BITWISE_AND, uintType, a, b)

    public fun bitOr(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.BITWISE_OR, uintType, a, b)

    public fun bitXor(
        a: Int,
        b: Int,
    ): Int = fn.binary(SpirvOp.BITWISE_XOR, uintType, a, b)

    public fun shiftRight(
        a: Int,
        bits: Int,
    ): Int = fn.binary(SpirvOp.SHIFT_RIGHT_LOGICAL, uintType, a, bits)

    public fun shiftLeft(
        a: Int,
        bits: Int,
    ): Int = fn.binary(SpirvOp.SHIFT_LEFT_LOGICAL, uintType, a, bits)

    // -- structured control flow ------------------------------------------

    /** if (condition) { thenBlock } — no else. */
    public fun ifThen(
        condition: Int,
        thenBlock: () -> Unit,
    ) {
        val thenLabel = fn.newLabel()
        val mergeLabel = fn.newLabel()
        fn.selectionMerge(mergeLabel)
        fn.branchConditional(condition, thenLabel, mergeLabel)
        fn.emitLabel(thenLabel)
        thenBlock()
        fn.branch(mergeLabel)
        fn.emitLabel(mergeLabel)
    }

    /** if (condition) { thenBlock } else { elseBlock }. */
    public fun ifElse(
        condition: Int,
        thenBlock: () -> Unit,
        elseBlock: () -> Unit,
    ) {
        val thenLabel = fn.newLabel()
        val elseLabel = fn.newLabel()
        val mergeLabel = fn.newLabel()
        fn.selectionMerge(mergeLabel)
        fn.branchConditional(condition, thenLabel, elseLabel)
        fn.emitLabel(thenLabel)
        thenBlock()
        fn.branch(mergeLabel)
        fn.emitLabel(elseLabel)
        elseBlock()
        fn.branch(mergeLabel)
        fn.emitLabel(mergeLabel)
    }

    /**
     * Counted loop over a uint induction variable:
     * for (i = start; i < endExclusive; i++) body(i).
     * [induction] must be a localVar(uintType) declared up front.
     * The body receives a freshly loaded i each iteration and may
     * contain nested selections/loops but no early return (returning
     * from inside a loop construct is legal SPIR-V, but keeping the
     * shape uniform is what the driver matrix in CI is known to
     * accept; use a flag variable instead).
     */
    public fun forLoopUint(
        induction: Int,
        start: Int,
        endExclusive: Int,
        body: (Int) -> Unit,
    ) {
        fn.store(induction, start)
        val headerLabel = fn.newLabel()
        val bodyLabel = fn.newLabel()
        val continueLabel = fn.newLabel()
        val mergeLabel = fn.newLabel()
        fn.branch(headerLabel)
        fn.emitLabel(headerLabel)
        val current = fn.load(uintType, induction)
        val condition = uLess(current, endExclusive)
        fn.emit(SpirvOp.LOOP_MERGE, mergeLabel, continueLabel, 0)
        fn.branchConditional(condition, bodyLabel, mergeLabel)
        fn.emitLabel(bodyLabel)
        body(fn.load(uintType, induction))
        fn.branch(continueLabel)
        fn.emitLabel(continueLabel)
        val incremented = uAdd(fn.load(uintType, induction), constUint(1))
        fn.store(induction, incremented)
        fn.branch(headerLabel)
        fn.emitLabel(mergeLabel)
    }

    /**
     * Early-exit guard at function top level:
     * if (!condition) return; — emitted as a selection whose merge
     * block is the rest of the function, so it must be called before
     * any other control flow and the caller continues in [rest].
     */
    public fun guardReturn(
        condition: Int,
        rest: () -> Unit,
    ) {
        val mergeLabel = fn.newLabel()
        val returnLabel = fn.newLabel()
        fn.selectionMerge(mergeLabel)
        fn.branchConditional(condition, mergeLabel, returnLabel)
        fn.emitLabel(returnLabel)
        fn.returnVoid()
        fn.emitLabel(mergeLabel)
        rest()
    }
}

/** GLSL.std.450 enumerants beyond the internal table in VulkanSpirv. */
public object GlslStd450Ops {
    public const val F_ABS: Int = 4
    public const val F_SIGN: Int = 6
    public const val FLOOR: Int = 8
    public const val FRACT: Int = 10
    public const val SIN: Int = 13
    public const val COS: Int = 14
    public const val POW: Int = 26
    public const val EXP: Int = 27
    public const val LOG: Int = 28
    public const val SQRT: Int = 31
    public const val INVERSE_SQRT: Int = 32
    public const val F_MIN: Int = 37
    public const val F_MAX: Int = 40
    public const val F_CLAMP: Int = 43
    public const val F_MIX: Int = 46
    public const val LENGTH: Int = 66
    public const val CROSS: Int = 68
    public const val NORMALIZE: Int = 69
}

/** SPIR-V decoration enumerants the compute builder emits. */
public object ComputeDecorations {
    public const val COL_MAJOR: Int = 5
    public const val ARRAY_STRIDE: Int = 6
    public const val MATRIX_STRIDE: Int = 7
}

/**
 * Owned compute pipeline bundle: module + set layout + pipeline
 * layout + pool + pipeline, with [slots] descriptor sets allocated
 * up front. Callers write each slot's descriptors once (buffers and
 * images are persistent) and record dispatches per frame slot, so a
 * set is never rewritten while a previous frame may still read it.
 */
public class VulkanComputePass private constructor(
    public val label: String,
    public val descriptorLayout: DescriptorSetLayout,
    public val pushConstantBytes: Int,
    private val shader: VulkanShaderModule,
    private val setLayout: VulkanDescriptorSetLayout,
    private val pipelineLayout: VulkanPipelineLayout,
    private val pool: VulkanDescriptorPool,
    private val pipeline: VulkanComputePipeline,
    private val sets: List<Long>,
) : AutoCloseable {
    private var closed: Boolean = false

    public val slotCount: Int
        get() = sets.size

    public fun descriptorSet(slot: Int): Long {
        require(slot in sets.indices) { "slot $slot out of range 0..${sets.size - 1}" }
        return sets[slot]
    }

    public fun writeBuffer(
        slot: Int,
        binding: Int,
        buffer: VulkanBuffer,
        offset: Long = 0,
        range: Long = VK10.VK_WHOLE_SIZE,
    ) {
        pool.writeBuffer(descriptorSet(slot), binding, DescriptorKind.STORAGE_BUFFER, buffer.handle, offset, range)
    }

    public fun writeStorageImage(
        slot: Int,
        binding: Int,
        image: VulkanImage,
    ) {
        pool.writeStorageImage(descriptorSet(slot), binding, image.view)
    }

    public fun writeSampledImage(
        slot: Int,
        binding: Int,
        image: VulkanImage,
        sampler: VulkanSampler,
    ) {
        pool.writeCombinedImageSampler(descriptorSet(slot), binding, image.view, sampler.handle)
    }

    /** Records bind + push constants + dispatch for [slot]. */
    public fun recordDispatch(
        commandBuffer: VkCommandBuffer,
        slot: Int,
        groupsX: Int,
        groupsY: Int = 1,
        groupsZ: Int = 1,
        pushBytes: ByteArray? = null,
    ) {
        check(!closed) { "compute pass '$label' closed" }
        require(groupsX > 0 && groupsY > 0 && groupsZ > 0) { "dispatch groups must be positive" }
        pipeline.bind(commandBuffer)
        pipeline.bindDescriptorSet(commandBuffer, descriptorSet(slot))
        if (pushConstantBytes > 0) {
            val bytes = pushBytes ?: error("pass '$label' needs $pushConstantBytes push bytes")
            require(bytes.size == pushConstantBytes) {
                "pass '$label' push bytes ${bytes.size}, expected $pushConstantBytes"
            }
            MemoryStack.stackPush().use { stack ->
                val buffer = stack.malloc(bytes.size)
                buffer.put(bytes)
                buffer.flip()
                VK10.vkCmdPushConstants(
                    commandBuffer,
                    pipelineLayout.handle,
                    VK10.VK_SHADER_STAGE_COMPUTE_BIT,
                    0,
                    buffer,
                )
            }
        }
        VK10.vkCmdDispatch(commandBuffer, groupsX, groupsY, groupsZ)
    }

    override fun close() {
        if (closed) return
        closed = true
        pipeline.close()
        pool.close()
        pipelineLayout.close()
        setLayout.close()
        shader.close()
    }

    public companion object {
        /**
         * Creates the bundle. [bindings] are (binding, kind) pairs;
         * every binding is compute-stage. Throws [VulkanCallException]
         * with the exact operation/result when the driver rejects a
         * step — callers that offer a CPU fallback catch exactly that.
         */
        public fun create(
            backend: VulkanBackend,
            label: String,
            spirvWords: IntArray,
            bindings: List<Pair<Int, DescriptorKind>>,
            pushConstantBytes: Int = 0,
            slots: Int = 1,
        ): VulkanComputePass {
            require(slots > 0) { "slots must be positive" }
            require(bindings.isNotEmpty()) { "compute pass needs at least one binding" }
            val desc =
                DescriptorSetLayout(
                    bindings.map { (binding, kind) ->
                        DescriptorBinding(binding, kind, stages = setOf(ShaderStage.COMPUTE))
                    },
                )
            val shader = VulkanShaderModule.create(backend, ShaderStage.COMPUTE, spirvWords, label = label)
            var setLayout: VulkanDescriptorSetLayout? = null
            var pipelineLayout: VulkanPipelineLayout? = null
            var pool: VulkanDescriptorPool? = null
            try {
                setLayout = VulkanDescriptorSetLayout.create(backend, desc)
                val pushRanges =
                    if (pushConstantBytes > 0) {
                        listOf(
                            PushConstantRangeDesc(
                                stages = setOf(ShaderStage.COMPUTE),
                                offset = 0,
                                size = pushConstantBytes,
                            ),
                        )
                    } else {
                        emptyList()
                    }
                pipelineLayout = VulkanPipelineLayout.create(backend, listOf(setLayout), pushRanges)
                pool = VulkanDescriptorPool.create(backend, listOf(desc), setsPerLayout = slots)
                val pipeline = VulkanComputePipeline.create(backend, shader, pipelineLayout)
                val sets = List(slots) { pool.allocate(setLayout) }
                return VulkanComputePass(
                    label = label,
                    descriptorLayout = desc,
                    pushConstantBytes = pushConstantBytes,
                    shader = shader,
                    setLayout = setLayout,
                    pipelineLayout = pipelineLayout,
                    pool = pool,
                    pipeline = pipeline,
                    sets = sets,
                )
            } catch (failure: Throwable) {
                pool?.close()
                pipelineLayout?.close()
                setLayout?.close()
                shader.close()
                throw failure
            }
        }
    }
}

/** Precise buffer/image barriers and copies for compute passes. */
public object ComputeSync {
    /**
     * Global memory barrier. Compute passes that chain through
     * storage images in GENERAL layout get no synchronization from
     * layout transitions (same-layout transition is a no-op), so the
     * post stack orders its dispatches with this instead.
     */
    public fun memoryBarrier(
        commandBuffer: VkCommandBuffer,
        srcStage: Int,
        dstStage: Int,
        srcAccess: Int,
        dstAccess: Int,
    ) {
        MemoryStack.stackPush().use { stack ->
            val barrier =
                org.lwjgl.vulkan.VkMemoryBarrier
                    .calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                    .srcAccessMask(srcAccess)
                    .dstAccessMask(dstAccess)
            VK10.vkCmdPipelineBarrier(commandBuffer, srcStage, dstStage, 0, barrier, null, null)
        }
    }

    /** Compute-write -> compute-read/write global barrier. */
    public fun computeToCompute(commandBuffer: VkCommandBuffer) {
        memoryBarrier(
            commandBuffer,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
    }

    /** Buffer memory barrier with explicit stage/access masks. */
    @Suppress("LongParameterList")
    public fun bufferBarrier(
        commandBuffer: VkCommandBuffer,
        buffer: VulkanBuffer,
        srcStage: Int,
        dstStage: Int,
        srcAccess: Int,
        dstAccess: Int,
        offset: Long = 0,
        sizeBytes: Long = VK10.VK_WHOLE_SIZE,
    ) {
        MemoryStack.stackPush().use { stack ->
            val barrier =
                org.lwjgl.vulkan.VkBufferMemoryBarrier
                    .calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .buffer(buffer.handle)
                    .offset(offset)
                    .size(if (sizeBytes == VK10.VK_WHOLE_SIZE) buffer.sizeBytes - offset else sizeBytes)
                    .srcAccessMask(srcAccess)
                    .dstAccessMask(dstAccess)
            VK10.vkCmdPipelineBarrier(commandBuffer, srcStage, dstStage, 0, null, barrier, null)
        }
    }

    /** Compute-write -> fragment-read barrier for an SSBO. */
    public fun computeWriteToFragmentRead(
        commandBuffer: VkCommandBuffer,
        buffer: VulkanBuffer,
    ) {
        bufferBarrier(
            commandBuffer,
            buffer,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT,
        )
    }

    /** Compute-write -> compute-read barrier for an SSBO. */
    public fun computeWriteToComputeRead(
        commandBuffer: VkCommandBuffer,
        buffer: VulkanBuffer,
    ) {
        bufferBarrier(
            commandBuffer,
            buffer,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
        )
    }

    /** Host-write (mapped) -> compute-read barrier for an SSBO. */
    public fun hostWriteToComputeRead(
        commandBuffer: VkCommandBuffer,
        buffer: VulkanBuffer,
    ) {
        bufferBarrier(
            commandBuffer,
            buffer,
            VK10.VK_PIPELINE_STAGE_HOST_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK10.VK_ACCESS_HOST_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT,
        )
    }

    /** Records a buffer->image copy; image must be TRANSFER_DST. */
    public fun recordBufferToImage(
        commandBuffer: VkCommandBuffer,
        buffer: VulkanBuffer,
        image: VulkanImage,
    ) {
        recordCopy(commandBuffer, buffer, image, toImage = true)
    }

    /** Records an image->buffer copy; image must be TRANSFER_SRC. */
    public fun recordImageToBuffer(
        commandBuffer: VkCommandBuffer,
        image: VulkanImage,
        buffer: VulkanBuffer,
    ) {
        recordCopy(commandBuffer, buffer, image, toImage = false)
    }

    private fun recordCopy(
        commandBuffer: VkCommandBuffer,
        buffer: VulkanBuffer,
        image: VulkanImage,
        toImage: Boolean,
    ) {
        MemoryStack.stackPush().use { stack ->
            val region = VkBufferImageCopy.calloc(1, stack)
            region.bufferOffset(0).bufferRowLength(0).bufferImageHeight(0)
            region
                .imageSubresource()
                .aspectMask(image.aspectMask)
                .mipLevel(0)
                .baseArrayLayer(0)
                .layerCount(1)
            region
                .imageOffset()
                .x(0)
                .y(0)
                .z(0)
            region
                .imageExtent()
                .width(image.width)
                .height(image.height)
                .depth(1)
            if (toImage) {
                VK10.vkCmdCopyBufferToImage(
                    commandBuffer,
                    buffer.handle,
                    image.handle,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    region,
                )
            } else {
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

    /**
     * Uploads [bytes] into [image] through a staging buffer and leaves
     * it in [finalLayout] (GENERAL by default, ready for compute).
     * Synchronous; for setup and tests, not per-frame streaming.
     */
    public fun uploadImageBytes(
        backend: VulkanBackend,
        image: VulkanImage,
        bytes: ByteArray,
        finalLayout: Int = VK10.VK_IMAGE_LAYOUT_GENERAL,
    ) {
        val staging =
            backend.createBuffer(
                bytes.size.toLong(),
                setOf(BufferUsage.TRANSFER_SRC),
                MemoryKind.HOST_COHERENT,
                "compute-upload-staging",
            )
        try {
            backend.writeBuffer(staging, 0, bytes)
            backend.submitAndWait { commandBuffer ->
                image.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                recordBufferToImage(commandBuffer, staging, image)
                image.transition(commandBuffer, finalLayout)
            }
        } finally {
            backend.destroyBuffer(staging)
        }
    }

    /**
     * Reads [image] back to host bytes, restoring [restoreLayout]
     * afterwards. Synchronous; verification and capture path.
     */
    public fun readImageBytes(
        backend: VulkanBackend,
        image: VulkanImage,
        byteCount: Int,
        restoreLayout: Int = VK10.VK_IMAGE_LAYOUT_GENERAL,
    ): ByteArray {
        val readback =
            backend.createBuffer(
                byteCount.toLong(),
                setOf(BufferUsage.TRANSFER_DST),
                MemoryKind.HOST_COHERENT,
                "compute-readback",
            )
        try {
            backend.submitAndWait { commandBuffer ->
                image.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                recordImageToBuffer(commandBuffer, image, readback)
                image.transition(commandBuffer, restoreLayout)
            }
            return backend.readBuffer(readback, 0, byteCount)
        } finally {
            backend.destroyBuffer(readback)
        }
    }
}
