package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.SpirvEnum
import dev.ma3d.renderpbr.SpirvOp
import dev.ma3d.renderpbr.SpirvParser
import dev.ma3d.renderpbr.SpirvValidator

/**
 * Hand-assembled, Vulkan-valid SPIR-V for the native renderer.
 *
 * Why not render-pbr's SpirvCompiler? That lowering emits uniforms as
 * standalone variables (its own docs say so), which is not a legal Vulkan
 * uniform block: a real driver requires an OpTypeStruct decorated Block
 * with per-member Offset decorations, MatrixStride/ColMajor on matrix
 * members and ArrayStride on array types, plus OpMemberDecorate — none of
 * which the graph compiler produces. Feeding its output to lavapipe would
 * fail pipeline creation. This assembler therefore builds the two modules
 * the renderer needs (PBR vertex/fragment, plus a buffer-less triangle for
 * smoke tests) with exact block layout, and the layout constants below are
 * shared with the CPU-side uniform packing so the two cannot drift apart.
 *
 * The fragment shader is the same metallic-roughness model as the GL
 * backend (GGX + Smith + Schlick + hemispheric ambient + ACES), unrolled
 * over the fixed light array so no structured control flow is needed:
 * lights past the active count contribute exactly zero through a select.
 * Output is linear HDR after tonemapping; sRGB encoding is left to the
 * framebuffer format when it is an sRGB format, and applied in-shader only
 * when the uniform flag says the target is UNORM.
 */
public object VulkanShaderLayout {
    // Scene uniform block (set 0, binding 0), std140. See VulkanShaders.
    public const val UNIFORM_SET: Int = 0
    public const val UNIFORM_BINDING: Int = 0
    public const val SAMPLER_BINDING: Int = 1

    public const val OFFSET_VIEW_PROJECTION: Int = 0
    public const val OFFSET_CAMERA_POSITION: Int = 64
    public const val OFFSET_LIGHT_DIRECTIONS: Int = 80
    public const val OFFSET_LIGHT_COLORS: Int = 144
    public const val OFFSET_AMBIENT_SKY: Int = 208
    public const val OFFSET_AMBIENT_GROUND: Int = 224
    public const val OFFSET_MISC: Int = 240

    // Wave 6 clustered punctual lights: view matrix (for view depth),
    // grid shape, depth distribution and viewport, appended after the
    // original block so every earlier offset is unchanged.
    public const val OFFSET_VIEW_MATRIX: Int = 256
    public const val OFFSET_CLUSTER_GRID: Int = 320
    public const val OFFSET_CLUSTER_DEPTH: Int = 336
    public const val OFFSET_VIEWPORT: Int = 352

    // Cascaded shadow maps: 4 cascade view-projections, split depths,
    // params (cascadeCount, atlasSize, bias, texelSize).
    public const val OFFSET_SHADOW_MATRICES: Int = 368
    public const val OFFSET_SHADOW_SPLITS: Int = 624
    public const val OFFSET_SHADOW_PARAMS: Int = 640
    public const val UNIFORM_BLOCK_BYTES: Int = 656
    public const val SHADOW_BINDING: Int = 4
    public const val SHADOW_CASCADES: Int = 4
    public const val SHADOW_ATLAS_SIZE: Int = 2048
    public const val MAX_LIGHTS: Int = 4
    public const val LIGHT_ARRAY_STRIDE: Int = 16

    // Clustered-light SSBOs (set 0): flattened vec4 / uint runtime
    // arrays, never nested Block structs (see VulkanShaders.validate).
    public const val CLUSTER_LIGHTS_BINDING: Int = 2
    public const val CLUSTER_INDICES_BINDING: Int = 3
    public const val CLUSTER_TILES_X: Int = 16
    public const val CLUSTER_TILES_Y: Int = 9
    public const val CLUSTER_DEPTH_SLICES: Int = 24
    public const val CLUSTER_MAX_PER_CLUSTER: Int = 16
    public const val MAX_PUNCTUAL_LIGHTS: Int = 256
    public const val CLUSTER_COUNT: Int = CLUSTER_TILES_X * CLUSTER_TILES_Y * CLUSTER_DEPTH_SLICES

    // Push constants: model matrix + material. 112 bytes fits the 128-byte
    // minimum every Vulkan implementation guarantees.
    public const val PUSH_OFFSET_MODEL: Int = 0
    public const val PUSH_OFFSET_ALBEDO: Int = 64
    public const val PUSH_OFFSET_MATERIAL: Int = 80
    public const val PUSH_OFFSET_EMISSIVE: Int = 96
    public const val PUSH_CONSTANT_BYTES: Int = 112

    /** SPIR-V version word a device with [apiVersion] accepts. */
    public fun spirvVersionWord(apiVersion: VulkanVersion): Int =
        when {
            apiVersion >= VulkanVersion(1, 3, 0) -> 0x00010600
            apiVersion >= VulkanVersion(1, 2, 0) -> 0x00010500
            apiVersion >= VulkanVersion(1, 1, 0) -> 0x00010300
            else -> 0x00010000
        }
}

/**
 * Minimal SPIR-V assembler with correct section ordering and the
 * decorations Vulkan blocks require. Types/constants are deduplicated;
 * ids are allocated monotonically. Only the instruction subset the
 * built-in shaders use is exposed, which keeps every emitted module
 * auditable word by word in tests.
 */
public class SpirvAssembler(
    public val versionWord: Int = 0x00010000,
) {
    private class EntryPointDecl(
        val executionModel: Int,
        val functionId: Int,
        val name: String,
        val interfaceIds: List<Int>,
    )

    private var nextId: Int = 1
    private val capabilities: MutableSet<Int> = sortedSetOf()
    private var extInstImportId: Int = 0
    private val entryPoints: MutableList<EntryPointDecl> = mutableListOf()

    // Global variable id -> storage class, for entry-point interface rules.
    private val globalVariables: MutableMap<Int, Int> = mutableMapOf()
    private val executionModes: MutableList<IntArray> = mutableListOf()
    private val debugNames: MutableList<IntArray> = mutableListOf()
    private val memberNames: MutableList<IntArray> = mutableListOf()
    private val annotations: MutableList<IntArray> = mutableListOf()
    private val typesAndConstants: MutableList<IntArray> = mutableListOf()
    private val globals: MutableList<IntArray> = mutableListOf()
    private val functions: MutableList<IntArray> = mutableListOf()
    private val typeCache: MutableMap<String, Int> = mutableMapOf()
    private val constantCache: MutableMap<String, Int> = mutableMapOf()

    public fun newId(): Int = nextId++

    public val bound: Int
        get() = nextId

    public fun capability(capability: Int): SpirvAssembler {
        capabilities.add(capability)
        return this
    }

    public fun importGlslStd450(): Int {
        if (extInstImportId == 0) extInstImportId = newId()
        return extInstImportId
    }

    /**
     * Declares the entry point. [interfaceIds] must list every global
     * variable the module declares: since SPIR-V 1.4 the OpEntryPoint
     * interface operands are required to name all statically used global
     * variables (uniform/push-constant/sampler variables included, not
     * just Input/Output as in SPIR-V 1.3 and earlier). Drivers that
     * compile eagerly at vkCreateShaderModule — Mesa/lavapipe among
     * them — reject modules that omit them, which is exactly how the
     * wave-4 CI native tests failed while image upload passed. For
     * pre-1.4 version words [build] filters the list down to the
     * Input/Output variables those versions allow, so callers always
     * pass the complete list and the assembler emits the legal subset.
     */
    public fun entryPoint(
        executionModel: Int,
        functionId: Int,
        name: String,
        interfaceIds: List<Int>,
    ): SpirvAssembler {
        entryPoints.add(EntryPointDecl(executionModel, functionId, name, interfaceIds))
        return this
    }

    public fun executionMode(
        entryPointId: Int,
        mode: Int,
        vararg operands: Int,
    ): SpirvAssembler {
        executionModes.add(intArrayOf(entryPointId, mode) + operands)
        return this
    }

    public fun name(
        targetId: Int,
        name: String,
    ): SpirvAssembler {
        debugNames.add(intArrayOf(targetId) + encodeWords(name))
        return this
    }

    public fun memberName(
        structId: Int,
        member: Int,
        name: String,
    ): SpirvAssembler {
        memberNames.add(intArrayOf(structId, member) + encodeWords(name))
        return this
    }

    public fun decorate(
        targetId: Int,
        decoration: Int,
        vararg operands: Int,
    ): SpirvAssembler {
        annotations.add(intArrayOf(SpirvOp.DECORATE, targetId, decoration) + operands)
        return this
    }

    public fun memberDecorate(
        structId: Int,
        member: Int,
        decoration: Int,
        vararg operands: Int,
    ): SpirvAssembler {
        annotations.add(intArrayOf(SpirvOp.MEMBER_DECORATE, structId, member, decoration) + operands)
        return this
    }

    private fun type(
        key: String,
        opcode: Int,
        operands: IntArray,
    ): Int =
        typeCache.getOrPut(key) {
            val id = newId()
            typesAndConstants.add(instruction(opcode, intArrayOf(id) + operands))
            id
        }

    public fun typeVoid(): Int = type("void", SpirvOp.TYPE_VOID, intArrayOf())

    public fun typeBool(): Int = type("bool", SpirvOp.TYPE_BOOL, intArrayOf())

    public fun typeFloat(): Int = type("float", SpirvOp.TYPE_FLOAT, intArrayOf(32))

    public fun typeInt(signed: Boolean = true): Int = type("int$signed", SpirvOp.TYPE_INT, intArrayOf(32, if (signed) 1 else 0))

    public fun typeVector(
        componentType: Int,
        count: Int,
    ): Int = type("vec<$componentType,$count>", SpirvOp.TYPE_VECTOR, intArrayOf(componentType, count))

    public fun typeMatrix(
        columnType: Int,
        columns: Int,
    ): Int = type("mat<$columnType,$columns>", SpirvOp.TYPE_MATRIX, intArrayOf(columnType, columns))

    public fun typeArray(
        elementType: Int,
        lengthConstantId: Int,
    ): Int = type("array<$elementType,$lengthConstantId>", SpirvOp.TYPE_ARRAY, intArrayOf(elementType, lengthConstantId))

    public fun typeStruct(memberTypes: List<Int>): Int =
        type("struct<${memberTypes.joinToString(",")}>", SpirvOp.TYPE_STRUCT, memberTypes.toIntArray())

    /**
     * Runtime-sized array (SSBO tail member). OpTypeRuntimeArray is 29;
     * the element type must already exist and the array type needs an
     * ArrayStride decoration before a driver accepts the block.
     */
    public fun typeRuntimeArray(elementType: Int): Int = type("runtimeArray<$elementType>", OP_TYPE_RUNTIME_ARRAY, intArrayOf(elementType))

    public fun typePointer(
        storageClass: Int,
        pointeeType: Int,
    ): Int = type("ptr<$storageClass,$pointeeType>", SpirvOp.TYPE_POINTER, intArrayOf(storageClass, pointeeType))

    public fun typeFunction(returnType: Int): Int = type("fn<$returnType>", SpirvOp.TYPE_FUNCTION, intArrayOf(returnType))

    /** Combined image sampler over a 2D float image (Sampled=1). */
    public fun typeSampledImage2D(): Int {
        val image =
            type(
                "image2d",
                SpirvOp.TYPE_IMAGE,
                intArrayOf(typeFloat(), SpirvEnum.DIM_2D, 0, 0, 0, 1, SpirvEnum.IMAGE_FORMAT_UNKNOWN),
            )
        return type("sampledImage2d", SpirvOp.TYPE_SAMPLED_IMAGE, intArrayOf(image))
    }

    /**
     * Storage image over a 2D float image with a declared format
     * (Sampled=2, Depth=2 no-indication, as glslang emits).
     */
    public fun typeStorageImage(imageFormat: Int): Int =
        type(
            "storageImage2d$imageFormat",
            SpirvOp.TYPE_IMAGE,
            // Depth=2 (no indication), as glslang emits for storage images.
            intArrayOf(typeFloat(), SpirvEnum.DIM_2D, 2, 0, 0, 2, imageFormat),
        )

    public fun constantFloat(value: Float): Int {
        val bits = value.toRawBits()
        return constantCache.getOrPut("f$bits") {
            val id = newId()
            typesAndConstants.add(instruction(SpirvOp.CONSTANT, intArrayOf(typeFloat(), id, bits)))
            id
        }
    }

    public fun constantInt(value: Int): Int =
        constantCache.getOrPut("i$value") {
            val id = newId()
            typesAndConstants.add(instruction(SpirvOp.CONSTANT, intArrayOf(typeInt(), id, value)))
            id
        }

    /** Unsigned 32-bit constant (access-chain indices, comparisons). */
    public fun constantUint(value: Int): Int =
        constantCache.getOrPut("u$value") {
            val id = newId()
            typesAndConstants.add(
                instruction(SpirvOp.CONSTANT, intArrayOf(typeInt(signed = false), id, value)),
            )
            id
        }

    public fun constantComposite(
        typeId: Int,
        constituents: List<Int>,
    ): Int =
        constantCache.getOrPut("composite<$typeId,${constituents.joinToString(",")}>") {
            val id = newId()
            typesAndConstants.add(
                instruction(SpirvOp.CONSTANT_COMPOSITE, intArrayOf(typeId, id) + constituents.toIntArray()),
            )
            id
        }

    /** Declares a module-scope variable; returns its id. */
    public fun globalVariable(
        storageClass: Int,
        pointeeType: Int,
        name: String? = null,
    ): Int {
        val id = newId()
        val pointerType = typePointer(storageClass, pointeeType)
        globals.add(instruction(SpirvOp.VARIABLE, intArrayOf(pointerType, id, storageClass)))
        globalVariables[id] = storageClass
        if (name != null) name(id, name)
        return id
    }

    public fun function(name: String? = null): SpirvFunction {
        val functionId = newId()
        val functionType = typeFunction(typeVoid())
        if (name != null) name(functionId, name)
        return SpirvFunction(this, functionId, typeVoid(), functionType)
    }

    internal fun emitFunction(words: IntArray) {
        functions.add(words)
    }

    private fun instruction(
        opcode: Int,
        operands: IntArray,
    ): IntArray = intArrayOf(((operands.size + 1) shl 16) or opcode) + operands

    /**
     * OpEntryPoint operands with the interface list legal for
     * [versionWord]: SPIR-V 1.4+ requires every global variable to be
     * listed (checked here so an omission fails assembly in unit tests,
     * not shader-module creation on a real driver); earlier versions
     * allow only Input/Output variables, so the rest are filtered out.
     */
    private fun entryPointOperands(entry: EntryPointDecl): IntArray {
        val interfaceIds =
            if (versionWord >= SPIRV_1_4) {
                val missing = globalVariables.keys - entry.interfaceIds.toSet()
                check(missing.isEmpty()) {
                    "SPIR-V 1.4+ entry point '${entry.name}' interface omits global variable(s) " +
                        "${missing.sorted()}; list every global variable in entryPoint()"
                }
                entry.interfaceIds
            } else {
                entry.interfaceIds.filter { id ->
                    globalVariables[id] == SpirvEnum.STORAGE_INPUT ||
                        globalVariables[id] == SpirvEnum.STORAGE_OUTPUT
                }
            }
        return intArrayOf(entry.executionModel, entry.functionId) +
            encodeWords(entry.name) + interfaceIds.toIntArray()
    }

    /** Final module words, sections in specification order. */
    public fun build(): IntArray {
        val out = ArrayList<Int>()
        out.add(SpirvEnum.MAGIC)
        out.add(versionWord)
        out.add(SpirvEnum.GENERATOR_MA3D)
        out.add(bound)
        out.add(0)
        for (capability in capabilities) {
            out.addAll(instruction(SpirvOp.CAPABILITY, intArrayOf(capability)).toList())
        }
        if (extInstImportId != 0) {
            out.addAll(
                instruction(SpirvOp.EXT_INST_IMPORT, intArrayOf(extInstImportId) + encodeWords("GLSL.std.450")).toList(),
            )
        }
        out.addAll(
            instruction(
                SpirvOp.MEMORY_MODEL,
                intArrayOf(SpirvEnum.ADDRESSING_LOGICAL, SpirvEnum.MEMORY_GLSL450),
            ).toList(),
        )
        for (entry in entryPoints) {
            out.addAll(instruction(SpirvOp.ENTRY_POINT, entryPointOperands(entry)).toList())
        }
        for (mode in executionModes) out.addAll(instruction(SpirvOp.EXECUTION_MODE, mode).toList())
        for (debug in debugNames) out.addAll(instruction(SpirvOp.NAME, debug).toList())
        for (debug in memberNames) out.addAll(instruction(SpirvOp.MEMBER_NAME, debug).toList())
        for (annotation in annotations) {
            // Annotation rows carry their opcode first (Decorate/MemberDecorate).
            out.addAll(instruction(annotation[0], annotation.copyOfRange(1, annotation.size)).toList())
        }
        for (typeOrConstant in typesAndConstants) out.addAll(typeOrConstant.toList())
        for (global in globals) out.addAll(global.toList())
        for (function in functions) out.addAll(function.toList())
        return out.toIntArray()
    }

    public companion object {
        /** First SPIR-V version whose entry-point interface lists all globals. */
        public const val SPIRV_1_4: Int = 0x00010400

        /** OpTypeRuntimeArray opcode. */
        public const val OP_TYPE_RUNTIME_ARRAY: Int = 29

        /**
         * OpImageRead opcode. render-pbr's SpirvOp table labels 98 as
         * IMAGE_WRITE; the SPIR-V specification assigns 98 to
         * OpImageRead and 99 to OpImageWrite (OpImage is 100, which the
         * table has right). Emitting 98 for a write produced a module
         * whose "write" was a malformed read — no result id where
         * OpImageRead requires one — which is exactly what lavapipe and
         * MoltenVK rejected at compute-pipeline creation in wave 4
         * while every graphics path passed. The correct opcodes live
         * here until the render-pbr table is fixed in its own lane.
         */
        public const val OP_IMAGE_READ: Int = 98

        /** OpImageWrite opcode (see [OP_IMAGE_READ]). */
        public const val OP_IMAGE_WRITE: Int = 99

        internal fun encodeWords(text: String): IntArray {
            val bytes = text.encodeToByteArray() + byteArrayOf(0)
            val words = IntArray((bytes.size + 3) / 4)
            for (i in bytes.indices) {
                words[i / 4] = words[i / 4] or ((bytes[i].toInt() and 0xFF) shl (8 * (i % 4)))
            }
            return words
        }
    }
}

/**
 * One function body under construction. Helpers are typed by result type id
 * so call sites read like the GLSL they replace; every helper emits exactly
 * the instruction its name says, nothing is folded or reordered.
 */
public class SpirvFunction internal constructor(
    private val module: SpirvAssembler,
    public val functionId: Int,
    returnType: Int,
    functionType: Int,
) {
    private val words: MutableList<Int> = mutableListOf()
    private var finished: Boolean = false

    init {
        emit(SpirvOp.FUNCTION, returnType, functionId, 0, functionType)
    }

    public fun emit(
        opcode: Int,
        vararg operands: Int,
    ): SpirvFunction {
        check(!finished) { "function already finished" }
        words.add(((operands.size + 1) shl 16) or opcode)
        operands.forEach { words.add(it) }
        return this
    }

    public fun result(
        opcode: Int,
        resultType: Int,
        vararg operands: Int,
    ): Int {
        val id = module.newId()
        emit(opcode, resultType, id, *operands)
        return id
    }

    public fun label(): Int {
        val id = module.newId()
        emit(SpirvOp.LABEL, id)
        return id
    }

    public fun load(
        resultType: Int,
        pointerId: Int,
    ): Int = result(SpirvOp.LOAD, resultType, pointerId)

    public fun store(
        pointerId: Int,
        valueId: Int,
    ): SpirvFunction = emit(SpirvOp.STORE, pointerId, valueId)

    /**
     * OpAccessChain into [baseId]; [pointerType] is the pointer type of the
     * final element, [indices] are constant int ids.
     */
    public fun accessChain(
        pointerType: Int,
        baseId: Int,
        indices: List<Int>,
    ): Int = result(SpirvOp.ACCESS_CHAIN, pointerType, baseId, *indices.toIntArray())

    public fun extract(
        resultType: Int,
        compositeId: Int,
        index: Int,
    ): Int = result(SpirvOp.COMPOSITE_EXTRACT, resultType, compositeId, index)

    public fun construct(
        resultType: Int,
        constituents: List<Int>,
    ): Int = result(SpirvOp.COMPOSITE_CONSTRUCT, resultType, *constituents.toIntArray())

    public fun shuffle(
        resultType: Int,
        vectorA: Int,
        vectorB: Int,
        components: List<Int>,
    ): Int = result(SpirvOp.VECTOR_SHUFFLE, resultType, vectorA, vectorB, *components.toIntArray())

    public fun binary(
        opcode: Int,
        resultType: Int,
        left: Int,
        right: Int,
    ): Int = result(opcode, resultType, left, right)

    public fun fAdd(
        type: Int,
        a: Int,
        b: Int,
    ): Int = binary(SpirvOp.F_ADD, type, a, b)

    public fun fSub(
        type: Int,
        a: Int,
        b: Int,
    ): Int = binary(SpirvOp.F_SUB, type, a, b)

    public fun fMul(
        type: Int,
        a: Int,
        b: Int,
    ): Int = binary(SpirvOp.F_MUL, type, a, b)

    public fun fDiv(
        type: Int,
        a: Int,
        b: Int,
    ): Int = binary(SpirvOp.F_DIV, type, a, b)

    public fun fNegate(
        type: Int,
        a: Int,
    ): Int = result(SpirvOp.F_NEGATE, type, a)

    public fun dot(
        floatType: Int,
        a: Int,
        b: Int,
    ): Int = binary(SpirvOp.DOT, floatType, a, b)

    public fun vectorTimesScalar(
        vectorType: Int,
        vector: Int,
        scalar: Int,
    ): Int = binary(SpirvOp.VECTOR_TIMES_SCALAR, vectorType, vector, scalar)

    public fun matrixTimesVector(
        vectorType: Int,
        matrix: Int,
        vector: Int,
    ): Int = binary(SpirvOp.MATRIX_TIMES_VECTOR, vectorType, matrix, vector)

    /** GLSL.std.450 extended instruction ([instruction] is its enumerant). */
    public fun extInst(
        resultType: Int,
        setId: Int,
        instruction: Int,
        vararg operands: Int,
    ): Int = result(SpirvOp.EXT_INST, resultType, setId, instruction, *operands)

    public fun select(
        resultType: Int,
        condition: Int,
        trueValue: Int,
        falseValue: Int,
    ): Int = result(SpirvOp.SELECT, resultType, condition, trueValue, falseValue)

    public fun fOrdGreaterThan(
        boolType: Int,
        a: Int,
        b: Int,
    ): Int = binary(SpirvOp.F_ORD_GREATER_THAN, boolType, a, b)

    public fun fOrdLessThan(
        boolType: Int,
        a: Int,
        b: Int,
    ): Int = binary(SpirvOp.F_ORD_LESS_THAN, boolType, a, b)

    public fun sampleImplicitLod(
        vec4Type: Int,
        sampledImage: Int,
        coordinate: Int,
    ): Int = binary(SpirvOp.IMAGE_SAMPLE_IMPLICIT_LOD, vec4Type, sampledImage, coordinate)

    /** OpSelectionMerge: declares [mergeLabel] as the structured merge. */
    public fun selectionMerge(mergeLabel: Int): SpirvFunction = emit(SpirvOp.SELECTION_MERGE, mergeLabel, 0)

    /** OpBranchConditional on [condition] to [trueLabel] / [falseLabel]. */
    public fun branchConditional(
        condition: Int,
        trueLabel: Int,
        falseLabel: Int,
    ): SpirvFunction = emit(SpirvOp.BRANCH_CONDITIONAL, condition, trueLabel, falseLabel)

    /** OpBranch to [label]. */
    public fun branch(label: Int): SpirvFunction = emit(SpirvOp.BRANCH, label)

    /** Allocates a label id without emitting it (forward branches). */
    public fun newLabel(): Int = module.newId()

    /** Emits OpLabel for a previously allocated [label] id. */
    public fun emitLabel(label: Int): SpirvFunction = emit(SpirvOp.LABEL, label)

    public fun returnVoid(): SpirvFunction = emit(SpirvOp.RETURN)

    public fun finish(): Int {
        check(!finished) { "function already finished" }
        finished = true
        words.add((1 shl 16) or SpirvOp.FUNCTION_END)
        module.emitFunction(words.toIntArray())
        return functionId
    }
}

/** GLSL.std.450 enumerants the built-in shaders use. */
internal object GlslStd450 {
    const val FLOOR: Int = 8
    const val POW: Int = 26
    const val LOG: Int = 28
    const val SQRT: Int = 31
    const val F_MIN: Int = 37
    const val F_MAX: Int = 40
    const val F_CLAMP: Int = 43
    const val F_MIX: Int = 46
    const val LENGTH: Int = 66
    const val NORMALIZE: Int = 69
}

/** Decoration enumerants beyond render-pbr's table. */
internal object SpirvDecoration {
    const val COL_MAJOR: Int = 5
    const val ARRAY_STRIDE: Int = 6
    const val MATRIX_STRIDE: Int = 7
    const val BUILT_IN_VERTEX_INDEX: Int = 42
}

/**
 * The built-in Vulkan shader modules. Vertex inputs match
 * [VertexPacking.STANDARD_LAYOUT] locations 0..4 exactly, so the same
 * interleaved buffers feed GL and Vulkan.
 */
public object VulkanShaders {
    public const val ENTRY_POINT: String = "main"

    /**
     * Structural validation (render-pbr's validator) plus entry-point
     * checks, including the SPIR-V 1.4+ rule that the OpEntryPoint
     * interface lists every global variable. That rule is the one
     * Mesa/lavapipe enforces at vkCreateShaderModule and render-pbr's
     * structural validator does not know about, so it is checked here
     * before any module reaches a driver.
     */
    public fun validate(words: IntArray): List<String> {
        // render-pbr's validator does not know OpImageWrite (99) or
        // OpTypeRuntimeArray (29) — its table mislabels 98 — so its
        // "unknown opcode" errors for those two are replaced by the
        // operand checks below. Every other error stands.
        val errors =
            SpirvValidator
                .validate(words)
                .filterNot { error ->
                    error.startsWith("unknown opcode ${SpirvAssembler.OP_IMAGE_WRITE} ") ||
                        error.startsWith("unknown opcode ${SpirvAssembler.OP_TYPE_RUNTIME_ARRAY} ") ||
                        error.startsWith("unknown opcode ${ParticleCountShader.OP_ATOMIC_I_ADD} ")
                }.toMutableList()
        errors.addAll(imageOpcodeErrors(words))
        errors.addAll(nestedBlockErrors(words))
        if (errors.isNotEmpty()) return errors
        if (ENTRY_POINT !in SpirvParser.entryPointNames(words)) {
            errors.add("entry point '$ENTRY_POINT' not declared")
        }
        errors.addAll(entryInterfaceErrors(words))
        return errors
    }

    /**
     * Operand-shape checks for the image opcodes render-pbr's table gets
     * wrong: OpImageWrite (99) takes image/coordinate/texel and defines
     * no result; OpImageRead (98) takes result type/id, image,
     * coordinate. An opcode-98 instruction with three operands is the
     * wave-4 bug (a write encoded as a read) and is rejected here, in
     * unit tests, instead of at vkCreateComputePipelines on a driver.
     */
    private fun imageOpcodeErrors(words: IntArray): List<String> {
        val errors = mutableListOf<String>()
        val instructions =
            runCatching { SpirvParser.parse(words) }.getOrElse { return errors }
        for (instruction in instructions) {
            when (instruction.opcode) {
                SpirvAssembler.OP_IMAGE_WRITE ->
                    if (instruction.operands.size != 3) {
                        errors.add(
                            "OpImageWrite at word ${instruction.wordOffset} has " +
                                "${instruction.operands.size} operands, expected 3 " +
                                "(image, coordinate, texel)",
                        )
                    }
                SpirvAssembler.OP_IMAGE_READ ->
                    if (instruction.operands.size < 4) {
                        errors.add(
                            "opcode 98 (OpImageRead) at word ${instruction.wordOffset} has " +
                                "${instruction.operands.size} operands; a storage-image " +
                                "write must use OpImageWrite (99), not 98",
                        )
                    }
                SpirvAssembler.OP_TYPE_RUNTIME_ARRAY ->
                    if (instruction.operands.size != 2) {
                        errors.add(
                            "OpTypeRuntimeArray at word ${instruction.wordOffset} has " +
                                "${instruction.operands.size} operands, expected 2 " +
                                "(result id, element type)",
                        )
                    }
            }
        }
        return errors
    }

    /**
     * Block may only decorate the outermost struct of a buffer/uniform
     * variable. A Block struct nested (directly or through an array)
     * inside another Block struct is rejected by Mesa/lavapipe at
     * pipeline creation with VK_ERROR_UNKNOWN (-13) — the wave-6
     * particle-compute failure — while other drivers accept it, so it
     * is caught here deterministically instead of per-driver.
     */
    private fun nestedBlockErrors(words: IntArray): List<String> {
        val instructions =
            runCatching { SpirvParser.parse(words) }.getOrElse { return emptyList() }
        val blockStructs = mutableSetOf<Int>()
        val structMembers = mutableMapOf<Int, List<Int>>()
        val arrayElement = mutableMapOf<Int, Int>()
        for (instruction in instructions) {
            when (instruction.opcode) {
                SpirvOp.DECORATE ->
                    if (instruction.operands.size >= 2 &&
                        instruction.operands[1] == SpirvEnum.DECORATION_BLOCK
                    ) {
                        blockStructs += instruction.operands[0]
                    }
                SpirvOp.TYPE_STRUCT ->
                    if (instruction.operands.isNotEmpty()) {
                        structMembers[instruction.operands[0]] = instruction.operands.drop(1)
                    }
                SpirvOp.TYPE_ARRAY, SpirvAssembler.OP_TYPE_RUNTIME_ARRAY ->
                    if (instruction.operands.size >= 2) {
                        arrayElement[instruction.operands[0]] = instruction.operands[1]
                    }
            }
        }

        fun containsBlock(
            typeId: Int,
            seen: MutableSet<Int>,
        ): Boolean {
            if (!seen.add(typeId)) return false
            if (typeId in blockStructs) return true
            arrayElement[typeId]?.let { return containsBlock(it, seen) }
            return structMembers[typeId]?.any { containsBlock(it, seen) } == true
        }
        val errors = mutableListOf<String>()
        for (structId in blockStructs) {
            for (member in structMembers[structId].orEmpty()) {
                if (containsBlock(member, mutableSetOf())) {
                    errors.add(
                        "Block struct $structId contains nested Block struct through " +
                            "member type $member; flatten the buffer layout " +
                            "(lavapipe rejects nested Block with VK_ERROR_UNKNOWN)",
                    )
                }
            }
        }
        return errors
    }

    private fun entryInterfaceErrors(words: IntArray): List<String> {
        val instructions = SpirvParser.parse(words)
        // Module-scope OpVariable: operands are pointer type, result id,
        // storage class. (Function-scope variables share the opcode but
        // appear after OpFunction; globals are the ones before it.)
        val globals = mutableMapOf<Int, Int>()
        for (instruction in instructions) {
            if (instruction.opcode == SpirvOp.FUNCTION) break
            if (instruction.opcode == SpirvOp.VARIABLE && instruction.operands.size >= 3) {
                globals[instruction.operands[1]] = instruction.operands[2]
            }
        }
        val errors = mutableListOf<String>()
        for (instruction in instructions.filter { it.opcode == SpirvOp.ENTRY_POINT }) {
            val interfaceIds = entryInterfaceIds(instruction.operands)
            if (words[1] >= SpirvAssembler.SPIRV_1_4) {
                val missing = globals.keys - interfaceIds.toSet()
                if (missing.isNotEmpty()) {
                    errors.add(
                        "SPIR-V 1.4+ entry point interface omits global variable(s) " +
                            "${missing.sorted()} (uniform/push-constant/sampler variables must be listed)",
                    )
                }
            } else {
                val illegal =
                    interfaceIds.filter { id ->
                        globals[id] != SpirvEnum.STORAGE_INPUT && globals[id] != SpirvEnum.STORAGE_OUTPUT
                    }
                if (illegal.isNotEmpty()) {
                    errors.add(
                        "pre-1.4 SPIR-V entry point interface lists non-Input/Output variable(s) $illegal",
                    )
                }
            }
        }
        return errors
    }

    /** Interface ids of an OpEntryPoint, skipping the encoded name. */
    internal fun entryInterfaceIds(operands: IntArray): List<Int> {
        var index = 2
        while (index < operands.size) {
            val word = operands[index]
            index++
            // The name ends at the first word containing a NUL byte.
            if (word and 0xFF == 0 || word and 0xFF00 == 0 || word and 0xFF0000 == 0 || word ushr 24 == 0) {
                break
            }
        }
        return operands.drop(index)
    }

    private class Blocks(
        val uniformVariable: Int,
        val pushVariable: Int,
        val uniformStruct: Int,
        val pushStruct: Int,
    )

    /**
     * Declares the shared scene uniform block and push-constant block with
     * exact std140/std430-style offsets from [VulkanShaderLayout]. Both
     * PBR stages declare identical blocks; that is what makes one
     * descriptor set layout and one push range valid for the whole
     * pipeline. [includeUniform] is false for the triangle fragment,
     * whose pipeline layout has no descriptor sets: declaring an unused
     * uniform block there would demand a set-0 binding the layout does
     * not provide.
     */
    private fun declareBlocks(
        module: SpirvAssembler,
        includeUniform: Boolean = true,
    ): Blocks {
        val floatType = module.typeFloat()
        val vec4Type = module.typeVector(floatType, 4)
        val mat4Type = module.typeMatrix(vec4Type, 4)

        var uniformStruct = -1
        if (includeUniform) {
            val lightArrayType = module.typeArray(vec4Type, module.constantInt(VulkanShaderLayout.MAX_LIGHTS))
            module.decorate(lightArrayType, SpirvDecoration.ARRAY_STRIDE, VulkanShaderLayout.LIGHT_ARRAY_STRIDE)
            val shadowMatrixArrayType =
                module.typeArray(mat4Type, module.constantInt(VulkanShaderLayout.SHADOW_CASCADES))
            module.decorate(shadowMatrixArrayType, SpirvDecoration.ARRAY_STRIDE, 64)
            uniformStruct =
                module.typeStruct(
                    listOf(
                        mat4Type,
                        vec4Type,
                        lightArrayType,
                        lightArrayType,
                        vec4Type,
                        vec4Type,
                        vec4Type,
                        mat4Type,
                        vec4Type,
                        vec4Type,
                        vec4Type,
                        shadowMatrixArrayType,
                        vec4Type,
                        vec4Type,
                    ),
                )
            module.name(uniformStruct, "SceneUniforms")
            module.decorate(uniformStruct, SpirvEnum.DECORATION_BLOCK)
            val uniformMembers =
                listOf(
                    "viewProjection" to VulkanShaderLayout.OFFSET_VIEW_PROJECTION,
                    "cameraPosition" to VulkanShaderLayout.OFFSET_CAMERA_POSITION,
                    "lightDirections" to VulkanShaderLayout.OFFSET_LIGHT_DIRECTIONS,
                    "lightColors" to VulkanShaderLayout.OFFSET_LIGHT_COLORS,
                    "ambientSky" to VulkanShaderLayout.OFFSET_AMBIENT_SKY,
                    "ambientGround" to VulkanShaderLayout.OFFSET_AMBIENT_GROUND,
                    "misc" to VulkanShaderLayout.OFFSET_MISC,
                    "viewMatrix" to VulkanShaderLayout.OFFSET_VIEW_MATRIX,
                    "clusterGrid" to VulkanShaderLayout.OFFSET_CLUSTER_GRID,
                    "clusterDepth" to VulkanShaderLayout.OFFSET_CLUSTER_DEPTH,
                    "viewport" to VulkanShaderLayout.OFFSET_VIEWPORT,
                    "shadowMatrices" to VulkanShaderLayout.OFFSET_SHADOW_MATRICES,
                    "shadowSplits" to VulkanShaderLayout.OFFSET_SHADOW_SPLITS,
                    "shadowParams" to VulkanShaderLayout.OFFSET_SHADOW_PARAMS,
                )
            uniformMembers.forEachIndexed { index, (memberName, offset) ->
                module.memberName(uniformStruct, index, memberName)
                module.memberDecorate(uniformStruct, index, SpirvEnum.DECORATION_OFFSET, offset)
            }
            module.memberDecorate(uniformStruct, 0, SpirvDecoration.MATRIX_STRIDE, 16)
            module.memberDecorate(uniformStruct, 0, SpirvDecoration.COL_MAJOR)
            module.memberDecorate(uniformStruct, 7, SpirvDecoration.MATRIX_STRIDE, 16)
            module.memberDecorate(uniformStruct, 7, SpirvDecoration.COL_MAJOR)
            module.memberDecorate(uniformStruct, 11, SpirvDecoration.MATRIX_STRIDE, 16)
            module.memberDecorate(uniformStruct, 11, SpirvDecoration.COL_MAJOR)
        }

        val pushStruct = module.typeStruct(listOf(mat4Type, vec4Type, vec4Type, vec4Type))
        module.name(pushStruct, "DrawPushConstants")
        module.decorate(pushStruct, SpirvEnum.DECORATION_BLOCK)
        val pushMembers =
            listOf(
                "model" to VulkanShaderLayout.PUSH_OFFSET_MODEL,
                "albedo" to VulkanShaderLayout.PUSH_OFFSET_ALBEDO,
                "material" to VulkanShaderLayout.PUSH_OFFSET_MATERIAL,
                "emissive" to VulkanShaderLayout.PUSH_OFFSET_EMISSIVE,
            )
        pushMembers.forEachIndexed { index, (memberName, offset) ->
            module.memberName(pushStruct, index, memberName)
            module.memberDecorate(pushStruct, index, SpirvEnum.DECORATION_OFFSET, offset)
        }
        module.memberDecorate(pushStruct, 0, SpirvDecoration.MATRIX_STRIDE, 16)
        module.memberDecorate(pushStruct, 0, SpirvDecoration.COL_MAJOR)

        var uniformVariable = -1
        if (includeUniform) {
            uniformVariable = module.globalVariable(SpirvEnum.STORAGE_UNIFORM, uniformStruct, "scene")
            module.decorate(uniformVariable, SpirvEnum.DECORATION_DESCRIPTOR_SET, VulkanShaderLayout.UNIFORM_SET)
            module.decorate(uniformVariable, SpirvEnum.DECORATION_BINDING, VulkanShaderLayout.UNIFORM_BINDING)
        }
        val pushVariable = module.globalVariable(SpirvEnum.STORAGE_PUSH_CONSTANT, pushStruct, "draw")
        return Blocks(uniformVariable, pushVariable, uniformStruct, pushStruct)
    }

    private fun loadMember(
        module: SpirvAssembler,
        function: SpirvFunction,
        storageClass: Int,
        memberType: Int,
        variable: Int,
        member: Int,
    ): Int {
        val pointerType = module.typePointer(storageClass, memberType)
        val chain = function.accessChain(pointerType, variable, listOf(module.constantInt(member)))
        return function.load(memberType, chain)
    }

    private fun loadArrayElement(
        module: SpirvAssembler,
        function: SpirvFunction,
        elementType: Int,
        variable: Int,
        member: Int,
        index: Int,
    ): Int {
        val pointerType = module.typePointer(SpirvEnum.STORAGE_UNIFORM, elementType)
        val chain =
            function.accessChain(
                pointerType,
                variable,
                listOf(module.constantInt(member), module.constantInt(index)),
            )
        return function.load(elementType, chain)
    }

    public fun pbrVertex(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        module.capability(SpirvEnum.CAPABILITY_MATRIX)
        val floatType = module.typeFloat()
        val vec2Type = module.typeVector(floatType, 2)
        val vec3Type = module.typeVector(floatType, 3)
        val vec4Type = module.typeVector(floatType, 4)
        val mat4Type = module.typeMatrix(vec4Type, 4)
        val blocks = declareBlocks(module)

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
            type: Int,
            location: Int,
            name: String,
        ): Int {
            val id = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, type, name)
            module.decorate(id, SpirvEnum.DECORATION_LOCATION, location)
            return id
        }

        val inPosition = input(vec3Type, 0, "aPosition")
        val inNormal = input(vec3Type, 1, "aNormal")
        val inUv = input(vec2Type, 2, "aUv")
        val inTangent = input(vec3Type, 3, "aTangent")
        val inColor = input(vec4Type, 4, "aColor")
        val outWorldPos = output(vec3Type, 0, "vWorldPos")
        val outNormal = output(vec3Type, 1, "vNormal")
        val outUv = output(vec2Type, 2, "vUv")
        val outColor = output(vec4Type, 3, "vColor")
        val glPosition = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4Type, "gl_Position")
        module.decorate(glPosition, SpirvEnum.DECORATION_BUILT_IN, SpirvEnum.BUILT_IN_POSITION)

        val function = module.function(ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_VERTEX,
            function.functionId,
            ENTRY_POINT,
            listOf(
                blocks.uniformVariable,
                blocks.pushVariable,
                inPosition,
                inNormal,
                inUv,
                inTangent,
                inColor,
                outWorldPos,
                outNormal,
                outUv,
                outColor,
                glPosition,
            ),
        )
        function.label()
        val position = function.load(vec3Type, inPosition)
        val normal = function.load(vec3Type, inNormal)
        val model =
            loadMember(module, function, SpirvEnum.STORAGE_PUSH_CONSTANT, mat4Type, blocks.pushVariable, 0)
        val viewProjection =
            loadMember(module, function, SpirvEnum.STORAGE_UNIFORM, mat4Type, blocks.uniformVariable, 0)
        val one = module.constantFloat(1f)
        val localPosition =
            function.construct(
                vec4Type,
                listOf(
                    function.extract(floatType, position, 0),
                    function.extract(floatType, position, 1),
                    function.extract(floatType, position, 2),
                    one,
                ),
            )
        val worldPosition = function.matrixTimesVector(vec4Type, model, localPosition)
        function.store(outWorldPos, function.shuffle(vec3Type, worldPosition, worldPosition, listOf(0, 1, 2)))
        // Normal by the model's upper 3x3 (columns scaled by normal
        // components); exact for rotation + uniform scale, normalized in
        // the fragment stage. Non-uniform scale is a documented limit.
        var worldNormal: Int? = null
        for (column in 0..2) {
            val columnVector = function.extract(vec4Type, model, column)
            val columnXyz = function.shuffle(vec3Type, columnVector, columnVector, listOf(0, 1, 2))
            val component = function.extract(floatType, normal, column)
            val term = function.vectorTimesScalar(vec3Type, columnXyz, component)
            worldNormal = if (worldNormal == null) term else function.fAdd(vec3Type, worldNormal, term)
        }
        function.store(outNormal, worldNormal!!)
        function.store(outUv, function.load(vec2Type, inUv))
        function.store(outColor, function.load(vec4Type, inColor))
        function.store(glPosition, function.matrixTimesVector(vec4Type, viewProjection, worldPosition))
        function.returnVoid()
        function.finish()
        return module.build()
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod") // shader builder: one branch per lighting feature
    public fun pbrFragment(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        module.capability(SpirvEnum.CAPABILITY_MATRIX)
        val extInst = module.importGlslStd450()
        val floatType = module.typeFloat()
        val boolType = module.typeBool()
        val vec2Type = module.typeVector(floatType, 2)
        val vec3Type = module.typeVector(floatType, 3)
        val vec4Type = module.typeVector(floatType, 4)
        val boolVec3Type = module.typeVector(boolType, 3)
        val blocks = declareBlocks(module)

        fun input(
            type: Int,
            location: Int,
            name: String,
        ): Int {
            val id = module.globalVariable(SpirvEnum.STORAGE_INPUT, type, name)
            module.decorate(id, SpirvEnum.DECORATION_LOCATION, location)
            return id
        }

        val inWorldPos = input(vec3Type, 0, "vWorldPos")
        val inNormal = input(vec3Type, 1, "vNormal")
        val inUv = input(vec2Type, 2, "vUv")
        val inColor = input(vec4Type, 3, "vColor")
        val outColor = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4Type, "fragColor")
        module.decorate(outColor, SpirvEnum.DECORATION_LOCATION, 0)
        val samplerVariable =
            module.globalVariable(SpirvEnum.STORAGE_UNIFORM_CONSTANT, module.typeSampledImage2D(), "albedoMap")
        module.decorate(samplerVariable, SpirvEnum.DECORATION_DESCRIPTOR_SET, VulkanShaderLayout.UNIFORM_SET)
        module.decorate(samplerVariable, SpirvEnum.DECORATION_BINDING, VulkanShaderLayout.SAMPLER_BINDING)

        // Clustered punctual lights: flattened runtime arrays (vec4 data[]
        // for lights, uint data[] for cluster indices). No nested Block
        // structs — the shape lavapipe accepts. Light i occupies vec4s
        // 4i..4i+3: positionRadius, colorIntensity, spotDirCosOuter,
        // spotCosInnerPad, positions/directions in world space.
        val uintType = module.typeInt(signed = false)
        val lightDataArray = module.typeRuntimeArray(vec4Type)
        module.decorate(lightDataArray, SpirvDecoration.ARRAY_STRIDE, 16)
        val lightBufferStruct = module.typeStruct(listOf(lightDataArray))
        module.name(lightBufferStruct, "ClusterLights")
        module.decorate(lightBufferStruct, SpirvEnum.DECORATION_BLOCK)
        module.memberDecorate(lightBufferStruct, 0, SpirvEnum.DECORATION_OFFSET, 0)
        val clusterLightsVariable =
            module.globalVariable(SpirvEnum.STORAGE_BUFFER, lightBufferStruct, "clusterLights")
        module.decorate(clusterLightsVariable, SpirvEnum.DECORATION_DESCRIPTOR_SET, VulkanShaderLayout.UNIFORM_SET)
        module.decorate(
            clusterLightsVariable,
            SpirvEnum.DECORATION_BINDING,
            VulkanShaderLayout.CLUSTER_LIGHTS_BINDING,
        )
        val indexDataArray = module.typeRuntimeArray(uintType)
        module.decorate(indexDataArray, SpirvDecoration.ARRAY_STRIDE, 4)
        val indexBufferStruct = module.typeStruct(listOf(indexDataArray))
        module.name(indexBufferStruct, "ClusterIndices")
        module.decorate(indexBufferStruct, SpirvEnum.DECORATION_BLOCK)
        module.memberDecorate(indexBufferStruct, 0, SpirvEnum.DECORATION_OFFSET, 0)
        val clusterIndicesVariable =
            module.globalVariable(SpirvEnum.STORAGE_BUFFER, indexBufferStruct, "clusterIndices")
        module.decorate(clusterIndicesVariable, SpirvEnum.DECORATION_DESCRIPTOR_SET, VulkanShaderLayout.UNIFORM_SET)
        module.decorate(
            clusterIndicesVariable,
            SpirvEnum.DECORATION_BINDING,
            VulkanShaderLayout.CLUSTER_INDICES_BINDING,
        )
        val fragCoord = module.globalVariable(SpirvEnum.STORAGE_INPUT, vec4Type, "gl_FragCoord")
        module.decorate(fragCoord, SpirvEnum.DECORATION_BUILT_IN, 15)
        val shadowSamplerVariable =
            module.globalVariable(SpirvEnum.STORAGE_UNIFORM_CONSTANT, module.typeSampledImage2D(), "shadowAtlas")
        module.decorate(shadowSamplerVariable, SpirvEnum.DECORATION_DESCRIPTOR_SET, VulkanShaderLayout.UNIFORM_SET)
        module.decorate(shadowSamplerVariable, SpirvEnum.DECORATION_BINDING, VulkanShaderLayout.SHADOW_BINDING)

        val function = module.function(ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_FRAGMENT,
            function.functionId,
            ENTRY_POINT,
            listOf(
                blocks.uniformVariable,
                blocks.pushVariable,
                inWorldPos,
                inNormal,
                inUv,
                inColor,
                outColor,
                samplerVariable,
                clusterLightsVariable,
                clusterIndicesVariable,
                fragCoord,
                shadowSamplerVariable,
            ),
        )
        module.executionMode(function.functionId, SpirvEnum.MODE_ORIGIN_UPPER_LEFT)
        function.label()

        fun const(value: Float): Int = module.constantFloat(value)

        fun splat3(value: Int): Int = function.construct(vec3Type, listOf(value, value, value))

        fun constVec3(value: Float): Int = splat3(const(value))

        fun xyz(vector: Int): Int = function.shuffle(vec3Type, vector, vector, listOf(0, 1, 2))

        fun component(
            vector: Int,
            index: Int,
        ): Int = function.extract(floatType, vector, index)

        fun clampScalar(
            value: Int,
            low: Float,
            high: Float,
        ): Int = function.extInst(floatType, extInst, GlslStd450.F_CLAMP, value, const(low), const(high))

        fun maxScalar(
            value: Int,
            floor: Float,
        ): Int = function.extInst(floatType, extInst, GlslStd450.F_MAX, value, const(floor))

        fun normalize3(vector: Int): Int = function.extInst(vec3Type, extInst, GlslStd450.NORMALIZE, vector)

        fun powScalar(
            base: Int,
            exponent: Float,
        ): Int = function.extInst(floatType, extInst, GlslStd450.POW, base, const(exponent))

        val worldPos = function.load(vec3Type, inWorldPos)
        val normal = normalize3(function.load(vec3Type, inNormal))
        val uv = function.load(vec2Type, inUv)
        val vertexColor = function.load(vec4Type, inColor)
        val cameraPosition =
            loadMember(module, function, SpirvEnum.STORAGE_UNIFORM, vec4Type, blocks.uniformVariable, 1)
        val misc = loadMember(module, function, SpirvEnum.STORAGE_UNIFORM, vec4Type, blocks.uniformVariable, 6)
        val albedoPush =
            loadMember(module, function, SpirvEnum.STORAGE_PUSH_CONSTANT, vec4Type, blocks.pushVariable, 1)
        val material =
            loadMember(module, function, SpirvEnum.STORAGE_PUSH_CONSTANT, vec4Type, blocks.pushVariable, 2)
        val emissive =
            loadMember(module, function, SpirvEnum.STORAGE_PUSH_CONSTANT, vec4Type, blocks.pushVariable, 3)

        val metallic = clampScalar(component(material, 0), 0f, 1f)
        val roughness = clampScalar(component(material, 1), 0.05f, 1f)
        val useAlbedoMap = component(material, 2)

        var base = function.fMul(vec4Type, albedoPush, vertexColor)
        val sampledImage = function.load(module.typeSampledImage2D(), samplerVariable)
        val texel = function.sampleImplicitLod(vec4Type, sampledImage, uv)
        val texturedBase = function.fMul(vec4Type, base, texel)
        val useMapCondition = function.fOrdGreaterThan(boolType, useAlbedoMap, const(0.5f))
        base = function.select(vec4Type, useMapCondition, texturedBase, base)
        val albedo = xyz(base)
        val alpha = component(base, 3)

        val viewDir = normalize3(function.fSub(vec3Type, xyz(cameraPosition), worldPos))
        val exposure = component(cameraPosition, 3)
        val lightCount = component(misc, 0)
        val encodeSrgb = component(misc, 2)
        val ndv = maxScalar(function.dot(floatType, normal, viewDir), 0f)
        val f0 =
            function.extInst(
                vec3Type,
                extInst,
                GlslStd450.F_MIX,
                constVec3(0.04f),
                albedo,
                metallic,
            )
        val alphaRough = function.fMul(floatType, roughness, roughness)
        val alphaRough2 = function.fMul(floatType, alphaRough, alphaRough)
        val geometryK =
            function.fDiv(
                floatType,
                function.fMul(
                    floatType,
                    function.fAdd(floatType, roughness, const(1f)),
                    function.fAdd(floatType, roughness, const(1f)),
                ),
                const(8f),
            )

        fun geometrySchlick(ndx: Int): Int {
            val numerator = ndx
            val denominator =
                function.fAdd(
                    floatType,
                    function.fMul(floatType, ndx, function.fSub(floatType, const(1f), geometryK)),
                    geometryK,
                )
            return function.fDiv(floatType, numerator, denominator)
        }

        // One GGX/Smith/Schlick contribution; directional and clustered
        // punctual lights share it so the two paths cannot drift.
        fun brdfContribution(
            lightDir: Int,
            radiance: Int,
            active: Int,
        ): Int {
            val halfDir = normalize3(function.fAdd(vec3Type, viewDir, lightDir))
            val ndl = maxScalar(function.dot(floatType, normal, lightDir), 0f)
            val ndh = maxScalar(function.dot(floatType, normal, halfDir), 0f)
            val hdv = maxScalar(function.dot(floatType, halfDir, viewDir), 0f)
            val distributionDenominatorBase =
                function.fAdd(
                    floatType,
                    function.fMul(
                        floatType,
                        function.fMul(floatType, ndh, ndh),
                        function.fSub(floatType, alphaRough2, const(1f)),
                    ),
                    const(1f),
                )
            val distribution =
                function.fDiv(
                    floatType,
                    alphaRough2,
                    function.fMul(
                        floatType,
                        const(3.14159265359f),
                        function.fMul(floatType, distributionDenominatorBase, distributionDenominatorBase),
                    ),
                )
            val geometry = function.fMul(floatType, geometrySchlick(ndv), geometrySchlick(ndl))
            val fresnelPower = powScalar(clampScalar(function.fSub(floatType, const(1f), hdv), 0f, 1f), 5f)
            val fresnel =
                function.fAdd(
                    vec3Type,
                    f0,
                    function.vectorTimesScalar(
                        vec3Type,
                        function.fSub(vec3Type, constVec3(1f), f0),
                        fresnelPower,
                    ),
                )
            val specularDenominator =
                maxScalar(
                    function.fMul(floatType, const(4f), function.fMul(floatType, ndv, ndl)),
                    0.0001f,
                )
            val specularScale =
                function.fDiv(floatType, function.fMul(floatType, distribution, geometry), specularDenominator)
            val specular = function.vectorTimesScalar(vec3Type, fresnel, specularScale)
            val kd =
                function.vectorTimesScalar(
                    vec3Type,
                    function.fSub(vec3Type, constVec3(1f), fresnel),
                    function.fSub(floatType, const(1f), metallic),
                )
            val diffuse =
                function.vectorTimesScalar(
                    vec3Type,
                    function.fMul(vec3Type, kd, albedo),
                    function.fDiv(floatType, const(1f), const(3.14159265359f)),
                )
            val brdf = function.fAdd(vec3Type, diffuse, specular)
            val contributionScale = function.fMul(floatType, ndl, active)
            return function.vectorTimesScalar(
                vec3Type,
                function.fMul(vec3Type, brdf, radiance),
                contributionScale,
            )
        }

        // Cascaded shadow factor for directional light 0. Cascade chosen
        // by view depth against split depths; 3x3 PCF over the atlas
        // quadrant. misc.y == 0 disables (factor 1) for frames where no
        // shadow pass was recorded.
        val shadowEnabled = component(misc, 1)
        val shadowMat4Type = module.typeMatrix(vec4Type, 4)
        val shadowViewMatrix =
            loadMember(module, function, SpirvEnum.STORAGE_UNIFORM, shadowMat4Type, blocks.uniformVariable, 7)
        val shadowWorldPos4 =
            function.construct(
                vec4Type,
                listOf(
                    component(worldPos, 0),
                    component(worldPos, 1),
                    component(worldPos, 2),
                    const(1f),
                ),
            )
        val shadowViewPos =
            function.matrixTimesVector(vec4Type, shadowViewMatrix, shadowWorldPos4)
        val shadowViewDepth =
            maxScalar(function.fNegate(floatType, component(shadowViewPos, 2)), 0.0001f)
        val shadowSplits =
            loadMember(module, function, SpirvEnum.STORAGE_UNIFORM, vec4Type, blocks.uniformVariable, 12)
        val shadowParams =
            loadMember(module, function, SpirvEnum.STORAGE_UNIFORM, vec4Type, blocks.uniformVariable, 13)
        var cascadeIndexFloat = const(0f)
        for (split in 0 until VulkanShaderLayout.SHADOW_CASCADES - 1) {
            val pastSplit =
                function.fOrdGreaterThan(
                    boolType,
                    shadowViewDepth,
                    component(shadowSplits, split),
                )
            cascadeIndexFloat =
                function.fAdd(
                    floatType,
                    cascadeIndexFloat,
                    function.select(floatType, pastSplit, const(1f), const(0f)),
                )
        }
        // Slope-scaled bias: shadowParams = (blendFraction,
        // slopeBiasScale, bias, texel). Grazing angles get up to
        // (1 + slopeBiasScale)x the base bias, which is what stops
        // acne on surfaces nearly parallel to the light without
        // peter-panning front-facing ones. The shadow pipeline adds
        // rasterizer depth bias (ShadowBias.DEFAULT) on top.
        val shadowLightDirection =
            normalize3(
                xyz(
                    loadArrayElement(
                        module,
                        function,
                        vec4Type,
                        blocks.uniformVariable,
                        2,
                        0,
                    ),
                ),
            )
        val shadowNdl =
            clampScalar(
                function.dot(floatType, normal, shadowLightDirection),
                0f,
                1f,
            )
        val slopeBias =
            function.fMul(
                floatType,
                component(shadowParams, 2),
                function.fAdd(
                    floatType,
                    const(1f),
                    function.fMul(
                        floatType,
                        component(shadowParams, 1),
                        function.fSub(floatType, const(1f), shadowNdl),
                    ),
                ),
            )
        val shadowSampledImage = function.load(module.typeSampledImage2D(), shadowSamplerVariable)
        val cascadeFactors = mutableListOf<Int>()
        for (cascade in 0 until VulkanShaderLayout.SHADOW_CASCADES) {
            val cascadeMatrix =
                loadArrayElement(
                    module,
                    function,
                    shadowMat4Type,
                    blocks.uniformVariable,
                    11,
                    cascade,
                )
            val shadowClip =
                function.matrixTimesVector(vec4Type, cascadeMatrix, shadowWorldPos4)
            val invW =
                function.fDiv(
                    floatType,
                    const(1f),
                    maxScalar(component(shadowClip, 3), 0.0001f),
                )
            val ndcX = function.fMul(floatType, component(shadowClip, 0), invW)
            val ndcY = function.fMul(floatType, component(shadowClip, 1), invW)
            val ndcZ = function.fMul(floatType, component(shadowClip, 2), invW)
            // GL clip -> atlas UV: u = .5+.5x, v = .5-.5y (the depth pass
            // renders through the Vulkan y-flip correction), quadrant
            // offset for this cascade in the 2x2 atlas.
            val quadrantX = (cascade % 2) * 0.5f
            val quadrantY = (cascade / 2) * 0.5f
            val baseU =
                function.fAdd(
                    floatType,
                    const(quadrantX),
                    function.fMul(
                        floatType,
                        function.fAdd(floatType, const(0.5f), function.fMul(floatType, ndcX, const(0.5f))),
                        const(0.5f),
                    ),
                )
            val baseV =
                function.fAdd(
                    floatType,
                    const(quadrantY),
                    function.fMul(
                        floatType,
                        function.fSub(floatType, const(0.5f), function.fMul(floatType, ndcY, const(0.5f))),
                        const(0.5f),
                    ),
                )
            val shadowDepth =
                function.fAdd(
                    floatType,
                    const(0.5f),
                    function.fMul(floatType, ndcZ, const(0.5f)),
                )
            val bias = slopeBias
            val texel = component(shadowParams, 3)
            var pcfSum = const(0f)
            for (tapY in -1..1) {
                for (tapX in -1..1) {
                    val tapUv =
                        function.construct(
                            vec2Type,
                            listOf(
                                function.fAdd(
                                    floatType,
                                    baseU,
                                    function.fMul(floatType, texel, const(tapX.toFloat())),
                                ),
                                function.fAdd(
                                    floatType,
                                    baseV,
                                    function.fMul(floatType, texel, const(tapY.toFloat())),
                                ),
                            ),
                        )
                    val sampled =
                        function.sampleImplicitLod(vec4Type, shadowSampledImage, tapUv)
                    val lit =
                        function.fOrdGreaterThan(
                            boolType,
                            function.fAdd(floatType, component(sampled, 0), bias),
                            shadowDepth,
                        )
                    pcfSum =
                        function.fAdd(
                            floatType,
                            pcfSum,
                            function.select(floatType, lit, const(1f), const(0f)),
                        )
                }
            }
            var cascadeFactor = function.fDiv(floatType, pcfSum, const(9f))
            // Outside the cascade frustum: no shadow.
            val insideX =
                function.binary(
                    SpirvOp.LOGICAL_AND,
                    boolType,
                    function.fOrdGreaterThan(boolType, ndcX, const(-1f)),
                    function.fOrdLessThan(boolType, ndcX, const(1f)),
                )
            val insideY =
                function.binary(
                    SpirvOp.LOGICAL_AND,
                    boolType,
                    function.fOrdGreaterThan(boolType, ndcY, const(-1f)),
                    function.fOrdLessThan(boolType, ndcY, const(1f)),
                )
            val inside =
                function.binary(SpirvOp.LOGICAL_AND, boolType, insideX, insideY)
            cascadeFactor =
                function.select(floatType, inside, cascadeFactor, const(1f))
            cascadeFactors += cascadeFactor
        }
        // Cascade blend mirroring ShadowCascadePlanner.cascadeBlend:
        // in the last blendFraction of the selected cascade's depth
        // range, mix toward the next cascade's factor so the split
        // seam disappears instead of popping.
        val blendFraction = component(shadowParams, 0)
        var shadowFactor = const(1f)
        for (cascade in 0 until VulkanShaderLayout.SHADOW_CASCADES) {
            val isSelected =
                function.binary(
                    SpirvOp.F_ORD_EQUAL,
                    boolType,
                    cascadeIndexFloat,
                    const(cascade.toFloat()),
                )
            var blended = cascadeFactors[cascade]
            if (cascade < VulkanShaderLayout.SHADOW_CASCADES - 1) {
                val cascadeStart =
                    if (cascade == 0) const(0f) else component(shadowSplits, cascade - 1)
                val cascadeEnd = component(shadowSplits, cascade)
                val blendStart =
                    function.fSub(
                        floatType,
                        cascadeEnd,
                        function.fMul(
                            floatType,
                            function.fSub(floatType, cascadeEnd, cascadeStart),
                            blendFraction,
                        ),
                    )
                val blendWeight =
                    clampScalar(
                        function.fDiv(
                            floatType,
                            function.fSub(floatType, shadowViewDepth, blendStart),
                            maxScalar(
                                function.fSub(floatType, cascadeEnd, blendStart),
                                0.0001f,
                            ),
                        ),
                        0f,
                        1f,
                    )
                blended =
                    function.fAdd(
                        floatType,
                        function.fMul(
                            floatType,
                            cascadeFactors[cascade],
                            function.fSub(floatType, const(1f), blendWeight),
                        ),
                        function.fMul(
                            floatType,
                            cascadeFactors[cascade + 1],
                            blendWeight,
                        ),
                    )
            }
            shadowFactor =
                function.select(floatType, isSelected, blended, shadowFactor)
        }
        val shadowsOn = function.fOrdGreaterThan(boolType, shadowEnabled, const(0.5f))
        shadowFactor = function.select(floatType, shadowsOn, shadowFactor, const(1f))

        var outgoing = constVec3(0f)
        for (light in 0 until VulkanShaderLayout.MAX_LIGHTS) {
            val direction4 =
                loadArrayElement(module, function, vec4Type, blocks.uniformVariable, 2, light)
            val radiance4 =
                loadArrayElement(module, function, vec4Type, blocks.uniformVariable, 3, light)
            val activeCondition = function.fOrdLessThan(boolType, const(light.toFloat()), lightCount)
            var active = function.select(floatType, activeCondition, const(1f), const(0f))
            if (light == 0) {
                active = function.fMul(floatType, active, shadowFactor)
            }
            outgoing =
                function.fAdd(
                    vec3Type,
                    outgoing,
                    brdfContribution(normalize3(xyz(direction4)), xyz(radiance4), active),
                )
        }

        // Clustered punctual lights. Cluster index from gl_FragCoord tile
        // and exponential depth slice of the view-space position, exactly
        // ClusterGridConfig.clusterForFragment on the CPU. Slots past the
        // cluster count contribute zero through `active`; their index
        // loads read zeroed slots and light 0 of a max-sized buffer, so
        // every load is in bounds even with no punctual lights.
        val mat4Type = module.typeMatrix(vec4Type, 4)
        val viewMatrix =
            loadMember(module, function, SpirvEnum.STORAGE_UNIFORM, mat4Type, blocks.uniformVariable, 7)
        val clusterGrid =
            loadMember(module, function, SpirvEnum.STORAGE_UNIFORM, vec4Type, blocks.uniformVariable, 8)
        val clusterDepth =
            loadMember(module, function, SpirvEnum.STORAGE_UNIFORM, vec4Type, blocks.uniformVariable, 9)
        val viewport =
            loadMember(module, function, SpirvEnum.STORAGE_UNIFORM, vec4Type, blocks.uniformVariable, 10)
        val worldPos4 =
            function.construct(
                vec4Type,
                listOf(
                    component(worldPos, 0),
                    component(worldPos, 1),
                    component(worldPos, 2),
                    const(1f),
                ),
            )
        val viewPos = function.matrixTimesVector(vec4Type, viewMatrix, worldPos4)
        val viewDepth = maxScalar(function.fNegate(floatType, component(viewPos, 2)), 0.0001f)
        val fragCoordValue = function.load(vec4Type, fragCoord)

        fun tileIndex(
            coord: Int,
            invSize: Int,
            tiles: Int,
        ): Int {
            val scaled =
                function.fMul(
                    floatType,
                    function.fMul(floatType, coord, invSize),
                    const(tiles.toFloat()),
                )
            val floored =
                function.extInst(floatType, extInst, GlslStd450.FLOOR, scaled)
            val clamped = clampScalar(floored, 0f, (tiles - 1).toFloat())
            return function.result(SpirvOp.CONVERT_F_TO_U, uintType, clamped)
        }
        val tileX = tileIndex(component(fragCoordValue, 0), component(viewport, 2), VulkanShaderLayout.CLUSTER_TILES_X)
        val tileY = tileIndex(component(fragCoordValue, 1), component(viewport, 3), VulkanShaderLayout.CLUSTER_TILES_Y)
        val nearPlane = component(clusterDepth, 0)
        val logRatio = component(clusterDepth, 2)
        val sliceFloat =
            function.fMul(
                floatType,
                function.fDiv(
                    floatType,
                    function.extInst(
                        floatType,
                        extInst,
                        GlslStd450.LOG,
                        function.fDiv(floatType, viewDepth, nearPlane),
                    ),
                    logRatio,
                ),
                component(clusterGrid, 2),
            )
        val sliceClamped =
            clampScalar(
                function.extInst(floatType, extInst, GlslStd450.FLOOR, sliceFloat),
                0f,
                (VulkanShaderLayout.CLUSTER_DEPTH_SLICES - 1).toFloat(),
            )
        val slice = function.result(SpirvOp.CONVERT_F_TO_U, uintType, sliceClamped)

        fun uintMul(
            a: Int,
            b: Int,
        ): Int = function.binary(SpirvOp.I_MUL, uintType, a, module.constantUint(b))

        fun uintAdd(
            a: Int,
            b: Int,
        ): Int = function.binary(SpirvOp.I_ADD, uintType, a, b)
        val clusterIndex =
            uintAdd(
                uintMul(
                    uintAdd(uintMul(slice, VulkanShaderLayout.CLUSTER_TILES_Y), tileY),
                    VulkanShaderLayout.CLUSTER_TILES_X,
                ),
                tileX,
            )
        val clusterStride = VulkanShaderLayout.CLUSTER_MAX_PER_CLUSTER + 1
        val clusterBase = uintMul(clusterIndex, clusterStride)
        val uintPtrType = module.typePointer(SpirvEnum.STORAGE_BUFFER, uintType)
        val vec4PtrType = module.typePointer(SpirvEnum.STORAGE_BUFFER, vec4Type)

        fun loadClusterUint(offset: Int): Int {
            val index = uintAdd(clusterBase, module.constantUint(offset))
            val chain =
                function.accessChain(uintPtrType, clusterIndicesVariable, listOf(module.constantInt(0), index))
            return function.load(uintType, chain)
        }

        fun loadLightVec4(
            lightIndex: Int,
            field: Int,
        ): Int {
            val index = uintAdd(uintMul(lightIndex, 4), module.constantUint(field))
            val chain =
                function.accessChain(vec4PtrType, clusterLightsVariable, listOf(module.constantInt(0), index))
            return function.load(vec4Type, chain)
        }
        val clusterLightCount = loadClusterUint(0)
        val punctualCount = component(clusterDepth, 3)
        for (slot in 0 until VulkanShaderLayout.CLUSTER_MAX_PER_CLUSTER) {
            // The index load below is unconditional (inactive slots
            // are masked by `active`, not branched around), so the
            // dereference must be in bounds for ANY buffer contents:
            // clamp a corrupt/stale index to light 0 instead of
            // reading outside the light SSBO. robustBufferAccess is
            // not enabled, and an out-of-bounds SSBO read is a wild
            // pointer dereference on lavapipe/llvmpipe (the wave-7
            // presenter SIGSEGV), not a benign zero.
            val rawLightIndex = loadClusterUint(1 + slot)
            val lightIndex =
                function.select(
                    uintType,
                    function.binary(
                        SpirvOp.U_LESS_THAN,
                        boolType,
                        rawLightIndex,
                        module.constantUint(VulkanShaderLayout.MAX_PUNCTUAL_LIGHTS),
                    ),
                    rawLightIndex,
                    module.constantUint(0),
                )
            val positionRadius = loadLightVec4(lightIndex, 0)
            val colorIntensity = loadLightVec4(lightIndex, 1)
            val spotDirCosOuter = loadLightVec4(lightIndex, 2)
            val spotCosInnerPad = loadLightVec4(lightIndex, 3)
            val toLight = function.fSub(vec3Type, xyz(positionRadius), worldPos)
            val distance =
                maxScalar(
                    function.extInst(floatType, extInst, GlslStd450.LENGTH, toLight),
                    0.01f,
                )
            val lightDir =
                function.vectorTimesScalar(
                    vec3Type,
                    toLight,
                    function.fDiv(floatType, const(1f), distance),
                )
            val radius = maxScalar(component(positionRadius, 3), 0.01f)
            val ratio = clampScalar(function.fDiv(floatType, distance, radius), 0f, 1f)
            val ratio2 = function.fMul(floatType, ratio, ratio)
            val windowBase = function.fSub(floatType, const(1f), function.fMul(floatType, ratio2, ratio2))
            var attenuation =
                function.fDiv(
                    floatType,
                    function.fMul(floatType, windowBase, windowBase),
                    function.fMul(floatType, distance, distance),
                )
            // Spot cone: spotDir == 0 marks a point light (cosOuter = -1
            // makes the cone factor 1 everywhere via the select below).
            val spotDir = xyz(spotDirCosOuter)
            val spotLength = function.extInst(floatType, extInst, GlslStd450.LENGTH, spotDir)
            val cosAngle =
                function.dot(
                    floatType,
                    spotDir,
                    function.vectorTimesScalar(
                        vec3Type,
                        toLight,
                        function.fDiv(floatType, const(-1f), distance),
                    ),
                )
            val cosOuter = component(spotDirCosOuter, 3)
            val cosInner = component(spotCosInnerPad, 0)
            val coneT =
                clampScalar(
                    function.fDiv(
                        floatType,
                        function.fSub(floatType, cosAngle, cosOuter),
                        maxScalar(function.fSub(floatType, cosInner, cosOuter), 0.0001f),
                    ),
                    0f,
                    1f,
                )
            val coneSmooth =
                function.fMul(
                    floatType,
                    function.fMul(floatType, coneT, coneT),
                    function.fSub(floatType, const(3f), function.fMul(floatType, const(2f), coneT)),
                )
            val isSpot = function.fOrdGreaterThan(boolType, spotLength, const(0.5f))
            val cone = function.select(floatType, isSpot, coneSmooth, const(1f))
            attenuation = function.fMul(floatType, attenuation, cone)
            val slotActive =
                function.binary(
                    SpirvOp.U_LESS_THAN,
                    boolType,
                    module.constantUint(slot),
                    clusterLightCount,
                )
            val anyPunctual = function.fOrdGreaterThan(boolType, punctualCount, const(0.5f))
            val active =
                function.select(
                    floatType,
                    function.binary(SpirvOp.LOGICAL_AND, boolType, slotActive, anyPunctual),
                    const(1f),
                    const(0f),
                )
            val radiance =
                function.vectorTimesScalar(
                    vec3Type,
                    xyz(colorIntensity),
                    function.fMul(floatType, component(colorIntensity, 3), attenuation),
                )
            outgoing = function.fAdd(vec3Type, outgoing, brdfContribution(lightDir, radiance, active))
        }

        val ambientSky =
            loadMember(module, function, SpirvEnum.STORAGE_UNIFORM, vec4Type, blocks.uniformVariable, 4)
        val ambientGround =
            loadMember(module, function, SpirvEnum.STORAGE_UNIFORM, vec4Type, blocks.uniformVariable, 5)
        val hemisphere =
            function.fAdd(
                floatType,
                function.fMul(floatType, component(normal, 1), const(0.5f)),
                const(0.5f),
            )
        val irradiance =
            function.vectorTimesScalar(
                vec3Type,
                function.extInst(vec3Type, extInst, GlslStd450.F_MIX, xyz(ambientGround), xyz(ambientSky), hemisphere),
                component(ambientSky, 3),
            )
        val ambientDiffuse =
            function.vectorTimesScalar(
                vec3Type,
                function.fMul(vec3Type, albedo, irradiance),
                function.fSub(floatType, const(1f), function.fMul(floatType, metallic, const(0.5f))),
            )
        val ambientSpecular =
            function.vectorTimesScalar(
                vec3Type,
                function.fMul(vec3Type, f0, irradiance),
                powScalar(function.fSub(floatType, const(1f), roughness), 2f),
            )
        val ambient = function.fAdd(vec3Type, ambientDiffuse, ambientSpecular)
        var color = function.fAdd(vec3Type, function.fAdd(vec3Type, ambient, outgoing), xyz(emissive))
        color = function.vectorTimesScalar(vec3Type, color, exposure)

        // ACES filmic approximation, component-wise on vec3.
        val acesNumerator =
            function.fMul(
                vec3Type,
                color,
                function.fAdd(
                    vec3Type,
                    function.vectorTimesScalar(vec3Type, color, const(2.51f)),
                    constVec3(0.03f),
                ),
            )
        val acesDenominator =
            function.fAdd(
                vec3Type,
                function.fMul(
                    vec3Type,
                    color,
                    function.fAdd(
                        vec3Type,
                        function.vectorTimesScalar(vec3Type, color, const(2.43f)),
                        constVec3(0.59f),
                    ),
                ),
                constVec3(0.14f),
            )
        color =
            function.extInst(
                vec3Type,
                extInst,
                GlslStd450.F_CLAMP,
                function.fDiv(vec3Type, acesNumerator, acesDenominator),
                constVec3(0f),
                constVec3(1f),
            )

        // Manual sRGB encode only for UNORM targets; sRGB framebuffers do
        // this in hardware and must receive the linear value above.
        val linearPart = function.vectorTimesScalar(vec3Type, color, const(12.92f))
        val gammaPart =
            function.fSub(
                vec3Type,
                function.vectorTimesScalar(
                    vec3Type,
                    function.extInst(
                        vec3Type,
                        extInst,
                        GlslStd450.POW,
                        color,
                        constVec3(1f / 2.4f),
                    ),
                    const(1.055f),
                ),
                constVec3(0.055f),
            )
        val aboveThreshold =
            function.fOrdGreaterThan(boolVec3Type, color, constVec3(0.0031308f))
        val encoded = function.select(vec3Type, aboveThreshold, gammaPart, linearPart)
        val encodeCondition = function.fOrdGreaterThan(boolType, encodeSrgb, const(0.5f))
        color = function.select(vec3Type, encodeCondition, encoded, color)

        val finalColor =
            function.construct(
                vec4Type,
                listOf(component(color, 0), component(color, 1), component(color, 2), alpha),
            )
        function.store(outColor, finalColor)
        function.returnVoid()
        function.finish()
        return module.build()
    }

    /**
     * Shadow-cascade vertex: world position from the push model matrix,
     * projected by cascadeViewProjection[cascade] where cascade comes
     * from push emissive.w, through the Vulkan clip correction. Only
     * gl_Position is written; the depth attachment does the rest.
     */
    public fun shadowVertex(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        module.capability(SpirvEnum.CAPABILITY_MATRIX)
        val floatType = module.typeFloat()
        val boolType = module.typeBool()
        val vec3Type = module.typeVector(floatType, 3)
        val vec4Type = module.typeVector(floatType, 4)
        val mat4Type = module.typeMatrix(vec4Type, 4)
        val blocks = declareBlocks(module)
        val inPosition = module.globalVariable(SpirvEnum.STORAGE_INPUT, vec3Type, "aPosition")
        module.decorate(inPosition, SpirvEnum.DECORATION_LOCATION, 0)
        val inNormal = module.globalVariable(SpirvEnum.STORAGE_INPUT, vec3Type, "aNormal")
        module.decorate(inNormal, SpirvEnum.DECORATION_LOCATION, 1)
        val inUv = module.globalVariable(SpirvEnum.STORAGE_INPUT, module.typeVector(floatType, 2), "aUv")
        module.decorate(inUv, SpirvEnum.DECORATION_LOCATION, 2)
        val inTangent = module.globalVariable(SpirvEnum.STORAGE_INPUT, vec3Type, "aTangent")
        module.decorate(inTangent, SpirvEnum.DECORATION_LOCATION, 3)
        val inColor = module.globalVariable(SpirvEnum.STORAGE_INPUT, vec4Type, "aColor")
        module.decorate(inColor, SpirvEnum.DECORATION_LOCATION, 4)
        val glPosition = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4Type, "gl_Position")
        module.decorate(glPosition, SpirvEnum.DECORATION_BUILT_IN, SpirvEnum.BUILT_IN_POSITION)
        val function = module.function(ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_VERTEX,
            function.functionId,
            ENTRY_POINT,
            listOf(
                blocks.uniformVariable,
                blocks.pushVariable,
                inPosition,
                inNormal,
                inUv,
                inTangent,
                inColor,
                glPosition,
            ),
        )
        function.label()
        val position = function.load(vec3Type, inPosition)
        val model =
            loadMember(module, function, SpirvEnum.STORAGE_PUSH_CONSTANT, mat4Type, blocks.pushVariable, 0)
        val emissive =
            loadMember(module, function, SpirvEnum.STORAGE_PUSH_CONSTANT, vec4Type, blocks.pushVariable, 3)
        val cascadeFloat = function.extract(floatType, emissive, 3)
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
        val worldPosition = function.matrixTimesVector(vec4Type, model, localPosition)
        // Select the cascade matrix by index (unrolled select chain).
        var clip: Int? = null
        for (cascade in 0 until VulkanShaderLayout.SHADOW_CASCADES) {
            val cascadeMatrix =
                loadArrayElement(module, function, mat4Type, blocks.uniformVariable, 11, cascade)
            val cascadeClip = function.matrixTimesVector(vec4Type, cascadeMatrix, worldPosition)
            val isSelected =
                function.binary(
                    SpirvOp.F_ORD_EQUAL,
                    boolType,
                    cascadeFloat,
                    module.constantFloat(cascade.toFloat()),
                )
            clip =
                if (clip == null) {
                    cascadeClip
                } else {
                    function.select(vec4Type, isSelected, cascadeClip, clip)
                }
        }
        // Vulkan clip correction: y -> -y, z -> 0.5z + 0.5.
        val corrected =
            function.construct(
                vec4Type,
                listOf(
                    function.extract(floatType, clip!!, 0),
                    function.fNegate(floatType, function.extract(floatType, clip, 1)),
                    function.fAdd(
                        floatType,
                        function.fMul(
                            floatType,
                            function.extract(floatType, clip, 2),
                            module.constantFloat(0.5f),
                        ),
                        function.fMul(
                            floatType,
                            function.extract(floatType, clip, 3),
                            module.constantFloat(0.5f),
                        ),
                    ),
                    function.extract(floatType, clip, 3),
                ),
            )
        function.store(glPosition, corrected)
        function.returnVoid()
        function.finish()
        return module.build()
    }

    /** Empty fragment for depth-only passes (shadow cascades). */
    public fun depthOnlyFragment(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        val function = module.function(ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_FRAGMENT,
            function.functionId,
            ENTRY_POINT,
            emptyList(),
        )
        module.executionMode(function.functionId, SpirvEnum.MODE_ORIGIN_UPPER_LEFT)
        function.label()
        function.returnVoid()
        function.finish()
        return module.build()
    }

    /**
     * ID-picking fragment: writes the 24-bit instance id from push
     * constants (material.w, 1-based; 0 = nothing) as an RGB colour.
     * No lighting, no texture — depth testing alone decides the winner,
     * which is what makes ID picking occlusion-exact. The target must
     * be an UNORM format so the encoding survives readback byte-exact.
     */
    public fun idFragment(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        module.capability(SpirvEnum.CAPABILITY_MATRIX)
        val floatType = module.typeFloat()
        val vec4Type = module.typeVector(floatType, 4)
        val blocks = declareBlocks(module, includeUniform = false)
        val outColor = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4Type, "fragColor")
        module.decorate(outColor, SpirvEnum.DECORATION_LOCATION, 0)
        val function = module.function(ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_FRAGMENT,
            function.functionId,
            ENTRY_POINT,
            listOf(blocks.pushVariable, outColor),
        )
        module.executionMode(function.functionId, SpirvEnum.MODE_ORIGIN_UPPER_LEFT)
        function.label()
        val material =
            loadMember(module, function, SpirvEnum.STORAGE_PUSH_CONSTANT, vec4Type, blocks.pushVariable, 2)
        val id = function.extract(floatType, material, 3)
        // r = floor(id / 65536), g = floor(mod(id, 65536) / 256),
        // b = mod(id, 256); each scaled to [0, 1] for UNORM storage.
        val extInst = module.importGlslStd450()

        fun channel(divisor: Float): Int {
            val divided =
                function.fDiv(floatType, id, module.constantFloat(divisor))
            val floored =
                function.extInst(floatType, extInst, GlslStd450.FLOOR, divided)
            val wrapped =
                function.binary(
                    SpirvOp.F_MOD,
                    floatType,
                    floored,
                    module.constantFloat(256f),
                )
            return function.fDiv(floatType, wrapped, module.constantFloat(255f))
        }
        val color =
            function.construct(
                vec4Type,
                listOf(
                    channel(65536f),
                    channel(256f),
                    channel(1f),
                    module.constantFloat(1f),
                ),
            )
        function.store(outColor, color)
        function.returnVoid()
        function.finish()
        return module.build()
    }

    /**
     * Buffer-less fullscreen-style triangle from gl_VertexIndex; the
     * smallest pipeline that proves shader modules, dynamic viewport and
     * present work before any scene buffers exist.
     */
    public fun triangleVertex(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        val floatType = module.typeFloat()
        val intType = module.typeInt()
        val boolType = module.typeBool()
        val vec2Type = module.typeVector(floatType, 2)
        val vec4Type = module.typeVector(floatType, 4)
        val vertexIndex = module.globalVariable(SpirvEnum.STORAGE_INPUT, intType, "gl_VertexIndex")
        module.decorate(vertexIndex, SpirvEnum.DECORATION_BUILT_IN, SpirvDecoration.BUILT_IN_VERTEX_INDEX)
        val glPosition = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4Type, "gl_Position")
        module.decorate(glPosition, SpirvEnum.DECORATION_BUILT_IN, SpirvEnum.BUILT_IN_POSITION)
        val function = module.function(ENTRY_POINT)
        module.entryPoint(SpirvEnum.EXEC_VERTEX, function.functionId, ENTRY_POINT, listOf(vertexIndex, glPosition))
        function.label()

        fun constVec2(
            x: Float,
            y: Float,
        ): Int =
            module.constantComposite(
                vec2Type,
                listOf(module.constantFloat(x), module.constantFloat(y)),
            )

        val index = function.load(intType, vertexIndex)
        val isFirst =
            function.binary(SpirvOp.I_EQUAL, boolType, index, module.constantInt(0))
        val isSecond =
            function.binary(SpirvOp.I_EQUAL, boolType, index, module.constantInt(1))
        val position =
            function.select(
                vec2Type,
                isFirst,
                constVec2(-0.75f, 0.75f),
                function.select(vec2Type, isSecond, constVec2(0.75f, 0.75f), constVec2(0f, -0.75f)),
            )
        val clip =
            function.construct(
                vec4Type,
                listOf(
                    function.extract(floatType, position, 0),
                    function.extract(floatType, position, 1),
                    module.constantFloat(0f),
                    module.constantFloat(1f),
                ),
            )
        function.store(glPosition, clip)
        function.returnVoid()
        function.finish()
        return module.build()
    }

    /** Solid-color fragment reading albedo from the shared push block. */
    public fun triangleFragment(apiVersion: VulkanVersion = VulkanVersion(1, 0, 0)): IntArray {
        val module = SpirvAssembler(VulkanShaderLayout.spirvVersionWord(apiVersion))
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        module.capability(SpirvEnum.CAPABILITY_MATRIX)
        val floatType = module.typeFloat()
        val vec4Type = module.typeVector(floatType, 4)
        val blocks = declareBlocks(module, includeUniform = false)
        val outColor = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4Type, "fragColor")
        module.decorate(outColor, SpirvEnum.DECORATION_LOCATION, 0)
        val function = module.function(ENTRY_POINT)
        module.entryPoint(
            SpirvEnum.EXEC_FRAGMENT,
            function.functionId,
            ENTRY_POINT,
            listOf(blocks.pushVariable, outColor),
        )
        module.executionMode(function.functionId, SpirvEnum.MODE_ORIGIN_UPPER_LEFT)
        function.label()
        val albedo =
            loadMember(module, function, SpirvEnum.STORAGE_PUSH_CONSTANT, vec4Type, blocks.pushVariable, 1)
        function.store(outColor, albedo)
        function.returnVoid()
        function.finish()
        return module.build()
    }
}
