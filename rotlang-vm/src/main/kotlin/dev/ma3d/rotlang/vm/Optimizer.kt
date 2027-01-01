package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import kotlin.math.pow

/** Statistics of one optimizer run, for reporting and tests. */
public data class OptimizerStats(
    public val constantsFolded: Int = 0,
    public val branchesRemoved: Int = 0,
    public val statementsRemoved: Int = 0,
    public val instructionsRemoved: Int = 0,
) {
    public operator fun plus(other: OptimizerStats): OptimizerStats =
        OptimizerStats(
            constantsFolded + other.constantsFolded,
            branchesRemoved + other.branchesRemoved,
            statementsRemoved + other.statementsRemoved,
            instructionsRemoved + other.instructionsRemoved,
        )
}

/**
 * Semantics-preserving optimizer, in two layers:
 *
 * 1. AST layer ([optimizeProgram]): constant folding with exactly the VM's
 *    arithmetic semantics (division by zero and overflow are *not* folded, so
 *    the runtime error still happens at the same place), short-circuit
 *    simplification, dead-branch elimination for literal conditions,
 *    unreachable-code truncation, `while false` removal, and removal of
 *    unused local declarations with pure initializers. Top-level declarations
 *    are never removed (they are globals the host can read).
 * 2. Bytecode layer ([optimizeModule]): peephole passes — jump threading,
 *    jump-to-next removal, `CONSTANT; POP` and `DUP; POP` removal,
 *    `LOAD_LOCAL x; STORE_LOCAL x` removal, and `NOT; JUMP_IF_FALSE/TRUE`
 *    inversion — with full jump/handler target remapping.
 *
 * The property tests execute generated programs with and without optimization
 * and require identical results and output.
 */
public object RotlangOptimizer {
    public fun optimizeProgram(program: Program): Pair<Program, OptimizerStats> {
        val optimizer = AstOptimizer()
        val optimized =
            Program(
                functions =
                    program.functions.map { function ->
                        function.copy(body = optimizer.optimizeBlock(function.body, topLevel = false))
                    },
                body = optimizer.optimizeBlock(program.body, topLevel = true),
                imports = program.imports,
                types = program.types,
            )
        return optimized to optimizer.stats
    }

    public fun optimizeModule(module: CompiledModule): Pair<CompiledModule, OptimizerStats> {
        var stats = OptimizerStats()

        fun optimizeFunction(function: CompiledFunction): CompiledFunction {
            val (code, removed) = peephole(function.code)
            stats += OptimizerStats(instructionsRemoved = removed)
            return function.copy(code = code)
        }
        val optimized =
            CompiledModule(
                initializer = optimizeFunction(module.initializer),
                functions = module.functions.map { optimizeFunction(it) },
                globals = module.globals,
            )
        return optimized to stats
    }

    private class AstOptimizer {
        var stats: OptimizerStats = OptimizerStats()
            private set

        fun optimizeBlock(
            statements: List<Stmt>,
            topLevel: Boolean,
        ): List<Stmt> {
            val transformed = statements.map { optimizeStatement(it) }
            val result = mutableListOf<Stmt>()
            var exited = false
            for (statement in transformed) {
                if (exited) {
                    stats += OptimizerStats(statementsRemoved = 1)
                    continue
                }
                // Splice blocks produced by dead-branch elimination.
                if (statement is Stmt.Block && statement.body.all { it !is Stmt.Declare }) {
                    result += statement.body
                    continue
                }
                if (statement is Stmt.While &&
                    (statement.condition as? Expr.Literal)?.value == RotValue.BoolValue(false)
                ) {
                    stats += OptimizerStats(branchesRemoved = 1, statementsRemoved = 1)
                    continue
                }
                if (statement is Stmt.Expression && isPure(statement.expr)) {
                    stats += OptimizerStats(statementsRemoved = 1)
                    continue
                }
                result += statement
                if (statement is Stmt.Return ||
                    statement is Stmt.Break ||
                    statement is Stmt.Continue ||
                    statement is Stmt.Throw
                ) {
                    exited = true
                }
            }
            if (topLevel) return result
            // Remove unused local declarations with pure initializers. A name
            // is used when it occurs anywhere later in the block (nested
            // scopes included; shadowing makes this conservative, not wrong).
            val usedNames = mutableSetOf<String>()
            for (statement in result) {
                collectUsedNames(statement, usedNames)
            }
            return result.filter { statement ->
                val removable =
                    statement is Stmt.Declare &&
                        statement.name !in usedNames &&
                        isPure(statement.initializer)
                if (removable) stats += OptimizerStats(statementsRemoved = 1)
                !removable
            }
        }

        private fun collectUsedNames(
            statement: Stmt,
            into: MutableSet<String>,
        ) {
            val program = Program(emptyList(), listOf(statement))
            for ((name, _) in AstWalk.identifierOccurrences(program)) {
                into += name
            }
        }

        private fun optimizeStatement(statement: Stmt): Stmt {
            val rebuilt: Stmt =
                when (statement) {
                    is Stmt.Declare -> statement.copy(initializer = optimizeExpr(statement.initializer))
                    is Stmt.Assign -> statement.copy(value = optimizeExpr(statement.value))
                    is Stmt.AssignIndex ->
                        statement.copy(
                            index = optimizeExpr(statement.index),
                            value = optimizeExpr(statement.value),
                        )
                    is Stmt.AssignField -> statement.copy(value = optimizeExpr(statement.value))
                    is Stmt.Expression -> statement.copy(expr = optimizeExpr(statement.expr))
                    is Stmt.If -> {
                        val condition = optimizeExpr(statement.condition)
                        val literal = (condition as? Expr.Literal)?.value as? RotValue.BoolValue
                        if (literal != null) {
                            stats += OptimizerStats(branchesRemoved = 1)
                            val taken = if (literal.value) statement.thenBody else statement.elseBody
                            return Stmt.Block(
                                optimizeBlock(taken, topLevel = false),
                                statement.span,
                            )
                        }
                        statement.copy(
                            condition = condition,
                            thenBody = optimizeBlock(statement.thenBody, topLevel = false),
                            elseBody = optimizeBlock(statement.elseBody, topLevel = false),
                        )
                    }
                    is Stmt.While ->
                        statement.copy(
                            condition = optimizeExpr(statement.condition),
                            body = optimizeBlock(statement.body, topLevel = false),
                        )
                    is Stmt.DoWhile ->
                        statement.copy(
                            body = optimizeBlock(statement.body, topLevel = false),
                            condition = optimizeExpr(statement.condition),
                        )
                    is Stmt.For ->
                        statement.copy(
                            iterable = optimizeExpr(statement.iterable),
                            body = optimizeBlock(statement.body, topLevel = false),
                        )
                    is Stmt.Return -> statement.copy(value = statement.value?.let { optimizeExpr(it) })
                    is Stmt.Break, is Stmt.Continue -> statement
                    is Stmt.Block -> statement.copy(body = optimizeBlock(statement.body, topLevel = false))
                    is Stmt.TryCatch ->
                        statement.copy(
                            body = optimizeBlock(statement.body, topLevel = false),
                            catchBody = optimizeBlock(statement.catchBody, topLevel = false),
                        )
                    is Stmt.Throw -> statement.copy(value = optimizeExpr(statement.value))
                    is Stmt.Yield -> statement.copy(value = optimizeExpr(statement.value))
                    is Stmt.Match ->
                        statement.copy(
                            subject = optimizeExpr(statement.subject),
                            branches =
                                statement.branches.map { branch ->
                                    branch.copy(
                                        guard = branch.guard?.let { optimizeExpr(it) },
                                        body = optimizeBlock(branch.body, topLevel = false),
                                        value = branch.value?.let { optimizeExpr(it) },
                                    )
                                },
                        )
                }
            return rebuilt
        }

        private fun optimizeExpr(expr: Expr): Expr {
            val rebuilt: Expr =
                when (expr) {
                    is Expr.Literal, is Expr.Variable -> expr
                    is Expr.ListLiteral -> expr.copy(elements = expr.elements.map { optimizeExpr(it) })
                    is Expr.Spread -> expr.copy(expr = optimizeExpr(expr.expr))
                    is Expr.MapLiteral -> optimizeMapLiteral(expr)
                    is Expr.Range ->
                        expr.copy(
                            start = optimizeExpr(expr.start),
                            end = optimizeExpr(expr.end),
                        )
                    is Expr.Unary -> expr.copy(operand = optimizeExpr(expr.operand))
                    is Expr.Binary ->
                        expr.copy(
                            left = optimizeExpr(expr.left),
                            right = optimizeExpr(expr.right),
                        )
                    is Expr.Call -> expr.copy(arguments = expr.arguments.map { optimizeExpr(it) })
                    is Expr.CallValue ->
                        expr.copy(
                            callee = optimizeExpr(expr.callee),
                            arguments = expr.arguments.map { optimizeExpr(it) },
                        )
                    is Expr.Index ->
                        expr.copy(
                            target = optimizeExpr(expr.target),
                            index = optimizeExpr(expr.index),
                        )
                    is Expr.SafeIndex ->
                        expr.copy(
                            target = optimizeExpr(expr.target),
                            index = optimizeExpr(expr.index),
                        )
                    is Expr.Field -> expr.copy(target = optimizeExpr(expr.target))
                    is Expr.SafeField -> expr.copy(target = optimizeExpr(expr.target))
                    is Expr.Ternary -> {
                        val condition = optimizeExpr(expr.condition)
                        val literal = (condition as? Expr.Literal)?.value as? RotValue.BoolValue
                        if (literal != null) {
                            stats += OptimizerStats(branchesRemoved = 1)
                            return optimizeExpr(if (literal.value) expr.thenExpr else expr.elseExpr)
                        }
                        expr.copy(
                            condition = condition,
                            thenExpr = optimizeExpr(expr.thenExpr),
                            elseExpr = optimizeExpr(expr.elseExpr),
                        )
                    }
                    is Expr.Elvis -> {
                        val left = optimizeExpr(expr.left)
                        if (left is Expr.Literal) {
                            stats += OptimizerStats(branchesRemoved = 1)
                            return if (left.value == RotValue.NullValue) {
                                optimizeExpr(expr.right)
                            } else {
                                left
                            }
                        }
                        expr.copy(left = left, right = optimizeExpr(expr.right))
                    }
                    is Expr.IsType -> expr.copy(target = optimizeExpr(expr.target))
                    is Expr.Lambda -> expr.copy(body = optimizeBlock(expr.body, topLevel = false))
                    is Expr.Match -> optimizeMatch(expr)
                }
            return fold(rebuilt)
        }

        private fun optimizeMapLiteral(expr: Expr.MapLiteral): Expr =
            expr.copy(
                entries =
                    expr.entries.map { entry ->
                        entry.copy(
                            keyExpr = entry.keyExpr?.let { optimizeExpr(it) },
                            value = optimizeExpr(entry.value),
                        )
                    },
            )

        private fun optimizeMatch(expr: Expr.Match): Expr =
            expr.copy(
                subject = optimizeExpr(expr.subject),
                branches =
                    expr.branches.map { branch ->
                        branch.copy(
                            guard = branch.guard?.let { optimizeExpr(it) },
                            body = optimizeBlock(branch.body, topLevel = false),
                            value = branch.value?.let { optimizeExpr(it) },
                        )
                    },
            )

        /** True when evaluating [expr] cannot throw or cause side effects. */
        private fun isPure(expr: Expr): Boolean =
            when (expr) {
                is Expr.Literal, is Expr.Variable, is Expr.Lambda -> true
                is Expr.ListLiteral -> expr.elements.all { isPure(it) }
                is Expr.MapLiteral ->
                    expr.entries.all {
                        (it.keyExpr == null || isPure(it.keyExpr)) && isPure(it.value)
                    }
                is Expr.Spread -> isPure(expr.expr)
                else -> false
            }

        private fun fold(expr: Expr): Expr {
            val folded: RotValue? =
                when (expr) {
                    is Expr.Unary -> {
                        val operand = (expr.operand as? Expr.Literal)?.value
                        if (operand == null) null else foldUnary(expr.op, operand)
                    }
                    is Expr.Binary -> foldBinary(expr)
                    is Expr.Range -> {
                        val start = (expr.start as? Expr.Literal)?.value as? RotValue.IntValue
                        val end = (expr.end as? Expr.Literal)?.value as? RotValue.IntValue
                        if (start == null || end == null) {
                            null
                        } else {
                            val size =
                                when {
                                    expr.inclusive && end.value >= start.value ->
                                        end.value - start.value + 1
                                    !expr.inclusive && end.value > start.value ->
                                        end.value - start.value
                                    else -> 0
                                }
                            // Only fold small ranges; large ones keep the runtime
                            // limit check exactly as written.
                            if (size in 0..1024) {
                                RotValue.ListValue(
                                    (0 until size).map { RotValue.IntValue(start.value + it) },
                                )
                            } else {
                                null
                            }
                        }
                    }
                    is Expr.ListLiteral -> {
                        if (expr.elements.all { it is Expr.Literal }) {
                            RotValue.ListValue(expr.elements.map { (it as Expr.Literal).value })
                        } else {
                            null
                        }
                    }
                    is Expr.MapLiteral -> {
                        val entries = LinkedHashMap<String, RotValue>()
                        var ok = true
                        for (entry in expr.entries) {
                            val value = (entry.value as? Expr.Literal)?.value
                            if (entry.key == null || value == null) {
                                ok = false
                                break
                            }
                            entries[entry.key] = value
                        }
                        if (ok) RotValue.MapValue(entries) else null
                    }
                    is Expr.Index -> {
                        val target = (expr.target as? Expr.Literal)?.value
                        val index = (expr.index as? Expr.Literal)?.value
                        when {
                            target is RotValue.ListValue && index is RotValue.IntValue ->
                                target.values.getOrNull(index.value.toInt())
                            target is RotValue.StringValue && index is RotValue.IntValue ->
                                target.value
                                    .getOrNull(index.value.toInt())
                                    ?.let { RotValue.StringValue(it.toString()) }
                            target is RotValue.MapValue && index is RotValue.StringValue ->
                                target.entries[index.value] ?: RotValue.NullValue
                            else -> null
                        }
                    }
                    is Expr.Field -> {
                        val target = (expr.target as? Expr.Literal)?.value
                        when {
                            expr.name == "length" || expr.name == "size" ->
                                when (target) {
                                    is RotValue.StringValue -> RotValue.IntValue(target.value.length.toLong())
                                    is RotValue.ListValue -> RotValue.IntValue(target.values.size.toLong())
                                    is RotValue.MapValue -> RotValue.IntValue(target.entries.size.toLong())
                                    else -> null
                                }
                            expr.name == "isEmpty" ->
                                when (target) {
                                    is RotValue.StringValue -> RotValue.BoolValue(target.value.isEmpty())
                                    is RotValue.ListValue -> RotValue.BoolValue(target.values.isEmpty())
                                    is RotValue.MapValue -> RotValue.BoolValue(target.entries.isEmpty())
                                    else -> null
                                }
                            target is RotValue.MapValue -> target.entries[expr.name] ?: RotValue.NullValue
                            else -> null
                        }
                    }
                    else -> null
                }
            if (folded == null) return expr
            // Never fold a literal into itself (avoids counting noise).
            if (expr is Expr.Literal) return expr
            stats += OptimizerStats(constantsFolded = 1)
            return Expr.Literal(folded, expr.span)
        }

        private fun foldUnary(
            op: UnaryOp,
            operand: RotValue,
        ): RotValue? =
            when (op) {
                UnaryOp.NEG ->
                    when (operand) {
                        is RotValue.IntValue ->
                            if (operand.value == Long.MIN_VALUE) null else RotValue.IntValue(-operand.value)
                        is RotValue.FloatValue -> RotValue.FloatValue(-operand.value)
                        else -> null
                    }
                UnaryOp.NOT -> (operand as? RotValue.BoolValue)?.let { RotValue.BoolValue(!it.value) }
                UnaryOp.BIT_NOT -> (operand as? RotValue.IntValue)?.let { RotValue.IntValue(it.value.inv()) }
            }

        private fun foldBinary(expr: Expr.Binary): RotValue? {
            val left = (expr.left as? Expr.Literal)?.value
            val right = (expr.right as? Expr.Literal)?.value
            // Short-circuit simplifications that do not need both sides.
            when (expr.op) {
                BinaryOp.AND -> {
                    if (left == RotValue.BoolValue(false)) return RotValue.BoolValue(false)
                }
                BinaryOp.OR -> {
                    if (left == RotValue.BoolValue(true)) return RotValue.BoolValue(true)
                }
                else -> Unit
            }
            if (left == null || right == null) return null
            return when (expr.op) {
                BinaryOp.AND -> {
                    val a = left as? RotValue.BoolValue ?: return null
                    val b = right as? RotValue.BoolValue ?: return null
                    RotValue.BoolValue(a.value && b.value)
                }
                BinaryOp.OR -> {
                    val a = left as? RotValue.BoolValue ?: return null
                    val b = right as? RotValue.BoolValue ?: return null
                    RotValue.BoolValue(a.value || b.value)
                }
                BinaryOp.EQ -> RotValue.BoolValue(RotValues.deepEquals(left, right))
                BinaryOp.NE -> RotValue.BoolValue(!RotValues.deepEquals(left, right))
                BinaryOp.LT, BinaryOp.LE, BinaryOp.GT, BinaryOp.GE -> {
                    val ordering =
                        when {
                            isNumber(left) && isNumber(right) ->
                                asDouble(left).compareTo(asDouble(right))
                            left is RotValue.StringValue && right is RotValue.StringValue ->
                                left.value.compareTo(right.value)
                            else -> return null
                        }
                    RotValue.BoolValue(
                        when (expr.op) {
                            BinaryOp.LT -> ordering < 0
                            BinaryOp.LE -> ordering <= 0
                            BinaryOp.GT -> ordering > 0
                            else -> ordering >= 0
                        },
                    )
                }
                BinaryOp.IN ->
                    when (right) {
                        is RotValue.ListValue ->
                            RotValue.BoolValue(right.values.any { RotValues.deepEquals(it, left) })
                        is RotValue.MapValue -> {
                            val key = left as? RotValue.StringValue ?: return null
                            RotValue.BoolValue(key.value in right.entries)
                        }
                        is RotValue.StringValue -> {
                            val needle = left as? RotValue.StringValue ?: return null
                            RotValue.BoolValue(needle.value in right.value)
                        }
                        else -> null
                    }
                BinaryOp.BIT_AND, BinaryOp.BIT_OR, BinaryOp.BIT_XOR,
                BinaryOp.SHL, BinaryOp.SHR,
                -> {
                    val a = (left as? RotValue.IntValue)?.value ?: return null
                    val b = (right as? RotValue.IntValue)?.value ?: return null
                    RotValue.IntValue(
                        when (expr.op) {
                            BinaryOp.BIT_AND -> a and b
                            BinaryOp.BIT_OR -> a or b
                            BinaryOp.BIT_XOR -> a xor b
                            BinaryOp.SHL -> a shl (b.toInt() and 63)
                            else -> a shr (b.toInt() and 63)
                        },
                    )
                }
                else -> foldArithmetic(expr.op, left, right)
            }
        }

        private fun isNumber(value: RotValue): Boolean = value is RotValue.IntValue || value is RotValue.FloatValue

        private fun asDouble(value: RotValue): Double =
            when (value) {
                is RotValue.IntValue -> value.value.toDouble()
                is RotValue.FloatValue -> value.value
                else -> Double.NaN
            }

        private fun foldArithmetic(
            op: BinaryOp,
            left: RotValue,
            right: RotValue,
        ): RotValue? {
            if (op == BinaryOp.ADD) {
                when {
                    left is RotValue.StringValue || right is RotValue.StringValue ->
                        return RotValue.StringValue(
                            RotValues.render(left) + RotValues.render(right),
                        )
                    left is RotValue.ListValue && right is RotValue.ListValue ->
                        return RotValue.ListValue(left.values + right.values)
                    left is RotValue.MapValue && right is RotValue.MapValue ->
                        return RotValue.MapValue(left.entries + right.entries)
                }
            }
            if (left is RotValue.IntValue && right is RotValue.IntValue) {
                val a = left.value
                val b = right.value
                return try {
                    RotValue.IntValue(
                        when (op) {
                            BinaryOp.ADD -> Math.addExact(a, b)
                            BinaryOp.SUB -> Math.subtractExact(a, b)
                            BinaryOp.MUL -> Math.multiplyExact(a, b)
                            BinaryOp.DIV -> {
                                if (b == 0L || (a == Long.MIN_VALUE && b == -1L)) return null
                                a / b
                            }
                            BinaryOp.MOD -> {
                                if (b == 0L) return null
                                a % b
                            }
                            BinaryOp.POW -> {
                                if (b < 0) return null
                                var result = 1L
                                var factor = a
                                var remaining = b
                                while (remaining > 0) {
                                    if (remaining and 1L == 1L) {
                                        result = Math.multiplyExact(result, factor)
                                    }
                                    remaining = remaining shr 1
                                    if (remaining > 0) {
                                        factor = Math.multiplyExact(factor, factor)
                                    }
                                }
                                result
                            }
                            else -> return null
                        },
                    )
                } catch (overflow: ArithmeticException) {
                    null
                }
            }
            if (!isNumber(left) || !isNumber(right)) return null
            val a = asDouble(left)
            val b = asDouble(right)
            if ((op == BinaryOp.DIV || op == BinaryOp.MOD) && b == 0.0) return null
            return RotValue.FloatValue(
                when (op) {
                    BinaryOp.ADD -> a + b
                    BinaryOp.SUB -> a - b
                    BinaryOp.MUL -> a * b
                    BinaryOp.DIV -> a / b
                    BinaryOp.MOD -> a % b
                    BinaryOp.POW -> a.pow(b)
                    else -> return null
                },
            )
        }
    }

    // -- bytecode peephole ------------------------------------------------------

    private val jumpOps: Set<Op> =
        setOf(
            Op.JUMP,
            Op.JUMP_IF_FALSE,
            Op.JUMP_IF_TRUE,
            Op.SETUP_HANDLER,
        )

    private fun peephole(original: List<Instr>): Pair<List<Instr>, Int> {
        var code = original
        var totalRemoved = 0
        // Iterate to a fixpoint; each pass removes at least one instruction.
        while (true) {
            val (next, removed) = peepholePass(code)
            totalRemoved += removed
            if (next == code) break
            code = next
        }
        return code to totalRemoved
    }

    private fun peepholePass(code: List<Instr>): Pair<List<Instr>, Int> {
        val removed = BooleanArray(code.size)
        val replacements = HashMap<Int, Instr>()
        var i = 0
        while (i < code.size) {
            val instr = code[i]
            val next = code.getOrNull(i + 1)
            when {
                // Jump to the immediately following instruction.
                instr.op == Op.JUMP && instr.operand == i + 1 -> {
                    removed[i] = true
                    i++
                }
                // CONSTANT; POP and DUP; POP cancel out.
                next != null &&
                    next.op == Op.POP &&
                    (instr.op == Op.CONSTANT || instr.op == Op.DUP) -> {
                    removed[i] = true
                    removed[i + 1] = true
                    i += 2
                }
                // LOAD_LOCAL x; STORE_LOCAL x is a no-op (already converted).
                next != null &&
                    instr.op == Op.LOAD_LOCAL &&
                    next.op == Op.STORE_LOCAL &&
                    instr.operand == next.operand -> {
                    removed[i] = true
                    removed[i + 1] = true
                    i += 2
                }
                // NOT; JUMP_IF_FALSE -> JUMP_IF_TRUE (both type-check Bool).
                next != null && instr.op == Op.NOT && next.op == Op.JUMP_IF_FALSE -> {
                    replacements[i] = Instr(Op.JUMP_IF_TRUE, next.operand, 0, instr.span)
                    removed[i + 1] = true
                    i += 2
                }
                next != null && instr.op == Op.NOT && next.op == Op.JUMP_IF_TRUE -> {
                    replacements[i] = Instr(Op.JUMP_IF_FALSE, next.operand, 0, instr.span)
                    removed[i + 1] = true
                    i += 2
                }
                else -> i++
            }
        }
        val removedCount = removed.count { it }
        if (removedCount == 0 && replacements.isEmpty()) {
            // Still try jump threading as its own pass.
            val threaded = threadJumps(code)
            return threaded to 0
        }
        return compactPeephole(code, removed, replacements, removedCount)
    }

    /** Compacts [code] after a peephole pass, remapping jump targets. */
    private fun compactPeephole(
        code: List<Instr>,
        removed: BooleanArray,
        replacements: Map<Int, Instr>,
        removedCount: Int,
    ): Pair<List<Instr>, Int> {
        // Remap indices: newIndex[old] = position in the compacted code.
        // A jump to a removed instruction lands on the next surviving one.
        val newIndex = IntArray(code.size + 1)
        var position = 0
        for (index in code.indices) {
            newIndex[index] = position
            if (!removed[index]) position++
        }
        newIndex[code.size] = position
        val result = mutableListOf<Instr>()
        for (index in code.indices) {
            if (removed[index]) continue
            var instr = replacements[index] ?: code[index]
            if (instr.op in jumpOps) {
                val target = instr.operand.coerceIn(0, code.size)
                instr = instr.copy(operand = newIndex[target])
            }
            result += instr
        }
        return result to removedCount
    }

    /** Rewrites jumps that land on another unconditional jump to its final target. */
    private fun threadJumps(code: List<Instr>): List<Instr> {
        fun finalTarget(start: Int): Int {
            var target = start
            val seen = mutableSetOf<Int>()
            while (target in code.indices && code[target].op == Op.JUMP && target !in seen) {
                seen += target
                target = code[target].operand
            }
            return target
        }
        return code.map { instr ->
            if (instr.op in jumpOps) {
                val target = finalTarget(instr.operand)
                if (target != instr.operand) instr.copy(operand = target) else instr
            } else {
                instr
            }
        }
    }
}
