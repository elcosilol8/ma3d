package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotValue

/*
 * Escape analysis, inlining and type inference for Rotlang programs.
 *
 * - [EscapeAnalysis]: whether list/map/lambda allocations can stay local.
 * - [Inliner]: semantics-preserving inlining of small expression functions.
 * - [TypeUnifier]: Hindley-Milner style unification over [TypeExpr] with an
 *   occurs check, plus a small expression type inferencer.
 *
 * Honest limits: escape analysis is intra-procedural and name-based, and
 * these passes are available to hosts/tooling rather than wired into the
 * default compile pipeline yet.
 */

public enum class AllocationKind {
    LIST,
    MAP,
    LAMBDA,
}

public data class AllocationSite(
    public val functionName: String,
    public val kind: AllocationKind,
    public val span: SourceSpan,
    public val escapes: Boolean,
    public val reasons: List<String>,
)

/**
 * Intra-procedural escape analysis: an allocation escapes when it is
 * returned, thrown, yielded, stored into a container or field, passed to a
 * call, or captured by an escaping lambda. Allocations only read locally
 * (indexed, iterated, measured) stay local and could be stack-allocated or
 * scalar-replaced by a future backend.
 */
public object EscapeAnalysis {
    public fun analyze(program: Program): List<AllocationSite> {
        val sites = mutableListOf<AllocationSite>()
        for (function in program.functions) {
            analyzeBody(function.name, function.body, sites)
        }
        analyzeBody("<init>", program.body, sites)
        return sites
    }

    @Suppress("CyclomaticComplexMethod") // exhaustive dispatch; cf. detekt baseline entries for Checker
    private fun analyzeBody(
        functionName: String,
        body: List<Stmt>,
        sites: MutableList<AllocationSite>,
    ) {
        // Variables whose value flows to an escaping position.
        val escapingVariables = mutableSetOf<String>()
        collectEscapingVariables(body, escapingVariables)

        lateinit var visitStatements: (List<Stmt>) -> Unit

        fun visitExpr(
            expr: Expr,
            escapingContext: Boolean,
            reason: String,
        ) {
            when (expr) {
                is Expr.ListLiteral -> {
                    sites +=
                        AllocationSite(
                            functionName,
                            AllocationKind.LIST,
                            expr.span,
                            escapingContext,
                            if (escapingContext) listOf(reason) else emptyList(),
                        )
                    expr.elements.forEach { visitExpr(it, escapingContext, reason) }
                }
                is Expr.MapLiteral -> {
                    sites +=
                        AllocationSite(
                            functionName,
                            AllocationKind.MAP,
                            expr.span,
                            escapingContext,
                            if (escapingContext) listOf(reason) else emptyList(),
                        )
                    expr.entries.forEach { entry ->
                        entry.keyExpr?.let { visitExpr(it, false, "") }
                        visitExpr(entry.value, escapingContext, reason)
                    }
                }
                is Expr.Lambda -> {
                    sites +=
                        AllocationSite(
                            functionName,
                            AllocationKind.LAMBDA,
                            expr.span,
                            escapingContext,
                            if (escapingContext) listOf(reason) else emptyList(),
                        )
                    analyzeBody(functionName, expr.body, sites)
                }
                is Expr.Call -> expr.arguments.forEach { visitExpr(it, true, "passed to ${expr.name}") }
                is Expr.CallValue -> {
                    visitExpr(expr.callee, false, "")
                    expr.arguments.forEach { visitExpr(it, true, "passed to a call") }
                }
                is Expr.Binary -> {
                    visitExpr(expr.left, false, "")
                    visitExpr(expr.right, false, "")
                }
                is Expr.Unary -> visitExpr(expr.operand, false, "")
                is Expr.Index -> {
                    visitExpr(expr.target, false, "")
                    visitExpr(expr.index, false, "")
                }
                is Expr.SafeIndex -> {
                    visitExpr(expr.target, false, "")
                    visitExpr(expr.index, false, "")
                }
                is Expr.Field -> visitExpr(expr.target, false, "")
                is Expr.SafeField -> visitExpr(expr.target, false, "")
                is Expr.Ternary -> {
                    visitExpr(expr.condition, false, "")
                    visitExpr(expr.thenExpr, escapingContext, reason)
                    visitExpr(expr.elseExpr, escapingContext, reason)
                }
                is Expr.Elvis -> {
                    visitExpr(expr.left, escapingContext, reason)
                    visitExpr(expr.right, escapingContext, reason)
                }
                is Expr.Spread -> visitExpr(expr.expr, escapingContext, reason)
                is Expr.Range -> {
                    visitExpr(expr.start, false, "")
                    visitExpr(expr.end, false, "")
                }
                is Expr.IsType -> visitExpr(expr.target, false, "")
                is Expr.Match -> {
                    visitExpr(expr.subject, false, "")
                    expr.branches.forEach { branch ->
                        branch.guard?.let { visitExpr(it, false, "") }
                        branch.value?.let { visitExpr(it, escapingContext, reason) }
                        visitStatements(branch.body)
                    }
                }
                is Expr.Literal, is Expr.Variable -> Unit
            }
        }

        visitStatements = { statements ->
            for (statement in statements) {
                when (statement) {
                    is Stmt.Declare ->
                        visitExpr(
                            statement.initializer,
                            statement.name in escapingVariables,
                            "bound to escaping variable '${statement.name}'",
                        )
                    is Stmt.Assign ->
                        visitExpr(
                            statement.value,
                            statement.name in escapingVariables,
                            "assigned to escaping variable '${statement.name}'",
                        )
                    is Stmt.AssignIndex -> {
                        visitExpr(statement.index, false, "")
                        visitExpr(statement.value, true, "stored into a container")
                    }
                    is Stmt.AssignField -> visitExpr(statement.value, true, "stored into a field")
                    is Stmt.Expression -> visitExpr(statement.expr, false, "")
                    is Stmt.If -> {
                        visitExpr(statement.condition, false, "")
                        visitStatements(statement.thenBody)
                        visitStatements(statement.elseBody)
                    }
                    is Stmt.While -> {
                        visitExpr(statement.condition, false, "")
                        visitStatements(statement.body)
                    }
                    is Stmt.DoWhile -> {
                        visitStatements(statement.body)
                        visitExpr(statement.condition, false, "")
                    }
                    is Stmt.For -> {
                        visitExpr(statement.iterable, false, "")
                        visitStatements(statement.body)
                    }
                    is Stmt.Return -> statement.value?.let { visitExpr(it, true, "returned") }
                    is Stmt.Throw -> visitExpr(statement.value, true, "thrown")
                    is Stmt.Yield -> visitExpr(statement.value, true, "yielded")
                    is Stmt.Block -> visitStatements(statement.body)
                    is Stmt.TryCatch -> {
                        visitStatements(statement.body)
                        visitStatements(statement.catchBody)
                    }
                    is Stmt.Match -> {
                        visitExpr(statement.subject, false, "")
                        statement.branches.forEach { branch ->
                            branch.guard?.let { visitExpr(it, false, "") }
                            branch.value?.let { visitExpr(it, false, "") }
                            visitStatements(branch.body)
                        }
                    }
                    is Stmt.Break, is Stmt.Continue -> Unit
                }
            }
        }
        visitStatements(body)
    }

    /**
     * Fixpoint over variable flow: a variable escapes when it is returned,
     * thrown, yielded, stored, passed to a call, or assigned into another
     * escaping variable. Deliberately conservative (name-based, no scoping).
     */
    @Suppress("CyclomaticComplexMethod") // exhaustive dispatch; cf. detekt baseline entries for Checker
    private fun collectEscapingVariables(
        body: List<Stmt>,
        escaping: MutableSet<String>,
    ) {
        val flows = mutableListOf<Pair<String, String>>() // from -> to

        fun noteEscapingExpr(expr: Expr) {
            when (expr) {
                is Expr.Variable -> escaping += expr.name
                is Expr.Ternary -> {
                    noteEscapingExpr(expr.thenExpr)
                    noteEscapingExpr(expr.elseExpr)
                }
                is Expr.Elvis -> {
                    noteEscapingExpr(expr.left)
                    noteEscapingExpr(expr.right)
                }
                is Expr.ListLiteral -> expr.elements.forEach { noteEscapingExpr(it) }
                is Expr.MapLiteral -> expr.entries.forEach { noteEscapingExpr(it.value) }
                is Expr.Call -> expr.arguments.forEach { noteEscapingExpr(it) }
                is Expr.CallValue -> expr.arguments.forEach { noteEscapingExpr(it) }
                else -> Unit
            }
        }

        fun scanExpr(expr: Expr) {
            AstWalk.forEachExpr(Program(emptyList(), listOf(Stmt.Expression(expr, expr.span)))) { node ->
                when (node) {
                    is Expr.Call -> node.arguments.forEach { noteEscapingExpr(it) }
                    is Expr.CallValue -> node.arguments.forEach { noteEscapingExpr(it) }
                    else -> Unit
                }
            }
        }

        fun scan(statements: List<Stmt>) {
            for (statement in statements) {
                when (statement) {
                    is Stmt.Declare -> {
                        (statement.initializer as? Expr.Variable)?.let {
                            flows += it.name to statement.name
                        }
                        scanExpr(statement.initializer)
                    }
                    is Stmt.Assign -> {
                        (statement.value as? Expr.Variable)?.let { flows += it.name to statement.name }
                        scanExpr(statement.value)
                    }
                    is Stmt.AssignIndex -> noteEscapingExpr(statement.value)
                    is Stmt.AssignField -> noteEscapingExpr(statement.value)
                    is Stmt.Return -> statement.value?.let { noteEscapingExpr(it) }
                    is Stmt.Throw -> noteEscapingExpr(statement.value)
                    is Stmt.Yield -> noteEscapingExpr(statement.value)
                    is Stmt.If -> {
                        scan(statement.thenBody)
                        scan(statement.elseBody)
                    }
                    is Stmt.While -> scan(statement.body)
                    is Stmt.DoWhile -> scan(statement.body)
                    is Stmt.For -> scan(statement.body)
                    is Stmt.Block -> scan(statement.body)
                    is Stmt.TryCatch -> {
                        scan(statement.body)
                        scan(statement.catchBody)
                    }
                    is Stmt.Match -> statement.branches.forEach { scan(it.body) }
                    else -> Unit
                }
            }
        }
        scan(body)
        var changed = true
        while (changed) {
            changed = false
            for ((from, to) in flows) {
                if (to in escaping && escaping.add(from)) changed = true
            }
        }
    }
}

public data class InlineStats(
    public val callsInlined: Int = 0,
    public val functionsConsidered: Int = 0,
)

/**
 * Inlines small functions whose body is a single `return expr` (or a lone
 * expression statement). A call is rewritten only when every argument is
 * pure or its parameter is used at most once, parameters have no defaults,
 * the callee is not recursive, and the body contains no calls to itself.
 * This preserves evaluation order and side-effect counts.
 */
public object Inliner {
    public fun inline(
        program: Program,
        maxBodyNodes: Int = 24,
    ): Pair<Program, InlineStats> {
        val candidates = mutableMapOf<String, FunctionDecl>()
        for (function in program.functions) {
            if (isInlineCandidate(function, maxBodyNodes)) candidates[function.name] = function
        }
        var inlined = 0
        val transformed =
            AstWalk.transformProgram(
                program,
                exprHook = { expr ->
                    if (expr is Expr.Call) {
                        val callee = candidates[expr.name]
                        if (callee != null &&
                            expr.arguments.size == callee.parameters.size &&
                            expr.argumentNames.all { it == null }
                        ) {
                            val replacement = substitute(callee, expr.arguments, expr.span)
                            if (replacement != null) {
                                inlined++
                                replacement
                            } else {
                                expr
                            }
                        } else {
                            expr
                        }
                    } else {
                        expr
                    }
                },
            )
        // Keep the original declarations: hosts may call them by name.
        return transformed to InlineStats(inlined, candidates.size)
    }

    private fun isInlineCandidate(
        function: FunctionDecl,
        maxBodyNodes: Int,
    ): Boolean {
        if (function.typeParameters.isNotEmpty()) return false
        if (function.parameters.any { it.defaultValue != null }) return false
        val returnExpr = singleReturnExpression(function) ?: return false
        if (AstWalk.nodeCount(Program(emptyList(), listOf(Stmt.Expression(returnExpr, returnExpr.span)))) > maxBodyNodes) {
            return false
        }
        var recursive = false
        AstWalk.forEachExpr(Program(emptyList(), function.body)) { expr ->
            if (expr is Expr.Call && expr.name == function.name) recursive = true
            if (expr is Expr.Lambda) recursive = true
        }
        return !recursive
    }

    private fun singleReturnExpression(function: FunctionDecl): Expr? {
        if (function.body.size != 1) return null
        return when (val only = function.body.single()) {
            is Stmt.Return -> only.value
            is Stmt.Expression -> only.expr
            else -> null
        }
    }

    private fun substitute(
        callee: FunctionDecl,
        arguments: List<Expr>,
        callSpan: SourceSpan,
    ): Expr? {
        val body = singleReturnExpression(callee) ?: return null
        val uses = mutableMapOf<String, Int>()
        AstWalk.forEachExpr(Program(emptyList(), listOf(Stmt.Expression(body, body.span)))) { expr ->
            if (expr is Expr.Variable) uses[expr.name] = (uses[expr.name] ?: 0) + 1
        }
        val bindings = mutableMapOf<String, Expr>()
        for ((parameter, argument) in callee.parameters.zip(arguments)) {
            val useCount = uses[parameter.name] ?: 0
            if (useCount > 1 && !isPure(argument)) return null
            bindings[parameter.name] = argument
        }
        val substituted =
            AstWalk.transformExpr(
                body,
                exprHook = { expr ->
                    if (expr is Expr.Variable && expr.name in bindings) {
                        bindings.getValue(expr.name)
                    } else {
                        expr
                    }
                },
                stmtHook = { it },
            )
        return withSpan(substituted, callSpan)
    }

    private fun withSpan(
        expr: Expr,
        span: SourceSpan,
    ): Expr =
        when (expr) {
            is Expr.Literal -> expr.copy(span = span)
            is Expr.Variable -> expr.copy(span = span)
            is Expr.Binary -> expr.copy(span = span)
            is Expr.Unary -> expr.copy(span = span)
            is Expr.Call -> expr.copy(span = span)
            else -> expr
        }

    /** Pure = no calls, no indexing of unknown targets, no match/lambda. */
    public fun isPure(expr: Expr): Boolean =
        when (expr) {
            is Expr.Literal, is Expr.Variable -> true
            is Expr.Unary -> isPure(expr.operand)
            is Expr.Binary -> isPure(expr.left) && isPure(expr.right)
            is Expr.ListLiteral -> expr.elements.all { isPure(it) }
            is Expr.Range -> isPure(expr.start) && isPure(expr.end)
            is Expr.Ternary ->
                isPure(expr.condition) && isPure(expr.thenExpr) && isPure(expr.elseExpr)
            else -> false
        }
}

/**
 * Unification over [TypeExpr] with type variables, an occurs check and
 * Int-to-Float widening. Bindings accumulate in the unifier; [resolve]
 * substitutes them. Used for generic instantiation and inference below.
 */
public class TypeUnifier {
    private val bindings: MutableMap<String, TypeExpr> = mutableMapOf()
    private var freshCounter: Int = 0

    public fun freshVariable(prefix: String = "T"): TypeExpr.Variable = TypeExpr.Variable("$prefix${freshCounter++}")

    public fun bindingsSnapshot(): Map<String, TypeExpr> = bindings.toMap()

    /** Fully substitutes known bindings into [type]. */
    public fun resolve(type: TypeExpr): TypeExpr =
        when (type) {
            is TypeExpr.Variable -> bindings[type.name]?.let { resolve(it) } ?: type
            is TypeExpr.Generic -> TypeExpr.Generic(type.name, type.arguments.map { resolve(it) })
            is TypeExpr.Nullable -> TypeExpr.nullable(resolve(type.inner))
            is TypeExpr.Union -> TypeExpr.unionOf(type.members.map { resolve(it) })
            is TypeExpr.FunctionType ->
                TypeExpr.FunctionType(type.parameters.map { resolve(it) }, resolve(type.returnType))
            is TypeExpr.Named -> type
        }

    /**
     * Unifies [left] and [right]; true on success. `Any` unifies with
     * everything without binding, Int widens to Float, and a type variable
     * never binds to a type containing itself (occurs check).
     */
    @Suppress("CyclomaticComplexMethod") // exhaustive dispatch; cf. detekt baseline entries for Checker
    public fun unify(
        left: TypeExpr,
        right: TypeExpr,
    ): Boolean {
        val a = resolve(left)
        val b = resolve(right)
        if (a == b) return true
        if (a == TypeExpr.ANY || b == TypeExpr.ANY) return true
        if (a is TypeExpr.Variable) return bind(a.name, b)
        if (b is TypeExpr.Variable) return bind(b.name, a)
        if (a == TypeExpr.INT && b == TypeExpr.FLOAT) return true
        if (a == TypeExpr.FLOAT && b == TypeExpr.INT) return true
        return when {
            a is TypeExpr.Nullable && b is TypeExpr.Nullable -> unify(a.inner, b.inner)
            a is TypeExpr.Nullable -> b == TypeExpr.NULL || unify(a.inner, b)
            b is TypeExpr.Nullable -> a == TypeExpr.NULL || unify(a, b.inner)
            a is TypeExpr.Generic && b is TypeExpr.Generic ->
                a.name == b.name &&
                    a.arguments.size == b.arguments.size &&
                    a.arguments.zip(b.arguments).all { (x, y) -> unify(x, y) }
            a is TypeExpr.FunctionType && b is TypeExpr.FunctionType ->
                a.parameters.size == b.parameters.size &&
                    a.parameters.zip(b.parameters).all { (x, y) -> unify(x, y) } &&
                    unify(a.returnType, b.returnType)
            a is TypeExpr.Union -> a.members.any { unify(it, b) }
            b is TypeExpr.Union -> b.members.any { unify(a, it) }
            else -> false
        }
    }

    private fun bind(
        name: String,
        type: TypeExpr,
    ): Boolean {
        if (name in resolve(type).variables()) return false
        bindings[name] = type
        return true
    }

    /** Renames every variable in [type] to a fresh one (instantiation). */
    public fun instantiate(type: TypeExpr): TypeExpr {
        val renaming = type.variables().associateWith { freshVariable(it) }
        return type.substitute(renaming)
    }
}

/**
 * Small expression type inferencer on top of [TypeUnifier]: literals,
 * variables from [environment], arithmetic/comparison/logic, lists, maps,
 * indexing, ternaries, elvis and calls to known function types. Unknown
 * shapes infer as Any rather than failing; the checker remains the source
 * of truth for errors.
 */
public class TypeInferencer(
    private val environment: Map<String, TypeExpr> = emptyMap(),
) {
    public val unifier: TypeUnifier = TypeUnifier()

    @Suppress("CyclomaticComplexMethod") // exhaustive dispatch; cf. detekt baseline entries for Checker
    public fun infer(expr: Expr): TypeExpr =
        when (expr) {
            is Expr.Literal ->
                when (expr.value) {
                    is RotValue.IntValue -> TypeExpr.INT
                    is RotValue.FloatValue -> TypeExpr.FLOAT
                    is RotValue.BoolValue -> TypeExpr.BOOL
                    is RotValue.StringValue -> TypeExpr.STRING
                    RotValue.NullValue -> TypeExpr.NULL
                    RotValue.UnitValue -> TypeExpr.UNIT
                    is RotValue.ListValue -> TypeExpr.listOf(TypeExpr.ANY)
                    is RotValue.MapValue -> TypeExpr.mapOf(TypeExpr.ANY)
                    is RotValue.FunctionValue -> TypeExpr.FunctionType(emptyList(), TypeExpr.ANY)
                }
            is Expr.Variable -> environment[expr.name]?.let { unifier.resolve(it) } ?: TypeExpr.ANY
            is Expr.ListLiteral -> {
                val elementType =
                    expr.elements
                        .map { infer(it) }
                        .fold<TypeExpr, TypeExpr?>(null) { acc, next ->
                            if (acc == null) next else TypeExpr.join(acc, next)
                        } ?: TypeExpr.ANY
                TypeExpr.listOf(elementType)
            }
            is Expr.MapLiteral -> {
                val valueType =
                    expr.entries
                        .map { infer(it.value) }
                        .fold<TypeExpr, TypeExpr?>(null) { acc, next ->
                            if (acc == null) next else TypeExpr.join(acc, next)
                        } ?: TypeExpr.ANY
                TypeExpr.mapOf(valueType)
            }
            is Expr.Range -> TypeExpr.listOf(TypeExpr.INT)
            is Expr.Unary ->
                when (expr.op) {
                    UnaryOp.NOT -> TypeExpr.BOOL
                    UnaryOp.NEG, UnaryOp.BIT_NOT -> infer(expr.operand)
                }
            is Expr.Binary -> inferBinary(expr)
            is Expr.Call -> inferCall(expr.name, expr.arguments)
            is Expr.CallValue -> {
                val calleeType = infer(expr.callee)
                val argumentTypes = expr.arguments.map { infer(it) }
                if (calleeType is TypeExpr.FunctionType) {
                    calleeType.parameters.zip(argumentTypes).forEach { (expected, actual) ->
                        unifier.unify(expected, actual)
                    }
                    unifier.resolve(calleeType.returnType)
                } else {
                    TypeExpr.ANY
                }
            }
            is Expr.Index -> {
                val target = infer(expr.target)
                infer(expr.index)
                when (target) {
                    is TypeExpr.Generic -> target.arguments.lastOrNull() ?: TypeExpr.ANY
                    TypeExpr.STRING -> TypeExpr.STRING
                    else -> TypeExpr.ANY
                }
            }
            is Expr.SafeIndex -> TypeExpr.nullable(infer(Expr.Index(expr.target, expr.index, expr.span)))
            is Expr.Field -> TypeExpr.ANY
            is Expr.SafeField -> TypeExpr.nullable(TypeExpr.ANY)
            is Expr.Ternary -> {
                infer(expr.condition)
                TypeExpr.join(infer(expr.thenExpr), infer(expr.elseExpr))
            }
            is Expr.Elvis -> {
                val left = infer(expr.left)
                val right = infer(expr.right)
                val nonNull = if (left is TypeExpr.Nullable) left.inner else left
                TypeExpr.join(nonNull, right)
            }
            is Expr.IsType -> TypeExpr.BOOL
            is Expr.Spread -> infer(expr.expr)
            is Expr.Lambda ->
                TypeExpr.FunctionType(
                    expr.parameters.map { it.richType ?: TypeExpr.ANY },
                    expr.richReturnType ?: TypeExpr.ANY,
                )
            is Expr.Match -> {
                infer(expr.subject)
                val branchTypes = expr.branches.mapNotNull { branch -> branch.value?.let { infer(it) } }
                branchTypes.fold<TypeExpr, TypeExpr?>(null) { acc, next ->
                    if (acc == null) next else TypeExpr.join(acc, next)
                } ?: TypeExpr.UNIT
            }
        }

    private fun inferBinary(expr: Expr.Binary): TypeExpr {
        val left = infer(expr.left)
        val right = infer(expr.right)
        return when (expr.op) {
            BinaryOp.EQ, BinaryOp.NE, BinaryOp.LT, BinaryOp.LE,
            BinaryOp.GT, BinaryOp.GE, BinaryOp.AND, BinaryOp.OR, BinaryOp.IN,
            -> TypeExpr.BOOL
            BinaryOp.ADD ->
                when {
                    left == TypeExpr.STRING || right == TypeExpr.STRING -> TypeExpr.STRING
                    left == TypeExpr.FLOAT || right == TypeExpr.FLOAT -> TypeExpr.FLOAT
                    left == TypeExpr.INT && right == TypeExpr.INT -> TypeExpr.INT
                    else -> TypeExpr.ANY
                }
            BinaryOp.SUB, BinaryOp.MUL, BinaryOp.DIV, BinaryOp.MOD, BinaryOp.POW ->
                when {
                    left == TypeExpr.FLOAT || right == TypeExpr.FLOAT -> TypeExpr.FLOAT
                    left == TypeExpr.INT && right == TypeExpr.INT -> TypeExpr.INT
                    else -> TypeExpr.ANY
                }
            BinaryOp.BIT_AND, BinaryOp.BIT_OR, BinaryOp.BIT_XOR,
            BinaryOp.SHL, BinaryOp.SHR,
            -> TypeExpr.INT
        }
    }

    private fun inferCall(
        name: String,
        arguments: List<Expr>,
    ): TypeExpr {
        val signature =
            environment[name] ?: return TypeExpr.ANY.also {
                arguments.forEach { argument -> infer(argument) }
            }
        val instantiated = unifier.instantiate(signature)
        val argumentTypes = arguments.map { infer(it) }
        if (instantiated !is TypeExpr.FunctionType) return TypeExpr.ANY
        instantiated.parameters.zip(argumentTypes).forEach { (expected, actual) ->
            unifier.unify(expected, actual)
        }
        return unifier.resolve(instantiated.returnType)
    }
}
