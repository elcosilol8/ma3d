package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue

/** A module global after checking: name, static type and mutability. */
public data class GlobalInfo(
    public val name: String,
    public val type: RotType,
    public val mutable: Boolean,
    public val richType: TypeExpr? = null,
)

/** A user function signature after checking (annotations resolved, defaults applied). */
public data class FunctionSignature(
    public val name: String,
    public val parameterTypes: List<RotType>,
    public val returnType: RotType,
    public val parameterNames: List<String> = emptyList(),
    public val richParameterTypes: List<TypeExpr> = emptyList(),
    public val richReturnType: TypeExpr = TypeExpr.ANY,
    public val defaults: List<Expr?> = emptyList(),
    public val typeParameters: List<String> = emptyList(),
    public val isGenerator: Boolean = false,
    public val isSuspend: Boolean = false,
) {
    public val requiredArgs: Int
        get() =
            defaults.count { it == null }.let {
                if (defaults.isEmpty()) parameterTypes.size else it
            }

    public fun render(): String {
        val typeParams =
            if (typeParameters.isEmpty()) {
                ""
            } else {
                "<${typeParameters.joinToString(", ")}>"
            }
        val params =
            parameterNames.indices.joinToString(", ") { index ->
                val type = richParameterTypes.getOrNull(index)?.render() ?: "Any"
                val default = if (defaults.getOrNull(index) != null) " = ..." else ""
                "${parameterNames[index]}: $type$default"
            }
        val prefix = if (isSuspend) "suspend fn" else "fn"
        return "$prefix $name$typeParams($params) -> ${richReturnType.render()}"
    }
}

/** Checker output consumed by the bytecode compiler. */
internal class CheckedProgram(
    val program: Program,
    val globals: List<GlobalInfo>,
    val functions: Map<String, FunctionSignature>,
    /** Inferred/declared rich type of each local declaration, for runtime store checks. */
    val declareTypes: Map<Stmt.Declare, TypeExpr>,
    /** Synthesised hidden functions for lambdas, in creation order. */
    val lambdaFunctions: List<FunctionDecl>,
    /** Hidden function name for each lambda expression. */
    val lambdaNames: Map<Expr.Lambda, String>,
    /** Capture names (in hidden-parameter order) for each lambda. */
    val lambdaCaptures: Map<Expr.Lambda, List<String>>,
    var warnings: List<ScriptError>,
)

/** Checker result: the checked program, or every diagnostic found (capped). */
internal sealed interface CheckResult {
    class Ok(
        val checked: CheckedProgram,
    ) : CheckResult

    class Failed(
        val errors: List<ScriptError>,
    ) : CheckResult
}

/** True when [statements] contain a `yield` belonging to this function (not a nested lambda). */
internal fun containsYield(statements: List<Stmt>): Boolean {
    for (statement in statements) {
        val found =
            when (statement) {
                is Stmt.Yield -> true
                is Stmt.If -> containsYield(statement.thenBody) || containsYield(statement.elseBody)
                is Stmt.While -> containsYield(statement.body)
                is Stmt.DoWhile -> containsYield(statement.body)
                is Stmt.For -> containsYield(statement.body)
                is Stmt.Block -> containsYield(statement.body)
                is Stmt.TryCatch -> containsYield(statement.body) || containsYield(statement.catchBody)
                is Stmt.Match -> statement.branches.any { containsYield(it.body) }
                else -> false
            }
        if (found) return true
    }
    return false
}

/** True when a statement list definitely returns/throws on every path. */
internal fun guaranteesExit(statements: List<Stmt>): Boolean {
    val last = statements.lastOrNull() ?: return false
    return when (last) {
        is Stmt.Return -> true
        is Stmt.Throw -> true
        is Stmt.If ->
            last.elseBody.isNotEmpty() &&
                guaranteesExit(last.thenBody) &&
                guaranteesExit(last.elseBody)
        is Stmt.Block -> guaranteesExit(last.body)
        is Stmt.TryCatch -> guaranteesExit(last.body) && guaranteesExit(last.catchBody)
        is Stmt.Match ->
            last.branches.isNotEmpty() &&
                last.branches.all { guaranteesExit(it.body) } &&
                last.branches.any {
                    it.pattern is Pattern.Wildcard || it.pattern is Pattern.Binding
                }
        else -> false
    }
}

/**
 * Static checker for Rotlang.
 *
 * Checks: undeclared variables, assignment to immutable `let`/parameters/loop
 * variables/captures, duplicate declarations, operand types, Bool conditions,
 * call arity (including defaults and named arguments) and argument types for
 * user functions (with generic inference), host functions and builtins,
 * return-type compatibility and inference, guaranteed return for annotated
 * non-Unit functions, `break`/`continue`/`return`/`yield` placement,
 * suspend-context rules (suspend calls and suspension intrinsics only
 * inside suspend functions/lambdas; suspend lambdas never enter
 * higher-order builtins), unknown
 * type names, constant default values, match pattern compatibility, and
 * index/field assignment targets. `Any` defers the corresponding check to
 * the VM. Warnings (unused locals/parameters, shadowing, unreachable code,
 * constant conditions, non-exhaustive match) are reported separately and do
 * not fail compilation.
 */
internal class Checker(
    private val program: Program,
    private val host: HostRegistry,
) {
    private class Symbol(
        val type: TypeExpr,
        val mutable: Boolean,
        val span: SourceSpan,
        val kind: String,
    ) {
        var used: Boolean = false
    }

    private class Scope(
        val symbols: MutableMap<String, Symbol> = mutableMapOf(),
    )

    private val errors: MutableList<ScriptError> = mutableListOf()
    private val warnings: MutableList<ScriptError> = mutableListOf()
    private val globals: MutableList<GlobalInfo> = mutableListOf()
    private val functionSignatures: MutableMap<String, FunctionSignature> = mutableMapOf()
    private var loopDepth: Int = 0
    private var currentReturnType: TypeExpr? = null
    private var currentFunctionName: String = ""
    private var currentTypeParameters: Set<String> = emptySet()
    private var inGenerator: Boolean = false
    private var inSuspendContext: Boolean = false
    private var returnTypesSeen: MutableList<TypeExpr> = mutableListOf()
    private var yieldTypesSeen: MutableList<TypeExpr> = mutableListOf()
    private val declareTypes: MutableMap<Stmt.Declare, TypeExpr> =
        java.util.IdentityHashMap()
    private val lambdaFunctions: MutableList<FunctionDecl> = mutableListOf()
    private val lambdaNames: MutableMap<Expr.Lambda, String> = java.util.IdentityHashMap()
    private val lambdaCaptures: MutableMap<Expr.Lambda, List<String>> =
        java.util.IdentityHashMap()
    private var lambdaCounter: Int = 0

    /** Kotlin-style type declarations (data/sealed/enum/object) by name. */
    private val declaredTypes: Map<String, TypeDecl> =
        program.types.associateBy { it.name }

    /**
     * Assignability with declared types: a data/sealed/enum/object value is
     * a tagged map, variants fit their sealed parent, and a plain Map fits a
     * declared type (the runtime tag is checked by `is`/`when`).
     */
    private fun assignable(
        actual: TypeExpr,
        expected: TypeExpr,
    ): Boolean {
        if (isAssignableRich(actual, expected)) return true
        val actualName =
            (actual as? TypeExpr.Named)?.name
                ?: (actual as? TypeExpr.Generic)?.name
        val expectedName =
            (expected as? TypeExpr.Named)?.name
                ?: (expected as? TypeExpr.Generic)?.name
        if (actualName != null && expectedName != null) {
            if (declaredTypes[actualName]?.supertype == expectedName) return true
            if (actualName in declaredTypes && expectedName == "Map") return true
            if (actualName == "Map" && expectedName in declaredTypes) return true
        }
        if (actual is TypeExpr.Generic &&
            expected is TypeExpr.Generic &&
            actual.name == expected.name &&
            actual.arguments.size == expected.arguments.size
        ) {
            return actual.arguments
                .zip(expected.arguments)
                .all { (a, e) -> assignable(a, e) }
        }
        if (actual is TypeExpr.FunctionType &&
            expected is TypeExpr.FunctionType &&
            actual.parameters.size == expected.parameters.size
        ) {
            val paramsOk =
                actual.parameters
                    .zip(expected.parameters)
                    .all { (a, e) -> assignable(e, a) }
            return paramsOk && assignable(actual.returnType, expected.returnType)
        }
        if (expected is TypeExpr.Nullable) return assignable(actual, expected.inner)
        if (expected is TypeExpr.Union) {
            return expected.members.any { assignable(actual, it) }
        }
        if (actual is TypeExpr.Union) {
            return actual.members.all { assignable(it, expected) }
        }
        return false
    }

    fun check(): CheckResult {
        collectFunctions()
        collectGlobals()
        checkInitializer()
        for (function in program.functions) checkFunction(function)
        return if (errors.isEmpty()) {
            CheckResult.Ok(
                CheckedProgram(
                    program,
                    globals.toList(),
                    functionSignatures.toMap(),
                    declareTypes,
                    lambdaFunctions.toList(),
                    lambdaNames,
                    lambdaCaptures,
                    warnings.toList(),
                ),
            )
        } else {
            CheckResult.Failed(errors.take(MAX_ERRORS))
        }
    }

    private fun error(
        message: String,
        span: SourceSpan,
    ) {
        if (errors.size < MAX_ERRORS) {
            errors += ScriptError(ErrorKind.CHECK, message, span)
        }
    }

    private fun warn(
        message: String,
        span: SourceSpan,
    ) {
        if (warnings.size < MAX_ERRORS && !message.startsWith("Unused variable '\$")) {
            warnings += ScriptError(ErrorKind.CHECK, message, span)
        }
    }

    // -- collection -----------------------------------------------------------

    private fun validateType(
        type: TypeExpr,
        span: SourceSpan,
        typeParameters: Set<String>,
    ) {
        when (type) {
            is TypeExpr.Named -> {
                if (type.name !in KNOWN_TYPE_NAMES &&
                    type.name !in typeParameters &&
                    type.name !in declaredTypes
                ) {
                    error(
                        "Unknown type '${type.name}'" +
                            didYouMean(
                                type.name,
                                KNOWN_TYPE_NAMES + declaredTypes.keys + typeParameters,
                            ) +
                            " (known: Int, Float, Bool, String, Unit, " +
                            "List, Map, Null, Function, Any" +
                            if (typeParameters.isEmpty()) {
                                ")"
                            } else {
                                "; type parameters: ${typeParameters.joinToString(", ")})"
                            },
                        span,
                    )
                }
            }
            is TypeExpr.Generic -> {
                if (type.name in declaredTypes) {
                    type.arguments.forEach { validateType(it, span, typeParameters) }
                    return
                }
                if (type.name != "List" && type.name != "Map") {
                    error("Type '${type.name}' does not take type arguments", span)
                }
                val expected = if (type.name == "List") 1 else 2
                if (type.arguments.size != expected) {
                    error(
                        "Type '${type.name}' expects $expected type argument(s), got ${type.arguments.size}",
                        span,
                    )
                }
                if (type.name == "Map" &&
                    type.arguments.firstOrNull() != TypeExpr.STRING &&
                    type.arguments.firstOrNull() != TypeExpr.ANY
                ) {
                    error("Map keys must be String, got ${type.arguments.firstOrNull()?.render()}", span)
                }
                type.arguments.forEach { validateType(it, span, typeParameters) }
            }
            is TypeExpr.Nullable -> validateType(type.inner, span, typeParameters)
            is TypeExpr.Union -> type.members.forEach { validateType(it, span, typeParameters) }
            is TypeExpr.FunctionType -> {
                type.parameters.forEach { validateType(it, span, typeParameters) }
                validateType(type.returnType, span, typeParameters)
            }
            is TypeExpr.Variable -> {
                if (type.name !in typeParameters) {
                    error(
                        "Type variable '${type.name}' is not declared " +
                            "(declare it as fn name<${type.name}>(...))",
                        span,
                    )
                }
            }
        }
    }

    private fun collectFunctions() {
        for (function in program.functions) {
            if (function.name in functionSignatures) {
                error("Duplicate function '${function.name}'", function.span)
                continue
            }
            val typeParameters = function.typeParameters.toSet()
            if (typeParameters.size != function.typeParameters.size) {
                error("Duplicate type parameter in function '${function.name}'", function.span)
            }
            validateFunctionParameters(function, typeParameters)
            function.richReturnType?.let { validateType(it, function.span, typeParameters) }
            val generator = containsYield(function.body)
            functionSignatures[function.name] = validateAndBuildFunctionSignature(function, generator)
        }
    }

    private fun validateFunctionParameters(
        function: FunctionDecl,
        typeParameters: Set<String>,
    ) {
        val seen = mutableSetOf<String>()
        for (parameter in function.parameters) {
            if (!seen.add(parameter.name)) {
                error(
                    "Duplicate parameter '${parameter.name}' in function '${function.name}'",
                    parameter.span,
                )
            }
            parameter.richType?.let { validateType(it, parameter.span, typeParameters) }
            parameter.defaultValue?.let { default ->
                if (!isConstantExpr(default)) {
                    error(
                        "Default value for parameter '${parameter.name}' must be a constant expression",
                        parameter.span,
                    )
                }
            }
        }
    }

    private fun validateAndBuildFunctionSignature(
        function: FunctionDecl,
        generator: Boolean,
    ): FunctionSignature {
        if (generator && function.suspend) {
            error(
                "Function '${function.name}' cannot be both a generator ('yield') " +
                    "and 'suspend'; use a channel with async/launch for streamed values",
                function.span,
            )
        }
        if (generator && function.richReturnType != null) {
            val declared = function.richReturnType
            val ok =
                declared == TypeExpr.ANY ||
                    (declared is TypeExpr.Generic && declared.name == "List") ||
                    declared == TypeExpr.Named("List")
            if (!ok) {
                error(
                    "Generator function '${function.name}' must declare a List return type, " +
                        "got ${declared.render()}",
                    function.span,
                )
            }
        }
        return FunctionSignature(
            name = function.name,
            parameterTypes =
                function.parameters.map {
                    (it.richType ?: TypeExpr.ANY).erased()
                },
            returnType =
                when {
                    generator -> RotType.LIST
                    function.richReturnType != null -> function.richReturnType.erased()
                    else -> RotType.ANY
                },
            parameterNames = function.parameters.map { it.name },
            richParameterTypes = function.parameters.map { it.richType ?: TypeExpr.ANY },
            richReturnType =
                when {
                    generator -> function.richReturnType ?: TypeExpr.listOf(TypeExpr.ANY)
                    function.richReturnType != null -> function.richReturnType
                    else -> TypeExpr.ANY
                },
            defaults = function.parameters.map { it.defaultValue },
            typeParameters = function.typeParameters,
            isGenerator = generator,
            isSuspend = function.suspend,
        )
    }

    private fun collectGlobals() {
        for (statement in program.body) {
            if (statement is Stmt.Declare) {
                statement.richType?.let { validateType(it, statement.span, emptySet()) }
                if (globals.any { it.name == statement.name }) {
                    error("Duplicate global '${statement.name}'", statement.span)
                } else if (statement.name in functionSignatures) {
                    error(
                        "Global '${statement.name}' collides with a function of the same name",
                        statement.span,
                    )
                } else {
                    globals +=
                        GlobalInfo(
                            statement.name,
                            (statement.richType ?: TypeExpr.ANY).erased(),
                            statement.mutable,
                            statement.richType,
                        )
                }
            }
        }
    }

    private fun globalScope(): Scope {
        val scope = Scope()
        for (global in globals) {
            scope.symbols[global.name] =
                Symbol(
                    global.richType ?: TypeExpr.ANY,
                    global.mutable,
                    SourceSpan(1, 1, 0, 0),
                    "global",
                )
        }
        return scope
    }

    // -- scopes ---------------------------------------------------------------

    private fun lookup(
        name: String,
        scopes: List<Scope>,
    ): Symbol? {
        for (scope in scopes.asReversed()) {
            scope.symbols[name]?.let { return it }
        }
        return null
    }

    private fun closeScope(scope: Scope) {
        for ((name, symbol) in scope.symbols) {
            if (!symbol.used &&
                !name.startsWith("$") &&
                !name.startsWith("_") &&
                name != "this" &&
                name != "it"
            ) {
                when (symbol.kind) {
                    "local" -> warn("Unused variable '$name'", symbol.span)
                    "parameter" -> warn("Unused parameter '$name'", symbol.span)
                }
            }
        }
    }

    private fun checkBlock(
        statements: List<Stmt>,
        scopes: List<Scope>,
    ) {
        val inner = Scope()
        var all = scopes + inner
        var unreachableWarned = false
        var exited = false
        for (statement in statements) {
            if (exited && !unreachableWarned) {
                warn("Unreachable code after return/break/continue/throw", statement.span)
                unreachableWarned = true
            }
            checkStatement(statement, all)
            if (statement is Stmt.Return ||
                statement is Stmt.Break ||
                statement is Stmt.Continue ||
                statement is Stmt.Throw
            ) {
                exited = true
            }
            // Early-exit narrowing: after `if (x == null) { return }` (or
            // throw/break/continue, or the mirrored else-exit), x is known
            // non-null for the rest of the block. Same for `x is T` guards
            // whose negative branch exits.
            guardExitNarrowing(statement)?.let { (condition, positive) ->
                all = narrowedScopes(all, condition, positive)
            }
        }
        closeScope(inner)
    }

    /**
     * When [statement] is an if whose one branch always exits and the other
     * is empty, returns the condition and the polarity that holds after it.
     */
    private fun guardExitNarrowing(statement: Stmt): Pair<Expr, Boolean>? {
        if (statement !is Stmt.If) return null
        val thenExits = guaranteesExit(statement.thenBody)
        val elseExits =
            statement.elseBody.isNotEmpty() && guaranteesExit(statement.elseBody)
        return when {
            thenExits && statement.elseBody.isEmpty() -> statement.condition to false
            elseExits && !thenExits -> statement.condition to true
            else -> null
        }
    }

    // -- initializer and functions ---------------------------------------------

    private fun checkInitializer() {
        val scope = Scope()
        currentReturnType = null
        currentFunctionName = "<init>"
        inGenerator = false
        inSuspendContext = false
        for (statement in program.body) {
            if (statement is Stmt.Declare) {
                val initType = checkExprExpected(statement.initializer, listOf(scope), statement.richType)
                val declared = statement.richType ?: initType
                if (!assignable(initType, declared)) {
                    error(
                        "Global '${statement.name}' declared as ${declared.render()} " +
                            "but initialized with ${initType.render()}",
                        statement.span,
                    )
                }
                declareTypes[statement] = declared
                val index = globals.indexOfFirst { it.name == statement.name }
                if (index >= 0) {
                    globals[index] =
                        GlobalInfo(
                            statement.name,
                            declared.erased(),
                            statement.mutable,
                            declared,
                        )
                }
                if (statement.name !in scope.symbols) {
                    scope.symbols[statement.name] =
                        Symbol(declared, statement.mutable, statement.span, "global")
                }
            } else {
                checkStatement(statement, listOf(scope))
            }
        }
    }

    private fun checkFunction(function: FunctionDecl) {
        val signature = functionSignatures[function.name] ?: return
        val params = Scope()
        function.parameters.forEachIndexed { index, parameter ->
            params.symbols[parameter.name] =
                Symbol(
                    signature.richParameterTypes[index],
                    mutable = false,
                    parameter.span,
                    "parameter",
                )
        }
        val savedReturn = currentReturnType
        val savedName = currentFunctionName
        val savedTypeParams = currentTypeParameters
        val savedGenerator = inGenerator
        val savedSuspend = inSuspendContext
        val savedReturns = returnTypesSeen
        val savedYields = yieldTypesSeen
        val savedLoop = loopDepth
        currentReturnType = function.richReturnType
        currentFunctionName = function.name
        currentTypeParameters = function.typeParameters.toSet()
        inGenerator = signature.isGenerator
        inSuspendContext = function.suspend
        returnTypesSeen = mutableListOf()
        yieldTypesSeen = mutableListOf()
        loopDepth = 0
        checkBlock(function.body, listOf(globalScope(), params))
        closeScope(params)
        val declaredReturn = function.richReturnType
        if (!signature.isGenerator &&
            declaredReturn != null &&
            declaredReturn != TypeExpr.UNIT &&
            declaredReturn != TypeExpr.ANY &&
            !guaranteesExit(function.body)
        ) {
            error(
                "Function '${function.name}' declares return ${declaredReturn.render()} " +
                    "but may finish without returning a value",
                function.span,
            )
        }
        // Finalise inferred return type for unannotated functions and the
        // element type for generators.
        val inferred =
            when {
                signature.isGenerator -> {
                    val element =
                        yieldTypesSeen.fold<TypeExpr, TypeExpr?>(null) { acc, type ->
                            if (acc == null) type else TypeExpr.join(acc, type)
                        } ?: TypeExpr.ANY
                    function.richReturnType ?: TypeExpr.listOf(element)
                }
                declaredReturn != null -> declaredReturn
                returnTypesSeen.isEmpty() -> TypeExpr.UNIT
                else -> {
                    var joined = returnTypesSeen.reduce { a, b -> TypeExpr.join(a, b) }
                    if (!guaranteesExit(function.body)) {
                        joined = TypeExpr.unionOf(listOf(joined, TypeExpr.UNIT))
                    }
                    joined
                }
            }
        functionSignatures[function.name] =
            signature.copy(
                returnType = inferred.erased(),
                richReturnType = inferred,
            )
        currentReturnType = savedReturn
        currentFunctionName = savedName
        currentTypeParameters = savedTypeParams
        inGenerator = savedGenerator
        inSuspendContext = savedSuspend
        returnTypesSeen = savedReturns
        yieldTypesSeen = savedYields
        loopDepth = savedLoop
    }

    // -- statements -------------------------------------------------------------

    private fun checkCondition(
        condition: Expr,
        scopes: List<Scope>,
        construct: String,
    ) {
        val type = checkExpr(condition, scopes)
        if (type != TypeExpr.BOOL && type != TypeExpr.ANY) {
            error("'$construct' condition must be Bool, got ${type.render()}", condition.span)
        }
        if (condition is Expr.Literal && condition.value is RotValue.BoolValue) {
            warn("Constant '$construct' condition", condition.span)
        }
    }

    /** Type narrowings implied by [condition] being true (or false when [positive] is false). */
    private fun narrowings(
        condition: Expr,
        positive: Boolean,
    ): Map<String, TypeExpr> =
        when (condition) {
            is Expr.IsType -> {
                val variable = condition.target as? Expr.Variable
                if (variable != null && positive) {
                    mapOf(variable.name to condition.type)
                } else {
                    emptyMap()
                }
            }
            is Expr.Binary ->
                when {
                    condition.op == BinaryOp.EQ || condition.op == BinaryOp.NE -> {
                        val isNullCheck =
                            (condition.right as? Expr.Literal)?.value == RotValue.NullValue ||
                                (condition.left as? Expr.Literal)?.value == RotValue.NullValue
                        val variable =
                            (condition.left as? Expr.Variable)
                                ?: (condition.right as? Expr.Variable)
                        if (isNullCheck && variable != null) {
                            val meansNull = (condition.op == BinaryOp.EQ) == positive
                            if (meansNull) {
                                mapOf(variable.name to TypeExpr.NULL)
                            } else {
                                // Non-null: marker handled by caller via removeNullable.
                                mapOf(variable.name to NON_NULL_MARKER)
                            }
                        } else {
                            emptyMap()
                        }
                    }
                    condition.op == BinaryOp.AND && positive ->
                        narrowings(condition.left, true) + narrowings(condition.right, true)
                    condition.op == BinaryOp.OR && !positive ->
                        narrowings(condition.left, false) + narrowings(condition.right, false)
                    else -> emptyMap()
                }
            is Expr.Unary ->
                if (condition.op == UnaryOp.NOT) {
                    narrowings(condition.operand, !positive)
                } else {
                    emptyMap()
                }
            else -> emptyMap()
        }

    private fun narrowedScopes(
        scopes: List<Scope>,
        condition: Expr,
        positive: Boolean,
    ): List<Scope> {
        val narrow = narrowings(condition, positive)
        if (narrow.isEmpty()) return scopes
        val scope = Scope()
        for ((name, type) in narrow) {
            val existing = lookup(name, scopes) ?: continue
            val narrowed =
                if (type == NON_NULL_MARKER) {
                    when (val current = existing.type) {
                        is TypeExpr.Nullable -> current.inner
                        else -> current
                    }
                } else {
                    type
                }
            scope.symbols[name] = Symbol(narrowed, existing.mutable, existing.span, existing.kind)
            scope.symbols[name]?.used = true
            existing.used = true
        }
        return if (scope.symbols.isEmpty()) scopes else scopes + scope
    }

    private fun checkStatement(
        statement: Stmt,
        scopes: List<Scope>,
    ) {
        when (statement) {
            is Stmt.Declare -> {
                val initType =
                    checkExprExpected(statement.initializer, scopes, statement.richType)
                val declared = statement.richType ?: initType
                statement.richType?.let { validateType(it, statement.span, currentTypeParameters) }
                if (!assignable(initType, declared)) {
                    error(
                        "Variable '${statement.name}' declared as ${declared.render()} " +
                            "but initialized with ${initType.render()}",
                        statement.span,
                    )
                }
                declareTypes[statement] = declared
                val scope = scopes.last()
                if (statement.name in scope.symbols) {
                    error("Duplicate declaration of '${statement.name}' in this scope", statement.span)
                } else {
                    if (scopes.dropLast(1).any { statement.name in it.symbols } &&
                        !statement.name.startsWith("$")
                    ) {
                        warn(
                            "Declaration of '${statement.name}' shadows an outer variable",
                            statement.span,
                        )
                    }
                    scope.symbols[statement.name] =
                        Symbol(declared, statement.mutable, statement.span, "local")
                }
            }
            is Stmt.Assign -> {
                val symbol = lookup(statement.name, scopes)
                val valueType = checkExprExpected(statement.value, scopes, symbol?.type)
                when {
                    symbol == null ->
                        error("Assignment to undeclared variable '${statement.name}'", statement.span)
                    !symbol.mutable ->
                        error(
                            "Cannot assign to immutable '${statement.name}' " +
                                "(declared with let, a parameter, or a captured value)",
                            statement.span,
                        )
                    !assignable(valueType, symbol.type) ->
                        error(
                            "Cannot assign ${valueType.render()} to '${statement.name}' of type " +
                                symbol.type.render(),
                            statement.span,
                        )
                    else -> symbol.used = true
                }
            }
            is Stmt.AssignIndex -> {
                val symbol = lookup(statement.name, scopes)
                val indexType = checkExpr(statement.index, scopes)
                val valueType = checkExpr(statement.value, scopes)
                if (symbol == null) {
                    error("Assignment to undeclared variable '${statement.name}'", statement.span)
                } else {
                    symbol.used = true
                    if (!symbol.mutable) {
                        error(
                            "Cannot update '${statement.name}[...]' because '${statement.name}' " +
                                "is immutable (declare it with var)",
                            statement.span,
                        )
                    }
                    val container = symbol.type
                    when {
                        container is TypeExpr.Generic && container.name == "List" -> {
                            if (indexType != TypeExpr.INT && indexType != TypeExpr.ANY) {
                                error("List index must be Int, got ${indexType.render()}", statement.index.span)
                            }
                            val element = container.arguments.firstOrNull() ?: TypeExpr.ANY
                            if (!assignable(valueType, element)) {
                                error(
                                    "Cannot store ${valueType.render()} in ${container.render()}",
                                    statement.span,
                                )
                            }
                        }
                        container is TypeExpr.Generic && container.name == "Map" -> {
                            if (indexType != TypeExpr.STRING && indexType != TypeExpr.ANY) {
                                error("Map key must be String, got ${indexType.render()}", statement.index.span)
                            }
                            val element = container.arguments.getOrNull(1) ?: TypeExpr.ANY
                            if (!assignable(valueType, element)) {
                                error(
                                    "Cannot store ${valueType.render()} in ${container.render()}",
                                    statement.span,
                                )
                            }
                        }
                        container == TypeExpr.ANY -> Unit
                        else ->
                            error(
                                "Index assignment needs a List or Map, got ${container.render()}",
                                statement.span,
                            )
                    }
                }
            }
            is Stmt.AssignField -> {
                val symbol = lookup(statement.name, scopes)
                val valueType = checkExpr(statement.value, scopes)
                if (symbol == null) {
                    error("Assignment to undeclared variable '${statement.name}'", statement.span)
                } else {
                    symbol.used = true
                    if (!symbol.mutable) {
                        error(
                            "Cannot update '${statement.name}.${statement.field}' because " +
                                "'${statement.name}' is immutable (declare it with var)",
                            statement.span,
                        )
                    }
                    val container = symbol.type
                    if (container is TypeExpr.Generic && container.name == "Map") {
                        val element = container.arguments.getOrNull(1) ?: TypeExpr.ANY
                        if (!assignable(valueType, element)) {
                            error(
                                "Cannot store ${valueType.render()} in ${container.render()}",
                                statement.span,
                            )
                        }
                    } else if (container != TypeExpr.ANY &&
                        container != TypeExpr.Named("Map") &&
                        !(container is TypeExpr.Named && container.name in declaredTypes) &&
                        !(container is TypeExpr.Generic && container.name in declaredTypes)
                    ) {
                        error(
                            "Field assignment needs a Map, got ${container.render()}",
                            statement.span,
                        )
                    }
                }
            }
            is Stmt.Expression -> {
                checkExpr(statement.expr, scopes)
                if (statement.expr is Expr.Literal ||
                    statement.expr is Expr.Variable ||
                    statement.expr is Expr.Binary ||
                    statement.expr is Expr.Unary
                ) {
                    warn("Expression statement has no effect", statement.span)
                }
            }
            is Stmt.If -> {
                checkCondition(statement.condition, scopes, "if")
                checkBlock(statement.thenBody, narrowedScopes(scopes, statement.condition, true))
                if (statement.elseBody.isNotEmpty()) {
                    checkBlock(statement.elseBody, narrowedScopes(scopes, statement.condition, false))
                }
            }
            is Stmt.While -> {
                checkCondition(statement.condition, scopes, "while")
                loopDepth++
                checkBlock(statement.body, narrowedScopes(scopes, statement.condition, true))
                loopDepth--
            }
            is Stmt.DoWhile -> {
                loopDepth++
                checkBlock(statement.body, scopes)
                loopDepth--
                checkCondition(statement.condition, scopes, "while")
            }
            is Stmt.For -> {
                val iterableType = checkExpr(statement.iterable, scopes)
                val elementType =
                    when {
                        statement.iterable is Expr.Range -> TypeExpr.INT
                        iterableType is TypeExpr.Generic && iterableType.name == "List" ->
                            iterableType.arguments.firstOrNull() ?: TypeExpr.ANY
                        iterableType is TypeExpr.Generic && iterableType.name == "Map" -> TypeExpr.STRING
                        iterableType == TypeExpr.STRING -> TypeExpr.STRING
                        iterableType == TypeExpr.ANY ||
                            iterableType == TypeExpr.Named("List") ||
                            iterableType == TypeExpr.Named("Map") -> TypeExpr.ANY
                        else -> {
                            error(
                                "'for' can only iterate a List, Map, String or range, got " +
                                    iterableType.render(),
                                statement.iterable.span,
                            )
                            TypeExpr.ANY
                        }
                    }
                loopDepth++
                val loopScope = Scope()
                loopScope.symbols[statement.name] =
                    Symbol(elementType, mutable = false, statement.span, "loop")
                checkBlock(statement.body, scopes + loopScope)
                loopDepth--
            }
            is Stmt.Return -> {
                val expected = currentReturnType
                if (currentFunctionName == "<init>" && expected == null) {
                    error("'return' is only allowed inside a function", statement.span)
                    statement.value?.let { checkExpr(it, scopes) }
                } else if (statement.value == null) {
                    if (expected != null && expected != TypeExpr.UNIT && expected != TypeExpr.ANY) {
                        error(
                            "Function '$currentFunctionName' must return ${expected.render()}, " +
                                "but this 'return' has no value",
                            statement.span,
                        )
                    }
                    returnTypesSeen += TypeExpr.UNIT
                } else {
                    val actual = checkExprExpected(statement.value, scopes, expected)
                    returnTypesSeen += actual
                    if (inGenerator) {
                        error(
                            "Generator function '$currentFunctionName' cannot return a value; " +
                                "use 'yield'",
                            statement.span,
                        )
                    } else if (expected != null && !assignable(actual, expected)) {
                        error(
                            "Function '$currentFunctionName' declares return ${expected.render()} " +
                                "but returns ${actual.render()}",
                            statement.span,
                        )
                    }
                }
            }
            is Stmt.Break -> if (loopDepth == 0) error("'break' outside of a loop", statement.span)
            is Stmt.Continue -> if (loopDepth == 0) error("'continue' outside of a loop", statement.span)
            is Stmt.Block -> checkBlock(statement.body, scopes)
            is Stmt.TryCatch -> {
                checkBlock(statement.body, scopes)
                val catchScope = Scope()
                if (statement.catchName != null) {
                    catchScope.symbols[statement.catchName] =
                        Symbol(TypeExpr.ANY, mutable = false, statement.span, "catch")
                }
                checkBlock(statement.catchBody, scopes + catchScope)
            }
            is Stmt.Throw -> checkExpr(statement.value, scopes)
            is Stmt.Yield -> {
                val type = checkExpr(statement.value, scopes)
                if (currentFunctionName == "<init>") {
                    error("'yield' is only allowed inside a function", statement.span)
                } else if (!inGenerator) {
                    // containsYield should have marked the function; a lambda
                    // boundary resets it, so this is a genuine misuse.
                    error("'yield' is only allowed directly inside a generator function", statement.span)
                }
                yieldTypesSeen += type
            }
            is Stmt.Match -> checkMatch(statement.subject, statement.branches, scopes, statement.span)
        }
    }

    private fun checkPattern(
        pattern: Pattern,
        subjectType: TypeExpr,
    ) {
        when (pattern) {
            is Pattern.Literal -> {
                val literalType = literalType(pattern.value)
                if (subjectType != TypeExpr.ANY &&
                    literalType != TypeExpr.ANY &&
                    !assignable(literalType, subjectType) &&
                    !assignable(subjectType, literalType)
                ) {
                    warn(
                        "Match pattern ${pattern.value} of type ${literalType.render()} can never " +
                            "match a ${subjectType.render()}",
                        pattern.span,
                    )
                }
            }
            is Pattern.Range -> {
                if (subjectType != TypeExpr.INT && subjectType != TypeExpr.ANY) {
                    warn(
                        "Range pattern can never match a ${subjectType.render()}",
                        pattern.span,
                    )
                }
            }
            is Pattern.Binding ->
                pattern.type?.let {
                    validateType(it, pattern.span, currentTypeParameters)
                }
            is Pattern.TypePattern -> validateType(pattern.type, pattern.span, currentTypeParameters)
            is Pattern.Or -> pattern.alternatives.forEach { checkPattern(it, subjectType) }
            is Pattern.Wildcard -> Unit
        }
    }

    /**
     * True when branches cover every variant of a sealed type (`is Circle`,
     * `is Square`, ...) or every entry of an enum (`Kind.BAT`, ...), so no
     * `else` is needed — Kotlin's exhaustive `when` over sealed/enum.
     */
    private fun sealedOrEnumExhaustive(branches: List<Expr.MatchBranch>): Boolean {
        val unguarded = branches.filter { it.guard == null }
        val typePatterns =
            unguarded
                .flatMap { branch ->
                    when (val pattern = branch.pattern) {
                        is Pattern.TypePattern -> listOf(pattern.type)
                        is Pattern.Binding -> listOfNotNull(pattern.type)
                        is Pattern.Or ->
                            pattern.alternatives
                                .filterIsInstance<Pattern.TypePattern>()
                                .map { it.type }
                        else -> emptyList()
                    }
                }.mapNotNull { (it as? TypeExpr.Named)?.name }
                .toSet()
        val sealedCovered =
            declaredTypes.values.any { decl ->
                (
                    decl.kind == TypeDeclKind.SEALED_CLASS ||
                        decl.kind == TypeDeclKind.SEALED_INTERFACE
                ) &&
                    decl.variants.isNotEmpty() &&
                    typePatterns.containsAll(decl.variants)
            }
        if (sealedCovered) return true
        val enumLiterals =
            unguarded.mapNotNull { branch ->
                val value = (branch.pattern as? Pattern.Literal)?.value as? RotValue.MapValue
                val type = (value?.entries?.get("type") as? RotValue.StringValue)?.value
                val entry = (value?.entries?.get("name") as? RotValue.StringValue)?.value
                if (type != null && entry != null) type to entry else null
            }
        return declaredTypes.values.any { decl ->
            decl.kind == TypeDeclKind.ENUM_CLASS &&
                decl.enumEntries.isNotEmpty() &&
                decl.enumEntries.all { entry -> (decl.name to entry) in enumLiterals }
        }
    }

    @Suppress("CyclomaticComplexMethod") // exhaustive match-branch dispatch
    private fun checkMatch(
        subject: Expr,
        branches: List<Expr.MatchBranch>,
        scopes: List<Scope>,
        span: SourceSpan,
    ): TypeExpr {
        val subjectType = checkExpr(subject, scopes)
        var result: TypeExpr? = null
        var exhaustive = false
        val seenLiterals = mutableSetOf<String>()
        var catchAllSeen = false
        for (branch in branches) {
            if (catchAllSeen) {
                warn("Unreachable when branch after a catch-all branch", branch.span)
            }
            val literalKey =
                (branch.pattern as? Pattern.Literal)?.let {
                    dev.ma3d.rotlang.RotValues
                        .debug(it.value)
                }
            if (literalKey != null && branch.guard == null) {
                if (!seenLiterals.add(literalKey)) {
                    warn("Duplicate when branch for $literalKey", branch.span)
                }
            }
            if (isCatchAll(branch.pattern) && branch.guard == null) catchAllSeen = true
            checkPattern(branch.pattern, subjectType)
            if (isCatchAll(branch.pattern) && branch.guard == null) exhaustive = true
            val branchScope = Scope()
            patternBinding(branch.pattern, subjectType, branch.span)?.let { (name, type) ->
                branchScope.symbols[name] = Symbol(type, mutable = false, branch.span, "match")
            }
            val branchScopes = scopes + branchScope
            branch.guard?.let { guard ->
                val guardType = checkExpr(guard, branchScopes)
                if (guardType != TypeExpr.BOOL && guardType != TypeExpr.ANY) {
                    error("Match guard must be Bool, got ${guardType.render()}", guard.span)
                }
            }
            if (branch.value != null) {
                val valueType = checkExpr(branch.value, branchScopes)
                result = if (result == null) valueType else TypeExpr.join(result, valueType)
            }
            if (branch.body.isNotEmpty()) {
                checkBlock(branch.body, branchScopes)
            }
        }
        if (!exhaustive) {
            // Bool subjects with both literals are exhaustive without a catch-all.
            val literals =
                branches
                    .mapNotNull {
                        (it.pattern as? Pattern.Literal)?.value as? RotValue.BoolValue
                    }.map { it.value }
                    .toSet()
            val boolExhaustive =
                subjectType == TypeExpr.BOOL && literals == setOf(true, false)
            if (!boolExhaustive && !sealedOrEnumExhaustive(branches)) {
                val isValueWhen = branches.any { it.value != null }
                val closedSubject =
                    subjectType == TypeExpr.BOOL ||
                        (
                            subjectType is TypeExpr.Named &&
                                declaredTypes[subjectType.name]?.kind in
                                setOf(
                                    TypeDeclKind.SEALED_CLASS,
                                    TypeDeclKind.SEALED_INTERFACE,
                                    TypeDeclKind.ENUM_CLASS,
                                )
                        )
                if (isValueWhen && closedSubject) {
                    // A value-producing when over a closed type must cover
                    // every case: there is no value to fall back to.
                    error(
                        "when over ${subjectType.render()} is not exhaustive; " +
                            "cover every case or add an 'else' branch",
                        span,
                    )
                } else {
                    warn(
                        "when may not be exhaustive; add an 'else' branch " +
                            "(a non-matching subject throws)",
                        span,
                    )
                }
            }
        }
        return result ?: TypeExpr.UNIT
    }

    // -- expressions -------------------------------------------------------------

    /**
     * Checks [expr] with an expected type: a plain brace lambda in a
     * suspend function-type slot is checked as a suspend lambda, so
     * `val job: suspend () -> Unit = { delayTicks(1) }` works without
     * writing `suspend { }` explicitly.
     */
    private fun checkExprExpected(
        expr: Expr,
        scopes: List<Scope>,
        expected: TypeExpr?,
    ): TypeExpr =
        if (expr is Expr.Lambda &&
            expected is TypeExpr.FunctionType &&
            expected.suspend
        ) {
            checkLambda(expr, scopes, forceSuspend = true)
        } else {
            checkExpr(expr, scopes)
        }

    private fun requireSuspendContext(
        what: String,
        span: SourceSpan,
    ) {
        if (!inSuspendContext) {
            error(
                "$what is only allowed inside a suspend function or suspend lambda " +
                    "(mark the function 'suspend fun', or start it with launch { ... })",
                span,
            )
        }
    }

    /**
     * Checks a structured-concurrency intrinsic call (`launch`,
     * `delayTicks`, `await`, channels, ...). Only reached when no local,
     * user function, host function or builtin provides the name.
     */
    @Suppress("CyclomaticComplexMethod") // exhaustive intrinsic dispatch
    private fun checkIntrinsicCall(
        expr: Expr.Call,
        scopes: List<Scope>,
    ): TypeExpr {
        val intrinsic = SuspendIntrinsics.named(expr.name)!!
        // Named arguments resolve against the intrinsic's declared
        // parameter names, like every other call form in the language:
        // `delayTicks(ticks = 30)`, `send(channel = ch, value = msg)`,
        // `withTimeout(ticks = 90) { ... }`.
        val resolved =
            if (expr.argumentNames.any { it != null }) {
                resolveArguments(
                    expr.name,
                    intrinsic.parameterNames,
                    List(intrinsic.parameterNames.size) { null },
                    expr.arguments,
                    expr.argumentNames,
                    expr.span,
                )
            } else {
                null
            }
        if (expr.argumentNames.any { it != null } && resolved == null) {
            expr.arguments.forEach { checkExpr(it, scopes) }
            return TypeExpr.ANY
        }
        val arguments: List<Expr> = resolved?.filterNotNull() ?: expr.arguments
        if (arguments.size < intrinsic.minArgs ||
            arguments.size > intrinsic.maxArgs
        ) {
            val expected =
                if (intrinsic.minArgs == intrinsic.maxArgs) {
                    "${intrinsic.maxArgs}"
                } else {
                    "${intrinsic.minArgs}..${intrinsic.maxArgs}"
                }
            error(
                "Intrinsic '${expr.name}' expects $expected argument(s), " +
                    "got ${expr.arguments.size} (${intrinsic.signature})",
                expr.span,
            )
            expr.arguments.forEach { checkExpr(it, scopes) }
            return TypeExpr.ANY
        }
        if (intrinsic.suspendOnly) {
            requireSuspendContext("'${expr.name}'", expr.span)
        }

        fun intArg(index: Int) {
            val type = checkExpr(arguments[index], scopes)
            if (type != TypeExpr.INT && type != TypeExpr.ANY) {
                error(
                    "Argument ${index + 1} of '${expr.name}' expects Int, got ${type.render()}",
                    arguments[index].span,
                )
            }
        }

        fun suspendBlock(index: Int): TypeExpr {
            val argument = arguments[index]
            if (argument is Expr.Lambda) {
                val explicit = argument.parameters.filter { it.name != "it" }
                if (explicit.isNotEmpty()) {
                    error(
                        "The block passed to '${expr.name}' takes no parameters",
                        argument.span,
                    )
                }
                val type = checkLambda(argument, scopes, forceSuspend = true)
                return (type as? TypeExpr.FunctionType)?.returnType ?: TypeExpr.ANY
            }
            val type = checkExpr(argument, scopes)
            return when (type) {
                is TypeExpr.FunctionType -> {
                    if (type.parameters.isNotEmpty()) {
                        error(
                            "'${expr.name}' needs a zero-argument suspend block, " +
                                "got ${type.render()}",
                            argument.span,
                        )
                    }
                    type.returnType
                }
                TypeExpr.ANY, TypeExpr.Named("Function") -> TypeExpr.ANY
                else -> {
                    error(
                        "'${expr.name}' needs a suspend block, got ${type.render()}",
                        argument.span,
                    )
                    TypeExpr.ANY
                }
            }
        }

        return when (expr.name) {
            "launch", "async", "supervisorLaunch" -> {
                suspendBlock(0)
                TypeExpr.INT
            }
            "coroutineScope" -> suspendBlock(0)
            "withTimeout" -> {
                intArg(0)
                TypeExpr.nullable(suspendBlock(1))
            }
            "delayTicks" -> {
                intArg(0)
                TypeExpr.UNIT
            }
            "yieldNow" -> TypeExpr.UNIT
            "await" -> {
                intArg(0)
                TypeExpr.ANY
            }
            "awaitResult" -> {
                intArg(0)
                TypeExpr.mapOf(TypeExpr.ANY)
            }
            "joinAll" -> {
                val type = checkExpr(arguments[0], scopes)
                val ok =
                    type == TypeExpr.ANY ||
                        type == TypeExpr.Named("List") ||
                        (type is TypeExpr.Generic && type.name == "List")
                if (!ok) {
                    error(
                        "joinAll expects a List<Int> of task ids, got ${type.render()}",
                        expr.arguments[0].span,
                    )
                }
                TypeExpr.listOf(TypeExpr.ANY)
            }
            "cancelTask" -> {
                intArg(0)
                TypeExpr.BOOL
            }
            "currentTask" -> TypeExpr.INT
            "taskState" -> {
                intArg(0)
                TypeExpr.STRING
            }
            "channel" -> {
                intArg(0)
                TypeExpr.INT
            }
            "send" -> {
                intArg(0)
                checkExpr(arguments[1], scopes)
                TypeExpr.UNIT
            }
            "receive" -> {
                intArg(0)
                TypeExpr.ANY
            }
            "trySend" -> {
                intArg(0)
                checkExpr(arguments[1], scopes)
                TypeExpr.BOOL
            }
            "tryReceive" -> {
                intArg(0)
                TypeExpr.mapOf(TypeExpr.ANY)
            }
            "closeChannel" -> {
                intArg(0)
                TypeExpr.BOOL
            }
            else -> TypeExpr.ANY
        }
    }

    private fun checkExpr(
        expr: Expr,
        scopes: List<Scope>,
    ): TypeExpr =
        when (expr) {
            is Expr.Literal -> literalType(expr.value)
            is Expr.Variable -> checkVariable(expr, scopes)
            is Expr.ListLiteral -> {
                var element: TypeExpr? = null
                for (item in expr.elements) {
                    val itemType =
                        if (item is Expr.Spread) {
                            val spreadType = checkExpr(item.expr, scopes)
                            when {
                                spreadType is TypeExpr.Generic && spreadType.name == "List" ->
                                    spreadType.arguments.firstOrNull() ?: TypeExpr.ANY
                                spreadType == TypeExpr.ANY || spreadType == TypeExpr.Named("List") ->
                                    TypeExpr.ANY
                                else -> {
                                    error(
                                        "Spread element must be a List, got ${spreadType.render()}",
                                        item.span,
                                    )
                                    TypeExpr.ANY
                                }
                            }
                        } else {
                            checkExpr(item, scopes)
                        }
                    element = if (element == null) itemType else TypeExpr.join(element, itemType)
                }
                TypeExpr.listOf(element ?: TypeExpr.ANY)
            }
            is Expr.Spread -> {
                error("Spread '...' is only allowed inside a list or map literal", expr.span)
                checkExpr(expr.expr, scopes)
            }
            is Expr.MapLiteral -> {
                var valueType: TypeExpr? = null
                for (entry in expr.entries) {
                    entry.keyExpr?.let { keyExpr ->
                        val keyType = checkExpr(keyExpr, scopes)
                        if (keyType != TypeExpr.STRING && keyType != TypeExpr.ANY) {
                            error("Map key must be String, got ${keyType.render()}", keyExpr.span)
                        }
                    }
                    val entryType =
                        if (entry.value is Expr.Spread) {
                            val spreadType = checkExpr(entry.value.expr, scopes)
                            when {
                                spreadType is TypeExpr.Generic && spreadType.name == "Map" ->
                                    spreadType.arguments.getOrNull(1) ?: TypeExpr.ANY
                                spreadType == TypeExpr.ANY || spreadType == TypeExpr.Named("Map") ->
                                    TypeExpr.ANY
                                else -> {
                                    error(
                                        "Spread entry must be a Map, got ${spreadType.render()}",
                                        entry.span,
                                    )
                                    TypeExpr.ANY
                                }
                            }
                        } else {
                            checkExpr(entry.value, scopes)
                        }
                    valueType =
                        when {
                            valueType == null -> entryType
                            valueType == entryType -> valueType
                            // Record-like heterogeneous maps are Map<String, Any> so
                            // field access stays usable; homogeneous maps keep the
                            // precise value type.
                            else -> TypeExpr.ANY
                        }
                }
                TypeExpr.mapOf(valueType ?: TypeExpr.ANY)
            }
            is Expr.Range -> {
                val start = checkExpr(expr.start, scopes)
                val end = checkExpr(expr.end, scopes)
                if ((start != TypeExpr.INT && start != TypeExpr.ANY) ||
                    (end != TypeExpr.INT && end != TypeExpr.ANY)
                ) {
                    error(
                        "Range bounds must be Int, got ${start.render()}..${end.render()}",
                        expr.span,
                    )
                }
                TypeExpr.listOf(TypeExpr.INT)
            }
            is Expr.Unary -> {
                val operand = checkExpr(expr.operand, scopes)
                when (expr.op) {
                    UnaryOp.NEG -> {
                        if (operand != TypeExpr.ANY && operand != TypeExpr.INT && operand != TypeExpr.FLOAT) {
                            error("Unary '-' expects a number, got ${operand.render()}", expr.span)
                        }
                        operand
                    }
                    UnaryOp.NOT -> {
                        if (operand != TypeExpr.BOOL && operand != TypeExpr.ANY) {
                            error("'!' expects Bool, got ${operand.render()}", expr.span)
                        }
                        TypeExpr.BOOL
                    }
                    UnaryOp.BIT_NOT -> {
                        if (operand != TypeExpr.INT && operand != TypeExpr.ANY) {
                            error("'~' expects Int, got ${operand.render()}", expr.span)
                        }
                        TypeExpr.INT
                    }
                }
            }
            is Expr.Binary -> checkBinary(expr, scopes)
            is Expr.Call -> checkCall(expr, scopes)
            is Expr.CallValue -> {
                val calleeType = checkExpr(expr.callee, scopes)
                val functionType = calleeType as? TypeExpr.FunctionType
                val paramIndexOf =
                    if (functionType != null) {
                        checkFunctionValueCall(
                            "function value",
                            functionType,
                            expr.arguments,
                            expr.argumentNames,
                            expr.span,
                        )
                    } else {
                        expr.arguments.indices.toList()
                    }
                val argumentTypes =
                    expr.arguments.mapIndexed { index, argument ->
                        val expected =
                            functionType?.parameters?.getOrNull(paramIndexOf.getOrElse(index) { index })
                        checkExprExpected(argument, scopes, expected)
                    }
                when (calleeType) {
                    is TypeExpr.FunctionType -> {
                        if (calleeType.suspend) {
                            requireSuspendContext("Calling a suspend function value", expr.span)
                        }
                        if (argumentTypes.size == calleeType.parameters.size) {
                            argumentTypes.forEachIndexed { index, actual ->
                                val paramIndex = paramIndexOf.getOrElse(index) { index }
                                val expected = calleeType.parameters.getOrNull(paramIndex)
                                if (expected != null && !assignable(actual, expected)) {
                                    error(
                                        "Argument ${paramIndex + 1} expects ${expected.render()}, " +
                                            "got ${actual.render()}",
                                        expr.span,
                                    )
                                }
                            }
                        }
                        calleeType.returnType
                    }
                    TypeExpr.ANY, TypeExpr.Named("Function") -> TypeExpr.ANY
                    else -> {
                        error("Value of type ${calleeType.render()} is not callable", expr.span)
                        TypeExpr.ANY
                    }
                }
            }
            is Expr.Index -> {
                val target = checkExpr(expr.target, scopes)
                val index = checkExpr(expr.index, scopes)
                indexResultType(target, index, expr.span, expr.index.span)
            }
            is Expr.SafeIndex -> {
                val target = checkExpr(expr.target, scopes)
                val index = checkExpr(expr.index, scopes)
                val inner = if (target is TypeExpr.Nullable) target.inner else target
                TypeExpr.nullable(indexResultType(inner, index, expr.span, expr.index.span))
            }
            is Expr.Field -> fieldResultType(checkExpr(expr.target, scopes), expr.name, expr.span)
            is Expr.SafeField -> {
                val target = checkExpr(expr.target, scopes)
                val inner = if (target is TypeExpr.Nullable) target.inner else target
                if (inner == TypeExpr.NULL || inner == TypeExpr.ANY) {
                    TypeExpr.ANY
                } else {
                    TypeExpr.nullable(fieldResultType(inner, expr.name, expr.span))
                }
            }
            is Expr.Ternary -> {
                checkCondition(expr.condition, scopes, "ternary")
                val thenType = checkExpr(expr.thenExpr, narrowedScopes(scopes, expr.condition, true))
                val elseType = checkExpr(expr.elseExpr, narrowedScopes(scopes, expr.condition, false))
                TypeExpr.join(thenType, elseType)
            }
            is Expr.Elvis -> {
                val left = checkExpr(expr.left, scopes)
                val right = checkExpr(expr.right, scopes)
                val nonNull = if (left is TypeExpr.Nullable) left.inner else left
                if (left == TypeExpr.NULL) right else TypeExpr.join(nonNull, right)
            }
            is Expr.IsType -> {
                checkExpr(expr.target, scopes)
                validateType(expr.type, expr.span, currentTypeParameters)
                TypeExpr.BOOL
            }
            is Expr.Lambda -> checkLambda(expr, scopes)
            is Expr.Match -> checkMatch(expr.subject, expr.branches, scopes, expr.span)
        }

    private fun indexResultType(
        target: TypeExpr,
        index: TypeExpr,
        span: SourceSpan,
        indexSpan: SourceSpan,
    ): TypeExpr =
        when {
            target is TypeExpr.Generic && target.name == "List" -> {
                if (index != TypeExpr.INT && index != TypeExpr.ANY) {
                    error("List index must be Int, got ${index.render()}", indexSpan)
                }
                target.arguments.firstOrNull() ?: TypeExpr.ANY
            }
            target is TypeExpr.Generic && target.name == "Map" -> {
                if (index != TypeExpr.STRING && index != TypeExpr.ANY) {
                    error("Map key must be String, got ${index.render()}", indexSpan)
                }
                target.arguments.getOrNull(1) ?: TypeExpr.ANY
            }
            target == TypeExpr.STRING -> {
                if (index != TypeExpr.INT && index != TypeExpr.ANY) {
                    error("String index must be Int, got ${index.render()}", indexSpan)
                }
                TypeExpr.STRING
            }
            target == TypeExpr.ANY ||
                target == TypeExpr.Named("List") ||
                target == TypeExpr.Named("Map") -> TypeExpr.ANY
            else -> {
                error("Indexing expects a List, Map or String, got ${target.render()}", span)
                TypeExpr.ANY
            }
        }

    @Suppress("CyclomaticComplexMethod") // exhaustive field-type dispatch
    private fun fieldResultType(
        target: TypeExpr,
        name: String,
        span: SourceSpan,
    ): TypeExpr {
        val isContainer =
            target == TypeExpr.STRING ||
                (target is TypeExpr.Generic && (target.name == "List" || target.name == "Map")) ||
                target == TypeExpr.Named("List") ||
                target == TypeExpr.Named("Map")
        // A declared type's own field wins over the builtin container
        // fields: `kind.size` on an enum with a `size` field is that field.
        if (target is TypeExpr.Named && target.name in declaredTypes) {
            val decl = declaredTypes.getValue(target.name)
            val field = decl.fields.firstOrNull { it.name == name }
            if (field != null) return field.richType ?: TypeExpr.ANY
            if (decl.kind == TypeDeclKind.ENUM_CLASS && name in decl.enumEntries) {
                return TypeExpr.Named(decl.name)
            }
        }
        return when (name) {
            "length", "size" -> {
                if (!isContainer && target != TypeExpr.ANY) {
                    error(
                        "Field '$name' needs a String, List or Map, got ${target.render()}",
                        span,
                    )
                }
                TypeExpr.INT
            }
            "isEmpty" -> {
                if (!isContainer && target != TypeExpr.ANY) {
                    error(
                        "Field 'isEmpty' needs a String, List or Map, got ${target.render()}",
                        span,
                    )
                }
                TypeExpr.BOOL
            }
            else ->
                when {
                    target is TypeExpr.Named && target.name in declaredTypes -> {
                        val decl = declaredTypes.getValue(target.name)
                        when {
                            decl.kind == TypeDeclKind.ENUM_CLASS && name in decl.enumEntries ->
                                TypeExpr.Named(decl.name)
                            name == "type" || name == "name" -> TypeExpr.STRING
                            name == "ordinal" -> TypeExpr.INT
                            else -> {
                                val field = decl.fields.firstOrNull { it.name == name }
                                if (field == null) {
                                    val candidates =
                                        decl.fields.map { it.name } +
                                            decl.enumEntries +
                                            listOf("type", "name", "ordinal")
                                    val hint = didYouMean(name, candidates)
                                    if (hint.isNotEmpty()) {
                                        error(
                                            "Unknown field '$name' on ${decl.name}$hint",
                                            span,
                                        )
                                    }
                                }
                                field?.richType ?: TypeExpr.ANY
                            }
                        }
                    }
                    target is TypeExpr.Generic && target.name in declaredTypes -> TypeExpr.ANY
                    target is TypeExpr.Generic && target.name == "Map" ->
                        target.arguments.getOrNull(1) ?: TypeExpr.ANY
                    target == TypeExpr.ANY || target == TypeExpr.Named("Map") -> TypeExpr.ANY
                    else -> {
                        error(
                            "Unknown field '$name' on ${target.render()} " +
                                "(supported: length, size, isEmpty; maps allow any key)",
                            span,
                        )
                        TypeExpr.ANY
                    }
                }
        }
    }

    private fun checkVariable(
        expr: Expr.Variable,
        scopes: List<Scope>,
    ): TypeExpr {
        val symbol = lookup(expr.name, scopes)
        if (symbol != null) {
            symbol.used = true
            return symbol.type
        }
        functionSignatures[expr.name]?.let { signature ->
            return TypeExpr.FunctionType(
                signature.richParameterTypes,
                signature.richReturnType,
                suspend = signature.isSuspend,
                parameterNames = signature.parameterNames,
            )
        }
        host.signature(expr.name)?.let { signature ->
            return TypeExpr.FunctionType(
                signature.parameters.map { hostType(it.typeName) },
                hostType(signature.returnTypeName),
                parameterNames = signature.parameters.map { it.name },
            )
        }
        Builtins.signature(expr.name)?.let { signature ->
            return TypeExpr.FunctionType(
                signature.parameterTypes,
                signature.returnType,
                parameterNames = signature.parameterNames,
            )
        }
        if (SuspendIntrinsics.isIntrinsic(expr.name)) {
            error(
                "Intrinsic '${expr.name}' cannot be used as a value; call it directly",
                expr.span,
            )
            return TypeExpr.ANY
        }
        val candidates =
            scopes.flatMap { it.symbols.keys } +
                functionSignatures.keys +
                host.signatures().map { it.name } +
                Builtins.signatures.map { it.name }
        error(
            "Undeclared variable '${expr.name}'" + didYouMean(expr.name, candidates),
            expr.span,
        )
        return TypeExpr.ANY
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod") // exhaustive operator dispatch
    private fun checkBinary(
        expr: Expr.Binary,
        scopes: List<Scope>,
    ): TypeExpr {
        val left = checkExpr(expr.left, scopes)
        val right = checkExpr(expr.right, scopes)
        if ((expr.op == BinaryOp.DIV || expr.op == BinaryOp.MOD) &&
            expr.right is Expr.Literal
        ) {
            val divisor = expr.right.value
            val isZero =
                (divisor is RotValue.IntValue && divisor.value == 0L) ||
                    (divisor is RotValue.FloatValue && divisor.value == 0.0)
            if (isZero) {
                warn(
                    "Division by constant zero always fails at runtime",
                    expr.span,
                )
            }
        }

        fun numeric(): TypeExpr? =
            when {
                left == TypeExpr.FLOAT || right == TypeExpr.FLOAT -> {
                    if ((left == TypeExpr.FLOAT || left == TypeExpr.INT || left == TypeExpr.ANY) &&
                        (right == TypeExpr.FLOAT || right == TypeExpr.INT || right == TypeExpr.ANY)
                    ) {
                        TypeExpr.FLOAT
                    } else {
                        null
                    }
                }
                left == TypeExpr.INT && right == TypeExpr.INT -> TypeExpr.INT
                left == TypeExpr.ANY || right == TypeExpr.ANY -> TypeExpr.ANY
                else -> null
            }
        return when (expr.op) {
            BinaryOp.AND, BinaryOp.OR -> {
                if ((left != TypeExpr.BOOL && left != TypeExpr.ANY) ||
                    (right != TypeExpr.BOOL && right != TypeExpr.ANY)
                ) {
                    error(
                        "Logical operator expects Bool operands, got ${left.render()} and ${right.render()}",
                        expr.span,
                    )
                }
                TypeExpr.BOOL
            }
            BinaryOp.ADD ->
                when {
                    left == TypeExpr.STRING || right == TypeExpr.STRING -> TypeExpr.STRING
                    left is TypeExpr.Generic &&
                        left.name == "List" &&
                        right is TypeExpr.Generic &&
                        right.name == "List" ->
                        TypeExpr.listOf(
                            TypeExpr.join(
                                left.arguments.firstOrNull() ?: TypeExpr.ANY,
                                right.arguments.firstOrNull() ?: TypeExpr.ANY,
                            ),
                        )
                    left is TypeExpr.Generic &&
                        left.name == "Map" &&
                        right is TypeExpr.Generic &&
                        right.name == "Map" ->
                        TypeExpr.mapOf(
                            TypeExpr.join(
                                left.arguments.getOrNull(1) ?: TypeExpr.ANY,
                                right.arguments.getOrNull(1) ?: TypeExpr.ANY,
                            ),
                        )
                    else ->
                        numeric() ?: run {
                            error(
                                "Operator '+' cannot combine ${left.render()} and ${right.render()}",
                                expr.span,
                            )
                            TypeExpr.ANY
                        }
                }
            BinaryOp.SUB, BinaryOp.MUL, BinaryOp.DIV, BinaryOp.MOD, BinaryOp.POW ->
                numeric() ?: run {
                    error(
                        "Arithmetic operator cannot combine ${left.render()} and ${right.render()}",
                        expr.span,
                    )
                    TypeExpr.ANY
                }
            BinaryOp.BIT_AND, BinaryOp.BIT_OR, BinaryOp.BIT_XOR, BinaryOp.SHL, BinaryOp.SHR -> {
                if ((left != TypeExpr.INT && left != TypeExpr.ANY) ||
                    (right != TypeExpr.INT && right != TypeExpr.ANY)
                ) {
                    error(
                        "Bitwise operator expects Int operands, got ${left.render()} and ${right.render()}",
                        expr.span,
                    )
                }
                TypeExpr.INT
            }
            BinaryOp.IN -> {
                val ok =
                    right == TypeExpr.ANY ||
                        right == TypeExpr.STRING ||
                        (right is TypeExpr.Generic && (right.name == "List" || right.name == "Map")) ||
                        right == TypeExpr.Named("List") ||
                        right == TypeExpr.Named("Map")
                if (!ok) {
                    error(
                        "Right side of 'in' must be a List, Map or String, got ${right.render()}",
                        expr.span,
                    )
                }
                TypeExpr.BOOL
            }
            BinaryOp.EQ, BinaryOp.NE -> {
                val comparable =
                    left == right ||
                        left == TypeExpr.ANY ||
                        right == TypeExpr.ANY ||
                        (isNumeric(left) && isNumeric(right)) ||
                        left == TypeExpr.NULL ||
                        right == TypeExpr.NULL ||
                        left is TypeExpr.Nullable ||
                        right is TypeExpr.Nullable ||
                        left is TypeExpr.Union ||
                        right is TypeExpr.Union ||
                        assignable(left, right) ||
                        assignable(right, left)
                if (!comparable) {
                    error(
                        "Cannot compare ${left.render()} with ${right.render()} for equality",
                        expr.span,
                    )
                }
                TypeExpr.BOOL
            }
            BinaryOp.LT, BinaryOp.LE, BinaryOp.GT, BinaryOp.GE -> {
                val comparable =
                    (isNumeric(left) && isNumeric(right)) ||
                        (left == TypeExpr.STRING && right == TypeExpr.STRING) ||
                        left == TypeExpr.ANY ||
                        right == TypeExpr.ANY
                if (!comparable) {
                    error(
                        "Cannot order ${left.render()} against ${right.render()}",
                        expr.span,
                    )
                }
                TypeExpr.BOOL
            }
        }
    }

    // -- calls -------------------------------------------------------------------

    /**
     * Resolves call arguments against parameter names/defaults. Returns the
     * argument expression for each parameter (null = use the default), or
     * null after reporting an error.
     */
    private fun resolveArguments(
        name: String,
        parameterNames: List<String>,
        defaults: List<Expr?>,
        arguments: List<Expr>,
        argumentNames: List<String?>,
        span: SourceSpan,
        requiredCount: Int = parameterNames.size,
    ): List<Expr?>? {
        val resolved = arrayOfNulls<Expr>(parameterNames.size)
        var positional = 0
        var seenNamed = false
        var ok = true
        arguments.forEachIndexed { index, argument ->
            val argName = argumentNames.getOrNull(index)
            if (argName == null) {
                // A trailing lambda may follow named arguments
                // (Kotlin-style): it fills the last unfilled parameter.
                val trailingLambda =
                    seenNamed && index == arguments.lastIndex && argument is Expr.Lambda
                if (seenNamed && !trailingLambda) {
                    error("Positional argument after named argument in call to '$name'", span)
                    ok = false
                }
                val target =
                    if (trailingLambda) {
                        resolved.indices.lastOrNull { resolved[it] == null } ?: -1
                    } else {
                        while (positional < parameterNames.size && resolved[positional] != null) {
                            positional++
                        }
                        positional
                    }
                if (target < 0 || target >= parameterNames.size) {
                    error(
                        "Function '$name' expects ${parameterNames.size} argument(s), " +
                            "got ${arguments.size}",
                        span,
                    )
                    ok = false
                } else {
                    resolved[target] = argument
                    positional = target + 1
                }
            } else {
                seenNamed = true
                val paramIndex = parameterNames.indexOf(argName)
                if (paramIndex < 0) {
                    error("Function '$name' has no parameter named '$argName'", span)
                    ok = false
                } else if (resolved[paramIndex] != null) {
                    error("Argument '$argName' given twice in call to '$name'", span)
                    ok = false
                } else {
                    resolved[paramIndex] = argument
                }
            }
        }
        for (index in parameterNames.indices) {
            if (resolved[index] == null && defaults.getOrNull(index) == null) {
                when {
                    index < requiredCount -> {
                        error(
                            "Function '$name' is missing argument '${parameterNames[index]}' " +
                                "(expects ${parameterNames.size} argument(s), got ${arguments.size})",
                            span,
                        )
                        ok = false
                    }
                    // Optional parameters (builtins) may be omitted only as
                    // a trailing suffix: a later provided argument would
                    // leave a positional hole the runtime cannot fill.
                    (index + 1 until parameterNames.size).any { resolved[it] != null } -> {
                        error(
                            "Function '$name' cannot omit optional argument " +
                                "'${parameterNames[index]}' while a later argument is given; " +
                                "pass '${parameterNames[index]}' explicitly",
                            span,
                        )
                        ok = false
                    }
                }
            }
        }
        return if (ok) resolved.toList() else null
    }

    /**
     * Parameter type hints for a lambda passed to a higher-order builtin,
     * inferred from the list (and accumulator) argument types:
     * `map(players) { it.hp }` knows `it: Player`.
     */
    private fun builtinLambdaHints(
        builtinName: String,
        argumentIndex: Int,
        arguments: List<Expr>,
        scopes: List<Scope>,
    ): Map<String, TypeExpr> {
        val lambda = arguments.getOrNull(argumentIndex) as? Expr.Lambda ?: return emptyMap()
        if (lambda.parameters.any { it.richType != null }) return emptyMap()

        fun elementType(listIndex: Int): TypeExpr {
            val listType = peekExprType(arguments.getOrNull(listIndex), scopes)
            return when {
                listType is TypeExpr.Generic && listType.name == "List" ->
                    listType.arguments.firstOrNull() ?: TypeExpr.ANY
                else -> TypeExpr.ANY
            }
        }

        val elementBuiltins =
            setOf(
                "map",
                "filter",
                "any",
                "all",
                "find",
                "findIndex",
                "countWhere",
                "forEach",
                "sortBy",
            )
        return when {
            builtinName in elementBuiltins && argumentIndex == 1 -> {
                val element = elementType(0)
                if (element == TypeExpr.ANY) {
                    emptyMap()
                } else {
                    lambda.parameters.associate { it.name to element }
                }
            }
            builtinName == "reduce" && argumentIndex == 2 -> {
                val accumulator =
                    peekExprType(arguments.getOrNull(1), scopes) ?: TypeExpr.ANY
                val element = elementType(0)
                val hints = mutableMapOf<String, TypeExpr>()
                lambda.parameters.getOrNull(0)?.let {
                    if (accumulator != TypeExpr.ANY) hints[it.name] = accumulator
                }
                lambda.parameters.getOrNull(1)?.let {
                    if (element != TypeExpr.ANY) hints[it.name] = element
                }
                hints
            }
            else -> emptyMap()
        }
    }

    /**
     * Best-effort static type of [expr] without checking it (no diagnostics,
     * no lambda registration): variables, literals and list literals only.
     * Used for builtin lambda parameter inference.
     */
    private fun peekExprType(
        expr: Expr?,
        scopes: List<Scope>,
    ): TypeExpr? =
        when (expr) {
            null -> null
            is Expr.Variable -> lookup(expr.name, scopes)?.type
            is Expr.Literal -> literalType(expr.value)
            is Expr.ListLiteral -> {
                var element: TypeExpr? = null
                for (item in expr.elements) {
                    if (item is Expr.Spread) continue
                    val itemType = peekExprType(item, scopes) ?: TypeExpr.ANY
                    element =
                        if (element == null) itemType else TypeExpr.join(element, itemType)
                }
                TypeExpr.listOf(element ?: TypeExpr.ANY)
            }
            is Expr.Range -> TypeExpr.listOf(TypeExpr.INT)
            is Expr.Field -> {
                val target = peekExprType(expr.target, scopes)
                if (target != null) {
                    runCatching { fieldResultTypeQuiet(target, expr.name) }.getOrNull()
                } else {
                    null
                }
            }
            else -> null
        }

    /** Field type without diagnostics; null when unknown. */
    private fun fieldResultTypeQuiet(
        target: TypeExpr,
        name: String,
    ): TypeExpr? =
        when {
            target is TypeExpr.Named && target.name in declaredTypes -> {
                val decl = declaredTypes.getValue(target.name)
                decl.fields.firstOrNull { it.name == name }?.richType
            }
            target is TypeExpr.Generic && target.name == "Map" ->
                target.arguments.getOrNull(1)
            else -> null
        }

    /**
     * Validates a call through a function value. Named arguments resolve
     * against the parameter names the type carries when they are known
     * statically (lambda literals and function references); when the type
     * came from an annotation without names, the names are checked against
     * the actual closure at runtime and only arity is validated here.
     * Every parameter must be supplied: default values belong to direct
     * calls, because a function value does not carry its defaults.
     * Returns the parameter index of each source argument.
     */
    private fun checkFunctionValueCall(
        displayName: String,
        type: TypeExpr.FunctionType,
        arguments: List<Expr>,
        argumentNames: List<String?>,
        span: SourceSpan,
    ): List<Int> {
        val named = argumentNames.any { it != null }
        if (named && type.parameterNames.size == type.parameters.size) {
            resolveArguments(
                displayName,
                type.parameterNames,
                List(type.parameters.size) { null },
                arguments,
                argumentNames,
                span,
            )
            return arguments.indices.map { index ->
                val argName = argumentNames.getOrNull(index)
                if (argName != null) type.parameterNames.indexOf(argName) else index
            }
        }
        if (arguments.size != type.parameters.size) {
            error(
                "'$displayName' expects ${type.parameters.size} argument(s), " +
                    "got ${arguments.size}",
                span,
            )
        }
        return arguments.indices.toList()
    }

    private fun checkCall(
        expr: Expr.Call,
        scopes: List<Scope>,
    ): TypeExpr {
        val symbol = lookup(expr.name, scopes)
        if (symbol != null) {
            symbol.used = true
            val functionType = symbol.type as? TypeExpr.FunctionType
            val paramIndexOf =
                if (functionType != null) {
                    checkFunctionValueCall(
                        expr.name,
                        functionType,
                        expr.arguments,
                        expr.argumentNames,
                        expr.span,
                    )
                } else {
                    expr.arguments.indices.toList()
                }
            val argumentTypes =
                expr.arguments.mapIndexed { index, argument ->
                    val expected =
                        functionType?.parameters?.getOrNull(paramIndexOf.getOrElse(index) { index })
                    checkExprExpected(argument, scopes, expected)
                }
            return when (val type = symbol.type) {
                is TypeExpr.FunctionType -> {
                    if (type.suspend) {
                        requireSuspendContext(
                            "Calling suspend function '${expr.name}'",
                            expr.span,
                        )
                    }
                    if (argumentTypes.size == type.parameters.size) {
                        argumentTypes.forEachIndexed { index, actual ->
                            val paramIndex = paramIndexOf.getOrElse(index) { index }
                            val expected = type.parameters.getOrNull(paramIndex)
                            if (expected != null && !assignable(actual, expected)) {
                                error(
                                    "Argument ${paramIndex + 1} of '${expr.name}' expects " +
                                        "${expected.render()}, got ${actual.render()}",
                                    expr.span,
                                )
                            }
                        }
                    }
                    type.returnType
                }
                TypeExpr.ANY, TypeExpr.Named("Function") -> TypeExpr.ANY
                else -> {
                    error(
                        "'${expr.name}' is a ${type.render()} variable, not a callable function",
                        expr.span,
                    )
                    TypeExpr.ANY
                }
            }
        }
        functionSignatures[expr.name]?.let { signature ->
            val resolved =
                resolveArguments(
                    expr.name,
                    signature.parameterNames,
                    signature.defaults,
                    expr.arguments,
                    expr.argumentNames,
                    expr.span,
                )
            if (signature.isSuspend) {
                requireSuspendContext(
                    "Calling suspend function '${expr.name}'",
                    expr.span,
                )
            }
            val argumentTypes =
                expr.arguments.mapIndexed { index, argument ->
                    val paramIndex =
                        expr.argumentNames
                            .getOrNull(index)
                            ?.let { signature.parameterNames.indexOf(it) }
                            ?: index
                    val expected = signature.richParameterTypes.getOrNull(paramIndex)
                    checkExprExpected(argument, scopes, expected)
                }
            if (resolved == null) return signature.richReturnType
            // Type-check in parameter order; defaults are constant and were
            // validated at declaration time against the parameter type here.
            val bindings = mutableMapOf<String, TypeExpr>()
            val typeByExpr = java.util.IdentityHashMap<Expr, TypeExpr>()
            expr.arguments.forEachIndexed { index, argument ->
                typeByExpr[argument] = argumentTypes[index]
            }
            signature.richParameterTypes.forEachIndexed { index, paramType ->
                val argument = resolved[index]
                val actual =
                    if (argument != null) {
                        typeByExpr[argument] ?: TypeExpr.ANY
                    } else {
                        signature.defaults.getOrNull(index)?.let { checkExpr(it, scopes) }
                            ?: TypeExpr.ANY
                    }
                unifyType(paramType, actual, bindings)
            }
            signature.richParameterTypes.forEachIndexed { index, paramType ->
                val argument = resolved[index]
                val actual =
                    if (argument != null) {
                        typeByExpr[argument] ?: TypeExpr.ANY
                    } else {
                        null
                    }
                val expected = paramType.substitute(bindings)
                if (actual != null && !assignable(actual, expected)) {
                    error(
                        "Argument ${index + 1} of '${expr.name}' expects ${expected.render()}, " +
                            "got ${actual.render()}",
                        expr.span,
                    )
                }
            }
            return signature.richReturnType.substitute(bindings)
        }
        host.signature(expr.name)?.let { signature ->
            if (expr.argumentNames.any { it != null }) {
                val names = signature.parameters.map { it.name }
                resolveArguments(
                    expr.name,
                    names,
                    List(names.size) { null },
                    expr.arguments,
                    expr.argumentNames,
                    expr.span,
                )
            } else if (expr.arguments.size != signature.parameters.size) {
                error(
                    "Function '${expr.name}' expects ${signature.parameters.size} argument(s), " +
                        "got ${expr.arguments.size}",
                    expr.span,
                )
            }
            val argumentTypes = expr.arguments.map { checkExpr(it, scopes) }
            if (expr.argumentNames.all { it == null }) {
                signature.parameters.zip(argumentTypes).forEachIndexed { index, (parameter, actual) ->
                    val expected = hostType(parameter.typeName)
                    if (!assignable(actual, expected)) {
                        error(
                            "Argument ${index + 1} of '${expr.name}' expects ${expected.render()}, " +
                                "got ${actual.render()}",
                            expr.span,
                        )
                    }
                }
            }
            return hostType(signature.returnTypeName)
        }
        Builtins.signature(expr.name)?.let { signature ->
            // Named arguments resolve against the builtin's declared
            // parameter names; optional parameters may be omitted only
            // as a trailing suffix (see resolveArguments).
            val resolved =
                if (expr.argumentNames.any { it != null }) {
                    resolveArguments(
                        expr.name,
                        signature.parameterNames,
                        List(signature.maxArgs) { null },
                        expr.arguments,
                        expr.argumentNames,
                        expr.span,
                        requiredCount = signature.minArgs,
                    )
                } else {
                    null
                }
            if (expr.arguments.size < signature.minArgs ||
                expr.arguments.size > signature.maxArgs
            ) {
                val expected =
                    if (signature.minArgs == signature.maxArgs) {
                        "${signature.maxArgs}"
                    } else {
                        "${signature.minArgs}..${signature.maxArgs}"
                    }
                error(
                    "Function '${expr.name}' expects $expected argument(s), got ${expr.arguments.size}",
                    expr.span,
                )
            }
            for (argument in expr.arguments) {
                if (argument is Expr.Lambda && argument.suspend) {
                    error(
                        "Builtin '${expr.name}' cannot take a suspend lambda; " +
                            "launch it as a coroutine and await the task instead",
                        argument.span,
                    )
                }
            }
            // Parameter index of each source argument, so type checking
            // and lambda hints follow the parameter, not the position
            // the argument was written in.
            val paramIndexOf =
                expr.arguments.indices.map { index ->
                    val argName = expr.argumentNames.getOrNull(index)
                    if (argName != null) {
                        signature.parameterNames.indexOf(argName).coerceAtLeast(0)
                    } else {
                        index
                    }
                }
            val orderedArguments: List<Expr> =
                resolved?.filterNotNull() ?: expr.arguments
            val typesByParam = arrayOfNulls<TypeExpr>(signature.maxArgs)
            expr.arguments.forEachIndexed { index, argument ->
                val paramIndex = paramIndexOf[index]
                val hints =
                    builtinLambdaHints(expr.name, paramIndex, orderedArguments, scopes)
                val type =
                    if (argument is Expr.Lambda && hints.isNotEmpty()) {
                        checkLambda(argument, scopes, parameterHints = hints)
                    } else {
                        checkExpr(argument, scopes)
                    }
                if (paramIndex in typesByParam.indices) {
                    typesByParam[paramIndex] = type
                }
            }
            val argumentTypes = typesByParam.filterNotNull()
            val bindings = mutableMapOf<String, TypeExpr>()
            signature.parameterTypes.zip(argumentTypes).forEach { (param, actual) ->
                unifyType(param, actual, bindings)
            }
            signature.parameterTypes.zip(argumentTypes).forEachIndexed { index, (param, actual) ->
                val expected = param.substitute(bindings)
                // Generic parameters that stayed unbound accept anything.
                if (expected !is TypeExpr.Variable && !assignable(actual, expected)) {
                    error(
                        "Argument ${index + 1} of '${expr.name}' expects ${expected.render()}, " +
                            "got ${actual.render()}",
                        expr.span,
                    )
                }
            }
            Builtins.argumentError(signature, argumentTypes)?.let { problem ->
                error("Builtin '${expr.name}' $problem", expr.span)
            }
            return Builtins.resultType(signature, argumentTypes)
        }
        if (SuspendIntrinsics.isIntrinsic(expr.name)) {
            return checkIntrinsicCall(expr, scopes)
        }
        expr.arguments.forEach { checkExpr(it, scopes) }
        val candidates =
            functionSignatures.keys +
                host.signatures().map { it.name } +
                Builtins.signatures.map { it.name } +
                SuspendIntrinsics.ALL.map { it.name } +
                scopes.flatMap { it.symbols.keys }
        error(
            "Unknown function '${expr.name}' (not a user function, host function or builtin)" +
                didYouMean(expr.name, candidates),
            expr.span,
        )
        return TypeExpr.ANY
    }

    // -- lambdas -------------------------------------------------------------------

    /** Names referenced by [statements] that are not bound inside them. */
    private fun freeVariables(
        statements: List<Stmt>,
        bound: Set<String>,
    ): Set<String> {
        val free = mutableSetOf<String>()

        fun exprFree(
            expr: Expr,
            boundHere: Set<String>,
        ) {
            when (expr) {
                is Expr.Variable -> if (expr.name !in boundHere) free += expr.name
                is Expr.Call -> {
                    if (expr.name !in boundHere) free += expr.name
                    expr.arguments.forEach { exprFree(it, boundHere) }
                }
                is Expr.CallValue -> {
                    exprFree(expr.callee, boundHere)
                    expr.arguments.forEach { exprFree(it, boundHere) }
                }
                is Expr.ListLiteral -> expr.elements.forEach { exprFree(it, boundHere) }
                is Expr.Spread -> exprFree(expr.expr, boundHere)
                is Expr.MapLiteral ->
                    expr.entries.forEach { entry ->
                        entry.keyExpr?.let { exprFree(it, boundHere) }
                        exprFree(entry.value, boundHere)
                    }
                is Expr.Range -> {
                    exprFree(expr.start, boundHere)
                    exprFree(expr.end, boundHere)
                }
                is Expr.Unary -> exprFree(expr.operand, boundHere)
                is Expr.Binary -> {
                    exprFree(expr.left, boundHere)
                    exprFree(expr.right, boundHere)
                }
                is Expr.Index -> {
                    exprFree(expr.target, boundHere)
                    exprFree(expr.index, boundHere)
                }
                is Expr.SafeIndex -> {
                    exprFree(expr.target, boundHere)
                    exprFree(expr.index, boundHere)
                }
                is Expr.Field -> exprFree(expr.target, boundHere)
                is Expr.SafeField -> exprFree(expr.target, boundHere)
                is Expr.Ternary -> {
                    exprFree(expr.condition, boundHere)
                    exprFree(expr.thenExpr, boundHere)
                    exprFree(expr.elseExpr, boundHere)
                }
                is Expr.Elvis -> {
                    exprFree(expr.left, boundHere)
                    exprFree(expr.right, boundHere)
                }
                is Expr.IsType -> exprFree(expr.target, boundHere)
                is Expr.Lambda -> {
                    val innerBound = boundHere + expr.parameters.map { it.name }
                    free += freeVariables(expr.body, innerBound)
                }
                is Expr.Match -> {
                    exprFree(expr.subject, boundHere)
                    for (branch in expr.branches) {
                        val branchBound =
                            boundHere +
                                listOfNotNull((branch.pattern as? Pattern.Binding)?.name)
                        branch.guard?.let { exprFree(it, branchBound) }
                        branch.value?.let { exprFree(it, branchBound) }
                        free += freeVariables(branch.body, branchBound)
                    }
                }
                is Expr.Literal -> Unit
            }
        }

        fun stmtFree(
            statement: Stmt,
            boundHere: Set<String>,
        ): Set<String> {
            var boundAfter = boundHere
            when (statement) {
                is Stmt.Declare -> {
                    exprFree(statement.initializer, boundHere)
                    boundAfter = boundHere + statement.name
                }
                is Stmt.Assign -> {
                    if (statement.name !in boundHere) free += statement.name
                    exprFree(statement.value, boundHere)
                }
                is Stmt.AssignIndex -> {
                    if (statement.name !in boundHere) free += statement.name
                    exprFree(statement.index, boundHere)
                    exprFree(statement.value, boundHere)
                }
                is Stmt.AssignField -> {
                    if (statement.name !in boundHere) free += statement.name
                    exprFree(statement.value, boundHere)
                }
                is Stmt.Expression -> exprFree(statement.expr, boundHere)
                is Stmt.If -> {
                    exprFree(statement.condition, boundHere)
                    free += freeVariables(statement.thenBody, boundHere)
                    free += freeVariables(statement.elseBody, boundHere)
                }
                is Stmt.While -> {
                    exprFree(statement.condition, boundHere)
                    free += freeVariables(statement.body, boundHere)
                }
                is Stmt.DoWhile -> {
                    free += freeVariables(statement.body, boundHere)
                    exprFree(statement.condition, boundHere)
                }
                is Stmt.For -> {
                    exprFree(statement.iterable, boundHere)
                    free += freeVariables(statement.body, boundHere + statement.name)
                }
                is Stmt.Return -> statement.value?.let { exprFree(it, boundHere) }
                is Stmt.Block -> free += freeVariables(statement.body, boundHere)
                is Stmt.TryCatch -> {
                    free += freeVariables(statement.body, boundHere)
                    free +=
                        freeVariables(
                            statement.catchBody,
                            boundHere + listOfNotNull(statement.catchName),
                        )
                }
                is Stmt.Throw -> exprFree(statement.value, boundHere)
                is Stmt.Yield -> exprFree(statement.value, boundHere)
                is Stmt.Match -> {
                    exprFree(statement.subject, boundHere)
                    for (branch in statement.branches) {
                        val branchBound =
                            boundHere +
                                listOfNotNull((branch.pattern as? Pattern.Binding)?.name)
                        branch.guard?.let { exprFree(it, branchBound) }
                        free += freeVariables(branch.body, branchBound)
                    }
                }
                is Stmt.Break, is Stmt.Continue -> Unit
            }
            return boundAfter
        }
        var currentBound = bound
        for (statement in statements) {
            currentBound = stmtFree(statement, currentBound)
        }
        return free
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod") // lambda checking: params, captures, suspend, returns
    private fun checkLambda(
        expr: Expr.Lambda,
        scopes: List<Scope>,
        forceSuspend: Boolean = false,
        parameterHints: Map<String, TypeExpr> = emptyMap(),
    ): TypeExpr {
        val suspendLambda = expr.suspend || forceSuspend
        val paramNames = expr.parameters.map { it.name }
        val seen = mutableSetOf<String>()
        for (parameter in expr.parameters) {
            if (!seen.add(parameter.name)) {
                error("Duplicate parameter '${parameter.name}' in lambda", parameter.span)
            }
            parameter.richType?.let { validateType(it, parameter.span, currentTypeParameters) }
            parameter.defaultValue?.let {
                error("Lambda parameters cannot have default values", parameter.span)
            }
        }
        expr.richReturnType?.let { validateType(it, expr.span, currentTypeParameters) }
        // Captures: free variables that resolve to enclosing locals (not
        // globals, functions, host functions or builtins).
        val globalNames = globals.map { it.name }.toSet()
        val free = freeVariables(expr.body, paramNames.toSet())
        val captures =
            free
                .filter { name ->
                    name !in globalNames &&
                        name !in functionSignatures &&
                        lookup(name, scopes) != null
                }.sorted()
        val name = "\$lambda${lambdaCounter++}"
        lambdaNames[expr] = name
        lambdaCaptures[expr] = captures
        val captureParams =
            captures.map { capture ->
                val symbol = lookup(capture, scopes)
                symbol?.used = true
                Parameter(capture, symbol?.type?.erased(), expr.span, richType = symbol?.type)
            }
        val hintedParameters =
            expr.parameters.map { parameter ->
                val hint = parameterHints[parameter.name]
                if (parameter.richType == null && hint != null) {
                    parameter.copy(richType = hint)
                } else {
                    parameter
                }
            }
        val hidden =
            FunctionDecl(
                name = name,
                parameters = captureParams + hintedParameters,
                returnTypeAnnotation = expr.returnTypeAnnotation,
                body = expr.body,
                span = expr.span,
                richReturnType = expr.richReturnType,
                suspend = suspendLambda,
            )
        lambdaFunctions += hidden
        val generator = containsYield(expr.body)
        if (generator && suspendLambda) {
            error(
                "A suspend lambda cannot 'yield'; use a channel with async/launch " +
                    "for streamed values",
                expr.span,
            )
        }
        functionSignatures[name] =
            FunctionSignature(
                name = name,
                parameterTypes = hidden.parameters.map { (it.richType ?: TypeExpr.ANY).erased() },
                returnType =
                    if (generator) {
                        RotType.LIST
                    } else {
                        (expr.richReturnType ?: TypeExpr.ANY).erased()
                    },
                parameterNames = hidden.parameters.map { it.name },
                richParameterTypes = hidden.parameters.map { it.richType ?: TypeExpr.ANY },
                richReturnType =
                    if (generator) {
                        TypeExpr.listOf(TypeExpr.ANY)
                    } else {
                        expr.richReturnType ?: TypeExpr.ANY
                    },
                defaults = hidden.parameters.map { null },
                isGenerator = generator,
                isSuspend = suspendLambda,
            )
        // Check the body with captures as immutable parameters.
        val paramScope = Scope()
        for (parameter in hidden.parameters) {
            paramScope.symbols[parameter.name] =
                Symbol(
                    parameter.richType ?: TypeExpr.ANY,
                    // Captures are per-closure cells: assignable inside the
                    // lambda, persistent across its calls, invisible outside.
                    mutable = parameter.name in captures,
                    parameter.span,
                    if (parameter.name in captures) "capture" else "parameter",
                )
        }
        val savedReturn = currentReturnType
        val savedName = currentFunctionName
        val savedGenerator = inGenerator
        val savedSuspend = inSuspendContext
        val savedReturns = returnTypesSeen
        val savedYields = yieldTypesSeen
        val savedLoop = loopDepth
        currentReturnType = expr.richReturnType
        currentFunctionName = name
        inGenerator = generator
        inSuspendContext = suspendLambda
        returnTypesSeen = mutableListOf()
        yieldTypesSeen = mutableListOf()
        loopDepth = 0
        checkBlock(expr.body, listOf(globalScope(), paramScope))
        closeScope(paramScope)
        val inferredReturn =
            when {
                generator -> {
                    val element =
                        yieldTypesSeen.fold<TypeExpr, TypeExpr?>(null) { acc, type ->
                            if (acc == null) type else TypeExpr.join(acc, type)
                        } ?: TypeExpr.ANY
                    TypeExpr.listOf(element)
                }
                expr.richReturnType != null -> expr.richReturnType
                returnTypesSeen.isEmpty() -> TypeExpr.UNIT
                else -> {
                    var joined = returnTypesSeen.reduce { a, b -> TypeExpr.join(a, b) }
                    if (!guaranteesExit(expr.body)) {
                        joined = TypeExpr.unionOf(listOf(joined, TypeExpr.UNIT))
                    }
                    joined
                }
            }
        functionSignatures[name] =
            functionSignatures.getValue(name).copy(
                returnType = inferredReturn.erased(),
                richReturnType = inferredReturn,
            )
        currentReturnType = savedReturn
        currentFunctionName = savedName
        inGenerator = savedGenerator
        inSuspendContext = savedSuspend
        returnTypesSeen = savedReturns
        yieldTypesSeen = savedYields
        loopDepth = savedLoop
        return TypeExpr.FunctionType(
            hintedParameters.map { it.richType ?: TypeExpr.ANY },
            inferredReturn,
            suspend = suspendLambda,
            parameterNames = hintedParameters.map { it.name },
        )
    }

    private companion object {
        const val MAX_ERRORS: Int = 50
        val KNOWN_TYPE_NAMES: Set<String> =
            setOf(
                "Int",
                "Float",
                "Bool",
                "String",
                "Unit",
                "List",
                "Map",
                "Null",
                "Function",
                "Any",
            )
        val NON_NULL_MARKER: TypeExpr = TypeExpr.Named("\$NonNull")
    }
}
