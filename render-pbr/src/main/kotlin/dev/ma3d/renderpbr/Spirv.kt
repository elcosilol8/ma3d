package dev.ma3d.renderpbr

/**
 * Pure-Kotlin SPIR-V 1.6 builder, validator, disassembler and a lowering pass
 * from [ShaderProgram] graphs. No glslang, no native tools: the module is
 * assembled word by word in the section order the specification mandates,
 * which makes shader compilation fully offline and unit-testable.
 *
 * Honest scope: this covers the graphics/compute subset Ma3d authors
 * (arithmetic, vectors/matrices, sampled images, structured control flow via
 * selection merge + phi, unrolled loops). It is not a general GLSL compiler
 * and uniforms are emitted as standalone variables, not wrapped in blocks.
 */

public object SpirvOp {
    public const val NOP: Int = 0
    public const val UNDEF: Int = 1
    public const val SOURCE: Int = 3
    public const val NAME: Int = 5
    public const val MEMBER_NAME: Int = 6
    public const val STRING: Int = 7
    public const val EXTENSION: Int = 10
    public const val EXT_INST_IMPORT: Int = 11
    public const val EXT_INST: Int = 12
    public const val MEMORY_MODEL: Int = 14
    public const val ENTRY_POINT: Int = 15
    public const val EXECUTION_MODE: Int = 16
    public const val CAPABILITY: Int = 17
    public const val TYPE_VOID: Int = 19
    public const val TYPE_BOOL: Int = 20
    public const val TYPE_INT: Int = 21
    public const val TYPE_FLOAT: Int = 22
    public const val TYPE_VECTOR: Int = 23
    public const val TYPE_MATRIX: Int = 24
    public const val TYPE_IMAGE: Int = 25
    public const val TYPE_SAMPLER: Int = 26
    public const val TYPE_SAMPLED_IMAGE: Int = 27
    public const val TYPE_ARRAY: Int = 28
    public const val TYPE_RUNTIME_ARRAY: Int = 29
    public const val TYPE_STRUCT: Int = 30
    public const val TYPE_POINTER: Int = 32
    public const val TYPE_FUNCTION: Int = 33
    public const val CONSTANT_TRUE: Int = 41
    public const val CONSTANT_FALSE: Int = 42
    public const val CONSTANT: Int = 43
    public const val CONSTANT_COMPOSITE: Int = 44
    public const val CONSTANT_NULL: Int = 46
    public const val FUNCTION: Int = 54
    public const val FUNCTION_PARAMETER: Int = 55
    public const val FUNCTION_END: Int = 56
    public const val FUNCTION_CALL: Int = 57
    public const val VARIABLE: Int = 59
    public const val LOAD: Int = 61
    public const val STORE: Int = 62
    public const val COPY_MEMORY: Int = 63
    public const val ACCESS_CHAIN: Int = 65
    public const val DECORATE: Int = 71
    public const val MEMBER_DECORATE: Int = 72
    public const val VECTOR_SHUFFLE: Int = 79
    public const val COMPOSITE_CONSTRUCT: Int = 80
    public const val COMPOSITE_EXTRACT: Int = 81
    public const val COMPOSITE_INSERT: Int = 82
    public const val COPY_OBJECT: Int = 83
    public const val TRANSPOSE: Int = 84
    public const val SAMPLED_IMAGE: Int = 86
    public const val IMAGE_SAMPLE_IMPLICIT_LOD: Int = 87
    public const val IMAGE_SAMPLE_EXPLICIT_LOD: Int = 88
    public const val IMAGE_FETCH: Int = 95
    public const val IMAGE_READ: Int = 98
    public const val IMAGE_WRITE: Int = 99
    public const val IMAGE: Int = 100
    public const val CONVERT_F_TO_U: Int = 109
    public const val CONVERT_F_TO_S: Int = 110
    public const val CONVERT_S_TO_F: Int = 111
    public const val CONVERT_U_TO_F: Int = 112
    public const val S_NEGATE: Int = 126
    public const val F_NEGATE: Int = 127
    public const val I_ADD: Int = 128
    public const val F_ADD: Int = 129
    public const val I_SUB: Int = 130
    public const val F_SUB: Int = 131
    public const val I_MUL: Int = 132
    public const val F_MUL: Int = 133
    public const val U_DIV: Int = 134
    public const val S_DIV: Int = 135
    public const val F_DIV: Int = 136
    public const val U_MOD: Int = 137
    public const val S_REM: Int = 138
    public const val F_REM: Int = 140
    public const val F_MOD: Int = 141
    public const val VECTOR_TIMES_SCALAR: Int = 142
    public const val MATRIX_TIMES_SCALAR: Int = 143
    public const val VECTOR_TIMES_MATRIX: Int = 144
    public const val MATRIX_TIMES_VECTOR: Int = 145
    public const val MATRIX_TIMES_MATRIX: Int = 146
    public const val DOT: Int = 148
    public const val LOGICAL_EQUAL: Int = 164
    public const val LOGICAL_NOT_EQUAL: Int = 165
    public const val LOGICAL_OR: Int = 166
    public const val LOGICAL_AND: Int = 167
    public const val LOGICAL_NOT: Int = 168
    public const val SELECT: Int = 169
    public const val I_EQUAL: Int = 170
    public const val I_NOT_EQUAL: Int = 171
    public const val U_GREATER_THAN: Int = 172
    public const val S_GREATER_THAN: Int = 173
    public const val U_GREATER_THAN_EQUAL: Int = 174
    public const val S_GREATER_THAN_EQUAL: Int = 175
    public const val U_LESS_THAN: Int = 176
    public const val S_LESS_THAN: Int = 177
    public const val U_LESS_THAN_EQUAL: Int = 178
    public const val S_LESS_THAN_EQUAL: Int = 179
    public const val F_ORD_EQUAL: Int = 180
    public const val F_ORD_NOT_EQUAL: Int = 182
    public const val F_ORD_LESS_THAN: Int = 184
    public const val F_ORD_GREATER_THAN: Int = 186
    public const val F_ORD_LESS_THAN_EQUAL: Int = 188
    public const val F_ORD_GREATER_THAN_EQUAL: Int = 190
    public const val SHIFT_RIGHT_LOGICAL: Int = 194
    public const val SHIFT_LEFT_LOGICAL: Int = 196
    public const val BITWISE_OR: Int = 197
    public const val BITWISE_XOR: Int = 198
    public const val BITWISE_AND: Int = 199
    public const val NOT: Int = 200
    public const val DP_DX: Int = 207
    public const val DP_DY: Int = 208
    public const val F_WIDTH: Int = 209
    public const val PHI: Int = 245
    public const val LOOP_MERGE: Int = 246
    public const val SELECTION_MERGE: Int = 247
    public const val LABEL: Int = 248
    public const val BRANCH: Int = 249
    public const val BRANCH_CONDITIONAL: Int = 250
    public const val KILL: Int = 252
    public const val RETURN: Int = 253
    public const val RETURN_VALUE: Int = 254
    public const val UNREACHABLE: Int = 255
    public const val CONTROL_BARRIER: Int = 224
    public const val MEMORY_BARRIER: Int = 225

    public val NAMES: Map<Int, String> =
        mapOf(
            NOP to "OpNop",
            UNDEF to "OpUndef",
            SOURCE to "OpSource",
            NAME to "OpName",
            MEMBER_NAME to "OpMemberName",
            STRING to "OpString",
            EXTENSION to "OpExtension",
            EXT_INST_IMPORT to "OpExtInstImport",
            EXT_INST to "OpExtInst",
            MEMORY_MODEL to "OpMemoryModel",
            ENTRY_POINT to "OpEntryPoint",
            EXECUTION_MODE to "OpExecutionMode",
            CAPABILITY to "OpCapability",
            TYPE_VOID to "OpTypeVoid",
            TYPE_BOOL to "OpTypeBool",
            TYPE_INT to "OpTypeInt",
            TYPE_FLOAT to "OpTypeFloat",
            TYPE_VECTOR to "OpTypeVector",
            TYPE_MATRIX to "OpTypeMatrix",
            TYPE_IMAGE to "OpTypeImage",
            TYPE_SAMPLER to "OpTypeSampler",
            TYPE_SAMPLED_IMAGE to "OpTypeSampledImage",
            TYPE_ARRAY to "OpTypeArray",
            TYPE_RUNTIME_ARRAY to "OpTypeRuntimeArray",
            TYPE_STRUCT to "OpTypeStruct",
            TYPE_POINTER to "OpTypePointer",
            TYPE_FUNCTION to "OpTypeFunction",
            CONSTANT_TRUE to "OpConstantTrue",
            CONSTANT_FALSE to "OpConstantFalse",
            CONSTANT to "OpConstant",
            CONSTANT_COMPOSITE to "OpConstantComposite",
            CONSTANT_NULL to "OpConstantNull",
            FUNCTION to "OpFunction",
            FUNCTION_PARAMETER to "OpFunctionParameter",
            FUNCTION_END to "OpFunctionEnd",
            FUNCTION_CALL to "OpFunctionCall",
            VARIABLE to "OpVariable",
            LOAD to "OpLoad",
            STORE to "OpStore",
            COPY_MEMORY to "OpCopyMemory",
            ACCESS_CHAIN to "OpAccessChain",
            DECORATE to "OpDecorate",
            MEMBER_DECORATE to "OpMemberDecorate",
            VECTOR_SHUFFLE to "OpVectorShuffle",
            COMPOSITE_CONSTRUCT to "OpCompositeConstruct",
            COMPOSITE_EXTRACT to "OpCompositeExtract",
            COMPOSITE_INSERT to "OpCompositeInsert",
            COPY_OBJECT to "OpCopyObject",
            TRANSPOSE to "OpTranspose",
            SAMPLED_IMAGE to "OpSampledImage",
            IMAGE_SAMPLE_IMPLICIT_LOD to "OpImageSampleImplicitLod",
            IMAGE_SAMPLE_EXPLICIT_LOD to "OpImageSampleExplicitLod",
            IMAGE_FETCH to "OpImageFetch",
            IMAGE_READ to "OpImageRead",
            IMAGE_WRITE to "OpImageWrite",
            IMAGE to "OpImage",
            CONVERT_F_TO_U to "OpConvertFToU",
            CONVERT_F_TO_S to "OpConvertFToS",
            CONVERT_S_TO_F to "OpConvertSToF",
            CONVERT_U_TO_F to "OpConvertUToF",
            S_NEGATE to "OpSNegate",
            F_NEGATE to "OpFNegate",
            I_ADD to "OpIAdd",
            F_ADD to "OpFAdd",
            I_SUB to "OpISub",
            F_SUB to "OpFSub",
            I_MUL to "OpIMul",
            F_MUL to "OpFMul",
            U_DIV to "OpUDiv",
            S_DIV to "OpSDiv",
            F_DIV to "OpFDiv",
            U_MOD to "OpUMod",
            S_REM to "OpSRem",
            F_REM to "OpFRem",
            F_MOD to "OpFMod",
            VECTOR_TIMES_SCALAR to "OpVectorTimesScalar",
            MATRIX_TIMES_SCALAR to "OpMatrixTimesScalar",
            VECTOR_TIMES_MATRIX to "OpVectorTimesMatrix",
            MATRIX_TIMES_VECTOR to "OpMatrixTimesVector",
            MATRIX_TIMES_MATRIX to "OpMatrixTimesMatrix",
            DOT to "OpDot",
            LOGICAL_EQUAL to "OpLogicalEqual",
            LOGICAL_NOT_EQUAL to "OpLogicalNotEqual",
            LOGICAL_OR to "OpLogicalOr",
            LOGICAL_AND to "OpLogicalAnd",
            LOGICAL_NOT to "OpLogicalNot",
            SELECT to "OpSelect",
            I_EQUAL to "OpIEqual",
            I_NOT_EQUAL to "OpINotEqual",
            U_GREATER_THAN to "OpUGreaterThan",
            S_GREATER_THAN to "OpSGreaterThan",
            U_GREATER_THAN_EQUAL to "OpUGreaterThanEqual",
            S_GREATER_THAN_EQUAL to "OpSGreaterThanEqual",
            U_LESS_THAN to "OpULessThan",
            S_LESS_THAN to "OpSLessThan",
            U_LESS_THAN_EQUAL to "OpULessThanEqual",
            S_LESS_THAN_EQUAL to "OpSLessThanEqual",
            F_ORD_EQUAL to "OpFOrdEqual",
            F_ORD_NOT_EQUAL to "OpFOrdNotEqual",
            F_ORD_LESS_THAN to "OpFOrdLessThan",
            F_ORD_GREATER_THAN to "OpFOrdGreaterThan",
            F_ORD_LESS_THAN_EQUAL to "OpFOrdLessThanEqual",
            F_ORD_GREATER_THAN_EQUAL to "OpFOrdGreaterThanEqual",
            SHIFT_RIGHT_LOGICAL to "OpShiftRightLogical",
            SHIFT_LEFT_LOGICAL to "OpShiftLeftLogical",
            BITWISE_OR to "OpBitwiseOr",
            BITWISE_XOR to "OpBitwiseXor",
            BITWISE_AND to "OpBitwiseAnd",
            NOT to "OpNot",
            DP_DX to "OpDPdx",
            DP_DY to "OpDPdy",
            F_WIDTH to "OpFwidth",
            PHI to "OpPhi",
            LOOP_MERGE to "OpLoopMerge",
            SELECTION_MERGE to "OpSelectionMerge",
            LABEL to "OpLabel",
            BRANCH to "OpBranch",
            BRANCH_CONDITIONAL to "OpBranchConditional",
            KILL to "OpKill",
            RETURN to "OpReturn",
            RETURN_VALUE to "OpReturnValue",
            UNREACHABLE to "OpUnreachable",
            CONTROL_BARRIER to "OpControlBarrier",
            MEMORY_BARRIER to "OpMemoryBarrier",
        )
}

public object SpirvEnum {
    public const val MAGIC: Int = 0x07230203
    public const val VERSION_1_6: Int = 0x00010600
    public const val GENERATOR_MA3D: Int = 0x4D330100

    public const val CAPABILITY_MATRIX: Int = 0
    public const val CAPABILITY_SHADER: Int = 1
    public const val CAPABILITY_GEOMETRY: Int = 2
    public const val CAPABILITY_TESSELLATION: Int = 3
    public const val CAPABILITY_FLOAT64: Int = 10
    public const val CAPABILITY_INT64: Int = 11
    public const val CAPABILITY_IMAGE_QUERY: Int = 50
    public const val CAPABILITY_DERIVATIVE_CONTROL: Int = 51

    public const val ADDRESSING_LOGICAL: Int = 0
    public const val MEMORY_GLSL450: Int = 1
    public const val MEMORY_VULKAN: Int = 3

    public const val EXEC_VERTEX: Int = 0
    public const val EXEC_TESS_CONTROL: Int = 1
    public const val EXEC_TESS_EVAL: Int = 2
    public const val EXEC_GEOMETRY: Int = 3
    public const val EXEC_FRAGMENT: Int = 4
    public const val EXEC_GL_COMPUTE: Int = 5

    public const val STORAGE_UNIFORM_CONSTANT: Int = 0
    public const val STORAGE_INPUT: Int = 1
    public const val STORAGE_UNIFORM: Int = 2
    public const val STORAGE_OUTPUT: Int = 3
    public const val STORAGE_WORKGROUP: Int = 4
    public const val STORAGE_PRIVATE: Int = 6
    public const val STORAGE_FUNCTION: Int = 7
    public const val STORAGE_PUSH_CONSTANT: Int = 9
    public const val STORAGE_IMAGE: Int = 11
    public const val STORAGE_BUFFER: Int = 12

    public const val DECORATION_BLOCK: Int = 2
    public const val DECORATION_BUILT_IN: Int = 11
    public const val DECORATION_FLAT: Int = 14
    public const val DECORATION_LOCATION: Int = 30
    public const val DECORATION_BINDING: Int = 33
    public const val DECORATION_DESCRIPTOR_SET: Int = 34
    public const val DECORATION_OFFSET: Int = 35

    public const val BUILT_IN_POSITION: Int = 0
    public const val BUILT_IN_FRAG_COORD: Int = 15
    public const val BUILT_IN_FRONT_FACING: Int = 17
    public const val BUILT_IN_FRAG_DEPTH: Int = 22
    public const val BUILT_IN_WORKGROUP_SIZE: Int = 25
    public const val BUILT_IN_WORKGROUP_ID: Int = 26
    public const val BUILT_IN_LOCAL_INVOCATION_ID: Int = 27
    public const val BUILT_IN_GLOBAL_INVOCATION_ID: Int = 28

    public const val MODE_ORIGIN_UPPER_LEFT: Int = 7
    public const val MODE_EARLY_FRAGMENT_TESTS: Int = 9
    public const val MODE_LOCAL_SIZE: Int = 17

    public const val DIM_2D: Int = 1
    public const val IMAGE_FORMAT_RGBA16F: Int = 2
    public const val IMAGE_FORMAT_UNKNOWN: Int = 0

    /** GLSL.std.450 extended instruction numbers used by the lowering pass. */
    public val GLSL_STD_450: Map<BuiltinFunction, Int> =
        mapOf(
            BuiltinFunction.SIN to 13,
            BuiltinFunction.COS to 14,
            BuiltinFunction.TAN to 15,
            BuiltinFunction.POW to 26,
            BuiltinFunction.EXP to 27,
            BuiltinFunction.LOG to 28,
            BuiltinFunction.SQRT to 31,
            BuiltinFunction.FLOOR to 8,
            BuiltinFunction.FRACT to 10,
            BuiltinFunction.ABS to 4,
            BuiltinFunction.MIN to 37,
            BuiltinFunction.MAX to 40,
            BuiltinFunction.CLAMP to 43,
            BuiltinFunction.MIX to 46,
            BuiltinFunction.STEP to 48,
            BuiltinFunction.SMOOTHSTEP to 49,
            BuiltinFunction.FMA to 50,
            BuiltinFunction.LENGTH to 66,
            BuiltinFunction.DISTANCE to 67,
            BuiltinFunction.CROSS to 68,
            BuiltinFunction.NORMALIZE to 69,
            BuiltinFunction.REFLECT to 71,
        )
}

internal fun encodeStringWords(text: String): IntArray {
    val bytes = text.encodeToByteArray() + byteArrayOf(0)
    val words = IntArray((bytes.size + 3) / 4)
    for (i in bytes.indices) {
        words[i / 4] = words[i / 4] or ((bytes[i].toInt() and 0xFF) shl (8 * (i % 4)))
    }
    return words
}

internal fun decodeStringWords(
    words: IntArray,
    start: Int,
    maxWords: Int,
): Pair<String, Int> {
    val bytes = ArrayList<Byte>()
    var consumed = 0
    outer@ for (w in 0 until maxWords) {
        val word = words[start + w]
        consumed++
        for (b in 0 until 4) {
            val byte = ((word ushr (8 * b)) and 0xFF).toByte()
            if (byte == 0.toByte()) break@outer
            bytes.add(byte)
        }
    }
    return bytes.toByteArray().decodeToString() to consumed
}

/**
 * Assembles a SPIR-V module section by section. Types and constants are
 * deduplicated by structural key, ids are allocated monotonically, and
 * [build] emits sections in specification order regardless of call order.
 */
public class SpirvModuleBuilder {
    private var nextId = 1
    private val capabilities = LinkedHashSet<Int>()
    private val extensions = ArrayList<String>()
    private var extInstImportId: Int = 0
    private var memoryModel: Pair<Int, Int> = SpirvEnum.ADDRESSING_LOGICAL to SpirvEnum.MEMORY_GLSL450
    private val entryPoints = ArrayList<IntArray>()
    private val executionModes = ArrayList<IntArray>()
    private val debugNames = ArrayList<IntArray>()
    private val annotations = ArrayList<IntArray>()
    private val typesAndConstants = ArrayList<IntArray>()
    private val globals = ArrayList<IntArray>()
    private val functions = ArrayList<IntArray>()
    private val typeCache = HashMap<String, Int>()
    private val constantCache = HashMap<String, Int>()

    public fun newId(): Int = nextId++

    public val bound: Int get() = nextId

    public fun capability(capability: Int): SpirvModuleBuilder {
        capabilities.add(capability)
        return this
    }

    public fun extension(name: String): SpirvModuleBuilder {
        extensions.add(name)
        return this
    }

    public fun importGlslStd450(): Int {
        if (extInstImportId == 0) extInstImportId = newId()
        return extInstImportId
    }

    public fun memoryModel(
        addressing: Int,
        memory: Int,
    ): SpirvModuleBuilder {
        memoryModel = addressing to memory
        return this
    }

    public fun entryPoint(
        executionModel: Int,
        functionId: Int,
        name: String,
        interfaceIds: List<Int> = emptyList(),
    ): SpirvModuleBuilder {
        val nameWords = encodeStringWords(name)
        entryPoints.add(intArrayOf(executionModel, functionId) + nameWords + interfaceIds.toIntArray())
        return this
    }

    public fun executionMode(
        entryPointId: Int,
        mode: Int,
        vararg operands: Int,
    ): SpirvModuleBuilder {
        executionModes.add(intArrayOf(entryPointId, mode) + operands)
        return this
    }

    public fun name(
        targetId: Int,
        name: String,
    ): SpirvModuleBuilder {
        debugNames.add(intArrayOf(targetId) + encodeStringWords(name))
        return this
    }

    public fun decorate(
        targetId: Int,
        decoration: Int,
        vararg operands: Int,
    ): SpirvModuleBuilder {
        annotations.add(intArrayOf(targetId, decoration) + operands)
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

    public fun typeFloat(bits: Int = 32): Int = type("float$bits", SpirvOp.TYPE_FLOAT, intArrayOf(bits))

    public fun typeInt(
        bits: Int = 32,
        signed: Boolean = true,
    ): Int = type("int$bits${if (signed) "s" else "u"}", SpirvOp.TYPE_INT, intArrayOf(bits, if (signed) 1 else 0))

    public fun typeVector(
        componentType: Int,
        count: Int,
    ): Int = type("vec<$componentType,$count>", SpirvOp.TYPE_VECTOR, intArrayOf(componentType, count))

    public fun typeMatrix(
        columnType: Int,
        columns: Int,
    ): Int = type("mat<$columnType,$columns>", SpirvOp.TYPE_MATRIX, intArrayOf(columnType, columns))

    public fun typeSampler(): Int = type("sampler", SpirvOp.TYPE_SAMPLER, intArrayOf())

    /** Sampled image over a 2D float image (the combined texture-sampler shape). */
    public fun typeSampledImage2D(): Int {
        val image =
            type(
                "image2d",
                SpirvOp.TYPE_IMAGE,
                intArrayOf(typeFloat(), SpirvEnum.DIM_2D, 0, 0, 0, 1, SpirvEnum.IMAGE_FORMAT_UNKNOWN),
            )
        return type("sampledImage2d", SpirvOp.TYPE_SAMPLED_IMAGE, intArrayOf(image))
    }

    public fun typeStorageImage2D(format: Int = SpirvEnum.IMAGE_FORMAT_RGBA16F): Int =
        type(
            "storageImage2d$format",
            SpirvOp.TYPE_IMAGE,
            intArrayOf(typeFloat(), SpirvEnum.DIM_2D, 0, 0, 0, 2, format),
        )

    public fun typePointer(
        storageClass: Int,
        pointeeType: Int,
    ): Int = type("ptr<$storageClass,$pointeeType>", SpirvOp.TYPE_POINTER, intArrayOf(storageClass, pointeeType))

    public fun typeFunction(
        returnType: Int,
        parameterTypes: List<Int> = emptyList(),
    ): Int =
        type(
            "fn<$returnType,${parameterTypes.joinToString(",")}>",
            SpirvOp.TYPE_FUNCTION,
            intArrayOf(returnType) + parameterTypes.toIntArray(),
        )

    public fun typeArray(
        elementType: Int,
        lengthConstantId: Int,
    ): Int = type("array<$elementType,$lengthConstantId>", SpirvOp.TYPE_ARRAY, intArrayOf(elementType, lengthConstantId))

    public fun typeStruct(memberTypes: List<Int>): Int =
        type("struct<${memberTypes.joinToString(",")}>", SpirvOp.TYPE_STRUCT, memberTypes.toIntArray())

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

    public fun constantBool(value: Boolean): Int =
        constantCache.getOrPut("b$value") {
            val id = newId()
            val opcode = if (value) SpirvOp.CONSTANT_TRUE else SpirvOp.CONSTANT_FALSE
            typesAndConstants.add(instruction(opcode, intArrayOf(typeBool(), id)))
            id
        }

    public fun constantComposite(
        typeId: Int,
        constituentIds: List<Int>,
    ): Int =
        constantCache.getOrPut("composite<$typeId,${constituentIds.joinToString(",")}>") {
            val id = newId()
            typesAndConstants.add(instruction(SpirvOp.CONSTANT_COMPOSITE, intArrayOf(typeId, id) + constituentIds.toIntArray()))
            id
        }

    public fun constantNull(typeId: Int): Int =
        constantCache.getOrPut("null<$typeId>") {
            val id = newId()
            typesAndConstants.add(instruction(SpirvOp.CONSTANT_NULL, intArrayOf(typeId, id)))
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
        if (name != null) name(id, name)
        return id
    }

    /** Starts a function body; instructions append through [SpirvFunctionBuilder]. */
    public fun function(
        returnType: Int,
        name: String? = null,
    ): SpirvFunctionBuilder {
        val functionId = newId()
        val functionType = typeFunction(returnType)
        if (name != null) name(functionId, name)
        return SpirvFunctionBuilder(this, functionId, returnType, functionType)
    }

    internal fun emitFunction(words: IntArray) {
        functions.add(words)
    }

    private fun instruction(
        opcode: Int,
        operands: IntArray,
    ): IntArray = intArrayOf(((operands.size + 1) shl 16) or opcode) + operands

    /** Final module words, sections in specification order. */
    public fun build(): IntArray {
        val out = ArrayList<Int>()
        out.add(SpirvEnum.MAGIC)
        out.add(SpirvEnum.VERSION_1_6)
        out.add(SpirvEnum.GENERATOR_MA3D)
        out.add(bound)
        out.add(0)
        for (capability in capabilities.sorted()) out.addAll(instruction(SpirvOp.CAPABILITY, intArrayOf(capability)).toList())
        for (extension in extensions) out.addAll(instruction(SpirvOp.EXTENSION, encodeStringWords(extension)).toList())
        if (extInstImportId != 0) {
            out.addAll(instruction(SpirvOp.EXT_INST_IMPORT, intArrayOf(extInstImportId) + encodeStringWords("GLSL.std.450")).toList())
        }
        out.addAll(instruction(SpirvOp.MEMORY_MODEL, intArrayOf(memoryModel.first, memoryModel.second)).toList())
        for (entry in entryPoints) out.addAll(instruction(SpirvOp.ENTRY_POINT, entry).toList())
        for (mode in executionModes) out.addAll(instruction(SpirvOp.EXECUTION_MODE, mode).toList())
        for (debug in debugNames) out.addAll(instruction(SpirvOp.NAME, debug).toList())
        for (annotation in annotations) out.addAll(instruction(SpirvOp.DECORATE, annotation).toList())
        for (typeOrConstant in typesAndConstants) out.addAll(typeOrConstant.toList())
        for (global in globals) out.addAll(global.toList())
        for (function in functions) out.addAll(function.toList())
        return out.toIntArray()
    }
}

/** Appends instructions to one function body. */
