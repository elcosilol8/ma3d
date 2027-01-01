package dev.ma3d.renderpbr

public class SpirvFunctionBuilder internal constructor(
    private val module: SpirvModuleBuilder,
    public val functionId: Int,
    private val returnType: Int,
    private val functionType: Int,
) {
    private val words = ArrayList<Int>()
    private var finished = false

    init {
        emit(SpirvOp.FUNCTION, returnType, functionId, 0, functionType)
    }

    public fun newId(): Int = module.newId()

    public fun emit(
        opcode: Int,
        vararg operands: Int,
    ): SpirvFunctionBuilder {
        check(!finished) { "function already finished" }
        words.add(((operands.size + 1) shl 16) or opcode)
        operands.forEach { words.add(it) }
        return this
    }

    /** Emits a result-producing instruction and returns the fresh result id. */
    public fun emitResult(
        opcode: Int,
        resultType: Int,
        vararg operands: Int,
    ): Int {
        val id = newId()
        emit(opcode, resultType, id, *operands)
        return id
    }

    public fun label(): Int {
        val id = newId()
        emit(SpirvOp.LABEL, id)
        return id
    }

    public fun branch(targetLabel: Int): SpirvFunctionBuilder = emit(SpirvOp.BRANCH, targetLabel)

    public fun branchConditional(
        condition: Int,
        trueLabel: Int,
        falseLabel: Int,
    ): SpirvFunctionBuilder = emit(SpirvOp.BRANCH_CONDITIONAL, condition, trueLabel, falseLabel)

    public fun selectionMerge(mergeLabel: Int): SpirvFunctionBuilder = emit(SpirvOp.SELECTION_MERGE, mergeLabel, 0)

    public fun load(
        resultType: Int,
        pointerId: Int,
    ): Int = emitResult(SpirvOp.LOAD, resultType, pointerId)

    public fun store(
        pointerId: Int,
        valueId: Int,
    ): SpirvFunctionBuilder = emit(SpirvOp.STORE, pointerId, valueId)

    public fun returnVoid(): SpirvFunctionBuilder = emit(SpirvOp.RETURN)

    public fun kill(): SpirvFunctionBuilder = emit(SpirvOp.KILL)

    public fun finish(): Int {
        check(!finished) { "function already finished" }
        finished = true
        words.add((1 shl 16) or SpirvOp.FUNCTION_END)
        module.emitFunction(words.toIntArray())
        return functionId
    }
}

public data class SpirvInstruction(
    public val opcode: Int,
    public val operands: IntArray,
    public val wordOffset: Int,
) {
    public val name: String get() = SpirvOp.NAMES[opcode] ?: "OpUnknown$opcode"

    override fun equals(other: Any?): Boolean =
        other is SpirvInstruction && opcode == other.opcode && operands.contentEquals(other.operands)

    override fun hashCode(): Int = 31 * opcode + operands.contentHashCode()
}

public object SpirvParser {
    public fun parse(words: IntArray): List<SpirvInstruction> {
        require(words.size >= 5) { "SPIR-V module needs at least the 5-word header" }
        require(words[0] == SpirvEnum.MAGIC) { "bad SPIR-V magic 0x${words[0].toString(16)}" }
        val instructions = ArrayList<SpirvInstruction>()
        var offset = 5
        while (offset < words.size) {
            val first = words[offset]
            val wordCount = first ushr 16
            require(wordCount > 0) { "zero word count at offset $offset" }
            require(offset + wordCount <= words.size) { "instruction at $offset overruns module" }
            instructions.add(
                SpirvInstruction(first and 0xFFFF, words.copyOfRange(offset + 1, offset + wordCount), offset),
            )
            offset += wordCount
        }
        return instructions
    }

    /** Entry point names declared by the module. */
    public fun entryPointNames(words: IntArray): List<String> =
        parse(words)
            .filter { it.opcode == SpirvOp.ENTRY_POINT }
            .map { decodeStringWords(it.operands, 2, it.operands.size - 2).first }
}

/**
 * Structural validator: header, section ordering, id bound/uniqueness,
 * entry-point/function agreement and function/label shape. This is the
 * offline stand-in for spirv-val for the subset Ma3d emits.
 */
public object SpirvValidator {
    private fun sectionRank(opcode: Int): Int =
        when (opcode) {
            SpirvOp.CAPABILITY -> 1
            SpirvOp.EXTENSION -> 2
            SpirvOp.EXT_INST_IMPORT -> 3
            SpirvOp.MEMORY_MODEL -> 4
            SpirvOp.ENTRY_POINT -> 5
            SpirvOp.EXECUTION_MODE -> 6
            SpirvOp.STRING, SpirvOp.SOURCE, SpirvOp.NAME, SpirvOp.MEMBER_NAME -> 7
            SpirvOp.DECORATE, SpirvOp.MEMBER_DECORATE -> 8
            SpirvOp.TYPE_VOID, SpirvOp.TYPE_BOOL, SpirvOp.TYPE_INT, SpirvOp.TYPE_FLOAT, SpirvOp.TYPE_VECTOR,
            SpirvOp.TYPE_MATRIX, SpirvOp.TYPE_IMAGE, SpirvOp.TYPE_SAMPLER, SpirvOp.TYPE_SAMPLED_IMAGE,
            SpirvOp.TYPE_ARRAY, SpirvOp.TYPE_RUNTIME_ARRAY, SpirvOp.TYPE_STRUCT, SpirvOp.TYPE_POINTER, SpirvOp.TYPE_FUNCTION,
            SpirvOp.CONSTANT, SpirvOp.CONSTANT_TRUE, SpirvOp.CONSTANT_FALSE, SpirvOp.CONSTANT_COMPOSITE,
            SpirvOp.CONSTANT_NULL, SpirvOp.UNDEF,
            -> 9
            SpirvOp.VARIABLE -> 10
            else -> 11
        }

    /** Result id position (operand index) for instructions that define one, or -1. */
    private fun resultOperandIndex(opcode: Int): Int =
        when (opcode) {
            SpirvOp.TYPE_VOID, SpirvOp.TYPE_BOOL, SpirvOp.TYPE_INT, SpirvOp.TYPE_FLOAT, SpirvOp.TYPE_VECTOR,
            SpirvOp.TYPE_MATRIX, SpirvOp.TYPE_IMAGE, SpirvOp.TYPE_SAMPLER, SpirvOp.TYPE_SAMPLED_IMAGE,
            SpirvOp.TYPE_ARRAY, SpirvOp.TYPE_RUNTIME_ARRAY, SpirvOp.TYPE_STRUCT, SpirvOp.TYPE_POINTER, SpirvOp.TYPE_FUNCTION,
            SpirvOp.EXT_INST_IMPORT, SpirvOp.LABEL,
            -> 0
            SpirvOp.CONSTANT, SpirvOp.CONSTANT_TRUE, SpirvOp.CONSTANT_FALSE, SpirvOp.CONSTANT_COMPOSITE,
            SpirvOp.CONSTANT_NULL, SpirvOp.UNDEF, SpirvOp.VARIABLE, SpirvOp.FUNCTION,
            -> 1
            SpirvOp.STORE, SpirvOp.BRANCH, SpirvOp.BRANCH_CONDITIONAL, SpirvOp.RETURN, SpirvOp.KILL,
            SpirvOp.FUNCTION_END, SpirvOp.CAPABILITY, SpirvOp.MEMORY_MODEL, SpirvOp.ENTRY_POINT,
            SpirvOp.EXECUTION_MODE, SpirvOp.NAME, SpirvOp.DECORATE, SpirvOp.SELECTION_MERGE,
            SpirvOp.LOOP_MERGE, SpirvOp.IMAGE_WRITE, SpirvOp.COPY_MEMORY, SpirvOp.MEMORY_BARRIER,
            SpirvOp.CONTROL_BARRIER, SpirvOp.EXTENSION, SpirvOp.SOURCE, SpirvOp.STRING, SpirvOp.MEMBER_NAME,
            SpirvOp.MEMBER_DECORATE, SpirvOp.UNREACHABLE, SpirvOp.NOP,
            -> -1
            else -> 1
        }

    @Suppress("CyclomaticComplexMethod")
    public fun validate(words: IntArray): List<String> {
        val errors = ArrayList<String>()
        if (words.size < 5) return listOf("module shorter than header")
        if (words[0] != SpirvEnum.MAGIC) errors.add("bad magic")
        val version = words[1]
        if ((version ushr 16) != 1 || ((version ushr 8) and 0xFF) > 6) errors.add("unsupported SPIR-V version 0x${version.toString(16)}")
        val bound = words[3]
        if (bound <= 0) errors.add("id bound must be positive")
        if (words[4] != 0) errors.add("schema word must be 0")
        val instructions =
            runCatching { SpirvParser.parse(words) }.getOrElse {
                errors.add(it.message ?: "parse failure")
                return errors
            }
        var lastRank = 0
        var inFunction = false
        var functionCount = 0
        var sawMemoryModel = false
        var sawShaderCapability = false
        val definedIds = HashSet<Int>()
        val functionIds = HashSet<Int>()
        val entryFunctionIds = ArrayList<Int>()
        for (instruction in instructions) {
            if (instruction.opcode !in SpirvOp.NAMES) {
                errors.add("unknown opcode ${instruction.opcode} at word ${instruction.wordOffset}")
                continue
            }
            val rank = if (inFunction) 11 else sectionRank(instruction.opcode)
            if (!inFunction && rank < lastRank) {
                errors.add("${instruction.name} out of section order at word ${instruction.wordOffset}")
            }
            if (!inFunction) lastRank = maxOf(lastRank, rank)
            when (instruction.opcode) {
                SpirvOp.MEMORY_MODEL -> sawMemoryModel = true
                SpirvOp.CAPABILITY -> if (instruction.operands.firstOrNull() == SpirvEnum.CAPABILITY_SHADER) sawShaderCapability = true
                SpirvOp.ENTRY_POINT -> entryFunctionIds.add(instruction.operands[1])
                SpirvOp.FUNCTION -> {
                    if (inFunction) errors.add("nested OpFunction")
                    inFunction = true
                    functionCount++
                    functionIds.add(instruction.operands[1])
                }
                SpirvOp.FUNCTION_END -> {
                    if (!inFunction) errors.add("OpFunctionEnd without OpFunction")
                    inFunction = false
                }
                SpirvOp.VARIABLE -> {
                    val storage = instruction.operands.getOrNull(2)
                    if (inFunction && storage != SpirvEnum.STORAGE_FUNCTION) {
                        errors.add("function-scope variable must use Function storage")
                    }
                }
            }
            val resultIndex = resultOperandIndex(instruction.opcode)
            if (resultIndex >= 0 && resultIndex < instruction.operands.size) {
                val id = instruction.operands[resultIndex]
                if (id <= 0 || id >= bound) errors.add("${instruction.name} result id $id outside bound $bound")
                if (!definedIds.add(id)) errors.add("duplicate result id $id (${instruction.name})")
            }
        }
        if (inFunction) errors.add("function never closed with OpFunctionEnd")
        if (!sawMemoryModel) errors.add("missing OpMemoryModel")
        if (!sawShaderCapability) errors.add("missing Shader capability")
        if (functionCount == 0) errors.add("module defines no functions")
        for (entryId in entryFunctionIds) {
            if (entryId !in functionIds) errors.add("entry point references undefined function id $entryId")
        }
        return errors
    }
}

/** Human-readable disassembly, one instruction per line with %id operands. */
public object SpirvDisassembler {
    public fun disassemble(words: IntArray): String {
        val out = StringBuilder()
        out.appendLine("; SPIR-V 1.${(words[1] ushr 8) and 0xFF} bound=${words[3]} words=${words.size}")
        for (instruction in SpirvParser.parse(words)) {
            val operands = instruction.operands
            val rendered =
                when (instruction.opcode) {
                    SpirvOp.NAME -> "%${operands[0]} \"${decodeStringWords(operands, 1, operands.size - 1).first}\""
                    SpirvOp.EXT_INST_IMPORT -> "%${operands[0]} \"${decodeStringWords(operands, 1, operands.size - 1).first}\""
                    SpirvOp.ENTRY_POINT -> {
                        val (name, consumed) = decodeStringWords(operands, 2, operands.size - 2)
                        val interfaceIds = operands.drop(2 + consumed).joinToString(" ") { "%$it" }
                        "${operands[0]} %${operands[1]} \"$name\" $interfaceIds".trim()
                    }
                    SpirvOp.CONSTANT -> "%${operands[0]} %${operands[1]} = ${Float.fromBits(operands[2])}"
                    else ->
                        operands.joinToString(" ") { operand ->
                            if (operand in 1 until words[3]) "%$operand" else operand.toString()
                        }
                }
            out.appendLine("${instruction.name} $rendered".trimEnd())
        }
        return out.toString()
    }
}

/** Lowers a [ShaderProgram] graph to a SPIR-V module. */
public object SpirvCompiler {
    // detekt: module assembly pipeline; splitting would scatter one dispatch table.
    @Suppress("CyclomaticComplexMethod")
    public fun compile(program: ShaderProgram): IntArray {
        val errors = program.validate()
        require(errors.isEmpty()) { "invalid shader program: ${errors.joinToString("; ")}" }
        val module = SpirvModuleBuilder()
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        module.capability(SpirvEnum.CAPABILITY_MATRIX)
        val extInst = module.importGlslStd450()
        module.memoryModel(SpirvEnum.ADDRESSING_LOGICAL, SpirvEnum.MEMORY_GLSL450)

        fun typeId(type: ShaderType): Int =
            when (type) {
                ShaderType.FLOAT -> module.typeFloat()
                ShaderType.VEC2 -> module.typeVector(module.typeFloat(), 2)
                ShaderType.VEC3 -> module.typeVector(module.typeFloat(), 3)
                ShaderType.VEC4 -> module.typeVector(module.typeFloat(), 4)
                ShaderType.INT -> module.typeInt()
                ShaderType.IVEC2 -> module.typeVector(module.typeInt(), 2)
                ShaderType.IVEC3 -> module.typeVector(module.typeInt(), 3)
                ShaderType.IVEC4 -> module.typeVector(module.typeInt(), 4)
                ShaderType.BOOL -> module.typeBool()
                ShaderType.MAT3 -> module.typeMatrix(module.typeVector(module.typeFloat(), 3), 3)
                ShaderType.MAT4 -> module.typeMatrix(module.typeVector(module.typeFloat(), 4), 4)
                ShaderType.SAMPLER2D -> module.typeSampledImage2D()
                ShaderType.IMAGE2D -> module.typeStorageImage2D()
            }

        val interfaceIds = ArrayList<Int>()
        val variableIds = HashMap<String, Pair<Int, ShaderType>>()
        for (input in program.inputs) {
            val id = module.globalVariable(SpirvEnum.STORAGE_INPUT, typeId(input.type), input.name)
            if (input.location >= 0) module.decorate(id, SpirvEnum.DECORATION_LOCATION, input.location)
            if (input.flat) module.decorate(id, SpirvEnum.DECORATION_FLAT)
            variableIds[input.name] = id to input.type
            interfaceIds.add(id)
        }
        for (output in program.outputs) {
            val id = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, typeId(output.type), output.name)
            if (output.location >= 0) module.decorate(id, SpirvEnum.DECORATION_LOCATION, output.location)
            if (output.flat) module.decorate(id, SpirvEnum.DECORATION_FLAT)
            variableIds[output.name] = id to output.type
            interfaceIds.add(id)
        }
        for (uniform in program.uniforms) {
            val storage =
                if (uniform.type == ShaderType.SAMPLER2D || uniform.type == ShaderType.IMAGE2D) {
                    SpirvEnum.STORAGE_UNIFORM_CONSTANT
                } else {
                    SpirvEnum.STORAGE_UNIFORM
                }
            val id = module.globalVariable(storage, typeId(uniform.type), uniform.name)
            module.decorate(id, SpirvEnum.DECORATION_DESCRIPTOR_SET, uniform.set)
            module.decorate(id, SpirvEnum.DECORATION_BINDING, uniform.binding)
            variableIds[uniform.name] = id to uniform.type
        }
        if (program.stage == ShaderStage.VERTEX) {
            val id = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, typeId(ShaderType.VEC4), "gl_Position")
            module.decorate(id, SpirvEnum.DECORATION_BUILT_IN, SpirvEnum.BUILT_IN_POSITION)
            variableIds["gl_Position"] = id to ShaderType.VEC4
            interfaceIds.add(id)
        }
        if (program.stage == ShaderStage.FRAGMENT) {
            val id = module.globalVariable(SpirvEnum.STORAGE_INPUT, typeId(ShaderType.VEC4), "gl_FragCoord")
            module.decorate(id, SpirvEnum.DECORATION_BUILT_IN, SpirvEnum.BUILT_IN_FRAG_COORD)
            variableIds["gl_FragCoord"] = id to ShaderType.VEC4
            interfaceIds.add(id)
        }
        if (program.stage == ShaderStage.COMPUTE) {
            val id = module.globalVariable(SpirvEnum.STORAGE_INPUT, typeId(ShaderType.IVEC3), "gl_GlobalInvocationID")
            module.decorate(id, SpirvEnum.DECORATION_BUILT_IN, SpirvEnum.BUILT_IN_GLOBAL_INVOCATION_ID)
            variableIds["gl_GlobalInvocationID"] = id to ShaderType.IVEC3
            interfaceIds.add(id)
        }

        val function = module.function(module.typeVoid(), "main")
        val executionModel =
            when (program.stage) {
                ShaderStage.VERTEX -> SpirvEnum.EXEC_VERTEX
                ShaderStage.FRAGMENT -> SpirvEnum.EXEC_FRAGMENT
                ShaderStage.COMPUTE -> SpirvEnum.EXEC_GL_COMPUTE
                ShaderStage.GEOMETRY -> SpirvEnum.EXEC_GEOMETRY
                ShaderStage.TESSELLATION_CONTROL -> SpirvEnum.EXEC_TESS_CONTROL
                ShaderStage.TESSELLATION_EVALUATION -> SpirvEnum.EXEC_TESS_EVAL
            }
        module.entryPoint(executionModel, function.functionId, "main", interfaceIds)
        if (program.stage == ShaderStage.FRAGMENT) {
            module.executionMode(function.functionId, SpirvEnum.MODE_ORIGIN_UPPER_LEFT)
        }
        if (program.stage == ShaderStage.COMPUTE) {
            val (x, y, z) = program.workgroupSize
            module.executionMode(function.functionId, SpirvEnum.MODE_LOCAL_SIZE, x, y, z)
        }
        val entryLabel = function.label()

        val lowering = Lowering(module, function, extInst, ::typeId, variableIds)
        lowering.currentLabel = entryLabel
        lowering.run(program.body, HashMap())
        function.returnVoid()
        function.finish()
        return module.build()
    }

    private class Lowering(
        private val module: SpirvModuleBuilder,
        private val function: SpirvFunctionBuilder,
        private val extInst: Int,
        private val typeId: (ShaderType) -> Int,
        private val variableIds: Map<String, Pair<Int, ShaderType>>,
    ) {
        var currentLabel: Int = 0

        fun run(
            statements: List<ShaderStatement>,
            locals: MutableMap<String, Pair<Int, ShaderType>>,
        ) {
            for (statement in statements) {
                when (statement) {
                    is ShaderStatement.DeclareLocal ->
                        locals[statement.name] = lower(statement.value, locals) to statement.value.type
                    is ShaderStatement.AssignLocal ->
                        locals[statement.name] = lower(statement.value, locals) to statement.value.type
                    is ShaderStatement.AssignOutput -> {
                        val value = lower(statement.value, locals)
                        val (variableId, _) =
                            variableIds[statement.name]
                                ?: throw IllegalArgumentException("unknown output ${statement.name}")
                        function.store(variableId, value)
                    }
                    is ShaderStatement.IfElse -> runIfElse(statement, locals)
                    is ShaderStatement.ForLoop -> {
                        for (i in statement.from until statement.toExclusive) {
                            locals[statement.variable] = module.constantInt(i) to ShaderType.INT
                            run(statement.body, locals)
                        }
                    }
                    is ShaderStatement.Discard -> function.kill()
                    is ShaderStatement.Barrier -> {
                        val workgroup = module.constantInt(2)
                        val semantics = module.constantInt(0x100 or 0x8)
                        function.emit(SpirvOp.CONTROL_BARRIER, workgroup, workgroup, semantics)
                    }
                    is ShaderStatement.ImageStore -> {
                        val (imageVariable, _) =
                            variableIds[statement.imageName]
                                ?: throw IllegalArgumentException("unknown image ${statement.imageName}")
                        val image = function.load(typeId(ShaderType.IMAGE2D), imageVariable)
                        val coord = lower(statement.coord, locals)
                        val value = lower(statement.value, locals)
                        function.emit(SpirvOp.IMAGE_WRITE, image, coord, value)
                    }
                }
            }
        }

        private fun runIfElse(
            statement: ShaderStatement.IfElse,
            locals: MutableMap<String, Pair<Int, ShaderType>>,
        ) {
            val condition = lower(statement.condition, locals)
            val thenLabel = function.newId()
            val elseLabel = function.newId()
            val mergeLabel = function.newId()
            function.selectionMerge(mergeLabel)
            function.branchConditional(condition, thenLabel, elseLabel)
            function.emit(SpirvOp.LABEL, thenLabel)
            currentLabel = thenLabel
            val thenLocals = HashMap(locals)
            run(statement.thenBody, thenLocals)
            val thenEndLabel = currentLabel
            function.branch(mergeLabel)
            function.emit(SpirvOp.LABEL, elseLabel)
            currentLabel = elseLabel
            val elseLocals = HashMap(locals)
            run(statement.elseBody, elseLocals)
            val elseEndLabel = currentLabel
            function.branch(mergeLabel)
            function.emit(SpirvOp.LABEL, mergeLabel)
            currentLabel = mergeLabel
            // Merge locals changed on either side with phi nodes.
            val changed =
                (thenLocals.keys + elseLocals.keys).filter { name ->
                    thenLocals[name]?.first != elseLocals[name]?.first
                }
            for (name in changed) {
                val thenValue = thenLocals[name] ?: locals[name] ?: continue
                val elseValue = elseLocals[name] ?: locals[name] ?: continue
                val phiId =
                    function.emitResult(
                        SpirvOp.PHI,
                        typeId(thenValue.second),
                        thenValue.first,
                        thenEndLabel,
                        elseValue.first,
                        elseEndLabel,
                    )
                locals[name] = phiId to thenValue.second
            }
        }

        @Suppress("CyclomaticComplexMethod")
        private fun lower(
            expr: ShaderExpr,
            locals: Map<String, Pair<Int, ShaderType>>,
        ): Int =
            when (expr) {
                is ShaderExpr.ConstFloat -> module.constantFloat(expr.value)
                is ShaderExpr.ConstInt -> module.constantInt(expr.value)
                is ShaderExpr.ConstBool -> module.constantBool(expr.value)
                is ShaderExpr.ConstVec ->
                    module.constantComposite(
                        typeId(expr.type),
                        expr.values.map { module.constantFloat(it) },
                    )
                is ShaderExpr.Ref -> {
                    val local = locals[expr.name]
                    if (local != null) {
                        local.first
                    } else {
                        val (variableId, type) =
                            variableIds[expr.name]
                                ?: throw IllegalArgumentException("unknown symbol ${expr.name}")
                        function.load(typeId(type), variableId)
                    }
                }
                is ShaderExpr.Binary -> lowerBinary(expr, locals)
                is ShaderExpr.Unary -> {
                    val operand = lower(expr.operand, locals)
                    val opcode =
                        when (expr.op) {
                            UnaryOp.NEGATE -> if (expr.type.isIntFamily) SpirvOp.S_NEGATE else SpirvOp.F_NEGATE
                            UnaryOp.NOT -> SpirvOp.LOGICAL_NOT
                        }
                    function.emitResult(opcode, typeId(expr.type), operand)
                }
                is ShaderExpr.Call -> lowerCall(expr, locals)
                is ShaderExpr.CustomCall ->
                    throw IllegalArgumentException("custom call '${expr.name}' has no SPIR-V lowering; inline it in the graph")
                is ShaderExpr.Swizzle -> {
                    val operand = lower(expr.operand, locals)
                    val indices =
                        expr.components.map { component ->
                            maxOf("xyzw".indexOf(component), "rgba".indexOf(component), "stpq".indexOf(component))
                        }
                    if (indices.size == 1) {
                        function.emitResult(SpirvOp.COMPOSITE_EXTRACT, typeId(expr.type), operand, indices[0])
                    } else {
                        function.emitResult(
                            SpirvOp.VECTOR_SHUFFLE,
                            typeId(expr.type),
                            operand,
                            operand,
                            *indices.toIntArray(),
                        )
                    }
                }
                is ShaderExpr.Construct -> {
                    val args = expr.args.map { lower(it, locals) }
                    if (expr.args.size == 1 && expr.args[0].type.isScalar && expr.type.isVector) {
                        function.emitResult(
                            SpirvOp.COMPOSITE_CONSTRUCT,
                            typeId(expr.type),
                            *IntArray(expr.type.components) { args[0] },
                        )
                    } else {
                        function.emitResult(SpirvOp.COMPOSITE_CONSTRUCT, typeId(expr.type), *args.toIntArray())
                    }
                }
                is ShaderExpr.TextureSample -> {
                    val (variableId, _) =
                        variableIds[expr.samplerName]
                            ?: throw IllegalArgumentException("unknown sampler ${expr.samplerName}")
                    val sampledImage = function.load(typeId(ShaderType.SAMPLER2D), variableId)
                    val uv = lower(expr.uv, locals)
                    if (expr.lod == null) {
                        function.emitResult(SpirvOp.IMAGE_SAMPLE_IMPLICIT_LOD, typeId(ShaderType.VEC4), sampledImage, uv)
                    } else {
                        val lod = lower(expr.lod, locals)
                        function.emitResult(
                            SpirvOp.IMAGE_SAMPLE_EXPLICIT_LOD,
                            typeId(ShaderType.VEC4),
                            sampledImage,
                            uv,
                            2,
                            lod,
                        )
                    }
                }
                is ShaderExpr.Ternary -> {
                    val condition = lower(expr.condition, locals)
                    val thenId = lower(expr.thenExpr, locals)
                    val elseId = lower(expr.elseExpr, locals)
                    function.emitResult(SpirvOp.SELECT, typeId(expr.type), condition, thenId, elseId)
                }
            }

        @Suppress("CyclomaticComplexMethod")
        private fun lowerBinary(
            expr: ShaderExpr.Binary,
            locals: Map<String, Pair<Int, ShaderType>>,
        ): Int {
            val left = lower(expr.left, locals)
            val right = lower(expr.right, locals)
            val floatFamily = expr.left.type.isFloatFamily || expr.right.type.isFloatFamily
            val opcode =
                when (expr.op) {
                    BinaryOp.ADD -> if (floatFamily) SpirvOp.F_ADD else SpirvOp.I_ADD
                    BinaryOp.SUBTRACT -> if (floatFamily) SpirvOp.F_SUB else SpirvOp.I_SUB
                    BinaryOp.MULTIPLY ->
                        when {
                            expr.left.type.isMatrix && expr.right.type.isVector -> SpirvOp.MATRIX_TIMES_VECTOR
                            expr.left.type.isVector && expr.right.type.isMatrix -> SpirvOp.VECTOR_TIMES_MATRIX
                            expr.left.type.isMatrix && expr.right.type.isMatrix -> SpirvOp.MATRIX_TIMES_MATRIX
                            expr.left.type.isVector && expr.right.type.isScalar -> SpirvOp.VECTOR_TIMES_SCALAR
                            expr.left.type.isScalar && expr.right.type.isVector -> SpirvOp.VECTOR_TIMES_SCALAR
                            expr.left.type.isMatrix && expr.right.type.isScalar -> SpirvOp.MATRIX_TIMES_SCALAR
                            floatFamily -> SpirvOp.F_MUL
                            else -> SpirvOp.I_MUL
                        }
                    BinaryOp.DIVIDE -> if (floatFamily) SpirvOp.F_DIV else SpirvOp.S_DIV
                    BinaryOp.MODULO -> if (floatFamily) SpirvOp.F_MOD else SpirvOp.S_REM
                    BinaryOp.LESS -> if (floatFamily) SpirvOp.F_ORD_LESS_THAN else SpirvOp.S_LESS_THAN
                    BinaryOp.GREATER -> if (floatFamily) SpirvOp.F_ORD_GREATER_THAN else SpirvOp.S_GREATER_THAN
                    BinaryOp.LESS_EQUAL -> if (floatFamily) SpirvOp.F_ORD_LESS_THAN_EQUAL else SpirvOp.S_LESS_THAN_EQUAL
                    BinaryOp.GREATER_EQUAL -> if (floatFamily) SpirvOp.F_ORD_GREATER_THAN_EQUAL else SpirvOp.S_GREATER_THAN_EQUAL
                    BinaryOp.EQUAL -> if (floatFamily) SpirvOp.F_ORD_EQUAL else SpirvOp.I_EQUAL
                    BinaryOp.NOT_EQUAL -> if (floatFamily) SpirvOp.F_ORD_NOT_EQUAL else SpirvOp.I_NOT_EQUAL
                    BinaryOp.AND -> SpirvOp.LOGICAL_AND
                    BinaryOp.OR -> SpirvOp.LOGICAL_OR
                }
            val (first, second) =
                if (opcode == SpirvOp.VECTOR_TIMES_SCALAR && expr.left.type.isScalar) right to left else left to right
            return function.emitResult(opcode, typeId(expr.type), first, second)
        }

        private fun lowerCall(
            expr: ShaderExpr.Call,
            locals: Map<String, Pair<Int, ShaderType>>,
        ): Int {
            val args = expr.args.map { lower(it, locals) }
            if (expr.function == BuiltinFunction.DOT) {
                return function.emitResult(SpirvOp.DOT, typeId(ShaderType.FLOAT), args[0], args[1])
            }
            val extOpcode =
                SpirvEnum.GLSL_STD_450[expr.function]
                    ?: throw IllegalArgumentException("no GLSL.std.450 mapping for ${expr.function}")
            return function.emitResult(SpirvOp.EXT_INST, typeId(expr.type), extInst, extOpcode, *args.toIntArray())
        }
    }
}
