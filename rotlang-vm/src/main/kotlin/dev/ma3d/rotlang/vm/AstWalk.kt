package dev.ma3d.rotlang.vm

/**
 * AST traversal, rewriting and structural comparison utilities shared by the
 * optimizer, module linker, transpiler, formatter and language service.
 * Rewriting is bottom-up: children are transformed before their parent, and
 * the hook may replace any node.
 */
public object AstWalk {
    public fun transformProgram(
        program: Program,
        exprHook: (Expr) -> Expr = { it },
        stmtHook: (Stmt) -> Stmt = { it },
    ): Program =
        Program(
            functions =
                program.functions.map { function ->
                    function.copy(body = transformStatements(function.body, exprHook, stmtHook))
                },
            body = transformStatements(program.body, exprHook, stmtHook),
            imports = program.imports,
            types = program.types,
        )

    public fun transformStatements(
        statements: List<Stmt>,
        exprHook: (Expr) -> Expr,
        stmtHook: (Stmt) -> Stmt,
    ): List<Stmt> = statements.map { transformStatement(it, exprHook, stmtHook) }

    public fun transformStatement(
        statement: Stmt,
        exprHook: (Expr) -> Expr,
        stmtHook: (Stmt) -> Stmt,
    ): Stmt {
        fun e(expr: Expr): Expr = transformExpr(expr, exprHook, stmtHook)

        fun block(statements: List<Stmt>): List<Stmt> = transformStatements(statements, exprHook, stmtHook)
        val rebuilt: Stmt =
            when (statement) {
                is Stmt.Declare -> statement.copy(initializer = e(statement.initializer))
                is Stmt.Assign -> statement.copy(value = e(statement.value))
                is Stmt.AssignIndex ->
                    statement.copy(
                        index = e(statement.index),
                        value = e(statement.value),
                    )
                is Stmt.AssignField -> statement.copy(value = e(statement.value))
                is Stmt.Expression -> statement.copy(expr = e(statement.expr))
                is Stmt.If ->
                    statement.copy(
                        condition = e(statement.condition),
                        thenBody = block(statement.thenBody),
                        elseBody = block(statement.elseBody),
                    )
                is Stmt.While ->
                    statement.copy(
                        condition = e(statement.condition),
                        body = block(statement.body),
                    )
                is Stmt.DoWhile ->
                    statement.copy(
                        body = block(statement.body),
                        condition = e(statement.condition),
                    )
                is Stmt.For ->
                    statement.copy(
                        iterable = e(statement.iterable),
                        body = block(statement.body),
                    )
                is Stmt.Return -> statement.copy(value = statement.value?.let { e(it) })
                is Stmt.Break, is Stmt.Continue -> statement
                is Stmt.Block -> statement.copy(body = block(statement.body))
                is Stmt.TryCatch ->
                    statement.copy(
                        body = block(statement.body),
                        catchBody = block(statement.catchBody),
                    )
                is Stmt.Throw -> statement.copy(value = e(statement.value))
                is Stmt.Yield -> statement.copy(value = e(statement.value))
                is Stmt.Match ->
                    statement.copy(
                        subject = e(statement.subject),
                        branches =
                            statement.branches.map { branch ->
                                branch.copy(
                                    guard = branch.guard?.let { e(it) },
                                    body = block(branch.body),
                                    value = branch.value?.let { e(it) },
                                )
                            },
                    )
            }
        return stmtHook(rebuilt)
    }

    public fun transformExpr(
        expr: Expr,
        exprHook: (Expr) -> Expr,
        stmtHook: (Stmt) -> Stmt,
    ): Expr {
        fun e(child: Expr): Expr = transformExpr(child, exprHook, stmtHook)
        val rebuilt: Expr =
            when (expr) {
                is Expr.Literal, is Expr.Variable -> expr
                is Expr.ListLiteral -> expr.copy(elements = expr.elements.map { e(it) })
                is Expr.Spread -> expr.copy(expr = e(expr.expr))
                is Expr.MapLiteral ->
                    expr.copy(
                        entries =
                            expr.entries.map { entry ->
                                entry.copy(
                                    keyExpr = entry.keyExpr?.let { e(it) },
                                    value = e(entry.value),
                                )
                            },
                    )
                is Expr.Range -> expr.copy(start = e(expr.start), end = e(expr.end))
                is Expr.Unary -> expr.copy(operand = e(expr.operand))
                is Expr.Binary -> expr.copy(left = e(expr.left), right = e(expr.right))
                is Expr.Call -> expr.copy(arguments = expr.arguments.map { e(it) })
                is Expr.CallValue ->
                    expr.copy(
                        callee = e(expr.callee),
                        arguments = expr.arguments.map { e(it) },
                    )
                is Expr.Index -> expr.copy(target = e(expr.target), index = e(expr.index))
                is Expr.SafeIndex -> expr.copy(target = e(expr.target), index = e(expr.index))
                is Expr.Field -> expr.copy(target = e(expr.target))
                is Expr.SafeField -> expr.copy(target = e(expr.target))
                is Expr.Ternary ->
                    expr.copy(
                        condition = e(expr.condition),
                        thenExpr = e(expr.thenExpr),
                        elseExpr = e(expr.elseExpr),
                    )
                is Expr.Elvis -> expr.copy(left = e(expr.left), right = e(expr.right))
                is Expr.IsType -> expr.copy(target = e(expr.target))
                is Expr.Lambda ->
                    expr.copy(
                        body = transformStatements(expr.body, exprHook, stmtHook),
                    )
                is Expr.Match ->
                    expr.copy(
                        subject = e(expr.subject),
                        branches =
                            expr.branches.map { branch ->
                                branch.copy(
                                    guard = branch.guard?.let { e(it) },
                                    body = transformStatements(branch.body, exprHook, stmtHook),
                                    value = branch.value?.let { e(it) },
                                )
                            },
                    )
            }
        return exprHook(rebuilt)
    }

    /** Visits every expression node in [program] (pre-order). */
    public fun forEachExpr(
        program: Program,
        visit: (Expr) -> Unit,
    ) {
        transformProgram(program, exprHook = { expr ->
            visit(expr)
            expr
        })
    }

    /** Visits every statement node in [program] (pre-order via bottom-up rebuild). */
    public fun forEachStmt(
        program: Program,
        visit: (Stmt) -> Unit,
    ) {
        transformProgram(program, stmtHook = { stmt ->
            visit(stmt)
            stmt
        })
    }

    /** All identifier occurrences: variable reads, call names, assignment targets. */
    public fun identifierOccurrences(program: Program): List<Pair<String, SourceSpan>> {
        val result = mutableListOf<Pair<String, SourceSpan>>()
        forEachExpr(program) { expr ->
            when (expr) {
                is Expr.Variable -> result += expr.name to expr.span
                is Expr.Call -> result += expr.name to expr.span
                else -> Unit
            }
        }
        forEachStmt(program) { statement ->
            when (statement) {
                is Stmt.Assign -> result += statement.name to statement.span
                is Stmt.AssignIndex -> result += statement.name to statement.span
                is Stmt.AssignField -> result += statement.name to statement.span
                else -> Unit
            }
        }
        return result.sortedWith(compareBy({ it.second.offset }))
    }

    /** Total AST node count (expressions + statements + declarations). */
    public fun nodeCount(program: Program): Int {
        var count = program.functions.size + program.imports.size
        forEachExpr(program) { count++ }
        forEachStmt(program) { count++ }
        return count
    }

    /** Maximum expression nesting depth in the program. */
    public fun maxExprDepth(program: Program): Int {
        fun depth(expr: Expr): Int =
            when (expr) {
                is Expr.Literal, is Expr.Variable -> 1
                is Expr.ListLiteral -> 1 + (expr.elements.maxOfOrNull { depth(it) } ?: 0)
                is Expr.Spread -> 1 + depth(expr.expr)
                is Expr.MapLiteral -> 1 + (expr.entries.maxOfOrNull { depth(it.value) } ?: 0)
                is Expr.Range -> 1 + maxOf(depth(expr.start), depth(expr.end))
                is Expr.Unary -> 1 + depth(expr.operand)
                is Expr.Binary -> 1 + maxOf(depth(expr.left), depth(expr.right))
                is Expr.Call -> 1 + (expr.arguments.maxOfOrNull { depth(it) } ?: 0)
                is Expr.CallValue ->
                    1 +
                        maxOf(
                            depth(expr.callee),
                            expr.arguments.maxOfOrNull { depth(it) } ?: 0,
                        )
                is Expr.Index -> 1 + maxOf(depth(expr.target), depth(expr.index))
                is Expr.SafeIndex -> 1 + maxOf(depth(expr.target), depth(expr.index))
                is Expr.Field -> 1 + depth(expr.target)
                is Expr.SafeField -> 1 + depth(expr.target)
                is Expr.Ternary ->
                    1 +
                        maxOf(
                            depth(expr.condition),
                            depth(expr.thenExpr),
                            depth(expr.elseExpr),
                        )
                is Expr.Elvis -> 1 + maxOf(depth(expr.left), depth(expr.right))
                is Expr.IsType -> 1 + depth(expr.target)
                is Expr.Lambda -> 1
                is Expr.Match -> 1 + depth(expr.subject)
            }
        var max = 0
        forEachExpr(program) { max = maxOf(max, depth(it)) }
        return max
    }

    /**
     * Structural equality ignoring source spans: two programs are equal when
     * they would compile to the same behaviour. Used by formatter round-trip
     * tests and the optimizer.
     */
    public fun structurallyEqual(
        left: Program,
        right: Program,
    ): Boolean = canonical(left) == canonical(right)

    /** Canonical S-expression rendering of a program, spans omitted. */
    public fun canonical(program: Program): String {
        val out = StringBuilder()
        for (import in program.imports) {
            out
                .append("(import ")
                .append(import.module)
                .append(" ")
                .append(import.names)
                .append(" ")
                .append(import.alias)
                .append(")")
        }
        for (function in program.functions) {
            out.append("(fn ").append(function.name)
            if (function.typeParameters.isNotEmpty()) {
                out.append("<").append(function.typeParameters.joinToString(",")).append(">")
            }
            out.append(" (")
            out.append(
                function.parameters.joinToString(" ") { parameter ->
                    parameter.name + ":" + (parameter.richType?.render() ?: "Any") +
                        (parameter.defaultValue?.let { "=" + canonicalExpr(it) } ?: "")
                },
            )
            out.append(") -> ").append(function.richReturnType?.render() ?: "Any").append(" ")
            out.append(canonicalStatements(function.body)).append(")")
        }
        out.append(canonicalStatements(program.body))
        return out.toString()
    }

    private fun canonicalStatements(statements: List<Stmt>): String = statements.joinToString(" ", "[", "]") { canonicalStatement(it) }

    private fun canonicalStatement(statement: Stmt): String =
        when (statement) {
            is Stmt.Declare ->
                "(${if (statement.mutable) "var" else "let"} ${statement.name}:" +
                    "${statement.richType?.render() ?: "Any"} ${canonicalExpr(statement.initializer)})"
            is Stmt.Assign -> "(= ${statement.name} ${canonicalExpr(statement.value)})"
            is Stmt.AssignIndex ->
                "([]= ${statement.name} ${canonicalExpr(statement.index)} ${canonicalExpr(statement.value)})"
            is Stmt.AssignField ->
                "(.= ${statement.name} ${statement.field} ${canonicalExpr(statement.value)})"
            is Stmt.Expression -> "(do ${canonicalExpr(statement.expr)})"
            is Stmt.If ->
                "(if ${canonicalExpr(statement.condition)} ${canonicalStatements(statement.thenBody)} " +
                    "${canonicalStatements(statement.elseBody)})"
            is Stmt.While ->
                "(while ${canonicalExpr(statement.condition)} ${canonicalStatements(statement.body)})"
            is Stmt.DoWhile ->
                "(do-while ${canonicalStatements(statement.body)} ${canonicalExpr(statement.condition)})"
            is Stmt.For ->
                "(for ${statement.name} ${canonicalExpr(statement.iterable)} " +
                    "${canonicalStatements(statement.body)})"
            is Stmt.Return -> "(return ${statement.value?.let { canonicalExpr(it) } ?: ""})"
            is Stmt.Break -> "(break)"
            is Stmt.Continue -> "(continue)"
            is Stmt.Block -> "(block ${canonicalStatements(statement.body)})"
            is Stmt.TryCatch ->
                "(try ${canonicalStatements(statement.body)} catch ${statement.catchName} " +
                    "${canonicalStatements(statement.catchBody)})"
            is Stmt.Throw -> "(throw ${canonicalExpr(statement.value)})"
            is Stmt.Yield -> "(yield ${canonicalExpr(statement.value)})"
            is Stmt.Match ->
                "(match ${canonicalExpr(statement.subject)} ${canonicalBranches(statement.branches)})"
        }

    private fun canonicalBranches(branches: List<Expr.MatchBranch>): String =
        branches.joinToString(" ", "[", "]") { branch ->
            "(${canonicalPattern(branch.pattern)}" +
                (branch.guard?.let { " if ${canonicalExpr(it)}" } ?: "") +
                " -> " +
                (
                    branch.value?.let { canonicalExpr(it) }
                        ?: canonicalStatements(branch.body)
                ) +
                ")"
        }

    private fun canonicalPattern(pattern: Pattern): String =
        when (pattern) {
            is Pattern.Literal -> "lit:${pattern.value}"
            is Pattern.Range -> "range:${pattern.start}..${if (pattern.inclusive) "" else "<"}${pattern.end}"
            is Pattern.Wildcard -> "_"
            is Pattern.Binding -> "bind:${pattern.name}:${pattern.type?.render() ?: "Any"}"
            is Pattern.TypePattern -> "is:${pattern.type.render()}"
            is Pattern.Or -> pattern.alternatives.joinToString("|") { canonicalPattern(it) }
        }

    private fun canonicalExpr(expr: Expr): String =
        when (expr) {
            is Expr.Literal -> "lit:${expr.value}"
            is Expr.Variable -> expr.name
            is Expr.ListLiteral -> expr.elements.joinToString(" ", "[list ", "]") { canonicalExpr(it) }
            is Expr.Spread -> "(... ${canonicalExpr(expr.expr)})"
            is Expr.MapLiteral ->
                expr.entries.joinToString(" ", "[map ", "]") { entry ->
                    "${entry.key ?: entry.keyExpr?.let { canonicalExpr(it) }}:${canonicalExpr(entry.value)}"
                }
            is Expr.Range ->
                "(range ${canonicalExpr(expr.start)} ${canonicalExpr(expr.end)} ${expr.inclusive})"
            is Expr.Unary -> "(${expr.op} ${canonicalExpr(expr.operand)})"
            is Expr.Binary -> "(${expr.op} ${canonicalExpr(expr.left)} ${canonicalExpr(expr.right)})"
            is Expr.Call ->
                "(call ${expr.name} ${expr.arguments.joinToString(" ") { canonicalExpr(it) }})"
            is Expr.CallValue ->
                "(call-value ${canonicalExpr(expr.callee)} " +
                    "${expr.arguments.joinToString(" ") { canonicalExpr(it) }})"
            is Expr.Index -> "(index ${canonicalExpr(expr.target)} ${canonicalExpr(expr.index)})"
            is Expr.SafeIndex -> "(?index ${canonicalExpr(expr.target)} ${canonicalExpr(expr.index)})"
            is Expr.Field -> "(field ${canonicalExpr(expr.target)} ${expr.name})"
            is Expr.SafeField -> "(?field ${canonicalExpr(expr.target)} ${expr.name})"
            is Expr.Ternary ->
                "(?: ${canonicalExpr(expr.condition)} ${canonicalExpr(expr.thenExpr)} " +
                    "${canonicalExpr(expr.elseExpr)})"
            is Expr.Elvis -> "(elvis ${canonicalExpr(expr.left)} ${canonicalExpr(expr.right)})"
            is Expr.IsType -> "(is ${canonicalExpr(expr.target)} ${expr.type.render()})"
            is Expr.Lambda ->
                "(lambda (${expr.parameters.joinToString(" ") { it.name }}) " +
                    "${canonicalStatements(expr.body)})"
            is Expr.Match -> "(match ${canonicalExpr(expr.subject)} ${canonicalBranches(expr.branches)})"
        }
}
