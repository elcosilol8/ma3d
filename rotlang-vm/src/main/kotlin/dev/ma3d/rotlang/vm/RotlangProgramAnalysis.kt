package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotValue

/**
 * Whole-program static analysis for Rotlang tooling: the call graph, effect
 * (purity) inference, recursion cycles, per-function metrics and the
 * findings the checker deliberately does not report.
 *
 * The checker answers "does this compile"; this answers the questions
 * Studio, the LSP and CI ask next. Which functions are pure, so they can
 * run inside ECS jobs and replay verification? Which ones touch globals or
 * the host, directly or through three layers of helpers? Which functions
 * recurse mutually? Where is complexity concentrating? Which imports and
 * private helpers are dead? Where will a literal division by zero or an
 * out-of-range literal index fail at runtime even though it typechecks?
 *
 * Effects propagate transitively over the call graph to a fixed point, so
 * `tick -> updateEnemies -> damageEntity` correctly reports `tick` as
 * host-calling even though the host call is two hops away. A call to a name
 * that is neither a declared function, a builtin nor a known host function
 * is [Effect.CALLS_UNKNOWN]: analysis never assumes purity it cannot prove.
 *
 * Generated declarations (`__rot_*` desugaring) are excluded from findings
 * and metrics; they are compiler output, not game code.
 */
public object RotlangProgramAnalysis {
    /** Observable effect a function may have, directly or transitively. */
    public enum class Effect {
        READS_GLOBAL,
        WRITES_GLOBAL,
        CALLS_HOST,
        CALLS_UNKNOWN,
        PRINTS,
        THROWS,
        SUSPENDS,
    }

    /** Severity of one [Finding]. */
    public enum class Severity { INFO, WARNING, ERROR }

    /** One analysis finding at a source span. */
    public data class Finding(
        public val rule: String,
        public val severity: Severity,
        public val span: SourceSpan,
        public val message: String,
        public val functionName: String? = null,
    ) {
        override fun toString(): String = "$severity $rule at $span: $message"
    }

    /** Metrics and inferred effects of one declared function. */
    public data class FunctionReport(
        public val name: String,
        public val span: SourceSpan,
        public val exported: Boolean,
        public val suspend: Boolean,
        public val parameterCount: Int,
        public val statementCount: Int,
        public val expressionCount: Int,
        /** Cyclomatic complexity: 1 + decision points. */
        public val complexity: Int,
        public val maxNesting: Int,
        /** Approximate source lines spanned by the body. */
        public val lineCount: Int,
        /** Declared functions this one calls directly. */
        public val callees: Set<String>,
        /** Host or unknown names this one calls directly. */
        public val externalCalls: Set<String>,
        /** Effects including everything callees do transitively. */
        public val effects: Set<Effect>,
    ) {
        /** No observable effect: safe for ECS jobs, caching and replays. */
        public val isPure: Boolean
            get() = effects.isEmpty()

        /** Pure or read-only over globals: deterministic given the same state. */
        public val isDeterministic: Boolean
            get() = effects.all { it == Effect.READS_GLOBAL }
    }

    /** Thresholds for metric findings; findings can also be disabled by rule. */
    public data class Config(
        public val maxComplexity: Int = 15,
        public val maxNesting: Int = 5,
        public val maxFunctionLines: Int = 80,
        public val maxParameters: Int = 6,
        public val disabledRules: Set<String> = emptySet(),
    )

    /** The full analysis of one program. */
    public data class Report(
        public val functions: List<FunctionReport>,
        public val findings: List<Finding>,
        /** Groups of mutually recursive functions (size > 1), plus self-recursive singletons. */
        public val recursionCycles: List<Set<String>>,
        public val globalNames: List<String>,
        public val mutableGlobalNames: List<String>,
    ) {
        public fun function(name: String): FunctionReport? = functions.firstOrNull { it.name == name }

        public val pureFunctions: List<String>
            get() = functions.filter { it.isPure }.map { it.name }

        public fun findingsByRule(rule: String): List<Finding> = findings.filter { it.rule == rule }

        /** Human-readable summary for CLI/CI output. */
        public fun render(): String {
            val out = StringBuilder()
            out.append(
                "${functions.size} function(s), ${pureFunctions.size} pure, " +
                    "${recursionCycles.size} recursion cycle(s), ${findings.size} finding(s)\n",
            )
            for (function in functions.sortedByDescending { it.complexity }) {
                val effects = if (function.effects.isEmpty()) "pure" else function.effects.joinToString(",")
                out.append(
                    "  ${function.name}: complexity ${function.complexity}, " +
                        "${function.lineCount} line(s), $effects\n",
                )
            }
            for (finding in findings) out.append("  ").append(finding.toString()).append('\n')
            return out.toString().trimEnd()
        }
    }

    private val SUSPEND_INTRINSICS =
        setOf(
            "delayTicks",
            "await",
            "awaitResult",
            "yieldNow",
            "launch",
            "async",
            "withTimeout",
            "coroutineScope",
            "channelSend",
            "channelReceive",
        )

    /** Analyzes [program]; [hostFunctionNames] distinguishes host calls from unknown ones. */
    public fun analyze(
        program: Program,
        hostFunctionNames: Set<String> = emptySet(),
        config: Config = Config(),
    ): Report {
        val userFunctions =
            program.functions.filter { !it.name.startsWith("__rot_") }
        val methods =
            program.types.flatMap { type ->
                (type.methods + type.companionMethods)
                    .filter { !it.name.startsWith("__rot_") }
                    .map { "${type.name}.${it.name}" to it }
            }
        val allFunctions = userFunctions.map { it.name to it } + methods
        val declaredNames = allFunctions.map { it.first }.toSet() + userFunctions.map { it.name }.toSet()
        val globals =
            program.body.filterIsInstance<Stmt.Declare>().filter { !it.name.startsWith("__rot_") }
        val globalNames = globals.map { it.name }
        val globalSet = globalNames.toSet()

        val directEffects = mutableMapOf<String, MutableSet<Effect>>()
        val callees = mutableMapOf<String, MutableSet<String>>()
        val externalCalls = mutableMapOf<String, MutableSet<String>>()
        val metrics = mutableMapOf<String, Metrics>()
        val findings = mutableListOf<Finding>()

        fun report(
            rule: String,
            severity: Severity,
            span: SourceSpan,
            message: String,
            functionName: String? = null,
        ) {
            if (rule !in config.disabledRules) {
                findings += Finding(rule, severity, span, message, functionName)
            }
        }

        for ((displayName, function) in allFunctions) {
            val walker =
                FunctionWalker(
                    function = function,
                    displayName = displayName,
                    declaredNames = declaredNames,
                    hostFunctionNames = hostFunctionNames,
                    globalSet = globalSet,
                    report = ::report,
                )
            walker.walk()
            directEffects[displayName] = walker.effects
            callees[displayName] = walker.callees
            externalCalls[displayName] = walker.externalCalls
            metrics[displayName] = walker.metrics
            if (function.suspend) directEffects.getValue(displayName) += Effect.SUSPENDS
        }

        // Transitive effects: fixed point over the call graph. Cycles are
        // fine; effects only grow and the lattice is finite.
        val effects = directEffects.mapValues { it.value.toMutableSet() }.toMutableMap()
        var changed = true
        while (changed) {
            changed = false
            for ((name, targets) in callees) {
                val mine = effects.getValue(name)
                for (target in targets) {
                    val theirs = effects[target] ?: continue
                    if (mine.addAll(theirs)) changed = true
                }
            }
        }

        val referenced = referencedNames(program)
        checkUnusedFunctions(userFunctions, referenced, ::report)
        checkUnusedImports(program, referenced, ::report)
        checkRecursionBaseCases(userFunctions, ::report)

        val reports =
            allFunctions.map { (displayName, function) ->
                val metric = metrics.getValue(displayName)
                if (metric.complexity > config.maxComplexity) {
                    report(
                        "high-complexity",
                        Severity.WARNING,
                        function.span,
                        "'$displayName' has cyclomatic complexity ${metric.complexity} " +
                            "(max ${config.maxComplexity}); consider splitting it",
                        displayName,
                    )
                }
                if (metric.maxNesting > config.maxNesting) {
                    report(
                        "deep-nesting",
                        Severity.WARNING,
                        function.span,
                        "'$displayName' nests ${metric.maxNesting} blocks deep (max ${config.maxNesting})",
                        displayName,
                    )
                }
                if (metric.lineCount > config.maxFunctionLines) {
                    report(
                        "long-function",
                        Severity.INFO,
                        function.span,
                        "'$displayName' spans about ${metric.lineCount} lines (max ${config.maxFunctionLines})",
                        displayName,
                    )
                }
                if (function.parameters.size > config.maxParameters) {
                    report(
                        "too-many-parameters",
                        Severity.INFO,
                        function.span,
                        "'$displayName' takes ${function.parameters.size} parameters " +
                            "(max ${config.maxParameters}); consider a data class",
                        displayName,
                    )
                }
                FunctionReport(
                    name = displayName,
                    span = function.span,
                    exported = function.exported,
                    suspend = function.suspend,
                    parameterCount = function.parameters.size,
                    statementCount = metric.statements,
                    expressionCount = metric.expressions,
                    complexity = metric.complexity,
                    maxNesting = metric.maxNesting,
                    lineCount = metric.lineCount,
                    callees = callees.getValue(displayName).toSet(),
                    externalCalls = externalCalls.getValue(displayName).toSet(),
                    effects = effects.getValue(displayName).toSet(),
                )
            }

        return Report(
            functions = reports,
            findings = findings.sortedWith(compareBy({ it.span.offset }, { it.rule })),
            recursionCycles = recursionCycles(callees),
            globalNames = globalNames,
            mutableGlobalNames = globals.filter { it.mutable }.map { it.name },
        )
    }

    /** Parses and analyzes [source]; null when it does not parse. */
    public fun analyzeSource(
        source: String,
        hostFunctionNames: Set<String> = emptySet(),
        config: Config = Config(),
    ): Report? =
        when (val parsed = Rotlang.parse(source)) {
            is ParseResult.Ok -> analyze(parsed.program, hostFunctionNames, config)
            is ParseResult.Failed -> null
        }

    private fun referencedNames(program: Program): Set<String> {
        val names = mutableSetOf<String>()
        AstWalk.forEachExpr(program) { expr ->
            when (expr) {
                is Expr.Variable -> names += expr.name
                is Expr.Call -> names += expr.name
                else -> Unit
            }
        }
        return names
    }

    private fun checkUnusedFunctions(
        functions: List<FunctionDecl>,
        referenced: Set<String>,
        report: (String, Severity, SourceSpan, String, String?) -> Unit,
    ) {
        for (function in functions) {
            if (function.exported || function.operator || function.infix) continue
            if (function.receiverType != null) continue
            if (function.name in setOf("main", "tick", "enter", "draw", "exit")) continue
            if (function.name !in referenced) {
                report(
                    "unused-function",
                    Severity.WARNING,
                    function.span,
                    "private function '${function.name}' is never called",
                    function.name,
                )
            }
        }
    }

    private fun checkUnusedImports(
        program: Program,
        referenced: Set<String>,
        report: (String, Severity, SourceSpan, String, String?) -> Unit,
    ) {
        for (import in program.imports) {
            val names = import.names
            if (names != null) {
                for (name in names) {
                    if (name !in referenced) {
                        report(
                            "unused-import",
                            Severity.WARNING,
                            import.span,
                            "'$name' is imported from \"${import.module}\" but never used",
                            null,
                        )
                    }
                }
            } else if (import.alias != null && import.alias !in referenced) {
                report(
                    "unused-import",
                    Severity.WARNING,
                    import.span,
                    "module alias '${import.alias}' (\"${import.module}\") is never used",
                    null,
                )
            }
        }
    }

    private fun checkRecursionBaseCases(
        functions: List<FunctionDecl>,
        report: (String, Severity, SourceSpan, String, String?) -> Unit,
    ) {
        for (function in functions) {
            val returns = mutableListOf<Stmt.Return>()
            collectReturns(function.body, returns)
            if (returns.isEmpty()) continue
            // A return whose value is a match/ternary with a branch
            // that does not recurse is a base case, even though the
            // whole expression contains a self-call.
            val recursiveReturns =
                returns.count { statement ->
                    statement.value != null &&
                        containsCallTo(statement.value, function.name) &&
                        !hasBasePath(statement.value, function.name)
                }
            if (recursiveReturns == returns.size && returns.all { it.value != null }) {
                report(
                    "recursion-without-base-case",
                    Severity.WARNING,
                    function.span,
                    "every return of '${function.name}' calls itself; " +
                        "check for a missing base case",
                    function.name,
                )
            }
        }
    }

    /** True when some branch of a match/ternary/elvis avoids recursing. */
    private fun hasBasePath(
        expr: Expr,
        name: String,
    ): Boolean =
        when (expr) {
            is Expr.Match ->
                expr.branches.any { branch ->
                    val value = branch.value
                    when {
                        value != null -> !containsCallTo(value, name) || hasBasePath(value, name)
                        else ->
                            branch.body.any { statement ->
                                statement is Stmt.Return &&
                                    (
                                        statement.value == null ||
                                            !containsCallTo(statement.value, name)
                                    )
                            }
                    }
                }
            is Expr.Ternary ->
                !containsCallTo(expr.thenExpr, name) ||
                    !containsCallTo(expr.elseExpr, name) ||
                    hasBasePath(expr.thenExpr, name) ||
                    hasBasePath(expr.elseExpr, name)
            is Expr.Elvis ->
                !containsCallTo(expr.left, name) || !containsCallTo(expr.right, name)
            else -> false
        }

    private fun collectReturns(
        statements: List<Stmt>,
        out: MutableList<Stmt.Return>,
    ) {
        for (statement in statements) {
            when (statement) {
                is Stmt.Return -> out += statement
                is Stmt.If -> {
                    collectReturns(statement.thenBody, out)
                    collectReturns(statement.elseBody, out)
                }
                is Stmt.Block -> collectReturns(statement.body, out)
                is Stmt.TryCatch -> {
                    collectReturns(statement.body, out)
                    collectReturns(statement.catchBody, out)
                }
                is Stmt.Match -> statement.branches.forEach { collectReturns(it.body, out) }
                // Returns inside loops/lambdas still count for the caller
                // only in loops; lambda returns belong to the lambda.
                is Stmt.While -> collectReturns(statement.body, out)
                is Stmt.DoWhile -> collectReturns(statement.body, out)
                is Stmt.For -> collectReturns(statement.body, out)
                else -> Unit
            }
        }
    }

    private fun containsCallTo(
        expr: Expr,
        name: String,
    ): Boolean {
        var found = false
        AstWalk.forEachExpr(Program(emptyList(), listOf(Stmt.Expression(expr, expr.span)))) { node ->
            if (node is Expr.Call && node.name == name) found = true
        }
        return found
    }

    /** Tarjan SCC over the call graph, keeping only cyclic components. */
    private fun recursionCycles(callees: Map<String, Set<String>>): List<Set<String>> {
        val index = mutableMapOf<String, Int>()
        val lowLink = mutableMapOf<String, Int>()
        val onStack = mutableSetOf<String>()
        val stack = mutableListOf<String>()
        val cycles = mutableListOf<Set<String>>()
        var counter = 0

        fun strongConnect(node: String) {
            index[node] = counter
            lowLink[node] = counter
            counter += 1
            stack += node
            onStack += node
            for (target in callees[node].orEmpty()) {
                if (target !in callees) continue
                if (target !in index) {
                    strongConnect(target)
                    lowLink[node] = minOf(lowLink.getValue(node), lowLink.getValue(target))
                } else if (target in onStack) {
                    lowLink[node] = minOf(lowLink.getValue(node), index.getValue(target))
                }
            }
            if (lowLink.getValue(node) == index.getValue(node)) {
                val component = mutableSetOf<String>()
                while (true) {
                    val member = stack.removeAt(stack.lastIndex)
                    onStack -= member
                    component += member
                    if (member == node) break
                }
                val selfRecursive =
                    component.size == 1 && component.single() in callees[component.single()].orEmpty()
                if (component.size > 1 || selfRecursive) cycles += component
            }
        }
        for (node in callees.keys.sorted()) {
            if (node !in index) strongConnect(node)
        }
        return cycles.sortedBy { it.minOrNull() ?: "" }
    }

    private data class Metrics(
        var statements: Int = 0,
        var expressions: Int = 0,
        var complexity: Int = 1,
        var maxNesting: Int = 0,
        var lineCount: Int = 1,
    )

    private class FunctionWalker(
        private val function: FunctionDecl,
        private val displayName: String,
        private val declaredNames: Set<String>,
        private val hostFunctionNames: Set<String>,
        private val globalSet: Set<String>,
        private val report: (String, Severity, SourceSpan, String, String?) -> Unit,
    ) {
        val effects: MutableSet<Effect> = mutableSetOf()
        val callees: MutableSet<String> = mutableSetOf()
        val externalCalls: MutableSet<String> = mutableSetOf()
        val metrics: Metrics = Metrics()

        private var maxLine: Int = function.span.line
        private var loopDepth: Int = 0

        fun walk() {
            walkStatements(function.body, depth = 1)
            metrics.lineCount = maxOf(1, maxLine - function.span.line + 1)
        }

        private fun touch(span: SourceSpan) {
            if (span.line > maxLine) maxLine = span.line
        }

        private fun walkStatements(
            statements: List<Stmt>,
            depth: Int,
        ) {
            metrics.maxNesting = maxOf(metrics.maxNesting, depth)
            for (statement in statements) walkStatement(statement, depth)
        }

        @Suppress("CyclomaticComplexMethod") // exhaustive statement dispatch
        private fun walkStatement(
            statement: Stmt,
            depth: Int,
        ) {
            metrics.statements += 1
            touch(statement.span)
            when (statement) {
                is Stmt.Declare -> walkExpr(statement.initializer)
                is Stmt.Assign -> {
                    if (statement.name in globalSet) effects += Effect.WRITES_GLOBAL
                    checkQuadraticAppend(statement)
                    walkExpr(statement.value)
                }
                is Stmt.AssignIndex -> {
                    if (statement.name in globalSet) effects += Effect.WRITES_GLOBAL
                    walkExpr(statement.index)
                    walkExpr(statement.value)
                }
                is Stmt.AssignField -> {
                    if (statement.name in globalSet) effects += Effect.WRITES_GLOBAL
                    walkExpr(statement.value)
                }
                is Stmt.Expression -> walkExpr(statement.expr)
                is Stmt.If -> {
                    metrics.complexity += 1
                    walkExpr(statement.condition)
                    walkStatements(statement.thenBody, depth + 1)
                    walkStatements(statement.elseBody, depth + 1)
                }
                is Stmt.While -> {
                    metrics.complexity += 1
                    checkEndlessLoop(statement)
                    walkExpr(statement.condition)
                    loopDepth += 1
                    walkStatements(statement.body, depth + 1)
                    loopDepth -= 1
                }
                is Stmt.DoWhile -> {
                    metrics.complexity += 1
                    loopDepth += 1
                    walkStatements(statement.body, depth + 1)
                    loopDepth -= 1
                    walkExpr(statement.condition)
                }
                is Stmt.For -> {
                    metrics.complexity += 1
                    walkExpr(statement.iterable)
                    loopDepth += 1
                    walkStatements(statement.body, depth + 1)
                    loopDepth -= 1
                }
                is Stmt.Return -> statement.value?.let { walkExpr(it) }
                is Stmt.Block -> walkStatements(statement.body, depth + 1)
                is Stmt.TryCatch -> {
                    metrics.complexity += 1
                    if (statement.catchBody.isEmpty()) {
                        report(
                            "empty-catch",
                            Severity.WARNING,
                            statement.span,
                            "catch block in '$displayName' swallows the error silently",
                            displayName,
                        )
                    }
                    walkStatements(statement.body, depth + 1)
                    walkStatements(statement.catchBody, depth + 1)
                }
                is Stmt.Throw -> {
                    effects += Effect.THROWS
                    val literal = statement.value as? Expr.Literal
                    if (literal != null && literal.value !is RotValue.MapValue) {
                        report(
                            "throw-non-map",
                            Severity.WARNING,
                            statement.span,
                            "throw a typed error map {kind, message} instead of a bare " +
                                literal.value.typeName.lowercase(),
                            displayName,
                        )
                    }
                    walkExpr(statement.value)
                }
                is Stmt.Yield -> walkExpr(statement.value)
                is Stmt.Match -> {
                    metrics.complexity += statement.branches.size
                    walkExpr(statement.subject)
                    for (branch in statement.branches) {
                        branch.guard?.let { walkExpr(it) }
                        branch.value?.let { walkExpr(it) }
                        walkStatements(branch.body, depth + 1)
                    }
                }
                is Stmt.Break, is Stmt.Continue -> Unit
            }
        }

        private fun checkQuadraticAppend(statement: Stmt.Assign) {
            if (loopDepth == 0) return
            val value = statement.value as? Expr.Binary ?: return
            if (value.op != BinaryOp.ADD) return
            val left = value.left as? Expr.Variable ?: return
            if (left.name != statement.name) return
            val right = value.right
            val appendsList = right is Expr.ListLiteral
            val appendsString = right is Expr.Literal && right.value is RotValue.StringValue
            if (appendsList) {
                report(
                    "quadratic-append",
                    Severity.INFO,
                    statement.span,
                    "'${statement.name} = ${statement.name} + [...]' inside a loop copies the list " +
                        "every iteration; use push(${statement.name}, value)",
                    displayName,
                )
            } else if (appendsString) {
                report(
                    "quadratic-append",
                    Severity.INFO,
                    statement.span,
                    "building a string with '+' inside a loop copies it every iteration; " +
                        "collect parts in a list and join them",
                    displayName,
                )
            }
        }

        private fun checkEndlessLoop(statement: Stmt.While) {
            val condition = statement.condition as? Expr.Literal ?: return
            if (condition.value != RotValue.BoolValue(true)) return
            if (!containsExit(statement.body)) {
                report(
                    "endless-loop",
                    Severity.WARNING,
                    statement.span,
                    "'while (true)' in '$displayName' has no break, return or throw; " +
                        "the VM instruction budget will stop it at runtime",
                    displayName,
                )
            }
        }

        private fun containsExit(statements: List<Stmt>): Boolean {
            for (statement in statements) {
                val exits =
                    when (statement) {
                        is Stmt.Break, is Stmt.Return, is Stmt.Throw -> true
                        is Stmt.If -> containsExit(statement.thenBody) || containsExit(statement.elseBody)
                        is Stmt.Block -> containsExit(statement.body)
                        is Stmt.TryCatch -> containsExit(statement.body) || containsExit(statement.catchBody)
                        is Stmt.Match -> statement.branches.any { containsExit(it.body) }
                        // A break inside a nested loop does not exit this one.
                        else -> false
                    }
                if (exits) return true
            }
            return false
        }

        @Suppress("CyclomaticComplexMethod") // exhaustive expression dispatch
        private fun walkExpr(expr: Expr) {
            metrics.expressions += 1
            touch(expr.span)
            when (expr) {
                is Expr.Literal, is Expr.Variable -> {
                    if (expr is Expr.Variable && expr.name in globalSet) effects += Effect.READS_GLOBAL
                }
                is Expr.ListLiteral -> expr.elements.forEach { walkExpr(it) }
                is Expr.Spread -> walkExpr(expr.expr)
                is Expr.MapLiteral -> {
                    checkDuplicateKeys(expr)
                    for (entry in expr.entries) {
                        entry.keyExpr?.let { walkExpr(it) }
                        walkExpr(entry.value)
                    }
                }
                is Expr.Range -> {
                    checkEmptyRange(expr)
                    walkExpr(expr.start)
                    walkExpr(expr.end)
                }
                is Expr.Unary -> walkExpr(expr.operand)
                is Expr.Binary -> {
                    if (expr.op == BinaryOp.AND || expr.op == BinaryOp.OR) metrics.complexity += 1
                    checkDivisionByZero(expr)
                    walkExpr(expr.left)
                    walkExpr(expr.right)
                }
                is Expr.Call -> {
                    recordCall(expr.name, expr.span)
                    expr.arguments.forEach { walkExpr(it) }
                }
                is Expr.CallValue -> {
                    walkExpr(expr.callee)
                    expr.arguments.forEach { walkExpr(it) }
                }
                is Expr.Index -> {
                    checkLiteralIndex(expr)
                    walkExpr(expr.target)
                    walkExpr(expr.index)
                }
                is Expr.Field -> walkExpr(expr.target)
                is Expr.SafeField -> walkExpr(expr.target)
                is Expr.SafeIndex -> {
                    walkExpr(expr.target)
                    walkExpr(expr.index)
                }
                is Expr.Ternary -> {
                    metrics.complexity += 1
                    walkExpr(expr.condition)
                    walkExpr(expr.thenExpr)
                    walkExpr(expr.elseExpr)
                }
                is Expr.Elvis -> {
                    walkExpr(expr.left)
                    walkExpr(expr.right)
                }
                is Expr.IsType -> walkExpr(expr.target)
                is Expr.Lambda -> {
                    for (parameter in expr.parameters) parameter.defaultValue?.let { walkExpr(it) }
                    walkStatements(expr.body, depth = 2)
                }
                is Expr.Match -> {
                    metrics.complexity += expr.branches.size
                    walkExpr(expr.subject)
                    for (branch in expr.branches) {
                        branch.guard?.let { walkExpr(it) }
                        branch.value?.let { walkExpr(it) }
                        walkStatements(branch.body, depth = 2)
                    }
                }
            }
        }

        private fun recordCall(
            name: String,
            span: SourceSpan,
        ) {
            when {
                name == "print" || name == "log" -> effects += Effect.PRINTS
                name in SUSPEND_INTRINSICS -> effects += Effect.SUSPENDS
                name in declaredNames -> callees += name
                Builtins.signature(name) != null -> Unit
                name in hostFunctionNames -> {
                    effects += Effect.CALLS_HOST
                    externalCalls += name
                }
                name.startsWith("__rot_") -> Unit
                else -> {
                    // Could be a local holding a closure; the checker knows,
                    // this pass does not, so it refuses to call it pure.
                    effects += Effect.CALLS_UNKNOWN
                    externalCalls += name
                    touch(span)
                }
            }
        }

        private fun checkDuplicateKeys(expr: Expr.MapLiteral) {
            val seen = mutableSetOf<String>()
            for (entry in expr.entries) {
                val key = entry.key ?: continue
                if (!seen.add(key)) {
                    report(
                        "duplicate-map-key",
                        Severity.WARNING,
                        entry.span,
                        "map literal repeats key '$key'; the later value wins silently",
                        displayName,
                    )
                }
            }
        }

        private fun checkEmptyRange(expr: Expr.Range) {
            val start = intLiteral(expr.start) ?: return
            val end = intLiteral(expr.end) ?: return
            val empty = if (expr.inclusive) start > end else start >= end
            if (empty) {
                report(
                    "empty-range",
                    Severity.WARNING,
                    expr.span,
                    "range $start${if (expr.inclusive) ".." else "..< "}$end is always empty; " +
                        "use downTo for descending ranges",
                    displayName,
                )
            }
        }

        private fun checkDivisionByZero(expr: Expr.Binary) {
            if (expr.op != BinaryOp.DIV && expr.op != BinaryOp.MOD) return
            val divisor = numericLiteral(expr.right) ?: return
            if (divisor == 0.0) {
                report(
                    "division-by-zero",
                    Severity.ERROR,
                    expr.span,
                    if (expr.op == BinaryOp.DIV) {
                        "division by literal zero always fails at runtime"
                    } else {
                        "modulo by literal zero always fails at runtime"
                    },
                    displayName,
                )
            }
        }

        private fun checkLiteralIndex(expr: Expr.Index) {
            val index = intLiteral(expr.index) ?: return
            val length =
                when (val target = expr.target) {
                    is Expr.ListLiteral ->
                        if (target.elements.any { it is Expr.Spread }) null else target.elements.size
                    is Expr.Literal -> (target.value as? RotValue.StringValue)?.value?.length
                    else -> null
                } ?: return
            if (index < 0 || index >= length) {
                report(
                    "literal-index-out-of-range",
                    Severity.ERROR,
                    expr.span,
                    "index $index is outside the literal of length $length",
                    displayName,
                )
            }
        }

        private fun intLiteral(expr: Expr): Long? =
            when (expr) {
                is Expr.Literal -> (expr.value as? RotValue.IntValue)?.value
                is Expr.Unary ->
                    if (expr.op == UnaryOp.NEG) intLiteral(expr.operand)?.let { -it } else null
                else -> null
            }

        private fun numericLiteral(expr: Expr): Double? =
            when (expr) {
                is Expr.Literal ->
                    when (val value = expr.value) {
                        is RotValue.IntValue -> value.value.toDouble()
                        is RotValue.FloatValue -> value.value
                        else -> null
                    }
                is Expr.Unary ->
                    if (expr.op == UnaryOp.NEG) numericLiteral(expr.operand)?.let { -it } else null
                else -> null
            }
    }
}
