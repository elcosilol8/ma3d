package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotValue

/**
 * Bytecode verifier for compiled Rotlang modules: the safety net between
 * the compiler/optimizer and the VM.
 *
 * The VM trusts its bytecode (it is produced in-process by the checker and
 * compiler), but three producers deserve a check before execution: the
 * optimizer's peephole pass, hot-reload module swaps, and any future
 * on-disk bytecode format. A single bad jump target or stack imbalance
 * there becomes a crash or silent corruption at runtime; here it becomes a
 * list of precise problems at load time.
 *
 * Two passes per function:
 *
 * 1. **Structural**: every operand is in bounds — constant pool, locals,
 *    globals, function table, builtin ordinals, type pool, jump and
 *    handler targets — and name operands really hold string constants.
 * 2. **Stack depth**: abstract interpretation over the control-flow graph
 *    computing the exact operand-stack depth at every instruction.
 *    Underflow, merge points reached with inconsistent depths, and
 *    falling off the end without `RETURN`/`THROW`/`TAIL_CALL` are
 *    problems. Catch handlers enter with the depth recorded at
 *    `SETUP_HANDLER` plus the thrown value, matching VM dispatch.
 *
 * Unreachable instructions are warnings, not problems: dead code after a
 * return is legal bytecode the optimizer may not have cleaned yet.
 */
public object RotlangBytecodeVerifier {
    /** One verification problem or warning. */
    public data class Problem(
        public val functionName: String,
        public val instructionIndex: Int,
        public val span: SourceSpan?,
        public val message: String,
    ) {
        override fun toString(): String =
            "$functionName[$instructionIndex]" +
                (if (span != null) " at $span" else "") + ": $message"
    }

    /** Per-function verification outcome. */
    public data class FunctionReport(
        public val name: String,
        public val instructionCount: Int,
        /** Deepest operand stack reached on any path; -1 when unverifiable. */
        public val maxStackDepth: Int,
        public val unreachableCount: Int,
        public val problems: List<Problem>,
    ) {
        public val isValid: Boolean
            get() = problems.isEmpty()
    }

    /** Whole-module verification outcome. */
    public data class Report(
        public val functions: List<FunctionReport>,
        public val warnings: List<Problem>,
    ) {
        public val problems: List<Problem>
            get() = functions.flatMap { it.problems }

        public val isValid: Boolean
            get() = problems.isEmpty()

        public fun render(): String {
            val out = StringBuilder()
            out.append(
                "bytecode verification: ${if (isValid) "valid" else "INVALID"}, " +
                    "${functions.size} function(s), ${problems.size} problem(s), " +
                    "${warnings.size} warning(s)\n",
            )
            for (function in functions) {
                out.append(
                    "  ${function.name}: ${function.instructionCount} instruction(s), " +
                        "max stack ${function.maxStackDepth}, " +
                        "${function.unreachableCount} unreachable\n",
                )
            }
            for (problem in problems) out.append("  ERROR ").append(problem.toString()).append('\n')
            for (warning in warnings) out.append("  warn  ").append(warning.toString()).append('\n')
            return out.toString().trimEnd()
        }
    }

    /** Verifies [module] (initializer plus every function). */
    public fun verify(module: CompiledModule): Report {
        val warnings = mutableListOf<Problem>()
        val reports =
            (listOf(module.initializer) + module.functions).map { function ->
                verifyFunction(module, function, warnings)
            }
        return Report(reports, warnings)
    }

    private fun verifyFunction(
        module: CompiledModule,
        function: CompiledFunction,
        warnings: MutableList<Problem>,
    ): FunctionReport {
        val problems = mutableListOf<Problem>()

        fun problem(
            index: Int,
            message: String,
        ) {
            problems += Problem(function.name, index, function.code.getOrNull(index)?.span, message)
        }

        if (function.code.isEmpty()) {
            problem(-1, "function has no instructions")
            return FunctionReport(function.name, 0, -1, 0, problems)
        }
        if (function.localCount < function.parameterTypes.size) {
            problem(
                -1,
                "localCount ${function.localCount} is below parameter count ${function.parameterTypes.size}",
            )
        }

        function.code.forEachIndexed { index, instr ->
            checkOperands(module, function, index, instr, ::problem)
        }

        val depths = IntArray(function.code.size) { -1 }
        var maxDepth = 0
        val worklist = ArrayDeque<Int>()
        depths[0] = 0
        worklist.addLast(0)
        while (worklist.isNotEmpty()) {
            val index = worklist.removeFirst()
            val instr = function.code[index]
            val depth = depths[index]
            val (pops, pushes) = stackEffect(instr)
            if (depth < pops) {
                problem(
                    index,
                    "${instr.op} pops $pops value(s) with only $depth on the stack (underflow)",
                )
                continue
            }
            val after = depth - pops + pushes
            maxDepth = maxOf(maxDepth, depth, after)
            for (successor in successors(function, index, instr)) {
                val successorDepth =
                    if (instr.op == Op.SETUP_HANDLER && successor == instr.operand) {
                        // Dispatch truncates to the recorded depth, then
                        // pushes the thrown value.
                        depth + 1
                    } else {
                        after
                    }
                when {
                    depths[successor] < 0 -> {
                        depths[successor] = successorDepth
                        worklist.addLast(successor)
                    }
                    depths[successor] != successorDepth ->
                        problem(
                            successor,
                            "stack depth ${depths[successor]} here but $successorDepth " +
                                "arriving from instruction $index (${instr.op})",
                        )
                }
            }
            if (fallsThrough(instr) && index == function.code.lastIndex) {
                problem(index, "execution falls off the end of the function after ${instr.op}")
            }
        }

        var unreachable = 0
        function.code.forEachIndexed { index, instr ->
            if (depths[index] < 0) {
                unreachable += 1
                warnings +=
                    Problem(
                        function.name,
                        index,
                        instr.span,
                        "unreachable instruction ${instr.op}",
                    )
            }
        }
        // Merge conflicts can be reported once per arriving edge; dedupe
        // identical messages at the same instruction.
        val deduped = problems.distinctBy { it.instructionIndex to it.message }
        return FunctionReport(
            name = function.name,
            instructionCount = function.code.size,
            maxStackDepth = if (deduped.isEmpty()) maxDepth else -1,
            unreachableCount = unreachable,
            problems = deduped,
        )
    }

    @Suppress("CyclomaticComplexMethod") // exhaustive opcode dispatch
    private fun checkOperands(
        module: CompiledModule,
        function: CompiledFunction,
        index: Int,
        instr: Instr,
        problem: (Int, String) -> Unit,
    ) {
        fun requireRange(
            what: String,
            value: Int,
            size: Int,
        ) {
            if (value < 0 || value >= size) {
                problem(index, "${instr.op} $what $value is outside 0..${size - 1}")
            }
        }

        fun requireStringConstant(what: String) {
            val constant = function.constants.getOrNull(instr.operand)
            if (constant == null) {
                problem(index, "${instr.op} $what index ${instr.operand} is outside the constant pool")
            } else if (constant !is RotValue.StringValue) {
                problem(index, "${instr.op} $what constant must be a String, got ${constant.typeName}")
            }
        }

        when (instr.op) {
            Op.CONSTANT -> requireRange("constant index", instr.operand, function.constants.size)
            Op.LOAD_GLOBAL -> requireRange("global index", instr.operand, module.globals.size)
            Op.STORE_GLOBAL, Op.INIT_GLOBAL -> {
                requireRange("global index", instr.operand, module.globals.size)
                requireRange("type pool index", instr.operand2, function.typePool.size)
            }
            Op.LOAD_LOCAL -> requireRange("local slot", instr.operand, function.localCount)
            Op.STORE_LOCAL -> {
                requireRange("local slot", instr.operand, function.localCount)
                requireRange("type pool index", instr.operand2, function.typePool.size)
            }
            Op.JUMP, Op.JUMP_IF_FALSE, Op.JUMP_IF_TRUE, Op.SETUP_HANDLER ->
                requireRange("jump target", instr.operand, function.code.size)
            Op.CALL_USER, Op.TAIL_CALL -> {
                requireRange("function index", instr.operand, module.functions.size)
                if (instr.operand2 < 0) problem(index, "${instr.op} argc ${instr.operand2} is negative")
            }
            Op.MAKE_CLOSURE -> {
                requireRange("function index", instr.operand, module.functions.size)
                if (instr.operand2 < 0) problem(index, "MAKE_CLOSURE capture count ${instr.operand2} is negative")
            }
            Op.CALL_HOST, Op.MAKE_HOST_CLOSURE, Op.FIELD -> requireStringConstant("name")
            Op.CALL_BUILTIN, Op.MAKE_BUILTIN_CLOSURE ->
                requireRange("builtin ordinal", instr.operand, Builtin.entries.size)
            Op.CALL_VALUE -> if (instr.operand < 0) problem(index, "CALL_VALUE argc ${instr.operand} is negative")
            Op.CALL_VALUE_NAMED -> {
                if (instr.operand < 0) problem(index, "CALL_VALUE_NAMED argc ${instr.operand} is negative")
                val constant = function.constants.getOrNull(instr.operand2)
                if (constant !is RotValue.StringValue) {
                    problem(index, "CALL_VALUE_NAMED names constant ${instr.operand2} must be a String")
                }
            }
            Op.BUILD_LIST, Op.BUILD_MAP ->
                if (instr.operand < 0) problem(index, "${instr.op} count ${instr.operand} is negative")
            Op.TYPE_TEST -> requireRange("type pool index", instr.operand, function.typePool.size)
            Op.SUSPEND ->
                if (instr.operand !in 0..6) problem(index, "SUSPEND kind ${instr.operand} is unknown")
            Op.SPAWN_COROUTINE ->
                if (instr.operand !in 0..2) problem(index, "SPAWN_COROUTINE kind ${instr.operand} is unknown")
            Op.SPAWN_AWAIT ->
                if (instr.operand !in 0..1) problem(index, "SPAWN_AWAIT kind ${instr.operand} is unknown")
            Op.SCHEDULER_CALL ->
                if (instr.operand !in 0..6) problem(index, "SCHEDULER_CALL kind ${instr.operand} is unknown")
            else -> Unit
        }
    }

    /** (pops, pushes) of one instruction, mirroring VM execution. */
    @Suppress("CyclomaticComplexMethod") // exhaustive opcode dispatch
    private fun stackEffect(instr: Instr): Pair<Int, Int> =
        when (instr.op) {
            Op.CONSTANT, Op.LOAD_GLOBAL, Op.LOAD_LOCAL,
            Op.MAKE_HOST_CLOSURE, Op.MAKE_BUILTIN_CLOSURE,
            -> 0 to 1
            Op.STORE_GLOBAL, Op.INIT_GLOBAL, Op.STORE_LOCAL, Op.POP, Op.YIELD -> 1 to 0
            Op.DUP -> 1 to 2
            Op.ASSERT_BOOL -> 1 to 1
            Op.SETUP_HANDLER, Op.POP_HANDLER -> 0 to 0
            Op.SWAP -> 2 to 2
            Op.NEG, Op.NOT, Op.BIT_NOT, Op.IS_NULL, Op.TYPE_TEST,
            Op.LIST_SIZE, Op.ITERABLE_LIST, Op.FIELD,
            -> 1 to 1
            Op.ADD, Op.SUB, Op.MUL, Op.DIV, Op.MOD, Op.POW,
            Op.BIT_AND, Op.BIT_OR, Op.BIT_XOR, Op.SHL, Op.SHR,
            Op.EQ, Op.NE, Op.LT, Op.LE, Op.GT, Op.GE, Op.IN_OP,
            Op.INDEX, Op.LIST_APPEND, Op.LIST_CONCAT, Op.MAP_MERGE,
            Op.BUILD_RANGE, Op.BUILD_RANGE_EXCLUSIVE,
            -> 2 to 1
            Op.INDEX_SET -> 3 to 1
            Op.JUMP -> 0 to 0
            Op.JUMP_IF_FALSE, Op.JUMP_IF_TRUE -> 1 to 0
            Op.CALL_USER, Op.CALL_HOST, Op.CALL_BUILTIN -> instr.operand2 to 1
            Op.TAIL_CALL -> instr.operand2 to 0
            Op.MAKE_CLOSURE -> instr.operand2 to 1
            Op.CALL_VALUE, Op.CALL_VALUE_NAMED -> (instr.operand + 1) to 1
            Op.BUILD_LIST -> instr.operand to 1
            Op.BUILD_MAP -> (instr.operand * 2) to 1
            Op.RETURN, Op.THROW -> 1 to 0
            Op.SUSPEND ->
                when (instr.operand) {
                    1 -> 0 to 1 // yieldNow
                    5 -> 2 to 1 // send(channel, value)
                    else -> 1 to 1
                }
            Op.SPAWN_COROUTINE -> 1 to 1
            Op.SPAWN_AWAIT -> (if (instr.operand == 1) 2 else 1) to 1
            Op.SCHEDULER_CALL ->
                when (instr.operand) {
                    1 -> 0 to 1 // currentTask
                    5 -> 2 to 1 // trySend(channel, value)
                    else -> 1 to 1
                }
        }

    private fun fallsThrough(instr: Instr): Boolean = instr.op !in setOf(Op.JUMP, Op.RETURN, Op.THROW, Op.TAIL_CALL)

    private fun successors(
        function: CompiledFunction,
        index: Int,
        instr: Instr,
    ): List<Int> {
        val next = index + 1
        val result = mutableListOf<Int>()
        when (instr.op) {
            Op.JUMP -> if (instr.operand in function.code.indices) result += instr.operand
            Op.JUMP_IF_FALSE, Op.JUMP_IF_TRUE -> {
                if (instr.operand in function.code.indices) result += instr.operand
                if (next in function.code.indices) result += next
            }
            Op.SETUP_HANDLER -> {
                if (instr.operand in function.code.indices) result += instr.operand
                if (next in function.code.indices) result += next
            }
            Op.RETURN, Op.THROW, Op.TAIL_CALL -> Unit
            else -> if (next in function.code.indices) result += next
        }
        return result
    }
}
