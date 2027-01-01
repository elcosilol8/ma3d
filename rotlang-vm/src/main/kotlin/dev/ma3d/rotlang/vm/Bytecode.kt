package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue

/**
 * Stack-machine opcodes of the Rotlang bytecode format. Ordinals are part of
 * the format: entries are only appended.
 *
 * Operand meaning by opcode: CONSTANT/LOAD_GLOBAL index the constant pool or
 * global table; STORE_GLOBAL/INIT_GLOBAL/STORE_LOCAL carry the slot/global
 * index in operand and an index into the function's rich-type pool in
 * operand2 (runtime validation and Int-to-Float widening); LOAD_LOCAL indexes
 * frame slots; JUMP/JUMP_IF_FALSE/JUMP_IF_TRUE/SETUP_HANDLER carry an absolute
 * instruction index; CALL_USER/TAIL_CALL carry the function index and argc,
 * CALL_HOST the constant-pool index of the host name and argc, CALL_BUILTIN
 * the [Builtin] ordinal and argc, CALL_VALUE argc; MAKE_CLOSURE the function
 * index and capture count; BUILD_LIST/BUILD_MAP the element/entry count;
 * FIELD the constant-pool index of the field name; TYPE_TEST an index into
 * the rich-type pool.
 */
public enum class Op {
    CONSTANT,
    LOAD_GLOBAL,
    STORE_GLOBAL,
    INIT_GLOBAL,
    LOAD_LOCAL,
    STORE_LOCAL,
    POP,
    DUP,
    ASSERT_BOOL,
    ADD,
    SUB,
    MUL,
    DIV,
    MOD,
    NEG,
    NOT,
    EQ,
    NE,
    LT,
    LE,
    GT,
    GE,
    JUMP,
    JUMP_IF_FALSE,
    JUMP_IF_TRUE,
    CALL_USER,
    CALL_HOST,
    CALL_BUILTIN,
    RETURN,
    BUILD_LIST,
    BUILD_RANGE,
    INDEX,
    LIST_SIZE,
    FIELD,

    // Appended in the Rotlang expansion.
    MAKE_CLOSURE,
    MAKE_HOST_CLOSURE,
    MAKE_BUILTIN_CLOSURE,
    CALL_VALUE,
    TAIL_CALL,
    THROW,
    SETUP_HANDLER,
    POP_HANDLER,
    YIELD,
    BUILD_MAP,
    ITERABLE_LIST,
    INDEX_SET,
    LIST_APPEND,
    LIST_CONCAT,
    MAP_MERGE,
    IS_NULL,
    TYPE_TEST,
    BIT_AND,
    BIT_OR,
    BIT_XOR,
    BIT_NOT,
    SHL,
    SHR,
    POW,
    IN_OP,
    SWAP,
    BUILD_RANGE_EXCLUSIVE,

    // Structured concurrency (wave 6): operand encodes the intrinsic kind.
    // SUSPEND: 0 delayTicks, 1 yieldNow, 2 await, 3 awaitResult, 4 joinAll,
    // 5 send, 6 receive. SPAWN_COROUTINE: 0 launch, 1 async, 2 supervisor.
    // SPAWN_AWAIT: 0 coroutineScope, 1 withTimeout. SCHEDULER_CALL:
    // 0 cancelTask, 1 currentTask, 2 taskState, 3 channel, 4 closeChannel,
    // 5 trySend, 6 tryReceive.
    SUSPEND,
    SPAWN_COROUTINE,
    SPAWN_AWAIT,
    SCHEDULER_CALL,

    // Named-argument call through a function value (wave 7): operand is
    // argc, operand2 the constant-pool index of the comma-joined argument
    // names (empty entry = positional). The VM resolves the names against
    // the callee's declared parameter names at runtime, because a closure
    // value is the only place those names survive.
    CALL_VALUE_NAMED,
}

/** One bytecode instruction with its source span for runtime diagnostics. */
public data class Instr(
    public val op: Op,
    public val operand: Int,
    public val operand2: Int,
    public val span: SourceSpan,
)

/** A compiled function (or the module initializer, named `<init>`). */
public data class CompiledFunction(
    public val name: String,
    public val parameterTypes: List<RotType>,
    public val returnType: RotType,
    public val localCount: Int,
    public val constants: List<RotValue>,
    public val code: List<Instr>,
    public val parameterNames: List<String> = emptyList(),
    public val richParameterTypes: List<TypeExpr> = emptyList(),
    public val richReturnType: TypeExpr = TypeExpr.ANY,
    public val typePool: List<TypeExpr> = emptyList(),
    public val localNames: List<String?> = emptyList(),
    public val isGenerator: Boolean = false,
    public val captureCount: Int = 0,
    public val isSuspend: Boolean = false,
) {
    /** Human-readable bytecode listing, one instruction per line. */
    public fun disassemble(): String {
        val builder = StringBuilder()
        builder
            .append("fun ")
            .append(name)
            .append(" (locals=")
            .append(localCount)
        if (isGenerator) builder.append(", generator")
        if (isSuspend) builder.append(", suspend")
        builder.append(")\n")
        code.forEachIndexed { index, instr ->
            builder
                .append("  ")
                .append(index)
                .append(": ")
                .append(instr.op.name)
            when (instr.op) {
                Op.CONSTANT -> builder.append(" ").append(constants.getOrNull(instr.operand))
                Op.CALL_HOST, Op.MAKE_HOST_CLOSURE, Op.FIELD ->
                    builder
                        .append(" ")
                        .append(constants.getOrNull(instr.operand))
                        .append(" argc=")
                        .append(instr.operand2)
                Op.CALL_USER, Op.TAIL_CALL ->
                    builder
                        .append(" fn#")
                        .append(instr.operand)
                        .append(" argc=")
                        .append(instr.operand2)
                Op.MAKE_CLOSURE ->
                    builder
                        .append(" fn#")
                        .append(instr.operand)
                        .append(" captures=")
                        .append(instr.operand2)
                Op.CALL_BUILTIN, Op.MAKE_BUILTIN_CLOSURE ->
                    builder
                        .append(" ")
                        .append(
                            Builtin.entries
                                .getOrNull(instr.operand)
                                ?.name
                                ?.lowercase(),
                        ).append(" argc=")
                        .append(instr.operand2)
                Op.CALL_VALUE -> builder.append(" argc=").append(instr.operand)
                Op.CALL_VALUE_NAMED ->
                    builder
                        .append(" argc=")
                        .append(instr.operand)
                        .append(" names=")
                        .append(constants.getOrNull(instr.operand2))
                Op.STORE_GLOBAL, Op.INIT_GLOBAL, Op.STORE_LOCAL ->
                    builder
                        .append(" ")
                        .append(instr.operand)
                        .append(" :")
                        .append(typePool.getOrNull(instr.operand2)?.render() ?: "?")
                Op.TYPE_TEST ->
                    builder.append(" ").append(typePool.getOrNull(instr.operand)?.render() ?: "?")
                Op.BUILD_LIST, Op.BUILD_MAP, Op.LOAD_GLOBAL, Op.LOAD_LOCAL,
                Op.JUMP, Op.JUMP_IF_FALSE, Op.JUMP_IF_TRUE, Op.SETUP_HANDLER,
                Op.SUSPEND, Op.SPAWN_COROUTINE, Op.SPAWN_AWAIT, Op.SCHEDULER_CALL,
                -> builder.append(" ").append(instr.operand)
                else -> Unit
            }
            builder.append("  ; ").append(instr.span).append("\n")
        }
        return builder.toString()
    }
}

/** A fully compiled Rotlang module: initializer, user functions and globals. */
public data class CompiledModule(
    public val initializer: CompiledFunction,
    public val functions: List<CompiledFunction>,
    public val globals: List<GlobalInfo>,
) {
    public fun function(name: String): CompiledFunction? = functions.firstOrNull { it.name == name }

    public fun disassemble(): String = (listOf(initializer) + functions).joinToString("\n") { it.disassemble() }

    /** Total instruction count across all functions, for size reporting. */
    public val instructionCount: Int
        get() = initializer.code.size + functions.sumOf { it.code.size }
}

/**
 * Lowers a checked program to stack bytecode. Assumes the checker passed:
 * name resolution here mirrors the checker (locals, then globals; calls
 * resolve variable, then user function, then host function, then builtin).
 * Lambdas were synthesised into hidden functions by the checker, with
 * captures as leading parameters.
 */
internal class Compiler(
    private val checked: CheckedProgram,
    private val host: HostRegistry,
) {
    private val globalIndex: Map<String, Int> =
        checked.globals.mapIndexed { index, global -> global.name to index }.toMap()
    private val allFunctions: List<FunctionDecl> =
        checked.program.functions + checked.lambdaFunctions
    private val functionIndex: Map<String, Int> =
        allFunctions.mapIndexed { index, function -> function.name to index }.toMap()

    private class LoopContext(
        val handlerDepthAtEntry: Int,
    ) {
        val breakJumps: MutableList<Int> = mutableListOf()
        val continueJumps: MutableList<Int> = mutableListOf()
    }

    fun compile(): CompiledModule {
        val captureCounts =
            checked.lambdaNames.entries.associate { (lambda, name) ->
                name to (checked.lambdaCaptures[lambda]?.size ?: 0)
            }
        val functions =
            allFunctions.map { function ->
                val signature = checked.functions.getValue(function.name)
                FunctionCompiler(
                    isInitializer = false,
                    isGenerator = signature.isGenerator,
                    captureCount = captureCounts[function.name] ?: 0,
                    isSuspend = signature.isSuspend,
                ).compileFunction(
                    name = function.name,
                    parameters = function.parameters.map { it.name },
                    signature = signature,
                    body = function.body,
                )
            }
        val initializer =
            FunctionCompiler(isInitializer = true, isGenerator = false)
                .compileFunction(
                    name = "<init>",
                    parameters = emptyList(),
                    signature =
                        FunctionSignature(
                            name = "<init>",
                            parameterTypes = emptyList(),
                            returnType = RotType.UNIT,
                            richReturnType = TypeExpr.UNIT,
                        ),
                    body = checked.program.body,
                )
        return CompiledModule(initializer, functions, checked.globals)
    }

    private inner class FunctionCompiler(
        private val isInitializer: Boolean,
        private val isGenerator: Boolean,
        private val captureCount: Int = 0,
        private val isSuspend: Boolean = false,
    ) {
        private val code: MutableList<Instr> = mutableListOf()
        private val constants: MutableList<RotValue> = mutableListOf()
        private val typePool: MutableList<TypeExpr> = mutableListOf()
        private val scopes: MutableList<MutableMap<String, Int>> = mutableListOf()
        private val localTypes: MutableMap<Int, TypeExpr> = mutableMapOf()
        private val localNames: MutableMap<Int, String> = mutableMapOf()
        private var nextSlot: Int = 0
        private var maxSlot: Int = 0
        private var handlerDepth: Int = 0

        private val loops: MutableList<LoopContext> = mutableListOf()

        fun compileFunction(
            name: String,
            parameters: List<String>,
            signature: FunctionSignature,
            body: List<Stmt>,
        ): CompiledFunction {
            scopes += mutableMapOf()
            parameters.forEachIndexed { index, parameter ->
                val slot = allocate(parameter)
                scopes.last()[parameter] = slot
                localTypes[slot] = signature.richParameterTypes.getOrElse(index) { TypeExpr.ANY }
            }
            if (isInitializer) {
                for (statement in body) compileTopLevel(statement)
            } else {
                for (statement in body) compileStatement(statement)
            }
            val endSpan = body.lastOrNull()?.span ?: SourceSpan(1, 1, 0, 0)
            emit(Op.CONSTANT, constant(RotValue.UnitValue), 0, endSpan)
            emit(Op.RETURN, 0, 0, endSpan)
            return CompiledFunction(
                name = name,
                parameterTypes = signature.parameterTypes,
                returnType = signature.returnType,
                localCount = maxSlot,
                constants = constants.toList(),
                code = code.toList(),
                parameterNames = signature.parameterNames,
                richParameterTypes = signature.richParameterTypes,
                richReturnType = signature.richReturnType,
                typePool = typePool.toList(),
                localNames = (0 until maxSlot).map { localNames[it] },
                isGenerator = isGenerator,
                captureCount = captureCount,
                isSuspend = isSuspend,
            )
        }

        private fun allocate(name: String? = null): Int {
            val slot = nextSlot++
            if (nextSlot > maxSlot) maxSlot = nextSlot
            if (name != null) localNames[slot] = name
            return slot
        }

        private fun emit(
            op: Op,
            operand: Int,
            operand2: Int,
            span: SourceSpan,
        ): Int {
            code += Instr(op, operand, operand2, span)
            return code.size - 1
        }

        private fun patchJump(
            at: Int,
            target: Int,
        ) {
            code[at] = code[at].copy(operand = target)
        }

        private fun constant(value: RotValue): Int {
            val existing = constants.indexOf(value)
            if (existing >= 0) return existing
            constants += value
            return constants.size - 1
        }

        private fun typeIndex(type: TypeExpr): Int {
            val existing = typePool.indexOf(type)
            if (existing >= 0) return existing
            typePool += type
            return typePool.size - 1
        }

        private fun lookupLocal(name: String): Int? {
            for (scope in scopes.asReversed()) {
                scope[name]?.let { return it }
            }
            return null
        }

        private fun loadVariable(
            name: String,
            span: SourceSpan,
        ) {
            val local = lookupLocal(name)
            if (local != null) {
                emit(Op.LOAD_LOCAL, local, 0, span)
            } else {
                emit(Op.LOAD_GLOBAL, globalIndex.getValue(name), 0, span)
            }
        }

        private fun storeVariable(
            name: String,
            span: SourceSpan,
        ) {
            val local = lookupLocal(name)
            if (local != null) {
                val type = localTypes[local] ?: TypeExpr.ANY
                emit(Op.STORE_LOCAL, local, typeIndex(type), span)
            } else {
                val index = globalIndex.getValue(name)
                val type = checked.globals[index].richType ?: TypeExpr.ANY
                emit(Op.STORE_GLOBAL, index, typeIndex(type), span)
            }
        }

        private fun compileTopLevel(statement: Stmt) {
            if (statement is Stmt.Declare) {
                compileExpr(statement.initializer)
                val index = globalIndex.getValue(statement.name)
                val type = checked.globals[index].richType ?: TypeExpr.ANY
                emit(Op.INIT_GLOBAL, index, typeIndex(type), statement.span)
            } else {
                compileStatement(statement)
            }
        }

        private fun compileBlock(statements: List<Stmt>) {
            val savedSlot = nextSlot
            scopes += mutableMapOf()
            for (statement in statements) compileStatement(statement)
            scopes.removeAt(scopes.size - 1)
            nextSlot = savedSlot
        }

        private fun compileStatement(statement: Stmt) {
            when (statement) {
                is Stmt.Declare -> {
                    compileExpr(statement.initializer)
                    val slot = allocate(statement.name)
                    scopes.last()[statement.name] = slot
                    val type =
                        checked.declareTypes[statement]
                            ?: statement.richType ?: TypeExpr.ANY
                    localTypes[slot] = type
                    emit(Op.STORE_LOCAL, slot, typeIndex(type), statement.span)
                }
                is Stmt.Assign -> {
                    compileExpr(statement.value)
                    storeVariable(statement.name, statement.span)
                }
                is Stmt.AssignIndex -> {
                    loadVariable(statement.name, statement.span)
                    compileExpr(statement.index)
                    compileExpr(statement.value)
                    emit(Op.INDEX_SET, 0, 0, statement.span)
                    storeVariable(statement.name, statement.span)
                }
                is Stmt.AssignField -> {
                    loadVariable(statement.name, statement.span)
                    emit(
                        Op.CONSTANT,
                        constant(RotValue.StringValue(statement.field)),
                        0,
                        statement.span,
                    )
                    compileExpr(statement.value)
                    emit(Op.INDEX_SET, 0, 0, statement.span)
                    storeVariable(statement.name, statement.span)
                }
                is Stmt.Expression -> {
                    compileExpr(statement.expr)
                    emit(Op.POP, 0, 0, statement.span)
                }
                is Stmt.If -> compileIf(statement)
                is Stmt.While -> {
                    val loopStart = code.size
                    compileExpr(statement.condition)
                    val jumpEnd = emit(Op.JUMP_IF_FALSE, -1, 0, statement.span)
                    val context = LoopContext(handlerDepth)
                    loops += context
                    compileBlock(statement.body)
                    loops.removeAt(loops.size - 1)
                    emit(Op.JUMP, loopStart, 0, statement.span)
                    patchJump(jumpEnd, code.size)
                    context.breakJumps.forEach { patchJump(it, code.size) }
                    context.continueJumps.forEach { patchJump(it, loopStart) }
                }
                is Stmt.DoWhile -> {
                    val loopStart = code.size
                    val context = LoopContext(handlerDepth)
                    loops += context
                    compileBlock(statement.body)
                    loops.removeAt(loops.size - 1)
                    val conditionStart = code.size
                    compileExpr(statement.condition)
                    emit(Op.JUMP_IF_TRUE, loopStart, 0, statement.span)
                    context.breakJumps.forEach { patchJump(it, code.size) }
                    context.continueJumps.forEach { patchJump(it, conditionStart) }
                }
                is Stmt.For -> compileFor(statement)
                is Stmt.Return -> compileReturn(statement)
                is Stmt.Break -> compileLoopJump(statement.span, isBreak = true)
                is Stmt.Continue -> compileLoopJump(statement.span, isBreak = false)
                is Stmt.Block -> compileBlock(statement.body)
                is Stmt.TryCatch -> compileTryCatch(statement)
                is Stmt.Throw -> {
                    compileExpr(statement.value)
                    emit(Op.THROW, 0, 0, statement.span)
                }
                is Stmt.Yield -> {
                    compileExpr(statement.value)
                    emit(Op.YIELD, 0, 0, statement.span)
                }
                is Stmt.Match -> compileMatch(statement.subject, statement.branches, statement.span, asValue = false)
            }
        }

        private fun compileIf(statement: Stmt.If) {
            compileExpr(statement.condition)
            val jumpElse = emit(Op.JUMP_IF_FALSE, -1, 0, statement.span)
            compileBlock(statement.thenBody)
            if (statement.elseBody.isEmpty()) {
                patchJump(jumpElse, code.size)
            } else {
                val jumpEnd = emit(Op.JUMP, -1, 0, statement.span)
                patchJump(jumpElse, code.size)
                compileBlock(statement.elseBody)
                patchJump(jumpEnd, code.size)
            }
        }

        private fun compileLoopJump(
            span: SourceSpan,
            isBreak: Boolean,
        ) {
            popHandlersToLoop(span)
            val at = emit(Op.JUMP, -1, 0, span)
            val context = loops.lastOrNull() ?: return
            if (isBreak) context.breakJumps.add(at) else context.continueJumps.add(at)
        }

        private fun popHandlersToLoop(span: SourceSpan) {
            val context = loops.lastOrNull() ?: return
            repeat(handlerDepth - context.handlerDepthAtEntry) {
                emit(Op.POP_HANDLER, 0, 0, span)
            }
        }

        private fun compileReturn(statement: Stmt.Return) {
            val value = statement.value
            // Tail call: `return f(args)` reuses the frame when no exception
            // handler of this frame is active and this is not a generator.
            if (value is Expr.Call &&
                handlerDepth == 0 &&
                !isGenerator &&
                lookupLocal(value.name) == null &&
                value.name !in globalIndex &&
                functionIndex.containsKey(value.name)
            ) {
                val signature = checked.functions.getValue(value.name)
                compileResolvedArguments(value, signature)
                emit(
                    Op.TAIL_CALL,
                    functionIndex.getValue(value.name),
                    signature.parameterNames.size,
                    statement.span,
                )
                return
            }
            if (value != null) {
                compileExpr(value)
            } else {
                emit(Op.CONSTANT, constant(RotValue.UnitValue), 0, statement.span)
            }
            emit(Op.RETURN, 0, 0, statement.span)
        }

        private fun compileTryCatch(statement: Stmt.TryCatch) {
            val setupAt = emit(Op.SETUP_HANDLER, -1, 0, statement.span)
            handlerDepth++
            compileBlock(statement.body)
            handlerDepth--
            emit(Op.POP_HANDLER, 0, 0, statement.span)
            val jumpEnd = emit(Op.JUMP, -1, 0, statement.span)
            patchJump(setupAt, code.size)
            // Thrown value is on the stack.
            val savedSlot = nextSlot
            scopes += mutableMapOf()
            if (statement.catchName != null) {
                val slot = allocate(statement.catchName)
                scopes.last()[statement.catchName] = slot
                localTypes[slot] = TypeExpr.ANY
                emit(Op.STORE_LOCAL, slot, typeIndex(TypeExpr.ANY), statement.span)
            } else {
                emit(Op.POP, 0, 0, statement.span)
            }
            for (inner in statement.catchBody) compileStatement(inner)
            scopes.removeAt(scopes.size - 1)
            nextSlot = savedSlot
            patchJump(jumpEnd, code.size)
        }

        private fun compileFor(statement: Stmt.For) {
            val savedSlot = nextSlot
            scopes += mutableMapOf()
            compileExpr(statement.iterable)
            emit(Op.ITERABLE_LIST, 0, 0, statement.span)
            val listSlot = allocate()
            localTypes[listSlot] = TypeExpr.listOf(TypeExpr.ANY)
            emit(Op.STORE_LOCAL, listSlot, typeIndex(TypeExpr.listOf(TypeExpr.ANY)), statement.span)
            val indexSlot = allocate()
            localTypes[indexSlot] = TypeExpr.INT
            emit(Op.CONSTANT, constant(RotValue.IntValue(0)), 0, statement.span)
            emit(Op.STORE_LOCAL, indexSlot, typeIndex(TypeExpr.INT), statement.span)
            val loopStart = code.size
            emit(Op.LOAD_LOCAL, indexSlot, 0, statement.span)
            emit(Op.LOAD_LOCAL, listSlot, 0, statement.span)
            emit(Op.LIST_SIZE, 0, 0, statement.span)
            emit(Op.LT, 0, 0, statement.span)
            val jumpEnd = emit(Op.JUMP_IF_FALSE, -1, 0, statement.span)
            val variableSlot = allocate(statement.name)
            scopes.last()[statement.name] = variableSlot
            localTypes[variableSlot] = TypeExpr.ANY
            emit(Op.LOAD_LOCAL, listSlot, 0, statement.span)
            emit(Op.LOAD_LOCAL, indexSlot, 0, statement.span)
            emit(Op.INDEX, 0, 0, statement.span)
            emit(Op.STORE_LOCAL, variableSlot, typeIndex(TypeExpr.ANY), statement.span)
            val context = LoopContext(handlerDepth)
            loops += context
            compileBlock(statement.body)
            loops.removeAt(loops.size - 1)
            val incrementStart = code.size
            emit(Op.LOAD_LOCAL, indexSlot, 0, statement.span)
            emit(Op.CONSTANT, constant(RotValue.IntValue(1)), 0, statement.span)
            emit(Op.ADD, 0, 0, statement.span)
            emit(Op.STORE_LOCAL, indexSlot, typeIndex(TypeExpr.INT), statement.span)
            emit(Op.JUMP, loopStart, 0, statement.span)
            patchJump(jumpEnd, code.size)
            context.breakJumps.forEach { patchJump(it, code.size) }
            context.continueJumps.forEach { patchJump(it, incrementStart) }
            scopes.removeAt(scopes.size - 1)
            nextSlot = savedSlot
        }

        /**
         * Compiles a match. In value form every branch leaves exactly one
         * value on the stack; a subject matching nothing throws.
         */
        private fun compileMatch(
            subject: Expr,
            branches: List<Expr.MatchBranch>,
            span: SourceSpan,
            asValue: Boolean,
        ) {
            val savedSlot = nextSlot
            scopes += mutableMapOf()
            compileExpr(subject)
            val subjectSlot = allocate()
            localTypes[subjectSlot] = TypeExpr.ANY
            emit(Op.STORE_LOCAL, subjectSlot, typeIndex(TypeExpr.ANY), span)
            val endJumps = mutableListOf<Int>()
            for (branch in branches) {
                val nextBranchJumps = mutableListOf<Int>()
                compilePatternTest(branch.pattern, subjectSlot, nextBranchJumps)
                val branchSavedSlot = nextSlot
                scopes += mutableMapOf()
                val binding = branch.pattern as? Pattern.Binding
                if (binding != null) {
                    val slot = allocate(binding.name)
                    scopes.last()[binding.name] = slot
                    localTypes[slot] = binding.type ?: TypeExpr.ANY
                    emit(Op.LOAD_LOCAL, subjectSlot, 0, branch.span)
                    emit(
                        Op.STORE_LOCAL,
                        slot,
                        typeIndex(binding.type ?: TypeExpr.ANY),
                        branch.span,
                    )
                }
                if (branch.guard != null) {
                    compileExpr(branch.guard)
                    nextBranchJumps += emit(Op.JUMP_IF_FALSE, -1, 0, branch.span)
                }
                if (branch.value != null) {
                    compileExpr(branch.value)
                    if (!asValue) emit(Op.POP, 0, 0, branch.span)
                } else {
                    for (inner in branch.body) compileStatement(inner)
                    if (asValue) {
                        emit(Op.CONSTANT, constant(RotValue.UnitValue), 0, branch.span)
                    }
                }
                scopes.removeAt(scopes.size - 1)
                nextSlot = branchSavedSlot
                endJumps += emit(Op.JUMP, -1, 0, branch.span)
                nextBranchJumps.forEach { patchJump(it, code.size) }
            }
            // No branch matched.
            emit(
                Op.CONSTANT,
                constant(RotValue.StringValue("match failed: no branch matched the subject")),
                0,
                span,
            )
            emit(Op.THROW, 0, 0, span)
            endJumps.forEach { patchJump(it, code.size) }
            scopes.removeAt(scopes.size - 1)
            nextSlot = savedSlot
        }

        /** Emits a pattern test; jumps to the next branch (recorded) when it fails. */
        private fun compilePatternTest(
            pattern: Pattern,
            subjectSlot: Int,
            failJumps: MutableList<Int>,
        ) {
            when (pattern) {
                is Pattern.Wildcard -> Unit
                is Pattern.Binding -> {
                    if (pattern.type != null) {
                        emit(Op.LOAD_LOCAL, subjectSlot, 0, pattern.span)
                        emit(Op.TYPE_TEST, typeIndex(pattern.type), 0, pattern.span)
                        failJumps += emit(Op.JUMP_IF_FALSE, -1, 0, pattern.span)
                    }
                }
                is Pattern.TypePattern -> {
                    emit(Op.LOAD_LOCAL, subjectSlot, 0, pattern.span)
                    emit(Op.TYPE_TEST, typeIndex(pattern.type), 0, pattern.span)
                    failJumps += emit(Op.JUMP_IF_FALSE, -1, 0, pattern.span)
                }
                is Pattern.Literal -> {
                    emit(Op.LOAD_LOCAL, subjectSlot, 0, pattern.span)
                    emit(Op.CONSTANT, constant(pattern.value), 0, pattern.span)
                    emit(Op.EQ, 0, 0, pattern.span)
                    failJumps += emit(Op.JUMP_IF_FALSE, -1, 0, pattern.span)
                }
                is Pattern.Range -> {
                    emit(Op.LOAD_LOCAL, subjectSlot, 0, pattern.span)
                    emit(Op.TYPE_TEST, typeIndex(TypeExpr.INT), 0, pattern.span)
                    failJumps += emit(Op.JUMP_IF_FALSE, -1, 0, pattern.span)
                    emit(Op.LOAD_LOCAL, subjectSlot, 0, pattern.span)
                    emit(Op.CONSTANT, constant(RotValue.IntValue(pattern.start)), 0, pattern.span)
                    emit(Op.GE, 0, 0, pattern.span)
                    failJumps += emit(Op.JUMP_IF_FALSE, -1, 0, pattern.span)
                    emit(Op.LOAD_LOCAL, subjectSlot, 0, pattern.span)
                    emit(Op.CONSTANT, constant(RotValue.IntValue(pattern.end)), 0, pattern.span)
                    emit(if (pattern.inclusive) Op.LE else Op.LT, 0, 0, pattern.span)
                    failJumps += emit(Op.JUMP_IF_FALSE, -1, 0, pattern.span)
                }
                is Pattern.Or -> {
                    val matchedJumps = mutableListOf<Int>()
                    pattern.alternatives.forEachIndexed { index, alternative ->
                        val alternativeFails = mutableListOf<Int>()
                        compilePatternTest(alternative, subjectSlot, alternativeFails)
                        if (index < pattern.alternatives.size - 1) {
                            matchedJumps += emit(Op.JUMP, -1, 0, pattern.span)
                            alternativeFails.forEach { patchJump(it, code.size) }
                        } else {
                            failJumps += alternativeFails
                        }
                    }
                    matchedJumps.forEach { patchJump(it, code.size) }
                }
            }
        }

        private fun compileExpr(expr: Expr) {
            when (expr) {
                is Expr.Literal -> emit(Op.CONSTANT, constant(expr.value), 0, expr.span)
                is Expr.Variable -> compileVariable(expr)
                is Expr.ListLiteral -> compileListLiteral(expr)
                is Expr.Spread -> error("Spread reached the compiler outside a literal")
                is Expr.MapLiteral -> compileMapLiteral(expr)
                is Expr.Range -> compileRange(expr)
                is Expr.Unary -> compileUnary(expr)
                is Expr.Binary -> compileBinary(expr)
                is Expr.Call -> compileCall(expr)
                is Expr.CallValue -> {
                    compileExpr(expr.callee)
                    expr.arguments.forEach { compileExpr(it) }
                    emitCallValue(expr.arguments.size, expr.argumentNames, expr.span)
                }
                is Expr.Index -> {
                    compileExpr(expr.target)
                    compileExpr(expr.index)
                    emit(Op.INDEX, 0, 0, expr.span)
                }
                is Expr.SafeIndex -> {
                    compileExpr(expr.target)
                    emit(Op.DUP, 0, 0, expr.span)
                    emit(Op.IS_NULL, 0, 0, expr.span)
                    val jumpEnd = emit(Op.JUMP_IF_TRUE, -1, 0, expr.span)
                    compileExpr(expr.index)
                    emit(Op.INDEX, 0, 0, expr.span)
                    patchJump(jumpEnd, code.size)
                }
                is Expr.Field -> {
                    compileExpr(expr.target)
                    emit(Op.FIELD, constant(RotValue.StringValue(expr.name)), 0, expr.span)
                }
                is Expr.SafeField -> {
                    compileExpr(expr.target)
                    emit(Op.DUP, 0, 0, expr.span)
                    emit(Op.IS_NULL, 0, 0, expr.span)
                    val jumpEnd = emit(Op.JUMP_IF_TRUE, -1, 0, expr.span)
                    emit(Op.FIELD, constant(RotValue.StringValue(expr.name)), 0, expr.span)
                    patchJump(jumpEnd, code.size)
                }
                is Expr.Ternary -> compileTernary(expr)
                is Expr.Elvis -> compileElvis(expr)
                is Expr.IsType -> {
                    compileExpr(expr.target)
                    emit(Op.TYPE_TEST, typeIndex(expr.type), 0, expr.span)
                }
                is Expr.Lambda -> compileLambda(expr)
                is Expr.Match -> compileMatch(expr.subject, expr.branches, expr.span, asValue = true)
            }
        }

        private fun compileRange(expr: Expr.Range) {
            compileExpr(expr.start)
            compileExpr(expr.end)
            emit(
                if (expr.inclusive) Op.BUILD_RANGE else Op.BUILD_RANGE_EXCLUSIVE,
                0,
                0,
                expr.span,
            )
        }

        private fun compileUnary(expr: Expr.Unary) {
            compileExpr(expr.operand)
            emit(
                when (expr.op) {
                    UnaryOp.NEG -> Op.NEG
                    UnaryOp.NOT -> Op.NOT
                    UnaryOp.BIT_NOT -> Op.BIT_NOT
                },
                0,
                0,
                expr.span,
            )
        }

        private fun compileTernary(expr: Expr.Ternary) {
            compileExpr(expr.condition)
            val jumpElse = emit(Op.JUMP_IF_FALSE, -1, 0, expr.span)
            compileExpr(expr.thenExpr)
            val jumpEnd = emit(Op.JUMP, -1, 0, expr.span)
            patchJump(jumpElse, code.size)
            compileExpr(expr.elseExpr)
            patchJump(jumpEnd, code.size)
        }

        private fun compileElvis(expr: Expr.Elvis) {
            compileExpr(expr.left)
            emit(Op.DUP, 0, 0, expr.span)
            emit(Op.IS_NULL, 0, 0, expr.span)
            val jumpEnd = emit(Op.JUMP_IF_FALSE, -1, 0, expr.span)
            emit(Op.POP, 0, 0, expr.span)
            compileExpr(expr.right)
            patchJump(jumpEnd, code.size)
        }

        private fun compileLambda(expr: Expr.Lambda) {
            val captures = checked.lambdaCaptures[expr] ?: emptyList()
            for (capture in captures) {
                loadVariable(capture, expr.span)
            }
            val hiddenName = checked.lambdaNames.getValue(expr)
            emit(
                Op.MAKE_CLOSURE,
                functionIndex.getValue(hiddenName),
                captures.size,
                expr.span,
            )
        }

        private fun compileVariable(expr: Expr.Variable) {
            val local = lookupLocal(expr.name)
            when {
                local != null -> emit(Op.LOAD_LOCAL, local, 0, expr.span)
                expr.name in globalIndex ->
                    emit(Op.LOAD_GLOBAL, globalIndex.getValue(expr.name), 0, expr.span)
                functionIndex.containsKey(expr.name) ->
                    emit(Op.MAKE_CLOSURE, functionIndex.getValue(expr.name), 0, expr.span)
                host.isRegistered(expr.name) ->
                    emit(
                        Op.MAKE_HOST_CLOSURE,
                        constant(RotValue.StringValue(expr.name)),
                        0,
                        expr.span,
                    )
                else -> {
                    val builtin =
                        Builtins.signature(expr.name)
                            ?: error("Unresolved variable '${expr.name}' reached the compiler")
                    emit(Op.MAKE_BUILTIN_CLOSURE, builtin.builtin.ordinal, 0, expr.span)
                }
            }
        }

        private fun compileListLiteral(expr: Expr.ListLiteral) {
            if (expr.elements.none { it is Expr.Spread }) {
                expr.elements.forEach { compileExpr(it) }
                emit(Op.BUILD_LIST, expr.elements.size, 0, expr.span)
                return
            }
            emit(Op.BUILD_LIST, 0, 0, expr.span)
            for (element in expr.elements) {
                if (element is Expr.Spread) {
                    compileExpr(element.expr)
                    emit(Op.LIST_CONCAT, 0, 0, element.span)
                } else {
                    compileExpr(element)
                    emit(Op.LIST_APPEND, 0, 0, element.span)
                }
            }
        }

        private fun compileMapLiteral(expr: Expr.MapLiteral) {
            val hasSpread = expr.entries.any { it.value is Expr.Spread }
            if (!hasSpread) {
                for (entry in expr.entries) {
                    if (entry.key != null) {
                        emit(Op.CONSTANT, constant(RotValue.StringValue(entry.key)), 0, entry.span)
                    } else {
                        compileExpr(entry.keyExpr!!)
                    }
                    compileExpr(entry.value)
                }
                emit(Op.BUILD_MAP, expr.entries.size, 0, expr.span)
                return
            }
            emit(Op.BUILD_MAP, 0, 0, expr.span)
            for (entry in expr.entries) {
                if (entry.value is Expr.Spread) {
                    compileExpr(entry.value.expr)
                    emit(Op.MAP_MERGE, 0, 0, entry.span)
                } else {
                    if (entry.key != null) {
                        emit(Op.CONSTANT, constant(RotValue.StringValue(entry.key)), 0, entry.span)
                    } else {
                        compileExpr(entry.keyExpr!!)
                    }
                    compileExpr(entry.value)
                    emit(Op.INDEX_SET, 0, 0, entry.span)
                }
            }
        }

        private fun compileBinary(expr: Expr.Binary) {
            when (expr.op) {
                BinaryOp.AND -> {
                    compileExpr(expr.left)
                    emit(Op.DUP, 0, 0, expr.span)
                    val jumpEnd = emit(Op.JUMP_IF_FALSE, -1, 0, expr.span)
                    emit(Op.POP, 0, 0, expr.span)
                    compileExpr(expr.right)
                    emit(Op.ASSERT_BOOL, 0, 0, expr.span)
                    patchJump(jumpEnd, code.size)
                }
                BinaryOp.OR -> {
                    compileExpr(expr.left)
                    emit(Op.DUP, 0, 0, expr.span)
                    val jumpEnd = emit(Op.JUMP_IF_TRUE, -1, 0, expr.span)
                    emit(Op.POP, 0, 0, expr.span)
                    compileExpr(expr.right)
                    emit(Op.ASSERT_BOOL, 0, 0, expr.span)
                    patchJump(jumpEnd, code.size)
                }
                else -> {
                    compileExpr(expr.left)
                    compileExpr(expr.right)
                    val op =
                        when (expr.op) {
                            BinaryOp.ADD -> Op.ADD
                            BinaryOp.SUB -> Op.SUB
                            BinaryOp.MUL -> Op.MUL
                            BinaryOp.DIV -> Op.DIV
                            BinaryOp.MOD -> Op.MOD
                            BinaryOp.POW -> Op.POW
                            BinaryOp.EQ -> Op.EQ
                            BinaryOp.NE -> Op.NE
                            BinaryOp.LT -> Op.LT
                            BinaryOp.LE -> Op.LE
                            BinaryOp.GT -> Op.GT
                            BinaryOp.GE -> Op.GE
                            BinaryOp.BIT_AND -> Op.BIT_AND
                            BinaryOp.BIT_OR -> Op.BIT_OR
                            BinaryOp.BIT_XOR -> Op.BIT_XOR
                            BinaryOp.SHL -> Op.SHL
                            BinaryOp.SHR -> Op.SHR
                            BinaryOp.IN -> Op.IN_OP
                            BinaryOp.AND, BinaryOp.OR -> error("handled above")
                        }
                    emit(op, 0, 0, expr.span)
                }
            }
        }

        /** Compiles call arguments in parameter order, filling defaults. */
        private fun compileResolvedArguments(
            expr: Expr.Call,
            signature: FunctionSignature,
        ) {
            val resolved = arrayOfNulls<Expr>(signature.parameterNames.size)
            var positional = 0
            expr.arguments.forEachIndexed { index, argument ->
                val argName = expr.argumentNames.getOrNull(index)
                if (argName == null) {
                    resolved[positional++] = argument
                } else {
                    resolved[signature.parameterNames.indexOf(argName)] = argument
                }
            }
            for (index in resolved.indices) {
                val argument =
                    resolved[index] ?: signature.defaults.getOrNull(index)
                        ?: error("Missing argument ${signature.parameterNames[index]} reached the compiler")
                compileExpr(argument)
            }
        }

        /**
         * Arguments in parameter order for a named call against known
         * parameter names (builtin/intrinsic). Omitted optional trailing
         * parameters simply do not compile; the checker already rejected
         * holes. Positional calls pass through unchanged.
         */
        private fun orderedArguments(
            expr: Expr.Call,
            parameterNames: List<String>,
        ): List<Expr> {
            if (expr.argumentNames.all { it == null }) return expr.arguments
            val resolved = arrayOfNulls<Expr>(parameterNames.size)
            var positional = 0
            var seenNamed = false
            expr.arguments.forEachIndexed { index, argument ->
                val argName = expr.argumentNames.getOrNull(index)
                if (argName == null) {
                    // Trailing lambda after named arguments fills the
                    // last unfilled parameter (checker rule).
                    val target =
                        if (seenNamed &&
                            index == expr.arguments.lastIndex &&
                            argument is Expr.Lambda
                        ) {
                            resolved.indices.lastOrNull { resolved[it] == null } ?: -1
                        } else {
                            while (positional < resolved.size && resolved[positional] != null) {
                                positional++
                            }
                            positional
                        }
                    if (target in resolved.indices) {
                        resolved[target] = argument
                        positional = target + 1
                    }
                } else {
                    seenNamed = true
                    val paramIndex = parameterNames.indexOf(argName)
                    if (paramIndex >= 0) resolved[paramIndex] = argument
                }
            }
            return resolved.filterNotNull()
        }

        /** CALL_VALUE, or CALL_VALUE_NAMED when any argument is named. */
        private fun emitCallValue(
            argc: Int,
            argumentNames: List<String?>,
            span: SourceSpan,
        ) {
            if (argumentNames.any { it != null }) {
                val encoded =
                    (0 until argc).joinToString(",") { argumentNames.getOrNull(it) ?: "" }
                emit(
                    Op.CALL_VALUE_NAMED,
                    argc,
                    constant(RotValue.StringValue(encoded)),
                    span,
                )
            } else {
                emit(Op.CALL_VALUE, argc, 0, span)
            }
        }

        private fun compileCall(expr: Expr.Call) {
            val local = lookupLocal(expr.name)
            val userIndex = functionIndex[expr.name]
            val builtin = Builtins.signature(expr.name)
            when {
                local != null || expr.name in globalIndex -> {
                    loadVariable(expr.name, expr.span)
                    expr.arguments.forEach { compileExpr(it) }
                    emitCallValue(expr.arguments.size, expr.argumentNames, expr.span)
                }
                userIndex != null -> {
                    val signature = checked.functions.getValue(expr.name)
                    compileResolvedArguments(expr, signature)
                    emit(Op.CALL_USER, userIndex, signature.parameterNames.size, expr.span)
                }
                host.isRegistered(expr.name) -> {
                    val signature = host.signature(expr.name)!!
                    if (expr.argumentNames.any { it != null }) {
                        val byName = mutableMapOf<String, Expr>()
                        var positional = 0
                        expr.arguments.forEachIndexed { index, argument ->
                            val argName = expr.argumentNames.getOrNull(index)
                            if (argName == null) {
                                byName[signature.parameters[positional++].name] = argument
                            } else {
                                byName[argName] = argument
                            }
                        }
                        for (parameter in signature.parameters) {
                            compileExpr(byName.getValue(parameter.name))
                        }
                    } else {
                        expr.arguments.forEach { compileExpr(it) }
                    }
                    emit(
                        Op.CALL_HOST,
                        constant(RotValue.StringValue(expr.name)),
                        expr.arguments.size,
                        expr.span,
                    )
                }
                builtin != null -> {
                    val ordered = orderedArguments(expr, builtin.parameterNames)
                    ordered.forEach { compileExpr(it) }
                    emit(Op.CALL_BUILTIN, builtin.builtin.ordinal, ordered.size, expr.span)
                }
                SuspendIntrinsics.isIntrinsic(expr.name) -> compileIntrinsicCall(expr)
                else ->
                    error(
                        "Unresolved call '${expr.name}' reached the compiler; checker should have rejected it",
                    )
            }
        }

        /**
         * Lowers a structured-concurrency intrinsic. Arguments compile in
         * source order; the VM pops them in reverse (see Op docs).
         */
        private fun compileIntrinsicCall(expr: Expr.Call) {
            val intrinsic = SuspendIntrinsics.named(expr.name)
            val ordered =
                if (intrinsic != null) {
                    orderedArguments(expr, intrinsic.parameterNames)
                } else {
                    expr.arguments
                }
            ordered.forEach { compileExpr(it) }
            when (expr.name) {
                "launch" -> emit(Op.SPAWN_COROUTINE, 0, 0, expr.span)
                "async" -> emit(Op.SPAWN_COROUTINE, 1, 0, expr.span)
                "supervisorLaunch" -> emit(Op.SPAWN_COROUTINE, 2, 0, expr.span)
                "coroutineScope" -> emit(Op.SPAWN_AWAIT, 0, 0, expr.span)
                "withTimeout" -> emit(Op.SPAWN_AWAIT, 1, 0, expr.span)
                "delayTicks" -> emit(Op.SUSPEND, 0, 0, expr.span)
                "yieldNow" -> emit(Op.SUSPEND, 1, 0, expr.span)
                "await" -> emit(Op.SUSPEND, 2, 0, expr.span)
                "awaitResult" -> emit(Op.SUSPEND, 3, 0, expr.span)
                "joinAll" -> emit(Op.SUSPEND, 4, 0, expr.span)
                "send" -> emit(Op.SUSPEND, 5, 0, expr.span)
                "receive" -> emit(Op.SUSPEND, 6, 0, expr.span)
                "cancelTask" -> emit(Op.SCHEDULER_CALL, 0, 0, expr.span)
                "currentTask" -> emit(Op.SCHEDULER_CALL, 1, 0, expr.span)
                "taskState" -> emit(Op.SCHEDULER_CALL, 2, 0, expr.span)
                "channel" -> emit(Op.SCHEDULER_CALL, 3, 0, expr.span)
                "closeChannel" -> emit(Op.SCHEDULER_CALL, 4, 0, expr.span)
                "trySend" -> emit(Op.SCHEDULER_CALL, 5, 0, expr.span)
                "tryReceive" -> emit(Op.SCHEDULER_CALL, 6, 0, expr.span)
                else -> error("Unknown intrinsic '${expr.name}' reached the compiler")
            }
        }
    }
}
