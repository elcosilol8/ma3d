package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.vm.BinaryOp
import dev.ma3d.rotlang.vm.Expr
import dev.ma3d.rotlang.vm.FunctionDecl
import dev.ma3d.rotlang.vm.Parameter
import dev.ma3d.rotlang.vm.Pattern
import dev.ma3d.rotlang.vm.SourceSpan
import dev.ma3d.rotlang.vm.Stmt
import dev.ma3d.rotlang.vm.SuspendIntrinsics

/**
 * Lowering of suspend functions/lambdas to explicit state machines for
 * the AOT backend, mirroring how the VM suspends a bytecode execution
 * and resumes it later with a value or a thrown failure.
 *
 * The body is flattened into basic blocks. Every local (parameter,
 * declaration, loop variable, catch variable, match binding and the
 * temporaries introduced below) gets a numbered slot in the runtime
 * frame, so a suspension point never has to preserve a Rust stack.
 * Suspension points are extracted from expressions in evaluation order
 * (an ANF-style pass): `val total = await(a) + compute(await(b))`
 * becomes two suspension blocks feeding temporaries, then the plain
 * arithmetic. Control flow (`if`, loops, `for`, `match`, `try`/`catch`,
 * `break`/`continue`/`return`) becomes block terminators; `try` pushes
 * a handler record the scheduler routes thrown values to, exactly like
 * the VM handler stack.
 *
 * Short-circuit and branching expressions (`&&`/`||`, ternary, Elvis,
 * `match` expressions) lower to blocks assigning a result slot when a
 * branch may suspend, preserving evaluation order exactly.
 */
internal sealed interface SuspendTerminator {
    /** Jump to [pc]; [truncateHandlers] restores the handler stack depth. */
    public data class Goto(
        public val pc: Int,
        public val truncateHandlers: Int? = null,
    ) : SuspendTerminator

    /** Branch on a plain Bool expression. */
    public data class Branch(
        public val condition: Expr,
        public val thenPc: Int,
        public val elsePc: Int,
        public val bindings: Map<String, Int>,
    ) : SuspendTerminator

    /** Branch on a match pattern test against the subject slot. */
    public data class PatternBranch(
        public val pattern: Pattern,
        public val subjectSlot: Int,
        public val thenPc: Int,
        public val elsePc: Int,
    ) : SuspendTerminator

    /** Return from the suspend function with a plain value. */
    public data class Return(
        public val value: Expr?,
        public val bindings: Map<String, Int>,
    ) : SuspendTerminator

    /** Fall off the end of the body: return Unit. */
    public data object Done : SuspendTerminator

    /**
     * Suspend on a scheduler request (delay/await/channel/...). The
     * delivered value lands in [resultSlot] at [resumePc]; a delivered
     * failure throws there into the handler routing.
     */
    public data class Suspend(
        public val kind: String,
        public val arguments: List<Expr>,
        public val resumePc: Int,
        public val resultSlot: Int,
        public val bindings: Map<String, Int>,
        public val span: SourceSpan,
    ) : SuspendTerminator

    /** Nested call to a declared suspend function. */
    public data class CallDirect(
        public val call: Expr.Call,
        public val resumePc: Int,
        public val resultSlot: Int,
        public val bindings: Map<String, Int>,
    ) : SuspendTerminator

    /**
     * Call through a function value that may be suspend. Plain closures
     * run immediately; suspend closures push a nested frame.
     */
    public data class CallValue(
        public val callee: Expr,
        public val arguments: List<Expr>,
        public val argumentNames: List<String?>,
        public val resumePc: Int,
        public val resultSlot: Int,
        public val bindings: Map<String, Int>,
        public val span: SourceSpan,
    ) : SuspendTerminator
}

/** One statement inside a state-machine block, with its visible slots. */
internal sealed interface FrameStatement {
    /** Plain AST statement; [slot] is set for declarations. */
    public data class Ast(
        public val statement: Stmt,
        public val bindings: Map<String, Int>,
        public val slot: Int? = null,
    ) : FrameStatement

    /** Binds the resume value of the previous suspension into [slot]. */
    public data class BindResume(
        public val slot: Int,
    ) : FrameStatement

    /** Binds the caught thrown value into [slot] (catch block entry). */
    public data class BindCaught(
        public val slot: Int,
    ) : FrameStatement

    /** Pushes a try handler routing thrown values to [catchPc]. */
    public data class PushHandler(
        public var catchPc: Int,
    ) : FrameStatement

    /** Pops the innermost try handler (normal try exit). */
    public data object PopHandler : FrameStatement
}

/** One basic block of a suspend state machine. */
internal class SuspendBlock {
    public val statements: MutableList<FrameStatement> = mutableListOf()
    public var terminator: SuspendTerminator? = null
}

/** Flattened suspend body: blocks plus frame slot allocation. */
internal class SuspendProgram(
    public val blocks: List<SuspendBlock>,
    public val slotCount: Int,
    public val parameterSlots: List<Int>,
)

/**
 * Flattens one suspend body. [suspendFunctions] are the declared suspend
 * function names, [shadowedIntrinsics] the intrinsic names a user/host/
 * builtin definition shadows, [plainCallables] names that resolve to a
 * plain callable (user/host/builtin) so calls to them are not treated
 * as potential suspend closure calls.
 */
internal class SuspendFlattener(
    private val suspendFunctions: Set<String>,
    private val shadowedIntrinsics: Set<String>,
    private val plainCallables: Set<String>,
    private val diagnostics: MutableList<AotDiagnostic>,
) {
    private val blocks: MutableList<SuspendBlock> = mutableListOf()
    private var current: Int = 0
    private var nextSlot: Int = 0
    private var tempCounter: Int = 0
    private val scopes: MutableList<MutableMap<String, Int>> = mutableListOf(mutableMapOf())
    private var handlerDepth: Int = 0

    private class LoopContext(
        val breakPc: Int,
        val continuePc: Int,
        val handlerDepth: Int,
    )

    private val loops: MutableList<LoopContext> = mutableListOf()

    init {
        blocks += SuspendBlock()
    }

    /** Flattens [body] with [parameters] pre-bound to the first slots. */
    public fun flatten(
        parameters: List<Parameter>,
        body: List<Stmt>,
    ): SuspendProgram {
        val parameterSlots =
            parameters.map { parameter ->
                val slot = allocate()
                scopes.last()[parameter.name] = slot
                slot
            }
        compileStatements(body)
        seal(SuspendTerminator.Done)
        return SuspendProgram(blocks.toList(), nextSlot, parameterSlots)
    }

    private fun allocate(): Int = nextSlot++

    private fun bindings(): Map<String, Int> {
        val visible = linkedMapOf<String, Int>()
        for (scope in scopes) {
            visible.putAll(scope)
        }
        return visible
    }

    private fun newBlock(): Int {
        blocks += SuspendBlock()
        return blocks.size - 1
    }

    private fun seal(terminator: SuspendTerminator) {
        val block = blocks[current]
        if (block.terminator == null) {
            block.terminator = terminator
        }
    }

    private fun startBlock(pc: Int) {
        current = pc
    }

    private fun append(statement: FrameStatement) {
        blocks[current].statements += statement
    }

    private fun compileStatements(statements: List<Stmt>) {
        for (statement in statements) {
            compileStatement(statement)
        }
    }

    private fun scoped(body: () -> Unit) {
        scopes += mutableMapOf()
        body()
        scopes.removeAt(scopes.size - 1)
    }

    // -- suspension extraction (ANF) -------------------------------------

    private fun isIntrinsicCall(
        expr: Expr,
        suspendOnly: Boolean,
    ): Boolean {
        if (expr !is Expr.Call) return false
        if (expr.name in shadowedIntrinsics) return false
        val intrinsic = SuspendIntrinsics.named(expr.name) ?: return false
        return intrinsic.suspendOnly == suspendOnly
    }

    /** True when evaluating [expr] may suspend at this level. */
    @Suppress("CyclomaticComplexMethod") // exhaustive expression dispatch
    public fun maySuspend(expr: Expr): Boolean =
        when (expr) {
            is Expr.Call ->
                expr.name in suspendFunctions ||
                    isIntrinsicCall(expr, suspendOnly = true) ||
                    (
                        expr.name !in plainCallables &&
                            expr.name !in shadowedIntrinsics &&
                            !SuspendIntrinsics.isIntrinsic(expr.name)
                    ) ||
                    expr.arguments.any { maySuspend(it) }
            is Expr.CallValue ->
                true
            is Expr.Lambda -> false
            is Expr.ListLiteral -> expr.elements.any { maySuspend(it) }
            is Expr.Spread -> maySuspend(expr.expr)
            is Expr.MapLiteral ->
                expr.entries.any { entry ->
                    (entry.keyExpr?.let { maySuspend(it) } ?: false) || maySuspend(entry.value)
                }
            is Expr.Range -> maySuspend(expr.start) || maySuspend(expr.end)
            is Expr.Unary -> maySuspend(expr.operand)
            is Expr.Binary -> maySuspend(expr.left) || maySuspend(expr.right)
            is Expr.Index -> maySuspend(expr.target) || maySuspend(expr.index)
            is Expr.SafeIndex -> maySuspend(expr.target) || maySuspend(expr.index)
            is Expr.Field -> maySuspend(expr.target)
            is Expr.SafeField -> maySuspend(expr.target)
            is Expr.Ternary ->
                maySuspend(expr.condition) || maySuspend(expr.thenExpr) || maySuspend(expr.elseExpr)
            is Expr.Elvis -> maySuspend(expr.left) || maySuspend(expr.right)
            is Expr.IsType -> maySuspend(expr.target)
            is Expr.Match ->
                maySuspend(expr.subject) ||
                    expr.branches.any { branch ->
                        (branch.guard?.let { maySuspend(it) } ?: false) ||
                            (branch.value?.let { maySuspend(it) } ?: false) ||
                            branch.body.any { statementMaySuspend(it) }
                    }
            is Expr.Literal, is Expr.Variable -> false
        }

    @Suppress("CyclomaticComplexMethod") // exhaustive statement dispatch
    private fun statementMaySuspend(statement: Stmt): Boolean =
        when (statement) {
            is Stmt.Declare -> maySuspend(statement.initializer)
            is Stmt.Assign -> maySuspend(statement.value)
            is Stmt.AssignIndex -> maySuspend(statement.index) || maySuspend(statement.value)
            is Stmt.AssignField -> maySuspend(statement.value)
            is Stmt.Expression -> maySuspend(statement.expr)
            is Stmt.If ->
                maySuspend(statement.condition) ||
                    statement.thenBody.any { statementMaySuspend(it) } ||
                    statement.elseBody.any { statementMaySuspend(it) }
            is Stmt.While ->
                maySuspend(statement.condition) || statement.body.any { statementMaySuspend(it) }
            is Stmt.DoWhile ->
                statement.body.any { statementMaySuspend(it) } || maySuspend(statement.condition)
            is Stmt.For ->
                maySuspend(statement.iterable) || statement.body.any { statementMaySuspend(it) }
            is Stmt.Return -> statement.value?.let { maySuspend(it) } ?: false
            is Stmt.Block -> statement.body.any { statementMaySuspend(it) }
            is Stmt.TryCatch ->
                statement.body.any { statementMaySuspend(it) } ||
                    statement.catchBody.any { statementMaySuspend(it) }
            is Stmt.Throw -> maySuspend(statement.value)
            is Stmt.Yield -> maySuspend(statement.value)
            is Stmt.Match ->
                maySuspend(statement.subject) ||
                    statement.branches.any { branch ->
                        (branch.guard?.let { maySuspend(it) } ?: false) ||
                            branch.body.any { statementMaySuspend(it) }
                    }
            is Stmt.Break, is Stmt.Continue -> false
        }

    /**
     * Extracts suspension points from [expr] into preceding blocks, in
     * evaluation order, returning the plain expression that remains.
     * Each extracted call lands in a fresh temporary slot.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod") // exhaustive ANF extraction dispatch
    private fun extract(expr: Expr): Expr {
        if (!maySuspend(expr)) return expr
        return when (expr) {
            is Expr.Call -> extractCall(expr)
            is Expr.CallValue -> {
                val callee = extract(expr.callee)
                val arguments = expr.arguments.map { extract(it) }
                val slot = allocate()
                val resumePc = newBlock()
                seal(
                    SuspendTerminator.CallValue(
                        callee,
                        arguments,
                        expr.argumentNames,
                        resumePc,
                        slot,
                        bindings(),
                        expr.span,
                    ),
                )
                startBlock(resumePc)
                append(FrameStatement.BindResume(slot))
                tempVariable(slot, expr.span)
            }
            is Expr.ListLiteral ->
                Expr.ListLiteral(expr.elements.map { extract(it) }, expr.span)
            is Expr.Spread -> Expr.Spread(extract(expr.expr), expr.span)
            is Expr.MapLiteral ->
                Expr.MapLiteral(
                    expr.entries.map { entry ->
                        Expr.MapEntry(
                            entry.key,
                            entry.keyExpr?.let { extract(it) },
                            extract(entry.value),
                            entry.span,
                        )
                    },
                    expr.span,
                )
            is Expr.Range ->
                Expr.Range(extract(expr.start), extract(expr.end), expr.inclusive, expr.span)
            is Expr.Unary -> Expr.Unary(expr.op, extract(expr.operand), expr.span)
            is Expr.Binary -> {
                if ((expr.op == BinaryOp.AND || expr.op == BinaryOp.OR) &&
                    maySuspend(expr.right)
                ) {
                    // Short-circuit with a suspending right side lowers to
                    // blocks assigning a result slot, preserving order.
                    val left = extract(expr.left)
                    val (resultName, resultSlot) = newTemp(expr.span)
                    val rightPc = newBlock()
                    val shortPc = newBlock()
                    val joinPc = newBlock()
                    val isAnd = expr.op == BinaryOp.AND
                    seal(
                        SuspendTerminator.Branch(
                            left,
                            if (isAnd) rightPc else shortPc,
                            if (isAnd) shortPc else rightPc,
                            bindings(),
                        ),
                    )
                    startBlock(shortPc)
                    appendAssign(resultName, boolLiteral(!isAnd, expr.span))
                    seal(SuspendTerminator.Goto(joinPc))
                    startBlock(rightPc)
                    val right = extract(expr.right)
                    appendAssign(
                        resultName,
                        Expr.Call("\$boolCheck", listOf(right), expr.span),
                    )
                    seal(SuspendTerminator.Goto(joinPc))
                    startBlock(joinPc)
                    Expr.Variable(resultName, expr.span)
                } else if (expr.op == BinaryOp.AND || expr.op == BinaryOp.OR) {
                    Expr.Binary(expr.op, extract(expr.left), expr.right, expr.span)
                } else {
                    Expr.Binary(expr.op, extract(expr.left), extract(expr.right), expr.span)
                }
            }
            is Expr.Index -> Expr.Index(extract(expr.target), extract(expr.index), expr.span)
            is Expr.SafeIndex ->
                Expr.SafeIndex(extract(expr.target), extract(expr.index), expr.span)
            is Expr.Field -> Expr.Field(extract(expr.target), expr.name, expr.span)
            is Expr.SafeField -> Expr.SafeField(extract(expr.target), expr.name, expr.span)
            is Expr.Ternary -> {
                if (maySuspend(expr.thenExpr) || maySuspend(expr.elseExpr)) {
                    val condition = extract(expr.condition)
                    val (resultName, _) = newTemp(expr.span)
                    val thenPc = newBlock()
                    val elsePc = newBlock()
                    val joinPc = newBlock()
                    seal(SuspendTerminator.Branch(condition, thenPc, elsePc, bindings()))
                    startBlock(thenPc)
                    appendAssign(resultName, extract(expr.thenExpr))
                    seal(SuspendTerminator.Goto(joinPc))
                    startBlock(elsePc)
                    appendAssign(resultName, extract(expr.elseExpr))
                    seal(SuspendTerminator.Goto(joinPc))
                    startBlock(joinPc)
                    Expr.Variable(resultName, expr.span)
                } else {
                    Expr.Ternary(extract(expr.condition), expr.thenExpr, expr.elseExpr, expr.span)
                }
            }
            is Expr.Elvis -> {
                if (maySuspend(expr.right)) {
                    val left = extract(expr.left)
                    val (resultName, _) = newTemp(expr.span)
                    appendAssign(resultName, left)
                    val rightPc = newBlock()
                    val joinPc = newBlock()
                    val notNull =
                        Expr.Binary(
                            BinaryOp.NE,
                            Expr.Variable(resultName, expr.span),
                            Expr.Literal(dev.ma3d.rotlang.RotValue.NullValue, expr.span),
                            expr.span,
                        )
                    seal(SuspendTerminator.Branch(notNull, joinPc, rightPc, bindings()))
                    startBlock(rightPc)
                    appendAssign(resultName, extract(expr.right))
                    seal(SuspendTerminator.Goto(joinPc))
                    startBlock(joinPc)
                    Expr.Variable(resultName, expr.span)
                } else {
                    Expr.Elvis(extract(expr.left), expr.right, expr.span)
                }
            }
            is Expr.IsType -> Expr.IsType(extract(expr.target), expr.type, expr.span)
            is Expr.Match -> {
                val branchesSuspend =
                    expr.branches.any { branch ->
                        (branch.guard?.let { maySuspend(it) } ?: false) ||
                            (branch.value?.let { maySuspend(it) } ?: false) ||
                            branch.body.any { statementMaySuspend(it) }
                    }
                if (branchesSuspend) {
                    val subject = extract(expr.subject)
                    val (resultName, _) = newTemp(expr.span)
                    val subjectName = "\$matchSubject${tempCounter++}"
                    val subjectSlot = allocate()
                    append(
                        FrameStatement.Ast(
                            Stmt.Declare(
                                subjectName,
                                mutable = false,
                                typeAnnotation = null,
                                initializer = subject,
                                span = expr.span,
                            ),
                            bindings(),
                            subjectSlot,
                        ),
                    )
                    scopes.last()[subjectName] = subjectSlot
                    val joinPc = newBlock()
                    compileMatchBranches(
                        expr.branches,
                        0,
                        subjectName,
                        subjectSlot,
                        joinPc,
                        expr.span,
                        resultName,
                    )
                    startBlock(joinPc)
                    Expr.Variable(resultName, expr.span)
                } else {
                    Expr.Match(extract(expr.subject), expr.branches, expr.span)
                }
            }
            is Expr.Lambda, is Expr.Literal, is Expr.Variable -> expr
        }
    }

    private fun tempVariable(
        slot: Int,
        span: SourceSpan,
    ): Expr {
        val name = "\$suspendTemp${tempCounter++}"
        scopes.last()[name] = slot
        return Expr.Variable(name, span)
    }

    private fun newTemp(span: SourceSpan): Pair<String, Int> {
        val slot = allocate()
        val name = "\$suspendTemp${tempCounter++}"
        scopes.last()[name] = slot
        append(
            FrameStatement.Ast(
                Stmt.Declare(
                    name,
                    mutable = true,
                    typeAnnotation = null,
                    initializer =
                        Expr.Literal(dev.ma3d.rotlang.RotValue.UnitValue, span),
                    span = span,
                ),
                bindings(),
                slot,
            ),
        )
        return name to slot
    }

    private fun appendAssign(
        name: String,
        value: Expr,
    ) {
        append(
            FrameStatement.Ast(
                Stmt.Assign(name, value, value.span),
                bindings(),
            ),
        )
    }

    private fun boolLiteral(
        value: Boolean,
        span: SourceSpan,
    ): Expr =
        Expr.Literal(
            dev.ma3d.rotlang.RotValue
                .BoolValue(value),
            span,
        )

    private fun extractCall(expr: Expr.Call): Expr {
        val isSuspendFunction = expr.name in suspendFunctions
        val intrinsic =
            if (expr.name !in shadowedIntrinsics) {
                SuspendIntrinsics.named(expr.name)
            } else {
                null
            }
        val isClosureCall =
            !isSuspendFunction &&
                intrinsic == null &&
                expr.name !in plainCallables
        if (!isSuspendFunction && intrinsic?.suspendOnly != true && !isClosureCall) {
            // Plain call: only its arguments may suspend.
            return Expr.Call(
                expr.name,
                expr.arguments.map { extract(it) },
                expr.span,
                expr.argumentNames,
            )
        }
        val arguments = expr.arguments.map { extract(it) }
        val slot = allocate()
        val resumePc = newBlock()
        val terminator: SuspendTerminator =
            when {
                isSuspendFunction ->
                    SuspendTerminator.CallDirect(
                        Expr.Call(expr.name, arguments, expr.span, expr.argumentNames),
                        resumePc,
                        slot,
                        bindings(),
                    )
                intrinsic != null ->
                    SuspendTerminator.Suspend(
                        intrinsic.name,
                        orderedIntrinsicArguments(expr, arguments),
                        resumePc,
                        slot,
                        bindings(),
                        expr.span,
                    )
                else ->
                    SuspendTerminator.CallValue(
                        Expr.Variable(expr.name, expr.span),
                        arguments,
                        expr.argumentNames,
                        resumePc,
                        slot,
                        bindings(),
                        expr.span,
                    )
            }
        seal(terminator)
        startBlock(resumePc)
        append(FrameStatement.BindResume(slot))
        return tempVariable(slot, expr.span)
    }

    /** Intrinsic arguments in parameter order (named calls reorder). */
    private fun orderedIntrinsicArguments(
        expr: Expr.Call,
        arguments: List<Expr>,
    ): List<Expr> {
        if (expr.argumentNames.all { it == null }) return arguments
        val intrinsic = SuspendIntrinsics.named(expr.name) ?: return arguments
        val resolved = arrayOfNulls<Expr>(intrinsic.parameterNames.size)
        var positional = 0
        arguments.forEachIndexed { index, argument ->
            val argName = expr.argumentNames.getOrNull(index)
            if (argName == null) {
                if (positional < resolved.size) resolved[positional++] = argument
            } else {
                val paramIndex = intrinsic.parameterNames.indexOf(argName)
                if (paramIndex >= 0) resolved[paramIndex] = argument
            }
        }
        return resolved.filterNotNull()
    }

    // -- statement flattening ---------------------------------------------

    // Exhaustive AST dispatch: complexity is the node-type count.
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun compileStatement(statement: Stmt) {
        when (statement) {
            is Stmt.Declare -> {
                val initializer = extract(statement.initializer)
                val slot = allocate()
                append(
                    FrameStatement.Ast(
                        statement.copy(initializer = initializer),
                        bindings(),
                        slot,
                    ),
                )
                scopes.last()[statement.name] = slot
            }
            is Stmt.Assign -> {
                val value = extract(statement.value)
                append(FrameStatement.Ast(statement.copy(value = value), bindings()))
            }
            is Stmt.AssignIndex -> {
                val index = extract(statement.index)
                val value = extract(statement.value)
                append(
                    FrameStatement.Ast(
                        statement.copy(index = index, value = value),
                        bindings(),
                    ),
                )
            }
            is Stmt.AssignField -> {
                val value = extract(statement.value)
                append(FrameStatement.Ast(statement.copy(value = value), bindings()))
            }
            is Stmt.Expression -> {
                val expr = extract(statement.expr)
                append(FrameStatement.Ast(Stmt.Expression(expr, statement.span), bindings()))
            }
            is Stmt.Throw -> {
                val value = extract(statement.value)
                append(FrameStatement.Ast(Stmt.Throw(value, statement.span), bindings()))
            }
            is Stmt.Yield -> {
                diagnostics +=
                    AotDiagnostic(
                        "'yield' inside a suspend function is not supported; " +
                            "use a channel with async/launch for streamed values",
                        statement.span,
                    )
                val value = extract(statement.value)
                append(FrameStatement.Ast(Stmt.Expression(value, statement.span), bindings()))
            }
            is Stmt.If -> {
                val condition = extract(statement.condition)
                val thenPc = newBlock()
                val elsePc = newBlock()
                val joinPc = newBlock()
                seal(SuspendTerminator.Branch(condition, thenPc, elsePc, bindings()))
                startBlock(thenPc)
                scoped { compileStatements(statement.thenBody) }
                seal(SuspendTerminator.Goto(joinPc))
                startBlock(elsePc)
                scoped { compileStatements(statement.elseBody) }
                seal(SuspendTerminator.Goto(joinPc))
                startBlock(joinPc)
            }
            is Stmt.While -> {
                val headerPc = newBlock()
                val bodyPc = newBlock()
                val exitPc = newBlock()
                seal(SuspendTerminator.Goto(headerPc))
                startBlock(headerPc)
                val condition = extract(statement.condition)
                seal(SuspendTerminator.Branch(condition, bodyPc, exitPc, bindings()))
                startBlock(bodyPc)
                loops += LoopContext(exitPc, headerPc, handlerDepth)
                scoped { compileStatements(statement.body) }
                loops.removeAt(loops.size - 1)
                seal(SuspendTerminator.Goto(headerPc))
                startBlock(exitPc)
            }
            is Stmt.DoWhile -> {
                val bodyPc = newBlock()
                val conditionPc = newBlock()
                val exitPc = newBlock()
                seal(SuspendTerminator.Goto(bodyPc))
                startBlock(bodyPc)
                loops += LoopContext(exitPc, conditionPc, handlerDepth)
                scoped { compileStatements(statement.body) }
                loops.removeAt(loops.size - 1)
                seal(SuspendTerminator.Goto(conditionPc))
                startBlock(conditionPc)
                val condition = extract(statement.condition)
                seal(SuspendTerminator.Branch(condition, bodyPc, exitPc, bindings()))
                startBlock(exitPc)
            }
            is Stmt.For -> compileFor(statement)
            is Stmt.Return -> {
                val value = statement.value?.let { extract(it) }
                seal(SuspendTerminator.Return(value, bindings()))
                startBlock(newBlock())
            }
            is Stmt.Break -> {
                val loop = loops.lastOrNull()
                if (loop == null) {
                    diagnostics += AotDiagnostic("'break' outside a loop", statement.span)
                    seal(SuspendTerminator.Goto(newBlock()))
                } else {
                    seal(
                        SuspendTerminator.Goto(
                            loop.breakPc,
                            truncateHandlers =
                                if (handlerDepth > loop.handlerDepth) loop.handlerDepth else null,
                        ),
                    )
                }
                startBlock(newBlock())
            }
            is Stmt.Continue -> {
                val loop = loops.lastOrNull()
                if (loop == null) {
                    diagnostics += AotDiagnostic("'continue' outside a loop", statement.span)
                    seal(SuspendTerminator.Goto(newBlock()))
                } else {
                    seal(
                        SuspendTerminator.Goto(
                            loop.continuePc,
                            truncateHandlers =
                                if (handlerDepth > loop.handlerDepth) loop.handlerDepth else null,
                        ),
                    )
                }
                startBlock(newBlock())
            }
            is Stmt.Block -> {
                if (statement.transparent) {
                    compileStatements(statement.body)
                } else {
                    scoped { compileStatements(statement.body) }
                }
            }
            is Stmt.TryCatch -> {
                val push = FrameStatement.PushHandler(-1)
                append(push)
                handlerDepth++
                scoped { compileStatements(statement.body) }
                handlerDepth--
                append(FrameStatement.PopHandler)
                val joinPc = newBlock()
                seal(SuspendTerminator.Goto(joinPc))
                val catchPc = newBlock()
                push.catchPc = catchPc
                startBlock(catchPc)
                scoped {
                    if (statement.catchName != null) {
                        val slot = allocate()
                        scopes.last()[statement.catchName] = slot
                        append(FrameStatement.BindCaught(slot))
                    }
                    compileStatements(statement.catchBody)
                }
                seal(SuspendTerminator.Goto(joinPc))
                startBlock(joinPc)
            }
            is Stmt.Match -> compileMatch(statement)
        }
    }

    /**
     * `for` lowers to an index loop over the materialised item list,
     * the same snapshot the VM iterates: mutations of the source
     * container during the body do not affect iteration.
     */
    private fun compileFor(statement: Stmt.For) {
        val span = statement.span
        val itemsName = "\$forItems${tempCounter++}"
        val indexName = "\$forIndex${tempCounter++}"
        val iterable = extract(statement.iterable)
        val itemsSlot = allocate()
        append(
            FrameStatement.Ast(
                Stmt.Declare(
                    itemsName,
                    mutable = false,
                    typeAnnotation = null,
                    initializer =
                        Expr.Call(
                            "\$iterItems",
                            listOf(iterable),
                            span,
                        ),
                    span = span,
                ),
                bindings(),
                itemsSlot,
            ),
        )
        scopes.last()[itemsName] = itemsSlot
        val indexSlot = allocate()
        append(
            FrameStatement.Ast(
                Stmt.Declare(
                    indexName,
                    mutable = true,
                    typeAnnotation = null,
                    initializer =
                        Expr.Literal(
                            dev.ma3d.rotlang.RotValue
                                .IntValue(0),
                            span,
                        ),
                    span = span,
                ),
                bindings(),
                indexSlot,
            ),
        )
        scopes.last()[indexName] = indexSlot
        val headerPc = newBlock()
        val bodyPc = newBlock()
        val exitPc = newBlock()
        seal(SuspendTerminator.Goto(headerPc))
        startBlock(headerPc)
        val condition =
            Expr.Binary(
                BinaryOp.LT,
                Expr.Variable(indexName, span),
                Expr.Call("len", listOf(Expr.Variable(itemsName, span)), span),
                span,
            )
        seal(SuspendTerminator.Branch(condition, bodyPc, exitPc, bindings()))
        startBlock(bodyPc)
        loops += LoopContext(exitPc, headerPc, handlerDepth)
        scoped {
            val itemSlot = allocate()
            append(
                FrameStatement.Ast(
                    Stmt.Declare(
                        statement.name,
                        mutable = false,
                        typeAnnotation = null,
                        initializer =
                            Expr.Index(
                                Expr.Variable(itemsName, span),
                                Expr.Variable(indexName, span),
                                span,
                            ),
                        span = span,
                    ),
                    bindings(),
                    itemSlot,
                ),
            )
            scopes.last()[statement.name] = itemSlot
            append(
                FrameStatement.Ast(
                    Stmt.Assign(
                        indexName,
                        Expr.Binary(
                            BinaryOp.ADD,
                            Expr.Variable(indexName, span),
                            Expr.Literal(
                                dev.ma3d.rotlang.RotValue
                                    .IntValue(1),
                                span,
                            ),
                            span,
                        ),
                        span,
                    ),
                    bindings(),
                ),
            )
            compileStatements(statement.body)
        }
        loops.removeAt(loops.size - 1)
        seal(SuspendTerminator.Goto(headerPc))
        startBlock(exitPc)
    }

    private fun compileMatch(statement: Stmt.Match) {
        val subject = extract(statement.subject)
        val subjectName = "\$matchSubject${tempCounter++}"
        val subjectSlot = allocate()
        append(
            FrameStatement.Ast(
                Stmt.Declare(
                    subjectName,
                    mutable = false,
                    typeAnnotation = null,
                    initializer = subject,
                    span = statement.span,
                ),
                bindings(),
                subjectSlot,
            ),
        )
        scopes.last()[subjectName] = subjectSlot
        val joinPc = newBlock()
        compileMatchBranches(
            statement.branches,
            0,
            subjectName,
            subjectSlot,
            joinPc,
            statement.span,
        )
        startBlock(joinPc)
    }

    private fun compileMatchBranches(
        branches: List<Expr.MatchBranch>,
        index: Int,
        subjectName: String,
        subjectSlot: Int,
        joinPc: Int,
        span: SourceSpan,
        resultName: String? = null,
    ) {
        if (index >= branches.size) {
            append(
                FrameStatement.Ast(
                    Stmt.Throw(
                        Expr.Literal(
                            dev.ma3d.rotlang.RotValue.StringValue(
                                "match failed: no branch matched the subject",
                            ),
                            span,
                        ),
                        span,
                    ),
                    bindings(),
                ),
            )
            seal(SuspendTerminator.Goto(joinPc))
            return
        }
        val branch = branches[index]
        val bodyPc = newBlock()
        val nextPc = newBlock()
        seal(
            SuspendTerminator.PatternBranch(
                branch.pattern,
                subjectSlot,
                bodyPc,
                nextPc,
            ),
        )
        startBlock(bodyPc)
        scoped {
            val binding = branch.pattern as? Pattern.Binding
            if (binding != null) {
                val slot = allocate()
                append(
                    FrameStatement.Ast(
                        Stmt.Declare(
                            binding.name,
                            mutable = false,
                            typeAnnotation = null,
                            initializer = Expr.Variable(subjectName, branch.span),
                            span = branch.span,
                        ),
                        bindings(),
                        slot,
                    ),
                )
                scopes.last()[binding.name] = slot
            }
            val guard = branch.guard
            if (guard != null) {
                val guardValue = extract(guard)
                val guardBodyPc = newBlock()
                seal(SuspendTerminator.Branch(guardValue, guardBodyPc, nextPc, bindings()))
                startBlock(guardBodyPc)
            }
            if (branch.value != null) {
                val value = extract(branch.value)
                if (resultName != null) {
                    appendAssign(resultName, value)
                } else {
                    append(
                        FrameStatement.Ast(
                            Stmt.Expression(value, branch.span),
                            bindings(),
                        ),
                    )
                }
            } else {
                compileStatements(branch.body)
                if (resultName != null) {
                    appendAssign(
                        resultName,
                        Expr.Literal(dev.ma3d.rotlang.RotValue.UnitValue, branch.span),
                    )
                }
            }
        }
        seal(SuspendTerminator.Goto(joinPc))
        startBlock(nextPc)
        compileMatchBranches(branches, index + 1, subjectName, subjectSlot, joinPc, span, resultName)
    }
}

/** True when [body] contains a suspension point at its own level. */
internal fun bodyMaySuspend(
    body: List<Stmt>,
    suspendFunctions: Set<String>,
    shadowedIntrinsics: Set<String>,
): Boolean = containsSuspensionDeep(body, suspendFunctions, shadowedIntrinsics)

@Suppress("CyclomaticComplexMethod") // exhaustive AST walk
private fun containsSuspensionDeep(
    statements: List<Stmt>,
    suspendFunctions: Set<String>,
    shadowedIntrinsics: Set<String>,
): Boolean {
    fun exprSends(expr: Expr): Boolean =
        when (expr) {
            is Expr.Call -> {
                val intrinsic =
                    if (expr.name !in shadowedIntrinsics) {
                        SuspendIntrinsics.named(expr.name)
                    } else {
                        null
                    }
                expr.name in suspendFunctions ||
                    intrinsic?.suspendOnly == true ||
                    expr.arguments.any { exprSends(it) }
            }
            is Expr.CallValue -> exprSends(expr.callee) || expr.arguments.any { exprSends(it) }
            is Expr.Lambda -> false
            is Expr.ListLiteral -> expr.elements.any { exprSends(it) }
            is Expr.Spread -> exprSends(expr.expr)
            is Expr.MapLiteral ->
                expr.entries.any { entry ->
                    (entry.keyExpr?.let { exprSends(it) } ?: false) || exprSends(entry.value)
                }
            is Expr.Range -> exprSends(expr.start) || exprSends(expr.end)
            is Expr.Unary -> exprSends(expr.operand)
            is Expr.Binary -> exprSends(expr.left) || exprSends(expr.right)
            is Expr.Index -> exprSends(expr.target) || exprSends(expr.index)
            is Expr.SafeIndex -> exprSends(expr.target) || exprSends(expr.index)
            is Expr.Field -> exprSends(expr.target)
            is Expr.SafeField -> exprSends(expr.target)
            is Expr.Ternary ->
                exprSends(expr.condition) || exprSends(expr.thenExpr) || exprSends(expr.elseExpr)
            is Expr.Elvis -> exprSends(expr.left) || exprSends(expr.right)
            is Expr.IsType -> exprSends(expr.target)
            is Expr.Match ->
                exprSends(expr.subject) ||
                    expr.branches.any { branch ->
                        (branch.guard?.let { exprSends(it) } ?: false) ||
                            (branch.value?.let { exprSends(it) } ?: false) ||
                            containsSuspensionDeep(branch.body, suspendFunctions, shadowedIntrinsics)
                    }
            is Expr.Literal, is Expr.Variable -> false
        }

    fun stmtSends(statement: Stmt): Boolean =
        when (statement) {
            is Stmt.Declare -> exprSends(statement.initializer)
            is Stmt.Assign -> exprSends(statement.value)
            is Stmt.AssignIndex -> exprSends(statement.index) || exprSends(statement.value)
            is Stmt.AssignField -> exprSends(statement.value)
            is Stmt.Expression -> exprSends(statement.expr)
            is Stmt.If ->
                exprSends(statement.condition) ||
                    containsSuspensionDeep(statement.thenBody, suspendFunctions, shadowedIntrinsics) ||
                    containsSuspensionDeep(statement.elseBody, suspendFunctions, shadowedIntrinsics)
            is Stmt.While ->
                exprSends(statement.condition) ||
                    containsSuspensionDeep(statement.body, suspendFunctions, shadowedIntrinsics)
            is Stmt.DoWhile ->
                containsSuspensionDeep(statement.body, suspendFunctions, shadowedIntrinsics) ||
                    exprSends(statement.condition)
            is Stmt.For ->
                exprSends(statement.iterable) ||
                    containsSuspensionDeep(statement.body, suspendFunctions, shadowedIntrinsics)
            is Stmt.Return -> statement.value?.let { exprSends(it) } ?: false
            is Stmt.Block ->
                containsSuspensionDeep(statement.body, suspendFunctions, shadowedIntrinsics)
            is Stmt.TryCatch ->
                containsSuspensionDeep(statement.body, suspendFunctions, shadowedIntrinsics) ||
                    containsSuspensionDeep(statement.catchBody, suspendFunctions, shadowedIntrinsics)
            is Stmt.Throw -> exprSends(statement.value)
            is Stmt.Yield -> exprSends(statement.value)
            is Stmt.Match ->
                exprSends(statement.subject) ||
                    statement.branches.any { branch ->
                        (branch.guard?.let { exprSends(it) } ?: false) ||
                            containsSuspensionDeep(branch.body, suspendFunctions, shadowedIntrinsics)
                    }
            is Stmt.Break, is Stmt.Continue -> false
        }
    return statements.any { stmtSends(it) }
}

/** Suspend function declarations of a program, by name. */
internal fun suspendFunctionNames(functions: List<FunctionDecl>): Set<String> = functions.filter { it.suspend }.map { it.name }.toSet()
