package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.vm.Expr
import dev.ma3d.rotlang.vm.Pattern
import dev.ma3d.rotlang.vm.Program
import dev.ma3d.rotlang.vm.Stmt
import dev.ma3d.rotlang.vm.TypeExpr

/**
 * Static analysis for the AOT code generator: free variables (for closure
 * capture and boxing decisions), lambda discovery, `is`-type naming, and
 * whole-program subset validation. Everything here is deterministic:
 * sets are only ever consumed sorted or by membership test.
 */
internal object AotAnalysis {
    /** Names read or assigned in [statements] that are not in [bound]. */
    public fun freeVariables(
        statements: List<Stmt>,
        bound: Set<String>,
    ): Set<String> {
        val free = linkedSetOf<String>()
        var currentBound = bound
        for (statement in statements) {
            currentBound = statementFree(statement, currentBound, free)
        }
        return free
    }

    /** Free names of one expression given [bound] names in scope. */
    public fun expressionFree(
        expr: Expr,
        bound: Set<String>,
    ): Set<String> {
        val free = linkedSetOf<String>()
        collectExpression(expr, bound, free)
        return free
    }

    /** Every lambda in [statements], in traversal order, nested included. */
    public fun lambdasIn(statements: List<Stmt>): List<Expr.Lambda> {
        val found = mutableListOf<Expr.Lambda>()
        statements.forEach { collectLambdas(it, found) }
        return found
    }

    // Exhaustive AST dispatch: complexity is the node-type count.
    @Suppress("CyclomaticComplexMethod")
    private fun collectLambdas(
        statement: Stmt,
        found: MutableList<Expr.Lambda>,
    ) {
        fun visitExpr(expr: Expr) {
            when (expr) {
                is Expr.Lambda -> {
                    found += expr
                    expr.parameters.forEach { parameter -> parameter.defaultValue?.let(::visitExpr) }
                    expr.body.forEach { collectLambdas(it, found) }
                }
                is Expr.ListLiteral -> expr.elements.forEach(::visitExpr)
                is Expr.Spread -> visitExpr(expr.expr)
                is Expr.MapLiteral ->
                    expr.entries.forEach { entry ->
                        entry.keyExpr?.let(::visitExpr)
                        visitExpr(entry.value)
                    }
                is Expr.Range -> {
                    visitExpr(expr.start)
                    visitExpr(expr.end)
                }
                is Expr.Unary -> visitExpr(expr.operand)
                is Expr.Binary -> {
                    visitExpr(expr.left)
                    visitExpr(expr.right)
                }
                is Expr.Call -> expr.arguments.forEach(::visitExpr)
                is Expr.CallValue -> {
                    visitExpr(expr.callee)
                    expr.arguments.forEach(::visitExpr)
                }
                is Expr.Index -> {
                    visitExpr(expr.target)
                    visitExpr(expr.index)
                }
                is Expr.Field -> visitExpr(expr.target)
                is Expr.SafeField -> visitExpr(expr.target)
                is Expr.SafeIndex -> {
                    visitExpr(expr.target)
                    visitExpr(expr.index)
                }
                is Expr.Ternary -> {
                    visitExpr(expr.condition)
                    visitExpr(expr.thenExpr)
                    visitExpr(expr.elseExpr)
                }
                is Expr.Elvis -> {
                    visitExpr(expr.left)
                    visitExpr(expr.right)
                }
                is Expr.IsType -> visitExpr(expr.target)
                is Expr.Match -> {
                    visitExpr(expr.subject)
                    expr.branches.forEach { branch ->
                        branch.guard?.let(::visitExpr)
                        branch.body.forEach { collectLambdas(it, found) }
                        branch.value?.let(::visitExpr)
                    }
                }
                is Expr.Literal, is Expr.Variable -> Unit
            }
        }
        when (statement) {
            is Stmt.Declare -> visitExpr(statement.initializer)
            is Stmt.Assign -> visitExpr(statement.value)
            is Stmt.AssignIndex -> {
                visitExpr(statement.index)
                visitExpr(statement.value)
            }
            is Stmt.AssignField -> visitExpr(statement.value)
            is Stmt.Expression -> visitExpr(statement.expr)
            is Stmt.If -> {
                visitExpr(statement.condition)
                statement.thenBody.forEach { collectLambdas(it, found) }
                statement.elseBody.forEach { collectLambdas(it, found) }
            }
            is Stmt.While -> {
                visitExpr(statement.condition)
                statement.body.forEach { collectLambdas(it, found) }
            }
            is Stmt.DoWhile -> {
                statement.body.forEach { collectLambdas(it, found) }
                visitExpr(statement.condition)
            }
            is Stmt.For -> {
                visitExpr(statement.iterable)
                statement.body.forEach { collectLambdas(it, found) }
            }
            is Stmt.Return -> statement.value?.let(::visitExpr)
            is Stmt.Block -> statement.body.forEach { collectLambdas(it, found) }
            is Stmt.TryCatch -> {
                statement.body.forEach { collectLambdas(it, found) }
                statement.catchBody.forEach { collectLambdas(it, found) }
            }
            is Stmt.Throw -> visitExpr(statement.value)
            is Stmt.Yield -> visitExpr(statement.value)
            is Stmt.Match -> {
                visitExpr(statement.subject)
                statement.branches.forEach { branch ->
                    branch.guard?.let(::visitExpr)
                    branch.body.forEach { collectLambdas(it, found) }
                    branch.value?.let(::visitExpr)
                }
            }
            is Stmt.Break, is Stmt.Continue -> Unit
        }
    }

    /**
     * Local names that some lambda in [body] captures. Such locals are
     * boxed in `Rc<RefCell<Value>>` cells so closure mutation is shared,
     * matching the VM. Name-based (shadowing may over-box, never under-box).
     */
    public fun capturedNames(
        body: List<Stmt>,
        globals: Set<String>,
        functions: Set<String>,
    ): Set<String> {
        val captured = linkedSetOf<String>()
        for (lambda in lambdasIn(body)) {
            val parameters = lambda.parameters.map { it.name }.toSet()
            captured += freeVariables(lambda.body, parameters)
        }
        captured -= globals
        captured -= functions
        captured -= AotRuntime.supportedBuiltins
        return captured
    }

    /** Capture list of one lambda: free names minus globals/functions/builtins, sorted. */
    public fun lambdaCaptures(
        lambda: Expr.Lambda,
        globals: Set<String>,
        functions: Set<String>,
    ): List<String> {
        val parameters = lambda.parameters.map { it.name }.toSet()
        return (freeVariables(lambda.body, parameters) - globals - functions - AotRuntime.supportedBuiltins)
            .sorted()
    }

    /** Runtime `is` names for a type expression (unions yield several). */
    public fun isTypeNames(type: TypeExpr): List<String> =
        when (type) {
            is TypeExpr.Named -> listOf(type.name)
            is TypeExpr.Generic -> listOf(type.name)
            is TypeExpr.Nullable -> isTypeNames(type.inner).map { "$it?" }
            is TypeExpr.Union -> type.members.flatMap(::isTypeNames)
            is TypeExpr.FunctionType -> listOf("Function")
            is TypeExpr.Variable -> listOf("Any")
        }

    /** Whole-program subset validation; codegen adds call-site diagnostics. */
    public fun validate(program: Program): List<AotDiagnostic> {
        val diagnostics = mutableListOf<AotDiagnostic>()
        for (import in program.imports) {
            diagnostics +=
                AotDiagnostic(
                    "import of '${import.module}' is not supported by the AOT prototype yet; " +
                        "link modules before AOT or use the bytecode export",
                    import.span,
                )
        }
        val seenFunctions = mutableSetOf<String>()
        for (function in program.functions) {
            if (!seenFunctions.add(function.name)) {
                diagnostics +=
                    AotDiagnostic(
                        "duplicate/overloaded function '${function.name}' is not supported by the AOT prototype yet",
                        function.span,
                    )
            }
            // Generic type parameters are erased, exactly as in the VM.
        }

        fun checkYield(
            statements: List<Stmt>,
            where: String,
        ) {
            for (statement in statements) {
                when (statement) {
                    is Stmt.Yield ->
                        diagnostics +=
                            AotDiagnostic(
                                "generators (yield) in $where are not supported by the AOT prototype yet",
                                statement.span,
                            )
                    is Stmt.If -> {
                        checkYield(statement.thenBody, where)
                        checkYield(statement.elseBody, where)
                    }
                    is Stmt.While -> checkYield(statement.body, where)
                    is Stmt.DoWhile -> checkYield(statement.body, where)
                    is Stmt.For -> checkYield(statement.body, where)
                    is Stmt.Block -> checkYield(statement.body, where)
                    is Stmt.TryCatch -> {
                        checkYield(statement.body, where)
                        checkYield(statement.catchBody, where)
                    }
                    is Stmt.Match ->
                        statement.branches.forEach { branch -> checkYield(branch.body, where) }
                    else -> Unit
                }
            }
            for (lambda in lambdasIn(statements)) {
                checkYield(lambda.body, "a lambda")
            }
        }
        checkYield(program.body, "the initializer")
        for (function in program.functions) {
            checkYield(function.body, "function '${function.name}'")
        }
        return diagnostics
    }

    private fun statementFree(
        statement: Stmt,
        bound: Set<String>,
        free: MutableSet<String>,
    ): Set<String> =
        when (statement) {
            is Stmt.Declare -> {
                collectExpression(statement.initializer, bound, free)
                bound + statement.name
            }
            is Stmt.Assign -> {
                if (statement.name !in bound) free += statement.name
                collectExpression(statement.value, bound, free)
                bound
            }
            is Stmt.AssignIndex -> {
                if (statement.name !in bound) free += statement.name
                collectExpression(statement.index, bound, free)
                collectExpression(statement.value, bound, free)
                bound
            }
            is Stmt.AssignField -> {
                if (statement.name !in bound) free += statement.name
                collectExpression(statement.value, bound, free)
                bound
            }
            is Stmt.Expression -> {
                collectExpression(statement.expr, bound, free)
                bound
            }
            is Stmt.If -> {
                collectExpression(statement.condition, bound, free)
                free += freeVariables(statement.thenBody, bound)
                free += freeVariables(statement.elseBody, bound)
                bound
            }
            is Stmt.While -> {
                collectExpression(statement.condition, bound, free)
                free += freeVariables(statement.body, bound)
                bound
            }
            is Stmt.DoWhile -> {
                free += freeVariables(statement.body, bound)
                collectExpression(statement.condition, bound, free)
                bound
            }
            is Stmt.For -> {
                collectExpression(statement.iterable, bound, free)
                free += freeVariables(statement.body, bound + statement.name)
                bound
            }
            is Stmt.Return -> {
                statement.value?.let { collectExpression(it, bound, free) }
                bound
            }
            is Stmt.Block -> {
                free += freeVariables(statement.body, bound)
                bound
            }
            is Stmt.TryCatch -> {
                free += freeVariables(statement.body, bound)
                val catchBound = bound + listOfNotNull(statement.catchName)
                free += freeVariables(statement.catchBody, catchBound)
                bound
            }
            is Stmt.Throw -> {
                collectExpression(statement.value, bound, free)
                bound
            }
            is Stmt.Yield -> {
                collectExpression(statement.value, bound, free)
                bound
            }
            is Stmt.Match -> {
                collectExpression(statement.subject, bound, free)
                for (branch in statement.branches) {
                    val branchBound = bound + listOfNotNull((branch.pattern as? Pattern.Binding)?.name)
                    branch.guard?.let { collectExpression(it, branchBound, free) }
                    free += freeVariables(branch.body, branchBound)
                    branch.value?.let { collectExpression(it, branchBound, free) }
                }
                bound
            }
            is Stmt.Break, is Stmt.Continue -> bound
        }

    // Exhaustive AST dispatch: complexity is the node-type count.
    @Suppress("CyclomaticComplexMethod")
    private fun collectExpression(
        expr: Expr,
        bound: Set<String>,
        free: MutableSet<String>,
    ) {
        when (expr) {
            is Expr.Literal -> Unit
            is Expr.Variable -> if (expr.name !in bound) free += expr.name
            is Expr.ListLiteral -> expr.elements.forEach { collectExpression(it, bound, free) }
            is Expr.Spread -> collectExpression(expr.expr, bound, free)
            is Expr.MapLiteral ->
                expr.entries.forEach { entry ->
                    entry.keyExpr?.let { collectExpression(it, bound, free) }
                    collectExpression(entry.value, bound, free)
                }
            is Expr.Range -> {
                collectExpression(expr.start, bound, free)
                collectExpression(expr.end, bound, free)
            }
            is Expr.Unary -> collectExpression(expr.operand, bound, free)
            is Expr.Binary -> {
                collectExpression(expr.left, bound, free)
                collectExpression(expr.right, bound, free)
            }
            is Expr.Call -> {
                // The callee name may be a local function value.
                if (expr.name !in bound) free += expr.name
                expr.arguments.forEach { collectExpression(it, bound, free) }
            }
            is Expr.CallValue -> {
                collectExpression(expr.callee, bound, free)
                expr.arguments.forEach { collectExpression(it, bound, free) }
            }
            is Expr.Index -> {
                collectExpression(expr.target, bound, free)
                collectExpression(expr.index, bound, free)
            }
            is Expr.Field -> collectExpression(expr.target, bound, free)
            is Expr.SafeField -> collectExpression(expr.target, bound, free)
            is Expr.SafeIndex -> {
                collectExpression(expr.target, bound, free)
                collectExpression(expr.index, bound, free)
            }
            is Expr.Ternary -> {
                collectExpression(expr.condition, bound, free)
                collectExpression(expr.thenExpr, bound, free)
                collectExpression(expr.elseExpr, bound, free)
            }
            is Expr.Elvis -> {
                collectExpression(expr.left, bound, free)
                collectExpression(expr.right, bound, free)
            }
            is Expr.IsType -> collectExpression(expr.target, bound, free)
            is Expr.Lambda -> {
                val parameters = expr.parameters.map { it.name }.toSet()
                free += freeVariables(expr.body, bound + parameters)
                expr.parameters.forEach { parameter ->
                    parameter.defaultValue?.let { collectExpression(it, bound, free) }
                }
            }
            is Expr.Match -> {
                collectExpression(expr.subject, bound, free)
                for (branch in expr.branches) {
                    val branchBound = bound + listOfNotNull((branch.pattern as? Pattern.Binding)?.name)
                    branch.guard?.let { collectExpression(it, branchBound, free) }
                    free += freeVariables(branch.body, branchBound)
                    branch.value?.let { collectExpression(it, branchBound, free) }
                }
            }
        }
    }
}
